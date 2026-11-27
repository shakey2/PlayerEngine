package com.player2.playerengine.telemetry.upload;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryEndpointResolver;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Sends outbox items and deletion requests to the receiver (plan 8.2-8.4, 13.2; {@code contract/receiver-api.md}) and
 * applies each answer. Per pass at most 8 requests and 60 s; backoff by attempt number; at most 8 attempts and 30
 * days per item, where every request counts as an attempt, a {@code 429}/{@code 503} included (deletion requests keep
 * their unlimited age/attempt exception). The pass order (notes first, account-file check, no bundle behind an unconfirmed note) is the
 * runtime's; {@link #uploadPass} takes the "may this item go now" decision as a predicate. No Minecraft classes.
 */
public final class Uploader {
    public static final String BUNDLE_PATH = "/v1/bundle";
    public static final String DELETION_PATH = "/v1/deletion";
    public static final int MAX_REQUESTS_PER_PASS = 8;
    public static final Duration MAX_PASS_TIME = Duration.ofSeconds(60);
    /** Wait after the n-th failed attempt (index n): 0 / 10 min / 1 h / 6 h / 24 h / 72 h / 72 h / 72 h. */
    static final Duration[] BACKOFF = {Duration.ZERO, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofHours(6),
            Duration.ofHours(24), Duration.ofHours(72), Duration.ofHours(72), Duration.ofHours(72)};
    public static final Duration DELETION_REJECT_RETRY = Duration.ofHours(24);

    /** The sending seam; production uses {@link TelemetryHttp}. */
    public interface Transport {
        TelemetryHttp.Response post(URI uri, Map<String, String> headers, byte[] body, BooleanSupplier cancel);
    }

    /**
     * What happened to one bundle. {@code HELD}: not sent, because its attempt could not be reserved on disk first
     * (ZAR-656 R5), or because it was already stored and only its removal is outstanding.
     */
    public enum BundleOutcome { STORED, DELETED, STALE, REJECTED, NOT_ELIGIBLE, MOD_TOO_OLD, DEFERRED, RETRY, CANCELLED, HELD }

    /**
     * The longest deferral the receiver asks for ({@code receiver-api.md}): a daily cap's {@code Retry-After} points to
     * the next 00:00 UTC, so it is at most one day.
     */
    static final Duration LONGEST_DEFERRAL = Duration.ofHours(24);
    /** Covers the request itself between the reservation and the answer (the whole exchange is bounded to 15 s). */
    static final Duration REQUEST_SLACK = Duration.ofHours(1);

    /**
     * How far ahead a reserved attempt's next-attempt time is saved before the request (ZAR-669 S3): past every
     * deadline its answer can set within the receiver contract, the attempt's own backoff and the longest
     * {@code Retry-After} alike. It stays in force only while the answer is not on disk (its bookkeeping could not be
     * written, or the game exited during the request), so an unresolved attempt fails closed: neither this run nor a
     * restart sends again before any deadline the receiver may have asked for.
     */
    static Duration reservationCover(Duration backoff) {
        return (backoff.compareTo(LONGEST_DEFERRAL) > 0 ? backoff : LONGEST_DEFERRAL).plus(REQUEST_SLACK);
    }
    private static final int MAX_REMEMBERED = 256;

    /** What happened to one deletion request. */
    public enum DeletionOutcome { RECEIVED, NOT_ELIGIBLE, DEFERRED, REJECTED, MOD_TOO_OLD, RETRY, CANCELLED }

    public record DeletionAnswer(DeletionOutcome outcome, int status, @Nullable String code, @Nullable Instant retryAt) {}

    /** Callbacks for answers that change more than the item (runtime state). */
    public interface Listener {
        void rejected(String account, String code);

        void notEligible(String account);

        void modTooOld();
    }

    public record PassResult(int requests, int stored, int removed, boolean stoppedEarly) {}

    private final Transport transport;
    private final String modVersion;
    private final Clock clock;
    /**
     * Bundles whose out-of-contract deadline could neither be saved nor fail closed by removal: not sent again before
     * that time in this run (S3; every in-contract deadline is covered by the reservation on disk).
     */
    private final Map<String, Instant> holds = new java.util.concurrent.ConcurrentHashMap<>();
    /** Bundles the receiver stored whose removal is outstanding: never sent twice (this run). */
    private final java.util.Set<String> storedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public Uploader(Transport transport, String modVersion, Clock clock) {
        this.transport = transport;
        this.modVersion = modVersion;
        this.clock = clock;
    }

