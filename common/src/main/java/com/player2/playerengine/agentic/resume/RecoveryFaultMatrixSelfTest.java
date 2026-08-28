package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.ClaimMutationSink.WriteResult;
import com.player2.playerengine.agentic.resume.ClaimMutationSink.WriteStatus;
import com.player2.playerengine.agentic.resume.minecraft.FarmMutationFaultBoundary;
import com.player2.playerengine.agentic.resume.minecraft.GatherRecoveryPilotBoundary;
import com.player2.playerengine.agentic.resume.minecraft.RecoverableTaskInterruptSource;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.farming.SetupFarmTask;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic crash-window matrix for every stable {@link RecoveryFaultInjector.Hook}.
 *
 * <p>Every injection below is reached through the production component that owns the boundary. The
 * recording injector is intentionally incapable of being called by a test directly: the final enum
 * equality assertion therefore makes an added or accidentally unwired hook a hard self-test failure.
 */
public final class RecoveryFaultMatrixSelfTest {
    private static final long CREATED_MS = 1_700_000_000_000L;
    private static final long DEADLINE_MS = CREATED_MS + 120_000L;
    private static final String ZERO_HASH = "0".repeat(64);
    private static final ResourceKey OAK = ResourceKey.simple("minecraft:item", "minecraft:oak_log");
    private static final CustodyContract CONSUMED = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED, false);
    private static final CustodyIdentity INVENTORY = CustodyIdentity.of(CONSUMED, "owner_inventory");

    private RecoveryFaultMatrixSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        EnumSet<RecoveryFaultInjector.Hook> covered = EnumSet.noneOf(RecoveryFaultInjector.Hook.class);

        ticketJournalBoundaries(covered);
        ticketAcknowledgementBoundaries(covered);
        callbackCasBoundaries(covered);
        leaseBoundaries(covered);
        liveOwnerBoundaries(covered);
        mutationGateBoundaries(covered);
        inventoryBoundaries(covered);
        historyReceiptBoundaries(covered);
        terminalClaimCasBoundaries(covered);
        outboxAcknowledgementBoundaries(covered);
        gatherRecoveryBoundary(covered);
        farmMutationBoundaries(covered);
        coordinatorRuntimeBoundaries(covered);

        EnumSet<RecoveryFaultInjector.Hook> missing = EnumSet.allOf(RecoveryFaultInjector.Hook.class);
        missing.removeAll(covered);
        require(missing.isEmpty(), "fault matrix is missing owning-component coverage for " + missing);
    }

    private static void ticketJournalBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered)
            throws Exception {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE,
                RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC,
                RecoveryFaultInjector.Hook.AFTER_TICKET_REPLACE)) {
            Path root = tempDirectory("ticket-journal-" + hook.name().toLowerCase());
            RecordingOneShot faults = new RecordingOneShot(hook);
            ChainTicket first = ticket(ChainTicketState.PLAN_ACCEPTING, "journal-first-" + hook);
            ChainTicket second = ticket(ChainTicketState.PLAN_ACCEPTING, "journal-second-" + hook);
            try (ChainTicketStore store = store(root, faults, "journal")) {
                TicketMutationResult failed = await(store.createAsync(
                        first, new OperationMutationGate(first.operationId())));
                equal(TicketMutationResult.Status.WRITE_FAILED, failed.status(),
                        hook + " must fail closed before publication");
                require(store.get(first.operationId()).isEmpty(),
                        hook + " published an ambiguous candidate");
                assertControlledToken(failed.reasonToken(), hook + " result reason");

                boolean firstShardExists = Files.exists(store.ticketFile(first.operationId()));
                equal(hook == RecoveryFaultInjector.Hook.AFTER_TICKET_REPLACE, firstShardExists,
                        hook + " left the wrong durable shard disposition");

                TicketMutationResult retryOnIndependentOperation = await(store.createAsync(
                        second, new OperationMutationGate(second.operationId())));
                require(retryOnIndependentOperation.committed(),
                        hook + " was not one-shot for the next eligible journal write");
                faults.awaitTargetCount(2);
                faults.assertOneShotAttempts(first.recordNonce(), second.recordNonce());
                require(store.get(second.operationId()).filter(second::equals).isPresent(),
                        hook + " retry did not publish exactly its candidate");
                assertNoExceptionText(root);
            } finally {
                deleteTree(root);
            }
            covered.add(hook);
        }
    }

    private static void ticketAcknowledgementBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered)
            throws Exception {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_TICKET_ACK,
                RecoveryFaultInjector.Hook.AFTER_TICKET_ACK)) {
            RecordingOneShot faults = new RecordingOneShot(hook);
            AtomicInteger ioCalls = new AtomicInteger();
            AtomicInteger acknowledgementCalls = new AtomicInteger();
            UUID firstAttempt = id("ticket-ack-first-" + hook);
            UUID secondAttempt = id("ticket-ack-second-" + hook);
            try (TicketWriteBarrier barrier = new TicketWriteBarrier(Runnable::run, faults, "fault-matrix")) {
                String first = await(barrier.submit(submission(
                        id("ticket-ack-first-operation-" + hook), firstAttempt,
                        ioCalls, acknowledgementCalls)));
                if (hook == RecoveryFaultInjector.Hook.BEFORE_TICKET_ACK) {
                    equal("write_failed", first, "BEFORE_TICKET_ACK did not fail closed");
                    equal(0, acknowledgementCalls.get(),
                            "BEFORE_TICKET_ACK published an acknowledgement");
                } else {
                    equal("acknowledged", first,
                            "AFTER_TICKET_ACK changed an already-published result");
                    equal(1, acknowledgementCalls.get(),
                            "AFTER_TICKET_ACK duplicated acknowledgement publication");
                }

                String second = await(barrier.submit(submission(
                        id("ticket-ack-second-operation-" + hook), secondAttempt,
                        ioCalls, acknowledgementCalls)));
                equal("acknowledged", second, hook + " did not disarm after one injection");
                faults.awaitTargetCount(2);
                faults.assertOneShotAttempts(firstAttempt, secondAttempt);
                equal(2, ioCalls.get(), hook + " repeated or skipped an I/O attempt");
                equal(hook == RecoveryFaultInjector.Hook.BEFORE_TICKET_ACK ? 1 : 2,
                        acknowledgementCalls.get(), hook + " acknowledgement count mismatch");
                require(!barrier.isPending(id("ticket-ack-first-operation-" + hook))
                                && !barrier.isPending(id("ticket-ack-second-operation-" + hook)),
                        hook + " retained a pending barrier entry");
            }
            covered.add(hook);
        }
    }

    private static TicketWriteBarrier.Submission<String, String> submission(
            UUID operationId,
            UUID attemptId,
            AtomicInteger ioCalls,
            AtomicInteger acknowledgementCalls
    ) {
        return new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                null,
                () -> {
                    ioCalls.incrementAndGet();
                    return "written";
                },
                ignored -> {
                    acknowledgementCalls.incrementAndGet();
                    return "acknowledged";
                },
                () -> "busy",
                () -> "queue_full",
                () -> "timeout",
                () -> "write_failed",
                () -> "closed");
    }

    private static void callbackCasBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_CALLBACK_CAS,
                RecoveryFaultInjector.Hook.AFTER_CALLBACK_CAS)) {
            RecordingOneShot faults = new RecordingOneShot(hook);
            CompletionOwnerRegistry registry = new CompletionOwnerRegistry(faults);
            UUID ownerKey = id("callback-owner-" + hook);
            UUID attempt = id("callback-attempt-" + hook);
            AtomicInteger callbacks = new AtomicInteger();
            require(registry.registerInactive(ownerKey, ignored -> callbacks.incrementAndGet()),
                    hook + " callback fixture did not register");

            equal(CompletionOwnerRegistry.CasResult.FAULTED,
                    registry.compareAndSet(ownerKey,
                            CompletionOwnerRegistry.OwnerState.INACTIVE,
                            CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                            attempt),
                    hook + " did not roll back the owner CAS");
            equal(CompletionOwnerRegistry.OwnerState.INACTIVE, registry.state(ownerKey),
                    hook + " exposed a partial owner mutation");

            equal(CompletionOwnerRegistry.CasResult.CHANGED,
                    registry.compareAndSet(ownerKey,
                            CompletionOwnerRegistry.OwnerState.INACTIVE,
                            CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                            attempt),
                    hook + " retry did not acquire callback ownership");
            faults.assertOneShotAttempts(attempt, attempt);

            ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                    ChainTicketState.SUCCEEDED, "matrix_complete", CREATED_MS + 1L);
            equal(CompletionOwnerRegistry.FireResult.FIRED,
                    registry.fire(ownerKey, CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                            outcome, attempt),
                    hook + " did not fire after the retry-safe CAS");
            equal(CompletionOwnerRegistry.FireResult.ALREADY_FIRED,
                    registry.fire(ownerKey, CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                            outcome, attempt),
                    hook + " accepted duplicate callback delivery");
            equal(1, callbacks.get(), hook + " delivered the callback more than once");
            equal(1, registry.fireCount(ownerKey), hook + " recorded duplicate callback mutation");
            covered.add(hook);
        }
    }

    private static void leaseBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) throws Exception {
        leaseAcquireBoundary(RecoveryFaultInjector.Hook.BEFORE_LEASE_ACQUIRE, covered);
        leaseAcquireBoundary(RecoveryFaultInjector.Hook.AFTER_LEASE_ACQUIRE, covered);
        leaseReleaseBoundary(RecoveryFaultInjector.Hook.BEFORE_LEASE_RELEASE, covered);
        leaseReleaseBoundary(RecoveryFaultInjector.Hook.AFTER_LEASE_RELEASE, covered);
    }

    private static void leaseAcquireBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        Path root = tempDirectory("lease-acquire-" + hook.name().toLowerCase());
        RecordingOneShot faults = new RecordingOneShot(hook);
        OperationExecutionRegistry owners = new OperationExecutionRegistry(faults);
        TicketLeaseService leases = new TicketLeaseService(owners, faults);
        try (ChainTicketStore store = store(root, faults, "lease-acquire")) {
            ChainTicket first = createTicket(store, ChainTicketState.PENDING_CASH_IN,
                    "lease-acquire-first-" + hook);
            ChainTicketStore.ExpectedVersion firstExpected = ChainTicketStore.ExpectedVersion.of(first);
            OperationMutationGate firstGate = new OperationMutationGate(first.operationId());
            TicketMutationResult firstResult = await(leases.acquireCashInAsync(
                    store, first.operationId(), firstExpected, id("lease-coordinator-" + hook),
                    CREATED_MS + 1L, 5_000L, firstGate));

            if (hook == RecoveryFaultInjector.Hook.BEFORE_LEASE_ACQUIRE) {
                equal(TicketMutationResult.Status.LEASE_NOT_ELIGIBLE, firstResult.status(),
                        "BEFORE_LEASE_ACQUIRE did not reject safely");
                equal(ChainTicketState.PENDING_CASH_IN,
                        store.get(first.operationId()).orElseThrow().state(),
                        "BEFORE_LEASE_ACQUIRE changed durable state");
                assertControlledToken(firstResult.reasonToken(), hook + " reason");
                firstResult = await(leases.acquireCashInAsync(
                        store, first.operationId(), firstExpected, id("lease-coordinator-" + hook),
                        CREATED_MS + 1L, 5_000L, firstGate));
                require(firstResult.committed(), "BEFORE_LEASE_ACQUIRE retry did not commit");
                faults.assertOneShotAttempts(first.recordNonce(), first.recordNonce());
            } else {
                require(firstResult.committed(), "AFTER_LEASE_ACQUIRE lost a durable lease");
                equal(firstResult.publishedTicket().recordNonce(), faults.firstTargetAttempt(),
                        "AFTER_LEASE_ACQUIRE used the wrong durable nonce");

                ChainTicket second = createTicket(store, ChainTicketState.PENDING_CASH_IN,
                        "lease-acquire-second-" + hook);
                TicketMutationResult secondResult = await(leases.acquireCashInAsync(
                        store, second.operationId(), ChainTicketStore.ExpectedVersion.of(second),
                        id("lease-coordinator-second-" + hook), CREATED_MS + 1L, 5_000L,
                        new OperationMutationGate(second.operationId())));
                require(secondResult.committed(), "AFTER_LEASE_ACQUIRE was not one-shot");
                faults.awaitTargetCount(2);
                faults.assertOneShotAttempts(
                        firstResult.publishedTicket().recordNonce(),
                        secondResult.publishedTicket().recordNonce());
            }
            assertNoExceptionText(root);
        } finally {
            deleteTree(root);
        }
        covered.add(hook);
    }

    private static void leaseReleaseBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        Path root = tempDirectory("lease-release-" + hook.name().toLowerCase());
        RecordingOneShot faults = new RecordingOneShot(hook);
        OperationExecutionRegistry owners = new OperationExecutionRegistry(faults);
        TicketLeaseService leases = new TicketLeaseService(owners, faults);
        try (ChainTicketStore store = store(root, faults, "lease-release")) {
            ChainTicket leased = acquireLease(store, leases, "lease-release-first-" + hook);
            UUID coordinator = leased.ownership().leaseOwner();
            ChainTicketStore.ExpectedVersion expected = ChainTicketStore.ExpectedVersion.of(leased);
            OperationMutationGate gate = new OperationMutationGate(leased.operationId());
            TicketMutationResult result = await(leases.releaseAsync(
                    store, leased.operationId(), expected, coordinator, CREATED_MS + 2L, gate));

            if (hook == RecoveryFaultInjector.Hook.BEFORE_LEASE_RELEASE) {
                equal(TicketMutationResult.Status.LEASE_NOT_ELIGIBLE, result.status(),
                        "BEFORE_LEASE_RELEASE did not reject safely");
                equal(coordinator, store.get(leased.operationId()).orElseThrow().ownership().leaseOwner(),
                        "BEFORE_LEASE_RELEASE dropped the durable lease");
                assertControlledToken(result.reasonToken(), hook + " reason");
                TicketMutationResult retry = await(leases.releaseAsync(
                        store, leased.operationId(), expected, coordinator, CREATED_MS + 2L, gate));
                require(retry.committed() && retry.publishedTicket().ownership().leaseOwner() == null,
                        "BEFORE_LEASE_RELEASE retry did not release");
                faults.assertOneShotAttempts(leased.recordNonce(), leased.recordNonce());
            } else {
                require(result.committed() && result.publishedTicket().ownership().leaseOwner() == null,
                        "AFTER_LEASE_RELEASE lost the durable release");
                equal(result.publishedTicket().recordNonce(), faults.firstTargetAttempt(),
                        "AFTER_LEASE_RELEASE used the wrong durable nonce");

                ChainTicket secondLeased = acquireLease(store, leases, "lease-release-second-" + hook);
                TicketMutationResult second = await(leases.releaseAsync(
                        store, secondLeased.operationId(), ChainTicketStore.ExpectedVersion.of(secondLeased),
                        secondLeased.ownership().leaseOwner(), CREATED_MS + 2L,
                        new OperationMutationGate(secondLeased.operationId())));
                require(second.committed(), "AFTER_LEASE_RELEASE was not one-shot");
                faults.awaitTargetCount(2);
                faults.assertOneShotAttempts(
                        result.publishedTicket().recordNonce(), second.publishedTicket().recordNonce());
            }
            assertNoExceptionText(root);
        } finally {
            deleteTree(root);
        }
        covered.add(hook);
    }

    private static ChainTicket acquireLease(
            ChainTicketStore store,
            TicketLeaseService leases,
            String label
    ) throws Exception {
        ChainTicket pending = createTicket(store, ChainTicketState.PENDING_CASH_IN, label);
        TicketMutationResult acquired = await(leases.acquireCashInAsync(
                store, pending.operationId(), ChainTicketStore.ExpectedVersion.of(pending),
                id(label + "-coordinator"), CREATED_MS + 1L, 5_000L,
                new OperationMutationGate(pending.operationId())));
        require(acquired.committed(), "lease fixture acquisition failed for " + label);
        return acquired.publishedTicket();
    }

    private static void liveOwnerBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_LIVE_OWNER_ACQUIRE,
                RecoveryFaultInjector.Hook.AFTER_LIVE_OWNER_ACQUIRE)) {
            RecordingOneShot faults = new RecordingOneShot(hook);
            OperationExecutionRegistry registry = new OperationExecutionRegistry(faults);
            UUID operation = id("live-acquire-operation-" + hook);
            UUID execution = id("live-acquire-execution-" + hook);
            UUID attempt = id("live-acquire-attempt-" + hook);

            OperationExecutionRegistry.AcquireResult failed = registry.acquire(operation, execution, attempt);
            equal(OperationExecutionRegistry.AcquireStatus.FAULTED, failed.status(),
                    hook + " did not roll back acquisition");
            require(registry.owner(operation).isEmpty(), hook + " left a partial live owner");
            OperationExecutionRegistry.AcquireResult retry = registry.acquire(operation, execution, attempt);
            equal(OperationExecutionRegistry.AcquireStatus.ACQUIRED, retry.status(),
                    hook + " retry did not acquire");
            faults.assertOneShotAttempts(attempt, attempt);
            equal(retry.owner(), registry.owner(operation).orElseThrow(),
                    hook + " published more than one owner");
            covered.add(hook);
        }

        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_LIVE_OWNER_RELEASE,
                RecoveryFaultInjector.Hook.AFTER_LIVE_OWNER_RELEASE)) {
            RecordingOneShot faults = new RecordingOneShot(hook);
            OperationExecutionRegistry registry = new OperationExecutionRegistry(faults);
            UUID operation = id("live-release-operation-" + hook);
            UUID execution = id("live-release-execution-" + hook);
            UUID attempt = id("live-release-attempt-" + hook);
            OperationExecutionRegistry.LiveOwner owner = registry.acquire(operation, execution, attempt).owner();
            require(owner != null, hook + " live-owner fixture acquisition failed");

            equal(OperationExecutionRegistry.ReleaseResult.FAULTED,
                    registry.release(operation, owner.ownerToken(), attempt),
                    hook + " did not roll back release");
            equal(owner, registry.owner(operation).orElseThrow(),
                    hook + " lost the owner during a faulted release");
            equal(OperationExecutionRegistry.ReleaseResult.RELEASED,
                    registry.release(operation, owner.ownerToken(), attempt),
                    hook + " retry did not release");
            faults.assertOneShotAttempts(attempt, attempt);
            require(registry.owner(operation).isEmpty(), hook + " retained a released owner");
            covered.add(hook);
        }
    }

    private static void coordinatorRuntimeBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered)
            throws Exception {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_GATED_ROOT_INSTALL,
                RecoveryFaultInjector.Hook.AFTER_GATED_ROOT_INSTALL)) {
            gatedRootInstallBoundary(hook, covered);
        }
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_GATED_ROOT_DETACH,
                RecoveryFaultInjector.Hook.AFTER_GATED_ROOT_DETACH)) {
            gatedRootDetachBoundary(hook, covered);
        }
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_REACTION_INSTALL,
                RecoveryFaultInjector.Hook.AFTER_REACTION_INSTALL)) {
            reactionInstallBoundary(hook, covered);
        }
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_REACTION_TERMINAL,
                RecoveryFaultInjector.Hook.AFTER_REACTION_TERMINAL)) {
            reactionTerminalBoundary(hook, covered);
        }
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_RECOVERED_TASK_INSTALL,
                RecoveryFaultInjector.Hook.AFTER_RECOVERED_TASK_INSTALL)) {
            recoveredTaskInstallBoundary(hook, covered);
        }
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_STEP_ACTIVATION_INSTALL,
                RecoveryFaultInjector.Hook.AFTER_STEP_ACTIVATION_INSTALL)) {
            stepActivationInstallBoundary(hook, covered);
        }
    }

    private static void gatedRootInstallBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("root-install-" + hook, hook)) {
            ChainTicket first = runtimeTicket("root-install-first-" + hook);
            AtomicInteger firstCallbacks = new AtomicInteger();
            ChainResumeCoordinator.Result failed = await(fixture.runtime.acceptAsync(
                    first, ignored -> firstCallbacks.incrementAndGet(), CREATED_MS + 1L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    hook + " did not durably fail closed: status=" + failed.status()
                            + ", reason=" + failed.reasonToken()
                            + ", state=" + (failed.ticket() == null ? null : failed.ticket().state()));
            equal(1, firstCallbacks.get(), hook + " did not resolve the first callback once");
            require(!fixture.port.activeRoots.contains(first.operationId()),
                    hook + " leaked the failed root");
            assertTerminalNoException(failed.ticket(), hook);

            ChainTicket second = runtimeTicket("root-install-second-" + hook);
            AtomicInteger secondCallbacks = new AtomicInteger();
            ChainResumeCoordinator.Result accepted = await(fixture.runtime.acceptAsync(
                    second, ignored -> secondCallbacks.incrementAndGet(), CREATED_MS + 2L));
            require(accepted.committed() && accepted.ticket().state() == ChainTicketState.RUNNING,
                    hook + " was not one-shot for a second root");
            fixture.faults.assertOneShotAttempts(
                    first.checkpoint().current().attemptId(), second.checkpoint().current().attemptId());
            equal(Set.of(second.operationId()), fixture.port.activeRoots,
                    hook + " published duplicate active roots");
            equal(0, secondCallbacks.get(), hook + " resolved a live operation early");

            ChainResumeCoordinator.Result cancelled = await(fixture.runtime.cancelAsync(
                    second.operationId(), "matrix_complete", CREATED_MS + 3L));
            require(cancelled.committed() && secondCallbacks.get() == 1,
                    hook + " cleanup did not resolve the second callback once");
            require(fixture.port.activeRoots.isEmpty(), hook + " retained a root after cleanup");
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void gatedRootDetachBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("root-detach-" + hook, hook)) {
            ChainTicket ticket = runtimeTicket("root-detach-" + hook);
            AtomicInteger callbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    ticket, ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L)).committed(),
                    hook + " acceptance fixture failed");

            ChainResumeCoordinator.Result result = await(fixture.runtime.beginHandoffAsync(
                    ticket.operationId(), "matrix_interrupt", "matrix_reaction", CREATED_MS + 2L));
            require(result.committed() && result.ticket().state() == ChainTicketState.FAILED,
                    hook + " did not terminalize a failed exact-root detach");
            equal(1, callbacks.get(), hook + " terminalized the callback more than once");
            equal(1, fixture.port.rootDetachEffects,
                    hook + " repeated or skipped the physical root detach");
            require(fixture.port.activeRoots.isEmpty(), hook + " leaked an active root");
            equal(0, fixture.port.reactionInstallEffects,
                    hook + " installed a reaction after detach failure");
            UUID attempt = ticket.checkpoint().current().attemptId();
            fixture.faults.assertOneShotAttempts(attempt, attempt);
            assertTerminalNoException(result.ticket(), hook);
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void reactionInstallBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("reaction-install-" + hook, hook)) {
            ChainTicket first = runtimeTicket("reaction-install-first-" + hook);
            AtomicInteger firstCallbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    first, ignored -> firstCallbacks.incrementAndGet(), CREATED_MS + 1L)).committed(),
                    hook + " first acceptance failed");
            ChainResumeCoordinator.Result failed = await(fixture.runtime.beginHandoffAsync(
                    first.operationId(), "matrix_interrupt", "matrix_reaction", CREATED_MS + 2L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    hook + " did not fail the handoff closed");
            equal(1, firstCallbacks.get(), hook + " first callback count mismatch");
            require(!fixture.port.activeReactions.containsKey(first.operationId()),
                    hook + " leaked a live reaction handle");
            if (hook == RecoveryFaultInjector.Hook.BEFORE_REACTION_INSTALL) {
                equal(0, fixture.port.reactionInstallEffects,
                        "BEFORE_REACTION_INSTALL performed the reaction mutation");
            } else {
                equal(1, fixture.port.reactionInstallEffects,
                        "AFTER_REACTION_INSTALL did not perform exactly one install");
                equal(1, fixture.port.reactionTerminalEffects,
                        "AFTER_REACTION_INSTALL did not clean the installed reaction exactly once");
            }
            assertTerminalNoException(failed.ticket(), hook);

            ChainTicket second = runtimeTicket("reaction-install-second-" + hook);
            AtomicInteger secondCallbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    second, ignored -> secondCallbacks.incrementAndGet(), CREATED_MS + 3L)).committed(),
                    hook + " second acceptance failed");
            ChainResumeCoordinator.Result installed = await(fixture.runtime.beginHandoffAsync(
                    second.operationId(), "matrix_interrupt", "matrix_reaction", CREATED_MS + 4L));
            require(installed.committed()
                            && installed.ticket().state() == ChainTicketState.INTERRUPTION_ACTIVE,
                    hook + " was not one-shot for the next reaction");
            fixture.faults.assertOneShotAttempts(
                    first.checkpoint().current().attemptId(), second.checkpoint().current().attemptId());
            equal(Set.of(second.operationId()), fixture.port.activeReactions.keySet(),
                    hook + " produced duplicate reaction ownership");

            require(await(fixture.runtime.reactionCompletedAsync(second.operationId())).committed(),
                    hook + " second reaction did not terminate");
            require(await(fixture.runtime.cancelAsync(
                    second.operationId(), "matrix_complete", CREATED_MS + 5L)).committed(),
                    hook + " second operation cleanup failed");
            equal(1, secondCallbacks.get(), hook + " second callback count mismatch");
            require(fixture.port.activeReactions.isEmpty(), hook + " retained a reaction after cleanup");
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void reactionTerminalBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("reaction-terminal-" + hook, hook)) {
            ChainTicket ticket = runtimeTicket("reaction-terminal-" + hook);
            AtomicInteger callbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    ticket, ignored -> callbacks.incrementAndGet(), CREATED_MS + 1L)).committed(),
                    hook + " acceptance failed");
            require(await(fixture.runtime.beginHandoffAsync(
                    ticket.operationId(), "matrix_interrupt", "matrix_reaction", CREATED_MS + 2L))
                            .committed(), hook + " reaction install failed");

            ChainResumeCoordinator.Result failed = await(
                    fixture.runtime.reactionCompletedAsync(ticket.operationId()));
            require(!failed.committed(), hook + " falsely acknowledged a faulted reaction terminal");
            assertControlledToken(failed.reasonToken(), hook + " result reason");
            equal(ChainTicketState.INTERRUPTION_ACTIVE,
                    fixture.store.get(ticket.operationId()).orElseThrow().state(),
                    hook + " advanced cash-in state before terminal acknowledgement");

            ChainResumeCoordinator.Result retried = await(
                    fixture.runtime.reactionCompletedAsync(ticket.operationId()));
            require(retried.committed() && retried.ticket().state() == ChainTicketState.PENDING_CASH_IN,
                    hook + " retry did not publish PENDING_CASH_IN");
            UUID attempt = ticket.checkpoint().current().attemptId();
            fixture.faults.assertOneShotAttempts(attempt, attempt);
            equal(1, fixture.port.reactionTerminalEffects,
                    hook + " duplicated or skipped the physical terminal mutation");
            require(fixture.port.activeReactions.isEmpty(), hook + " retained a terminal reaction");
            equal(0, callbacks.get(), hook + " transient reaction resolved the callback");

            require(await(fixture.runtime.cancelAsync(
                    ticket.operationId(), "matrix_complete", CREATED_MS + 3L)).committed(),
                    hook + " terminal fixture cleanup failed");
            equal(1, callbacks.get(), hook + " callback did not resolve exactly once at cleanup");
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void recoveredTaskInstallBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("recovered-install-" + hook, hook)) {
            ChainTicket first = runtimeTicket("recovered-install-first-" + hook);
            AtomicInteger firstCallbacks = new AtomicInteger();
            prepareForCashIn(fixture, first, firstCallbacks, CREATED_MS + 1L);
            ChainResumeCoordinator.Result failed = await(
                    fixture.runtime.cashInAsync(first.operationId(), CREATED_MS + 4L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    hook + " did not fail recovered installation closed");
            equal(1, firstCallbacks.get(), hook + " first callback count mismatch");
            require(!fixture.port.activeRoots.contains(first.operationId()),
                    hook + " leaked the failed recovered root");
            UUID firstAttempt = fixture.port.resumeAttempts.get(first.operationId());
            require(firstAttempt != null, hook + " did not prepare the recovered task");
            assertTerminalNoException(failed.ticket(), hook);

            ChainTicket second = runtimeTicket("recovered-install-second-" + hook);
            AtomicInteger secondCallbacks = new AtomicInteger();
            prepareForCashIn(fixture, second, secondCallbacks, CREATED_MS + 5L);
            ChainResumeCoordinator.Result resumed = await(
                    fixture.runtime.cashInAsync(second.operationId(), CREATED_MS + 8L));
            require(resumed.committed() && resumed.ticket().state() == ChainTicketState.RUNNING,
                    hook + " was not one-shot for the next recovered task");
            UUID secondAttempt = fixture.port.resumeAttempts.get(second.operationId());
            fixture.faults.assertOneShotAttempts(firstAttempt, secondAttempt);
            equal(Set.of(second.operationId()), fixture.port.activeRoots,
                    hook + " produced duplicate recovered roots");
            equal(0, secondCallbacks.get(), hook + " resolved a resumed callback early");

            require(await(fixture.runtime.cancelAsync(
                    second.operationId(), "matrix_complete", CREATED_MS + 9L)).committed(),
                    hook + " resumed operation cleanup failed");
            equal(1, secondCallbacks.get(), hook + " resumed callback count mismatch");
            require(fixture.port.activeRoots.isEmpty(), hook + " retained a recovered root");
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void stepActivationInstallBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        try (RuntimeFixture fixture = new RuntimeFixture("step-activation-" + hook, hook)) {
            ChainTicket first = runtimeTicket("step-activation-first-" + hook);
            AtomicInteger firstCallbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    first, ignored -> firstCallbacks.incrementAndGet(), CREATED_MS + 1L)).committed(),
                    hook + " first acceptance failed");
            UUID firstNextAttempt = id("step-activation-first-next-" + hook);
            fixture.port.completeStepOnNextTick(first.operationId(), firstNextAttempt);
            ChainResumeCoordinator.Result failed = await(
                    fixture.runtime.tickAsync(first.operationId(), CREATED_MS + 2L));
            require(failed.committed() && failed.ticket().state() == ChainTicketState.FAILED,
                    hook + " did not terminalize the interrupted activation install");
            equal(1, firstCallbacks.get(), hook + " resolved the first callback more than once");
            require(!fixture.port.activeRoots.contains(first.operationId())
                            && !fixture.port.activeStepActivations.containsKey(first.operationId()),
                    hook + " leaked a failed root or step activation");
            equal(hook == RecoveryFaultInjector.Hook.BEFORE_STEP_ACTIVATION_INSTALL ? 0 : 1,
                    fixture.port.stepActivationInstallEffects,
                    hook + " performed the wrong number of first activation installs");
            equal(hook == RecoveryFaultInjector.Hook.BEFORE_STEP_ACTIVATION_INSTALL ? 0 : 1,
                    fixture.port.stepActivationClearEffects,
                    hook + " did not clean an installed activation exactly once");
            assertTerminalNoException(failed.ticket(), hook);

            ChainTicket second = runtimeTicket("step-activation-second-" + hook);
            AtomicInteger secondCallbacks = new AtomicInteger();
            require(await(fixture.runtime.acceptAsync(
                    second, ignored -> secondCallbacks.incrementAndGet(), CREATED_MS + 3L)).committed(),
                    hook + " second acceptance failed");
            UUID secondNextAttempt = id("step-activation-second-next-" + hook);
            fixture.port.completeStepOnNextTick(second.operationId(), secondNextAttempt);
            ChainResumeCoordinator.Result advanced = await(
                    fixture.runtime.tickAsync(second.operationId(), CREATED_MS + 4L));
            require(advanced.committed() && advanced.ticket().state() == ChainTicketState.RUNNING,
                    hook + " was not one-shot for the next step activation");
            fixture.faults.assertOneShotAttempts(firstNextAttempt, secondNextAttempt);
            equal(hook == RecoveryFaultInjector.Hook.BEFORE_STEP_ACTIVATION_INSTALL ? 1 : 2,
                    fixture.port.stepActivationInstallEffects,
                    hook + " duplicated or skipped a physical activation install");
            equal(Map.of(second.operationId(), secondNextAttempt),
                    fixture.port.activeStepActivations,
                    hook + " published duplicate or stale step activations");
            equal(Set.of(second.operationId()), fixture.port.activeRoots,
                    hook + " published duplicate or stale gated roots");
            equal(0, secondCallbacks.get(), hook + " resolved a live second operation early");

            require(await(fixture.runtime.cancelAsync(
                    second.operationId(), "matrix_complete", CREATED_MS + 5L)).committed(),
                    hook + " second operation cleanup failed");
            equal(1, secondCallbacks.get(), hook + " did not resolve the second callback once");
            require(fixture.port.activeRoots.isEmpty()
                            && fixture.port.activeStepActivations.isEmpty(),
                    hook + " retained live state after cleanup");
            fixture.assertNoExceptionText();
        }
        covered.add(hook);
    }

    private static void prepareForCashIn(
            RuntimeFixture fixture,
            ChainTicket ticket,
            AtomicInteger callbacks,
            long now
    ) throws Exception {
        require(await(fixture.runtime.acceptAsync(
                ticket, ignored -> callbacks.incrementAndGet(), now)).committed(),
                "cash-in fixture acceptance failed");
        require(await(fixture.runtime.beginHandoffAsync(
                ticket.operationId(), "matrix_interrupt", "matrix_reaction", now + 1L)).committed(),
                "cash-in fixture handoff failed");
        ChainResumeCoordinator.Result terminal = await(
                fixture.runtime.reactionCompletedAsync(ticket.operationId()));
        require(terminal.committed() && terminal.ticket().state() == ChainTicketState.PENDING_CASH_IN,
                "cash-in fixture reaction did not terminate");
    }

    private static void mutationGateBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN,
                RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN)) {
            RecordingOneShot faults = new RecordingOneShot(hook);
            UUID operation = id("mutation-gate-operation-" + hook);
            UUID attempt = id("mutation-gate-attempt-" + hook);
            UUID leaseNonce = id("mutation-gate-lease-" + hook);
            UUID ownerToken = id("mutation-gate-owner-" + hook);
            OperationMutationGate gate = new OperationMutationGate(operation);
            OperationMutationGate.GateToken token = gate.close();
            OperationMutationGate.OpenPermit permit = new OperationMutationGate.OpenPermit(
                    operation, ChainTicketState.RUNNING, 1L,
                    id("mutation-gate-coordinator-" + hook), leaseNonce, ownerToken, attempt, true);

            require(!gate.tryOpen(token, permit, faults), hook + " did not fail the gate closed");
            require(gate.isClosed() && !gate.authorizes(leaseNonce, ownerToken, attempt),
                    hook + " exposed mutation authority after a fault");
            require(gate.tryOpen(token, permit, faults), hook + " retry did not open the gate");
            require(!gate.isClosed() && gate.authorizes(leaseNonce, ownerToken, attempt),
                    hook + " opened with the wrong authority");
            faults.assertOneShotAttempts(attempt, attempt);
            covered.add(hook);
        }
    }

    private static void inventoryBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) {
        debitBoundary(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT, covered);
        debitBoundary(RecoveryFaultInjector.Hook.AFTER_INVENTORY_DEBIT, covered);
        creditBoundary(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT, covered);
        creditBoundary(RecoveryFaultInjector.Hook.AFTER_INVENTORY_CREDIT, covered);
    }

    private static void debitBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) {
        RecordingOneShot faults = new RecordingOneShot(hook);
        AtomicInteger physicalMutations = new AtomicInteger();

        UUID firstAttempt = id("debit-first-attempt-" + hook);
        DebitFixture first = debitFixture("debit-first-" + hook, firstAttempt, faults, physicalMutations);
        DebitResult faulted = first.service.beginConsumeAgainstClaim(
                first.service.operationId(), "consumer", firstAttempt, first.claim.claimId(), 3L)
                .poll().result();
        require(faulted != null, hook + " debit operation did not terminate deterministically");
        assertControlledToken(faulted.reasonToken(), hook + " debit reason");
        equal(EffectIntent.State.PREPARED, faulted.intent().state(),
                hook + " did not retain the durable PREPARED receipt");

        if (hook == RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT) {
            equal(DebitResult.Status.MUTATION_REJECTED, faulted.status(),
                    "BEFORE_INVENTORY_DEBIT did not reject before mutation");
            equal(0, physicalMutations.get(),
                    "BEFORE_INVENTORY_DEBIT executed the physical debit");
            DebitResult reconciled = first.service.reconcileDecodedIntent(
                    faulted.intent(), ignored -> new EffectIntentReconciler.Decision(
                            EffectIntentReconciler.Outcome.NOT_APPLIED, List.of(),
                            "live_inventory_unchanged"));
            equal(DebitResult.Status.NO_EFFECT_RECONCILED, reconciled.status(),
                    "BEFORE_INVENTORY_DEBIT was not retry-safe after live reconciliation");
        } else {
            equal(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, faulted.status(),
                    "AFTER_INVENTORY_DEBIT lost the applied-but-unreconciled state");
            equal(1, physicalMutations.get(),
                    "AFTER_INVENTORY_DEBIT did not follow exactly one physical debit");
            DebitResult reconciled = first.service.reconcileDecodedIntent(
                    faulted.intent(), ignored -> new EffectIntentReconciler.Decision(
                            EffectIntentReconciler.Outcome.APPLIED,
                            List.of(new ClaimAllocation.ResourceAmount(OAK, 3L)),
                            "live_debit_verified"));
            equal(DebitResult.Status.SUCCESS, reconciled.status(),
                    "AFTER_INVENTORY_DEBIT did not reconcile the single applied debit");
            equal(DesiredClaim.DurableLifecycle.CONSUMED,
                    first.service.desiredClaims().get(0).lifecycle(),
                    "AFTER_INVENTORY_DEBIT did not settle its claim once");
        }

        UUID secondAttempt = id("debit-second-attempt-" + hook);
        DebitFixture second = debitFixture("debit-second-" + hook, secondAttempt, faults, physicalMutations);
        DebitResult retried = second.service.beginConsumeAgainstClaim(
                second.service.operationId(), "consumer", secondAttempt, second.claim.claimId(), 3L)
                .poll().result();
        equal(DebitResult.Status.SUCCESS, retried.status(),
                hook + " was not one-shot for the next eligible debit");
        equal(hook == RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT ? 1 : 2,
                physicalMutations.get(), hook + " duplicated a physical debit");
        faults.assertOneShotAttempts(firstAttempt, secondAttempt);
        assertNoExceptionString(first.sink.intents.values());
        assertNoExceptionString(second.sink.intents.values());
        covered.add(hook);
    }

    private static void creditBoundary(
            RecoveryFaultInjector.Hook hook,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) {
        RecordingOneShot faults = new RecordingOneShot(hook);
        AtomicInteger physicalMutations = new AtomicInteger();

        UUID firstAttempt = id("credit-first-attempt-" + hook);
        CreditFixture first = creditFixture("credit-first-" + hook, firstAttempt);
        ClaimBackedReservationService.CreditResult faulted = first.service.beginCredit(
                first.intent,
                ignored -> {
                    physicalMutations.incrementAndGet();
                    return ClaimBackedReservationService.CreditMutationResult.applied("inventory_credit");
                },
                faults).poll().result();
        require(faulted != null, hook + " credit operation did not terminate deterministically");
        assertControlledToken(faulted.reasonToken(), hook + " credit reason");

        if (hook == RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT) {
            equal(ClaimBackedReservationService.CreditStatus.MUTATION_REJECTED, faulted.status(),
                    "BEFORE_INVENTORY_CREDIT did not reject before insertion");
            equal(0, physicalMutations.get(),
                    "BEFORE_INVENTORY_CREDIT executed the physical credit");
            equal(CreditIntent.State.PREPARED,
                    first.sink.creditIntents.get(first.intent.intentId()).state(),
                    "BEFORE_INVENTORY_CREDIT did not retain PREPARED");
            ClaimBackedReservationService.CreditResult reconciled = first.service.beginReconcileCredit(
                    first.intent,
                    ignored -> new ClaimBackedReservationService.CreditMutationResult(
                            ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                            "live_credit_unchanged"),
                    RecoveryFaultInjector.NONE).poll().result();
            equal(ClaimBackedReservationService.CreditStatus.NO_EFFECT_RECONCILED,
                    reconciled.status(),
                    "BEFORE_INVENTORY_CREDIT was not retry-safe after reconciliation");
        } else {
            equal(ClaimBackedReservationService.CreditStatus.APPLIED_PENDING_RECONCILIATION,
                    faulted.status(),
                    "AFTER_INVENTORY_CREDIT lost applied-but-unreceipted state");
            equal(1, physicalMutations.get(),
                    "AFTER_INVENTORY_CREDIT did not follow exactly one physical insertion");
            equal(CreditIntent.State.PREPARED,
                    first.sink.creditIntents.get(first.intent.intentId()).state(),
                    "AFTER_INVENTORY_CREDIT falsely persisted APPLIED before reconciliation");
            ClaimBackedReservationService.CreditResult reconciled = first.service.beginReconcileCredit(
                    first.intent,
                    ignored -> ClaimBackedReservationService.CreditMutationResult.applied(
                            "live_credit_verified"),
                    RecoveryFaultInjector.NONE).poll().result();
            equal(ClaimBackedReservationService.CreditStatus.SUCCESS, reconciled.status(),
                    "AFTER_INVENTORY_CREDIT did not reconcile the single insertion");
            equal(CreditIntent.State.RECONCILED,
                    first.sink.creditIntents.get(first.intent.intentId()).state(),
                    "AFTER_INVENTORY_CREDIT did not settle its receipt once");
        }

        UUID secondAttempt = id("credit-second-attempt-" + hook);
        CreditFixture second = creditFixture("credit-second-" + hook, secondAttempt);
        ClaimBackedReservationService.CreditResult retried = second.service.beginCredit(
                second.intent,
                ignored -> {
                    physicalMutations.incrementAndGet();
                    return ClaimBackedReservationService.CreditMutationResult.applied("inventory_credit");
                },
                faults).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, retried.status(),
                hook + " was not one-shot for the next eligible credit");
        equal(hook == RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT ? 1 : 2,
                physicalMutations.get(), hook + " duplicated a physical credit");
        faults.assertOneShotAttempts(firstAttempt, secondAttempt);
        assertNoExceptionString(first.sink.creditIntents.values());
        assertNoExceptionString(second.sink.creditIntents.values());
        covered.add(hook);
    }

    private static void historyReceiptBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered)
            throws Exception {
        String feedback = RecoveryFeedbackReceiptLedger.controlledModelText("succeeded");
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_HISTORY_RECEIPT_APPEND,
                RecoveryFaultInjector.Hook.AFTER_HISTORY_RECEIPT_APPEND)) {
            Path root = tempDirectory("history-" + hook.name().toLowerCase());
            Path historyFile = root.resolve("conversation.jsonl");
            RecordingOneShot faults = new RecordingOneShot(hook);
            UUID firstReceipt = id("history-first-receipt-" + hook);
            UUID secondReceipt = id("history-second-receipt-" + hook);
            try {
                ConversationHistory history = new ConversationHistory("matrix-system", historyFile);
                equal(ConversationHistory.ReceiptReservationResult.RESERVED,
                        history.reserveRecoveryFeedbackReceipt(firstReceipt, CREATED_MS),
                        hook + " could not reserve the first history receipt");
                ConversationHistory.AppendOnceResult first = history.appendSystemMessageOnce(
                        firstReceipt, feedback, null, faults);
                equal(ConversationHistory.AppendOnceResult.DURABILITY_FAILED, first,
                        hook + " did not expose retryable append ambiguity");

                if (hook == RecoveryFaultInjector.Hook.BEFORE_HISTORY_RECEIPT_APPEND) {
                    require(!history.hasDeliveredRecoveryFeedbackReceipt(firstReceipt),
                            "BEFORE_HISTORY_RECEIPT_APPEND claimed delivery");
                    equal(0L, countContent(history, feedback),
                            "BEFORE_HISTORY_RECEIPT_APPEND published model-visible history");
                    equal(ConversationHistory.AppendOnceResult.APPENDED,
                            history.appendSystemMessageOnce(firstReceipt, feedback, null, faults),
                            "BEFORE_HISTORY_RECEIPT_APPEND retry did not append");
                    equal(1L, countContent(history, feedback),
                            "BEFORE_HISTORY_RECEIPT_APPEND retry duplicated delivery");
                    faults.assertOneShotAttempts(firstReceipt, firstReceipt);
                } else {
                    require(history.hasDeliveredRecoveryFeedbackReceipt(firstReceipt),
                            "AFTER_HISTORY_RECEIPT_APPEND lost the authoritative marker");
                    equal(1L, countContent(history, feedback),
                            "AFTER_HISTORY_RECEIPT_APPEND did not publish exactly once");
                    equal(ConversationHistory.AppendOnceResult.ALREADY_PRESENT,
                            history.appendSystemMessageOnce(firstReceipt, feedback, null, faults),
                            "AFTER_HISTORY_RECEIPT_APPEND retry did not deduplicate");
                    equal(1L, countContent(history, feedback),
                            "AFTER_HISTORY_RECEIPT_APPEND retry duplicated delivery");

                    equal(ConversationHistory.ReceiptReservationResult.RESERVED,
                            history.reserveRecoveryFeedbackReceipt(secondReceipt, CREATED_MS + 1L),
                            hook + " could not reserve the second history receipt");
                    equal(ConversationHistory.AppendOnceResult.APPENDED,
                            history.appendSystemMessageOnce(secondReceipt, feedback, null, faults),
                            "AFTER_HISTORY_RECEIPT_APPEND was not one-shot");
                    equal(2L, countContent(history, feedback),
                            "history receipt matrix lost or duplicated a logical delivery");
                    faults.assertOneShotAttempts(firstReceipt, secondReceipt);
                }

                ConversationHistory reloaded = new ConversationHistory("matrix-system", historyFile);
                require(reloaded.hasDeliveredRecoveryFeedbackReceipt(firstReceipt),
                        hook + " receipt did not survive reload");
                require(reloaded.getListJSON().stream()
                                .noneMatch(message -> message.has("_playerengine_internal")),
                        hook + " leaked receipt metadata into model history");
                assertNoExceptionText(root);
            } finally {
                deleteTree(root);
            }
            covered.add(hook);
        }
    }

    private static void terminalClaimCasBoundaries(
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS,
                RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS)) {
            Path root = tempDirectory("terminal-claims-" + hook.name().toLowerCase());
            RecordingOneShot faults = new RecordingOneShot(hook);
            ChainTicket durableFirst;
            try {
                try (ChainTicketStore store = store(root, faults, "terminal-claims")) {
                    ChainTicket first = createTerminalClaimTicket(
                            store, "terminal-claims-first-" + hook);
                    OperationMutationGate firstGate = new OperationMutationGate(first.operationId());
                    ChainTicket.ClaimGroup expectedClaims = first.claims();
                    ChainTicket.ClaimGroup releasedClaims = releasedClaims(expectedClaims);

                    ChainTicketStore.ExpectedVersion stale = new ChainTicketStore.ExpectedVersion(
                            first.state(), first.recordRevision() + 1L, first.recordNonce());
                    equal(TicketMutationResult.Status.STALE_REVISION,
                            await(store.compareAndSetTerminalClaimsAsync(
                                    first.operationId(), stale, expectedClaims, releasedClaims,
                                    firstGate)).status(),
                            hook + " accepted a stale terminal claim version");
                    require(faults.targetAttempts().isEmpty(),
                            hook + " ran before exact terminal-CAS validation");

                    TicketMutationResult firstResult = await(store.compareAndSetTerminalClaimsAsync(
                            first.operationId(), ChainTicketStore.ExpectedVersion.of(first),
                            expectedClaims, releasedClaims, firstGate));
                    if (hook == RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS) {
                        equal(TicketMutationResult.Status.INVALID_CANDIDATE, firstResult.status(),
                                hook + " did not fail closed before persistence");
                        equal(first, store.get(first.operationId()).orElseThrow(),
                                hook + " changed the published terminal ticket");
                        equal(first, new ChainTicketCodec().decode(
                                        Files.readAllBytes(store.ticketFile(first.operationId()))),
                                hook + " changed the durable terminal ticket");
                        assertControlledToken(firstResult.reasonToken(), hook + " reason");

                        TicketMutationResult retry = await(store.compareAndSetTerminalClaimsAsync(
                                first.operationId(), ChainTicketStore.ExpectedVersion.of(first),
                                expectedClaims, releasedClaims, firstGate));
                        require(retry.committed(), hook + " retry did not commit claim cleanup");
                        durableFirst = retry.publishedTicket();
                        assertTerminalClaimOnlyRevision(first, durableFirst, releasedClaims, hook);
                        faults.awaitTargetCount(2);
                        faults.assertOneShot();
                        List<UUID> attempts = faults.targetAttempts();
                        equal(2, attempts.size(), hook + " observed the wrong call count");
                        equal(durableFirst.recordNonce(), attempts.get(1),
                                hook + " retry used the wrong candidate nonce");
                        require(!attempts.get(0).equals(first.recordNonce())
                                        && !attempts.get(0).equals(attempts.get(1)),
                                hook + " reused a stale or failed candidate nonce");
                    } else {
                        require(firstResult.committed(),
                                hook + " hid an already-durable claim revision");
                        durableFirst = firstResult.publishedTicket();
                        assertTerminalClaimOnlyRevision(first, durableFirst, releasedClaims, hook);
                        equal(durableFirst.recordNonce(), faults.firstTargetAttempt(),
                                hook + " reported the wrong durable candidate nonce");
                    }

                    equal(TicketMutationResult.Status.STALE_REVISION,
                            await(store.compareAndSetTerminalClaimsAsync(
                                    first.operationId(), ChainTicketStore.ExpectedVersion.of(first),
                                    expectedClaims, releasedClaims, firstGate)).status(),
                            hook + " accepted the pre-commit version after claim cleanup");
                    equal(hook == RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS ? 2 : 1,
                            faults.targetAttempts().size(),
                            hook + " ran for a stale duplicate and risked duplicate mutation");

                    if (hook == RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS) {
                        ChainTicket second = createTerminalClaimTicket(
                                store, "terminal-claims-second-" + hook);
                        ChainTicket.ClaimGroup secondReleased = releasedClaims(second.claims());
                        TicketMutationResult secondResult = await(store.compareAndSetTerminalClaimsAsync(
                                second.operationId(), ChainTicketStore.ExpectedVersion.of(second),
                                second.claims(), secondReleased,
                                new OperationMutationGate(second.operationId())));
                        require(secondResult.committed(), hook + " was not one-shot");
                        assertTerminalClaimOnlyRevision(
                                second, secondResult.publishedTicket(), secondReleased, hook);
                        faults.awaitTargetCount(2);
                        faults.assertOneShotAttempts(
                                durableFirst.recordNonce(),
                                secondResult.publishedTicket().recordNonce());
                    }
                    assertNoExceptionText(root);
                }

                try (ChainTicketStore reopened = store(
                        root, RecoveryFaultInjector.NONE, "terminal-claims")) {
                    require(await(reopened.loadAtStartupAsync()).success(),
                            hook + " restart load failed");
                    equal(durableFirst,
                            reopened.get(durableFirst.operationId()).orElseThrow(),
                            hook + " did not preserve the authoritative claim revision on restart");
                    assertNoExceptionText(root);
                }
            } finally {
                deleteTree(root);
            }
            covered.add(hook);
        }
    }

    private static void assertTerminalClaimOnlyRevision(
            ChainTicket before,
            ChainTicket after,
            ChainTicket.ClaimGroup expectedClaims,
            RecoveryFaultInjector.Hook hook
    ) {
        equal(expectedClaims, after.claims(), hook + " published the wrong claim group");
        equal(before.recordRevision() + 1L, after.recordRevision(),
                hook + " duplicated the adjacent claim mutation");
        require(before.state() == after.state()
                        && before.identity().equals(after.identity())
                        && before.budget().equals(after.budget())
                        && before.plan().equals(after.plan())
                        && before.checkpoint().equals(after.checkpoint())
                        && before.recovery().equals(after.recovery())
                        && before.completion().equals(after.completion())
                        && Objects.equals(before.ownership().leaseOwner(),
                                after.ownership().leaseOwner())
                        && before.ownership().leaseExpiryEpochMs()
                                == after.ownership().leaseExpiryEpochMs()
                        && before.ownership().completionOwnerKey().equals(
                                after.ownership().completionOwnerKey()),
                hook + " changed terminal outcome, callback/delivery, or task state");
    }

    private static void outboxAcknowledgementBoundaries(
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) throws Exception {
        for (RecoveryFaultInjector.Hook hook : List.of(
                RecoveryFaultInjector.Hook.BEFORE_OUTBOX_ACK,
                RecoveryFaultInjector.Hook.AFTER_OUTBOX_ACK)) {
            Path root = tempDirectory("outbox-" + hook.name().toLowerCase());
            RecordingOneShot faults = new RecordingOneShot(hook);
            try (ChainTicketStore store = store(root, faults, "outbox")) {
                ChainTicket first = createTicket(
                        store, ChainTicketState.SUCCEEDED, "outbox-first-" + hook);
                OperationMutationGate firstGate = new OperationMutationGate(first.operationId());
                TicketMutationResult firstResult = await(store.acknowledgeOutboxAsync(
                        first.operationId(), ChainTicketStore.ExpectedVersion.of(first),
                        first.completion().outbox().receiptId(), firstGate));

                if (hook == RecoveryFaultInjector.Hook.BEFORE_OUTBOX_ACK) {
                    equal(TicketMutationResult.Status.INVALID_CANDIDATE, firstResult.status(),
                            "BEFORE_OUTBOX_ACK did not fail closed");
                    equal(first, store.get(first.operationId()).orElseThrow(),
                            "BEFORE_OUTBOX_ACK mutated the published ticket");
                    assertControlledToken(firstResult.reasonToken(), hook + " reason");

                    TicketMutationResult retry = await(store.acknowledgeOutboxAsync(
                            first.operationId(), ChainTicketStore.ExpectedVersion.of(first),
                            first.completion().outbox().receiptId(), firstGate));
                    require(retry.committed()
                                    && retry.publishedTicket().completion().outbox().ackState()
                                    == ChainTicket.CompletionOutbox.AckState.ACKNOWLEDGED,
                            "BEFORE_OUTBOX_ACK retry did not commit one acknowledgement");
                    faults.awaitTargetCount(2);
                    faults.assertOneShot();
                    equal(retry.publishedTicket().recordNonce(), faults.targetAttempts().get(1),
                            "BEFORE_OUTBOX_ACK retry used the wrong candidate nonce");
                    require(!faults.targetAttempts().get(0).equals(first.recordNonce()),
                            "BEFORE_OUTBOX_ACK reused the stale ticket nonce");
                    assertDuplicateOutboxAckIsNoChange(store, retry.publishedTicket(), firstGate);
                } else {
                    require(firstResult.committed()
                                    && firstResult.publishedTicket().completion().outbox().ackState()
                                    == ChainTicket.CompletionOutbox.AckState.ACKNOWLEDGED,
                            "AFTER_OUTBOX_ACK lost the durable acknowledgement");
                    equal(firstResult.publishedTicket().recordNonce(), faults.firstTargetAttempt(),
                            "AFTER_OUTBOX_ACK used the wrong durable nonce");
                    assertDuplicateOutboxAckIsNoChange(store, firstResult.publishedTicket(), firstGate);

                    ChainTicket second = createTicket(
                            store, ChainTicketState.SUCCEEDED, "outbox-second-" + hook);
                    TicketMutationResult secondResult = await(store.acknowledgeOutboxAsync(
                            second.operationId(), ChainTicketStore.ExpectedVersion.of(second),
                            second.completion().outbox().receiptId(),
                            new OperationMutationGate(second.operationId())));
                    require(secondResult.committed(), "AFTER_OUTBOX_ACK was not one-shot");
                    faults.awaitTargetCount(2);
                    faults.assertOneShotAttempts(
                            firstResult.publishedTicket().recordNonce(),
                            secondResult.publishedTicket().recordNonce());
                }
                assertNoExceptionText(root);
            } finally {
                deleteTree(root);
            }
            covered.add(hook);
        }
    }

    private static void assertDuplicateOutboxAckIsNoChange(
            ChainTicketStore store,
            ChainTicket acknowledged,
            OperationMutationGate gate
    ) throws Exception {
        TicketMutationResult duplicate = await(store.acknowledgeOutboxAsync(
                acknowledged.operationId(), ChainTicketStore.ExpectedVersion.of(acknowledged),
                acknowledged.completion().outbox().receiptId(), gate));
        require(duplicate.committed(), "duplicate outbox acknowledgement was not idempotent");
        equal(acknowledged.recordRevision(), duplicate.publishedTicket().recordRevision(),
                "duplicate outbox acknowledgement advanced the revision");
        equal(acknowledged.recordNonce(), duplicate.publishedTicket().recordNonce(),
                "duplicate outbox acknowledgement minted a second receipt mutation");
    }

    private static void gatherRecoveryBoundary(
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) {
        RecoveryFaultInjector.Hook hook =
                RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP;
        RecordingOneShot faults = new RecordingOneShot(hook);
        UUID firstAttempt = id("gather-boundary-first-attempt");
        UUID secondAttempt = id("gather-boundary-second-attempt");
        GatherRecoveryPilotBoundary first = new GatherRecoveryPilotBoundary(firstAttempt, faults);

        GatherRecoveryPilotBoundary.InjectedGatherBoundaryFault injected = null;
        try {
            first.afterScanOrVerifiedPickup();
        } catch (GatherRecoveryPilotBoundary.InjectedGatherBoundaryFault fault) {
            injected = fault;
        }
        require(injected != null, hook + " was not surfaced as a typed gather boundary fault");
        equal(hook, injected.hook(), hook + " lost its typed hook identity");
        equal(firstAttempt, injected.attemptId(), hook + " lost its exact attempt identity");
        RecoverableTaskInterruptSource.Signal signal =
                GatherLooseItemsTask.controlledRecoverySignal(injected);
        equal(RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                signal.causeToken(), hook + " produced an uncontrolled task reason");
        equal(hook, signal.hook(), hook + " task conversion lost its typed hook");
        equal(firstAttempt, signal.attemptId(), hook + " task conversion lost its attempt id");

        first.afterScanOrVerifiedPickup();
        equal(1, faults.targetAttempts().size(),
                hook + " emitted twice from one physical gather task boundary");

        GatherRecoveryPilotBoundary second = new GatherRecoveryPilotBoundary(secondAttempt, faults);
        second.afterScanOrVerifiedPickup();
        faults.assertOneShotAttempts(firstAttempt, secondAttempt);
        covered.add(hook);
    }

    private static void farmMutationBoundaries(EnumSet<RecoveryFaultInjector.Hook> covered) {
        for (FarmMutationFaultBoundary.Kind kind : FarmMutationFaultBoundary.Kind.values()) {
            farmMutationBoundary(kind, kind.beforeHook(), true, covered);
            farmMutationBoundary(kind, kind.afterHook(), false, covered);
        }
    }

    private static void farmMutationBoundary(
            FarmMutationFaultBoundary.Kind kind,
            RecoveryFaultInjector.Hook hook,
            boolean before,
            EnumSet<RecoveryFaultInjector.Hook> covered
    ) {
        RecordingOneShot faults = new RecordingOneShot(hook);
        UUID attempt = id("farm-attempt-" + hook);
        FarmMutationFaultBoundary boundary = new FarmMutationFaultBoundary(attempt, faults);
        AtomicInteger physicalMutations = new AtomicInteger();
        FarmMutationFaultBoundary.InjectedFarmMutationFault injected = null;
        try {
            if (before) {
                boundary.before(kind);
                physicalMutations.incrementAndGet();
            } else {
                boundary.before(kind);
                physicalMutations.incrementAndGet();
                boundary.after(kind);
            }
        } catch (FarmMutationFaultBoundary.InjectedFarmMutationFault fault) {
            injected = fault;
        }
        require(injected != null, hook + " did not escape through the typed farm boundary");
        equal(hook, injected.hook(), hook + " changed the typed hook identity");
        equal(attempt, injected.attemptId(), hook + " changed the attempt identity");
        RecoverableTaskInterruptSource.Signal signal = controlledFarmSignal(injected);
        equal(RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT, signal.causeToken(),
                hook + " did not become a controlled recoverable interruption");
        equal(hook, signal.hook(), hook + " signal changed hook identity");
        equal(attempt, signal.attemptId(), hook + " signal changed attempt identity");
        require(!signal.causeToken().contains("exception")
                        && !signal.causeToken().contains("injected"),
                hook + " persisted exception text in the recovery signal");

        if (before) {
            equal(0, physicalMutations.get(), hook + " ran the world mutation before the boundary");
            boundary.before(kind);
            physicalMutations.incrementAndGet();
            boundary.after(kind);
        } else {
            equal(1, physicalMutations.get(), hook + " did not follow exactly one world mutation");
            // Live reconciliation owns whether the already-applied mutation needs more work. Re-entering
            // only the post-boundary proves the one-shot hook cannot itself repeat that mutation.
            boundary.after(kind);
        }
        equal(1, physicalMutations.get(), hook + " duplicated a world mutation on retry");
        faults.assertOneShotAttempts(attempt, attempt);
        covered.add(hook);
    }

    private static RecoverableTaskInterruptSource.Signal controlledFarmSignal(
            FarmMutationFaultBoundary.InjectedFarmMutationFault fault
    ) {
        try {
            Object signal = SetupFarmTask.class
                    .getMethod("controlledRecoverySignal",
                            FarmMutationFaultBoundary.InjectedFarmMutationFault.class)
                    .invoke(null, fault);
            require(signal instanceof RecoverableTaskInterruptSource.Signal,
                    "SetupFarmTask returned an untyped recovery signal");
            return (RecoverableTaskInterruptSource.Signal) signal;
        } catch (ReflectiveOperationException missingOwningBoundary) {
            throw new AssertionError(
                    "SetupFarmTask does not expose the farm-fault recovery boundary",
                    missingOwningBoundary);
        }
    }

    private static DebitFixture debitFixture(
            String label,
            UUID attemptId,
            RecoveryFaultInjector faults,
            AtomicInteger physicalMutations
    ) {
        DesiredClaim claim = desiredClaim(label);
        MatrixObserver observer = new MatrixObserver(List.of(new LiveClaimObservation.ObservedStock(
                INVENTORY, OAK, 3L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        MatrixClaimSink sink = new MatrixClaimSink(List.of(claim));
        DebitMutationPort mutation = command -> {
            physicalMutations.incrementAndGet();
            return new DebitMutationPort.MutationResult(
                    DebitMutationPort.Status.APPLIED,
                    List.of(new ClaimAllocation.ResourceAmount(OAK, command.amount())),
                    "inventory_debit");
        };
        UUID operationId = id(label + "-operation");
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id(label + "-authority"), List.of(claim),
                null, 0L, new ClaimAllocator(), observer,
                ignored -> DebitGuard.Decision.authorized(), mutation,
                ClaimMutationSink.detachedFixture(sink), true, faults);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "debit fixture authority did not open");
        opened.service().enterConsumer("consumer", attemptId);
        return new DebitFixture(opened.service(), claim, sink);
    }

    private static CreditFixture creditFixture(String label, UUID attemptId) {
        DesiredClaim claim = desiredClaim(label);
        MatrixObserver observer = new MatrixObserver(List.of(new LiveClaimObservation.ObservedStock(
                INVENTORY, OAK, 3L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        MatrixClaimSink sink = new MatrixClaimSink(List.of(claim));
        UUID operationId = id(label + "-operation");
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id(label + "-authority"), List.of(claim),
                null, 0L, new ClaimAllocator(), observer,
                ignored -> DebitGuard.Decision.authorized(), command ->
                        new DebitMutationPort.MutationResult(
                                DebitMutationPort.Status.APPLIED,
                                List.of(new ClaimAllocation.ResourceAmount(OAK, command.amount())),
                                "unused_debit"),
                ClaimMutationSink.detachedFixture(sink), true, RecoveryFaultInjector.NONE);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "credit fixture authority did not open");
        opened.service().enterConsumer("consumer", attemptId);
        CustodyIdentity source = new CustodyIdentity(
                "playerengine:furnace_slot", CustodyContract.Scope.VANILLA_CONTAINER,
                "matrix_furnace");
        InventoryDigest baseline = InventoryDigest.fresh(new LiveClaimObservation(
                0L,
                List.of(new LiveClaimObservation.CustodyContext(
                        INVENTORY, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                List.of()));
        CreditIntent intent = CreditIntent.prepared(
                id(label + "-intent"), operationId, id(label + "-execution"), "consumer",
                attemptId, id(label + "-effect"), id(label + "-receipt"), OAK, 3L,
                source, "minecraft:overworld", 42L, INVENTORY,
                0L, 3L, 0L, baseline);
        return new CreditFixture(opened.service(), intent, sink);
    }

    private static DesiredClaim desiredClaim(String label) {
        ResourceClaim claim = new ResourceClaim(
                id(label + "-claim"), new ResourceSelector.Exact(OAK), 3L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
        return new DesiredClaim(
                claim, "consumer", 0, false, DesiredClaim.Mode.CONSUME,
                DesiredClaim.DurableLifecycle.DUE, DesiredClaim.ProductionState.EXPECTED_LIVE,
                INVENTORY, new DesiredClaim.Lifetime(0, 0), claim.selector().species(),
                List.of(id(label + "-binding")), 0L);
    }

    private static ChainTicket.ClaimGroup releasedClaims(ChainTicket.ClaimGroup expected) {
        return new ChainTicket.ClaimGroup(
                expected.desiredClaims().stream().map(DesiredClaim::released).toList(),
                expected.effectIntents(), expected.creditIntents(),
                expected.lastReconciliation(), expected.reconciliationSummaryToken());
    }

    private static ChainTicket terminalClaimTicket(String label) {
        UUID operationId = id(label + "-operation");
        UUID executionId = id(label + "-execution");
        UUID completionReceiptId = id(label + "-completion-receipt");
        ResourceClaim claim = new ResourceClaim(
                id(label + "-claim"), new ResourceSelector.Exact(OAK), 3L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
        StepRecoveryContract step = new StepRecoveryContract(
                "step_0", 0, "matrix_terminal_claim_step", 1,
                Map.of("mode", new TypedValue.TokenValue("fixture")),
                List.of(claim), List.of(), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), "playerengine:test_checkpoint",
                "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                operationId, executionId, completionReceiptId,
                List.of(step), List.of(), DEADLINE_MS, 400L);
        UUID attemptId = id(label + "-attempt");
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                id(label + "-checkpoint"), 0, "step_0",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                DEADLINE_MS, 400L, "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), id(label + "-bot"), id(label + "-owner"),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority");
        DesiredClaim desired = DesiredClaim.live(
                claim, "step_0", 0, true, DesiredClaim.Mode.CONSUME,
                CustodyIdentity.of(claim.custody(), "matrix_terminal_claim"), List.of());
        ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                ChainTicketState.ORPHANED, "matrix_terminal", CREATED_MS);
        return new ChainTicket(
                identity,
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, 400L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(
                        0, "step_0", null, checkpoint, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(
                        List.of(desired), List.of(), List.of(), null, "fixture_reconciled"),
                new ChainTicket.RecoveryGroup(
                        null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(
                        ChainTicketState.ORPHANED, 0L, null,
                        id(label + "-record-nonce"), 0L, id(label + "-completion-owner")),
                ChainTicket.CompletionGroup.complete(
                        operationId, outcome,
                        ChainTicket.CompletionOutbox.pending(
                                completionReceiptId, "matrix_terminal")));
    }

    private static ChainTicket runtimeTicket(String label) {
        UUID operationId = id(label + "-operation");
        UUID executionId = id(label + "-execution");
        UUID completionReceiptId = id(label + "-completion-receipt");
        StepRecoveryContract step = new StepRecoveryContract(
                "step_0", 0, "matrix_step", 1,
                Map.of("mode", new TypedValue.TokenValue("fixture")),
                List.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT, RetryContract.none(),
                "playerengine:test_checkpoint", "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                operationId, executionId, completionReceiptId,
                List.of(step), List.of(), DEADLINE_MS, 400L);
        UUID attemptId = id(label + "-attempt");
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                id(label + "-checkpoint"), 0, "step_0",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                DEADLINE_MS, 400L, "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), id(label + "-bot"), id(label + "-owner"),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority");
        return new ChainTicket(
                identity,
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, 400L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(
                        0, "step_0", null, checkpoint, null, List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(
                        null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(
                        ChainTicketState.PLAN_ACCEPTING, 0L, null,
                        id(label + "-lease-nonce"), 0L, id(label + "-record-nonce")),
                ChainTicket.CompletionGroup.empty());
    }

    private static ChainTicket ticket(ChainTicketState state, String label) {
        ChainTicket base = runtimeTicket(label);
        ChainTicket.CheckpointGroup source = base.checkpoint();
        ChainTicketState transientOrigin = state == ChainTicketState.QUIESCING
                || state == ChainTicketState.HANDOFF_PREPARED
                || state == ChainTicketState.HANDOFF_OWNED
                || state == ChainTicketState.INTERRUPTION_ACTIVE
                || state == ChainTicketState.PENDING_CASH_IN
                ? ChainTicketState.RUNNING : null;
        ChainTicket.CheckpointGroup checkpoint = new ChainTicket.CheckpointGroup(
                source.originalResumeCursor(), source.originalResumeStepId(),
                source.lastStableBoundary(), source.current(), transientOrigin,
                source.boundaryRecords(), source.receiptLedger(), source.frozenIdentityFingerprints());
        ChainTicket.CompletionGroup completion;
        if (state == ChainTicketState.COMPLETING || state.isTerminal()) {
            ChainTicketState terminal = state == ChainTicketState.COMPLETING
                    ? ChainTicketState.SUCCEEDED : state;
            ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                    terminal, "matrix_terminal", CREATED_MS);
            completion = ChainTicket.CompletionGroup.complete(
                    base.operationId(), outcome,
                    ChainTicket.CompletionOutbox.pending(
                            base.identity().completionReceiptId(), "matrix_terminal"));
        } else {
            completion = ChainTicket.CompletionGroup.empty();
        }
        UUID leaseOwner = state.isMutating() ? id(label + "-lease-owner") : null;
        long leaseExpiry = state.isMutating() ? DEADLINE_MS : 0L;
        return new ChainTicket(
                base.identity(), base.budget(), base.plan(), checkpoint, base.claims(), base.recovery(),
                new ChainTicket.OwnershipGroup(
                        state, 0L, leaseOwner, id(label + "-lease-nonce"), leaseExpiry,
                        id(label + "-record-nonce")),
                completion);
    }

    private static ChainTicket createTicket(
            ChainTicketStore store,
            ChainTicketState state,
            String label
    ) throws Exception {
        ChainTicket candidate = ticket(state, label);
        TicketMutationResult result = await(store.createAsync(
                candidate, new OperationMutationGate(candidate.operationId())));
        require(result.committed(), "ticket fixture create failed for " + label
                + " (" + result.status() + ":" + result.reasonToken() + ")");
        return result.publishedTicket();
    }

    private static ChainTicket createTerminalClaimTicket(
            ChainTicketStore store,
            String label
    ) throws Exception {
        ChainTicket candidate = terminalClaimTicket(label);
        TicketMutationResult result = await(store.createAsync(
                candidate, new OperationMutationGate(candidate.operationId())));
        require(result.committed(), "terminal claim fixture create failed for " + label
                + " (" + result.status() + ":" + result.reasonToken() + ")");
        return result.publishedTicket();
    }

    private static ChainTicketStore store(
            Path root,
            RecoveryFaultInjector faults,
            String worldToken
    ) {
        return new ChainTicketStore(
                root, Runnable::run, faults, () -> CREATED_MS + 1L, worldToken, ignored -> null);
    }

    private static long countContent(ConversationHistory history, String expected) {
        return history.getListJSON().stream()
                .filter(message -> message.has("content"))
                .map(message -> message.get("content").getAsString())
                .filter(expected::equals)
                .count();
    }

    private static void assertTerminalNoException(
            ChainTicket ticket,
            RecoveryFaultInjector.Hook hook
    ) {
        require(ticket.completion().terminalOutcome() != null,
                hook + " terminal ticket has no outcome");
        assertControlledToken(ticket.completion().terminalOutcome().reasonToken(),
                hook + " terminal reason");
    }

    private static void assertControlledToken(String value, String label) {
        require(value != null, label + " is null");
        String lower = value.toLowerCase();
        require(!lower.contains("exception") && !lower.contains("injected")
                        && !value.contains("\n") && !value.contains("\r"),
                label + " contains exception text: " + value);
    }

    private static void assertNoExceptionString(Object value) {
        String lower = String.valueOf(value).toLowerCase();
        require(!lower.contains("exception") && !lower.contains("injected_"),
                "durable fixture retained exception text");
    }

    private static void assertNoExceptionText(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                String lower = Files.readString(file, StandardCharsets.UTF_8).toLowerCase();
                require(!lower.contains("exception") && !lower.contains("injected_"),
                        "persisted file contains exception text: " + file.getFileName());
            }
        }
    }

    private static Path tempDirectory(String suffix) throws IOException {
        String bounded = suffix.toLowerCase().replaceAll("[^a-z0-9_-]", "_");
        return Files.createTempDirectory("recovery-fault-matrix-" + bounded + "-");
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || root.getFileName() == null
                || !root.getFileName().toString().startsWith("recovery-fault-matrix-")) {
            throw new IOException("refusing to delete a non-matrix path");
        }
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static UUID id(String value) {
        return RecoveryIds.semanticId("playerengine:fault_matrix", value);
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private record DebitFixture(
            ClaimBackedReservationService service,
            DesiredClaim claim,
            MatrixClaimSink sink
    ) {}

    private record CreditFixture(
            ClaimBackedReservationService service,
            CreditIntent intent,
            MatrixClaimSink sink
    ) {}

    private static final class RuntimeFixture implements AutoCloseable {
        private final Path root;
        private final RecordingOneShot faults;
        private final MatrixRuntimePort port = new MatrixRuntimePort();
        private final ChainTicketStore store;
        private final ChainResumeWorldRuntime runtime;

        private RuntimeFixture(String label, RecoveryFaultInjector.Hook hook) throws IOException {
            root = tempDirectory(label);
            faults = new RecordingOneShot(hook);
            store = store(root, faults, "fault-matrix-runtime");
            runtime = new ChainResumeWorldRuntime(store, port, faults);
        }

        private void assertNoExceptionText() throws IOException {
            RecoveryFaultMatrixSelfTest.assertNoExceptionText(root);
        }

        @Override
        public void close() throws IOException {
            store.close();
            deleteTree(root);
        }
    }

    private static final class MatrixRuntimePort implements ChainResumeRuntimePort {
        private final Set<UUID> activeRoots = new HashSet<>();
        private final Map<UUID, ReactionHandle> activeReactions = new HashMap<>();
        private final Map<UUID, UUID> resumeAttempts = new HashMap<>();
        private final Map<UUID, UUID> pendingStepCompletions = new HashMap<>();
        private final Map<UUID, UUID> activeStepActivations = new HashMap<>();
        private int rootInstallEffects;
        private int rootDetachEffects;
        private int reactionInstallEffects;
        private int reactionTerminalEffects;
        private int stepActivationInstallEffects;
        private int stepActivationClearEffects;
        private int boundarySequence;

        @Override
        public Preparation prepareInitial(ChainTicket ticket) {
            return Preparation.ok(prepared(
                    ticket, ticket.checkpoint().current().attemptId(), TaskKind.ORIGINAL));
        }

        @Override
        public Preparation prepareOriginalResume(ChainTicket ticket) {
            UUID attempt = id("runtime-resume-" + ticket.operationId());
            resumeAttempts.put(ticket.operationId(), attempt);
            return Preparation.ok(prepared(ticket, attempt, TaskKind.ORIGINAL));
        }

        @Override
        public Preparation prepareRecovery(ChainTicket ticket, RecoveryOverlay.Action action) {
            TaskKind kind = action instanceof RecoveryOverlay.ReacquireAction
                    ? TaskKind.RECOVERY_REACQUIRE : TaskKind.RECOVERY_REPLAY;
            return Preparation.ok(prepared(ticket, action.attemptId(), kind));
        }

        @Override
        public PortResult installGatedRoot(OperationGatedTask root) {
            if (activeRoots.add(root.operationId())) rootInstallEffects++;
            return PortResult.ok();
        }

        @Override
        public PortResult replaceGatedRoot(OperationGatedTask root) {
            return activeRoots.contains(root.operationId())
                    ? PortResult.ok() : PortResult.failed("root_not_installed");
        }

        @Override
        public PortResult detachGatedRoot(OperationGatedTask root) {
            if (activeRoots.remove(root.operationId())) rootDetachEffects++;
            return PortResult.ok();
        }

        @Override
        public PortResult quiesce(PreparedTask task) {
            return PortResult.ok();
        }

        private void completeStepOnNextTick(UUID operationId, UUID nextAttemptId) {
            UUID previous = pendingStepCompletions.putIfAbsent(
                    Objects.requireNonNull(operationId, "operationId"),
                    Objects.requireNonNull(nextAttemptId, "nextAttemptId"));
            require(previous == null, "step completion already queued for " + operationId);
        }

        @Override
        public TickResult tick(PreparedTask task) {
            UUID nextAttempt = pendingStepCompletions.remove(task.operationId());
            if (nextAttempt != null) {
                RecoveryCheckpoint source = task.checkpoint();
                RecoveryCheckpoint complete = new RecoveryCheckpoint(
                        id("runtime-complete-" + task.operationId() + "-" + task.attemptId()),
                        source.cursor(), task.stepId(), RecoveryCheckpoint.Phase.COMPLETE,
                        task.attemptId(), source.hardDeadlineEpochMs(),
                        Math.max(0L, source.remainingActiveTickBudget() - 1L),
                        source.checkpointCodecId(), source.checkpointCodecVersion(),
                        source.state(), source.settledReceipts());
                StepBoundaryRecord boundary = new StepBoundaryRecord(
                        id("runtime-boundary-" + task.operationId() + "-" + task.attemptId()),
                        ++boundarySequence, task.stepId(), source.cursor(),
                        StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE, complete, ZERO_HASH);
                RecoveryCheckpoint nextCheckpoint = new RecoveryCheckpoint(
                        id("runtime-next-" + task.operationId() + "-" + nextAttempt),
                        source.cursor(), task.stepId(), RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                        nextAttempt, source.hardDeadlineEpochMs(),
                        complete.remainingActiveTickBudget(), source.checkpointCodecId(),
                        source.checkpointCodecVersion(), Map.of(), List.of());
                PreparedTask next = new PreparedTask(
                        task.operationId(), task.executionId(), task.stepId(), nextAttempt,
                        id("runtime-next-handle-" + task.operationId() + "-" + nextAttempt),
                        task.kind(), nextCheckpoint);
                return new TickResult(
                        TickStatus.STEP_COMPLETED, task.operationId(), task.stepId(), task.attemptId(),
                        boundary, next, 1L, List.of(), List.of(), "step_complete");
            }
            return new TickResult(
                    TickStatus.RUNNING, task.operationId(), task.stepId(), task.attemptId(),
                    null, null, 0L, List.of(), List.of(), "running");
        }

        @Override
        public PortResult installStepActivation(ChainTicket ticket, PreparedTask nextTask) {
            UUID previous = activeStepActivations.putIfAbsent(
                    ticket.operationId(), nextTask.attemptId());
            if (previous != null) return PortResult.failed("step_activation_already_installed");
            stepActivationInstallEffects++;
            return PortResult.ok();
        }

        @Override
        public HandoffCapture captureHandoff(
                ChainTicket ticket,
                PreparedTask task,
                String causeToken
        ) {
            ChainTicket.CheckpointGroup source = ticket.checkpoint();
            return new HandoffCapture(
                    Status.OK,
                    new ChainTicket.CheckpointGroup(
                            source.originalResumeCursor(), source.originalResumeStepId(),
                            source.lastStableBoundary(), task.checkpoint(), ticket.state(),
                            source.boundaryRecords(), source.receiptLedger(),
                            source.frozenIdentityFingerprints()),
                    "captured");
        }

        @Override
        public ReactionInstall installReaction(UUID operationId, String reactionKindToken) {
            ReactionHandle reaction = new ReactionHandle(
                    operationId, id("runtime-reaction-" + operationId), reactionKindToken);
            if (activeReactions.putIfAbsent(operationId, reaction) == null) reactionInstallEffects++;
            return new ReactionInstall(Status.OK, reaction, "installed");
        }

        @Override
        public PortResult markReactionTerminal(ReactionHandle reaction) {
            if (activeReactions.remove(reaction.operationId(), reaction)) reactionTerminalEffects++;
            return PortResult.ok();
        }

        @Override
        public PortResult clearDerivedAllocations(UUID operationId) {
            if (activeStepActivations.remove(operationId) != null) {
                stepActivationClearEffects++;
            }
            return PortResult.ok();
        }

        @Override
        public CashInObservation observeForCashIn(ChainTicket ticket) {
            long epoch = 101L;
            InventoryDigest digest = new InventoryDigest(
                    epoch, InventoryDigest.Freshness.FRESH, ZERO_HASH, 0, 0L, 0L);
            ReconciliationReport report = new ReconciliationReport(
                    epoch, List.of(), List.of(), List.of(), List.of(), digest,
                    ReconciliationReport.Freshness.FRESH);
            return new CashInObservation(
                    Status.OK,
                    new RecoveryPlanner.LiveObservation(
                            Map.of(), Set.of(), Set.of(), Set.of(), Map.of()),
                    RecoveryProvider.Registry.empty(), ticket.claims().desiredClaims(), report,
                    101L, 101L, "observed");
        }

        private static PreparedTask prepared(
                ChainTicket ticket,
                UUID attemptId,
                TaskKind kind
        ) {
            RecoveryCheckpoint source = ticket.checkpoint().current();
            RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                    id("runtime-checkpoint-" + ticket.operationId() + "-" + attemptId),
                    source.cursor(), source.activeStepId(), RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                    attemptId, source.hardDeadlineEpochMs(), source.remainingActiveTickBudget(),
                    source.checkpointCodecId(), source.checkpointCodecVersion(),
                    source.state(), source.settledReceipts());
            return new PreparedTask(
                    ticket.operationId(), ticket.identity().executionId(), checkpoint.activeStepId(),
                    attemptId, id("runtime-handle-" + ticket.operationId() + "-" + attemptId),
                    kind, checkpoint);
        }
    }

    private static final class MatrixObserver implements LiveCustodyObserver {
        private final List<LiveClaimObservation.ObservedStock> stock;

        private MatrixObserver(List<LiveClaimObservation.ObservedStock> stock) {
            this.stock = List.copyOf(stock);
        }

        @Override
        public LiveClaimObservation observe(ObservationRequest request) {
            return new LiveClaimObservation(
                    request.expectedEpoch(),
                    request.requiredCustodies().stream()
                            .map(identity -> new LiveClaimObservation.CustodyContext(
                                    identity, LiveClaimObservation.ContextState.AVAILABLE,
                                    "live_observed"))
                            .toList(),
                    stock);
        }
    }

    private static final class MatrixClaimSink implements ClaimMutationSink.DetachedSynchronousFixture {
        private final Map<UUID, DesiredClaim> claims = new HashMap<>();
        private final Map<UUID, EffectIntent> intents = new HashMap<>();
        private final Map<UUID, CreditIntent> creditIntents = new HashMap<>();
        private ReconciliationReport report;

        private MatrixClaimSink(List<DesiredClaim> initialClaims) {
            initialClaims.forEach(claim -> claims.put(claim.claimId(), claim));
        }

        @Override
        public WriteResult persistReconciliation(ReconciliationReport next) {
            report = next;
            return WriteResult.stored();
        }

        @Override
        public WriteResult createIntent(EffectIntent prepared) {
            return intents.putIfAbsent(prepared.intentId(), prepared) == null
                    ? WriteResult.stored()
                    : new WriteResult(WriteStatus.STALE_REVISION, "intent_already_exists");
        }

        @Override
        public WriteResult advanceIntent(EffectIntent expected, EffectIntent next) {
            if (!Objects.equals(intents.get(expected.intentId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "intent_revision_stale");
            }
            intents.put(next.intentId(), next);
            return WriteResult.stored();
        }

        @Override
        public WriteResult prepareCreditIntent(CreditIntent prepared) {
            return creditIntents.putIfAbsent(prepared.intentId(), prepared) == null
                    ? WriteResult.stored()
                    : new WriteResult(WriteStatus.STALE_REVISION, "credit_intent_exists");
        }

        @Override
        public WriteResult advanceCreditIntent(CreditIntent expected, CreditIntent next) {
            if (!Objects.equals(creditIntents.get(expected.intentId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "credit_intent_stale");
            }
            creditIntents.put(next.intentId(), next);
            return WriteResult.stored();
        }

        @Override
        public WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next) {
            if (!Objects.equals(claims.get(expected.claimId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale");
            }
            claims.put(next.claimId(), next);
            return WriteResult.stored();
        }

        @Override
        public WriteResult replaceClaims(List<DesiredClaim> expected, List<DesiredClaim> next) {
            for (DesiredClaim value : expected) {
                if (!Objects.equals(claims.get(value.claimId()), value)) {
                    return new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale");
                }
            }
            claims.clear();
            next.forEach(value -> claims.put(value.claimId(), value));
            return WriteResult.stored();
        }
    }

    /** Records only typed hook/attempt pairs and injects its target exactly once. */
    private static final class RecordingOneShot implements RecoveryFaultInjector {
        private final Hook target;
        private final List<UUID> targetAttempts = new ArrayList<>();
        private boolean armed = true;
        private int injectedCount;

        private RecordingOneShot(Hook target) {
            this.target = Objects.requireNonNull(target, "target");
        }

        @Override
        public synchronized void at(Hook hook, UUID attemptId) throws InjectedFault {
            Objects.requireNonNull(hook, "hook");
            Objects.requireNonNull(attemptId, "attemptId");
            if (hook != target) return;
            targetAttempts.add(attemptId);
            boolean inject = armed;
            if (inject) {
                armed = false;
                injectedCount++;
            }
            notifyAll();
            if (inject) throw new InjectedFault(hook, attemptId);
        }

        private synchronized UUID firstTargetAttempt() {
            require(!targetAttempts.isEmpty(), target + " was never observed");
            return targetAttempts.get(0);
        }

        private synchronized List<UUID> targetAttempts() {
            return List.copyOf(targetAttempts);
        }

        private synchronized void assertOneShot() {
            equal(1, injectedCount, target + " did not inject exactly once");
            require(!targetAttempts.isEmpty(), target + " was never reached through its owner");
        }

        private synchronized void assertOneShotAttempts(UUID... expected) {
            assertOneShot();
            equal(List.of(expected), List.copyOf(targetAttempts),
                    target + " observed the wrong attempt identity or call count");
        }

        private synchronized void awaitTargetCount(int expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (targetAttempts.size() < expected) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new AssertionError(target + " did not reach observation " + expected);
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
    }
}
