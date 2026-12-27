package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.TicketMutationResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Production claim sink: every accepted mutation is one durable ticket CAS acknowledgement. */
public final class TicketClaimMutationSink implements ClaimMutationSink {
    private final ChainTicketStore store;
    private final UUID operationId;
    private final Supplier<OperationMutationGate> gateSupplier;
    private final BiConsumer<ChainTicket, Long> durableAcknowledgement;
    private final Consumer<ChainTicket> durableReconciliationAcknowledgement;

    public TicketClaimMutationSink(
            ChainTicketStore store,
            UUID operationId,
            Supplier<OperationMutationGate> gateSupplier,
            Consumer<ChainTicket> durableAcknowledgement
    ) {
        this(store, operationId, gateSupplier, durableAcknowledgement, ignored -> { });
    }

    public TicketClaimMutationSink(
            ChainTicketStore store,
            UUID operationId,
            Supplier<OperationMutationGate> gateSupplier,
            Consumer<ChainTicket> durableAcknowledgement,
            Consumer<ChainTicket> durableReconciliationAcknowledgement
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.gateSupplier = Objects.requireNonNull(gateSupplier, "gateSupplier");
        Consumer<ChainTicket> checkedAcknowledgement = Objects.requireNonNull(
                durableAcknowledgement, "durableAcknowledgement");
        this.durableAcknowledgement = (ticket, ignoredGeneration) ->
                checkedAcknowledgement.accept(ticket);
        this.durableReconciliationAcknowledgement = Objects.requireNonNull(
                durableReconciliationAcknowledgement, "durableReconciliationAcknowledgement");
    }

    public TicketClaimMutationSink(
            ChainTicketStore store,
            UUID operationId,
            Supplier<OperationMutationGate> gateSupplier,
            BiConsumer<ChainTicket, Long> durableAcknowledgement,
            Consumer<ChainTicket> durableReconciliationAcknowledgement
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.gateSupplier = Objects.requireNonNull(gateSupplier, "gateSupplier");
        this.durableAcknowledgement = Objects.requireNonNull(
                durableAcknowledgement, "durableAcknowledgement");
        this.durableReconciliationAcknowledgement = Objects.requireNonNull(
                durableReconciliationAcknowledgement, "durableReconciliationAcknowledgement");
    }