    public String modVersion() {
        return modVersion;
    }

    // ---- deletion requests ----------------------------------------------------------------------------------------

    /** The {@code tel-del/2} body (plan 13.1): the account travels only in the {@code X-Tel-Account} header. */
    public byte[] deletionBody(DeletionNote note, boolean test) {
        JsonObject j = new JsonObject();
        j.addProperty("schema", "tel-del/2");
        j.addProperty("request_id", note.requestId());
        j.addProperty("scope", note.scope());
        JsonArray iids = new JsonArray();
        if (DeletionNote.SCOPE_INSTANCE.equals(note.scope())) {
            note.iids().stream().limit(9).forEach(iids::add);
        }
        j.add("iids", iids);
        j.addProperty("requested_at", TelemetryIds.formatInstant(note.requestedAt()));
        j.addProperty("mod_version", modVersion);
        j.addProperty("test", test);
        return j.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** {@code POST /v1/deletion}; maps the answer per {@code receiver-api.md}. Never refuses on age or attempts. */
    public DeletionAnswer sendDeletion(TelemetryEndpointResolver.Endpoint endpoint, DeletionNote note,
                                       BooleanSupplier cancel) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("X-Tel-Account", note.account());
        headers.put("X-Tel-Sent-At", TelemetryIds.formatInstant(clock.instant()));
        headers.put("X-Tel-Mod-Version", modVersion);
        headers.put("User-Agent", "PlayerEngineTelemetry/" + modVersion);
        TelemetryHttp.Response r = transport.post(endpoint.resolve(DELETION_PATH), headers,
                deletionBody(note, endpoint.testMarker()), cancel);
        Instant now = clock.instant();
        String code = errorCode(r.body());
        if (r.cancelled()) {
            return new DeletionAnswer(DeletionOutcome.CANCELLED, -1, null, null);
        }
        switch (r.status()) {
            case 202:
                return jsonBoolean(r.body(), "received")
                        ? new DeletionAnswer(DeletionOutcome.RECEIVED, 202, null, null)
                        : new DeletionAnswer(DeletionOutcome.RETRY, 202, null, null);
            case 403:
                return new DeletionAnswer(DeletionOutcome.NOT_ELIGIBLE, 403, code, null);
            case 400, 411, 413, 415, 422:
                return new DeletionAnswer(DeletionOutcome.REJECTED, r.status(), code, now.plus(DELETION_REJECT_RETRY));
            case 426:
                return new DeletionAnswer(DeletionOutcome.MOD_TOO_OLD, 426, code, null);
            case 429, 503:
                return new DeletionAnswer(DeletionOutcome.DEFERRED, r.status(), code,
                        now.plusSeconds(r.retryAfterSeconds() == null ? 3600 : r.retryAfterSeconds()));
            default:
                return new DeletionAnswer(DeletionOutcome.RETRY, r.status(), code, null);
        }
    }

    // ---- bundles --------------------------------------------------------------------------------------------------

