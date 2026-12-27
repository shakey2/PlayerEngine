package com.player2.playerengine.commands.base;

import net.minecraft.network.chat.Component;

public class CommandException extends Exception {
   private final CommandFailureCode failureCode;
   private Component playerLine;

   public CommandException(String message) {
      this(message, CommandFailureCode.OTHER);
   }

   public CommandException(String message, CommandFailureCode code) {
      super(message);
      this.failureCode = code == null ? CommandFailureCode.OTHER : code;
   }

   public CommandException(String message, Exception child) {
      this(message, child, child instanceof CommandException commandException
            ? commandException.failureCode() : CommandFailureCode.OTHER);
   }

   public CommandException(String message, Exception child, CommandFailureCode code) {
      super(message, child);
      this.failureCode = code == null ? CommandFailureCode.OTHER : code;
   }

   /** Adds what a player reads; the message itself is for the AI and the log, in English. */
   public CommandException withPlayerLine(Component line) {
      this.playerLine = line;
      return this;
   }

   /** What a player reads: this error's own line, or else {@code general}. */
   public Component forPlayer(Component general) {
      for (Throwable error = this; error instanceof CommandException own; error = error.getCause()) {
         if (own.playerLine != null) return own.playerLine;
      }
      return general;
   }

   public CommandFailureCode failureCode() {
      return this.failureCode;
   }
}
