package com.player2.playerengine.player2api.status;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.state.CompanionDefaultStateView;
import com.player2.playerengine.state.HeroGuardStatusProjection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffectInstance;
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
            .add("inventorySlots", StatusUtils.getInventorySlotsString(mod))
            .add("taskStatus", StatusUtils.getTaskStatusString(mod))
            .add("oxygenLevel", StatusUtils.getOxygenString(mod))
            .add("armor", StatusUtils.getEquippedArmorStatusString(mod))
            .add("gamemode", StatusUtils.getGamemodeString(mod))
            .add("isOnBoat", String.valueOf(isOnBoat))
            .add("vehicleType", vehicleType)
            .add("vehicleId", vehicleId)
            .add("experienceLevel", projectEnchantingExperienceLevel(mod.enchantingStatePort()));
      projectActiveEffects(effectViews(player)).ifPresent(v -> status.add(ACTIVE_EFFECTS_KEY, v));
      HeroGuardStatusProjection.project(defaultStateView).forEach(status::add);
      autonomyStatus(mod).ifPresent(value -> status.add("autonomy", value));
      // Owner request 2026-12-25 (round 6): only while her attack switch is off, so she does not promise to fight.
      if (!mod.isAttackHostilesOn()) status.add("attackMobs", ATTACK_MOBS_OFF);
      return status;
      // .add("taskTree", StatusUtils.getTaskTree(mod));
   }

   /** The agentStatus line while she does not attack mobs by herself (round 6). */
   public static final String ATTACK_MOBS_OFF = "off: you do not attack mobs by yourself; only a direct order to fight does";

   static Optional<String> autonomyStatus(PlayerEngineController mod) {
      var owner = mod.getCompanionOwnerUuid();
      var character = mod.getCompanionCharacterId();
      var server = mod.getPlayer() == null ? null : mod.getPlayer().getServer();
      if (owner == null || character == null || server == null
            || !com.player2.playerengine.autonomy.AutonomyService.effective(server, owner, character.value())) {
         return Optional.empty();
      }
      var pulse = com.player2.playerengine.autonomy.AutonomyService.pulse(server, owner, character.value());
      if (pulse.stopHeld()) return Optional.of("on, stopped by the player");
      var order = com.player2.playerengine.autonomy.AutonomyService.order(server, owner, character.value());
      if (order.isEmpty()) return Optional.of("on");
      var value = order.get();
      String state = switch (value.state()) {
         case IDLE -> "stay";
         case FOLLOW_OWNER -> "follow";
         case HERO -> value.anchor() == null ? "guard" : value.anchor().position()
               .map(pos -> "guard at " + (int) Math.floor(pos.x()) + " " + (int) Math.floor(pos.y()) + " " + (int) Math.floor(pos.z()))
               .orElse("guard");
      };
      return Optional.of("on, waiting because the player ordered: " + state);
   }

   static final String ACTIVE_EFFECTS_KEY = "activeEffects";
   static final int MAX_LISTED_EFFECTS = 8;
   static final int MAX_EFFECT_ID_CHARS = 64;
   static final int MAX_ACTIVE_EFFECTS_CHARS = 400;
   /** Room kept for the longest expected {@code ", +NNN more"} suffix. */
   private static final int MORE_SUFFIX_RESERVE = 12;

   /** Plain view so the projection is testable without a Minecraft bootstrap. */
   record EffectView(String id, int durationTicks, boolean infinite) {}

   /**
    * Sorted by id; {@code "<id> <ceil(ticks/20)>s"} or {@code "<id> infinite"}; joined by {@code ", "};
    * {@code ", +N more"} when cut. Empty input yields {@link Optional#empty()}.
    */
   static Optional<String> projectActiveEffects(Collection<EffectView> effects) {
      if (effects == null || effects.isEmpty()) return Optional.empty();
      List<String> entries = new ArrayList<>(effects.size());
      effects.stream()
            .map(e -> new EffectView(boundedEffectId(e.id()), e.durationTicks(), e.infinite()))
            .sorted(Comparator.comparing(EffectView::id).thenComparingInt(EffectView::durationTicks))
            .forEach(e -> entries.add(e.id() + " " + (e.infinite() ? "infinite" : effectSeconds(e.durationTicks()) + "s")));
      StringBuilder out = new StringBuilder();
      int listed = 0;
      for (int i = 0; i < entries.size() && listed < MAX_LISTED_EFFECTS; i++) {
         String entry = entries.get(i);
         int length = out.length() + (listed > 0 ? 2 : 0) + entry.length();
         int cap = i == entries.size() - 1 ? MAX_ACTIVE_EFFECTS_CHARS : MAX_ACTIVE_EFFECTS_CHARS - MORE_SUFFIX_RESERVE;
         if (length > cap) break;
         if (listed > 0) out.append(", ");
         out.append(entry);
         listed++;
      }
      int dropped = entries.size() - listed;
      if (dropped > 0) out.append(listed > 0 ? ", +" : "+").append(dropped).append(" more");
      return Optional.of(out.toString());
   }

   private static String boundedEffectId(String id) {
      if (id == null || id.isEmpty()) return "unregistered";
      return id.length() > MAX_EFFECT_ID_CHARS ? id.substring(0, MAX_EFFECT_ID_CHARS) : id;
   }

   private static int effectSeconds(int ticks) {
      return ticks <= 0 ? 0 : (ticks + 19) / 20;
   }

   /** Server thread only: reads the live effect map of the companion body. */
   private static List<EffectView> effectViews(LivingEntity player) {
      List<EffectView> views = new ArrayList<>();
      for (MobEffectInstance instance : player.getActiveEffects()) {
         net.minecraft.resources.ResourceLocation effectId =
               net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getKey(instance.getEffect());
         String id = effectId == null ? "[unregistered]" : effectId.toString();
         views.add(new EffectView("[unregistered]".equals(id) ? "unregistered" : id,
               instance.getDuration(), instance.isInfiniteDuration()));
      }
      return views;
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
