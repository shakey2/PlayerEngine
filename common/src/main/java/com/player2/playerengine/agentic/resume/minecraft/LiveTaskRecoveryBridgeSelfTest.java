package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.GatherLooseItemsRecoveryAdapter;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ReplayClass;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.SetupFarmRecoveryAdapter;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.WorldEffectContract;
import com.player2.playerengine.agentic.resume.YieldContract;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.agentic.MineBlockParams;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.tasks.farming.SetupFarmTask;
import com.player2.playerengine.tasks.farming.SugarCaneSetupTaskSelfTest;
import com.player2.playerengine.tasks.farming.FarmPlotPolicy;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Deterministic mid-step capture/reconstruct/reconcile and farm fault-boundary assertions. */
public final class LiveTaskRecoveryBridgeSelfTest {
    private static final UUID OPERATION = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID EXECUTION = UUID.fromString("20000000-0000-0000-0000-000000000002");
    private static final UUID ATTEMPT = UUID.fromString("30000000-0000-0000-0000-000000000003");
    private static final long DEADLINE = 9_000_000L;
    private static final long TICKS = 2_000L;

    private LiveTaskRecoveryBridgeSelfTest() {}

    public static void main(String[] args) throws Exception {
        try {
            if (args.length == 1 && "semantics-only".equals(args[0])) {
                worldRecoverySemanticsWithoutBootstrap();
                return;
            }
            runAll();
        } catch (Throwable failure) {
            System.err.println("LIVE_BRIDGE_SELFTEST_FAILURE="
                    + failure.getClass().getName() + ":" + failure.getMessage());
            for (StackTraceElement element : failure.getStackTrace()) {
                System.err.println("  at " + element);
            }
            if (failure instanceof Exception checked) throw checked;
            throw failure;
        }
    }

    public static void runAll() throws Exception {
        worldRecoverySemanticsWithoutBootstrap();
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        minePathMaterialCheckpointRoundTrip();
        mineMaximumCheckpointFitsFieldBudget();
        gatherMidStepCaptureReconstructReconcile();
        mineMidStepCaptureReconstructReconcile();
        mineEvidenceAgainstItsContract();
        mineProgressLimitSurvivesSuspension();
        mineBreakThatFillsWithWaterIsSettled();
        farmMidStepCaptureReconstructReconcile();
        everyFarmFaultBoundaryIsTypedAndOneShot();
        soleFarmBridgeAcceptsTypedCaneCheckpoint();
        registryRejectsDuplicateKinds();
    }

    private static void minePathMaterialCheckpointRoundTrip() {
        var primary = new TypedValue.CoordinateValue("minecraft:overworld", 4, 70, 8);
        var origin = new TypedValue.CoordinateValue("minecraft:overworld", 4, 64, 8);
        var source = new MineBlockRecoveryAdapter.SourceReceipt(
                new TypedValue.CoordinateValue("minecraft:overworld", 5, 63, 8),
                "minecraft:dirt", "minecraft:dirt", 2, false, 50_000L);
        var acquisition = new MineBlockRecoveryAdapter.MaterialAcquisition(
                17, 15, 0, 0, 1, 1_000L, false, source);
        var path = new MineBlockRecoveryAdapter.PathCheckpoint(
                primary, "minecraft:iron_ore", origin, 3, 1, 0, 0, acquisition);
        Map<String, TypedValue> fields = new LinkedHashMap<>();
        MineBlockLiveTaskRecoveryBridge.encodePathState(fields, path);
        require(path.equals(MineBlockLiveTaskRecoveryBridge.decodePathState(fields, true)),
                "mine support checkpoint lost frozen identities, quota, or pending source");
        require(MineBlockLiveTaskRecoveryBridge.decodePathState(Map.of(), false) == null,
                "v1 checkpoint without incidental authority must normalize to empty support state");
        boolean rejected = false;
        try { MineBlockLiveTaskRecoveryBridge.decodePathState(fields, false); }
        catch (IllegalArgumentException expected) { rejected = true; }
        require(rejected, "old contract must not authorize new incidental excavation");

        var future = new LinkedHashMap<>(fields);
        future.put("mine_checkpoint_version", new TypedValue.CountValue(3));
        rejected = false;
        try { MineBlockLiveTaskRecoveryBridge.decodePathState(future, true); }
        catch (IllegalArgumentException expected) { rejected = true; }
        require(rejected, "future mine checkpoint must fail closed");

        var partial = new LinkedHashMap<>(fields);
        partial.remove("material_source");
        rejected = false;
        try { MineBlockLiveTaskRecoveryBridge.decodePathState(partial, true); }
        catch (IllegalArgumentException expected) { rejected = true; }
        require(rejected, "orphan source fields must not be silently discarded");

        MineBlockTask resumed = new MineBlockTask(
                new MineBlockParams("minecraft:iron_ore", 3, 32.0, 120.0, 8, 6), null, null)
                .restorePathMaterials(path, true);
        var repeated = resumed.durableRecoveryCheckpoint(
                java.util.UUID.fromString("00000000-0000-0000-0000-000000000811"), 100_000L, 500L);
        require(path.equals(repeated.pathMaterials()) && repeated.maximumBlocks() == 3
                        && repeated.remainingActiveTickBudget() == 500L,
                "fresh root reconstruction changed primary target, quota, or active budget");
    }

