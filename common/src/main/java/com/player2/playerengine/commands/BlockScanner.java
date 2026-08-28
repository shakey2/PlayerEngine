package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.multiversion.blockpos.BlockPosVer;
import com.player2.playerengine.trackers.blacklisting.WorldLocateBlacklist;
import com.player2.playerengine.util.helpers.BaritoneHelper;
import com.player2.playerengine.util.helpers.WorldHelper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;

/** Private, server-thread-owned block knowledge for one companion controller. */
public class BlockScanner {
   private static final int TIMING_WINDOW = 200;

   private final PlayerEngineController mod;
   private final BlockScannerState state;
   private final WorldLocateBlacklist blacklist = new WorldLocateBlacklist();
   private final HashMap<Long, LevelChunk> tickChunks = new HashMap<>();
   private final BlockPos.MutableBlockPos mutableReadPos = new BlockPos.MutableBlockPos();
   private final long[] tickDurations = new long[TIMING_WINDOW];

   private ServerLevel epochWorld;
   private String epochDimension = "";
   private long epoch;
   private boolean closed;
   private ProspectLease activeProspect;
   private int durationCursor;
   private int durationCount;

   private long tickCount;
   private long totalTickNanos;
   private long maxTickNanos;
   private long nearPriorityReads;
   private long nearReconciliationReads;
   private long nearUnknownCells;
   private long prospectRequests;
   private long prospectRefreshes;
   private long prospectCancels;
   private long prospectExpirations;
   private long prospectExhaustions;
   private long prospectColumnsAdmitted;
   private long prospectColumnCapRejects;
   private long prospectUnavailableColumns;
   private long prospectSectionProbes;
   private long prospectCellReads;
   private long prospectMatches;
   private long staleProspectDrops;
   private long chunkNowCalls;
   private long chunkNowNulls;
   private long mutationReceipts;
   private long mutationPostStateReads;
   private long mutationFaults;
   private long epochResets;
   private long farRebuilds;
   private long closeCount;
   private long rejectedAfterClose;

   public BlockScanner(PlayerEngineController mod) {
      this.mod = mod;
      this.state = new BlockScannerState(this);
   }

   /** Compatibility entry point for existing verified placement callers. */
   public void addBlock(Block block, BlockPos pos) {
      this.observeOwnMutation(pos, block);
   }

   /** Classifies one verified companion mutation from its live post-state. */
   public void observeOwnMutation(BlockPos pos) {
      this.observeOwnMutation(pos, null);
   }

   private void observeOwnMutation(BlockPos pos, Block expected) {
      if (this.closed) {
         this.rejectedAfterClose++;
         return;
      }
      ServerLevel world = this.mod.getWorld();
      if (world == null || pos == null || world.isOutsideBuildHeight(pos)) {
         this.mutationFaults++;
         return;
      }
      LevelChunk chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
      this.chunkNowCalls++;
      if (chunk == null) {
         this.chunkNowNulls++;
         this.mutationFaults++;
         this.state.enqueuePriority(pos.asLong(), BlockScannerState.Priority.EXACT_RECEIPT);
         return;
      }
      BlockState postState = chunk.getBlockState(pos);
      this.mutationPostStateReads++;
      if (expected != null && postState.getBlock() != expected) {
         this.mutationFaults++;
         this.state.enqueuePriority(pos.asLong(), BlockScannerState.Priority.EXACT_RECEIPT);
         return;
      }
      long packed = pos.asLong();
      long now = world.getGameTime();
      if (postState.isAir()) {
         this.state.removeAdvisory(packed);
         if (this.state.containsNearPosition(packed)) {
             this.state.classifyNear(
                   packed, BlockScannerState.CellClassification.air(),
                   BlockScannerState.Priority.EXACT_RECEIPT,
                   BlockScannerState.AdvisoryOrigin.OWN_MUTATION, now);
         }
         this.mutationReceipts++;
         return;
      }
      if (this.state.containsNearPosition(packed)) {
         this.state.classifyNear(
               packed, BlockScannerState.CellClassification.block(postState.getBlock()),
               BlockScannerState.Priority.EXACT_RECEIPT,
               BlockScannerState.AdvisoryOrigin.OWN_MUTATION, now);
      }
      this.state.recordAdvisory(
            postState.getBlock(), packed, BlockScannerState.AdvisoryOrigin.OWN_MUTATION,
            now, this.state.scannerEpoch());
      this.mutationReceipts++;
   }

