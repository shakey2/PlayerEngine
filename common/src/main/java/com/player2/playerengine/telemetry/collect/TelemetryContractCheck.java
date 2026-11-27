package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Self-test helper: checks an event's properties against {@code telemetry-contract/events-allowlist.json} (the frozen
 * contract copy in the test resources) with the subset of JSON Schema that file uses: {@code type}, {@code enum},
 * {@code const}, {@code pattern}, {@code minimum}, {@code maxLength}, {@code minItems}, {@code maxItems},
 * {@code items}, {@code properties}, {@code required} and {@code additionalProperties:false}. Unknown event properties
 * fail. It is independent of the record package's own validation, so the collector's event shapes are proven against
 * the contract itself.
 */
final class TelemetryContractCheck {

    private static JsonObject allowlist;

    private TelemetryContractCheck() {
    }

    private static synchronized JsonObject allowlist() {
        if (allowlist == null) {
            try (java.io.InputStream in = TelemetryContractCheck.class.getClassLoader()
                    .getResourceAsStream("telemetry-contract/events-allowlist.json")) {
                TelemetrySelfTestSupport.require(in != null, "telemetry-contract/events-allowlist.json is missing from the test classpath");
                allowlist = JsonParser.parseString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                        .getAsJsonObject();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
        return allowlist;
    }

    /** Errors of {@code properties} against the contract's schema of {@code event}; empty when it conforms. */
    static List<String> validateEvent(String event, JsonObject properties) {
        JsonObject spec = allowlist().getAsJsonObject("events").getAsJsonObject(event);
        List<String> errors = new ArrayList<>();
        if (spec == null) {
            errors.add("event not in the contract: " + event);
            return errors;
        }
        JsonObject props = spec.getAsJsonObject("properties");
        for (var e : properties.entrySet()) {
            JsonElement schema = props.get(e.getKey());
            if (schema == null) {
                errors.add("property not in the contract: " + event + "." + e.getKey());
            } else {
                validate(e.getValue(), schema.getAsJsonObject(), event + "." + e.getKey(), errors);
            }
        }
        return errors;
    }

    static void validate(JsonElement v, JsonObject schema, String path, List<String> errors) {
        if (schema.has("type") && !typeMatches(v, schema.get("type"))) {
            errors.add(path + ": wrong type " + v);
            return;
        }
        if (schema.has("const") && !schema.get("const").equals(v)) {
            errors.add(path + ": not the constant " + schema.get("const"));
        }
        if (schema.has("enum")) {
            boolean ok = false;
            for (JsonElement e : schema.getAsJsonArray("enum")) {
                ok |= e.equals(v);
            }
            if (!ok) {
                errors.add(path + ": not in the enum: " + v);
            }
        }
        if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
            String s = v.getAsString();
            if (schema.has("maxLength") && s.length() > schema.get("maxLength").getAsInt()) {
                errors.add(path + ": longer than " + schema.get("maxLength") + ": " + s.length());
            }
            if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").getAsString()).matcher(s).find()) {
                errors.add(path + ": does not match " + schema.get("pattern") + ": " + s);
            }
        }
        if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && schema.has("minimum")
                && v.getAsDouble() < schema.get("minimum").getAsDouble()) {
            errors.add(path + ": below the minimum: " + v);
        }
        if (v.isJsonArray()) {
            JsonArray a = v.getAsJsonArray();
            if (schema.has("maxItems") && a.size() > schema.get("maxItems").getAsInt()) {
                errors.add(path + ": more than " + schema.get("maxItems") + " items: " + a.size());
            }
            if (schema.has("minItems") && a.size() < schema.get("minItems").getAsInt()) {
                errors.add(path + ": fewer than " + schema.get("minItems") + " items");
            }
            if (schema.has("items")) {
                for (int i = 0; i < a.size(); i++) {
                    validate(a.get(i), schema.getAsJsonObject("items"), path + "[" + i + "]", errors);
                }
            }
        }
        if (v.isJsonObject()) {
            JsonObject o = v.getAsJsonObject();
            JsonObject props = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
            if (schema.has("required")) {
                for (JsonElement r : schema.getAsJsonArray("required")) {
                    if (!o.has(r.getAsString())) {
                        errors.add(path + ": missing " + r.getAsString());
                    }
                }
            }
            for (var e : o.entrySet()) {
                if (props.has(e.getKey())) {
                    validate(e.getValue(), props.getAsJsonObject(e.getKey()), path + "." + e.getKey(), errors);
                } else if (schema.has("additionalProperties") && schema.get("additionalProperties").isJsonPrimitive()
                        && !schema.get("additionalProperties").getAsBoolean()) {
                    errors.add(path + ": unexpected property " + e.getKey());
                } else if (schema.has("additionalProperties") && schema.get("additionalProperties").isJsonObject()) {
                    validate(e.getValue(), schema.getAsJsonObject("additionalProperties"), path + "." + e.getKey(), errors);
                }
            }
        }
    }

    private static boolean typeMatches(JsonElement v, JsonElement type) {
        if (type.isJsonArray()) {
            for (JsonElement t : type.getAsJsonArray()) {
                if (typeMatches(v, t)) {
                    return true;
                }
            }
            return false;
        }
        return switch (type.getAsString()) {
            case "object" -> v.isJsonObject();
            case "array" -> v.isJsonArray();
            case "string" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isString();
            case "boolean" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean();
            case "null" -> v.isJsonNull();
            case "integer" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()
                    && v.getAsDouble() == Math.rint(v.getAsDouble());
            case "number" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber();
            default -> true;
        };
    }
}
