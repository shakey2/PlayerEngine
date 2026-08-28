package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.state.CompanionDefaultState;

public class HeroCommand extends Command {
   public HeroCommand() {
      super("hero", "Persistently guard the local area without replacing foreground work");
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      SetDefaultStateCommand.applyTransition(mod, CompanionDefaultState.HERO, "model.hero",
            this::finishWithInfo, this::finishWithNote, this::finishWithError);
   }
}