    @SuppressWarnings("unchecked")
    private static void mineMaximumCheckpointFitsFieldBudget() throws Exception {
        var legacyContract = outputContract("mine_capacity", AgenticSchemas.STEP_MINE_BLOCK,
                ResourceKey.simple("minecraft:item", "minecraft:cobblestone"));
        var contract = new StepRecoveryContract(legacyContract.stepId(), legacyContract.order(),
                legacyContract.kind(), 2, Map.of(
                        "path_material_policy", new TypedValue.TokenValue("soft_support_v1"),
                        "path_material_mutation_limit", new TypedValue.CountValue(512)),
                legacyContract.inputs(), legacyContract.outputs(), legacyContract.worldEffects(),
                legacyContract.replayClass(), legacyContract.retry(),
                legacyContract.checkpointCodecId(), legacyContract.reconcilerId());
        var frozen = new AgenticStepSpec("mine_capacity", AgenticSchemas.STEP_MINE_BLOCK,
                Map.of("blockId", "minecraft:stone"), null);
        var primary = new TypedValue.CoordinateValue("minecraft:overworld", 7, 68, 8);
        var origin = new TypedValue.CoordinateValue("minecraft:overworld", 3, 64, 8);
        var pending = new MineBlockRecoveryAdapter.HarvestReceipt(0, primary, "minecraft:stone",
                MineBlockRecoveryAdapter.HarvestStatus.OUTPUT_OBSERVED, "minecraft:cobblestone", 1L);
        var path = new MineBlockRecoveryAdapter.PathCheckpoint(primary, "minecraft:stone", origin,
                1_000_000_000, 8, 512, 512, null);
        var primaryTask = new MineBlockTask(
                new MineBlockParams("minecraft:stone", 1, 32.0, 120.0, 8, 6), null, null)
                .restorePathMaterials(path, true);
        ((List<MineBlockRecoveryAdapter.HarvestReceipt>) field(primaryTask, "harvestReceipts")).add(pending);
        var bridge = new MineBlockLiveTaskRecoveryBridge();
        var primaryCapture = bridge.capture(primaryTask, request(contract));
        require(primaryCapture.succeeded()
                        && primaryCapture.checkpoint().state().size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP,
                "fully populated primary receipt and frozen path must fit the real checkpoint constructor");
        var primaryRestart = MineBlockLiveTaskRecoveryBridge.decode(frozen, contract, primaryCapture.checkpoint());
        require(pending.equals(primaryRestart.pendingHarvest()) && path.equals(primaryRestart.pathMaterials())
                        && primaryRestart.maximumBlocks() == 1 && primaryRestart.remainingBlocks() == 1
                        && primaryRestart.radius() == 32.0 && primaryRestart.timeoutSeconds() == 120.0
                        && primaryRestart.toolAcquireMaximumContainers() == 8
                        && primaryRestart.toolAcquireClimbBudget() == 6
                        && primaryRestart.hardDeadlineEpochMs() == DEADLINE
                        && primaryRestart.remainingActiveTickBudget() == TICKS,
                "compact primary capture lost identities, parameters, receipt, or budgets");

        // What was broken without a drop before the pause goes along in the same fields.
        var losses = new MineBlockTask(new MineBlockParams("minecraft:stone", 1, 32.0, 120.0, 8, 6), null, null, 3, 2)
                .restorePathMaterials(path, true).restoreLosses(1, 1);
        ((List<MineBlockRecoveryAdapter.HarvestReceipt>) field(losses, "harvestReceipts")).add(
                new MineBlockRecoveryAdapter.HarvestReceipt(2, primary, "minecraft:stone",
                        MineBlockRecoveryAdapter.HarvestStatus.OUTPUT_OBSERVED, "minecraft:cobblestone", 1L));
        var lossCapture = bridge.capture(losses, request(contract));
        require(lossCapture.succeeded()
                        && lossCapture.checkpoint().state().size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                        && MineBlockLiveTaskRecoveryBridge.decode(frozen, contract, lossCapture.checkpoint())
                                .remainingBlocks() == 1,
                "earlier losses must fit beside a fully populated receipt and path: " + lossCapture);

        var source = new MineBlockRecoveryAdapter.SourceReceipt(
                new TypedValue.CoordinateValue("minecraft:overworld", 4, 63, 8),
                "minecraft:grass_block", "minecraft:dirt", 1_000_000_000, true, Long.MAX_VALUE);
        var material = new MineBlockRecoveryAdapter.MaterialAcquisition(
                266, 266, 265, 266, 512, Long.MAX_VALUE, false, source);
        var materialPath = new MineBlockRecoveryAdapter.PathCheckpoint(primary, "minecraft:stone", origin,
                1_000_000_000, 8, 246, 246, material);
        var materialTask = new MineBlockTask(
                new MineBlockParams("minecraft:stone", 1, 32.0, 120.0, 8, 6), null, null)
                .restorePathMaterials(materialPath, true);
        var materialCapture = bridge.capture(materialTask, request(contract));
        require(materialCapture.succeeded() && materialCapture.checkpoint().state().size() == 13,
                "fully populated bounded material source receipt must fit the field budget");
        var materialRestart = MineBlockLiveTaskRecoveryBridge.decode(frozen, contract, materialCapture.checkpoint());
        require(materialPath.equals(materialRestart.pathMaterials()) && materialRestart.pendingHarvest() == null
                        && materialRestart.priorCreditedUnits() == 0L
                        && materialRestart.hardDeadlineEpochMs() == DEADLINE
                        && materialRestart.remainingActiveTickBudget() == TICKS,
                "compact source capture lost source identity, exact counters, epochs, or primary separation");

        var unbrokenSource = new MineBlockRecoveryAdapter.SourceReceipt(source.position(), source.blockId(),
                source.itemId(), 1_000_000_000, false, Long.MAX_VALUE);
        var widestMaterial = new MineBlockRecoveryAdapter.MaterialAcquisition(
                266, 266, 265, 265, 512, Long.MAX_VALUE, false, unbrokenSource);
        var widestPath = new MineBlockRecoveryAdapter.PathCheckpoint(primary, "minecraft:stone", origin,
                1_000_000_000, 8, 247, 247, widestMaterial);
        Map<String, TypedValue> widestFields = new LinkedHashMap<>();
        MineBlockLiveTaskRecoveryBridge.encodePathState(widestFields, widestPath);
        require(LiveTaskRecoverySupport.token(widestFields, "path_counts").length() == 103
                        && widestPath.equals(MineBlockLiveTaskRecoveryBridge.decodePathState(widestFields, true)),
                "maximum legal counter widths and epochs must round-trip within the 128-byte token cap");

        // Original v1 primary capture remains exactly 16 fields and carries no support authority.
        var legacy = new LinkedHashMap<>(primaryCapture.checkpoint().state());
        legacy.remove("mine_parameters");
        legacy.keySet().removeIf(key -> key.equals("mine_checkpoint_version") || key.startsWith("path_"));
        legacy.put("maximum_blocks", new TypedValue.CountValue(1));
        legacy.put("radius_milli", new TypedValue.CountValue(32_000));
        legacy.put("timeout_millis", new TypedValue.CountValue(120_000));
        legacy.put("tool_containers", new TypedValue.CountValue(8));
        legacy.put("tool_climb", new TypedValue.CountValue(6));
        legacy.put("local_phase", new TypedValue.TokenValue("collecting"));
        var legacyCheckpoint = checkpointWithState(checkpoint(legacyContract), RecoveryCheckpoint.Phase.MUTATING, legacy);
        var legacyRestart = MineBlockLiveTaskRecoveryBridge.decode(frozen, legacyContract, legacyCheckpoint);
        require(legacyCheckpoint.state().size() == 16 && pending.equals(legacyRestart.pendingHarvest())
                        && legacyRestart.pathMaterials() == null && !legacyRestart.pathMaterialsAuthorized(),
                "version-one primary receipt compatibility or authority changed");

        // Earlier expanded v2 captures without an active target were valid at the old 15-field size.
        var oldV2 = new LinkedHashMap<>(legacy);
        oldV2.keySet().removeIf(key -> key.startsWith("active_"));
        oldV2.put("mine_checkpoint_version", new TypedValue.CountValue(2));
        oldV2.put("path_generation", new TypedValue.CountValue(3));
        oldV2.put("path_excursions", new TypedValue.CountValue(1));
        oldV2.put("path_acquired", new TypedValue.CountValue(2));
        oldV2.put("path_excavated", new TypedValue.CountValue(2));
        var oldRestart = MineBlockLiveTaskRecoveryBridge.decode(frozen, contract,
                checkpointWithState(primaryCapture.checkpoint(), RecoveryCheckpoint.Phase.VERIFYING, oldV2));
        require(oldRestart.pathMaterials().generation() == 3 && oldRestart.pathMaterials().acquired() == 2
                        && oldRestart.pendingHarvest() == null,
                "previously valid expanded version-two checkpoint no longer decodes");

        var withLosses = new LinkedHashMap<>(primaryCapture.checkpoint().state());
        withLosses.put("mine_parameters", new TypedValue.TokenValue(
                LiveTaskRecoverySupport.token(withLosses, "mine_parameters") + ",0,1"));
        String phase = MineBlockLiveTaskRecoveryBridge.phase(primaryCapture.checkpoint());
        require(LiveTaskRecoverySupport.token(primaryCapture.checkpoint().state(), "mine_parameters").endsWith("," + phase)
                        && MineBlockLiveTaskRecoveryBridge.phase(checkpointWithState(primaryCapture.checkpoint(),
                                RecoveryCheckpoint.Phase.MUTATING, withLosses)).equals(phase)
                        && MineBlockLiveTaskRecoveryBridge.phase(legacyCheckpoint).equals("collecting"),
                "the live check must read the phase of compact and of older checkpoints");

        Map<String, TypedValue> compact = materialCapture.checkpoint().state();
        for (String invalidCounters : List.of("1,0,0", "01,0,0,0", "1000000001,0,0,0",
                "1,1,0,0,17,17,0,1,1,1000,false,0,1,50000")) {
            var invalid = new LinkedHashMap<>(compact);
            invalid.put("path_counts", new TypedValue.TokenValue(invalidCounters));
            require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), invalid),
                    "truncated, noncanonical, overflowing or nonboolean compact counters accepted");
        }
        var mixed = new LinkedHashMap<>(compact);
        mixed.put("path_generation", new TypedValue.CountValue(0));
        require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), mixed),
                "mixed compact/expanded counters accepted");
        mixed = new LinkedHashMap<>(compact);
        mixed.put("maximum_blocks", new TypedValue.CountValue(1));
        require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), mixed),
                "mixed compact/expanded parameters accepted");
        for (String truncated : List.of("1,32000,120000,8,6", "1,32000,120000,8,6,collecting,0")) {
            var badParameters = new LinkedHashMap<>(compact);
            badParameters.put("mine_parameters", new TypedValue.TokenValue(truncated));
            require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), badParameters),
                    "truncated compact parameters accepted");
        }
        for (int wrongVersion : List.of(1, 3)) {
            var wrong = new LinkedHashMap<>(compact);
            wrong.put("mine_checkpoint_version", new TypedValue.CountValue(wrongVersion));
            require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), wrong),
                    "compact state accepted under legacy or future version");
        }
        var orphan = new LinkedHashMap<>(compact);
        orphan.remove("material_source");
        require(mineDecodeRejected(frozen, contract, materialCapture.checkpoint(), orphan),
                "compact counters silently discarded an orphan source receipt");

        ((List<MineBlockRecoveryAdapter.HarvestReceipt>) field(materialTask, "harvestReceipts")).add(pending);
        var impossible = bridge.capture(materialTask, request(contract));
        require(!impossible.succeeded()
                        && "mine_primary_source_receipt_phase_mismatch".equals(impossible.reasonToken()),
                "simultaneous primary/source receipt must fail visibly before field-count validation");
    }

    private static boolean mineDecodeRejected(AgenticStepSpec frozen, StepRecoveryContract contract,
            RecoveryCheckpoint original, Map<String, TypedValue> state) {
        try {
            MineBlockLiveTaskRecoveryBridge.decode(frozen, contract,
                    checkpointWithState(original, original.phase(), state));
            return false;
        } catch (IllegalArgumentException | ArithmeticException expected) {
            return true;
        }
    }

    /** Focused recovery semantics that do not require Minecraft registry bootstrap. */
    public static void worldRecoverySemanticsWithoutBootstrap() {
        gatherFaultBoundaryIsTypedAndOneShot();
        require(GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        5, 5L, 5L, 1, 1) == 5
                        && GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        6, 5L, 5L, 1, 1) == 0
                        && GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        1, 5L, 5L, 0, 1) == 0,
                "gather physical item/stack allowance was not enforced before movement");
        require(GatherLooseItemsTask.pickupCohortFitsRecoveryBounds(
                        new int[]{2, 3}, 5L, 5L, 2, 2)
                        && !GatherLooseItemsTask.pickupCohortFitsRecoveryBounds(
                        new int[]{2, 3}, 4L, 5L, 2, 2)
                        && !GatherLooseItemsTask.pickupCohortFitsRecoveryBounds(
                        new int[]{1, 1}, 5L, 5L, 1, 2)
                        && GatherLooseItemsTask.corroboratedPickupUnits(3, 5, 2) == 3
                        && GatherLooseItemsTask.corroboratedPickupUnits(3, 5, 5) == 0,
                "gather incidental pickup cohort escaped item/stack bounds or corroboration");
        require(MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:overworld", "minecraft:overworld", false,
                        2_000L, 1_000L)
                        == MineBlockTask.RecoveredTargetAvailability.WAITING_CONTEXT
                        && MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:overworld", "minecraft:overworld", false,
                        2_000L, 2_000L)
                        == MineBlockTask.RecoveredTargetAvailability.DEADLINE_UNAVAILABLE
                        && MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:the_nether", "minecraft:overworld", true,
                        2_000L, 1_000L)
                        == MineBlockTask.RecoveredTargetAvailability.DIMENSION_UNAVAILABLE,
                "mine recovery availability ignored dimension/loading/deadline evidence");
        require(MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:overworld", "minecraft:overworld", false,
                        2_000L, 1_000L, 0L)
                        == MineBlockTask.RecoveredTargetAvailability.DEADLINE_UNAVAILABLE,
                "mine recovered active-tick exhaustion did not terminate waiting work");
        require(SetupFarmTask.classifyRecoveredMutationAvailability(
                        "minecraft:overworld", "minecraft:overworld", false, false)
                        == SetupFarmTask.RecoveredMutationAvailability.WAITING_CONTEXT
                        && SetupFarmTask.classifyRecoveredMutationAvailability(
                        "minecraft:overworld", "minecraft:overworld", false, true)
                        == SetupFarmTask.RecoveredMutationAvailability.WATCHDOG_UNAVAILABLE
                        && SetupFarmTask.classifyRecoveredMutationAvailability(
                        "minecraft:the_nether", "minecraft:overworld", true, false)
                        == SetupFarmTask.RecoveredMutationAvailability.DIMENSION_UNAVAILABLE,
                "farm recovery availability ignored dimension/loading/watchdog evidence");
        TypedValue.CoordinateValue target =
                new TypedValue.CoordinateValue("minecraft:overworld", 11, 64, 12);
        String air = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:air|");
        String dirt = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:dirt|");
        String farmland = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|");
        List<SetupFarmRecoveryAdapter.MutationReceipt> chain = List.of(
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:selftest_farm_chain_pure", "fill"),
                        SetupFarmRecoveryAdapter.MutationKind.FILL_DIRT, target, air, dirt),
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        1, RecoveryIds.semanticId("playerengine:selftest_farm_chain_pure", "till"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL, target, dirt, farmland));
        require(SetupFarmTask.recoveredMutationPrefix(chain, null, farmland) == 2
                        && SetupFarmTask.recoveredMutationPrefix(chain, null, dirt) == 1
                        && SetupFarmTask.recoveredMutationSuffix(chain, 1).equals(List.of(chain.get(1))),
                "task-local farm recovery did not reconcile an ordered same-cell chain");

        SetupFarmRecoveryAdapter.PendingMutationIntent appliedPending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        2, RecoveryIds.semanticId(
                        "playerengine:selftest_farm_applied_pending", "till"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL, target,
                        farmland, air, SetupFarmRecoveryAdapter.IntentPhase.APPLIED);
        int appliedPrefix = SetupFarmTask.recoveredMutationPrefix(
                chain, appliedPending, air);
        require(appliedPrefix == chain.size() + 1
                        && SetupFarmTask.recoveredMutationSuffixForLivePrefix(
                        chain, appliedPrefix).isEmpty(),
                "applied pending farm mutation escaped the receipt-prefix boundary");
        SetupFarmRecoveryAdapter.Checkpoint appliedPendingCheckpoint =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        null, "till", false, 3, chain, appliedPending, DEADLINE, TICKS);
        List<SetupFarmRecoveryAdapter.LiveMutationObservation> appliedObservations = List.of(
                new SetupFarmRecoveryAdapter.LiveMutationObservation(0, true, air),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(1, true, air),
                new SetupFarmRecoveryAdapter.LiveMutationObservation(2, true, air));
        require(SetupFarmRecoveryAdapter.reconcile(
                        appliedPendingCheckpoint,
                        new SetupFarmRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", appliedObservations))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay
                        .ReplayVerifiedRemainder recovered
                        && recovered.verifiedUnits() == 3L && recovered.remainingUnits() == 0L,
                "applied pending farm mutation did not retain continuous recovery evidence");

        List<SetupFarmRecoveryAdapter.PlannedMutation> fillTill = List.of(
                plannedMutation(0, "fill", SetupFarmRecoveryAdapter.MutationKind.FILL_DIRT,
                        target, air, dirt),
                plannedMutation(1, "till", SetupFarmRecoveryAdapter.MutationKind.TILL,
                        target, dirt, farmland));
        require(SetupFarmTask.plannedMutationPrefix(fillTill, air) == 0
                        && SetupFarmTask.plannedMutationPrefix(fillTill, dirt) == 1
                        && SetupFarmTask.plannedMutationPrefix(fillTill, farmland) == 2,
                "fill/till manifest chain rejected a valid live prefix");
        String stone = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:stone|");
        List<SetupFarmRecoveryAdapter.PlannedMutation> repairChain = List.of(
                plannedMutation(0, "repair_break",
                        SetupFarmRecoveryAdapter.MutationKind.REPAIR_BREAK,
                        target, stone, air),
                plannedMutation(1, "repair_fill",
                        SetupFarmRecoveryAdapter.MutationKind.REPAIR_FILL,
                        target, air, dirt),
                plannedMutation(2, "repair_till", SetupFarmRecoveryAdapter.MutationKind.TILL,
                        target, dirt, farmland));
        require(SetupFarmTask.plannedMutationPrefix(repairChain, stone) == 0
                        && SetupFarmTask.plannedMutationPrefix(repairChain, air) == 1
                        && SetupFarmTask.plannedMutationPrefix(repairChain, dirt) == 2
                        && SetupFarmTask.plannedMutationPrefix(repairChain, farmland) == 3,
                "repair manifest chain rejected a valid live prefix");

        List<SetupFarmRecoveryAdapter.PlannedMutation> manifests =
                java.util.stream.IntStream.range(
                                0, SetupFarmRecoveryAdapter.MutationKind.values().length)
                        .mapToObj(index -> new SetupFarmRecoveryAdapter.PlannedMutation(
                                index,
                                RecoveryIds.semanticId(
                                        "playerengine:selftest_farm_manifest",
                                        Integer.toString(index)),
                                SetupFarmRecoveryAdapter.MutationKind.values()[index],
                                new TypedValue.CoordinateValue(
                                        "minecraft:overworld", index, 64, 0),
                                air, farmland))
                        .toList();
        SetupFarmRecoveryAdapter.Checkpoint manifestCheckpoint =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        null, "repairing", false, manifests.size(), manifests,
                        List.of(), null, DEADLINE, TICKS);
        require(SetupFarmRecoveryAdapter.reconstruct(manifestCheckpoint).plannedMutations()
                        .equals(manifests),
                "farm exact write-ahead manifests did not retain every mutation kind");
        require(SetupFarmRecoveryAdapter.reconcile(
                        manifestCheckpoint,
                        new SetupFarmRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld",
                                List.of(new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                        0, true, farmland))))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.AmbiguityTerminal,
                "farm changed manifest target was not surfaced as unattributed live evidence");

        int maximumPlan = FarmPlotPolicy.MAX_INITIAL_CLEAR_ACTIONS
                + FarmPlotPolicy.MAX_REPAIR_COLUMNS + FarmPlotPolicy.SOIL_CELL_COUNT + 1;
        int maximumOperation = FarmPlotPolicy.MAX_CLEAR_ACTIONS
                + FarmPlotPolicy.MAX_FILL_ACTIONS + FarmPlotPolicy.MAX_TILL_ACTIONS + 1;
        require(maximumPlan == SetupFarmRecoveryAdapter.MAX_PLANNED_MUTATIONS_PER_FARM_PLAN
                        && maximumOperation == SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS
                        && SetupFarmTask.requiresCompactRecoveryEvidence(
                        maximumPlan, 0, false)
                        && !SetupFarmTask.requiresCompactRecoveryEvidence(8, 7, true),
                "farm compact-evidence bounds drifted from FarmPlotPolicy");
        List<SetupFarmRecoveryAdapter.PlannedMutation> maximumManifests =
                java.util.stream.IntStream.range(0, maximumPlan)
                        .mapToObj(index -> plannedMutation(index, "maximum_" + index,
                                SetupFarmRecoveryAdapter.MutationKind.CLEAR,
                                new TypedValue.CoordinateValue(
                                        "minecraft:overworld", index, 64, 0),
                                stone, air))
                        .toList();
        String footprint = "f".repeat(64);
        require(SetupFarmRecoveryAdapter.digestFootprintFingerprints(
                        java.util.Collections.nCopies(
                                SetupFarmRecoveryAdapter.FARM_FOOTPRINT_POSITIONS, footprint))
                        .length() == 64,
                "bounded farm footprint did not produce a compact digest");
        SetupFarmRecoveryAdapter.MutationReceipt compactSnapshot =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE,
                        RecoveryIds.semanticId("playerengine:selftest_farm_snapshot", "maximum"),
                        SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        footprint, footprint);
        SetupFarmRecoveryAdapter.Checkpoint maximumCheckpoint =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        null, "clearing", false, maximumPlan, maximumManifests,
                        List.of(compactSnapshot), null, DEADLINE, TICKS);
        require(SetupFarmRecoveryAdapter.reconstruct(maximumCheckpoint).plannedMutations().size()
                        == maximumPlan,
                "maximum legal farm manifest did not survive local reconstruction");
        ResourceReceipt compactReceipt = new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:selftest_farm_snapshot_receipt", "maximum"),
                ATTEMPT, "farm_max", SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE,
                new ResourceReceipt.WorldMutation(
                        compactSnapshot.effectId(), compactSnapshot.target(), footprint, footprint));
        RecoveryCheckpoint compactPersisted = new RecoveryCheckpoint(
                UUID.randomUUID(), 0, "farm_max", RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                ATTEMPT, DEADLINE, TICKS, "playerengine:test_farm_snapshot", 1,
                Map.of("manifest_count", new TypedValue.CountValue(maximumPlan),
                        "footprint", new TypedValue.DigestValue("sha256", footprint),
                        "mutation_sequence_high_water",
                        new TypedValue.CountValue(
                                SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_SEQUENCE)),
                List.of(compactReceipt));
        require(compactPersisted.settledReceipts().size() == 1
                        && com.player2.playerengine.agentic.resume.CanonicalSemanticHasher
                        .encodedCheckpointSize(
                                compactPersisted.checkpointId(), compactPersisted.cursor(),
                                compactPersisted.activeStepId(), compactPersisted.phase(),
                                compactPersisted.attemptId(), compactPersisted.hardDeadlineEpochMs(),
                                compactPersisted.remainingActiveTickBudget(),
                                compactPersisted.checkpointCodecId(),
                                compactPersisted.checkpointCodecVersion(), compactPersisted.state(),
                                compactPersisted.settledReceipts())
                        < RecoverySchema.MAX_CURRENT_CHECKPOINT_BYTES,
                "maximum farm compact snapshot exceeded the existing checkpoint codec bound");

        TypedValue.CoordinateValue frozenCenter = new TypedValue.CoordinateValue(
                "minecraft:overworld", 8, 64, 8);
        TypedValue.CoordinateValue relocatedCenter = new TypedValue.CoordinateValue(
                "minecraft:overworld", 9, 64, 8);
        SetupFarmRecoveryAdapter.MutationReceipt relocatedSnapshot =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE,
                        RecoveryIds.semanticId("playerengine:selftest_farm_snapshot", "relocated"),
                        SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                        relocatedCenter, footprint, footprint);
        boolean localRelocationRejected = false;
        try {
            new SetupFarmRecoveryAdapter.Checkpoint(
                    SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                    new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                    frozenCenter, null, "clearing", false, 0, List.of(),
                    List.of(relocatedSnapshot), null, DEADLINE, TICKS);
        } catch (IllegalArgumentException expected) {
            localRelocationRejected = true;
        }
        ResourceReceipt relocatedPersisted = new ResourceReceipt(
                RecoveryIds.semanticId("playerengine:selftest_farm_snapshot_receipt", "relocated"),
                ATTEMPT, "farm_max", SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE,
                new ResourceReceipt.WorldMutation(
                        relocatedSnapshot.effectId(), relocatedCenter, footprint, footprint));
        boolean liveRelocationRejected = false;
        try {
            SetupFarmLiveTaskRecoveryBridge.validateCompactSnapshotTargets(
                    frozenCenter, List.of(relocatedPersisted));
        } catch (IllegalArgumentException expected) {
            liveRelocationRejected = true;
        }
        require(localRelocationRejected && liveRelocationRejected,
                "compact farm footprint was not bound to the frozen center before live observation");

        SetupFarmRecoveryAdapter.MutationReceipt gappedReceipt =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        5, RecoveryIds.semanticId("playerengine:selftest_farm_sequence", "gapped"),
                        SetupFarmRecoveryAdapter.MutationKind.CLEAR,
                        target, stone, air);
        require(SetupFarmRecoveryAdapter.settledMutationUnits(List.of(gappedReceipt)) == 1L
                        && SetupFarmRecoveryAdapter.mutationSequenceHighWater(
                        List.of(gappedReceipt), null) == 6,
                "farm sequence high-water collapsed to the settled receipt count");

        int beforeFinalMutation = SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS - 1;
        SetupFarmRecoveryAdapter.MutationReceipt boundarySnapshot =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE + beforeFinalMutation,
                        RecoveryIds.semanticId("playerengine:selftest_farm_snapshot", "boundary"),
                        SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                        frozenCenter, footprint, footprint);
        SetupFarmRecoveryAdapter.Checkpoint boundaryCheckpoint =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        frozenCenter, null, "clearing", false,
                        SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS,
                        List.of(), List.of(boundarySnapshot), null, DEADLINE, TICKS);
        SetupFarmRecoveryAdapter.RestartSpec boundaryRestart =
                SetupFarmRecoveryAdapter.reconstruct(boundaryCheckpoint);
        int elevatedSequenceHighWater = 2_000;
        SetupFarmRecoveryAdapter.RestartSpec elevatedBoundaryRestart =
                new SetupFarmRecoveryAdapter.RestartSpec(
                        boundaryRestart.commandAnchor(), boundaryRestart.exactCenter(),
                        boundaryRestart.preparedWaypointId(), boundaryRestart.lastPhaseToken(),
                        boundaryRestart.plannedMutationUnits(), boundaryRestart.plannedMutations(),
                        boundaryRestart.settledMutations(), boundaryRestart.pendingMutation(),
                        elevatedSequenceHighWater, boundaryRestart.hardDeadlineEpochMs(),
                        boundaryRestart.remainingActiveTickBudget());
        require(boundaryRestart.mutationSequenceHighWater() == beforeFinalMutation
                        && elevatedBoundaryRestart.mutationSequenceHighWater()
                        == elevatedSequenceHighWater
                        && SetupFarmTask.claimDurableMutationSequence(
                        beforeFinalMutation, beforeFinalMutation)
                        == beforeFinalMutation
                        && SetupFarmTask.claimDurableMutationSequence(
                        elevatedSequenceHighWater, beforeFinalMutation)
                        == elevatedSequenceHighWater,
                "farm recovery skipped the final legal mutation sequence");
        boolean beyondBoundaryRejected = false;
        try {
            SetupFarmTask.claimDurableMutationSequence(
                    elevatedSequenceHighWater,
                    SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS);
        } catch (IllegalArgumentException expected) {
            beyondBoundaryRejected = true;
        }
        SetupFarmRecoveryAdapter.MutationReceipt fullySettledSnapshot =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        SetupFarmRecoveryAdapter.SNAPSHOT_SEQUENCE_BASE
                                + SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS,
                        RecoveryIds.semanticId("playerengine:selftest_farm_snapshot", "fully_settled"),
                        SetupFarmRecoveryAdapter.MutationKind.RECOVERED,
                        frozenCenter, footprint, footprint);
        SetupFarmRecoveryAdapter.RestartSpec fullySettledRestart =
                SetupFarmRecoveryAdapter.reconstruct(new SetupFarmRecoveryAdapter.Checkpoint(
                        SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 0),
                        frozenCenter, null, "verify", false,
                        SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS,
                        List.of(), List.of(fullySettledSnapshot), null, DEADLINE, TICKS));
        require(beyondBoundaryRejected
                        && fullySettledRestart.mutationSequenceHighWater()
                        == SetupFarmRecoveryAdapter.MAX_FARM_MUTATION_UNITS,
                "exactly 1,425 cumulative farm mutations did not reconstruct at capacity");
    }

    private static SetupFarmRecoveryAdapter.PlannedMutation plannedMutation(
            int ordinal,
            String token,
            SetupFarmRecoveryAdapter.MutationKind kind,
            TypedValue.CoordinateValue target,
            String before,
            String after) {
        return new SetupFarmRecoveryAdapter.PlannedMutation(
                ordinal, RecoveryIds.semanticId("playerengine:selftest_farm_planned", token),
                kind, target, before, after);
    }

    @SuppressWarnings("unchecked")
    private static void gatherMidStepCaptureReconstructReconcile() throws Exception {
        require(GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        5, 5L, 5L, 1, 1) == 5,
                "gather rejected a physical stack exactly at the remaining bounds");
        require(GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        6, 5L, 5L, 1, 1) == 0,
                "gather allowed an oversized physical stack and relied on receipt clamping");
        require(GatherLooseItemsTask.boundedPickupUnitsForRecovery(
                        1, 5L, 5L, 0, 1) == 0,
                "gather targeted another entity after the durable stack bound");
        GatherLooseItemsTask task = new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 8, 4, 1.0, 120.0, true,
                        List.of("minecraft:oak_log")), null);
        ((Map<String, Integer>) field(task, "confirmedAcquired"))
                .put("minecraft:oak_log", 3);
        setInt(task, "confirmedStacks", 1);
        StepRecoveryContract contract = outputContract(
                "gather", AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                ResourceKey.simple("minecraft:item", "minecraft:oak_log"));
        GatherLooseItemsLiveTaskRecoveryBridge bridge =
                new GatherLooseItemsLiveTaskRecoveryBridge();
        GatherLooseItemsTask beforeDelta = new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 8, 4, 1.0, 120.0, true,
                        List.of("minecraft:oak_log")), null);
        require(beforeDelta.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "pre-delta gather did not prepare");
        beforeDelta.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult beforeCapture =
                bridge.capture(beforeDelta, request(contract));
        require(beforeCapture.succeeded() && beforeCapture.receipts().isEmpty(),
                "pre-delta gather fabricated an inventory receipt");
        AgenticStepSpec frozen = new AgenticStepSpec(
                "gather", AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                Map.of("itemFilters", "minecraft:oak_log"), null);
        require(GatherLooseItemsLiveTaskRecoveryBridge.decode(
                        frozen, contract, beforeCapture.checkpoint()).remainingItems() == 8,
                "pre-delta gather consumed the bounded remainder");
        require(!bridge.capture(task, request(contract)).succeeded(),
                "gather captured before prepare/quiesce");
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "gather did not prepare");
        task.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult captured =
                bridge.capture(task, request(contract));
        require(captured.succeeded(), "gather capture failed");
        require(captured.receipts().size() == 1, "gather credit receipt missing");
        GatherLooseItemsRecoveryAdapter.RestartSpec restart =
                GatherLooseItemsLiveTaskRecoveryBridge.decode(
                        frozen, contract, captured.checkpoint());
        require(restart.remainingItems() == 5, "gather remainder drift");
        require(restart.remainingStacks() == 3, "gather stack remainder drift");
        GatherLooseItemsRecoveryAdapter.Checkpoint local = task.durableRecoveryCheckpoint(
                OPERATION, DEADLINE, TICKS);
        require(GatherLooseItemsRecoveryAdapter.reconcile(local,
                new GatherLooseItemsRecoveryAdapter.LiveObservation(true, 3L, 5L))
                instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ContinueRemaining,
                "gather reconcile did not retain live remainder");

        GatherLooseItemsTask recovered = new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 5, 3, 1.0, 120.0, true,
                        List.of("minecraft:oak_log")), null,
                8, 4, 3L, 1);
        ((Map<String, Integer>) field(recovered, "confirmedAcquired"))
                .put("minecraft:oak_log", 2);
        setInt(recovered, "confirmedStacks", 1);
        GatherLooseItemsRecoveryAdapter.Checkpoint after = recovered.durableRecoveryCheckpoint(
                OPERATION, DEADLINE, TICKS);
        require(after.confirmedAcquiredUnits() == 5L && after.confirmedStacks() == 2,
                "gather checkpoint reset prior unit/stack progress");
        GatherLooseItemsRecoveryAdapter.RestartSpec afterRestart =
                GatherLooseItemsRecoveryAdapter.reconstruct(after);
        require(afterRestart.remainingItems() == 3 && afterRestart.remainingStacks() == 2,
                "gather second checkpoint exceeded original bounds");
    }

    @SuppressWarnings("unchecked")
    private static void mineMidStepCaptureReconstructReconcile() throws Exception {
        require(MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:overworld", "minecraft:overworld", false,
                        2_000L, 1_000L)
                        == MineBlockTask.RecoveredTargetAvailability.WAITING_CONTEXT,
                "unloaded recovered mine target did not produce typed waiting context");
        require(MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:overworld", "minecraft:overworld", false,
                        2_000L, 2_000L)
                        == MineBlockTask.RecoveredTargetAvailability.DEADLINE_UNAVAILABLE,
                "unloaded recovered mine target ignored its whole-operation deadline");
        require(MineBlockTask.classifyRecoveredTargetAvailability(
                        "minecraft:the_nether", "minecraft:overworld", true,
                        2_000L, 1_000L)
                        == MineBlockTask.RecoveredTargetAvailability.DIMENSION_UNAVAILABLE,
                "mine receipt dimension was not evaluated before the world cell");
        MineBlockTask task = new MineBlockTask(
                new MineBlockParams("minecraft:stone", 4, 32.0, 120.0, 8, 6),
                null, null);
        List<MineBlockRecoveryAdapter.HarvestReceipt> receipts =
                (List<MineBlockRecoveryAdapter.HarvestReceipt>) field(task, "harvestReceipts");
        receipts.add(new MineBlockRecoveryAdapter.HarvestReceipt(
                0, new TypedValue.CoordinateValue("minecraft:overworld", 4, 64, 5),
                "minecraft:stone", MineBlockRecoveryAdapter.HarvestStatus.CREDITED,
                "minecraft:cobblestone", 1L));
        StepRecoveryContract contract = outputContract(
                "mine", AgenticSchemas.STEP_MINE_BLOCK,
                ResourceKey.simple("minecraft:item", "minecraft:cobblestone"));
        MineBlockLiveTaskRecoveryBridge bridge = new MineBlockLiveTaskRecoveryBridge();
        require(!bridge.capture(task, request(contract)).succeeded(),
                "mine captured before prepare/quiesce");
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "mine did not prepare");
        task.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult captured =
                bridge.capture(task, request(contract));
        require(captured.succeeded(), "mine capture failed");
        AgenticStepSpec frozen = new AgenticStepSpec(
                "mine", AgenticSchemas.STEP_MINE_BLOCK,
                Map.of("blockId", "minecraft:stone"), null);
        MineBlockRecoveryAdapter.RestartSpec restart = MineBlockLiveTaskRecoveryBridge.decode(
                frozen, contract, captured.checkpoint());
        require(restart.remainingBlocks() == 3, "mine remainder drift");
        MineBlockRecoveryAdapter.Checkpoint local = task.durableRecoveryCheckpoint(
                OPERATION, DEADLINE, TICKS);
        require(MineBlockRecoveryAdapter.reconcile(local,
                new MineBlockRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld", true,
                        "minecraft:air", 1L, 0L, null))
                instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ReplayVerifiedRemainder,
                "mine reconcile did not verify settled receipt");
        MineBlockTask resumed = new MineBlockTask(
                new MineBlockParams(
                        restart.targetBlockToken(), restart.remainingBlocks(), restart.radius(),
                        restart.timeoutSeconds(), restart.toolAcquireMaximumContainers(),
                        restart.toolAcquireClimbBudget()),
                null, null, restart.maximumBlocks(),
                restart.maximumBlocks() - restart.remainingBlocks(),
                restart.priorCreditedUnits(), restart.pendingHarvest(),
                restart.hardDeadlineEpochMs(), restart.remainingActiveTickBudget());
        require(resumed.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "resumed mine did not prepare for a second interruption");
        resumed.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult recaptured = bridge.capture(resumed, request(contract));
        require(recaptured.succeeded()
                        && LiveTaskRecoverySupport.count(
                        recaptured.checkpoint().state(), "credited_units") == 1L,
                "mine lost folded credit on its second capture");
        MineBlockRecoveryAdapter.Checkpoint repeated = resumed.durableRecoveryCheckpoint(
                OPERATION, DEADLINE, TICKS);
        require(MineBlockRecoveryAdapter.reconcile(repeated,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 1L, 0L, null))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay
                        .ReplayVerifiedRemainder replay
                        && replay.verifiedUnits() == 1L && replay.remainingUnits() == 3L,
                "mine second-interruption cash-in lost its settled credit");

        StepRecoveryContract pendingContract = outputContract(
                "mine_pending", AgenticSchemas.STEP_MINE_BLOCK,
                ResourceKey.simple("minecraft:item", "minecraft:cobblestone"));
        MineBlockTask pendingTask = new MineBlockTask(
                new MineBlockParams("minecraft:stone", 1, 32.0, 120.0, 8, 6),
                null, null);
        require(pendingTask.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "pending mine did not prepare");
        List<MineBlockRecoveryAdapter.HarvestReceipt> pendingReceipts =
                (List<MineBlockRecoveryAdapter.HarvestReceipt>) field(
                        pendingTask, "harvestReceipts");
        pendingReceipts.add(new MineBlockRecoveryAdapter.HarvestReceipt(
                0, new TypedValue.CoordinateValue("minecraft:overworld", 7, 64, 8),
                "minecraft:stone", MineBlockRecoveryAdapter.HarvestStatus.OUTPUT_OBSERVED,
                "minecraft:cobblestone", 1L));
        pendingTask.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult pendingCapture =
                bridge.capture(pendingTask, request(pendingContract));
        require(pendingCapture.succeeded(), "post-break/pre-pickup mine capture failed");
        MineBlockRecoveryAdapter.RestartSpec pendingRestart =
                MineBlockLiveTaskRecoveryBridge.decode(
                        new AgenticStepSpec("mine_pending", AgenticSchemas.STEP_MINE_BLOCK,
                                Map.of("blockId", "minecraft:stone"), null),
                        pendingContract, pendingCapture.checkpoint());
        require(pendingRestart.remainingBlocks() == 1
                        && pendingRestart.pendingHarvest() != null,
                "pending mine break was incorrectly counted as settled");

        MineBlockRecoveryAdapter.Checkpoint pendingCheckpoint =
                pendingTask.durableRecoveryCheckpoint(OPERATION, DEADLINE, TICKS);
        require(MineBlockRecoveryAdapter.reconcile(pendingCheckpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 1L, 0L, null))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ReplayVerifiedRemainder,
                "mine pending output present was not verified");
        require(MineBlockRecoveryAdapter.reconcile(pendingCheckpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:air", 0L, 0L, null))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ConvertToDeficit,
                "mine pending output missing did not become a deficit");
        require(MineBlockRecoveryAdapter.reconcile(pendingCheckpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", true,
                                "minecraft:stone", 0L, 0L, null))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ContinueRemaining,
                "mine unchanged block did not remain safely replayable");
        require(MineBlockRecoveryAdapter.reconcile(pendingCheckpoint,
                        new MineBlockRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", false, null, 0L, 0L, null))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ContinueRemaining,
                "mine unloaded chunk was not retained as waiting work");
    }

    /** The limit of the current target goes on after a suspend; the checkpoint knows nothing of limits or skips. */
    private static void mineProgressLimitSurvivesSuspension() throws Exception {
        MineBlockParams params = new MineBlockParams("minecraft:stone", 4, 32.0, 120.0, 8, 6);
        MineBlockTask task = new MineBlockTask(params, null, null);
        Class<?> limitType = Class.forName("com.player2.playerengine.tasks.agentic.MineBlockProgressLimit");
        var constructor = limitType.getDeclaredConstructor(BlockPos.class);
        constructor.setAccessible(true);
        Object limit = constructor.newInstance(new BlockPos(1, 64, 1));
        set(task, "progressLimit", limit);
        setInt(task, "skippedStalled", 2);
        setInt(task, "skippedNoRoute", 1);
        setInt(task, "skippedEarlier", 3);
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "mine with a progress limit did not prepare");
        task.afterChildrenStopped();
        require(field(task, "progressLimit") == limit && field(task, "skippedStalled").equals(2)
                        && field(task, "skippedNoRoute").equals(1),
                "a transient suspend restarted the progress limit or lost the skip counts");

        MineBlockTask fresh = new MineBlockTask(params, null, null);
        require(fresh.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "fresh mine did not prepare");
        fresh.afterChildrenStopped();
        require(task.durableRecoveryCheckpoint(OPERATION, DEADLINE, TICKS)
                        .equals(fresh.durableRecoveryCheckpoint(OPERATION, DEADLINE, TICKS)),
                "limits or skips changed the mine checkpoint");
        StepRecoveryContract contract = outputContract("mine_limit", AgenticSchemas.STEP_MINE_BLOCK,
                ResourceKey.simple("minecraft:item", "minecraft:cobblestone"));
        MineBlockLiveTaskRecoveryBridge bridge = new MineBlockLiveTaskRecoveryBridge();
        require(bridge.capture(task, request(contract)).checkpoint().state()
                        .equals(bridge.capture(fresh, request(contract)).checkpoint().state()),
                "limits or skips changed the stored mine fields");
        require(field(fresh, "progressLimit") == null && field(fresh, "skippedStalled").equals(0)
                        && !field(fresh, "requestId").equals(field(task, "requestId")),
                "a reconstructed mine must start with a fresh limit, no skips and its own request id");
    }

    /** Every drop on the contract's list is credited, a break without a drop is settled, anything else ends the capture. */
    @SuppressWarnings("unchecked")
    private static void mineEvidenceAgainstItsContract() throws Exception {
        StepRecoveryContract contract = outputContract("mine_iron", AgenticSchemas.STEP_MINE_BLOCK,
                new ResourceSelector.Finite(List.of(ResourceKey.simple("minecraft:item", "minecraft:raw_iron"),
                        ResourceKey.simple("minecraft:item", "minecraft:iron_ore"))));
        for (String odd : new String[]{null, "minecraft:cobblestone"}) {
            MineBlockTask task = new MineBlockTask(
                    new MineBlockParams("minecraft:iron_ore", 4, 32.0, 120.0, 8, 6), null, null);
            var receipts = (List<MineBlockRecoveryAdapter.HarvestReceipt>) field(task, "harvestReceipts");
            receipts.add(harvest(0, MineBlockRecoveryAdapter.HarvestStatus.CREDITED, "minecraft:raw_iron", 1L));
            receipts.add(harvest(1, MineBlockRecoveryAdapter.HarvestStatus.CREDITED, "minecraft:iron_ore", 1L));
            receipts.add(harvest(2, MineBlockRecoveryAdapter.HarvestStatus.NO_OUTPUT_SEEN, null, 0L));
            if (odd != null) receipts.add(harvest(3, MineBlockRecoveryAdapter.HarvestStatus.CREDITED, odd, 1L));
            require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN), "mine did not prepare");
            task.afterChildrenStopped();
            LiveTaskRecoveryBridge.CaptureResult captured =
                    new MineBlockLiveTaskRecoveryBridge().capture(task, request(contract));
            if (odd != null) {
                require(!captured.succeeded() && "mine_unexpected_drop".equals(captured.reasonToken()),
                        "a drop outside the contract gave " + captured);
                continue;
            }
            require(captured.succeeded() && captured.receipts().size() == 2
                            && LiveTaskRecoverySupport.count(captured.checkpoint().state(), "credited_units") == 2L
                            && LiveTaskRecoverySupport.count(captured.checkpoint().state(), "mutated_blocks") == 3L,
                    "raw iron, Silk Touch and a break without a drop gave " + captured);
        }
        MineBlockTask cancelled = new MineBlockTask(
                new MineBlockParams("minecraft:iron_ore", 4, 32.0, 120.0, 8, 6), null, null);
        ((List<MineBlockRecoveryAdapter.HarvestReceipt>) field(cancelled, "harvestReceipts"))
                .add(harvest(0, MineBlockRecoveryAdapter.HarvestStatus.CREDITED, "minecraft:raw_iron", 1L));
        cancelled.controller = allocateWithoutConstructor(MineController.class);
        cancelled.onTransientResumeAbandoned();
        var kept = new MineBlockLiveTaskRecoveryBridge().capture(cancelled, request(contract));
        require(kept.succeeded() && kept.receipts().size() == 1 && !cancelled.isSuccessful(),
                "a cancel after one pickup gave " + kept);
        try {
            harvest(0, MineBlockRecoveryAdapter.HarvestStatus.NO_OUTPUT_SEEN, "minecraft:raw_iron", 1L);
            throw new AssertionError("a drop that nobody saw got a credit");
        } catch (IllegalArgumentException expected) { }
    }

    private static MineBlockRecoveryAdapter.HarvestReceipt harvest(
            int sequence, MineBlockRecoveryAdapter.HarvestStatus status, String item, long units) {
        return new MineBlockRecoveryAdapter.HarvestReceipt(sequence,
                new TypedValue.CoordinateValue("minecraft:overworld", sequence, 20, 5),
                "minecraft:iron_ore", status, item, units);
    }

    /** Suspended in the tick where the block broke and water flowed in: broken, not a changed block. */
    @SuppressWarnings("unchecked")
    private static void mineBreakThatFillsWithWaterIsSettled() throws Exception {
        BlockPos pos = new BlockPos(4, 1, 5);
        MineWorld world = allocateWithoutConstructor(MineWorld.class);
        world.chunks = allocateWithoutConstructor(MineChunks.class);
        world.chunks.chunk = allocateWithoutConstructor(MineChunk.class);
        MineSection section = allocateWithoutConstructor(MineSection.class);
        world.chunks.chunk.sections = new LevelChunkSection[]{section};
        MineController controller = allocateWithoutConstructor(MineController.class);
        controller.world = world;
        for (BlockState state : List.of(Blocks.WATER.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState())) {
            section.state = state;
            MineBlockTask task = new MineBlockTask(
                    new MineBlockParams("minecraft:stone", 4, 32.0, 120.0, 8, 6), null, null);
            task.controller = controller;
            set(task, "activePos", pos);
            set(task, "activeBlockId", "minecraft:stone");
            set(task, "breakChild", new DestroyBlockTask(pos));
            boolean prepared = task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN);
            var receipts = (List<MineBlockRecoveryAdapter.HarvestReceipt>) field(task, "harvestReceipts");
            if (state.is(Blocks.WATER)) {
                require(prepared && field(task, "minedTotal").equals(1) && receipts.size() == 1
                                && receipts.get(0).status()
                                == MineBlockRecoveryAdapter.HarvestStatus.BROKEN_PENDING_CREDIT,
                        "water in the hole hid a finished break");
            } else {
                require(!prepared && receipts.isEmpty(), "another block in its place counted as broken");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void farmMidStepCaptureReconstructReconcile() throws Exception {
        require(SetupFarmTask.classifyRecoveredMutationAvailability(
                        "minecraft:overworld", "minecraft:overworld", false, false)
                        == SetupFarmTask.RecoveredMutationAvailability.WAITING_CONTEXT,
                "unloaded recovered farm target did not produce typed waiting context");
        require(SetupFarmTask.classifyRecoveredMutationAvailability(
                        "minecraft:overworld", "minecraft:overworld", false, true)
                        == SetupFarmTask.RecoveredMutationAvailability.WATCHDOG_UNAVAILABLE,
                "unloaded recovered farm target ignored its watchdog");
        BlockPos center = new BlockPos(10, 64, 12);
        SetupFarmTask task = new SetupFarmTask(
                new BlockPos(8, 64, 8), "minecraft:overworld", center, null,
                ATTEMPT, RecoveryFaultInjector.NONE);
        List<SetupFarmRecoveryAdapter.MutationReceipt> receipts =
                (List<SetupFarmRecoveryAdapter.MutationReceipt>) field(
                        task, "durableMutationReceipts");
        String before = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:stone|");
        String post = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:air|");
        UUID farmEffect = RecoveryIds.semanticId("playerengine:selftest_farm_effect", "clear");
        receipts.add(new SetupFarmRecoveryAdapter.MutationReceipt(
                0, farmEffect, SetupFarmRecoveryAdapter.MutationKind.CLEAR,
                new TypedValue.CoordinateValue("minecraft:overworld", 10, 65, 12),
                before, post));
        setInt(task, "nextDurableMutationSequence", 1);
        setInt(task, "clearTotal", 2);
        TypedValue.CoordinateValue contractCenter = new TypedValue.CoordinateValue(
                "minecraft:overworld", center.getX(), center.getY(), center.getZ());
        StepRecoveryContract contract = farmContract("farm", contractCenter);
        SetupFarmLiveTaskRecoveryBridge bridge = new SetupFarmLiveTaskRecoveryBridge();
        require(!bridge.capture(task, request(contract)).succeeded(),
                "farm captured before prepare/quiesce");
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "farm did not prepare");
        task.afterChildrenStopped();
        LiveTaskRecoveryBridge.CaptureResult captured =
                bridge.capture(task, request(contract));
        require(captured.succeeded(), "farm capture failed");
        require(captured.receipts().size() == 1
                        && captured.receipts().get(0).payload()
                        instanceof ResourceReceipt.WorldMutation mutation
                        && mutation.worldEffectId().equals(farmEffect)
                        && mutation.beforeFingerprint().equals(before)
                        && mutation.afterFingerprint().equals(post),
                "farm did not emit its concrete typed world receipt");
        AgenticStepSpec frozen = new AgenticStepSpec(
                "farm", AgenticSchemas.STEP_SETUP_FARM,
                Map.of("x", "10", "y", "64", "z", "12"), null);
        SetupFarmRecoveryAdapter.RestartSpec restart = SetupFarmLiveTaskRecoveryBridge.decode(
                frozen, contract, captured.checkpoint());
        require(restart.exactCenter().equals(contractCenter), "farm center was not frozen");
        require(restart.mutationSequenceHighWater() == 1,
                "farm sequence high-water was not retained");
        RecoveryCheckpoint noPending = captured.checkpoint();
        require(noPending.state().size() == 9
                        && noPending.state().containsKey("pending_present")
                        && !LiveTaskRecoverySupport.bool(noPending.state(), "pending_present")
                        && !noPending.state().containsKey("water_placed"),
                "farm no-pending checkpoint shape drifted");
        Map<String, TypedValue> legacyWaterState = new LinkedHashMap<>(noPending.state());
        legacyWaterState.put("water_placed", new TypedValue.BooleanValue(true));
        SetupFarmRecoveryAdapter.RestartSpec legacyWaterRestart =
                SetupFarmLiveTaskRecoveryBridge.decode(
                        frozen, contract, checkpointWithState(
                                noPending, noPending.phase(), legacyWaterState));
        require(legacyWaterRestart.equals(restart),
                "legacy farm water metadata changed replay decisions");
        Map<String, TypedValue> invalidWaterState = new LinkedHashMap<>(noPending.state());
        invalidWaterState.put("water_placed", new TypedValue.TokenValue("true"));
        require(farmDecodeRejected(frozen, contract, checkpointWithState(
                        noPending, noPending.phase(), invalidWaterState)),
                "farm accepted non-boolean legacy water metadata");
        Map<String, TypedValue> unknownPendingState = new LinkedHashMap<>(noPending.state());
        unknownPendingState.put("pending_extra", new TypedValue.BooleanValue(true));
        require(farmDecodeRejected(frozen, contract, checkpointWithState(
                        noPending, noPending.phase(), unknownPendingState)),
                "farm accepted an unknown pending checkpoint field");
        RecoveryCheckpoint missingPendingForMutation = new RecoveryCheckpoint(
                noPending.checkpointId(), noPending.cursor(), noPending.activeStepId(),
                RecoveryCheckpoint.Phase.MUTATING, noPending.attemptId(),
                noPending.hardDeadlineEpochMs(), noPending.remainingActiveTickBudget(),
                noPending.checkpointCodecId(), noPending.checkpointCodecVersion(),
                noPending.state(), noPending.settledReceipts());
        boolean missingPendingRejected = false;
        try {
            SetupFarmLiveTaskRecoveryBridge.decode(
                    frozen, contract, missingPendingForMutation);
        } catch (IllegalArgumentException expected) {
            missingPendingRejected = true;
        }
        require(missingPendingRejected,
                "farm mutating checkpoint accepted no pending payload");
        Map<String, TypedValue> trueWithoutPayload = new LinkedHashMap<>(noPending.state());
        trueWithoutPayload.put("pending_present", new TypedValue.BooleanValue(true));
        require(farmDecodeRejected(frozen, contract, checkpointWithState(
                        noPending, RecoveryCheckpoint.Phase.MUTATING, trueWithoutPayload)),
                "farm true pending marker accepted an empty payload");
        SetupFarmRecoveryAdapter.Checkpoint local = task.durableRecoveryCheckpoint(
                OPERATION, DEADLINE, TICKS).orElseThrow();
        require(SetupFarmRecoveryAdapter.reconcile(local,
                new SetupFarmRecoveryAdapter.LiveObservation(
                        true, "minecraft:overworld",
                        List.of(new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                0, true, post))))
                instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ReplayVerifiedRemainder,
                "farm reconcile did not verify exact mutation");

        TypedValue.CoordinateValue sequentialTarget =
                new TypedValue.CoordinateValue("minecraft:overworld", 11, 64, 12);
        String chainAir = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:air|");
        String chainDirt = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:dirt|");
        String chainFarmland = SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|");
        List<SetupFarmRecoveryAdapter.MutationReceipt> sequential = List.of(
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:selftest_farm_chain", "fill"),
                        SetupFarmRecoveryAdapter.MutationKind.FILL_DIRT,
                        sequentialTarget, chainAir, chainDirt),
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        1, RecoveryIds.semanticId("playerengine:selftest_farm_chain", "till"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland));
        require(SetupFarmTask.recoveredMutationPrefix(
                        sequential, null, chainFarmland) == 2,
                "task-local farm reconciliation required every historical post-state to be current");
        require(SetupFarmTask.recoveredMutationPrefix(
                        sequential, null, chainDirt) == 1,
                "task-local farm reconciliation lost the live ordered prefix");

        SetupFarmRecoveryAdapter.Checkpoint missingReceipt =
                new SetupFarmRecoveryAdapter.Checkpoint(
                        1, OPERATION,
                        new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                        contractCenter, null, "till", false, 2,
                        List.of(new SetupFarmRecoveryAdapter.MutationReceipt(
                                0, farmEffect, SetupFarmRecoveryAdapter.MutationKind.CLEAR,
                                new TypedValue.CoordinateValue(
                                        "minecraft:overworld", 10, 65, 12), before, post)),
                        null, DEADLINE, TICKS);
        require(SetupFarmRecoveryAdapter.reconcile(
                        missingReceipt,
                        new SetupFarmRecoveryAdapter.LiveObservation(
                                true, "minecraft:overworld", List.of(
                                new SetupFarmRecoveryAdapter.LiveMutationObservation(0, true, post),
                                new SetupFarmRecoveryAdapter.LiveMutationObservation(
                                        1, true, chainFarmland))))
                        instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.AmbiguityTerminal,
                "live farm-shaped effect without a receipt was silently omitted");

        for (SetupFarmRecoveryAdapter.IntentPhase intentPhase
                : SetupFarmRecoveryAdapter.IntentPhase.values()) {
            SetupFarmRecoveryAdapter.PendingMutationIntent pending =
                    new SetupFarmRecoveryAdapter.PendingMutationIntent(
                            0, RecoveryIds.semanticId(
                            "playerengine:selftest_farm_effect", intentPhase.name()),
                            SetupFarmRecoveryAdapter.MutationKind.TILL, contractCenter,
                            SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:dirt|"),
                            SetupFarmRecoveryAdapter.digestStateFingerprint("minecraft:farmland|"),
                            intentPhase);
            SetupFarmTask pendingTask = new SetupFarmTask(
                    new BlockPos(8, 64, 8), "minecraft:overworld", center, null,
                    ATTEMPT, RecoveryFaultInjector.NONE, List.of(), pending);
            require(pendingTask.prepareForTransientResume(
                            TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                    "farm " + intentPhase + " intent did not prepare");
            pendingTask.afterChildrenStopped();
            LiveTaskRecoveryBridge.CaptureResult pendingCapture =
                    bridge.capture(pendingTask, request(contract));
            require(pendingCapture.succeeded()
                            && pendingCapture.checkpoint().phase()
                            == RecoveryCheckpoint.Phase.MUTATING,
                    "farm " + intentPhase + " intent was not captured as split mutation");
            require(pendingCapture.checkpoint().state().size()
                            == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                            && LiveTaskRecoverySupport.bool(
                            pendingCapture.checkpoint().state(), "pending_present")
                            && !pendingCapture.checkpoint().state().containsKey("water_placed"),
                    "farm pending checkpoint exceeded its exact typed-field budget");
            SetupFarmRecoveryAdapter.RestartSpec pendingRestart =
                    SetupFarmLiveTaskRecoveryBridge.decode(
                    frozen, contract, pendingCapture.checkpoint());
            require(pendingRestart.pendingMutation() != null
                            && pendingRestart.pendingMutation().phase() == intentPhase,
                    "farm " + intentPhase + " intent did not survive reconstruction");
            if (intentPhase == SetupFarmRecoveryAdapter.IntentPhase.PREPARED) {
                RecoveryCheckpoint original = pendingCapture.checkpoint();
                for (String missingField : List.of(
                        "pending_effect", "pending_sequence", "pending_kind", "pending_target",
                        "pending_before", "pending_after", "pending_phase")) {
                    Map<String, TypedValue> incompleteState =
                            new LinkedHashMap<>(original.state());
                    incompleteState.remove(missingField);
                    require(farmDecodeRejected(frozen, contract, checkpointWithState(
                                    original, original.phase(), incompleteState)),
                            "farm partial pending checkpoint omitted " + missingField);
                }
                require(farmDecodeRejected(frozen, contract, checkpointWithState(
                                original, RecoveryCheckpoint.Phase.VERIFYING, original.state())),
                        "farm non-mutating checkpoint accepted a pending payload");
                Map<String, TypedValue> falseComplete = new LinkedHashMap<>(original.state());
                falseComplete.put("pending_present", new TypedValue.BooleanValue(false));
                require(farmDecodeRejected(frozen, contract, checkpointWithState(
                                original, original.phase(), falseComplete)),
                        "farm false pending marker accepted a complete payload");
                Map<String, TypedValue> falsePartial = new LinkedHashMap<>(falseComplete);
                falsePartial.remove("pending_after");
                require(farmDecodeRejected(frozen, contract, checkpointWithState(
                                original, original.phase(), falsePartial)),
                        "farm false pending marker accepted a partial payload");
            }
        }

        SetupFarmRecoveryAdapter.MutationReceipt settledLedgerMutation =
                new SetupFarmRecoveryAdapter.MutationReceipt(
                        0, RecoveryIds.semanticId("playerengine:selftest_farm_ledger", "settled"),
                        SetupFarmRecoveryAdapter.MutationKind.FILL_DIRT,
                        sequentialTarget, chainAir, chainDirt);
        UUID pendingLedgerEffect =
                RecoveryIds.semanticId("playerengine:selftest_farm_ledger", "pending");
        SetupFarmRecoveryAdapter.PendingMutationIntent validLedgerPending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        1, pendingLedgerEffect, SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland,
                        SetupFarmRecoveryAdapter.IntentPhase.PREPARED);
        require(!farmRestartRejected(
                        2, List.of(), List.of(settledLedgerMutation), validLedgerPending),
                "farm restart rejected a valid pending ledger");
        SetupFarmRecoveryAdapter.PendingMutationIntent wrongDimensionPending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        1, pendingLedgerEffect, SetupFarmRecoveryAdapter.MutationKind.TILL,
                        new TypedValue.CoordinateValue("minecraft:the_nether", 11, 64, 12),
                        chainDirt, chainFarmland,
                        SetupFarmRecoveryAdapter.IntentPhase.PREPARED);
        require(farmRestartRejected(
                        2, List.of(), List.of(settledLedgerMutation), wrongDimensionPending),
                "farm restart accepted a wrong-dimension pending mutation");
        SetupFarmRecoveryAdapter.PendingMutationIntent duplicateSequencePending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        0, pendingLedgerEffect, SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland,
                        SetupFarmRecoveryAdapter.IntentPhase.PREPARED);
        require(farmRestartRejected(
                        2, List.of(), List.of(settledLedgerMutation), duplicateSequencePending),
                "farm restart accepted a duplicate pending sequence");
        SetupFarmRecoveryAdapter.PendingMutationIntent duplicateEffectPending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        1, settledLedgerMutation.effectId(),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland,
                        SetupFarmRecoveryAdapter.IntentPhase.PREPARED);
        require(farmRestartRejected(
                        2, List.of(), List.of(settledLedgerMutation), duplicateEffectPending),
                "farm restart accepted a duplicate pending effect");
        require(farmRestartRejected(
                        1, List.of(), List.of(settledLedgerMutation), validLedgerPending),
                "farm restart accepted a pending mutation beyond its plan");
        SetupFarmRecoveryAdapter.PendingMutationIntent brokenChainPending =
                new SetupFarmRecoveryAdapter.PendingMutationIntent(
                        1, pendingLedgerEffect, SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainAir, chainFarmland,
                        SetupFarmRecoveryAdapter.IntentPhase.PREPARED);
        require(farmRestartRejected(
                        2, List.of(), List.of(settledLedgerMutation), brokenChainPending),
                "farm restart accepted a discontinuous pending target chain");
        SetupFarmRecoveryAdapter.PlannedMutation outstandingLedgerMutation =
                new SetupFarmRecoveryAdapter.PlannedMutation(
                        0, RecoveryIds.semanticId(
                        "playerengine:selftest_farm_ledger", "outstanding"),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland);
        require(!farmRestartRejected(2, List.of(outstandingLedgerMutation),
                        List.of(settledLedgerMutation), null),
                "farm restart rejected a valid settled-plus-outstanding ledger");
        require(farmRestartRejected(1, List.of(outstandingLedgerMutation),
                        List.of(settledLedgerMutation), null),
                "farm restart accepted aggregate work beyond its plan");
        SetupFarmRecoveryAdapter.PlannedMutation settledEffectCollision =
                new SetupFarmRecoveryAdapter.PlannedMutation(
                        0, settledLedgerMutation.effectId(),
                        SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland);
        require(farmRestartRejected(2, List.of(settledEffectCollision),
                        List.of(settledLedgerMutation), null),
                "farm restart accepted a manifest/receipt effect collision");
        SetupFarmRecoveryAdapter.PlannedMutation pendingEffectCollision =
                new SetupFarmRecoveryAdapter.PlannedMutation(
                        0, pendingLedgerEffect, SetupFarmRecoveryAdapter.MutationKind.TILL,
                        sequentialTarget, chainDirt, chainFarmland);
        require(farmRestartRejected(2, List.of(pendingEffectCollision),
                        List.of(), validLedgerPending),
                "farm restart accepted a manifest/pending effect collision");
    }

    private static void everyFarmFaultBoundaryIsTypedAndOneShot() {
        for (FarmMutationFaultBoundary.Kind kind : FarmMutationFaultBoundary.Kind.values()) {
            RecoveryFaultInjector.OneShot passive = new RecoveryFaultInjector.OneShot(Set.of());
            FarmMutationFaultBoundary passiveBoundary =
                    new FarmMutationFaultBoundary(ATTEMPT, passive);
            passiveBoundary.before(kind);
            passiveBoundary.after(kind);
            require(passive.observed(kind.beforeHook()), kind + " before hook was not invoked");
            require(passive.observed(kind.afterHook()), kind + " after hook was not invoked");

            for (RecoveryFaultInjector.Hook hook : List.of(kind.beforeHook(), kind.afterHook())) {
                RecoveryFaultInjector.OneShot armed = new RecoveryFaultInjector.OneShot(EnumSet.of(hook));
                FarmMutationFaultBoundary boundary = new FarmMutationFaultBoundary(ATTEMPT, armed);
                boolean threw = false;
                try {
                    if (hook == kind.beforeHook()) boundary.before(kind); else boundary.after(kind);
                } catch (FarmMutationFaultBoundary.InjectedFarmMutationFault fault) {
                    RecoverableTaskInterruptSource.Signal signal =
                            SetupFarmTask.controlledRecoverySignal(fault);
                    threw = fault.hook() == hook && fault.attemptId().equals(ATTEMPT)
                            && signal.hook() == hook && signal.attemptId().equals(ATTEMPT)
                            && RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT
                            .equals(signal.causeToken());
                }
                require(threw, kind + " did not expose typed one-shot fault " + hook);
                if (hook == kind.beforeHook()) boundary.before(kind); else boundary.after(kind);
            }
        }
    }

    private static void gatherFaultBoundaryIsTypedAndOneShot() {
        RecoveryFaultInjector.OneShot passive = new RecoveryFaultInjector.OneShot(Set.of());
        GatherRecoveryPilotBoundary passiveBoundary =
                new GatherRecoveryPilotBoundary(ATTEMPT, passive);
        passiveBoundary.afterScanOrVerifiedPickup();
        passiveBoundary.afterScanOrVerifiedPickup();
        require(passive.observed(
                        RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP),
                "gather scan/pickup hook was not offered");

        RecoveryFaultInjector.OneShot armed = new RecoveryFaultInjector.OneShot(EnumSet.of(
                RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP));
        GatherRecoveryPilotBoundary boundary = new GatherRecoveryPilotBoundary(ATTEMPT, armed);
        boolean threw = false;
        try {
            boundary.afterScanOrVerifiedPickup();
        } catch (GatherRecoveryPilotBoundary.InjectedGatherBoundaryFault fault) {
            RecoverableTaskInterruptSource.Signal signal =
                    GatherLooseItemsTask.controlledRecoverySignal(fault);
            threw = fault.hook()
                    == RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP
                    && fault.attemptId().equals(ATTEMPT)
                    && signal.hook() == fault.hook()
                    && signal.attemptId().equals(ATTEMPT);
        }
        require(threw, "gather scan/pickup hook did not expose a typed recoverable signal");
        boundary.afterScanOrVerifiedPickup();
    }

    private static void soleFarmBridgeAcceptsTypedCaneCheckpoint() {
        SetupFarmLiveTaskRecoveryBridge bridge = new SetupFarmLiveTaskRecoveryBridge();
        LiveTaskRecoveryBridgeRegistry registry = LiveTaskRecoveryBridgeRegistry.of(bridge);
        require(registry.entries().size() == 1
                        && registry.find(AgenticSchemas.STEP_SETUP_FARM).orElse(null) == bridge,
                "standard and cane setup must share one registered bridge");
        RecoveryCheckpoint cane = SugarCaneSetupTaskSelfTest.completedCheckpointFixture();
        TypedValue.CoordinateValue source = new TypedValue.CoordinateValue(
                "minecraft:overworld", 40, 70, -8);
        StepRecoveryContract baseline = farmContract("setup_farm", source);
        StepRecoveryContract contract = new StepRecoveryContract(
                baseline.stepId(), baseline.order(), baseline.kind(), baseline.codecVersion(),
                baseline.canonicalArgs(), baseline.inputs(), baseline.outputs(),
                baseline.worldEffects(), baseline.replayClass(), baseline.retry(),
                cane.checkpointCodecId(), baseline.reconcilerId());
        AgenticStepSpec frozen = new AgenticStepSpec("setup_farm",
                AgenticSchemas.STEP_SETUP_FARM,
                Map.of("kind", "sugar_cane", "x", "40", "y", "70", "z", "-8"), null);
        require(SugarCaneSetupRecoverySupport.validateFrozenCheckpoint(
                        frozen, contract, cane).source().equals(source),
                "sole bridge's cane checkpoint was not accepted by production decoder");
        Map<String, TypedValue> unknownState = new LinkedHashMap<>(cane.state());
        unknownState.put("plot_kind", new TypedValue.TokenValue("unknown_trench"));
        boolean rejected = false;
        try {
            SugarCaneSetupRecoverySupport.validateFrozenCheckpoint(
                    frozen, contract, checkpointWithState(cane, cane.phase(), unknownState));
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, "unknown cane checkpoint kind was accepted");
        rejected = false;
        try {
            LiveTaskRecoveryBridgeRegistry.of(bridge, new SetupFarmLiveTaskRecoveryBridge());
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, "a second setup_farm bridge was registered");
    }
    private static void registryRejectsDuplicateKinds() {
        boolean rejected = false;
        try {
            LiveTaskRecoveryBridgeRegistry.of(
                    new GatherLooseItemsLiveTaskRecoveryBridge(),
                    new GatherLooseItemsLiveTaskRecoveryBridge());
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, "duplicate bridge kind was accepted");
    }

    private static LiveTaskRecoveryBridge.CaptureRequest request(StepRecoveryContract contract) {
        return new LiveTaskRecoveryBridge.CaptureRequest(
                OPERATION, EXECUTION, contract, checkpoint(contract), DEADLINE, TICKS,
                "scheduler_preemption");
    }

    private static RecoveryCheckpoint checkpointWithState(
            RecoveryCheckpoint original,
            RecoveryCheckpoint.Phase phase,
            Map<String, TypedValue> state) {
        return new RecoveryCheckpoint(
                original.checkpointId(), original.cursor(), original.activeStepId(), phase,
                original.attemptId(), original.hardDeadlineEpochMs(),
                original.remainingActiveTickBudget(), original.checkpointCodecId(),
                original.checkpointCodecVersion(), state, original.settledReceipts());
    }

    private static boolean farmDecodeRejected(
            AgenticStepSpec frozen,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint) {
        try {
            SetupFarmLiveTaskRecoveryBridge.decode(frozen, contract, checkpoint);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static boolean farmRestartRejected(
            int plannedMutationUnits,
            List<SetupFarmRecoveryAdapter.PlannedMutation> plannedMutations,
            List<SetupFarmRecoveryAdapter.MutationReceipt> receipts,
            SetupFarmRecoveryAdapter.PendingMutationIntent pending) {
        try {
            new SetupFarmRecoveryAdapter.RestartSpec(
                    new TypedValue.CoordinateValue("minecraft:overworld", 8, 64, 8),
                    new TypedValue.CoordinateValue("minecraft:overworld", 10, 64, 12),
                    null, "till", plannedMutationUnits, plannedMutations, receipts, pending,
                    2, DEADLINE, TICKS);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    private static RecoveryCheckpoint checkpoint(StepRecoveryContract contract) {
        return new RecoveryCheckpoint(
                RecoveryIds.semanticId("playerengine:selftest_checkpoint", contract.stepId()),
                contract.order(), contract.stepId(), RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                ATTEMPT, DEADLINE, TICKS, contract.checkpointCodecId(), contract.codecVersion(),
                contract.canonicalArgs(), List.of());
    }

    private static StepRecoveryContract outputContract(
            String stepId, String kind, ResourceKey outputKey) {
        return outputContract(stepId, kind, new ResourceSelector.Exact(outputKey));
    }

    private static StepRecoveryContract outputContract(
            String stepId, String kind, ResourceSelector outputs) {
        ResourceEffect output = new ResourceEffect(
                RecoveryIds.semanticId("playerengine:selftest_effect", stepId),
                RecoveryIds.semanticId("playerengine:selftest_batch", stepId),
                outputs,
                new YieldContract.BoundedLiveTarget(
                        16L, 3, 16, new YieldContract.MinProgressPolicy(1L, 2)),
                16L, "playerengine:selftest_output_verifier");
        return new StepRecoveryContract(
                stepId, 0, kind, 1, Map.of(), List.of(), List.of(output), List.of(),
                ReplayClass.RECEIPT_GUARDED, RetryContract.none(),
                "playerengine:selftest_checkpoint", "playerengine:selftest_reconciler");
    }

    private static StepRecoveryContract farmContract(
            String stepId, TypedValue.CoordinateValue center) {
        WorldEffectContract effect = new WorldEffectContract(
                RecoveryIds.semanticId("playerengine:selftest_world_effect", stepId),
                "playerengine:selftest_world_protocol", center,
                "1".repeat(64), "2".repeat(64), 1,
                ReplayClass.RECEIPT_GUARDED, "playerengine:selftest_world_verifier");
        return new StepRecoveryContract(
                stepId, 0, AgenticSchemas.STEP_SETUP_FARM, 1,
                Map.of("center", center), List.of(), List.of(), List.of(effect),
                ReplayClass.RECEIPT_GUARDED, RetryContract.none(),
                "playerengine:selftest_checkpoint", "playerengine:selftest_reconciler");
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Skips constructors that need a running server. Only the overridden methods are used. */
    private static <T> T allocateWithoutConstructor(Class<T> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafe.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }

    private static final class MineController extends PlayerEngineController {
        private MineWorld world;
        private MineController() { super(null, null, null); }
        @Override public ServerLevel getWorld() { return world; }
        @Override public IBaritone getBaritone() { return null; }
    }

    private static final class MineWorld extends ServerLevel {
        private MineChunks chunks;
        private MineWorld() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public net.minecraft.resources.ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < 0 || y >= 16; }
        @Override public int getSectionIndex(int y) { return 0; }
    }

    private static final class MineChunks extends ServerChunkCache implements ServerChunkManagerAccessor {
        private MineChunk chunk;
        private MineChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public LevelChunk automatone$getChunkNow(int x, int z) { return chunk; }
    }

    private static final class MineChunk extends LevelChunk {
        private LevelChunkSection[] sections;
        private MineChunk() { super(null, (ChunkPos) null); }
        @Override public boolean isEmpty() { return false; }
        @Override public LevelChunkSection[] getSections() { return sections; }
    }

    private static final class MineSection extends LevelChunkSection {
        private BlockState state;
        private MineSection() { super(null, null); }
        @Override public boolean hasOnlyAir() { return false; }
        @Override public BlockState getBlockState(int x, int y, int z) { return state; }
    }

    private static void setInt(Object target, String name, int value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(target, value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
