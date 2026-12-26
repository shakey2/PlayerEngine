package com.player2.playerengine.util.helpers;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.Character;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import net.minecraft.world.entity.LivingEntity;

/**
 * How companions are told apart from players, and from each other, in text for the model (owner request 2026-12-25,
 * round 7): several companions, or a companion and a player, can have the same name. An id is {@code npc:} and the first
 * 8 characters of the body's UUID, as in the log; no player name can contain the colon.
 */
public final class CompanionIds {
   public static final String PREFIX = "npc:";
   private static final int DIGITS = 8;

   private CompanionIds() {
   }

   public static String idOf(UUID body) {
      return PREFIX + body.toString().substring(0, DIGITS);
   }

   /** {@code Ellie (companion npc:e95f9b31)}. */
   public static String label(String name, UUID body) {
      return name + " (companion " + idOf(body) + ")";
   }

   public static String label(PlayerEngineController companion) {
      return label(nameOf(companion), companion.getEntity().getUUID());
   }

   /** What everybody calls the companion, as over its head and in chat. */
   private static String nameOf(PlayerEngineController companion) {
      Character character = companion.getAIPersistantData() == null ? null : companion.getAIPersistantData().getCharacter();
      String called = character == null ? null : character.shortName();
      return called == null || called.isBlank() ? companion.getEntity().getName().getString() : called;
   }

   public static boolean isId(String text) {
      return text != null && text.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
   }

   /** The other companions that are loaded in her dimension, whoever owns them, nearest first. */
   public static List<PlayerEngineController> others(PlayerEngineController mod) {
      LivingEntity self = mod.getEntity();
      List<PlayerEngineController> others = new ArrayList<>();
      for (PlayerEngineController other : PlayerEngineController.staticControllers.values()) {
         LivingEntity body = other.getEntity();
         if (body != null && body != self && body.isAlive() && !body.isRemoved() && body.level() == self.level()) {
            others.add(other);
         }
      }
      others.sort(Comparator.comparingDouble(other -> other.getEntity().distanceToSqr(self)));
      return others;
   }

   /** The companions that an id or a name means, nearest first: at most one for an id, all of that name for a name. */
   public static List<PlayerEngineController> find(PlayerEngineController mod, String idOrName) {
      List<PlayerEngineController> found = new ArrayList<>();
      for (PlayerEngineController other : others(mod)) {
         if (idOf(other.getEntity().getUUID()).equalsIgnoreCase(idOrName)
               || !isId(idOrName) && nameOf(other).equalsIgnoreCase(idOrName)) {
            found.add(other);
         }
      }
      return found;
   }
}
