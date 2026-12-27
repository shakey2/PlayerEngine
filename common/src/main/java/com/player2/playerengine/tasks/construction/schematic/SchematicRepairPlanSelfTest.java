package com.player2.playerengine.tasks.construction.schematic;

import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import com.player2.playerengine.automaton.api.utils.IEntityContext;
import com.player2.playerengine.automaton.api.utils.IInteractionController;
import com.player2.playerengine.trackers.SimpleChunkTracker;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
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
        newConstructionClearsObstaclesAndRereadsCollateral();
        nativeRemovalAndTypedProgressKeepExactEffects();
    }

    private static void nativeRemovalAndTypedProgressKeepExactEffects() {
        var waterlogged = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        var water = Blocks.WATER.defaultBlockState();
        require(BreakSchematicBlockTask.removalAfterState(waterlogged, true).equals(water)
                        && BreakSchematicBlockTask.removalAfterState(Blocks.STONE.defaultBlockState(), true).isAir(),
                "new-build removal receipts must use vanilla fluid replacement");
        require(BreakSchematicBlockTask.removalAfterState(water, true).equals(water),
                "pure-fluid replacement is a no-effect transition and must never earn a break receipt");
        BlockPos target = new BlockPos(4, 64, 4);
        var potted = new SchematicRepairPlan.DesiredUnit("potted", target,
                Blocks.POTTED_DANDELION.defaultBlockState(), "potted", false, false);
        require(SchematicRepairPlan.classifyConstruction(potted, new SchematicRepairPlan.Observation(
                        Blocks.FLOWER_POT.defaultBlockState(), true, false, false, true))
                        == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "an existing empty pot must remain the exact insertion host without invented ownership");
        var stone = new SchematicRepairPlan.DesiredUnit("stone", target,
                Blocks.STONE.defaultBlockState(), "stone", false, false);
        require(SchematicRepairPlan.classifyConstruction(stone, new SchematicRepairPlan.Observation(
                        water, true, false, false, true)) == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "native replaceable fluid must reach placement instead of a water-to-water break");
        var left = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = VanillaPlacementRecipeResolver.pairedState(left);
        var single = left.setValue(ChestBlock.TYPE, ChestType.SINGLE);
        BlockPos mate = target.relative(ChestBlock.getConnectedDirection(left));
        try {
            Object next = method(VanillaPlacementRecipeResolver.class, "constructionNextState",
                    net.minecraft.world.level.Level.class, BlockPos.class, BlockState.class, BlockState.class)
                    .invoke(null, null, target, single, Blocks.AIR.defaultBlockState());
            require(java.util.Optional.of(single).equals(next),
                    "a final SINGLE goal must select its own concrete action without paired-cell reads");
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError("production single-chest action regression seam failed", unavailable);
        }
        require(VanillaPlacementRecipeResolver.nextActionState(left, Blocks.AIR.defaultBlockState(),
                        Blocks.AIR.defaultBlockState()).orElseThrow().equals(single)
                        && VanillaPlacementRecipeResolver.nextActionState(right, Blocks.AIR.defaultBlockState(),
                        single).orElseThrow().equals(right),
                "paired chest progression must use live mate state for both attempts");
        var firstWrites = VanillaPlacementRecipeResolver.constructionResultStates(target, single);
        var secondWrites = VanillaPlacementRecipeResolver.constructionResultStates(mate, right);
        require(firstWrites.equals(java.util.Map.of(target, single))
                        && secondWrites.equals(java.util.Map.of(target, left, mate, right)),
                "receipt projections must distinguish the first SINGLE attempt from the pair-completing attempt");
        var resumed = chestPlan(target, left, mate, right, single, Blocks.AIR.defaultBlockState());
        require(rootNextUnit(resumed).target().equals(mate),
                "the production dispatcher must defer an occupied SINGLE even when classified as missing final state");
    }

    /** Called by both registered loader GameTests with a native survival mock player. */
    public static void assertNativeConstructionActions(
            net.minecraft.server.level.ServerLevel level,
            net.minecraft.world.entity.player.Player player, BlockPos target) {
        var resolver = new VanillaPlacementRecipeResolver();
        var slab = Blocks.STONE_SLAB.defaultBlockState();
        level.setBlockAndUpdate(target.below(), slab);
        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
        player.setPos(target.getX() + 0.5D, target.getY(), target.getZ() - 3.0D);
        var slabPlan = resolver.constructionPlan(level, player, target, slab,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        var slabView = resolver.constructionExecutionView(level, target, slabPlan, slab,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        var slabHit = new net.minecraft.world.phys.BlockHitResult(slabPlan.hitLocation(),
                slabPlan.face(), slabPlan.clickedPos(), false);
        require(VanillaPlacementRecipeResolver.constructionAddressMatches(level, player,
                        slabView.nextInput(), slabHit, target),
                "contextual slab replacement must address the requested root, not its lower support");
        performNativePlacement(player, slabPlan, slabView.nextInput());
        require(level.getBlockState(target).equals(slab) && level.getBlockState(target.below()).equals(slab),
                "native fallback merged the support slab or missed the exact target");

        level.setBlockAndUpdate(target.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
        var singleGoal = Blocks.CHEST.defaultBlockState();
        var singlePlan = resolver.constructionPlan(level, player, target, singleGoal,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        var singleView = resolver.constructionExecutionView(level, target, singlePlan, singleGoal,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        require(singleView.expectedAfter().equals(singleGoal) && singleView.nextInput().is(Items.CHEST)
                        && singleView.nextInput().getCount() == 1 && singleView.remainingInputUnits() == 1,
                "a final SINGLE goal must produce its exact one-chest placement action");
        performNativePlacement(player, singlePlan, singleView.nextInput());
        require(level.getBlockState(target).equals(singleGoal),
                "the final SINGLE action must place one unpaired chest at its requested target");
        level.setBlockAndUpdate(target, Blocks.FLOWER_POT.defaultBlockState());
        var potted = Blocks.POTTED_DANDELION.defaultBlockState();
        var potPlan = resolver.constructionPlan(level, player, target, potted,
                Blocks.FLOWER_POT.defaultBlockState()).orElseThrow();
        var potView = resolver.constructionExecutionView(level, target, potPlan, potted,
                Blocks.FLOWER_POT.defaultBlockState()).orElseThrow();
        require(potView.expectedBefore().is(Blocks.FLOWER_POT) && potView.expectedAfter().equals(potted)
                        && potView.nextInput().is(net.minecraft.world.item.Items.DANDELION)
                        && potView.remainingInputUnits() == 1,
                "empty-pot insertion must retain the exact host and one plant material");

        var left = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = VanillaPlacementRecipeResolver.pairedState(left);
        BlockPos mate = target.relative(ChestBlock.getConnectedDirection(left));
        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(mate, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(target.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(mate.below(), Blocks.STONE.defaultBlockState());
        var first = resolver.constructionPlan(level, player, target, left, Blocks.AIR.defaultBlockState()).orElseThrow();
        var firstView = resolver.constructionExecutionView(level, target, first, left,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        require(firstView.expectedAfter().getValue(ChestBlock.TYPE) == ChestType.SINGLE,
                "first paired-chest attempt must produce SINGLE");
        performNativePlacement(player, first, firstView.nextInput());
        require(level.getBlockState(target).equals(firstView.expectedAfter()) && level.getBlockState(mate).isAir(),
                "first native chest attempt disagrees with its receipt projection");
        require(rootNextUnit(chestPlan(target, left, mate, right,
                        level.getBlockState(target), level.getBlockState(mate))).target().equals(mate),
                "the actual root dispatcher reselected the completed SINGLE host");
        var second = resolver.constructionPlan(level, player, mate, right, Blocks.AIR.defaultBlockState()).orElseThrow();
        var secondView = resolver.constructionExecutionView(level, mate, second, right,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        require(secondView.expectedAfter().equals(right), "second chest must consume live SINGLE mate context");
        performNativePlacement(player, second, secondView.nextInput());
        require(level.getBlockState(target).equals(left) && level.getBlockState(mate).equals(right),
                "native second chest must settle both final halves without replaying the first");

        try {
            PlayerEngineController context = nativeWorldContext(level, player);
            assertProductionChestAccountingAndRecovery(context, target);
            assertProductionBreakSettlement(context, target);
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError("production construction lifecycle regression seam failed", unavailable);
        }

        for (var before : List.of(Blocks.AIR.defaultBlockState(), Blocks.CAULDRON.defaultBlockState())) {
            level.setBlockAndUpdate(target, before);
            var goal = Blocks.WATER_CAULDRON.defaultBlockState();
            var interaction = resolver.constructionPlan(level, player, target, goal, before).orElseThrow();
            var view = resolver.constructionExecutionView(level, target, interaction, goal, before).orElseThrow();
            var input = view.nextInput();
            var child = new PlaceSchematicUnitTask(target, interaction.clickedPos(), interaction.face(),
                    view.expectedAfter(), input.getItem(), input.getCount(), java.util.UUID.randomUUID(),
                    new PlaceSchematicUnitTask.InteractionPolicy(false, false, 4.5D, ignored -> false,
                            ignored -> false, true), SchematicFaultPoint.Injector.NONE, null,
                    PlaceSchematicUnitTask.PayloadRuntime.NONE, java.util.UUID.randomUUID(), interaction, before);
            var childView = childTypedView(child, before);
            require(childView.expectedBefore().equals(before) && childView.expectedAfter().equals(view.expectedAfter())
                            && net.minecraft.world.item.ItemStack.isSameItemSameComponents(childView.nextInput(), input)
                            && childView.nextInput().getCount() == input.getCount()
                            && childView.outputContainer() == view.outputContainer()
                            && childView.outputContainerCount() == view.outputContainerCount(),
                    "the physical cauldron child lost its full-goal handoff or concrete step material identity");
        }

        var wetSlab = slab.setValue(BlockStateProperties.WATERLOGGED, true);
        level.setBlockAndUpdate(target, wetSlab);
        require(level.destroyBlock(target, false)
                        && level.getBlockState(target).equals(BreakSchematicBlockTask.removalAfterState(wetSlab, true)),
                "native waterlogged removal must settle WATER rather than remain pending for AIR");
        require(VanillaPlacementRecipeResolver.liveMutationFootprint(
                        level, target, Blocks.WATER.defaultBlockState(), level::isLoaded, true).contains(target),
                "fluid containment forecasting must not veto new-build execution");
        BlockPos wallTop = target.above(16);
        for (int depth = 1; depth <= 12; depth++) {
            level.setBlock(wallTop.below(depth), Blocks.COBBLESTONE_WALL.defaultBlockState(),
                    net.minecraft.world.level.block.Block.UPDATE_CLIENTS);
        }
        require(VanillaPlacementRecipeResolver.liveMutationFootprint(
                        level, wallTop, Blocks.STONE.defaultBlockState(), level::isLoaded, true)
                        .contains(wallTop.below(12)),
                "new builds must keep protection coverage beyond the former eight-wall prediction cap");
        boolean unavailable = false;
        try {
            VanillaPlacementRecipeResolver.liveMutationFootprint(level, wallTop, Blocks.STONE.defaultBlockState(),
                    position -> !position.equals(wallTop.below(12)) && level.isLoaded(position), true);
        } catch (IllegalStateException expected) {
            unavailable = true;
        }
        require(unavailable, "extended wall protection must retain loaded-cell safeguards");
    }

    private static void performNativePlacement(net.minecraft.world.entity.player.Player player,
            VanillaPlacementRecipeResolver.InteractionPlan plan, net.minecraft.world.item.ItemStack input) {
        player.setYRot(plan.yaw());
        player.setXRot(plan.pitch());
        player.setShiftKeyDown(plan.secondaryUse());
        player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, input.copy());
        var held = player.getItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND);
        int before = held.getCount();
        held.useOn(new net.minecraft.world.item.context.UseOnContext(player,
                net.minecraft.world.InteractionHand.MAIN_HAND,
                new net.minecraft.world.phys.BlockHitResult(plan.hitLocation(), plan.face(), plan.clickedPos(), false)));
        require(held.getCount() == before - 1, "native placement must debit its one exact material input once");
    }

    private static SchematicRepairPlan chestPlan(BlockPos target,
            net.minecraft.world.level.block.state.BlockState left, BlockPos mate,
            net.minecraft.world.level.block.state.BlockState right,
            net.minecraft.world.level.block.state.BlockState observed,
            net.minecraft.world.level.block.state.BlockState observedMate) {
        return SchematicRepairPlan.scan(List.of(
                new SchematicRepairPlan.DesiredUnit("left", target, left, "chest", false, false),
                new SchematicRepairPlan.DesiredUnit("right", mate, right, "chest", false, false)),
                position -> new SchematicRepairPlan.Observation(position.equals(target) ? observed : observedMate,
                        true, false, false, true), 0, 0, true);
    }

    private static SchematicRepairPlan.Unit rootNextUnit(SchematicRepairPlan plan) {
        try {
            var root = SchematicBuildTask.newBuild(SchematicBuildSiteSelectorSelfTest.entry(), BlockPos.ZERO,
                    "NORTH", SchematicBuildTask.BuildPolicy.survival(), ignored -> { });
            var field = SchematicBuildTask.class.getDeclaredField("repairPlan");
            field.setAccessible(true);
            field.set(root, plan);
            var method = SchematicBuildTask.class.getDeclaredMethod("nextActionUnit");
            method.setAccessible(true);
            return (SchematicRepairPlan.Unit) method.invoke(root);
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError("production next-unit regression seam failed", unavailable);
        }
    }

    private static com.player2.playerengine.schematics.SchematicCatalogEntry chestEntry()
            throws ReflectiveOperationException {
            var left = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
            BlockPos mate = BlockPos.ZERO.relative(ChestBlock.getConnectedDirection(left));
            var anchor = new SchematicBlueprint.Point(0, 0, 1);
            var blueprint = new SchematicBlueprint(new SchematicBlueprint.Dimensions(2, 1, 1),
                    anchor, List.of(
                    new SchematicBlueprint.Cell(new SchematicBlueprint.Point(0, 0, 0), "minecraft:chest",
                            java.util.Map.of("facing", "north", "type", "left"),
                            "playerengine:schematic/minecraft/chest", null),
                    new SchematicBlueprint.Cell(new SchematicBlueprint.Point(mate.getX(), 0, mate.getZ()),
                            "minecraft:chest", java.util.Map.of("facing", "north", "type", "right"),
                            "playerengine:schematic/minecraft/chest", null)), List.of(anchor), List.of(anchor));
            var fixture = SchematicBuildSiteSelectorSelfTest.class.getDeclaredMethod("catalogEntry", SchematicBlueprint.class);
            fixture.setAccessible(true);
            return (com.player2.playerengine.schematics.SchematicCatalogEntry) fixture.invoke(null, blueprint);
    }

    private static void assertProductionChestAccountingAndRecovery(
            PlayerEngineController context, BlockPos origin) throws ReflectiveOperationException {
        var entry = chestEntry();
        UUID operation = UUID.randomUUID();
        var root = chestRoot(context, entry, origin, operation);
        var cells = (List<?>) field(root, "cells").get(root);
        Object firstCell = cells.get(0);
        BlockPos target = (BlockPos) method(firstCell.getClass(), "target").invoke(firstCell);
        BlockState goal = (BlockState) method(firstCell.getClass(), "desired").invoke(firstCell);
        BlockPos mate = target.relative(ChestBlock.getConnectedDirection(goal));
        BlockState single = goal.setValue(ChestBlock.TYPE, ChestType.SINGLE);
        var level = context.getWorld();
        var player = (Player) context.getEntity();
        player.setPos(target.getX() + 0.5D, target.getY(), target.getZ() - 3.0D);
        for (int stage = 0; stage <= 4; stage++) {
            level.setBlock(target, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(mate, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(target, stage == 0 ? Blocks.AIR.defaultBlockState()
                    : stage == 1 || stage == 4 ? single : stage == 2 ? goal
                    : Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(mate, stage < 2 ? Blocks.AIR.defaultBlockState() : stage == 2
                    ? VanillaPlacementRecipeResolver.pairedState(goal) : Blocks.STONE.defaultBlockState(), 2);
            level.setBlockAndUpdate(target.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(mate.below(), Blocks.STONE.defaultBlockState());
            var shoppingRoot = chestRoot(context, entry, origin, UUID.randomUUID());
            var desired = new ArrayList<SchematicRepairPlan.DesiredUnit>();
            for (Object cell : (List<?>) field(shoppingRoot, "cells").get(shoppingRoot)) {
                desired.add(new SchematicRepairPlan.DesiredUnit(
                        (String) method(cell.getClass(), "unitId").invoke(cell),
                        (BlockPos) method(cell.getClass(), "target").invoke(cell),
                        (BlockState) method(cell.getClass(), "desired").invoke(cell),
                        "playerengine:schematic/minecraft/chest", false, false));
            }
            field(shoppingRoot, "repairPlan").set(shoppingRoot, SchematicRepairPlan.scan(desired,
                    position -> new SchematicRepairPlan.Observation(level.getBlockState(position),
                            true, false, false, true), 0, 0, true));
            if (stage >= 3) {
                var next = (SchematicRepairPlan.Unit) method(SchematicBuildTask.class, "nextActionUnit")
                        .invoke(shoppingRoot);
                require(next.classification() == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE
                                && level.getBlockState(next.target()).is(Blocks.STONE),
                        "production dispatch must clear the blocked pair cell before attempting chest placement");
            }
            require((boolean) method(SchematicBuildTask.class, "freezeShoppingList").invoke(shoppingRoot),
                    "production chest shopping list could not freeze");
            int required = 0;
            for (Object line : (List<?>) field(shoppingRoot, "shoppingList").get(shoppingRoot)) {
                require(field(line, "item").get(line) == Items.CHEST,
                        "chest shopping list introduced an unrelated material");
                required += field(line, "requiredUnits").getInt(line);
            }
            require(required == (stage < 3 ? 2 - stage : stage == 3 ? 2 : 1),
                    "production per-cell chest demand must remain exact with air, an existing host, or blocked cells");
        }

        level.setBlock(target, Blocks.AIR.defaultBlockState(), 2);
        level.setBlock(mate, Blocks.AIR.defaultBlockState(), 2);
        var resolver = new VanillaPlacementRecipeResolver();
        var plan = resolver.constructionPlan(level, player, target, goal,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        var view = resolver.constructionExecutionView(level, target, plan, goal,
                Blocks.AIR.defaultBlockState()).orElseThrow();
        UUID attempt = UUID.randomUUID();
        var child = new PlaceSchematicUnitTask(target, plan.clickedPos(), plan.face(), view.expectedAfter(),
                Items.CHEST, 1, operation, constructionPolicy(), SchematicFaultPoint.Injector.NONE,
                null, PlaceSchematicUnitTask.PayloadRuntime.NONE, attempt, plan, view.expectedBefore());
        Object placeKind = java.util.Arrays.stream(field(root, "activeChildKind").getType().getEnumConstants())
                .filter(value -> value.toString().equals("PLACE")).findFirst().orElseThrow();
        Class<?> kindClass = placeKind.getClass();
        var key = new SchematicBuildKeyedStepExecutor.ChildKey(
                operation, UUID.randomUUID(), "place_chest", attempt, "place");
        field(root, "checkpointExecutionId").set(root, key.executionId());
        field(root, "keyedActiveChildKey").set(root, key);
        field(root, "activeChild").set(root, child);
        field(root, "activeChildKind").set(root, placeKind);
        var descriptor = root.childRecoveryDescriptor(key);
        require(descriptor != null && !descriptor.beforeDigest().equals(descriptor.afterDigest()),
                "the first SINGLE attempt must persist a distinct before/after descriptor");
        var recovered = new SchematicBuildRecoveryTask.RecoveredChild(
                key.stepId(), attempt, "place", "intent", descriptor);
        var restarted = chestRoot(context, entry, origin, operation);
        var digest = method(SchematicBuildTask.class, "recoveredWorldDigest", kindClass, BlockPos.class);
        String before = (String) digest.invoke(restarted, placeKind, target);
        require(descriptor.beforeDigest().equals(before),
                "a reconstructed root changed the original attempt's BEFORE digest");
        var dispatch = method(SchematicBuildTask.class, "prepareRecoveredWorldChild",
                SchematicBuildRecoveryTask.RecoveredChild.class, kindClass,
                SchematicBuildRecoveryTask.ChildRecoveryDescriptor.class);
        require((boolean) dispatch.invoke(restarted, recovered, placeKind, descriptor),
                "the unchanged first attempt did not reconstruct through production BEFORE dispatch");
        Object reopened = field(restarted, "activeChild").get(restarted);
        require(reopened instanceof PlaceSchematicUnitTask place
                        && place.target().equals(target) && place.desired().equals(single),
                "BEFORE dispatch lost the exact first SINGLE action");
        performNativePlacement(player, plan, view.nextInput());
        String after = (String) digest.invoke(restarted, placeKind, target);
        require(descriptor.afterDigest().equals(after),
                "a reconstructed root changed the first SINGLE attempt's APPLIED digest");
        require((boolean) dispatch.invoke(restarted, recovered, placeKind, descriptor)
                        && field(restarted, "activeChild").get(restarted).getClass().getSimpleName()
                        .equals("RecoveredChildProbeTask")
                        && field(restarted, "recoveredDescriptorState").get(restarted).toString().equals("APPLIED"),
                "APPLIED dispatch must install the non-executing settlement probe");
        require((boolean) dispatch.invoke(restarted, recovered, placeKind, descriptor)
                        && level.getBlockState(target).equals(single) && level.getBlockState(mate).isAir()
                        && player.getMainHandItem().isEmpty(),
                "repeated APPLIED reconciliation replayed a world or inventory effect");
    }

    private static SchematicBuildTask chestRoot(PlayerEngineController context,
            com.player2.playerengine.schematics.SchematicCatalogEntry entry,
            BlockPos origin, UUID operation) throws ReflectiveOperationException {
        var root = new SchematicBuildTask(context, entry, SchematicBuildTask.OperationMode.NEW_BUILD,
                origin, "NORTH", SchematicBuildTask.BuildPolicy.freeBuildingDefaults(), ignored -> { },
                SchematicFaultPoint.Injector.NONE, null, operation, null);
        var selection = SchematicBuildSiteSelector.inspectBuildCandidate(
                (ServerLevel) null, entry, origin, "NORTH");
        var authority = SchematicBuildSiteSelectionCodec.Authority.freeze(
                selection, entry, "a".repeat(64), root.orientedHash(), true);
        byte[] encoded = SchematicBuildSiteSelectionCodec.encode(authority);
        var key = SchematicBuildSiteAuthorityStore.Key.forAuthority(
                operation, "native_construction_fixture", authority, entry, root.orientedHash());
        String contentDigest = (String) method(SchematicBuildTask.class, "sha256Bytes", byte[].class)
                .invoke(null, (Object) encoded);
        root.bindFrozenSiteAuthority(authority,
                new SchematicBuildSiteAuthorityStore.Reference(key, contentDigest, encoded.length));
        field(root, "dimensionId").set(root, context.getWorld().dimension().location().toString());
        return root;
    }

    private static void assertProductionBreakSettlement(
            PlayerEngineController context, BlockPos target) throws ReflectiveOperationException {
        var wet = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        var level = context.getWorld();
        level.setBlockAndUpdate(target, wet);
        int[] persistCalls = { 0 };
        var child = new BreakSchematicBlockTask(target, wet, Direction.UP, UUID.randomUUID(), wet::equals,
                constructionPolicy(), (point, attempt) -> {
                    if (point == SchematicFaultPoint.BEFORE_RECEIPT_PERSIST && persistCalls[0]++ == 0) {
                        throw new SchematicFaultPoint.InjectedFault(point, attempt);
                    }
                }, UUID.randomUUID(), null, () -> true,
                "prestate_drift", "a".repeat(64), "b".repeat(64));
        child.controller = context;
        child.onStart();
        require(!child.isFinished(), "waterlogged break failed its actual loaded/protection preconditions");
        field(child, "interactionIssued").setBoolean(child, true);
        require(!child.checkpointPending(0, "wet_slab").orElseThrow().worldApplied(),
                "unapplied break intent was checkpointed as an effect");
        require(level.destroyBlock(target, false), "native waterlogged break did not act");
        require(child.checkpointPending(0, "wet_slab").orElseThrow().worldApplied(),
                "native WATER replacement was not checkpointed as the applied break");
        require(child.settlePendingTransition() == BreakSchematicBlockTask.ReceiptDisposition.PENDING
                        && child.receipt().isEmpty()
                        && child.checkpointPending(0, "wet_slab").orElseThrow().worldApplied(),
                "post-effect receipt fault lost the exact applied checkpoint");
        require(child.settlePendingTransition() == BreakSchematicBlockTask.ReceiptDisposition.SETTLED,
                "waterlogged break did not settle after the receipt retry");
        var receipt = child.receipt().orElseThrow();
        require(receipt.worldApplied() && receipt.afterFingerprint().equals("b".repeat(64))
                        && child.settlePendingTransition() == BreakSchematicBlockTask.ReceiptDisposition.SETTLED
                        && child.receipt().orElseThrow() == receipt && persistCalls[0] == 2,
                "break retry lost its declared native replacement identity or settled twice");
        for (BlockState alreadyRemoved : List.of(Blocks.AIR.defaultBlockState(), Blocks.WATER.defaultBlockState())) {
            level.setBlockAndUpdate(target, alreadyRemoved);
            var unissued = new BreakSchematicBlockTask(target, wet, Direction.UP, UUID.randomUUID(), wet::equals,
                    constructionPolicy(), SchematicFaultPoint.Injector.NONE, UUID.randomUUID(),
                    FarmBreakToolRequirement.none(wet), () -> true, "prestate_drift",
                    "a".repeat(64), "b".repeat(64));
            unissued.controller = context;
            unissued.onStart();
            require(unissued.isFinished() && unissued.controlledReason().equals("already_air")
                            && unissued.receipt().isEmpty() && unissued.checkpointPending(0, "wet_slab").isEmpty(),
                    "an unissued removal already satisfied by live state must remain a no-effect completion");
        }
    }

    private static PlaceSchematicUnitTask.InteractionPolicy constructionPolicy() {
        return new PlaceSchematicUnitTask.InteractionPolicy(
                false, false, 4.5D, ignored -> false, ignored -> false, true);
    }

    /** Test-only native world context: avoid starting Baritone or registering global tracker listeners. */
    private static PlayerEngineController nativeWorldContext(ServerLevel level, Player player)
            throws ReflectiveOperationException {
        var interaction = (IInteractionController) java.lang.reflect.Proxy.newProxyInstance(
                IInteractionController.class.getClassLoader(), new Class<?>[] { IInteractionController.class },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("resetBlockRemoving")) return null;
                    throw new AssertionError("unexpected replayed interaction: " + method.getName());
                });
        var entityContext = (IEntityContext) java.lang.reflect.Proxy.newProxyInstance(
                IEntityContext.class.getClassLoader(), new Class<?>[] { IEntityContext.class },
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "world" -> level;
                    case "entity" -> player;
                    case "playerController" -> interaction;
                    default -> throw new AssertionError("unexpected construction context access: " + method.getName());
                });
        Class<?> allocatorType = Class.forName("sun.misc.Unsafe");
        var singleton = allocatorType.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Object allocator = singleton.get(null);
        var allocate = allocatorType.getMethod("allocateInstance", Class.class);
        var controller = (PlayerEngineController) allocate.invoke(allocator, PlayerEngineController.class);
        var tracker = (SimpleChunkTracker) allocate.invoke(allocator, SimpleChunkTracker.class);
        field(controller, "ctx").set(controller, entityContext);
        field(controller, "chunkTracker").set(controller, tracker);
        field(tracker, "mod").set(tracker, controller);
        return controller;
    }

    private static java.lang.reflect.Field field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static java.lang.reflect.Method method(Class<?> owner, String name, Class<?>... parameters)
            throws ReflectiveOperationException {
        var method = owner.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    @SuppressWarnings("unchecked")
    private static VanillaPlacementRecipeResolver.PlacementExecutionView childTypedView(
            PlaceSchematicUnitTask child, net.minecraft.world.level.block.state.BlockState before) {
        try {
            var method = PlaceSchematicUnitTask.class.getDeclaredMethod("exactTypedView",
                    net.minecraft.world.level.block.state.BlockState.class);
            method.setAccessible(true);
            return ((java.util.Optional<VanillaPlacementRecipeResolver.PlacementExecutionView>)
                    method.invoke(child, before)).orElseThrow();
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError("physical child typed-input regression seam failed", unavailable);
        }
    }

    private static void newConstructionClearsObstaclesAndRereadsCollateral() {
        BlockPos target = new BlockPos(1, 64, 1);
        var desired = new SchematicRepairPlan.DesiredUnit("build", target,
                Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        var air = new SchematicRepairPlan.DesiredUnit("clear", target,
                Blocks.AIR.defaultBlockState(), "minecraft:air", true, false);
        for (var state : List.of(Blocks.SHORT_GRASS.defaultBlockState(), Blocks.TALL_GRASS.defaultBlockState(),
                Blocks.DANDELION.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                Blocks.CHEST.defaultBlockState(), Blocks.LADDER.defaultBlockState())) {
            var plan = SchematicRepairPlan.scan(List.of(air), ignored ->
                    new SchematicRepairPlan.Observation(state, true, false, false, true), 0, 0, true);
            require(plan.actionableUnits().size() == 1
                            && plan.units().get(0).classification()
                            == SchematicRepairPlan.Classification.CONSTRUCTION_OBSTACLE,
                    "new construction must clear current terrain, vegetation, attachments, and block entities");
        }
        var gone = new SchematicRepairPlan.Observation(Blocks.AIR.defaultBlockState(), true, false, false, true);
        require(SchematicRepairPlan.scan(List.of(air), ignored -> gone, 0, 0, true).finalExact(),
                "collateral air must be credited by live reread without another break");
        require(SchematicRepairPlan.scan(List.of(desired), ignored -> gone, 0, 0, true)
                        .units().get(0).classification() == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "a missing desired block still requires placement and materials");
        require(SchematicRepairPlan.scan(List.of(air), ignored ->
                        new SchematicRepairPlan.Observation(Blocks.STONE.defaultBlockState(), true, false, true, false),
                        0, 0, true).hasForeignConflict(),
                "new-build mode must retain actual protection authority");
        require(SchematicRepairPlan.scan(List.of(air), ignored -> SchematicRepairPlan.Observation.unloaded(),
                        0, 0, true).hasUnloaded(), "new-build mode must retain loaded-cell access safeguards");
        require(SchematicRepairPlan.scan(List.of(desired), ignored ->
                        new SchematicRepairPlan.Observation(Blocks.DIRT.defaultBlockState(), true, false, false, true),
                        0, 0).hasForeignConflict(), "saved repair must retain foreign-block semantics");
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
