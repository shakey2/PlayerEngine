package com.player2.playerengine.trackers;

import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.util.helpers.BaritoneHelper;
import com.player2.playerengine.util.helpers.ItemHelper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** Protects cobblestone and log blocks in the inclusive cube around known user beds. */
public class UserBlockRangeTracker extends Tracker {
   static final int AVOID_BREAKING_RANGE = 16;
   static final int BUCKET_SIZE = AVOID_BREAKING_RANGE + 1;
   static final long NO_KNOWLEDGE_REVISION = Long.MIN_VALUE;
   static final long NO_VALIDATION_GENERATION = Long.MIN_VALUE;
   static final long VALIDATION_PERIOD_TICKS = 20L;

   private static final Block[] USER_INDICATOR_BLOCKS = ItemHelper.itemsToBlocks(ItemHelper.BED);
   private static final Set<Block> USER_INDICATOR_BLOCK_SET =
         Set.copyOf(Arrays.asList(USER_INDICATOR_BLOCKS));
   private static final Block[] USER_BLOCKS_TO_AVOID_BREAKING = prepend(
         Blocks.COBBLESTONE, ItemHelper.itemsToBlocks(ItemHelper.LOG));
   private static final Set<Block> USER_BLOCKS_TO_AVOID_BREAKING_SET =
         Set.copyOf(Arrays.asList(USER_BLOCKS_TO_AVOID_BREAKING));

   private volatile Snapshot snapshot = Snapshot.EMPTY;
   private ServerLevel cachedWorld;
   private long cachedKnowledgeRevision = NO_KNOWLEDGE_REVISION;
   private long cachedValidationGeneration = NO_VALIDATION_GENERATION;

   public UserBlockRangeTracker(TrackerManager manager) {
      super(manager);
   }

   @Override
   public void setDirty() {
      synchronized (BaritoneHelper.MINECRAFT_LOCK) {
         super.setDirty();
      }
   }

   @Override
   public void ensureUpdated() {
      synchronized (BaritoneHelper.MINECRAFT_LOCK) {
         if (this.cacheKeyChanged()) {
            super.setDirty();
         }
         super.ensureUpdated();
      }
   }

   public boolean isNearUserTrackedBlock(BlockPos pos) {
      if (pos == null) return false;
      this.ensureUpdated();
      synchronized (BaritoneHelper.MINECRAFT_LOCK) {
         ServerLevel world = this.mod == null ? null : this.mod.getWorld();
         if (world == null) return false;

         LevelChunk chunk = loadedChunk(world, pos);
         if (chunk == null) return false;
         Block block = chunk.getBlockState(pos).getBlock();
         if (!USER_BLOCKS_TO_AVOID_BREAKING_SET.contains(block)) return false;
         return this.snapshot.contains(pos.getX(), pos.getY(), pos.getZ());
      }
   }

   @Override
   protected void updateState() {
      synchronized (BaritoneHelper.MINECRAFT_LOCK) {
         if (this.mod == null) {
            this.clearSnapshot();
            return;
         }

         ServerLevel world = this.mod.getWorld();
         BlockScanner scanner = this.mod.getBlockScanner();
         if (world == null || scanner == null) {
            this.clearSnapshot();
            return;
         }

         long knowledgeRevision = scanner.knowledgeRevision();
         long generation = validationGeneration(world.getGameTime());
         if (cacheKeyMatches(
               this.cachedWorld,
               this.cachedKnowledgeRevision,
               this.cachedValidationGeneration,
               world,
               knowledgeRevision,
               generation)) {
            return;
         }

         List<BlockPos> candidates = scanner.getKnownLocationsIncludeUnreachable(USER_INDICATOR_BLOCKS);
         Snapshot next = buildSnapshot(world, candidates);
         this.cachedWorld = world;
         this.cachedKnowledgeRevision = knowledgeRevision;
         this.cachedValidationGeneration = generation;
         this.snapshot = next;
      }
   }

   @Override
   protected void reset() {
      synchronized (BaritoneHelper.MINECRAFT_LOCK) {
         this.clearSnapshot();
      }
   }

   private boolean cacheKeyChanged() {
      if (this.mod == null) return false;
      ServerLevel world = this.mod.getWorld();
      BlockScanner scanner = this.mod.getBlockScanner();
      if (world == null || scanner == null) {
         return this.cachedWorld != null
               || this.cachedKnowledgeRevision != NO_KNOWLEDGE_REVISION
               || this.cachedValidationGeneration != NO_VALIDATION_GENERATION
               || this.snapshot != Snapshot.EMPTY;
      }
      return !cacheKeyMatches(
            this.cachedWorld,
            this.cachedKnowledgeRevision,
            this.cachedValidationGeneration,
            world,
            scanner.knowledgeRevision(),
            validationGeneration(world.getGameTime()));
   }

   private void clearSnapshot() {
      this.cachedWorld = null;
      this.cachedKnowledgeRevision = NO_KNOWLEDGE_REVISION;
      this.cachedValidationGeneration = NO_VALIDATION_GENERATION;
      this.snapshot = Snapshot.EMPTY;
   }

   private static Snapshot buildSnapshot(ServerLevel world, List<BlockPos> candidates) {
      if (candidates == null || candidates.isEmpty()) return Snapshot.EMPTY;

      Map<Long, LevelChunk> chunks = new HashMap<>();
      return buildSnapshot(candidates, candidate -> {
         BlockState state = loadedState(world, candidate, chunks);
         return state != null && USER_INDICATOR_BLOCK_SET.contains(state.getBlock());
      });
   }

