package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestReceipt;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.HarvestStatus;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.tasks.agentic.MineBlockParams;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.base.Task;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Exact-position harvest evidence and bounded reconstruction for {@code mine_block}. */
public final class MineBlockLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {

    @Override public String stepKind() { return AgenticSchemas.STEP_MINE_BLOCK; }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        if (!(exactRoot instanceof MineBlockTask task)) {
            return CaptureResult.failed("mine_root_type_mismatch");
        }
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        LiveTaskCheckpointCapture<MineBlockRecoveryAdapter.Checkpoint> captured =
                task.captureLiveRecoveryCheckpoint(
                        request.operationId(), request.hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget());
        if (captured.status() != LiveTaskCheckpointCapture.Status.CAPTURED) {
            return CaptureResult.failed(captured.reasonToken());
        }
        MineBlockRecoveryAdapter.Checkpoint local = captured.checkpoint();
        if (!request.operationId().equals(local.operationId())) {
            return CaptureResult.failed("mine_operation_mismatch");
        }
        if (local.harvestReceipts().stream().anyMatch(receipt ->
                receipt.status() == HarvestStatus.AMBIGUOUS)) {
            return CaptureResult.failed("mine_receipt_ambiguous");
        }
        String identity = identity(local);
        List<ResourceReceipt> receipts = new ArrayList<>();
        long credited = local.priorCreditedUnits();
        for (HarvestReceipt harvest : local.harvestReceipts()) {
            if (harvest.status() != HarvestStatus.CREDITED) continue;
            ResourceKey key = ResourceKey.simple("minecraft:item", harvest.outputItemId());
            ResourceEffect output = LiveTaskRecoverySupport.uniqueOutput(request.contract(), key)
                    .orElse(null);
            if (output == null) return CaptureResult.failed("mine_output_contract_ambiguous");
            credited = Math.addExact(credited, harvest.outputUnits());
            receipts.add(LiveTaskRecoverySupport.inventoryCredit(
                    request, output, key, harvest.outputUnits(), harvest.sequence(),
                    Integer.toString(harvest.sequence())));
        }
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put("identity", new TypedValue.DigestValue("sha256", identity));
        state.put("target", new TypedValue.TokenValue(local.targetBlockToken()));
        state.put("maximum_blocks", new TypedValue.CountValue(local.maximumBlocks()));
        state.put("radius_milli", new TypedValue.CountValue(local.radiusMilliBlocks()));
        state.put("timeout_millis", new TypedValue.CountValue(local.timeoutMillis()));
        state.put("tool_containers", new TypedValue.CountValue(
                local.toolAcquireMaximumContainers()));
        state.put("tool_climb", new TypedValue.CountValue(local.toolAcquireClimbBudget()));
        long settledMutations = local.harvestReceipts().stream()
                .filter(MineBlockLiveTaskRecoveryBridge::isSettledMutation).count();
        state.put("mutated_blocks", new TypedValue.CountValue(
                local.priorMutatedBlocks() + settledMutations));
        state.put("credited_units", new TypedValue.CountValue(credited));
        state.put("local_phase", new TypedValue.TokenValue(local.phaseToken()));
        HarvestReceipt inFlight = local.harvestReceipts().stream()
                .filter(receipt -> receipt.status() == HarvestStatus.BROKEN_PENDING_CREDIT
                        || receipt.status() == HarvestStatus.OUTPUT_OBSERVED)
                .findFirst().orElse(null);
        if (inFlight != null) {
            state.put("active_sequence", new TypedValue.CountValue(inFlight.sequence()));
            state.put("active_position", inFlight.position());
            state.put("active_status", new TypedValue.TokenValue(
                    inFlight.status().name().toLowerCase(java.util.Locale.ROOT)));
            state.put("active_block", new TypedValue.ResourceValue(
                    ResourceKey.simple("minecraft:block", inFlight.blockId())));
            if (inFlight.outputItemId() != null) {
                state.put("active_output", new TypedValue.ResourceValue(
                        ResourceKey.simple("minecraft:item", inFlight.outputItemId())));
                state.put("active_units", new TypedValue.CountValue(inFlight.outputUnits()));
            }
        }
        RecoveryCheckpoint.Phase phase = "terminal_completion".equals(request.causeToken())
                ? RecoveryCheckpoint.Phase.COMPLETE
                : local.harvestReceipts().isEmpty()
                ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : inFlight == null
                ? RecoveryCheckpoint.Phase.VERIFYING
                : RecoveryCheckpoint.Phase.MUTATING;
        RecoveryCheckpoint checkpoint = LiveTaskRecoverySupport.checkpoint(
                request, phase, state, receipts);
        return CaptureResult.ok(checkpoint, receipts, List.of(identity));
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        try {
            MineBlockRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            if (spec.remainingBlocks() < 1) {
                return ReconstructionResult.failed("mine_already_complete");
            }
            return ReconstructionResult.ok(task(spec, spec.remainingBlocks(), request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("mine_checkpoint_invalid");
        }
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        try {
            if (!request.contract().stepId().equals(action.stepId())
                    || request.contract().order() != action.stepOrder()) {
                return ReconstructionResult.failed("mine_replay_identity_mismatch");
            }
            MineBlockRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            int bounded = Math.toIntExact(Math.min(
                    spec.remainingBlocks(), action.outstandingUnits()));
            if (bounded < 1) return ReconstructionResult.failed("mine_replay_empty");
            return ReconstructionResult.ok(task(spec, bounded, request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("mine_checkpoint_invalid");
        }
    }

    static MineBlockRecoveryAdapter.RestartSpec decode(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_MINE_BLOCK, frozenStep, contract, checkpoint);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        Map<String, TypedValue> state = checkpoint.state();
        String target = LiveTaskRecoverySupport.token(state, "target");
        Map<String, String> args = LiveTaskRecoverySupport.normalizedArgs(frozenStep);
        String frozenTarget = args.get("blockid");
        if (frozenTarget == null || frozenTarget.isBlank()) frozenTarget = args.get("block");
        if (frozenTarget == null || !target.equals(frozenTarget.strip())) {
            throw new IllegalArgumentException("mine frozen target drift");
        }
        int maximum = Math.toIntExact(LiveTaskRecoverySupport.count(state, "maximum_blocks"));
        int mutated = Math.toIntExact(LiveTaskRecoverySupport.count(state, "mutated_blocks"));
        long credited = LiveTaskRecoverySupport.count(state, "credited_units");
        long radius = LiveTaskRecoverySupport.count(state, "radius_milli");
        long timeout = LiveTaskRecoverySupport.count(state, "timeout_millis");
        int containers = Math.toIntExact(LiveTaskRecoverySupport.count(state, "tool_containers"));
        int climb = Math.toIntExact(LiveTaskRecoverySupport.count(state, "tool_climb"));
        String actualIdentity = identity(
                target, maximum, radius, timeout, containers, climb);
        if (!actualIdentity.equals(LiveTaskRecoverySupport.digestValue(state, "identity"))) {
            throw new IllegalArgumentException("mine frozen identity drift");
        }
        if (mutated < 0 || mutated > maximum) {
            throw new IllegalArgumentException("mine mutated count out of bounds");
        }
        MineBlockRecoveryAdapter.HarvestReceipt pending = null;
        if (state.containsKey("active_position")) {
            MineBlockRecoveryAdapter.HarvestStatus status =
                    MineBlockRecoveryAdapter.HarvestStatus.valueOf(
                            LiveTaskRecoverySupport.token(state, "active_status")
                                    .toUpperCase(java.util.Locale.ROOT));
            if (status != HarvestStatus.BROKEN_PENDING_CREDIT
                    && status != HarvestStatus.OUTPUT_OBSERVED) {
                throw new IllegalArgumentException("mine active status is not pending");
            }
            String outputItem = null;
            long outputUnits = 0L;
            if (status == HarvestStatus.OUTPUT_OBSERVED) {
                TypedValue.ResourceValue output = (TypedValue.ResourceValue) state.get("active_output");
                if (output == null || !"minecraft:item".equals(output.value().registryId())) {
                    throw new IllegalArgumentException("mine active output missing");
                }
                outputItem = output.value().resourceId();
                outputUnits = LiveTaskRecoverySupport.count(state, "active_units");
            }
            TypedValue.ResourceValue block = (TypedValue.ResourceValue) state.get("active_block");
            if (block == null || !"minecraft:block".equals(block.value().registryId())) {
                throw new IllegalArgumentException("mine active block missing");
            }
            pending = new MineBlockRecoveryAdapter.HarvestReceipt(
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, "active_sequence")),
                    LiveTaskRecoverySupport.coordinate(state, "active_position"),
                    block.value().resourceId(), status, outputItem, outputUnits);
        }
        return new MineBlockRecoveryAdapter.RestartSpec(
                target, maximum, maximum - mutated, radius / 1000.0, timeout / 1000.0,
                containers, climb, checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget(), credited, pending);
    }

