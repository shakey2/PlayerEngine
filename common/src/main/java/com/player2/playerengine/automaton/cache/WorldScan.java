package com.player2.playerengine.automaton.cache;

import com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup;
import com.player2.playerengine.chunkloading.ChunkOffsets;
import com.player2.playerengine.util.helpers.SearchWork;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Pure, bounded section scanner. A null source chunk means unready, never absent. */
public final class WorldScan {
   public static final long MAX_PALETTE_TESTS = 32_000_000L;
   public static final long MAX_BLOCK_READS = 8_000_000L;

   /** Request fence shared by the two process owners. Only the tick owner consumes replies. */
   public static final class Handover {
      public record Reply(Result result) {
         /** No result retains the tick owner's current positions, including discoveries since submission. */
         public Result resolve(List<BlockPos> known) {
            return result != null ? result : Result.unavailable(known == null ? List.of() : known);
         }
      }
      private long request;
      private boolean running, pending;
      private int age;
      private Reply reply;
      private java.util.function.Supplier<Result> job;
      private java.util.concurrent.Executor executor;
      public synchronized void cancel() { request++; pending = false; reply = null; job = null; }
      public synchronized boolean pending() { return pending; }
      public synchronized void start(java.util.concurrent.Executor executor, java.util.function.Supplier<Result> job) {
         if (pending) return;
         request++; pending = true; age = 0; reply = null; this.job = job; this.executor = executor;
         submit();
      }
      private void submit() {
         if (running || !pending || reply != null) return;
         long id = request;
         var task = job;
         running = true;
         try {
            executor.execute(() -> {
               Result result = null;
               try { result = task.get(); }
               catch (RuntimeException failure) { /* A missing result is unfinished, never absence. */ }
               finally {
                  synchronized (Handover.this) {
                     running = false;
                     if (pending && request == id) reply = new Reply(result);
                  }
               }
            });
         } catch (RuntimeException refused) { running = false; reply = new Reply(null); }
      }
      public synchronized Reply tick(int waitTicks) {
         if (!pending) return null;
         if (reply != null) {
            Reply result = reply;
            pending = false; reply = null; job = null;
            return result;
         }
         if (++age >= waitTicks) {
            cancel();
            return new Reply(null);
         }
         submit();
         return null;
      }
   }

   public record Chunk(int minY, List<PalettedContainer<BlockState>> sections, int[] order) {}
   @FunctionalInterface public interface Source { Chunk ready(ChunkPos pos); }
   public record Result(List<BlockPos> positions, boolean complete, int searchedChunks, SearchWork work,
                        int unreadyChunks, int lookedAtChunks) {
      public Result(List<BlockPos> positions, boolean complete, int searchedChunks, SearchWork work) {
         this(positions, complete, searchedChunks, work, 0, searchedChunks);
      }
      public static Result unavailable(List<BlockPos> known) {
         return new Result(List.copyOf(known), false, 0, new SearchWork());
      }
   }

   /** The set lookup and each exact comparison are individually charged, including short circuits. */
   public static final class Matcher {
      private final Set<Block> blocks;
      private final List<Predicate<BlockState>> targets;
      private final Set<Block> paletteBlocks;
      private final List<Predicate<BlockState>> paletteTargets;
      public Matcher(Set<Block> blocks, List<Predicate<BlockState>> targets) {
         this(blocks, targets, blocks, targets);
      }
      /** Separate inputs let independent counters observe each phase through its actual lookup/comparison. */
      public Matcher(Set<Block> paletteBlocks, List<Predicate<BlockState>> paletteTargets,
                     Set<Block> blocks, List<Predicate<BlockState>> targets) {
         if (paletteTargets.size() != targets.size()) throw new IllegalArgumentException("Target counts differ between phases");
         this.blocks = blocks;
         this.targets = List.copyOf(targets);
         this.paletteBlocks = paletteBlocks;
         this.paletteTargets = List.copyOf(paletteTargets);
      }
      public static Matcher of(BlockOptionalMetaLookup lookup) {
         Set<Block> blocks = new HashSet<>();
         List<Predicate<BlockState>> targets = new ArrayList<>();
         for (var target : lookup.blocks()) {
            blocks.add(target.getBlock());
            targets.add(target::matches);
         }
         return new Matcher(blocks, targets);
      }
      public int targets() { return targets.size(); }
      public boolean test(BlockState state, SearchWork work, boolean palette) {
         int compared = 0;
         boolean found = false;
         if ((palette ? paletteBlocks : blocks).contains(state.getBlock())) {
            if (targets.isEmpty()) found = true; // Flood compares only the block set.
            else for (var target : palette ? paletteTargets : targets) {
               compared++;
               if (target.test(state)) { found = true; break; }
            }
         }
         if (palette) work.paletteTest(compared); else work.blockRead(compared);
         return found;
      }
      public boolean palette(PalettedContainer<BlockState> states, SearchWork work) {
         return states.maybeHas(state -> test(state, work, true));
      }
      public void read(PalettedContainer<BlockState> states, SearchWork work, java.util.function.Consumer<BlockPos> found,
                       ChunkPos chunk, int y) {
         for (int yy = 0; yy < 16; yy++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            if (test(states.get(x, yy, z), work, false)) found.accept(new BlockPos(chunk.getMinBlockX() + x, y + yy, chunk.getMinBlockZ() + z));
         }
      }
   }

   public static Result scan(Source source, ChunkPos center, int radius, Matcher matcher, int max) {
      return scan(source, center, radius, matcher, max, 0, 0);
   }

   public static Result scan(Source source, ChunkPos center, int radius, Matcher matcher, int max, int playerY, int yLevelThreshold) {
      SearchWork work = new SearchWork();
      List<BlockPos> found = new ArrayList<>();
      boolean complete = true;
      int searched = 0, unready = 0, lookedAt = 0;
      int requested = Math.max(1, max);
      long positionLimit = 4L * requested;
      boolean[] foundWithinY = {false};
      boolean[] positionsDone = {false};
      for (int i = 0; i < ChunkOffsets.count(radius); i++) {
         ChunkPos pos = new ChunkPos(center.x + ChunkOffsets.dx(i), center.z + ChunkOffsets.dz(i));
         Chunk chunk = source.ready(pos);
         if (chunk == null) { complete = false; unready++; continue; }
         lookedAt++;
         for (int index : chunk.order()) {
            var states = chunk.sections().get(index);
            if (states == null) continue;
            if (MAX_PALETTE_TESTS - work.paletteTests() < SearchWork.maxPaletteCheck(matcher.targets()))
               return new Result(found, false, searched, work, unready, lookedAt);
            if (!matcher.palette(states, work)) continue;
            if (MAX_BLOCK_READS - work.blockReads() < SearchWork.maxSectionRead(matcher.targets()))
               return new Result(found, false, searched, work, unready, lookedAt);
            matcher.read(states, work, p -> {
               if (!positionsDone[0]) {
                  if (found.size() < positionLimit) found.add(p);
                  if (Math.abs((long)p.getY() - playerY) < yLevelThreshold) foundWithinY[0] = true;
                  positionsDone[0] = found.size() >= positionLimit || found.size() >= requested && foundWithinY[0];
               }
            }, pos, chunk.minY() + 16 * index);
            if (positionsDone[0])
               return new Result(found, false, searched, work, unready, lookedAt);
         }
         searched++;
      }
      return new Result(found, complete, searched, work, unready, lookedAt);
   }
}
