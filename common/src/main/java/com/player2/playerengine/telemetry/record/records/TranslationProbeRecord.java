package com.player2.playerengine.telemetry.record.records;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecordSupport;

import java.time.Instant;
import java.util.List;

/** Count and bounded key sample from the client resource-language comparison. */
public final class TranslationProbeRecord implements TelemetryRecord {
    private final String locale;
    private final int missingCount;
    private final List<String> keys;
    private final Instant at;

    public TranslationProbeRecord(String locale, int missingCount, List<String> keys, Instant at) {
        this.locale = locale != null && locale.matches("[a-z]{2,3}_[a-z0-9]{2,4}") ? locale : null;
        this.missingCount = this.locale == null ? 0 : Math.max(0, missingCount);
        this.keys = this.locale == null || keys == null ? List.of() : keys.stream()
                .filter(key -> key != null && key.matches("[a-z0-9_.-]{1,128}"))
                .distinct().limit(50).toList();
        this.at = at == null ? Instant.now() : at;
    }

    @Override public TelemetryCategory category() { return TelemetryCategory.LANGUAGE; }
    @Override public String member() { return "summary"; }

    @Override public JsonObject toJson() {
        JsonObject json = new JsonObject();
        if (locale == null) return json;
        JsonObject language = new JsonObject();
        language.addProperty("translation_missing_n", missingCount);
        JsonArray missingKeys = new JsonArray();
        keys.forEach(missingKeys::add);
        language.add("translation_missing_keys", missingKeys);
        json.add("language", language);
        return json;
    }

    public CandidateEvent candidateEvent() {
        if (locale == null || missingCount <= 0) return null;
        JsonObject properties = new JsonObject();
        properties.addProperty("game_lang", locale);
        properties.addProperty("missing_n", missingCount);
        JsonArray sample = new JsonArray();
        keys.stream().limit(10).forEach(sample::add);
        properties.add("keys", sample);
        return new CandidateEvent("translation_missing", at, 40, properties);
    }

    public String locale() { return locale; }
    public int missingCount() { return missingCount; }
    public List<String> keys() { return keys; }
}