   /** Queues only exact candidate cells; it never expands to a radius. */
   public void markDirty(BlockPos... positions) {
      if (this.closed) {
         this.rejectedAfterClose++;
         return;
      }
      if (positions == null) return;
      for (BlockPos pos : positions) {
         if (pos != null) this.state.enqueuePriority(pos.asLong(), BlockScannerState.Priority.DIRTY);
      }
   }

   public void requestBlockUnreachable(BlockPos pos, int allowedFailures) {
      this.blacklist.blackListItem(this.mod, pos, allowedFailures);
   }

   public void requestBlockUnreachable(BlockPos pos) {
      this.blacklist.blackListItem(this.mod, pos, 4);
   }

   public boolean isUnreachable(BlockPos pos) {
      return this.blacklist.unreachable(pos);
   }

   public List<BlockPos> getKnownLocationsIncludeUnreachable(Block... blocks) {
      ArrayList<BlockPos> result = new ArrayList<>();
      HashSet<Long> seen = new HashSet<>();
      if (blocks == null) return result;
      for (Block block : blocks) {
         if (block == null) continue;
         for (long packed : this.candidatePositions(block)) {
            if (seen.add(packed)) result.add(BlockPos.of(packed));
         }
      }
      return result;
   }

   public List<BlockPos> getKnownLocations(Block... blocks) {
      List<BlockPos> locations = this.getKnownLocationsIncludeUnreachable(blocks);
      locations.removeIf(this::isUnreachable);
      return locations;
   }

   public List<BlockPos> getKnownLocationsBounded(int maxVisited, Block... blocks) {
      if (maxVisited <= 0 || blocks == null) return List.of();
      ArrayList<BlockPos> result = new ArrayList<>(Math.min(maxVisited, 256));
      HashSet<Long> seen = new HashSet<>();
      int visited = 0;
      for (Block block : blocks) {
         if (block == null) continue;
         for (long packed : this.candidatePositions(block)) {
            if (!seen.add(packed)) continue;
            if (visited++ >= maxVisited) return result;
            BlockPos pos = BlockPos.of(packed);
            if (!this.isUnreachable(pos)) result.add(pos);
         }
      }
      return result;
   }

   public KnownLocationWindow getKnownLocationsWindow(
         int cursor, int maxVisited, int cycleBound, Block... blocks) {
      if (maxVisited <= 0 || blocks == null || blocks.length == 0) {
         return new KnownLocationWindow(List.of(), 0, 0);
      }
      ArrayList<Collection<BlockPos>> orderedGroups = new ArrayList<>(blocks.length);
      HashSet<Block> seenBlocks = new HashSet<>();
      HashSet<Long> seenPositions = new HashSet<>();
      for (Block block : blocks) {
         if (block == null || !seenBlocks.add(block)) continue;
         ArrayList<BlockPos> group = new ArrayList<>();
         for (long packed : this.candidatePositions(block)) {
            if (seenPositions.add(packed)) group.add(BlockPos.of(packed));
         }
         if (!group.isEmpty()) orderedGroups.add(group);
      }
      return boundedWindow(cursor, maxVisited, cycleBound, orderedGroups, this::isUnreachable);
   }

