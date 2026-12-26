package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.MaterialAcquisition;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.pathing.movement.MovementStatus;
import com.player2.playerengine.automaton.api.utils.BetterBlockPos;
import com.player2.playerengine.automaton.api.utils.PathCalculationResult;
import com.player2.playerengine.automaton.api.utils.RotationUtils;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.pathing.calc.AStarPathFinder;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.Movement;
import com.player2.playerengine.automaton.pathing.movement.MovementState;
import com.player2.playerengine.automaton.pathing.movement.movements.MovementAscend;
import com.player2.playerengine.automaton.pathing.movement.movements.MovementDescend;
import com.player2.playerengine.automaton.pathing.movement.movements.MovementPillar;
import com.player2.playerengine.automaton.pathing.movement.movements.MovementTraverse;
import com.player2.playerengine.automaton.process.BuilderProcess;
import com.player2.playerengine.automaton.process.MineProcess;
import com.player2.playerengine.automaton.utils.BlockStateInterface;
import com.player2.playerengine.automaton.utils.InputOverrideHandler;
import com.player2.playerengine.automaton.utils.pathing.Favoring;
import com.player2.playerengine.automaton.utils.pathing.MutableMoveResult;
import com.player2.playerengine.structureprotection.MadeBlocks;
import com.player2.playerengine.tasks.agentic.MineRouteGameTests.Site;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.CustomBaritoneGoalTask;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.tasks.movement.GetToEntityTask;
import com.player2.playerengine.trackers.TrackerManager;
import com.player2.playerengine.util.time.TimerGame;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** She doesn't dig through what somebody built, also where the mod never saw anybody build. */
public final class MadeBlocksGameTests implements FabricGameTest {
    private static final BlockPos OTHER_ROOM = new BlockPos(5, 1, 3);

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aBuildIsNoWayThrough(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            for (Block natural : new Block[]{Blocks.DIRT, Blocks.COBBLESTONE, Blocks.OAK_LOG, Blocks.SANDSTONE, Blocks.MELON}) {
                close(site, natural);
                check(reaches(site), "no way through " + natural);
            }
            for (Block made : new Block[]{Blocks.OAK_PLANKS, Blocks.GLASS, Blocks.BRICKS, Blocks.WHITE_WOOL, Blocks.OAK_STAIRS,
                    Blocks.STONE_BRICKS, Blocks.POLISHED_ANDESITE, Blocks.CHEST, Blocks.BOOKSHELF, Blocks.OAK_FENCE,
                    Blocks.GLASS_PANE, Blocks.CRAFTING_TABLE, Blocks.REDSTONE_LAMP, Blocks.SEA_LANTERN}) {
                close(site, made);
                check(!reaches(site), "a way through " + made);
                check(site.probe().noRoute(), "the mine doesn't say no route: " + made + " " + site.probe());
            }
            var respect = site.baritone().settings().respectStructuresEnabled;
            respect.set(false);
            check(reaches(site), "the setting that turns the protection off has no effect");
            respect.set(true);

            site.set(new BlockPos(4, 1, 6), Blocks.AIR);
            site.set(new BlockPos(4, 2, 6), Blocks.AIR);
            check(reaches(site), "no way around");
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheStillOpensDoorsAndGates(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            door(helper, site, Blocks.OAK_DOOR);
            check(reaches(site), "no way through a door");
            door(helper, site, Blocks.IRON_DOOR);
            check(!reaches(site), "a way through a closed iron door");
            openDoor(helper, site);
            check(reaches(site), "no way through an open iron door");
            close(site, Blocks.AIR);
            site.set(MineRouteGameTests.PASSAGE.get(0), Blocks.OAK_FENCE_GATE);
            check(reaches(site), "no way through a gate");
        }
        helper.succeed();
    }

