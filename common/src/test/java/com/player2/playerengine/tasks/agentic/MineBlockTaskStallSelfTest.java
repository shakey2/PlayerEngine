package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Ticks the real {@link MineBlockTask} in an offline JVM. Only the calls that need a running game are fakes. */
public final class MineBlockTaskStallSelfTest {
   private static final BlockPos FEET = new BlockPos(3, 1, 5);
   private static final BlockPos A = new BlockPos(5, 1, 5);
   private static final BlockPos B = new BlockPos(9, 1, 5);

   public static void main(String[] args) throws Exception {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      stuckBlockIsGivenUpAndStaysOut();
      pauseStopsTheLimit();
      suspendAndResumeKeepTheLimit();
      deadlineMarksAnIdleTarget();
      waterInTheHoleCountsAsBroken();
      failedRoutes();
      missingChunk();
      changedTarget();
      System.out.println("MineBlockTaskStallSelfTest passed");
   }

   private static void stuckBlockIsGivenUpAndStaysOut() throws Exception {
      Site game = new Site(A, B);
      Run first = game.mine();
      int ticks = first.tickUntil(() -> B.equals(game.live.target), 1_000);
      check(ticks > MineBlockProgressLimit.STALL_FLOOR_TICKS && ticks < MineBlockProgressLimit.STALL_FLOOR_TICKS + 20,
            "A was given up after " + ticks + " ticks");
      check(game.live.targets.equals(List.of(A, B)), "chosen " + game.live.targets);
      check(first.progress().equals("mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt pathAcquired=0 pathExcavated=0"
            + " skipStalled=1"), first.progress());
      check(game.controller.lines.stream().filter(line -> line.equals(
            "message.playerengine.mine.skipped_block.stalled[block.minecraft.dirt, 5, 1, 5]")).count() == 1,
            "skip line in " + game.controller.lines);
      first.task.stop();
      check(first.progress().equals("interrupted: skipped 1 block(s) whose breaking made no progress,"
            + " for about 5 min of game time pathAcquired=0 pathExcavated=0 skipStalled=1"), first.progress());

      Run second = game.mine();
      second.tickUntil(() -> game.live.targets.size() == 3, 20);
      check(game.live.targets.get(2).equals(B), "a second request chose " + game.live.targets);
      second.task.stop();

      game.world.states.remove(B);
      Run third = game.mine();
      third.tickUntil(third.task::stopped, 20);
      check(third.progress().equals("mine_blocks_skipped: mine failed: 1 minecraft:dirt block(s) in range were given up on"
            + " by an earlier request; skipped up to 5 min, try another block or place mined=0 noDrops=0 lostDrops=0"
            + " block=minecraft:dirt pathAcquired=0 pathExcavated=0 skipEarlier=1"), third.progress());
      check(third.task.outcome().kind() == MineBlockTask.OutcomeKind.FAILED, "outcome " + third.task.outcome());
      check(game.controller.lines.get(game.controller.lines.size() - 1).equals(
            "message.playerengine.mine.failed_blocks_skipped.earlier[dirt, 1]"), "result line " + game.controller.lines);

      game.world.time += MineTargetSkipList.SKIP_TICKS - 1;
      Run early = game.mine();
      early.tickUntil(early.task::stopped, 20);
      check(game.live.targets.size() == 3, "A came back too early");
      game.world.time++;
      Run later = game.mine();
      later.tickUntil(() -> game.live.targets.size() == 4, 20);
      check(game.live.targets.get(3).equals(A), "A is allowed again after 6,000 ticks");
   }

   private static void pauseStopsTheLimit() throws Exception {
      Site game = new Site(A, B);
      game.live.paused = true;
      Run run = game.mine();
      run.tick(3_000);
      check(game.live.targets.equals(List.of(A)), "a paused companion gave up " + game.live.targets);
      game.live.paused = false;
      run.tickUntil(() -> B.equals(game.live.target), 450);
   }

