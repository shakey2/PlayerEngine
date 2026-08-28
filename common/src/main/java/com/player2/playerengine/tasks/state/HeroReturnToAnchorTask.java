package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.pathing.goals.HeroAnchorRadiusGoal;
import com.player2.playerengine.automaton.api.process.ICustomGoalProcess;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.progresscheck.MovementProgressChecker;

import java.util.Objects;
import java.util.function.Supplier;

/** Dedicated direct-goal return task with no child/recovery/wander movement. */
public final class HeroReturnToAnchorTask extends Task {
    public static final double RETURN_PROGRESS_WINDOW_SECONDS = HeroGuardRuntimePolicy.RETURN_PROGRESS_WINDOW_SECONDS;
    public static final double RETURN_MIN_PROGRESS_BLOCKS = HeroGuardRuntimePolicy.RETURN_MIN_PROGRESS_BLOCKS;
    public static final int RETURN_FAILED_WINDOW_LIMIT = HeroGuardRuntimePolicy.RETURN_FAILED_WINDOW_LIMIT;
    public static final long RETURN_RETRY_BACKOFF_TICKS = HeroGuardRuntimePolicy.RETURN_RETRY_BACKOFF_TICKS;

    public enum Outcome { RUNNING, ARRIVED, BLOCKED }

    interface ReturnPathDriver {
        void setGoalAndPath(HeroAnchorRadiusGoal goal);
        void cancel();
        boolean active();
    }

    interface ProgressWindow {
        boolean hasProgress(PlayerEngineController controller);
        void reset();
    }

    /**
     * Small body/world seam used by deterministic executor tests. Production construction still
     * resolves the live player through the controller adapter, while tests can drive arrival and
     * movement failure without manufacturing a Minecraft client world.
     */
    interface ReturnBodyAccess {
        boolean available();
        net.minecraft.core.BlockPos blockPosition();
    }

    private final com.player2.playerengine.state.HeroGuardTether.AnchorPosition anchor;
    private ReturnPathDriver pathDriver;
    private final ProgressWindow progress;
    private final Supplier<ProgressWindow> progressFactory;
    private final ReturnBodyAccess bodyAccess;
    private Outcome outcome = Outcome.RUNNING;
    private int failedWindows;
    private boolean goalIssued;

    public HeroReturnToAnchorTask(com.player2.playerengine.state.HeroGuardTether.AnchorPosition anchor) {
        this(anchor, null, null, null);
    }

    HeroReturnToAnchorTask(com.player2.playerengine.state.HeroGuardTether.AnchorPosition anchor,
                           ReturnPathDriver pathDriver, Supplier<ProgressWindow> progressFactory) {
        this(anchor, pathDriver, progressFactory, null);
    }

    HeroReturnToAnchorTask(com.player2.playerengine.state.HeroGuardTether.AnchorPosition anchor,
                           ReturnPathDriver pathDriver, Supplier<ProgressWindow> progressFactory,
                           ReturnBodyAccess bodyAccess) {
        this.anchor = Objects.requireNonNull(anchor, "anchor");
        this.pathDriver = pathDriver;
        this.progressFactory = progressFactory == null
                ? () -> new MovementProgressAdapter() : progressFactory;
        this.bodyAccess = bodyAccess;
        this.progress = this.progressFactory.get();
    }

    public Outcome outcome() { return this.outcome; }
    public int failedWindowCount() { return this.failedWindows; }
    public com.player2.playerengine.state.HeroGuardTether.AnchorPosition anchor() { return this.anchor; }

    void resetProgressWindow() {
        this.progress.reset();
        this.goalIssued = false;
    }

    void restoreFailedWindowCount(int count) {
        if (count < 0 || count >= RETURN_FAILED_WINDOW_LIMIT) throw new IllegalArgumentException("count");
        this.failedWindows = count;
    }

    @Override
    protected void onStart() {
        this.outcome = Outcome.RUNNING;
        this.goalIssued = false;
        this.progress.reset();
    }

    @Override
    protected Task onTick() {
        if (this.outcome != Outcome.RUNNING) return null;
        ReturnBodyAccess body = this.bodyAccess != null ? this.bodyAccess : controllerBody(this.controller);
        if (body == null || !body.available()) return null;
        if (this.pathDriver == null) {
            if (this.controller == null) return null;
            this.pathDriver = directDriver(this.controller);
        }
        if (HeroGuardGeometry.arrived(this.anchor, body.blockPosition())) {
            this.outcome = Outcome.ARRIVED;
            cleanupPath();
            return null;
        }
        if (!this.goalIssued || !this.pathDriver.active()) {
            this.pathDriver.setGoalAndPath(new HeroAnchorRadiusGoal(this.anchor, 3.0D));
            this.goalIssued = true;
        }
        if (!this.progress.hasProgress(this.controller)) {
            this.progress.reset();
            this.failedWindows++;
            if (this.failedWindows >= RETURN_FAILED_WINDOW_LIMIT) {
                this.outcome = Outcome.BLOCKED;
                cleanupPath();
            }
        }
        return null;
    }

    @Override
    protected void onStop(Task interruptTask) {
        cleanupPath();
    }

    @Override
    public boolean isFinished() {
        return this.outcome != Outcome.RUNNING;
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof HeroReturnToAnchorTask task && task.anchor.equals(this.anchor);
    }

    @Override
    protected String toDebugString() { return "Hero return to exact anchor"; }

    private void cleanupPath() {
        if (this.pathDriver != null) this.pathDriver.cancel();
        this.goalIssued = false;
    }

    private final class MovementProgressAdapter implements ProgressWindow {
        private final MovementProgressChecker checker = new MovementProgressChecker(1);

        @Override public boolean hasProgress(PlayerEngineController controller) {
            return this.checker.check(controller);
        }

        @Override public void reset() { this.checker.reset(); }
    }

    static ReturnPathDriver directDriver(PlayerEngineController controller) {
        Objects.requireNonNull(controller, "controller");
        return new ReturnPathDriver() {
            private boolean active;
            @Override public void setGoalAndPath(HeroAnchorRadiusGoal goal) {
                ICustomGoalProcess process = controller.getBaritone().getCustomGoalProcess();
                process.setGoalAndPath(goal);
                this.active = true;
            }
            @Override public void cancel() {
                controller.getBaritone().getCustomGoalProcess().onLostControl();
                controller.getBaritone().getPathingBehavior().forceCancel();
                this.active = false;
            }
            @Override public boolean active() {
                return this.active && controller.getBaritone().getCustomGoalProcess().isActive();
            }
        };
    }

    private static ReturnBodyAccess controllerBody(PlayerEngineController controller) {
        if (controller == null) return null;
        return new ReturnBodyAccess() {
            @Override public boolean available() {
                return controller.getWorld() != null && controller.getPlayer() != null;
            }

            @Override public net.minecraft.core.BlockPos blockPosition() {
                return controller.getPlayer().blockPosition();
            }
        };
    }
}
