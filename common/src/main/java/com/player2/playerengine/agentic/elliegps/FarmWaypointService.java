package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.player2.playerengine.PlayerEngineController;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deterministic registration and live-observation facade for typed farm waypoints. */
public final class FarmWaypointService {

    private static final int MAX_DESCRIPTION_LENGTH = 320;
    private static final int MAX_DESCRIPTION_CROPS = 12;
    private static final int MAX_ORIGIN_LENGTH = 64;

    private static final Object PROVIDER_LOCK = new Object();
    private static final FarmWaypointObservationProvider DEFAULT_PROVIDER = (controller, farm) ->
            new FarmObservationResult(
                    FarmObservationStatus.HANDLER_UNAVAILABLE,
                    null,
                    "farm observation handler is not installed");
    private static final Deque<ProviderOverride> TEST_OVERRIDES = new ArrayDeque<>();

    private static FarmWaypointObservationProvider productionProvider;
    private static long nextOverrideId;

    private FarmWaypointService() {}

    /** Registers a new farm record or refreshes the farm already stored at the observed center. */
    public static WaypointMutationResult registerOrRefresh(
            FarmWaypointObservation observation,
            String origin) {
        return unavailableMutation();
    }

    /** Registers/refreshes through the caller's captured operation lease. */
    public static WaypointMutationResult registerOrRefresh(
            EllieGPSAccess access,
            FarmWaypointObservation observation,
            String origin) {
        return registerOrRefresh(
                access, observation, origin, false, FarmPlantingRestrictionUpdate.preserve());
    }

    /**
     * Registers or refreshes live farm facts while atomically applying an explicit planting-policy
     * update. Ordinary setup, harvest, and audit callers use the two-argument preserve overload.
     */
    public static WaypointMutationResult registerOrRefresh(
            FarmWaypointObservation observation,
            String origin,
            FarmPlantingRestrictionUpdate restrictionUpdate) {
        return unavailableMutation();
    }

    /** Registers/refreshes with an explicit planting restriction update through a captured lease. */
    public static WaypointMutationResult registerOrRefresh(
            EllieGPSAccess access,
            FarmWaypointObservation observation,
            String origin,
            FarmPlantingRestrictionUpdate restrictionUpdate) {
        return registerOrRefresh(access, observation, origin, false, restrictionUpdate);
    }

    /**
     * Registers the prepared physical footprint before resource acquisition.
     *
     * <p>The stale envelope state keeps an incomplete farm out of ordinary EllieGPS searches while
     * preserving its canonical ID as the authoritative return anchor. A later verified
     * {@link #registerOrRefresh(FarmWaypointObservation, String)} promotes the same record by
     * clearing stale.
     */
    public static WaypointMutationResult registerPrepared(
            FarmWaypointObservation observation,
            String origin) {
        return unavailableMutation();
    }

    /** Registers a prepared footprint through an explicit operation lease. */
    public static WaypointMutationResult registerPrepared(
            EllieGPSAccess access,
            FarmWaypointObservation observation,
            String origin) {
        return registerOrRefresh(
                access, observation, origin, true, FarmPlantingRestrictionUpdate.preserve());
    }

