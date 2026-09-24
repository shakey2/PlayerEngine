package com.player2.playerengine.agentic.elliegps;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.retrieval.RetrievalHit;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Per-world authoritative EllieGPS waypoint store.
 *
 * <p>All mutations are synchronous server-thread operations. A complete candidate JSON document is
 * atomically promoted before candidate memory becomes visible. The derived index is synchronized
 * afterwards and may fail independently, producing a committed degradation rather than a false JSON
 * failure. Query methods return defensive record copies; authoritative records never escape.
 */
public final class EllieGPSStore {

    /** Exact compare-and-delete outcome; EXPECTED_CONFLICT is never collapsed into NOT_FOUND. */
    public record ExpectedDeleteResult(
            ExpectedDeleteStatus status,
            WaypointRecord previous,
            long generation
    ) {
        public ExpectedDeleteResult {
            status = Objects.requireNonNull(status, "expected delete status");
            previous = previous == null ? null : previous.copy();
        }
    }

    public enum ExpectedDeleteStatus {
        DELETED,
        /** JSON/memory deletion is durable, but rebuilding the search index failed. */
        DELETED_INDEX_DEGRADED,
        ALREADY_DELETED,
        ALREADY_DELETED_INDEX_DEGRADED,
        NOT_FOUND,
        EXPECTED_CONFLICT,
        FAILED_JSON_COMMIT
    }

    /** Bounded durable idempotency receipt for one exact proposal-bound deletion. */
    public record ExpectedDeleteReceipt(
            UUID proposalId,
            String waypointId,
            long expectedGeneration,
            String expectedRecordDigest,
            long committedGeneration,
            boolean indexDegraded
    ) {
        public ExpectedDeleteReceipt {
            proposalId = Objects.requireNonNull(proposalId, "delete receipt proposalId");
            if (waypointId == null || waypointId.isBlank() || waypointId.length() > 256) {
                throw new IllegalArgumentException("delete receipt waypointId is invalid");
            }
            if (expectedGeneration < 0L || committedGeneration < 0L) {
                throw new IllegalArgumentException("delete receipt generation is invalid");
            }
            if (expectedRecordDigest == null
                    || !expectedRecordDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("delete receipt record digest is invalid");
            }
        }
    }

    private static volatile EllieGPSStore INSTANCE;

    private static final int SUPPORTED_SCHEMA_VERSION = WaypointRecord.WAYPOINT_SCHEMA_VERSION;
    private static final String WAYPOINTS_FILE_NAME = "waypoints.json";
    private static final String EXPECTED_DELETE_RECEIPTS_FIELD = "expectedDeleteReceipts";
    private static final int MAX_EXPECTED_DELETE_RECEIPTS = 1024;
    static final int MAX_UNTRUSTED_FARM_ENTRIES = 1024;
    static final int MAX_SOURCE_JSON_BYTES = 16 * 1024 * 1024;
    static final int MAX_UNTRUSTED_FARM_CHARS = 2_000_000;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final WaypointPersistenceBackend PRODUCTION_PERSISTENCE_BACKEND =
            EllieGPSStore::persistAtomically;

    private final EllieGPSStorageLocation location;
    private final Path worldRoot;
    private final WaypointPersistenceBackend persistenceBackend;
    private final WaypointIndexBackend indexBackend;

    /** Server-thread-owned authoritative map. Its mutable records never leave this class. */
    private Map<String, WaypointRecord> records = new LinkedHashMap<>();
    /** Raw farm-like entries with no trustworthy envelope; never exposed as usable waypoints. */
    private volatile List<JsonElement> untrustedFarmEntries = List.of();
    private volatile boolean untrustedFarmOverflow;
    private volatile boolean sourceUnavailable;
    private volatile com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot farmProjection =
            com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot.unavailable();
    private volatile Runnable farmPublicationListener = () -> {};
    private Map<UUID, ExpectedDeleteReceipt> expectedDeleteReceipts = new LinkedHashMap<>();

    /** Immutable private snapshot; accessors deep-copy its elements before returning. */
    private volatile List<WaypointRecord> publishedSnapshot = List.of();
    /** Constant-time type/position membership, including records loaded under legacy IDs. */
    private volatile java.util.Set<PositionTypeKey> positionTypeIndex = java.util.Set.of();
    /** O(1) invalidation token for hot immutable-snapshot consumers. */
    private volatile long mutationGeneration;

    private volatile boolean startedFromQuarantine;
    private JsonObject rootExtras;

    private EllieGPSStore(Path worldRoot) {
        this(
                Player2NpcPersistencePaths.ellieGpsStorageLocation(
                        worldRoot, EllieGPSStorageScope.global()),
                PRODUCTION_PERSISTENCE_BACKEND,
                EllieGPSWaypointIndex.legacyProductionBackend());
    }

    /** Constructor used by the routing registry; the location owns all path decisions. */
    EllieGPSStore(EllieGPSStorageLocation location) {
        this(location, PRODUCTION_PERSISTENCE_BACKEND, EllieGPSWaypointIndex.productionBackend());
    }

    /** Package-private injection constructor used by deterministic store tests. */
    EllieGPSStore(
            Path worldRoot,
            WaypointPersistenceBackend persistenceBackend,
            WaypointIndexBackend indexBackend) {
        this(
                Player2NpcPersistencePaths.ellieGpsStorageLocation(
                        worldRoot, EllieGPSStorageScope.global()),
                persistenceBackend,
                indexBackend);
    }

    /** Package-private injection constructor for a typed route and deterministic tests. */
    EllieGPSStore(
            EllieGPSStorageLocation location,
            WaypointPersistenceBackend persistenceBackend,
            WaypointIndexBackend indexBackend) {
        this.location = Objects.requireNonNull(location, "location");
        this.worldRoot = location.worldRoot();
        this.persistenceBackend = Objects.requireNonNull(persistenceBackend, "persistenceBackend");
        this.indexBackend = Objects.requireNonNull(indexBackend, "indexBackend");
    }

    /** Returns the active world store, or {@code null} outside a loaded world. */
    public static EllieGPSStore get() {
        return INSTANCE;
    }

    /** Existing lifecycle API: load the current world's authoritative JSON store. */
    public static EllieGPSStore loadForServer(MinecraftServer server) {
        Path worldRoot = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        EllieGPSStore store = new EllieGPSStore(worldRoot);
        store.load();
        INSTANCE = store;
        return store;
    }

    /** Loads a store for a typed location using its dedicated index backend. */
    static EllieGPSStore load(EllieGPSStorageLocation location) {
        EllieGPSStore store = new EllieGPSStore(location);
        store.load();
        return store;
    }

