package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Narrow task-side seam for the durable schematic bridge.
 *
 * <p>The current schematic task may remain unaware of this interface while the runtime is landed.
 * The later task integrator must implement the capture and live-observation methods below (or
 * provide an adapter on the exact root) before direct retained reattachment can execute effects.
 * Its factory must use the supplied {@link SchematicBuildCheckpointAuthority.Bound}; a no-op
 * checkpoint callback is not an admissible substitute for the durable ticket CAS.
 */
public interface SchematicBuildRecoveryTask {

    String PLACEMENT_RUNTIME_KEY = "schematic_placement_runtime";

    /** Publishes the root overlay through the installed runtime's authenticated ticket CAS. */
    interface CheckpointPublisher {
        java.util.concurrent.CompletionStage<Boolean> publish();
        boolean permitsEffects();
    }

    default void bindSchematicCheckpointPublisher(CheckpointPublisher publisher) { }

    /** One bounded field replaces final_observed while retaining its exact digest authority. */
    record PlacementRuntimeState(String finalObserved, String obstruction) {
        public PlacementRuntimeState {
            finalObserved = RecoverySchema.requireSha256(finalObserved, "placement observed digest");
            if (obstruction == null || !obstruction.matches(
                    "placement_obstruction:[0-9]{1,5}:(-1|[0-9]{1,19}):(true|false)")) {
                throw new IllegalArgumentException("invalid placement runtime state");
            }
            String[] fields = obstruction.substring("placement_obstruction:".length()).split(":");
            if (Long.parseLong(fields[0]) > 60_000L || Long.parseLong(fields[1]) < -1L) {
                throw new IllegalArgumentException("invalid placement runtime budget");
            }
        }

        public TypedValue.TokenValue encoded() {
            return new TypedValue.TokenValue("v1:" + finalObserved + ":" + obstruction);
        }

        public static java.util.Optional<PlacementRuntimeState> read(Map<String, TypedValue> state) {
            TypedValue value = state.get(PLACEMENT_RUNTIME_KEY);
            if (value == null) return java.util.Optional.empty();
            if (!(value instanceof TypedValue.TokenValue token)) {
                throw new IllegalArgumentException("placement runtime is not a typed token");
            }
            String[] fields = token.value().split(":", 3);
            if (fields.length != 3 || !"v1".equals(fields[0])) {
                throw new IllegalArgumentException("unsupported placement runtime version");
            }
            return java.util.Optional.of(new PlacementRuntimeState(fields[1], fields[2]));
        }
    }

    static String finalObservedDigest(RecoveryCheckpoint checkpoint, String fallback) {
        java.util.Optional<PlacementRuntimeState> runtime = PlacementRuntimeState.read(checkpoint.state());
        if (runtime.isPresent()) return runtime.get().finalObserved();
        TypedValue old = checkpoint.state().get("final_observed");
        return old instanceof TypedValue.DigestValue digest ? digest.digest() : fallback;
    }


