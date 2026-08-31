package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.TicketOutboxDispatcher;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pure once-per-transition predicate checks for the REPAIR_SUCCEEDED notice. */
public final class RecoveryStatusTransitionSelfTest {
    private RecoveryStatusTransitionSelfTest() { }

    public static void runAll() {
        require(TaskChainRecoveryRuntimeManager.repairSucceededTransition(
                        ChainTicketState.VALIDATING, true, ChainTicketState.RUNNING, 2, 2),
                "validated recovery return did not notify");
        require(!TaskChainRecoveryRuntimeManager.repairSucceededTransition(
                        ChainTicketState.VALIDATING, false, ChainTicketState.RUNNING, 2, 2),
                "ordinary no-deficit resume was reported as a repair");
        require(!TaskChainRecoveryRuntimeManager.repairSucceededTransition(
                        ChainTicketState.REPLAYING, true, ChainTicketState.PENDING_CASH_IN, 2, 2),
                "recovery action completion notified before validation");
        require(!TaskChainRecoveryRuntimeManager.repairSucceededTransition(
                        ChainTicketState.VALIDATING, true, ChainTicketState.RUNNING, 1, 2),
                "repair notification accepted the wrong original cursor");
        ChainTicket.TerminalOutcome failed = new ChainTicket.TerminalOutcome(
                ChainTicketState.FAILED,
                SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON, 1L);
        require(SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON.equals(
                        TaskChainRecoveryRuntimeManager.terminalCallbackReason(failed)),
                "failed durable callback discarded its typed reason");
        ChainTicket.TerminalOutcome succeeded = new ChainTicket.TerminalOutcome(
                ChainTicketState.SUCCEEDED, "succeeded", 1L);
        require(TaskChainRecoveryRuntimeManager.terminalCallbackReason(succeeded).isEmpty(),
                "successful durable callback acquired a failure reason");
        terminalLifecycleTeardownAndBackoffAreBounded();
    }

    private static void terminalLifecycleTeardownAndBackoffAreBounded() {
        AtomicBoolean stopCompleted = new AtomicBoolean();
        require(TaskChainRecoveryRuntimeManager.terminalStopMayRun(
                        stopCompleted, "controller_shutdown"),
                "first durable stop was not admitted");
        require(!TaskChainRecoveryRuntimeManager.terminalStopMayRun(
                        stopCompleted, "controller_shutdown"),
                "terminal lifecycle retry admitted a second durable stop");

        long now = 1_900_000_000_000L;
        TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
        TicketOutboxDispatcher.DeliveryRecord pending =
                TicketOutboxDispatcher.DeliveryRecord.pending(
                        UUID.randomUUID(), UUID.randomUUID(), "controller_shutdown", now);
        TicketOutboxDispatcher.Decision attempt = dispatcher.poll(pending, now);
        TicketOutboxDispatcher.Decision orphaned = dispatcher.poll(
                attempt.candidate(), now + TicketOutboxDispatcher.FIRST_RETRY_MS);
        TicketOutboxDispatcher.DeliveryRecord recovered =
                TaskChainRecoveryRuntimeManager.recoverOrphanedOutboxDelivery(
                        dispatcher, orphaned);
        require(recovered.state() == TicketOutboxDispatcher.DeliveryState.PENDING
                        && recovered.nextEligibleEpochMs()
                        == attempt.candidate().nextEligibleEpochMs()
                        && dispatcher.poll(recovered, recovered.nextEligibleEpochMs()).action()
                        == TicketOutboxDispatcher.NextAction.PERSIST_THEN_DELIVER,
                "completed ATTEMPTING stage remained orphaned without a callback");
        TicketOutboxDispatcher.DeliveryRecord retry = dispatcher.onDestinationResult(
                attempt.candidate(), TicketOutboxDispatcher.DestinationResult.RETRYABLE_FAILURE, now);
        require(TaskChainRecoveryRuntimeManager.terminalLifecycleRetryDelayMillis(retry, now)
                        == TicketOutboxDispatcher.FIRST_RETRY_MS,
                "terminal lifecycle ignored the durable outbox retry boundary");
        require(TaskChainRecoveryRuntimeManager.terminalLifecycleRetryDelayMillis(
                        retry, retry.nextEligibleEpochMs()) == 10L,
                "eligible outbox retry did not return to the bounded lifecycle poll");
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
