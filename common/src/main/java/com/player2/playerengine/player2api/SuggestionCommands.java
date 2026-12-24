package com.player2.playerengine.player2api;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.player2.playerengine.help.ArgNote;
import com.player2.playerengine.help.HelpEntry;
import com.player2.playerengine.help.HelpRegistry;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.player2api.routing.SuggestionPick;
import com.player2.playerengine.player2api.routing.SuggestionPreset;
import com.player2.playerengine.player2api.routing.SuggestionPresetFolder;
import com.player2.playerengine.player2api.routing.SurgeRouter;
import com.player2.playerengine.player2api.routing.SurgeSchedule;
import com.player2.playerengine.player2api.routing.SurgeScheduleFile;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;

/**
 * {@code /playerengine player2 suggestions status|list|preset}: operator view and setting of the suggested-model
 * presets. Permission level 2 (the {@code /playerengine} root requirement), logical server only, read-only except
 * {@code preset}, and never an HTTP call: a pick is pure, and the payer's Joules snapshot is read from the cache,
 * never refreshed. Every model id shown is labelled as a suggestion, because the app may use a different model.
 *
 * <p>Help entries are contributed by {@link #registerHelpEntries()} (keys and usage are plain literals for the
 * Layer-1 lint); output is keyed under {@code message.playerengine.suggestions.*}. Command output never reaches a
 * model surface.
 */
public final class SuggestionCommands {

    private static final String KEY = "message.playerengine.suggestions.";
    /** Text read from files is cut to these lengths before it reaches operator chat. */
    private static final int MAX_FILE_NAME_CHARS = 48;
    private static final int MAX_REASON_CHARS = 160;
    private static final DateTimeFormatter UTC_NOW = DateTimeFormatter.ofPattern("yyyy-MM-dd EEE HH:mm:ss", Locale.ROOT);

    private SuggestionCommands() {
    }

    /** Contributes a {@link HelpEntry} for every {@code player2 suggestions} leaf (OP-only, permission 2). */
    public static void registerHelpEntries() {
        HelpRegistry.register(new HelpEntry("playerengine", "player2 suggestions status",
                "player2 suggestions status [player]",
                "help.playerengine.player2-suggestions-status.short",
                "help.playerengine.player2-suggestions-status.long",
                List.of(new ArgNote("player", "help.playerengine.player2-suggestions-status.arg.player")),
                2, null, "suggestions"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 suggestions list",
                "player2 suggestions list",
                "help.playerengine.player2-suggestions-list.short",
                "help.playerengine.player2-suggestions-list.long",
                List.of(), 2, null, "suggestions"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 suggestions preset",
                "player2 suggestions preset <id>",
                "help.playerengine.player2-suggestions-preset.short",
                "help.playerengine.player2-suggestions-preset.long",
                List.of(new ArgNote("id", "help.playerengine.player2-suggestions-preset.arg.id")),
                2, null, "suggestions"));
    }

