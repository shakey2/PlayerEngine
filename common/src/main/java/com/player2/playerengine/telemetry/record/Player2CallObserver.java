package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.player2api.Player2ResponseModelLogger;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.HttpApiException;
import com.player2.playerengine.telemetry.record.records.AiCallRecord;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.Map;

/** Observes only the endpoint result metadata; request/response text and headers are never inspected. */
public final class Player2CallObserver {
    private Player2CallObserver() {
    }

    public static void onCall(String method, String endpoint, Player2ResponseModelLogger.Transport transport,
            ChatRequestRouting routing, long startedNanos, Map<String, JsonElement> response, Throwable throwable) {
        try {
            if (!isObservedEndpoint(method, endpoint)) return;
            TelemetryCallContext.State context = TelemetryCallContext.current();
            String kind = context != null && context.kind() == TelemetryCallContext.CallKind.EMBEDDING
                    || "/v1/embeddings".equals(endpoint) || "/embeddings".equals(endpoint)
                    ? "embedding" : "chat";
            String taskClass = context == null || context.taskClass() == null ? null : context.taskClass().name();
            String feature = context != null && context.feature() != null ? context.feature().name() : null;
            Map<String, JsonElement> safeResponse = response;
            Integer status = statusCode(throwable);
            String outcome = outcome(throwable, status);
            JsonElement modelValue = value(safeResponse, "model");
            String model = string(modelValue);
            JsonElement usageValue = value(safeResponse, "usage");
            Integer prompt = integer(usageValue, "prompt_tokens");
            Integer completion = integer(usageValue, "completion_tokens");
            Integer total = integer(usageValue, "total_tokens");
            boolean usageAvailable = prompt != null || completion != null || total != null;
            Boolean jsonMode = "embedding".equals(kind) ? null
                    : context != null && context.taskClass() != null
                    ? context.taskClass() == com.player2.playerengine.player2api.AiTaskClass.DECISION : null;
            String transportName = switch (transport == null ? Player2ResponseModelLogger.Transport.UNKNOWN : transport) {
                case DIRECT -> "direct";
                case STORED_TOKEN -> "stored_token";
                case DEDICATED_PROXY -> "dedicated_proxy";
                case UNKNOWN -> "direct";
            };
            String exceptionName = throwable == null ? null : throwable.getClass().getSimpleName();
            AiCallRecord record = new AiCallRecord(Instant.now(), TelemetryRecordSupport.nextSequence(), kind,
                    taskClass, feature, transportName, model, prompt, completion, total, usageAvailable,
                    elapsedMillis(startedNanos), outcome, status, exceptionName, jsonMode);
            TelemetryRecorder.record(context == null ? null : context.subjectUuid(), record);
        } catch (Throwable ignored) {
            // Observation must never alter request behavior, including on malformed provider metadata.
        }
    }

    private static boolean isObservedEndpoint(String method, String endpoint) {
        if (method == null || !"POST".equalsIgnoreCase(method) || endpoint == null) return false;
        return "/v1/chat/completions".equals(endpoint) || "/chat/completions".equals(endpoint)
                || "/v1/embeddings".equals(endpoint) || "/embeddings".equals(endpoint);
    }

    private static long elapsedMillis(long startedNanos) {
        long elapsed = System.nanoTime() - startedNanos;
        return elapsed <= 0 ? 0 : Math.min(3_600_000L, elapsed / 1_000_000L);
    }

    private static Integer statusCode(Throwable throwable) {
        Throwable current = throwable;
        for (int i = 0; current != null && i < 4; i++, current = current.getCause()) {
            if (current instanceof HttpApiException http) return http.getStatusCode();
        }
        return null;
    }

    private static String outcome(Throwable throwable, Integer status) {
        if (throwable == null) return "ok";
        if (status != null) return status >= 500 ? "http_5xx" : "http_4xx";
        for (Throwable current = throwable, next; current != null; current = next) {
            if (current instanceof SocketTimeoutException || isHttpClientTimeout(current)) return "timeout";
            next = current.getCause();
        }
        if (throwable instanceof IOException) return "io_error";
        return "exception";
    }

    /**
     * {@code java.net.http.HttpTimeoutException} and its subclass, matched by name so this class never links against
     * {@code java.net.http} (not proven resolvable on a Forge/NeoForge launch, ZAR-643).
     */
    private static boolean isHttpClientTimeout(Throwable t) {
        for (Class<?> c = t.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if ("java.net.http.HttpTimeoutException".equals(c.getName())) return true;
        }
        return false;
    }

    private static JsonElement value(Map<String, JsonElement> response, String key) {
        if (response == null) return null;
        return response.get(key);
    }

    private static String string(JsonElement value) {
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return null;
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        return primitive.isString() ? primitive.getAsString() : null;
    }

    private static Integer integer(JsonElement parent, String key) {
        if (parent == null || !parent.isJsonObject()) return null;
        JsonObject object = parent.getAsJsonObject();
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive()) return null;
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (!primitive.isNumber()) return null;
        try {
            int parsed = primitive.getAsInt();
            return parsed < 0 ? null : parsed;
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
