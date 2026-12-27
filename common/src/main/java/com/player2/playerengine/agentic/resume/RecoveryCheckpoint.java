package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Typed dynamic recovery boundary; it deliberately contains no serialized Minecraft Task. */
public record RecoveryCheckpoint(
        UUID checkpointId,
        int cursor,
        String activeStepId,
        Phase phase,
        UUID attemptId,
        long hardDeadlineEpochMs,
        long remainingActiveTickBudget,
        String checkpointCodecId,
        int checkpointCodecVersion,
        Map<String, TypedValue> state,
        List<ResourceReceipt> settledReceipts
) {
    public RecoveryCheckpoint {
        checkpointId = RecoveryIds.require(checkpointId, "checkpointId");
        if (cursor < 0 || cursor >= RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("checkpoint cursor out of bounds");
        }
        activeStepId = RecoverySchema.requireStepId(activeStepId, "activeStepId");
        Objects.requireNonNull(phase, "phase");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
        if (remainingActiveTickBudget < 0L
                || remainingActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
        checkpointCodecId = RecoverySchema.requireNamespacedId(checkpointCodecId, "checkpointCodecId");
        if (checkpointCodecVersion < 1) throw new IllegalArgumentException("checkpoint codec version invalid");
        state = normalizedState(state);
        Objects.requireNonNull(settledReceipts, "settledReceipts");
        if (settledReceipts.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("too many checkpoint receipts");
        }
        List<ResourceReceipt> sortedReceipts = new ArrayList<>(settledReceipts);
        sortedReceipts.sort(Comparator.comparingLong(ResourceReceipt::sequence)
                .thenComparing(receipt -> receipt.receiptId().toString()));
        for (int i = 1; i < sortedReceipts.size(); i++) {
            ResourceReceipt previous = sortedReceipts.get(i - 1);
            ResourceReceipt current = sortedReceipts.get(i);
            if (previous.receiptId().equals(current.receiptId()) && !previous.equals(current)) {
                throw new IllegalArgumentException("ambiguous duplicate receipt identity");
            }
        }
        sortedReceipts = sortedReceipts.stream().distinct().toList();
        settledReceipts = List.copyOf(sortedReceipts);
        if (CanonicalSemanticHasher.encodedCheckpointSize(
                checkpointId, cursor, activeStepId, phase, attemptId,
                hardDeadlineEpochMs, remainingActiveTickBudget,
                checkpointCodecId, checkpointCodecVersion, state, settledReceipts)
                > RecoverySchema.MAX_CURRENT_CHECKPOINT_BYTES) {
            throw new IllegalArgumentException("checkpoint encoded size out of bounds");
        }
    }

    public enum Phase { BEFORE_SIDE_EFFECTS, DEBITING, MUTATING, VERIFYING, COMPLETE }

    private static Map<String, TypedValue> normalizedState(Map<String, TypedValue> values) {
        Objects.requireNonNull(values, "state");
        if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
            throw new IllegalArgumentException("too many checkpoint fields");
        }
        Map<String, TypedValue> sorted = new LinkedHashMap<>();
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String key = RecoverySchema.requireToken(entry.getKey(), "checkpoint field");
            if (sorted.put(key, Objects.requireNonNull(entry.getValue(), "checkpoint value")) != null) {
                throw new IllegalArgumentException("duplicate checkpoint field");
            }
        });
        return Map.copyOf(sorted);
    }
}
