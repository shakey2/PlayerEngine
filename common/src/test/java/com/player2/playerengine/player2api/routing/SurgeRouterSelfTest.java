package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.routing.ModelSuggestionStore.SuggestionSnapshot;

import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

/**
 * Surge routing by the UTC clock: the plan's 20-row matrix for preset {@code balance-b}, each row run under three
 * non-UTC default zones with a clock whose own zone is non-UTC, with identical results required everywhere. Plus the
 * effect of a window on every built-in preset, window edges at millisecond precision, weekdays in UTC, and "switch
 * nothing" when the payer's setting is off or the clock throws, returns null or is implausible.
 */
public final class SurgeRouterSelfTest {
    private static final String FLASH = "deepseek_v4_1_flash";
    private static final String ATLAS = "deepseek_v4_1_flash__atlascloud";
    private static final String PRO = "deepseek_v4_pro";
    private static final String HAIKU = "claude-haiku-5-5";
    private static final String V3 = "deepseek_v3_2";

    private SurgeRouterSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("SurgeRouterSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData builtin = RoutingTestSupport.builtin();
        TimeZone original = TimeZone.getDefault();
        try {
            matrix(builtin);
            effectOnEveryPreset(builtin);
            presetFileProviderIdIsNeverTouched(builtin);
            windowedWeekdaysAndEdges(builtin);
            pureFunctionRules(builtin);
            clockReading();
            surgeFileOverridesInTheMatrix(builtin);
            noLocalTimeApiInTheRouting();
        } finally {
            TimeZone.setDefault(original);
        }
        checkEquals(original.getID(), TimeZone.getDefault().getID(), "the default zone is restored");
    }

    // ---------------------------------------------------------------------------------------------------------

    private static SuggestionSnapshot snapshotOf(BuiltinSuggestionData builtin, Path root) {
        return ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
    }

