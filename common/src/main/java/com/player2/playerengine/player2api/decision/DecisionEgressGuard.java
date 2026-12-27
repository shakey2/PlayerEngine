package com.player2.playerengine.player2api.decision;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Closed request envelope. Text safety is a backstop; scoped typed collection establishes provenance. */
public final class DecisionEgressGuard {
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern SLOT = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,63}");
    private static final Pattern REGISTRY = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern UNSAFE = Pattern.compile(
            "(?im)(?:^|\\n)[ \\t]{0,32}(?:at\\s+[\\w.$]+\\([^\\n]*\\)|caused by:|suppressed:|"
            + "\\[?\\d{2}:\\d{2}:\\d{2}|\\d{4}-\\d{2}-\\d{2}[ T]|(?:system|assistant|developer)\\s*:)"
            + "|(?:\\b[\\w.$]{0,160}(?:Exception|Error)\\s*:)|command feedback|stack\\s*trace|"
            + "(?:authorization\\s*:|bearer\\s+|api[_ -]?key\\s*[:=]|password\\s*[:=]|secret\\s*[:=])"
            + "|https?://|(?:[a-z]:[\\\\/]|/home/|/users/|/var/)|\\.log\\b|```|<\\|[^>]*\\|>"
            + "|(?:ignore|override|disregard)\\s+(?:all\\s+)?(?:previous|system|developer)\\s+instructions");

    private DecisionEgressGuard() { }
    public record Check(boolean allowed, DecisionOutcome reason) { }

    public static Check check(DecisionRequestBuilder.Prepared prepared) {
        try {
            byte[] body = prepared.body();
            if (body.length > DecisionRequestBuilder.MAX_REQUEST_BYTES
                    || (body.length + 2L) / 3 > prepared.maxInputTokens()) {
                return new Check(false, DecisionOutcome.TOO_LARGE);
            }
            if (!DecisionRequestBuilder.digest(body).equals(prepared.sha256())) return invalid();
            JsonObject root = parse(body, DecisionRequestBuilder.MAX_REQUEST_BYTES).getAsJsonObject();
            if (!prepared.model().equals(string(root.get("model")))) return invalid();
            checkTree(root, prepared.offered(), prepared.format());
            return new Check(true, null);
        } catch (RuntimeException failure) { return invalid(); }
    }

    private static Check invalid() { return new Check(false, DecisionOutcome.INVALID_LOCAL); }

    static boolean identifier(String value) { return value != null && ID.matcher(value).matches(); }
    static boolean slotIdentifier(String value) { return value != null && SLOT.matcher(value).matches(); }
    static boolean safeText(String value, int maxCodePoints) {
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > maxCodePoints
                || UNSAFE.matcher(value).find()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) return false;
            } else if (Character.isLowSurrogate(c) || Character.isISOControl(c) && c != '\n' && c != '\t'
                    || Character.getType(c) == Character.FORMAT) return false;
        }
        return true;
    }

    static void checkTree(JsonObject root, List<String> offered, DecisionRequestBuilder.CriteriaFormat format) {
        keys(root, Set.of("model", "state", "questions"), Set.of("model", "state", "questions"));
        require(DecisionRequestBuilder.allowedModel(string(root.get("model"))));
        require(offered.size() >= 4 && offered.size() <= 255 && Set.copyOf(offered).size() == offered.size());
        require(offered.subList(offered.size() - 3, offered.size()).equals(DecisionRequestBuilder.CONTROLS));
        List<String> commands = offered.subList(0, offered.size() - 3);
        require(commands.equals(commands.stream().sorted().toList()) && commands.stream().allMatch(DecisionEgressGuard::identifier));
        JsonObject state = root.getAsJsonObject("state");
        keys(state, Set.of("schema", "player_message", "language", "companion", "exchanges", "recent_actions",
                        "target", "saved_waypoints"),
                Set.of("schema", "player_message", "language", "companion", "exchanges", "recent_actions"));
        require(DecisionFacts.SCHEMA_VERSION.equals(string(state.get("schema"))));
        require(safeText(string(state.get("player_message")), 500));
        require(string(state.get("language")).matches("[a-z]{2,3}_[a-z]{2,3}"));
        JsonObject companion = state.getAsJsonObject("companion");
        keys(companion, Set.of("busy", "current_command", "held_item", "task_item", "task_count", "target_type"),
                Set.of("busy", "current_command"));
        require(companion.get("busy").isJsonPrimitive() && companion.get("busy").getAsJsonPrimitive().isBoolean());
        if (!companion.get("current_command").isJsonNull()) require(identifier(string(companion.get("current_command"))));
        registry(companion, "held_item");
        registry(companion, "task_item");
        count(companion, "task_count");
        id(companion, "target_type");
        JsonArray exchanges = state.getAsJsonArray("exchanges");
        require(exchanges.size() <= 4);
        Set<String> seen = new java.util.HashSet<>();
        for (JsonElement value : exchanges) {
            JsonObject pair = value.getAsJsonObject();
            keys(pair, Set.of("player", "companion"), Set.of("player", "companion"));
            require(safeText(string(pair.get("player")), DecisionFactsCollector.MAX_EXCHANGE_TEXT)
                    && safeText(string(pair.get("companion")), DecisionFactsCollector.MAX_EXCHANGE_TEXT)
                    && !string(pair.get("player")).equals(string(state.get("player_message")))
                    && seen.add(pair.toString()));
        }
        JsonArray actions = state.getAsJsonArray("recent_actions");
        require(actions.size() <= 3);
        for (JsonElement value : actions) {
            JsonObject action = value.getAsJsonObject();
            keys(action, Set.of("command", "item", "count", "result"), Set.of("command", "result"));
            require(identifier(string(action.get("command"))));
            registry(action, "item");
            count(action, "count");
            DecisionFacts.ActionResult.valueOf(string(action.get("result")));
        }
        if (state.has("saved_waypoints")) checkWaypoints(state.get("saved_waypoints"));
        if (state.has("target")) {
            JsonObject target = state.getAsJsonObject("target");
            keys(target, Set.of("type", "items", "blocks", "container_kind", "waypoint_kind", "relative_position"), Set.of());
            int facts = 0;
            for (String key : List.of("type", "container_kind", "waypoint_kind")) {
                id(target, key);
                if (target.has(key)) facts++;
            }
            for (String key : List.of("items", "blocks")) if (target.has(key)) {
                JsonArray ids = target.getAsJsonArray(key);
                require(ids.size() <= 4);
                for (JsonElement value : ids) require(registryId(string(value)));
                facts += ids.size();
            }
            if (target.has("relative_position")) {
                DecisionFacts.RelativePosition.valueOf(string(target.get("relative_position")));
                facts++;
            }
            require(facts <= 4);
        }
        JsonObject questions = root.getAsJsonObject("questions");
        keys(questions, Set.of("command"), Set.of("command"));
        JsonObject question = questions.getAsJsonObject("command");
        keys(question, Set.of("type", "instructions", "criteria"), Set.of("type", "instructions", "criteria"));
        require("choice".equals(string(question.get("type")))
                && DecisionRequestBuilder.instructions(state.has("saved_waypoints")).equals(string(question.get("instructions"))));
        JsonObject criteria = question.getAsJsonObject("criteria");
        require(List.copyOf(criteria.keySet()).equals(offered));
        for (String name : offered) {
            JsonElement criterion = criteria.get(name);
            if (format == DecisionRequestBuilder.CriteriaFormat.STRING) {
                require(safeText(string(criterion), 49152));
            } else {
                JsonObject label = criterion.getAsJsonObject();
                Set<String> expected = commands.contains(name) ? Set.of("action", "scope", "slots", "not") : Set.of("action");
                keys(label, expected, expected);
                require(safeText(string(label.get("action")), DecisionRequestBuilder.MAX_REQUEST_BYTES));
                if (commands.contains(name)) {
                    require(safeText(string(label.get("scope")), DecisionRequestBuilder.MAX_REQUEST_BYTES));
                    for (JsonElement slot : label.getAsJsonArray("slots")) require(slotIdentifier(string(slot)));
                    for (JsonElement exclusion : label.getAsJsonArray("not")) require(safeText(string(exclusion), DecisionRequestBuilder.MAX_REQUEST_BYTES));
                }
            }
        }
    }

    private static void checkWaypoints(JsonElement value) {
        require(value.isJsonArray());
        JsonArray rows = value.getAsJsonArray();
        require(!rows.isEmpty() && rows.size() <= DecisionWaypoint.MAX_ROWS);
        for (JsonElement element : rows) {
            require(element.isJsonObject());
            JsonObject row = element.getAsJsonObject();
            keys(row, Set.of("kind", "items", "keyword_only"), Set.of("kind", "items"));
            String kind = string(row.get("kind"));
            require(java.util.Arrays.stream(DecisionWaypoint.Kind.values()).anyMatch(k -> k.name().equals(kind)));
            require(row.get("items").isJsonArray());
            JsonArray items = row.getAsJsonArray("items");
            require(items.size() <= DecisionWaypoint.MAX_ITEMS);
            for (JsonElement item : items) require(waypointItem(string(item)));
            if (row.has("keyword_only")) {
                JsonElement flag = row.get("keyword_only");
                require(flag.isJsonPrimitive() && flag.getAsJsonPrimitive().isBoolean() && flag.getAsBoolean()
                        && DecisionWaypoint.Kind.STORAGE.name().equals(kind) && items.isEmpty());
            }
        }
    }

    static boolean waypointItem(String value) {
        return value.length() <= DecisionWaypoint.MAX_ITEM_LENGTH && REGISTRY.matcher(value).matches()
                && safeText(value, DecisionWaypoint.MAX_ITEM_LENGTH);
    }

    private static boolean registryId(String value) { return value.length() <= 64 && REGISTRY.matcher(value).matches(); }
    private static void registry(JsonObject object, String key) { if (object.has(key)) require(registryId(string(object.get(key)))); }
    private static void id(JsonObject object, String key) { if (object.has(key)) require(identifier(string(object.get(key)))); }
    private static void count(JsonObject object, String key) {
        if (object.has(key)) {
            JsonElement value = object.get(key);
            require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber());
            int number = value.getAsBigDecimal().intValueExact();
            require(number > 0);
        }
    }
    static String string(JsonElement value) {
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString());
        return value.getAsString();
    }
    private static void keys(JsonObject object, Set<String> allowed, Set<String> required) {
        require(object != null && allowed.containsAll(object.keySet()) && object.keySet().containsAll(required));
    }
    private static void require(boolean condition) {
        if (!condition) throw new DecisionRequestBuilder.Refused(DecisionOutcome.INVALID_LOCAL);
    }

    /** Bounded strict UTF-8/JSON reader: rejects duplicate names, lenient JSON, trailing bytes and deep trees. */
    static JsonElement parse(byte[] bytes, int maxBytes) {
        if (bytes.length > maxBytes) throw new IllegalArgumentException("invalid_local");
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            try (JsonReader reader = new JsonReader(new StringReader(text))) {
                reader.setLenient(false);
                JsonElement result = read(reader, 0);
                if (reader.peek() != JsonToken.END_DOCUMENT) throw new IllegalArgumentException("invalid_local");
                return result;
            }
        } catch (IOException | RuntimeException failure) { throw new IllegalArgumentException("invalid_local"); }
    }

    private static JsonElement read(JsonReader reader, int depth) throws IOException {
        if (depth > 16) throw new IllegalArgumentException("invalid_local");
        switch (reader.peek()) {
            case BEGIN_OBJECT: {
                JsonObject result = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (result.has(key)) throw new IllegalArgumentException("invalid_local");
                    result.add(key, read(reader, depth + 1));
                }
                reader.endObject();
                return result;
            }
            case BEGIN_ARRAY: {
                JsonArray result = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) result.add(read(reader, depth + 1));
                reader.endArray();
                return result;
            }
            case STRING: return new JsonPrimitive(reader.nextString());
            case NUMBER: return new JsonPrimitive(new BigDecimal(reader.nextString()));
            case BOOLEAN: return new JsonPrimitive(reader.nextBoolean());
            case NULL: reader.nextNull(); return JsonNull.INSTANCE;
            default: throw new IllegalArgumentException("invalid_local");
        }
    }
}
