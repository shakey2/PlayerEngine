package com.player2.playerengine.tasks.construction;

import com.player2.playerengine.tasks.base.ITaskRequiresGrounded;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.automaton.api.process.IBuilderProcess;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;

public class DestroyBlockTask extends Task implements ITaskRequiresGrounded {
   private final BlockPos pos;
   private boolean isClear;
   private final BooleanSupplier stopAfterPathFailure;
   private boolean pathFailed;

   public DestroyBlockTask(BlockPos pos) {
      this(pos, null);
   }

   public DestroyBlockTask(BlockPos pos, BooleanSupplier stopAfterPathFailure) {
      this.pos = pos;
      this.stopAfterPathFailure = stopAfterPathFailure;
   }

   @Override
   protected void onStart() {
      this.isClear = false;
      IBuilderProcess builder = this.controller.getBaritone().getBuilderProcess();
      if (this.stopAfterPathFailure == null) {
         builder.clearArea(this.pos, this.pos);
      } else if (!this.pathFailed) {
         builder.clearArea(this.pos, this.pos, () -> this.pathFailed = this.stopAfterPathFailure.getAsBoolean());
      }
   }

   @Override
   protected Task onTick() {
      if (this.pathFailed) return null;
      IBuilderProcess builder = this.controller.getBaritone().getBuilderProcess();
      if (!builder.isActive()) {
         this.isClear = true;
         return null;
      } else {
         this.setDebugState("Automatone is breaking the block.");
         return null;
      }
   }

   @Override
   protected void onStop(Task interruptTask) {
      IBuilderProcess builder = this.controller.getBaritone().getBuilderProcess();
      if (builder.isActive()) {
         builder.onLostControl();
      }
   }

   @Override
   public boolean isFinished() {
      return !this.pathFailed && (this.isClear || this.controller.getWorld().isEmptyBlock(this.pos));
   }

   public boolean pathFailed() {
      return this.pathFailed;
   }

   @Override
   protected boolean isEqual(Task other) {
      return other instanceof DestroyBlockTask task && Objects.equals(task.pos, this.pos)
            && (task.stopAfterPathFailure == null) == (this.stopAfterPathFailure == null);
   }

   @Override
   protected String toDebugString() {
      return "Destroying block at " + this.pos.toShortString();
   }
}