    private static WaypointMutationResult registerOrRefresh(
            EllieGPSAccess access,
            FarmWaypointObservation observation,
            String origin,
            boolean stale,
            FarmPlantingRestrictionUpdate restrictionUpdate) {
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(restrictionUpdate, "restrictionUpdate");
        if (access == null) {
            return new WaypointMutationResult(
                    WaypointMutationStatus.FAILED_STORE_UNAVAILABLE, null, null);
        }
        access.ensureUsable();

        WaypointRecord existing = access.byPosition(observation.dimension(), observation.center());
        if (existing != null && !WaypointTypes.FARM.equals(existing.type)) {
            WaypointRecord conflict = existing.copy();
            return new WaypointMutationResult(
                    WaypointMutationStatus.REJECTED_TYPE_CONFLICT, conflict, conflict.copy());
        }

        FarmWaypointData existingData = existing == null ? null : existing.farmData();
        if (existing != null
                && (existingData == null || !existingData.isSupportedVersion()
                || existingData.isSugarCaneTrench() != observation.isSugarCaneTrench()
                || (existingData.isSugarCaneTrench()
                && existingData.direction().orElseThrow() != observation.direction()))) {
            WaypointRecord conflict = existing.copy();
            return new WaypointMutationResult(
                    WaypointMutationStatus.REJECTED_TYPE_CONFLICT, conflict, conflict.copy());
        }

        JsonObject extras = existingData == null ? new JsonObject() : existingData.extras();
        String existingRestriction = existingData == null
                ? null
                : existingData.plantingRestrictionItemId().orElse(null);
        String nextRestriction = restrictionUpdate.apply(existingRestriction);
        FarmWaypointData data;
        if (observation.isSugarCaneTrench()) {
            if (!stale && extras.has(CANE_INTENT_FIELD)) {
                WaypointRecord conflict = existing == null ? null : existing.copy();
                return new WaypointMutationResult(WaypointMutationStatus.REJECTED_TARGET_CONFLICT,
                        conflict, conflict == null ? null : conflict.copy());
            }
            if (nextRestriction != null
                    && !FarmWaypointData.SUGAR_CANE_ITEM.equals(nextRestriction)) {
                WaypointRecord conflict = existing == null ? null : existing.copy();
                return new WaypointMutationResult(
                        WaypointMutationStatus.REJECTED_TYPE_CONFLICT, conflict,
                        conflict == null ? null : conflict.copy());
            }
            if (!stale && (observation.supportCount() != FarmWaypointData.SUGAR_CANE_CAPACITY
                    || observation.openSlots() + observation.crops().stream()
                    .mapToInt(FarmCropCount::count).sum() != FarmWaypointData.SUGAR_CANE_CAPACITY)) {
                throw new IllegalArgumentException("completed cane farm requires 18 valid supports");
            }
            data = FarmWaypointData.sugarCane(
                    observation.direction(), observation.supportCount(),
                    observation.openSlots(), observation.crops(), extras);
        } else {
            data = FarmWaypointData.current(
                    observation.radius(), observation.farmlandCount(),
                    observation.openSlots(), observation.crops(),
                    nextRestriction, extras);
        }

        WaypointRecord candidate = new WaypointRecord();
        candidate.id = WaypointRecord.idFor(observation.dimension(), observation.center());
        candidate.type = WaypointTypes.FARM;
        candidate.dimension = observation.dimension();
        BlockPos center = observation.center();
        candidate.pos = new int[]{center.getX(), center.getY(), center.getZ()};
        candidate.description = buildDescription(observation, data);
        candidate.keywords = buildKeywords(data);
        candidate.origin = existing == null
                ? boundedOrigin(origin)
                : existing.origin;
        candidate.stale = stale;
        candidate.createdGameTime = existing == null
                ? observation.observedGameTime()
                : existing.createdGameTime;
        candidate.updatedGameTime = observation.observedGameTime();
        candidate.data = data;
        if (existing != null) {
            candidate.inheritUnknownFieldsFrom(existing);
        }

        if (existing != null && observation.isSugarCaneTrench()) {
            return access.updateCaneExpected(access.mutationGeneration(), existing, candidate);
        }
        return existing == null
                ? access.upsert(candidate)
                : access.replace(existing.id, candidate);
    }


    /** Frozen-ID/generation cane refresh; never recreates a deleted or replaced waypoint. */
    public static WaypointMutationResult refreshCaneExpected(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            FarmWaypointObservation observation, FarmPlantingRestrictionUpdate restrictionUpdate) {
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(restrictionUpdate, "restrictionUpdate");
        if (expected == null || observation == null || !observation.isSugarCaneTrench()
                || expected.farmData() == null || !expected.farmData().isSugarCaneTrench()
                || !Objects.equals(expected.dimension, observation.dimension())
                || !Objects.equals(expected.canonicalBlockPos(), observation.center())
                || expected.farmData().direction().orElse(null) != observation.direction()
                || observation.supportCount() != FarmWaypointData.SUGAR_CANE_CAPACITY
                || observation.openSlots() + observation.crops().stream()
                        .mapToInt(FarmCropCount::count).sum()
                        != FarmWaypointData.SUGAR_CANE_CAPACITY
                || readCaneIntent(expected).status() != CaneIntentStatus.ABSENT)
            return caneIntentConflict(expected);
        String nextRestriction = restrictionUpdate.apply(
                expected.farmData().plantingRestrictionItemId().orElse(null));
        if (nextRestriction != null && !FarmWaypointData.SUGAR_CANE_ITEM.equals(nextRestriction))
            return caneIntentConflict(expected);
        WaypointRecord replacement = expected.copy();
        FarmWaypointData data = FarmWaypointData.sugarCane(
                observation.direction(), observation.supportCount(),
                observation.openSlots(), observation.crops(), expected.farmData().extras());
        replacement.data = data;
        replacement.description = buildDescription(observation, data);
        replacement.keywords = buildKeywords(data);
        replacement.updatedGameTime = observation.observedGameTime();
        replacement.stale = false;
        return access.updateCaneExpected(expectedGeneration, expected, replacement);
    }

