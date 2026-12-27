package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Per-operation gate; closing is immediate, opening requires an exact durable/live permit. */
public final class OperationMutationGate {
    private final UUID operationId;
    private long generation;
    private boolean closed = true;
    private OpenPermit openPermit;

    public OperationMutationGate(UUID operationId) {
        this.operationId = Objects.requireNonNull(operationId, "operationId");
    }

    public synchronized GateToken close() {
        closed = true;
        openPermit = null;
        generation = Math.addExact(generation, 1L);
        return new GateToken(operationId, generation, UUID.randomUUID());
    }

    /** Prospective generation of the next synchronous close, captured before write submission. */
    public synchronized long nextCloseGeneration() {
        return Math.addExact(generation, 1L);
    }

    /** True only while no open/close transition has happened after the captured generation. */
    public synchronized boolean isCurrentGeneration(long expectedGeneration) {
        return generation == expectedGeneration;
    }

    /** Atomically closes only the exact generation a pending acknowledgement is allowed to rearm. */
    synchronized GateToken closeIfGeneration(long expectedGeneration) {
        if (generation != expectedGeneration) return null;
        return close();
    }

    public synchronized boolean tryOpen(GateToken token, OpenPermit permit, RecoveryFaultInjector faults) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(faults, "faults");
        if (!closed || !operationId.equals(token.operationId()) || token.generation() != generation
                || !operationId.equals(permit.operationId()) || !permit.durableAcknowledged()
                || !permit.state().isMutating() || permit.recordRevision() < 1L
                || permit.leaseOwner() == null || permit.leaseNonce() == null
                || permit.liveOwnerToken() == null || permit.attemptId() == null) {
            return false;
        }
        try {
            faults.at(RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN, permit.attemptId());
            openPermit = permit;
            closed = false;
            faults.at(RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN, permit.attemptId());
            return true;
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            closed = true;
            openPermit = null;
            return false;
        }
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized boolean authorizes(UUID leaseNonce, UUID liveOwnerToken, UUID attemptId) {
        return !closed && openPermit != null
                && openPermit.leaseNonce().equals(leaseNonce)
                && openPermit.liveOwnerToken().equals(liveOwnerToken)
                && openPermit.attemptId().equals(attemptId);
    }

    public UUID operationId() {
        return operationId;
    }

    public record GateToken(UUID operationId, long generation, UUID nonce) {
        public GateToken {
            Objects.requireNonNull(operationId, "operationId");
            if (generation < 1L) throw new IllegalArgumentException("gate generation must be positive");
            Objects.requireNonNull(nonce, "nonce");
        }
    }

    public record OpenPermit(
            UUID operationId,
            ChainTicketState state,
            long recordRevision,
            UUID leaseOwner,
            UUID leaseNonce,
            UUID liveOwnerToken,
            UUID attemptId,
            boolean durableAcknowledged
    ) {
        public OpenPermit {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(state, "state");
            if (recordRevision < 0L) throw new IllegalArgumentException("negative record revision");
        }

        public static OpenPermit from(
                ChainTicket ticket,
                OperationExecutionRegistry.LiveOwner liveOwner,
                long nowEpochMs,
                boolean durableAcknowledged
        ) {
            Objects.requireNonNull(ticket, "ticket");
            Objects.requireNonNull(liveOwner, "liveOwner");
            if (!ticket.operationId().equals(liveOwner.operationId())
                    || !ticket.identity().executionId().equals(liveOwner.executionId())
                    || !ticket.state().isMutating()
                    || ticket.checkpoint().current() == null
                    || !ticket.checkpoint().current().attemptId().equals(liveOwner.attemptId())
                    || ticket.ownership().leaseOwner() == null
                    || ticket.ownership().leaseExpiryEpochMs() <= nowEpochMs
                    || nowEpochMs >= ticket.budget().absoluteHardDeadlineEpochMs()
                    || nowEpochMs >= ticket.checkpoint().current().hardDeadlineEpochMs()
                    || nowEpochMs >= ticket.recovery().retryBudget().originalHardDeadlineEpochMs()
                    || ticket.checkpoint().current().remainingActiveTickBudget() == 0L
                    || ticket.recovery().retryBudget().remainingActiveTickBudget() == 0L) {
                throw new IllegalArgumentException("ticket/live owner permit mismatch");
            }
            return new OpenPermit(ticket.operationId(), ticket.state(), ticket.recordRevision(),
                    ticket.ownership().leaseOwner(), ticket.recordNonce(), liveOwner.ownerToken(),
                    liveOwner.attemptId(), durableAcknowledged);
        }
    }
}
