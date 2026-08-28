package com.player2.playerengine.agentic.elliegps;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Authoritative structure-waypoint lifecycle facade.
 *
 * <p>All mutation methods require an {@link EllieGPSAccess} lease.  The store performs the durable
 * JSON compare-and-set and index synchronization; this service owns the bounded projections and the
 * transition whitelist so callers cannot accidentally turn a normal waypoint update into a
 * lifecycle change.</p>
 */
public final class StructureWaypointService {
    public static final String IN_PROGRESS_DESCRIPTION =
            "Unfinished maximum-level enchanting station, compact two-tier, 15 bookshelves.";
    public static final String COMPLETE_DESCRIPTION =
            "Maximum-level enchanting station, compact two-tier, 15 bookshelves.";
    public static final String IN_PROGRESS_DESCRIPTION_KEY =
            "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.in_progress_description";
    public static final String COMPLETE_DESCRIPTION_KEY =
            "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.completed_description";
    public static final String NONE_REASON = "NONE";

    private StructureWaypointService() {}

    /** Registers the exact in-progress record before the first world/inventory side effect. */
    public static WaypointMutationResult registerInProgress(EllieGPSAccess access, WaypointRecord record) {
        Objects.requireNonNull(access, "access").ensureUsable();
        Objects.requireNonNull(record, "record");
        if (!WaypointTypes.IN_PROGRESS_BUILD.equals(record.type)
                || record.structureData() == null
                || !record.structureData().isSupportedVersion()
                || record.structureData().operationMode() != StructureWaypointData.OperationMode.NEW_BUILD) {
            throw new IllegalArgumentException("registerInProgress requires a supported in-progress structure record");
        }
        return access.upsert(record);
    }

    /** Same-type progress CAS.  Immutable design/site identity is fenced by the store. */
    public static WaypointMutationResult updateProgress(
            EllieGPSAccess access,
            String id,
            StructureWaypointData expectedIdentity,
            StructureWaypointData next) {
        Objects.requireNonNull(access, "access").ensureUsable();
        return access.updateStructureProgress(id, expectedIdentity, next);
    }

