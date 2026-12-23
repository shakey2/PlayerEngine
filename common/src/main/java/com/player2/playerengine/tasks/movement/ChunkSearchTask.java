package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

abstract class ChunkSearchTask extends Task {
   private final BlockPos startPoint;
   private final Object searchMutex = new Object();
   private final Set<ChunkPos> seeds = new java.util.LinkedHashSet<>();
   private ChunkFlood flood;
   private boolean seedsTruncated;
   private java.util.function.Consumer<ChunkPos> chunkLoadCallback;

   public ChunkSearchTask(BlockPos startPoint) {
      this.startPoint = startPoint;
   }

   public ChunkSearchTask(ChunkPos chunkPos) {
      this(chunkPos.getWorldPosition().offset(1, 1, 1));
   }

   public void enqueue(ChunkPos pos) {
      synchronized (this.searchMutex) {
         if (this.flood != null) this.flood.enqueue(pos);
         else if (!this.seeds.contains(pos)) {
            if (this.seeds.size() < ChunkFlood.MAX_CONSIDERED_CHUNKS) this.seeds.add(pos);
            else this.seedsTruncated = true;
         }
      }
   }

   public Set<ChunkPos> getSearchedChunks() { return this.flood == null ? Set.of() : this.flood.searched(); }
   public boolean finished() { return this.flood != null && this.flood.isFinished(); }
   protected Set<net.minecraft.world.level.block.Block> searchBlocks() { return null; }

   @Override
   protected void onStart() {
      synchronized (this.searchMutex) {
         if (this.flood == null) {
            var blocks = searchBlocks();
            this.flood = new ChunkFlood(new ChunkFlood.Port() {
               public boolean readyNow(ChunkPos pos) { return com.player2.playerengine.util.helpers.ChunkReadiness.isReady(controller.getWorld(), pos.x, pos.z); }
               public com.player2.playerengine.automaton.cache.WorldScan.Chunk ready(ChunkPos pos) {
                  return com.player2.playerengine.automaton.cache.WorldScanner.readyChunk(controller.getWorld(), pos, controller.getPlayer().getBlockY());
               }
               public boolean within(ChunkPos pos) { return isChunkPartOfSearchSpace(controller, pos); }
            }, blocks == null ? null : new com.player2.playerengine.automaton.cache.WorldScan.Matcher(blocks, List.of()));
            this.flood.enqueue(new ChunkPos(this.startPoint));
            for (ChunkPos seed : this.seeds) this.flood.enqueue(seed);
            if (this.seedsTruncated) this.flood.markIncomplete();
            this.seeds.clear();
         }
      }
      this.chunkLoadCallback = this::enqueue;
      this.controller.getChunkTracker().addLoadCallback(this.chunkLoadCallback);
   }

   @Override
   protected Task onTick() {
      synchronized (this.searchMutex) {
         this.flood.tick();
         if (this.flood.isFinished()) {
            Debug.logMessage("Searched " + this.flood.searched().size() + " chunks; complete=" + this.flood.complete());
            return null;
         }
         ChunkPos closest = this.getBestChunk(this.controller, this.flood.waiting());
         return closest == null ? null : new GetToChunkTask(closest);
      }
   }

   protected ChunkPos getBestChunk(PlayerEngineController mod, List<ChunkPos> chunks) {
      double lowestScore = Double.POSITIVE_INFINITY;
      ChunkPos bestChunk = null;
      if (!chunks.isEmpty()) {
         for (ChunkPos toSearch : chunks) {
            double cx = (toSearch.getMinBlockX() + toSearch.getMaxBlockX() + 1) / 2.0;
            double cz = (toSearch.getMinBlockZ() + toSearch.getMaxBlockZ() + 1) / 2.0;
            double px = mod.getPlayer().getX();
            double pz = mod.getPlayer().getZ();
            double distanceSq = (cx - px) * (cx - px) + (cz - pz) * (cz - pz);
            double distanceToCenterSq = new Vec3(this.startPoint.getX() - cx, 0.0, this.startPoint.getZ() - cz).lengthSqr();
            double score = distanceSq + distanceToCenterSq * 0.8;
            if (score < lowestScore) {
               lowestScore = score;
               bestChunk = toSearch;
            }
         }
      }

      return bestChunk;
   }

   @Override
   protected void onStop(Task interruptTask) {
      if (this.chunkLoadCallback != null) {
         this.controller.getChunkTracker().removeLoadCallback(this.chunkLoadCallback);
         this.chunkLoadCallback = null;
      }
   }

   @Override
   public boolean isFinished() { return this.finished(); }

   @Override
   protected boolean isEqual(Task other) {
      if (other instanceof ChunkSearchTask task) {
         return !task.startPoint.equals(this.startPoint) ? false : this.isChunkSearchEqual(task);
      } else {
         return false;
      }
   }

   protected abstract boolean isChunkPartOfSearchSpace(PlayerEngineController var1, ChunkPos var2);

   protected abstract boolean isChunkSearchEqual(ChunkSearchTask var1);
}
