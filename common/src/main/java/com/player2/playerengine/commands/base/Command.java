package com.player2.playerengine.commands.base;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import java.util.function.Consumer;

public abstract class Command implements Cloneable {
   private static final int MAX_FEEDBACK_LABEL_LENGTH = 160;
   protected final ArgParser parser;
   private final String name;
   private final String description;
   protected PlayerEngineController mod;
   private Runnable onFinish = null;
   private Consumer<CommandException> onError = null;
   private Consumer<String> onFinishWithNote = null;
   private Consumer<Boolean> onDurablyReported = null;
   private boolean ended = false;

   public Command(String name, String description, ArgBase... args) {
      this.name = name;
      this.description = description;
      this.parser = new ArgParser(args);
   }

   /**
    * The object that runs one line. Registered commands are shared, so a second run takes over the callbacks of one
    * that has not ended yet: the end of the first is then reported as the end of the second. With autonomous mode on,
    * where each end belongs to one run, every run gets its own copy.
    *
    * <p>The copy is shallow, so both still share {@code parser}, which holds the arguments of the last line. That is safe:
    * commands run on the server thread, and {@code run} loads the line and calls {@code call} in one go. Every command
    * reads its arguments there before it installs a job or starts anything else, and none reads them later from a
    * callback, so no other line can come in between. A command that would keep the parser needs its own.
    */
   final Command forRun(PlayerEngineController mod) {
      if (!hasOwnRuns(mod)) {
         return this;
      }
      try {
         return (Command) this.clone();
      } catch (CloneNotSupportedException impossible) {
         throw new IllegalStateException(impossible);
      }
   }

   /** Whether two overlapping runs of this command are kept apart. */
   protected boolean hasOwnRuns(PlayerEngineController mod) {
      return mod != null && mod.isAutonomyOn();
   }

   /**
    * Legacy entry point: runs the command with only a finish callback (no error route). Commands
    * invoked this way that call {@link #finishWithError(String)} fall back to a normal finish.
    */
   public void run(PlayerEngineController mod, String line, Runnable onFinish) throws CommandException {
      this.run(mod, line, onFinish, null);
   }

   /**
    * Runs the command, wiring both the finish and the error callback. The {@code onError} consumer is
    * the executor's existing {@code getException} route, so a command that ends via
    * {@link #finishWithError(String)} reaches {@code CommandExecutionStopReason.Error} and the model
    * receives the "Command feedback: &lt;cmd&gt; FAILED. The error was &lt;msg&gt;." InfoMessage.
    */
   public void run(PlayerEngineController mod, String line, Runnable onFinish, Consumer<CommandException> onError)
         throws CommandException {
      this.run(mod, line, onFinish, onError, null);
   }

   /**
    * Runs the command, wiring the finish, error, and success-note callbacks. The {@code onFinishWithNote}
    * consumer is the executor's success-detail route, so a command that ends via
    * {@link #finishWithNote(String)} with a non-blank note reaches
    * {@code CommandExecutionStopReason.Finished} carrying that note and the model receives the
    * "Command feedback: &lt;cmd&gt; finished running, but: &lt;note&gt;. ..." InfoMessage. A blank/absent
    * note degrades to the plain finish route, byte-identical to a clean success.
    */
   public void run(
         PlayerEngineController mod,
         String line,
         Runnable onFinish,
         Consumer<CommandException> onError,
         Consumer<String> onFinishWithNote)
         throws CommandException {
      this.run(mod, line, onFinish, onError, onFinishWithNote, null);
   }

   public void run(
         PlayerEngineController mod,
         String line,
         Runnable onFinish,
         Consumer<CommandException> onError,
         Consumer<String> onFinishWithNote,
         Consumer<Boolean> onDurablyReported)
         throws CommandException {
      this.onFinish = onFinish;
      this.onError = onError;
      this.onFinishWithNote = onFinishWithNote;
      this.onDurablyReported = onDurablyReported;
      this.ended = false;
      this.mod = mod;
      this.parser.loadArgs(line, true);
      this.call(mod, this.parser);
   }

   /** Resolves execution without generic feedback because a receipt-aware durable outbox owns it. */
   protected void finishDurablyReported(boolean successful) {
      if (this.ended) return;
      this.ended = true;
      if (this.onDurablyReported != null) {
         this.onDurablyReported.accept(successful);
      } else if (successful && this.onFinish != null) {
         this.onFinish.run();
      } else if (!successful && this.onError != null) {
         this.onError.accept(new CommandException("durable terminal outcome reported externally"));
      }
   }

