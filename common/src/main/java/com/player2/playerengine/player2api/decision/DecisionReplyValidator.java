package com.player2.playerengine.player2api.decision;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Native choice validation; rejected answers may still carry authoritative billed input usage. */
public final class DecisionReplyValidator {
    public static final int MAX_RESPONSE_BYTES = 65536;
    public static final double EXACT_MASS_EPSILON = 1e-5;
    public static final double ROUNDED_MASS_EPSILON = 0.01000001;
    public static final double GRID_EPSILON = 1e-7;
    public static final double MAXIMUM_EPSILON = 1e-8;

    private DecisionReplyValidator() { }

    public sealed interface Result permits ValidReply, Rejected { }
    public record ValidReply(Map<String, Double> probabilities, String choice, String model,
                             int inputTokens, boolean modelMismatch) implements Result {
        public ValidReply { probabilities = Collections.unmodifiableMap(new LinkedHashMap<>(probabilities)); }
    }
    public record Rejected(DecisionOutcome code, Integer inputTokens) implements Result { }

    public static Result validate(DecisionRequestBuilder.Prepared request, String body) {
        if (body == null) return new Rejected(DecisionOutcome.JEV_SHAPE, null);
        return validate(request, body.getBytes(StandardCharsets.UTF_8));
    }

    /** The production check: the original response bytes, strictly decoded before any normalization. */
    public static Result validate(DecisionRequestBuilder.Prepared request, byte[] body) {
        if (body == null) return new Rejected(DecisionOutcome.JEV_SHAPE, null);
        // An over-limit body must never be parsed to extract usage.
        if (body.length > MAX_RESPONSE_BYTES) return new Rejected(DecisionOutcome.RESPONSE_TOO_LARGE, null);
        JsonObject tree = strictObject(body);
        return tree == null ? new Rejected(DecisionOutcome.JEV_SHAPE, null) : validateTree(request, tree);
    }

    /**
     * Validates the original reply bytes of attempt {@code attemptId}, then hands its financial evidence
     * ({@link #financialEvidence}) to {@code ledger} once. The relay sink gets the same evidence from the same bytes,
     * so whichever runs first settles the charge and the model-mismatch mark; the other is a no-op.
     */
    public static Result validateAndReconcile(DecisionRequestBuilder.Prepared request, byte[] body, String attemptId,
            DecisionLateReplySink ledger) {
        Result result = validate(request, body);
        ledger.reconcile(attemptId, financialEvidence(body));
        return result;
    }

    /**
     * Financial evidence of a 200 reply under the same strict rules as {@link #validate(DecisionRequestBuilder.Prepared,
     * byte[])}: over 65,536 bytes, invalid UTF-8, malformed or lenient JSON, duplicate members or a non-object give
     * no usage (the attempt stays unknown and charged). Otherwise the nonnegative integer {@code usage.input_tokens}
     * and the echoed {@code model} string (bounded), each null when absent or invalid.
     */
    public static LateRelayReply financialEvidence(byte[] body) {
        if (body == null || body.length > MAX_RESPONSE_BYTES) return LateRelayReply.UNKNOWN;
        JsonObject tree = strictObject(body);
        Integer usage = tree == null ? null : inputTokens(tree);
        if (usage == null) return LateRelayReply.UNKNOWN;
        JsonElement model = tree.get("model");
        return new LateRelayReply(usage, null, isString(model) ? LateRelayReply.boundedModel(model.getAsString()) : null);
    }

    /** For trees built in memory (self-tests): also bounds the object rendering. Production uses the byte path. */
    public static Result validate(DecisionRequestBuilder.Prepared request, JsonObject body) {
        if (body == null) return new Rejected(DecisionOutcome.JEV_SHAPE, null);
        if (DecisionRequestBuilder.jsonBytes(body).length > MAX_RESPONSE_BYTES) {
            return new Rejected(DecisionOutcome.RESPONSE_TOO_LARGE, null);
        }
        return validateTree(request, body);
    }

