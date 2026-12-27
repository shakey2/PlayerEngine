package com.player2.playerengine.executor;

import com.player2.playerengine.util.Debug;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Mutable lifecycle tracker for a single TaskStep execution.
 *
 * Created in PENDING state by TaskStepExecutorAdapter. Every state change is
 * validated against the allowed transition table and emitted to the internal
 * debug log so transitions are observable without a code-level debugger.
 *
 * Package-private constructor and transitionTo — only TaskStepExecutorAdapter
 * drives transitions; callers observe via getState() / getLog().
 */
public class StepExecution {

    private final String stepId;
    private final String stepKind;
    private final UUID operationId;
    private final UUID attemptId;
    private final long startTimeMs;
    private StepState state;
    private final List<String> log;
    private Runnable beforeCancel;

    StepExecution(String stepId, String stepKind) {
        this(stepId, stepKind, null, null);
    }

    StepExecution(String stepId, String stepKind, UUID operationId, UUID attemptId) {
        if ((operationId == null) != (attemptId == null)) {
            throw new IllegalArgumentException("durable execution requires both operationId and attemptId");
        }
        this.stepId = stepId;
        this.stepKind = stepKind;
        this.operationId = operationId;
        this.attemptId = attemptId;
        this.startTimeMs = System.currentTimeMillis();
        this.state = StepState.PENDING;
        this.log = new ArrayList<>();
        Debug.logInternal("[StepExecution] " + stepId + " [" + stepKind + "] created in PENDING");
    }

    /**
     * Transition to {@code next} state, recording {@code reason} in the log.
     *
     * @throws IllegalStateException if the transition is not allowed by the
     *                               StepState table (programming error).
     */
    void transitionTo(StepState next, String reason) {
        if (!isValidTransition(this.state, next)) {
            throw new IllegalStateException(
                "[StepExecution] " + stepId + " illegal transition "
                + this.state + " -> " + next + " (reason: " + reason + ")"
            );
        }
        String entry = "[" + this.state + " -> " + next + "] " + reason;
        this.log.add(entry);
        this.state = next;
        Debug.logInternal("[StepExecution] " + stepId + " [" + stepKind + "] " + entry);
    }

    /**
     * Runs once when a stop or another job is about to end this step, before its task is stopped. The owner of the job
     * marks it as cancelled here, so that the task doesn't report a failure on its way out.
     */
    public void beforeCancel(Runnable action) {
        this.beforeCancel = action;
    }

    void cancelling() {
        Runnable action = this.beforeCancel;
        this.beforeCancel = null;
        if (action != null) {
            action.run();
        }
    }

    /** Why somebody ended this step from outside; null when the step ended by itself. */
    public StopReason cancellation() {
        if (this.state != StepState.FAILED && this.state != StepState.BLOCKED) {
            return null;
        }
        String entry = getLastLogEntry();
        String detail = entry.substring(entry.indexOf("] ") + 2);
        for (StopReason reason : StopReason.values()) {
            if (reason.name().startsWith("CANCELLED_")
                    && (detail.equals(reason.name()) || detail.startsWith(reason.name() + ":"))) {
                return reason;
            }
        }
        return null;
    }

    private static boolean isValidTransition(StepState from, StepState to) {
        switch (from) {
            case PENDING:
                return to == StepState.RUNNING || to == StepState.BLOCKED;
            case RUNNING:
                return to == StepState.SUCCEEDED
                    || to == StepState.FAILED
                    || to == StepState.ROLLED_BACK
                    || to == StepState.SUSPENDED;
            case SUSPENDED:
                return to == StepState.RUNNING || to == StepState.FAILED;
            case FAILED:
                return to == StepState.ROLLED_BACK;
            default:
                return false;
        }
    }

    /** Current lifecycle state. */
    public StepState getState() {
        return this.state;
    }

    /** Stable identifier within the enclosing Plan (for logging and ordering). */
    public String getStepId() {
        return this.stepId;
    }

    /** Descriptor of the action family, e.g. {@code follow_player}. */
    public String getStepKind() {
        return this.stepKind;
    }

    public Optional<UUID> getOperationId() {
        return Optional.ofNullable(operationId);
    }

    public Optional<UUID> getAttemptId() {
        return Optional.ofNullable(attemptId);
    }

    public boolean isDurableKeyed() {
        return operationId != null;
    }

    /** Wall-clock millisecond at which this execution was created. */
    public long getStartTimeMs() {
        return this.startTimeMs;
    }

    /**
     * Ordered, human-readable log of every state transition.
     * Each entry has the form {@code "[FROM -> TO] reason"}.
     */
    public List<String> getLog() {
        return Collections.unmodifiableList(this.log);
    }

    /**
     * Returns the last entry in the transition log, or an empty string if no transitions
     * have occurred yet. Useful for concise single-line failure summaries.
     */
    public String getLastLogEntry() {
        return log.isEmpty() ? "" : log.get(log.size() - 1);
    }

    /**
     * Wall-clock milliseconds elapsed since this execution was created.
     */
    public long getElapsedMs() {
        return System.currentTimeMillis() - startTimeMs;
    }

    /**
     * Returns {@code true} when no further transitions are possible.
     * Terminal states: SUCCEEDED, FAILED, ROLLED_BACK, BLOCKED.
     */
    public boolean isTerminal() {
        return this.state == StepState.SUCCEEDED
            || this.state == StepState.FAILED
            || this.state == StepState.ROLLED_BACK
            || this.state == StepState.BLOCKED;
    }

    @Override
    public String toString() {
        return "StepExecution{id=" + stepId + ", kind=" + stepKind + ", state=" + state + "}";
    }
}
