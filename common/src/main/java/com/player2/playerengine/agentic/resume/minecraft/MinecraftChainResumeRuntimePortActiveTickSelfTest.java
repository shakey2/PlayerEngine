package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.StepBoundaryRecord;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildResumeSelfTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Regressions for physical tick accounting and preflight terminal checkpoint mapping. */
public final class MinecraftChainResumeRuntimePortActiveTickSelfTest {
    private MinecraftChainResumeRuntimePortActiveTickSelfTest() {}

    public static void runAll() {
        gestureOverlayDoesNotSpendOrJournalTheSuspendedRoot();
        cancelledStepsAreNoFailures();
        replacedStepKeepsItsOwnEnd();
    }

    /** Another job came between the step's own end and the chain's next tick, and the step's callback was lost. */
    private static void replacedStepKeepsItsOwnEnd() {
        ChainResumeRuntimePort.PreparedTask prepared = prepared(UUID.randomUUID());
        FakeTask next = new FakeTask("goto");
        EndedMine mine = new EndedMine();
        require(MinecraftChainResumeRuntimePort.unreapedEnd(prepared, mine, next).isEmpty(),
                "a step that still runs was ended");
        mine.ended = true;
        require(MinecraftChainResumeRuntimePort.unreapedEnd(prepared, mine, mine).isEmpty(),
                "the chain still has the step and reports it itself");
        for (Task current : new Task[]{next, null}) {
            DurableStepOutcome outcome = MinecraftChainResumeRuntimePort.unreapedEnd(prepared, mine, current).orElseThrow();
            require(outcome.state() == StepState.FAILED && outcome.controlledReason().equals("mine_no_route.5")
                            && outcome.operationId().equals(prepared.operationId())
                            && outcome.attemptId().equals(prepared.attemptId()) && !outcome.cancelled(),
                    "the step's own reason was lost: " + outcome);
        }
    }

    private static final class EndedMine extends Task implements com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider {
        private boolean ended;

