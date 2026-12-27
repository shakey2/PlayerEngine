package com.player2.playerengine.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.autonomy.AutonomyHold;
import com.player2.playerengine.autonomy.AutonomyOrder;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.behavior.IPathingBehavior;
import com.player2.playerengine.automaton.api.utils.IEntityContext;
import com.player2.playerengine.automaton.api.utils.IInputOverrideHandler;
import com.player2.playerengine.chains.DefaultStateChain;
import com.player2.playerengine.chains.UserTaskChain;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.state.DefaultStateExecutor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Real controller/runner/chain/service lifecycle, with only game and executor effects substituted. */
public final class CompanionStopLifecycleSelfTest {
    private CompanionStopLifecycleSelfTest() { }

    public static void runAll() throws Exception {
        operatorStopRetainsIdentityAndExplicitFollowRestarts();
        replaysAndRejectedTransitionsCannotResumeStoppedWork();
        newForegroundWorkRearmsThePreservedDefaultPolicy();
        durableStopCompletionKeepsCancellationAndIdentitySeparate();
        terminalReasonsStillRevokeIdentity();
        queuedTransitionsCannotCrossAStop();
        pendingInitialBindingCannotRestartStoppedAutomation();
        retainedDurableCancellationCannotDowngradeTerminalAuthority();
        autonomyChangesTheBodyAndNotTheSavedState();
        aPendingGuardPlaceWaitsUntilAutonomyIsOff();
        ordersThatCannotBeKeptAreRefused();
        switchingStartsAStoppedBodyAndSoDoesTheChatBridge();
        aStopCommandHoldsThePulseAndTheRunner();
        aStopCommandEndsTheOrder();
        aNewPulseReplacesTheAttachedOne();
    }

    private static void aStopCommandEndsTheOrder() throws Exception {
        try (Fixture f = new Fixture()) {
            AutonomyPulse pulse = new AutonomyPulse();
            f.pulse = pulse;
            f.transition(CompanionDefaultState.FOLLOW_OWNER);
            byte[] before = f.persistedBytes();
            f.switchAutonomy(true);
            pulse.tick(1L, true, AutonomyHold.NONE, true, true);
            f.controller.giveAutonomyOrder(CompanionDefaultState.FOLLOW_OWNER);
            f.assertBody(CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultState.FOLLOW_OWNER,
                    f.chain.desiredRevision());

            f.controller.stop();
            require(f.order != null, "a stop without a run ended the order");
            f.runner.enable();
            f.assertBody(CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultState.FOLLOW_OWNER,
                    f.chain.desiredRevision());

            AutonomyRun run = pulse.accept("stop", f.owner, "Owner", "Owner", pulse.newRequest(),
                    AutonomyPulse.TurnKind.PLAYER);
            AutonomyRun.inScope(run, f.controller::stop);
            require(f.order == null, "the stop command left the order");
            require(f.orderEndedUnderStop, "the order ended before the stop hold began");
            require(pulse.hold() == AutonomyHold.STOPPED, "the stop command did not hold the pulse");
            require(f.lastExecutor().state == CompanionDefaultState.IDLE, "the body kept the ended order");
            require(!f.runner.isActive(), "ending the order started the stopped runner");
            require(Arrays.equals(before, f.persistedBytes()), "a stop under autonomy rewrote behavior.json");
        }
    }

    private static void aNewPulseReplacesTheAttachedOne() throws Exception {
        try (Fixture f = new Fixture()) {
            AutonomyPulse removed = new AutonomyPulse();
            f.pulse = removed;
            f.switchAutonomy(true);
            removed.tick(1L, true, AutonomyHold.NONE, true, true);
            require(removed.hold() == AutonomyHold.NONE, "the first pulse has no body");
            removed.stopped(AutonomyRun.NONE);

            AutonomyPulse given = new AutonomyPulse();
            f.pulse = given;
            f.controller.refreshAutonomyForSelfTest();
            given.tick(2L, true, AutonomyHold.NONE, true, true);
            require(given.hold() == AutonomyHold.NONE && !given.stopHeld(),
                    "the new pulse has no body or took over the old stop");
            removed.resumed();
            require(removed.hold() == AutonomyHold.INACTIVE, "the removed pulse kept the body");
            AutonomyRun run = given.accept("stop", f.owner, "Owner", "Owner", given.newRequest(),
                    AutonomyPulse.TurnKind.PLAYER);
            AutonomyRun.inScope(run, f.controller::stop);
            require(given.stopHeld() && !removed.stopHeld(), "a stop did not reach the new pulse");
        }
    }

