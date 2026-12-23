/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.player2.playerengine.automaton.cache;

import com.player2.playerengine.automaton.api.cache.IWorldScanner;
import com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup;
import com.player2.playerengine.automaton.api.utils.IEntityContext;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.PalettedContainer;

public enum WorldScanner implements IWorldScanner {
   INSTANCE;

   public static final int SECTION_HEIGHT = 16;

   public static WorldScan.Chunk readyChunk(ServerLevel level, ChunkPos pos, int playerY) {
      if (!com.player2.playerengine.util.helpers.ChunkReadiness.isReady(level, pos.x, pos.z)) return null;
      ChunkAccess chunk = ((ServerChunkManagerAccessor) level.getChunkSource()).automatone$getChunkNow(pos.x, pos.z);
      if (chunk == null) return null;
      var sections = new ArrayList<PalettedContainer<BlockState>>();
      for (var section : chunk.getSections()) sections.add(section == null ? null : section.getStates());
      int playerSection = level.getSectionIndex(playerY);
      int[] order = IntStream.range(0, sections.size()).boxed()
         .sorted(Comparator.comparingInt(y -> Math.abs(y - playerSection))).mapToInt(Integer::intValue).toArray();
      return new WorldScan.Chunk(chunk.getMinBuildHeight(), sections, order);
   }

   public WorldScan.Result scanChunkRadiusResult(IEntityContext ctx, BlockOptionalMetaLookup filter, int max, int radius) {
      return scanChunkRadiusResult(ctx, filter, max, 10, radius);
   }

   public WorldScan.Result scanChunkRadiusResult(IEntityContext ctx, BlockOptionalMetaLookup filter, int max, int yLevelThreshold, int radius) {
      if (filter.blocks().isEmpty()) return new WorldScan.Result(List.of(), true, 0, new com.player2.playerengine.util.helpers.SearchWork());
      ServerLevel level = ctx.world();
      BlockPos feet = ctx.feetPos();
      return WorldScan.scan(pos -> readyChunk(level, pos, feet.getY()), new ChunkPos(feet),
         Math.max(0, Math.min(com.player2.playerengine.chunkloading.ChunkOffsets.MAX_RADIUS, radius)), WorldScan.Matcher.of(filter), max, feet.getY(), yLevelThreshold);
   }

   @Override
   public List<BlockPos> scanChunkRadius(IEntityContext ctx, BlockOptionalMetaLookup filter, int max, int yLevelThreshold, int maxSearchRadius) {
      return scanChunkRadiusResult(ctx, filter, max, yLevelThreshold, maxSearchRadius).positions();
   }

   @Override
   public List<BlockPos> scanChunk(IEntityContext ctx, BlockOptionalMetaLookup filter, ChunkPos pos, int max, int yLevelThreshold) {
      if (filter.blocks().isEmpty()) return List.of();
      return WorldScan.scan(p -> readyChunk(ctx.world(), p, ctx.feetPos().getY()), pos, 0, WorldScan.Matcher.of(filter), max,
         ctx.feetPos().getY(), yLevelThreshold).positions();
   }

   @Override public int repack(IEntityContext ctx) { return repack(ctx, 40); }

   @Override
   public int repack(IEntityContext ctx, int range) {
      int bounded = Math.max(0, Math.min(40, range));
      ChunkPos center = new ChunkPos(ctx.feetPos());
      int queued = 0;
      for (int x = center.x - bounded; x <= center.x + bounded; x++) {
         for (int z = center.z - bounded; z <= center.z + bounded; z++) {
            if (com.player2.playerengine.util.helpers.ChunkReadiness.isReady(ctx.world(), x, z)) queued++;
         }
      }
      return queued;
   }
}
