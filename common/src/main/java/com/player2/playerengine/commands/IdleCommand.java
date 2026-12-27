package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;

public class IdleCommand extends Command {
   public IdleCommand() {
      super("idle", "Deprecated compatibility no-op; use set_default_state IDLE to wait");
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) {
      this.finish();
   }
}