    private static final String CANE_INTENT_FIELD = "caneMutationIntent";
    private static final String CANE_ATTEMPT_LEDGER_FIELD = "caneAttemptLedger";
    private static final int CANE_ATTEMPT_SLOT_COUNT =
            com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry.SCAN_CELL_COUNT;
    private static final String ZERO_CANE_ATTEMPTS = "0".repeat(CANE_ATTEMPT_SLOT_COUNT);
    private static final Set<String> CANE_ATTEMPT_LEDGER_KEYS = Set.of(
            "version", "operationId", "botId", "attempts", "repairPasses");
    private static final Set<String> CANE_INTENT_KEYS = Set.of(
            "version", "operationId", "botId", "sequence", "kind", "target",
            "beforeDigest", "afterDigest", "inventoryBefore", "inputIssued");

    /** One durable, exact pending action in a prepared cane waypoint. */
    public record CaneMutationIntent(
            String operationId, String botId, int sequence, String kind, BlockPos target,
            String beforeDigest, String afterDigest, int inventoryBefore, boolean inputIssued) {
        public CaneMutationIntent {
            operationId = canonicalUuid(operationId);
            botId = canonicalUuid(botId);
            if (sequence < 1 || sequence > 576) throw new IllegalArgumentException("cane intent sequence");
            if (!Set.of("CLEAR_CHANNEL", "PLACE_SOURCE", "PLANT_BASE").contains(kind))
                throw new IllegalArgumentException("cane intent kind");
            target = Objects.requireNonNull(target, "target").immutable();
            beforeDigest = validDigest(beforeDigest);
            afterDigest = validDigest(afterDigest);
            if (beforeDigest.equals(afterDigest) || inventoryBefore < 0 || inventoryBefore > 100_000)
                throw new IllegalArgumentException("cane intent receipt baseline");
        }

        public CaneMutationIntent issued() {
            return new CaneMutationIntent(operationId, botId, sequence, kind, target,
                    beforeDigest, afterDigest, inventoryBefore, true);
        }

        boolean sameAction(CaneMutationIntent other) {
            return other != null && operationId.equals(other.operationId)
                    && botId.equals(other.botId) && sequence == other.sequence
                    && kind.equals(other.kind) && target.equals(other.target)
                    && beforeDigest.equals(other.beforeDigest)
                    && afterDigest.equals(other.afterDigest)
                    && inventoryBefore == other.inventoryBefore;
        }
    }

    public enum CaneIntentStatus { ABSENT, VALID, MALFORMED }

    public record CaneIntentReadResult(CaneIntentStatus status, CaneMutationIntent intent) {
        public CaneIntentReadResult {
            Objects.requireNonNull(status, "status");
            if ((status == CaneIntentStatus.VALID) != (intent != null))
                throw new IllegalArgumentException("cane intent status/value mismatch");
        }
    }

    /** Bounded durable per-target input budget for one logical cane operation. */
    public record CaneAttemptLedger(String operationId, String botId,
            String attempts, int repairPasses) {
        public CaneAttemptLedger {
            operationId = canonicalUuid(operationId);
            botId = canonicalUuid(botId);
            if (attempts == null || attempts.length() != CANE_ATTEMPT_SLOT_COUNT
                    || !attempts.matches("[0-3]+")
                    || repairPasses < 0 || repairPasses > 2)
                throw new IllegalArgumentException("invalid cane attempt ledger");
        }

        public int attemptsAt(int index) {
            if (index < 0 || index >= CANE_ATTEMPT_SLOT_COUNT)
                throw new IllegalArgumentException("cane attempt slot");
            return attempts.charAt(index) - '0';
        }

        CaneAttemptLedger advanced(int index, int requestedRepairPasses) {
            if (attemptsAt(index) >= 3 || requestedRepairPasses < repairPasses
                    || requestedRepairPasses > Math.min(2, repairPasses + 1))
                throw new IllegalArgumentException("cane attempt budget exhausted");
            char[] digits = attempts.toCharArray();
            digits[index]++;
            return new CaneAttemptLedger(operationId, botId,
                    new String(digits), requestedRepairPasses);
        }
    }

