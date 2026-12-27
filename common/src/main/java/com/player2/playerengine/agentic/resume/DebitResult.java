package com.player2.playerengine.agentic.resume;

import java.util.Objects;

/** Typed result of claim-owned debit or decoded-intent reconciliation. */
public record DebitResult(
        Status status,
        long requestedUnits,
        long appliedUnits,
        String reasonToken,
        EffectIntent intent,
        ReconciliationReport report
) {

    public DebitResult {
        Objects.requireNonNull(status, "status");
        RecoverySchema.requireUnits(requestedUnits, "debit requested units");
        RecoverySchema.requireUnits(appliedUnits, "debit applied units");
        if (appliedUnits > requestedUnits
                && status != Status.APPLIED_PENDING_RECONCILIATION
                && status != Status.AMBIGUOUS) {
            throw new IllegalArgumentException("only an unresolved/ambiguous debit may report over-application");
        }
        reasonToken = RecoverySchema.requireToken(reasonToken, "debit result reason");
    }

    public boolean mutationMayHaveOccurred() {
        return appliedUnits > 0L
                || status == Status.APPLIED_PENDING_RECONCILIATION
                || status == Status.RECONCILE_PERSIST_FAILED;
    }

    public enum Status {
        SUCCESS,
        PARTIAL_SUCCESS,
        ALREADY_RECONCILED,
        NO_EFFECT_RECONCILED,
        UNKNOWN_CLAIM,
        WRONG_OPERATION,
        WRONG_STEP,
        INVALID_LIFECYCLE,
        INVALID_AMOUNT,
        AUTHORITY_LOST,
        GUARD_REJECTED,
        RECOUNT_FAILED,
        STALE_EPOCH,
        WAITING_CONTEXT,
        AMBIGUOUS,
        DEFICIT,
        STALE_DIGEST,
        PREPARE_PERSIST_FAILED,
        MUTATION_REJECTED,
        APPLIED_PENDING_RECONCILIATION,
        RECONCILE_PERSIST_FAILED
    }
}
