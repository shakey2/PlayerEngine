package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ChainTicketStoreSelfTest;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.TicketMutationResult;
import com.player2.playerengine.agentic.resume.TicketOutboxDispatcher;
import com.player2.playerengine.commands.ChainTicketCommandService;
import com.player2.playerengine.commands.ChainTicketCommandService.ActorContext;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionAssessment;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionBlocker;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionConfirmation;
import com.player2.playerengine.commands.ChainTicketCommandService.AdoptionOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.BoundedTicketView;
import com.player2.playerengine.commands.ChainTicketCommandService.CancelOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.CancelRequest;
import com.player2.playerengine.commands.ChainTicketCommandService.CommandReply;
import com.player2.playerengine.commands.ChainTicketCommandService.OutboxAcknowledgement;
import com.player2.playerengine.commands.ChainTicketCommandService.OverrideAuditToken;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssessment;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotConfirmation;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotOutcome;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeAccess;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeStartupState;
import com.player2.playerengine.commands.ChainTicketCommandService.TerminalReason;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.commands.RecoveryCommandNonceStore;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Cold-start regression: persisted recovery state must not depend on accepting a new plan. */
public final class ColdStartRecoveryManagerSelfTest {
    private static final long NOW = 1_700_000_090_000L;

    private ColdStartRecoveryManagerSelfTest() {}

    public static void runAll() throws Exception {
        firstGlobalTickLoadsPersistedTicketsAndStartsRetainedOutboxRecovery();
    }

