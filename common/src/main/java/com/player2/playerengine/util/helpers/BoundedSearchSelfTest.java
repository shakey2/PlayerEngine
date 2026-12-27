package com.player2.playerengine.util.helpers;

import com.player2.playerengine.automaton.cache.WorldScan;
import com.player2.playerengine.chunkloading.ChunkOffsets;
import com.player2.playerengine.tasks.movement.ChunkFlood;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Exercises the production cursors with real vanilla palettes, not simulated maybeHas answers. */
public final class BoundedSearchSelfTest {
   private static void require(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
   private static final List<Throwable> failures = new ArrayList<>();
   private static void run(String name, Runnable test) {
      try { test.run(); } catch (Throwable failure) {
         failures.add(failure); System.err.println(name + ": " + failure);
         Arrays.stream(failure.getStackTrace()).limit(10).forEach(frame -> System.err.println("  at " + frame));
         if (failure.getCause() != null) System.err.println("  cause: " + failure.getCause());
      }
   }
   public static void main(String[] args) throws Exception {
      SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();
      var small = palette(32, false);
      var large = palette(256, false);
      var global = palette(257, false);
      var ghost = palette(256, true);
      run("world 32", () -> world("32", small, true, 3_244_800L, false));
      run("world 256", () -> world("256", large, true, 25_958_400L, false));
      run("world global", () -> world("global", global, false, 0, false));
      run("world unused target", () -> world("unused target", ghost, false, -1, false));
      run("world several targets", () -> world("several targets", ghost, false, -1, true));
      run("world compared block reads", () -> comparedReads(global));
      run("world readiness and palette cap", () -> worldEdges(large));
      run("world height and match limits", BoundedSearchSelfTest::matchLimits);
      run("flood 32", () -> flood("32", small, ChunkFlood.MAX_TOTAL_WORK, true, 67));
      run("flood 256", () -> flood("256", large, ChunkFlood.MAX_TOTAL_WORK, true, 130));
      for (var entry : Map.of("global", global, "unused target", ghost).entrySet()) {
         run("flood " + entry.getKey(), () -> flood(entry.getKey(), entry.getValue(), ChunkFlood.MAX_TOTAL_WORK, false, 620));
         run("flood exact sections " + entry.getKey(), () -> flood(entry.getKey(), entry.getValue(), 29_296L * 4096, false, 620));
         run("flood small total " + entry.getKey(), () -> flood(entry.getKey(), entry.getValue(), 1_000_001, false, 10));
         run("flood below section " + entry.getKey(), () -> flood(entry.getKey(), entry.getValue(), 4_095, false, 1));
      }
      run("flood lifecycle", BoundedSearchSelfTest::lifecycle);
      run("nearest seeds beyond cap", BoundedSearchSelfTest::nearestSeeds);
      run("empty result reports once", BoundedSearchSelfTest::reportOnce);
      run("iterative flood expansion", BoundedSearchSelfTest::expansion);
      run("flood readiness lost mid-chunk", () -> readinessLoss(global));
      run("partial flood keeps matches", BoundedSearchSelfTest::partialMatches);
      run("handover", BoundedSearchSelfTest::handover);
      run("legitMine", BoundedSearchSelfTest::legitMine);
      run("entities", BoundedSearchSelfTest::entities);
      if (!failures.isEmpty()) throw new AssertionError(failures.size() + " bounded search cases failed", failures.getFirst());
      System.out.println("BoundedSearchSelfTest: all checks passed");
   }

   private static PalettedContainer<BlockState> palette(int size, boolean unusedTarget) {
      var palette = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
      List<BlockState> states = new ArrayList<>();
      states.add(Blocks.AIR.defaultBlockState());
      for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
         if (state.getBlock() != Blocks.DIAMOND_ORE && state != states.getFirst() && states.size() < size) states.add(state);
      }
      if (unusedTarget) states.set(size - 1, Blocks.DIAMOND_ORE.defaultBlockState());
      for (int i = 1; i < size; i++) palette.set(i & 15, (i >> 8) & 15, (i >> 4) & 15, states.get(i));
      if (unusedTarget) palette.set((size - 1) & 15, ((size - 1) >> 8) & 15, ((size - 1) >> 4) & 15, Blocks.AIR.defaultBlockState());
      return palette;
   }
   private static WorldScan.Chunk chunk(PalettedContainer<BlockState> palette) {
      return new WorldScan.Chunk(-64, Collections.nCopies(24, palette), java.util.stream.IntStream.range(0, 24).toArray());
   }
   private static final class Counter {
      long paletteTests, blockReads;
      Block target = Blocks.DIAMOND_ORE;
      long total() { return paletteTests + blockReads; }
      private void count(boolean palette) { if (palette) paletteTests++; else blockReads++; }
      private Set<Block> set(boolean palette) {
         return new AbstractSet<>() {
            public boolean contains(Object block) { count(palette); return block == target; }
            public Iterator<Block> iterator() { return Set.of(target).iterator(); }
            public int size() { return 1; }
         };
      }
      private List<Predicate<BlockState>> comparisons(int targets, boolean palette, boolean lastMatches) {
         List<Predicate<BlockState>> result = new ArrayList<>();
         for (int i = 0; i < targets; i++) {
            boolean match = lastMatches && i == targets - 1;
            result.add(state -> { count(palette); return match; });
         }
         return result;
      }
      WorldScan.Matcher matcher(int targets, boolean lastMatches) {
         return new WorldScan.Matcher(set(true), comparisons(targets, true, lastMatches),
            set(false), comparisons(targets, false, lastMatches));
      }
      void agrees(SearchWork work) {
         require(paletteTests == work.paletteTests() && blockReads == work.blockReads(), "independent palette and block counters");
      }
   }
   private static void comparedReads(PalettedContainer<BlockState> global) {
      Counter counter = new Counter(); counter.target = Blocks.AIR;
      var result = WorldScan.scan(pos -> chunk(global), new ChunkPos(0, 0), 32,
         counter.matcher(3, false), 64);
      require(!result.complete() && result.positions().isEmpty(), "comparison scan incomplete");
      require(result.work().paletteTests() == 0 && counter.total() == result.work().blockReads(), "read comparisons counted exactly");
      require(counter.total() <= WorldScan.MAX_BLOCK_READS && counter.total() > 7_900_000, "compared read budget");
      System.out.println("WorldScan compared reads: palettes=0 reads=" + counter.total() + " searched=" + result.searchedChunks());
   }
   private static void worldEdges(PalettedContainer<BlockState> palette) {
      Counter counter = new Counter();
      var matcher = counter.matcher(1, true);
      var unready = WorldScan.scan(pos -> null, new ChunkPos(-4, -7), 32, matcher, 64);
      require(!unready.complete() && unready.searchedChunks() == 0 && counter.total() == 0
         && unready.unreadyChunks() == 4225 && unready.lookedAtChunks() == 0, "unready chunks do no palette or block work");
      var tall = new WorldScan.Chunk(-128, Collections.nCopies(48, palette), java.util.stream.IntStream.range(0, 48).toArray());
      var limited = WorldScan.scan(pos -> tall, new ChunkPos(-4, -7), 32, matcher, 64);
      require(!limited.complete() && limited.work().blockReads() == 0, "tall world reaches palette cap");
      require(counter.total() == limited.work().paletteTests() && counter.total() <= WorldScan.MAX_PALETTE_TESTS
         && WorldScan.MAX_PALETTE_TESTS - counter.total() < SearchWork.maxPaletteCheck(matcher.targets()), "palette cap reserves maximum step");
      System.out.println("WorldScan tall: palettes=" + counter.total() + " reads=0 searched=" + limited.searchedChunks());
   }
   private static void matchLimits() {
      var target = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.DIAMOND_ORE.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
      var atNegativeHeight = new WorldScan.Chunk(-64, List.of(target, target), new int[]{1, 0});
      Counter nearCount = new Counter();
      var near = WorldScan.scan(pos -> atNegativeHeight, new ChunkPos(-2, -3), 0,
         nearCount.matcher(1, true), 3, -48, 2);
      require(near.positions().size() == 3 && !near.complete() && near.lookedAtChunks() == 1, "near-height match count");
      require(near.positions().stream().allMatch(p -> p.getY() == -48 && p.getX() < 0 && p.getZ() < 0), "negative coordinates and supplied section order");
      require(nearCount.total() == near.work().total() && near.work().blockReads() == 8192, "near match still charges whole section");
      Counter farCount = new Counter();
      var far = WorldScan.scan(pos -> atNegativeHeight, new ChunkPos(0, 0), 0,
         farCount.matcher(1, true), 3, 100, 2);
      require(far.positions().size() == 12 && !far.complete() && farCount.total() == far.work().total(), "four-times maximum when far from height");
   }
   private static void world(String label, PalettedContainer<BlockState> palette, boolean complete, long paletteTests, boolean several) {
      Counter counter = new Counter();
      var matcher = counter.matcher(several ? 3 : 1, true);
      Set<ChunkPos> visited = new HashSet<>();
      int[] lastRing = {0};
      var result = WorldScan.scan(pos -> {
         require(visited.add(pos), "chunk scanned twice");
         int ring = Math.max(Math.abs(pos.x), Math.abs(pos.z));
         require(ring >= lastRing[0], "not nearest first"); lastRing[0] = ring;
         return chunk(palette);
      }, new ChunkPos(0, 0), 32, matcher, 64);
      require(result.complete() == complete, "world completeness");
      counter.agrees(result.work());
      require(result.work().paletteTests() <= WorldScan.MAX_PALETTE_TESTS, "palette limit");
      require(result.work().blockReads() <= WorldScan.MAX_BLOCK_READS, "block limit");
      require(result.positions().isEmpty(), "unused target must not be found");
      if (paletteTests >= 0) require(result.work().paletteTests() == paletteTests, "exact palette count");
      if (complete) require(result.searchedChunks() == 4225 && visited.size() == 4225, "square visited once");
      else require(result.searchedChunks() <= 81 && !visited.isEmpty(), "nearest block-read bound");
      System.out.println("WorldScan " + label + ": palettes=" + result.work().paletteTests() + " reads=" + result.work().blockReads()
         + " searched=" + result.searchedChunks() + " complete=" + result.complete());
   }
   private static void flood(String label, PalettedContainer<BlockState> palette, long total, boolean complete, int tickLimit) {
      Counter counter = new Counter();
      Set<ChunkPos> visited = new HashSet<>();
      ChunkFlood flood = new ChunkFlood(new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return true; }
         public WorldScan.Chunk ready(ChunkPos pos) { require(visited.add(pos), "flood visited twice"); return chunk(palette); }
         public boolean within(ChunkPos pos) { throw new AssertionError("block cursor bypassed"); }
      }, counter.matcher(0, false), total);
      for (int i = 0; i < ChunkOffsets.count(32); i++) flood.enqueue(new ChunkPos(ChunkOffsets.dx(i), ChunkOffsets.dz(i)));
      require(!flood.isFinished() && !flood.failedSearch() && counter.total() == 0, "enqueue does no work");
      int ticks = 0;
      long maxTick = 0;
      while (!flood.isFinished() && ticks <= tickLimit) {
         long before = counter.total(), work = flood.work().total();
         long paletteBefore = counter.paletteTests, blocksBefore = counter.blockReads;
         long measuredPaletteBefore = flood.work().paletteTests(), measuredBlocksBefore = flood.work().blockReads();
         int chunks = flood.searched().size();
         flood.tick(); ticks++;
         long used = counter.total() - before;
         require(used == flood.work().total() - work, "per tick operation count");
         require(counter.paletteTests - paletteBefore == flood.work().paletteTests() - measuredPaletteBefore
            && counter.blockReads - blocksBefore == flood.work().blockReads() - measuredBlocksBefore, "separate per-tick counters");
         counter.agrees(flood.work());
         require(used <= ChunkFlood.WORK_PER_TICK, "tick work limit");
         require(flood.searched().size() - chunks <= ChunkFlood.CHUNKS_PER_TICK, "tick chunk limit");
         maxTick = Math.max(maxTick, used);
      }
      require(ticks <= tickLimit && flood.isFinished() && flood.failedSearch(), "finite flood");
      require(flood.complete() == complete, "flood completeness");
      counter.agrees(flood.work());
      require(flood.work().total() == counter.total() && counter.total() <= total, "total operation count");
      require(flood.queued() == 0 && flood.waiting().isEmpty(), "terminal queues empty");
      if (complete) require(ticks == tickLimit && flood.searched().size() == 4225, "exact flood duration");
      System.out.println("ChunkFlood " + label + " limit=" + total + ": ticks=" + ticks + " palettes=" + flood.work().paletteTests()
         + " reads=" + flood.work().blockReads() + " maxTick=" + maxTick + " searched=" + flood.searched().size());
   }
   private static void lifecycle() {
      Set<ChunkPos> ready = new HashSet<>();
      var empty = new WorldScan.Chunk(0, List.of(), new int[0]);
      ChunkFlood.Port port = new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return ready.contains(pos); }
         public WorldScan.Chunk ready(ChunkPos pos) { return readyNow(pos) ? empty : null; }
         public boolean within(ChunkPos pos) { return false; }
      };
      ChunkFlood waiting = new ChunkFlood(port, null);
      for (int i = 0; i < 64; i++) waiting.enqueue(new ChunkPos(i, 0));
      require(waiting.queued() == 64 && waiting.searched().isEmpty(), "64 callbacks enqueue only");
      waiting.tick();
      for (int i = 1; i < ChunkFlood.SEARCH_WAIT_TICKS - 1; i++) { waiting.tick(); require(!waiting.failedSearch(), "premature wait failure"); }
      waiting.tick();
      require(waiting.isFinished() && !waiting.complete() && waiting.waiting().isEmpty() && waiting.searched().isEmpty(), "waiting expiry");
      System.out.println("ChunkFlood waiting: ticks=" + ChunkFlood.SEARCH_WAIT_TICKS + " work=" + waiting.work().total() + " searched=0");
      ready.add(new ChunkPos(0, 0));
      waiting.tick(); waiting.enqueue(new ChunkPos(0, 0)); waiting.tick();
      require(waiting.isFinished() && !waiting.complete() && waiting.searched().isEmpty(), "unfinished terminal state is immutable");
      ChunkFlood restarted = new ChunkFlood(port, null); restarted.enqueue(new ChunkPos(0, 0)); restarted.tick();
      require(restarted.complete() && restarted.searched().size() == 1, "late chunk gets fresh budget");
      ChunkFlood capped = new ChunkFlood(port, null);
      for (int i = 0; i <= ChunkFlood.MAX_CONSIDERED_CHUNKS; i++) capped.enqueue(new ChunkPos(i, 0));
      require(!capped.isFinished() && !capped.complete() && capped.queued() == ChunkFlood.MAX_CONSIDERED_CHUNKS,
         "memory cap preserves admitted queue");
   }
   private static void nearestSeeds() {
      List<ChunkPos> starts = new ArrayList<>();
      for (int i = ChunkFlood.MAX_CONSIDERED_CHUNKS + 500; i >= 0; i--) starts.add(new ChunkPos(i, 0));
      var nearest = com.player2.playerengine.tasks.movement.SearchChunksExploreTask.nearestStarts(starts, new ChunkPos(0, 0));
      require(nearest.size() == ChunkFlood.MAX_CONSIDERED_CHUNKS + 1 && nearest.getFirst().equals(new ChunkPos(0, 0)),
         "nearest selection precedes truncation, extra seed signals overflow");
      try {
         var type = Class.forName("com.player2.playerengine.tasks.movement.SearchChunksExploreTask$SearchSubTask");
         var constructor = type.getDeclaredConstructors()[0]; constructor.setAccessible(true);
         Object task = constructor.newInstance(null, nearest.getFirst());
         var base = type.getSuperclass();
         var enqueue = base.getDeclaredMethod("enqueue", ChunkPos.class); enqueue.setAccessible(true);
         for (ChunkPos seed : nearest) enqueue.invoke(task, seed);
         var seeds = base.getDeclaredField("seeds"); seeds.setAccessible(true);
         var truncated = base.getDeclaredField("seedsTruncated"); truncated.setAccessible(true);
         require(((Set<?>)seeds.get(task)).size() == ChunkFlood.MAX_CONSIDERED_CHUNKS && truncated.getBoolean(task),
            "pre-start task seeds stay bounded and retain overflow flag");
      } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
      var empty = new WorldScan.Chunk(0, List.of(), new int[0]);
      var flood = new ChunkFlood(new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return true; }
         public WorldScan.Chunk ready(ChunkPos pos) { return empty; }
         public boolean within(ChunkPos pos) { return pos.equals(new ChunkPos(0, 0)); }
      }, null);
      for (ChunkPos pos : nearest) flood.enqueue(pos);
      require(!flood.isFinished() && flood.queued() == ChunkFlood.MAX_CONSIDERED_CHUNKS, "overflow keeps pending work");
      int ticks = 0;
      while (!flood.isFinished() && ticks < 300) {
         int before = flood.searched().size(); flood.tick(); ticks++;
         require(flood.searched().size() - before <= ChunkFlood.CHUNKS_PER_TICK, "overflow drain tick limit");
         require(flood.work().total() <= ChunkFlood.MAX_TOTAL_WORK, "overflow drain total limit");
      }
      require(flood.isFinished() && !flood.complete() && flood.matches().contains(new ChunkPos(0, 0))
         && flood.searched().size() == ChunkFlood.MAX_CONSIDERED_CHUNKS, "nearest match survives unfinished overflow");
      System.out.println("ChunkFlood overflow: ticks=" + ticks + " searched=" + flood.searched().size() + " matches=" + flood.matches().size());
   }

   private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
      var field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
   }
   private static void reportOnce() {
      try {
         var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); field.setAccessible(true);
         var unsafe = (sun.misc.Unsafe)field.get(null);
         var baritone = (TestBaritone)unsafe.allocateInstance(TestBaritone.class);
         baritone.configured = new com.player2.playerengine.automaton.api.Settings();
         baritone.configured.exploreForBlocks.set(false);
         baritone.configured.legitMine.set(false);
         var entity = (ArmorStand)unsafe.allocateInstance(ArmorStand.class);
         var uuid = Entity.class.getDeclaredField("uuid"); uuid.setAccessible(true); uuid.set(entity, UUID.randomUUID());
         baritone.context = (com.player2.playerengine.automaton.api.utils.IEntityContext)java.lang.reflect.Proxy.newProxyInstance(
            BoundedSearchSelfTest.class.getClassLoader(), new Class<?>[]{com.player2.playerengine.automaton.api.utils.IEntityContext.class},
            (proxy, method, args) -> method.getName().equals("entity") ? entity : null);
         var getTo = new com.player2.playerengine.automaton.process.GetToBlockProcess(baritone);
         setField(getTo, "knownLocations", new ArrayList<net.minecraft.core.BlockPos>());
         setField(getTo, "lastScan", WorldScan.Result.unavailable(List.of()));
         for (int i = 0; i < 8; i++) getTo.onTick(false, false);
         require(baritone.messages == 1, "unfinished message once while cancellation unsafe");
         setField(getTo, "emptyResultReported", false);
         setField(getTo, "lastScan", null);
         for (int i = 0; i < 8; i++) getTo.onTick(false, false);
         require(baritone.messages == 2, "complete empty message once per request");
         var mine = new com.player2.playerengine.automaton.process.MineProcess(baritone);
         setField(mine, "filter", new com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup());
         setField(mine, "knownOreLocations", new ArrayList<net.minecraft.core.BlockPos>());
         setField(mine, "lastScan", WorldScan.Result.unavailable(List.of()));
         require(mine.isActive(), "mine request is active before empty result");
         mine.onTick(false, false);
         require(baritone.messages == 3 && !mine.isActive(), "mine reports once then cancels immediately");
         for (int i = 0; i < 8; i++) if (mine.isActive()) mine.onTick(false, false);
         require(baritone.messages == 3, "inactive mine cannot repeat report on subsequent scheduler ticks");
      } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
   }
   private static void expansion() {
      var empty = new WorldScan.Chunk(0, List.of(), new int[0]);
      Set<ChunkPos> visited = new HashSet<>();
      var flood = new ChunkFlood(new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return true; }
         public WorldScan.Chunk ready(ChunkPos pos) { require(visited.add(pos), "expanded chunk visited twice"); return empty; }
         public boolean within(ChunkPos pos) { return Math.abs(pos.x) <= 32 && Math.abs(pos.z) <= 32; }
      }, null);
      flood.enqueue(new ChunkPos(0, 0));
      int ticks = 0;
      while (!flood.isFinished() && ticks < 100) {
         int before = flood.searched().size(); flood.tick(); ticks++;
         require(flood.searched().size() - before <= ChunkFlood.CHUNKS_PER_TICK, "expansion chunk cap");
      }
      require(flood.isFinished() && flood.complete() && flood.matches().size() == 4225 && visited.size() == 4485, "iterative square and boundary");
      System.out.println("ChunkFlood expansion: ticks=" + ticks + " searched=" + visited.size() + " matched=" + flood.matches().size());
   }
   private static void readinessLoss(PalettedContainer<BlockState> global) {
      boolean[] ready = {true};
      Counter counter = new Counter();
      var tall = new WorldScan.Chunk(-64, Collections.nCopies(60, global), java.util.stream.IntStream.range(0, 60).toArray());
      var flood = new ChunkFlood(new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return ready[0]; }
         public WorldScan.Chunk ready(ChunkPos pos) { return ready[0] ? tall : null; }
         public boolean within(ChunkPos pos) { return false; }
      }, counter.matcher(0, false));
      flood.enqueue(new ChunkPos(0, 0)); flood.tick();
      require(!flood.isFinished(), "long chunk yields");
      long before = counter.total();
      ready[0] = false; flood.tick();
      require(counter.total() == before && flood.searched().isEmpty() && !flood.isFinished(), "no read after readiness lost");
      ready[0] = true; flood.tick();
      require(flood.isFinished() && flood.complete() && flood.searched().size() == 1, "paused cursor resumes");
      require(counter.total() == 60L * SearchWork.SECTION_BLOCKS && counter.total() == flood.work().total(), "no repeated sections on resume");
   }
   private static void partialMatches() {
      var palette = palette(32, false);
      palette.set(0, 0, 0, Blocks.DIAMOND_ORE.defaultBlockState());
      Counter counter = new Counter();
      var chunk = new WorldScan.Chunk(0, List.of(palette, palette), new int[]{0, 1});
      var flood = new ChunkFlood(new ChunkFlood.Port() {
         public boolean readyNow(ChunkPos pos) { return true; }
         public WorldScan.Chunk ready(ChunkPos pos) { return chunk; }
         public boolean within(ChunkPos pos) { return false; }
      }, counter.matcher(0, false), 5_000);
      ChunkPos center = new ChunkPos(0, 0); flood.enqueue(center); flood.tick();
      require(flood.isFinished() && !flood.complete() && flood.matches().contains(center), "partial matches retained");
      require(flood.searched().isEmpty() && flood.queued() == 0 && flood.waiting().isEmpty(), "partial chunk not marked searched");
      require(counter.total() == flood.work().total() && counter.total() <= 5_000, "partial match work accounting");
   }
   private static void handover() {
      int wait = com.player2.playerengine.automaton.process.MineProcess.SCAN_WAIT_TICKS;
      require(wait == 600 && wait == com.player2.playerengine.automaton.process.GetToBlockProcess.SCAN_WAIT_TICKS, "scan wait constants");
      var handover = new WorldScan.Handover();
      Executor refused = task -> { throw new java.util.concurrent.RejectedExecutionException(); };
      handover.start(refused, () -> { throw new AssertionError("refused worker ran"); });
      var refusedReply = handover.tick(wait);
      require(refusedReply.result() == null && !handover.pending(), "rejected submission releases pause");
      require(refusedReply.resolve(null).positions().isEmpty() && !refusedReply.resolve(null).complete(), "first missing result is empty unfinished");
      var known = List.of(new net.minecraft.core.BlockPos(2, -32, 7));
      require(refusedReply.resolve(known).positions().equals(known) && !refusedReply.resolve(known).complete(), "later missing result retains known positions");
      handover.start(Runnable::run, () -> { throw new IllegalStateException("scan throws"); });
      require(handover.tick(wait).result() == null, "exception publishes in finally");
      List<Runnable> jobs = new ArrayList<>();
      handover.start(jobs::add, () -> WorldScan.Result.unavailable(List.of()));
      for (int i = 1; i < wait; i++) require(handover.tick(wait) == null, "premature timeout");
      require(handover.tick(wait).result() == null, "missing worker timeout");
      handover.start(jobs::add, () -> WorldScan.Result.unavailable(List.of()));
      require(jobs.size() == 1, "one physical scan at a time");
      for (int i = 1; i < wait; i++) require(handover.tick(wait) == null, "blocked request prematurely times out");
      require(handover.tick(wait).result() == null, "blocked request bounded");
      jobs.removeFirst().run(); require(handover.tick(wait) == null, "late reply dropped");
      handover.start(jobs::add, () -> WorldScan.Result.unavailable(List.of()));
      require(jobs.size() == 1, "slot released after old worker exits");
      handover.cancel(); jobs.removeFirst().run(); require(handover.tick(wait) == null, "cancel fence");
   }
   private static final class TestBaritone extends com.player2.playerengine.automaton.Baritone {
      com.player2.playerengine.automaton.api.Settings configured;
      com.player2.playerengine.automaton.api.utils.IEntityContext context;
      int messages;
      private TestBaritone() { super(null); }
      @Override public com.player2.playerengine.automaton.api.Settings settings() { return configured; }
      @Override public com.player2.playerengine.automaton.api.utils.IEntityContext getEntityContext() { return context; }
      @Override public void logDirect(String message) { messages++; }
      @Override public void logDirect(net.minecraft.network.chat.Component... message) { messages++; }
   }
   private static void legitMine() {
      try {
         var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); field.setAccessible(true);
         var unsafe = (sun.misc.Unsafe)field.get(null);
         var baritone = (TestBaritone)unsafe.allocateInstance(TestBaritone.class);
         baritone.configured = new com.player2.playerengine.automaton.api.Settings();
         var getTo = new com.player2.playerengine.automaton.process.GetToBlockProcess(baritone);
         require(getTo.displayName0().contains("no known locations"), "display name before first result");
         baritone.configured.legitMine.set(true);
         baritone.configured.allowBreak.set(true);
         var mine = new com.player2.playerengine.automaton.process.MineProcess(baritone);
         mine.mine(0, new com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup());
         var scans = mine.getClass().getDeclaredField("scans"); scans.setAccessible(true);
         require(!((WorldScan.Handover)scans.get(mine)).pending(), "legitMine submits no scan");
         // Reach an existing policy exit without requiring a fake world. An accidental first-scan pause
         // happens before this branch and would return REQUEST_PAUSE instead of null.
         baritone.configured.allowBreak.set(false);
         require(mine.onTick(false, true) == null, "legitMine never enters the first-scan pause");
      } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
   }
   private static void entities() {
      try {
         var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); field.setAccessible(true);
         var unsafe = (sun.misc.Unsafe)field.get(null);
         List<Entity> all = new ArrayList<>();
         for (int i = 0; i < 9000; i++) all.add((Entity)unsafe.allocateInstance(ArmorStand.class));
         Entity near = all.getLast();
         var result = LoadedEntityScan.collect(List.of(near), all);
         require(result.entities().getFirst() == near && result.entities().size() == 8192 && !result.complete(), "near-first entity limit");
         Set<Entity> identities = Collections.newSetFromMap(new IdentityHashMap<>());
         identities.addAll(result.entities());
         require(identities.size() == 8192, "entity duplicates");
         require(LoadedEntityScan.collect(List.of(near), List.of(near)).complete(), "complete small entity view");
      } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
   }
}
