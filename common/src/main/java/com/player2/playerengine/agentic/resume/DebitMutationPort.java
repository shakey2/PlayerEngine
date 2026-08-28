package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Atomic compare-and-debit port implemented by the platform inventory adapter. */
@FunctionalInterface
public interface DebitMutationPort {

    MutationResult debit(DebitCommand command);

    /** Enriches PREPARED with a bounded exact transfer plan before the intent is durably created. */
    default EffectIntent prepareIntent(DebitCommand command, EffectIntent prepared) {
        return Objects.requireNonNull(prepared, "prepared");
    }

    /**
     * Runs only after APPLIED and claim evidence are durable. Furnace ports use it to authorize,
     * restore, and durably acknowledge their output-slot lock before the task gate can open.
     */
    default CleanupResult cleanupApplied(DebitCommand command) {
        Objects.requireNonNull(command, "command");
        return CleanupResult.notRequired(command.transferJournal());
    }

    record DebitCommand(
            UUID operationId,
            UUID claimId,
            CustodyIdentity custody,
            ResourceSelector selector,
            long amount,
            List<ClaimAllocation.ResourceAmount> authorizedAllocation,
            InventoryDigest expectedDigest,
            CustodyTransferJournal transferJournal
    ) {
        public DebitCommand(UUID operationId, UUID claimId, CustodyIdentity custody,
                            ResourceSelector selector, long amount,
                            List<ClaimAllocation.ResourceAmount> authorizedAllocation,
                            InventoryDigest expectedDigest) {
            this(operationId, claimId, custody, selector, amount, authorizedAllocation,
                    expectedDigest, CustodyTransferJournal.none());
        }

        public DebitCommand {
            operationId = RecoveryIds.require(operationId, "operationId");
            claimId = RecoveryIds.require(claimId, "claimId");
            Objects.requireNonNull(custody, "custody");
            Objects.requireNonNull(selector, "selector").requireBounded();
            RecoverySchema.requireUnits(amount, "debit command amount");
            if (amount == 0L) throw new IllegalArgumentException("debit command amount must be positive");
            Objects.requireNonNull(authorizedAllocation, "authorizedAllocation");
            if (authorizedAllocation.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
                throw new IllegalArgumentException("authorized debit species count out of bounds");
            }
            authorizedAllocation = List.copyOf(authorizedAllocation);
            Objects.requireNonNull(expectedDigest, "expectedDigest");
            if (expectedDigest.freshness() != InventoryDigest.Freshness.FRESH) {
                throw new IllegalArgumentException("debit command requires a fresh digest");
            }
            Objects.requireNonNull(transferJournal, "transferJournal");
        }
    }

    record MutationResult(
            Status status,
            List<ClaimAllocation.ResourceAmount> appliedResources,
            String evidenceToken,
            CustodyTransferJournal transferJournal
    ) {
        public MutationResult(Status status,
                              List<ClaimAllocation.ResourceAmount> appliedResources,
                              String evidenceToken) {
            this(status, appliedResources, evidenceToken, CustodyTransferJournal.none());
        }

        public MutationResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(appliedResources, "appliedResources");
            if (appliedResources.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
                throw new IllegalArgumentException("mutation applied species count out of bounds");
            }
            List<ClaimAllocation.ResourceAmount> sorted = new ArrayList<>(appliedResources);
            sorted.forEach(value -> Objects.requireNonNull(value, "applied resource"));
            sorted.sort(Comparator.comparing(ClaimAllocation.ResourceAmount::resource));
            appliedResources = List.copyOf(sorted);
            evidenceToken = RecoverySchema.requireToken(evidenceToken, "mutation evidence token");
            Objects.requireNonNull(transferJournal, "transferJournal");
            long applied = 0L;
            for (ClaimAllocation.ResourceAmount value : sorted) {
                applied = RecoverySchema.checkedAdd(applied, value.units(), "mutation applied units");
            }
            if ((status == Status.APPLIED) != (applied > 0L)
                    || (status == Status.PROGRESS
                            && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE)) {
                throw new IllegalArgumentException("mutation status/applied quantity mismatch");
            }
            if (status == Status.APPLIED && !transferJournal.complete()) {
                throw new IllegalArgumentException("applied mutation lacks destination receipt");
            }
        }

        public long appliedUnits() {
            long total = 0L;
            for (ClaimAllocation.ResourceAmount value : appliedResources) {
                total = RecoverySchema.checkedAdd(total, value.units(), "mutation applied units");
            }
            return total;
        }
    }

    record CleanupResult(
            CleanupStatus status,
            String evidenceToken,
            CustodyTransferJournal transferJournal
    ) {
        public CleanupResult {
            Objects.requireNonNull(status, "status");
            evidenceToken = RecoverySchema.requireToken(evidenceToken, "cleanup evidence token");
            Objects.requireNonNull(transferJournal, "cleanup transfer journal");
            if (status == CleanupStatus.PROGRESS
                    && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE) {
                throw new IllegalArgumentException("cleanup progress requires a custody journal");
            }
        }

        public static CleanupResult progress(String token, CustodyTransferJournal journal) {
            return new CleanupResult(CleanupStatus.PROGRESS, token, journal);
        }

        public static CleanupResult notRequired(CustodyTransferJournal journal) {
            return new CleanupResult(CleanupStatus.NOT_REQUIRED, "cleanup_not_required", journal);
        }

        public static CleanupResult waiting(String token, CustodyTransferJournal journal) {
            return new CleanupResult(CleanupStatus.WAITING_CONTEXT, token, journal);
        }

        public static CleanupResult rejected(String token, CustodyTransferJournal journal) {
            return new CleanupResult(CleanupStatus.REJECTED, token, journal);
        }
    }

    enum Status {
        APPLIED,
        PROGRESS,
        DIGEST_MISMATCH,
        INSUFFICIENT_STOCK,
        CUSTODY_UNAVAILABLE,
        REJECTED
    }

    enum CleanupStatus {
        PROGRESS,
        NOT_REQUIRED,
        WAITING_CONTEXT,
        REJECTED
    }
}
