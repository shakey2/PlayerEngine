package com.player2.playerengine.tasks.construction.schematic;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Immutable, content-addressed snapshots for the temporary-storage checkpoint.
 *
 * <p>Every successful write is forced before an {@code ATOMIC_MOVE}. There is deliberately no
 * replace-by-copy fallback: a filesystem that cannot promote atomically is unavailable to this
 * store. Loading is reference-addressed, so unrelated/orphan files are never discovered or
 * adopted.</p>
 */
public final class SchematicTemporaryStorageCheckpointStore {
    public static final String DIRECTORY_NAME = "playerengine-schematic-temporary-storage";
    public static final int FORMAT_VERSION = 2;
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    public static final int MAX_TOKENS = 16_384;
    public static final int MAX_TOKEN_BYTES = 1024;
    public static final int MAX_REFERENCE_CHARS = 160;

    private static final int MAGIC = 0x50455453; // PETS
    private static final int DIGEST_BYTES = 32;
    private final Path root;

    /** Exact immutable address of one generation and its SHA-256 content digest. */
    public record SnapshotReference(UUID operationId, long generation, String sha256) {
        public SnapshotReference {
            operationId = Objects.requireNonNull(operationId, "operationId");
            if (generation < 1L) throw new IllegalArgumentException("generation must be positive");
            sha256 = requireDigest(sha256);
        }

        public String token() {
            return operationId + "|" + generation + "|" + sha256;
        }

        public static SnapshotReference parse(String token) {
            if (token == null || token.length() > MAX_REFERENCE_CHARS) {
                throw new IllegalArgumentException("snapshot reference is out of bounds");
            }
            String[] parts = token.split("\\|", -1);
            if (parts.length != 3) throw new IllegalArgumentException("snapshot reference is malformed");
            try {
                return new SnapshotReference(UUID.fromString(parts[0]), Long.parseLong(parts[1]), parts[2]);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("snapshot reference is malformed", invalid);
            }
        }

