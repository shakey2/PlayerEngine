package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.FarmWaypointService;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.tasks.farming.SugarCaneSetupTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;

/** Cane-specific codec and live reconstruction called by the sole setup_farm bridge. */
public final class SugarCaneSetupRecoverySupport {
    private static final String PLOT_KIND = "plot_kind";
    private static final String VERSION = "cane_checkpoint_version";
    private static final String OPERATION = "permit_operation_id";
    private static final String ANCHOR = "command_anchor";
    private static final String SOURCE = "source";
    private static final String DIRECTION = "direction";
    private static final String WAYPOINT = "waypoint_id";
    private static final String PHASE = "local_phase";
    private static final String FOOTPRINT = "footprint_digest";
    private static final String COUNTERS = "counters";
    private static final String PENDING_SEQUENCE = "pending_sequence";
    private static final String PENDING_EFFECT = "pending_effect";
    private static final String PENDING_META = "pending_meta";
    private static final String PENDING_TARGET = "pending_target";
    private static final String PENDING_BEFORE = "pending_before";
    private static final String PENDING_AFTER = "pending_after";

    private static final long SNAPSHOT_SEQUENCE =
            SugarCaneSetupRecoveryAdapter.MAX_SEQUENCE + 1L;
    private static final long PENDING_SEQUENCE_BASE = 1_000_000L;

    private SugarCaneSetupRecoverySupport() {}

    public static LiveTaskRecoveryBridge.CaptureResult capture(
            SugarCaneSetupTask task, LiveTaskRecoveryBridge.CaptureRequest request) {
        if (task == null) return LiveTaskRecoveryBridge.CaptureResult.failed("cane_root_type_mismatch");
        String invalid = LiveTaskRecoverySupport.validateCapture(
                AgenticSchemas.STEP_SETUP_FARM, request);
        if (invalid != null) return LiveTaskRecoveryBridge.CaptureResult.failed(invalid);
        var captured = task.captureLiveRecoveryCheckpoint(request.operationId(),
                request.hardDeadlineEpochMs(), request.remainingActiveTickBudget());
        if (captured.status() != LiveTaskCheckpointCapture.Status.CAPTURED)
            return LiveTaskRecoveryBridge.CaptureResult.failed(captured.reasonToken());
        var local = captured.checkpoint();
        if (request.contract().worldEffects().size() != 1
                || !request.contract().worldEffects().get(0).target().equals(local.source()))
            return LiveTaskRecoveryBridge.CaptureResult.failed("cane_world_contract_mismatch");
        Map<String, TypedValue> state = encode(local);
        RecoveryCheckpoint.Phase outerPhase = local.phase()
                == SugarCaneSetupRecoveryAdapter.Phase.DONE
                ? RecoveryCheckpoint.Phase.COMPLETE
                : local.pending() != null ? RecoveryCheckpoint.Phase.MUTATING
                : local.mutationUnits() == 0 ? RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                : RecoveryCheckpoint.Phase.VERIFYING;
        List<ResourceReceipt> compact = compactReceipts(
                local, request.current().attemptId(), request.current().activeStepId());
        List<ResourceReceipt> retained = new ArrayList<>();
        for (ResourceReceipt receipt : request.current().settledReceipts()) {
            if (receipt.stepId().equals(request.current().activeStepId())
                    && isCaneCompactSequence(receipt.sequence())) continue;
            retained.add(receipt);
        }
        if (retained.size() + compact.size() > RecoverySchema.MAX_RECEIPTS)
            return LiveTaskRecoveryBridge.CaptureResult.failed(
                    "cane_checkpoint_receipt_capacity");
        retained.addAll(compact);
        RecoveryCheckpoint checkpoint;
        try { checkpoint = new RecoveryCheckpoint(
                request.current().checkpointId(), request.current().cursor(),
                request.current().activeStepId(), outerPhase,
                request.current().attemptId(), local.hardDeadlineEpochMs(),
                local.remainingActiveTicks(), request.current().checkpointCodecId(),
                request.current().checkpointCodecVersion(), state, retained);
        } catch (IllegalArgumentException sizeOrShape) {
            return LiveTaskRecoveryBridge.CaptureResult.failed(
                    "cane_checkpoint_capacity_or_shape");
        }
        // Intermediate intents stay in the current checkpoint; returning every one would
        // exhaust the shared 256-receipt boundary ledger.
        List<ResourceReceipt> boundary = local.phase() == SugarCaneSetupRecoveryAdapter.Phase.DONE
                ? List.of(compact.get(0)) : List.of();
        return LiveTaskRecoveryBridge.CaptureResult.ok(
                checkpoint, boundary, List.of(local.footprintDigest()));
    }

