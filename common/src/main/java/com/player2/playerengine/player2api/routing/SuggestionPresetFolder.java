package com.player2.playerengine.player2api.routing;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the optional preset folder {@code playerengine/suggestion_presets/} (R2, R3). The mod never writes there.
 *
 * <p>Every preset is built from an <em>original built-in</em> base (R1): a new preset from its {@code basedOn}, a
 * replacement from the built-in it replaces. The result never depends on the order the files are read in, nor on any
 * other file. The same folder content gives the same presets in the same order on every computer.
 */
public final class SuggestionPresetFolder {

    /** Folder name inside {@code playerengine/}. */
    public static final String FOLDER_NAME = "suggestion_presets";
    /** At most this many eligible files are considered (the nine built-ins do not count towards it). */
    public static final int MAX_FILES = 32;
    public static final int MAX_NAME_CODE_POINTS = 40;
    public static final int MAX_DESCRIPTION_CODE_POINTS = 200;

    /** A file that was not loaded, and the short reason ({@code suggestions list} shows both). */
    public record SkippedFile(String fileName, String reason) {
    }

    /**
     * @param presets     the presets loaded from files (replacements and new ones), sorted by id in plain byte order
     * @param skipped     every eligible file that did not load, in file-name byte order
     * @param folderError set when the folder exists but can't be listed (a real read error): the caller keeps its
     *                    previous list and reports it; a missing or empty folder is a normal load with no error
     */
    public record Result(List<SuggestionPreset> presets, List<SkippedFile> skipped, @Nullable String folderError) {
        public Result {
            presets = List.copyOf(presets);
            skipped = List.copyOf(skipped);
        }

        /** Every preset warning as {@code "<id>: <text>"}. */
        public List<String> warnings() {
            List<String> out = new ArrayList<>();
            for (SuggestionPreset preset : presets) {
                for (String warning : preset.warnings()) {
                    out.add(preset.id() + ": " + warning);
                }
            }
            return out;
        }
    }

    private SuggestionPresetFolder() {
    }

    /** Lists and loads {@code folder} against the shipped built-ins. */
    public static Result load(Path folder, BuiltinSuggestionData builtin) {
        if (Files.notExists(folder)) {
            return new Result(List.of(), List.of(), null);
        }
        if (!Files.isDirectory(folder)) {
            return new Result(List.of(), List.of(), "the preset folder path is not a directory");
        }
        List<String> eligible = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path entry : stream) {
                Path fileName = entry.getFileName();
                if (fileName == null) {
                    continue;
                }
                String name = fileName.toString();
                if (name.endsWith(".json") && !name.startsWith(".") && Files.isRegularFile(entry)) {
                    eligible.add(name);
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException e) {
            return new Result(List.of(), List.of(), "the preset folder could not be read");
        }
        eligible.sort(Comparator.comparing(n -> n.getBytes(StandardCharsets.UTF_8), java.util.Arrays::compareUnsigned));

        List<SkippedFile> skipped = new ArrayList<>();
        List<SuggestionPreset> loaded = new ArrayList<>();
        for (int i = 0; i < eligible.size(); i++) {
            String fileName = eligible.get(i);
            if (i >= MAX_FILES) {
                skipped.add(new SkippedFile(fileName, "beyond the " + MAX_FILES + "-file limit"));
                continue;
            }
            String id = fileName.substring(0, fileName.length() - ".json".length());
            Parsed parsed = loadFile(folder.resolve(fileName), id, builtin);
            if (parsed.preset() != null) {
                loaded.add(parsed.preset());
            } else {
                skipped.add(new SkippedFile(fileName, parsed.skipReason()));
            }
        }
        loaded.sort(Comparator.comparing(p -> p.id().getBytes(StandardCharsets.UTF_8), java.util.Arrays::compareUnsigned));
        return new Result(loaded, skipped, null);
    }

    private record Parsed(@Nullable SuggestionPreset preset, @Nullable String skipReason) {
        static Parsed skip(String reason) {
            return new Parsed(null, reason);
        }
    }

