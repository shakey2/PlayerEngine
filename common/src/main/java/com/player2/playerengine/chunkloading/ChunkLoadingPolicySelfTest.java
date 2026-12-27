package com.player2.playerengine.chunkloading;

import com.player2.playerengine.chunkloading.ChunkLoadingPolicy.Effective;
import com.player2.playerengine.chunkloading.ChunkLoadingPolicy.Global;
import com.player2.playerengine.chunkloading.ChunkLoadingPolicy.Lock;
import com.player2.playerengine.chunkloading.ChunkLoadingPolicy.Server;

/** Every row and rule of the chunk-loading plan's settings table. */
public final class ChunkLoadingPolicySelfTest {
   private static final Boolean[] SWITCHES = {null, Boolean.TRUE, Boolean.FALSE};
   private static final Integer[] RANGES = {null, 5, 12, 20, 32};

   private ChunkLoadingPolicySelfTest() {
   }

   public static void main(String[] args) {
      everyCombination();
      defaults();
      unsetAgainstEqual();
      aboveTheLimitAndBack();
      rangeLimits();
      System.out.println("ChunkLoadingPolicySelfTest: all checks passed");
   }

   /**
    * Every value of every input, for singleplayer and LAN (both not dedicated) and dedicated, with the server
    * override on and off. The expectation is written row by row from the table.
    */
   private static void everyCombination() {
      for (boolean dedicated : new boolean[]{false, true}) {
         for (boolean override : new boolean[]{false, true}) {
            for (boolean serverOverrides : new boolean[]{false, true}) {
               for (boolean serverOn : new boolean[]{false, true}) {
                  for (int limit : new int[]{5, 12, 32}) {
                     for (Boolean globalOn : SWITCHES) {
                        for (int globalRange : new int[]{5, 12, 32}) {
                           for (Boolean ownOn : SWITCHES) {
                              for (Integer ownRange : RANGES) {
                                 row(dedicated, new Global(globalOn, globalRange, override),
                                       new Server(serverOverrides, serverOn, limit),
                                       new CompanionChunkSettings(ownOn, ownRange));
                              }
                           }
                        }
                     }
                  }
               }
            }
         }
      }
   }

   private static void row(boolean dedicated, Global global, Server server, CompanionChunkSettings own) {
      int chosen = own.range() != null ? own.range() : global.range();
      Effective expected;
      if (!dedicated && !global.override()) {
         boolean on = own.enabled() != null ? own.enabled() : global.enabled() == null || global.enabled();
         expected = new Effective(on, chosen, 32, Lock.NONE);
      } else if (!dedicated) {
         boolean on = global.enabled() == null || global.enabled();
         expected = new Effective(on, global.range(), 32, Lock.GLOBAL_OVERRIDE);
      } else if (server.overrides() && !server.enabled()) {
         expected = new Effective(false, Math.min(chosen, server.maxRange()), server.maxRange(), Lock.SERVER_OFF);
      } else if (server.overrides()) {
         boolean on = own.enabled() == null || own.enabled();
         expected = new Effective(on, Math.min(chosen, server.maxRange()), server.maxRange(), Lock.NONE);
      } else {
         boolean on = own.enabled() != null ? own.enabled() : global.enabled() != null && global.enabled();
         expected = new Effective(on, chosen, 32, Lock.NONE);
      }
      Effective actual = ChunkLoadingPolicy.resolve(dedicated, global, server, own);
      check(expected.equals(actual), "dedicated=" + dedicated + " " + global + " " + server + " " + own
            + ": expected " + expected + " but got " + actual);
   }

   private static void defaults() {
      Global global = new Global(null, ChunkLoadingPolicy.DEFAULT_RANGE, false);
      Server server = new Server(true, false, ChunkLoadingPolicy.DEFAULT_RANGE);
      check(ChunkLoadingPolicy.resolve(false, global, server, CompanionChunkSettings.UNSET)
            .equals(new Effective(true, 12, 32, Lock.NONE)), "singleplayer and LAN are on at 12 by default");
      check(ChunkLoadingPolicy.resolve(true, global, server, CompanionChunkSettings.UNSET)
            .equals(new Effective(false, 12, 12, Lock.SERVER_OFF)), "a dedicated server is off by default");
      check(ChunkLoadingPolicy.resolve(false, global, server, null)
                  .equals(ChunkLoadingPolicy.resolve(false, global, server, CompanionChunkSettings.UNSET)),
            "a companion without stored values counts as unset");
   }

   private static void unsetAgainstEqual() {
      Server server = new Server(false, false, 12);
      Global before = new Global(true, 12, false);
      Global after = new Global(false, 20, false);
      CompanionChunkSettings equal = new CompanionChunkSettings(true, 12);
      for (boolean dedicated : new boolean[]{false, true}) {
         check(ChunkLoadingPolicy.resolve(dedicated, before, server, equal).equals(
                     ChunkLoadingPolicy.resolve(dedicated, before, server, CompanionChunkSettings.UNSET)),
               "a stored value equal to the global one gives the same result at first");
         Effective unset = ChunkLoadingPolicy.resolve(dedicated, after, server, CompanionChunkSettings.UNSET);
         check(!unset.enabled() && unset.range() == 20, "an unset value follows the global value");
         Effective set = ChunkLoadingPolicy.resolve(dedicated, after, server, equal);
         check(set.enabled() && set.range() == 12, "a set value stays");
      }
   }

   private static void aboveTheLimitAndBack() {
      Global global = new Global(null, 12, false);
      CompanionChunkSettings own = new CompanionChunkSettings(null, 24);
      Effective capped = ChunkLoadingPolicy.resolve(true, global, new Server(true, true, 8), own);
      check(capped.range() == 8 && capped.maxRange() == 8, "the limit applies to a stored value above it");
      check(own.range() == 24, "the stored value is kept");
      Effective raised = ChunkLoadingPolicy.resolve(true, global, new Server(true, true, 32), own);
      check(raised.range() == 24 && raised.maxRange() == 32, "the stored value comes back");
   }

   private static void rangeLimits() {
      check(ChunkLoadingPolicy.MIN_RANGE == 5 && ChunkLoadingPolicy.MAX_RANGE == 32
            && ChunkLoadingPolicy.DEFAULT_RANGE == 12, "range limits 5 and 32, default 12");
      check(ChunkLoadingPolicy.clampRange(4) == 5 && ChunkLoadingPolicy.clampRange(33) == 32
            && ChunkLoadingPolicy.clampRange(5) == 5 && ChunkLoadingPolicy.clampRange(32) == 32, "clamping");
      Server server = new Server(true, true, 99);
      Effective outside = ChunkLoadingPolicy.resolve(
            false, new Global(null, 4, false), server, new CompanionChunkSettings(null, 33));
      check(outside.range() == 32, "an own range outside the limits is clamped");
      check(ChunkLoadingPolicy.resolve(false, new Global(null, 4, false), server, null).range() == 5,
            "a global range outside the limits is clamped");
      check(ChunkLoadingPolicy.resolve(true, new Global(null, 12, false), server, null).maxRange() == 32,
            "a server limit outside the limits is clamped");
      check(ChunkOffsets.count(5) == 121 && ChunkOffsets.count(12) == 625 && ChunkOffsets.count(32) == 4225,
            "range r is (2r+1)^2 chunks");
   }

   private static void check(boolean condition, String message) {
      if (!condition) {
         throw new AssertionError("Chunk loading policy self-test failed: " + message);
      }
   }
}
