package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The shipped suggestion data: the nine built-in presets, the surge schedule and the two short check lists
 * ({@code patronOnlyIds}, {@code frontierIds}), read once from the jar resource
 * {@code playerengine/player2/builtin-suggestions.json} and never changed while the mod runs (R1).
 *
 * <p>Parsing is strict: a damaged resource throws and {@link #shared()} reports it as unavailable (the one
 * deliberate exception to "three headers": feature key only, one ERROR logged). Model and provider ids are
 * opaque strings; nothing here builds one from a name.
 */
public final class BuiltinSuggestionData {
    private static final Logger LOGGER = LogManager.getLogger();

    /** Classpath location of the data file (byte-identical in both PlayerEngine checkouts). */
    public static final String RESOURCE_PATH = "playerengine/player2/builtin-suggestions.json";

    /** Translation-key prefix of the nine built-in preset names ({@code <prefix><id with underscores>}). */
    public static final String NAME_KEY_PREFIX = "message.playerengine.suggestions.preset.";

    private static final Map<String, String> ENGLISH_NAMES = Map.of(
            "budget-a", "Budget (test A)", "budget-b", "Budget (test B)", "budget-c", "Budget (test C)",
            "balance-a", "Balance (test A)", "balance-b", "Balance (test B)", "balance-c", "Balance (test C)",
            "performance-a", "Performance (test A)", "performance-b", "Performance (test B)",
            "performance-c", "Performance (test C)");

    private final List<SuggestionPreset> presets;
    private final Map<String, SuggestionPreset> presetsById;
    private final SurgeSchedule surge;
    private final Set<String> patronOnlyIds;
    private final Set<String> frontierIds;
    private final Set<String> knownIds;

    private BuiltinSuggestionData(List<SuggestionPreset> presets, SurgeSchedule surge, Set<String> patronOnlyIds,
            Set<String> frontierIds, Set<String> knownIds) {
        this.presets = List.copyOf(presets);
        Map<String, SuggestionPreset> byId = new LinkedHashMap<>();
        for (SuggestionPreset preset : presets) {
            byId.put(preset.id(), preset);
        }
        this.presetsById = Collections.unmodifiableMap(byId);
        this.surge = surge;
        this.patronOnlyIds = Set.copyOf(patronOnlyIds);
        this.frontierIds = Set.copyOf(frontierIds);
        this.knownIds = Set.copyOf(knownIds);
    }

    /** The translation key of a built-in preset's name. */
    public static String nameKeyFor(String builtinPresetId) {
        return NAME_KEY_PREFIX + builtinPresetId.replace('-', '_');
    }

    /** English name written into the reference copies (R9); menus use {@link #nameKeyFor}. */
    public static @Nullable String englishNameFor(String builtinPresetId) {
        return ENGLISH_NAMES.get(builtinPresetId);
    }

    /** The nine built-in presets in menu order (R8). */
    public List<SuggestionPreset> presets() {
        return presets;
    }

    public @Nullable SuggestionPreset preset(String id) {
        return presetsById.get(id);
    }

    public SurgeSchedule surgeSchedule() {
        return surge;
    }

    /** Chat model ids that only patrons can use. */
    public Set<String> patronOnlyIds() {
        return patronOnlyIds;
    }

    /** Chat model ids priced at 3.70 J/k or more; never suggested. */
    public Set<String> frontierIds() {
        return frontierIds;
    }

