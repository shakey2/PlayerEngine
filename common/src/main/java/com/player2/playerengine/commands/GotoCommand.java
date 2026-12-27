package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.GotoTarget;
import com.player2.playerengine.tasks.movement.DefaultGoToDimensionTask;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.tasks.movement.GetToXZTask;
import com.player2.playerengine.tasks.movement.GetToYTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.Dimension;
import com.player2.playerengine.util.helpers.WorldHelper;
import net.minecraft.core.BlockPos;

public class GotoCommand extends Command {
   public GotoCommand() throws CommandException {
      super(
         "goto",
         "Tell bot to travel to a set of coordinates",
         new Arg<>(GotoTarget.class, "[x y z dimension]/[x z dimension]/[y dimension]/[dimension]/[x y z]/[x z]/[y]")
      );
   }

   public static Task getMovementTaskFor(GotoTarget target) {
      return (Task)(switch (target.getType()) {
         case XYZ -> new GetToBlockTask(new BlockPos(target.getX(), target.getY(), target.getZ()), target.getDimension());
         case XZ -> new GetToXZTask(target.getX(), target.getZ(), target.getDimension());
         case Y -> new GetToYTask(target.getY(), target.getDimension());
         case NONE -> new DefaultGoToDimensionTask(target.getDimension());
      });
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      GotoTarget target = parser.get(GotoTarget.class);
      Dimension here = WorldHelper.getCurrentDimension(mod), there = target.getDimension();
      if (there != null && there != here && (there == Dimension.END || here == Dimension.END)) {
         // DefaultGoToDimensionTask has no way for this trip and would stand there for good.
         this.finishWithError("can't travel to or from the End alone; a player has to take her along");
         return;
      }
      Task task = getMovementTaskFor(target);
      // Round 6 (joint review): a walk she chose herself that found no way ends with one result the model reads.
      mod.runUserTask(task, () -> {
         if (task instanceof com.player2.playerengine.tasks.movement.CustomBaritoneGoalTask walk && walk.gaveUp()) {
            this.finishWithError(com.player2.playerengine.tasks.movement.CustomBaritoneGoalTask.NO_WAY_MODEL_ERROR);
         } else {
            this.finish();
         }
      });
   }
}
