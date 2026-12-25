package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Model command for a durable, non-foreground companion baseline transition. */
public final class SetDefaultStateCommand extends Command {
    static final int MAX_MODEL_FEEDBACK_CHARS = 128;
    static final String RETRY_QUEUED_MODEL_NOTE = "the change was queued";

    enum TerminalKind {
        INFO,
        NOTE,
        ERROR
    }

    record TransitionFeedback(TerminalKind terminalKind, String playerKey, String modelText) {
    }

    @FunctionalInterface
    interface TransitionInvoker {
        CompanionDefaultStateTransitionResult invoke(CompanionDefaultState desired,
                                                     String sourceToken, UUID actionId);
    }

    @FunctionalInterface
    interface PlayerFeedbackSink {
        /** Queues/delivers only through the owning server-thread boundary. */
        boolean sendOnServerThread(PlayerFeedbackRequest request);
    }

    enum PlayerFeedbackBoundary {
        SERVER_THREAD_OR_QUEUED
    }

    record PlayerFeedbackRequest(String translationKey, Object[] args,
                                 PlayerFeedbackBoundary boundary) {
        PlayerFeedbackRequest {
            Objects.requireNonNull(translationKey, "translationKey");
            args = args == null ? new Object[0] : args.clone();
            boundary = Objects.requireNonNull(boundary, "boundary");
        }
    }

    public SetDefaultStateCommand() throws CommandException {
        super("set_default_state",
                "Set the state between jobs: IDLE, HERO, or FOLLOW_OWNER, without stopping a job a player asked for",
                new Arg<>(String.class, "state", null, 0));
    }

