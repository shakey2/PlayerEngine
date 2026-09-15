package com.player2.playerengine.gametest.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteSelector;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicRepairPlan;
import com.player2.playerengine.tasks.construction.schematic.SchematicRepairPlanSelfTest;
import com.player2.playerengine.tasks.construction.schematic.SchematicScaffoldFeasibility;
import com.player2.playerengine.tasks.construction.schematic.VanillaPlacementRecipeResolver;
import java.util.List;
import java.util.EnumSet;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Real ServerLevel admission, live obstacle classification, and vanilla clearing regressions. */
public final class SchematicHardeningGameTests implements FabricGameTest {
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void nativeConstructionActions(GameTestHelper helper) {
        SchematicRepairPlanSelfTest.assertNativeConstructionActions(helper.getLevel(),
                helper.makeMockPlayer(net.minecraft.world.level.GameType.SURVIVAL), helper.absolutePos(new BlockPos(4, 2, 4)));
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void packagedStationSelectionComposition(GameTestHelper helper) {
        runPackagedStationSelectionComposition(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void doublePlantMateUpdate(GameTestHelper helper) {
        runDoublePlantMateUpdate(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void attachedSupportUpdate(GameTestHelper helper) {
        runAttachedSupportUpdate(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sharedSupportOutsideAttachmentAllowed(GameTestHelper helper) {
        runSharedSupportOutsideAttachmentAllowed(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void temporaryLadderSupportRejected(GameTestHelper helper) {
        runTemporaryLadderSupportRejected(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 120, required = true)
    public void fallingBlockSchedulesAndSettles(GameTestHelper helper) {
        runFallingBlockSchedulesAndSettles(helper);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void physicsDoesNotVetoAdmission(GameTestHelper helper) {
        runPhysicsDoesNotVetoAdmission(helper);
    }

    static void runPackagedStationSelectionComposition(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        assertUninspectedSelection(level, entry, origin);
        List<BlockState> obstacles = List.of(Blocks.SHORT_GRASS.defaultBlockState(), Blocks.FERN.defaultBlockState(),
                Blocks.DANDELION.defaultBlockState(), Blocks.CHEST.defaultBlockState());
        for (int index = 0; index < obstacles.size(); index++) {
            BlockPos target = requiredAir(entry, origin, index);
            level.setBlockAndUpdate(target, obstacles.get(index));
            assertUninspectedSelection(level, entry, origin);
            clearCurrentObstacle(level, target);
        }
        BlockPos grade = requiredAir(entry, origin, 0);
        BlockPos snow = grade.above();
        level.setBlockAndUpdate(grade, Blocks.GRASS_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(snow, Blocks.SNOW.defaultBlockState());
        assertUninspectedSelection(level, entry, origin);
        clearCurrentObstacle(level, grade);
        require(currentClearPlan(level, snow).finalExact(),
                "native snow collateral must be credited by live reread without another break");
        helper.succeed();
    }

    static void runDoublePlantMateUpdate(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos lower = requiredAir(entry, origin, 0);
        BlockPos upper = lower.above();
        DoublePlantBlock.placeAt(level, Blocks.TALL_GRASS.defaultBlockState(), lower, Block.UPDATE_ALL);
        assertUninspectedSelection(level, entry, origin);
        clearCurrentObstacle(level, lower);
        helper.runAfterDelay(2, () -> {
            require(currentClearPlan(level, upper).finalExact(),
                    "upper tall grass must disappear natively and require no second removal");
            helper.succeed();
        });
    }

    static void runAttachedSupportUpdate(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos support = requiredAir(entry, origin, 0);
        BlockPos target = requiredAir(entry, origin, 1);
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(target, Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST));
        assertUninspectedSelection(level, entry, origin);
        clearCurrentObstacle(level, support);
        helper.runAfterDelay(2, () -> {
            require(currentClearPlan(level, target).finalExact(),
                    "detached ladder must become live air without a neighbor-state veto");
            helper.succeed();
        });
    }

    static void runSharedSupportOutsideAttachmentAllowed(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos support = requiredAir(entry, origin, 5);
        BlockPos outside = support.south();
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(outside, Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.SOUTH));
        require(level.getBlockState(outside).is(Blocks.LADDER), "outside attachment fixture is missing");
        assertUninspectedSelection(level, entry, origin);
        clearCurrentObstacle(level, support);
        helper.runAfterDelay(2, () -> {
            require(level.getBlockState(outside).isAir(),
                    "ordinary outside attachment must follow native support-removal physics");
            helper.succeed();
        });
    }

    static void runTemporaryLadderSupportRejected(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos target = helper.absolutePos(new BlockPos(5, 3, 5));
        BlockState ladder = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        BlockPos support = target.west();
        level.setBlockAndUpdate(support.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(support, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
        SchematicScaffoldFeasibility.Plan plan = SchematicScaffoldFeasibility.plan(
                liveScaffoldSource(level), java.util.Set.of(target), java.util.Set.of(),
                java.util.Set.of(), List.of(new SchematicScaffoldFeasibility.ActionRequest(
                        target, ladder, true)));
        require(plan.status() == SchematicScaffoldFeasibility.Status.REJECTED
                        && !VanillaPlacementRecipeResolver.finalStateSurvivesSupportRemoval(
                        level, target, ladder, support, level::isLoaded),
                "temporary dirt was authorized for a ladder that cannot survive cleanup");
        helper.succeed();
    }

    static void runFallingBlockSchedulesAndSettles(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos ground = helper.absolutePos(new BlockPos(6, 1, 6));
        BlockPos start = ground.above(3);
        level.setBlockAndUpdate(ground, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(start, Blocks.SAND.defaultBlockState());
        helper.runAfterDelay(40, () -> {
            if (!level.getBlockState(ground.above()).is(Blocks.SAND)
                    || level.getBlockState(start).is(Blocks.SAND)) {
                throw new GameTestAssertException("sand did not follow native scheduled falling physics");
            }
            helper.succeed();
        });
    }

    static void runPhysicsDoesNotVetoAdmission(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos target = requiredAir(entry, origin, 0);
        assertAdmissionIgnoresPhysics(level, entry, origin, target, Blocks.WATER.defaultBlockState(), "water");
        assertAdmissionIgnoresPhysics(level, entry, origin, target,
                Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true),
                "waterlogged block");
        assertAdmissionIgnoresPhysics(level, entry, origin, target,
                Blocks.OAK_LEAVES.defaultBlockState()
                        .setValue(LeavesBlock.PERSISTENT, false).setValue(LeavesBlock.DISTANCE, 7),
                "natural leaves");
        assertAdmissionIgnoresPhysics(level, entry, origin, target,
                Blocks.REDSTONE_WIRE.defaultBlockState().setValue(RedStoneWireBlock.POWER, 15),
                "active redstone");
        level.setBlock(target.above(), Blocks.SAND.defaultBlockState(), Block.UPDATE_CLIENTS);
        assertAdmissionIgnoresPhysics(level, entry, origin, target, Blocks.SAND.defaultBlockState(), "falling stack");
        require(level.getBlockState(target.above()).is(Blocks.SAND),
                "admission mutated the upper falling block");
        helper.succeed();
    }

    private static void assertAdmissionIgnoresPhysics(
            ServerLevel level,
            SchematicCatalogEntry entry,
            BlockPos origin,
            BlockPos target,
            BlockState unsafe,
            String label) {
        level.setBlock(target, unsafe, Block.UPDATE_CLIENTS);
        BlockState before = level.getBlockState(target);
        assertUninspectedSelection(level, entry, origin);
        require(level.getBlockState(target).equals(before), label + " admission mutated the site");
        level.setBlock(target, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
    }

    private static void assertUninspectedSelection(
            ServerLevel level, SchematicCatalogEntry entry, BlockPos origin) {
        var selection = SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(selection.selected() && selection.origin().equals(origin)
                        && selection.rotationToken().equals("NORTH") && selection.candidatesInspected() == 0
                        && selection.prestateClearPlan().isEmpty() && selection.scaffoldPlan().actionPlans().isEmpty(),
                "new build must retain the AI site without observing or approving its terrain");
    }

    private static SchematicRepairPlan currentClearPlan(ServerLevel level, BlockPos target) {
        return SchematicRepairPlan.scan(List.of(new SchematicRepairPlan.DesiredUnit(
                "clear", target, Blocks.AIR.defaultBlockState(), "minecraft:air", true, false)), position ->
                new SchematicRepairPlan.Observation(level.getBlockState(position), level.isLoaded(position),
                        false, false, true), 0, 0, true);
    }

    private static void clearCurrentObstacle(ServerLevel level, BlockPos target) {
        require(currentClearPlan(level, target).units().get(0).classification()
                        == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE,
                "live obstacle did not enter the production clearing plan");
        require(level.destroyBlock(target, false), "native block removal did not perform the requested action");
        require(currentClearPlan(level, target).finalExact(),
                "cleared target did not settle as live air");
    }

    private static SchematicCatalogEntry packagedEntry() {
        try {
            return SchematicCatalogSelfTest.loadPackagedForMatchTest().entries().get(0);
        } catch (Exception failure) {
            throw new GameTestAssertException("packaged schematic catalog could not be loaded");
        }
    }

    private static BlockPos requiredAir(
            SchematicCatalogEntry entry, BlockPos origin, int index) {
        SchematicBlueprint.Point point = entry.requiredAirCells().get(index);
        return origin.offset(SchematicBuildTask.rotate(
                new BlockPos(point.x(), point.y(), point.z()), "NORTH"));
    }

    private static void prepareFlatGrass(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ensureSelectorContext(level);
        for (int x = 1; x <= 7; x++) {
            for (int z = 1; z <= 7; z++) {
                level.setBlockAndUpdate(
                        helper.absolutePos(new BlockPos(x, 1, z)), Blocks.GRASS_BLOCK.defaultBlockState());
            }
        }
    }

    private static synchronized void ensureSelectorContext(ServerLevel level) {
        // Fabric's dedicated GameTest bootstrap does not guarantee Architectury's ordinary
        // SERVER_STARTING callback. Install the production protection authority explicitly so
        // these live selector tests exercise the real protection adapter instead of degrading to
        // CONTEXT_UNAVAILABLE before any world-physics proof runs.
        if (PlayerPlacedBlockStore.get() == null) {
            PlayerPlacedBlockStore.loadForServer(level.getServer());
        }
    }

    private static SchematicScaffoldFeasibility.ObservationSource liveScaffoldSource(
            ServerLevel level) {
        return new SchematicScaffoldFeasibility.ObservationSource() {
            @Override
            public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                BlockState state = level.getBlockState(position);
                EnumSet<Direction> sturdy = EnumSet.noneOf(Direction.class);
                for (Direction face : Direction.values()) {
                    if (state.isFaceSturdy(level, position, face)) sturdy.add(face);
                }
                return new SchematicBuildSiteSelector.CellObservation(
                        level.isLoaded(position), level.isInWorldBounds(position),
                        level.getWorldBorder().isWithinBounds(position), state,
                        level.getBlockEntity(position), false, sturdy.contains(Direction.UP),
                        sturdy, state.getDestroySpeed(level, position));
            }

            @Override
            public boolean finalStateSurvivesSupportRemoval(
                    BlockPos dependent, BlockState desired, BlockPos support) {
                return VanillaPlacementRecipeResolver.finalStateSurvivesSupportRemoval(
                        level, dependent, desired, support, level::isLoaded);
            }
        };
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new GameTestAssertException(message);
    }
}
