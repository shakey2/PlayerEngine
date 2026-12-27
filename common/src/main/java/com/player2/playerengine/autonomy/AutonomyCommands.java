package com.player2.playerengine.autonomy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Which commands only a player can ask for, and what the pulse has to know about a command line. */
public final class AutonomyCommands {
   public static final Set<String> PLAYER_ONLY = Set.of(
         "set_default_state", "hero", "stop", "chatclef", "set_attack_hostiles", "resetmemory", "reload_settings");
   /** Commands that never end by themselves. */
   private static final Set<String> ENDLESS = Set.of("follow", "fish");
   private static final Set<String> GESTURES = Set.of("bodylang");
   /** Commands that count as having started nothing. */
   private static final Set<String> STARTS_NOTHING = Set.of("bodylang", "idle");

   private AutonomyCommands() {
   }

   /** The command names of a line {@code a;b}, in lower case and without the prefix. */
   static List<String> names(String line) {
      List<String> names = new ArrayList<>();
      for (String part : (line == null ? "" : line).split(";")) {
         String name = part.strip();
         if (name.startsWith("@")) {
            name = name.substring(1).strip();
         }
         if (!name.isEmpty()) {
            names.add(name.split("\\s+", 2)[0].toLowerCase(Locale.ROOT));
         }
      }
      return names;
   }

   static boolean endless(String line) {
      return names(line).stream().anyMatch(ENDLESS::contains);
   }

   /** The first command of a line that never ends by itself, or null: the one that keeps the line going. */
   static String firstEndless(String line) {
      return names(line).stream().filter(ENDLESS::contains).findFirst().orElse(null);
   }

   static boolean onlyGestures(String line) {
      return GESTURES.containsAll(names(line));
   }

   static boolean startsNothing(String line) {
      return STARTS_NOTHING.containsAll(names(line));
   }

   /** Only stop, gestures and idle: a line that asks for no work (round 5). */
   static boolean onlyStopsOrGestures(String line) {
      return STOP_OR_GESTURES.containsAll(names(line));
   }

   private static final Set<String> STOP_OR_GESTURES = Set.of("stop", "bodylang", "idle");
}
