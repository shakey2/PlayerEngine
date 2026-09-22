package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Durable live-task bridge for the authenticated one-step schematic contract.
 *
 * <p>The bridge is intentionally unbound by default.  A command/runtime integrator supplies the
 * exact task factory for a frozen catalog generation, and the manager binds the already-open
 * {@link ClaimBackedReservationService}; no alternate material ledger is created here.
 */
public final class SchematicBuildLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {
    private final SchematicBuildRecoveryTask.TaskFactory taskFactory;
    private final SchematicBuildReconstructionAuthority reconstructionAuthority;
    private final ConcurrentHashMap<UUID, RuntimeBinding> bindings = new ConcurrentHashMap<>();

    // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Optional disk-only observer; capture request supplies the operation identity.
    private volatile java.util.function.BiConsumer<UUID, RuntimeException> debugCaptureObserver;

    void debugObserveCaptureFailures(java.util.function.BiConsumer<UUID, RuntimeException> observer) {
        debugCaptureObserver = observer;
    }

    private void debugCaptureFailure(UUID operationId, RuntimeException failure) {
        try {
            var observer = debugCaptureObserver;
            if (observer != null) observer.accept(operationId, failure);
        } catch (RuntimeException ignored) { }
    }
    // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]

    public SchematicBuildLiveTaskRecoveryBridge(SchematicBuildRecoveryTask.TaskFactory taskFactory) {
        this(taskFactory, null, null);
    }

    /** @deprecated use {@link #serverStart(SchematicBuildRecoveryTask.TaskFactory,
     * SchematicBuildReconstructionAuthority)}. */
    @Deprecated
    public SchematicBuildLiveTaskRecoveryBridge(
            SchematicBuildRecoveryTask.TaskFactory taskFactory,
            SchematicBuildKeyedStepExecutor ignoredKeyedStepExecutor,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        this.taskFactory = taskFactory;
        this.reconstructionAuthority = reconstructionAuthority;
    }

    public static SchematicBuildLiveTaskRecoveryBridge unbound() {
        return new SchematicBuildLiveTaskRecoveryBridge(null, null, null);
    }

    /**
     * Server-start registration path. The runtime owns the per-root keyed executor; callers provide
     * only the identity-stable task factory and reconstruction authority.
     */
    public static SchematicBuildLiveTaskRecoveryBridge serverStart(
            SchematicBuildRecoveryTask.TaskFactory taskFactory,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        return new SchematicBuildLiveTaskRecoveryBridge(
                Objects.requireNonNull(taskFactory, "taskFactory"), null,
                Objects.requireNonNull(reconstructionAuthority, "reconstructionAuthority"));
    }

    @Override public String stepKind() {
        return SchematicBuildRecoveryContract.STEP_KIND;
    }

    /** Binds the sole durable claims authority and rebuilt execution context for one operation. */
    public void bindRuntime(
            UUID operationId,
            AgenticExecutionContext context,
            ClaimBackedReservationService reservations,
            UUID executionId,
            UUID completionReceiptId,
            SchematicMaterialAuthorityView materialAuthority
    ) {
        operationId = RecoveryIds.require(operationId, "schematic binding operationId");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(reservations, "reservations");
        executionId = RecoveryIds.require(executionId, "schematic binding executionId");
        completionReceiptId = RecoveryIds.require(completionReceiptId,
                "schematic binding completionReceiptId");
        Objects.requireNonNull(materialAuthority, "materialAuthority");
        if (!operationId.equals(reservations.operationId())
                || !operationId.equals(materialAuthority.operationId())
                || !materialAuthority.claimsMatch(reservations.desiredClaims())) {
            throw new IllegalArgumentException("schematic binding authority identity drift");
        }
        bindings.put(operationId, new RuntimeBinding(
                context, reservations, executionId, completionReceiptId, materialAuthority, null));
    }

    /**
     * Installs both task-facing capabilities after the exact durable root has been selected. The
     * task factory never receives either capability; this is the sole production binding point.
     */
    public boolean installTaskCapabilities(
            UUID operationId,
            Task exactTask,
            SchematicBuildCheckpointAuthority.Bound checkpointAuthority,
            SchematicBuildKeyedStepExecutor.Bound keyedRoot
    ) {
        Objects.requireNonNull(exactTask, "exactTask");
        Objects.requireNonNull(checkpointAuthority, "checkpointAuthority");
        Objects.requireNonNull(keyedRoot, "keyedRoot");
        RuntimeBinding current = bindings.get(Objects.requireNonNull(operationId, "operationId"));
        if (!(exactTask instanceof SchematicBuildRecoveryTask schematicTask)
                || current == null
                || !current.operationId().equals(checkpointAuthority.operationId())
                || !current.executionId().equals(checkpointAuthority.executionId())
                || !current.operationId().equals(keyedRoot.operationId())
                || !current.executionId().equals(keyedRoot.executionId())
                || !keyedRoot.authenticated()) {
            return false;
        }
        try {
            schematicTask.bindSchematicCheckpointAuthority(checkpointAuthority);
            schematicTask.bindSchematicKeyedStepExecutor(keyedRoot);
        } catch (RuntimeException rejected) {
            return false;
        }
        bindings.put(operationId, new RuntimeBinding(current.context(), current.reservations(),
                current.executionId(), current.completionReceiptId(), current.materialAuthority(),
                new InstalledCapabilities(exactTask, checkpointAuthority, keyedRoot)));
        return true;
    }