    @Override
    protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
        Optional<CompanionDefaultState> desired = parseDesiredState(parser.get(String.class));
        if (desired.isEmpty()) {
            broadcast(mod, "message.playerengine.default_state.invalid");
            this.finishWithError("default state must be IDLE, HERO, or FOLLOW_OWNER",
                    CommandFailureCode.INVALID_ARGUMENT);
            return;
        }
        applyTransition(mod, desired.get(), "model.set_default_state",
                this::finishWithInfo, this::finishWithNote, this::finishWithError);
    }

    static Optional<CompanionDefaultState> parseDesiredState(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(CompanionDefaultState.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    static void applyTransition(
            PlayerEngineController mod,
            CompanionDefaultState desired,
            String sourceToken,
            Consumer<String> finishWithInfo,
            Consumer<String> finishWithNote,
            Consumer<String> finishWithError) {
        // Round 6 (A1 review): the last thing the player said wins; a new guard order means "fight" again.
        if (desired == CompanionDefaultState.HERO) {
            mod.setAttackHostiles(true);
        }
        if (mod.isAutonomyOn()) {
            applyOrder(mod, desired, finishWithInfo, finishWithNote, finishWithError);
            return;
        }
        applyTransition(mod, desired, sourceToken, mod::transitionDefaultState,
                request -> mod.queuePlayerFeedbackOnServerThread(
                        request.translationKey(), request.args()),
                finishWithInfo, finishWithNote, finishWithError);
    }

    /**
     * With autonomous mode on, the state is an order: it is not saved as the default state, and it ends with the
     * player's next job. A running job a player asked for is finished first; a job the companion chose itself is
     * cancelled at once (owner decision 2026-12-24, playtest 3).
     */
    private static void applyOrder(
            PlayerEngineController mod,
            CompanionDefaultState desired,
            Consumer<String> finishWithInfo,
            Consumer<String> finishWithNote,
            Consumer<String> finishWithError) {
        CompanionDefaultStateTransitionResult result = mod.giveAutonomyOrder(desired);
        if (result.outcome() == CompanionDefaultStateTransitionResult.Outcome.REJECTED) {
            TransitionFeedback feedback = feedbackFor(result.outcome(), desired, result.executionStatus(),
                    result.controlledReasonToken());
            broadcast(mod, feedback.playerKey(), desired.name());
            finishWithError.accept(feedback.modelText());
            return;
        }
        // Not inside giveAutonomyOrder: the callback of the cancelled job takes the lock of the conversation.
        AutonomyPulse pulse = mod.currentAutonomyPulse();
        AutonomyRun own = pulse == null ? AutonomyRun.NONE : pulse.takeJobToCancel();
        if (own != AutonomyRun.NONE) {
            // A cancel, not an unexpected stop: recorded first, so the owner gets no red "stopped unexpectedly" line.
            if (mod.getStepExecutorAdapter() instanceof com.player2.playerengine.executor.TaskStepExecutorAdapter adapter) {
                adapter.armPendingChainCancel(com.player2.playerengine.executor.StopReason.CANCELLED_OPERATOR);
            }
            AutonomyRun.inScope(own, () -> mod.getUserTaskChain().cancel(mod));
        }
        boolean waits = mod.getUserTaskChain().hasActiveJob();
        boolean unsaved = result.controlledReasonToken().filter("SAVE_FAILED"::equals).isPresent();
        String name = mod.getAIPersistantData().getCharacter().shortName();
        broadcast(mod, waits ? "message.playerengine.autonomy.order_waiting" : switch (desired) {
            case IDLE -> "message.playerengine.autonomy.order_idle";
            case HERO -> "message.playerengine.autonomy.order_hero";
            case FOLLOW_OWNER -> "message.playerengine.autonomy.order_follow_owner";
        }, name);
        if (unsaved) {
            broadcast(mod, "message.playerengine.autonomy.order_not_saved", name);
        }
        String note = waits ? "order " + desired.name() + " is set; the running job is finished first"
                : "order " + desired.name() + " is active";
        if (unsaved) {
            note += "; it could not be saved, so it ends when the owner leaves or the server stops";
        }
        (waits || unsaved ? finishWithNote : finishWithInfo).accept(note);
    }

    /** Package-visible seam keeps retry ownership production-identical while tests count each sink. */
    static void applyTransition(
            PlayerEngineController mod,
            CompanionDefaultState desired,
            String sourceToken,
            TransitionInvoker invoker,
            PlayerFeedbackSink playerSink,
            Consumer<String> finishWithInfo,
            Consumer<String> finishWithNote,
            Consumer<String> finishWithError) {
        CompanionDefaultStateTransitionResult result;
        try {
            result = invoker.invoke(desired, sourceToken, UUID.randomUUID());
        } catch (RuntimeException transitionFailure) {
            playerSink.sendOnServerThread(new PlayerFeedbackRequest(
                    "message.playerengine.default_state.rejected", new Object[] {desired.name()},
                    PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED));
            finishWithError.accept("default state transition was rejected");
            return;
        }
        if (result == null) {
            playerSink.sendOnServerThread(new PlayerFeedbackRequest(
                    "message.playerengine.default_state.rejected", new Object[] {desired.name()},
                    PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED));
            finishWithError.accept("default state transition was rejected");
            return;
        }
        // REQUIRED/QUEUED results only end the command here; the controller-owned retry closure
        // reports the outcome to both audiences. A terminal retry failure is delivered once through the bounded
        // server-thread player boundary below and its exact model note.
        if (result.isDeferredRetryDisposition()) {
            finishWithNote.accept(RETRY_QUEUED_MODEL_NOTE);
            return;
        }

        TransitionFeedback feedback = feedbackFor(
                result.outcome(), desired, result.executionStatus(),
                result.controlledReasonToken());
        switch (feedback.terminalKind()) {
            case INFO -> {
                playerSink.sendOnServerThread(new PlayerFeedbackRequest(feedback.playerKey(),
                        new Object[] {desired.name(), result.executionStatus().name()},
                        PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED));
                finishWithInfo.accept(feedback.modelText());
            }
            case NOTE -> {
                playerSink.sendOnServerThread(new PlayerFeedbackRequest(feedback.playerKey(),
                        new Object[] {desired.name(), result.executionStatus().name()},
                        PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED));
                finishWithNote.accept(feedback.modelText());
            }
            case ERROR -> {
                playerSink.sendOnServerThread(new PlayerFeedbackRequest(feedback.playerKey(),
                        new Object[] {desired.name()}, PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED));
                finishWithError.accept(feedback.modelText());
            }
        }
    }

    static TransitionFeedback feedbackFor(
            CompanionDefaultStateTransitionResult.Outcome outcome,
            CompanionDefaultState desired,
            CompanionDefaultExecutionStatus status,
            Optional<String> controlledReasonToken) {
        if (outcome == null || desired == null || status == null) {
            return new TransitionFeedback(TerminalKind.ERROR,
                    "message.playerengine.default_state.rejected",
                    "default state transition was rejected");
        }
        String reason = controlledReasonToken == null ? "" : controlledReasonToken.orElse("");
        if (reason.equals("WRONG_THREAD_RETRY_FAILED")) {
            return new TransitionFeedback(TerminalKind.ERROR,
                    DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED.playerTranslationKey(),
                    DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED.modelNote());
        }
        if (reason.equals("WRONG_THREAD_RETRY_QUEUED")
                || reason.equals("WRONG_THREAD_RETRY_REQUIRED")) {
            return new TransitionFeedback(TerminalKind.NOTE,
                    "message.playerengine.default_state.retry_queued",
                    "The default-state change was queued for safe server-thread application.");
        }
        if (outcome == CompanionDefaultStateTransitionResult.Outcome.REJECTED
                || outcome == CompanionDefaultStateTransitionResult.Outcome.STALE_REVISION) {
            String key = switch (reason) {
                case "HERO_ANCHOR_INVALID" -> "message.playerengine.default_state.hero_anchor_invalid";
                case "REVISION_EXHAUSTED" -> "message.playerengine.default_state.revision_exhausted";
                default -> "message.playerengine.default_state.rejected";
            };
            return new TransitionFeedback(TerminalKind.ERROR,
                    key,
                    controlledRejectionPhrase(outcome, controlledReasonToken));
        }
        if (reason.equals("HERO_ANCHOR_PENDING") || reason.equals("HERO_PENDING_SAVE_RETRY")) {
            return new TransitionFeedback(TerminalKind.NOTE,
                    reason.equals("HERO_PENDING_SAVE_RETRY")
                            ? "message.playerengine.default_state.runtime.hero_anchor_retry"
                            : "message.playerengine.default_state.runtime.hero_anchor_pending",
                    reason.equals("HERO_PENDING_SAVE_RETRY")
                            ? "Default-state Hero's guard anchor is still pending because saving it failed; a bounded retry is scheduled."
                            : "Default-state Hero is saved but its guard anchor is pending a canonical body.");
        }
        if (reason.equals("LIVE_APPLY_FAILED") || reason.equals("LIVE_APPLY_PENDING")) {
            return new TransitionFeedback(TerminalKind.NOTE,
                    "message.playerengine.default_state.saved_deferred",
                    "default-state policy is saved; live application is pending a bounded retry");
        }
        if (isActiveFor(desired, status)) {
            return new TransitionFeedback(TerminalKind.INFO,
                    "message.playerengine.default_state.active",
                    "default state " + desired.name() + " is active");
        }
        return new TransitionFeedback(TerminalKind.NOTE,
                "message.playerengine.default_state.saved_deferred",
                "default state " + desired.name() + " is saved; execution status is " + status.name());
    }

    /**
     * Closed translation from controller-owned reason tokens into fixed model feedback. Unknown reason
     * text is deliberately discarded so diagnostics, paths, or other unbounded content cannot cross the
     * model-egress boundary.
     */
    private static String controlledRejectionPhrase(
            CompanionDefaultStateTransitionResult.Outcome outcome,
            Optional<String> controlledReasonToken) {
        if (outcome == CompanionDefaultStateTransitionResult.Outcome.STALE_REVISION) {
            return "default state transition was stale";
        }
        String token = controlledReasonToken == null ? "" : controlledReasonToken.orElse("");
        return switch (token) {
            case "SAVE_FAILED", "MIGRATION_SAVE_FAILED" ->
                    "default state could not be saved";
            case "NEWER_SCHEMA" ->
                    "default state data uses a newer schema";
            case "NO_CANONICAL_BINDING" ->
                    "companion has no canonical default-state binding";
            case "SERVICE_CLOSED" ->
                    "default state service is closed";
            case "BINDING_MISMATCH", "BINDING_PRESENT", "IDENTITY_CONFLICT" ->
                    "companion default-state identity or binding conflicted";
            case "STALE_REVISION" ->
                    "default state transition was stale";
            case "HERO_ANCHOR_INVALID" ->
                    "Default-state Hero was rejected because the live guard anchor was invalid.";
            case "REVISION_EXHAUSTED" ->
                    "The default-state change was rejected because its persistence revision was exhausted.";
            case "POLICY_REVISION_CONFLICT" ->
                    "default state application conflicted at an equal revision";
            default ->
                    "default state transition was rejected";
        };
    }

    private static boolean isActiveFor(
            CompanionDefaultState desired,
            CompanionDefaultExecutionStatus status) {
        return switch (desired) {
            case IDLE -> status == CompanionDefaultExecutionStatus.ACTIVE_IDLE;
            case HERO -> status == CompanionDefaultExecutionStatus.ACTIVE_HERO;
            case FOLLOW_OWNER -> status == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER;
        };
    }

    static void rejectUnavailableOwner(
            PlayerEngineController mod,
            Consumer<String> finishWithError) {
        broadcast(mod, "message.playerengine.default_state.owner_unavailable");
        finishWithError.accept("the stable owner identity is unavailable");
    }

    private static void broadcast(PlayerEngineController mod, String key, Object... args) {
        MinecraftServer server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        if (server == null) {
            return;
        }
        UUID stableOwnerUuid = mod.getCompanionOwnerUuid();
        ServerPlayer owner = stableOwnerUuid == null
                ? null
                : server.getPlayerList().getPlayer(stableOwnerUuid);
        if (owner == null && mod.getOwner() instanceof ServerPlayer liveOwner
                && (stableOwnerUuid == null || stableOwnerUuid.equals(liveOwner.getUUID()))) {
            owner = liveOwner;
        }
        if (owner != null) {
            AgentSideEffects.broadcastChatToPlayer(server, Component.translatable(key, args), owner);
        }
    }
}
