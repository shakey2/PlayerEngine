package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.state.CompanionCharacterId;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Containment and deterministic identity policy for migration.
 *
 * <p>Directory names are treated as untrusted input.  Enumeration follows direct children only,
 * rejects links/junction redirects, and resolves every accepted identity through the typed Lane A
 * persistence location factory.</p>
 */
public final class EllieGPSMigrationPathPolicy {
    private EllieGPSMigrationPathPolicy() {
    }

    /** One snapshot identity eligible for this migration attempt. */
    public record Identity(
            UUID ownerUuid,
            CompanionCharacterId characterId,
            Path characterDirectory,
            EllieGPSStorageLocation location) {
        public Identity {
            ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
            characterId = Objects.requireNonNull(characterId, "characterId");
            characterDirectory = Objects.requireNonNull(characterDirectory, "characterDirectory")
                    .toAbsolutePath().normalize();
            location = Objects.requireNonNull(location, "location");
        }

        public EllieGPSStorageScope scope() {
            return EllieGPSStorageScope.scoped(ownerUuid, characterId);
        }

        public String canonicalScope() {
            return EllieGPSMigrationPathPolicy.canonicalScope(ownerUuid, characterId);
        }
    }

    /**
     * Enumerates only direct persisted owner/character directories that pass canonical identity and
     * no-link containment checks.  Invalid entries are ignored deliberately; callers receive the
     * bounded deterministic snapshot, not arbitrary filesystem diagnostics.
     */
    public static List<Identity> enumerate(Path worldRoot) {
        Path trustedRoot = normalize(worldRoot);
        Path persistenceRoot = Player2NpcPersistencePaths.persistentDataRoot(trustedRoot);
        Path ownersRoot = Player2NpcPersistencePaths.ownersRoot(trustedRoot);
        if (!isRealDirectory(persistenceRoot, trustedRoot)
                || !isRealDirectory(ownersRoot, trustedRoot)) {
            return List.of();
        }

        ArrayList<Identity> identities = new ArrayList<>();
        try (DirectoryStream<Path> owners = Files.newDirectoryStream(ownersRoot)) {
            for (Path ownerDirectory : owners) {
                String ownerName = ownerDirectory.getFileName() == null
                        ? "" : ownerDirectory.getFileName().toString();
                UUID owner;
                try {
                    owner = UUID.fromString(ownerName);
                } catch (RuntimeException invalidUuid) {
                    continue;
                }
                if (!owner.toString().equals(ownerName)
                        || !isRealDirectory(ownerDirectory, trustedRoot)) {
                    continue;
                }
                enumerateCharacters(trustedRoot, owner, ownerDirectory, identities);
            }
        } catch (IOException ignored) {
            return List.of();
        }
        identities.sort(Comparator
                .comparing((Identity identity) -> identity.ownerUuid().toString())
                .thenComparing(identity -> identity.characterId().value()));
        return List.copyOf(identities);
    }

    private static void enumerateCharacters(
            Path trustedRoot,
            UUID owner,
            Path ownerDirectory,
            List<Identity> output) {
        try (DirectoryStream<Path> characters = Files.newDirectoryStream(ownerDirectory)) {
            for (Path characterDirectory : characters) {
                String characterName = characterDirectory.getFileName() == null
                        ? "" : characterDirectory.getFileName().toString();
                CompanionCharacterId character = CompanionCharacterId.tryParse(characterName).orElse(null);
                if (character == null || !isRealDirectory(characterDirectory, trustedRoot)) {
                    continue;
                }
                try {
                    EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(owner, character);
                    EllieGPSStorageLocation location =
                            Player2NpcPersistencePaths.ellieGpsStorageLocation(trustedRoot, scope);
                    // Resolve once more so an existing elliegps directory cannot redirect outside root.
                    if (!isSafePath(location.authoritativeFile(), trustedRoot)
                            || !isSafePath(location.indexDirectory(), trustedRoot)) {
                        continue;
                    }
                    output.add(new Identity(owner, character, characterDirectory, location));
                } catch (RuntimeException invalidPath) {
                    // The directory itself is valid, but a link/redirect in its existing descendants
                    // makes it ineligible.  Ignore it without exposing the path or exception detail.
                }
            }
        } catch (IOException ignored) {
            // A disappearing owner directory is simply absent from this deterministic snapshot.
        }
    }

    /** Returns true only for an existing real directory whose real path remains under the root. */
    public static boolean isRealDirectory(Path candidate, Path trustedRoot) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(
                    candidate, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isSymbolicLink()) {
                return false;
            }
            return isSafePath(candidate, trustedRoot);
        } catch (IOException | RuntimeException invalid) {
            return false;
        }
    }

    /**
     * Checks all existing path components without following links.  Missing descendants are allowed
     * for an eventual target file, but any existing component must be a real directory/file inside
     * the trusted root.
     */
    public static boolean isSafePath(Path candidate, Path trustedRoot) {
        try {
            Path root = normalize(trustedRoot);
            Path normalized = normalize(candidate);
            if (!normalized.startsWith(root)) {
                return false;
            }
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Path rootReal = root.toRealPath();
            if (!rootReal.equals(root)) {
                return false;
            }
            Path cursor = root;
            for (Path segment : root.relativize(normalized)) {
                cursor = cursor.resolve(segment);
                if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                    break;
                }
                BasicFileAttributes attributes = Files.readAttributes(
                        cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink()) {
                    return false;
                }
                Path actual = cursor.toRealPath();
                Path expected = rootReal.resolve(root.relativize(cursor)).normalize();
                if (!actual.startsWith(rootReal) || !actual.equals(expected)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException invalid) {
            return false;
        }
    }

    /** Returns canonical scope text used in the receipt digest and journal. */
    public static String canonicalScope(UUID ownerUuid, CompanionCharacterId characterId) {
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        Objects.requireNonNull(characterId, "characterId");
        return ownerUuid.toString().toLowerCase(Locale.ROOT) + "\u0000" + characterId.value();
    }

    /** Returns SHA-256 over sorted {@code owner + NUL + character + LF} entries. */
    public static String scopeDigest(List<Identity> identities) {
        Objects.requireNonNull(identities, "identities");
        ArrayList<String> scopes = new ArrayList<>(identities.size());
        for (Identity identity : identities) {
            scopes.add(canonicalScope(identity.ownerUuid(), identity.characterId()));
        }
        scopes.sort(String::compareTo);
        StringBuilder material = new StringBuilder();
        for (String scope : scopes) {
            material.append(scope).append('\n');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Path normalize(Path path) {
        return Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    }
}