    private static void aStopCommandHoldsThePulseAndTheRunner() throws Exception {
        try (Fixture f = new Fixture(false)) {
            AutonomyPulse pulse = new AutonomyPulse();
            f.pulse = pulse;
            f.autonomyOn.set(true);
            require(f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner"), "fixture did not bind");
            f.runner.tick();
            pulse.tick(1L, true, AutonomyHold.NONE, true, true);
            f.controller.stop();
            require(!pulse.stopHeld(), "a stop without a run set a hold");

            AutonomyRun run = pulse.accept("stop", f.owner, "Owner", "Owner", pulse.newRequest(),
                    AutonomyPulse.TurnKind.PLAYER);
            AutonomyRun.inScope(run, f.controller::stop);
            require(pulse.stopHeld(), "the stop command did not reach the pulse");
            f.controller.applyChatClefToAutonomyForSelfTest(true);
            require(!f.runner.isActive(), "chatclef on started the runner under a player's stop");
            pulse.resumed();
            f.controller.applyChatClefToAutonomyForSelfTest(true);
            require(f.runner.isActive(), "chatclef on did not start the runner after the stop had ended");
        }
    }

    private static void autonomyChangesTheBodyAndNotTheSavedState() throws Exception {
        for (CompanionDefaultState saved : List.of(CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultState.HERO)) {
            try (Fixture f = new Fixture()) {
                f.anchor.set(f.resolvedAnchor(1.0D));
                require(f.transition(saved).outcome() != CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        "fixture could not save " + saved);
                f.runner.tick();
                byte[] before = f.persistedBytes();
                long revision = f.chain.desiredRevision();

                f.switchAutonomy(true);
                f.assertBody(CompanionDefaultState.IDLE, saved, revision);
                require(f.transition(CompanionDefaultState.IDLE).controlledReasonToken()
                                .equals(Optional.of("AUTONOMOUS_MODE_ON"))
                                && f.controller.transitionDefaultState(saved, "selftest", UUID.randomUUID())
                                .controlledReasonToken().equals(Optional.of("AUTONOMOUS_MODE_ON")),
                        "the bound body accepted a state change while autonomy is on");

                CompanionDefaultState ordered = saved == CompanionDefaultState.HERO
                        ? CompanionDefaultState.FOLLOW_OWNER : CompanionDefaultState.HERO;
                f.anchor.set(f.resolvedAnchor(30.0D));
                CompanionDefaultStateTransitionResult given = f.controller.giveAutonomyOrder(ordered);
                require(given.outcome() != CompanionDefaultStateTransitionResult.Outcome.REJECTED
                                && given.controlledReasonToken().isEmpty() && given.newRevision() == revision,
                        "order was not taken: " + given.controlledReasonToken().orElse("no_reason"));
                f.assertBody(ordered, saved, revision);
                AutonomyOrder first = f.order;
                f.anchor.set(f.resolvedAnchor(60.0D));
                require(f.controller.giveAutonomyOrder(ordered).outcome()
                                == CompanionDefaultStateTransitionResult.Outcome.UNCHANGED
                                && first.anchor() == f.order.anchor(),
                        "the same order again moved its guard place");

                f.switchAutonomy(false);
                f.assertBody(saved, saved, revision);
                require(Arrays.equals(before, f.persistedBytes()), "autonomy rewrote behavior.json");
            }
        }
    }

    private static void aPendingGuardPlaceWaitsUntilAutonomyIsOff() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.service.transitionExpectingNoBinding(f.request(CompanionDefaultState.HERO));
            byte[] before = f.persistedBytes();
            f.autonomyOn.set(true);
            f.anchor.set(f.resolvedAnchor(5.0D));
            require(f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner"), "fixture did not bind");
            f.runner.tick();
            f.service.reconcileBoundController(f.controller, 100L);
            f.assertBody(CompanionDefaultState.IDLE, CompanionDefaultState.HERO, 1L);
            require(Arrays.equals(before, f.persistedBytes()), "the pending place was resolved under autonomy");

            f.switchAutonomy(false);
            f.service.reconcileBoundController(f.controller, 101L);
            f.runner.tick();
            require(f.chain.desiredRevision() == 2L && f.lastExecutor().state == CompanionDefaultState.HERO
                            && f.chain.currentPolicy().heroGuard().orElseThrow().anchorState()
                            == HeroGuardTether.AnchorState.RESOLVED,
                    "the pending place was not resolved after switching off");
        }
    }

