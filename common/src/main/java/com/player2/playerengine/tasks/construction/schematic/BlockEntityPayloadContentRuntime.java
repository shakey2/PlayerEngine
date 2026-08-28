package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryContents;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge.InventoryStack;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Receipt-bearing exact-slot runtime seam for paid block-entity contents.
 *
 * <p>The runtime has no storage lookup, navigation, debit API, or caller-supplied moved count.
 * Paid intents carry both target and source custody before/after states. The durable intent is
 * written before the mutation, and every exception boundary is settled from live target/source
 * evidence. Free building uses the same target mutation path with an explicitly absent debit
 * transfer; it never turns a deficit into completion by policy alone.</p>
 */
public final class BlockEntityPayloadContentRuntime {
    private static final int MAX_UNIT_ID_BYTES = 256;

    public enum State {
        READY,
        RETRYABLE,
        COMPLETE,
        FAILED
    }

    public enum PotState {
        READY,
        RETRYABLE,
        TARGET_APPLY_PENDING,
        COMPLETE,
        FAILED
    }

    public enum Failure {
        NONE,
        MUTATION_NO_EFFECT,
        LIVE_SLOT_CONFLICT,
        PENDING_OPERATION_CONFLICT,
        JOURNAL_FAILURE,
        LIVE_READ_FAILURE,
        SOURCE_CUSTODY_UNAVAILABLE,
        SPLIT_TRANSFER_CONFLICT,
        SOURCE_DEBIT_PENDING,
        POT_SOURCE_CONFLICT,
        POT_TARGET_CONFLICT,
        POT_SOURCE_DEBIT_PENDING,
        POT_ATOMIC_APPLY_PENDING
    }

    public record SlotState(int slot, Optional<InventoryStack> stack) {
        public SlotState {
            if (slot < 0 || slot > BlockEntityPayloadBridge.MAX_INVENTORY_SLOT) {
                throw new IllegalArgumentException("slot out of range");
            }
            stack = stack == null ? Optional.empty() : stack;
            if (stack.isPresent() && stack.get().slot() != slot) {
                throw new IllegalArgumentException("slot state identity mismatch");
            }
        }

        public static SlotState of(int slot, InventoryStack stack) {
            return new SlotState(slot, Optional.ofNullable(stack));
        }
    }

    /** Frozen journal key; operation ids are lifecycle fences, never receipt identity. */
    public record IdempotenceKey(
            BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit, int slot) {
        public IdempotenceKey {
            Objects.requireNonNull(contentUnit, "contentUnit");
            if (slot < 0 || slot > BlockEntityPayloadBridge.MAX_INVENTORY_SLOT) {
                throw new IllegalArgumentException("slot out of range");
            }
        }
    }

    /** Frozen source-custody identity and exact source stack transition. */
    public record SourceTransfer(String sourceUnitId, SlotState before, SlotState after) {
        public SourceTransfer {
            sourceUnitId = normalizeUnitId(sourceUnitId, "source unit id");
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
            InventoryStack source = before.stack().orElseThrow(
                    () -> new IllegalArgumentException("source before-state must contain a stack"));
            if (before.slot() != after.slot()) {
                throw new IllegalArgumentException("source slot identity mismatch");
            }
            if (after.stack().isPresent()) {
                InventoryStack remaining = after.stack().get();
                if (!sameVariant(source, remaining) || remaining.count() >= source.count()) {
                    throw new IllegalArgumentException("source after-state is not a debit");
                }
            }
        }

        public int transferredCount() {
            return before.stack().orElseThrow().count()
                    - after.stack().map(InventoryStack::count).orElse(0);
        }
    }

    /** Durable fence and exact intended target/source result. */
    public record PendingIntent(
            BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit,
            UUID operationId,
            int slot,
            InventoryStack expected,
            SlotState before,
            List<SourceTransfer> sourceTransfers) {
        public PendingIntent {
            Objects.requireNonNull(contentUnit, "contentUnit");
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(expected, "expected");
            Objects.requireNonNull(before, "before");
            sourceTransfers = List.copyOf(sourceTransfers == null ? List.of() : sourceTransfers);
            if (slot != expected.slot() || slot != before.slot()) {
                throw new IllegalArgumentException("pending slot identity mismatch");
            }
            int missing = missingCount(before, expected);
            int transferred = 0;
            Map<Integer, SlotState> sourceFences = new TreeMap<>();
            String sourceUnit = null;
            for (SourceTransfer transfer : sourceTransfers) {
                Objects.requireNonNull(transfer, "source transfer");
                if (!sameVariant(expected, transfer.before().stack().orElseThrow())) {
                    throw new IllegalArgumentException("source part variant does not match target deficit");
                }
                if (transfer.after().stack().isPresent()
                        && !sameVariant(expected, transfer.after().stack().orElseThrow())) {
                    throw new IllegalArgumentException("source remainder variant does not match target deficit");
                }
                SlotState prior = sourceFences.get(transfer.before().slot());
                if (prior != null && !prior.equals(transfer.before())) {
                    throw new IllegalArgumentException("source parts are not sequential");
                }
                sourceFences.put(transfer.before().slot(), transfer.after());
                if (sourceUnit == null) sourceUnit = transfer.sourceUnitId();
                if (!sourceUnit.equals(transfer.sourceUnitId())) {
                    throw new IllegalArgumentException("source parts use multiple custody units");
                }
                transferred = Math.addExact(transferred, transfer.transferredCount());
            }
            if (!sourceTransfers.isEmpty() && transferred != missing) {
                throw new IllegalArgumentException("source parts do not exactly cover target deficit");
            }
        }

        public PendingIntent(
                BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit,
                UUID operationId,
                int slot,
                InventoryStack expected,
                SlotState before,
                Optional<SourceTransfer> sourceTransfer) {
            this(contentUnit, operationId, slot, expected, before,
                    sourceTransfer == null || sourceTransfer.isEmpty()
                            ? List.of() : List.of(sourceTransfer.orElseThrow()));
        }

        public Optional<SourceTransfer> sourceTransfer() {
            return sourceTransfers.isEmpty()
                    ? Optional.empty() : Optional.of(sourceTransfers.get(0));
        }

        private static int missingCount(SlotState before, InventoryStack expected) {
            if (before.stack().isEmpty()) return expected.count();
            InventoryStack current = before.stack().orElseThrow();
            if (!sameVariant(expected, current) || current.count() >= expected.count()) {
                throw new IllegalArgumentException("pending target-before is not a deficit");
            }
            return expected.count() - current.count();
        }

        public IdempotenceKey idempotenceKey() {
            return new IdempotenceKey(contentUnit, slot);
        }
    }