    private static MineBlockTask task(
            MineBlockRecoveryAdapter.RestartSpec spec,
            int maximumBlocks,
            ReconstructionRequest request) {
        return new MineBlockTask(
                new MineBlockParams(
                        spec.targetBlockToken(), maximumBlocks, spec.radius(),
                        spec.timeoutSeconds(), spec.toolAcquireMaximumContainers(),
                        spec.toolAcquireClimbBudget()),
                request.context().runState(),
                request.context().reservations(),
                spec.maximumBlocks(),
                spec.maximumBlocks() - spec.remainingBlocks(),
                spec.priorCreditedUnits(),
                spec.pendingHarvest(),
                spec.hardDeadlineEpochMs(),
                spec.remainingActiveTickBudget());
    }

    private static String identity(MineBlockRecoveryAdapter.Checkpoint checkpoint) {
        return identity(checkpoint.targetBlockToken(), checkpoint.maximumBlocks(),
                checkpoint.radiusMilliBlocks(), checkpoint.timeoutMillis(),
                checkpoint.toolAcquireMaximumContainers(), checkpoint.toolAcquireClimbBudget());
    }

    private static String identity(
            String target, int maximum, long radius, long timeout, int containers, int climb) {
        return LiveTaskRecoverySupport.digest(
                "mine_block", target, Integer.toString(maximum), Long.toString(radius),
                Long.toString(timeout), Integer.toString(containers), Integer.toString(climb));
    }

    private static boolean isSettledMutation(HarvestReceipt receipt) {
        return receipt.status() == HarvestStatus.CREDITED
                || receipt.status() == HarvestStatus.NO_OUTPUT_WRONG_TOOL
                || receipt.status() == HarvestStatus.LOST_OUTPUT;
    }
}
