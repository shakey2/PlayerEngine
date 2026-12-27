/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.player2.playerengine.automaton.utils;

import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.entity.LivingEntityHungerManager;
import com.player2.playerengine.automaton.api.utils.IInputOverrideHandler;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.behavior.Behavior;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;

public final class InputOverrideHandler extends Behavior implements IInputOverrideHandler {
   private final Set<Input> inputForceStateMap = EnumSet.noneOf(Input.class);
   private final BlockBreakHelper blockBreakHelper;
   private final BlockPlaceHelper blockPlaceHelper;
   private boolean needsUpdate;
   /** Set only while the left click comes from {@link #clickOnTheWay}. */
   private Predicate<BlockPos> ordered;
   // Exhaustion hook: track previous jump state for edge-triggered exhaustion
   private boolean wasJumping = false;

   public InputOverrideHandler(Baritone baritone) {
      super(baritone);
      this.blockBreakHelper = new BlockBreakHelper(baritone.getEntityContext(), baritone.getExtraBaritoneSettings());
      this.blockPlaceHelper = new BlockPlaceHelper(baritone.getEntityContext());
   }

   @Override
   public final synchronized boolean isInputForcedDown(Input input) {
      return input != null && this.inputForceStateMap.contains(input);
   }

   /**
    * A left click of a path or of a companion that is stuck. It breaks nothing that somebody made.
    *
    * @param ordered the blocks she was told to break, whoever made them
    */
   public final synchronized void clickOnTheWay(Predicate<BlockPos> ordered) {
      this.setInputForceState(Input.CLICK_LEFT, true);
      this.ordered = ordered;
   }

   @Override
   public final synchronized void setInputForceState(Input input, boolean forced) {
      if (input == Input.CLICK_LEFT) this.ordered = null;
      if (forced) {
         this.inputForceStateMap.add(input);
      } else {
         this.inputForceStateMap.remove(input);
      }

      this.needsUpdate = true;
   }

   @Override
   public final synchronized void clearAllKeys() {
      if (this.ctx.entity().isSprinting()) {
         this.ctx.entity().setSprinting(false);
      }

      this.inputForceStateMap.clear();
      this.ordered = null;
      this.needsUpdate = true;
   }

   /** The body stops now. The keys stay as they are, for the tick in which the work goes on. */
   public final synchronized void standStill() {
      LivingEntity entity = this.ctx.entity();
      entity.xxa = 0.0F;
      entity.zza = 0.0F;
      entity.setJumping(false);
      this.needsUpdate = true;
   }

   @Override
   public final void onTickServer() {
      if (this.needsUpdate) {
         if (this.isInputForcedDown(Input.CLICK_LEFT)) {
            this.setInputForceState(Input.CLICK_RIGHT, false);
         }

         LivingEntity entity = this.ctx.entity();
         entity.xxa = 0.0F;
         entity.zza = 0.0F;
         entity.setShiftKeyDown(false);
         entity.setJumping(this.isInputForcedDown(Input.JUMP));
         float speed = 0.3F;
         if (this.isInputForcedDown(Input.MOVE_FORWARD)) {
            entity.zza += speed;
         }

         if (this.isInputForcedDown(Input.MOVE_BACK)) {
            entity.zza -= speed;
         }

         if (this.isInputForcedDown(Input.MOVE_LEFT)) {
            entity.xxa += speed;
         }

         if (this.isInputForcedDown(Input.MOVE_RIGHT)) {
            entity.xxa -= speed;
         }

         if (this.isInputForcedDown(Input.SNEAK)) {
            entity.setShiftKeyDown(true);
            entity.xxa = (float)(entity.xxa * 0.3);
            entity.zza = (float)(entity.zza * 0.3);
         }

         // Exhaustion hooks: player-faithful drain for jump and swim.
         // Sprint exhaustion is applied in PathExecutor at the sprint-commit site.
         // Gate: hungerManager() returns null when the entity is not a hunger provider; addExhaustion is then skipped.
         boolean jumpNow = this.isInputForcedDown(Input.JUMP);
         LivingEntityHungerManager hm = this.ctx.hungerManager();
         if (hm != null) {
            // Jump: edge-triggered once per jump (sprint-jump = 0.2, regular jump = 0.05)
            if (jumpNow && !this.wasJumping) {
               float jumpExhaustion = entity.isSprinting() ? 0.2F : 0.05F;
               hm.addExhaustion(jumpExhaustion);
            }
            // Swim: per-tick while in water and moving horizontally
            if (entity.isInWater() && (entity.zza != 0.0F || entity.xxa != 0.0F)) {
               hm.addExhaustion(0.01F);
            }
         }
         this.wasJumping = jumpNow;

         this.blockBreakHelper.tick(this.isInputForcedDown(Input.CLICK_LEFT), this.ordered);
         // Recheck at execution, including forced clicks from old paths or stuck recovery.
         this.blockPlaceHelper.tick(this.isInputForcedDown(Input.CLICK_RIGHT)
               && !this.baritone.getExtraBaritoneSettings().walkOnly());
         this.needsUpdate = false;
      }
   }

   public BlockBreakHelper getBlockBreakHelper() {
      return this.blockBreakHelper;
   }
}
