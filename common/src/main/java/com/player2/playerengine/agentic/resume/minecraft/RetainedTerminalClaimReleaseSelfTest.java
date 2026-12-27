package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionMemory;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ChainTicketStoreSelfTest;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;

/** Focused manager-path regression for retained terminal claim-release polling. */
public final class RetainedTerminalClaimReleaseSelfTest {
    private RetainedTerminalClaimReleaseSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        pendingAndRejectedWritesRetainAuthorityUntilReleased();
        productionSinkReleasesRestartedOrphanAndWithholdsCallbackAcrossFaults();
    }

    static void pendingAndRejectedWritesRetainAuthorityUntilReleased() throws Exception {
        UUID operationId = UUID.randomUUID();
        SequencedReleaseSink sink = new SequencedReleaseSink();
        AgenticExecutionMemory memory = new AgenticExecutionMemory();
        memory.installDurableMaterialReservations(operationId, open(operationId, sink));
        RetainedTerminalClaimRelease gate = new RetainedTerminalClaimRelease(memory, operationId);
        AtomicInteger terminalCallbacks = new AtomicInteger();
        AtomicInteger outboxDispatches = new AtomicInteger();
        AtomicInteger storeCloses = new AtomicInteger();
        CompletableFuture<Void> shutdownTerminalization = new CompletableFuture<>();
        ShutdownTerminalizationGate.closeAfter(
                List.of(shutdownTerminalization), storeCloses::incrementAndGet, 10L);

        RetainedTerminalClaimRelease.PollResult pending = gate.poll();
        require(pending.status() == RetainedTerminalClaimRelease.Status.PENDING,
                "first manager poll must retain a pending release");
        require(memory.materialReservationOperationId().orElseThrow().equals(operationId),
                "pending release detached durable authority");
        require(terminalCallbacks.get() == 0, "pending release fired terminal callback");
        Thread.sleep(25L);
        require(storeCloses.get() == 0,
                "shutdown fallback closed the store over a pending terminal claim CAS");

        sink.first.complete(new ClaimMutationSink.WriteResult(
                ClaimMutationSink.WriteStatus.REJECTED, "fixture_rejected"));
        RetainedTerminalClaimRelease.PollResult rejected = gate.poll();
        require(rejected.status() == RetainedTerminalClaimRelease.Status.REJECTED
                        && rejected.firstRejection(),
                "rejected release must surface once and remain retained");
        require(memory.materialReservationOperationId().orElseThrow().equals(operationId),
                "rejected release detached durable authority");
        require(terminalCallbacks.get() == 0, "rejected release fired terminal callback");

        RetainedTerminalClaimRelease.PollResult released = gate.poll();
        require(released.status() == RetainedTerminalClaimRelease.Status.RELEASED,
                "manager retry did not reach durable release");
        terminalCallbacks.incrementAndGet();
        outboxDispatches.incrementAndGet();
        shutdownTerminalization.complete(null);
        // Background work gets real time (30 s), not a fixed number of 1 ms waits: a loaded machine is not a failure.
        for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                System.nanoTime() - waitDeadline < 0 && storeCloses.get() == 0; ) Thread.sleep(1L);
        require(memory.materialReservationOperationId().isEmpty(),
                "released authority remained attached");
        require(terminalCallbacks.get() == 1 && outboxDispatches.get() == 1,
                "released path did not deliver callback/outbox exactly once");
        require(storeCloses.get() == 1,
                "store did not close once after terminal claim/callback delivery completed");
    }

    static void productionSinkReleasesRestartedOrphanAndWithholdsCallbackAcrossFaults()
            throws Exception {
        Path root = Files.createTempDirectory("retained-terminal-production-sink-");
        UUID operationId = UUID.randomUUID();
        ChainTicket orphaned = ChainTicketStoreSelfTest.fixture(ChainTicketState.ORPHANED,
                operationId, UUID.randomUUID(), 1_700_000_086_400L, false);
        try {
            try (ChainTicketStore initial = store(root, RecoveryFaultInjector.NONE)) {
                require(await(initial.createAsync(orphaned,
                        new OperationMutationGate(operationId))).committed(),
                        "orphaned production-sink fixture create failed");
            }

            RecoveryFaultInjector.OneShot faults = new RecoveryFaultInjector.OneShot(
                    java.util.EnumSet.of(
                            RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS,
                            RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS));
            ChainTicket released;
            try (ChainTicketStore restarted = store(root, faults)) {
                require(await(restarted.loadAtStartupAsync()).success(),
                        "restarted orphan ticket did not load");
                ChainTicket retained = restarted.get(operationId).orElseThrow();
                require(PersistedClaimMaintenancePolicy.requiresMaintenance(
                                retained, false),
                        "manager skipped retained orphan claims after restart");
                AtomicReference<OperationMutationGate> liveGate = new AtomicReference<>(
                        new OperationMutationGate(operationId));
                RetainedClaimMutationGate mutationGate = new RetainedClaimMutationGate(
                        operationId, liveGate::get);
                TicketClaimMutationSink sink = new TicketClaimMutationSink(
                        restarted, operationId, mutationGate::current, ignored -> { });
                AgenticExecutionMemory memory = new AgenticExecutionMemory();
                memory.installDurableMaterialReservations(operationId,
                        open(operationId, retained.claims().desiredClaims(), sink));
                RetainedTerminalClaimRelease releaseGate =
                        new RetainedTerminalClaimRelease(memory, operationId);
                AtomicInteger callbacks = new AtomicInteger();
                AtomicInteger outboxDispatches = new AtomicInteger();
                AtomicBoolean callbackDelivered = new AtomicBoolean();
                AtomicBoolean outboxDispatched = new AtomicBoolean();

                RetainedTerminalClaimRelease.PollResult rejected = releaseGate.poll();
                require(rejected.status() == RetainedTerminalClaimRelease.Status.REJECTED
                                && rejected.firstRejection(),
                        "before-terminal-claim fault did not reject the production sink write");
                require(callbacks.get() == 0
                                && memory.materialReservationOperationId().isPresent(),
                        "production callback/authority advanced before durable claim release");
                require(restarted.get(operationId).orElseThrow().claims()
                                .equals(retained.claims()),
                        "before-terminal-claim fault changed retained orphan claims");

                // Coordinator terminal cleanup has now removed the gameplay runtime.  The retained
                // manager Session must keep a same-operation, detached gate alive for the retry.
                liveGate.set(null);
                require(mutationGate.usingDetachedTerminalGate()
                                && mutationGate.current().isClosed(),
                        "terminal maintenance lost its closed authority-bound mutation gate");

                RetainedTerminalClaimRelease.PollResult committed = releaseGate.poll();
                for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                        System.nanoTime() - waitDeadline < 0
                        && committed.status() == RetainedTerminalClaimRelease.Status.PENDING; ) {
                    Thread.sleep(1L);
                    committed = releaseGate.poll();
                }
                require(committed.status() == RetainedTerminalClaimRelease.Status.RELEASED,
                        "production sink retry did not durably release orphan claims: "
                                + committed.status() + "/" + committed.reasonToken());
                deliverTerminalOnce(callbackDelivered, outboxDispatched, callbacks, outboxDispatches);
                deliverTerminalOnce(callbackDelivered, outboxDispatched, callbacks, outboxDispatches);
                require(callbacks.get() == 1 && memory.materialReservationOperationId().isEmpty(),
                        "terminal callback did not wait for production-sink acknowledgement");
                require(outboxDispatches.get() == 1,
                        "terminal retry duplicated or lost outbox dispatch");
                require(faults.observed(RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS)
                                && faults.observed(RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS),
                        "production terminal claim fault boundaries were not both exercised");
                released = restarted.get(operationId).orElseThrow();
                require(released.claims().desiredClaims().stream().allMatch(claim ->
                                claim.lifecycle() == DesiredClaim.DurableLifecycle.RELEASED),
                        "production sink did not publish RELEASED claim lifecycles");
                require(!PersistedClaimMaintenancePolicy.requiresMaintenance(
                                released, false),
                        "manager retained an already released orphan maintenance session");
            }

            try (ChainTicketStore verified = store(root, RecoveryFaultInjector.NONE)) {
                require(await(verified.loadAtStartupAsync()).success(),
                        "released orphan restart verification failed");
                require(verified.get(operationId).orElseThrow().equals(released),
                        "after-terminal-claim fault obscured the durable production-sink release");
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void deliverTerminalOnce(
            AtomicBoolean callbackDelivered,
            AtomicBoolean outboxDispatched,
            AtomicInteger callbacks,
            AtomicInteger outboxDispatches
    ) {
        if (callbackDelivered.compareAndSet(false, true)) callbacks.incrementAndGet();
        if (callbackDelivered.get() && outboxDispatched.compareAndSet(false, true)) {
            outboxDispatches.incrementAndGet();
        }
    }

    private static ClaimBackedReservationService open(UUID operationId, ClaimMutationSink sink) {
        return open(operationId, List.of(), sink);
    }

    private static ClaimBackedReservationService open(
            UUID operationId,
            List<DesiredClaim> desiredClaims,
            ClaimMutationSink sink
    ) {
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, UUID.randomUUID(), desiredClaims,
                new ClaimAllocator(),
                request -> new LiveClaimObservation(request.expectedEpoch(),
                        request.requiredCustodies().stream().map(identity ->
                                new LiveClaimObservation.CustodyContext(identity,
                                        LiveClaimObservation.ContextState.AVAILABLE,
                                        "live_observed")).toList(), List.of()),
                request -> DebitGuard.Decision.authorized(),
                command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.REJECTED, List.of(), "unused_mutation"),
                sink, true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "fixture durable authority did not open");
        return opened.service();
    }

    private static ChainTicketStore store(Path root, RecoveryFaultInjector faults) {
        return new ChainTicketStore(root, Runnable::run, faults,
                () -> 1_700_000_086_401L, "terminal-release-selftest", ticket -> null);
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static final class SequencedReleaseSink implements ClaimMutationSink {
        private final CompletableFuture<WriteResult> first = new CompletableFuture<>();
        private int releaseWrites;

        @Override public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> advanceIntent(
                EffectIntent expected, EffectIntent next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaim(
                DesiredClaim expected, DesiredClaim next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected, List<DesiredClaim> next) {
            releaseWrites++;
            return releaseWrites == 1 ? first : CompletableFuture.completedFuture(WriteResult.stored());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
