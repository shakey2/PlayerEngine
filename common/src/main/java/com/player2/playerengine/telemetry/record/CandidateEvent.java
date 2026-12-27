package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;

import java.time.Instant;
import java.util.Set;
import java.util.Map;

/** A minimized event candidate; the final upload layer applies per-event caps. */
public record CandidateEvent(String event, Instant t, int priority, JsonObject properties) {
    private static final String EXCEPTION = "$exception";
    private static final Set<String> ALLOWED = Set.of(
            "ai_call_failed", "command_not_understood", "task_failed", "translation_missing",
            "log_error_summary", EXCEPTION);
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "ai_call_failed", Set.of("call_kind", "ai_task_class", "transport", "model", "outcome", "http_status", "latency_ms", "exception_class", "seq"),
            "command_not_understood", Set.of("retrieval_locale", "reason", "confidence_band", "command_family", "seq"),
            "task_failed", Set.of("task_type", "outcome", "stop_reason", "duration_s", "degradation_codes", "seq"),
            "translation_missing", Set.of("game_lang", "missing_n", "keys"),
            // Diagnostics events built by telemetry/collect (plan 10.2); nested shapes are checked by validNested.
            "log_error_summary", Set.of("mod_warn_n", "mod_error_n", "top_fingerprints", "cut"),
            EXCEPTION, Set.of("$exception_list", "$exception_fingerprint"));
    /** Only a crash {@code $exception} carries this key (plan 10.2). */
    private static final String CRASH_KIND = "crash_kind";
    private static final String UUID_PATTERN = "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final java.util.regex.Pattern UUID_ANYWHERE = java.util.regex.Pattern.compile(UUID_PATTERN);
    /** Bounds for the nested diagnostics values: depth below the property, nodes and string length (plan 11.2). */
    private static final int NESTED_DEPTH_MAX = 6;
    private static final int NESTED_NODES_MAX = 2000;
    private static final int NESTED_STRING_MAX = 512;

    public CandidateEvent {
        if (!ALLOWED.contains(event) || t == null || properties == null || !validProperties(event, properties)) {
            throw new IllegalArgumentException("invalid telemetry event candidate");
        }
        properties = properties.deepCopy();
    }

    @Override
    public JsonObject properties() {
        return properties.deepCopy();
    }

    private static boolean validProperties(String event, JsonObject properties) {
        Set<String> keys = properties.keySet();
        if (EXCEPTION.equals(event) && keys.contains(CRASH_KIND)) {
            Set<String> withoutCrashKind = new java.util.HashSet<>(keys);
            withoutCrashKind.remove(CRASH_KIND);
            if (!FIELDS.get(event).equals(withoutCrashKind)) return false;
        } else if (!FIELDS.get(event).equals(keys)) {
            return false;
        }
        for (Map.Entry<String, JsonElement> entry : properties.entrySet()) {
            JsonElement value = entry.getValue();
            if (value == null || value.isJsonNull()) continue;
            if ("top_fingerprints".equals(entry.getKey()) || "$exception_list".equals(entry.getKey())) {
                if (!value.isJsonArray() || !validNested(value, 0, new int[1])) return false;
            } else if ("keys".equals(entry.getKey()) || "degradation_codes".equals(entry.getKey())) {
                if (!value.isJsonArray()) return false;
                for (JsonElement item : value.getAsJsonArray()) {
                    if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) return false;
                    String text = item.getAsString();
                    if ("keys".equals(entry.getKey()) && !text.matches("[a-z0-9_.-]{1,128}")) return false;
                    if ("degradation_codes".equals(entry.getKey()) && !text.matches("[A-Z0-9_]{1,64}")) return false;
                }
            } else if (!value.isJsonPrimitive()) {
                return false;
            } else if (value.getAsJsonPrimitive().isString()) {
                String text = value.getAsString();
                if (text.length() > 128 || text.matches(UUID_PATTERN)) return false;
                if ("model".equals(entry.getKey()) && TelemetryRecordSupport.safeToken(text, 128) == null) return false;
            }
        }
        return true;
    }

    /**
     * A bounded nested diagnostics value. Any UUID inside refuses the event: the receiver refuses a whole envelope
     * that carries one in free text (400 {@code private_value}, plan 6.5 item 4), and the bundle must still upload.
     */
    private static boolean validNested(JsonElement value, int depth, int[] nodes) {
        if (depth > NESTED_DEPTH_MAX || ++nodes[0] > NESTED_NODES_MAX) return false;
        if (value == null || value.isJsonNull()) return true;
        if (value.isJsonArray()) {
            for (JsonElement item : value.getAsJsonArray()) {
                if (!validNested(item, depth + 1, nodes)) return false;
            }
            return true;
        }
        if (value.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) {
                if (!validNested(e.getValue(), depth + 1, nodes)) return false;
            }
            return true;
        }
        if (value.getAsJsonPrimitive().isString()) {
            String text = value.getAsString();
            return text.length() <= NESTED_STRING_MAX && !UUID_ANYWHERE.matcher(text).find();
        }
        return true;
    }
}