    /**
     * The {@code suggestions} subtree for {@code /playerengine player2}. {@code logicalServer} is the caller's
     * client-dispatcher guard (it sends its own failure message and returns false on a client).
     */
    public static LiteralArgumentBuilder<CommandSourceStack> node(Predicate<CommandSourceStack> logicalServer) {
        return Commands.literal("suggestions")
                .then(Commands.literal("status")
                        .executes(ctx -> logicalServer.test(ctx.getSource()) ? status(ctx.getSource(), null) : 0)
                        .then(Commands.argument("player", EntityArgument.player()).executes(ctx -> {
                            if (!logicalServer.test(ctx.getSource())) {
                                return 0;
                            }
                            ServerPlayer target;
                            try {
                                target = EntityArgument.getPlayer(ctx, "player");
                            } catch (CommandSyntaxException e) {
                                ctx.getSource().sendFailure(Component.translatable(KEY + "status.player_not_found"));
                                return 0;
                            }
                            return status(ctx.getSource(), target);
                        })))
                .then(Commands.literal("list")
                        .executes(ctx -> logicalServer.test(ctx.getSource()) ? list(ctx.getSource()) : 0))
                .then(Commands.literal("preset")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                        ModelSuggestionStore.presetIds(), builder))
                                .executes(ctx -> logicalServer.test(ctx.getSource())
                                        ? setPreset(ctx.getSource(), StringArgumentType.getString(ctx, "id")) : 0)));
    }

    // ---- status ----

    static int status(CommandSourceStack source, @Nullable ServerPlayer target) {
        return status(source, target, Clock.systemUTC());
    }

    /** One snapshot and one clock reading serve the whole report (the clock is a test seam). */
    static int status(CommandSourceStack source, @Nullable ServerPlayer target, Clock clock) {
        MinecraftServer server = source.getServer();
        ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.snapshot();
        Instant now = SurgeRouter.readClock(clock);
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();

        send(source, Component.translatable(KEY + "status.header"));
        if (snapshot.state() == ModelSuggestionStore.State.READY) {
            send(source, Component.translatable(KEY + "status.builtin_ready"));
        } else {
            send(source, Component.translatable(KEY + "status.builtin_unavailable").withStyle(ChatFormatting.YELLOW));
        }
        if (Player2ServerConfigHolder.freshLoadResult().loadFailed()) {
            send(source, Component.translatable(KEY + "settings_unreadable").withStyle(ChatFormatting.YELLOW));
        }
        send(source, Component.translatable(KEY + "status.list_identity",
                snapshot.presetIds().size(), snapshot.listIdentity()));
        send(source, Component.translatable(KEY + "status.skipped_files", snapshot.skippedFiles().size())
                .withStyle(snapshot.skippedFiles().isEmpty() ? ChatFormatting.WHITE : ChatFormatting.YELLOW));
        String serverDefault = cfg.getDefaultSuggestionPreset();
        send(source, Component.translatable(snapshot.isLoaded(serverDefault)
                ? KEY + "status.server_default_loaded" : KEY + "status.server_default_not_loaded", serverDefault));
        SuggestionPreset serverPreset = snapshot.preset(snapshot.isLoaded(serverDefault)
                ? serverDefault : ModelSuggestionStore.FALLBACK_PRESET_ID);
        if (serverPreset != null) {
            send(source, choiceCounts("status.server_default_choices", serverPreset));
        }
        send(source, Component.translatable(KEY + "status.knowledge_payer", knowledgePayer(server, cfg)));
        if (snapshot.state() == ModelSuggestionStore.State.READY) {
            surgeSection(source, snapshot, now);
        }

        if (target != null) {
            playerSection(source, server, target, snapshot, cfg, now);
        }
        return 1;
    }

    /** Where the surge schedule came from, the UTC time now, and each rule's window state at that one instant. */
    private static void surgeSection(CommandSourceStack source, ModelSuggestionStore.SuggestionSnapshot snapshot,
            @Nullable Instant now) {
        switch (snapshot.surgeFileStatus()) {
            case APPLIED -> send(source, Component.translatable(KEY + "status.surge_source_file",
                    SurgeScheduleFile.FILE_NAME));
            case REJECTED -> send(source, Component.translatable(KEY + "status.surge_source_invalid",
                    SurgeScheduleFile.FILE_NAME, bounded(snapshot.surgeFileProblem(), MAX_REASON_CHARS))
                    .withStyle(ChatFormatting.YELLOW));
            case ABSENT -> send(source, Component.translatable(KEY + "status.surge_source_built_in"));
        }
        OffsetDateTime utc = now == null ? null : now.atOffset(ZoneOffset.UTC);
        if (utc == null) {
            send(source, Component.translatable(KEY + "status.surge_clock_unreadable").withStyle(ChatFormatting.YELLOW));
        } else {
            send(source, Component.translatable(KEY + "status.surge_now", UTC_NOW.format(utc)));
        }
        for (SurgeSchedule.Rule rule : snapshot.schedule().rules()) {
            String state = utc == null ? "unknown" : rule.inWindow(utc) ? "in" : "out";
            send(source, Component.translatable(KEY + "status.surge_rule", rule.model(),
                    Component.translatable(KEY + "status.surge_window_" + state)));
        }
    }

    private static Component choiceCounts(String keySuffix, SuggestionPreset preset) {
        return Component.translatable(KEY + keySuffix, preset.id(), preset.rejectedChoices(), preset.uncheckedChoices());
    }

    /** Who pays mod-knowledge jobs right now: an online player, the stored-token user, or nobody. */
    private static Component knowledgePayer(@Nullable MinecraftServer server, Player2ServerRuntimeConfig cfg) {
        Player2PayerResolution.ApiBillingContext billing =
                Player2PayerResolution.resolveForServer(server, cfg.getHeartbeatClientId());
        if (billing.onlinePayer() != null) {
            return Component.translatable(KEY + "status.payer_player", billing.onlinePayer().getName());
        }
        if (billing.useStoredToken()) {
            return Component.translatable(KEY + "status.payer_token", billing.storedTokenUsername());
        }
        return Component.translatable(KEY + "status.payer_nobody");
    }

    private static void playerSection(CommandSourceStack source, @Nullable MinecraftServer server,
            ServerPlayer target, ModelSuggestionStore.SuggestionSnapshot snapshot, Player2ServerRuntimeConfig cfg,
            @Nullable Instant now) {
        Player2PayerResolution.ApiBillingContext billing = new Player2PayerResolution.ApiBillingContext(target, null);
        BudgetThresholds thresholds = BudgetThresholdsResolver.resolve(server, billing);
        // The cache is read, never refreshed: this command makes no HTTP call.
        JoulesCache.JoulesSnapshot joules = JoulesCache.get(billing.billingKey()).orElse(null);
        Path worldRoot = server != null ? server.getWorldPath(LevelResource.ROOT) : null;
        SuggestionContext ctx = SuggestionContext.from(worldRoot, billing, joules, thresholds);

        send(source, Component.translatable(KEY + "status.player_header", target.getName()));
        if (ctx.settingsUnreadable()) {
            send(source, Component.translatable(KEY + "status.player_settings_unreadable")
                    .withStyle(ChatFormatting.YELLOW));
        }
        // With routing off no preset applies, so the preset, choice and per-feature lines are left out.
        if (!ctx.modelRouting()) {
            send(source, Component.translatable(KEY + "status.player_routing_off"));
            surgeAndPatronLines(source, ctx);
            return;
        }
        boolean wantsServerDefault = SuggestionContext.SERVER_DEFAULT.equals(ctx.savedPresetId());
        send(source, Component.translatable(KEY + "status.player_requested", wantsServerDefault
                ? Component.translatable(KEY + "status.server_default_label") : Component.literal(ctx.savedPresetId())));

        SuggestionPick first = ModelSuggestionResolver.resolve(Player2Feature.CHAT_AND_PERSONALITY, ctx, snapshot, now);
        if (SuggestionPick.NONE.equals(first.presetId())) {
            send(source, Component.translatable(KEY + "status.player_no_preset").withStyle(ChatFormatting.YELLOW));
        } else {
            send(source, Component.translatable(KEY + "status.player_effective",
                    presetLabel(snapshot, first.presetId()), first.presetId(), originLabel(snapshot, first.presetId())));
            SuggestionPreset used = snapshot.preset(first.presetId());
            if (used != null) {
                send(source, choiceCounts("status.player_choices", used));
            }
            if (wantsServerDefault) {
                send(source, Component.translatable(KEY + "status.reason_server_default"));
            } else if (!first.presetId().equals(ctx.savedPresetId())) {
                send(source, Component.translatable(KEY + "status.reason_not_loaded", ctx.savedPresetId())
                        .withStyle(ChatFormatting.YELLOW));
            }
        }
        surgeAndPatronLines(source, ctx);

        send(source, Component.translatable(KEY + "status.features_header"));
        for (Player2Feature feature : Player2Feature.values()) {
            SuggestionPick pick = ModelSuggestionResolver.resolve(feature, ctx, snapshot, now);
            String suggested = pick.routing().suggestedModel();
            send(source, suggested == null
                    ? Component.translatable(KEY + "status.feature_none", feature.key())
                    : Component.translatable(KEY + "status.feature_suggested", feature.key(), suggested));
        }
    }

    private static void surgeAndPatronLines(CommandSourceStack source, SuggestionContext ctx) {
        send(source, Component.translatable(KEY + "status.player_surge", Component.translatable(
                ctx.surgeRouting() ? KEY + "status.on" : KEY + "status.off")));
        send(source, Component.translatable(ctx.confirmedPatron()
                ? KEY + "status.patron_confirmed" : KEY + "status.patron_not_confirmed"));
    }

    // ---- list ----

    static int list(CommandSourceStack source) {
        ModelSuggestionStore.SuggestionSnapshot snapshot = ModelSuggestionStore.snapshot();
        if (snapshot.state() != ModelSuggestionStore.State.READY) {
            send(source, Component.translatable(KEY + "status.builtin_unavailable").withStyle(ChatFormatting.YELLOW));
            return 1;
        }
        send(source, Component.translatable(KEY + "list.header",
                snapshot.menuEntries().size(), snapshot.listIdentity()));
        for (ModelSuggestionStore.PresetMenuEntry entry : snapshot.menuEntries()) {
            SuggestionPreset preset = snapshot.preset(entry.id());
            send(source, Component.translatable(KEY + "list.entry", entry.id(), presetLabel(snapshot, entry.id()),
                    originLabel(entry.origin()), preset == null ? 0 : preset.rejectedChoices(),
                    preset == null ? 0 : preset.uncheckedChoices()));
        }
        if (snapshot.skippedFiles().isEmpty()) {
            send(source, Component.translatable(KEY + "list.skipped_none"));
        } else {
            send(source, Component.translatable(KEY + "list.skipped_header", snapshot.skippedFiles().size())
                    .withStyle(ChatFormatting.YELLOW));
            for (SuggestionPresetFolder.SkippedFile skipped : snapshot.skippedFiles()) {
                send(source, Component.translatable(KEY + "list.skipped_entry",
                        bounded(skipped.fileName(), MAX_FILE_NAME_CHARS), bounded(skipped.reason(), MAX_REASON_CHARS)));
            }
        }
        return 1;
    }

    // ---- preset ----

    static int setPreset(CommandSourceStack source, String id) {
        if (!ModelSuggestionStore.snapshot().isLoaded(id)) {
            source.sendFailure(Component.translatable(KEY + "preset.not_loaded", id));
            return 0;
        }
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.copyCurrent();
        cfg.setDefaultSuggestionPreset(id);
        if (!Player2ServerConfigHolder.setAndSaveChecked(cfg)) {
            source.sendFailure(Component.translatable(KEY + "preset.save_failed", id));
            return 0;
        }
        send(source, Component.translatable(KEY + "preset.saved", id));
        return 1;
    }

    // ---- labels ----

    private static Component presetLabel(ModelSuggestionStore.SuggestionSnapshot snapshot, String id) {
        for (ModelSuggestionStore.PresetMenuEntry entry : snapshot.menuEntries()) {
            if (entry.id().equals(id)) {
                if (entry.name() != null) {
                    return Component.literal(entry.name());
                }
                if (ModelSuggestionStore.BUILTIN_PRESET_IDS.contains(id)) {
                    return Component.translatable(KEY + "preset." + id.replace('-', '_'));
                }
                return entry.nameKey() != null ? Component.translatable(entry.nameKey()) : Component.literal(id);
            }
        }
        return Component.literal(id);
    }

    private static Component originLabel(ModelSuggestionStore.SuggestionSnapshot snapshot, String id) {
        for (ModelSuggestionStore.PresetMenuEntry entry : snapshot.menuEntries()) {
            if (entry.id().equals(id)) {
                return originLabel(entry.origin());
            }
        }
        return Component.translatable(KEY + "origin.unknown");
    }

    private static Component originLabel(ModelSuggestionStore.PresetOrigin origin) {
        return Component.translatable(switch (origin) {
            case BUILT_IN -> KEY + "origin.built_in";
            case REPLACEMENT -> KEY + "origin.replacement";
            case NEW -> KEY + "origin.new";
        });
    }

    /** Text from a file or parser, for operator chat: control characters replaced, cut to {@code max} characters. */
    private static String bounded(@Nullable String text, int max) {
        if (text == null) {
            return "";
        }
        String clean = text.replaceAll("\\p{Cntrl}", "?");
        return clean.length() <= max ? clean : clean.substring(0, max) + "...";
    }

    private static void send(CommandSourceStack source, Component message) {
        source.sendSuccess(() -> message, false);
    }
}
