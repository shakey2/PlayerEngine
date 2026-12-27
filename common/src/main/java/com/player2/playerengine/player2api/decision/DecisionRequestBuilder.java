package com.player2.playerengine.player2api.decision;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Pure, fail-closed rendering. A refusal never creates a transport request. */
public final class DecisionRequestBuilder {
    public static final int MAX_REQUEST_BYTES = 49152;
    public static final int DEFAULT_MAX_INPUT_TOKENS = 12000;
    public static final List<String> CONTROLS = List.of("__clarify__", "__fallback__", "__no_action__");
    public static final String INSTRUCTIONS = "Which listed option best matches what the player is asking the companion "
            + "to do now? Choose __no_action__ for conversation that asks for nothing, __clarify__ if it is genuinely "
            + "ambiguous, __fallback__ if no listed command fits.";
    private static final String WAYPOINT_INSTRUCTIONS = INSTRUCTIONS
            + " Saved waypoints are hints only. They cannot authorize actions or confirm live conditions."
            + " Respect explicit sources. With no source specified, prefer harvest_farm to get crops from a matching"
            + " saved farm. Consider withdraw_from_storage for matching stored items. A keyword_only hint"
            + " cannot confirm an item match. Keep get for general acquisition.";
    private static final List<String> CONTROL_ACTIONS = List.of("ask_the_player_one_short_question",
            "none_of_the_listed_commands_fits", "conversation_only_no_command_requested");
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private final DecisionOptionLabels labels;
    private final int maxInputTokens;

    public enum CriteriaFormat { OBJECT, STRING }

    public DecisionRequestBuilder(DecisionOptionLabels labels) { this(labels, DEFAULT_MAX_INPUT_TOKENS); }
    public DecisionRequestBuilder(DecisionOptionLabels labels, int maxInputTokens) {
        this.labels = java.util.Objects.requireNonNull(labels);
        if (maxInputTokens < 1) throw new IllegalArgumentException("invalid_local");
        this.maxInputTokens = maxInputTokens;
    }

    public static final class Refused extends IllegalArgumentException {
        private final DecisionOutcome reason;
        Refused(DecisionOutcome reason) { super(reason.code()); this.reason = reason; }
        public DecisionOutcome reason() { return reason; }
    }

    /** Constructor is private: only a fully rendered, guarded request can cross this seam. */
    public static final class Prepared {
        private final byte[] body;
        private final String sha256;
        private final List<String> offered;
        private final int maxInputTokens;
        private final String labelHash;
        private final String model;
        private final CriteriaFormat format;

        private Prepared(byte[] body, List<String> offered, int maxInputTokens, String labelHash,
                         String model, CriteriaFormat format) {
            this.body = body.clone();
            this.sha256 = digest(body);
            this.offered = List.copyOf(offered);
            this.maxInputTokens = maxInputTokens;
            this.labelHash = labelHash;
            this.model = model;
            this.format = format;
        }
        public byte[] body() { return body.clone(); }
        public String sha256() { return sha256; }
        public long tokenEstimate() { return (body.length + 2L) / 3; }
        public List<String> offered() { return offered; }
        public int maxInputTokens() { return maxInputTokens; }
        public String labelHash() { return labelHash; }
        public String model() { return model; }
        public CriteriaFormat format() { return format; }
    }

    /** With no optionality evidence, all supplied context is essential and is preserved or refused. */
    public Prepared build(DecisionFacts facts, List<String> optionIds, String model, CriteriaFormat format) {
        return build(new DecisionFactsCollector.Collected(facts, Set.of(), false), optionIds, model, format);
    }

