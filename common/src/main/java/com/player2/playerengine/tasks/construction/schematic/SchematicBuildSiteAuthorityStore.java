package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Durable, immutable sidecar authority for a frozen schematic build site.
 *
 * <p>The sidecar is published before any world or inventory effect.  Its filename is derived from
 * every checkpoint identity component, while the file envelope repeats that key and authenticates
 * the codec bytes.  A forced content file is followed by a forced create-only commit marker; a
 * retry may observe the exact same bytes, while a different authority for the same key is rejected
 * rather than replacing the frozen plan.</p>
 */
public final class SchematicBuildSiteAuthorityStore {
    public static final int STORE_FORMAT_VERSION = 1;
    public static final int MAX_AUTHORITY_BYTES = SchematicBuildSiteSelectionCodec.MAX_BYTES;
    public static final int MAX_SIDECAR_BYTES = MAX_AUTHORITY_BYTES + 4096;
    public static final int MAX_MARKER_BYTES = 4096;
    public static final String DIRECTORY_NAME = "playerengine-schematic-site-authority";
    public static final String REFERENCE_PREFIX = "site_authority:v1:";

    private static final int MAGIC = 0x50455352; // PESR: PlayerEngine Site Reference
    private static final int MARKER_MAGIC = 0x50455343; // PESC: PlayerEngine Site Commit
    private static final int SHA256_HEX_LENGTH = 64;
    private static final int MAX_GENERATION_BYTES = 160;
    private static final int MAX_REFERENCE_TOKEN_BYTES = 160;
    private static final int MAX_ORPHAN_STAGING = 1024;

    private final Path root;

    enum PublicationPhase {
        BEFORE_CONTENT_STAGE_WRITE,
        AFTER_CONTENT_STAGE_WRITE,
        BEFORE_CONTENT_PUBLISH,
        CONTENT_PUBLISHED,
        BEFORE_MARKER_STAGE_WRITE,
        AFTER_MARKER_STAGE_WRITE,
        BEFORE_MARKER_PUBLISH,
        COMMIT_MARKER_PUBLISHED
    }

    @FunctionalInterface
    interface PublicationHook {
        void onPhase(PublicationPhase phase);
    }

