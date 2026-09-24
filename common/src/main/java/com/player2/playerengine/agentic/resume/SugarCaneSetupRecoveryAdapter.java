package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.tasks.farming.FarmPlotPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.Direction;

/** Bounded, typed checkpoint for one frozen sugar-cane trench setup. */
public final class SugarCaneSetupRecoveryAdapter {
    public static final String KIND = "sugar_cane_trench";
    public static final int VERSION = 2;
    public static final int MAX_MUTATIONS = 192;
    public static final int MAX_ATTEMPTS_PER_TARGET = 3;
    public static final int MAX_REPAIR_PASSES = 2;
    public static final int WATER_SETTLE_TICKS = 120;
    public static final int MAX_SEQUENCE = MAX_MUTATIONS * MAX_ATTEMPTS_PER_TARGET;

    public static final int ATTEMPT_SLOTS = 150;
    public static final String EMPTY_ATTEMPTS = "0".repeat(ATTEMPT_SLOTS);
    public static String requireAttempts(String attempts) {
        if (attempts == null || attempts.length() != ATTEMPT_SLOTS
                || !attempts.chars().allMatch(c -> c >= '0' && c <= '3'))
            throw new IllegalArgumentException("cane target attempts");
        return attempts;
    }
    /** Two base-four counters per hex digit retain the existing 16-field checkpoint cap. */
    public static String packAttempts(String attempts) {
        requireAttempts(attempts);
        StringBuilder packed = new StringBuilder(ATTEMPT_SLOTS / 2);
        for (int i = 0; i < attempts.length(); i += 2)
            packed.append(Character.forDigit((attempts.charAt(i) - '0') * 4
                    + attempts.charAt(i + 1) - '0', 16));
        return packed.toString();
    }
    public static String unpackAttempts(String packed) {
        if (packed == null || packed.length() != ATTEMPT_SLOTS / 2)
            throw new IllegalArgumentException("cane packed attempts");
        StringBuilder attempts = new StringBuilder(ATTEMPT_SLOTS);
        for (char c : packed.toCharArray()) {
            int value = Character.digit(c, 16);
            if (value < 0 || c != Character.forDigit(value, 16))
                throw new IllegalArgumentException("cane packed attempt digit");
            attempts.append((char) ('0' + value / 4)).append((char) ('0' + value % 4));
        }
        return attempts.toString();
    }
    private SugarCaneSetupRecoveryAdapter() {}

    public enum Phase { PRECHECK, PREPARED, CLEAR, SOURCE, WATER_SETTLE, PLANT, VERIFY, COMMIT, DONE, FAILED }
    public enum MutationKind { CLEAR_CHANNEL, PLACE_SOURCE, PLANT_BASE }
    public enum IntentPhase { PREPARED, INPUT_ISSUED }
    public enum Reconcile { APPLIED, UNAPPLIED, AMBIGUOUS }

