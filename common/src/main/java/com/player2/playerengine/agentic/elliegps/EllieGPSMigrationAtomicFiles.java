package com.player2.playerengine.agentic.elliegps;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/** Small canonical atomic-byte primitive shared by migration targets, journals, and receipts. */
public final class EllieGPSMigrationAtomicFiles {
    @FunctionalInterface
    public interface Writer {
        void write(Path target, byte[] bytes) throws IOException;
    }

    private EllieGPSMigrationAtomicFiles() {
    }

    public static Writer productionWriter() {
        return EllieGPSMigrationAtomicFiles::writeAtomically;
    }

    public static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            throw new IOException("ATOMIC_TARGET_PARENT_MISSING");
        }
        Files.createDirectories(parent);
        Path temporary = parent.resolve(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(
                    temporary,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public static byte[] readBytes(Path file) throws IOException {
        return Files.readAllBytes(Objects.requireNonNull(file, "file"));
    }

    public static String sha256(byte[] bytes) {
        return EllieGPSMigrationDocument.sha256(bytes);
    }

    public static String sha256(Path file) throws IOException {
        return sha256(readBytes(file));
    }

    public static byte[] utf8(String text) {
        return Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8);
    }

    /** Deletes only the supplied migration-owned tree; callers must containment-check first. */
    public static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    throw new DeleteTreeException(failure);
                }
            });
        } catch (DeleteTreeException failure) {
            throw failure.ioException;
        }
    }

    private static final class DeleteTreeException extends RuntimeException {
        private final IOException ioException;

        private DeleteTreeException(IOException ioException) {
            this.ioException = ioException;
        }
    }
}
