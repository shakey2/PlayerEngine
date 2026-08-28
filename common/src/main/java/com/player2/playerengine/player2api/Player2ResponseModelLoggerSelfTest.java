package com.player2.playerengine.player2api;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

/** Focused deterministic checks for chat-response filtering, extraction, and log-field safety. */
public final class Player2ResponseModelLoggerSelfTest {
    private Player2ResponseModelLoggerSelfTest() {
    }

    public static void main(String[] args) {
        endpointFiltering();
        extractionAndSentinels();
        sanitizationAndBounds();
        elapsedAndTransportSafety();
        System.out.println("Player2ResponseModelLoggerSelfTest: PASS");
    }

    private static void endpointFiltering() {
        require(Player2ResponseModelLogger.isChatCompletionRequest("POST", "/v1/chat/completions"),
                "versioned chat endpoint should log");
        require(Player2ResponseModelLogger.isChatCompletionRequest("post", "/chat/completions"),
                "spec-relative chat endpoint should log");
        require(!Player2ResponseModelLogger.isChatCompletionRequest("GET", "/v1/chat/completions"),
                "non-POST chat request should not log");
        require(!Player2ResponseModelLogger.isChatCompletionRequest("POST", "/v1/health"),
                "non-chat endpoint should not log");
        require(!Player2ResponseModelLogger.isChatCompletionRequest("POST", "/v1/chat/completions?stream=true"),
                "query-suffixed endpoint should not broaden the filter");
        require(!Player2ResponseModelLogger.isChatCompletionRequest(null, null),
                "null request should not log");
    }

    private static void extractionAndSentinels() {
        Map<String, com.google.gson.JsonElement> response = new HashMap<>();
        response.put("model", new com.google.gson.JsonPrimitive("gpt-safe"));
        response.put("id", new com.google.gson.JsonPrimitive("chat-123"));
        require("gpt-safe".equals(Player2ResponseModelLogger.extractBoundedString(response, "model")),
                "string model should be retained");
        require("chat-123".equals(Player2ResponseModelLogger.extractBoundedString(response, "id")),
                "string id should be retained");

        Map<String, com.google.gson.JsonElement> missing = new HashMap<>();
        require(Player2ResponseModelLogger.MISSING_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(missing, "model")),
                "missing model should use sentinel");

        response.put("model", JsonNull.INSTANCE);
        require(Player2ResponseModelLogger.MISSING_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(response, "model")),
                "JSON null model should use sentinel");

        JsonObject malformed = new JsonObject();
        malformed.addProperty("nested", true);
        response.put("model", malformed);
        require(Player2ResponseModelLogger.INVALID_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(response, "model")),
                "non-string model should use invalid sentinel");
        response.put("id", malformed);
        require(Player2ResponseModelLogger.INVALID_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(response, "id")),
                "non-string id should use invalid sentinel");
        response.put("model", new com.google.gson.JsonPrimitive("   "));
        require(Player2ResponseModelLogger.MISSING_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(response, "model")),
                "blank model should use missing sentinel");
        require(Player2ResponseModelLogger.MISSING_SENTINEL.equals(
                        Player2ResponseModelLogger.extractBoundedString(null, "model")),
                "null response should use bounded sentinel");
    }

    private static void sanitizationAndBounds() {
        String sanitized = Player2ResponseModelLogger.sanitizeForLog(" model\n\twith\u0000controls ", "<empty>");
        require("model  with controls".equals(sanitized), "control characters should become spaces");
        requireSafeLogString(sanitized, "basic control sanitization");

        String unsafeUnicode = "A\u202EB\u2066C\u2069D\u2028E\u2029F";
        String safeUnicode = Player2ResponseModelLogger.sanitizeForLog(unsafeUnicode, "<empty>");
        require("A B C D E F".equals(safeUnicode),
                "format and line/paragraph separator code points should become spaces");
        requireSafeLogString(safeUnicode, "format/separator sanitization");

        String isolatedSurrogates = new String(new char[] {'a', (char) 0xD800, 'b', (char) 0xDC00, 'c'});
        String sanitizedSurrogates = Player2ResponseModelLogger.sanitizeForLog(isolatedSurrogates, "<empty>");
        require("a b c".equals(sanitizedSurrogates), "isolated surrogate code units should become spaces");
        requireSafeLogString(sanitizedSurrogates, "isolated surrogate sanitization");

        String supplementary = "ok" + new String(java.lang.Character.toChars(0x1F600));
        String retainedSupplementary = Player2ResponseModelLogger.sanitizeForLog(supplementary, "<empty>");
        require(supplementary.equals(retainedSupplementary), "valid supplementary code point should be retained");
        requireSafeLogString(retainedSupplementary, "supplementary code point retention");

        String oversized = Player2ResponseModelLogger.sanitizeForLog(
                "x".repeat(Player2ResponseModelLogger.MAX_FIELD_LENGTH + 50), "<empty>");
        require(oversized.length() <= Player2ResponseModelLogger.MAX_FIELD_LENGTH,
                "external fields must be bounded");
        require(oversized.endsWith("~"), "bounded fields should carry a truncation marker");
        requireSafeLogString(oversized, "ASCII truncation");

        String emojiAtBoundary = "x".repeat(Player2ResponseModelLogger.MAX_FIELD_LENGTH - 2)
                + new String(java.lang.Character.toChars(0x1F600)) + "tail";
        String boundaryResult = Player2ResponseModelLogger.sanitizeForLog(emojiAtBoundary, "<empty>");
        require(boundaryResult.length() <= Player2ResponseModelLogger.MAX_FIELD_LENGTH,
                "supplementary truncation must stay within the UTF-16 cap");
        require(boundaryResult.endsWith("~"), "supplementary truncation should carry a marker");
        require(("x".repeat(Player2ResponseModelLogger.MAX_FIELD_LENGTH - 2) + "~").equals(boundaryResult),
                "truncation marker must not split a supplementary pair");
        requireSafeLogString(boundaryResult, "supplementary truncation boundary");

        String allControls = Player2ResponseModelLogger.sanitizeForLog("\r\n\t\u0000", "<empty>");
        require("<empty>".equals(allControls), "control-only field should use sentinel");
    }

    private static void requireSafeLogString(String value, String label) {
        for (int offset = 0; offset < value.length();) {
            char first = value.charAt(offset);
            require(!java.lang.Character.isLowSurrogate(first), label + " has an isolated low surrogate");
            if (java.lang.Character.isHighSurrogate(first)) {
                require(offset + 1 < value.length() && java.lang.Character.isLowSurrogate(value.charAt(offset + 1)),
                        label + " has an unpaired high surrogate");
            }
            int codePoint = value.codePointAt(offset);
            int type = java.lang.Character.getType(codePoint);
            require(!java.lang.Character.isISOControl(codePoint)
                            && type != java.lang.Character.FORMAT
                            && type != java.lang.Character.LINE_SEPARATOR
                            && type != java.lang.Character.PARAGRAPH_SEPARATOR
                            && type != java.lang.Character.SURROGATE,
                    label + " retains unsafe code point U+" + Integer.toHexString(codePoint));
            offset += java.lang.Character.charCount(codePoint);
        }
    }

    private static void elapsedAndTransportSafety() {
        require(Player2ResponseModelLogger.boundElapsedMillis(-1L) == 0L,
                "negative elapsed values should clamp to zero");
        require("unknown".equals(Player2ResponseModelLogger.Transport.UNKNOWN.logValue()),
                "null/unknown transport must remain fixed and bounded");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
