package com.player2.playerengine.telemetry.bundle;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the envelope's PostHog candidate events (plan 10.2; {@code contract/events-allowlist.json}): only events of
 * categories that are Send, only the allowlisted event-specific properties (the receiver adds the common ones), a
 * fresh {@code uuid} per event made at finalisation, and the per-bundle caps: at most 24 events, 18 non-exception
 * events plus 1 handled {@code $exception} in a session/recovered bundle, exactly one crash {@code $exception} in a
 * crash bundle.
 */
public final class EventBuilder {
    public static final int MAX_EVENTS = 24;
    public static final int MAX_NON_EXCEPTION = 18;
    public static final int STRING_CAP = 256;
    public static final int EXCEPTION_STRING_CAP = 512;
    public static final String EXCEPTION = "$exception";

    static final int PRIORITY_SUMMARY = 1000;
    static final int PRIORITY_CRASH = 900;
    static final int PRIORITY_UNCLEAN_EXIT = 800;

    /** {@code category} null = any Send category; {@code kinds} = bundle kinds it may appear in. */
    private record Spec(@Nullable TelemetryCategory category, int maxPerBundle, Set<String> kinds, Set<String> keys) {}

    private static final Set<String> SESSION_KINDS = Set.of("session", "recovered", "test");
    private static final Map<String, Spec> SPECS = new HashMap<>();
    /** session_summary property -> category it needs (null = always). */
    private static final Map<String, TelemetryCategory> SUMMARY_KEYS = new HashMap<>();

    static {
        SPECS.put("ai_call_failed", new Spec(TelemetryCategory.AI_USAGE, 5, SESSION_KINDS, Set.of("call_kind",
                "ai_task_class", "transport", "model", "outcome", "http_status", "latency_ms", "exception_class", "seq")));
        SPECS.put("command_not_understood", new Spec(TelemetryCategory.FEATURE_OUTCOMES, 3, SESSION_KINDS,
                Set.of("retrieval_locale", "reason", "confidence_band", "command_family", "seq")));
        SPECS.put("task_failed", new Spec(TelemetryCategory.FEATURE_OUTCOMES, 5, SESSION_KINDS,
                Set.of("task_type", "outcome", "stop_reason", "duration_s", "degradation_codes", "seq")));
        SPECS.put("translation_missing", new Spec(TelemetryCategory.LANGUAGE, 1, SESSION_KINDS,
                Set.of("game_lang", "missing_n", "keys")));
        SPECS.put("log_error_summary", new Spec(TelemetryCategory.DIAGNOSTICS, 1, SESSION_KINDS,
                Set.of("mod_warn_n", "mod_error_n", "top_fingerprints", "cut")));
        SPECS.put("jev_routing_summary", new Spec(TelemetryCategory.JEV_ROUTING, 1, SESSION_KINDS,
                Set.of("turns", "decisions", "provider_failed", "p50_ms", "p95_ms")));
        SPECS.put("unclean_exit", new Spec(TelemetryCategory.DIAGNOSTICS, 1, Set.of("recovered"),
                Set.of("session_duration_s")));
        SPECS.put(EXCEPTION, new Spec(TelemetryCategory.DIAGNOSTICS, 1, Set.of("session", "recovered", "crash", "test"),
                Set.of("$exception_list", "$exception_fingerprint", "crash_kind")));
        SPECS.put("session_summary", new Spec(null, 1, SESSION_KINDS, Set.of()));

        for (String k : List.of("duration_s", "ended_by", "mod_count", "java_major", "os_family", "dropped_records")) {
            SUMMARY_KEYS.put(k, null);
        }
        for (String k : List.of("ai_calls", "ai_ok", "ai_failed", "ai_timeout", "ai_by_class", "ai_by_model", "ai_embed",
                "usage_missing", "joules_balance_delta", "joules_snapshot_n")) {
            SUMMARY_KEYS.put(k, TelemetryCategory.AI_USAGE);
        }
        for (String k : List.of("retrieval_locale", "locale_resolution", "understood", "low_confidence", "no_match",
                "clarifications", "pack_faults", "translation_missing_n")) {
            SUMMARY_KEYS.put(k, TelemetryCategory.LANGUAGE);
        }
        for (String k : List.of("commands", "not_understood", "tasks_started", "tasks_succeeded", "tasks_failed",
                "tasks_cancelled", "stop_reasons", "features")) {
            SUMMARY_KEYS.put(k, TelemetryCategory.FEATURE_OUTCOMES);
        }
        for (String k : List.of("log_lines_selected", "log_cut", "mod_warn_n", "mod_error_n", "unrelated_error_n",
                "crash_n", "crash_dupes_n", "redacted_n", "log_capture")) {
            SUMMARY_KEYS.put(k, TelemetryCategory.DIAGNOSTICS);
        }
    }