   private static void suspendAndResumeKeepTheLimit() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(300);
      run.task.interrupt(null);
      check(run.task.isTransientlySuspended(), "the mine did not suspend");
      run.task.reset();
      int ticks = run.tickUntil(() -> B.equals(game.live.target), 1_000);
      check(ticks < 120, "the limit started again after a suspend: " + ticks);
   }

   private static void deadlineMarksAnIdleTarget() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(150);
      run.expire();
      run.tick(1);
      check(run.progress().startsWith("mine_timeout: skipped 1 block(s) whose breaking made no progress,"
            + " for about 5 min of game time mined=0 ") && run.progress().endsWith(" skipStalled=1"), run.progress());

      Site brief = new Site(A, B);
      Run quick = brief.mine();
      quick.tickUntil(() -> A.equals(brief.live.target), 20);
      quick.tick(50);
      quick.expire();
      quick.tick(1);
      check(quick.progress().equals("mine_timeout mined=0 noDrops=0 lostDrops=0 block=minecraft:dirt"
            + " pathAcquired=0 pathExcavated=0"), quick.progress());
      check(brief.controller.skips.size() == 0, "a target that wasn't idle long enough was skipped");
   }

   private static void waterInTheHoleCountsAsBroken() throws Exception {
      Site game = new Site(A, B);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      run.tick(5);
      game.world.states.put(A, Blocks.WATER.defaultBlockState());
      run.tick(1);
      check(run.progress().startsWith("mined=1 noDrops=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a broken block was skipped");
   }

   private static void failedRoutes() throws Exception {
      // The builder gives up on the path three times while breaking.
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      check(!game.live.pathFailure.getAsBoolean() && !game.live.pathFailure.getAsBoolean(), "gave up too early");
      run.tick(5);
      check(game.live.targets.size() == 1 && game.controller.skips.size() == 0, "two failed paths skipped the block");
      check(game.live.pathFailure.getAsBoolean(), "the third failed path is the last");
      run.tickUntil(run.task::stopped, 5);
      check(run.progress().startsWith("path_material_target_unreachable: skipped 1 block(s) with no route,"
            + " for about 5 min of game time mined=0 ") && run.progress().endsWith(
            " pathFailure=path_material_target_unreachable skipNoRoute=1"), run.progress());

      // No route to anything: eight blocks are tried, and the run keeps today's reason.
      BlockPos[] row = new BlockPos[10];
      for (int i = 0; i < row.length; i++) row[i] = new BlockPos(4 + i, 1, 7);
      Site walled = new Site(row);
      walled.live.routeReason = "path_material_route_unknown";
      Run all = walled.mine();
      all.tickUntil(all.task::stopped, 2_000);
      check(walled.controller.skips.size() == MineBlockTask.MAX_REJECTIONS, "skipped " + walled.controller.skips.size());
      check(all.progress().startsWith("path_material_route_unknown: skipped 8 block(s) with no route"), all.progress());
      check(walled.controller.lines.stream().filter(line -> line.startsWith(
            "message.playerengine.mine.skipped_block.no_route[")).count() == 8, "one line per block");
   }

   private static void missingChunk() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      game.world.chunks.missing = true;
      run.tick(MineBlockTask.CHUNK_WAIT_TICKS - 1);
      check(!run.task.stopped(), "the chunk wait ended early");
      game.world.chunks.missing = false;
      run.tick(3);
      check(game.live.targets.equals(List.of(A, A)), "a ready chunk goes on with the same block");
      game.world.chunks.missing = true;
      run.tickUntil(run.task::stopped, MineBlockTask.CHUNK_WAIT_TICKS + 5);
      check(run.progress().startsWith("path_material_chunk_unavailable mined=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a missing chunk is no reason to skip a block");
   }

   private static void changedTarget() throws Exception {
      Site game = new Site(A);
      Run run = game.mine();
      run.tickUntil(() -> A.equals(game.live.target), 20);
      game.world.states.put(A, Blocks.OAK_PLANKS.defaultBlockState());
      run.tickUntil(run.task::stopped, 5);
      check(run.progress().startsWith("path_material_target_changed mined=0 "), run.progress());
      check(game.controller.skips.size() == 0, "a changed block is no reason to skip it");
   }

   private static void check(boolean ok, String message) {
      if (!ok) throw new AssertionError(message);
   }

   private static String show(Component line) {
      if (!(line.getContents() instanceof TranslatableContents text)) return line.getString();
      List<String> args = new ArrayList<>();
      for (Object arg : text.getArgs()) args.add(arg instanceof Component part ? show(part) : String.valueOf(arg));
      return text.getKey() + (args.isEmpty() ? "" : args.toString());
   }

   // Skip constructors that require a running server. Only the overridden boundaries are used.
   private static <T> T stub(Class<T> type) throws Exception {
      Field field = Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return type.cast(((Unsafe)field.get(null)).allocateInstance(type));
   }

   /** One world with dirt at the given places, one controller, and the fake game calls. */
   private static final class Site {
      final Controller controller = stub(Controller.class);
      final World world = stub(World.class);
      final Live live = new Live(this);

      Site(BlockPos... dirt) throws Exception {
         world.states = new HashMap<>();
         for (BlockPos pos : dirt) world.states.put(pos, Blocks.DIRT.defaultBlockState());
         world.time = 1_000L;
         world.chunks = stub(Chunks.class);
         world.chunks.chunk = stub(Chunk.class);
         Section section = stub(Section.class);
         section.world = world;
         world.chunks.chunk.sections = new LevelChunkSection[]{section};
         controller.mob = stub(Mob.class);
         controller.mob.world = world;
         controller.lines = new ArrayList<>();
         controller.skips = new MineTargetSkipList();
         controller.scanner = stub(Scanner.class);
         controller.scanner.world = world;
      }

      Run mine() {
         return new Run(this);
      }
   }

   private static final class Run {
      final AgenticRunState state = new AgenticRunState("run", "goal", "test");
      final MineBlockTask task;
      final TaskChain chain;

      Run(Site game) {
         task = new MineBlockTask(new MineBlockParams("minecraft:dirt", 5, 32.0, 120.0, 8, 6), state, null)
               .withLiveAccess(game.live);
         chain = new Chain(new TaskRunner(game.controller), task);
      }

      String progress() {
         return state.getMineProgress();
      }

      void tick(int ticks) {
         for (int i = 0; i < ticks; i++) chain.tick();
      }

      int tickUntil(BooleanSupplier done, int limit) {
         for (int i = 0; i < limit; i++) {
            if (done.getAsBoolean()) return i;
            chain.tick();
         }
         check(done.getAsBoolean(), "still waiting after " + limit + " ticks: " + task + " " + progress());
         return limit;
      }

      /** Moves the start of the mine back beyond its deadline. */
      void expire() throws Exception {
         Field start = MineBlockTask.class.getDeclaredField("startMs");
         start.setAccessible(true);
         start.setLong(task, 1L);
      }
   }

   private static final class Chain extends TaskChain {
      private final Task task;

      Chain(TaskRunner runner, Task task) {
         super(runner);
         this.task = task;
      }

      @Override protected void onStop() {}
      @Override public void onInterrupt(TaskChain other) {}
      @Override protected void onTick() { task.tick(this); }
      @Override public float getPriority() { return 0; }
      @Override public boolean isActive() { return true; }
      @Override public String getName() { return "test"; }
   }

   private static final class Live implements MineLiveAccess {
      private final Site game;
      final List<BlockPos> targets = new ArrayList<>();
      BlockPos target;
      BooleanSupplier pathFailure;
      String routeReason;
      boolean paused;

      Live(Site game) {
         this.game = game;
      }

      @Override public boolean canBreak(BlockPos pos) { return true; }
      @Override public void installScopes(Object owner, Predicate<ItemStack> throwaway, Predicate<IPath> admission) {}
      @Override public void clearScopes(Object owner) {}

      @Override public MinePathMaterialProbe.Result probe(BlockPos start, BlockPos end, double radius, int generation) {
         return new MinePathMaterialProbe.Result(routeReason, start, end, start, generation, List.of(), Set.of(start.below()));
      }

      @Override public MinePathMaterialProbe.Stock stock() { return new MinePathMaterialProbe.Stock(64, null); }

      @Override public DestroyBlockTask newBreakChild(BlockPos pos, BooleanSupplier stopAfterPathFailure) {
         target = pos;
         targets.add(pos);
         EndlessBreak child = new EndlessBreak(pos, game.world);
         pathFailure = () -> child.failed = stopAfterPathFailure.getAsBoolean();
         return child;
      }

      @Override public BreakSight breakSight() {
         return target == null ? BreakSight.nothing(paused) : new BreakSight(paused, target, 0, 10.0);
      }
   }

   /** A break that shows the same crack stage for ever. */
   private static final class EndlessBreak extends DestroyBlockTask {
      private final BlockPos pos;
      private final World world;
      private boolean failed;

      EndlessBreak(BlockPos pos, World world) {
         super(pos);
         this.pos = pos;
         this.world = world;
      }

      @Override protected void onStart() {}
      @Override protected Task onTick() { return null; }
      @Override protected void onStop(Task next) {}
      @Override public boolean isFinished() { return !failed && world.getBlockState(pos).isAir(); }
      @Override public boolean pathFailed() { return failed; }
   }

   private static final class Controller extends PlayerEngineController {
      Mob mob;
      Scanner scanner;
      MineTargetSkipList skips;
      List<String> lines;
      private Controller() { super(null, null, null); }
      @Override public Mob getPlayer() { return mob; }
      @Override public ServerLevel getWorld() { return mob.world; }
      @Override public IBaritone getBaritone() { return null; }
      @Override public BlockScanner getBlockScanner() { return scanner; }
      @Override public MineTargetSkipList getMineTargetSkipList() { return skips; }
      @Override public void log(String message) {}
      @Override public void reportAgenticProgress(String message, boolean milestone) {}
      @Override public void reportAgenticProgress(Component message, boolean milestone) { lines.add(show(message)); }
   }

   /** Returns the nearest known block that passes the task's own predicate. */
   private static final class Scanner extends BlockScanner {
      World world;
      private Scanner() { super(null); }
      @Override public boolean isUnreachable(BlockPos pos) { return false; }
      @Override public Optional<BlockPos> getNearestBlock(Vec3 from, Predicate<BlockPos> valid, Block... blocks) {
         List<Block> wanted = List.of(blocks);
         return List.copyOf(world.states.keySet()).stream()
               .filter(pos -> wanted.contains(world.states.get(pos).getBlock()) && valid.test(pos))
               .min(Comparator.comparingDouble(pos -> from.distanceToSqr(Vec3.atCenterOf(pos))));
      }
   }

   private static final class Mob extends Zombie {
      World world;
      private Mob() { super(null); }
      @Override public ServerLevel level() { return world; }
      @Override public Vec3 position() { return Vec3.atBottomCenterOf(FEET); }
      @Override public BlockPos blockPosition() { return FEET; }
   }

   private static final class World extends ServerLevel {
      Map<BlockPos, BlockState> states;
      Chunks chunks;
      long time;
      private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
      @Override public ServerChunkCache getChunkSource() { return chunks; }
      @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
      @Override public long getGameTime() { return time; }
      @Override public boolean isOutsideBuildHeight(int y) { return y < 0 || y >= 16; }
      @Override public int getSectionIndex(int y) { return 0; }
      @Override public BlockState getBlockState(BlockPos pos) {
         check(!chunks.missing, "blocking read of a missing chunk");
         return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
      }
   }

   private static final class Chunks extends ServerChunkCache implements ServerChunkManagerAccessor {
      Chunk chunk;
      boolean missing;
      private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
      @Override public LevelChunk getChunkNow(int x, int z) { throw new AssertionError("Vanilla getChunkNow"); }
      @Override public LevelChunk automatone$getChunkNow(int x, int z) { return missing ? null : chunk; }
   }

   private static final class Chunk extends LevelChunk {
      LevelChunkSection[] sections;
      private Chunk() { super(null, (ChunkPos)null); }
      @Override public boolean isEmpty() { return false; }
      @Override public ChunkPos getPos() { return new ChunkPos(0, 0); }
      @Override public LevelChunkSection[] getSections() { return sections; }
   }

   private static final class Section extends LevelChunkSection {
      World world;
      private Section() { super(null, null); }
      @Override public boolean hasOnlyAir() { return false; }
      @Override public BlockState getBlockState(int x, int y, int z) { return world.getBlockState(new BlockPos(x, y, z)); }
   }
}
