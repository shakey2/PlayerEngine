package com.player2.playerengine.agentic.resume;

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
        continuationIsReplacedClosedBeforeJournalAndTerminalOutboxStaysPending();
        busyReconciliationCannotStrandClosedBudgetJournal();
        deadlineCrossingStillJournalsAlreadyConsumedTicks();
        exhaustedActiveTickBudgetNeverAllowsAnotherPhysicalTick();
        reopenFailureTerminalizesAfterOneDurableDebit();
        completingJournalCleanupRetriesExactlyOnce();
        duplicateCashInIsSerializedAndResumesSameFrozenOperation();
        recoveryOverlayRetryAndCursorPersistOnTheSameTicket();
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
            ChainResumeCoordinator.Result terminal = await(runtime.cancelAsync(
                    initial.operationId(), "runner_shutdown", CREATED_MS + 3L));
            require(terminal.committed() && terminal.ticket().state() == ChainTicketState.CANCELLED
                            && terminal.ticket().completion().outbox().truth() != null,
                    "durable terminal truth did not unblock the exact terminal CAS");
            require(callbacks.get() == 1,
                    "terminal retry did not preserve exact-once callback ownership");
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

    private enum TickMode { PAUSE, CONTINUE, SUCCEED, FAIL, SPEND_TWENTY }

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
        private SchematicBuildTruth capturedTerminalTruth;
        private String forcedInstallFailure;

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

        @Override public TickResult tick(PreparedTask task) {
            tickCount++;
            events.add("tick_" + tickCount);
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
                    Math.max(0L, task.checkpoint().remainingActiveTickBudget() - 1L),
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
                return new TickResult(TickStatus.TERMINAL_FAILED, task.operationId(), task.stepId(),
                        task.attemptId(), boundary, null, 1L, List.of(), List.of(),
                        "physical_failure");
            }
            PreparedTask next = prepared(task.operationId(), task.executionId(),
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
            return new HandoffCapture(Status.OK,
                    new ChainTicket.CheckpointGroup(source.originalResumeCursor(),
                            source.originalResumeStepId(), source.lastStableBoundary(), task.checkpoint(),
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

        private void arm() {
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
