package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import com.player2.playerengine.state.DefaultStateRuntimeEventGate;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.state.HeroGuardView;
import com.player2.playerengine.trackers.LiveEntityQueryResult;
import com.player2.playerengine.tasks.base.Task;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Anchored HERO epoch with hard no-dig and exact target identity. */
public final class HeroStateExecutor implements DefaultStateExecutor {
    public static final double HERO_DEFENSE_RADIUS = HeroGuardRuntimePolicy.SOFT_RADIUS;
    public static final double HERO_HARD_RADIUS = HeroGuardRuntimePolicy.HARD_RADIUS;

    @FunctionalInterface
    public interface HeroLiveEntityQuery {
        LiveEntityQueryResult query(Vec3 center, double radius, Predicate<Entity> predicate);
    }

    @FunctionalInterface
    interface ReturnTaskFactory {
        HeroReturnToAnchorTask create(HeroGuardTether.AnchorPosition anchor);
    }

    interface RuntimeAccess {
        boolean available();
        Vec3 position();
        BlockPos blockPosition();
        ResourceKey<Level> dimension();
        void suppressDigging();
        void restoreDigging();
        void forceCancelPath();
    }

    interface PursuitFactory {
        PursuitHandle create(Entity target, ResourceKey<Level> anchorDimension, Vec3 anchor, double radius);
    }

    interface PursuitHandle {
        Task task();
        boolean isFinished();
        boolean hardBoundary();
        boolean targetUnreachable();
        boolean isHardValid();
        void resetProgressWindow();
    }

    public record RuntimeDiagnostics(int scanCount, LiveEntityQueryResult.QueryStatus lastQueryStatus,
                                     HeroGuardView.HeroGuardActivity activity,
                                     HeroReturnToAnchorTask.Outcome returnOutcome,
                                     int failedReturnWindows, long retryNotBeforeTick,
                                     boolean retainedTarget) { }

    private final PlayerEngineController controller;
    private final HeroGuardTether tether;
    private final RuntimeAccess runtime;
    private final PursuitFactory pursuitFactory;
    private final Consumer<DefaultStateRuntimeEvent> runtimeEventSink;
    private ResourceKey<Level> anchorDimension;
    private HeroGuardTether.AnchorPosition anchor;
    private PursuitHandle pursuit;
    private HeroReturnToAnchorTask returnTask;
    private final DefaultStateRuntimeEventGate runtimeEventGate = new DefaultStateRuntimeEventGate();
    private final HeroLiveEntityQuery liveQuery;
    private final LongSupplier gameTickSource;
    private final ReturnTaskFactory returnTaskFactory;
    private String reasonToken;
    private HeroGuardView.HeroGuardActivity activity = HeroGuardView.HeroGuardActivity.INACTIVE;
    private int ticksUntilScan;
    private int scanCount;
    private LiveEntityQueryResult.QueryStatus lastQueryStatus = LiveEntityQueryResult.QueryStatus.OK;
    private long returnRetryNotBeforeTick = Long.MIN_VALUE;
    private int completedFailedReturnWindows;
    private boolean suspended;

    public HeroStateExecutor(PlayerEngineController controller) {
        this(controller, HeroGuardTether.pending());
    }

    public HeroStateExecutor(PlayerEngineController controller, HeroGuardTether tether) {
        this(controller, tether, null, null, null);
    }

    HeroStateExecutor(PlayerEngineController controller, HeroGuardTether tether,
                      HeroLiveEntityQuery liveQuery, LongSupplier gameTickSource,
                      ReturnTaskFactory returnTaskFactory) {
        this(controller, tether, liveQuery, gameTickSource, returnTaskFactory,
                controller == null ? null : productionRuntime(controller),
                controller == null ? null : productionPursuitFactory(controller),
                controller == null ? ignored -> { } : controller::reportDefaultStateRuntimeEvent);
    }

    HeroStateExecutor(PlayerEngineController controller, HeroGuardTether tether,
                      HeroLiveEntityQuery liveQuery, LongSupplier gameTickSource,
                      ReturnTaskFactory returnTaskFactory, RuntimeAccess runtime,
                      PursuitFactory pursuitFactory,
                      Consumer<DefaultStateRuntimeEvent> runtimeEventSink) {
        this.tether = Objects.requireNonNull(tether, "tether");
        this.controller = controller;
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.pursuitFactory = Objects.requireNonNull(pursuitFactory, "pursuitFactory");
        this.runtimeEventSink = Objects.requireNonNull(runtimeEventSink, "runtimeEventSink");
        this.liveQuery = liveQuery == null
                ? (center, radius, predicate) -> this.controller.getEntityTracker()
                        .queryClosestLiveEntityWithin(center, radius, predicate) : liveQuery;
        this.gameTickSource = gameTickSource == null
                ? () -> this.controller.getWorld() == null ? 0L : this.controller.getWorld().getGameTime()
                : gameTickSource;
        this.returnTaskFactory = returnTaskFactory == null
                ? anchor -> new HeroReturnToAnchorTask(anchor, HeroReturnToAnchorTask.directDriver(this.controller), null)
                : returnTaskFactory;
    }

