package com.player2.playerengine.tasks.construction.schematic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/**
 * Immutable root checkpoint.  It contains only frozen identity and bounded receipts; child Task
 * instances, ItemStacks, serialized payloads, and disk paths are intentionally absent.
 */
public record SchematicBuildCheckpoint(
        int checkpointVersion,
        UUID operationId,
        SchematicBuildTask.OperationMode mode,
        SchematicBuildTask.Phase phase,
        String dimensionId,
        BlockPos origin,
        String rotationToken,
        String dimensionsToken,
        String catalogRevision,
        String catalogGeneration,
        String payloadHash,
        String semanticHash,
        String orientedHash,
        String finalObservedFingerprint,
        String waypointId,
        String waypointType,
        String waypointIdentity,
        String waypointProgress,
        String frozenSettingsToken,
        String policyAuthorityToken,
        List<String> shoppingState,
        List<String> claimState,
        List<String> custodyState,
        List<String> temporaryStorageState,
        String callbackSettlementAuthority,
        String terminalSettlementAuthority,
        List<String> actionPlan,
        List<String> scaffoldPlan,
        boolean scaffoldPlanFrozenEmpty,
        boolean admissionComplete,
        String prestateClosureDigest,
        String activeStepId,
        UUID attemptId,
        int cursor,
        int repairPass,
        int noProgressRepeats,
        long hardDeadlineEpochMs,
        long remainingActiveTickBudget,
        List<UnitReceipt> settledReceipts,
        PendingReceipt pendingReceipt,
        List<String> ownedScaffold,
        List<String> plannedScaffold,
        boolean commitPending
) {
    public static final int CURRENT_VERSION = 3;
    /** A unit may produce a clear receipt, a placement receipt, and scaffold receipts. */
    public static final int MAX_RECEIPTS = 262_144;
    public static final int MAX_SCAFFOLD = 4_096;

    /** Compatibility constructor for fixtures that do not exercise retry caps. */
    public SchematicBuildCheckpoint(
            int checkpointVersion,
            UUID operationId,
            SchematicBuildTask.OperationMode mode,
            SchematicBuildTask.Phase phase,
            String dimensionId,
            BlockPos origin,
            String rotationToken,
            String dimensionsToken,
            String catalogRevision,
            String semanticHash,
            String orientedHash,
            String activeStepId,
            UUID attemptId,
            int cursor,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            List<UnitReceipt> settledReceipts,
            PendingReceipt pendingReceipt,
            List<String> ownedScaffold,
            boolean commitPending) {
        // The pre-recovery constructor was versioned as v1.  Its values are expanded into the
        // current bounded root schema; retaining a caller's v1 marker here would make a valid
        // compatibility fixture fail the v2 canonical constructor before it can be upgraded.
        this(checkpointVersion == 1 ? CURRENT_VERSION : checkpointVersion,
                operationId, mode, phase, dimensionId, origin, rotationToken,
                dimensionsToken, catalogRevision, "catalog:legacy", "0".repeat(64), semanticHash,
                orientedHash, "0".repeat(64), "waypoint:legacy", "unknown", "identity:legacy",
                "progress:unknown", "settings:legacy", "policy:legacy", List.of(), List.of(),
                List.of(), List.of(), "callback:legacy", "terminal:legacy", List.of(), List.of(),
                false, false, "clear:legacy", activeStepId,
                attemptId, cursor, 0, 0, hardDeadlineEpochMs, remainingActiveTickBudget,
                settledReceipts, pendingReceipt, ownedScaffold, List.of(), commitPending);
    }

    public record ClosureMemberIdentity(
            String closureId,
            String closureDigest,
            String memberId,
            int memberIndex,
            int memberCount) {
        public ClosureMemberIdentity {
            if (boundedToken(closureId) || boundedToken(closureDigest) || boundedToken(memberId)) {
                throw new IllegalArgumentException("invalid closure member identity");
            }
            if (memberIndex < 0 || memberCount <= 0 || memberIndex >= memberCount) {
                throw new IllegalArgumentException("invalid closure member identity");
            }
        }

        private static boolean boundedToken(String value) {
            return value == null || value.isBlank() || value.length() > 128
                    || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        }
    }

    /** Stable token-safe receipt key; the full closure identity remains authoritative metadata. */
    static String prestateUnitId(ClosureMemberIdentity identity, BlockPos target) {
        Objects.requireNonNull(identity, "prestate closure identity");
        Objects.requireNonNull(target, "prestate receipt target");
        return "prestate_clear_" + identity.memberIndex() + '_'
                + target.getX() + '_' + target.getY() + '_' + target.getZ();
    }

    /** Typed durable identity for one placement-only member of a frozen support path. */
    public record ScaffoldSupportIdentity(
            String pathDigest,
            String dependentAction,
            int pathIndex,
            int pathLength,
            SchematicScaffoldFeasibility.SupportLifetime lifetime) {
        public ScaffoldSupportIdentity {
            pathDigest = token(pathDigest, "scaffold path digest");
            dependentAction = token(dependentAction, "scaffold dependent action");
            if (!pathDigest.matches("[0-9a-f]{64}")
                    || pathIndex < 0 || pathLength <= 0 || pathIndex >= pathLength
                    || lifetime != SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY) {
                throw new IllegalArgumentException("invalid scaffold support identity");
            }
        }

        public String unitId() {
            return "scaffold:" + pathDigest + ":" + pathIndex;
        }
    }

    public record UnitReceipt(
            int sequence,
            String unitId,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            int itemUnits,
            boolean worldApplied,
            boolean itemDebited,
            ClosureMemberIdentity closureMember,
            ScaffoldSupportIdentity scaffoldSupport
    ) {
        public UnitReceipt(int sequence, String unitId, BlockPos target,
                           String beforeFingerprint, String afterFingerprint, int itemUnits,
                           boolean worldApplied, boolean itemDebited) {
            this(sequence, unitId, target, beforeFingerprint, afterFingerprint, itemUnits,
                    worldApplied, itemDebited, null, null);
        }

        public UnitReceipt(int sequence, String unitId, BlockPos target,
                           String beforeFingerprint, String afterFingerprint, int itemUnits,
                           boolean worldApplied, boolean itemDebited,
                           ClosureMemberIdentity closureMember) {
            this(sequence, unitId, target, beforeFingerprint, afterFingerprint, itemUnits,
                    worldApplied, itemDebited, closureMember, null);
        }

        public UnitReceipt {
            if (sequence < 0 || sequence >= MAX_RECEIPTS) throw new IllegalArgumentException("receipt sequence out of bounds");
            unitId = token(unitId, "unitId");
            target = Objects.requireNonNull(target, "target").immutable();
            beforeFingerprint = token(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = token(afterFingerprint, "afterFingerprint");
            if (itemUnits < 0 || itemUnits > VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT) {
                throw new IllegalArgumentException("receipt item units out of bounds");
            }
            if (!worldApplied && itemDebited) throw new IllegalArgumentException("debit without world receipt");
            if (itemUnits == 0 && itemDebited) throw new IllegalArgumentException("zero-unit debit receipt");
            if (closureMember != null && !prestateUnitId(closureMember, target).equals(unitId)) {
                throw new IllegalArgumentException("receipt closure member does not match unit");
            }
            if (scaffoldSupport != null && !scaffoldSupport.unitId().equals(unitId)) {
                throw new IllegalArgumentException("receipt scaffold support does not match unit");
            }
            if (closureMember != null && scaffoldSupport != null) {
                throw new IllegalArgumentException("receipt cannot own two mutation identities");
            }
        }
    }

    public record PendingReceipt(
            int sequence,
            String unitId,
            BlockPos target,
            String expectedAfterFingerprint,
            int expectedItemUnits,
            int itemCountBefore,
            boolean worldApplied,
            boolean itemDebited,
            ClosureMemberIdentity closureMember,
            ScaffoldSupportIdentity scaffoldSupport,
            String expectedBeforeFingerprint
    ) {
        public PendingReceipt(int sequence, String unitId, BlockPos target,
                              String expectedAfterFingerprint, int expectedItemUnits,
                              int itemCountBefore, boolean worldApplied, boolean itemDebited) {
            this(sequence, unitId, target, expectedAfterFingerprint, expectedItemUnits,
                    itemCountBefore, worldApplied, itemDebited, null, null, "");
        }

        public PendingReceipt(int sequence, String unitId, BlockPos target,
                              String expectedAfterFingerprint, int expectedItemUnits,
                              int itemCountBefore, boolean worldApplied, boolean itemDebited,
                              ClosureMemberIdentity closureMember, String expectedBeforeFingerprint) {
            this(sequence, unitId, target, expectedAfterFingerprint, expectedItemUnits,
                    itemCountBefore, worldApplied, itemDebited, closureMember, null,
                    expectedBeforeFingerprint);
        }

        public PendingReceipt {
            if (sequence < 0 || sequence >= MAX_RECEIPTS) throw new IllegalArgumentException("pending sequence out of bounds");
            unitId = token(unitId, "unitId");
            target = Objects.requireNonNull(target, "target").immutable();
            expectedAfterFingerprint = token(expectedAfterFingerprint, "expectedAfterFingerprint");
            expectedBeforeFingerprint = Objects.requireNonNull(
                    expectedBeforeFingerprint, "expectedBeforeFingerprint");
            if (!expectedBeforeFingerprint.isEmpty()) {
                expectedBeforeFingerprint = token(expectedBeforeFingerprint, "expectedBeforeFingerprint");
            }
            if (expectedItemUnits < 0
                    || expectedItemUnits > VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT
                    || itemCountBefore < 0) {
                throw new IllegalArgumentException("pending receipt item bounds");
            }
            if (expectedItemUnits == 0 && itemDebited) {
                throw new IllegalArgumentException("zero-unit pending debit");
            }
            if (itemDebited && !worldApplied) {
                // This is a valid split-effect checkpoint and is reconciled as a material deficit.
            }
            if (closureMember != null && !prestateUnitId(closureMember, target).equals(unitId)) {
                throw new IllegalArgumentException("pending closure member does not match unit");
            }
            if (scaffoldSupport != null && !scaffoldSupport.unitId().equals(unitId)) {
                throw new IllegalArgumentException("pending scaffold support does not match unit");
            }
            if (closureMember != null && scaffoldSupport != null) {
                throw new IllegalArgumentException("pending receipt cannot own two mutation identities");
            }
        }
    }

    public SchematicBuildCheckpoint {
        if (checkpointVersion < 1 || checkpointVersion > CURRENT_VERSION) {
            throw new IllegalArgumentException("unsupported schematic checkpoint version");
        }
        checkpointVersion = CURRENT_VERSION;
        operationId = Objects.requireNonNull(operationId, "operationId");
        mode = Objects.requireNonNull(mode, "mode");
        phase = Objects.requireNonNull(phase, "phase");
        dimensionId = token(dimensionId, "dimensionId");
        origin = Objects.requireNonNull(origin, "origin").immutable();
        rotationToken = token(rotationToken, "rotationToken");
        dimensionsToken = token(dimensionsToken, "dimensionsToken");
        catalogRevision = token(catalogRevision, "catalogRevision");
        catalogGeneration = token(catalogGeneration, "catalogGeneration");
        payloadHash = token(payloadHash, "payloadHash");
        semanticHash = token(semanticHash, "semanticHash");
        orientedHash = token(orientedHash, "orientedHash");
        finalObservedFingerprint = token(finalObservedFingerprint, "finalObservedFingerprint");
        waypointId = waypointToken(waypointId, "waypointId");
        waypointType = token(waypointType, "waypointType");
        waypointIdentity = waypointToken(waypointIdentity, "waypointIdentity");
        waypointProgress = token(waypointProgress, "waypointProgress");
        frozenSettingsToken = token(frozenSettingsToken, "frozenSettingsToken");
        policyAuthorityToken = token(policyAuthorityToken, "policyAuthorityToken");
        shoppingState = checkedState(shoppingState, "shoppingState");
        claimState = checkedState(claimState, "claimState");
        custodyState = checkedState(custodyState, "custodyState");
        SchematicPlacementObstruction.validateCheckpoint(custodyState, hardDeadlineEpochMs);
        temporaryStorageState = checkedState(temporaryStorageState, "temporaryStorageState");
        callbackSettlementAuthority = token(callbackSettlementAuthority,
                "callbackSettlementAuthority");
        terminalSettlementAuthority = token(terminalSettlementAuthority,
                "terminalSettlementAuthority");
        actionPlan = checkedState(actionPlan, "actionPlan");
        scaffoldPlan = checkedState(scaffoldPlan, "scaffoldPlan");
        prestateClosureDigest = token(prestateClosureDigest, "prestateClosureDigest");
        if (scaffoldPlanFrozenEmpty && !scaffoldPlan.isEmpty()) {
            throw new IllegalArgumentException("frozen-empty scaffold plan contains positions");
        }
        activeStepId = token(activeStepId, "activeStepId");
        attemptId = Objects.requireNonNull(attemptId, "attemptId");
        if (cursor < 0 || cursor > MAX_RECEIPTS) throw new IllegalArgumentException("checkpoint cursor out of bounds");
        if (repairPass < 0 || repairPass > SchematicBuildTask.MAX_REPAIR_PASSES
                || noProgressRepeats < 0 || noProgressRepeats > 64) {
            throw new IllegalArgumentException("checkpoint retry bounds out of bounds");
        }
        if (hardDeadlineEpochMs <= 0L || remainingActiveTickBudget < 0L) {
            throw new IllegalArgumentException("checkpoint deadline/budget out of bounds");
        }
        Objects.requireNonNull(settledReceipts, "settledReceipts");
        if (settledReceipts.size() > MAX_RECEIPTS) throw new IllegalArgumentException("too many settled receipts");
        List<UnitReceipt> sorted = new ArrayList<>(settledReceipts);
        sorted.sort(Comparator.comparingInt(UnitReceipt::sequence).thenComparing(UnitReceipt::unitId));
        for (int i = 1; i < sorted.size(); i++) {
            UnitReceipt previous = sorted.get(i - 1);
            UnitReceipt current = sorted.get(i);
            if (previous.sequence() == current.sequence()) {
                throw new IllegalArgumentException("ambiguous receipt sequence");
            }
        }
        settledReceipts = List.copyOf(sorted);
        if (pendingReceipt != null && settledReceipts.stream().anyMatch(receipt ->
                receipt.sequence() == pendingReceipt.sequence())) {
            throw new IllegalArgumentException("pending receipt duplicates settled sequence");
        }
        Objects.requireNonNull(ownedScaffold, "ownedScaffold");
        if (ownedScaffold.size() > MAX_SCAFFOLD) throw new IllegalArgumentException("too much scaffold");
        ownedScaffold = ownedScaffold.stream().map(value -> token(value, "ownedScaffold"))
                .distinct().sorted().toList();
        Objects.requireNonNull(plannedScaffold, "plannedScaffold");
        if (plannedScaffold.size() > MAX_SCAFFOLD) throw new IllegalArgumentException("too much planned scaffold");
        plannedScaffold = plannedScaffold.stream().map(value -> token(value, "plannedScaffold"))
                .distinct().sorted().toList();
    }

    public boolean sameRoot(SchematicBuildCheckpoint other) {
        return other != null && operationId.equals(other.operationId)
                && mode == other.mode && dimensionId.equals(other.dimensionId)
                && origin.equals(other.origin) && rotationToken.equals(other.rotationToken)
                && dimensionsToken.equals(other.dimensionsToken)
                && catalogRevision.equals(other.catalogRevision)
                && catalogGeneration.equals(other.catalogGeneration)
                && payloadHash.equals(other.payloadHash)
                && semanticHash.equals(other.semanticHash) && orientedHash.equals(other.orientedHash)
                && waypointId.equals(other.waypointId) && waypointType.equals(other.waypointType)
                && waypointIdentity.equals(other.waypointIdentity)
                && waypointProgress.equals(other.waypointProgress)
                && frozenSettingsToken.equals(other.frozenSettingsToken)
                && policyAuthorityToken.equals(other.policyAuthorityToken)
                && actionPlan.equals(other.actionPlan)
                && scaffoldPlan.equals(other.scaffoldPlan)
                && (prestateClosureDigest.equals(other.prestateClosureDigest)
                || legacyClosureDigest(prestateClosureDigest)
                || legacyClosureDigest(other.prestateClosureDigest))
                && scaffoldPlanFrozenEmpty == other.scaffoldPlanFrozenEmpty;
    }

    private static boolean legacyClosureDigest(String value) {
        return "clear:legacy".equals(value) || "clear:recovered".equals(value);
    }

    public SchematicBuildCheckpoint withPhase(SchematicBuildTask.Phase nextPhase, int nextCursor,
                                               long nextRemainingBudget, UUID nextAttemptId,
                                               List<UnitReceipt> nextReceipts, PendingReceipt nextPending) {
        if (nextRemainingBudget > remainingActiveTickBudget) {
            throw new IllegalArgumentException("checkpoint active budget increased");
        }
        return new SchematicBuildCheckpoint(CURRENT_VERSION, operationId, mode, nextPhase, dimensionId,
                origin, rotationToken, dimensionsToken, catalogRevision, catalogGeneration, payloadHash,
                semanticHash, orientedHash, finalObservedFingerprint, waypointId, waypointType,
                waypointIdentity, waypointProgress, frozenSettingsToken, policyAuthorityToken,
                shoppingState, claimState, custodyState, temporaryStorageState,
                callbackSettlementAuthority, terminalSettlementAuthority, actionPlan, scaffoldPlan,
                scaffoldPlanFrozenEmpty, admissionComplete, prestateClosureDigest, activeStepId,
                nextAttemptId, nextCursor, repairPass, noProgressRepeats,
                hardDeadlineEpochMs, nextRemainingBudget,
                nextReceipts, nextPending, ownedScaffold, plannedScaffold, commitPending);
    }

    private static List<String> checkedState(List<String> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > MAX_RECEIPTS) {
            throw new IllegalArgumentException(field + " exceeds bound");
        }
        return values.stream().map(value -> token(value, field + " entry"))
                .distinct().sorted().toList();
    }

    private static String token(String value, String field) {
        return boundedToken(value, field, "[A-Za-z0-9_.:/@-]+");
    }

    /** EllieGPS ids include the dimension/coordinate delimiters in its canonical identity. */
    private static String waypointToken(String value, String field) {
        return boundedToken(value, field, "[A-Za-z0-9_.:/@|,-]+");
    }

    private static String boundedToken(String value, String field, String allowedCharacters) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > 160 || !value.matches(allowedCharacters)) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }
}
