package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Sparse, durable logical-rewind program. The frontier is only an analysis coordinate;
 * {@link StepDisposition#disposition()} is the authority for every crossed step.
 */
public record RecoveryOverlay(
        UUID overlayId,
        UUID operationId,
        UUID executionId,
        String semanticPlanHash,
        int originalResumeTarget,
        int rewindFrontier,
        long supplyPlanRevision,
        RecoverySupplyPlan supplyPlan,
        List<StepDisposition> dispositions,
        List<Deficit> deficits,
        List<Action> actions,
        int actionCursor,
        Phase phase
) {
    public RecoveryOverlay {
        overlayId = RecoveryIds.require(overlayId, "overlayId");
        operationId = RecoveryIds.require(operationId, "operationId");
        executionId = RecoveryIds.require(executionId, "executionId");
        semanticPlanHash = RecoverySchema.requireSha256(semanticPlanHash, "semanticPlanHash");
        if (originalResumeTarget < 0 || originalResumeTarget > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("originalResumeTarget out of bounds");
        }
        if (rewindFrontier < 0 || rewindFrontier > originalResumeTarget) {
            throw new IllegalArgumentException("rewindFrontier out of bounds");
        }
        if (supplyPlanRevision < 0L) {
            throw new IllegalArgumentException("supplyPlanRevision must be non-negative");
        }
        Objects.requireNonNull(supplyPlan, "supplyPlan");
        dispositions = sortedDispositions(dispositions, rewindFrontier, originalResumeTarget);
        deficits = sorted(deficits, value -> value.demandId().toString(), "deficits");
        actions = sorted(actions, Action::sortKey, "actions");
        if (actions.size() > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("recovery action count out of bounds");
        }
        if (actionCursor < 0 || actionCursor > actions.size()) {
            throw new IllegalArgumentException("actionCursor out of bounds");
        }
        Objects.requireNonNull(phase, "phase");
        for (Action action : actions) {
            if (!operationId.equals(action.operationId()) || !executionId.equals(action.executionId())) {
                throw new IllegalArgumentException("recovery action identity drift");
            }
        }
    }

    /** Same ticket/overlay and cursor; interruption never creates a nested recovery operation. */
    public RecoveryOverlay interrupted() {
        return withPhase(Phase.WAITING_CONTEXT);
    }

    /** Every completed action must cross this state before another action can begin. */
    public RecoveryOverlay returnToValidating() {
        int nextCursor = phase == Phase.REACQUIRING || phase == Phase.REPLAYING
                ? Math.min(actions.size(), actionCursor + 1)
                : actionCursor;
        return copy(nextCursor, Phase.VALIDATING);
    }

    public RecoveryOverlay beginCurrentAction() {
        if (phase != Phase.PLANNED && phase != Phase.VALIDATING) {
            throw new IllegalStateException("recovery action may begin only after validation");
        }
        if (actionCursor >= actions.size()) throw new IllegalStateException("no recovery action remains");
        return withPhase(actions.get(actionCursor) instanceof ReacquireAction
                ? Phase.REACQUIRING : Phase.REPLAYING);
    }

    public RecoveryOverlay withPhase(Phase nextPhase) {
        return copy(actionCursor, Objects.requireNonNull(nextPhase, "nextPhase"));
    }

    private RecoveryOverlay copy(int nextCursor, Phase nextPhase) {
        return new RecoveryOverlay(overlayId, operationId, executionId, semanticPlanHash,
                originalResumeTarget, rewindFrontier, supplyPlanRevision, supplyPlan,
                dispositions, deficits, actions, nextCursor, nextPhase);
    }

    public enum Phase { PLANNED, VALIDATING, REACQUIRING, REPLAYING, WAITING_CONTEXT }

    public enum Disposition { REEXECUTE, VERIFY_AND_SKIP, BLOCKED_NON_REPLAYABLE }

    public enum DeficitStatus { OUTSTANDING, PENDING_PRODUCTION, BLOCKED }

    public record StepDisposition(String stepId, int stepOrder, Disposition disposition, String reasonToken) {
        public StepDisposition {
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            if (stepOrder < 0 || stepOrder >= RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("stepOrder out of bounds");
            }
            Objects.requireNonNull(disposition, "disposition");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }
    }

    public record Deficit(
            UUID demandId,
            String consumerStepId,
            long units,
            DeficitStatus status,
            String reasonToken
    ) {
        public Deficit {
            demandId = RecoveryIds.require(demandId, "demandId");
            consumerStepId = RecoverySchema.requireStepId(consumerStepId, "consumerStepId");
            RecoverySchema.requireUnits(units, "deficit units");
            if (units == 0L) throw new IllegalArgumentException("deficit units must be positive");
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }
    }

    public sealed interface Action permits ReplayAction, ReacquireAction {
        UUID actionId();
        UUID operationId();
        UUID executionId();
        UUID attemptId();
        long hardDeadlineEpochMs();
        long remainingActiveTickBudget();
        String sortKey();
    }

    /** Executes only the persisted selected batch/remainder, never the original full target. */
    public record ReplayAction(
            UUID actionId,
            UUID operationId,
            UUID executionId,
            UUID attemptId,
            String stepId,
            int stepOrder,
            UUID batchGroupId,
            long batchCount,
            long outstandingUnits,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) implements Action {
        public ReplayAction {
            actionId = RecoveryIds.require(actionId, "actionId");
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            if (stepOrder < 0 || stepOrder >= RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("stepOrder out of bounds");
            }
            batchGroupId = RecoveryIds.require(batchGroupId, "batchGroupId");
            RecoverySchema.requireUnits(batchCount, "batchCount");
            RecoverySchema.requireUnits(outstandingUnits, "outstandingUnits");
            if (batchCount == 0L || outstandingUnits == 0L) {
                throw new IllegalArgumentException("replay action must carry a bounded remainder");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }

        @Override public String sortKey() {
            return String.format("%04d:1:%s", stepOrder, actionId);
        }
    }

    /** Synthetic deterministic acquisition anchored immediately before its first consumer. */
    public record ReacquireAction(
            UUID actionId,
            UUID operationId,
            UUID executionId,
            UUID attemptId,
            UUID bindingId,
            String providerId,
            String consumerStepId,
            int consumerStepOrder,
            ResourceSelector selector,
            long outstandingUnits,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget
    ) implements Action {
        public ReacquireAction {
            actionId = RecoveryIds.require(actionId, "actionId");
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            bindingId = RecoveryIds.require(bindingId, "bindingId");
            providerId = RecoverySchema.requireNamespacedId(providerId, "providerId");
            consumerStepId = RecoverySchema.requireStepId(consumerStepId, "consumerStepId");
            if (consumerStepOrder < 0 || consumerStepOrder >= RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("consumerStepOrder out of bounds");
            }
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(outstandingUnits, "outstandingUnits");
            if (outstandingUnits == 0L) {
                throw new IllegalArgumentException("reacquire action must carry an outstanding deficit");
            }
            requireBudgets(hardDeadlineEpochMs, remainingActiveTickBudget);
        }

        @Override public String sortKey() {
            return String.format("%04d:0:%s", consumerStepOrder, actionId);
        }
    }

    /** Typed action/reconciler result; no exception or arbitrary diagnostics enter the recovery record. */
    public sealed interface ActionOutcome permits ContinueRemaining, ReplayVerifiedRemainder,
            ConvertToDeficit, AmbiguityTerminal {}

    public record ContinueRemaining(Map<String, TypedValue> checkpoint, long remainingUnits)
            implements ActionOutcome {
        public ContinueRemaining {
            checkpoint = normalizedCheckpoint(checkpoint);
            RecoverySchema.requireUnits(remainingUnits, "remainingUnits");
            if (remainingUnits == 0L) throw new IllegalArgumentException("remainingUnits must be positive");
        }
    }

    public record ReplayVerifiedRemainder(long verifiedUnits, long remainingUnits) implements ActionOutcome {
        public ReplayVerifiedRemainder {
            RecoverySchema.requireUnits(verifiedUnits, "verifiedUnits");
            RecoverySchema.requireUnits(remainingUnits, "remainingUnits");
        }
    }

    public record ConvertToDeficit(UUID demandId, long deficitUnits, String reasonToken)
            implements ActionOutcome {
        public ConvertToDeficit {
            demandId = RecoveryIds.require(demandId, "demandId");
            RecoverySchema.requireUnits(deficitUnits, "deficitUnits");
            if (deficitUnits == 0L) throw new IllegalArgumentException("deficitUnits must be positive");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }
    }

    public record AmbiguityTerminal(String reasonToken) implements ActionOutcome {
        public AmbiguityTerminal {
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }
    }

    private static void requireBudgets(long deadline, long remainingTicks) {
        if (deadline <= 0L) throw new IllegalArgumentException("hard deadline must be positive");
        if (remainingTicks < 0L || remainingTicks > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
            throw new IllegalArgumentException("remaining active-tick budget out of bounds");
        }
    }

    private static Map<String, TypedValue> normalizedCheckpoint(Map<String, TypedValue> values) {
        Objects.requireNonNull(values, "checkpoint");
        if (values.size() > RecoverySchema.MAX_TYPED_ARGS_PER_STEP) {
            throw new IllegalArgumentException("checkpoint field count out of bounds");
        }
        Map<String, TypedValue> sorted = new LinkedHashMap<>();
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                sorted.put(RecoverySchema.requireToken(entry.getKey(), "checkpoint key"),
                        Objects.requireNonNull(entry.getValue(), "checkpoint value")));
        return Collections.unmodifiableMap(sorted);
    }

    private static List<StepDisposition> sortedDispositions(
            List<StepDisposition> values,
            int frontier,
            int target
    ) {
        List<StepDisposition> result = sorted(values,
                value -> String.format("%04d:%s", value.stepOrder(), value.stepId()), "dispositions");
        if (result.size() != target - frontier) {
            throw new IllegalArgumentException("every crossed step requires exactly one disposition");
        }
        for (int i = 0; i < result.size(); i++) {
            if (result.get(i).stepOrder() != frontier + i) {
                throw new IllegalArgumentException("crossed-step dispositions are not contiguous");
            }
        }
        return result;
    }

    private static <T> List<T> sorted(
            List<T> values,
            java.util.function.Function<T, String> key,
            String field
    ) {
        Objects.requireNonNull(values, field);
        List<T> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, field + " member"));
        result.sort(Comparator.comparing(key));
        return List.copyOf(result);
    }
}
