package com.player2.playerengine.util.helpers;

import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * The one meaning of "loaded". A chunk is ready when it and its eight neighbours are full and it is at
 * block-ticking level. None of these checks loads, generates or waits for a chunk.
 */
public final class ChunkReadiness {
   private ChunkReadiness() {
   }

   /** Whether the chunk is ready. A level without the non-blocking chunk accessor is never ready. */
   public static boolean isReady(Level level, int chunkX, int chunkZ) {
      return level.getChunkSource() instanceof ServerChunkManagerAccessor chunks
            && chunks.automatone$getChunkNow(chunkX, chunkZ) != null;
   }

   /** Whether the position is inside the build height and its chunk is ready. */
   public static boolean isReady(Level level, BlockPos pos) {
      return !level.isOutsideBuildHeight(pos) && isReady(level, pos.getX() >> 4, pos.getZ() >> 4);
   }

   /**
    * Whether the chunk has been requested, which is also true while it is still loading. "Requested, not ready"
    * is this without {@link #isReady(Level, int, int)}. Never a reason to read a block.
    */
   public static boolean isRequested(Level level, int chunkX, int chunkZ) {
      return level.getChunkSource().hasChunk(chunkX, chunkZ);
   }
}