    public SchematicBuildSiteAuthorityStore(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    /** Opens the fixed, world-owned site-authority store for one running server. */
    public static SchematicBuildSiteAuthorityStore forServer(MinecraftServer server) {
        return new SchematicBuildSiteAuthorityStore(
                Objects.requireNonNull(server, "server").getWorldPath(LevelResource.ROOT));
    }

    /**
     * All identity fields used by the central checkpoint are part of the sidecar key.  The policy
     * field is stored as a digest because the reference token must remain small enough for a
     * checkpoint field.
     */
    public record Key(
            UUID operationId,
            String catalogGeneration,
            String payloadHash,
            String orientedFingerprint,
            String policyDigest) {
        public Key {
            operationId = Objects.requireNonNull(operationId, "operationId");
            catalogGeneration = boundedToken(catalogGeneration, MAX_GENERATION_BYTES,
                    "catalogGeneration");
            payloadHash = sha256Token(payloadHash, "payloadHash");
            orientedFingerprint = sha256Token(orientedFingerprint, "orientedFingerprint");
            policyDigest = sha256Token(policyDigest, "policyDigest");
        }

        /** Binds a selected authority to the exact task-computed oriented fingerprint. */
        public static Key forAuthority(
                UUID operationId,
                String catalogGeneration,
                SchematicBuildSiteSelectionCodec.Authority authority,
                SchematicCatalogEntry entry,
                String orientedFingerprint) {
            Objects.requireNonNull(authority, "authority");
            Objects.requireNonNull(entry, "entry");
            return new Key(operationId, catalogGeneration, entry.payloadSha256(),
                    orientedFingerprint,
                    authority.identity().policyAuthorityToken());
        }

        /** Digest of the complete key; this is the only part used in the sidecar filename. */
        public String digest() {
            return sha256Hex(keyBytes(this));
        }
    }

    /**
     * Compact durable reference.  Persist the result of {@link #token()} in a bounded checkpoint;
     * on restart reconstruct it with {@link #parse(String, Key)} after rebuilding the key from the
     * checkpoint's operation/catalog/payload/oriented/policy fields.
     */
    public record Reference(Key key, String contentDigest, int byteLength) {
        public Reference {
            key = Objects.requireNonNull(key, "key");
            contentDigest = sha256Token(contentDigest, "contentDigest");
            if (byteLength < 0 || byteLength > MAX_AUTHORITY_BYTES) {
                throw new IllegalArgumentException("authority byte length is out of bounds");
            }
        }

        public String token() {
            return REFERENCE_PREFIX + key.digest() + ":" + contentDigest;
        }

        public String checkpointToken() {
            return token();
        }

        public static Reference parse(String token, Key expectedKey) {
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(expectedKey, "expectedKey");
            if (token.getBytes(StandardCharsets.UTF_8).length > MAX_REFERENCE_TOKEN_BYTES) {
                throw new IllegalArgumentException("site authority reference is too large");
            }
            String prefix = REFERENCE_PREFIX + expectedKey.digest() + ":";
            if (!token.startsWith(prefix) || token.length() != prefix.length() + SHA256_HEX_LENGTH) {
                throw new IllegalArgumentException("site authority reference is malformed");
            }
            return new Reference(expectedKey,
                    token.substring(prefix.length()), 0);
        }
    }

    /** Publishes a complete authority before construction effects are allowed to begin. */
    public Reference persist(
            Key key,
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint) throws IOException {
        return persist(key, authority, entry, expectedOrientedFingerprint, null);
    }

    /**
     * Package-private crash fixture seam.  The hook covers staged writes, create-only publication,
     * and the final marker commit so faults at every durable boundary can be replayed.
     */
    Reference persist(
            Key key,
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint,
            PublicationHook hook) throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(entry, "entry");
        validateBinding(key, authority, entry, expectedOrientedFingerprint);
        byte[] authorityBytes = SchematicBuildSiteSelectionCodec.encode(authority);
        if (authorityBytes.length <= 0 || authorityBytes.length > MAX_AUTHORITY_BYTES) {
            throw new IllegalArgumentException("site authority bytes are out of bounds");
        }
        String contentDigest = sha256Hex(authorityBytes);
        Reference reference = new Reference(key, contentDigest, authorityBytes.length);
        byte[] envelope = encodeEnvelope(key, authorityBytes, contentDigest, authority.digest());
        if (envelope.length > MAX_SIDECAR_BYTES) {
            throw new IllegalArgumentException("site authority sidecar is too large");
        }

        Path directory = sidecarDirectory();
        Path target = path(reference);
        Path marker = markerPath(reference);
        Files.createDirectories(directory);
        Path lockPath = directory.resolve("." + key.digest() + ".lock");
        // FileLock covers competing store instances/processes; the class monitor avoids Java's
        // OverlappingFileLockException for concurrent writers in this JVM.
        synchronized (SchematicBuildSiteAuthorityStore.class) {
            try (FileChannel lockChannel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = lockChannel.lock()) {
                recoverOrphanStagingForKey(key.digest());
                try {
                    Commit existingCommit = recoverPartialPublication(
                            reference, target, marker, envelope, authority.digest());
                    if (existingCommit != null) {
                        return reference;
                    }

                    Path stagedContent = newStagingPath(directory, key.digest(), "stage");
                    try {
                        invoke(hook, PublicationPhase.BEFORE_CONTENT_STAGE_WRITE);
                        writeAndForce(stagedContent, envelope);
                        invoke(hook, PublicationPhase.AFTER_CONTENT_STAGE_WRITE);
                        validateEnvelopeBytes(readBounded(stagedContent, MAX_SIDECAR_BYTES), key,
                                contentDigest, authority.digest(), authorityBytes.length);
                        invoke(hook, PublicationPhase.BEFORE_CONTENT_PUBLISH);
                        publishCreateOnly(stagedContent, target, envelope);
                        invoke(hook, PublicationPhase.CONTENT_PUBLISHED);
                    } finally {
                        Files.deleteIfExists(stagedContent);
                    }

                    byte[] markerBytes = encodeCommit(new Commit(
                            key, contentDigest, authority.digest(), authorityBytes.length));
                    Path stagedMarker = newStagingPath(directory, key.digest(), "commit-stage");
                    try {
                        invoke(hook, PublicationPhase.BEFORE_MARKER_STAGE_WRITE);
                        writeAndForce(stagedMarker, markerBytes);
                        invoke(hook, PublicationPhase.AFTER_MARKER_STAGE_WRITE);
                        verifyCommit(decodeCommit(readBounded(stagedMarker, MAX_MARKER_BYTES)),
                                reference, authority.digest());
                        invoke(hook, PublicationPhase.BEFORE_MARKER_PUBLISH);
                        publishCreateOnly(stagedMarker, marker, markerBytes);
                    } finally {
                        Files.deleteIfExists(stagedMarker);
                    }
                    invoke(hook, PublicationPhase.COMMIT_MARKER_PUBLISHED);
                    verifyCommit(decodeCommit(readBounded(marker, MAX_MARKER_BYTES)), reference,
                            authority.digest());
                    verifyExistingContent(target, envelope);
                    return reference;
                } catch (FileAlreadyExistsException raced) {
                    throw raced;
                }
            }
        }
    }

