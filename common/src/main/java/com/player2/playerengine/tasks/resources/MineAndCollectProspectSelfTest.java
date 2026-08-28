package com.player2.playerengine.tasks.resources;

import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** Pure checks for the production no-source eligibility and episode-transition seam. */
public final class MineAndCollectProspectSelfTest {
   private MineAndCollectProspectSelfTest() {
   }

   public static void runAll() {
      Block[] targets = {Blocks.STONE};
      require(MineAndCollectTask.MineOrCollectTask.isProspectEligible(targets, false, false),
            "eligible mining may enter the final no-source prospect branch");
      require(!MineAndCollectTask.MineOrCollectTask.isProspectEligible(null, false, false)
                  && !MineAndCollectTask.MineOrCollectTask.isProspectEligible(new Block[0], false, false)
                  && !MineAndCollectTask.MineOrCollectTask.isProspectEligible(targets, true, false)
                  && !MineAndCollectTask.MineOrCollectTask.isProspectEligible(targets, false, true),
            "empty targets, collect-only, and pause cannot authorize prospecting");

      MineAndCollectTask.MineOrCollectTask.ProspectEpisodeLifecycle<String> continuous =
            new MineAndCollectTask.MineOrCollectTask.ProspectEpisodeLifecycle<>();
      AtomicInteger refreshes = new AtomicInteger();
      String firstLease = continuous.enter((current, episodeId) -> {
         refreshes.incrementAndGet();
         require(episodeId == 1L, "first no-source transition receives episode one");
         return current == null ? "lease-1" : current;
      });
      String refreshedLease = continuous.enter((current, episodeId) -> {
         refreshes.incrementAndGet();
         require(episodeId == 1L, "continuous no-source refresh keeps the episode id");
         return current;
      });
      require(firstLease == refreshedLease && continuous.lease() == firstLease
                  && continuous.active() && refreshes.get() == 2,
            "ordinary wander-child reconstruction retains one lease and request identity");

      for (MineAndCollectTask.MineOrCollectTask.ProspectEndReason reason
            : MineAndCollectTask.MineOrCollectTask.ProspectEndReason.values()) {
         MineAndCollectTask.MineOrCollectTask.ProspectEpisodeLifecycle<String> lifecycle =
               new MineAndCollectTask.MineOrCollectTask.ProspectEpisodeLifecycle<>();
         lifecycle.enter((current, episodeId) -> "lease-" + episodeId);
         AtomicInteger cancels = new AtomicInteger();
         lifecycle.end(reason, ignored -> cancels.incrementAndGet());
         lifecycle.end(reason, ignored -> cancels.incrementAndGet());
         require(cancels.get() == 1 && !lifecycle.active() && lifecycle.lease() == null
                     && lifecycle.lastEndReason() == reason,
               "each route/ineligible/settle/stop boundary cancels and clears exactly once: " + reason);
         lifecycle.enter((current, episodeId) -> "lease-" + episodeId);
         require(lifecycle.episodeId() == 2L,
               "a later genuine transition receives one new episode after " + reason);
      }
   }

   private static void require(boolean condition, String message) {
      if (!condition) throw new IllegalStateException("Mine prospect self-test failed: " + message);
   }
}
