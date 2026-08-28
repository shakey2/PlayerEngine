package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Exact-center setup-farm checkpoint with typed, live-verifiable mutation receipts. */
public final class SetupFarmRecoveryAdapter {

    public static final int CHECKPOINT_VERSION = 1;
    /** One legal site/repair manifest: 260 clears + 16 fills + 80 tills + water. */
    public static final int MAX_PLANNED_MUTATIONS_PER_FARM_PLAN = 357;
    /** Whole operation: four bounded passes of clears/fills/tills plus one water placement. */
    public static final int MAX_FARM_MUTATION_UNITS = 1_425;
    /** Receipt identity space is separate from the successful world-mutation unit cap. */
    public static final int MAX_FARM_MUTATION_SEQUENCE =
            RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION;
    /** Fixed 11x11 by five-layer candidate scan envelope. */
    public static final int FARM_FOOTPRINT_POSITIONS = 605;
    /** Compact footprint snapshots occupy a disjoint sequence namespace. */
    public static final int SNAPSHOT_SEQUENCE_BASE = MAX_FARM_MUTATION_SEQUENCE;
    public static final int MAX_FARM_EVIDENCE_SEQUENCE =
            SNAPSHOT_SEQUENCE_BASE + MAX_FARM_MUTATION_UNITS + 1;

    private SetupFarmRecoveryAdapter() {}

    public enum MutationKind {
        CLEAR, FILL_DIRT, OPEN_CENTER, REPAIR_BREAK, REPAIR_FILL,
        PLACE_WATER, TILL, COMMIT, RECOVERED
    }

    public enum IntentPhase { PREPARED, APPLIED }

