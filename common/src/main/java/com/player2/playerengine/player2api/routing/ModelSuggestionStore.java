package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.PlayerEnginePaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Holds the one immutable {@link SuggestionSnapshot} that every pick reads (R6). A load builds the complete
 * snapshot first and publishes it with one {@code volatile} write, so a request never sees a half-loaded list.
 *
 * <p>Inputs: the built-in data read once from the jar ({@link BuiltinSuggestionData}), the optional preset folder
 * {@code playerengine/suggestion_presets/} ({@link SuggestionPresetFolder}) and the optional owner override
 * {@code playerengine/surge_schedule.json} ({@link SurgeScheduleFile}). The mod never writes the folder or the surge
 * file; it writes only the reference copies ({@link #writeReferenceCopies()}, R9).
 *
 * <p>Loads happen at server start and on {@code /playerengine player2 reload}; the integration piece calls
 * {@link #reload()} and {@link #writeReferenceCopies()}. The folder is deliberately <em>not</em> registered with
 * {@code ConfigHelper.registerReload}: the model-executable {@code reload_settings} command must keep its meaning.
 */
public final class ModelSuggestionStore {
    private static final Logger LOGGER = LogManager.getLogger();

    /** Preset id rule (file name without {@code .json}); also the {@code defaultSuggestionPreset} format. */
    public static final Pattern PRESET_ID = Pattern.compile("^[a-z][a-z0-9_-]{0,31}$");
    /** R5 last resort: {@code balance-a} as currently loaded (built-in, or a valid replacement file). */
    public static final String FALLBACK_PRESET_ID = "balance-a";
    /** The nine built-in preset ids in menu order (R8). */
    public static final List<String> BUILTIN_PRESET_IDS = List.of(
            "budget-a", "budget-b", "budget-c",
            "balance-a", "balance-b", "balance-c",
            "performance-a", "performance-b", "performance-c");
    /** At most 9 built-ins + 32 folder presets (R2). */
    public static final int MAX_LOADED_PRESETS = 41;

    /** Folder of the nine reference copies (written by the mod, never read). */
    public static final String EXAMPLES_FOLDER_NAME = "suggestion_presets_examples";

    public enum State {
        /** Built-in data loaded; presets and surge rules available. */
        READY,
        /** Built-in data unreadable: no presets, no surge rules, feature key only (one ERROR logged). */
        UNAVAILABLE
    }

    /** R3/R7 origin of a loaded preset. */
    public enum PresetOrigin {
        BUILT_IN,
        REPLACEMENT,
        NEW
    }

    /**
     * One preset as shown in menus (R7). Exactly one of {@code nameKey} (translation key; every built-in
     * and a replacement that omitted {@code name}) and {@code name} (literal text from a file) is non-null.
     *
     * @param description literal description text ({@code ""} when none)
     */
    public record PresetMenuEntry(String id, PresetOrigin origin, @Nullable String nameKey, @Nullable String name,
            String description) {
    }

    /**
     * Immutable published snapshot: presets in menu order, the effective surge schedule, the list identity, and what
     * the load had to say (skipped files, warnings, folder and surge-file problems). Everything a pick needs comes
     * from one such object.
     */
    public static final class SuggestionSnapshot {
        private static final SuggestionSnapshot UNAVAILABLE_SNAPSHOT =
                new SuggestionSnapshot(State.UNAVAILABLE, SuggestionPick.NONE, List.of());

        private final State state;
        private final String listIdentity;
        private final List<PresetMenuEntry> menuEntries;
        private final Map<String, SuggestionPreset> presetsById;
        private final List<SuggestionPreset> presets;
        private final SurgeSchedule schedule;
        private final List<SuggestionPresetFolder.SkippedFile> skippedFiles;
        private final SurgeScheduleFile.Status surgeFileStatus;
        private final @Nullable String surgeFileProblem;
        private final @Nullable String folderError;
        private final List<String> warnings;

        SuggestionSnapshot(State state, String listIdentity, List<PresetMenuEntry> menuEntries) {
            this(state, listIdentity, menuEntries, List.of(), SurgeSchedule.empty(), List.of(),
                    SurgeScheduleFile.Status.ABSENT, null, null, List.of());
        }

        SuggestionSnapshot(State state, String listIdentity, List<PresetMenuEntry> menuEntries,
                List<SuggestionPreset> presets, SurgeSchedule schedule,
                List<SuggestionPresetFolder.SkippedFile> skippedFiles, SurgeScheduleFile.Status surgeFileStatus,
                @Nullable String surgeFileProblem, @Nullable String folderError, List<String> warnings) {
            this.state = state;
            this.listIdentity = listIdentity;
            this.menuEntries = List.copyOf(menuEntries);
            this.presets = List.copyOf(presets);
            Map<String, SuggestionPreset> byId = new LinkedHashMap<>();
            for (SuggestionPreset preset : presets) {
                byId.put(preset.id(), preset);
            }
            this.presetsById = Collections.unmodifiableMap(byId);
            this.schedule = schedule;
            this.skippedFiles = List.copyOf(skippedFiles);
            this.surgeFileStatus = surgeFileStatus;
            this.surgeFileProblem = surgeFileProblem;
            this.folderError = folderError;
            this.warnings = List.copyOf(warnings);
        }

        public static SuggestionSnapshot unavailable() {
            return UNAVAILABLE_SNAPSHOT;
        }

        public State state() {
            return state;
        }

        /** R6 content digest (first 12 hex of SHA-256); {@link SuggestionPick#NONE} when unavailable. */
        public String listIdentity() {
            return listIdentity;
        }

        /** Loaded presets in menu order (R8), at most {@link ModelSuggestionStore#MAX_LOADED_PRESETS}. */
        public List<PresetMenuEntry> menuEntries() {
            return menuEntries;
        }

        /** Loaded preset ids in menu order (R8). */
        public List<String> presetIds() {
            return menuEntries.stream().map(PresetMenuEntry::id).toList();
        }

        public boolean isLoaded(String presetId) {
            return presetId != null && presetsById.containsKey(presetId);
        }

        /** The loaded preset, or {@code null} when that id is not loaded. */
        public @Nullable SuggestionPreset preset(String presetId) {
            return presetId == null ? null : presetsById.get(presetId);
        }

        /** The loaded presets in menu order (R8). */
        public List<SuggestionPreset> presets() {
            return presets;
        }

        /** The effective surge schedule (built-in plus valid per-model overrides); empty when unavailable. */
        public SurgeSchedule schedule() {
            return schedule;
        }

        /** Eligible preset files that did not load, with the reason (managers see them in {@code suggestions list}). */
        public List<SuggestionPresetFolder.SkippedFile> skippedFiles() {
            return skippedFiles;
        }

        public SurgeScheduleFile.Status surgeFileStatus() {
            return surgeFileStatus;
        }

        /** Why {@code surge_schedule.json} was rejected as a whole, or {@code null}. */
        public @Nullable String surgeFileProblem() {
            return surgeFileProblem;
        }

        /** Set when the preset folder could not be read and the previous list was kept (or only built-ins loaded). */
        public @Nullable String folderError() {
            return folderError;
        }

        /** Warnings from this load (preset rejections, unchecked ids, ignored fields, surge rules); bounded text. */
        public List<String> warnings() {
            return warnings;
        }
    }

    private static volatile SuggestionSnapshot current = SuggestionSnapshot.unavailable();

    private ModelSuggestionStore() {
    }

    /** The published snapshot; capture it once per pick. */
    public static SuggestionSnapshot snapshot() {
        return current;
    }

    /** Ids of the published snapshot, in menu order. */
    public static List<String> presetIds() {
        return current.presetIds();
    }

    public static State state() {
        return current.state();
    }

    // ---------------------------------------------------------------------------------------------------------
    // Loading

    /** Production: the {@code playerengine/} folder of the game or server. */
    public static SuggestionSnapshot reload() {
        return reload(PlayerEnginePaths.userConfigRoot());
    }

    /** Rebuilds from {@code root} (the {@code playerengine/} folder) and the jar's built-in data, then publishes. */
    public static SuggestionSnapshot reload(Path root) {
        return reload(root, BuiltinSuggestionData.shared());
    }

    /**
     * Rebuilds the snapshot (folder + surge file; built-ins are read once) and publishes it atomically; returns the
     * published snapshot. A folder that can't be read keeps the previous complete list and reports the error. With
     * {@code builtin == null} (damaged jar) the unavailable snapshot is published. {@code builtin} is also the
     * test seam for an unreadable resource.
     */
    public static synchronized SuggestionSnapshot reload(Path root, @Nullable BuiltinSuggestionData builtin) {
        SuggestionSnapshot next = build(root, builtin, current);
        logLoad(next);
        current = next;
        return next;
    }

    /** Test helper: publishes {@code snapshot} as is. */
    static synchronized void publishForTest(SuggestionSnapshot snapshot) {
        current = snapshot;
    }

    /**
     * Builds a complete snapshot without publishing it. R6: a bad file is skipped or its choices fall back; a real
     * folder read error keeps {@code previous} (when it was ready) and reports the error; on first start only the nine
     * built-ins load. A missing or empty folder is a normal load.
     */
    static SuggestionSnapshot build(Path root, @Nullable BuiltinSuggestionData builtin, SuggestionSnapshot previous) {
        if (builtin == null) {
            return SuggestionSnapshot.unavailable();
        }
        SuggestionPresetFolder.Result folder = SuggestionPresetFolder.load(root.resolve(SuggestionPresetFolder.FOLDER_NAME),
                builtin);
        List<SuggestionPreset> presets;
        List<SuggestionPresetFolder.SkippedFile> skipped;
        String folderError = folder.folderError();
        if (folderError != null && previous.state() == State.READY) {
            presets = previous.presets();
            skipped = previous.skippedFiles();
        } else {
            presets = merge(builtin, folder.presets());
            skipped = folder.skipped();
        }
        List<String> warnings = new ArrayList<>();
        for (SuggestionPreset preset : presets) {
            for (String warning : preset.warnings()) {
                warnings.add(preset.id() + ": " + warning);
            }
        }

        SurgeScheduleFile.Result surgeFile = SurgeScheduleFile.read(root.resolve(SurgeScheduleFile.FILE_NAME),
                builtin.frontierIds());
        SurgeSchedule schedule = surgeFile.status() == SurgeScheduleFile.Status.APPLIED
                ? builtin.surgeSchedule().withOverrides(surgeFile.rules()) : builtin.surgeSchedule();
        for (String warning : surgeFile.warnings()) {
            warnings.add(SurgeScheduleFile.FILE_NAME + ": " + warning);
        }

        List<PresetMenuEntry> menu = new ArrayList<>(presets.size());
        for (SuggestionPreset preset : presets) {
            menu.add(preset.menuEntry());
        }
        return new SuggestionSnapshot(State.READY, identity(presets, schedule), menu, presets, schedule, skipped,
                surgeFile.status(), surgeFile.problem(), folderError, warnings);
    }

    /** Nine built-ins in menu order, each replaced in place by its replacement file, then the new presets by id. */
    private static List<SuggestionPreset> merge(BuiltinSuggestionData builtin, List<SuggestionPreset> fromFiles) {
        Map<String, SuggestionPreset> byId = new LinkedHashMap<>();
        for (SuggestionPreset preset : builtin.presets()) {
            byId.put(preset.id(), preset);
        }
        List<SuggestionPreset> extras = new ArrayList<>();
        for (SuggestionPreset preset : fromFiles) {
            if (preset.origin() == PresetOrigin.REPLACEMENT) {
                byId.put(preset.id(), preset);
            } else {
                extras.add(preset);
            }
        }
        List<SuggestionPreset> all = new ArrayList<>(byId.values());
        all.addAll(extras); // already sorted by id (plain byte order) by the folder loader
        return all;
    }

    /**
     * R6 identity: SHA-256 over a canonical serialisation of every preset in menu order (id, origin, label,
     * description, base, seven choice pairs) and every surge rule sorted by model id; first 12 hex characters.
     */
    static String identity(List<SuggestionPreset> presets, SurgeSchedule schedule) {
        StringBuilder canonical = new StringBuilder("suggestions-v1\n");
        for (SuggestionPreset preset : presets) {
            preset.appendCanonical(canonical);
        }
        schedule.appendCanonical(canonical);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16)).append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    private static void logLoad(SuggestionSnapshot next) {
        if (next.state() == State.UNAVAILABLE) {
            // The one ERROR was logged where the data failed to load (BuiltinSuggestionData#tryLoad).
            LOGGER.warn("Player2 model suggestions unavailable: built-in suggestion data could not be read;"
                    + " chat requests carry the feature key but no model suggestion.");
            return;
        }
        LOGGER.info("Player2 model suggestions loaded: presets={} list={} surgeRules={} surgeFile={} skippedFiles={}",
                next.presets().size(), next.listIdentity(), next.schedule().rules().size(), next.surgeFileStatus(),
                next.skippedFiles().size());
        if (next.folderError() != null) {
            LOGGER.warn("Player2 suggestion preset folder: {}; keeping the previous list.", next.folderError());
        }
        for (SuggestionPresetFolder.SkippedFile skipped : next.skippedFiles()) {
            LOGGER.warn("Player2 suggestion preset file skipped: {}: {}", skipped.fileName(), skipped.reason());
        }
        if (next.surgeFileStatus() == SurgeScheduleFile.Status.REJECTED) {
            LOGGER.warn("Player2 surge schedule file invalid ({}); using the built-in schedule.", next.surgeFileProblem());
        }
        for (String warning : next.warnings()) {
            LOGGER.warn("Player2 suggestions: {}", warning);
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Reference copies (R9)

    /**
     * Writes the nine reference preset files into {@code playerengine/suggestion_presets_examples/} and the
     * built-in schedule to {@code surge_schedule.defaults.json}. Never touches {@code suggestion_presets/} or
     * {@code surge_schedule.json}. Failures only log a warning.
     */
    public static void writeReferenceCopies() {
        writeReferenceCopies(PlayerEnginePaths.userConfigRoot(), BuiltinSuggestionData.shared());
    }

    /** Returns the number of files written (a file whose content already matches is left alone). */
    public static int writeReferenceCopies(Path root, @Nullable BuiltinSuggestionData builtin) {
        if (builtin == null) {
            return 0;
        }
        int written = 0;
        Path examples = root.resolve(EXAMPLES_FOLDER_NAME);
        try {
            Files.createDirectories(examples);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Player2 suggestion reference copies: could not create {}", EXAMPLES_FOLDER_NAME);
            examples = null;
        }
        if (examples != null) {
            for (SuggestionPreset preset : builtin.presets()) {
                if (writeIfChanged(examples.resolve(preset.id() + ".json"), exampleJson(preset))) {
                    written++;
                }
            }
        }
        if (writeIfChanged(root.resolve(SurgeScheduleFile.DEFAULTS_FILE_NAME),
                SurgeScheduleFile.toJson(builtin.surgeSchedule()))) {
            written++;
        }
        return written;
    }

    /** One complete reference file: schemaVersion, a name, basedOn = its own id, all seven features, both choices. */
    static String exampleJson(SuggestionPreset preset) {
        String english = BuiltinSuggestionData.englishNameFor(preset.id());
        StringBuilder out = new StringBuilder();
        out.append("{\n  \"schemaVersion\": 1,\n  \"name\": ")
                .append(SurgeScheduleFile.jsonString(english == null ? preset.id() : english))
                .append(",\n  \"basedOn\": ").append(SurgeScheduleFile.jsonString(preset.id()))
                .append(",\n  \"features\": {\n");
        Player2Feature[] features = Player2Feature.values();
        for (int i = 0; i < features.length; i++) {
            SuggestionPreset.Choice choice = preset.choice(features[i]);
            out.append("    ").append(SurgeScheduleFile.jsonString(features[i].key()))
                    .append(": { \"nonPatron\": ").append(SurgeScheduleFile.jsonString(choice.nonPatron()))
                    .append(", \"patron\": ").append(SurgeScheduleFile.jsonString(choice.patron())).append(" }")
                    .append(i < features.length - 1 ? ",\n" : "\n");
        }
        out.append("  }\n}\n");
        return out.toString();
    }

    private static boolean writeIfChanged(Path target, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            if (Files.isRegularFile(target) && java.util.Arrays.equals(Files.readAllBytes(target), bytes)) {
                return false;
            }
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Player2 suggestion reference copy not written: {}", target.getFileName());
            return false;
        }
    }
}
