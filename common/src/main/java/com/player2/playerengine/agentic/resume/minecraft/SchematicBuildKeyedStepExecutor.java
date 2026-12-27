package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.tasks.base.Task;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Final task-facing child capability for an installed schematic root.
 *
 * <p>There is intentionally no public authority/root constructor, journal implementation,
 * result factory, or receipt factory. Recovery admission creates the private server binding in
 * this package after selecting the authenticated checkpoint CAS root. Tasks receive only a
 * {@link Bound} and may provide an exact {@link ChildKey} plus a physical {@link Task}.</p>
 */
public final class SchematicBuildKeyedStepExecutor {
    private static final Object SERVER_SEAL = new Object();

    /** Null only for the public compile-time incomplete placeholder. */
    private final ServerTemplate template;

    private SchematicBuildKeyedStepExecutor(ServerTemplate template) {
        this.template = template;
    }

    /** A non-authoritative placeholder used by old source seams; registry admission rejects it. */
    public static SchematicBuildKeyedStepExecutor incomplete() {
        return new SchematicBuildKeyedStepExecutor(null);
    }

    /**
     * Server-recovery-only factory. Package visibility is deliberate: command/task callers cannot
     * mint a server capability or choose a journal/reconciler. The registry checks the private
     * seal/concrete final type through {@link #isServerOwnedCapability()}.
     */
    static SchematicBuildKeyedStepExecutor serverOwned(ServerTemplate template) {
        Objects.requireNonNull(template, "server template");
        if (template.generation.seal != SERVER_SEAL) {
            throw new IllegalArgumentException("schematic server seal drift");
        }
        return new SchematicBuildKeyedStepExecutor(template);
    }

    /** Server-recovery-only template construction after checkpoint CAS binding. */
    static ServerTemplate serverTemplate(
            CheckpointJournal journal,
            LiveReconciler reconciler,
            EffectReceiptProvider receipts
    ) {
        return new ServerTemplate(new ServerGeneration(journal, reconciler, receipts), null);
    }

    /** Package-private registry gate; there is no public marker/default override to forge. */
    boolean isServerOwnedCapability() {
        return template != null && template.generation.seal == SERVER_SEAL;
    }

    /**
     * Binds a ticket/checkpoint authority already created by recovery admission. This method is
     * package-private so a caller cannot construct an authority and then bind it. The returned
     * task-facing object contains only opaque private binding state.
     */
    Bound bindServer(ServerBinding binding) {
        Objects.requireNonNull(binding, "server binding");
        if (!isServerOwnedCapability() || binding.template != template) {
            throw new IllegalArgumentException("schematic server binding ownership drift");
        }
        return new Bound(this, binding);
    }

    /**
     * Compatibility seam for the pre-A2 task shape. It carries no authority and can neither open
     * a child nor submit an effect. The central task integrator must use the bound overload above.
     */
    @Deprecated
    public Bound bind(UUID operationId, String stepId, UUID attemptId) {
        return Bound.unbound(this, operationId, stepId, attemptId);
    }

    /** Root replacement is not a schematic child operation; this compile seam fails closed. */
    @Deprecated
    public StepExecution submitKeyed(
            UUID operationId,
            String stepId,
            UUID attemptId,
            String stepKind,
            Task task,
            RollbackPolicy rollbackPolicy,
            Consumer<DurableStepOutcome> onComplete
    ) {
        throw unavailable("schematic_root_replacing_submit_removed");
    }

    /** @deprecated use {@link Bound#openChild(ChildKey, Task)}. */
    @Deprecated
    public StepExecution submitKeyedChild(
            UUID operationId,
            String stepId,
            UUID attemptId,
            String stepKind,
            Task task,
            RollbackPolicy rollbackPolicy,
            Consumer<DurableStepOutcome> onComplete
    ) {
        return submitKeyed(operationId, stepId, attemptId, stepKind, task,
                rollbackPolicy, onComplete);
    }

    static UnsupportedOperationException unavailable(String reason) {
        return new UnsupportedOperationException(RecoverySchema.requireToken(reason, "reason"));
    }

    /** Recovery-owned journal; package-private to keep task callers from implementing it. */
    interface CheckpointJournal {
        CompletionStage<JournalResult> begin(ChildIntent intent);
        CompletionStage<JournalResult> settle(ChildReceipt receipt);
        CompletionStage<JournalResult> reconcile(ChildObservation observation);
        CompletionStage<JournalResult> settleTerminalUnknown(
                ChildIntent intent, String terminalStatus, String terminalReason);
    }