    /** Loads and verifies the exact sidecar named by a frozen checkpoint reference. */
    public SchematicBuildSiteSelectionCodec.Authority load(
            Reference reference,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint) throws IOException {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(entry, "entry");
        Commit commit = decodeCommit(readBounded(markerPath(reference), MAX_MARKER_BYTES));
        verifyCommit(commit, reference, null);
        byte[] envelopeBytes = readBounded(path(reference), MAX_SIDECAR_BYTES);
        Envelope envelope = decodeEnvelope(envelopeBytes);
        if (!reference.key().equals(envelope.key()) || !reference.key().equals(commit.key())) {
            throw new IllegalArgumentException("site authority key mismatch");
        }
        if (!reference.contentDigest().equals(envelope.contentDigest())
                || !reference.contentDigest().equals(commit.contentDigest())
                || !commit.authorityDigest().equals(envelope.authorityDigest())
                || (reference.byteLength() > 0
                        && reference.byteLength() != commit.authorityByteLength())) {
            throw new IllegalArgumentException("site authority reference mismatch");
        }
        if (commit.authorityByteLength() != envelope.authorityBytes().length) {
            throw new IllegalArgumentException("site authority marker length mismatch");
        }
        String actualContentDigest = sha256Hex(envelope.authorityBytes());
        if (!actualContentDigest.equals(envelope.contentDigest())) {
            throw new IllegalArgumentException("site authority content digest mismatch");
        }
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.decode(envelope.authorityBytes());
        if (!authority.digest().equals(envelope.authorityDigest())) {
            throw new IllegalArgumentException("site authority canonical digest mismatch");
        }
        validateBinding(reference.key(), authority, entry, expectedOrientedFingerprint);
        return authority;
    }

    /** Restart-facing variant that also supplies the task's exact oriented hash transformer result. */
    public SchematicBuildSiteSelectionCodec.Authority load(
            String token,
            Key expectedKey,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint) throws IOException {
        return load(Reference.parse(token, expectedKey), entry, expectedOrientedFingerprint);
    }

    public Path path(Reference reference) {
        Objects.requireNonNull(reference, "reference");
        return sidecarDirectory().resolve(reference.key().digest() + ".bin");
    }

    /** The last-published create-only key-binding marker for a sidecar reference. */
    public Path markerPath(Reference reference) {
        Objects.requireNonNull(reference, "reference");
        return sidecarDirectory().resolve(reference.key().digest() + ".commit");
    }

