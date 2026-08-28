package com.player2.playerengine.commands;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

/**
 * Server-thread owned, deterministic state for the block scanner.
 *
 * <p>This class deliberately has no world access.  The scanner adapter supplies packed positions,
 * classifications, and the personally occupied prospect column.  Keeping the state in packed
 * longs also means an unavailable or non-matching cell does not allocate a {@link BlockPos}.</p>
 */
public final class BlockScannerState {
    public static final int NEAR_X_RADIUS = 8;
    public static final int NEAR_Y_BELOW = 8;
    public static final int NEAR_Y_ABOVE = 7;
    public static final int NEAR_Z_RADIUS = 8;
    public static final int NEAR_WIDTH = 17;
    public static final int NEAR_HEIGHT = 16;
    public static final int NEAR_CELL_COUNT = 4_624;

    public static final int SCANNER_CELL_READ_HARD_CAP = 512;
    public static final int NEAR_RECONCILE_TARGET = 232;
    public static final int NEAR_RECONCILE_FLOOR = 64;
    public static final int PROSPECT_CELL_READ_MAX = 128;
    public static final int PROSPECT_SECTION_PROBE_MAX = 4;
    public static final int PROSPECT_COLUMN_CAP = 64;
    public static final int PROSPECT_ABSOLUTE_TICK_CAP = 1_800;
    public static final int ADVISORY_PER_BLOCK_CAP = 40;
    public static final int ADVISORY_AGGREGATE_CAP = 8_192;

    private static final long NO_POSITION = Long.MIN_VALUE;
    private static final Comparator<Long> PACKED_ORDER = Long::compare;

    private final Object ownerIdentity;
    private final NavigableMap<Long, CellClassification> nearCells = new TreeMap<>(PACKED_ORDER);
    private final Map<Block, NavigableSet<Long>> inverseIndex = new HashMap<>();
    private final Map<Long, Priority> priorityCells = new HashMap<>();
    private final EnumMap<Priority, NavigableSet<Long>> priorityOrder = new EnumMap<>(Priority.class);
    private final Map<Long, AdvisoryEntry> advisoryByPosition = new HashMap<>();
    private final Map<Object, NavigableSet<Long>> advisoryPositionsByBlock = new HashMap<>();
    private final Map<Object, Integer> advisoryCounts = new HashMap<>();
    private final NavigableSet<AdvisoryOrderKey> nonCurrentAdvisoryOrder = new TreeSet<>();
    private final NavigableSet<AdvisoryOrderKey> currentAdvisoryOrder = new TreeSet<>();
    private final long[] advisoryPromotions = new long[AdvisoryOrigin.values().length];
    private final long[] advisoryEvictions = new long[AdvisoryOrigin.values().length];
    // Package-private read-only counters make the bounded index/eviction seams deterministic in
    // the pure self-test without exposing instrumentation through the scanner query API.
    private long advisoryIndexVisits;
    private long perBlockEvictionCandidateVisits;
    private long aggregateEvictionSelections;
    private final Set<Long> blacklist = new HashSet<>();
    private final Set<Long> tickReadPositions = new HashSet<>();
    private final BlockScannerMetrics.Mutable tickMetrics = new BlockScannerMetrics.Mutable();

    private long scannerEpoch = Long.MIN_VALUE;
    private long knowledgeRevision;
    private Object worldIdentity;
    private String dimensionKey = "";
    private WindowBounds nearBounds;
    private long reconciliationCursor = NO_POSITION;
    private ProspectLease activeProspect;
    private long nextRequestId;

    public BlockScannerState() {
        this(new Object());
    }

    public BlockScannerState(Object ownerIdentity) {
        this.ownerIdentity = Objects.requireNonNull(ownerIdentity, "ownerIdentity");
        for (Priority priority : Priority.values()) {
            this.priorityOrder.put(priority, new TreeSet<>(PACKED_ORDER));
        }
    }

    public Object ownerIdentity() {
        return this.ownerIdentity;
    }

    public long scannerEpoch() {
        return this.scannerEpoch;
    }

    /**
     * Monotonic revision for query-visible scanner knowledge.  Reconciliation that observes the
     * same near classification does not advance it.
     */
    public long knowledgeRevision() {
        return this.knowledgeRevision;
    }

    public WindowBounds nearBounds() {
        return this.nearBounds;
    }

    public int nearCellCount() {
        return this.nearCells.size();
    }

    public int priorityDemand() {
        return this.priorityCells.size();
    }

    public int reconciliationDemand() {
        return this.nearCells.isEmpty() ? 0 : this.nearCells.size();
    }

    /**
     * Updates the 17x16x17 window without reading any cells.  A missing build-height overload keeps
     * the pure geometry useful in tests; the adapter should use the clipping overload for a real
     * dimension.
     */
    public WindowDelta updateNearWindow(
            long epoch,
            Object world,
            String dimension,
            int centerX,
            int centerY,
            int centerZ) {
        return this.updateNearWindow(
                epoch,
                world,
                dimension,
                centerX,
                centerY,
                centerZ,
                Integer.MIN_VALUE,
                Integer.MAX_VALUE);
    }

    public WindowDelta updateNearWindow(
            long epoch,
            Object world,
            String dimension,
            int centerX,
            int centerY,
            int centerZ,
            int minBuildHeight,
            int maxBuildHeight) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(dimension, "dimension");
        if (maxBuildHeight <= minBuildHeight) {
            throw new IllegalArgumentException("maxBuildHeight must be greater than minBuildHeight");
        }
        if (this.scannerEpoch != Long.MIN_VALUE && epoch < this.scannerEpoch) {
            throw new IllegalArgumentException("scanner epoch cannot move backwards");
        }
        WindowBounds next = WindowBounds.around(
                centerX,
                centerY,
                centerZ,
                minBuildHeight,
                maxBuildHeight);
        WindowBounds previous = this.nearBounds;
        boolean compatible = previous != null
                && this.scannerEpoch == epoch
                && this.worldIdentity == world
                && this.dimensionKey.equals(dimension);
        boolean overlap = compatible && previous.overlaps(next);
        boolean rebuild = previous == null || !overlap;
        boolean farRebuild = previous != null && rebuild;

        if (compatible && previous.equals(next)) {
            return new WindowDelta(List.of(), List.of(), false, false, next.cellCount());
        }

        if (previous != null && (!compatible || rebuild)) {
            // Advisory positions and blacklist decisions belong to one world/dimension epoch.
            // A same-world far move deliberately retains them; an incompatible epoch cannot.
            this.clearAdvisory();
            this.blacklist.clear();
            if (!compatible) {
                this.cancelActiveProspect();
            }
        }

