package com.player2.playerengine.player2api.routing;

import static com.player2.playerengine.player2api.routing.RoutingTestSupport.check;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.checkEquals;
import static com.player2.playerengine.player2api.routing.RoutingTestSupport.write;

import com.player2.playerengine.player2api.JoulesSnapshotFixtures;
import com.player2.playerengine.player2api.OfflineWorldFixtures;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Model routing switched off: with a real {@code user-settings.json}, no way of paying gets a suggested model for any
 * feature, the feature key stays, and switching routing back on returns the saved preset. A damaged file suggests
 * nothing either. Offline; isolated PlayerEngine root and world folder.
 */
public final class RoutingOffSelfTest {
    private static final String STATUS = "message.playerengine.suggestions.status.";
    private static final String OFF =
            "{\"suggestionPreset\": \"performance-b\", \"surgeRouting\": false, \"modelRouting\": false}";
    private static final String ON =
            "{\"suggestionPreset\": \"performance-b\", \"surgeRouting\": false, \"modelRouting\": true}";
    private static final UUID ALICE = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    private RoutingOffSelfTest() {
    }

    public static void main(String[] args) {
        java.io.PrintStream console = System.out;
        RoutingSelfTestSupport.bootstrap();
        System.setOut(console);
        for (Player2PayerMode mode : Player2PayerMode.values()) {
            RoutingSelfTestSupport.withIsolatedRoot(() -> inWorld(world -> everyWayOfPaying(world, mode)));
        }
        RoutingSelfTestSupport.withIsolatedRoot(() -> inWorld(RoutingOffSelfTest::switchValues));
        RoutingSelfTestSupport.withIsolatedRoot(() -> inWorld(RoutingOffSelfTest::savedSignInByName));
        RoutingSelfTestSupport.withIsolatedRoot(() -> inWorld(RoutingOffSelfTest::damagedFile));
        RoutingSelfTestSupport.withIsolatedRoot(() -> inWorld(RoutingOffSelfTest::statusCommand));
        System.out.println("RoutingOffSelfTest: all checks passed");
    }

    private interface WorldBody {
        void run(Path world) throws Exception;
    }

    private static void inWorld(WorldBody body) throws Exception {
        check(ModelSuggestionStore.reload().state() == ModelSuggestionStore.State.READY, "built-in presets loaded");
        Path world = RoutingTestSupport.tempDir("pe-routing-off-");
        try {
            body.run(world);
        } finally {
            RoutingTestSupport.deleteTree(world);
        }
    }

    /**
     * An online payer (the writer under PROMPTER_PAYS, the owner under OWNER_PAYS_ALL, the first online player for
     * ownerless jobs), a saved sign-in with the owner's UUID, and a saved sign-in known by name only.
     */
    private static void everyWayOfPaying(Path world, Player2PayerMode mode) {
        setPayerMode(mode);
        nameList(world, "alice", ALICE);
        ServerPlayer alice = OfflineWorldFixtures.player(null, ALICE, "Alice");
        Map<String, Player2PayerResolution.ApiBillingContext> payers = Map.of(
                "online player", new Player2PayerResolution.ApiBillingContext(alice, null),
                "saved sign-in with UUID", RoutingTestSupport.storedTokenBilling("Alice", ALICE),
                "saved sign-in by name", new Player2PayerResolution.ApiBillingContext(null, "Alice"));
        BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);

        payers.forEach((way, billing) -> {
            // A confirmed patron, so a pick with routing on would carry a second (non-patron) suggestion too.
            var patron = JoulesSnapshotFixtures.snapshot(1000, "Patron");
            write(settings(world, ALICE), OFF);
            for (Player2Feature feature : Player2Feature.values()) {
                String label = mode + ", " + way + ", " + feature.key();
                SuggestionContext ctx = SuggestionContext.from(world, billing, patron, thresholds);
                SuggestionPick pick = ModelSuggestionResolver.resolve(feature, ctx);
                requireNoSuggestion(pick, feature, label);
                ChatRequestRouting resend = pick.routing().forAccountSwitch();
                checkEquals(Map.of(Player2RoutingHeaders.RESOURCE, feature.key()), resend.headers(),
                        label + ": the 402 resend has no suggestion either");
            }
            write(settings(world, ALICE), ON);
            for (Player2Feature feature : Player2Feature.values()) {
                SuggestionPick pick = ModelSuggestionResolver.resolve(feature,
                        SuggestionContext.from(world, billing, patron, thresholds));
                check(!pick.isRoutingOff() && pick.routing().suggestedModel() != null
                                && pick.routing().headers().containsKey(Player2RoutingHeaders.SUGGESTED_MODEL),
                        mode + ", " + way + ", " + feature.key() + ": switched on again suggests a model");
            }
        });
        check(!SuggestionPick.UNAVAILABLE.equals(SuggestionPick.ROUTING_OFF), "off has its own label");

