package com.player2.playerengine.player2api.status;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.state.CompanionDefaultStateView;
import com.player2.playerengine.state.HeroGuardStatusProjection;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.Boat;

public class AgentStatus extends ObjectStatus {
   public static AgentStatus fromMod(PlayerEngineController mod) {
      LivingEntity player = mod.getPlayer();
      BlockPos feet = player.blockPosition();
      BlockPos belowFeet = feet.below();
      Entity vehicle = player.getVehicle();
      boolean isOnBoat = vehicle instanceof Boat;
      String vehicleType = vehicle == null ? "none" : String.valueOf(EntityType.getKey(vehicle.getType()));
      String vehicleId = vehicle == null ? "none" : vehicle.getStringUUID();
      CompanionDefaultStateView defaultStateView = mod.getCompanionDefaultStateView();
      AgentStatus status = (AgentStatus) new AgentStatus()
            .add("position", StatusUtils.getCurrentPosition(mod))
            .add("feet_block", blockPosToCommandTriple(feet))
            .add("block_below_feet", blockPosToCommandTriple(belowFeet))
            .add("yaw_degrees", String.format(Locale.US, "%.1f", player.getYRot()))
            .add("health", String.format("%.2f/20", player.getHealth()))
            .add("food",
                  String.format("%.2f/20", (float) mod.getBaritone().getEntityContext().hungerManager().getFoodLevel()))
            .add("saturation",
                  String.format("%.2f/20", mod.getBaritone().getEntityContext().hungerManager().getSaturationLevel()))
            .add("isStarving", String.valueOf(mod.getFoodChain().isStarving()))
            .add("inventory", StatusUtils.getInventoryString(mod))
            .add("taskStatus", StatusUtils.getTaskStatusString(mod))
            .add("oxygenLevel", StatusUtils.getOxygenString(mod))
            .add("armor", StatusUtils.getEquippedArmorStatusString(mod))
            .add("gamemode", StatusUtils.getGamemodeString(mod))
            .add("isOnBoat", String.valueOf(isOnBoat))
            .add("vehicleType", vehicleType)
            .add("vehicleId", vehicleId)
            .add("experienceLevel", projectEnchantingExperienceLevel(mod.enchantingStatePort()));
      HeroGuardStatusProjection.project(defaultStateView).forEach(status::add);
      return status;
      // .add("taskTree", StatusUtils.getTaskTree(mod));
   }

   /** Projects only the neutral, available level; failures remain a bounded constant. */
   static String projectEnchantingExperienceLevel(Optional<CompanionEnchantingStatePort> port) {
      if (port == null || port.isEmpty()) return "unavailable";
      try {
         CompanionEnchantingSnapshot snapshot = port.get().snapshot();
         if (snapshot == null
               || snapshot.availability() != CompanionEnchantingSnapshot.Availability.AVAILABLE) {
            return "unavailable";
         }
         return Integer.toString(snapshot.experienceLevel());
      } catch (RuntimeException ignored) {
         return "unavailable";
      }
   }

   private static String blockPosToCommandTriple(BlockPos p) {
      return p.getX() + " " + p.getY() + " " + p.getZ();
   }
}