    /** One event with its selection priority (higher first). */
    public record Candidate(JsonObject event, int priority, @Nullable String fingerprint) {
        public String name() {
            return event.get("event").getAsString();
        }
    }

    private EventBuilder() {
    }

    /** The category an event needs as Send; null for {@code session_summary} (any Send category) or an unknown event. */
    public static @Nullable TelemetryCategory categoryOf(String event) {
        Spec s = SPECS.get(event);
        return s == null ? null : s.category();
    }

    public static boolean isKnown(String event) {
        return SPECS.containsKey(event);
    }

    /** A recorder/collector candidate as an envelope event, or null when its category is not Send or the event is unknown. */
    public static @Nullable Candidate fromCandidate(CandidateEvent ce, Map<TelemetryCategory, TelemetryMode> modes,
                                                    String kind) {
        Spec spec = SPECS.get(ce.event());
        if (spec == null || spec.category() == null || modes.get(spec.category()) != TelemetryMode.SEND
                || !spec.kinds().contains(kind)) {
            return null;
        }
        boolean exception = EXCEPTION.equals(ce.event());
        JsonObject props = new JsonObject();
        if (ce.properties() != null) {
            for (Map.Entry<String, JsonElement> p : ce.properties().entrySet()) {
                if (!spec.keys().contains(p.getKey())) {
                    continue;
                }
                if ("crash_kind".equals(p.getKey()) && !"crash".equals(kind)) {
                    continue;
                }
                props.add(p.getKey(), capStrings(p.getValue(), exception ? EXCEPTION_STRING_CAP : STRING_CAP));
            }
        }
        if (props.has("retrieval_locale") && modes.get(TelemetryCategory.LANGUAGE) != TelemetryMode.SEND) {
            props.addProperty("retrieval_locale", SummaryContributionRecord.UNAVAILABLE); // language data needs Language
        }
        String fp = null;
        if (exception && props.has("$exception_fingerprint") && props.get("$exception_fingerprint").isJsonPrimitive()) {
            fp = props.get("$exception_fingerprint").getAsString();
        }
        return new Candidate(event(ce.event(), ce.t(), props), exception && "crash".equals(kind)
                ? PRIORITY_CRASH : ce.priority(), fp);
    }