    private static Parsed loadFile(Path file, String id, BuiltinSuggestionData builtin) {
        if (!ModelSuggestionStore.PRESET_ID.matcher(id).matches()) {
            return Parsed.skip("file name is not a valid preset id (a-z, 0-9, _ and -, starting with a letter, "
                    + "at most 32 characters)");
        }
        if (id.equals(SuggestionContext.SERVER_DEFAULT)) {
            return Parsed.skip("'" + SuggestionContext.SERVER_DEFAULT + "' is a reserved name");
        }
        JsonElement rootElement;
        try {
            rootElement = StrictJson.readFile(file);
        } catch (StrictJson.ParseException e) {
            return Parsed.skip("file " + e.getMessage());
        }
        return fromJson(id, rootElement, builtin);
    }

    /** Builds a preset from an already parsed document (tests drive this with JSON strings too). */
    private static Parsed fromJson(String id, JsonElement rootElement, BuiltinSuggestionData builtin) {
        if (rootElement == null || !rootElement.isJsonObject()) {
            return Parsed.skip("root is not a JSON object");
        }
        JsonObject root = rootElement.getAsJsonObject();
        if (!StrictJson.isWholeNumber(root.get("schemaVersion"), 1)) {
            return Parsed.skip("schemaVersion is missing or not the number 1");
        }
        List<String> warnings = new ArrayList<>();
        for (String key : root.keySet()) {
            if (!key.equals("schemaVersion") && !key.equals("name") && !key.equals("description")
                    && !key.equals("basedOn") && !key.equals("features")) {
                warnings.add("unknown field '" + clip(key) + "' ignored");
            }
        }

        String name = null;
        JsonElement nameElement = root.get("name");
        if (nameElement != null) {
            if (!StrictJson.isString(nameElement)) {
                return Parsed.skip("name is not a string");
            }
            name = nameElement.getAsString();
            String problem = StrictJson.displayTextProblem(name, 1, MAX_NAME_CODE_POINTS);
            if (problem == null && name.isBlank()) {
                problem = "is empty";
            }
            if (problem != null) {
                return Parsed.skip("name " + problem);
            }
        }
        String description = "";
        JsonElement descriptionElement = root.get("description");
        if (descriptionElement != null) {
            if (!StrictJson.isString(descriptionElement)) {
                return Parsed.skip("description is not a string");
            }
            description = descriptionElement.getAsString();
            String problem = StrictJson.displayTextProblem(description, 0, MAX_DESCRIPTION_CODE_POINTS);
            if (problem != null) {
                return Parsed.skip("description " + problem);
            }
        }

        boolean replacement = ModelSuggestionStore.BUILTIN_PRESET_IDS.contains(id);
        String baseId;
        JsonElement basedOnElement = root.get("basedOn");
        if (replacement) {
            baseId = id;
            if (basedOnElement != null) {
                warnings.add("basedOn ignored: the base of a replacement is the built-in it replaces");
            }
        } else {
            if (basedOnElement == null) {
                return Parsed.skip("basedOn is missing (a new preset must name a built-in preset)");
            }
            if (!StrictJson.isString(basedOnElement)
                    || !ModelSuggestionStore.BUILTIN_PRESET_IDS.contains(basedOnElement.getAsString())) {
                return Parsed.skip("basedOn is not one of the nine built-in presets");
            }
            baseId = basedOnElement.getAsString();
            if (name == null) {
                return Parsed.skip("name is required for a new preset");
            }
        }
        JsonElement featuresElement = root.get("features");
        if (featuresElement != null && !featuresElement.isJsonObject()) {
            return Parsed.skip("features is not an object");
        }
        SuggestionPreset base = builtin.preset(baseId);
        if (base == null) {
            return Parsed.skip("built-in base preset is unavailable");
        }

        JsonObject features = featuresElement == null ? new JsonObject() : featuresElement.getAsJsonObject();
        for (String key : features.keySet()) {
            if (Player2Feature.fromKey(key).isEmpty()) {
                warnings.add("unknown feature '" + clip(key) + "' ignored");
            }
        }
        Map<Player2Feature, SuggestionPreset.Choice> choices = new EnumMap<>(Player2Feature.class);
        int[] counts = new int[1]; // number of given choices that were rejected
        for (Player2Feature feature : Player2Feature.values()) {
            choices.put(feature, buildChoice(feature, features.get(feature.key()), base.choice(feature), builtin,
                    warnings, counts));
        }
        int unchecked = 0;
        for (SuggestionPreset.Choice choice : choices.values()) {
            if (!builtin.mentions(choice.nonPatron())) {
                unchecked++;
            }
            if (!builtin.mentions(choice.patron())) {
                unchecked++;
            }
        }
        SuggestionPreset preset = new SuggestionPreset(id,
                replacement ? ModelSuggestionStore.PresetOrigin.REPLACEMENT : ModelSuggestionStore.PresetOrigin.NEW,
                name == null ? BuiltinSuggestionData.nameKeyFor(id) : null, name,
                description, baseId, choices, counts[0], unchecked, warnings);
        return new Parsed(preset, null);
    }

