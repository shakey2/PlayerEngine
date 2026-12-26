package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.AiConversationFeedback;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.network.chat.Component;

/**
 * Says that she can't get where she was sent. Without it she would stand before a closed house and never say why,
 * because she doesn't break in. Server thread.
 */
final class NoRouteNotice {
   private static final long AGAIN_AFTER_MS = 5 * 60_000L;
   private static final Map<PlayerEngineController, Told> LAST = new WeakHashMap<>();

   private record Told(String place, long atMs) {
      boolean covers(String place, long nowMs) {
         return this.place.equals(place) && nowMs - this.atMs < AGAIN_AFTER_MS;
      }
   }

   private NoRouteNotice() {
   }

   /** @param place coordinates or a player's name, the same in every language */
   static void tell(PlayerEngineController mod, String place) {
      tell(mod, place, place);
   }

   /** @param marked the place for the model; a companion's with its id, because a player can have the same name (round 7) */
   static void tell(PlayerEngineController mod, String place, String marked) {
      long now = System.currentTimeMillis();
      Told last = LAST.get(mod);
      if (last != null && last.covers(marked, now)) return;
      LAST.put(mod, new Told(marked, now));
      mod.reportAgenticProgress(Component.translatable("message.playerengine.path.no_route", place), true);
      AiConversationFeedback.deferInfo(mod, "No route to " + marked
            + " so far. I don't break what somebody built, so something may have to be opened for me. I can't get through trapdoors. I keep trying.");
   }
}
