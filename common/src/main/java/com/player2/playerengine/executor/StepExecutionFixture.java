package com.player2.playerengine.executor;

/**
 * Offline test support: a terminal {@link StepExecution} driven through the real transition table, as the
 * {@link TaskStepExecutorAdapter} leaves it for a completion callback (PENDING -> RUNNING -> {@code state}).
 */
public final class StepExecutionFixture {
    private StepExecutionFixture() {}

    public static StepExecution terminal(String stepId, String stepKind, StepState state, String reason) {
        StepExecution execution = new StepExecution(stepId, stepKind);
        execution.transitionTo(StepState.RUNNING, "submitted_to_chain");
        execution.transitionTo(state, reason);
        return execution;
    }
}
