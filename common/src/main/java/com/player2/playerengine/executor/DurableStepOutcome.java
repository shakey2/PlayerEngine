package com.player2.playerengine.executor;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.tasks.agentic.MineFailureToken;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded keyed completion used by durable plan continuation. Transition logs are never included: of a failed step only
 * a cancellation and the tokens of {@link MineFailureToken} are recognized.
 */
public record DurableStepOutcome(
        UUID operationId,
        String stepId,
        UUID attemptId,
        StepState state,
        String controlledReason,
        SchematicBuildTruth schematicTruth
) {
    private static final String CANCELLED = "cancelled";
    private static final String FATAL = StopReason.FATAL.name() + ":";

    public DurableStepOutcome(UUID operationId, String stepId, UUID attemptId,
            StepState state, String controlledReason) {
        this(operationId, stepId, attemptId, state, controlledReason, null);
    }

    public DurableStepOutcome {
        operationId = RecoveryIds.require(operationId, "operationId");
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        Objects.requireNonNull(state, "state");
        controlledReason = RecoverySchema.requireToken(controlledReason, "controlledReason");
        if (schematicTruth != null && !operationId.equals(schematicTruth.operationId()))
            throw new IllegalArgumentException();
    }

    public DurableStepOutcome withSchematicTruth(SchematicBuildTruth truth) {
        return new DurableStepOutcome(operationId, stepId, attemptId, state, controlledReason, truth);
    }

    public boolean successful() {
        return state == StepState.SUCCEEDED;
    }

    /** A stop or another job ended the step; that is no failure of the step. */
    public boolean cancelled() {
        return CANCELLED.equals(controlledReason);
    }

    public static DurableStepOutcome from(StepExecution execution) {
        Objects.requireNonNull(execution, "execution");
        if (!execution.isDurableKeyed()) {
            throw new IllegalArgumentException("execution is not durable-keyed");
        }
        String reason = switch (execution.getState()) {
            case SUCCEEDED -> "step_succeeded";
            case FAILED -> failureOf(execution);
            case ROLLED_BACK -> "step_rolled_back";
            case BLOCKED -> execution.cancellation() != null ? CANCELLED : "step_blocked";
            case SUSPENDED -> "step_suspended";
            case PENDING, RUNNING -> "step_nonterminal";
        };
        return new DurableStepOutcome(
                execution.getOperationId().orElseThrow(),
                execution.getStepId(),
                execution.getAttemptId().orElseThrow(),
                execution.getState(),
                reason);
    }

    private static String failureOf(StepExecution execution) {
        if (execution.cancellation() != null) return CANCELLED;
        String entry = execution.getLastLogEntry();
        int at = entry.indexOf(FATAL);
        String token = at < 0 ? "" : entry.substring(at + FATAL.length());
        return MineFailureToken.modelText(token).isPresent() ? token : "step_failed";
    }
}
