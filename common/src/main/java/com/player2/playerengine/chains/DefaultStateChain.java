package com.player2.playerengine.chains;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStateView;
import com.player2.playerengine.state.CompanionDefaultStatePolicy;
import com.player2.playerengine.state.CompanionDefaultStateService;
import com.player2.playerengine.state.HeroGuardView;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.state.DefaultStateExecutor;
import com.player2.playerengine.tasks.state.FollowOwnerStateExecutor;
import com.player2.playerengine.tasks.state.HeroStateExecutor;
import com.player2.playerengine.tasks.state.IdleStateExecutor;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Priority-1 callback-free baseline policy chain. Foreground callback ownership stays in UserTaskChain. */
public final class DefaultStateChain extends TaskChain {
    public static final float DEFAULT_STATE_PRIORITY = 1.0F;
    private static final Logger LOGGER = LogManager.getLogger();
    /** Frames the stop and detach log lines skip: this chain, TaskChain and the default-state service's plumbing. */
    private static final Set<String> CHAIN_CLASSES = Set.of(DefaultStateChain.class.getName(),
            TaskChain.class.getName());
    private static final String SERVICE_CLASS = CompanionDefaultStateService.class.getName();

    private final TaskRunner runner;
    private final Function<CompanionDefaultState, DefaultStateExecutor> executorFactory;
    private UUID ownerUuid;
    private CompanionDefaultState desiredState = CompanionDefaultState.IDLE;
    /** Explicit fence: revision zero is valid persisted data, so it cannot double as an unbound sentinel. */
    private long desiredRevision;
    private Optional<HeroGuardTether> heroGuard = Optional.empty();
    private long executorRevision = -1L;
    private DefaultStateExecutor executor;
    private Task movementTask;
    private boolean bound;
    private boolean lifecycleActive;
    private boolean executorStarted;
    private boolean safetySuspended;
    private boolean foregroundReleasePending;
    private boolean policyConflict;
    private boolean policyApplied;
    /** What the body does instead of the saved state, or null. Never part of the policy and never saved. */
    private BodyOverride bodyOverride;
    /** Who stopped it last, for the log line when it starts again. */
    private String lastStopCause = "unknown";

    private record BodyOverride(CompanionDefaultState state, Optional<HeroGuardTether> tether) {}

    public enum PolicyApplyResult {
        APPLIED,
        IGNORED_STALE,
        IDEMPOTENT,
        REJECTED_EQUAL_REVISION_CONFLICT
    }

    public DefaultStateChain(TaskRunner runner) {
        this(runner, null);
    }

    /** Package-visible deterministic executor seam used only by the scheduler contract self-test. */
    DefaultStateChain(TaskRunner runner,
                      Function<CompanionDefaultState, DefaultStateExecutor> executorFactory) {
        super(runner);
        this.runner = Objects.requireNonNull(runner, "runner");
        this.executorFactory = executorFactory;
    }

    public synchronized void bind(UUID ownerUuid, CompanionDefaultState desiredState, long revision) {
        CompanionDefaultStatePolicy policy = desiredState == CompanionDefaultState.HERO
                ? CompanionDefaultStatePolicy.hero(revision, HeroGuardTether.pending())
                : CompanionDefaultStatePolicy.empty(desiredState, revision);
        bind(ownerUuid, policy);
    }

    public synchronized void bind(UUID ownerUuid, CompanionDefaultStatePolicy policy) {
        this.ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
        this.bound = true;
        this.lifecycleActive = true;
        applyPersistedPolicy(policy);
    }

    /** Applies an already-persisted exact revision; this method never allocates or writes a revision. */
    public synchronized CompanionDefaultExecutionStatus applyDesiredState(
            CompanionDefaultState desiredState, long revision) {
        Optional<HeroGuardTether> tether = desiredState == CompanionDefaultState.HERO
                ? (this.heroGuard.isPresent() ? this.heroGuard : Optional.of(HeroGuardTether.pending()))
                : Optional.empty();
        return switch (applyPersistedPolicy(new CompanionDefaultStatePolicy(desiredState, revision, tether))) {
            case APPLIED, IDEMPOTENT -> observedStatus();
            case IGNORED_STALE, REJECTED_EQUAL_REVISION_CONFLICT -> observedStatus();
        };
    }

