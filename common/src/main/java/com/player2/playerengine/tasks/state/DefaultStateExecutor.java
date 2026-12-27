package com.player2.playerengine.tasks.state;

import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardView;
import com.player2.playerengine.tasks.base.Task;
import java.util.Optional;

/** Callback-neutral baseline executor contract. It never accepts or owns a command completion hook. */
public interface DefaultStateExecutor {
    CompanionDefaultState desiredState();

    void start();

    void resume();

    Task tick();

    void suspend();

    void stop();

    CompanionDefaultExecutionStatus status();

    default Optional<String> controlledReasonToken() {
        return Optional.empty();
    }

    default Optional<HeroGuardView> heroGuardView() {
        return Optional.empty();
    }
}