    /**
     * Removes only bounded, partial staging files while holding the same per-key lock as persist.
     * Final content and commit files are never garbage-collected here: a malformed final artifact,
     * malformed marker, or marker/content mismatch is terminal poison and must remain available for
     * diagnosis rather than being silently rebound to a later authority.  An exact content-only
     * publication is reconciled by the locked persist retry, which has the expected envelope bytes.
     */
    public int recoverOrphanStaging() throws IOException {
        Path directory = sidecarDirectory();
        if (!Files.isDirectory(directory)) return 0;
        int staging = 0;
        java.util.Set<String> keyDigests = new java.util.HashSet<>();
        try (var paths = Files.newDirectoryStream(directory)) {
            for (Path candidate : paths) {
                if (isStagingPath(candidate)) {
                    if (++staging > MAX_ORPHAN_STAGING) {
                        throw new IOException("too many site authority staging files");
                    }
                    keyDigests.add(stagingDigest(candidate));
                }
            }
        }
        int removed = 0;
        for (String digest : keyDigests) {
            Path lockPath = directory.resolve("." + digest + ".lock");
            // The monitor prevents OverlappingFileLockException for concurrent writers in this JVM;
            // the file lock covers another process.  Never delete a stage before both fences hold.
            synchronized (SchematicBuildSiteAuthorityStore.class) {
                try (FileChannel lockChannel = FileChannel.open(lockPath,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock ignored = lockChannel.lock()) {
                    removed += recoverOrphanStagingForKey(digest);
                }
            }
        }
        return removed;
    }

    public Path root() {
        return root;
    }

    private Path sidecarDirectory() {
        return root.resolve(DIRECTORY_NAME);
    }

    private static void validateBinding(
            Key key,
            SchematicBuildSiteSelectionCodec.Authority authority,
            SchematicCatalogEntry entry,
            String expectedOrientedFingerprint) {
        SchematicBuildSiteSelectionCodec.validateAgainstCatalog(
                authority, entry, expectedOrientedFingerprint);
        if (!authority.identity().catalogPayloadSha256().equals(entry.payloadSha256())
                || !key.payloadHash().equals(entry.payloadSha256())) {
            throw new IllegalArgumentException("site authority payload identity mismatch");
        }
        if (!key.policyDigest().equals(authority.identity().policyAuthorityToken())) {
            throw new IllegalArgumentException("site authority policy identity mismatch");
        }
        if (!key.orientedFingerprint().equals(expectedOrientedFingerprint)
                || !authority.orientedFingerprint().equals(expectedOrientedFingerprint)) {
            throw new IllegalArgumentException("site authority oriented identity mismatch");
        }
    }

    private static byte[] encodeEnvelope(
            Key key, byte[] authorityBytes, String contentDigest, String authorityDigest) {
        try {
            byte[] core = envelopeCore(key, authorityBytes, contentDigest, authorityDigest);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(core.length + 80);
            bytes.write(core);
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, sha256Hex(core));
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority envelope", impossible);
        }
    }