    @Override
    public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
        Objects.requireNonNull(report, "report");
        ChainTicket current = store.get(operationId).orElse(null);
        if (current != null && current.state().isTerminal()) {
            return mutateClaims(claims -> new ChainTicket.ClaimGroup(
                    claims.desiredClaims(), claims.effectIntents(), claims.creditIntents(),
                    report, "reconciled"), true);
        }
        OperationMutationGate gate = gateSupplier.get();
        if (current == null || gate == null) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "ticket_claim_authority_unavailable"));
        }
        return store.compareAndSetReconciliationAsync(
                        operationId, ChainTicketStore.ExpectedVersion.of(current), report, gate)
                .thenApply(this::mapReconciliationResult);
    }

    @Override
    public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
        Objects.requireNonNull(prepared, "prepared");
        return mutateClaims(current -> {
            for (EffectIntent intent : current.effectIntents()) {
                if (intent.intentId().equals(prepared.intentId())) {
                    throw new StaleClaimMutation();
                }
            }
            ArrayList<EffectIntent> intents = new ArrayList<>(current.effectIntents());
            intents.add(prepared);
            return new ChainTicket.ClaimGroup(current.desiredClaims(), intents,
                    current.creditIntents(), current.lastReconciliation(), current.reconciliationSummaryToken());
        }, false);
    }

    @Override
    public CompletionStage<WriteResult> advanceIntent(EffectIntent expected, EffectIntent next) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(next, "next");
        if (!legalEffectTransition(expected, next)) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "invalid_effect_intent_transition"));
        }
        return mutateClaims(current -> {
            ArrayList<EffectIntent> intents = new ArrayList<>(current.effectIntents());
            int index = intents.indexOf(expected);
            if (index < 0 || !expected.intentId().equals(next.intentId())) {
                throw new StaleClaimMutation();
            }
            intents.set(index, next);
            return new ChainTicket.ClaimGroup(current.desiredClaims(), intents,
                    current.creditIntents(), current.lastReconciliation(), current.reconciliationSummaryToken());
        }, true);
    }

    @Override
    public CompletionStage<WriteResult> prepareCreditIntent(CreditIntent prepared) {
        Objects.requireNonNull(prepared, "prepared");
        if (!operationId.equals(prepared.operationId()) || prepared.state() != CreditIntent.State.PREPARED) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "invalid_credit_intent_identity"));
        }
        return mutateClaims(current -> {
            if (current.creditIntents().stream().anyMatch(value ->
                    value.intentId().equals(prepared.intentId())
                            || value.receiptId().equals(prepared.receiptId())
                            || withdrawalKey(value).equals(withdrawalKey(prepared)))) {
                throw new StaleClaimMutation();
            }
            ArrayList<CreditIntent> credits = new ArrayList<>(current.creditIntents());
            credits.add(prepared);
            return new ChainTicket.ClaimGroup(current.desiredClaims(), current.effectIntents(), credits,
                    current.lastReconciliation(), current.reconciliationSummaryToken());
        }, false);
    }

    @Override
    public CompletionStage<WriteResult> advanceCreditIntent(CreditIntent expected, CreditIntent next) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(next, "next");
        boolean legal = legalCreditTransition(expected, next);
        if (!legal) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "invalid_credit_intent_transition"));
        }
        ChainTicket terminal = store.get(operationId).orElse(null);
        if (terminal != null && terminal.state().isTerminal()) {
            return mutateClaims(current -> {
                ArrayList<CreditIntent> credits = new ArrayList<>(current.creditIntents());
                int index = credits.indexOf(expected);
                if (index < 0) throw new StaleClaimMutation();
                credits.set(index, next);
                return new ChainTicket.ClaimGroup(current.desiredClaims(), current.effectIntents(), credits,
                        current.lastReconciliation(), current.reconciliationSummaryToken());
            }, true);
        }
        return mutateTicket((stored, nonce) -> {
            ChainTicket.ClaimGroup current = stored.claims();
            ArrayList<CreditIntent> credits = new ArrayList<>(current.creditIntents());
            int index = credits.indexOf(expected);
            if (index < 0) throw new StaleClaimMutation();
            credits.set(index, next);
            ChainTicket.ClaimGroup nextClaims = new ChainTicket.ClaimGroup(
                    current.desiredClaims(), current.effectIntents(), credits,
                    current.lastReconciliation(), current.reconciliationSummaryToken());
            ChainTicket.CheckpointGroup checkpoint = stored.checkpoint();
            if (next.state() == CreditIntent.State.APPLIED) {
                long sequence = checkpoint.receiptLedger().stream()
                        .mapToLong(ResourceReceipt::sequence).max().orElse(-1L) + 1L;
                ResourceReceipt receipt = new ResourceReceipt(next.receiptId(), next.attemptId(),
                        next.stepId(), sequence, new ResourceReceipt.Transfer(next.outputEffectId(),
                                next.resource(), next.units(), next.sourceFurnaceCustody().protocolId(),
                                next.targetBotCustody().protocolId()));
                ArrayList<ResourceReceipt> ledger = new ArrayList<>(checkpoint.receiptLedger());
                if (ledger.stream().noneMatch(value -> value.receiptId().equals(receipt.receiptId()))) {
                    ledger.add(receipt);
                }
                RecoveryCheckpoint currentCheckpoint = checkpoint.current();
                if (currentCheckpoint != null
                        && currentCheckpoint.attemptId().equals(next.attemptId())) {
                    ArrayList<ResourceReceipt> settled = new ArrayList<>(
                            currentCheckpoint.settledReceipts());
                    if (settled.stream().noneMatch(value -> value.receiptId().equals(receipt.receiptId()))) {
                        settled.add(receipt);
                    }
                    currentCheckpoint = new RecoveryCheckpoint(currentCheckpoint.checkpointId(),
                            currentCheckpoint.cursor(), currentCheckpoint.activeStepId(),
                            currentCheckpoint.phase(), currentCheckpoint.attemptId(),
                            currentCheckpoint.hardDeadlineEpochMs(),
                            currentCheckpoint.remainingActiveTickBudget(),
                            currentCheckpoint.checkpointCodecId(),
                            currentCheckpoint.checkpointCodecVersion(), currentCheckpoint.state(), settled);
                }
                checkpoint = new ChainTicket.CheckpointGroup(checkpoint.originalResumeCursor(),
                        checkpoint.originalResumeStepId(), checkpoint.lastStableBoundary(),
                        currentCheckpoint, checkpoint.suspendedExecutorState(),
                        checkpoint.boundaryRecords(), ledger, checkpoint.frozenIdentityFingerprints());
            }
            return stored.journalRevision(checkpoint, nextClaims, stored.recovery(), nonce);
        });
    }

    @Override
    public CompletionStage<WriteResult> replaceClaim(DesiredClaim expected, DesiredClaim next) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(next, "next");
        if (!legalClaimReplacement(expected, next)) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "invalid_claim_transition"));
        }
        return mutateClaims(current -> {
            ArrayList<DesiredClaim> claims = new ArrayList<>(current.desiredClaims());
            int index = claims.indexOf(expected);
            if (index < 0 || !expected.claimId().equals(next.claimId())) {
                throw new StaleClaimMutation();
            }
            claims.set(index, next);
            return new ChainTicket.ClaimGroup(claims, current.effectIntents(),
                    current.creditIntents(), current.lastReconciliation(), current.reconciliationSummaryToken());
        }, true);
    }

    @Override
    public CompletionStage<WriteResult> replaceClaims(
            List<DesiredClaim> expected,
            List<DesiredClaim> next
    ) {
        List<DesiredClaim> checkedExpected = List.copyOf(Objects.requireNonNull(expected, "expected"));
        List<DesiredClaim> checkedNext = List.copyOf(Objects.requireNonNull(next, "next"));
        if (checkedExpected.size() != checkedNext.size()) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "invalid_claim_release_transition"));
        }
        for (int i = 0; i < checkedExpected.size(); i++) {
            if (!checkedNext.get(i).equals(checkedExpected.get(i).released())) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.REJECTED, "invalid_claim_release_transition"));
            }
        }
        return mutateClaims(current -> {
            if (!current.desiredClaims().equals(checkedExpected)) {
                throw new StaleClaimMutation();
            }
            return new ChainTicket.ClaimGroup(checkedNext, current.effectIntents(),
                    current.creditIntents(), current.lastReconciliation(), current.reconciliationSummaryToken());
        }, true);
    }

    private CompletionStage<WriteResult> mutateClaims(
            UnaryOperator<ChainTicket.ClaimGroup> mutation,
            boolean terminalMaintenanceAllowed
    ) {
        ChainTicket current = store.get(operationId).orElse(null);
        OperationMutationGate gate = gateSupplier.get();
        if (current != null && current.state().isTerminal()) {
            if (!terminalMaintenanceAllowed || gate == null) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.REJECTED, "terminal_claim_maintenance_rejected"));
            }
            ChainTicket.ClaimGroup next;
            try {
                next = Objects.requireNonNull(mutation.apply(current.claims()), "next terminal claims");
            } catch (StaleClaimMutation stale) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.STALE_REVISION, "stale_ticket_revision"));
            } catch (RuntimeException invalid) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.REJECTED, "terminal_claim_write_rejected"));
            }
            long gateCloseGeneration = gate.nextCloseGeneration();
            return store.compareAndSetTerminalClaimsAsync(
                            operationId, ChainTicketStore.ExpectedVersion.of(current),
                            current.claims(), next, gate)
                    .thenApply(result -> mapResult(result, gateCloseGeneration));
        }
        return mutateTicket((stored, nonce) -> stored.journalRevision(
                stored.checkpoint(),
                Objects.requireNonNull(mutation.apply(stored.claims()), "next claims"),
                stored.recovery(), nonce));
    }

    private CompletionStage<WriteResult> mutateTicket(
            BiFunction<ChainTicket, UUID, ChainTicket> mutation
    ) {
        ChainTicket current = store.get(operationId).orElse(null);
        OperationMutationGate gate = gateSupplier.get();
        if (current == null || gate == null || current.state().isTerminal()) {
            return CompletableFuture.completedFuture(
                    new WriteResult(WriteStatus.REJECTED, "ticket_claim_authority_unavailable"));
        }
        ChainTicketStore.ExpectedVersion expected = ChainTicketStore.ExpectedVersion.of(current);
        long gateCloseGeneration = gate.nextCloseGeneration();
        return store.compareAndSetAsync(operationId, expected, (stored, nonce) -> {
                    try {
                        return Objects.requireNonNull(mutation.apply(stored, nonce), "next ticket");
                    } catch (StaleClaimMutation stale) {
                        throw stale;
                    }
                }, gate)
                .thenApply(result -> mapResult(result, gateCloseGeneration));
    }

    private WriteResult mapResult(TicketMutationResult result, long gateCloseGeneration) {
        if (result.status() == TicketMutationResult.Status.COMMITTED) {
            durableAcknowledgement.accept(result.publishedTicket(), gateCloseGeneration);
            return WriteResult.stored();
        }
        return mapRejectedResult(result);
    }

    private WriteResult mapReconciliationResult(TicketMutationResult result) {
        if (result.status() == TicketMutationResult.Status.COMMITTED) {
            durableReconciliationAcknowledgement.accept(result.publishedTicket());
            return WriteResult.stored();
        }
        return mapRejectedResult(result);
    }

    private static WriteResult mapRejectedResult(TicketMutationResult result) {
        WriteStatus status = switch (result.status()) {
            case STALE_STATE, STALE_REVISION, STALE_NONCE, WRITE_BARRIER_BUSY ->
                    WriteStatus.STALE_REVISION;
            default -> WriteStatus.REJECTED;
        };
        return new WriteResult(status, status == WriteStatus.STALE_REVISION
                ? "stale_ticket_revision" : "ticket_claim_write_rejected");
    }

    private static boolean legalEffectTransition(EffectIntent expected, EffectIntent next) {
        try {
            if (expected.state() == EffectIntent.State.PREPARED
                    && next.state() == EffectIntent.State.PREPARED) {
                return next.equals(expected.withTransferJournal(next.transferJournal()));
            }
            if (expected.state() == EffectIntent.State.PREPARED
                    && next.state() == EffectIntent.State.APPLIED) {
                return next.equals(expected.applied(next.appliedResources(), next.evidenceToken()));
            }
            if (expected.state() == EffectIntent.State.PREPARED
                    && next.state() == EffectIntent.State.RECONCILED) {
                return next.equals(expected.reconciledNoEffect(next.evidenceToken()));
            }
            return expected.state() == EffectIntent.State.APPLIED
                    && next.state() == EffectIntent.State.RECONCILED
                    && next.equals(expected.reconciled());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean legalCreditTransition(CreditIntent expected, CreditIntent next) {
        try {
            if (expected.state() == CreditIntent.State.PREPARED
                    && next.state() == CreditIntent.State.PREPARED) {
                return next.equals(expected.withSettlementReceipt(next.settlementReceipt())
                        .withTransferJournal(next.transferJournal()));
            }
            if (expected.state() == CreditIntent.State.PREPARED
                    && next.state() == CreditIntent.State.APPLIED) {
                if (expected.settlementReceipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.ARMED
                        && !next.settlementReceipt().terminal()) {
                    return false;
                }
                return next.equals(expected.applied(next.evidenceToken(), next.settlementReceipt()));
            }
            if (expected.state() == CreditIntent.State.PREPARED
                    && next.state() == CreditIntent.State.RECONCILED) {
                return next.equals(expected.withSettlementReceipt(next.settlementReceipt())
                        .reconciledNoEffect(next.evidenceToken()));
            }
            return expected.state() == CreditIntent.State.APPLIED
                    && next.state() == CreditIntent.State.RECONCILED
                    && next.equals(expected.reconciled(next.evidenceToken()));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String withdrawalKey(CreditIntent intent) {
        return intent.stepId() + '\u0000' + intent.attemptId() + '\u0000'
                + intent.outputEffectId() + '\u0000' + intent.withdrawalOrdinal();
    }

    private static boolean legalClaimReplacement(DesiredClaim expected, DesiredClaim next) {
        try {
            return next.equals(expected.withReconciledUnits(next.reconciledUnits()))
                    || next.equals(expected.released());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Converted to a controlled INVALID_CANDIDATE/STALE result by the store; never escapes to a task. */
    private static final class StaleClaimMutation extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
