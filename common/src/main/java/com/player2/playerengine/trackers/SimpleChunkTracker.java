package com.player2.playerengine.trackers;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.chunkloading.CompanionChunkHolds;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import dev.architectury.event.events.common.ChunkEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

public class SimpleChunkTracker {
   private final PlayerEngineController mod;
   private final Set<ChunkPos> loaded = new HashSet<>();
   private final List<Consumer<ChunkPos>> loadCallbacks = new ArrayList<>();

   public SimpleChunkTracker(PlayerEngineController mod) {
      this.mod = mod;
      ChunkEvent.LOAD_DATA.register((chunk, level, data) -> this.onLoad(chunk.getPos(), level));
      ChunkEvent.SAVE_DATA.register((chunk, level, data) -> this.onUnload(chunk.getPos()));
   }

   /** In-process chunk-load notifications (safe during gameplay; does not touch Architectury's listener list). */
   public void addLoadCallback(Consumer<ChunkPos> callback) {
      this.loadCallbacks.add(callback);
   }

   public void removeLoadCallback(Consumer<ChunkPos> callback) {
      this.loadCallbacks.remove(callback);
   }

   private void onLoad(ChunkPos pos, Level level) {
      // A chunk at the same position in another level says nothing about this companion's level.
      if (level != this.mod.getWorld()) {
         return;
      }
      this.loaded.add(pos);
      if (!this.loadCallbacks.isEmpty()) {
         for (Consumer<ChunkPos> callback : List.copyOf(this.loadCallbacks)) {
            callback.accept(pos);
         }
      }
   }

   /** For the chunk manager: a held chunk became ready. A newly generated chunk fires no load event. */
   public void onHeldChunkReady(ChunkPos pos) {
      this.onLoad(pos, this.mod.getWorld());
   }

   private void onUnload(ChunkPos pos) {
      this.loaded.remove(pos);
   }

   /**
    * Whether the chunk is ready to be read and worked in ({@link ChunkReadiness#isReady}). A chunk that is
    * requested but still loading is not loaded here: a block read in it would wait on the server thread.
    *
    * <p>Never loads, generates or waits for a chunk, so it is safe in hot loops. It does not use the
    * event-maintained {@link #loaded} set: load events don't fire for newly generated chunks.
    */
   public boolean isChunkLoaded(ChunkPos pos) {
      var world = this.mod.getWorld();
      return world != null && ChunkReadiness.isReady(world, pos.x, pos.z);
   }

   public boolean isChunkLoaded(BlockPos pos) {
      return this.isChunkLoaded(new ChunkPos(pos));
   }

   /**
    * Whether block entities at this chunk, for example a furnace, can make progress. The same test as
    * {@link #isChunkLoaded(ChunkPos)}: a ready chunk is at block-ticking level.
    */
   public boolean isChunkSimulated(ChunkPos pos) {
      return this.isChunkLoaded(pos);
   }

   public boolean isChunkSimulated(BlockPos pos) {
      return this.isChunkSimulated(new ChunkPos(pos));
   }

   /** The ready chunks among those seen loading, the companion's own chunk and the chunks held for it. */
   public List<ChunkPos> getLoadedChunks() {
      Set<ChunkPos> candidates = new LinkedHashSet<>(this.loaded);
      LivingEntity entity = this.mod.getPlayer();
      if (entity != null) {
         candidates.add(entity.chunkPosition());
      }
      // Held chunks count on their own: a newly generated one fires no load event.
      if (entity != null && this.mod.getWorld() != null) {
         candidates.addAll(CompanionChunkHolds.heldChunks(entity.getUUID(), this.mod.getWorld()));
      }
      return candidates.stream().filter(this::isChunkLoaded).collect(Collectors.toList());
   }

   public boolean scanChunk(ChunkPos chunk, Predicate<BlockPos> onBlockStop) {
      if (!this.isChunkLoaded(chunk)) {
         return false;
      } else {
         int bottomY = this.mod.getWorld().getMinBuildHeight();
         int topY = this.mod.getWorld().getMaxBuildHeight();

         for (int xx = chunk.getMinBlockX(); xx <= chunk.getMaxBlockX(); xx++) {
            for (int yy = bottomY; yy <= topY; yy++) {
               for (int zz = chunk.getMinBlockZ(); zz <= chunk.getMaxBlockZ(); zz++) {
                  if (onBlockStop.test(new BlockPos(xx, yy, zz))) {
                     return true;
                  }
               }
            }
         }

         return false;
      }
   }

   public void scanChunk(ChunkPos chunk, Consumer<BlockPos> onBlock) {
      this.scanChunk(chunk, block -> {
         onBlock.accept(block);
         return false;
      });
   }

   public void reset(PlayerEngineController mod) {
      Debug.logInternal("CHUNKS RESET");
      this.loaded.clear();
   }
}
