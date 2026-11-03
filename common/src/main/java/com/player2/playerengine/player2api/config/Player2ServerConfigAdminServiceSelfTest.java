package com.player2.playerengine.player2api.config;

import com.google.gson.Gson;
import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.util.helpers.ConfigHelper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;

/** Executable contract checks for the Player2 server config admin and round-trip paths. */
public final class Player2ServerConfigAdminServiceSelfTest {
    private Player2ServerConfigAdminServiceSelfTest() {
    }

    public static void run() {
        defaultAndAccessorContract();
        retiredRetrievalControlsContract();
        snapshotAndApplyContract();
        retiredProfileSettingsContract();
        defaultSuggestionPresetContract();
        genericCopyAndJsonRoundTrip();
        withIsolatedPlayerEngineRoot(Player2ServerConfigAdminServiceSelfTest::productionHolderAdminRoundTrip);
    }

    public static void main(String[] args) {
        run();
        System.out.println("Player2ServerConfigAdminServiceSelfTest: all checks passed");
    }

    private static void defaultAndAccessorContract() {
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        check(config.isCompanionSpawnAtLastDisconnectLocation(), "setting defaults to true");
        check(config.isLocalizedCommandAliasesEnabled(), "localized aliases default to true");
        check(config.isRagFallbackToFullList(), "full catalogue fallback defaults to enabled");
        check(!config.isFreeBuilding(), "free building defaults to false");
        check(!config.isIgnoreBuildReach(), "ignore build reach defaults to false");

        config.setCompanionSpawnAtLastDisconnectLocation(false);
        check(!config.isCompanionSpawnAtLastDisconnectLocation(), "setter disables the setting");
        config.setCompanionSpawnAtLastDisconnectLocation(true);
        check(config.isCompanionSpawnAtLastDisconnectLocation(), "setter restores the setting");
    }

    private static void retiredRetrievalControlsContract() {
        Gson gson = new Gson();
        for (boolean legacyValue : new boolean[]{false, true}) {
            Player2ServerRuntimeConfig config = gson.fromJson(
                    "{\"ragFallbackToFullList\":" + legacyValue
                            + ",\"deepCheckWeakBelowScore\":1.0,\"deepCheckWeakGapRatio\":1.0}",
                    Player2ServerRuntimeConfig.class);
            check(config.isRagFallbackToFullList(), "legacy saved setting cannot disable full fallback");
            config.setRagFallbackToFullList(legacyValue);
            check(config.isRagFallbackToFullList(), "legacy setter cannot disable full fallback");
            check(!gson.toJson(config).contains("ragFallbackToFullList"), "retired toggle is not persisted again");
            Player2ServerRuntimeConfig copied = ConfigHelper.copyConfig(config, Player2ServerRuntimeConfig.class);
            check(copied.isRagFallbackToFullList(), "generic copy preserves mandatory full fallback");
            for (String key : new String[]{"ragFallbackToFullList", "deepCheckWeakBelowScore", "deepCheckWeakGapRatio"}) {
                check(!Player2ServerConfigAdminService.snapshotOf(config).containsKey(key),
                        "retired retrieval control is absent from admin snapshot: " + key);
                check(Player2ServerConfigAdminService.apply(config, key, Boolean.toString(legacyValue))
                                == Player2ServerConfigAdminService.UpdateResult.UNSUPPORTED_SETTING,
                        "retired retrieval control remains unsupported: " + key);
            }
        }
    }