    /** Every id the shipped data mentions (presets, surge models and targets, both lists). */
    public boolean mentions(String modelId) {
        return knownIds.contains(modelId);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Loading

    private static volatile boolean sharedLoaded;
    private static volatile @Nullable BuiltinSuggestionData sharedInstance;

    /**
     * The data read from the jar, once. {@code null} when the resource can't be read or parsed (a damaged jar);
     * that outcome is cached and logged as one ERROR.
     */
    public static @Nullable BuiltinSuggestionData shared() {
        if (!sharedLoaded) {
            synchronized (BuiltinSuggestionData.class) {
                if (!sharedLoaded) {
                    sharedInstance = tryLoad(BuiltinSuggestionData::loadFromClasspath);
                    sharedLoaded = true;
                }
            }
        }
        return sharedInstance;
    }

    /** Where the data comes from; the test seam for "the built-in resource is unreadable". */
    @FunctionalInterface
    interface Loader {
        BuiltinSuggestionData load() throws IOException;
    }

    /** Number of failed loads so far; each one logged exactly one ERROR (tests read it). */
    static final AtomicInteger loadFailures = new AtomicInteger();

    /** Runs {@code loader}; on any failure logs one ERROR and returns {@code null} (data unavailable). */
    static @Nullable BuiltinSuggestionData tryLoad(Loader loader) {
        try {
            return loader.load();
        } catch (IOException | RuntimeException e) {
            loadFailures.incrementAndGet();
            LOGGER.error("PlayerEngine built-in suggestion data unavailable ({}); chat requests carry the"
                    + " feature key but no model suggestion.", describe(e));
            return null;
        }
    }

    static BuiltinSuggestionData loadFromClasspath() throws IOException {
        ClassLoader loader = BuiltinSuggestionData.class.getClassLoader();
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(RESOURCE_PATH)
                : loader.getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                throw new IOException("resource " + RESOURCE_PATH + " is missing");
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        String text = message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
        return text.length() > 160 ? text.substring(0, 160) : text;
    }

    /** Strict parse of the resource text; any deviation throws {@link IllegalArgumentException}. */
    static BuiltinSuggestionData parse(String text) {
        JsonElement rootElement;
        try {
            rootElement = StrictJson.parse(text);
        } catch (StrictJson.ParseException e) {
            throw new IllegalArgumentException("builtin-suggestions.json " + e.getMessage());
        }
        if (!rootElement.isJsonObject()) {
            throw new IllegalArgumentException("builtin-suggestions.json root is not an object");
        }
        JsonObject root = rootElement.getAsJsonObject();
        if (!StrictJson.isWholeNumber(root.get("schemaVersion"), 1)) {
            throw new IllegalArgumentException("builtin-suggestions.json schemaVersion is not 1");
        }

        Set<String> known = new LinkedHashSet<>();
        List<SuggestionPreset> presets = new ArrayList<>();
        JsonArray presetArray = requireArray(root, "presets");
        for (JsonElement element : presetArray) {
            presets.add(parsePreset(element, known));
        }
        List<String> ids = presets.stream().map(SuggestionPreset::id).toList();
        if (!ids.equals(ModelSuggestionStore.BUILTIN_PRESET_IDS)) {
            throw new IllegalArgumentException("builtin presets are not the nine expected ids in menu order: " + ids);
        }

        Set<String> patronOnly = readIdList(root, "patronOnlyIds");
        Set<String> frontier = readIdList(root, "frontierIds");

        JsonObject surgeObject = requireObject(root, "surge");
        List<SurgeSchedule.Rule> rules = new ArrayList<>();
        for (JsonElement ruleElement : requireArray(surgeObject, "rules")) {
            SurgeScheduleFile.RuleParse parsed = SurgeScheduleFile.parseRule(ruleElement, frontier);
            SurgeSchedule.Rule rule = parsed.rule();
            if (rule == null) {
                throw new IllegalArgumentException("invalid built-in surge rule: " + parsed.problem());
            }
            rules.add(rule);
            known.add(rule.model());
            if (rule.target() != null) {
                known.add(rule.target());
            }
        }
        SurgeSchedule schedule;
        try {
            schedule = SurgeSchedule.of(rules);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("built-in surge rules repeat a model");
        }
        known.addAll(patronOnly);
        known.addAll(frontier);
        return new BuiltinSuggestionData(presets, schedule, patronOnly, frontier, new HashSet<>(known));
    }

    private static SuggestionPreset parsePreset(JsonElement element, Set<String> known) {
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException("a built-in preset is not an object");
        }
        JsonObject object = element.getAsJsonObject();
        String id = requireString(object, "id");
        if (!ModelSuggestionStore.PRESET_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("built-in preset id " + id + " is not valid");
        }
        JsonObject features = requireObject(object, "features");
        Map<Player2Feature, SuggestionPreset.Choice> choices = new EnumMap<>(Player2Feature.class);
        for (Map.Entry<String, JsonElement> entry : features.entrySet()) {
            Player2Feature feature = Player2Feature.fromKey(entry.getKey()).orElseThrow(
                    () -> new IllegalArgumentException("unknown feature " + entry.getKey() + " in preset " + id));
            if (!entry.getValue().isJsonObject()) {
                throw new IllegalArgumentException("feature entry is not an object: " + id);
            }
            JsonObject pair = entry.getValue().getAsJsonObject();
            String nonPatron = requireString(pair, "nonPatron");
            String patron = requireString(pair, "patron");
            if (!Player2RoutingHeaders.isValidModelId(nonPatron) || !Player2RoutingHeaders.isValidModelId(patron)) {
                throw new IllegalArgumentException("invalid model id in preset " + id);
            }
            known.add(nonPatron);
            known.add(patron);
            choices.put(feature, new SuggestionPreset.Choice(nonPatron, patron));
        }
        if (choices.size() != Player2Feature.values().length) {
            throw new IllegalArgumentException("preset " + id + " does not cover all seven features");
        }
        return new SuggestionPreset(id, ModelSuggestionStore.PresetOrigin.BUILT_IN, nameKeyFor(id), null, "", id,
                choices, 0, 0, List.of());
    }

    private static Set<String> readIdList(JsonObject root, String key) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonElement element : requireArray(root, key)) {
            if (!StrictJson.isString(element) || !Player2RoutingHeaders.isValidModelId(element.getAsString())) {
                throw new IllegalArgumentException(key + " holds an invalid id");
            }
            if (!out.add(element.getAsString())) {
                throw new IllegalArgumentException(key + " repeats an id");
            }
        }
        return out;
    }

    static JsonArray requireArray(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException(key + " is missing or not an array");
        }
        return element.getAsJsonArray();
    }

    static JsonObject requireObject(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException(key + " is missing or not an object");
        }
        return element.getAsJsonObject();
    }

    static String requireString(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (!StrictJson.isString(element)) {
            throw new IllegalArgumentException(key + " is missing or not a string");
        }
        return element.getAsString();
    }

    /** Names the weekdays the way the data files write them. */
    static List<String> dayNames(Set<DayOfWeek> days) {
        List<String> names = new ArrayList<>();
        for (DayOfWeek day : DayOfWeek.values()) {
            if (days.contains(day)) {
                names.add(day.name());
            }
        }
        return names;
    }
}
