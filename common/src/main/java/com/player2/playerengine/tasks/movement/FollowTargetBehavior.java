package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.FollowMode;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.Task;
import java.util.Objects;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.Boat;

/** Callback-neutral live-target follow core shared by foreground and default-state wrappers. */
public final class FollowTargetBehavior {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final double COWARD_MAX_LEASH = 12.0;
    private static final double COWARD_FLEE_DISTANCE = 12.0;
    private static final double DEFENDER_MAX_CHASE = 16.0;

    @FunctionalInterface
    public interface DegradationSink {
        void report(String playerTranslationKey, String boundedModelMessage);
    }

    private final double followDistance;
    private final DegradationSink degradationSink;
    private String lastCowardDecision;
    private boolean lastDefenderBrokeOff;
    private String reasonToken;

    public FollowTargetBehavior(double followDistance, DegradationSink degradationSink) {
        this.followDistance = followDistance;
        this.degradationSink = degradationSink == null ? (key, message) -> { } : degradationSink;
    }

    public Task tick(PlayerEngineController controller, LivingEntity targetPlayer) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(targetPlayer, "targetPlayer");
        FollowMode mode = controller.getFollowMode();
        double distToTarget = controller.getPlayer().distanceTo(targetPlayer);
        if (mode == FollowMode.COWARD) {
            this.lastDefenderBrokeOff = false;
            Task fleeTask = tickCoward(controller, distToTarget);
            if (fleeTask != null) return fleeTask;
        } else if (mode == FollowMode.DEFENDER) {
            this.lastCowardDecision = null;
            tickDefender(distToTarget);
        } else {
            this.lastCowardDecision = null;
            this.lastDefenderBrokeOff = false;
            this.reasonToken = null;
        }

        Entity ownerVehicle = targetPlayer.getVehicle();
        Entity myVehicle = controller.getPlayer().getVehicle();
        if (myVehicle instanceof Boat && myVehicle != ownerVehicle) {
            controller.getPlayer().stopRiding();
        }
        if (ownerVehicle instanceof Boat && myVehicle != ownerVehicle) {
            return new EnterBoatWithOwnerTask(targetPlayer, this.followDistance);
        }
        return new GetToEntityTask(targetPlayer, this.followDistance);
    }

    public String controlledReasonToken() { return this.reasonToken; }

    public void stop(PlayerEngineController controller) {
        controller.getBaritone().getPathingBehavior().forceCancel();
        this.lastCowardDecision = null;
        this.lastDefenderBrokeOff = false;
        this.reasonToken = null;
    }

    private Task tickCoward(PlayerEngineController controller, double distToTarget) {
        boolean danger = controller.getMobDefenseChain().isInDangerNow();
        String decision;
        Task result = null;
        if (!danger) {
            decision = "CLEAR";
            this.reasonToken = null;
        } else if (distToTarget < COWARD_MAX_LEASH) {
            decision = "FLEE";
            this.reasonToken = "COWARD_FLEEING";
            result = new RunAwayFromHostilesTask(COWARD_FLEE_DISTANCE, true);
        } else {
            decision = "LEASH_CAP";
            this.reasonToken = "COWARD_LEASH_CAP";
        }
        if (isDecisionEdge(this.lastCowardDecision, decision)) {
            LOGGER.info("[FollowDiag] COWARD-EVADE: {}", decision);
            if (decision.equals("FLEE")) {
                this.degradationSink.report("message.playerengine.follow.coward_fleeing",
                        "follow(COWARD): a hostile is pursuing me; I am fleeing while staying within leash of you and not fighting it.");
            } else if (decision.equals("LEASH_CAP")) {
                this.degradationSink.report("message.playerengine.follow.coward_cornered",
                        "follow(COWARD): a threat is near but I am at my leash limit, so I stayed close instead of fighting or running off.");
            }
            this.lastCowardDecision = decision;
        }
        return result;
    }

    /** Pure seam proving degradation sinks fire on decision edges, never steady-state ticks. */
    public static boolean isDecisionEdge(String previousDecision, String nextDecision) {
        return !Objects.equals(previousDecision, nextDecision);
    }

    private void tickDefender(double distToTarget) {
        if (distToTarget > DEFENDER_MAX_CHASE) {
            this.reasonToken = "DEFENDER_CHASE_BREAKOFF";
            if (!this.lastDefenderBrokeOff) {
                this.lastDefenderBrokeOff = true;
                LOGGER.info("[FollowDiag] DEFENDER-BREAKOFF: returning to leash");
                this.degradationSink.report("message.playerengine.follow.defender_broke_off",
                        "follow(DEFENDER): I reached my max-chase limit and broke off the chase to return to you.");
            }
        } else if (this.lastDefenderBrokeOff && distToTarget <= this.followDistance) {
            this.lastDefenderBrokeOff = false;
            this.reasonToken = null;
        }
    }
}