   static KnownLocationWindow boundedWindow(
         int cursor,
         int maxVisited,
         int cycleBound,
         List<? extends Collection<BlockPos>> orderedGroups,
         Predicate<BlockPos> unreachable) {
      if (cycleBound <= 0) throw new IllegalArgumentException("cycleBound must be positive");
      if (cursor < 0 || cursor >= cycleBound) {
         throw new IllegalArgumentException("cursor must be within the bounded cycle");
      }
      if (maxVisited <= 0 || orderedGroups == null || orderedGroups.isEmpty()) {
         return new KnownLocationWindow(List.of(), 0, 0);
      }
      Predicate<BlockPos> unreachableTest = unreachable == null ? pos -> false : unreachable;
      ArrayList<BlockPos> locations = new ArrayList<>(Math.min(maxVisited, 256));
      int index = 0;
      int visited = 0;
      boolean reachedEnd = true;
      outer:
      for (Collection<BlockPos> group : orderedGroups) {
         if (group == null) continue;
         for (BlockPos position : group) {
            if (index >= cycleBound) {
               reachedEnd = false;
               break outer;
            }
            if (index++ < cursor) continue;
            if (visited >= maxVisited) {
               reachedEnd = false;
               break outer;
            }
            visited++;
            if (position != null && !unreachableTest.test(position)) locations.add(position.immutable());
         }
      }
      if (visited >= maxVisited) reachedEnd = false;
      if (!reachedEnd) {
         int nextCursor = cursor + visited;
         if (nextCursor >= cycleBound) nextCursor = 0;
         return new KnownLocationWindow(locations, nextCursor, visited);
      }
      int total = index;
      if (total == 0) return new KnownLocationWindow(List.of(), 0, 0);
      if (cursor >= total) {
         return boundedWindow(cursor % total, maxVisited, cycleBound, orderedGroups, unreachableTest);
      }
      int wrapVisits = Math.min(maxVisited - visited, cursor);
      if (wrapVisits > 0) {
         visited += collectPrefix(orderedGroups, wrapVisits, unreachableTest, locations);
      }
      return new KnownLocationWindow(locations, (cursor + visited) % total, visited);
   }

   private static int collectPrefix(
         List<? extends Collection<BlockPos>> orderedGroups,
         int visitLimit,
         Predicate<BlockPos> unreachable,
         List<BlockPos> output) {
      int visited = 0;
      for (Collection<BlockPos> group : orderedGroups) {
         if (group == null) continue;
         for (BlockPos position : group) {
            if (visited >= visitLimit) return visited;
            visited++;
            if (position != null && !unreachable.test(position)) output.add(position.immutable());
         }
      }
      return visited;
   }

   public record KnownLocationWindow(List<BlockPos> locations, int nextCursor, int visited) {
      public KnownLocationWindow {
         locations = locations == null ? List.of() : List.copyOf(locations);
         if (nextCursor < 0 || visited < 0) {
            throw new IllegalArgumentException("window metadata cannot be negative");
         }
      }
   }

   public Optional<BlockPos> getNearestWithinRange(Vec3 pos, double range, Block... blocks) {
      Optional<BlockPos> nearest = this.getNearestBlock(pos, blocks);
      return nearest.isPresent()
            && !nearest.get().closerThan(new Vec3i((int)pos.x, (int)pos.y, (int)pos.z), range)
            ? Optional.empty() : nearest;
   }

   public Optional<BlockPos> getNearestWithinRange(BlockPos pos, double range, Block... blocks) {
      return this.getNearestWithinRange(new Vec3(pos.getX(), pos.getY(), pos.getZ()), range, blocks);
   }

   public boolean anyFound(Block... blocks) {
      return this.anyFound(block -> true, blocks);
   }

   public boolean anyFound(Predicate<BlockPos> isValidTest, Block... blocks) {
      if (blocks == null) return false;
      HashMap<Long, LevelChunk> chunks = new HashMap<>();
      for (Block block : blocks) {
         if (block == null) continue;
         for (long packed : this.candidatePositions(block)) {
            BlockPos pos = BlockPos.of(packed);
            BlockState live = this.loadedState(pos, chunks);
            if (live != null && live.getBlock() == block
                  && !this.isUnreachable(pos) && isValidTest.test(pos)) return true;
         }
      }
      return false;
   }

