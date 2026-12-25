package com.player2.playerengine.control;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.entity.LivingEntityHungerManager;
import com.player2.playerengine.eventbus.EventBus;
import com.player2.playerengine.eventbus.events.BlockBreakingCancelEvent;
import com.player2.playerengine.eventbus.events.BlockBreakingEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;

public class PlayerExtraController {
   private final PlayerEngineController mod;
   private BlockPos blockBreakPos;

   public PlayerExtraController(PlayerEngineController mod) {
      this.mod = mod;
      EventBus.subscribe(BlockBreakingEvent.class, evt -> this.onBlockBreak(evt.blockPos));
      EventBus.subscribe(BlockBreakingCancelEvent.class, evt -> this.onBlockStopBreaking());
   }

   private void onBlockBreak(BlockPos pos) {
      this.blockBreakPos = pos;
   }

   private void onBlockStopBreaking() {
      this.blockBreakPos = null;
   }

   public BlockPos getBreakingBlockPos() {
      return this.blockBreakPos;
   }

   public boolean isBreakingBlock() {
      return this.blockBreakPos != null;
   }

   public boolean inRange(Entity entity) {
      return this.mod.getPlayer().closerThan(entity, this.mod.getModSettings().getEntityReachRange());
   }

   /**
    * Owner request 2026-12-25 (round 6, A1 review): with her attack switch off no swing lands on a hostile mob unless a
    * player's order to fight runs; an animal, a player or a fireball is not stopped here. Every hit of the body passes
    * here, also one the force field queued before the switch went off.
    */
   public static boolean mayStrike(PlayerEngineController mod, Entity entity) {
      return !(entity instanceof net.minecraft.world.entity.monster.Enemy)
            || com.player2.playerengine.chains.MobDefenseChain.strikesAllowed(mod);
   }

   public void attack(Entity entity) {
      if (!mayStrike(this.mod, entity)) {
         return;
      }
      if (this.inRange(entity)) {
         this.mod.getPlayer().doHurtTarget(entity);
         this.mod.getPlayer().swing(InteractionHand.MAIN_HAND);
         // Exhaustion: attacking costs 0.1 per hit (vanilla FoodConstants.EXHAUSTION_ATTACK)
         if (this.mod.getModSettings().isHungerEnabled()) {
            LivingEntityHungerManager hm = this.mod.getBaritone().getEntityContext().hungerManager();
            if (hm != null) {
               hm.addExhaustion(0.1F);
            }
         }
      }
   }
}