    private static void snapshotAndApplyContract() {
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        Map<String, String> snapshot = Player2ServerConfigAdminService.snapshotOf(config);
        check("true".equals(snapshot.get("companionSpawnAtLastDisconnectLocation")),
                "snapshot exposes the default setting");
        check("true".equals(snapshot.get("localizedCommandAliasesEnabled")),
                "snapshot exposes the localized-alias kill switch");
        check("false".equals(snapshot.get("freeBuilding")),
                "snapshot exposes the safe free-building default");
        check("false".equals(snapshot.get("ignoreBuildReach")),
                "snapshot exposes the safe reach default");
        try {
            snapshot.put("companionSpawnAtLastDisconnectLocation", "false");
            throw new AssertionError("snapshot must be immutable");
        } catch (UnsupportedOperationException expected) {
            // Expected: admin snapshots are read-only wire views.
        }

        check(Player2ServerConfigAdminService.apply(
                        config, "companionSpawnAtLastDisconnectLocation", "false")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "valid false value is accepted");
        check(!config.isCompanionSpawnAtLastDisconnectLocation(), "valid false value is applied");
        check(Player2ServerConfigAdminService.apply(
                        config, "companionSpawnAtLastDisconnectLocation", " true ")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "trimmed true value is accepted");
        check(config.isCompanionSpawnAtLastDisconnectLocation(), "valid true value is applied");
        check(Player2ServerConfigAdminService.apply(
                        config, "companionSpawnAtLastDisconnectLocation", "maybe")
                        == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                "invalid boolean is rejected");
        check(Player2ServerConfigAdminService.apply(
                        config, "companionSpawnAtLastDisconnectLocation", null)
                        == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                "null boolean is rejected");
        check(config.isCompanionSpawnAtLastDisconnectLocation(), "invalid value does not mutate config");
        check(Player2ServerConfigAdminService.apply(
                        config, "localizedCommandAliasesEnabled", "false")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "localized-alias kill switch is operator-editable");
        check(!config.isLocalizedCommandAliasesEnabled(),
                "localized-alias kill switch update is applied");
        check(Player2ServerConfigAdminService.apply(config, "freeBuilding", "true")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "free building is operator-editable");
        check(config.isFreeBuilding(), "free building update is applied");
        check(Player2ServerConfigAdminService.apply(config, "ignoreBuildReach", "true")
                        == Player2ServerConfigAdminService.UpdateResult.OK,
                "ignore build reach is operator-editable");
        check(config.isIgnoreBuildReach(), "ignore build reach update is applied");
        check(Player2ServerConfigAdminService.apply(config, "unknownSetting", "true")
                        == Player2ServerConfigAdminService.UpdateResult.UNSUPPORTED_SETTING,
                "unknown setting is rejected");
    }

    /** The retired profile-routing fields are not settings any more: absent from the snapshot, never applicable. */
    private static void retiredProfileSettingsContract() {
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        for (String key : new String[]{"fallbackProfile", "budgetFallbackBehavior", "fallback_profile",
                "fallback_behavior", "profileSwitchRetiredNoticePending"}) {
            check(!Player2ServerConfigAdminService.snapshotOf(config).containsKey(key),
                    "retired profile setting is absent from the admin snapshot: " + key);
            check(Player2ServerConfigAdminService.apply(config, key, "SWITCH_PROFILE")
                            == Player2ServerConfigAdminService.UpdateResult.UNSUPPORTED_SETTING,
                    "retired profile setting remains unsupported: " + key);
        }
    }

    /** The server default suggestion preset: factory value, valid id, malformed id, reserved id, removed id. */
    private static void defaultSuggestionPresetContract() {
        String key = Player2ServerRuntimeConfig.KEY_DEFAULT_SUGGESTION_PRESET;
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        check(config.getDefaultSuggestionPreset().equals(
                        Player2ServerConfigAdminService.snapshotOf(config).get(key)),
                "snapshot exposes the factory server default preset");
        java.util.function.Predicate<String> previousCheck = Player2ServerConfigAdminService.loadedPresetCheckForTest;
        try {
            Player2ServerConfigAdminService.loadedPresetCheckForTest = id -> id.equals("balance-a") || id.equals("cheap");
            check(Player2ServerConfigAdminService.apply(config, key, " cheap ")
                            == Player2ServerConfigAdminService.UpdateResult.OK,
                    "a loaded preset id (trimmed) is accepted");
            check("cheap".equals(config.getDefaultSuggestionPreset()), "the accepted preset id is applied");

            for (String bad : new String[]{null, "", "  ", "Has Space", "UPPER", "9lives", "a/b", "../x",
                    "x".repeat(64), "server_default"}) {
                check(Player2ServerConfigAdminService.apply(config, key, bad)
                                == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                        "a malformed or reserved preset id is invalid: " + bad);
            }
            check("cheap".equals(config.getDefaultSuggestionPreset()), "invalid ids do not change the setting");

            check(Player2ServerConfigAdminService.apply(config, key, "removed-since")
                            == Player2ServerConfigAdminService.UpdateResult.LIST_CHANGED,
                    "a well-formed id that is no longer loaded reports a changed list");
            check("cheap".equals(config.getDefaultSuggestionPreset()), "a changed list writes nothing");
        } finally {
            Player2ServerConfigAdminService.loadedPresetCheckForTest = previousCheck;
        }
    }

