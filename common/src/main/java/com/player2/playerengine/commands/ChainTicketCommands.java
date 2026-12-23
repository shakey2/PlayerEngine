package com.player2.playerengine.commands;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.player2.playerengine.commands.ChainTicketCommandService.ActorContext;
import com.player2.playerengine.commands.ChainTicketCommandService.CommandReply;
import com.player2.playerengine.commands.ChainTicketCommandService.MessageArgument;
import com.player2.playerengine.commands.ChainTicketCommandService.PlayerMessage;
import com.player2.playerengine.commands.ChainTicketCommandService.RuntimeAccess;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import com.player2.playerengine.help.ArgNote;
import com.player2.playerengine.help.HelpEntry;
import com.player2.playerengine.help.HelpRegistry;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/** Brigadier and localized-output adapter for the bounded recovery operator service. */
public final class ChainTicketCommands {
    private static final RecoveryCommandNonceStore NONCES = new RecoveryCommandNonceStore();
    private static volatile RuntimeAccess runtimeAccess = RuntimeAccess.unavailable();
    private static volatile ChainTicketCommandService service = newService(false);

    private ChainTicketCommands() {}

    /** Serial runtime integration installs its real bounded adapter through this one seam. */
    public static synchronized void installRuntimeAccess(RuntimeAccess access) {
        runtimeAccess = Objects.requireNonNull(access, "access");
        service = newService(RecoveryCommandPolicy.testHooksEnabled(
                System.getProperty(RecoveryCommandPolicy.TEST_HOOKS_PROPERTY)));
    }

