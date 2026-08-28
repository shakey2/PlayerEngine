package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;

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
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
