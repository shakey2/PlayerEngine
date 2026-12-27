package com.player2.playerengine.agentic.elliegps;

import java.nio.file.Path;
import java.util.Objects;

/** Immutable authoritative/index paths for one typed EllieGPS storage scope. */
public final class EllieGPSStorageLocation {
    private final EllieGPSStorageScope scope;
    private final Path worldRoot;
    private final Path authoritativeFile;
    private final Path indexDirectory;

    /**
     * Constructed by {@link com.player2.playerengine.player2api.Player2NpcPersistencePaths}; callers
     * should use that class's typed location factory rather than constructing paths themselves.
     */
    public EllieGPSStorageLocation(
            EllieGPSStorageScope scope,
            Path worldRoot,
            Path authoritativeFile,
            Path indexDirectory) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        this.authoritativeFile = Objects.requireNonNull(authoritativeFile, "authoritativeFile")
                .toAbsolutePath().normalize();
        this.indexDirectory = Objects.requireNonNull(indexDirectory, "indexDirectory")
                .toAbsolutePath().normalize();
    }

    public EllieGPSStorageScope scope() {
        return scope;
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public Path authoritativeFile() {
        return authoritativeFile;
    }

    /** Alias matching the existing EllieGPS terminology. */
    public Path waypointsFile() {
        return authoritativeFile;
    }

    public Path indexDirectory() {
        return indexDirectory;
    }

    /** Alias matching the existing path helper. */
    public Path indexDir() {
        return indexDirectory;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof EllieGPSStorageLocation that)) return false;
        return scope.equals(that.scope)
                && worldRoot.equals(that.worldRoot)
                && authoritativeFile.equals(that.authoritativeFile)
                && indexDirectory.equals(that.indexDirectory);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, worldRoot, authoritativeFile, indexDirectory);
    }

    @Override
    public String toString() {
        return "EllieGPSStorageLocation[scope=" + scope.diagnosticLabel() + "]";
    }
}
