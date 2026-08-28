package com.player2.playerengine.agentic.resume;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Detached action/fault simulator that enforces action -> VALIDATING -> replan transitions. */
public final class RecoveryPlannerSimulator {

    private RecoveryPlannerSimulator() {}

    public static SimulationState start(RecoveryPlanner.PlanningRequest request, long nowEpochMs) {
        Objects.requireNonNull(request, "request");
        RecoveryPlanner.Result plan = RecoveryPlanner.plan(request);
        RecoveryRetryBudget budget = new RecoveryRetryBudget(
                request.snapshot().hardDeadlineEpochMs(), request.snapshot().originalActiveTickBudget(),
                request.remainingActiveTickBudget(), request.snapshot().steps().size(),
                0, 0, Map.of(), java.util.List.of());
        RecoveryRetryBudget.Update round = budget.beginRound(nowEpochMs);
        if (!round.allowed()) return new SimulationState(request, plan, round.budget(), round.status());
        RecoveryRetryBudget.Update observed = round.budget().observe(plan.fingerprint(), nowEpochMs);
        return new SimulationState(request, plan, observed.budget(), observed.status());
    }

    public static Transition executeNext(
            SimulationState state,
            long nowEpochMs,
            long activeTicksConsumed,
            FaultModel faults
    ) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(faults, "faults");
        if (state.terminalStatus() != RecoveryRetryBudget.Status.OK
                || state.plan().outcome() != RecoveryPlanner.Outcome.RECOVERY_PLANNED) {
            return new Transition(state, null, state.terminalStatus());
        }
        RecoveryOverlay overlay = state.plan().overlay();
        RecoveryOverlay running = overlay.beginCurrentAction();
        RecoveryOverlay.Action action = running.actions().get(running.actionCursor());
        String stepId = action instanceof RecoveryOverlay.ReplayAction replay
                ? replay.stepId() : ((RecoveryOverlay.ReacquireAction) action).consumerStepId();
        String phase = action instanceof RecoveryOverlay.ReplayAction ? "replaying" : "reacquiring";
        RecoveryRetryBudget.AttemptKey key = new RecoveryRetryBudget.AttemptKey(
                stepId, phase, "simulation_action");
        RecoveryRetryBudget.Update reserved = state.budget().beginExecution(
                key, nowEpochMs, activeTicksConsumed);
        if (!reserved.allowed()) {
            return new Transition(new SimulationState(state.request(), state.plan(),
                    reserved.budget(), reserved.status()), running.interrupted(), reserved.status());
        }
        FaultDecision decision = Objects.requireNonNull(faults.beforeAction(action), "fault decision");
        if (decision == FaultDecision.AMBIGUOUS) {
            RecoveryPlanner.Result blocked = new RecoveryPlanner.Result(
                    RecoveryPlanner.Outcome.BLOCKED, RecoveryPlanner.Reason.AMBIGUOUS_EFFECT,
                    running.interrupted(), state.plan().fingerprint());
            SimulationState terminal = new SimulationState(state.request(), blocked,
                    reserved.budget(), RecoveryRetryBudget.Status.CYCLE_REPEAT);
            return new Transition(terminal, running.interrupted(), terminal.terminalStatus());
        }