   public Optional<BlockPos> getNearestBlock(Block... blocks) {
      return this.getNearestBlock(this.mod.getPlayer().position().add(0.0, 0.6F, 0.0), blocks);
   }

   public Optional<BlockPos> getNearestBlock(Vec3 pos, Block... blocks) {
      return this.getNearestBlock(pos, p -> true, blocks);
   }

   public Optional<BlockPos> getNearestBlock(Predicate<BlockPos> isValidTest, Block... blocks) {
      return this.getNearestBlock(
            this.mod.getPlayer().position().add(0.0, 0.6F, 0.0), isValidTest, blocks);
   }

   public Optional<BlockPos> getNearestBlock(
         Vec3 pos, Predicate<BlockPos> isValidTest, Block... blocks) {
      Optional<BlockPos> closest = Optional.empty();
      if (blocks == null) return closest;
      for (Block block : blocks) {
         Optional<BlockPos> candidate = this.getNearestBlock(block, isValidTest, pos);
         if (candidate.isPresent() && (closest.isEmpty()
               || BaritoneHelper.calculateGenericHeuristic(pos, WorldHelper.toVec3d(closest.get()))
               > BaritoneHelper.calculateGenericHeuristic(pos, WorldHelper.toVec3d(candidate.get())))) {
            closest = candidate;
         }
      }
      return closest;
   }

   public Optional<BlockPos> getNearestBlock(Block block, Vec3 fromPos) {
      return this.getNearestBlock(block, pos -> true, fromPos);
   }

   public Optional<BlockPos> getNearestBlock(
         Block block, Predicate<BlockPos> isValidTest, Vec3 fromPos) {
      if (block == null) return Optional.empty();
      HashMap<Long, LevelChunk> chunks = new HashMap<>();
      BlockPos nearestPos = null;
      double nearest = Double.POSITIVE_INFINITY;
      for (long packed : this.candidatePositions(block)) {
         BlockPos pos = BlockPos.of(packed);
         BlockState live = this.loadedState(pos, chunks);
         if (live == null || live.getBlock() != block
               || this.isUnreachable(pos) || !isValidTest.test(pos)) continue;
         double distance = BaritoneHelper.calculateGenericHeuristic(fromPos, WorldHelper.toVec3d(pos));
         if (distance < nearest) {
            nearest = distance;
            nearestPos = pos;
         }
      }
      return Optional.ofNullable(nearestPos);
   }

   public boolean anyFoundWithinDistance(double distance, Block... blocks) {
      return this.anyFoundWithinDistance(
            this.mod.getPlayer().position().add(0.0, 0.6F, 0.0), distance, blocks);
   }

   public boolean anyFoundWithinDistance(Vec3 pos, double distance, Block... blocks) {
      Optional<BlockPos> blockPos = this.getNearestBlock(pos, blocks);
      return blockPos.map(value -> value.closerThan(
            new Vec3i((int)pos.x, (int)pos.y, (int)pos.z), distance)).orElse(false);
   }

   public double distanceToClosest(Block... blocks) {
      return this.distanceToClosest(
            this.mod.getPlayer().position().add(0.0, 0.6F, 0.0), blocks);
   }

   public double distanceToClosest(Vec3 pos, Block... blocks) {
      Optional<BlockPos> blockPos = this.getNearestBlock(pos, blocks);
      return blockPos.map(value -> Math.sqrt(BlockPosVer.getSquaredDistance(value, pos)))
            .orElse(Double.POSITIVE_INFINITY);
   }

   public boolean isBlockAtPosition(BlockPos pos, Block... blocks) {
      if (pos == null || blocks == null || this.isUnreachable(pos)) return false;
      BlockState live = this.loadedState(pos, new HashMap<>());
      if (live == null) return false;
      for (Block block : blocks) {
         if (block == null) continue;
         if ((live.isAir() && WorldHelper.isAir(block)) || live.getBlock() == block) return true;
      }
      return false;
   }