    /** {@code session_summary} from the summary member (plan 10.2); only properties whose category is Send. */
    public static @Nullable Candidate sessionSummary(JsonObject summary, Map<TelemetryCategory, TelemetryMode> modes,
                                                     Instant t, String kind) {
        if (!modes.containsValue(TelemetryMode.SEND) || !SESSION_KINDS.contains(kind)) {
            return null;
        }
        JsonObject flat = new JsonObject();
        copy(summary, flat, "duration_s", "duration_s");
        copy(summary, flat, "ended_by", "ended_by");
        copy(summary, flat, "mod_count", "mod_count");
        copy(summary, flat, "java_major", "java_major");
        copy(summary, flat, "os_family", "os_family");
        copy(summary, flat, "dropped_records", "dropped_records");
        JsonObject ai = obj(summary, "ai");
        if (ai != null) {
            copy(ai, flat, "calls", "ai_calls");
            copy(ai, flat, "ok", "ai_ok");
            copy(ai, flat, "failed", "ai_failed");
            copy(ai, flat, "timeout", "ai_timeout");
            JsonObject byClass = obj(ai, "by_class");
            if (byClass != null) {
                JsonObject out = new JsonObject();
                for (Map.Entry<String, JsonElement> c : byClass.entrySet()) {
                    if (c.getValue().isJsonObject() && out.size() < 5) {
                        JsonObject stats = new JsonObject();
                        for (String k : List.of("n", "ok", "p50_ms", "p95_ms")) {
                            copy(c.getValue().getAsJsonObject(), stats, k, k);
                        }
                        out.add(c.getKey(), stats);
                    }
                }
                flat.add("ai_by_class", out);
            }
            JsonArray byModel = arr(ai, "by_model");
            if (byModel != null) {
                JsonArray out = new JsonArray();
                for (JsonElement m : byModel) {
                    if (m.isJsonObject() && out.size() < 5) {
                        JsonObject o = new JsonObject();
                        for (String k : List.of("model", "n", "prompt_tokens", "completion_tokens")) {
                            copy(m.getAsJsonObject(), o, k, k);
                        }
                        out.add(capStrings(o, 128));
                    }
                }
                flat.add("ai_by_model", out);
            }
            copy(ai, flat, "embed", "ai_embed");
            copy(ai, flat, "usage_missing", "usage_missing");
            copy(ai, flat, "joules_balance_delta", "joules_balance_delta");
            copy(ai, flat, "joules_snapshot_n", "joules_snapshot_n");
        }
        JsonObject lang = obj(summary, "language");
        if (lang != null) {
            copy(lang, flat, "retrieval_locale", "retrieval_locale");
            copy(lang, flat, "locale_resolution", "locale_resolution");
            copy(lang, flat, "translation_missing_n", "translation_missing_n");
            JsonObject byLocale = obj(lang, "by_locale");
            String locale = lang.has("retrieval_locale") && lang.get("retrieval_locale").isJsonPrimitive()
                    ? lang.get("retrieval_locale").getAsString() : null;
            JsonObject current = byLocale == null || locale == null ? null : obj(byLocale, locale);
            if (current != null) {
                for (String k : List.of("understood", "low_confidence", "no_match", "clarifications", "pack_faults")) {
                    copy(current, flat, k, k);
                }
            }
        }
        JsonObject features = obj(summary, "features");
        if (features != null) {
            for (String k : List.of("commands", "not_understood", "tasks_started", "tasks_succeeded", "tasks_failed",
                    "tasks_cancelled", "stop_reasons")) {
                copy(features, flat, k, k);
            }
            JsonArray list = arr(features, "features");
            if (list != null) {
                JsonArray out = new JsonArray();
                for (JsonElement f : list) {
                    if (f.isJsonObject() && out.size() < 10) {
                        JsonObject o = new JsonObject();
                        copy(f.getAsJsonObject(), o, "name", "name");
                        copy(f.getAsJsonObject(), o, "n", "n");
                        out.add(o);
                    }
                }
                flat.add("features", out);
            }
        }
        JsonObject diag = obj(summary, "diagnostics");
        if (diag != null) {
            for (String k : List.of("log_lines_selected", "log_cut", "mod_warn_n", "mod_error_n", "unrelated_error_n",
                    "crash_n", "crash_dupes_n", "redacted_n", "log_capture")) {
                copy(diag, flat, k, k);
            }
        }
        JsonObject props = new JsonObject();
        for (Map.Entry<String, JsonElement> p : flat.entrySet()) {
            if (!SUMMARY_KEYS.containsKey(p.getKey())) {
                continue;
            }
            TelemetryCategory needs = SUMMARY_KEYS.get(p.getKey());
            if (needs == null || modes.get(needs) == TelemetryMode.SEND) {
                props.add(p.getKey(), capStrings(p.getValue(), STRING_CAP));
            }
        }
        return new Candidate(event("session_summary", t, props), PRIORITY_SUMMARY, null);
    }

