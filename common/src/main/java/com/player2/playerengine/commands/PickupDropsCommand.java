package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.agentic.AgenticDegradationSummary;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
public class PickupDropsCommand extends Command {
   public PickupDropsCommand() throws CommandException {
      super(
         "pickup_drops",
            "Collects only loose item drops already on the ground nearby; it does not loot containers. Use withdraw_from_storage to take items out of a chest."
      );
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      var settings = mod.getModSettings();
      GatherLooseItemsParams params = new GatherLooseItemsParams(
            settings.getGatherLooseItemsRadius(),
            settings.getGatherLooseItemsMaxItems(),
            256,
            settings.getGatherLooseItemsSettleSeconds(),
            settings.getGatherLooseItemsTimeoutSeconds(),
            true,
            List.of());
      // Throwaway run-state (NOT registered) so GatherLooseItemsTask can record its PARTIAL signal,
      // letting us surface a truthful partial-pickup note via the shared WS2 wording.
      AgenticRunRegistry.AgenticRunState runState =
            new AgenticRunRegistry.AgenticRunState("pickup", "pickup_drops", "command");
      GatherLooseItemsTask task = new GatherLooseItemsTask(params, runState);
      mod.runUserTaskTracked(
            "pickup-drops",
            "gather_loose_items",
            task,
            RollbackPolicy.NONE,
            () -> this.onPickupComplete(mod, runState, task));
   }

   /** How a pickup ended, as far as the model-facing feedback is concerned. */
   public enum EndKind { CLEAN, PARTIAL, INTERRUPTED, FATAL }

   /** Model-facing feedback for one ending; {@code text} is short, bounded, factual English. */
   public record PickupFeedback(EndKind kind, String text) {}

   public static final String SCOPE_NOTE = "This covers loose items on the ground only, not container contents.";
   private static final int MAX_LISTED_ITEM_TYPES = 8;

   /**
    * Pure ending classifier. {@code acquired} is the pickup task's own confirmed records (never a
    * before/after inventory difference); {@code partialNote} is the shared partial-gather wording, used
    * only when {@code degradation} is not CLEAN; {@code failureReason} is the task's frozen ending reason
    * (the same one the player line used); {@code countsVerified} is false when the last receipt check
    * could not run, so the counts are stated as a lower bound.
    */
   static PickupFeedback classifyEnding(
         StepState state, String lastLogEntry, AgenticRunRegistry.DegradationLevel degradation,
         String partialNote, String failureReason, Map<String, Integer> acquired, boolean countsVerified) {
      String log = lastLogEntry == null ? "" : lastLogEntry;
      String counts = describeAcquired(acquired, countsVerified);
      if (state == StepState.FAILED && log.contains(StopReason.FATAL.name())) {
         String reason = stripTrailingPeriods(failureReason, "stopped without finishing");
         return new PickupFeedback(EndKind.FATAL,
               "gather failed: " + reason + ". " + counts + " " + SCOPE_NOTE);
      }
      if (state != null && state != StepState.SUCCEEDED) {
         return new PickupFeedback(EndKind.INTERRUPTED,
               "pickup was interrupted (" + interruptReason(log) + ") before it finished. "
               + counts + " " + SCOPE_NOTE);
      }
      if (degradation != AgenticRunRegistry.DegradationLevel.CLEAN) {
         String note = stripTrailingPeriods(partialNote, "pickup partial");
         return new PickupFeedback(EndKind.PARTIAL, note + ". " + counts + " " + SCOPE_NOTE);
      }
      return new PickupFeedback(EndKind.CLEAN, counts + " " + SCOPE_NOTE);
   }

   static final String UNVERIFIED_NOTE = "; the final pickup check could not run, so the real count may be higher.";

   /**
    * "Picked up N item(s): 3x minecraft:stick, ..." with zero stated explicitly and the list bounded. When
    * the last receipt check could not run, the count is stated as confirmed-so-far, never as final.
    */
   static String describeAcquired(Map<String, Integer> acquired, boolean countsVerified) {
      String counts = describeAcquired(acquired);
      if (countsVerified) return counts;
      String body = counts.substring(0, counts.length() - 1);
      return body.startsWith("Picked up 0 items")
            ? "Picked up 0 confirmed items" + UNVERIFIED_NOTE
            : body.replaceFirst("^Picked up ", "Picked up at least ") + UNVERIFIED_NOTE;
   }