    @Override public CompanionDefaultState desiredState() { return CompanionDefaultState.HERO; }

    @Override
    public void start() {
        this.anchor = this.tether.position().orElse(null);
        this.anchorDimension = this.tether.dimension().flatMap(HeroStateExecutor::dimensionKey).orElse(null);
        this.ticksUntilScan = 0;
        this.returnRetryNotBeforeTick = Long.MIN_VALUE;
        this.activity = this.tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                ? HeroGuardView.HeroGuardActivity.PENDING_ANCHOR : HeroGuardView.HeroGuardActivity.WATCHING;
        transitionReason(this.tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                ? DefaultStateRuntimeEvent.HERO_ANCHOR_PENDING : null);
        this.runtime.suppressDigging();
    }

    @Override public void resume() {
        this.runtime.suppressDigging();
        this.suspended = false;
        this.ticksUntilScan = 0;
        if (this.pursuit != null && !isPursuitHardValid()) {
            this.pursuit = null;
            this.ticksUntilScan = 0;
        }
    }

    @Override
    public Task tick() {
        if (this.anchor == null || this.anchorDimension == null
                || this.tether.anchorState() == HeroGuardTether.AnchorState.PENDING) {
            this.activity = HeroGuardView.HeroGuardActivity.PENDING_ANCHOR;
            return null;
        }
        if (!this.runtime.available()) {
            this.activity = HeroGuardView.HeroGuardActivity.WATCHING;
            transitionReason(DefaultStateRuntimeEvent.HERO_SCAN_UNAVAILABLE);
            return null;
        }
        if (!this.runtime.dimension().equals(this.anchorDimension)) {
            clearMovement();
            this.completedFailedReturnWindows = 0;
            this.returnRetryNotBeforeTick = Long.MIN_VALUE;
            this.activity = HeroGuardView.HeroGuardActivity.DIMENSION_MISMATCH;
            transitionReason(DefaultStateRuntimeEvent.HERO_DIMENSION_MISMATCH);
            return null;
        }
        if (this.reasonToken != null
                && this.reasonToken.equals(DefaultStateRuntimeEvent.HERO_DIMENSION_MISMATCH.name())) {
            this.ticksUntilScan = 0;
            transitionReason(null);
        }
        if (this.pursuit != null) {
            if (!this.pursuit.isFinished()) {
                this.activity = HeroGuardView.HeroGuardActivity.PURSUING;
                return this.pursuit.task();
            }
            transitionReason(this.pursuit.hardBoundary()
                    ? DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN
                    : this.pursuit.targetUnreachable()
                    ? DefaultStateRuntimeEvent.HERO_TARGET_UNREACHABLE : DefaultStateRuntimeEvent.HERO_TARGET_LOST);
            this.pursuit = null;
            this.ticksUntilScan = 0;
        }
        long now = this.gameTickSource.getAsLong();
        if (this.returnTask != null && this.returnTask.outcome() == HeroReturnToAnchorTask.Outcome.BLOCKED) {
            this.completedFailedReturnWindows = this.returnTask.failedWindowCount();
            this.returnTask = null;
            this.returnRetryNotBeforeTick = now + HeroGuardRuntimePolicy.RETURN_RETRY_BACKOFF_TICKS;
            this.activity = HeroGuardView.HeroGuardActivity.RETURN_BACKOFF;
            transitionReason(DefaultStateRuntimeEvent.HERO_RETURN_BLOCKED);
        } else if (this.returnTask != null && this.returnTask.outcome() == HeroReturnToAnchorTask.Outcome.ARRIVED) {
            this.returnTask = null;
            this.completedFailedReturnWindows = 0;
            this.activity = HeroGuardView.HeroGuardActivity.WATCHING;
            transitionReason(null);
        }

        boolean bodyInsideHard = HeroGuardRuntimePolicy.insideHard(this.anchor, this.runtime.position());
        if (this.ticksUntilScan <= 0) {
            this.scanCount++;
            LiveEntityQueryResult query = this.liveQuery.query(
                    new Vec3(this.anchor.x(), this.anchor.y(), this.anchor.z()), HERO_DEFENSE_RADIUS,
                    entity -> this.controller == null || HeroTargetPolicy.qualifies(this.controller, entity));
            this.lastQueryStatus = query.status();
            // The current tick performed the query; count only the intervening ticks before the
            // next query so "every 4 ticks" is an actual four-tick cadence (not five).
            this.ticksUntilScan = Math.max(0, HeroGuardRuntimePolicy.SOFT_SCAN_INTERVAL_TICKS - 1);
            if (query.status() == LiveEntityQueryResult.QueryStatus.OK) {
                clearScanAndTargetReasonOnOk();
                // Round 6 (A1 review): with her attack switch off after the guard order, she guards without chasing.
                if (query.target().isPresent() && bodyInsideHard
                        && (this.controller == null || this.controller.isAttackHostilesOn())) {
                    this.pursuit = this.pursuitFactory.create(query.target().orElseThrow(), this.anchorDimension,
                            new Vec3(this.anchor.x(), this.anchor.y(), this.anchor.z()), HERO_HARD_RADIUS);
                    this.activity = HeroGuardView.HeroGuardActivity.PURSUING;
                    transitionReason(null);
                    clearReturnTask();
                    this.completedFailedReturnWindows = 0;
                    this.returnRetryNotBeforeTick = Long.MIN_VALUE;
                    return this.pursuit.task();
                }
            } else {
                transitionReason(query.status() == LiveEntityQueryResult.QueryStatus.WRONG_THREAD
                        ? DefaultStateRuntimeEvent.HERO_SCAN_WRONG_THREAD
                        : DefaultStateRuntimeEvent.HERO_SCAN_UNAVAILABLE);
            }
        } else {
            this.ticksUntilScan--;
        }

        if (this.returnTask != null) {
            this.activity = HeroGuardView.HeroGuardActivity.RETURNING;
            return this.returnTask;
        }
        // A safety overlay can leave the body at the anchor while the executor-owned retry timer is
        // still running. Reconcile that live arrival before evaluating the backoff fence so a stale
        // HERO_RETURN_BLOCKED reason never survives a winning tick at the anchor.
        if (this.activity == HeroGuardView.HeroGuardActivity.RETURN_BACKOFF
                && HeroGuardGeometry.arrived(this.anchor, this.runtime.blockPosition())) {
            this.returnRetryNotBeforeTick = Long.MIN_VALUE;
            this.completedFailedReturnWindows = 0;
            this.activity = HeroGuardView.HeroGuardActivity.WATCHING;
            transitionReason(null);
        }
        if (now >= this.returnRetryNotBeforeTick
                && HeroGuardGeometry.beginReturn(this.anchor, this.runtime.blockPosition())) {
            boolean retryAfterBackoff = this.returnRetryNotBeforeTick != Long.MIN_VALUE;
            if (retryAfterBackoff) {
                this.completedFailedReturnWindows = 0;
                transitionReason(null);
            }
            this.returnTask = this.returnTaskFactory.create(this.anchor);
            if (!retryAfterBackoff && this.completedFailedReturnWindows > 0) {
                this.returnTask.restoreFailedWindowCount(this.completedFailedReturnWindows);
            }
            this.completedFailedReturnWindows = this.returnTask.failedWindowCount();
            this.returnRetryNotBeforeTick = Long.MIN_VALUE;
            this.activity = HeroGuardView.HeroGuardActivity.RETURNING;
            if (!bodyInsideHard) transitionReason(DefaultStateRuntimeEvent.HERO_HARD_TETHER_RETURN);
            return this.returnTask;
        }
        this.activity = this.returnRetryNotBeforeTick > now
                ? HeroGuardView.HeroGuardActivity.RETURN_BACKOFF : HeroGuardView.HeroGuardActivity.WATCHING;
        return null;
    }