    static void firstGlobalTickLoadsPersistedTicketsAndStartsRetainedOutboxRecovery()
            throws Exception {
        Path root = Files.createTempDirectory("cold-start-recovery-manager-");
        UUID orphanedOperation = UUID.randomUUID();
        UUID terminalOperation = UUID.randomUUID();
        try {
            ChainTicket orphaned = ChainTicketStoreSelfTest.fixture(
                    ChainTicketState.ORPHANED, orphanedOperation, UUID.randomUUID(), NOW, false);
            ChainTicket terminal = ChainTicketStoreSelfTest.fixture(
                    ChainTicketState.SUCCEEDED, terminalOperation, UUID.randomUUID(), NOW, false);
            TicketOutboxDispatcher dispatcher = new TicketOutboxDispatcher();
            TicketOutboxDispatcher.DeliveryRecord pending = terminal.completion().delivery();
            TicketOutboxDispatcher.DeliveryRecord attempting = dispatcher.poll(pending, NOW + 1L).candidate();
            terminal = terminal.withOutboxDelivery(pending, attempting, UUID.randomUUID());
            try (ChainTicketStore initial = store(root, Runnable::run)) {
                require(await(initial.createAsync(orphaned,
                        new OperationMutationGate(orphanedOperation))).committed(),
                        "orphaned cold-start fixture was not persisted");
                require(await(initial.createAsync(terminal,
                        new OperationMutationGate(terminalOperation))).committed(),
                        "retained outbox fixture was not persisted");
            }

            ControlledExecutor acknowledgements = new ControlledExecutor();
            ChainTicketStore restarted = store(root, acknowledgements);
            RecoveryServerRuntimeRegistry<Object, ColdManager> runtimes =
                    new RecoveryServerRuntimeRegistry<>();
            Object server = new Object();
            AtomicInteger creations = new AtomicInteger();
            ColdManager manager = runtimes.establish(server, ignored -> {
                creations.incrementAndGet();
                return new ColdManager(restarted);
            });
            require(manager != null && creations.get() == 1,
                    "first global tick did not establish exactly one recovery manager");

            ChainTicketCommandService commands = new ChainTicketCommandService(
                    manager.runtime, new RecoveryCommandNonceStore(), () -> NOW + 100L, false);
            ActorContext owner = ActorContext.player(
                    orphaned.identity().ownerUuid(), 0, orphaned.identity().dimensionId());
            CommandReply loading = commands.list(owner);
            require(!loading.success()
                            && loading.messages().get(0).key()
                            .equals("message.playerengine.recovery.startup_pending"),
                    "commands did not expose typed startup-pending state while load acknowledgement waited");

            acknowledgements.runNext(5L, TimeUnit.SECONDS);
            require(await(manager.startup.completion()).success()
                            && manager.startup.status() == RecoveryManagerStartup.Status.READY,
                    "cold-start ticket disposition did not become ready");
            require(manager.outboxRecoveryStarts.get() == 1
                            && manager.outboxRecovery != null
                            && !manager.outboxRecovery.toCompletableFuture().isDone(),
                    "retained restart outbox processing did not start and remain acknowledgement-bound");
            require(restarted.get(orphanedOperation).orElseThrow().state() == ChainTicketState.ORPHANED,
                    "startup disposition did not retain the orphaned ticket");
            require(commands.list(owner).success(), "orphaned ticket list was unreachable after startup");
            require(commands.inspect(owner, orphanedOperation).success(),
                    "orphaned ticket inspect was unreachable after startup");
            require(commands.prepareAdoption(owner, orphanedOperation).success()
                            && manager.runtime.prepareAdoptionCalls.get() == 1,
                    "orphaned ticket adoption prepare was unreachable after startup");

            acknowledgements.runNext(5L, TimeUnit.SECONDS);
            await(manager.outboxRecovery);
            runtimes.stop(server, manager);
            manager.close();
            require(runtimes.establish(server, ignored -> {
                creations.incrementAndGet();
                return manager;
            }) == null && creations.get() == 1,
                    "global tick recreated the recovery manager after shutdown");
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("ColdStartRecoveryManagerSelfTest: all checks passed");
    }

    private static ChainTicketStore store(Path root, Executor acknowledgements) {
        return new ChainTicketStore(root, acknowledgements, RecoveryFaultInjector.NONE,
                () -> NOW, "cold-start-manager-selftest", ticket -> null);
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

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ColdManager implements AutoCloseable {
        private final ChainTicketStore store;
        private final TicketOutboxDispatcher outbox = new TicketOutboxDispatcher();
        private final AtomicInteger outboxRecoveryStarts = new AtomicInteger();
        private final StoreRuntime runtime = new StoreRuntime(this);
        private final RecoveryManagerStartup startup;
        private volatile CompletionStage<TicketMutationResult> outboxRecovery;
        private volatile boolean closed;

        private ColdManager(ChainTicketStore store) {
            this.store = store;
            startup = RecoveryManagerStartup.begin(store, () -> !closed, this::recoverOutboxes);
        }

        private void recoverOutboxes() {
            for (ChainTicket ticket : store.snapshot()) {
                if (!ticket.state().isTerminal() || !ticket.completion().isDurablyComplete()) continue;
                TicketOutboxDispatcher.DeliveryRecord persisted = ticket.completion().delivery();
                TicketOutboxDispatcher.DeliveryRecord recovered = outbox.recoverAfterRestart(persisted);
                if (persisted.equals(recovered)) continue;
                outboxRecoveryStarts.incrementAndGet();
                outboxRecovery = store.updateOutboxDeliveryAsync(
                        ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket), persisted, recovered);
            }
        }

        @Override public void close() {
            closed = true;
            store.close();
        }
    }

    private static final class StoreRuntime implements RuntimeAccess {
        private final ColdManager manager;
        private final AtomicInteger prepareAdoptionCalls = new AtomicInteger();

        private StoreRuntime(ColdManager manager) {
            this.manager = manager;
        }

        @Override public boolean available() {
            return startupState() == RuntimeStartupState.READY;
        }

        @Override public RuntimeStartupState startupState() {
            return switch (manager.startup.status()) {
                case LOADING -> RuntimeStartupState.STARTUP_PENDING;
                case READY -> RuntimeStartupState.READY;
                case FAILED -> RuntimeStartupState.UNAVAILABLE;
            };
        }

        @Override public List<BoundedTicketView> listBoundedTickets() {
            return manager.store.snapshot().stream().map(StoreRuntime::view).toList();
        }

        @Override public Optional<BoundedTicketView> findBoundedTicket(UUID operationId) {
            return manager.store.get(operationId).map(StoreRuntime::view);
        }

        @Override public void recordOverride(OverrideAuditToken auditToken) { }

        @Override public CancelOutcome cancelTerminalAfterGateClose(CancelRequest request) {
            throw new UnsupportedOperationException("cold-start read-only fixture");
        }

        @Override public AdoptionAssessment prepareAdoptionReadOnly(
                UUID operationId,
                ActorContext actor
        ) {
            prepareAdoptionCalls.incrementAndGet();
            ChainTicket ticket = manager.store.get(operationId).orElseThrow();
            return new AdoptionAssessment(operationId, ticket.identity().ownerUuid(), true, true,
                    true, actor.worldId(), true, true, AdoptionBlocker.NONE,
                    ticket.recordRevision(), NOW + 60_000L);
        }

        @Override public AdoptionOutcome confirmAdoptionNewLineage(AdoptionConfirmation confirmation) {
            throw new UnsupportedOperationException("cold-start read-only fixture");
        }

        @Override public PilotAssessment preparePilotReadOnly(PilotFixture fixture, ActorContext actor) {
            throw new UnsupportedOperationException("cold-start read-only fixture");
        }

        @Override public PilotOutcome confirmPilot(PilotConfirmation confirmation) {
            throw new UnsupportedOperationException("cold-start read-only fixture");
        }

        private static BoundedTicketView view(ChainTicket ticket) {
            return new BoundedTicketView(ticket.operationId(), ticket.identity().ownerUuid(),
                    ticket.botUuid(), TicketState.valueOf(ticket.state().name()),
                    "step_0", "step_0", "cold_start", ticket.claims().desiredClaims().size(),
                    0L, 0L, List.of(), "none", List.of(), List.of(),
                    0, 0, 0L, 30_000L, TerminalReason.NONE,
                    OutboxAcknowledgement.PENDING,
                    ticket.state() == ChainTicketState.ORPHANED
                            ? AdoptionBlocker.NONE : AdoptionBlocker.NOT_ORPHANED);
        }
    }

    private static final class ControlledExecutor implements Executor {
        private final ArrayDeque<Runnable> pending = new ArrayDeque<>();

        @Override public synchronized void execute(Runnable command) {
            pending.addLast(command);
            notifyAll();
        }

        void runNext(long timeout, TimeUnit unit) throws InterruptedException {
            long remainingNanos = unit.toNanos(timeout);
            long deadline = System.nanoTime() + remainingNanos;
            Runnable next;
            synchronized (this) {
                while (pending.isEmpty() && remainingNanos > 0L) {
                    TimeUnit.NANOSECONDS.timedWait(this, remainingNanos);
                    remainingNanos = deadline - System.nanoTime();
                }
                if (pending.isEmpty()) throw new AssertionError("timed out waiting for store acknowledgement");
                next = pending.removeFirst();
            }
            next.run();
        }
    }
}