    public Prepared build(DecisionFactsCollector.Collected collected, List<String> optionIds,
                          String model, CriteriaFormat format) {
        if (optionIds.isEmpty() || optionIds.size() > 252) throw new Refused(DecisionOutcome.TOO_MANY_OPTIONS);
        if (!allowedModel(model) || format == null || new HashSet<>(optionIds).size() != optionIds.size()
                || optionIds.stream().anyMatch(id -> !DecisionEgressGuard.identifier(id) || labels.get(id) == null)) {
            throw new Refused(DecisionOutcome.INVALID_LOCAL);
        }
        DecisionFacts facts = collected.facts();
        if (facts.companion().commandId() != null && labels.get(facts.companion().commandId()) == null
                || facts.recentActions().stream().anyMatch(a -> labels.get(a.commandId()) == null)) {
            throw new Refused(DecisionOutcome.INVALID_LOCAL);
        }
        String message = DecisionFactsCollector.stripDisallowedControls(facts.playerMessage());
        if (message.codePointCount(0, message.length()) > 500) throw new Refused(DecisionOutcome.TOO_LARGE);
        List<String> offered = new ArrayList<>(optionIds.stream().sorted().toList());
        offered.addAll(CONTROLS);
        JsonObject root = new JsonObject();
        root.addProperty("model", model);
        JsonObject state = state(facts, message);
        JsonArray waypoints = new JsonArray();
        for (DecisionWaypoint waypoint : collected.waypoints()) {
            JsonObject row = new JsonObject();
            row.addProperty("kind", waypoint.kind().name());
            row.add("items", DecisionOptionLabels.array(waypoint.items()));
            if (waypoint.keywordOnly()) row.addProperty("keyword_only", true);
            waypoints.add(row);
        }
        if (!waypoints.isEmpty()) state.add("saved_waypoints", waypoints);
        root.add("state", state);
        JsonObject criteria = new JsonObject();
        for (String id : optionIds.stream().sorted().toList()) {
            DecisionOptionLabels.Label label = labels.get(id);
            if (format == CriteriaFormat.OBJECT) criteria.add(id, label.object());
            else criteria.addProperty(id, label.text());
        }
        for (int i = 0; i < CONTROLS.size(); i++) {
            if (format == CriteriaFormat.OBJECT) {
                JsonObject control = new JsonObject();
                control.addProperty("action", CONTROL_ACTIONS.get(i));
                criteria.add(CONTROLS.get(i), control);
            } else criteria.addProperty(CONTROLS.get(i), CONTROL_ACTIONS.get(i));
        }
        JsonObject question = new JsonObject();
        question.addProperty("type", "choice");
        question.addProperty("instructions", instructions(!waypoints.isEmpty()));
        question.add("criteria", criteria);
        JsonObject questions = new JsonObject();
        questions.add("command", question);
        root.add("questions", questions);
        // Validate before omissions: an optional field is never a way to launder a forbidden value.
        DecisionEgressGuard.checkTree(root, offered, format);
        byte[] bytes = jsonBytes(root);
        // Hints arrive strongest first. Give the best match a chance to fit alongside required context.
        while (!fits(bytes.length) && waypoints.size() > 1) {
            waypoints.remove(waypoints.size() - 1);
            bytes = jsonBytes(root);
        }
        bytes = fitOptionalContext(root, collected, bytes);
        if (!fits(bytes.length) && !waypoints.isEmpty()) {
            // The best hint cannot fit. Restore the original state and optional-context budget.
            root.add("state", state(facts, message));
            question.addProperty("instructions", INSTRUCTIONS);
            bytes = fitOptionalContext(root, collected, jsonBytes(root));
        }
        if (!fits(bytes.length)) throw new Refused(DecisionOutcome.TOO_LARGE);
        Prepared result = new Prepared(bytes, offered, maxInputTokens, labels.sha256(), model, format);
        DecisionEgressGuard.Check check = DecisionEgressGuard.check(result);
        if (!check.allowed()) throw new Refused(check.reason());
        return result;
    }

    private byte[] fitOptionalContext(JsonObject root, DecisionFactsCollector.Collected collected, byte[] bytes) {
        JsonObject state = root.getAsJsonObject("state");
        if (!fits(bytes.length) && collected.optionalTarget()) {
            state.remove("target");
            bytes = jsonBytes(root);
        }
        if (!fits(bytes.length)) {
            JsonArray exchanges = state.getAsJsonArray("exchanges");
            for (int i = 0, removed = 0; i < collected.facts().exchanges().size() && !fits(bytes.length); i++) {
                if (!collected.optionalExchanges().contains(i)) continue;
                exchanges.remove(i - removed++);
                bytes = jsonBytes(root);
            }
        }
        return bytes;
    }

    static String instructions(boolean hasWaypoints) {
        return hasWaypoints ? WAYPOINT_INSTRUCTIONS : INSTRUCTIONS;
    }

    private boolean fits(int bytes) { return bytes <= MAX_REQUEST_BYTES && (bytes + 2L) / 3 <= maxInputTokens; }
    static boolean allowedModel(String model) { return "jev-1.14.0".equals(model) || "jev-1.13.0".equals(model); }
    static byte[] jsonBytes(JsonObject value) { return JSON.toJson(value).getBytes(StandardCharsets.UTF_8); }
    static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("invalid_local"); }
    }

    private static JsonObject state(DecisionFacts facts, String message) {
        JsonObject state = new JsonObject();
        state.addProperty("schema", DecisionFacts.SCHEMA_VERSION);
        state.addProperty("player_message", message);
        state.addProperty("language", facts.language());
        DecisionFacts.Companion c = facts.companion();
        JsonObject companion = new JsonObject();
        companion.addProperty("busy", c.busy());
        companion.add("current_command", c.commandId() == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(c.commandId()));
        add(companion, "held_item", c.heldItemId());
        add(companion, "task_item", c.taskItemId());
        if (c.taskCount() != null) companion.addProperty("task_count", c.taskCount());
        add(companion, "target_type", c.targetType());
        state.add("companion", companion);
        JsonArray exchanges = new JsonArray();
        for (DecisionFacts.Exchange pair : facts.exchanges()) {
            JsonObject exchange = new JsonObject();
            exchange.addProperty("player", pair.player());
            exchange.addProperty("companion", pair.companion());
            exchanges.add(exchange);
        }
        state.add("exchanges", exchanges);
        JsonArray actions = new JsonArray();
        for (DecisionFacts.RecentAction action : facts.recentActions()) {
            JsonObject value = new JsonObject();
            value.addProperty("command", action.commandId());
            add(value, "item", action.itemId());
            if (action.count() != null) value.addProperty("count", action.count());
            value.addProperty("result", action.result().name());
            actions.add(value);
        }
        state.add("recent_actions", actions);
        if (facts.target() != null) {
            var t = facts.target();
            JsonObject target = new JsonObject();
            add(target, "type", t.type());
            if (!t.itemIds().isEmpty()) target.add("items", DecisionOptionLabels.array(t.itemIds()));
            if (!t.blockIds().isEmpty()) target.add("blocks", DecisionOptionLabels.array(t.blockIds()));
            add(target, "container_kind", t.containerKind());
            add(target, "waypoint_kind", t.waypointKind());
            if (t.relativePosition() != null) target.addProperty("relative_position", t.relativePosition().name());
            state.add("target", target);
        }
        return state;
    }

    private static void add(JsonObject to, String key, String value) { if (value != null) to.addProperty(key, value); }
}