    @Override
    public void suspend() {
        this.runtime.restoreDigging();
        this.suspended = true;
        if (this.pursuit != null) this.pursuit.resetProgressWindow();
        if (this.returnTask != null) {
            this.completedFailedReturnWindows = this.returnTask.failedWindowCount();
            this.returnTask.resetProgressWindow();
            if (this.returnTask.outcome() == HeroReturnToAnchorTask.Outcome.BLOCKED) {
                // A safety overlay may arrive in the same tick that the movement task reaches its
                // terminal window. Convert that terminal child into the executor-owned backoff
                // checkpoint so resume cannot attempt to restore an already-exhausted task.
                this.completedFailedReturnWindows = 0;
                this.returnRetryNotBeforeTick = this.gameTickSource.getAsLong()
                        + HeroGuardRuntimePolicy.RETURN_RETRY_BACKOFF_TICKS;
                transitionReason(DefaultStateRuntimeEvent.HERO_RETURN_BLOCKED);
            }
            // The chain stops and detaches the movement task during a safety overlay. Recreate
            // it on the next winning tick so the checkpointed failure count is not overwritten
            // by a stopped task's zero-valued onStart state.
            this.returnTask = null;
        }
        this.runtime.forceCancelPath();
    }

    @Override
    public void stop() {
        this.runtime.restoreDigging();
        this.pursuit = null;
        this.returnTask = null;
        this.completedFailedReturnWindows = 0;
        this.returnRetryNotBeforeTick = Long.MIN_VALUE;
        this.activity = HeroGuardView.HeroGuardActivity.INACTIVE;
        transitionReason(null);
        this.runtime.forceCancelPath();
    }

