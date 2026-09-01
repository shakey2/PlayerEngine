package com.player2.playerengine.gametest.schematic;

import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.SchematicCatalogSelfTest;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildSiteSelector;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicPrestateClearPlan;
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

/** Real ServerLevel physics oracles for the reviewed schematic removal adapters. */
public final class SchematicHardeningGameTests implements FabricGameTest {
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
    public void sharedSupportOutsideAttachmentRejected(GameTestHelper helper) {
        runSharedSupportOutsideAttachmentRejected(helper);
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
    public void unsafePhysicsRejectWithoutMutation(GameTestHelper helper) {
        runUnsafePhysicsRejectWithoutMutation(helper);
    }

    static void runPackagedStationSelectionComposition(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);

        SchematicBuildSiteSelector.Selection flat =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(flat.selected(), "packaged station did not select over live flat grass");

        BlockPos grass = requiredAir(entry, origin, 0);
        BlockPos fern = requiredAir(entry, origin, 1);
        BlockPos flower = requiredAir(entry, origin, 2);
        level.setBlockAndUpdate(grass, Blocks.SHORT_GRASS.defaultBlockState());
        level.setBlockAndUpdate(fern, Blocks.FERN.defaultBlockState());
        level.setBlockAndUpdate(flower, Blocks.DANDELION.defaultBlockState());
        SchematicBuildSiteSelector.Selection vegetation =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(vegetation.selected()
                        && vegetation.prestateClearPlan().positions()
                        .containsAll(List.of(grass, fern, flower)),
                "live vegetation did not become exact frozen clear work");

        for (BlockPos position : List.of(grass, fern, flower)) {
            level.setBlockAndUpdate(position, Blocks.AIR.defaultBlockState());
        }
        BlockPos grade = requiredAir(entry, origin, 0);
        BlockPos gradeTop = requiredAir(entry, origin, 6);
        level.setBlockAndUpdate(grade, Blocks.GRASS_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(gradeTop, Blocks.SNOW.defaultBlockState());
        SchematicBuildSiteSelector.Selection graded =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        SchematicPrestateClearPlan.RemovalClosure gradeClosure = graded.selected()
                ? graded.prestateClearPlan().closures().stream().filter(closure ->
                        closure.family() == SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT
                                && closure.orderedMembers().get(0).position().equals(gradeTop)
                                && closure.orderedMembers().get(1).position().equals(grade))
                .findFirst().orElse(null) : null;
        require(gradeClosure != null,
                "live one-block grade did not freeze plant/snow-before-support removal");
        VanillaPlacementRecipeResolver.RemovalClosurePrestateProof gradeProof =
                VanillaPlacementRecipeResolver.removalClosurePrestateProof(
                        level, gradeClosure, level::isLoaded);
        require(gradeProof != null && level.destroyBlock(gradeTop, false)
                        && level.getBlockState(grade).equals(
                        gradeProof.statesAtPrefix(1).get(1))
                        && VanillaPlacementRecipeResolver
                        .removalTaskAfterEffectNeighborStatesUnchanged(
                                level, gradeTop,
                                gradeClosure.orderedMembers().get(0).expectedState(),
                                gradeClosure, 0, level::isLoaded)
                        && VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                                level, grade, gradeProof.statesAtPrefix(1).get(1),
                                gradeClosure, 1, level::isLoaded),
                "native snow removal did not preserve the exact owned grass execution state");
        helper.succeed();
    }

