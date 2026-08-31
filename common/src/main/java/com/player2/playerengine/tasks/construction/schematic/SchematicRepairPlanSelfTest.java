package com.player2.playerengine.tasks.construction.schematic;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BellAttachType;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Pure classification/order checks for the live repair-plan contract. */
public final class SchematicRepairPlanSelfTest {
    private SchematicRepairPlanSelfTest() {}

    public static void runAll() {
        productionUnitIdsAreBoundedCanonicalTokens();
        classificationsAreFailClosed();
        terminalReasonUsesTerminalClassification();
        actionOrderIsBottomUpAndStable();
        neighborDerivedPredecessorsAreBounded();
    }

    private static void terminalReasonUsesTerminalClassification() {
        BlockPos missingPos = new BlockPos(0, 64, 0);
        BlockPos foreignPos = new BlockPos(1, 64, 0);
        BlockPos unsafePos = new BlockPos(2, 64, 0);
        SchematicRepairPlan.DesiredUnit missing = new SchematicRepairPlan.DesiredUnit(
                "missing", missingPos, Blocks.STONE.defaultBlockState(),
                "minecraft:stone", false, false);
        SchematicRepairPlan.DesiredUnit foreign = new SchematicRepairPlan.DesiredUnit(
                "foreign", foreignPos, Blocks.STONE.defaultBlockState(),
                "minecraft:stone", false, false);
        SchematicRepairPlan.DesiredUnit unsafe = new SchematicRepairPlan.DesiredUnit(
                "unsafe", unsafePos, Blocks.AIR.defaultBlockState(),
                "minecraft:air", true, false);
        SchematicRepairPlan plan = SchematicRepairPlan.scan(
                List.of(missing, foreign, unsafe),
                position -> {
                    if (position.equals(missingPos)) {
                        return new SchematicRepairPlan.Observation(
                                Blocks.AIR.defaultBlockState(), true, false, false, true);
                    }
                    if (position.equals(foreignPos)) {
                        return new SchematicRepairPlan.Observation(
                                Blocks.DIRT.defaultBlockState(), true, false, false, true);
                    }
                    return new SchematicRepairPlan.Observation(
                            Blocks.DIRT.defaultBlockState(), true, true, false, true);
                },
                0, 0);
        require(plan.units().get(0).classification()
                        == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "mixed-plan fixture must preserve missing-first ordering");
        require("foreign_conflict".equals(SchematicBuildTask.firstReasonForClassification(
                        plan, SchematicRepairPlan.Classification.FOREIGN_CONFLICT)),
                "foreign terminal reason was masked by an earlier missing unit");
        require("unsafe".equals(SchematicBuildTask.firstReasonForClassification(
                        plan, SchematicRepairPlan.Classification.UNSAFE)),
                "unsafe terminal reason was masked by an earlier missing unit");
        require("internal_contract_failure".equals(SchematicBuildTask.firstReasonForClassification(plan, null)),
                "unknown terminal classification did not use the controlled fallback");
    }

