package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads {@code playerengine/surge_schedule.json}, the owner's per-model override of the built-in surge schedule
 * (schema v1; rules in the plan's "surge_schedule.json schema v1"). The mod never writes this file.
 *
 * <p>Nothing relies on Gson defaults: the whole file is rejected for the file-level problems listed below, a single
 * rule is rejected (the built-in rule for that model stays) for the rule-level ones. Messages are short and bounded
 * and go to the disk log and operator status only.
 */
public final class SurgeScheduleFile {

    /** File name in the {@code playerengine/} folder. */
    public static final String FILE_NAME = "surge_schedule.json";
    /** Reference copy of the built-in schedule, written by the mod and never read (R9). */
    public static final String DEFAULTS_FILE_NAME = "surge_schedule.defaults.json";

    private static final Pattern CLOCK_TIME = Pattern.compile("^(\\d{2}):(\\d{2})$");

    public enum Status {
        /** No file: the built-in schedule applies, nothing to report. */
        ABSENT,
        /** The file parsed; its valid rules replace the built-in rules of the same models. */
        APPLIED,
        /** The whole file is rejected; the built-in schedule applies ("surge schedule file invalid; using built-in"). */
        REJECTED
    }

    /**
     * @param rules    the valid override rules (empty unless {@link Status#APPLIED}); at most one per model
     * @param warnings rule-level rejections and ignored fields, each a short sentence
     * @param problem  the whole-file reason when {@link Status#REJECTED}, otherwise {@code null}
     */
    public record Result(Status status, List<SurgeSchedule.Rule> rules, List<String> warnings,
            @Nullable String problem) {
        public Result {
            rules = List.copyOf(rules);
            warnings = List.copyOf(warnings);
        }

        static Result absent() {
            return new Result(Status.ABSENT, List.of(), List.of(), null);
        }

        static Result rejected(String problem) {
            return new Result(Status.REJECTED, List.of(), List.of(), problem);
        }
    }

    /** One parsed rule or the reason it was rejected; {@code model} is the raw model text when it was a string. */
    record RuleParse(@Nullable SurgeSchedule.Rule rule, @Nullable String model, List<String> warnings,
            @Nullable String problem) {
    }

    private SurgeScheduleFile() {
    }

    /** Reads and parses {@code file}; a missing file is {@link Status#ABSENT}. */
    public static Result read(Path file, Set<String> frontierIds) {
        if (Files.notExists(file)) {
            return Result.absent();
        }
        if (!Files.isRegularFile(file)) {
            return Result.rejected("could not be read");
        }
        JsonElement root;
        try {
            root = StrictJson.readFile(file);
        } catch (StrictJson.ParseException e) {
            return Result.rejected(e.getMessage());
        }
        return parse(root, frontierIds);
    }

    /** Applies the file-level and rule-level rules to an already parsed document. */
    public static Result parse(JsonElement rootElement, Set<String> frontierIds) {
        if (rootElement == null || !rootElement.isJsonObject()) {
            return Result.rejected("root is not a JSON object");
        }
        JsonObject root = rootElement.getAsJsonObject();
        if (!StrictJson.isWholeNumber(root.get("schemaVersion"), 1)) {
            return Result.rejected("schemaVersion is missing or not 1");
        }
        JsonElement rulesElement = root.get("rules");
        if (rulesElement == null || !rulesElement.isJsonArray()) {
            return Result.rejected("rules is missing or not an array");
        }
        List<String> warnings = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
            if (!entry.getKey().equals("schemaVersion") && !entry.getKey().equals("rules")) {
                warnings.add("unknown field '" + clip(entry.getKey()) + "' ignored");
            }
        }
        List<RuleParse> parsed = new ArrayList<>();
        for (JsonElement ruleElement : rulesElement.getAsJsonArray()) {
            if (!ruleElement.isJsonObject()) {
                return Result.rejected("a rule is not an object");
            }
            JsonElement windows = ruleElement.getAsJsonObject().get("windowsUtc");
            if (windows == null || !windows.isJsonArray()) {
                return Result.rejected("a rule's windowsUtc is missing or not an array");
            }
            parsed.add(parseRule(ruleElement, frontierIds));
        }
        Map<String, Integer> modelCounts = new HashMap<>();
        for (RuleParse rule : parsed) {
            if (rule.model() != null) {
                modelCounts.merge(rule.model(), 1, Integer::sum);
            }
        }
        List<SurgeSchedule.Rule> accepted = new ArrayList<>();
        for (RuleParse rule : parsed) {
            warnings.addAll(rule.warnings());
            if (rule.model() != null && modelCounts.get(rule.model()) > 1) {
                warnings.add("rule for '" + clip(rule.model()) + "' rejected: the model has more than one rule");
            } else if (rule.rule() == null) {
                warnings.add("rule for '" + clip(rule.model() == null ? "?" : rule.model()) + "' rejected: "
                        + rule.problem());
            } else {
                accepted.add(rule.rule());
            }
        }
        return new Result(Status.APPLIED, accepted, warnings, null);
    }

    /** Parses one rule object (the caller has checked that it is an object with an array {@code windowsUtc}). */
    static RuleParse parseRule(JsonElement element, Set<String> frontierIds) {
        List<String> warnings = new ArrayList<>();
        if (!element.isJsonObject()) {
            return new RuleParse(null, null, warnings, "is not an object");
        }
        JsonObject object = element.getAsJsonObject();
        String modelText = StrictJson.isString(object.get("model")) ? object.get("model").getAsString() : null;
        for (String key : object.keySet()) {
            if (!key.equals("model") && !key.equals("multiplier") && !key.equals("target")
                    && !key.equals("windowsUtc")) {
                warnings.add("unknown rule field '" + clip(key) + "' ignored");
            }
        }
        if (modelText == null) {
            return new RuleParse(null, null, warnings, "model is missing or not a string");
        }
        String modelProblem = modelProblem(modelText);
        if (modelProblem != null) {
            return new RuleParse(null, modelText, warnings, modelProblem);
        }
        if (!object.has("target")) {
            return new RuleParse(null, modelText, warnings, "target is missing (use null to keep the model)");
        }
        String target = null;
        JsonElement targetElement = object.get("target");
        if (!targetElement.isJsonNull()) {
            if (!StrictJson.isString(targetElement)) {
                return new RuleParse(null, modelText, warnings, "target is not a string or null");
            }
            target = targetElement.getAsString();
            String targetProblem = targetProblem(modelText, target, frontierIds);
            if (targetProblem != null) {
                return new RuleParse(null, modelText, warnings, targetProblem);
            }
        }
        double multiplier = 1.0;
        JsonElement multiplierElement = object.get("multiplier");
        if (multiplierElement != null) {
            if (!multiplierElement.isJsonPrimitive() || !multiplierElement.getAsJsonPrimitive().isNumber()
                    || !(multiplierElement.getAsDouble() > 0.0) || Double.isInfinite(multiplierElement.getAsDouble())) {
                return new RuleParse(null, modelText, warnings, "multiplier is not a number above 0");
            }
            multiplier = multiplierElement.getAsDouble();
        }
        List<SurgeSchedule.Window> windows = new ArrayList<>();
        JsonElement windowsElement = object.get("windowsUtc");
        if (windowsElement == null || !windowsElement.isJsonArray()) {
            return new RuleParse(null, modelText, warnings, "windowsUtc is missing or not an array");
        }
        for (JsonElement windowElement : windowsElement.getAsJsonArray()) {
            String[] problem = new String[1];
            SurgeSchedule.Window window = parseWindow(windowElement, problem);
            if (window == null) {
                return new RuleParse(null, modelText, warnings, "a window is invalid (" + problem[0]
                        + "), so the whole override for this model is rejected");
            }
            windows.add(window);
        }
        return new RuleParse(new SurgeSchedule.Rule(modelText, multiplier, target, windows), modelText, warnings, null);
    }

    private static @Nullable String modelProblem(String model) {
        if (!Player2RoutingHeaders.isValidModelId(model)) {
            return "model is not a valid id";
        }
        if (ModelChoiceChecks.isGoogleId(model)) {
            return "model is a Google model";
        }
        if (model.contains("__")) {
            return "model is a provider id, not a model id";
        }
        return null;
    }

    private static @Nullable String targetProblem(String model, String target, Set<String> frontierIds) {
        if (!Player2RoutingHeaders.isValidModelId(target)) {
            return "target is not a valid id";
        }
        if (!target.startsWith(model + "__") || target.length() == model.length() + 2) {
            return "target is not another provider of the same model";
        }
        if (ModelChoiceChecks.isGoogleId(target)) {
            return "target is a Google model";
        }
        if (ModelChoiceChecks.isFrontierId(target, frontierIds)) {
            return "target is a frontier model";
        }
        return null;
    }

    private static SurgeSchedule.Window parseWindow(JsonElement element, String[] problem) {
        if (!element.isJsonObject()) {
            problem[0] = "not an object";
            return null;
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement daysElement = object.get("days");
        if (daysElement == null || !daysElement.isJsonArray() || daysElement.getAsJsonArray().isEmpty()) {
            problem[0] = "days must be a non-empty array";
            return null;
        }
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (JsonElement day : daysElement.getAsJsonArray()) {
            if (!StrictJson.isString(day)) {
                problem[0] = "a day is not a string";
                return null;
            }
            try {
                days.add(DayOfWeek.valueOf(day.getAsString()));
            } catch (IllegalArgumentException e) {
                problem[0] = "unknown day";
                return null;
            }
        }
        int start = minuteOfDay(object.get("start"), false);
        int end = minuteOfDay(object.get("end"), true);
        if (start < 0 || end < 0) {
            problem[0] = "start and end must be HH:MM";
            return null;
        }
        if (start >= end) {
            problem[0] = "start must be before end";
            return null;
        }
        return new SurgeSchedule.Window(days, start, end);
    }

    /** {@code HH:MM} to minutes since 00:00, or -1. {@code 24:00} is accepted only for {@code allow24}. */
    private static int minuteOfDay(@Nullable JsonElement element, boolean allow24) {
        if (!StrictJson.isString(element)) {
            return -1;
        }
        Matcher matcher = CLOCK_TIME.matcher(element.getAsString());
        if (!matcher.matches()) {
            return -1;
        }
        int hour = Integer.parseInt(matcher.group(1));
        int minute = Integer.parseInt(matcher.group(2));
        if (minute > 59) {
            return -1;
        }
        if (hour == 24 && minute == 0 && allow24) {
            return 24 * 60;
        }
        return hour <= 23 ? hour * 60 + minute : -1;
    }

    private static String clip(String text) {
        String single = text.replaceAll("\\p{Cntrl}", "?");
        return single.length() <= 48 ? single : single.substring(0, 48) + "...";
    }

    /** Serialises {@code schedule} in this file's schema (the reference copy {@value #DEFAULTS_FILE_NAME}). */
    static String toJson(SurgeSchedule schedule) {
        StringBuilder out = new StringBuilder();
        out.append("{\n  \"schemaVersion\": 1,\n  \"rules\": [");
        List<SurgeSchedule.Rule> rules = schedule.rules();
        for (int i = 0; i < rules.size(); i++) {
            SurgeSchedule.Rule rule = rules.get(i);
            out.append(i == 0 ? "\n" : ",\n");
            out.append("    { \"model\": ").append(jsonString(rule.model()))
                    .append(", \"multiplier\": ").append(Double.toString(rule.multiplier()))
                    .append(", \"target\": ").append(rule.target() == null ? "null" : jsonString(rule.target()))
                    .append(",\n      \"windowsUtc\": [");
            for (int w = 0; w < rule.windows().size(); w++) {
                SurgeSchedule.Window window = rule.windows().get(w);
                out.append(w == 0 ? "\n" : ",\n");
                out.append("        { \"days\": [");
                List<String> dayNames = BuiltinSuggestionData.dayNames(window.days());
                for (int d = 0; d < dayNames.size(); d++) {
                    out.append(d == 0 ? "" : ", ").append('"').append(dayNames.get(d)).append('"');
                }
                out.append("], \"start\": \"").append(SurgeSchedule.Window.format(window.startMinute()))
                        .append("\", \"end\": \"").append(SurgeSchedule.Window.format(window.endMinute()))
                        .append("\" }");
            }
            out.append(rule.windows().isEmpty() ? "] }" : "\n      ] }");
        }
        out.append(rules.isEmpty() ? "]\n}\n" : "\n  ]\n}\n");
        return out.toString();
    }

    static String jsonString(String text) {
        return new com.google.gson.JsonPrimitive(text).toString();
    }
}