    private static void genericCopyAndJsonRoundTrip() {
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        config.setCompanionSpawnAtLastDisconnectLocation(false);
        config.setFreeBuilding(true);
        config.setIgnoreBuildReach(true);

        Player2ServerRuntimeConfig copied = ConfigHelper.copyConfig(config, Player2ServerRuntimeConfig.class);
        check(copied != null && !copied.isCompanionSpawnAtLastDisconnectLocation(),
                "generic config copy preserves the setting");
        check(copied.isFreeBuilding() && copied.isIgnoreBuildReach(),
                "generic config copy preserves building settings");

        Gson gson = new Gson();
        String json = gson.toJson(config);
        Player2ServerRuntimeConfig decoded = gson.fromJson(json, Player2ServerRuntimeConfig.class);
        check(decoded != null && !decoded.isCompanionSpawnAtLastDisconnectLocation(),
                "Gson round-trip preserves the setting");
        check(decoded.isFreeBuilding() && decoded.isIgnoreBuildReach(),
                "Gson round-trip preserves building settings");
    }

    /** Exercises the real holder file path and admin save/publish path without touching user state. */
    private static void productionHolderAdminRoundTrip() {
        Path configPath = PlayerEnginePaths.userFile("server_player2.json");
        Path configRoot = configPath.getParent();
        boolean configRootExisted = Files.exists(configRoot);
        boolean configExisted = Files.exists(configPath);
        byte[] previousDisk = readBytes(configPath, "read the existing server config");
        Player2ServerRuntimeConfig previousLive = Player2ServerConfigHolder.copyCurrent();

        try {
            check(previousLive != null, "holder copyCurrent returns the live baseline");
            Player2ServerRuntimeConfig seed = ConfigHelper.copyConfig(
                    previousLive, Player2ServerRuntimeConfig.class);
            check(seed != null, "temporary config seed is an independent copy");
            seed.setFreeBuilding(false);
            seed.setIgnoreBuildReach(false);
            writeBytes(configPath, new Gson().toJson(seed).getBytes(StandardCharsets.UTF_8));

            Player2ServerConfigHolder.load();
            Player2ServerRuntimeConfig loaded = Player2ServerConfigHolder.get();
            check(!loaded.isFreeBuilding() && !loaded.isIgnoreBuildReach(),
                    "holder load reads both safe building defaults from disk");

            Player2ServerRuntimeConfig frozenCopy = Player2ServerConfigHolder.copyCurrent();
            check(frozenCopy != loaded && !frozenCopy.isFreeBuilding() && !frozenCopy.isIgnoreBuildReach(),
                    "copyCurrent freezes an independent operation snapshot");

            byte[] beforeUnauthorized = readBytes(configPath, "read the unauthorized baseline");
            check(Player2ServerConfigAdminService.update(null, "freeBuilding", "true")
                            == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                    "missing server authorization rejects the admin update");
            check(!Player2ServerConfigHolder.get().isFreeBuilding()
                            && Arrays.equals(beforeUnauthorized, readBytes(configPath, "read unchanged config")),
                    "unauthorized update leaves holder and disk unchanged");

            Player2ServerConfigAdminService.SnapshotResult frozenResult =
                    Player2ServerConfigAdminService.snapshotResult();
            check(!frozenResult.loadFailed(), "the operation snapshot loaded from the fixture");
            Map<String, String> frozenOperation = frozenResult.values();
            check(Player2ServerConfigAdminService.updateForSelfTest("freeBuilding", "true")
                            == Player2ServerConfigAdminService.UpdateResult.OK,
                    "authorized free-building update uses the production admin save/publish route");
            Player2ServerConfigAdminService.SnapshotResult afterFreeBuildingResult =
                    Player2ServerConfigAdminService.snapshotResult();
            check(!afterFreeBuildingResult.loadFailed(), "the published snapshot reloads successfully");
            Map<String, String> afterFreeBuilding = afterFreeBuildingResult.values();
            check("true".equals(afterFreeBuilding.get("freeBuilding"))
                            && "false".equals(afterFreeBuilding.get("ignoreBuildReach")),
                    "published snapshot exposes only the authorized free-building change");
            check("false".equals(afterFreeBuilding.get("ignoreBuildReach")),
                    "the other operation policy remains frozen until its own update");
            Map<String, String> frozenCopyValues = frozenCopySnapshot(frozenCopy);
            check("false".equals(frozenOperation.get("freeBuilding"))
                            && "false".equals(frozenOperation.get("ignoreBuildReach"))
                            && "false".equals(frozenCopyValues.get("freeBuilding"))
                            && "false".equals(frozenCopyValues.get("ignoreBuildReach")),
                    "an earlier operation snapshot does not change after publish");

            check(Player2ServerConfigAdminService.updateForSelfTest("ignoreBuildReach", "true")
                            == Player2ServerConfigAdminService.UpdateResult.OK,
                    "authorized reach update uses the production admin save/publish route");
            Player2ServerConfigHolder.load();
            Player2ServerRuntimeConfig persisted = Player2ServerConfigHolder.copyCurrent();
            check(persisted.isFreeBuilding() && persisted.isIgnoreBuildReach(),
                    "holder reload preserves both published booleans");
            Player2ServerConfigAdminService.SnapshotResult frozenPublishedResult =
                    Player2ServerConfigAdminService.snapshotResult();
            check(!frozenPublishedResult.loadFailed(), "the final operation snapshot reloads successfully");
            Map<String, String> frozenPublished = frozenPublishedResult.values();
            check("true".equals(frozenPublished.get("freeBuilding"))
                            && "true".equals(frozenPublished.get("ignoreBuildReach")),
                    "a fresh operation snapshot sees both persisted policies");
            check("true".equals(afterFreeBuilding.get("freeBuilding"))
                            && "false".equals(afterFreeBuilding.get("ignoreBuildReach")),
                    "the earlier free-building operation snapshot stays frozen after the second publish");

            check(Player2ServerConfigHolder.saveChecked(),
                    "holder saveChecked completes the production round-trip");
            Player2ServerConfigHolder.load();
            check(Player2ServerConfigHolder.copyCurrent().isFreeBuilding()
                            && Player2ServerConfigHolder.copyCurrent().isIgnoreBuildReach(),
                    "load/save/copyCurrent round-trip retains both booleans");
        } finally {
            try {
                check(previousLive != null
                                && Player2ServerConfigHolder.setAndSaveChecked(previousLive),
                        "holder state restores through the production setter");
            } finally {
                restoreDisk(configPath, configRoot, configRootExisted, configExisted, previousDisk);
            }
        }
    }

