package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.helpers.LookHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import com.player2.playerengine.util.time.TimerGame;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.utils.input.Input;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Blocks;

public class GetOutOfWaterTask extends CustomBaritoneGoalTask {
   private boolean startedShimmying = false;
   private final TimerGame shimmyTaskTimer = new TimerGame(5.0);

   @Override
   protected void onStart() {
      this.cachedGoal = null;
   }

   @Override
   protected Task onTick() {
      PlayerEngineController mod = this.controller;
      if (mod.getPlayer().getAirSupply() >= mod.getPlayer().getMaxAirSupply() && !mod.getPlayer().isUnderWater()) {
         boolean hasBlockBelow = false;

         for (int i = 0; i < 3; i++) {
            if (mod.getWorld().getBlockState(mod.getPlayer().getOnPos().below(i)).getBlock() != Blocks.WATER) {
               hasBlockBelow = true;
            }
         }

         boolean hasAirAbove = mod.getWorld().getBlockState(mod.getPlayer().blockPosition().above(2)).getBlock().equals(Blocks.AIR);
         if (hasAirAbove && hasBlockBelow && StorageHelper.getNumberOfThrowawayBlocks(mod) > 0) {
            mod.getInputControls().tryPress(Input.JUMP);
            if (mod.getPlayer().onGround()) {
               if (!this.startedShimmying) {
                  this.startedShimmying = true;
                  this.shimmyTaskTimer.reset();
               }

               return new SafeRandomShimmyTask();
            }

            mod.getSlotHandler().forceEquipItem(mod.getBaritoneSettings().acceptableThrowawayItems.get().toArray(new Item[0]));
            LookHelper.lookAt(mod, mod.getPlayer().getOnPos().below());
            mod.getInputControls().tryPress(Input.CLICK_RIGHT);
         }

         return super.onTick();
      } else {
         return super.onTick();
      }
   }

   @Override
   protected void onStop(Task interruptTask) {
   }

   @Override
   protected Goal newGoal(PlayerEngineController mod) {
      return FluidEscapeGoal.fromWater(mod.getPlayer());
   }

   @Override
   protected boolean isEqual(Task other) {
      return false;
   }

   @Override
   protected String toDebugString() {
      return "";
   }

   @Override
   public boolean isFinished() {
      return !this.controller.getPlayer().isInWater() && this.controller.getPlayer().onGround();
   }
}