    public enum CaneLedgerStatus { ABSENT, VALID, MALFORMED }

    public record CaneLedgerReadResult(CaneLedgerStatus status, CaneAttemptLedger ledger) {
        public CaneLedgerReadResult {
            Objects.requireNonNull(status, "status");
            if ((status == CaneLedgerStatus.VALID) != (ledger != null))
                throw new IllegalArgumentException("cane ledger status/value mismatch");
        }
    }

    public static CaneLedgerReadResult readCaneAttemptLedger(WaypointRecord record) {
        if (record == null || !WaypointTypes.FARM.equals(record.type)
                || record.farmData() == null || !record.farmData().isSugarCaneTrench()
                || record.canonicalBlockPos() == null)
            return new CaneLedgerReadResult(CaneLedgerStatus.MALFORMED, null);
        JsonObject extras = record.farmData().extras();
        if (!extras.has(CANE_ATTEMPT_LEDGER_FIELD))
            return new CaneLedgerReadResult(CaneLedgerStatus.ABSENT, null);
        try {
            JsonObject raw = extras.get(CANE_ATTEMPT_LEDGER_FIELD).getAsJsonObject();
            if (!raw.keySet().equals(CANE_ATTEMPT_LEDGER_KEYS)
                    || strictInt(raw, "version") != 1)
                throw new IllegalArgumentException("cane attempt ledger shape");
            CaneAttemptLedger ledger = new CaneAttemptLedger(
                    strictString(raw, "operationId"), strictString(raw, "botId"),
                    strictString(raw, "attempts"), strictInt(raw, "repairPasses"));
            return new CaneLedgerReadResult(CaneLedgerStatus.VALID, ledger);
        } catch (RuntimeException malformed) {
            return new CaneLedgerReadResult(CaneLedgerStatus.MALFORMED, null);
        }
    }

    /** Starts an operation budget only before input; a stale existing owner cannot roll over. */
    public static WaypointMutationResult beginCaneAttemptLedger(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            String operationId, String botId) {
        Objects.requireNonNull(access, "access");
        CaneLedgerReadResult prior = readCaneAttemptLedger(expected);
        if (prior.status() == CaneLedgerStatus.MALFORMED || expected == null
                || readCaneIntent(expected).status() != CaneIntentStatus.ABSENT
                || expected.stale && prior.status() != CaneLedgerStatus.ABSENT
                || prior.status() == CaneLedgerStatus.VALID
                    && prior.ledger().operationId().equals(operationId))
            return caneIntentConflict(expected);
        CaneAttemptLedger fresh;
        try {
            fresh = new CaneAttemptLedger(operationId, botId, ZERO_CANE_ATTEMPTS, 0);
        } catch (RuntimeException invalid) {
            return caneIntentConflict(expected);
        }
        JsonObject extras = expected.farmData().extras();
        extras.add(CANE_ATTEMPT_LEDGER_FIELD, encodeCaneAttemptLedger(fresh));
        return access.updateCaneExpected(expectedGeneration, expected,
                withCaneExtras(expected, extras));
    }

    /**
     * A fresh setup command has its own permit and sequence namespace. Transfer only an idle
     * prepared trench in this bot's GPS scope. Unlike beginCaneAttemptLedger, this cannot
     * replenish any budget. The original record and generation must still match on disk.
     */
    public static WaypointMutationResult continueCaneAttemptLedger(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            String operationId, String botId, EllieGPSStorageScope liveIdentity,
            java.util.function.Predicate<java.util.UUID> bodyRegistered) {
        CaneLedgerReadResult prior = readCaneAttemptLedger(expected);
        if (expected == null || !expected.stale || prior.status() != CaneLedgerStatus.VALID
                || prior.ledger().operationId().equals(operationId)
                || readCaneIntent(expected).status() != CaneIntentStatus.ABSENT)
            return caneIntentConflict(expected);
        // The ledger's botId is a body UUID used for live mutation permits. A new body may
        // inherit idle work only in its own owner/character store, after the old body left.
        // A global store has no durable character identity, so it still requires the same body.
        if (access.scope().isScoped() && !access.scope().equals(liveIdentity))
            return caneIntentConflict(expected);
        if (!prior.ledger().botId().equals(botId)
                && (access.isGlobal() || bodyRegistered.test(java.util.UUID.fromString(prior.ledger().botId()))))
            return caneIntentConflict(expected);
        CaneAttemptLedger continued = new CaneAttemptLedger(operationId, botId,
                prior.ledger().attempts(), prior.ledger().repairPasses());
        JsonObject extras = expected.farmData().extras();
        extras.add(CANE_ATTEMPT_LEDGER_FIELD, encodeCaneAttemptLedger(continued));
        return access.updateCaneExpected(expectedGeneration, expected,
                withCaneExtras(expected, extras));
    }