    /** {@code unclean_exit} (recovered bundles only, and only when no crash report was found; plan 10.2). */
    public static @Nullable Candidate uncleanExit(long sessionDurationS, Instant t,
                                                  Map<TelemetryCategory, TelemetryMode> modes) {
        if (modes.get(TelemetryCategory.DIAGNOSTICS) != TelemetryMode.SEND) {
            return null;
        }
        JsonObject props = new JsonObject();
        props.addProperty("session_duration_s", Math.max(0, sessionDurationS));
        return new Candidate(event("unclean_exit", t, props), PRIORITY_UNCLEAN_EXIT, null);
    }

    /**
     * Applies the per-bundle caps: per-event maximum, then 18 non-exception events + 1 {@code $exception} for
     * session/recovered bundles, exactly one {@code $exception} for crash bundles; highest priority first, then
     * earliest. The result keeps the selected events in time order.
     */
    public static List<Candidate> select(List<Candidate> candidates, String kind) {
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingInt(Candidate::priority).reversed()
                .thenComparing(c -> c.event().get("t").getAsString()));
        Map<String, Integer> perEvent = new HashMap<>();
        int nonException = 0;
        int exceptions = 0;
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : sorted) {
            Spec spec = SPECS.get(c.name());
            if (spec == null || !spec.kinds().contains(kind)) {
                continue;
            }
            boolean exception = EXCEPTION.equals(c.name());
            if ("crash".equals(kind) && !exception) {
                continue;
            }
            int n = perEvent.getOrDefault(c.name(), 0);
            if (n >= spec.maxPerBundle()) {
                continue;
            }
            if (exception ? exceptions >= 1 : nonException >= MAX_NON_EXCEPTION) {
                continue;
            }
            if (out.size() >= MAX_EVENTS) {
                break;
            }
            perEvent.put(c.name(), n + 1);
            if (exception) {
                exceptions++;
            } else {
                nonException++;
            }
            out.add(c);
        }
        out.sort(Comparator.comparing(c -> c.event().get("t").getAsString()));
        return out;
    }

    private static JsonObject event(String name, Instant t, JsonObject props) {
        JsonObject e = new JsonObject();
        e.addProperty("event", name);
        e.addProperty("uuid", TelemetryIds.newUuid4());
        e.addProperty("t", TelemetryIds.formatInstant(t));
        e.add("properties", props);
        return e;
    }

    /** Copies a value; strings in it are cut to {@code cap} characters. */
    static JsonElement capStrings(JsonElement e, int cap) {
        if (e == null) {
            return com.google.gson.JsonNull.INSTANCE;
        }
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
            String s = e.getAsString();
            return s.length() > cap ? new JsonPrimitive(s.substring(0, cap)) : e;
        }
        if (e.isJsonArray()) {
            JsonArray a = new JsonArray();
            for (JsonElement c : e.getAsJsonArray()) {
                a.add(capStrings(c, cap));
            }
            return a;
        }
        if (e.isJsonObject()) {
            JsonObject o = new JsonObject();
            for (Map.Entry<String, JsonElement> c : e.getAsJsonObject().entrySet()) {
                o.add(c.getKey(), capStrings(c.getValue(), cap));
            }
            return o;
        }
        return e;
    }

    private static void copy(JsonObject from, JsonObject to, String fromKey, String toKey) {
        JsonElement e = from.get(fromKey);
        if (e != null) {
            to.add(toKey, e.deepCopy());
        }
    }

    private static @Nullable JsonObject obj(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static @Nullable JsonArray arr(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
    }
}
