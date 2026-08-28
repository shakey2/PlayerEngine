package com.player2.playerengine.agentic.resume;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Server-thread operation registry that freezes exactly one reservation authority before side effects. */
public final class ClaimAuthorityRegistry {

    private final Map<UUID, AuthorityLease> selections = new HashMap<>();
    private long nextGeneration = 1L;

    public synchronized SelectionResult select(
            UUID operationId,
            UUID authorityId,
            ReservationMode mode
    ) {
        operationId = RecoveryIds.require(operationId, "operationId");
        authorityId = RecoveryIds.require(authorityId, "authorityId");
        Objects.requireNonNull(mode, "mode");
        AuthorityLease existing = selections.get(operationId);
        if (existing != null) {
            SelectionStatus status = existing.mode() != mode
                    ? SelectionStatus.MODE_CONFLICT
                    : SelectionStatus.AUTHORITY_ALREADY_SELECTED;
            return new SelectionResult(status, existing);
        }
        if (nextGeneration == Long.MAX_VALUE) {
            return new SelectionResult(SelectionStatus.GENERATION_EXHAUSTED, null);
        }
        AuthorityLease selected = new AuthorityLease(
                operationId, authorityId, mode, nextGeneration++);
        selections.put(operationId, selected);
        return new SelectionResult(SelectionStatus.SELECTED, selected);
    }

    public synchronized boolean owns(AuthorityLease lease) {
        Objects.requireNonNull(lease, "lease");
        return lease.equals(selections.get(lease.operationId()));
    }

    public synchronized ReleaseResult release(AuthorityLease lease) {
        Objects.requireNonNull(lease, "lease");
        if (!owns(lease)) return new ReleaseResult(ReleaseStatus.NOT_OWNER, null);
        selections.remove(lease.operationId());
        return new ReleaseResult(ReleaseStatus.RELEASED, lease);
    }

    public synchronized Optional<AuthorityLease> selected(UUID operationId) {
        return Optional.ofNullable(selections.get(RecoveryIds.require(operationId, "operationId")));
    }

    public enum ReservationMode {
        LEGACY_AGGREGATE,
        DURABLE_CLAIMS
    }

    public enum SelectionStatus {
        SELECTED,
        AUTHORITY_ALREADY_SELECTED,
        MODE_CONFLICT,
        GENERATION_EXHAUSTED
    }

    public record AuthorityLease(
            UUID operationId,
            UUID authorityId,
            ReservationMode mode,
            long generation
    ) {
        public AuthorityLease {
            operationId = RecoveryIds.require(operationId, "operationId");
            authorityId = RecoveryIds.require(authorityId, "authorityId");
            Objects.requireNonNull(mode, "mode");
            if (generation < 1L) throw new IllegalArgumentException("authority generation must be positive");
        }
    }

    public record SelectionResult(SelectionStatus status, AuthorityLease lease) {
        public SelectionResult {
            Objects.requireNonNull(status, "status");
            if ((status == SelectionStatus.GENERATION_EXHAUSTED) != (lease == null)) {
                throw new IllegalArgumentException("authority selection result/lease mismatch");
            }
        }

        public boolean selectedNow() {
            return status == SelectionStatus.SELECTED;
        }
    }

    public enum ReleaseStatus {
        RELEASED,
        NOT_OWNER
    }

    public record ReleaseResult(ReleaseStatus status, AuthorityLease lease) {
        public ReleaseResult {
            Objects.requireNonNull(status, "status");
        }
    }
}
