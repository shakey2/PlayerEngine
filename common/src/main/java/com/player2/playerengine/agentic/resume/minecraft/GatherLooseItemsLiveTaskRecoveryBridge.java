package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.GatherLooseItemsRecoveryAdapter;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.base.Task;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Honest exact-root capture/reconstruction for {@code gather_loose_items}. */
public final class GatherLooseItemsLiveTaskRecoveryBridge implements LiveTaskRecoveryBridge {

    @Override public String stepKind() { return AgenticSchemas.STEP_GATHER_LOOSE_ITEMS; }

    @Override
    public CaptureResult capture(Task exactRoot, CaptureRequest request) {
        if (!(exactRoot instanceof GatherLooseItemsTask task)) {
            return CaptureResult.failed("gather_root_type_mismatch");
        }
        String invalid = LiveTaskRecoverySupport.validateCapture(stepKind(), request);
        if (invalid != null) return CaptureResult.failed(invalid);
        LiveTaskCheckpointCapture<GatherLooseItemsRecoveryAdapter.Checkpoint> captured =
                task.captureLiveRecoveryCheckpoint(
                        request.operationId(), request.hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget());
        if (captured.status() != LiveTaskCheckpointCapture.Status.CAPTURED) {
            return CaptureResult.failed(captured.reasonToken());
        }
        GatherLooseItemsRecoveryAdapter.Checkpoint local = captured.checkpoint();
        if (!request.operationId().equals(local.operationId())) {
            return CaptureResult.failed("gather_operation_mismatch");
        }
        long confirmed = local.confirmedAcquiredUnits();
        if (confirmed > local.maximumItems()) {
            return CaptureResult.failed("gather_receipt_overflow");
        }
        String identity = identity(local);
        List<ResourceReceipt> receipts = new ArrayList<>();
        long sequence = 0L;
        for (GatherLooseItemsRecoveryAdapter.AcquiredReceipt acquired : local.acquiredReceipts()) {
            ResourceKey key = ResourceKey.simple("minecraft:item", acquired.itemId());
            ResourceEffect output = LiveTaskRecoverySupport.uniqueOutput(request.contract(), key)
                    .orElse(null);
            if (output == null) return CaptureResult.failed("gather_output_contract_ambiguous");
            // After a pause the next attempt can gather more of the same item: that is another receipt.
            receipts.add(LiveTaskRecoverySupport.inventoryCredit(
                    request, output, key, acquired.units(), sequence++,
                    request.current().attemptId() + ":" + acquired.itemId()));
        }
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put("identity", new TypedValue.DigestValue("sha256", identity));
        state.put("radius_milli", new TypedValue.CountValue(local.radiusMilliBlocks()));
        state.put("settle_millis", new TypedValue.CountValue(local.settleMillis()));
        state.put("timeout_millis", new TypedValue.CountValue(local.timeoutMillis()));
        state.put("maximum_items", new TypedValue.CountValue(local.maximumItems()));
        state.put("maximum_stacks", new TypedValue.CountValue(local.maximumStacks()));
        state.put("free_inventory", new TypedValue.BooleanValue(local.freeInventoryIfFull()));
        state.put("confirmed_units", new TypedValue.CountValue(confirmed));
        state.put("confirmed_stacks", new TypedValue.CountValue(local.confirmedStacks()));
        state.put("local_phase", new TypedValue.TokenValue(local.phaseToken()));
        RecoveryCheckpoint.Phase phase = "terminal_completion".equals(request.causeToken())
                ? RecoveryCheckpoint.Phase.COMPLETE
                : confirmed == 0L
                ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : RecoveryCheckpoint.Phase.VERIFYING;
        RecoveryCheckpoint checkpoint = LiveTaskRecoverySupport.checkpoint(
                request, phase, state, receipts);
        // The ticket takes each identity once, and an earlier attempt of this step has given it already.
        boolean known = state.get("identity").equals(request.current().state().get("identity"));
        return CaptureResult.ok(checkpoint, receipts, known ? List.of() : List.of(identity));
    }

    @Override
    public ReconstructionResult reconstructOriginal(ReconstructionRequest request) {
        try {
            GatherLooseItemsRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            if (spec.remainingItems() < 1) {
                return ReconstructionResult.failed("gather_already_complete");
            }
            if (spec.remainingStacks() < 1) {
                return ReconstructionResult.failed("gather_stack_bound_complete");
            }
            return ReconstructionResult.ok(task(
                    spec, spec.remainingItems(), spec.remainingStacks(), request));
        } catch (IllegalArgumentException invalid) {
            return ReconstructionResult.failed("gather_checkpoint_invalid");
        }
    }