    /** Applies a complete persisted policy with strict revision/equality fences. */
    public synchronized PolicyApplyResult applyPersistedPolicy(CompanionDefaultStatePolicy policy) {
        Objects.requireNonNull(policy, "policy");
        if (!this.policyApplied) {
            this.policyConflict = false;
            stopExecutor(false);
            this.desiredState = policy.desiredState();
            this.desiredRevision = policy.persistenceRevision();
            this.heroGuard = policy.heroGuard();
            this.policyApplied = true;
            this.executor = createBodyExecutor();
            this.executorRevision = this.executor == null ? -1L : policy.persistenceRevision();
            return PolicyApplyResult.APPLIED;
        }
        if (policy.persistenceRevision() < this.desiredRevision) return PolicyApplyResult.IGNORED_STALE;
        CompanionDefaultStatePolicy current = currentPolicy();
        if (policy.persistenceRevision() == this.desiredRevision) {
            if (policy.equals(current)) {
                if (this.policyConflict) {
                    // The accepted policy was left intact while the conflicting equal-revision
                    // apply stopped its executor. An identity-matched reconcile clears that
                    // runtime fault and reconstructs the exact accepted policy without a write.
                    this.policyConflict = false;
                    stopExecutor(false);
                    this.executor = createBodyExecutor();
                    this.executorRevision = this.executor == null ? -1L : policy.persistenceRevision();
                }
                return PolicyApplyResult.IDEMPOTENT;
            }
            this.policyConflict = true;
            stopExecutor(false);
            return PolicyApplyResult.REJECTED_EQUAL_REVISION_CONFLICT;
        }
        this.policyConflict = false;
        stopExecutor(false);
        this.desiredState = policy.desiredState();
        this.desiredRevision = policy.persistenceRevision();
        this.heroGuard = policy.heroGuard();
        this.executor = createBodyExecutor();
        this.executorRevision = this.executor == null ? -1L : policy.persistenceRevision();
        return PolicyApplyResult.APPLIED;
    }

    /**
     * Makes the body run {@code state} while the saved policy, its revision and its guard place stay as they are.
     * {@code tether} is needed for HERO and ignored otherwise. Holds until {@link #clearBodyOverride()}, also
     * across a detach and a new bind.
     */
    public synchronized void setBodyOverride(CompanionDefaultState state, HeroGuardTether tether) {
        Objects.requireNonNull(state, "state");
        changeBody(new BodyOverride(state, state == CompanionDefaultState.HERO
                ? Optional.of(Objects.requireNonNull(tether, "tether")) : Optional.empty()));
    }

    /** The body goes back to the saved state. */
    public synchronized void clearBodyOverride() {
        changeBody(null);
    }

    private void changeBody(BodyOverride next) {
        CompanionDefaultState priorState = bodyState();
        Optional<HeroGuardTether> priorTether = bodyTether();
        this.bodyOverride = next;
        // The same state at the same place keeps the running executor and its progress.
        if (!this.policyApplied || this.policyConflict
                || (priorState == bodyState() && priorTether.equals(bodyTether()))) return;
        stopExecutor(false);
        // A stopped chain gets its executor from resumeBoundPolicy().
        if (!this.lifecycleActive) return;
        this.executor = createBodyExecutor();
        this.executorRevision = this.executor == null ? -1L : this.desiredRevision;
    }

    /** The state the body runs: the override if there is one, else the saved state. */
    CompanionDefaultState bodyState() {
        return this.bodyOverride == null ? this.desiredState : this.bodyOverride.state();
    }

    /** The guard place that belongs to {@link #bodyState()}. */
    Optional<HeroGuardTether> bodyTether() {
        return this.bodyOverride == null ? this.heroGuard : this.bodyOverride.tether();
    }