    static void runDoublePlantMateUpdate(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos lower = requiredAir(entry, origin, 0);
        BlockPos upper = lower.above();
        DoublePlantBlock.placeAt(level, Blocks.SUNFLOWER.defaultBlockState(), lower, Block.UPDATE_ALL);
        BlockState upperState = level.getBlockState(upper);
        List<VanillaPlacementRecipeResolver.RemovalDependencyHint> hints =
                VanillaPlacementRecipeResolver.removalDependencyHints(upper, upperState);
        List<VanillaPlacementRecipeResolver.RemovalDependencyHint> expected = List.of(
                new VanillaPlacementRecipeResolver.RemovalDependencyHint(
                        upper, lower, SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT));
        if (!hints.equals(expected)) {
            throw new GameTestAssertException("double-plant resolver edge was not upper-before-lower");
        }
        SchematicBuildSiteSelector.Selection selection =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        SchematicPrestateClearPlan.RemovalClosure closure = selection.prestateClearPlan().closures()
                .stream().filter(candidate -> candidate.family()
                        == SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT)
                .findFirst().orElse(null);
        require(selection.selected() && closure != null
                        && closure.orderedMembers().get(0).position().equals(upper)
                        && closure.orderedMembers().get(1).position().equals(lower),
                "live selector did not freeze the complete double-plant closure");
        level.destroyBlock(lower, false);
        helper.runAfterDelay(2, () -> {
            if (level.getBlockState(upper).is(Blocks.SUNFLOWER)) {
                throw new GameTestAssertException("upper double-plant member survived lower removal");
            }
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
        BlockState ladder = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(target, ladder);
        List<VanillaPlacementRecipeResolver.RemovalDependencyHint> hints =
                VanillaPlacementRecipeResolver.removalDependencyHints(target, ladder);
        List<VanillaPlacementRecipeResolver.RemovalDependencyHint> expected = List.of(
                new VanillaPlacementRecipeResolver.RemovalDependencyHint(
                        target, support,
                        SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT));
        if (!hints.equals(expected)) {
            throw new GameTestAssertException("attached-support resolver edge was not dependent-before-support");
        }
        SchematicBuildSiteSelector.Selection selection =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(selection.selected()
                        && selection.prestateClearPlan().closures().stream().anyMatch(closure ->
                        closure.family() == SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT
                                && closure.orderedMembers().get(0).position().equals(target)
                                && closure.orderedMembers().get(1).position().equals(support)),
                "live selector did not freeze attachment-before-support removal");
        level.destroyBlock(support, false);
        helper.runAfterDelay(2, () -> {
            if (level.getBlockState(target).is(Blocks.LADDER)) {
                throw new GameTestAssertException("ladder survived removal of its support");
            }
            helper.succeed();
        });
    }

    static void runSharedSupportOutsideAttachmentRejected(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos support = requiredAir(entry, origin, 5);
        BlockPos authorized = origin.offset(
                SchematicBuildTask.rotate(new BlockPos(1, 0, 1), "NORTH"));
        BlockPos outside = support.south();
        BlockState supportState = Blocks.STONE.defaultBlockState();
        BlockState authorizedState = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.EAST);
        BlockState outsideState = Blocks.LADDER.defaultBlockState()
                .setValue(LadderBlock.FACING, Direction.SOUTH);

        level.setBlockAndUpdate(support, supportState);
        level.setBlockAndUpdate(authorized, authorizedState);
        level.setBlockAndUpdate(outside, outsideState);
        BlockState supportBefore = level.getBlockState(support);
        BlockState authorizedBefore = level.getBlockState(authorized);
        BlockState outsideBefore = level.getBlockState(outside);
        int blockTicksBefore = level.getBlockTicks().count();
        int fluidTicksBefore = level.getFluidTicks().count();

        SchematicBuildSiteSelector.Selection selection =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(selection.status() == SchematicBuildSiteSelector.Status.NO_SAFE_SITE
                        && (selection.dominantRejectionCategory()
                        == SchematicBuildSiteSelector.RejectionReason.NEIGHBOR_STATE_MUTATION
                        || selection.dominantRejectionCategory()
                        == SchematicBuildSiteSelector.RejectionReason.REMOVAL_CLOSURE_UNSAFE),
                "outside shared-support attachment was not rejected before admission");
        require(level.getBlockState(support).equals(supportBefore)
                        && level.getBlockState(authorized).equals(authorizedBefore)
                        && level.getBlockState(outside).equals(outsideBefore),
                "rejected shared-support closure mutated a live block");
        require(level.getBlockTicks().count() == blockTicksBefore
                        && level.getFluidTicks().count() == fluidTicksBefore,
                "rejected shared-support closure changed scheduled ticks");
        helper.succeed();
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

    static void runUnsafePhysicsRejectWithoutMutation(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(4, 2, 4));
        SchematicCatalogEntry entry = packagedEntry();
        prepareFlatGrass(helper);
        BlockPos target = requiredAir(entry, origin, 0);
        assertTypedReject(level, entry, origin, target, Blocks.WATER.defaultBlockState(), "water");
        assertTypedReject(level, entry, origin, target,
                Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true),
                "waterlogged block");
        assertTypedReject(level, entry, origin, target,
                Blocks.OAK_LEAVES.defaultBlockState()
                        .setValue(LeavesBlock.PERSISTENT, false).setValue(LeavesBlock.DISTANCE, 7),
                "natural leaves");
        assertTypedReject(level, entry, origin, target,
                Blocks.REDSTONE_WIRE.defaultBlockState().setValue(RedStoneWireBlock.POWER, 15),
                "active redstone");
        level.setBlock(target.above(), Blocks.SAND.defaultBlockState(), Block.UPDATE_CLIENTS);
        assertTypedReject(level, entry, origin, target, Blocks.SAND.defaultBlockState(), "falling stack");
        require(level.getBlockState(target.above()).is(Blocks.SAND),
                "falling-stack rejection mutated the upper block");
        helper.succeed();
    }

    private static void assertTypedReject(
            ServerLevel level,
            SchematicCatalogEntry entry,
            BlockPos origin,
            BlockPos target,
            BlockState unsafe,
            String label) {
        level.setBlock(target, unsafe, Block.UPDATE_CLIENTS);
        BlockState before = level.getBlockState(target);
        SchematicBuildSiteSelector.Selection selection =
                SchematicBuildSiteSelector.inspectBuildCandidate(level, entry, origin, "NORTH");
        require(selection.status() == SchematicBuildSiteSelector.Status.NO_SAFE_SITE
                        && selection.dominantRejectionCategory() != null,
                label + " did not produce a typed selector rejection");
        require(level.getBlockState(target).equals(before), label + " rejection mutated the site");
        level.setBlock(target, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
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
