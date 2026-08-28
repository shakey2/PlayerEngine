package com.player2.playerengine.agentic.resume;

import java.util.UUID;

/** Deterministic checks for retry timing, crash recovery, acknowledgement, and terminal delivery bounds. */
public final class TicketOutboxDispatcherSelfTest {

    private TicketOutboxDispatcherSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("TicketOutboxDispatcherSelfTest: all checks passed");
    }

    public static void runAll() {
        retryScheduleIsExact();
        deliveryThenAckStateMachine();
        acknowledgementFailuresUseBoundedDeliverySchedule();
        restartRetainsConsumedAttempt();
        attemptAndAgeBoundsBecomeUndeliverable();
    }

    private static void retryScheduleIsExact() {
        require(TicketOutboxDispatcher.retryDelayAfterAttempt(1) == 5_000L,
                "first retry must be five seconds");
        require(TicketOutboxDispatcher.retryDelayAfterAttempt(2) == 30_000L,
                "second retry must be thirty seconds");
        require(TicketOutboxDispatcher.retryDelayAfterAttempt(3) == 300_000L,
                "third retry must be five minutes");
        require(TicketOutboxDispatcher.retryDelayAfterAttempt(4) == 3_600_000L,
                "later retries must cap at one hour");
        require(TicketOutboxDispatcher.retryDelayAfterAttempt(200) == 3_600_000L,
                "one-hour cap must remain stable");
    }

    private static void deliveryThenAckStateMachine() {
        TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
        long committed = 10_000L;
        TicketOutboxDispatcher.DeliveryRecord pending = TicketOutboxDispatcher.DeliveryRecord.pending(
                id(1L), id(2L), "succeeded", committed);

        TicketOutboxDispatcher.Decision first = dispatcher.poll(pending, committed);
        require(first.action() == TicketOutboxDispatcher.NextAction.PERSIST_THEN_DELIVER,
                "due pending delivery must persist ATTEMPTING before transport");
        require(first.candidate().attempts() == 1, "first attempt must be consumed before transport");
        TicketOutboxDispatcher.DeliveryRecord delivered = dispatcher.onDestinationResult(
                first.candidate(), TicketOutboxDispatcher.DestinationResult.APPENDED, committed + 1L);
        require(delivered.state() == TicketOutboxDispatcher.DeliveryState.DELIVERED_AWAITING_ACK,
                "durable destination commit must advance to acknowledgement");
        require(dispatcher.poll(delivered, committed + 2L).action()
                        == TicketOutboxDispatcher.NextAction.ACKNOWLEDGE_TICKET,
                "destination commit must request ticket acknowledgement");

        TicketOutboxDispatcher.DeliveryRecord retry = dispatcher.onAcknowledgementResult(
                delivered, TicketOutboxDispatcher.AcknowledgementResult.RETRYABLE_FAILURE, committed + 3L);
        require(retry.state() == TicketOutboxDispatcher.DeliveryState.PENDING,
                "failed acknowledgement must remain retryable");
        require(dispatcher.poll(retry, retry.nextEligibleEpochMs() - 1L).action()
                        == TicketOutboxDispatcher.NextAction.WAIT_FOR_RETRY_TIME,
                "retry must honor persisted backoff");

        TicketOutboxDispatcher.DeliveryRecord secondAttempt =
                dispatcher.poll(retry, retry.nextEligibleEpochMs()).candidate();
        TicketOutboxDispatcher.DeliveryRecord alreadyPresent = dispatcher.onDestinationResult(
                secondAttempt, TicketOutboxDispatcher.DestinationResult.ALREADY_PRESENT,
                retry.nextEligibleEpochMs());
        TicketOutboxDispatcher.DeliveryRecord acknowledged = dispatcher.onAcknowledgementResult(
                alreadyPresent, TicketOutboxDispatcher.AcknowledgementResult.ACKNOWLEDGED,
                retry.nextEligibleEpochMs() + 1L);
        require(acknowledged.state() == TicketOutboxDispatcher.DeliveryState.ACKNOWLEDGED,
                "duplicate destination append followed by durable ack must finish once");
        require(dispatcher.poll(acknowledged, acknowledged.deliveryTerminalEpochMs()).action()
                        == TicketOutboxDispatcher.NextAction.NONE,
                "acknowledged delivery must remain immutable");
    }

    private static void restartRetainsConsumedAttempt() {
        TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
        long committed = 20_000L;
        TicketOutboxDispatcher.DeliveryRecord attempting = dispatcher.poll(
                TicketOutboxDispatcher.DeliveryRecord.pending(
                        id(3L), id(4L), "recovery_exhausted", committed),
                committed).candidate();
        TicketOutboxDispatcher.DeliveryRecord recovered = dispatcher.recoverAfterRestart(attempting);
        require(recovered.state() == TicketOutboxDispatcher.DeliveryState.PENDING,
                "in-flight restart must become retryable");
        require(recovered.attempts() == 1, "restart must not reset the consumed attempt counter");
        require(recovered.nextEligibleEpochMs() == attempting.nextEligibleEpochMs(),
                "restart must preserve the persisted backoff timestamp");
    }

    private static void acknowledgementFailuresUseBoundedDeliverySchedule() {
        TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
        long committed = 15_000L;
        TicketOutboxDispatcher.DeliveryRecord firstAttempt = dispatcher.poll(
                TicketOutboxDispatcher.DeliveryRecord.pending(
                        id(21L), id(22L), "succeeded", committed), committed).candidate();
        TicketOutboxDispatcher.DeliveryRecord firstDelivered = dispatcher.onDestinationResult(
                firstAttempt, TicketOutboxDispatcher.DestinationResult.APPENDED, committed + 1L);
        long firstFailure = committed + 2L;
        TicketOutboxDispatcher.DeliveryRecord firstRetry = dispatcher.onAcknowledgementResult(
                firstDelivered, TicketOutboxDispatcher.AcknowledgementResult.RETRYABLE_FAILURE,
                firstFailure);
        require(firstRetry.nextEligibleEpochMs() - firstFailure
                        == TicketOutboxDispatcher.FIRST_RETRY_MS,
                "first durable-ack failure must persist the five-second retry");

        TicketOutboxDispatcher.DeliveryRecord secondAttempt = dispatcher.poll(
                firstRetry, firstRetry.nextEligibleEpochMs()).candidate();
        TicketOutboxDispatcher.DeliveryRecord secondDelivered = dispatcher.onDestinationResult(
                secondAttempt, TicketOutboxDispatcher.DestinationResult.ALREADY_PRESENT,
                firstRetry.nextEligibleEpochMs());
        long secondFailure = firstRetry.nextEligibleEpochMs() + 1L;
        TicketOutboxDispatcher.DeliveryRecord secondRetry = dispatcher.onAcknowledgementResult(
                secondDelivered, TicketOutboxDispatcher.AcknowledgementResult.RETRYABLE_FAILURE,
                secondFailure);
        require(secondRetry.nextEligibleEpochMs() - secondFailure
                        == TicketOutboxDispatcher.SECOND_RETRY_MS,
                "second durable-ack failure must persist the thirty-second retry");

        TicketOutboxDispatcher.DeliveryRecord finalDelivered = new TicketOutboxDispatcher.DeliveryRecord(
                id(23L), id(24L), "succeeded", committed, TicketOutboxDispatcher.MAX_ATTEMPTS,
                committed, TicketOutboxDispatcher.DeliveryState.DELIVERED_AWAITING_ACK, 0L, null);
        TicketOutboxDispatcher.DeliveryRecord bounded = dispatcher.onAcknowledgementResult(
                finalDelivered, TicketOutboxDispatcher.AcknowledgementResult.RETRYABLE_FAILURE,
                committed + 1L);
        require(bounded.state() == TicketOutboxDispatcher.DeliveryState.UNDELIVERABLE
                        && bounded.undeliverableReason()
                        == TicketOutboxDispatcher.UndeliverableReason.ATTEMPT_LIMIT,
                "durable-ack failure at the attempt bound must become undeliverable");
    }

    private static void attemptAndAgeBoundsBecomeUndeliverable() {
        TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
        long committed = 30_000L;
        TicketOutboxDispatcher.DeliveryRecord finalSuccessFixture = new TicketOutboxDispatcher.DeliveryRecord(
                id(5L), id(6L), "succeeded", committed,
                TicketOutboxDispatcher.MAX_ATTEMPTS - 1, committed,
                TicketOutboxDispatcher.DeliveryState.PENDING, 0L, null);
        TicketOutboxDispatcher.DeliveryRecord finalSuccessfulAttempt =
                dispatcher.poll(finalSuccessFixture, committed).candidate();
        TicketOutboxDispatcher.DeliveryRecord finalDelivery = dispatcher.onDestinationResult(
                finalSuccessfulAttempt, TicketOutboxDispatcher.DestinationResult.APPENDED, committed + 1L);
        require(dispatcher.poll(finalDelivery, committed + 2L).action()
                        == TicketOutboxDispatcher.NextAction.ACKNOWLEDGE_TICKET,
                "a successful 256th delivery must still receive its acknowledgement attempt");
        require(dispatcher.onAcknowledgementResult(finalDelivery,
                        TicketOutboxDispatcher.AcknowledgementResult.ACKNOWLEDGED, committed + 3L).state()
                        == TicketOutboxDispatcher.DeliveryState.ACKNOWLEDGED,
                "successful final attempt must acknowledge instead of becoming undeliverable");

        TicketOutboxDispatcher.DeliveryRecord nearLimit = new TicketOutboxDispatcher.DeliveryRecord(
                id(7L), id(8L), "deadline_exhausted", committed,
                TicketOutboxDispatcher.MAX_ATTEMPTS - 1, committed,
                TicketOutboxDispatcher.DeliveryState.PENDING, 0L, null);
        TicketOutboxDispatcher.DeliveryRecord finalAttempt = dispatcher.poll(nearLimit, committed).candidate();
        TicketOutboxDispatcher.DeliveryRecord attemptsExhausted = dispatcher.onDestinationResult(
                finalAttempt, TicketOutboxDispatcher.DestinationResult.RETRYABLE_FAILURE, committed + 1L);
        require(attemptsExhausted.state() == TicketOutboxDispatcher.DeliveryState.UNDELIVERABLE,
                "256th failed attempt must become terminally undeliverable");
        require(attemptsExhausted.undeliverableReason()
                        == TicketOutboxDispatcher.UndeliverableReason.ATTEMPT_LIMIT,
                "attempt bound must retain a controlled reason");
        require(!attemptsExhausted.undeliverablePruneEligible(
                        attemptsExhausted.deliveryTerminalEpochMs()
                                + TicketOutboxDispatcher.UNDELIVERABLE_INSPECTION_RETENTION_MS - 1L),
                "undeliverable state must remain inspectable for seven full days");
        require(attemptsExhausted.undeliverablePruneEligible(
                        attemptsExhausted.deliveryTerminalEpochMs()
                                + TicketOutboxDispatcher.UNDELIVERABLE_INSPECTION_RETENTION_MS),
                "undeliverable state may become prune-eligible after seven days");

        TicketOutboxDispatcher.DeliveryRecord aged = TicketOutboxDispatcher.DeliveryRecord.pending(
                id(9L), id(10L), "process_restart_orphaned", committed);
        TicketOutboxDispatcher.Decision ageDecision = dispatcher.poll(
                aged, committed + TicketOutboxDispatcher.DELIVERY_HORIZON_MS);
        require(ageDecision.action() == TicketOutboxDispatcher.NextAction.PERSIST_UNDELIVERABLE,
                "30-day horizon must stop delivery before another attempt");
        require(ageDecision.undeliverableReason()
                        == TicketOutboxDispatcher.UndeliverableReason.AGE_LIMIT,
                "age bound must retain a controlled reason");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static UUID id(long value) {
        return new UUID(30L, value);
    }
}