    /**
     * Builds a store from a migration-validated JSON tree without reopening/quarantining the source
     * file.  The caller owns the validated tree and remains responsible for source preservation.
     */
    static EllieGPSStore fromValidatedDocument(
            EllieGPSStorageLocation location,
            JsonObject validatedRoot) {
        EllieGPSStore store = new EllieGPSStore(location);
        store.installValidatedRoot(validatedRoot);
        return store;
    }

    /**
     * Creates the eager global handle from a migration-retained raw document without reopening the
     * source path.  Invalid-source startup uses a canonical empty document but gates the global route
     * unavailable in the runtime, so this method never invokes the quarantine-capable loader.
     */
    public static EllieGPSStore fromMigrationDocument(
            Path worldRoot,
            EllieGPSMigrationDocument document) {
        Objects.requireNonNull(worldRoot, "worldRoot");
        Objects.requireNonNull(document, "document");
        EllieGPSStorageLocation location = Player2NpcPersistencePaths.ellieGpsStorageLocation(
                worldRoot, EllieGPSStorageScope.global());
        return fromValidatedDocument(location, document.root());
    }

    static WaypointPersistenceBackend productionPersistenceBackend() {
        return PRODUCTION_PERSISTENCE_BACKEND;
    }

    /** Package-private singleton seam for deterministic FarmWaypointService tests. */
    static AutoCloseable overrideForTest(EllieGPSStore replacement) {
        // Null explicitly exercises production registry startup without the legacy singleton.
        EllieGPSStore previous = INSTANCE;
        INSTANCE = replacement;
        return () -> {
            if (INSTANCE != replacement) {
                throw new IllegalStateException("EllieGPSStore test overrides must close in LIFO order");
            }
            INSTANCE = previous;
        };
    }

    /** Existing lifecycle API: clear memory and detach this active singleton. */
    public synchronized void clear() {
        markFarmProjectionUnavailable();
        records = new LinkedHashMap<>();
        publishedSnapshot = List.of();
        positionTypeIndex = java.util.Set.of();
        mutationGeneration++;
        if (INSTANCE == this) {
            INSTANCE = null;
        }
        PlayerEngine.LOGGER.info("EllieGPS: store cleared.");
    }

