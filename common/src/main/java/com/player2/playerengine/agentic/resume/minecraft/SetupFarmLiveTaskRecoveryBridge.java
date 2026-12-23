package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SetupFarmRecoveryAdapter;
import com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.farming.SetupFarmTask;
import com.player2.playerengine.tasks.farming.SugarCaneSetupTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Frozen-center, live-world-revalidating bridge for {@code setup_farm}. */
public final class SetupFarmLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {

    /** Separates write-ahead manifests from settled mutation sequence numbers. */
    private static final long PLANNED_MANIFEST_SEQUENCE_BASE = 1_000_000L;
    private static final List<String> PENDING_STATE_FIELDS = List.of(
            "pending_effect", "pending_sequence", "pending_kind", "pending_target",
            "pending_before", "pending_after", "pending_phase");

    @Override public String stepKind() { return AgenticSchemas.STEP_SETUP_FARM; }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        if (exactRoot instanceof SugarCaneSetupTask cane) {
            return SugarCaneSetupRecoverySupport.capture(cane, request);
        }
        if (!(exactRoot instanceof SetupFarmTask task)) {
            return CaptureResult.failed("farm_root_type_mismatch");
        }
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        LiveTaskCheckpointCapture<SetupFarmRecoveryAdapter.Checkpoint> captured =
                task.captureLiveRecoveryCheckpoint(
                        request.operationId(), request.hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget());
        if (captured.status() != LiveTaskCheckpointCapture.Status.CAPTURED) {
            return CaptureResult.failed(captured.reasonToken());
        }
        SetupFarmRecoveryAdapter.Checkpoint local = captured.checkpoint();
        if (!request.operationId().equals(local.operationId())) {
            return CaptureResult.failed("farm_operation_mismatch");
        }
        if (request.contract().worldEffects().size() != 1
                || !request.contract().worldEffects().get(0).target().equals(local.frozenCenter())) {
            return CaptureResult.failed("farm_world_contract_mismatch");
        }
        String identity = identity(local.commandAnchor(), local.frozenCenter());
        List<ResourceReceipt> receipts = new ArrayList<>();
        for (SetupFarmRecoveryAdapter.MutationReceipt mutation : local.mutationReceipts()) {
            receipts.add(worldMutationReceipt(request, mutation));
        }
        boolean compactSnapshot = local.mutationReceipts().stream()
                .anyMatch(SetupFarmRecoveryAdapter::isCompactSnapshot);
        List<ResourceReceipt> manifests = compactSnapshot ? List.of()
                : local.plannedMutations().stream()
                .map(mutation -> plannedMutationReceipt(request, mutation))
                .toList();
        java.util.Set<UUID> activeEffects = new java.util.LinkedHashSet<>();
        local.mutationReceipts().forEach(value -> activeEffects.add(value.effectId()));
        if (local.pendingMutation() != null) {
            activeEffects.add(local.pendingMutation().effectId());
        }
        local.plannedMutations().forEach(value -> activeEffects.add(value.effectId()));
        List<ResourceReceipt> retained = new ArrayList<>();
        for (ResourceReceipt existing : request.current().settledReceipts()) {
            if (!existing.stepId().equals(request.current().activeStepId())
                    || !(existing.payload() instanceof ResourceReceipt.WorldMutation mutation)) {
                retained.add(existing);
                continue;
            }
            if (compactSnapshot) continue;
            if (isPlannedManifest(existing)) {
                if (task.revokedPlannedMutationEffects().contains(mutation.worldEffectId())
                        || activeEffects.contains(mutation.worldEffectId())) {
                    continue;
                }
            } else if (task.revokedRecoveredMutationSequences().contains(
                    Math.toIntExact(existing.sequence()))) {
                continue;
            }
            retained.add(existing);
        }
        List<ResourceReceipt> allWorldReceipts = new ArrayList<>();
        if (!compactSnapshot) {
            allWorldReceipts.addAll(worldMutationReceipts(
                    retained, request.current().activeStepId()));
        }
        allWorldReceipts.addAll(receipts);
        allWorldReceipts = uniqueWorldReceipts(allWorldReceipts);
        List<ResourceReceipt> allManifests = new ArrayList<>();
        allManifests.addAll(plannedManifestReceipts(retained, request.current().activeStepId()));
        allManifests.addAll(manifests);
        allManifests = uniqueWorldReceipts(allManifests);
        String mutationDigest = mutationDigest(allWorldReceipts);
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put("identity", new TypedValue.DigestValue("sha256", identity));
        state.put("command_anchor", local.commandAnchor());
        state.put("frozen_center", local.frozenCenter());
        state.put("planned_mutations", new TypedValue.CountValue(local.plannedMutationUnits()));
        long settledMutationUnits = compactSnapshot
                ? SetupFarmRecoveryAdapter.settledMutationUnits(local.mutationReceipts())
                : allWorldReceipts.size();
        state.put("settled_mutations", new TypedValue.CountValue(settledMutationUnits));
        state.put("mutation_sequence_high_water",
                new TypedValue.CountValue(task.mutationSequenceHighWater()));
        state.put("mutation_digest", new TypedValue.DigestValue("sha256", mutationDigest));
        state.put("local_phase", new TypedValue.TokenValue(local.phaseToken()));
        SetupFarmRecoveryAdapter.PendingMutationIntent pending = local.pendingMutation();
        state.put("pending_present", new TypedValue.BooleanValue(pending != null));
        if (pending != null) {
            state.put("pending_effect", new TypedValue.TokenValue(pending.effectId().toString()));
            state.put("pending_sequence", new TypedValue.CountValue(pending.sequence()));
            state.put("pending_kind", new TypedValue.TokenValue(
                    pending.kind().name().toLowerCase(java.util.Locale.ROOT)));
            state.put("pending_target", pending.target());
            state.put("pending_before", new TypedValue.DigestValue(
                    "sha256", pending.beforeStateFingerprint()));
            state.put("pending_after", new TypedValue.DigestValue(
                    "sha256", pending.expectedAfterStateFingerprint()));
            state.put("pending_phase", new TypedValue.TokenValue(
                    pending.phase().name().toLowerCase(java.util.Locale.ROOT)));
        }
        RecoveryCheckpoint.Phase phase = "terminal_completion".equals(request.causeToken())
                ? RecoveryCheckpoint.Phase.COMPLETE
                : pending != null
                ? RecoveryCheckpoint.Phase.MUTATING
                : settledMutationUnits == 0L
                ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : RecoveryCheckpoint.Phase.VERIFYING;
        List<ResourceReceipt> checkpointReceipts = retained.stream()
                .filter(receipt -> !receipt.stepId().equals(request.current().activeStepId())
                        || !(receipt.payload() instanceof ResourceReceipt.WorldMutation))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        checkpointReceipts.addAll(allWorldReceipts);
        checkpointReceipts.addAll(allManifests);
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                request.current().checkpointId(), request.current().cursor(),
                request.current().activeStepId(), phase, request.current().attemptId(),
                request.hardDeadlineEpochMs(), request.remainingActiveTickBudget(),
                request.current().checkpointCodecId(), request.current().checkpointCodecVersion(),
                state, checkpointReceipts);
        return CaptureResult.ok(checkpoint, receipts, List.of(identity, mutationDigest));
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        if (caneCheckpoint(request.persistedCheckpoint())) {
            return SugarCaneSetupRecoverySupport.reconstructOriginal(request);
        }
        if (request.persistedCheckpoint().state().containsKey("plot_kind")
                || "sugar_cane".equals(request.frozenStep().args().get("kind"))) {
            return ReconstructionResult.failed("farm_checkpoint_kind_invalid");
        }
        try {
            SetupFarmRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            return ReconstructionResult.ok(task(spec, request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("farm_checkpoint_invalid");
        }
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        if (caneCheckpoint(request.persistedCheckpoint())) {
            return SugarCaneSetupRecoverySupport.reconstructReplay(request, action);
        }
        if (request.persistedCheckpoint().state().containsKey("plot_kind")
                || "sugar_cane".equals(request.frozenStep().args().get("kind"))) {
            return ReconstructionResult.failed("farm_checkpoint_kind_invalid");
        }
        try {
            if (!request.contract().stepId().equals(action.stepId())
                    || request.contract().order() != action.stepOrder()) {
                return ReconstructionResult.failed("farm_replay_identity_mismatch");
            }
            if (action.batchCount() != 1L || action.outstandingUnits() != 1L) {
                return ReconstructionResult.failed("farm_replay_not_singleton");
            }
            SetupFarmRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            return ReconstructionResult.ok(task(spec, request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("farm_checkpoint_invalid");
        }
    }

    private static boolean caneCheckpoint(RecoveryCheckpoint checkpoint) {
        return checkpoint.state().get("plot_kind") instanceof TypedValue.TokenValue kind
                && SugarCaneSetupRecoveryAdapter.KIND.equals(kind.value());
    }

    public SugarCaneSetupRecoveryAdapter.LiveObservation observeCaneLive(
            UUID operationId, RecoveryCheckpoint checkpoint, PlayerEngineController controller) {
        if (!caneCheckpoint(checkpoint)) {
            throw new IllegalArgumentException("farm checkpoint kind invalid");
        }
        return SugarCaneSetupRecoverySupport.observeLive(operationId, checkpoint, controller);
    }
    static SetupFarmRecoveryAdapter.RestartSpec decode(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_SETUP_FARM, frozenStep, contract, checkpoint);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        Map<String, TypedValue> state = checkpoint.state();
        TypedValue.CoordinateValue anchor = LiveTaskRecoverySupport.coordinate(
                state, "command_anchor");
        TypedValue.CoordinateValue center = LiveTaskRecoverySupport.coordinate(
                state, "frozen_center");
        if (!anchor.dimensionId().equals(center.dimensionId())) {
            throw new IllegalArgumentException("farm checkpoint dimension drift");
        }
        Map<String, String> args = LiveTaskRecoverySupport.normalizedArgs(frozenStep);
        if (args.size() != 3 || !args.keySet().containsAll(java.util.Set.of("x", "y", "z"))
                || center.x() != Integer.parseInt(args.get("x"))
                || center.y() != Integer.parseInt(args.get("y"))
                || center.z() != Integer.parseInt(args.get("z"))) {
            throw new IllegalArgumentException("farm frozen center drift");
        }
        if (contract.worldEffects().size() != 1
                || !center.equals(contract.worldEffects().get(0).target())) {
            throw new IllegalArgumentException("farm world contract drift");
        }
        String identity = identity(anchor, center);
        if (!identity.equals(LiveTaskRecoverySupport.digestValue(state, "identity"))) {
            throw new IllegalArgumentException("farm frozen identity drift");
        }
        long planned = LiveTaskRecoverySupport.count(state, "planned_mutations");
        long settled = LiveTaskRecoverySupport.count(state, "settled_mutations");
        if (settled > planned) throw new IllegalArgumentException("farm mutation count drift");
        List<SetupFarmRecoveryAdapter.MutationReceipt> receipts = worldMutationReceipts(checkpoint)
                .stream()
                .map(SetupFarmLiveTaskRecoveryBridge::localReceipt)
                .toList();
        if (SetupFarmRecoveryAdapter.settledMutationUnits(receipts) != settled
                || !mutationDigest(worldMutationReceipts(checkpoint)).equals(
                        LiveTaskRecoverySupport.digestValue(state, "mutation_digest"))) {
            throw new IllegalArgumentException("farm mutation ledger drift");
        }
        List<SetupFarmRecoveryAdapter.PlannedMutation> plannedMutations =
                plannedManifestReceipts(checkpoint).stream()
                        .map(SetupFarmLiveTaskRecoveryBridge::localPlannedMutation)
                        .toList();
        SetupFarmRecoveryAdapter.PendingMutationIntent pending = pendingFromState(checkpoint);
        int sequenceHighWater = Math.toIntExact(
                LiveTaskRecoverySupport.count(state, "mutation_sequence_high_water"));
        return new SetupFarmRecoveryAdapter.RestartSpec(
                anchor, center, null,
                LiveTaskRecoverySupport.token(state, "local_phase"),
                Math.toIntExact(planned), plannedMutations, receipts, pending,
                sequenceHighWater,
                checkpoint.hardDeadlineEpochMs(), checkpoint.remainingActiveTickBudget());
    }

    private static SetupFarmTask task(
            SetupFarmRecoveryAdapter.RestartSpec spec,
            ReconstructionRequest request) {
        TypedValue.CoordinateValue anchor = spec.commandAnchor();
        TypedValue.CoordinateValue center = spec.exactCenter();
        return new SetupFarmTask(
                new BlockPos(anchor.x(), anchor.y(), anchor.z()),
                anchor.dimensionId(),
                new BlockPos(center.x(), center.y(), center.z()),
                request.context().runState(),
                request.persistedCheckpoint().attemptId(),
                RecoveryFaultInjector.NONE,
                spec.settledMutations(),
                spec.pendingMutation(),
                spec.hardDeadlineEpochMs(),
                spec.remainingActiveTickBudget(),
                spec.plannedMutations(),
                spec.mutationSequenceHighWater());
    }

    /** Builds exact-target live observations for cash-in without exposing package-private farm views. */
    public SetupFarmRecoveryAdapter.LiveObservation observeLive(
            UUID operationId,
            RecoveryCheckpoint checkpoint,
            PlayerEngineController controller) {
        java.util.Objects.requireNonNull(operationId, "operationId");
        java.util.Objects.requireNonNull(checkpoint, "checkpoint");
        Map<String, TypedValue> state = checkpoint.state();
        TypedValue.CoordinateValue center = LiveTaskRecoverySupport.coordinate(
                state, "frozen_center");
        List<ResourceReceipt> persistedWorldReceipts = worldMutationReceipts(checkpoint);
        validateCompactSnapshotTargets(center, persistedWorldReceipts);
        if (controller == null || controller.getWorld() == null) {
            return new SetupFarmRecoveryAdapter.LiveObservation(
                    false, center.dimensionId(), List.of());
        }
        String dimension = controller.getWorld().dimension().location().toString();
        List<SetupFarmRecoveryAdapter.LiveMutationObservation> observed = new ArrayList<>();
        java.util.Set<UUID> ownedEffects = new java.util.LinkedHashSet<>();
        for (ResourceReceipt receipt : persistedWorldReceipts) {
            ResourceReceipt.WorldMutation mutation =
                    (ResourceReceipt.WorldMutation) receipt.payload();
            ownedEffects.add(mutation.worldEffectId());
            observed.add(mutation.beforeFingerprint().equals(mutation.afterFingerprint())
                    ? observeFootprintSnapshot(
                    operationId, receipt.sequence(), center, mutation, controller)
                    : observeMutation(operationId, receipt.sequence(), mutation.worldEffectId(),
                    mutation.target(), controller));
        }
        SetupFarmRecoveryAdapter.PendingMutationIntent pending = pendingFromState(checkpoint);
        if (pending != null) {
            ownedEffects.add(pending.effectId());
            observed.add(observeMutation(operationId, pending.sequence(), pending.effectId(),
                    pending.target(), controller));
        }
        appendPlannedMutationObservations(
                operationId, checkpoint, ownedEffects, observed, controller);
        return new SetupFarmRecoveryAdapter.LiveObservation(true, dimension, observed);
    }

    /** Reconciles future same-target stages as one ordered chain, not independent mutations. */
    private static void appendPlannedMutationObservations(
            UUID operationId,
            RecoveryCheckpoint checkpoint,
            java.util.Set<UUID> ownedEffects,
            List<SetupFarmRecoveryAdapter.LiveMutationObservation> observed,
            PlayerEngineController controller) {
        java.util.Set<Integer> usedSequences = new java.util.LinkedHashSet<>();
        observed.forEach(value -> usedSequences.add(value.sequence()));
        Map<TypedValue.CoordinateValue, List<SetupFarmRecoveryAdapter.PlannedMutation>> chains =
                new LinkedHashMap<>();
        for (ResourceReceipt receipt : plannedManifestReceipts(checkpoint)) {
            SetupFarmRecoveryAdapter.PlannedMutation mutation = localPlannedMutation(receipt);
            if (ownedEffects.contains(mutation.effectId())) continue;
            chains.computeIfAbsent(mutation.target(), ignored -> new ArrayList<>()).add(mutation);
        }
        for (Map.Entry<TypedValue.CoordinateValue,
                List<SetupFarmRecoveryAdapter.PlannedMutation>> entry : chains.entrySet()) {
            TypedValue.CoordinateValue target = entry.getKey();
            BlockPos pos = new BlockPos(target.x(), target.y(), target.z());
            boolean loaded = ChunkReadiness.isReady(controller.getWorld(), pos);
            String live = loaded
                    ? SetupFarmTask.durableStateFingerprint(controller.getWorld().getBlockState(pos))
                    : null;
            int prefix = loaded ? SetupFarmTask.plannedMutationPrefix(entry.getValue(), live) : -1;
            int evidenceCount = loaded && prefix >= 0 ? prefix : 1;
            for (int index = 0; index < evidenceCount; index++) {
                int syntheticSequence = nextSyntheticSequence(usedSequences);
                if (syntheticSequence < 0) return;
                if (!loaded || prefix < 0) {
                    observed.add(new SetupFarmRecoveryAdapter.LiveMutationObservation(
                            syntheticSequence, loaded, live));
                    break;
                }
                SetupFarmRecoveryAdapter.PlannedMutation applied = entry.getValue().get(index);
                observed.add(new SetupFarmRecoveryAdapter.LiveMutationObservation(
                        syntheticSequence, operationId, applied.effectId(),
                        applied.target(), true, live));
            }
        }
    }

    private static int nextSyntheticSequence(java.util.Set<Integer> usedSequences) {
        int sequence = 0;
        while (usedSequences.contains(sequence)
                && sequence < com.player2.playerengine.agentic.resume.RecoverySchema.MAX_RECEIPTS) {
            sequence++;
        }
        if (sequence >= com.player2.playerengine.agentic.resume.RecoverySchema.MAX_RECEIPTS) return -1;
        usedSequences.add(sequence);
        return sequence;
    }

    private static SetupFarmRecoveryAdapter.LiveMutationObservation observeMutation(
            UUID operationId,
            long sequence,
            UUID effectId,
            TypedValue.CoordinateValue target,
            PlayerEngineController controller) {
        BlockPos pos = new BlockPos(target.x(), target.y(), target.z());
        boolean loaded = ChunkReadiness.isReady(controller.getWorld(), pos);
        String fingerprint = loaded
                ? SetupFarmTask.durableStateFingerprint(
                controller.getWorld().getBlockState(pos))
                : null;
        return new SetupFarmRecoveryAdapter.LiveMutationObservation(
                Math.toIntExact(sequence), operationId, effectId, target, loaded, fingerprint);
    }

    private static SetupFarmRecoveryAdapter.LiveMutationObservation observeFootprintSnapshot(
            UUID operationId,
            long sequence,
            TypedValue.CoordinateValue frozenCenter,
            ResourceReceipt.WorldMutation mutation,
            PlayerEngineController controller) {
        SetupFarmRecoveryAdapter.requireCompactSnapshotTarget(
                frozenCenter,
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        Math.toIntExact(sequence), mutation.worldEffectId(),
                        SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                        mutation.target(), mutation.beforeFingerprint(), mutation.afterFingerprint()));
        BlockPos center = new BlockPos(
                frozenCenter.x(), frozenCenter.y(), frozenCenter.z());
        String fingerprint = SetupFarmTask.recoveryFootprintFingerprint(
                controller.getWorld(), center);
        return new SetupFarmRecoveryAdapter.LiveMutationObservation(
                Math.toIntExact(sequence), operationId, mutation.worldEffectId(), frozenCenter,
                fingerprint != null, fingerprint);
    }

    /** Rejects a relocated compact footprint before any live-world observation is attempted. */
    static void validateCompactSnapshotTargets(
            TypedValue.CoordinateValue frozenCenter,
            List<ResourceReceipt> receipts) {
        java.util.Objects.requireNonNull(frozenCenter, "frozenCenter");
        for (ResourceReceipt receipt : List.copyOf(
                java.util.Objects.requireNonNull(receipts, "receipts"))) {
            SetupFarmRecoveryAdapter.MutationReceipt local = localReceipt(receipt);
            SetupFarmRecoveryAdapter.requireCompactSnapshotTarget(frozenCenter, local);
        }
    }

    private static SetupFarmRecoveryAdapter.PendingMutationIntent pendingFromState(
            RecoveryCheckpoint checkpoint) {
        Map<String, TypedValue> state = checkpoint.state();
        if (state.containsKey("water_placed")) {
            // Codec-v1 compatibility only. Live block evidence, never this historical bit,
            // decides whether the water mutation settled.
            LiveTaskRecoverySupport.bool(state, "water_placed");
        }
        for (String field : state.keySet()) {
            if (field.startsWith("pending_")
                    && !"pending_present".equals(field)
                    && !PENDING_STATE_FIELDS.contains(field)) {
                throw new IllegalArgumentException("unknown farm pending checkpoint field");
            }
        }
        boolean hasAnyPendingField = false;
        boolean hasAllPendingFields = true;
        for (String field : PENDING_STATE_FIELDS) {
            boolean present = state.containsKey(field);
            hasAnyPendingField |= present;
            hasAllPendingFields &= present;
        }
        boolean markedPresent = LiveTaskRecoverySupport.bool(state, "pending_present");
        if (markedPresent != hasAnyPendingField) {
            throw new IllegalArgumentException("farm pending marker drift");
        }
        if (hasAnyPendingField && !hasAllPendingFields) {
            throw new IllegalArgumentException("farm pending checkpoint is incomplete");
        }
        if ((checkpoint.phase() == RecoveryCheckpoint.Phase.MUTATING)
                != hasAnyPendingField) {
            throw new IllegalArgumentException("farm pending checkpoint phase drift");
        }
        if (!hasAnyPendingField) return null;
        return new SetupFarmRecoveryAdapter.PendingMutationIntent(
                Math.toIntExact(LiveTaskRecoverySupport.count(state, "pending_sequence")),
                UUID.fromString(LiveTaskRecoverySupport.token(state, "pending_effect")),
                SetupFarmRecoveryAdapter.MutationKind.valueOf(
                        LiveTaskRecoverySupport.token(state, "pending_kind")
                                .toUpperCase(java.util.Locale.ROOT)),
                LiveTaskRecoverySupport.coordinate(state, "pending_target"),
                LiveTaskRecoverySupport.digestValue(state, "pending_before"),
                LiveTaskRecoverySupport.digestValue(state, "pending_after"),
                SetupFarmRecoveryAdapter.IntentPhase.valueOf(
                        LiveTaskRecoverySupport.token(state, "pending_phase")
                                .toUpperCase(java.util.Locale.ROOT)));
    }

    private static String identity(
            TypedValue.CoordinateValue anchor,
            TypedValue.CoordinateValue center) {
        return LiveTaskRecoverySupport.digest(
                "setup_farm",
                anchor.dimensionId(), Integer.toString(anchor.x()), Integer.toString(anchor.y()),
                Integer.toString(anchor.z()), center.dimensionId(), Integer.toString(center.x()),
                Integer.toString(center.y()), Integer.toString(center.z()));
    }

    private static ResourceReceipt worldMutationReceipt(
            CaptureRequest request, SetupFarmRecoveryAdapter.MutationReceipt mutation) {
        return new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:farm_mutation_receipt",
                        request.operationId().toString(), request.executionId().toString(),
                        request.contract().stepId(), mutation.effectId().toString()),
                request.current().attemptId(), request.contract().stepId(), mutation.sequence(),
                new ResourceReceipt.WorldMutation(
                        mutation.effectId(), mutation.target(),
                        mutation.beforeStateFingerprint(), mutation.postStateFingerprint()));
    }

    private static ResourceReceipt plannedMutationReceipt(
            CaptureRequest request, SetupFarmRecoveryAdapter.PlannedMutation mutation) {
        return new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:farm_mutation_manifest",
                        request.operationId().toString(), request.contract().stepId(),
                        mutation.effectId().toString()),
                request.current().attemptId(), request.contract().stepId(),
                PLANNED_MANIFEST_SEQUENCE_BASE + mutation.ordinal(),
                new ResourceReceipt.WorldMutation(
                        mutation.effectId(), mutation.target(), mutation.beforeStateFingerprint(),
                        mutation.expectedAfterStateFingerprint()));
    }

    private static List<ResourceReceipt> worldMutationReceipts(RecoveryCheckpoint checkpoint) {
        return worldMutationReceipts(checkpoint.settledReceipts(), checkpoint.activeStepId());
    }

    private static List<ResourceReceipt> worldMutationReceipts(
            List<ResourceReceipt> receipts, String activeStepId) {
        return receipts.stream()
                .filter(receipt -> receipt.stepId().equals(activeStepId)
                        && receipt.payload() instanceof ResourceReceipt.WorldMutation
                        && !isPlannedManifest(receipt))
                .sorted(Comparator.comparingLong(ResourceReceipt::sequence))
                .toList();
    }

    private static List<ResourceReceipt> plannedManifestReceipts(RecoveryCheckpoint checkpoint) {
        return plannedManifestReceipts(checkpoint.settledReceipts(), checkpoint.activeStepId());
    }

    private static List<ResourceReceipt> plannedManifestReceipts(
            List<ResourceReceipt> receipts, String activeStepId) {
        return receipts.stream()
                .filter(receipt -> receipt.stepId().equals(activeStepId)
                        && receipt.payload() instanceof ResourceReceipt.WorldMutation
                        && isPlannedManifest(receipt))
                .sorted(Comparator.comparingLong(ResourceReceipt::sequence))
                .toList();
    }

    private static boolean isPlannedManifest(ResourceReceipt receipt) {
        return receipt.sequence() >= PLANNED_MANIFEST_SEQUENCE_BASE;
    }

    private static List<ResourceReceipt> uniqueWorldReceipts(List<ResourceReceipt> values) {
        Map<Long, ResourceReceipt> bySequence = new LinkedHashMap<>();
        for (ResourceReceipt value : values) {
            ResourceReceipt previous = bySequence.putIfAbsent(value.sequence(), value);
            if (previous != null && !previous.equals(value)) {
                throw new IllegalArgumentException("farm mutation receipt sequence collision");
            }
        }
        return List.copyOf(bySequence.values());
    }

    private static SetupFarmRecoveryAdapter.MutationReceipt localReceipt(ResourceReceipt receipt) {
        ResourceReceipt.WorldMutation mutation = (ResourceReceipt.WorldMutation) receipt.payload();
        return new SetupFarmRecoveryAdapter.MutationReceipt(
                Math.toIntExact(receipt.sequence()), mutation.worldEffectId(),
                SetupFarmRecoveryAdapter.MutationKind.RECOVERED, mutation.target(),
                mutation.beforeFingerprint(), mutation.afterFingerprint());
    }

    private static SetupFarmRecoveryAdapter.PlannedMutation localPlannedMutation(
            ResourceReceipt receipt) {
        ResourceReceipt.WorldMutation mutation = (ResourceReceipt.WorldMutation) receipt.payload();
        return new SetupFarmRecoveryAdapter.PlannedMutation(
                Math.toIntExact(receipt.sequence() - PLANNED_MANIFEST_SEQUENCE_BASE),
                mutation.worldEffectId(), SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                mutation.target(), mutation.beforeFingerprint(), mutation.afterFingerprint());
    }

    private static String mutationDigest(List<ResourceReceipt> receipts) {
        String[] values = new String[receipts.size() * 9];
        int cursor = 0;
        for (ResourceReceipt receipt : receipts) {
            ResourceReceipt.WorldMutation mutation = (ResourceReceipt.WorldMutation) receipt.payload();
            values[cursor++] = Long.toString(receipt.sequence());
            values[cursor++] = mutation.worldEffectId().toString();
            values[cursor++] = mutation.target().dimensionId();
            values[cursor++] = Integer.toString(mutation.target().x());
            values[cursor++] = Integer.toString(mutation.target().y());
            values[cursor++] = Integer.toString(mutation.target().z());
            values[cursor++] = mutation.beforeFingerprint();
            values[cursor++] = mutation.afterFingerprint();
            values[cursor++] = receipt.receiptId().toString();
        }
        return LiveTaskRecoverySupport.digest("setup_farm_mutations", values);
    }
}