    /** Settled source custody evidence; absent means an authorized Free-build no-debit transfer. */
    public record DebitReceipt(
            boolean required,
            boolean settled,
            List<SourceTransfer> sourceTransfers) {
        public DebitReceipt {
            sourceTransfers = List.copyOf(sourceTransfers == null ? List.of() : sourceTransfers);
            if (!required) {
                if (settled || !sourceTransfers.isEmpty()) {
                    throw new IllegalArgumentException("free receipt cannot carry debit evidence");
                }
            } else if (!settled || sourceTransfers.isEmpty()) {
                throw new IllegalArgumentException("paid receipt lacks settled source evidence");
            }
        }

        public static DebitReceipt notRequired() {
            return new DebitReceipt(false, false, List.of());
        }

        public static DebitReceipt settled(List<SourceTransfer> transfers) {
            if (transfers == null || transfers.isEmpty()) {
                throw new IllegalArgumentException("paid receipt requires source transfers");
            }
            return new DebitReceipt(true, true, transfers);
        }

        public static DebitReceipt settled(SourceTransfer transfer) {
            return settled(List.of(Objects.requireNonNull(transfer, "transfer")));
        }

        public Optional<String> sourceUnitId() {
            return sourceTransfers.isEmpty()
                    ? Optional.empty() : Optional.of(sourceTransfers.get(0).sourceUnitId());
        }

        public Optional<SlotState> before() {
            return sourceTransfers.isEmpty()
                    ? Optional.empty() : Optional.of(sourceTransfers.get(0).before());
        }

        public Optional<SlotState> after() {
            return sourceTransfers.isEmpty()
                    ? Optional.empty() : Optional.of(sourceTransfers.get(0).after());
        }
    }

    /** Durable evidence emitted once after exact target and source settlement. */
    public record TransferReceipt(
            BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit,
            UUID operationId,
            int slot,
            InventoryStack expected,
            SlotState before,
            SlotState after,
            DebitReceipt debit) {
        public TransferReceipt {
            Objects.requireNonNull(contentUnit, "contentUnit");
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(expected, "expected");
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
            Objects.requireNonNull(debit, "debit");
            if (slot != expected.slot() || slot != before.slot() || slot != after.slot()) {
                throw new IllegalArgumentException("receipt slot identity mismatch");
            }
            if (!after.stack().filter(expected::equals).isPresent()) {
                throw new IllegalArgumentException("receipt after-state is not exact");
            }
        }

        public boolean debitRequired() {
            return debit.required();
        }

        public boolean debitSettled() {
            return debit.settled();
        }

        public IdempotenceKey idempotenceKey() {
            return new IdempotenceKey(contentUnit, slot);
        }
    }

    /** One-pending-intent journal; implementations must make persist/commit durable and atomic. */
    public interface Journal {
        Optional<PendingIntent> pending();

        void persist(PendingIntent intent);

        void clear(PendingIntent intent);

        void commit(TransferReceipt receipt);

        List<TransferReceipt> receipts();
    }

    /**
     * Narrow mutation seam. Paid implementations must expose a stable source unit and both live
     * containers. The default source view is intentionally empty, so a destination-only caller
     * cannot accidentally produce a debit-bearing receipt.
     */
    public interface ExactSlotMutation {
        /** New name for the destination view; the default preserves the original readContents seam. */
        default InventoryContents readTargetContents() {
            return readContents();
        }

        default InventoryContents readContents() {
            throw new UnsupportedOperationException("target contents view is required");
        }

        default InventoryContents readSourceContents() {
            return new InventoryContents(List.of());
        }

        default String sourceUnitId() {
            return "";
        }

        /** No moved count is accepted; the durable intent is the only mutation authority. */
        void mutate(PendingIntent intent);
    }

    public record StepResult(
            State state,
            Failure failure,
            BlockEntityPayloadContentPlan.Audit audit,
            List<TransferReceipt> receipts) {
        public StepResult {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(failure, "failure");
            receipts = List.copyOf(receipts == null ? List.of() : receipts);
        }

        public boolean terminal() {
            return state == State.COMPLETE || state == State.FAILED;
        }
    }

    private final BlockEntityPayloadContentPlan plan;
    private final ExactSlotMutation mutation;
    private final Journal journal;
    private State state = State.READY;
    private Failure failure = Failure.NONE;
    private BlockEntityPayloadContentPlan.Audit lastAudit;