    public record MutationReceipt(
            int sequence,
            UUID effectId,
            MutationKind kind,
            TypedValue.CoordinateValue target,
            String beforeStateFingerprint,
            String postStateFingerprint
    ) {
        public MutationReceipt {
            if (sequence < 0 || sequence >= MAX_FARM_EVIDENCE_SEQUENCE) {
                throw new IllegalArgumentException("farm receipt sequence out of bounds");
            }
            effectId = RecoveryIds.require(effectId, "farm receipt effectId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(target, "target");
            beforeStateFingerprint = RecoverySchema.requireSha256(
                    beforeStateFingerprint, "beforeStateFingerprint");
            postStateFingerprint = RecoverySchema.requireSha256(
                    postStateFingerprint, "postStateFingerprint");
            if (beforeStateFingerprint.equals(postStateFingerprint)
                    && !isCompactSnapshot(sequence, kind,
                    beforeStateFingerprint, postStateFingerprint)) {
                throw new IllegalArgumentException("farm mutation receipt has no state transition");
            }
            if (sequence >= SNAPSHOT_SEQUENCE_BASE
                    && !isCompactSnapshot(sequence, kind,
                    beforeStateFingerprint, postStateFingerprint)) {
                throw new IllegalArgumentException("ordinary farm receipt uses snapshot namespace");
            }
        }
    }

    /** Split-effect boundary retained when an issued mutation has not yet produced a settled receipt. */
    public record PendingMutationIntent(
            int sequence,
            UUID effectId,
            MutationKind kind,
            TypedValue.CoordinateValue target,
            String beforeStateFingerprint,
            String expectedAfterStateFingerprint,
            IntentPhase phase
    ) {
        public PendingMutationIntent {
            if (sequence < 0 || sequence >= MAX_FARM_MUTATION_SEQUENCE) {
                throw new IllegalArgumentException("farm pending sequence out of bounds");
            }
            effectId = RecoveryIds.require(effectId, "farm pending effectId");
            Objects.requireNonNull(kind, "farm pending kind");
            if (kind == MutationKind.RECOVERED) {
                throw new IllegalArgumentException("recovered is not an executable mutation kind");
            }
            Objects.requireNonNull(target, "farm pending target");
            beforeStateFingerprint = RecoverySchema.requireSha256(
                    beforeStateFingerprint, "farm pending before fingerprint");
            expectedAfterStateFingerprint = RecoverySchema.requireSha256(
                    expectedAfterStateFingerprint, "farm pending after fingerprint");
            if (beforeStateFingerprint.equals(expectedAfterStateFingerprint)) {
                throw new IllegalArgumentException("farm pending intent has no state transition");
            }
            Objects.requireNonNull(phase, "farm pending phase");
        }

        public PendingMutationIntent withPhase(IntentPhase next) {
            return new PendingMutationIntent(sequence, effectId, kind, target,
                    beforeStateFingerprint, expectedAfterStateFingerprint, next);
        }

        public MutationReceipt settle() {
            return new MutationReceipt(sequence, effectId, kind, target,
                    beforeStateFingerprint, expectedAfterStateFingerprint);
        }
    }

    /** Bounded pre-state manifest persisted before its corresponding mutation may execute. */
    public record PlannedMutation(
            int ordinal,
            UUID effectId,
            MutationKind kind,
            TypedValue.CoordinateValue target,
            String beforeStateFingerprint,
            String expectedAfterStateFingerprint
    ) {
        public PlannedMutation {
            if (ordinal < 0 || ordinal >= MAX_PLANNED_MUTATIONS_PER_FARM_PLAN) {
                throw new IllegalArgumentException("farm planned ordinal out of bounds");
            }
            effectId = RecoveryIds.require(effectId, "farm planned effectId");
            Objects.requireNonNull(kind, "farm planned kind");
            Objects.requireNonNull(target, "farm planned target");
            beforeStateFingerprint = RecoverySchema.requireSha256(
                    beforeStateFingerprint, "farm planned before fingerprint");
            expectedAfterStateFingerprint = RecoverySchema.requireSha256(
                    expectedAfterStateFingerprint, "farm planned after fingerprint");
            if (beforeStateFingerprint.equals(expectedAfterStateFingerprint)) {
                throw new IllegalArgumentException("farm planned mutation has no state transition");
            }
        }
    }

    public record Checkpoint(
            int checkpointVersion,
            UUID operationId,
            TypedValue.CoordinateValue commandAnchor,
            TypedValue.CoordinateValue frozenCenter,
            String preparedWaypointId,
            String phaseToken,
            boolean waterSourcePlaced,
            int plannedMutationUnits,
            List<PlannedMutation> plannedMutations,
            List<MutationReceipt> mutationReceipts,
            PendingMutationIntent pendingMutation,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public Checkpoint {
            if (checkpointVersion != CHECKPOINT_VERSION) {
                throw new IllegalArgumentException("unsupported farm checkpoint version");
            }
            operationId = RecoveryIds.require(operationId, "operationId");
            Objects.requireNonNull(commandAnchor, "commandAnchor");
            Objects.requireNonNull(frozenCenter, "frozenCenter");
            if (!commandAnchor.dimensionId().equals(frozenCenter.dimensionId())) {
                throw new IllegalArgumentException("farm checkpoint dimension drift");
            }
            if (preparedWaypointId != null) {
                preparedWaypointId = RecoverySchema.requireAscii(
                        preparedWaypointId, 1, 128, "preparedWaypointId");
            }
            phaseToken = RecoverySchema.requireToken(phaseToken, "farm phaseToken");
            if (plannedMutationUnits < 0
                    || plannedMutationUnits > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("planned farm mutations out of bounds");
            }
            plannedMutations = checkedPlannedMutations(plannedMutations);
            mutationReceipts = checkedReceipts(mutationReceipts);
            validateMutationLedger(frozenCenter, plannedMutationUnits,
                    plannedMutations, mutationReceipts, pendingMutation);
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }

        /** Compatibility constructor for checkpoints created before planned manifests were added. */
        public Checkpoint(
                int checkpointVersion,
                UUID operationId,
                TypedValue.CoordinateValue commandAnchor,
                TypedValue.CoordinateValue frozenCenter,
                String preparedWaypointId,
                String phaseToken,
                boolean waterSourcePlaced,
                int plannedMutationUnits,
                List<MutationReceipt> mutationReceipts,
                PendingMutationIntent pendingMutation,
                long hardDeadlineEpochMs,
                long remainingActiveTickBudget) {
            this(checkpointVersion, operationId, commandAnchor, frozenCenter, preparedWaypointId,
                    phaseToken, waterSourcePlaced, plannedMutationUnits, List.of(),
                    mutationReceipts, pendingMutation, hardDeadlineEpochMs,
                    remainingActiveTickBudget);
        }
    }

    public record RestartSpec(
            TypedValue.CoordinateValue commandAnchor,
            TypedValue.CoordinateValue exactCenter,
            String preparedWaypointId,
            String lastPhaseToken,
            int plannedMutationUnits,
            List<PlannedMutation> plannedMutations,
            List<MutationReceipt> settledMutations,
            PendingMutationIntent pendingMutation,
            int mutationSequenceHighWater,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public RestartSpec {
            Objects.requireNonNull(commandAnchor, "commandAnchor");
            Objects.requireNonNull(exactCenter, "exactCenter");
            if (!commandAnchor.dimensionId().equals(exactCenter.dimensionId())) {
                throw new IllegalArgumentException("farm restart dimension drift");
            }
            if (preparedWaypointId != null) {
                preparedWaypointId = RecoverySchema.requireAscii(
                        preparedWaypointId, 1, 128, "preparedWaypointId");
            }
            lastPhaseToken = RecoverySchema.requireToken(lastPhaseToken, "farm phaseToken");
            if (plannedMutationUnits < 0
                    || plannedMutationUnits > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("planned farm mutations out of bounds");
            }
            plannedMutations = checkedPlannedMutations(plannedMutations);
            settledMutations = checkedReceipts(settledMutations);
            validateMutationLedger(exactCenter, plannedMutationUnits,
                    plannedMutations, settledMutations, pendingMutation);
            int derivedHighWater = SetupFarmRecoveryAdapter.mutationSequenceHighWater(
                    settledMutations, pendingMutation);
            if (mutationSequenceHighWater < derivedHighWater
                    || mutationSequenceHighWater > MAX_FARM_MUTATION_SEQUENCE) {
                throw new IllegalArgumentException("farm mutation sequence high-water drift");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }
    }

    public record LiveMutationObservation(
            int sequence,
            UUID operationId,
            UUID effectId,
            TypedValue.CoordinateValue target,
            boolean loaded,
            String stateFingerprint
    ) {
        public LiveMutationObservation(int sequence, boolean loaded, String stateFingerprint) {
            this(sequence, null, null, null, loaded, stateFingerprint);
        }

        public LiveMutationObservation {
            if (sequence < 0 || sequence >= MAX_FARM_EVIDENCE_SEQUENCE) {
                throw new IllegalArgumentException("farm observation sequence out of bounds");
            }
            if ((operationId == null) != (effectId == null)
                    || (effectId == null) != (target == null)) {
                throw new IllegalArgumentException("farm attribution fields must be all present or absent");
            }
            if (stateFingerprint != null) {
                stateFingerprint = RecoverySchema.requireSha256(
                        stateFingerprint, "live farm stateFingerprint");
            }
        }
    }

    public record LiveObservation(
            boolean providerAvailable,
            String dimensionId,
            List<LiveMutationObservation> mutations
    ) {
        public LiveObservation {
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "farm live dimensionId");
            Objects.requireNonNull(mutations, "mutations");
            List<LiveMutationObservation> sorted = new ArrayList<>(mutations);
            sorted.forEach(value -> Objects.requireNonNull(value, "farm live mutation"));
            sorted.sort(Comparator.comparingInt(LiveMutationObservation::sequence));
            mutations = List.copyOf(sorted);
        }
    }

    public static RestartSpec reconstruct(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return new RestartSpec(
                checkpoint.commandAnchor(),
                checkpoint.frozenCenter(),
                checkpoint.preparedWaypointId(),
                checkpoint.phaseToken(),
                checkpoint.plannedMutationUnits(),
                checkpoint.plannedMutations(),
                checkpoint.mutationReceipts(),
                checkpoint.pendingMutation(),
                mutationSequenceHighWater(
                        checkpoint.mutationReceipts(), checkpoint.pendingMutation()),
                checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
    }

    public static RecoveryOverlay.ActionOutcome reconcile(
            Checkpoint checkpoint, LiveObservation live) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(live, "live");
        if (!live.providerAvailable()) {
            return new RecoveryOverlay.AmbiguityTerminal("farm_provider_missing");
        }
        if (!checkpoint.frozenCenter().dimensionId().equals(live.dimensionId())) {
            return new RecoveryOverlay.AmbiguityTerminal("farm_dimension_drift");
        }
        Map<Integer, LiveMutationObservation> observed = new LinkedHashMap<>();
        for (LiveMutationObservation value : live.mutations()) {
            if (observed.put(value.sequence(), value) != null) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_duplicate_observation");
            }
        }
        long verified = 0L;
        java.util.Set<Integer> attributedSequences = new java.util.LinkedHashSet<>();
        MutationReceipt compactSnapshot = checkpoint.mutationReceipts().stream()
                .filter(SetupFarmRecoveryAdapter::isCompactSnapshot)
                .findFirst().orElse(null);
        if (compactSnapshot != null) {
            if (!compactSnapshot.target().equals(checkpoint.frozenCenter())) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_snapshot_center_mismatch");
            }
            LiveMutationObservation value = observed.get(compactSnapshot.sequence());
            if (value == null || !value.loaded()) {
                return continueFarm(checkpoint, 0L);
            }
            if (!checkpoint.operationId().equals(value.operationId())
                    || !compactSnapshot.effectId().equals(value.effectId())
                    || !compactSnapshot.target().equals(value.target())) {
                return new RecoveryOverlay.AmbiguityTerminal(
                        "farm_snapshot_attribution_mismatch");
            }
            if (!compactSnapshot.postStateFingerprint().equals(value.stateFingerprint())) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_snapshot_drift");
            }
            verified = compactSnapshotMutationUnits(compactSnapshot);
            attributedSequences.add(compactSnapshot.sequence());
        }
        Map<TypedValue.CoordinateValue, List<MutationReceipt>> chains = new LinkedHashMap<>();
        for (MutationReceipt receipt : checkpoint.mutationReceipts()) {
            if (isCompactSnapshot(receipt)) continue;
            chains.computeIfAbsent(receipt.target(), ignored -> new ArrayList<>()).add(receipt);
        }
        PendingMutationIntent pending = checkpoint.pendingMutation();
        if (pending != null) {
            chains.computeIfAbsent(pending.target(), ignored -> new ArrayList<>());
        }
        for (Map.Entry<TypedValue.CoordinateValue, List<MutationReceipt>> entry : chains.entrySet()) {
            List<MutationReceipt> chain = entry.getValue();
            String liveState = null;
            for (MutationReceipt receipt : chain) {
                LiveMutationObservation value = observed.get(receipt.sequence());
                if (value == null || !value.loaded()) {
                    return continueFarm(checkpoint, verified);
                }
                if (value.effectId() != null && (!checkpoint.operationId().equals(value.operationId())
                        || !receipt.effectId().equals(value.effectId())
                        || !receipt.target().equals(value.target()))) {
                    return new RecoveryOverlay.AmbiguityTerminal(
                            "farm_mutation_attribution_mismatch");
                }
                if (liveState != null && !Objects.equals(liveState, value.stateFingerprint())) {
                    return new RecoveryOverlay.AmbiguityTerminal("farm_observation_state_drift");
                }
                liveState = value.stateFingerprint();
                attributedSequences.add(receipt.sequence());
            }
            boolean pendingAtTarget = pending != null && pending.target().equals(entry.getKey());
            if (pendingAtTarget) {
                LiveMutationObservation value = observed.get(pending.sequence());
                if (value == null || !value.loaded()) {
                    return continueFarm(checkpoint, verified);
                }
                if (value.effectId() != null && (!checkpoint.operationId().equals(value.operationId())
                        || !pending.effectId().equals(value.effectId())
                        || !pending.target().equals(value.target()))) {
                    return new RecoveryOverlay.AmbiguityTerminal(
                            "farm_pending_attribution_mismatch");
                }
                if (liveState != null && !Objects.equals(liveState, value.stateFingerprint())) {
                    return new RecoveryOverlay.AmbiguityTerminal("farm_observation_state_drift");
                }
                liveState = value.stateFingerprint();
                attributedSequences.add(pending.sequence());
            }
            if (liveState == null) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_live_state_missing");
            }
            String initialState = chain.isEmpty()
                    ? pending.beforeStateFingerprint() : chain.get(0).beforeStateFingerprint();
            int verifiedAtTarget = initialState.equals(liveState) ? 0 : -1;
            for (int index = 0; index < chain.size(); index++) {
                if (chain.get(index).postStateFingerprint().equals(liveState)) {
                    verifiedAtTarget = index + 1;
                }
            }
            if (pendingAtTarget && pending.expectedAfterStateFingerprint().equals(liveState)) {
                verifiedAtTarget = chain.size() + 1;
            }
            if (verifiedAtTarget < 0) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_mutation_drift");
            }
            verified = RecoverySchema.checkedAdd(
                    verified, verifiedAtTarget, "farm verified mutation chain");
        }
        for (LiveMutationObservation value : live.mutations()) {
            if (attributedSequences.contains(value.sequence())) continue;
            if (!value.loaded()) return continueFarm(checkpoint, verified);
            if (value.stateFingerprint() == null) continue;
            if (value.operationId() == null || value.effectId() == null || value.target() == null) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_effect_attribution_unknown");
            }
            if (!live.dimensionId().equals(value.target().dimensionId())) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_attribution_dimension_mismatch");
            }
            if (!checkpoint.operationId().equals(value.operationId())) {
                return new RecoveryOverlay.AmbiguityTerminal("farm_attribution_operation_mismatch");
            }
            verified++;
        }
        if (verified > checkpoint.plannedMutationUnits()) {
            return new RecoveryOverlay.AmbiguityTerminal("farm_verified_mutation_overflow");
        }
        long remaining = checkpoint.plannedMutationUnits() - verified;
        return new RecoveryOverlay.ReplayVerifiedRemainder(verified, remaining);
    }

    private static RecoveryOverlay.ContinueRemaining continueFarm(
            Checkpoint checkpoint, long verified) {
        return new RecoveryOverlay.ContinueRemaining(
                checkpointMap(checkpoint, verified),
                Math.max(1L, checkpoint.plannedMutationUnits() - verified));
    }

    /** Hashes the bounded Minecraft-side state description before it enters a durable receipt. */
    public static String digestStateFingerprint(String stateFingerprint) {
        RecoverySchema.requireUtf8Bytes(
                Objects.requireNonNull(stateFingerprint, "stateFingerprint"),
                RecoverySchema.MAX_FINGERPRINT_BYTES,
                "farm state fingerprint");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(stateFingerprint.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : digest) {
                result.append(String.format(Locale.ROOT, "%02x", part & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Hashes the fixed, ordered farm scan envelope without materializing an unbounded prompt value. */
    public static String digestFootprintFingerprints(List<String> fingerprints) {
        Objects.requireNonNull(fingerprints, "fingerprints");
        if (fingerprints.size() != FARM_FOOTPRINT_POSITIONS) {
            throw new IllegalArgumentException("farm footprint size out of bounds");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String fingerprint : fingerprints) {
                String checked = RecoverySchema.requireSha256(
                        Objects.requireNonNull(fingerprint, "farm footprint fingerprint"),
                        "farm footprint fingerprint");
                digest.update(checked.getBytes(StandardCharsets.US_ASCII));
            }
            StringBuilder result = new StringBuilder(64);
            for (byte part : digest.digest()) {
                result.append(String.format(Locale.ROOT, "%02x", part & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static boolean isCompactSnapshot(MutationReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        return isCompactSnapshot(receipt.sequence(), receipt.kind(),
                receipt.beforeStateFingerprint(), receipt.postStateFingerprint());
    }

    private static boolean isCompactSnapshot(
            int sequence, MutationKind kind, String before, String after) {
        return sequence >= SNAPSHOT_SEQUENCE_BASE
                && sequence < MAX_FARM_EVIDENCE_SEQUENCE
                && kind == MutationKind.RECOVERED
                && before.equals(after);
    }

    public static int compactSnapshotMutationUnits(MutationReceipt receipt) {
        if (!isCompactSnapshot(receipt)) {
            throw new IllegalArgumentException("not a compact farm snapshot");
        }
        return receipt.sequence() - SNAPSHOT_SEQUENCE_BASE;
    }

    /** A compact footprint always describes the exact immutable farm center, never an arbitrary cell. */
    public static void requireCompactSnapshotTarget(
            TypedValue.CoordinateValue frozenCenter,
            MutationReceipt receipt) {
        Objects.requireNonNull(frozenCenter, "frozenCenter");
        Objects.requireNonNull(receipt, "receipt");
        if (isCompactSnapshot(receipt) && !frozenCenter.equals(receipt.target())) {
            throw new IllegalArgumentException("compact farm snapshot target is not frozen center");
        }
    }

    /**
     * Derives the next free ordinary sequence independently from the settled-unit count. Detailed
     * ledgers use their maximum sequence; compact ledgers encode a continuous prefix length.
     */
    public static int mutationSequenceHighWater(
            List<MutationReceipt> receipts,
            PendingMutationIntent pendingMutation) {
        Objects.requireNonNull(receipts, "receipts");
        MutationReceipt snapshot = receipts.stream()
                .filter(SetupFarmRecoveryAdapter::isCompactSnapshot)
                .findFirst().orElse(null);
        int highWater = snapshot == null
                ? receipts.stream().mapToInt(MutationReceipt::sequence).max().orElse(-1) + 1
                : compactSnapshotMutationUnits(snapshot);
        if (pendingMutation != null) {
            highWater = Math.max(highWater, Math.addExact(pendingMutation.sequence(), 1));
        }
        if (highWater < 0 || highWater > MAX_FARM_MUTATION_SEQUENCE) {
            throw new IllegalArgumentException("farm mutation sequence high-water out of bounds");
        }
        return highWater;
    }

    public static long settledMutationUnits(List<MutationReceipt> receipts) {
        Objects.requireNonNull(receipts, "receipts");
        MutationReceipt snapshot = receipts.stream()
                .filter(SetupFarmRecoveryAdapter::isCompactSnapshot)
                .findFirst().orElse(null);
        if (snapshot != null) {
            if (receipts.size() != 1L) {
                throw new IllegalArgumentException("compact farm snapshot cannot mix with receipts");
            }
            return compactSnapshotMutationUnits(snapshot);
        }
        return receipts.size();
    }

    private static void validateMutationLedger(
            TypedValue.CoordinateValue frozenCenter,
            int plannedMutationUnits,
            List<PlannedMutation> plannedMutations,
            List<MutationReceipt> mutationReceipts,
            PendingMutationIntent pendingMutation) {
        if (plannedMutations.size() > plannedMutationUnits) {
            throw new IllegalArgumentException("farm planned manifest exceeds mutation plan");
        }
        if (plannedMutations.stream().anyMatch(mutation ->
                !frozenCenter.dimensionId().equals(mutation.target().dimensionId()))) {
            throw new IllegalArgumentException("farm planned mutation dimension drift");
        }
        if (mutationReceipts.stream().anyMatch(receipt ->
                !frozenCenter.dimensionId().equals(receipt.target().dimensionId()))) {
            throw new IllegalArgumentException("farm receipt dimension drift");
        }
        for (MutationReceipt receipt : mutationReceipts) {
            requireCompactSnapshotTarget(frozenCenter, receipt);
        }
        long settledMutationUnits = settledMutationUnits(mutationReceipts);
        if (settledMutationUnits > plannedMutationUnits) {
            throw new IllegalArgumentException("farm receipts exceed planned mutations");
        }
        long representedMutationUnits = Math.addExact(
                settledMutationUnits, plannedMutations.size());
        if (pendingMutation != null) {
            representedMutationUnits = Math.addExact(representedMutationUnits, 1L);
        }
        if (representedMutationUnits > plannedMutationUnits) {
            throw new IllegalArgumentException("farm mutation ledger exceeds plan");
        }
        java.util.Set<UUID> representedEffects = new java.util.LinkedHashSet<>();
        for (PlannedMutation mutation : plannedMutations) {
            representedEffects.add(mutation.effectId());
        }
        for (MutationReceipt receipt : mutationReceipts) {
            if (!representedEffects.add(receipt.effectId())) {
                throw new IllegalArgumentException("farm effect crosses ledger categories");
            }
        }
        if (pendingMutation == null) return;
        if (!frozenCenter.dimensionId().equals(pendingMutation.target().dimensionId())) {
            throw new IllegalArgumentException("farm pending dimension drift");
        }
        if (!representedEffects.add(pendingMutation.effectId())) {
            throw new IllegalArgumentException("farm effect crosses ledger categories");
        }
        if (mutationReceipts.stream().anyMatch(receipt ->
                receipt.sequence() == pendingMutation.sequence())) {
            throw new IllegalArgumentException("farm pending mutation duplicates receipt");
        }
        MutationReceipt priorAtTarget = null;
        for (MutationReceipt receipt : mutationReceipts) {
            if (!isCompactSnapshot(receipt) && receipt.target().equals(pendingMutation.target())) {
                priorAtTarget = receipt;
            }
        }
        if (priorAtTarget != null && !priorAtTarget.postStateFingerprint()
                .equals(pendingMutation.beforeStateFingerprint())) {
            throw new IllegalArgumentException("farm pending mutation breaks target chain");
        }
    }

    private static Map<String, TypedValue> checkpointMap(Checkpoint checkpoint, long verified) {
        Map<String, TypedValue> values = new LinkedHashMap<>();
        values.put("phase", new TypedValue.TokenValue(checkpoint.phaseToken()));
        values.put("center", checkpoint.frozenCenter());
        values.put("verified", new TypedValue.CountValue(verified));
        return values;
    }

    private static List<MutationReceipt> checkedReceipts(List<MutationReceipt> values) {
        Objects.requireNonNull(values, "mutationReceipts");
        if (values.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("farm receipt count out of bounds");
        }
        List<MutationReceipt> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "farm mutation receipt"));
        sorted.sort(Comparator.comparingInt(MutationReceipt::sequence));
        Map<TypedValue.CoordinateValue, MutationReceipt> priorByTarget = new LinkedHashMap<>();
        java.util.Set<UUID> effectIds = new java.util.LinkedHashSet<>();
        for (MutationReceipt receipt : sorted) {
            if (!effectIds.add(receipt.effectId())) {
                throw new IllegalArgumentException("duplicate farm mutation effect id");
            }
            if (isCompactSnapshot(receipt)) continue;
            MutationReceipt prior = priorByTarget.put(receipt.target(), receipt);
            if (prior != null && !prior.postStateFingerprint()
                    .equals(receipt.beforeStateFingerprint())) {
                throw new IllegalArgumentException("farm mutation target chain is discontinuous");
            }
        }
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).sequence() == sorted.get(i).sequence()) {
                throw new IllegalArgumentException("duplicate farm receipt sequence");
            }
        }
        settledMutationUnits(sorted);
        return List.copyOf(sorted);
    }

    private static List<PlannedMutation> checkedPlannedMutations(List<PlannedMutation> values) {
        Objects.requireNonNull(values, "plannedMutations");
        if (values.size() > MAX_PLANNED_MUTATIONS_PER_FARM_PLAN) {
            throw new IllegalArgumentException("farm planned mutation count out of bounds");
        }
        List<PlannedMutation> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "farm planned mutation"));
        sorted.sort(Comparator.comparingInt(PlannedMutation::ordinal));
        java.util.Set<Integer> ordinals = new java.util.LinkedHashSet<>();
        java.util.Set<UUID> effects = new java.util.LinkedHashSet<>();
        for (PlannedMutation value : sorted) {
            if (!ordinals.add(value.ordinal())) {
                throw new IllegalArgumentException("duplicate farm planned ordinal");
            }
            if (!effects.add(value.effectId())) {
                throw new IllegalArgumentException("duplicate farm planned effect id");
            }
        }
        return List.copyOf(sorted);
    }

    private static void requireBudgets(long deadline, long remainingTicks) {
        if (deadline <= 0L) throw new IllegalArgumentException("hard deadline must be positive");
        if (remainingTicks < 0L || remainingTicks > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
    }
}
