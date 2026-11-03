package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Disk/console-only diagnostic for the model selected by a successful chat completion.
 *
 * <p>This observer deliberately sits after a transport call has returned. It never inspects the
 * request body or response choices/content, and every value originating in the response is bounded
 * and sanitized before it reaches the logger. A logging failure is swallowed so diagnostics cannot
 * change the API response or exception semantics.</p>
 */
public final class Player2ResponseModelLogger {
    public static final String CHAT_COMPLETIONS_ENDPOINT = "/v1/chat/completions";
    private static final String SPEC_CHAT_COMPLETIONS_ENDPOINT = "/chat/completions";
    static final int MAX_FIELD_LENGTH = 96;
    static final String MISSING_SENTINEL = "<missing>";
    static final String INVALID_SENTINEL = "<invalid>";
    /** Value of {@code feature=} / {@code suggested=} / {@code suggestionComputed=} when there is none. */
    static final String NONE_VALUE = "none";
    /** Routing values are validated ids (at most 128 UTF-8 bytes), so they are never cut at the 96 cap. */
    static final int MAX_ROUTING_FIELD_LENGTH = 128;

    private static final Logger LOGGER = LogManager.getLogger();

    /** Fixed transport labels; callers cannot inject arbitrary strings into the diagnostic line. */
    public enum Transport {
        DIRECT("direct"),
        STORED_TOKEN("stored-token"),
        DEDICATED_PROXY("dedicated-proxy"),
        UNKNOWN("unknown");

        private final String logValue;

        Transport(String logValue) {
            this.logValue = logValue;
        }

        public String logValue() {
            return logValue;
        }
    }

    private Player2ResponseModelLogger() {
    }

    /** Same as the routing-aware overload with no routing ({@code feature=none}). */
    public static void logSuccessfulResponse(String method, String endpoint,
            Map<String, JsonElement> response, long elapsedMs, Transport transport) {
        logSuccessfulResponse(method, endpoint, response, elapsedMs, transport, null);
    }

    /**
     * Logs one bounded INFO record when the completed request is the documented chat-completions
     * operation. Callers invoke this exactly once after their final transport response (including a
     * successful 402 retry) has been received.
     *
     * <p>{@code routing} is the routing actually on the request that produced {@code response}
     * ({@code Player2SendResult.routingUsed()}) on paths where this process attached the headers, or the
     * server-computed routing on {@link Transport#DEDICATED_PROXY}. {@code model=} always comes from the reply
     * only; the suggestion is printed in its own field and never as the model.
     */
    public static void logSuccessfulResponse(String method, String endpoint,
            Map<String, JsonElement> response, long elapsedMs, Transport transport,
            @Nullable ChatRequestRouting routing) {
        if (!isChatCompletionRequest(method, endpoint)) {
            return;
        }

        try {
            LOGGER.info("{}", formatResponseLine(response, elapsedMs, transport, routing));
        } catch (RuntimeException ignored) {
            // Diagnostics are best-effort and must never alter a usable response or its exception path.
        }
    }

    /**
     * The diagnostic line {@link #logSuccessfulResponse} writes. On {@link Transport#DEDICATED_PROXY} the
     * player's game attaches the headers and this server cannot see whether it did, so the suggestion is
     * labelled {@code suggestionComputed=}; every other transport labels it {@code suggested=}.
     */
    public static String formatResponseLine(Map<String, JsonElement> response, long elapsedMs,
            Transport transport, @Nullable ChatRequestRouting routing) {
        String model = extractBoundedString(response, "model");
        String id = extractBoundedString(response, "id");
        long boundedElapsedMs = boundElapsedMillis(elapsedMs);
        Transport safeTransport = transport == null ? Transport.UNKNOWN : transport;
        String feature = routing == null ? NONE_VALUE
                : sanitizeForLog(routing.featureKey(), NONE_VALUE, MAX_ROUTING_FIELD_LENGTH);
        String suggestion = routing == null ? NONE_VALUE
                : sanitizeForLog(routing.suggestedModel(), NONE_VALUE, MAX_ROUTING_FIELD_LENGTH);
        String suggestionLabel = safeTransport == Transport.DEDICATED_PROXY ? "suggestionComputed" : "suggested";
        return "Player2 chat completion response model=" + model + " id=" + id + " elapsedMs=" + boundedElapsedMs
                + " transport=" + safeTransport.logValue() + " feature=" + feature + " " + suggestionLabel + "="
                + suggestion;
    }