    private static boolean isCaneCompactSequence(long sequence) {
        return sequence == SNAPSHOT_SEQUENCE
                || sequence >= PENDING_SEQUENCE_BASE
                && sequence <= PENDING_SEQUENCE_BASE + SugarCaneSetupRecoveryAdapter.MAX_SEQUENCE;
    }

    /** One compact snapshot and, when needed, one write-ahead exact-target manifest. */
    public static List<ResourceReceipt> compactReceipts(
            SugarCaneSetupRecoveryAdapter.Checkpoint local, UUID attemptId, String stepId) {
        UUID snapshotEffect = RecoveryIds.semanticId("playerengine:cane_snapshot_effect",
                local.operationId().toString(), local.source().toString());
        ResourceReceipt snapshot = new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:cane_snapshot_receipt",
                        snapshotEffect.toString(), local.footprintDigest()),
                attemptId, stepId, SNAPSHOT_SEQUENCE,
                new ResourceReceipt.WorldMutation(snapshotEffect, local.source(),
                        local.footprintDigest(), local.footprintDigest()));
        if (local.pending() == null) return List.of(snapshot);
        var pending = local.pending();
        ResourceReceipt manifest = new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:cane_pending_manifest",
                        pending.effectId().toString()),
                attemptId, stepId, PENDING_SEQUENCE_BASE + pending.sequence(),
                new ResourceReceipt.WorldMutation(pending.effectId(), pending.target(),
                        pending.before(), pending.after()));
        return List.of(snapshot, manifest);
    }

    private static void validateCompactReceipts(
            RecoveryCheckpoint checkpoint, SugarCaneSetupRecoveryAdapter.Checkpoint local) {
        List<ResourceReceipt> expected = compactReceipts(
                local, checkpoint.attemptId(), checkpoint.activeStepId());
        List<ResourceReceipt> actual = checkpoint.settledReceipts().stream()
                .filter(receipt -> receipt.stepId().equals(checkpoint.activeStepId())
                        && isCaneCompactSequence(receipt.sequence()))
                .toList();
        if (!actual.equals(expected)) {
            throw new IllegalArgumentException("cane compact receipt drift");
        }
    }
    /** Exactly ten base fields and at most six pending fields fit the checkpoint field cap. */
    public static Map<String, TypedValue> encode(
            SugarCaneSetupRecoveryAdapter.Checkpoint value) {
        Objects.requireNonNull(value, "checkpoint");
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put(PLOT_KIND, new TypedValue.TokenValue(SugarCaneSetupRecoveryAdapter.KIND));
        state.put(VERSION, new TypedValue.CountValue(value.version()));
        state.put(OPERATION, new TypedValue.TokenValue(value.operationId().toString()));
        state.put(ANCHOR, value.commandAnchor());
        state.put(SOURCE, value.source());
        state.put(DIRECTION, new TypedValue.TokenValue(value.direction().name()));
        state.put(WAYPOINT, new TypedValue.TokenValue(value.preparedWaypointId()));
        state.put(PHASE, new TypedValue.TokenValue(value.phase().name()));
        state.put(FOOTPRINT, new TypedValue.DigestValue("sha256", value.footprintDigest()));
        state.put(COUNTERS, new TypedValue.TokenValue(String.join(".",
                Integer.toString(value.mutationUnits()),
                Integer.toString(value.sequenceHighWater()),
                Integer.toString(value.repairPasses()),
                Integer.toString(value.waterSettleTicks()),
                Integer.toString(value.initialFreeStarters()),
                Integer.toString(value.plantedThisRun()),
                value.sourcePlacementIssued() ? "1" : "0",
                SugarCaneSetupRecoveryAdapter.packAttempts(value.targetAttempts()))));
        var pending = value.pending();
        if (pending != null) {
            state.put(PENDING_SEQUENCE, new TypedValue.CountValue(pending.sequence()));
            state.put(PENDING_EFFECT, new TypedValue.TokenValue(pending.effectId().toString()));
            state.put(PENDING_META, new TypedValue.TokenValue(pending.kind().name()
                    + "." + pending.inventoryBefore() + "." + pending.phase().name()));
            state.put(PENDING_TARGET, pending.target());
            state.put(PENDING_BEFORE, new TypedValue.DigestValue("sha256", pending.before()));
            state.put(PENDING_AFTER, new TypedValue.DigestValue("sha256", pending.after()));
        }
        return Map.copyOf(state);
    }

    public static SugarCaneSetupRecoveryAdapter.Checkpoint decode(
            RecoveryCheckpoint checkpoint) {
        Map<String, TypedValue> state = checkpoint.state();
        if (!SugarCaneSetupRecoveryAdapter.KIND.equals(
                LiveTaskRecoverySupport.token(state, PLOT_KIND)))
            throw new IllegalArgumentException("cane kind");
        int version = Math.toIntExact(LiveTaskRecoverySupport.count(state, VERSION));
        TypedValue.CoordinateValue anchor = LiveTaskRecoverySupport.coordinate(state, ANCHOR);
        TypedValue.CoordinateValue source = LiveTaskRecoverySupport.coordinate(state, SOURCE);
        UUID operation = UUID.fromString(LiveTaskRecoverySupport.token(state, OPERATION));
        Direction direction = Direction.valueOf(LiveTaskRecoverySupport.token(state, DIRECTION));
        String waypoint = LiveTaskRecoverySupport.token(state, WAYPOINT);
        var phase = SugarCaneSetupRecoveryAdapter.Phase.valueOf(
                LiveTaskRecoverySupport.token(state, PHASE));
        String footprint = LiveTaskRecoverySupport.digestValue(state, FOOTPRINT);
        String[] counts = LiveTaskRecoverySupport.token(state, COUNTERS).split("\\.", -1);
        if (counts.length != 8) throw new IllegalArgumentException("cane counters");
        int[] c = new int[7];
        for (int i = 0; i < c.length; i++) c[i] = Integer.parseInt(counts[i]);
        if (c[6] != 0 && c[6] != 1) throw new IllegalArgumentException("cane source flag");
        SugarCaneSetupRecoveryAdapter.PendingMutation pending = null;
        if (state.containsKey(PENDING_SEQUENCE)) {
            String[] meta = LiveTaskRecoverySupport.token(state, PENDING_META).split("\\.", -1);
            if (meta.length != 3) throw new IllegalArgumentException("cane pending meta");
            pending = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                    Math.toIntExact(LiveTaskRecoverySupport.count(state, PENDING_SEQUENCE)),
                    UUID.fromString(LiveTaskRecoverySupport.token(state, PENDING_EFFECT)),
                    SugarCaneSetupRecoveryAdapter.MutationKind.valueOf(meta[0]),
                    LiveTaskRecoverySupport.coordinate(state, PENDING_TARGET),
                    LiveTaskRecoverySupport.digestValue(state, PENDING_BEFORE),
                    LiveTaskRecoverySupport.digestValue(state, PENDING_AFTER),
                    Integer.parseInt(meta[1]),
                    SugarCaneSetupRecoveryAdapter.IntentPhase.valueOf(meta[2]));
        } else if (state.keySet().stream().anyMatch(k -> k.startsWith("pending_"))) {
            throw new IllegalArgumentException("partial cane pending intent");
        }
        if (!state.keySet().equals(encodeKeys(pending != null)))
            throw new IllegalArgumentException("unexpected cane checkpoint fields");
        var local = new SugarCaneSetupRecoveryAdapter.Checkpoint(
                version, SugarCaneSetupRecoveryAdapter.KIND, operation, anchor, source,
                direction, waypoint, phase, footprint, c[0], c[1], c[2], c[3],
                c[4], c[5], c[6] == 1, pending,
                SugarCaneSetupRecoveryAdapter.unpackAttempts(counts[7]),
                checkpoint.hardDeadlineEpochMs(), checkpoint.remainingActiveTickBudget());
        validateCompactReceipts(checkpoint, local);
        return local;
    }

    private static Set<String> encodeKeys(boolean pending) {
        if (!pending) return Set.of(PLOT_KIND, VERSION, OPERATION, ANCHOR, SOURCE,
                DIRECTION, WAYPOINT, PHASE, FOOTPRINT, COUNTERS);
        return Set.of(PLOT_KIND, VERSION, OPERATION, ANCHOR, SOURCE,
                DIRECTION, WAYPOINT, PHASE, FOOTPRINT, COUNTERS,
                PENDING_SEQUENCE, PENDING_EFFECT, PENDING_META, PENDING_TARGET,
                PENDING_BEFORE, PENDING_AFTER);
    }

    public static LiveTaskRecoveryBridge.ReconstructionResult reconstructOriginal(
            LiveTaskRecoveryBridge.ReconstructionRequest request) {
        try { return LiveTaskRecoveryBridge.ReconstructionResult.ok(reconstruct(request)); }
        catch (IllegalArgumentException | ArithmeticException invalid) {
            return LiveTaskRecoveryBridge.ReconstructionResult.failed("cane_checkpoint_invalid");
        }
    }

    public static LiveTaskRecoveryBridge.ReconstructionResult reconstructReplay(
            LiveTaskRecoveryBridge.ReconstructionRequest request,
            RecoveryOverlay.ReplayAction action) {
        if (!request.contract().stepId().equals(action.stepId())
                || request.contract().order() != action.stepOrder()
                || action.batchCount() != 1L || action.outstandingUnits() != 1L)
            return LiveTaskRecoveryBridge.ReconstructionResult.failed("cane_replay_identity_mismatch");
        return reconstructOriginal(request);
    }

    /** Strict cane dispatch gate for the sole setup_farm bridge and live cash-in. */
    public static SugarCaneSetupRecoveryAdapter.Checkpoint validateFrozenCheckpoint(
            AgenticStepSpec frozenStep,
            com.player2.playerengine.agentic.resume.StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        String invalid = LiveTaskRecoverySupport.validateReconstruction(
                AgenticSchemas.STEP_SETUP_FARM, frozenStep, contract, checkpoint);
        if (invalid != null) throw new IllegalArgumentException(invalid);
        var cp = decode(checkpoint);
        if (contract.worldEffects().size() != 1
                || !cp.source().equals(contract.worldEffects().get(0).target()))
            throw new IllegalArgumentException("cane world contract");
        validateFrozenArgs(frozenStep, cp.source());
        return cp;
    }
    private static SugarCaneSetupTask reconstruct(
            LiveTaskRecoveryBridge.ReconstructionRequest request) {
        var cp = validateFrozenCheckpoint(
                request.frozenStep(), request.contract(), request.persistedCheckpoint());
        var restart = new SugarCaneSetupRecoveryAdapter.RestartSpec(
                cp, request.persistedCheckpoint().attemptId());
        SugarCaneSetupTask task = new SugarCaneSetupTask(
                pos(cp.commandAnchor()), cp.source().dimensionId(), pos(cp.source()),
                request.context().runState(), cp.operationId(), restart.attemptId(),
                RecoveryFaultInjector.NONE, restart);
        task.bindMaterialReservations(request.context().reservations());
        return task;
    }

    private static void validateFrozenArgs(
            AgenticStepSpec step, TypedValue.CoordinateValue source) {
        Map<String, String> args = LiveTaskRecoverySupport.normalizedArgs(step);
        if (!"sugar_cane".equals(args.get("kind")))
            throw new IllegalArgumentException("cane frozen step kind");
        boolean x = args.containsKey("x"), y = args.containsKey("y"), z = args.containsKey("z");
        if (x != y || y != z) throw new IllegalArgumentException("partial cane coordinate");
        if (x && (source.x() != Integer.parseInt(args.get("x"))
                || source.y() != Integer.parseInt(args.get("y"))
                || source.z() != Integer.parseInt(args.get("z"))))
            throw new IllegalArgumentException("cane source drift");
    }

    /** Read-only live evidence; the adapter decides whether a pending receipt may be settled. */
    public static SugarCaneSetupRecoveryAdapter.LiveObservation observeLive(
            UUID operationId, RecoveryCheckpoint checkpoint, PlayerEngineController controller) {
        var cp = decode(checkpoint);
        if (controller == null || controller.getWorld() == null)
            return new SugarCaneSetupRecoveryAdapter.LiveObservation(
                    false, cp.source().dimensionId(), null, null, -1, null, false);
        String dimension = controller.getWorld().dimension().location().toString();
        if (!dimension.equals(cp.source().dimensionId()))
            return new SugarCaneSetupRecoveryAdapter.LiveObservation(
                    false, dimension, null, null, -1, null, false);
        try {
            var route = EllieGPSRouter.forServer(controller.getWorld().getServer())
                    .resolve(controller);
            if (!route.available()) return invalidLive(cp, dimension);
            var access = route.access();
            WaypointRecord record = access.byPosition(dimension, pos(cp.source()));
            if (record == null || !cp.preparedWaypointId().equals(record.id)
                    || record.farmData() == null || !record.farmData().isSugarCaneTrench()
                    || record.farmData().direction().orElse(null) != cp.direction())
                return invalidLive(cp, dimension);
            var read = FarmWaypointService.readCaneIntent(record);
            if (read.status() == FarmWaypointService.CaneIntentStatus.MALFORMED)
                return invalidLive(cp, dimension);
            SugarCaneSetupRecoveryAdapter.PendingMutation durable = null;
            if (read.status() == FarmWaypointService.CaneIntentStatus.VALID) {
                var intent = read.intent();
                if (!intent.botId().equals(controller.getEntity().getUUID().toString())
                        || !intent.operationId().equals(cp.operationId().toString()))
                    return invalidLive(cp, dimension);
                durable = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                        intent.sequence(), RecoveryIds.semanticId("playerengine:cane_mutation",
                                intent.operationId(), Integer.toString(intent.sequence())),
                        SugarCaneSetupRecoveryAdapter.MutationKind.valueOf(intent.kind()),
                        new TypedValue.CoordinateValue(dimension,
                                intent.target().getX(), intent.target().getY(), intent.target().getZ()),
                        intent.beforeDigest(), intent.afterDigest(), intent.inventoryBefore(),
                        intent.inputIssued()
                                ? SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED
                                : SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED);
                if (cp.pending() != null && !cp.pending().equals(durable))
                    return invalidLive(cp, dimension);
            }
            String footprint = SugarCaneSetupTask.footprintDigest(
                    controller.getWorld(), pos(cp.source()), cp.direction());
            var active = cp.pending() == null ? durable : cp.pending();
            String target = null;
            int count = -1;
            if (active != null) {
                BlockPos at = pos(active.target());
                if (!ChunkReadiness.isReady(controller.getWorld(), at))
                    return new SugarCaneSetupRecoveryAdapter.LiveObservation(
                            false, dimension, footprint, null, -1, durable, false);
                target = SugarCaneSetupTask.targetDigest(controller.getWorld(), at);
                count = switch (active.kind()) {
                    case CLEAR_CHANNEL -> 0;
                    case PLACE_SOURCE -> controller.getItemStorage().getItemCount(Items.WATER_BUCKET);
                    case PLANT_BASE -> controller.getItemStorage().getItemCount(Items.SUGAR_CANE);
                };
            }
            return new SugarCaneSetupRecoveryAdapter.LiveObservation(
                    footprint != null, dimension, footprint, target, count, durable, false);
        } catch (RuntimeException unavailable) {
            return invalidLive(cp, dimension);
        }
    }

    private static SugarCaneSetupRecoveryAdapter.LiveObservation invalidLive(
            SugarCaneSetupRecoveryAdapter.Checkpoint cp, String dimension) {
        return new SugarCaneSetupRecoveryAdapter.LiveObservation(
                true, dimension, null, null, -1, null, true);
    }
    private static BlockPos pos(TypedValue.CoordinateValue value) {
        return new BlockPos(value.x(), value.y(), value.z());
    }
}
