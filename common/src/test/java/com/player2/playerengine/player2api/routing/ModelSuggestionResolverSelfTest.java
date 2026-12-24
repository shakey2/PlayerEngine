package com.player2.playerengine.player2api.routing;

import com.player2.playerengine.player2api.JoulesCache;
import com.player2.playerengine.player2api.JoulesSnapshotFixtures;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver.PresetSelection;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver.SelectionReason;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore.SuggestionSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.presetJson;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

/**
 * {@link ModelSuggestionResolver}: which preset applies (R5, no lock), patron and non-patron columns, the non-patron
 * suggestion kept for the 402 resend, the payer's own settings read by the real Path-based reader from an isolated world
 * directory, one snapshot and one clock read per pick, and presets from files used by requests. Offline: no game, no
 * network; the server default preset is set on the in-memory config and restored.
 */
public final class ModelSuggestionResolverSelfTest {
    private static final String OUTSIDE = "2026-10-26T12:00:00Z"; // Monday, outside both windows
    private static final String INSIDE = "2026-10-26T02:00:00Z"; // Monday, inside 01:00-04:00
    private static final String FLASH = "deepseek_v4_1_flash";
    private static final String ATLAS = "deepseek_v4_1_flash__atlascloud";
    private static final String PRO = "deepseek_v4_pro";
    private static final String V3 = "deepseek_v3_2";

