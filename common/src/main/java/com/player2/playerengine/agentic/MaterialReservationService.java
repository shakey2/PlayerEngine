package com.player2.playerengine.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.Availability;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimDeficit;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftLiveCustodyObserver;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.world.item.Item;

/**
 * Chain-scoped material reservation facade.
 *
 * <p>The default mode is the original, non-persisted aggregate ledger. A durable operation promotes
 * that same facade instance in place so references already handed to material consumers cannot retain
 * a second legacy authority. All access remains server-thread only.
 */
public final class MaterialReservationService {

    private final Map<Item, Integer> reserved = new HashMap<>();
    private final MinecraftResourceKeyAdapter resourceKeys;
    private Mode mode = Mode.LEGACY_AGGREGATE;
    private ClaimBackedReservationService durableAuthority;
    private UUID durableOperationId;
    private String currentStepId;
    private UUID currentAttemptId;
    /** Per-output allocation cursor; durable max-ordinal hydration belongs to the B2 CAS owner. */
    private long nextWithdrawalOrdinal;
    private CreditContext currentCreditContext;
    private ReadResult lastRead;
    private ClaimBackedReservationService.LegacyMutationResult lastRejectedLegacyMutation;
    /**
     * In-process recovery guard for the currently authenticated exact-key debit. The durable
     * authority remains the source of truth; this map only prevents a caller retrying the same
     * live attempt from manufacturing another operation before the persisted intent is reloaded.
     */
    private final Map<ExactDebitKey, ExactDebitRecord> exactDebitOperations = new HashMap<>();
    private final Map<ExactDebitKey, PreparedDebitRecord> preparedExactDebitOperations = new HashMap<>();
    private final Map<ReconciliationKey, DebitReconciliationStartResult> exactDebitReconciliations = new HashMap<>();

    public MaterialReservationService() {
        this(new MinecraftResourceKeyAdapter());
    }

    MaterialReservationService(MinecraftResourceKeyAdapter resourceKeys) {
        this.resourceKeys = Objects.requireNonNull(resourceKeys, "resourceKeys");
    }

    /**
     * Promotes this facade to the sole durable authority for {@code operationId}.
     *
     * <p>Promotion is legal only before the legacy aggregate contains a reservation. Re-selecting the
     * same already-open service is idempotent; every other selection is rejected.
     */
    public void installDurableAuthority(
            UUID operationId,
            ClaimBackedReservationService authority
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(authority, "authority");
        if (!operationId.equals(authority.operationId())) {
            throw new IllegalArgumentException("durable reservation operation mismatch");
        }
        if (mode == Mode.DURABLE_CLAIMS) {
            if (durableAuthority != authority || !durableOperationId.equals(operationId)) {
                throw new IllegalStateException("a different durable reservation authority is already selected");
            }
            return;
        }
        if (!reserved.isEmpty()) {
            throw new IllegalStateException("cannot promote a non-empty legacy reservation aggregate");
        }
        reserved.clear();
        durableAuthority = authority;
        durableOperationId = operationId;
        exactDebitOperations.clear();
        preparedExactDebitOperations.clear();
        exactDebitReconciliations.clear();
        mode = Mode.DURABLE_CLAIMS;
    }

    /** Selects the only step/attempt permitted to consume from the durable authority. */
    public void enterDurableStep(UUID operationId, String stepId, UUID attemptId) {
        requireDurableOperation(operationId);
        currentStepId = Objects.requireNonNull(stepId, "stepId");
        currentAttemptId = Objects.requireNonNull(attemptId, "attemptId");
        durableAuthority.enterConsumer(currentStepId, currentAttemptId);
        currentCreditContext = null;
        nextWithdrawalOrdinal = 0L;
        exactDebitOperations.clear();
        preparedExactDebitOperations.clear();
        exactDebitReconciliations.clear();
    }

    public void leaveDurableStep(UUID operationId, String stepId, UUID attemptId) {
        requireDurableOperation(operationId);
        if (!Objects.equals(currentStepId, stepId) || !Objects.equals(currentAttemptId, attemptId)) {
            throw new IllegalStateException("durable reservation step/attempt mismatch");
        }
        durableAuthority.leaveConsumer(stepId, attemptId);
        currentStepId = null;
        currentAttemptId = null;
        currentCreditContext = null;
        nextWithdrawalOrdinal = 0L;
        exactDebitOperations.clear();
        preparedExactDebitOperations.clear();
        exactDebitReconciliations.clear();
    }

    public Mode mode() {
        return mode;
    }

    public Optional<UUID> durableOperationId() {
        return Optional.ofNullable(durableOperationId);
    }

    public Optional<CurrentStep> currentDurableStep() {
        return currentStepId == null ? Optional.empty()
                : Optional.of(new CurrentStep(currentStepId, currentAttemptId));
    }

