package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import com.player2.playerengine.state.DefaultStateRuntimeEventGate;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.FollowTargetBehavior;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

/** Stable-owner follow wrapper with quiescent capped retry while the owner is unavailable. */
public final class FollowOwnerStateExecutor implements DefaultStateExecutor {
    private final PlayerEngineController controller;
    private final UUID ownerUuid;
    private final FollowTargetBehavior behavior;
    private final DefaultStateRuntimeEventGate runtimeEventGate = new DefaultStateRuntimeEventGate();
    private long currentBackoff = DefaultStateRuntimeEventGate.INITIAL_FOLLOW_RETRY_TICKS;
    private long nextRetryTick;
    private boolean waiting;

    public FollowOwnerStateExecutor(PlayerEngineController controller, UUID ownerUuid) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
        this.behavior = new FollowTargetBehavior(2.0, (playerKey, ignoredModelMessage) ->
                DefaultStateRuntimeEvent.fromFollowBehaviorTranslationKey(playerKey)
                        .ifPresent(this.controller::reportDefaultStateRuntimeEvent));
    }

    @Override public CompanionDefaultState desiredState() { return CompanionDefaultState.FOLLOW_OWNER; }

    @Override public void start() { this.nextRetryTick = 0L; }

    @Override public void resume() { }

    @Override
    public Task tick() {
        long now = this.controller.getWorld().getGameTime();
        if (this.waiting && now < this.nextRetryTick) return null;
        ServerPlayer owner = this.controller.getWorld().getServer().getPlayerList().getPlayer(this.ownerUuid);
        if (owner == null || owner.level() != this.controller.getWorld()) {
            enterWaiting(now);
            return null;
        }
        leaveWaiting();
        this.currentBackoff = DefaultStateRuntimeEventGate.INITIAL_FOLLOW_RETRY_TICKS;
        this.nextRetryTick = 0L;
        return this.behavior.tick(this.controller, owner);
    }

    @Override
    public void suspend() {
        this.controller.getBaritone().getPathingBehavior().forceCancel();
    }

    @Override
    public void stop() {
        this.behavior.stop(this.controller);
        this.waiting = false;
    }

    @Override
    public CompanionDefaultExecutionStatus status() {
        return this.waiting ? CompanionDefaultExecutionStatus.WAITING_FOR_OWNER
                : CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER;
    }

    @Override
    public Optional<String> controlledReasonToken() {
        if (this.waiting) return Optional.of(DefaultStateRuntimeEvent.FOLLOW_OWNER_WAITING.name());
        return Optional.ofNullable(this.behavior.controlledReasonToken());
    }

    private void enterWaiting(long now) {
        if (!this.waiting) {
            this.controller.getBaritone().getPathingBehavior().forceCancel();
            this.controller.getBaritone().getInputOverrideHandler().clearAllKeys();
        }
        this.waiting = true;
        this.runtimeEventGate.observeFollowWaiting(true)
                .ifPresent(this.controller::reportDefaultStateRuntimeEvent);
        this.nextRetryTick = now + this.currentBackoff;
        this.currentBackoff = DefaultStateRuntimeEventGate.nextFollowBackoffTicks(this.currentBackoff);
    }

    private void leaveWaiting() {
        this.waiting = false;
        this.runtimeEventGate.observeFollowWaiting(false)
                .ifPresent(this.controller::reportDefaultStateRuntimeEvent);
        this.nextRetryTick = 0L;
    }
}