   private BlockState loadedState(BlockPos pos, Map<Long, LevelChunk> chunks) {
      ServerLevel world = this.mod.getWorld();
      if (world == null || world.isOutsideBuildHeight(pos)) return null;
      long key = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
      LevelChunk chunk;
      if (chunks.containsKey(key)) {
         chunk = chunks.get(key);
      } else {
         chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
         chunks.put(key, chunk);
      }
      return chunk == null ? null : chunk.getBlockState(pos);
   }

   private List<Long> candidatePositions(Block block) {
      if (block == null) return List.of();
      java.util.TreeSet<Long> positions = new java.util.TreeSet<>();
      positions.addAll(this.state.knownPositions(block));
      positions.addAll(this.state.advisoryPositions(block, true));
      return List.copyOf(positions);
   }

   public ProspectLease requestOrRefreshProspect(
         ProspectLease current, long noSourceEpisodeId, Collection<Block> exactTargets) {
      if (this.closed) {
         this.rejectedAfterClose++;
         return current;
      }
      ServerLevel world = this.mod.getWorld();
      if (world == null || this.mod.getPlayer() == null) return current;
      TreeMap<String, Block> byKey = new TreeMap<>();
      if (exactTargets != null) {
         for (Block block : exactTargets) {
            if (block == null) continue;
            ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
            if (key != null) byKey.put(key.toString(), block);
         }
      }
      if (byKey.isEmpty()) {
         this.cancelProspect(current);
         return current;
      }
      BlockScannerState.ProspectLease rawCurrent = current != null && current.owner == this
            ? current.delegate : null;
      int beforeColumns = rawCurrent == null ? 0 : rawCurrent.columnCount();
      BlockScannerState.ProspectLease raw = this.state.requestOrRefreshProspect(
            rawCurrent,
            noSourceEpisodeId,
            byKey.keySet(),
            world.getGameTime(),
            this.mod.getPlayer().chunkPosition().toLong(),
            world.getSectionsCount());
      if (raw == null) return current;
      if (this.activeProspect != null && this.activeProspect.delegate == raw) {
         if (raw.status() == BlockScannerState.ProspectTerminal.ACTIVE) this.prospectRefreshes++;
         int added = raw.columnCount() - beforeColumns;
         if (added > 0) this.prospectColumnsAdmitted += added;
         else if (raw.columnCount() >= BlockScannerState.PROSPECT_COLUMN_CAP
               && !raw.admittedColumns().contains(this.mod.getPlayer().chunkPosition().toLong())) {
            this.prospectColumnCapRejects++;
         }
         return this.activeProspect;
      }
      this.prospectRequests++;
      this.activeProspect = new ProspectLease(this, raw, byKey);
      this.prospectColumnsAdmitted += raw.columnCount();
      return this.activeProspect;
   }

   public void cancelProspect(ProspectLease lease) {
      if (lease == null || lease.owner != this) return;
      if (lease.delegate.status() == BlockScannerState.ProspectTerminal.ACTIVE) {
         this.prospectCancels++;
      }
      this.state.cancelProspect(lease.delegate);
   }

   public void reset() {
      if (this.closed) return;
      this.state.reset();
      this.epoch = this.state.scannerEpoch();
      this.epochWorld = null;
      this.epochDimension = "";
      this.activeProspect = null;
      this.tickChunks.clear();
      this.blacklist.clear();
      this.epochResets++;
   }

   public void close() {
      if (this.closed) return;
      this.closed = true;
      this.state.close();
      this.activeProspect = null;
      this.tickChunks.clear();
      this.blacklist.clear();
      this.closeCount++;
   }