    private static void ordersThatCannotBeKeptAreRefused() throws Exception {
        try (Fixture f = new Fixture()) {
            require(f.controller.giveAutonomyOrder(CompanionDefaultState.HERO).controlledReasonToken()
                    .equals(Optional.of("AUTONOMOUS_MODE_OFF")), "an order was taken with autonomy off");
            f.switchAutonomy(true);
            byte[] before = f.persistedBytes();
            require(f.controller.giveAutonomyOrder(CompanionDefaultState.HERO).controlledReasonToken()
                            .equals(Optional.of("HERO_ANCHOR_INVALID")) && f.order == null,
                    "a guard order without a valid place was taken");
            f.orderResult = AutonomyService.UpdateResult.SAVE_FAILED;
            CompanionDefaultStateTransitionResult lost = f.controller.giveAutonomyOrder(
                    CompanionDefaultState.FOLLOW_OWNER);
            require(lost.outcome() == CompanionDefaultStateTransitionResult.Outcome.REJECTED
                            && lost.controlledReasonToken().equals(Optional.of("SAVE_FAILED")),
                    "an order that does not hold was reported as taken");
            f.keepUnsavedOrders = true;
            CompanionDefaultStateTransitionResult held = f.controller.giveAutonomyOrder(
                    CompanionDefaultState.FOLLOW_OWNER);
            require(held.outcome() != CompanionDefaultStateTransitionResult.Outcome.REJECTED
                            && held.controlledReasonToken().equals(Optional.of("SAVE_FAILED")),
                    "an unsaved order that holds did not say so");
            f.assertBody(CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultState.IDLE,
                    f.chain.desiredRevision());
            require(Arrays.equals(before, f.persistedBytes()), "an order rewrote behavior.json");
        }
    }

    private static void switchingStartsAStoppedBodyAndSoDoesTheChatBridge() throws Exception {
        try (Fixture f = new Fixture()) {
            f.transition(CompanionDefaultState.FOLLOW_OWNER);
            f.assertFollowing();
            f.controller.stop();
            f.controller.applyChatClefToAutonomyForSelfTest(true);
            f.assertStoppedAndBound();

            f.switchAutonomy(true);
            require(f.runner.isActive(), "switching on did not start the runner");
            f.controller.stop();
            f.controller.applyChatClefToAutonomyForSelfTest(true);
            require(f.runner.isActive(), "chatclef on did not start the runner while autonomy is on");

            f.controller.stop();
            f.switchAutonomy(false);
            f.assertFollowing();
        }
    }

    private static void operatorStopRetainsIdentityAndExplicitFollowRestarts() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicInteger completions = new AtomicInteger();
            ForegroundTask task = new ForegroundTask();
            f.controller.runUserTask(task, () -> {
                require(f.user.currentCompletionContext().cancellationReason() == StopReason.CANCELLED_OPERATOR,
                        "operator cancellation lost its typed callback context");
                completions.incrementAndGet();
            });
            byte[] before = f.persistedBytes();
            f.controller.stop();
            f.controller.stop();
            require(task.stopped() && completions.get() == 1,
                    "operator stop did not cancel the task and resolve its callback exactly once");
            require(f.forceCancels.get() > 0 && f.keyClears.get() > 0,
                    "operator stop did not quiesce pathing and input");
            f.assertStoppedAndBound();
            require(Arrays.equals(before, f.persistedBytes()), "stop rewrote the persisted default policy");
            require(f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner"),
                    "same-body identity could not be authorized after ordinary stop");
            f.assertStoppedAndBound();

