package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * One operation-scoped durable reservation authority.
 *
 * <p>This service owns desired-claim availability and typed debit ordering. The supplied observer,
 * guard, mutation port, and write barrier own platform inventory enumeration, execution authority,
 * physical mutation, and persistence respectively.
 */
public final class ClaimBackedReservationService {

    private final ClaimAuthorityRegistry authorityRegistry;
    private final ClaimAuthorityRegistry.AuthorityLease authorityLease;
    private final ClaimAllocator allocator;
    private final LiveCustodyObserver observer;
    private final DebitGuard debitGuard;
    private final CreditGuard creditGuard;
    private final DebitMutationPort mutationPort;
    private final ClaimMutationSink mutationSink;
    private final RecoveryFaultInjector faultInjector;
    private final boolean strictDurableMode;
    private final Map<UUID, DesiredClaim> claims;
    private final Map<UUID, EffectIntent> intents = new HashMap<>();
    private final Map<UUID, CreditIntent> creditIntents = new HashMap<>();
    private Map<UUID, Long> pendingProductionCapacity;
    private String activeConsumerStepId;
    private UUID activeConsumerAttemptId;
    private long allocationEpoch;
    private ReconciliationReport currentReport;
    private LiveClaimObservation currentObservation;
    private List<ClaimDeficit> explicitDeficits;
    private PendingRecount pendingRecount;
    private String recountPersistenceFailure;
    private PendingTerminalRelease pendingTerminalRelease;

    private ClaimBackedReservationService(
            ClaimAuthorityRegistry authorityRegistry,
            ClaimAuthorityRegistry.AuthorityLease authorityLease,
            List<DesiredClaim> desiredClaims,
            ReconciliationReport decodedSummary,
            long initialEpoch,
            ClaimAllocator allocator,
            LiveCustodyObserver observer,
            DebitGuard debitGuard,
            CreditGuard creditGuard,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink,
            List<EffectIntent> persistedDebitIntents,
            List<CreditIntent> persistedCreditIntents,
            Map<UUID, Long> pendingProductionCapacity,
            boolean strictDurableMode,
            RecoveryFaultInjector faultInjector
    ) {
        this.authorityRegistry = authorityRegistry;
        this.authorityLease = authorityLease;
        this.allocator = allocator;
        this.observer = observer;
        this.debitGuard = debitGuard;
        this.creditGuard = creditGuard;
        this.mutationPort = mutationPort;
        this.mutationSink = mutationSink;
        this.faultInjector = faultInjector;
        this.strictDurableMode = strictDurableMode;
        this.claims = normalizedClaims(desiredClaims);
        this.pendingProductionCapacity = normalizedPendingCapacity(
                this.claims, pendingProductionCapacity);
        hydrateDebitIntents(persistedDebitIntents);
        hydrateCreditIntents(persistedCreditIntents);
        this.allocationEpoch = initialEpoch;
        if (decodedSummary == null) {
            this.explicitDeficits = List.of();
        } else {
            this.currentReport = decodedSummary.stale();
            this.explicitDeficits = decodedSummary.deficits();
            long decodedEpoch = decodedSummary.observationEpoch();
            if (decodedEpoch == Long.MAX_VALUE) {
                throw new IllegalArgumentException("decoded allocation epoch is exhausted");
            }
            this.allocationEpoch = Math.max(initialEpoch, decodedEpoch + 1L);
        }
    }

    public static OpenResult openDurable(
            ClaimAuthorityRegistry authorityRegistry,
            UUID operationId,
            UUID authorityId,
            List<DesiredClaim> desiredClaims,
            ClaimAllocator allocator,
            LiveCustodyObserver observer,
            DebitGuard debitGuard,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink,
            boolean strictDurableMode
    ) {
        return openDurable(
                authorityRegistry, operationId, authorityId, desiredClaims, null, 0L, allocator,
                observer, debitGuard, request -> CreditGuard.Decision.authorized(), mutationPort,
                mutationSink, List.of(), List.of(), Map.of(), strictDurableMode,
                RecoveryFaultInjector.NONE);
    }

    public static OpenResult openDurable(
            ClaimAuthorityRegistry authorityRegistry,
            UUID operationId,
            UUID authorityId,
            List<DesiredClaim> desiredClaims,
            ReconciliationReport decodedSummary,
            long initialEpoch,
            ClaimAllocator allocator,
            LiveCustodyObserver observer,
            DebitGuard debitGuard,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink,
            boolean strictDurableMode
    ) {
        return openDurable(
                authorityRegistry, operationId, authorityId, desiredClaims, decodedSummary,
                initialEpoch, allocator, observer, debitGuard,
                request -> CreditGuard.Decision.authorized(), mutationPort, mutationSink,
                List.of(), List.of(), Map.of(),
                strictDurableMode, RecoveryFaultInjector.NONE);
    }

    /** Explicit fault boundary used by deterministic crash-window tests and runtime injection. */
    public static OpenResult openDurable(
            ClaimAuthorityRegistry authorityRegistry,
            UUID operationId,
            UUID authorityId,
            List<DesiredClaim> desiredClaims,
            ReconciliationReport decodedSummary,
            long initialEpoch,
            ClaimAllocator allocator,
            LiveCustodyObserver observer,
            DebitGuard debitGuard,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink,
            boolean strictDurableMode,
            RecoveryFaultInjector faultInjector
    ) {
        return openDurable(
                authorityRegistry, operationId, authorityId, desiredClaims, decodedSummary,
                initialEpoch, allocator, observer, debitGuard,
                request -> CreditGuard.Decision.authorized(), mutationPort, mutationSink,
                List.of(), List.of(), Map.of(), strictDurableMode, faultInjector);
    }

    /** Full runtime opening seam, including ticket-decoded intents and quantitative producer provenance. */
    public static OpenResult openDurable(
            ClaimAuthorityRegistry authorityRegistry,
            UUID operationId,
            UUID authorityId,
            List<DesiredClaim> desiredClaims,
            ReconciliationReport decodedSummary,
            long initialEpoch,
            ClaimAllocator allocator,
            LiveCustodyObserver observer,
            DebitGuard debitGuard,
            CreditGuard creditGuard,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink,
            List<EffectIntent> persistedDebitIntents,
            List<CreditIntent> persistedCreditIntents,
            Map<UUID, Long> pendingProductionCapacity,
            boolean strictDurableMode,
            RecoveryFaultInjector faultInjector
    ) {
        Objects.requireNonNull(authorityRegistry, "authorityRegistry");
        operationId = RecoveryIds.require(operationId, "operationId");
        authorityId = RecoveryIds.require(authorityId, "authorityId");
        if (initialEpoch < 0L || initialEpoch == Long.MAX_VALUE) {
            throw new IllegalArgumentException("initial allocation epoch out of bounds");
        }
        Objects.requireNonNull(allocator, "allocator");
        Objects.requireNonNull(observer, "observer");
        Objects.requireNonNull(debitGuard, "debitGuard");
        Objects.requireNonNull(creditGuard, "creditGuard");
        Objects.requireNonNull(mutationPort, "mutationPort");
        Objects.requireNonNull(mutationSink, "mutationSink");
        Objects.requireNonNull(faultInjector, "faultInjector");
        Objects.requireNonNull(persistedDebitIntents, "persistedDebitIntents");
        Objects.requireNonNull(persistedCreditIntents, "persistedCreditIntents");
        Objects.requireNonNull(pendingProductionCapacity, "pendingProductionCapacity");
        normalizedClaims(desiredClaims);
        if (decodedSummary != null && decodedSummary.observationEpoch() == Long.MAX_VALUE) {
            return new OpenResult(OpenStatus.EPOCH_EXHAUSTED, null, null);
        }
        ClaimAuthorityRegistry.SelectionResult selection = authorityRegistry.select(
                operationId, authorityId, ClaimAuthorityRegistry.ReservationMode.DURABLE_CLAIMS);
        if (!selection.selectedNow()) {
            OpenStatus status = selection.status() == ClaimAuthorityRegistry.SelectionStatus.MODE_CONFLICT
                    ? OpenStatus.MODE_CONFLICT : OpenStatus.AUTHORITY_CONFLICT;
            return new OpenResult(status, null, selection.lease());
        }
        ClaimBackedReservationService service = new ClaimBackedReservationService(
                authorityRegistry, selection.lease(), desiredClaims, decodedSummary, initialEpoch,
                allocator, observer, debitGuard, creditGuard, mutationPort, mutationSink,
                persistedDebitIntents, persistedCreditIntents, pendingProductionCapacity,
                strictDurableMode, faultInjector);
        return new OpenResult(OpenStatus.OPENED, service, selection.lease());
    }

    public UUID operationId() {
        return authorityLease.operationId();
    }

    public long allocationEpoch() {
        return allocationEpoch;
    }

    public List<DesiredClaim> desiredClaims() {
        return List.copyOf(claims.values());
    }

    /** Returns the next ordinal from hydrated and in-flight credit intents. */
    public long nextWithdrawalOrdinal(UUID attemptId, UUID outputEffectId, UUID parentReceiptId) {
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        outputEffectId = RecoveryIds.require(outputEffectId, "outputEffectId");
        parentReceiptId = RecoveryIds.require(parentReceiptId, "parentReceiptId");
        if (activeConsumerStepId == null || !attemptId.equals(activeConsumerAttemptId)) {
            throw new IllegalStateException("credit ordinal requires the active consumer attempt");
        }
        long max = -1L;
        for (CreditIntent intent : creditIntents.values()) {
            if (!intent.operationId().equals(operationId())
                    || !intent.stepId().equals(activeConsumerStepId)
                    || !intent.attemptId().equals(attemptId)
                    || !intent.outputEffectId().equals(outputEffectId)) continue;
            long ordinal = intent.withdrawalOrdinal();
            UUID expectedIntentId = deriveWithdrawalId(parentReceiptId, attemptId, ordinal, "intent");
            UUID expectedReceiptId = deriveWithdrawalId(parentReceiptId, attemptId, ordinal, "receipt");
            boolean legacy = ordinal == 0L && intent.receiptId().equals(parentReceiptId);
            if ((intent.intentId().equals(expectedIntentId) && intent.receiptId().equals(expectedReceiptId))
                    || legacy) max = Math.max(max, ordinal);
        }
        if (max == Long.MAX_VALUE) throw new IllegalStateException("credit withdrawal ordinal exhausted");
        return max + 1L;
    }

