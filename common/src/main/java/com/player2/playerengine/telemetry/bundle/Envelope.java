package com.player2.playerengine.telemetry.bundle;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code tel/1} envelope, first gzip member of every upload (plan 7.1; {@code contract/tel-envelope.schema.json}).
 * It never holds the account UUID or the {@code iid}: those travel only in headers (plan 8.3).
 */
public final class Envelope {
    public static final String SCHEMA = "tel/1";
    private static final Pattern SEMVER = Pattern.compile("^[0-9]+\\.[0-9]+\\.[0-9]+([-+][0-9A-Za-z.+-]{1,24})?$");
    private static final Pattern SEMVER_PREFIX = Pattern.compile("^([0-9]+\\.[0-9]+\\.[0-9]+)");
    private static final Pattern GAME_LANG = Pattern.compile("^[a-z]{2,3}_[a-z0-9]{2,4}$");

    /** {@code versions} object. */
    public record Versions(String pe, @Nullable String npc, String mc, String loader, int javaMajor, String osFamily,
                           String maxMemoryBucket, int modCount, String modListSha256) {
        JsonObject toJson() {
            JsonObject v = new JsonObject();
            v.addProperty("pe", semver(pe));
            v.add("npc", npc == null ? JsonNull.INSTANCE : new JsonPrimitive(semver(npc)));
            v.addProperty("mc", mc);
            v.addProperty("loader", loader);
            v.addProperty("java_major", Math.max(8, Math.min(99, javaMajor)));
            v.addProperty("os_family", osFamily);
            v.addProperty("max_memory_bucket", maxMemoryBucket);
            v.addProperty("mod_count", Math.max(0, modCount));
            v.addProperty("mod_list_sha256", modListSha256);
            return v;
        }
    }

    /** {@code session} object; {@code endedBy} null for crash bundles. */
    public record Session(Instant startAt, @Nullable Instant endAt, long monoMs, @Nullable String endedBy,
                          boolean consentChangedMidSession) {}

    public int consentVersion;
    public String consentId = "";
    public Instant consentAt = Instant.EPOCH;
    public final Map<TelemetryCategory, TelemetryMode> categories = new EnumMap<>(TelemetryCategory.class);
    public String sessionId = "";
    public String bundleId = "";
    public String kind = "session";
    public Session session = new Session(Instant.EPOCH, null, 0, null, false);
    public Instant finalisedAt = Instant.EPOCH;
    public Versions versions = new Versions("0.0.0", null, "1.21.1", "fabric", 21, "other", "lt2g", 0, "0".repeat(64));
    public String serverKind = "none";
    public @Nullable String gameLang;
    public boolean test;

    public JsonObject toJson(List<BundleWriter.Member> members, List<JsonObject> events) {
        JsonObject e = new JsonObject();
        e.addProperty("schema", SCHEMA);
        e.addProperty("consent_version", consentVersion);
        e.addProperty("consent_id", consentId);
        e.addProperty("consent_at", TelemetryIds.formatInstant(consentAt));
        JsonObject cats = new JsonObject();
        for (TelemetryCategory c : TelemetryCategory.values()) {
            cats.addProperty(c.key(), categories.getOrDefault(c, TelemetryMode.OFF).key());
        }
        e.add("categories", cats);
        e.addProperty("session_id", sessionId);
        e.addProperty("bundle_id", bundleId);
        e.addProperty("kind", kind);
        JsonObject part = new JsonObject();
        part.addProperty("index", 0);
        part.addProperty("count", 1);
        e.add("part", part);
        JsonObject s = new JsonObject();
        s.addProperty("start_at", TelemetryIds.formatInstant(session.startAt()));
        s.add("end_at", session.endAt() == null ? JsonNull.INSTANCE
                : new JsonPrimitive(TelemetryIds.formatInstant(session.endAt())));
        s.addProperty("mono_ms", Math.max(0, session.monoMs()));
        s.add("ended_by", session.endedBy() == null ? JsonNull.INSTANCE : new JsonPrimitive(session.endedBy()));
        s.addProperty("consent_changed_mid_session", session.consentChangedMidSession());
        e.add("session", s);
        e.addProperty("finalised_at", TelemetryIds.formatInstant(finalisedAt));
        e.add("versions", versions.toJson());
        e.addProperty("server_kind", serverKind);
        if (gameLang != null && categories.get(TelemetryCategory.LANGUAGE) == TelemetryMode.SEND
                && GAME_LANG.matcher(gameLang).matches()) {
            e.addProperty("game_lang", gameLang);
        }
        e.addProperty("test", test);
        JsonArray m = new JsonArray();
        for (BundleWriter.Member member : members) {
            JsonObject mj = new JsonObject();
            mj.addProperty("name", member.name());
            mj.addProperty("schema", member.schema());
            mj.addProperty("compressed_bytes", member.compressedBytes());
            mj.addProperty("expanded_bytes", member.expandedBytes());
            mj.addProperty("sha256", member.sha256());
            m.add(mj);
        }
        e.add("members", m);
        JsonArray ev = new JsonArray();
        events.forEach(ev::add);
        e.add("events", ev);
        return e;
    }

    /** A version string in the contract's semver form (build metadata kept only when it fits). */
    public static String semver(String raw) {
        if (raw != null && SEMVER.matcher(raw).matches() && raw.length() <= 32) {
            return raw;
        }
        Matcher m = SEMVER_PREFIX.matcher(raw == null ? "" : raw);
        return m.find() ? m.group(1) : "0.0.0";
    }

    public static String osFamily(@Nullable String osName) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return "windows";
        }
        if (os.startsWith("mac") || os.contains("darwin")) {
            return "mac";
        }
        if (os.contains("linux")) {
            return "linux";
        }
        return "other";
    }

    public static String memoryBucket(long maxBytes) {
        long gib = 1L << 30;
        if (maxBytes < 2 * gib) {
            return "lt2g";
        }
        if (maxBytes < 4 * gib) {
            return "2to4g";
        }
        if (maxBytes < 8 * gib) {
            return "4to8g";
        }
        return maxBytes < 16 * gib ? "8to16g" : "ge16g";
    }

    /** Counts JSON nodes (objects, arrays and values) for the 2,000-node envelope cap. */
    static int nodes(JsonElement e) {
        if (e.isJsonObject()) {
            int n = 1;
            for (Map.Entry<String, JsonElement> c : e.getAsJsonObject().entrySet()) {
                n += nodes(c.getValue());
            }
            return n;
        }
        if (e.isJsonArray()) {
            int n = 1;
            for (JsonElement c : e.getAsJsonArray()) {
                n += nodes(c);
            }
            return n;
        }
        return 1;
    }
}