    /** Exact persisted debit lineage for one ticket-authenticated schematic child attempt. */
    public Optional<EffectIntent> currentExactDebitIntent(
            ResourceKey exactKey,
            UUID childAttemptId) {
        Objects.requireNonNull(exactKey, "exactKey");
        Objects.requireNonNull(childAttemptId, "childAttemptId");
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null || currentStepId == null) {
            return Optional.empty();
        }
        return durableAuthority.exactDebitIntent(currentStepId, childAttemptId, exactKey);
    }

    public Optional<EffectIntent> currentDebitIntent(UUID childAttemptId) {
        Objects.requireNonNull(childAttemptId, "childAttemptId");
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null || currentStepId == null) {
            return Optional.empty();
        }
        return durableAuthority.debitIntentForAttempt(currentStepId, childAttemptId);
    }

    /**
     * Bounded authoritative claim view for live checkpoint capture. Only claims owned by the
     * selected step and accepting {@code item} are exposed; legacy mode has no durable claim state.
     */
    public List<DesiredClaim> currentDesiredClaims(Item item) {
        Objects.requireNonNull(item, "item");
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null || currentStepId == null) {
            return List.of();
        }
        var selector = resourceKeys.selector(item);
        return durableAuthority.desiredClaims().stream()
                .filter(claim -> claim.consumerStepId().equals(currentStepId))
                .filter(claim -> claim.claim().selector().accepts(selector.key()))
                .toList();
    }

    /** Binds stable ticket-owned credit identity for the selected step/attempt. */
    public void bindCurrentCreditContext(
            UUID executionId,
            UUID outputEffectId,
            UUID receiptId,
            RecoveryFaultInjector faults
    ) {
        if (mode != Mode.DURABLE_CLAIMS || currentStepId == null || currentAttemptId == null) {
            throw new IllegalStateException("durable credit context requires a selected step");
        }
        currentCreditContext = new CreditContext(
                Objects.requireNonNull(executionId, "executionId"),
                Objects.requireNonNull(outputEffectId, "outputEffectId"),
                Objects.requireNonNull(receiptId, "receiptId"),
                Objects.requireNonNull(faults, "faults"));
        nextWithdrawalOrdinal = 0L;
    }

    /** Captures a fresh bounded owner-inventory digest on the server thread. */
    public Optional<OwnerInventoryEvidence> captureOwnerInventoryEvidence(
            PlayerEngineController controller,
            Item item
    ) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(item, "item");
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null) return Optional.empty();
        try {
            MinecraftLiveCustodyObserver observer = new MinecraftLiveCustodyObserver(
                    controller, resourceKeys);
            CustodyIdentity target = observer.ownerInventoryIdentity();
            LiveClaimObservation observation = observer.observe(
                    new LiveCustodyObserver.ObservationRequest(
                            durableOperationId, durableAuthority.allocationEpoch(), List.of(target)));
            return Optional.of(new OwnerInventoryEvidence(
                    target,
                    controller.getItemStorage().getItemCountInventoryOnly(item),
                    InventoryDigest.fresh(observation)));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    public CreditStartResult beginCurrentCredit(
            Item item,
            long units,
            CustodyIdentity sourceFurnaceCustody,
            String sourceDimensionId,
            long sourceBlockPosition,
            long preCreditSourceItemCount,
            long preCreditOutputCount,
            OwnerInventoryEvidence target,
            ClaimBackedReservationService.CreditMutationPort mutation
    ) {
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null
                || currentStepId == null || currentAttemptId == null) {
            return CreditStartResult.rejected("durable_credit_step_unavailable");
        }
        CreditContext context = currentCreditContext;
        if (context == null) {
            return CreditStartResult.rejected("durable_credit_context_unbound");
        }
        long withdrawalOrdinal;
        try {
            withdrawalOrdinal = durableAuthority.nextWithdrawalOrdinal(
                    currentAttemptId, context.outputEffectId(), context.receiptId());
        } catch (RuntimeException unavailable) {
            return CreditStartResult.rejected("durable_credit_withdrawal_ordinal_unavailable");
        }
        UUID intentId = ClaimBackedReservationService.deriveWithdrawalId(
                context.receiptId(), currentAttemptId, withdrawalOrdinal, "intent");
        UUID receiptId = ClaimBackedReservationService.deriveWithdrawalId(
                context.receiptId(), currentAttemptId, withdrawalOrdinal, "receipt");
        CreditIntent prepared;
        try {
            prepared = CreditIntent.prepared(
                    intentId,
                    durableOperationId,
                    context.executionId(),
                    currentStepId,
                    currentAttemptId,
                    context.outputEffectId(),
                    receiptId,
                    withdrawalOrdinal,
                    FurnaceExperienceSettlementReceipt.armed(),
                    resourceKeys.key(item),
                    units,
                    sourceFurnaceCustody,
                    sourceDimensionId,
                    sourceBlockPosition,
                    target.custody(),
                    preCreditSourceItemCount,
                    preCreditOutputCount,
                    target.itemCount(),
                    target.digest());
        } catch (RuntimeException invalid) {
            return CreditStartResult.rejected("durable_credit_evidence_invalid");
        }
        ClaimBackedReservationService.CreditOperation operation = durableAuthority.beginCredit(
                prepared, mutation, context.faults());
        nextWithdrawalOrdinal = Math.max(nextWithdrawalOrdinal, withdrawalOrdinal + 1L);
        return CreditStartResult.started(operation);
    }

    /**
     * Restarts a ticket-owned credit without repeating PREPARED persistence or physical insertion.
     * Live evidence selects either the already-prepared mutation path or receipt reconciliation.
     */
    public CreditStartResult resumeCurrentCredit(
            CreditIntent persisted,
            ClaimBackedReservationService.CreditMutationPort mutation,
            ClaimBackedReservationService.CreditIntentReconciler reconciler
    ) {
        Objects.requireNonNull(persisted, "persisted");
        Objects.requireNonNull(mutation, "mutation");
        Objects.requireNonNull(reconciler, "reconciler");
        if (mode != Mode.DURABLE_CLAIMS || durableAuthority == null
                || currentStepId == null || currentAttemptId == null) {
            return CreditStartResult.rejected("durable_credit_step_unavailable");
        }
        CreditContext context = currentCreditContext;
        if (context == null) {
            return CreditStartResult.rejected("durable_credit_context_unbound");
        }
        UUID expectedIntentId = ClaimBackedReservationService.deriveWithdrawalId(
                context.receiptId(), currentAttemptId, persisted.withdrawalOrdinal(), "intent");
        UUID expectedReceiptId = ClaimBackedReservationService.deriveWithdrawalId(
                context.receiptId(), currentAttemptId, persisted.withdrawalOrdinal(), "receipt");
        boolean derivedIdentityMatches = persisted.intentId().equals(expectedIntentId)
                && persisted.receiptId().equals(expectedReceiptId);
        boolean legacyIdentityMatches = persisted.withdrawalOrdinal() == 0L
                && persisted.receiptId().equals(context.receiptId());
        boolean identityMatches = persisted.operationId().equals(durableOperationId)
                && persisted.executionId().equals(context.executionId())
                && persisted.stepId().equals(currentStepId)
                && persisted.attemptId().equals(currentAttemptId)
                && persisted.outputEffectId().equals(context.outputEffectId())
                && (derivedIdentityMatches || legacyIdentityMatches);
        if (!identityMatches) {
            return CreditStartResult.rejected("durable_credit_identity_mismatch");
        }
        if (persisted.state() == CreditIntent.State.APPLIED
                || persisted.state() == CreditIntent.State.RECONCILED) {
            return CreditStartResult.started(durableAuthority.beginReconcileCredit(
                    persisted, reconciler, context.faults()));
        }
        if (persisted.state() != CreditIntent.State.PREPARED) {
            return CreditStartResult.rejected("durable_credit_state_invalid");
        }
        ClaimBackedReservationService.CreditMutationResult decision;
        try {
            decision = Objects.requireNonNull(
                    reconciler.reconcile(persisted), "credit reconciliation decision");
        } catch (RuntimeException unavailable) {
            return CreditStartResult.rejected("durable_credit_reconciliation_failed");
        }
        if (decision.status() == ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED) {
            return CreditStartResult.started(durableAuthority.resumePreparedCredit(
                    persisted, mutation, context.faults()));
        }
        return CreditStartResult.started(durableAuthority.beginReconcileCredit(
                persisted, ignored -> decision, context.faults()));
    }

    public Optional<ReadResult> lastRead() {
        return Optional.ofNullable(lastRead);
    }

    public Optional<ClaimBackedReservationService.LegacyMutationResult> lastRejectedLegacyMutation() {
        return Optional.ofNullable(lastRejectedLegacyMutation);
    }

    /** BROAD free (held including tracked container stock) minus the selected authority's protection. */
    public int free(PlayerEngineController controller, Item item) {
        int held = mode == Mode.LEGACY_AGGREGATE
                ? controller.getItemStorage().getItemCount(item) : 0;
        return freeWithHeld(item, ReadScope.BROAD, held);
    }

    /** INVENTORY-ONLY free (carried inventory, excluding tracked containers). */
    public int freeInventoryOnly(PlayerEngineController controller, Item item) {
        int held = mode == Mode.LEGACY_AGGREGATE
                ? controller.getItemStorage().getItemCountInventoryOnly(item) : 0;
        return freeWithHeld(item, ReadScope.INVENTORY_ONLY, held);
    }

    /** Typed durable/legacy compatibility read for callers that can propagate a deficit explicitly. */
    public ReadResult read(PlayerEngineController controller, Item item, ReadScope scope) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(scope, "scope");
        int held = mode == Mode.LEGACY_AGGREGATE
                ? scope == ReadScope.BROAD
                        ? controller.getItemStorage().getItemCount(item)
                        : controller.getItemStorage().getItemCountInventoryOnly(item)
                : 0;
        return readWithHeld(item, scope, held);
    }

    /** Package-private count seam keeps compatibility coverage independent of a live controller. */
    int freeWithHeld(Item item, ReadScope scope, int held) {
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(scope, "scope");
        if (mode == Mode.LEGACY_AGGREGATE) return freeAgainst(held, item);
        return durableRead(item, scope == ReadScope.BROAD ? null : CustodyContract.Scope.OWNER_INVENTORY)
                .freeUnits();
    }

    /**
     * Reads inventory-only authority against a trusted caller's direct, current main/offhand count.
     * Mutation callbacks must not use a per-tick tracker count. Durable mode retains its own recount.
     */
    public ReadResult readInventoryWithLiveHeld(Item item, int held) {
        if (held < 0) throw new IllegalArgumentException("negative live inventory count");
        return readWithHeld(item, ReadScope.INVENTORY_ONLY, held);
    }

    /** Package-private count seam keeps typed compatibility coverage independent of a live controller. */
    ReadResult readWithHeld(Item item, ReadScope scope, int held) {
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(scope, "scope");
        if (mode == Mode.LEGACY_AGGREGATE) {
            lastRead = new ReadResult(ReadStatus.LEGACY_AVAILABLE, freeAgainst(held, item), -1L,
                    "legacy_available", List.of());
            return lastRead;
        }
        return durableRead(item, scope == ReadScope.BROAD ? null : CustodyContract.Scope.OWNER_INVENTORY);
    }

    /** Availability belonging to the current step's unique DUE consumptive claim for this item. */
    public ReadResult readCurrentConsumptiveClaim(Item item) {
        Objects.requireNonNull(item, "item");
        return readCurrentConsumptiveClaim(resourceKeys.key(item));
    }

    /** Availability for one exact item identity, including bounded tag/component residue. */
    public ReadResult readCurrentConsumptiveClaim(ResourceKey exactKey) {
        Objects.requireNonNull(exactKey, "exactKey");
        if (mode != Mode.DURABLE_CLAIMS || currentStepId == null) {
            return new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, -1L,
                    "durable_current_claim_unavailable", List.of());
        }
        ResourceSelector.Exact selector = new ResourceSelector.Exact(exactKey);
        List<DesiredClaim> matching = durableAuthority.desiredClaims().stream()
                .filter(claim -> claim.consumerStepId().equals(currentStepId))
                .filter(claim -> claim.mode() == DesiredClaim.Mode.CONSUME)
                .filter(claim -> claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE)
                .filter(claim -> claim.claim().selector().accepts(selector.key()))
                .toList();
        if (matching.size() != 1) {
            return new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0,
                    durableAuthority.allocationEpoch(), "durable_current_claim_not_unique", List.of());
        }
        ClaimBackedReservationService.RecountResult recount = durableAuthority.recount();
        if (recount.status() == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING) {
            return new ReadResult(ReadStatus.DURABLE_PENDING, 0, durableAuthority.allocationEpoch(),
                    recount.reasonToken(), List.of());
        }
        if (recount.status() != ClaimBackedReservationService.RecountStatus.FRESH) {
            return new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, durableAuthority.allocationEpoch(),
                    recount.reasonToken(), List.of());
        }
        Availability availability = durableAuthority.availableTo(
                matching.get(0).claimId(), selector);
        if (availability.status() != Availability.Status.AVAILABLE) {
            return new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, availability.observationEpoch(),
                    availability.reasonToken(), List.of());
        }
        int units = availability.units() > Integer.MAX_VALUE
                ? Integer.MAX_VALUE : (int) availability.units();
        return new ReadResult(ReadStatus.DURABLE_AVAILABLE, units, availability.observationEpoch(),
                "durable_current_claim_available", List.of());
    }

    private int freeAgainst(int held, Item item) {
        int r = Math.min(reserved.getOrDefault(item, 0), held);
        return Math.max(0, held - r);
    }

    /** Reserve against BROAD free. The original behavior is unchanged outside a durable operation. */
    public int reserve(PlayerEngineController controller, Item item, int amount) {
        int held = mode == Mode.LEGACY_AGGREGATE
                ? controller.getItemStorage().getItemCount(item) : 0;
        return reserveWithHeld(item, amount, held);
    }

    /** Package-private count seam keeps legacy mutation coverage independent of a live controller. */
    int reserveWithHeld(Item item, int amount, int held) {
        Objects.requireNonNull(item, "item");
        if (mode == Mode.DURABLE_CLAIMS) {
            lastRejectedLegacyMutation = new ClaimBackedReservationService.LegacyMutationResult(
                    ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE,
                    0L,
                    "legacy_reserve_in_durable_mode");
            return 0;
        }
        int grant = Math.min(Math.max(0, amount), freeAgainst(held, item));
        if (grant > 0) {
            reserved.merge(item, grant, Integer::sum);
        }
        return grant;
    }

    /** Release on consume/abort. The original behavior is unchanged outside a durable operation. */
    public void release(Item item, int amount) {
        if (mode == Mode.DURABLE_CLAIMS) {
            lastRejectedLegacyMutation = new ClaimBackedReservationService.LegacyMutationResult(
                    ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE,
                    0L,
                    "legacy_release_in_durable_mode");
            return;
        }
        if (amount <= 0) {
            return;
        }
        reserved.computeIfPresent(item, (k, v) -> Math.max(0, v - amount));
    }

    /** Drop all legacy reservations. Durable release is operation lifecycle and lives on execution memory. */
    public void clear() {
        if (mode == Mode.LEGACY_AGGREGATE) {
            reserved.clear();
            return;
        }
        lastRejectedLegacyMutation = new ClaimBackedReservationService.LegacyMutationResult(
                ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE,
                0L,
                "legacy_clear_in_durable_mode");
    }

    public boolean hasLegacyReservations() {
        return mode == Mode.LEGACY_AGGREGATE && !reserved.isEmpty();
    }

    ClaimBackedReservationService.TerminalReleaseResult releaseDurableTerminal(UUID operationId) {
        requireDurableOperation(operationId);
        return durableAuthority.releaseTerminal();
    }

    void detachReleasedDurableAuthority(UUID operationId) {
        requireDurableOperation(operationId);
        durableAuthority = null;
        durableOperationId = null;
        currentStepId = null;
        currentAttemptId = null;
        currentCreditContext = null;
        lastRead = null;
        lastRejectedLegacyMutation = null;
        reserved.clear();
        exactDebitOperations.clear();
        preparedExactDebitOperations.clear();
        exactDebitReconciliations.clear();
        mode = Mode.LEGACY_AGGREGATE;
    }

    /** Starts the unique current step's consumptive claim debit without blocking the server thread. */
    public DebitStartResult beginCurrentDebit(Item item, int amount) {
        return beginCurrentDebit(item, amount, null);
    }

    public DebitStartResult beginCurrentDebit(
            Item item,
            int amount,
            com.player2.playerengine.agentic.resume.DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(item, "item");
        if (mode != Mode.DURABLE_CLAIMS) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return DebitStartResult.rejected(DebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (amount <= 0) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        var selector = resourceKeys.selector(item);
        List<DesiredClaim> matching = durableAuthority.desiredClaims().stream()
                .filter(claim -> claim.consumerStepId().equals(currentStepId))
                .filter(claim -> claim.mode() == DesiredClaim.Mode.CONSUME)
                .filter(claim -> claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE)
                .filter(claim -> claim.claim().selector().accepts(selector.key()))
                .filter(claim -> claim.outstandingUnits() >= amount)
                .toList();
        if (matching.size() != 1) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "current_input_claim_not_unique");
        }
        DesiredClaim claim = matching.get(0);
        return DebitStartResult.started(
                claim.claimId(),
                operationMutationPort == null
                        ? durableAuthority.beginConsumeAgainstClaim(
                        durableOperationId, currentStepId, currentAttemptId, claim.claimId(), amount)
                        : durableAuthority.beginConsumeAgainstClaim(
                        durableOperationId, currentStepId, currentAttemptId, claim.claimId(), amount,
                operationMutationPort));
    }

    /**
     * Starts a debit for one exact resource identity. Unlike the legacy item overload, this path
     * refuses a tag/finite selector that merely accepts the key: the prepared command and the live
     * mutation must remain bound to the same {@link ResourceKey}.
     */
    public DebitStartResult beginCurrentDebit(ResourceKey exactKey, int amount) {
        return beginCurrentDebit(exactKey, amount, null);
    }

    public DebitStartResult beginCurrentDebit(
            ResourceKey exactKey,
            int amount,
            com.player2.playerengine.agentic.resume.DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(exactKey, "exactKey");
        DebitStartResult context = validateDebitContext(amount);
        if (context != null) return context;

        ExactDebitKey operationKey = new ExactDebitKey(currentStepId, currentAttemptId, exactKey);
        ExactDebitRecord existing = exactDebitOperations.get(operationKey);
        if (existing != null) {
            if (existing.amount() != amount) {
                return DebitStartResult.rejected(
                        DebitStartStatus.CLAIM_NOT_UNIQUE, "exact_debit_attempt_amount_mismatch");
            }
            return existing.result();
        }

        List<DesiredClaim> matching = exactClaims(exactKey, amount);
        if (matching.size() != 1) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "current_exact_input_claim_not_unique");
        }
        DesiredClaim claim = matching.get(0);
        ClaimBackedReservationService.DebitOperation operation = operationMutationPort == null
                ? durableAuthority.beginConsumeAgainstClaim(
                durableOperationId, currentStepId, currentAttemptId, claim.claimId(), amount)
                : durableAuthority.beginConsumeAgainstClaim(
                durableOperationId, currentStepId, currentAttemptId, claim.claimId(), amount,
                operationMutationPort);
        DebitStartResult started = DebitStartResult.started(claim.claimId(), operation);
        exactDebitOperations.put(operationKey, new ExactDebitRecord(claim.claimId(), amount, started));
        return started;
    }

    /**
     * Prepares one exact debit under the active contract step and an explicit authenticated child
     * attempt. The returned operation persists PREPARED and stops before the external Place task's
     * physical mutation.
     */
    public PreparedDebitStartResult prepareCurrentDebit(
            ResourceKey exactKey,
            int amount,
            UUID childAttemptId,
            com.player2.playerengine.agentic.resume.DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(exactKey, "exactKey");
        Objects.requireNonNull(childAttemptId, "childAttemptId");
        Objects.requireNonNull(operationMutationPort, "operationMutationPort");
        PreparedDebitStartResult context = validatePreparedDebitContext(amount, childAttemptId);
        if (context != null) return context;
        ExactDebitKey operationKey = new ExactDebitKey(currentStepId, childAttemptId, exactKey);
        PreparedDebitRecord existing = preparedExactDebitOperations.get(operationKey);
        if (existing != null) {
            if (existing.amount() != amount) {
                return PreparedDebitStartResult.rejected(
                        PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "prepared_debit_attempt_amount_mismatch");
            }
            return existing.result();
        }
        List<DesiredClaim> matching = exactClaims(exactKey, amount);
        if (matching.size() != 1) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "current_exact_input_claim_not_unique");
        }
        DesiredClaim claim = matching.get(0);
        ClaimBackedReservationService.PreparedDebitOperation operation =
                durableAuthority.beginPreparedExactConsumeAgainstClaim(
                        durableOperationId, currentStepId, childAttemptId, claim.claimId(),
                        exactKey, amount, operationMutationPort);
        PreparedDebitStartResult started = PreparedDebitStartResult.started(claim.claimId(), operation);
        preparedExactDebitOperations.put(operationKey,
                new PreparedDebitRecord(claim.claimId(), amount, started));
        return started;
    }

    /** Reattaches a ticket-decoded PREPARED exact debit without creating or mutating anything. */
    public PreparedDebitStartResult resumePreparedCurrentDebit(
            ResourceKey exactKey,
            UUID childAttemptId,
            EffectIntent persisted
    ) {
        Objects.requireNonNull(exactKey, "exactKey");
        Objects.requireNonNull(childAttemptId, "childAttemptId");
        Objects.requireNonNull(persisted, "persisted prepared debit");
        if (mode != Mode.DURABLE_CLAIMS) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (!childAttemptId.equals(currentAttemptId)) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CHILD_ATTEMPT_MISMATCH, "child_attempt_not_authenticated");
        }
        if (persisted.state() != EffectIntent.State.PREPARED
                || !persisted.operationId().equals(durableOperationId)
                || !persisted.stepId().equals(currentStepId)
                || !persisted.attemptId().equals(childAttemptId)
                || !persistedHasExactKey(persisted, exactKey)) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_prepared_debit_mismatch");
        }
        final int amount;
        try {
            amount = Math.toIntExact(persisted.requestedUnits());
        } catch (ArithmeticException invalidAmount) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        if (amount <= 0) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        ExactDebitKey operationKey = new ExactDebitKey(currentStepId, childAttemptId, exactKey);
        PreparedDebitRecord existing = preparedExactDebitOperations.get(operationKey);
        if (existing != null) {
            if (existing.amount() != amount || !existing.claimId().equals(persisted.claimId())) {
                return PreparedDebitStartResult.rejected(
                        PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "prepared_debit_attempt_mismatch");
            }
            return existing.result();
        }
        List<DesiredClaim> matching = exactClaims(exactKey, amount).stream()
                .filter(claim -> claim.claimId().equals(persisted.claimId()))
                .toList();
        if (matching.size() != 1) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_prepared_claim_unavailable");
        }
        ClaimBackedReservationService.PreparedDebitOperation operation;
        try {
            operation = durableAuthority.resumePreparedExactConsume(
                    persisted, exactKey, childAttemptId);
        } catch (RuntimeException rejected) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_prepared_debit_mismatch");
        }
        PreparedDebitStartResult resumed = PreparedDebitStartResult.started(persisted.claimId(), operation);
        preparedExactDebitOperations.put(operationKey,
                new PreparedDebitRecord(persisted.claimId(), amount, resumed));
        return resumed;
    }

    /**
     * Reconciles the external Place task's bounded exact observation. This path only persists
     * APPLIED/RECONCILED revisions; it never calls the mutation port and safely reattaches to the
     * authority's newest intent revision on retry.
     */
    public DebitReconciliationStartResult reconcileCurrentDebit(
            ResourceKey exactKey,
            UUID childAttemptId,
            EffectIntent persisted,
            ExactDebitObservation observation
    ) {
        Objects.requireNonNull(exactKey, "exactKey");
        Objects.requireNonNull(childAttemptId, "childAttemptId");
        Objects.requireNonNull(persisted, "persisted debit intent");
        Objects.requireNonNull(observation, "observation");
        DebitReconciliationStartResult context = validateReconciliationContext(
                exactKey, childAttemptId, persisted, observation);
        if (context != null) return context;
        ReconciliationKey key = new ReconciliationKey(
                persisted.intentId(), exactKey, childAttemptId, observation);
        DebitReconciliationStartResult existing = exactDebitReconciliations.get(key);
        if (existing != null) return existing;
        com.player2.playerengine.agentic.resume.EffectIntentReconciler reconciler = intent -> {
            if (!persistedHasExactKey(intent, exactKey)
                    || !intent.operationId().equals(durableOperationId)
                    || !intent.stepId().equals(currentStepId)
                    || !intent.attemptId().equals(childAttemptId)) {
                return new com.player2.playerengine.agentic.resume.EffectIntentReconciler.Decision(
                        com.player2.playerengine.agentic.resume.EffectIntentReconciler.Outcome.AMBIGUOUS,
                        List.of(), "exact_reconcile_identity_mismatch");
            }
            if (observation.movedUnits() == 0L) {
                return new com.player2.playerengine.agentic.resume.EffectIntentReconciler.Decision(
                        com.player2.playerengine.agentic.resume.EffectIntentReconciler.Outcome.NOT_APPLIED,
                        List.of(), observation.evidenceToken(), observation.transferJournal());
            }
            return new com.player2.playerengine.agentic.resume.EffectIntentReconciler.Decision(
                    com.player2.playerengine.agentic.resume.EffectIntentReconciler.Outcome.APPLIED,
                    List.of(new ClaimAllocation.ResourceAmount(
                            exactKey, observation.movedUnits())), observation.evidenceToken(),
                    observation.transferJournal());
        };
        try {
            DebitReconciliationStartResult started = DebitReconciliationStartResult.started(
                    durableAuthority.resumeDecodedIntentReconciliation(persisted, reconciler));
            exactDebitReconciliations.put(key, started);
            return started;
        } catch (RuntimeException rejected) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.CLAIM_NOT_UNIQUE, "persisted_debit_lineage_mismatch");
        }
    }

    /** Reattaches an already-durable PREPARED debit to the current live step attempt. */
    public DebitStartResult resumeCurrentDebit(
            EffectIntent persisted,
            com.player2.playerengine.agentic.resume.DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(persisted, "persisted debit intent");
        Objects.requireNonNull(operationMutationPort, "operationMutationPort");
        if (mode != Mode.DURABLE_CLAIMS) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return DebitStartResult.rejected(DebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (!persisted.operationId().equals(durableOperationId)
                || !persisted.stepId().equals(currentStepId)
                || !persisted.attemptId().equals(currentAttemptId)
                || persisted.state() != EffectIntent.State.PREPARED) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_debit_identity_mismatch");
        }
        DesiredClaim claim = durableAuthority.desiredClaims().stream()
                .filter(value -> value.claimId().equals(persisted.claimId()))
                .findFirst().orElse(null);
        if (claim == null || claim.lifecycle() != DesiredClaim.DurableLifecycle.DUE) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_debit_claim_unavailable");
        }
        return DebitStartResult.started(
                claim.claimId(), durableAuthority.resumePreparedDebit(persisted, operationMutationPort));
    }

    /** Reattaches a PREPARED exact-key debit without accepting a selector/key mismatch. */
    public DebitStartResult resumeCurrentDebit(
            ResourceKey exactKey,
            EffectIntent persisted,
            com.player2.playerengine.agentic.resume.DebitMutationPort operationMutationPort
    ) {
        Objects.requireNonNull(exactKey, "exactKey");
        Objects.requireNonNull(persisted, "persisted debit intent");
        Objects.requireNonNull(operationMutationPort, "operationMutationPort");
        DebitStartResult context = validateDebitContextForResume(persisted);
        if (context != null) return context;
        if (!persistedHasExactKey(persisted, exactKey)) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_exact_key_mismatch");
        }
        final int amount;
        try {
            amount = Math.toIntExact(persisted.requestedUnits());
        } catch (ArithmeticException invalidAmount) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        if (amount <= 0) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }

        ExactDebitKey operationKey = new ExactDebitKey(currentStepId, currentAttemptId, exactKey);
        ExactDebitRecord existing = exactDebitOperations.get(operationKey);
        if (existing != null) {
            if (!existing.claimId().equals(persisted.claimId()) || existing.amount() != amount) {
                return DebitStartResult.rejected(
                        DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_exact_debit_attempt_mismatch");
            }
            return existing.result();
        }

        List<DesiredClaim> matching = exactClaims(exactKey, amount).stream()
                .filter(claim -> claim.claimId().equals(persisted.claimId()))
                .toList();
        if (matching.size() != 1) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_exact_debit_claim_unavailable");
        }
        DesiredClaim claim = matching.get(0);
        ClaimBackedReservationService.DebitOperation operation =
                durableAuthority.resumePreparedDebit(persisted, operationMutationPort);
        DebitStartResult resumed = DebitStartResult.started(claim.claimId(), operation);
        exactDebitOperations.put(operationKey, new ExactDebitRecord(claim.claimId(), amount, resumed));
        return resumed;
    }

    private DebitStartResult validateDebitContext(int amount) {
        if (mode != Mode.DURABLE_CLAIMS) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return DebitStartResult.rejected(DebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (amount <= 0) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        return null;
    }

    private PreparedDebitStartResult validatePreparedDebitContext(
            int amount,
            UUID childAttemptId
    ) {
        if (mode != Mode.DURABLE_CLAIMS) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (!childAttemptId.equals(currentAttemptId)) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.CHILD_ATTEMPT_MISMATCH, "child_attempt_not_authenticated");
        }
        if (amount <= 0) {
            return PreparedDebitStartResult.rejected(
                    PreparedDebitStartStatus.INVALID_AMOUNT, "invalid_debit_amount");
        }
        return null;
    }

    private DebitReconciliationStartResult validateReconciliationContext(
            ResourceKey exactKey,
            UUID childAttemptId,
            EffectIntent persisted,
            ExactDebitObservation observation
    ) {
        if (mode != Mode.DURABLE_CLAIMS) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (!childAttemptId.equals(currentAttemptId)) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.CHILD_ATTEMPT_MISMATCH, "child_attempt_not_authenticated");
        }
        if (!persisted.operationId().equals(durableOperationId)
                || !persisted.stepId().equals(currentStepId)
                || !persisted.attemptId().equals(childAttemptId)
                || (persisted.state() != EffectIntent.State.PREPARED
                    && persisted.state() != EffectIntent.State.APPLIED
                    && persisted.state() != EffectIntent.State.RECONCILED)) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.CLAIM_NOT_UNIQUE, "persisted_debit_identity_mismatch");
        }
        if (!persistedHasExactKey(persisted, exactKey)
                || !observation.resourceKey().equals(exactKey)
                || observation.movedUnits() > persisted.requestedUnits()
                || (observation.transferJournal().protocol() != CustodyTransferJournal.Protocol.NONE
                    && observation.transferJournal().units() != observation.movedUnits())) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.INVALID_OBSERVATION, "exact_observation_mismatch");
        }
        if (persisted.state() != EffectIntent.State.PREPARED
                && observation.movedUnits() != persisted.appliedUnits()) {
            return DebitReconciliationStartResult.rejected(
                    DebitReconciliationStartStatus.INVALID_OBSERVATION,
                    "settled_observation_quantity_mismatch");
        }
        return null;
    }

    private DebitStartResult validateDebitContextForResume(EffectIntent persisted) {
        if (mode != Mode.DURABLE_CLAIMS) {
            return DebitStartResult.rejected(DebitStartStatus.INVALID_MODE, "durable_mode_required");
        }
        if (currentStepId == null || currentAttemptId == null) {
            return DebitStartResult.rejected(DebitStartStatus.CURRENT_STEP_UNSET, "current_step_unset");
        }
        if (!persisted.operationId().equals(durableOperationId)
                || !persisted.stepId().equals(currentStepId)
                || !persisted.attemptId().equals(currentAttemptId)
                || persisted.state() != EffectIntent.State.PREPARED) {
            return DebitStartResult.rejected(
                    DebitStartStatus.CLAIM_NOT_UNIQUE, "persisted_debit_identity_mismatch");
        }
        return null;
    }

    private List<DesiredClaim> exactClaims(ResourceKey exactKey, int amount) {
        return durableAuthority.desiredClaims().stream()
                .filter(claim -> claim.consumerStepId().equals(currentStepId))
                .filter(claim -> claim.mode() == DesiredClaim.Mode.CONSUME)
                .filter(claim -> claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE)
                .filter(claim -> claim.claim().selector() instanceof ResourceSelector.Exact exact
                        && exact.key().equals(exactKey))
                .filter(claim -> claim.outstandingUnits() >= amount)
                .toList();
    }

    private boolean persistedHasExactKey(EffectIntent persisted, ResourceKey exactKey) {
        if (persisted.authorizedResources().isEmpty()
                || persisted.authorizedResources().stream().anyMatch(resource -> !resource.resource().equals(exactKey))) {
            return false;
        }
        return persisted.transferJournal().protocol() ==
                com.player2.playerengine.agentic.resume.CustodyTransferJournal.Protocol.NONE
                || persisted.transferJournal().resource().equals(exactKey);
    }

    private ReadResult durableRead(Item item, CustodyContract.Scope custodyScope) {
        if (currentStepId == null) {
            lastRead = new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, durableAuthority.allocationEpoch(),
                    "current_step_unset", List.of());
            return lastRead;
        }
        ClaimBackedReservationService.RecountResult recount = durableAuthority.recount();
        if (recount.status() == ClaimBackedReservationService.RecountStatus.STALE_DIGEST) {
            recount = durableAuthority.recount();
        }
        if (recount.status() == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING) {
            lastRead = new ReadResult(ReadStatus.DURABLE_PENDING, 0, durableAuthority.allocationEpoch(),
                    recount.reasonToken(), durableDeficits(item, custodyScope));
            return lastRead;
        }
        if (recount.status() != ClaimBackedReservationService.RecountStatus.FRESH) {
            lastRead = new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, durableAuthority.allocationEpoch(),
                    recount.reasonToken(), durableDeficits(item, custodyScope));
            return lastRead;
        }

        ResourceSelector selector = resourceKeys.selector(item);
        Availability availability = custodyScope == null
                ? durableAuthority.free(selector, currentStepId)
                : durableAuthority.free(selector, "fuel_planner", custodyScope);
        List<ClaimDeficit> deficits = durableDeficits(item, custodyScope);
        if (!deficits.isEmpty()) {
            lastRead = new ReadResult(ReadStatus.DURABLE_DEFICIT, 0, availability.observationEpoch(),
                    "current_step_claim_deficit", deficits);
            return lastRead;
        }
        if (availability.status() != Availability.Status.AVAILABLE) {
            lastRead = new ReadResult(ReadStatus.DURABLE_UNAVAILABLE, 0, availability.observationEpoch(),
                    availability.reasonToken(), List.of());
            return lastRead;
        }
        int units = availability.units() > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) availability.units();
        lastRead = new ReadResult(ReadStatus.DURABLE_AVAILABLE, units, availability.observationEpoch(),
                availability.reasonToken(), List.of());
        return lastRead;
    }

    private List<ClaimDeficit> durableDeficits(Item item, CustodyContract.Scope custodyScope) {
        ResourceSelector selector = resourceKeys.selector(item);
        return durableAuthority.explicitDeficits().stream()
                .filter(deficit -> deficit.consumerStepId().equals(currentStepId))
                .filter(deficit -> deficit.selector().species().stream().anyMatch(selector::accepts))
                .filter(deficit -> custodyScope == null || durableAuthority.desiredClaims().stream()
                        .filter(claim -> claim.claimId().equals(deficit.claimId()))
                        .anyMatch(claim -> claim.custodyIdentity().scope() == custodyScope))
                .toList();
    }

    private void requireDurableOperation(UUID operationId) {
        Objects.requireNonNull(operationId, "operationId");
        if (mode != Mode.DURABLE_CLAIMS || !operationId.equals(durableOperationId)) {
            throw new IllegalStateException("durable reservation operation is not selected");
        }
    }

    public enum Mode {
        LEGACY_AGGREGATE,
        DURABLE_CLAIMS
    }

    public enum ReadScope {
        BROAD,
        INVENTORY_ONLY
    }

    public enum ReadStatus {
        LEGACY_AVAILABLE,
        DURABLE_AVAILABLE,
        DURABLE_PENDING,
        DURABLE_DEFICIT,
        DURABLE_UNAVAILABLE
    }

    public record CurrentStep(String stepId, UUID attemptId) {
        public CurrentStep {
            Objects.requireNonNull(stepId, "stepId");
            Objects.requireNonNull(attemptId, "attemptId");
        }
    }

    private record CreditContext(
            UUID executionId,
            UUID outputEffectId,
            UUID receiptId,
            RecoveryFaultInjector faults
    ) {}

    private record ExactDebitKey(String stepId, UUID attemptId, ResourceKey resourceKey) {
        private ExactDebitKey {
            Objects.requireNonNull(stepId, "stepId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(resourceKey, "resourceKey");
        }
    }

    private record ExactDebitRecord(
            UUID claimId,
            int amount,
            DebitStartResult result
    ) {
        private ExactDebitRecord {
            Objects.requireNonNull(claimId, "claimId");
            if (amount <= 0) throw new IllegalArgumentException("amount must be positive");
            Objects.requireNonNull(result, "result");
        }
    }

    private record PreparedDebitRecord(
            UUID claimId,
            int amount,
            PreparedDebitStartResult result
    ) {
        private PreparedDebitRecord {
            Objects.requireNonNull(claimId, "claimId");
            if (amount <= 0) throw new IllegalArgumentException("amount must be positive");
            Objects.requireNonNull(result, "result");
        }
    }

    private record ReconciliationKey(
            UUID intentId,
            ResourceKey exactKey,
            UUID childAttemptId,
            ExactDebitObservation observation
    ) {
        private ReconciliationKey {
            Objects.requireNonNull(intentId, "intentId");
            Objects.requireNonNull(exactKey, "exactKey");
            Objects.requireNonNull(childAttemptId, "childAttemptId");
            Objects.requireNonNull(observation, "observation");
        }
    }

    public record OwnerInventoryEvidence(
            CustodyIdentity custody,
            long itemCount,
            InventoryDigest digest
    ) {
        public OwnerInventoryEvidence {
            Objects.requireNonNull(custody, "custody");
            if (itemCount < 0L) throw new IllegalArgumentException("itemCount must be non-negative");
            Objects.requireNonNull(digest, "digest");
        }
    }

    public record CreditStartResult(
            boolean started,
            ClaimBackedReservationService.CreditOperation operation,
            String reasonToken
    ) {
        static CreditStartResult started(ClaimBackedReservationService.CreditOperation operation) {
            return new CreditStartResult(true, Objects.requireNonNull(operation, "operation"),
                    "credit_started");
        }

        static CreditStartResult rejected(String reasonToken) {
            return new CreditStartResult(false, null, reasonToken);
        }
    }

    public record ReadResult(
            ReadStatus status,
            int freeUnits,
            long observationEpoch,
            String reasonToken,
            List<ClaimDeficit> deficits
    ) {
        public ReadResult {
            Objects.requireNonNull(status, "status");
            if (freeUnits < 0 || observationEpoch < -1L) {
                throw new IllegalArgumentException("material availability is out of bounds");
            }
            Objects.requireNonNull(reasonToken, "reasonToken");
            deficits = List.copyOf(Objects.requireNonNull(deficits, "deficits"));
            if (status == ReadStatus.DURABLE_DEFICIT && deficits.isEmpty()) {
                throw new IllegalArgumentException("durable deficit status requires explicit deficits");
            }
            if ((status == ReadStatus.DURABLE_PENDING
                    || status == ReadStatus.DURABLE_DEFICIT
                    || status == ReadStatus.DURABLE_UNAVAILABLE)
                    && freeUnits != 0) {
                throw new IllegalArgumentException("unavailable durable read cannot expose units");
            }
        }
    }

    public enum DebitStartStatus {
        STARTED,
        INVALID_MODE,
        CURRENT_STEP_UNSET,
        CLAIM_NOT_UNIQUE,
        INVALID_AMOUNT
    }

    public record DebitStartResult(
            DebitStartStatus status,
            UUID claimId,
            ClaimBackedReservationService.DebitOperation operation,
            String reasonToken
    ) {
        public DebitStartResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reasonToken, "reasonToken");
            if ((status == DebitStartStatus.STARTED) != (claimId != null && operation != null)) {
                throw new IllegalArgumentException("debit start result/status mismatch");
            }
        }

        private static DebitStartResult started(
                UUID claimId,
                ClaimBackedReservationService.DebitOperation operation
        ) {
            return new DebitStartResult(DebitStartStatus.STARTED, claimId, operation, "debit_started");
        }

        private static DebitStartResult rejected(DebitStartStatus status, String reasonToken) {
            return new DebitStartResult(status, null, null, reasonToken);
        }
    }

    public enum PreparedDebitStartStatus {
        STARTED,
        INVALID_MODE,
        CURRENT_STEP_UNSET,
        CHILD_ATTEMPT_MISMATCH,
        CLAIM_NOT_UNIQUE,
        INVALID_AMOUNT
    }

    public record PreparedDebitStartResult(
            PreparedDebitStartStatus status,
            UUID claimId,
            ClaimBackedReservationService.PreparedDebitOperation operation,
            String reasonToken
    ) {
        public PreparedDebitStartResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reasonToken, "reasonToken");
            if ((status == PreparedDebitStartStatus.STARTED)
                    != (claimId != null && operation != null)) {
                throw new IllegalArgumentException("prepared debit status/result mismatch");
            }
        }

        private static PreparedDebitStartResult started(
                UUID claimId,
                ClaimBackedReservationService.PreparedDebitOperation operation
        ) {
            return new PreparedDebitStartResult(
                    PreparedDebitStartStatus.STARTED, claimId,
                    Objects.requireNonNull(operation, "prepared debit operation"), "debit_prepare_started");
        }

        private static PreparedDebitStartResult rejected(
                PreparedDebitStartStatus status,
                String reasonToken
        ) {
            return new PreparedDebitStartResult(status, null, null, reasonToken);
        }
    }

    public enum DebitReconciliationStartStatus {
        STARTED,
        INVALID_MODE,
        CURRENT_STEP_UNSET,
        CHILD_ATTEMPT_MISMATCH,
        CLAIM_NOT_UNIQUE,
        INVALID_OBSERVATION
    }

    public record DebitReconciliationStartResult(
            DebitReconciliationStartStatus status,
            ClaimBackedReservationService.DecodedIntentReconciliation operation,
            String reasonToken
    ) {
        public DebitReconciliationStartResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reasonToken, "reasonToken");
            if ((status == DebitReconciliationStartStatus.STARTED) != (operation != null)) {
                throw new IllegalArgumentException("debit reconciliation status/result mismatch");
            }
        }

        private static DebitReconciliationStartResult started(
                ClaimBackedReservationService.DecodedIntentReconciliation operation
        ) {
            return new DebitReconciliationStartResult(
                    DebitReconciliationStartStatus.STARTED,
                    Objects.requireNonNull(operation, "debit reconciliation operation"),
                    "debit_reconcile_started");
        }

        private static DebitReconciliationStartResult rejected(
                DebitReconciliationStartStatus status,
                String reasonToken
        ) {
            return new DebitReconciliationStartResult(status, null, reasonToken);
        }
    }

    /** Bounded exact observation returned after an external Place task owns the physical effect. */
    public record ExactDebitObservation(
            ResourceKey resourceKey,
            long movedUnits,
            String evidenceToken,
            CustodyTransferJournal transferJournal
    ) {
        public ExactDebitObservation {
            Objects.requireNonNull(resourceKey, "resourceKey");
            if (movedUnits < 0L) throw new IllegalArgumentException("movedUnits must be non-negative");
            evidenceToken = RecoverySchema.requireToken(evidenceToken, "exact debit evidence token");
            Objects.requireNonNull(transferJournal, "transferJournal");
            if (transferJournal.protocol() != CustodyTransferJournal.Protocol.NONE
                    && transferJournal.units() != movedUnits) {
                throw new IllegalArgumentException("exact observation journal quantity mismatch");
            }
            if (transferJournal.protocol() != CustodyTransferJournal.Protocol.NONE
                    && !resourceKey.equals(transferJournal.resource())) {
                throw new IllegalArgumentException("exact observation journal resource mismatch");
            }
        }
    }
}
