package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Per-world owner of the serial coordinator and all same-process ownership registries. */
public final class ChainResumeWorldRuntime {
    private final ChainTicketStore store;
    private final ChainResumeRuntimeRegistry runtimes;
    private final OperationExecutionRegistry liveOwners;
    private final CompletionOwnerRegistry completionOwners;
    private final TicketLeaseService leases;
    private final ChainResumeCoordinator coordinator;

    public ChainResumeWorldRuntime(
            ChainTicketStore store,
            ChainResumeRuntimePort port,
            RecoveryFaultInjector faults
    ) {
        this.store = Objects.requireNonNull(store, "store");
        Objects.requireNonNull(port, "port");
        Objects.requireNonNull(faults, "faults");
        runtimes = new ChainResumeRuntimeRegistry();
        liveOwners = new OperationExecutionRegistry(faults);
        completionOwners = new CompletionOwnerRegistry(faults);
        leases = new TicketLeaseService(liveOwners, faults);
        coordinator = new ChainResumeCoordinator(UUID.randomUUID(), store, port, runtimes,
                liveOwners, completionOwners, leases, faults);
    }

    public CompletionStage<ChainResumeCoordinator.Result> acceptAsync(
            ChainTicket ticket,
            Consumer<ChainTicket.TerminalOutcome> callback,
            long nowEpochMs
    ) {
        return coordinator.acceptAsync(ticket, callback, nowEpochMs);
    }

    /** Reattaches one startup-authenticated retained operation without creating a new lineage. */
    public CompletionStage<ChainResumeCoordinator.Result> reattachOriginalAsync(
            ChainTicket retained,
            Consumer<ChainTicket.TerminalOutcome> callback,
            long nowEpochMs
    ) {
        return coordinator.reattachOriginalAsync(retained, callback, nowEpochMs);
    }

    /** Settles an expired retained ticket through its durable completion outbox, without a fake callback. */
    public CompletionStage<ChainResumeCoordinator.Result> expireRetainedAsync(
            ChainTicket retained,
            long nowEpochMs
    ) {
        return coordinator.expireRetainedAsync(retained, nowEpochMs);
    }

    /** The same for a retained ticket that the player has stopped. */
    public CompletionStage<ChainResumeCoordinator.Result> cancelRetainedAsync(
            ChainTicket retained,
            long nowEpochMs
    ) {
        return coordinator.cancelRetainedAsync(retained, nowEpochMs);
    }

    public CompletionStage<ChainResumeCoordinator.Result> tickAsync(UUID operationId, long nowEpochMs) {
        return coordinator.tickAsync(operationId, nowEpochMs);
    }

    public CompletionStage<ChainResumeCoordinator.Result> beginHandoffAsync(
            UUID operationId,
            String causeToken,
            String reactionKindToken,
            long nowEpochMs
    ) {
        return coordinator.beginHandoffAsync(operationId, causeToken, reactionKindToken, nowEpochMs);
    }

    public CompletionStage<ChainResumeCoordinator.Result> reactionCompletedAsync(UUID operationId) {
        return coordinator.reactionCompletedAsync(operationId);
    }

    public CompletionStage<ChainResumeCoordinator.Result> cashInAsync(UUID operationId, long nowEpochMs) {
        return coordinator.cashInAsync(operationId, nowEpochMs);
    }

    public CompletionStage<ChainResumeCoordinator.Result> cancelAsync(
            UUID operationId,
            String reasonToken,
            long nowEpochMs
    ) {
        return coordinator.cancelAsync(operationId, reasonToken, nowEpochMs);
    }

    public CompletionStage<ChainResumeCoordinator.Result> finalizeCompletingAsync(UUID operationId) {
        return coordinator.finalizeCompletingAsync(operationId);
    }

    public CompletionStage<ChainResumeCoordinator.Result> finalizeTerminalRuntimeAsync(UUID operationId) {
        return coordinator.finalizeTerminalRuntimeAsync(operationId);
    }

    public ChainResumeCoordinator coordinator() { return coordinator; }
    public ChainResumeRuntimeRegistry runtimes() { return runtimes; }
    public OperationExecutionRegistry liveOwners() { return liveOwners; }
    public CompletionOwnerRegistry completionOwners() { return completionOwners; }
    public TicketLeaseService leases() { return leases; }
    public ChainTicketStore store() { return store; }
}