    public synchronized CompanionDefaultStatePolicy currentPolicy() {
        return new CompanionDefaultStatePolicy(this.desiredState, this.desiredRevision, this.heroGuard);
    }

    /** New work may restart a stopped executor, but never recreate a detached body's authority. */
    public synchronized void resumeBoundPolicy() {
        if (!this.bound || this.lifecycleActive || this.policyConflict) return;
        if (this.executor == null) this.executor = createBodyExecutor();
        this.executorRevision = this.executor == null ? -1L : this.desiredRevision;
        this.lifecycleActive = true;
    }

    /**
     * The runner asks this on each of its ticks. A bound chain that was stopped while the runner stayed on (enchanting
     * recovery stops only the current chain) starts again: autonomy calls only while this chain runs, and the saved
     * state is the body's baseline. Every deliberate stop also turns the runner off or detaches the chain, and the
     * runner does not tick while the body is quarantined, so this never undoes one. Returns true when it restarted.
     */
    public synchronized boolean resumeIfStoppedUnderActiveRunner() {
        if (!this.bound || this.lifecycleActive || this.policyConflict || !this.runner.isActive()) return false;
        resumeBoundPolicy();
        LOGGER.info("[FollowDiag] DEFAULT-STATE-RESUMED controller={}: stopped while the runner stayed on (by {})",
                TaskRunner.diagnosticControllerIdentity(this.controller), this.lastStopCause);
        return true;
    }

    public synchronized void detach() {
        if (this.bound) {
            LOGGER.info("[FollowDiag] DEFAULT-STATE-DETACH controller={} by={}",
                    TaskRunner.diagnosticControllerIdentity(this.controller), stopCaller());
        }
        stopExecutor(true);
        this.bound = false;
        this.lifecycleActive = false;
        this.policyApplied = false;
        this.ownerUuid = null;
    }

    public synchronized CompanionDefaultStateView currentView() {
        CompanionDefaultExecutionStatus status = observedStatus();
        Optional<String> reason = this.executor == null ? Optional.empty()
                : this.executor.controlledReasonToken();
        boolean overridden = this.bodyOverride != null;
        // With an override the saved guard does not run, so the running executor says nothing about it.
        Optional<HeroGuardView> hero = this.heroGuard.map(tether -> this.executor == null || overridden
                ? HeroGuardView.inactive(tether)
                : this.executor.heroGuardView().orElse(HeroGuardView.inactive(tether)));
        boolean pending = !overridden && this.desiredState == CompanionDefaultState.HERO
                && this.heroGuard.map(tether -> tether.anchorState() == HeroGuardTether.AnchorState.PENDING)
                .orElse(false);
        if (hero.isPresent() && this.policyConflict) {
            status = CompanionDefaultExecutionStatus.APPLY_FAILED;
            reason = Optional.of("POLICY_REVISION_CONFLICT");
            hero = hero.map(view -> view.withActivity(
                    HeroGuardView.HeroGuardActivity.APPLY_FAILED,
                    Optional.of("POLICY_REVISION_CONFLICT")));
        } else if (pending) {
            status = this.bound ? CompanionDefaultExecutionStatus.APPLY_PENDING
                    : CompanionDefaultExecutionStatus.UNLOADED;
            reason = Optional.of("HERO_ANCHOR_PENDING");
            hero = hero.map(view -> view.withActivity(
                    HeroGuardView.HeroGuardActivity.PENDING_ANCHOR,
                    Optional.of("HERO_ANCHOR_PENDING")));
        } else if (!overridden && hero.isPresent() && (status == CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND
                || status == CompanionDefaultExecutionStatus.PREEMPTED_SAFETY)) {
            HeroGuardView.HeroGuardActivity activity = status
                    == CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND
                    ? HeroGuardView.HeroGuardActivity.DEFERRED_FOREGROUND
                    : HeroGuardView.HeroGuardActivity.PREEMPTED_SAFETY;
            hero = hero.map(view -> view.withActivity(activity, Optional.empty()));
            reason = Optional.empty();
        } else if (!overridden && hero.isPresent() && (status == CompanionDefaultExecutionStatus.UNLOADED
                || status == CompanionDefaultExecutionStatus.STOPPED)) {
            hero = hero.map(view -> view.withActivity(HeroGuardView.HeroGuardActivity.INACTIVE,
                    Optional.empty()));
            reason = Optional.empty();
        }
        return new CompanionDefaultStateView(this.desiredState, status,
                this.desiredRevision, reason, hero);
    }

