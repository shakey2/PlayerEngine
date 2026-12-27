package com.player2.playerengine.player2api.config;

import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.check;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.readBytes;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.readJson;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.root;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.serverConfigPath;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.withIsolatedRoot;
import static com.player2.playerengine.player2api.config.RoutingSelfTestSupport.writeText;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.executor.BudgetFallbackBehavior;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Proves the one-time conversion of the retired budget profile settings (plan "Retiring profiles and migrating
 * budget settings", Validation matrix row 4): the ordered load transaction, the legacy-field fixtures, the
 * failed-save restart, admin saves, and the exactly-once operator notice. Offline; isolated root; no network.
 */
public final class LegacyProfileRoutingMigrationSelfTest {
    /** Unrelated settings, all inside their valid ranges, that must survive the conversion unchanged. */
    private static final String UNRELATED = "\"payerMode\":\"OWNER_PAYS_ALL\",\"callByNameChat\":false,"
            + "\"softBudgetCallsPerWindow\":10,\"hardBudgetCallsPerWindow\":20,\"budgetWindowMinutes\":30,"
            + "\"softJoulesThreshold\":100,\"hardJoulesThreshold\":200,\"joulesRefreshIntervalSeconds\":120,"
            + "\"ragTopK\":8,\"ragMinGoalChars\":4,\"chatCompletionMaxOutputTokens\":4000,"
            + "\"maxSpawnedCompanionsPerPlayer\":5";
    private static final List<String> LEGACY_KEYS = List.of("fallbackProfile", "budgetFallbackBehavior");
    private static final String NOTICE_KEY = "message.playerengine.budget.profile_switch_retired";

    private LegacyProfileRoutingMigrationSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("LegacyProfileRoutingMigrationSelfTest: all checks passed");
    }

    public static void run() {
        RoutingSelfTestSupport.bootstrap();
        applyContract();
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::legacyFixtures);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::outOfRangeFixture);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::playerBudgetFileUntouched);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::conversionPersistedByLoadAlone);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::failedSaveThenRestart);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::adminSaveAfterFailedMigrationSave);
        withIsolatedRoot(LegacyProfileRoutingMigrationSelfTest::noticeDelivery);
    }

    // ---- pure apply() contract ----

    private static void applyContract() {
        Gson gson = new Gson();
        Player2ServerRuntimeConfig fresh = new Player2ServerRuntimeConfig();
        check(LegacyProfileRoutingMigration.apply(fresh) == LegacyProfileRoutingMigration.MigrationOutcome.NONE,
                "a config without legacy fields converts nothing");
        check(!gson.toJson(fresh).contains("fallbackProfile") && !gson.toJson(fresh).contains("budgetFallbackBehavior"),
                "fresh configs never write the legacy keys");

        Player2ServerRuntimeConfig sw = gson.fromJson(
                "{\"budgetFallbackBehavior\":\"SWITCH_PROFILE\",\"fallbackProfile\":\"x\"}",
                Player2ServerRuntimeConfig.class);
        check(sw.legacyBudgetFallbackBehavior() == BudgetFallbackBehavior.SWITCH_PROFILE, "legacy behavior binds");
        LegacyProfileRoutingMigration.MigrationOutcome first = LegacyProfileRoutingMigration.apply(sw);
        check(first.changed() && first.switchConverted(), "SWITCH_PROFILE is reported as converted");
        check(sw.isProfileSwitchRetiredNoticePending(), "SWITCH_PROFILE sets the notice flag");
        check(sw.legacyBudgetFallbackBehavior() == null && sw.legacyFallbackProfile() == null, "legacy fields cleared");
        check(LegacyProfileRoutingMigration.apply(sw) == LegacyProfileRoutingMigration.MigrationOutcome.NONE,
                "a second call on the same object returns NONE");
        check(sw.isProfileSwitchRetiredNoticePending(), "a second call does not clear the flag");

        Player2ServerRuntimeConfig stop = gson.fromJson("{\"budgetFallbackBehavior\":\"HARD_STOP\"}",
                Player2ServerRuntimeConfig.class);
        LegacyProfileRoutingMigration.MigrationOutcome stopOutcome = LegacyProfileRoutingMigration.apply(stop);
        check(stopOutcome.changed() && !stopOutcome.switchConverted() && !stop.isProfileSwitchRetiredNoticePending(),
                "HARD_STOP is dropped without a notice");

        Player2ServerRuntimeConfig onlyProfile = gson.fromJson("{\"fallbackProfile\":\"cheap\"}",
                Player2ServerRuntimeConfig.class);
        LegacyProfileRoutingMigration.MigrationOutcome profileOutcome = LegacyProfileRoutingMigration.apply(onlyProfile);
        check(profileOutcome.changed() && !profileOutcome.switchConverted()
                && !onlyProfile.isProfileSwitchRetiredNoticePending(), "a lone profile name is dropped without a notice");

        Player2ServerRuntimeConfig unknown = gson.fromJson("{\"budgetFallbackBehavior\":\"FOO\"}",
                Player2ServerRuntimeConfig.class);
        check(unknown.legacyBudgetFallbackBehavior() == null, "an unknown behavior binds to null (absent)");
        check(LegacyProfileRoutingMigration.apply(unknown) == LegacyProfileRoutingMigration.MigrationOutcome.NONE,
                "an unknown behavior converts nothing and sets no notice");
    }

    // ---- fixtures through the real load transaction ----

    private record Fixture(String name, String behavior, String profileJson, boolean expectPending) {
    }

    private static void legacyFixtures() {
        String longName = "p".repeat(10 * 1024);
        String controlName = "bad\\u0001name\\u0007\\u001f-" + "q".repeat(10 * 1024);
        List<Fixture> fixtures = List.of(
                new Fixture("HARD_STOP+blank", "HARD_STOP", "\"\"", false),
                new Fixture("HARD_STOP+Default", "HARD_STOP", "\"Default\"", false),
                new Fixture("HARD_STOP+named", "HARD_STOP", "\"cheap-profile\"", false),
                new Fixture("SWITCH_PROFILE+blank", "SWITCH_PROFILE", "\"\"", true),
                new Fixture("SWITCH_PROFILE+Default", "SWITCH_PROFILE", "\"Default\"", true),
                new Fixture("SWITCH_PROFILE+cheap-profile", "SWITCH_PROFILE", "\"cheap-profile\"", true),
                new Fixture("unknown behavior FOO", "FOO", "\"\"", false),
                new Fixture("only a profile name", null, "\"cheap-profile\"", false),
                new Fixture("SWITCH_PROFILE+10KB name", "SWITCH_PROFILE", "\"" + longName + "\"", true),
                new Fixture("SWITCH_PROFILE+control characters", "SWITCH_PROFILE", "\"" + controlName + "\"", true));
        for (Fixture f : fixtures) {
            String what = f.name();
            StringBuilder json = new StringBuilder("{").append(UNRELATED);
            if (f.behavior() != null) {
                json.append(",\"budgetFallbackBehavior\":\"").append(f.behavior()).append('"');
            }
            if (f.profileJson() != null) {
                json.append(",\"fallbackProfile\":").append(f.profileJson());
            }
            json.append('}');
            writeText(serverConfigPath(), json.toString());
            JsonObject fixture = JsonParser.parseString(json.toString()).getAsJsonObject();

            Player2ServerConfigHolder.load();

            JsonObject onDisk = readJson(serverConfigPath());
            for (String legacy : LEGACY_KEYS) {
                check(!onDisk.has(legacy), what + ": legacy key '" + legacy + "' absent after load");
            }
            assertUnrelatedUnchanged(what, fixture, onDisk);
            check(onDisk.get("profileSwitchRetiredNoticePending").getAsBoolean() == f.expectPending(),
                    what + ": notice pending on disk only for SWITCH_PROFILE");
            check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending() == f.expectPending(),
                    what + ": notice pending in memory only for SWITCH_PROFILE");
            check("balance-a".equals(onDisk.get("defaultSuggestionPreset").getAsString()),
                    what + ": the factory default preset is written");
            String text = new String(readBytes(serverConfigPath()), StandardCharsets.UTF_8);
            check(!text.contains("cheap-profile") && !text.contains("ppppppppppppppppppppppppppp")
                            && !text.contains("qqqqqqqqqqqqqqqqqqqqqqqqqqq"),
                    what + ": no profile name survives anywhere in the settings file");
            String adminView = Player2ServerConfigAdminService.snapshotOf(Player2ServerConfigHolder.get()).toString();
            check(!adminView.contains("cheap-profile") && !adminView.contains("pppppppppp")
                            && !adminView.contains("qqqqqqqqqq"),
                    what + ": no profile name appears in any admin setting");
            check(Player2ServerConfigHolder.get().legacyBudgetFallbackBehavior() == null
                            && Player2ServerConfigHolder.get().legacyFallbackProfile() == null,
                    what + ": published config carries no legacy value");

            byte[] afterFirst = readBytes(serverConfigPath());
            Player2ServerConfigHolder.load();
            check(Arrays.equals(afterFirst, readBytes(serverConfigPath())), what + ": a second load changes nothing");
            Player2ServerConfigHolder.load(); // /playerengine player2 reload runs the same load()
            check(Arrays.equals(afterFirst, readBytes(serverConfigPath())), what + ": reload changes nothing");
            check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending() == f.expectPending(),
                    what + ": reload keeps the notice flag");
        }
    }

    private static void assertUnrelatedUnchanged(String what, JsonObject fixture, JsonObject onDisk) {
        for (String key : JsonParser.parseString("{" + UNRELATED + "}").getAsJsonObject().keySet()) {
            JsonElement expected = fixture.get(key);
            check(expected != null && expected.equals(onDisk.get(key)),
                    what + ": unrelated setting '" + key + "' unchanged (" + expected + " vs " + onDisk.get(key) + ")");
        }
    }

    /** SWITCH_PROFILE plus soft >= hard: the converted save also persists today's validateAndFix clean-up, only. */
    private static void outOfRangeFixture() {
        String json = "{\"payerMode\":\"OWNER_PAYS_ALL\",\"callByNameChat\":false,\"softBudgetCallsPerWindow\":30,"
                + "\"hardBudgetCallsPerWindow\":20,\"budgetWindowMinutes\":30,\"ragTopK\":8,"
                + "\"budgetFallbackBehavior\":\"SWITCH_PROFILE\",\"fallbackProfile\":\"cheap-profile\"}";
        writeText(serverConfigPath(), json);
        JsonObject fixture = JsonParser.parseString(json).getAsJsonObject();
        Player2ServerConfigHolder.load();
        JsonObject onDisk = readJson(serverConfigPath());
        check(onDisk.get("softBudgetCallsPerWindow").getAsInt() == 0,
                "the converted save persists the soft-limit clean-up (soft >= hard is zeroed)");
        for (String key : List.of("payerMode", "callByNameChat", "hardBudgetCallsPerWindow", "budgetWindowMinutes", "ragTopK")) {
            check(fixture.get(key).equals(onDisk.get(key)), "out-of-range fixture: '" + key + "' unchanged");
        }
        check(!onDisk.has("fallbackProfile") && !onDisk.has("budgetFallbackBehavior"), "legacy keys gone");
        check(onDisk.get("profileSwitchRetiredNoticePending").getAsBoolean(), "notice pending");
    }

    /** The migration never opens per-player thresholds; the file stays byte-identical and still binds. */
    private static void playerBudgetFileUntouched() throws Exception {
        Path budget = root().resolve("world").resolve("owners").resolve("00000000-0000-0000-0000-000000000001")
                .resolve("player-budget.json");
        writeText(budget, "{\"softBudgetCallsPerWindow\":7,\"hardBudgetCallsPerWindow\":9,\"budgetWindowMinutes\":15,"
                + "\"softJoulesThreshold\":50,\"hardJoulesThreshold\":60,\"joulesRefreshIntervalSeconds\":90}");
        byte[] before = readBytes(budget);
        var mtime = Files.getLastModifiedTime(budget);
        writeText(serverConfigPath(), "{" + UNRELATED + ",\"budgetFallbackBehavior\":\"SWITCH_PROFILE\"}");
        Player2ServerConfigHolder.load();
        check(Arrays.equals(before, readBytes(budget)) && mtime.equals(Files.getLastModifiedTime(budget)),
                "player-budget.json is byte-identical and was not rewritten");
        com.player2.playerengine.player2api.config.PlayerBudgetConfig thresholds = new Gson().fromJson(
                new String(before, StandardCharsets.UTF_8), com.player2.playerengine.player2api.config.PlayerBudgetConfig.class);
        check(thresholds.getSoftBudgetCallsPerWindow() == 7 && thresholds.getHardBudgetCallsPerWindow() == 9
                        && thresholds.getBudgetWindowMinutes() == 15 && thresholds.getHardJoulesThreshold() == 60,
                "per-player thresholds still read as written");
    }

    // ---- transaction fixtures (i)-(iii) ----

    private static void switchFixture() {
        writeText(serverConfigPath(), "{" + UNRELATED
                + ",\"budgetFallbackBehavior\":\"SWITCH_PROFILE\",\"fallbackProfile\":\"cheap-profile\"}");
    }

    /** (i) conversion persisted with no admin save after it. */
    private static void conversionPersistedByLoadAlone() {
        switchFixture();
        Player2ServerConfigHolder.load();
        JsonObject onDisk = readJson(serverConfigPath());
        check(!onDisk.has("fallbackProfile") && !onDisk.has("budgetFallbackBehavior"),
                "(i) legacy keys gone after load() alone");
        check(onDisk.get("profileSwitchRetiredNoticePending").getAsBoolean(), "(i) pending true on disk");
        check(new Gson().toJsonTree(Player2ServerConfigHolder.get()).equals(onDisk),
                "(i) the published object is exactly what was saved");
    }

    /** (ii) failed save, then restart. */
    private static void failedSaveThenRestart() {
        switchFixture();
        Player2ServerConfigHolder.failSavesForTest = true;
        try {
            Player2ServerConfigHolder.load();
            check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending(),
                    "(ii) the notice stays pending in memory when the conversion save fails");
            check(Player2ServerConfigHolder.get().legacyBudgetFallbackBehavior() == null,
                    "(ii) the published config already stops at limits (no legacy behavior left)");
            JsonObject onDisk = readJson(serverConfigPath());
            check(onDisk.has("budgetFallbackBehavior") && "SWITCH_PROFILE".equals(onDisk.get("budgetFallbackBehavior").getAsString()),
                    "(ii) the file still holds the legacy keys after the failed save");
        } finally {
            Player2ServerConfigHolder.failSavesForTest = false;
        }
        Player2ServerConfigHolder.load();
        JsonObject onDisk = readJson(serverConfigPath());
        check(!onDisk.has("fallbackProfile") && !onDisk.has("budgetFallbackBehavior"),
                "(ii) the next start converts and saves");
        check(onDisk.get("profileSwitchRetiredNoticePending").getAsBoolean()
                        && Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending(),
                "(ii) the notice is pending again after the restart");
    }

    /** (iii) an admin save after a failed migration save writes the converted form. */
    private static void adminSaveAfterFailedMigrationSave() {
        switchFixture();
        Player2ServerConfigHolder.failSavesForTest = true;
        try {
            Player2ServerConfigHolder.load();
        } finally {
            Player2ServerConfigHolder.failSavesForTest = false;
        }
        check(readJson(serverConfigPath()).has("budgetFallbackBehavior"), "(iii) precondition: file still legacy");
        check(Player2ServerConfigAdminService.updateForSelfTest("callByNameChat", "true")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "(iii) an unrelated admin key is applied");
        JsonObject onDisk = readJson(serverConfigPath());
        check(!onDisk.has("fallbackProfile") && !onDisk.has("budgetFallbackBehavior"),
                "(iii) the admin save never re-writes legacy keys");
        check(onDisk.get("profileSwitchRetiredNoticePending").getAsBoolean(), "(iii) pending stays true");
        check(onDisk.get("callByNameChat").getAsBoolean(), "(iii) the admin edit itself was saved");
    }

    // ---- notice fixtures (iv)-(vii) ----

    private static void noticeDelivery() {
        switchFixture();
        Player2ServerConfigHolder.load();

        // (iv) a non-manager join changes nothing, and a stale admin copy cannot clear a pending notice
        List<Component> captured = new ArrayList<>();
        check(!ProfileSwitchNotice.onJoin(false, captured::add), "(iv) non-manager join returns false");
        check(captured.isEmpty(), "(iv) nothing is sent to a non-manager");
        check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending()
                        && readJson(serverConfigPath()).get("profileSwitchRetiredNoticePending").getAsBoolean(),
                "(iv) pending unchanged in memory and on disk");
        Player2ServerRuntimeConfig clearing = Player2ServerConfigHolder.copyCurrent();
        clearing.setProfileSwitchRetiredNoticePending(false);
        check(Player2ServerConfigHolder.setAndSaveChecked(clearing), "(iv) the admin copy saves");
        check(Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending()
                        && readJson(serverConfigPath()).get("profileSwitchRetiredNoticePending").getAsBoolean(),
                "(iv) an admin copy cannot clear a pending notice");

        // (v) first authorized delivery
        check(ProfileSwitchNotice.onJoin(true, captured::add), "(v) manager join returns true");
        check(captured.size() == 1 && captured.get(0).getContents() instanceof TranslatableContents t
                        && NOTICE_KEY.equals(t.getKey()),
                "(v) exactly one profile_switch_retired component was sent");
        check(!Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending()
                        && !readJson(serverConfigPath()).get("profileSwitchRetiredNoticePending").getAsBoolean(),
                "(v) pending false in memory and on disk");

        // (vi) no second normal delivery, also after a fresh load
        check(!ProfileSwitchNotice.onJoin(true, captured::add) && captured.size() == 1,
                "(vi) a second manager join sends nothing");
        Player2ServerConfigHolder.load();
        check(!ProfileSwitchNotice.onJoin(true, captured::add) && captured.size() == 1,
                "(vi) a manager join after a fresh load sends nothing");

        // (vii) an admin copy cannot resurrect a delivered notice
        Player2ServerRuntimeConfig stale = Player2ServerConfigHolder.copyCurrent();
        stale.setProfileSwitchRetiredNoticePending(true);
        check(Player2ServerConfigHolder.setAndSaveChecked(stale), "(vii) the stale admin copy saves");
        check(!Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending()
                        && !readJson(serverConfigPath()).get("profileSwitchRetiredNoticePending").getAsBoolean(),
                "(vii) pending stays false");

        // a failed notice save keeps the flag cleared in memory (no repeat this session)
        switchFixture();
        Player2ServerConfigHolder.load();
        Player2ServerConfigHolder.failSavesForTest = true;
        try {
            check(ProfileSwitchNotice.onJoin(true, captured::add), "failed-save delivery still sends the notice");
            check(!Player2ServerConfigHolder.get().isProfileSwitchRetiredNoticePending(),
                    "a failed notice save keeps the flag cleared in memory");
            check(!ProfileSwitchNotice.onJoin(true, captured::add), "no repeat in the same session");
        } finally {
            Player2ServerConfigHolder.failSavesForTest = false;
        }
    }
}
