package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticGoalRequest;
import com.player2.playerengine.agentic.AgenticPlanExecutor;
import com.player2.playerengine.agentic.AgenticPlannerOutcome;
import com.player2.playerengine.agentic.AgenticPlannerService;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.GoalText;
import com.player2.playerengine.commands.base.RestOfLineArg;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

public class AgenticCommand extends Command {

    public AgenticCommand() throws CommandException {
        super(
                AgenticSchemas.PLANNER_COMMAND_ID,
                "Plan and run bounded multi-step goals (gather drops, resolve storage chest). "
                        + "Use direct commands like pickup_drops for simple actions.",
                new RestOfLineArg("goal"));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        GoalText goal = parser.get(GoalText.class);
        UUID ownerUuid = mod.getOwner() != null ? mod.getOwner().getUUID() : null;
        UUID botUuid = mod.getEntity().getUUID();
        AgenticGoalRequest request = new AgenticGoalRequest(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                ownerUuid,
                botUuid,
                goal.text(),
                "command",
                System.currentTimeMillis());

        // Issue C fix: the Player2 PLANNING HTTP round-trip (8-17s) must NOT block the server thread
        // (command call() runs on the server command-dispatch thread). Run planning off-thread; the
        // callback below is marshalled back onto the server thread by planAsync before it runs, so plan
        // acceptance, executor start, and the finishWithNote/finishWithError callbacks all execute on
        // the server thread exactly as before. The callback fires exactly once.
        RetrievalTurnHandoff inheritedRetrievalHandoff = mod.consumeAgenticRetrievalHandoff();
        AtomicBoolean playerRetrievalStatusReported = new AtomicBoolean();
        AtomicBoolean durableModelRetrievalStatusReported = new AtomicBoolean();
        AgenticPlannerService.planAsync(mod, request, inheritedRetrievalHandoff, outcome -> {
            if (playerRetrievalStatusReported.compareAndSet(false, true)) {
                reportRetrievalFallbackToPlayer(mod, outcome);
            }
            String retrievalModelStatus = outcome.retrievalStatusForModel();
            if (!outcome.hasExecutablePlan()) {
                String base = outcome.failureMessage() != null
                        ? outcome.failureMessage()
                        : "I could not make a safe plan for that yet.";
                String detail = "";
                if (outcome.validation() != null && outcome.validation().errors() != null
                        && !outcome.validation().errors().isEmpty()) {
                    detail = " (" + String.join(", ", outcome.validation().errors()) + ")";
                }
                this.finishWithError(appendRetrievalStatus(base + detail, retrievalModelStatus));
                return;
            }

            mod.log("Agentic plan: " + outcome.validation().sanitizedPlan().goalSummary()
                    + " (source=" + outcome.planningSource() + ")");
            AgenticPlanExecutor.start(
                    request,
                    outcome.validation().sanitizedPlan(),
                    mod,
                    outcome.planningSource(),
                    (success, message, route) -> {
                        if (route == AgenticPlanExecutor.CompletionRoute.DURABLE_OUTBOX) {
                            String durableStatus = modelStatusForTerminal(
                                    route, message, retrievalModelStatus,
                                    durableModelRetrievalStatusReported);
                            if (!durableStatus.isBlank()) {
                                AiConversationFeedback.enqueueInfo(mod, durableStatus);
                            }
                            this.finishDurablyReported(success);
                        } else if (success) {
                            this.finishWithNote(modelStatusForTerminal(
                                    route, message, retrievalModelStatus,
                                    durableModelRetrievalStatusReported));
                        } else {
                            String failure = message != null && !message.isBlank()
                                    ? message : "Agentic goal could not be completed.";
                            this.finishWithError(modelStatusForTerminal(
                                    route, failure, retrievalModelStatus,
                                    durableModelRetrievalStatusReported));
                        }
                    });
        });
    }

    static void reportRetrievalFallbackToPlayer(
            PlayerEngineController mod, AgenticPlannerOutcome outcome) {
        if (mod == null || !shouldReportRetrievalFallbackToPlayer(outcome)) return;
        String reason = outcome.boundedRetrievalFailureReason();
        if (!(mod.getOwner() instanceof ServerPlayer owner)
                || owner.getServer() == null) return;
        String requested = outcome.retrievalSnapshot().resolvedPreferenceLocale();
        Component message;
        if (outcome.retrievalSubmissionBlocked()) {
            message = Component.translatable(
                    "message.playerengine.command_locale.retrieval_blocked", requested, reason);
        } else if (RetrievalFailureReason.KILL_SWITCH_ENGLISH.code().equals(reason)) {
            message = Component.translatable("message.playerengine.command_locale.kill_switch", requested);
        } else {
            message = Component.translatable(
                    "message.playerengine.command_locale.pack_fallback", requested, reason);
        }
        AgentSideEffects.broadcastChatToPlayer(owner.getServer(), message, owner);
    }

    static boolean shouldReportRetrievalFallbackToPlayer(AgenticPlannerOutcome outcome) {
        if (outcome == null || !outcome.hasRetrievalDegradation()
                || outcome.retrievalFollowsMinecraft() || outcome.retrievalSnapshot() == null) return false;
        String reason = outcome.boundedRetrievalFailureReason();
        String frozenReason = outcome.retrievalSnapshot().packStatusReason();
        return !isMinecraftOrInvalidLocaleReason(reason)
                && !isMinecraftOrInvalidLocaleReason(frozenReason);
    }

    private static boolean isMinecraftOrInvalidLocaleReason(String reason) {
        return RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code().equals(reason)
                || RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code().equals(reason);
    }

    static String appendRetrievalStatus(String message, String retrievalStatus) {
        String base = message == null ? "" : message.trim();
        String status = retrievalStatus == null ? "" : retrievalStatus.trim();
        if (status.isEmpty() || base.contains(status)) return base;
        return base.isEmpty() ? status : base + " " + status;
    }

    static String modelStatusForTerminal(
            AgenticPlanExecutor.CompletionRoute route,
            String message,
            String retrievalStatus,
            AtomicBoolean durableGate) {
        if (route == AgenticPlanExecutor.CompletionRoute.DURABLE_OUTBOX) {
            String status = retrievalStatus == null ? "" : retrievalStatus.trim();
            return status.isEmpty() || durableGate == null
                    || !durableGate.compareAndSet(false, true) ? "" : status;
        }
        return appendRetrievalStatus(message, retrievalStatus);
    }
}
