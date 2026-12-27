package com.player2.playerengine.agentic.resume;

import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Pure ownership/CAS/gate tests; no Minecraft objects or disk access. */
public final class ChainTicketOwnershipSelfTest {
    private ChainTicketOwnershipSelfTest() {}

    public static void runAll() {
        callbackOwnershipFiresOnceEvenWhenCallbackThrows();
        liveExecutionOwnerIsUniqueAndTokenChecked();
        mutationGateRejectsStaleTokensAndFaultsClosed();
    }

    private static void callbackOwnershipFiresOnceEvenWhenCallbackThrows() {
        UUID key = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        CompletionOwnerRegistry registry = new CompletionOwnerRegistry(RecoveryFaultInjector.NONE);
        require(registry.registerInactive(key, outcome -> {
            calls.incrementAndGet();
            throw new IllegalStateException("test callback failure");
        }), "callback registration failed");
        require(!registry.registerInactive(key, ignored -> {}), "duplicate callback registration succeeded");
        require(registry.compareAndSet(key, CompletionOwnerRegistry.OwnerState.INACTIVE,
                        CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attempt)
                == CompletionOwnerRegistry.CasResult.CHANGED, "runner ownership CAS failed");
        require(registry.compareAndSet(key, CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                        CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attempt)
                == CompletionOwnerRegistry.CasResult.STALE, "stale callback CAS succeeded");
        require(registry.compareAndSet(key, CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                        CompletionOwnerRegistry.OwnerState.TICKET_OWNED, attempt)
                == CompletionOwnerRegistry.CasResult.CHANGED, "ticket handoff CAS failed");
        ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                ChainTicketState.SUCCEEDED, "test_success", 1L);
        require(registry.fire(key, CompletionOwnerRegistry.OwnerState.TICKET_OWNED, outcome, attempt)
                == CompletionOwnerRegistry.FireResult.FIRED_CALLBACK_FAILED,
                "throwing callback did not reach stable fired state");
        require(registry.fire(key, CompletionOwnerRegistry.OwnerState.TICKET_OWNED, outcome, attempt)
                == CompletionOwnerRegistry.FireResult.ALREADY_FIRED, "callback fired twice");
        require(calls.get() == 1 && registry.fireCount(key) == 1,
                "callback invocation count was not exactly one");
    }

    private static void liveExecutionOwnerIsUniqueAndTokenChecked() {
        OperationExecutionRegistry registry = new OperationExecutionRegistry(RecoveryFaultInjector.NONE);
        UUID operation = UUID.randomUUID();
        UUID execution = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        OperationExecutionRegistry.AcquireResult first = registry.acquire(operation, execution, attempt);
        require(first.status() == OperationExecutionRegistry.AcquireStatus.ACQUIRED, "live owner not acquired");
        require(registry.acquire(operation, execution, UUID.randomUUID()).status()
                == OperationExecutionRegistry.AcquireStatus.ALREADY_OWNED, "duplicate live owner acquired");
        require(registry.release(operation, UUID.randomUUID(), attempt)
                == OperationExecutionRegistry.ReleaseResult.STALE_TOKEN, "stale live token released owner");
        require(registry.release(operation, first.owner().ownerToken(), attempt)
                == OperationExecutionRegistry.ReleaseResult.RELEASED, "exact live token failed release");
        require(!registry.hasOwner(operation), "live owner survived exact release");
    }

    private static void mutationGateRejectsStaleTokensAndFaultsClosed() {
        UUID operation = UUID.randomUUID();
        ChainTicket baseTicket = ChainTicketStoreSelfTest.fixture(ChainTicketState.RUNNING,
                operation, UUID.randomUUID(), 1L, false);
        ChainTicket ticket = new ChainTicket(baseTicket.identity(), baseTicket.budget(), baseTicket.plan(),
                baseTicket.checkpoint(), baseTicket.claims(), baseTicket.recovery(),
                new ChainTicket.OwnershipGroup(ChainTicketState.RUNNING, 1L,
                        baseTicket.ownership().leaseOwner(), baseTicket.recordNonce(),
                        baseTicket.ownership().leaseExpiryEpochMs(),
                        baseTicket.ownership().completionOwnerKey()), baseTicket.completion());
        OperationExecutionRegistry liveOwners = new OperationExecutionRegistry(RecoveryFaultInjector.NONE);
        OperationExecutionRegistry.LiveOwner liveOwner = liveOwners.acquire(operation,
                ticket.identity().executionId(), ticket.checkpoint().current().attemptId()).owner();
        OperationMutationGate gate = new OperationMutationGate(operation);
        OperationMutationGate.GateToken stale = gate.close();
        OperationMutationGate.GateToken current = gate.close();
        OperationMutationGate.OpenPermit permit = OperationMutationGate.OpenPermit.from(
                ticket, liveOwner, 1L, true);
        require(!gate.tryOpen(stale, permit, RecoveryFaultInjector.NONE), "stale gate token opened mutation");
        require(gate.tryOpen(current, permit, RecoveryFaultInjector.NONE), "valid gate permit did not open");
        require(gate.authorizes(permit.leaseNonce(), permit.liveOwnerToken(), permit.attemptId()),
                "open gate rejected exact ownership tuple");
        gate.close();
        require(!gate.authorizes(permit.leaseNonce(), permit.liveOwnerToken(), permit.attemptId()),
                "closed gate retained authority");

        RecoveryFaultInjector.OneShot fault = new RecoveryFaultInjector.OneShot(
                EnumSet.of(RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN));
        OperationMutationGate.GateToken faultToken = gate.close();
        require(!gate.tryOpen(faultToken, permit, fault) && gate.isClosed(),
                "faulted gate did not fail closed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