    /** CAS-persist one physical click before the caller regrants its current-generation permit. */
    public static WaypointMutationResult advanceCaneAttemptLedger(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            String operationId, String botId, BlockPos target, int requestedRepairPasses) {
        Objects.requireNonNull(access, "access");
        CaneLedgerReadResult read = readCaneAttemptLedger(expected);
        CaneIntentReadResult intent = readCaneIntent(expected);
        if (expected == null || !expected.stale || read.status() != CaneLedgerStatus.VALID
                || intent.status() != CaneIntentStatus.VALID || !intent.intent().inputIssued()
                || !Objects.equals(operationId, read.ledger().operationId())
                || !Objects.equals(botId, read.ledger().botId())
                || !Objects.equals(operationId, intent.intent().operationId())
                || !Objects.equals(botId, intent.intent().botId())
                || !Objects.equals(target, intent.intent().target()))
            return caneIntentConflict(expected);
        int index = com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                .scanEnvelope(expected.canonicalBlockPos(),
                        expected.farmData().direction().orElseThrow()).indexOf(target);
        if (index < 0) return caneIntentConflict(expected);
        CaneAttemptLedger next;
        try {
            next = read.ledger().advanced(index, requestedRepairPasses);
        } catch (RuntimeException exhausted) {
            return caneIntentConflict(expected);
        }
        JsonObject extras = expected.farmData().extras();
        extras.add(CANE_ATTEMPT_LEDGER_FIELD, encodeCaneAttemptLedger(next));
        return access.updateCaneExpected(expectedGeneration, expected,
                withCaneExtras(expected, extras));
    }

    private static JsonObject encodeCaneAttemptLedger(CaneAttemptLedger ledger) {
        JsonObject raw = new JsonObject();
        raw.addProperty("version", 1);
        raw.addProperty("operationId", ledger.operationId());
        raw.addProperty("botId", ledger.botId());
        raw.addProperty("attempts", ledger.attempts());
        raw.addProperty("repairPasses", ledger.repairPasses());
        return raw;
    }

    /** Malformed known intent is a hard denial, never equivalent to no pending action. */
    public static CaneIntentReadResult readCaneIntent(WaypointRecord record) {
        if (record == null || !WaypointTypes.FARM.equals(record.type)
                || record.farmData() == null || !record.farmData().isSugarCaneTrench()
                || record.canonicalBlockPos() == null) {
            return new CaneIntentReadResult(CaneIntentStatus.MALFORMED, null);
        }
        JsonObject extras = record.farmData().extras();
        CaneLedgerStatus ledgerStatus = readCaneAttemptLedger(record).status();
        if (ledgerStatus == CaneLedgerStatus.MALFORMED)
            return new CaneIntentReadResult(CaneIntentStatus.MALFORMED, null);
        if (!extras.has(CANE_INTENT_FIELD)) {
            return new CaneIntentReadResult(CaneIntentStatus.ABSENT, null);
        }
        if (!record.stale || ledgerStatus != CaneLedgerStatus.VALID)
            return new CaneIntentReadResult(CaneIntentStatus.MALFORMED, null);
        try {
            JsonObject raw = extras.get(CANE_INTENT_FIELD).getAsJsonObject();
            if (!raw.keySet().equals(CANE_INTENT_KEYS) || strictInt(raw, "version") != 1)
                throw new IllegalArgumentException("cane intent shape");
            JsonArray coordinates = raw.getAsJsonArray("target");
            if (coordinates == null || coordinates.size() != 3)
                throw new IllegalArgumentException("cane intent target");
            BlockPos target = new BlockPos(strictInt(coordinates.get(0)),
                    strictInt(coordinates.get(1)), strictInt(coordinates.get(2)));
            CaneMutationIntent intent = new CaneMutationIntent(
                    strictString(raw, "operationId"), strictString(raw, "botId"),
                    strictInt(raw, "sequence"), strictString(raw, "kind"), target,
                    strictString(raw, "beforeDigest"), strictString(raw, "afterDigest"),
                    strictInt(raw, "inventoryBefore"), strictBoolean(raw, "inputIssued"));
            BlockPos source = record.canonicalBlockPos();
            net.minecraft.core.Direction direction = record.farmData().direction().orElseThrow();
            boolean targetMatches = switch (intent.kind()) {
                case "CLEAR_CHANNEL" -> com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                        .waterCells(source, direction).contains(target)
                        || com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                        .verticalClearance(source, direction).contains(target);
                case "PLACE_SOURCE" -> source.equals(target);
                case "PLANT_BASE" -> com.player2.playerengine.tasks.farming.SugarCaneFarmGeometry
                        .baseCells(source, direction).contains(target);
                default -> false;
            };
            if (!targetMatches) throw new IllegalArgumentException("cane intent target outside farm");
            return new CaneIntentReadResult(CaneIntentStatus.VALID, intent);
        } catch (RuntimeException malformed) {
            return new CaneIntentReadResult(CaneIntentStatus.MALFORMED, null);
        }
    }