        private static String requireDigest(String value) {
            Objects.requireNonNull(value, "sha256");
            if (value.length() != DIGEST_BYTES * 2) {
                throw new IllegalArgumentException("snapshot digest is invalid");
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.digit(c, 16) < 0 || Character.toLowerCase(c) != c) {
                    throw new IllegalArgumentException("snapshot digest is not lowercase hex");
                }
            }
            return value;
        }
    }

    /** Bounded ticket value suitable for the root's single serialized child field. */
    public record TicketReference(SnapshotReference snapshot) {
        public TicketReference {
            snapshot = Objects.requireNonNull(snapshot, "snapshot");
            if (snapshot.token().length() > MAX_REFERENCE_CHARS) {
                throw new IllegalArgumentException("ticket reference is out of bounds");
            }
        }

        public TicketReference(UUID operationId, long generation, String sha256) {
            this(new SnapshotReference(operationId, generation, sha256));
        }

        public UUID operationId() { return snapshot.operationId(); }
        public long generation() { return snapshot.generation(); }
        public String sha256() { return snapshot.sha256(); }
        public String token() { return snapshot.token(); }

        public static TicketReference parse(String token) {
            return new TicketReference(SnapshotReference.parse(token));
        }
    }

    /** Immutable decoded snapshot; the list is copied and never backed by mutable store state. */
    public record Snapshot(SnapshotReference reference, List<String> tokens) {
        public Snapshot {
            reference = Objects.requireNonNull(reference, "reference");
            tokens = List.copyOf(boundedTokens(tokens));
        }
    }

    public SchematicTemporaryStorageCheckpointStore(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    /** Opens the fixed, world-owned temporary-storage checkpoint store for one running server. */
    public static SchematicTemporaryStorageCheckpointStore forServer(MinecraftServer server) {
        return new SchematicTemporaryStorageCheckpointStore(
                Objects.requireNonNull(server, "server").getWorldPath(LevelResource.ROOT));
    }

    /**
     * Encodes and atomically promotes one immutable generation. Repeating the same generation
     * with different content creates a different content address; it never overwrites a prior
     * snapshot. The returned ticket is the only address accepted by {@link #load(TicketReference)}.
     */
    public synchronized TicketReference persist(
            UUID operationId,
            long generation,
            List<String> tokens) throws IOException {
        Objects.requireNonNull(operationId, "operationId");
        if (generation < 1L) throw new IllegalArgumentException("generation must be positive");
        List<String> bounded = boundedTokens(tokens);
        byte[] body = encodeBody(operationId, generation, bounded);
        byte[] digest = sha256(body);
        TicketReference reference = new TicketReference(operationId, generation, hex(digest));
        byte[] encoded = encodeEnvelope(body, digest);
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("temporary storage snapshot is too large");
        }
        Path directory = directory(operationId);
        Files.createDirectories(directory);
        Path target = path(reference.snapshot());
        if (Files.exists(target)) {
            Snapshot existing = decode(reference.snapshot(), Files.readAllBytes(target));
            if (!existing.tokens().equals(bounded)) {
                throw new IOException("content-addressed snapshot collision");
            }
            return reference;
        }
        Path staged = directory.resolve("." + generation + "." + UUID.randomUUID() + ".stage");
        try {
            try (FileChannel channel = FileChannel.open(staged,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException alreadyPromoted) {
                Snapshot existing = decode(reference.snapshot(), Files.readAllBytes(target));
                if (!existing.tokens().equals(bounded)) {
                    throw new IOException("content-addressed snapshot collision");
                }
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("atomic snapshot promotion is unavailable", unsupported);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
        return reference;
    }

    /** Exact-reference load. No directory scan or latest-generation inference is performed. */
    public synchronized Optional<Snapshot> load(TicketReference reference) throws IOException {
        Objects.requireNonNull(reference, "reference");
        Path target = path(reference.snapshot());
        if (!Files.exists(target)) return Optional.empty();
        long size = Files.size(target);
        if (size < 1L || size > MAX_BYTES) {
            throw new IllegalArgumentException("temporary storage snapshot size is invalid");
        }
        return Optional.of(decode(reference.snapshot(), Files.readAllBytes(target)));
    }

    /** Convenience exact-reference load from the bounded root ticket field. */
    public synchronized Optional<Snapshot> loadToken(String token) throws IOException {
        return load(TicketReference.parse(token));
    }

    private Path directory(UUID operationId) {
        return root.resolve(DIRECTORY_NAME).resolve(operationId.toString());
    }

    private Path path(SnapshotReference reference) {
        return directory(reference.operationId()).resolve(
                reference.generation() + "-" + reference.sha256() + ".bin");
    }

    private static byte[] encodeBody(UUID operationId, long generation, List<String> values)
            throws IOException {
        ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream();
        try (DataOutputStream body = new DataOutputStream(bodyBytes)) {
            body.writeLong(operationId.getMostSignificantBits());
            body.writeLong(operationId.getLeastSignificantBits());
            body.writeLong(generation);
            body.writeInt(values.size());
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                body.writeInt(bytes.length);
                body.write(bytes);
            }
        }
        return bodyBytes.toByteArray();
    }

    private static byte[] encodeEnvelope(byte[] body, byte[] digest) throws IOException {
        ByteArrayOutputStream resultBytes = new ByteArrayOutputStream();
        try (DataOutputStream result = new DataOutputStream(resultBytes)) {
            result.writeInt(MAGIC);
            result.writeInt(FORMAT_VERSION);
            result.writeInt(body.length);
            result.write(body);
            result.write(digest);
        }
        return resultBytes.toByteArray();
    }

    private static Snapshot decode(SnapshotReference reference, byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < 12 + DIGEST_BYTES || encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("temporary storage snapshot envelope is invalid");
        }
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC || input.readInt() != FORMAT_VERSION) {
                throw new IllegalArgumentException("temporary storage snapshot format is invalid");
            }
            int bodyLength = input.readInt();
            if (bodyLength < 28 || bodyLength > MAX_BYTES - 12 - DIGEST_BYTES
                    || input.available() != bodyLength + DIGEST_BYTES) {
                throw new IllegalArgumentException("temporary storage snapshot body is invalid");
            }
            byte[] body = input.readNBytes(bodyLength);
            byte[] expectedDigest = input.readNBytes(DIGEST_BYTES);
            if (!MessageDigest.isEqual(expectedDigest, sha256(body))
                    || !reference.sha256().equals(hex(expectedDigest))) {
                throw new IllegalArgumentException("temporary storage snapshot digest mismatch");
            }
            try (DataInputStream bodyInput = new DataInputStream(new ByteArrayInputStream(body))) {
                UUID operationId = new UUID(bodyInput.readLong(), bodyInput.readLong());
                long generation = bodyInput.readLong();
                if (!reference.operationId().equals(operationId)
                        || reference.generation() != generation) {
                    throw new IllegalArgumentException("temporary storage snapshot identity drift");
                }
                int count = bodyInput.readInt();
                if (count < 0 || count > MAX_TOKENS) {
                    throw new IllegalArgumentException("temporary storage snapshot token count is invalid");
                }
                List<String> tokens = new ArrayList<>(count);
                for (int index = 0; index < count; index++) {
                    int length = bodyInput.readInt();
                    if (length < 1 || length > MAX_TOKEN_BYTES || length > bodyInput.available()) {
                        throw new IllegalArgumentException("temporary storage snapshot token is invalid");
                    }
                    tokens.add(new String(bodyInput.readNBytes(length), StandardCharsets.UTF_8));
                }
                if (bodyInput.available() != 0) {
                    throw new IllegalArgumentException("temporary storage snapshot trailing bytes");
                }
                return new Snapshot(reference, tokens);
            }
        }
    }

    private static List<String> boundedTokens(List<String> values) {
        Objects.requireNonNull(values, "tokens");
        if (values.size() > MAX_TOKENS) {
            throw new IllegalArgumentException("temporary storage snapshot has too many tokens");
        }
        List<String> result = new ArrayList<>(values.size());
        long encodedBytes = 28L + Integer.BYTES;
        for (String value : values) {
            String token = Objects.requireNonNull(value, "token");
            int bytes = token.getBytes(StandardCharsets.UTF_8).length;
            if (bytes < 1 || bytes > MAX_TOKEN_BYTES) {
                throw new IllegalArgumentException("temporary storage snapshot token is out of bounds");
            }
            encodedBytes = Math.addExact(encodedBytes, Integer.BYTES + bytes);
            if (encodedBytes + 12L + DIGEST_BYTES > MAX_BYTES) {
                throw new IllegalArgumentException("temporary storage snapshot is too large");
            }
            result.add(token);
        }
        return List.copyOf(result);
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 0xf, 16));
            result.append(Character.forDigit(value & 0xf, 16));
        }
        return result.toString();
    }
}