    public BlockEntityPayloadContentRuntime(
            BlockEntityPayloadContentPlan plan,
            ExactSlotMutation mutation,
            Journal journal) {
        this.plan = Objects.requireNonNull(plan, "plan");
        this.mutation = Objects.requireNonNull(mutation, "mutation");
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    public State state() {
        return state;
    }

    public Failure failure() {
        return failure;
    }

    public Optional<BlockEntityPayloadContentPlan.Audit> lastAudit() {
        return Optional.ofNullable(lastAudit);
    }

    /** Returns durable settled receipts for integration/restart diagnostics. */
    public synchronized List<TransferReceipt> receipts() {
        return journal.receipts();
    }

    /** Advances one exact-slot intent; callers may call again after a RETRYABLE result. */
    public synchronized StepResult step() {
        if (state == State.COMPLETE || state == State.FAILED) return result();

        Optional<PendingIntent> persisted;
        try {
            persisted = journal.pending();
        } catch (RuntimeException journalFailure) {
            return fail(Failure.JOURNAL_FAILURE);
        }
        if (persisted.isPresent()) {
            PendingIntent intent = persisted.get();
            if (!plan.operationId().equals(intent.operationId()) || !isExpectedIntent(intent)) {
                return fail(Failure.PENDING_OPERATION_CONFLICT);
            }
            return settle(intent, 0);
        }

        final InventoryContents live;
        try {
            live = Objects.requireNonNull(mutation.readTargetContents(), "live target contents");
            lastAudit = plan.audit(live);
        } catch (RuntimeException readFailure) {
            return fail(Failure.LIVE_READ_FAILURE);
        }
        if (lastAudit.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT) {
            return fail(Failure.LIVE_SLOT_CONFLICT);
        }
        if (lastAudit.complete()) {
            state = State.COMPLETE;
            failure = Failure.NONE;
            return result();
        }

        // Free mode still mutates the authorized exact target. Its only waiver is custody cost.
        BlockEntityPayloadContentPlan.ContentDeficit deficit = lastAudit.deficits().get(0);
        List<SourceTransfer> sourceTransfers = List.of();
        if (plan.costMode() == BlockEntityPayloadContentPlan.CostMode.PAID) {
            try {
                sourceTransfers = sourceTransfersFor(deficit);
            } catch (RuntimeException sourceReadFailure) {
                return fail(Failure.SOURCE_CUSTODY_UNAVAILABLE);
            }
            if (sourceTransfers.isEmpty()) return fail(Failure.SOURCE_CUSTODY_UNAVAILABLE);
        }
        PendingIntent intent = new PendingIntent(
                plan.contentUnit(),
                plan.operationId(),
                deficit.slot(),
                deficit.expected(),
                new SlotState(deficit.slot(), deficit.live()),
                sourceTransfers);
        try {
            journal.persist(intent);
        } catch (RuntimeException journalFailure) {
            return fail(Failure.JOURNAL_FAILURE);
        }
        try {
            mutation.mutate(intent);
        } catch (RuntimeException mutationFailure) {
            // The exception is not authoritative: settle after the side-effect boundary.
            return settle(intent, 2);
        }
        return settle(intent, 0);
    }

    /** Restarts from the journal; pending state is intentionally not reconstructed from a count. */
    public StepResult resume() {
        return step();
    }

    private StepResult settle(PendingIntent intent, int mutationAttempts) {
        final InventoryContents targetLive;
        final InventoryContents sourceLive;
        try {
            targetLive = Objects.requireNonNull(mutation.readTargetContents(), "live target contents");
            lastAudit = plan.audit(targetLive);
            sourceLive = !intent.sourceTransfers().isEmpty()
                    ? Objects.requireNonNull(mutation.readSourceContents(), "live source contents")
                    : new InventoryContents(List.of());
        } catch (RuntimeException readFailure) {
            return fail(Failure.LIVE_READ_FAILURE);
        }
        // A concurrent foreign extra or mismatched slot is never creditable merely because the
        // intended slot happens to be exact.  Keep the durable intent pending so an external owner
        // can reconcile the live target/source pair without issuing a false receipt.
        if (lastAudit.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT) {
            state = State.RETRYABLE;
            failure = Failure.LIVE_SLOT_CONFLICT;
            return result();
        }
        SlotState targetAfter = stateAt(targetLive, intent.slot());
        boolean targetExact = targetAfter.stack().filter(intent.expected()::equals).isPresent();
        boolean targetUnchanged = targetAfter.equals(intent.before());
        SourceProgress sourceProgress = intent.sourceTransfers().isEmpty()
                ? SourceProgress.ALL_AFTER : sourceProgress(intent, sourceLive);
        if (sourceProgress == SourceProgress.INVALID) {
            return fail(Failure.SPLIT_TRANSFER_CONFLICT);
        }
        if (targetExact && sourceProgress == SourceProgress.ALL_AFTER) {
            return commit(intent, intent.sourceTransfers().isEmpty()
                    ? DebitReceipt.notRequired() : DebitReceipt.settled(intent.sourceTransfers()));
        }
        if (!targetExact && !targetUnchanged) return fail(Failure.LIVE_SLOT_CONFLICT);
        if (mutationAttempts >= 2) {
            if (targetUnchanged && sourceProgress == SourceProgress.ALL_BEFORE) {
                return clearNoEffect(intent);
            }
            state = State.RETRYABLE;
            failure = sourceProgress == SourceProgress.ALL_AFTER
                    ? Failure.MUTATION_NO_EFFECT : Failure.SOURCE_DEBIT_PENDING;
            return result();
        }

        // Every split quadrant is resumable. The mutation seam fences each source part and skips
        // parts whose exact after-state is already live, so a retry cannot double-debit custody.
        try {
            mutation.mutate(intent);
        } catch (RuntimeException sideEffectFailure) {
            // The exception is not evidence; settle from the live target/source pair below.
        }
        return settle(intent, mutationAttempts + 1);
    }

    private StepResult commit(PendingIntent intent, DebitReceipt debit) {
        TransferReceipt receipt = new TransferReceipt(
                intent.contentUnit(),
                intent.operationId(),
                intent.slot(),
                intent.expected(),
                intent.before(),
                new SlotState(intent.slot(), Optional.of(intent.expected())),
                debit);
        try {
            journal.commit(receipt);
        } catch (RuntimeException journalFailure) {
            return fail(Failure.JOURNAL_FAILURE);
        }
        state = State.READY;
        failure = Failure.NONE;
        // The next step re-audits live state; an exact slot is credited and will not be moved.
        if (lastAudit != null && lastAudit.complete()) state = State.COMPLETE;
        return result();
    }

    private StepResult clearNoEffect(PendingIntent intent) {
        try {
            journal.clear(intent);
        } catch (RuntimeException journalFailure) {
            return fail(Failure.JOURNAL_FAILURE);
        }
        state = State.RETRYABLE;
        failure = Failure.MUTATION_NO_EFFECT;
        return result();
    }

    private List<SourceTransfer> sourceTransfersFor(
            BlockEntityPayloadContentPlan.ContentDeficit deficit) {
        String sourceUnitId = normalizeUnitId(mutation.sourceUnitId(), "source unit id");
        InventoryContents sourceContents = Objects.requireNonNull(
                mutation.readSourceContents(), "source contents");
        Map<Integer, InventoryStack> sourceBySlot = bySlot(sourceContents);
        int needed = deficit.missingCount();
        ArrayList<SourceTransfer> transfers = new ArrayList<>();
        for (InventoryStack candidate : sourceBySlot.values()) {
            if (!sameVariant(candidate, deficit.expected()) || needed <= 0) continue;
            int moved = Math.min(candidate.count(), needed);
            int remaining = candidate.count() - moved;
            SlotState after = remaining == 0
                    ? SlotState.of(candidate.slot(), null)
                    : SlotState.of(candidate.slot(), new InventoryStack(
                            candidate.slot(), candidate.itemId(), remaining,
                            candidate.stackFingerprintSha256(), candidate.canonicalItemTag()));
            transfers.add(new SourceTransfer(
                    sourceUnitId, SlotState.of(candidate.slot(), candidate), after));
            needed -= moved;
        }
        if (needed != 0) return List.of();
        return List.copyOf(transfers);
    }

    private enum SourceProgress {
        ALL_BEFORE,
        PARTIAL,
        ALL_AFTER,
        INVALID
    }

    private static SourceProgress sourceProgress(PendingIntent intent, InventoryContents live) {
        Map<Integer, List<SourceTransfer>> grouped = new TreeMap<>();
        for (SourceTransfer transfer : intent.sourceTransfers()) {
            grouped.computeIfAbsent(transfer.before().slot(), ignored -> new ArrayList<>())
                    .add(transfer);
        }
        boolean anyBefore = false;
        boolean anyAfter = false;
        for (List<SourceTransfer> transfers : grouped.values()) {
            SlotState current = stateAt(live, transfers.get(0).before().slot());
            int completed = -1;
            for (int index = 0; index < transfers.size(); index++) {
                SourceTransfer transfer = transfers.get(index);
                if (current.equals(transfer.before())) {
                    completed = index;
                    break;
                }
                if (current.equals(transfer.after())) completed = index + 1;
            }
            if (completed < 0) return SourceProgress.INVALID;
            if (completed == 0) anyBefore = true;
            else if (completed == transfers.size()) anyAfter = true;
            else {
                anyBefore = true;
                anyAfter = true;
            }
        }
        if (!anyBefore && anyAfter) return SourceProgress.ALL_AFTER;
        if (anyBefore && !anyAfter) return SourceProgress.ALL_BEFORE;
        return SourceProgress.PARTIAL;
    }

    private static SlotState stateAt(InventoryContents contents, int slot) {
        for (InventoryStack value : contents.stacks()) {
            if (value.slot() == slot) return SlotState.of(slot, value);
        }
        return SlotState.of(slot, null);
    }

    private boolean isExpectedIntent(PendingIntent intent) {
        try {
            if (!plan.contentUnit().equals(intent.contentUnit())) return false;
            for (InventoryStack expected : plan.expected().stacks()) {
                if (expected.slot() == intent.slot() && expected.equals(intent.expected())) {
                    boolean paid = plan.costMode() == BlockEntityPayloadContentPlan.CostMode.PAID;
                    if (paid != !intent.sourceTransfers().isEmpty()) return false;
                    if (paid) {
                        String sourceUnit = normalizeUnitId(mutation.sourceUnitId(), "source unit id");
                        if (!intent.sourceTransfers().stream()
                                .allMatch(transfer -> sourceUnit.equals(transfer.sourceUnitId()))) {
                            return false;
                        }
                    }
                    return true;
                }
            }
            return false;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private StepResult fail(Failure reason) {
        state = State.FAILED;
        failure = reason;
        return result();
    }

    private StepResult result() {
        try {
            return new StepResult(state, failure, lastAudit, journal.receipts());
        } catch (RuntimeException journalFailure) {
            state = State.FAILED;
            failure = Failure.JOURNAL_FAILURE;
            return new StepResult(state, failure, lastAudit, List.of());
        }
    }

    private static boolean sameVariant(InventoryStack left, InventoryStack right) {
        return left.itemId().equals(right.itemId())
                && left.stackFingerprintSha256().equals(right.stackFingerprintSha256())
                && BlockEntityPayloadBridge.canonicalTagSha256(left.canonicalItemTag())
                        .equals(BlockEntityPayloadBridge.canonicalTagSha256(right.canonicalItemTag()));
    }

    private static Map<Integer, InventoryStack> bySlot(InventoryContents contents) {
        TreeMap<Integer, InventoryStack> values = new TreeMap<>();
        for (InventoryStack stack : contents.stacks()) {
            if (values.put(stack.slot(), stack) != null) {
                throw new IllegalArgumentException("duplicate source inventory slot");
            }
        }
        return values;
    }

    private static String normalizeUnitId(String value, String label) {
        if (value == null) throw new IllegalArgumentException(label + " is required");
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip();
        if (normalized.isEmpty() || normalized.getBytes(StandardCharsets.UTF_8).length > MAX_UNIT_ID_BYTES) {
            throw new IllegalArgumentException(label + " is blank or too large");
        }
        for (int index = 0; index < normalized.length(); index++) {
            if (Character.isISOControl(normalized.charAt(index))) {
                throw new IllegalArgumentException(label + " contains control data");
            }
        }
        return normalized;
    }

    /** Deterministic in-memory journal used by executable fixtures and as a reference implementation. */
    public static final class InMemoryJournal implements Journal {
        private PendingIntent pending;
        private final ArrayList<TransferReceipt> receipts = new ArrayList<>();

        @Override
        public synchronized Optional<PendingIntent> pending() {
            return Optional.ofNullable(pending);
        }

        @Override
        public synchronized void persist(PendingIntent intent) {
            Objects.requireNonNull(intent, "intent");
            if (pending != null && !pending.equals(intent)) {
                throw new IllegalStateException("one pending content intent is already present");
            }
            pending = intent;
        }

        @Override
        public synchronized void clear(PendingIntent intent) {
            if (pending == null || !pending.equals(intent)) {
                throw new IllegalStateException("pending clear fence mismatch");
            }
            pending = null;
        }

        @Override
        public synchronized void commit(TransferReceipt receipt) {
            Objects.requireNonNull(receipt, "receipt");
            if (pending == null
                    || !pending.contentUnit().equals(receipt.contentUnit())
                    || !pending.operationId().equals(receipt.operationId())
                    || pending.slot() != receipt.slot()
                    || !pending.expected().equals(receipt.expected())
                    || !pending.before().equals(receipt.before())
                    || !receiptMatchesPending(receipt, pending)) {
                throw new IllegalStateException("pending receipt fence mismatch");
            }
            for (TransferReceipt existing : receipts) {
                // The idempotence key includes frozen replacement sequence, target unit, payload
                // semantic hash, and slot. Operation id alone is never a custody identity.
                if (existing.idempotenceKey().equals(receipt.idempotenceKey())) {
                    if (!existing.equals(receipt)) {
                        throw new IllegalStateException("receipt identity collision");
                    }
                    pending = null;
                    return;
                }
            }
            receipts.add(receipt);
            pending = null;
        }

        private static boolean receiptMatchesPending(TransferReceipt receipt, PendingIntent pending) {
            if (pending.sourceTransfers().isEmpty()) return !receipt.debitRequired();
            return receipt.debitRequired()
                    && receipt.debitSettled()
                    && receipt.debit().sourceTransfers().equals(pending.sourceTransfers());
        }

        @Override
        public synchronized List<TransferReceipt> receipts() {
            return List.copyOf(receipts);
        }
    }

    /** One ordered ingredient debit in an atomic decorated-pot intent. */
    public record PotIngredientTransfer(
            int targetSlot, InventoryStack expected, SourceTransfer source) {
        public PotIngredientTransfer {
            Objects.requireNonNull(expected, "expected");
            Objects.requireNonNull(source, "source");
            if (targetSlot != expected.slot()) {
                throw new IllegalArgumentException("pot target slot identity mismatch");
            }
            InventoryStack sourceBefore = source.before().stack().orElseThrow(
                    () -> new IllegalArgumentException("pot source before-state must contain sherd"));
            if (!sameVariant(expected, sourceBefore)
                    || source.transferredCount() != expected.count()) {
                throw new IllegalArgumentException("pot source part does not exactly match sherd cost");
            }
            if (source.after().stack().isPresent()
                    && !sameVariant(expected, source.after().stack().orElseThrow())) {
                throw new IllegalArgumentException("pot source remainder variant mismatch");
            }
        }
    }

    /** Durable four-ingredient fence.  The target is one atomic ordered Decorations value. */
    public record PotPendingIntent(
            BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit,
            UUID operationId,
            InventoryContents targetBefore,
            InventoryContents expected,
            List<PotIngredientTransfer> sourceTransfers,
            boolean debitRequired) {
        public PotPendingIntent {
            Objects.requireNonNull(contentUnit, "contentUnit");
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(targetBefore, "targetBefore");
            Objects.requireNonNull(expected, "expected");
            sourceTransfers = List.copyOf(sourceTransfers == null ? List.of() : sourceTransfers);
            if (debitRequired != !sourceTransfers.isEmpty()) {
                throw new IllegalArgumentException("pot debit mode does not match source evidence");
            }
            if (expected.stacks().size() != 4 || targetBefore.stacks().size() != 4) {
                throw new IllegalArgumentException("pot intent requires four ordered sides");
            }
            if (!debitRequired && !sourceTransfers.isEmpty()) {
                throw new IllegalArgumentException("free pot intent cannot carry source evidence");
            }
            for (int index = 0; index < 4; index++) {
                if (expected.stacks().get(index).slot() != index
                        || targetBefore.stacks().get(index).slot() != index) {
                    throw new IllegalArgumentException("pot intent sides are not ordered");
                }
            }
            Set<Integer> targetSlots = new HashSet<>();
            Map<Integer, SourceTransfer> sourceSlots = new TreeMap<>();
            String sourceUnit = null;
            for (PotIngredientTransfer transfer : sourceTransfers) {
                if (!targetSlots.add(transfer.targetSlot())
                        || !expected.stacks().get(transfer.targetSlot()).equals(transfer.expected())) {
                    throw new IllegalArgumentException("duplicate or foreign pot ingredient target");
                }
                SourceTransfer previous = sourceSlots.put(
                        transfer.source().before().slot(), transfer.source());
                if (previous != null && !transfer.source().before().equals(previous.after())) {
                    throw new IllegalArgumentException("pot source transition is not sequential");
                }
                if (sourceUnit == null) sourceUnit = transfer.source().sourceUnitId();
                if (!sourceUnit.equals(transfer.source().sourceUnitId())) {
                    throw new IllegalArgumentException("pot source transitions use multiple custody units");
                }
            }
            Set<Integer> changedTargets = new HashSet<>();
            for (int index = 0; index < 4; index++) {
                if (!expected.stacks().get(index).equals(targetBefore.stacks().get(index))) {
                    changedTargets.add(index);
                }
            }
            if (debitRequired && !changedTargets.equals(targetSlots)) {
                throw new IllegalArgumentException("pot ingredient targets do not match frozen deficit");
            }
            if (debitRequired && targetSlots.isEmpty()) {
                throw new IllegalArgumentException("pot paid intent lacks sherd ingredients");
            }
        }
    }

    /** One receipt after the full target and every source transition have reconciled. */
    public record PotTransferReceipt(
            BlockEntityPayloadContentPlan.ContentUnitIdentity contentUnit,
            UUID operationId,
            InventoryContents targetBefore,
            InventoryContents targetAfter,
            InventoryContents expected,
            List<PotIngredientTransfer> sourceTransfers,
            boolean debitRequired) {
        public PotTransferReceipt {
            Objects.requireNonNull(contentUnit, "contentUnit");
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(targetBefore, "targetBefore");
            Objects.requireNonNull(targetAfter, "targetAfter");
            Objects.requireNonNull(expected, "expected");
            sourceTransfers = List.copyOf(sourceTransfers == null ? List.of() : sourceTransfers);
            if (!targetAfter.equals(expected)) {
                throw new IllegalArgumentException("pot receipt target is not exact");
            }
            if (debitRequired != !sourceTransfers.isEmpty()) {
                throw new IllegalArgumentException("pot receipt debit mode does not match source evidence");
            }
        }

        public boolean debitSettled() {
            return !debitRequired || sourceTransfers.stream().allMatch(
                    transfer -> transfer.source().after().stack().isEmpty()
                            || transfer.source().after().stack().get().count()
                            < transfer.source().before().stack().orElseThrow().count());
        }
    }

    /** Narrow atomic pot seam.  It exposes real ordered target evidence, never virtual slots. */
    public interface DecoratedPotAtomicMutation {
        InventoryContents readPotContents();

        InventoryContents readSourceContents();

        String sourceUnitId();

        /** Applies exactly the frozen source before/after transition; no moved count is accepted. */
        void debitSource(PotIngredientTransfer transfer);

        /** Production implementations call Bridge.applyDecoratedPotAtomically from this method. */
        void applyAtomicTarget(
                BlockEntityPayloadBridge.Payload payload, DecoratedPotRuntime authorization);
    }

    public interface DecoratedPotJournal {
        Optional<PotPendingIntent> pending();

        void persist(PotPendingIntent intent);

        void commit(PotTransferReceipt receipt);

        List<PotTransferReceipt> receipts();
    }

    public record PotStepResult(
            PotState state,
            Failure failure,
            BlockEntityPayloadContentPlan.Audit audit,
            List<PotTransferReceipt> receipts) {
        public PotStepResult {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(failure, "failure");
            receipts = List.copyOf(receipts == null ? List.of() : receipts);
        }

        public boolean terminal() {
            return state == PotState.COMPLETE || state == PotState.FAILED;
        }
    }

    /**
     * Atomic decorated-pot content runtime.  Four source debits are durable under one pending
     * intent; only after all source after-states are live does it authorize one full typed pot load.
     */
    public static final class DecoratedPotRuntime {
        private final BlockEntityPayloadContentPlan plan;
        private final BlockEntityPayloadBridge.Payload payload;
        private final DecoratedPotAtomicMutation mutation;
        private final DecoratedPotJournal journal;
        private PotState state = PotState.READY;
        private Failure failure = Failure.NONE;
        private BlockEntityPayloadContentPlan.Audit lastAudit;
        private boolean atomicApplyAuthorized;
        private InventoryContents atomicTargetBefore;

        public DecoratedPotRuntime(
                BlockEntityPayloadContentPlan plan,
                BlockEntityPayloadBridge.Payload payload,
                DecoratedPotAtomicMutation mutation,
                DecoratedPotJournal journal) {
            this.plan = Objects.requireNonNull(plan, "plan");
            this.payload = Objects.requireNonNull(payload, "payload");
            this.mutation = Objects.requireNonNull(mutation, "mutation");
            this.journal = Objects.requireNonNull(journal, "journal");
            if (!"minecraft:decorated_pot".equals(plan.blockEntityId())
                    || !"minecraft:decorated_pot".equals(payload.blockEntityId())
                    || !plan.expected().equals(BlockEntityPayloadBridge.inventoryContents(payload))) {
                throw new IllegalArgumentException("pot runtime payload/plan mismatch");
            }
        }

        public PotState state() {
            return state;
        }

        public Failure failure() {
            return failure;
        }

        public Optional<BlockEntityPayloadContentPlan.Audit> lastAudit() {
            return Optional.ofNullable(lastAudit);
        }

        public synchronized List<PotTransferReceipt> receipts() {
            return journal.receipts();
        }

        /** True only during the one source-settled, target-before atomic apply window. */
        public synchronized boolean authorizesAtomicApply(
                BlockEntityPayloadBridge.Payload candidate) {
            try {
                return atomicApplyAuthorized
                        && state == PotState.TARGET_APPLY_PENDING
                        && candidate != null
                        && "minecraft:decorated_pot".equals(candidate.blockEntityId())
                        && plan.expected().equals(BlockEntityPayloadBridge.inventoryContents(candidate));
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        /** Frozen live target fence consumed by the bridge immediately before typed load. */
        public synchronized Optional<InventoryContents> authorizedTargetBefore() {
            return atomicApplyAuthorized
                    ? Optional.ofNullable(atomicTargetBefore) : Optional.empty();
        }

        public synchronized PotStepResult step() {
            if (state == PotState.COMPLETE || state == PotState.FAILED) return result();
            Optional<PotPendingIntent> persisted;
            try {
                persisted = journal.pending();
            } catch (RuntimeException journalFailure) {
                return fail(Failure.JOURNAL_FAILURE);
            }
            if (persisted.isPresent()) {
                PotPendingIntent intent = persisted.get();
                if (!isExpectedIntent(intent)) return fail(Failure.PENDING_OPERATION_CONFLICT);
                return settle(intent);
            }

            final InventoryContents live;
            try {
                live = Objects.requireNonNull(mutation.readPotContents(), "live pot contents");
                lastAudit = plan.audit(live);
            } catch (RuntimeException readFailure) {
                return fail(Failure.LIVE_READ_FAILURE);
            }
            if (lastAudit.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT) {
                return fail(Failure.POT_TARGET_CONFLICT);
            }
            if (lastAudit.complete()) {
                state = PotState.COMPLETE;
                failure = Failure.NONE;
                return result();
            }
            List<PotIngredientTransfer> transfers;
            try {
                transfers = plan.costMode() == BlockEntityPayloadContentPlan.CostMode.PAID
                        ? sourceTransfersFor(lastAudit.deficits()) : List.of();
            } catch (RuntimeException unavailable) {
                return fail(Failure.SOURCE_CUSTODY_UNAVAILABLE);
            }
            PotPendingIntent intent = new PotPendingIntent(
                    plan.contentUnit(), plan.operationId(), live, plan.expected(), transfers,
                    plan.costMode() == BlockEntityPayloadContentPlan.CostMode.PAID);
            try {
                journal.persist(intent);
            } catch (RuntimeException journalFailure) {
                return fail(Failure.JOURNAL_FAILURE);
            }
            return settle(intent);
        }

        public PotStepResult resume() {
            return step();
        }

        private PotStepResult settle(PotPendingIntent intent) {
            InventoryContents liveTarget;
            try {
                liveTarget = Objects.requireNonNull(
                        mutation.readPotContents(), "live pot contents");
                lastAudit = plan.audit(liveTarget);
            } catch (RuntimeException readFailure) {
                return fail(Failure.LIVE_READ_FAILURE);
            }
            if (lastAudit.status() == BlockEntityPayloadContentPlan.MatchStatus.CONFLICT) {
                return fail(Failure.POT_TARGET_CONFLICT);
            }
            final InventoryContents sourceLive;
            try {
                sourceLive = intent.debitRequired()
                        ? Objects.requireNonNull(mutation.readSourceContents(), "live source contents")
                        : new InventoryContents(List.of());
            } catch (RuntimeException readFailure) {
                return fail(Failure.LIVE_READ_FAILURE);
            }
            if (intent.debitRequired()) {
                Map<Integer, InventoryStack> sourceState = bySlot(sourceLive);
                Map<Integer, List<PotIngredientTransfer>> grouped = new TreeMap<>();
                for (PotIngredientTransfer transfer : intent.sourceTransfers()) {
                    grouped.computeIfAbsent(transfer.source().before().slot(),
                            ignored -> new ArrayList<>()).add(transfer);
                }
                boolean sourceMutationFailed = false;
                for (List<PotIngredientTransfer> parts : grouped.values()) {
                    int completed = completedPotSourceParts(parts, sourceState);
                    if (completed < 0) return fail(Failure.POT_SOURCE_CONFLICT);
                    for (int index = completed; index < parts.size(); index++) {
                        PotIngredientTransfer transfer = parts.get(index);
                        try {
                            mutation.debitSource(transfer);
                        } catch (RuntimeException sourceFailure) {
                            sourceMutationFailed = true;
                            break;
                        }
                        if (transfer.source().after().stack().isPresent()) {
                            sourceState.put(transfer.source().after().slot(),
                                    transfer.source().after().stack().orElseThrow());
                        } else {
                            sourceState.remove(transfer.source().after().slot());
                        }
                    }
                    if (sourceMutationFailed) break;
                }
                InventoryContents reconciled;
                try {
                    reconciled = Objects.requireNonNull(
                            mutation.readSourceContents(), "reconciled source contents");
                } catch (RuntimeException readFailure) {
                    return fail(Failure.LIVE_READ_FAILURE);
                }
                boolean allAfter;
                try {
                    allAfter = sourceExactState(intent, reconciled);
                } catch (RuntimeException sourceConflict) {
                    return fail(Failure.POT_SOURCE_CONFLICT);
                }
                if (!allAfter) {
                    state = PotState.RETRYABLE;
                    failure = Failure.POT_SOURCE_DEBIT_PENDING;
                    return result();
                }
            }

            if (liveTarget.equals(intent.expected())) {
                try {
                    if (!sourceExact(intent)) {
                        state = PotState.RETRYABLE;
                        failure = Failure.POT_SOURCE_DEBIT_PENDING;
                        return result();
                    }
                } catch (RuntimeException sourceReadFailure) {
                    return fail(Failure.POT_SOURCE_CONFLICT);
                }
                return commit(intent, liveTarget);
            }
            if (!liveTarget.equals(intent.targetBefore())) {
                return fail(Failure.POT_TARGET_CONFLICT);
            }
            state = PotState.TARGET_APPLY_PENDING;
            atomicTargetBefore = intent.targetBefore();
            atomicApplyAuthorized = true;
            try {
                mutation.applyAtomicTarget(payload, this);
            } catch (RuntimeException ignored) {
                // The exception is not evidence; the typed live reread below is authoritative.
            } finally {
                atomicApplyAuthorized = false;
                atomicTargetBefore = null;
            }
            final InventoryContents afterTarget;
            try {
                afterTarget = Objects.requireNonNull(
                        mutation.readPotContents(), "reconciled pot contents");
            } catch (RuntimeException readFailure) {
                return fail(Failure.LIVE_READ_FAILURE);
            }
            if (afterTarget.equals(intent.expected())) {
                try {
                    if (!sourceExact(intent)) {
                        state = PotState.RETRYABLE;
                        failure = Failure.POT_SOURCE_DEBIT_PENDING;
                        return result();
                    }
                } catch (RuntimeException sourceReadFailure) {
                    return fail(Failure.POT_SOURCE_CONFLICT);
                }
                return commit(intent, afterTarget);
            }
            if (afterTarget.equals(intent.targetBefore())) {
                state = PotState.RETRYABLE;
                failure = Failure.POT_ATOMIC_APPLY_PENDING;
                return result();
            }
            return fail(Failure.POT_TARGET_CONFLICT);
        }

        private PotStepResult commit(PotPendingIntent intent, InventoryContents targetAfter) {
            PotTransferReceipt receipt = new PotTransferReceipt(
                    intent.contentUnit(), intent.operationId(), intent.targetBefore(), targetAfter,
                    intent.expected(), intent.sourceTransfers(), intent.debitRequired());
            try {
                journal.commit(receipt);
            } catch (RuntimeException journalFailure) {
                return fail(Failure.JOURNAL_FAILURE);
            }
            state = PotState.COMPLETE;
            failure = Failure.NONE;
            return result();
        }

        private List<PotIngredientTransfer> sourceTransfersFor(
                List<BlockEntityPayloadContentPlan.ContentDeficit> deficits) {
            String sourceUnit = normalizeUnitId(mutation.sourceUnitId(), "source unit id");
            Map<Integer, InventoryStack> available = bySlot(mutation.readSourceContents());
            ArrayList<PotIngredientTransfer> transfers = new ArrayList<>(deficits.size());
            for (BlockEntityPayloadContentPlan.ContentDeficit deficit : deficits) {
                int needed = deficit.missingCount();
                if (needed <= 0 || !deficit.replaceablePrestate()) {
                    throw new IllegalStateException("pot deficit is not replaceable");
                }
                InventoryStack candidate = null;
                for (InventoryStack value : available.values()) {
                    if (sameVariant(value, deficit.expected()) && value.count() >= needed) {
                        candidate = value;
                        break;
                    }
                }
                if (candidate == null) throw new IllegalStateException("missing pot ingredient");
                int remaining = candidate.count() - needed;
                SlotState before = SlotState.of(candidate.slot(), candidate);
                SlotState after = remaining == 0
                        ? SlotState.of(candidate.slot(), null)
                        : SlotState.of(candidate.slot(), new InventoryStack(
                                candidate.slot(), candidate.itemId(), remaining,
                                candidate.stackFingerprintSha256(), candidate.canonicalItemTag()));
                SourceTransfer source = new SourceTransfer(sourceUnit, before, after);
                transfers.add(new PotIngredientTransfer(deficit.slot(), deficit.expected(), source));
                if (remaining == 0) available.remove(candidate.slot());
                else available.put(candidate.slot(), after.stack().orElseThrow());
            }
            return List.copyOf(transfers);
        }

        private boolean isExpectedIntent(PotPendingIntent intent) {
            try {
                if (!plan.contentUnit().equals(intent.contentUnit())
                        || !plan.operationId().equals(intent.operationId())
                        || !plan.expected().equals(intent.expected())
                        || (plan.costMode() == BlockEntityPayloadContentPlan.CostMode.PAID)
                                != intent.debitRequired()) {
                    return false;
                }
                BlockEntityPayloadContentPlan.Audit beforeAudit = plan.audit(intent.targetBefore());
                if (beforeAudit.status() != BlockEntityPayloadContentPlan.MatchStatus.DEFICIT) {
                    return false;
                }
                Set<Integer> deficitSlots = new HashSet<>();
                for (BlockEntityPayloadContentPlan.ContentDeficit deficit : beforeAudit.deficits()) {
                    if (!deficit.replaceablePrestate() || !deficitSlots.add(deficit.slot())) {
                        return false;
                    }
                }
                Set<Integer> transferSlots = new HashSet<>();
                for (PotIngredientTransfer transfer : intent.sourceTransfers()) {
                    if (!transferSlots.add(transfer.targetSlot())) return false;
                }
                if (intent.debitRequired()) {
                    if (!deficitSlots.equals(transferSlots)) return false;
                    String sourceUnit = normalizeUnitId(mutation.sourceUnitId(), "source unit id");
                    return intent.sourceTransfers().stream().allMatch(
                            transfer -> sourceUnit.equals(transfer.source().sourceUnitId()));
                }
                return transferSlots.isEmpty();
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private PotStepResult fail(Failure reason) {
            state = PotState.FAILED;
            failure = reason;
            return result();
        }

        private PotStepResult result() {
            try {
                return new PotStepResult(state, failure, lastAudit, journal.receipts());
            } catch (RuntimeException journalFailure) {
                state = PotState.FAILED;
                failure = Failure.JOURNAL_FAILURE;
                return new PotStepResult(state, failure, lastAudit, List.of());
            }
        }

        private static SlotState stateAt(InventoryContents contents, int slot) {
            for (InventoryStack value : contents.stacks()) {
                if (value.slot() == slot) return SlotState.of(slot, value);
            }
            return SlotState.of(slot, null);
        }

        private boolean sourceExact(PotPendingIntent intent) {
            if (!intent.debitRequired()) return true;
            InventoryContents source = Objects.requireNonNull(
                    mutation.readSourceContents(), "source contents");
            return sourceExactState(intent, source);
        }

        private static int completedPotSourceParts(
                List<PotIngredientTransfer> parts, Map<Integer, InventoryStack> sourceState) {
            int slot = parts.get(0).source().before().slot();
            SlotState current = SlotState.of(slot, sourceState.get(slot));
            int completed = -1;
            for (int index = 0; index < parts.size(); index++) {
                PotIngredientTransfer transfer = parts.get(index);
                if (current.equals(transfer.source().before())) {
                    completed = index;
                    break;
                }
                if (current.equals(transfer.source().after())) completed = index + 1;
            }
            return completed;
        }

        private static boolean sourceExactState(
                PotPendingIntent intent, InventoryContents source) {
            if (!intent.debitRequired()) return true;
            Map<Integer, PotIngredientTransfer> last = new TreeMap<>();
            for (PotIngredientTransfer transfer : intent.sourceTransfers()) {
                int slot = transfer.source().before().slot();
                last.put(slot, transfer);
            }
            for (Map.Entry<Integer, PotIngredientTransfer> entry : last.entrySet()) {
                SlotState current = stateAt(source, entry.getKey());
                PotIngredientTransfer finalTransfer = entry.getValue();
                if (current.equals(finalTransfer.source().after())) continue;
                List<PotIngredientTransfer> grouped = new ArrayList<>();
                for (PotIngredientTransfer transfer : intent.sourceTransfers()) {
                    if (transfer.source().before().slot() == entry.getKey()) grouped.add(transfer);
                }
                for (PotIngredientTransfer transfer : grouped) {
                    if (current.equals(transfer.source().before())
                            || current.equals(transfer.source().after())) return false;
                }
                throw new IllegalStateException("foreign pot source drift");
            }
            return true;
        }

        private static Map<Integer, InventoryStack> bySlot(InventoryContents contents) {
            TreeMap<Integer, InventoryStack> values = new TreeMap<>();
            for (InventoryStack stack : contents.stacks()) {
                if (values.put(stack.slot(), stack) != null) {
                    throw new IllegalArgumentException("duplicate pot source slot");
                }
            }
            return values;
        }

        private static boolean sameVariant(InventoryStack left, InventoryStack right) {
            return left.itemId().equals(right.itemId())
                    && left.stackFingerprintSha256().equals(right.stackFingerprintSha256())
                    && BlockEntityPayloadBridge.canonicalTagSha256(left.canonicalItemTag())
                            .equals(BlockEntityPayloadBridge.canonicalTagSha256(
                                    right.canonicalItemTag()));
        }
    }

    /** Deterministic one-pending reference journal for pot restart/fault fixtures. */
    public static final class InMemoryDecoratedPotJournal implements DecoratedPotJournal {
        private PotPendingIntent pending;
        private final ArrayList<PotTransferReceipt> receipts = new ArrayList<>();

        @Override
        public synchronized Optional<PotPendingIntent> pending() {
            return Optional.ofNullable(pending);
        }

        @Override
        public synchronized void persist(PotPendingIntent intent) {
            Objects.requireNonNull(intent, "intent");
            if (pending != null && !pending.equals(intent)) {
                throw new IllegalStateException("one pending pot intent is already present");
            }
            pending = intent;
        }

        @Override
        public synchronized void commit(PotTransferReceipt receipt) {
            Objects.requireNonNull(receipt, "receipt");
            if (pending == null || !pending.contentUnit().equals(receipt.contentUnit())
                    || !pending.operationId().equals(receipt.operationId())
                    || !pending.targetBefore().equals(receipt.targetBefore())
                    || !pending.expected().equals(receipt.expected())
                    || !pending.sourceTransfers().equals(receipt.sourceTransfers())
                    || pending.debitRequired() != receipt.debitRequired()) {
                throw new IllegalStateException("pending pot receipt fence mismatch");
            }
            for (PotTransferReceipt existing : receipts) {
                if (existing.contentUnit().equals(receipt.contentUnit())) {
                    if (!existing.equals(receipt)) throw new IllegalStateException("pot receipt collision");
                    pending = null;
                    return;
                }
            }
            receipts.add(receipt);
            pending = null;
        }

        @Override
        public synchronized List<PotTransferReceipt> receipts() {
            return List.copyOf(receipts);
        }
    }
}