        // The saved preset was never touched: it applies again once routing is on.
        write(settings(world, ALICE), OFF);
        check(SuggestionContext.from(world, payers.get("online player"), null, thresholds).savedPresetId()
                .equals("performance-b"), "the preset is still read while routing is off");
        write(settings(world, ALICE), ON);
        SuggestionContext back = SuggestionContext.from(world, payers.get("online player"), null, thresholds);
        checkEquals("performance-b", ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS, back).presetId(),
                "the preset returns after switching on");
        check(!back.surgeRouting(), "the surge setting returns too");

        // Someone else's switch is never used for this payer.
        UUID other = UUID.randomUUID();
        write(settings(world, ALICE), OFF);
        SuggestionContext others = SuggestionContext.from(world,
                RoutingTestSupport.storedTokenBilling("Carol", other), null, thresholds);
        check(others.modelRouting(), "another player's switch does not apply");
    }

    /** Only the JSON boolean {@code false} switches routing off; a bad value in another key keeps the switch. */
    private static void switchValues(Path world) {
        BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);
        Player2PayerResolution.ApiBillingContext billing = RoutingTestSupport.storedTokenBilling("Alice", ALICE);
        check(SuggestionContext.from(world, billing, null, thresholds).modelRouting(), "no file means on");
        for (String on : List.of("{}", "{\"modelRouting\": true}", "{\"modelRouting\": \"false\"}",
                "{\"modelRouting\": 0}", "{\"modelRouting\": null}", "{\"suggestionPreset\": 5}")) {
            write(settings(world, ALICE), on);
            check(SuggestionContext.from(world, billing, null, thresholds).modelRouting(), "on for " + on);
        }
        write(settings(world, ALICE), "{\"suggestionPreset\": 5, \"surgeRouting\": \"x\", \"modelRouting\": false}");
        SuggestionContext ctx = SuggestionContext.from(world, billing, null, thresholds);
        check(!ctx.modelRouting() && !ctx.settingsUnreadable(), "bad values elsewhere keep the file and the switch");
    }

    private static void savedSignInByName(Path world) {
        BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);
        Player2PayerResolution.ApiBillingContext alice =
                new Player2PayerResolution.ApiBillingContext(null, "Alice");
        write(settings(world, ALICE), OFF);

        // No name list yet: this name never joined the world, so the server's default preset applies.
        requireServerDefault(SuggestionContext.from(world, alice, null, thresholds), "no name list");
        nameList(world, "alice", ALICE);
        SuggestionContext off = SuggestionContext.from(world, alice, null, thresholds);
        check(off.payerUuid() == null && SuggestionContext.SERVER_DEFAULT.equals(off.savedPresetId())
                        && off.surgeRouting() && !off.confirmedPatron() && !off.modelRouting(),
                "only the switch is taken from the looked-up player: " + off);
        requireNoSuggestion(ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE, off),
                Player2Feature.MOD_KNOWLEDGE, "saved sign-in by name");

        // Routing on: still the server default, not the looked-up player's preset.
        write(settings(world, ALICE), ON);
        requireServerDefault(SuggestionContext.from(world, alice, null, thresholds), "switched on");

        write(settings(world, ALICE), OFF);
        requireServerDefault(SuggestionContext.from(world,
                new Player2PayerResolution.ApiBillingContext(null, "Bob"), null, thresholds), "unknown name");

        write(settings(world, ALICE), "{ not json");
        requireNoSuggestion(ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE,
                        SuggestionContext.from(world, alice, null, thresholds)), Player2Feature.MOD_KNOWLEDGE,
                "saved sign-in by name, damaged file");

        // Nobody can be billed: the lookup is not tried.
        SuggestionContext nobody = SuggestionContext.from(world,
                new Player2PayerResolution.ApiBillingContext(null, null), null, thresholds, (root, uuid) -> {
                    throw new AssertionError("no payer, nothing to read");
                });
        check(nobody.modelRouting(), "no payer at all keeps the default");
    }

    private static void damagedFile(Path world) throws IOException {
        BudgetThresholds thresholds = RoutingTestSupport.thresholds(60);
        ServerPlayer alice = OfflineWorldFixtures.player(null, ALICE, "Alice");
        List<Player2PayerResolution.ApiBillingContext> payers = new ArrayList<>();
        payers.add(new Player2PayerResolution.ApiBillingContext(alice, null));
        payers.add(RoutingTestSupport.storedTokenBilling("Alice", ALICE));
        for (String damaged : List.of("{ not json", "[]", "\"text\"", "",
                "{\"suggestionPreset\": \"performance-b\"")) {
            Path file = write(settings(world, ALICE), damaged);
            byte[] before = Files.readAllBytes(file);
            for (Player2PayerResolution.ApiBillingContext billing : payers) {
                SuggestionContext ctx = SuggestionContext.from(world, billing, null, thresholds);
                check(ctx.settingsUnreadable(), "flagged unreadable: " + damaged);
                for (Player2Feature feature : Player2Feature.values()) {
                    requireNoSuggestion(ModelSuggestionResolver.resolve(feature, ctx), feature, "damaged " + damaged);
                }
            }
            check(Arrays.equals(before, Files.readAllBytes(file)), "reading never rewrites the file: " + damaged);
        }
        Files.delete(settings(world, ALICE));
        Files.createDirectories(settings(world, ALICE));
        requireNoSuggestion(ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS,
                        SuggestionContext.from(world, payers.get(0), null, thresholds)), Player2Feature.DOING_TASKS,
                "a directory in place of the file");
    }

    /** {@code suggestions status <player>}: the off line replaces the preset, choice and per-feature lines. */
    private static void statusCommand(Path world) {
        List<ServerPlayer> online = new ArrayList<>();
        MinecraftServer server = OfflineWorldFixtures.server(world, online);
        ServerPlayer alice = OfflineWorldFixtures.player(server, ALICE, "Alice");
        online.add(alice);

        write(settings(world, ALICE), OFF);
        List<String> off = keys(OfflineWorldFixtures.suggestionStatus(server, alice));
        check(off.contains(STATUS + "player_header") && off.contains(STATUS + "player_routing_off"),
                "the off line is printed: " + off);
        check(!off.contains(STATUS + "player_settings_unreadable"), "a readable file is not called damaged: " + off);
        for (String replaced : List.of("player_requested", "player_effective", "player_choices",
                "player_no_preset", "reason_server_default", "features_header", "feature_suggested", "feature_none")) {
            check(!off.contains(STATUS + replaced), "off leaves out " + replaced + ": " + off);
        }

        write(settings(world, ALICE), ON);
        List<String> on = keys(OfflineWorldFixtures.suggestionStatus(server, alice));
        check(!on.contains(STATUS + "player_routing_off") && on.contains(STATUS + "player_effective")
                        && on.contains(STATUS + "feature_suggested"), "on prints the preset lines again: " + on);

        write(settings(world, ALICE), "{ not json");
        List<String> damaged = keys(OfflineWorldFixtures.suggestionStatus(server, alice));
        check(damaged.contains(STATUS + "player_settings_unreadable")
                        && damaged.contains(STATUS + "player_routing_off")
                        && !damaged.contains(STATUS + "feature_suggested"),
                "a damaged file says so and suggests nothing: " + damaged);
    }

    private static List<String> keys(List<TranslatableContents> lines) {
        return lines.stream().map(TranslatableContents::getKey).toList();
    }

    private static void requireNoSuggestion(SuggestionPick pick, Player2Feature feature, String label) {
        check(pick.isRoutingOff() && SuggestionPick.NONE.equals(pick.presetId()), label + ": routing off pick " + pick);
        check(pick.routing().suggestedModel() == null && pick.routing().nonPatronSuggestion() == null,
                label + ": no suggested model");
        checkEquals(Map.of(Player2RoutingHeaders.RESOURCE, feature.key()), pick.routing().headers(),
                label + ": player2-resource is the only routing header");
    }

    private static void requireServerDefault(SuggestionContext ctx, String label) {
        SuggestionPick pick = ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE, ctx);
        checkEquals(ModelSuggestionResolver.serverDefaultPresetId(), pick.presetId(), label + ": server default");
        check(pick.routing().suggestedModel() != null, label + ": a model is suggested");
    }

    private static void setPayerMode(Player2PayerMode mode) {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.copyCurrent();
        cfg.setPayerMode(mode);
        check(Player2ServerConfigHolder.setAndSaveChecked(cfg), "fixture: payer mode saved");
    }

    private static Path settings(Path world, UUID owner) {
        return Player2NpcPersistencePaths.userSettingsFile(world, owner);
    }

    private static void nameList(Path world, String lowerName, UUID uuid) {
        try {
            Path file = Player2NpcPersistencePaths.serverUsernameUuidCacheFile(world);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{\"byLowerName\": {\"" + lowerName + "\": \"" + uuid + "\"}}");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