        @Override public boolean stopped() { return ended; }
        @Override public boolean isTerminal() { return ended; }
        @Override public boolean isSuccessful() { return false; }
        @Override public String controlledReason() { return "mine_no_route.5"; }
        @Override protected void onStart() {}
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) {}
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "mine"; }
    }

    private static ChainResumeRuntimePort.PreparedTask prepared(UUID attemptId) {
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                UUID.randomUUID(), 0, "schematic_build",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                1_900_000_000_000L, 400L, "playerengine:test_checkpoint", 1,
                Map.of(), List.of());
        return new ChainResumeRuntimePort.PreparedTask(
                UUID.randomUUID(), UUID.randomUUID(), "schematic_build", attemptId,
                UUID.randomUUID(), ChainResumeRuntimePort.TaskKind.ORIGINAL, checkpoint);
    }

    private static void cancelledStepsAreNoFailures() {
        UUID operationId = UUID.randomUUID();
        DurableStepOutcome cancelled = new DurableStepOutcome(
                operationId, "step", UUID.randomUUID(), StepState.FAILED, "cancelled");
        DurableStepOutcome failed = new DurableStepOutcome(
                operationId, "step", UUID.randomUUID(), StepState.FAILED, "mine_no_route.5");
        require(MinecraftChainResumeRuntimePort.cancelsOperation(cancelled)
                        && MinecraftChainResumeRuntimePort.unsuccessfulEnd(cancelled)
                        == ChainResumeRuntimePort.TickStatus.TERMINAL_CANCELLED,
                "a cancelled step ended the ticket as failed");
        require(!MinecraftChainResumeRuntimePort.cancelsOperation(failed)
                        && MinecraftChainResumeRuntimePort.unsuccessfulEnd(failed)
                        == ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED,
                "a failed step ended the ticket as cancelled");
    }

    /** Composes production task projection, authority fence, and terminal mapping for coordinator tests. */
    public static ChainResumeRuntimePort.TickResult preflightConflictTick(
            ChainTicket ticket, ChainResumeRuntimePort.PreparedTask prepared) {
        StepRecoveryContract contract = ticket.plan().snapshot().steps().get(
                prepared.checkpoint().cursor());
        SchematicBuildRecoveryContract.FrozenSpec frozen =
                SchematicBuildRecoveryContract.FrozenSpec.fromContract(contract);
        RecoveryCheckpoint projected = SchematicBuildResumeSelfTest.preflightFailureCheckpoint(
                ticket.operationId(), ticket.identity().executionId(), prepared.checkpoint());
        SchematicMaterialAuthorityView beforeClaims = SchematicMaterialAuthorityView.beforeClaims(
                ticket.operationId(), ticket.claims().desiredClaims(), 0L);
        require(SchematicMaterialAuthorityView.permitsPostClaimEffect(
                        projected, ticket.claims().desiredClaims(), beforeClaims),
                "production preflight projection required post-claim custody");
        String reason = "structure_waypoint_conflict";
        SchematicBuildTruth truth = SchematicBuildTruth.fromLegacy(ticket.operationId(),
                SchematicBuildTruth.Mode.NEW_BUILD, SchematicBuildTruth.Status.FOREIGN_CONFLICT,
                reason, frozen.dimensionId(), new SchematicBuildTruth.Coordinate(
                        frozen.origin().x(), frozen.origin().y(), frozen.origin().z()),
                frozen.rotation(), new SchematicBuildTruth.ReviewedStructure(
                        "Schematic fixture", "test.schematic.name", "fixture_revision",
                        frozen.catalogGeneration(), frozen.payloadHash(), frozen.semanticHash(),
                        frozen.orientedHash()), 0, 1, List.of(), List.of())
                .withDeliveryId(ticket.identity().completionReceiptId());
        DurableStepOutcome outcome = new DurableStepOutcome(ticket.operationId(), prepared.stepId(),
                prepared.attemptId(), StepState.FAILED, reason, truth);
        LiveTaskRecoveryBridge.CaptureResult captured =
                LiveTaskRecoveryBridge.CaptureResult.ok(projected, List.of(), List.of());
        MinecraftChainResumeRuntimePort.BoundaryEvidence evidence =
                MinecraftChainResumeRuntimePort.terminalBoundary(
                        prepared, contract, ticket, outcome, captured, 1L);
        require(evidence != null && evidence.boundary().kind()
                        == StepBoundaryRecord.BoundaryKind.BEFORE_STEP,
                "failed preflight was rejected or promoted to verified construction");
        require(MinecraftChainResumeRuntimePort.terminalBoundary(prepared, contract, ticket,
                        new DurableStepOutcome(ticket.operationId(), prepared.stepId(),
                                prepared.attemptId(), StepState.SUCCEEDED, "succeeded"), captured, 1L) == null,
                "successful construction accepted a pre-effect terminal boundary");
        require(MinecraftChainResumeRuntimePort.terminalBoundary(prepared, contract, ticket,
                        new DurableStepOutcome(ticket.operationId(), prepared.stepId(),
                                UUID.randomUUID(), StepState.FAILED, reason), captured, 1L) == null,
                "foreign terminal attempt borrowed the preflight boundary");
        ResourceReceipt receipt = new ResourceReceipt(UUID.randomUUID(), prepared.attemptId(),
                prepared.stepId(), 0L, new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                        new TypedValue.CoordinateValue(frozen.dimensionId(), 1, 64, 2),
                        "0".repeat(64), "1".repeat(64)));
        require(MinecraftChainResumeRuntimePort.terminalBoundary(prepared, contract, ticket, outcome,
                        LiveTaskRecoveryBridge.CaptureResult.ok(projected, List.of(receipt), List.of()),
                        1L) == null,
                "receipt-bearing failure bypassed post-effect verification");
        ChainResumeRuntimePort.TickResult result = MinecraftChainResumeRuntimePort.terminalTick(
                prepared, ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED, reason, evidence.boundary(),
                1L, evidence.receipts(), evidence.fingerprints(), truth);
        require(result.terminalTruth().status() == SchematicBuildTruth.Status.FOREIGN_CONFLICT
                        && result.reasonToken().equals(reason),
                "preflight terminal mapping replaced the original conflict truth");
        return result;
    }

    private static void gestureOverlayDoesNotSpendOrJournalTheSuspendedRoot() {
        ChainResumeRuntimePort.PreparedTask prepared = prepared(UUID.randomUUID());
        FakeTask durableRoot = new FakeTask("durable_root");
        FakeTask gesture = new FakeTask("gesture_overlay");

        long unjournaledTicks = 0L;
        for (int poll = 0; poll < 20; poll++) {
            MinecraftChainResumeRuntimePort.ActiveTickAccounting accounting =
                    MinecraftChainResumeRuntimePort.accountActiveTick(
                            prepared, durableRoot, gesture, unjournaledTicks);
            require(accounting.result().status() == ChainResumeRuntimePort.TickStatus.PAUSED
                            && accounting.result().activeTicksConsumed() == 0L
                            && accounting.result().reasonToken().equals("physical_root_suspended")
                            && accounting.unjournaledTicks() == 0L,
                    "gesture poll spent or journaled the suspended durable root");
            unjournaledTicks = accounting.unjournaledTicks();
        }

        for (int poll = 1; poll < 20; poll++) {
            MinecraftChainResumeRuntimePort.ActiveTickAccounting accounting =
                    MinecraftChainResumeRuntimePort.accountActiveTick(
                            prepared, durableRoot, durableRoot, unjournaledTicks);
            require(accounting.result().status() == ChainResumeRuntimePort.TickStatus.RUNNING
                            && accounting.result().activeTicksConsumed() == 0L
                            && accounting.unjournaledTicks() == poll,
                    "reattached durable root did not resume bounded active-tick accounting");
            unjournaledTicks = accounting.unjournaledTicks();
        }
        MinecraftChainResumeRuntimePort.ActiveTickAccounting journal =
                MinecraftChainResumeRuntimePort.accountActiveTick(
                        prepared, durableRoot, durableRoot, unjournaledTicks);
        require(journal.result().status() == ChainResumeRuntimePort.TickStatus.RUNNING
                        && journal.result().activeTicksConsumed() == 20L
                        && journal.unjournaledTicks() == 0L,
                "reattached durable root did not emit exactly one full active-tick interval");
    }

    private static final class FakeTask extends Task {
        private final String identity;

        private FakeTask(String identity) {
            this.identity = identity;
        }

        @Override protected void onStart() {}
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) {}
        @Override protected boolean isEqual(Task other) {
            return other instanceof FakeTask task && identity.equals(task.identity);
        }
        @Override protected String toDebugString() { return identity; }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
