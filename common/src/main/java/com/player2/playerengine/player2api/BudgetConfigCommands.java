package com.player2.playerengine.player2api;

import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.PlayerBudgetConfig;
import com.player2.playerengine.player2api.config.ProfileSwitchNotice;
import com.player2.playerengine.player2api.decision.CommandDecisionService;
import com.player2.playerengine.player2api.decision.DecisionGate;
import com.player2.playerengine.player2api.decision.DecisionSpendLedger;
import com.player2.playerengine.help.ArgNote;
import com.player2.playerengine.help.HelpEntry;
import com.player2.playerengine.help.HelpRegistry;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;
import java.util.Locale;

/**
 * Read/write budget threshold fields for {@code /playerengine player2 budget …}.
 * Integrated singleplayer uses {@code server_player2.json}; dedicated PROMPTER_PAYS uses per-player files.
 */
public final class BudgetConfigCommands {

    private static final String SERVER_FILE = "server_player2.json";
    private static final String PLAYER_FILE = "player-budget.json";

    private BudgetConfigCommands() {}

    /**
     * Contributes a {@link HelpEntry} for every {@code /playerengine player2 budget …} leaf
     * (all OP-only, permission 2). Called from {@code DefaultCommands.register} where the budget
     * brigadier subtree is actually wired. Idempotent put-by-path. Keys and usage are plain String
     * literals for the Layer-1 lint; only human prose lives behind {@code help.playerengine.*} keys
     * (config tokens and values stay English).
     */
    public static void registerHelpEntries() {
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget soft", "player2 budget soft <value>",
                "help.playerengine.player2-budget-soft.short", null,
                List.of(new ArgNote("value", "help.playerengine.player2-budget-soft.arg.value")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget hard", "player2 budget hard <value>",
                "help.playerengine.player2-budget-hard.short", null,
                List.of(new ArgNote("value", "help.playerengine.player2-budget-hard.arg.value")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget window", "player2 budget window <minutes>",
                "help.playerengine.player2-budget-window.short", null,
                List.of(new ArgNote("minutes", "help.playerengine.player2-budget-window.arg.minutes")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget joules_soft",
                "player2 budget joules_soft <value>",
                "help.playerengine.player2-budget-joules_soft.short", null,
                List.of(new ArgNote("value", "help.playerengine.player2-budget-joules_soft.arg.value")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget joules_hard",
                "player2 budget joules_hard <value>",
                "help.playerengine.player2-budget-joules_hard.short", null,
                List.of(new ArgNote("value", "help.playerengine.player2-budget-joules_hard.arg.value")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget joules_refresh",
                "player2 budget joules_refresh <seconds>",
                "help.playerengine.player2-budget-joules_refresh.short", null,
                List.of(new ArgNote("seconds", "help.playerengine.player2-budget-joules_refresh.arg.seconds")), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget reset", "player2 budget reset",
                "help.playerengine.player2-budget-reset.short", null,
                List.of(), 2, null, "budget"));
        HelpRegistry.register(new HelpEntry("playerengine", "player2 budget status", "player2 budget status",
                "help.playerengine.player2-budget-status.short", null,
                List.of(), 2, null, "budget"));
    }

    public static int setSoft(CommandSourceStack source, int value) {
        return setIntField(source, value, Field.SOFT_CALLS);
    }

    public static int setHard(CommandSourceStack source, int value) {
        return setIntField(source, value, Field.HARD_CALLS);
    }

    public static int setWindow(CommandSourceStack source, int minutes) {
        Target target = resolveTarget(source);
        if (target.failed()) {
            source.sendFailure(target.failure());
            return 0;
        }
        BudgetLimitChange.Result result = change(target,
                c -> c.setBudgetWindowMinutes(minutes), c -> c.setBudgetWindowMinutes(minutes));
        if (result == BudgetLimitChange.Result.SAVED) {
            if (target.useServerFile()) {
                BudgetTracker.resetAll();
            } else {
                BudgetTracker.reset(target.playerUuid().toString()); // the others' windows are not this player's
            }
        }
        return sendResult(source, target, result,
                Component.translatable("message.playerengine.budget.field.window_minutes", minutes));
    }

    public static int setJoulesSoft(CommandSourceStack source, int value) {
        return setIntField(source, value, Field.SOFT_JOULES);
    }

    public static int setJoulesHard(CommandSourceStack source, int value) {
        return setIntField(source, value, Field.HARD_JOULES);
    }

    public static int setJoulesRefresh(CommandSourceStack source, int seconds) {
        Target target = resolveTarget(source);
        if (target.failed()) {
            source.sendFailure(target.failure());
            return 0;
        }
        return sendResult(source, target,
                change(target, c -> c.setJoulesRefreshIntervalSeconds(seconds),
                        c -> c.setJoulesRefreshIntervalSeconds(seconds)),
                Component.translatable("message.playerengine.budget.field.joules_refresh", seconds));
    }

    public static int status(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        if (server == null) {
            source.sendFailure(Component.translatable("message.playerengine.budget.error.no_server"));
            return 0;
        }
        Target target = resolveTarget(source);
        if (target.failed()) {
            source.sendFailure(target.failure());
            return 0;
        }
        BudgetThresholds thresholds = target.useServerFile()
                ? Player2ServerConfigHolder.get()
                : PlayerBudgetConfigHolder.load(server, target.playerUuid());
        Player2ServerRuntimeConfig serverCfg = Player2ServerConfigHolder.get();

        source.sendSuccess(() -> Component.translatable(
                "message.playerengine.decisions.status",
                Component.translatable(serverCfg.isEnableCommandDecisions()
                        ? "message.playerengine.decisions.enabled" : "message.playerengine.decisions.disabled"),
                serverCfg.getDecisionCallsPerWindowClamped(),
                serverCfg.getDecisionDeadlineMsClamped(),
                serverCfg.getDecisionMaxInputTokensClamped()), false);
        ServerPlayer caller = source.getPlayer();
        for (Component line : decisionStatusMessages(serverCfg.getPayerMode(),
                caller == null ? null : caller.getUUID())) {
            source.sendSuccess(() -> line, false);
        }

        source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.header"), false);
        String fileNote = target.useServerFile() ? SERVER_FILE : PLAYER_FILE;
        source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.thresholds_from", fileNote), false);
        source.sendSuccess(() -> Component.translatable(
                "message.playerengine.budget.status.call_limits",
                thresholds.getSoftBudgetCallsPerWindow(),
                thresholds.getHardBudgetCallsPerWindow(),
                thresholds.getBudgetWindowMinutes()), false);
        source.sendSuccess(() -> Component.translatable(
                "message.playerengine.budget.status.joules_thresholds",
                thresholds.getSoftJoulesThreshold(),
                thresholds.getHardJoulesThreshold(),
                thresholds.getJoulesRefreshIntervalSeconds()), false);
        source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.soft_limit_behavior"), false);
        if (serverCfg.isProfileSwitchRetiredNoticePending()) {
            // On demand, not a repeat: showing it here does not clear it.
            source.sendSuccess(() -> Component.translatable(ProfileSwitchNotice.NOTICE_KEY)
                    .withStyle(ChatFormatting.YELLOW), false);
        }
        if (Player2ServerConfigHolder.freshLoadResult().loadFailed()) {
            source.sendSuccess(() -> Component.translatable("message.playerengine.suggestions.settings_unreadable")
                    .withStyle(ChatFormatting.YELLOW), false);
        }
        source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.suggestions",
                serverCfg.getDefaultSuggestionPreset()), false);

        var windows = BudgetTracker.statusSnapshot(serverCfg);
        if (windows.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.no_call_windows"), false);
        } else {
            long now = System.currentTimeMillis();
            for (var entry : windows.entrySet()) {
                var snap = entry.getValue();
                long windowMs = (target.useServerFile() ? serverCfg : ownLimits(server, entry.getKey(), serverCfg))
                        .getBudgetWindowMinutes() * 60_000L;
                long resets = Math.max(0, snap.windowStartMs() + windowMs - now) / 1000L;
                source.sendSuccess(() -> Component.translatable(
                        "message.playerengine.budget.status.call_window_entry",
                        entry.getKey(),
                        snap.callCount(),
                        resets), false);
            }
        }
        var joulesSnaps = JoulesCache.statusSnapshot();
        if (joulesSnaps.isEmpty()) {
            source.sendSuccess(() -> Component.translatable("message.playerengine.budget.status.no_joules_data"), false);
        } else {
            for (var entry : joulesSnaps.entrySet()) {
                var snap = entry.getValue();
                long ageS = (System.currentTimeMillis() - snap.refreshedAtMs) / 1000L;
                Component patronDisplay = snap.patronTier.isEmpty()
                        ? Component.translatable("message.playerengine.budget.status.patron_none")
                        : Component.literal(snap.patronTier);
                source.sendSuccess(() -> Component.translatable(
                        "message.playerengine.budget.status.joules_entry",
                        entry.getKey(),
                        snap.joulesDisplay(),
                        patronDisplay,
                        ageS), false);
            }
        }
        return 1;
    }

    /** The limits the calls of this billing key count against, where each player has their own. */
    private static BudgetThresholds ownLimits(MinecraftServer server, String billingKey, BudgetThresholds otherwise) {
        try {
            return PlayerBudgetConfigHolder.load(server, UUID.fromString(billingKey));
        } catch (IllegalArgumentException notAPlayer) {
            return otherwise;
        }
    }

    /** Builds the live decision status lines used by {@link #status(CommandSourceStack)}. */
    static List<Component> decisionStatusMessages(Player2PayerMode payerMode, UUID onlineCallerUuid) {
        String billingKey = payerMode == null || onlineCallerUuid == null
                ? null : onlineCallerUuid.toString();
        if (billingKey == null || billingKey.isBlank()) {
            return List.of(Component.translatable("message.playerengine.decisions.caller_status_unknown"));
        }
        DecisionGate.Status gateStatus = DecisionGate.global().status(billingKey);
        Component pause = Component.translatable(gateStatus.pauseReason() == null
                ? "message.playerengine.decisions.pause.none"
                : switch (gateStatus.pauseReason()) {
                    case PAUSED_CREDITS -> "message.playerengine.decisions.pause.credits";
                    case PAUSED_THROTTLED -> "message.playerengine.decisions.pause.throttled";
                    default -> "message.playerengine.decisions.pause.unknown";
                });
        long pauseSeconds = (gateStatus.pauseRemainingMs() + 999L) / 1000L;
        java.util.ArrayList<Component> lines = new java.util.ArrayList<>();
        lines.add(Component.translatable("message.playerengine.decisions.gate_status",
                gateStatus.windowSlots(), pause, pauseSeconds));
        if (gateStatus.unsupportedBaseUrls() > 0) {
            lines.add(Component.translatable("message.playerengine.decisions.unsupported",
                    gateStatus.unsupportedBaseUrls()));
        }
        DecisionSpendLedger.Snapshot spend = CommandDecisionService.global().ledger().snapshot(billingKey);
        String spendKey = spend.unreconciledAttempts() > 0
                ? "message.playerengine.decisions.spend_status_unknown"
                : "message.playerengine.decisions.spend_status";
        lines.add(Component.translatable(spendKey,
                String.format(Locale.ROOT, "%.3f", spend.reconciledJ()), spend.reconciledAttempts(),
                spend.unreconciledAttempts(), String.format(Locale.ROOT, "%.3f", spend.unreconciledReservedJ())));
        if (spend.modelMismatchAttempts() > 0) {
            lines.add(Component.translatable("message.playerengine.decisions.spend_model_mismatch",
                    spend.modelMismatchAttempts(),
                    String.format(Locale.ROOT, "%.3f", spend.modelMismatchMicroJ() / 1_000_000.0)));
        }
        return List.copyOf(lines);
    }

    private enum Field {
        SOFT_CALLS, HARD_CALLS, SOFT_JOULES, HARD_JOULES
    }

    private static int setIntField(CommandSourceStack source, int value, Field field) {
        Target target = resolveTarget(source);
        if (target.failed()) {
            source.sendFailure(target.failure());
            return 0;
        }
        Component label = switch (field) {
            case SOFT_CALLS -> Component.translatable("message.playerengine.budget.field.soft_calls", value);
            case HARD_CALLS -> Component.translatable("message.playerengine.budget.field.hard_calls", value);
            case SOFT_JOULES -> Component.translatable("message.playerengine.budget.field.soft_joules", value);
            case HARD_JOULES -> Component.translatable("message.playerengine.budget.field.hard_joules", value);
        };
        return sendResult(source, target,
                change(target, c -> applyField(c, field, value), c -> applyField(c, field, value)), label);
    }

    private static BudgetLimitChange.Result change(Target target, Consumer<Player2ServerRuntimeConfig> shared,
            Consumer<PlayerBudgetConfig> own) {
        return target.useServerFile()
                ? BudgetLimitChange.shared(shared)
                : BudgetLimitChange.own(target.server(), target.playerUuid(), own);
    }

    private static void applyField(Player2ServerRuntimeConfig c, Field field, int value) {
        switch (field) {
            case SOFT_CALLS -> c.setSoftBudgetCallsPerWindow(value);
            case HARD_CALLS -> c.setHardBudgetCallsPerWindow(value);
            case SOFT_JOULES -> c.setSoftJoulesThreshold(value);
            case HARD_JOULES -> c.setHardJoulesThreshold(value);
        }
    }

    private static void applyField(PlayerBudgetConfig cfg, Field field, int value) {
        switch (field) {
            case SOFT_CALLS -> cfg.setSoftBudgetCallsPerWindow(value);
            case HARD_CALLS -> cfg.setHardBudgetCallsPerWindow(value);
            case SOFT_JOULES -> cfg.setSoftJoulesThreshold(value);
            case HARD_JOULES -> cfg.setHardJoulesThreshold(value);
        }
    }

    /** Tells the player what became of the change; the command's return value. */
    private static int sendResult(CommandSourceStack source, Target target, BudgetLimitChange.Result result,
            Component fieldLabel) {
        if (result == BudgetLimitChange.Result.SAVED) {
            source.sendSuccess(() -> Component.translatable("message.playerengine.budget.saved", fieldLabel,
                    target.useServerFile() ? SERVER_FILE : PLAYER_FILE), false);
            return 1;
        }
        source.sendFailure(Component.translatable(switch (result) {
            case SOFT_CALLS_NOT_BELOW_HARD -> "message.playerengine.budget.error.soft_calls_not_below_hard";
            case SOFT_JOULES_NOT_ABOVE_HARD -> "message.playerengine.budget.error.soft_joules_not_above_hard";
            default -> "message.playerengine.budget.error.save_failed";
        }));
        return 0;
    }

    private static Target resolveTarget(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        boolean serverFile = BudgetThresholdsResolver.usesServerBudgetStore(server);
        UUID uuid = null;
        try {
            ServerPlayer player = source.getPlayerOrException();
            uuid = player.getUUID();
        } catch (Exception ignored) {
        }
        if (!serverFile && uuid == null) {
            return Target.failure(Component.translatable("message.playerengine.budget.error.player_only"));
        }
        return new Target(server, uuid, serverFile, null);
    }

    private record Target(MinecraftServer server, UUID playerUuid, boolean useServerFile, Component failure) {
        boolean failed() {
            return failure != null;
        }

        static Target failure(Component message) {
            return new Target(null, null, false, message);
        }
    }
}