    /**
     * Stable server-start registration key.  Catalog generations are intentionally absent: the
     * frozen task request carries the catalog/site/mode identity, while this key authenticates the
     * executable contract and its checkpoint/reconciler codecs.
     */
    record FactoryKey(
            String stepKind,
            int codecVersion,
            String checkpointCodecId,
            String reconcilerId
    ) {
        public FactoryKey {
            stepKind = RecoverySchema.requireToken(stepKind, "schematic factory step kind");
            if (codecVersion < 1) throw new IllegalArgumentException("schematic factory codec version invalid");
            checkpointCodecId = RecoverySchema.requireNamespacedId(
                    checkpointCodecId, "schematic factory checkpoint codec");
            reconcilerId = RecoverySchema.requireNamespacedId(
                    reconcilerId, "schematic factory reconciler");
        }

        public static FactoryKey canonical() {
            return new FactoryKey(SchematicBuildRecoveryContract.STEP_KIND,
                    SchematicBuildRecoveryContract.CODEC_VERSION,
                    SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                    SchematicBuildRecoveryContract.RECONCILER_ID);
        }

        public static FactoryKey fromContract(StepRecoveryContract contract) {
            Objects.requireNonNull(contract, "contract");
            return new FactoryKey(contract.kind(), contract.codecVersion(),
                    contract.checkpointCodecId(), contract.reconcilerId());
        }

        public boolean matches(StepRecoveryContract contract) {
            try {
                return equals(fromContract(contract));
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    /** Binds the authenticated ticket CAS before the task can capture or execute a side effect. */
    void bindSchematicCheckpointAuthority(SchematicBuildCheckpointAuthority.Bound authority);

    /**
     * Binds the child-only keyed scheduler.  Implementations must use this capability for every
     * durable child; it records the exact operation/step/attempt receipt without replacing the
     * installed schematic root.
     */
    void bindSchematicKeyedStepExecutor(SchematicBuildKeyedStepExecutor.Bound executor);

    /**
     * Bounded effect identity captured with the child intent before the physical task may run.
     * It is sufficient to distinguish live before/after custody without serializing a task.
     */
    record ChildRecoveryDescriptor(
            EffectKind kind,
            TypedValue.CoordinateValue target,
            String beforeDigest,
            String afterDigest,
            String payloadDigest,
            ResourceKey resource,
            long expectedUnits
    ) {
        public ChildRecoveryDescriptor {
            Objects.requireNonNull(kind, "schematic child effect kind");
            switch (kind) {
                case WORLD_MUTATION -> {
                    Objects.requireNonNull(target, "schematic child world target");
                    beforeDigest = RecoverySchema.requireSha256(
                            beforeDigest, "schematic child before digest");
                    afterDigest = RecoverySchema.requireSha256(
                            afterDigest, "schematic child after digest");
                    if (payloadDigest != null) {
                        payloadDigest = RecoverySchema.requireSha256(
                                payloadDigest, "schematic child payload digest");
                    }
                    if (resource == null && expectedUnits != 0L) {
                        throw new IllegalArgumentException("world child material baseline lacks resource");
                    }
                    if (resource != null) {
                        RecoverySchema.requireUnits(
                                expectedUnits, "schematic child pre-debit exact units");
                    }
                }
                case MATERIAL_PRESENCE -> {
                    Objects.requireNonNull(resource, "schematic child material resource");
                    RecoverySchema.requireUnits(expectedUnits, "schematic child material units");
                    if (expectedUnits < 1L || target != null
                            || beforeDigest != null || afterDigest != null || payloadDigest != null) {
                        throw new IllegalArgumentException("material child carries world fields");
                    }
                }
                case STORAGE_TRANSFER -> {
                    if (target != null || beforeDigest != null || afterDigest != null
                            || payloadDigest != null
                            || resource != null || expectedUnits != 0L) {
                        throw new IllegalArgumentException("storage child carries foreign fields");
                    }
                }
            }
        }

        public static ChildRecoveryDescriptor world(
                TypedValue.CoordinateValue target, String beforeDigest, String afterDigest) {
            return world(target, beforeDigest, afterDigest, null);
        }

        public static ChildRecoveryDescriptor world(
                TypedValue.CoordinateValue target, String beforeDigest, String afterDigest,
                String payloadDigest) {
            return new ChildRecoveryDescriptor(EffectKind.WORLD_MUTATION, target,
                    beforeDigest, afterDigest, payloadDigest, null, 0L);
        }

        public static ChildRecoveryDescriptor worldWithMaterialBaseline(
                TypedValue.CoordinateValue target,
                String beforeDigest,
                String afterDigest,
                String payloadDigest,
                ResourceKey resource,
                long preDebitExactUnits) {
            return new ChildRecoveryDescriptor(EffectKind.WORLD_MUTATION, target,
                    beforeDigest, afterDigest, payloadDigest,
                    Objects.requireNonNull(resource, "world child exact material"),
                    preDebitExactUnits);
        }

        public static ChildRecoveryDescriptor material(ResourceKey resource, long expectedUnits) {
            return new ChildRecoveryDescriptor(EffectKind.MATERIAL_PRESENCE, null,
                    null, null, null, resource, expectedUnits);
        }

        public static ChildRecoveryDescriptor storageTransfer() {
            return new ChildRecoveryDescriptor(EffectKind.STORAGE_TRANSFER, null,
                    null, null, null, null, 0L);
        }

        public enum EffectKind { WORLD_MUTATION, MATERIAL_PRESENCE, STORAGE_TRANSFER }
    }

    /** One unresolved marker restored from the durable ticket after process loss. */
    record RecoveredChild(
            String stepId,
            UUID attemptId,
            String stepKind,
            String status,
            ChildRecoveryDescriptor descriptor
    ) {
        public RecoveredChild {
            stepId = RecoverySchema.requireToken(stepId, "recovered schematic child step");
            attemptId = RecoveryIds.require(attemptId, "recovered schematic child attempt");
            stepKind = RecoverySchema.requireToken(stepKind, "recovered schematic child kind");
            status = RecoverySchema.requireToken(status, "recovered schematic child status");
            if (!"intent".equals(status) && !"unknown".equals(status)
                    && !"retry_effect".equals(status)) {
                throw new IllegalArgumentException("recovered schematic child is already settled");
            }
            Objects.requireNonNull(descriptor, "recovered schematic child descriptor");
        }
    }

    /** Captures the exact bounded effect descriptor for the currently opened child. */
    default ChildRecoveryDescriptor childRecoveryDescriptor(
            SchematicBuildKeyedStepExecutor.ChildKey key) {
        return null;
    }

    /** Restores one unresolved child marker before the scheduler can tick the reconstructed root. */
    default boolean restoreSchematicChild(RecoveredChild child) {
        return false;
    }

    /** Restores the authenticated terminal decision carried by a no-credit child settlement. */
    default boolean restoreSchematicTerminalDecision(String statusToken, String reasonToken) {
        return false;
    }

    /**
     * Returns exact receipt evidence for one authenticated child key. Implementations must use the
     * child's durable receipt/pending-mutation identity; task completion state is not evidence.
     */
    default ChildEvidence childReceiptEvidence(SchematicBuildKeyedStepExecutor.ChildKey key) {
        return ChildEvidence.unknown();
    }

    /**
     * Returns bounded live evidence for one authenticated child key. Unknown is fail-closed when
     * the world or custody view cannot establish either outcome.
     */
    default ChildEvidence childLiveEvidence(SchematicBuildKeyedStepExecutor.ChildKey key) {
        return ChildEvidence.unknown();
    }

    /**
     * Bounded task-owned fields that must be committed by the same child CAS as its intent or
     * receipt. Implementations may expose only immutable, already-persisted references here; the
     * runtime remains the sole ticket mutation authority.
     */
    default Map<String, TypedValue> schematicCheckpointStateOverlay() {
        return Map.of();
    }

    SchematicBuildRecoveryProjection captureSchematicRecoveryCheckpoint(
            CaptureRequest request);

    /** Live world/custody observation used by cash-in and retained post-claim reattachment. */
    default LiveObservation observeSchematicRecovery(ObservationRequest request) {
        return LiveObservation.failed("schematic_live_observation_unimplemented");
    }

    record CaptureRequest(
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
            StepRecoveryContract contract,
            RecoveryCheckpoint persistedCheckpoint,
            ClaimBackedReservationService reservations,
            SchematicMaterialAuthorityView materialAuthority,
            SchematicBuildCheckpointAuthority.Bound checkpointAuthority,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            String causeToken
    ) {
        public CaptureRequest {
            operationId = RecoveryIds.require(operationId, "schematic capture operationId");
            executionId = RecoveryIds.require(executionId, "schematic capture executionId");
            completionReceiptId = RecoveryIds.require(completionReceiptId,
                    "schematic capture completionReceiptId");
            Objects.requireNonNull(frozenSpec, "frozenSpec");
            Objects.requireNonNull(contract, "contract");
            Objects.requireNonNull(persistedCheckpoint, "persistedCheckpoint");
            Objects.requireNonNull(reservations, "reservations");
            Objects.requireNonNull(materialAuthority, "materialAuthority");
            Objects.requireNonNull(checkpointAuthority, "checkpointAuthority");
            if (hardDeadlineEpochMs <= 0L) throw new IllegalArgumentException("deadline must be positive");
            if (remainingActiveTickBudget < 0L
                    || remainingActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("remaining tick budget out of bounds");
            }
            causeToken = RecoverySchema.requireToken(causeToken, "schematic capture cause");
            if (!frozenSpec.matches(contract)) throw new IllegalArgumentException("schematic spec drift");
            if (!operationId.equals(reservations.operationId())
                    || !materialAuthority.operationId().equals(operationId)
                    || !materialAuthority.claimsMatch(reservations.desiredClaims())
                    || !operationId.equals(checkpointAuthority.operationId())) {
                throw new IllegalArgumentException("schematic material authority identity drift");
            }
            if (!checkpointAuthority.isDurableAuthority()) {
                throw new IllegalArgumentException("schematic checkpoint authority is not durable");
            }
            if (SchematicMaterialAuthorityView.requiresPostClaimAuthority(persistedCheckpoint)
                    && !materialAuthority.readyForPostClaimEffect()) {
                throw new IllegalArgumentException("post-claim schematic capture lacks material authority");
            }
        }
    }

    record ObservationRequest(
            UUID operationId,
            UUID executionId,
            SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
            StepRecoveryContract contract,
            RecoveryCheckpoint persistedCheckpoint,
            PlayerEngineController controller,
            ClaimBackedReservationService reservations,
            SchematicMaterialAuthorityView materialAuthority,
            SchematicBuildCheckpointAuthority.Bound checkpointAuthority
    ) {
        public ObservationRequest {
            operationId = RecoveryIds.require(operationId, "schematic observation operationId");
            executionId = RecoveryIds.require(executionId, "schematic observation executionId");
            Objects.requireNonNull(frozenSpec, "frozenSpec");
            Objects.requireNonNull(contract, "contract");
            Objects.requireNonNull(persistedCheckpoint, "persistedCheckpoint");
            Objects.requireNonNull(controller, "controller");
            Objects.requireNonNull(reservations, "reservations");
            Objects.requireNonNull(materialAuthority, "materialAuthority");
            Objects.requireNonNull(checkpointAuthority, "checkpointAuthority");
            if (!frozenSpec.matches(contract)) throw new IllegalArgumentException("schematic spec drift");
            if (!operationId.equals(reservations.operationId())
                    || !materialAuthority.operationId().equals(operationId)
                    || !materialAuthority.claimsMatch(reservations.desiredClaims())
                    || !operationId.equals(checkpointAuthority.operationId())) {
                throw new IllegalArgumentException("schematic observation authority drift");
            }
            if (!checkpointAuthority.isDurableAuthority()) {
                throw new IllegalArgumentException("schematic checkpoint authority is not durable");
            }
            if (SchematicMaterialAuthorityView.requiresPostClaimAuthority(persistedCheckpoint)
                    && !materialAuthority.readyForPostClaimEffect()) {
                throw new IllegalArgumentException("post-claim schematic observation lacks authority");
            }
        }
    }

    record SchematicBuildRecoveryProjection(
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            SchematicMaterialAuthorityView materialAuthority,
            List<ReceiptOwnership> receiptOwnership
    ) {
        /** Compatibility constructor for task adapters that return ordinary receipt values. */
        public SchematicBuildRecoveryProjection(
                UUID operationId,
                SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints,
                SchematicMaterialAuthorityView materialAuthority
        ) {
            this(operationId, frozenSpec, checkpoint, receipts, frozenIdentityFingerprints,
                    materialAuthority, receipts == null ? List.of() : receipts.stream()
                            .map(receipt -> ReceiptOwnership.forOperation(operationId, receipt))
                            .toList());
        }

        public SchematicBuildRecoveryProjection {
            operationId = RecoveryIds.require(operationId, "schematic projection operationId");
            Objects.requireNonNull(frozenSpec, "frozenSpec");
            Objects.requireNonNull(checkpoint, "checkpoint");
            receipts = List.copyOf(Objects.requireNonNull(receipts, "receipts"));
            frozenIdentityFingerprints = List.copyOf(Objects.requireNonNull(
                    frozenIdentityFingerprints, "frozenIdentityFingerprints"));
            frozenIdentityFingerprints.forEach(value ->
                    RecoverySchema.requireSha256(value, "schematic identity fingerprint"));
            if (frozenIdentityFingerprints.size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
                throw new IllegalArgumentException("schematic identity fingerprint cap exceeded");
            }
            Objects.requireNonNull(materialAuthority, "materialAuthority");
            if (!operationId.equals(materialAuthority.operationId())) {
                throw new IllegalArgumentException("schematic projection authority identity drift");
            }
            if (SchematicMaterialAuthorityView.requiresPostClaimAuthority(checkpoint)
                    && !materialAuthority.readyForPostClaimEffect()) {
                throw new IllegalArgumentException("schematic projection lacks post-claim authority");
            }
            if (receipts.size() > RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException("schematic projection receipt cap exceeded");
            }
            receiptOwnership = List.copyOf(Objects.requireNonNull(
                    receiptOwnership, "receiptOwnership"));
            if (receiptOwnership.size() != receipts.size()) {
                throw new IllegalArgumentException("schematic receipt ownership count mismatch");
            }
            for (int index = 0; index < receipts.size(); index++) {
                ReceiptOwnership owner = Objects.requireNonNull(
                        receiptOwnership.get(index), "receipt ownership");
                ResourceReceipt receipt = receipts.get(index);
                if (!operationId.equals(owner.operationId())
                        || !owner.receiptId().equals(receipt.receiptId())
                        || !owner.stepId().equals(receipt.stepId())
                        || !owner.attemptId().equals(receipt.attemptId())) {
                    throw new IllegalArgumentException("schematic receipt ownership drift");
                }
            }
        }
    }

    /** Operation ownership is explicit because the generic historical receipt has no operation field. */
    record ReceiptOwnership(
            UUID operationId,
            String stepId,
            UUID attemptId,
            UUID receiptId
    ) {
        public ReceiptOwnership {
            operationId = RecoveryIds.require(operationId, "receipt ownership operationId");
            stepId = RecoverySchema.requireStepId(stepId, "receipt ownership stepId");
            attemptId = RecoveryIds.require(attemptId, "receipt ownership attemptId");
            receiptId = RecoveryIds.require(receiptId, "receipt ownership receiptId");
        }

        static ReceiptOwnership forOperation(UUID operationId, ResourceReceipt receipt) {
            Objects.requireNonNull(receipt, "receipt");
            return new ReceiptOwnership(operationId, receipt.stepId(), receipt.attemptId(),
                    receipt.receiptId());
        }
    }

    record LiveObservation(Status status, RecoveryOverlay.ActionOutcome outcome, String reasonToken) {
        public LiveObservation {
            Objects.requireNonNull(status, "schematic live observation status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "schematic live observation reason");
            if ((status == Status.OK) != (outcome != null)) {
                throw new IllegalArgumentException("schematic live observation status/outcome mismatch");
            }
        }

        public static LiveObservation observed(RecoveryOverlay.ActionOutcome outcome) {
            return new LiveObservation(Status.OK, Objects.requireNonNull(outcome, "outcome"),
                    "schematic_live_observed");
        }

        public static LiveObservation failed(String reason) {
            return new LiveObservation(Status.FAILED, null, reason);
        }
    }

    enum Status { OK, FAILED }

    /** Exact child outcome used by the runtime receipt and live-reconciliation authorities. */
    record ChildEvidence(Kind kind, ResourceReceipt receipt) {
        public ChildEvidence {
            Objects.requireNonNull(kind, "child evidence kind");
            if (kind != Kind.APPLIED && receipt != null) {
                throw new IllegalArgumentException("non-applied child evidence carries a receipt");
            }
        }

        public static ChildEvidence applied(ResourceReceipt receipt) {
            return new ChildEvidence(Kind.APPLIED, Objects.requireNonNull(receipt, "receipt"));
        }

        public static ChildEvidence notApplied() {
            return new ChildEvidence(Kind.NOT_APPLIED, null);
        }

        public static ChildEvidence unknown() {
            return new ChildEvidence(Kind.UNKNOWN, null);
        }

        public enum Kind { APPLIED, NOT_APPLIED, UNKNOWN }
    }

    /** Factory supplied by the later task/command integrator; it never receives raw payload paths. */
    @FunctionalInterface
    public interface TaskFactory {
        Task create(TaskFactoryRequest request);
    }

    /** Factory input for one exact task attempt. Construction carries no live capability. */
    record TaskFactoryRequest(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            AgenticExecutionContext context,
            ClaimBackedReservationService reservations,
            SchematicMaterialAuthorityView materialAuthority,
            SchematicBuildReconstructionAuthority.ReconstructionSeed reconstructionSeed,
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            boolean retainedReattach
    ) {
        public TaskFactoryRequest {
            Objects.requireNonNull(frozenStep, "frozenStep");
            Objects.requireNonNull(contract, "contract");
            Objects.requireNonNull(checkpoint, "checkpoint");
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(reservations, "reservations");
            Objects.requireNonNull(materialAuthority, "materialAuthority");
            Objects.requireNonNull(reconstructionSeed, "reconstructionSeed");
            operationId = RecoveryIds.require(operationId, "factory operationId");
            executionId = RecoveryIds.require(executionId, "factory executionId");
            completionReceiptId = RecoveryIds.require(completionReceiptId,
                    "factory completionReceiptId");
            if (!operationId.equals(reservations.operationId())
                    || !materialAuthority.operationId().equals(operationId)
                    || !materialAuthority.claimsMatch(reservations.desiredClaims())) {
                throw new IllegalArgumentException("factory operation identity drift");
            }
            SchematicBuildRecoveryContract.FrozenSpec frozen =
                    SchematicBuildRecoveryContract.FrozenSpec.fromContract(contract);
            if (!frozen.matchesWireArgs(frozenStep.args())) {
                throw new IllegalArgumentException("factory frozen step argument drift");
            }
            reconstructionSeed.validateFor(frozen);
            if (!SchematicMaterialAuthorityView.permitsPostClaimEffect(
                    checkpoint, reservations.desiredClaims(), materialAuthority)) {
                throw new IllegalArgumentException("factory post-claim authority is not ready");
            }
            if (retainedReattach && !SchematicMaterialAuthorityView.permitsRetainedTask(
                    checkpoint, reservations.desiredClaims(), materialAuthority)) {
                throw new IllegalArgumentException("retained factory material authority is not rehydrated");
            }
        }

    }
}
