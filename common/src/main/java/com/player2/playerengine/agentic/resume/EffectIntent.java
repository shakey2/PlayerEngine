package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Typed write-ahead debit intent whose state is independent of derived allocation state. */
public record EffectIntent(
        UUID intentId,
        UUID operationId,
        String stepId,
        UUID attemptId,
        UUID claimId,
        long requestedUnits,
        long claimReconciledBeforeUnits,
        InventoryDigest preDebitDigest,
        List<ClaimAllocation.ResourceAmount> authorizedResources,
        State state,
        List<ClaimAllocation.ResourceAmount> appliedResources,
        long appliedUnits,
        String evidenceToken,
        CustodyTransferJournal transferJournal
) {

    public EffectIntent {
        intentId = RecoveryIds.require(intentId, "intentId");
        operationId = RecoveryIds.require(operationId, "operationId");
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        claimId = RecoveryIds.require(claimId, "claimId");
        RecoverySchema.requireUnits(requestedUnits, "intent requested units");
        if (requestedUnits == 0L) throw new IllegalArgumentException("debit intent must request positive units");
        RecoverySchema.requireUnits(claimReconciledBeforeUnits, "claim pre-intent reconciled units");
        Objects.requireNonNull(preDebitDigest, "preDebitDigest");
        if (preDebitDigest.freshness() != InventoryDigest.Freshness.FRESH) {
            throw new IllegalArgumentException("prepared intent requires a fresh pre-debit digest");
        }
        authorizedResources = normalizedResources(authorizedResources, "authorizedResources");
        long authorizedUnits = sumResources(authorizedResources, "intent authorized units");
        if (authorizedUnits < requestedUnits) {
            throw new IllegalArgumentException("intent request exceeds claim-owned allocation");
        }
        Objects.requireNonNull(state, "state");
        appliedResources = normalizedResources(appliedResources, "appliedResources");
        RecoverySchema.requireUnits(appliedUnits, "intent applied units");
        long sum = 0L;
        for (ClaimAllocation.ResourceAmount amount : appliedResources) {
            sum = RecoverySchema.checkedAdd(sum, amount.units(), "intent applied resource total");
        }
        if (sum != appliedUnits || appliedUnits > requestedUnits) {
            throw new IllegalArgumentException("intent applied quantity mismatch");
        }
        Objects.requireNonNull(evidenceToken, "evidenceToken");
        Objects.requireNonNull(transferJournal, "transferJournal");
        if (!evidenceToken.isEmpty()) {
            evidenceToken = RecoverySchema.requireToken(evidenceToken, "intent evidence token");
        }
        if (state == State.PREPARED && (appliedUnits != 0L || !evidenceToken.isEmpty())) {
            throw new IllegalArgumentException("prepared intent cannot contain applied evidence");
        }
        if (state == State.APPLIED && (appliedUnits == 0L || evidenceToken.isEmpty())) {
            throw new IllegalArgumentException("applied intent requires bounded evidence");
        }
        if (state == State.RECONCILED && appliedUnits > 0L && evidenceToken.isEmpty()) {
            throw new IllegalArgumentException("reconciled applied intent requires evidence");
        }
        if (state != State.PREPARED && !transferJournal.complete()) {
            throw new IllegalArgumentException("applied intent requires both custody receipts");
        }
        if (state == State.RECONCILED && transferJournal.cleanupPending()) {
            throw new IllegalArgumentException("reconciled intent cannot retain a furnace output lock");
        }
        Map<ResourceKey, Long> authorizedByResource = new java.util.HashMap<>();
        authorizedResources.forEach(value -> authorizedByResource.put(value.resource(), value.units()));
        for (ClaimAllocation.ResourceAmount applied : appliedResources) {
            if (applied.units() > authorizedByResource.getOrDefault(applied.resource(), 0L)) {
                throw new IllegalArgumentException("applied intent evidence exceeds claim-owned allocation");
            }
        }
    }

    public static EffectIntent prepared(
            UUID intentId,
            UUID operationId,
            String stepId,
            UUID attemptId,
            DesiredClaim claim,
            long requestedUnits,
            InventoryDigest digest,
            List<ClaimAllocation.ResourceAmount> authorizedResources
    ) {
        Objects.requireNonNull(claim, "claim");
        if (requestedUnits > claim.outstandingUnits()) {
            throw new IllegalArgumentException("intent request exceeds outstanding desired claim");
        }
        for (ClaimAllocation.ResourceAmount authorized : authorizedResources) {
            if (!claim.claim().selector().accepts(authorized.resource())) {
                throw new IllegalArgumentException("intent authority contains an incompatible resource");
            }
        }
        return new EffectIntent(
                intentId, operationId, stepId, attemptId, claim.claimId(), requestedUnits,
                claim.reconciledUnits(), digest, authorizedResources, State.PREPARED, List.of(), 0L, "",
                CustodyTransferJournal.none());
    }

    public EffectIntent withTransferJournal(CustodyTransferJournal journal) {
        if (state == State.RECONCILED) {
            throw new IllegalStateException("reconciled transfer journal is immutable");
        }
        Objects.requireNonNull(journal, "journal");
        if (state == State.PREPARED
                && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE
                && journal.protocol() != CustodyTransferJournal.Protocol.NONE
                && journal.phase() != CustodyTransferJournal.Phase.PLANNED) {
            throw new IllegalArgumentException("transfer journal must begin at PLANNED");
        }
        if (transferJournal.protocol() != CustodyTransferJournal.Protocol.NONE
                && !journal.isSingleDurableSuccessorOf(transferJournal)) {
            throw new IllegalArgumentException(
                    "transfer journal must advance exactly one slot or phase receipt");
        }
        return new EffectIntent(intentId, operationId, stepId, attemptId, claimId, requestedUnits,
                claimReconciledBeforeUnits, preDebitDigest, authorizedResources, state,
                appliedResources, appliedUnits, evidenceToken, journal);
    }

    public EffectIntent applied(
            List<ClaimAllocation.ResourceAmount> resources,
            String evidenceToken
    ) {
        if (state != State.PREPARED) throw new IllegalStateException("only PREPARED can become APPLIED");
        long units = 0L;
        for (ClaimAllocation.ResourceAmount resource : resources) {
            units = RecoverySchema.checkedAdd(units, resource.units(), "intent applied units");
        }
        return new EffectIntent(
                intentId, operationId, stepId, attemptId, claimId, requestedUnits,
                claimReconciledBeforeUnits, preDebitDigest, authorizedResources,
                State.APPLIED, resources, units, evidenceToken, transferJournal);
    }

    public EffectIntent reconciled() {
        if (state != State.APPLIED) throw new IllegalStateException("only APPLIED can become RECONCILED");
        return new EffectIntent(
                intentId, operationId, stepId, attemptId, claimId, requestedUnits,
                claimReconciledBeforeUnits, preDebitDigest, authorizedResources, State.RECONCILED,
                appliedResources, appliedUnits, evidenceToken, transferJournal);
    }

    public EffectIntent reconciledNoEffect(String reasonToken) {
        if (state != State.PREPARED) {
            throw new IllegalStateException("only PREPARED can reconcile as no-effect");
        }
        return new EffectIntent(
                intentId, operationId, stepId, attemptId, claimId, requestedUnits,
                claimReconciledBeforeUnits, preDebitDigest, authorizedResources, State.RECONCILED,
                List.of(), 0L, RecoverySchema.requireToken(reasonToken, "no-effect reason"),
                CustodyTransferJournal.none());
    }

    public enum State {
        PREPARED,
        APPLIED,
        RECONCILED
    }

    private static List<ClaimAllocation.ResourceAmount> normalizedResources(
            List<ClaimAllocation.ResourceAmount> values,
            String field
    ) {
        Objects.requireNonNull(values, field);
        if (values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("intent applied species count out of bounds");
        }
        List<ClaimAllocation.ResourceAmount> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "applied resource"));
        sorted.sort(Comparator.comparing(ClaimAllocation.ResourceAmount::resource));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).resource().equals(sorted.get(i).resource())) {
                throw new IllegalArgumentException("duplicate applied resource");
            }
        }
        return List.copyOf(sorted);
    }

    private static long sumResources(List<ClaimAllocation.ResourceAmount> values, String field) {
        long total = 0L;
        for (ClaimAllocation.ResourceAmount value : values) {
            total = RecoverySchema.checkedAdd(total, value.units(), field);
        }
        return total;
    }
}