    private ModelSuggestionResolverSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("ModelSuggestionResolverSelfTest: all checks passed");
    }

    static void runAll() throws Exception {
        BuiltinSuggestionData builtin = RoutingTestSupport.builtin();
        SuggestionSnapshot originalSnapshot = ModelSuggestionStore.snapshot();
        String originalDefault = Player2ServerConfigHolder.get().getDefaultSuggestionPreset();
        try {
            SuggestionSnapshot plain = plainSnapshot(builtin);
            setServerDefault("balance-a");
            defaultsAndPlayerChoice(plain);
            serverDefaultAndUnidentifiedPayer(plain);
            missingPresetsFallBack(builtin, plain);
            patronColumn(plain);
            payerSettingsFromTheRealReader(builtin, plain);
            settingsContextSeam();
            oneSnapshotAndOneInstant(builtin, plain);
            presetFilesAreUsedByRequests(builtin);
            savedPresetRemovedKeepsTheSavedValue(builtin);
            reloadDuringARequest(builtin);
            unavailableData();
            preconditions(plain);
        } finally {
            setServerDefault(originalDefault);
            ModelSuggestionStore.publishForTest(originalSnapshot);
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    private static void setServerDefault(String id) {
        Player2ServerConfigHolder.get().setDefaultSuggestionPreset(id);
    }

    private static SuggestionSnapshot plainSnapshot(BuiltinSuggestionData builtin) {
        Path root = RoutingTestSupport.tempDir("pe-resolver-plain-");
        try {
            return ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    private static Clock clock(String iso) {
        return Clock.fixed(Instant.parse(iso), ZoneId.systemDefault());
    }

    private static SuggestionPick pick(Player2Feature feature, SuggestionContext ctx, SuggestionSnapshot snapshot, String iso) {
        return ModelSuggestionResolver.resolve(feature, ctx, snapshot, clock(iso));
    }

    private static String suggestion(Player2Feature feature, SuggestionContext ctx, SuggestionSnapshot snapshot, String iso) {
        return pick(feature, ctx, snapshot, iso).routing().suggestedModel();
    }

    private static SuggestionContext ctx(UUID payer, boolean patron, String preset, boolean surge) {
        return RoutingTestSupport.ctx(payer, patron, preset, surge);
    }

    private static PresetSelection selection(SuggestionContext ctx, SuggestionSnapshot snapshot) {
        return ModelSuggestionResolver.selectPreset(ctx, snapshot, ModelSuggestionResolver.serverDefaultPresetId());
    }

    // ---------------------------------------------------------------------------------------------------------

    /** The factory default is balance-a; a player's own choice applies; the pick says which preset and list it used. */
    private static void defaultsAndPlayerChoice(SuggestionSnapshot plain) {
        checkEquals("balance-a", ModelSuggestionResolver.serverDefaultPresetId(), "factory default");
        UUID p = RoutingTestSupport.PAYER;

        SuggestionContext server = ctx(p, false, null, true);
        SuggestionPick chat = pick(Player2Feature.CHAT_AND_PERSONALITY, server, plain, OUTSIDE);
        checkEquals(V3, chat.routing().suggestedModel(), "balance-a chat for a non-patron");
        checkEquals("balance-a", chat.presetId(), "preset used");
        checkEquals(plain.listIdentity(), chat.listIdentity(), "list identity of the snapshot used");
        checkEquals("tester", chat.payerLabel(), "payer label");
        check(!chat.patronColumn(), "non-patron column");
        checkEquals("chat-and-personality", chat.routing().featureKey(), "feature key");
        checkEquals(SurgeRouter.NO_RULE, chat.surgeOutcome(), "no surge rule for deepseek_v3_2");
        PresetSelection s = selection(server, plain);
        checkEquals(SelectionReason.SERVER_DEFAULT, s.reason(), "reason: server default");

        SuggestionContext choice = ctx(p, false, "performance-b", true);
        checkEquals(V3, suggestion(Player2Feature.CHAT_AND_PERSONALITY, choice, plain, OUTSIDE), "performance-b np chat");
        checkEquals(FLASH, suggestion(Player2Feature.FINDING_ACTIONS, choice, plain, OUTSIDE), "performance-b np finding-actions");
        SuggestionContext choicePatron = ctx(p, true, "performance-b", true);
        checkEquals("claude-sonnet-5-5", suggestion(Player2Feature.CHAT_AND_PERSONALITY, choicePatron, plain, OUTSIDE),
                "performance-b patron chat");
        checkEquals("gpt_6_1_sol", suggestion(Player2Feature.PLANNING_TASKS, choicePatron, plain, OUTSIDE), "performance-b patron planning");
        s = selection(choice, plain);
        checkEquals(SelectionReason.PLAYER_CHOICE, s.reason(), "reason: the player's choice");
        checkEquals("performance-b", s.usedId(), "used");
        checkEquals("performance-b", s.requestedId(), "requested");
        checkEquals("performance-b", pick(Player2Feature.CHAT_AND_PERSONALITY, choice, plain, OUTSIDE).presetId(), "pick names it");

        // Every one of the 63 rows through the resolver, both columns.
        for (String[] row : RoutingTestSupport.EXPECTED_TABLE) {
            Player2Feature feature = Player2Feature.fromKey(row[1]).orElseThrow();
            checkEquals(row[2], suggestion(feature, ctx(p, false, row[0], false), plain, OUTSIDE), row[0] + "/" + row[1] + " np");
            checkEquals(row[3], suggestion(feature, ctx(p, true, row[0], false), plain, OUTSIDE), row[0] + "/" + row[1] + " patron");
        }
    }

    /** server_default uses the server's default; an unidentified payer gets the server default, surge on, non-patron. */
    private static void serverDefaultAndUnidentifiedPayer(SuggestionSnapshot plain) {
        setServerDefault("balance-b");
        try {
            SuggestionContext viaServer = ctx(RoutingTestSupport.PAYER, false, SuggestionContext.SERVER_DEFAULT, true);
            checkEquals(V3, suggestion(Player2Feature.CHAT_AND_PERSONALITY, viaServer, plain, OUTSIDE), "balance-b np chat");
            checkEquals("balance-b", pick(Player2Feature.CHAT_AND_PERSONALITY, viaServer, plain, OUTSIDE).presetId(), "balance-b used");

            Player2PayerResolution.ApiBillingContext nobody = new Player2PayerResolution.ApiBillingContext(null, null, null);
            SuggestionContext unidentified = SuggestionContext.from(Path.of("unused"), nobody, null, RoutingTestSupport.thresholds(60));
            check(unidentified.payerUuid() == null, "no payer UUID");
            checkEquals(SuggestionContext.UNIDENTIFIED_PAYER_LABEL, unidentified.payerLabel(), "label");
            check(unidentified.surgeRouting() && !unidentified.confirmedPatron(), "surge on, non-patron");
            checkEquals(SuggestionContext.SERVER_DEFAULT, unidentified.savedPresetId(), "server_default");
            check(!unidentified.settingsUnreadable(), "nothing was read");
            SuggestionPick chat = pick(Player2Feature.CHAT_AND_PERSONALITY, unidentified, plain, INSIDE);
            checkEquals(V3, chat.routing().suggestedModel(), "server default balance-b, non-patron chat");
            checkEquals("balance-b", chat.presetId(), "server default used");
            checkEquals(SelectionReason.UNIDENTIFIED_PAYER, selection(unidentified, plain).reason(), "reason");
            checkEquals(ATLAS, suggestion(Player2Feature.DOING_TASKS, unidentified, plain, INSIDE), "surge is on for an unidentified payer");
            checkEquals(FLASH, suggestion(Player2Feature.DOING_TASKS, unidentified, plain, OUTSIDE), "and only in a window");

            // Mod knowledge with nobody online: a stored token with only a username is an unidentified payer.
            SuggestionContext storedNoOwner = SuggestionContext.from(Path.of("unused"),
                    new Player2PayerResolution.ApiBillingContext(null, "dave"), null, RoutingTestSupport.thresholds(60));
            check(storedNoOwner.payerUuid() == null && storedNoOwner.surgeRouting(), "unidentified, surge on");
            checkEquals("token:dave", storedNoOwner.payerLabel(), "the log line still names the payer's account");
            checkEquals("balance-b", pick(Player2Feature.MOD_KNOWLEDGE, storedNoOwner, plain, OUTSIDE).presetId(), "server default");
            // The stored token's account may be a patron with a fresh snapshot (the Joules cache is keyed by token and
            // username); the payer is still unidentified, so the non-patron choice applies.
            SuggestionContext storedPatron = SuggestionContext.from(Path.of("unused"),
                    new Player2PayerResolution.ApiBillingContext(null, "dave"), JoulesSnapshotFixtures.snapshot(100, "Patron"),
                    RoutingTestSupport.thresholds(60));
            check(!storedPatron.confirmedPatron(), "an unidentified payer is never a confirmed patron");
            SuggestionPick storedChat = pick(Player2Feature.CHAT_AND_PERSONALITY, storedPatron, plain, OUTSIDE);
            checkEquals(V3, storedChat.routing().suggestedModel(), "fresh patron snapshot, unidentified payer: non-patron chat");
            check(!storedChat.patronColumn(), "non-patron column");
            // The resolver applies the same rule to a context built by any other caller.
            SuggestionPick builtAsPatron = pick(Player2Feature.CHAT_AND_PERSONALITY, ctx(null, true, null, true), plain, OUTSIDE);
            checkEquals(V3, builtAsPatron.routing().suggestedModel(), "unidentified context marked patron: non-patron chat");
            check(!builtAsPatron.patronColumn(), "non-patron column for an unidentified context");

            // A saved value on an unidentified context is ignored: the payer is unknown, the server default applies.
            SuggestionContext ignored = ctx(null, false, "budget-a", true);
            checkEquals("balance-b", pick(Player2Feature.DOING_TASKS, ignored, plain, OUTSIDE).presetId(), "saved value ignored");
            checkEquals(SuggestionContext.SERVER_DEFAULT, selection(ignored, plain).requestedId(), "requested server_default");
        } finally {
            setServerDefault("balance-a");
        }
    }

    /** Tests 10 and 11 and R5: a preset that isn't loaded, a server default that isn't loaded, a replaced balance-a. */
    private static void missingPresetsFallBack(BuiltinSuggestionData builtin, SuggestionSnapshot plain) throws Exception {
        UUID p = RoutingTestSupport.PAYER;
        setServerDefault("balance-b");
        try {
            SuggestionContext ghost = ctx(p, false, "ghost-preset", true);
            SuggestionPick pick = pick(Player2Feature.DOING_TASKS, ghost, plain, OUTSIDE);
            checkEquals("balance-b", pick.presetId(), "an id that isn't loaded gives the server default");
            checkEquals("ghost-preset", ghost.savedPresetId(), "the saved value is unchanged");
            PresetSelection s = selection(ghost, plain);
            checkEquals(SelectionReason.PLAYER_PRESET_NOT_LOADED, s.reason(), "status reason");
            checkEquals("ghost-preset", s.requestedId(), "status says what was asked for");
            checkEquals("balance-b", s.usedId(), "and what was used");
        } finally {
            setServerDefault("balance-a");
        }

        // The server default isn't loaded: balance-a as loaded. Built-in first ...
        setServerDefault("ghost-default");
        try {
            SuggestionContext any = ctx(p, false, null, false);
            SuggestionPick builtinA = pick(Player2Feature.PLANNING_TASKS, any, plain, OUTSIDE);
            checkEquals("balance-a", builtinA.presetId(), "balance-a is the last resort");
            checkEquals(V3, builtinA.routing().suggestedModel(), "built-in balance-a planning for a non-patron");
            checkEquals(SelectionReason.SERVER_DEFAULT_NOT_LOADED, selection(any, plain).reason(), "status reason");
            checkEquals("ghost-default", selection(any, plain).serverDefaultId(), "status names the missing server default");

            // ... then with a valid replacement file for balance-a: the replacement is respected.
            Path root = RoutingTestSupport.tempDir("pe-resolver-replaced-");
            try {
                write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("balance-a.json"), presetJson(null, null,
                        "{\"planning-tasks\": {\"nonPatron\": \"gpt_6_luna\", \"patron\": \"gpt_6_luna\"}}"));
                SuggestionSnapshot replaced = ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
                SuggestionPick respected = pick(Player2Feature.PLANNING_TASKS, any, replaced, OUTSIDE);
                checkEquals("balance-a", respected.presetId(), "balance-a as loaded");
                checkEquals("gpt_6_luna", respected.routing().suggestedModel(), "the valid replacement is respected");
                checkEquals(SelectionReason.SERVER_DEFAULT_NOT_LOADED, selection(any, replaced).reason(), "managers can see why");
                // A player whose choice and the server default are both missing gets the same.
                SuggestionContext both = ctx(p, false, "also-missing", false);
                checkEquals("balance-a", pick(Player2Feature.PLANNING_TASKS, both, replaced, OUTSIDE).presetId(), "both missing");
                // The unchanged built-in is untouched by all of it.
                checkEquals(V3, builtin.preset("balance-a").choice(Player2Feature.PLANNING_TASKS).nonPatron(), "built-in intact");
            } finally {
                RoutingTestSupport.deleteTree(root);
            }
        } finally {
            setServerDefault("balance-a");
        }
    }

    /** Fresh patron: patron column. Stale, failed refresh, none, no tier, unidentified: non-patron. */
    private static void patronColumn(SuggestionSnapshot plain) throws Exception {
        UUID owner = RoutingTestSupport.PAYER;
        Player2PayerResolution.ApiBillingContext billing = RoutingTestSupport.storedTokenBilling("alice", owner);
        BudgetThresholds oneMinute = RoutingTestSupport.thresholds(60);
        Path world = RoutingTestSupport.tempDir("pe-resolver-world-");
        try {
            JoulesCache.JoulesSnapshot patron = JoulesSnapshotFixtures.snapshot(100, "Patron");
            SuggestionContext fresh = SuggestionContext.from(world, billing, patron, oneMinute);
            check(fresh.confirmedPatron(), "a fresh patron snapshot confirms the patron");
            SuggestionPick chat = pick(Player2Feature.CHAT_AND_PERSONALITY, withPreset(fresh, "balance-b"), plain, OUTSIDE);
            checkEquals(PRO, chat.routing().suggestedModel(), "fresh patron: the patron choice");
            check(chat.patronColumn(), "patron column");
            // The routing always carries the non-patron choice for the single 402 resend.
            checkEquals(V3, chat.routing().nonPatronSuggestion(), "non-patron choice kept for the resend");
            checkEquals(V3, chat.routing().forAccountSwitch().suggestedModel(), "the resend suggests the non-patron choice");
            check(chat.routing().forAccountSwitch().nonPatronSuggestion() == null, "and carries no further alternative");

            SuggestionContext nonPatron = withPatron(fresh, false);
            SuggestionPick np = pick(Player2Feature.CHAT_AND_PERSONALITY, withPreset(nonPatron, "balance-b"), plain, OUTSIDE);
            checkEquals(V3, np.routing().suggestedModel(), "non-patron choice");
            checkEquals(V3, np.routing().nonPatronSuggestion(), "the non-patron pick carries itself");
            check(!np.patronColumn(), "non-patron column");

            // Surge applies to both suggestions with the same instant: a patron doing-tasks pick inside a window.
            SuggestionPick doing = pick(Player2Feature.DOING_TASKS, withPreset(fresh, "balance-b"), plain, INSIDE);
            checkEquals(ATLAS, doing.routing().suggestedModel(), "patron doing-tasks switches");
            checkEquals(ATLAS, doing.routing().nonPatronSuggestion(), "the resend choice switches with the same instant");
            // A patron's V4 Pro stays on DeepSeek (no flat provider is cheaper), and the resend choice is unaffected.
            SuggestionPick proChat = pick(Player2Feature.CHAT_AND_PERSONALITY, withPreset(fresh, "balance-b"), plain, INSIDE);
            checkEquals(PRO, proChat.routing().suggestedModel(), "V4 Pro stays");
            checkEquals(SurgeRouter.NO_TARGET, proChat.surgeOutcome(), "no cheaper provider");

            // Not confirmed: a patron tier on a snapshot older than the refresh interval.
            JoulesCache.JoulesSnapshot aging = JoulesSnapshotFixtures.snapshot(100, "Patron VIP");
            BudgetThresholds oneSecond = RoutingTestSupport.thresholds(1);
            check(SuggestionContext.from(world, billing, aging, oneSecond).confirmedPatron(), "fresh at first");
            Thread.sleep(1_250);
            SuggestionContext stale = SuggestionContext.from(world, billing, aging, oneSecond);
            check(!stale.confirmedPatron(), "a stale snapshot does not confirm");
            checkEquals(V3, suggestion(Player2Feature.CHAT_AND_PERSONALITY, withPreset(stale, "balance-b"), plain, OUTSIDE),
                    "stale: non-patron choice");

            // A failed refresh with nothing cached, a non-patron account, and an unidentified payer.
            SuggestionContext none = SuggestionContext.from(world, billing, null, oneMinute);
            check(!none.confirmedPatron(), "no snapshot");
            checkEquals(V3, suggestion(Player2Feature.CHAT_AND_PERSONALITY, withPreset(none, "balance-b"), plain, OUTSIDE),
                    "no snapshot: non-patron choice");
            SuggestionContext free = SuggestionContext.from(world, billing, JoulesSnapshotFixtures.snapshot(100, ""), oneMinute);
            check(!free.confirmedPatron(), "no patron tier");
        } finally {
            RoutingTestSupport.deleteTree(world);
        }
        // The resolver itself never invents a patron: an unidentified payer built by the caller as non-patron stays so.
        checkEquals(V3, suggestion(Player2Feature.CHAT_AND_PERSONALITY, ctx(null, false, null, true), plain, OUTSIDE),
                "unidentified, non-patron");
    }

    private static SuggestionContext withPreset(SuggestionContext base, String preset) {
        return new SuggestionContext(base.payerUuid(), base.payerLabel(), base.payerMode(), base.confirmedPatron(), preset,
                base.surgeRouting(), base.settingsUnreadable(), base.modelRouting());
    }

    private static SuggestionContext withPatron(SuggestionContext base, boolean patron) {
        return new SuggestionContext(base.payerUuid(), base.payerLabel(), base.payerMode(), patron, base.savedPresetId(),
                base.surgeRouting(), base.settingsUnreadable(), base.modelRouting());
    }

    // ---------------------------------------------------------------------------------------------------------

    private static Path settingsFile(Path world, UUID owner) {
        return Player2NpcPersistencePaths.userSettingsFile(world, owner);
    }

    /** The real Path-based reader, an isolated world directory, and the payer who actually pays. */
    private static void payerSettingsFromTheRealReader(BuiltinSuggestionData builtin, SuggestionSnapshot plain) throws Exception {
        Path world = RoutingTestSupport.tempDir("pe-resolver-settings-");
        try {
            UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
            UUID other = UUID.fromString("00000000-0000-0000-0000-0000000000b3");
            Player2PayerResolution.ApiBillingContext billing = RoutingTestSupport.storedTokenBilling("alice", owner);
            BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);

            // No file: the defaults.
            SuggestionContext none = SuggestionContext.from(world, billing, null, thresholds);
            checkEquals("token:alice", none.payerLabel(), "a stored-token payer is labelled by account");
            checkEquals(owner, none.payerUuid(), "the payer UUID is the stored-token owner's");
            checkEquals(SuggestionContext.SERVER_DEFAULT, none.savedPresetId(), "default preset");
            check(none.surgeRouting() && !none.settingsUnreadable(), "default surge on, readable");

            // The payer's own saved preset and surge setting win; other keys are ignored and the file isn't touched.
            write(settingsFile(world, owner), "{\"suggestionPreset\": \"performance-c\", \"surgeRouting\": false,"
                    + " \"someOtherSetting\": 7}");
            write(settingsFile(world, other), "{\"suggestionPreset\": \"budget-a\", \"surgeRouting\": true}");
            SuggestionContext mine = SuggestionContext.from(world, billing, JoulesSnapshotFixtures.snapshot(1, "Patron"), thresholds);
            checkEquals("performance-c", mine.savedPresetId(), "own preset");
            check(!mine.surgeRouting(), "own surge setting");
            checkEquals("performance-c", pick(Player2Feature.CHAT_AND_PERSONALITY, mine, plain, OUTSIDE).presetId(), "used");
            // performance-a has Flash in its non-patron doing-tasks cell: use it to show the payer's own surge setting.
            write(settingsFile(world, owner), "{\"suggestionPreset\": \"performance-a\", \"surgeRouting\": false}");
            SuggestionContext off = SuggestionContext.from(world, billing, null, thresholds);
            checkEquals(FLASH, suggestion(Player2Feature.DOING_TASKS, off, plain, INSIDE), "surge off for this payer: no switch");
            write(settingsFile(world, owner), "{\"suggestionPreset\": \"performance-a\", \"surgeRouting\": true}");
            SuggestionContext on = SuggestionContext.from(world, billing, null, thresholds);
            checkEquals(ATLAS, suggestion(Player2Feature.DOING_TASKS, on, plain, INSIDE), "surge on for this payer: switch");
            // Another payer's file is never consulted for this payer.
            checkEquals("performance-a", on.savedPresetId(), "not budget-a from the other payer's file");
            check(Files.exists(settingsFile(world, other)), "other file intact");
            // Re-read every call (the file is not cached).
            write(settingsFile(world, owner), "{\"suggestionPreset\": \"budget-c\"}");
            checkEquals("budget-c", SuggestionContext.from(world, billing, null, thresholds).savedPresetId(), "re-read from disk");

            // Reader cases: value shapes.
            Object[][] shapes = {
                    {"{}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": \"\"}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": \"   \"}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": 5}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": null}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": [\"x\"]}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": true}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"suggestionPreset\": \"ghost\"}", "ghost", true, false},
                    {"{\"suggestionPreset\": \"Not A Valid Id!\"}", "Not A Valid Id!", true, false},
                    {"{\"suggestionPreset\": \"server_default\"}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"surgeRouting\": false}", SuggestionContext.SERVER_DEFAULT, false, false},
                    {"{\"surgeRouting\": true}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"surgeRouting\": \"false\"}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"surgeRouting\": 0}", SuggestionContext.SERVER_DEFAULT, true, false},
                    {"{\"surgeRouting\": null}", SuggestionContext.SERVER_DEFAULT, true, false},
                    // Unreadable files give the defaults, flagged, and are never rewritten.
                    {"{ not json", SuggestionContext.SERVER_DEFAULT, true, true},
                    {"[]", SuggestionContext.SERVER_DEFAULT, true, true},
                    {"\"text\"", SuggestionContext.SERVER_DEFAULT, true, true},
                    {"", SuggestionContext.SERVER_DEFAULT, true, true},
            };
            for (Object[] shape : shapes) {
                Path target = write(settingsFile(world, owner), (String) shape[0]);
                byte[] bytes = Files.readAllBytes(target);
                SuggestionContext.RoutingSettings read = Player2NpcOwnerSettingsReader.routingSettings(world, owner);
                String label = shape[0].toString();
                checkEquals(shape[1], read.suggestionPreset(), "preset for " + label);
                checkEquals(shape[2], read.surgeRouting(), "surge for " + label);
                checkEquals(shape[3], read.unreadable(), "unreadable flag for " + label);
                check(java.util.Arrays.equals(bytes, Files.readAllBytes(target)), "never rewritten: " + label);
                SuggestionContext viaContext = SuggestionContext.from(world, billing, null, thresholds);
                checkEquals(shape[3], viaContext.settingsUnreadable(), "context flag for " + label);
                // A readable file gets a suggestion (fail open to the server default). A damaged one gets none: whether
                // the player had routing off can't be known.
                checkEquals(shape[3], !viaContext.modelRouting(), "routing off for " + label);
                checkEquals(shape[3], suggestion(Player2Feature.DOING_TASKS, viaContext, plain, OUTSIDE) == null,
                        "suggestion only for a readable file: " + label);
            }
            // A directory where the file should be, and a file over the size cap.
            Files.delete(settingsFile(world, owner));
            Files.createDirectories(settingsFile(world, owner));
            check(Player2NpcOwnerSettingsReader.routingSettings(world, owner).unreadable(), "a directory is unreadable");
            Files.delete(settingsFile(world, owner));
            write(settingsFile(world, owner), "{\"suggestionPreset\": \"" + "x".repeat((1 << 20) + 10) + "\"}");
            check(Player2NpcOwnerSettingsReader.routingSettings(world, owner).unreadable(), "an oversized file is unreadable");
            // The static key names are the persisted names.
            checkEquals("suggestionPreset", Player2NpcOwnerSettingsReader.KEY_SUGGESTION_PRESET, "key");
            checkEquals("surgeRouting", Player2NpcOwnerSettingsReader.KEY_SURGE_ROUTING, "key");
        } finally {
            RoutingTestSupport.deleteTree(world);
        }
    }

    /** The settings-reader seam: not called without a payer UUID or a world root; a throwing reader fails open. */
    private static void settingsContextSeam() {
        AtomicInteger calls = new AtomicInteger();
        UUID owner = RoutingTestSupport.PAYER;
        Player2PayerResolution.ApiBillingContext known = RoutingTestSupport.storedTokenBilling("bob", owner);
        Player2PayerResolution.ApiBillingContext nobody = new Player2PayerResolution.ApiBillingContext(null, null, null);
        BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);
        java.util.function.BiFunction<Path, UUID, SuggestionContext.RoutingSettings> reader = (root, uuid) -> {
            calls.incrementAndGet();
            return new SuggestionContext.RoutingSettings("budget-b", false, false, true);
        };
        SuggestionContext viaSeam = SuggestionContext.from(Path.of("w"), known, null, thresholds, reader);
        checkEquals("budget-b", viaSeam.savedPresetId(), "reader result used");
        check(!viaSeam.surgeRouting(), "reader surge used");
        checkEquals(1, calls.get(), "called once for an identified payer");
        SuggestionContext.from(Path.of("w"), nobody, null, thresholds, reader);
        SuggestionContext.from(null, known, null, thresholds, reader);
        checkEquals(1, calls.get(), "not called without a payer UUID or without a world root");
        SuggestionContext failing = SuggestionContext.from(Path.of("w"), known, null, thresholds, (root, uuid) -> {
            throw new IllegalStateException("simulated");
        });
        check(failing.settingsUnreadable() && failing.surgeRouting() && !failing.modelRouting(),
                "a throwing reader gives the unreadable defaults, with routing off");
        checkEquals(SuggestionContext.SERVER_DEFAULT, failing.savedPresetId(), "server default");
        SuggestionContext nullResult = SuggestionContext.from(Path.of("w"), known, null, thresholds, (root, uuid) -> null);
        checkEquals(SuggestionContext.SERVER_DEFAULT, nullResult.savedPresetId(), "a null result means defaults");
        // The payer label never comes from a name lookup: it is the stored account or "unidentified".
        checkEquals("token:bob", SuggestionContext.payerLabel(known), "stored-token label");
        checkEquals(SuggestionContext.UNIDENTIFIED_PAYER_LABEL, SuggestionContext.payerLabel(nobody), "unidentified label");
        checkEquals(SuggestionContext.UNIDENTIFIED_PAYER_LABEL, SuggestionContext.payerLabel(null), "null billing");
    }

    // ---------------------------------------------------------------------------------------------------------

    /** A clock that answers from a script and counts how often it is asked. */
    private static final class ScriptedClock extends Clock {
        private final Instant[] answers;
        int reads;

        ScriptedClock(String... isoAnswers) {
            answers = new Instant[isoAnswers.length];
            for (int i = 0; i < isoAnswers.length; i++) {
                answers[i] = Instant.parse(isoAnswers[i]);
            }
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.systemDefault();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return answers[Math.min(reads++, answers.length - 1)];
        }
    }

    /** G1 / R2-1: one snapshot per pick and exactly one clock read, for both suggestions. */
    private static void oneSnapshotAndOneInstant(BuiltinSuggestionData builtin, SuggestionSnapshot plain) throws Exception {
        UUID p = RoutingTestSupport.PAYER;
        SuggestionContext patron = ctx(p, true, "balance-b", true);

        // The clock answers on different sides of the 04:00 edge on consecutive reads. Only the first read counts.
        ScriptedClock insideFirst = new ScriptedClock("2026-10-26T03:59:59.999Z", "2026-10-26T04:00:00Z");
        SuggestionPick a = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, patron, plain, insideFirst);
        checkEquals(1, insideFirst.reads, "exactly one clock read");
        checkEquals(ATLAS, a.routing().suggestedModel(), "the selected suggestion agrees with the first read");
        checkEquals(ATLAS, a.routing().nonPatronSuggestion(), "so does the non-patron suggestion");

        ScriptedClock outsideFirst = new ScriptedClock("2026-10-26T04:00:00Z", "2026-10-26T03:59:59.999Z");
        SuggestionPick b = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, patron, plain, outsideFirst);
        checkEquals(1, outsideFirst.reads, "exactly one clock read");
        checkEquals(FLASH, b.routing().suggestedModel(), "outside on the first read");
        checkEquals(FLASH, b.routing().nonPatronSuggestion(), "and for the resend choice too");

        // An unreadable first read means no switch for either suggestion, still one read.
        ScriptedClock unreadable = new ScriptedClock("1970-01-05T02:00:00Z", INSIDE);
        SuggestionPick c = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, patron, plain, unreadable);
        checkEquals(1, unreadable.reads, "one read");
        checkEquals(FLASH, c.routing().suggestedModel(), "implausible: no switch");
        checkEquals(FLASH, c.routing().nonPatronSuggestion(), "implausible: no switch for the resend choice either");
        checkEquals(SurgeRouter.CLOCK_UNREADABLE, c.surgeOutcome(), "outcome");

        // The pure seam: an explicit instant, and a literal "unreadable".
        SuggestionPick pure = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, patron, plain, Instant.parse(INSIDE));
        checkEquals(ATLAS, pure.routing().suggestedModel(), "pure seam with an instant");
        SuggestionPick unread = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, patron, plain, (Instant) null);
        checkEquals(FLASH, unread.routing().suggestedModel(), "pure seam with no instant: no switch");

        // One snapshot: the explicit snapshot is used even though a different one is published meanwhile.
        Path rootA = RoutingTestSupport.tempDir("pe-resolver-snapA-");
        Path rootB = RoutingTestSupport.tempDir("pe-resolver-snapB-");
        try {
            String weekdays = "[\"MONDAY\",\"TUESDAY\",\"WEDNESDAY\",\"THURSDAY\",\"FRIDAY\"]";
            // A: balance-b replaced (doing-tasks = glm_5_3 for patrons ...), and Flash switches all day.
            write(rootA.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("balance-b.json"), presetJson(null, null,
                    "{\"chat-and-personality\": {\"nonPatron\": \"gpt_6_luna\", \"patron\": \"glm_5_3\"}}"));
            write(rootA.resolve(SurgeScheduleFile.FILE_NAME), "{\"schemaVersion\": 1, \"rules\": [{\"model\": \"" + FLASH
                    + "\", \"multiplier\": 2.0, \"target\": \"" + ATLAS + "\", \"windowsUtc\": [{\"days\": " + weekdays
                    + ", \"start\": \"00:00\", \"end\": \"24:00\"}]}]}");
            write(rootB.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("balance-b.json"), presetJson(null, null,
                    "{\"chat-and-personality\": {\"nonPatron\": \"claude-haiku-5-5\", \"patron\": \"claude-haiku-5-5\"}}"));
            SuggestionSnapshot snapshotA = ModelSuggestionStore.reload(rootA, builtin);
            SuggestionContext ctx = ctx(p, true, "balance-b", true); // created while A is published

            SuggestionSnapshot snapshotB = ModelSuggestionStore.reload(rootB, builtin); // a reload between context and pick
            check(snapshotA != snapshotB && !snapshotA.listIdentity().equals(snapshotB.listIdentity()), "the lists differ");

            SuggestionPick fromA = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx, snapshotA,
                    clock(OUTSIDE));
            checkEquals("glm_5_3", fromA.routing().suggestedModel(), "A's patron choice");
            checkEquals("gpt_6_luna", fromA.routing().nonPatronSuggestion(), "A's non-patron choice (same snapshot)");
            checkEquals(snapshotA.listIdentity(), fromA.listIdentity(), "A's identity is logged");
            SuggestionPick doingA = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, ctx, snapshotA, clock(OUTSIDE));
            checkEquals(ATLAS, doingA.routing().suggestedModel(), "A's schedule (all-day window) is part of the snapshot");

            SuggestionPick fromB = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx, snapshotB,
                    clock(OUTSIDE));
            checkEquals("claude-haiku-5-5", fromB.routing().suggestedModel(), "B's choices");
            checkEquals("claude-haiku-5-5", fromB.routing().nonPatronSuggestion(), "B's non-patron choice");
            SuggestionPick doingB = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, ctx, snapshotB, clock(OUTSIDE));
            checkEquals(FLASH, doingB.routing().suggestedModel(), "B's schedule: outside every window");

            // The production convenience overload captures the published snapshot once and uses it throughout.
            SuggestionPick published = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx);
            checkEquals(snapshotB.listIdentity(), published.listIdentity(), "the published list is used");
            checkEquals("claude-haiku-5-5", published.routing().suggestedModel(), "and all of its content");
            checkEquals("balance-b", published.presetId(), "preset");
        } finally {
            RoutingTestSupport.deleteTree(rootA);
            RoutingTestSupport.deleteTree(rootB);
            ModelSuggestionStore.publishForTest(SuggestionSnapshot.unavailable());
        }
    }

    /** Tests 2 and 3 through requests: a new file's models and a replacement's models are what a request carries. */
    private static void presetFilesAreUsedByRequests(BuiltinSuggestionData builtin) throws Exception {
        Path root = RoutingTestSupport.tempDir("pe-resolver-files-");
        try {
            write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("my-preset.json"), presetJson("My preset", "balance-c",
                    "{\"planning-tasks\": {\"nonPatron\": \"deepseek_v3_2\", \"patron\": \"glm_5_3\"}}"));
            write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("balance-c.json"), presetJson(null, null,
                    "{\"doing-tasks\": {\"nonPatron\": \"deepseek_v4_1_flash\", \"patron\": \"deepseek_v4_1_flash\"}}"));
            SuggestionSnapshot snapshot = ModelSuggestionStore.build(root, builtin, SuggestionSnapshot.unavailable());
            UUID p = RoutingTestSupport.PAYER;

            SuggestionContext mine = ctx(p, true, "my-preset", false);
            checkEquals("glm_5_3", suggestion(Player2Feature.PLANNING_TASKS, mine, snapshot, OUTSIDE), "its own patron choice");
            checkEquals("deepseek_v3_2", pick(Player2Feature.PLANNING_TASKS, mine, snapshot, OUTSIDE).routing().nonPatronSuggestion(),
                    "its own non-patron choice");
            // Features it left out use its base's choices (balance-c as shipped, not as replaced).
            checkEquals("gpt_6_luna", suggestion(Player2Feature.DOING_TASKS, mine, snapshot, OUTSIDE), "base's choice for a left-out feature");
            checkEquals("my-preset", pick(Player2Feature.PLANNING_TASKS, mine, snapshot, OUTSIDE).presetId(), "preset id");

            SuggestionContext replaced = ctx(p, false, "balance-c", false);
            checkEquals(FLASH, suggestion(Player2Feature.DOING_TASKS, replaced, snapshot, OUTSIDE), "the replacement's choice");
            checkEquals("deepseek_v3_2", suggestion(Player2Feature.CHAT_AND_PERSONALITY, replaced, snapshot, OUTSIDE),
                    "everything else from the built-in balance-c");

            // Every request carries a suggestion, even from partly broken files.
            for (Player2Feature feature : Player2Feature.values()) {
                for (boolean patron : new boolean[] {false, true}) {
                    SuggestionPick pick = pick(feature, ctx(p, patron, "my-preset", true), snapshot, OUTSIDE);
                    check(pick.routing().suggestedModel() != null && pick.routing().nonPatronSuggestion() != null,
                            "a suggestion for " + feature.key());
                }
            }
        } finally {
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** Test 10: a saved preset that disappears from the list gives the server default; the saved value stays. */
    private static void savedPresetRemovedKeepsTheSavedValue(BuiltinSuggestionData builtin) throws Exception {
        Path root = RoutingTestSupport.tempDir("pe-resolver-removed-");
        Path world = RoutingTestSupport.tempDir("pe-resolver-removed-world-");
        try {
            UUID owner = RoutingTestSupport.PAYER;
            Path settings = write(settingsFile(world, owner), "{\"suggestionPreset\": \"my-preset\", \"surgeRouting\": true}");
            byte[] bytes = Files.readAllBytes(settings);
            long modified = Files.getLastModifiedTime(settings).toMillis();
            Path file = write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("my-preset.json"),
                    presetJson("My preset", "budget-a", null));
            Player2PayerResolution.ApiBillingContext billing = RoutingTestSupport.storedTokenBilling("carol", owner);

            ModelSuggestionStore.reload(root, builtin);
            SuggestionContext before = SuggestionContext.from(world, billing, null, RoutingTestSupport.thresholds(60));
            SuggestionPick used = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, before);
            checkEquals("my-preset", used.presetId(), "the saved preset is used while it exists");
            checkEquals("gpt_6_luna", used.routing().suggestedModel(), "budget-a models");

            Files.delete(file);
            ModelSuggestionStore.reload(root, builtin);
            SuggestionContext after = SuggestionContext.from(world, billing, null, RoutingTestSupport.thresholds(60));
            checkEquals("my-preset", after.savedPresetId(), "the saved value is unchanged");
            SuggestionPick fallback = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, after);
            checkEquals("balance-a", fallback.presetId(), "the server default applies");
            checkEquals(V3, fallback.routing().suggestedModel(), "and its models");
            PresetSelection why = selection(after, ModelSuggestionStore.snapshot());
            checkEquals(SelectionReason.PLAYER_PRESET_NOT_LOADED, why.reason(), "the status explains why");
            checkEquals("my-preset", why.requestedId(), "asked for");
            checkEquals("balance-a", why.usedId(), "used");
            check(java.util.Arrays.equals(bytes, Files.readAllBytes(settings)), "the player's file is not rewritten");
            checkEquals(modified, Files.getLastModifiedTime(settings).toMillis(), "nor touched");

            // When the file comes back, the same saved choice applies again.
            write(file, presetJson("My preset", "budget-a", null));
            ModelSuggestionStore.reload(root, builtin);
            checkEquals("my-preset", ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, after).presetId(),
                    "the saved choice applies again");
        } finally {
            ModelSuggestionStore.publishForTest(SuggestionSnapshot.unavailable());
            RoutingTestSupport.deleteTree(root);
            RoutingTestSupport.deleteTree(world);
        }
    }

    /** Test 12: a request keeps the models it was given; the next request sees the new list. */
    private static void reloadDuringARequest(BuiltinSuggestionData builtin) throws Exception {
        Path root = RoutingTestSupport.tempDir("pe-resolver-reload-");
        try {
            Path file = write(root.resolve(SuggestionPresetFolder.FOLDER_NAME).resolve("live.json"),
                    presetJson("Live", "budget-a", "{\"chat-and-personality\": {\"nonPatron\": \"deepseek_v3_2\"}}"));
            ModelSuggestionStore.reload(root, builtin);
            SuggestionContext ctx = ctx(RoutingTestSupport.PAYER, false, "live", false);

            SuggestionPick inFlight = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx);
            String identityBefore = inFlight.listIdentity();
            checkEquals(V3, inFlight.routing().suggestedModel(), "the request's model");

            write(file, presetJson("Live", "budget-a", "{\"chat-and-personality\": {\"nonPatron\": \"gpt_6_luna\"}}"));
            SuggestionSnapshot reloaded = ModelSuggestionStore.reload(root, builtin);
            check(!reloaded.listIdentity().equals(identityBefore), "a change to one file alone changes the list identity");

            // The request that was already built keeps its models: the routing is immutable.
            checkEquals(V3, inFlight.routing().suggestedModel(), "the in-flight request keeps its model");
            checkEquals(identityBefore, inFlight.listIdentity(), "and the identity it logged");
            SuggestionPick next = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx);
            checkEquals("gpt_6_luna", next.routing().suggestedModel(), "the next request uses the new list");
            checkEquals(reloaded.listIdentity(), next.listIdentity(), "and logs the new identity");

            // An unchanged reload keeps the identity.
            checkEquals(reloaded.listIdentity(), ModelSuggestionStore.reload(root, builtin).listIdentity(), "unchanged reload");
        } finally {
            ModelSuggestionStore.publishForTest(SuggestionSnapshot.unavailable());
            RoutingTestSupport.deleteTree(root);
        }
    }

    /** The built-in data is unavailable: feature key only; a null snapshot or context is handled the same way. */
    private static void unavailableData() {
        SuggestionContext ctx = ctx(RoutingTestSupport.PAYER, true, null, true);
        for (SuggestionSnapshot snapshot : new SuggestionSnapshot[] {SuggestionSnapshot.unavailable(), null}) {
            SuggestionPick pick = ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE, ctx, snapshot, Instant.parse(INSIDE));
            check(pick.routing().suggestedModel() == null && pick.routing().nonPatronSuggestion() == null, "no suggestion");
            checkEquals("mod-knowledge", pick.routing().featureKey(), "the feature key is still sent");
            checkEquals("tester", pick.payerLabel(), "payer label");
        }
        SuggestionPick noCtx = ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE, null,
                plainSnapshotOrFail(), Instant.parse(INSIDE));
        check(noCtx.routing().suggestedModel() == null, "no context: no suggestion");
        checkEquals(SuggestionContext.UNIDENTIFIED_PAYER_LABEL, noCtx.payerLabel(), "labelled unidentified");
    }

    private static SuggestionSnapshot plainSnapshotOrFail() {
        return plainSnapshot(RoutingTestSupport.builtin());
    }

    private static void preconditions(SuggestionSnapshot plain) {
        boolean rejected = false;
        try {
            ModelSuggestionResolver.resolve(null, ctx(null, false, null, true), plain, Instant.parse(INSIDE));
        } catch (NullPointerException e) {
            rejected = true;
        }
        check(rejected, "a null feature is a programming error");
        // Non-ASCII or oversized saved ids are plain strings here: they simply aren't loaded.
        SuggestionContext odd = ctx(RoutingTestSupport.PAYER, false, "äö ".repeat(100), true);
        checkEquals("balance-a", pick(Player2Feature.DOING_TASKS, odd, plain, OUTSIDE).presetId(), "odd saved id falls back");
    }
}