   static Snapshot buildSnapshot(List<BlockPos> candidates, Predicate<BlockPos> isVerifiedBed) {
      if (candidates == null || candidates.isEmpty() || isVerifiedBed == null) return Snapshot.EMPTY;

      Map<Long, List<BedRange>> buckets = new HashMap<>();
      for (BlockPos candidate : candidates) {
         if (candidate == null || !isVerifiedBed.test(candidate)) {
            continue;
         }

         BedRange bed = new BedRange(candidate.getX(), candidate.getY(), candidate.getZ());
         buckets.computeIfAbsent(bucketKey(
               bucketCoordinate(bed.x), bucketCoordinate(bed.y), bucketCoordinate(bed.z)),
               ignored -> new ArrayList<>()).add(bed);
      }
      return Snapshot.fromBuckets(buckets);
   }

   private static BlockState loadedState(ServerLevel world, BlockPos pos, Map<Long, LevelChunk> chunks) {
      if (world == null || pos == null || world.isOutsideBuildHeight(pos)) return null;
      int chunkX = pos.getX() >> 4;
      int chunkZ = pos.getZ() >> 4;
      long key = ChunkPos.asLong(chunkX, chunkZ);
      LevelChunk chunk;
      if (chunks.containsKey(key)) {
         chunk = chunks.get(key);
      } else {
         chunk = world.getChunkSource().getChunkNow(chunkX, chunkZ);
         chunks.put(key, chunk);
      }
      return chunk == null ? null : chunk.getBlockState(pos);
   }

   private static LevelChunk loadedChunk(ServerLevel world, BlockPos pos) {
      if (world == null || pos == null || world.isOutsideBuildHeight(pos)) return null;
      return world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
   }

   private static Block[] prepend(Block first, Block[] rest) {
      Block[] result = new Block[rest.length + 1];
      result[0] = first;
      System.arraycopy(rest, 0, result, 1, rest.length);
      return result;
   }

   static int bucketCoordinate(int coordinate) {
      return Math.floorDiv(coordinate, BUCKET_SIZE);
   }

   static long validationGeneration(long gameTime) {
      return Math.floorDiv(gameTime, VALIDATION_PERIOD_TICKS);
   }

   static boolean cacheKeyMatches(
         Object cachedWorld,
         long cachedKnowledgeRevision,
         long cachedValidationGeneration,
         Object world,
         long knowledgeRevision,
         long validationGeneration) {
      return cachedWorld == world
            && cachedKnowledgeRevision == knowledgeRevision
            && cachedValidationGeneration == validationGeneration;
   }

   /** Packs Minecraft-scale bucket coordinates without allocating a key object per predicate call. */
   static long bucketKey(int bucketX, int bucketY, int bucketZ) {
      // BlockPos' playable X/Z range divided by 17 fits the signed 22-bit lanes below.
      final long mask = (1L << 22) - 1L;
      return (((long) bucketX & mask) << 44)
            | (((long) bucketY & mask) << 22)
            | ((long) bucketZ & mask);
   }

   static boolean withinInclusiveCube(int x, int y, int z, BedRange bed) {
      return withinAxis(x, bed.x)
            && withinAxis(y, bed.y)
            && withinAxis(z, bed.z);
   }

   private static boolean withinAxis(int coordinate, int center) {
      long delta = (long) coordinate - center;
      return delta >= -AVOID_BREAKING_RANGE && delta <= AVOID_BREAKING_RANGE;
   }

   static final class BedRange {
      final int x;
      final int y;
      final int z;

      BedRange(int x, int y, int z) {
         this.x = x;
         this.y = y;
         this.z = z;
      }
   }

   static final class Snapshot {
      static final Snapshot EMPTY = new Snapshot(Map.of());

      private final Map<Long, List<BedRange>> bedsByBucket;

      private Snapshot(Map<Long, List<BedRange>> bedsByBucket) {
         this.bedsByBucket = bedsByBucket;
      }

      static Snapshot empty() {
         return EMPTY;
      }

      static Snapshot fromRanges(BedRange... ranges) {
         if (ranges == null || ranges.length == 0) return EMPTY;
         Map<Long, List<BedRange>> buckets = new HashMap<>();
         for (BedRange range : ranges) {
            if (range == null) continue;
            buckets.computeIfAbsent(bucketKey(
                  bucketCoordinate(range.x), bucketCoordinate(range.y), bucketCoordinate(range.z)),
                  ignored -> new ArrayList<>()).add(range);
         }
         return fromBuckets(buckets);
      }

      private static Snapshot fromBuckets(Map<Long, List<BedRange>> buckets) {
         if (buckets == null || buckets.isEmpty()) return EMPTY;
         Map<Long, List<BedRange>> immutable = new HashMap<>(buckets.size());
         for (Map.Entry<Long, List<BedRange>> entry : buckets.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
         }
         return new Snapshot(Map.copyOf(immutable));
      }

      boolean isEmpty() {
         return this.bedsByBucket.isEmpty();
      }

      boolean contains(int x, int y, int z) {
         int bucketX = bucketCoordinate(x);
         int bucketY = bucketCoordinate(y);
         int bucketZ = bucketCoordinate(z);
         for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
               for (int dz = -1; dz <= 1; dz++) {
                  List<BedRange> beds = this.bedsByBucket.get(bucketKey(
                        bucketX + dx, bucketY + dy, bucketZ + dz));
                  if (beds == null) continue;
                  for (BedRange bed : beds) {
                     if (withinInclusiveCube(x, y, z, bed)) return true;
                  }
               }
            }
         }
         return false;
      }
   }
}
