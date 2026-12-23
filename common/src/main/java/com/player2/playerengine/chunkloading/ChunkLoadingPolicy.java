package com.player2.playerengine.chunkloading;

/**
 * The only place that decides whether a companion's chunks are held and how far: the plan's settings table.
 */
public final class ChunkLoadingPolicy {
   /** Range limits and default: the limits of the simulation-distance slider, and its value here. */
   public static final int MIN_RANGE = 5;
   public static final int MAX_RANGE = 32;
   public static final int DEFAULT_RANGE = 12;

   /** Why the companion's own controls are locked. */
   public enum Lock {
      NONE,
      GLOBAL_OVERRIDE,
      SERVER_OFF
   }

   /** The hub's global values, read in singleplayer and LAN and on a dedicated server; {@code enabled} is null while unset. */
   public record Global(Boolean enabled, int range, boolean override) {
   }

   /** The server values, read on a dedicated server only. */
   public record Server(boolean overrides, boolean enabled, int maxRange) {
   }

   /** What applies to one companion. */
   public record Effective(boolean enabled, int range, int maxRange, Lock lock) {
   }

   private ChunkLoadingPolicy() {
   }

   public static Effective resolve(boolean dedicated, Global global, Server server, CompanionChunkSettings own) {
      CompanionChunkSettings mine = own == null ? CompanionChunkSettings.UNSET : own;
      int globalRange = clampRange(global.range());
      int ownOrGlobalRange = mine.range() == null ? globalRange : clampRange(mine.range());

      // Singleplayer and LAN: the server values are never read.
      if (!dedicated) {
         if (global.override()) {
            return new Effective(orElse(global.enabled(), true), globalRange, MAX_RANGE, Lock.GLOBAL_OVERRIDE);
         }
         return new Effective(orElse(mine.enabled(), orElse(global.enabled(), true)),
               ownOrGlobalRange, MAX_RANGE, Lock.NONE);
      }

      // Dedicated: the singleplayer override is never read.
      if (!server.overrides()) {
         return new Effective(orElse(mine.enabled(), orElse(global.enabled(), false)),
               ownOrGlobalRange, MAX_RANGE, Lock.NONE);
      }
      int limit = clampRange(server.maxRange());
      // The limit caps what applies; the stored value is kept and comes back when the limit is raised.
      int range = Math.min(ownOrGlobalRange, limit);
      if (!server.enabled()) {
         return new Effective(false, range, limit, Lock.SERVER_OFF);
      }
      // With the switch on, a companion that never chose is on.
      return new Effective(orElse(mine.enabled(), true), range, limit, Lock.NONE);
   }

   /** A range inside {@link #MIN_RANGE}..{@link #MAX_RANGE}. */
   public static int clampRange(int range) {
      return Math.max(MIN_RANGE, Math.min(MAX_RANGE, range));
   }

   private static boolean orElse(Boolean value, boolean fallback) {
      return value == null ? fallback : value;
   }
}
