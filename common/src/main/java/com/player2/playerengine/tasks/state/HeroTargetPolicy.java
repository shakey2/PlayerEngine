package com.player2.playerengine.tasks.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.helpers.EntityHelper;
import java.util.Objects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.Slime;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.ai.attributes.Attributes;

/** Pure target predicate for HERO. Players never qualify. */
public final class HeroTargetPolicy {
    private HeroTargetPolicy() {}

    public static boolean qualifies(PlayerEngineController controller, Entity entity) {
        Objects.requireNonNull(controller, "controller");
        if (entity == null || entity == controller.getEntity() || entity instanceof Player
                || !entity.isAlive() || entity.isRemoved()) {
            return false;
        }
        if (!(entity instanceof Monster) && !(entity instanceof Slime)) return false;

        LivingEntity stableOwner = controller.getOwner();
        if (stableOwner == null && controller.getCompanionOwnerUuid() != null
                && controller.getWorld().getServer() != null) {
            stableOwner = controller.getWorld().getServer().getPlayerList()
                    .getPlayer(controller.getCompanionOwnerUuid());
        }

        if (entity instanceof NeutralMob neutral) {
            boolean angryAtCompanion = neutral.isAngryAt(controller.getEntity());
            boolean angryAtOwner = stableOwner != null && neutral.isAngryAt(stableOwner);
            return angryAtCompanion || angryAtOwner;
        }
        if (EntityHelper.isZombifiedPiglinFamily(entity)) {
            if (!(entity instanceof Mob mob)) return false;
            return mob.getTarget() == controller.getEntity()
                    || stableOwner != null && mob.getTarget() == stableOwner;
        }
        if (entity instanceof Piglin piglin) {
            return piglin.isAdult() && piglin.isAggressive() && !EntityHelper.isTradingPiglin(piglin)
                    && (piglin.getTarget() == controller.getEntity()
                    || stableOwner != null && piglin.getTarget() == stableOwner);
        }
        if (entity instanceof Slime slime) {
            return slime.getAttributeValue(Attributes.ATTACK_DAMAGE) > 0.0;
        }
        return true;
    }
}