        ArrayList<Long> exiting = new ArrayList<>();
        ArrayList<Long> entering = new ArrayList<>();
        if (rebuild) {
            exiting.addAll(this.nearCells.keySet());
            this.clearNearState();
            forEachPosition(next, packed -> {
                entering.add(packed);
                this.nearCells.put(packed, CellClassification.unknown());
                this.enqueuePriorityInternal(packed, Priority.ENTERING);
            });
            if (farRebuild) {
                this.cancelActiveProspect();
            }
            this.reconciliationCursor = NO_POSITION;
        } else {
            appendDifference(previous, next, packed -> {
                exiting.add(packed);
                this.removeInverse(packed);
                this.nearCells.remove(packed);
                this.removePriority(packed);
                this.updateAdvisoryEvictionMembership(packed);
            });
            appendDifference(next, previous, packed -> {
                this.nearCells.put(packed, CellClassification.unknown());
                this.enqueuePriorityInternal(packed, Priority.ENTERING);
                entering.add(packed);
            });
            if (this.nearCells.isEmpty()) {
                this.reconciliationCursor = NO_POSITION;
            }
        }

        this.scannerEpoch = epoch;
        this.worldIdentity = world;
        this.dimensionKey = dimension;
        this.nearBounds = next;
        if (previous == null || !compatible) {
            this.advanceKnowledgeRevision();
        }
        return new WindowDelta(entering, exiting, rebuild, farRebuild, next.cellCount());
    }

    public WindowDelta updateNearWindow(
            long epoch,
            Object world,
            String dimension,
            BlockPos center,
            int minBuildHeight,
            int maxBuildHeight) {
        Objects.requireNonNull(center, "center");
        return this.updateNearWindow(
                epoch,
                world,
                dimension,
                center.getX(),
                center.getY(),
                center.getZ(),
                minBuildHeight,
                maxBuildHeight);
    }

    /** Marks the scanner closed and makes every pre-close lease/receipt stale. */
    public void close() {
        this.cancelActiveProspect();
        this.clearNearState();
        this.clearAdvisory();
        this.blacklist.clear();
        this.nearBounds = null;
        this.worldIdentity = null;
        this.dimensionKey = "";
        this.scannerEpoch = this.scannerEpoch == Long.MAX_VALUE
                ? Long.MIN_VALUE
                : this.scannerEpoch + 1L;
        this.advanceKnowledgeRevision();
    }

    public void reset() {
        this.close();
    }

    private void clearNearState() {
        if (!this.inverseIndex.isEmpty()) {
            this.advanceKnowledgeRevision();
        }
        if (!this.currentAdvisoryOrder.isEmpty()) {
            this.nonCurrentAdvisoryOrder.addAll(this.currentAdvisoryOrder);
            this.currentAdvisoryOrder.clear();
        }
        this.nearCells.clear();
        this.inverseIndex.clear();
        this.priorityCells.clear();
        for (NavigableSet<Long> positions : this.priorityOrder.values()) {
            positions.clear();
        }
    }

    public CellClassification classification(long packedPosition) {
        return this.nearCells.getOrDefault(packedPosition, CellClassification.unknown());
    }

    public boolean containsNearPosition(long packedPosition) {
        return this.nearCells.containsKey(packedPosition);
    }

    public List<Long> retainedNearPositions() {
        ArrayList<Long> result = new ArrayList<>(this.nearCells.keySet());
        result.sort(PACKED_ORDER);
        return List.copyOf(result);
    }

    public boolean classifyNear(
            long packedPosition,
            CellClassification classification,
            long tick) {
        return this.classifyNear(packedPosition, classification, Priority.DIRTY, tick);
    }

    public boolean classifyNear(
            long packedPosition,
            CellClassification classification,
            Priority priority,
            long tick) {
        return this.classifyNear(
                packedPosition, classification, priority, AdvisoryOrigin.NEAR_OBSERVED, tick);
    }

    public boolean classifyNear(
            long packedPosition,
            CellClassification classification,
            Priority priority,
            AdvisoryOrigin origin,
            long tick) {
        Objects.requireNonNull(classification, "classification");
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(origin, "origin");
        if (!this.nearCells.containsKey(packedPosition)) {
            return false;
        }
        CellClassification old = this.nearCells.put(packedPosition, classification);
        boolean identical = old != null && sameClassification(old, classification);
        if (identical) {
            this.removePriority(packedPosition);
            if (classification.state() == CellState.BLOCK && origin != AdvisoryOrigin.NEAR_OBSERVED) {
                // Exact receipts and target prospecting intentionally refresh/promote provenance.
                this.recordAdvisory(
                        classification.block(), packedPosition, origin, tick, this.scannerEpoch);
            } else if (classification.state() == CellState.AIR) {
                this.removeAdvisory(packedPosition);
            }
            return true;
        }
        if (old != null && old.state() == CellState.BLOCK
                && (classification.state() != CellState.BLOCK || old.block() != classification.block())) {
            this.removeInverse(packedPosition, old.block());
        }
        if (classification.state() == CellState.BLOCK
                && (old == null || old.state() != CellState.BLOCK || old.block() != classification.block())) {
            this.addInverse(packedPosition, classification.block());
            this.recordAdvisory(
                    classification.block(), packedPosition, origin, tick, this.scannerEpoch);
        } else if (classification.state() == CellState.AIR) {
            this.removeAdvisory(packedPosition);
        } else if (classification.state() == CellState.UNKNOWN) {
            this.updateAdvisoryEvictionMembership(packedPosition);
        }
        this.removePriority(packedPosition);
        return true;
    }

    public boolean classifyNear(long packedPosition, CellState state, Block block, long tick) {
        return this.classifyNear(
                packedPosition,
                new CellClassification(state, block),
                Priority.DIRTY,
                tick);
    }

    public boolean markUnknown(long packedPosition) {
        if (!this.nearCells.containsKey(packedPosition)) {
            return false;
        }
        CellClassification previous = this.nearCells.put(
                packedPosition, CellClassification.unknown());
        if (previous != null && previous.state() == CellState.BLOCK) {
            this.removeInverse(packedPosition, previous.block());
        }
        this.updateAdvisoryEvictionMembership(packedPosition);
        this.enqueuePriorityInternal(packedPosition, Priority.COLD_REBUILD);
        return true;
    }

    public boolean removeAdvisory(long packedPosition) {
        return this.removeAdvisoryEntry(packedPosition) != null;
    }

    public List<Long> knownPositions(Block block) {
        if (block == null) {
            return List.of();
        }
        NavigableSet<Long> positions = this.inverseIndex.get(block);
        return positions == null ? List.of() : List.copyOf(positions);
    }

    public void enqueuePriority(long packedPosition, Priority priority) {
        if (this.nearCells.containsKey(packedPosition)) {
            this.enqueuePriorityInternal(packedPosition, priority);
        }
    }

    private void enqueuePriorityInternal(long packedPosition, Priority priority) {
        Priority previous = this.priorityCells.get(packedPosition);
        if (previous == null || priority.rank() < previous.rank()) {
            if (previous != null) {
                this.priorityOrder.get(previous).remove(packedPosition);
            }
            this.priorityCells.put(packedPosition, priority);
            this.priorityOrder.get(priority).add(packedPosition);
        }
    }

    private void removePriority(long packedPosition) {
        Priority previous = this.priorityCells.remove(packedPosition);
        if (previous != null) {
            this.priorityOrder.get(previous).remove(packedPosition);
        }
    }

    public List<PriorityCell> drainPriority(int maxReads) {
        if (maxReads <= 0 || this.priorityCells.isEmpty()) {
            return List.of();
        }
        int count = Math.min(maxReads, this.priorityCells.size());
        ArrayList<PriorityCell> result = new ArrayList<>(count);
        for (Priority priority : Priority.values()) {
            var iterator = this.priorityOrder.get(priority).iterator();
            while (iterator.hasNext() && result.size() < count) {
                long packed = iterator.next();
                iterator.remove();
                this.priorityCells.remove(packed);
                result.add(new PriorityCell(packed, priority));
            }
            if (result.size() == count) break;
        }
        return List.copyOf(result);
    }

    public List<Long> nextReconciliation(int maxReads) {
        if (maxReads <= 0 || this.nearCells.isEmpty()) {
            return List.of();
        }
        NavigableSet<Long> ordered = this.nearCells.navigableKeySet();
        int count = Math.min(maxReads, ordered.size());
        ArrayList<Long> result = new ArrayList<>(count);
        Long start = this.reconciliationCursor == NO_POSITION
                ? ordered.first() : ordered.ceiling(this.reconciliationCursor);
        if (start == null) start = ordered.first();
        for (long packed : ordered.tailSet(start, true)) {
            result.add(packed);
            if (result.size() == count) break;
        }
        if (result.size() < count) {
            for (long packed : ordered.headSet(start, false)) {
                result.add(packed);
                if (result.size() == count) break;
            }
        }
        Long next = ordered.higher(result.get(result.size() - 1));
        this.reconciliationCursor = next == null ? ordered.first() : next;
        return List.copyOf(result);
    }

    /**
     * Implements the fixed scheduler order: probes, prospect cells, reconciliation reserve,
     * priority work, and then the remaining reconciliation target.
     */
    public WorkBudget allocateBudget(
            int prospectCellDemand,
            int nearPriorityDemand,
            int reconciliationDemand,
            int prospectProbeDemand,
            boolean prospectActive) {
        int probes = prospectActive ? clamp(prospectProbeDemand, 0, PROSPECT_SECTION_PROBE_MAX) : 0;
        int prospect = prospectActive ? clamp(prospectCellDemand, 0, PROSPECT_CELL_READ_MAX) : 0;
        int reconcileDemand = Math.max(0, reconciliationDemand);
        int reserve = Math.min(reconcileDemand, NEAR_RECONCILE_FLOOR);
        int capacity = SCANNER_CELL_READ_HARD_CAP - prospect - reserve;
        int priority = Math.min(Math.max(0, nearPriorityDemand), capacity);
        int afterPriority = capacity - priority;
        int reconciliation = Math.min(
                Math.min(reconcileDemand, NEAR_RECONCILE_TARGET),
                reserve + afterPriority);
        return new WorkBudget(probes, prospect, priority, reconciliation);
    }

    public void beginTick() {
        this.tickMetrics.clearTick();
        this.tickReadPositions.clear();
    }

    /** Records actual reads, applying the same hard cap used by {@link #allocateBudget}. */
    public int recordNearCellReads(int requested) {
        int accepted = Math.min(
                Math.max(0, requested),
                SCANNER_CELL_READ_HARD_CAP - this.tickMetrics.nearCellReads - this.tickMetrics.prospectCellReads);
        this.tickMetrics.nearCellReads += accepted;
        return accepted;
    }

    /** Records one packed near-cell read and rejects a duplicate read in the same tick. */
    public boolean recordNearCellRead(long packedPosition) {
        if (!this.nearCells.containsKey(packedPosition) || this.tickReadPositions.contains(packedPosition)) {
            return false;
        }
        if (this.recordNearCellReads(1) != 1) {
            return false;
        }
        this.tickReadPositions.add(packedPosition);
        return true;
    }

    public int recordProspectCellReads(int requested) {
        int accepted = Math.min(
                Math.max(0, requested),
                Math.min(
                        PROSPECT_CELL_READ_MAX - this.tickMetrics.prospectCellReads,
                        SCANNER_CELL_READ_HARD_CAP
                                - this.tickMetrics.nearCellReads
                                - this.tickMetrics.prospectCellReads));
        this.tickMetrics.prospectCellReads += accepted;
        return accepted;
    }

    /** Records one packed prospect-cell read and rejects a duplicate read in the same tick. */
    public boolean recordProspectCellRead(long packedPosition) {
        if (this.tickReadPositions.contains(packedPosition)) {
            return false;
        }
        if (this.recordProspectCellReads(1) != 1) {
            return false;
        }
        this.tickReadPositions.add(packedPosition);
        return true;
    }

    public int recordProspectSectionProbes(int requested) {
        int accepted = Math.min(
                Math.max(0, requested),
                PROSPECT_SECTION_PROBE_MAX - this.tickMetrics.prospectSectionProbes);
        this.tickMetrics.prospectSectionProbes += accepted;
        return accepted;
    }

    public void recordUnavailableChunkAttempt() {
        this.tickMetrics.unavailableChunkAttempts++;
    }

    public void recordPriorityReads(int count) {
        this.tickMetrics.priorityReads += Math.max(0, count);
    }

    public void recordReconciliationReads(int count) {
        this.tickMetrics.reconciliationReads += Math.max(0, count);
    }

    public BlockScannerMetrics metrics() {
        return this.tickMetrics.snapshot();
    }

    public BlockScannerMetrics metricsSnapshot() {
        return this.metrics();
    }

    public boolean recordAdvisory(
            Object blockIdentity,
            long packedPosition,
            AdvisoryOrigin origin,
            long lastConfirmedTick,
            long epoch) {
        Objects.requireNonNull(blockIdentity, "blockIdentity");
        Objects.requireNonNull(origin, "origin");
        if (epoch != this.scannerEpoch) {
            return false;
        }
        AdvisoryEntry previous = this.advisoryByPosition.get(packedPosition);
        AdvisoryEntry updated = new AdvisoryEntry(
                blockIdentity,
                packedPosition,
                origin,
                lastConfirmedTick,
                epoch);
        boolean promoted = previous == null
                || !previous.blockIdentity().equals(blockIdentity)
                || previous.origin() != origin
                || previous.epoch() != epoch;
        if (previous == null) {
            this.incrementAdvisoryCount(blockIdentity);
            this.addAdvisoryPosition(blockIdentity, packedPosition);
        } else if (!previous.blockIdentity().equals(blockIdentity)) {
            this.removeAdvisoryPosition(previous.blockIdentity(), packedPosition);
            this.decrementAdvisoryCount(previous.blockIdentity());
            this.incrementAdvisoryCount(blockIdentity);
            this.addAdvisoryPosition(blockIdentity, packedPosition);
        }
        if (previous != null) {
            this.removeAdvisoryEvictionOrder(previous);
        }
        this.advisoryByPosition.put(packedPosition, updated);
        this.addAdvisoryEvictionOrder(updated);
        if (previous == null || !Objects.equals(previous.blockIdentity(), blockIdentity)) {
            this.advanceKnowledgeRevision();
        }
        if (promoted) this.advisoryPromotions[origin.ordinal()]++;
        if (this.advisoryCounts.getOrDefault(blockIdentity, 0) > ADVISORY_PER_BLOCK_CAP) {
            this.evictBlockOverflow(blockIdentity);
        }
        if (this.advisoryByPosition.size() > ADVISORY_AGGREGATE_CAP) {
            this.evictAggregateOverflow();
        }
        return promoted;
    }

    public int advisorySize() {
        return this.advisoryByPosition.size();
    }

    public AdvisoryMetrics advisoryMetricsSnapshot() {
        return new AdvisoryMetrics(
                this.advisoryPromotions[AdvisoryOrigin.NEAR_OBSERVED.ordinal()],
                this.advisoryPromotions[AdvisoryOrigin.OWN_MUTATION.ordinal()],
                this.advisoryPromotions[AdvisoryOrigin.TARGET_PROSPECTED.ordinal()],
                this.advisoryEvictions[AdvisoryOrigin.NEAR_OBSERVED.ordinal()],
                this.advisoryEvictions[AdvisoryOrigin.OWN_MUTATION.ordinal()],
                this.advisoryEvictions[AdvisoryOrigin.TARGET_PROSPECTED.ordinal()]);
    }

    public List<AdvisoryEntry> advisoryEntries(boolean includeBlacklisted) {
        ArrayList<AdvisoryEntry> entries = new ArrayList<>();
        for (AdvisoryEntry entry : this.advisoryByPosition.values()) {
            if (entry.epoch() == this.scannerEpoch
                    && (includeBlacklisted || !this.blacklist.contains(entry.packedPosition()))) {
                entries.add(entry);
            }
        }
        entries.sort(Comparator.comparingLong(AdvisoryEntry::packedPosition));
        return List.copyOf(entries);
    }

    public List<Long> advisoryPositions(Object blockIdentity, boolean includeBlacklisted) {
        NavigableSet<Long> indexed = this.advisoryPositionsByBlock.get(blockIdentity);
        if (indexed == null || indexed.isEmpty()) {
            return List.of();
        }
        ArrayList<Long> positions = new ArrayList<>(indexed.size());
        for (long packed : indexed) {
            this.advisoryIndexVisits++;
            if (includeBlacklisted || !this.blacklist.contains(packed)) {
                positions.add(packed);
            }
        }
        return List.copyOf(positions);
    }

    long advisoryIndexVisitsForSelfTest() {
        return this.advisoryIndexVisits;
    }

    long perBlockEvictionCandidateVisitsForSelfTest() {
        return this.perBlockEvictionCandidateVisits;
    }

    long aggregateEvictionSelectionsForSelfTest() {
        return this.aggregateEvictionSelections;
    }

    public void blacklist(long packedPosition) {
        this.blacklist.add(packedPosition);
    }

    public void unblacklist(long packedPosition) {
        this.blacklist.remove(packedPosition);
    }

    public boolean isBlacklisted(long packedPosition) {
        return this.blacklist.contains(packedPosition);
    }

    private void evictBlockOverflow(Object blockIdentity) {
        while (this.advisoryCounts.getOrDefault(blockIdentity, 0) > ADVISORY_PER_BLOCK_CAP) {
            AdvisoryEntry candidate = this.oldestEvictable(blockIdentity, true);
            if (candidate == null) {
                return;
            }
            this.evictAdvisory(candidate);
        }
    }

    private void evictAggregateOverflow() {
        while (this.advisoryByPosition.size() > ADVISORY_AGGREGATE_CAP) {
            AdvisoryEntry candidate = this.oldestEvictable(null, false);
            if (candidate == null) {
                return;
            }
            this.evictAdvisory(candidate);
        }
    }

    private void evictAdvisory(AdvisoryEntry entry) {
        AdvisoryEntry removed = this.removeAdvisoryEntry(entry.packedPosition());
        if (removed != null) {
            this.advisoryEvictions[removed.origin().ordinal()]++;
            this.tickMetrics.advisoryEvictions++;
        }
    }

    private AdvisoryEntry removeAdvisoryEntry(long packedPosition) {
        AdvisoryEntry removed = this.advisoryByPosition.remove(packedPosition);
        if (removed != null) {
            this.removeAdvisoryPosition(removed.blockIdentity(), packedPosition);
            this.decrementAdvisoryCount(removed.blockIdentity());
            this.removeAdvisoryEvictionOrder(removed);
            this.advanceKnowledgeRevision();
        }
        return removed;
    }

    private void incrementAdvisoryCount(Object blockIdentity) {
        this.advisoryCounts.merge(blockIdentity, 1, Integer::sum);
    }

    private void decrementAdvisoryCount(Object blockIdentity) {
        Integer count = this.advisoryCounts.get(blockIdentity);
        if (count == null || count <= 1) this.advisoryCounts.remove(blockIdentity);
        else this.advisoryCounts.put(blockIdentity, count - 1);
    }

    private void clearAdvisory() {
        if (!this.advisoryByPosition.isEmpty()) {
            this.advanceKnowledgeRevision();
        }
        this.advisoryByPosition.clear();
        this.advisoryPositionsByBlock.clear();
        this.advisoryCounts.clear();
        this.nonCurrentAdvisoryOrder.clear();
        this.currentAdvisoryOrder.clear();
    }

    private AdvisoryEntry oldestEvictable(Object blockIdentity, boolean filterBlock) {
        if (!filterBlock) {
            AdvisoryOrderKey key = !this.nonCurrentAdvisoryOrder.isEmpty()
                    ? this.nonCurrentAdvisoryOrder.first()
                    : this.currentAdvisoryOrder.isEmpty() ? null : this.currentAdvisoryOrder.first();
            if (key != null) {
                this.aggregateEvictionSelections++;
            }
            return key == null ? null : this.advisoryByPosition.get(key.packedPosition());
        }
        NavigableSet<Long> positions = this.advisoryPositionsByBlock.get(blockIdentity);
        if (positions == null || positions.isEmpty()) {
            return null;
        }
        AdvisoryEntry candidate = null;
        for (long packedPosition : positions) {
            this.perBlockEvictionCandidateVisits++;
            AdvisoryEntry entry = this.advisoryByPosition.get(packedPosition);
            if (entry == null) {
                continue;
            }
            boolean entryIsCurrent = this.isCurrentNearClassification(entry);
            boolean candidateIsCurrent = candidate != null && this.isCurrentNearClassification(candidate);
            if (candidate == null
                    || (candidateIsCurrent && !entryIsCurrent)
                    || (candidateIsCurrent == entryIsCurrent
                            && (entry.lastConfirmedTick() < candidate.lastConfirmedTick()
                            || (entry.lastConfirmedTick() == candidate.lastConfirmedTick()
                                    && entry.packedPosition() < candidate.packedPosition())))) {
                candidate = entry;
            }
        }
        return candidate;
    }

    private void addAdvisoryPosition(Object blockIdentity, long packedPosition) {
        this.advisoryPositionsByBlock
                .computeIfAbsent(blockIdentity, ignored -> new TreeSet<>(PACKED_ORDER))
                .add(packedPosition);
    }

    private void removeAdvisoryPosition(Object blockIdentity, long packedPosition) {
        NavigableSet<Long> positions = this.advisoryPositionsByBlock.get(blockIdentity);
        if (positions == null) {
            return;
        }
        positions.remove(packedPosition);
        if (positions.isEmpty()) {
            this.advisoryPositionsByBlock.remove(blockIdentity);
        }
    }

    private void addAdvisoryEvictionOrder(AdvisoryEntry entry) {
        this.advisoryOrder(this.isCurrentNearClassification(entry)).add(
                new AdvisoryOrderKey(entry.lastConfirmedTick(), entry.packedPosition()));
    }

    private void removeAdvisoryEvictionOrder(AdvisoryEntry entry) {
        AdvisoryOrderKey key = new AdvisoryOrderKey(entry.lastConfirmedTick(), entry.packedPosition());
        this.currentAdvisoryOrder.remove(key);
        this.nonCurrentAdvisoryOrder.remove(key);
    }

    private void updateAdvisoryEvictionMembership(long packedPosition) {
        AdvisoryEntry entry = this.advisoryByPosition.get(packedPosition);
        if (entry == null) {
            return;
        }
        this.removeAdvisoryEvictionOrder(entry);
        this.addAdvisoryEvictionOrder(entry);
    }

    private NavigableSet<AdvisoryOrderKey> advisoryOrder(boolean current) {
        return current ? this.currentAdvisoryOrder : this.nonCurrentAdvisoryOrder;
    }

    private boolean isCurrentNearClassification(AdvisoryEntry entry) {
        if (!(entry.blockIdentity() instanceof Block block)) {
            return false;
        }
        CellClassification classification = this.nearCells.get(entry.packedPosition());
        return classification != null
                && classification.state() == CellState.BLOCK
                && classification.block() == block;
    }

    private void removeInverse(long packedPosition) {
        CellClassification old = this.nearCells.get(packedPosition);
        if (old != null && old.state() == CellState.BLOCK) {
            this.removeInverse(packedPosition, old.block());
        }
    }

    private void removeInverse(long packedPosition, Block block) {
        if (block == null) {
            return;
        }
        NavigableSet<Long> positions = this.inverseIndex.get(block);
        if (positions != null) {
            if (positions.remove(packedPosition)) {
                this.advanceKnowledgeRevision();
            }
            if (positions.isEmpty()) {
                this.inverseIndex.remove(block);
            }
        }
    }

    private void addInverse(long packedPosition, Block block) {
        if (block == null) {
            return;
        }
        if (this.inverseIndex
                .computeIfAbsent(block, ignored -> new TreeSet<>(PACKED_ORDER))
                .add(packedPosition)) {
            this.advanceKnowledgeRevision();
        }
    }

    private static boolean sameClassification(CellClassification first, CellClassification second) {
        return first.state() == second.state() && first.block() == second.block();
    }

    private void advanceKnowledgeRevision() {
        if (this.knowledgeRevision != Long.MAX_VALUE) {
            this.knowledgeRevision++;
        }
    }

    // ----- Demand prospecting ---------------------------------------------------------------

    public ProspectLease requestOrRefreshProspect(
            ProspectLease current,
            long noSourceEpisodeId,
            Collection<String> exactTargets,
            long nowTick,
            long currentColumn,
            int sectionCount) {
        return this.requestOrRefreshProspect(
                current,
                this.ownerIdentity,
                this.scannerEpoch,
                noSourceEpisodeId,
                exactTargets,
                nowTick,
                currentColumn,
                sectionCount);
    }

    public ProspectLease requestOrRefreshProspect(
            ProspectLease current,
            Object owner,
            long epoch,
            long noSourceEpisodeId,
            Collection<String> exactTargets,
            long nowTick,
            long currentColumn,
            int sectionCount) {
        if (owner != this.ownerIdentity || (this.scannerEpoch != Long.MIN_VALUE && epoch != this.scannerEpoch)) {
            return null;
        }
        List<String> canonicalTargets = canonicalTargets(exactTargets);
        ProspectLease active = this.activeProspect;
        if (active != null) {
            if (active.status() == ProspectTerminal.ACTIVE
                    && active.matches(owner, epoch, noSourceEpisodeId, canonicalTargets)) {
                if (this.expireIfStale(active, nowTick)) {
                    return active;
                }
                active.heartbeat(nowTick);
                this.admitProspectColumn(active, currentColumn, sectionCount);
                return active;
            }
            if (active.matchesOwnerEpochEpisode(owner, epoch, noSourceEpisodeId)) {
                // A target replacement in one logical no-source episode is terminal; do not
                // silently create a second request while the parent remains source-less.
                if (active.status() == ProspectTerminal.ACTIVE) {
                    active.cancel();
                }
                return active;
            }
            if (active.status() != ProspectTerminal.ACTIVE
                    && active.matches(owner, epoch, noSourceEpisodeId, canonicalTargets)) {
                return active;
            }
        }
        if (current != null
                && current.status() != ProspectTerminal.ACTIVE
                && current.matches(owner, epoch, noSourceEpisodeId, canonicalTargets)) {
            return current;
        }
        if (active != null && active.status() == ProspectTerminal.ACTIVE) {
            active.cancel();
        }

        ProspectLease lease = new ProspectLease(
                owner,
                epoch,
                ++this.nextRequestId,
                noSourceEpisodeId,
                canonicalTargets,
                nowTick,
                nowTick + PROSPECT_ABSOLUTE_TICK_CAP);
        this.activeProspect = lease;
        this.tickMetrics.prospectRequests++;
        this.admitProspectColumn(lease, currentColumn, sectionCount);
        return lease;
    }

    public ProspectLease activeProspect() {
        return this.activeProspect;
    }

    public void cancelProspect(ProspectLease lease) {
        if (lease != null && lease == this.activeProspect) {
            lease.cancel();
        }
    }

    private void cancelActiveProspect() {
        if (this.activeProspect != null && this.activeProspect.status() == ProspectTerminal.ACTIVE) {
            this.activeProspect.cancel();
        }
    }

    private boolean expireIfStale(ProspectLease lease, long nowTick) {
        if (nowTick >= lease.deadlineTick()) {
            lease.expire();
            return true;
        }
        if (nowTick > lease.lastRefreshTick() + 1L) {
            lease.expire();
            return true;
        }
        return false;
    }

    boolean admitProspectColumn(ProspectLease lease, long columnKey, int sectionCount) {
        if (lease == null || lease != this.activeProspect || lease.status() != ProspectTerminal.ACTIVE) {
            return false;
        }
        if (sectionCount < 0) {
            throw new IllegalArgumentException("sectionCount cannot be negative");
        }
        if (!lease.columns.containsKey(columnKey) && lease.columns.size() >= PROSPECT_COLUMN_CAP) {
            this.tickMetrics.prospectColumnCapRejects++;
            return false;
        }
        lease.columns.putIfAbsent(columnKey, new ColumnCursor(sectionCount));
        if (lease.currentColumn == NO_POSITION) {
            lease.currentColumn = lease.columns.keySet().iterator().next();
        }
        return true;
    }

    public Optional<ProspectCursor> nextProspectCursor(ProspectLease lease, long nowTick) {
        if (lease == null || lease != this.activeProspect || lease.status() != ProspectTerminal.ACTIVE) {
            return Optional.empty();
        }
        if (this.expireIfStale(lease, nowTick)) {
            return Optional.empty();
        }
        while (true) {
            if (lease.columns.isEmpty()) {
                lease.exhaust();
                return Optional.empty();
            }
            if (lease.currentColumn == NO_POSITION) {
                lease.currentColumn = lease.columns.keySet().iterator().next();
            }
            ColumnCursor cursor = lease.columns.get(lease.currentColumn);
            if (cursor != null && cursor.sectionIndex < cursor.sectionCount) {
                return Optional.of(new ProspectCursor(
                        lease.requestId(),
                        lease.currentColumn,
                        cursor.sectionIndex,
                        cursor.cellIndex));
            }
            Long next = nextColumnAfter(lease.columns, lease.currentColumn);
            if (next == null) {
                if (lease.columns.size() >= PROSPECT_COLUMN_CAP) {
                    lease.exhaust();
                }
                return Optional.empty();
            }
            lease.currentColumn = next;
        }
    }

    public boolean advanceProspectCursor(ProspectLease lease) {
        if (lease == null || lease != this.activeProspect || lease.status() != ProspectTerminal.ACTIVE) {
            return false;
        }
        ColumnCursor cursor = lease.columns.get(lease.currentColumn);
        if (cursor == null) {
            return false;
        }
        cursor.cellIndex++;
        if (cursor.cellIndex >= 4_096) {
            cursor.cellIndex = 0;
            cursor.sectionIndex++;
        }
        return true;
    }

    /** Advances a palette-negative/air section in O(1), without pretending 4,096 cells were read. */
    public boolean skipProspectSection(ProspectLease lease) {
        if (lease == null || lease != this.activeProspect || lease.status() != ProspectTerminal.ACTIVE) {
            return false;
        }
        ColumnCursor cursor = lease.columns.get(lease.currentColumn);
        if (cursor == null) {
            return false;
        }
        cursor.cellIndex = 0;
        cursor.sectionIndex++;
        return true;
    }

    private static Long nextColumnAfter(LinkedHashMap<Long, ColumnCursor> columns, long current) {
        boolean found = false;
        for (long key : columns.keySet()) {
            if (found) {
                return key;
            }
            if (key == current) {
                found = true;
            }
        }
        return null;
    }

    public boolean publishProspect(
            ProspectLease lease,
            long requestId,
            Object owner,
            long epoch,
            long noSourceEpisodeId,
            Collection<String> exactTargets,
            Object handle,
            long nowTick,
            String targetKey,
            long packedPosition) {
        return this.publishProspect(
                lease, requestId, owner, epoch, noSourceEpisodeId, exactTargets, handle,
                nowTick, targetKey, targetKey, packedPosition);
    }

    public boolean publishProspect(
            ProspectLease lease,
            long requestId,
            Object owner,
            long epoch,
            long noSourceEpisodeId,
            Collection<String> exactTargets,
            Object handle,
            long nowTick,
            String targetKey,
            Object blockIdentity,
            long packedPosition) {
        List<String> canonicalTargets = canonicalTargets(exactTargets);
        boolean valid = lease != null
                && lease == this.activeProspect
                && lease.status() == ProspectTerminal.ACTIVE
                && requestId == lease.requestId()
                && owner == lease.ownerIdentity()
                && owner == this.ownerIdentity
                && epoch == lease.epoch()
                && epoch == this.scannerEpoch
                && noSourceEpisodeId == lease.episodeId()
                && lease.targetKeys().equals(canonicalTargets)
                && handle == lease.handle()
                && nowTick < lease.deadlineTick()
                && nowTick <= lease.lastRefreshTick() + 1L
                && lease.targetKeys().contains(targetKey);
        if (!valid) {
            this.tickMetrics.stalePublicationRejects++;
            return false;
        }
        return this.recordAdvisory(
                blockIdentity,
                packedPosition,
                AdvisoryOrigin.TARGET_PROSPECTED,
                nowTick,
                epoch);
    }

    public boolean publishProspect(
            ProspectLease lease,
            Object owner,
            long epoch,
            long noSourceEpisodeId,
            Collection<String> exactTargets,
            Object handle,
            long nowTick,
            String targetKey,
            long packedPosition) {
        return this.publishProspect(
                lease,
                lease == null ? Long.MIN_VALUE : lease.requestId(),
                owner,
                epoch,
                noSourceEpisodeId,
                exactTargets,
                handle,
                nowTick,
                targetKey,
                packedPosition);
    }

    private static List<String> canonicalTargets(Collection<String> exactTargets) {
        if (exactTargets == null || exactTargets.isEmpty()) {
            return List.of();
        }
        ArrayList<String> sorted = new ArrayList<>();
        for (String target : exactTargets) {
            if (target == null || target.isBlank()) {
                throw new IllegalArgumentException("target keys must be non-blank");
            }
            sorted.add(target);
        }
        sorted.sort(String::compareTo);
        ArrayList<String> deduplicated = new ArrayList<>(sorted.size());
        String previous = null;
        for (String target : sorted) {
            if (!target.equals(previous)) {
                deduplicated.add(target);
                previous = target;
            }
        }
        return List.copyOf(deduplicated);
    }

    static long targetFingerprint(Collection<String> targets) {
        long hash = 0xcbf29ce484222325L;
        for (String target : canonicalTargets(targets)) {
            byte[] bytes = target.getBytes(StandardCharsets.UTF_8);
            for (byte value : bytes) {
                hash ^= value & 0xffL;
                hash *= 0x100000001b3L;
            }
            hash ^= 0xffL;
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(max, Math.max(min, value));
    }

    private static void forEachPosition(WindowBounds bounds, LongConsumer consumer) {
        for (int y = bounds.minY(); y <= bounds.maxY(); y++) {
            for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                for (int x = bounds.minX(); x <= bounds.maxX(); x++) {
                    consumer.accept(BlockPos.asLong(x, y, z));
                }
            }
        }
    }

    /** Enumerates source minus subtract as disjoint geometric slabs. */
    private static void appendDifference(
            WindowBounds source, WindowBounds subtract, LongConsumer consumer) {
        if (source.cellCount() == 0) {
            return;
        }
        if (!source.overlaps(subtract)) {
            forEachPosition(source, consumer);
            return;
        }
        int overlapMinX = Math.max(source.minX(), subtract.minX());
        int overlapMaxX = Math.min(source.maxX(), subtract.maxX());
        int overlapMinY = Math.max(source.minY(), subtract.minY());
        int overlapMaxY = Math.min(source.maxY(), subtract.maxY());
        int overlapMinZ = Math.max(source.minZ(), subtract.minZ());
        int overlapMaxZ = Math.min(source.maxZ(), subtract.maxZ());

        appendBox(
                source.minX(), Math.min(source.maxX(), overlapMinX - 1),
                source.minY(), source.maxY(), source.minZ(), source.maxZ(), consumer);
        appendBox(
                Math.max(source.minX(), overlapMaxX + 1), source.maxX(),
                source.minY(), source.maxY(), source.minZ(), source.maxZ(), consumer);
        appendBox(
                overlapMinX, overlapMaxX,
                source.minY(), Math.min(source.maxY(), overlapMinY - 1),
                source.minZ(), source.maxZ(), consumer);
        appendBox(
                overlapMinX, overlapMaxX,
                Math.max(source.minY(), overlapMaxY + 1), source.maxY(),
                source.minZ(), source.maxZ(), consumer);
        appendBox(
                overlapMinX, overlapMaxX, overlapMinY, overlapMaxY,
                source.minZ(), Math.min(source.maxZ(), overlapMinZ - 1), consumer);
        appendBox(
                overlapMinX, overlapMaxX, overlapMinY, overlapMaxY,
                Math.max(source.minZ(), overlapMaxZ + 1), source.maxZ(), consumer);
    }

    private static void appendBox(
            int minX,
            int maxX,
            int minY,
            int maxY,
            int minZ,
            int maxZ,
            LongConsumer consumer) {
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            return;
        }
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    consumer.accept(BlockPos.asLong(x, y, z));
                }
            }
        }
    }

    public enum CellState {
        UNKNOWN,
        AIR,
        BLOCK
    }

    public record CellClassification(CellState state, Block block) {
        public CellClassification {
            Objects.requireNonNull(state, "state");
            if (state == CellState.BLOCK && block == null) {
                throw new IllegalArgumentException("BLOCK classification requires a block");
            }
            if (state != CellState.BLOCK && block != null) {
                throw new IllegalArgumentException("only BLOCK classification may carry a block");
            }
        }

        public static CellClassification unknown() {
            return new CellClassification(CellState.UNKNOWN, null);
        }

        public static CellClassification air() {
            return new CellClassification(CellState.AIR, null);
        }

        public static CellClassification block(Block block) {
            return new CellClassification(CellState.BLOCK, block);
        }
    }

    public enum Priority {
        EXACT_RECEIPT(0),
        ENTERING(1),
        DIRTY(2),
        COLD_REBUILD(3);

        private final int rank;

        Priority(int rank) {
            this.rank = rank;
        }

        int rank() {
            return this.rank;
        }
    }

    public record PriorityCell(long packedPosition, Priority priority) {
        public PriorityCell {
            Objects.requireNonNull(priority, "priority");
        }
    }

    public record WindowDelta(
            List<Long> entering,
            List<Long> exiting,
            boolean rebuilt,
            boolean farRebuild,
            int cellCount) {
        public WindowDelta {
            entering = immutableSorted(entering);
            exiting = immutableSorted(exiting);
            if (cellCount < 0) {
                throw new IllegalArgumentException("cellCount cannot be negative");
            }
        }
    }

    public record WindowBounds(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        static WindowBounds around(
                int centerX,
                int centerY,
                int centerZ,
                int minBuildHeight,
                int maxBuildHeight) {
            int minY = Math.max(centerY - NEAR_Y_BELOW, minBuildHeight);
            int maxY = Math.min(centerY + NEAR_Y_ABOVE, maxBuildHeight - 1);
            return new WindowBounds(
                    centerX - NEAR_X_RADIUS,
                    centerX + NEAR_X_RADIUS,
                    minY,
                    maxY,
                    centerZ - NEAR_Z_RADIUS,
                    centerZ + NEAR_Z_RADIUS);
        }

        public boolean contains(long packedPosition) {
            int x = BlockPos.getX(packedPosition);
            int y = BlockPos.getY(packedPosition);
            int z = BlockPos.getZ(packedPosition);
            return x >= this.minX && x <= this.maxX
                    && y >= this.minY && y <= this.maxY
                    && z >= this.minZ && z <= this.maxZ;
        }

        public boolean overlaps(WindowBounds other) {
            return other != null
                    && !this.isEmpty()
                    && !other.isEmpty()
                    && this.minX <= other.maxX && other.minX <= this.maxX
                    && this.minY <= other.maxY && other.minY <= this.maxY
                    && this.minZ <= other.maxZ && other.minZ <= this.maxZ;
        }

        public boolean isEmpty() {
            return this.maxX < this.minX || this.maxY < this.minY || this.maxZ < this.minZ;
        }

        public int cellCount() {
            if (this.maxX < this.minX || this.maxY < this.minY || this.maxZ < this.minZ) {
                return 0;
            }
            return (this.maxX - this.minX + 1)
                    * (this.maxY - this.minY + 1)
                    * (this.maxZ - this.minZ + 1);
        }

        List<Long> positions() {
            if (this.cellCount() == 0) {
                return List.of();
            }
            ArrayList<Long> positions = new ArrayList<>(this.cellCount());
            for (int y = this.minY; y <= this.maxY; y++) {
                for (int z = this.minZ; z <= this.maxZ; z++) {
                    for (int x = this.minX; x <= this.maxX; x++) {
                        positions.add(BlockPos.asLong(x, y, z));
                    }
                }
            }
            positions.sort(PACKED_ORDER);
            return List.copyOf(positions);
        }
    }

    public record WorkBudget(
            int prospectSectionProbes,
            int prospectCellReads,
            int nearPriorityReads,
            int nearReconciliationReads) {
        public WorkBudget {
            if (prospectSectionProbes < 0 || prospectSectionProbes > PROSPECT_SECTION_PROBE_MAX) {
                throw new IllegalArgumentException("prospect probe cap exceeded");
            }
            if (prospectCellReads < 0 || prospectCellReads > PROSPECT_CELL_READ_MAX) {
                throw new IllegalArgumentException("prospect cell cap exceeded");
            }
            if (nearPriorityReads < 0 || nearReconciliationReads < 0
                    || prospectCellReads + nearPriorityReads + nearReconciliationReads
                            > SCANNER_CELL_READ_HARD_CAP) {
                throw new IllegalArgumentException("scanner cell cap exceeded");
            }
        }

        public int totalCellReads() {
            return this.prospectCellReads + this.nearPriorityReads + this.nearReconciliationReads;
        }
    }

    public enum AdvisoryOrigin {
        NEAR_OBSERVED(0),
        OWN_MUTATION(1),
        TARGET_PROSPECTED(2);

        private final int rank;

        AdvisoryOrigin(int rank) {
            this.rank = rank;
        }

        public int rank() {
            return this.rank;
        }
    }

    public record AdvisoryEntry(
            Object blockIdentity,
            long packedPosition,
            AdvisoryOrigin origin,
            long lastConfirmedTick,
            long epoch) {
        public AdvisoryEntry {
            Objects.requireNonNull(blockIdentity, "blockIdentity");
            Objects.requireNonNull(origin, "origin");
        }
    }

    private record AdvisoryOrderKey(long lastConfirmedTick, long packedPosition)
            implements Comparable<AdvisoryOrderKey> {
        @Override
        public int compareTo(AdvisoryOrderKey other) {
            int tickComparison = Long.compare(this.lastConfirmedTick, other.lastConfirmedTick);
            return tickComparison != 0
                    ? tickComparison
                    : Long.compare(this.packedPosition, other.packedPosition);
        }
    }

    public record AdvisoryMetrics(
            long nearPromotions,
            long ownMutationPromotions,
            long targetProspectPromotions,
            long nearEvictions,
            long ownMutationEvictions,
            long targetProspectEvictions) {
        public AdvisoryMetrics {
            if (nearPromotions < 0 || ownMutationPromotions < 0 || targetProspectPromotions < 0
                    || nearEvictions < 0 || ownMutationEvictions < 0 || targetProspectEvictions < 0) {
                throw new IllegalArgumentException("advisory metrics cannot be negative");
            }
        }
    }

    public enum ProspectTerminal {
        ACTIVE,
        EXHAUSTED,
        EXPIRED,
        CANCELLED
    }

    public record ProspectCursor(
            long requestId,
            long columnKey,
            int sectionIndex,
            int cellIndex) {
        public ProspectCursor {
            if (sectionIndex < 0 || cellIndex < 0 || cellIndex >= 4_096) {
                throw new IllegalArgumentException("invalid prospect cursor");
            }
        }
    }

    public static final class ProspectLease {
        private final Object ownerIdentity;
        private final long epoch;
        private final long requestId;
        private final long episodeId;
        private final List<String> targetKeys;
        private final long targetFingerprint;
        private final long createdTick;
        private final long deadlineTick;
        private final Object handle = new Object();
        private final LinkedHashMap<Long, ColumnCursor> columns = new LinkedHashMap<>();
        private long lastRefreshTick;
        private long currentColumn = NO_POSITION;
        private ProspectTerminal status = ProspectTerminal.ACTIVE;

        private ProspectLease(
                Object ownerIdentity,
                long epoch,
                long requestId,
                long episodeId,
                List<String> targetKeys,
                long createdTick,
                long deadlineTick) {
            this.ownerIdentity = ownerIdentity;
            this.epoch = epoch;
            this.requestId = requestId;
            this.episodeId = episodeId;
            this.targetKeys = List.copyOf(targetKeys);
            this.targetFingerprint = BlockScannerState.targetFingerprint(targetKeys);
            this.createdTick = createdTick;
            this.lastRefreshTick = createdTick;
            this.deadlineTick = deadlineTick;
        }

        private void heartbeat(long nowTick) {
            this.lastRefreshTick = Math.max(this.lastRefreshTick, nowTick);
        }

        private void cancel() {
            this.status = ProspectTerminal.CANCELLED;
        }

        private void expire() {
            this.status = ProspectTerminal.EXPIRED;
        }

        private void exhaust() {
            this.status = ProspectTerminal.EXHAUSTED;
        }

        private boolean matches(
                Object owner,
                long epoch,
                long episode,
                List<String> targets) {
            return this.ownerIdentity == owner
                    && this.epoch == epoch
                    && this.episodeId == episode
                    && this.targetKeys.equals(targets);
        }

        private boolean matchesOwnerEpochEpisode(Object owner, long epoch, long episode) {
            return this.ownerIdentity == owner && this.epoch == epoch && this.episodeId == episode;
        }

        public Object ownerIdentity() {
            return this.ownerIdentity;
        }

        public long epoch() {
            return this.epoch;
        }

        public long requestId() {
            return this.requestId;
        }

        public long episodeId() {
            return this.episodeId;
        }

        public List<String> targetKeys() {
            return this.targetKeys;
        }

        public long targetFingerprint() {
            return this.targetFingerprint;
        }

        public long createdTick() {
            return this.createdTick;
        }

        public long lastRefreshTick() {
            return this.lastRefreshTick;
        }

        public long deadlineTick() {
            return this.deadlineTick;
        }

        public Object handle() {
            return this.handle;
        }

        public ProspectTerminal status() {
            return this.status;
        }

        public int columnCount() {
            return this.columns.size();
        }

        public long currentColumn() {
            return this.currentColumn;
        }

        public int sectionIndex() {
            ColumnCursor cursor = this.columns.get(this.currentColumn);
            return cursor == null ? 0 : cursor.sectionIndex;
        }

        public int cellIndex() {
            ColumnCursor cursor = this.columns.get(this.currentColumn);
            return cursor == null ? 0 : cursor.cellIndex;
        }

        public List<Long> admittedColumns() {
            return List.copyOf(this.columns.keySet());
        }
    }

    private static final class ColumnCursor {
        private final int sectionCount;
        private int sectionIndex;
        private int cellIndex;

        private ColumnCursor(int sectionCount) {
            this.sectionCount = sectionCount;
        }
    }

    private static List<Long> immutableSorted(Collection<Long> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        ArrayList<Long> sorted = new ArrayList<>(values);
        sorted.sort(PACKED_ORDER);
        return Collections.unmodifiableList(sorted);
    }
}
