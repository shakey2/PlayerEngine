package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.entity.AbstractKillEntityTask;
import com.player2.playerengine.util.baritone.GoalFollowEntity;
import com.player2.playerengine.util.helpers.LookHelper;
import com.player2.playerengine.util.progresscheck.MovementProgressChecker;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Exact-identity HERO pursuit: no class reselection, loot collection, or wandering fallback. */
public final class HeroExactTargetPursuit extends Task {
    private final Entity target;
    private final UUID targetUuid;
    private final ResourceKey<Level> anchorDimension;
    private final Vec3 anchor;
    private final double radius;
    private final MovementProgressChecker progress = new MovementProgressChecker();
    private boolean targetLost;
    private boolean targetUnreachable;
    private boolean hardBoundary;

    public HeroExactTargetPursuit(Entity target, ResourceKey<Level> anchorDimension,
                                  Vec3 anchor, double radius) {
        this.target = Objects.requireNonNull(target, "target");
        this.targetUuid = target.getUUID();
        this.anchorDimension = Objects.requireNonNull(anchorDimension, "anchorDimension");
        this.anchor = Objects.requireNonNull(anchor, "anchor");
        this.radius = radius;
    }

    public UUID targetUuid() { return this.targetUuid; }
    public boolean targetLost() { return this.targetLost; }
    public boolean targetUnreachable() { return this.targetUnreachable; }
    public boolean hardBoundary() { return this.hardBoundary; }
    public boolean isHardValid(PlayerEngineController controller) {
        return isExactTargetValid(Objects.requireNonNull(controller, "controller"));
    }

    void resetProgressWindow() {
        this.progress.reset();
    }

    @Override
    protected void onStart() {
        this.progress.reset();
        this.targetLost = false;
        this.targetUnreachable = false;
        this.hardBoundary = false;
    }

    @Override
    protected Task onTick() {
        if (!isExactTargetValid(this.controller)) {
            this.hardBoundary = this.controller != null && this.controller.getPlayer() != null
                    && this.target.level() == this.controller.getWorld()
                    && (this.target.position().distanceToSqr(this.anchor) > this.radius * this.radius
                    || this.controller.getPlayer().position().distanceToSqr(this.anchor) > this.radius * this.radius);
            this.targetLost = true;
            if (this.controller != null) this.controller.getBaritone().getPathingBehavior().forceCancel();
            return null;
        }
        if (!this.controller.getEntityTracker().isEntityReachable(this.target)) {
            this.targetUnreachable = true;
            this.controller.getBaritone().getPathingBehavior().forceCancel();
            return null;
        }

        if (this.controller.getControllerExtras().inRange(this.target)) {
            this.progress.reset();
            this.controller.getBaritone().getPathingBehavior().forceCancel();
            if (!AbstractKillEntityTask.equipWeapon(this.controller)) {
                LookHelper.lookAt(this.controller, this.target.getEyePosition());
                this.controller.getControllerExtras().attack(this.target);
            }
            return null;
        }

        if (!this.progress.check(this.controller)) {
            this.progress.reset();
            this.controller.getEntityTracker().requestEntityUnreachable(this.target);
            if (!this.controller.getEntityTracker().isEntityReachable(this.target)) {
                this.targetUnreachable = true;
                this.controller.getBaritone().getPathingBehavior().forceCancel();
                return null;
            }
        }
        if (!this.controller.getBaritone().getCustomGoalProcess().isActive()) {
            this.controller.getBaritone().getCustomGoalProcess().setGoalAndPath(
                    new GoalFollowEntity(this.target, 1.0));
        }
        return null;
    }

    private boolean isExactTargetValid(PlayerEngineController controller) {
        return controller != null && controller.getWorld() != null && controller.getPlayer() != null
                && this.target.getUUID().equals(this.targetUuid)
                && this.target.level() == controller.getWorld()
                && controller.getWorld().dimension().equals(this.anchorDimension)
                && this.target.isAlive() && !this.target.isRemoved()
                && this.target.position().distanceToSqr(this.anchor) <= this.radius * this.radius
                && controller.getPlayer().position().distanceToSqr(this.anchor) <= this.radius * this.radius
                && HeroTargetPolicy.qualifies(controller, this.target);
    }

    @Override
    public boolean isFinished() {
        return this.targetLost || this.targetUnreachable || this.hardBoundary
                || !this.target.isAlive() || this.target.isRemoved();
    }

    @Override
    protected void onStop(Task interruptTask) {
        this.progress.reset();
        this.controller.getBaritone().getPathingBehavior().forceCancel();
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof HeroExactTargetPursuit pursuit
                && pursuit.targetUuid.equals(this.targetUuid)
                && pursuit.anchorDimension.equals(this.anchorDimension)
                && pursuit.anchor.equals(this.anchor);
    }

    @Override protected String toDebugString() { return "Hero exact target " + this.targetUuid; }
}