    private static void productionUnitIdsAreBoundedCanonicalTokens() {
        BlockPos target = new BlockPos(-12, 70, 345);
        String planned = SchematicBuildTask.repairUnitId("minecraft:oak_planks", target);
        String requiredAir = SchematicBuildTask.repairUnitId("required_air", target);
        String actionClearance = SchematicBuildTask.repairUnitId("action_clearance", target);
        require(planned.equals("minecraft:oak_planks/-12:70:345"),
                "planned-cell identity lost its recipe or canonical absolute coordinate");
        require(requiredAir.equals("required_air/-12:70:345")
                        && actionClearance.equals("action_clearance/-12:70:345"),
                "repair-only unit identities did not use canonical absolute coordinates");
        require(!planned.equals(SchematicBuildTask.repairUnitId(
                        "minecraft:oak_planks", target.east()))
                        && !planned.equals(SchematicBuildTask.repairUnitId(
                        "minecraft:spruce_planks", target)),
                "planned-cell identity no longer distinguishes recipe plus coordinate");

        String longIdentity = "r".repeat(128);
        String bounded = SchematicBuildTask.repairUnitId(longIdentity, target);
        require(bounded.length() <= 128 && bounded.endsWith("/-12:70:345")
                        && bounded.equals(SchematicBuildTask.repairUnitId(longIdentity, target)),
                "long production identity was not deterministically bounded around its coordinate");

        new SchematicRepairPlan.DesiredUnit(planned, target,
                Blocks.OAK_PLANKS.defaultBlockState(), "minecraft:oak_planks", false, false);
        new SchematicRepairPlan.DesiredUnit(requiredAir, target,
                Blocks.AIR.defaultBlockState(), "minecraft:air", true, false);
        new SchematicRepairPlan.DesiredUnit(actionClearance, target,
                Blocks.AIR.defaultBlockState(), "minecraft:air", false, true);
        new SchematicRepairPlan.DesiredUnit(bounded, target,
                Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        requireRejected(() -> new SchematicRepairPlan.DesiredUnit(
                        "minecraft:oak_planks@-12:70:345", target,
                        Blocks.OAK_PLANKS.defaultBlockState(), "minecraft:oak_planks", false, false),
                "repair-plan token contract accepted the legacy at-sign producer");
        requireRejected(() -> new SchematicRepairPlan.DesiredUnit(
                        "required_air@" + target, target,
                        Blocks.AIR.defaultBlockState(), "minecraft:air", true, false),
                "repair-plan token contract accepted BlockPos.toString punctuation");
    }

    private static void classificationsAreFailClosed() {
        BlockPos exactPos = new BlockPos(0, 0, 0);
        BlockPos missingPos = new BlockPos(1, 0, 0);
        BlockPos ownedPos = new BlockPos(2, 0, 0);
        BlockPos foreignPos = new BlockPos(3, 0, 0);
        BlockPos airPos = new BlockPos(4, 0, 0);
        SchematicRepairPlan.DesiredUnit stone = new SchematicRepairPlan.DesiredUnit(
                "stone", exactPos, Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(stone, new SchematicRepairPlan.Observation(
                Blocks.STONE.defaultBlockState(), true, false, false, true))
                == SchematicRepairPlan.Classification.EXACT, "exact cell was not credited");
        SchematicRepairPlan.DesiredUnit missing = new SchematicRepairPlan.DesiredUnit(
                "missing", missingPos, Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(missing, new SchematicRepairPlan.Observation(
                Blocks.AIR.defaultBlockState(), true, false, false, true))
                == SchematicRepairPlan.Classification.REPAIRABLE_MISSING, "air cell was not payable");
        SchematicRepairPlan.DesiredUnit owned = new SchematicRepairPlan.DesiredUnit(
                "owned", ownedPos, Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(owned, new SchematicRepairPlan.Observation(
                Blocks.DIRT.defaultBlockState(), true, true, false, true))
                == SchematicRepairPlan.Classification.REPAIRABLE_OWNED_DRIFT, "owned drift was not attributed");
        SchematicRepairPlan.DesiredUnit foreign = new SchematicRepairPlan.DesiredUnit(
                "foreign", foreignPos, Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(foreign, new SchematicRepairPlan.Observation(
                Blocks.DIRT.defaultBlockState(), true, false, false, true))
                == SchematicRepairPlan.Classification.FOREIGN_CONFLICT, "foreign replacement was not denied");
        SchematicRepairPlan.DesiredUnit requiredAir = new SchematicRepairPlan.DesiredUnit(
                "air", airPos, Blocks.AIR.defaultBlockState(), "minecraft:air", true, false);
        require(SchematicRepairPlan.classify(requiredAir, new SchematicRepairPlan.Observation(
                Blocks.DIRT.defaultBlockState(), true, true, false, true))
                == SchematicRepairPlan.Classification.UNSAFE, "required air was treated as clearable");
        require(SchematicRepairPlan.classify(stone, SchematicRepairPlan.Observation.unloaded())
                == SchematicRepairPlan.Classification.UNLOADED, "unloaded state was not bounded");
    }

    private static void actionOrderIsBottomUpAndStable() {
        List<SchematicRepairPlan.DesiredUnit> cells = List.of(
                new SchematicRepairPlan.DesiredUnit("z-high", new BlockPos(1, 3, 0), Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false),
                new SchematicRepairPlan.DesiredUnit("a-low", new BlockPos(0, 1, 0), Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false),
                new SchematicRepairPlan.DesiredUnit("b-low", new BlockPos(1, 1, 0), Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false));
        SchematicRepairPlan plan = SchematicRepairPlan.scan(cells, ignored -> new SchematicRepairPlan.Observation(
                Blocks.AIR.defaultBlockState(), true, false, false, true), 0, 0);
        require(plan.actionableUnits().stream().map(SchematicRepairPlan.Unit::unitId).toList()
                .equals(List.of("a-low", "b-low", "z-high")), "repair actions are not bottom-up/stable");
    }

    private static void neighborDerivedPredecessorsAreBounded() {
        var fenceFinal = Blocks.OAK_FENCE.defaultBlockState().setValue(FenceBlock.NORTH, true);
        require(VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                fenceFinal, Blocks.OAK_FENCE.defaultBlockState()),
                "a fence may begin with no neighbor connection");
        require(!VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                Blocks.OAK_FENCE.defaultBlockState(), fenceFinal),
                "an unexpected fence connection was accepted");

