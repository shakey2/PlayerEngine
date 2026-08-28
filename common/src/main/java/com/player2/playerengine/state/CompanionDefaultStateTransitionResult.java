package com.player2.playerengine.state;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Result of one deduplicated transition attempt. */
public record CompanionDefaultStateTransitionResult(
        Outcome outcome,
        UUID actionId,
        long priorRevision,
        long newRevision,
        CompanionDefaultState desiredState,
        CompanionDefaultExecutionStatus executionStatus,
        Optional<String> controlledReasonToken,
        CompanionDefaultStateView currentView) {

    public enum Outcome {
        REJECTED,
        UNCHANGED,
        STALE_REVISION,
        SAVED_ACTIVE,
        SAVED_DEFERRED,
        SAVED_APPLY_PENDING
    }

    /** Explicit retry classification without expanding the shared Outcome switch vocabulary. */
    public enum RetryDisposition { NONE, REQUIRED, QUEUED, FAILED }

    public CompanionDefaultStateTransitionResult {
        outcome = Objects.requireNonNull(outcome, "outcome");
        actionId = Objects.requireNonNull(actionId, "actionId");
        if (priorRevision < 0L || newRevision < 0L) throw new IllegalArgumentException("negative revision");
        desiredState = Objects.requireNonNull(desiredState, "desiredState");
        executionStatus = Objects.requireNonNull(executionStatus, "executionStatus");
        controlledReasonToken = controlledReasonToken == null ? Optional.empty() : controlledReasonToken;
        currentView = Objects.requireNonNull(currentView, "currentView");
    }

    public RetryDisposition retryDisposition() {
        return switch (controlledReasonToken.orElse("")) {
            case "WRONG_THREAD_RETRY_REQUIRED" -> RetryDisposition.REQUIRED;
            case "WRONG_THREAD_RETRY_QUEUED" -> RetryDisposition.QUEUED;
            case "WRONG_THREAD_RETRY_FAILED" -> RetryDisposition.FAILED;
            default -> RetryDisposition.NONE;
        };
    }

    public boolean isRetryDisposition() {
        return retryDisposition() != RetryDisposition.NONE;
    }

    /** True only for retries whose terminal feedback is owned by the queued server-thread body. */
    public boolean isDeferredRetryDisposition() {
        RetryDisposition disposition = retryDisposition();
        return disposition == RetryDisposition.REQUIRED || disposition == RetryDisposition.QUEUED;
    }
}
