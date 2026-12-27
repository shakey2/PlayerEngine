package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.tasks.base.Task;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.world.level.ChunkPos;

public abstract class SearchChunksExploreTask extends Task {
   private final Object searcherMutex = new Object();
   private final Set<ChunkPos> alreadyExplored = new HashSet<>();
   private ChunkSearchTask searcher;
   private java.util.function.Consumer<ChunkPos> chunkLoadCallback;

   protected ChunkPos getBestChunkOverride(PlayerEngineController mod, List<ChunkPos> chunks) {
      return null;
   }

   @Override
   protected void onStart() {
      this.chunkLoadCallback = this::onChunkLoad;
      this.controller.getChunkTracker().addLoadCallback(this.chunkLoadCallback);
      this.resetSearch();
   }

   @Override
   protected Task onTick() {
      synchronized (this.searcherMutex) {
         if (this.searcher == null) {
            this.setDebugState("Exploring/Searching for valid chunk");
            return this.getWanderTask();
         } else {
            if (this.searcher.isActive() && this.searcher.isFinished()) {
               Debug.logWarning("Target object search failed.");
               this.alreadyExplored.addAll(this.searcher.getSearchedChunks());
               this.searcher = null;
            } else if (this.searcher.finished()) {
               this.setDebugState("Searching for target object...");
               Debug.logMessage("Search finished.");
               this.alreadyExplored.addAll(this.searcher.getSearchedChunks());
               this.searcher = null;
            }

            this.setDebugState("Searching within chunks...");
            return this.searcher;
         }
      }
   }

   @Override
   protected void onStop(Task interruptTask) {
      if (this.chunkLoadCallback != null) {
         this.controller.getChunkTracker().removeLoadCallback(this.chunkLoadCallback);
         this.chunkLoadCallback = null;
      }
   }

   private void onChunkLoad(ChunkPos pos) {
      synchronized (this.searcherMutex) {
         if (!this.isActive()) return;
         if (this.searcher != null && this.searcher.finished()) {
            this.alreadyExplored.addAll(this.searcher.getSearchedChunks());
            this.searcher = null;
         }
         if (this.alreadyExplored.contains(pos)) return;
         if (this.searcher == null) this.searcher = new SearchSubTask(pos);
         this.searcher.enqueue(pos);
      }
   }

   protected Task getWanderTask() {
      return new TimeoutWanderTask(true); // EXPLORATION
   }

   public boolean failedSearch() {
      return this.searcher == null;
   }

   public void resetSearch() {
      this.searcher = null;
      this.alreadyExplored.clear();

      var center = new ChunkPos(this.controller.getPlayer().blockPosition());
      var starts = nearestStarts(this.controller.getChunkTracker().getLoadedChunks(), center);
      this.searcher = new SearchSubTask(starts.isEmpty() ? center : starts.getFirst());
      for (ChunkPos pos : starts) this.searcher.enqueue(pos);
   }

   /** Bounded top-k selection, then distance order. The extra seed records overflow. */
   public static List<ChunkPos> nearestStarts(Iterable<ChunkPos> loaded, ChunkPos center) {
      java.util.Comparator<ChunkPos> order = java.util.Comparator
         .comparingLong((ChunkPos p) -> Math.max(Math.abs((long)p.x - center.x), Math.abs((long)p.z - center.z)))
         .thenComparingInt(p -> p.x).thenComparingInt(p -> p.z);
      int limit = ChunkFlood.MAX_CONSIDERED_CHUNKS + 1;
      var nearest = new java.util.TreeSet<ChunkPos>(order);
      for (ChunkPos pos : loaded) {
         nearest.add(pos);
         if (nearest.size() > limit) nearest.pollLast();
      }
      return List.copyOf(nearest);
   }

   protected java.util.Set<net.minecraft.world.level.block.Block> searchBlocks() { return null; }

   protected abstract boolean isChunkWithinSearchSpace(PlayerEngineController var1, ChunkPos var2);

   class SearchSubTask extends ChunkSearchTask {
      public SearchSubTask(ChunkPos start) {
         super(start);
      }

      @Override
      protected java.util.Set<net.minecraft.world.level.block.Block> searchBlocks() { return SearchChunksExploreTask.this.searchBlocks(); }

      @Override
      protected boolean isChunkPartOfSearchSpace(PlayerEngineController mod, ChunkPos pos) {
         return SearchChunksExploreTask.this.isChunkWithinSearchSpace(mod, pos);
      }

      @Override
      public ChunkPos getBestChunk(PlayerEngineController mod, List<ChunkPos> chunks) {
         ChunkPos override = SearchChunksExploreTask.this.getBestChunkOverride(mod, chunks);
         return override != null ? override : super.getBestChunk(mod, chunks);
      }

      @Override
      protected boolean isChunkSearchEqual(ChunkSearchTask other) {
         return other == this;
      }

      @Override
      protected String toDebugString() {
         return "Searching chunks...";
      }
   }
}
