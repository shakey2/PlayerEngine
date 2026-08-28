package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/**
 * Pure recovery boundary for schematic world/item split receipts.  It never trusts a historical
 * receipt over live observation and never retries a side effect until the pending unit is classified.
 */
public final class SchematicBuildRecoveryAdapter {
    public static final int CHECKPOINT_VERSION = 1;
    public static final int MAX_UNITS = 65_536;

    private SchematicBuildRecoveryAdapter() {}

    public enum ReceiptState {
        PENDING,
        SETTLED,
        WORLD_WITHOUT_DEBIT,
        DEBIT_WITHOUT_WORLD,
        FOREIGN_DRIFT,
        UNLOADED,
        AMBIGUOUS
    }

    public record MutationReceipt(
            int sequence,
            UUID attemptId,
            String unitId,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            int itemUnits,
            boolean worldApplied,
            boolean itemDebited
    ) {
        public MutationReceipt {
            if (sequence < 0 || sequence >= MAX_UNITS) throw new IllegalArgumentException("receipt sequence out of bounds");
            attemptId = Objects.requireNonNull(attemptId, "attemptId");
            unitId = token(unitId, "unitId");
            target = Objects.requireNonNull(target, "target").immutable();
            beforeFingerprint = token(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = token(afterFingerprint, "afterFingerprint");
            if (itemUnits < 0 || itemUnits > 2) throw new IllegalArgumentException("item units out of bounds");
            if (itemUnits == 0 && itemDebited) throw new IllegalArgumentException("zero-unit debit receipt");
        }
    }

    public record PendingMutation(
            int sequence,
            UUID attemptId,
            String unitId,
            BlockPos target,
            String expectedAfterFingerprint,
            int itemCountBefore,
            int expectedItemDebit,
            boolean worldApplied,
            boolean itemDebited
    ) {
        public PendingMutation {
            if (sequence < 0 || sequence >= MAX_UNITS) throw new IllegalArgumentException("pending sequence out of bounds");
            attemptId = Objects.requireNonNull(attemptId, "attemptId");
            unitId = token(unitId, "unitId");
            target = Objects.requireNonNull(target, "target").immutable();
            expectedAfterFingerprint = token(expectedAfterFingerprint, "expectedAfterFingerprint");
            if (itemCountBefore < 0 || expectedItemDebit < 0 || expectedItemDebit > 2) {
                throw new IllegalArgumentException("pending item evidence out of bounds");
            }
            if (expectedItemDebit == 0 && itemDebited) {
                throw new IllegalArgumentException("zero-unit pending debit");
            }
        }
    }

    public record LiveObservation(
            boolean providerAvailable,
            boolean loaded,
            String worldFingerprint,
            int itemCount,
            boolean foreignState
    ) {
        public LiveObservation {
            worldFingerprint = token(worldFingerprint, "worldFingerprint");
            if (itemCount < 0) throw new IllegalArgumentException("live item count negative");
        }
    }

    public record Checkpoint(
            int checkpointVersion,
            UUID operationId,
            String phaseToken,
            int cursor,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            List<MutationReceipt> receipts,
            PendingMutation pending
    ) {
        public Checkpoint {
            if (checkpointVersion != CHECKPOINT_VERSION) throw new IllegalArgumentException("checkpoint version mismatch");
            operationId = Objects.requireNonNull(operationId, "operationId");
            phaseToken = token(phaseToken, "phaseToken");
            if (cursor < 0 || cursor > MAX_UNITS || hardDeadlineEpochMs <= 0L || remainingActiveTickBudget < 0L) {
                throw new IllegalArgumentException("checkpoint bounds invalid");
            }
            Objects.requireNonNull(receipts, "receipts");
            if (receipts.size() > MAX_UNITS) throw new IllegalArgumentException("too many receipts");
            List<MutationReceipt> sorted = receipts.stream()
                    .sorted(Comparator.comparingInt(MutationReceipt::sequence)).toList();
            for (int index = 1; index < sorted.size(); index++) {
                if (sorted.get(index - 1).sequence() == sorted.get(index).sequence()) {
                    throw new IllegalArgumentException("ambiguous receipt sequence");
                }
            }
            if (pending != null && sorted.stream().anyMatch(receipt ->
                    receipt.sequence() == pending.sequence())) {
                throw new IllegalArgumentException("pending receipt duplicates settled sequence");
            }
            receipts = sorted;
        }
    }

    public record Reconciliation(
            ReceiptState state,
            String reasonToken,
            int observedDebit,
            boolean retryAllowed,
            boolean terminal
    ) {
        public Reconciliation {
            state = Objects.requireNonNull(state, "state");
            reasonToken = token(reasonToken, "reasonToken");
            if (observedDebit < 0) throw new IllegalArgumentException("observed debit negative");
        }
    }

    public record Restart(Checkpoint checkpoint, List<String> remainingUnitIds, long deadlineEpochMs) {
        public Restart {
            checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
            remainingUnitIds = List.copyOf(remainingUnitIds);
            deadlineEpochMs = checkpoint.hardDeadlineEpochMs();
        }
    }

    public static Reconciliation reconcile(PendingMutation pending, LiveObservation live) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(live, "live");
        if (!live.providerAvailable()) return new Reconciliation(ReceiptState.AMBIGUOUS, "provider_unavailable", 0, false, true);
        if (!live.loaded()) return new Reconciliation(ReceiptState.UNLOADED, "chunk_unloaded", 0, true, false);
        if (live.foreignState()) return new Reconciliation(ReceiptState.FOREIGN_DRIFT, "foreign_drift", 0, false, true);
        boolean world = pending.expectedAfterFingerprint().equals(live.worldFingerprint());
        int observedDebit = Math.max(0, pending.itemCountBefore() - live.itemCount());
        boolean debit = observedDebit == pending.expectedItemDebit();
        if (world && debit) return new Reconciliation(ReceiptState.SETTLED, "settled", observedDebit, false, true);
        if (world && observedDebit < pending.expectedItemDebit()) {
            return new Reconciliation(ReceiptState.WORLD_WITHOUT_DEBIT, "world_without_debit", observedDebit, false, true);
        }
        if (observedDebit > pending.expectedItemDebit()
                || (!world && pending.expectedItemDebit() > 0
                && observedDebit == pending.expectedItemDebit())) {
            return new Reconciliation(ReceiptState.DEBIT_WITHOUT_WORLD, "debit_without_world", observedDebit, false, true);
        }
        return new Reconciliation(ReceiptState.PENDING, "not_applied", observedDebit, true, false);
    }

