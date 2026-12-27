package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Reconciles a bounded interrupted partial effect without guessing from stale task state. */
public interface StepEffectReconciler {

    String reconcilerId();

    RecoveryOverlay.ActionOutcome reconcile(Request request);

    record Request(
            UUID operationId,
            UUID executionId,
            UUID actionId,
            UUID attemptId,
            StepRecoveryContract step,
            long intendedUnits,
            Map<String, TypedValue> checkpoint,
            List<ResourceReceipt> settledReceipts,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) {
        public Request {
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            actionId = RecoveryIds.require(actionId, "actionId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            Objects.requireNonNull(step, "step");
            RecoverySchema.requireUnits(intendedUnits, "intendedUnits");
            if (intendedUnits == 0L) throw new IllegalArgumentException("reconciliation target is empty");
            checkpoint = normalizedCheckpoint(checkpoint);
            Objects.requireNonNull(settledReceipts, "settledReceipts");
            if (settledReceipts.size() > RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("settled receipt count out of bounds");
            }
            ArrayList<ResourceReceipt> receipts = new ArrayList<>(settledReceipts);
            receipts.forEach(receipt -> Objects.requireNonNull(receipt, "settled receipt"));
            settledReceipts = List.copyOf(receipts);
            if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
            if (remainingActiveTickBudget < 0L
                    || remainingActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("remaining active-tick budget out of bounds");
            }
        }

        private static Map<String, TypedValue> normalizedCheckpoint(Map<String, TypedValue> values) {
            Objects.requireNonNull(values, "checkpoint");
            if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
                throw new IllegalArgumentException("checkpoint field count out of bounds");
            }
            Map<String, TypedValue> result = new LinkedHashMap<>();
            values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    result.put(RecoverySchema.requireToken(entry.getKey(), "checkpoint key"),
                            Objects.requireNonNull(entry.getValue(), "checkpoint value")));
            return Collections.unmodifiableMap(result);
        }
    }

    /** Immutable deterministic reconciler registry used by the serial recovery coordinator. */
    final class Registry {
        private final Map<String, StepEffectReconciler> reconcilers;

        private Registry(Map<String, StepEffectReconciler> reconcilers) {
            this.reconcilers = reconcilers;
        }

        public static Registry empty() { return new Registry(Map.of()); }

        public static Registry of(Collection<? extends StepEffectReconciler> values) {
            Objects.requireNonNull(values, "values");
            if (values.size() > RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("reconciler registry out of bounds");
            }
            ArrayList<StepEffectReconciler> ordered = new ArrayList<>(values);
            ordered.forEach(value -> Objects.requireNonNull(value, "reconciler"));
            ordered.sort(java.util.Comparator.comparing(StepEffectReconciler::reconcilerId));
            Map<String, StepEffectReconciler> result = new LinkedHashMap<>();
            for (StepEffectReconciler reconciler : ordered) {
                String id = RecoverySchema.requireNamespacedId(reconciler.reconcilerId(), "reconcilerId");
                if (result.putIfAbsent(id, reconciler) != null) {
                    throw new IllegalArgumentException("duplicate step effect reconciler");
                }
            }
            return new Registry(Collections.unmodifiableMap(result));
        }

        public Optional<StepEffectReconciler> find(String reconcilerId) {
            return Optional.ofNullable(reconcilers.get(
                    RecoverySchema.requireNamespacedId(reconcilerId, "reconcilerId")));
        }
    }
}
