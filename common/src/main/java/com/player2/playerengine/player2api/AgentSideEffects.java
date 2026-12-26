
package com.player2.playerengine.player2api;

import java.util.function.Consumer;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.autonomy.AutonomyCommands;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.autonomy.CommandNote;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.commands.base.UnknownCommandException;
import com.player2.playerengine.retrieval.RagDeepSearchCommands;
import com.player2.playerengine.gate.CompanionWorkGate;
import com.player2.playerengine.retrieval.learning.AliasLearningService;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.player2api.manager.TTSManager;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.util.helpers.AutomaticMiningSourcePolicy;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import java.util.Locale;
import java.util.UUID;

public class AgentSideEffects {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final String MIXED_STATE_COMMAND_MODEL_ERROR =
            "persistent or indefinite state commands must be sent alone";
    static final String PROTECTED_RECOVERY_MINE_MODEL_ERROR =
            "automatic command follow-up will not mine placed chests or brick blocks; wait for an explicit user request";
    static final String PLAYER_ONLY_MODEL_ERROR = "only a player can ask for this";
    /** Round 6 (A1 review): her own attack on a mob while a player switched her attacks off. */
    static final String ATTACK_OFF_MODEL_ERROR = "you do not attack mobs by yourself now: a player switched that off";
    static final String HERO_GESTURE_MODEL_NOTE =
            "gesture animation was skipped because the HERO default state was actually running";
    static final String ACTIVE_TASK_GESTURE_MODEL_NOTE =
            "gesture animation was skipped because another active task could not be safely interrupted";

    public sealed interface CommandExecutionStopReason
            permits CommandExecutionStopReason.Cancelled,
            CommandExecutionStopReason.Finished,
            CommandExecutionStopReason.Error,
            CommandExecutionStopReason.DurablyReported {
        String commandName();

        record Cancelled(String commandName, StopReason reason) implements CommandExecutionStopReason {
            public Cancelled(String commandName) {
                this(commandName, StopReason.CANCELLED_OPERATOR);
            }
        }

        record Finished(String commandName, String note) implements CommandExecutionStopReason {
        }

        record Error(String commandName, String errMsg, CommandFailureCode code) implements CommandExecutionStopReason {
            public Error(String commandName, String errMsg) {
                this(commandName, errMsg, CommandFailureCode.OTHER);
            }

            public Error {
                if (code == null) code = CommandFailureCode.OTHER;
            }
        }

        record DurablyReported(String commandName, boolean successful)
                implements CommandExecutionStopReason { }
    }

    enum StateCommandShape {
        NO_RESTRICTED_COMMAND,
        SOLE_RESTRICTED_COMMAND,
        MIXED_RESTRICTED_COMMAND
    }

    public static void onEntityMessage(MinecraftServer server, Event.CharacterMessage characterMessage) {
        // message part:
        AgentConversationData sendingCharacterData = characterMessage.sendingCharacterData();
        if (!CompanionWorkGate.allowsInFlightWork(sendingCharacterData)) {
            // A late model response for a companion held by the work gate: no chat, speech, peer fan-out or command.
            LOGGER.info("Dropping model response for companion held by the work gate");
            return;
        }
        boolean hasText = characterMessage.message() != null && !characterMessage.message().isBlank();
        // A marker-only message ("[bl:greeting]") strips to empty text (decision 2) but still carries
        // pending gesture boundaries that MUST dispatch via the TTS/segment path — otherwise the gesture
        // never fires, no stream_tts is sent, segment_done can never arrive, and the cooldown is never
        // armed/cleared (a silent non-fire after the model expected the gesture; DESIGN.md §3). So the
        // TTS dispatch / markSpeakingFor / invalid-marker report / onAICharacterMessage all run when there
        // is text OR a pending gesture boundary. Only the player CHAT line is gated on actual text (no one
        // wants a "<bot> " empty chat line for a marker-only turn).
        java.util.List<MarkerParser.SegmentBoundary> pendingBoundaries = sendingCharacterData.getPendingSegmentActions();
        boolean hasPendingGesture = pendingBoundaries != null && !pendingBoundaries.isEmpty();
        if (hasText) {
            Component chatLine = Component.translatable("message.playerengine.chat.character_message",
                    sendingCharacterData.getName(), characterMessage.message());
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                // if you are an owner, or close, send to player.
                // if(sendingCharacterData.isOwner(player.getUUID()) ||
                // isClose(sendingCharacterData, player) ){
                broadcastChatToPlayer(server, chatLine, player);
                // }
            }
        }
        if (hasText || hasPendingGesture) {
            // Bodylang TTS-timed gestures: read the chunk list + VALID-only boundaries parsed at
            // handleLlmResponse off the sending bot's data and forward them so the stream_tts payload
            // carries the gesture chunks/boundaries (Workstream 1/2). The CharacterMessage.message()
            // field is already STRIPPED (decision 2), so chat, TTS, and markSpeakingFor all use it. For a
            // marker-only message the message is empty; the client chunk loop skips synthesis on the empty
            // chunk and immediately emits segment_done for the boundary.
            TTSManager.TTS(characterMessage.message(),
                    sendingCharacterData.getPendingChunks(),
                    sendingCharacterData.getPendingSegmentActions(),
                    sendingCharacterData.getCharacter(),
                    sendingCharacterData.getPlayer2apiService(), sendingCharacterData.getUUID());
            // Per-bot speaking cooldown replaces the old server-wide TTS lock: this bot is gated
            // until its message is plausibly done playing client-side, but other bots can keep
            // dispatching LLM calls in their own billing buckets. markSpeakingFor STAYS HERE
            // (decision 4) operating on the now-stripped message — do not move or duplicate it. On a
            // marker-only (empty) message this arms a near-minimal cooldown, i.e. an immediate gesture.
            sendingCharacterData.markSpeakingFor(characterMessage.message());
            // Workstream 6 — player-facing report for any INVALID markers the model emitted this turn.
            // The model already got a truthful InfoMessage at parse time (handleLlmResponse); here the
            // PLAYER gets a concise, human chat line so neither audience is told a gesture happened that
            // did not (DESIGN.md §3). Audience-tailored: short line for the player, full note for the model.
            java.util.List<String> invalidMarkers = sendingCharacterData.getPendingInvalidMarkers();
            if (invalidMarkers != null && !invalidMarkers.isEmpty()) {
                broadcastChatToAllPlayers(server, Component.translatable("message.playerengine.agent.invalid_gesture",
                        sendingCharacterData.getName(), String.join("', '", invalidMarkers)));
            }
            // Round 7: a gesture without words says nothing to the others; before, it cost each of them a paid turn.
            if (hasText) {
                ConversationManager.onAICharacterMessage(characterMessage,
                        characterMessage.sendingCharacterData().getUUID());
            }
        }