    private static SuggestionSnapshot defaultSnapshot(BuiltinSuggestionData builtin) {
        Path root = RoutingTestSupport.tempDir("pe-surge-router-");
        try {
            return snapshotOf(builtin, root);
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** A clock fixed at {@code instant} whose own zone is the (non-UTC) default zone. */
    private static Clock fixed(Instant instant) {
        return Clock.fixed(instant, ZoneId.systemDefault());
    }

    private static String pick(SuggestionSnapshot snapshot, String presetId, Player2Feature feature, boolean patron,
            boolean surgeOn, Clock clock) {
        SuggestionContext ctx = RoutingTestSupport.ctx(RoutingTestSupport.PAYER, patron, presetId, surgeOn);
        SuggestionPick pick = ModelSuggestionResolver.resolve(feature, ctx, snapshot, clock);
        return pick.routing().suggestedModel();
    }

    private record Row(String instant, boolean surgeOn, String npDoing, String pChat, String npSum) {
    }

    // ---------------------------------------------------------------------------------------------------------

    /** The 20-row matrix of the plan (rows 1-16 and 18-20 here; row 17 needs a surge file and has its own test). */
    private static void matrix(BuiltinSuggestionData builtin) {
        SuggestionSnapshot snapshot = defaultSnapshot(builtin);
        List<Row> rows = List.of(
                new Row("2026-10-26T00:59:59Z", true, FLASH, PRO, HAIKU),               // 1
                new Row("2026-10-26T01:00:00Z", true, ATLAS, PRO, HAIKU),               // 2
                new Row("2026-10-26T03:59:59.999Z", true, ATLAS, PRO, HAIKU),           // 3
                new Row("2026-10-26T04:00:00Z", true, FLASH, PRO, HAIKU),               // 4
                new Row("2026-10-26T05:59:59.999Z", true, FLASH, PRO, HAIKU),           // 5
                new Row("2026-10-26T06:00:00Z", true, ATLAS, PRO, HAIKU),               // 6
                new Row("2026-10-26T09:59:59.999Z", true, ATLAS, PRO, HAIKU),           // 7
                new Row("2026-10-26T10:00:00Z", true, FLASH, PRO, HAIKU),               // 8
                new Row("2026-10-30T09:59:59Z", true, ATLAS, PRO, HAIKU),               // 9  Friday
                new Row("2026-10-31T01:30:00Z", true, FLASH, PRO, HAIKU),               // 10 Saturday in UTC
                new Row("2026-11-01T07:00:00Z", true, FLASH, PRO, HAIKU),               // 11 Sunday in UTC
                new Row("2026-10-25T23:00:00Z", true, FLASH, PRO, HAIKU),               // 12 Sunday UTC, Monday in Tokyo/Berlin
                new Row("2026-11-02T00:59:59Z", true, FLASH, PRO, HAIKU),               // 13
                new Row("2026-11-02T01:00:00Z", true, ATLAS, PRO, HAIKU),               // 14 Sunday evening in America
                new Row("2026-11-01T23:00:00Z", true, FLASH, PRO, HAIKU),               // 15
                new Row("2026-10-26T02:00:00Z", false, FLASH, PRO, HAIKU));             // 16 payer's setting off

        RoutingTestSupport.underNonUtcZones(zone -> {
            int rowNumber = 0;
            for (Row row : rows) {
                rowNumber++;
                Clock clock = fixed(Instant.parse(row.instant()));
                check(!ZoneOffset.UTC.equals(clock.getZone()), "the clock's own zone is not UTC (" + zone + ")");
                String where = "row " + rowNumber + " " + row.instant() + " in " + zone;
                checkEquals(row.npDoing(), pick(snapshot, "balance-b", Player2Feature.DOING_TASKS, false, row.surgeOn(), clock),
                        where + " non-patron doing-tasks");
                checkEquals(row.pChat(), pick(snapshot, "balance-b", Player2Feature.CHAT_AND_PERSONALITY, true, row.surgeOn(), clock),
                        where + " patron chat");
                checkEquals(row.npSum(), pick(snapshot, "balance-b", Player2Feature.SUMMARIES_AND_LABELS, false, row.surgeOn(), clock),
                        where + " non-patron summaries");
            }
            // 18: the clock throws; 19: the clock returns null; 20: an implausible value (1970). Nothing switches.
            for (Clock unreadable : unreadableClocks(zone)) {
                String where = "unreadable clock in " + zone;
                checkEquals(FLASH, pick(snapshot, "balance-b", Player2Feature.DOING_TASKS, false, true, unreadable),
                        where + " non-patron doing-tasks");
                checkEquals(PRO, pick(snapshot, "balance-b", Player2Feature.CHAT_AND_PERSONALITY, true, true, unreadable),
                        where + " patron chat");
                checkEquals(HAIKU, pick(snapshot, "balance-b", Player2Feature.SUMMARIES_AND_LABELS, false, true, unreadable),
                        where + " non-patron summaries");
            }
            // An unconfirmed patron (balance-b): P-chat falls to deepseek_v3_2.
            checkEquals(V3, pick(snapshot, "balance-b", Player2Feature.CHAT_AND_PERSONALITY, false, true,
                    fixed(Instant.parse("2026-10-26T02:00:00Z"))), "unconfirmed patron " + zone);
        });
    }

    private static List<Clock> unreadableClocks(String zone) {
        Clock throwing = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.systemDefault();
            }

            @Override
            public Clock withZone(ZoneId z) {
                return this;
            }

            @Override
            public Instant instant() {
                throw new DateTimeException("simulated unreadable clock (" + zone + ")");
            }
        };
        Clock nullClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.systemDefault();
            }

            @Override
            public Clock withZone(ZoneId z) {
                return this;
            }

