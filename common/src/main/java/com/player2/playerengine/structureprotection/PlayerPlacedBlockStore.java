package com.player2.playerengine.structureprotection;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.automaton.api.BaritoneAPI;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRuntimeState;
import com.player2.playerengine.agentic.elliegps.EllieGPSStoreRegistry.FarmAuthority;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry;
import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Per-world, per-dimension store of positions where a <em>real</em> player placed a block.
 *
 * <p>This is the single source of truth consulted by
 * {@code CalculationContext.isProtected(...)} on the pathfinder's off-thread hot path: a block
 * position is "protected" iff it is present here or in a live root-owned hard lease. Only confirmed
 * real-player placements are ever persisted (the place-event hook owns that gate); bot/dispenser/
 * piston placements are never added to the soft store.
 *
 * <h3>Threading contract (S4 — copy-on-write per chunk bucket)</h3>
 * <ul>
 *   <li>{@link #add}, {@link #remove}, {@link #flushDirty()} eviction, and {@link #clear()} run on
 *       the <strong>server thread</strong>.</li>
 *   <li>{@link #contains} is the off-thread, lock-free, allocation-free read.</li>
 * </ul>
 * Each chunk's {@link LongOpenHashSet} is treated as <strong>immutable once published</strong>:
 * mutators build a fresh set from the old one and atomically swap it into the per-dimension
 * {@link ConcurrentHashMap}. A concurrent {@code contains} therefore always sees a fully-built set
 * and can never observe a half-mutated one or throw. There is <strong>no lock on the read path</strong>.
 *
 * <h3>Persistence</h3>
 * One JSON file per dimension under
 * {@code <worldRoot>/player2npc/persistentdata/playerplaced/<dimension-sanitized>/blocks.json},
 * written via atomic tmp-rename with corrupt-file quarantine, modelled on {@code EllieGPSStore}.
 * Writes are debounced (dirty flag flushed on a timer + a final flush on {@link #clear()}) so a
 * busy server placing many blocks never fsyncs per block.
 *
 * <h3>Cap + eviction (S5)</h3>
 * Bounded by {@code respectStructuresStoreMaxBlocks}; when an add would exceed the cap the
 * least-recently-added whole chunk bucket is evicted via an explicit per-dimension insertion-order
 * deque (a bare {@link ConcurrentHashMap} has no insertion order). Best-effort, recent builds favored.
 *
 * <h3>Egress</h3>
 * Internal only. Store contents, positions, and counts must never reach a Player2 prompt/RAG/
 * model-facing surface (DESIGN.md §3).
 *
 * <h3>Singleton</h3>
 * {@link #INSTANCE} is set by {@link #loadForServer(MinecraftServer)} at {@code SERVER_STARTING} and
 * cleared by {@link #clear()} at {@code SERVER_STOPPING}.
 */
public final class PlayerPlacedBlockStore {

    // -------------------------------------------------------------------------
    // Singleton holder
    // -------------------------------------------------------------------------

    /** The store for the currently loaded world. Null when no world is loaded. */
    private static volatile PlayerPlacedBlockStore INSTANCE;

    /** Returns the store for the currently loaded world, or {@code null} when no world is loaded. */
    public static PlayerPlacedBlockStore get() {
        return INSTANCE;
    }

    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

    private static final int SCHEMA_VERSION = 1;
    private static final String BLOCKS_FILE_NAME = "blocks.json";
    private static final Gson GSON = new GsonBuilder().create();

    /** Cap clamp bounds — mirror {@code respectStructuresStoreMaxBlocks} default/clamp in Settings (parity). */
    private static final int DEFAULT_MAX_BLOCKS = 200000;
    private static final int MIN_MAX_BLOCKS = 1000;
    private static final int MAX_MAX_BLOCKS = 2000000;

    /** Debounce interval for the background flush of dirty dimensions. */
    private static final long FLUSH_INTERVAL_SECONDS = 5L;

    /** Throttle window for the eviction warning so a sustained build does not spam the log. */
    private static final long EVICTION_WARN_INTERVAL_MS = 30000L;

    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------

    /** The world-root path this store was loaded for (for path builders). */
    private final Path worldRoot;

    /** dimensionId (e.g. {@code minecraft:overworld}) -> per-dimension chunk buckets. */
    private final ConcurrentHashMap<String, DimBuckets> byDimension = new ConcurrentHashMap<>();

    /**
     * Global insertion-ordered chunk keys for oldest-first eviction <em>across all dimensions</em> (S5).
     * Server-thread only. Holding this at the store level (not per-dimension) means a multi-dimension server
     * evicts the genuinely-oldest chunk, never just the oldest chunk of whichever dimension was last written.
     */
    private final ArrayDeque<ChunkRef> insertionOrder = new ArrayDeque<>();

    /** Total stored positions across all dimensions; O(1) {@link #size()} + cap checks. Server-thread mutation. */
    private final AtomicInteger totalBlocks = new AtomicInteger(0);

    /** Root-owned, nonpersistent structure leases. The published map is copy-on-write. */
    private volatile Map<String, HardLease> hardLeases = Map.of();
    private final Object hardLeaseLock = new Object();
    private final EllieGPSRuntimeState farmRuntime;
    private volatile boolean closed;
    private volatile Map<String, GrantedFarmPermit> farmPermits = Map.of();
    private final Object farmPermitLock = new Object();

    /** Serializes durable commits with the background writer; read predicates never take this lock. */
    private final Object persistenceLock = new Object();

    /** Bound for one frozen site/lease; prevents an accidental unbounded protection allocation. */
    public static final int MAX_HARD_LEASE_CELLS = 262_144;

    /** Background debounced flusher. Single daemon thread; null until {@link #loadForServer} runs. */
    private ScheduledExecutorService flusher;

    /** Last time an eviction warning was logged (server-thread only). */
    private long lastEvictionWarnMs = 0L;

    private PlayerPlacedBlockStore(Path worldRoot) {
        this(worldRoot, null);
    }

    private PlayerPlacedBlockStore(Path worldRoot, EllieGPSRuntimeState farmRuntime) {
        this.worldRoot = worldRoot;
        this.farmRuntime = farmRuntime; // Binding never disappears, even after clear/replacement.
    }

    /** Package-private factory for the framework-free persistence self-test. */
    static PlayerPlacedBlockStore forSelfTest(Path worldRoot) {
        return new PlayerPlacedBlockStore(Objects.requireNonNull(worldRoot, "worldRoot"));
    }

    /**
     * Per-dimension chunk buckets. The {@code chunks} map is read off-thread by {@link #contains}; the global
     * insertion order + total count live on the store (server-thread only).
     */
    private static final class DimBuckets {
        /** chunkKey ({@link ChunkPos#asLong}) -> immutable published set of packed BlockPos longs. */
        final ConcurrentHashMap<Long, LongOpenHashSet> chunks = new ConcurrentHashMap<>();
        /** Set on any mutation; cleared by the debounced flush. */
        volatile boolean dirty = false;
    }

    /** A (dimension, chunkKey) reference for the global insertion-order deque. Server-thread only. */
    private static final class ChunkRef {
        final String dimensionId;
        final long chunkKey;

        ChunkRef(String dimensionId, long chunkKey) {
            this.dimensionId = dimensionId;
            this.chunkKey = chunkKey;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ChunkRef other)) {
                return false;
            }
            return this.chunkKey == other.chunkKey && this.dimensionId.equals(other.dimensionId);
        }

        @Override
        public int hashCode() {
            return 31 * this.dimensionId.hashCode() + Long.hashCode(this.chunkKey);
        }
    }

    // -------------------------------------------------------------------------
    // Load / clear lifecycle
    // -------------------------------------------------------------------------

    /**
     * Loads the store for the given server's world and sets {@link #INSTANCE}. Called from
     * {@code SERVER_STARTING}; never throws — per-dimension failures quarantine + start that
     * dimension empty.
     */
    public static PlayerPlacedBlockStore loadForServer(MinecraftServer server) {
        Path worldRoot = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        PlayerPlacedBlockStore previous = INSTANCE;
        if (previous != null) previous.clear();
        PlayerPlacedBlockStore store = new PlayerPlacedBlockStore(worldRoot, EllieGPSRuntimeState.forServer(server));
        store.load();
        store.flusher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PlayerPlacedBlockStore-flush");
            t.setDaemon(true);
            return t;
        });
        store.flusher.scheduleWithFixedDelay(
                store::flushDirty, FLUSH_INTERVAL_SECONDS, FLUSH_INTERVAL_SECONDS, TimeUnit.SECONDS);
        INSTANCE = store;
        return store;
    }

    /**
     * Stops the flusher, writes any remaining dirty dimensions, and nulls the singleton. Called
     * from {@code SERVER_STOPPING}. Retained runtime-bound references permanently deny mutation.
     */
    public void clear() {
        closed = true; // Fence readers before clearing any authority/lease state.
        if (flusher != null) {
            flusher.shutdown();
            flusher = null;
        }
        flushDirty();
        byDimension.clear();
        insertionOrder.clear();
        totalBlocks.set(0);
        hardLeases = Map.of();
        farmPermits = Map.of();
        if (INSTANCE == this) INSTANCE = null;
        PlayerEngine.LOGGER.info("PlayerPlacedBlockStore: store cleared.");
    }

    // -------------------------------------------------------------------------
    // Public API (mutators server-thread; contains off-thread hot read)
    // -------------------------------------------------------------------------

    /**
     * Records a real-player placement (caller-gated). Enforces the cap with oldest-chunk eviction
     * and marks the dimension dirty for the debounced flush. No-op if already present.
     */
    public void add(String dimensionId, BlockPos pos) {
        addInternal(dimensionId, pos);
    }

    private boolean addInternal(String dimensionId, BlockPos pos) {
        DimBuckets b = byDimension.computeIfAbsent(dimensionId, k -> new DimBuckets());
        long chunkKey = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        long posKey = pos.asLong();
        LongOpenHashSet old = b.chunks.get(chunkKey);
        if (old != null && old.contains(posKey)) {
            return false; // already tracked
        }
        LongOpenHashSet copy = (old == null) ? new LongOpenHashSet() : new LongOpenHashSet(old);
        copy.add(posKey);
        b.chunks.put(chunkKey, copy); // atomic swap of an immutable, fully-built set
        if (old == null) {
            insertionOrder.addLast(new ChunkRef(dimensionId, chunkKey));
        }
        totalBlocks.incrementAndGet();
        b.dirty = true;
        enforceCap();
        return true;
    }

    /**
     * Purges a position (called from the break/removal hook so the store never accumulates stale
     * entries). Marks the dimension dirty when something was removed.
     *
     * @return true if the position was present and removed
     */
    public boolean remove(String dimensionId, BlockPos pos) {
        DimBuckets b = byDimension.get(dimensionId);
        if (b == null) {
            return false;
        }
        long chunkKey = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        long posKey = pos.asLong();
        LongOpenHashSet old = b.chunks.get(chunkKey);
        if (old == null || !old.contains(posKey)) {
            return false;
        }
        if (old.size() == 1) {
            b.chunks.remove(chunkKey);
            insertionOrder.remove(new ChunkRef(dimensionId, chunkKey)); // no duplicate chunk refs
        } else {
            LongOpenHashSet copy = new LongOpenHashSet(old);
            copy.remove(posKey);
            b.chunks.put(chunkKey, copy); // atomic swap
        }
        totalBlocks.decrementAndGet();
        b.dirty = true;
        return true;
    }

    /**
     * Off-thread, lock-free, allocation-free hot read used by {@code CalculationContext.isProtected}.
     * Reads only immutable published sets, so it can never observe a half-mutated set or throw.
     */
    public boolean contains(String dimensionId, BlockPos pos) {
        return protectionLevel(dimensionId, pos) != ProtectionLevel.NONE;
    }

    /**
     * Returns the strongest protection at a position. Hard leases are volatile root-owned state;
     * persisted player placement remains the soft layer. The read is lock-free and never allocates.
     */
    public ProtectionLevel protectionLevel(String dimensionId, BlockPos pos) {
        if (dimensionId == null || pos == null) return ProtectionLevel.NONE;
        if (this == INSTANCE || farmRuntime != null) {
            FarmAuthority authority = currentFarmAuthority();
            if (authority == null || !authority.ready() || authority.contains(dimensionId, pos)) {
                return ProtectionLevel.HARD;
            }
        }
        long packed = pos.asLong();
        for (HardLease lease : hardLeases.values()) {
            if (dimensionId.equals(lease.dimensionId()) && lease.protectedPacked().contains(packed)) {
                return ProtectionLevel.HARD;
            }
        }
        DimBuckets b = byDimension.get(dimensionId);
        if (b == null) {
            return ProtectionLevel.NONE;
        }
        LongOpenHashSet set = b.chunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return set != null && set.contains(packed) ? ProtectionLevel.SOFT : ProtectionLevel.NONE;
    }

    private FarmAuthority currentFarmAuthority() {
        return closed || farmRuntime == null ? null : farmRuntime.registry().farmAuthority();
    }

    public boolean farmProjectionReady() {
        FarmAuthority authority = currentFarmAuthority();
        return authority != null && authority.ready();
    }

    /** Read-only planning seam: never masks real player placement, other farms, or hard leases. */
    public boolean isFarmProjectionOnly(EllieGPSAccess access, String waypointId, String dimension,
                                        BlockPos source, Direction direction, BlockPos target) {
        FarmAuthority authority = currentFarmAuthority();
        if (authority == null || source == null || target == null || direction == null
                || !authority.allowsMutation(access, waypointId, dimension, target)) return false;
        WaypointRecord record = access.byId(waypointId);
        FarmWaypointData data = record == null ? null : record.farmData();
        if (data == null || !data.isSugarCaneTrench() || !source.equals(record.canonicalBlockPos())
                || !dimension.equals(record.dimension) || data.direction().orElse(null) != direction) return false;
        for (HardLease lease : hardLeases.values()) {
            if (dimension.equals(lease.dimensionId()) && lease.protectedPacked().contains(target.asLong())) return false;
        }
        DimBuckets buckets = byDimension.get(dimension);
        LongOpenHashSet placed = buckets == null ? null
                : buckets.chunks.get(ChunkPos.asLong(target.getX() >> 4, target.getZ() >> 4));
        return authority.ready() && (placed == null || !placed.contains(target.asLong()));
    }

    /** Deterministic authority fixture without installing a global singleton. */
    public static PlayerPlacedBlockStore forFarmAuthoritySelfTest(Path root, EllieGPSRuntimeState runtime) {
        return new PlayerPlacedBlockStore(root, Objects.requireNonNull(runtime));
    }

    /** Reversible singleton seam: existing world state is detached, never closed by a fixture. */
    public static AutoCloseable overrideForFarmAuthoritySelfTest(PlayerPlacedBlockStore replacement) {
        PlayerPlacedBlockStore previous = INSTANCE;
        INSTANCE = Objects.requireNonNull(replacement);
        return () -> {
            if (INSTANCE != null && INSTANCE != replacement)
                throw new IllegalStateException("protection test overrides must close in LIFO order");
            INSTANCE = previous;
        };
    }

    /** Alias used by world/path predicates. */
    public ProtectionLevel query(String dimensionId, BlockPos pos) {
        return protectionLevel(dimensionId, pos);
    }

    public boolean isHardProtected(String dimensionId, BlockPos pos) {
        return protectionLevel(dimensionId, pos) == ProtectionLevel.HARD;
    }

    /** True only for a declared mutation of the currently held operation lease. */
    public boolean allowsOwnedMutation(String operationId, String dimensionId, BlockPos pos) {
        if (operationId == null || dimensionId == null || pos == null) return false;
        FarmAuthority authority = currentFarmAuthority();
        if ((this == INSTANCE || farmRuntime != null) && (authority == null || !authority.ready())) return false;
        if (authority != null && authority.contains(dimensionId, pos)) {
            GrantedFarmPermit granted = farmPermits.get(operationId);
            return validGranted(granted, authority, dimensionId, pos);
        }
        HardLease lease = hardLeases.get(operationId);
        return lease != null && dimensionId.equals(lease.dimensionId())
                && lease.declaredPacked().contains(pos.asLong());
    }

    /** One exact, short-lived owned mutation of a registered cane structure. */
    public record FarmMutationPermit(
            String operationId,
            String waypointId,
            String dimensionId,
            BlockPos source,
            Direction direction,
            String kind,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            int receiptSequence,
            long authorityGeneration,
            long expiresAtEpochMs) {
        public FarmMutationPermit {
            if (operationId == null || operationId.isBlank() || waypointId == null
                    || dimensionId == null || kind == null || kind.isBlank()
                    || beforeFingerprint == null || beforeFingerprint.isBlank()
                    || afterFingerprint == null || afterFingerprint.isBlank()
                    || receiptSequence < 1 || authorityGeneration < 0
                    || expiresAtEpochMs <= System.currentTimeMillis()) {
                throw new IllegalArgumentException("invalid cane mutation permit");
            }
            source = Objects.requireNonNull(source, "source").immutable();
            direction = Objects.requireNonNull(direction, "direction");
            target = Objects.requireNonNull(target, "target").immutable();
            if (!direction.getAxis().isHorizontal()
                    || !waypointId.equals(WaypointRecord.idFor(dimensionId, source))
                    || !SugarCaneFarmGeometry.protectedColumns(source, direction).contains(target)) {
                throw new IllegalArgumentException("permit target or identity is outside cane farm");
            }
        }

        boolean validFor(String dimension, BlockPos position, long generation, long nowMs) {
            return dimensionId.equals(dimension) && target.equals(position)
                    && authorityGeneration == generation && nowMs <= expiresAtEpochMs;
        }
    }

    public boolean grantFarmMutationPermit(EllieGPSAccess access, UUID botId, FarmMutationPermit permit) {
        Objects.requireNonNull(permit, "permit");
        FarmAuthority authority = currentFarmAuthority();
        if (authority == null || !authority.allowsMutation(access, permit.waypointId(),
                permit.dimensionId(), permit.target())
                || access.mutationGeneration() != permit.authorityGeneration()) {
            return false;
        }
        WaypointRecord record = access.byId(permit.waypointId());
        FarmWaypointData data = record == null ? null : record.farmData();
        if (record == null || data == null || !data.isSugarCaneTrench()
                || !permit.dimensionId().equals(record.dimension)
                || !permit.source().equals(record.canonicalBlockPos())
                || data.direction().orElse(null) != permit.direction()) {
            return false;
        }
        boolean validTarget = switch (permit.kind()) {
            case "CLEAR_CHANNEL" -> SugarCaneFarmGeometry.waterCells(permit.source(), permit.direction()).contains(permit.target())
                    || SugarCaneFarmGeometry.verticalClearance(permit.source(), permit.direction()).contains(permit.target());
            case "PLACE_SOURCE" -> permit.source().equals(permit.target());
            case "PLANT_BASE" -> SugarCaneFarmGeometry.baseCells(permit.source(), permit.direction()).contains(permit.target());
            case "HARVEST_UPPER" -> SugarCaneFarmGeometry.baseCells(permit.source(), permit.direction()).stream()
                    .anyMatch(base -> base.above().equals(permit.target()) || base.above(2).equals(permit.target()));
            default -> false;
        };
        if (!validTarget || independentlyProtected(permit.operationId(), permit.dimensionId(), permit.target())) return false;
        var pending = com.player2.playerengine.agentic.elliegps.FarmWaypointService.readCaneIntent(record);
        // Construction and planting always require the exact durable issued receipt owner.
        // Upper-only harvest is the sole no-intent case and admits only cane -> air fingerprints.
        if (pending.intent() == null && !"HARVEST_UPPER".equals(permit.kind())) return false;
        if ("HARVEST_UPPER".equals(permit.kind()) && !validUpperHarvestFingerprints(permit)) return false;
        if (botId == null || pending.status()
                == com.player2.playerengine.agentic.elliegps.FarmWaypointService.CaneIntentStatus.MALFORMED) return false;
        if (pending.intent() != null) {
            var intent = pending.intent();
            if (!intent.inputIssued() || !intent.botId().equals(botId.toString())
                    || !intent.operationId().equals(permit.operationId())
                    || intent.sequence() != permit.receiptSequence() || !intent.kind().equals(permit.kind())
                    || !intent.target().equals(permit.target())
                    || !intent.beforeDigest().equals(com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(permit.beforeFingerprint()))
                    || !intent.afterDigest().equals(com.player2.playerengine.agentic.resume.SugarCaneSetupRecoveryAdapter.digest(permit.afterFingerprint()))) return false;
        }
        synchronized (farmPermitLock) {
            GrantedFarmPermit existing = farmPermits.get(permit.operationId());
            if (existing != null && existing.authority() == authority) {
                return false;
            }
            Map<String, GrantedFarmPermit> next = new HashMap<>(farmPermits);
            next.values().removeIf(granted -> granted.authority() != authority);
            if (!authority.ready()) return false;
            next.put(permit.operationId(), new GrantedFarmPermit(access, authority, permit));
            farmPermits = Map.copyOf(next);
        }
        return true;
    }

    private static boolean validUpperHarvestFingerprints(FarmMutationPermit permit) {
        if (!com.player2.playerengine.tasks.farming.FarmSiteWorldView.stateFingerprint(
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()).equals(permit.afterFingerprint())) return false;
        return com.player2.playerengine.tasks.farming.FarmSiteWorldView.caneActionFingerprint(
                net.minecraft.world.level.block.Blocks.SUGAR_CANE.defaultBlockState()).equals(permit.beforeFingerprint());
    }

    public boolean allowsFarmMutation(
            String operationId, String dimensionId, BlockPos target,
            String beforeFingerprint, int receiptSequence, String kind) {
        GrantedFarmPermit granted = farmPermits.get(operationId);
        FarmAuthority authority = currentFarmAuthority();
        if (!validGranted(granted, authority, dimensionId, target)) return false;
        FarmMutationPermit permit = granted.permit();
        return permit.beforeFingerprint().equals(beforeFingerprint)
                && permit.receiptSequence() == receiptSequence
                && permit.kind().equals(kind);
    }

    private boolean validGranted(GrantedFarmPermit granted, FarmAuthority authority, String dimension, BlockPos target) {
        try {
            return granted != null && authority != null && granted.authority() == authority && authority.ready()
                    && authority.matches(granted.access())
                    && !independentlyProtected(granted.permit().operationId(), dimension, target)
                    && granted.permit().validFor(dimension, target, granted.access().mutationGeneration(),
                    System.currentTimeMillis());
        } catch (RuntimeException lifecycleEnded) { return false; }
    }

    private boolean independentlyProtected(String operation, String dimension, BlockPos target) {
        for (HardLease lease : hardLeases.values()) {
            if (!operation.equals(lease.operationId()) && dimension.equals(lease.dimensionId())
                    && lease.protectedPacked().contains(target.asLong())) return true;
        }
        DimBuckets buckets = byDimension.get(dimension);
        LongOpenHashSet placed = buckets == null ? null
                : buckets.chunks.get(ChunkPos.asLong(target.getX() >> 4, target.getZ() >> 4));
        return placed != null && placed.contains(target.asLong());
    }

    public boolean revokeFarmMutationPermit(String operationId) {
        if (operationId == null) return false;
        synchronized (farmPermitLock) {
            if (!farmPermits.containsKey(operationId)) return false;
            Map<String, GrantedFarmPermit> next = new HashMap<>(farmPermits);
            next.remove(operationId);
            farmPermits = Map.copyOf(next);
            return true;
        }
    }

    public boolean allowsOwnedMutation(UUID operationId, String dimensionId, BlockPos pos) {
        return operationId != null && allowsOwnedMutation(operationId.toString(), dimensionId, pos);
    }

    private record GrantedFarmPermit(
            EllieGPSAccess access, FarmAuthority authority, FarmMutationPermit permit) {}

    /** Acquires a non-overlapping root hard lease for one structure operation. */
    public LeaseResult acquireHardLease(
            String operationId,
            String dimensionId,
            Iterable<BlockPos> protectedCells,
            Iterable<BlockPos> declaredMutations) {
        try {
            return acquireHardLease(new HardLease(
                    operationId, dimensionId, toPositionSet(protectedCells),
                    toPositionSet(declaredMutations)));
        } catch (RuntimeException invalid) {
            return new LeaseResult(LeaseStatus.INVALID, null, "lease_invalid");
        }
    }

    public LeaseResult acquireHardLease(
            UUID operationId,
            String dimensionId,
            Iterable<BlockPos> protectedCells,
            Iterable<BlockPos> declaredMutations) {
        return operationId == null
                ? new LeaseResult(LeaseStatus.INVALID, null, "lease_invalid")
                : acquireHardLease(operationId.toString(), dimensionId, protectedCells, declaredMutations);
    }

    /** Acquires an already-normalized lease; overlapping leases are rejected atomically. */
    public LeaseResult acquireHardLease(HardLease requested) {
        Objects.requireNonNull(requested, "requested");
        synchronized (hardLeaseLock) {
            HardLease existing = hardLeases.get(requested.operationId());
            if (existing != null) {
                return existing.equals(requested)
                        ? new LeaseResult(LeaseStatus.ALREADY_HELD, existing, "lease_already_held")
                        : new LeaseResult(LeaseStatus.INVALID, existing, "lease_identity_changed");
            }
            for (HardLease other : hardLeases.values()) {
                if (overlaps(requested, other)) {
                    return new LeaseResult(LeaseStatus.OVERLAP, null, "lease_overlap");
                }
            }
            Map<String, HardLease> next = new HashMap<>(hardLeases);
            next.put(requested.operationId(), requested);
            hardLeases = Map.copyOf(next);
            return new LeaseResult(LeaseStatus.ACQUIRED, requested, "lease_acquired");
        }
    }

    /** Reacquires the exact operation/site lease after a transient scheduler interruption. */
    public boolean reacquireHardLease(HardLease requested) {
        LeaseResult result = acquireHardLease(requested);
        return result.status() == LeaseStatus.ACQUIRED || result.status() == LeaseStatus.ALREADY_HELD;
    }

    public boolean reacquireHardLease(
            UUID operationId,
            String dimensionId,
            Iterable<BlockPos> protectedCells,
            Iterable<BlockPos> declaredMutations) {
        return acquireHardLease(operationId, dimensionId, protectedCells, declaredMutations).acquired();
    }

    /** Releases only the operation's lease; soft player-placement protection is unaffected. */
    public boolean releaseHardLease(String operationId) {
        if (operationId == null) return false;
        synchronized (hardLeaseLock) {
            if (!hardLeases.containsKey(operationId)) return false;
            Map<String, HardLease> next = new HashMap<>(hardLeases);
            next.remove(operationId);
            hardLeases = Map.copyOf(next);
            return true;
        }
    }

    public boolean releaseHardLease(UUID operationId) {
        return operationId != null && releaseHardLease(operationId.toString());
    }

    public HardLease hardLease(String operationId) {
        return operationId == null ? null : hardLeases.get(operationId);
    }

    public HardLease hardLease(UUID operationId) {
        return operationId == null ? null : hardLease(operationId.toString());
    }

    /**
     * Commits only final cells to the persisted soft layer. Scaffold and temporary storage are
     * explicitly excluded by the three-collection overload.
     */
    public void addFinalizedBuild(String dimensionId, Iterable<BlockPos> finalCells) {
        for (BlockPos cell : requirePositions(finalCells)) add(dimensionId, cell);
    }

    public void addFinalizedBuild(
            String dimensionId,
            Iterable<BlockPos> finalCells,
            Iterable<BlockPos> scaffoldCells,
            Iterable<BlockPos> temporaryStorageCells) {
        Set<BlockPos> excluded = new HashSet<>();
        excluded.addAll(requirePositions(scaffoldCells));
        excluded.addAll(requirePositions(temporaryStorageCells));
        for (BlockPos cell : requirePositions(finalCells)) {
            if (!excluded.contains(cell)) add(dimensionId, cell);
        }
    }

    /**
     * Commits final structure cells to the soft protection layer and does not return until the
     * affected dimension has been written through a forced temporary file and atomic rename.
     *
     * <p>The input collections are normalized and bounded before any store mutation. Only
     * {@code finalCells - (scaffoldCells union temporaryStorageCells)} is added; set semantics make
     * retries idempotent. If persistence fails after the in-memory copy-on-write update, the cells
     * remain visible and the dimension remains dirty so a retry can truthfully complete the commit;
     * a {@link DurableFinalizedBuildCommitException} is thrown and no success is reported.
     *
     * <p>This is a synchronous server-thread seam. It is serialized with the debounced flusher, and
     * the durable fence is the return/throw boundary. A retry with no new cells still retries a dirty
     * dimension; a clean idempotent call performs no unnecessary write.
     */
    public void commitFinalizedBuildDurably(
            String dimensionId,
            Iterable<BlockPos> finalCells,
            Iterable<BlockPos> scaffoldCells,
            Iterable<BlockPos> temporaryStorageCells) {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Set<BlockPos> finalPositions = requirePositions(finalCells);
        Set<BlockPos> excluded = new HashSet<>();
        excluded.addAll(requirePositions(scaffoldCells));
        excluded.addAll(requirePositions(temporaryStorageCells));
        Set<BlockPos> eligible = new HashSet<>(finalPositions);
        eligible.removeAll(excluded);

        synchronized (persistenceLock) {
            DimBuckets b = byDimension.get(dimensionId);
            if (eligible.isEmpty()) {
                if (b == null || !b.dirty) return;
            } else if (b == null) {
                b = byDimension.computeIfAbsent(dimensionId, ignored -> new DimBuckets());
            }
            for (BlockPos cell : eligible) addInternal(dimensionId, cell);

            // addInternal marks the bucket dirty only when it changes memory. A previous failed
            // durable commit also leaves it dirty, even when this retry is set-idempotent.
            if (!b.dirty) return;
            try {
                persistDimension(dimensionId, b, true);
                b.dirty = false;
            } catch (Exception failure) {
                b.dirty = true;
                throw new DurableFinalizedBuildCommitException(failure);
            }
        }
    }

    /** Total tracked positions across all dimensions (diagnostic / cap checks). O(1). */
    public int size() {
        return totalBlocks.get();
    }

    private static Set<BlockPos> toPositionSet(Iterable<BlockPos> values) {
        return new HashSet<>(requirePositions(values));
    }

    private static Set<BlockPos> requirePositions(Iterable<BlockPos> values) {
        Objects.requireNonNull(values, "positions");
        Set<BlockPos> result = new HashSet<>();
        int visited = 0;
        for (BlockPos position : values) {
            if (position == null) throw new IllegalArgumentException("position is null");
            if (visited++ >= MAX_HARD_LEASE_CELLS) {
                throw new IllegalArgumentException("position set exceeds lease bound");
            }
            result.add(position.immutable());
        }
        return Set.copyOf(result);
    }

    private static boolean overlaps(HardLease left, HardLease right) {
        if (!left.dimensionId().equals(right.dimensionId())) return false;
        Set<Long> leftPacked = left.protectedPacked();
        Set<Long> rightPacked = right.protectedPacked();
        Set<Long> smaller = leftPacked.size() <= rightPacked.size() ? leftPacked : rightPacked;
        Set<Long> larger = leftPacked.size() <= rightPacked.size() ? rightPacked : leftPacked;
        for (Long position : smaller) {
            if (larger.contains(position)) return true;
        }
        return false;
    }

    public enum ProtectionLevel { NONE, SOFT, HARD }

    public enum LeaseStatus { ACQUIRED, ALREADY_HELD, OVERLAP, INVALID }

    public record LeaseResult(LeaseStatus status, HardLease lease, String reasonToken) {
        public LeaseResult {
            status = Objects.requireNonNull(status, "status");
            reasonToken = Objects.requireNonNull(reasonToken, "reasonToken");
        }

        public boolean acquired() {
            return status == LeaseStatus.ACQUIRED || status == LeaseStatus.ALREADY_HELD;
        }
    }

    /** Immutable, single-dimension hard lease snapshot. It is deliberately never persisted. */
    public static final class HardLease {
        private final String operationId;
        private final String dimensionId;
        private final Set<BlockPos> protectedCells;
        private final Set<BlockPos> declaredMutations;
        private final Set<Long> protectedPacked;
        private final Set<Long> declaredPacked;

        public HardLease(
                String operationId,
                String dimensionId,
                Set<BlockPos> protectedCells,
                Set<BlockPos> declaredMutations) {
            this.operationId = checkedOperation(operationId);
            this.dimensionId = checkedDimension(dimensionId);
            this.protectedCells = immutablePositions(protectedCells, "protectedCells");
            this.declaredMutations = immutablePositions(declaredMutations, "declaredMutations");
            if (this.protectedCells.isEmpty()) throw new IllegalArgumentException("hard lease is empty");
            if (!this.protectedCells.containsAll(this.declaredMutations)) {
                throw new IllegalArgumentException("declared mutation is outside hard lease");
            }
            if (this.protectedCells.size() > MAX_HARD_LEASE_CELLS) {
                throw new IllegalArgumentException("hard lease exceeds cell bound");
            }
            this.protectedPacked = packed(this.protectedCells);
            this.declaredPacked = packed(this.declaredMutations);
        }

        public String operationId() { return operationId; }
        public String dimensionId() { return dimensionId; }
        public Set<BlockPos> protectedCells() { return protectedCells; }
        public Set<BlockPos> declaredMutations() { return declaredMutations; }
        private Set<Long> protectedPacked() { return protectedPacked; }
        private Set<Long> declaredPacked() { return declaredPacked; }

        private static Set<Long> packed(Set<BlockPos> positions) {
            Set<Long> result = new HashSet<>(positions.size());
            for (BlockPos position : positions) result.add(position.asLong());
            return Set.copyOf(result);
        }

        private static Set<BlockPos> immutablePositions(Set<BlockPos> values, String field) {
            Objects.requireNonNull(values, field);
            Set<BlockPos> copy = new HashSet<>();
            int visited = 0;
            for (BlockPos position : values) {
                if (position == null) throw new IllegalArgumentException(field + " contains null");
                if (visited++ >= MAX_HARD_LEASE_CELLS) {
                    throw new IllegalArgumentException(field + " exceeds lease bound");
                }
                copy.add(position.immutable());
            }
            return Set.copyOf(copy);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof HardLease lease)) return false;
            return operationId.equals(lease.operationId)
                    && dimensionId.equals(lease.dimensionId)
                    && protectedCells.equals(lease.protectedCells)
                    && declaredMutations.equals(lease.declaredMutations);
        }

        @Override
        public int hashCode() {
            return Objects.hash(operationId, dimensionId, protectedCells, declaredMutations);
        }

        private static String checkedOperation(String value) {
            if (value == null || value.isBlank() || value.length() > 128) {
                throw new IllegalArgumentException("operation id is invalid");
            }
            return value;
        }

        private static String checkedDimension(String value) {
            if (value == null || value.isBlank() || value.length() > 128) {
                throw new IllegalArgumentException("dimension id is invalid");
            }
            return value;
        }
    }

    // -------------------------------------------------------------------------
    // Internal: cap + eviction (S5)
    // -------------------------------------------------------------------------

    /** Reads {@code respectStructuresStoreMaxBlocks} from global settings, clamped to safe bounds. */
    private static int maxBlocks() {
        try {
            int v = BaritoneAPI.getGlobalSettings().respectStructuresStoreMaxBlocks.get();
            if (v < MIN_MAX_BLOCKS) return MIN_MAX_BLOCKS;
            if (v > MAX_MAX_BLOCKS) return MAX_MAX_BLOCKS;
            return v;
        } catch (Throwable t) {
            return DEFAULT_MAX_BLOCKS;
        }
    }

    /**
     * Evicts the globally least-recently-added whole chunk buckets (oldest first, across <em>all</em>
     * dimensions) until the total store size is back under the cap. Logs a single throttled warning when
     * eviction occurs. Server-thread only.
     */
    private void enforceCap() {
        int cap = maxBlocks();
        boolean evicted = false;
        while (totalBlocks.get() > cap && !insertionOrder.isEmpty()) {
            ChunkRef oldest = insertionOrder.pollFirst();
            if (oldest == null) {
                break;
            }
            DimBuckets db = byDimension.get(oldest.dimensionId);
            if (db == null) {
                continue; // dimension already gone; ref is stale, drop it
            }
            LongOpenHashSet removed = db.chunks.remove(oldest.chunkKey);
            if (removed != null) {
                totalBlocks.addAndGet(-removed.size());
                db.dirty = true;
                evicted = true;
            }
        }
        if (evicted) {
            long now = System.currentTimeMillis();
            if (now - lastEvictionWarnMs > EVICTION_WARN_INTERVAL_MS) {
                lastEvictionWarnMs = now;
                PlayerEngine.LOGGER.warn(
                        "PlayerPlacedBlockStore: cap {} reached — evicting oldest chunk(s); recent builds favored.",
                        cap);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal: load and persist
    // -------------------------------------------------------------------------

    /** Scans the playerplaced root for per-dimension files and loads each (quarantine-on-corrupt). */
    private void load() {
        Path root = Player2NpcPersistencePaths.playerPlacedRoot(worldRoot);
        if (!Files.isDirectory(root)) {
            PlayerEngine.LOGGER.info("PlayerPlacedBlockStore: no playerplaced data found — starting empty.");
            return;
        }
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path file = dir.resolve(BLOCKS_FILE_NAME);
                if (Files.exists(file)) {
                    loadDimensionFile(file);
                }
            });
        } catch (IOException e) {
            PlayerEngine.LOGGER.warn("PlayerPlacedBlockStore: could not scan playerplaced root: {}", e.getMessage());
        }
        PlayerEngine.LOGGER.info(
                "PlayerPlacedBlockStore: loaded {} position(s) across {} dimension(s).",
                size(), byDimension.size());
    }

    private void loadDimensionFile(Path file) {
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            if (root == null) {
                quarantine(file, "root is null");
                return;
            }
            int version = root.has("schemaVersion") ? root.get("schemaVersion").getAsInt() : 0;
            if (version != SCHEMA_VERSION) {
                quarantine(file, "schemaVersion " + version + " != supported " + SCHEMA_VERSION);
                return;
            }
            if (!root.has("dimension") || !root.has("chunks") || !root.get("chunks").isJsonArray()) {
                quarantine(file, "missing dimension or chunks array");
                return;
            }
            String dimensionId = root.get("dimension").getAsString();
            DimBuckets b = byDimension.computeIfAbsent(dimensionId, k -> new DimBuckets());
            for (JsonElement chunkElem : root.get("chunks").getAsJsonArray()) {
                JsonObject chunkObj = chunkElem.getAsJsonObject();
                long chunkKey = chunkObj.get("c").getAsLong();
                JsonArray positions = chunkObj.get("p").getAsJsonArray();
                LongOpenHashSet set = new LongOpenHashSet(positions.size());
                for (JsonElement p : positions) {
                    set.add(p.getAsLong());
                }
                if (set.isEmpty()) {
                    continue;
                }
                b.chunks.put(chunkKey, set);
                insertionOrder.addLast(new ChunkRef(dimensionId, chunkKey));
                totalBlocks.addAndGet(set.size());
            }
        } catch (Exception e) {
            quarantine(file, e.getMessage());
        }
    }

    /** Renames a corrupt/unsupported file to {@code blocks.json.corrupt-<epoch>} and skips it (no crash). */
    private void quarantine(Path file, String reason) {
        String quarantineName = BLOCKS_FILE_NAME + ".corrupt-" + System.currentTimeMillis();
        try {
            Files.move(file, file.resolveSibling(quarantineName), StandardCopyOption.REPLACE_EXISTING);
            PlayerEngine.LOGGER.warn(
                    "PlayerPlacedBlockStore: quarantined corrupt {} as {} (reason: {}); skipping.",
                    file.getFileName(), quarantineName, reason);
        } catch (IOException ex) {
            PlayerEngine.LOGGER.warn(
                    "PlayerPlacedBlockStore: could not quarantine {} (reason: {}; rename error: {}); skipping.",
                    file.getFileName(), reason, ex.getMessage());
        }
    }

    /** Writes every dirty dimension to disk via atomic tmp-rename. Server-thread + flusher-thread safe. */
    private void flushDirty() {
        synchronized (persistenceLock) {
            for (var entry : byDimension.entrySet()) {
                DimBuckets b = entry.getValue();
                if (!b.dirty) {
                    continue;
                }
                b.dirty = false; // clear before writing; a concurrent mutation re-sets it for the next pass
                try {
                    persistDimension(entry.getKey(), b, false);
                } catch (Exception e) {
                    b.dirty = true; // retry next flush
                    PlayerEngine.LOGGER.warn(
                            "PlayerPlacedBlockStore: failed to persist a dimension file: {}", e.getMessage());
                }
            }
        }
    }

    private void persistDimension(String dimensionId, DimBuckets b, boolean durable) throws IOException {
        Path file = Player2NpcPersistencePaths.playerPlacedFile(worldRoot, dimensionId);
        Files.createDirectories(file.getParent());
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("dimension", dimensionId);
        JsonArray chunks = new JsonArray();
        // Iterate the ConcurrentHashMap of immutable published sets (weakly consistent, safe off-thread).
        for (var chunkEntry : b.chunks.entrySet()) {
            LongOpenHashSet set = chunkEntry.getValue();
            if (set == null || set.isEmpty()) {
                continue;
            }
            JsonObject chunkObj = new JsonObject();
            chunkObj.addProperty("c", chunkEntry.getKey());
            JsonArray positions = new JsonArray();
            for (long p : set.toLongArray()) {
                positions.add(p);
            }
            chunkObj.add("p", positions);
            chunks.add(chunkObj);
        }
        root.add("chunks", chunks);
        String json = GSON.toJson(root);
        Path tmp = file.resolveSibling(BLOCKS_FILE_NAME + ".tmp");
        if (!durable) {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
        } else {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(
                    tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }
        atomicReplace(tmp, file);
        if (durable) {
            // Re-open the committed target so the durable fence also covers the post-rename file.
            try (FileChannel channel = FileChannel.open(
                    file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        }
    }

    /** Bounded exception used by the placement owner to keep COMMIT_PENDING truthful. */
    public static final class DurableFinalizedBuildCommitException extends IllegalStateException {
        public DurableFinalizedBuildCommitException(Throwable cause) {
            super("finalized build protection persistence failed", cause);
        }
    }

    private static void atomicReplace(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
