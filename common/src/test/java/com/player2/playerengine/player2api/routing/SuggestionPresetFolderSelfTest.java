package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.routing.ModelSuggestionStore.PresetOrigin;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.presetJson;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

/**
 * Preset folder rules R1-R4 (file eligibility, ids, the first 32 files, whole-file skips, partial entries, checked
 * choices) through the production loader {@link SuggestionPresetFolder#load}, and the merged menu through
 * {@link ModelSuggestionStore#build}. No game, no network; every folder is a fresh temporary directory.
 */
public final class SuggestionPresetFolderSelfTest {

    private SuggestionPresetFolderSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("SuggestionPresetFolderSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData builtin = RoutingTestSupport.builtin();
        builtinsOnly(builtin);
        validNewFile(builtin);
        replacementKeepsPlace(builtin);
        baseIsAlwaysTheOriginalBuiltin(builtin);
        replacementWithWrongBasedOn(builtin);
        ineligibleFilesAreIgnored(builtin);
        skipWholeFile(builtin);
        displayTextLimits(builtin);
        partialEntries(builtin);
        checkedChoices(builtin);
        patronAbsentFollowsNonPatron(builtin);
        moreThanThirtyTwoFiles(builtin);
        menuOrderIsByteOrderOfIds(builtin);
        unreadableFolder(builtin);
    }

    // ---------------------------------------------------------------------------------------------------------

    private static Path root() {
        return RoutingTestSupport.tempDir("pe-presets-");
    }

    private static Path folder(Path root) {
        return root.resolve(SuggestionPresetFolder.FOLDER_NAME);
    }

    private static SuggestionPresetFolder.Result load(Path root, BuiltinSuggestionData builtin) {
        return SuggestionPresetFolder.load(folder(root), builtin);
    }

    private static SuggestionPreset only(SuggestionPresetFolder.Result result, String id) {
        return result.presets().stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    }

    private static String skippedReason(SuggestionPresetFolder.Result result, String fileName) {
        return result.skipped().stream().filter(s -> s.fileName().equals(fileName)).map(
                SuggestionPresetFolder.SkippedFile::reason).findFirst().orElse(null);
    }

