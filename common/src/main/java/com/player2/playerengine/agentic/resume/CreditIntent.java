package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Durable exact-once transfer intent for crediting a produced item into bot custody. */
public record CreditIntent(
        UUID intentId,
        UUID operationId,
        UUID executionId,
        String stepId,
        UUID attemptId,
        UUID outputEffectId,
        UUID receiptId,
        ResourceKey resource,
        long units,
        CustodyIdentity sourceFurnaceCustody,
        String sourceDimensionId,
        long sourceBlockPosition,
        CustodyIdentity targetBotCustody,
        long preCreditSourceItemCount,
        long preCreditOutputCount,
        long preCreditTargetItemCount,
        InventoryDigest preCreditTargetDigest,
        State state,
        String evidenceToken,
        CustodyTransferJournal transferJournal,
        long withdrawalOrdinal,
        FurnaceExperienceSettlementReceipt settlementReceipt
) {
    /** Source-compatible constructor for pre-settlement callers and legacy fixtures. */
    public CreditIntent(
            UUID intentId,
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID outputEffectId,
            UUID receiptId,
            ResourceKey resource,
            long units,
            CustodyIdentity sourceFurnaceCustody,
            String sourceDimensionId,
            long sourceBlockPosition,
            CustodyIdentity targetBotCustody,
            long preCreditSourceItemCount,
            long preCreditOutputCount,
            long preCreditTargetItemCount,
            InventoryDigest preCreditTargetDigest,
            State state,
            String evidenceToken,
            CustodyTransferJournal transferJournal
    ) {
        this(intentId, operationId, executionId, stepId, attemptId, outputEffectId, receiptId, resource,
                units, sourceFurnaceCustody, sourceDimensionId, sourceBlockPosition, targetBotCustody,
                preCreditSourceItemCount, preCreditOutputCount, preCreditTargetItemCount,
                preCreditTargetDigest, state, evidenceToken, transferJournal, 0L,
                FurnaceExperienceSettlementReceipt.notDue());
    }

    public CreditIntent {
        intentId = RecoveryIds.require(intentId, "credit intent id");
        operationId = RecoveryIds.require(operationId, "credit operation id");
        executionId = RecoveryIds.require(executionId, "credit execution id");
        stepId = RecoverySchema.requireStepId(stepId, "credit step id");
        attemptId = RecoveryIds.require(attemptId, "credit attempt id");
        outputEffectId = RecoveryIds.require(outputEffectId, "credit output effect id");
        receiptId = RecoveryIds.require(receiptId, "credit receipt id");
        if (withdrawalOrdinal < 0L) {
            throw new IllegalArgumentException("credit withdrawal ordinal must be non-negative");
        }
        settlementReceipt = settlementReceipt == null
                ? FurnaceExperienceSettlementReceipt.notDue() : settlementReceipt;
        Objects.requireNonNull(resource, "credit resource");
        RecoverySchema.requireUnits(units, "credit units");
        if (units == 0L) throw new IllegalArgumentException("credit intent requires positive units");
        Objects.requireNonNull(sourceFurnaceCustody, "source furnace custody");
        sourceDimensionId = RecoverySchema.requireNamespacedId(sourceDimensionId, "source dimension id");
        Objects.requireNonNull(targetBotCustody, "target bot custody");
        RecoverySchema.requireUnits(preCreditSourceItemCount, "pre-credit source count");
        RecoverySchema.requireUnits(preCreditOutputCount, "pre-credit output count");
        RecoverySchema.requireUnits(preCreditTargetItemCount, "pre-credit target count");
        Objects.requireNonNull(preCreditTargetDigest, "pre-credit target digest");
        if (preCreditTargetDigest.freshness() != InventoryDigest.Freshness.FRESH) {
            throw new IllegalArgumentException("credit intent requires a fresh target digest");
        }
        Objects.requireNonNull(state, "credit state");
        Objects.requireNonNull(evidenceToken, "credit evidence token");
        Objects.requireNonNull(transferJournal, "credit transfer journal");
        if (state == State.PREPARED) {
            if (!evidenceToken.isEmpty()) {
                throw new IllegalArgumentException("prepared credit cannot carry applied evidence");
            }
        } else {
            evidenceToken = RecoverySchema.requireToken(evidenceToken, "credit evidence token");
        }
        if (state != State.PREPARED && !transferJournal.complete()) {
            throw new IllegalArgumentException("applied credit requires both custody receipts");
        }
        if (state == State.APPLIED && !settlementReceipt.terminal()) {
            throw new IllegalArgumentException("applied credit requires terminal settlement receipt");
        }
        if (state == State.RECONCILED && transferJournal.cleanupPending()) {
            throw new IllegalArgumentException("reconciled credit cannot retain a furnace output lock");
        }
    }

    public static CreditIntent prepared(
            UUID intentId,
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID outputEffectId,
            UUID receiptId,
            ResourceKey resource,
            long units,
            CustodyIdentity sourceFurnaceCustody,
            String sourceDimensionId,
            long sourceBlockPosition,
            CustodyIdentity targetBotCustody,
            long preCreditSourceItemCount,
            long preCreditOutputCount,
            long preCreditTargetItemCount,
            InventoryDigest preCreditTargetDigest
    ) {
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, State.PREPARED, "",
                CustodyTransferJournal.none(), 0L, FurnaceExperienceSettlementReceipt.notDue());
    }

    public static CreditIntent prepared(
            UUID intentId,
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID outputEffectId,
            UUID receiptId,
            long withdrawalOrdinal,
            FurnaceExperienceSettlementReceipt settlementReceipt,
            ResourceKey resource,
            long units,
            CustodyIdentity sourceFurnaceCustody,
            String sourceDimensionId,
            long sourceBlockPosition,
            CustodyIdentity targetBotCustody,
            long preCreditSourceItemCount,
            long preCreditOutputCount,
            long preCreditTargetItemCount,
            InventoryDigest preCreditTargetDigest
    ) {
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, State.PREPARED, "",
                CustodyTransferJournal.none(), withdrawalOrdinal, settlementReceipt);
    }

    /** Appended-identity overload for callers that mirror the durable record field order. */
    public static CreditIntent prepared(
            UUID intentId,
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID outputEffectId,
            UUID receiptId,
            ResourceKey resource,
            long units,
            CustodyIdentity sourceFurnaceCustody,
            String sourceDimensionId,
            long sourceBlockPosition,
            CustodyIdentity targetBotCustody,
            long preCreditSourceItemCount,
            long preCreditOutputCount,
            long preCreditTargetItemCount,
            InventoryDigest preCreditTargetDigest,
            long withdrawalOrdinal,
            FurnaceExperienceSettlementReceipt settlementReceipt
    ) {
        return prepared(intentId, operationId, executionId, stepId, attemptId, outputEffectId, receiptId,
                withdrawalOrdinal, settlementReceipt, resource, units, sourceFurnaceCustody,
                sourceDimensionId, sourceBlockPosition, targetBotCustody, preCreditSourceItemCount,
                preCreditOutputCount, preCreditTargetItemCount, preCreditTargetDigest);
    }

    public CreditIntent withTransferJournal(CustodyTransferJournal journal) {
        if (state == State.RECONCILED) {
            throw new IllegalStateException("reconciled credit transfer journal is immutable");
        }
        Objects.requireNonNull(journal, "journal");
        if (state == State.PREPARED
                && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE
                && journal.protocol() != CustodyTransferJournal.Protocol.NONE
                && journal.phase() != CustodyTransferJournal.Phase.PLANNED) {
            throw new IllegalArgumentException("credit transfer journal must begin at PLANNED");
        }
        if (transferJournal.protocol() != CustodyTransferJournal.Protocol.NONE
                && !journal.isSingleDurableSuccessorOf(transferJournal)) {
            throw new IllegalArgumentException(
                    "credit transfer journal must advance exactly one slot or phase receipt");
        }
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, state, evidenceToken, journal,
                withdrawalOrdinal, settlementReceipt);
    }

    public CreditIntent withSettlementReceipt(FurnaceExperienceSettlementReceipt next) {
        Objects.requireNonNull(next, "settlement receipt");
        if (!settlementReceipt.canAdvanceTo(next)) {
            throw new IllegalArgumentException("settlement receipt must advance monotonically");
        }
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, state, evidenceToken, transferJournal,
                withdrawalOrdinal, next);
    }

    public CreditIntent applied(String evidenceToken) {
        if (state != State.PREPARED) throw new IllegalStateException("only PREPARED can become APPLIED");
        return withState(State.APPLIED, evidenceToken);
    }

    public CreditIntent applied(
            String evidenceToken,
            FurnaceExperienceSettlementReceipt nextSettlementReceipt
    ) {
        if (state != State.PREPARED) throw new IllegalStateException("only PREPARED can become APPLIED");
        return withSettlementReceipt(nextSettlementReceipt).withState(State.APPLIED, evidenceToken);
    }

    public CreditIntent reconciled(String evidenceToken) {
        if (state != State.APPLIED && state != State.PREPARED) {
            throw new IllegalStateException("only PREPARED/APPLIED can become RECONCILED");
        }
        return withState(State.RECONCILED, evidenceToken);
    }

    public CreditIntent reconciledNoEffect(String evidenceToken) {
        if (state != State.PREPARED) {
            throw new IllegalStateException("only PREPARED credit can reconcile as no-effect");
        }
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, State.RECONCILED, evidenceToken,
                CustodyTransferJournal.none(), withdrawalOrdinal, settlementReceipt);
    }

    private CreditIntent withState(State next, String evidence) {
        return new CreditIntent(intentId, operationId, executionId, stepId, attemptId,
                outputEffectId, receiptId, resource, units, sourceFurnaceCustody, sourceDimensionId,
                sourceBlockPosition, targetBotCustody, preCreditSourceItemCount, preCreditOutputCount,
                preCreditTargetItemCount, preCreditTargetDigest, next, evidence, transferJournal,
                withdrawalOrdinal, settlementReceipt);
    }

    public enum State { PREPARED, APPLIED, RECONCILED }
}