    /** Exact generation/identity CAS; durable intent updates use the ordinary commit/publication fence. */
    public synchronized WaypointMutationResult updateCaneExpected(
            long expectedGeneration, WaypointRecord expected, WaypointRecord replacement) {
        WaypointRecord current = expected == null ? null : records.get(expected.id);
        FarmWaypointData before = current == null ? null : current.farmData();
        FarmWaypointData after = replacement == null ? null : replacement.farmData();
        if (hasUntrustedFarmQuarantine() || expectedGeneration != mutationGeneration
                || current == null || !current.semanticallyEquals(expected)
                || before == null || after == null || !before.isSugarCaneTrench() || !after.isSugarCaneTrench()
                || !Objects.equals(current.id, replacement.id)
                || !Objects.equals(current.dimension, replacement.dimension)
                || !Objects.equals(current.canonicalBlockPos(), replacement.canonicalBlockPos())
                || !before.direction().equals(after.direction())) {
            return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, current, current);
        }
        return upsert(replacement);
    }

    /** Checked insert/refresh at the candidate stable ID. */
    public synchronized WaypointMutationResult upsert(WaypointRecord candidate) {
        if (sourceUnavailable) return result(WaypointMutationStatus.FAILED_STORE_UNAVAILABLE, null, null);
        WaypointRecord safeCandidate = validatedCopy(candidate);
        WaypointRecord previous = records.get(safeCandidate.id);
        if (previous == null && isStructureType(safeCandidate.type)
                && (!WaypointTypes.IN_PROGRESS_BUILD.equals(safeCandidate.type)
                || safeCandidate.structureData().operationMode() != StructureWaypointData.OperationMode.NEW_BUILD
                || safeCandidate.structureData().activity() != StructureWaypointData.Activity.ACTIVE)) {
            return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, null, null);
        }
        if (previous != null && !Objects.equals(previous.type, safeCandidate.type)) {
            return result(WaypointMutationStatus.REJECTED_TYPE_CONFLICT, previous, previous);
        }
        if (previous != null && isStructureType(previous.type)) {
            return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, previous, previous);
        }
        if (previous != null && previous.semanticallyEquals(safeCandidate)) {
            WaypointIndexUpdateStatus index = ensureIndexSynchronized();
            return result(
                    index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                            ? WaypointMutationStatus.NO_CHANGE
                            : WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED,
                    previous,
                    previous);
        }

        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.put(safeCandidate.id, safeCandidate);
        if (!commitAndPublish(next)) {
            return result(
                    WaypointMutationStatus.FAILED_JSON_COMMIT,
                    previous,
                    previous);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        WaypointRecord current = records.get(safeCandidate.id);
        WaypointMutationStatus status = index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                ? WaypointMutationStatus.COMMITTED
                : WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        PlayerEngine.LOGGER.info("EllieGPS: upserted waypoint id={} status={}", safeCandidate.id, status);
        return result(status, previous, current);
    }

    /**
     * Same-type structure progress compare-and-set.  The JSON record is committed before the
     * derived index is touched; an index failure therefore returns a committed degradation while
     * retaining the new authoritative payload.
     */
    synchronized WaypointMutationResult updateStructureProgress(
            String id,
            StructureWaypointData expectedIdentity,
            StructureWaypointData nextData) {
        WaypointRecord previous = id == null ? null : records.get(id);
        if (previous == null) {
            return result(WaypointMutationStatus.NOT_FOUND, null, null);
        }
        if (!WaypointTypes.IN_PROGRESS_BUILD.equals(previous.type)
                || previous.structureData() == null
                || !previous.structureData().isSupportedVersion()
                || expectedIdentity == null
                || !previous.structureData().sameImmutableIdentity(expectedIdentity)
                || nextData == null
                || !nextData.isSupportedVersion()
                || !previous.structureData().sameImmutableIdentity(nextData)
                || nextData.operationMode() != previous.structureData().operationMode()
                || nextData.activity() == StructureWaypointData.Activity.COMPLETE) {
            return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, previous, previous);
        }
        WaypointRecord candidate = structureProjection(previous, WaypointTypes.IN_PROGRESS_BUILD, nextData);
        return commitStructureCandidate(previous, candidate);
    }

    /**
     * Guarded same-ID lifecycle transition.  Ordinary {@link #upsert(WaypointRecord)} intentionally
     * rejects type changes; this is the only store path that can perform the two whitelisted changes.
     */
    synchronized WaypointMutationResult reclassifyStructure(
            String id,
            String expectedType,
            StructureWaypointService.StructureIdentity expectedIdentity,
            StructureWaypointService.Transition transition,
            StructureWaypointData nextData) {
        WaypointRecord previous = id == null ? null : records.get(id);
        if (previous == null) return result(WaypointMutationStatus.NOT_FOUND, null, null);
        if (!Objects.equals(previous.type, expectedType)
                || previous.structureData() == null
                || !previous.structureData().isSupportedVersion()
                || expectedIdentity == null
                || !expectedIdentity.matches(previous.structureData())
                || nextData == null
                || !nextData.isSupportedVersion()
                || !previous.structureData().sameImmutableIdentity(nextData)) {
            return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, previous, previous);
        }
        boolean valid = switch (transition) {
            case START_MANUAL_REPAIR -> WaypointTypes.MY_STRUCTURE.equals(expectedType)
                    && previous.structureData().activity() == StructureWaypointData.Activity.COMPLETE
                    && nextData.operationMode() == StructureWaypointData.OperationMode.MANUAL_REPAIR
                    && nextData.activity() == StructureWaypointData.Activity.ACTIVE
                    && !nextData.lastOperationId().equals(previous.structureData().lastOperationId());
            case FINISH_STRUCTURE -> WaypointTypes.IN_PROGRESS_BUILD.equals(expectedType)
                    && previous.structureData().activity() == StructureWaypointData.Activity.COMMIT_PENDING
                    && nextData.activity() == StructureWaypointData.Activity.COMPLETE
                    && nextData.lastVerifiedCompleteUnitCount() == nextData.plannedLogicalUnitCount()
                    && nextData.lastObservedFingerprintSha256().equals(nextData.orientedFingerprintSha256())
                    && nextData.operationMode() == previous.structureData().operationMode()
                    && nextData.lastOperationId().equals(previous.structureData().lastOperationId());
        };
        if (!valid) return result(WaypointMutationStatus.REJECTED_TARGET_CONFLICT, previous, previous);
        String targetType = transition == StructureWaypointService.Transition.START_MANUAL_REPAIR
                ? WaypointTypes.IN_PROGRESS_BUILD : WaypointTypes.MY_STRUCTURE;
        WaypointRecord candidate = structureProjection(previous, targetType, nextData);
        return commitStructureCandidate(previous, candidate);
    }

    private WaypointMutationResult commitStructureCandidate(
            WaypointRecord previous,
            WaypointRecord candidate) {
        WaypointRecord safe = validatedCopy(candidate);
        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.put(safe.id, safe);
        if (!commitAndPublish(next)) {
            return result(WaypointMutationStatus.FAILED_JSON_COMMIT, previous, previous);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        WaypointMutationStatus status = index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                ? WaypointMutationStatus.COMMITTED : WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        return result(status, previous, records.get(safe.id));
    }

    private static WaypointRecord structureProjection(
            WaypointRecord previous,
            String type,
            StructureWaypointData data) {
        WaypointRecord candidate = previous.copy();
        candidate.type = type;
        candidate.data = data.copy();
        candidate.description = data.shortDescriptionSnapshot();
        candidate.updatedGameTime = Math.max(
                previous.updatedGameTime + 1L, data.lastVerifiedGameTime());
        LinkedHashSet<String> keywords = new LinkedHashSet<>();
        if (candidate.keywords != null) keywords.addAll(candidate.keywords);
        keywords.remove(WaypointTypes.IN_PROGRESS_BUILD);
        keywords.remove(WaypointTypes.MY_STRUCTURE);
        keywords.add("structure");
        keywords.add("schematic");
        keywords.add(type);
        keywords.add(data.catalogId());
        keywords.add(data.canonicalNameSnapshot());
        keywords.add(data.shortDescriptionSnapshot());
        candidate.keywords = List.copyOf(keywords);
        return candidate;
    }

    /**
     * Atomically replaces {@code oldId} with {@code candidate}. This is the only legal
     * re-canonicalization operation.
     */
    public synchronized WaypointMutationResult replace(String oldId, WaypointRecord candidate) {
        if (oldId == null || oldId.isBlank()) {
            throw new IllegalArgumentException("oldId is required");
        }
        WaypointRecord safeCandidate = validatedCopy(candidate);
        WaypointRecord previous = records.get(oldId);
        WaypointRecord target = records.get(safeCandidate.id);

        if (previous == null) {
            WaypointIndexUpdateStatus index = ensureIndexSynchronized();
            return result(
                    index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                            ? WaypointMutationStatus.NOT_FOUND
                            : WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED,
                    null,
                    target);
        }

        if (oldId.equals(safeCandidate.id)) {
            return upsert(safeCandidate);
        }

        if (!Objects.equals(previous.type, safeCandidate.type)) {
            return result(WaypointMutationStatus.REJECTED_TYPE_CONFLICT, previous, target);
        }
        if (target != null) {
            WaypointMutationStatus conflict = Objects.equals(target.type, safeCandidate.type)
                    ? WaypointMutationStatus.REJECTED_TARGET_CONFLICT
                    : WaypointMutationStatus.REJECTED_TYPE_CONFLICT;
            return result(conflict, previous, target);
        }

        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.remove(oldId);
        next.put(safeCandidate.id, safeCandidate);
        if (!commitAndPublish(next)) {
            return result(WaypointMutationStatus.FAILED_JSON_COMMIT, previous, null);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        WaypointMutationStatus status = index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                ? WaypointMutationStatus.COMMITTED
                : WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        PlayerEngine.LOGGER.info(
                "EllieGPS: replaced waypoint oldId={} newId={} status={}",
                oldId,
                safeCandidate.id,
                status);
        return result(status, previous, records.get(safeCandidate.id));
    }

    /** Checked explicit deletion. */
    public synchronized WaypointMutationResult delete(String id) {
        WaypointRecord previous = id == null ? null : records.get(id);
        if (previous == null) {
            WaypointIndexUpdateStatus index = ensureIndexSynchronized();
            return result(
                    index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                            ? WaypointMutationStatus.NOT_FOUND
                            : WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED,
                    null,
                    null);
        }

        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.remove(id);
        if (!commitAndPublish(next)) {
            return result(WaypointMutationStatus.FAILED_JSON_COMMIT, previous, previous);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        WaypointMutationStatus status = index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                ? WaypointMutationStatus.COMMITTED
                : WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        PlayerEngine.LOGGER.info("EllieGPS: deleted waypoint id={} status={}", id, status);
        return result(status, previous, null);
    }

    /**
     * Atomically deletes exactly the expected authoritative projection at the expected store
     * generation.  A caller may not turn a stale read into a deletion by supplying only an ID.
     */
    public synchronized ExpectedDeleteResult deleteIfExpected(
            String id,
            WaypointRecord expected,
            long expectedGeneration) {
        WaypointRecord current = id == null ? null : records.get(id);
        if (expectedGeneration != mutationGeneration || expected == null
                || current == null || !Objects.equals(id, current.id)
                || !exactRecordEquals(current, expected)) {
            ExpectedDeleteStatus status = current == null
                    ? ExpectedDeleteStatus.NOT_FOUND : ExpectedDeleteStatus.EXPECTED_CONFLICT;
            return new ExpectedDeleteResult(status, current, mutationGeneration);
        }
        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.remove(id);
        if (!commitAndPublish(next)) {
            return new ExpectedDeleteResult(
                    ExpectedDeleteStatus.FAILED_JSON_COMMIT, current, mutationGeneration);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        return new ExpectedDeleteResult(
                index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                        ? ExpectedDeleteStatus.DELETED
                        : ExpectedDeleteStatus.DELETED_INDEX_DEGRADED,
                current, mutationGeneration);
    }

    /**
     * Proposal-bound compare-and-delete. Waypoint absence and a conservative replay receipt are
     * committed together; a successful derived-index sync then clears the conservative flag in a
     * second metadata-only commit. A crash can therefore over-report degradation, never erase it.
     */
    public synchronized ExpectedDeleteResult deleteIfExpected(
            UUID proposalId,
            String id,
            WaypointRecord expected,
            long expectedGeneration,
            String expectedRecordDigest) {
        ExpectedDeleteResult replay = observeExpectedDelete(
                proposalId, id, expectedGeneration, expectedRecordDigest);
        if (replay.status() == ExpectedDeleteStatus.ALREADY_DELETED
                || replay.status() == ExpectedDeleteStatus.ALREADY_DELETED_INDEX_DEGRADED) {
            return replay;
        }
        WaypointRecord current = id == null ? null : records.get(id);
        String liveDigest = expected == null ? null : exactRecordDigest(expected);
        if (proposalId == null || expectedGeneration < 0L || expected == null
                || current == null || !Objects.equals(id, current.id)
                || !exactRecordEquals(current, expected)
                || !Objects.equals(expectedRecordDigest, liveDigest)
                || expectedDeleteReceipts.size() >= MAX_EXPECTED_DELETE_RECEIPTS) {
            ExpectedDeleteStatus status = current == null
                    ? ExpectedDeleteStatus.NOT_FOUND : ExpectedDeleteStatus.EXPECTED_CONFLICT;
            return new ExpectedDeleteResult(status, current, mutationGeneration);
        }
        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.remove(id);
        Map<UUID, ExpectedDeleteReceipt> nextReceipts =
                new LinkedHashMap<>(expectedDeleteReceipts);
        ExpectedDeleteReceipt conservative = new ExpectedDeleteReceipt(
                proposalId, id, expectedGeneration, expectedRecordDigest,
                mutationGeneration + 1L, true);
        ExpectedDeleteReceipt prior = nextReceipts.putIfAbsent(proposalId, conservative);
        if (prior != null && !prior.equals(conservative)) {
            return new ExpectedDeleteResult(
                    ExpectedDeleteStatus.EXPECTED_CONFLICT, current, mutationGeneration);
        }
        if (!commitAndPublish(next, nextReceipts)) {
            return new ExpectedDeleteResult(
                    ExpectedDeleteStatus.FAILED_JSON_COMMIT, current, mutationGeneration);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        if (index == WaypointIndexUpdateStatus.INDEX_COMMITTED) {
            ExpectedDeleteReceipt clean = new ExpectedDeleteReceipt(
                    proposalId, id, expectedGeneration, expectedRecordDigest,
                    conservative.committedGeneration(), false);
            Map<UUID, ExpectedDeleteReceipt> cleanReceipts =
                    new LinkedHashMap<>(expectedDeleteReceipts);
            cleanReceipts.put(proposalId, clean);
            if (persistReceiptMetadata(cleanReceipts)) {
                return new ExpectedDeleteResult(
                        ExpectedDeleteStatus.DELETED, current, mutationGeneration);
            }
        }
        return new ExpectedDeleteResult(
                ExpectedDeleteStatus.DELETED_INDEX_DEGRADED, current, mutationGeneration);
    }

    /** Observes an exact durable delete receipt without mutating or synchronizing the store. */
    public synchronized ExpectedDeleteResult observeExpectedDelete(
            UUID proposalId,
            String waypointId,
            long expectedGeneration,
            String expectedRecordDigest) {
        WaypointRecord current = waypointId == null ? null : records.get(waypointId);
        ExpectedDeleteReceipt receipt = proposalId == null
                ? null : expectedDeleteReceipts.get(proposalId);
        if (receipt == null
                || !Objects.equals(waypointId, receipt.waypointId())
                || expectedGeneration != receipt.expectedGeneration()
                || !Objects.equals(expectedRecordDigest, receipt.expectedRecordDigest())
                || current != null) {
            return new ExpectedDeleteResult(
                    current == null ? ExpectedDeleteStatus.NOT_FOUND
                            : ExpectedDeleteStatus.EXPECTED_CONFLICT,
                    current, mutationGeneration);
        }
        return new ExpectedDeleteResult(
                receipt.indexDegraded()
                        ? ExpectedDeleteStatus.ALREADY_DELETED_INDEX_DEGRADED
                        : ExpectedDeleteStatus.ALREADY_DELETED,
                null, receipt.committedGeneration());
    }

    /** Prunes one exact replay receipt after the caller durably acknowledges deletion. */
    public synchronized boolean pruneExpectedDeleteReceipt(
            UUID proposalId,
            String waypointId,
            long expectedGeneration,
            String expectedRecordDigest) {
        ExpectedDeleteReceipt receipt = proposalId == null
                ? null : expectedDeleteReceipts.get(proposalId);
        if (receipt == null) return true;
        if (!Objects.equals(waypointId, receipt.waypointId())
                || expectedGeneration != receipt.expectedGeneration()
                || !Objects.equals(expectedRecordDigest, receipt.expectedRecordDigest())) {
            return false;
        }
        Map<UUID, ExpectedDeleteReceipt> next = new LinkedHashMap<>(expectedDeleteReceipts);
        next.remove(proposalId);
        return persistReceiptMetadata(next);
    }

    /** Checked stale-mark operation. Already-stale is a semantic no-op with index validation. */
    public synchronized WaypointMutationResult markStale(String id) {
        WaypointRecord previous = id == null ? null : records.get(id);
        if (previous == null) {
            WaypointIndexUpdateStatus index = ensureIndexSynchronized();
            return result(
                    index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                            ? WaypointMutationStatus.NOT_FOUND
                            : WaypointMutationStatus.NOT_FOUND_INDEX_DEGRADED,
                    null,
                    null);
        }

        WaypointRecord stale = previous.copy();
        stale.stale = true;
        if (previous.semanticallyEquals(stale)) {
            WaypointIndexUpdateStatus index = ensureIndexSynchronized();
            return result(
                    index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                            ? WaypointMutationStatus.NO_CHANGE
                            : WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED,
                    previous,
                    previous);
        }

        Map<String, WaypointRecord> next = new LinkedHashMap<>(records);
        next.put(id, stale);
        if (!commitAndPublish(next)) {
            return result(WaypointMutationStatus.FAILED_JSON_COMMIT, previous, previous);
        }
        WaypointIndexUpdateStatus index = synchronizeIndex();
        WaypointMutationStatus status = index == WaypointIndexUpdateStatus.INDEX_COMMITTED
                ? WaypointMutationStatus.COMMITTED
                : WaypointMutationStatus.COMMITTED_INDEX_DEGRADED;
        PlayerEngine.LOGGER.info("EllieGPS: marked waypoint id={} stale status={}", id, status);
        return result(status, previous, records.get(id));
    }

    /** Position lookup in current dimension; returns a defensive copy. */
    public WaypointRecord byPosition(String dimensionId, BlockPos pos) {
        for (WaypointRecord record : records.values()) {
            if (!Objects.equals(dimensionId, record.dimension)) {
                continue;
            }
            BlockPos canonical = record.canonicalBlockPos();
            if (canonical != null && canonical.equals(pos)) {
                return record.copy();
            }
            BlockPos secondary = record.secondaryBlockPos();
            if (secondary != null && secondary.equals(pos)) {
                return record.copy();
            }
        }
        return null;
    }

    /** Stable-ID lookup in the authoritative server-thread store; returns a defensive copy. */
    public WaypointRecord byId(String id) {
        WaypointRecord record = id == null ? null : records.get(id);
        return record == null ? null : record.copy();
    }

    /** Constant-time position/type check for hot server-thread safety gates. */
    public boolean hasTypeAtPosition(String type, String dimensionId, BlockPos pos) {
        if (type == null || dimensionId == null || pos == null) {
            return false;
        }
        return positionTypeIndex.contains(new PositionTypeKey(
                type, dimensionId, pos.getX(), pos.getY(), pos.getZ()));
    }

    /** Monotonic in-process generation for O(1) cache invalidation after authoritative mutation. */
    public long mutationGeneration() {
        return mutationGeneration;
    }

    /** O(1) authoritative size gate for callers that must refuse before defensive copying. */
    public int recordCount() {
        return records.size();
    }

    /**
     * Availability/completeness-bearing authoritative snapshot. The size gate runs before any
     * defensive record copy, so hot fail-closed consumers cannot allocate an oversized snapshot.
     */
    public BoundedSnapshot boundedSnapshot(int maxRecords) {
        return untrustedFarmEntries.isEmpty() && !untrustedFarmOverflow && !sourceUnavailable
                ? boundedSnapshot(records, maxRecords)
                : new BoundedSnapshot(false, false, List.of());
    }

    public boolean hasUntrustedFarmQuarantine() {
        return !untrustedFarmEntries.isEmpty() || untrustedFarmOverflow || sourceUnavailable;
    }

    static BoundedSnapshot boundedSnapshot(
            Map<String, WaypointRecord> source,
            int maxRecords) {
        if (maxRecords < 0) {
            throw new IllegalArgumentException("maxRecords cannot be negative");
        }
        if (source == null) {
            return new BoundedSnapshot(false, false, List.of());
        }
        if (source.size() > maxRecords) {
            return new BoundedSnapshot(true, false, List.of());
        }
        try {
            return new BoundedSnapshot(true, true, copyRecords(source.values()));
        } catch (RuntimeException copyFailure) {
            return new BoundedSnapshot(false, false, List.of());
        }
    }

    public record BoundedSnapshot(
            boolean available,
            boolean complete,
            List<WaypointRecord> records) {
        public BoundedSnapshot {
            records = records == null ? List.of() : List.copyOf(records);
            if ((!available || !complete) && !records.isEmpty()) {
                throw new IllegalArgumentException(
                        "incomplete bounded snapshots cannot expose records");
            }
        }
    }

    /** Server-thread authoritative snapshot as defensive record copies. */
    public List<WaypointRecord> all() {
        return copyRecords(records.values());
    }

    /** Lock-free published snapshot as fresh defensive record copies. */
    public List<WaypointRecord> publishedRecords() {
        return copyRecords(publishedSnapshot);
    }

    public boolean startedFromQuarantine() {
        return startedFromQuarantine;
    }

    public boolean consumeQuarantineNote() {
        if (startedFromQuarantine) {
            startedFromQuarantine = false;
            return true;
        }
        return false;
    }

    public Path worldRoot() {
        return worldRoot;
    }

    /** Typed route location; production consumers should use {@link EllieGPSAccess} instead. */
    EllieGPSStorageLocation location() {
        return location;
    }

    /** Dedicated derived-index directory for this route. */
    Path indexDirectory() {
        return location.indexDirectory();
    }

    /**
     * Token prefix 2 covers every supported indexable record, including typed farm payload data.
     * Full record JSON is used so any document-affecting field necessarily invalidates the index.
     */
    public String versionToken() {
        ArrayList<WaypointRecord> indexable = new ArrayList<>();
        for (WaypointRecord record : records.values()) {
            if (isIndexable(record)) {
                indexable.add(record);
            }
        }
        indexable.sort((left, right) -> left.id.compareTo(right.id));
        StringBuilder material = new StringBuilder();
        for (WaypointRecord record : indexable) {
            material.append(record.toJson()).append('\n');
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                hex.append(String.format("%02x", value));
            }
            return "2:" + hex;
        } catch (Exception e) {
            PlayerEngine.LOGGER.warn("EllieGPS: SHA-256 unavailable for version token: {}", e.getMessage());
            return "2:unknown";
        }
    }

    /** Frozen package-private search seam. */
    boolean isIndexHealthy() {
        try {
            return indexBackend.isHealthyFor(versionToken());
        } catch (RuntimeException e) {
            PlayerEngine.LOGGER.warn("EllieGPS index health check failed: {}", e.getMessage());
            return false;
        }
    }

    /** Frozen package-private search seam. */
    WaypointIndexUpdateStatus synchronizeIndex() {
        try {
            WaypointIndexUpdateStatus status = indexBackend.synchronize(this);
            return status == null ? WaypointIndexUpdateStatus.INDEX_FAILED : status;
        } catch (RuntimeException e) {
            PlayerEngine.LOGGER.warn("EllieGPS index synchronization failed: {}", e.getMessage());
            return WaypointIndexUpdateStatus.INDEX_FAILED;
        }
    }

    /** Frozen package-private search seam. */
    List<RetrievalHit> queryIndex(String query, int limit) throws Exception {
        return indexBackend.query(query, limit);
    }

    private WaypointIndexUpdateStatus ensureIndexSynchronized() {
        return isIndexHealthy()
                ? WaypointIndexUpdateStatus.INDEX_COMMITTED
                : synchronizeIndex();
    }

    private boolean commitAndPublish(Map<String, WaypointRecord> next) {
        return commitAndPublish(next, expectedDeleteReceipts);
    }

    private boolean commitAndPublish(
            Map<String, WaypointRecord> next,
            Map<UUID, ExpectedDeleteReceipt> nextReceipts) {
        final List<WaypointRecord> nextSnapshot;
        final java.util.Set<PositionTypeKey> nextPositionTypeIndex;
        final String json;
        if (untrustedFarmOverflow || sourceUnavailable) return false;
        try {
            nextSnapshot = copyRecords(next.values());
            nextPositionTypeIndex = buildPositionTypeIndex(next.values());
            json = serialize(next, nextReceipts);
        } catch (RuntimeException e) {
            PlayerEngine.LOGGER.warn("EllieGPS: candidate waypoint set was invalid: {}", e.getMessage());
            return false;
        }

        Path file = location.authoritativeFile();
        markFarmProjectionUnavailable();
        try {
            persistenceBackend.persist(file, json);
        } catch (Exception e) {
            sourceUnavailable = true; // Persistence may have replaced the file before throwing.
            PlayerEngine.LOGGER.warn("EllieGPS: failed to commit waypoints.json: {}", e.getMessage());
            return false;
        }

        records = next;
        expectedDeleteReceipts = new LinkedHashMap<>(nextReceipts);
        publishedSnapshot = nextSnapshot;
        positionTypeIndex = nextPositionTypeIndex;
        mutationGeneration++;
        publishFarmProtection();
        return true;
    }

    private String serialize(Map<String, WaypointRecord> source) {
        return serialize(source, expectedDeleteReceipts);
    }

    private String serialize(
            Map<String, WaypointRecord> source,
            Map<UUID, ExpectedDeleteReceipt> receipts) {
        JsonObject root = rootExtras == null ? new JsonObject() : rootExtras.deepCopy();
        root.addProperty("schemaVersion", SUPPORTED_SCHEMA_VERSION);
        JsonArray array = new JsonArray();
        for (WaypointRecord record : source.values()) {
            array.add(record.toJson());
        }
        for (JsonElement raw : untrustedFarmEntries) {
            array.add(raw.deepCopy());
        }
        root.add("waypoints", array);
        JsonArray deleteReceipts = new JsonArray();
        receipts.values().stream()
                .sorted((left, right) -> left.proposalId().toString()
                        .compareTo(right.proposalId().toString()))
                .forEach(receipt -> deleteReceipts.add(deleteReceiptJson(receipt)));
        root.add(EXPECTED_DELETE_RECEIPTS_FIELD, deleteReceipts);
        return GSON.toJson(root);
    }

    private boolean persistReceiptMetadata(Map<UUID, ExpectedDeleteReceipt> nextReceipts) {
        if (untrustedFarmOverflow || sourceUnavailable || nextReceipts == null
                || nextReceipts.size() > MAX_EXPECTED_DELETE_RECEIPTS) return false;
        final String json;
        try {
            json = serialize(records, nextReceipts);
        } catch (RuntimeException invalid) {
            return false;
        }
        markFarmProjectionUnavailable();
        try {
            persistenceBackend.persist(location.authoritativeFile(), json);
        } catch (Exception unavailable) {
            sourceUnavailable = true;
            return false;
        }
        expectedDeleteReceipts = new LinkedHashMap<>(nextReceipts);
        publishFarmProtection();
        return true;
    }

    private static JsonObject deleteReceiptJson(ExpectedDeleteReceipt receipt) {
        JsonObject object = new JsonObject();
        object.addProperty("proposalId", receipt.proposalId().toString());
        object.addProperty("waypointId", receipt.waypointId());
        object.addProperty("expectedGeneration", receipt.expectedGeneration());
        object.addProperty("expectedRecordDigest", receipt.expectedRecordDigest());
        object.addProperty("committedGeneration", receipt.committedGeneration());
        object.addProperty("indexDegraded", receipt.indexDegraded());
        return object;
    }

    private static ExpectedDeleteReceipt parseDeleteReceipt(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("invalid expected-delete receipt");
        }
        JsonObject object = element.getAsJsonObject();
        return new ExpectedDeleteReceipt(
                UUID.fromString(object.get("proposalId").getAsString()),
                object.get("waypointId").getAsString(),
                object.get("expectedGeneration").getAsLong(),
                object.get("expectedRecordDigest").getAsString(),
                object.get("committedGeneration").getAsLong(),
                object.get("indexDegraded").getAsBoolean());
    }

    public static String exactRecordDigest(WaypointRecord record) {
        if (record == null) throw new IllegalArgumentException("waypoint record is required");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(GSON.toJson(record.toJson()).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) hex.append(String.format("%02x", value));
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static WaypointRecord validatedCopy(WaypointRecord candidate) {
        if (candidate == null) {
            throw new IllegalArgumentException("waypoint candidate is required");
        }
        WaypointRecord copy = candidate.copy();
        if (copy.schemaVersion != WaypointRecord.WAYPOINT_SCHEMA_VERSION
                || copy.id == null || copy.id.isBlank()
                || copy.type == null || copy.type.isBlank()
                || copy.dimension == null || copy.dimension.isBlank()
                || copy.pos == null || copy.pos.length != 3) {
            throw new IllegalArgumentException("waypoint candidate has an invalid schema-v1 envelope");
        }
        BlockPos canonical = copy.canonicalBlockPos();
        if (canonical == null || !copy.id.equals(WaypointRecord.idFor(copy.dimension, canonical))) {
            throw new IllegalArgumentException("waypoint candidate id does not match dimension and position");
        }
        if (WaypointTypes.FARM.equals(copy.type)) {
            FarmWaypointData farm = copy.farmData();
            if (farm == null || !farm.isSupportedVersion()) {
                throw new IllegalArgumentException("cannot mutate an unsupported farm payload");
            }
        }
        if (WaypointTypes.IN_PROGRESS_BUILD.equals(copy.type)
                || WaypointTypes.MY_STRUCTURE.equals(copy.type)) {
            StructureWaypointData structure = copy.structureData();
            if (structure == null || !structure.isSupportedVersion()) {
                throw new IllegalArgumentException("cannot mutate an unsupported structure payload");
            }
            if (!boundedStructureKeywords(copy.keywords)) {
                throw new IllegalArgumentException("structure waypoint keywords exceed their bound");
            }
        }
        return copy;
    }

    private static boolean exactRecordEquals(WaypointRecord left, WaypointRecord right) {
        if (left == null || right == null) return left == right;
        return GSON.toJson(left.toJson()).equals(GSON.toJson(right.toJson()));
    }

    private static boolean boundedStructureKeywords(List<String> keywords) {
        if (keywords == null || keywords.size() > 64) return false;
        for (String keyword : keywords) {
            if (keyword == null || keyword.isBlank() || keyword.codePointCount(0, keyword.length()) > 128) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIndexable(WaypointRecord record) {
        if (WaypointTypes.INVENTORY.equals(record.type)) {
            return record.inventoryData() != null;
        }
        if (WaypointTypes.FARM.equals(record.type)) {
            FarmWaypointData farm = record.farmData();
            return farm != null && farm.isSupportedVersion();
        }
        if (WaypointTypes.IN_PROGRESS_BUILD.equals(record.type)
                || WaypointTypes.MY_STRUCTURE.equals(record.type)) {
            StructureWaypointData structure = record.structureData();
            return structure != null && structure.isSupportedVersion();
        }
        return false;
    }

    private static boolean isStructureType(String type) {
        return WaypointTypes.IN_PROGRESS_BUILD.equals(type) || WaypointTypes.MY_STRUCTURE.equals(type);
    }

    private static WaypointMutationResult result(
            WaypointMutationStatus status,
            WaypointRecord previous,
            WaypointRecord current) {
        return new WaypointMutationResult(
                status,
                previous == null ? null : previous.copy(),
                current == null ? null : current.copy());
    }

    private static List<WaypointRecord> copyRecords(Iterable<WaypointRecord> source) {
        ArrayList<WaypointRecord> copies = new ArrayList<>();
        for (WaypointRecord record : source) {
            copies.add(record.copy());
        }
        return List.copyOf(copies);
    }

    void load() {
        markFarmProjectionUnavailable();
        sourceUnavailable = false;
        Path file = location.authoritativeFile();
        if (Files.notExists(file)) {
            PlayerEngine.LOGGER.info("EllieGPS: no waypoints.json found; starting empty.");
            publishCurrentSnapshot();
            return;
        }
        try {
            final byte[] bytes;
            try (var input = Files.newInputStream(file)) { bytes = input.readNBytes(MAX_SOURCE_JSON_BYTES + 1); }
            if (bytes.length > MAX_SOURCE_JSON_BYTES) {
                quarantine(file, "source byte cap");
                return;
            }
            String json = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            if (root == null) {
                quarantine(file, "root is null");
                return;
            }
            int version = root.has("schemaVersion") ? root.get("schemaVersion").getAsInt() : 0;
            if (version > SUPPORTED_SCHEMA_VERSION) {
                quarantine(file, "schemaVersion " + version + " > supported " + SUPPORTED_SCHEMA_VERSION);
                return;
            }
            if (!root.has("waypoints") || !root.get("waypoints").isJsonArray()) {
                quarantine(file, "missing or invalid waypoints array");
                return;
            }

            installDeleteReceipts(root);

            JsonObject extras = root.deepCopy();
            extras.remove("schemaVersion");
            extras.remove("waypoints");
            extras.remove(EXPECTED_DELETE_RECEIPTS_FIELD);
            rootExtras = extras.size() == 0 ? null : extras;

            int skipped = installWaypointEntries(root.getAsJsonArray("waypoints"), false);
            if (untrustedFarmOverflow) {
                PlayerEngine.LOGGER.warn("EllieGPS: farm quarantine bound exceeded; keeping source file and protection unavailable.");
                return;
            }
            publishCurrentSnapshot();
            PlayerEngine.LOGGER.info("EllieGPS: loaded {} waypoint(s), {} skipped, {} untrusted farm entrie(s).",
                    records.size(), skipped, untrustedFarmEntries.size());
        } catch (Exception e) {
            quarantine(file, e.getMessage());
        }
    }

    /** Installs a tree that was already checked by the side-effect-free migration codec. */
    private void installValidatedRoot(JsonObject root) {
        markFarmProjectionUnavailable();
        if (root == null || !root.has("waypoints") || !root.get("waypoints").isJsonArray()) {
            throw new IllegalArgumentException("validated EllieGPS root is missing waypoints");
        }
        JsonObject extras = root.deepCopy();
        extras.remove("schemaVersion");
        extras.remove("waypoints");
        installDeleteReceipts(root);
        extras.remove(EXPECTED_DELETE_RECEIPTS_FIELD);
        rootExtras = extras.size() == 0 ? null : extras;

        installWaypointEntries(root.getAsJsonArray("waypoints"), true);
        if (untrustedFarmOverflow) {
            throw new IllegalArgumentException("validated EllieGPS root exceeds farm quarantine bound");
        }
        publishCurrentSnapshot();
    }

    /** Retain untrusted farm envelopes in their raw array shape, with a hard memory bound. */
    private int installWaypointEntries(JsonArray entries, boolean strictNonFarm) {
        LinkedHashMap<String, WaypointRecord> loaded = new LinkedHashMap<>();
        java.util.Set<String> conflictingFarmIds = farmConflictIds(entries);
        ArrayList<JsonElement> rawFarm = new ArrayList<>();
        int rawChars = 0;
        int skipped = 0;
        for (JsonElement element : entries) {
            boolean farmLike = isFarmLike(element);
            WaypointRecord record = WaypointRecord.fromJson(element);
            boolean conflict = conflictingFarmIds.contains(rawId(element));
            if (conflict || (farmLike && (record == null || !trustedFarmEnvelope(element, record)))) {
                int entryChars = element.toString().length();
                if (rawFarm.size() >= MAX_UNTRUSTED_FARM_ENTRIES
                        || entryChars > MAX_UNTRUSTED_FARM_CHARS - rawChars) {
                    records = new LinkedHashMap<>();
                    untrustedFarmEntries = List.of();
                    untrustedFarmOverflow = true;
                    publishedSnapshot = List.of();
                    positionTypeIndex = java.util.Set.of();
                    mutationGeneration++;
                    markFarmProjectionUnavailable();
                    return skipped;
                }
                rawFarm.add(element.deepCopy());
                rawChars += entryChars;
                continue;
            }
            if (record == null || record.id == null) {
                if (strictNonFarm) {
                    throw new IllegalArgumentException("validated EllieGPS root contains an invalid waypoint");
                }
                skipped++;
                continue;
            }
            loaded.put(record.id, record);
        }
        records = loaded;
        untrustedFarmEntries = List.copyOf(rawFarm);
        untrustedFarmOverflow = false;
        return skipped;
    }

    /** All entries of either-order farm ID collisions are retained raw, never usable. */
    static java.util.Set<String> farmConflictIds(JsonArray entries) {
        HashSet<String> seen = new HashSet<>();
        HashSet<String> duplicates = new HashSet<>();
        HashSet<String> farmIds = new HashSet<>();
        for (JsonElement element : entries) {
            String id = rawId(element);
            if (id == null) continue;
            if (!seen.add(id)) duplicates.add(id);
            if (isFarmLike(element)) farmIds.add(id);
        }
        duplicates.retainAll(farmIds);
        return duplicates;
    }

    private static String rawId(JsonElement element) {
        if (element == null || !element.isJsonObject()) return null;
        JsonElement id = element.getAsJsonObject().get("id");
        return id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()
                ? id.getAsString() : null;
    }

    private static boolean isFarmLike(JsonElement element) {
        if (element == null || !element.isJsonObject()) return false;
        JsonObject envelope = element.getAsJsonObject();
        JsonElement type = envelope.get("type");
        if (type != null && type.isJsonPrimitive() && "farm".equals(type.getAsString())) return true;
        JsonElement data = envelope.get("data");
        if (data == null || !data.isJsonObject()) return false;
        JsonObject payload = data.getAsJsonObject();
        JsonElement kind = payload.get("kind");
        return kind != null && kind.isJsonPrimitive()
                && FarmWaypointData.SUGAR_CANE_KIND.equals(kind.getAsString());
    }

    static boolean trustedFarmEnvelope(JsonElement element, WaypointRecord record) {
        if (element == null || !element.isJsonObject() || record == null
                || record.schemaVersion != SUPPORTED_SCHEMA_VERSION
                || !WaypointTypes.FARM.equals(record.type) || record.dimension == null
                || !record.dimension.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) return false;
        JsonObject raw = element.getAsJsonObject();
        JsonElement schema = raw.get("schemaVersion");
        if (schema == null || !schema.isJsonPrimitive()
                || !schema.getAsJsonPrimitive().isNumber()
                || !"1".equals(schema.getAsString())) return false;
        JsonElement pos = raw.get("pos");
        if (pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size() != 3) return false;
        for (JsonElement coordinate : pos.getAsJsonArray()) {
            if (coordinate == null || !coordinate.isJsonPrimitive()
                    || !coordinate.getAsJsonPrimitive().isNumber()
                    || !coordinate.getAsString().matches("-?(0|[1-9][0-9]*)")) return false;
            try { Integer.parseInt(coordinate.getAsString()); }
            catch (NumberFormatException invalid) { return false; }
        }
        BlockPos anchor = record.canonicalBlockPos();
        return (record.farmData() != null || record.hasInvalidFarmData())
                && anchor != null && record.id != null
                && record.id.equals(WaypointRecord.idFor(record.dimension, anchor));
    }

    private void installDeleteReceipts(JsonObject root) {
        JsonElement element = root.get(EXPECTED_DELETE_RECEIPTS_FIELD);
        if (element == null) {
            expectedDeleteReceipts = new LinkedHashMap<>();
            return;
        }
        if (!element.isJsonArray()
                || element.getAsJsonArray().size() > MAX_EXPECTED_DELETE_RECEIPTS) {
            throw new IllegalArgumentException("expected-delete receipt journal is out of bounds");
        }
        LinkedHashMap<UUID, ExpectedDeleteReceipt> restored = new LinkedHashMap<>();
        for (JsonElement value : element.getAsJsonArray()) {
            ExpectedDeleteReceipt receipt = parseDeleteReceipt(value);
            ExpectedDeleteReceipt prior = restored.putIfAbsent(receipt.proposalId(), receipt);
            if (prior != null) {
                throw new IllegalArgumentException("duplicate expected-delete receipt proposal");
            }
        }
        expectedDeleteReceipts = restored;
    }

    private void quarantine(Path file, String reason) {
        markFarmProjectionUnavailable();
        // Keep the source in place, read-only. Renaming it would make the next startup mistake
        // uncertainty for a genuinely absent dataset. Repair/remove this exact file while stopped.
        sourceUnavailable = true;
        PlayerEngine.LOGGER.warn("EllieGPS: source unavailable; retained waypoints.json for stopped-server repair: {}", reason);
        records = new LinkedHashMap<>();
        publishedSnapshot = List.of();
        positionTypeIndex = java.util.Set.of();
        mutationGeneration++;
        expectedDeleteReceipts = new LinkedHashMap<>();
        rootExtras = null;
        startedFromQuarantine = true;
    }

    private void publishCurrentSnapshot() {
        publishedSnapshot = copyRecords(records.values());
        positionTypeIndex = buildPositionTypeIndex(records.values());
        mutationGeneration++;
        publishFarmProtection();
    }

    private void markFarmProjectionUnavailable() {
        farmProjection = com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot.unavailable();
        farmPublicationListener.run();
    }

    private void publishFarmProtection() {
        farmProjection = hasUntrustedFarmQuarantine()
                ? com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot.unavailable()
                : com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot.fromRecords(
                        mutationGeneration, publishedSnapshot);
        farmPublicationListener.run();
    }

    int authorityRecordCount() { return publishedSnapshot.size(); }

    com.player2.playerengine.tasks.farming.RegisteredFarmProtectionSnapshot farmProjection() {
        return farmProjection;
    }

    void onFarmPublication(Runnable listener) {
        farmPublicationListener = Objects.requireNonNull(listener);
    }

    private static java.util.Set<PositionTypeKey> buildPositionTypeIndex(
            Iterable<WaypointRecord> source) {
        HashSet<PositionTypeKey> result = new HashSet<>();
        for (WaypointRecord record : source) {
            BlockPos pos = record == null ? null : record.canonicalBlockPos();
            if (pos != null && record.type != null && record.dimension != null) {
                result.add(new PositionTypeKey(
                        record.type, record.dimension, pos.getX(), pos.getY(), pos.getZ()));
            }
        }
        return java.util.Set.copyOf(result);
    }

    private record PositionTypeKey(String type, String dimension, int x, int y, int z) {
    }

    private static void persistAtomically(Path file, String serializedStore) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(WAYPOINTS_FILE_NAME + ".tmp");
        Files.writeString(temporary, serializedStore, StandardCharsets.UTF_8);
        atomicReplace(temporary, file);
    }

    private static void atomicReplace(Path temporary, Path target) throws IOException {
        try {
            Files.move(
                    temporary,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
