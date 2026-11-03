package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.routing.ModelSuggestionStore.SuggestionSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

/**
 * The owner's {@code surge_schedule.json} through the production loader and a real snapshot build: per-model
 * overrides, whole-file rejections, rule rejections, window checks, and the guarantee that the file (and the reference
 * copy) is never written or read back. Every case uses a fresh temporary {@code playerengine/} root.
 */
public final class SurgeScheduleFileSelfTest {
    private static final String FLASH = "deepseek_v4_1_flash";
    private static final String PRO = "deepseek_v4_pro";
    private static final String ATLAS = "deepseek_v4_1_flash__atlascloud";
    private static final String WEEKDAYS = "[\"MONDAY\",\"TUESDAY\",\"WEDNESDAY\",\"THURSDAY\",\"FRIDAY\"]";

    private SurgeScheduleFileSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("SurgeScheduleFileSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData builtin = RoutingTestSupport.builtin();
        absentFile(builtin);
        validReplacementAndOmittedModel(builtin);
        explicitEmptyWindowsTurnsSwitchingOff(builtin);
        oneInvalidWindowRejectsThatModelOnly(builtin);
        windowValidation(builtin);
        wholeFileRejections(builtin);
        duplicateKeysRejectTheFile(builtin);
        duplicateModelsRejectBothRules(builtin);
        targetRules(builtin);
        modelRules(builtin);
        multiplierAndUnknownFields(builtin);
        schemaVersionChecks(builtin);
        sizeAndEncoding(builtin);
        fileIsNeverWrittenOrReadBack(builtin);
        referenceCopyRoundTrips(builtin);
        widenedWindowEdge(builtin);
    }

    // ---------------------------------------------------------------------------------------------------------

    private static Path root() {
        return RoutingTestSupport.tempDir("pe-surge-");
    }

    private static SuggestionSnapshot build(Path root, BuiltinSuggestionData builtin) {
        return ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
    }

    private static String rule(String model, String multiplier, String target, String windows) {
        StringBuilder out = new StringBuilder("{");
        if (model != null) {
            out.append("\"model\": ").append(model).append(", ");
        }
        if (multiplier != null) {
            out.append("\"multiplier\": ").append(multiplier).append(", ");
        }
        if (target != null) {
            out.append("\"target\": ").append(target).append(", ");
        }
        if (windows != null) {
            out.append("\"windowsUtc\": ").append(windows).append(", ");
        }
        out.setLength(out.length() - 2);
        return out.append("}").toString();
    }

    private static String q(String text) {
        return "\"" + text + "\"";
    }

    private static String window(String days, String start, String end) {
        return "{\"days\": " + days + ", \"start\": " + start + ", \"end\": " + end + "}";
    }

    private static String file(String rules) {
        return "{\"schemaVersion\": 1, \"rules\": [" + rules + "]}";
    }

    private static String flashRule(String windows) {
        return rule(q(FLASH), "2.0", q(ATLAS), windows);
    }

    private static SurgeSchedule.Rule rule(SuggestionSnapshot snapshot, String model) {
        return snapshot.schedule().ruleForExactModel(model);
    }

    private static boolean builtinKept(SuggestionSnapshot snapshot, BuiltinSuggestionData builtin, String model) {
        return builtin.surgeSchedule().ruleForExactModel(model).equals(rule(snapshot, model));
    }

    /** Applies the schedule to {@code model} at {@code iso} for an enabled payer. */
    private static String at(SuggestionSnapshot snapshot, String model, String iso) {
        return SurgeRouter.apply(model, snapshot.schedule(), true, Instant.parse(iso));
    }

    // 2026-10-26 is a Monday; 2026-10-31 a Saturday.
    private static final String MON_0200 = "2026-10-26T02:00:00Z";
    private static final String MON_0500 = "2026-10-26T05:00:00Z";

    // ---------------------------------------------------------------------------------------------------------