   public void tick() {
      if (this.closed) {
         this.rejectedAfterClose++;
         return;
      }
      ServerLevel world = this.mod.getWorld();
      if (world == null || this.mod.getPlayer() == null) return;
      long started = System.nanoTime();
      String dimension = world.dimension().location().toString();
      BlockPos center = this.mod.getPlayer().blockPosition();
      boolean incompatibleWorld = this.epochWorld != null
            && (this.epochWorld != world || !this.epochDimension.equals(dimension));
      BlockScannerState.WindowBounds priorBounds = this.state.nearBounds();
      BlockScannerState.WindowBounds nextBounds = BlockScannerState.WindowBounds.around(
            center.getX(), center.getY(), center.getZ(),
            world.getMinBuildHeight(), world.getMaxBuildHeight());
      boolean farMove = !incompatibleWorld
            && priorBounds != null
            && !priorBounds.overlaps(nextBounds);
      if (incompatibleWorld || farMove) {
         if (this.epoch == Long.MAX_VALUE) throw new IllegalStateException("scanner epoch exhausted");
         this.epoch++;
         this.epochResets++;
      }
      this.epochWorld = world;
      this.epochDimension = dimension;
      BlockScannerState.WindowDelta delta = this.state.updateNearWindow(
            this.epoch, world, dimension, center,
            world.getMinBuildHeight(), world.getMaxBuildHeight());
      if (delta.farRebuild()) {
         this.farRebuilds++;
         this.blacklist.clear();
      }

      this.state.beginTick();
      this.tickChunks.clear();
      long now = world.getGameTime();
      int actualProspectReads = this.processProspect(world, now);
      BlockScannerState.WorkBudget budget = this.state.allocateBudget(
            actualProspectReads,
            this.state.priorityDemand(),
            this.state.reconciliationDemand(),
            0,
            actualProspectReads > 0);

      List<BlockScannerState.PriorityCell> priority =
            this.state.drainPriority(budget.nearPriorityReads());
      int actualPriority = 0;
      for (BlockScannerState.PriorityCell cell : priority) {
         if (this.readNearCell(world, cell.packedPosition(), now)) actualPriority++;
      }
      this.state.recordPriorityReads(actualPriority);
      this.nearPriorityReads += actualPriority;

      int reconciliationGoal = budget.nearReconciliationReads();
      int candidateCount = Math.min(
            this.state.nearCellCount(), reconciliationGoal + priority.size());
      int actualReconciliation = 0;
      for (long packed : this.state.nextReconciliation(candidateCount)) {
         if (actualReconciliation >= reconciliationGoal) break;
         if (this.readNearCell(world, packed, now)) actualReconciliation++;
      }
      this.state.recordReconciliationReads(actualReconciliation);
      this.nearReconciliationReads += actualReconciliation;

      BlockScannerMetrics tickMetrics = this.state.metricsSnapshot();
      if (tickMetrics.totalCellReads() > BlockScannerState.SCANNER_CELL_READ_HARD_CAP) {
         throw new IllegalStateException("block scanner cell-read cap exceeded");
      }
      this.tickCount++;
      long elapsed = System.nanoTime() - started;
      this.totalTickNanos += elapsed;
      this.maxTickNanos = Math.max(this.maxTickNanos, elapsed);
      this.tickDurations[this.durationCursor] = elapsed;
      this.durationCursor = (this.durationCursor + 1) % this.tickDurations.length;
      this.durationCount = Math.min(this.durationCount + 1, this.tickDurations.length);
   }

   private boolean readNearCell(ServerLevel world, long packed, long now) {
      int x = BlockPos.getX(packed);
      int y = BlockPos.getY(packed);
      int z = BlockPos.getZ(packed);
      LevelChunk chunk = this.getChunkNow(world, x >> 4, z >> 4);
      if (chunk == null) {
         this.nearUnknownCells++;
         this.state.markUnknown(packed);
         return false;
      }
      if (!this.state.recordNearCellRead(packed)) return false;
      this.mutableReadPos.set(x, y, z);
      BlockState blockState = chunk.getBlockState(this.mutableReadPos);
      this.state.classifyNear(
            packed,
            blockState.isAir()
                  ? BlockScannerState.CellClassification.air()
                  : BlockScannerState.CellClassification.block(blockState.getBlock()),
            BlockScannerState.Priority.DIRTY,
            now);
      return true;
   }

