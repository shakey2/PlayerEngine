package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.SugarCaneSetupRecoverySupport;
import com.player2.playerengine.agentic.elliegps.*;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SugarCaneBlock;

/** Production-root and codec preflight with scripted external effects and real durable waypoint I/O. */
public final class SugarCaneSetupTaskSelfTest {
    private static final TypedValue.CoordinateValue SOURCE =
            new TypedValue.CoordinateValue("minecraft:overworld", 40, 70, -8);
    private static final UUID OPERATION = RecoveryIds.semanticId("playerengine:cane_test", "operation");
    private static final UUID EFFECT = RecoveryIds.semanticId("playerengine:cane_test", "effect");
    private static final String AIR = SugarCaneSetupRecoveryAdapter.digest("minecraft:air");
    private static final String CANE = SugarCaneSetupRecoveryAdapter.digest("minecraft:sugar_cane");
    private static final String WATER = SugarCaneSetupRecoveryAdapter.digest("minecraft:water");
    private static final String FOOTPRINT = SugarCaneSetupRecoveryAdapter.digest("footprint");

    private SugarCaneSetupTaskSelfTest() {}

    public static void runAll() {
        checkpointRoundTripPreservesFrozenIdentityAndHighWater();
        splitWorldInventoryCannotReplayAmbiguously();
        sourceCannotBePouredTwiceAfterAppliedReceipt();
        intactSourceRequiresNoBucket();
        everyBoundSurvivesCheckpointValidation();
        injectedBeforeAndAfterInputUseTheSameClassifier();
        naturalUpperGrowthDoesNotInvalidateFootprint();
        flatFootprintSelectsReachableUnprotectedFeet();
        carriedStarterBudgetsDriveOnlyAvailableBaseMutations();
        scriptedProductionMutationCycleCoversFaultsAndExactDebits();
        terminalStopIsIdempotent();
        productionRootTransitions();
        recoveryAdapterAllowsOnlyWaterSettleFlowDrift();
        snowLayersAreClearedAndColdSitesGetACarriedLight();
        lightTargetingReplacesOnlyOneSnowLayer();
        existingWaterStillGetsTheColdSiteLight();
        lightPlacementIsObservedNotAssumed();
        settlingLightSurvivesResumeWithOneUsableCorner();
    }