    public static LiteralArgumentBuilder<CommandSourceStack> register() {
        boolean testHooksEnabled = RecoveryCommandPolicy.testHooksEnabled(
                System.getProperty(RecoveryCommandPolicy.TEST_HOOKS_PROPERTY));
        service = newService(testHooksEnabled);
        contributeHelpEntries(testHooksEnabled);

        LiteralArgumentBuilder<CommandSourceStack> tasks = Commands.literal("tasks");
        tasks.then(registerTickets());
        if (RecoveryCommandPolicy.includesRecoveryTestTree(testHooksEnabled)) {
            tasks.then(registerRecoveryTest());
        }
        return tasks;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> registerTickets() {
        return Commands.literal("tickets")
                .then(Commands.literal("list")
                        .executes(ChainTicketCommands::executeList))
                .then(Commands.literal("inspect")
                        .then(Commands.argument("operation-id", StringArgumentType.word())
                                .executes(context -> withOperation(context,
                                        operationId -> service.inspect(actor(context.getSource()), operationId)))))
                .then(Commands.literal("cancel")
                        .then(Commands.argument("operation-id", StringArgumentType.word())
                                .executes(context -> withOperation(context,
                                        operationId -> service.cancel(actor(context.getSource()), operationId)))))
                .then(Commands.literal("adopt")
                        .then(Commands.argument("operation-id", StringArgumentType.word())
                                .then(Commands.literal("prepare")
                                        .executes(context -> withOperation(context,
                                                operationId -> service.prepareAdoption(
                                                        actor(context.getSource()), operationId))))
                                .then(Commands.literal("confirm")
                                        .then(Commands.argument("nonce", StringArgumentType.word())
                                                .executes(context -> withOperation(context,
                                                        operationId -> service.confirmAdoption(
                                                                actor(context.getSource()), operationId,
                                                                StringArgumentType.getString(context, "nonce"))))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> registerRecoveryTest() {
        return Commands.literal("recovery-test")
                .requires(ChainTicketCommands::isLevelFourPlayerOrConsole)
                .then(Commands.argument("scenario", StringArgumentType.word())
                        .then(Commands.literal("prepare")
                                .executes(context -> withFixture(context,
                                        fixture -> service.preparePilot(actor(context.getSource()), fixture))))
                        .then(Commands.literal("confirm")
                                .then(Commands.argument("nonce", StringArgumentType.word())
                                        .executes(context -> withFixture(context,
                                                fixture -> service.confirmPilot(
                                                        actor(context.getSource()), fixture,
                                                        StringArgumentType.getString(context, "nonce")))))));
    }

    private static int withOperation(
            CommandContext<CommandSourceStack> context,
            java.util.function.Function<UUID, CommandReply> action
    ) {
        UUID operationId;
        try {
            operationId = UUID.fromString(StringArgumentType.getString(context, "operation-id"));
        } catch (IllegalArgumentException invalid) {
            context.getSource().sendFailure(Component.translatable(
                    "message.playerengine.recovery.invalid_operation_id"));
            return 0;
        }
        ActorContext actor = actor(context.getSource());
        if (actor == null) {
            context.getSource().sendFailure(Component.translatable(
                    "message.playerengine.recovery.unauthorized"));
            return 0;
        }
        return send(context, action.apply(operationId));
    }

    private static int executeList(CommandContext<CommandSourceStack> context) {
        ActorContext actor = actor(context.getSource());
        if (actor == null) {
            context.getSource().sendFailure(Component.translatable(
                    "message.playerengine.recovery.unauthorized"));
            return 0;
        }
        return send(context, service.list(actor));
    }

    private static int withFixture(
            CommandContext<CommandSourceStack> context,
            java.util.function.Function<PilotFixture, CommandReply> action
    ) {
        PilotFixture fixture;
        try {
            fixture = RecoveryPilotFixtures.require(StringArgumentType.getString(context, "scenario"));
        } catch (IllegalArgumentException invalid) {
            context.getSource().sendFailure(Component.translatable(
                    "message.playerengine.recovery.pilot.invalid_scenario"));
            return 0;
        }
        ActorContext actor = actor(context.getSource());
        if (actor == null) {
            context.getSource().sendFailure(Component.translatable(
                    "message.playerengine.recovery.unauthorized"));
            return 0;
        }
        return send(context, action.apply(fixture));
    }

    private static int send(CommandContext<CommandSourceStack> context, CommandReply reply) {
        for (PlayerMessage message : reply.messages()) {
            Component component = render(message);
            if (reply.success()) context.getSource().sendSuccess(() -> component, false);
            else context.getSource().sendFailure(component);
        }
        return reply.success() ? 1 : 0;
    }

    private static Component render(PlayerMessage message) {
        Object[] arguments = new Object[message.arguments().size()];
        for (int i = 0; i < arguments.length; i++) {
            MessageArgument argument = message.arguments().get(i);
            if (argument instanceof MessageArgument.Text text) arguments[i] = text.value();
            else if (argument instanceof MessageArgument.Number number) arguments[i] = number.value();
            else if (argument instanceof MessageArgument.Nested nested) {
                arguments[i] = Component.translatable(nested.translationKey());
            } else throw new IllegalStateException("unknown bounded message argument");
        }
        return Component.translatable(message.key(), arguments);
    }

    /** Package-private for the command access test. */
    static ActorContext actor(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player != null) {
            int permissionLevel = HostOrOperator.allows(source, 4) ? 4 : 0;
            String worldId = player.serverLevel().dimension().location().toString();
            return ActorContext.player(player.getUUID(), permissionLevel, worldId);
        }
        if (isServerConsole(source)) return ActorContext.console();
        return null;
    }

    private static boolean isLevelFourPlayerOrConsole(CommandSourceStack source) {
        return HostOrOperator.allows(source, 4) && (source.getPlayer() != null || isServerConsole(source));
    }

    /**
     * The 1.21.1 runtime keeps the underlying {@code CommandSource} private. Match the
     * canonical server stack through its public, immutable execution context and fail
     * closed for command blocks, functions, RCON, and other synthetic sources.
     */
    private static boolean isServerConsole(CommandSourceStack source) {
        if (source.getEntity() != null || source.getServer() == null) return false;
        CommandSourceStack console = source.getServer().createCommandSourceStack();
        return source.getLevel() == console.getLevel()
                && source.getPosition().equals(console.getPosition())
                && source.getRotation().equals(console.getRotation())
                && source.getTextName().equals(console.getTextName())
                && source.getDisplayName().equals(console.getDisplayName());
    }

    private static ChainTicketCommandService newService(boolean testHooksEnabled) {
        return new ChainTicketCommandService(
                runtimeAccess, NONCES, System::currentTimeMillis, testHooksEnabled);
    }

    private static void contributeHelpEntries(boolean testHooksEnabled) {
        HelpRegistry.register(new HelpEntry(
                "playerengine", "tasks tickets list", "tasks tickets list",
                "help.playerengine.tasks.tickets.list.short",
                "help.playerengine.tasks.tickets.list.long", List.of(), 0,
                "help.playerengine.tasks.tickets.owner-or-override", "recovery"));
        HelpRegistry.register(new HelpEntry(
                "playerengine", "tasks tickets inspect", "tasks tickets inspect <operation-id>",
                "help.playerengine.tasks.tickets.inspect.short",
                "help.playerengine.tasks.tickets.inspect.long",
                List.of(new ArgNote("operation-id",
                        "help.playerengine.tasks.tickets.arg.operation-id")), 0,
                "help.playerengine.tasks.tickets.owner-or-override", "recovery"));
        HelpRegistry.register(new HelpEntry(
                "playerengine", "tasks tickets cancel", "tasks tickets cancel <operation-id>",
                "help.playerengine.tasks.tickets.cancel.short",
                "help.playerengine.tasks.tickets.cancel.long",
                List.of(new ArgNote("operation-id",
                        "help.playerengine.tasks.tickets.arg.operation-id")), 0,
                "help.playerengine.tasks.tickets.owner-or-override", "recovery"));
        HelpRegistry.register(new HelpEntry(
                "playerengine", "tasks tickets adopt prepare",
                "tasks tickets adopt <operation-id> prepare",
                "help.playerengine.tasks.tickets.adopt.prepare.short",
                "help.playerengine.tasks.tickets.adopt.prepare.long",
                List.of(new ArgNote("operation-id",
                        "help.playerengine.tasks.tickets.arg.operation-id")), 0,
                "help.playerengine.tasks.tickets.adopt.owner-only", "recovery"));
        HelpRegistry.register(new HelpEntry(
                "playerengine", "tasks tickets adopt confirm",
                "tasks tickets adopt <operation-id> confirm <nonce>",
                "help.playerengine.tasks.tickets.adopt.confirm.short",
                "help.playerengine.tasks.tickets.adopt.confirm.long",
                List.of(
                        new ArgNote("operation-id",
                                "help.playerengine.tasks.tickets.arg.operation-id"),
                        new ArgNote("nonce",
                                "help.playerengine.tasks.tickets.arg.nonce")), 0,
                "help.playerengine.tasks.tickets.adopt.owner-only", "recovery"));
        if (testHooksEnabled) {
            HelpRegistry.register(new HelpEntry(
                    "playerengine", "tasks recovery-test prepare",
                    "tasks recovery-test <no-deficit|material-loss|gather|farm> prepare",
                    "help.playerengine.tasks.recovery-test.prepare.short",
                    "help.playerengine.tasks.recovery-test.prepare.long",
                    List.of(new ArgNote("scenario",
                            "help.playerengine.tasks.recovery-test.arg.scenario")), 4,
                    "help.playerengine.tasks.recovery-test.level-four", "recovery"));
            HelpRegistry.register(new HelpEntry(
                    "playerengine", "tasks recovery-test confirm",
                    "tasks recovery-test <no-deficit|material-loss|gather|farm> confirm <nonce>",
                    "help.playerengine.tasks.recovery-test.confirm.short",
                    "help.playerengine.tasks.recovery-test.confirm.long",
                    List.of(
                            new ArgNote("scenario",
                                    "help.playerengine.tasks.recovery-test.arg.scenario"),
                            new ArgNote("nonce",
                                    "help.playerengine.tasks.tickets.arg.nonce")), 4,
                    "help.playerengine.tasks.recovery-test.level-four", "recovery"));
        }
    }
}
