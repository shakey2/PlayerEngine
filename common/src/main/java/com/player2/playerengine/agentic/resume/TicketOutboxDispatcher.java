package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic adjacent state machine for terminal recovery-feedback delivery.
 *
 * <p>The immutable task outcome is intentionally absent from {@link DeliveryRecord}; exhausting this
 * dispatcher can only make delivery {@link DeliveryState#UNDELIVERABLE}. Integration persists every
 * candidate returned with {@link NextAction#PERSIST_THEN_DELIVER} before invoking the destination, and
 * persists all callback transitions before scheduling their next action. That ordering bounds attempts
 * across crashes. A crash after destination commit but before acknowledgement safely retries the stable
 * receipt against destination-owned deduplication.
 */
public final class TicketOutboxDispatcher {

    public static final int MAX_ATTEMPTS = 256;
    public static final long DELIVERY_HORIZON_MS = 30L * 24L * 60L * 60L * 1_000L;
    public static final long UNDELIVERABLE_INSPECTION_RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L;
    public static final long FIRST_RETRY_MS = 5_000L;
    public static final long SECOND_RETRY_MS = 30_000L;
    public static final long THIRD_RETRY_MS = 5L * 60L * 1_000L;
    public static final long MAX_RETRY_MS = 60L * 60L * 1_000L;

    /** Decide the next durable action without performing transport or mutating a task result. */
    public Decision poll(DeliveryRecord current, long nowEpochMs) {
        Objects.requireNonNull(current, "current");
        requireEpoch(nowEpochMs, "nowEpochMs");
        if (current.state().isTerminal()) {
            return Decision.none(current);
        }
        if (current.state() == DeliveryState.ATTEMPTING) {
            return new Decision(NextAction.WAIT_FOR_DESTINATION_CALLBACK, current, null);
        }
        if (current.state() == DeliveryState.DELIVERED_AWAITING_ACK) {
            return new Decision(NextAction.ACKNOWLEDGE_TICKET, current, null);
        }
        UndeliverableReason exhausted = exhaustedReason(current, nowEpochMs);
        if (exhausted != null) {
            return new Decision(NextAction.PERSIST_UNDELIVERABLE,
                    current.undeliverable(exhausted, nowEpochMs), exhausted);
        }
        if (nowEpochMs < current.nextEligibleEpochMs()) {
            return new Decision(NextAction.WAIT_FOR_RETRY_TIME, current, null);
        }

        int nextAttempt = current.attempts() + 1;
        long nextEligible = saturatingAdd(nowEpochMs, retryDelayAfterAttempt(nextAttempt));
        DeliveryRecord attempting = current.withAttempt(nextAttempt, nextEligible);
        return new Decision(NextAction.PERSIST_THEN_DELIVER, attempting, null);
    }

    /** Transition after the receipt-aware destination returns; persist the result before polling again. */
    public DeliveryRecord onDestinationResult(
            DeliveryRecord attempting,
            DestinationResult result,
            long nowEpochMs
    ) {
        requireState(attempting, DeliveryState.ATTEMPTING);
        Objects.requireNonNull(result, "result");
        requireEpoch(nowEpochMs, "nowEpochMs");
        return switch (result) {
            case APPENDED, ALREADY_PRESENT -> attempting.withState(DeliveryState.DELIVERED_AWAITING_ACK);
            case RETRYABLE_FAILURE -> retryOrUndeliverable(attempting, nowEpochMs);
            case PERMANENT_REJECTION -> attempting.undeliverable(
                    UndeliverableReason.DESTINATION_REJECTED, nowEpochMs);
        };
    }

    /** Transition only after the ticket store reports a durable outbox acknowledgement. */
    public DeliveryRecord onAcknowledgementResult(
            DeliveryRecord delivered,
            AcknowledgementResult result,
            long nowEpochMs
    ) {
        requireState(delivered, DeliveryState.DELIVERED_AWAITING_ACK);
        Objects.requireNonNull(result, "result");
        requireEpoch(nowEpochMs, "nowEpochMs");
        if (result == AcknowledgementResult.ACKNOWLEDGED) {
            return delivered.acknowledged(nowEpochMs);
        }
        return retryOrUndeliverable(delivered, nowEpochMs);
    }

    /**
     * Recover a persisted in-flight state after process loss. The consumed attempt remains counted and
     * delivery becomes retryable no earlier than its already-persisted retry time.
     */
    public DeliveryRecord recoverAfterRestart(DeliveryRecord persisted) {
        Objects.requireNonNull(persisted, "persisted");
        return persisted.state() == DeliveryState.ATTEMPTING
                ? persisted.withState(DeliveryState.PENDING)
                : persisted;
    }

    /** Convenience wrapper; callers still persist the ATTEMPTING record before invoking this method. */
    public DeliveryRecord executePreparedDelivery(
            DeliveryRecord attempting,
            Destination destination,
            long nowEpochMs
    ) {
        requireState(attempting, DeliveryState.ATTEMPTING);
        Objects.requireNonNull(destination, "destination");
        DestinationResult result;
        try {
            result = Objects.requireNonNull(
                    destination.enqueueOnce(attempting.receiptId(), attempting.controlledReason()),
                    "destination result");
        } catch (RuntimeException ignored) {
            result = DestinationResult.RETRYABLE_FAILURE;
        }
        return onDestinationResult(attempting, result, nowEpochMs);
    }

    /** Convenience wrapper for synchronous adapters; async stores call {@link #onAcknowledgementResult}. */
    public DeliveryRecord executePreparedAcknowledgement(
            DeliveryRecord delivered,
            Acknowledger acknowledger,
            long nowEpochMs
    ) {
        requireState(delivered, DeliveryState.DELIVERED_AWAITING_ACK);
        Objects.requireNonNull(acknowledger, "acknowledger");
        AcknowledgementResult result;
        try {
            result = Objects.requireNonNull(
                    acknowledger.acknowledge(delivered.operationId(), delivered.receiptId()),
                    "acknowledgement result");
        } catch (RuntimeException ignored) {
            result = AcknowledgementResult.RETRYABLE_FAILURE;
        }
        return onAcknowledgementResult(delivered, result, nowEpochMs);
    }

    public static long retryDelayAfterAttempt(int completedAttempt) {
        if (completedAttempt <= 0) {
            throw new IllegalArgumentException("attempt must be positive");
        }
        return switch (completedAttempt) {
            case 1 -> FIRST_RETRY_MS;
            case 2 -> SECOND_RETRY_MS;
            case 3 -> THIRD_RETRY_MS;
            default -> MAX_RETRY_MS;
        };
    }

    private static DeliveryRecord retryOrUndeliverable(DeliveryRecord current, long nowEpochMs) {
        UndeliverableReason exhausted = exhaustedReason(current, nowEpochMs);
        if (exhausted != null) {
            return current.undeliverable(exhausted, nowEpochMs);
        }
        long nextEligible = Math.max(current.nextEligibleEpochMs(),
                saturatingAdd(nowEpochMs, retryDelayAfterAttempt(current.attempts())));
        return current.pendingAt(nextEligible);
    }

    private static UndeliverableReason exhaustedReason(DeliveryRecord current, long nowEpochMs) {
        if (current.attempts() >= MAX_ATTEMPTS) {
            return UndeliverableReason.ATTEMPT_LIMIT;
        }
        if (nowEpochMs >= current.terminalCommittedEpochMs()
                && nowEpochMs - current.terminalCommittedEpochMs() >= DELIVERY_HORIZON_MS) {
            return UndeliverableReason.AGE_LIMIT;
        }
        return null;
    }

    private static long saturatingAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private static void requireState(DeliveryRecord record, DeliveryState expected) {
        Objects.requireNonNull(record, "record");
        if (record.state() != expected) {
            throw new IllegalStateException("outbox delivery state mismatch");
        }
    }

    private static void requireEpoch(long epochMs, String field) {
        if (epochMs < 0L) {
            throw new IllegalArgumentException(field + " must be non-negative");
        }
    }

    @FunctionalInterface
    public interface Destination {
        DestinationResult enqueueOnce(UUID receiptId, String controlledReason);
    }

    @FunctionalInterface
    public interface Acknowledger {
        AcknowledgementResult acknowledge(UUID operationId, UUID receiptId);
    }

    public enum DestinationResult { APPENDED, ALREADY_PRESENT, RETRYABLE_FAILURE, PERMANENT_REJECTION }

    public enum AcknowledgementResult { ACKNOWLEDGED, RETRYABLE_FAILURE }

    public enum DeliveryState {
        PENDING,
        ATTEMPTING,
        DELIVERED_AWAITING_ACK,
        ACKNOWLEDGED,
        UNDELIVERABLE;

        public boolean isTerminal() {
            return this == ACKNOWLEDGED || this == UNDELIVERABLE;
        }
    }

    public enum NextAction {
        NONE,
        WAIT_FOR_RETRY_TIME,
        WAIT_FOR_DESTINATION_CALLBACK,
        PERSIST_THEN_DELIVER,
        ACKNOWLEDGE_TICKET,
        PERSIST_UNDELIVERABLE
    }

    public enum UndeliverableReason { ATTEMPT_LIMIT, AGE_LIMIT, DESTINATION_REJECTED }

    public record Decision(
            NextAction action,
            DeliveryRecord candidate,
            UndeliverableReason undeliverableReason
    ) {
        public Decision {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(candidate, "candidate");
            if ((action == NextAction.PERSIST_UNDELIVERABLE) != (undeliverableReason != null)) {
                throw new IllegalArgumentException("undeliverable decision mismatch");
            }
        }

        static Decision none(DeliveryRecord record) {
            return new Decision(NextAction.NONE, record, null);
        }
    }

    public record DeliveryRecord(
            UUID operationId,
            UUID receiptId,
            String controlledReason,
            long terminalCommittedEpochMs,
            int attempts,
            long nextEligibleEpochMs,
            DeliveryState state,
            long deliveryTerminalEpochMs,
            UndeliverableReason undeliverableReason
    ) {
        public DeliveryRecord {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(receiptId, "receiptId");
            controlledReason = RecoverySchema.requireToken(controlledReason, "controlledReason");
            if (terminalCommittedEpochMs <= 0L) {
                throw new IllegalArgumentException("terminal commit epoch must be positive");
            }
            if (attempts < 0 || attempts > MAX_ATTEMPTS) {
                throw new IllegalArgumentException("delivery attempts out of bounds");
            }
            requireEpoch(nextEligibleEpochMs, "nextEligibleEpochMs");
            Objects.requireNonNull(state, "state");
            requireEpoch(deliveryTerminalEpochMs, "deliveryTerminalEpochMs");
            if (state.isTerminal() != (deliveryTerminalEpochMs > 0L)) {
                throw new IllegalArgumentException("delivery terminal timestamp mismatch");
            }
            if (state.isTerminal() && deliveryTerminalEpochMs < terminalCommittedEpochMs) {
                throw new IllegalArgumentException("delivery terminal state precedes task terminal commit");
            }
            if ((state == DeliveryState.UNDELIVERABLE) != (undeliverableReason != null)) {
                throw new IllegalArgumentException("undeliverable reason mismatch");
            }
        }

        public static DeliveryRecord pending(
                UUID operationId,
                UUID receiptId,
                String controlledReason,
                long terminalCommittedEpochMs
        ) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, 0, terminalCommittedEpochMs,
                    DeliveryState.PENDING, 0L, null);
        }

        DeliveryRecord withAttempt(int nextAttempt, long nextEligible) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, nextAttempt, nextEligible,
                    DeliveryState.ATTEMPTING, 0L, null);
        }

        DeliveryRecord withState(DeliveryState nextState) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, attempts, nextEligibleEpochMs,
                    nextState, 0L, null);
        }

        DeliveryRecord pendingAt(long nextEligible) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, attempts, nextEligible,
                    DeliveryState.PENDING, 0L, null);
        }

        DeliveryRecord acknowledged(long nowEpochMs) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, attempts, nextEligibleEpochMs,
                    DeliveryState.ACKNOWLEDGED, Math.max(nowEpochMs, terminalCommittedEpochMs), null);
        }

        DeliveryRecord undeliverable(UndeliverableReason reason, long nowEpochMs) {
            return new DeliveryRecord(operationId, receiptId, controlledReason,
                    terminalCommittedEpochMs, attempts, nextEligibleEpochMs,
                    DeliveryState.UNDELIVERABLE, Math.max(nowEpochMs, terminalCommittedEpochMs),
                    Objects.requireNonNull(reason, "reason"));
        }

        /** UNDELIVERABLE adjacent state remains inspectable for a further seven days. */
        public boolean undeliverablePruneEligible(long nowEpochMs) {
            requireEpoch(nowEpochMs, "nowEpochMs");
            return state == DeliveryState.UNDELIVERABLE
                    && nowEpochMs >= deliveryTerminalEpochMs
                    && nowEpochMs - deliveryTerminalEpochMs >= UNDELIVERABLE_INSPECTION_RETENTION_MS;
        }
    }
}
