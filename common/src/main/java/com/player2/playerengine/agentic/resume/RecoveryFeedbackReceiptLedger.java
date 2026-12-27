package com.player2.playerengine.agentic.resume;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.tasks.agentic.GatherResultToken;
import com.player2.playerengine.tasks.agentic.MineFailureToken;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded destination-owned receipt metadata for durable recovery feedback.
 *
 * <p>The ledger is deliberately separate from model-visible conversation messages. A caller persists
 * {@link #toMetadataJson()} alongside the corresponding history snapshot, then omits that metadata object
 * from every Player2 request projection. Pending markers are protected from pruning. Terminal markers are
 * retained for at least {@link #RECEIPT_RETENTION_MS} before deterministic oldest-first pruning can make
 * room under {@link #MAX_RECEIPTS_PER_BOT}.
 */
public final class RecoveryFeedbackReceiptLedger {

    public static final int MAX_RECEIPTS_PER_BOT = 1_024;
    public static final long RECEIPT_RETENTION_MS = 37L * 24L * 60L * 60L * 1_000L;

    private static final int SCHEMA_VERSION = 1;
    private static final String INTERNAL_KIND_FIELD = "_playerengine_internal";
    private static final String INTERNAL_KIND = "recovery_feedback_receipts";
    private static final String FEEDBACK_SUCCESS =
            "Durable task-chain result: the requested operation completed successfully.";
    private static final String FEEDBACK_CANCELLED =
            "Durable task-chain result: the operation was cancelled and did not complete. Do not claim success.";
    private static final String FEEDBACK_INTERRUPTION =
            "Durable task-chain result: recovery could not safely continue after interruption. The operation did not complete.";
    private static final String FEEDBACK_DEADLINE =
            "Durable task-chain result: the original operation deadline expired before completion.";
    private static final String FEEDBACK_AMBIGUOUS =
            "Durable task-chain result: recovery stopped because the remaining effects could not be verified safely. Do not claim completion.";
    private static final String FEEDBACK_EXPERIENCE_AMBIGUOUS =
            "Companion experience could not be confirmed, so it was not replayed.";
    private static final String FEEDBACK_EXHAUSTED =
            "Durable task-chain result: bounded recovery ended without completing the operation. Do not claim success.";
    private static final String FEEDBACK_SCHEMATIC_ADMISSION =
            "Durable schematic admission failed before execution; no build or repair started and no world "
                    + "changes were made. No material shortage was established.";
    private static final String FEEDBACK_GENERIC_FAILURE =
            "Durable task-chain result: the operation ended without completing. Do not claim it succeeded.";
    private static final String FEEDBACK_MINING = "Durable task-chain result: the plan stopped at its mining step. ";
    private static final String FEEDBACK_MINING_END = ". Do not claim it succeeded.";
    private static final String FEEDBACK_SHORT_MINE =
            "Durable task-chain result: the plan ran to its end, but its mining fell short: ";
    /** The same when the plan named no number that it could fall short of. */
    private static final String FEEDBACK_MINED = "Durable task-chain result: the plan ran to its end: ";
    private static final String FEEDBACK_SHORT_MINE_END = ". Do not claim more than that.";
    private static final String FEEDBACK_GATHERED = FEEDBACK_SUCCESS + " The gathering step ";
    private static final String FEEDBACK_SHORT_GATHER =
            "Durable task-chain result: the plan ran to its end, but its gathering fell short: ";
    private static final String FEEDBACK_NO_GATHER = "Durable task-chain result: the plan stopped at its gathering step: ";
    private static final Set<String> CONTROLLED_MODEL_TEXT = Set.of(
            FEEDBACK_SUCCESS,
            FEEDBACK_CANCELLED,
            FEEDBACK_INTERRUPTION,
            FEEDBACK_DEADLINE,
            FEEDBACK_AMBIGUOUS,
            FEEDBACK_EXPERIENCE_AMBIGUOUS,
            FEEDBACK_EXHAUSTED,
            FEEDBACK_SCHEMATIC_ADMISSION,
            FEEDBACK_GENERIC_FAILURE);
    private static final Set<String> CONTROLLED_FAILURE_MODEL_TEXT = Set.of(
            FEEDBACK_CANCELLED,
            FEEDBACK_INTERRUPTION,
            FEEDBACK_DEADLINE,
            FEEDBACK_AMBIGUOUS,
            FEEDBACK_EXPERIENCE_AMBIGUOUS,
            FEEDBACK_EXHAUSTED,
            FEEDBACK_SCHEMATIC_ADMISSION,
            FEEDBACK_GENERIC_FAILURE);

    public static final String REASON_EXPERIENCE_AMBIGUOUS_NOT_REPLAYED =
            "experience_ambiguous_not_replayed";

    private final LinkedHashMap<UUID, ReceiptMarker> markers;

    public RecoveryFeedbackReceiptLedger() {
        this(new LinkedHashMap<>());
    }

    private RecoveryFeedbackReceiptLedger(LinkedHashMap<UUID, ReceiptMarker> markers) {
        this.markers = markers;
    }

    public synchronized RecoveryFeedbackReceiptLedger copy() {
        return new RecoveryFeedbackReceiptLedger(new LinkedHashMap<>(markers));
    }

    /** Map a typed token to one of a closed set of bounded raw-English model templates. */
    public static String controlledModelText(String controlledReason) {
        if (controlledReason == null) {
            return FEEDBACK_GENERIC_FAILURE;
        }
        return switch (controlledReason) {
            case "completed", "success", "succeeded" -> FEEDBACK_SUCCESS;
            case "cancelled", "operator_cancelled", "owner_cancelled", "replaced" -> FEEDBACK_CANCELLED;
            case "process_restart_orphaned", "incomplete_terminal_record", "callback_owner_missing" ->
                    FEEDBACK_INTERRUPTION;
            case "deadline_expired", "deadline_exhausted", "hard_deadline_exhausted",
                    "recovery_deadline_exhausted" ->
                    FEEDBACK_DEADLINE;
            case "ambiguity", "ambiguous_effect", "irreversible_effect_ambiguous" ->
                    FEEDBACK_AMBIGUOUS;
            case REASON_EXPERIENCE_AMBIGUOUS_NOT_REPLAYED -> FEEDBACK_EXPERIENCE_AMBIGUOUS;
            case "retry_exhausted", "no_progress", "recovery_exhausted",
                    "recovery_attempts_exhausted" -> FEEDBACK_EXHAUSTED;
            case "unsupported_replay", "unsupported_recovery_contract" -> FEEDBACK_INTERRUPTION;
            case SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON ->
                    FEEDBACK_SCHEMATIC_ADMISSION;
            default -> MineFailureToken.modelText(controlledReason)
                    .map(reason -> FEEDBACK_MINING + reason + FEEDBACK_MINING_END)
                    .or(() -> MineFailureToken.shortText(controlledReason)
                            .map(result -> (MineFailureToken.namesNumber(controlledReason) ? FEEDBACK_SHORT_MINE
                                    : FEEDBACK_MINED) + result + FEEDBACK_SHORT_MINE_END))
                    .or(() -> GatherResultToken.modelText(controlledReason).map(result ->
                            GatherResultToken.isFailure(controlledReason) ? FEEDBACK_NO_GATHER + result + FEEDBACK_MINING_END
                            : GatherResultToken.isShort(controlledReason) ? FEEDBACK_SHORT_GATHER + result + FEEDBACK_SHORT_MINE_END
                            : FEEDBACK_GATHERED + result + "."))
                    .orElse(FEEDBACK_GENERIC_FAILURE);
        };
    }

    public static boolean isControlledModelText(String text) {
        return CONTROLLED_MODEL_TEXT.contains(text) || isMiningFailure(text) || isShortMine(text) || isShortGather(text)
                || GatherResultToken.isModelText(between(FEEDBACK_GATHERED, text, "."));
    }

    /** The two gathering templates that a summary must keep: some of it, or nothing at all, was picked up. */
    private static boolean isShortGather(String text) {
        return GatherResultToken.isModelText(between(FEEDBACK_SHORT_GATHER, text, FEEDBACK_SHORT_MINE_END))
                || GatherResultToken.isModelText(between(FEEDBACK_NO_GATHER, text, FEEDBACK_MINING_END));
    }

    /** The mining template with a reason that the closed set of mining tokens can give. */
    private static boolean isMiningFailure(String text) {
        return MineFailureToken.isModelText(between(FEEDBACK_MINING, text, FEEDBACK_MINING_END));
    }

    private static boolean isShortMine(String text) {
        return MineFailureToken.isShortText(between(FEEDBACK_SHORT_MINE, text, FEEDBACK_SHORT_MINE_END))
                || MineFailureToken.isShortText(between(FEEDBACK_MINED, text, FEEDBACK_SHORT_MINE_END));
    }

    private static String between(String start, String text, String end) {
        return text.startsWith(start) && text.endsWith(end) && text.length() > start.length() + end.length()
                ? text.substring(start.length(), text.length() - end.length()) : null;
    }

    /** True only for the closed subset that summary compaction must preserve as failures, in full or in part. */
    public static boolean isControlledFailureModelText(String text) {
        return CONTROLLED_FAILURE_MODEL_TEXT.contains(text) || isMiningFailure(text) || isShortGather(text) || isShortMine(text)
                && !MineFailureToken.isAllThereWas(between(FEEDBACK_MINED, text, FEEDBACK_SHORT_MINE_END));
    }

    /** Reserve a protected slot before a durable operation is allowed to create side effects. */
    public synchronized ReservationResult reserve(UUID receiptId, long nowEpochMs) {
        Objects.requireNonNull(receiptId, "receiptId");
        requireEpoch(nowEpochMs, "nowEpochMs");
        ReceiptMarker existing = markers.get(receiptId);
        if (existing != null) {
            return existing.hasDeliveredMessage()
                    ? ReservationResult.ALREADY_PRESENT
                    : ReservationResult.ALREADY_RESERVED;
        }
        if (!makeRoom(nowEpochMs)) {
            return ReservationResult.CAPACITY_REJECTED;
        }
        markers.put(receiptId, ReceiptMarker.reserved(receiptId, nowEpochMs));
        return ReservationResult.RESERVED;
    }

    /**
     * Abandon a reservation whose sender operation was never durably accepted.  Delivered and
     * terminal markers are deliberately immutable: this is only the pre-side-effect rollback path.
     */
    public synchronized AbandonResult abandonReservation(UUID receiptId) {
        Objects.requireNonNull(receiptId, "receiptId");
        ReceiptMarker existing = markers.get(receiptId);
        if (existing == null) return AbandonResult.NOT_FOUND;
        if (existing.state() != MarkerState.RESERVED) return AbandonResult.STATE_CONFLICT;
        markers.remove(receiptId);
        return AbandonResult.ABANDONED;
    }

    /**
     * Record that the logical message is part of the same candidate snapshot as this marker.
     * The owner must persist the candidate before publishing this mutated ledger.
     */
    public synchronized DeliveryResult recordDelivered(UUID receiptId, long nowEpochMs) {
        Objects.requireNonNull(receiptId, "receiptId");
        requireEpoch(nowEpochMs, "nowEpochMs");
        ReceiptMarker existing = markers.get(receiptId);
        if (existing != null) {
            if (existing.hasDeliveredMessage()) {
                return DeliveryResult.ALREADY_PRESENT;
            }
            if (existing.state() != MarkerState.RESERVED) {
                return DeliveryResult.TERMINAL_WITHOUT_DELIVERY;
            }
            markers.put(receiptId, existing.delivered(Math.max(1L,
                    Math.max(nowEpochMs, existing.createdEpochMs()))));
            return DeliveryResult.RECORDED;
        }
        if (!makeRoom(nowEpochMs)) {
            return DeliveryResult.CAPACITY_REJECTED;
        }
        markers.put(receiptId, ReceiptMarker.deliveredPending(receiptId, Math.max(1L, nowEpochMs)));
        return DeliveryResult.RECORDED;
    }

    /** Release a protected marker only after the adjacent outbox is durably terminal. */
    public synchronized TerminalResult markTerminal(
            UUID receiptId,
            TerminalDisposition disposition,
            long nowEpochMs
    ) {
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(disposition, "disposition");
        requireEpoch(nowEpochMs, "nowEpochMs");
        ReceiptMarker existing = markers.get(receiptId);
        if (existing == null) {
            return TerminalResult.NOT_FOUND;
        }
        MarkerState target = disposition == TerminalDisposition.ACKNOWLEDGED
                ? MarkerState.ACKNOWLEDGED
                : MarkerState.UNDELIVERABLE;
        if (existing.state().isTerminal()) {
            return existing.state() == target ? TerminalResult.ALREADY_TERMINAL : TerminalResult.STATE_CONFLICT;
        }
        if (target == MarkerState.ACKNOWLEDGED && !existing.hasDeliveredMessage()) {
            return TerminalResult.STATE_CONFLICT;
        }
        long terminalEpochMs = Math.max(1L, Math.max(nowEpochMs,
                Math.max(existing.createdEpochMs(), existing.deliveredEpochMs())));
        markers.put(receiptId, existing.terminal(target, terminalEpochMs));
        return TerminalResult.MARKED_TERMINAL;
    }

    /** Remove only terminal markers whose full 37-day retention has elapsed. */
    public synchronized int pruneEligible(long nowEpochMs) {
        requireEpoch(nowEpochMs, "nowEpochMs");
        List<ReceiptMarker> eligible = markers.values().stream()
                .filter(marker -> marker.pruneEligible(nowEpochMs))
                .sorted(Comparator.comparingLong(ReceiptMarker::terminalEpochMs)
                        .thenComparing(marker -> marker.receiptId().toString()))
                .toList();
        eligible.forEach(marker -> markers.remove(marker.receiptId()));
        return eligible.size();
    }

    /** Read-only preflight used to reject new durable operations before their first side effect. */
    public synchronized boolean canReserve(long nowEpochMs) {
        requireEpoch(nowEpochMs, "nowEpochMs");
        if (markers.size() < MAX_RECEIPTS_PER_BOT) {
            return true;
        }
        return markers.values().stream().anyMatch(marker -> marker.pruneEligible(nowEpochMs));
    }

    public synchronized boolean containsDelivered(UUID receiptId) {
        ReceiptMarker marker = markers.get(Objects.requireNonNull(receiptId, "receiptId"));
        return marker != null && marker.hasDeliveredMessage();
    }

    public synchronized boolean isProtected(UUID receiptId) {
        ReceiptMarker marker = markers.get(Objects.requireNonNull(receiptId, "receiptId"));
        return marker != null && !marker.state().isTerminal();
    }

    public synchronized int size() {
        return markers.size();
    }

    public synchronized int protectedCount() {
        return (int) markers.values().stream().filter(marker -> !marker.state().isTerminal()).count();
    }

    public synchronized List<ReceiptMarker> snapshot() {
        return markers.values().stream()
                .sorted(Comparator.comparing(marker -> marker.receiptId().toString()))
                .toList();
    }

    public synchronized JsonObject toMetadataJson() {
        JsonObject root = new JsonObject();
        root.addProperty(INTERNAL_KIND_FIELD, INTERNAL_KIND);
        root.addProperty("schema", SCHEMA_VERSION);
        JsonArray encodedMarkers = new JsonArray();
        for (ReceiptMarker marker : snapshot()) {
            JsonObject encoded = new JsonObject();
            encoded.addProperty("receipt_id", marker.receiptId().toString());
            encoded.addProperty("state", marker.state().name());
            encoded.addProperty("created_epoch_ms", marker.createdEpochMs());
            encoded.addProperty("delivered_epoch_ms", marker.deliveredEpochMs());
            encoded.addProperty("terminal_epoch_ms", marker.terminalEpochMs());
            encodedMarkers.add(encoded);
        }
        root.add("markers", encodedMarkers);
        return root;
    }

    public static boolean isMetadataLine(JsonObject object) {
        if (object == null || !object.has(INTERNAL_KIND_FIELD)
                || object.get(INTERNAL_KIND_FIELD).isJsonNull()
                || !object.get(INTERNAL_KIND_FIELD).isJsonPrimitive()) {
            return false;
        }
        try {
            return INTERNAL_KIND.equals(object.get(INTERNAL_KIND_FIELD).getAsString());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Strict decode: callers must fail closed rather than discard uncertain dedup evidence. */
    public static RecoveryFeedbackReceiptLedger fromMetadataJson(JsonObject root) {
        Objects.requireNonNull(root, "root");
        if (!isMetadataLine(root) || !root.has("schema")
                || root.get("schema").getAsInt() != SCHEMA_VERSION || !root.has("markers")) {
            throw new IllegalArgumentException("unsupported recovery feedback receipt metadata");
        }
        JsonArray encodedMarkers = root.getAsJsonArray("markers");
        if (encodedMarkers.size() > MAX_RECEIPTS_PER_BOT) {
            throw new IllegalArgumentException("recovery feedback receipt cap exceeded");
        }
        LinkedHashMap<UUID, ReceiptMarker> decoded = new LinkedHashMap<>();
        for (JsonElement element : encodedMarkers) {
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("invalid recovery feedback receipt marker");
            }
            JsonObject encoded = element.getAsJsonObject();
            UUID receiptId = UUID.fromString(requiredString(encoded, "receipt_id"));
            MarkerState state = MarkerState.valueOf(requiredString(encoded, "state"));
            ReceiptMarker marker = new ReceiptMarker(
                    receiptId,
                    state,
                    requiredLong(encoded, "created_epoch_ms"),
                    requiredLong(encoded, "delivered_epoch_ms"),
                    requiredLong(encoded, "terminal_epoch_ms"));
            if (decoded.putIfAbsent(receiptId, marker) != null) {
                throw new IllegalArgumentException("duplicate recovery feedback receipt marker");
            }
        }
        return new RecoveryFeedbackReceiptLedger(decoded);
    }

    private boolean makeRoom(long nowEpochMs) {
        if (markers.size() < MAX_RECEIPTS_PER_BOT) {
            return true;
        }
        pruneEligible(nowEpochMs);
        return markers.size() < MAX_RECEIPTS_PER_BOT;
    }

    private static String requiredString(JsonObject object, String field) {
        if (!object.has(field) || object.get(field).isJsonNull()) {
            throw new IllegalArgumentException("missing recovery feedback receipt field");
        }
        return object.get(field).getAsString();
    }

    private static long requiredLong(JsonObject object, String field) {
        if (!object.has(field) || object.get(field).isJsonNull()) {
            throw new IllegalArgumentException("missing recovery feedback receipt field");
        }
        return object.get(field).getAsLong();
    }

    private static void requireEpoch(long epochMs, String field) {
        if (epochMs < 0L) {
            throw new IllegalArgumentException(field + " must be non-negative");
        }
    }

    public enum MarkerState {
        RESERVED,
        DELIVERED_PENDING,
        ACKNOWLEDGED,
        UNDELIVERABLE;

        public boolean isTerminal() {
            return this == ACKNOWLEDGED || this == UNDELIVERABLE;
        }
    }

    public enum TerminalDisposition { ACKNOWLEDGED, UNDELIVERABLE }

    public enum ReservationResult { RESERVED, ALREADY_RESERVED, ALREADY_PRESENT, CAPACITY_REJECTED }

    public enum AbandonResult { ABANDONED, NOT_FOUND, STATE_CONFLICT }

    public enum DeliveryResult {
        RECORDED,
        ALREADY_PRESENT,
        CAPACITY_REJECTED,
        TERMINAL_WITHOUT_DELIVERY
    }

    public enum TerminalResult { MARKED_TERMINAL, ALREADY_TERMINAL, NOT_FOUND, STATE_CONFLICT }

    public record ReceiptMarker(
            UUID receiptId,
            MarkerState state,
            long createdEpochMs,
            long deliveredEpochMs,
            long terminalEpochMs
    ) {
        public ReceiptMarker {
            Objects.requireNonNull(receiptId, "receiptId");
            Objects.requireNonNull(state, "state");
            requireEpoch(createdEpochMs, "createdEpochMs");
            requireEpoch(deliveredEpochMs, "deliveredEpochMs");
            requireEpoch(terminalEpochMs, "terminalEpochMs");
            if (deliveredEpochMs > 0L && deliveredEpochMs < createdEpochMs) {
                throw new IllegalArgumentException("delivery precedes receipt creation");
            }
            if (terminalEpochMs > 0L && terminalEpochMs < Math.max(createdEpochMs, deliveredEpochMs)) {
                throw new IllegalArgumentException("terminal marker precedes receipt activity");
            }
            if (state == MarkerState.RESERVED && (deliveredEpochMs != 0L || terminalEpochMs != 0L)) {
                throw new IllegalArgumentException("reserved marker carries delivery state");
            }
            if (state == MarkerState.DELIVERED_PENDING
                    && (deliveredEpochMs == 0L || terminalEpochMs != 0L)) {
                throw new IllegalArgumentException("invalid delivered-pending marker");
            }
            if (state == MarkerState.ACKNOWLEDGED
                    && (deliveredEpochMs == 0L || terminalEpochMs == 0L)) {
                throw new IllegalArgumentException("invalid acknowledged marker");
            }
            if (state == MarkerState.UNDELIVERABLE && terminalEpochMs == 0L) {
                throw new IllegalArgumentException("invalid undeliverable marker");
            }
        }

        static ReceiptMarker reserved(UUID receiptId, long nowEpochMs) {
            return new ReceiptMarker(receiptId, MarkerState.RESERVED, nowEpochMs, 0L, 0L);
        }

        static ReceiptMarker deliveredPending(UUID receiptId, long nowEpochMs) {
            return new ReceiptMarker(receiptId, MarkerState.DELIVERED_PENDING,
                    nowEpochMs, nowEpochMs, 0L);
        }

        ReceiptMarker delivered(long nowEpochMs) {
            if (state != MarkerState.RESERVED) {
                throw new IllegalStateException("only a reservation can become delivered");
            }
            return new ReceiptMarker(receiptId, MarkerState.DELIVERED_PENDING,
                    createdEpochMs, nowEpochMs, 0L);
        }

        ReceiptMarker terminal(MarkerState terminalState, long nowEpochMs) {
            if (!terminalState.isTerminal() || state.isTerminal()) {
                throw new IllegalStateException("invalid receipt terminal transition");
            }
            return new ReceiptMarker(receiptId, terminalState, createdEpochMs,
                    deliveredEpochMs, nowEpochMs);
        }

        public boolean hasDeliveredMessage() {
            return deliveredEpochMs > 0L;
        }

        boolean pruneEligible(long nowEpochMs) {
            return state.isTerminal()
                    && nowEpochMs >= terminalEpochMs
                    && nowEpochMs - terminalEpochMs >= RECEIPT_RETENTION_MS;
        }
    }
}