    /** Write-ahead evidence exists before any ordinary input can be issued. */
    public record PendingMutation(int sequence, UUID effectId, MutationKind kind,
            TypedValue.CoordinateValue target, String before, String after,
            int inventoryBefore, IntentPhase phase) {
        public PendingMutation {
            if (sequence < 1 || sequence > MAX_SEQUENCE) throw new IllegalArgumentException("cane sequence");
            effectId = RecoveryIds.require(effectId, "effectId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(target, "target");
            before = RecoverySchema.requireSha256(before, "before");
            after = RecoverySchema.requireSha256(after, "after");
            if (before.equals(after) || inventoryBefore < 0) throw new IllegalArgumentException("cane intent");
            Objects.requireNonNull(phase, "phase");
        }
        public PendingMutation issued() {
            return new PendingMutation(sequence, effectId, kind, target, before, after,
                    inventoryBefore, IntentPhase.INPUT_ISSUED);
        }
    }

    /** The digest compactly fences all protected columns after old receipts are settled. */
    public record Checkpoint(int version, String plotKind, UUID operationId,
            TypedValue.CoordinateValue commandAnchor, TypedValue.CoordinateValue source,
            Direction direction, String preparedWaypointId, Phase phase,
            String footprintDigest, int mutationUnits, int sequenceHighWater,
            int repairPasses, int waterSettleTicks, int initialFreeStarters,
            int plantedThisRun, boolean sourcePlacementIssued, PendingMutation pending,
            String targetAttempts, long hardDeadlineEpochMs, long remainingActiveTicks) {
        public Checkpoint(int version, String plotKind, UUID operationId,
                TypedValue.CoordinateValue commandAnchor, TypedValue.CoordinateValue source,
                Direction direction, String preparedWaypointId, Phase phase,
                String footprintDigest, int mutationUnits, int sequenceHighWater,
                int repairPasses, int waterSettleTicks, int initialFreeStarters,
                int plantedThisRun, boolean sourcePlacementIssued, PendingMutation pending,
                long hardDeadlineEpochMs, long remainingActiveTicks) {
            this(version, plotKind, operationId, commandAnchor, source, direction,
                    preparedWaypointId, phase, footprintDigest, mutationUnits, sequenceHighWater,
                    repairPasses, waterSettleTicks, initialFreeStarters, plantedThisRun,
                    sourcePlacementIssued, pending, EMPTY_ATTEMPTS, hardDeadlineEpochMs,
                    remainingActiveTicks);
        }
        public Checkpoint {
            targetAttempts = requireAttempts(targetAttempts);
            if (version != VERSION || !KIND.equals(plotKind)) throw new IllegalArgumentException("cane version/kind");
            operationId = RecoveryIds.require(operationId, "operationId");
            Objects.requireNonNull(commandAnchor, "commandAnchor");
            Objects.requireNonNull(source, "source");
            if (!commandAnchor.dimensionId().equals(source.dimensionId())) throw new IllegalArgumentException("cane dimension drift");
            if (direction == null || !direction.getAxis().isHorizontal()) throw new IllegalArgumentException("cane direction");
            preparedWaypointId = RecoverySchema.requireAscii(preparedWaypointId, 1, 128, "waypointId");
            Objects.requireNonNull(phase, "phase");
            footprintDigest = RecoverySchema.requireSha256(footprintDigest, "footprintDigest");
            if (mutationUnits < 0 || mutationUnits > MAX_MUTATIONS || sequenceHighWater < mutationUnits
                    || sequenceHighWater > MAX_SEQUENCE || repairPasses < 0 || repairPasses > MAX_REPAIR_PASSES
                    || waterSettleTicks < 0 || waterSettleTicks > WATER_SETTLE_TICKS
                    || initialFreeStarters < -1 || initialFreeStarters > 18
                    || plantedThisRun < 0 || plantedThisRun > 18
                    || initialFreeStarters >= 0 && plantedThisRun > initialFreeStarters
                    || pending != null && pending.sequence() != sequenceHighWater) {
                throw new IllegalArgumentException("cane checkpoint bounds");
            }
            if (pending != null && !pending.target().dimensionId().equals(source.dimensionId()))
                throw new IllegalArgumentException("cane pending dimension");
            if (hardDeadlineEpochMs <= 0 || remainingActiveTicks < 0
                    || remainingActiveTicks > FarmPlotPolicy.WHOLE_SETUP_TICKS) throw new IllegalArgumentException("cane deadlines");
        }
    }

    public record RestartSpec(Checkpoint checkpoint, UUID attemptId) {
        public RestartSpec {
            Objects.requireNonNull(checkpoint, "checkpoint");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            if (checkpoint.preparedWaypointId() == null) throw new IllegalArgumentException("cane prepared identity absent");
        }
    }

    public record LiveObservation(boolean available, String dimensionId,
            String footprintDigest, String pendingTargetDigest, int itemCount,
            PendingMutation durablePending, boolean authorityInvalid) {}

    /** An issued input is replayable only when both world and inventory prove no effect. */
    public static Reconcile reconcile(PendingMutation intent, String liveTargetDigest, int liveItems) {
        Objects.requireNonNull(intent, "intent");
        if (liveTargetDigest == null || liveItems < 0) return Reconcile.AMBIGUOUS;
        // SurvivalConsumptionLedger records only EatFoodTask items; cane and water buckets
        // cannot accrue a matching food debit. Any other inventory drift stays ambiguous.
        int expectedItems = intent.kind() == MutationKind.CLEAR_CHANNEL
                ? intent.inventoryBefore() : intent.inventoryBefore() - 1;
        if (intent.after().equals(liveTargetDigest) && liveItems == expectedItems)
            return intent.phase() == IntentPhase.INPUT_ISSUED ? Reconcile.APPLIED : Reconcile.AMBIGUOUS;
        if (intent.before().equals(liveTargetDigest) && liveItems == intent.inventoryBefore()) return Reconcile.UNAPPLIED;
        return Reconcile.AMBIGUOUS;
    }

    /** Cash-in proves the one setup world effect only after the completed footprint is unchanged. */
    public static RecoveryOverlay.ActionOutcome reconcile(Checkpoint checkpoint, LiveObservation live) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(live, "live");
        if (live.authorityInvalid()) {
            return new RecoveryOverlay.AmbiguityTerminal("cane_authority_drift");
        }
        if (!live.available()) {
            return new RecoveryOverlay.AmbiguityTerminal("cane_live_unavailable");
        }
        if (!checkpoint.source().dimensionId().equals(live.dimensionId())) {
            return new RecoveryOverlay.AmbiguityTerminal("cane_dimension_drift");
        }
        PendingMutation active = checkpoint.pending() != null
                ? checkpoint.pending() : live.durablePending();
        if (active != null) {
            Reconcile pendingState = reconcile(active,
                    live.pendingTargetDigest(), live.itemCount());
            if (pendingState == Reconcile.AMBIGUOUS) {
                return new RecoveryOverlay.AmbiguityTerminal("cane_split_receipt_ambiguous");
            }
        }
        if (checkpoint.phase() == Phase.DONE) {
            if (active != null
                    || !checkpoint.footprintDigest().equals(live.footprintDigest())) {
                return new RecoveryOverlay.AmbiguityTerminal("cane_completed_footprint_drift");
            }
            return new RecoveryOverlay.ReplayVerifiedRemainder(1L, 0L);
        }
        if (active == null
                && !checkpoint.footprintDigest().equals(live.footprintDigest())
                && checkpoint.phase() != Phase.WATER_SETTLE) {
            return new RecoveryOverlay.AmbiguityTerminal("cane_footprint_drift");
        }
        return new RecoveryOverlay.ReplayVerifiedRemainder(0L, 1L);
    }
    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Objects.requireNonNull(value, "value").getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
