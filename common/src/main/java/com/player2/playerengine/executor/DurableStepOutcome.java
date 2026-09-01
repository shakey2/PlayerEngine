package com.player2.playerengine.executor;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import java.util.Objects;
import java.util.UUID;

/** Bounded keyed completion used by durable plan continuation; transition logs are never included. */
public record DurableStepOutcome(
        UUID operationId,
        String stepId,
        UUID attemptId,
        StepState state,
        String controlledReason,
        SchematicBuildTruth schematicTruth
) {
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

    public static DurableStepOutcome from(StepExecution execution) {
        Objects.requireNonNull(execution, "execution");
        if (!execution.isDurableKeyed()) {
            throw new IllegalArgumentException("execution is not durable-keyed");
        }
        String reason = switch (execution.getState()) {
            case SUCCEEDED -> "step_succeeded";
            case FAILED -> "step_failed";
            case ROLLED_BACK -> "step_rolled_back";
            case BLOCKED -> "step_blocked";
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
}
