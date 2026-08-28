package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;

/** Operation-specific live reconciler used whenever a decoded intent was not durably reconciled. */
@FunctionalInterface
public interface EffectIntentReconciler {

    Decision reconcile(EffectIntent intent);

    record Decision(
            Outcome outcome,
            List<ClaimAllocation.ResourceAmount> appliedResources,
            String reasonToken,
            CustodyTransferJournal transferJournal
    ) {
        public Decision(
                Outcome outcome,
                List<ClaimAllocation.ResourceAmount> appliedResources,
                String reasonToken
        ) {
            this(outcome, appliedResources, reasonToken, CustodyTransferJournal.none());
        }

        public Decision {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(appliedResources, "appliedResources");
            if (appliedResources.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
                throw new IllegalArgumentException("reconciled intent species count out of bounds");
            }
            appliedResources = List.copyOf(appliedResources);
            reasonToken = RecoverySchema.requireToken(reasonToken, "intent reconcile reason");
            Objects.requireNonNull(transferJournal, "intent reconcile transfer journal");
            long total = 0L;
            for (ClaimAllocation.ResourceAmount value : appliedResources) {
                total = RecoverySchema.checkedAdd(total, value.units(), "reconciled intent units");
            }
            if ((outcome == Outcome.APPLIED) != (total > 0L)) {
                throw new IllegalArgumentException("intent reconcile outcome/quantity mismatch");
            }
            if (outcome == Outcome.PROGRESS
                    && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE) {
                throw new IllegalArgumentException("intent reconcile progress requires transfer journal");
            }
        }
    }

    enum Outcome {
        NOT_APPLIED,
        APPLIED,
        PROGRESS,
        WAITING_CONTEXT,
        AMBIGUOUS
    }
}