    /** Recovery-owned live observation source; package-private and admission-bound. */
    interface LiveReconciler {
        CompletionStage<ChildObservation> observe(ChildIntent intent);
    }

    /** Trusted executor adapter evidence source; package-private and not task-implementable. */
    interface EffectReceiptProvider {
        ChildReceipt receiptFor(ChildIntent intent);
    }

    /** Immutable server-start binding of the only durable journal/live/effect authorities. */
    static final class ServerTemplate {
        private final ServerGeneration generation;
        private final SchematicBuildCheckpointAuthority authority;
        private final CheckpointJournal journal;
        private final LiveReconciler reconciler;
        private final EffectReceiptProvider receipts;

        private ServerTemplate(
                ServerGeneration generation,
                SchematicBuildCheckpointAuthority authority
        ) {
            this.generation = Objects.requireNonNull(generation, "server generation");
            this.authority = authority;
            this.journal = generation.journal;
            this.reconciler = generation.reconciler;
            this.receipts = generation.receipts;
        }

        /** Binds the exact authority that will issue grants for this server generation. */
        ServerTemplate withAuthority(SchematicBuildCheckpointAuthority authority) {
            Objects.requireNonNull(authority, "checkpoint authority");
            if (!authority.isBoundToServerGeneration(generation)) {
                throw new IllegalArgumentException("checkpoint authority generation drift");
            }
            if (!generation.bindAuthority(authority)) {
                throw new IllegalArgumentException("checkpoint authority owner drift");
            }
            return new ServerTemplate(generation, authority);
        }

        ServerGeneration serverGeneration() { return generation; }
    }

    /** Private-sealed server-start generation; components cannot be swapped under one token. */
    /**
     * Opaque server-start generation token.  The type is public only so the checkpoint authority
     * can require an unforgeable parameter; its constructor and all state are private, and recovery
     * emits instances only from {@link #serverTemplate(CheckpointJournal, LiveReconciler,
     * EffectReceiptProvider)}.
     */
    public static final class ServerGeneration {
        private final Object seal = SERVER_SEAL;
        private final CheckpointJournal journal;
        private final LiveReconciler reconciler;
        private final EffectReceiptProvider receipts;
        private SchematicBuildCheckpointAuthority authorityOwner;

        private ServerGeneration(
                CheckpointJournal journal,
                LiveReconciler reconciler,
                EffectReceiptProvider receipts
        ) {
            this.journal = Objects.requireNonNull(journal, "checkpoint journal");
            this.reconciler = Objects.requireNonNull(reconciler, "live reconciler");
            this.receipts = Objects.requireNonNull(receipts, "effect receipt provider");
        }

        private boolean matches(
                CheckpointJournal journal,
                LiveReconciler reconciler,
                EffectReceiptProvider receipts
        ) {
            return seal == SERVER_SEAL && this.journal == journal
                    && this.reconciler == reconciler && this.receipts == receipts;
        }

        private synchronized boolean bindAuthority(SchematicBuildCheckpointAuthority authority) {
            if (authorityOwner == null) {
                authorityOwner = authority;
                return true;
            }
            return authorityOwner == authority;
        }
    }

    /** Exact retained ticket/checkpoint identity, created only by recovery admission. */
    static final class ServerBinding {
        private final ServerTemplate template;
        private final SchematicBuildCheckpointAuthority.CASGrant casGrant;
        private final UUID operationId;
        private final UUID executionId;
        private final UUID checkpointId;
        private final long checkpointRevision;

        private ServerBinding(
                ServerTemplate template,
                SchematicBuildCheckpointAuthority.CASGrant casGrant
        ) {
            this.template = Objects.requireNonNull(template, "server template");
            this.casGrant = Objects.requireNonNull(casGrant, "CAS grant");
            this.operationId = RecoveryIds.require(casGrant.operationId(), "binding operationId");
            this.executionId = RecoveryIds.require(casGrant.executionId(), "binding executionId");
            this.checkpointId = RecoveryIds.require(casGrant.checkpointId(), "binding checkpointId");
            this.checkpointRevision = casGrant.publishedRevision();
            if (!casGrant.matches(operationId, executionId, checkpointId, checkpointRevision)) {
                throw new IllegalArgumentException("CAS grant identity drift");
            }
            if (template.authority == null
                    || !casGrant.matchesServerBinding(template.authority, template.generation)
                    || !template.generation.matches(template.journal, template.reconciler,
                    template.receipts)) {
                throw new IllegalArgumentException("CAS grant server binding drift");
            }
        }

        static ServerBinding afterCheckpointCas(
                ServerTemplate template,
                SchematicBuildCheckpointAuthority.CASGrant casGrant
        ) {
            return new ServerBinding(template, casGrant);
        }