    private static SuggestionPreset.Choice buildChoice(Player2Feature feature, @Nullable JsonElement entry,
            SuggestionPreset.Choice baseChoice, BuiltinSuggestionData builtin, List<String> warnings, int[] counts) {
        if (entry == null) {
            return baseChoice;
        }
        String where = "feature '" + feature.key() + "'";
        if (!entry.isJsonObject()) {
            warnings.add(where + " is not an object; using the base preset's choices");
            return baseChoice;
        }
        JsonObject object = entry.getAsJsonObject();
        for (String key : object.keySet()) {
            if (!key.equals("nonPatron") && !key.equals("patron")) {
                warnings.add(where + ": unknown field '" + clip(key) + "' ignored");
            }
        }
        String nonPatron = baseChoice.nonPatron();
        String givenNonPatron = null;
        if (object.has("nonPatron")) {
            givenNonPatron = acceptChoice(where + " nonPatron", object.get("nonPatron"), false, baseChoice.nonPatron(),
                    builtin, warnings, counts);
            if (givenNonPatron != null) {
                nonPatron = givenNonPatron;
            }
        }
        String patron = baseChoice.patron();
        if (object.has("patron")) {
            String givenPatron = acceptChoice(where + " patron", object.get("patron"), true, baseChoice.patron(),
                    builtin, warnings, counts);
            if (givenPatron != null) {
                patron = givenPatron;
            }
        } else if (StrictJson.isString(object.get("nonPatron"))
                && ModelChoiceChecks.check(object.get("nonPatron").getAsString(), true, builtin).accepted()) {
            // R3: patron absent, nonPatron given => patrons get that same model, if it passes the patron-column checks.
            patron = object.get("nonPatron").getAsString();
        }
        return new SuggestionPreset.Choice(nonPatron, patron);
    }

    /**
     * Checks one given choice. Returns the accepted id, or {@code null} after counting a rejection and adding a
     * warning (the caller keeps the base's choice). An unknown id is accepted with one warning.
     */
    private static @Nullable String acceptChoice(String where, JsonElement value, boolean patronColumn,
            String baseId, BuiltinSuggestionData builtin, List<String> warnings, int[] counts) {
        if (!StrictJson.isString(value)) {
            counts[0]++;
            warnings.add(where + ": not a string (null never means 'no suggestion'); using the base choice '"
                    + clip(baseId) + "'");
            return null;
        }
        String id = value.getAsString();
        ModelChoiceChecks.Outcome outcome = ModelChoiceChecks.check(id, patronColumn, builtin);
        if (!outcome.accepted()) {
            counts[0]++;
            warnings.add(where + " '" + clip(id) + "' rejected: " + outcome.reason() + "; using the base choice '"
                    + clip(baseId) + "'");
            return null;
        }
        if (outcome == ModelChoiceChecks.Outcome.UNCHECKED) {
            warnings.add(where + " '" + clip(id) + "': " + outcome.reason());
        }
        return id;
    }

    private static String clip(String text) {
        StringBuilder single = new StringBuilder(Math.min(text.length(), 64));
        int count = 0;
        for (int i = 0; i < text.length() && count < 64; count++) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            single.appendCodePoint(Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE ? '?' : cp);
        }
        return text.codePointCount(0, text.length()) > 64 ? single + "..." : single.toString();
    }
}
