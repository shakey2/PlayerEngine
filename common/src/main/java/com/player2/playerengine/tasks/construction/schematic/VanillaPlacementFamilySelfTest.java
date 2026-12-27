package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.schematics.VanillaPlacementPolicy;
import com.player2.playerengine.automaton.api.pathing.goals.GoalRunAway;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.MangrovePropaguleBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.item.DispensibleContainerItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import net.minecraft.sounds.SoundEvents;

/**
 * Resolver fixtures for reviewed multipart, pot-insert, crop, cauldron, and contained-fluid
 * families. The production resource remains pending until independent review; in that state the
 * resolver must fail closed while typed rows still expose their complete action/cost/footprint
 * contract and the ordinary host handoff API remains explicitly typed.
 */
public final class VanillaPlacementFamilySelfTest {
    private VanillaPlacementFamilySelfTest() {
    }

    public static void runAll() {
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        checkEntityObstructionRecovery();
        checkSelfObstructionMovementLifecycle();
        checkRemovalNeighborMutationGuard();
        checkRemovalPreviewMutationGuard();
        require(resolver.frozenSupportOrderingFixture(),
                "admission must retain the selector-frozen support when another legal support sorts first");
        if (!VanillaPlacementRecipeResolver.policyAuthorityAvailable()) {
            require(VanillaPlacementRecipeResolver.policyRows().size() == 1_060,
                    "pending family policy rows remain typed");
            checkContract("minecraft:oak_door", "adapter.door.v2", "minecraft:oak_door", 2);
            checkContract("minecraft:white_bed", "adapter.bed.v2", "minecraft:white_bed", 2);
            checkContract("minecraft:tall_grass", "adapter.double_plant.v2", "minecraft:tall_grass", 2);
            checkContract("minecraft:potted_oak_sapling", "adapter.potted_insert.v2",
                    "minecraft:oak_sapling", 1);
            checkContract("minecraft:bamboo_sapling", "adapter.crop_seed.v2", "minecraft:bamboo", 1);
            checkContract("minecraft:wheat", "adapter.crop_seed.v2", "minecraft:wheat_seeds", 1);
            checkWaterContract("minecraft:seagrass", "adapter.water_surface_plant.v2", "minecraft:seagrass");
            checkWaterContract("minecraft:brain_coral", "adapter.waterlogged_coral.v2", "minecraft:brain_coral");
            checkOperatorCropContract(false);
            checkMangroveBaselineContract();
            checkContract("minecraft:water_cauldron", "adapter.cauldron_water.v2",
                    "minecraft:water_bucket", 1);
            checkContract("minecraft:lava_cauldron", "adapter.cauldron_lava.v2",
                    "minecraft:lava_bucket", 1);
            checkContract("minecraft:powder_snow_cauldron", "adapter.cauldron_powder_snow.v2",
                    "minecraft:powder_snow_bucket", 1);
            checkFluidContract("minecraft:water", "minecraft:water_bucket");
            checkDenied("minecraft:kelp", "denied.water_surface_plants.");
            checkDenied("minecraft:brain_coral_block", "denied.waterlogged_coral.");
            checkDenied("minecraft:brain_coral_fan", "denied.waterlogged_coral.");
            checkDenied("minecraft:tall_seagrass", "denied.tall_plants.");
            checkDenied("minecraft:oak_leaves", "denied.leaves_propagation.");
            checkDenied("minecraft:pointed_dripstone", "denied.pointed_dripstone_propagation.");
            checkContainerTransfers();
            checkHostHandoffEnvelope();
             checkResolverReceiptBoundary(resolver);
             checkApprovedResolverReceiptFixture(resolver);
             checkSequenceAwareResolverFixture(resolver);
             checkOffTargetPlacementPreview(resolver);
             checkApprovedCropAuthorityFixture(resolver);
            checkApprovedCompoundCauldronFixture(resolver);
            checkFrozenExecutionAndInputDemand(resolver);
            checkTypedExecutorContracts();
            require(!VanillaPlacementRecipeResolver.policyAuthorityAvailable(),
                    "packaged pending authority remains fail-closed after approved fixture");
            require(!resolver.resolve(Blocks.OAK_DOOR.defaultBlockState()).supported()
                            && resolver.resolve(Blocks.OAK_DOOR.defaultBlockState()).reasonToken()
                                    .equals("policy_review_pending"),
                    "pending family review fail-closed before execution");
            return;
        }
        require(VanillaPlacementRecipeResolver.policyRows().size() == 1_060,
                "family fixture policy row set");
        checkContract("minecraft:oak_door", "adapter.door.v2", "minecraft:oak_door", 2);
        checkContract("minecraft:white_bed", "adapter.bed.v2", "minecraft:white_bed", 2);
        checkContract("minecraft:tall_grass", "adapter.double_plant.v2", "minecraft:tall_grass", 2);
        checkContract("minecraft:potted_oak_sapling", "adapter.potted_insert.v2",
                "minecraft:oak_sapling", 1);
        checkContract("minecraft:bamboo_sapling", "adapter.crop_seed.v2", "minecraft:bamboo", 1);
        checkContract("minecraft:wheat", "adapter.crop_seed.v2", "minecraft:wheat_seeds", 1);
        checkWaterContract("minecraft:seagrass", "adapter.water_surface_plant.v2", "minecraft:seagrass");
        checkWaterContract("minecraft:brain_coral", "adapter.waterlogged_coral.v2", "minecraft:brain_coral");
        checkOperatorCropContract(true);
        checkMangroveBaselineContract();
        checkContract("minecraft:water_cauldron", "adapter.cauldron_water.v2",
                "minecraft:water_bucket", 1);
        checkContract("minecraft:lava_cauldron", "adapter.cauldron_lava.v2",
                "minecraft:lava_bucket", 1);
        checkContract("minecraft:powder_snow_cauldron", "adapter.cauldron_powder_snow.v2",
                "minecraft:powder_snow_bucket", 1);
        checkFluidContract("minecraft:water", "minecraft:water_bucket");
        checkDenied("minecraft:kelp", "denied.water_surface_plants.");
        checkDenied("minecraft:brain_coral_block", "denied.waterlogged_coral.");
        checkDenied("minecraft:brain_coral_fan", "denied.waterlogged_coral.");
        checkDenied("minecraft:tall_seagrass", "denied.tall_plants.");
        checkDenied("minecraft:oak_leaves", "denied.leaves_propagation.");
        checkDenied("minecraft:pointed_dripstone", "denied.pointed_dripstone_propagation.");
        checkContainerTransfers();
        checkHostHandoffEnvelope();
        checkResolverReceiptBoundary(resolver);
        checkApprovedResolverReceiptFixture(resolver);
        checkSequenceAwareResolverFixture(resolver);
        checkOffTargetPlacementPreview(resolver);
        checkApprovedCropAuthorityFixture(resolver);
        checkApprovedCompoundCauldronFixture(resolver);
        checkFrozenExecutionAndInputDemand(resolver);
        checkTypedExecutorContracts();

        BlockState door = Blocks.OAK_DOOR.defaultBlockState();
        BlockState doorUpper = door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        BlockState bed = Blocks.WHITE_BED.defaultBlockState().setValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING,
                Direction.EAST);
        BlockState bedHead = bed.setValue(BedBlock.PART, BedPart.HEAD);
        BlockState tall = Blocks.TALL_GRASS.defaultBlockState();
        BlockState tallUpper = tall.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        BlockState potted = Blocks.POTTED_OAK_SAPLING.defaultBlockState();

        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, door).size() == 2,
                "door lower footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, doorUpper).size() == 2,
                "door upper footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, bed).size() == 2,
                "bed foot footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, bedHead).size() == 2,
                "bed head footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, tall).size() == 2,
                "tall plant lower footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, tallUpper).size() == 2,
                "tall plant upper footprint");
        require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO, potted).size() == 1,
                "potted host footprint");

        for (net.minecraft.world.level.block.Rotation rotation
                : net.minecraft.world.level.block.Rotation.values()) {
            require(VanillaPlacementRecipeResolver.footprint(BlockPos.ZERO,
                            VanillaPlacementRecipeResolver.rotate(bed, rotation)).size() == 2,
                    "bed cardinal rotation footprint: " + rotation);
        }

        require(VanillaPlacementRecipeResolver.validProgress(
                        potted, Blocks.FLOWER_POT.defaultBlockState()),
                "empty flower-pot predecessor");
        require(resolver.nextActionState(potted, Blocks.FLOWER_POT.defaultBlockState())
                        .orElseThrow().equals(potted), "potted insert next action");
        require(resolver.remainingItemUnits(potted, Blocks.FLOWER_POT.defaultBlockState()) == 1,
                "potted insert exact one cost");
        require(!VanillaPlacementRecipeResolver.placementFootprintSafe(
                        null, BlockPos.ZERO, door, position -> true, position -> true),
                "unloaded/null world boundary");
        require(!VanillaPlacementRecipeResolver.placementFootprintSafe(
                        null, BlockPos.ZERO, potted, position -> true, position -> false),
                "protected mutation boundary");
        require(!resolver.plan(null, null, null, BlockPos.ZERO, potted,
                        Blocks.FLOWER_POT.defaultBlockState(), position -> true, position -> true).isPresent(),
                "ordinary host handoff null-world boundary");
        require(VanillaPlacementRecipeResolver.logicalMutationFootprint(
                        BlockPos.ZERO, Blocks.WATER.defaultBlockState()).size() == 7,
                "contained fluid exact mutation footprint");
        require(VanillaPlacementRecipeResolver.logicalMutationFootprint(
                        BlockPos.ZERO, Blocks.BAMBOO.defaultBlockState()).size() == 2,
                "bamboo operator update-shape mutation footprint");
        require(!VanillaPlacementRecipeResolver.operatorMutationFootprintBounded(
                        BlockPos.ZERO,
                        List.of(BlockPos.ZERO, BlockPos.ZERO.above(), BlockPos.ZERO.below())),
                "bamboo operator footprint cap");
        require(VanillaPlacementRecipeResolver.fluidSourceActionTransfer(
                        Blocks.WATER.defaultBlockState()).orElseThrow().outputItemId()
                        .equals("minecraft:bucket"),
                "water source returns empty bucket");
        require(VanillaPlacementRecipeResolver.fluidShellPredicate(
                        false, false, true, true, true),
                "solid face-occlusion fluid shell fixture");
        require(!VanillaPlacementRecipeResolver.fluidShellPredicate(
                        true, false, true, true, true)
                        && !VanillaPlacementRecipeResolver.fluidShellPredicate(
                        false, false, false, true, true)
                        && !VanillaPlacementRecipeResolver.fluidShellPredicate(
                        false, true, true, true, true)
                        && !VanillaPlacementRecipeResolver.fluidShellPredicate(
                        false, false, true, false, true),
                "fluid shell rejects container/fluid/non-motion/non-occluding boundaries");
        require(VanillaPlacementRecipeResolver.fluidSourceTargetPredicate(false, true)
                        && !VanillaPlacementRecipeResolver.fluidSourceTargetPredicate(true, true),
                "fluid source rejects dry liquid-container target");
        require(VanillaPlacementRecipeResolver.listenerFencePredicate(
                        11, 0, 11, true, true, false)
                        && VanillaPlacementRecipeResolver.listenerFencePredicate(
                        16, 0, 0, true, true, false),
                "listener fence accepts diagonal and exact Euclidean boundary");
        require(!VanillaPlacementRecipeResolver.listenerFencePredicate(
                        11, 0, 11, true, true, true)
                        && !VanillaPlacementRecipeResolver.listenerFencePredicate(
                        12, 0, 12, true, true, false)
                        && !VanillaPlacementRecipeResolver.listenerFencePredicate(
                        3, 0, 0, true, false, false),
                "listener fence rejects sensor/out-of-range/protection boundaries");
        require(!VanillaPlacementRecipeResolver.fluidContainmentSafe(
                        null, BlockPos.ZERO, Blocks.WATER.defaultBlockState(), position -> true),
                "fluid null/unloaded boundary");
        require(!VanillaPlacementRecipeResolver.waterPlacementSafe(
                        null, BlockPos.ZERO, Blocks.SEAGRASS.defaultBlockState(),
                        position -> true, position -> true),
                "water source null/unloaded boundary");

        for (BlockState state : List.of(door, bed, tall, potted)) {
            require(resolver.resolve(state).supported(), "resolver family state: " + state);
        }
        for (BlockState secondary : List.of(doorUpper, bedHead, tallUpper)) {
            VanillaPlacementRecipeResolver.Resolution resolution = resolver.resolve(secondary);
            require(!resolution.supported()
                            && resolution.kind() == VanillaPlacementRecipeResolver.Kind.UNSUPPORTED_ITEM
                            && resolution.reasonToken().equals("multipart_secondary_requires_host"),
                    "multipart secondary resolved without its host: " + secondary);
        }
        require(resolver.resolve(potted).recipe().item() == Blocks.OAK_SAPLING.asItem(),
                "potted exact plant input item");
        BlockState waterOne = Blocks.WATER_CAULDRON.defaultBlockState()
                .setValue(LayeredCauldronBlock.LEVEL, 1);
        BlockState waterTwo = waterOne.setValue(LayeredCauldronBlock.LEVEL, 2);
        BlockState waterFull = waterOne.setValue(LayeredCauldronBlock.LEVEL, 3);
        BlockState powderFull = Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                .setValue(LayeredCauldronBlock.LEVEL, 3);
        require(resolver.resolve(waterFull).supported()
                        && resolver.resolve(waterFull).recipe().item() == net.minecraft.world.item.Items.WATER_BUCKET,
                "water cauldron full bucket recipe");
        require(resolver.resolve(waterOne).supported()
                        && resolver.resolve(waterOne).recipe().item() == net.minecraft.world.item.Items.POTION
                        && resolver.resolve(waterOne).recipe().contract().contractId()
                                .equals("recipe.water_cauldron.level1.v2"),
                "water cauldron level one typed potion recipe");
        require(resolver.resolve(waterTwo).supported()
                        && resolver.resolve(waterTwo).recipe().item() == net.minecraft.world.item.Items.POTION
                        && resolver.resolve(waterTwo).recipe().contract().contractId()
                                .equals("recipe.water_cauldron.level2.v2"),
                "water cauldron level two typed potion recipe");
        require(resolver.resolve(waterFull).recipe().contract().contractId()
                        .equals("recipe.water_cauldron.level3.v2"),
                "water cauldron level three typed bucket recipe");
        require(resolver.resolve(Blocks.LAVA_CAULDRON.defaultBlockState()).supported()
                        && resolver.resolve(powderFull).supported(),
                "lava and powder-snow full cauldron recipes");
        require(resolver.resolve(Blocks.WATER.defaultBlockState()).supported()
                        && resolver.resolve(Blocks.LAVA.defaultBlockState()).supported(),
                "source fluid recipes");
        require(resolver.resolve(door).recipe().itemUnits() == 1
                        && resolver.resolve(bed).recipe().itemUnits() == 1
                        && resolver.resolve(tall).recipe().itemUnits() == 1,
                "multipart one-item multiplicity");
        require(!resolver.resolveOperatorFree(door).supported(),
                "operator-free authority cannot bypass survival contract");

        BlockState wheatAgeOne = Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 1);
        require(!resolver.resolve(wheatAgeOne).supported()
                        && resolver.resolve(wheatAgeOne).reasonToken()
                                .equals("crop_age_requires_operator_override"),
                "higher crop age has no stochastic paid recipe");
        VanillaPlacementRecipeResolver.PolicyRow wheatRow = VanillaPlacementRecipeResolver.policyRow(
                net.minecraft.resources.ResourceLocation.tryParse("minecraft:wheat")).orElseThrow();
        require(VanillaPlacementRecipeResolver.operatorFreeCropContract(wheatRow).orElseThrow()
                        .safetyClassification()
                        == com.player2.playerengine.schematics.VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD,
                "crop operator view is typed and zero debit");
        require(resolver.resolveOperatorFree(wheatAgeOne).reasonToken()
                        .equals("operator_authorization_required"),
                "unauthorized crop operator resolution is rejected");
        BlockState mangroveGroundBaseline = Blocks.MANGROVE_PROPAGULE.defaultBlockState()
                .setValue(MangrovePropaguleBlock.AGE, 4);
        require(resolver.resolve(mangroveGroundBaseline).supported(),
                "mangrove ground placement baseline is age four");
        require(!resolver.resolve(Blocks.MANGROVE_PROPAGULE.defaultBlockState()).supported(),
                "mangrove registry default age zero is not the placement baseline");
    }


    private static void checkEntityObstructionRecovery() {
        SchematicPlacementObstruction recovery = new SchematicPlacementObstruction();
        require(recovery.observe(true, 1_000L), "first obstruction starts one clock");
        require(!recovery.nudgeDue(5_999L) && recovery.nudgeDue(6_000L),
                "one nudge waits for the grace interval");
        require(recovery.observe(false, 6_000L) && recovery.elapsed(99_000L) == 5_000L,
                "clear intervals spend no obstruction budget");
        require(recovery.observe(true, 100_000L), "a later blocker resumes the accumulated clock");
        SchematicPlacementObstruction resumed = new SchematicPlacementObstruction();
        resumed.restore(List.of(recovery.checkpointToken()));
        require(resumed.elapsed(110_000L) == 15_000L
                        && !resumed.expired(154_999L) && resumed.expired(155_000L),
                "reconstruction retains spent time and includes a suspended blocked interval");
        UUID candidate = UUID.randomUUID();
        require(resumed.reserveNudge(candidate, () -> CompletableFuture.completedFuture(true))
                        && !resumed.reserveNudge(candidate, () -> CompletableFuture.completedFuture(true)),
                "only one nudge reservation per logical operation");
        SchematicPlacementObstruction restarted = new SchematicPlacementObstruction();
        restarted.restore(List.of(resumed.checkpointToken()));
        require(restarted.nudgeReserved() && !restarted.nudgeDue(110_000L)
                        && !restarted.reserveNudge(candidate, () -> CompletableFuture.completedFuture(true))
                        && !restarted.consumeNudge(110_000L, true, candidate::equals,
                        ignored -> { throw new AssertionError("reconstructed nudge replayed"); }),
                "process recovery cannot repeat a reserved nudge");
        checkNudgeAcknowledgementLifecycle();

        var shape = net.minecraft.world.phys.shapes.Shapes.or(
                net.minecraft.world.phys.shapes.Shapes.box(0, 0, 0, 0.25, 1, 1),
                net.minecraft.world.phys.shapes.Shapes.box(0.75, 0, 0, 1, 1, 1));
        var hole = new net.minecraft.world.phys.AABB(0.3, 0.1, 0.1, 0.7, 0.9, 0.9);
        var hit = new net.minecraft.world.phys.AABB(0.1, 0.1, 0.1, 0.2, 0.9, 0.9);
        require(!SchematicPlacementObstruction.intersects(shape, hole, false, true, false)
                        && SchematicPlacementObstruction.intersects(shape, hit, false, true, false),
                "entity obstruction uses exact voxel intersection, not only the shape bounds");
        require(!SchematicPlacementObstruction.intersects(shape, hit, true, true, false)
                        && !SchematicPlacementObstruction.intersects(shape, hit, false, false, false)
                        && !SchematicPlacementObstruction.intersects(shape, hit, false, true, true),
                "removed, non-building and spectator entities cannot block placement");
        require(SchematicPlacementObstruction.footprintState(BlockPos.ZERO,
                        Blocks.OAK_DOOR.defaultBlockState(), BlockPos.ZERO.above())
                        .getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER
                        && SchematicPlacementObstruction.footprintState(BlockPos.ZERO,
                        Blocks.RED_BED.defaultBlockState(), BlockPos.ZERO.north())
                        .getValue(BedBlock.PART) == BedPart.HEAD,
                "multipart obstruction checks use the matching upper/head state");
        require(SchematicPlacementObstruction.supportedPassiveType(net.minecraft.world.entity.animal.Sheep.class)
                        && !SchematicPlacementObstruction.supportedPassiveType(Player.class)
                        && !SchematicPlacementObstruction.supportedPassiveType(net.minecraft.world.entity.animal.Wolf.class)
                        && !SchematicPlacementObstruction.safeNudgeHealth(2.0F)
                        && !SchematicPlacementObstruction.safeNudgeHealth(Float.NaN)
                        && SchematicPlacementObstruction.safeNudgeHealth(3.0F),
                "players, retaliating animals and unsafe health never receive a nudge");
        require(SchematicPlacementObstruction.dangerous(Blocks.LAVA.defaultBlockState())
                        && SchematicPlacementObstruction.dangerous(Blocks.MAGMA_BLOCK.defaultBlockState())
                        && !SchematicPlacementObstruction.dangerous(Blocks.STONE.defaultBlockState()),
                "nudge terrain guard rejects damaging surfaces");

        PlaceSchematicUnitTask task = new PlaceSchematicUnitTask(
                BlockPos.ZERO, Blocks.STONE.defaultBlockState(), Items.STONE);
        task.bindObstructionRecovery(restarted, () -> CompletableFuture.completedFuture(true), () -> true);
        int[] previews = {0};
        var waiting = new SchematicPlacementObstruction.Recovery(true, "placement_entity_wait", null);
        for (int i = 0; i < 20; i++) {
            require(!task.placementReady(waiting, () -> { previews[0]++; return false; }),
                    "blocked placement cannot enter the live interaction pipeline");
        }
        require(previews[0] == 0 && !task.isTerminal() && task.attempts() == 0
                        && task.receipt().isEmpty() && task.checkpointPending(0).isEmpty(),
                "entity waits spend no placement attempt and fabricate no debit or receipt");
        task.onStop(new com.player2.playerengine.tasks.movement.RunAwayFromPositionTask(2.0D, BlockPos.ZERO));
        require(!task.isTerminal() && restarted.nudgeReserved(),
                "a transient child interruption retains the shared operation reservation");
        require(task.placementReady(SchematicPlacementObstruction.Recovery.CLEAR,
                        () -> { previews[0]++; return true; }) && previews[0] == 1,
                "cleared obstruction reruns the full placement preview before allowing interaction");
        require(!task.placementReady(SchematicPlacementObstruction.Recovery.CLEAR, () -> false)
                        && task.isTerminal() && task.controlledReason().equals("placement_preview_mismatch"),
                "a genuine preview mismatch remains terminal after the entity leaves");

        PlaceSchematicUnitTask blocked = new PlaceSchematicUnitTask(
                BlockPos.ZERO, Blocks.STONE.defaultBlockState(), Items.STONE);
        require(!blocked.placementReady(new SchematicPlacementObstruction.Recovery(
                        true, SchematicPlacementObstruction.TIMEOUT, null), () -> true)
                        && blocked.isTerminal() && !blocked.isSuccessful()
                        && blocked.controlledReason().equals(SchematicPlacementObstruction.TIMEOUT)
                        && blocked.attempts() == 0 && blocked.receipt().isEmpty(),
                "persistent obstruction ends with the typed reason and no placement receipt");
        PlaceSchematicUnitTask cancelled = new PlaceSchematicUnitTask(
                BlockPos.ZERO, Blocks.STONE.defaultBlockState(), Items.STONE);
        cancelled.onStop(null);
        require(!cancelled.placementReady(SchematicPlacementObstruction.Recovery.CLEAR, () -> true)
                        && cancelled.controlledReason().equals("cancelled_operator"),
                "terminal cancellation never becomes a placement retry");
    }

    private static void checkSelfObstructionMovementLifecycle() {
        SchematicPlacementObstruction recovery = new SchematicPlacementObstruction();
        BlockPos[] position = {BlockPos.ZERO};
        GoalRunAway goal = new GoalRunAway(2.0D, BlockPos.ZERO);
        int[] created = {0};
        int[] stopped = {0};
        Supplier<Task> create = () -> {
            created[0]++;
            return new Task() {
                @Override public boolean isFinished() { return goal.isInGoal(position[0]); }
                @Override protected void onStart() { }
                @Override protected Task onTick() { return null; }
                @Override protected void onStop(Task interruptTask) { stopped[0]++; }
                @Override protected boolean isEqual(Task other) { return this == other; }
                @Override protected String toDebugString() { return "schematic-self-step-fixture"; }
            };
        };
        TaskChain chain = new TaskChain(new TaskRunner(null)) {
            @Override protected void onStop() { }
            @Override public void onInterrupt(TaskChain other) { }
            @Override protected void onTick() { }
            @Override public float getPriority() { return 0.0F; }
            @Override public boolean isActive() { return true; }
            @Override public String getName() { return "schematic-self-step-fixture"; }
        };
        require(recovery.continueSelfMovement(false, create) == null && created[0] == 0,
                "a non-self blocker started movement");
        Task movement = recovery.continueSelfMovement(true, create);
        require(recovery.observe(true, 1_000L)
                        && recovery.continueSelfMovement(true, create) == movement && created[0] == 1,
                "unstarted self-movement was repeatedly replaced");
        movement.tick(chain);
        position[0] = new BlockPos(1, 0, 0);
        require(recovery.continueSelfMovement(false, create) == movement
                        && !recovery.observe(false, 1_100L) && recovery.waiting()
                        && recovery.elapsed(1_200L) == 200L && !recovery.nudgeReserved(),
                "clearing the collision discarded the unfinished two-block goal or spent a nudge");
        require(recovery.expired(61_000L),
                "continuing self-movement bypassed the original obstruction deadline");

        recovery.pause();
        movement.stop(); // The resumable parent seals its disposable movement child after quiescence.
        require(recovery.continueSelfMovement(false, create) == null
                        && created[0] == 1 && stopped[0] == 1 && recovery.waiting(),
                "a paused self-step retained physical input or lost its pending evacuation");
        recovery.resume();
        Task resumed = recovery.continueSelfMovement(false, create);
        require(resumed != null && resumed != movement && created[0] == 2,
                "resume failed to reconstruct the unfinished goal after collision had cleared");
        resumed.tick(chain);
        position[0] = new BlockPos(2, 0, 0);
        require(recovery.continueSelfMovement(false, create) == null
                        && recovery.observe(false, 1_500L) && !recovery.waiting()
                        && recovery.elapsed(9_000L) == 500L && created[0] == 2,
                "the completed two-block goal did not release placement with its original wait budget");
        resumed.stop();

        position[0] = BlockPos.ZERO;
        Task cancelled = recovery.continueSelfMovement(true, create);
        cancelled.tick(chain);
        recovery.cancel();
        cancelled.stop();
        recovery.resume();
        require(recovery.continueSelfMovement(true, create) == null
                        && created[0] == 3 && stopped[0] == 3 && !recovery.nudgeReserved(),
                "terminal cancellation recreated movement or consumed the passive-animal reservation");
    }

    private static void checkNudgeAcknowledgementLifecycle() {
        UUID candidate = UUID.randomUUID();
        java.util.List<UUID> hits = new java.util.ArrayList<>();
        CompletableFuture<Boolean> acknowledgement = new CompletableFuture<>();
        SchematicPlacementObstruction delayed = new SchematicPlacementObstruction();
        delayed.observe(true, 1_000L);
        require(delayed.reserveNudge(candidate, () -> acknowledgement), "nudge reservation not created");
        require(!delayed.consumeNudge(6_000L, true, candidate::equals, hits::add)
                        && delayed.tick(null, BlockPos.ZERO, Blocks.STONE.defaultBlockState(), true,
                        () -> acknowledgement, () -> true).waiting() && hits.isEmpty(),
                "pending durable acknowledgement allowed an effect or entered world placement");
        delayed.pause();
        acknowledgement.complete(true);
        require(!delayed.consumeNudge(6_001L, true, candidate::equals, hits::add) && hits.isEmpty(),
                "late acknowledgement bypassed a transient pause");
        delayed.resume();
        require(!delayed.consumeNudge(6_002L, false, candidate::equals, hits::add),
                "closed operation gate allowed the pending nudge");
        require(delayed.consumeNudge(6_003L, true, candidate::equals, hits::add)
                        && hits.equals(List.of(candidate))
                        && !delayed.consumeNudge(6_004L, true, candidate::equals, hits::add),
                "same live root failed to continue once after delayed acknowledgement");

        CompletableFuture<Boolean> cancelledAck = new CompletableFuture<>();
        SchematicPlacementObstruction cancelled = new SchematicPlacementObstruction();
        cancelled.observe(true, 1_000L);
        cancelled.reserveNudge(candidate, () -> cancelledAck);
        cancelled.cancel();
        cancelledAck.complete(true);
        cancelled.resume();
        require(!cancelled.consumeNudge(6_000L, true, candidate::equals, hits::add)
                        && hits.size() == 1 && cancelled.nudgeReserved(),
                "terminal cancellation replayed its late acknowledged continuation");

        SchematicPlacementObstruction moved = new SchematicPlacementObstruction();
        moved.observe(true, 1_000L);
        moved.reserveNudge(candidate, () -> CompletableFuture.completedFuture(true));
        require(!moved.consumeNudge(6_000L, true, UUID.randomUUID()::equals, hits::add)
                        && !moved.consumeNudge(6_001L, true, candidate::equals, hits::add),
                "a different blocker inherited the frozen candidate's nudge");

        SchematicPlacementObstruction rejected = new SchematicPlacementObstruction();
        rejected.observe(true, 1_000L);
        rejected.reserveNudge(candidate, () -> CompletableFuture.completedFuture(false));
        var rejection = rejected.tick(null, BlockPos.ZERO, Blocks.STONE.defaultBlockState(), true,
                () -> CompletableFuture.completedFuture(true), () -> true);
        PlaceSchematicUnitTask failed = new PlaceSchematicUnitTask(
                BlockPos.ZERO, Blocks.STONE.defaultBlockState(), Items.STONE);
        require(rejection.failed() && !failed.placementReady(rejection, () -> true)
                        && failed.isTerminal()
                        && failed.controlledReason().equals(SchematicPlacementObstruction.PERSISTENCE_FAILURE)
                        && failed.attempts() == 0 && failed.receipt().isEmpty()
                        && !rejected.consumeNudge(6_000L, true, candidate::equals, hits::add),
                "rejected persistence stalled or consumed a placement/nudge effect");

        SchematicPlacementObstruction expired = new SchematicPlacementObstruction();
        expired.observe(true, 1_000L);
        expired.reserveNudge(candidate, () -> CompletableFuture.completedFuture(true));
        require(!expired.consumeNudge(61_000L, true, candidate::equals, hits::add) && hits.size() == 1,
                "late acknowledgement extended the obstruction budget");
    }

    private static void checkRemovalNeighborMutationGuard() {
        BlockPos target = BlockPos.ZERO;
        Map<BlockPos, BlockState> states = new java.util.HashMap<>();
        states.put(target, Blocks.STONE.defaultBlockState());
        for (Direction direction : Direction.values()) {
            states.put(target.relative(direction), Blocks.STONE.defaultBlockState());
        }
        LevelAccessor level = removalFixture(states);
        require(VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                        level, target, states::containsKey),
                "solid neighbors remain unchanged during ordinary block removal");

        for (BlockState ordinary : List.of(
                Blocks.DIRT.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                Blocks.TALL_GRASS.defaultBlockState())) {
            states.put(target, ordinary);
            require(VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                            level, target, states::containsKey),
                    "ordinary clear remains accepted: " + ordinary.getBlock());
        }

        states.put(target, Blocks.STONE.defaultBlockState());
        states.put(target.west(), Blocks.WALL_TORCH.defaultBlockState()
                .setValue(net.minecraft.world.level.block.WallTorchBlock.FACING, Direction.WEST));
        require(!VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                        level, target, states::containsKey),
                "wall torch support loss is rejected before removal");
    }

    private static void checkRemovalPreviewMutationGuard() {
        BlockPos target = BlockPos.ZERO;
        Map<BlockPos, BlockState> states = new java.util.HashMap<>();
        states.put(target.below(), Blocks.DIRT.defaultBlockState());
        int[] setBlockCalls = {0};
        int[] scheduleTickCalls = {0};
        LevelAccessor live = removalFixture(states, setBlockCalls, scheduleTickCalls);
        LevelAccessor preview = VanillaPlacementRecipeResolver.removalPreviewLevel(
                live, target, Blocks.AIR.defaultBlockState());

        expectPreviewMutationRejected(
                () -> preview.setBlock(target, Blocks.AIR.defaultBlockState(), 3),
                "preview setBlock");
        expectPreviewMutationRejected(
                () -> preview.scheduleTick(target, Blocks.STONE, 1),
                "preview block scheduleTick");
        expectPreviewMutationRejected(
                () -> preview.scheduleTick(target, Fluids.WATER, 1),
                "preview fluid scheduleTick");
        expectPreviewMutationRejected(
                () -> Blocks.LANTERN.defaultBlockState()
                        .setValue(LanternBlock.WATERLOGGED, true)
                        .updateShape(Direction.DOWN, Blocks.AIR.defaultBlockState(), preview,
                                target, target.below()),
                "waterlogged lantern updateShape");
        BlockState bambooSapling = Blocks.BAMBOO_SAPLING.defaultBlockState();
        expectPreviewMutationRejectedOrStateChanged(
                () -> bambooSapling.updateShape(
                        Direction.UP, Blocks.BAMBOO.defaultBlockState(), preview,
                        target, target.above()),
                bambooSapling,
                "bamboo sapling updateShape");
        require(setBlockCalls[0] == 0, "preview never reaches live setBlock");
        require(scheduleTickCalls[0] == 0, "preview never reaches live scheduleTick");
    }

    private static void expectPreviewMutationRejected(Runnable operation, String label) {
        try {
            operation.run();
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError(label + " reached the live level");
    }

    private static void expectPreviewMutationRejectedOrStateChanged(
            Supplier<BlockState> operation, BlockState original, String label) {
        try {
            BlockState updated = operation.get();
            if (updated == null || !original.equals(updated)) return;
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError(label + " neither rejected mutation nor changed state");
    }

    private static LevelAccessor removalFixture(Map<BlockPos, BlockState> states) {
        return removalFixture(states, null, null);
    }

    private static LevelAccessor removalFixture(
            Map<BlockPos, BlockState> states, int[] setBlockCalls, int[] scheduleTickCalls) {
        return (LevelAccessor) Proxy.newProxyInstance(
                LevelAccessor.class.getClassLoader(),
                new Class<?>[] {LevelAccessor.class},
                (proxy, method, args) -> {
                    if ("getBlockState".equals(method.getName())
                            && args != null && args.length == 1 && args[0] instanceof BlockPos position) {
                        return states.getOrDefault(position.immutable(), Blocks.AIR.defaultBlockState());
                    }
                    if ("getFluidState".equals(method.getName())) {
                        return Fluids.EMPTY.defaultFluidState();
                    }
                    if ("setBlock".equals(method.getName())) {
                        if (setBlockCalls != null) setBlockCalls[0]++;
                        return false;
                    }
                    if ("scheduleTick".equals(method.getName())) {
                        if (scheduleTickCalls != null) scheduleTickCalls[0]++;
                        return null;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    if (returnType == float.class) {
                        return 0.0F;
                    }
                    if (returnType == double.class) {
                        return 0.0D;
                    }
                    return null;
                });
    }

    private static void checkContract(
            String blockId, String adapter, String costItem, int footprintCells) {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                        net.minecraft.resources.ResourceLocation.tryParse(blockId))
                .orElseThrow(() -> new AssertionError("missing family row: " + blockId));
        require(row.executable() && row.placementAdapter().equals(adapter),
                "family adapter: " + blockId);
        require(row.contract().exactCost().itemId().equals(costItem)
                        && row.contract().exactCost().count() == 1,
                "family exact cost: " + blockId);
        require(row.contract().producedFootprintCells().size() == footprintCells
                        && row.contract().affectedFootprintCells().size() == footprintCells
                        && row.contract().actionSequence().size() == 1,
                "family atomic footprint/actions: " + blockId);
        require(row.contract().actionSequence().get(0).adapterId().equals(adapter)
                        && row.contract().actionSequence().get(0).footprintCellIndexes().size()
                                == footprintCells,
                "family action bindings: " + blockId);
    }

    private static void checkFluidContract(String blockId, String costItem) {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                        net.minecraft.resources.ResourceLocation.tryParse(blockId))
                .orElseThrow(() -> new AssertionError("missing fluid family row: " + blockId));
        require(row.executable() && row.placementAdapter().equals("adapter.fluid_source.v2"),
                "fluid source adapter: " + blockId);
        require(row.contract().exactCost().itemId().equals(costItem)
                        && row.contract().affectedFootprintCells().size() == 7
                        && row.contract().previewReadHalo().size() == 25,
                "fluid source containment/cost contract: " + blockId);
    }

    private static void checkWaterContract(String blockId, String adapter, String costItem) {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                        net.minecraft.resources.ResourceLocation.tryParse(blockId))
                .orElseThrow(() -> new AssertionError("missing water family row: " + blockId));
        require(row.executable() && row.placementAdapter().equals(adapter)
                        && row.contract().exactCost().itemId().equals(costItem)
                        && row.contract().prerequisites().contains("source_water_target")
                        && row.contract().prerequisites().contains("contained_source_water_shell")
                        && row.contract().affectedFootprintCells().size() == 1,
                "water source/containment contract: " + blockId);
    }

    private static void checkMangroveBaselineContract() {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                        net.minecraft.resources.ResourceLocation.tryParse("minecraft:mangrove_propagule"))
                .orElseThrow(() -> new AssertionError("missing mangrove family row"));
        require(row.contract().predecessorStatePredicate().equals(
                        "state.crop_seed.mangrove_propagule_ground_age4_predecessor"),
                "mangrove age-four ground predecessor contract");
    }

    private static void checkOperatorCropContract(boolean approved) {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                net.minecraft.resources.ResourceLocation.tryParse("minecraft:wheat")).orElseThrow();
        VanillaPlacementPolicy.Contract contract = VanillaPlacementRecipeResolver
                .operatorFreeCropContract(row).orElseThrow();
        require(contract.safetyClassification()
                        == com.player2.playerengine.schematics.VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD
                        && contract.exactCost().count() == 0
                        && contract.exactCost().itemId().equals("minecraft:air"),
                "typed crop operator zero-debit contract");
        require(contract.contractId().startsWith("operator.crop_seed.")
                        && contract.blockIds().contains(row.blockId())
                        && contract.stateFamilyPredicate().equals(
                                "state.crop_seed.operator_free_age_override"),
                "operator crop contract is packaged and row-bound");
        require(VanillaPlacementRecipeResolver.operatorFreeContractAllowed(row) == approved,
                "crop operator review/authority gate");
        require(!VanillaPlacementRecipeResolver.operatorMutationAuthorizationAllowed(
                        contract, "unauthorized", 0),
                "crop operator unauthorized boundary");
        require(VanillaPlacementRecipeResolver.operatorMutationAuthorizationAllowed(
                        contract, "operator_authorized_age_override", 0)
                        && java.util.Arrays.stream(
                                VanillaPlacementRecipeResolver.CropOperatorMutationPlan.class
                                        .getDeclaredConstructors())
                                .allMatch(constructor -> !java.lang.reflect.Modifier.isPublic(
                                        constructor.getModifiers())),
                "crop operator authorized factory is sealed");
    }

    private static void checkDenied(String blockId, String reasonPrefix) {
        VanillaPlacementRecipeResolver.PolicyRow row = VanillaPlacementRecipeResolver.policyRow(
                        net.minecraft.resources.ResourceLocation.tryParse(blockId))
                .orElseThrow(() -> new AssertionError("missing denied family row: " + blockId));
        require(!row.executable() && row.contract().safetyReason().startsWith(reasonPrefix),
                "family-specific denial: " + blockId);
    }

    private static void checkHostHandoffEnvelope() {
        VanillaPlacementRecipeResolver resolver = new VanillaPlacementRecipeResolver();
        VanillaPlacementRecipeResolver.HostInteractionPlan envelope =
                resolver.hostHandoffEnvelopeFixture();
        require(envelope.isPotted() && !envelope.isCauldron() && !envelope.isFluid()
                        && envelope.potted().inputUnits() == 1,
                "typed potted host handoff envelope");
        boolean rejectedMissing = false;
        try {
            new VanillaPlacementRecipeResolver.HostInteractionPlan(
                    envelope.geometry(), null, null, null,
                    "verify.reconcile.invalid");
        } catch (IllegalArgumentException expected) {
            rejectedMissing = true;
        }
        require(rejectedMissing, "host handoff requires one typed action");
    }

    private static void checkResolverReceiptBoundary(VanillaPlacementRecipeResolver resolver) {
        require(resolver.issuePreviewReceipt(null, null, null, null, null).isEmpty(),
                "resolver receipt rejects caller-supplied empty authority context");
    }

    private static void checkApprovedResolverReceiptFixture(
            VanillaPlacementRecipeResolver resolver) {
        VanillaPlacementRecipeResolver.ApprovedPreviewFixture fixture =
                resolver.approvedPreviewFixture().orElseThrow(
                        () -> new AssertionError("approved resolver receipt fixture unavailable"));
        SchematicBuildSiteSelector.Selection attached =
                SchematicBuildSiteSelectionCodec.withResolverInteractions(
                        fixture.selection(), fixture.receipt());
        require(attached.scaffoldPlan().selectedAction().hasInteractionPlan(),
                "approved resolver receipt attaches exact interaction");
        SchematicBuildSiteSelectionCodec.Authority authority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        attached, fixture.identity(), fixture.dimensions(), fixture.orientedFingerprint());
        SchematicBuildSiteSelectionCodec.Authority restored =
                SchematicBuildSiteSelectionCodec.decode(
                        SchematicBuildSiteSelectionCodec.encode(authority));
        require(restored.selection().scaffoldPlan().selectedAction().hasInteractionPlan(),
                "approved resolver receipt persists through codec");
        require(restored.identity().policyAuthorityToken()
                        .equals(fixture.identity().policyAuthorityToken()),
                "receipt authority binds exact loaded policy digest");
        byte[] digestTamper = SchematicBuildSiteSelectionCodec.encode(authority);
        digestTamper[digestTamper.length - 1] ^= 0x01;
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.decode(digestTamper),
                "typed receipt digest tamper fails closed");

        BlockPos driftTarget = fixture.selection().collisionAnchor() == null
                ? fixture.selection().scaffoldPlan().selectedAction().target().above()
                : fixture.selection().collisionAnchor().above();
        SchematicScaffoldFeasibility.ActionPlan driftAction =
                new SchematicScaffoldFeasibility.ActionPlan(
                        driftTarget, Blocks.BOOKSHELF.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(driftTarget.below(), Direction.UP),
                        VanillaPlacementRecipeResolver.footprint(
                                driftTarget, Blocks.BOOKSHELF.defaultBlockState()), true);
        SchematicBuildSiteSelector.Selection driftSelection =
                new SchematicBuildSiteSelector.Selection(
                        SchematicBuildSiteSelector.Status.SELECTED, driftTarget, "NORTH", null, 1,
                        SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(List.of(driftAction)));
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.withResolverInteractions(
                        driftSelection, fixture.receipt()),
                "resolver receipt rejects planner/action drift");

        SchematicBuildSiteSelectionCodec.Identity driftIdentity =
                new SchematicBuildSiteSelectionCodec.Identity(
                        fixture.identity().catalogStableId(), fixture.identity().catalogSemanticRevision(),
                        fixture.identity().catalogSemanticFingerprintSha256(), "c".repeat(64),
                        fixture.identity().policyAuthorityToken());
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.Authority.freeze(
                        attached, driftIdentity, fixture.dimensions(), fixture.orientedFingerprint()),
                "resolver receipt rejects identity drift");
    }

    private static void checkSequenceAwareResolverFixture(
            VanillaPlacementRecipeResolver resolver) {
        VanillaPlacementRecipeResolver.SequencePreviewFixture fixture =
                resolver.sequenceAwarePreviewFixture().orElseThrow(
                        () -> new AssertionError("sequence-aware resolver fixture unavailable"));
        require(fixture.issuedAgainstEmptyLiveSupport(),
                "ordered enchanting actions admit against projected support without world mutation");
        require(fixture.invalidPlanRejected(),
                "sequence-aware admission rejects a support outside the frozen projection");
        require(fixture.typedProjectionRejected(),
                "typed host/crop routes never use projected support");
        require(fixture.frozenTargetClearAccepted(),
                "ordinary admission must use frozen AIR target plus exact live support after clear");
        require(fixture.previewUsedExecutionOrder(),
                "resolver preview must consume actions in bottom-up runtime order");
        require(fixture.receiptRetainedCanonicalOrder(),
                "bottom-up preview must retain canonical receipt order and digest authority");
    }

    private static void checkOffTargetPlacementPreview(
            VanillaPlacementRecipeResolver resolver) {
        require(resolver.offTargetPlacementPreviewRejectedFixture(),
                "placement preview rejects an exact state produced at the wrong target");
    }

    private static void checkApprovedCropAuthorityFixture(
            VanillaPlacementRecipeResolver resolver) {
        VanillaPlacementRecipeResolver.ApprovedCropAuthorityFixture fixture =
                resolver.approvedCropAuthorityFixture().orElseThrow(
                        () -> new AssertionError("approved crop authority fixture unavailable"));
        require(fixture.authority() != null
                        && fixture.authority().operationId() != null
                        && fixture.authority().siteAuthorityDigest().matches("[0-9a-f]{64}")
                        && fixture.authority().pristineItemKey().resourceId()
                        .equals("minecraft:wheat_seeds"),
                "crop authority binds operation, site, and exact pristine resource");
        require(fixture.taggedRejected() && fixture.countedRejected()
                        && fixture.targetRejected() && fixture.operationMismatchRejected(),
                "crop authority rejects tagged, counted, target-drifted, and cross-operation proof");
        require(java.util.Arrays.stream(
                        VanillaPlacementRecipeResolver.CropOperatorAuthority.class
                                .getDeclaredConstructors())
                        .allMatch(constructor -> !java.lang.reflect.Modifier.isPublic(
                                constructor.getModifiers())),
                "crop authority cannot be caller-constructed");
    }

    private static void checkApprovedCompoundCauldronFixture(
            VanillaPlacementRecipeResolver resolver) {
        VanillaPlacementRecipeResolver.ApprovedCompoundCauldronFixture fixture =
                resolver.approvedCompoundCauldronFixture().orElseThrow(
                        () -> new AssertionError("approved compound cauldron fixture unavailable"));
        require(fixture.canonicalSequences(),
                "water cauldron levels one through three freeze canonical per-step sequences");
        require(fixture.canonicalResumeStates(),
                "compound cauldron resume derives only exact canonical remaining actions");
        require(fixture.exactInputsAndReturns() && fixture.foreignRejected(),
                "compound cauldron seals exact inputs, return containers, and foreign-state denial");
        require(fixture.prestateClearReceiptAccepted(),
                "compound cauldron receipt survives a frozen ordinary-terrain clear authority");
        require(VanillaPlacementRecipeResolver.compoundCauldronStepSafe(
                        Blocks.AIR.defaultBlockState(),
                        fixture.levelOneFromAir().nextStep().orElseThrow())
                        && VanillaPlacementRecipeResolver.compoundCauldronStepSafe(
                        Blocks.CAULDRON.defaultBlockState(),
                        fixture.levelOneHostResume().nextStep().orElseThrow())
                        && !VanillaPlacementRecipeResolver.compoundCauldronStepSafe(
                        Blocks.LAVA_CAULDRON.defaultBlockState(),
                        fixture.levelOneHostResume().nextStep().orElseThrow()),
                "compound footprint gate accepts AIR/host progress and rejects foreign state");
    }

    private static void checkFrozenExecutionAndInputDemand(
            VanillaPlacementRecipeResolver resolver) {
        BlockPos target = new BlockPos(2, 64, 2);
        VanillaPlacementRecipeResolver.InteractionPlan geometry =
                new VanillaPlacementRecipeResolver.InteractionPlan(target, target, Direction.UP,
                        Vec3.atCenterOf(target), 0.0F, 0.0F, false, List.of(target));
        VanillaPlacementRecipeResolver.HostInteractionPlan potted =
                new VanillaPlacementRecipeResolver.HostInteractionPlan(
                        geometry,
                        new VanillaPlacementRecipeResolver.PottedInsertPlan(
                                target, Blocks.FLOWER_POT.defaultBlockState(),
                                Blocks.POTTED_OAK_SAPLING.defaultBlockState(),
                                Blocks.OAK_SAPLING.asItem(), 1, true),
                        null, null, "verify.reconcile.potted_insert.receipt_v2");
        VanillaPlacementRecipeResolver.PlacementExecutionView pottedView =
                resolver.frozenExecutionView(geometry.withHostHandoff(potted),
                        Blocks.POTTED_OAK_SAPLING.defaultBlockState(),
                        Blocks.FLOWER_POT.defaultBlockState()).orElseThrow();
        require(pottedView.nextInput().getItem() == Blocks.OAK_SAPLING.asItem()
                        && pottedView.expectedAfter().equals(Blocks.POTTED_OAK_SAPLING.defaultBlockState())
                        && pottedView.remainingInputUnits() == 1,
                "potted frozen execution input and expected state");
        require(resolver.frozenExecutionView(geometry.withHostHandoff(potted),
                        Blocks.POTTED_OAK_SAPLING.defaultBlockState(), Blocks.CAULDRON.defaultBlockState())
                        .isEmpty(), "potted foreign state fails closed");
        SchematicScaffoldFeasibility.ActionPlan typedAction =
                new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.POTTED_OAK_SAPLING.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(target, Direction.UP),
                        geometry.withHostHandoff(potted), List.of(target), true);
        SchematicBuildSiteSelector.Selection typedSelection = new SchematicBuildSiteSelector.Selection(
                SchematicBuildSiteSelector.Status.SELECTED, target, "NORTH", null, 1,
                SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(List.of(typedAction)));
        SchematicBuildSiteSelectionCodec.Authority typedAuthority =
                SchematicBuildSiteSelectionCodec.Authority.freeze(
                        typedSelection,
                        new SchematicBuildSiteSelectionCodec.Identity(
                                "typed@1:" + "a".repeat(64), 1, "a".repeat(64),
                                "b".repeat(64), resolver.loadedPolicyAuthoritySha256().orElseThrow()),
                        new SchematicBlueprint.Dimensions(1, 1, 1), "c".repeat(64));
        SchematicBuildSiteSelectionCodec.Authority typedRestored =
                SchematicBuildSiteSelectionCodec.decode(
                        SchematicBuildSiteSelectionCodec.encode(typedAuthority));
        require(typedRestored.selection().scaffoldPlan().selectedAction().interactionPlan()
                        .hostHandoff().isPotted(),
                "typed host handoff round-trips through site authority codec");
        require(typedRestored.selection().equals(typedSelection)
                        && typedRestored.selection().hashCode() == typedSelection.hashCode(),
                "typed host handoff round-trip retains Selection value identity");
        byte[] typedDigestTamper = SchematicBuildSiteSelectionCodec.encode(typedAuthority);
        typedDigestTamper[typedDigestTamper.length - 1] ^= 1;
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.decode(typedDigestTamper),
                "typed host handoff digest tamper fails closed");
        SchematicScaffoldFeasibility.ActionPlan typedDesiredDrift =
                new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.POTTED_BIRCH_SAPLING.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(target, Direction.UP),
                        geometry.withHostHandoff(potted), List.of(target), true);
        SchematicBuildSiteSelector.Selection typedDesiredDriftSelection =
                new SchematicBuildSiteSelector.Selection(
                        SchematicBuildSiteSelector.Status.SELECTED, target, "NORTH", null, 1,
                        SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                                List.of(typedDesiredDrift)));
        expectRuntimeFailure(() -> SchematicBuildSiteSelectionCodec.Authority.freeze(
                        typedDesiredDriftSelection,
                        new SchematicBuildSiteSelectionCodec.Identity(
                                "typed@1:" + "a".repeat(64), 1, "a".repeat(64),
                                "b".repeat(64), resolver.loadedPolicyAuthoritySha256().orElseThrow()),
                        new SchematicBlueprint.Dimensions(1, 1, 1), "c".repeat(64)),
                "typed handoff desired-state drift fails closed");

        BlockState waterOne = Blocks.WATER_CAULDRON.defaultBlockState()
                .setValue(LayeredCauldronBlock.LEVEL, 1);
        VanillaPlacementRecipeResolver.ApprovedCompoundCauldronFixture compoundFixture =
                resolver.approvedCompoundCauldronFixture().orElseThrow();
        VanillaPlacementRecipeResolver.CompoundCauldronPlan compound =
                compoundFixture.levelOneFromAir();
        VanillaPlacementRecipeResolver.InteractionPlan compoundGeometry =
                new VanillaPlacementRecipeResolver.InteractionPlan(
                        compound.target(), compound.target(), Direction.UP,
                        Vec3.atCenterOf(compound.target()), 0.0F, 0.0F, false,
                        List.of(compound.target()));
        VanillaPlacementRecipeResolver.HostInteractionPlan compoundHost =
                new VanillaPlacementRecipeResolver.HostInteractionPlan(
                        compoundGeometry, null, null, null, null, compound,
                        "verify.reconcile.cauldron_water.receipt_v2");
        VanillaPlacementRecipeResolver.PlacementExecutionView compoundView =
                resolver.frozenExecutionView(compoundGeometry.withHostHandoff(compoundHost), waterOne,
                        Blocks.AIR.defaultBlockState()).orElseThrow();
        require(compoundView.nextInput().getItem() == Items.CAULDRON
                        && compoundView.remainingInputUnits() == 2,
                "compound frozen host step and remaining demand");
        VanillaPlacementRecipeResolver.InteractionPlan compoundFrozenInteraction =
                compoundGeometry.withHostHandoff(compoundHost);
        VanillaPlacementRecipeResolver.InteractionPlan compoundResumedInteraction =
                resolver.resumeFrozenCompoundInteraction(compoundFrozenInteraction,
                        Blocks.CAULDRON.defaultBlockState()).orElseThrow();
        require(resolver.resumeFrozenCompoundInteraction(compoundFrozenInteraction, waterOne).isEmpty(),
                "compound resume rejects a skipped intermediate state");
        VanillaPlacementRecipeResolver.PlacementExecutionView compoundResume =
                resolver.frozenExecutionView(compoundResumedInteraction, waterOne,
                        Blocks.CAULDRON.defaultBlockState()).orElseThrow();
        require(compoundResume.nextInput().getItem() == Items.POTION
                        && compoundResume.nextInput()
                                .getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY)
                                .is(Potions.WATER)
                        && compoundResume.outputContainer() == Items.GLASS_BOTTLE
                        && compoundResume.remainingInputUnits() == 1,
                "compound resume returns exact bottle and next potion");
        VanillaPlacementRecipeResolver.PlacementInputDemand demand = compoundFixture.admissionDemand();
        require(demand.totalInputUnits() == 2 && demand.inputs().size() == 2
                        && demand.inputs().get(0).getItem() == Items.CAULDRON
                        && demand.inputs().get(1).getItem() == Items.POTION,
                "compound AIR admission demand includes host and fill");

        VanillaPlacementRecipeResolver.CauldronActionPlan action =
                VanillaPlacementRecipeResolver.cauldronActionPlan(waterOne,
                        Blocks.CAULDRON.defaultBlockState()).orElseThrow();
        VanillaPlacementRecipeResolver.HostInteractionPlan cauldronHost =
                new VanillaPlacementRecipeResolver.HostInteractionPlan(geometry, null,
                        new VanillaPlacementRecipeResolver.CauldronInteractionPlan(
                                target, action, Items.POTION, true), null,
                        "verify.reconcile.cauldron_water.receipt_v2");
        require(resolver.frozenExecutionView(geometry.withHostHandoff(cauldronHost), waterOne,
                        Blocks.CAULDRON.defaultBlockState()).orElseThrow().outputContainer()
                        == Items.GLASS_BOTTLE, "typed cauldron returns glass bottle");

        VanillaPlacementRecipeResolver.FluidSourcePlan fluid =
                new VanillaPlacementRecipeResolver.FluidSourcePlan(target,
                        Blocks.AIR.defaultBlockState(), Blocks.WATER.defaultBlockState(),
                        Items.WATER_BUCKET,
                        new VanillaPlacementRecipeResolver.ActionTransfer(
                                "minecraft:water_bucket", 1, "minecraft:bucket", 1),
                        List.of(target), true);
        VanillaPlacementRecipeResolver.HostInteractionPlan fluidHost =
                new VanillaPlacementRecipeResolver.HostInteractionPlan(geometry, null, null, fluid,
                        "verify.reconcile.fluid_source.receipt_v2");
        require(resolver.frozenExecutionView(geometry.withHostHandoff(fluidHost),
                        Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState()).orElseThrow()
                        .outputContainer() == Items.BUCKET,
                "typed fluid returns empty bucket");

        VanillaPlacementRecipeResolver.ApprovedCropAuthorityFixture cropFixture =
                resolver.approvedCropAuthorityFixture().orElseThrow();
        BlockState cropDesired = Blocks.WHEAT.defaultBlockState()
                .setValue(net.minecraft.world.level.block.CropBlock.AGE, 7);
        VanillaPlacementRecipeResolver.CropOperatorMutationPlan crop = cropFixture.mutationPlan();
        VanillaPlacementRecipeResolver.CropOperatorMutationPlan restoredCrop =
                VanillaPlacementRecipeResolver.rehydrateCropOperatorMutationPlan(
                        crop.target(), crop.desiredState(), crop.expectedObserved(),
                        crop.mutationFootprint(), crop.operationId(), crop.siteAuthorityDigest(),
                        crop.policyAuthorityToken(), crop.pristineItemKey(),
                        crop.authorityContract().contractId(), crop.authorization(), crop.debitUnits(),
                        crop.freeBuilding()).orElseThrow();
        require(restoredCrop.equals(crop) && restoredCrop.hashCode() == crop.hashCode(),
                "crop handoff rehydration retains value identity");
        VanillaPlacementRecipeResolver.InteractionPlan cropGeometry =
                new VanillaPlacementRecipeResolver.InteractionPlan(crop.target(), crop.target(),
                        Direction.UP, Vec3.atCenterOf(crop.target()), 0.0F, 0.0F, false,
                        List.of(crop.target()));
        VanillaPlacementRecipeResolver.PlacementExecutionView cropView =
                resolver.frozenExecutionView(cropGeometry.withHostHandoff(
                                new VanillaPlacementRecipeResolver.HostInteractionPlan(
                                        cropGeometry, null, null, null, crop, null,
                                        crop.authorityContract().reconciliationVerifier())),
                        cropDesired, Blocks.AIR.defaultBlockState()).orElseThrow();
        require(cropView.nextInput().getItem() == Items.WHEAT_SEEDS
                        && cropView.remainingInputUnits() == 0,
                "typed crop carries pristine authority input without debit");
    }

    private static void expectRuntimeFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void checkContainerTransfers() {
        BlockState empty = Blocks.CAULDRON.defaultBlockState();
        BlockState waterOne = Blocks.WATER_CAULDRON.defaultBlockState()
                .setValue(LayeredCauldronBlock.LEVEL, 1);
        BlockState waterTwo = waterOne.setValue(LayeredCauldronBlock.LEVEL, 2);
        BlockState waterThree = waterOne.setValue(LayeredCauldronBlock.LEVEL, 3);
        for (int level = 1; level <= 3; level++) {
            VanillaPlacementPolicy.Contract contract = VanillaPlacementRecipeResolver.policyContract(
                    "recipe.water_cauldron.level" + level + ".v2").orElseThrow();
            require(contract.exactCost().itemId().equals(
                            level < 3 ? "minecraft:potion" : "minecraft:water_bucket")
                            && contract.exactCost().count() == 1
                            && contract.actionSequence().size() == 1
                            && contract.prerequisites().contains(level < 3
                                    ? "returned_container_glass_bottle" : "returned_container_bucket"),
                    "water cauldron packaged level contract " + level);
            if (level < 3) {
                require(contract.prerequisites().contains("input_variant_water_potion"),
                        "water cauldron potion variant contract " + level);
            }
        }
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(waterThree, empty).orElseThrow()
                        .inputItemId().equals("minecraft:water_bucket"),
                "water bucket fills level three");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(waterOne, empty).orElseThrow()
                        .outputItemId().equals("minecraft:glass_bottle")
                        && VanillaPlacementRecipeResolver.cauldronActionTransfer(waterOne, empty)
                                .orElseThrow().inputVariant().equals("water_potion"),
                "water potion returns glass bottle");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(waterTwo, waterOne).orElseThrow()
                        .inputItemId().equals("minecraft:potion"),
                "water level increment is one potion action");
         require(VanillaPlacementRecipeResolver.cauldronActionTransfer(waterThree, waterOne)
                                 .orElseThrow().inputItemId().equals("minecraft:water_bucket"),
                 "water bucket fills any lower water level directly");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(waterThree, waterTwo)
                                .orElseThrow().inputItemId().equals("minecraft:water_bucket"),
                "water bucket tops up a lower water cauldron");
        require(VanillaPlacementRecipeResolver.nextActionState(waterThree, waterOne).orElseThrow()
                        .getValue(LayeredCauldronBlock.LEVEL) == 3,
                "water bucket tops up directly to the full level");
        require(VanillaPlacementRecipeResolver.nextActionState(waterTwo, empty).orElseThrow()
                        .getValue(LayeredCauldronBlock.LEVEL) == 1,
                "water potion progress starts at level one");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(
                        Blocks.LAVA_CAULDRON.defaultBlockState(), empty).orElseThrow()
                        .outputItemId().equals("minecraft:bucket"),
                "lava bucket returns empty bucket");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(
                        Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                                .setValue(LayeredCauldronBlock.LEVEL, 3), empty).orElseThrow()
                        .inputItemId().equals("minecraft:powder_snow_bucket"),
                "powder snow bucket fills level three");
        BlockState powderOne = Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                .setValue(LayeredCauldronBlock.LEVEL, 1);
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(powderOne, empty).isEmpty(),
                "powder snow partial level is not overclaimed");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(
                                Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                                        .setValue(LayeredCauldronBlock.LEVEL, 3), powderOne)
                        .orElseThrow().inputItemId().equals("minecraft:powder_snow_bucket"),
                "powder snow bucket tops up a lower powder-snow cauldron");
        require(VanillaPlacementRecipeResolver.cauldronDrainActionPlan(waterOne).orElseThrow()
                        .resultingState().getBlock() == Blocks.CAULDRON
                        && VanillaPlacementRecipeResolver.cauldronDrainActionPlan(waterOne)
                                .orElseThrow().transfer().outputItemId().equals("minecraft:potion")
                        && VanillaPlacementRecipeResolver.cauldronDrainActionPlan(waterOne)
                                .orElseThrow().transfer().outputVariant().equals("water_potion"),
                "water bottle drain returns water potion at level zero");
        require(VanillaPlacementRecipeResolver.cauldronDrainActionPlan(waterThree,
                                new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BUCKET))
                        .orElseThrow().transfer().outputItemId().equals("minecraft:water_bucket"),
                "full water cauldron bucket drain returns water bucket");
        require(VanillaPlacementRecipeResolver.cauldronDrainActionPlan(
                        Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                                .setValue(LayeredCauldronBlock.LEVEL, 3)).orElseThrow()
                        .transfer().outputItemId().equals("minecraft:powder_snow_bucket"),
                "powder snow cauldron drain returns powder snow bucket");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(
                                waterThree, Blocks.LAVA_CAULDRON.defaultBlockState()).isEmpty(),
                "foreign cauldron family cannot use water fill shortcut");
        require(VanillaPlacementRecipeResolver.cauldronActionTransfer(
                                Blocks.LAVA_CAULDRON.defaultBlockState(), waterOne).isEmpty(),
                "water cauldron cannot use lava fill shortcut");
    }

    private static void checkTypedExecutorContracts() {
        ItemStack waterPotion = new ItemStack(Items.POTION, 2);
        waterPotion.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
        ItemStack plainPotion = new ItemStack(Items.POTION, 3);
        require(PlaceSchematicUnitTask.exactStackCount(
                        List.of(waterPotion, plainPotion), waterPotion) == 2,
                "executor counts exact potion variant only");
        ItemStack waterBucket = new ItemStack(Items.WATER_BUCKET);
        ItemStack emptyBucket = new ItemStack(Items.BUCKET);
        require(PlaceSchematicUnitTask.canInsertExact(
                        List.of(new ItemStack(Items.WATER_BUCKET)), waterBucket,
                        emptyBucket, true, 64),
                "survival debit frees exact returned-container slot");
        require(!PlaceSchematicUnitTask.canInsertExact(
                        List.of(new ItemStack(Items.WATER_BUCKET)), waterBucket,
                        emptyBucket, false, 64),
                "free-building output still requires returned-container capacity");
        require(!PlaceSchematicUnitTask.canInsertExact(
                        List.of(new ItemStack(Items.BUCKET, 64)), waterBucket,
                        emptyBucket, false, 64),
                "full returned-container inventory fails closed");
        ItemStack originalBuckets = new ItemStack(Items.BUCKET, 2);
        ItemStack mergedReturn = new ItemStack(Items.BUCKET, 3);
        require(PlaceSchematicUnitTask.finalFreeBuildingHand(
                        originalBuckets, mergedReturn, true) == mergedReturn
                        && PlaceSchematicUnitTask.finalFreeBuildingHand(
                        originalBuckets, mergedReturn, true).getCount() == 3
                        && PlaceSchematicUnitTask.finalFreeBuildingHand(
                        originalBuckets, ItemStack.EMPTY, false).getCount() == 2,
                "free-building final restoration preserves a returned-container hand merge");
        require(PlaceSchematicUnitTask.cauldronEmptySound(Items.POTION) == SoundEvents.BOTTLE_EMPTY
                        && PlaceSchematicUnitTask.cauldronEmptySound(Items.WATER_BUCKET)
                                == SoundEvents.BUCKET_EMPTY
                        && PlaceSchematicUnitTask.cauldronEmptySound(Items.LAVA_BUCKET)
                                == SoundEvents.BUCKET_EMPTY_LAVA
                        && PlaceSchematicUnitTask.cauldronEmptySound(Items.POWDER_SNOW_BUCKET)
                                == SoundEvents.BUCKET_EMPTY_POWDER_SNOW,
                "typed cauldron actions retain vanilla empty sounds");
        try {
            require(DispensibleContainerItem.class.getMethod("emptyContents", Player.class,
                            Level.class, BlockPos.class, net.minecraft.world.phys.BlockHitResult.class)
                            != null
                            && DispensibleContainerItem.class.getMethod("checkExtraContent", Player.class,
                            Level.class, ItemStack.class, BlockPos.class) != null,
                    "typed fluid executor exposes both vanilla container seams");
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError("typed fluid executor API seam unavailable", unavailable);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