    private static void absentFile(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.ABSENT, snapshot.surgeFileStatus(), "no file: nothing to report");
            check(snapshot.surgeFileProblem() == null, "no problem");
            checkEquals(builtin.surgeSchedule().rules(), snapshot.schedule().rules(), "the built-in schedule applies");
            // A directory where the file should be is a read error: rejected, built-in schedule.
            Files.createDirectories(root.resolve(SurgeScheduleFile.FILE_NAME));
            SuggestionSnapshot directory = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.REJECTED, directory.surgeFileStatus(), "a directory is not a schedule");
            checkEquals(builtin.surgeSchedule().rules(), directory.schedule().rules(), "built-in schedule");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** A valid rule replaces the built-in rule of the same model; a model the file omits keeps its built-in rule. */
    private static void validReplacementAndOmittedModel(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule("[" + window(WEEKDAYS, q("03:00"), q("05:00"))
                    + "]")));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "applied");
            checkEquals(2, snapshot.schedule().rules().size(), "still two models");
            SurgeSchedule.Rule flash = rule(snapshot, FLASH);
            checkEquals(1, flash.windows().size(), "the file's windows replace the built-in ones");
            checkEquals(ATLAS, flash.target(), "target");
            check(builtinKept(snapshot, builtin, PRO), "deepseek_v4_pro is not named: its built-in rule stays");
            // The built-in 01:00-04:00 window no longer applies to Flash; 03:00-05:00 does.
            checkEquals(FLASH, at(snapshot, FLASH, "2026-10-26T02:00:00Z"), "02:00 is outside the new window");
            checkEquals(ATLAS, at(snapshot, FLASH, "2026-10-26T04:30:00Z"), "04:30 is inside the new window");
            checkEquals(FLASH, at(snapshot, FLASH, "2026-10-26T05:00:00Z"), "05:00 is the exclusive end");
            checkEquals(0, snapshot.warnings().size(), "nothing to warn about");
            // The built-in data is not changed by an override (R1).
            checkEquals(2, builtin.surgeSchedule().ruleForExactModel(FLASH).windows().size(), "built-in rule intact");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Only an explicit, valid "windowsUtc": [] turns switching off for that model. */
    private static void explicitEmptyWindowsTurnsSwitchingOff(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule("[]")));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "applied");
            checkEquals(0, rule(snapshot, FLASH).windows().size(), "the rule exists with no windows");
            checkEquals(FLASH, at(snapshot, FLASH, MON_0200), "no switch for the disabled model");
            checkEquals(PRO, at(snapshot, PRO, MON_0200), "Pro never switches (no target)");
            check(builtinKept(snapshot, builtin, PRO), "other model keeps its built-in rule");

            // Missing "windowsUtc" does not disable anything: it rejects the whole file.
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(rule(q(FLASH), "2.0", q(ATLAS), null)));
            SuggestionSnapshot missing = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.REJECTED, missing.surgeFileStatus(), "missing windowsUtc rejects the file");
            checkEquals(ATLAS, at(missing, FLASH, MON_0200), "the built-in schedule is used");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** A non-empty windowsUtc with one invalid window rejects that model's whole override. */
    private static void oneInvalidWindowRejectsThatModelOnly(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            String good = window(WEEKDAYS, q("03:00"), q("05:00"));
            String bad = window(WEEKDAYS, q("05:00"), q("03:00"));
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(
                    flashRule("[" + good + ", " + bad + "]") + ", "
                            + rule(q(PRO), "2.0", "null", "[" + good + "]")));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "the file itself is fine");
            check(builtinKept(snapshot, builtin, FLASH), "Flash: the built-in rule stays, valid window not kept");
            checkEquals(ATLAS, at(snapshot, FLASH, MON_0200), "built-in 01:00-04:00 window still applies");
            checkEquals(FLASH, at(snapshot, FLASH, MON_0500), "the rejected override's 03:00-05:00 window is not used");
            checkEquals(1, rule(snapshot, PRO).windows().size(), "the other model's valid override is applied");
            check(snapshot.warnings().stream().anyMatch(w -> w.contains(FLASH) && w.contains("rejected")),
                    "one WARN names the rejected model");
            checkEquals(1L, snapshot.warnings().stream().filter(w -> w.contains(FLASH)).count(), "exactly one warning");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static void windowValidation(BuiltinSuggestionData builtin) {
        String[][] invalid = {
                {"empty days", window("[]", q("01:00"), q("04:00"))},
                {"days not an array", window(q("MONDAY"), q("01:00"), q("04:00"))},
                {"unknown day", window("[\"FUNDAY\"]", q("01:00"), q("04:00"))},
                {"lowercase day", window("[\"monday\"]", q("01:00"), q("04:00"))},
                {"day not a string", window("[1]", q("01:00"), q("04:00"))},
                {"start missing", "{\"days\": " + WEEKDAYS + ", \"end\": \"04:00\"}"},
                {"end missing", "{\"days\": " + WEEKDAYS + ", \"start\": \"01:00\"}"},
                {"start not HH:MM", window(WEEKDAYS, q("1:00"), q("04:00"))},
                {"end with seconds", window(WEEKDAYS, q("01:00"), q("04:00:00"))},
                {"hour 25", window(WEEKDAYS, q("01:00"), q("25:00"))},
                {"minute 60", window(WEEKDAYS, q("01:60"), q("04:00"))},
                {"24:00 as start", window(WEEKDAYS, q("24:00"), q("24:00"))},
                {"24:30 as end", window(WEEKDAYS, q("23:00"), q("24:30"))},
                {"start equals end", window(WEEKDAYS, q("04:00"), q("04:00"))},
                {"start after end", window(WEEKDAYS, q("22:00"), q("02:00"))},
                {"numbers instead of text", window(WEEKDAYS, "1", "4")},
                {"window not an object", "\"01:00-04:00\""},
        };
        for (String[] c : invalid) {
            Path root = root();
            try {
                write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule("[" + c[1] + "]")));
                SuggestionSnapshot snapshot = build(root, builtin);
                check(snapshot.surgeFileStatus() == SurgeScheduleFile.Status.APPLIED, c[0] + ": the file is still read");
                check(builtinKept(snapshot, builtin, FLASH), c[0] + ": the rule is rejected, the built-in stays");
                check(!snapshot.warnings().isEmpty(), c[0] + ": warned");
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
        // 24:00 is a valid end; the window then runs to the end of the day.
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule("[" + window("[\"SATURDAY\"]", q("22:00"), q("24:00"))
                    + "]")));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(0, snapshot.warnings().size(), "24:00 as an end is valid");
            checkEquals(ATLAS, at(snapshot, FLASH, "2026-10-31T23:59:59.999Z"), "last millisecond of Saturday is inside");
            checkEquals(FLASH, at(snapshot, FLASH, "2026-11-01T00:00:00Z"), "Sunday 00:00 is outside");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** File-level problems: the file is rejected and the built-in schedule applies, WARN once, file untouched. */
    private static void wholeFileRejections(BuiltinSuggestionData builtin) {
        String okWindows = "[" + window(WEEKDAYS, q("03:00"), q("05:00")) + "]";
        String[][] cases = {
                {"not JSON", "{ nope"},
                {"empty file", ""},
                {"array root", "[]"},
                {"string root", "\"rules\""},
                {"rules missing", "{\"schemaVersion\": 1}"},
                {"rules is an object", "{\"schemaVersion\": 1, \"rules\": {}}"},
                {"rules is text", "{\"schemaVersion\": 1, \"rules\": \"none\"}"},
                {"rules is null", "{\"schemaVersion\": 1, \"rules\": null}"},
                {"a rule is not an object", file(flashRule(okWindows) + ", 7")},
                {"a rule is null", file(flashRule(okWindows) + ", null")},
                {"windowsUtc missing", file(rule(q(PRO), "2.0", "null", null))},
                {"windowsUtc is an object", file(rule(q(PRO), "2.0", "null", "{}"))},
                {"windowsUtc is text", file(rule(q(PRO), "2.0", "null", q("always")))},
                {"windowsUtc is null", file(rule(q(PRO), "2.0", "null", "null"))},
                {"one good rule beside a bad windowsUtc", file(flashRule(okWindows) + ", "
                        + rule(q(PRO), "2.0", "null", "5"))},
        };
        for (String[] c : cases) {
            Path root = root();
            try {
                Path path = write(root.resolve(SurgeScheduleFile.FILE_NAME), c[1]);
                byte[] before = readAll(path);
                SuggestionSnapshot snapshot = build(root, builtin);
                checkEquals(SurgeScheduleFile.Status.REJECTED, snapshot.surgeFileStatus(), c[0] + ": whole file rejected");
                check(snapshot.surgeFileProblem() != null && !snapshot.surgeFileProblem().isBlank(), c[0] + ": reason given");
                checkEquals(builtin.surgeSchedule().rules(), snapshot.schedule().rules(), c[0] + ": built-in schedule used");
                checkEquals(ATLAS, at(snapshot, FLASH, MON_0200), c[0] + ": built-in behaviour");
                check(java.util.Arrays.equals(before, readAll(path)), c[0] + ": the file is not rewritten");
                check(snapshot.presetIds().equals(ModelSuggestionStore.BUILTIN_PRESET_IDS),
                        c[0] + ": presets are unaffected by a bad surge file");
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
    }

    private static byte[] readAll(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void duplicateKeysRejectTheFile(BuiltinSuggestionData builtin) {
        String okWindows = "[" + window(WEEKDAYS, q("03:00"), q("05:00")) + "]";
        String[][] cases = {
                {"top-level schemaVersion", "{\"schemaVersion\": 1, \"schemaVersion\": 1, \"rules\": []}"},
                {"top-level rules", "{\"schemaVersion\": 1, \"rules\": [], \"rules\": []}"},
                {"inside a rule", "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"" + FLASH + "\", \"model\": \"" + PRO
                        + "\", \"target\": null, \"windowsUtc\": " + okWindows + "}]}"},
                {"inside a window", "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"" + FLASH + "\", \"target\": null, "
                        + "\"windowsUtc\": [{\"days\": " + WEEKDAYS + ", \"start\": \"01:00\", \"start\": \"02:00\", "
                        + "\"end\": \"04:00\"}]}]}"},
        };
        for (String[] c : cases) {
            Path root = root();
            try {
                write(root.resolve(SurgeScheduleFile.FILE_NAME), c[1]);
                SuggestionSnapshot snapshot = build(root, builtin);
                checkEquals(SurgeScheduleFile.Status.REJECTED, snapshot.surgeFileStatus(), "duplicate key " + c[0]);
                check(snapshot.surgeFileProblem().contains("repeated"), "reason names the repeated key: " + c[0]);
                checkEquals(builtin.surgeSchedule().rules(), snapshot.schedule().rules(), "built-in schedule: " + c[0]);
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
    }

    /** Two rules for the same model: both rejected, the built-in rule stays; other rules are unaffected. */
    private static void duplicateModelsRejectBothRules(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            String w = "[" + window(WEEKDAYS, q("03:00"), q("05:00")) + "]";
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule(w) + ", " + flashRule("[]") + ", "
                    + rule(q(PRO), "2.0", "null", w)));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "the file is read");
            check(builtinKept(snapshot, builtin, FLASH), "neither duplicate applies; the built-in rule stays");
            checkEquals(1, rule(snapshot, PRO).windows().size(), "the unique rule applies");
            checkEquals(2L, snapshot.warnings().stream().filter(w2 -> w2.contains(FLASH)).count(), "one WARN per rejected rule");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** target: missing rejects the rule, null keeps DeepSeek, a provider of the same model is accepted, others rejected. */
    private static void targetRules(BuiltinSuggestionData builtin) {
        String w = "[" + window(WEEKDAYS, q("01:00"), q("04:00")) + "]";

        // Accepted shapes.
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(rule(q(FLASH), "2.0", q(FLASH + "__deepinfra"), w)));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(FLASH + "__deepinfra", rule(snapshot, FLASH).target(), "another provider of the same model");
            checkEquals(FLASH + "__deepinfra", at(snapshot, FLASH, MON_0200), "switches to it inside the window");
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(rule(q(FLASH), "2.0", "null", w)));
            SuggestionSnapshot keep = build(root, builtin);
            check(rule(keep, FLASH) != null && rule(keep, FLASH).target() == null, "target null is accepted");
            checkEquals(FLASH, at(keep, FLASH, MON_0200), "null target keeps DeepSeek");
            checkEquals(0, keep.warnings().size(), "no warning for a null target");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }

        String[][] rejected = {
                {"target missing", rule(q(FLASH), "2.0", null, w)},
                {"target is another model's provider", rule(q(FLASH), "2.0", q(PRO + "__deepinfra"), w)},
                {"target is the model itself", rule(q(FLASH), "2.0", q(FLASH), w)},
                {"target is the model plus empty provider", rule(q(FLASH), "2.0", q(FLASH + "__"), w)},
                {"target is a number", rule(q(FLASH), "2.0", "7", w)},
                {"target is an object", rule(q(FLASH), "2.0", "{}", w)},
                {"target malformed (space)", rule(q(FLASH), "2.0", q(FLASH + "__a b"), w)},
                {"target empty", rule(q(FLASH), "2.0", q(""), w)},
                {"target over 128 bytes", rule(q(FLASH), "2.0", q(FLASH + "__" + "x".repeat(128)), w)},
                {"target is a frontier provider", rule(q("claude-opus-5-5"), "2.0", q("claude-opus-5-5__anthropic"), w)},
        };
        for (String[] c : rejected) {
            Path r = root();
            try {
                write(r.resolve(SurgeScheduleFile.FILE_NAME), file(c[1]));
                SuggestionSnapshot snapshot = build(r, builtin);
                checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), c[0] + ": the file is read");
                if (c[1].contains("claude-opus")) {
                    check(rule(snapshot, "claude-opus-5-5") == null, c[0] + ": no rule is created");
                } else {
                    check(builtinKept(snapshot, builtin, FLASH), c[0] + ": the built-in rule stays");
                }
                check(!snapshot.warnings().isEmpty(), c[0] + ": a WARN explains the rejection");
            } finally {
                RoutingTestSupport.deleteTree(r);
            }
        }
    }

    private static void modelRules(BuiltinSuggestionData builtin) {
        String w = "[" + window(WEEKDAYS, q("01:00"), q("04:00")) + "]";
        String[][] rejected = {
                {"model missing", rule(null, "2.0", "null", w)},
                {"model is a number", rule("5", "2.0", "null", w)},
                {"model is null", rule("null", "2.0", "null", w)},
                {"model is a provider id", rule(q(FLASH + "__atlascloud"), "2.0", "null", w)},
                {"model is Google", rule(q("gemini_3_5_flash"), "2.0", "null", w)},
                {"model is Gemma (any case)", rule(q("Gemma_x"), "2.0", "null", w)},
                {"model has a space", rule(q("deep seek"), "2.0", "null", w)},
                {"model is empty", rule(q(""), "2.0", "null", w)},
                {"model over 128 bytes", rule(q("m".repeat(129)), "2.0", "null", w)},
        };
        for (String[] c : rejected) {
            Path root = root();
            try {
                // A valid rule for Pro beside it proves the bad rule alone is rejected.
                write(root.resolve(SurgeScheduleFile.FILE_NAME), file(c[1] + ", " + rule(q(PRO), "2.0", "null", "[]")));
                SuggestionSnapshot snapshot = build(root, builtin);
                checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), c[0] + ": file read");
                checkEquals(2, snapshot.schedule().rules().size(), c[0] + ": no rule added for the bad model");
                check(builtinKept(snapshot, builtin, FLASH), c[0] + ": Flash untouched");
                checkEquals(0, rule(snapshot, PRO).windows().size(), c[0] + ": the valid rule beside it is applied");
                check(!snapshot.warnings().isEmpty(), c[0] + ": warned");
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
        // A model the built-in data has no rule for can get one from the file.
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(rule(q("new_model"), "1.5", q("new_model__other"), w)));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(3, snapshot.schedule().rules().size(), "a new model's rule is added");
            checkEquals("new_model__other", at(snapshot, "new_model", MON_0200), "and it switches");
            checkEquals(0, snapshot.warnings().size(), "no warning");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static void multiplierAndUnknownFields(BuiltinSuggestionData builtin) {
        String w = "[" + window(WEEKDAYS, q("03:00"), q("05:00")) + "]";
        for (String bad : new String[] {"0", "-1", q("2"), "null", "true"}) {
            Path root = root();
            try {
                write(root.resolve(SurgeScheduleFile.FILE_NAME), file(rule(q(FLASH), bad, q(ATLAS), w)));
                SuggestionSnapshot snapshot = build(root, builtin);
                check(builtinKept(snapshot, builtin, FLASH), "multiplier " + bad + " rejects the rule");
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
        Path root = root();
        try {
            // "enabled" has no effect: it is an unknown field, ignored with a WARN, at the top and inside a rule.
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"enabled\": false, \"rules\": ["
                    + "{\"model\": \"" + FLASH + "\", \"multiplier\": 3, \"enabled\": false, \"leadMinutes\": 5, "
                    + "\"target\": \"" + ATLAS + "\", \"windowsUtc\": " + w + "}]}");
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "applied");
            checkEquals(3.0, rule(snapshot, FLASH).multiplier(), "informational multiplier kept");
            checkEquals(ATLAS, at(snapshot, FLASH, "2026-10-26T04:00:00Z"), "the rule is in force despite 'enabled'");
            check(snapshot.warnings().stream().anyMatch(x -> x.contains("enabled")), "unknown top-level field warned");
            check(snapshot.warnings().stream().anyMatch(x -> x.contains("leadMinutes")), "unknown rule field warned");
            check(snapshot.warnings().size() >= 3, "each ignored field has its own warning");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static void schemaVersionChecks(BuiltinSuggestionData builtin) {
        String[] bad = {"\"1\"", "2", "0", "1.5", "true", "null", "[1]", "{}"};
        for (String version : bad) {
            Path root = root();
            try {
                write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": " + version + ", \"rules\": []}");
                SuggestionSnapshot snapshot = build(root, builtin);
                checkEquals(SurgeScheduleFile.Status.REJECTED, snapshot.surgeFileStatus(), "schemaVersion " + version);
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        }
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"rules\": []}");
            checkEquals(SurgeScheduleFile.Status.REJECTED, build(root, builtin).surgeFileStatus(), "schemaVersion missing");
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": []}");
            SuggestionSnapshot empty = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, empty.surgeFileStatus(), "an empty rule list is valid");
            checkEquals(builtin.surgeSchedule().rules(), empty.schedule().rules(), "and changes nothing");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static void sizeAndEncoding(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            String pad = "x".repeat(StrictJson.MAX_FILE_BYTES);
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": [], \"pad\": \"" + pad + "\"}");
            SuggestionSnapshot big = build(root, builtin);
            checkEquals(SurgeScheduleFile.Status.REJECTED, big.surgeFileStatus(), "over 64 KiB rejected");
            check(big.surgeFileProblem().contains("64 KiB"), "reason names the limit");

            RoutingTestSupport.writeBytes(root.resolve(SurgeScheduleFile.FILE_NAME),
                    new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'});
            checkEquals(SurgeScheduleFile.Status.REJECTED, build(root, builtin).surgeFileStatus(), "invalid UTF-8 rejected");

            // A UTF-8 byte-order mark is tolerated.
            byte[] json = "{\"schemaVersion\": 1, \"rules\": []}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] withBom = new byte[json.length + 3];
            withBom[0] = (byte) 0xEF;
            withBom[1] = (byte) 0xBB;
            withBom[2] = (byte) 0xBF;
            System.arraycopy(json, 0, withBom, 3, json.length);
            RoutingTestSupport.writeBytes(root.resolve(SurgeScheduleFile.FILE_NAME), withBom);
            checkEquals(SurgeScheduleFile.Status.APPLIED, build(root, builtin).surgeFileStatus(), "BOM tolerated");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** The mod never writes surge_schedule.json and never reads surge_schedule.defaults.json. */
    private static void fileIsNeverWrittenOrReadBack(BuiltinSuggestionData builtin) throws Exception {
        Path root = root();
        try {
            String w = "[" + window(WEEKDAYS, q("03:00"), q("05:00")) + "]";
            Path path = write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule(w)));
            write(root.resolve(SurgeScheduleFile.DEFAULTS_FILE_NAME), "this reference copy is never read {{{");
            long modified = Files.getLastModifiedTime(path).toMillis();
            List<String> before = RoutingTestSupport.fingerprint(root);

            ModelSuggestionStore.reload(root, builtin);
            ModelSuggestionStore.reload(root, builtin);
            SuggestionSnapshot snapshot = ModelSuggestionStore.snapshot();
            checkEquals(SurgeScheduleFile.Status.APPLIED, snapshot.surgeFileStatus(), "the real reload applies the file");
            checkEquals(ATLAS, at(snapshot, FLASH, "2026-10-26T04:30:00Z"), "through the published snapshot");
            checkEquals(before, RoutingTestSupport.fingerprint(root), "names, sizes, mtimes and contents unchanged");
            checkEquals(modified, Files.getLastModifiedTime(path).toMillis(), "mtime of the owner's file unchanged");

            // Writing the reference copies replaces the defaults file, never the owner's file.
            ModelSuggestionStore.writeReferenceCopies(root, builtin);
            checkEquals(modified, Files.getLastModifiedTime(path).toMillis(), "owner file untouched by the reference copies");
            check(!readAllText(root.resolve(SurgeScheduleFile.DEFAULTS_FILE_NAME)).contains("never read"),
                    "the reference copy was rewritten with the built-in schedule");
            SuggestionSnapshot again = ModelSuggestionStore.reload(root, builtin);
            checkEquals(SurgeScheduleFile.Status.APPLIED, again.surgeFileStatus(), "the defaults file is not read as an override");
            checkEquals(snapshot.listIdentity(), again.listIdentity(), "same content, same identity");
        } finally {
            ModelSuggestionStore.publishForTest(SuggestionSnapshot.unavailable());
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static String readAllText(Path path) {
        return new String(readAll(path), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The reference copy is the built-in schedule in the file's own schema: parsing it gives the same rules. */
    private static void referenceCopyRoundTrips(BuiltinSuggestionData builtin) {
        String text = SurgeScheduleFile.toJson(builtin.surgeSchedule());
        SurgeScheduleFile.Result parsed;
        try {
            parsed = SurgeScheduleFile.parse(StrictJson.parse(text), builtin.frontierIds());
        } catch (StrictJson.ParseException e) {
            throw new AssertionError("reference copy is not valid JSON: " + e.getMessage());
        }
        checkEquals(SurgeScheduleFile.Status.APPLIED, parsed.status(), "the reference copy is a valid schedule file");
        checkEquals(0, parsed.warnings().size(), "with no warnings");
        checkEquals(builtin.surgeSchedule().rules(), parsed.rules(), "and equals the built-in schedule");

        // Copying the reference copy over surge_schedule.json changes nothing (same list identity).
        Path root = root();
        try {
            SuggestionSnapshot plain = build(root, builtin);
            write(root.resolve(SurgeScheduleFile.FILE_NAME), text);
            SuggestionSnapshot copied = build(root, builtin);
            checkEquals(plain.listIdentity(), copied.listIdentity(), "the identity covers the effective schedule only");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** The owner widens windows in data: a first window starting at 00:59 puts 00:59:00Z inside. */
    private static void widenedWindowEdge(BuiltinSuggestionData builtin) {
        Path root = root();
        try {
            write(root.resolve(SurgeScheduleFile.FILE_NAME), file(flashRule("[" + window(WEEKDAYS, q("00:59"), q("04:00"))
                    + ", " + window(WEEKDAYS, q("06:00"), q("10:00")) + "]")));
            SuggestionSnapshot snapshot = build(root, builtin);
            checkEquals(ATLAS, at(snapshot, FLASH, "2026-10-26T00:59:00Z"), "00:59:00Z is inside");
            checkEquals(FLASH, at(snapshot, FLASH, "2026-10-26T00:58:59.999Z"), "00:58:59.999Z is outside");
            Instant sameAsBuiltin = Instant.parse("2026-10-26T01:00:00Z");
            checkEquals(ATLAS, SurgeRouter.apply(FLASH, snapshot.schedule(), true, sameAsBuiltin), "01:00 still inside");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }
}