    public Map<String, String> bundleHeaders(OutboxItem item) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/gzip");
        headers.put("X-Tel-Schema", "tel/1");
        headers.put("X-Tel-Account", item.account());
        headers.put("X-Tel-Instance", String.valueOf(item.iid()));
        headers.put("X-Tel-Bundle", item.bundleId());
        headers.put("X-Tel-Envelope-Bytes", Integer.toString(item.envelopeBytes()));
        headers.put("X-Tel-Sent-At", TelemetryIds.formatInstant(clock.instant()));
        headers.put("X-Tel-Mod-Version", modVersion);
        headers.put("User-Agent", "PlayerEngineTelemetry/" + modVersion);
        return headers;
    }

    /**
     * {@code POST /v1/bundle} for one item; applies the answer to the outbox (plan 8.4).
     *
     * <p>Attempt ownership (ZAR-656 R5, ZAR-669 S3): before the request the attempt is reserved on disk (the sidecar
     * is rewritten with the attempt counted and a next-attempt time past every deadline the answer can set,
     * {@link #reservationCover}). If that write fails the item is not sent ({@link BundleOutcome#HELD}), so no request
     * can happen whose attempt is not durably counted. After the answer the exact next time is saved; if that write
     * fails, or the game exits first, the reserved state stays on disk: the attempt is still counted and its cover
     * keeps a {@code Retry-After} (the next 00:00 UTC included) in force across a restart. An item whose reserved
     * attempt exhausted the cap is never sent again, even when its removal fails.
     */
    public BundleOutcome sendBundle(TelemetryEndpointResolver.Endpoint endpoint, Outbox outbox, OutboxItem item,
                                    BooleanSupplier cancel, Listener listener) {
        if (storedIds.contains(item.bundleId()) || outbox.sentListed(item.bundleId())) {
            outbox.removeItem(item); // stored earlier; only its removal was left over
            return BundleOutcome.HELD;
        }
        byte[] body;
        try {
            body = outbox.readBody(item);
        } catch (IOException e) {
            outbox.removeItem(item);
            return BundleOutcome.REJECTED;
        }
        Instant start = clock.instant();
        int attemptsAfter = item.attempts() + 1;
        Duration backoff = BACKOFF[Math.min(attemptsAfter, BACKOFF.length - 1)];
        OutboxItem reserved = item.afterAttempt("sending", start.plus(reservationCover(backoff)));
        if (!outbox.update(reserved)) {
            return BundleOutcome.HELD; // the attempt cannot be counted durably: not sent
        }
        TelemetryHttp.Response r = transport.post(endpoint.resolve(BUNDLE_PATH), bundleHeaders(item), body, cancel);
        Instant now = clock.instant();
        if (r.cancelled()) {
            outbox.update(item); // the player's deletion cancelled it: the reservation is given back when it can be
            return BundleOutcome.CANCELLED;
        }
        String code = errorCode(r.body());
        switch (r.status()) {
            case 200:
                if (!jsonBoolean(r.body(), "stored")) {
                    settle(outbox, reserved, "200?", now.plus(backoff));
                    return BundleOutcome.RETRY;
                }
                remember(storedIds, reserved.bundleId());
                outbox.markSent(reserved, now);
                return BundleOutcome.STORED;
            case 410:
                outbox.removeItem(reserved); // settings are not changed (owner 1.5)
                return "stale".equals(code) ? BundleOutcome.STALE : BundleOutcome.DELETED;
            case 400, 411, 413, 415, 422:
                outbox.removeItem(reserved);
                listener.rejected(item.account(), r.status() + (code == null ? "" : ":" + code));
                return BundleOutcome.REJECTED;
            case 403:
                outbox.removeItem(reserved);
                listener.notEligible(item.account());
                return BundleOutcome.NOT_ELIGIBLE;
            case 426:
                listener.modTooOld();
                return BundleOutcome.MOD_TOO_OLD;
            case 429, 503:
                // a deferred answer is still a network attempt (8-attempt cap, T15); Retry-After stays the lower bound
                settle(outbox, reserved, Integer.toString(r.status()),
                        now.plusSeconds(r.retryAfterSeconds() == null ? 3600 : r.retryAfterSeconds()));
                return BundleOutcome.DEFERRED;
            default:
                settle(outbox, reserved, r.status() < 0 ? (r.timedOut() ? "timeout" : "io") : Integer.toString(r.status()),
                        now.plus(backoff));
                return BundleOutcome.RETRY;
        }
    }

    /**
     * Applies a retryable answer to an item whose attempt is already reserved on disk: an exhausted item is dropped
     * (a failed removal leaves it exhausted on disk: never sent again); otherwise the exact next time is saved. When
     * that write fails, the reservation on disk stays in force: it already covers every deadline within the receiver
     * contract (S3), in this run and after a restart. A deadline beyond it (outside the contract) cannot be kept on
     * disk, so the item fails closed: it is dropped, and only if even that fails is it held for the rest of this run.
     */
    private void settle(Outbox outbox, OutboxItem reserved, String status, Instant next) {
        Instant now = clock.instant();
        OutboxItem answered = reserved.withNext(status, next);
        if (Outbox.expired(answered, now)) {
            if (outbox.removeItem(answered)) {
                outbox.state().account(answered.account()).droppedUnsent++;
                outbox.saveState();
            }
            holds.remove(answered.bundleId());
            return;
        }
        if (outbox.update(answered)) {
            holds.remove(answered.bundleId());
            return;
        }
        Instant covered = reserved.nextAttemptAt();
        if (covered != null && !next.isAfter(covered)) {
            holds.remove(answered.bundleId()); // the reserved state on disk already keeps it until after the deadline
            return;
        }
        if (outbox.removeItem(answered)) {
            outbox.state().account(answered.account()).droppedUnsent++;
            outbox.saveState();
            holds.remove(answered.bundleId());
        } else {
            remember(holds, answered.bundleId(), next);
        }
    }

    private static void remember(java.util.Set<String> set, String id) {
        if (set.size() >= MAX_REMEMBERED) {
            set.clear(); // bounded; the on-disk state stays the authority
        }
        set.add(id);
    }

    private static void remember(Map<String, Instant> map, String id, Instant until) {
        if (map.size() >= MAX_REMEMBERED && !map.containsKey(id)) {
            map.clear();
        }
        map.put(id, until);
    }

    /**
     * One pass over the outbox, oldest first: at most 8 requests and 60 s; before each request {@code stop} (the
     * player joined a world) ends the pass after the current request. Items past 30 days or 8 attempts are dropped;
     * items not due yet or refused by {@code mayUpload} wait. A {@code 429}/{@code 503} or {@code 426} ends the pass.
     */
    public PassResult uploadPass(TelemetryEndpointResolver.Endpoint endpoint, Outbox outbox,
                                 Predicate<OutboxItem> mayUpload, BooleanSupplier stop,
                                 Function<String, BooleanSupplier> cancelFor, Listener listener) {
        Instant start = clock.instant();
        int requests = 0;
        int stored = 0;
        int removed = outbox.dropExpired(start);
        boolean stoppedEarly = false;
        if (!endpoint.valid()) {
            return new PassResult(0, 0, removed, false);
        }
        for (OutboxItem item : outbox.items()) {
            Instant now = clock.instant();
            if (requests >= MAX_REQUESTS_PER_PASS || Duration.between(start, now).compareTo(MAX_PASS_TIME) >= 0) {
                stoppedEarly = true;
                break;
            }
            if (stop.getAsBoolean()) {
                stoppedEarly = true;
                break;
            }
            if (item.nextAttemptAt() != null && now.isBefore(item.nextAttemptAt())) {
                continue;
            }
            Instant held = holds.get(item.bundleId());
            if (held != null && now.isBefore(held)) {
                continue; // an out-of-contract deadline that could not be kept on disk still applies in this run (S3)
            }
            if (Outbox.expired(item, now)) {
                continue; // past its attempt/age budget but not removable right now: never sent again
            }
            if (item.iid() == null || !mayUpload.test(item)) {
                continue;
            }
            BundleOutcome o = sendBundle(endpoint, outbox, item, cancelFor.apply(item.account()), listener);
            if (o == BundleOutcome.HELD) {
                continue; // no request was made
            }
            requests++;
            if (o == BundleOutcome.STORED) {
                stored++;
            } else if (o != BundleOutcome.RETRY && o != BundleOutcome.CANCELLED && o != BundleOutcome.DEFERRED) {
                removed++;
            }
            if (o == BundleOutcome.DEFERRED || o == BundleOutcome.MOD_TOO_OLD) {
                stoppedEarly = true;
                break;
            }
        }
        return new PassResult(requests, stored, removed, stoppedEarly);
    }

    static @Nullable String errorCode(String body) {
        JsonObject o = parse(body);
        JsonElement e = o == null ? null : o.get("error");
        return e != null && e.isJsonPrimitive() && e.getAsString().matches("[a-z_]{1,40}") ? e.getAsString() : null;
    }

    private static boolean jsonBoolean(String body, String key) {
        JsonObject o = parse(body);
        JsonElement e = o == null ? null : o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    private static @Nullable JsonObject parse(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            JsonElement e = JsonParser.parseString(body);
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
