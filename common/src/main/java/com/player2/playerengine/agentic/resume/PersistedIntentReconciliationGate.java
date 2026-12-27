package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Pollable fail-closed gate for ticket-decoded debit and credit intents before lineage adoption. */
public final class PersistedIntentReconciliationGate {

    private final List<ClaimBackedReservationService.DecodedIntentReconciliation> debits;
    private final List<ClaimBackedReservationService.CreditOperation> credits;

    public PersistedIntentReconciliationGate(
            ClaimBackedReservationService authority,
            List<EffectIntent> debitIntents,
            List<CreditIntent> creditIntents,
            Function<EffectIntent, EffectIntentReconciler> debitReconcilers,
            Function<CreditIntent, ClaimBackedReservationService.CreditIntentReconciler> creditReconcilers
    ) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(debitIntents, "debitIntents");
        Objects.requireNonNull(creditIntents, "creditIntents");
        Objects.requireNonNull(debitReconcilers, "debitReconcilers");
        Objects.requireNonNull(creditReconcilers, "creditReconcilers");
        if (debitIntents.size() > RecoverySchema.MAX_RECEIPTS
                || creditIntents.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("persisted intent count out of bounds");
        }
        List<ClaimBackedReservationService.DecodedIntentReconciliation> debitOperations =
                new ArrayList<>();
        for (EffectIntent intent : debitIntents) {
            EffectIntentReconciler reconciler = intent.state() == EffectIntent.State.PREPARED
                    ? Objects.requireNonNull(debitReconcilers.apply(intent), "debit reconciler")
                    : ignored -> new EffectIntentReconciler.Decision(
                    EffectIntentReconciler.Outcome.NOT_APPLIED, List.of(), "reconciler_not_required");
            debitOperations.add(authority.beginDecodedIntentReconciliation(intent, reconciler));
        }
        List<ClaimBackedReservationService.CreditOperation> creditOperations = new ArrayList<>();
        for (CreditIntent intent : creditIntents) {
            ClaimBackedReservationService.CreditIntentReconciler reconciler =
                    intent.state() == CreditIntent.State.PREPARED
                            ? Objects.requireNonNull(creditReconcilers.apply(intent), "credit reconciler")
                            : ignored -> new ClaimBackedReservationService.CreditMutationResult(
                            ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                            "reconciler_not_required");
            creditOperations.add(authority.beginReconcileCredit(intent, reconciler));
        }
        this.debits = List.copyOf(debitOperations);
        this.credits = List.copyOf(creditOperations);
    }

    public PollResult poll() {
        GateStatus aggregate = GateStatus.CLEAR;
        String reason = "persisted_intents_reconciled";
        for (ClaimBackedReservationService.DecodedIntentReconciliation operation : debits) {
            ClaimBackedReservationService.DebitPoll poll = operation.poll();
            if (poll.status() == ClaimBackedReservationService.DebitPollStatus.PENDING) {
                aggregate = combine(aggregate, GateStatus.PENDING);
                reason = poll.reasonToken();
                continue;
            }
            GateStatus status = debitStatus(poll.result().status());
            aggregate = combine(aggregate, status);
            if (status != GateStatus.CLEAR) reason = poll.result().reasonToken();
        }
        for (ClaimBackedReservationService.CreditOperation operation : credits) {
            ClaimBackedReservationService.CreditPoll poll = operation.poll();
            if (poll.status() == ClaimBackedReservationService.CreditPollStatus.PENDING) {
                aggregate = combine(aggregate, GateStatus.PENDING);
                reason = poll.reasonToken();
                continue;
            }
            GateStatus status = creditStatus(poll.result().status());
            aggregate = combine(aggregate, status);
            if (status != GateStatus.CLEAR) reason = poll.result().reasonToken();
        }
        return new PollResult(aggregate, reason);
    }

    private static GateStatus debitStatus(DebitResult.Status status) {
        return switch (status) {
            case SUCCESS, PARTIAL_SUCCESS, NO_EFFECT_RECONCILED, ALREADY_RECONCILED -> GateStatus.CLEAR;
            case WAITING_CONTEXT -> GateStatus.WAITING_CONTEXT;
            case APPLIED_PENDING_RECONCILIATION, RECONCILE_PERSIST_FAILED,
                    PREPARE_PERSIST_FAILED -> GateStatus.RETRYABLE;
            default -> GateStatus.BLOCKED;
        };
    }

    private static GateStatus creditStatus(ClaimBackedReservationService.CreditStatus status) {
        return switch (status) {
            case SUCCESS, NO_EFFECT_RECONCILED, ALREADY_RECONCILED -> GateStatus.CLEAR;
            case WAITING_CONTEXT -> GateStatus.WAITING_CONTEXT;
            case APPLIED_PENDING_RECONCILIATION, RECONCILE_PERSIST_FAILED,
                    PREPARE_PERSIST_FAILED -> GateStatus.RETRYABLE;
            default -> GateStatus.BLOCKED;
        };
    }

    private static GateStatus combine(GateStatus left, GateStatus right) {
        return left.ordinal() >= right.ordinal() ? left : right;
    }

    public enum GateStatus {
        CLEAR,
        PENDING,
        RETRYABLE,
        WAITING_CONTEXT,
        BLOCKED
    }

    public record PollResult(GateStatus status, String reasonToken) {
        public PollResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "intent gate reason");
        }

        public boolean clearForAdoption() {
            return status == GateStatus.CLEAR;
        }
    }
}