            @Override
            public Instant instant() {
                return null;
            }
        };
        Clock implausible = fixed(Instant.parse("1970-01-05T02:00:00Z")); // a Monday, inside the window by the hour
        Clock farFuture = fixed(Instant.parse("2300-01-05T02:00:00Z"));
        Clock justBefore = fixed(Instant.parse("2026-09-30T23:59:59Z"));
        Clock stateException = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.systemDefault();
            }

            @Override
            public Clock withZone(ZoneId z) {
                return this;
            }

            @Override
            public Instant instant() {
                throw new IllegalStateException("simulated");
            }
        };
        return List.of(throwing, nullClock, implausible, farFuture, justBefore, stateException);
    }

    // ---------------------------------------------------------------------------------------------------------

    /** What changes inside a window, per preset: [non-patron features, patron features] that become ATLAS. */
    private static final Map<String, List<Set<Player2Feature>>> CHANGED = Map.of(
            "budget-a", List.of(Set.of(), Set.of()),
            "budget-b", List.of(
                    Set.of(Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.DOING_TASKS, Player2Feature.PLANNING_TASKS),
                    Set.of(Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.DOING_TASKS)),
            "budget-c", List.of(Set.of(), Set.of()),
            "balance-a", List.of(
                    Set.of(Player2Feature.DOING_TASKS, Player2Feature.MOD_KNOWLEDGE),
                    Set.of(Player2Feature.DOING_TASKS, Player2Feature.MOD_KNOWLEDGE)),
            "balance-b", List.of(
                    Set.of(Player2Feature.DOING_TASKS, Player2Feature.LONG_TERM_MEMORY, Player2Feature.MOD_KNOWLEDGE),
                    Set.of(Player2Feature.DOING_TASKS, Player2Feature.MOD_KNOWLEDGE)),
            "balance-c", List.of(Set.of(), Set.of()),
            "performance-a", List.of(
                    Set.of(Player2Feature.DOING_TASKS, Player2Feature.SUMMARIES_AND_LABELS, Player2Feature.FINDING_ACTIONS),
                    Set.of(Player2Feature.SUMMARIES_AND_LABELS, Player2Feature.FINDING_ACTIONS)),
            "performance-b", List.of(
                    Set.of(Player2Feature.FINDING_ACTIONS, Player2Feature.MOD_KNOWLEDGE),
                    Set.of()),
            "performance-c", List.of(Set.of(), Set.of()));

    /** Case 2's extra assertions, for all nine presets and both columns, against the plan's "Effect during a window". */
    private static void effectOnEveryPreset(BuiltinSuggestionData builtin) {
        SuggestionSnapshot snapshot = defaultSnapshot(builtin);
        Instant inside = Instant.parse("2026-10-26T01:00:00Z");
        Instant outside = Instant.parse("2026-10-26T00:59:59Z");
        RoutingTestSupport.underNonUtcZones(zone -> {
            for (String presetId : ModelSuggestionStore.BUILTIN_PRESET_IDS) {
                List<Set<Player2Feature>> changed = CHANGED.get(presetId);
                for (Player2Feature feature : Player2Feature.values()) {
                    for (boolean patron : new boolean[] {false, true}) {
                        SuggestionPreset.Choice choice = builtin.preset(presetId).choice(feature);
                        String base = choice.select(patron);
                        boolean switches = changed.get(patron ? 1 : 0).contains(feature);
                        String where = presetId + "/" + feature.key() + (patron ? "/patron" : "/non-patron") + " in " + zone;
                        checkEquals(switches, FLASH.equals(base),
                                where + ": only deepseek_v4_1_flash cells switch (plan table agrees with the data)");
                        checkEquals(switches ? ATLAS : base, pick(snapshot, presetId, feature, patron, true, fixed(inside)),
                                where + " inside the window");
                        checkEquals(base, pick(snapshot, presetId, feature, patron, true, fixed(outside)),
                                where + " one millisecond before the window");
                        checkEquals(base, pick(snapshot, presetId, feature, patron, false, fixed(inside)),
                                where + " with the payer's setting off");
                    }
                }
            }
            // Spot checks named in the plan.
            checkEquals(ATLAS, pick(snapshot, "budget-b", Player2Feature.PLANNING_TASKS, false, true, fixed(inside)), "budget-b np planning");
            checkEquals("glm_5_3", pick(snapshot, "budget-b", Player2Feature.PLANNING_TASKS, true, true, fixed(inside)),
                    "budget-b patron planning stays glm_5_3");
            checkEquals(PRO, pick(snapshot, "performance-b", Player2Feature.DOING_TASKS, true, true, fixed(inside)),
                    "performance-b patron doing stays deepseek_v4_pro (billed 1.20)");
            checkEquals(V3, pick(snapshot, "balance-a", Player2Feature.CHAT_AND_PERSONALITY, false, true, fixed(inside)),
                    "balance-a chat unchanged");
            checkEquals(PRO, pick(snapshot, "performance-c", Player2Feature.CHAT_AND_PERSONALITY, true, true, fixed(inside)),
                    "performance-c patron chat stays deepseek_v4_pro");
        });
    }

    /** A preset file naming a provider id keeps it: only the exact model id has a rule. */
    private static void presetFileProviderIdIsNeverTouched(BuiltinSuggestionData builtin) {
        Path root = RoutingTestSupport.tempDir("pe-surge-provider-");
        try {
            write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("pinned.json"), RoutingTestSupport.presetJson(
                    "Pinned", "balance-b", "{\"doing-tasks\": {\"nonPatron\": \"deepseek_v4_1_flash__deepinfra\"}}"));
            SuggestionSnapshot snapshot = snapshotOf(builtin, root);
            check(snapshot.isLoaded("pinned"), "the file loads");
            Instant inside = Instant.parse("2026-10-26T02:00:00Z");
            RoutingTestSupport.underNonUtcZones(zone -> {
                checkEquals("deepseek_v4_1_flash__deepinfra",
                        pick(snapshot, "pinned", Player2Feature.DOING_TASKS, false, true, fixed(inside)),
                        "a suggestion that already names a provider is never touched in " + zone);
                checkEquals("deepseek_v4_1_flash__deepinfra",
                        SurgeRouter.apply("deepseek_v4_1_flash__deepinfra", snapshot.schedule(), true, inside),
                        "pure apply agrees");
            });
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Weekdays are UTC weekdays; edges are half-open at millisecond precision; every minute of a window is covered. */
    private static void windowedWeekdaysAndEdges(BuiltinSuggestionData builtin) {
        SurgeSchedule schedule = builtin.surgeSchedule();
        RoutingTestSupport.underNonUtcZones(zone -> {
            // 2026-10-26 Monday .. 2026-10-30 Friday: in-window; Saturday/Sunday: out.
            for (int day = 26; day <= 30; day++) {
                for (String time : new String[] {"01:00:00", "01:00:00.001", "02:30:00", "03:59:59.999", "06:00:00",
                        "09:59:59.999"}) {
                    Instant instant = Instant.parse("2026-10-" + day + "T" + time + "Z");
                    checkEquals(ATLAS, SurgeRouter.apply(FLASH, schedule, true, instant), "inside on " + instant + " in " + zone);
                }
                for (String time : new String[] {"00:00:00", "00:59:59.999", "04:00:00", "04:00:00.001", "05:59:59.999",
                        "10:00:00", "12:00:00", "23:59:59.999"}) {
                    Instant instant = Instant.parse("2026-10-" + day + "T" + time + "Z");
                    checkEquals(FLASH, SurgeRouter.apply(FLASH, schedule, true, instant), "outside on " + instant + " in " + zone);
                }
            }
            for (String date : new String[] {"2026-10-31", "2026-11-01", "2026-11-07", "2026-11-08"}) {
                for (String time : new String[] {"01:00:00", "02:00:00", "07:00:00"}) {
                    Instant instant = Instant.parse(date + "T" + time + "Z");
                    checkEquals(FLASH, SurgeRouter.apply(FLASH, schedule, true, instant), "weekend " + instant + " in " + zone);
                }
            }
            // The two Mondays around the US daylight-saving change in 2026 (Nov 1): the UTC rule does not move.
            checkEquals(ATLAS, SurgeRouter.apply(FLASH, schedule, true, Instant.parse("2026-10-26T01:00:00Z")), "before the change");
            checkEquals(ATLAS, SurgeRouter.apply(FLASH, schedule, true, Instant.parse("2026-11-02T01:00:00Z")), "after the change");
            // Deepseek V4 Pro has no target: unchanged everywhere.
            checkEquals(PRO, SurgeRouter.apply(PRO, schedule, true, Instant.parse("2026-10-26T02:00:00Z")), "V4 Pro stays");
            SurgeRouter.Applied noTarget = SurgeRouter.evaluate(PRO, schedule, true, Instant.parse("2026-10-26T02:00:00Z"));
            checkEquals(SurgeRouter.NO_TARGET, noTarget.outcome(), "outcome says there is no cheaper provider");
        });
        // An exhaustive sweep of one Monday in UTC, minute by minute, against the documented windows.
        Instant monday = Instant.parse("2026-10-26T00:00:00Z");
        for (int minute = 0; minute < 24 * 60; minute++) {
            boolean expected = (minute >= 60 && minute < 240) || (minute >= 360 && minute < 600);
            Instant instant = monday.plusSeconds(minute * 60L);
            checkEquals(expected ? ATLAS : FLASH, SurgeRouter.apply(FLASH, schedule, true, instant), "minute " + minute);
        }
        // Window evaluation insists on a UTC offset: a local offset would silently mean local time.
        boolean refused = false;
        try {
            schedule.ruleForExactModel(FLASH).inWindow(OffsetDateTime.parse("2026-10-26T02:00:00+09:00"));
        } catch (IllegalArgumentException e) {
            refused = true;
        }
        check(refused, "a non-UTC offset is refused, never converted by default zone");
    }

    private static void pureFunctionRules(BuiltinSuggestionData builtin) {
        SurgeSchedule schedule = builtin.surgeSchedule();
        Instant inside = Instant.parse("2026-10-26T02:00:00Z");
        check(SurgeRouter.apply(null, schedule, true, inside) == null, "a null suggestion stays null");
        checkEquals(FLASH, SurgeRouter.apply(FLASH, schedule, false, inside), "payer off");
        checkEquals(SurgeRouter.PAYER_OFF, SurgeRouter.evaluate(FLASH, schedule, false, inside).outcome(), "payer off outcome");
        checkEquals(FLASH, SurgeRouter.apply(FLASH, schedule, true, null), "unreadable clock: no switch");
        checkEquals(SurgeRouter.CLOCK_UNREADABLE, SurgeRouter.evaluate(FLASH, schedule, true, null).outcome(), "unreadable outcome");
        checkEquals(HAIKU, SurgeRouter.apply(HAIKU, schedule, true, inside), "a model with no rule");
        checkEquals(SurgeRouter.NO_RULE, SurgeRouter.evaluate(HAIKU, schedule, true, inside).outcome(), "no rule outcome");
        checkEquals(ATLAS, SurgeRouter.evaluate(FLASH, schedule, true, inside).suggestion(), "switched");
        checkEquals(SurgeRouter.SWITCHED, SurgeRouter.evaluate(FLASH, schedule, true, inside).outcome(), "switched outcome");
        checkEquals(SurgeRouter.OUTSIDE_WINDOW,
                SurgeRouter.evaluate(FLASH, schedule, true, Instant.parse("2026-10-26T04:00:00Z")).outcome(), "outside outcome");
        checkEquals(FLASH, SurgeRouter.apply(FLASH, SurgeSchedule.empty(), true, inside), "an empty schedule never switches");
        // The decision is a function of its inputs only: repeated calls under different default zones agree.
        List<String> results = new ArrayList<>();
        RoutingTestSupport.underNonUtcZones(zone -> results.add(SurgeRouter.apply(FLASH, schedule, true, inside)));
        results.add(SurgeRouter.apply(FLASH, schedule, true, inside));
        check(results.stream().distinct().count() == 1, "same result in every zone");
    }

    private static void clockReading() {
        Instant good = Instant.parse("2026-10-26T02:00:00Z");
        checkEquals(good, SurgeRouter.readClock(Clock.fixed(good, ZoneOffset.UTC)), "a readable clock");
        checkEquals(good, SurgeRouter.readClock(Clock.fixed(good, ZoneId.of("Asia/Tokyo"))), "the clock's own zone is irrelevant");
        check(SurgeRouter.readClock(null) == null, "no clock");
        check(SurgeRouter.readClock(unreadableClocks("test").get(0)) == null, "throws");
        check(SurgeRouter.readClock(unreadableClocks("test").get(1)) == null, "null instant");
        check(SurgeRouter.readClock(Clock.fixed(SurgeRouter.PLAUSIBLE_MIN.minusMillis(1), ZoneOffset.UTC)) == null,
                "just before the lower bound");
        checkEquals(SurgeRouter.PLAUSIBLE_MIN, SurgeRouter.readClock(Clock.fixed(SurgeRouter.PLAUSIBLE_MIN, ZoneOffset.UTC)),
                "the lower bound itself is plausible");
        check(SurgeRouter.readClock(Clock.fixed(SurgeRouter.PLAUSIBLE_MAX, ZoneOffset.UTC)) == null, "the upper bound is excluded");
        check(SurgeRouter.readClock(Clock.fixed(SurgeRouter.PLAUSIBLE_MAX.minusMillis(1), ZoneOffset.UTC)) != null,
                "just before the upper bound");
        // Reads the clock exactly once.
        int[] reads = {0};
        Clock counting = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.systemDefault();
            }

            @Override
            public Clock withZone(ZoneId z) {
                return this;
            }

            @Override
            public Instant instant() {
                reads[0]++;
                return good;
            }
        };
        SurgeRouter.readClock(counting);
        checkEquals(1, reads[0], "readClock reads exactly once");
    }

    /** Row 17 and the widened-window rule, through a real surge_schedule.json. */
    private static void surgeFileOverridesInTheMatrix(BuiltinSuggestionData builtin) {
        Path root = RoutingTestSupport.tempDir("pe-surge-file-");
        try {
            String weekdays = "[\"MONDAY\",\"TUESDAY\",\"WEDNESDAY\",\"THURSDAY\",\"FRIDAY\"]";
            // Row 17: a file that overrides only deepseek_v4_pro; Flash keeps its built-in rule.
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"" + PRO
                    + "\", \"multiplier\": 2.0, \"target\": null, \"windowsUtc\": [{\"days\": " + weekdays
                    + ", \"start\": \"00:00\", \"end\": \"01:00\"}]}]}");
            SuggestionSnapshot proOnly = snapshotOf(builtin, root);
            RoutingTestSupport.underNonUtcZones(zone -> {
                Clock clock = fixed(Instant.parse("2026-10-26T02:00:00Z"));
                checkEquals(ATLAS, pick(proOnly, "balance-b", Player2Feature.DOING_TASKS, false, true, clock),
                        "row 17: Flash keeps its built-in rule in " + zone);
                checkEquals(PRO, pick(proOnly, "balance-b", Player2Feature.CHAT_AND_PERSONALITY, true, true, clock), "row 17 P-chat");
                checkEquals(HAIKU, pick(proOnly, "balance-b", Player2Feature.SUMMARIES_AND_LABELS, false, true, clock), "row 17 NP-sum");
            });

            // The owner widens the first window to 00:59 in data; there are no lead/lag settings.
            write(root.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"" + FLASH
                    + "\", \"multiplier\": 2.0, \"target\": \"" + ATLAS + "\", \"windowsUtc\": [{\"days\": " + weekdays
                    + ", \"start\": \"00:59\", \"end\": \"04:00\"}, {\"days\": " + weekdays
                    + ", \"start\": \"06:00\", \"end\": \"10:00\"}]}]}");
            SuggestionSnapshot widened = snapshotOf(builtin, root);
            RoutingTestSupport.underNonUtcZones(zone -> {
                checkEquals(ATLAS, pick(widened, "balance-b", Player2Feature.DOING_TASKS, false, true,
                        fixed(Instant.parse("2026-10-26T00:59:00Z"))), "00:59:00Z is inside the widened window " + zone);
                checkEquals(FLASH, pick(widened, "balance-b", Player2Feature.DOING_TASKS, false, true,
                        fixed(Instant.parse("2026-10-26T00:58:59.999Z"))), "00:58:59.999Z is outside " + zone);
            });
            // The built-in schedule is unchanged by all this.
            SuggestionSnapshot plain = defaultSnapshot(builtin);
            checkEquals(FLASH, pick(plain, "balance-b", Player2Feature.DOING_TASKS, false, true,
                    fixed(Instant.parse("2026-10-26T00:59:00Z"))), "the built-in window starts at 01:00");
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /**
     * Static guard for "no class in the package reads the system zone": the surge classes may not mention the local
     * time APIs. (The resolver and store call {@code Clock.systemUTC()} only.)
     */
    private static void noLocalTimeApiInTheRouting() throws Exception {
        Path sources = locateRoutingSources();
        if (sources == null) {
            return; // run from a jar without sources: the grep is a build-time convenience
        }
        String[] forbidden = {"ZoneId.systemDefault", "LocalDateTime.now", "LocalDate.now", "LocalTime.now",
                "Clock.systemDefaultZone", "TimeZone.getDefault", "System.currentTimeMillis", "OffsetDateTime.now",
                "ZonedDateTime.now", "getZone()"};
        try (var stream = java.nio.file.Files.list(sources)) {
            for (Path file : (Iterable<Path>) stream.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String text = java.nio.file.Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                for (String token : forbidden) {
                    check(!text.contains(token), file.getFileName() + " must not use " + token);
                }
            }
        }
    }

    private static Path locateRoutingSources() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 5 && dir != null; i++, dir = dir.getParent()) {
            for (String candidate : new String[] {"common/src/main/java", "src/main/java"}) {
                Path routing = dir.resolve(candidate).resolve("com/player2/playerengine/player2api/routing");
                if (java.nio.file.Files.isDirectory(routing)) {
                    return routing;
                }
            }
        }
        return null;
    }
}