    /**
     * Repair round 3 (H1): only one usable light corner (one snow layer; stacked snow on the other).
     * A pause after the torch is placed but before its light reaches the source must keep that light
     * on resume, acknowledged or not, instead of asking the planner for a second, empty corner.
     */
    private static void settlingLightSurvivesResumeWithOneUsableCorner() {
        try {
            for (boolean acknowledged : new boolean[] {false, true}) {
                try (RootScript io = new RootScript(1)) {
                    io.coldSite(Items.TORCH); io.lightDelay = 30; io.lightHoldAck = !acknowledged;
                    io.blocks.put(io.lightCorner(Direction.EAST), Blocks.SNOW.defaultBlockState());
                    io.blocks.put(io.lightCorner(Direction.WEST), Blocks.SNOW.defaultBlockState()
                            .setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 2));
                    io.start(RecoveryFaultInjector.NONE);
                    io.until(() -> io.lightInputs == 1);
                    if (acknowledged) io.step();
                    require(io.state(io.lightCorner(Direction.EAST)).is(Blocks.TORCH)
                                    && !SugarCaneSitePlanner.sourceLightSufficient(io, io.at),
                            "pause lands after the torch is placed, inside its settle window");
                    require("freeze_risk".equals(plan(SugarCaneSitePlanner.resume(
                                    io, io.at, Direction.NORTH, true, null)).reasonToken()),
                            "without the retained light the only other corner (stacked snow) is refused");
                    var kept = plan(SugarCaneSitePlanner.resume(
                            io, io.at, Direction.NORTH, true, io.lightCorner(Direction.EAST)));
                    require(kept.status() == SugarCaneSitePlanner.Status.SELECTED
                                    && io.lightCorner(Direction.EAST).equals(kept.selectedPlan().lightCell()),
                            "the retained, still-settling light is the resumed plan's light cell");
                    require(plan(SugarCaneSitePlanner.resume(io, io.at, Direction.NORTH, true,
                                    io.lightCorner(Direction.EAST).above())).status()
                                    != SugarCaneSitePlanner.Status.SELECTED,
                            "a retained cell that is not a light corner is never accepted");
                    long deadline = io.capture().hardDeadlineEpochMs();
                    io.resumeSameRoot();
                    require(io.capture().hardDeadlineEpochMs() == deadline, "resume keeps the whole-setup deadline");
                    io.finish();
                    require(io.task.isSuccessful() && io.lightInputs == 1 && io.lightChildren == 1
                                    && io.lastLightBudget == FarmPlotPolicy.MUTATION_MAX_ATTEMPTS
                                    && io.lightLeft == 0 && io.torchCount() == 1
                                    && io.state(io.lightCorner(Direction.EAST)).is(Blocks.TORCH)
                                    && io.state(io.lightCorner(Direction.WEST)).is(Blocks.SNOW)
                                    && io.at.equals(io.task.outcome().source())
                                    && io.task.outcome().direction() == Direction.NORTH
                                    && io.bucketInputs == 1,
                            "settling light kept across the pause (acknowledged=" + acknowledged
                                    + "): one input, one item, same destination, setup completes");
                }
            }
        } catch (Exception failure) {
            throw new AssertionError("settling-light resume fixture failed", failure);
        }
    }

    private static SugarCaneSitePlanner.TickResult plan(SugarCaneSitePlanner planner) {
        SugarCaneSitePlanner.TickResult result = planner.onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        for (int i = 0; i < 200 && result.status() == SugarCaneSitePlanner.Status.RUNNING; i++)
            result = planner.onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        return result;
    }

    /** Repair 1: a light cell under one snow layer is clicked on the layer, which vanilla replaces. */
    private static void lightTargetingReplacesOnlyOneSnowLayer() {
        BlockPos cell = new BlockPos(3, 65, 3);
        var open = PlaceFarmLightTask.aimFor(cell, Blocks.AIR.defaultBlockState());
        require(open != null && open.clicked().equals(cell.below()) && open.face() == Direction.UP
                        && !open.replacesCover(),
                "open light cell: click the top face of the ground below it");
        var snow = PlaceFarmLightTask.aimFor(cell, Blocks.SNOW.defaultBlockState());
        require(snow != null && snow.clicked().equals(cell) && snow.face() == Direction.UP
                        && snow.replacesCover(),
                "one snow layer: click the layer itself (its outline is hit first) so it is replaced");
        BlockState[] refused = {
                Blocks.SNOW.defaultBlockState().setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 2),
                Blocks.SNOW_BLOCK.defaultBlockState(), Blocks.POWDER_SNOW.defaultBlockState(),
                Blocks.FERN.defaultBlockState(), Blocks.WATER.defaultBlockState(),
                Blocks.STONE.defaultBlockState()};
        for (BlockState other : refused) {
            require(PlaceFarmLightTask.aimFor(cell, other) == null,
                    "only open air or a single snow layer is a light target: " + other);
        }
        require(SugarCaneLightSupply.isPlacedLight(Blocks.WALL_TORCH.defaultBlockState(), Items.TORCH)
                        && SugarCaneLightSupply.isPlacedLight(Blocks.TORCH.defaultBlockState(), Items.TORCH)
                        && !SugarCaneLightSupply.isPlacedLight(Blocks.SNOW.defaultBlockState(), Items.TORCH),
                "a standing or wall torch is the observed receipt; snow is not");
        try {
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.snowyBases(); io.snowyCorners();
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.torchCount() == 1
                                && io.state(io.lightCorner(Direction.EAST)).is(Blocks.TORCH)
                                && io.state(io.lightCorner(Direction.WEST)).is(Blocks.SNOW),
                        "snow on both light corners: one layer is replaced by the one light, setup completes");
            }
        } catch (Exception failure) {
            throw new AssertionError("snow-covered light cell fixture failed", failure);
        }
    }

    /** Repair 2: the freeze rule is a site-safety step even when no bucket is needed. */
    private static void existingWaterStillGetsTheColdSiteLight() {
        try {
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.existingWater();
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.torchCount() == 1
                                && io.bucketInputs == 0 && io.events.indexOf("light") >= 0
                                && io.events.indexOf("light") < io.events.indexOf("plant"),
                        "cold dark site with water already in the source: one light, no bucket, then planting");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.existingWater(); io.lightFails = true;
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.LIGHT_NOT_PLACED
                                && io.bucketInputs == 0 && io.plantInputs == 0,
                        "existing water and a failed light: setup stops before planting or committing");
            }
        } catch (Exception failure) {
            throw new AssertionError("existing-water cold-site fixture failed", failure);
        }
    }

    /** Repair 3: input sent is not placement observed; resume looks at the world and inventory. */
    private static void lightPlacementIsObservedNotAssumed() {
        try {
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightHoldInput = true;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightChildren == 1);
                io.resumeSameRoot(); io.lightHoldInput = false; io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.torchCount() == 1
                                && io.lastLightBudget == FarmPlotPolicy.MUTATION_MAX_ATTEMPTS,
                        "pause before the input: nothing was spent, one light after resume");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightNoEffect = true;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.resumeSameRoot(); io.lightNoEffect = false; io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 2 && io.torchCount() == 1
                                && io.lightChildren == 2
                                && io.lastLightBudget == FarmPlotPolicy.MUTATION_MAX_ATTEMPTS - 1,
                        "input with no effect (no light, item still carried) is retried once within the bound");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightNoEffect = true; io.lightSpendsItem = true;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.resumeSameRoot(); io.lightNoEffect = false; io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.LIGHT_NOT_PLACED
                                && io.lightInputs == 1 && io.torchCount() == 0 && io.bucketInputs == 0,
                        "no light but the item is gone: ambiguous, fails without a second light");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightHoldAck = true; io.lightDelay = 5;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.resumeSameRoot(); io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.torchCount() == 1
                                && io.lightChildren == 1 && io.bucketInputs == 1,
                        "light placed before acknowledgment is observed at its frozen cell; no second light");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightDelay = 5;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.step(); // the root consumes the child's observed placement
                io.resumeSameRoot(); io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.torchCount() == 1
                                && io.lightChildren == 1 && io.bucketInputs == 1,
                        "acknowledged placement survives a pause and is re-checked, not re-placed");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightDelay = 5;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.step();
                io.blocks.remove(io.lightCorner(Direction.EAST)); io.torches.clear();
                io.resumeSameRoot(); io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.LIGHT_NOT_PLACED
                                && io.lightChildren == 1 && io.bucketInputs == 0,
                        "a kept placed flag is re-checked: a light gone during the pause fails, no water");
            }
        } catch (Exception failure) {
            throw new AssertionError("light receipt fixture failed", failure);
        }
    }

    /** M4: one snow layer on every base is cleared; a cold dark site gets its light before water. */
    private static void snowLayersAreClearedAndColdSitesGetACarriedLight() {
        try {
            try (RootScript io = new RootScript(1)) {
                io.snowyBases();
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.task.isSuccessful() && io.clearInputs == 19 && io.lightInputs == 0
                                && SugarCaneFarmGeometry.baseCells(io.at, Direction.NORTH).stream()
                                .noneMatch(base -> io.state(base).is(Blocks.SNOW)),
                        "warm snowy site: setup clears the source ground plus all 18 snow layers, no light");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.snowyBases();
                io.start(RecoveryFaultInjector.NONE); io.finish();
                int light = io.events.indexOf("light");
                require(io.task.isSuccessful() && io.lightInputs == 1 && light >= 0
                                && io.state(io.at.relative(Direction.SOUTH).relative(Direction.EAST).above())
                                .is(Blocks.TORCH)
                                && light > io.events.lastIndexOf("clear")
                                && light < io.events.indexOf("source")
                                && io.events.indexOf("plant") > io.events.indexOf("source"),
                        "cold snowy site: clear, then the carried torch, then water, then planting");
                require(io.task.outcome().livingBases() == 1 && io.bucketInputs == 1,
                        "setup carries on to the normal outcome after the light");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(null); io.snowyBases();
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.NO_SITE_FREEZE_RISK
                                && io.clearInputs == 0 && io.bucketInputs == 0 && io.lightInputs == 0,
                        "cold site without a light is refused with its own reason before any change");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightDelay = Integer.MAX_VALUE;
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.LIGHT_NOT_PLACED
                                && io.lightInputs == 1 && io.bucketInputs == 0,
                        "a light that never brightens the source fails before water is placed");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightFails = true;
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(!io.task.isSuccessful()
                                && io.task.outcome().reason() == FarmTaskReason.LIGHT_NOT_PLACED
                                && io.bucketInputs == 0,
                        "a light that cannot be placed fails with the light reason");
            }
            try (RootScript io = new RootScript(1)) {
                io.coldSite(Items.TORCH); io.lightDelay = 3;
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.lightInputs == 1);
                io.resumeSameRoot(); io.finish();
                require(io.task.isSuccessful() && io.lightInputs == 1 && io.bucketInputs == 1,
                        "transient pause right after the light: no second light, setup completes");
            }
        } catch (Exception failure) {
            throw new AssertionError("cold-site cane fixture failed", failure);
        }
    }

    private static SugarCaneSetupRecoveryAdapter.Checkpoint checkpoint(
            SugarCaneSetupRecoveryAdapter.PendingMutation pending, int units,
            int highWater, int starters, int planted, boolean sourceIssued) {
        return new SugarCaneSetupRecoveryAdapter.Checkpoint(
                SugarCaneSetupRecoveryAdapter.VERSION, SugarCaneSetupRecoveryAdapter.KIND,
                OPERATION, SOURCE, SOURCE, Direction.NORTH,
                "minecraft:overworld:40:70:-8", SugarCaneSetupRecoveryAdapter.Phase.PLANT,
                FOOTPRINT, units, highWater, 0, 0, starters, planted,
                sourceIssued, pending, 99_999_999_999L, 12_000L);
    }

    private static RecoveryCheckpoint outer(SugarCaneSetupRecoveryAdapter.Checkpoint local) {
        UUID attempt = RecoveryIds.newAttemptId();
        return new RecoveryCheckpoint(
                RecoveryIds.newReceiptId(), 0, "setup_farm",
                local.phase() == SugarCaneSetupRecoveryAdapter.Phase.DONE
                        ? RecoveryCheckpoint.Phase.COMPLETE
                        : local.pending() == null ? RecoveryCheckpoint.Phase.VERIFYING
                        : RecoveryCheckpoint.Phase.MUTATING,
                attempt, local.hardDeadlineEpochMs(),
                local.remainingActiveTicks(), "playerengine:setup_farm", 1,
                SugarCaneSetupRecoverySupport.encode(local),
                SugarCaneSetupRecoverySupport.compactReceipts(local, attempt, "setup_farm"));
    }

    /** Production-encoded completed cane fixture for the sole-bridge registry contract test. */
    public static RecoveryCheckpoint completedCheckpointFixture() {
        var local = new SugarCaneSetupRecoveryAdapter.Checkpoint(
                SugarCaneSetupRecoveryAdapter.VERSION, SugarCaneSetupRecoveryAdapter.KIND,
                OPERATION, SOURCE, SOURCE, Direction.NORTH,
                "minecraft:overworld:40:70:-8", SugarCaneSetupRecoveryAdapter.Phase.DONE,
                FOOTPRINT, 0, 0, 0, 0, 0, 0, false, null,
                99_999_999_999L, 12_000L);
        return outer(local);
    }
    private static void checkpointRoundTripPreservesFrozenIdentityAndHighWater() {
        var pending = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                57, EFFECT, SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE,
                SOURCE, AIR, CANE, 4,
                SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED);
        var local = checkpoint(pending, 34, 57, 8, 3, true);
        var state = SugarCaneSetupRecoverySupport.encode(local);
        require(state.size() == 16, "pending checkpoint fits exact 16-field production cap");
        var decoded = SugarCaneSetupRecoverySupport.decode(outer(local));
        require(decoded.equals(local), "codec preserves A, direction, waypoint, pending and deadlines");
        require(decoded.sequenceHighWater() == 57 && decoded.mutationUnits() == 34,
                "compacted receipts cannot reset the mutation sequence high-water");
        var noPending = checkpoint(null, 34, 57, 8, 3, true);
        require(SugarCaneSetupRecoverySupport.encode(noPending).size() == 10,
                "settled checkpoint compacts to ten fields");
        require(SugarCaneSetupRecoverySupport.decode(outer(noPending)).equals(noPending),
                "settled checkpoint round trips");

        Map<String, TypedValue> wrong = new java.util.LinkedHashMap<>(state);
        wrong.put("plot_kind", new TypedValue.TokenValue("ordinary_crop"));
        expectFailure(() -> SugarCaneSetupRecoverySupport.decode(new RecoveryCheckpoint(
                RecoveryIds.newReceiptId(), 0, "setup_farm",
                RecoveryCheckpoint.Phase.MUTATING, RecoveryIds.newAttemptId(),
                local.hardDeadlineEpochMs(), local.remainingActiveTicks(),
                "playerengine:setup_farm", 1, wrong, List.of())),
                "wrong kind must not be silently reinterpreted");
    }

    private static void splitWorldInventoryCannotReplayAmbiguously() {
        var plant = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                2, EFFECT, SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE,
                SOURCE, AIR, CANE, 5, SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED);
        require(SugarCaneSetupRecoveryAdapter.reconcile(plant, AIR, 5)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED,
                "unchanged target and unchanged items prove unapplied");
        require(SugarCaneSetupRecoveryAdapter.reconcile(plant, CANE, 4)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED,
                "paired cane world and inventory receipt proves one applied action");
        require(SugarCaneSetupRecoveryAdapter.reconcile(plant, CANE, 5)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "world without item debit is terminal ambiguity");
        require(SugarCaneSetupRecoveryAdapter.reconcile(plant, AIR, 4)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "item debit without world placement is terminal ambiguity");
        require(SugarCaneSetupRecoveryAdapter.reconcile(plant, null, -1)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "unloaded split receipt cannot authorize replay");
    }

    private static void intactSourceRequiresNoBucket() {
        require(!SugarCaneSetupTask.sourceNeedsBucket(Blocks.WATER.defaultBlockState()),
                "intact rerun skips bucket acquisition and source intent");
        require(SugarCaneSetupTask.sourceNeedsBucket(Blocks.AIR.defaultBlockState()),
                "fresh source enters the one-bucket path");
    }

    private static void sourceCannotBePouredTwiceAfterAppliedReceipt() {
        var source = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                1, EFFECT, SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE,
                SOURCE, AIR, WATER, 1, SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED);
        require(SugarCaneSetupRecoveryAdapter.reconcile(source, WATER, 0)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED,
                "one source plus consumed bucket settles");
        require(SugarCaneSetupRecoveryAdapter.reconcile(source, AIR, 0)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "evaporated or vanished source after debit cannot cause a second pour");
        require(SugarCaneSetupRecoveryAdapter.reconcile(source, WATER, 1)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "source without bucket receipt is not asserted complete");
        require(SugarCaneSetupRecoveryAdapter.reconcile(source, AIR, 1)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED,
                "only a fully unchanged receipt can be retried");
    }

    private static void everyBoundSurvivesCheckpointValidation() {
        var maximum = checkpoint(null, 192, 576, 18, 18, true);
        require(SugarCaneSetupRecoverySupport.decode(outer(maximum)).equals(maximum),
                "192 settled units and independent 576 high-water survive codec");
        expectFailure(() -> checkpoint(null, 193, 576, 18, 18, true),
                "193rd mutation denied");
        expectFailure(() -> checkpoint(null, 192, 577, 18, 18, true),
                "sequence exhaustion denied");
        expectFailure(() -> checkpoint(null, 1, 1, 19, 0, true),
                "more than 18 starters denied");
        expectFailureReason(() -> new SugarCaneSetupRecoveryAdapter.Checkpoint(
                SugarCaneSetupRecoveryAdapter.VERSION, SugarCaneSetupRecoveryAdapter.KIND, OPERATION, SOURCE, SOURCE,
                Direction.NORTH, "waypoint", SugarCaneSetupRecoveryAdapter.Phase.PLANT,
                FOOTPRINT, 0, 0, 0, 0, 0, 0, false, null,
                99_999_999_999L, FarmPlotPolicy.WHOLE_SETUP_TICKS + 1L),
                "cane deadlines", "active deadline cannot reset above twelve thousand ticks");
        expectFailureReason(() -> new SugarCaneSetupRecoveryAdapter.Checkpoint(
                SugarCaneSetupRecoveryAdapter.VERSION, SugarCaneSetupRecoveryAdapter.KIND, OPERATION, SOURCE, SOURCE,
                Direction.NORTH, "waypoint", SugarCaneSetupRecoveryAdapter.Phase.WATER_SETTLE,
                FOOTPRINT, 0, 0, 0, 121, 0, 0, true, null,
                99_999_999_999L, 12_000L), "cane checkpoint bounds", "121st water settle tick denied");
    }

    private static void injectedBeforeAndAfterInputUseTheSameClassifier() {
        RecoveryFaultInjector.OneShot before = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER));
        try {
            before.at(RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER, OPERATION);
            throw new AssertionError("before fault did not trigger");
        } catch (RecoveryFaultInjector.InjectedFault expected) {
            require(expected.hook() == RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER,
                    "typed pre-input fault preserved");
        }
        var intent = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                1, EFFECT, SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE,
                SOURCE, AIR, WATER, 1, SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED);
        require(SugarCaneSetupRecoveryAdapter.reconcile(intent, WATER, 0)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS,
                "pre-input intent cannot claim an unexplained applied effect");
        require(SugarCaneSetupRecoveryAdapter.reconcile(intent, AIR, 1)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED,
                "before-input fault leaves a proven unapplied intent");
        RecoveryFaultInjector.OneShot after = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER));
        try {
            after.at(RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER, OPERATION);
            throw new AssertionError("after fault did not trigger");
        } catch (RecoveryFaultInjector.InjectedFault expected) {
            require(expected.hook() == RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER,
                    "typed post-input fault preserved");
        }
        require(SugarCaneSetupRecoveryAdapter.reconcile(intent.issued(), WATER, 0)
                        == SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED,
                "after-input fault settles without a second bucket");
    }

    private static void naturalUpperGrowthDoesNotInvalidateFootprint() {
        String air = SugarCaneSetupTask.footprintStateToken(Blocks.AIR.defaultBlockState(), true);
        require(air.equals(SugarCaneSetupTask.footprintStateToken(
                Blocks.SUGAR_CANE.defaultBlockState(), true)),
                "ordinary upper cane growth must retain footprint identity");
        require(!air.equals(SugarCaneSetupTask.footprintStateToken(
                Blocks.STONE.defaultBlockState(), true)),
                "hostile upper obstruction changes footprint identity");
        require(SugarCaneSetupTask.caneStateFingerprint(
                Blocks.SUGAR_CANE.defaultBlockState()).equals(
                SugarCaneSetupTask.caneStateFingerprint(
                        Blocks.SUGAR_CANE.defaultBlockState().setValue(SugarCaneBlock.AGE, 15))),
                "natural base AGE drift preserves exact cane receipt identity");
        require(!SugarCaneSetupTask.caneStateFingerprint(
                Blocks.DIRT.defaultBlockState()).equals(
                SugarCaneSetupTask.caneStateFingerprint(Blocks.STONE.defaultBlockState())),
                "non-cane block identity remains exact");
        require(!SugarCaneSetupTask.footprintStateToken(
                Blocks.AIR.defaultBlockState(), false).equals(
                SugarCaneSetupTask.footprintStateToken(
                        Blocks.SUGAR_CANE.defaultBlockState(), false)),
                "base cane remains exact receipt evidence");
    }

    private static void flatFootprintSelectsReachableUnprotectedFeet() {
        var source = new net.minecraft.core.BlockPos(SOURCE.x(), SOURCE.y(), SOURCE.z());
        require(FarmStanceNavigation.supportGeometryAllowed(
                        Blocks.DIRT.defaultBlockState(), true, false, true, 1.0F, true),
                "flat dirt floor is planner-safe support");
        java.util.function.Predicate<net.minecraft.core.BlockPos> flat = candidate ->
                candidate.getY() == source.getY() + 1
                        && !SugarCaneFarmGeometry.containsProtectedColumn(
                                source, Direction.NORTH, candidate);
        var pour = SugarCaneSetupTask.selectPerimeterStance(
                source, Direction.NORTH, source, flat);
        require(pour != null && pour.getY() == source.getY() + 1,
                "source water uses air feet one above the solid trench level");
        require(pour.equals(source.relative(Direction.SOUTH).relative(Direction.EAST).above())
                        || pour.equals(source.relative(Direction.SOUTH).relative(Direction.WEST).above()),
                "source pour prefers an unobstructed diagonal end corner over the soil rim");
        var bases = SugarCaneFarmGeometry.baseCells(source, Direction.NORTH);
        for (int index : new int[]{0, 8, 17}) {
            var foot = SugarCaneSetupTask.selectPerimeterStance(
                    source, Direction.NORTH, bases.get(index), flat);
            require(foot != null && !SugarCaneFarmGeometry.containsProtectedColumn(
                            source, Direction.NORTH, foot),
                    "first/middle/last base has an unprotected flat-footprint stance");
            var upper = SugarCaneSetupTask.selectPerimeterStance(
                    source, Direction.NORTH, bases.get(index).above(2), flat);
            require(upper != null && upper.getY() == source.getY() + 1,
                    "upper clear is approached from the same safe feet-level perimeter");
        }
        require(SugarCaneSetupTask.selectPerimeterStance(
                        source, Direction.NORTH, source, ignored -> false) == null,
                "unsafe or protected perimeter never silently becomes a stance");
    }
    private static void carriedStarterBudgetsDriveOnlyAvailableBaseMutations() {
        var source = new net.minecraft.core.BlockPos(SOURCE.x(), SOURCE.y(), SOURCE.z());
        var bases = SugarCaneFarmGeometry.baseCells(source, Direction.NORTH);
        int[] carried = {0, 1, 7, 18, 25, 7};
        int[] free = {0, 1, 7, 18, 25, 0}; // final row: all seven carried cane are reserved
        int[] expected = {0, 1, 7, 18, 18, 0};
        for (int row = 0; row < carried.length; row++) {
            ScriptedIO io = new ScriptedIO(AIR, carried[row]);
            int budget = SugarCaneSetupTask.starterCap(free[row]);
            require(budget == expected[row], "on-hand unreserved starter snapshot is exact");
            for (int index = 0; index < budget; index++) {
                var intent = scriptedIntent(index + 1,
                        SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE,
                        AIR, CANE, io.items, bases.get(index));
                require(SugarCaneSetupTask.MutationCycle.prepare(io, intent)
                        && SugarCaneSetupTask.MutationCycle.arm(io, intent.issued(),
                                "minecraft:air", "minecraft:sugar_cane"),
                        "each available base is gated by a durable intent and permit");
                io.input(intent.issued());
                require(SugarCaneSetupTask.MutationCycle.settle(io, intent.issued(),
                        SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED),
                        "each available starter has one paired world/inventory receipt");
                io.world = AIR; // next distinct base begins open in the scripted flat footprint
            }
            require(io.clicks == expected[row]
                            && io.items == carried[row] - expected[row]
                            && io.durable == null,
                    "zero/one/seven/eighteen/over-eighteen/reserved cases never acquire or overspend cane");
        }
    }
    private static final class ScriptedFault extends RuntimeException {
        private final RecoveryFaultInjector.Hook hook;
        ScriptedFault(RecoveryFaultInjector.Hook hook) { this.hook = hook; }
    }

    private static final class ScriptedIO implements SugarCaneSetupTask.MutationCycle.IO {
        private RecoveryFaultInjector injector = RecoveryFaultInjector.NONE;
        private SugarCaneSetupRecoveryAdapter.PendingMutation durable;
        private String world;
        private int items, grants, clicks, revokes, commits;
        private boolean permit;
        ScriptedIO(String initialWorld, int initialItems) {
            world = initialWorld; items = initialItems;
        }
        void armFault(RecoveryFaultInjector.Hook hook) {
            injector = new RecoveryFaultInjector.OneShot(Set.of(hook));
        }
        void clearFault() { injector = RecoveryFaultInjector.NONE; }
        @Override public void fault(RecoveryFaultInjector.Hook hook) {
            try { injector.at(hook, OPERATION); }
            catch (RecoveryFaultInjector.InjectedFault hit) { throw new ScriptedFault(hit.hook()); }
        }
        @Override public boolean persist(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            if (durable == null) {
                if (intent.phase() != SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED)
                    return false;
            } else if (!durable.equals(intent)
                    && !durable.issued().equals(intent)) return false;
            durable = intent;
            return true;
        }
        @Override public boolean grant(SugarCaneSetupRecoveryAdapter.PendingMutation intent,
                String before, String after) {
            if (!intent.equals(durable) || !world.equals(intent.before())
                    || !intent.before().equals(SugarCaneSetupRecoveryAdapter.digest(before))
                    || !intent.after().equals(SugarCaneSetupRecoveryAdapter.digest(after))) return false;
            permit = true; grants++; return true;
        }
        void input(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            if (!permit || !intent.equals(durable) || !world.equals(intent.before()))
                throw new AssertionError("ordinary input lacked persisted exact intent and permit");
            if (intent.kind() != SugarCaneSetupRecoveryAdapter.MutationKind.CLEAR_CHANNEL) items--;
            world = intent.after(); clicks++; permit = false;
        }
        @Override public boolean settle(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            if (durable == null) return true; // crash after the same exact CAS settlement
            if (!durable.equals(intent)) return false;
            durable = null; return true;
        }
        @Override public String targetDigest(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            return world;
        }
        @Override public int inventoryCount(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            return intent.kind() == SugarCaneSetupRecoveryAdapter.MutationKind.CLEAR_CHANNEL ? 0 : items;
        }
        @Override public void revoke() { permit = false; revokes++; }
    }

    private static SugarCaneSetupRecoveryAdapter.PendingMutation scriptedIntent(
            int sequence, SugarCaneSetupRecoveryAdapter.MutationKind kind,
            String before, String after, int items) {
        return scriptedIntent(sequence, kind, before, after, items,
                new net.minecraft.core.BlockPos(SOURCE.x(), SOURCE.y(), SOURCE.z()));
    }

    private static SugarCaneSetupRecoveryAdapter.PendingMutation scriptedIntent(
            int sequence, SugarCaneSetupRecoveryAdapter.MutationKind kind,
            String before, String after, int items, net.minecraft.core.BlockPos target) {
        return new SugarCaneSetupRecoveryAdapter.PendingMutation(
                sequence, RecoveryIds.semanticId("playerengine:cane_mutation",
                        OPERATION.toString(), Integer.toString(sequence)),
                kind, new TypedValue.CoordinateValue(SOURCE.dimensionId(),
                        target.getX(), target.getY(), target.getZ()), before, after, items,
                SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED);
    }
    private static void scriptedProductionMutationCycleCoversFaultsAndExactDebits() {
        require(SugarCaneSetupTask.starterCap(0) == 0
                && SugarCaneSetupTask.starterCap(19) == 18,
                "zero reserved-free cane succeeds without acquisition; maximum is eighteen");
        var source = scriptedIntent(1,
                SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE, AIR, WATER, 1);
        ScriptedIO beforeCommit = new ScriptedIO(AIR, 1);
        beforeCommit.armFault(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.prepare(beforeCommit, source),
                RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE);
        require(beforeCommit.durable == null && beforeCommit.clicks == 0,
                "before-intent fault cannot dispatch source input");
        ScriptedIO afterCommit = new ScriptedIO(AIR, 1);
        afterCommit.armFault(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.prepare(afterCommit, source),
                RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
        require(afterCommit.durable.equals(source) && afterCommit.grants == 0,
                "post-intent fault leaves durable PREPARED without an owned input");
        afterCommit.clearFault();
        require(SugarCaneSetupTask.MutationCycle.settle(afterCommit, source,
                SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED),
                "restart settles an unchanged pre-input source intent");
        require(afterCommit.clicks == 0 && afterCommit.durable == null,
                "unchanged source needs no water bucket debit");

        ScriptedIO afterInput = new ScriptedIO(AIR, 1);
        require(SugarCaneSetupTask.MutationCycle.prepare(afterInput, source), "source intent persisted");
        SugarCaneSetupTask.MutationCycle.beforeInput(afterInput, source.kind());
        var issued = source.issued();
        require(SugarCaneSetupTask.MutationCycle.arm(afterInput, issued,
                "minecraft:air", "minecraft:water"), "issued source and permit persisted");
        afterInput.input(issued);
        afterInput.armFault(RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.afterInput(afterInput, issued.kind()),
                RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER);
        require(afterInput.durable.equals(issued) && afterInput.clicks == 1,
                "after-input source fault retains durable issued evidence");
        afterInput.clearFault();
        require(SugarCaneSetupTask.MutationCycle.settle(afterInput, issued,
                SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED),
                "restart consumes one paired source receipt");
        require(afterInput.clicks == 1 && afterInput.items == 0
                && afterInput.durable == null && afterInput.revokes == 1,
                "source cannot be poured twice after a paired receipt");

        int[] sequences = {2, 10, 19};
        int[] baseIndexes = {0, 8, 17};
        var bases = SugarCaneFarmGeometry.baseCells(
                new net.minecraft.core.BlockPos(SOURCE.x(), SOURCE.y(), SOURCE.z()),
                Direction.NORTH);
        for (int index = 0; index < sequences.length; index++) {
            int sequence = sequences[index];
            var plant = scriptedIntent(sequence,
                    SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE,
                    AIR, CANE, 1, bases.get(baseIndexes[index]));
            ScriptedIO io = new ScriptedIO(AIR, 1);
            require(SugarCaneSetupTask.MutationCycle.prepare(io, plant), "plant intent persisted");
            SugarCaneSetupTask.MutationCycle.beforeInput(io, plant.kind());
            require(SugarCaneSetupTask.MutationCycle.arm(io, plant.issued(),
                    "minecraft:air", "minecraft:sugar_cane"),
                    "first/middle/last plant may input only after durable issued intent and permit");
            io.input(plant.issued());
            require(SugarCaneSetupTask.MutationCycle.settle(io, plant.issued(),
                    SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED),
                    "first/middle/last plant paired receipt settled");
            require(io.clicks == 1 && io.items == 0 && io.durable == null,
                    "each planted base consumes exactly one cane item");
        }
        ScriptedIO permitStop = new ScriptedIO(AIR, 1);
        require(SugarCaneSetupTask.MutationCycle.prepare(permitStop, source),
                "unapplied source intent first persisted");
        permitStop.armFault(RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.arm(
                permitStop, source.issued(), "minecraft:air", "minecraft:water"),
                RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN);
        require(permitStop.grants == 1 && permitStop.clicks == 0,
                "grant-before-input interruption left a durable issued intent");
        permitStop.clearFault();
        require(SugarCaneSetupTask.MutationCycle.settle(permitStop, source.issued(),
                SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED),
                "unchanged grant is revoked and settled before retry");
        var retry = scriptedIntent(2,
                SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE, AIR, WATER, 1);
        require(SugarCaneSetupTask.MutationCycle.prepare(permitStop, retry)
                && SugarCaneSetupTask.MutationCycle.arm(permitStop, retry.issued(),
                        "minecraft:air", "minecraft:water"),
                "proved-unapplied source may regrant with a new sequence");
        permitStop.input(retry.issued());
        permitStop.armFault(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.settle(permitStop,
                retry.issued(), SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED),
                RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
        require(permitStop.durable == null && permitStop.clicks == 1,
                "post-settlement fault follows durable CAS without second bucket use");
        permitStop.clearFault();
        require(SugarCaneSetupTask.MutationCycle.settle(permitStop,
                retry.issued(), SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED),
                "restart recognizes already-settled exact paired receipt");
        require(permitStop.clicks == 1 && permitStop.revokes == 2,
                "regrant and replay leave no permit or duplicate debit");

        ScriptedIO beforeWaypoint = new ScriptedIO(WATER, 0);
        beforeWaypoint.armFault(RecoveryFaultInjector.Hook.BEFORE_FARM_COMMIT);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.commit(
                beforeWaypoint, () -> beforeWaypoint.commits++),
                RecoveryFaultInjector.Hook.BEFORE_FARM_COMMIT);
        require(beforeWaypoint.commits == 0,
                "pre-completion fault cannot publish a completed waypoint");
        ScriptedIO waypoint = new ScriptedIO(WATER, 0);
        waypoint.armFault(RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT);
        expectScriptedFault(() -> SugarCaneSetupTask.MutationCycle.commit(waypoint,
                () -> waypoint.commits++), RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT);
        require(waypoint.commits == 1, "post-waypoint fault occurred after one durable completion");
    }

    private static void terminalStopIsIdempotent() {
        SugarCaneSetupTask task = new SugarCaneSetupTask(
                new net.minecraft.core.BlockPos(40, 70, -8), "minecraft:overworld", null, null);
        task.onTransientResumeAbandoned();
        var first = task.outcome();
        task.onTransientResumeAbandoned();
        task.onStop(null);
        require(first.terminal() && !first.success() && task.outcome().equals(first),
                "terminal abandonment resolves once without overwriting the original outcome");
    }

    private static void productionRootTransitions() {
        try {
            bucketContinuation();
            resumePreparedTrench();
            resumeAfterRespawn();
            supplyReturnAndStaleRoots();
            for (int carried : new int[] {0, 1, 7, 18, 25}) {
                try (RootScript io = new RootScript(carried)) {
                    io.start(RecoveryFaultInjector.NONE); io.finish();
                    require(io.task.isSuccessful() && io.task.outcome().livingBases() == Math.min(18, carried)
                            && io.task.outcome().openSlots() == 18 - Math.min(18, carried)
                            && io.plantInputs == Math.min(18, carried) && io.bucketInputs == 1,
                            "root starter budget " + carried);
                    require(!io.record(io.at).stale, "accepted commit completes prepared waypoint");
                    require(io.capture().repairPasses() == 1,
                            "unrelated first inputs do not consume repair waves; clear+pour share source slot");
                    assertRootCompletionOnce(io.task);
                }
            }
            try (RootScript io = new RootScript(18)) {
                io.reserved = 18; io.flowDelay = 40;
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.task.isSuccessful() && io.plantInputs == 0 && io.waterAge >= 40,
                        "all-reserved means zero starters after observed fluid settlement");
            }
            try (RootScript io = new RootScript(1)) {
                io.flowDelay = Integer.MAX_VALUE;
                io.start(RecoveryFaultInjector.NONE); io.finish();
                require(!io.task.isSuccessful() && io.plantInputs == 0 && io.bucketInputs == 1
                                && io.capture().waterSettleTicks() == 120,
                        "120 settle ticks deny planting and never trigger another source");
            }
            for (RecoveryFaultInjector.Hook hook : new RecoveryFaultInjector.Hook[] {
                    RecoveryFaultInjector.Hook.BEFORE_FARM_CLEAR, RecoveryFaultInjector.Hook.AFTER_FARM_CLEAR,
                    RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER, RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER,
                    RecoveryFaultInjector.Hook.BEFORE_FARM_COMMIT, RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT})
                rootFaultRoundTrip(hook, 1);
            for (int ordinal : new int[] {1, 9, 18}) {
                rootFaultRoundTrip(RecoveryFaultInjector.Hook.BEFORE_FARM_TILL, ordinal);
                rootFaultRoundTrip(RecoveryFaultInjector.Hook.AFTER_FARM_TILL, ordinal);
            }
            for (int split : new int[] {1, 2}) {
                try (RootScript io = new RootScript(1)) {
                    io.start(RecoveryFaultInjector.NONE);
                    io.until(() -> io.phase(SugarCaneSetupRecoveryAdapter.Phase.PLANT));
                    io.split = split; io.until(() -> io.plantInputs == 1);
                    io.reconstruct(io.capture()); io.finish();
                    require(!io.task.isSuccessful() && io.plantInputs == 1,
                            "split receipt cannot replay through root reconstruction");
                }
            }
            for (boolean reconstruct : new boolean[] {false, true}) {
                try (RootScript io = new RootScript(0)) {
                    io.noEffect = true; io.start(RecoveryFaultInjector.NONE);
                    for (int expected = 1; expected <= 3; expected++) {
                        int want = expected; io.until(() -> io.clearInputs == want);
                        var cp = io.capture();
                        require(cp.repairPasses() == expected - 1, "physical input ordinal sets repair wave");
                        if (reconstruct) io.reconstruct(cp); else io.resumeSameRoot();
                    }
                    io.finish();
                    require(io.clearInputs == 3 && io.task.outcome().reason()
                                    == FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED
                                    && io.capture().repairPasses() == 2,
                            "fourth input denied after same-root/reconstructed interruptions");
                }
            }
            try (RootScript io = new RootScript(0)) {
                io.noEffect = true; io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.clearInputs == 1);
                var old = io.capture();
                io.until(() -> io.clearInputs == 3);
                io.reconstruct(old); io.finish();
                require(io.clearInputs == 3 && io.capture().repairPasses() == 2 && !io.task.isSuccessful(),
                        "child retries persist before input and dominate an older checkpoint after crash");
            }
            try (RootScript io = new RootScript(0)) {
                io.noEffect = true; io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.clearInputs == 3 && !io.task.isSuccessful(), "child-internal fourth attempt denied");
            }
            try (RootScript io = new RootScript(1)) {
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.phase(SugarCaneSetupRecoveryAdapter.Phase.COMMIT));
                io.blocks.put(SugarCaneFarmGeometry.baseCells(io.at, Direction.NORTH).get(10), Blocks.SUGAR_CANE.defaultBlockState());
                io.finish();
                require(io.task.outcome().livingBases() == 2 && io.task.outcome().openSlots() == 16,
                        "final outcome derives accepted COMMIT scan instead of prior VERIFY scan");
            }
            try (RootScript io = new RootScript(1)) {
                io.start(RecoveryFaultInjector.NONE); io.until(() -> io.clearInputs == 1);
                var before = io.capture(); SugarCaneSetupTask same = io.task;
                io.resumeSameRoot();
                require(io.task == same && io.capture().hardDeadlineEpochMs() == before.hardDeadlineEpochMs(),
                        "transient retains root and original deadline");
                io.now = before.hardDeadlineEpochMs(); io.step();
                require(io.task.outcome().reason() == FarmTaskReason.SETUP_TIMEOUT, "whole-operation deadline survives pause");
                assertRootCompletionOnce(io.task);
            }
            try (RootScript io = new RootScript(1)) {
                io.start(RecoveryFaultInjector.NONE); io.until(() -> io.clearInputs == 1);
                io.task.onTransientResumeAbandoned(); io.task.onStop(null);
                require(io.task.outcome().reason() == FarmTaskReason.CANCELLED_OPERATOR, "terminal cancellation reason preserved");
                assertRootCompletionOnce(io.task);
            }
            try (RootScript io = new RootScript(1)) {
                io.start(RecoveryFaultInjector.NONE); io.until(() -> io.clearInputs == 1);
                var cp = io.capture();
                var expired = new SugarCaneSetupRecoveryAdapter.Checkpoint(cp.version(), cp.plotKind(), cp.operationId(),
                        cp.commandAnchor(), cp.source(), cp.direction(), cp.preparedWaypointId(), cp.phase(),
                        cp.footprintDigest(), cp.mutationUnits(), cp.sequenceHighWater(), cp.repairPasses(),
                        cp.waterSettleTicks(), cp.initialFreeStarters(), cp.plantedThisRun(), cp.sourcePlacementIssued(),
                        cp.pending(), cp.targetAttempts(), cp.hardDeadlineEpochMs(), 0);
                io.reconstruct(expired); io.step();
                require(io.task.outcome().reason() == FarmTaskReason.SETUP_TIMEOUT
                                && io.capture().remainingActiveTicks() == 0 && io.clearInputs == 1,
                        "exhausted active budget remains zero and cannot authorize a resumed input");
            }
            try (RootScript io = new RootScript(1)) {
                io.failBudgetWrite = true; io.start(RecoveryFaultInjector.NONE); io.finish();
                require(io.clearInputs == 0 && !io.task.isSuccessful(), "failed durable budget write denies first input");
            }
            terminalRootCountsAreObservedWithoutSettling();
            rootSelectionUsesExistingRegistry();
        } catch (Exception failure) {
            throw new AssertionError("production cane root fixture failed", failure);
        }
    }

    private static void bucketContinuation() throws Exception {
        try (RootScript io = new RootScript(2)) {
            io.bucket = 0;
            io.start(RecoveryFaultInjector.NONE);
            SugarCaneSetupTask root = io.task;
            io.until(() -> io.emptyBuckets == 1);
            var before = io.capture();
            io.resumeSameRoot();
            require(io.task == root && before.hardDeadlineEpochMs() == io.capture().hardDeadlineEpochMs(),
                    "bucket acquisition retains the selected root and deadline");
            io.finish();
            require(root.isSuccessful() && io.bucketRequests == 1 && io.waterRequests == 1
                            && io.clearInputs == 1 && io.bucketInputs == 1 && io.plantInputs == 2,
                    "resume after bucket acquisition uses inventory without duplicating any action");
            assertRootCompletionOnce(root);
        }
        try (RootScript io = new RootScript(0)) {
            io.bucket = 0;
            io.start(RecoveryFaultInjector.NONE);
            io.finish();
            require(io.task.isSuccessful() && io.bucketRequests == 1 && io.waterRequests == 1
                            && io.bucketInputs == 1 && io.task.outcome().openSlots() == 18,
                    "no equipment or starters still produces one irrigated trench");
        }
        try (RootScript io = new RootScript(1)) {
            io.bucket = 0;
            io.missingSupply = true;
            io.start(RecoveryFaultInjector.NONE);
            io.finish();
            require(io.task.outcome().reason() == FarmTaskReason.BUCKET_UNAVAILABLE
                            && io.bucketRequests == 1 && io.waterRequests == 0 && io.record(io.at).stale,
                    "a child claiming completion without a bucket cannot start filling or loop");
        }
    }

    private static void supplyReturnAndStaleRoots() throws Exception {
        try (RootScript io = new RootScript(1)) {
            io.bucket = 0;
            io.remoteSupplies = true;
            io.start(RecoveryFaultInjector.NONE);
            io.until(() -> io.away);
            io.resumeSameRoot();
            io.finish();
            require(io.task.isSuccessful() && io.returns == 2 && io.bucketRequests == 1
                            && io.waterRequests == 1 && io.bucketInputs == 1 && io.plantInputs == 1,
                    "return before surveying after both distant supplies, including a transient pause");
        }
        try (RootScript io = new RootScript(0)) {
            io.bucket = 0;
            io.remoteSupplies = io.blockReturn = true;
            io.start(RecoveryFaultInjector.NONE); io.finish();
            require(io.task.outcome().reason() == FarmTaskReason.RESOURCE_RETURN_FAILED
                            && !io.task.outcome().countsAvailable()
                            && io.returns == FarmPlotPolicy.RESOURCE_RETURN_TICKS && io.bucketInputs == 0,
                    "a blocked return fails within its bound without a remote pour");
        }
        try (RootScript io = new RootScript(0)) {
            io.bucket = 0;
            io.start(RecoveryFaultInjector.NONE);
            io.until(() -> io.emptyBuckets == 1);
            var previous = io.record(io.at);
            var transferred = FarmWaypointService.continueCaneAttemptLedger(io.access, previous,
                    io.access.mutationGeneration(), UUID.randomUUID().toString(), io.bot.toString(),
                    null, ignored -> false);
            require(io.accepted(transferred), "new root assumes the idle ledger");
            io.existingWater();
            var completed = io.register(FarmWaypointObservation.sugarCane(
                    io.dimension(), io.at, io.facing, 18, 18, List.of(), io.ticks), false);
            require(io.accepted(completed) && !completed.current().stale, "replacement finished the site");
            long generation = io.access.mutationGeneration();
            io.finish();
            require(io.task.outcome().reason() == FarmTaskReason.CANE_RECOVERY_CONFLICT
                            && io.access.mutationGeneration() == generation
                            && completed.current().semanticallyEquals(io.record(io.at)) && io.waterRequests == 0,
                    "old gathering root cannot reset the completed replacement or its budget");
        }
    }

    private static void resumePreparedTrench() throws Exception {
        try (RootScript io = new RootScript(0)) {
            io.bucket = 0;
            io.emptyBuckets = 1;
            String attempts = io.loadDryTrench(io.bot);
            WaypointRecord old = io.record(io.at);
            io.startAuto();
            io.until(() -> io.waterRequests == 1);
            var saved = FarmWaypointService.readCaneAttemptLedger(io.record(io.at)).ledger();
            require(saved.operationId().equals(OPERATION.toString()) && saved.attempts().equals(attempts)
                            && saved.repairPasses() == 1 && io.capture().mutationUnits() == 10,
                    "fresh command inherits the reloaded trench budget, including repeated clicks");
            require(!io.accepted(FarmWaypointService.continueCaneAttemptLedger(io.access, old,
                            io.access.mutationGeneration(), UUID.randomUUID().toString(), io.bot.toString(),
                            null, ignored -> false)),
                    "a stale snapshot cannot reclaim the transferred trench");
            io.finish();
            require(io.task.isSuccessful() && io.task.outcome().source().equals(io.at)
                            && io.clearInputs == 0 && io.bucketRequests == 0 && io.waterRequests == 1
                            && io.bucketInputs == 1 && io.access.recordCount() == 1 && !io.record(io.at).stale
                            && io.record(io.at).farmData().direction().orElseThrow() == Direction.WEST,
                    "resume fills the original dry trench exactly once without moving or redigging");
        }
        try (RootScript io = new RootScript(0)) {
            io.loadDryTrench(UUID.randomUUID());
            long generation = io.access.mutationGeneration();
            io.startAuto(); io.finish();
            require(io.task.outcome().reason() == FarmTaskReason.CANE_RECOVERY_CONFLICT
                            && io.access.mutationGeneration() == generation && io.bucketInputs == 0
                            && FarmFeedback.sugarCaneSetupModel(io.task.outcome()).contains("saved trench"),
                    "a different bot cannot take over a prepared trench or be told terrain changed");
        }
        try (RootScript io = new RootScript(0)) {
            io.start(RecoveryFaultInjector.NONE);
            io.until(() -> io.clearInputs == 1);
            long generation = io.access.mutationGeneration();
            var other = new SugarCaneSetupTask(io.at, io.dimension(), null, UUID.randomUUID(),
                    RecoveryIds.newAttemptId(), RecoveryFaultInjector.NONE, null, io);
            io.task = other;
            other.onStart(); io.finish();
            require(other.outcome().reason() == FarmTaskReason.CANE_RECOVERY_CONFLICT
                            && io.access.mutationGeneration() == generation && io.clearInputs == 1
                            && FarmWaypointService.readCaneIntent(io.record(io.at)).status()
                            == FarmWaypointService.CaneIntentStatus.VALID,
                    "an unsettled input must stay with its original operation");
        }
    }

    private static void resumeAfterRespawn() throws Exception {
        var scope = EllieGPSStorageScope.scoped(UUID.randomUUID(), "alpha");
        UUID previousBody = UUID.randomUUID();
        try (RootScript io = new RootScript(0)) {
            io.access = io.runtime.registry().getOrLoad(scope);
            io.liveIdentity = scope;
            io.bucket = 0; io.emptyBuckets = 1;
            String attempts = io.loadDryTrench(previousBody);
            io.startAuto();
            io.until(() -> io.waterRequests == 1);
            var transferred = FarmWaypointService.readCaneAttemptLedger(io.record(io.at)).ledger();
            require(transferred.botId().equals(io.bot.toString())
                            && transferred.attempts().equals(attempts) && transferred.repairPasses() == 1,
                    "respawn changes permit body without erasing the prior excavation budget");
            io.finish();
            require(io.task.isSuccessful() && io.clearInputs == 0 && io.bucketRequests == 0
                            && io.bucketInputs == 1 && io.waterRequests == 1
                            && io.access.recordCount() == 1 && !io.record(io.at).stale,
                    "same owner and character complete one reloaded trench in a new body");
        }
        for (var identity : new EllieGPSStorageScope[] {
                EllieGPSStorageScope.scoped(UUID.randomUUID(), "alpha"),
                EllieGPSStorageScope.scoped(scope.ownerUuid(), "beta"), null, scope}) {
            try (RootScript io = new RootScript(0)) {
                io.access = io.runtime.registry().getOrLoad(scope);
                io.liveIdentity = identity;
                if (scope.equals(identity)) io.registeredBody = previousBody;
                io.loadDryTrench(previousBody);
                long generation = io.access.mutationGeneration();
                io.startAuto(); io.finish();
                require(io.task.outcome().reason() == FarmTaskReason.CANE_RECOVERY_CONFLICT
                                && generation == io.access.mutationGeneration()
                                && io.clearInputs == 0 && io.bucketInputs == 0,
                        "wrong owner, wrong character, missing identity or live prior body denies transfer");
            }
        }
        require(com.player2.playerengine.TaskCatalogue.getItemTask("water_bucket", 1)
                        instanceof com.player2.playerengine.tasks.resources.CollectBucketLiquidTask.CollectWaterBucketTask,
                "ordinary water_bucket acquisition uses the independent liquid collector");
        require(new com.player2.playerengine.commands.GetCommand().getDescription().contains("get water_bucket 1"),
                "explain the standalone water bucket route to the companion");
    }

    private static void terminalRootCountsAreObservedWithoutSettling() throws Exception {
        for (int settled : new int[] {1, 9}) {
            try (RootScript io = new RootScript(18)) {
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.task.outcome().plantedThisRun() == settled);
                io.noEffect = true; io.finish();
                var outcome = io.task.outcome();
                require(outcome.reason() == FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED
                                && outcome.countsAvailable() && outcome.plantedThisRun() == settled
                                && outcome.livingBases() == settled && outcome.openSlots() == 18 - settled,
                        "failed first/middle planting reports observed partial counts");
                require(io.record(io.at).stale && FarmWaypointService.readCaneIntent(io.record(io.at)).status()
                                == FarmWaypointService.CaneIntentStatus.VALID,
                        "failure observation retains prepared authority and unresolved intent");
            }
            try (RootScript io = new RootScript(18)) {
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.plantInputs == settled);
                var intent = FarmWaypointService.readCaneIntent(io.record(io.at));
                long generation = io.access.mutationGeneration();
                int confirmed = io.task.outcome().plantedThisRun();
                io.task.onTransientResumeAbandoned();
                var outcome = io.task.outcome();
                require(outcome.reason() == FarmTaskReason.CANCELLED_OPERATOR && outcome.countsAvailable()
                                && outcome.livingBases() == settled && outcome.openSlots() == 18 - settled
                                && outcome.plantedThisRun() == confirmed,
                        "cancel observes first/middle physical base without falsely settling pending receipt");
                require(generation == io.access.mutationGeneration() && io.record(io.at).stale
                                && intent.equals(FarmWaypointService.readCaneIntent(io.record(io.at))),
                        "terminal physical scan performs no authoritative write or intent settlement");
                assertRootCompletionOnce(io.task);
            }
        }
        for (boolean throwsFailure : new boolean[] {false, true}) {
            try (RootScript io = new RootScript(18)) {
                io.start(RecoveryFaultInjector.NONE);
                io.until(() -> io.task.outcome().plantedThisRun() == 9);
                io.scanThrows = throwsFailure; io.scanUnavailable = !throwsFailure;
                long generation = io.access.mutationGeneration();
                io.task.onTransientResumeAbandoned();
                var outcome = io.task.outcome();
                require(!outcome.countsAvailable() && outcome.livingBases() == -1 && outcome.openSlots() == -1
                                && outcome.plantedThisRun() == 9 && outcome.reason() == FarmTaskReason.CANCELLED_OPERATOR
                                && generation == io.access.mutationGeneration(),
                        "unavailable/throwing scan preserves known settled count and explicitly unknown physical counts");
            }
        }
    }

    private static void recoveryAdapterAllowsOnlyWaterSettleFlowDrift() {
        try (RootScript io = new RootScript(1)) {
            io.flowDelay = 40; io.start(RecoveryFaultInjector.NONE);
            io.until(() -> io.phase(SugarCaneSetupRecoveryAdapter.Phase.WATER_SETTLE));
            var waiting = io.capture();
            require(waiting.pending() == null, "water waiting has no pending mutation receipt");
            io.installFlow();
            var live = new SugarCaneSetupRecoveryAdapter.LiveObservation(true, io.dimension(),
                    io.footprint(), null, -1, null, false);
            require(!waiting.footprintDigest().equals(live.footprintDigest()), "fixture changes actual flowing-water footprint");
            var verdict = SugarCaneSetupRecoveryAdapter.reconcile(waiting, live);
            require(verdict instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.ReplayVerifiedRemainder replay
                            && replay.verifiedUnits() == 0 && replay.remainingUnits() == 1,
                    "cash-in adapter admits water-settle flow change for root revalidation");
            var planting = new SugarCaneSetupRecoveryAdapter.Checkpoint(waiting.version(), waiting.plotKind(), waiting.operationId(),
                    waiting.commandAnchor(), waiting.source(), waiting.direction(), waiting.preparedWaypointId(),
                    SugarCaneSetupRecoveryAdapter.Phase.PLANT, waiting.footprintDigest(), waiting.mutationUnits(),
                    waiting.sequenceHighWater(), waiting.repairPasses(), waiting.waterSettleTicks(), waiting.initialFreeStarters(),
                    waiting.plantedThisRun(), waiting.sourcePlacementIssued(), null, waiting.targetAttempts(),
                    waiting.hardDeadlineEpochMs(), waiting.remainingActiveTicks());
            var denied = SugarCaneSetupRecoveryAdapter.reconcile(planting, live);
            require(denied instanceof com.player2.playerengine.agentic.resume.RecoveryOverlay.AmbiguityTerminal ambiguity
                            && "cane_footprint_drift".equals(ambiguity.reasonToken()),
                    "same changed footprint is denied by adapter in unrelated planting phase");
            io.reconstruct(waiting); io.finish();
            require(io.task.isSuccessful() && io.bucketInputs == 1 && io.plantInputs == 1,
                    "admitted water cash-in resumes real root without another pour");
        } catch (Exception failure) {
            throw new AssertionError("water cash-in fixture failed", failure);
        }
    }

    private static void rootFaultRoundTrip(RecoveryFaultInjector.Hook hook, int ordinal) throws Exception {
        try (RootScript io = new RootScript(18)) {
            int[] seen = {0};
            io.start((atHook, attempt) -> {
                if (atHook == hook && ++seen[0] == ordinal)
                    throw new RecoveryFaultInjector.InjectedFault(hook, attempt);
            });
            io.until(() -> io.task.pendingRecoverableInterrupt().isPresent());
            require(seen[0] == ordinal && !io.task.isTerminal(), "real root fault was injected");
            var before = io.capture(); io.reconstruct(before); io.finish(); var after = io.capture();
            require(io.task.isSuccessful() && io.clearInputs == 1 && io.bucketInputs == 1 && io.plantInputs == 18,
                    "fault recovery without duplicate world/item effect: " + hook + "/" + ordinal);
            require(after.source().equals(before.source()) && after.direction() == before.direction()
                            && after.operationId().equals(before.operationId())
                            && after.hardDeadlineEpochMs() == before.hardDeadlineEpochMs()
                            && after.remainingActiveTicks() <= before.remainingActiveTicks()
                            && after.sequenceHighWater() >= before.sequenceHighWater(),
                    "reconstruction preserves A/d/op/deadline/sequence: " + hook);
            assertRootCompletionOnce(io.task);
        }
    }

    private static void assertRootCompletionOnce(SugarCaneSetupTask root) {
        var harness = new com.player2.playerengine.executor.TaskStepExecutorAdapterSelfTest.ChainPreflightHarness(() -> false);
        var execution = harness.createRunningExecution("cane_setup", "setup_farm", "fixture_running");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        harness.seedAuthoritative(execution, root, () -> {
            require(root.isTerminal(), "actual tracked callback observes terminal root");
            require(harness.getLastCompletedExecution().orElse(null) == execution, "actual completion history owns original execution");
            calls.incrementAndGet();
        });
        require(harness.ownsAuthoritative(execution, root), "actual tracker owns root before finish");
        var status = root.isSuccessful() ? com.player2.playerengine.executor.StepState.SUCCEEDED
                : com.player2.playerengine.executor.StepState.FAILED;
        harness.finishAuthoritativeOutcome(execution, status, root.controlledReason());
        harness.repeatCapturedCompletion();
        require(calls.get() == 1, "real CompletionTracker publishes success/cancel/failure callback exactly once");
    }

    private static void rootSelectionUsesExistingRegistry() throws Exception {
        try (RootScript io = new RootScript(0)) {
            var near = FarmWaypointObservation.sugarCane(io.dimension(), io.at, Direction.NORTH, 18, 18, List.of(), 0);
            var far = FarmWaypointObservation.sugarCane(io.dimension(), io.at.offset(12, 0, 0), Direction.NORTH, 18, 18, List.of(), 0);
            var completed = FarmWaypointService.registerOrRefresh(io.access, near, WaypointRecord.ORIGIN_BOT_PLACED).current();
            var stale = FarmWaypointService.registerPrepared(io.access, far, WaypointRecord.ORIGIN_BOT_PLACED).current();
            require(io.selectExisting(io.at).id.equals(stale.id), "far stale farm precedes near completed farm");
            io.access.delete(stale.id);
            var ordinary = FarmWaypointService.registerOrRefresh(io.access,
                    new FarmWaypointObservation(io.dimension(), io.at.offset(1, 0, 0), 4, 80, 80, List.of(), 0),
                    WaypointRecord.ORIGIN_BOT_PLACED).current();
            require(io.selectExisting(io.at.offset(1, 0, 0)).id.equals(completed.id),
                    "completed rerun selected and closer ordinary farm excluded");
            Path file = io.access.location().authoritativeFile();
            io.runtime.close();
            expectFailure(() -> io.selectExisting(io.at), "unavailable registry cannot choose duplicate site");
            com.google.gson.JsonArray entries = new com.google.gson.JsonArray();
            for (int i = 0; i <= FarmPlotPolicy.MAX_CANDIDATE_CENTERS; i++) {
                WaypointRecord copy = ordinary.copy();
                BlockPos pos = io.at.offset(1000 + 20 * i, 0, 0);
                copy.id = WaypointRecord.idFor(io.dimension(), pos);
                copy.pos = new int[] {pos.getX(), pos.getY(), pos.getZ()};
                entries.add(copy.toJson());
            }
            com.google.gson.JsonObject document = new com.google.gson.JsonObject();
            document.addProperty("schemaVersion", 1); document.add("waypoints", entries);
            Files.writeString(file, document.toString());
            io.runtime = new EllieGPSRuntimeState(io.directory); io.access = io.runtime.registry().global();
            require(io.access.recordCount() > FarmPlotPolicy.MAX_CANDIDATE_CENTERS, "over-cap registry fixture loaded");
            expectFailure(() -> io.selectExisting(io.at), "over-cap registry cannot choose duplicate site");
        }
    }

    /** Real root and persistence; only external world/clock/inventory/input effects are scripted. */
    private static final class RootScript implements SugarCaneSetupTask.RootIO, FarmSiteWorldView, AutoCloseable {
        final BlockPos at = new BlockPos(SOURCE.x(), SOURCE.y(), SOURCE.z());
        final UUID bot = UUID.randomUUID();
        EllieGPSStorageScope liveIdentity;
        UUID registeredBody;
        final Path directory;
        EllieGPSRuntimeState runtime;
        EllieGPSAccess access;
        SugarCaneSetupTask task;
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        int cane, reserved, bucket = 1, clearInputs, bucketInputs, plantInputs, split;
        int emptyBuckets, bucketRequests, waterRequests;
        boolean missingSupply;
        boolean remoteSupplies, away, blockReturn;
        int returns;
        Direction facing = Direction.NORTH;
        int flowDelay, waterAge = -1;
        long now = 1_000, ticks, grantedGeneration = -1;
        boolean noEffect, failBudgetWrite, scanUnavailable, scanThrows;
        boolean cold, lightFails, lightHoldInput, lightNoEffect, lightSpendsItem, lightHoldAck;
        Item lightCarried;
        int lightLeft, lightInputs, lightDelay, lightChildren, lastLightBudget;
        final Map<BlockPos, Long> torches = new HashMap<>();
        final List<String> events = new java.util.ArrayList<>();
        RootScript(int cane) throws Exception {
            this.cane = cane;
            directory = Files.createTempDirectory("cane-root-transitions-");
            runtime = new EllieGPSRuntimeState(directory); access = runtime.registry().global();
            for (BlockPos channel : SugarCaneFarmGeometry.waterCells(at, Direction.NORTH))
                blocks.put(channel.below(), Blocks.STONE.defaultBlockState());
            for (BlockPos support : SugarCaneFarmGeometry.supportCells(at, Direction.NORTH)) {
                blocks.put(support, Blocks.DIRT.defaultBlockState());
                blocks.put(support.below(), Blocks.STONE.defaultBlockState());
            }
            blocks.put(at, Blocks.DIRT.defaultBlockState());
        }
        /** Cold biome, no block light anywhere, solid ground beside the cap for a carried light. */
        void coldSite(Item carried) {
            cold = true; lightCarried = carried; lightLeft = carried == null ? 0 : 1;
            BlockPos cap = at.relative(Direction.SOUTH);
            for (Direction side : new Direction[] {Direction.EAST, Direction.WEST}) {
                blocks.put(cap.relative(side), Blocks.DIRT.defaultBlockState());
                blocks.put(cap.relative(side).below(), Blocks.STONE.defaultBlockState());
            }
        }
        void snowyBases() {
            for (BlockPos base : SugarCaneFarmGeometry.baseCells(at, Direction.NORTH))
                blocks.put(base, Blocks.SNOW.defaultBlockState());
        }
        BlockPos lightCorner(Direction side) { return at.relative(Direction.SOUTH).relative(side).above(); }
        /** One snow layer on both light corners, as snowfall leaves them. */
        void snowyCorners() {
            blocks.put(lightCorner(Direction.EAST), Blocks.SNOW.defaultBlockState());
            blocks.put(lightCorner(Direction.WEST), Blocks.SNOW.defaultBlockState());
        }
        /** The source already holds still water and the channel already flows. */
        void existingWater() {
            blocks.put(at, Blocks.WATER.defaultBlockState());
            installFlow();
        }
        long torchCount() { return blocks.values().stream().filter(state -> state.is(Blocks.TORCH)).count(); }
        int lightAt(BlockPos pos) {
            if (!cold) return 15;
            BlockState state = state(pos);
            if (state.is(Blocks.DIRT) || state.is(Blocks.STONE)) return 0;
            int best = 0;
            for (Map.Entry<BlockPos, Long> torch : torches.entrySet()) {
                if (ticks < torch.getValue() + lightDelay) continue;
                long distance = Math.abs(pos.getX() - torch.getKey().getX())
                        + Math.abs(pos.getY() - torch.getKey().getY())
                        + Math.abs(pos.getZ() - torch.getKey().getZ());
                best = Math.max(best, (int) Math.max(0, 14 - distance));
            }
            return best;
        }
        void start(RecoveryFaultInjector faults) {
            task = new SugarCaneSetupTask(at, SOURCE.dimensionId(), at, OPERATION,
                    RecoveryIds.newAttemptId(), faults, null, this);
            task.onStart();
        }
        void startAuto() {
            task = new SugarCaneSetupTask(at.offset(3, 0, 3), dimension(), null, OPERATION,
                    RecoveryIds.newAttemptId(), RecoveryFaultInjector.NONE, null, this);
            task.onStart();
        }
        /** Old schema, eight excavated channel blocks, two of them retried. Reload from real GPS JSON. */
        String loadDryTrench(UUID builder) throws Exception {
            facing = Direction.WEST;
            blocks.clear();
            char[] attempts = SugarCaneSetupRecoveryAdapter.EMPTY_ATTEMPTS.toCharArray();
            var envelope = SugarCaneFarmGeometry.scanEnvelope(at, facing);
            int index = 0;
            for (BlockPos pos : SugarCaneFarmGeometry.waterCells(at, facing)) {
                blocks.put(pos.below(), Blocks.DIRT.defaultBlockState());
                attempts[envelope.indexOf(pos)] = index == 5 || index == 6 ? '2' : '1';
                index++;
            }
            for (BlockPos pos : SugarCaneFarmGeometry.supportCells(at, facing)) {
                blocks.put(pos, Blocks.GRASS_BLOCK.defaultBlockState());
                blocks.put(pos.below(), Blocks.DIRT.defaultBlockState());
            }
            var prepared = register(FarmWaypointObservation.sugarCane(
                    dimension(), at, facing, 18, 18, List.of(), ticks), true).current();
            var initial = FarmWaypointService.beginCaneAttemptLedger(access, prepared,
                    access.mutationGeneration(), UUID.randomUUID().toString(), builder.toString()).current();
            var extras = initial.farmData().extras();
            var ledger = extras.getAsJsonObject("caneAttemptLedger");
            ledger.addProperty("attempts", new String(attempts));
            ledger.addProperty("repairPasses", 1);
            var partial = initial.copy();
            partial.data = FarmWaypointData.sugarCane(facing, 18, 18, List.of(), extras);
            require(accepted(access.updateCaneExpected(access.mutationGeneration(), initial, partial)),
                    "seed existing dry trench");
            var savedScope = access.scope();
            runtime.close(); runtime = new EllieGPSRuntimeState(directory);
            access = runtime.registry().getOrLoad(savedScope);
            return new String(attempts);
        }
        void step() {
            ticks++;
            if (waterAge >= 0 && ++waterAge >= flowDelay) installFlow();
            Task child = task.onTick();
            if (child instanceof ScriptSupply supply) supply.input();
            if (child instanceof com.player2.playerengine.tasks.movement.GetToBlockTask) {
                returns++;
                if (!blockReturn) away = false;
            }
            if (child instanceof ScriptChild scripted) scripted.input();
            if (child instanceof ScriptLight light) light.input();
        }
        void until(java.util.function.BooleanSupplier condition) {
            for (int i = 0; i < 2_000 && !condition.getAsBoolean() && !task.isTerminal(); i++) step();
            require(condition.getAsBoolean(), "root did not reach requested boundary; " + task.outcome());
        }
        void finish() { until(task::isTerminal); }
        SugarCaneSetupRecoveryAdapter.Checkpoint capture() {
            var captured = task.captureLiveRecoveryCheckpoint(OPERATION, Long.MAX_VALUE, Long.MAX_VALUE);
            require(captured.checkpoint() != null, "production root checkpoint captured");
            return SugarCaneSetupRecoverySupport.decode(outer(captured.checkpoint()));
        }
        boolean phase(SugarCaneSetupRecoveryAdapter.Phase phase) {
            return task.outcome().source() != null && record(at) != null && capture().phase() == phase;
        }
        void resumeSameRoot() {
            require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN), "root accepts transient pause");
            task.afterChildrenStopped(); task.onStart();
        }
        void reconstruct(SugarCaneSetupRecoveryAdapter.Checkpoint cp) {
            task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN);
            task.afterChildrenStopped();
            runtime.close(); runtime = new EllieGPSRuntimeState(directory); access = runtime.registry().global();
            var decoded = SugarCaneSetupRecoverySupport.decode(outer(cp));
            UUID attempt = RecoveryIds.newAttemptId();
            task = new SugarCaneSetupTask(at, SOURCE.dimensionId(), at, OPERATION, attempt,
                    RecoveryFaultInjector.NONE, new SugarCaneSetupRecoveryAdapter.RestartSpec(decoded, attempt), this);
            task.onStart();
        }
        void installFlow() {
            var water = SugarCaneFarmGeometry.waterCells(at, facing);
            for (int i = 1; i < water.size(); i++) blocks.put(water.get(i),
                    Blocks.WATER.defaultBlockState().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, i));
        }
        @Override public boolean initialize() { return access.isUsable(); }
        @Override public long now() { return now; }
        @Override public long gameTime() { return ticks; }
        @Override public String dimension() { return SOURCE.dimensionId(); }
        @Override public FarmSiteWorldView view(WaypointRecord owned) { return this; }
        @Override public BlockState state(BlockPos pos) { return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState()); }
        @Override public boolean loaded(BlockPos pos) { return !away; }
        @Override public WaypointRecord record(BlockPos pos) { return access.byPosition(dimension(), pos); }
        @Override public WaypointRecord selectExisting(BlockPos anchor) {
            return SugarCaneSetupTask.selectExistingAutoCane(access, dimension(), anchor);
        }
        @Override public WaypointMutationResult register(FarmWaypointObservation observed, boolean prepared) {
            return prepared ? FarmWaypointService.registerPrepared(access, observed, WaypointRecord.ORIGIN_BOT_PLACED)
                    : FarmWaypointService.registerOrRefresh(access, observed, WaypointRecord.ORIGIN_BOT_PLACED);
        }
        @Override public FarmObservationResult scan(WaypointRecord record) {
            if (scanThrows) throw new IllegalStateException("scripted scan unavailable");
            if (scanUnavailable || !SugarCaneSitePlanner.waterReady(this, at, facing).valid())
                return new FarmObservationResult(FarmObservationStatus.UNLOADED, null, "fixture_unavailable");
            int living = 0;
            for (BlockPos base : SugarCaneFarmGeometry.baseCells(at, facing))
                if (state(base).is(Blocks.SUGAR_CANE)) living++;
            return new FarmObservationResult(FarmObservationStatus.OBSERVED,
                    FarmWaypointObservation.sugarCane(dimension(), at, facing, 18, 18 - living,
                            living == 0 ? List.of() : List.of(new FarmCropCount("minecraft:sugar_cane", "minecraft:sugar_cane", living)), ticks), "");
        }
        @Override public WaypointMutationResult beginLedger(WaypointRecord record) {
            return FarmWaypointService.beginCaneAttemptLedger(access, record, access.mutationGeneration(), OPERATION.toString(), bot.toString());
        }
        @Override public WaypointMutationResult continueLedger(WaypointRecord record) {
            return FarmWaypointService.continueCaneAttemptLedger(access, record, access.mutationGeneration(),
                    task.permitOperationId().toString(), bot.toString(), liveIdentity,
                    previous -> previous.equals(registeredBody));
        }
        @Override public WaypointMutationResult advanceLedger(WaypointRecord record, BlockPos target, int repairs) {
            return failBudgetWrite ? new WaypointMutationResult(WaypointMutationStatus.FAILED_JSON_COMMIT, record, null)
                    : FarmWaypointService.advanceCaneAttemptLedger(access, record, access.mutationGeneration(),
                            OPERATION.toString(), bot.toString(), target, repairs);
        }
        @Override public boolean projectionReady() { return true; }
        @Override public UUID botId() { return bot; }
        @Override public int count(Item item) {
            if (item == Items.BUCKET) return emptyBuckets;
            return item == Items.SUGAR_CANE ? cane : item == lightCarried ? lightLeft : bucket;
        }
        @Override public int freeCane() { return Math.max(0, cane - reserved); }
        @Override public BlockPos stance(BlockPos target) { return at.offset(2, 1, 0); }
        @Override public Item lightItem() { return lightLeft > 0 ? lightCarried : null; }
        @Override public BlockPos lightStance(BlockPos target) { return at.offset(3, 1, 3); }
        @Override public Task placeLight(Item item, BlockPos target, BlockPos stance, int budget) {
            require(item == lightCarried, "root places the carried light item");
            require(budget >= 1 && budget <= FarmPlotPolicy.MUTATION_MAX_ATTEMPTS,
                    "light child gets what remains of the one attempt bound");
            lightChildren++; lastLightBudget = budget;
            return new ScriptLight(target, budget);
        }
        @Override public Task child(SugarCaneSetupRecoveryAdapter.MutationKind kind, BlockPos target,
                BlockPos stance, String before, int sequence, java.util.function.BooleanSupplier gate) {
            return new ScriptChild(kind, target, gate);
        }
        @Override public Task acquireBucket() { bucketRequests++; return new ScriptSupply(false); }
        @Override public Task acquireWater(BlockPos stance) { waterRequests++; return new ScriptSupply(true); }
        final class ScriptSupply extends Task {
            final boolean fill;
            boolean done;
            ScriptSupply(boolean fill) { this.fill = fill; }
            void input() {
                if (done) return;
                done = true;
                if (missingSupply) return;
                away = remoteSupplies;
                if (fill) {
                    require(emptyBuckets == 1, "water search starts with an empty bucket");
                    emptyBuckets--; bucket++;
                } else emptyBuckets++;
            }
            @Override protected void onStart() {}
            @Override protected Task onTick() { input(); return null; }
            @Override protected void onStop(Task other) {}
            @Override public boolean isFinished() { return done; }
            @Override protected boolean isEqual(Task other) { return other == this; }
            @Override protected String toDebugString() { return "scripted bucket supply"; }
        }
        @Override public String footprint() {
            StringBuilder facts = new StringBuilder();
            for (BlockPos cell : SugarCaneFarmGeometry.protectedColumns(at, facing))
                facts.append(cell.asLong()).append('=').append(SugarCaneSetupTask.caneStateFingerprint(state(cell))).append(';');
            return SugarCaneSetupRecoveryAdapter.digest(facts.toString());
        }
        @Override public void revoke(String operation) { grantedGeneration = -1; }
        @Override public void quiesce() {}
        private boolean accepted(WaypointMutationResult result) {
            return result != null && result.current() != null && switch (result.status()) {
                case COMMITTED, COMMITTED_INDEX_DEGRADED, NO_CHANGE, NO_CHANGE_INDEX_DEGRADED -> true;
                default -> false;
            };
        }
        private FarmWaypointService.CaneMutationIntent durable(SugarCaneSetupRecoveryAdapter.PendingMutation pending) {
            return new FarmWaypointService.CaneMutationIntent(OPERATION.toString(), bot.toString(), pending.sequence(),
                    pending.kind().name(), new BlockPos(pending.target().x(), pending.target().y(), pending.target().z()),
                    pending.before(), pending.after(), pending.inventoryBefore(),
                    pending.phase() == SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED);
        }
        @Override public SugarCaneSetupTask.MutationCycle.IO mutationIO() {
            return new SugarCaneSetupTask.MutationCycle.IO() {
                @Override public void fault(RecoveryFaultInjector.Hook hook) { task.fire(hook); }
                @Override public boolean persist(SugarCaneSetupRecoveryAdapter.PendingMutation pending) {
                    return accepted(FarmWaypointService.writeCaneIntent(access, record(at), access.mutationGeneration(), durable(pending)));
                }
                @Override public boolean grant(SugarCaneSetupRecoveryAdapter.PendingMutation pending, String before, String after) {
                    var read = FarmWaypointService.readCaneIntent(record(at));
                    if (read.status() != FarmWaypointService.CaneIntentStatus.VALID || !read.intent().equals(durable(pending))) return false;
                    grantedGeneration = access.mutationGeneration(); return true;
                }
                @Override public boolean settle(SugarCaneSetupRecoveryAdapter.PendingMutation pending) {
                    var read = FarmWaypointService.readCaneIntent(record(at));
                    return read.status() == FarmWaypointService.CaneIntentStatus.ABSENT
                            || accepted(FarmWaypointService.settleCaneIntent(access, record(at), access.mutationGeneration(), durable(pending)));
                }
                @Override public String targetDigest(SugarCaneSetupRecoveryAdapter.PendingMutation pending) {
                    return SugarCaneSetupRecoveryAdapter.digest(SugarCaneSetupTask.caneStateFingerprint(state(
                            new BlockPos(pending.target().x(), pending.target().y(), pending.target().z()))));
                }
                @Override public int inventoryCount(SugarCaneSetupRecoveryAdapter.PendingMutation pending) {
                    return switch (pending.kind()) { case CLEAR_CHANNEL -> 0; case PLACE_SOURCE -> bucket; case PLANT_BASE -> cane; };
                }
                @Override public void revoke() { RootScript.this.revoke(OPERATION.toString()); }
            };
        }
        final class ScriptChild extends Task implements FarmMutationReceipt {
            final SugarCaneSetupRecoveryAdapter.MutationKind kind;
            final BlockPos target;
            final java.util.function.BooleanSupplier gate;
            boolean issued, done;
            ScriptChild(SugarCaneSetupRecoveryAdapter.MutationKind kind, BlockPos target, java.util.function.BooleanSupplier gate) {
                this.kind = kind; this.target = target; this.gate = gate;
            }
            void input() {
                if (done || !gate.getAsBoolean()) return;
                require(grantedGeneration == access.mutationGeneration(), "permit refreshed after durable attempt write");
                issued = true;
                switch (kind) {
                    case CLEAR_CHANNEL -> { clearInputs++; events.add("clear"); }
                    case PLACE_SOURCE -> {
                        bucketInputs++; events.add("source");
                        require(!cold || SugarCaneSitePlanner.sourceLightSufficient(RootScript.this, at),
                                "cold source is never poured before it is lit");
                    }
                    case PLANT_BASE -> {
                        require(SugarCaneSitePlanner.waterReady(RootScript.this, at, facing).valid(),
                                "production root never constructs planting input before water");
                        require(!cold || SugarCaneSitePlanner.sourceLightSufficient(RootScript.this, at),
                                "cold site is never planted before its source is lit");
                        plantInputs++; events.add("plant");
                    }
                }
                if (noEffect) return;
                if (split != 2) blocks.put(target, switch (kind) {
                    case CLEAR_CHANNEL -> Blocks.AIR.defaultBlockState();
                    case PLACE_SOURCE -> Blocks.WATER.defaultBlockState();
                    case PLANT_BASE -> Blocks.SUGAR_CANE.defaultBlockState();
                });
                if (split != 1) {
                    if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE) bucket--;
                    if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE) cane--;
                }
                if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE) waterAge = 0;
                done = true;
            }
            @Override protected void onStart() {}
            @Override protected Task onTick() { input(); return null; }
            @Override protected void onStop(Task other) {}
            @Override public boolean isFinished() { return done; }
            @Override public boolean hasIssuedMutation() { return issued; }
            @Override public boolean settlePendingTransition() { return done; }
            @Override public void prepareForTransientDetach() {}
            @Override public boolean isSuccessful() { return done; }
            @Override public FarmTaskReason reason() { return FarmTaskReason.NONE; }
            @Override protected boolean isEqual(Task other) { return other == this; }
            @Override protected String toDebugString() { return "scripted external cane input"; }
        }
        /** Scripted light child: models input sent, no effect, item spent, and late acknowledgment. */
        final class ScriptLight extends Task implements SugarCaneLightSupply.Receipt {
            final BlockPos target;
            final int budget;
            int inputs;
            boolean done, placed;
            ScriptLight(BlockPos target, int budget) { this.target = target; this.budget = budget; }
            void input() {
                if (done || placed || lightHoldInput) return;
                require(PlaceFarmLightTask.aimFor(target, state(target)) != null,
                        "light cell is open air or one snow layer when the input is sent");
                inputs++; lightInputs++; events.add("light");
                if (lightFails) { done = true; return; }
                if (lightNoEffect) {
                    if (lightSpendsItem) lightLeft--;
                    if (inputs >= budget) done = true;
                    return;
                }
                // Vanilla replaces a single snow layer in place, so the torch lands in the cell.
                blocks.put(target, Blocks.TORCH.defaultBlockState());
                torches.put(target, ticks); lightLeft--; placed = true;
                if (!lightHoldAck) done = true;
            }
            @Override public int inputsSent() { return inputs; }
            @Override protected void onStart() {}
            @Override protected Task onTick() { input(); return null; }
            @Override protected void onStop(Task other) {}
            @Override public boolean isFinished() { return done; }
            @Override public boolean hasIssuedMutation() { return inputs > 0; }
            @Override public boolean settlePendingTransition() { return true; }
            @Override public void prepareForTransientDetach() {}
            @Override public boolean isSuccessful() { return done && placed; }
            @Override public FarmTaskReason reason() { return placed ? FarmTaskReason.NONE : FarmTaskReason.LIGHT_NOT_PLACED; }
            @Override protected boolean isEqual(Task other) { return other == this; }
            @Override protected String toDebugString() { return "scripted external light input"; }
        }
        @Override public void assertServerThread() {}
        @Override public WorldObservation observeWorld(BlockPos source) { return new WorldObservation(false, true, true, false); }
        @Override public CellObservation observe(BlockPos pos) {
            require(!away, "never survey remote unloaded terrain");
            BlockState state = state(pos);
            boolean water = state.is(Blocks.WATER), caneBlock = state.is(Blocks.SUGAR_CANE);
            boolean solid = state.is(Blocks.STONE) || state.is(Blocks.DIRT) || state.is(Blocks.GRASS_BLOCK);
            boolean snow = state.is(Blocks.SNOW);
            BlockKind kind = state.isAir() ? BlockKind.AIR : state.is(Blocks.DIRT) ? BlockKind.DIRT
                    : state.is(Blocks.GRASS_BLOCK) ? BlockKind.GRASS_BLOCK
                    : state.is(Blocks.STONE) ? BlockKind.STONE : water ? BlockKind.STANDALONE_WATER
                    : snow ? BlockKind.REPLACEABLE_VEGETATION : BlockKind.OTHER;
            FluidKind fluid = !water ? FluidKind.NONE : state.getFluidState().isSource()
                    ? FluidKind.STANDALONE_WATER_SOURCE : FluidKind.FLOWING_WATER;
            return new CellObservation(true, true, true, kind, fluid, state.isAir() || snow,
                    state.isAir() || caneBlock || snow || state.is(Blocks.TORCH),
                    caneBlock, false, false, false, solid, true, false, !cold, lightAt(pos),
                    FarmSiteWorldView.caneActionFingerprint(state), FarmSiteWorldView.canePlanningToolRequirement(state));
        }
        @Override public void close() throws Exception {
            runtime.close();
            try (var files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void expectScriptedFault(Runnable action, RecoveryFaultInjector.Hook hook) {
        try { action.run(); }
        catch (ScriptedFault expected) {
            require(expected.hook == hook, "fault hook changed at production cycle boundary");
            return;
        }
        throw new AssertionError("scripted fault did not stop the production mutation cycle");
    }
    private static void expectFailureReason(Runnable test, String expectedReason, String message) {
        try { test.run(); }
        catch (IllegalArgumentException expected) {
            require(expectedReason.equals(expected.getMessage()), message + ": wrong rejection: " + expected.getMessage());
            return;
        }
        throw new AssertionError(message);
    }
    private static void expectFailure(Runnable test, String message) {
        try { test.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(message);
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
