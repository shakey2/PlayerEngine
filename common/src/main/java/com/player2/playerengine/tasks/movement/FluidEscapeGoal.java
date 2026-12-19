package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.pathing.movement.MovementHelper;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import java.lang.ref.WeakReference;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;

/** Evaluated both during search and while the worker holds PathingBehavior's path plan lock. */
final class FluidEscapeGoal implements Goal {
   private enum Location { UNSAFE, ADJACENT, CLEAR, COOLING_WATER }

   private final WeakReference<LivingEntity> entity;
   private final boolean escapingLava;
   private final float strength;

   static FluidEscapeGoal fromLava(LivingEntity entity, float strength) {
      return new FluidEscapeGoal(entity, true, strength);
   }

   static FluidEscapeGoal fromWater(LivingEntity entity) {
      return new FluidEscapeGoal(entity, false, 1.0F);
   }

   private FluidEscapeGoal(LivingEntity entity, boolean escapingLava, float strength) {
      this.entity = new WeakReference<>(entity);
      this.escapingLava = escapingLava;
      this.strength = strength;
   }

   @Override
   public boolean isInGoal(int x, int y, int z) {
      Location location = classify(x, y, z);
      return location == Location.CLEAR || location == Location.COOLING_WATER;
   }

   @Override
   public double heuristic(int x, int y, int z) {
      return switch (classify(x, y, z)) {
         case UNSAFE -> strength;
         case ADJACENT -> strength * 0.5F;
         case CLEAR -> 0.0;
         case COOLING_WATER -> -100.0;
      };
   }

   private Location classify(int x, int y, int z) {
      LivingEntity owner = entity.get();
      if (owner == null || owner.isRemoved() || !(owner.level() instanceof ServerLevel level)
            || level.isOutsideBuildHeight(y)) {
         return Location.UNSAFE;
      }

      // Keep the level and scratch position local. The same goal can run concurrently on two threads.
      ServerChunkManagerAccessor chunks = (ServerChunkManagerAccessor)level.getChunkSource();
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
      BlockState center = read(chunks, pos);
      if (center == null || hazardous(center)) {
         return Location.UNSAFE;
      }
      for (int dx = -1; dx <= 1; dx++) {
         for (int dz = -1; dz <= 1; dz++) {
            if (dx == 0 && dz == 0) continue;
            BlockState neighbor = read(chunks, pos.set(x + dx, y, z + dz));
            if (neighbor == null || hazardous(neighbor)) {
               return Location.ADJACENT;
            }
         }
      }
      return escapingLava && MovementHelper.isWater(center) ? Location.COOLING_WATER : Location.CLEAR;
   }

   private boolean hazardous(BlockState state) {
      return escapingLava ? MovementHelper.isLava(state) : MovementHelper.isWater(state);
   }

   // Level.getBlockState can join the server thread. Resolve only ticking chunks, with no
   // cached chunk or air fallback: an unavailable cell cannot certify a safe destination.
   @Nullable
   private static BlockState read(ServerChunkManagerAccessor chunks, BlockPos pos) {
      LevelChunk chunk = chunks.automatone$getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
      return chunk == null || chunk.isEmpty() ? null : chunk.getBlockState(pos);
   }
}