    private static void withIsolatedPlayerEngineRoot(Runnable action) {
        Path fixtureBase;
        try {
            fixtureBase = Files.createTempDirectory("playerengine-config-selftest-");
        } catch (IOException error) {
            throw new AssertionError("failed to create the isolated server-config fixture", error);
        }
        String enabledProperty = "playerengine.selftest.paths";
        String rootProperty = "playerengine.selftest.root";
        String previousEnabled = System.getProperty(enabledProperty);
        String previousRoot = System.getProperty(rootProperty);
        System.setProperty(enabledProperty, "true");
        System.setProperty(rootProperty, fixtureBase.resolve("playerengine").toString());
        try {
            action.run();
        } finally {
            restoreProperty(rootProperty, previousRoot);
            restoreProperty(enabledProperty, previousEnabled);
            deleteTree(fixtureBase);
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException error) {
            throw new AssertionError("failed to remove the isolated server-config fixture", error);
        }
    }

    private static Map<String, String> frozenCopySnapshot(Player2ServerRuntimeConfig config) {
        return Player2ServerConfigAdminService.snapshotOf(config);
    }

    private static byte[] readBytes(Path path, String action) {
        try {
            return Files.exists(path) ? Files.readAllBytes(path) : null;
        } catch (IOException error) {
            throw new AssertionError("failed to " + action, error);
        }
    }

    private static void writeBytes(Path path, byte[] bytes) {
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, bytes);
        } catch (IOException error) {
            throw new AssertionError("failed to write the temporary server config", error);
        }
    }

    private static void restoreDisk(
            Path path,
            Path root,
            boolean rootExisted,
            boolean existed,
            byte[] previous) {
        try {
            if (existed) {
                Files.createDirectories(path.getParent());
                Files.write(path, previous);
            } else {
                Files.deleteIfExists(path);
                if (!rootExisted) {
                    Files.deleteIfExists(root);
                }
            }
        } catch (IOException error) {
            throw new AssertionError("failed to restore the server config fixture", error);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Player2 server config self-test failed: " + message);
        }
    }
}
