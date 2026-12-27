package com.player2.playerengine.util.helpers;

import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

/** Bounded near-first view of getAllEntities, excluding multipart entities from the box query. */
public final class LoadedEntityScan {
   public static final int MAX_ENTITY_VISITS = 8_192, NEAR_BLOCKS = 64;
   public record Result(List<Entity> entities, boolean complete) {}
   public static Result scan(ServerLevel level, Entity center) {
      List<Entity> near = new ArrayList<>();
      // Vanilla's LevelEntityGetter contains the same entities as getAllEntities and no dragon parts.
      // Use Level.getEntities' capped overload, filtering parts before they can consume its result cap.
      AABB box = new AABB(center.position(), center.position()).inflate(NEAR_BLOCKS);
      level.getEntities(EntityTypeTest.forClass(Entity.class), box,
         e -> level.getEntity(e.getUUID()) == e, near, MAX_ENTITY_VISITS);
      return collect(near, level.getAllEntities());
   }
   public static Result collect(List<Entity> near, Iterable<Entity> all) {
      List<Entity> result = new ArrayList<>(Math.min(near.size(), MAX_ENTITY_VISITS));
      Set<Entity> seen = Collections.newSetFromMap(new IdentityHashMap<>());
      for (Entity entity : near) {
         if (seen.add(entity)) {
            if (result.size() == MAX_ENTITY_VISITS) return new Result(result, false);
            result.add(entity);
         }
      }
      for (Entity entity : all) {
         if (seen.contains(entity)) continue;
         if (result.size() == MAX_ENTITY_VISITS) return new Result(result, false);
         seen.add(entity); result.add(entity);
      }
      return new Result(result, true);
   }
}
