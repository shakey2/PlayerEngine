package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalNear;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.CustomBaritoneGoalTask;
import net.minecraft.core.BlockPos;

/**
 * Walks to within {@code range} blocks of a mining target, with the background pathfinder. {@link MineBlockTask} owns
 * every limit and decides with its path admission what the walk may do: it never places a block and never breaks a
 * protected one.
 */
class MineApproachTask extends CustomBaritoneGoalTask {
    /** Two searches from the same place find the same. */
    private static final int MAX_LOSSES = 2;

    private final BlockPos target;
    private final int range;
    private boolean requested;
    private BlockPos lostAt;
    private int losses;

    MineApproachTask(BlockPos target, int range) {
        super(false);
        this.target = target.immutable();
        this.range = range;
    }

    /** The pathfinder found no way on, twice from the same place. */
    boolean noWayOn() {
        return losses >= MAX_LOSSES;
    }

    @Override
    protected Task onTick() {
        var process = controller.getBaritone().getCustomGoalProcess();
        if (requested && !process.isActive() && !isFinished()) {
            requested = false;
            BlockPos feet = controller.getPlayer().blockPosition().immutable();
            losses = feet.equals(lostAt) ? losses + 1 : 1;
            lostAt = feet;
        }
        if (noWayOn()) return null;
        Task child = super.onTick();
        if (process.isActive()) requested = true;
        return child;
    }

    /** The random shimmy would attack blocks the walk may not break. */
    @Override
    protected Task getFenceUnstuckTask() {
        return null;
    }

    @Override
    protected Goal newGoal(PlayerEngineController mod) {
        return new GoalNear(target, range);
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof MineApproachTask walk && walk.target.equals(target) && walk.range == range;
    }

    @Override
    protected String toDebugString() {
        return "Walking to within " + range + " of " + target.toShortString();
    }
}