    /** Stable identity derivation shared by allocation and restart validation. */
    public static UUID deriveWithdrawalId(
            UUID parentReceiptId, UUID attemptId, long withdrawalOrdinal, String kind) {
        parentReceiptId = RecoveryIds.require(parentReceiptId, "parentReceiptId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        if (withdrawalOrdinal < 0L) throw new IllegalArgumentException("withdrawal ordinal must be non-negative");
        kind = RecoverySchema.requireToken(kind, "withdrawal identity kind");
        return UUID.nameUUIDFromBytes((parentReceiptId + ":" + attemptId + ":"
                + withdrawalOrdinal + ":" + kind).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public List<ClaimDeficit> explicitDeficits() {
        return explicitDeficits;
    }

    /** Refreshes quantitative producer provenance when the durable completed-step set advances. */
    public void updatePendingProductionCapacity(Map<UUID, Long> capacity) {
        pendingProductionCapacity = normalizedPendingCapacity(claims, capacity);
        invalidateEpoch("pending_production_capacity_changed");
    }

    /** Selects the sole live consumer identity allowed to debit or credit this authority. */
    public void enterConsumer(String stepId, UUID attemptId) {
        activeConsumerStepId = RecoverySchema.requireStepId(stepId, "stepId");
        activeConsumerAttemptId = RecoveryIds.require(attemptId, "attemptId");
    }

    /** Returns the one persisted exact debit owned by an authenticated schematic child attempt. */
    public Optional<EffectIntent> exactDebitIntent(
            String rootConsumerStepId,
            UUID childAttemptId,
            ResourceKey exactKey) {
        String checkedStep = RecoverySchema.requireStepId(
                rootConsumerStepId, "rootConsumerStepId");
        UUID checkedAttempt = RecoveryIds.require(childAttemptId, "childAttemptId");
        Objects.requireNonNull(exactKey, "exactKey");
        List<EffectIntent> matching = intents.values().stream()
                .filter(intent -> operationId().equals(intent.operationId()))
                .filter(intent -> checkedStep.equals(intent.stepId()))
                .filter(intent -> checkedAttempt.equals(intent.attemptId()))
                .filter(intent -> intent.authorizedResources().stream()
                        .anyMatch(amount -> exactKey.equals(amount.resource())))
                .toList();
        if (matching.size() > 1) {
            throw new IllegalStateException("multiple exact debits for one child attempt");
        }
        return matching.stream().findFirst();
    }

    /** At most one exact material debit may belong to a keyed schematic Place attempt. */
    public Optional<EffectIntent> debitIntentForAttempt(
            String rootConsumerStepId,
            UUID childAttemptId) {
        String checkedStep = RecoverySchema.requireStepId(
                rootConsumerStepId, "rootConsumerStepId");
        UUID checkedAttempt = RecoveryIds.require(childAttemptId, "childAttemptId");
        List<EffectIntent> matching = intents.values().stream()
                .filter(intent -> operationId().equals(intent.operationId()))
                .filter(intent -> checkedStep.equals(intent.stepId()))
                .filter(intent -> checkedAttempt.equals(intent.attemptId()))
                .toList();
        if (matching.size() > 1) {
            throw new IllegalStateException("multiple debits for one schematic child attempt");
        }
        return matching.stream().findFirst();
    }

    /**
     * Produces the exact claim-group half of a step-boundary CAS without changing live authority.
     * The coordinator must journal {@link StepActivationCandidate#nextClaims()} with the completed
     * boundary in one ticket revision, then call {@link #installStepActivation} from that durable ack.
     */
    public StepActivationCandidate prepareStepActivation(
            String stepId,
            UUID attemptId,
            Map<UUID, Long> capacity
    ) {
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        if (!authorityRegistry.owns(authorityLease)) {
            throw new IllegalStateException("durable claim authority lost before step activation");
        }
        if (activeConsumerStepId != null || activeConsumerAttemptId != null) {
            throw new IllegalStateException("previous durable consumer remains active");
        }
        Map<UUID, Long> normalizedCapacity = normalizedPendingCapacity(claims, capacity);
        List<DesiredClaim> expected = List.copyOf(claims.values());
        ArrayList<DesiredClaim> activated = new ArrayList<>(expected.size());
        for (DesiredClaim claim : expected) {
            boolean target = claim.consumerStepId().equals(stepId);
            boolean outstanding = claim.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED
                    || claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE;
            if (target && claim.lifecycle() == DesiredClaim.DurableLifecycle.RELEASED) {
                throw new IllegalStateException("released claim cannot be reactivated");
            }
            DesiredClaim.DurableLifecycle lifecycle = target && outstanding
                    ? DesiredClaim.DurableLifecycle.DUE : claim.lifecycle();
            DesiredClaim.ProductionState production = target && outstanding
                    ? (normalizedCapacity.getOrDefault(claim.claimId(), 0L) > 0L
                            ? DesiredClaim.ProductionState.PENDING_PRODUCTION
                            : DesiredClaim.ProductionState.EXPECTED_LIVE)
                    : claim.productionState();
            activated.add(new DesiredClaim(
                    claim.claim(), claim.consumerStepId(), claim.consumerOrder(), target && outstanding,
                    claim.mode(), lifecycle, production, claim.custodyIdentity(), claim.lifetime(),
                    claim.speciesPreference(), claim.sourceBindingIds(), claim.reconciledUnits()));
        }
        return new StepActivationCandidate(operationId(), stepId, attemptId, expected,
                List.copyOf(activated), normalizedCapacity);
    }

    /** Installs a prepared activation only after the same claims are visible in the published ticket. */
    public void installStepActivation(
            StepActivationCandidate candidate,
            List<DesiredClaim> durablyAcknowledgedClaims
    ) {
        Objects.requireNonNull(candidate, "candidate");
        List<DesiredClaim> acknowledged = List.copyOf(
                Objects.requireNonNull(durablyAcknowledgedClaims, "durablyAcknowledgedClaims"));
        if (!operationId().equals(candidate.operationId())
                || !acknowledged.equals(candidate.nextClaims())) {
            throw new IllegalStateException("step activation durable acknowledgement mismatch");
        }
        List<DesiredClaim> current = List.copyOf(claims.values());
        if (current.equals(candidate.nextClaims())
                && candidate.stepId().equals(activeConsumerStepId)
                && candidate.attemptId().equals(activeConsumerAttemptId)
                && candidate.pendingProductionCapacity().equals(pendingProductionCapacity)) {
            return;
        }
        if (!authorityRegistry.owns(authorityLease) || !current.equals(candidate.expectedClaims())
                || activeConsumerStepId != null || activeConsumerAttemptId != null) {
            throw new IllegalStateException("step activation authority or expected claims changed");
        }
        claims.clear();
        candidate.nextClaims().forEach(value -> claims.put(value.claimId(), value));
        pendingProductionCapacity = candidate.pendingProductionCapacity();
        activeConsumerStepId = candidate.stepId();
        activeConsumerAttemptId = candidate.attemptId();
        invalidateEpoch("step_claims_activated");
    }

    public void leaveConsumer(String stepId, UUID attemptId) {
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        if (!stepId.equals(activeConsumerStepId) || !attemptId.equals(activeConsumerAttemptId)) {
            throw new IllegalStateException("active consumer step/attempt mismatch");
        }
        activeConsumerStepId = null;
        activeConsumerAttemptId = null;
    }

    public ReconciliationReport currentReport() {
        return currentReport;
    }

    /**
     * Retries a report write after physical completion. The caller must hold terminal ownership;
     * ordinary execution keeps its latched failure and no debit/credit intent is reset here.
     */
    public RecountResult recountForTerminalCapture() {
        if (recountPersistenceFailure != null) {
            recountPersistenceFailure = null;
            currentObservation = null;
            currentReport = null;
        }
        return recount();
    }

    /** Fresh server-thread recount. Unknown custody is represented by status, never by zero stock. */
    public RecountResult recount() {
        if (!authorityRegistry.owns(authorityLease)) {
            return new RecountResult(RecountStatus.AUTHORITY_LOST, null, "authority_lost");
        }
        if (recountPersistenceFailure != null) {
            return new RecountResult(
                    RecountStatus.PERSIST_REJECTED, null, recountPersistenceFailure);
        }
        if (pendingRecount != null) {
            WritePoll write = pollWrite(pendingRecount.write(), "report_write_rejected");
            if (write.pending()) {
                return new RecountResult(RecountStatus.PERSIST_PENDING, null, "recount_persist_pending");
            }
            PendingRecount completed = pendingRecount;
            pendingRecount = null;
            if (!write.result().storedSuccessfully()) {
                return latchRecountPersistenceFailure(write.result().reasonToken());
            }
            if (completed.report().observationEpoch() != allocationEpoch) {
                return new RecountResult(
                        RecountStatus.STALE_EPOCH, null, "persisted_recount_epoch_stale");
            }
            currentObservation = completed.observation();
            currentReport = completed.report();
            explicitDeficits = completed.report().deficits();
            return new RecountResult(RecountStatus.FRESH, completed.report(), "recount_fresh");
        }
        LiveClaimObservation observed;
        try {
            observed = Objects.requireNonNull(observer.observe(new LiveCustodyObserver.ObservationRequest(
                    operationId(), allocationEpoch, requiredCustodies())), "observer result");
        } catch (RuntimeException ignored) {
            return new RecountResult(RecountStatus.OBSERVER_REJECTED, null, "observer_rejected");
        }
        if (observed.observationEpoch() != allocationEpoch) {
            return new RecountResult(RecountStatus.STALE_EPOCH, null, "observation_epoch_mismatch");
        }
        InventoryDigest observedDigest;
        try {
            observedDigest = InventoryDigest.fresh(observed);
        } catch (RuntimeException ignored) {
            return new RecountResult(RecountStatus.INVALID_OBSERVATION, null, "observation_out_of_bounds");
        }
        if (currentReport != null && currentReport.authorizes(allocationEpoch)
                && !currentReport.digest().sha256().equals(observedDigest.sha256())) {
            invalidateEpoch("observed_digest_changed");
            return new RecountResult(RecountStatus.STALE_DIGEST, null, "observed_digest_changed");
        }
        if (currentReport != null && currentReport.authorizes(allocationEpoch)
                && currentReport.digest().sha256().equals(observedDigest.sha256())) {
            currentObservation = observed;
            return new RecountResult(RecountStatus.FRESH, currentReport, "recount_fresh");
        }
        ReconciliationReport report;
        try {
            report = allocator.reconcile(
                    List.copyOf(claims.values()), observed, pendingProductionCapacity);
        } catch (RuntimeException ignored) {
            return new RecountResult(RecountStatus.INVALID_OBSERVATION, null, "reconciliation_rejected");
        }
        CompletionStage<ClaimMutationSink.WriteResult> write = safePersistReportAsync(report);
        pendingRecount = new PendingRecount(observed, report, write);
        return recount();
    }

    private RecountResult latchRecountPersistenceFailure(String reasonToken) {
        if (recountPersistenceFailure == null) {
            recountPersistenceFailure = RecoverySchema.requireToken(
                    reasonToken, "recount persistence failure");
        }
        pendingRecount = null;
        return new RecountResult(
                RecountStatus.PERSIST_REJECTED, null, recountPersistenceFailure);
    }

    /** Caller-owned claim view. Other consumers' allocations are never exposed here. */
    public Availability availableTo(UUID claimId, ResourceSelector selector) {
        claimId = RecoveryIds.require(claimId, "claimId");
        Objects.requireNonNull(selector, "selector").requireBounded();
        if (!authorityRegistry.owns(authorityLease)) {
            return Availability.unavailable(Availability.Status.AUTHORITY_LOST, allocationEpoch, "authority_lost");
        }
        DesiredClaim claim = claims.get(claimId);
        if (claim == null) {
            return Availability.unavailable(Availability.Status.UNKNOWN_CLAIM, allocationEpoch, "unknown_claim");
        }
        if (currentReport == null || !currentReport.authorizes(allocationEpoch)) {
            return Availability.unavailable(Availability.Status.STALE, allocationEpoch, "allocation_stale");
        }
        ClaimObservationStatus observedStatus = statusFor(claimId);
        if (observedStatus != null
                && observedStatus.state() == ClaimObservationStatus.State.WAITING_CONTEXT) {
            return Availability.unavailable(
                    Availability.Status.WAITING_CONTEXT, allocationEpoch, observedStatus.reasonToken());
        }
        if (observedStatus != null && observedStatus.state() == ClaimObservationStatus.State.AMBIGUOUS) {
            return Availability.unavailable(Availability.Status.AMBIGUOUS, allocationEpoch, observedStatus.reasonToken());
        }
        ClaimAllocation allocation = allocationFor(claimId);
        if (allocation == null) {
            return Availability.unavailable(Availability.Status.NOT_ALLOCATED, allocationEpoch, "claim_not_allocated");
        }
        List<ClaimAllocation.ResourceAmount> accepted = allocation.resources().stream()
                .filter(value -> selector.accepts(value.resource()))
                .toList();
        long total = sumAmounts(accepted, "claim availability");
        if (total == 0L) {
            return Availability.unavailable(Availability.Status.NOT_ALLOCATED, allocationEpoch, "selector_not_allocated");
        }
        return new Availability(Availability.Status.AVAILABLE, allocationEpoch, total, accepted, "claim_owned_stock");
    }

    /**
     * Compatibility read for factory/legacy callers: live stock minus other consumers' protection.
     * The caller's own consumptive allocations remain visible and no legacy aggregate is subtracted.
     */
    public Availability free(ResourceSelector selector, String callerStepId) {
        return freeFiltered(selector, callerStepId, null);
    }

    /**
     * Compatibility read restricted to one live custody scope. This is intentionally read-only and
     * retains the same authority, freshness, and protection fences as the broad compatibility read.
     */
    public Availability free(
            ResourceSelector selector,
            String callerStepId,
            CustodyContract.Scope custodyScope
    ) {
        return freeFiltered(selector, callerStepId, Objects.requireNonNull(custodyScope, "custodyScope"));
    }

    private Availability freeFiltered(
            ResourceSelector selector,
            String callerStepId,
            CustodyContract.Scope custodyScope
    ) {
        Objects.requireNonNull(selector, "selector").requireBounded();
        callerStepId = RecoverySchema.requireStepId(callerStepId, "callerStepId");
        if (!authorityRegistry.owns(authorityLease)) {
            return Availability.unavailable(Availability.Status.AUTHORITY_LOST, allocationEpoch, "authority_lost");
        }
        if (currentReport == null || currentObservation == null || !currentReport.authorizes(allocationEpoch)) {
            return Availability.unavailable(Availability.Status.STALE, allocationEpoch, "allocation_stale");
        }
        Map<PhysicalKey, Long> held = observedPhysicalStock(custodyScope);
        Map<PhysicalKey, Long> protectedStock = protectedPhysicalStock(callerStepId, custodyScope);
        Map<ResourceKey, Long> freeByResource = new TreeMap<>();
        held.forEach((key, units) -> {
            if (!selector.accepts(key.resource())) return;
            long protection = Math.min(units, protectedStock.getOrDefault(key, 0L));
            long free = Math.max(0L, units - protection);
            if (free > 0L) {
                freeByResource.merge(key.resource(), free,
                        (left, right) -> RecoverySchema.checkedAdd(left, right, "compatibility free stock"));
            }
        });
        List<ClaimAllocation.ResourceAmount> resources = freeByResource.entrySet().stream()
                .map(entry -> new ClaimAllocation.ResourceAmount(entry.getKey(), entry.getValue()))
                .toList();
        long total = sumAmounts(resources, "compatibility availability");
        return new Availability(Availability.Status.AVAILABLE, allocationEpoch, total, resources, "compatibility_free");
    }

    /** Strict durable mode never mutates a parallel legacy aggregate. */
    public LegacyMutationResult legacyReserve(ResourceSelector selector, long amount) {
        Objects.requireNonNull(selector, "selector").requireBounded();
        RecoverySchema.requireUnits(amount, "legacy reserve amount");
        return new LegacyMutationResult(
                strictDurableMode ? LegacyMutationStatus.INVALID_MODE : LegacyMutationStatus.IGNORED_DURABLE_AUTHORITY,
                0L,
                strictDurableMode ? "legacy_reserve_in_durable_mode" : "durable_authority_ignores_legacy");
    }

    /** Strict durable mode never releases desired claims through an aggregate item call. */
    public LegacyMutationResult legacyRelease(ResourceSelector selector, long amount) {
        Objects.requireNonNull(selector, "selector").requireBounded();
        RecoverySchema.requireUnits(amount, "legacy release amount");
        return new LegacyMutationResult(
                strictDurableMode ? LegacyMutationStatus.INVALID_MODE : LegacyMutationStatus.IGNORED_DURABLE_AUTHORITY,
                0L,
                strictDurableMode ? "legacy_release_in_durable_mode" : "durable_authority_ignores_legacy");
    }

    /** Performs guard -> recount -> PREPARED -> atomic mutation -> APPLIED -> claim -> RECONCILED. */
    public DebitResult consumeAgainstClaim(
            UUID operationId,
            String stepId,
            UUID attemptId,
            UUID claimId,
            long amount
    ) {
        if (!mutationSink.detachedSynchronousFixture()) {
            throw new IllegalStateException(
                    "use beginConsumeAgainstClaim/poll for nonblocking production persistence");
        }
        operationId = RecoveryIds.require(operationId, "operationId");
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        attemptId = RecoveryIds.require(attemptId, "attemptId");
        claimId = RecoveryIds.require(claimId, "claimId");
        RecoverySchema.requireUnits(amount, "debit amount");
        if (!this.operationId().equals(operationId)) {
            return debit(DebitResult.Status.WRONG_OPERATION, amount, 0L, "wrong_operation", null, currentReport);
        }
        if (!authorityRegistry.owns(authorityLease)) {
            return debit(DebitResult.Status.AUTHORITY_LOST, amount, 0L, "authority_lost", null, currentReport);
        }
        DesiredClaim claim = claims.get(claimId);
        if (claim == null) {
            return debit(DebitResult.Status.UNKNOWN_CLAIM, amount, 0L, "unknown_claim", null, currentReport);
        }
        if (!claim.consumerStepId().equals(stepId)) {
            return debit(DebitResult.Status.WRONG_STEP, amount, 0L, "wrong_consumer_step", null, currentReport);
        }
        if (claim.mode() != DesiredClaim.Mode.CONSUME
                || claim.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                || claim.lifecycle() == DesiredClaim.DurableLifecycle.RELEASED) {
            return debit(DebitResult.Status.INVALID_LIFECYCLE, amount, 0L,
                    "claim_not_debitable", null, currentReport);
        }
        if (amount == 0L || amount > claim.outstandingUnits()) {
            return debit(DebitResult.Status.INVALID_AMOUNT, amount, 0L, "invalid_debit_amount", null, currentReport);
        }

        RecountResult recount = recount();
        if (recount.status() != RecountStatus.FRESH) {
            DebitResult.Status status = switch (recount.status()) {
                case STALE_EPOCH -> DebitResult.Status.STALE_EPOCH;
                case STALE_DIGEST -> DebitResult.Status.STALE_DIGEST;
                case AUTHORITY_LOST -> DebitResult.Status.AUTHORITY_LOST;
                default -> DebitResult.Status.RECOUNT_FAILED;
            };
            return debit(status, amount, 0L, recount.reasonToken(), null, recount.report());
        }
        ClaimObservationStatus claimStatus = statusFor(claimId);
        if (claimStatus != null && claimStatus.state() == ClaimObservationStatus.State.WAITING_CONTEXT) {
            return debit(DebitResult.Status.WAITING_CONTEXT, amount, 0L,
                    claimStatus.reasonToken(), null, recount.report());
        }
        if (claimStatus != null && claimStatus.state() == ClaimObservationStatus.State.AMBIGUOUS) {
            return debit(DebitResult.Status.AMBIGUOUS, amount, 0L,
                    claimStatus.reasonToken(), null, recount.report());
        }
        Availability own = availableTo(claimId, claim.claim().selector());
        if (own.status() != Availability.Status.AVAILABLE || own.units() < amount) {
            return debit(DebitResult.Status.DEFICIT, amount, 0L, "claim_allocation_deficit", null, recount.report());
        }
        DebitGuard.Decision guard;
        try {
            guard = Objects.requireNonNull(debitGuard.validate(new DebitGuard.Request(
                    operationId, stepId, attemptId, claimId, claim.custodyIdentity())), "guard decision");
        } catch (RuntimeException ignored) {
            return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                    "debit_guard_rejected", null, recount.report());
        }
        if (guard.status() != DebitGuard.Status.AUTHORIZED) {
            return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                    guard.reasonToken(), null, recount.report());
        }
        if (!authorityRegistry.owns(authorityLease) || !currentReport.authorizes(allocationEpoch)) {
            return debit(DebitResult.Status.AUTHORITY_LOST, amount, 0L,
                    "authority_changed_before_debit", null, currentReport);
        }

        if (intents.size() >= RecoverySchema.MAX_RECEIPTS) {
            return debit(DebitResult.Status.PREPARE_PERSIST_FAILED, amount, 0L,
                    "effect_intent_count_bound", null, currentReport);
        }

        EffectIntent prepared = EffectIntent.prepared(
                UUID.randomUUID(), operationId, stepId, attemptId, claim, amount,
                currentReport.digest(), own.resources());
        try {
            EffectIntent enriched = Objects.requireNonNull(mutationPort.prepareIntent(
                    new DebitMutationPort.DebitCommand(operationId, claimId, claim.custodyIdentity(),
                            claim.claim().selector(), amount, own.resources(), currentReport.digest(),
                            prepared.transferJournal()), prepared), "prepared debit intent");
            if (!enriched.equals(prepared.withTransferJournal(enriched.transferJournal()))
                    || (enriched.transferJournal().protocol() != CustodyTransferJournal.Protocol.NONE
                    && enriched.transferJournal().phase() != CustodyTransferJournal.Phase.PLANNED)) {
                throw new IllegalArgumentException("debit port forged prepared intent");
            }
            prepared = enriched;
        } catch (RuntimeException rejected) {
            return debit(DebitResult.Status.PREPARE_PERSIST_FAILED, amount, 0L,
                    "transfer_plan_rejected", prepared, currentReport);
        }
        ClaimMutationSink.WriteResult preparedWrite = safeCreateIntent(prepared);
        if (!preparedWrite.storedSuccessfully()) {
            return debit(DebitResult.Status.PREPARE_PERSIST_FAILED, amount, 0L,
                    preparedWrite.reasonToken(), prepared, currentReport);
        }
        intents.put(prepared.intentId(), prepared);

        try {
            guard = Objects.requireNonNull(debitGuard.validate(new DebitGuard.Request(
                    operationId, stepId, attemptId, claimId, claim.custodyIdentity())), "guard decision");
        } catch (RuntimeException ignored) {
            return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                    "pre_mutation_guard_rejected", prepared, currentReport);
        }
        if (guard.status() != DebitGuard.Status.AUTHORIZED) {
            return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                    guard.reasonToken(), prepared, currentReport);
        }
        if (!authorityRegistry.owns(authorityLease) || !currentReport.authorizes(allocationEpoch)) {
            return debit(DebitResult.Status.AUTHORITY_LOST, amount, 0L,
                    "authority_changed_before_mutation", prepared, currentReport);
        }