    @Override public CompanionDefaultExecutionStatus status() {
        return this.activity == HeroGuardView.HeroGuardActivity.PENDING_ANCHOR
                || this.activity == HeroGuardView.HeroGuardActivity.DIMENSION_MISMATCH
                ? CompanionDefaultExecutionStatus.APPLY_PENDING
                : CompanionDefaultExecutionStatus.ACTIVE_HERO;
    }

    @Override public Optional<String> controlledReasonToken() { return Optional.ofNullable(this.reasonToken); }

    @Override public Optional<HeroGuardView> heroGuardView() {
        return Optional.of(new HeroGuardView(this.tether, this.activity, Optional.ofNullable(this.reasonToken)));
    }

    RuntimeDiagnostics runtimeDiagnosticsForSelfTest() {
        return new RuntimeDiagnostics(this.scanCount, this.lastQueryStatus, this.activity,
                this.returnTask == null ? HeroReturnToAnchorTask.Outcome.RUNNING : this.returnTask.outcome(),
                this.completedFailedReturnWindows, this.returnRetryNotBeforeTick, this.pursuit != null);
    }

    private static RuntimeAccess productionRuntime(PlayerEngineController controller) {
        return new RuntimeAccess() {
            private boolean savedAllowBreak;
            private boolean allowBreakCaptured;
            @Override public boolean available() {
                return controller.getWorld() != null && controller.getPlayer() != null;
            }
            @Override public Vec3 position() { return controller.getPlayer().position(); }
            @Override public BlockPos blockPosition() { return controller.getPlayer().blockPosition(); }
            @Override public ResourceKey<Level> dimension() { return controller.getWorld().dimension(); }
            @Override public void suppressDigging() {
                if (!allowBreakCaptured) {
                    savedAllowBreak = controller.getBaritoneSettings().allowBreak.get();
                    allowBreakCaptured = true;
                }
                controller.getBaritoneSettings().allowBreak.set(false);
            }
            @Override public void restoreDigging() {
                if (allowBreakCaptured) {
                    controller.getBaritoneSettings().allowBreak.set(savedAllowBreak);
                    allowBreakCaptured = false;
                }
            }
            @Override public void forceCancelPath() {
                controller.getBaritone().getPathingBehavior().forceCancel();
            }
        };
    }

    private static PursuitFactory productionPursuitFactory(PlayerEngineController controller) {
        return (target, dimension, anchor, radius) -> {
            HeroExactTargetPursuit pursuit = new HeroExactTargetPursuit(target, dimension, anchor, radius);
            return new PursuitHandle() {
                @Override public Task task() { return pursuit; }
                @Override public boolean isFinished() { return pursuit.isFinished(); }
                @Override public boolean hardBoundary() { return pursuit.hardBoundary(); }
                @Override public boolean targetUnreachable() { return pursuit.targetUnreachable(); }
                @Override public boolean isHardValid() { return pursuit.isHardValid(controller); }
                @Override public void resetProgressWindow() { pursuit.resetProgressWindow(); }
            };
        };
    }

    private void transitionReason(DefaultStateRuntimeEvent reason) {
        this.reasonToken = reason == null ? null : reason.name();
        long gameTick = this.gameTickSource.getAsLong();
        this.runtimeEventGate.observeHeroReason(reason, gameTick)
                .ifPresent(this.runtimeEventSink);
    }

    private void clearScanAndTargetReasonOnOk() {
        if (this.reasonToken != null
                && (this.reasonToken.equals(DefaultStateRuntimeEvent.HERO_SCAN_WRONG_THREAD.name())
                || this.reasonToken.equals(DefaultStateRuntimeEvent.HERO_SCAN_UNAVAILABLE.name())
                || this.reasonToken.equals(DefaultStateRuntimeEvent.HERO_TARGET_LOST.name())
                || this.reasonToken.equals(DefaultStateRuntimeEvent.HERO_TARGET_UNREACHABLE.name()))) {
            transitionReason(null);
        }
    }

    private static Optional<ResourceKey<Level>> dimensionKey(String token) {
        ResourceLocation location = ResourceLocation.tryParse(token);
        return location == null ? Optional.empty() : Optional.of(ResourceKey.create(Registries.DIMENSION, location));
    }

    private boolean isPursuitHardValid() {
        return this.pursuit != null && this.pursuit.isHardValid();
    }

    private void clearReturnTask() {
        if (this.returnTask != null && !this.returnTask.stopped()) this.returnTask.stop();
        this.returnTask = null;
    }

    private void clearMovement() {
        this.pursuit = null;
        clearReturnTask();
        this.runtime.forceCancelPath();
    }

}
