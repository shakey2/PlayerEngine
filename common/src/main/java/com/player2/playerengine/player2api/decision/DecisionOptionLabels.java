package com.player2.playerengine.player2api.decision;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import org.apache.logging.log4j.LogManager;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Complete command distinctions; never edits or grants authority to the retrieval contract. */
public final class DecisionOptionLabels {
    public static final String RESOURCE = "/data/playerengine/decisions/option-labels.json";
    private static final String CANONICAL = "/data/playerengine/command_retrieval/v2/canonical-intents.json";
    private final Map<String, Label> labels;
    private final String sha256;

    public record Label(String action, String scope, List<String> slots, List<String> exclusions) {
        public Label {
            if (action == null || action.isBlank() || scope == null || scope.isBlank()) {
                throw new IllegalArgumentException("invalid_local");
            }
            slots = List.copyOf(slots);
            exclusions = List.copyOf(exclusions);
            if (!DecisionEgressGuard.safeText(action, DecisionRequestBuilder.MAX_REQUEST_BYTES)
                    || !DecisionEgressGuard.safeText(scope, DecisionRequestBuilder.MAX_REQUEST_BYTES)
                    || slots.stream().anyMatch(s -> !DecisionEgressGuard.slotIdentifier(s))
                    || exclusions.stream().anyMatch(s -> !DecisionEgressGuard.safeText(s, DecisionRequestBuilder.MAX_REQUEST_BYTES))) {
                throw new IllegalArgumentException("invalid_local");
            }
        }

        JsonObject object() {
            JsonObject result = new JsonObject();
            result.addProperty("action", action);
            result.addProperty("scope", scope);
            result.add("slots", array(slots));
            result.add("not", array(exclusions));
            return result;
        }

        String text() {
            return action + ". Scope: " + scope + ". Slots: " + String.join(", ", slots)
                    + ". Not: " + String.join("; ", exclusions) + ".";
        }
    }

    public DecisionOptionLabels(Map<String, Label> labels) {
        Map<String, Label> ordered = new LinkedHashMap<>();
        labels.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            if (!DecisionEgressGuard.identifier(e.getKey()) || e.getValue() == null) {
                throw new IllegalArgumentException("invalid_local");
            }
            ordered.put(e.getKey(), e.getValue());
        });
        this.labels = Collections.unmodifiableMap(ordered);
        JsonObject identity = new JsonObject();
        ordered.forEach((id, label) -> identity.add(id, label.object()));
        sha256 = DecisionRequestBuilder.digest(DecisionRequestBuilder.jsonBytes(identity));
    }

    public Map<String, Label> all() { return labels; }
    public Label get(String id) { return labels.get(id); }
    public String sha256() { return sha256; }

    /** Source-order exclusions matter: the retrieval Intent accessor sorts them, so read its resource. */
    public static DecisionOptionLabels load() {
        try (InputStream canonical = DecisionOptionLabels.class.getResourceAsStream(CANONICAL);
             InputStream overrides = DecisionOptionLabels.class.getResourceAsStream(RESOURCE)) {
            if (canonical == null) throw new IllegalArgumentException("invalid_local");
            JsonObject source = DecisionEgressGuard.parse(canonical.readNBytes(512 * 1024 + 1), 512 * 1024)
                    .getAsJsonObject();
            Map<String, Label> result = new LinkedHashMap<>();
            for (JsonElement element : source.getAsJsonArray("commands")) {
                JsonObject row = element.getAsJsonObject();
                String id = row.get("commandId").getAsString();
                // Reuse the existing validated canonical identity, without changing its source-order lists.
                var intent = CanonicalCommandContracts.require(id);
                if (!intent.registrationClass().equals(row.get("registrationClass").getAsString())
                        || result.putIfAbsent(id, new Label(intent.canonicalAction(), intent.scope(),
                        strings(row.getAsJsonArray("canonicalSlots")), strings(row.getAsJsonArray("nonIntents")))) != null) {
                    throw new IllegalArgumentException("invalid_local");
                }
            }
            // A live continuation executor has a code-owned descriptor, intentionally no retrieval row.
            CanonicalCommandContracts.registeredNonRetrievable().forEach((id, descriptor) ->
                    result.put(id, new Label(descriptor.positiveIntent(), descriptor.consequence(),
                            List.copyOf(descriptor.slotValidators().keySet()), descriptor.nonIntents())));
            if (overrides != null) {
                JsonObject root = DecisionEgressGuard.parse(overrides.readNBytes(65537), 65536).getAsJsonObject();
                if (!root.keySet().equals(Set.of("version", "overrides"))
                        || !DecisionFacts.SCHEMA_VERSION.equals(root.get("version").getAsString())) {
                    throw new IllegalArgumentException("invalid_local");
                }
                boolean unknown = false;
                for (var entry : root.getAsJsonObject("overrides").entrySet()) {
                    Label old = result.get(entry.getKey());
                    if (old == null) { unknown = true; continue; }
                    JsonObject value = entry.getValue().getAsJsonObject();
                    if (!value.keySet().equals(Set.of("action", "scope"))) {
                        throw new IllegalArgumentException("invalid_local");
                    }
                    result.put(entry.getKey(), new Label(value.get("action").getAsString(),
                            value.get("scope").getAsString(), old.slots(), old.exclusions()));
                }
                if (unknown) LogManager.getLogger(DecisionOptionLabels.class).warn("decision_labels_unknown_override");
            }
            return new DecisionOptionLabels(result);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalArgumentException("invalid_local");
        }
    }

    static JsonArray array(List<String> values) {
        JsonArray array = new JsonArray();
        values.forEach(array::add);
        return array;
    }

    private static List<String> strings(JsonArray values) {
        return java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .map(value -> {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                        throw new IllegalArgumentException("invalid_local");
                    }
                    return value.getAsString();
                }).toList();
    }
}