    private static JsonObject strictObject(byte[] body) {
        try {
            JsonElement parsed = DecisionEgressGuard.parse(body, MAX_RESPONSE_BYTES);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException malformed) { return null; }
    }

    private static Result validateTree(DecisionRequestBuilder.Prepared request, JsonObject body) {
        Integer usage = inputTokens(body);
        try {
            JsonObject usageObject = body.getAsJsonObject("usage");
            if (usage == null || usageObject == null || nonnegativeInteger(usageObject.get("output_tokens")) == null
                    || !isString(body.get("model")) || !body.has("answers") || !body.get("answers").isJsonObject()
                    || !body.getAsJsonObject("answers").has("command")
                    || !body.getAsJsonObject("answers").get("command").isJsonObject()) {
                return new Rejected(DecisionOutcome.JEV_SHAPE, usage);
            }
            JsonObject answer = body.getAsJsonObject("answers").getAsJsonObject("command");
            if (!answer.keySet().containsAll(Set.of("type", "choice", "confidence", "probabilities"))
                    || !isString(answer.get("type")) || !"choice".equals(answer.get("type").getAsString())) {
                return new Rejected(DecisionOutcome.JEV_ANSWER_KEYS, usage);
            }
            if (!isString(answer.get("choice")) || !request.offered().contains(answer.get("choice").getAsString())) {
                return new Rejected(DecisionOutcome.JEV_CHOICE, usage);
            }
            String choice = answer.get("choice").getAsString();
            JsonElement distribution = answer.get("probabilities");
            if (!distribution.isJsonObject() || !distribution.getAsJsonObject().keySet().equals(Set.copyOf(request.offered()))) {
                return new Rejected(DecisionOutcome.JEV_PROBABILITIES, usage);
            }
            Map<String, Double> probabilities = new LinkedHashMap<>();
            double sum = 0, max = 0;
            boolean grid = true;
            for (String option : request.offered()) {
                Double probability = unitNumber(distribution.getAsJsonObject().get(option));
                if (probability == null) return new Rejected(DecisionOutcome.JEV_PROBABILITIES, usage);
                probabilities.put(option, probability);
                sum += probability;
                max = Math.max(max, probability);
                grid &= Math.abs(100 * probability - Math.rint(100 * probability)) < GRID_EPSILON;
            }
            if (!(Math.abs(sum - 1) < EXACT_MASS_EPSILON
                    || grid && Math.abs(sum - 1) <= ROUNDED_MASS_EPSILON)) {
                return new Rejected(DecisionOutcome.JEV_PROBABILITIES, usage);
            }
            if (unitNumber(answer.get("confidence")) == null) return new Rejected(DecisionOutcome.JEV_CONFIDENCE, usage);
            if (probabilities.get(choice) + MAXIMUM_EPSILON < max) {
                return new Rejected(DecisionOutcome.JEV_CHOICE_PROBABILITY, usage);
            }
            String model = body.get("model").getAsString();
            return new ValidReply(probabilities, choice, model, usage, !request.model().equals(model));
        } catch (RuntimeException malformed) { return new Rejected(DecisionOutcome.JEV_SHAPE, usage); }
    }

    public static Integer inputTokens(JsonObject body) {
        try { return nonnegativeInteger(body.getAsJsonObject("usage").get("input_tokens")); }
        catch (RuntimeException malformed) { return null; }
    }

    private static Integer nonnegativeInteger(JsonElement value) {
        try {
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
            int result = value.getAsBigDecimal().intValueExact();
            return result >= 0 ? result : null;
        } catch (RuntimeException invalid) { return null; }
    }
    private static Double unitNumber(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        double result = value.getAsDouble();
        return Double.isFinite(result) && result >= 0 && result <= 1 ? (result == 0 ? 0.0 : result) : null;
    }
    private static boolean isString(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }
}
