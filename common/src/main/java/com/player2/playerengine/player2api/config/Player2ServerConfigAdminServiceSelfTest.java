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
        peerTalkRestraintSettingsContract();
        defaultSuggestionPresetContract();
        chunkLoadingSettingsContract();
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
        check(!config.isPeerTalkRestraintHardGateEnabled(), "peer-talk gate defaults to off");
        check(config.getPeerTalkRestraintGateThreshold() == 4, "peer-talk gate threshold defaults to 4");
        check(config.getPeerTalkRestraintCooldownSeconds() == 8.0, "peer-talk cooldown defaults to 8 seconds");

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

    /** The three peer-talk restraint settings: defaults, wire format, bounds, clamped reads, persistence shape. */
    private static void peerTalkRestraintSettingsContract() {
        String gate = "peerTalkRestraintHardGateEnabled";
        String threshold = "peerTalkRestraintGateThreshold";
        String cooldown = "peerTalkRestraintCooldownSeconds";
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        Map<String, String> snapshot = Player2ServerConfigAdminService.snapshotOf(config);
        check("false".equals(snapshot.get(gate)), "snapshot exposes the gate default");
        check("4".equals(snapshot.get(threshold)), "snapshot exposes the threshold default");
        check("8".equals(snapshot.get(cooldown)), "snapshot exposes the cooldown default in whole seconds");

        check(Player2ServerConfigAdminService.apply(config, gate, "true")
                        == Player2ServerConfigAdminService.UpdateResult.OK && config.isPeerTalkRestraintHardGateEnabled(),
                "gate switch is applied");
        check(Player2ServerConfigAdminService.apply(config, threshold, "2")
                        == Player2ServerConfigAdminService.UpdateResult.OK
                        && config.getPeerTalkRestraintGateThreshold() == 2,
                "threshold lower bound is accepted");
        check(Player2ServerConfigAdminService.apply(config, threshold, "20")
                        == Player2ServerConfigAdminService.UpdateResult.OK
                        && config.getPeerTalkRestraintGateThreshold() == 20,
                "threshold upper bound is accepted");
        check(Player2ServerConfigAdminService.apply(config, cooldown, "1")
                        == Player2ServerConfigAdminService.UpdateResult.OK
                        && config.getPeerTalkRestraintCooldownSeconds() == 1.0,
                "cooldown lower bound is accepted");
        check(Player2ServerConfigAdminService.apply(config, cooldown, "60")
                        == Player2ServerConfigAdminService.UpdateResult.OK
                        && config.getPeerTalkRestraintCooldownSeconds() == 60.0,
                "cooldown upper bound is accepted");

        for (String bad : new String[]{"1", "21", "0", "61", "x", null}) {
            check(Player2ServerConfigAdminService.apply(config, threshold, bad)
                            == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                    "threshold rejects: " + bad);
        }
        check(config.getPeerTalkRestraintGateThreshold() == 20, "rejected threshold values do not mutate config");
        for (String bad : new String[]{"0", "61", "x", null, "-1", "1.5"}) {
            check(Player2ServerConfigAdminService.apply(config, cooldown, bad)
                            == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                    "cooldown rejects: " + bad);
        }
        check(config.getPeerTalkRestraintCooldownSeconds() == 60.0, "rejected cooldown values do not mutate config");
        check(Player2ServerConfigAdminService.apply(config, gate, "maybe")
                        == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE
                        && config.isPeerTalkRestraintHardGateEnabled(),
                "invalid gate switch is rejected without mutation");

        Player2ServerRuntimeConfig raw = new Player2ServerRuntimeConfig();
        raw.setPeerTalkRestraintGateThreshold(1);
        check(raw.getPeerTalkRestraintGateThresholdClamped() == 2, "raw threshold 1 clamps to 2");
        raw.setPeerTalkRestraintGateThreshold(99);
        check(raw.getPeerTalkRestraintGateThresholdClamped() == 20, "raw threshold 99 clamps to 20");
        raw.setPeerTalkRestraintCooldownSeconds(0.2);
        check(raw.getPeerTalkRestraintCooldownSecondsClamped() == 1.0, "raw cooldown 0.2 clamps to 1.0");
        raw.setPeerTalkRestraintCooldownSeconds(500.0);
        check(raw.getPeerTalkRestraintCooldownSecondsClamped() == 60.0, "raw cooldown 500 clamps to 60.0");
        raw.setPeerTalkRestraintCooldownSeconds(Double.NaN);
        check(raw.getPeerTalkRestraintCooldownSecondsClamped() == 8.0, "NaN cooldown falls back to 8.0");
        raw.setPeerTalkRestraintCooldownSeconds(Double.POSITIVE_INFINITY);
        check(raw.getPeerTalkRestraintCooldownSecondsClamped() == 8.0, "infinite cooldown falls back to 8.0");
        raw.setPeerTalkRestraintCooldownSeconds(2.6);
        check("3".equals(Player2ServerConfigAdminService.snapshotOf(raw).get(cooldown)),
                "a fractional cooldown is shown rounded to whole seconds");
        check(raw.getPeerTalkRestraintCooldownSecondsClamped() == 2.6, "a fractional cooldown stays valid");

        raw.setPeerTalkRestraintGateThreshold(99);
        raw.setPeerTalkRestraintCooldownSeconds(0.2);
        Player2ServerConfigHolder.validateAndFix(raw);
        check(raw.getPeerTalkRestraintGateThreshold() == 20 && raw.getPeerTalkRestraintCooldownSeconds() == 1.0,
                "validateAndFix writes the clamped values back");

        raw.setPeerTalkRestraintHardGateEnabled(true);
        raw.setPeerTalkRestraintGateThreshold(6);
        raw.setPeerTalkRestraintCooldownSeconds(12.5);
        Player2ServerRuntimeConfig copied = ConfigHelper.copyConfig(raw, Player2ServerRuntimeConfig.class);
        check(copied != null && copied.isPeerTalkRestraintHardGateEnabled()
                        && copied.getPeerTalkRestraintGateThreshold() == 6
                        && copied.getPeerTalkRestraintCooldownSeconds() == 12.5,
                "generic copy keeps the three peer-talk settings");
        Gson gson = new Gson();
        Player2ServerRuntimeConfig decoded = gson.fromJson(gson.toJson(raw), Player2ServerRuntimeConfig.class);
        check(decoded != null && decoded.isPeerTalkRestraintHardGateEnabled()
                        && decoded.getPeerTalkRestraintGateThreshold() == 6
                        && decoded.getPeerTalkRestraintCooldownSeconds() == 12.5,
                "Gson round-trip keeps the three peer-talk settings");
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

    /** The three server chunk-loading keys: defaults, bounds, snapshot, old files. */
    private static void chunkLoadingSettingsContract() {
        String overrides = "serverOverridesChunkLoading";
        String enabled = "serverChunkLoadingEnabled";
        String range = "serverChunkLoadingMaxRange";
        Player2ServerRuntimeConfig config = new Player2ServerRuntimeConfig();
        Map<String, String> snapshot = Player2ServerConfigAdminService.snapshotOf(config);
        check("true".equals(snapshot.get(overrides)), "server override of chunk loading defaults to on");
        check("false".equals(snapshot.get(enabled)), "server chunk loading defaults to off");
        check("12".equals(snapshot.get(range)), "server chunk-loading limit defaults to 12");

        check(Player2ServerConfigAdminService.apply(config, overrides, "false")
                        == Player2ServerConfigAdminService.UpdateResult.OK && !config.isServerOverridesChunkLoading(),
                "chunk-loading override is applied");
        check(Player2ServerConfigAdminService.apply(config, enabled, "true")
                        == Player2ServerConfigAdminService.UpdateResult.OK && config.isServerChunkLoadingEnabled(),
                "chunk-loading switch is applied");
        for (int bound : new int[]{5, 32}) {
            check(Player2ServerConfigAdminService.apply(config, range, Integer.toString(bound))
                            == Player2ServerConfigAdminService.UpdateResult.OK
                            && config.getServerChunkLoadingMaxRange() == bound,
                    "chunk-loading limit accepts: " + bound);
        }
        for (String bad : new String[]{"4", "33", "-5", "x", "", null}) {
            check(Player2ServerConfigAdminService.apply(config, range, bad)
                            == Player2ServerConfigAdminService.UpdateResult.INVALID_VALUE,
                    "chunk-loading limit rejects: " + bad);
        }
        check(config.getServerChunkLoadingMaxRange() == 32, "rejected limits do not mutate config");

        config.setServerChunkLoadingMaxRange(4);
        Player2ServerConfigHolder.validateAndFix(config);
        check(config.getServerChunkLoadingMaxRange() == 5, "a low limit from a file is clamped");
        config.setServerChunkLoadingMaxRange(33);
        Player2ServerConfigHolder.validateAndFix(config);
        check(config.getServerChunkLoadingMaxRange() == 32, "a high limit from a file is clamped");

        Gson gson = new Gson();
        Player2ServerRuntimeConfig decoded = gson.fromJson(gson.toJson(config), Player2ServerRuntimeConfig.class);
        check(!decoded.isServerOverridesChunkLoading() && decoded.isServerChunkLoadingEnabled()
                        && decoded.getServerChunkLoadingMaxRange() == 32,
                "Gson round-trip keeps the three chunk-loading settings");
        Player2ServerRuntimeConfig old = gson.fromJson("{}", Player2ServerRuntimeConfig.class);
        check(old.isServerOverridesChunkLoading() && !old.isServerChunkLoadingEnabled()
                        && old.getServerChunkLoadingMaxRange() == 12,
                "a file without the chunk-loading keys gets the defaults");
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

            check(Player2ServerConfigAdminService.updateForSelfTest("peerTalkRestraintGateThreshold", "6")
                            == Player2ServerConfigAdminService.UpdateResult.OK,
                    "peer-talk threshold update uses the production admin save/publish route");
            check(Player2ServerConfigAdminService.updateForSelfTest("peerTalkRestraintHardGateEnabled", "true")
                            == Player2ServerConfigAdminService.UpdateResult.OK,
                    "peer-talk gate update uses the production admin save/publish route");
            Player2ServerConfigHolder.load();
            check(Player2ServerConfigHolder.get().getPeerTalkRestraintGateThreshold() == 6
                            && Player2ServerConfigHolder.get().isPeerTalkRestraintHardGateEnabled(),
                    "holder load reads the peer-talk settings from disk");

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
