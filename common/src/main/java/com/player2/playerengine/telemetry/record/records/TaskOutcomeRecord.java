package com.player2.playerengine.telemetry.record.records;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecordSupport;

import java.time.Instant;
import java.util.List;

/** F2 task/command terminal row. Free-form notes and error messages are never accepted. */
public final class TaskOutcomeRecord implements TelemetryRecord {
    private final String t;
    private final long seq;
    private final String taskType;
    private final String outcome;
    private final String stopReason;
    private final long durationSeconds;
    private final List<String> degradationCodes;

    public TaskOutcomeRecord(Instant at, long seq, String taskType, String outcome, String stopReason,
            long durationSeconds, List<String> degradationCodes) {
        this.t = TelemetryRecordSupport.instant(at);
        this.seq = Math.max(0, seq);
        String safeType = TelemetryRecordSupport.safeToken(taskType, 64);
        this.taskType = safeType != null && (safeType.matches("[a-z0-9_]{1,64}") || "Unknown".equals(safeType))
                ? safeType : "Unknown";
        this.outcome = oneOf(outcome, "finished", "cancelled", "error");
        this.stopReason = validStopReason(stopReason)
                && (("error".equals(this.outcome) && isErrorCode(stopReason))
                        || ("cancelled".equals(this.outcome) && isCancellationCode(stopReason)))
                ? stopReason : null;
        this.durationSeconds = Math.max(0L, durationSeconds);
        this.degradationCodes = degradationCodes == null ? List.of() : degradationCodes.stream()
                .filter(code -> TelemetryRecordSupport.safeToken(code, 64) != null)
                .filter(code -> code.matches("[A-Z0-9_]{1,64}"))
                .distinct().limit(5).toList();
    }

    @Override public TelemetryCategory category() { return TelemetryCategory.FEATURE_OUTCOMES; }
    @Override public String member() { return "failures"; }

    @Override public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("type", "task_outcome");
        json.addProperty("t", t);
        json.addProperty("seq", seq);
        json.addProperty("task_type", taskType);
        json.addProperty("outcome", outcome);
        if (stopReason == null) json.add("stop_reason", null); else json.addProperty("stop_reason", stopReason);
        json.addProperty("duration_s", durationSeconds);
        JsonArray codes = new JsonArray();
        degradationCodes.forEach(codes::add);
        json.add("degradation_codes", codes);
        return json;
    }

    public CandidateEvent candidateEvent() {
        if ("finished".equals(outcome)) return null;
        JsonObject properties = new JsonObject();
        properties.addProperty("task_type", taskType);
        properties.addProperty("outcome", outcome);
        if (stopReason == null) properties.add("stop_reason", null); else properties.addProperty("stop_reason", stopReason);
        properties.addProperty("duration_s", durationSeconds);
        JsonArray codes = new JsonArray();
        degradationCodes.forEach(codes::add);
        properties.add("degradation_codes", codes);
        properties.addProperty("seq", seq);
        return new CandidateEvent("task_failed", Instant.parse(t), 90, properties);
    }

    public String taskType() { return taskType; }
    public String outcome() { return outcome; }
    public String stopReason() { return stopReason; }

    private static String oneOf(String value, String... values) {
        for (String item : values) if (item.equals(value)) return item;
        return "error";
    }

    private static boolean validStopReason(String value) {
        if (value == null) return false;
        return switch (value) {
            case "RETRYABLE", "FATAL", "COMPENSATABLE", "USER_ACTION_REQUIRED", "CANCELLED_OPERATOR",
                    "CANCELLED_DISCONNECT", "CANCELLED_SUPERSEDED", "CANCELLED_SUPERSEDED_BY_SURVIVAL",
                    "CANCELLED_RESPAWN", "FOLLOWED_TARGET_GONE", "BUDGET_HARD_LIMIT",
                    "invalid_argument", "unknown_command", "no_suitable_site", "timeout", "rejected", "other" -> true;
            default -> false;
        };
    }

    private static boolean isErrorCode(String value) {
        return switch (value) {
            case "invalid_argument", "unknown_command", "no_suitable_site", "timeout", "rejected", "other" -> true;
            default -> false;
        };
    }

    private static boolean isCancellationCode(String value) {
        return value != null && !isErrorCode(value);
    }
}
