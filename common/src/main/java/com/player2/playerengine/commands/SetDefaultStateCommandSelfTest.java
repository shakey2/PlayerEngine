package com.player2.playerengine.commands;

import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult;
import com.player2.playerengine.state.CompanionDefaultStateView;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Pure command-boundary and bounded-feedback checks for persistent default-state commands. */
public final class SetDefaultStateCommandSelfTest {
    private SetDefaultStateCommandSelfTest() {
    }

    public static void runAll() {
        enumParsingIsCaseInsensitiveAndClosed();
        modelStatusVocabularyIsBounded();
        followOwnerAliasIsExactAndStable();
        activeAndDeferredResultsUseTruthfulTerminalKinds();
        controlledRejectionReasonsAreExplicitAndClosed();
        testHeroTransitionFeedbackMappings();
        testFailedRetryFeedbackCompletesExactlyOnce();
        rejectionAndEveryModelStringStayBounded();
        BodyLanguageCommandSelfTest.runAll();
    }

    private static void enumParsingIsCaseInsensitiveAndClosed() {
        require(SetDefaultStateCommand.parseDesiredState(" idle ").orElseThrow()
                        == CompanionDefaultState.IDLE,
                "IDLE parses case-insensitively");
        require(SetDefaultStateCommand.parseDesiredState("Hero").orElseThrow()
                        == CompanionDefaultState.HERO,
                "HERO parses case-insensitively");
        require(SetDefaultStateCommand.parseDesiredState("follow_owner").orElseThrow()
                        == CompanionDefaultState.FOLLOW_OWNER,
                "FOLLOW_OWNER parses case-insensitively");
        require(SetDefaultStateCommand.parseDesiredState(null).isEmpty(),
                "null state is invalid at the command boundary");
        require(SetDefaultStateCommand.parseDesiredState("").isEmpty(),
                "blank state is invalid at the command boundary");
        require(SetDefaultStateCommand.parseDesiredState("FOLLOW_STEVE").isEmpty(),
                "the state vocabulary is closed");
    }