    /** Same-ID completed-to-prepared fence before an explicit missing-base repair. */
    public static WaypointMutationResult prepareCaneRepair(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration) {
        Objects.requireNonNull(access, "access");
        if (expected == null || expected.stale || expected.farmData() == null
                || !expected.farmData().isSugarCaneTrench()
                || readCaneIntent(expected).status() != CaneIntentStatus.ABSENT) {
            return caneIntentConflict(expected);
        }
        WaypointRecord prepared = expected.copy();
        prepared.stale = true;
        return access.updateCaneExpected(expectedGeneration, expected, prepared);
    }
    /** Commits PREPARED or PREPARED->INPUT_ISSUED before the child may issue ordinary input. */
    public static WaypointMutationResult writeCaneIntent(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            CaneMutationIntent intent) {
        Objects.requireNonNull(intent, "intent");
        if (expected == null || !expected.stale) return caneIntentConflict(expected);
        CaneIntentReadResult prior = readCaneIntent(expected);
        if (prior.status() == CaneIntentStatus.MALFORMED
                || prior.status() == CaneIntentStatus.ABSENT && intent.inputIssued())
            return caneIntentConflict(expected);
        if (prior.status() == CaneIntentStatus.VALID
                && (!prior.intent().sameAction(intent)
                || prior.intent().inputIssued() && !intent.inputIssued()))
            return caneIntentConflict(expected);
        JsonObject extras = expected.farmData().extras();
        extras.add(CANE_INTENT_FIELD, encodeCaneIntent(intent));
        WaypointRecord replacement = withCaneExtras(expected, extras);
        return access.updateCaneExpected(expectedGeneration, expected, replacement);
    }

    /** Removes only the exact persisted action after paired world/inventory settlement. */
    public static WaypointMutationResult settleCaneIntent(
            EllieGPSAccess access, WaypointRecord expected, long expectedGeneration,
            CaneMutationIntent settled) {
        Objects.requireNonNull(settled, "settled");
        if (expected == null || !expected.stale) return caneIntentConflict(expected);
        CaneIntentReadResult prior = readCaneIntent(expected);
        if (prior.status() != CaneIntentStatus.VALID
                || !prior.intent().equals(settled))
            return caneIntentConflict(expected);
        JsonObject extras = expected.farmData().extras();
        extras.remove(CANE_INTENT_FIELD);
        return access.updateCaneExpected(expectedGeneration, expected,
                withCaneExtras(expected, extras));
    }

    private static WaypointRecord withCaneExtras(WaypointRecord expected, JsonObject extras) {
        FarmWaypointData data = expected.farmData();
        WaypointRecord replacement = expected.copy();
        replacement.data = FarmWaypointData.sugarCane(data.direction().orElseThrow(),
                data.supportCount().orElseThrow(), data.openSlots().orElseThrow(),
                data.crops(), extras);
        return replacement;
    }

    private static WaypointMutationResult caneIntentConflict(WaypointRecord expected) {
        WaypointRecord safe = expected == null ? null : expected.copy();
        return new WaypointMutationResult(WaypointMutationStatus.REJECTED_TARGET_CONFLICT,
                safe, safe == null ? null : safe.copy());
    }

