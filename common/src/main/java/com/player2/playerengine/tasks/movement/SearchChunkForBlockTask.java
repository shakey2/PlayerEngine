package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.Task;
import java.util.Arrays;
import java.util.HashSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import org.apache.commons.lang3.ArrayUtils;

public class SearchChunkForBlockTask extends SearchChunksExploreTask {
   private final HashSet<Block> toSearchFor = new HashSet<>();

   public SearchChunkForBlockTask(Block... blocks) {
      this.toSearchFor.addAll(Arrays.asList(blocks));
   }

   @Override
   protected java.util.Set<Block> searchBlocks() { return this.toSearchFor; }

   @Override
   protected boolean isChunkWithinSearchSpace(PlayerEngineController mod, ChunkPos pos) {
      return !com.player2.playerengine.automaton.cache.WorldScan.scan(
         p -> com.player2.playerengine.automaton.cache.WorldScanner.readyChunk(mod.getWorld(), p, mod.getPlayer().getBlockY()),
         pos, 0, new com.player2.playerengine.automaton.cache.WorldScan.Matcher(this.toSearchFor, java.util.List.of()), 1).positions().isEmpty();
   }

   @Override
   protected boolean isEqual(Task other) {
      return other instanceof SearchChunkForBlockTask blockTask
         ? Arrays.equals(blockTask.toSearchFor.toArray(Block[]::new), this.toSearchFor.toArray(Block[]::new))
         : false;
   }

   @Override
   protected String toDebugString() {
      return "Searching chunk for blocks " + ArrayUtils.toString(this.toSearchFor.toArray(Block[]::new));
   }
}
