package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Bounded result returned for every ticket create/CAS/write outcome. */
public record TicketMutationResult(
        Status status,
        UUID operationId,
        ChainTicket publishedTicket,
        String reasonToken
) {
    public TicketMutationResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(operationId, "operationId");
        reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        if (status == Status.COMMITTED && publishedTicket == null) {
            throw new IllegalArgumentException("committed mutation requires the published ticket");
        }
        if (publishedTicket != null && !operationId.equals(publishedTicket.operationId())) {
            throw new IllegalArgumentException("mutation result operation mismatch");
        }
    }

    public boolean committed() {
        return status == Status.COMMITTED || status == Status.PRUNED;
    }

    public static TicketMutationResult committed(ChainTicket ticket) {
        return new TicketMutationResult(Status.COMMITTED, ticket.operationId(), ticket, "committed");
    }

    public static TicketMutationResult rejected(Status status, UUID operationId, String reasonToken) {
        if (status == Status.COMMITTED) throw new IllegalArgumentException("use committed factory");
        return new TicketMutationResult(status, operationId, null, reasonToken);
    }

    public enum Status {
        COMMITTED,
        PRUNED,
        NOT_FOUND,
        ALREADY_EXISTS,
        STALE_STATE,
        STALE_REVISION,
        STALE_NONCE,
        ILLEGAL_TRANSITION,
        TERMINAL_IMMUTABLE,
        INVALID_CANDIDATE,
        WORLD_TICKET_CAP,
        BOT_TICKET_CAP,
        WRITE_BARRIER_BUSY,
        WRITE_QUEUE_FULL,
        WRITE_TIMEOUT,
        WRITE_FAILED,
        STORE_CLOSED,
        LEASE_NOT_ELIGIBLE,
        LIVE_OWNER_PRESENT
    }
}