    @Override
    public ReconstructionResult reconstructReplay(
            ReconstructionRequest request, RecoveryOverlay.ReplayAction action) {
        try {
            if (!request.contract().stepId().equals(action.stepId())
                    || request.contract().order() != action.stepOrder()) {
                return ReconstructionResult.failed("gather_replay_identity_mismatch");
            }
            GatherLooseItemsRecoveryAdapter.RestartSpec spec = decode(
                    request.frozenStep(), request.contract(), request.persistedCheckpoint());
            int bounded = Math.toIntExact(Math.min(
                    spec.remainingItems(), action.outstandingUnits()));
            if (bounded < 1 || spec.remainingStacks() < 1) {
                return ReconstructionResult.failed("gather_replay_empty");
            }
            return ReconstructionResult.ok(task(
                    spec, bounded, Math.min(spec.remainingStacks(), Math.toIntExact(action.batchCount())),
                    request));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return ReconstructionResult.failed("gather_checkpoint_invalid");
        }
    }

    static GatherLooseItemsRecoveryAdapter.RestartSpec decode(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_GATHER_LOOSE_ITEMS, frozenStep, contract, checkpoint);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        Map<String, TypedValue> state = checkpoint.state();
        List<String> filters = parseFilters(frozenStep);
        long radius = LiveTaskRecoverySupport.count(state, "radius_milli");
        long settle = LiveTaskRecoverySupport.count(state, "settle_millis");
        long timeout = LiveTaskRecoverySupport.count(state, "timeout_millis");
        int maximum = Math.toIntExact(LiveTaskRecoverySupport.count(state, "maximum_items"));
        int stacks = Math.toIntExact(LiveTaskRecoverySupport.count(state, "maximum_stacks"));
        long confirmed = LiveTaskRecoverySupport.count(state, "confirmed_units");
        int confirmedStacks = Math.toIntExact(
                LiveTaskRecoverySupport.count(state, "confirmed_stacks"));
        String actualIdentity = identity(filters, radius, settle, timeout, maximum, stacks,
                LiveTaskRecoverySupport.bool(state, "free_inventory"));
        if (!actualIdentity.equals(LiveTaskRecoverySupport.digestValue(state, "identity"))) {
            throw new IllegalArgumentException("gather frozen identity drift");
        }
        if (confirmed > maximum || confirmedStacks > stacks) {
            throw new IllegalArgumentException("gather confirmed overflow");
        }
        return new GatherLooseItemsRecoveryAdapter.RestartSpec(
                filters,
                radius / 1000.0,
                settle / 1000.0,
                timeout / 1000.0,
                maximum,
                Math.toIntExact(maximum - confirmed),
                stacks,
                stacks - confirmedStacks,
                LiveTaskRecoverySupport.bool(state, "free_inventory"),
                checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
    }

    private static GatherLooseItemsTask task(
            GatherLooseItemsRecoveryAdapter.RestartSpec spec,
            int attemptItems,
            int attemptStacks,
            ReconstructionRequest request) {
        GatherLooseItemsParams params = new GatherLooseItemsParams(
                spec.radius(), attemptItems, attemptStacks, spec.settleSeconds(),
                spec.timeoutSeconds(), spec.freeInventoryIfFull(), spec.itemFilters());
        return new GatherLooseItemsTask(
                params, request.context().runState(), spec.maximumItems(), spec.maximumStacks(),
                spec.maximumItems() - spec.remainingItems(),
                spec.maximumStacks() - spec.remainingStacks());
    }

    private static List<String> parseFilters(AgenticStepSpec step) {
        String raw = LiveTaskRecoverySupport.normalizedArgs(step).get("itemfilters");
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing gather filters");
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String value = token.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) values.add(value);
        }
        if (values.isEmpty()) throw new IllegalArgumentException("missing gather filters");
        List<String> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return List.copyOf(sorted);
    }

    private static String identity(GatherLooseItemsRecoveryAdapter.Checkpoint checkpoint) {
        return identity(checkpoint.itemFilters(), checkpoint.radiusMilliBlocks(),
                checkpoint.settleMillis(), checkpoint.timeoutMillis(), checkpoint.maximumItems(),
                checkpoint.maximumStacks(), checkpoint.freeInventoryIfFull());
    }

    private static String identity(
            List<String> filters,
            long radius,
            long settle,
            long timeout,
            int maximum,
            int stacks,
            boolean freeInventory) {
        return LiveTaskRecoverySupport.digest(
                "gather_loose_items",
                String.join("\u001f", filters),
                Long.toString(radius), Long.toString(settle), Long.toString(timeout),
                Integer.toString(maximum), Integer.toString(stacks),
                Boolean.toString(freeInventory));
    }
}