    /** The stone behind a torch isn't made by anybody, but the torch would fall off. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void whatHangsOnABlockKeepsIt(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos dug = MineRouteGameTests.PASSAGE.get(1), behind = dug.east(), before = dug.west(), over = dug.above();
            close(site, Blocks.DIRT);
            var torch = Blocks.WALL_TORCH.defaultBlockState();
            var ladder = Blocks.LADDER.defaultBlockState();
            keeps(helper, site, behind, torch.setValue(WallTorchBlock.FACING, Direction.EAST));
            keeps(helper, site, before, torch.setValue(WallTorchBlock.FACING, Direction.WEST));
            keeps(helper, site, behind, ladder.setValue(LadderBlock.FACING, Direction.EAST));
            for (Block standing : new Block[]{Blocks.POWERED_RAIL, Blocks.TORCH, Blocks.REDSTONE_WIRE, Blocks.OAK_DOOR,
                    Blocks.WHITE_CARPET, Blocks.STONE_PRESSURE_PLATE, Blocks.SCAFFOLDING, Blocks.ANVIL, Blocks.WHITE_CONCRETE_POWDER}) {
                keeps(helper, site, over, standing.defaultBlockState());
            }

            // Hanging on another block, or on nothing that she digs, it is in nobody's way.
            site.set(behind.north(), Blocks.STONE);
            helper.getLevel().setBlock(site.at(behind), torch.setValue(WallTorchBlock.FACING, Direction.SOUTH), 18);
            check(reaches(site), "a torch beside her tunnel stops her");
            site.set(over, Blocks.CHEST);
            check(reaches(site), "a chest over her tunnel stops her");
            site.set(over, Blocks.BEDROCK);
            site.set(behind, Blocks.AIR);
            site.set(behind.north(), Blocks.AIR);
            close(site, Blocks.AIR);
            helper.getLevel().setBlock(site.at(MineRouteGameTests.PASSAGE.get(0)), Blocks.TORCH.defaultBlockState(), 18);
            check(reaches(site), "no way past a torch in a tunnel");

            // The block that she was told to mine.
            BlockPos ore = MineRouteGameTests.ORE;
            helper.getLevel().setBlock(site.at(ore.west()), torch.setValue(WallTorchBlock.FACING, Direction.WEST), 18);
            var context = new CalculationContext(site.baritone());
            check(context.mustStay(site.at(ore)), "ore behind a torch counts as free");
            check(MineProcess.plausibleToBreak(context, site.at(ore)), "the ore can't be mined at all");
            BuilderProcess builder = site.baritone().getBuilderProcess();
            builder.clearArea(site.at(ore), site.at(ore));
            check(!builder.new BuilderCalculationContext().mustStay(site.at(ore)), "the job at the ore may not break it");
            builder.onLostControl();
        }
        helper.succeed();
    }

    /** Dirt for a bridge doesn't come from under a rail. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void noPathMaterialFromUnderARail(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            var support = new MinePathMaterialTask(null, site.at(MineRouteGameTests.ORE), site.at(MineRouteGameTests.START), 16.0,
                    System.currentTimeMillis() + 60_000L, 64, Set.of(),
                    new MaterialAcquisition(4, 4, 0, 0, 0, System.currentTimeMillis(), false, null), null, () -> true);
            support.controller = site.controller();
            var safe = MinePathMaterialTask.class.getDeclaredMethod("safeSource", BlockPos.class);
            safe.setAccessible(true);
            BlockPos dirt = new BlockPos(2, 1, 5);
            site.set(dirt, Blocks.DIRT);
            check((boolean) safe.invoke(support, site.at(dirt)), "loose dirt is refused");
            helper.getLevel().setBlock(site.at(dirt.above()), Blocks.POWERED_RAIL.defaultBlockState(), 18);
            check(!(boolean) safe.invoke(support, site.at(dirt)), "takes the dirt from under a rail");
        }
        helper.succeed();
    }

    /** What is on the list stays where she puts it: then she would shut herself in. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void madeBlocksAreNoPathMaterial(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            var behaviour = site.baritone().getInventoryBehavior();
            site.baritone().bsi = new BlockStateInterface(site.baritone().getEntityContext());
            for (var item : new Item[]{Items.STONE_BRICKS, Items.NETHER_BRICKS, Items.DIRT}) {
                site.body.getLivingInventory().setItem(0, new ItemStack(item, 16));
                boolean usable = item == Items.DIRT;
                check(behaviour.hasGenericThrowaway() == usable, "stock: " + item);
                check(MinePathMaterialProbe.eligible(site.controller(), new ItemStack(item)) == usable, "the mine's stock: " + item);
                BlockPos at = site.at(MineRouteGameTests.START);
                check(behaviour.selectThrowawayForLocation(false, at.getX(), at.getY(), at.getZ()) == usable, "placing: " + item);
            }
        }
        helper.succeed();
    }

    /** Village doors often stand a step above or below the way. A door that she doesn't open would shut her out for good. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheOpensADoorOnAStep(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos step = MineRouteGameTests.START.offset(1, 0, 0);
            site.set(step, Blocks.DIRT);
            BlockPos high = step.above(), low = MineRouteGameTests.START;
            var upperRoom = new BetterBlockPos(site.at(high));
            var lowerRoom = new BetterBlockPos(site.at(low));
            opens(helper, site, high, Direction.EAST, new MovementAscend(site.baritone(), lowerRoom, upperRoom));
            site.set(high, Blocks.AIR);
            site.set(high.above(), Blocks.AIR);
            site.body.moveTo(upperRoom.x + 0.5, upperRoom.y, upperRoom.z + 0.5, 0.0F, 0.0F);
            opens(helper, site, low, Direction.WEST, new MovementDescend(site.baritone(), upperRoom, lowerRoom));
        }
        helper.succeed();
    }

    private static void opens(GameTestHelper helper, Site site, BlockPos door, Direction facing, Movement step) {
        for (boolean open : new boolean[]{true, false}) {
            var lower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, facing).setValue(DoorBlock.OPEN, open);
            helper.getLevel().setBlock(site.at(door), lower, 18);
            helper.getLevel().setBlock(site.at(door.above()), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 18);
            MovementState state = step.updateState(new MovementState().setStatus(MovementStatus.RUNNING));
            state.getTarget().getRotation().ifPresent(look -> {
                site.body.setYRot(look.getYaw());
                site.body.setXRot(look.getPitch());
            });
            state = step.updateState(new MovementState().setStatus(MovementStatus.RUNNING));
            boolean clicks = state.getInputStates().getOrDefault(Input.CLICK_RIGHT, false);
            check(clicks != open, step.getClass().getSimpleName() + (open ? " clicks on an open door" : " doesn't open the door"));
        }
    }

    /** What she opened she closes, also a gate, and also when her path ends there. What a player left open stays open. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheClosesWhatSheOpened(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos way = MineRouteGameTests.START.east();
            var from = new BetterBlockPos(site.at(MineRouteGameTests.START));
            var gate = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.EAST);
            var door = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
            for (BlockState closed : new BlockState[]{gate, door}) {
                String what = closed.getBlock().toString();
                Predicate<Boolean> closes = closedByNow -> {
                    for (int i = 0; i < 25; i++) site.baritone().getPathingBehavior().onTickServer();
                    return helper.getLevel().getBlockState(site.at(way)).getValue(BlockStateProperties.OPEN) != closedByNow;
                };
                Runnable reachesIt = () -> new MovementTraverse(site.baritone(), from, new BetterBlockPos(site.at(way)))
                        .updateState(new MovementState().setStatus(MovementStatus.RUNNING));
                stands(helper, site, way, closed);
                reachesIt.run();
                stands(helper, site, way, closed.setValue(BlockStateProperties.OPEN, true));
                var sheep = EntityType.SHEEP.create(helper.getLevel());
                Vec3 inIt = Vec3.atBottomCenterOf(site.at(way));
                sheep.moveTo(inIt.x, inIt.y, inIt.z);
                helper.getLevel().addFreshEntity(sheep);
                check(closes.test(false), "closed on a sheep: " + what);
                sheep.discard();
                check(closes.test(true), "stays open behind her: " + what);

                stands(helper, site, way, closed.setValue(BlockStateProperties.OPEN, true));
                reachesIt.run();
                check(closes.test(false), "closes what was open when she came: " + what);

                stands(helper, site, way, closed);
                reachesIt.run();
                stands(helper, site, way, closed.setValue(BlockStateProperties.OPEN, true).setValue(BlockStateProperties.POWERED, true));
                check(closes.test(false), "closes what redstone holds open: " + what);
            }
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void herHandOpensAGate(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos way = MineRouteGameTests.START.east();
            BlockPos at = site.at(way);
            site.body.setYRot(-90.0F);
            for (Direction facing : new Direction[]{Direction.EAST, Direction.WEST}) {
                stands(helper, site, way, Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, facing));
                for (boolean open : new boolean[]{true, false}) {
                    site.body.getInteractionManager().interactBlock(site.body, helper.getLevel(), ItemStack.EMPTY, InteractionHand.MAIN_HAND,
                            new BlockHitResult(Vec3.atCenterOf(at), Direction.WEST, at, false));
                    BlockState now = helper.getLevel().getBlockState(at);
                    check(now.getValue(FenceGateBlock.OPEN) == open, "a click leaves the gate " + (open ? "closed" : "open"));
                    check(now.getValue(FenceGateBlock.FACING) == Direction.EAST || !open, "the gate swings into her face");
                }
            }
        }
        helper.succeed();
    }

    /** In a booth with an iron door. The order goes on for good, so she has to say what is wrong. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheSaysThatSheIsShutIn(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            booth(helper, site);
            BlockPos goal = site.at(OTHER_ROOM);
            var sheep = EntityType.SHEEP.create(helper.getLevel());
            sheep.moveTo(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5);
            for (Task order : new Task[]{new GetToBlockTask(goal), new GetToEntityTask(sheep, 1.0)}) {
                var wanders = order.getClass() == GetToBlockTask.class ? CustomBaritoneGoalTask.class : GetToEntityTask.class;
                var field = wanders.getDeclaredField("wanderTask");
                field.setAccessible(true);
                Task gaveUp = (Task) field.get(order);
                site.controller().runUserTask(order);
                boolean tried = false;
                for (int tick = 0; tick < 40 * 20 && !tried; tick++) {
                    tick(site);
                    tried = gaveUp.isActive();
                }
                check(tried, order + " shimmies for good beside a door");
                site.controller().runUserTask(new Waits());
            }
            check(site.body.said.stream().anyMatch(line -> line.getContents() instanceof TranslatableContents text
                    && text.getKey().equals("message.playerengine.path.no_route")), "she says nothing: " + site.body.said);
        }
        helper.succeed();
    }

    /** Beside her owner, with a door next to her, she is where she should be. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aDoorBesideHerIsNoTrouble(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            stands(helper, site, MineRouteGameTests.START.east(), Blocks.OAK_DOOR.defaultBlockState());
            var sheep = EntityType.SHEEP.create(helper.getLevel());
            sheep.moveTo(site.body.getX(), site.body.getY(), site.body.getZ() + 2.0);
            GetToEntityTask follow = new GetToEntityTask(sheep, 3.0);
            site.controller().runUserTask(follow);
            var sub = Task.class.getDeclaredField("sub");
            sub.setAccessible(true);
            for (int tick = 0; tick < 30 * 20; tick++) {
                tick(site);
                check(sub.get(follow) == null, "she is there, and tries " + sub.get(follow) + " after " + tick + " ticks");
            }
        }
        helper.succeed();
    }

    /** Nine health and an angry zombie: the way out that she found stays hers from tick to tick, attacks on or off. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void sheKeepsRunning(GameTestHelper helper) throws Exception {
        for (boolean attacks : new boolean[]{false, true}) {
            try (Site site = new Site(helper)) {
                for (int z = 1; z < 7; z++) for (int y = 1; y < 4; y++) site.set(new BlockPos(4, y, z), Blocks.AIR);
                site.body.controller.setAttackHostiles(attacks);
                site.body.setHealth(9.0F);
                if (!attacks) site.body.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD)); // with attacks on she fights behind it
                var zombie = EntityType.ZOMBIE.create(helper.getLevel());
                zombie.setNoAi(true);
                zombie.setPersistenceRequired();
                // In one corner, with the other corner free: a search takes no way of less than 5 blocks.
                // 30 blocks from a zombie is nowhere in this room, so she gets that corner as her goal.
                var goal = CustomBaritoneGoalTask.class.getDeclaredField("cachedGoal");
                goal.setAccessible(true);
                var otherCorner = new GoalBlock(site.at(new BlockPos(6, 1, 6)));
                BlockPos corner = site.at(new BlockPos(1, 1, 1));
                zombie.moveTo(corner.getX() + 0.5, corner.getY(), corner.getZ() + 0.5, 0.0F, 0.0F);
                site.body.moveTo(corner.getX() + 0.5, corner.getY(), corner.getZ() + 1.5, 0.0F, 0.0F);
                zombie.setTarget(site.body);
                helper.getLevel().addFreshEntity(zombie);
                var defence = site.controller().getMobDefenseChain();
                var trackers = PlayerEngineController.class.getDeclaredField("trackerManager");
                trackers.setAccessible(true);
                var way = site.baritone().getPathingBehavior();
                int onHerWay = 0, most = 0, all = 0, shield = 0;
                for (int tick = 0; tick < 400 && onHerWay < 20; tick++) {
                    TimerGame.incrementServerTick();
                    ((TrackerManager) trackers.get(site.controller())).tick();
                    float priority = defence.getPriority();
                    check(priority > 0.0F, "she doesn't run at all, attacks " + attacks + ", priority " + priority);
                    defence.tick();
                    if (tick == 0) {
                        goal.set(defence.getCurrentTask(), otherCorner);
                        site.baritone().getCustomGoalProcess().setGoalAndPath(otherCorner);
                    }
                    site.baritone().serverTick();
                    onHerWay = way.isPathing() ? onHerWay + 1 : 0;
                    most = Math.max(most, onHerWay);
                    if (way.isPathing()) all++;
                    if (defence.isShielding()) shield++;
                    Thread.sleep(2); // the search has its own thread
                }
                zombie.discard();
                check(onHerWay == 20, "her way is cancelled again and again, attacks " + attacks + ": ticks on it " + all + ", in a row " + most
                        + ", shield up " + shield + ", at " + site.body.position() + ", task " + defence.getCurrentTask());
            }
        }
        helper.succeed();
    }

    /** One tile, plank walls, and a closed iron door to the east. */
    private static void booth(GameTestHelper helper, Site site) {
        BlockPos start = MineRouteGameTests.START;
        for (int up = 0; up < 2; up++) {
            for (Direction side : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.WEST}) {
                site.set(start.relative(side).above(up), Blocks.OAK_PLANKS);
            }
        }
        site.set(start.above(2), Blocks.OAK_PLANKS);
        stands(helper, site, start.east(), Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST));
        site.set(start.east().above(2), Blocks.OAK_PLANKS);
        close(site, Blocks.AIR);
    }

    private static void tick(Site site) {
        TimerGame.incrementServerTick();
        site.controller().getUserTaskChain().tick();
        site.baritone().serverTick();
    }

    private static final class Waits extends Task {
        @Override protected void onStart() { }
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "waits"; }
    }

    /** "Mine oak planks" mines planks, and only those. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void theOrderedBlockMayBeBroken(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos target = site.at(MineRouteGameTests.ORE);
            site.set(MineRouteGameTests.ORE, Blocks.OAK_PLANKS);
            check(site.probe().complete(), "planks as the target: " + site.probe());
            check(MineProcess.plausibleToBreak(new CalculationContext(site.baritone()), target), "planks can't be broken at all");
            BuilderProcess builder = site.baritone().getBuilderProcess();
            builder.clearArea(target, target);
            var context = builder.new BuilderCalculationContext();
            check(!context.mustStay(target), "the job at the target may not break it");
            close(site, Blocks.OAK_PLANKS);
            check(context.mustStay(site.at(MineRouteGameTests.PASSAGE.get(0))), "that job may break other planks");
            check(site.probe().noRoute(), "to the target through other planks: " + site.probe());
            builder.onLostControl();
        }
        helper.succeed();
    }

    /** A path only aims in the direction of its next block, and a companion that is stuck hits whatever is there. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aClickOnTheWayHitsNoBuild(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            BlockPos ahead = MineRouteGameTests.START.offset(1, 1, 0);
            site.body.setYRot(-90.0F);
            site.body.setYHeadRot(-90.0F);
            site.body.setXRot(0.0F);
            InputOverrideHandler input = site.baritone().getInputOverrideHandler();
            site.set(ahead, Blocks.MELON);
            input.clickOnTheWay(pos -> false);
            check(hits(input, site.at(ahead)), "the test doesn't look at the block, or a melon is protected");
            site.set(ahead, Blocks.OAK_PLANKS);
            input.clickOnTheWay(pos -> false);
            check(!hits(input, site.at(ahead)), "a shimmy or a path breaks planks that are only in front of her");
            input.clickOnTheWay(site.at(ahead)::equals);
            check(hits(input, site.at(ahead)), "the path may not break what it was allowed to");
            input.setInputForceState(Input.CLICK_LEFT, true);
            check(hits(input, site.at(ahead)), "a job that aims at the block may not break it");
            input.clearAllKeys();
        }
        helper.succeed();
    }

    /** A torch in the space that she walks through costs her path nothing. It isn't hers to break for that. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void aPathBreaksNoTorchOnItsWay(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            var from = new BetterBlockPos(site.at(MineRouteGameTests.START));
            BlockPos ahead = MineRouteGameTests.START.east();
            site.set(ahead, Blocks.MELON);
            var step = new MovementTraverse(site.baritone(), from, new BetterBlockPos(site.at(ahead)));
            InputOverrideHandler input = site.baritone().getInputOverrideHandler();
            for (int tick = 0; tick < 3; tick++) {
                step.update();
                RotationUtils.reachable(site.baritone().getEntityContext(), site.at(ahead)).ifPresent(look -> {
                    site.body.setYRot(look.getYaw());
                    site.body.setYHeadRot(look.getYaw());
                    site.body.setXRot(look.getPitch());
                });
            }
            check(hits(input, site.at(ahead)), "she doesn't dig what is in her way");
            var context = site.baritone().getPathingBehavior().getClass().getDeclaredField("context");
            context.setAccessible(true);
            for (var planned : new CalculationContext[]{null, new CalculationContext(site.baritone())}) {
                context.set(site.baritone().getPathingBehavior(), planned);
                site.set(ahead, Blocks.MELON);
                step.update();
                check(hits(input, site.at(ahead)), "she doesn't dig what the path counted, " + planned);
                site.set(ahead, Blocks.OAK_PLANKS); // As a torch there would: the path doesn't count it.
                step.update();
                check(!hits(input, site.at(ahead)), "she breaks what somebody made on her way, " + planned);
            }
            BuilderProcess builder = site.baritone().getBuilderProcess();
            builder.clearArea(site.at(ahead), site.at(ahead));
            context.set(site.baritone().getPathingBehavior(), builder.new BuilderCalculationContext());
            step.update();
            check(hits(input, site.at(ahead)), "she doesn't break what she was told to");
            builder.onLostControl();
            input.clearAllKeys();
        }
        helper.succeed();
    }

    /** She would break the carpet first to place a block there. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void noTowerOnACarpet(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            site.body.getLivingInventory().setItem(0, new ItemStack(Items.DIRT, 16));
            Predicate<Block> tower = floor -> {
                site.set(MineRouteGameTests.START, floor);
                MutableMoveResult result = new MutableMoveResult();
                BlockPos at = site.at(MineRouteGameTests.START);
                MovementPillar.cost(new CalculationContext(site.baritone()), at.getX(), at.getY(), at.getZ(), result);
                return result.cost < 1_000_000.0;
            };
            check(tower.test(Blocks.AIR), "no tower at all");
            check(!tower.test(Blocks.WHITE_CARPET), "a tower on a carpet");
        }
        helper.succeed();
    }

    /** The list, against the whole game: what grows, lies in the ground or serves as her support stays as it was. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void theListKnowsWhatIsMade(GameTestHelper helper) throws Exception {
        Set<Block> made = MadeBlocks.of(helper.getLevel());
        for (String natural : ("dirt grass_block stone granite diorite andesite deepslate tuff calcite cobblestone mossy_cobblestone cobbled_deepslate"
                + " sand red_sand gravel clay sandstone red_sandstone terracotta orange_terracotta netherrack basalt smooth_basalt blackstone"
                + " soul_sand soul_soil end_stone obsidian ice packed_ice blue_ice snow snow_block cobweb bone_block glowstone magma_block"
                + " amethyst_block dripstone_block moss_block moss_carpet mud melon pumpkin cactus sugar_cane vine raw_iron_block"
                + " raw_copper_block raw_gold_block ancient_debris oak_log birch_wood oak_leaves crimson_stem warped_hyphae mushroom_stem"
                + " infested_stone infested_stone_bricks iron_ore deepslate_diamond_ore nether_quartz_ore wheat pointed_dripstone").split(" ")) {
            check(!made.contains(block(natural)), natural + " counts as made");
        }
        for (String build : ("oak_planks warped_planks oak_stairs cobblestone_slab cobblestone_wall oak_door iron_trapdoor nether_brick_fence"
                + " birch_fence_gate glass tinted_glass red_stained_glass_pane iron_bars white_wool red_carpet blue_bed bricks stone_bricks"
                + " cracked_stone_bricks nether_bricks polished_granite cut_sandstone chiseled_deepslate deepslate_tiles smooth_stone"
                + " quartz_pillar lantern sea_lantern jack_o_lantern redstone_lamp torch rail powered_rail chest barrel furnace spawner"
                + " crafting_table anvil ladder oak_sign flower_pot potted_poppy white_concrete lime_glazed_terracotta stripped_oak_log"
                + " iron_block cut_copper hay_block farmland dirt_path oak_button stone_pressure_plate candle cauldron water_cauldron").split(" ")) {
            check(made.contains(block(build)), build + " doesn't count as made");
        }
        check(made.size() > 600, "only " + made.size() + " blocks");
        helper.succeed();
    }

    private static Block block(String name) {
        return BuiltInRegistries.BLOCK.stream().filter(b -> BuiltInRegistries.BLOCK.getKey(b).toString().equals("minecraft:" + name))
                .findFirst().orElseThrow(() -> new AssertionError("no block " + name));
    }

    private static void keeps(GameTestHelper helper, Site site, BlockPos pos, BlockState attached) {
        BlockState before = helper.getLevel().getBlockState(site.at(pos));
        check(reaches(site), "no way at all, before " + attached);
        helper.getLevel().setBlock(site.at(pos), attached, 18);
        check(!reaches(site), "digs away what carries " + attached);
        var respect = site.baritone().settings().respectStructuresEnabled;
        respect.set(false);
        check(reaches(site), "the setting that turns the protection off has no effect on " + attached);
        respect.set(true);
        helper.getLevel().setBlock(site.at(pos), before, 18);
    }

    /** With the upper half, for a door. */
    private static void stands(GameTestHelper helper, Site site, BlockPos pos, BlockState state) {
        boolean door = state.getBlock() instanceof DoorBlock;
        helper.getLevel().setBlock(site.at(pos), state, 18);
        helper.getLevel().setBlock(site.at(pos.above()), door ? state.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)
                : Blocks.AIR.defaultBlockState(), 18);
    }

    private static void openDoor(GameTestHelper helper, Site site) {
        for (BlockPos pos : MineRouteGameTests.PASSAGE) {
            helper.getLevel().setBlock(site.at(pos), helper.getLevel().getBlockState(site.at(pos)).setValue(DoorBlock.OPEN, true), 18);
        }
    }

    private static void close(Site site, Block block) {
        for (BlockPos pos : MineRouteGameTests.PASSAGE) site.set(pos, block);
    }

    private static void door(GameTestHelper helper, Site site, Block door) {
        close(site, Blocks.AIR);
        var lower = door.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
        helper.getLevel().setBlock(site.at(MineRouteGameTests.PASSAGE.get(0)), lower, 18);
        helper.getLevel().setBlock(site.at(MineRouteGameTests.PASSAGE.get(1)), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 18);
    }

    private static boolean reaches(Site site) {
        CalculationContext context = new CalculationContext(site.baritone());
        BlockPos start = site.at(MineRouteGameTests.START);
        return new AStarPathFinder(start.getX(), start.getY(), start.getZ(), new GoalBlock(site.at(OTHER_ROOM)),
                new Favoring(site.baritone().getEntityContext(), null, context), context)
                .calculate(2_000L, 2_000L).getType() == PathCalculationResult.Type.SUCCESS_TO_GOAL;
    }

    /** One tick of the hands. Did they start on this block? */
    private static boolean hits(InputOverrideHandler input, BlockPos pos) throws ReflectiveOperationException {
        input.getBlockBreakHelper().stopBreakingBlock();
        input.onTickServer();
        var field = input.getBlockBreakHelper().getClass().getDeclaredField("lastPos");
        field.setAccessible(true);
        return pos.equals(field.get(input.getBlockBreakHelper()));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