    /**
     * Round 6 (A1 review): she means to follow her owner: the state that her body takes (an order or the saved default
     * state) is FOLLOW_OWNER, also while she waits for the owner, a safety overlay runs or the state is still pending; not
     * after a stop, unloaded or a failed application.
     */
    public synchronized boolean followsOwnerIntent() {
        CompanionDefaultExecutionStatus status = observedStatus();
        return this.bound && bodyState() == CompanionDefaultState.FOLLOW_OWNER
                && status != CompanionDefaultExecutionStatus.STOPPED
                && status != CompanionDefaultExecutionStatus.UNLOADED
                && status != CompanionDefaultExecutionStatus.APPLY_FAILED;
    }

    public synchronized boolean isHeroActuallyExecuting() {
        return heroExecutionGate(bodyState(), this.executorStarted,
                this.lifecycleActive, this.runner.isActive(), this.runner.isCurrentChain(this),
                this.desiredRevision, this.executorRevision, observedStatus());
    }

    static boolean heroExecutionGate(CompanionDefaultState desiredState, boolean executorStarted,
                                     boolean lifecycleActive, boolean runnerActive, boolean isCurrentWinner,
                                     long persistedDesiredRevision, long runningExecutorRevision,
                                     CompanionDefaultExecutionStatus observedStatus) {
        return desiredState == CompanionDefaultState.HERO && executorStarted && lifecycleActive && runnerActive
                && persistedDesiredRevision == runningExecutorRevision
                && isCurrentWinner && observedStatus == CompanionDefaultExecutionStatus.ACTIVE_HERO;
    }

    public synchronized long desiredRevision() { return this.desiredRevision; }

    /** Scheduler observation seam needed for safety -> foreground transitions while default is not cached. */
    public synchronized void observeSchedulerWinner(TaskChain winner) {
        if (winnerRequiresFreshEpoch(winner)) this.foregroundReleasePending = true;
    }

    static boolean winnerRequiresFreshEpoch(TaskChain winner) {
        return winner instanceof UserTaskChain;
    }

    @Override
    protected synchronized void onTick() {
        if (!isActive() || this.executor == null) return;
        if (this.foregroundReleasePending) {
            stopExecutor(false);
            this.executor = createBodyExecutor();
            this.executorRevision = this.executor == null ? -1L : this.desiredRevision;
            this.foregroundReleasePending = false;
        }
        if (!this.executorStarted) {
            this.executor.start();
            this.executorStarted = true;
        } else if (this.safetySuspended) {
            this.executor.resume();
        }
        this.safetySuspended = false;
        Task proposed = this.executor.tick();
        tickMovementTask(proposed);
    }

    @Override
    protected synchronized void onStop() {
        if (this.bound && this.lifecycleActive) {
            // Disk log only, once per stop: names who stopped it, so a stop that leaves the body standing is traceable.
            this.lastStopCause = stopCaller();
            LOGGER.info("[FollowDiag] DEFAULT-STATE-STOP controller={} runnerActive={} by={}",
                    TaskRunner.diagnosticControllerIdentity(this.controller), this.runner.isActive(),
                    this.lastStopCause);
        }
        stopExecutor(true);
        this.lifecycleActive = false;
    }