    private static void activeAndDeferredResultsUseTruthfulTerminalKinds() {
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.SAVED_ACTIVE,
                        CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.ACTIVE_HERO)
                        .terminalKind() == SetDefaultStateCommand.TerminalKind.INFO,
                "an active saved state is informational success");
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.UNCHANGED,
                        CompanionDefaultState.FOLLOW_OWNER,
                        CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER)
                        .terminalKind() == SetDefaultStateCommand.TerminalKind.INFO,
                "an already-active unchanged state is informational success");
        SetDefaultStateCommand.TransitionFeedback deferred = feedback(
                CompanionDefaultStateTransitionResult.Outcome.SAVED_DEFERRED,
                CompanionDefaultState.HERO,
                CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND);
        require(deferred.terminalKind() == SetDefaultStateCommand.TerminalKind.NOTE
                        && deferred.modelText().contains("DEFERRED_FOREGROUND"),
                "saved-but-deferred must name only the bounded observed token");
        SetDefaultStateCommand.TransitionFeedback preempted = feedback(
                CompanionDefaultStateTransitionResult.Outcome.SAVED_ACTIVE,
                CompanionDefaultState.HERO,
                CompanionDefaultExecutionStatus.PREEMPTED_SAFETY);
        require(preempted.terminalKind() == SetDefaultStateCommand.TerminalKind.NOTE
                        && preempted.modelText().contains("PREEMPTED_SAFETY"),
                "an accepted saved state preempted by safety must not be claimed active");
        SetDefaultStateCommand.TransitionFeedback waiting = feedback(
                CompanionDefaultStateTransitionResult.Outcome.UNCHANGED,
                CompanionDefaultState.FOLLOW_OWNER,
                CompanionDefaultExecutionStatus.WAITING_FOR_OWNER);
        require(waiting.terminalKind() == SetDefaultStateCommand.TerminalKind.NOTE
                        && waiting.modelText().contains("WAITING_FOR_OWNER"),
                "unchanged but inactive must remain a truthful note");
    }

    private static void modelStatusVocabularyIsBounded() {
        require(CompanionDefaultState.values().length == 3,
                "desired default-state model status has exactly three values");
        require(CompanionDefaultExecutionStatus.values().length == 12,
                "observed default-state model status has the frozen finite vocabulary");
        for (CompanionDefaultState state : CompanionDefaultState.values()) {
            require(state.name().length() <= 16 && state.name().matches("[A-Z_]+"),
                    "desired state status token must be bounded and canonical");
        }
        for (CompanionDefaultExecutionStatus status : CompanionDefaultExecutionStatus.values()) {
            require(status.name().length() <= 24 && status.name().matches("[A-Z_]+"),
                    "observed execution status token must be bounded and canonical");
        }
    }

    private static void followOwnerAliasIsExactAndStable() {
        require(FollowCommand.classifyFollowIntent(null, null)
                        == FollowCommand.FollowIntent.PERSIST_OWNER,
                "bare follow resolves through stable owner identity, not the prompting player");
        require(FollowCommand.classifyFollowIntent("OwnerName", "OwnerName")
                        == FollowCommand.FollowIntent.PERSIST_OWNER,
                "the exact owner name is a persistent FOLLOW_OWNER alias");
        require(FollowCommand.classifyFollowIntent("ownername", "OwnerName")
                        == FollowCommand.FollowIntent.TRANSIENT_NON_OWNER,
                "owner-name matching is exact at the command boundary");
        require(FollowCommand.classifyFollowIntent("OtherPlayer", "OwnerName")
                        == FollowCommand.FollowIntent.TRANSIENT_NON_OWNER,
                "a non-owner remains the existing transient foreground follow");
        require(FollowCommand.classifyFollowIntent("Someone", null)
                        == FollowCommand.FollowIntent.REJECT_MISSING_OWNER_IDENTITY,
                "a named follow cannot guess owner identity when the owner name is unavailable");
    }

    private static void rejectionAndEveryModelStringStayBounded() {
        for (CompanionDefaultStateTransitionResult.Outcome outcome
                : CompanionDefaultStateTransitionResult.Outcome.values()) {
            for (CompanionDefaultState state : CompanionDefaultState.values()) {
                for (CompanionDefaultExecutionStatus status : CompanionDefaultExecutionStatus.values()) {
                    SetDefaultStateCommand.TransitionFeedback feedback = feedback(outcome, state, status);
                    require(feedback.modelText().length()
                                    <= SetDefaultStateCommand.MAX_MODEL_FEEDBACK_CHARS,
                            "model feedback must remain fixed and bounded");
                    require(!feedback.modelText().contains("Exception")
                                    && !feedback.modelText().contains(".log")
                                    && !feedback.modelText().contains("Throwable"),
                            "model feedback must not contain diagnostic/log vocabulary");
                }
            }
        }
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        CompanionDefaultState.IDLE, CompanionDefaultExecutionStatus.APPLY_FAILED)
                        .terminalKind() == SetDefaultStateCommand.TerminalKind.ERROR,
                "rejected transition must use the error terminal");
    }

    private static void controlledRejectionReasonsAreExplicitAndClosed() {
        SetDefaultStateCommand.TransitionFeedback saveFailed = feedback(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                CompanionDefaultState.HERO,
                CompanionDefaultExecutionStatus.ACTIVE_IDLE,
                Optional.of("SAVE_FAILED"));
        require(saveFailed.modelText().equals("default state could not be saved")
                        && !saveFailed.modelText().contains("ACTIVE_IDLE"),
                "save failure must be explicit and must not report only the prior active status");

        String untrustedReason = "UNKNOWN_UNBOUNDED_EXTERNAL_DIAGNOSTIC_SECRET";
        SetDefaultStateCommand.TransitionFeedback unknown = feedback(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                CompanionDefaultState.HERO,
                CompanionDefaultExecutionStatus.ACTIVE_IDLE,
                Optional.of(untrustedReason));
        require(unknown.modelText().equals("default state transition was rejected")
                        && !unknown.modelText().contains(untrustedReason),
                "unknown controlled-reason text must collapse to a fixed generic rejection");

        require(feedback(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        CompanionDefaultState.IDLE, CompanionDefaultExecutionStatus.STOPPED,
                        Optional.of("NEWER_SCHEMA")).modelText()
                        .equals("default state data uses a newer schema"),
                "newer-schema rejection must be explicit");
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.STALE_REVISION,
                        CompanionDefaultState.IDLE, CompanionDefaultExecutionStatus.ACTIVE_IDLE,
                        Optional.empty()).modelText()
                        .equals("default state transition was stale"),
                "stale outcome must be explicit without relying on a reason token");
    }

    public static void testHeroTransitionFeedbackMappings() {
        SetDefaultStateCommand.TransitionFeedback pending = feedback(
                CompanionDefaultStateTransitionResult.Outcome.SAVED_APPLY_PENDING,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_PENDING,
                Optional.of("HERO_ANCHOR_PENDING"));
        require(pending.terminalKind() == SetDefaultStateCommand.TerminalKind.NOTE
                        && pending.playerKey().equals("message.playerengine.default_state.runtime.hero_anchor_pending"),
                "pending HERO transition must be a localized note");
        SetDefaultStateCommand.TransitionFeedback invalid = feedback(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                Optional.of("HERO_ANCHOR_INVALID"));
        require(invalid.terminalKind() == SetDefaultStateCommand.TerminalKind.ERROR
                        && invalid.playerKey().equals("message.playerengine.default_state.hero_anchor_invalid"),
                "invalid HERO anchor must be a localized error");
        SetDefaultStateCommand.TransitionFeedback queued = feedback(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_PENDING,
                Optional.of("WRONG_THREAD_RETRY_QUEUED"));
        require(queued.terminalKind() == SetDefaultStateCommand.TerminalKind.NOTE
                        && queued.playerKey().equals("message.playerengine.default_state.retry_queued"),
                "wrong-thread transition must be a queued note");
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                        Optional.of("REVISION_EXHAUSTED")).playerKey()
                        .equals("message.playerengine.default_state.revision_exhausted"),
                "revision exhaustion must be a localized error");
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                        Optional.of("REVISION_EXHAUSTED")).modelText()
                        .equals("The default-state change was rejected because its persistence revision was exhausted."),
                "revision exhaustion model wording drifted");
        require(com.player2.playerengine.state.DefaultStateRuntimeEvent.REVISION_EXHAUSTED.modelNote()
                        .equals("The default-state change was rejected because its persistence revision was exhausted."),
                "revision exhaustion runtime-event wording drifted");
        require(com.player2.playerengine.state.DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED.modelNote()
                        .equals("The queued default-state change failed with a controlled outcome."),
                "queued retry failure model wording drifted");
        require(feedback(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                        Optional.of("POLICY_REVISION_CONFLICT")).modelText()
                        .equals("default state application conflicted at an equal revision"),
                "equal-revision policy conflicts must stay explicit and bounded");
    }

    private static void testFailedRetryFeedbackCompletesExactlyOnce() {
        CompanionDefaultStateView view = CompanionDefaultStateView.unloaded(
                CompanionDefaultState.HERO, 4L);
        CompanionDefaultStateTransitionResult queued = new CompanionDefaultStateTransitionResult(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED, UUID.randomUUID(), 4L, 4L,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_PENDING,
                Optional.of("WRONG_THREAD_RETRY_QUEUED"), view);
        CompanionDefaultStateTransitionResult failed = new CompanionDefaultStateTransitionResult(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED, UUID.randomUUID(), 4L, 4L,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                Optional.of("WRONG_THREAD_RETRY_FAILED"), view);
        require(queued.isDeferredRetryDisposition() && !failed.isDeferredRetryDisposition()
                        && failed.isRetryDisposition(),
                "only required/queued retries may defer command feedback");

        AtomicReference<String> queuedNote = new AtomicReference<>();
        AtomicInteger otherEnds = new AtomicInteger();
        SetDefaultStateCommand.applyTransition(null, CompanionDefaultState.HERO, "selftest",
                (desired, source, actionId) -> queued,
                request -> {
                    otherEnds.incrementAndGet();
                    return true;
                },
                ignored -> otherEnds.incrementAndGet(),
                note -> require(queuedNote.compareAndSet(null, note), "a queued retry must finish the command once"),
                ignored -> otherEnds.incrementAndGet());
        require("the change was queued".equals(queuedNote.get()) && otherEnds.get() == 0,
                "a queued retry must finish the command with its note and leave the outcome to the retry owner");

        AtomicInteger invocations = new AtomicInteger();
        AtomicInteger playerLines = new AtomicInteger();
        AtomicInteger infos = new AtomicInteger();
        AtomicInteger notes = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicReference<SetDefaultStateCommand.PlayerFeedbackRequest> delivery = new AtomicReference<>();
        AtomicReference<String> modelText = new AtomicReference<>();
        SetDefaultStateCommand.TransitionFeedback failedFeedback = feedback(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                Optional.of("WRONG_THREAD_RETRY_FAILED"));
        require(failedFeedback.playerKey().equals(
                        "message.playerengine.default_state.runtime.retry_failed")
                        && failedFeedback.modelText().equals(
                        "The queued default-state change failed with a controlled outcome."),
                "terminal retry failure did not map to the frozen player key/model note");
        SetDefaultStateCommand.applyTransition(null, CompanionDefaultState.HERO, "selftest",
                (desired, source, actionId) -> {
                    invocations.incrementAndGet();
                    return failed;
                },
                request -> {
                    delivery.set(request);
                    playerLines.incrementAndGet();
                    return true;
                },
                ignored -> infos.incrementAndGet(),
                ignored -> notes.incrementAndGet(),
                ignored -> {
                    modelText.set(ignored);
                    errors.incrementAndGet();
                });
        require(invocations.get() == 1 && playerLines.get() == 1 && errors.get() == 1
                        && infos.get() == 0 && notes.get() == 0
                        && delivery.get().boundary() == SetDefaultStateCommand.PlayerFeedbackBoundary.SERVER_THREAD_OR_QUEUED
                        && delivery.get().translationKey().equals(
                        "message.playerengine.default_state.runtime.retry_failed")
                        && modelText.get().equals(
                        "The queued default-state change failed with a controlled outcome."),
                "terminal WRONG_THREAD_RETRY_FAILED feedback violated ownership/key/model exactly-once contract");
    }

    private static SetDefaultStateCommand.TransitionFeedback feedback(
            CompanionDefaultStateTransitionResult.Outcome outcome,
            CompanionDefaultState state,
            CompanionDefaultExecutionStatus status) {
        return feedback(outcome, state, status, Optional.empty());
    }

    private static SetDefaultStateCommand.TransitionFeedback feedback(
            CompanionDefaultStateTransitionResult.Outcome outcome,
            CompanionDefaultState state,
            CompanionDefaultExecutionStatus status,
            Optional<String> controlledReasonToken) {
        return SetDefaultStateCommand.feedbackFor(
                outcome, state, status, controlledReasonToken);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
