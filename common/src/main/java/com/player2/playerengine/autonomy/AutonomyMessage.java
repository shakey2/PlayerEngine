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

   /**
    * The heartbeat question of a free-time message (owner decision 2026-12-24, heartbeat round 1): what the character
    * wants, then whether it is content; no examples, so no command is favoured.
    */
   static final String FREE_TIME_TEXT = """
         This is your free time. Nobody is waiting for an answer, and earlier player messages were already handled; do not repeat them.
         What, if anything, would you personally want to be different a minute from now?
         Let your character, relationships, memories and what just happened decide what matters to you.
         First check whether you are already content. Things nearby are not things you need just because they are there; do not invent chores, shortages or reasons to stockpile.
         If nothing interests or worries you right now, reply {"reason":"settled","command":"","message":""}.
         Otherwise choose one concrete outcome you care about and take one achievable step toward it with one command. Keep at an unfinished aim while it still matters, stop when you have enough, and do not repeat a failed attempt unless something changed.
         Decide separately whether to speak. Usually leave "message" empty, even when acting.""";

   /**
    * For a turn started because another companion named this one (fix rounds 1 and 2): the free-time text without
    * "nobody is waiting for an answer", and with the speech line replaced by one that invites an answer.
    */
   static final String SPOKEN_TO_TEXT = FREE_TIME_TEXT
         .replace("Nobody is waiting for an answer, and earlier player messages", "Earlier player messages")
         .replace("\nDecide separately whether to speak. Usually leave \"message\" empty, even when acting.",
               "\nAnother companion near you spoke to you; see heardNearby. Answer them in \"message\" if you want to; "
                     + "otherwise leave it empty.");

   /**
    * A player turn's reminder while autonomous mode is on and nothing holds it (heartbeat round 1; wording of fix
    * round 1, after the replay).
    */
   public static final String RESUME_OFFER = "Autonomous mode is on. Only if the player wants you to go off and decide "
         + "for yourself (for example \"do your own thing\" or \"find something to do\"), leave command empty and add "
         + "\"autonomy\":\"resume\" to your JSON reply, like "
         + "{\"reason\":\"...\",\"command\":\"\",\"message\":\"...\",\"autonomy\":\"resume\"}; you will choose for "
         + "yourself in a moment. Never add it when the player wants you to come along, follow, stay, wait or do a "
         + "specific job.";
   /** A player turn's reminder while a stop or an order holds autonomous mode (heartbeat round 1, fix round 1). */
   public static final String RESUME_OFFER_HELD = "Only if the player wants you to go off and decide for yourself (for "
         + "example \"do your own thing\" or \"find something to do\"), leave command empty and add "
         + "\"autonomy\":\"resume\" to your JSON reply, like "
         + "{\"reason\":\"...\",\"command\":\"\",\"message\":\"...\",\"autonomy\":\"resume\"}. That ends the current "
         + "order. Never add it when the player wants you to come along, follow, stay, wait or do a specific job.";

   /** The envelope's {@code autonomy} field. */
   public String autonomyText(int lookupsLeft) {
      return autonomyText(lookupsLeft, false);
   }

   /**
    * The envelope's {@code autonomy} field. spokenTo: the turn was started because another companion named this one;
    * only a turn without a requester uses it.
    */
   public String autonomyText(int lookupsLeft, boolean spokenTo) {
      StringBuilder text = new StringBuilder();
      if (requester != null) {
         text.append("You are still working on a request from ").append(requesterName)
               .append(". Take the next step toward finishing it with one command.");
         text.append("\nIf it is finished or cannot go further, leave \"command\" empty and say so briefly in "
               + "\"message\" if that helps ").append(requesterName).append('.');
      } else {
         text.append(spokenTo ? SPOKEN_TO_TEXT : FREE_TIME_TEXT);
      }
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

   /**
    * Call 1 of her own decision (owner decision 2026-12-24, round 5, tuned in live calls): what she wants, with no
    * commands shown; the reply is {"want": ...}.
    */
   public static final String WANT_TEXT = """
         This is your free time. Nobody is waiting for an answer, and earlier player messages were already handled; do not repeat them.
         What, if anything, would you personally want to be different a few minutes from now?
         Let your character, relationships, memories and what just happened decide what matters to you.
         First check whether you are already content. Things nearby are not things you need just because they are there; do not invent chores, shortages or reasons to stockpile.
         If nothing interests or worries you right now, reply {"want":"settled"}.
         Resting where you are or simply enjoying the moment also means "settled".
         Otherwise say the one thing you want to do next, concretely. You could go somewhere, keep someone company, gather, mine, craft, smelt, farm, fish, fight, build, or put things away in a chest.
         Keep at an unfinished aim while it still matters, stop when you have enough, and do not repeat a failed attempt unless something changed.""";

   /**
    * Owner request 2026-12-25 (round 6): the one sentence for a full bag, and for a nearly full one (at most
    * {@link #NEARLY_FULL_FREE_SLOTS} free main slots: one gathering step often brings that many new kinds of items).
    */
   public static final String FULL_BAG_TEXT = "Your bag is full: new kinds of things you mine or pick up will be left "
         + "on the ground. You can put things away in a chest.";
   public static final String NEARLY_FULL_BAG_TEXT = "Your bag is nearly full: new kinds of things you mine or pick up "
         + "will soon be left on the ground. You can put things away in a chest.";
   public static final int NEARLY_FULL_FREE_SLOTS = 2;

   /** Call 1's question while her attacks are switched off: "fight" is not offered (round 6, A1 review). */
   public static final String WANT_TEXT_WITHOUT_FIGHT = WANT_TEXT.replace(" fish, fight, build,", " fish, build,");

   /** Call 1's question; with the bag sentence only when her bag is full or nearly full (round 6). */
   public static String wantText(int freeMainSlots) {
      return wantText(freeMainSlots, true);
   }

   /** As {@link #wantText(int)}; without "fight" while a player switched her attacks off (round 6, A1 review). */
   public static String wantText(int freeMainSlots, boolean attackHostiles) {
      String question = attackHostiles ? WANT_TEXT : WANT_TEXT_WITHOUT_FIGHT;
      if (freeMainSlots <= 0) return question + "\n" + FULL_BAG_TEXT;
      if (freeMainSlots <= NEARLY_FULL_FREE_SLOTS) return question + "\n" + NEARLY_FULL_BAG_TEXT;
      return question;
   }

   private static final String WANT_OPENING = WANT_TEXT.substring(0, WANT_TEXT.indexOf("First check"));
   private static final String MAY_SETTLE =
         WANT_TEXT.substring(WANT_TEXT.indexOf("First check"), WANT_TEXT.indexOf("You could go somewhere"));
   private static final String FIRST_CHOICE = """
         You have only just arrived here and have done nothing yet, so this time do choose something; "settled" is no answer now.
         Things nearby are not things you need just because they are there; do not invent chores, shortages or reasons to stockpile.
         Say the one thing you want to do first, concretely. \
         """;

   /**
    * As {@link #wantText(int, boolean)}. first: her first decision after a spawn (round 8, owner request 2026-12-26); the
    * player waits to see her act, so being content is not offered this once.
    */
   public static String wantText(int freeMainSlots, boolean attackHostiles, boolean first) {
      String question = wantText(freeMainSlots, attackHostiles);
      return first ? question.replace(MAY_SETTLE, FIRST_CHOICE) : question;
   }

   /** Whether an envelope's autonomy text is call 1's question, in any of its forms (round 6). */
   public static boolean isWantQuestion(String text) {
      return text != null && text.startsWith(WANT_OPENING);
   }

   /** Call 2 of her own decision (round 5): one step toward her want, with the commands that fit it detailed. */
   public static String stepText(String want) {
      return "This is your free time. Nobody is waiting for an answer.\nWhat you want to do now: " + want
            + "\nTake one achievable step toward it with one command. The commands that fit it best are described in "
            + "full in `validCommands`. If none of them can do it, leave \"command\" empty.\nDecide separately "
            + "whether to speak. Usually leave \"message\" empty, even when acting. "
            // Round 7: beside her wish; as a rule in the system prompt she still told of valleys she never saw.
            + "You have found and seen only what this input shows. If what you want to say needs more than that, "
            + "say that you do not know yet, or go and look first.";
   }

   private static final String MAY_SPEAK =
         "Decide separately whether to speak. Usually leave \"message\" empty, even when acting. ";
   private static final int MAX_GREETING_CHARS = 200;

   /** Call 2 of her first decision after a spawn (round 8): hello is {@link #helloText}. */
   public static String stepText(String want, String hello) {
      return stepText(want).replace(MAY_SPEAK, hello + " ");
   }

   /**
    * The hello of her first decision (round 8, owner request 2026-12-26). greeting: the profile's own greeting, shown at
    * a first meeting; Player2 fills an empty one with "placeholder".
    */
   public static String helloText(String ownerName, boolean firstMeeting, String greeting) {
      if (!firstMeeting) {
         return "You are back with " + ownerName + ", whom you know already, and have not spoken yet. This time do speak: "
               + "in \"message\", say a short hello to " + ownerName + " in your own words, then what you are off to do.";
      }
      String usual = greeting == null ? "" : ActionLog.cut(ActionLog.oneLine(greeting), MAX_GREETING_CHARS);
      return "You have just met " + ownerName + " and have not spoken yet. This time do speak: in \"message\", say a short "
            + "hello to " + ownerName + " in your own words, then what you are off to do."
            + (usual.isBlank() || usual.equalsIgnoreCase("placeholder") ? ""
                  : " For the tone only, not to repeat: you usually greet with \"" + usual.replace("\"", "'") + "\".");
   }

   /**
    * The envelope's {@code owner} while the owner is in the companion's dimension (heartbeat round 1).
    * previousDistance is negative when there is no earlier value; elapsedTicks is the game time since it.
    */
   public static String ownerLine(String ownerName, int distance, int previousDistance, long elapsedTicks) {
      String now = ownerName + " is " + blocks(distance) + " away";
      if (previousDistance < 0) {
         return now + ".";
      }
      String ago = elapsed(elapsedTicks) + " ago";
      int change = distance - previousDistance;
      if (Math.abs(change) >= 3) {
         return now + (change > 0 ? " and walking away" : " and coming closer") + " (was " + blocks(previousDistance)
               + " away " + ago + ").";
      }
      return now + ", about where they were " + ago + ".";
   }

   /** The envelope's {@code owner} while the owner is in another dimension. */
   public static String ownerElsewhere(String ownerName) {
      return ownerName + " is in another dimension.";
   }

   /** The envelope's {@code time}, from {@code Level.getDayTime()}. */
   public static String timeOfDay(long dayTime) {
      long time = Math.floorMod(dayTime, 24_000L);
      if (time < 1_000) {
         return "early morning, the sun is rising";
      }
      if (time < 5_000) {
         return "morning";
      }
      if (time < 7_000) {
         return "midday";
      }
      if (time < 11_000) {
         return "afternoon";
      }
      if (time < 12_000) {
         return "late afternoon, daylight is fading";
      }
      if (time < 13_000) {
         return "sunset, it is getting dark";
      }
      return time < 22_300 ? "night" : "dawn, it is getting light";
   }

   private static String blocks(int count) {
      return count + (count == 1 ? " block" : " blocks");
   }

   /** Under a minute in seconds, else in whole minutes. */
   private static String elapsed(long ticks) {
      long seconds = Math.max(0L, ticks) / 20L;
      if (seconds < 60L) {
         return seconds + (seconds == 1L ? " second" : " seconds");
      }
      long minutes = seconds / 60L;
      return minutes + (minutes == 1L ? " minute" : " minutes");
   }
}
