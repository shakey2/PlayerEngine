package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalNear;
import com.player2.playerengine.tasks.base.ITaskRequiresGrounded;
import com.player2.playerengine.tasks.base.Task;
import net.minecraft.core.BlockPos;

/**
 * Paths until the bot's feet block lies within {@code maxBlocks} (Euclidean) of {@code center}.
 * Unlike {@link GetToBlockTask} with {@link com.player2.playerengine.automaton.api.pathing.goals.GoalBlock},
 * this does not require standing on one exact block, which avoids long detours when placing against
 * supports from the side.
 */
public class ApproachNearBlockPosTask extends CustomBaritoneGoalTask implements ITaskRequiresGrounded {

    private final BlockPos center;
    private final int maxBlocks;
    private final boolean nonDestructive;
    private boolean allowBreakCaptured;
    private boolean savedAllowBreak;
    private boolean routeFailed;
    private boolean pathRequested;

    public ApproachNearBlockPosTask(BlockPos center, int maxBlocks) {
        this(center, maxBlocks, false);
    }

    /**
     * Creates an approach whose path calculation may not break blocks.  This is used by exact
     * mutation tasks while they are still approaching a frozen target; ordinary approaches retain
     * Baritone's historical setting behavior.
     */
    public ApproachNearBlockPosTask(BlockPos center, int maxBlocks, boolean nonDestructive) {
        super(false);
        this.center = center.immutable();
        this.maxBlocks = Math.max(1, maxBlocks);
        this.nonDestructive = nonDestructive;
    }

    @Override
    protected void onStart() {
        if (this.nonDestructive) {
            this.savedAllowBreak = this.controller.getBaritoneSettings().allowBreak.get();
            this.allowBreakCaptured = true;
            this.controller.getBaritoneSettings().allowBreak.set(false);
        }
        try {
            super.onStart();
        } catch (RuntimeException failure) {
            restoreAllowBreak();
            throw failure;
        }
    }

    @Override
    protected Task onTick() {
        if (this.nonDestructive && this.pathRequested && !this.isFinished()
                && this.controller.getBaritone().getPathingBehavior().calcFailedLastTick()) {
            this.routeFailed = true;
            this.setDebugState("non_destructive_route_unavailable");
            return null;
        }
        Task next = super.onTick();
        if (this.nonDestructive && !this.isFinished()) {
            this.pathRequested = true;
        }
        return next;
    }

    /** True when Baritone could not find a route without breaking blocks. */
    public boolean routeFailed() {
        return this.routeFailed;
    }

    public boolean isNonDestructive() {
        return this.nonDestructive;
    }

    @Override
    public boolean isFinished() {
        return this.routeFailed || super.isFinished();
    }

    @Override
    public void reset() {
        restoreAllowBreak();
        this.routeFailed = false;
        this.pathRequested = false;
        super.reset();
    }

    @Override
    protected void onStop(Task interruptTask) {
        try {
            super.onStop(interruptTask);
        } finally {
            restoreAllowBreak();
        }
    }

    private void restoreAllowBreak() {
        if (this.allowBreakCaptured && this.controller != null) {
            this.controller.getBaritoneSettings().allowBreak.set(this.savedAllowBreak);
            this.allowBreakCaptured = false;
        }
    }

    @Override
    protected Goal newGoal(PlayerEngineController mod) {
        return new GoalNear(this.center, this.maxBlocks);
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof ApproachNearBlockPosTask t
                && t.center.equals(this.center)
                && t.maxBlocks == this.maxBlocks
                && t.nonDestructive == this.nonDestructive;
    }

    @Override
    protected String toDebugString() {
        return "ApproachNearBlockPosTask center=" + this.center + " maxBlocks=" + this.maxBlocks;
    }
}
