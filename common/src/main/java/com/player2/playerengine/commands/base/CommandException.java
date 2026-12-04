package com.player2.playerengine.commands.base;

public class CommandException extends Exception {
   private final CommandFailureCode failureCode;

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

   public CommandFailureCode failureCode() {
      return this.failureCode;
   }
}
