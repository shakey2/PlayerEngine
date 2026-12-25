package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.elliegps.EllieGPSMigrationService;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter.MaterialAcquisition;
import com.player2.playerengine.agentic.resume.MinecraftRecoveryStepContractEnvironment;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.pathing.calc.AStarPathFinder;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.utils.pathing.Favoring;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.agentic.MinePathMaterialProbe.SearchEnd;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** The real pathfinder, the real protection and the real loot tables behind {@code mine_block}. Nothing is mined. */
public final class MineRouteGameTests implements FabricGameTest {
    /** Two rooms in bedrock with a passage of two planks between them. The companion is in one, the ore in the other. */
    private static final BlockPos START = new BlockPos(1, 1, 3);
    private static final BlockPos ORE = new BlockPos(6, 1, 3);
    private static final List<BlockPos> PASSAGE = List.of(new BlockPos(4, 1, 3), new BlockPos(4, 2, 3));

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void protectedBlocksAreNoWayThrough(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            check(site.probe().complete(), "the open planks: " + site.probe());
            site.protection.add(site.dimension, site.at(ORE));
            check(site.probe().complete(), "a protected target was asked for by name: " + site.probe());

            for (BlockPos plank : PASSAGE) site.protection.add(site.dimension, site.at(plank));
            noWay(site, "through a player's planks");
            for (BlockPos plank : PASSAGE) site.protection.remove(site.dimension, site.at(plank));
            check(site.probe().complete(), "the planks are free again: " + site.probe());

            check(site.protection.acquireHardLease("mine-route-test", site.dimension,
                    PASSAGE.stream().map(site::at).toList(), List.of()).acquired(), "no lease");
            noWay(site, "through a build in progress");
        }
        helper.succeed();
    }

    private static void noWay(Site site, String what) {
        var result = site.probe();
        check(!result.complete() && result.noRoute() && result.search().end() == SearchEnd.EXHAUSTED,
                what + ": " + result);
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void onlyAFinishedSearchSaysNo(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            for (int limit : new int[]{4, 8, 12}) {
                var result = site.probe(limit);
                check(result.complete() || result.search().end() == SearchEnd.NODE_LIMIT && !result.noRoute(),
                        "stopped at " + limit + " positions: " + result);
                check(result.search().nodes() <= limit, limit + " positions allowed, looked at " + result.search());
                check(limit > 4 || !result.complete() && result.search().searches() == 3, "at the lowest limit " + result);
            }
            for (BlockPos plank : PASSAGE) site.set(plank, Blocks.BEDROCK);
            noWay(site, "through bedrock");
            var far = MinePathMaterialProbe.probe(site.controller(), site.at(START), site.at(ORE).offset(100_000, 0, 0),
                    200_000.0, 0, true, Set.of());
            check(!far.complete() && !far.noRoute(), "a target that isn't loaded: " + far);
        }
        helper.succeed();
    }

    /** The walk and the dig go on for seconds after their path was admitted. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void protectionThatComesLaterStopsTheWork(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            MineBlockTask task = new MineBlockTask(new MineBlockParams("minecraft:iron_ore", 1, 32.0, 120.0, 8, 6), null, null);
            task.controller = site.controller();
            var target = MineBlockTask.class.getDeclaredField("activePos");
            target.setAccessible(true);
            target.set(task, site.at(ORE));
            BlockPos ahead = START.offset(1, 0, 0);
            IPath path = site.path(START, START.offset(2, 0, 0));
            check(walks(task, path), "a free floor was refused");
            check(walks(task, path), "the second tick was refused");
            site.set(ahead, Blocks.OAK_PLANKS);
            check(walks(task, path), "a block that belongs to nobody was refused");
            site.protection.add(site.dimension, site.at(ahead));
            check(!walks(task, path), "the walk goes on through a block that was placed a tick ago");

            Predicate<BlockPos> hit = pos -> (boolean) call(task, "mayHit", pos);
            check(!hit.test(site.at(ahead)), "the pickaxe may hit a player's block");
            check(hit.test(site.at(START).below()), "nothing may be hit");
            var body = site.baritone().getExtraBaritoneSettings();
            call(task, "installPathScopes");
            check(!body.permitsBreakInput(site.at(ahead)) && body.permitsBreakInput(site.at(START).below()),
                    "the body doesn't follow the rule of the mine");
            call(task, "clearPathScopes");
            check(body.permitsBreakInput(site.at(ahead)), "the rule outlived the mine");
            site.protection.add(site.dimension, site.at(ORE));
            check(hit.test(site.at(ORE)), "the target itself may not be hit");
        }
        helper.succeed();
    }

    private static boolean walks(MineBlockTask task, IPath path) {
        return (boolean) call(task, "admitWalk", path);
    }

    /** All companions share the one check of a tick. Who waits loses nothing. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void theOneCheckOfATickIsShared(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            var mine = new MineLiveAccess.Game(site::controller, null);
            var other = new MineLiveAccess.Game(site::controller, null);
            int claimed = 0;
            for (int i = 0; i < 4; i++) {
                if (mine.claimCheck()) claimed++;
                if (other.claimCheck()) claimed++;
            }
            check(claimed <= 1, claimed + " checks in one tick");

            BlockPos dirt = new BlockPos(2, 1, 5); // Nearer than the bare ground outside the room, which can't be reached.
            site.set(dirt, Blocks.DIRT);
            boolean[] free = {false};
            MinePathMaterialTask support;
            int attempts = 0;
            do { // On a cold JVM a check can hit its time limit, and then the only source is refused.
                support = new MinePathMaterialTask(null, site.at(ORE), site.at(START), 16.0, System.currentTimeMillis() + 60_000L,
                        64, Set.of(), new MaterialAcquisition(4, 4, 0, 0, 0, System.currentTimeMillis(), false, null), null, () -> free[0]);
                support.controller = site.controller();
                free[0] = false;
                for (int i = 0; i < 40; i++) support.onTick();
                check(support.checkpoint().candidates() == 0 && support.failure() == null, "waiting used up a source");
                free[0] = true;
                support.onTick();
                check(support.checkpoint().candidates() == 1 && support.checkpoint().pending() == null, "the first check");
                free[0] = false;
                for (int i = 0; i < 40; i++) support.onTick();
                check(support.checkpoint().candidates() == 1 && support.checkpoint().pending() == null, "the way back wasn't waited for");
                free[0] = true;
                support.onTick();
            } while (support.checkpoint().pending() == null && ++attempts < 100);
            check(support.failure() == null && support.checkpoint().pending() != null, "no source after both checks: " + support.failure());

            // With what it went for in the hotbar it walks back.
            site.body.getLivingInventory().setItem(1, new ItemStack(Items.DIRT, 4));
            MinePathMaterialTask home;
            attempts = 0;
            do {
                home = new MinePathMaterialTask(null, site.at(ORE), site.at(new BlockPos(3, 1, 3)), 16.0,
                        System.currentTimeMillis() + 60_000L, 64, Set.of(),
                        new MaterialAcquisition(4, 4, 4, 4, 1, System.currentTimeMillis(), true, null), null, () -> free[0]);
                home.controller = site.controller();
                free[0] = false;
                home.onTick();
                check(home.failure() == null && !site.baritone().getCustomGoalProcess().isActive(),
                        "the return didn't wait: " + home.failure());
                free[0] = true;
                home.onTick();
            } while (home.failure() != null && ++attempts < 100);
            check(home.failure() == null && site.baritone().getCustomGoalProcess().isActive(), "no return: " + home.failure());
        }
        helper.succeed();
    }

    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void worksOnlyWhereTheGameMovesTheCompanion(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            Predicate<BlockPos> workable = new MineLiveAccess.Game(site::controller, null).workable();
            check(workable.test(site.at(ORE)), "the test's own chunk doesn't tick");
            check(!workable.test(site.at(ORE).offset(100_000, 0, 0)), "a chunk that isn't loaded ticks");
        }
        helper.succeed();
    }

    /** A companion that walked in there would freeze. The walk goes on as long as the next two steps are fine. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 100, required = true)
    public void walkEndsBeforeAPlaceWhereNothingMoves(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            MineBlockTask task = new MineBlockTask(new MineBlockParams("minecraft:iron_ore", 1, 32.0, 120.0, 8, 6), null, null);
            task.controller = site.controller();
            var field = MineBlockTask.class.getDeclaredField("live");
            field.setAccessible(true);
            Object game = field.get(task);
            BlockPos[] still = {site.at(START.offset(4, 0, 0))};
            Predicate<BlockPos> workable = pos -> !pos.equals(still[0]);
            field.set(task, Proxy.newProxyInstance(MineLiveAccess.class.getClassLoader(), new Class<?>[]{MineLiveAccess.class},
                    (proxy, method, args) -> method.getName().equals("workable") ? workable : method.invoke(game, args)));
            IPath path = site.path(START, START.offset(4, 0, 0));
            check(walks(task, path), "refused with four steps to go");
            still[0] = site.at(START.offset(2, 0, 0));
            check(!walks(task, path), "the walk goes on into a place where nothing moves");
        }
        helper.succeed();
    }

    /** A saved plan counts what the block really drops. */
    @GameTest(template = FabricGameTest.EMPTY_STRUCTURE, timeoutTicks = 200, required = true)
    public void contractNamesEveryRealDrop(GameTestHelper helper) throws Exception {
        try (Site site = new Site(helper)) {
            var contracts = new MinecraftRecoveryStepContractEnvironment(site.controller());
            contract(contracts, "minecraft:iron_ore", "iron_ore", "raw_iron");
            contract(contracts, "minecraft:stone", "cobblestone", "stone");
            contract(contracts, "minecraft:coal_ore", "coal", "coal_ore");
            contract(contracts, "minecraft:dirt", "dirt");

            ServerLevel level = helper.getLevel();
            ItemStack plain = new ItemStack(Items.NETHERITE_PICKAXE);
            ItemStack silk = new ItemStack(Items.NETHERITE_PICKAXE);
            silk.enchant(level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
                    .getOrThrow(net.minecraft.world.item.enchantment.Enchantments.SILK_TOUCH), 1);
            int seen = 0;
            for (Block block : BuiltInRegistries.BLOCK) {
                var named = MineDrops.of(level, block);
                for (ItemStack tool : List.of(plain, silk)) {
                    for (int i = 0; i < 5; i++) {
                        for (ItemStack drop : Block.getDrops(block.defaultBlockState(), level, site.at(ORE), null, null, tool)) {
                            if (drop.isEmpty()) continue;
                            check(named.contains(drop.getItem()), block + " drops " + drop + ", named are " + named);
                            seen++;
                        }
                    }
                }
            }
            check(seen > 5_000, "only " + seen + " drops");
        }
        helper.succeed();
    }

    private static void contract(MinecraftRecoveryStepContractEnvironment contracts, String block, String... items) {
        var output = contracts.harvest(block, 4L).orElseThrow(() -> new AssertionError("no contract for " + block)).toString();
        for (String item : items) check(output.contains("minecraft:" + item), block + " without " + item + ": " + output);
    }

    private static Object call(MineBlockTask task, String name, Object... argument) {
        try {
            Class<?>[] types = argument.length == 0 ? new Class<?>[0]
                    : new Class<?>[]{argument[0] instanceof BlockPos ? BlockPos.class : IPath.class};
            var method = MineBlockTask.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(task, argument);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Site implements AutoCloseable {
        private final GameTestHelper helper;
        private final String dimension;
        private final MineTestBody body;
        private final Path files = Files.createTempDirectory("mine-route-game-test-");
        private final PlayerPlacedBlockStore protection;
        private final AutoCloseable installed;

        private Site(GameTestHelper helper) throws Exception {
            this.helper = helper;
            dimension = helper.getLevel().dimension().location().toString();
            for (BlockPos pos : BlockPos.betweenClosed(0, 0, 0, 7, 4, 7)) {
                boolean room = pos.getY() > 0 && pos.getY() < 4 && pos.getX() > 0 && pos.getX() < 7 && pos.getX() != 4
                        && pos.getZ() > 0 && pos.getZ() < 7;
                set(pos, room ? Blocks.AIR : Blocks.BEDROCK);
            }
            for (BlockPos plank : PASSAGE) set(plank, Blocks.OAK_PLANKS);
            set(ORE, Blocks.IRON_ORE);
            protection = PlayerPlacedBlockStore.forFarmAuthoritySelfTest(files, new EllieGPSMigrationService().prepare(files).createRuntime());
            installed = PlayerPlacedBlockStore.overrideForFarmAuthoritySelfTest(protection);
            body = new MineTestBody(helper.getLevel());
            BlockPos feet = at(START);
            body.moveTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 0.0F, 0.0F);
            body.setOnGround(true);
            body.start();
        }

        private com.player2.playerengine.PlayerEngineController controller() { return body.controller; }

        private Baritone baritone() { return (Baritone) body.controller.getBaritone(); }

        private BlockPos at(BlockPos inTheRoom) { return helper.absolutePos(inTheRoom); }

        private void set(BlockPos inTheRoom, Block block) {
            helper.getLevel().setBlock(at(inTheRoom), block.defaultBlockState(), 2);
        }

        private MinePathMaterialProbe.Result probe() {
            return probe(MinePathMaterialProbe.SEARCH_NODES);
        }

        /** The first searches of a fresh JVM are slow. The clock is not what is tested here. */
        private MinePathMaterialProbe.Result probe(int nodes) {
            MinePathMaterialProbe.Result result = null;
            for (int i = 0; i < 500 && (result == null || result.search().end() == SearchEnd.TIME_LIMIT); i++) {
                result = MinePathMaterialProbe.probe(body.controller, at(START), at(ORE), 32.0, 0, true, Set.of(), nodes);
            }
            return result;
        }

        private IPath path(BlockPos from, BlockPos to) {
            CalculationContext context = new CalculationContext(baritone());
            BlockPos start = at(from);
            return new AStarPathFinder(start.getX(), start.getY(), start.getZ(), new GoalBlock(at(to)),
                    new Favoring(baritone().getEntityContext(), null, context), context).calculate(1_000L, 1_000L).getPath().orElseThrow();
        }

        @Override public void close() throws Exception {
            installed.close();
            try (var walk = Files.walk(files)) {
                for (Path file : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
