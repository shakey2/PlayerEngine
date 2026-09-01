package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Bounded terminal result shared by the build root and model/player completion adapters. */
public record SchematicBuildOutcome(
        UUID operationId,
        SchematicBuildTask.OperationMode mode,
        Status status,
        String reasonToken,
        String dimensionId,
        BlockPos origin,
        String rotationToken,
        String catalogRevision,
        String catalogGeneration,
        String payloadHash,
        String semanticFingerprint,
        String orientedFingerprint,
        String finalObservedFingerprint,
        String finalWaypointCategory,
        int completedUnits,
        int totalUnits,
        List<Deficit> deficits,
        List<String> residueTokens,
        List<String> degradationTokens,
        SchematicBuildTruth truth
) {
    public static final int MAX_DEFICITS = 256;
    public static final int MAX_TOKENS = 64;

    public SchematicBuildOutcome(UUID operationId, SchematicBuildTask.OperationMode mode, Status status,
            String reasonToken, String dimensionId, BlockPos origin, String rotationToken,
            String catalogRevision, String catalogGeneration, String payloadHash,
            String semanticFingerprint, String orientedFingerprint, String finalObservedFingerprint,
            String finalWaypointCategory, int completedUnits, int totalUnits, List<Deficit> deficits,
            List<String> residueTokens, List<String> degradationTokens) {
        this(operationId, mode, status, reasonToken, dimensionId, origin, rotationToken,
                catalogRevision, catalogGeneration, payloadHash, semanticFingerprint, orientedFingerprint,
                finalObservedFingerprint, finalWaypointCategory, completedUnits, totalUnits, deficits,
                residueTokens, degradationTokens, SchematicBuildTruth.fromLegacy(operationId,
                        SchematicBuildTruth.Mode.valueOf(mode.name()),
                        SchematicBuildTruth.Status.valueOf(status.name()), reasonToken, dimensionId,
                        new SchematicBuildTruth.Coordinate(origin.getX(), origin.getY(), origin.getZ()),
                        rotationToken, new SchematicBuildTruth.ReviewedStructure(finalWaypointCategory,
                                SchematicFeedback.reasonKey(Status.INTERNAL_FAILURE), catalogRevision,
                                catalogGeneration, payloadHash, semanticFingerprint, orientedFingerprint),
                        completedUnits, totalUnits, residueTokens, degradationTokens));
    }

    public enum Status {
        SUCCESS,
        ALREADY_INTACT,
        PARTIAL,
        RESOURCE_DEFICIT,
        FOREIGN_CONFLICT,
        UNSAFE,
        UNLOADED,
        TIMEOUT,
        CANCELLED,
        PERSISTENCE_FAILURE,
        UNSUPPORTED,
        INTERNAL_FAILURE
    }

    /** Compatibility constructor for callers that only know the pre-recovery outcome shape. */
    public SchematicBuildOutcome(
            UUID operationId,
            SchematicBuildTask.OperationMode mode,
            Status status,
            String reasonToken,
            String dimensionId,
            BlockPos origin,
            String rotationToken,
            String catalogRevision,
            int completedUnits,
            int totalUnits,
            List<Deficit> deficits,
            List<String> residueTokens,
            List<String> degradationTokens) {
        this(operationId, mode, status, reasonToken, dimensionId, origin, rotationToken,
                catalogRevision, "catalog:legacy", "0".repeat(64), "0".repeat(64),
                "0".repeat(64), "0".repeat(64), "waypoint:legacy", completedUnits, totalUnits,
                deficits, residueTokens, degradationTokens);
    }

    public record Deficit(String resourceId, int units, String reasonToken) {
        public Deficit {
            resourceId = token(resourceId, "resourceId");
            if (units < 1 || units > 1_000_000) throw new IllegalArgumentException("deficit units out of bounds");
            reasonToken = token(reasonToken, "reasonToken");
        }
    }

    public SchematicBuildOutcome {
        operationId = Objects.requireNonNull(operationId, "operationId");
        mode = Objects.requireNonNull(mode, "mode");
        status = Objects.requireNonNull(status, "status");
        reasonToken = token(reasonToken, "reasonToken");
        dimensionId = token(dimensionId, "dimensionId");
        origin = Objects.requireNonNull(origin, "origin").immutable();
        rotationToken = token(rotationToken, "rotationToken");
        catalogRevision = token(catalogRevision, "catalogRevision");
        catalogGeneration = token(catalogGeneration, "catalogGeneration");
        payloadHash = token(payloadHash, "payloadHash");
        semanticFingerprint = token(semanticFingerprint, "semanticFingerprint");
        orientedFingerprint = token(orientedFingerprint, "orientedFingerprint");
        finalObservedFingerprint = token(finalObservedFingerprint, "finalObservedFingerprint");
        finalWaypointCategory = token(finalWaypointCategory, "finalWaypointCategory");
        if (completedUnits < 0 || totalUnits < completedUnits || totalUnits > 65_536) {
            throw new IllegalArgumentException("unit counts out of bounds");
        }
        Objects.requireNonNull(deficits, "deficits");
        if (deficits.size() > MAX_DEFICITS) throw new IllegalArgumentException("too many deficits");
        deficits = List.copyOf(deficits);
        residueTokens = checkedTokens(residueTokens, "residueTokens");
        degradationTokens = checkedTokens(degradationTokens, "degradationTokens");
        truth = Objects.requireNonNull(truth);
        if (!operationId.equals(truth.operationId())
                || truth.mode() != SchematicBuildTruth.Mode.valueOf(mode.name())
                || truth.status() != SchematicBuildTruth.Status.valueOf(status.name())
                || !reasonToken.equals(truth.reasonToken())
                || !dimensionId.equals(truth.dimensionId())
                || origin.getX() != truth.origin().x()
                || origin.getY() != truth.origin().y()
                || origin.getZ() != truth.origin().z()
                || !rotationToken.equals(truth.rotationToken())
                || !catalogRevision.equals(truth.structure().catalogRevision())
                || !catalogGeneration.equals(truth.structure().catalogGeneration())
                || !payloadHash.equals(truth.structure().payloadHash())
                || !semanticFingerprint.equals(truth.structure().semanticFingerprint())
                || !orientedFingerprint.equals(truth.structure().orientedFingerprint())
                || completedUnits != truth.completedLogicalUnits()
                || totalUnits != truth.totalLogicalUnits()
                || !residueTokens.equals(truth.residueTokens())
                || !degradationTokens.equals(truth.degradationTokens())) {
            throw new IllegalArgumentException("schematic terminal truth drift");
        }
    }

    public boolean successful() {
        return truth.status() == SchematicBuildTruth.Status.SUCCESS
                || truth.status() == SchematicBuildTruth.Status.ALREADY_INTACT;
    }

    public boolean terminal() { return true; }

    public String controlledReason() { return truth.reasonToken(); }

    public static SchematicBuildOutcome success(
            UUID operationId, SchematicBuildTask.OperationMode mode, String dimensionId,
            BlockPos origin, String rotationToken, String revision, int completed, int total) {
        return new SchematicBuildOutcome(operationId, mode, Status.SUCCESS, "complete", dimensionId,
                origin, rotationToken, revision, "catalog:legacy", "0".repeat(64), "0".repeat(64),
                "0".repeat(64), "0".repeat(64), "waypoint:legacy", completed, total,
                List.of(), List.of(), List.of());
    }

    public static SchematicBuildOutcome alreadyIntact(
            UUID operationId, SchematicBuildTask.OperationMode mode, String dimensionId,
            BlockPos origin, String rotationToken, String revision, int total) {
        return new SchematicBuildOutcome(operationId, mode, Status.ALREADY_INTACT, "already_intact", dimensionId,
                origin, rotationToken, revision, "catalog:legacy", "0".repeat(64), "0".repeat(64),
                "0".repeat(64), "0".repeat(64), "waypoint:legacy", total, total,
                List.of(), List.of(), List.of());
    }

    public static SchematicBuildOutcome failure(
            UUID operationId, SchematicBuildTask.OperationMode mode, Status status, String reason,
            String dimensionId, BlockPos origin, String rotationToken, String revision,
            int completed, int total, List<Deficit> deficits, List<String> residue, List<String> degradation) {
        if (status == Status.SUCCESS || status == Status.ALREADY_INTACT) {
            throw new IllegalArgumentException("failure outcome requires a failure status");
        }
        return new SchematicBuildOutcome(operationId, mode, status, reason, dimensionId, origin,
                rotationToken, revision, "catalog:legacy", "0".repeat(64), "0".repeat(64),
                "0".repeat(64), "0".repeat(64), "waypoint:legacy", completed, total,
                deficits, residue, degradation);
    }

    private static List<String> checkedTokens(List<String> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > MAX_TOKENS) throw new IllegalArgumentException(field + " exceeds bound");
        return values.stream().map(value -> token(value, field + " entry")).distinct().toList();
    }

    private static String token(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > 128 || !value.matches("[A-Za-z0-9_.:/@-]+")) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }
}