        // command part:
        if (characterMessage.command() != null && !characterMessage.command().isBlank()) {
            onModelCommandListGenerated(characterMessage.sendingCharacterData().getMod(), characterMessage.command(),
                    characterMessage.sendingCharacterData());
        }
    }

    public static void onError(MinecraftServer server, String errMsg, ServerPlayer player) {
        if (Player2FailureMessages.isFailureSignal(errMsg)) {
            LOGGER.error("Player2 request failed: kind={}", Player2FailureMessages.kindCode(errMsg));
            MutableComponent output = Component.translatable(Player2FailureMessages.PLAYER_MESSAGE_KEY);
            output.setStyle(output.getStyle().applyFormat(ChatFormatting.RED));
            player.displayClientMessage(output, false);
            return;
        }
        LOGGER.error(errMsg);
        broadcastErrorMsgToPlayer(server, errMsg, player);
    }

    /**
     * Reports an actual-HERO animation suppression once for the current model response. Speech/TTS is
     * already dispatched independently and is intentionally untouched.
     */
    public static void reportHeroGestureSuppressedOnce(PlayerEngineController mod) {
        reportGestureSuppressedOnce(mod,
                "message.playerengine.bodylang.skipped_active_hero", HERO_GESTURE_MODEL_NOTE);
    }

    /** Reports a cosmetic gesture skipped to preserve an authoritative active task. */
    public static void reportActiveTaskGestureSuppressedOnce(PlayerEngineController mod) {
        // Round 8: on her own she waves and starts a job in one reply; nobody asked for the wave, so no line in chat.
        reportGestureSuppressedOnce(mod, mod != null && mod.isAutonomyOn() ? null
                : "message.playerengine.bodylang.skipped_active_task", ACTIVE_TASK_GESTURE_MODEL_NOTE);
    }

    private static void reportGestureSuppressedOnce(
            PlayerEngineController mod, String playerKey, String modelNote) {
        if (mod == null) return;
        AgentConversationData data = ConversationManager.getOrCreateEventQueueData(mod);
        if (!data.claimGestureSuppressionReport()) {
            return;
        }
        MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        if (playerKey != null && server != null && mod.getOwner() instanceof ServerPlayer owner) {
            broadcastChatToPlayer(server, Component.translatable(playerKey), owner);
        }
        AiConversationFeedback.deferInfo(mod, modelNote);
    }

    public static void onCommandListGenerated(PlayerEngineController mod, String command,
                                               Consumer<CommandExecutionStopReason> onStop) {
        onCommandListGeneratedInternal(mod, command, onStop, null, null, AutonomyRun.NONE, () -> false);
    }

    /**
     * Tags the captured command with its first canonical registered command ID (null when unregistered), before
     * any dispatch gate can reject it. Best-effort: telemetry tagging must never prevent or alter dispatch.
     */
    static void tagTelemetryCommand(
            String commandWithPrefix, CommandExecutor cmdExecutor, Consumer<CommandExecutionStopReason> onStop) {
        try {
            String telemetryId = firstCommandId(commandWithPrefix, cmdExecutor);
            TaskOutcomeTelemetry.commandAccepted(TaskOutcomeTelemetry.commandOf(onStop),
                    telemetryId != null && cmdExecutor.get(telemetryId) != null ? telemetryId : null);
        } catch (Throwable ignored) {
            // Telemetry tagging is best-effort and must never prevent or alter command dispatch.
        }
    }

    /** Model-only route. Public/internal callers retain the unguarded command-list behavior above. */
    static void onModelCommandListGenerated(
            PlayerEngineController mod, String command, AgentConversationData conversationData) {
        // Freeze the selected queue turn's explicit origin before command execution can outlive this
        // response. The callback is atomic one-shot; it never rereads mutable chain initiator state.
        // M1: the requester comes from the same frozen origin as the callback, never from the relay initiator.
        AgentConversationData.ModelCommandDispatch dispatch = conversationData.captureModelCommandDispatch();
        onCommandListGeneratedInternal(mod, command, dispatch.callback(), conversationData, dispatch.requester(),
                dispatch.run(), dispatch.stopped());
    }

    private static void onCommandListGeneratedInternal(
            PlayerEngineController mod,
            String command,
            Consumer<CommandExecutionStopReason> terminal,
            AgentConversationData modelConversationData,
            String commandRequester,
            AutonomyRun run,
            java.util.function.BooleanSupplier stopped) {
        // A stop dropped the run: however its command ends, that is one cancel and nothing else.
        Consumer<CommandExecutionStopReason> onStop = run == AutonomyRun.NONE ? terminal
                : reason -> terminal.accept(run.dropped() && !(reason instanceof CommandExecutionStopReason.Cancelled)
                        ? new CommandExecutionStopReason.Cancelled(reason.commandName()) : reason);
        AutonomyPulse pulse = run == AutonomyRun.NONE ? null : modelConversationData.autonomyPulse();
        CommandExecutor cmdExecutor = mod.getCommandExecutor();
        String dispatchCommand = modelConversationData == null ? command : command.trim();
        String commandWithPrefix = cmdExecutor.isClientCommand(dispatchCommand) ? dispatchCommand
                : (cmdExecutor.getCommandPrefix() + dispatchCommand);
        tagTelemetryCommand(commandWithPrefix, cmdExecutor, terminal);
        // Round 7: another companion's words set no lasting state either. A stop stays allowed when nobody asked (round 5).
        if (run.ownChoice() && containsPlayerOnlyCommand(commandWithPrefix, cmdExecutor.getCommandPrefix())
                || run.nobodyAsked() && mod.isAutonomyOn()
                && setsLastingState(commandWithPrefix, cmdExecutor.getCommandPrefix())) {
            onServerThread(mod, run, () -> {
                refuse(run, pulse, PLAYER_ONLY_MODEL_ERROR);
                onStop.accept(new CommandExecutionStopReason.Error(
                        com.player2.playerengine.commands.base.Command.boundFeedbackLabel(commandWithPrefix),
                        PLAYER_ONLY_MODEL_ERROR, CommandFailureCode.REJECTED));
            });
            return;
        }
        if (run.ownChoice() && !mod.isAttackHostilesOn()
                && attacksAMob(commandWithPrefix, cmdExecutor.getCommandPrefix(), mod)) {
            onServerThread(mod, run, () -> {
                refuse(run, pulse, ATTACK_OFF_MODEL_ERROR);
                onStop.accept(new CommandExecutionStopReason.Error(
                        com.player2.playerengine.commands.base.Command.boundFeedbackLabel(commandWithPrefix),
                        ATTACK_OFF_MODEL_ERROR, CommandFailureCode.REJECTED));
            });
            return;
        }
        StateCommandShape stateCommandShape = classifyStateCommandLine(
                commandWithPrefix, cmdExecutor.getCommandPrefix());
        if (stateCommandShape == StateCommandShape.MIXED_RESTRICTED_COMMAND) {
            onServerThread(mod, run, () -> {
                refuse(run, pulse, MIXED_STATE_COMMAND_MODEL_ERROR);
                rejectMixedStateCommand(mod, tellPlayer(run, modelConversationData, "mixed state commands"), onStop);
            });
            return;
        }
        boolean modelRoute = modelConversationData != null;
        boolean automaticRecovery = modelRoute && modelConversationData.activeTurnIsAutomaticRecovery();
        if (shouldRejectProtectedRecoveryMine(
                modelRoute, automaticRecovery, commandWithPrefix, cmdExecutor.getCommandPrefix())) {
            onServerThread(mod, run, () -> {
                refuse(run, pulse, PROTECTED_RECOVERY_MINE_MODEL_ERROR);
                rejectProtectedRecoveryMine(mod, tellPlayer(run, modelConversationData, "protected mining"), onStop);
            });
            return;
        }
        if (!CompanionWorkGate.allowsInFlightWork(mod)) {
            // Work gate (staging-only feature) reserves this companion: the command is not run; its callback resolves once.
            LOGGER.info("Command not run: companion held by the work gate");
            onServerThread(mod, run, () -> onStop.accept(new CommandExecutionStopReason.Cancelled(
                    com.player2.playerengine.commands.base.Command.boundFeedbackLabel(commandWithPrefix),
                    StopReason.CANCELLED_OPERATOR)));
            return;
        }
        // While autonomous mode is on the command may still be dropped, so this waits until it really starts.
        boolean mayBeDropped = run != AutonomyRun.NONE && mod.isAutonomyOn();
        if (!mayBeDropped) {
            mod.isStopping = commandWithPrefix.equals("@stop");
        }

        // add quotes to build_structure so it gets proccessed as one arg:
        String processedCommandWithPrefix = commandWithPrefix;
        // String processedCommandWithPrefix = commandWithPrefix.replaceFirst(
        //         "^(@build_structure)\\s+(?![\"'])(.+)$",
        //         "$1 \"$2\"");

        MinecraftServer server = mod.getWorld().getServer();
        UUID ownerUuid = mod.getOwner() != null ? mod.getOwner().getUUID() : null;
        UUID botUuid = mod.getPlayer().getUUID();
        String acceptedCommandId = firstCommandId(processedCommandWithPrefix, cmdExecutor);
        com.player2.playerengine.commands.base.Command acceptedCommand =
                acceptedCommandId == null ? null : cmdExecutor.get(acceptedCommandId);
        String feedbackLabel = acceptedCommand == null
                ? com.player2.playerengine.commands.base.Command.boundFeedbackLabel(commandWithPrefix)
                : acceptedCommand.feedbackLabel(commandWithPrefix);
        if (RagDeepSearchCommands.isMetaCommandId(acceptedCommandId)) {
            LOGGER.debug("[B5] ignoring virtual command rag_deepsearch in AgentSideEffects");
            // It has no callback, so its run is closed here.
            if (pulse != null) pulse.refused(run, "this is not a command");
            return;
        }

        final String modelCommandKey = modelRoute
                ? canonicalModelCommand(dispatchCommand, cmdExecutor)
                : null;
        final boolean modelStopBypass = modelRoute
                && ModelCommandReceiptLedger.isStopCommand(modelCommandKey, cmdExecutor.getCommandPrefix());
        final java.util.concurrent.atomic.AtomicReference<ModelCommandReceiptLedger.Claim> modelClaimRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        Runnable releaseModelClaim = () -> {
            if (modelRoute) {
                modelConversationData.getModelCommandReceiptLedger().release(modelClaimRef.get());
            }
        };
        Runnable clearStagedAgenticSnapshot = () -> {
            if (AgenticSchemas.PLANNER_COMMAND_ID.equals(acceptedCommandId)) {
                mod.clearAgenticRetrievalHandoff();
            }
        };

        // Shared finish handler for both the clean path (note == null) and the success-with-note path
        // (note != null). Behavior is identical apart from the note carried on the Finished reason, so
        // the clean/cancelled paths are byte-for-byte unchanged.
        Consumer<String> onFinishWithNote =
                (note) -> {
                    clearStagedAgenticSnapshot.run();
                    releaseModelClaim.run();
                    if (mod.isStopping) {
                        LOGGER.info(
                                "[AgentSideEffects/AgentSideEffects]: (%s) was cancelled. Not adding finish event to queue.",
                                feedbackLabel);
                        onStop.accept(new CommandExecutionStopReason.Cancelled(feedbackLabel));
                    } else {
                        if (!commandWithPrefix.equals("@bodylang greeting")) {
                            LOGGER.info("Running on stop after finish cmd={}", feedbackLabel);
                            onStop.accept(new CommandExecutionStopReason.Finished(feedbackLabel, note));
                        } else {
                            LOGGER.info("Ignore onStop for bodylang greeting");
                            if (run != AutonomyRun.NONE) {
                                AutonomyService.ended(run, new CommandNote(run.commandLine(), run.requester(), 0L,
                                        CommandNote.Result.DONE, null));
                            }
                        }
                    }
        };

        Runnable runExecute = () -> {
            // First of all: between the accepted reply and now a stop, a switch-off or an order may have come.
            if (run.dropped() || stopped.getAsBoolean() || pulse != null && !pulse.start(run)) {
                LOGGER.info("Command cancelled before it started: {}", feedbackLabel);
                onStop.accept(new CommandExecutionStopReason.Cancelled(feedbackLabel));
                return;
            }
            if (mayBeDropped) {
                mod.isStopping = commandWithPrefix.equals("@stop");
            }
            Object activeWorkBeforeDispatch = null;
            if (modelRoute && !modelStopBypass) {
                java.util.Optional<com.player2.playerengine.executor.StepExecution> activeStep =
                        mod.getActiveTrackedStep();
                activeWorkBeforeDispatch = activeStep
                        .filter(step -> step.getState() == com.player2.playerengine.executor.StepState.RUNNING)
                        .orElse(null);
                // A player's line (its turn's frozen requester) is never a duplicate of the same text the companion
                // chose itself; a line without a player requester, such as an ordinary peer reply, still is (playtest
                // 3, fixes D and E).
                ModelCommandReceiptLedger.Claim claim = modelConversationData.getModelCommandReceiptLedger()
                        .tryClaim(modelCommandKey, run.nobodyAsked(),
                                commandRequester != null && !commandRequester.isBlank(), activeWorkBeforeDispatch,
                                mod.getUserTaskChain().hasActiveForegroundTask());
                if (claim == null) {
                    LOGGER.info("Suppressing duplicate model command bot={} commandId={}", botUuid,
                            acceptedCommandId);
                    // The first one still reports its end; this one has no callback, so its run is closed here.
                    if (pulse != null) pulse.refused(run, "the same command is already running");
                    return;
                }
                modelClaimRef.set(claim);
                if (AgenticSchemas.PLANNER_COMMAND_ID.equals(acceptedCommandId)) {
                    mod.stageAgenticRetrievalHandoff(
                            modelConversationData.sealedRetrievalHandoffForCommand());
                }
            }
            try {
                        if (modelRoute) {
                            // M1: give/get name the player of the turn that issued this line, not an earlier one
                            modelConversationData.setCommandRequester(commandRequester);
                        }
                        cmdExecutor.execute(
                                processedCommandWithPrefix,
                                () -> {
                                    if (server != null && ownerUuid != null && acceptedCommandId != null) {
                                        AliasLearningService.onCommandAccepted(
                                                server, ownerUuid, botUuid, acceptedCommandId, cmdExecutor);
                                    }
                                },
                                () -> onFinishWithNote.accept(null),
                                onFinishWithNote,
                                 successful -> {
                                     clearStagedAgenticSnapshot.run();
                                     releaseModelClaim.run();
                                    onStop.accept(new CommandExecutionStopReason.DurablyReported(
                                            feedbackLabel, successful));
                                },
                                (cancellationReason) -> {
                                    clearStagedAgenticSnapshot.run();
                                    releaseModelClaim.run();
                                    onStop.accept(new CommandExecutionStopReason.Cancelled(
                                            feedbackLabel, cancellationReason));
                                },
                                 (err) -> {
                                     clearStagedAgenticSnapshot.run();
                                     releaseModelClaim.run();
                                    if (run.dropped()) {
                                        // Before the alias learning and the player line: a stop is no failure.
                                        onStop.accept(new CommandExecutionStopReason.Cancelled(feedbackLabel));
                                        return;
                                    }
                                    boolean unknownCommand = err instanceof UnknownCommandException;
                                    // Keep the RAG-learning audit honest: an UnknownCommandException means the
                                    // emitted name resolved to a command that is NOT registered (not a real
                                    // alias hit), so feeding it to onCommandRejected would record a phantom
                                    // SKIPPED_EXECUTION_ERROR against an unregistered tool id. For aliased
                                    // commands (drop -> give) firstCommandId already returns the resolved name
                                    // and this branch is never taken, so genuine rejections are still audited.
                                    if (!unknownCommand
                                            && server != null && ownerUuid != null && acceptedCommandId != null) {
                                        AliasLearningService.onCommandRejected(
                                                server, ownerUuid, botUuid, acceptedCommandId, err.getMessage());
                                    }
                                    // Honest player-facing correction ONLY for an unknown command name.
                                    // The pre-committed chat line was broadcast before the command ran and
                                    // asserted an action the bot could not perform; add a concise retraction
                                    // so the player is not left believing it happened (DESIGN.md §3). Gated on
                                    // UnknownCommandException so item-arg rejections (already broadcast by
                                    // GetCommand) and runtime errors are NOT double-broadcast / mis-corrected.
                                    // The model already gets the enriched failure verbatim via the executor's
                                    // error route -> onCommandFinish InfoMessage, so both audiences are served
                                    // with audience-tailored wording (DESIGN.md §3): the model sees the raw
                                    // enriched "... Did you mean ...?" string; the player gets a short, plain line.
                                    if (unknownCommand && server != null && ownerUuid != null
                                            && tellPlayer(run, modelConversationData, "unknown command")) {
                                        ServerPlayer ownerPlayer = server.getPlayerList().getPlayer(ownerUuid);
                                        if (ownerPlayer != null) {
                                            broadcastChatToPlayer(server,
                                                    playerCorrectionFor(processedCommandWithPrefix, cmdExecutor,
                                                            err.getMessage()),
                                                    ownerPlayer);
                                        }
                                    }
                                    if (unknownCommand) {
                                        // Not one part of the line ran, so this is a refusal and not a failure.
                                        refuse(run, pulse,
                                                RepeatedCommandFailureGuard.boundedFailureReason(err.getMessage()));
                                    }
                                     onStop.accept(
                                             new CommandExecutionStopReason.Error(feedbackLabel, err.getMessage(),
                                                     err != null
                                                             ? err.failureCode() : CommandFailureCode.OTHER));
                                });
            } finally {
                if (modelRoute && !modelStopBypass) {
                    java.util.Optional<com.player2.playerengine.executor.StepExecution> runningStep =
                            mod.getActiveTrackedStep();
                    Object runningWork = runningStep
                            .filter(step -> step.getState() == com.player2.playerengine.executor.StepState.RUNNING)
                            .orElse(null);
                    modelConversationData.getModelCommandReceiptLedger().bindNewRunning(
                            modelClaimRef.get(), activeWorkBeforeDispatch, runningWork,
                            mod.getUserTaskChain().hasActiveForegroundTask());
                }
            }

        };

        // a captured model command executes, wherever this lands, in its own telemetry dispatch scope, so a run it
        // starts belongs to it and to no other command (plan 3 F2, ZAR-669 S5); other callers run unchanged
        // the run is carried beside it: telemetry must not decide which job ends an order or a stop
        Runnable dispatched = TaskOutcomeTelemetry.inDispatch(TaskOutcomeTelemetry.commandOf(terminal),
                modelRoute ? () -> AutonomyRun.inScope(run, runExecute) : runExecute);
        if (server != null && !server.isSameThread()) {
            server.execute(dispatched);
        } else {
            dispatched.run();
        }
    }

    /**
     * Closes a run whose line is refused, so no FAILED prompt follows: the next autonomy message says why. While
     * nothing is armed a player's line keeps today's error route, or nobody would tell the model.
     */
    private static void refuse(AutonomyRun run, AutonomyPulse pulse, String reason) {
        if (pulse != null && (run.ownChoice() || pulse.armed())) {
            pulse.refused(run, reason);
        }
    }

    /** What the companion tries by itself is told to the player once, until the player speaks. */
    private static boolean tellPlayer(AutonomyRun run, AgentConversationData conversation, String about) {
        return !run.dropped() && (!run.ownChoice() || conversation.claimAutonomyNotice(about));
    }

    /** The end of a run belongs on the server thread; a line without a run stays on the thread of its caller. */
    private static void onServerThread(PlayerEngineController mod, AutonomyRun run, Runnable body) {
        MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        if (run != AutonomyRun.NONE && server != null && !server.isSameThread()) {
            server.execute(body);
        } else {
            body.run();
        }
    }

    public static void broadcastChatToPlayer(MinecraftServer server, String message, ServerPlayer player) {
        player.displayClientMessage(Component.literal(message), false);
    }

    public static void broadcastChatToPlayer(MinecraftServer server, Component message, ServerPlayer player) {
        player.displayClientMessage(message, false);
    }

    private static void broadcastErrorMsgToPlayer(MinecraftServer server, String message, ServerPlayer player) {
        MutableComponent output = Component.literal(message);
        output.setStyle(output.getStyle().applyFormat(ChatFormatting.RED));
        player.displayClientMessage(output, false);
    }

    public static void broadcastChatToAllPlayers(MinecraftServer server, String message) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            broadcastChatToPlayer(server, message, player);
        }
    }

    public static void broadcastChatToAllPlayers(MinecraftServer server, Component message) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            broadcastChatToPlayer(server, message, player);
        }
    }

    /** First semicolon-separated command name without prefix or arguments. */
    public static String firstCommandId(String commandWithPrefix, CommandExecutor cmdExecutor) {
        if (commandWithPrefix == null || commandWithPrefix.isBlank()) {
            return null;
        }
        try {
            String line = commandWithPrefix;
            if (cmdExecutor.isClientCommand(line)) {
                line = line.substring(cmdExecutor.getCommandPrefix().length());
            }
            String first = line.split(";")[0].trim();
            if (first.isEmpty()) {
                return null;
            }
            int sp = first.indexOf(' ');
            String name = sp == -1 ? first : first.substring(0, sp);
            // Lower-case first (prior behavior), then resolve a silent synonym (e.g. drop -> give) so the
            // RAG-learning layer (AliasLearningService) audits the RESOLVED command, not the raw synonym —
            // otherwise an aliased emission records a phantom rejection (drop is not in commandSheet).
            return CommandExecutor.resolveName(name.toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return null;
        }
    }

    /** Exact model-route receipt key: trim the outer envelope and add the executor prefix only. */
    static String canonicalModelCommand(String command, CommandExecutor cmdExecutor) {
        if (command == null || cmdExecutor == null) {
            return "";
        }
        String trimmed = command.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return cmdExecutor.isClientCommand(trimmed)
                ? trimmed
                : cmdExecutor.getCommandPrefix() + trimmed;
    }

    /**
     * Classifies state-changing and indefinite commands across the whole semicolon line before any
     * segment can execute. Persistent aliases and transient follow are all standalone by contract.
     */
    static StateCommandShape classifyStateCommandLine(String commandWithPrefix, String commandPrefix) {
        if (commandWithPrefix == null || commandWithPrefix.isBlank()) {
            return StateCommandShape.NO_RESTRICTED_COMMAND;
        }
        boolean hasSemicolon = commandWithPrefix.indexOf(';') >= 0;
        boolean containsRestricted = commandIds(commandWithPrefix, commandPrefix).stream()
                .anyMatch(AgentSideEffects::isStandaloneStateCommandId);
        if (!containsRestricted) {
            return StateCommandShape.NO_RESTRICTED_COMMAND;
        }
        return hasSemicolon
                ? StateCommandShape.MIXED_RESTRICTED_COMMAND
                : StateCommandShape.SOLE_RESTRICTED_COMMAND;
    }

    /** The registered ids of all commands of a line, without prefixes and with silent synonyms resolved. */
    private static java.util.List<String> commandIds(String commandWithPrefix, String commandPrefix) {
        String prefix = commandPrefix == null ? "" : commandPrefix;
        String line = commandWithPrefix;
        if (!prefix.isEmpty() && line.startsWith(prefix)) {
            line = line.substring(prefix.length());
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (String rawPart : line.split(";", -1)) {
            String part = rawPart.trim();
            if (!prefix.isEmpty() && part.startsWith(prefix)) {
                part = part.substring(prefix.length()).trim();
            }
            if (part.isEmpty()) {
                continue;
            }
            int space = part.indexOf(' ');
            ids.add(CommandExecutor.resolveName(
                    (space < 0 ? part : part.substring(0, space)).toLowerCase(Locale.ROOT)));
        }
        return ids;
    }

    /**
     * Round 6 (A1 review): whether a line has an {@code attack} on a mob, that is on a name that is no online player. Her
     * other own commands do not fight mobs on purpose: {@code hero} is a player's command, DEFENDER obeys the switch.
     */
    static boolean attacksAMob(String commandWithPrefix, String commandPrefix, PlayerEngineController mod) {
        String line = commandWithPrefix.startsWith(commandPrefix) ? commandWithPrefix.substring(commandPrefix.length())
                : commandWithPrefix;
        for (String part : line.split(";")) {
            String[] words = part.strip().replaceFirst("^@", "").split("\\s+");
            if (words.length == 0 || !"attack".equals(CommandExecutor.resolveName(words[0].toLowerCase(Locale.ROOT)))) {
                continue;
            }
            var server = mod.getPlayer() == null ? null : mod.getPlayer().getServer();
            boolean player = words.length > 1 && server != null && server.getPlayerList().getPlayerByName(words[1]) != null;
            if (!player) {
                return true;
            }
        }
        return false;
    }

    static boolean containsPlayerOnlyCommand(String commandWithPrefix, String commandPrefix) {
        return commandIds(commandWithPrefix, commandPrefix).stream().anyMatch(AutonomyCommands.PLAYER_ONLY::contains);
    }

    /** {@code follow} is not among them: without a player it is one job of her own, see FollowCommand. */
    static boolean setsLastingState(String commandWithPrefix, String commandPrefix) {
        return commandIds(commandWithPrefix, commandPrefix).stream()
                .anyMatch(id -> "set_default_state".equals(id) || "hero".equals(id) || "set_attack_hostiles".equals(id));
    }

    static boolean isStandaloneStateCommandId(String commandId) {
        return "set_default_state".equals(commandId)
                || "hero".equals(commandId)
                || "follow".equals(commandId);
    }

    private static void rejectMixedStateCommand(
            PlayerEngineController mod,
            boolean tellPlayer,
            Consumer<CommandExecutionStopReason> onStop) {
        MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        if (tellPlayer && server != null && mod.getOwner() instanceof ServerPlayer owner) {
            broadcastChatToPlayer(server,
                    Component.translatable("message.playerengine.agent.mixed_state_commands"), owner);
        }
        completeRejectedMixedStateCommand(onStop);
    }

    /** Package-visible exact terminal exercised without a live server by the self-test. */
    static void completeRejectedMixedStateCommand(Consumer<CommandExecutionStopReason> onStop) {
        java.util.Objects.requireNonNull(onStop, "onStop").accept(
                new CommandExecutionStopReason.Error("state_command", MIXED_STATE_COMMAND_MODEL_ERROR,
                        CommandFailureCode.REJECTED));
    }

    /** Pure provenance gate: direct/user commands never enter this automatic-recovery rejection lane. */
    static boolean shouldRejectProtectedRecoveryMine(
            boolean modelRoute,
            boolean automaticRecovery,
            String commandWithPrefix,
            String commandPrefix) {
        return modelRoute && automaticRecovery
                && containsProtectedRecoveryMine(commandWithPrefix, commandPrefix);
    }

    /** Pure semicolon-safe parser; every segment is inspected before the executor can run any part. */
    static boolean containsProtectedRecoveryMine(String commandWithPrefix, String commandPrefix) {
        if (commandWithPrefix == null || commandWithPrefix.isBlank()) {
            return false;
        }
        String prefix = commandPrefix == null ? "" : commandPrefix;
        String line = commandWithPrefix.trim();
        if (!prefix.isEmpty() && line.startsWith(prefix)) {
            line = line.substring(prefix.length());
        }
        for (String rawPart : line.split(";", -1)) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (!prefix.isEmpty() && part.startsWith(prefix)) {
                part = part.substring(prefix.length()).trim();
            }
            int commandEnd = firstWhitespace(part);
            String commandId = (commandEnd < 0 ? part : part.substring(0, commandEnd))
                    .toLowerCase(Locale.ROOT);
            if (!"mine".equals(CommandExecutor.resolveName(commandId))) {
                continue;
            }
            if (commandEnd < 0) {
                continue;
            }
            String args = part.substring(commandEnd).trim();
            if (args.isEmpty()) {
                continue;
            }
            int blockEnd = firstWhitespace(args);
            String blockId = blockEnd < 0 ? args : args.substring(0, blockEnd);
            if (AutomaticMiningSourcePolicy.isProtectedAutomaticRecoveryMineTarget(blockId)) {
                return true;
            }
        }
        return false;
    }

    private static int firstWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (java.lang.Character.isWhitespace(value.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static void rejectProtectedRecoveryMine(
            PlayerEngineController mod,
            boolean tellPlayer,
            Consumer<CommandExecutionStopReason> onStop) {
        MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        Runnable reject = () -> {
            if (tellPlayer && server != null && mod.getOwner() instanceof ServerPlayer owner) {
                broadcastChatToPlayer(server,
                        Component.translatable("message.playerengine.agent.protected_recovery_mine"), owner);
            }
            completeRejectedProtectedRecoveryMine(onStop);
        };
        // LLM callbacks run on the playerengine-llm-worker. Keep both the player chat and the terminal
        // callback on the server thread, atomically, so no command segment can begin in between them.
        if (server != null && !server.isSameThread()) {
            server.execute(reject);
        } else {
            reject.run();
        }
    }

    /** Package-visible terminal seam for the pure self-test; no command segment has executed. */
    static void completeRejectedProtectedRecoveryMine(Consumer<CommandExecutionStopReason> onStop) {
        java.util.Objects.requireNonNull(onStop, "onStop").accept(
                new CommandExecutionStopReason.Error("mine", PROTECTED_RECOVERY_MINE_MODEL_ERROR,
                        CommandFailureCode.REJECTED));
    }

    /**
     * Builds the short, plain, player-facing retraction for an unknown emitted command name. The
     * model already receives the full enriched executor message ("Command drop does not exist. Did
     * you mean \"give\"?") via the onCommandFinish InfoMessage path; the player gets an
     * audience-tailored line (DESIGN.md §3) rather than that model-oriented string. When the enriched
     * message carries a "Did you mean \"x\"?" suggestion, the player line names it ("trying 'x'");
     * otherwise it degrades to a generic honest retraction. Best-effort: any parse failure falls back
     * to the generic line, never throws.
     */
    private static Component playerCorrectionFor(String commandWithPrefix, CommandExecutor cmdExecutor,
                                              String enrichedMessage) {
        String rawName = rawCommandName(commandWithPrefix, cmdExecutor);
        String suggestion = extractSuggestion(enrichedMessage);
        if (rawName != null && suggestion != null) {
            return Component.translatable("message.playerengine.agent.correction_with_suggestion", rawName, suggestion);
        }
        if (rawName != null) {
            return Component.translatable("message.playerengine.agent.correction_no_suggestion", rawName);
        }
        return Component.translatable("message.playerengine.agent.correction_fallback");
    }

    /** Raw first command name as the model emitted it (no alias resolution — the player hears the
     * word they actually triggered). Null on any parse failure. */
    private static String rawCommandName(String commandWithPrefix, CommandExecutor cmdExecutor) {
        if (commandWithPrefix == null || commandWithPrefix.isBlank()) {
            return null;
        }
        try {
            String line = commandWithPrefix;
            if (cmdExecutor.isClientCommand(line)) {
                line = line.substring(cmdExecutor.getCommandPrefix().length());
            }
            String first = line.split(";")[0].trim();
            if (first.isEmpty()) {
                return null;
            }
            int sp = first.indexOf(' ');
            return (sp == -1 ? first : first.substring(0, sp)).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** Extracts the suggested command from the enriched executor message of the form
     * {@code ... Did you mean "give"?}. Returns null when no suggestion is present. */
    private static String extractSuggestion(String enrichedMessage) {
        if (enrichedMessage == null) {
            return null;
        }
        int idx = enrichedMessage.indexOf("Did you mean \"");
        if (idx < 0) {
            return null;
        }
        int start = idx + "Did you mean \"".length();
        int end = enrichedMessage.indexOf('"', start);
        if (end <= start) {
            return null;
        }
        return enrichedMessage.substring(start, end);
    }

    public static void teleportOwnerTo(AgentConversationData data){
        Player owner = data.getMod().getOwner();
        LivingEntity entity = data.getEntity();

        double x = entity.getX() + 0.5;
        double y = entity.getY() + 0.5;
        double z = entity.getZ() + 0.5;

        owner.teleportTo(x, y, z);
    }

}
