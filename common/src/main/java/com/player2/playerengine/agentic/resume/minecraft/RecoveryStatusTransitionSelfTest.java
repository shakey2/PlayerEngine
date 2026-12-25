package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStoreSelfTest;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.RecoveryProgressFingerprint;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.ReplayClass;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TicketOutboxDispatcher;
import com.player2.playerengine.agentic.resume.TypedValue;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.network.chat.Component;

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
        theEndTellsOnlyWhatTheStepsDidNot();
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

    /** The steps tell their own results. The end adds the farm's, which has none, and a repair once. */
    private static void theEndTellsOnlyWhatTheStepsDidNot() {
        Component repair = Component.translatable("message.playerengine.recovery.repair_succeeded");
        Component farm = Component.translatable("message.playerengine.farming.setup.ready", "12 64 -30");
        for (String kind : List.of(AgenticSchemas.STEP_GATHER_LOOSE_ITEMS, AgenticSchemas.STEP_MINE_BLOCK,
                AgenticSchemas.STEP_SMELT_ITEMS)) {
            lines(kind, false, false, false, List.of());
            lines(kind, true, false, false, List.of()); // a pause for a fight repairs nothing
            lines(kind, true, true, false, List.of(repair));
            lines(kind, true, true, true, List.of()); // she said it when the plan went on
        }
        lines(AgenticSchemas.STEP_SETUP_FARM, false, false, false, List.of(farm));
        lines(AgenticSchemas.STEP_SETUP_FARM, true, true, false, List.of(farm, repair));
        lines(AgenticSchemas.STEP_SETUP_FARM, true, true, true, List.of(farm));
        ChainTicket failed = ended(AgenticSchemas.STEP_MINE_BLOCK, ChainTicketState.FAILED, "retry_exhausted",
                true, true);
        require(TaskChainRecoveryRuntimeManager.terminalPlayerLines(failed, true).equals(List.of(
                        Component.translatable("message.playerengine.recovery.retry_exhausted"))),
                "a failure lost its line");
    }

    private static void lines(String kind, boolean resumed, boolean repaired, boolean told, List<Component> expected) {
        List<Component> lines = TaskChainRecoveryRuntimeManager.terminalPlayerLines(
                ended(kind, ChainTicketState.SUCCEEDED, "succeeded", resumed, repaired), told);
        require(lines.equals(expected), kind + " resumed=" + resumed + " repaired=" + repaired + " told=" + told
                + ": " + lines);
    }

    /** The recovery records come from the budget's own counting. */
    private static ChainTicket ended(String kind, ChainTicketState state, String reason, boolean resumed,
            boolean repaired) {
        ChainTicket base = ChainTicketStoreSelfTest.fixture(state, UUID.randomUUID(), UUID.randomUUID(),
                1_900_000_000_000L, false);
        DurableChainSnapshot plan = base.plan().snapshot();
        StepRecoveryContract step = new StepRecoveryContract("step_0", 0, kind, 1,
                Map.of("center", new TypedValue.CoordinateValue("minecraft:overworld", 12, 64, -30)),
                List.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT, RetryContract.none(),
                "playerengine:test_checkpoint", "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(plan.operationId(), plan.executionId(),
                plan.completionReceiptId(), List.of(step), List.of(), plan.hardDeadlineEpochMs(),
                plan.originalActiveTickBudget());
        RecoveryRetryBudget budget = RecoveryRetryBudget.initial(snapshot);
        if (resumed) budget = budget.observe(RecoveryProgressFingerprint.create(
                snapshot.semanticPlanHash(), 0, 0, 0, Map.of(), List.of(), 0L, Map.of(), Map.of()), 1L).budget();
        if (repaired) {
            budget = budget.beginRound(1L).budget().beginExecution(new RecoveryRetryBudget.AttemptKey(
                    "step_0", "recovery_action", "claim_deficit"), 1L, 0L).budget();
        }
        ChainTicket.IdentityGroup id = base.identity();
        ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(state, reason, 1_900_000_000_000L);
        return new ChainTicket(new ChainTicket.IdentityGroup(id.schemaVersion(), id.operationId(), id.executionId(),
                id.completionReceiptId(), snapshot.semanticPlanHash(), id.botUuid(), id.ownerUuid(), id.worldId(),
                id.dimensionId(), id.interruptionOriginToken(), id.interruptionAuthorityToken()),
                base.budget(), new ChainTicket.PlanGroup(snapshot, 1L), base.checkpoint(),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "fixture_reconciled"),
                new ChainTicket.RecoveryGroup(null, budget, 0L, "none"), base.ownership(),
                ChainTicket.CompletionGroup.complete(id.operationId(), outcome,
                        ChainTicket.CompletionOutbox.pending(id.completionReceiptId(), reason)));
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