    /** Returns true only for the POST operation documented by the chat-completions schema. */
    static boolean isChatCompletionRequest(String method, String endpoint) {
        if (method == null || !"POST".equalsIgnoreCase(method) || endpoint == null) {
            return false;
        }
        return CHAT_COMPLETIONS_ENDPOINT.equals(endpoint) || SPEC_CHAT_COMPLETIONS_ENDPOINT.equals(endpoint);
    }

    /** Converts elapsed nanoseconds to a non-negative millisecond value for the diagnostic record. */
    public static long elapsedMillisSince(long startedNanos) {
        try {
            long elapsedNanos = System.nanoTime() - startedNanos;
            return elapsedNanos <= 0L ? 0L : TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    static long boundElapsedMillis(long elapsedMs) {
        return Math.max(0L, elapsedMs);
    }

    static String extractBoundedString(Map<String, JsonElement> response, String key) {
        if (response == null || key == null) {
            return MISSING_SENTINEL;
        }
        try {
            JsonElement value = response.get(key);
            if (value == null || value.isJsonNull()) {
                return MISSING_SENTINEL;
            }
            if (!value.isJsonPrimitive()) {
                return INVALID_SENTINEL;
            }
            JsonPrimitive primitive = value.getAsJsonPrimitive();
            if (!primitive.isString()) {
                return INVALID_SENTINEL;
            }
            return sanitizeForLog(primitive.getAsString(), MISSING_SENTINEL);
        } catch (RuntimeException ignored) {
            return INVALID_SENTINEL;
        }
    }

    static String sanitizeForLog(String value, String emptySentinel) {
        return sanitizeForLog(value, emptySentinel, MAX_FIELD_LENGTH);
    }

    static String sanitizeForLog(String value, String emptySentinel, int maxFieldLength) {
        if (value == null) {
            return emptySentinel;
        }

        StringBuilder sanitized = new StringBuilder(Math.min(value.length(), maxFieldLength));
        boolean truncated = false;
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            int consumedUnits = java.lang.Character.charCount(codePoint);
            if (isUnsafeLogCodePoint(codePoint)) {
                codePoint = ' ';
            }
            int outputUnits = java.lang.Character.charCount(codePoint);
            if (sanitized.length() + outputUnits > maxFieldLength) {
                truncated = true;
                break;
            }
            sanitized.appendCodePoint(codePoint);
            offset += consumedUnits;
        }

        String normalized = sanitized.toString().trim();
        if (normalized.isEmpty()) {
            return emptySentinel;
        }
        if (truncated) {
            int contentLimit = Math.max(1, maxFieldLength - 1);
            StringBuilder bounded = new StringBuilder(normalized);
            while (bounded.length() > contentLimit) {
                int lastCodePoint = bounded.codePointBefore(bounded.length());
                bounded.setLength(bounded.length() - java.lang.Character.charCount(lastCodePoint));
            }
            bounded.append('~');
            normalized = bounded.toString();
        }
        return normalized;
    }

    private static boolean isUnsafeLogCodePoint(int codePoint) {
        int type = java.lang.Character.getType(codePoint);
        return java.lang.Character.isISOControl(codePoint)
                || type == java.lang.Character.FORMAT
                || type == java.lang.Character.LINE_SEPARATOR
                || type == java.lang.Character.PARAGRAPH_SEPARATOR
                || type == java.lang.Character.SURROGATE;
    }
}
