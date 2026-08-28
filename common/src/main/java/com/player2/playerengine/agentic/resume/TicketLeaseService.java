package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Persisted cash-in lease operations; only PENDING_CASH_IN can enter VALIDATING. */
public final class TicketLeaseService {
    public static final long MAX_LEASE_MS = 30_000L;

    private final OperationExecutionRegistry liveOwners;
    private final RecoveryFaultInjector faults;

    public TicketLeaseService(OperationExecutionRegistry liveOwners, RecoveryFaultInjector faults) {
        this.liveOwners = Objects.requireNonNull(liveOwners, "liveOwners");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    public CompletionStage<TicketMutationResult> acquireCashInAsync(
            ChainTicketStore store,
            UUID operationId,
            ChainTicketStore.ExpectedVersion expected,
            UUID coordinatorId,
            long nowEpochMs,
            long leaseDurationMs,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(coordinatorId, "coordinatorId");
        Objects.requireNonNull(gate, "gate");
        if (leaseDurationMs < 1L || leaseDurationMs > MAX_LEASE_MS) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_duration_invalid");
        }
        ChainTicket current = store.get(operationId).orElse(null);
        if (current == null || current.state() != ChainTicketState.PENDING_CASH_IN
                || (current.ownership().leaseOwner() != null
                        && current.ownership().leaseExpiryEpochMs() > nowEpochMs)) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_not_eligible");
        }
        if (liveOwners.hasOwner(operationId)) {
            return rejected(operationId, TicketMutationResult.Status.LIVE_OWNER_PRESENT,
                    "live_owner_present");
        }
        try {
            faults.at(RecoveryFaultInjector.Hook.BEFORE_LEASE_ACQUIRE, expected.recordNonce());
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_acquire_fault");
        }
        return store.compareAndSetAsync(operationId, expected,
                (ticket, nextNonce) -> ticket.advanceStateAndLease(
                        ChainTicketState.VALIDATING,
                        coordinatorId,
                        Math.addExact(nowEpochMs, leaseDurationMs),
                        nextNonce),
                gate).thenApply(result -> {
                    if (result.committed()) {
                        try {
                            faults.at(RecoveryFaultInjector.Hook.AFTER_LEASE_ACQUIRE,
                                    result.publishedTicket().recordNonce());
                        } catch (RecoveryFaultInjector.InjectedFault afterDurableLease) {
                            // Durable lease remains authoritative and safely expires.
                        }
                    }
                    return result;
                });
    }

    public CompletionStage<TicketMutationResult> markNoDeficitResumeReadyAsync(
            ChainTicketStore store,
            UUID operationId,
            ChainTicketStore.ExpectedVersion expected,
            UUID coordinatorId,
            long nowEpochMs,
            OperationMutationGate gate
    ) {
        ChainTicket ticket = store.get(operationId).orElse(null);
        if (!validLease(ticket, coordinatorId, expected.recordNonce(), nowEpochMs)
                || ticket.state() != ChainTicketState.VALIDATING) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_not_eligible");
        }
        return store.compareAndSetAsync(operationId, expected,
                (current, nextNonce) -> current.advanceState(ChainTicketState.RESUME_READY, nextNonce), gate);
    }

    /** State-only cash-in shell. Main integration installs the task and opens the gate after this commit. */
    public CompletionStage<TicketMutationResult> commitNoDeficitRunningAsync(
            ChainTicketStore store,
            UUID operationId,
            ChainTicketStore.ExpectedVersion expected,
            UUID coordinatorId,
            long nowEpochMs,
            OperationExecutionRegistry.LiveOwner liveOwner,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(liveOwner, "liveOwner");
        ChainTicket ticket = store.get(operationId).orElse(null);
        if (!validLease(ticket, coordinatorId, expected.recordNonce(), nowEpochMs)
                || ticket.state() != ChainTicketState.RESUME_READY || !gate.isClosed()
                || !operationId.equals(liveOwner.operationId())
                || !liveOwners.owner(operationId).filter(liveOwner::equals).isPresent()
                || ticket.checkpoint().current() == null
                || !ticket.checkpoint().current().attemptId().equals(liveOwner.attemptId())) {
            return rejected(operationId, TicketMutationResult.Status.LIVE_OWNER_PRESENT,
                    "running_owner_invalid");
        }
        return store.compareAndSetAsync(operationId, expected,
                (current, nextNonce) -> current.advanceState(ChainTicketState.RUNNING, nextNonce), gate);
    }

    public CompletionStage<TicketMutationResult> releaseAsync(
            ChainTicketStore store,
            UUID operationId,
            ChainTicketStore.ExpectedVersion expected,
            UUID coordinatorId,
            long nowEpochMs,
            OperationMutationGate gate
    ) {
        ChainTicket ticket = store.get(operationId).orElse(null);
        if (!validLease(ticket, coordinatorId, expected.recordNonce(), nowEpochMs)) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_not_eligible");
        }
        try {
            faults.at(RecoveryFaultInjector.Hook.BEFORE_LEASE_RELEASE, expected.recordNonce());
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            return rejected(operationId, TicketMutationResult.Status.LEASE_NOT_ELIGIBLE,
                    "lease_release_fault");
        }
        return store.compareAndSetAsync(operationId, expected,
                (current, nextNonce) -> current.journalLease(null, 0L, nextNonce), gate)
                .thenApply(result -> {
                    if (result.committed()) {
                        try {
                            faults.at(RecoveryFaultInjector.Hook.AFTER_LEASE_RELEASE,
                                    result.publishedTicket().recordNonce());
                        } catch (RecoveryFaultInjector.InjectedFault afterDurableRelease) {
                            // Durable release is already authoritative.
                        }
                    }
                    return result;
                });
    }

    private static boolean validLease(
            ChainTicket ticket,
            UUID coordinatorId,
            UUID expectedNonce,
            long nowEpochMs
    ) {
        return ticket != null && coordinatorId.equals(ticket.ownership().leaseOwner())
                && expectedNonce.equals(ticket.recordNonce())
                && ticket.ownership().leaseExpiryEpochMs() > nowEpochMs;
    }

    private static CompletionStage<TicketMutationResult> rejected(
            UUID operationId,
            TicketMutationResult.Status status,
            String reasonToken
    ) {
        return CompletableFuture.completedFuture(
                TicketMutationResult.rejected(status, operationId, reasonToken));
    }
}