    private static byte[] envelopeCore(
            Key key, byte[] authorityBytes, String contentDigest, String authorityDigest) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(authorityBytes.length + 512);
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeInt(MAGIC);
            output.writeInt(STORE_FORMAT_VERSION);
            output.writeLong(key.operationId().getMostSignificantBits());
            output.writeLong(key.operationId().getLeastSignificantBits());
            writeString(output, key.catalogGeneration());
            writeString(output, key.payloadHash());
            writeString(output, key.orientedFingerprint());
            writeString(output, key.policyDigest());
            output.writeInt(authorityBytes.length);
            output.write(authorityBytes);
            writeString(output, contentDigest);
            writeString(output, authorityDigest);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority envelope core", impossible);
        }
    }

    private static Envelope decodeEnvelope(byte[] encoded) {
        try {
            ByteArrayInputStream bytes = new ByteArrayInputStream(encoded);
            DataInputStream input = new DataInputStream(bytes);
            if (input.readInt() != MAGIC || input.readInt() != STORE_FORMAT_VERSION) {
                throw new IllegalArgumentException("unknown site authority store format");
            }
            Key key = new Key(
                    new UUID(input.readLong(), input.readLong()),
                    readString(input, MAX_GENERATION_BYTES, "catalog generation"),
                    readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                            "payload hash"),
                    readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                            "oriented fingerprint"),
                    readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                            "policy digest"));
            int authorityLength = input.readInt();
            if (authorityLength <= 0 || authorityLength > MAX_AUTHORITY_BYTES
                    || authorityLength > bytes.available()) {
                throw new IllegalArgumentException("site authority length is out of bounds");
            }
            byte[] authorityBytes = input.readNBytes(authorityLength);
            if (authorityBytes.length != authorityLength) throw new EOFException("truncated authority");
            String contentDigest = readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                    "content digest");
            String authorityDigest = readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                    "authority digest");
            String envelopeDigest = readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                    "envelope digest");
            if (bytes.available() != 0) throw new IllegalArgumentException("trailing sidecar bytes");
            String expected = sha256Hex(envelopeCore(key, authorityBytes, contentDigest, authorityDigest));
            if (!expected.equals(envelopeDigest)) {
                throw new IllegalArgumentException("site authority envelope digest mismatch");
            }
            return new Envelope(key, authorityBytes, contentDigest, authorityDigest);
        } catch (EOFException malformed) {
            throw new IllegalArgumentException("truncated site authority envelope", malformed);
        } catch (IOException | RuntimeException malformed) {
            if (malformed instanceof IllegalArgumentException illegal) throw illegal;
            throw new IllegalArgumentException("malformed site authority envelope", malformed);
        }
    }

    private static void writeAndForce(Path target, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private static Path newStagingPath(Path directory, String keyDigest, String kind)
            throws IOException {
        String suffix = java.util.UUID.randomUUID().toString();
        Path staged = directory.resolve("." + keyDigest + ".stage-" + kind + "-" + suffix + ".tmp");
        if (Files.exists(staged)) throw new IOException("site authority staging collision");
        return staged;
    }

    /**
     * Reconciles only artifacts for this locked key.  A valid marker is authoritative and is never
     * removed.  Without a marker, only the exact expected envelope is an uncommitted retry artifact
     * and may be removed before publication of the same authority.  Any malformed or different final
     * content/marker is terminal poison and is never deleted or rebound.
     */
    private static Commit recoverPartialPublication(
            Reference reference,
            Path target,
            Path marker,
            byte[] expectedEnvelope,
            String expectedAuthorityDigest) throws IOException {
        boolean markerExists = Files.exists(marker);
        Commit commit = null;
        if (markerExists) {
            byte[] markerBytes;
            try {
                markerBytes = readBounded(marker, MAX_MARKER_BYTES);
            } catch (IOException malformed) {
                throw terminalPoison("site authority commit marker is unreadable", malformed);
            }
            try {
                commit = decodeCommit(markerBytes);
            } catch (RuntimeException malformed) {
                throw terminalPoison("site authority commit marker is malformed", malformed);
            }
            // A readable marker mismatch is a competing/corrupt authority, never an orphan that
            // this retry may replace.
            try {
                verifyCommit(commit, reference, expectedAuthorityDigest);
            } catch (RuntimeException mismatch) {
                throw terminalPoison("site authority commit marker is bound to another authority", mismatch);
            }
        }
        if (commit != null) {
            if (!Files.exists(target)) {
                throw terminalPoison("site authority commit marker has no content", null);
            }
            try {
                verifyExistingContent(target, expectedEnvelope);
            } catch (IOException mismatch) {
                throw terminalPoison("site authority commit marker/content mismatch", mismatch);
            }
            return commit;
        }
        if (Files.exists(target)) {
            verifyUncommittedContentOrReject(target, expectedEnvelope);
            Files.deleteIfExists(target);
        }
        return null;
    }

    private static void verifyUncommittedContentOrReject(Path target, byte[] expected)
            throws IOException {
        try {
            verifyExistingContent(target, expected);
        } catch (IOException mismatch) {
            throw terminalPoison("site authority content is malformed or bound to another authority", mismatch);
        }
    }

    private static IOException terminalPoison(String message, Throwable cause) {
        return cause == null ? new IOException(message) : new IOException(message, cause);
    }

    private static void verifyCommit(
            Commit commit, Reference reference, String expectedAuthorityDigest) {
        if (!reference.key().equals(commit.key())
                || !reference.contentDigest().equals(commit.contentDigest())
                || (reference.byteLength() > 0
                        && reference.byteLength() != commit.authorityByteLength())
                || (expectedAuthorityDigest != null
                        && !expectedAuthorityDigest.equals(commit.authorityDigest()))) {
            throw new IllegalArgumentException("site authority commit marker mismatch");
        }
    }

    private static void verifyExistingContent(Path target, byte[] expected) throws IOException {
        byte[] existing = readBounded(target, MAX_SIDECAR_BYTES);
        if (!Arrays.equals(existing, expected)) {
            throw new IOException("site authority key is already bound to different bytes");
        }
    }

    private static void validateEnvelopeBytes(
            byte[] encoded,
            Key key,
            String contentDigest,
            String authorityDigest,
            int authorityByteLength) {
        Envelope envelope = decodeEnvelope(encoded);
        if (!key.equals(envelope.key())
                || !contentDigest.equals(envelope.contentDigest())
                || !authorityDigest.equals(envelope.authorityDigest())
                || authorityByteLength != envelope.authorityBytes().length
                || !contentDigest.equals(sha256Hex(envelope.authorityBytes()))) {
            throw new IllegalArgumentException("staged site authority content mismatch");
        }
        if (!authorityDigest.equals(
                SchematicBuildSiteSelectionCodec.decode(envelope.authorityBytes()).digest())) {
            throw new IllegalArgumentException("staged site authority digest mismatch");
        }
    }

    /**
     * Publishes an already forced file by an atomic create-only directory entry.  Hard-link creation
     * is used because it cannot replace an existing entry; unsupported providers fail closed and
     * never fall back to a non-atomic move.
     */
    private static void publishCreateOnly(Path staged, Path target, byte[] expected) throws IOException {
        if (Files.exists(target)) {
            verifyExistingContent(target, expected);
            return;
        }
        try {
            Files.createLink(target, staged);
        } catch (FileAlreadyExistsException raced) {
            verifyExistingContent(target, expected);
        }
        verifyExistingContent(target, expected);
        Files.deleteIfExists(staged);
    }

    private static void invoke(PublicationHook hook, PublicationPhase phase) {
        if (hook != null) hook.onPhase(phase);
    }

    private int recoverOrphanStagingForKey(String keyDigest) throws IOException {
        Path directory = sidecarDirectory();
        if (!Files.isDirectory(directory)) return 0;
        String prefix = "." + keyDigest + ".stage-";
        int staging = 0;
        int removed = 0;
        try (var paths = Files.newDirectoryStream(directory)) {
            for (Path candidate : paths) {
                String name = candidate.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(".tmp")) {
                    if (++staging > MAX_ORPHAN_STAGING) {
                        throw new IOException("too many site authority staging files");
                    }
                    if (Files.deleteIfExists(candidate)) removed++;
                }
            }
        }
        return removed;
    }

    private static boolean isStagingPath(Path candidate) {
        String name = candidate.getFileName().toString();
        if (!name.startsWith(".") || !name.endsWith(".tmp")) return false;
        int separator = name.indexOf(".stage-", 1);
        if (separator != 1 + SHA256_HEX_LENGTH) return false;
        String digest = name.substring(1, separator);
        return digest.matches("[0-9a-f]{64}");
    }

    private static String stagingDigest(Path candidate) {
        String name = candidate.getFileName().toString();
        int separator = name.indexOf(".stage-", 1);
        return name.substring(1, separator);
    }

    private static byte[] encodeCommit(Commit commit) {
        try {
            byte[] core = commitCore(commit);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(core.length + 80);
            bytes.write(core);
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, sha256Hex(core));
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority commit marker", impossible);
        }
    }

    private static byte[] commitCore(Commit commit) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeInt(MARKER_MAGIC);
            output.writeInt(STORE_FORMAT_VERSION);
            writeKey(output, commit.key());
            writeString(output, commit.contentDigest());
            writeString(output, commit.authorityDigest());
            output.writeInt(commit.authorityByteLength());
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority commit core", impossible);
        }
    }

    private static Commit decodeCommit(byte[] encoded) {
        try {
            ByteArrayInputStream bytes = new ByteArrayInputStream(encoded);
            DataInputStream input = new DataInputStream(bytes);
            if (input.readInt() != MARKER_MAGIC || input.readInt() != STORE_FORMAT_VERSION) {
                throw new IllegalArgumentException("unknown site authority commit format");
            }
            Key key = readKey(input);
            String contentDigest = readString(input,
                    SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES, "content digest");
            String authorityDigest = readString(input,
                    SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES, "authority digest");
            int authorityByteLength = input.readInt();
            Commit commit = new Commit(key, contentDigest, authorityDigest, authorityByteLength);
            String markerDigest = readString(input,
                    SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES, "commit marker digest");
            if (bytes.available() != 0) throw new IllegalArgumentException("trailing commit marker bytes");
            if (!sha256Hex(commitCore(commit)).equals(markerDigest)) {
                throw new IllegalArgumentException("site authority commit marker digest mismatch");
            }
            return commit;
        } catch (EOFException malformed) {
            throw new IllegalArgumentException("truncated site authority commit marker", malformed);
        } catch (IOException | RuntimeException malformed) {
            if (malformed instanceof IllegalArgumentException illegal) throw illegal;
            throw new IllegalArgumentException("malformed site authority commit marker", malformed);
        }
    }

    private static void writeKey(DataOutputStream output, Key key) throws IOException {
        output.writeLong(key.operationId().getMostSignificantBits());
        output.writeLong(key.operationId().getLeastSignificantBits());
        writeString(output, key.catalogGeneration());
        writeString(output, key.payloadHash());
        writeString(output, key.orientedFingerprint());
        writeString(output, key.policyDigest());
    }

    private static Key readKey(DataInputStream input) throws IOException {
        return new Key(
                new UUID(input.readLong(), input.readLong()),
                readString(input, MAX_GENERATION_BYTES, "catalog generation"),
                readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES, "payload hash"),
                readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES,
                        "oriented fingerprint"),
                readString(input, SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES, "policy digest"));
    }

    private static byte[] readBounded(Path path, int maximum) throws IOException {
        if (maximum <= 0) throw new IllegalArgumentException("invalid bounded read maximum");
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long initialSize = channel.size();
            if (initialSize <= 0 || initialSize > maximum) {
                throw new IOException("site authority sidecar is missing or oversized");
            }
            ByteBuffer buffer = ByteBuffer.allocate(maximum + 1);
            long total = 0;
            while (true) {
                int read = channel.read(buffer);
                if (read < 0) break;
                if (read == 0) continue;
                total += read;
                if (total > maximum) {
                    throw new IOException("site authority sidecar grew beyond bound");
                }
            }
            long finalSize = channel.size();
            if (initialSize != finalSize || total != finalSize) {
                throw new IOException("site authority sidecar size changed");
            }
            buffer.flip();
            byte[] bytes = new byte[(int) total];
            buffer.get(bytes);
            return bytes;
        }
    }

    private static byte[] keyBytes(Key key) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeLong(key.operationId().getMostSignificantBits());
            output.writeLong(key.operationId().getLeastSignificantBits());
            writeString(output, key.catalogGeneration());
            writeString(output, key.payloadHash());
            writeString(output, key.orientedFingerprint());
            writeString(output, key.policyDigest());
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode site authority key", impossible);
        }
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES) {
            throw new IllegalArgumentException("sidecar string is too large");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input, int maximum, String field) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > maximum || length > SchematicBuildSiteSelectionCodec.MAX_STRING_BYTES) {
            throw new IllegalArgumentException(field + " length is out of bounds");
        }
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new EOFException("truncated " + field);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("invalid UTF-8 in " + field, malformed);
        }
    }

    private static String boundedToken(String value, int maximum, String field) {
        Objects.requireNonNull(value, field);
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (value.isBlank() || bytes > maximum) throw new IllegalArgumentException(field + " is out of bounds");
        return value;
    }

    private static String sha256Token(String value, String field) {
        String token = boundedToken(value, SHA256_HEX_LENGTH, field);
        if (token.length() != SHA256_HEX_LENGTH || !token.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be lowercase SHA-256");
        }
        return token;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            result.append(Character.forDigit(unsigned >>> 4, 16));
            result.append(Character.forDigit(unsigned & 0xf, 16));
        }
        return result.toString();
    }

    private record Commit(
            Key key, String contentDigest, String authorityDigest, int authorityByteLength) {
        private Commit {
            key = Objects.requireNonNull(key, "key");
            contentDigest = sha256Token(contentDigest, "content digest");
            authorityDigest = sha256Token(authorityDigest, "authority digest");
            if (authorityByteLength <= 0 || authorityByteLength > MAX_AUTHORITY_BYTES) {
                throw new IllegalArgumentException("authority byte length is out of bounds");
            }
        }
    }

    private record Envelope(
            Key key, byte[] authorityBytes, String contentDigest, String authorityDigest) {
    }
}
