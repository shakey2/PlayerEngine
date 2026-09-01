package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.elliegps.EllieGPSStorageScope;
import com.player2.playerengine.state.CompanionCharacterId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Complete immutable version-1 journal record for one durable operation. */
public record ChainTicket(
        IdentityGroup identity,
        BudgetGroup budget,
        PlanGroup plan,
        CheckpointGroup checkpoint,
        ClaimGroup claims,
        RecoveryGroup recovery,
        OwnershipGroup ownership,
        CompletionGroup completion
) {
    public ChainTicket {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(claims, "claims");
        Objects.requireNonNull(recovery, "recovery");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(completion, "completion");
        DurableChainSnapshot snapshot = plan.snapshot();
        if (!identity.operationId().equals(snapshot.operationId())
                || !identity.executionId().equals(snapshot.executionId())
                || !identity.completionReceiptId().equals(snapshot.completionReceiptId())
                || !identity.semanticPlanHash().equals(snapshot.semanticPlanHash())) {
            throw new IllegalArgumentException("ticket identity/snapshot mismatch");
        }
        if (budget.absoluteHardDeadlineEpochMs() != snapshot.hardDeadlineEpochMs()
                || budget.originalActiveTickBudget() != snapshot.originalActiveTickBudget()) {
            throw new IllegalArgumentException("ticket budget/snapshot mismatch");
        }
        if (checkpoint.originalResumeCursor() >= snapshot.steps().size()
                || !snapshot.steps().get(checkpoint.originalResumeCursor()).stepId()
                        .equals(checkpoint.originalResumeStepId())) {
            throw new IllegalArgumentException("original resume target is not in the frozen plan");
        }
        if (checkpoint.current() != null) {
            RecoveryCheckpoint current = checkpoint.current();
            if (current.cursor() >= snapshot.steps().size()
                    || !snapshot.steps().get(current.cursor()).stepId().equals(current.activeStepId())
                    || current.hardDeadlineEpochMs() != budget.absoluteHardDeadlineEpochMs()
                    || current.remainingActiveTickBudget() > budget.originalActiveTickBudget()) {
                throw new IllegalArgumentException("runtime checkpoint escapes frozen plan/budget");
            }
        }
        if (ownership.state().isMutating()
                && (checkpoint.current() == null || ownership.leaseOwner() == null)) {
            throw new IllegalArgumentException("mutating ticket requires an active checkpoint and lease");
        }
        if (ownership.state() == ChainTicketState.COMPLETING
                && completion.terminalOutcome() != null
                && !ChainTicketState.COMPLETING.canTransitionTo(
                        completion.terminalOutcome().terminalState())) {
            throw new IllegalArgumentException("COMPLETING carries an invalid terminal target");
        }
        validateDesiredClaims(snapshot, claims.desiredClaims());
        validateEffectIntents(identity, snapshot, claims);
        validateCreditIntents(identity, snapshot, claims);
        validateReconciliationReport(claims);
        RecoveryRetryBudget retryBudget = recovery.retryBudget();
        if (retryBudget.originalHardDeadlineEpochMs() != budget.absoluteHardDeadlineEpochMs()
                || retryBudget.originalActiveTickBudget() != budget.originalActiveTickBudget()
                || retryBudget.planStepCount() != snapshot.steps().size()
                || (checkpoint.current() != null
                        && retryBudget.remainingActiveTickBudget()
                                > checkpoint.current().remainingActiveTickBudget())) {
            throw new IllegalArgumentException("retry budget drift from frozen ticket budget/checkpoint");
        }
        if (recovery.overlay() != null) {
            RecoveryOverlay overlay = recovery.overlay();
            if (!operationIdMatches(identity, overlay)
                    || overlay.originalResumeTarget() != checkpoint.originalResumeCursor()) {
                throw new IllegalArgumentException("recovery overlay identity/resume target drift");
            }
        }
        SchematicBuildTruth schematicTruth = completion.terminalOutcome() == null
                ? null : completion.terminalOutcome().truth();
        if (schematicTruth != null
                && (!identity.operationId().equals(schematicTruth.operationId())
                || !identity.completionReceiptId().equals(schematicTruth.deliveryId()))) {
            throw new IllegalArgumentException("ticket/schematic truth identity mismatch");
        }
        if (ownership.state().isTerminal()) {
            if (ownership.leaseOwner() != null) {
                throw new IllegalArgumentException("terminal ticket cannot retain a lease");
            }
            if (!completion.isDurablyComplete()
                    || completion.terminalOutcome().terminalState() != ownership.state()) {
                throw new IllegalArgumentException("terminal state/outcome mismatch");
            }
            if (!identity.operationId().equals(completion.delivery().operationId())
                    || !identity.completionReceiptId().equals(completion.delivery().receiptId())) {
                throw new IllegalArgumentException("terminal delivery identity mismatch");
            }
        } else if (ownership.state() != ChainTicketState.COMPLETING
                && (completion.terminalOutcome() != null || completion.outbox() != null
                || completion.completionChecksum() != null)) {
            throw new IllegalArgumentException("non-completing ticket cannot carry a terminal envelope");
        }
    }

    public UUID operationId() {
        return identity.operationId();
    }

    public UUID botUuid() {
        return identity.botUuid();
    }

    public ChainTicketState state() {
        return ownership.state();
    }

    public long recordRevision() {
        return ownership.recordRevision();
    }

    public UUID recordNonce() {
        return ownership.leaseNonce();
    }

    /** Nullable durable EllieGPS route identity; null means no EllieGPS operation has started. */
    public EllieGPSScopeToken ellieGpsScopeToken() {
        return identity.ellieGpsScopeToken();
    }

    /**
     * Binds the first EllieGPS route exactly once. The binding is deliberately one-way: a second
     * bind, including rebinding the same value, is rejected so a logical operation cannot follow a
     * later settings toggle or a different companion identity.
     */
    public ChainTicket bindEllieGpsScope(EllieGPSScopeToken token) {
        Objects.requireNonNull(token, "token");
        if (identity.ellieGpsScopeToken() != null) {
            throw new IllegalStateException("EllieGPS scope is already bound");
        }
        if (token.isScoped()
                && !identity.ownerUuid().equals(token.ownerUuid())) {
            throw new IllegalArgumentException("scoped EllieGPS token owner mismatches ticket owner");
        }
        IdentityGroup nextIdentity = new IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION,
                identity.operationId(),
                identity.executionId(),
                identity.completionReceiptId(),
                identity.semanticPlanHash(),
                identity.botUuid(),
                identity.ownerUuid(),
                identity.worldId(),
                identity.dimensionId(),
                identity.interruptionOriginToken(),
                identity.interruptionAuthorityToken(),
                token);
        return new ChainTicket(
                nextIdentity, budget, plan, checkpoint, claims, recovery, ownership, completion);
    }

    public ChainTicket advanceState(ChainTicketState target, UUID nextNonce) {
        if (!state().canTransitionTo(target)) {
            throw new IllegalArgumentException("illegal ticket state transition");
        }
        OwnershipGroup nextOwnership = ownership.advance(
                target,
                target.isTerminal() ? null : ownership.leaseOwner(),
                target.isTerminal() ? 0L : ownership.leaseExpiryEpochMs(),
                nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery, nextOwnership, completion);
    }

    public ChainTicket advanceStateAndLease(
            ChainTicketState target,
            UUID leaseOwner,
            long leaseExpiryEpochMs,
            UUID nextNonce
    ) {
        if (!state().canTransitionTo(target)) {
            throw new IllegalArgumentException("illegal ticket state transition");
        }
        OwnershipGroup nextOwnership = ownership.advance(target, leaseOwner, leaseExpiryEpochMs, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery, nextOwnership, completion);
    }

    public ChainTicket journalRevision(
            CheckpointGroup nextCheckpoint,
            ClaimGroup nextClaims,
            RecoveryGroup nextRecovery,
            UUID nextNonce
    ) {
        if (state().isTerminal()) throw new IllegalStateException("terminal ticket is immutable");
        OwnershipGroup nextOwnership = ownership.advance(
                state(), ownership.leaseOwner(), ownership.leaseExpiryEpochMs(), nextNonce);
        return new ChainTicket(identity, budget, plan, nextCheckpoint, nextClaims, nextRecovery,
                nextOwnership, completion);
    }

    public ChainTicket journalLease(UUID leaseOwner, long leaseExpiryEpochMs, UUID nextNonce) {
        if (state().isTerminal()) throw new IllegalStateException("terminal ticket is immutable");
        OwnershipGroup nextOwnership = ownership.advance(
                state(), leaseOwner, leaseExpiryEpochMs, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery,
                nextOwnership, completion);
    }

    /**
     * Adjacent terminal claim maintenance. The durable task outcome and every task-execution field
     * remain immutable; only the exact expected claim group and record revision may advance.
     */
    public ChainTicket terminalClaimRevision(
            ClaimGroup expectedClaims,
            ClaimGroup nextClaims,
            UUID nextNonce
    ) {
        Objects.requireNonNull(expectedClaims, "expectedClaims");
        Objects.requireNonNull(nextClaims, "nextClaims");
        Objects.requireNonNull(nextNonce, "nextNonce");
        if (!state().isTerminal() || !completion.isDurablyComplete()
                || !claims.equals(expectedClaims)) {
            throw new IllegalStateException("terminal claim revision does not match terminal ticket");
        }
        OwnershipGroup nextOwnership = ownership.advance(state(), null, 0L, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, nextClaims, recovery,
                nextOwnership, completion);
    }

    /** Adjacent delivery acknowledgement; terminal state/outcome remain byte-for-byte immutable. */
    public ChainTicket acknowledgeOutbox(UUID receiptId, UUID nextNonce) {
        if (!state().isTerminal() || !completion.isDurablyComplete()
                || !completion.outbox().receiptId().equals(Objects.requireNonNull(receiptId, "receiptId"))) {
            throw new IllegalStateException("outbox acknowledgement does not match terminal ticket");
        }
        CompletionGroup acknowledged = CompletionGroup.complete(
                completion.terminalOutcome(), completion.outbox().acknowledged(),
                completion.delivery());
        OwnershipGroup nextOwnership = ownership.advance(state(), null, 0L, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery,
                nextOwnership, acknowledged);
    }

    /** Adjacent sender state update; immutable task state/outcome and stable receipt never change. */
    public ChainTicket withOutboxDelivery(
            TicketOutboxDispatcher.DeliveryRecord expected,
            TicketOutboxDispatcher.DeliveryRecord next,
            UUID nextNonce
    ) {
        if (!state().isTerminal() || !completion.isDurablyComplete()
                || !Objects.equals(completion.delivery(), expected)
                || !operationId().equals(next.operationId())
                || !identity.completionReceiptId().equals(next.receiptId())
                || next.terminalCommittedEpochMs()
                        != completion.terminalOutcome().committedEpochMs()) {
            throw new IllegalStateException("outbox delivery update does not match terminal ticket");
        }
        CompletionGroup updated = CompletionGroup.complete(
                completion.terminalOutcome(), completion.outbox(), next);
        OwnershipGroup nextOwnership = ownership.advance(state(), null, 0L, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery,
                nextOwnership, updated);
    }

    public ChainTicket terminalize(
            ChainTicketState terminalState,
            String reasonToken,
            long committedEpochMs,
            UUID outboxReceiptId,
            UUID nextNonce
    ) {
        if (!identity.completionReceiptId().equals(
                Objects.requireNonNull(outboxReceiptId, "outboxReceiptId"))) {
            throw new IllegalArgumentException("terminal receipt drifts from accepted completion receipt");
        }
        if (!terminalState.isTerminal() || terminalState == ChainTicketState.QUARANTINED) {
            throw new IllegalArgumentException("unsupported terminal target");
        }
        if (!state().canTransitionTo(terminalState)) {
            throw new IllegalArgumentException("illegal terminal transition");
        }
        TerminalOutcome outcome = new TerminalOutcome(terminalState, reasonToken, committedEpochMs);
        CompletionOutbox outbox = CompletionOutbox.pending(outboxReceiptId, reasonToken);
        CompletionGroup envelope = CompletionGroup.complete(operationId(), outcome, outbox);
        OwnershipGroup nextOwnership = ownership.advance(terminalState, null, 0L, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery, nextOwnership, envelope);
    }

    public ChainTicket startupCandidate(long nowEpochMs, UUID nextNonce) {
        if (SchematicBuildRecoveryContract.isRestartReattachEligible(this)) {
            return startupSchematicReattachCandidate(nextNonce);
        }
        return switch (state().startupDisposition()) {
            case KEEP_IMMUTABLE -> this;
            case FAIL_BEFORE_START -> terminalize(ChainTicketState.FAILED, "abandoned_before_start",
                    nowEpochMs, identity.completionReceiptId(), nextNonce);
            case ORPHAN -> startupTerminalize(ChainTicketState.ORPHANED, "process_restart_orphaned",
                    nowEpochMs, identity.completionReceiptId(), nextNonce);
            case FINALIZE_IF_COMPLETE -> completion.isDurablyComplete()
                    ? advanceState(completion.terminalOutcome().terminalState(), nextNonce)
                    : startupTerminalize(ChainTicketState.ORPHANED, "incomplete_terminal_record",
                            nowEpochMs, identity.completionReceiptId(), nextNonce);
        };
    }

    /**
     * Startup-only retained disposition for the authenticated schematic executable.  The old
     * process lease is discarded while operation/execution/completion identity and the checkpoint
     * remain unchanged; the manager must later prove the exact owner/dimension and rehydrate claims
     * before moving this ticket back to RUNNING.
     */
    private ChainTicket startupSchematicReattachCandidate(UUID nextNonce) {
        OwnershipGroup nextOwnership = new OwnershipGroup(
                ChainTicketState.WAITING_CONTEXT,
                Math.addExact(ownership.recordRevision(), 1L),
                null,
                Objects.requireNonNull(nextNonce, "nextNonce"),
                0L,
                ownership.completionOwnerKey());
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery,
                nextOwnership, completion);
    }

    private ChainTicket startupTerminalize(
            ChainTicketState terminalState,
            String reasonToken,
            long committedEpochMs,
            UUID outboxReceiptId,
            UUID nextNonce
    ) {
        if (!identity.completionReceiptId().equals(
                Objects.requireNonNull(outboxReceiptId, "outboxReceiptId"))) {
            throw new IllegalArgumentException("startup terminal receipt drift");
        }
        TerminalOutcome outcome = new TerminalOutcome(terminalState, reasonToken, committedEpochMs);
        CompletionOutbox outbox = CompletionOutbox.pending(outboxReceiptId, reasonToken);
        CompletionGroup envelope = CompletionGroup.complete(operationId(), outcome, outbox);
        OwnershipGroup nextOwnership = ownership.advance(terminalState, null, 0L, nextNonce);
        return new ChainTicket(identity, budget, plan, checkpoint, claims, recovery, nextOwnership, envelope);
    }

    public boolean immutableFoundationEquals(ChainTicket other) {
        return other != null && identity.equals(other.identity) && budget.equals(other.budget)
                && plan.equals(other.plan)
                && checkpoint.originalResumeCursor() == other.checkpoint.originalResumeCursor()
                && checkpoint.originalResumeStepId().equals(other.checkpoint.originalResumeStepId());
    }

    /**
     * Narrow foundation check for the one permitted identity mutation: adding the first durable
     * EllieGPS scope token. Removal and rebinding remain invalid.
     */
    public boolean immutableFoundationEqualsAfterInitialEllieGpsBind(ChainTicket other) {
        if (other == null || identity.ellieGpsScopeToken() != null
                || other.identity.ellieGpsScopeToken() == null) {
            return false;
        }
        IdentityGroup candidate = other.identity;
        return identity.schemaVersion() == candidate.schemaVersion()
                && identity.operationId().equals(candidate.operationId())
                && identity.executionId().equals(candidate.executionId())
                && identity.completionReceiptId().equals(candidate.completionReceiptId())
                && identity.semanticPlanHash().equals(candidate.semanticPlanHash())
                && identity.botUuid().equals(candidate.botUuid())
                && identity.ownerUuid().equals(candidate.ownerUuid())
                && identity.worldId().equals(candidate.worldId())
                && identity.dimensionId().equals(candidate.dimensionId())
                && identity.interruptionOriginToken().equals(candidate.interruptionOriginToken())
                && identity.interruptionAuthorityToken().equals(
                        candidate.interruptionAuthorityToken())
                && budget.equals(other.budget)
                && plan.equals(other.plan)
                && checkpoint.originalResumeCursor() == other.checkpoint.originalResumeCursor()
                && checkpoint.originalResumeStepId().equals(
                        other.checkpoint.originalResumeStepId());
    }

    public boolean pruneEligible(long nowEpochMs, long retentionMs) {
        if (!state().isTerminal() || !completion.isDurablyComplete()) {
            return false;
        }
        if (completion.outbox().ackState() != CompletionOutbox.AckState.ACKNOWLEDGED) {
            return completion.delivery().undeliverablePruneEligible(nowEpochMs);
        }
        return nowEpochMs >= completion.terminalOutcome().committedEpochMs()
                && nowEpochMs - completion.terminalOutcome().committedEpochMs() >= retentionMs;
    }

    public record IdentityGroup(
            int schemaVersion,
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            String semanticPlanHash,
            UUID botUuid,
            UUID ownerUuid,
            String worldId,
            String dimensionId,
            String interruptionOriginToken,
            String interruptionAuthorityToken,
            EllieGPSScopeToken ellieGpsScopeToken
    ) {
        public IdentityGroup(
                int schemaVersion,
                UUID operationId,
                UUID executionId,
                UUID completionReceiptId,
                String semanticPlanHash,
                UUID botUuid,
                UUID ownerUuid,
                String worldId,
                String dimensionId,
                String interruptionOriginToken,
                String interruptionAuthorityToken) {
            this(schemaVersion, operationId, executionId, completionReceiptId, semanticPlanHash,
                    botUuid, ownerUuid, worldId, dimensionId, interruptionOriginToken,
                    interruptionAuthorityToken, null);
        }

        public IdentityGroup {
            if (schemaVersion < RecoverySchema.LEGACY_TICKET_SCHEMA_VERSION
                    || schemaVersion > RecoverySchema.TICKET_SCHEMA_VERSION) {
                throw new IllegalArgumentException("unsupported ticket schema");
            }
            RecoveryIds.requireDistinct("ticket identity", operationId, executionId, completionReceiptId,
                    botUuid, ownerUuid);
            semanticPlanHash = RecoverySchema.requireSha256(semanticPlanHash, "semanticPlanHash");
            worldId = RecoverySchema.requireNamespacedId(worldId, "worldId");
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "dimensionId");
            interruptionOriginToken = RecoverySchema.requireToken(
                    interruptionOriginToken, "interruptionOriginToken");
            interruptionAuthorityToken = RecoverySchema.requireToken(
                    interruptionAuthorityToken, "interruptionAuthorityToken");
            if (ellieGpsScopeToken != null
                    && ellieGpsScopeToken.isScoped()
                    && !ownerUuid.equals(ellieGpsScopeToken.ownerUuid())) {
                throw new IllegalArgumentException("scoped EllieGPS token owner mismatches ticket owner");
            }
        }
    }

    /** Canonical, path-free durable identity for one EllieGPS dataset. */
    public record EllieGPSScopeToken(
            int version,
            String mode,
            UUID ownerUuid,
            String characterId
    ) {
        public EllieGPSScopeToken {
            if (version != 1) {
                throw new IllegalArgumentException("unsupported EllieGPS scope token version");
            }
            mode = RecoverySchema.requireToken(mode, "ellieGpsScopeToken.mode");
            if ("global".equals(mode)) {
                if (ownerUuid != null || characterId != null) {
                    throw new IllegalArgumentException("global EllieGPS token cannot carry scoped identity");
                }
            } else if ("scoped".equals(mode)) {
                Objects.requireNonNull(ownerUuid, "ellieGpsScopeToken.ownerUuid");
                characterId = CompanionCharacterId.of(characterId).value();
            } else {
                throw new IllegalArgumentException("unknown EllieGPS scope token mode");
            }
        }

        public static EllieGPSScopeToken global() {
            return new EllieGPSScopeToken(1, "global", null, null);
        }

        public static EllieGPSScopeToken scoped(
                UUID ownerUuid, CompanionCharacterId characterId) {
            CompanionCharacterId checked = Objects.requireNonNull(characterId, "characterId");
            return new EllieGPSScopeToken(1, "scoped", ownerUuid, checked.value());
        }

        public boolean isGlobal() {
            return "global".equals(mode);
        }

        public boolean isScoped() {
            return "scoped".equals(mode);
        }

        public EllieGPSStorageScope toStorageScope() {
            return isGlobal()
                    ? EllieGPSStorageScope.global()
                    : EllieGPSStorageScope.scoped(ownerUuid, CompanionCharacterId.of(characterId));
        }
    }

    public record BudgetGroup(
            long createdEpochMs,
            long createdServerTick,
            long absoluteHardDeadlineEpochMs,
            long originalActiveTickBudget
    ) {
        public BudgetGroup {
            if (createdEpochMs <= 0L || createdServerTick < 0L || absoluteHardDeadlineEpochMs <= createdEpochMs) {
                throw new IllegalArgumentException("invalid ticket epoch/tick budget");
            }
            if (originalActiveTickBudget < 1L
                    || originalActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("original active-tick budget out of bounds");
            }
        }
    }

    public record PlanGroup(DurableChainSnapshot snapshot, long capabilityBitmap) {
        public PlanGroup {
            Objects.requireNonNull(snapshot, "snapshot");
            if (capabilityBitmap < 0L) throw new IllegalArgumentException("negative capability bitmap");
        }
    }

    public record CheckpointGroup(
            int originalResumeCursor,
            String originalResumeStepId,
            StepBoundaryRecord lastStableBoundary,
            RecoveryCheckpoint current,
            ChainTicketState suspendedExecutorState,
            List<StepBoundaryRecord> boundaryRecords,
            List<ResourceReceipt> receiptLedger,
            List<String> frozenIdentityFingerprints
    ) {
        public CheckpointGroup {
            if (originalResumeCursor < 0 || originalResumeCursor >= RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("original resume cursor out of bounds");
            }
            originalResumeStepId = RecoverySchema.requireStepId(originalResumeStepId, "originalResumeStepId");
            if (suspendedExecutorState != null && suspendedExecutorState != ChainTicketState.RUNNING
                    && suspendedExecutorState != ChainTicketState.REACQUIRING
                    && suspendedExecutorState != ChainTicketState.REPLAYING) {
                throw new IllegalArgumentException("invalid suspended executor state");
            }
            boundaryRecords = normalizedBoundaries(boundaryRecords);
            if (lastStableBoundary != null && !boundaryRecords.contains(lastStableBoundary)) {
                throw new IllegalArgumentException("last stable boundary is absent from boundary ledger");
            }
            receiptLedger = normalizedReceipts(receiptLedger);
            frozenIdentityFingerprints = normalizedFingerprints(frozenIdentityFingerprints,
                    RecoverySchema.MAX_COMPONENT_ENTRIES, "frozenIdentityFingerprints");
        }
    }

    public record ClaimGroup(
            List<DesiredClaim> desiredClaims,
            List<EffectIntent> effectIntents,
            List<CreditIntent> creditIntents,
            ReconciliationReport lastReconciliation,
            String reconciliationSummaryToken
    ) {
        public ClaimGroup(List<DesiredClaim> desiredClaims, List<EffectIntent> effectIntents,
                          ReconciliationReport lastReconciliation, String reconciliationSummaryToken) {
            this(desiredClaims, effectIntents, List.of(), lastReconciliation,
                    reconciliationSummaryToken);
        }

        public ClaimGroup {
            Objects.requireNonNull(desiredClaims, "desiredClaims");
            if (desiredClaims.size() > RecoverySchema.MAX_CLAIMS) {
                throw new IllegalArgumentException("desired claim count out of bounds");
            }
            ArrayList<DesiredClaim> sorted = new ArrayList<>(desiredClaims);
            sorted.sort(Comparator.comparing(claim -> claim.claimId().toString()));
            HashSet<UUID> ids = new HashSet<>();
            for (DesiredClaim claim : sorted) {
                if (!ids.add(Objects.requireNonNull(claim, "desired claim").claimId())) {
                    throw new IllegalArgumentException("duplicate desired claim id");
                }
            }
            desiredClaims = List.copyOf(sorted);
            Objects.requireNonNull(effectIntents, "effectIntents");
            if (effectIntents.size() > RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("effect intent count out of bounds");
            }
            ArrayList<EffectIntent> sortedIntents = new ArrayList<>(effectIntents);
            sortedIntents.sort(Comparator.comparing(intent -> intent.intentId().toString()));
            HashSet<UUID> intentIds = new HashSet<>();
            for (EffectIntent intent : sortedIntents) {
                if (!intentIds.add(Objects.requireNonNull(intent, "effect intent").intentId())) {
                    throw new IllegalArgumentException("duplicate effect intent id");
                }
            }
            effectIntents = List.copyOf(sortedIntents);
            Objects.requireNonNull(creditIntents, "creditIntents");
            if (creditIntents.size() > RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("credit intent count out of bounds");
            }
            ArrayList<CreditIntent> sortedCredits = new ArrayList<>(creditIntents);
            sortedCredits.sort(Comparator.comparing(intent -> intent.intentId().toString()));
            HashSet<UUID> creditIds = new HashSet<>();
            HashSet<UUID> receiptIds = new HashSet<>();
            HashSet<String> withdrawalIds = new HashSet<>();
            for (CreditIntent intent : sortedCredits) {
                CreditIntent checked = Objects.requireNonNull(intent, "credit intent");
                if (!creditIds.add(checked.intentId()) || !receiptIds.add(checked.receiptId())) {
                    throw new IllegalArgumentException("duplicate credit intent/receipt id");
                }
                String withdrawalKey = checked.stepId() + '\u0000' + checked.attemptId()
                        + '\u0000' + checked.outputEffectId() + '\u0000' + checked.withdrawalOrdinal();
                if (!withdrawalIds.add(withdrawalKey)) {
                    throw new IllegalArgumentException("duplicate furnace withdrawal ordinal");
                }
            }
            creditIntents = List.copyOf(sortedCredits);
            reconciliationSummaryToken = RecoverySchema.requireToken(
                    reconciliationSummaryToken, "reconciliationSummaryToken");
        }
    }

    public record RecoveryGroup(
            RecoveryOverlay overlay,
            RecoveryRetryBudget retryBudget,
            long nextEligibleTick,
            String statusReasonToken
    ) {
        public RecoveryGroup {
            Objects.requireNonNull(retryBudget, "retryBudget");
            if (nextEligibleTick < 0L) throw new IllegalArgumentException("negative next eligible tick");
            statusReasonToken = RecoverySchema.requireToken(statusReasonToken, "statusReasonToken");
        }
    }

    public record OwnershipGroup(
            ChainTicketState state,
            long recordRevision,
            UUID leaseOwner,
            UUID leaseNonce,
            long leaseExpiryEpochMs,
            UUID completionOwnerKey
    ) {
        public OwnershipGroup {
            Objects.requireNonNull(state, "state");
            if (recordRevision < 0L) throw new IllegalArgumentException("negative record revision");
            Objects.requireNonNull(leaseNonce, "leaseNonce");
            Objects.requireNonNull(completionOwnerKey, "completionOwnerKey");
            if ((leaseOwner == null) != (leaseExpiryEpochMs == 0L) || leaseExpiryEpochMs < 0L) {
                throw new IllegalArgumentException("lease owner/expiry mismatch");
            }
        }

        public OwnershipGroup advance(
                ChainTicketState nextState,
                UUID nextLeaseOwner,
                long nextLeaseExpiryEpochMs,
                UUID nextNonce
        ) {
            return new OwnershipGroup(nextState, Math.addExact(recordRevision, 1L), nextLeaseOwner,
                    Objects.requireNonNull(nextNonce, "nextNonce"), nextLeaseExpiryEpochMs,
                    completionOwnerKey);
        }
    }

    public record TerminalOutcome(ChainTicketState terminalState, String reasonToken, long committedEpochMs,
            SchematicBuildTruth truth) {
        public TerminalOutcome(ChainTicketState terminalState, String reasonToken, long committedEpochMs) {
            this(terminalState, reasonToken, committedEpochMs, null);
        }
        public TerminalOutcome {
            if (!Objects.requireNonNull(terminalState, "terminalState").isTerminal()) {
                throw new IllegalArgumentException("invalid durable terminal outcome state");
            }
            reasonToken = RecoverySchema.requireToken(reasonToken, "terminal reasonToken");
            if (committedEpochMs <= 0L) throw new IllegalArgumentException("invalid terminal commit epoch");
            if (truth != null) {
                if (!reasonToken.equals(truth.reasonToken())) {
                    throw new IllegalArgumentException("terminal reason/truth mismatch");
                }
                boolean succeeded = truth.status() == SchematicBuildTruth.Status.SUCCESS
                        || truth.status() == SchematicBuildTruth.Status.ALREADY_INTACT;
                if (succeeded != (terminalState == ChainTicketState.SUCCEEDED)
                        || (truth.status() == SchematicBuildTruth.Status.CANCELLED)
                        != (terminalState == ChainTicketState.CANCELLED)) {
                    throw new IllegalArgumentException("terminal state/truth status mismatch");
                }
            }
        }
    }

    public record CompletionOutbox(
            UUID receiptId,
            String playerReasonToken,
            String modelReasonToken,
            List<String> argumentTokens,
            AckState ackState,
            SchematicBuildTruth truth
    ) {
        public CompletionOutbox(UUID receiptId, String playerReasonToken, String modelReasonToken,
                List<String> argumentTokens, AckState ackState) {
            this(receiptId, playerReasonToken, modelReasonToken, argumentTokens, ackState, null);
        }
        public CompletionOutbox {
            Objects.requireNonNull(receiptId, "receiptId");
            if (truth != null && !receiptId.equals(truth.deliveryId())) {
                throw new IllegalArgumentException("truth delivery identity mismatch");
            }
            playerReasonToken = RecoverySchema.requireToken(playerReasonToken, "playerReasonToken");
            modelReasonToken = RecoverySchema.requireToken(modelReasonToken, "modelReasonToken");
            Objects.requireNonNull(argumentTokens, "argumentTokens");
            if (argumentTokens.size() > RecoverySchema.MAX_FEEDBACK_ARGUMENTS) {
                throw new IllegalArgumentException("too many outbox arguments");
            }
            ArrayList<String> bounded = new ArrayList<>(argumentTokens.size());
            for (String argument : argumentTokens) {
                bounded.add(RecoverySchema.requireAscii(argument, 1,
                        RecoverySchema.MAX_FEEDBACK_ARGUMENT_CHARS, "outbox argument"));
            }
            argumentTokens = List.copyOf(bounded);
            Objects.requireNonNull(ackState, "ackState");
        }

        public static CompletionOutbox pending(UUID receiptId, String reasonToken) {
            return new CompletionOutbox(receiptId, reasonToken, reasonToken, List.of(), AckState.PENDING);
        }

        public static CompletionOutbox pending(
                UUID receiptId,
                String playerReasonToken,
                String modelReasonToken,
                List<String> argumentTokens,
                SchematicBuildTruth truth
        ) {
            return new CompletionOutbox(receiptId, playerReasonToken, modelReasonToken,
                    argumentTokens, AckState.PENDING, truth);
        }

        public CompletionOutbox acknowledged() {
            return new CompletionOutbox(receiptId, playerReasonToken, modelReasonToken,
                    argumentTokens, AckState.ACKNOWLEDGED, truth);
        }

        public enum AckState { PENDING, ACKNOWLEDGED }
    }

    public record CompletionGroup(
            TerminalOutcome terminalOutcome,
            CompletionOutbox outbox,
            String completionChecksum,
            TicketOutboxDispatcher.DeliveryRecord delivery
    ) {
    public CompletionGroup {
            if (outbox != null && terminalOutcome == null) {
                throw new IllegalArgumentException("outbox without terminal outcome");
            }
            if (terminalOutcome != null && outbox == null) {
                throw new IllegalArgumentException("terminal outcome without outbox");
            }
            if (terminalOutcome != null
                    && ((terminalOutcome.truth() == null) != (outbox.truth() == null)
                    || (terminalOutcome.truth() != null
                    && !terminalOutcome.truth().equals(outbox.truth())))) {
                throw new IllegalArgumentException("terminal/outbox truth mismatch");
            }
            if (completionChecksum != null && (terminalOutcome == null || outbox == null)) {
                throw new IllegalArgumentException("checksum without complete terminal payload");
            }
            if ((terminalOutcome == null) != (delivery == null)) {
                throw new IllegalArgumentException("delivery state/terminal outcome mismatch");
            }
            if (delivery != null && (!delivery.receiptId().equals(outbox.receiptId())
                    || delivery.terminalCommittedEpochMs() != terminalOutcome.committedEpochMs())) {
                throw new IllegalArgumentException("delivery state drifts from terminal envelope");
            }
            if (delivery != null && terminalOutcome.truth() != null
                    && (!terminalOutcome.truth().operationId().equals(delivery.operationId())
                    || !terminalOutcome.truth().deliveryId().equals(outbox.receiptId()))) {
                throw new IllegalArgumentException("schematic truth identity mismatch");
            }
            if (completionChecksum != null) {
                completionChecksum = RecoverySchema.requireSha256(completionChecksum, "completionChecksum");
                if (!completionChecksum.equals(checksum(terminalOutcome, outbox, delivery))) {
                    throw new IllegalArgumentException("terminal envelope checksum mismatch");
                }
            }
        }

        public static CompletionGroup empty() {
            return new CompletionGroup(null, null, null, null);
        }

        public static CompletionGroup complete(
                UUID operationId,
                TerminalOutcome outcome,
                CompletionOutbox outbox
        ) {
            TicketOutboxDispatcher.DeliveryRecord delivery =
                    TicketOutboxDispatcher.DeliveryRecord.pending(
                            Objects.requireNonNull(operationId, "operationId"),
                            outbox.receiptId(), outcome.reasonToken(), outcome.committedEpochMs());
            return new CompletionGroup(outcome, outbox, checksum(outcome, outbox, delivery), delivery);
        }

        public static CompletionGroup complete(
                TerminalOutcome outcome,
                CompletionOutbox outbox,
                TicketOutboxDispatcher.DeliveryRecord delivery
        ) {
            return new CompletionGroup(outcome, outbox, checksum(outcome, outbox, delivery), delivery);
        }

        public boolean isDurablyComplete() {
            return terminalOutcome != null && outbox != null && completionChecksum != null;
        }

    private static String checksum(
                TerminalOutcome outcome,
                CompletionOutbox outbox,
                TicketOutboxDispatcher.DeliveryRecord delivery
        ) {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(outbox, "outbox");
            StringBuilder canonical = new StringBuilder();
            canonical.append(outcome.terminalState().name()).append('\n')
                    .append(outcome.reasonToken()).append('\n')
                    .append(outcome.committedEpochMs()).append('\n')
                    .append(outbox.receiptId()).append('\n')
                    .append(outbox.playerReasonToken()).append('\n')
                    .append(outbox.modelReasonToken()).append('\n')
                    .append(outbox.ackState().name()).append('\n');
            outbox.argumentTokens().forEach(value -> canonical.append(value).append('\n'));
            canonical.append(delivery.operationId()).append('\n')
                    .append(delivery.receiptId()).append('\n')
                    .append(delivery.controlledReason()).append('\n')
                    .append(delivery.terminalCommittedEpochMs()).append('\n')
                    .append(delivery.attempts()).append('\n')
                    .append(delivery.nextEligibleEpochMs()).append('\n')
                    .append(delivery.state().name()).append('\n')
                    .append(delivery.deliveryTerminalEpochMs()).append('\n')
                    .append(delivery.undeliverableReason() == null
                            ? "none" : delivery.undeliverableReason().name()).append('\n');
            appendTruth(canonical, outcome.truth());
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(64);
                for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
                return hex.toString();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable");
            }
        }

        private static void appendTruth(StringBuilder canonical, SchematicBuildTruth truth) {
            if (truth == null) {
                return;
            }
            canonical.append("schematic-truth:v").append(truth.schemaVersion()).append('\n')
                    .append(truth.operationId()).append('\n')
                    .append(truth.deliveryId()).append('\n')
                    .append(truth.status().name()).append('\n')
                    .append(truth.causeCategory().name()).append('\n')
                    .append(truth.reasonToken()).append('\n')
                    .append(truth.ownerCategory().name()).append('\n')
                    .append(truth.mode().name()).append('\n')
                    .append(truth.dimensionId()).append('\n')
                    .append(truth.origin().x()).append('\n')
                    .append(truth.origin().y()).append('\n')
                    .append(truth.origin().z()).append('\n')
                    .append(truth.rotationToken()).append('\n')
                    .append(truth.structure().canonicalName()).append('\n')
                    .append(truth.structure().playerNameKey()).append('\n')
                    .append(truth.structure().catalogRevision()).append('\n')
                    .append(truth.structure().catalogGeneration()).append('\n')
                    .append(truth.structure().payloadHash()).append('\n')
                    .append(truth.structure().semanticFingerprint()).append('\n')
                    .append(truth.structure().orientedFingerprint()).append('\n')
                    .append(truth.mutationOccurred()).append('\n')
                    .append(truth.clearedCount()).append('\n')
                    .append(truth.placedCount()).append('\n')
                    .append(truth.scaffoldCount()).append('\n')
                    .append(truth.completedLogicalUnits()).append('\n')
                    .append(truth.totalLogicalUnits()).append('\n')
                    .append(truth.residueTokens().size()).append('\n');
            truth.residueTokens().forEach(value -> canonical.append(value).append('\n'));
            canonical.append(truth.degradationTokens().size()).append('\n');
            truth.degradationTokens().forEach(value -> canonical.append(value).append('\n'));
            canonical.append(truth.repairEligible()).append('\n');
            if (truth.repairTarget() == null) {
                canonical.append("repair-target:none\n");
            } else {
                canonical.append("repair-target:present\n")
                        .append(truth.repairTarget().selector()).append('\n')
                        .append(truth.repairTarget().dimensionId()).append('\n')
                        .append(truth.repairTarget().origin().x()).append('\n')
                        .append(truth.repairTarget().origin().y()).append('\n')
                        .append(truth.repairTarget().origin().z()).append('\n')
                        .append(truth.repairTarget().rotationToken()).append('\n');
            }
            canonical.append(truth.waitContext().kind().name()).append('\n')
                    .append(truth.waitContext().reasonToken()).append('\n')
                    .append(truth.waitContext().waitedTicks()).append('\n')
                    .append(truth.waitContext().nextEligibleTick()).append('\n')
                    .append(truth.waitContext().footprintLoaded()).append('\n');
        }

    }

    private static List<StepBoundaryRecord> normalizedBoundaries(List<StepBoundaryRecord> values) {
        Objects.requireNonNull(values, "boundaryRecords");
        StepBoundaryRecord.validateAggregate(values);
        ArrayList<StepBoundaryRecord> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.comparingLong(StepBoundaryRecord::sequence)
                .thenComparing(boundary -> boundary.boundaryId().toString()));
        HashSet<UUID> ids = new HashSet<>();
        for (StepBoundaryRecord boundary : sorted) {
            if (!ids.add(boundary.boundaryId())) throw new IllegalArgumentException("duplicate boundary id");
        }
        return List.copyOf(sorted);
    }

    private static List<ResourceReceipt> normalizedReceipts(List<ResourceReceipt> values) {
        Objects.requireNonNull(values, "receiptLedger");
        if (values.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("receipt ledger count out of bounds");
        }
        ArrayList<ResourceReceipt> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.comparingLong(ResourceReceipt::sequence)
                .thenComparing(receipt -> receipt.receiptId().toString()));
        HashSet<UUID> ids = new HashSet<>();
        for (ResourceReceipt receipt : sorted) {
            if (!ids.add(Objects.requireNonNull(receipt, "receipt").receiptId())) {
                throw new IllegalArgumentException("duplicate receipt id");
            }
        }
        return List.copyOf(sorted);
    }

    private static List<String> normalizedFingerprints(List<String> values, int max, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > max) throw new IllegalArgumentException(field + " count out of bounds");
        ArrayList<String> checked = new ArrayList<>(values.size());
        for (String value : values) checked.add(RecoverySchema.requireSha256(value, field));
        if (checked.stream().distinct().count() != checked.size()) {
            throw new IllegalArgumentException(field + " contains duplicates");
        }
        return List.copyOf(checked);
    }

    private static boolean operationIdMatches(IdentityGroup identity, RecoveryOverlay overlay) {
        return identity.operationId().equals(overlay.operationId())
                && identity.executionId().equals(overlay.executionId())
                && identity.semanticPlanHash().equals(overlay.semanticPlanHash());
    }

    private static void validateDesiredClaims(
            DurableChainSnapshot snapshot,
            List<DesiredClaim> desiredClaims
    ) {
        Map<UUID, ResourceClaim> frozenClaims = new HashMap<>();
        Map<UUID, String> consumerIds = new HashMap<>();
        Map<UUID, Integer> consumerOrders = new HashMap<>();
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceClaim claim : step.inputs()) {
                if (frozenClaims.putIfAbsent(claim.demandId(), claim) != null) {
                    throw new IllegalArgumentException("duplicate frozen snapshot claim id");
                }
                consumerIds.put(claim.demandId(), step.stepId());
                consumerOrders.put(claim.demandId(), step.order());
            }
        }
        if (desiredClaims.size() != frozenClaims.size()) {
            throw new IllegalArgumentException("desired claim set does not cover frozen snapshot claims");
        }
        for (DesiredClaim desired : desiredClaims) {
            ResourceClaim frozen = frozenClaims.get(desired.claimId());
            if (!Objects.equals(frozen, desired.claim())
                    || !Objects.equals(consumerIds.get(desired.claimId()), desired.consumerStepId())
                    || !Objects.equals(consumerOrders.get(desired.claimId()), desired.consumerOrder())) {
                throw new IllegalArgumentException("desired claim drifts from frozen snapshot claim");
            }
        }
    }

    private static void validateReconciliationReport(ClaimGroup claims) {
        ReconciliationReport report = claims.lastReconciliation();
        if (report == null) return;
        HashSet<UUID> desiredIds = new HashSet<>();
        claims.desiredClaims().forEach(claim -> desiredIds.add(claim.claimId()));
        boolean unknown = report.allocations().stream().anyMatch(value -> !desiredIds.contains(value.claimId()))
                || report.deficits().stream().anyMatch(value -> !desiredIds.contains(value.claimId()))
                || report.statuses().stream().anyMatch(value -> !desiredIds.contains(value.claimId()))
                || report.ambiguities().stream().anyMatch(value -> !desiredIds.contains(value.claimId()));
        if (unknown) throw new IllegalArgumentException("reconciliation report references an unknown claim");
    }

    private static void validateEffectIntents(
            IdentityGroup identity,
            DurableChainSnapshot snapshot,
            ClaimGroup claims
    ) {
        Map<UUID, DesiredClaim> desiredById = new HashMap<>();
        claims.desiredClaims().forEach(claim -> desiredById.put(claim.claimId(), claim));
        HashSet<String> stepIds = new HashSet<>();
        snapshot.steps().forEach(step -> stepIds.add(step.stepId()));
        for (EffectIntent intent : claims.effectIntents()) {
            DesiredClaim claim = desiredById.get(intent.claimId());
            if (!identity.operationId().equals(intent.operationId()) || claim == null
                    || !stepIds.contains(intent.stepId())
                    || intent.claimReconciledBeforeUnits() > claim.reconciledUnits()) {
                throw new IllegalArgumentException("effect intent drifts from frozen operation/claim authority");
            }
        }
    }

    private static void validateCreditIntents(
            IdentityGroup identity,
            DurableChainSnapshot snapshot,
            ClaimGroup claims
    ) {
        Map<String, StepRecoveryContract> steps = new HashMap<>();
        snapshot.steps().forEach(step -> steps.put(step.stepId(), step));
        for (CreditIntent intent : claims.creditIntents()) {
            StepRecoveryContract step = steps.get(intent.stepId());
            boolean knownOutput = step != null && step.outputs().stream()
                    .anyMatch(output -> output.effectId().equals(intent.outputEffectId()));
            if (!identity.operationId().equals(intent.operationId())
                    || !identity.executionId().equals(intent.executionId()) || !knownOutput) {
                throw new IllegalArgumentException("credit intent drifts from frozen operation/output authority");
            }
        }
    }
}
