package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.pathing.calc.IPath;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.movement.IMovement;
import com.player2.playerengine.automaton.api.utils.BetterBlockPos;
import com.player2.playerengine.automaton.api.utils.PathCalculationResult;
import com.player2.playerengine.automaton.behavior.Behavior;
import com.player2.playerengine.automaton.behavior.PathingBehavior;
import com.player2.playerengine.automaton.pathing.calc.AStarPathFinder;
import com.player2.playerengine.automaton.pathing.calc.AbstractNodeCostSearch;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluids;
import sun.misc.Unsafe;

/** Offline JVM. Exercise both task factories, with a tripwire on the blocking Level API. */
public final class FluidEscapeGoalSelfTest {
   // The worker logs its BlockPos argument. BetterBlockPos.toString needs loader-only settings.
   private static final BlockPos START = new BlockPos(5, 64, 5);
   private static final BlockPos DEST = new BlockPos(7, 64, 5);

   public static void main(String[] args) throws Exception {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      // Offline bootstrap does not load data packs.
      BuiltInRegistries.FLUID.bindTags(Map.of(FluidTags.WATER,
            List.of(Fluids.WATER.builtInRegistryHolder(), Fluids.FLOWING_WATER.builtInRegistryHolder())));
      ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
         Thread t = new Thread(r, "fluid-goal-test");
         t.setDaemon(true);
         return t;
      });
      AssertionError failures = new AssertionError("Fluid escape checks failed");
      try {
         for (boolean lava : new boolean[]{true, false}) {
            try {
               Controller controller = stub(Controller.class);
               controller.mob = stub(Mob.class);
               controller.mob.world = world();
               CustomBaritoneGoalTask task = lava ? new EscapeFromLavaTask(controller, 36.0F) : new GetOutOfWaterTask();
               task.controller = controller;
               Goal goal = task.newGoal(controller);
               pool.submit(() -> {
                  checkCells(controller.mob, goal, lava);
                  return null;
               }).get(5, TimeUnit.SECONDS);
               checkPublication(pool, controller.mob.world.chunks, goal);
               Reference.reachabilityFence(controller);
            } catch (Exception | AssertionError failure) {
               failures.addSuppressed(new AssertionError(lava ? "lava" : "water", failure));
            }
         }
      } finally {
         pool.shutdownNow();
      }
      if (failures.getSuppressed().length != 0) throw failures;
   }

   private static void checkCells(Mob mob, Goal goal, boolean lava) throws Exception {
      double strength = lava ? 36.0 : 1.0;
      BlockState fluid = (lava ? Blocks.LAVA : Blocks.WATER).defaultBlockState();
      Chunks chunks = mob.world.chunks;
      check(goal, START, true, 0);
      chunks.chunk.states = Map.of(START, fluid);
      check(goal, START, false, strength);
      for (int dx = -1; dx <= 1; dx++) {
         for (int dz = -1; dz <= 1; dz++) {
            if (dx != 0 || dz != 0) check(goal, START.offset(dx, 0, dz), false, strength / 2);
         }
      }
      check(goal, DEST, true, 0);
      chunks.chunk.states = Map.of(START, Blocks.WATER.defaultBlockState());
      check(goal, START, lava, lava ? -100 : 1);
      if (lava) {
         chunks.chunk.states = Map.of(START, Blocks.WATER.defaultBlockState(),
               START.offset(1, 0, 1), fluid);
         check(goal, START, false, strength / 2);
      }
      check(goal, new BlockPos(5, -65, 5), false, strength);
      check(goal, new BlockPos(5, 320, 5), false, strength);

      // Only the diagonal at (-1, -1) is unavailable. Never treat it as air.
      BlockPos corner = new BlockPos(0, 64, 0);
      chunks.missing = new ChunkPos(-1, -1);
      check(goal, corner, false, strength / 2);
      check(goal, corner.offset(-1, 0, -1), false, strength);
      chunks.missing = null;
      check(goal, corner, true, 0);
      chunks.chunk.empty = true;
      check(goal, corner, false, strength);
      chunks.chunk.empty = false;
      chunks.missing = new ChunkPos(0, 0);
      check(goal, START, false, strength);
      mob.world = world();
      check(goal, START, true, 0);
   }

   private static void check(Goal goal, BlockPos pos, boolean safe, double cost) {
      assert goal.isInGoal(pos) == safe : "membership at " + pos;
      assert goal.heuristic(pos) == cost : "heuristic at " + pos;
   }

   private static void checkPublication(ExecutorService pool, Chunks chunks, Goal goal) throws Exception {
      PathingBehavior behavior = new PathingBehavior(stub(TestBaritone.class));
      behavior.secretInternalSetGoal(goal);
      Field start = PathingBehavior.class.getDeclaredField("expectedSegmentStart");
      start.setAccessible(true);
      start.set(behavior, new BetterBlockPos(START));
      Field safe = PathingBehavior.class.getDeclaredField("safeToCancel");
      safe.setAccessible(true);
      safe.setBoolean(behavior, true);
      Field search = PathingBehavior.class.getDeclaredField("inProgress");
      search.setAccessible(true);
      Method publish = PathingBehavior.class.getDeclaredMethod("publishPathResult", AbstractNodeCostSearch.class,
            BlockPos.class, Goal.class, boolean.class, PathCalculationResult.class);
      publish.setAccessible(true);
      IPath path = new IPath() {
         public List<IMovement> movements() { return List.of(); }
         public List<BetterBlockPos> positions() { return List.of(new BetterBlockPos(START), new BetterBlockPos(DEST)); }
         public Goal getGoal() { return goal; }
         public int getNumNodesConsidered() { return 2; }
      };
      PathCalculationResult result = new PathCalculationResult(PathCalculationResult.Type.SUCCESS_TO_GOAL, path);
      AbstractNodeCostSearch cancelled = stub(AStarPathFinder.class);
      search.set(behavior, cancelled);
      behavior.softCancelIfSafe();
      assert cancelled.calculate(1, 1).getType() == PathCalculationResult.Type.CANCELLATION;
      assert cancelled.isFinished();
      publish.invoke(behavior, cancelled, START, goal, true, result);
      assert behavior.getCurrent() == null && behavior.getInProgress().isEmpty();

      AbstractNodeCostSearch active = stub(AStarPathFinder.class);
      search.set(behavior, active);
      publish.invoke(behavior, stub(AStarPathFinder.class), START, goal, true, result);
      assert behavior.getCurrent() == null && behavior.getInProgress().orElseThrow() == active;

      CountDownLatch reading = new CountDownLatch(1);
      CountDownLatch cancelling = new CountDownLatch(1);
      Field lock = PathingBehavior.class.getDeclaredField("pathPlanLock");
      lock.setAccessible(true);
      Object planLock = lock.get(behavior);
      chunks.onFirstRead = () -> {
         assert Thread.holdsLock(planLock);
         assert behavior.getCurrent().getPath() == path;
         reading.countDown();
         await(cancelling);
      };
      var worker = pool.submit(() -> {
         publish.invoke(behavior, active, START, goal, true, result);
         return null;
      });
      var server = pool.submit(() -> {
         await(reading);
         cancelling.countDown();
         behavior.softCancelIfSafe();
         behavior.secretInternalSetGoal(null);
      });
      worker.get(5, TimeUnit.SECONDS);
      server.get(5, TimeUnit.SECONDS);
      assert behavior.getCurrent() == null && behavior.getGoal() == null && behavior.getInProgress().isEmpty();
   }

   private static void await(CountDownLatch latch) {
      try {
         if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("Publication/cancellation timeout");
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         throw new AssertionError(e);
      }
   }

   // Skip constructors that require a running server. Only the overridden boundaries are used.
   private static <T> T stub(Class<T> type) throws Exception {
      Field field = Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return type.cast(((Unsafe)field.get(null)).allocateInstance(type));
   }

   private static World world() throws Exception {
      World world = stub(World.class);
      world.chunks = stub(Chunks.class);
      world.chunks.chunk = stub(Chunk.class);
      world.chunks.chunk.states = Map.of();
      return world;
   }

   private static final class Controller extends PlayerEngineController {
      Mob mob;
      private Controller() { super(null, null, null); }
      @Override public Mob getPlayer() { return mob; }
      @Override public ServerLevel getWorld() { return mob.world; }
   }

   private static final class Mob extends Zombie {
      World world;
      private Mob() { super(null); }
      @Override public ServerLevel level() { return world; }
   }

   private static final class World extends ServerLevel {
      Chunks chunks;
      private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
      @Override public ServerChunkCache getChunkSource() { return chunks; }
      @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
      @Override public BlockState getBlockState(BlockPos pos) { throw new AssertionError("Blocking Level read"); }
   }

   private static final class Chunks extends ServerChunkCache implements ServerChunkManagerAccessor {
      Chunk chunk;
      ChunkPos missing;
      Runnable onFirstRead;
      private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
      @Override public LevelChunk getChunkNow(int x, int z) { throw new AssertionError("Vanilla getChunkNow"); }
      @Override public LevelChunk automatone$getChunkNow(int x, int z) {
         if (onFirstRead != null) {
            Runnable hook = onFirstRead;
            onFirstRead = null;
            hook.run();
         }
         return missing != null && missing.x == x && missing.z == z ? null : chunk;
      }
   }

   private static final class Chunk extends LevelChunk {
      Map<BlockPos, BlockState> states;
      boolean empty;
      private Chunk() { super(null, (ChunkPos)null); }
      @Override public boolean isEmpty() { return empty; }
      @Override public BlockState getBlockState(BlockPos pos) {
         return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
      }
   }

   private static final class TestBaritone extends Baritone {
      private TestBaritone() { super(null); }
      @Override public void registerBehavior(Behavior behavior) {}
      @Override public void logDebug(String message) {}
   }
}