    private static void sameAsBase(SuggestionPreset preset, SuggestionPreset base, Player2Feature... except) {
        List<Player2Feature> skip = List.of(except);
        for (Player2Feature feature : Player2Feature.values()) {
            if (!skip.contains(feature)) {
                checkEquals(base.choice(feature), preset.choice(feature),
                        preset.id() + " keeps the base's choice for " + feature.key());
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    /** Test 1: no folder or an empty folder gives exactly the nine built-in presets, choice for choice. */
    private static void builtinsOnly(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            SuggestionPresetFolder.Result missing = load(root, builtin);
            check(missing.presets().isEmpty() && missing.skipped().isEmpty() && missing.folderError() == null,
                    "a missing folder is a normal load");
            Files.createDirectories(folder(root));
            SuggestionPresetFolder.Result empty = load(root, builtin);
            check(empty.presets().isEmpty() && empty.skipped().isEmpty() && empty.folderError() == null,
                    "an empty folder is a normal load");

            for (Path r : List.of(root)) {
                ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.build(r, builtin,
                        ModelSuggestionStore.SuggestionSnapshot.unavailable());
                checkEquals(ModelSuggestionStore.State.READY, snapshot.state(), "ready");
                checkEquals(ModelSuggestionStore.BUILTIN_PRESET_IDS, snapshot.presetIds(), "exactly the nine, in menu order");
                int rows = 0;
                for (String[] row : RoutingTestSupport.EXPECTED_TABLE) {
                    SuggestionPreset preset = snapshot.preset(row[0]);
                    SuggestionPreset.Choice choice = preset.choice(Player2Feature.fromKey(row[1]).orElseThrow());
                    checkEquals(row[2], choice.nonPatron(), row[0] + "/" + row[1] + " non-patron");
                    checkEquals(row[3], choice.patron(), row[0] + "/" + row[1] + " patron");
                    rows++;
                }
                checkEquals(63, rows, "63 rows");
                for (ModelSuggestionStore.PresetMenuEntry entry : snapshot.menuEntries()) {
                    checkEquals(PresetOrigin.BUILT_IN, entry.origin(), "built-in origin");
                    check(entry.nameKey() != null && entry.name() == null, "built-in labels are translation keys");
                }
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 2: a valid new file appears, uses its own choices, and inherits the rest from its base. */
    private static void validNewFile(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(folder(root).resolve("my-preset.json"), """
                    {
                      "schemaVersion": 1,
                      "name": "My preset",
                      "description": "Like Balance (test C), but GLM-5.3 plans for patrons.",
                      "basedOn": "balance-c",
                      "features": {
                        "planning-tasks": { "nonPatron": "deepseek_v3_2", "patron": "glm_5_3" }
                      }
                    }
                    """);
            SuggestionPresetFolder.Result result = load(root, builtin);
            checkEquals(0, result.skipped().size(), "nothing skipped");
            SuggestionPreset preset = only(result, "my-preset");
            check(preset != null, "the file loads");
            checkEquals(PresetOrigin.NEW, preset.origin(), "a new preset");
            checkEquals("My preset", preset.name(), "literal name as written");
            check(preset.nameKey() == null, "no translation key for a supplied name");
            checkEquals("Like Balance (test C), but GLM-5.3 plans for patrons.", preset.description(), "description");
            checkEquals("balance-c", preset.basedOn(), "base");
            checkEquals("glm_5_3", preset.choice(Player2Feature.PLANNING_TASKS).patron(), "its own patron choice");
            sameAsBase(preset, builtin.preset("balance-c"), Player2Feature.PLANNING_TASKS);
            checkEquals(0, preset.rejectedChoices(), "no rejected choice");
            checkEquals(0, preset.warnings().size(), "no warning");

            ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.build(root, builtin,
                    ModelSuggestionStore.SuggestionSnapshot.unavailable());
            checkEquals(10, snapshot.presetIds().size(), "nine built-ins plus the new preset");
            checkEquals("my-preset", snapshot.presetIds().get(9), "after the built-ins");
            check(snapshot.isLoaded("my-preset"), "a player can pick it");
            ModelSuggestionStore.PresetMenuEntry entry = snapshot.menuEntries().get(9);
            check(entry.name() != null && entry.nameKey() == null && entry.origin() == PresetOrigin.NEW,
                    "menu entry carries the literal name");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 3: balance-c.json replaces the built-in and keeps its menu place; both label forms. */
    private static void replacementKeepsPlace(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(folder(root).resolve("balance-c.json"), presetJson(null, null,
                    "{\"doing-tasks\": {\"nonPatron\": \"deepseek_v3_2\", \"patron\": \"deepseek_v3_2\"}}"));
            SuggestionPresetFolder.Result result = load(root, builtin);
            SuggestionPreset replaced = only(result, "balance-c");
            checkEquals(PresetOrigin.REPLACEMENT, replaced.origin(), "replacement origin");
            checkEquals(BuiltinSuggestionData.nameKeyFor("balance-c"), replaced.nameKey(),
                    "a replacement that omits name keeps the built-in's nameKey");
            check(replaced.name() == null, "no literal name");
            checkEquals("deepseek_v3_2", replaced.choice(Player2Feature.DOING_TASKS).nonPatron(), "its own choice");
            sameAsBase(replaced, builtin.preset("balance-c"), Player2Feature.DOING_TASKS);

            ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.build(root, builtin,
                    ModelSuggestionStore.SuggestionSnapshot.unavailable());
            checkEquals(ModelSuggestionStore.BUILTIN_PRESET_IDS, snapshot.presetIds(),
                    "a replacement adds no entry and keeps its place");
            checkEquals(5, snapshot.presetIds().indexOf("balance-c"), "still sixth");
            checkEquals(PresetOrigin.REPLACEMENT, snapshot.menuEntries().get(5).origin(), "menu entry origin");
            checkEquals("deepseek_v3_2", snapshot.preset("balance-c").choice(Player2Feature.DOING_TASKS).patron(),
                    "the snapshot serves the replacement");

            write(folder(root).resolve("balance-c.json"), presetJson("Fancy C", null, null));
            SuggestionPreset named = only(load(root, builtin), "balance-c");
            checkEquals("Fancy C", named.name(), "a replacement that gives name shows that text");
            check(named.nameKey() == null, "literal label, not a key");
            sameAsBase(named, builtin.preset("balance-c"));
            checkEquals(PresetOrigin.REPLACEMENT, named.origin(), "origin does not depend on the label kind");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 4: new files based on balance-c inherit the original built-in, whichever order they are read in. */
    private static void baseIsAlwaysTheOriginalBuiltin(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            // "a-new" sorts before balance-c.json, "z-new" after it: both read orders are exercised.
            write(folder(root).resolve("balance-c.json"), presetJson("Replaced C", null,
                    "{\"planning-tasks\": {\"nonPatron\": \"gpt_6_luna\", \"patron\": \"gpt_6_luna\"}, "
                            + "\"chat-and-personality\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            write(folder(root).resolve("a-new.json"), presetJson("A new", "balance-c", null));
            write(folder(root).resolve("z-new.json"), presetJson("Z new", "balance-c", null));
            SuggestionPresetFolder.Result result = load(root, builtin);
            checkEquals(0, result.skipped().size(), "all three load");
            SuggestionPreset original = builtin.preset("balance-c");
            sameAsBase(only(result, "a-new"), original);
            sameAsBase(only(result, "z-new"), original);
            checkEquals("gpt_6_luna", only(result, "balance-c").choice(Player2Feature.PLANNING_TASKS).nonPatron(),
                    "the replacement itself differs");
            // A replacement and the new files built from the same base never see each other.
            check(!only(result, "balance-c").choice(Player2Feature.PLANNING_TASKS).equals(
                    only(result, "a-new").choice(Player2Feature.PLANNING_TASKS)), "no inheritance through a replacement");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 5: a replacement with a wrong or missing basedOn still loads, with a warning when one was given. */
    private static void replacementWithWrongBasedOn(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(folder(root).resolve("balance-a.json"), presetJson(null, "no-such-preset", null));
            write(folder(root).resolve("budget-a.json"), "{\"schemaVersion\": 1, \"basedOn\": 7}");
            write(folder(root).resolve("budget-b.json"), "{\"schemaVersion\": 1}");
            SuggestionPresetFolder.Result result = load(root, builtin);
            checkEquals(0, result.skipped().size(), "no replacement is skipped for basedOn");
            SuggestionPreset a = only(result, "balance-a");
            checkEquals(PresetOrigin.REPLACEMENT, a.origin(), "still a replacement");
            checkEquals("balance-a", a.basedOn(), "the base is the built-in it replaces");
            checkEquals(1, a.warnings().size(), "one warning for the ignored basedOn");
            check(a.warnings().get(0).contains("basedOn"), "the warning names basedOn");
            checkEquals(1, only(result, "budget-a").warnings().size(), "a non-string basedOn is ignored with a warning");
            checkEquals(0, only(result, "budget-b").warnings().size(), "a missing basedOn is fine, no warning");
            sameAsBase(a, builtin.preset("balance-a"));
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** R2: only ordinary lowercase .json files that don't start with a dot are considered. */
    private static void ineligibleFilesAreIgnored(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            Path dir = folder(root);
            write(dir.resolve("good.json"), presetJson("Good", "budget-a", null));
            write(dir.resolve(".hidden.json"), "not json at all");
            write(dir.resolve("notes.txt"), "not json at all");
            write(dir.resolve("Loud.JSON"), "not json at all");
            write(dir.resolve("backup.json.bak"), "not json at all");
            write(dir.resolve("sub").resolve("nested.json"), presetJson("Nested", "budget-a", null));
            Files.createDirectories(dir.resolve("folder.json"));
            SuggestionPresetFolder.Result result = load(root, builtin);
            checkEquals(List.of("good"), result.presets().stream().map(SuggestionPreset::id).toList(),
                    "only good.json loads (no subfolders, no dot files, no other extensions)");
            checkEquals(0, result.skipped().size(), "ineligible names are not reported as skipped files");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 6: each whole-file skip case: skipped with its reason, the others still load. */
    private static void skipWholeFile(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            Path dir = folder(root);
            write(dir.resolve("ok.json"), presetJson("Fine", "budget-b", null));
            String ok = presetJson("Fine", "budget-b", null);
            byte[] huge = ("{\"schemaVersion\": 1, \"name\": \"Big\", \"basedOn\": \"budget-a\", \"pad\": \""
                    + "x".repeat(StrictJson.MAX_FILE_BYTES) + "\"}").getBytes(StandardCharsets.UTF_8);
            String[][] cases = {
                    // file name, content, reason must contain
                    {"badjson", "{ not json", "JSON"},
                    {"trailing", ok + " {}", "JSON"},
                    {"array-root", "[1, 2]", "root"},
                    {"string-root", "\"hello\"", "root"},
                    {"empty-file", "", "JSON"},
                    {"dup-top", "{\"schemaVersion\": 1, \"name\": \"A\", \"name\": \"B\", \"basedOn\": \"budget-a\"}",
                            "repeated"},
                    {"dup-nested", "{\"schemaVersion\": 1, \"name\": \"A\", \"basedOn\": \"budget-a\", \"features\": "
                            + "{\"doing-tasks\": {\"nonPatron\": \"gpt_6_luna\", \"nonPatron\": \"gpt_6_luna\"}}}",
                            "repeated"},
                    {"schema-missing", "{\"name\": \"A\", \"basedOn\": \"budget-a\"}", "schemaVersion"},
                    {"schema-two", "{\"schemaVersion\": 2, \"name\": \"A\", \"basedOn\": \"budget-a\"}", "schemaVersion"},
                    {"schema-text", "{\"schemaVersion\": \"1\", \"name\": \"A\", \"basedOn\": \"budget-a\"}", "schemaVersion"},
                    {"schema-bool", "{\"schemaVersion\": true, \"name\": \"A\", \"basedOn\": \"budget-a\"}", "schemaVersion"},
                    {"schema-frac", "{\"schemaVersion\": 1.5, \"name\": \"A\", \"basedOn\": \"budget-a\"}", "schemaVersion"},
                    {"name-number", "{\"schemaVersion\": 1, \"name\": 5, \"basedOn\": \"budget-a\"}", "name"},
                    {"name-empty", presetJson("", "budget-a", null), "name"},
                    {"name-blank", presetJson("   ", "budget-a", null), "name"},
                    {"name-newline", presetJson("two\nlines", "budget-a", null), "name"},
                    {"name-code", presetJson("§cRed", "budget-a", null), "name"},
                    {"desc-number", "{\"schemaVersion\": 1, \"name\": \"A\", \"basedOn\": \"budget-a\", \"description\": 4}",
                            "description"},
                    {"desc-long", presetJson("A", "budget-a", null).replace("}", ", \"description\": \"" + "d".repeat(201)
                            + "\"}"), "description"},
                    {"no-name", presetJson(null, "budget-a", null), "name"},
                    {"no-basedon", presetJson("A", null, null), "basedOn"},
                    {"bad-basedon", presetJson("A", "budget-z", null), "basedOn"},
                    {"basedon-number", "{\"schemaVersion\": 1, \"name\": \"A\", \"basedOn\": 3}", "basedOn"},
                    {"basedon-new", presetJson("A", "my-other", null), "basedOn"},
                    {"features-array", presetJson("A", "budget-a", "[]"), "features"},
                    {"features-text", presetJson("A", "budget-a", "\"x\""), "features"},
                    {"features-null", presetJson("A", "budget-a", "null"), "features"},
                    // Names that are not valid ids: reported, never read (the content is not even JSON here).
                    {"Upper", "not json", "file name"},
                    {"1abc", "not json", "file name"},
                    {"has space", "not json", "file name"},
                    {"under.score.dot", "not json", "file name"},
                    {"a".repeat(33), "not json", "file name"},
                    {"server_default", presetJson("A", "budget-a", null), "reserved"},
            };
            // At most 32 files are considered per folder, so the cases run in batches of 20 beside one good file.
            for (int from = 0; from < cases.length; from += 20) {
                Path batchRoot = root();
                try {
                    Path batchDir = folder(batchRoot);
                    write(batchDir.resolve("ok.json"), ok);
                    int to = Math.min(cases.length, from + 20);
                    for (int i = from; i < to; i++) {
                        write(batchDir.resolve(cases[i][0] + ".json"), cases[i][1]);
                    }
                    if (from == 0) {
                        writeBytes(batchDir.resolve("too-big.json"), huge);
                        writeBytes(batchDir.resolve("not-utf8.json"), new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'});
                    }
                    SuggestionPresetFolder.Result result = load(batchRoot, builtin);
                    for (int i = from; i < to; i++) {
                        String[] c = cases[i];
                        String reason = skippedReason(result, c[0] + ".json");
                        check(reason != null, "skipped: " + c[0]);
                        check(reason.contains(c[2]), "reason for " + c[0] + " mentions '" + c[2] + "' but was: " + reason);
                        check(only(result, c[0]) == null, "not loaded: " + c[0]);
                    }
                    if (from == 0) {
                        check(skippedReason(result, "too-big.json") != null
                                && skippedReason(result, "too-big.json").contains("64 KiB"), "over 64 KiB skipped with that reason");
                        check(skippedReason(result, "not-utf8.json") != null, "invalid UTF-8 skipped");
                    }
                    check(only(result, "ok") != null, "the others still load");
                    checkEquals(to - from + (from == 0 ? 2 : 0), result.skipped().size(), "exactly the broken files are skipped");
                } finally {
                    RoutingTestSupport.deleteTree(batchRoot);
                }
            }

            // A file of exactly 64 KiB is still read.
            Path edge = root();
            try {
                String head = "{\"schemaVersion\": 1, \"name\": \"Edge\", \"basedOn\": \"budget-a\", \"pad\": \"";
                String tail = "\"}";
                int padding = StrictJson.MAX_FILE_BYTES - head.length() - tail.length();
                write(folder(edge).resolve("edge.json"), head + "x".repeat(padding) + tail);
                SuggestionPresetFolder.Result edgeResult = load(edge, builtin);
                check(only(edgeResult, "edge") != null, "exactly 64 KiB loads");
                checkEquals(1, only(edgeResult, "edge").warnings().size(), "the unknown field is ignored with a warning");
            } finally {
                RoutingTestSupport.deleteTree(edge);
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static void writeBytes(Path file, byte[] content) {
        RoutingTestSupport.writeBytes(file, content);
    }

    /** R3 name and description limits count Unicode characters. */
    private static void displayTextLimits(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            Path dir = folder(root);
            String forty = "n".repeat(40);
            String fortyEmoji = "😀".repeat(40); // 40 characters, 80 UTF-16 units
            write(dir.resolve("forty.json"), presetJson(forty, "budget-a", null));
            write(dir.resolve("forty-emoji.json"), presetJson(fortyEmoji, "budget-a", null));
            write(dir.resolve("forty-one.json"), presetJson(forty + "n", "budget-a", null));
            write(dir.resolve("emoji-41.json"), presetJson(fortyEmoji + "😀", "budget-a", null));
            write(dir.resolve("unicode.json"), presetJson("Ausgewogen äöü 中文", "budget-a", null));
            write(dir.resolve("desc-200.json"), presetJson("D", "budget-a", null).replace("}", ", \"description\": \""
                    + "d".repeat(200) + "\"}"));
            write(dir.resolve("desc-empty.json"), presetJson("D", "budget-a", null).replace("}", ", \"description\": \"\"}"));
            write(dir.resolve("desc-newline.json"), presetJson("D", "budget-a", null).replace("}",
                    ", \"description\": \"a\\nb\"}"));
            write(dir.resolve("desc-code.json"), presetJson("D", "budget-a", null).replace("}",
                    ", \"description\": \"§a green\"}"));
            SuggestionPresetFolder.Result result = load(root, builtin);
            check(only(result, "forty") != null, "40 characters accepted");
            check(only(result, "forty-emoji") != null, "40 characters of two UTF-16 units each accepted");
            check(skippedReason(result, "forty-one.json") != null, "41 characters rejected");
            check(skippedReason(result, "emoji-41.json") != null, "41 emoji rejected");
            check(only(result, "unicode") != null, "non-ASCII letters accepted");
            checkEquals("Ausgewogen äöü 中文", only(result, "unicode").name(), "kept as written");
            check(only(result, "desc-200") != null, "200 characters of description accepted");
            check(only(result, "desc-empty") != null, "an empty description is fine");
            check(skippedReason(result, "desc-newline.json") != null, "a line break in the description rejected");
            check(skippedReason(result, "desc-code.json") != null, "a formatting code in the description rejected");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 7: partial entries, and every request still carries a suggestion. */
    private static void partialEntries(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            SuggestionPreset base = builtin.preset("balance-b");
            write(folder(root).resolve("partial.json"), presetJson("Partial", "balance-b", """
                    {
                      "chat-and-personality": { "nonPatron": "deepseek_v3_2", "patron": "gemini_3_5_flash" },
                      "doing-tasks": { "patron": "glm_5_3" },
                      "planning-tasks": { "nonPatron": null, "patron": null },
                      "summaries-and-labels": "claude-haiku-5-5",
                      "long-term-memory": {},
                      "finding-actions": { "nonPatron": 5, "patron": ["x"] },
                      "mod-knowledge": { "nonPatron": "deepseek_v3_2", "color": "blue" },
                      "not-a-feature": { "nonPatron": "gpt_6_luna" }
                    }
                    """));
            SuggestionPresetFolder.Result result = load(root, builtin);
            checkEquals(0, result.skipped().size(), "partial entries never skip the file");
            SuggestionPreset p = only(result, "partial");

            // One valid and one invalid choice: only the invalid one falls back.
            checkEquals("deepseek_v3_2", p.choice(Player2Feature.CHAT_AND_PERSONALITY).nonPatron(), "valid choice kept");
            checkEquals(base.choice(Player2Feature.CHAT_AND_PERSONALITY).patron(),
                    p.choice(Player2Feature.CHAT_AND_PERSONALITY).patron(), "the Google choice falls back to the base");
            // Only patron given: non-patron from the base.
            checkEquals(base.choice(Player2Feature.DOING_TASKS).nonPatron(), p.choice(Player2Feature.DOING_TASKS).nonPatron(),
                    "only patron given: non-patron from the base");
            checkEquals("glm_5_3", p.choice(Player2Feature.DOING_TASKS).patron(), "only patron given: patron used");
            // null never means "send nothing".
            checkEquals(base.choice(Player2Feature.PLANNING_TASKS), p.choice(Player2Feature.PLANNING_TASKS),
                    "null falls back to the base for both choices");
            // Not an object: both from the base, with a warning.
            checkEquals(base.choice(Player2Feature.SUMMARIES_AND_LABELS), p.choice(Player2Feature.SUMMARIES_AND_LABELS),
                    "a value that isn't an object falls back to the base");
            checkEquals(base.choice(Player2Feature.LONG_TERM_MEMORY), p.choice(Player2Feature.LONG_TERM_MEMORY),
                    "an empty entry is the base");
            checkEquals(base.choice(Player2Feature.FINDING_ACTIONS), p.choice(Player2Feature.FINDING_ACTIONS),
                    "non-string choices fall back to the base");
            checkEquals("deepseek_v3_2", p.choice(Player2Feature.MOD_KNOWLEDGE).nonPatron(), "unknown field beside a good choice");

            // Counts: Google, null, null, five... = rejected given choices.
            checkEquals(1 + 2 + 2, p.rejectedChoices(), "rejected: Google (1), two nulls (2), two non-strings (2)");
            long warningsAbout = p.warnings().stream().filter(w -> w.contains("planning-tasks")).count();
            checkEquals(2L, warningsAbout, "one warning per rejected null choice");
            check(p.warnings().stream().anyMatch(w -> w.contains("summaries-and-labels") && w.contains("not an object")),
                    "warning for the non-object entry");
            check(p.warnings().stream().anyMatch(w -> w.contains("not-a-feature")), "unknown feature key warned about");
            check(p.warnings().stream().anyMatch(w -> w.contains("color")), "unknown entry field warned about");

            // Every feature has both choices: every request still carries a suggestion.
            for (Player2Feature feature : Player2Feature.values()) {
                SuggestionPreset.Choice choice = p.choice(feature);
                check(choice != null && Player2RoutingHeaders.isValidModelId(choice.nonPatron())
                        && Player2RoutingHeaders.isValidModelId(choice.patron()), "valid choice pair for " + feature.key());
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 8: Google, patron-only for non-patrons and 3.70 J/k+ are rejected one choice at a time; unknown ids pass. */
    private static void checkedChoices(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            SuggestionPreset base = builtin.preset("budget-b");
            write(folder(root).resolve("checked.json"), presetJson("Checked", "budget-b", """
                    {
                      "chat-and-personality": { "nonPatron": "gemini_3_5_flash", "patron": "claude-haiku-5-5" },
                      "doing-tasks": { "nonPatron": "glm_5_3", "patron": "glm_5_3" },
                      "planning-tasks": { "nonPatron": "deepseek_v3_2", "patron": "claude-opus-5-5" },
                      "summaries-and-labels": { "nonPatron": "claude-opus-5-5__anthropic", "patron": "gemma_x" },
                      "long-term-memory": { "nonPatron": "brand_new_model", "patron": "brand_newer_model" },
                      "finding-actions": { "nonPatron": "has space" },
                      "mod-knowledge": { "nonPatron": "glm_5_3__inceptron" }
                    }
                    """));
            SuggestionPreset p = only(load(root, builtin), "checked");
            check(p != null, "the file loads");

            // Google non-patron falls back; the patron half is kept.
            checkEquals(base.choice(Player2Feature.CHAT_AND_PERSONALITY).nonPatron(),
                    p.choice(Player2Feature.CHAT_AND_PERSONALITY).nonPatron(), "Google rejected");
            checkEquals("claude-haiku-5-5", p.choice(Player2Feature.CHAT_AND_PERSONALITY).patron(), "patron half kept");
            // Patron-only: rejected for the non-patron column, accepted for the patron column.
            checkEquals(base.choice(Player2Feature.DOING_TASKS).nonPatron(), p.choice(Player2Feature.DOING_TASKS).nonPatron(),
                    "patron-only model rejected for non-patrons");
            checkEquals("glm_5_3", p.choice(Player2Feature.DOING_TASKS).patron(), "patron-only model accepted for patrons");
            // Frontier: rejected in either column.
            checkEquals("deepseek_v3_2", p.choice(Player2Feature.PLANNING_TASKS).nonPatron(), "non-patron kept");
            checkEquals(base.choice(Player2Feature.PLANNING_TASKS).patron(), p.choice(Player2Feature.PLANNING_TASKS).patron(),
                    "a 3.70 J/k model is rejected for patrons too");
            checkEquals(base.choice(Player2Feature.SUMMARIES_AND_LABELS), p.choice(Player2Feature.SUMMARIES_AND_LABELS),
                    "frontier provider id and Google patron choice both rejected");
            // Unknown ids: accepted, one warning for the entry.
            checkEquals("brand_new_model", p.choice(Player2Feature.LONG_TERM_MEMORY).nonPatron(), "unknown id accepted");
            checkEquals("brand_newer_model", p.choice(Player2Feature.LONG_TERM_MEMORY).patron(), "unknown id accepted (patron)");
            // Malformed id.
            checkEquals(base.choice(Player2Feature.FINDING_ACTIONS), p.choice(Player2Feature.FINDING_ACTIONS),
                    "an id with a space is rejected");
            // Patron-only provider id: rejected for non-patrons.
            checkEquals(base.choice(Player2Feature.MOD_KNOWLEDGE).nonPatron(), p.choice(Player2Feature.MOD_KNOWLEDGE).nonPatron(),
                    "a provider id of a patron-only model is rejected for non-patrons");
            checkEquals("glm_5_3__inceptron", p.choice(Player2Feature.MOD_KNOWLEDGE).patron(),
                    "patron absent: patrons get the same model, which passes the patron-column checks");

            // Rejected: gemini (1), glm np (1), opus patron (1), opus provider np + gemma patron (2),
            // "has space" (1), glm provider np (1) = 7.
            checkEquals(7, p.rejectedChoices(), "seven given choices rejected");
            // Unknown ids: 2 in long-term-memory plus the followed provider id in mod-knowledge (not in the shipped data).
            checkEquals(3, p.uncheckedChoices(), "three ids are unchecked");
            long unknownWarnings = p.warnings().stream().filter(w -> w.contains("brand_new")).count();
            checkEquals(2L, unknownWarnings, "one warning per unknown id");
            check(p.warnings().stream().anyMatch(w -> w.contains("brand_new_model") && w.contains("not checked")),
                    "the warning says it was not checked against a catalog");
            for (String warning : p.warnings()) {
                check(warning.length() < 400, "warnings stay short and bounded");
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** R3: when {@code patron} is absent and {@code nonPatron} is given, patrons get the same model (if it passes). */
    private static void patronAbsentFollowsNonPatron(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            SuggestionPreset base = builtin.preset("performance-a");
            write(folder(root).resolve("follow.json"), presetJson("Follow", "performance-a", """
                    {
                      "chat-and-personality": { "nonPatron": "deepseek_v3_2" },
                      "doing-tasks": { "nonPatron": "gemini_3_5_flash" },
                      "planning-tasks": { "nonPatron": "brand_new_model" },
                      "summaries-and-labels": { "nonPatron": "glm_5_3" },
                      "long-term-memory": { "patron": "glm_5_3" }
                    }
                    """));
            SuggestionPreset p = only(load(root, builtin), "follow");
            checkEquals("deepseek_v3_2", p.choice(Player2Feature.CHAT_AND_PERSONALITY).nonPatron(), "non-patron given");
            checkEquals("deepseek_v3_2", p.choice(Player2Feature.CHAT_AND_PERSONALITY).patron(),
                    "patron absent: patrons get the same model");
            checkEquals(base.choice(Player2Feature.DOING_TASKS), p.choice(Player2Feature.DOING_TASKS),
                    "a Google non-patron choice is rejected for both columns: the base's patron choice stays");
            checkEquals("brand_new_model", p.choice(Player2Feature.PLANNING_TASKS).patron(), "unknown id followed too");
            checkEquals(base.choice(Player2Feature.SUMMARIES_AND_LABELS).nonPatron(),
                    p.choice(Player2Feature.SUMMARIES_AND_LABELS).nonPatron(), "patron-only id rejected for non-patrons");
            checkEquals("glm_5_3", p.choice(Player2Feature.SUMMARIES_AND_LABELS).patron(),
                    "but patrons may use it (after the patron-column checks)");
            checkEquals(base.choice(Player2Feature.LONG_TERM_MEMORY).nonPatron(), p.choice(Player2Feature.LONG_TERM_MEMORY).nonPatron(),
                    "non-patron absent: the base's choice");
            sameAsBase(p, base, Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.PLANNING_TASKS,
                    Player2Feature.SUMMARIES_AND_LABELS, Player2Feature.LONG_TERM_MEMORY);
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 9: the first 32 eligible files by name use up the places, broken ones included. */
    private static void moreThanThirtyTwoFiles(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            Path dir = folder(root);
            // Written in reverse so directory order cannot matter. p05 is broken; balance-a replaces a built-in.
            for (int i = 36; i >= 1; i--) {
                String id = String.format("p%02d", i);
                write(dir.resolve(id + ".json"), i == 5 ? "{ broken" : presetJson("Preset " + i, "budget-c", null));
            }
            write(dir.resolve("balance-a.json"), presetJson("Replaced A", null, null));
            SuggestionPresetFolder.Result result = load(root, builtin);
            // Eligible: balance-a + p01..p36 = 37. The first 32 are balance-a + p01..p31.
            checkEquals(31, result.presets().size(), "balance-a + p01..p31 minus the broken p05 = 31 loaded");
            check(only(result, "balance-a") != null && only(result, "p31") != null, "inside the limit");
            check(only(result, "p32") == null, "p32 is the 33rd eligible file");
            checkEquals(6, result.skipped().size(), "p05 (broken) + p32..p36 (beyond the limit)");
            for (int i = 32; i <= 36; i++) {
                String reason = skippedReason(result, String.format("p%02d.json", i));
                check(reason != null && reason.contains("32"), "beyond the limit: p" + i);
            }
            check(skippedReason(result, "p05.json") != null && !skippedReason(result, "p05.json").contains("limit"),
                    "the broken file is skipped for its own reason and still used up its place");

            // Exactly 32 new valid files: all load, 41 presets in total, none is skipped.
            Path full = root();
            try {
                for (int i = 1; i <= 32; i++) {
                    write(folder(full).resolve(String.format("q%02d.json", i)), presetJson("Q " + i, "budget-a", null));
                }
                ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.build(full, builtin,
                        ModelSuggestionStore.SuggestionSnapshot.unavailable());
                checkEquals(ModelSuggestionStore.MAX_LOADED_PRESETS, snapshot.presets().size(), "nine built-ins + 32 = 41");
                checkEquals(0, snapshot.skippedFiles().size(), "nothing skipped at exactly 32");
                write(folder(full).resolve("q33.json"), presetJson("Q 33", "budget-a", null));
                snapshot = ModelSuggestionStore.build(full, builtin, ModelSuggestionStore.SuggestionSnapshot.unavailable());
                checkEquals(41, snapshot.presets().size(), "a 33rd file does not make 42");
                checkEquals(1, snapshot.skippedFiles().size(), "the 33rd is skipped");
            } finally {
                RoutingTestSupport.deleteTree(full);
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Files are selected in file-name byte order; the menu lists the extra presets by id in byte order. */
    private static void menuOrderIsByteOrderOfIds(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            Path dir = folder(root);
            for (String id : new String[] {"ab", "a_b", "a-b", "a", "a1", "z", "b2"}) {
                write(dir.resolve(id + ".json"), presetJson("N " + id, "budget-a", null));
            }
            ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.build(root, builtin,
                    ModelSuggestionStore.SuggestionSnapshot.unavailable());
            List<String> extras = new ArrayList<>(snapshot.presetIds().subList(9, snapshot.presetIds().size()));
            // '-' (0x2D) < '1' (0x31) < '_' (0x5F) < 'b' (0x62); the ".json" suffix plays no part in the menu order.
            checkEquals(List.of("a", "a-b", "a1", "a_b", "ab", "b2", "z"), extras, "extras sorted by id in byte order");
            checkEquals(ModelSuggestionStore.BUILTIN_PRESET_IDS, snapshot.presetIds().subList(0, 9), "built-ins first");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 13 (loader level): a folder path that can't be listed is a reported error, not an empty folder. */
    private static void unreadableFolder(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(folder(root), "this is a file where the folder should be");
            SuggestionPresetFolder.Result result = load(root, builtin);
            check(result.folderError() != null, "the error is reported");
            check(result.presets().isEmpty(), "no presets from an unreadable folder");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }
}