        var wallFinal = Blocks.COBBLESTONE_WALL.defaultBlockState()
                .setValue(WallBlock.NORTH_WALL, WallSide.TALL);
        var wallPredecessor = Blocks.COBBLESTONE_WALL.defaultBlockState()
                .setValue(WallBlock.NORTH_WALL, WallSide.NONE);
        require(VanillaPlacementRecipeResolver.neighborDerivedPredecessor(wallFinal, wallPredecessor),
                "a wall may begin without its neighbor side");
        require(!VanillaPlacementRecipeResolver.neighborDerivedPredecessor(wallPredecessor, wallFinal),
                "an unexpected stronger wall side was accepted");
        VanillaPlacementRecipeResolver.SupportHint wallHint =
                VanillaPlacementRecipeResolver.supportHints(new BlockPos(8, 64, 8), wallFinal).get(0);
        require(wallHint.clickedPos().equals(new BlockPos(8, 63, 8))
                        && wallHint.face() == Direction.UP,
                "wall support did not prioritize its below host");

        var stairFinal = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT);
        require(VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                stairFinal, Blocks.OAK_STAIRS.defaultBlockState()),
                "a stair may begin straight before neighbor recomputation");
        var stairOuter = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.SHAPE, StairsShape.OUTER_LEFT);
        require(!VanillaPlacementRecipeResolver.stairPredecessorWithOwnedDependency(
                        stairFinal, stairOuter, Blocks.OAK_STAIRS.defaultBlockState(), false),
                "a foreign stair dependency was accepted as predecessor authority");
        require(VanillaPlacementRecipeResolver.stairPredecessorWithOwnedDependency(
                        stairFinal, stairOuter, Blocks.OAK_STAIRS.defaultBlockState(), true),
                "an owned stair dependency did not permit reviewed shape recomputation");

        BlockPos supportHost = new BlockPos(20, 64, 20);
        var ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.EAST);
        VanillaPlacementRecipeResolver.SupportHint ladderHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, ladder).get(0);
        require(ladderHint.clickedPos().equals(supportHost.west())
                        && ladderHint.face() == Direction.EAST,
                "ladder support did not follow its state-derived facing");
        var hook = Blocks.TRIPWIRE_HOOK.defaultBlockState()
                .setValue(TripWireHookBlock.FACING, Direction.SOUTH);
        VanillaPlacementRecipeResolver.SupportHint hookHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, hook).get(0);
        require(hookHint.clickedPos().equals(supportHost.north())
                        && hookHint.face() == Direction.SOUTH,
                "tripwire-hook support did not follow its state-derived facing");
        var button = Blocks.STONE_BUTTON.defaultBlockState()
                .setValue(FaceAttachedHorizontalDirectionalBlock.FACE, AttachFace.WALL)
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST);
        VanillaPlacementRecipeResolver.SupportHint buttonHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, button).get(0);
        require(buttonHint.clickedPos().equals(supportHost.east())
                        && buttonHint.face() == Direction.WEST,
                "wall-attached support did not follow its state-derived facing");
        var bell = Blocks.BELL.defaultBlockState()
                .setValue(BellBlock.ATTACHMENT, BellAttachType.CEILING);
        VanillaPlacementRecipeResolver.SupportHint bellHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, bell).get(0);
        require(bellHint.clickedPos().equals(supportHost.above())
                        && bellHint.face() == Direction.DOWN,
                "bell ceiling support did not follow its attachment state");
        var endRod = Blocks.END_ROD.defaultBlockState()
                .setValue(BlockStateProperties.FACING, Direction.UP);
        VanillaPlacementRecipeResolver.SupportHint endRodHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, endRod).get(0);
        require(endRodHint.clickedPos().equals(supportHost.below())
                        && endRodHint.face() == Direction.UP,
                "end-rod support did not follow its vertical facing");
        var dripstone = Blocks.POINTED_DRIPSTONE.defaultBlockState()
                .setValue(net.minecraft.world.level.block.PointedDripstoneBlock.TIP_DIRECTION,
                        Direction.DOWN);
        VanillaPlacementRecipeResolver.SupportHint dripstoneHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, dripstone).get(0);
        require(dripstoneHint.clickedPos().equals(supportHost.above())
                        && dripstoneHint.face() == Direction.DOWN,
                "pointed-dripstone support did not follow its tip direction");
        var lichen = Blocks.GLOW_LICHEN.defaultBlockState().setValue(
                net.minecraft.world.level.block.MultifaceBlock.getFaceProperty(Direction.NORTH), true);
        VanillaPlacementRecipeResolver.SupportHint lichenHint =
                VanillaPlacementRecipeResolver.supportHints(supportHost, lichen).get(0);
        require(lichenHint.clickedPos().equals(supportHost.north())
                        && lichenHint.face() == Direction.NORTH,
                "multiface support did not follow its selected face");
        var multiLichen = lichen.setValue(
                net.minecraft.world.level.block.MultifaceBlock.getFaceProperty(Direction.EAST), true);
        require(VanillaPlacementRecipeResolver.supportHints(supportHost, multiLichen).isEmpty(),
                "multi-face lichen was not denied without one-action-per-face accounting");
        require(VanillaPlacementRecipeResolver.isUnboundedLivePropagation(hook),
                "tripwire-hook propagation was not classified as unbounded");

        BlockPos host = new BlockPos(10, 64, 10);
        var door = Blocks.OAK_DOOR.defaultBlockState();
        require(VanillaPlacementRecipeResolver.requiresSecondaryFootprint(door)
                        && VanillaPlacementRecipeResolver.footprint(host, door).contains(host.above()),
                "a door lower host must own its upper footprint");
        require(VanillaPlacementRecipeResolver.isSecondaryState(
                        door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)),
                "a door upper row must be grouped with its host");
        var bed = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART, BedPart.FOOT);
        require(VanillaPlacementRecipeResolver.requiresSecondaryFootprint(bed)
                        && VanillaPlacementRecipeResolver.footprint(host, bed).size() == 2,
                "a bed foot host must own exactly one head footprint");
        require(SchematicBuildTask.logicalLeaseMutationCells(host, door).contains(host.above()),
                "door upper was omitted from the frozen declared lease");
        require(SchematicBuildTask.logicalLeaseMutationCells(host, bed).contains(
                        VanillaPlacementRecipeResolver.secondaryPosition(host, bed)),
                "bed head was omitted from the frozen declared lease");
        var plant = Blocks.PITCHER_PLANT.defaultBlockState();
        require(SchematicBuildTask.logicalLeaseMutationCells(host, plant).contains(host.above()),
                "tall plant upper was omitted from the frozen declared lease");
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        require(SchematicBuildTask.logicalLeaseMutationCells(host, chest).contains(
                        host.relative(ChestBlock.getConnectedDirection(chest))),
                "chest mate was omitted from the frozen declared lease");
        require(SchematicBuildTask.logicalLeaseMutationCells(host, fenceFinal)
                        .contains(host.north()),
                "neighbor-derived fence cell was omitted from the frozen declared lease");
        require(SchematicBuildTask.logicalLeaseMutationCells(host,
                        Blocks.COBBLESTONE_WALL.defaultBlockState()).contains(host.below()),
                "wall support top-update cell was omitted from the frozen declared lease");
        require(VanillaPlacementRecipeResolver.previewReadHalo(host, fenceFinal, host.below())
                        .contains(host.above())
                        && VanillaPlacementRecipeResolver.previewReadHalo(host, fenceFinal, host.below())
                        .contains(host.north()),
                "placement halo omitted a direct notification neighbor");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void requireRejected(Runnable operation, String message) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }
}