    /** Replaces only the typed material projection after an asynchronous live-custody recount. */
    public boolean updateMaterialAuthority(
            UUID operationId,
            SchematicMaterialAuthorityView materialAuthority
    ) {
        Objects.requireNonNull(materialAuthority, "materialAuthority");
        RuntimeBinding current = bindings.get(Objects.requireNonNull(operationId, "operationId"));
        if (current == null || !current.operationId().equals(materialAuthority.operationId())
                || !materialAuthority.claimsMatch(current.reservations().desiredClaims())) return false;
        bindings.put(operationId, new RuntimeBinding(current.context(), current.reservations(),
                current.executionId(), current.completionReceiptId(), materialAuthority,
                current.installedCapabilities()));
        return true;
    }

    public void unbindRuntime(UUID operationId) {
        if (operationId != null) bindings.remove(operationId);
    }

    /** Explicit restore-phase seam for a task integrator observing the rebuilt durable authority. */
    public Optional<SchematicMaterialAuthorityView> materialAuthority(UUID operationId) {
        return Optional.ofNullable(bindings.get(Objects.requireNonNull(operationId, "operationId")))
                .map(RuntimeBinding::materialAuthority);
    }

    /** Explicit task-adapter seam; absent until the coordinator-owned gate is registered. */
    public Optional<SchematicBuildCheckpointAuthority.Bound> checkpointAuthority(UUID operationId) {
        return Optional.ofNullable(bindings.get(Objects.requireNonNull(operationId, "operationId")))
                .map(RuntimeBinding::installedCapabilities)
                .map(InstalledCapabilities::checkpointAuthority);
    }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        if (!(exactRoot instanceof SchematicBuildRecoveryTask schematicTask)) {
            return CaptureResult.failed("schematic_root_recovery_interface_missing");
        }
        SchematicBuildRecoveryContract.FrozenSpec frozen;
        RuntimeBinding binding = bindings.get(request.operationId());
        try {
            frozen = SchematicBuildRecoveryContract.FrozenSpec.fromContract(request.contract());
            InstalledCapabilities installed = binding == null ? null : binding.installedCapabilities();
            if (binding == null || installed == null
                    || installed.task() != exactRoot
                    || !binding.executionMatches(request.executionId())) {
                return CaptureResult.failed("schematic_material_authority_unavailable");
            }
            if (SchematicMaterialAuthorityView.requiresPostClaimAuthority(request.current())
                    && !binding.materialAuthority().readyForPostClaimEffect()) {
                return CaptureResult.failed("schematic_material_authority_pending");
            }
            SchematicBuildRecoveryTask.SchematicBuildRecoveryProjection projection =
                    schematicTask.captureSchematicRecoveryCheckpoint(
                    new SchematicBuildRecoveryTask.CaptureRequest(
                                    request.operationId(), request.executionId(),
                                    binding.completionReceiptId(), frozen, request.contract(),
                                    request.current(), binding.reservations(),
                                    binding.materialAuthority(), installed.checkpointAuthority(),
                                    request.hardDeadlineEpochMs(),
                                    request.remainingActiveTickBudget(), request.causeToken()));
            if (!projection.operationId().equals(request.operationId())
                    || !projection.frozenSpec().equals(frozen)) {
                return CaptureResult.failed("schematic_projection_identity_drift");
            }
            if (!projection.materialAuthority().operationId().equals(request.operationId())
                    || !projection.materialAuthority().claimsMatch(
                    binding.reservations().desiredClaims())
                    || (SchematicMaterialAuthorityView.requiresPostClaimAuthority(
                    projection.checkpoint())
                    && !projection.materialAuthority().readyForPostClaimEffect())) {
                return CaptureResult.failed("schematic_projection_material_authority_drift");
            }
            RecoveryCheckpoint checkpoint = projection.checkpoint();
            if (!checkpoint.checkpointId().equals(request.current().checkpointId())
                    || !checkpoint.attemptId().equals(request.current().attemptId())
                    || !SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID.equals(
                    checkpoint.checkpointCodecId())
                    || checkpoint.checkpointCodecVersion()
                    != SchematicBuildRecoveryContract.CODEC_VERSION
                    || !checkpoint.activeStepId().equals(request.current().activeStepId())
                    || checkpoint.cursor() != request.current().cursor()
                    || checkpoint.hardDeadlineEpochMs() != request.hardDeadlineEpochMs()
                    || checkpoint.remainingActiveTickBudget() > request.remainingActiveTickBudget()) {
                return CaptureResult.failed("schematic_projection_attempt_or_codec_drift");
            }
            if (!checkpoint.settledReceipts().containsAll(request.current().settledReceipts())) {
                return CaptureResult.failed("schematic_projection_receipt_ledger_regressed");
            }
            String receiptDrift = validateReceiptOwnership(request, projection);
            if (receiptDrift != null) return CaptureResult.failed(receiptDrift);
            for (ResourceReceipt receipt : checkpoint.settledReceipts()) {
                if (request.current().settledReceipts().contains(receipt)) continue;
                if (!projection.receipts().contains(receipt)) {
                    return CaptureResult.failed("schematic_projection_receipt_ownership_missing");
                }
            }
            return CaptureResult.ok(checkpoint, projection.receipts(),
                    projection.frozenIdentityFingerprints());
        } catch (IllegalArgumentException | ArithmeticException invalidProjection) {
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Preserve the original controlled failure; observer cannot replace it.
            debugCaptureFailure(request.operationId(), invalidProjection);
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
            return CaptureResult.failed("schematic_checkpoint_invalid");
        } catch (RuntimeException taskFailure) {
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Preserve the original controlled failure; no message or full stack is logged.
            debugCaptureFailure(request.operationId(), taskFailure);
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
            return CaptureResult.failed("schematic_checkpoint_capture_failed");
        }
    }

    private static String validateReceiptOwnership(
            CaptureRequest request,
            SchematicBuildRecoveryTask.SchematicBuildRecoveryProjection projection
    ) {
        List<SchematicBuildRecoveryTask.ReceiptOwnership> ownership =
                projection.receiptOwnership();
        if (ownership.size() != projection.receipts().size()) {
            return "schematic_projection_receipt_ownership_missing";
        }
        for (int index = 0; index < projection.receipts().size(); index++) {
            ResourceReceipt receipt = projection.receipts().get(index);
            SchematicBuildRecoveryTask.ReceiptOwnership owner = ownership.get(index);
            if (!owner.operationId().equals(request.operationId())
                    || !owner.receiptId().equals(receipt.receiptId())
                    || !receipt.stepId().equals(owner.stepId())
                    || !receipt.attemptId().equals(owner.attemptId())) {
                return "schematic_projection_receipt_identity_drift";
            }
            // A projection may repeat an already-persisted receipt from an earlier attempt, but
            // a receipt newly introduced by this capture must be bound to the exact checkpoint
            // attempt selected by the coordinator.
            if (!request.current().settledReceipts().contains(receipt)
                    && (!owner.stepId().equals(request.current().activeStepId())
                    || !owner.attemptId().equals(request.current().attemptId()))) {
                return "schematic_projection_receipt_attempt_drift";
            }
        }
        return null;
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        return reconstruct(request, null, false);
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        if (action == null || !request.contract().stepId().equals(action.stepId())
                || request.contract().order() != action.stepOrder()) {
            return ReconstructionResult.failed("schematic_replay_identity_mismatch");
        }
        return reconstruct(request, action, true);
    }

    /** Initial (pre-side-effect) task construction used by direct admission. */
    public ReconstructionResult createInitial(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            AgenticExecutionContext context,
            ClaimBackedReservationService reservations,
            SchematicMaterialAuthorityView materialAuthority,
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId
    ) {
        if (taskFactory == null) return ReconstructionResult.failed("schematic_task_factory_missing");
        try {
            SchematicBuildRecoveryContract.FrozenSpec frozen =
                    SchematicBuildRecoveryContract.FrozenSpec.fromContract(contract);
            if (!frozen.matches(contract) || !SchematicBuildRecoveryContract.STEP_KIND.equals(
                    frozenStep.kind()) || !frozen.matchesWireArgs(frozenStep.args())) {
                return ReconstructionResult.failed("schematic_contract_identity_mismatch");
            }
            if (reconstructionAuthority == null) {
                return ReconstructionResult.failed("schematic_recovery_authority_unavailable");
            }
            SchematicBuildReconstructionAuthority.ReconstructionResult reconstruction =
                    reconstructionAuthority.reconstruct(
                            new SchematicBuildReconstructionAuthority.ReconstructionRequest(
                                    operationId, frozen, contract, checkpoint, false));
            if (reconstruction == null || !reconstruction.ready()) {
                return ReconstructionResult.failed(reconstruction == null
                        ? "schematic_reconstruction_unavailable" : reconstruction.reasonToken());
            }
            Task task = taskFactory.create(new SchematicBuildRecoveryTask.TaskFactoryRequest(
                    frozenStep, contract, checkpoint, context, reservations, materialAuthority,
                    reconstruction.seed(), operationId,
                    executionId, completionReceiptId, false));
            if (task == null) return ReconstructionResult.failed("schematic_task_factory_empty");
            return ReconstructionResult.ok(task);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("schematic_factory_request_invalid");
        } catch (RuntimeException failure) {
            return ReconstructionResult.failed("schematic_task_factory_failed");
        }
    }

    /** Optional live observation seam for a later task integrator; it never guesses world state. */
    public SchematicBuildRecoveryTask.LiveObservation observeLive(
            SchematicBuildRecoveryTask task,
            SchematicBuildRecoveryTask.ObservationRequest request
    ) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(request, "request");
        return task.observeSchematicRecovery(request);
    }

    private ReconstructionResult reconstruct(
            ReconstructionRequest request,
            RecoveryOverlay.ReplayAction action,
            boolean retainedReattach
    ) {
        if (taskFactory == null) return ReconstructionResult.failed("schematic_task_factory_missing");
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                stepKind(), request.frozenStep(), request.contract(), request.persistedCheckpoint());
        if (invalid != null) return ReconstructionResult.failed(invalid);
        RuntimeBinding binding = bindingFor(request);
        if (binding == null) return ReconstructionResult.failed("schematic_material_authority_unavailable");
        try {
            SchematicBuildRecoveryContract.FrozenSpec frozen =
                    SchematicBuildRecoveryContract.FrozenSpec.fromContract(request.contract());
            if (!frozen.matchesWireArgs(request.frozenStep().args())) {
                return ReconstructionResult.failed("schematic_frozen_step_argument_drift");
            }
            if (SchematicMaterialAuthorityView.requiresPostClaimAuthority(request.persistedCheckpoint())
                    && !binding.materialAuthority().readyForPostClaimEffect()) {
                return ReconstructionResult.failed("schematic_material_authority_pending");
            }
            if (reconstructionAuthority == null) {
                return ReconstructionResult.failed("schematic_recovery_authority_unavailable");
            }
            SchematicBuildReconstructionAuthority.ReconstructionResult reconstruction =
                    reconstructionAuthority.reconstruct(
                            new SchematicBuildReconstructionAuthority.ReconstructionRequest(
                                    binding.operationId(), frozen, request.contract(),
                                    request.persistedCheckpoint(), retainedReattach));
            if (reconstruction == null || !reconstruction.ready()) {
                return ReconstructionResult.failed(reconstruction == null
                        ? "schematic_reconstruction_unavailable" : reconstruction.reasonToken());
            }
            Task task = taskFactory.create(new SchematicBuildRecoveryTask.TaskFactoryRequest(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint(),
                    request.context(), binding.reservations(), binding.materialAuthority(),
                    reconstruction.seed(),
                    binding.operationId(),
                    binding.executionId(), binding.completionReceiptId(), retainedReattach));
            if (task == null) return ReconstructionResult.failed("schematic_task_factory_empty");
            return ReconstructionResult.ok(task);
        } catch (IllegalArgumentException | ArithmeticException invalidRequest) {
            return ReconstructionResult.failed("schematic_factory_request_invalid");
        } catch (RuntimeException failure) {
            return ReconstructionResult.failed("schematic_task_factory_failed");
        }
    }

    private RuntimeBinding bindingFor(ReconstructionRequest request) {
        for (RuntimeBinding binding : bindings.values()) {
            if (binding.context() == request.context()) return binding;
        }
        return null;
    }

    private record RuntimeBinding(
            AgenticExecutionContext context,
            ClaimBackedReservationService reservations,
            UUID executionId,
            UUID completionReceiptId,
            SchematicMaterialAuthorityView materialAuthority,
            InstalledCapabilities installedCapabilities
    ) {
        private RuntimeBinding {
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(reservations, "reservations");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(completionReceiptId, "completionReceiptId");
            Objects.requireNonNull(materialAuthority, "materialAuthority");
        }

        private UUID operationId() { return reservations.operationId(); }

        private boolean executionMatches(UUID expected) {
            return executionId().equals(expected);
        }
    }

    private record InstalledCapabilities(
            Task task,
            SchematicBuildCheckpointAuthority.Bound checkpointAuthority,
            SchematicBuildKeyedStepExecutor.Bound keyedRoot
    ) {
        private InstalledCapabilities {
            Objects.requireNonNull(task, "installed task");
            Objects.requireNonNull(checkpointAuthority, "installed checkpoint authority");
            Objects.requireNonNull(keyedRoot, "installed keyed root");
        }
    }
}