   private int processProspect(ServerLevel world, long now) {
      ProspectLease wrapper = this.activeProspect;
      if (wrapper == null) return 0;
      BlockScannerState.ProspectLease lease = wrapper.delegate;
      BlockScannerState.ProspectTerminal initialStatus = lease.status();
      if (initialStatus != BlockScannerState.ProspectTerminal.ACTIVE) return 0;
      int reads = 0;
      int probes = 0;
      while (reads < BlockScannerState.PROSPECT_CELL_READ_MAX) {
         Optional<BlockScannerState.ProspectCursor> next = this.state.nextProspectCursor(lease, now);
         if (next.isEmpty()) break;
         BlockScannerState.ProspectCursor cursor = next.get();
         int chunkX = ChunkPos.getX(cursor.columnKey());
         int chunkZ = ChunkPos.getZ(cursor.columnKey());
         LevelChunk chunk = this.getChunkNow(world, chunkX, chunkZ);
         if (chunk == null) {
            this.prospectUnavailableColumns++;
            break;
         }
         LevelChunkSection[] sections = chunk.getSections();
         if (cursor.sectionIndex() < 0 || cursor.sectionIndex() >= sections.length) {
            this.state.skipProspectSection(lease);
            continue;
         }
         LevelChunkSection section = sections[cursor.sectionIndex()];
         if (cursor.cellIndex() == 0) {
            if (probes >= BlockScannerState.PROSPECT_SECTION_PROBE_MAX) break;
            probes++;
            this.state.recordProspectSectionProbes(1);
            this.prospectSectionProbes++;
            if (section.hasOnlyAir()
                  || !section.maybeHas(state -> wrapper.targetBlocks.contains(state.getBlock()))) {
               this.state.skipProspectSection(lease);
               continue;
            }
         }
         int cell = cursor.cellIndex();
         int localX = cell & 15;
         int localZ = cell >>> 4 & 15;
         int localY = cell >>> 8 & 15;
         int blockX = (chunkX << 4) + localX;
         int blockY = (world.getSectionYFromSectionIndex(cursor.sectionIndex()) << 4) + localY;
         int blockZ = (chunkZ << 4) + localZ;
         long packed = BlockPos.asLong(blockX, blockY, blockZ);
         if (!this.state.recordProspectCellRead(packed)) break;
         BlockState blockState = section.getBlockState(localX, localY, localZ);
         reads++;
         this.prospectCellReads++;
         if (this.state.containsNearPosition(packed)) {
            this.state.classifyNear(
                  packed,
                  blockState.isAir()
                        ? BlockScannerState.CellClassification.air()
                        : BlockScannerState.CellClassification.block(blockState.getBlock()),
                  BlockScannerState.Priority.DIRTY,
                  BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED,
                  now);
         }
         String targetKey = wrapper.keyByBlock.get(blockState.getBlock());
         if (targetKey != null) {
            boolean published = this.state.publishProspect(
                  lease,
                  lease.requestId(),
                  this,
                  lease.epoch(),
                  lease.episodeId(),
                  lease.targetKeys(),
                  lease.handle(),
                  now,
                  targetKey,
                  blockState.getBlock(),
                  packed);
            if (published) this.prospectMatches++;
            else this.staleProspectDrops++;
         }
         this.state.advanceProspectCursor(lease);
      }
      if (initialStatus == BlockScannerState.ProspectTerminal.ACTIVE) {
         if (lease.status() == BlockScannerState.ProspectTerminal.EXPIRED) this.prospectExpirations++;
         else if (lease.status() == BlockScannerState.ProspectTerminal.EXHAUSTED) this.prospectExhaustions++;
      }
      return reads;
   }

   private LevelChunk getChunkNow(ServerLevel world, int chunkX, int chunkZ) {
      long key = ChunkPos.asLong(chunkX, chunkZ);
      if (this.tickChunks.containsKey(key)) return this.tickChunks.get(key);
      LevelChunk chunk = world.getChunkSource().getChunkNow(chunkX, chunkZ);
      this.tickChunks.put(key, chunk);
      this.chunkNowCalls++;
      if (chunk == null) {
         this.chunkNowNulls++;
         this.state.recordUnavailableChunkAttempt();
      }
      return chunk;
   }