        DebitMutationPort.MutationResult mutation = null;
        int transferStageBound = CustodyTransferJournal.MAX_TRANSFER_SLOTS * 4 + 6;
        for (int transferStage = 0; transferStage < transferStageBound; transferStage++) {
            try {
                mutation = Objects.requireNonNull(mutationPort.debit(new DebitMutationPort.DebitCommand(
                        operationId, claimId, claim.custodyIdentity(), claim.claim().selector(), amount,
                        own.resources(), currentReport.digest(), prepared.transferJournal())),
                        "mutation result");
            } catch (RuntimeException ignored) {
                return debit(DebitResult.Status.MUTATION_REJECTED, amount, 0L,
                        "mutation_port_rejected", prepared, currentReport);
            }
            if (mutation.status() != DebitMutationPort.Status.PROGRESS) break;
            EffectIntent progressed;
            try {
                progressed = prepared.withTransferJournal(mutation.transferJournal());
            } catch (RuntimeException invalidProgress) {
                invalidateEpoch("transfer_progress_invalid");
                return debit(DebitResult.Status.AMBIGUOUS, amount, 0L,
                        "transfer_progress_invalid", prepared, currentReport);
            }
            ClaimMutationSink.WriteResult progressWrite = safeAdvanceIntent(prepared, progressed);
            if (!progressWrite.storedSuccessfully()) {
                invalidateEpoch("transfer_progress_not_persisted");
                return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, amount, 0L,
                        progressWrite.reasonToken(), prepared, currentReport);
            }
            prepared = progressed;
            intents.put(prepared.intentId(), prepared);
        }
        if (mutation == null) throw new IllegalStateException("debit transfer did not run");
        if (mutation.status() == DebitMutationPort.Status.DIGEST_MISMATCH) {
            invalidateEpoch("pre_debit_digest_mismatch");
            return debit(DebitResult.Status.STALE_DIGEST, amount, 0L,
                    mutation.evidenceToken(), prepared, currentReport);
        }
        if (mutation.status() != DebitMutationPort.Status.APPLIED) {
            return debit(DebitResult.Status.MUTATION_REJECTED, amount, 0L,
                    mutation.evidenceToken(), prepared, currentReport);
        }
        long appliedUnits = mutation.appliedUnits();
        EffectIntent applied;
        try {
            applied = prepared.applied(mutation.appliedResources(), mutation.evidenceToken());
        } catch (RuntimeException invalidEvidence) {
            invalidateEpoch("mutation_evidence_invalid");
            return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, amount, appliedUnits,
                    "mutation_evidence_invalid", prepared, currentReport);
        }
        ClaimMutationSink.WriteResult appliedWrite = safeAdvanceIntent(prepared, applied);
        if (!appliedWrite.storedSuccessfully()) {
            invalidateEpoch("applied_intent_not_persisted");
            return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, amount, appliedUnits,
                    appliedWrite.reasonToken(), prepared, currentReport);
        }
        intents.put(applied.intentId(), applied);
        return reconcileAppliedIntent(applied, mutationPort);
    }

    /**
     * Starts one nonblocking debit. Poll only from the server tick thread; physical mutation occurs
     * exactly once, and only after the PREPARED intent future has durably acknowledged success.
     */
    public DebitOperation beginConsumeAgainstClaim(
            UUID operationId,
            String stepId,
            UUID attemptId,
            UUID claimId,
            long amount
    ) {
        return beginConsumeAgainstClaim(
                operationId, stepId, attemptId, claimId, amount, mutationPort);
    }

    public DebitOperation beginConsumeAgainstClaim(
            UUID operationId,
            String stepId,
            UUID attemptId,
            UUID claimId,
            long amount,
            DebitMutationPort operationMutationPort
    ) {
        return new DebitOperation(
                operationId, stepId, attemptId, claimId, amount, operationMutationPort);
    }

    /**
     * Starts the durable prepare phase for an exact-key child debit. This operation stops after the
     * PREPARED intent write; it never calls {@link DebitMutationPort#debit(DebitMutationPort.DebitCommand)}.
     */
    public PreparedDebitOperation beginPreparedExactConsumeAgainstClaim(
            UUID operationId,
            String rootConsumerStepId,
            UUID childAttemptId,
            UUID claimId,
            ResourceKey exactKey,
            long amount
    ) {
        return beginPreparedExactConsumeAgainstClaim(
                operationId, rootConsumerStepId, childAttemptId, claimId, exactKey, amount, mutationPort);
    }

    public PreparedDebitOperation beginPreparedExactConsumeAgainstClaim(
            UUID operationId,
            String rootConsumerStepId,
            UUID childAttemptId,
            UUID claimId,
            ResourceKey exactKey,
            long amount,
            DebitMutationPort operationMutationPort
    ) {
        return new PreparedDebitOperation(operationId, rootConsumerStepId, childAttemptId,
                claimId, exactKey, amount, operationMutationPort);
    }

    /** Reattaches a durably PREPARED exact debit without creating a new intent or mutating. */
    public PreparedDebitOperation resumePreparedExactConsume(
            EffectIntent persisted,
            ResourceKey exactKey,
            UUID childAttemptId
    ) {
        Objects.requireNonNull(persisted, "persisted prepared debit");
        Objects.requireNonNull(exactKey, "exactKey");
        RecoveryIds.require(childAttemptId, "childAttemptId");
        if (persisted.operationId() == null
                || !persisted.operationId().equals(operationId())
                || !persisted.attemptId().equals(childAttemptId)
                || persisted.state() != EffectIntent.State.PREPARED
                || persisted.authorizedResources().isEmpty()
                || persisted.authorizedResources().stream()
                .anyMatch(resource -> !exactKey.equals(resource.resource()))
                || (persisted.transferJournal().protocol() != CustodyTransferJournal.Protocol.NONE
                && !exactKey.equals(persisted.transferJournal().resource()))) {
            throw new IllegalArgumentException("prepared exact debit lineage mismatch");
        }
        final int amount;
        try {
            amount = Math.toIntExact(persisted.requestedUnits());
        } catch (ArithmeticException invalidAmount) {
            throw new IllegalArgumentException("prepared exact debit amount out of range", invalidAmount);
        }
        if (amount <= 0) throw new IllegalArgumentException("prepared exact debit amount must be positive");
        if (persisted.transferJournal().protocol() != CustodyTransferJournal.Protocol.NONE
                && persisted.transferJournal().units() != amount) {
            throw new IllegalArgumentException("prepared exact debit journal quantity mismatch");
        }
        return new PreparedDebitOperation(
                persisted.operationId(), persisted.stepId(), childAttemptId, persisted.claimId(),
                exactKey, amount, mutationPort, persisted);
    }

    /** Resumes a ticket-decoded PREPARED transfer without creating a second intent. */
    public DebitOperation resumePreparedDebit(
            EffectIntent persisted,
            DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(persisted, "persisted debit intent");
        if (persisted.state() != EffectIntent.State.PREPARED) {
            throw new IllegalArgumentException("only PREPARED debit can resume physical transfer");
        }
        return new DebitOperation(persisted, operationMutationPort);
    }

    public final class DebitOperation {
        private final UUID requestedOperationId;
        private final String stepId;
        private final UUID attemptId;
        private final UUID claimId;
        private final long amount;
        private final DebitMutationPort operationMutationPort;
        private DebitStage stage = DebitStage.START;
        private DesiredClaim claim;
        private DesiredClaim nextClaim;
        private Availability availability;
        private EffectIntent prepared;
        private EffectIntent applied;
        private EffectIntent cleanupNext;
        private long confirmedAppliedUnits;
        private CompletionStage<ClaimMutationSink.WriteResult> pendingWrite;
        private DebitResult terminal;
        private final boolean resumedPrepared;

        private DebitOperation(
                UUID operationId,
                String stepId,
                UUID attemptId,
                UUID claimId,
                long amount,
                DebitMutationPort operationMutationPort
        ) {
            this.requestedOperationId = RecoveryIds.require(operationId, "operationId");
            this.stepId = RecoverySchema.requireStepId(stepId, "stepId");
            this.attemptId = RecoveryIds.require(attemptId, "attemptId");
            this.claimId = RecoveryIds.require(claimId, "claimId");
            RecoverySchema.requireUnits(amount, "debit amount");
            this.amount = amount;
            this.operationMutationPort = Objects.requireNonNull(
                    operationMutationPort, "operationMutationPort");
            this.resumedPrepared = false;
        }

        private DebitOperation(EffectIntent persisted, DebitMutationPort operationMutationPort) {
            this.requestedOperationId = persisted.operationId();
            this.stepId = persisted.stepId();
            this.attemptId = persisted.attemptId();
            this.claimId = persisted.claimId();
            this.amount = persisted.requestedUnits();
            this.operationMutationPort = Objects.requireNonNull(
                    operationMutationPort, "operationMutationPort");
            this.prepared = persisted;
            this.resumedPrepared = true;
            this.stage = DebitStage.RESUME_PREPARED;
        }

        public DebitPoll poll() {
            if (terminal != null) return DebitPoll.complete(terminal);
            for (int transitions = 0; transitions < 12; transitions++) {
                switch (stage) {
                    case START -> {
                        DebitResult rejected = validateStart();
                        if (rejected != null) return complete(rejected);
                        stage = DebitStage.RECOUNT;
                    }
                    case RESUME_PREPARED -> {
                        DebitResult rejected = validateStart();
                        if (rejected != null) return complete(rejected);
                        EffectIntent stored = intents.get(prepared.intentId());
                        if (stored != null && !stored.equals(prepared)) {
                            return complete(debit(DebitResult.Status.AMBIGUOUS, amount, 0L,
                                    "persisted_transfer_revision_mismatch", prepared, currentReport));
                        }
                        intents.put(prepared.intentId(), prepared);
                        stage = DebitStage.MUTATE;
                    }
                    case RECOUNT -> {
                        RecountResult recount = ClaimBackedReservationService.this.recount();
                        if (recount.status() == RecountStatus.PERSIST_PENDING) {
                            return DebitPoll.pending(recount.reasonToken());
                        }
                        if (recount.status() != RecountStatus.FRESH) {
                            DebitResult.Status status = switch (recount.status()) {
                                case STALE_EPOCH -> DebitResult.Status.STALE_EPOCH;
                                case STALE_DIGEST -> DebitResult.Status.STALE_DIGEST;
                                case AUTHORITY_LOST -> DebitResult.Status.AUTHORITY_LOST;
                                default -> DebitResult.Status.RECOUNT_FAILED;
                            };
                            return complete(debit(status, amount, 0L,
                                    recount.reasonToken(), null, recount.report()));
                        }
                        ClaimObservationStatus observedStatus = statusFor(claimId);
                        if (observedStatus != null
                                && observedStatus.state() == ClaimObservationStatus.State.WAITING_CONTEXT) {
                            return complete(debit(DebitResult.Status.WAITING_CONTEXT, amount, 0L,
                                    observedStatus.reasonToken(), null, recount.report()));
                        }
                        if (observedStatus != null
                                && observedStatus.state() == ClaimObservationStatus.State.AMBIGUOUS) {
                            return complete(debit(DebitResult.Status.AMBIGUOUS, amount, 0L,
                                    observedStatus.reasonToken(), null, recount.report()));
                        }
                        availability = availableTo(claimId, claim.claim().selector());
                        if (availability.status() != Availability.Status.AVAILABLE
                                || availability.units() < amount) {
                            return complete(debit(DebitResult.Status.DEFICIT, amount, 0L,
                                    "claim_allocation_deficit", null, recount.report()));
                        }
                        DebitResult guarded = validateGuard("debit_guard_rejected");
                        if (guarded != null) return complete(guarded);
                        if (intents.size() >= RecoverySchema.MAX_RECEIPTS) {
                            return complete(debit(DebitResult.Status.PREPARE_PERSIST_FAILED, amount, 0L,
                                    "effect_intent_count_bound", null, currentReport));
                        }
                        prepared = EffectIntent.prepared(
                                UUID.randomUUID(), requestedOperationId, stepId, attemptId, claim,
                                amount, currentReport.digest(), availability.resources());
                        try {
                            DebitMutationPort.DebitCommand prepareCommand = new DebitMutationPort.DebitCommand(
                                    requestedOperationId, claimId, claim.custodyIdentity(),
                                    claim.claim().selector(), amount, availability.resources(),
                                    currentReport.digest(), prepared.transferJournal());
                            EffectIntent enriched = Objects.requireNonNull(
                                    operationMutationPort.prepareIntent(prepareCommand, prepared),
                                    "prepared debit intent");
                            EffectIntent expectedEnriched = prepared.withTransferJournal(
                                    enriched.transferJournal());
                            if (!enriched.equals(expectedEnriched)
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && enriched.transferJournal().phase()
                                            != CustodyTransferJournal.Phase.PLANNED)
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && availability.resources().stream().noneMatch(resource ->
                                                resource.resource().equals(enriched.transferJournal().resource())
                                                        && resource.units() >= amount))
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && enriched.transferJournal().units() != amount)) {
                                throw new IllegalArgumentException("debit port forged prepared intent");
                            }
                            prepared = enriched;
                        } catch (RuntimeException rejected) {
                            return complete(debit(DebitResult.Status.PREPARE_PERSIST_FAILED,
                                    amount, 0L, "transfer_plan_rejected", prepared, currentReport));
                        }
                        pendingWrite = safeCreateIntentAsync(prepared);
                        stage = DebitStage.WAIT_PREPARED;
                    }
                    case WAIT_PREPARED -> {
                        WritePoll write = pollWrite(pendingWrite, "intent_create_rejected");
                        if (write.pending()) return DebitPoll.pending("intent_prepare_pending");
                        if (!write.result().storedSuccessfully()) {
                            return complete(debit(DebitResult.Status.PREPARE_PERSIST_FAILED, amount, 0L,
                                    write.result().reasonToken(), prepared, currentReport));
                        }
                        intents.put(prepared.intentId(), prepared);
                        stage = DebitStage.MUTATE;
                    }
                    case MUTATE -> {
                        DebitResult guarded = validateGuard("pre_mutation_guard_rejected");
                        if (guarded != null) return complete(guarded);
                        try {
                            faultInjector.at(
                                    RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT, attemptId);
                        } catch (RecoveryFaultInjector.InjectedFault injected) {
                            return complete(debit(
                                    DebitResult.Status.MUTATION_REJECTED, amount, 0L,
                                    "before_inventory_debit_fault", prepared, currentReport));
                        }
                        DebitMutationPort.MutationResult mutation;
                        try {
                            mutation = Objects.requireNonNull(operationMutationPort.debit(
                                    new DebitMutationPort.DebitCommand(
                                            requestedOperationId, claimId, claim.custodyIdentity(),
                                            claim.claim().selector(), amount, prepared.authorizedResources(),
                                            prepared.preDebitDigest(), prepared.transferJournal())),
                                    "mutation result");
                        } catch (RuntimeException ignored) {
                            return complete(debit(DebitResult.Status.MUTATION_REJECTED, amount, 0L,
                                    "mutation_port_rejected", prepared, currentReport));
                        }
                        if (mutation.status() == DebitMutationPort.Status.DIGEST_MISMATCH) {
                            invalidateEpoch("pre_debit_digest_mismatch");
                            return complete(debit(DebitResult.Status.STALE_DIGEST, amount, 0L,
                                    mutation.evidenceToken(), prepared, currentReport));
                        }
                        if (mutation.status() == DebitMutationPort.Status.PROGRESS) {
                            EffectIntent progressed;
                            try {
                                progressed = prepared.withTransferJournal(mutation.transferJournal());
                            } catch (RuntimeException invalidProgress) {
                                invalidateEpoch("transfer_progress_invalid");
                                return complete(debit(DebitResult.Status.AMBIGUOUS, amount, 0L,
                                        "transfer_progress_invalid", prepared, currentReport));
                            }
                            pendingWrite = safeAdvanceIntentAsync(prepared, progressed);
                            applied = progressed;
                            stage = DebitStage.WAIT_TRANSFER_PROGRESS;
                            break;
                        }
                        if (mutation.status() != DebitMutationPort.Status.APPLIED) {
                            return complete(debit(DebitResult.Status.MUTATION_REJECTED, amount, 0L,
                                    mutation.evidenceToken(), prepared, currentReport));
                        }
                        confirmedAppliedUnits = mutation.appliedUnits();
                        try {
                            faultInjector.at(
                                    RecoveryFaultInjector.Hook.AFTER_INVENTORY_DEBIT, attemptId);
                        } catch (RecoveryFaultInjector.InjectedFault injected) {
                            invalidateEpoch("after_inventory_debit_fault");
                            return complete(debit(
                                    DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, mutation.appliedUnits(),
                                    "after_inventory_debit_fault", prepared, currentReport));
                        }
                        try {
                            applied = prepared.applied(
                                    mutation.appliedResources(), mutation.evidenceToken());
                        } catch (RuntimeException invalidEvidence) {
                            invalidateEpoch("mutation_evidence_invalid");
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, mutation.appliedUnits(), "mutation_evidence_invalid",
                                    prepared, currentReport));
                        }
                        pendingWrite = safeAdvanceIntentAsync(prepared, applied);
                        stage = DebitStage.WAIT_APPLIED;
                    }
                    case WAIT_TRANSFER_PROGRESS -> {
                        WritePoll write = pollWrite(pendingWrite, "intent_transfer_progress_rejected");
                        if (write.pending()) return DebitPoll.pending("intent_transfer_progress_pending");
                        if (!write.result().storedSuccessfully()) {
                            invalidateEpoch("transfer_progress_not_persisted");
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, 0L, write.result().reasonToken(), prepared, currentReport));
                        }
                        prepared = applied;
                        intents.put(prepared.intentId(), prepared);
                        stage = DebitStage.MUTATE;
                    }
                    case WAIT_APPLIED -> {
                        WritePoll write = pollWrite(pendingWrite, "intent_advance_rejected");
                        if (write.pending()) return DebitPoll.pending("intent_applied_pending");
                        if (!write.result().storedSuccessfully()) {
                            invalidateEpoch("applied_intent_not_persisted");
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, applied.appliedUnits(), write.result().reasonToken(),
                                    prepared, currentReport));
                        }
                        intents.put(applied.intentId(), applied);
                        DebitResult invalid = prepareClaimWrite();
                        if (invalid != null) return complete(invalid);
                    }
                    case WAIT_CLAIM -> {
                        WritePoll write = pollWrite(pendingWrite, "claim_replace_rejected");
                        if (write.pending()) return DebitPoll.pending("claim_reconcile_pending");
                        if (!write.result().storedSuccessfully()) {
                            invalidateEpoch("applied_claim_not_reconciled");
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, applied.appliedUnits(), write.result().reasonToken(),
                                    applied, currentReport));
                        }
                        claims.put(nextClaim.claimId(), nextClaim);
                        beginAppliedCleanup();
                    }
                    case CLEANUP -> {
                        DebitMutationPort.CleanupResult cleanup;
                        try {
                            cleanup = Objects.requireNonNull(operationMutationPort.cleanupApplied(
                                    new DebitMutationPort.DebitCommand(
                                            requestedOperationId, claimId, claim.custodyIdentity(),
                                            claim.claim().selector(), amount, applied.authorizedResources(),
                                            applied.preDebitDigest(), applied.transferJournal())),
                                    "applied debit cleanup result");
                        } catch (RuntimeException rejected) {
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, applied.appliedUnits(), "transfer_cleanup_rejected",
                                    applied, currentReport));
                        }
                        if (cleanup.status() == DebitMutationPort.CleanupStatus.WAITING_CONTEXT) {
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, applied.appliedUnits(), cleanup.evidenceToken(),
                                    applied, currentReport));
                        }
                        if (cleanup.status() == DebitMutationPort.CleanupStatus.REJECTED) {
                            return complete(debit(DebitResult.Status.AMBIGUOUS,
                                    amount, applied.appliedUnits(), cleanup.evidenceToken(),
                                    applied, currentReport));
                        }
                        if (cleanup.status() == DebitMutationPort.CleanupStatus.NOT_REQUIRED) {
                            if (applied.transferJournal().cleanupPending()) {
                                return complete(debit(DebitResult.Status.AMBIGUOUS,
                                        amount, applied.appliedUnits(), "transfer_cleanup_skipped",
                                        applied, currentReport));
                            }
                            beginIntentReconciliation();
                            break;
                        }
                        try {
                            cleanupNext = applied.withTransferJournal(cleanup.transferJournal());
                        } catch (RuntimeException invalidCleanup) {
                            return complete(debit(DebitResult.Status.AMBIGUOUS,
                                    amount, applied.appliedUnits(), "transfer_cleanup_progress_invalid",
                                    applied, currentReport));
                        }
                        pendingWrite = safeAdvanceIntentAsync(applied, cleanupNext);
                        stage = DebitStage.WAIT_CLEANUP;
                    }
                    case WAIT_CLEANUP -> {
                        WritePoll write = pollWrite(pendingWrite, "intent_cleanup_progress_rejected");
                        if (write.pending()) return DebitPoll.pending("intent_cleanup_progress_pending");
                        if (!write.result().storedSuccessfully()) {
                            return complete(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    amount, applied.appliedUnits(), write.result().reasonToken(),
                                    applied, currentReport));
                        }
                        applied = cleanupNext;
                        intents.put(applied.intentId(), applied);
                        if (applied.transferJournal().cleanupPending()) {
                            stage = DebitStage.CLEANUP;
                        } else {
                            beginIntentReconciliation();
                        }
                    }
                    case WAIT_RECONCILED -> {
                        WritePoll write = pollWrite(pendingWrite, "intent_reconcile_rejected");
                        if (write.pending()) return DebitPoll.pending("intent_reconcile_pending");
                        if (!write.result().storedSuccessfully()) {
                            intents.put(applied.intentId(), applied);
                            invalidateEpoch("reconciled_intent_not_persisted");
                            return complete(debit(DebitResult.Status.RECONCILE_PERSIST_FAILED,
                                    amount, applied.appliedUnits(), write.result().reasonToken(),
                                    applied, currentReport));
                        }
                        EffectIntent reconciled = applied.reconciled();
                        intents.put(reconciled.intentId(), reconciled);
                        invalidateEpoch("claim_debit_reconciled");
                        DebitResult.Status status = nextClaim.lifecycle()
                                == DesiredClaim.DurableLifecycle.CONSUMED
                                ? DebitResult.Status.SUCCESS : DebitResult.Status.PARTIAL_SUCCESS;
                        return complete(debit(status, amount, applied.appliedUnits(),
                                status == DebitResult.Status.SUCCESS
                                        ? "claim_debit_reconciled" : "partial_debit_reconciled",
                                reconciled, currentReport));
                    }
                    case COMPLETE -> throw new IllegalStateException("completed debit has no terminal result");
                }
            }
            return DebitPoll.pending("debit_transition_budget");
        }

        private DebitResult validateStart() {
            if (!ClaimBackedReservationService.this.operationId().equals(requestedOperationId)) {
                return debit(DebitResult.Status.WRONG_OPERATION, amount, 0L,
                        "wrong_operation", null, currentReport);
            }
            if (!authorityRegistry.owns(authorityLease)) {
                return debit(DebitResult.Status.AUTHORITY_LOST, amount, 0L,
                        "authority_lost", null, currentReport);
            }
            claim = claims.get(claimId);
            if (claim == null) {
                return debit(DebitResult.Status.UNKNOWN_CLAIM, amount, 0L,
                        "unknown_claim", null, currentReport);
            }
            if (!claim.consumerStepId().equals(stepId)) {
                return debit(DebitResult.Status.WRONG_STEP, amount, 0L,
                        "wrong_consumer_step", null, currentReport);
            }
            if (!stepId.equals(activeConsumerStepId) || !attemptId.equals(activeConsumerAttemptId)) {
                return debit(DebitResult.Status.WRONG_STEP, amount, 0L,
                        "inactive_consumer_attempt", null, currentReport);
            }
            if (claim.mode() != DesiredClaim.Mode.CONSUME
                    || claim.lifecycle() != DesiredClaim.DurableLifecycle.DUE) {
                return debit(DebitResult.Status.INVALID_LIFECYCLE, amount, 0L,
                        "claim_not_debitable", null, currentReport);
            }
            if (amount == 0L || amount > claim.outstandingUnits()) {
                return debit(DebitResult.Status.INVALID_AMOUNT, amount, 0L,
                        "invalid_debit_amount", null, currentReport);
            }
            return null;
        }

        private DebitResult validateGuard(String rejectedReason) {
            if (!stepId.equals(activeConsumerStepId) || !attemptId.equals(activeConsumerAttemptId)) {
                return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                        "inactive_consumer_attempt", prepared, currentReport);
            }
            DebitGuard.Decision guard;
            try {
                guard = Objects.requireNonNull(debitGuard.validate(new DebitGuard.Request(
                        requestedOperationId, stepId, attemptId, claimId,
                        claim.custodyIdentity())), "guard decision");
            } catch (RuntimeException ignored) {
                return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                        rejectedReason, prepared, currentReport);
            }
            if (guard.status() != DebitGuard.Status.AUTHORIZED) {
                return debit(DebitResult.Status.GUARD_REJECTED, amount, 0L,
                        guard.reasonToken(), prepared, currentReport);
            }
            if (!authorityRegistry.owns(authorityLease)
                    || (!resumedPrepared
                    && (currentReport == null || !currentReport.authorizes(allocationEpoch)))) {
                return debit(DebitResult.Status.AUTHORITY_LOST, amount, 0L,
                        "authority_changed_before_mutation", prepared, currentReport);
            }
            return null;
        }

        private DebitResult prepareClaimWrite() {
            DesiredClaim current = claims.get(applied.claimId());
            if (current == null) {
                return debit(DebitResult.Status.UNKNOWN_CLAIM, amount, applied.appliedUnits(),
                        "unknown_claim", applied, currentReport);
            }
            if (applied.appliedResources().stream()
                    .anyMatch(value -> !current.claim().selector().accepts(value.resource()))) {
                invalidateEpoch("intent_resource_mismatch");
                return debit(DebitResult.Status.AMBIGUOUS, amount, applied.appliedUnits(),
                        "intent_resource_mismatch", applied, currentReport);
            }
            long target;
            try {
                target = RecoverySchema.checkedAdd(applied.claimReconciledBeforeUnits(),
                        applied.appliedUnits(), "intent claim target");
            } catch (ArithmeticException overflow) {
                invalidateEpoch("intent_claim_overflow");
                return debit(DebitResult.Status.AMBIGUOUS, amount, applied.appliedUnits(),
                        "intent_claim_overflow", applied, currentReport);
            }
            if (target > current.claim().requiredUnits()
                    || (current.reconciledUnits() != applied.claimReconciledBeforeUnits()
                    && current.reconciledUnits() != target)) {
                invalidateEpoch("intent_claim_state_ambiguous");
                return debit(DebitResult.Status.AMBIGUOUS, amount, applied.appliedUnits(),
                        "intent_claim_state_ambiguous", applied, currentReport);
            }
            nextClaim = current.reconciledUnits() == target
                    ? current : current.withReconciledUnits(target);
            if (nextClaim != current) {
                pendingWrite = safeReplaceClaimAsync(current, nextClaim);
                stage = DebitStage.WAIT_CLAIM;
            } else {
                beginAppliedCleanup();
            }
            return null;
        }

        private void beginAppliedCleanup() {
            stage = applied.transferJournal().cleanupPending()
                    ? DebitStage.CLEANUP : DebitStage.WAIT_RECONCILED;
            if (!applied.transferJournal().cleanupPending()) {
                beginIntentReconciliation();
            }
        }

        private void beginIntentReconciliation() {
            if (applied.transferJournal().cleanupPending()) {
                throw new IllegalStateException("furnace output lock must close before reconciliation");
            }
            pendingWrite = safeAdvanceIntentAsync(applied, applied.reconciled());
            stage = DebitStage.WAIT_RECONCILED;
        }

        private DebitPoll complete(DebitResult result) {
            terminal = Objects.requireNonNull(result, "result");
            stage = DebitStage.COMPLETE;
            return DebitPoll.complete(result);
        }

        /** Live mutation evidence for a caller that must immediately place the debited stack. */
        public long confirmedAppliedUnits() {
            return confirmedAppliedUnits;
        }
    }

    public record DebitPoll(DebitPollStatus status, DebitResult result, String reasonToken) {
        public DebitPoll {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "debit poll reason");
            if ((status == DebitPollStatus.COMPLETE) != (result != null)) {
                throw new IllegalArgumentException("debit poll result/status mismatch");
            }
        }

        public static DebitPoll pending(String reasonToken) {
            return new DebitPoll(DebitPollStatus.PENDING, null, reasonToken);
        }

        public static DebitPoll complete(DebitResult result) {
            return new DebitPoll(DebitPollStatus.COMPLETE, result, "debit_complete");
        }
    }

    public record PreparedDebitPoll(
            PreparedDebitPollStatus status,
            PreparedDebitResult result,
            String reasonToken
    ) {
        public PreparedDebitPoll {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "prepared debit poll reason");
            if ((status == PreparedDebitPollStatus.COMPLETE) != (result != null)) {
                throw new IllegalArgumentException("prepared debit poll result/status mismatch");
            }
        }

        public static PreparedDebitPoll pending(String reasonToken) {
            return new PreparedDebitPoll(PreparedDebitPollStatus.PENDING, null, reasonToken);
        }

        public static PreparedDebitPoll complete(PreparedDebitResult result) {
            return new PreparedDebitPoll(PreparedDebitPollStatus.COMPLETE,
                    Objects.requireNonNull(result, "prepared debit result"), "prepared_debit_complete");
        }
    }

    public enum PreparedDebitPollStatus {
        PENDING,
        COMPLETE
    }

    public record PreparedDebitResult(
            PreparedDebitStatus status,
            EffectIntent intent,
            String reasonToken
    ) {
        public PreparedDebitResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "prepared debit result reason");
            if ((status == PreparedDebitStatus.PREPARED) != (intent != null)) {
                throw new IllegalArgumentException("prepared debit status/intent mismatch");
            }
        }

        private static PreparedDebitResult prepared(EffectIntent intent) {
            return new PreparedDebitResult(PreparedDebitStatus.PREPARED,
                    Objects.requireNonNull(intent, "prepared intent"), "debit_prepared");
        }

        private static PreparedDebitResult rejected(String reasonToken) {
            return new PreparedDebitResult(PreparedDebitStatus.REJECTED, null, reasonToken);
        }
    }

    public enum PreparedDebitStatus {
        PREPARED,
        REJECTED
    }

    public enum DebitPollStatus {
        PENDING,
        COMPLETE
    }

    public CreditOperation beginCredit(
            CreditIntent prepared,
            CreditMutationPort mutation
    ) {
        return beginCredit(prepared, mutation, faultInjector);
    }

    public CreditOperation beginCredit(
            CreditIntent prepared,
            CreditMutationPort mutation,
            RecoveryFaultInjector faults
    ) {
        return new CreditOperation(prepared, mutation, null, faults, false);
    }

    public CreditOperation beginReconcileCredit(
            CreditIntent persisted,
            CreditIntentReconciler reconciler
    ) {
        return beginReconcileCredit(persisted, reconciler, faultInjector);
    }

    public CreditOperation beginReconcileCredit(
            CreditIntent persisted,
            CreditIntentReconciler reconciler,
            RecoveryFaultInjector faults
    ) {
        return new CreditOperation(persisted, null, reconciler, faults, false);
    }

    /** Resumes physical credit from a PREPARED intent that is already durable; it never prepares twice. */
    public CreditOperation resumePreparedCredit(
            CreditIntent persisted,
            CreditMutationPort mutation,
            RecoveryFaultInjector faults
    ) {
        return new CreditOperation(persisted, mutation, null, faults, true);
    }

    /** Nonblocking PREPARED -> physical transfer -> APPLIED receipt -> RECONCILED credit. */
    public final class CreditOperation {
        private final CreditIntent initial;
        private final CreditMutationPort mutation;
        private final CreditIntentReconciler reconciler;
        private final RecoveryFaultInjector creditFaults;
        private CreditIntent current;
        private CreditIntent lastDurablyStored;
        private CreditStage stage;
        private CompletionStage<ClaimMutationSink.WriteResult> pendingWrite;
        private CreditResult terminal;
        private boolean physicalMutationApplied;

        private CreditOperation(
                CreditIntent intent,
                CreditMutationPort mutation,
                CreditIntentReconciler reconciler,
                RecoveryFaultInjector creditFaults,
                boolean alreadyPrepared
        ) {
            this.initial = Objects.requireNonNull(intent, "credit intent");
            this.current = intent;
            this.lastDurablyStored = intent;
            this.mutation = mutation;
            this.reconciler = reconciler;
            this.creditFaults = Objects.requireNonNull(creditFaults, "credit faults");
            this.stage = reconciler != null ? CreditStage.RECONCILE
                    : alreadyPrepared ? CreditStage.RESUME_PREPARED : CreditStage.START;
            CreditIntent existing = creditIntents.putIfAbsent(intent.intentId(), intent);
            if (existing != null && !existing.equals(intent)) {
                throw new IllegalArgumentException("credit intent revision mismatch");
            }
        }

        public CreditPoll poll() {
            if (terminal != null) return CreditPoll.complete(terminal);
            for (int transitions = 0; transitions < 8; transitions++) {
                switch (stage) {
                    case START -> {
                        CreditResult invalid = validateCreditIdentity();
                        if (invalid != null) return completeCredit(invalid);
                        if (current.state() != CreditIntent.State.PREPARED) {
                            return completeCredit(credit(
                                    CreditStatus.INVALID_STATE, current, "credit_not_prepared"));
                        }
                        try {
                            CreditIntent enriched = Objects.requireNonNull(
                                    mutation.prepareIntent(current), "prepared credit intent");
                            if (!enriched.equals(current.withTransferJournal(enriched.transferJournal()))
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                    && enriched.transferJournal().phase()
                                            != CustodyTransferJournal.Phase.PLANNED)) {
                                throw new IllegalArgumentException("credit port forged prepared intent");
                            }
                            current = enriched;
                        } catch (RuntimeException rejected) {
                            return completeCredit(credit(
                                    CreditStatus.PREPARE_PERSIST_FAILED, current,
                                    "credit_transfer_plan_rejected"));
                        }
                        pendingWrite = safePrepareCreditAsync(current);
                        stage = CreditStage.WAIT_PREPARED;
                    }
                    case RESUME_PREPARED -> {
                        CreditResult invalid = validateCreditIdentity();
                        if (invalid != null) return completeCredit(invalid);
                        if (current.state() != CreditIntent.State.PREPARED) {
                            return completeCredit(credit(
                                    CreditStatus.INVALID_STATE, current, "credit_not_prepared"));
                        }
                        stage = CreditStage.MUTATE;
                    }
                    case WAIT_PREPARED -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_prepare_rejected");
                        if (write.pending()) return CreditPoll.pending("credit_prepare_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.PREPARE_PERSIST_FAILED, current,
                                    write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        stage = CreditStage.MUTATE;
                    }
                    case MUTATE -> {
                        CreditResult invalid = validateCreditMutationGuard();
                        if (invalid != null) return completeCredit(invalid);
                        try {
                            creditFaults.at(
                                    RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT,
                                    current.attemptId());
                        } catch (RecoveryFaultInjector.InjectedFault injected) {
                            return completeCredit(credit(
                                    CreditStatus.MUTATION_REJECTED, current,
                                    "before_inventory_credit_fault"));
                        }
                        CreditMutationResult mutationResult;
                        try {
                            mutationResult = Objects.requireNonNull(
                                    mutation.credit(current), "credit mutation result");
                        } catch (RuntimeException rejected) {
                            return completeCredit(credit(
                                    CreditStatus.MUTATION_REJECTED, current,
                                    "credit_mutation_rejected"));
                        }
                        if (mutationResult.status() == CreditMutationStatus.PROGRESS) {
                            physicalMutationApplied = true;
                            CreditIntent progressed;
                            try {
                                progressed = current.withTransferJournal(
                                        mutationResult.transferJournal());
                            } catch (RuntimeException invalidProgress) {
                                return completeCredit(credit(
                                        CreditStatus.AMBIGUOUS, current,
                                        "credit_transfer_progress_invalid"));
                            }
                            pendingWrite = safeAdvanceCreditAsync(current, progressed);
                            current = progressed;
                            stage = CreditStage.WAIT_TRANSFER_PROGRESS;
                            break;
                        }
                        if (mutationResult.status() != CreditMutationStatus.APPLIED) {
                            CreditStatus status = switch (mutationResult.status()) {
                                case WAITING_CONTEXT -> CreditStatus.WAITING_CONTEXT;
                                case AMBIGUOUS -> CreditStatus.AMBIGUOUS;
                                default -> CreditStatus.MUTATION_REJECTED;
                            };
                            return completeCredit(credit(status, current, mutationResult.reasonToken()));
                        }
                        physicalMutationApplied = true;
                        try {
                            creditFaults.at(
                                    RecoveryFaultInjector.Hook.AFTER_INVENTORY_CREDIT,
                                    current.attemptId());
                        } catch (RecoveryFaultInjector.InjectedFault injected) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION, current,
                                    "after_inventory_credit_fault"));
                        }
                        try {
                            current = current.settlementReceipt().phase()
                                    == FurnaceExperienceSettlementReceipt.Phase.ARMED
                                    && !mutationResult.settlementReceipt().terminal()
                                    ? throwMissingSettlementReceipt()
                                    : mutationResult.settlementReceipt().phase()
                                    == FurnaceExperienceSettlementReceipt.Phase.NOT_DUE
                                    ? current.applied(mutationResult.reasonToken())
                                    : current.applied(
                                            mutationResult.reasonToken(), mutationResult.settlementReceipt());
                        } catch (RuntimeException missingSettlementReceipt) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION,
                                    current, "credit_settlement_receipt_missing"));
                        }
                        pendingWrite = safeAdvanceCreditAsync(lastDurablyStored, current);
                        stage = CreditStage.WAIT_APPLIED;
                    }
                    case WAIT_TRANSFER_PROGRESS -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_transfer_progress_rejected");
                        if (write.pending()) {
                            return CreditPoll.pending("credit_transfer_progress_pending");
                        }
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION,
                                    lastDurablyStored, write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        stage = CreditStage.MUTATE;
                    }
                    case CLEANUP -> {
                        CreditMutationResult cleanup;
                        try {
                            cleanup = Objects.requireNonNull(
                                    mutation.cleanupApplied(current), "applied credit cleanup result");
                        } catch (RuntimeException rejected) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION, current,
                                    "credit_cleanup_rejected"));
                        }
                        if (cleanup.status() == CreditMutationStatus.WAITING_CONTEXT) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION,
                                    current, cleanup.reasonToken()));
                        }
                        if (cleanup.status() == CreditMutationStatus.AMBIGUOUS
                                || cleanup.status() == CreditMutationStatus.REJECTED) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS, current, cleanup.reasonToken()));
                        }
                        if (cleanup.status() != CreditMutationStatus.PROGRESS) {
                            if (current.transferJournal().cleanupPending()) {
                                return completeCredit(credit(
                                        CreditStatus.AMBIGUOUS, current,
                                        "credit_cleanup_skipped"));
                            }
                            beginCreditReconciledWrite();
                            break;
                        }
                        CreditIntent cleaned;
                        try {
                            cleaned = current.withTransferJournal(cleanup.transferJournal());
                        } catch (RuntimeException invalidCleanup) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS, current,
                                    "credit_cleanup_progress_invalid"));
                        }
                        pendingWrite = safeAdvanceCreditAsync(current, cleaned);
                        current = cleaned;
                        stage = CreditStage.WAIT_CLEANUP;
                    }
                    case WAIT_CLEANUP -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_cleanup_progress_rejected");
                        if (write.pending()) return CreditPoll.pending("credit_cleanup_progress_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION,
                                    lastDurablyStored, write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        if (reconciler != null) {
                            // A cold-start reconciler owns both classification and output-lock
                            // cleanup. There is deliberately no live mutation port in this mode.
                            stage = CreditStage.RECONCILE;
                        } else if (current.transferJournal().cleanupPending()) {
                            stage = CreditStage.CLEANUP;
                        } else {
                            beginCreditReconciledWrite();
                        }
                    }
                    case RECONCILE -> {
                        CreditResult invalid = validateCreditIdentity();
                        if (invalid != null) return completeCredit(invalid);
                        if (current.state() == CreditIntent.State.RECONCILED) {
                            return completeCredit(credit(
                                    CreditStatus.ALREADY_RECONCILED, current,
                                    "credit_already_reconciled"));
                        }
                        if (current.state() == CreditIntent.State.APPLIED) {
                            if (!current.transferJournal().cleanupPending()) {
                                beginCreditReconciledWrite();
                                break;
                            }
                        }
                        CreditMutationResult decision;
                        try {
                            decision = Objects.requireNonNull(
                                    reconciler.reconcile(current), "credit reconcile result");
                        } catch (RuntimeException rejected) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS, current,
                                    "credit_reconciler_rejected"));
                        }
                        if (decision.status() == CreditMutationStatus.WAITING_CONTEXT) {
                            return completeCredit(credit(
                                    CreditStatus.WAITING_CONTEXT, current, decision.reasonToken()));
                        }
                        if (decision.status() == CreditMutationStatus.PROGRESS) {
                            CreditIntent progressed;
                            try {
                                progressed = current.withTransferJournal(decision.transferJournal());
                            } catch (RuntimeException invalidProgress) {
                                return completeCredit(credit(
                                        CreditStatus.AMBIGUOUS, current,
                                        "credit_reconcile_progress_invalid"));
                            }
                            pendingWrite = safeAdvanceCreditAsync(current, progressed);
                            current = progressed;
                            stage = CreditStage.WAIT_RECONCILE_PROGRESS;
                            break;
                        }
                        if (decision.status() == CreditMutationStatus.AMBIGUOUS
                                || decision.status() == CreditMutationStatus.REJECTED) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS, current, decision.reasonToken()));
                        }
                        if (decision.status() == CreditMutationStatus.NOT_APPLIED) {
                            if (current.state() == CreditIntent.State.APPLIED) {
                                return completeCredit(credit(
                                        CreditStatus.AMBIGUOUS, current,
                                        "credit_applied_cleanup_not_progressed"));
                            }
                            CreditIntent reconciled = current.reconciledNoEffect(decision.reasonToken());
                            pendingWrite = safeAdvanceCreditAsync(current, reconciled);
                            current = reconciled;
                            stage = CreditStage.WAIT_NO_EFFECT;
                            break;
                        }
                        if (current.state() == CreditIntent.State.APPLIED) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS, current,
                                    "credit_applied_cleanup_not_progressed"));
                        }
                        CreditIntent applied;
                        try {
                            applied = current.settlementReceipt().phase()
                                    == FurnaceExperienceSettlementReceipt.Phase.ARMED
                                    && !decision.settlementReceipt().terminal()
                                    ? throwMissingSettlementReceipt()
                                    : decision.settlementReceipt().phase()
                                    == FurnaceExperienceSettlementReceipt.Phase.NOT_DUE
                                    ? current.applied(decision.reasonToken())
                                    : current.applied(
                                            decision.reasonToken(), decision.settlementReceipt());
                        } catch (RuntimeException missingSettlementReceipt) {
                            return completeCredit(credit(
                                    CreditStatus.AMBIGUOUS,
                                    current, "credit_reconciled_settlement_receipt_missing"));
                        }
                        pendingWrite = safeAdvanceCreditAsync(current, applied);
                        current = applied;
                        physicalMutationApplied = true;
                        stage = CreditStage.WAIT_APPLIED;
                    }
                    case WAIT_RECONCILE_PROGRESS -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_reconcile_progress_rejected");
                        if (write.pending()) {
                            return CreditPoll.pending("credit_reconcile_progress_pending");
                        }
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.RECONCILE_PERSIST_FAILED,
                                    lastDurablyStored, write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        stage = CreditStage.RECONCILE;
                    }
                    case WAIT_APPLIED -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_applied_rejected");
                        if (write.pending()) return CreditPoll.pending("credit_applied_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.APPLIED_PENDING_RECONCILIATION, current,
                                    write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        if (current.transferJournal().cleanupPending()) {
                            stage = reconciler == null ? CreditStage.CLEANUP : CreditStage.RECONCILE;
                        } else {
                            beginCreditReconciledWrite();
                        }
                    }
                    case WAIT_RECONCILED -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_reconcile_rejected");
                        if (write.pending()) return CreditPoll.pending("credit_reconcile_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.RECONCILE_PERSIST_FAILED, lastDurablyStored,
                                    write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        return completeCredit(credit(
                                CreditStatus.SUCCESS, current, "credit_reconciled"));
                    }
                    case WAIT_NO_EFFECT -> {
                        WritePoll write = pollWrite(pendingWrite, "credit_no_effect_rejected");
                        if (write.pending()) return CreditPoll.pending("credit_no_effect_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeCredit(credit(
                                    CreditStatus.RECONCILE_PERSIST_FAILED, lastDurablyStored,
                                    write.result().reasonToken()));
                        }
                        lastDurablyStored = current;
                        creditIntents.put(current.intentId(), current);
                        return completeCredit(credit(
                                CreditStatus.NO_EFFECT_RECONCILED, current,
                                "credit_no_effect_reconciled"));
                    }
                    case COMPLETE -> throw new IllegalStateException(
                            "completed credit has no terminal transition");
                }
            }
            return CreditPoll.pending("credit_transition_budget");
        }

        private CreditResult validateCreditIdentity() {
            if (!initial.operationId().equals(operationId())) {
                return credit(CreditStatus.WRONG_OPERATION, current, "credit_wrong_operation");
            }
            if (!authorityRegistry.owns(authorityLease)) {
                return credit(CreditStatus.AUTHORITY_LOST, current, "credit_authority_lost");
            }
            if (!initial.stepId().equals(activeConsumerStepId)
                    || !initial.attemptId().equals(activeConsumerAttemptId)) {
                return credit(CreditStatus.MUTATION_REJECTED, current,
                        "credit_inactive_consumer_attempt");
            }
            return null;
        }

        private CreditIntent throwMissingSettlementReceipt() {
            throw new IllegalStateException("credit settlement receipt is not terminal");
        }

        private void beginCreditReconciledWrite() {
            if (current.transferJournal().cleanupPending()) {
                throw new IllegalStateException("credit furnace output lock must close before reconciliation");
            }
            CreditIntent reconciled = current.reconciled("credit_receipt_reconciled");
            pendingWrite = safeAdvanceCreditAsync(current, reconciled);
            current = reconciled;
            stage = CreditStage.WAIT_RECONCILED;
        }

        private CreditResult validateCreditMutationGuard() {
            CreditResult invalid = validateCreditIdentity();
            if (invalid != null) return invalid;
            CreditGuard.Decision guard;
            try {
                guard = Objects.requireNonNull(creditGuard.validate(new CreditGuard.Request(
                        current.operationId(), current.executionId(), current.stepId(), current.attemptId(),
                        current.outputEffectId(), current.sourceFurnaceCustody(),
                        current.targetBotCustody())),
                        "credit guard decision");
            } catch (RuntimeException rejected) {
                return credit(CreditStatus.MUTATION_REJECTED, current, "credit_guard_rejected");
            }
            if (guard.status() != CreditGuard.Status.AUTHORIZED) {
                return credit(CreditStatus.MUTATION_REJECTED, current, guard.reasonToken());
            }
            if (!authorityRegistry.owns(authorityLease)) {
                return credit(CreditStatus.AUTHORITY_LOST, current,
                        "credit_authority_changed_before_mutation");
            }
            return null;
        }

        private CreditPoll completeCredit(CreditResult result) {
            terminal = Objects.requireNonNull(result, "credit result");
            stage = CreditStage.COMPLETE;
            return CreditPoll.complete(result);
        }

        public boolean physicalMutationApplied() {
            return physicalMutationApplied;
        }
    }

    @FunctionalInterface
    public interface CreditMutationPort {
        CreditMutationResult credit(CreditIntent prepared);

        default CreditIntent prepareIntent(CreditIntent prepared) {
            return Objects.requireNonNull(prepared, "prepared credit intent");
        }

        default CreditMutationResult cleanupApplied(CreditIntent applied) {
            Objects.requireNonNull(applied, "applied credit intent");
            return CreditMutationResult.applied(
                    "credit_cleanup_not_required", applied.transferJournal());
        }
    }

    @FunctionalInterface
    public interface CreditIntentReconciler {
        CreditMutationResult reconcile(CreditIntent persisted);
    }

    public record CreditMutationResult(
            CreditMutationStatus status,
            String reasonToken,
            CustodyTransferJournal transferJournal,
            FurnaceExperienceSettlementReceipt settlementReceipt
    ) {
        public CreditMutationResult(CreditMutationStatus status, String reasonToken) {
            this(status, reasonToken, CustodyTransferJournal.none(),
                    FurnaceExperienceSettlementReceipt.notDue());
        }

        public CreditMutationResult(
                CreditMutationStatus status,
                String reasonToken,
                CustodyTransferJournal transferJournal
        ) {
            this(status, reasonToken, transferJournal, FurnaceExperienceSettlementReceipt.notDue());
        }

        public CreditMutationResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "credit mutation reason");
            Objects.requireNonNull(transferJournal, "credit transfer journal");
            Objects.requireNonNull(settlementReceipt, "credit settlement receipt");
            if (status == CreditMutationStatus.PROGRESS
                    && transferJournal.protocol() == CustodyTransferJournal.Protocol.NONE) {
                throw new IllegalArgumentException("credit progress requires a custody journal");
            }
            if (status == CreditMutationStatus.APPLIED && !transferJournal.complete()) {
                throw new IllegalArgumentException("applied credit lacks destination receipt");
            }
        }

        public static CreditMutationResult applied(String reasonToken) {
            return new CreditMutationResult(CreditMutationStatus.APPLIED, reasonToken);
        }

        public static CreditMutationResult applied(
                String reasonToken, CustodyTransferJournal transferJournal) {
            return new CreditMutationResult(
                    CreditMutationStatus.APPLIED, reasonToken, transferJournal);
        }

        public static CreditMutationResult applied(
                String reasonToken,
                CustodyTransferJournal transferJournal,
                FurnaceExperienceSettlementReceipt settlementReceipt
        ) {
            return new CreditMutationResult(
                    CreditMutationStatus.APPLIED, reasonToken, transferJournal, settlementReceipt);
        }

        public static CreditMutationResult progress(
                String reasonToken, CustodyTransferJournal transferJournal) {
            return new CreditMutationResult(
                    CreditMutationStatus.PROGRESS, reasonToken, transferJournal);
        }
    }

    public enum CreditMutationStatus {
        APPLIED,
        PROGRESS,
        NOT_APPLIED,
        WAITING_CONTEXT,
        AMBIGUOUS,
        REJECTED
    }

    public record CreditResult(CreditStatus status, CreditIntent intent, String reasonToken) {
        public CreditResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(intent, "intent");
            reasonToken = RecoverySchema.requireToken(reasonToken, "credit result reason");
        }
    }

    public record CreditPoll(CreditPollStatus status, CreditResult result, String reasonToken) {
        public CreditPoll {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "credit poll reason");
            if ((status == CreditPollStatus.COMPLETE) != (result != null)) {
                throw new IllegalArgumentException("credit poll result/status mismatch");
            }
        }

        public static CreditPoll pending(String reasonToken) {
            return new CreditPoll(CreditPollStatus.PENDING, null, reasonToken);
        }

        public static CreditPoll complete(CreditResult result) {
            return new CreditPoll(CreditPollStatus.COMPLETE, result, "credit_complete");
        }
    }

    public enum CreditPollStatus { PENDING, COMPLETE }

    public enum CreditStatus {
        SUCCESS,
        NO_EFFECT_RECONCILED,
        ALREADY_RECONCILED,
        WRONG_OPERATION,
        AUTHORITY_LOST,
        INVALID_STATE,
        PREPARE_PERSIST_FAILED,
        MUTATION_REJECTED,
        APPLIED_PENDING_RECONCILIATION,
        RECONCILE_PERSIST_FAILED,
        WAITING_CONTEXT,
        AMBIGUOUS
    }

    private static CreditResult credit(
            CreditStatus status, CreditIntent intent, String reasonToken) {
        return new CreditResult(status, intent, reasonToken);
    }

    private enum CreditStage {
        START,
        RESUME_PREPARED,
        WAIT_PREPARED,
        MUTATE,
        WAIT_TRANSFER_PROGRESS,
        CLEANUP,
        WAIT_CLEANUP,
        RECONCILE,
        WAIT_RECONCILE_PROGRESS,
        WAIT_APPLIED,
        WAIT_RECONCILED,
        WAIT_NO_EFFECT,
        COMPLETE
    }

    private enum DebitStage {
        START,
        RESUME_PREPARED,
        RECOUNT,
        WAIT_PREPARED,
        MUTATE,
        WAIT_TRANSFER_PROGRESS,
        WAIT_APPLIED,
        WAIT_CLAIM,
        CLEANUP,
        WAIT_CLEANUP,
        WAIT_RECONCILED,
        COMPLETE
    }

    private enum PreparedDebitStage {
        START,
        WAIT_PERSIST,
        COMPLETE
    }

    /** Nonblocking prepare-only lifecycle for an external exact-key effect owner. */
    public final class PreparedDebitOperation {
        private final UUID requestedOperationId;
        private final String rootConsumerStepId;
        private final UUID childAttemptId;
        private final UUID claimId;
        private final ResourceKey exactKey;
        private final long amount;
        private final DebitMutationPort operationMutationPort;
        private final boolean resumedPrepared;
        private PreparedDebitStage stage = PreparedDebitStage.START;
        private DesiredClaim claim;
        private EffectIntent prepared;
        private CompletionStage<ClaimMutationSink.WriteResult> pendingWrite;
        private PreparedDebitResult terminal;

        private PreparedDebitOperation(
                UUID operationId,
                String rootConsumerStepId,
                UUID childAttemptId,
                UUID claimId,
                ResourceKey exactKey,
                long amount,
                DebitMutationPort operationMutationPort
        ) {
            this(operationId, rootConsumerStepId, childAttemptId, claimId, exactKey, amount,
                    operationMutationPort, null);
        }

        private PreparedDebitOperation(
                UUID operationId,
                String rootConsumerStepId,
                UUID childAttemptId,
                UUID claimId,
                ResourceKey exactKey,
                long amount,
                DebitMutationPort operationMutationPort,
                EffectIntent resumedPrepared
        ) {
            this.requestedOperationId = RecoveryIds.require(operationId, "operationId");
            this.rootConsumerStepId = RecoverySchema.requireStepId(rootConsumerStepId, "rootConsumerStepId");
            this.childAttemptId = RecoveryIds.require(childAttemptId, "childAttemptId");
            this.claimId = RecoveryIds.require(claimId, "claimId");
            this.exactKey = Objects.requireNonNull(exactKey, "exactKey");
            RecoverySchema.requireUnits(amount, "prepared debit amount");
            if (amount == 0L) throw new IllegalArgumentException("prepared debit amount must be positive");
            this.amount = amount;
            this.operationMutationPort = Objects.requireNonNull(
                    operationMutationPort, "operationMutationPort");
            this.resumedPrepared = resumedPrepared != null;
            this.prepared = resumedPrepared;
        }

        /** Polls only durable validation, planning, and PREPARED persistence. */
        public PreparedDebitPoll poll() {
            if (terminal != null) return PreparedDebitPoll.complete(terminal);
            for (int transitions = 0; transitions < 10; transitions++) {
                switch (stage) {
                    case START -> {
                        if (!ClaimBackedReservationService.this.operationId().equals(requestedOperationId)) {
                            return complete(PreparedDebitResult.rejected("wrong_operation"));
                        }
                        if (!authorityRegistry.owns(authorityLease)) {
                            return complete(PreparedDebitResult.rejected("authority_lost"));
                        }
                        if (!rootConsumerStepId.equals(activeConsumerStepId)
                                || !childAttemptId.equals(activeConsumerAttemptId)) {
                            return complete(PreparedDebitResult.rejected("inactive_child_attempt"));
                        }
                        claim = claims.get(claimId);
                        if (claim == null || !claim.consumerStepId().equals(rootConsumerStepId)) {
                            return complete(PreparedDebitResult.rejected("wrong_consumer_step"));
                        }
                        if (claim.mode() != DesiredClaim.Mode.CONSUME
                                || claim.lifecycle() != DesiredClaim.DurableLifecycle.DUE
                                || claim.outstandingUnits() < amount) {
                            return complete(PreparedDebitResult.rejected("claim_not_debitable"));
                        }
                        if (!(claim.claim().selector() instanceof ResourceSelector.Exact exact)
                                || !exact.key().equals(exactKey)) {
                            return complete(PreparedDebitResult.rejected("exact_claim_mismatch"));
                        }
                        if (resumedPrepared) {
                            if (!prepared.claimId().equals(claimId)
                                    || prepared.requestedUnits() != amount
                                    || !prepared.stepId().equals(rootConsumerStepId)
                                    || !prepared.attemptId().equals(childAttemptId)) {
                                return complete(PreparedDebitResult.rejected("prepared_debit_lineage_mismatch"));
                            }
                            try {
                                DebitGuard.Decision guard = Objects.requireNonNull(
                                        debitGuard.validate(new DebitGuard.Request(
                                                requestedOperationId, rootConsumerStepId, childAttemptId,
                                                claimId, claim.custodyIdentity())),
                                        "resumed prepared debit guard decision");
                                if (guard.status() != DebitGuard.Status.AUTHORIZED) {
                                    return complete(PreparedDebitResult.rejected(guard.reasonToken()));
                                }
                            } catch (RuntimeException rejected) {
                                return complete(PreparedDebitResult.rejected("prepared_debit_guard_rejected"));
                            }
                            return complete(PreparedDebitResult.prepared(prepared));
                        }
                        RecountResult recount = ClaimBackedReservationService.this.recount();
                        if (recount.status() == RecountStatus.PERSIST_PENDING) {
                            return PreparedDebitPoll.pending(recount.reasonToken());
                        }
                        if (recount.status() != RecountStatus.FRESH) {
                            return complete(PreparedDebitResult.rejected(recount.reasonToken()));
                        }
                        Availability availability = availableTo(
                                claimId, new ResourceSelector.Exact(exactKey));
                        if (availability.status() != Availability.Status.AVAILABLE
                                || availability.units() < amount) {
                            return complete(PreparedDebitResult.rejected(availability.reasonToken()));
                        }
                        DebitGuard.Decision guard;
                        try {
                            guard = Objects.requireNonNull(debitGuard.validate(new DebitGuard.Request(
                                    requestedOperationId, rootConsumerStepId, childAttemptId, claimId,
                                    claim.custodyIdentity())), "prepared debit guard decision");
                        } catch (RuntimeException rejected) {
                            return complete(PreparedDebitResult.rejected("prepared_debit_guard_rejected"));
                        }
                        if (guard.status() != DebitGuard.Status.AUTHORIZED) {
                            return complete(PreparedDebitResult.rejected(guard.reasonToken()));
                        }
                        if (!authorityRegistry.owns(authorityLease)
                                || currentReport == null || !currentReport.authorizes(allocationEpoch)) {
                            return complete(PreparedDebitResult.rejected("authority_changed_before_prepare"));
                        }
                        if (intents.size() >= RecoverySchema.MAX_RECEIPTS) {
                            return complete(PreparedDebitResult.rejected("effect_intent_count_bound"));
                        }
                        prepared = EffectIntent.prepared(
                                UUID.randomUUID(), requestedOperationId, rootConsumerStepId,
                                childAttemptId, claim, amount, currentReport.digest(), availability.resources());
                        try {
                            DebitMutationPort.DebitCommand command = new DebitMutationPort.DebitCommand(
                                    requestedOperationId, claimId, claim.custodyIdentity(),
                                    claim.claim().selector(), amount, availability.resources(),
                                    currentReport.digest(), prepared.transferJournal());
                            EffectIntent enriched = Objects.requireNonNull(
                                    operationMutationPort.prepareIntent(command, prepared),
                                    "prepared debit intent");
                            EffectIntent expectedEnriched = prepared.withTransferJournal(
                                    enriched.transferJournal());
                            if (!enriched.equals(expectedEnriched)
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && enriched.transferJournal().phase()
                                            != CustodyTransferJournal.Phase.PLANNED)
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && !exactKey.equals(enriched.transferJournal().resource()))
                                    || (enriched.transferJournal().protocol()
                                            != CustodyTransferJournal.Protocol.NONE
                                        && enriched.transferJournal().units() != amount)) {
                                throw new IllegalArgumentException("debit port forged prepared intent");
                            }
                            prepared = enriched;
                        } catch (RuntimeException rejected) {
                            return complete(PreparedDebitResult.rejected("transfer_plan_rejected"));
                        }
                        pendingWrite = safeCreateIntentAsync(prepared);
                        stage = PreparedDebitStage.WAIT_PERSIST;
                    }
                    case WAIT_PERSIST -> {
                        WritePoll write = pollWrite(pendingWrite, "prepared_intent_rejected");
                        if (write.pending()) return PreparedDebitPoll.pending("prepared_intent_pending");
                        if (!write.result().storedSuccessfully()) {
                            return complete(PreparedDebitResult.rejected(write.result().reasonToken()));
                        }
                        intents.put(prepared.intentId(), prepared);
                        return complete(PreparedDebitResult.prepared(prepared));
                    }
                    case COMPLETE -> throw new IllegalStateException(
                            "completed prepared debit has no terminal transition");
                }
            }
            return PreparedDebitPoll.pending("prepared_debit_transition_budget");
        }

        public EffectIntent preparedIntent() {
            return prepared;
        }

        private PreparedDebitPoll complete(PreparedDebitResult result) {
            terminal = Objects.requireNonNull(result, "prepared debit result");
            stage = PreparedDebitStage.COMPLETE;
            return PreparedDebitPoll.complete(result);
        }
    }

    /** Starts nonblocking reconciliation of one ticket-decoded PREPARED/APPLIED debit intent. */
    public DecodedIntentReconciliation beginDecodedIntentReconciliation(
            EffectIntent decodedIntent,
            EffectIntentReconciler reconciler
    ) {
        return new DecodedIntentReconciliation(decodedIntent, reconciler);
    }

    /**
     * Reattaches to the authority's newest durable revision for an intent before starting live
     * reconciliation. A stale PREPARED caller therefore cannot overwrite an already APPLIED or
     * RECONCILED revision when the same external effect is retried.
     */
    public DecodedIntentReconciliation resumeDecodedIntentReconciliation(
            EffectIntent suppliedIntent,
            EffectIntentReconciler reconciler
    ) {
        Objects.requireNonNull(suppliedIntent, "suppliedIntent");
        Objects.requireNonNull(reconciler, "reconciler");
        EffectIntent stored = intents.get(suppliedIntent.intentId());
        if (stored == null) return new DecodedIntentReconciliation(suppliedIntent, reconciler);
        if (!sameIntentLineage(stored, suppliedIntent)) {
            throw new IllegalArgumentException("decoded intent lineage mismatch");
        }
        return new DecodedIntentReconciliation(stored, reconciler);
    }

    private static boolean sameIntentLineage(EffectIntent current, EffectIntent supplied) {
        return current.intentId().equals(supplied.intentId())
                && current.operationId().equals(supplied.operationId())
                && current.stepId().equals(supplied.stepId())
                && current.attemptId().equals(supplied.attemptId())
                && current.claimId().equals(supplied.claimId())
                && current.requestedUnits() == supplied.requestedUnits()
                && current.claimReconciledBeforeUnits() == supplied.claimReconciledBeforeUnits()
                && current.preDebitDigest().equals(supplied.preDebitDigest())
                && current.authorizedResources().equals(supplied.authorizedResources());
    }

    public final class DecodedIntentReconciliation {
        private final EffectIntent decoded;
        private final EffectIntentReconciler reconciler;
        private DecodedIntentStage stage = DecodedIntentStage.START;
        private EffectIntent current;
        private DesiredClaim expectedClaim;
        private DesiredClaim nextClaim;
        private CompletionStage<ClaimMutationSink.WriteResult> pendingWrite;
        private DebitResult terminal;

        private DecodedIntentReconciliation(EffectIntent decoded, EffectIntentReconciler reconciler) {
            this.decoded = Objects.requireNonNull(decoded, "decodedIntent");
            this.current = decoded;
            this.reconciler = Objects.requireNonNull(reconciler, "reconciler");
        }

        public DebitPoll poll() {
            if (terminal != null) return DebitPoll.complete(terminal);
            for (int transitions = 0; transitions < 10; transitions++) {
                switch (stage) {
                    case START -> {
                        if (!decoded.operationId().equals(operationId())) {
                            return completeDecoded(debit(DebitResult.Status.WRONG_OPERATION,
                                    decoded.requestedUnits(), 0L, "wrong_operation", decoded, currentReport));
                        }
                        if (!authorityRegistry.owns(authorityLease)) {
                            return completeDecoded(debit(DebitResult.Status.AUTHORITY_LOST,
                                    decoded.requestedUnits(), 0L, "authority_lost", decoded, currentReport));
                        }
                        intents.put(current.intentId(), current);
                        invalidateEpoch("decoded_intent_reconciliation");
                        if (current.state() == EffectIntent.State.RECONCILED) {
                            return completeDecoded(debit(DebitResult.Status.ALREADY_RECONCILED,
                                    decoded.requestedUnits(), decoded.appliedUnits(),
                                    "intent_already_reconciled", decoded, currentReport));
                        }
                        if (current.state() == EffectIntent.State.APPLIED
                                && !current.transferJournal().cleanupPending()) {
                            stage = DecodedIntentStage.PREPARE_CLAIM;
                            break;
                        }
                        EffectIntentReconciler.Decision decision;
                        try {
                            decision = Objects.requireNonNull(reconciler.reconcile(current),
                                    "reconcile decision");
                        } catch (RuntimeException rejected) {
                            return completeDecoded(debit(DebitResult.Status.RECOUNT_FAILED,
                                    decoded.requestedUnits(), 0L,
                                    "intent_reconciler_rejected", decoded, currentReport));
                        }
                        if (decision.outcome() == EffectIntentReconciler.Outcome.WAITING_CONTEXT) {
                            return completeDecoded(debit(DebitResult.Status.WAITING_CONTEXT,
                                    decoded.requestedUnits(), 0L, decision.reasonToken(), decoded, currentReport));
                        }
                        if (decision.outcome() == EffectIntentReconciler.Outcome.AMBIGUOUS) {
                            return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                    decoded.requestedUnits(), 0L, decision.reasonToken(), decoded, currentReport));
                        }
                        if (decision.outcome() == EffectIntentReconciler.Outcome.PROGRESS) {
                            EffectIntent progressed;
                            try {
                                progressed = current.withTransferJournal(decision.transferJournal());
                            } catch (RuntimeException invalidProgress) {
                                return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                        current.requestedUnits(), 0L,
                                        "reconciler_transfer_progress_invalid", current, currentReport));
                            }
                            pendingWrite = safeAdvanceIntentAsync(current, progressed);
                            current = progressed;
                            stage = DecodedIntentStage.WAIT_TRANSFER_PROGRESS;
                            break;
                        }
                        if (decision.outcome() == EffectIntentReconciler.Outcome.NOT_APPLIED) {
                            if (current.state() == EffectIntent.State.APPLIED) {
                                return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                        current.requestedUnits(), current.appliedUnits(),
                                        "applied_cleanup_not_progressed", current, currentReport));
                            }
                            EffectIntent expected = current;
                            current = current.reconciledNoEffect(decision.reasonToken());
                            pendingWrite = safeAdvanceIntentAsync(expected, current);
                            stage = DecodedIntentStage.WAIT_NO_EFFECT;
                            break;
                        }
                        if (current.state() == EffectIntent.State.APPLIED) {
                            return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                    current.requestedUnits(), current.appliedUnits(),
                                    "applied_cleanup_not_progressed", current, currentReport));
                        }
                        try {
                            EffectIntent expected = current;
                            current = current.applied(decision.appliedResources(), decision.reasonToken());
                            pendingWrite = safeAdvanceIntentAsync(expected, current);
                        } catch (RuntimeException invalidEvidence) {
                            long units = sumAmounts(decision.appliedResources(),
                                    "ambiguous reconciler applied units");
                            return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                    decoded.requestedUnits(), units,
                                    "reconciler_evidence_invalid", decoded, currentReport));
                        }
                        stage = DecodedIntentStage.WAIT_APPLIED;
                    }
                    case WAIT_TRANSFER_PROGRESS -> {
                        WritePoll write = pollWrite(pendingWrite, "decoded_transfer_progress_rejected");
                        if (write.pending()) {
                            return DebitPoll.pending("decoded_transfer_progress_pending");
                        }
                        if (!write.result().storedSuccessfully()) {
                            return completeDecoded(debit(DebitResult.Status.RECONCILE_PERSIST_FAILED,
                                    current.requestedUnits(), 0L, write.result().reasonToken(),
                                    current, currentReport));
                        }
                        intents.put(current.intentId(), current);
                        stage = DecodedIntentStage.START;
                    }
                    case WAIT_APPLIED -> {
                        WritePoll write = pollWrite(pendingWrite, "decoded_intent_applied_rejected");
                        if (write.pending()) return DebitPoll.pending("decoded_intent_applied_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeDecoded(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    decoded.requestedUnits(), current.appliedUnits(), write.result().reasonToken(),
                                    decoded, currentReport));
                        }
                        intents.put(current.intentId(), current);
                        stage = DecodedIntentStage.PREPARE_CLAIM;
                    }
                    case PREPARE_CLAIM -> {
                        expectedClaim = claims.get(current.claimId());
                        if (expectedClaim == null) {
                            return completeDecoded(debit(DebitResult.Status.UNKNOWN_CLAIM,
                                    current.requestedUnits(), current.appliedUnits(),
                                    "unknown_claim", current, currentReport));
                        }
                        long target;
                        try {
                            target = RecoverySchema.checkedAdd(current.claimReconciledBeforeUnits(),
                                    current.appliedUnits(), "decoded intent claim target");
                        } catch (ArithmeticException overflow) {
                            return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                    current.requestedUnits(), current.appliedUnits(),
                                    "intent_claim_overflow", current, currentReport));
                        }
                        if (target > expectedClaim.claim().requiredUnits()
                                || (expectedClaim.reconciledUnits() != current.claimReconciledBeforeUnits()
                                && expectedClaim.reconciledUnits() != target)) {
                            return completeDecoded(debit(DebitResult.Status.AMBIGUOUS,
                                    current.requestedUnits(), current.appliedUnits(),
                                    "intent_claim_state_ambiguous", current, currentReport));
                        }
                        nextClaim = expectedClaim.reconciledUnits() == target
                                ? expectedClaim : expectedClaim.withReconciledUnits(target);
                        if (nextClaim != expectedClaim) {
                            pendingWrite = safeReplaceClaimAsync(expectedClaim, nextClaim);
                            stage = DecodedIntentStage.WAIT_CLAIM;
                        } else {
                            beginDecodedCleanupOrReconciled();
                        }
                    }
                    case WAIT_CLAIM -> {
                        WritePoll write = pollWrite(pendingWrite, "decoded_claim_replace_rejected");
                        if (write.pending()) return DebitPoll.pending("decoded_claim_reconcile_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeDecoded(debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                                    current.requestedUnits(), current.appliedUnits(), write.result().reasonToken(),
                                    current, currentReport));
                        }
                        claims.put(nextClaim.claimId(), nextClaim);
                        beginDecodedCleanupOrReconciled();
                    }
                    case WAIT_RECONCILED -> {
                        WritePoll write = pollWrite(pendingWrite, "decoded_intent_reconcile_rejected");
                        if (write.pending()) return DebitPoll.pending("decoded_intent_reconcile_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeDecoded(debit(DebitResult.Status.RECONCILE_PERSIST_FAILED,
                                    current.requestedUnits(), current.appliedUnits(), write.result().reasonToken(),
                                    current, currentReport));
                        }
                        current = current.reconciled();
                        intents.put(current.intentId(), current);
                        invalidateEpoch("decoded_claim_debit_reconciled");
                        DesiredClaim resolved = claims.get(current.claimId());
                        DebitResult.Status status = resolved != null
                                && resolved.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                                ? DebitResult.Status.SUCCESS : DebitResult.Status.PARTIAL_SUCCESS;
                        return completeDecoded(debit(status, current.requestedUnits(), current.appliedUnits(),
                                "decoded_claim_debit_reconciled", current, currentReport));
                    }
                    case WAIT_NO_EFFECT -> {
                        WritePoll write = pollWrite(pendingWrite, "decoded_no_effect_rejected");
                        if (write.pending()) return DebitPoll.pending("decoded_no_effect_pending");
                        if (!write.result().storedSuccessfully()) {
                            return completeDecoded(debit(DebitResult.Status.RECONCILE_PERSIST_FAILED,
                                    decoded.requestedUnits(), 0L, write.result().reasonToken(),
                                    decoded, currentReport));
                        }
                        intents.put(current.intentId(), current);
                        return completeDecoded(debit(DebitResult.Status.NO_EFFECT_RECONCILED,
                                current.requestedUnits(), 0L, "no_effect_reconciled", current, currentReport));
                    }
                    case COMPLETE -> throw new IllegalStateException(
                            "completed decoded intent has no terminal transition");
                }
            }
            return DebitPoll.pending("decoded_intent_transition_budget");
        }

        private void beginDecodedReconciledWrite() {
            if (current.transferJournal().cleanupPending()) {
                throw new IllegalStateException("decoded furnace output lock must close before reconciliation");
            }
            pendingWrite = safeAdvanceIntentAsync(current, current.reconciled());
            stage = DecodedIntentStage.WAIT_RECONCILED;
        }

        private void beginDecodedCleanupOrReconciled() {
            if (current.transferJournal().cleanupPending()) {
                // Re-enter START so the operation-specific reconciler performs the persisted
                // HELD -> RELEASE_AUTHORIZED -> RELEASED cleanup sequence after claim evidence.
                stage = DecodedIntentStage.START;
            } else {
                beginDecodedReconciledWrite();
            }
        }

        private DebitPoll completeDecoded(DebitResult result) {
            terminal = Objects.requireNonNull(result, "decoded reconciliation result");
            stage = DecodedIntentStage.COMPLETE;
            return DebitPoll.complete(result);
        }
    }

    private enum DecodedIntentStage {
        START,
        WAIT_TRANSFER_PROGRESS,
        WAIT_APPLIED,
        PREPARE_CLAIM,
        WAIT_CLAIM,
        WAIT_RECONCILED,
        WAIT_NO_EFFECT,
        COMPLETE
    }

    /** Compatibility adapter for detached synchronous fixtures. Production callers poll the operation above. */
    public DebitResult reconcileDecodedIntent(
            EffectIntent decodedIntent,
            EffectIntentReconciler reconciler
    ) {
        if (!mutationSink.detachedSynchronousFixture()) {
            throw new IllegalStateException(
                    "decoded intent reconciliation requires a nonblocking poll adapter");
        }
        DecodedIntentReconciliation operation = beginDecodedIntentReconciliation(
                decodedIntent, reconciler);
        DebitPoll poll = operation.poll();
        if (poll.status() != DebitPollStatus.COMPLETE) {
            throw new IllegalStateException("detached decoded intent fixture did not complete synchronously");
        }
        return poll.result();
    }

    /** Relevant external mutation invalidates allocations while retaining explicit deficits for inspection. */
    public EpochInvalidationResult invalidateEpoch(String reasonToken) {
        reasonToken = RecoverySchema.requireToken(reasonToken, "epoch invalidation reason");
        ReconciliationReport stale = currentReport == null ? null : currentReport.stale();
        currentReport = stale;
        currentObservation = null;
        if (allocationEpoch == Long.MAX_VALUE) {
            return new EpochInvalidationResult(EpochInvalidationStatus.EPOCH_EXHAUSTED, allocationEpoch, reasonToken);
        }
        allocationEpoch++;
        // A stale report authorizes nothing. The next recount persists the new epoch nonblockingly;
        // never enqueue an untracked best-effort write here and pretend it was acknowledged.
        return new EpochInvalidationResult(EpochInvalidationStatus.INVALIDATED, allocationEpoch, reasonToken);
    }

    /** Explicit durable terminal release. Claims remain authoritative until this or a reconciled debit. */
    public TerminalReleaseResult releaseTerminal() {
        if (!authorityRegistry.owns(authorityLease)) {
            return new TerminalReleaseResult(TerminalReleaseStatus.AUTHORITY_LOST, "authority_lost");
        }
        if (pendingTerminalRelease != null) {
            WritePoll write = pollWrite(pendingTerminalRelease.write(), "terminal_claim_write_rejected");
            if (write.pending()) {
                return new TerminalReleaseResult(
                        TerminalReleaseStatus.PERSIST_PENDING, "terminal_release_pending");
            }
            PendingTerminalRelease completed = pendingTerminalRelease;
            pendingTerminalRelease = null;
            if (!write.result().storedSuccessfully()) {
                return new TerminalReleaseResult(
                        TerminalReleaseStatus.PERSIST_REJECTED, write.result().reasonToken());
            }
            claims.clear();
            completed.released().forEach(value -> claims.put(value.claimId(), value));
            invalidateEpoch("terminal_claim_release");
            ClaimAuthorityRegistry.ReleaseResult release = authorityRegistry.release(authorityLease);
            return new TerminalReleaseResult(
                    release.status() == ClaimAuthorityRegistry.ReleaseStatus.RELEASED
                            ? TerminalReleaseStatus.RELEASED : TerminalReleaseStatus.AUTHORITY_LOST,
                    release.status() == ClaimAuthorityRegistry.ReleaseStatus.RELEASED
                            ? "terminal_claims_released" : "authority_lost");
        }
        boolean unresolvedIntent = intents.values().stream()
                .anyMatch(value -> value.state() != EffectIntent.State.RECONCILED);
        boolean unresolvedCredit = creditIntents.values().stream()
                .anyMatch(value -> value.state() != CreditIntent.State.RECONCILED);
        if (unresolvedIntent || unresolvedCredit) {
            return new TerminalReleaseResult(TerminalReleaseStatus.PENDING_INTENT, "pending_effect_intent");
        }
        List<DesiredClaim> expected = List.copyOf(claims.values());
        List<DesiredClaim> released = expected.stream().map(DesiredClaim::released).toList();
        CompletionStage<ClaimMutationSink.WriteResult> write;
        try {
            write = Objects.requireNonNull(mutationSink.replaceClaims(expected, released), "terminal claim write");
        } catch (RuntimeException ignored) {
            write = rejectedWrite("terminal_claim_write_rejected");
        }
        pendingTerminalRelease = new PendingTerminalRelease(expected, released, write);
        return releaseTerminal();
    }

    private DebitResult reconcileAppliedIntent(
            EffectIntent applied,
            DebitMutationPort operationMutationPort
    ) {
        if (applied.state() != EffectIntent.State.APPLIED) {
            throw new IllegalArgumentException("reconcileAppliedIntent requires APPLIED state");
        }
        DesiredClaim current = claims.get(applied.claimId());
        if (current == null) {
            return debit(DebitResult.Status.UNKNOWN_CLAIM, applied.requestedUnits(), applied.appliedUnits(),
                    "unknown_claim", applied, currentReport);
        }
        boolean selectorMismatch = applied.appliedResources().stream()
                .anyMatch(value -> !current.claim().selector().accepts(value.resource()));
        if (selectorMismatch) {
            return debit(DebitResult.Status.AMBIGUOUS, applied.requestedUnits(), applied.appliedUnits(),
                    "intent_resource_mismatch", applied, currentReport);
        }
        long target;
        try {
            target = RecoverySchema.checkedAdd(
                    applied.claimReconciledBeforeUnits(), applied.appliedUnits(), "intent claim target");
        } catch (ArithmeticException overflow) {
            return debit(DebitResult.Status.AMBIGUOUS, applied.requestedUnits(), applied.appliedUnits(),
                    "intent_claim_overflow", applied, currentReport);
        }
        if (target > current.claim().requiredUnits()
                || (current.reconciledUnits() != applied.claimReconciledBeforeUnits()
                && current.reconciledUnits() != target)) {
            return debit(DebitResult.Status.AMBIGUOUS, applied.requestedUnits(), applied.appliedUnits(),
                    "intent_claim_state_ambiguous", applied, currentReport);
        }
        DesiredClaim next = current;
        if (current.reconciledUnits() != target) {
            next = current.withReconciledUnits(target);
            ClaimMutationSink.WriteResult claimWrite = safeReplaceClaim(current, next);
            if (!claimWrite.storedSuccessfully()) {
                invalidateEpoch("applied_claim_not_reconciled");
                return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                        applied.requestedUnits(), applied.appliedUnits(), claimWrite.reasonToken(), applied, currentReport);
            }
            claims.put(next.claimId(), next);
        }
        for (int cleanupStage = 0;
             applied.transferJournal().cleanupPending() && cleanupStage < 4;
             cleanupStage++) {
            DebitMutationPort.CleanupResult cleanup;
            try {
                cleanup = Objects.requireNonNull(operationMutationPort.cleanupApplied(
                        new DebitMutationPort.DebitCommand(
                                applied.operationId(), applied.claimId(), next.custodyIdentity(),
                                next.claim().selector(), applied.requestedUnits(),
                                applied.authorizedResources(), applied.preDebitDigest(),
                                applied.transferJournal())), "applied debit cleanup result");
            } catch (RuntimeException rejected) {
                return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                        applied.requestedUnits(), applied.appliedUnits(),
                        "transfer_cleanup_rejected", applied, currentReport);
            }
            if (cleanup.status() != DebitMutationPort.CleanupStatus.PROGRESS) {
                DebitResult.Status status = cleanup.status() == DebitMutationPort.CleanupStatus.REJECTED
                        ? DebitResult.Status.AMBIGUOUS
                        : DebitResult.Status.APPLIED_PENDING_RECONCILIATION;
                return debit(status, applied.requestedUnits(), applied.appliedUnits(),
                        cleanup.evidenceToken(), applied, currentReport);
            }
            EffectIntent cleaned;
            try {
                cleaned = applied.withTransferJournal(cleanup.transferJournal());
            } catch (RuntimeException invalidCleanup) {
                return debit(DebitResult.Status.AMBIGUOUS,
                        applied.requestedUnits(), applied.appliedUnits(),
                        "transfer_cleanup_progress_invalid", applied, currentReport);
            }
            ClaimMutationSink.WriteResult cleanupWrite = safeAdvanceIntent(applied, cleaned);
            if (!cleanupWrite.storedSuccessfully()) {
                return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                        applied.requestedUnits(), applied.appliedUnits(),
                        cleanupWrite.reasonToken(), applied, currentReport);
            }
            applied = cleaned;
            intents.put(applied.intentId(), applied);
        }
        if (applied.transferJournal().cleanupPending()) {
            return debit(DebitResult.Status.APPLIED_PENDING_RECONCILIATION,
                    applied.requestedUnits(), applied.appliedUnits(),
                    "transfer_cleanup_stage_bound", applied, currentReport);
        }
        EffectIntent reconciled = applied.reconciled();
        ClaimMutationSink.WriteResult intentWrite = safeAdvanceIntent(applied, reconciled);
        if (!intentWrite.storedSuccessfully()) {
            intents.put(applied.intentId(), applied);
            invalidateEpoch("reconciled_intent_not_persisted");
            return debit(DebitResult.Status.RECONCILE_PERSIST_FAILED,
                    applied.requestedUnits(), applied.appliedUnits(), intentWrite.reasonToken(), applied, currentReport);
        }
        intents.put(reconciled.intentId(), reconciled);
        invalidateEpoch("claim_debit_reconciled");
        DebitResult.Status status = next.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                ? DebitResult.Status.SUCCESS : DebitResult.Status.PARTIAL_SUCCESS;
        return debit(status, applied.requestedUnits(), applied.appliedUnits(),
                status == DebitResult.Status.SUCCESS ? "claim_debit_reconciled" : "partial_debit_reconciled",
                reconciled, currentReport);
    }

    private List<CustodyIdentity> requiredCustodies() {
        return claims.values().stream()
                .filter(value -> value.lifecycle() != DesiredClaim.DurableLifecycle.CONSUMED
                        && value.lifecycle() != DesiredClaim.DurableLifecycle.RELEASED)
                .map(DesiredClaim::custodyIdentity)
                .distinct()
                .sorted()
                .toList();
    }

    private ClaimObservationStatus statusFor(UUID claimId) {
        if (currentReport == null) return null;
        return currentReport.statuses().stream()
                .filter(value -> value.claimId().equals(claimId))
                .findFirst().orElse(null);
    }

    private ClaimAllocation allocationFor(UUID claimId) {
        if (currentReport == null) return null;
        return currentReport.allocations().stream()
                .filter(value -> value.claimId().equals(claimId))
                .findFirst().orElse(null);
    }

    private Map<PhysicalKey, Long> observedPhysicalStock(CustodyContract.Scope custodyScope) {
        Map<PhysicalKey, Long> held = new TreeMap<>(PHYSICAL_ORDER);
        for (LiveClaimObservation.ObservedStock stock : currentObservation.stock()) {
            if (stock.evidence() != LiveClaimObservation.Evidence.LIVE_OBSERVED
                    || currentObservation.contextState(stock.custody())
                    != LiveClaimObservation.ContextState.AVAILABLE) continue;
            if (custodyScope != null && stock.custody().scope() != custodyScope) continue;
            PhysicalKey key = new PhysicalKey(stock.custody(), stock.resource());
            held.merge(key, stock.units(),
                    (left, right) -> RecoverySchema.checkedAdd(left, right, "observed compatibility stock"));
        }
        return held;
    }

    private Map<PhysicalKey, Long> protectedPhysicalStock(
            String callerStepId,
            CustodyContract.Scope custodyScope
    ) {
        Map<PhysicalKey, Long> consumptive = new TreeMap<>(PHYSICAL_ORDER);
        Map<PhysicalKey, Long> retained = new TreeMap<>(PHYSICAL_ORDER);
        Map<PhysicalKey, long[]> reusableUsage = new TreeMap<>(PHYSICAL_ORDER);
        Map<PhysicalKey, Long> durabilityUsage = new TreeMap<>(PHYSICAL_ORDER);
        for (ClaimAllocation allocation : currentReport.allocations()) {
            DesiredClaim claim = claims.get(allocation.claimId());
            if (claim == null) continue;
            if (custodyScope != null && claim.custodyIdentity().scope() != custodyScope) continue;
            for (ClaimAllocation.ResourceAmount amount : allocation.resources()) {
                PhysicalKey key = new PhysicalKey(claim.custodyIdentity(), amount.resource());
                switch (claim.mode()) {
                    case CONSUME -> {
                        if (!claim.consumerStepId().equals(callerStepId)) {
                            consumptive.merge(key, amount.units(),
                                    (left, right) -> RecoverySchema.checkedAdd(
                                            left, right, "other consumer protection"));
                        }
                    }
                    case PRESENCE -> retained.merge(key, 1L, Math::max);
                    case TOOL_DURABILITY -> durabilityUsage.merge(
                            key, amount.units(),
                            (left, right) -> RecoverySchema.checkedAdd(
                                    left, right, "durability compatibility protection"));
                    case BORROW, CATALYST -> {
                        int first = claim.claim().custody().allowsSequentialSharing()
                                ? claim.lifetime().firstConsumerOrder() : 0;
                        int last = claim.claim().custody().allowsSequentialSharing()
                                ? claim.lifetime().lastConsumerOrder() : RecoverySchema.MAX_STEPS - 1;
                        long[] usage = reusableUsage.computeIfAbsent(
                                key, ignored -> new long[RecoverySchema.MAX_STEPS]);
                        for (int order = first; order <= last; order++) {
                            usage[order] = RecoverySchema.checkedAdd(
                                    usage[order], amount.units(), "reusable compatibility protection");
                            retained.merge(key, usage[order], Math::max);
                        }
                    }
                }
            }
        }
        Map<PhysicalKey, DurabilityCount> observedDurability = observedDurabilityStock(custodyScope);
        durabilityUsage.forEach((key, units) -> {
            DurabilityCount observed = observedDurability.get(key);
            if (observed == null || observed.durabilityUnits() == 0L) return;
            long perPhysicalUnit = observed.durabilityUnits() / observed.physicalUnits();
            retained.merge(key, ceilDivide(units, perPhysicalUnit), Math::max);
        });
        Map<PhysicalKey, Long> result = new TreeMap<>(PHYSICAL_ORDER);
        consumptive.forEach((key, units) -> result.put(key, units));
        retained.forEach((key, units) -> result.merge(key, units,
                (left, right) -> RecoverySchema.checkedAdd(left, right, "total compatibility protection")));
        return result;
    }

    private Map<PhysicalKey, DurabilityCount> observedDurabilityStock(CustodyContract.Scope custodyScope) {
        Map<PhysicalKey, DurabilityCount> result = new TreeMap<>(PHYSICAL_ORDER);
        for (LiveClaimObservation.ObservedStock stock : currentObservation.stock()) {
            if (stock.evidence() != LiveClaimObservation.Evidence.LIVE_OBSERVED
                    || currentObservation.contextState(stock.custody())
                    != LiveClaimObservation.ContextState.AVAILABLE) continue;
            if (custodyScope != null && stock.custody().scope() != custodyScope) continue;
            PhysicalKey key = new PhysicalKey(stock.custody(), stock.resource());
            DurabilityCount previous = result.getOrDefault(key, new DurabilityCount(0L, 0L));
            result.put(key, new DurabilityCount(
                    RecoverySchema.checkedAdd(
                            previous.physicalUnits(), stock.units(), "observed durability physical units"),
                    RecoverySchema.checkedAdd(
                            previous.durabilityUnits(), stock.durabilityUnits(), "observed durability units")));
        }
        return result;
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safePersistReportAsync(ReconciliationReport report) {
        try {
            return Objects.requireNonNull(mutationSink.persistReconciliation(report), "report write result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("report_write_rejected");
        }
    }

    private ClaimMutationSink.WriteResult safeCreateIntent(EffectIntent intent) {
        return awaitDetached(safeCreateIntentAsync(intent), "intent_create_pending");
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safeCreateIntentAsync(EffectIntent intent) {
        try {
            return Objects.requireNonNull(mutationSink.createIntent(intent), "intent create result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("intent_create_rejected");
        }
    }

    private ClaimMutationSink.WriteResult safeAdvanceIntent(EffectIntent expected, EffectIntent next) {
        return awaitDetached(safeAdvanceIntentAsync(expected, next), "intent_advance_pending");
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safeAdvanceIntentAsync(
            EffectIntent expected,
            EffectIntent next
    ) {
        try {
            return Objects.requireNonNull(
                    mutationSink.advanceIntent(expected, next), "intent advance result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("intent_advance_rejected");
        }
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safePrepareCreditAsync(
            CreditIntent prepared
    ) {
        try {
            return Objects.requireNonNull(
                    mutationSink.prepareCreditIntent(prepared), "credit prepare result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("credit_prepare_rejected");
        }
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safeAdvanceCreditAsync(
            CreditIntent expected,
            CreditIntent next
    ) {
        try {
            return Objects.requireNonNull(
                    mutationSink.advanceCreditIntent(expected, next), "credit advance result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("credit_advance_rejected");
        }
    }

    private ClaimMutationSink.WriteResult safeReplaceClaim(DesiredClaim expected, DesiredClaim next) {
        return awaitDetached(safeReplaceClaimAsync(expected, next), "claim_replace_pending");
    }

    private CompletionStage<ClaimMutationSink.WriteResult> safeReplaceClaimAsync(
            DesiredClaim expected,
            DesiredClaim next
    ) {
        try {
            return Objects.requireNonNull(
                    mutationSink.replaceClaim(expected, next), "claim replace result");
        } catch (RuntimeException ignored) {
            return rejectedWrite("claim_replace_rejected");
        }
    }

    private static CompletionStage<ClaimMutationSink.WriteResult> rejectedWrite(String reasonToken) {
        return CompletableFuture.completedFuture(new ClaimMutationSink.WriteResult(
                ClaimMutationSink.WriteStatus.REJECTED, reasonToken));
    }

    private ClaimMutationSink.WriteResult awaitDetached(
            CompletionStage<ClaimMutationSink.WriteResult> stage,
            String pendingReason
    ) {
        if (!mutationSink.detachedSynchronousFixture()) {
            throw new IllegalStateException("synchronous claim persistence is test-fixture-only");
        }
        WritePoll poll = pollWrite(stage, pendingReason);
        if (poll.pending()) {
            throw new IllegalStateException("detached claim fixture returned an incomplete write");
        }
        return poll.result();
    }

    private static WritePoll pollWrite(
            CompletionStage<ClaimMutationSink.WriteResult> stage,
            String rejectedReason
    ) {
        Objects.requireNonNull(stage, "write stage");
        var future = stage.toCompletableFuture();
        if (!future.isDone()) return WritePoll.pendingWrite();
        try {
            ClaimMutationSink.WriteResult result = future.getNow(null);
            if (result == null) {
                result = new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.REJECTED, rejectedReason);
            }
            return WritePoll.complete(result);
        } catch (RuntimeException rejected) {
            return WritePoll.complete(new ClaimMutationSink.WriteResult(
                    ClaimMutationSink.WriteStatus.REJECTED, rejectedReason));
        }
    }

    private static Map<UUID, DesiredClaim> normalizedClaims(List<DesiredClaim> desiredClaims) {
        Objects.requireNonNull(desiredClaims, "desiredClaims");
        if (desiredClaims.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("desired claim count out of bounds");
        }
        List<DesiredClaim> sorted = new ArrayList<>(desiredClaims);
        sorted.forEach(value -> Objects.requireNonNull(value, "desired claim"));
        sorted.sort(Comparator.comparing(value -> value.claimId().toString()));
        Map<UUID, DesiredClaim> result = new LinkedHashMap<>();
        for (DesiredClaim claim : sorted) {
            if (result.putIfAbsent(claim.claimId(), claim) != null) {
                throw new IllegalArgumentException("duplicate desired claim id");
            }
        }
        return result;
    }

    private void hydrateDebitIntents(List<EffectIntent> persisted) {
        Objects.requireNonNull(persisted, "persistedDebitIntents");
        if (persisted.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("persisted debit intent count out of bounds");
        }
        for (EffectIntent intent : persisted) {
            Objects.requireNonNull(intent, "persisted debit intent");
            if (!intent.operationId().equals(operationId())) {
                throw new IllegalArgumentException("persisted debit intent operation mismatch");
            }
            if (!claims.containsKey(intent.claimId())) {
                throw new IllegalArgumentException("persisted debit intent claim missing");
            }
            if (intents.putIfAbsent(intent.intentId(), intent) != null) {
                throw new IllegalArgumentException("duplicate persisted debit intent id");
            }
        }
    }

    private void hydrateCreditIntents(List<CreditIntent> persisted) {
        Objects.requireNonNull(persisted, "persistedCreditIntents");
        if (persisted.size() > RecoverySchema.MAX_RECEIPTS) {
            throw new IllegalArgumentException("persisted credit intent count out of bounds");
        }
        for (CreditIntent intent : persisted) {
            Objects.requireNonNull(intent, "persisted credit intent");
            if (!intent.operationId().equals(operationId())) {
                throw new IllegalArgumentException("persisted credit intent operation mismatch");
            }
            if (creditIntents.putIfAbsent(intent.intentId(), intent) != null) {
                throw new IllegalArgumentException("duplicate persisted credit intent id");
            }
        }
    }

    private static Map<UUID, Long> normalizedPendingCapacity(
            Map<UUID, DesiredClaim> claims,
            Map<UUID, Long> capacity
    ) {
        Objects.requireNonNull(capacity, "pendingProductionCapacity");
        Map<UUID, Long> result = new HashMap<>();
        for (Map.Entry<UUID, Long> entry : capacity.entrySet()) {
            UUID claimId = RecoveryIds.require(entry.getKey(), "pending production claim id");
            DesiredClaim claim = claims.get(claimId);
            if (claim == null) throw new IllegalArgumentException("pending production claim missing");
            long units = Objects.requireNonNull(entry.getValue(), "pending production units");
            if (units < 0L || units > claim.claim().requiredUnits()) {
                throw new IllegalArgumentException("pending production capacity out of bounds");
            }
            if (units > 0L) result.put(claimId, units);
        }
        return Map.copyOf(result);
    }

    private static long sumAmounts(List<ClaimAllocation.ResourceAmount> amounts, String field) {
        long total = 0L;
        for (ClaimAllocation.ResourceAmount amount : amounts) {
            total = RecoverySchema.checkedAdd(total, amount.units(), field);
        }
        return total;
    }

    private static long ceilDivide(long numerator, long denominator) {
        if (numerator < 0L || denominator <= 0L) {
            throw new IllegalArgumentException("ceil division requires non-negative/positive operands");
        }
        return numerator == 0L ? 0L : 1L + (numerator - 1L) / denominator;
    }

    private static DebitResult debit(
            DebitResult.Status status,
            long requested,
            long applied,
            String reason,
            EffectIntent intent,
            ReconciliationReport report
    ) {
        return new DebitResult(status, requested, applied, reason, intent, report);
    }

    public enum OpenStatus {
        OPENED,
        MODE_CONFLICT,
        AUTHORITY_CONFLICT,
        EPOCH_EXHAUSTED
    }

    public record OpenResult(
            OpenStatus status,
            ClaimBackedReservationService service,
            ClaimAuthorityRegistry.AuthorityLease lease
    ) {
        public OpenResult {
            Objects.requireNonNull(status, "status");
            if ((status == OpenStatus.OPENED) != (service != null)) {
                throw new IllegalArgumentException("open result/service mismatch");
            }
        }
    }

    public enum RecountStatus {
        FRESH,
        AUTHORITY_LOST,
        OBSERVER_REJECTED,
        STALE_EPOCH,
        STALE_DIGEST,
        INVALID_OBSERVATION,
        PERSIST_PENDING,
        PERSIST_REJECTED
    }

    public record RecountResult(RecountStatus status, ReconciliationReport report, String reasonToken) {
        public RecountResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "recount reason");
            if ((status == RecountStatus.FRESH) != (report != null)) {
                throw new IllegalArgumentException("recount result/report mismatch");
            }
        }
    }

    public enum LegacyMutationStatus {
        INVALID_MODE,
        IGNORED_DURABLE_AUTHORITY
    }

    public record LegacyMutationResult(LegacyMutationStatus status, long affectedUnits, String reasonToken) {
        public LegacyMutationResult {
            Objects.requireNonNull(status, "status");
            RecoverySchema.requireUnits(affectedUnits, "legacy affected units");
            reasonToken = RecoverySchema.requireToken(reasonToken, "legacy mutation reason");
            if (affectedUnits != 0L) {
                throw new IllegalArgumentException("durable authority cannot mutate a legacy aggregate");
            }
        }
    }

    public enum EpochInvalidationStatus {
        INVALIDATED,
        EPOCH_EXHAUSTED
    }

    public record EpochInvalidationResult(
            EpochInvalidationStatus status,
            long currentEpoch,
            String reasonToken
    ) {
        public EpochInvalidationResult {
            Objects.requireNonNull(status, "status");
            if (currentEpoch < 0L) throw new IllegalArgumentException("epoch must be non-negative");
            reasonToken = RecoverySchema.requireToken(reasonToken, "epoch invalidation reason");
        }
    }

    public enum TerminalReleaseStatus {
        RELEASED,
        PENDING_INTENT,
        PERSIST_PENDING,
        PERSIST_REJECTED,
        AUTHORITY_LOST
    }

    public record TerminalReleaseResult(TerminalReleaseStatus status, String reasonToken) {
        public TerminalReleaseResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "terminal release reason");
        }
    }

    public record StepActivationCandidate(
            UUID operationId,
            String stepId,
            UUID attemptId,
            List<DesiredClaim> expectedClaims,
            List<DesiredClaim> nextClaims,
            Map<UUID, Long> pendingProductionCapacity
    ) {
        public StepActivationCandidate {
            operationId = RecoveryIds.require(operationId, "operationId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            expectedClaims = List.copyOf(Objects.requireNonNull(expectedClaims, "expectedClaims"));
            nextClaims = List.copyOf(Objects.requireNonNull(nextClaims, "nextClaims"));
            pendingProductionCapacity = Map.copyOf(Objects.requireNonNull(
                    pendingProductionCapacity, "pendingProductionCapacity"));
            if (expectedClaims.size() != nextClaims.size()) {
                throw new IllegalArgumentException("step activation cannot add or remove claims");
            }
            for (int index = 0; index < expectedClaims.size(); index++) {
                if (!expectedClaims.get(index).claimId().equals(nextClaims.get(index).claimId())) {
                    throw new IllegalArgumentException("step activation claim identity/order changed");
                }
            }
        }
    }

    private record PhysicalKey(CustodyIdentity custody, ResourceKey resource) {}

    private record DurabilityCount(long physicalUnits, long durabilityUnits) {}

    private record PendingRecount(
            LiveClaimObservation observation,
            ReconciliationReport report,
            CompletionStage<ClaimMutationSink.WriteResult> write
    ) {}

    private record PendingTerminalRelease(
            List<DesiredClaim> expected,
            List<DesiredClaim> released,
            CompletionStage<ClaimMutationSink.WriteResult> write
    ) {}

    private record WritePoll(boolean pending, ClaimMutationSink.WriteResult result) {
        private static WritePoll pendingWrite() {
            return new WritePoll(true, null);
        }

        private static WritePoll complete(ClaimMutationSink.WriteResult result) {
            return new WritePoll(false, Objects.requireNonNull(result, "write result"));
        }
    }

    private static final Comparator<PhysicalKey> PHYSICAL_ORDER = Comparator
            .comparing(PhysicalKey::resource)
            .thenComparing(PhysicalKey::custody);
}
