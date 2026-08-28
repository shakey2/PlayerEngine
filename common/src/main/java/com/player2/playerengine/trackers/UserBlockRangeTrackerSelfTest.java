package com.player2.playerengine.trackers;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Pure geometry and bucket checks for {@link UserBlockRangeTracker}. */
public final class UserBlockRangeTrackerSelfTest {
   private UserBlockRangeTrackerSelfTest() {
   }

   public static void runAll() {
      Object world = new Object();
      long revision = 7L;
      long stableGeneration = UserBlockRangeTracker.validationGeneration(19L);
      long nextGeneration = UserBlockRangeTracker.validationGeneration(20L);
      require(stableGeneration == UserBlockRangeTracker.validationGeneration(0L),
            "validation generation remains stable within its 20-tick window");
      require(nextGeneration == stableGeneration + 1L,
            "validation generation advances at the bounded revalidation interval");
      require(UserBlockRangeTracker.cacheKeyMatches(
            world, revision, stableGeneration, world, revision, stableGeneration),
            "unchanged world, scanner revision, and validation generation retain the cache");
      require(!UserBlockRangeTracker.cacheKeyMatches(
            world, revision, stableGeneration, world, revision, nextGeneration),
            "next validation generation invalidates an unchanged scanner revision");
      require(!UserBlockRangeTracker.cacheKeyMatches(
            world, revision, stableGeneration, new Object(), revision, stableGeneration),
            "world identity changes invalidate the cache");
      require(!UserBlockRangeTracker.cacheKeyMatches(
            world, revision, stableGeneration, world, revision + 1L, stableGeneration),
            "scanner revision changes invalidate the cache");
      require(UserBlockRangeTracker.cacheKeyMatches(
            null,
            UserBlockRangeTracker.NO_KNOWLEDGE_REVISION,
            UserBlockRangeTracker.NO_VALIDATION_GENERATION,
            null,
            UserBlockRangeTracker.NO_KNOWLEDGE_REVISION,
            UserBlockRangeTracker.NO_VALIDATION_GENERATION),
            "reset cache key is empty and stable");

      BlockPos bedCandidate = new BlockPos(8, 64, 8);
      BlockPos filteredCandidate = new BlockPos(100, 64, 8);
      Set<BlockPos> liveBeds = new HashSet<>(Set.of(bedCandidate));
      UserBlockRangeTracker.Snapshot valid = UserBlockRangeTracker.buildSnapshot(
            List.of(bedCandidate, filteredCandidate), liveBeds::contains);
      require(valid.contains(8, 64, 8) && !valid.contains(100, 64, 8),
            "snapshot builder filters candidates that are not live beds");
      liveBeds.clear();
      UserBlockRangeTracker.Snapshot revalidated = UserBlockRangeTracker.buildSnapshot(
            List.of(bedCandidate, filteredCandidate), liveBeds::contains);
      require(revalidated.isEmpty() && !revalidated.contains(8, 64, 8),
            "next validation generation removes a bed invalidated at constant scanner revision");

      UserBlockRangeTracker.BedRange origin = new UserBlockRangeTracker.BedRange(0, 0, 0);
      require(UserBlockRangeTracker.withinInclusiveCube(16, 16, 16, origin),
            "all positive cube boundaries are inclusive");
      require(UserBlockRangeTracker.withinInclusiveCube(-16, -16, -16, origin),
            "all negative cube boundaries are inclusive");
      require(!UserBlockRangeTracker.withinInclusiveCube(17, 0, 0, origin),
            "one block beyond the X range is rejected");
      require(!UserBlockRangeTracker.withinInclusiveCube(0, -17, 0, origin),
            "one block beyond the Y range is rejected");
      require(UserBlockRangeTracker.withinInclusiveCube(16, 16, 16, origin),
            "diagonal cube distance is accepted by axis checks");
      require(!UserBlockRangeTracker.withinInclusiveCube(17, 16, 16, origin),
            "diagonal candidate beyond one axis is rejected");

      require(UserBlockRangeTracker.bucketCoordinate(-1) == -1,
            "negative coordinates use floor division");
      require(UserBlockRangeTracker.bucketCoordinate(-17) == -1,
            "negative exact bucket boundary stays in its lower bucket");
      require(UserBlockRangeTracker.bucketCoordinate(-18) == -2,
            "negative coordinate below a bucket boundary floors again");

      UserBlockRangeTracker.Snapshot negative = UserBlockRangeTracker.Snapshot.fromRanges(
            new UserBlockRangeTracker.BedRange(-17, 0, 0));
      require(negative.contains(-1, 0, 0),
            "nearby negative-coordinate buckets are inspected");
      require(!negative.contains(0, 0, 0),
            "negative boundary candidate at distance 17 is rejected");

      UserBlockRangeTracker.Snapshot nearbyAndDistant = UserBlockRangeTracker.Snapshot.fromRanges(
            origin, new UserBlockRangeTracker.BedRange(100, 0, 0));
      require(nearbyAndDistant.contains(16, 0, 0),
            "nearby bucket lookup finds the bed");
      require(!nearbyAndDistant.contains(50, 0, 0),
            "distant bucket lookup does not scan every bed");

      UserBlockRangeTracker.Snapshot empty = UserBlockRangeTracker.Snapshot.empty();
      require(empty.isEmpty() && !empty.contains(0, 0, 0),
            "empty/reset snapshot is safe and rejects candidates");
   }

   private static void require(boolean condition, String message) {
      if (!condition) {
         throw new IllegalStateException("UserBlockRangeTracker self-test failed: " + message);
      }
   }

   public static void main(String[] args) {
      runAll();
   }
}