   protected void finish() {
      if (this.ended) {
         return;
      }
      this.ended = true;
      if (this.onFinish != null) {
         this.onFinish.run();
      }
   }

   /**
    * Ends the command via the ERROR path so the executor reports it as a failure with {@code message}.
    * If no error route was wired (legacy {@code run(..)} overload), it degrades to a normal finish so
    * existing callers never hang. Idempotent with {@link #finish()}: whichever fires first wins.
    */
   protected void finishWithError(String message) {
      this.finishWithError(message, CommandFailureCode.OTHER);
   }

   protected void finishWithError(String message, CommandFailureCode code) {
      if (this.ended) {
         return;
      }
      this.ended = true;
      if (this.onError != null) {
         this.onError.accept(new CommandException(message, code));
      } else if (this.onFinish != null) {
         this.onFinish.run();
      }
   }

   /**
    * Ends the command via the SUCCESS path, optionally carrying a factual success {@code note} that the
    * executor delivers to the model so a succeeded-but-degraded run no longer reads as a bland clean
    * success. A {@code null}/blank note is byte-identical to {@link #finish()} (plain clean success). If
    * a non-blank note is given but no note route was wired (legacy {@code run(..)} overload), it degrades
    * to a normal finish so existing callers never hang. Idempotent with {@link #finish()} and
    * {@link #finishWithError(String)}: whichever fires first wins.
    */
   protected void finishWithNote(String note) {
      if (this.ended) {
         return;
      }
      this.ended = true;
      if (note == null || note.isBlank()) {
         if (this.onFinish != null) {
            this.onFinish.run();
         }
         return;
      }
      if (this.onFinishWithNote != null) {
         this.onFinishWithNote.accept(note);
      } else if (this.onFinish != null) {
         this.onFinish.run();
      }
   }

   /**
    * Ends the command via the SUCCESS path carrying an informational RESULT {@code payload} (e.g.
    * {@code locate_storage} coordinates) that is NOT a degradation. Unlike {@link #finishWithNote(String)},
    * which the model sees framed as "finished running, but: …" (implying something went wrong), this
    * frames the payload as a neutral result while still delivering the standard "what next?" cue. A
    * {@code null}/blank payload degrades to a plain {@link #finish()}.
    */
   protected void finishWithInfo(String payload) {
      if (payload == null || payload.isBlank()) {
         this.finish();
         return;
      }
      this.finishWithNote(
            com.player2.playerengine.player2api.AgentConversationData.INFO_RESULT_NOTE_PREFIX + payload);
   }

   public String getHelpRepresentation() {
      StringBuilder sb = new StringBuilder(this.name);

      for (ArgBase arg : this.parser.getArgs()) {
         sb.append(" ");
         sb.append(arg.getHelpRepresentation());
      }

      return sb.toString();
   }

   protected void log(Object message) {
      Debug.logMessage(message.toString());
   }

   protected void logError(Object message) {
      Debug.logError(message.toString());
   }

   protected abstract void call(PlayerEngineController var1, ArgParser var2) throws CommandException;

   public String getName() {
      return this.name;
   }

   public String getDescription() {
      return this.description;
   }

   /**
    * Returns the bounded label used in model-facing terminal feedback and command lifecycle logs.
    * The default preserves the historical executed-line label. Commands whose arguments may contain
    * natural-language or otherwise sensitive external text must override this and return a fixed,
    * query-free label such as {@code @build}.
    */
   public String feedbackLabel(String executedLine) {
      String label = executedLine == null
            ? ""
            : executedLine.replace('\n', ' ').replace('\r', ' ').strip();
      if (label.isEmpty()) {
         label = "@" + this.name;
      }
      return boundFeedbackLabel(label);
   }

   /** Bounds a fallback label even when no registered command instance could be resolved. */
   public static String boundFeedbackLabel(String proposed) {
      String label = proposed == null
            ? ""
            : proposed.replace('\n', ' ').replace('\r', ' ').strip();
      if (label.isEmpty()) {
         label = "@command";
      }
      return label.length() <= MAX_FEEDBACK_LABEL_LENGTH
            ? label
            : label.substring(0, MAX_FEEDBACK_LABEL_LENGTH);
   }
}