        private boolean matches(ChildKey key) {
            return operationId.equals(key.operationId()) && executionId.equals(key.executionId());
        }
    }

    /** Task-facing bound object; its authority/journal fields are private and immutable. */
    public static final class Bound {
        private final SchematicBuildKeyedStepExecutor owner;
        private final ServerBinding binding;
        private final UUID legacyOperationId;
        private final String legacyStepId;
        private final UUID legacyAttemptId;
        /** Exact selected child identity; step kind is part of the fence, not display metadata. */
        private final ChildKey selectedChildKey;

        private Bound(SchematicBuildKeyedStepExecutor owner, ServerBinding binding) {
            this(owner, binding, null, null, null);
        }

        private Bound(
                SchematicBuildKeyedStepExecutor owner,
                ServerBinding binding,
                String stepId,
                UUID attemptId,
                String stepKind
        ) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.binding = Objects.requireNonNull(binding, "binding");
            this.legacyOperationId = binding.operationId;
            this.legacyStepId = stepId;
            this.legacyAttemptId = attemptId;
            this.selectedChildKey = stepId == null ? null : new ChildKey(
                    binding.operationId, binding.executionId, stepId, attemptId, stepKind);
        }

        private Bound(
                SchematicBuildKeyedStepExecutor owner,
                UUID operationId,
                String stepId,
                UUID attemptId
        ) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.binding = null;
            this.legacyOperationId = RecoveryIds.require(operationId, "operationId");
            this.legacyStepId = RecoverySchema.requireStepId(stepId, "stepId");
            this.legacyAttemptId = RecoveryIds.require(attemptId, "attemptId");
            this.selectedChildKey = null;
        }

        private static Bound unbound(
                SchematicBuildKeyedStepExecutor owner,
                UUID operationId,
                String stepId,
                UUID attemptId
        ) {
            return new Bound(owner, operationId, stepId, attemptId);
        }

        public UUID operationId() { return binding != null ? binding.operationId : legacyOperationId; }
        /** Exact execution identity authenticated by the installed checkpoint grant. */
        public UUID executionId() { return binding == null ? null : binding.executionId; }
        public String stepId() { return legacyStepId; }
        public UUID attemptId() { return legacyAttemptId; }
        public String stepKind() { return selectedChildKey == null ? null : selectedChildKey.stepKind(); }
        /** Recovery-package diagnostic only; task callers do not receive a public auth marker. */
        boolean authenticated() { return binding != null; }

        /** Builds an exact key using the bound ticket execution identity. */
        public ChildKey childKey(String stepId, UUID attemptId, String stepKind) {
            if (binding == null) throw unavailable("schematic_child_authority_not_bound");
            ChildKey requested = new ChildKey(binding.operationId, binding.executionId,
                    stepId, attemptId, stepKind);
            if (selectedChildKey != null && !selectedChildKey.equals(requested)) {
                throw new IllegalArgumentException("schematic child key drift");
            }
            return requested;
        }

        /**
         * Narrows a ticket-bound capability to one exact durable child. The key is the only
         * caller-supplied identity; journal/live/effect authorities remain the private binding.
         */
        public Bound forChild(ChildKey key) {
            if (binding == null) throw unavailable("schematic_child_authority_not_bound");
            Objects.requireNonNull(key, "child key");
            if (!binding.matches(key)
                    || (selectedChildKey != null && !selectedChildKey.equals(key))) {
                throw new IllegalArgumentException("schematic child key drift");
            }
            return new Bound(owner, binding, key.stepId(), key.attemptId(), key.stepKind());
        }

        /** Opens the only task-facing child path. */
        public RootOwnedChild openChild(ChildKey key, Task task) {
            if (binding == null) throw unavailable("schematic_child_authority_not_bound");
            Objects.requireNonNull(key, "child key");
            if (!binding.matches(key)
                    || (selectedChildKey != null && !selectedChildKey.equals(key))) {
                throw new IllegalArgumentException("schematic child key drift");
            }
            return RootOwnedChild.open(binding, key, Objects.requireNonNull(task, "task"));
        }

        /** @deprecated root replacement is not a schematic child operation. */
        @Deprecated
        public StepExecution submit(
                String stepKind,
                Task task,
                RollbackPolicy rollbackPolicy,
                Consumer<DurableStepOutcome> onComplete
        ) {
            throw unavailable("schematic_root_replacing_submit_removed");
        }
    }

    /** The exact semantic child key callers are allowed to provide. */
    public record ChildKey(
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            String stepKind
    ) {
        public ChildKey {
            operationId = RecoveryIds.require(operationId, "child operationId");
            executionId = RecoveryIds.require(executionId, "child executionId");
            stepId = RecoverySchema.requireStepId(stepId, "child stepId");
            attemptId = RecoveryIds.require(attemptId, "child attemptId");
            stepKind = RecoverySchema.requireToken(stepKind, "child stepKind");
        }

        /** Compile-only legacy constructor; it fails closed at runtime. */
        @Deprecated
        public ChildKey(UUID operationId, String stepId, UUID attemptId) {
            this(operationId, attemptId, stepId, attemptId, "legacy_child_kind");
            throw new IllegalArgumentException("authenticated child execution/kind required");
        }
    }

    /** Opaque deterministic intent projection. No public constructor or factory exists. */
    public static final class ChildIntent {
        private final ServerBinding binding;
        private final ChildKey key;
        private final UUID intentId;
        private final UUID receiptId;

        private ChildIntent(ServerBinding binding, ChildKey key, UUID intentId, UUID receiptId) {
            this.binding = binding;
            this.key = key;
            this.intentId = intentId;
            this.receiptId = receiptId;
        }

        private static ChildIntent forBinding(ServerBinding binding, ChildKey key) {
            String operation = key.operationId().toString();
            String execution = key.executionId().toString();
            String step = key.stepId();
            String attempt = key.attemptId().toString();
            String kind = key.stepKind();
            String checkpoint = binding.checkpointId.toString();
            String revision = Long.toString(binding.checkpointRevision);
            return new ChildIntent(binding, key,
                    RecoveryIds.semanticId("playerengine:schematic-child-intent", operation,
                            execution, step, attempt, kind, checkpoint, revision),
                    RecoveryIds.semanticId("playerengine:schematic-child-receipt", operation,
                            execution, step, attempt, kind, checkpoint, revision));
        }

        public ChildKey key() { return key; }
        public String stepKind() { return key.stepKind(); }
        public UUID operationId() { return key.operationId(); }
        public UUID executionId() { return key.executionId(); }
        public UUID intentId() { return intentId; }
        public UUID receiptId() { return receiptId; }
        /** Package-private grant identity used by the runtime journal's CAS authentication. */
        UUID checkpointId() { return binding.checkpointId; }
        /** Package-private grant revision used by the runtime journal's CAS authentication. */
        long checkpointRevision() { return binding.checkpointRevision; }
    }

    public enum ReceiptKind { EFFECT_APPLIED, EFFECT_NOT_APPLIED, EFFECT_UNKNOWN }

    /** Opaque receipt minted only by the trusted adapter evidence provider. */
    public static final class ChildReceipt {
        private final ChildIntent intent;
        private final ReceiptKind kind;
        private final ResourceReceipt evidence;

        private ChildReceipt(ChildIntent intent, ReceiptKind kind, ResourceReceipt evidence) {
            this.intent = Objects.requireNonNull(intent, "receipt intent");
            this.kind = Objects.requireNonNull(kind, "receipt kind");
            this.evidence = evidence;
            if (evidence != null && (!evidence.stepId().equals(intent.key.stepId())
                    || !evidence.attemptId().equals(intent.key.attemptId()))) {
                throw new IllegalArgumentException("receipt evidence identity drift");
            }
            if (kind != ReceiptKind.EFFECT_APPLIED && evidence != null) {
                throw new IllegalArgumentException("non-applied receipt carries effect evidence");
            }
        }

        static ChildReceipt fromTrustedProvider(ChildIntent intent, ReceiptKind kind) {
            return new ChildReceipt(intent, kind, null);
        }

        static ChildReceipt fromTrustedProvider(
                ChildIntent intent, ReceiptKind kind, ResourceReceipt evidence) {
            return new ChildReceipt(intent, kind, evidence);
        }

        ChildIntent intent() { return intent; }
        ChildKey key() { return intent.key(); }
        ReceiptKind kind() { return kind; }
        ResourceReceipt evidence() { return evidence; }
    }

    public enum ObservationKind { EFFECT_APPLIED, EFFECT_NOT_APPLIED, EFFECT_UNKNOWN }

    /** Opaque live evidence minted only by the bound live reconciler. */
    public static final class ChildObservation {
        private final ChildIntent intent;
        private final ObservationKind kind;
        private final ResourceReceipt evidence;

        private ChildObservation(ChildIntent intent, ObservationKind kind, ResourceReceipt evidence) {
            this.intent = Objects.requireNonNull(intent, "observation intent");
            this.kind = Objects.requireNonNull(kind, "observation kind");
            this.evidence = evidence;
            if (evidence != null && (!evidence.stepId().equals(intent.key.stepId())
                    || !evidence.attemptId().equals(intent.key.attemptId()))) {
                throw new IllegalArgumentException("live evidence identity drift");
            }
            if (kind != ObservationKind.EFFECT_APPLIED && evidence != null) {
                throw new IllegalArgumentException("non-applied live evidence carries receipt");
            }
        }

        static ChildObservation fromLive(ChildIntent intent, ObservationKind kind) {
            return new ChildObservation(intent, kind, null);
        }

        static ChildObservation fromLive(
                ChildIntent intent, ObservationKind kind, ResourceReceipt evidence) {
            return new ChildObservation(intent, kind, evidence);
        }

        ChildIntent intent() { return intent; }
        ChildKey key() { return intent.key(); }
        ObservationKind kind() { return kind; }
        ResourceReceipt evidence() { return evidence; }
    }

    public enum Status { ACKNOWLEDGED, RETRY, REJECTED }
    public enum Resolution {
        INTENT_ACKNOWLEDGED,
        RECONCILE_REQUIRED,
        /** Live custody proved the old intent never applied, so the same child may run. */
        EFFECT_NOT_APPLIED,
        /** The quiesced child stayed indeterminate and was durably closed without effect credit. */
        TERMINAL_UNRESOLVED,
        SETTLED
    }

    public enum Reason {
        NONE("none"),
        INTENT_PERSIST_FAILED("child_intent_persist_failed"),
        RECEIPT_PERSIST_FAILED("child_receipt_persist_failed"),
        RECONCILE_FAILED("child_reconcile_failed"),
        TERMINAL_SETTLEMENT_FAILED("child_terminal_settlement_failed"),
        AUTHORITY_DRIFT("child_authority_drift"),
        STATE_CONFLICT("child_state_conflict"),
        EFFECT_EVIDENCE_MISSING("child_effect_evidence_missing");

        private final String token;
        Reason(String token) { this.token = token; }
        public String token() { return token; }
    }

    /** Opaque journal response; callers may inspect it but cannot mint one. */
    public static final class JournalResult {
        private final ServerBinding binding;
        private final ChildKey key;
        private final UUID intentId;
        private final UUID receiptId;
        private final Status status;
        private final Resolution resolution;
        private final Reason reason;

        private JournalResult(
                ServerBinding binding,
                ChildKey key,
                UUID intentId,
                UUID receiptId,
                Status status,
                Resolution resolution,
                Reason reason
        ) {
            this.binding = Objects.requireNonNull(binding, "journal binding");
            this.key = Objects.requireNonNull(key, "journal key");
            this.intentId = RecoveryIds.require(intentId, "journal intentId");
            this.receiptId = RecoveryIds.require(receiptId, "journal receiptId");
            this.status = Objects.requireNonNull(status, "journal status");
            this.resolution = Objects.requireNonNull(resolution, "journal resolution");
            this.reason = Objects.requireNonNull(reason, "journal reason");
            if (status != Status.ACKNOWLEDGED && resolution == Resolution.INTENT_ACKNOWLEDGED) {
                throw new IllegalArgumentException("non-acknowledged result cannot authorize intent");
            }
        }

        static JournalResult acknowledge(ChildIntent intent, Resolution resolution) {
            return new JournalResult(intent.binding, intent.key, intent.intentId, intent.receiptId,
                    Status.ACKNOWLEDGED, resolution, Reason.NONE);
        }

        static JournalResult retry(ChildIntent intent, Reason reason) {
            return new JournalResult(intent.binding, intent.key, intent.intentId, intent.receiptId,
                    Status.RETRY, Resolution.RECONCILE_REQUIRED,
                    reason == Reason.NONE ? Reason.RECEIPT_PERSIST_FAILED : reason);
        }

        static JournalResult rejected(ChildIntent intent, Reason reason) {
            return new JournalResult(intent.binding, intent.key, intent.intentId, intent.receiptId,
                    Status.REJECTED, Resolution.RECONCILE_REQUIRED,
                    reason == Reason.NONE ? Reason.STATE_CONFLICT : reason);
        }

        private boolean authenticFor(ChildIntent intent) {
            return intent != null && binding == intent.binding && key.equals(intent.key)
                    && intentId.equals(intent.intentId) && receiptId.equals(intent.receiptId)
                    && binding.checkpointId.equals(intent.binding.checkpointId)
                    && binding.checkpointRevision == intent.binding.checkpointRevision;
        }

        public Status status() { return status; }
        public Resolution resolution() { return resolution; }
        public Reason reason() { return reason; }
        public boolean acknowledged() { return status == Status.ACKNOWLEDGED; }
        public String reasonToken() { return reason.token(); }
    }

    /** Root-owned child with an explicit monotonic asynchronous FSM. */
    public static final class RootOwnedChild {
        private final ServerBinding binding;
        private final ChildIntent intent;
        private final Task task;
        private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
        private Pending pending;

        private RootOwnedChild(ServerBinding binding, ChildIntent intent, Task task) {
            this.binding = Objects.requireNonNull(binding, "child binding");
            this.intent = Objects.requireNonNull(intent, "child intent");
            this.task = Objects.requireNonNull(task, "child task");
        }

        private static RootOwnedChild open(ServerBinding binding, ChildKey key, Task task) {
            return new RootOwnedChild(binding, ChildIntent.forBinding(binding, key), task);
        }

        public ChildKey key() { return intent.key(); }
        public ChildIntent intent() { return intent; }
        public State state() { return state.get(); }
        public boolean effectMayRun() { return state.get() == State.IN_FLIGHT; }

        public Task taskForEffect() {
            if (!effectMayRun()) {
                throw new IllegalStateException("child effect has not crossed its durable fence");
            }
            return task;
        }

        /** NEW -> BEGIN_PENDING -> AUTHORIZED, with identical calls sharing one stage. */
        public synchronized CompletionStage<JournalResult> begin() {
            State current = state.get();
            if (current == State.AUTHORIZED || current == State.IN_FLIGHT
                    || current == State.SETTLE_PENDING) {
                return completed(JournalResult.acknowledge(intent, Resolution.INTENT_ACKNOWLEDGED));
            }
            if (current == State.RECONCILE_PENDING) {
                return pending == null
                        ? completed(JournalResult.acknowledge(intent, Resolution.RECONCILE_REQUIRED))
                        : pending.stage;
            }
            if (current == State.SETTLED) return completed(JournalResult.acknowledge(intent, Resolution.SETTLED));
            if (current == State.REJECTED) return completed(JournalResult.rejected(intent, Reason.STATE_CONFLICT));
            if (current == State.BEGIN_PENDING) return pendingStage();
            state.set(State.BEGIN_PENDING);
            CompletableFuture<JournalResult> result = new CompletableFuture<>();
            pending = Pending.begin(result);
            invoke(result, () -> binding.template.journal.begin(intent));
            return result;
        }

        /** AUTHORIZED -> IN_FLIGHT; no controller/root replacement occurs here. */
        public synchronized boolean markEffectStarted() {
            return state.compareAndSet(State.AUTHORIZED, State.IN_FLIGHT);
        }

        /**
         * Fences physical task quiescence before an ambiguous effect may be reconciled.  A live
         * observation is never allowed to race an in-flight task or a pending receipt CAS.
         */
        public synchronized boolean markEffectQuiesced() {
            return state.compareAndSet(State.IN_FLIGHT, State.RECONCILE_PENDING);
        }

        /**
         * Settles only when the trusted adapter reports a typed effect receipt. Missing/non-live
         * evidence is fail-closed and immediately enters reconciliation; callers cannot pass an
         * EFFECT_APPLIED token.
         */
        public synchronized CompletionStage<JournalResult> settle() {
            State current = state.get();
            if (current == State.SETTLED) {
                return completed(JournalResult.acknowledge(intent, Resolution.SETTLED));
            }
            // Coalesce before touching the trusted receipt provider.  A delayed journal callback
            // owns the one settle future; a second caller cannot query a different receipt or
            // issue a second durable CAS while that future is unresolved.
            if (current == State.SETTLE_PENDING) {
                return pendingStage();
            }
            if (current != State.IN_FLIGHT) {
                return completed(conflict());
            }
            ChildReceipt receipt;
            try {
                receipt = binding.template.receipts.receiptFor(intent);
            } catch (RuntimeException unavailable) {
                state.set(State.RECONCILE_PENDING);
                pending = null;
                return completed(JournalResult.rejected(intent, Reason.EFFECT_EVIDENCE_MISSING));
            }
            if (receipt == null) {
                state.set(State.RECONCILE_PENDING);
                pending = null;
                return completed(JournalResult.rejected(intent, Reason.EFFECT_EVIDENCE_MISSING));
            }
            try {
                return settleTrusted(receipt);
            } catch (RuntimeException invalid) {
                // A provider cannot turn a malformed/mismatched receipt into terminal authority.
                // The physical effect has returned, so this path is already quiesced for live
                // reconciliation.
                state.set(State.RECONCILE_PENDING);
                pending = null;
                return completed(JournalResult.rejected(intent, Reason.AUTHORITY_DRIFT));
            }
        }

        /** Package-private trusted adapter seam used by server recovery tests/providers. */
        synchronized CompletionStage<JournalResult> settleTrusted(ChildReceipt receipt) {
            State current = state.get();
            if (current == State.SETTLED) return completed(JournalResult.acknowledge(intent, Resolution.SETTLED));
            if (current == State.SETTLE_PENDING) {
                return pending != null && pending.matches(receipt)
                        ? pending.stage : completed(conflict());
            }
            if (current != State.IN_FLIGHT) {
                return completed(conflict());
            }
            try {
                validateReceipt(receipt);
            } catch (RuntimeException invalid) {
                state.set(State.RECONCILE_PENDING);
                pending = null;
                return completed(JournalResult.rejected(intent, Reason.AUTHORITY_DRIFT));
            }
            state.set(State.SETTLE_PENDING);
            CompletableFuture<JournalResult> result = new CompletableFuture<>();
            pending = Pending.settle(receipt, result);
            invoke(result, () -> binding.template.journal.settle(receipt));
            return result;
        }

        /** Bound live observation -> journal reconciliation. */
        public synchronized CompletionStage<JournalResult> reconcile() {
            State current = state.get();
            if (current == State.SETTLED) return completed(JournalResult.acknowledge(intent, Resolution.SETTLED));
            if (current == State.RECONCILE_PENDING && pending != null) return pending.stage;
            if (current != State.RECONCILE_PENDING) {
                return completed(conflict());
            }
            state.set(State.RECONCILE_PENDING);
            CompletableFuture<JournalResult> result = new CompletableFuture<>();
            pending = Pending.reconcile(result);
            try {
                CompletionStage<ChildObservation> observed = Objects.requireNonNull(
                        binding.template.reconciler.observe(intent), "live observation stage");
                observed.whenComplete((observation, failure) -> {
                    if (failure != null || observation == null) {
                        finish(result, null, failure);
                        return;
                    }
                    try {
                        validateObservation(observation);
                        binding.template.journal.reconcile(observation).whenComplete(
                                (value, error) -> finish(result, value, error));
                    } catch (RuntimeException invalid) {
                        finish(result, null, invalid);
                    }
                });
            } catch (RuntimeException failure) {
                finish(result, null, failure);
            }
            return result;
        }

        /**
         * Durably closes a quiesced child whose live effect remains indeterminate at terminal
         * shutdown. This records no applied receipt and is available only after ordinary
         * reconciliation owns the child.
         */
        public synchronized CompletionStage<JournalResult> settleTerminalUnknown(
                String terminalStatus, String terminalReason) {
            terminalStatus = RecoverySchema.requireToken(
                    terminalStatus, "schematic child terminal status");
            terminalReason = RecoverySchema.requireToken(
                    terminalReason, "schematic child terminal reason");
            State current = state.get();
            if (current == State.SETTLED) {
                return completed(JournalResult.acknowledge(intent, Resolution.SETTLED));
            }
            if (current == State.SETTLE_PENDING) return pendingStage();
            if (current == State.RECONCILE_PENDING && pending != null) return pending.stage;
            if (current != State.RECONCILE_PENDING) return completed(conflict());
            state.set(State.SETTLE_PENDING);
            CompletableFuture<JournalResult> result = new CompletableFuture<>();
            pending = Pending.terminal(result);
            String frozenStatus = terminalStatus;
            String frozenReason = terminalReason;
            invoke(result, () -> binding.template.journal.settleTerminalUnknown(
                    intent, frozenStatus, frozenReason));
            return result;
        }

        private void invoke(CompletableFuture<JournalResult> result, JournalCall call) {
            try {
                CompletionStage<JournalResult> stage = Objects.requireNonNull(call.call(), "journal stage");
                stage.whenComplete((value, failure) -> finish(result, value, failure));
            } catch (RuntimeException failure) {
                finish(result, null, failure);
            }
        }

        private void finish(CompletableFuture<JournalResult> result,
                            JournalResult value, Throwable failure) {
            synchronized (this) {
                Pending current = pending;
                if (current == null || current.stage != result) {
                    // Duplicate/late callbacks are ignored and can never regress SETTLED.
                    return;
                }
                if (state.get() == State.SETTLED) {
                    pending = null;
                    result.complete(JournalResult.acknowledge(intent, Resolution.SETTLED));
                    return;
                }
                if (failure != null || value == null) {
                    finishFailure(current, result);
                    return;
                }
                if (!value.authenticFor(intent)) {
                    state.set(State.REJECTED);
                    pending = null;
                    result.complete(JournalResult.rejected(intent, Reason.AUTHORITY_DRIFT));
                    return;
                }
                pending = null;
                if (value.status == Status.ACKNOWLEDGED
                        && (value.resolution == Resolution.SETTLED
                        || value.resolution == Resolution.TERMINAL_UNRESOLVED)) {
                    state.set(State.SETTLED);
                } else if (current.kind == PendingKind.BEGIN
                        && value.status == Status.ACKNOWLEDGED
                        && value.resolution == Resolution.INTENT_ACKNOWLEDGED) {
                    state.set(State.AUTHORIZED);
                } else if (current.kind == PendingKind.BEGIN
                        && value.status == Status.ACKNOWLEDGED
                        && value.resolution == Resolution.RECONCILE_REQUIRED) {
                    state.set(State.RECONCILE_PENDING);
                } else if (current.kind == PendingKind.RECONCILE
                        && value.status == Status.ACKNOWLEDGED
                        && value.resolution == Resolution.EFFECT_NOT_APPLIED) {
                    state.set(State.AUTHORIZED);
                } else if (value.status == Status.RETRY) {
                    // A settle retry/exception must remain reconcile-owned, not SETTLE_PENDING
                    // with no future. BEGIN can retry from NEW as before.
                    state.set(current.kind == PendingKind.BEGIN
                            ? State.NEW : State.RECONCILE_PENDING);
                } else if (value.status == Status.REJECTED) {
                    state.set(current.kind == PendingKind.BEGIN
                            ? State.REJECTED : State.RECONCILE_PENDING);
                } else {
                    state.set(State.RECONCILE_PENDING);
                }
                result.complete(value);
            }
        }

        private void finishFailure(Pending current, CompletableFuture<JournalResult> result) {
            pending = null;
            state.set(current.kind == PendingKind.BEGIN ? State.NEW : State.RECONCILE_PENDING);
            result.complete(JournalResult.retry(intent, current.kind == PendingKind.BEGIN
                    ? Reason.INTENT_PERSIST_FAILED : current.kind == PendingKind.RECONCILE
                    ? Reason.RECONCILE_FAILED : current.kind == PendingKind.TERMINAL
                    ? Reason.TERMINAL_SETTLEMENT_FAILED : Reason.RECEIPT_PERSIST_FAILED));
        }

        private CompletionStage<JournalResult> pendingStage() {
            return pending == null ? completed(conflict()) : pending.stage;
        }

        private JournalResult conflict() { return JournalResult.rejected(intent, Reason.STATE_CONFLICT); }

        private void validateReceipt(ChildReceipt receipt) {
            Objects.requireNonNull(receipt, "child receipt");
            if (receipt.intent != intent && !sameIntent(receipt.intent)) {
                throw new IllegalArgumentException("child receipt identity drift");
            }
        }

        private void validateObservation(ChildObservation observation) {
            Objects.requireNonNull(observation, "child observation");
            if (observation.intent != intent && !sameIntent(observation.intent)) {
                throw new IllegalArgumentException("child observation identity drift");
            }
        }

        private boolean sameIntent(ChildIntent other) {
            return other != null && binding == other.binding && intent.key.equals(other.key)
                    && intent.intentId.equals(other.intentId)
                    && intent.receiptId.equals(other.receiptId);
        }

        private static CompletionStage<JournalResult> completed(JournalResult result) {
            return CompletableFuture.completedFuture(result);
        }

        @FunctionalInterface private interface JournalCall { CompletionStage<JournalResult> call(); }
        private enum PendingKind { BEGIN, SETTLE, RECONCILE, TERMINAL }
        private record Pending(PendingKind kind, ChildReceipt receipt,
                               CompletableFuture<JournalResult> stage) {
            static Pending begin(CompletableFuture<JournalResult> stage) {
                return new Pending(PendingKind.BEGIN, null, stage);
            }
            static Pending settle(ChildReceipt receipt, CompletableFuture<JournalResult> stage) {
                return new Pending(PendingKind.SETTLE, receipt, stage);
            }
            static Pending reconcile(CompletableFuture<JournalResult> stage) {
                return new Pending(PendingKind.RECONCILE, null, stage);
            }
            static Pending terminal(CompletableFuture<JournalResult> stage) {
                return new Pending(PendingKind.TERMINAL, null, stage);
            }
            boolean matches(ChildReceipt value) { return receipt == value; }
        }
    }

    public enum State {
        NEW, BEGIN_PENDING, AUTHORIZED, IN_FLIGHT, SETTLE_PENDING,
        RECONCILE_PENDING, SETTLED, REJECTED
    }
}