        Map<ResourceKey, Long> live = new TreeMap<>(
                state.request().observation().relevantLiveCounts());
        if (decision == FaultDecision.APPLY) apply(action, state.request().snapshot(), live);
        RecoveryOverlay validated = running.returnToValidating();
        RecoveryPlanner.LiveObservation prior = state.request().observation();
        RecoveryPlanner.LiveObservation nextObservation = new RecoveryPlanner.LiveObservation(
                live, prior.verifiedPostconditionStepIds(), prior.replayCertifiedStepIds(),
                prior.ambiguousEffectIds(), prior.worldVerification());
        RecoveryPlanner.PlanningRequest nextRequest = new RecoveryPlanner.PlanningRequest(
                state.request().snapshot(), state.request().originalResumeTarget(),
                Math.addExact(state.request().supplyPlanRevision(), 1L),
                reserved.budget().remainingActiveTickBudget(),
                decision == FaultDecision.APPLY
                        ? Math.min(RecoverySchema.MAX_RECOVERY_ACTIONS,
                        state.request().recoveryProgressCursor() + 1)
                        : state.request().recoveryProgressCursor(),
                nextObservation, state.request().providers());
        RecoveryPlanner.Result replanned = RecoveryPlanner.plan(nextRequest);
        RecoveryRetryBudget.Update observed = reserved.budget().observe(replanned.fingerprint(), nowEpochMs);
        SimulationState next = new SimulationState(nextRequest, replanned,
                observed.budget(), observed.status());
        return new Transition(next, validated, observed.status());
    }

    /** Preserves the exact overlay, target, cursor, operation, callback lineage, and supply-plan revision. */
    public static SimulationState interrupt(SimulationState state) {
        Objects.requireNonNull(state, "state");
        RecoveryOverlay overlay = state.plan().overlay();
        if (overlay == null) return state;
        RecoveryPlanner.Result interrupted = new RecoveryPlanner.Result(state.plan().outcome(),
                state.plan().reason(), overlay.interrupted(), state.plan().fingerprint());
        return new SimulationState(state.request(), interrupted, state.budget(), state.terminalStatus());
    }

    public static SimulationState resumeSameTicket(SimulationState state) {
        Objects.requireNonNull(state, "state");
        RecoveryOverlay overlay = state.plan().overlay();
        if (overlay == null) return state;
        RecoveryPlanner.Result resumed = new RecoveryPlanner.Result(state.plan().outcome(),
                state.plan().reason(), overlay.withPhase(RecoveryOverlay.Phase.VALIDATING),
                state.plan().fingerprint());
        return new SimulationState(state.request(), resumed, state.budget(), state.terminalStatus());
    }

    private static void apply(
            RecoveryOverlay.Action action,
            DurableChainSnapshot snapshot,
            Map<ResourceKey, Long> live
    ) {
        if (action instanceof RecoveryOverlay.ReacquireAction reacquire) {
            add(live, reacquire.selector().species().get(0), reacquire.outstandingUnits());
            return;
        }
        RecoveryOverlay.ReplayAction replay = (RecoveryOverlay.ReplayAction) action;
        for (StepRecoveryContract step : snapshot.steps()) {
            if (!step.stepId().equals(replay.stepId())) continue;
            for (ResourceEffect effect : step.outputs()) {
                if (!effect.batchGroupId().equals(replay.batchGroupId())) continue;
                long produced;
                if (effect.yield() instanceof YieldContract.FixedBatch fixed) {
                    produced = RecoverySchema.checkedMultiply(
                            fixed.unitsPerBatch(), replay.batchCount(), "simulated replay output");
                } else if (effect.yield() instanceof YieldContract.BoundedLiveTarget) {
                    produced = replay.outstandingUnits();
                } else {
                    continue;
                }
                add(live, effect.selector().species().get(0), produced);
            }
        }
    }

    private static void add(Map<ResourceKey, Long> live, ResourceKey key, long units) {
        live.put(key, RecoverySchema.checkedAdd(live.getOrDefault(key, 0L), units,
                "simulated live units"));
    }

    public record SimulationState(
            RecoveryPlanner.PlanningRequest request,
            RecoveryPlanner.Result plan,
            RecoveryRetryBudget budget,
            RecoveryRetryBudget.Status terminalStatus
    ) {
        public SimulationState {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(budget, "budget");
            Objects.requireNonNull(terminalStatus, "terminalStatus");
            if (budget.originalHardDeadlineEpochMs() != request.snapshot().hardDeadlineEpochMs()
                    || budget.originalActiveTickBudget() != request.snapshot().originalActiveTickBudget()) {
                throw new IllegalArgumentException("simulation deadline/budget identity drift");
            }
        }
    }

    public record Transition(
            SimulationState next,
            RecoveryOverlay completedOverlay,
            RecoveryRetryBudget.Status status
    ) {
        public Transition {
            Objects.requireNonNull(next, "next");
            Objects.requireNonNull(status, "status");
            if (completedOverlay != null
                    && completedOverlay.phase() != RecoveryOverlay.Phase.VALIDATING
                    && completedOverlay.phase() != RecoveryOverlay.Phase.WAITING_CONTEXT) {
                throw new IllegalArgumentException("action transition did not quiesce into validation/wait");
            }
        }
    }

    @FunctionalInterface
    public interface FaultModel {
        FaultDecision beforeAction(RecoveryOverlay.Action action);

        static FaultModel none() { return ignored -> FaultDecision.APPLY; }
        static FaultModel loseOutput() { return ignored -> FaultDecision.DROP_OUTPUT; }
    }

    public enum FaultDecision { APPLY, DROP_OUTPUT, AMBIGUOUS }
}