   /** "Picked up N item(s): 3x minecraft:stick, ..." with zero stated explicitly and the list bounded. */
   static String describeAcquired(Map<String, Integer> acquired) {
      long total = 0;
      List<String> parts = new ArrayList<>();
      int hidden = 0;
      if (acquired != null) {
         for (Map.Entry<String, Integer> e : acquired.entrySet()) {
            int units = e.getValue() == null ? 0 : e.getValue();
            if (units <= 0) continue;
            total += units;
            if (parts.size() < MAX_LISTED_ITEM_TYPES) parts.add(units + "x " + e.getKey());
            else hidden++;
         }
      }
      if (total == 0) return "Picked up 0 items (no loose item drops were collected).";
      String list = String.join(", ", parts) + (hidden > 0 ? ", and " + hidden + " more item types" : "");
      return "Picked up " + total + " item(s): " + list + ".";
   }

   /** The shared wording may already end in a period; we add our own separator. */
   private static String stripTrailingPeriods(String text, String fallback) {
      String t = text == null ? "" : text.strip();
      while (t.endsWith(".")) t = t.substring(0, t.length() - 1).stripTrailing();
      return t.isEmpty() ? fallback : t;
   }

   private static String interruptReason(String log) {
      if (log.contains(StopReason.CANCELLED_OPERATOR.name())) return "stopped on request";
      if (log.contains(StopReason.CANCELLED_SUPERSEDED_BY_SURVIVAL.name())) return "paused to eat";
      if (log.contains(StopReason.CANCELLED_SUPERSEDED.name())) return "replaced by another task";
      if (log.contains(StopReason.CANCELLED_DISCONNECT.name())) return "player disconnected";
      if (log.contains(StopReason.CANCELLED_RESPAWN.name())) return "companion was despawned";
      return "stopped early";
   }

   /**
    * Tracked-step completion gate. Every ending now tells the model what was picked up (from the task's
    * own records, frozen with the outcome after the last receipt check; see
    * {@link GatherLooseItemsTask#endingFacts}) and that only loose ground items are covered.
    */
   private void onPickupComplete(
         PlayerEngineController mod, AgenticRunRegistry.AgenticRunState runState, GatherLooseItemsTask task) {
      StepState state = StepState.SUCCEEDED;
      String lastLog = "";
      if (mod.getStepExecutorAdapter() instanceof TaskStepExecutorAdapter adapter) {
         Optional<StepExecution> execOpt = adapter.getLastCompletedExecution();
         if (execOpt.isPresent()) {
            state = execOpt.get().getState();
            lastLog = execOpt.get().getLastLogEntry();
         }
      }
      this.deliver(buildFeedback(state, lastLog, runState, task));
   }

   /** Assembles the ending feedback from the run state and the task's frozen ending facts. */
   public static PickupFeedback buildFeedback(
         StepState state, String lastLog, AgenticRunRegistry.AgenticRunState runState, GatherLooseItemsTask task) {
      GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
      boolean partial = runState.getGatherDegradation() != AgenticRunRegistry.DegradationLevel.CLEAN;
      return classifyEnding(
            state, lastLog, runState.getGatherDegradation(),
            partial ? AgenticDegradationSummary.forModel(runState) : "",
            facts.reason(), facts.acquired(), facts.countsVerified());
   }

   /**
    * Routes one ending: a genuine FATAL failure through {@link #finishWithError}; partial and
    * interrupted endings through {@link #finishWithNote}; a clean ending (including a clean empty one,
    * which is NOT a failure) through {@link #finishWithInfo}.
    */
   protected void deliver(PickupFeedback fb) {
      // The executor wrappers add the closing period themselves.
      String text = fb.text().endsWith(".") ? fb.text().substring(0, fb.text().length() - 1) : fb.text();
      switch (fb.kind()) {
         case FATAL -> this.finishWithError(text);
         case CLEAN -> this.finishWithInfo(text);
         default -> this.finishWithNote(text);
      }
   }
}
