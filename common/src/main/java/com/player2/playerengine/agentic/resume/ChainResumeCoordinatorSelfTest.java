package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.minecraft.MinecraftChainResumeRuntimePortActiveTickSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Focused serial-runtime tests: durable ordering, races, faults, deadlines, and pending outbox. */
public final class ChainResumeCoordinatorSelfTest {
    private static final long CREATED_MS = 1_700_000_000_000L;
    private static final long DEADLINE_MS = CREATED_MS + 120_000L;
    private static final String ZERO_HASH = "0".repeat(64);

    private ChainResumeCoordinatorSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        freshSchematicAdmissionPublishesRunningBeforeCapabilityGrant();
        freshSchematicGrantFailureRemainsTyped();
        caseVariantSchematicGrantFailureRemainsGeneric();
        physicalFailureBecomesDurableAndRejectsDuplicateTick();
        terminalTickKeepsItsKindAndReason();
        capturedBudgetClosesTerminalWithoutDoubleDebit();
        capturedBudgetSurvivesContinuationAndHandoff();
        physicalTerminalSettlementRetriesFromOrdinaryTicks();
        physicalSuccessWaitsForTerminalCheckpointCapture();
        evidenceThatNeverComesEndsTheJobOnce();
        finalStepWithoutSuccessorSettlesExactlyOnce();
        productionPreflightConflictSettlesThroughCoordinator();
        preflightFailureIsAtomicAcrossRetryAndRestart();
        continuationIsReplacedClosedBeforeJournalAndTerminalOutboxStaysPending();
        busyReconciliationCannotStrandClosedBudgetJournal();
        deadlineCrossingStillJournalsAlreadyConsumedTicks();
        exhaustedActiveTickBudgetNeverAllowsAnotherPhysicalTick();
        reopenFailureTerminalizesAfterOneDurableDebit();
        completingJournalCleanupRetriesExactlyOnce();
        duplicateCashInIsSerializedAndResumesSameFrozenOperation();
        recoveryOverlayRetryAndCursorPersistOnTheSameTicket();
        pausesWithNothingToRepairAllResume();
        aRepairThatDoesNotHelpIsStopped(false);
        aRepairThatDoesNotHelpIsStopped(true);
        gateOpenFaultNeverTicksAndTerminatesOnce();
        callbackCasFaultFailsClosedAndStillResolvesOnce();
        hardDeadlineNeverRenewsAcrossHandoff();
        runnerShutdownIsDurableAndCallbackRemainsExactlyOnce();
        terminalTickTruthIsCapturedBeforeTerminalCas();
        terminalTruthRetryBlocksTerminalCasAndCaptureFollowsQuiesce();
        transientPausePreservesOpenGateForContinuation();
    }

    /** Entry point for the composed schematic acceptance matrix. */
    public static void runTerminalTruthFenceAcceptance() {
        try {
            terminalTickTruthIsCapturedBeforeTerminalCas();
        } catch (Exception failure) {
            throw new AssertionError("terminal truth fence acceptance failed", failure);
        }
    }

    private static void transientPausePreservesOpenGateForContinuation() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-transient-pause-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.PAUSE);
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> {}, CREATED_MS + 1L)).committed(),
                    "transient-pause fixture acceptance failed");

            await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L));
            ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                    .get(initial.operationId()).orElseThrow();
            require(entry.root().isTaskTickAllowed() && !port.events.contains("quiesce"),
                    "transient pause closed or quiesced the durable root");

            await(runtime.tickAsync(initial.operationId(), CREATED_MS + 3L));
            require(port.tickCount == 2 && entry.root().isTaskTickAllowed(),
                    "durable root did not continue after transient pause");
        } finally {
            deleteTree(root);
        }
    }

    private static void freshSchematicAdmissionPublishesRunningBeforeCapabilityGrant()
            throws Exception {
        Path root = Files.createTempDirectory("chain-resume-schematic-admission-");
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.schematicGrantStore = store;
            port.schematicGrantFixture = realServerGrantFixture();
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = SchematicBuildRecoveryRuntimeSelfTest.freshAcceptingTicket();
            ChainResumeCoordinator.Result accepted = await(runtime.acceptAsync(
                    initial, ignored -> callbacks.incrementAndGet(), 2L));
            require(accepted.committed() && accepted.ticket().state() == ChainTicketState.RUNNING,
                    "fresh schematic admission did not publish RUNNING: status="
                            + accepted.status() + " reason=" + accepted.reasonToken()
                            + " ticketState=" + (accepted.ticket() == null
                            ? "missing" : accepted.ticket().state()));
            require(port.installTicket != null
                            && port.installTicket.state() == ChainTicketState.RUNNING
                            && port.installTicket.ownership().leaseOwner() != null,
                    "schematic capability binding did not observe a lease-owned RUNNING ticket");
            require(port.schematicGrantBound,
                    "fresh schematic admission could not bind the checkpoint capability");
            require(port.closedGateEvidenceRejected,
                    "task-facing checkpoint write bypassed the closed mutation gate");
            require(port.installPublishedTicket != null
                            && accepted.ticket().equals(port.installPublishedTicket)
                            && accepted.ticket().recordRevision() >= port.installTicket.recordRevision(),
                    "coordinator did not open/return the latest durable ticket revision");
            require(port.events.contains("install_closed"),
                    "schematic capability binding did not remain behind the closed gate");
            ChainResumeCoordinator.Result cancelled = await(runtime.cancelAsync(
                    initial.operationId(), "fixture_cleanup", 3L));
            require(cancelled.committed() && callbacks.get() == 1,
                    "schematic admission fixture did not clean up exactly once");
        } finally {
            deleteTree(root);
        }
    }

    private static void freshSchematicGrantFailureRemainsTyped() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-schematic-reporting-");
        AtomicReference<ChainTicket.TerminalOutcome> callback = new AtomicReference<>();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.forcedInstallFailure =
                    SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON;
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = SchematicBuildRecoveryRuntimeSelfTest.freshAcceptingTicket();
            ChainResumeCoordinator.Result failed = await(runtime.acceptAsync(
                    initial, callback::set, 2L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    "fresh schematic grant failure did not terminalize");
            String expected = SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON;
            require(expected.equals(failed.ticket().completion().terminalOutcome().reasonToken())
                            && expected.equals(failed.ticket().completion().outbox().playerReasonToken())
                            && expected.equals(failed.ticket().completion().outbox().modelReasonToken()),
                    "fresh schematic grant failure was collapsed before durable feedback");
            require(callback.get() != null && expected.equals(callback.get().reasonToken()),
                    "fresh schematic grant failure callback lost the typed stage");
            require(port.tickCount == 0,
                    "failed schematic admission ticked despite the closed mutation gate");
        } finally {
            deleteTree(root);
        }
    }

    private static void caseVariantSchematicGrantFailureRemainsGeneric() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-schematic-reporting-case-");
        AtomicReference<ChainTicket.TerminalOutcome> callback = new AtomicReference<>();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.forcedInstallFailure =
                    SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON
                            .toUpperCase(java.util.Locale.ROOT);
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = SchematicBuildRecoveryRuntimeSelfTest.freshAcceptingTicket();
            ChainResumeCoordinator.Result failed = await(runtime.acceptAsync(
                    initial, callback::set, 2L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    "case-variant schematic failure did not terminalize");
            require("terminal_failure".equals(
                            failed.ticket().completion().terminalOutcome().reasonToken())
                            && "terminal_failure".equals(
                            failed.ticket().completion().outbox().playerReasonToken())
                            && "terminal_failure".equals(
                            failed.ticket().completion().outbox().modelReasonToken()),
                    "case-variant schematic failure gained typed admission authority");
            require(callback.get() != null
                            && "terminal_failure".equals(callback.get().reasonToken()),
                    "case-variant schematic failure callback was not generic");
        } finally {
            deleteTree(root);
        }
    }

    /** Reaches the sealed package-private server-template path without widening production access. */
    private static ServerGrantFixture realServerGrantFixture() {
        try {
            Class<?> fixtureType = Class.forName(
                    "com.player2.playerengine.agentic.resume.minecraft."
                            + "SchematicBuildKeyedStepExecutorSelfTest$Fixture");
            Constructor<?> fixtureConstructor = fixtureType.getDeclaredConstructor(boolean.class);
            fixtureConstructor.setAccessible(true);
            Object fixture = fixtureConstructor.newInstance(false);

            Class<?> journalType = Class.forName(
                    "com.player2.playerengine.agentic.resume.minecraft."
                            + "SchematicBuildKeyedStepExecutor$CheckpointJournal");
            Class<?> reconcilerType = Class.forName(
                    "com.player2.playerengine.agentic.resume.minecraft."
                            + "SchematicBuildKeyedStepExecutor$LiveReconciler");
            Class<?> receiptsType = Class.forName(
                    "com.player2.playerengine.agentic.resume.minecraft."
                            + "SchematicBuildKeyedStepExecutor$EffectReceiptProvider");
            Method serverTemplate = SchematicBuildKeyedStepExecutor.class.getDeclaredMethod(
                    "serverTemplate", journalType, reconcilerType, receiptsType);
            serverTemplate.setAccessible(true);
            Object template = serverTemplate.invoke(null, fixture, fixture, fixture);
            Method serverGeneration = template.getClass().getDeclaredMethod("serverGeneration");
            serverGeneration.setAccessible(true);
            return new ServerGrantFixture(template,
                    (SchematicBuildKeyedStepExecutor.ServerGeneration)
                            serverGeneration.invoke(template));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("sealed schematic server fixture could not be created", failure);
        }
    }

    private record ServerGrantFixture(
            Object template,
            SchematicBuildKeyedStepExecutor.ServerGeneration generation
    ) {
        private ServerGrantFixture {
            if (template == null || generation == null) {
                throw new IllegalArgumentException("sealed schematic server fixture is incomplete");
            }
        }

        private void bindAuthority(SchematicBuildCheckpointAuthority authority) {
            try {
                Method bind = template.getClass().getDeclaredMethod(
                        "withAuthority", SchematicBuildCheckpointAuthority.class);
                bind.setAccessible(true);
                bind.invoke(template, authority);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("sealed schematic authority could not be bound", failure);
            }
        }
    }

    private static void runnerShutdownIsDurableAndCallbackRemainsExactlyOnce() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-shutdown-");
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.captureSchematicTruth = true;
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "shutdown fixture acceptance failed");
            ChainResumeCoordinator.Result terminal = await(runtime.cancelAsync(
                    initial.operationId(), "runner_shutdown", CREATED_MS + 2L));
            require(terminal.committed() && terminal.ticket().state() == ChainTicketState.CANCELLED,
                    "runner shutdown did not commit cancellation");
            require("runner_shutdown".equals(
                            terminal.ticket().completion().terminalOutcome().reasonToken()),
                    "runner shutdown reason was not durable");
            SchematicBuildTruth truth = terminal.ticket().completion().outbox().truth();
            require(truth != null
                            && truth.causeCategory() == SchematicBuildTruth.CauseCategory.RUNNER_SHUTDOWN
                            && truth.ownerCategory() == SchematicBuildTruth.OwnerCategory.RUNNER_SHUTDOWN
                            && truth.deliveryId().equals(
                            terminal.ticket().identity().completionReceiptId()),
                    "runner shutdown did not retain typed schematic truth in the exact outbox");
            require(callbacks.get() == 1 && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "runner shutdown did not release ownership and callback exactly once");
            require(!await(runtime.cancelAsync(initial.operationId(), "runner_shutdown",
                            CREATED_MS + 3L)).committed() && callbacks.get() == 1,
                    "duplicate runner shutdown repeated callback delivery");
        } finally {
            deleteTree(root);
        }
    }

    private static void continuationIsReplacedClosedBeforeJournalAndTerminalOutboxStaysPending()
            throws Exception {
        Path root = Files.createTempDirectory("chain-resume-core-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.CONTINUE);
        port.tickModes.addLast(TickMode.SUCCEED);
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            ChainResumeCoordinator.Result accepted = await(runtime.acceptAsync(
                    initial, ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L));
            require(accepted.committed() && accepted.ticket().state() == ChainTicketState.RUNNING,
                    "acceptance did not publish RUNNING");
            require(port.events.contains("install_closed"),
                    "initial root was not installed behind the closed gate");

            ChainResumeCoordinator.Result continued = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            require(continued.committed() && continued.ticket().state() == ChainTicketState.RUNNING,
                    "continuation boundary did not remain RUNNING");
            require(port.events.contains("replace_closed"),
                    "continuation was not replaced behind the closed gate");
            require(!port.events.contains("tick_2"),
                    "continuation ticked during closed-root replacement");

            ChainResumeCoordinator.Result terminal = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 3L));
            require(terminal.committed() && terminal.ticket().state() == ChainTicketState.SUCCEEDED,
                    "terminal completion was not durable");
            require(port.events.indexOf("replace_closed") < port.events.indexOf("tick_2"),
                    "continuation ticked before closed-root replacement acknowledgement");
            require(callbacks.get() == 1, "terminal callback did not fire exactly once");
            require(terminal.ticket().completion().outbox().ackState()
                            == ChainTicket.CompletionOutbox.AckState.PENDING,
                    "coordinator falsely acknowledged the destination outbox");
            require(runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "terminal runtime was retained");
            require(!await(runtime.tickAsync(initial.operationId(), CREATED_MS + 4L)).committed(),
                    "terminal operation accepted a duplicate tick");
            require(callbacks.get() == 1, "duplicate terminal path fired the callback twice");
        } finally {
            deleteTree(root);
        }
    }

    /** A cancelled step cancels the ticket; of a failed one only the known mining reasons are kept. */
    private static void terminalTickKeepsItsKindAndReason() throws Exception {
        terminalTick(ChainResumeRuntimePort.TickStatus.TERMINAL_CANCELLED, "cancelled",
                ChainTicketState.CANCELLED, "cancelled");
        terminalTick(ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED, "mine_no_route.5",
                ChainTicketState.FAILED, "mine_no_route.5");
        terminalTick(ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED, "mine_no_route.5000",
                ChainTicketState.FAILED, "terminal_failure");
    }

    private static void terminalTick(ChainResumeRuntimePort.TickStatus status, String reason,
            ChainTicketState expectedState, String expectedReason) throws Exception {
        Path root = Files.createTempDirectory("chain-resume-terminal-kind-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.FAIL);
        port.failStatus = status;
        port.failReason = reason;
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "terminal-kind fixture acceptance failed");
            await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L));
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            require(durable.state() == expectedState && durable.completion().isDurablyComplete()
                            && expectedReason.equals(durable.completion().terminalOutcome().reasonToken())
                            && callbacks.get() == 1,
                    status + " " + reason + " settled as " + durable.state());
        } finally {
            deleteTree(root);
        }
    }

    private static void physicalFailureBecomesDurableAndRejectsDuplicateTick() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-physical-failure-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.FAIL);
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            ChainResumeCoordinator.Result accepted = await(runtime.acceptAsync(
                    initial, ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L));
            require(accepted.committed() && accepted.ticket().state() == ChainTicketState.RUNNING,
                    "physical-failure fixture acceptance failed");

            ChainResumeCoordinator.Result failed = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            require(failed.committed() && durable.state() == ChainTicketState.FAILED
                            && durable.completion().isDurablyComplete()
                            && "terminal_failure".equals(
                            durable.completion().terminalOutcome().reasonToken())
                            && callbacks.get() == 1
                            && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "physical failure did not settle the durable ticket exactly once");
            require(!await(runtime.tickAsync(initial.operationId(), CREATED_MS + 3L)).committed()
                            && callbacks.get() == 1,
                    "duplicate physical-failure tick changed the terminal ticket or callback");
        } finally {
            deleteTree(root);
        }
    }

    private static void capturedBudgetClosesTerminalWithoutDoubleDebit() throws Exception {
        for (TickMode mode : List.of(TickMode.SUCCEED, TickMode.FAIL)) {
            for (long capturedRemaining : List.of(0L, 250L, 399L, 400L)) {
                Path root = Files.createTempDirectory("chain-resume-captured-budget-");
                FakePort port = new FakePort();
                port.tickModes.addLast(mode);
                port.capturedRemainingTicks = capturedRemaining;
                AtomicInteger callbacks = new AtomicInteger();
                try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
                    ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                            store, port, RecoveryFaultInjector.NONE);
                    ChainTicket initial = fixture();
                    require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                            CREATED_MS + 1L)).committed(), "captured-budget admission failed");
                    ChainResumeCoordinator.Result result = await(runtime.tickAsync(
                            initial.operationId(), CREATED_MS + 2L));
                    ChainTicket durable = new ChainTicketCodec().decode(
                            Files.readAllBytes(store.ticketFile(initial.operationId())));
                    require(result.committed() && durable.state() == (mode == TickMode.SUCCEED
                                    ? ChainTicketState.SUCCEEDED : ChainTicketState.FAILED)
                                    && durable.completion().isDurablyComplete()
                                    && durable.budget().equals(initial.budget())
                                    && durable.recovery().retryBudget().remainingActiveTickBudget()
                                    == Math.min(399L, capturedRemaining)
                                    && durable.checkpoint().current().remainingActiveTickBudget() == capturedRemaining
                                    && durable.checkpoint().boundaryRecords().size() == 1
                                    && callbacks.get() == 1
                                    && runtime.runtimes().get(initial.operationId()).isEmpty(),
                            "terminal capture refreshed, double-debited or failed to persist its budget: "
                                    + mode + "/" + capturedRemaining);
                    require(!await(runtime.tickAsync(initial.operationId(), CREATED_MS + 3L)).committed()
                                    && callbacks.get() == 1
                                    && store.get(initial.operationId()).orElseThrow().equals(durable),
                            "duplicate closeout spent ticks or redelivered completion");
                } finally {
                    deleteTree(root);
                }
            }
        }
    }

    private static void capturedBudgetSurvivesContinuationAndHandoff() throws Exception {
        for (boolean handoff : List.of(false, true)) {
            Path root = Files.createTempDirectory("chain-resume-capture-continuation-");
            FakePort port = new FakePort();
            port.capturedRemainingTicks = 250L;
            port.tickModes.addLast(TickMode.CONTINUE);
            AtomicInteger callbacks = new AtomicInteger();
            try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                        store, port, RecoveryFaultInjector.NONE);
                ChainTicket initial = fixture();
                require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                        CREATED_MS + 1L)).committed(), "nonterminal capture admission failed");
                ChainResumeCoordinator.Result result = handoff
                        ? await(runtime.beginHandoffAsync(initial.operationId(), "body_language", "gesture",
                                CREATED_MS + 2L))
                        : await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L));
                ChainTicket durable = new ChainTicketCodec().decode(
                        Files.readAllBytes(store.ticketFile(initial.operationId())));
                require(result.committed() && durable.state() == (handoff
                                ? ChainTicketState.INTERRUPTION_ACTIVE : ChainTicketState.RUNNING)
                                && durable.budget().equals(initial.budget())
                                && durable.recovery().retryBudget().remainingActiveTickBudget() == 250L
                                && durable.checkpoint().current().remainingActiveTickBudget() == 250L
                                && callbacks.get() == 0,
                        "nonterminal capture lost its lower remaining budget: handoff=" + handoff);
            } finally {
                deleteTree(root);
            }
        }
    }

    private static void productionPreflightConflictSettlesThroughCoordinator() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-production-preflight-conflict-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicReference<ChainTicket.TerminalOutcome> callbackOutcome = new AtomicReference<>();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = schematicWithOutstandingClaims();
            require(await(runtime.acceptAsync(initial, outcome -> {
                callbacks.incrementAndGet();
                callbackOutcome.set(outcome);
            }, 2L)).committed(), "production preflight fixture acceptance failed");
            ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                    .get(initial.operationId()).orElseThrow();
            OperationGatedTask physicalRoot = entry.root();
            ChainTicket running = store.get(initial.operationId()).orElseThrow();
            port.terminalTickOverride = MinecraftChainResumeRuntimePortActiveTickSelfTest
                    .preflightConflictTick(running, physicalRoot.current());
            ChainResumeCoordinator.Result settled = await(runtime.tickAsync(initial.operationId(), 3L));
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            require(settled.committed() && durable.state() == ChainTicketState.FAILED
                            && durable.completion().isDurablyComplete()
                            && durable.completion().outbox().truth().equals(port.terminalTickOverride.terminalTruth())
                            && durable.completion().outbox().truth().status()
                            == SchematicBuildTruth.Status.FOREIGN_CONFLICT
                            && "structure_waypoint_conflict".equals(
                            durable.completion().outbox().truth().reasonToken())
                            && durable.checkpoint().current().phase()
                            == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                            && durable.checkpoint().lastStableBoundary().kind()
                            == StepBoundaryRecord.BoundaryKind.BEFORE_STEP,
                    "production preflight conflict did not reach durable failure with its original typed truth"
                            + "; result=" + settled.reasonToken() + "; state=" + durable.state()
                            + "; phase=" + durable.checkpoint().current().phase());
            require(durable.claims().desiredClaims().equals(initial.claims().desiredClaims())
                            && durable.claims().desiredClaims().size() == 3
                            && durable.claims().effectIntents().isEmpty()
                            && durable.claims().creditIntents().isEmpty()
                            && durable.checkpoint().receiptLedger().isEmpty()
                            && durable.recovery().retryBudget().remainingActiveTickBudget() == 99L,
                    "preflight settlement changed outstanding demand or invented physical-effect evidence");
            require(callbacks.get() == 1 && callbackOutcome.get().equals(durable.completion().terminalOutcome())
                            && port.tickCount == 1 && physicalRoot.isDetached()
                            && runtime.runtimes().get(initial.operationId()).isEmpty()
                            && runtime.liveOwners().owner(initial.operationId()).isEmpty(),
                    "production preflight conflict retained runtime ownership or duplicated completion");
            require(!await(runtime.tickAsync(initial.operationId(), 4L)).committed()
                            && callbacks.get() == 1 && port.tickCount == 1,
                    "production preflight conflict repeated physical polling or completion");
        } finally {
            deleteTree(root);
        }
    }

    private static void preflightFailureIsAtomicAcrossRetryAndRestart() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-preflight-atomic-restart-");
        BlockingWriteFault busyWrite = new BlockingWriteFault();
        BlockingWriteFault finalWrite = new BlockingWriteFault();
        AtomicReference<Path> ticketFile = new AtomicReference<>();
        List<ChainTicket> persisted = new java.util.concurrent.CopyOnWriteArrayList<>();
        RecoveryFaultInjector faults = (hook, attemptId) -> {
            busyWrite.at(hook, attemptId);
            finalWrite.at(hook, attemptId);
            if (hook == RecoveryFaultInjector.Hook.AFTER_TICKET_REPLACE && ticketFile.get() != null) {
                try {
                    persisted.add(new ChainTicketCodec().decode(Files.readAllBytes(ticketFile.get())));
                } catch (Exception failure) {
                    throw new AssertionError("could not inspect actual terminal persistence boundary", failure);
                }
            }
        };
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, faults)) {
            try {
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
                ChainTicket initial = schematicWithOutstandingClaims();
                require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(), 2L))
                                .committed(), "atomic preflight fixture acceptance failed");
                ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                        .get(initial.operationId()).orElseThrow();
                OperationGatedTask physicalRoot = entry.root();
                ChainTicket running = store.get(initial.operationId()).orElseThrow();
                ticketFile.set(store.ticketFile(initial.operationId()));
                port.terminalTickOverride = MinecraftChainResumeRuntimePortActiveTickSelfTest
                        .preflightConflictTick(running, physicalRoot.current());
                busyWrite.arm();
                CompletableFuture<TicketMutationResult> reconciliation = CompletableFuture.supplyAsync(() ->
                        store.compareAndSetReconciliationAsync(initial.operationId(),
                                        ChainTicketStore.ExpectedVersion.of(running), freshReconciliation(1L),
                                        entry.gate()).toCompletableFuture().join());
                require(busyWrite.awaitEntered(), "atomic preflight did not hold the conflicting write");
                ChainResumeCoordinator.Result rejected = await(runtime.tickAsync(initial.operationId(), 3L));
                require(!rejected.committed() && "write_barrier_busy".equals(rejected.reasonToken())
                                && !entry.pendingTerminalSettlement().boundaryJournaled()
                                && port.tickCount == 1 && callbacks.get() == 0,
                        "rejected atomic preflight CAS lost or prematurely acknowledged terminal settlement");
                busyWrite.release();
                require(reconciliation.get(10L, TimeUnit.SECONDS).committed(),
                        "atomic preflight reconciliation did not commit");

                port.retryTerminalTruth = true;
                ChainResumeCoordinator.Result deferred = await(runtime.tickAsync(initial.operationId(), 4L));
                ChainTicket unchanged = store.get(initial.operationId()).orElseThrow();
                require(!deferred.committed() && deferred.ticket().equals(unchanged)
                                && unchanged.state() == ChainTicketState.RUNNING
                                && unchanged.checkpoint().equals(running.checkpoint())
                                && unchanged.recovery().retryBudget().remainingActiveTickBudget() == 100L
                                && !entry.pendingTerminalSettlement().boundaryJournaled()
                                && physicalRoot.gate().isClosed() && !physicalRoot.isTaskTickAllowed(),
                        "truth RETRY published or exposed a RUNNING terminal projection or tick debit");
                ReconciliationReport latestReport = freshReconciliation(2L);
                require(store.compareAndSetReconciliationAsync(initial.operationId(),
                                ChainTicketStore.ExpectedVersion.of(unchanged), latestReport, entry.gate())
                                .toCompletableFuture().get(10L, TimeUnit.SECONDS).committed(),
                        "atomic preflight fixture did not advance the durable claim revision");

                port.retryTerminalTruth = false;
                finalWrite.armAfterWrites(1);
                CompletableFuture<ChainResumeCoordinator.Result> settling = CompletableFuture.supplyAsync(() ->
                        runtime.tickAsync(initial.operationId(), 6L).toCompletableFuture().join());
                require(finalWrite.awaitEntered(), "atomic envelope did not reach its final-write fault boundary");
                ChainTicket envelope = new ChainTicketCodec().decode(Files.readAllBytes(ticketFile.get()));
                require(envelope.state() == ChainTicketState.COMPLETING
                                && envelope.completion().isDurablyComplete()
                                && envelope.checkpoint().lastStableBoundary().equals(
                                port.terminalTickOverride.boundary())
                                && envelope.recovery().retryBudget().remainingActiveTickBudget() == 99L
                                && envelope.claims().lastReconciliation().equals(latestReport)
                                && envelope.completion().terminalOutcome().committedEpochMs() == 3L
                                && entry.pendingTerminalSettlement().boundaryJournaled()
                                && callbacks.get() == 0 && port.tickCount == 1,
                        "preflight boundary/debit was not atomically persisted with the first terminal envelope");
                require(persisted.stream().noneMatch(ticket -> ticket.state() == ChainTicketState.RUNNING
                                && new TypedValue.TokenValue("terminal").equals(
                                ticket.checkpoint().current().state().get("schematic_task_phase"))),
                        "persistence published a restart-reattachable RUNNING preflight failure");

                // Replay the exact bytes present at the crash point into an independent process store.
                try (ChainTicketStore restarted = new ChainTicketStore(root.resolve("restart"), Runnable::run,
                        RecoveryFaultInjector.NONE, () -> 7L, "restart-selftest", ticket -> null)) {
                    Path restartFile = restarted.ticketFile(initial.operationId());
                    Files.createDirectories(restartFile.getParent());
                    Files.copy(ticketFile.get(), restartFile);
                    require(restarted.loadAtStartupAsync().toCompletableFuture().get(10L, TimeUnit.SECONDS)
                                    .success(), "atomic preflight restart could not load its persisted envelope");
                    ChainTicket recovered = restarted.get(initial.operationId()).orElseThrow();
                    require(recovered.state() == ChainTicketState.FAILED
                                    && recovered.completion().equals(envelope.completion())
                                    && recovered.checkpoint().equals(envelope.checkpoint())
                                    && recovered.recovery().retryBudget().remainingActiveTickBudget() == 99L
                                    && recovered.completion().outbox().truth().status()
                                    == SchematicBuildTruth.Status.FOREIGN_CONFLICT
                                    && "structure_waypoint_conflict".equals(
                                    recovered.completion().outbox().truth().reasonToken())
                                    && !SchematicBuildRecoveryContract.isRestartReattachEligible(recovered),
                            "restart lost the original preflight failure or made its root reattachable");
                    FakePort restartedPort = new FakePort();
                    ChainResumeWorldRuntime restartedRuntime = new ChainResumeWorldRuntime(
                            restarted, restartedPort, RecoveryFaultInjector.NONE);
                    require(!await(restartedRuntime.reattachOriginalAsync(recovered,
                                    ignored -> callbacks.incrementAndGet(), 8L)).committed()
                                    && restartedPort.tickCount == 0 && restartedRuntime.runtimes().size() == 0,
                            "restart installed physical work from a durably failed preflight");
                }
                finalWrite.release();
                require(settling.get(10L, TimeUnit.SECONDS).committed()
                                && callbacks.get() == 1 && port.tickCount == 1 && physicalRoot.isDetached()
                                && runtime.runtimes().get(initial.operationId()).isEmpty()
                                && runtime.liveOwners().owner(initial.operationId()).isEmpty(),
                        "atomic terminal completion did not clean up the original runtime exactly once");
                require(!await(runtime.tickAsync(initial.operationId(), 9L)).committed()
                                && callbacks.get() == 1 && port.tickCount == 1,
                        "atomic terminal retry repeated physical work or callback delivery");
            } finally {
                busyWrite.release();
                finalWrite.release();
            }
        } finally {
            deleteTree(root);
        }
    }

    private static ChainTicket schematicWithOutstandingClaims() {
        ChainTicket base = SchematicBuildRecoveryRuntimeSelfTest.freshAcceptingTicket();
        StepRecoveryContract original = base.plan().snapshot().steps().get(0);
        CustodyContract custody = new CustodyContract("playerengine:owner_inventory",
                CustodyContract.Scope.OWNER_INVENTORY, CustodyContract.Ownership.CONSUMED, false);
        List<ResourceClaim> claims = List.of("minecraft:cobblestone", "minecraft:oak_planks", "minecraft:glass")
                .stream().map(resource -> new ResourceClaim(UUID.randomUUID(),
                        new ResourceSelector.Exact(ResourceKey.simple("minecraft:item", resource)),
                        1L, ResourceClaim.ClaimKind.CONSUMPTIVE, custody)).toList();
        List<DesiredClaim> desired = new ArrayList<>();
        for (int index = 0; index < claims.size(); index++) {
            ResourceClaim claim = claims.get(index);
            desired.add(new DesiredClaim(claim, original.stepId(), 0, false, DesiredClaim.Mode.CONSUME,
                    index == 0 ? DesiredClaim.DurableLifecycle.DUE : DesiredClaim.DurableLifecycle.PLANNED,
                    DesiredClaim.ProductionState.EXPECTED_LIVE, CustodyIdentity.of(custody, "test_owner"),
                    new DesiredClaim.Lifetime(0, 0), claim.selector().species(), List.of(), 0L));
        }
        StepRecoveryContract contract = SchematicBuildRecoveryContract.step(original.stepId(),
                SchematicBuildRecoveryContract.FrozenSpec.fromContract(original), claims,
                List.of(), List.of(), RetryContract.none());
        ChainTicket.IdentityGroup source = base.identity();
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(base.operationId(), source.executionId(),
                source.completionReceiptId(), List.of(contract), List.of(),
                base.budget().absoluteHardDeadlineEpochMs(), base.budget().originalActiveTickBudget());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(source.schemaVersion(),
                source.operationId(), source.executionId(), source.completionReceiptId(),
                snapshot.semanticPlanHash(), source.botUuid(), source.ownerUuid(), source.worldId(),
                source.dimensionId(), source.interruptionOriginToken(), source.interruptionAuthorityToken(),
                source.ellieGpsScopeToken());
        return new ChainTicket(identity, base.budget(),
                new ChainTicket.PlanGroup(snapshot, base.plan().capabilityBitmap()), base.checkpoint(),
                new ChainTicket.ClaimGroup(desired, List.of(), null, "not_reconciled"),
                base.recovery(), base.ownership(), base.completion());
    }

    private static void finalStepWithoutSuccessorSettlesExactlyOnce() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-final-step-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.FINAL_STEP);
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "final-step fixture acceptance failed");
            ChainResumeCoordinator.Result result = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            ChainTicket settled = store.get(initial.operationId()).orElseThrow();
            require(result.committed() && settled.state() == ChainTicketState.SUCCEEDED
                            && settled.recovery().retryBudget().remainingActiveTickBudget() == 399L
                            && callbacks.get() == 1 && port.tickCount == 1,
                    "last step without a successor did not settle success with one debit/callback");
            await(runtime.tickAsync(initial.operationId(), CREATED_MS + 3L));
            require(callbacks.get() == 1 && port.tickCount == 1,
                    "settled last step repeated physical work or its callback");
        } finally {
            deleteTree(root);
        }
    }

    private static void physicalSuccessWaitsForTerminalCheckpointCapture() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-terminal-capture-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "terminal-capture fixture acceptance failed");
            ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes().get(initial.operationId()).orElseThrow();
            OperationGatedTask physicalRoot = entry.root();
            ChainResumeRuntimePort.PreparedTask task = physicalRoot.current();
            RecoveryCheckpoint before = task.checkpoint();
            RecoveryCheckpoint complete = new RecoveryCheckpoint(before.checkpointId(), before.cursor(),
                    before.activeStepId(), RecoveryCheckpoint.Phase.COMPLETE, before.attemptId(),
                    before.hardDeadlineEpochMs(), before.remainingActiveTickBudget() - 1L,
                    before.checkpointCodecId(), before.checkpointCodecVersion(), before.state(), List.of());
            StepBoundaryRecord boundary = new StepBoundaryRecord(UUID.randomUUID(), 1L, task.stepId(),
                    before.cursor(), StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE, complete, ZERO_HASH);
            SchematicBuildTruth truth = terminalTickTruth(initial);
            port.terminalTickOverride = new ChainResumeRuntimePort.TickResult(
                    ChainResumeRuntimePort.TickStatus.TERMINAL_SUCCEEDED, task.operationId(),
                    task.stepId(), task.attemptId(), null, null, 1L, List.of(), List.of(), "complete", truth);
            port.capturedTerminalTick = new ChainResumeRuntimePort.TickResult(
                    port.terminalTickOverride.status(), task.operationId(), task.stepId(), task.attemptId(),
                    boundary, null, 1L, List.of(), List.of(), "complete", truth);
            port.throwNextTerminalCapture = true;
            port.pendingTerminalCaptures = 2;
            int initialBoundaries = store.get(initial.operationId()).orElseThrow()
                    .checkpoint().boundaryRecords().size();
            require(!await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L)).committed()
                            && entry.pendingTerminalSettlement().tick().boundary() == null
                            && physicalRoot.gate().isClosed() && callbacks.get() == 0,
                    "capture exception replaced physical success or left mutations open");
            ChainResumeRuntimeRegistry.TerminalSettlement retained = entry.pendingTerminalSettlement();
            try {
                entry.retainTerminalBoundary(retained, new ChainResumeRuntimePort.TickResult(
                        port.capturedTerminalTick.status(), task.operationId(), task.stepId(),
                        task.attemptId(), boundary, null, 2L, List.of(), List.of(), "complete", truth));
                throw new AssertionError("capture enrichment changed the original tick debit");
            } catch (IllegalArgumentException expected) { }
            await(runtime.cancelAsync(initial.operationId(), "runner_shutdown", CREATED_MS + 3L));
            await(runtime.beginHandoffAsync(initial.operationId(), "body_language", "gesture", CREATED_MS + 4L));
            require(entry.pendingTerminalSettlement() == retained && port.tickCount == 1
                            && callbacks.get() == 0 && !port.events.contains("detach"),
                    "cancel or handoff overwrote an outcome waiting for capture");
            port.failNextTerminate = true;
            require(!await(runtime.tickAsync(initial.operationId(), DEADLINE_MS + 1L)).committed()
                            && entry.pendingTerminalSettlement().tick().boundary().equals(boundary),
                    "capture did not settle through the original terminal lifecycle after the deadline");
            int captures = port.terminalCaptureCount;
            require(await(runtime.tickAsync(initial.operationId(), DEADLINE_MS + 2L)).committed(),
                    "captured physical success did not complete");
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            require(durable.state() == ChainTicketState.SUCCEEDED
                            && durable.completion().terminalOutcome().committedEpochMs() == CREATED_MS + 2L
                            && durable.completion().outbox().truth().equals(truth)
                            && durable.checkpoint().boundaryRecords().size() == initialBoundaries + 1
                            && durable.recovery().retryBudget().remainingActiveTickBudget() == 399L
                            && port.tickCount == 1 && port.terminalCaptureCount == captures && callbacks.get() == 1
                            && physicalRoot.isDetached() && runtime.runtimes().get(initial.operationId()).isEmpty()
                            && runtime.liveOwners().owner(initial.operationId()).isEmpty(),
                    "terminal capture retry changed truth, time, debit, evidence or callback ownership");
            await(runtime.tickAsync(initial.operationId(), DEADLINE_MS + 3L));
            require(callbacks.get() == 1 && port.tickCount == 1, "duplicate terminal delivery replayed work");
        } finally {
            deleteTree(root);
        }
    }

    /** Without the end no deadline and no stop would ever get through to the operation. */
    private static void evidenceThatNeverComesEndsTheJobOnce() throws Exception {
        var succeeded = ChainResumeRuntimePort.TickStatus.TERMINAL_SUCCEEDED;
        var cancelled = ChainResumeRuntimePort.TickStatus.TERMINAL_CANCELLED;
        var failed = ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED;
        endWithoutEvidence(succeeded, "complete", "mine_unexpected_drop", 1,
                ChainTicketState.FAILED, "mine_unexpected_drop");
        endWithoutEvidence(cancelled, "cancelled", "mine_receipt_ambiguous", 1, ChainTicketState.CANCELLED, "cancelled");
        endWithoutEvidence(failed, "mine_timeout", "mine_unexpected_drop", 1, ChainTicketState.FAILED, "mine_timeout");
        int most = ChainResumeCoordinator.MAX_TERMINAL_CAPTURES;
        endWithoutEvidence(succeeded, "complete", null, most, ChainTicketState.FAILED, "terminal_failure");
        endWithoutEvidence(cancelled, "cancelled", null, most, ChainTicketState.CANCELLED, "cancelled");
    }

    private static void endWithoutEvidence(ChainResumeRuntimePort.TickStatus status, String reason, String unfit,
            int ticks, ChainTicketState expectedState, String expectedReason) throws Exception {
        Path root = Files.createTempDirectory("chain-resume-no-evidence-");
        FakePort port = new FakePort();
        port.unfitEvidence = unfit;
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "no-evidence fixture acceptance failed");
            ChainResumeRuntimePort.PreparedTask task = runtime.runtimes().get(initial.operationId())
                    .orElseThrow().root().current();
            port.terminalTickOverride = new ChainResumeRuntimePort.TickResult(status, task.operationId(),
                    task.stepId(), task.attemptId(), null, null, 1L, List.of(), List.of(), reason);
            int used = 0;
            while (!store.get(initial.operationId()).orElseThrow().state().isTerminal() && used < ticks + 5) {
                require(callbacks.get() == 0, "reported before the end");
                await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L + used++));
            }
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            require(used == ticks && durable.state() == expectedState && durable.completion().isDurablyComplete()
                            && expectedReason.equals(durable.completion().terminalOutcome().reasonToken()),
                    status + " with " + unfit + " settled as " + durable.state() + " after " + used + " ticks");
            for (int extra = 0; extra < 5; extra++) {
                await(runtime.tickAsync(initial.operationId(), CREATED_MS + 1_000L + extra));
            }
            require(callbacks.get() == 1 && port.tickCount == 1
                            && port.events.stream().filter("detach"::equals).count() == 1
                            && durable.checkpoint().receiptLedger().isEmpty()
                            && store.get(initial.operationId()).orElseThrow().equals(durable)
                            && runtime.runtimes().get(initial.operationId()).isEmpty()
                            && runtime.liveOwners().owner(initial.operationId()).isEmpty(),
                    "the end was not final: " + callbacks.get() + " callbacks, " + port.tickCount + " ticks of the step");
        } finally {
            deleteTree(root);
        }
    }

    private static void physicalTerminalSettlementRetriesFromOrdinaryTicks() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-terminal-settlement-retry-");
        BlockingWriteFault faults = new BlockingWriteFault();
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.FAIL);
        port.captureSchematicTruth = true;
        port.retryTerminalTruth = true;
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, faults)) {
            try {
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
                ChainTicket initial = fixture();
                require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                        CREATED_MS + 1L)).committed(), "terminal-settlement fixture acceptance failed");
                ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                        .get(initial.operationId()).orElseThrow();
                OperationGatedTask physicalRoot = entry.root();
                port.terminalReceipts = List.of(new ResourceReceipt(UUID.randomUUID(),
                        physicalRoot.current().attemptId(), physicalRoot.current().stepId(), 1L,
                        new ResourceReceipt.Transfer(UUID.randomUUID(),
                                ResourceKey.simple("minecraft:item", "minecraft:cobblestone"),
                                1L, "playerengine:inventory", "playerengine:inventory")));
                ChainTicket before = store.get(initial.operationId()).orElseThrow();
                ReconciliationReport firstReport = freshReconciliation(1L);
                faults.arm();
                CompletableFuture<TicketMutationResult> reconciliation = CompletableFuture.supplyAsync(() ->
                        store.compareAndSetReconciliationAsync(initial.operationId(),
                                        ChainTicketStore.ExpectedVersion.of(before), firstReport, entry.gate())
                                .toCompletableFuture().join());
                require(faults.awaitEntered(), "terminal boundary race did not hold a journal write");

                ChainResumeCoordinator.Result rejected = await(runtime.tickAsync(
                        initial.operationId(), CREATED_MS + 2L));
                require(!rejected.committed() && "write_barrier_busy".equals(rejected.reasonToken())
                                && entry.pendingTerminalSettlement() != null
                                && !entry.pendingTerminalSettlement().boundaryJournaled()
                                && port.tickCount == 1 && callbacks.get() == 0
                                && physicalRoot.gate().isClosed() && !physicalRoot.isTaskTickAllowed(),
                        "rejected terminal boundary lost the first result or reopened physical work");
                StepBoundaryRecord terminalBoundary = entry.pendingTerminalSettlement().tick().boundary();
                await(runtime.beginHandoffAsync(initial.operationId(), "body_language", "gesture",
                        CREATED_MS + 3L));
                await(runtime.cancelAsync(initial.operationId(), "runner_shutdown", CREATED_MS + 4L));
                require(entry.root() == physicalRoot && !port.events.contains("detach")
                                && entry.pendingTerminalSettlement().target() == ChainTicketState.FAILED
                                && "terminal_failure".equals(entry.pendingTerminalSettlement().reasonToken()),
                        "handoff or shutdown replaced an unsettled physical terminal result");

                faults.release();
                require(reconciliation.get(10L, TimeUnit.SECONDS).committed(),
                        "terminal-settlement reconciliation did not commit");
                ChainResumeCoordinator.Result truthPending = await(runtime.tickAsync(
                        initial.operationId(), CREATED_MS + 5L));
                ChainTicket journaled = store.get(initial.operationId()).orElseThrow();
                require(!truthPending.committed() && journaled.state() == ChainTicketState.RUNNING
                                && entry.pendingTerminalSettlement().boundaryJournaled()
                                && journaled.checkpoint().boundaryRecords().contains(terminalBoundary)
                                && journaled.checkpoint().receiptLedger().equals(port.terminalReceipts)
                                && journaled.checkpoint().frozenIdentityFingerprints().contains(ZERO_HASH)
                                && journaled.recovery().retryBudget().remainingActiveTickBudget() == 399L
                                && journaled.checkpoint().current().remainingActiveTickBudget() == 399L
                                && port.tickCount == 1 && callbacks.get() == 0,
                        "ordinary tick did not journal retained boundary, receipts and tick debit once");
                require(physicalRoot.gate().isClosed() && !physicalRoot.isTaskTickAllowed(),
                        "deferred terminal truth capture reopened the physical root");

                ReconciliationReport latestReport = freshReconciliation(2L);
                require(store.compareAndSetReconciliationAsync(initial.operationId(),
                                ChainTicketStore.ExpectedVersion.of(journaled), latestReport, entry.gate())
                                .toCompletableFuture().get(10L, TimeUnit.SECONDS).committed(),
                        "terminal truth retry fixture did not advance the current ticket revision");
                port.retryTerminalTruth = false;
                port.failNextTerminate = true;
                ChainResumeCoordinator.Result cleanupPending = await(runtime.tickAsync(
                        initial.operationId(), DEADLINE_MS + 1L));
                require(!cleanupPending.committed()
                                && "terminal_cleanup_pending".equals(cleanupPending.reasonToken())
                                && callbacks.get() == 0,
                        "failed terminal cleanup released callback ownership");
                ChainResumeCoordinator.Result settled = await(runtime.tickAsync(
                        initial.operationId(), DEADLINE_MS + 2L));
                ChainTicket durable = store.get(initial.operationId()).orElseThrow();
                require(settled.committed() && durable.state() == ChainTicketState.FAILED
                                && "terminal_failure".equals(durable.completion().terminalOutcome().reasonToken())
                                && durable.completion().terminalOutcome().committedEpochMs() == CREATED_MS + 2L
                                && durable.completion().outbox().truth() != null
                                && durable.claims().lastReconciliation().equals(latestReport)
                                && durable.checkpoint().boundaryRecords().size()
                                == before.checkpoint().boundaryRecords().size() + 1
                                && durable.checkpoint().receiptLedger().equals(port.terminalReceipts)
                                && durable.recovery().retryBudget().remainingActiveTickBudget() == 399L
                                && durable.checkpoint().current().remainingActiveTickBudget() == 399L,
                        "terminal retry lost the first outcome, latest claims, evidence or exact tick debit");
                require(callbacks.get() == 1 && port.tickCount == 1 && physicalRoot.isDetached()
                                && runtime.runtimes().get(initial.operationId()).isEmpty()
                                && runtime.liveOwners().owner(initial.operationId()).isEmpty(),
                        "ordinary tick settlement did not release runtime ownership exactly once");
                require(!await(runtime.tickAsync(initial.operationId(), DEADLINE_MS + 3L)).committed()
                                && callbacks.get() == 1 && port.tickCount == 1,
                        "duplicate terminal retry repeated a physical tick or callback");
            } finally {
                faults.release();
            }
        } finally {
            deleteTree(root);
        }
    }

    private static ReconciliationReport freshReconciliation(long sequence) {
        InventoryDigest digest = new InventoryDigest(sequence, InventoryDigest.Freshness.FRESH,
                ZERO_HASH, 0, 0L, 0L);
        return new ReconciliationReport(sequence, List.of(), List.of(), List.of(), List.of(),
                digest, ReconciliationReport.Freshness.FRESH);
    }

    private static void exhaustedActiveTickBudgetNeverAllowsAnotherPhysicalTick() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-active-tick-exhaustion-");
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.CONTINUE);
        port.tickModes.addLast(TickMode.SUCCEED);
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture(1L);
            require(await(runtime.acceptAsync(
                            initial, ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L))
                            .committed(),
                    "active-tick exhaustion fixture acceptance failed");

            ChainResumeCoordinator.Result exhausted = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            require(exhausted.committed()
                            && exhausted.ticket().state() == ChainTicketState.FAILED
                            && exhausted.ticket().recovery().retryBudget()
                            .remainingActiveTickBudget() == 0L
                            && port.tickCount == 1
                            && callbacks.get() == 1
                            && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "last permitted active tick reopened instead of terminalizing durably");

            ChainResumeCoordinator.Result duplicate = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 3L));
            require(!duplicate.committed()
                            && port.tickCount == 1
                            && callbacks.get() == 1,
                    "zero active-tick budget allowed an extra physical mutation tick");
        } finally {
            deleteTree(root);
        }
    }

    private static void terminalTruthRetryBlocksTerminalCasAndCaptureFollowsQuiesce()
            throws Exception {
        Path root = Files.createTempDirectory("chain-resume-terminal-truth-retry-");
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.captureSchematicTruth = true;
            port.retryTerminalTruth = true;
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "terminal-truth retry fixture acceptance failed");

            ChainResumeCoordinator.Result blocked = await(runtime.cancelAsync(
                    initial.operationId(), "runner_shutdown", CREATED_MS + 2L));
            ChainTicket durable = store.get(initial.operationId()).orElseThrow();
            int quiesceIndex = port.events.lastIndexOf("quiesce");
            int captureIndex = port.events.lastIndexOf("capture_truth");
            require(!blocked.committed() && durable.state() == ChainTicketState.RUNNING,
                    "terminal CAS committed before in-flight schematic truth was durable");
            require(callbacks.get() == 0 && runtime.runtimes().get(initial.operationId()).isPresent(),
                    "retryable terminal capture released ownership or callback authority");
            require(quiesceIndex >= 0 && captureIndex > quiesceIndex,
                    "terminal truth was captured before the live root was closed and quiesced");

            port.retryTerminalTruth = false;
            ChainResumeCoordinator.Result terminal = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 3L));
            require(terminal.committed() && terminal.ticket().state() == ChainTicketState.CANCELLED
                            && terminal.ticket().completion().outbox().truth() != null,
                    "durable terminal truth did not unblock the exact terminal CAS");
            require(callbacks.get() == 1 && port.tickCount == 0
                            && "runner_shutdown".equals(terminal.ticket().completion().terminalOutcome().reasonToken())
                            && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "ordinary terminal retry did not preserve cancellation and exact-once ownership");
        } finally {
            deleteTree(root);
        }
    }

    private static void terminalTickTruthIsCapturedBeforeTerminalCas() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-terminal-tick-truth-");
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            FakePort port = new FakePort();
            port.tickModes.addLast(TickMode.SUCCEED);
            port.captureSchematicTruth = true;
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            port.terminalTickTruth = terminalTickTruth(initial);
            require(await(runtime.acceptAsync(initial, ignored -> {
                        callbacks.incrementAndGet();
                        require(store.get(initial.operationId()).orElseThrow().state().isTerminal(),
                                "terminal callback ran before terminal CAS");
                        port.events.add("callback");
                    }, CREATED_MS + 1L)).committed(), "terminal-tick truth fixture acceptance failed");

            ChainResumeCoordinator.Result terminal = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            require(terminal.committed() && terminal.ticket().state() == ChainTicketState.SUCCEEDED,
                    "terminal tick did not commit success");
            int quiesceIndex = port.events.indexOf("quiesce");
            int captureIndex = port.events.lastIndexOf("capture_truth");
            int callbackIndex = port.events.lastIndexOf("callback");
            require(quiesceIndex >= 0 && captureIndex > quiesceIndex
                            && callbackIndex > captureIndex,
                    "terminal truth fence order was not quiesce, capture, CAS, callback");
            require(port.events.lastIndexOf("capture_truth_closed") > captureIndex,
                    "terminal truth capture did not observe the closed mutation gate");

            SchematicBuildTruth durable = terminal.ticket().completion().outbox().truth();
            require(durable != null && durable.equals(port.capturedTerminalTruth)
                            && durable.status() == SchematicBuildTruth.Status.SUCCESS
                            && durable.causeCategory() == SchematicBuildTruth.CauseCategory.COMPLETE,
                    "terminal CAS did not retain the captured typed success truth");
            require(!durable.equals(port.terminalTickTruth),
                    "tick-supplied truth bypassed the capture-bound terminal authority");
            require(callbacks.get() == 1
                            && terminal.ticket().completion().outbox().ackState()
                            == ChainTicket.CompletionOutbox.AckState.PENDING,
                    "terminal truth fence violated exact-once callback/outbox ownership");
            require(!await(runtime.tickAsync(initial.operationId(), CREATED_MS + 3L)).committed()
                            && callbacks.get() == 1,
                    "duplicate terminal tick repeated completion delivery");
        } finally {
            deleteTree(root);
        }
    }

    private static SchematicBuildTruth terminalTickTruth(ChainTicket ticket) {
        return new SchematicBuildTruth(ticket.operationId(),
                ticket.identity().completionReceiptId(), SchematicBuildTruth.Status.SUCCESS,
                SchematicBuildTruth.CauseCategory.COMPLETE, "tick_snapshot",
                SchematicBuildTruth.OwnerCategory.RUNNER, SchematicBuildTruth.Mode.NEW_BUILD,
                "minecraft:overworld", new SchematicBuildTruth.Coordinate(0, 64, 0), "NORTH",
                new SchematicBuildTruth.ReviewedStructure(
                        "Tick Fixture", "schematic.playerengine.fixture.name", "revision:test",
                        "catalog:test", ZERO_HASH, ZERO_HASH, ZERO_HASH),
                true, 1, 0, 0, 1, 1, List.of(), List.of("tick_only"), true,
                new SchematicBuildTruth.RepairTarget("waypoint:tick", "minecraft:overworld",
                        new SchematicBuildTruth.Coordinate(0, 64, 0), "NORTH"),
                SchematicBuildTruth.waitFor(SchematicBuildTruth.Status.SUCCESS, "tick_snapshot"));
    }

    private static void busyReconciliationCannotStrandClosedBudgetJournal() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-budget-journal-race-");
        BlockingWriteFault faults = new BlockingWriteFault();
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.SPEND_TWENTY);
        try (ChainTicketStore store = store(root, faults)) {
            try {
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
                ChainTicket initial = fixture();
                ChainResumeCoordinator.Result accepted = await(runtime.acceptAsync(
                        initial, ignored -> { }, CREATED_MS + 1L));
                require(accepted.committed() && accepted.ticket().state() == ChainTicketState.RUNNING,
                        "budget-journal race fixture acceptance failed");
                ChainTicket beforeReconciliation = store.get(initial.operationId()).orElseThrow();
                InventoryDigest digest = new InventoryDigest(1L, InventoryDigest.Freshness.FRESH,
                        ZERO_HASH, 0, 0L, 0L);
                ReconciliationReport report = new ReconciliationReport(1L, List.of(), List.of(),
                        List.of(), List.of(), digest, ReconciliationReport.Freshness.FRESH);

                faults.arm();
                CompletableFuture<TicketMutationResult> reconciliation = CompletableFuture.supplyAsync(() ->
                        store.compareAndSetReconciliationAsync(initial.operationId(),
                                        ChainTicketStore.ExpectedVersion.of(beforeReconciliation), report,
                                        runtime.runtimes().get(initial.operationId()).orElseThrow().gate())
                                .toCompletableFuture().join());
                require(faults.awaitEntered(),
                        "reconciliation write never entered its controlled in-flight window");

                ChainResumeCoordinator.Result pending = await(runtime.tickAsync(
                        initial.operationId(), CREATED_MS + 2L));
                ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                        .get(initial.operationId()).orElseThrow();
                require(pending.status() == ChainResumeCoordinator.Status.NO_CHANGE
                                && "active_tick_journal_pending".equals(pending.reasonToken()),
                        "busy budget journal was not retained for retry");
                require(entry.pendingActiveTickJournal() != null
                                && entry.pendingActiveTickJournal().consumed() == 20L
                                && entry.pendingActiveTickJournal().state()
                                == ChainResumeRuntimeRegistry.ActiveTickJournalState.UNJOURNALED
                                && entry.gate().isClosed()
                                && !entry.root().isTaskTickAllowed(),
                        "busy budget journal did not keep the exact physical root closed");
                require(port.tickCount == 1,
                        "physical root tick count changed while its budget journal was pending");
                require(port.events.contains("hold") && !port.events.contains("quiesce")
                                && port.held.getAsBoolean(),
                        "a save took the running step's work away instead of holding it");
                ChainResumeCoordinator.Result blockedHandoff = await(runtime.beginHandoffAsync(
                        initial.operationId(), "body_language", "gesture", CREATED_MS + 3L));
                require(blockedHandoff.status() == ChainResumeCoordinator.Status.NO_CHANGE
                                && "active_tick_journal_pending".equals(blockedHandoff.reasonToken())
                                && !port.events.contains("detach"),
                        "lifecycle handoff bypassed an unjournaled active-tick delta");

                faults.release();
                require(reconciliation.get(10L, TimeUnit.SECONDS).committed(),
                        "controlled reconciliation did not commit");
                require(entry.gate().isClosed() && !entry.root().isTaskTickAllowed(),
                        "late reconciliation acknowledgement reopened the pending budget journal");
                ChainResumeCoordinator.Result retried = await(runtime.tickAsync(
                        initial.operationId(), CREATED_MS + 4L));
                ChainTicket durable = store.get(initial.operationId()).orElseThrow();
                require(retried.committed()
                                && durable.recovery().retryBudget().remainingActiveTickBudget() == 380L
                                && durable.checkpoint().current().remainingActiveTickBudget() == 380L,
                        "retained budget journal did not debit exactly twenty ticks once");
                require(!port.held.getAsBoolean(), "the step stayed held after its save");
                require(entry.pendingActiveTickJournal() == null
                                && entry.root().isTaskTickAllowed()
                                && port.tickCount == 1,
                        "successful retained budget journal did not reopen without a duplicate task tick");
                require(await(runtime.cancelAsync(initial.operationId(), "fixture_cleanup",
                                CREATED_MS + 5L)).committed(),
                        "budget-journal race fixture cleanup failed");
            } finally {
                faults.release();
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void deadlineCrossingStillJournalsAlreadyConsumedTicks() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-budget-journal-deadline-");
        BlockingWriteFault faults = new BlockingWriteFault();
        FakePort port = new FakePort();
        port.tickModes.addLast(TickMode.SPEND_TWENTY);
        try (ChainTicketStore store = store(root, faults)) {
            try {
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
                ChainTicket initial = fixture();
                require(await(runtime.acceptAsync(initial, ignored -> { }, CREATED_MS + 1L)).committed(),
                        "deadline journal fixture acceptance failed");
                ChainTicket beforeReconciliation = store.get(initial.operationId()).orElseThrow();
                InventoryDigest digest = new InventoryDigest(2L, InventoryDigest.Freshness.FRESH,
                        ZERO_HASH, 0, 0L, 0L);
                ReconciliationReport report = new ReconciliationReport(2L, List.of(), List.of(),
                        List.of(), List.of(), digest, ReconciliationReport.Freshness.FRESH);

                faults.arm();
                CompletableFuture<TicketMutationResult> reconciliation = CompletableFuture.supplyAsync(() ->
                        store.compareAndSetReconciliationAsync(initial.operationId(),
                                        ChainTicketStore.ExpectedVersion.of(beforeReconciliation), report,
                                        runtime.runtimes().get(initial.operationId()).orElseThrow().gate())
                                .toCompletableFuture().join());
                require(faults.awaitEntered(),
                        "deadline reconciliation never entered its controlled in-flight window");
                ChainResumeCoordinator.Result pending = await(runtime.tickAsync(
                        initial.operationId(), DEADLINE_MS - 1L));
                require(pending.status() == ChainResumeCoordinator.Status.NO_CHANGE
                                && port.tickCount == 1,
                        "deadline fixture did not retain its consumed ticks before expiry");

                faults.release();
                require(reconciliation.get(10L, TimeUnit.SECONDS).committed(),
                        "deadline reconciliation did not commit");
                ChainResumeCoordinator.Result expired = await(runtime.tickAsync(
                        initial.operationId(), DEADLINE_MS + 1L));
                require(expired.committed() && expired.ticket().state() == ChainTicketState.FAILED
                                && "deadline_expired".equals(
                                expired.ticket().completion().terminalOutcome().reasonToken()),
                        "deadline crossing did not terminalize after settling consumed ticks");
                require(expired.ticket().recovery().retryBudget().remainingActiveTickBudget() == 380L
                                && expired.ticket().checkpoint().current().remainingActiveTickBudget() == 380L
                                && port.tickCount == 1
                                && runtime.runtimes().get(initial.operationId()).isEmpty(),
                        "deadline crossing discarded or double-counted the retained tick journal");
            } finally {
                faults.release();
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void reopenFailureTerminalizesAfterOneDurableDebit() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-budget-journal-reopen-");
        ArmableGateOpenFault faults = new ArmableGateOpenFault();
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        port.tickModes.addLast(TickMode.SPEND_TWENTY);
        try (ChainTicketStore store = store(root, faults)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(),
                    "reopen-failure fixture acceptance failed");
            faults.arm();
            ChainResumeCoordinator.Result failed = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 2L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED
                            && "terminal_failure".equals(
                            failed.ticket().completion().terminalOutcome().reasonToken()),
                    "gate reopen failure did not produce one durable terminal result");
            require(failed.ticket().recovery().retryBudget().remainingActiveTickBudget() == 380L
                            && failed.ticket().checkpoint().current().remainingActiveTickBudget() == 380L
                            && port.tickCount == 1
                            && callbacks.get() == 1
                            && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "gate reopen failure lost, repeated, or retained its durable tick debit");
        } finally {
            deleteTree(root);
        }
    }

    private static void completingJournalCleanupRetriesExactlyOnce() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-budget-journal-completing-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        port.tickModes.addLast(TickMode.SPEND_TWENTY);
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "completing-journal fixture acceptance failed");
            require(await(runtime.tickAsync(initial.operationId(), CREATED_MS + 2L)).committed(),
                    "completing-journal fixture did not debit its physical tick");

            ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                    .get(initial.operationId()).orElseThrow();
            OperationGatedTask liveRoot = entry.root();
            OperationExecutionRegistry.LiveOwner owner = entry.liveOwner();
            liveRoot.closeAndQuiesce();
            ChainResumeRuntimeRegistry.ActiveTickJournal retained = entry.retainActiveTickJournal(
                    20L, CREATED_MS + 2L, liveRoot, owner);
            entry.markActiveTickJournalDurable(retained);

            ChainTicket running = store.get(initial.operationId()).orElseThrow();
            ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                    ChainTicketState.FAILED, "terminal_failure", CREATED_MS + 3L);
            ChainTicket.CompletionOutbox outbox = ChainTicket.CompletionOutbox.pending(
                    running.identity().completionReceiptId(), "terminal_failure");
            ChainTicket.CompletionGroup completion = ChainTicket.CompletionGroup.complete(
                    running.operationId(), outcome, outbox);
            TicketMutationResult completing = store.compareAndSetAsync(running.operationId(),
                            ChainTicketStore.ExpectedVersion.of(running), (current, nonce) -> new ChainTicket(
                                    current.identity(), current.budget(), current.plan(), current.checkpoint(),
                                    current.claims(), current.recovery(), current.ownership().advance(
                                    ChainTicketState.COMPLETING, current.ownership().leaseOwner(),
                                    current.ownership().leaseExpiryEpochMs(), nonce), completion), entry.gate())
                    .toCompletableFuture().get(10L, TimeUnit.SECONDS);
            require(completing.committed()
                            && completing.publishedTicket().state() == ChainTicketState.COMPLETING,
                    "completing-journal fixture did not publish its crash-visible envelope");
            require(await(runtime.cancelAsync(initial.operationId(), "fixture_cleanup",
                            CREATED_MS + 4L)).status() == ChainResumeCoordinator.Status.NO_CHANGE,
                    "completing journal allowed lifecycle replacement before finalization");

            port.failNextTerminate = true;
            ChainResumeCoordinator.Result cleanupPending = await(
                    runtime.finalizeCompletingAsync(initial.operationId()));
            ChainTicket terminal = store.get(initial.operationId()).orElseThrow();
            require(!cleanupPending.committed()
                            && "terminal_cleanup_pending".equals(cleanupPending.reasonToken())
                            && terminal.state() == ChainTicketState.FAILED
                            && callbacks.get() == 0
                            && runtime.runtimes().get(initial.operationId()).isPresent(),
                    "production completing finalizer did not preserve failed cleanup for retry");

            ChainResumeCoordinator.Result failed = await(
                    runtime.finalizeTerminalRuntimeAsync(initial.operationId()));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED
                            && failed.ticket().recovery().retryBudget().remainingActiveTickBudget() == 380L
                            && failed.ticket().checkpoint().current().remainingActiveTickBudget() == 380L
                            && port.tickCount == 1
                            && callbacks.get() == 1
                            && runtime.runtimes().get(initial.operationId()).isEmpty(),
                    "terminal cleanup retry lost or duplicated durable work/callback authority");
        } finally {
            deleteTree(root);
        }
    }

    private static void duplicateCashInIsSerializedAndResumesSameFrozenOperation() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-cashin-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "acceptance failed");
            require(await(runtime.beginHandoffAsync(initial.operationId(), "body_language",
                    "gesture", CREATED_MS + 2L)).ticket().state()
                    == ChainTicketState.INTERRUPTION_ACTIVE, "handoff did not install reaction");
            require(await(runtime.reactionCompletedAsync(initial.operationId())).ticket().state()
                    == ChainTicketState.PENDING_CASH_IN, "reaction did not become cash-in eligible");

            port.blockObservation = true;
            var first = runtime.cashInAsync(initial.operationId(), CREATED_MS + 3L);
            require(port.observationEntered.await(5L, TimeUnit.SECONDS), "cash-in never reached observation");
            ChainResumeCoordinator.Result duplicate = await(runtime.cashInAsync(
                    initial.operationId(), CREATED_MS + 3L));
            require(duplicate.status() == ChainResumeCoordinator.Status.BUSY,
                    "duplicate cash-in was not serialized");
            port.releaseObservation.countDown();
            ChainResumeCoordinator.Result resumed = await(first);
            require(resumed.committed() && resumed.ticket().state() == ChainTicketState.RUNNING,
                    "cash-in did not restore the original runner");
            require(resumed.ticket().operationId().equals(initial.operationId())
                            && resumed.ticket().identity().executionId().equals(initial.identity().executionId()),
                    "cash-in created a replacement operation identity");
            require(resumed.ticket().budget().equals(initial.budget()),
                    "cash-in renewed the frozen operation budget");
            require(callbacks.get() == 0, "transient handoff resolved the terminal callback");

            ChainResumeCoordinator.Result cancelled = await(runtime.cancelAsync(
                    initial.operationId(), "operator_cancelled", CREATED_MS + 4L));
            require(cancelled.ticket().completion().outbox().ackState()
                            == ChainTicket.CompletionOutbox.AckState.PENDING,
                    "cancel path falsely acknowledged destination delivery");
            require(callbacks.get() == 1, "cancel path did not resolve the original callback once");
        } finally {
            port.releaseObservation.countDown();
            deleteTree(root);
        }
    }

    private static void gateOpenFaultNeverTicksAndTerminatesOnce() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-gate-fault-");
        RecoveryFaultInjector.OneShot faults = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN));
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, faults)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
            ChainResumeCoordinator.Result result = await(runtime.acceptAsync(
                    fixture(), ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L));
            require(result.committed() && result.ticket().state() == ChainTicketState.FAILED,
                    "gate-open fault did not fail closed");
            require(port.tickCount == 0, "task ticked despite a failed mutation-gate open");
            require(callbacks.get() == 1, "gate-open fault did not resolve callback exactly once");
            require(result.ticket().completion().outbox().ackState()
                            == ChainTicket.CompletionOutbox.AckState.PENDING,
                    "fault terminal falsely acknowledged destination delivery");
            require(faults.observed(RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN),
                    "gate-open fault hook was not reached");
        } finally {
            deleteTree(root);
        }
    }

    private static void recoveryOverlayRetryAndCursorPersistOnTheSameTicket() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-recovery-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        ResourceKey resource = ResourceKey.simple("minecraft:item", "test:external");
        port.providers = RecoveryProvider.Registry.of(List.of(provider("test:external_provider", 3L)));
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = recoveryFixture(resource);
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "recovery acceptance failed");
            require(await(runtime.beginHandoffAsync(initial.operationId(), "food", "food_reaction",
                    CREATED_MS + 2L)).committed(), "recovery handoff failed");
            require(await(runtime.reactionCompletedAsync(initial.operationId())).committed(),
                    "recovery reaction completion failed");

            ChainResumeCoordinator.Result planned = await(runtime.cashInAsync(
                    initial.operationId(), CREATED_MS + 3L));
            require(planned.committed() && planned.ticket().state() == ChainTicketState.RECOVERY_PLANNED,
                    "provider deficit did not publish RECOVERY_PLANNED");
            require(planned.ticket().recovery().overlay() != null
                            && planned.ticket().recovery().overlay().actions().size() == 1,
                    "full recovery overlay was not persisted");
            require(planned.ticket().recovery().retryBudget().recoveryRounds() == 1,
                    "recovery round was not persisted");

            ChainResumeCoordinator.Result launched = await(runtime.cashInAsync(
                    initial.operationId(), CREATED_MS + 4L));
            require(launched.committed() && launched.ticket().state() == ChainTicketState.REACQUIRING,
                    "reacquire action was not installed");
            require(launched.ticket().recovery().overlay().phase() == RecoveryOverlay.Phase.REACQUIRING
                            && launched.ticket().recovery().retryBudget().totalExecutions() == 1,
                    "recovery execution state was not durably reserved");
            port.tickModes.addLast(TickMode.CONTINUE);
            ChainResumeCoordinator.Result validated = await(runtime.tickAsync(
                    initial.operationId(), CREATED_MS + 5L));
            require(validated.committed() && validated.ticket().state() == ChainTicketState.VALIDATING,
                    "completed recovery action did not return to validation");
            require(validated.ticket().recovery().overlay().actionCursor() == 1,
                    "recovery cursor was not persisted");

            port.liveCounts = Map.of(resource, 3L);
            ChainResumeCoordinator.Result resumed = await(runtime.cashInAsync(
                    initial.operationId(), CREATED_MS + 6L));
            require(resumed.committed() && resumed.ticket().state() == ChainTicketState.RUNNING,
                    "satisfied post-recovery validation did not resume original work");
            require(resumed.ticket().operationId().equals(initial.operationId())
                            && resumed.ticket().budget().equals(initial.budget()),
                    "nested recovery replaced identity or renewed budget");
            require(callbacks.get() == 0, "nested recovery resolved the terminal callback early");
            await(runtime.cancelAsync(initial.operationId(), "test_complete", CREATED_MS + 7L));
        } finally {
            deleteTree(root);
        }
    }

    /** A long step can meet many fights. Only its time and its ticks end it. */
    private static void pausesWithNothingToRepairAllResume() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-pauses-");
        FakePort port = new FakePort();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> {}, CREATED_MS + 1L)).committed(), "pauses: not accepted");
            for (int pause = 1; pause <= 20; pause++) {
                ChainResumeCoordinator.Result resumed = pauseAndCashIn(runtime, initial.operationId(), CREATED_MS + 10L * pause);
                require(resumed.committed() && resumed.ticket().state() == ChainTicketState.RUNNING,
                        "pause " + pause + " did not resume");
            }
            port.capturedRemainingTicks = 0L;
            requireStopped(pauseAndCashIn(runtime, initial.operationId(), CREATED_MS + 1_000L), "a step without ticks went on");
        } finally {
            deleteTree(root);
        }
    }

    /** What is missing is fetched, and then it is missing again. {@code pauseBetween}: a pause with nothing to repair in between. */
    private static void aRepairThatDoesNotHelpIsStopped(boolean pauseBetween) throws Exception {
        Path root = Files.createTempDirectory("chain-resume-endless-repair-");
        FakePort port = new FakePort();
        ResourceKey resource = ResourceKey.simple("minecraft:item", "test:external");
        port.providers = RecoveryProvider.Registry.of(List.of(provider("test:external_provider", 3L)));
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = recoveryFixture(resource);
            UUID id = initial.operationId();
            require(await(runtime.acceptAsync(initial, ignored -> {}, CREATED_MS + 1L)).committed(), "endless: not accepted");
            long now = CREATED_MS + 10L;
            ChainResumeCoordinator.Result next = pauseAndCashIn(runtime, id, now);
            int repairs = 0;
            while (next.ticket().state() == ChainTicketState.RECOVERY_PLANNED && repairs < 10) {
                repairs++;
                port.serverTick += 1_000L;
                require(await(runtime.cashInAsync(id, ++now)).ticket().state() == ChainTicketState.REACQUIRING, "endless: no repair");
                port.tickModes.addLast(TickMode.CONTINUE);
                require(await(runtime.tickAsync(id, ++now)).ticket().state() == ChainTicketState.VALIDATING, "endless: not repaired");
                if (pauseBetween) {
                    port.liveCounts = Map.of(resource, 3L);
                    require(await(runtime.cashInAsync(id, ++now)).ticket().state() == ChainTicketState.RUNNING, "endless: not resumed");
                    require(pauseAndCashIn(runtime, id, now += 10L).ticket().state() == ChainTicketState.RUNNING, "endless: not paused");
                    port.liveCounts = Map.of();
                    next = pauseAndCashIn(runtime, id, now += 10L);
                } else {
                    next = await(runtime.cashInAsync(id, ++now));
                }
            }
            // After a pause in between everything looks as it did before the first repair, so the first repeat ends it.
            require(repairs >= 1 && repairs <= (pauseBetween ? 1 : RecoveryRetryBudget.MAX_RECOVERY_ROUNDS),
                    "endless: " + repairs + " repairs");
            requireStopped(next, "an endless repair went on");
        } finally {
            deleteTree(root);
        }
    }

    private static ChainResumeCoordinator.Result pauseAndCashIn(ChainResumeWorldRuntime runtime, UUID id, long now) throws Exception {
        require(await(runtime.beginHandoffAsync(id, "defense", "defense_reaction", now)).committed(), "no hand-over");
        require(await(runtime.reactionCompletedAsync(id)).committed(), "the reaction did not end");
        return await(runtime.cashInAsync(id, now + 1L));
    }

    private static void requireStopped(ChainResumeCoordinator.Result result, String message) {
        require(result.committed() && result.ticket().state() == ChainTicketState.FAILED
                && result.ticket().completion().terminalOutcome().reasonToken().equals("retry_exhausted"), message);
    }

    private static void hardDeadlineNeverRenewsAcrossHandoff() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-deadline-");
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                    store, port, RecoveryFaultInjector.NONE);
            ChainTicket initial = fixture();
            require(await(runtime.acceptAsync(initial, ignored -> callbacks.incrementAndGet(),
                    CREATED_MS + 1L)).committed(), "acceptance failed");
            require(await(runtime.beginHandoffAsync(initial.operationId(), "defense", "defense_reaction",
                    CREATED_MS + 2L)).committed(), "deadline handoff failed");
            require(await(runtime.reactionCompletedAsync(initial.operationId())).committed(),
                    "deadline reaction completion failed");
            ChainResumeCoordinator.Result expired = await(runtime.cashInAsync(
                    initial.operationId(), DEADLINE_MS));
            require(expired.committed() && expired.ticket().state() == ChainTicketState.FAILED,
                    "expired cash-in did not terminate");
            require(expired.ticket().budget().absoluteHardDeadlineEpochMs() == DEADLINE_MS,
                    "handoff renewed the hard deadline");
            require(callbacks.get() == 1, "deadline terminal callback count mismatch");
        } finally {
            deleteTree(root);
        }
    }

    private static void callbackCasFaultFailsClosedAndStillResolvesOnce() throws Exception {
        Path root = Files.createTempDirectory("chain-resume-callback-fault-");
        RecoveryFaultInjector.OneShot faults = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.BEFORE_CALLBACK_CAS));
        FakePort port = new FakePort();
        AtomicInteger callbacks = new AtomicInteger();
        try (ChainTicketStore store = store(root, faults)) {
            ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, faults);
            ChainResumeCoordinator.Result result = await(runtime.acceptAsync(
                    fixture(), ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L));
            require(result.committed() && result.ticket().state() == ChainTicketState.FAILED,
                    "callback-owner fault did not durably fail closed");
            require(port.tickCount == 0, "callback-owner fault allowed a task tick");
            require(callbacks.get() == 1, "callback-owner recovery did not resolve exactly once");
            require(result.ticket().completion().outbox().ackState()
                            == ChainTicket.CompletionOutbox.AckState.PENDING,
                    "callback-owner fault falsely acknowledged destination delivery");
        } finally {
            deleteTree(root);
        }
    }

    private static ChainTicket fixture() {
        return fixture(400L);
    }

    private static ChainTicket fixture(long activeTickBudget) {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID receiptId = UUID.randomUUID();
        StepRecoveryContract step = new StepRecoveryContract("step_0", 0, "test_step", 1,
                Map.of("mode", new TypedValue.TokenValue("fixture")), List.of(), List.of(), List.of(),
                ReplayClass.IDEMPOTENT, RetryContract.none(), "playerengine:test_checkpoint",
                "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId, receiptId,
                List.of(step), List.of(), DEADLINE_MS, activeTickBudget);
        RecoveryCheckpoint checkpoint = checkpoint(UUID.randomUUID(), snapshot, activeTickBudget);
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, receiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority");
        return new ChainTicket(identity,
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, activeTickBudget),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, "step_0", null, checkpoint, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null,
                        UUID.randomUUID(), 0L, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
    }

    private static ChainTicket recoveryFixture(ResourceKey resource) {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID receiptId = UUID.randomUUID();
        ResourceClaim claim = new ResourceClaim(UUID.randomUUID(), new ResourceSelector.Exact(resource), 3L,
                ResourceClaim.ClaimKind.CONSUMPTIVE,
                new CustodyContract("test:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                        CustodyContract.Ownership.CONSUMED, false));
        StepRecoveryContract step = new StepRecoveryContract("step_0", 0, "test_step", 1,
                Map.of(), List.of(claim), List.of(), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), "playerengine:test_checkpoint", "playerengine:test_reconciler");
        ResourceBinding binding = new ResourceBinding(UUID.randomUUID(),
                new SupplySource.RecoveryProvider("test:external_provider"), "step_0", claim.demandId(),
                claim.selector(), 3L, ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId, receiptId,
                List.of(step), List.of(binding), DEADLINE_MS, 400L);
        RecoveryCheckpoint checkpoint = checkpoint(UUID.randomUUID(), snapshot, 400L);
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, receiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority");
        DesiredClaim desired = DesiredClaim.live(claim, "step_0", 0, true,
                DesiredClaim.Mode.CONSUME, CustodyIdentity.of(claim.custody(), "test_owner"), List.of());
        return new ChainTicket(identity,
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, 400L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, "step_0", null, checkpoint, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(desired), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null,
                        UUID.randomUUID(), 0L, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
    }

    private static RecoveryProvider provider(String providerId, long capacity) {
        return new RecoveryProvider() {
            @Override public String providerId() { return providerId; }
            @Override public long planningCapacity(ResourceSelector selector) { return capacity; }
            @Override public RecoveryOverlay.ActionOutcome reacquire(Request request) {
                return new RecoveryOverlay.ReplayVerifiedRemainder(request.outstandingUnits(), 0L);
            }
        };
    }

    private static RecoveryCheckpoint checkpoint(
            UUID attemptId,
            DurableChainSnapshot snapshot,
            long remainingTicks
    ) {
        return new RecoveryCheckpoint(UUID.randomUUID(), 0, "step_0",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                snapshot.hardDeadlineEpochMs(), remainingTicks, "playerengine:test_checkpoint", 1,
                Map.of(), List.of());
    }

    private static ChainTicketStore store(Path root, RecoveryFaultInjector faults) {
        return new ChainTicketStore(root, Runnable::run, faults, () -> CREATED_MS + 1L,
                "runtime-selftest", ticket -> null);
    }

    private static ChainResumeCoordinator.Result await(
            java.util.concurrent.CompletionStage<ChainResumeCoordinator.Result> stage
    ) throws Exception {
        return stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private enum TickMode { PAUSE, CONTINUE, SUCCEED, FAIL, FINAL_STEP, SPEND_TWENTY }

    static final class FakePort implements ChainResumeRuntimePort {
        private final Deque<TickMode> tickModes = new ArrayDeque<>();
        private final List<String> events = new ArrayList<>();
        private final CountDownLatch observationEntered = new CountDownLatch(1);
        private final CountDownLatch releaseObservation = new CountDownLatch(1);
        private long boundarySequence;
        private long serverTick = 100L;
        private int tickCount;
        private volatile boolean blockObservation;
        private volatile Map<ResourceKey, Long> liveCounts = Map.of();
        private volatile RecoveryProvider.Registry providers = RecoveryProvider.Registry.empty();
        private ChainTicketStore schematicGrantStore;
        private ServerGrantFixture
                schematicGrantFixture;
        private ChainTicket installTicket;
        private ChainTicket installPublishedTicket;
        private boolean schematicGrantBound;
        private boolean closedGateEvidenceRejected;
        private boolean failNextTerminate;
        private boolean captureSchematicTruth;
        private boolean retryTerminalTruth;
        private SchematicBuildTruth terminalTickTruth;
        private TickResult terminalTickOverride;
        private TickResult capturedTerminalTick;
        private int pendingTerminalCaptures;
        private int terminalCaptureCount;
        private boolean throwNextTerminalCapture;
        private List<ResourceReceipt> terminalReceipts = List.of();
        private SchematicBuildTruth capturedTerminalTruth;
        private String forcedInstallFailure;
        private java.util.function.BooleanSupplier held;
        private String unfitEvidence;
        private Long capturedRemainingTicks;
        private TickStatus failStatus = TickStatus.TERMINAL_FAILED;
        private String failReason = "physical_failure";

        @Override public Preparation prepareInitial(ChainTicket ticket) {
            return Preparation.ok(prepared(ticket, ticket.checkpoint().current().attemptId(), TaskKind.ORIGINAL));
        }

        @Override public Preparation prepareOriginalResume(ChainTicket ticket) {
            return Preparation.ok(prepared(ticket, UUID.randomUUID(), TaskKind.ORIGINAL));
        }

        @Override public Preparation prepareRecovery(ChainTicket ticket, RecoveryOverlay.Action action) {
            TaskKind kind = action instanceof RecoveryOverlay.ReacquireAction
                    ? TaskKind.RECOVERY_REACQUIRE : TaskKind.RECOVERY_REPLAY;
            return Preparation.ok(prepared(ticket, action.attemptId(), kind));
        }

        @Override public PortResult installGatedRoot(OperationGatedTask root) {
            events.add(root.gate().isClosed() ? "install_closed" : "install_open");
            if (schematicGrantStore != null) {
                installTicket = schematicGrantStore.get(root.operationId()).orElse(null);
                if (installTicket == null) {
                    return PortResult.failed(
                            SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON);
                }
                SchematicBuildCheckpointAuthority authority =
                        new SchematicBuildCheckpointAuthority(schematicGrantStore, root.gate(),
                                installTicket.operationId(), installTicket.identity().executionId(),
                                installTicket, schematicGrantFixture.generation());
                try {
                    schematicGrantFixture.bindAuthority(authority);
                    schematicGrantBound = authority.acknowledgeGrantAsync(
                                    installTicket.checkpoint().current(),
                                    installTicket.checkpoint().receiptLedger(),
                                    installTicket.checkpoint().frozenIdentityFingerprints(),
                                    installTicket.recovery())
                            .toCompletableFuture().join().isPresent();
                    String additionalFingerprint = SchematicBuildRecoveryContract.FrozenSpec
                            .fromContract(installTicket.plan().snapshot().steps().get(0))
                            .siteAuthorityDigest();
                    SchematicBuildCheckpointFence.Acknowledgement rejected = authority.bound()
                            .acknowledgeAsync(installTicket.checkpoint().current(), List.of(),
                                    List.of(additionalFingerprint), installTicket.recovery())
                            .toCompletableFuture().join();
                    closedGateEvidenceRejected = !rejected.published()
                            && "schematic_checkpoint_gate_closed".equals(rejected.reasonToken());
                    installPublishedTicket = schematicGrantStore.get(root.operationId()).orElse(null);
                } finally {
                    authority.close();
                }
                if (!schematicGrantBound) {
                    return PortResult.failed(
                            SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON);
                }
            }
            if (forcedInstallFailure != null) return PortResult.failed(forcedInstallFailure);
            return PortResult.ok();
        }

        @Override public PortResult replaceGatedRoot(OperationGatedTask root) {
            events.add(root.gate().isClosed() ? "replace_closed" : "replace_open");
            return PortResult.ok();
        }

        @Override public PortResult detachGatedRoot(OperationGatedTask root) {
            events.add("detach");
            return PortResult.ok();
        }

        @Override public PortResult terminateGatedRoot(OperationGatedTask root) {
            if (failNextTerminate) {
                failNextTerminate = false;
                events.add("terminate_failed");
                return PortResult.failed("injected_terminate_failure");
            }
            return detachGatedRoot(root);
        }

        @Override public TerminalTruthCapture captureTerminalTruth(
                OperationGatedTask root, ChainTicketState target, String reasonToken, UUID deliveryId) {
            events.add("capture_truth");
            events.add(root.gate().isClosed() ? "capture_truth_closed" : "capture_truth_open");
            if (retryTerminalTruth) {
                return TerminalTruthCapture.retry("terminal_truth_reconciliation_pending");
            }
            if (terminalTickOverride != null && terminalTickOverride.terminalTruth() != null) {
                return TerminalTruthCapture.ready(terminalTickOverride.terminalTruth());
            }
            if (!captureSchematicTruth) return TerminalTruthCapture.notApplicable();
            SchematicBuildTruth.Status status = target == ChainTicketState.CANCELLED
                    ? SchematicBuildTruth.Status.CANCELLED
                    : target == ChainTicketState.SUCCEEDED
                    ? SchematicBuildTruth.Status.SUCCESS
                    : SchematicBuildTruth.Status.INTERNAL_FAILURE;
            capturedTerminalTruth = new SchematicBuildTruth(
                    root.operationId(), deliveryId, status,
                    SchematicBuildTruth.causeFor(status, reasonToken), reasonToken,
                    SchematicBuildTruth.ownerFor(reasonToken), SchematicBuildTruth.Mode.NEW_BUILD,
                    "minecraft:overworld", new SchematicBuildTruth.Coordinate(0, 64, 0), "NORTH",
                    new SchematicBuildTruth.ReviewedStructure(
                            "Reviewed Fixture", "schematic.playerengine.fixture.name", "revision:test",
                            "catalog:test", ZERO_HASH, ZERO_HASH, ZERO_HASH),
                    false, 0, 0, 0, 0, 1, List.of(), List.of(), false, null,
                    SchematicBuildTruth.waitFor(status, reasonToken));
            return TerminalTruthCapture.ready(capturedTerminalTruth);
        }

        @Override public PortResult quiesce(PreparedTask task) {
            events.add("quiesce");
            return PortResult.ok();
        }

        @Override public PortResult hold(PreparedTask task, java.util.function.BooleanSupplier closed) {
            events.add("hold");
            held = closed;
            return PortResult.ok();
        }

        @Override public String unfitTerminalEvidence(PreparedTask task) { return unfitEvidence; }

        @Override public TickResult retryTerminalBoundary(PreparedTask task, TickResult pending) {
            terminalCaptureCount++;
            if (throwNextTerminalCapture) {
                throwNextTerminalCapture = false;
                throw new IllegalStateException("fixture capture unavailable");
            }
            if (pendingTerminalCaptures-- > 0) return pending;
            return capturedTerminalTick == null ? pending : capturedTerminalTick;
        }

        @Override public TickResult tick(PreparedTask task) {
            tickCount++;
            events.add("tick_" + tickCount);
            if (terminalTickOverride != null) return terminalTickOverride;
            TickMode mode = tickModes.isEmpty() ? null : tickModes.removeFirst();
            if (mode == null) {
                return new TickResult(TickStatus.RUNNING, task.operationId(), task.stepId(),
                        task.attemptId(), null, null, 0L, List.of(), List.of(), "running");
            }
            if (mode == TickMode.PAUSE) return TickResult.paused(task);
            if (mode == TickMode.SPEND_TWENTY) {
                return new TickResult(TickStatus.RUNNING, task.operationId(), task.stepId(),
                        task.attemptId(), null, null, 20L, List.of(), List.of(), "running");
            }
            RecoveryCheckpoint complete = new RecoveryCheckpoint(UUID.randomUUID(),
                    task.checkpoint().cursor(), task.stepId(), RecoveryCheckpoint.Phase.COMPLETE,
                    task.attemptId(), task.checkpoint().hardDeadlineEpochMs(),
                    capturedRemainingTicks == null
                            ? Math.max(0L, task.checkpoint().remainingActiveTickBudget() - 1L)
                            : capturedRemainingTicks,
                    task.checkpoint().checkpointCodecId(), task.checkpoint().checkpointCodecVersion(),
                    task.checkpoint().state(), task.checkpoint().settledReceipts());
            StepBoundaryRecord boundary = new StepBoundaryRecord(UUID.randomUUID(), ++boundarySequence,
                    task.stepId(), task.checkpoint().cursor(),
                    StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE, complete, ZERO_HASH);
            if (mode == TickMode.SUCCEED) {
                if (terminalTickTruth != null) {
                    return new TickResult(TickStatus.TERMINAL_SUCCEEDED,
                            task.operationId(), task.stepId(), task.attemptId(), boundary, null,
                            1L, List.of(), List.of(), "complete", terminalTickTruth);
                }
                return new TickResult(TickStatus.TERMINAL_SUCCEEDED, task.operationId(), task.stepId(),
                        task.attemptId(), boundary, null, 1L, List.of(), List.of(), "complete");
            }
            if (mode == TickMode.FAIL) {
                return new TickResult(failStatus, task.operationId(), task.stepId(),
                        task.attemptId(), boundary, null, 1L, terminalReceipts, List.of(ZERO_HASH),
                        failReason);
            }
            PreparedTask next = mode == TickMode.FINAL_STEP ? null : prepared(task.operationId(), task.executionId(),
                    task.stepId(), UUID.randomUUID(), task.kind(), complete.hardDeadlineEpochMs(),
                    complete.remainingActiveTickBudget());
            return new TickResult(TickStatus.STEP_COMPLETED, task.operationId(), task.stepId(),
                    task.attemptId(), boundary, next, 1L, List.of(), List.of(), "step_complete");
        }

        @Override public HandoffCapture captureHandoff(
                ChainTicket ticket,
                PreparedTask task,
                String causeToken
        ) {
            ChainTicket.CheckpointGroup source = ticket.checkpoint();
            RecoveryCheckpoint captured = task.checkpoint();
            if (capturedRemainingTicks != null) {
                captured = new RecoveryCheckpoint(captured.checkpointId(), captured.cursor(),
                        captured.activeStepId(), captured.phase(), captured.attemptId(),
                        captured.hardDeadlineEpochMs(), capturedRemainingTicks, captured.checkpointCodecId(),
                        captured.checkpointCodecVersion(), captured.state(), captured.settledReceipts());
            }
            return new HandoffCapture(Status.OK,
                    new ChainTicket.CheckpointGroup(source.originalResumeCursor(),
                            source.originalResumeStepId(), source.lastStableBoundary(), captured,
                            ticket.state(), source.boundaryRecords(), source.receiptLedger(),
                            source.frozenIdentityFingerprints()), "captured");
        }

        @Override public ReactionInstall installReaction(UUID operationId, String reactionKindToken) {
            return new ReactionInstall(Status.OK,
                    new ReactionHandle(operationId, UUID.randomUUID(), reactionKindToken), "installed");
        }

        @Override public PortResult markReactionTerminal(ReactionHandle reaction) {
            return PortResult.ok();
        }

        @Override public PortResult clearDerivedAllocations(UUID operationId) {
            return PortResult.ok();
        }

        @Override public CashInObservation observeForCashIn(ChainTicket ticket) {
            if (blockObservation) {
                observationEntered.countDown();
                try {
                    if (!releaseObservation.await(5L, TimeUnit.SECONDS)) {
                        return new CashInObservation(Status.FAILED, null, null, null, null,
                                serverTick, serverTick, "observation_timeout");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return new CashInObservation(Status.FAILED, null, null, null, null,
                            serverTick, serverTick, "observation_interrupted");
                }
            }
            long epoch = ++serverTick;
            InventoryDigest digest = new InventoryDigest(epoch, InventoryDigest.Freshness.FRESH,
                    ZERO_HASH, 0, 0L, 0L);
            ReconciliationReport report = new ReconciliationReport(epoch, List.of(), List.of(),
                    List.of(), List.of(), digest, ReconciliationReport.Freshness.FRESH);
            RecoveryPlanner.LiveObservation live = new RecoveryPlanner.LiveObservation(
                    liveCounts, Set.of(), Set.of(), Set.of(), Map.of());
            return new CashInObservation(Status.OK, live,
                    providers, ticket.claims().desiredClaims(), report,
                    serverTick, serverTick, "observed");
        }

        private static PreparedTask prepared(ChainTicket ticket, UUID attemptId, TaskKind kind) {
            RecoveryCheckpoint current = ticket.checkpoint().current();
            if (current == null) {
                return prepared(ticket.operationId(), ticket.identity().executionId(),
                        ticket.checkpoint().originalResumeStepId(), attemptId, kind,
                        ticket.budget().absoluteHardDeadlineEpochMs(),
                        ticket.recovery().retryBudget().remainingActiveTickBudget());
            }
            RecoveryCheckpoint resumed = new RecoveryCheckpoint(
                    UUID.randomUUID(), current.cursor(), current.activeStepId(), current.phase(),
                    attemptId, ticket.budget().absoluteHardDeadlineEpochMs(),
                    current.remainingActiveTickBudget(), current.checkpointCodecId(),
                    current.checkpointCodecVersion(), current.state(), current.settledReceipts());
            return new PreparedTask(ticket.operationId(), ticket.identity().executionId(),
                    current.activeStepId(), attemptId, UUID.randomUUID(), kind, resumed);
        }

        private static PreparedTask prepared(
                UUID operationId,
                UUID executionId,
                String stepId,
                UUID attemptId,
                TaskKind kind,
                long deadline,
                long remainingTicks
        ) {
            RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, stepId,
                    RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId, deadline, remainingTicks,
                    "playerengine:test_checkpoint", 1, Map.of(), List.of());
            return new PreparedTask(operationId, executionId, stepId, attemptId,
                    UUID.randomUUID(), kind, checkpoint);
        }
    }

    private static final class BlockingWriteFault implements RecoveryFaultInjector {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean armed;
        private int writesToSkip;

        private void arm() {
            armAfterWrites(0);
        }

        private void armAfterWrites(int count) {
            writesToSkip = count;
            armed = true;
        }

        private boolean awaitEntered() throws InterruptedException {
            return entered.await(5L, TimeUnit.SECONDS);
        }

        private void release() {
            release.countDown();
        }

        @Override
        public void at(Hook hook, UUID attemptId) throws InjectedFault {
            if (!armed || hook != Hook.BEFORE_TICKET_WRITE) return;
            if (writesToSkip > 0) {
                writesToSkip--;
                return;
            }
            armed = false;
            entered.countDown();
            try {
                if (!release.await(5L, TimeUnit.SECONDS)) {
                    throw new InjectedFault(hook, attemptId);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InjectedFault(hook, attemptId);
            }
        }
    }

    private static final class ArmableGateOpenFault implements RecoveryFaultInjector {
        private volatile boolean armed;

        private void arm() {
            armed = true;
        }

        @Override
        public void at(Hook hook, UUID attemptId) throws InjectedFault {
            if (armed && hook == Hook.BEFORE_MUTATION_GATE_OPEN) {
                armed = false;
                throw new InjectedFault(hook, attemptId);
            }
        }
    }
}