    /** Reconstructs only the remaining logical unit identities; deadline and receipt authority stay fixed. */
    public static Restart reconstruct(Checkpoint checkpoint, List<String> plannedUnitIds) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(plannedUnitIds, "plannedUnitIds");
        if (plannedUnitIds.size() > MAX_UNITS) throw new IllegalArgumentException("too many planned units");
        java.util.Set<String> settled = new java.util.HashSet<>();
        for (MutationReceipt receipt : checkpoint.receipts()) {
            if (receipt.worldApplied() && receipt.itemDebited()) settled.add(receipt.unitId());
        }
        if (checkpoint.pending() != null) {
            Reconciliation pending = reconcile(checkpoint.pending(), new LiveObservation(
                    true, true, checkpoint.pending().expectedAfterFingerprint(),
                    Math.max(0, checkpoint.pending().itemCountBefore()
                            - checkpoint.pending().expectedItemDebit()), false));
            if (pending.state() == ReceiptState.SETTLED) settled.add(checkpoint.pending().unitId());
        }
        List<String> remaining = new ArrayList<>();
        java.util.Set<String> planned = new java.util.HashSet<>();
        for (String unitId : plannedUnitIds) {
            String checked = token(unitId, "planned unit");
            if (!planned.add(checked)) throw new IllegalArgumentException("duplicate planned unit");
            if (!settled.contains(checked)) remaining.add(checked);
        }
        return new Restart(checkpoint, remaining, checkpoint.hardDeadlineEpochMs());
    }

    public static boolean callbackMaySettle(boolean alreadySettled, boolean callbackFired) {
        return !alreadySettled && !callbackFired;
    }

    private static String token(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > 160 || !value.matches("[A-Za-z0-9_.:/-]+")) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }
}
