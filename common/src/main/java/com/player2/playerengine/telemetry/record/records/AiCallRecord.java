package com.player2.playerengine.telemetry.record.records;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecordSupport;
import com.player2.playerengine.telemetry.record.CandidateEvent;

import java.time.Instant;

/** Frozen tel-ai-call/1 member row. */
public final class AiCallRecord implements TelemetryRecord {
    private final String t;
    private final long seq;
    private final String callKind;
    private final String taskClass;
    private final String feature;
    private final String transport;
    private final String model;
    private final Integer promptTokens;
    private final Integer completionTokens;
    private final Integer totalTokens;
    private final boolean usageAvailable;
    private final long latencyMs;
    private final String outcome;
    private final Integer httpStatus;
    private final String exceptionClass;
    private final Boolean jsonMode;

    public AiCallRecord(Instant at, long seq, String callKind, String taskClass, String feature, String transport,
            String model, Integer promptTokens, Integer completionTokens, Integer totalTokens, boolean usageAvailable,
            long latencyMs, String outcome, Integer httpStatus, String exceptionClass, Boolean jsonMode) {
        this.t = TelemetryRecordSupport.instant(at);
        this.seq = Math.max(0, seq);
        this.callKind = "embedding".equals(callKind) ? "embedding" : "chat";
        this.taskClass = "embedding".equals(this.callKind) ? null
                : enumValue(taskClass, "RETRIEVAL", "RERANKING", "SUMMARIZATION", "PLANNING", "DECISION");
        this.feature = TelemetryRecordSupport.safeToken(feature, 64);
        this.transport = enumValue(transport, "direct", "stored_token", "dedicated_proxy");
        this.model = safeModel(model);
        this.promptTokens = nonNegative(promptTokens);
        this.completionTokens = nonNegative(completionTokens);
        this.totalTokens = nonNegative(totalTokens);
        this.usageAvailable = usageAvailable;
        this.latencyMs = Math.min(3_600_000L, Math.max(0L, latencyMs));
        this.outcome = enumValue(outcome, "ok", "http_4xx", "http_5xx", "timeout", "io_error", "budget_refused", "exception");
        this.httpStatus = httpStatus != null && httpStatus >= 100 && httpStatus <= 599 ? httpStatus : null;
        this.exceptionClass = TelemetryRecordSupport.safeToken(exceptionClass, 64);
        this.jsonMode = jsonMode;
    }

    @Override public TelemetryCategory category() { return TelemetryCategory.AI_USAGE; }
    @Override public String member() { return "ai_calls"; }

    @Override public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("t", t);
        json.addProperty("seq", seq);
        json.addProperty("call_kind", callKind);
        TelemetryRecordSupport.addNullable(json, "ai_task_class", taskClass);
        TelemetryRecordSupport.addNullable(json, "feature", feature);
        json.addProperty("transport", transport);
        TelemetryRecordSupport.addNullable(json, "model", model);
        TelemetryRecordSupport.addNullable(json, "prompt_tokens", promptTokens);
        TelemetryRecordSupport.addNullable(json, "completion_tokens", completionTokens);
        TelemetryRecordSupport.addNullable(json, "total_tokens", totalTokens);
        json.addProperty("usage_available", usageAvailable);
        json.addProperty("latency_ms", latencyMs);
        json.addProperty("outcome", outcome);
        TelemetryRecordSupport.addNullable(json, "http_status", httpStatus);
        TelemetryRecordSupport.addNullable(json, "exception_class", exceptionClass);
        if (jsonMode == null) json.add("json_mode", null); else json.addProperty("json_mode", jsonMode);
        return json;
    }

    public String outcome() { return outcome; }
    public String callKind() { return callKind; }
    public String taskClass() { return taskClass; }
    public String model() { return model; }
    public Integer promptTokens() { return promptTokens; }
    public Integer completionTokens() { return completionTokens; }
    public Integer totalTokens() { return totalTokens; }
    public boolean usageAvailable() { return usageAvailable; }
    public long latencyMs() { return latencyMs; }

    public CandidateEvent candidateEvent() {
        if ("ok".equals(outcome)) return null;
        JsonObject properties = new JsonObject();
        properties.addProperty("call_kind", callKind);
        TelemetryRecordSupport.addNullable(properties, "ai_task_class", taskClass);
        properties.addProperty("transport", transport);
        TelemetryRecordSupport.addNullable(properties, "model", model);
        properties.addProperty("outcome", outcome);
        TelemetryRecordSupport.addNullable(properties, "http_status", httpStatus);
        properties.addProperty("latency_ms", latencyMs);
        TelemetryRecordSupport.addNullable(properties, "exception_class", exceptionClass);
        properties.addProperty("seq", seq);
        return new CandidateEvent("ai_call_failed", Instant.parse(t), 100, properties);
    }

    private static Integer nonNegative(Integer value) { return value == null || value < 0 ? null : value; }
    private static String safeModel(String value) {
        String safe = TelemetryRecordSupport.safeToken(value, 128);
        if (safe == null || safe.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return null;
        return safe;
    }
    private static String enumValue(String value, String... accepted) {
        for (String candidate : accepted) if (candidate.equals(value)) return candidate;
        return accepted[accepted.length - 1];
    }
}
