package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.check;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.readBytes;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.root;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.serverConfigPath;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.withIsolatedRoot;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.writeText;

import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.config.PlayerBudgetConfig;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Settings fail open (owner answer 8): a settings file that cannot be read or converted never stops the AI.
 * A malformed or unreadable {@code server_player2.json} loads as defaults and is not rewritten; budget and payment
 * gates are unchanged; {@code suggestions status} says the settings could not be read; a malformed payer
 * {@code user-settings.json} still lets the request go, without a suggested model, and is not rewritten. Offline;
 * isolated root.
 *
 * <p>Pending on later pieces (printed as {@code PENDING}, never counted as a pass, unless
 * {@code -Dplayerengine.selftest.strictPieces=true}): the request reaching the sender with three headers (B, C)
 * and the payer settings reader (C). Not covered: the {@code budget status} line (needs a live server).
 */
public final class SettingsFailOpenSelfTest {
    private static final String UNREADABLE_KEY = "message.playerengine.suggestions.settings_unreadable";

    private SettingsFailOpenSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("SettingsFailOpenSelfTest: all checks passed");
    }

    public static void run() {
        RoutingSelfTestSupport.bootstrap();
        withIsolatedRoot(() -> malformedServerFile("{ this is not json", "(i) malformed"));
        withIsolatedRoot(SettingsFailOpenSelfTest::unreadableServerFile);
        withIsolatedRoot(SettingsFailOpenSelfTest::malformedPayerSettings);
        withIsolatedRoot(() -> malformedServerFile(
                "{\"softBudgetCallsPerWindow\":3,\"budgetFallbackBehavior\":{}}", "(iv) wrong-typed legacy field"));
        withIsolatedRoot(SettingsFailOpenSelfTest::suggestionDiagnostics);
    }

    // ---- suggestions list / status diagnostics (review fix F1) ----

    private static final String S = "message.playerengine.suggestions.";
    private static final String LONG_NAME = "x".repeat(70) + ".json";
    private static final String WEEKDAYS = "[\"MONDAY\",\"TUESDAY\",\"WEDNESDAY\",\"THURSDAY\",\"FRIDAY\"]";
    /** Monday: inside the built-in 01:00-04:00 and 06:00-10:00 windows at 02:00, outside both at 05:00. */
    private static final Instant MON_0200 = Instant.parse("2026-10-26T02:00:00Z");
    private static final Instant MON_0500 = Instant.parse("2026-10-26T05:00:00Z");

    /** Counts how often the report reads the clock. */
    private static final class CountingClock extends Clock {
        final AtomicInteger reads = new AtomicInteger();
        private final Clock inner;

        CountingClock(Instant at) {
            this.inner = Clock.fixed(at, ZoneOffset.UTC);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            reads.incrementAndGet();
            return inner.instant();
        }
    }

    private static void suggestionDiagnostics() throws Exception {
        Path folder = root().resolve("suggestion_presets");
        writeText(folder.resolve("broken.json"), "{ this is not json");
        writeText(folder.resolve(LONG_NAME), "{ nor is this");
        writeText(folder.resolve("checked.json"), "{\"schemaVersion\": 1, \"name\": \"Checked\", \"basedOn\": \"budget-b\","
                + " \"features\": {"
                + "\"chat-and-personality\": {\"nonPatron\": \"gemini_3_5_flash\"},"   // Google: rejected
                + "\"long-term-memory\": {\"nonPatron\": \"brand_new_model\"}}}");     // not in the shipped data: unchecked
        // A whole-file invalid override: the rule has no windowsUtc.
        writeText(root().resolve("surge_schedule.json"),
                "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"deepseek_v4_1_flash\", \"multiplier\": 2.0}]}");
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.copyCurrent();
        cfg.setDefaultSuggestionPreset("checked");
        check(Player2ServerConfigHolder.setAndSaveChecked(cfg), "fixture: the server default is set to the file preset");
        try {
            ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.reload();
            check(snapshot.isLoaded("checked") && snapshot.skippedFiles().size() == 2,
                    "fixture: one file preset loaded, two files skipped");
            checkSuggestionsList();
            checkSuggestionsStatusInvalidSurge();
            checkSuggestionsStatusFileSurge();
        } finally {
            RoutingSelfTestSupport.deleteTree(folder);
            Files.deleteIfExists(root().resolve("surge_schedule.json"));
            ModelSuggestionStore.reload();
        }
    }

    /** {@code suggestions list}: counts per preset, then every skipped file with its (bounded) reason. */
    private static void checkSuggestionsList() {
        RoutingSelfTestSupport.CapturingSource out = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.list(out.stack());
        List<TranslatableContents> lines = lines(out);

        TranslatableContents checked = single(lines, S + "list.entry", 0, "checked");
        check(Integer.valueOf(1).equals(checked.getArgs()[3]), "list: the file preset shows 1 rejected choice (Google id)");
        int unchecked = ModelSuggestionStore.snapshot().preset("checked").uncheckedChoices();
        check(unchecked > 0 && Integer.valueOf(unchecked).equals(checked.getArgs()[4]),
                "list: the file preset shows its unchecked-choice count (the unknown id), expected " + unchecked);
        TranslatableContents builtIn = single(lines, S + "list.entry", 0, "balance-a");
        check(Integer.valueOf(0).equals(builtIn.getArgs()[3]) && Integer.valueOf(0).equals(builtIn.getArgs()[4]),
                "list: a built-in preset shows 0 rejected and 0 unchecked");

        TranslatableContents header = single(lines, S + "list.skipped_header", -1, null);
        check(Integer.valueOf(2).equals(header.getArgs()[0]), "list: the skipped header carries the count (2)");
        check(!has(lines, S + "list.skipped_none"), "list: no 'none' line while files are skipped");
        TranslatableContents broken = single(lines, S + "list.skipped_entry", 0, "broken.json");
        check(broken.getArgs()[1] instanceof String reason && !reason.isEmpty() && reason.length() <= 163,
                "list: a skipped file shows a non-empty, bounded reason");
        String longShown = null;
        for (TranslatableContents line : lines) {
            if (line.getKey().equals(S + "list.skipped_entry") && !"broken.json".equals(line.getArgs()[0])) {
                longShown = (String) line.getArgs()[0];
            }
        }
        check(longShown != null && longShown.length() == 51 && longShown.endsWith("..."),
                "list: a 75-character file name is cut to 48 characters plus an ellipsis, got " + longShown);
        check(longShown.length() < LONG_NAME.length(), "list: the shown name is shorter than the file name");
    }

    /** {@code suggestions status} with a rejected surge file and a clock inside the built-in window. */
    private static void checkSuggestionsStatusInvalidSurge() {
        CountingClock inside = new CountingClock(MON_0200);
        RoutingSelfTestSupport.CapturingSource out = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.status(out.stack(), null, inside);
        List<TranslatableContents> lines = lines(out);

        check(inside.reads.get() == 1, "status: the clock is read exactly once, got " + inside.reads.get());
        TranslatableContents skipped = single(lines, S + "status.skipped_files", -1, null);
        check(Integer.valueOf(2).equals(skipped.getArgs()[0]), "status: the skipped-file count is 2");
        TranslatableContents counts = single(lines, S + "status.server_default_choices", 0, "checked");
        int unchecked = ModelSuggestionStore.snapshot().preset("checked").uncheckedChoices();
        check(Integer.valueOf(1).equals(counts.getArgs()[1]) && Integer.valueOf(unchecked).equals(counts.getArgs()[2]),
                "status: the selected (server default) preset shows 1 rejected and " + unchecked + " unchecked choices");
        TranslatableContents source = single(lines, S + "status.surge_source_invalid", -1, null);
        check("surge_schedule.json".equals(source.getArgs()[0]) && source.getArgs()[1] instanceof String problem
                && !problem.isEmpty() && problem.length() <= 163, "status: the invalid surge file is named with a bounded reason");
        check(!has(lines, S + "status.surge_source_built_in") && !has(lines, S + "status.surge_source_file"),
                "status: only the invalid source line is shown");
        TranslatableContents now = single(lines, S + "status.surge_now", -1, null);
        check("2026-10-26 Mon 02:00:00".equals(now.getArgs()[0]), "status: UTC now is shown, got " + now.getArgs()[0]);
        check("in".equals(windowState(lines, "deepseek_v4_1_flash")),
                "status: the built-in Flash rule is in its window at Monday 02:00 UTC (invalid file ignored)");
        check("in".equals(windowState(lines, "deepseek_v4_pro")), "status: the built-in Pro rule is in its window too");

        CountingClock outside = new CountingClock(MON_0500);
        RoutingSelfTestSupport.CapturingSource later = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.status(later.stack(), null, outside);
        check("out".equals(windowState(lines(later), "deepseek_v4_1_flash")),
                "status: the same rule is outside its windows at Monday 05:00 UTC");

        Clock broken = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                throw new IllegalStateException("no clock");
            }
        };
        RoutingSelfTestSupport.CapturingSource unreadable = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.status(unreadable.stack(), null, broken);
        List<TranslatableContents> unreadableLines = lines(unreadable);
        check(has(unreadableLines, S + "status.surge_clock_unreadable"), "status: an unreadable clock is reported");
        check("unknown".equals(windowState(unreadableLines, "deepseek_v4_1_flash")),
                "status: with an unreadable clock the window state is unknown");
    }

    /** A valid override file is reported as the schedule source, and its own windows decide the state. */
    private static void checkSuggestionsStatusFileSurge() {
        writeText(root().resolve("surge_schedule.json"), "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"deepseek_v4_1_flash\","
                + " \"multiplier\": 2.0, \"target\": \"deepseek_v4_1_flash__atlascloud\", \"windowsUtc\": [{\"days\": "
                + WEEKDAYS + ", \"start\": \"04:30\", \"end\": \"06:00\"}]}]}");
        ModelSuggestionStore.reload();
        RoutingSelfTestSupport.CapturingSource out = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.status(out.stack(), null, new CountingClock(MON_0500));
        List<TranslatableContents> lines = lines(out);
        TranslatableContents source = single(lines, S + "status.surge_source_file", -1, null);
        check("surge_schedule.json".equals(source.getArgs()[0]), "status: a valid override file is the named source");
        check("in".equals(windowState(lines, "deepseek_v4_1_flash")),
                "status: the file's 04:30-06:00 window puts Flash in its window at Monday 05:00 UTC");
        check("out".equals(windowState(lines, "deepseek_v4_pro")),
                "status: Pro keeps the built-in rule and is outside its windows at 05:00 UTC");
    }

    private static List<TranslatableContents> lines(RoutingSelfTestSupport.CapturingSource out) {
        List<TranslatableContents> lines = new ArrayList<>();
        for (Component message : out.messages()) {
            if (message.getContents() instanceof TranslatableContents translatable) {
                lines.add(translatable);
            }
        }
        return lines;
    }

    private static boolean has(List<TranslatableContents> lines, String key) {
        return lines.stream().anyMatch(line -> line.getKey().equals(key));
    }

    /** The one line with {@code key} (and, when {@code argIndex >= 0}, that argument equal to {@code arg}). */
    private static TranslatableContents single(List<TranslatableContents> lines, String key, int argIndex, String arg) {
        TranslatableContents found = null;
        for (TranslatableContents line : lines) {
            if (line.getKey().equals(key) && (argIndex < 0 || arg.equals(line.getArgs()[argIndex]))) {
                check(found == null, "exactly one " + key + (arg == null ? "" : " for " + arg) + " line");
                found = line;
            }
        }
        check(found != null, "a " + key + (arg == null ? "" : " line for " + arg) + " is printed");
        return found;
    }

    /** {@code in}, {@code out} or {@code unknown}: the window-state suffix of the surge rule line for {@code model}. */
    private static String windowState(List<TranslatableContents> lines, String model) {
        TranslatableContents rule = single(lines, S + "status.surge_rule", 0, model);
        return ((TranslatableContents) ((Component) rule.getArgs()[1]).getContents()).getKey()
                .substring((S + "status.surge_window_").length());
    }

    private static void assertDefaults(String what) {
        Player2ServerRuntimeConfig loaded = Player2ServerConfigHolder.get();
        check(loaded.getPayerMode() == Player2PayerMode.PROMPTER_PAYS, what + ": default payer mode");
        check("balance-a".equals(loaded.getDefaultSuggestionPreset()), what + ": default preset balance-a");
        check(loaded.getSoftBudgetCallsPerWindow() == 0 && loaded.getHardBudgetCallsPerWindow() == 0,
                what + ": default (disabled) budget limits");
        check(!loaded.isProfileSwitchRetiredNoticePending(), what + ": no notice from an unreadable file");
    }

    private static void assertStatusSaysUnreadable(String what) {
        RoutingSelfTestSupport.CapturingSource out = new RoutingSelfTestSupport.CapturingSource();
        SuggestionCommands.status(out.stack(), null);
        check(out.keys().contains(UNREADABLE_KEY), what + ": suggestions status says the server settings could not be read");
        check(out.keys().contains("message.playerengine.suggestions.status.header"),
                what + ": status still prints the rest of its report");
    }

    /** The AI keeps working: a chat request is sent, and a hard-limit fixture still stops. */
    private static void assertRequestsStillFlow(String what) {
        OfflineChatService service = OfflineChatService.storedTokenPayer(UUID.randomUUID());
        check(service.sendChatExpectingFailure() == null, what + ": a chat request still reaches the sender");
        check(service.chatRequests() == 1, what + ": exactly one chat request was captured");
        RoutingSelfTestSupport.dependsOn("WS-B/WS-C", what + ": the request carries three headers (default preset balance-a)", () -> {
            ChatRequestRouting routing = service.chatRoutings.get(0);
            check(routing != null && routing.suggestedModel() != null,
                    "routing with a feature key and a suggestion from the default preset");
        });

        BudgetTracker.resetAll();
        JoulesCache.invalidateAll();
        OfflineChatService limited = OfflineChatService.storedTokenPayer(UUID.randomUUID());
        PlayerBudgetConfig hardLimit = new PlayerBudgetConfig();
        hardLimit.setHardBudgetCallsPerWindow(1);
        limited.thresholdsOverride = hardLimit;
        check(limited.sendChatExpectingFailure() == null, what + ": hard-limit fixture: first request allowed");
        check("BUDGET_HARD_LIMIT:limit_reached".equals(limited.sendChatExpectingFailure()),
                what + ": hard-limit fixture still stops");
        check(limited.chatRequests() == 1, what + ": no chat request past the hard limit");
    }

    /** (i) and (iv): a regular file that does not parse. */
    private static void malformedServerFile(String content, String what) {
        writeText(serverConfigPath(), content);
        byte[] before = readBytes(serverConfigPath());
        Player2ServerConfigHolder.load();
        assertDefaults(what);
        check(Arrays.equals(before, readBytes(serverConfigPath())), what + ": the file bytes are unchanged after load");
        check(Player2ServerConfigHolder.freshLoadResult().loadFailed(), what + ": a fresh read reports the failure");
        check(!Player2ServerConfigHolder.saveChecked(), what + ": a save is refused while the file is unreadable");
        check(!Player2ServerConfigHolder.setAndSaveChecked(Player2ServerConfigHolder.copyCurrent()),
                what + ": an admin save is refused too");
        check(Arrays.equals(before, readBytes(serverConfigPath())), what + ": still unchanged after the refused saves");
        assertStatusSaysUnreadable(what);
        assertRequestsStillFlow(what);
    }

    /** (ii) a directory where the file should be: still a directory, nothing replaced it, nothing saved. */
    private static void unreadableServerFile() throws Exception {
        Path path = serverConfigPath();
        Files.createDirectories(path);
        check(Files.isDirectory(path), "(ii) fixture: a directory sits at the server_player2.json path");
        Player2ServerConfigHolder.load();
        assertDefaults("(ii) unreadable");
        check(Files.isDirectory(path) && !Files.isRegularFile(path), "(ii) it is still a directory; no config file replaced it");
        check(Player2ServerConfigHolder.freshLoadResult().loadFailed(), "(ii) a fresh read reports the failure");
        check(!Player2ServerConfigHolder.saveChecked(), "(ii) saveChecked refuses while the file is unreadable");
        check(!Player2ServerConfigHolder.setAndSaveChecked(Player2ServerConfigHolder.copyCurrent()),
                "(ii) setAndSaveChecked refuses too");
        check(Files.isDirectory(path) && !Files.isRegularFile(path), "(ii) still a directory after the refused saves");
        assertStatusSaysUnreadable("(ii) unreadable");
        assertRequestsStillFlow("(ii) unreadable");
    }

    /** (iii) a malformed payer user-settings.json: request still goes, no suggestion, file untouched. */
    private static void malformedPayerSettings() {
        UUID owner = UUID.randomUUID();
        Path worldRoot = root().resolve("world");
        Path settings = Player2NpcPersistencePaths.userSettingsFile(worldRoot, owner);
        writeText(settings, "{ not json at all");
        byte[] before = readBytes(settings);
        Player2ServerConfigHolder.load();

        OfflineChatService service = OfflineChatService.storedTokenPayer(owner);
        service.worldRoot = worldRoot;
        SuggestionContext context = SuggestionContext.from(worldRoot, service.billingOrFallback(), null,
                Player2ServerConfigHolder.get());
        check(SuggestionContext.SERVER_DEFAULT.equals(context.savedPresetId()) && context.surgeRouting(),
                "(iii) a malformed payer file gives the default preset and surge settings (server_default, surge on)");
        check(!context.modelRouting(), "(iii) a malformed payer file means no suggestion");
        RoutingSelfTestSupport.dependsOn("WS-C", "(iii) the payer settings reader reports the file as unreadable", () ->
                check(context.settingsUnreadable(), "settingsUnreadable() is true for a malformed user-settings.json"));
        check(service.sendChatExpectingFailure() == null && service.chatRequests() == 1,
                "(iii) the request still goes out");
        ChatRequestRouting sent = service.chatRoutings.get(0);
        check(sent != null && "summaries-and-labels".equals(sent.featureKey()) && sent.suggestedModel() == null,
                "(iii) the request keeps its feature key and carries no suggestion: " + sent);

        java.util.List<net.minecraft.server.level.ServerPlayer> online = new ArrayList<>();
        net.minecraft.server.MinecraftServer server = OfflineWorldFixtures.server(worldRoot, online);
        net.minecraft.server.level.ServerPlayer payer = OfflineWorldFixtures.player(server, owner, "stored-user");
        online.add(payer);
        List<TranslatableContents> status = OfflineWorldFixtures.suggestionStatus(server, payer);
        check(has(status, S + "status.player_settings_unreadable"), "(iii) status says the file could not be read");
        check(!has(status, S + "status.feature_suggested"), "(iii) status lists no suggested model");
        check(Arrays.equals(before, readBytes(settings)), "(iii) the payer file bytes are unchanged after the read");
    }
}
