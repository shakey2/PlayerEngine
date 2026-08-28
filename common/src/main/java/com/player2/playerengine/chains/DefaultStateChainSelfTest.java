package com.player2.playerengine.chains;

import com.player2.playerengine.state.CompanionCharacterId;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultStateAuthorization;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStatePolicy;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import com.player2.playerengine.state.DefaultStateRuntimeEventGate;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.movement.FollowTargetBehavior;
import com.player2.playerengine.tasks.state.DefaultStateExecutor;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Pure scheduler priority and actual-HERO admission contract checks. */
public final class DefaultStateChainSelfTest {
    private DefaultStateChainSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("DefaultStateChainSelfTest: all checks passed");
    }

    public static void runAll() {
        testStrictPriorityAndCompleteEvaluation();
        testHeroActualExecutionGate();
        testWinningExecutorStatusStartsOnlyOnRunnerTick();
        testForegroundQuiescenceAndImmediateRelease();
        testSafetyResumeAndLifecycleReset();
        testRuntimeEventEdgesRatesAndBackoff();
        testFollowDecisionEdgesAndClosedMapping();
        testCanonicalBindingAuthorizationGate();
    }

    private static void testStrictPriorityAndCompleteEvaluation() {
        TaskRunner runner = new TaskRunner(null);
        AtomicInteger evaluations = new AtomicInteger();
        FixtureChain dormant = new FixtureChain(runner, 0.0F, true, evaluations);
        FixtureChain baseline = new FixtureChain(runner, DefaultStateChain.DEFAULT_STATE_PRIORITY, true, evaluations);
        FixtureChain foreground = new FixtureChain(runner, 50.0F, true, evaluations);
        FixtureChain safety = new FixtureChain(runner, 55.0F, true, evaluations);
        TaskRunner.PrioritySelection selected = TaskRunner.selectHighestPriority(
                List.of(dormant, baseline, foreground, safety));
        require(selected.chain() == safety && selected.priority() == 55.0F,
                "safety did not win strict-greater selection");
        require(evaluations.get() == 4, "not every active chain was evaluated");
        require(DefaultStateChain.DEFAULT_STATE_PRIORITY == 1.0F, "default priority drifted");
        require(foreground.getPriority() > DefaultStateChain.DEFAULT_STATE_PRIORITY,
                "foreground must remain above default");
        require(safety.getPriority() > foreground.getPriority(), "representative safety priority drifted");
    }

    private static void testHeroActualExecutionGate() {
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, false, true, true, true, 4L, 4L,
                CompanionDefaultExecutionStatus.ACTIVE_HERO), "HERO true before first tick");
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, true, true, false, 4L, 4L,
                CompanionDefaultExecutionStatus.PREEMPTED_SAFETY), "HERO true under safety preemption");
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, true, true, false, 4L, 4L,
                CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND), "HERO true under foreground preemption");
        require(DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, true, true, true, 4L, 4L,
                CompanionDefaultExecutionStatus.ACTIVE_HERO), "HERO false after resume/current tick");
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, false, true, true, 4L, 4L,
                CompanionDefaultExecutionStatus.STOPPED), "HERO true after lifecycle stop");
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, true, false, true, 4L, 4L,
                CompanionDefaultExecutionStatus.ACTIVE_HERO), "HERO true with runner disabled");
        require(!DefaultStateChain.heroExecutionGate(CompanionDefaultState.HERO, true, true, true, true, 5L, 4L,
                 CompanionDefaultExecutionStatus.ACTIVE_HERO), "HERO true for stale executor revision");
    }

    private static void testWinningExecutorStatusStartsOnlyOnRunnerTick() {
        FixtureRunner heroRunner = new FixtureRunner();
        AtomicReference<FixtureExecutor> heroExecutor = new AtomicReference<>();
        DefaultStateChain hero = new DefaultStateChain(heroRunner, state -> {
            FixtureExecutor executor = new FixtureExecutor(state, CompanionDefaultExecutionStatus.ACTIVE_HERO);
            heroExecutor.set(executor);
            return executor;
        });
        heroRunner.select(hero);
        hero.bind(UUID.randomUUID(), CompanionDefaultStatePolicy.hero(7L,
                HeroGuardTether.resolved("minecraft:overworld",
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D))));

        require(hero.currentView().executionStatus() == CompanionDefaultExecutionStatus.APPLY_PENDING,
                "selected HERO reported active before its first runner tick");
        require(!hero.isHeroActuallyExecuting(), "HERO actual-execution gate opened before its first runner tick");
        require(!heroExecutor.get().started, "HERO executor started during bind");

        heroRunner.tick();

        require(heroExecutor.get().started, "runner tick did not start the HERO executor");
        require(hero.currentView().executionStatus() == CompanionDefaultExecutionStatus.ACTIVE_HERO,
                "HERO did not report active after its first runner tick");
        require(hero.isHeroActuallyExecuting(), "HERO actual-execution gate stayed closed after its runner tick");

        FixtureRunner followRunner = new FixtureRunner();
        DefaultStateChain follow = new DefaultStateChain(followRunner,
                state -> new FixtureExecutor(state, CompanionDefaultExecutionStatus.WAITING_FOR_OWNER));
        followRunner.select(follow);
        follow.bind(UUID.randomUUID(), CompanionDefaultState.FOLLOW_OWNER, 8L);
        require(follow.currentView().executionStatus() == CompanionDefaultExecutionStatus.APPLY_PENDING,
                "selected FOLLOW_OWNER reported executor status before its first runner tick");
        followRunner.tick();
        require(follow.currentView().executionStatus() == CompanionDefaultExecutionStatus.WAITING_FOR_OWNER,
                "offline FOLLOW_OWNER did not preserve WAITING_FOR_OWNER after resolution tick");
    }

    private static void testForegroundEpochPolicy() {
        TaskRunner runner = new TaskRunner(null);
        UserTaskChain foreground = new UserTaskChain(runner, UserTaskChain.RuntimeMode.DETACHED_SELF_TEST);
        FixtureChain safety = new FixtureChain(runner, 55.0F, true, new AtomicInteger());
        require(DefaultStateChain.winnerRequiresFreshEpoch(foreground),
                "foreground ownership must force a fresh HERO runtime epoch after release");
        require(!DefaultStateChain.winnerRequiresFreshEpoch(safety),
                "safety preemption must preserve the persisted HERO tether epoch");
    }

    /** Named HERO chain scenario: winner ownership, transient quiescence, and immediate release. */
    public static void testForegroundQuiescenceAndImmediateRelease() {
        testForegroundEpochPolicy();
        FixtureRunner runner = new FixtureRunner();
        AtomicReference<FixtureExecutor> latest = new AtomicReference<>();
        AtomicInteger created = new AtomicInteger();
        DefaultStateChain hero = new DefaultStateChain(runner, state -> {
            created.incrementAndGet();
            FixtureExecutor executor = new FixtureExecutor(state, CompanionDefaultExecutionStatus.ACTIVE_HERO);
            latest.set(executor);
            return executor;
        });
        runner.select(hero);
        hero.bind(UUID.randomUUID(), CompanionDefaultStatePolicy.hero(9L,
                HeroGuardTether.resolved("minecraft:overworld",
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D))));
        runner.tick();
        FixtureExecutor firstEpoch = latest.get();
        UUID retainedTarget = UUID.randomUUID();
        firstEpoch.seedCheckpoint(retainedTarget, 2);

        FixtureChain safety = new FixtureChain(runner, 55.0F, true, new AtomicInteger());
        hero.onInterrupt(safety);
        require(firstEpoch.suspendCount == 1 && firstEpoch.stopCount == 0,
                "safety interrupt did not suspend the existing executor");
                require(retainedTarget.equals(firstEpoch.retainedTarget)
                        && firstEpoch.completedReturnWindows == 2
                        && firstEpoch.checkpointDurable,
                "safety suspend did not retain exact target identity and completed return windows");
        int scansBeforeSafety = firstEpoch.scanCount;
        runner.select(safety);
        runner.tick();
        require(firstEpoch.scanCount == scansBeforeSafety && !firstEpoch.movementActive,
                "safety winner allowed HERO scan or movement while the executor was quiesced");
        runner.select(hero);
        runner.tick();
        require(latest.get() == firstEpoch && firstEpoch.resumeCount == 1 && firstEpoch.startCount == 1,
                "safety resume replaced or restarted the executor epoch");
        require(retainedTarget.equals(firstEpoch.retainedTarget)
                        && firstEpoch.completedReturnWindows == 2,
                "safety resume reconstructed a different target or reset return progress");
        require(firstEpoch.scanCount == scansBeforeSafety + 1 && firstEpoch.movementActive,
                "safety release did not perform an immediate HERO scan and movement proposal");

        UserTaskChain foreground = new UserTaskChain(runner, UserTaskChain.RuntimeMode.DETACHED_SELF_TEST);
        hero.onInterrupt(foreground);
        FixtureExecutor secondEpoch = latest.get();
        require(secondEpoch != firstEpoch && firstEpoch.stopCount == 1 && created.get() == 2,
                "foreground interrupt did not replace the executor with a fresh epoch");
        require(firstEpoch.retainedTarget == null && firstEpoch.completedReturnWindows == 0,
                "foreground replacement retained a stale HERO checkpoint");
        runner.select(foreground);
        runner.tick();
        require(!secondEpoch.started && secondEpoch.scanCount == 0 && !secondEpoch.movementActive,
                "foreground winner did not suppress the fresh HERO executor scan and movement");
        runner.select(hero);
        runner.tick();
        require(secondEpoch.startCount == 1 && secondEpoch.scanCount == 1 && secondEpoch.movementActive,
                "foreground release did not start with an immediate HERO scan and movement proposal");

        hero.detach();
        int detachedStarts = secondEpoch.startCount;
        require(hero.currentView().executionStatus() == CompanionDefaultExecutionStatus.UNLOADED
                        && !hero.isHeroActuallyExecuting(),
                "detached default chain still reported active");
        runner.tick();
        require(secondEpoch.startCount == detachedStarts, "detached default chain relaunched its executor");
        require(secondEpoch.retainedTarget == null && secondEpoch.completedReturnWindows == 0,
                "lifecycle detach did not clear the executor checkpoint");

        FixtureRunner stoppingRunner = new FixtureRunner();
        AtomicReference<FixtureExecutor> stoppingExecutor = new AtomicReference<>();
        DefaultStateChain stoppingHero = new DefaultStateChain(stoppingRunner, state -> {
            FixtureExecutor executor = new FixtureExecutor(state, CompanionDefaultExecutionStatus.ACTIVE_HERO);
            stoppingExecutor.set(executor);
            return executor;
        });
        stoppingRunner.select(stoppingHero);
        stoppingHero.bind(UUID.randomUUID(), CompanionDefaultStatePolicy.hero(10L,
                HeroGuardTether.resolved("minecraft:overworld",
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D))));
        stoppingRunner.tick();
        stoppingRunner.stopRunner();
        int stoppedStarts = stoppingExecutor.get().startCount;
        require(stoppingHero.currentView().executionStatus() == CompanionDefaultExecutionStatus.STOPPED
                        && !stoppingHero.isHeroActuallyExecuting(),
                "runner-stopped default chain still reported active");
        stoppingRunner.tick();
        require(stoppingExecutor.get().startCount == stoppedStarts,
                "runner-stopped default chain relaunched its executor");
        require(stoppingExecutor.get().retainedTarget == null
                        && stoppingExecutor.get().completedReturnWindows == 0,
                "runner shutdown did not clear the executor checkpoint");
    }

    /** Exact public safety contract: suspend in place, resume the same epoch, then clear on detach. */
    public static void testSafetyResumeAndLifecycleReset() {
        FixtureRunner runner = new FixtureRunner();
        AtomicReference<FixtureExecutor> latest = new AtomicReference<>();
        DefaultStateChain hero = new DefaultStateChain(runner, state -> {
            FixtureExecutor executor = new FixtureExecutor(state, CompanionDefaultExecutionStatus.ACTIVE_HERO);
            latest.set(executor);
            return executor;
        });
        runner.select(hero);
        hero.bind(UUID.randomUUID(), CompanionDefaultState.HERO, 11L);
        runner.tick();
        FixtureExecutor epoch = latest.get();
        UUID target = UUID.randomUUID();
        epoch.seedCheckpoint(target, 3);
        int scansBeforeSafety = epoch.scanCount;

        FixtureChain safety = new FixtureChain(runner, 55.0F, true, new AtomicInteger());
        hero.onInterrupt(safety);
        runner.select(safety);
        runner.tick();
        require(epoch.suspendCount == 1 && epoch.stopCount == 0
                        && epoch.scanCount == scansBeforeSafety && !epoch.movementActive
                        && target.equals(epoch.retainedTarget) && epoch.completedReturnWindows == 3,
                "safety winner did not quiesce HERO while retaining its exact checkpoint");
        runner.select(hero);
        runner.tick();
        require(latest.get() == epoch && epoch.resumeCount == 1
                        && epoch.scanCount == scansBeforeSafety + 1 && epoch.movementActive
                        && target.equals(epoch.retainedTarget) && epoch.completedReturnWindows == 3,
                "safety release did not resume the same HERO epoch with an immediate scan");

        hero.detach();
        require(epoch.stopCount == 1 && epoch.retainedTarget == null
                        && epoch.completedReturnWindows == 0
                        && hero.currentView().executionStatus() == CompanionDefaultExecutionStatus.UNLOADED,
                "HERO detach did not clear its resumed safety checkpoint");
    }

    private static void testRuntimeEventEdgesRatesAndBackoff() {
        DefaultStateRuntimeEventGate followGate = new DefaultStateRuntimeEventGate();
        require(followGate.observeFollowWaiting(false).isEmpty(),
                "initial available owner emitted a resumed event");
        require(followGate.observeFollowWaiting(true).orElseThrow()
                        == DefaultStateRuntimeEvent.FOLLOW_OWNER_WAITING,
                "waiting edge did not emit");
        require(followGate.observeFollowWaiting(true).isEmpty(), "steady waiting emitted twice");
        require(followGate.observeFollowWaiting(false).orElseThrow()
                        == DefaultStateRuntimeEvent.FOLLOW_OWNER_RESUMED,
                "resumed edge did not emit");
        require(followGate.observeFollowWaiting(false).isEmpty(), "steady resumed state emitted twice");

        long backoff = DefaultStateRuntimeEventGate.INITIAL_FOLLOW_RETRY_TICKS;
        long[] expected = {40L, 80L, 160L, 200L, 200L};
        for (long value : expected) {
            backoff = DefaultStateRuntimeEventGate.nextFollowBackoffTicks(backoff);
            require(backoff == value, "follow retry backoff/cap drifted");
        }

        DefaultStateRuntimeEventGate heroGate = new DefaultStateRuntimeEventGate();
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_TARGET_LOST, 10L).isPresent(),
                "initial HERO target-loss edge was suppressed");
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_TARGET_LOST, 11L).isEmpty(),
                "steady HERO target-loss reason emitted twice");
        heroGate.observeHeroReason(null, 11L);
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_TARGET_LOST, 12L).isEmpty(),
                "repeated HERO target loss bypassed rate gate");
        heroGate.observeHeroReason(null, 12L);
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_TARGET_LOST,
                        10L + DefaultStateRuntimeEventGate.HERO_REPEAT_EVENT_COOLDOWN_TICKS).isPresent(),
                "HERO target loss stayed suppressed after cooldown");
        heroGate.observeHeroReason(null, 211L);
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_TARGET_UNREACHABLE, 212L).isPresent(),
                "distinct HERO unreachable edge was suppressed");
        heroGate.observeHeroReason(null, 213L);
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN, 214L).isPresent(),
                "HERO leash edge was suppressed");
        heroGate.observeHeroReason(null, 215L);
        require(heroGate.observeHeroReason(DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN, 216L).isPresent(),
                "state-changed HERO leash edge was incorrectly rate-limited");
    }

    private static void testFollowDecisionEdgesAndClosedMapping() {
        require(FollowTargetBehavior.isDecisionEdge(null, "FLEE"),
                "initial COWARD decision was not an edge");
        require(!FollowTargetBehavior.isDecisionEdge("FLEE", "FLEE"),
                "steady COWARD decision was treated as an edge");
        require(FollowTargetBehavior.isDecisionEdge("FLEE", "LEASH_CAP"),
                "changed COWARD decision was not an edge");
        require(DefaultStateRuntimeEvent.fromFollowBehaviorTranslationKey(
                        "message.playerengine.follow.coward_fleeing").orElseThrow()
                        == DefaultStateRuntimeEvent.COWARD_FLEEING,
                "known follow degradation key did not map through the closed vocabulary");
        require(DefaultStateRuntimeEvent.fromFollowBehaviorTranslationKey(
                        "message.playerengine.follow.unknown").isEmpty(),
                "unknown follow degradation key escaped the closed vocabulary");
    }

    private static void testCanonicalBindingAuthorizationGate() {
        FixtureRunner provisionalRunner = new FixtureRunner();
        DefaultStateChain provisionalChain = new DefaultStateChain(provisionalRunner,
                state -> new FixtureExecutor(state, CompanionDefaultExecutionStatus.ACTIVE_HERO));
        provisionalRunner.select(provisionalChain);
        require(provisionalChain.currentView().executionStatus() == CompanionDefaultExecutionStatus.UNLOADED
                        && !provisionalChain.isHeroActuallyExecuting(),
                "provisional unbound chain exposed active default-state execution");

        CompanionDefaultStateAuthorization authorization =
                new CompanionDefaultStateAuthorization(CompanionCharacterId.of("canonical-character"));
        UUID owner = UUID.randomUUID();
        require(!authorization.bindingAuthorized(),
                "constructor/provisional identity could bind before canonical authorization");
        require(authorization.authorize(owner, "Owner")
                        == CompanionDefaultStateAuthorization.Decision.FIRST_AUTHORIZED
                        && authorization.bindingAuthorized(),
                "first canonical identity did not authorize binding");
        require(authorization.authorize(owner, "Owner")
                        == CompanionDefaultStateAuthorization.Decision.ALREADY_AUTHORIZED,
                "same canonical identity was not idempotent");
        require(authorization.authorize(UUID.randomUUID(), "Owner")
                        == CompanionDefaultStateAuthorization.Decision.REJECTED_CONFLICTING_IDENTITY,
                "conflicting canonical identity replaced the frozen owner");
        require(authorization.authorize(owner, " Other ")
                        == CompanionDefaultStateAuthorization.Decision.REJECTED_INVALID_IDENTITY,
                "malformed owner identity was accepted");
        authorization.stop();
        require(!authorization.bindingAuthorized()
                        && authorization.authorize(owner, "Owner")
                        == CompanionDefaultStateAuthorization.Decision.REJECTED_STOPPED,
                "stopped authorization gate could relaunch a binding");
    }

    private static final class FixtureChain extends TaskChain {
        private final float priority;
        private final boolean active;
        private final AtomicInteger evaluations;

        private FixtureChain(TaskRunner runner, float priority, boolean active, AtomicInteger evaluations) {
            super(runner);
            this.priority = priority;
            this.active = active;
            this.evaluations = evaluations;
        }

        @Override protected void onStop() {}
        @Override public void onInterrupt(TaskChain other) {}
        @Override protected void onTick() {}
        @Override public float getPriority() { this.evaluations.incrementAndGet(); return this.priority; }
        @Override public boolean isActive() { return this.active; }
        @Override public String getName() { return "fixture-" + this.priority; }
    }

    private static final class FixtureRunner extends TaskRunner {
        private TaskChain current;
        private boolean active = true;

        private FixtureRunner() {
            super(null);
        }

        private void select(TaskChain current) {
            this.current = current;
        }

        private void stopRunner() {
            if (this.current != null) this.current.stop();
            this.active = false;
        }

        @Override public boolean isActive() { return this.active; }
        @Override public boolean isCurrentChain(TaskChain chain) { return this.current == chain; }
        @Override public TaskChain getCurrentTaskChain() { return this.current; }
        @Override public void tick() {
            if (this.current != null) this.current.tick();
        }
    }

    private static final class FixtureExecutor implements DefaultStateExecutor {
        private final CompanionDefaultState state;
        private final CompanionDefaultExecutionStatus status;
        private boolean started;
        private int startCount;
        private int resumeCount;
        private int suspendCount;
        private int stopCount;
        private int scanCount;
        private boolean movementActive;
        private boolean suspended;
        private UUID retainedTarget = UUID.randomUUID();
        private int completedReturnWindows;
        private boolean checkpointDurable;

        private FixtureExecutor(CompanionDefaultState state, CompanionDefaultExecutionStatus status) {
            this.state = state;
            this.status = status;
        }

        @Override public CompanionDefaultState desiredState() { return this.state; }
        @Override public void start() { this.started = true; this.suspended = false; this.startCount++; }
        @Override public void resume() { this.suspended = false; this.resumeCount++; }
        @Override public Task tick() {
            if (!this.started || this.suspended) return null;
            this.scanCount++;
            this.movementActive = true;
            return this.movement;
        }
        @Override public void suspend() {
            this.suspendCount++;
            this.suspended = true;
            this.movementActive = false;
            this.checkpointDurable = true;
        }
        @Override public void stop() {
            this.stopCount++;
            this.started = false;
            this.suspended = false;
            this.movementActive = false;
            this.retainedTarget = null;
            this.completedReturnWindows = 0;
            this.checkpointDurable = false;
        }
        @Override public CompanionDefaultExecutionStatus status() { return this.status; }

        private final Task movement = new Task() {
            @Override protected void onStart() { }
            @Override protected Task onTick() { return null; }
            @Override protected void onStop(Task interruptTask) { movementActive = false; }
            @Override protected boolean isEqual(Task other) { return this == other; }
            @Override protected String toDebugString() { return "default-state-self-test-movement"; }
        };

        private void seedCheckpoint(UUID target, int completedWindows) {
            this.retainedTarget = target;
            this.completedReturnWindows = completedWindows;
            this.checkpointDurable = false;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