            PlayerEngineController duplicate = allocate(PlayerEngineController.class);
            DefaultStateChain duplicateChain = new DefaultStateChain(new TaskRunner(null));
            require(f.service.bindController(f.owner, f.character, "", "Owner", duplicate, duplicateChain)
                            .executionStatus() == CompanionDefaultExecutionStatus.IDENTITY_CONFLICT,
                    "operator stop allowed a second body to steal the live binding");
            require(!f.service.isBoundController(f.owner, f.character, duplicate)
                            && !f.service.isBoundInMemory(duplicate),
                    "duplicate body acquired canonical authority");
            require(f.controller.hasCanonicalDefaultStateBinding() && f.controller.isDefaultStateBoundInMemory(),
                    "rejecting a duplicate body revoked the original binding");
            CompanionDefaultStateTransitionResult follow = f.transition(CompanionDefaultState.FOLLOW_OWNER);
            require(follow.outcome() != CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                    "same-body follow request failed after stop: " + follow.outcome() + "/"
                            + follow.controlledReasonToken().orElse("no_reason"));
            f.assertFollowing();
        }
    }

    private static void replaysAndRejectedTransitionsCannotResumeStoppedWork() throws Exception {
        try (Fixture f = new Fixture()) {
            CompanionDefaultStateTransitionRequest first = f.request(CompanionDefaultState.FOLLOW_OWNER);
            CompanionDefaultStateTransitionResult result = f.service.transition(first, f.controller);
            f.assertFollowing();
            f.controller.stop();
            byte[] before = f.persistedBytes();
            require(f.service.transition(first, f.controller).equals(result),
                    "action replay did not retain its exact result");
            f.assertStoppedAndBound();
            CompanionDefaultStateTransitionRequest stale = new CompanionDefaultStateTransitionRequest(f.owner,
                    f.character, CompanionDefaultState.IDLE, OptionalLong.of(result.newRevision() - 1L),
                    "selftest", UUID.randomUUID());
            require(f.service.transition(stale, f.controller).outcome()
                            == CompanionDefaultStateTransitionResult.Outcome.STALE_REVISION,
                    "stale GUI revision was accepted");
            f.assertStoppedAndBound();
            f.serverThread.set(false);
            require(f.service.transition(f.request(CompanionDefaultState.IDLE), f.controller).isRetryDisposition(),
                    "off-thread transition did not retain the retry fence");
            f.serverThread.set(true);
            f.assertStoppedAndBound();
            require(f.service.transition(f.request(CompanionDefaultState.IDLE),
                            allocate(PlayerEngineController.class)).outcome()
                            == CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                    "wrong-body transition passed the exact binding fence");
            f.assertStoppedAndBound();

            CompanionDefaultStateTransitionResult resumed = f.transition(CompanionDefaultState.FOLLOW_OWNER);
            require(resumed.outcome() == CompanionDefaultStateTransitionResult.Outcome.UNCHANGED
                            && resumed.newRevision() == result.newRevision(),
                    "same-state restart allocated a persistence revision");
            require(Arrays.equals(before, f.persistedBytes()), "same-state restart rewrote persistent policy");
            f.assertFollowing();
        }
    }

    private static void newForegroundWorkRearmsThePreservedDefaultPolicy() throws Exception {
        try (Fixture f = new Fixture()) {
            f.transition(CompanionDefaultState.FOLLOW_OWNER);
            f.assertFollowing();
            Executor prior = f.executors.get(f.executors.size() - 1);
            f.controller.stop();
            AtomicInteger completions = new AtomicInteger();
            ForegroundTask next = new ForegroundTask();
            f.controller.runUserTask(next, completions::incrementAndGet);
            require(f.runner.isActive() && f.chain.isActive(),
                    "new user task did not rearm the bound default policy");
            next.finished = true;
            f.runner.tick();
            f.assertFollowing();
            require(completions.get() == 1 && prior.stops == 1
                            && f.executors.get(f.executors.size() - 1) != prior,
                    "new work replayed the old executor or lost its foreground completion");
        }
    }

    private static void durableStopCompletionKeepsCancellationAndIdentitySeparate() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicInteger completions = new AtomicInteger();
            f.controller.runUserTask(new ForegroundTask(), () -> {
                require(f.user.currentCompletionContext().cancellationReason() == StopReason.CANCELLED_OPERATOR,
                        "durable completion lost the original cancellation reason");
                completions.incrementAndGet();
            });
            // This is the production entry invoked after the durable terminal ticket/claims commit.
            f.controller.completeDurableStop("cancelled_operator");
            f.controller.completeDurableStop("cancelled_operator");
            require(completions.get() == 1, "durable terminal cleanup duplicated its callback");
            f.assertStoppedAndBound();
            f.transition(CompanionDefaultState.FOLLOW_OWNER);
            f.assertFollowing();
        }
    }

    private static void terminalReasonsStillRevokeIdentity() throws Exception {
        for (StopReason reason : List.of(StopReason.CANCELLED_DISCONNECT, StopReason.CANCELLED_RESPAWN)) {
            try (Fixture f = new Fixture()) {
                AtomicInteger completions = new AtomicInteger();
                f.controller.runUserTask(new ForegroundTask(), () -> {
                    require(f.user.currentCompletionContext().cancellationReason() == reason,
                            "terminal stop changed its cancellation reason");
                    completions.incrementAndGet();
                });
                f.controller.stop(reason);
                require(completions.get() == 1 && !f.runner.isActive()
                                && !f.controller.hasCanonicalDefaultStateBinding()
                                && !f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner"),
                        "terminal stop retained or revived body authority");
                f.runner.enable();
                f.runner.tick();
                require(!f.chain.isActive() && !f.controller.hasCanonicalDefaultStateBinding()
                                && !f.controller.isDefaultStateBoundInMemory(),
                        "runner enable rebound a terminally detached body");
                require(f.transition(CompanionDefaultState.FOLLOW_OWNER).outcome()
                                == CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        "terminal body could still submit exact-binding state changes");
            }
        }
    }

    private static void queuedTransitionsCannotCrossAStop() throws Exception {
        for (CompanionDefaultState desired : List.of(CompanionDefaultState.IDLE, CompanionDefaultState.FOLLOW_OWNER)) {
            try (Fixture f = new Fixture()) {
                byte[] before = f.persistedBytes();
                f.serverThread.set(false);
                CompanionDefaultStateTransitionResult queued = f.controller.transitionDefaultState(
                        desired, "selftest", UUID.randomUUID());
                require(queued.isRetryDisposition() && f.queue.size() == 1,
                        "controller did not queue its actual off-thread transition");
                f.controller.stop();
                f.drainQueue();
                f.assertStoppedAndBound();
                require(Arrays.equals(before, f.persistedBytes()),
                        "a transition queued before stop changed persisted policy");
                require(f.controller.events.equals(List.of(DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED)),
                        "cancelled queued transition did not emit one bounded failure event");
                require(f.controller.transitionDefaultState(
                                CompanionDefaultState.FOLLOW_OWNER, "selftest", UUID.randomUUID()).outcome()
                                != CompanionDefaultStateTransitionResult.Outcome.REJECTED,
                        "a fresh authorized request could not resume after the stale queue was fenced");
                f.assertFollowing();
            }
        }
    }

    private static void pendingInitialBindingCannotRestartStoppedAutomation() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.service.loadOrMigrate(f.owner, f.character, "", "Owner");
            byte[] before = f.persistedBytes();
            f.serverThread.set(false);
            require(!f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner") && f.queue.size() == 1,
                    "initial binding did not queue through the controller's production authorization path");
            f.controller.stop();
            f.drainQueue();
            f.assertStoppedAndBound();
            require(Arrays.equals(before, f.persistedBytes()), "late binding changed the persisted policy");
            f.controller.transitionDefaultState(CompanionDefaultState.FOLLOW_OWNER, "selftest", UUID.randomUUID());
            f.assertFollowing();
        }
        try (Fixture f = new Fixture(false)) {
            f.serverThread.set(false);
            f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner");
            f.controller.stop(StopReason.CANCELLED_DISCONNECT);
            f.drainQueue();
            require(!f.controller.hasCanonicalDefaultStateBinding() && !f.runner.isActive()
                            && !f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner"),
                    "terminal stop permitted a pending initial binding to establish authority");
        }
    }

    private static void retainedDurableCancellationCannotDowngradeTerminalAuthority() throws Exception {
        for (boolean terminalFirst : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                RetainedDurableCancellation durable = new RetainedDurableCancellation();
                f.controller.durableCancellation = durable::request;
                AtomicInteger callbacks = new AtomicInteger();
                f.controller.runUserTask(new ForegroundTask(), callbacks::incrementAndGet);
                byte[] before = f.persistedBytes();
                if (terminalFirst) {
                    f.controller.stop(StopReason.CANCELLED_DISCONNECT);
                    require(!f.controller.hasCanonicalDefaultStateBinding() && callbacks.get() == 0,
                            "accepted deferred terminal cancellation retained identity or ran cleanup early");
                    f.controller.stop();
                    require(!f.controller.hasCanonicalDefaultStateBinding() && callbacks.get() == 0,
                            "later operator stop downgraded terminal revocation before durable commit");
                    durable.completeAfterCommit(f.controller);
                } else {
                    f.controller.stop();
                    require(f.controller.hasCanonicalDefaultStateBinding() && callbacks.get() == 0,
                            "accepted durable operator stop revoked identity or ran cleanup before commit");
                    durable.completeAfterCommit(f.controller);
                    f.assertStoppedAndBound();
                    // The durable session still owns an unfinished outbox, so cancellation is accepted
                    // again while its actual production stop-once gate rejects a second cleanup.
                    f.controller.stop(StopReason.CANCELLED_DISCONNECT);
                    require(!f.controller.hasCanonicalDefaultStateBinding(),
                            "terminal cancellation after durable cleanup was swallowed by retained ownership");
                    durable.completeAfterCommit(f.controller);
                }
                f.controller.stop();
                durable.completeAfterCommit(f.controller);
                require(durable.requests >= 3 && durable.cleanups == 1 && callbacks.get() == 1,
                        "retained cancellation repeated terminal cleanup or command completion");
                require(!f.controller.hasCanonicalDefaultStateBinding()
                                && !f.controller.authorizeCompanionDefaultStateBinding(f.owner, "Owner")
                                && !f.runner.isActive()
                                && Arrays.equals(before, f.persistedBytes()),
                        "durable completion/retry recreated authority, execution or persisted policy");
            }
        }
    }

    /** Substitutes durable admission/storage latency, while using the production controller and stop-once gate. */
    private static final class RetainedDurableCancellation {
        final AtomicBoolean cleanupClaimed = new AtomicBoolean();
        String latestReason;
        int requests;
        int cleanups;

        boolean request(String reason) {
            latestReason = reason;
            requests++;
            return true;
        }

        void completeAfterCommit(PlayerEngineController controller) throws Exception {
            var gate = com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.class
                    .getDeclaredMethod("terminalStopMayRun", AtomicBoolean.class, String.class);
            gate.setAccessible(true);
            if ((boolean) gate.invoke(null, cleanupClaimed, latestReason)) {
                cleanups++;
                controller.completeDurableStop(latestReason);
            }
        }
    }

    /** Override environment effects only; stop, queued transitions, binding and runner methods remain production. */
    private static final class FixtureController extends PlayerEngineController {
        DefaultStateSchedulingGuard scheduling;
        Function<String, Boolean> durableCancellation;
        List<DefaultStateRuntimeEvent> events;
        Fixture autonomy;

        private FixtureController() { super(null, null, null); }

        void refreshAutonomyForSelfTest() { refreshAutonomy(); }
        void applyChatClefToAutonomyForSelfTest(boolean enabled) { applyChatClefToAutonomy(enabled); }

        // Only the calls into AutonomyService are answered here.
        @Override protected void reloadAutonomy() { }
        @Override protected boolean readAutonomyEffective() { return autonomy.autonomyOn.get(); }
        @Override protected Optional<AutonomyOrder> readAutonomyOrder() {
            return autonomy.autonomyOn.get() ? Optional.ofNullable(autonomy.order) : Optional.empty();
        }
        @Override protected AutonomyService.UpdateResult saveAutonomyOrder(CompanionDefaultState state,
                HeroGuardTether anchor, AutonomyRun by) {
            if (autonomy.orderResult == AutonomyService.UpdateResult.OK || autonomy.keepUnsavedOrders) {
                autonomy.order = new AutonomyOrder(state, "selftest", anchor);
            }
            return autonomy.orderResult;
        }
        @Override protected void endAutonomyOrder() {
            autonomy.orderEndedUnderStop = autonomy.pulse.stopHeld();
            autonomy.order = null;
        }
        @Override protected AutonomyPulse resolveAutonomyPulse() { return autonomy.pulse; }

        @Override protected DefaultStateSchedulingGuard defaultStateScheduling() { return scheduling; }
        @Override protected boolean requestDurableStop(String reason) {
            return durableCancellation == null ? super.requestDurableStop(reason) : durableCancellation.apply(reason);
        }
        @Override public void reportDefaultStateRuntimeEvent(DefaultStateRuntimeEvent event) { events.add(event); }
    }

    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory("playerengine-stop-lifecycle-");
        final UUID owner = UUID.randomUUID();
        final CompanionCharacterId character = CompanionCharacterId.of("stop-lifecycle");
        final AtomicBoolean serverThread = new AtomicBoolean(true);
        final AtomicInteger forceCancels = new AtomicInteger();
        final AtomicInteger keyClears = new AtomicInteger();
        final List<Executor> executors = new ArrayList<>();
        final java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        final FixtureController controller = allocate(FixtureController.class);
        final TaskRunner runner = runnerWithoutGameEffects(controller);
        final UserTaskChain user = new UserTaskChain(runner);
        final DefaultStateChain chain;
        final CompanionDefaultStateService service;
        final AtomicBoolean autonomyOn = new AtomicBoolean();
        final AtomicReference<CompanionDefaultStateService.CaptureResult> anchor =
                new AtomicReference<>(CompanionDefaultStateService.CaptureResult.invalid());
        AutonomyOrder order;
        AutonomyService.UpdateResult orderResult = AutonomyService.UpdateResult.OK;
        boolean keepUnsavedOrders;
        boolean orderEndedUnderStop;
        AutonomyPulse pulse;

        Fixture() throws Exception { this(true); }

        Fixture(boolean bindImmediately) throws Exception {
            IPathingBehavior pathing = effectProxy(IPathingBehavior.class, "forceCancel", forceCancels);
            IInputOverrideHandler input = effectProxy(IInputOverrideHandler.class, "clearAllKeys", keyClears);
            IEntityContext context = (IEntityContext) Proxy.newProxyInstance(IEntityContext.class.getClassLoader(),
                    new Class<?>[] {IEntityContext.class}, (proxy, method, args) -> {
                        if (method.getName().equals("world") || method.getName().equals("entity")) return null;
                        throw new AssertionError("unexpected game access: " + method.getName());
                    });
            IBaritone baritone = (IBaritone) Proxy.newProxyInstance(IBaritone.class.getClassLoader(),
                    new Class<?>[] {IBaritone.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getPathingBehavior" -> pathing;
                        case "getInputOverrideHandler" -> input;
                        case "getEntityContext" -> context;
                        default -> throw new AssertionError("unexpected Baritone access: " + method.getName());
                    });
            set(controller, "baritone", baritone);
            set(controller, "ctx", context);
            set(controller, "taskRunner", runner);
            set(controller, "userTaskChain", user);
            set(controller, "settings", allocate(PlayerEngineSettings.class));
            set(controller, "stepExecutorAdapter", new TaskStepExecutorAdapter(controller));
            set(controller, "companionCharacterId", character);
            set(controller, "defaultStateAuthorization", new CompanionDefaultStateAuthorization(character));
            set(controller, "queuedDefaultStateActions", java.util.concurrent.ConcurrentHashMap.newKeySet());
            var constructor = DefaultStateChain.class.getDeclaredConstructor(TaskRunner.class, Function.class);
            constructor.setAccessible(true);
            Function<CompanionDefaultState, DefaultStateExecutor> factory = state -> {
                Executor executor = new Executor(state);
                executors.add(executor);
                return executor;
            };
            chain = constructor.newInstance(runner, factory);
            set(controller, "defaultStateChain", chain);
            service = new CompanionDefaultStateService(root,
                    (source, target) -> Files.move(source, target, StandardCopyOption.REPLACE_EXISTING),
                    ignored -> anchor.get(), ignored -> serverThread.get(),
                    (askedOwner, askedCharacter) -> autonomyOn.get());
            controller.autonomy = this;
            controller.scheduling = new PlayerEngineController.DefaultStateSchedulingGuard(
                    () -> false, serverThread::get, queue::addLast, () -> service);
            controller.events = new ArrayList<>();
            if (bindImmediately) {
                require(controller.authorizeCompanionDefaultStateBinding(owner, "Owner"),
                        "fixture did not bind through production authorization");
                runner.tick();
            }
        }

        CompanionDefaultStateService.CaptureResult resolvedAnchor(double x) {
            return CompanionDefaultStateService.CaptureResult.resolved("minecraft:overworld",
                    new HeroGuardTether.AnchorPosition(x, 64.0D, 0.0D));
        }

        /** What a tick of the controller does after the value changed. */
        void switchAutonomy(boolean on) {
            autonomyOn.set(on);
            if (!on) order = null;
            controller.refreshAutonomyForSelfTest();
            runner.tick();
        }

        Executor lastExecutor() {
            return executors.get(executors.size() - 1);
        }

        void assertBody(CompanionDefaultState body, CompanionDefaultState saved, long revision) {
            controller.refreshAutonomyForSelfTest();
            runner.tick();
            require(runner.isActive() && lastExecutor().state == body && chain.desiredRevision() == revision
                            && controller.getCompanionDefaultStateView().desiredState() == saved,
                    "expected body " + body + " over saved " + saved + ", got " + lastExecutor().state);
        }

        void drainQueue() {
            serverThread.set(true);
            while (!queue.isEmpty()) queue.removeFirst().run();
        }

        CompanionDefaultStateTransitionRequest request(CompanionDefaultState desired) {
            return new CompanionDefaultStateTransitionRequest(owner, character, desired, OptionalLong.empty(),
                    "selftest", UUID.randomUUID());
        }

        CompanionDefaultStateTransitionResult transition(CompanionDefaultState desired) {
            return service.transition(request(desired), controller);
        }

        byte[] persistedBytes() throws Exception {
            return Files.readAllBytes(new CompanionDefaultStateStore(root).behaviorPath(owner, character));
        }

        void assertStoppedAndBound() {
            require(controller.hasCanonicalDefaultStateBinding() && !runner.isActive()
                            && controller.getCompanionDefaultStateView().executionStatus()
                            == CompanionDefaultExecutionStatus.STOPPED,
                    "operator stop lost identity or failed to report stopped automation");
            int ticks = executors.stream().mapToInt(executor -> executor.ticks).sum();
            chain.applyPersistedPolicy(chain.currentPolicy());
            service.reconcileBoundController(controller, 100L);
            runner.tick();
            require(!runner.isActive() && !chain.isActive()
                            && ticks == executors.stream().mapToInt(executor -> executor.ticks).sum(),
                    "background policy application or ticking resumed stopped automation");
        }

        void assertFollowing() {
            runner.tick();
            require(controller.hasCanonicalDefaultStateBinding() && runner.isActive() && chain.isActive()
                            && controller.getCompanionDefaultStateView().executionStatus()
                            == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER,
                    "accepted follow did not execute on the original bound controller");
        }

        @Override public void close() throws Exception {
            service.close();
            runner.disable();
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static final class ForegroundTask extends Task {
        boolean finished;
        @Override public boolean isFinished() { return finished; }
        @Override protected void onStart() { }
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return this == other; }
        @Override protected String toDebugString() { return "stop lifecycle foreground"; }
    }

    private static final class Executor implements DefaultStateExecutor {
        private final CompanionDefaultState state;
        int ticks;
        int stops;
        Executor(CompanionDefaultState state) { this.state = state; }
        @Override public CompanionDefaultState desiredState() { return state; }
        @Override public void start() { }
        @Override public void resume() { }
        @Override public Task tick() { ticks++; return null; }
        @Override public void suspend() { }
        @Override public void stop() { stops++; }
        @Override public CompanionDefaultExecutionStatus status() {
            return state == CompanionDefaultState.FOLLOW_OWNER
                    ? CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER : CompanionDefaultExecutionStatus.ACTIVE_IDLE;
        }
    }

    /** Use the real scheduler and lifecycle while substituting its game-facing behavior stack only. */
    private static TaskRunner runnerWithoutGameEffects(PlayerEngineController controller) throws Exception {
        var constructor = TaskRunner.class.getDeclaredConstructor(
                PlayerEngineController.class, Runnable.class, Runnable.class);
        constructor.setAccessible(true);
        return constructor.newInstance(controller, (Runnable) () -> { }, (Runnable) () -> { });
    }

    private static <T> T effectProxy(Class<T> type, String expectedMethod, AtomicInteger calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (!method.getName().equals(expectedMethod)) {
                        throw new AssertionError("unexpected effect: " + method.getName());
                    }
                    calls.incrementAndGet();
                    return null;
                }));
    }

    // Bypass the world/network-heavy constructor; every collaborator used by the tested path is real
    // or explicitly installed above. Reflection remains in the self-test, never in production lifecycle.
    private static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeType.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafeType.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException absent) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
