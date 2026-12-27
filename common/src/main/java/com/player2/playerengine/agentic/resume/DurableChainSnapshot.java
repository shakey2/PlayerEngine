package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Complete immutable normalized chain persisted before the first side effect. */
public record DurableChainSnapshot(
        UUID operationId,
        UUID executionId,
        UUID completionReceiptId,
        String semanticPlanHash,
        List<StepRecoveryContract> steps,
        List<ResourceBinding> bindings,
        long hardDeadlineEpochMs,
        long originalActiveTickBudget
) {
    public DurableChainSnapshot {
        RecoveryIds.requireDistinct("snapshot", operationId, executionId, completionReceiptId);
        semanticPlanHash = RecoverySchema.requireSha256(semanticPlanHash, "semanticPlanHash");
        Objects.requireNonNull(steps, "steps");
        if (steps.isEmpty() || steps.size() > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("snapshot step count out of bounds");
        }
        List<StepRecoveryContract> sortedSteps = new ArrayList<>(steps);
        sortedSteps.sort(Comparator.comparingInt(StepRecoveryContract::order)
                .thenComparing(StepRecoveryContract::stepId));
        int claimCount = 0;
        HashSet<String> stepIds = new HashSet<>();
        HashSet<Integer> orders = new HashSet<>();
        for (StepRecoveryContract step : sortedSteps) {
            if (!stepIds.add(step.stepId()) || !orders.add(step.order())) {
                throw new IllegalArgumentException("duplicate snapshot step identity/order");
            }
            claimCount = Math.addExact(claimCount, step.inputs().size());
        }
        if (claimCount > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("snapshot claim count out of bounds");
        }
        for (int order = 0; order < sortedSteps.size(); order++) {
            if (!orders.contains(order)) throw new IllegalArgumentException("snapshot order is not contiguous");
        }
        steps = List.copyOf(sortedSteps);
        Objects.requireNonNull(bindings, "bindings");
        if (bindings.size() > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("snapshot binding count out of bounds");
        }
        List<ResourceBinding> sortedBindings = new ArrayList<>(bindings);
        sortedBindings.sort(Comparator.comparing(binding -> binding.bindingId().toString()));
        bindings = List.copyOf(sortedBindings);
        if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
        if (originalActiveTickBudget < 1L
                || originalActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("active-tick budget out of bounds");
        }
        String computed = CanonicalSemanticHasher.hash(steps, bindings);
        if (!computed.equals(semanticPlanHash)) {
            throw new IllegalArgumentException("semantic plan hash mismatch");
        }
        if (CanonicalSemanticHasher.encodeSemantic(steps, bindings).length
                > RecoverySchema.MAX_ENCODED_TICKET_BYTES) {
            throw new IllegalArgumentException("semantic snapshot exceeds ticket hard cap");
        }
    }

    public static DurableChainSnapshot create(
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            List<StepRecoveryContract> steps,
            List<ResourceBinding> bindings,
            long hardDeadlineEpochMs,
            long originalActiveTickBudget
    ) {
        String hash = CanonicalSemanticHasher.hash(steps, bindings);
        return new DurableChainSnapshot(operationId, executionId, completionReceiptId, hash,
                steps, bindings, hardDeadlineEpochMs, originalActiveTickBudget);
    }

    public int semanticContractVersion() {
        return RecoverySchema.SEMANTIC_CONTRACT_VERSION;
    }
}