   public BlockScannerMetrics tickMetricsSnapshot() {
      return this.state.metricsSnapshot();
   }

   /** Query-visible knowledge revision; unchanged reconciliation leaves it stable. */
   public long knowledgeRevision() {
      return this.state.knowledgeRevision();
   }

   public AggregateMetrics aggregateMetricsSnapshot() {
      long[] ordered = Arrays.copyOf(this.tickDurations, this.durationCount);
      Arrays.sort(ordered);
      long p95 = ordered.length == 0 ? 0L : ordered[(int)Math.ceil(ordered.length * 0.95) - 1];
      BlockScannerState.AdvisoryMetrics advisory = this.state.advisoryMetricsSnapshot();
      return new AggregateMetrics(
            this.tickCount,
            this.totalTickNanos,
            this.tickCount == 0 ? 0L : this.totalTickNanos / this.tickCount,
            this.maxTickNanos,
            p95,
            this.nearPriorityReads,
            this.nearReconciliationReads,
            this.nearUnknownCells,
            this.prospectRequests,
            this.prospectRefreshes,
            this.prospectCancels,
            this.prospectExpirations,
            this.prospectExhaustions,
            this.prospectColumnsAdmitted,
            this.prospectColumnCapRejects,
            this.prospectUnavailableColumns,
            this.prospectSectionProbes,
            this.prospectCellReads,
            this.prospectMatches,
            this.staleProspectDrops,
             this.chunkNowCalls,
             this.chunkNowNulls,
             this.state.advisorySize(),
             advisory.nearPromotions(),
             advisory.ownMutationPromotions(),
             advisory.targetProspectPromotions(),
             advisory.nearEvictions(),
             advisory.ownMutationEvictions(),
             advisory.targetProspectEvictions(),
             this.mutationReceipts,
            this.mutationPostStateReads,
            this.mutationFaults,
            this.epochResets,
            this.farRebuilds,
            this.closeCount,
            this.rejectedAfterClose);
   }

   /** Opaque task-owned handle; all authority remains in the scanner's private state. */
   public static final class ProspectLease {
      private final BlockScanner owner;
      private final BlockScannerState.ProspectLease delegate;
      private final Set<Block> targetBlocks;
      private final Map<Block, String> keyByBlock;

      private ProspectLease(
            BlockScanner owner,
            BlockScannerState.ProspectLease delegate,
            Map<String, Block> byKey) {
         this.owner = owner;
         this.delegate = delegate;
         this.targetBlocks = Set.copyOf(byKey.values());
         HashMap<Block, String> keys = new HashMap<>();
         byKey.forEach((key, block) -> keys.put(block, key));
         this.keyByBlock = Map.copyOf(keys);
      }
   }

   public record AggregateMetrics(
         long tickCount,
         long totalTickNanos,
         long averageTickNanos,
         long maxTickNanos,
         long p95TickNanos,
         long nearPriorityReads,
         long nearReconciliationReads,
         long nearUnknownCells,
         long prospectRequests,
         long prospectRefreshes,
         long prospectCancels,
         long prospectExpirations,
         long prospectExhaustions,
         long prospectColumnsAdmitted,
         long prospectColumnCapRejects,
         long prospectUnavailableColumns,
         long prospectSectionProbes,
         long prospectCellReads,
         long prospectMatches,
         long staleProspectDrops,
         long chunkNowCalls,
         long chunkNowNulls,
         int advisoryEntries,
         long nearAdvisoryPromotions,
         long ownMutationAdvisoryPromotions,
         long targetProspectAdvisoryPromotions,
         long nearAdvisoryEvictions,
         long ownMutationAdvisoryEvictions,
         long targetProspectAdvisoryEvictions,
         long mutationReceipts,
         long mutationPostStateReads,
         long mutationFaults,
         long epochResets,
         long farRebuilds,
         long closeCount,
         long rejectedAfterClose) {
   }
}
