package com.player2.playerengine.autonomy;

import java.util.List;
import java.util.UUID;

/**
 * One autonomy message's data and its model-facing text. requester, requesterName and payerName are null and request
 * is 0 unless the message continues a player's request. lastCommand is null when there is none.
 */
public record AutonomyMessage(UUID requester, String requesterName, String payerName, long request,
                              String lastCommand, List<String> lastActions, List<String> reports,
                              List<String> heardNearby) {
   public static final AutonomyMessage EMPTY =
         new AutonomyMessage(null, null, null, 0L, null, List.of(), List.of(), List.of());
   /** For {@link #autonomyText}: the reply field {@code lookup} is not offered at all. */
   public static final int NO_LOOKUP = -1;

   /** The envelope's {@code userMessage}. */
   public String userMessage(String companionName) {
      return "You are " + companionName + ". Continue acting as yourself.";
   }

   /** The envelope's {@code autonomy} field. */
   public String autonomyText(int lookupsLeft) {
      boolean request = requester != null;
      StringBuilder text = new StringBuilder();
      text.append(request
            ? "You are still working on a request from " + requesterName + "."
            : "Nobody is waiting for an answer, and nobody gave you a task. Earlier player messages were already "
                  + "handled; do not repeat them.");
      text.append("\nYou are your own person. Decide for yourself what you want to do now, as the character described "
            + "above: go by who you are, what you remember, what is around you and how you are doing.");
      text.append("\nDoing nothing for now is a fine choice. If you want to act, use one command.");
      if (!request) {
         // Each example is a real command: goto, get or mine, scan, follow. Nothing that builds.
         text.append(" For example, you could walk somewhere nearby to explore, gather something useful, look around "
               + "for something, or follow your owner for a while.");
      }
      text.append("\nIf there is nothing you want to say, leave \"message\" empty. If you do not want to act now, "
            + "leave \"command\" empty.");
      if (lookupsLeft >= 0) {
         text.append("\nTo see how a command works, put what you want to do in the field \"lookup\" and leave "
               + "\"command\" empty.");
         text.append("\nLookups left: ").append(lookupsLeft).append('.');
         if (lookupsLeft == 0) {
            text.append(" Choose from what you know now, or do nothing.");
         }
      }
      return text.toString();
   }
}