    /**
     * Records bounded activity progress without changing the frozen structure identity or type.
     *
     * <p>This is the task-owned checkpoint/status seam for interruptions and terminal failures;
     * COMMIT_PENDING and COMPLETE are deliberately reserved for the two lifecycle methods below.
     * The store still performs the compare-and-set and durable JSON commit.</p>
     */
    public static WaypointMutationResult updateActivity(
            EllieGPSAccess access,
            String id,
            StructureWaypointData expected,
            StructureWaypointData.Activity activity,
            int verifiedCount,
            long gameTime,
            String observedFingerprintSha256,
            String reasonCode) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(activity, "activity");
        if (activity == StructureWaypointData.Activity.COMMIT_PENDING
                || activity == StructureWaypointData.Activity.COMPLETE) {
            throw new IllegalArgumentException("activity update cannot perform a lifecycle promotion");
        }
        if (expected.activity() == StructureWaypointData.Activity.COMMIT_PENDING
                || expected.activity() == StructureWaypointData.Activity.COMPLETE) {
            throw new IllegalArgumentException("activity update cannot overwrite a committed lifecycle state");
        }
        if (verifiedCount < 0 || verifiedCount > expected.plannedLogicalUnitCount()) {
            throw new IllegalArgumentException("verified count is outside the planned unit bound");
        }
        StructureWaypointData next = StructureWaypointData.current(
                expected,
                expected.shortDescriptionSnapshot(),
                expected.shortDescriptionKeySnapshot(),
                expected.lastOperationId(),
                expected.operationMode(),
                activity,
                verifiedCount,
                gameTime,
                observedFingerprintSha256,
                reasonCode);
        return updateProgress(access, id, expected, next);
    }

    /** Durable pre-promotion marker.  The marker is committed before any soft protection write. */
    public static WaypointMutationResult markCommitPending(
            EllieGPSAccess access,
            String id,
            StructureWaypointData expected,
            int verifiedCount,
            long gameTime,
            String observedFingerprintSha256) {
        Objects.requireNonNull(expected, "expected");
        if (verifiedCount != expected.plannedLogicalUnitCount()) {
            throw new IllegalArgumentException("COMMIT_PENDING requires the planned unit count");
        }
        if (expected.activity() != StructureWaypointData.Activity.ACTIVE
                && expected.activity() != StructureWaypointData.Activity.INTERRUPTED) {
            throw new IllegalArgumentException("COMMIT_PENDING requires an active or interrupted in-progress record");
        }
        StructureWaypointData next = StructureWaypointData.current(
                expected,
                expected.shortDescriptionSnapshot(),
                expected.shortDescriptionKeySnapshot(),
                expected.lastOperationId(),
                expected.operationMode(),
                StructureWaypointData.Activity.COMMIT_PENDING,
                verifiedCount,
                gameTime,
                observedFingerprintSha256,
                NONE_REASON);
        return updateProgress(access, id, expected, next);
    }

    /** Guarded same-ID manual-repair reclassification. */
    public static WaypointMutationResult startManualRepair(
            EllieGPSAccess access,
            String id,
            StructureWaypointData expected,
            String operationId,
            int verifiedCount,
            long gameTime,
            String observedFingerprintSha256) {
        Objects.requireNonNull(expected, "expected");
        if (expected.activity() != StructureWaypointData.Activity.COMPLETE) {
            throw new IllegalArgumentException("manual repair requires a completed structure");
        }
        StructureWaypointData next = StructureWaypointData.current(
                expected,
                IN_PROGRESS_DESCRIPTION,
                IN_PROGRESS_DESCRIPTION_KEY,
                operationId,
                StructureWaypointData.OperationMode.MANUAL_REPAIR,
                StructureWaypointData.Activity.ACTIVE,
                verifiedCount,
                gameTime,
                observedFingerprintSha256,
                NONE_REASON);
        return access.reclassifyStructure(
                id, WaypointTypes.MY_STRUCTURE,
                new StructureIdentity(expected), Transition.START_MANUAL_REPAIR, next);
    }

    /** Guarded same-ID completion promotion after exact final verification. */
    public static WaypointMutationResult finishStructure(
            EllieGPSAccess access,
            String id,
            StructureWaypointData expected,
            long gameTime,
            String observedFingerprintSha256) {
        Objects.requireNonNull(expected, "expected");
        if (expected.activity() != StructureWaypointData.Activity.COMMIT_PENDING) {
            throw new IllegalArgumentException("finishStructure requires a durable COMMIT_PENDING marker");
        }
        if (!expected.orientedFingerprintSha256().equals(observedFingerprintSha256)) {
            throw new IllegalArgumentException("finishStructure fingerprint does not match the frozen design");
        }
        StructureWaypointData next = StructureWaypointData.current(
                expected,
                COMPLETE_DESCRIPTION,
                COMPLETE_DESCRIPTION_KEY,
                expected.lastOperationId(),
                expected.operationMode(),
                StructureWaypointData.Activity.COMPLETE,
                expected.plannedLogicalUnitCount(),
                gameTime,
                observedFingerprintSha256,
                NONE_REASON);
        return access.reclassifyStructure(
                id, WaypointTypes.IN_PROGRESS_BUILD,
                new StructureIdentity(expected), Transition.FINISH_STRUCTURE, next);
    }

    /** Build a bounded structure record with the exact canonical anchor as the EllieGPS position. */
    public static WaypointRecord newInProgressRecord(
            String dimension,
            net.minecraft.core.BlockPos navigationAnchor,
            StructureWaypointData data,
            long createdGameTime,
            String origin) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(navigationAnchor, "navigationAnchor");
        Objects.requireNonNull(data, "data");
        if (!data.isSupportedVersion()
                || data.operationMode() != StructureWaypointData.OperationMode.NEW_BUILD
                || data.activity() != StructureWaypointData.Activity.ACTIVE) {
            throw new IllegalArgumentException("new structure record must begin as active NEW_BUILD");
        }
        WaypointRecord record = new WaypointRecord();
        record.schemaVersion = WaypointRecord.WAYPOINT_SCHEMA_VERSION;
        record.dimension = dimension;
        record.pos = new int[] {navigationAnchor.getX(), navigationAnchor.getY(), navigationAnchor.getZ()};
        record.id = WaypointRecord.idFor(dimension, navigationAnchor);
        record.type = WaypointTypes.IN_PROGRESS_BUILD;
        record.description = data.shortDescriptionSnapshot();
        record.keywords = keywords(data);
        record.origin = origin == null || origin.isBlank() ? WaypointRecord.ORIGIN_BOT_PLACED : origin;
        record.stale = false;
        record.createdGameTime = Math.max(0L, createdGameTime);
        record.updatedGameTime = Math.max(0L, createdGameTime);
        record.data = data.copy();
        return record;
    }

    private static List<String> keywords(StructureWaypointData data) {
        Set<String> values = new LinkedHashSet<>();
        values.add("structure");
        values.add("schematic");
        values.add(WaypointTypes.IN_PROGRESS_BUILD);
        values.add(data.catalogId());
        values.add(data.canonicalNameSnapshot());
        values.add(data.shortDescriptionSnapshot());
        return List.copyOf(new ArrayList<>(values));
    }

    public enum Transition { START_MANUAL_REPAIR, FINISH_STRUCTURE }

    /** Immutable design/site identity fence used by store compare-and-set operations. */
    public record StructureIdentity(
            String catalogId,
            int semanticRevision,
            String semanticFingerprintSha256,
            String orientedFingerprintSha256,
            String canonicalNameSnapshot,
            String playerNameKeySnapshot,
            int[] origin,
            int[] navigationAnchor,
            int[] boundsMin,
            int[] boundsMax,
            int[] dimensions,
            String cardinalRotation,
            int plannedLogicalUnitCount) {
        public StructureIdentity {
            Objects.requireNonNull(catalogId, "catalogId");
            Objects.requireNonNull(semanticFingerprintSha256, "semanticFingerprintSha256");
            Objects.requireNonNull(orientedFingerprintSha256, "orientedFingerprintSha256");
            Objects.requireNonNull(canonicalNameSnapshot, "canonicalNameSnapshot");
            Objects.requireNonNull(playerNameKeySnapshot, "playerNameKeySnapshot");
            Objects.requireNonNull(cardinalRotation, "cardinalRotation");
            origin = checked(origin);
            navigationAnchor = checked(navigationAnchor);
            boundsMin = checked(boundsMin);
            boundsMax = checked(boundsMax);
            dimensions = checked(dimensions);
        }

        public StructureIdentity(StructureWaypointData data) {
            this(data.catalogId(), data.semanticRevision(), data.semanticFingerprintSha256(),
                    data.orientedFingerprintSha256(), data.canonicalNameSnapshot(),
                    data.playerNameKeySnapshot(), data.origin(), data.navigationAnchor(),
                    data.boundsMin(), data.boundsMax(), data.dimensions(), data.cardinalRotation(),
                    data.plannedLogicalUnitCount());
        }

        public boolean matches(StructureWaypointData data) {
            return data != null
                    && catalogId.equals(data.catalogId())
                    && semanticRevision == data.semanticRevision()
                    && semanticFingerprintSha256.equals(data.semanticFingerprintSha256())
                    && orientedFingerprintSha256.equals(data.orientedFingerprintSha256())
                    && canonicalNameSnapshot.equals(data.canonicalNameSnapshot())
                    && playerNameKeySnapshot.equals(data.playerNameKeySnapshot())
                    && java.util.Arrays.equals(origin, data.origin())
                    && java.util.Arrays.equals(navigationAnchor, data.navigationAnchor())
                    && java.util.Arrays.equals(boundsMin, data.boundsMin())
                    && java.util.Arrays.equals(boundsMax, data.boundsMax())
                    && java.util.Arrays.equals(dimensions, data.dimensions())
                    && cardinalRotation.equals(data.cardinalRotation())
                    && plannedLogicalUnitCount == data.plannedLogicalUnitCount();
        }

        private static int[] checked(int[] value) {
            Objects.requireNonNull(value, "identity coordinate");
            if (value.length != 3) throw new IllegalArgumentException("identity coordinate must have three values");
            return value.clone();
        }

        @Override public int[] origin() { return origin.clone(); }
        @Override public int[] navigationAnchor() { return navigationAnchor.clone(); }
        @Override public int[] boundsMin() { return boundsMin.clone(); }
        @Override public int[] boundsMax() { return boundsMax.clone(); }
        @Override public int[] dimensions() { return dimensions.clone(); }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof StructureIdentity identity)) return false;
            return semanticRevision == identity.semanticRevision
                    && plannedLogicalUnitCount == identity.plannedLogicalUnitCount
                    && catalogId.equals(identity.catalogId)
                    && semanticFingerprintSha256.equals(identity.semanticFingerprintSha256)
                    && orientedFingerprintSha256.equals(identity.orientedFingerprintSha256)
                    && canonicalNameSnapshot.equals(identity.canonicalNameSnapshot)
                    && playerNameKeySnapshot.equals(identity.playerNameKeySnapshot)
                    && Arrays.equals(origin, identity.origin)
                    && Arrays.equals(navigationAnchor, identity.navigationAnchor)
                    && Arrays.equals(boundsMin, identity.boundsMin)
                    && Arrays.equals(boundsMax, identity.boundsMax)
                    && Arrays.equals(dimensions, identity.dimensions)
                    && cardinalRotation.equals(identity.cardinalRotation);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(catalogId, semanticRevision, semanticFingerprintSha256,
                    orientedFingerprintSha256, canonicalNameSnapshot, playerNameKeySnapshot,
                    cardinalRotation, plannedLogicalUnitCount);
            result = 31 * result + Arrays.hashCode(origin);
            result = 31 * result + Arrays.hashCode(navigationAnchor);
            result = 31 * result + Arrays.hashCode(boundsMin);
            result = 31 * result + Arrays.hashCode(boundsMax);
            return 31 * result + Arrays.hashCode(dimensions);
        }
    }
}