    /** The three nearest callers outside the skipped frames, nearest first, for the stop and detach log lines. */
    private static String stopCaller() {
        try {
            return StackWalker.getInstance().walk(frames -> frames
                    .filter(frame -> !CHAIN_CLASSES.contains(frame.getClassName())
                            && !frame.getClassName().startsWith(SERVICE_CLASS))
                    .limit(3)
                    .map(frame -> frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                            + "." + frame.getMethodName())
                    .collect(Collectors.joining(" < ")));
        } catch (RuntimeException unavailable) {
            return "unknown";
        }
    }

    @Override
    public synchronized void onInterrupt(TaskChain other) {
        clearMovementTask();
        if (this.executor == null || !this.executorStarted) return;
        if (other instanceof UserTaskChain) {
            // Foreground completion starts a fresh runtime executor while retaining persisted HERO policy.
            this.executor.stop();
            this.executorStarted = false;
            this.safetySuspended = false;
            this.executor = createBodyExecutor();
            this.executorRevision = this.executor == null ? -1L : this.desiredRevision;
            this.foregroundReleasePending = false;
        } else {
            // Safety work is transient. Preserve executor epoch metadata while quiescing movement/dig state.
            this.executor.suspend();
            this.safetySuspended = true;
        }
    }

    @Override public synchronized float getPriority() { return DEFAULT_STATE_PRIORITY; }

    @Override
    public synchronized boolean isActive() {
        return this.bound && this.lifecycleActive && this.executor != null && this.runner.isActive();
    }

    @Override public String getName() { return "Default State Chain"; }

    private CompanionDefaultExecutionStatus observedStatus() {
        if (!this.bound) return CompanionDefaultExecutionStatus.UNLOADED;
        if (this.policyConflict) return CompanionDefaultExecutionStatus.APPLY_FAILED;
        if (!this.lifecycleActive || !this.runner.isActive()) return CompanionDefaultExecutionStatus.STOPPED;
        if (this.runner.isCurrentChain(this)) {
            return this.executor == null || !this.executorStarted
                    ? CompanionDefaultExecutionStatus.APPLY_PENDING : this.executor.status();
        }
        if (this.controller != null && this.controller.getUserTaskChain().hasActiveForegroundTask()) {
            return CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND;
        }
        if (this.runner.getCurrentTaskChain() != null) {
            return CompanionDefaultExecutionStatus.PREEMPTED_SAFETY;
        }
        return CompanionDefaultExecutionStatus.APPLY_PENDING;
    }

    /** The one place that builds an executor, so every path honours the override. */
    private DefaultStateExecutor createBodyExecutor() {
        CompanionDefaultState state = bodyState();
        if (this.executorFactory != null) return this.executorFactory.apply(state);
        if (this.controller == null) return null;
        return switch (state) {
            case IDLE -> new IdleStateExecutor(this.controller);
            case HERO -> new HeroStateExecutor(this.controller, bodyTether().orElseThrow());
            case FOLLOW_OWNER -> new FollowOwnerStateExecutor(this.controller,
                    Objects.requireNonNull(this.ownerUuid, "ownerUuid"));
        };
    }

    private void tickMovementTask(Task proposed) {
        if (this.movementTask != null && (this.movementTask.isFinished() || this.movementTask.stopped())) {
            clearMovementTask();
        }
        if (proposed == null) {
            clearMovementTask();
            return;
        }
        if (this.movementTask == null || !this.movementTask.equals(proposed)) {
            clearMovementTask();
            this.movementTask = proposed;
            this.movementTask.reset();
        }
        this.movementTask.tick(this);
    }

    private void clearMovementTask() {
        if (this.movementTask != null && !this.movementTask.stopped()) this.movementTask.stop();
        this.movementTask = null;
    }

    private void stopExecutor(boolean lifecycleStop) {
        clearMovementTask();
        if (this.executor != null && this.executorStarted) this.executor.stop();
        this.executorStarted = false;
        this.safetySuspended = false;
        this.executor = null;
        this.executorRevision = -1L;
        this.foregroundReleasePending = false;
        if (lifecycleStop) this.lifecycleActive = false;
    }
}
