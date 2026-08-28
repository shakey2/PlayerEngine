package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.tasks.base.Task;
import java.util.Objects;

/** Quiescent baseline. Cleanup is performed only on controlled entry/transition boundaries. */
public final class IdleStateExecutor implements DefaultStateExecutor {
    private final PlayerEngineController controller;

    public IdleStateExecutor(PlayerEngineController controller) {
        this.controller = Objects.requireNonNull(controller, "controller");
    }

    @Override public CompanionDefaultState desiredState() { return CompanionDefaultState.IDLE; }

    @Override public void start() { clearBaselineMovement(); }

    @Override public void resume() { clearBaselineMovement(); }

    @Override public Task tick() { return null; }

    @Override public void suspend() { }

    @Override public void stop() { clearBaselineMovement(); }

    @Override public CompanionDefaultExecutionStatus status() {
        return CompanionDefaultExecutionStatus.ACTIVE_IDLE;
    }

    private void clearBaselineMovement() {
        this.controller.getBaritone().getPathingBehavior().forceCancel();
        this.controller.getBaritone().getInputOverrideHandler().clearAllKeys();
    }
}