    private static JsonObject encodeCaneIntent(CaneMutationIntent intent) {
        JsonObject raw = new JsonObject();
        raw.addProperty("version", 1);
        raw.addProperty("operationId", intent.operationId());
        raw.addProperty("botId", intent.botId());
        raw.addProperty("sequence", intent.sequence());
        raw.addProperty("kind", intent.kind());
        JsonArray coordinates = new JsonArray();
        coordinates.add(intent.target().getX());
        coordinates.add(intent.target().getY());
        coordinates.add(intent.target().getZ());
        raw.add("target", coordinates);
        raw.addProperty("beforeDigest", intent.beforeDigest());
        raw.addProperty("afterDigest", intent.afterDigest());
        raw.addProperty("inventoryBefore", intent.inventoryBefore());
        raw.addProperty("inputIssued", intent.inputIssued());
        return raw;
    }

    private static String canonicalUuid(String value) {
        java.util.UUID parsed = java.util.UUID.fromString(
                Objects.requireNonNull(value, "uuid"));
        if (!parsed.toString().equals(value))
            throw new IllegalArgumentException("noncanonical cane intent uuid");
        return value;
    }

    private static String validDigest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid cane intent digest");
        return value;
    }

    private static String strictString(JsonObject raw, String key) {
        JsonElement value = raw.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("invalid cane intent string");
        return value.getAsString();
    }

    private static int strictInt(JsonObject raw, String key) {
        return strictInt(raw.get(key));
    }

    private static int strictInt(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("invalid cane intent integer");
        return value.getAsBigDecimal().intValueExact();
    }

    private static boolean strictBoolean(JsonObject raw, String key) {
        JsonElement value = raw.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("invalid cane intent boolean");
        return value.getAsBoolean();
    }


    /** Dispatches a farm observation through the currently effective provider. */
    public static FarmObservationResult observe(
            PlayerEngineController controller,
            WaypointRecord farm) {
        return observe(null, controller, farm);
    }

    /** Observes a farm using the captured lease (the lease is retained for the callback boundary). */
    public static FarmObservationResult observe(
            EllieGPSAccess access,
            PlayerEngineController controller,
            WaypointRecord farm) {
        if (access != null) {
            access.ensureUsable();
        }
        if (farm == null || !WaypointTypes.FARM.equals(farm.type)) {
            return unsupported("waypoint is not a farm");
        }
        FarmWaypointData data = farm.farmData();
        if (data == null || !data.isSupportedVersion()) {
            return unsupported("farm waypoint data version is unsupported");
        }

        FarmWaypointObservationProvider provider = effectiveProvider();
        try {
            FarmObservationResult result = provider.observe(controller, farm.copy());
            if (result == null) {
                return unavailable("farm observation handler returned no result");
            }
            if (result.status() == FarmObservationStatus.OBSERVED) {
                FarmWaypointObservation observation = result.observation();
                BlockPos expectedCenter = farm.canonicalBlockPos();
                if (expectedCenter == null
                        || !Objects.equals(farm.dimension, observation.dimension())
                        || !expectedCenter.equals(observation.center())) {
                    return unsupported("farm observation did not match the stored center");
                }
            }
            return result;
        } catch (RuntimeException e) {
            return unavailable("farm observation handler failed");
        }
    }

    /** Installs the production provider once; reinstalling the identical singleton is a no-op. */
    public static void installProductionObservationProvider(
            FarmWaypointObservationProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (PROVIDER_LOCK) {
            if (productionProvider == null) {
                productionProvider = provider;
                return;
            }
            if (productionProvider != provider) {
                throw new IllegalStateException("farm observation provider is already installed");
            }
        }
    }

    /** Package-private deterministic test seam; overrides must close in strict LIFO order. */
    static AutoCloseable overrideObservationProviderForTest(
            FarmWaypointObservationProvider provider) {
        Objects.requireNonNull(provider, "provider");
        final ProviderOverride frame;
        synchronized (PROVIDER_LOCK) {
            frame = new ProviderOverride(++nextOverrideId, provider);
            TEST_OVERRIDES.push(frame);
        }
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            synchronized (PROVIDER_LOCK) {
                if (TEST_OVERRIDES.peek() != frame) {
                    closed.set(false);
                    throw new IllegalStateException(
                            "farm observation test overrides must close in LIFO order");
                }
                TEST_OVERRIDES.pop();
            }
        };
    }

    private static FarmWaypointObservationProvider effectiveProvider() {
        synchronized (PROVIDER_LOCK) {
            ProviderOverride override = TEST_OVERRIDES.peek();
            if (override != null) {
                return override.provider;
            }
            return productionProvider == null ? DEFAULT_PROVIDER : productionProvider;
        }
    }

    private static FarmObservationResult unsupported(String reason) {
        return new FarmObservationResult(
                FarmObservationStatus.UNSUPPORTED_DATA, null, reason);
    }

    private static FarmObservationResult unavailable(String reason) {
        return new FarmObservationResult(
                FarmObservationStatus.HANDLER_UNAVAILABLE, null, reason);
    }

    private static WaypointMutationResult unavailableMutation() {
        return new WaypointMutationResult(
                WaypointMutationStatus.FAILED_STORE_UNAVAILABLE, null, null);
    }

    private static String boundedOrigin(String origin) {
        String value = origin == null || origin.isBlank()
                ? WaypointRecord.ORIGIN_BOT_PLACED
                : origin.strip();
        StringBuilder safe = new StringBuilder(Math.min(value.length(), MAX_ORIGIN_LENGTH));
        for (int i = 0; i < value.length() && safe.length() < MAX_ORIGIN_LENGTH; i++) {
            char c = value.charAt(i);
            if (!Character.isISOControl(c)) {
                safe.append(c);
            }
        }
        return safe.isEmpty() ? WaypointRecord.ORIGIN_BOT_PLACED : safe.toString();
    }

    private static String buildDescription(
            FarmWaypointObservation observation,
            FarmWaypointData data) {
        Map<String, Integer> countByBlock = new LinkedHashMap<>();
        for (FarmCropCount crop : data.crops()) {
            countByBlock.merge(crop.blockId(), crop.count(), Math::addExact);
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(countByBlock.entrySet());
        entries.sort(Map.Entry.comparingByKey());

        BlockPos center = observation.center();
        StringBuilder out = new StringBuilder();
        out.append("farm at (")
                .append(center.getX()).append(',')
                .append(center.getY()).append(',')
                .append(center.getZ()).append("): ");
        if (data.isSugarCaneTrench()) {
            int living = data.crops().stream().mapToInt(FarmCropCount::count).sum();
            out.append("sugar cane trench, 18 positions, ")
                    .append(living).append(" living, ")
                    .append(observation.openSlots()).append(" open");
        } else {
            out.append(observation.farmlandCount()).append(" farmland, radius ")
                    .append(observation.radius()).append(", ")
                    .append(observation.openSlots()).append(" open");
        }
        data.plantingRestrictionItemId().ifPresent(restriction -> out
                .append(", bot planting restricted to ").append(restriction));
        if (entries.isEmpty()) {
            out.append(", no crops growing");
        } else {
            out.append(", crops: ");
            int shown = Math.min(entries.size(), MAX_DESCRIPTION_CROPS);
            for (int i = 0; i < shown; i++) {
                if (i > 0) {
                    out.append(", ");
                }
                Map.Entry<String, Integer> entry = entries.get(i);
                out.append(entry.getKey()).append(" x").append(entry.getValue());
            }
            if (entries.size() > shown) {
                out.append(", +").append(entries.size() - shown).append(" more crop types");
            }
        }
        return bound(out.toString(), MAX_DESCRIPTION_LENGTH);
    }

    private static List<String> buildKeywords(FarmWaypointData data) {
        Set<String> keywords = new LinkedHashSet<>();
        keywords.add("farm");
        keywords.add("crops");
        if (data.isSugarCaneTrench()) {
            keywords.add("sugar cane trench");
            keywords.add("sugar cane");
        }
        keywords.add("open slots");
        keywords.add(data.openSlots().orElse(0) > 0 ? "available" : "full");
        data.plantingRestrictionItemId().ifPresent(restriction -> {
            keywords.add("single crop");
            keywords.add("planting restricted");
            addIdKeywords(keywords, restriction);
        });
        ArrayList<FarmCropCount> sorted = new ArrayList<>(data.crops());
        sorted.sort(Comparator.comparing(FarmCropCount::blockId)
                .thenComparing(c -> c.plantingItemId() == null ? "" : c.plantingItemId()));
        for (FarmCropCount crop : sorted) {
            addIdKeywords(keywords, crop.blockId());
            if (crop.plantingItemId() != null) {
                addIdKeywords(keywords, crop.plantingItemId());
            }
        }
        return List.copyOf(keywords);
    }

    private static void addIdKeywords(Set<String> keywords, String id) {
        keywords.add(id);
        int colon = id.indexOf(':');
        String path = colon >= 0 ? id.substring(colon + 1) : id;
        keywords.add(path.replace('_', ' '));
    }

    private static String bound(String value, int maximum) {
        return value.length() <= maximum ? value : value.substring(0, maximum);
    }

    private record ProviderOverride(long id, FarmWaypointObservationProvider provider) {}
}
