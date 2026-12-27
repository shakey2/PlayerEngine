package com.player2.playerengine.telemetry.outbox;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * One finalised upload waiting in {@code outbox/} (plan 8.1): {@code <bundle_id>.tel.gz} (immutable body) plus this
 * sidecar {@code <bundle_id>.meta.json}. The sidecar keeps the item's own account ({@code N(u)}) and {@code iid}, so
 * an item made under account A is sent under A after a switch to B (plan 4.4), and a deletion touches only its
 * account's items (plan 13.3).
 *
 * <p>{@code gens} (ZAR-656 R2) is the consent generation each of the item's categories had when the bundle was
 * finalised. It is the item's upload authority: the item may be sent only while every one of its categories is still
 * Send under that same generation, so a revocation, all-Off or deletion fences it even when removing its files fails.
 * An item without a generation for one of its categories has no proven authority and is never sent.
 */
public record OutboxItem(String bundleId, String sessionId, String account, @Nullable String iid, String kind,
                         int attempts, @Nullable Instant nextAttemptAt, Instant createdAt, @Nullable String lastStatus,
                         Set<TelemetryCategory> categories, int envelopeBytes, long bytes, boolean test,
                         Set<String> fingerprints, Map<TelemetryCategory, Long> gens) {

    public static final String KIND_SESSION = "session";
    public static final String KIND_RECOVERED = "recovered";
    public static final String KIND_CRASH = "crash";
    /** Handled-error fingerprints carried by the bundle (pending suppression until stored:true, ZAR-641 T16). */
    static final int MAX_FINGERPRINTS = 16;

    public OutboxItem {
        categories = categories.isEmpty() ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(categories));
        Set<String> fps = new java.util.LinkedHashSet<>();
        if (fingerprints != null) {
            for (String f : fingerprints) {
                if (f != null && f.matches("[0-9A-Za-z]{8,64}") && fps.size() < MAX_FINGERPRINTS) {
                    fps.add(f);
                }
            }
        }
        fingerprints = Collections.unmodifiableSet(fps);
        EnumMap<TelemetryCategory, Long> g = new EnumMap<>(TelemetryCategory.class);
        if (gens != null) {
            gens.forEach((c, v) -> {
                if (c != null && v != null && v > 0) {
                    g.put(c, v);
                }
            });
        }
        gens = Collections.unmodifiableMap(g);
    }

    public OutboxItem(String bundleId, String sessionId, String account, @Nullable String iid, String kind,
                      int attempts, @Nullable Instant nextAttemptAt, Instant createdAt, @Nullable String lastStatus,
                      Set<TelemetryCategory> categories, int envelopeBytes, long bytes, boolean test) {
        this(bundleId, sessionId, account, iid, kind, attempts, nextAttemptAt, createdAt, lastStatus, categories,
                envelopeBytes, bytes, test, Set.of(), Map.of());
    }

    public OutboxItem(String bundleId, String sessionId, String account, @Nullable String iid, String kind,
                      int attempts, @Nullable Instant nextAttemptAt, Instant createdAt, @Nullable String lastStatus,
                      Set<TelemetryCategory> categories, int envelopeBytes, long bytes, boolean test,
                      Set<String> fingerprints) {
        this(bundleId, sessionId, account, iid, kind, attempts, nextAttemptAt, createdAt, lastStatus, categories,
                envelopeBytes, bytes, test, fingerprints, Map.of());
    }

    public OutboxItem afterAttempt(String status, @Nullable Instant next) {
        return new OutboxItem(bundleId, sessionId, account, iid, kind, attempts + 1, next, createdAt, status,
                categories, envelopeBytes, bytes, test, fingerprints, gens);
    }

    /** The same attempt count with a new next-attempt time and status (the answer after a reserved attempt, R5). */
    public OutboxItem withNext(String status, @Nullable Instant next) {
        return new OutboxItem(bundleId, sessionId, account, iid, kind, attempts, next, createdAt, status,
                categories, envelopeBytes, bytes, test, fingerprints, gens);
    }

    public OutboxItem withGens(Map<TelemetryCategory, Long> g) {
        return new OutboxItem(bundleId, sessionId, account, iid, kind, attempts, nextAttemptAt, createdAt, lastStatus,
                categories, envelopeBytes, bytes, test, fingerprints, g);
    }

    /**
     * A {@code 429}/{@code 503}: the request was a network attempt, so it counts towards the 8-attempt cap (plan 8.3,
     * ZAR-641 T15); the next attempt is no earlier than the receiver's {@code Retry-After}.
     */
    public OutboxItem afterDeferral(String status, Instant next) {
        return afterAttempt(status, next);
    }

    public OutboxItem withBytes(long size) {
        return new OutboxItem(bundleId, sessionId, account, iid, kind, attempts, nextAttemptAt, createdAt, lastStatus,
                categories, envelopeBytes, size, test, fingerprints, gens);
    }

    public OutboxItem withFingerprints(Set<String> fps) {
        return new OutboxItem(bundleId, sessionId, account, iid, kind, attempts, nextAttemptAt, createdAt, lastStatus,
                categories, envelopeBytes, bytes, test, fps, gens);
    }

    public boolean isCrash() {
        return KIND_CRASH.equals(kind);
    }

    JsonObject toJson() {
        JsonObject j = new JsonObject();
        j.addProperty("schema", 1);
        j.addProperty("bundle_id", bundleId);
        j.addProperty("session_id", sessionId);
        j.addProperty("account", account);
        j.addProperty("iid", iid);
        j.addProperty("kind", kind);
        j.addProperty("attempts", attempts);
        j.addProperty("next_attempt_at", nextAttemptAt == null ? null : TelemetryIds.formatInstant(nextAttemptAt));
        j.addProperty("created_at", TelemetryIds.formatInstant(createdAt));
        j.addProperty("last_status", lastStatus);
        JsonArray cats = new JsonArray();
        for (TelemetryCategory c : categories) {
            cats.add(c.key());
        }
        j.add("categories", cats);
        j.addProperty("envelope_bytes", envelopeBytes);
        j.addProperty("bytes", bytes);
        j.addProperty("test", test);
        if (!fingerprints.isEmpty()) {
            JsonArray fps = new JsonArray();
            fingerprints.forEach(fps::add);
            j.add("fingerprints", fps);
        }
        if (!gens.isEmpty()) {
            JsonObject g = new JsonObject();
            gens.forEach((c, v) -> g.addProperty(c.key(), v));
            j.add("gens", g);
        }
        return j;
    }

    /** Null when the sidecar is unreadable or names no valid account (such a pair is deleted, plan 13.3). */
    static @Nullable OutboxItem fromJson(JsonObject j) {
        try {
            String bundleId = j.get("bundle_id").getAsString();
            String account = TelemetryIds.normalize(j.get("account").getAsString());
            Instant created = TelemetryIds.parseInstant(j.get("created_at").getAsString());
            if (!TelemetryIds.isUuid4(bundleId) || account == null || created == null) {
                return null;
            }
            String iid = str(j, "iid");
            Set<TelemetryCategory> cats = EnumSet.noneOf(TelemetryCategory.class);
            if (j.has("categories") && j.get("categories").isJsonArray()) {
                for (JsonElement e : j.getAsJsonArray("categories")) {
                    TelemetryCategory c = TelemetryCategory.fromKey(e.getAsString());
                    if (c != null) {
                        cats.add(c);
                    }
                }
            }
            Set<String> fps = new java.util.LinkedHashSet<>();
            if (j.has("fingerprints") && j.get("fingerprints").isJsonArray()) {
                for (JsonElement e : j.getAsJsonArray("fingerprints")) {
                    if (e.isJsonPrimitive()) {
                        fps.add(e.getAsString());
                    }
                }
            }
            Map<TelemetryCategory, Long> gens = new EnumMap<>(TelemetryCategory.class);
            if (j.has("gens") && j.get("gens").isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : j.getAsJsonObject("gens").entrySet()) {
                    TelemetryCategory c = TelemetryCategory.fromKey(e.getKey());
                    if (c != null && e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
                        gens.put(c, e.getValue().getAsLong());
                    }
                }
            }
            return new OutboxItem(bundleId, String.valueOf(str(j, "session_id")), account,
                    TelemetryIds.isUuid4(iid) ? iid : null, String.valueOf(str(j, "kind")),
                    j.has("attempts") ? j.get("attempts").getAsInt() : 0,
                    TelemetryIds.parseInstant(str(j, "next_attempt_at")), created, str(j, "last_status"), cats,
                    j.has("envelope_bytes") ? j.get("envelope_bytes").getAsInt() : 0,
                    j.has("bytes") ? j.get("bytes").getAsLong() : 0L,
                    j.has("test") && j.get("test").getAsBoolean(), fps, gens);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static @Nullable String str(JsonObject j, String key) {
        JsonElement e = j.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }
}
