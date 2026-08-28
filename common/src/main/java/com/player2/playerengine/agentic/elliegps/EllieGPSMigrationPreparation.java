package com.player2.playerengine.agentic.elliegps;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Side-effect-free startup handoff: the migration result and the exact validated global source
 * retained for eager runtime installation.  It prevents startup from reopening a corrupt source via
 * the compatibility loader after migration has already classified it unavailable.
 */
public final class EllieGPSMigrationPreparation {
    private final Path worldRoot;
    private final EllieGPSMigrationResult result;
    private final EllieGPSMigrationDocument retainedDocument;
    private final String retainedSourceHash;
    private final boolean globalSourceReady;

    EllieGPSMigrationPreparation(
            Path worldRoot,
            EllieGPSMigrationResult result,
            EllieGPSMigrationDocument retainedDocument,
            String retainedSourceHash,
            boolean globalSourceReady) {
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        this.result = Objects.requireNonNull(result, "result");
        this.retainedDocument = Objects.requireNonNull(retainedDocument, "retainedDocument");
        this.retainedSourceHash = retainedSourceHash;
        this.globalSourceReady = globalSourceReady;
    }

    public static EllieGPSMigrationPreparation unavailable(Path worldRoot) {
        Path root = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        return new EllieGPSMigrationPreparation(
                root,
                EllieGPSMigrationResult.failed(
                        EllieGPSMigrationResult.FailureReason.SOURCE_UNAVAILABLE, 0, 0, 0, 0),
                EllieGPSMigrationDocument.absent(),
                null,
                false);
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public EllieGPSMigrationResult result() {
        return result;
    }

    /** Defensive raw global document retained after the strict source recheck. */
    public EllieGPSMigrationDocument retainedDocument() {
        return retainedDocument;
    }

    public String retainedSourceHash() {
        return retainedSourceHash;
    }

    public boolean globalSourceReady() {
        return globalSourceReady;
    }

    /** Builds an eager global handle without reopening the source file or invoking quarantine. */
    public EllieGPSRuntimeState createRuntime() {
        EllieGPSStore retained = EllieGPSStore.fromMigrationDocument(worldRoot, retainedDocument);
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(worldRoot, retained);
        if (!globalSourceReady) {
            runtime.markGlobalUnavailable();
        }
        if (!result.successful()) {
            runtime.markScopedMigrationUnavailable();
        }
        return runtime;
    }

    /** Alias for lifecycle callers that pass the world root explicitly. */
    public EllieGPSRuntimeState createRuntime(Path ignoredWorldRoot) {
        return createRuntime();
    }
}
