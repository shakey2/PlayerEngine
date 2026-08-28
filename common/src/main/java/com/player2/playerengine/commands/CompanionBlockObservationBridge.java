package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;

/**
 * Best-effort bridge from canonical companion-owned world mutations to the
 * controller-private scanner. Mutation success is already committed when
 * these methods run, so scanner failures must never repeat the side effect.
 */
public final class CompanionBlockObservationBridge {
   private CompanionBlockObservationBridge() {
   }

   public static void exactSuccess(PlayerEngineController controller, BlockPos position) {
      if (controller == null || position == null) return;
      try {
         controller.getBlockScanner().observeOwnMutation(position);
      } catch (RuntimeException ignored) {
         // The world receipt is committed; scanner observation is advisory.
      }
   }

   public static void exactSuccess(LivingEntity actor, BlockPos position) {
      PlayerEngineController controller = controllerFor(actor);
      if (controller != null) exactSuccess(controller, position);
   }

   public static void markDirty(PlayerEngineController controller, BlockPos... positions) {
      if (controller == null || positions == null) return;
      try {
         controller.getBlockScanner().markDirty(positions);
      } catch (RuntimeException ignored) {
         // Candidate dirtiness is advisory and cannot invalidate the action.
      }
   }

   public static void markDirty(LivingEntity actor, BlockPos... positions) {
      PlayerEngineController controller = controllerFor(actor);
      if (controller != null) markDirty(controller, positions);
   }

   private static PlayerEngineController controllerFor(LivingEntity actor) {
      if (actor == null) return null;
      try {
         PlayerEngineController controller = PlayerEngineController.staticControllers.get(actor.getUUID());
         return controller != null && controller.getEntity() == actor ? controller : null;
      } catch (RuntimeException ignored) {
         return null;
      }
   }

   /** Task-local one-shot gate for verified polling success paths. */
   public static final class ExactReceiptLatch {
      private boolean published;

      public boolean claim(boolean verifiedSuccess) {
         if (!verifiedSuccess || this.published) return false;
         this.published = true;
         return true;
      }

      public boolean published() {
         return this.published;
      }
   }
}
