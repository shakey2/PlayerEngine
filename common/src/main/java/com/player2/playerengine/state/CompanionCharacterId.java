package com.player2.playerengine.state;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Stable, case-sensitive Player2 character identity safe for one filesystem path segment. */
public record CompanionCharacterId(String value) {
    public static final int MAX_CODE_POINTS = 128;
    private static final Set<String> WINDOWS_DEVICE_BASENAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    public CompanionCharacterId {
        value = Objects.requireNonNull(value, "value");
        String rejection = rejectionReason(value);
        if (rejection != null) {
            throw new IllegalArgumentException("invalid companion character id: " + rejection);
        }
    }

    public static CompanionCharacterId of(String value) {
        return new CompanionCharacterId(value);
    }

    public static Optional<CompanionCharacterId> tryParse(String value) {
        try {
            return Optional.of(new CompanionCharacterId(value));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            return Optional.empty();
        }
    }

    public static boolean isValid(String value) {
        return value != null && rejectionReason(value) == null;
    }

    /** Resolves this identity under an owner directory contained by the trusted persistence root. */
    public Path resolveContainedChild(Path trustedPersistenceRoot, Path ownerDirectory)
            throws IOException {
        return resolveContainedChild(trustedPersistenceRoot, ownerDirectory, this);
    }

    /**
     * Fails closed on every existing directory or symlink from the trusted root through the final
     * character directory. Missing descendants are allowed only after all existing ancestors pass.
     */
    public static Path resolveContainedChild(Path trustedPersistenceRoot, Path ownerDirectory,
                                             CompanionCharacterId characterId) throws IOException {
        Objects.requireNonNull(ownerDirectory, "ownerDirectory");
        Objects.requireNonNull(characterId, "characterId");
        Path trustedRoot = Objects.requireNonNull(trustedPersistenceRoot, "trustedPersistenceRoot")
                .toAbsolutePath().normalize();
        Path owner = ownerDirectory.toAbsolutePath().normalize();
        Path child = owner.resolve(characterId.value()).normalize();
        if (!owner.startsWith(trustedRoot) || !owner.equals(child.getParent())
                || !child.startsWith(trustedRoot)) {
            throw new IOException("CHARACTER_PATH_NOT_CONTAINED");
        }
        return requireContainedDirectory(trustedRoot, child);
    }

    /**
     * Validates a directory path before filesystem access without permitting traversal through a link.
     * Missing descendants are allowed only after all existing ancestors pass.
     *
     * @return the absolute, normalized candidate directory
     */
    public static Path requireContainedDirectory(Path trustedPersistenceRoot, Path candidateDirectory)
            throws IOException {
        Path trustedRoot = Objects.requireNonNull(trustedPersistenceRoot, "trustedPersistenceRoot")
                .toAbsolutePath().normalize();
        Path candidate = Objects.requireNonNull(candidateDirectory, "candidateDirectory")
                .toAbsolutePath().normalize();
        if (!candidate.startsWith(trustedRoot)) {
            throw new IOException("CHARACTER_PATH_NOT_CONTAINED");
        }
        if (!requireExistingDirectoryWithoutLink(trustedRoot)) {
            throw new IOException("TRUSTED_PERSISTENCE_ROOT_MISSING");
        }
        Path trustedRealRoot = trustedRoot.toRealPath();
        if (!trustedRealRoot.equals(trustedRoot)) {
            throw new IOException("CHARACTER_PATH_REDIRECT");
        }
        Path cursor = trustedRoot;
        for (Path segment : trustedRoot.relativize(candidate)) {
            cursor = cursor.resolve(segment);
            if (!requireExistingDirectoryWithoutLink(cursor)) break;
            Path expectedRealPath = trustedRealRoot
                    .resolve(trustedRoot.relativize(cursor)).normalize();
            Path actualRealPath = cursor.toRealPath();
            if (!actualRealPath.startsWith(trustedRealRoot)
                    || !actualRealPath.equals(expectedRealPath)) {
                throw new IOException("CHARACTER_PATH_REDIRECT");
            }
        }
        return candidate;
    }

    /**
     * @return true when the path exists as a real directory, false only when it does not exist
     */
    private static boolean requireExistingDirectoryWithoutLink(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return false;
        }
        if (attributes.isSymbolicLink()) {
            throw new IOException("CHARACTER_PATH_SYMLINK");
        }
        if (!attributes.isDirectory()) {
            throw new IOException("CHARACTER_PATH_ANCESTOR_NOT_DIRECTORY");
        }
        return true;
    }

    private static String rejectionReason(String value) {
        int codePoints = value.codePointCount(0, value.length());
        if (codePoints < 1 || codePoints > MAX_CODE_POINTS) return "LENGTH";
        if (value.equals(".") || value.equals("..") || value.contains("..")) return "DOT_DOT";
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0) return "SEPARATOR";
        if (value.endsWith(".") || value.endsWith(" ")) return "TRAILING_DOT_OR_SPACE";
        if (value.codePoints().anyMatch(cp -> Character.isISOControl(cp) || cp == 0)) return "CONTROL";
        if (value.codePoints().anyMatch(cp -> cp == ':' || cp == '*' || cp == '?' || cp == '"'
                || cp == '<' || cp == '>' || cp == '|')) return "WINDOWS_INVALID";
        String basename = value;
        int dot = basename.indexOf('.');
        if (dot >= 0) basename = basename.substring(0, dot);
        if (WINDOWS_DEVICE_BASENAMES.contains(basename.toUpperCase(Locale.ROOT))) return "DEVICE_NAME";
        try {
            Path parsed = Path.of(value);
            if (parsed.isAbsolute() || parsed.getNameCount() != 1 || !parsed.toString().equals(value)) {
                return "NOT_ONE_SEGMENT";
            }
        } catch (RuntimeException invalidPath) {
            return "INVALID_PATH";
        }
        return null;
    }
}
