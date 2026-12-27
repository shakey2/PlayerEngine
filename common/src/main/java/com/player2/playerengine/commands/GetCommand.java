package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.ItemList;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.player2api.AgentCommandUtils;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.crafting.CraftMacroResourceTask;
import com.player2.playerengine.tasks.crafting.CraftMacroTasks;
import com.player2.playerengine.tasks.resources.MineAndCollectTask;
import com.player2.playerengine.tasks.smithing.resolver.SmithingRecipeAccess;
import com.player2.playerengine.tasks.smithing.resolver.SmithingRecipeAccessImpl;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.ItemHelper;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;

public class GetCommand extends Command {

   /** Stateless smithing recipe resolver used for the NO_CRAFTING_RECIPE redirect (WS5). */
   private static final SmithingRecipeAccess SMITHING_RECIPE_ACCESS = new SmithingRecipeAccessImpl();

   public GetCommand() throws CommandException {
      super(
         "get",
         "Gather resources or craft vanilla and modded items, even with missing ingredients. To fill a bucket, use `get water_bucket 1`. It obtains an empty bucket if needed and searches for water automatically. `get bucket 1` requests only an empty bucket. Use a registered item name. For modded items you MUST use the full namespace:path ID, e.g. `get iceandfire:podium_oak 1`. Never use a translation key like `block.iceandfire.podium_oak`. Only vanilla items accept bare names, e.g. `get diamond 1`. Find IDs with `inspect ITEM <id>` or advanced tooltips (F3+H). Specify equipment material (wooden, stone, iron, golden, diamond), e.g. `get diamond_chestplate 1`. Prefer generic wood names like `get sign 1`, `get planks 4`, `get log 20` to use available species. Use `get oak_sign 1` only when oak is required. Items go into YOUR inventory. If a player requested delivery, follow with `give <username> <item> <count>` after get finishes.",
         new Arg<>(ItemList.class, "items")
      );
   }

   /** Resolves and runs the tracked get step; a seam so tests can run the real {@link #call} without a world. */
   void getItems(PlayerEngineController mod, GiveFollowUp followUp, ItemTarget... items) {
      items = AgentCommandUtils.addPresentItemsToTargets(mod, items);
      if (items != null && items.length != 0) {
         Task targetTask = this.resolveTask(mod, items);
         if (targetTask != null) {
            final Task trackedTask = targetTask;
            mod.runUserTaskTracked(
                  buildStepId(items),
                  "get_items",
                  targetTask,
                  RollbackPolicy.NONE,
                  () -> this.onGetComplete(mod, trackedTask, followUp));
         } else {
            this.finish();
         }
      } else {
         mod.log("You must specify at least one item!");
         this.finish();
      }
   }

   /**
    * Tracked-step completion gate: a genuine FATAL failure of the get/craft step is reported to the
    * model via {@link #finishWithError}; lifecycle stops (operator @stop, superseded, not-in-game) and
    * clean success route to {@link #finish} (model no-op).
    */
   void onGetComplete(PlayerEngineController mod, Task trackedTask, GiveFollowUp followUp) {
      Optional<StepExecution> execOpt = this.lastCompletedExecution(mod);
      boolean genuineFailure = execOpt.map(e ->
            e.getState() == StepState.FAILED && e.getLastLogEntry().contains(StopReason.FATAL.name())
      ).orElse(false);
      boolean succeeded = execOpt.map(e -> e.getState() == StepState.SUCCEEDED).orElse(false);
      // Only a step that really succeeded may tell the model the items are in its inventory; a stopped,
      // superseded or blocked get keeps the plain finish.
      this.completeGet(mod, trackedTask, genuineFailure, succeeded ? followUp : null);
   }

   /** The adapter's last completed step execution, if the live adapter tracks one. */
   Optional<StepExecution> lastCompletedExecution(PlayerEngineController mod) {
      if (mod.getStepExecutorAdapter() instanceof TaskStepExecutorAdapter adapter) {
         return adapter.getLastCompletedExecution();
      }
      return Optional.empty();
   }

   /** Outcome dispatch without a hand-over hint (a clean success is a plain finish). */
   void completeGet(PlayerEngineController mod, Task trackedTask, boolean genuineFailure) {
      this.completeGet(mod, trackedTask, genuineFailure, null);
   }

   /**
    * Outcome dispatch separated from the live adapter lookup for deterministic callback regression coverage.
    * A non-null {@code followUp} tells the model, on success or partial success, that the items are only in
    * the NPC's inventory and which {@code give} line hands them to the player who asked (M1). A failure keeps
    * its unchanged FAILED feedback.
    */
   void completeGet(PlayerEngineController mod, Task trackedTask, boolean genuineFailure, GiveFollowUp followUp) {
      // Creation-time degradation note (e.g. the explicit-sign species substitution): the player got
      // the chat line at task creation; HERE is where the model learns of it, merged ahead of any
      // termination reason in every outcome path so the AI can answer truthfully about what was
      // actually crafted (DESIGN.md S3 dual-audience reporting).
      String creationNote = null;
      String terminationReason = null;
      // The player reads the reason in their own language, or a general line when it has none of its own.
      Component playerReason = null;
      if (trackedTask instanceof CraftMacroResourceTask macro) {
         playerReason = macro.getPlayerFailure();
         creationNote = blankToNull(macro.getCreationNote());
         terminationReason = blankToNull(macro.getFailureReason());
      } else if (trackedTask instanceof ResourceTask rt) {
         // Legacy smelt/cook shortfall channel: the tracked task for `@get iron_ingot N` / `gold_ingot N`
         // / `cooked_<food> N` is a ResourceTask (a wrapper like CollectIronIngotTask, or a SmeltInFurnace
         // /SmeltInSmokerTask leaf direct from the catalogue). getFailureReason() AGGREGATES the reason up
         // the cached child chain, so a wrapper surfaces its nested smelt leaf's "out of fuel" reason here.
         // This is the only model-side channel for the legacy smelt path (DESIGN.md §3 dual-audience).
         terminationReason = rt.getAggregatedFailureReason().map(GetCommand::blankToNull).orElse(null);
      }
      boolean miningFailure = MineAndCollectTask.NO_PROGRESS_REASON.equals(terminationReason);
      if (genuineFailure || miningFailure) {
         // Player channel: deliver the failure reason as a milestone chat line BEFORE routing
         // the model channel, so neither audience misses the cause (DESIGN.md §3 / AGENTS.md
         // dual-audience requirement). reportAgenticProgress(milestone=true) bypasses the
         // interval throttle so this line is never swallowed by the rate limit.
         String failureMsg = joinNotes(creationNote, getFailureReason(trackedTask));
         // The mining leaf already delivered its keyed player message. Its machine reason must not
         // be echoed as raw player text, and a wrapper must not downgrade it to success-with-note.
         if (!miningFailure) {
            this.reportPlayerProgress(mod, playerReason != null ? playerReason
                  : Component.translatable("message.playerengine.get.failed"));
         }
         this.finishWithError(failureMsg);
      } else if (terminationReason != null || creationNote != null) {
         // Non-FATAL termination/degradation of a craft macro (e.g. under-gathered, unobtainable
         // wood, partial completion, a creation-time species substitution): route the recorded
         // reason(s) through the SUCCESS-with-note path so the model's command-completion feedback
         // carries the specific reason ("... finished running, but: <reason>.") instead of a generic
         // success the AI could mistake for an unqualified full completion (DESIGN.md S3 dual-audience
         // reporting). Blank/absent reasons degrade to a plain finish, byte-identical to a clean
         // success.
         // Player channel: deliver the reason before the model-facing finish (DESIGN.md §3). A creation note
         // alone says nothing new here: the player got it when the crafting started.
         String degradeMsg = joinNotes(creationNote, terminationReason);
         if (terminationReason != null) {
            this.reportPlayerProgress(mod, playerReason != null ? playerReason
                  : Component.translatable("message.playerengine.get.incomplete"));
         }
         if (followUp == null) {
            this.finishWithNote(degradeMsg);
         } else if (terminationReason != null) {
            // Only a termination reason makes the result partial.
            this.finishWithNote(joinNotes(degradeMsg, followUp.partialFollowUp()));
         } else {
            // A creation note alone (e.g. a sign species substitution) is a full success with a substitution.
            this.finishWithNote(joinNotes(degradeMsg, followUp.substitutedResult()));
         }
      } else if (followUp != null) {
         this.finishWithInfo(followUp.successResult());
      } else {
         this.finish();
      }
   }

   /** Player channel for completion reasons; a seam so callback tests can run without a live controller. */
   void reportPlayerProgress(PlayerEngineController mod, Component message) {
      mod.reportAgenticProgress(message, true);
   }

   /**
    * What the model needs to end a "get it for me" request with {@code give} (M1). {@code get} only fills the
    * NPC's own inventory, so its completion feedback says so and names the hand-over line for the player
    * whose turn issued the command, while telling the model to keep items it gathered for its own use. Built
    * from the originally requested counts (not the present-item-inflated targets), registry item names and
    * a validated username only, so the model-facing text stays short and bounded.
    */
   record GiveFollowUp(String requester, String itemSummary, String giveLines, String giveTemplate) {
      private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
      private static final int MAX_ITEMS = 4;
      private static final int MAX_ITEM_NAME_CHARS = 64;

      static GiveFollowUp of(String requester, ItemTarget... requested) {
         String name = requester != null && USERNAME.matcher(requester).matches() ? requester : null;
         String recipient = name == null ? "<their username>" : name;
         List<String> summary = new ArrayList<>();
         List<String> lines = new ArrayList<>();
         int count = requested == null ? 0 : requested.length;
         for (int i = 0; i < Math.min(count, MAX_ITEMS); i++) {
            ItemTarget target = requested[i];
            String item = itemName(target);
            summary.add((item == null ? "the requested item" : item) + " x" + target.getTargetCount());
            lines.add("`give " + recipient + " " + (item == null ? "<item>" : item) + " "
                  + target.getTargetCount() + "`");
         }
         if (count > MAX_ITEMS) {
            summary.add((count - MAX_ITEMS) + " more item types");
            lines.add("one give per remaining item");
         }
         return new GiveFollowUp(name, String.join(", ", summary), String.join(" then ", lines),
               "`give " + recipient + " <item> <count>`");
      }

      private static String itemName(ItemTarget target) {
         String item;
         if (target.isCatalogueItem()) {
            item = target.getCatalogueName();
         } else if (target.getMatches().length == 1) {
            item = ItemHelper.stripItemName(target.getMatches()[0]);
         } else {
            return null;
         }
         return item.length() > MAX_ITEM_NAME_CHARS ? item.substring(0, MAX_ITEM_NAME_CHARS) : item;
      }

      private String who() {
         return requester == null ? "a player" : requester;
      }

      /** Neutral RESULT payload for a clean success. */
      String successResult() {
         return itemSummary + " obtained and now in your own inventory; nothing was handed to anyone. If " + who()
               + " asked you to get it for them and no give has delivered it yet, hand it over now with "
               + giveLines + "; if you gathered it for your own use, keep it";
      }

      /** Success clause after a creation note: the item made may differ from the one named, so no exact line. */
      String substitutedResult() {
         return "the result is now in your own inventory and nothing was handed to anyone; if " + who()
               + " asked you to get it for them and no give has delivered it yet, hand over what you actually made"
               + " with " + giveTemplate + "; if you gathered it for your own use, keep it";
      }

      /** Clause appended to a partial-success note. */
      String partialFollowUp() {
         return "whatever was obtained is in your own inventory and nothing was handed to anyone; if " + who()
               + " asked you to get it for them, give only what you actually have with " + giveTemplate
               + " and tell them it is partial";
      }
   }

   /** The player whose turn issued this command line, if any (M1). */
   final String commandRequester(PlayerEngineController mod) {
      return this.conversation(mod).getCommandRequester();
   }

   /** The bot's conversation; a seam so offline tests can bind their own (the requester lookup stays real). */
   AgentConversationData conversation(PlayerEngineController mod) {
      return ConversationManager.getOrCreateEventQueueData(mod);
   }

   private static String blankToNull(String s) {
      return (s == null || s.isBlank()) ? null : s;
   }

   /** Join the creation note and the outcome reason ("; "-separated); either side may be null. */
   private static String joinNotes(String first, String second) {
      if (first == null) {
         return second;
      }
      if (second == null) {
         return first;
      }
      return first + "; " + second;
   }

   /**
    * Prefer the tracked task's recorded reason; otherwise a clear generic the model can act on. The
    * reason may come from a {@link CraftMacroResourceTask}, OR from any {@link ResourceTask} (including a
    * WRAPPER like CollectIronIngotTask whose getFailureReason() aggregates a nested smelt leaf's reason).
    */
   private static String getFailureReason(Task trackedTask) {
      if (trackedTask instanceof CraftMacroResourceTask macro) {
         String reason = macro.getFailureReason();
         if (reason != null && !reason.isBlank()) {
            return reason;
         }
      } else if (trackedTask instanceof ResourceTask rt) {
         Optional<String> reason = rt.getAggregatedFailureReason();
         if (reason.isPresent() && !reason.get().isBlank()) {
            return reason.get();
         }
      }
      return "could not obtain the requested item(s)";
   }

   /**
    * Resolves the best {@link Task} for the requested items. For a single item, the macro resolver
    * is tried first (macro-first ordering is invariant). The {@link CraftMacroTasks.MacroOutcome}
    * enum distinguishes three outcomes so each is handled truthfully (DESIGN.md §3 / AGENTS.md):
    *
    * <ul>
    *   <li>{@code MACRO_CREATED} — use the task directly.</li>
    *   <li>{@code GATE_DISABLED} — macro is off (user config); fall silently to TaskCatalogue.</li>
    *   <li>{@code NO_CRAFTING_RECIPE} — no crafting recipe exists; fall to TaskCatalogue. If the
    *       catalogue also has nothing, this item has no path at all; emit a truthful deferred-type
    *       rejection to both player and model instead of a silent finish.</li>
    * </ul>
    *
    * <p>Returns {@code null} when no task is resolvable; the caller's {@code getItems} then takes its
    * {@code targetTask == null} branch and calls {@link #finish}. When this method has already emitted a
    * truthful rejection via {@link #finishWithError}, it ALSO returns {@code null}, so that trailing
    * {@code finish()} still runs — the FAILED outcome is preserved ONLY because
    * {@link Command#finish}/{@link Command#finishWithError} are idempotent (the {@code ended} guard makes
    * "whichever fires first wins", so the earlier {@code finishWithError} survives). Do not weaken that
    * idempotency guard without making {@code getItems} skip {@code finish()} on an already-ended command,
    * or the trailing {@code finish()} would overwrite the truthful FAILED with a clean success (a
    * silent-finish / DESIGN.md §3 regression).
    */
   private Task resolveTask(PlayerEngineController mod, ItemTarget... items) {
      if (items.length == 1) {
         CraftMacroTasks.MacroProbe probe = CraftMacroTasks.macroOutcome(mod, items[0]);
         if (probe.outcome() == CraftMacroTasks.MacroOutcome.MACRO_CREATED) {
            return probe.task();
         }
         // GATE_DISABLED or NO_CRAFTING_RECIPE: try the catalogue fallback.
         Task catalogueTask = TaskCatalogue.getItemTask(items[0]);
         if (catalogueTask != null) {
            return catalogueTask;
         }
         // Catalogue also has nothing. Only emit a rejection when we know a recipe was expected
         // but doesn't exist in the crafting system (NO_CRAFTING_RECIPE). GATE_DISABLED with no
         // catalogue task is ambiguous (the user turned the macro off and the item isn't in the
         // catalogue) — emit a generic failure rather than a misleading "furnace" message.
         if (probe.outcome() == CraftMacroTasks.MacroOutcome.NO_CRAFTING_RECIPE) {
            String itemName = items[0].getMatches().length == 1
                  ? ItemHelper.stripItemName(items[0].getMatches()[0])
                  : "that item";
            // WS5: Before emitting the generic "no path" rejection, probe the smithing registry.
            // If a SmithingTransformRecipe produces the requested output, redirect the model to
            // use 'smith' instead of implying there is no path — a truthful, actionable redirect
            // (DESIGN.md §3). The probe is deterministic (registry-backed, no model calls).
            if (items[0].getMatches().length == 1) {
               Item outputItem = items[0].getMatches()[0];
               ServerLevel world = mod.getWorld();
               if (world != null) {
                  Optional<SmithingRecipeAccess.SmithingResolution> smithResolution =
                        SMITHING_RECIPE_ACCESS.resolve(
                              world.getRecipeManager(), outputItem, world.registryAccess());
                  if (smithResolution.isPresent()) {
                     // Smithing-able output: redirect both audiences to 'smith'.
                     String smithRedirect = itemName + " is a smithing-table upgrade — use"
                           + " `smith " + itemName.replace(' ', '_') + "` instead of `get`.";
                     mod.reportAgenticProgress(Component.translatable("message.playerengine.get.smithing_only",
                           ItemHelper.displayName(outputItem)), true);
                     this.finishWithError(smithRedirect);
                     return null;
                  }
               }
            }
            // Truthful, non-asserting wording: this branch fires for ANY registered item with no
            // crafting-table recipe AND no catalogue task — not only furnace/smithing items (e.g.
            // spawn eggs, command blocks, obtain-only items). State only the known facts (no crafting
            // recipe + no gather/smelt/smith path) without inventing a furnace requirement we have not
            // verified (DESIGN.md §3 / "never invent certainty").
            String rejection = "Cannot craft " + itemName
                  + ": there is no crafting-table recipe for it and no smithing-table"
                  + " transform recipe for it. If it can be smelted or mined, use"
                  + " `smelt` or `mine` directly.";
            // Player channel (milestone = true so the rate limiter never swallows it).
            mod.reportAgenticProgress(Component.translatable("message.playerengine.get.no_recipe", ItemHelper.displayName(
                  items[0].getMatches().length == 1 ? items[0].getMatches()[0] : null)), true);
            // Model channel: route through finishWithError so the executor marks the command
            // FAILED and the model receives the explicit rejection in its command-completion
            // InfoMessage rather than a silent success.
            this.finishWithError(rejection);
         } else {
            // GATE_DISABLED with no catalogue task: plain finish (no item, no rejection needed —
            // the model knows macros are disabled if it checks the world snapshot).
            this.finish();
         }
         return null;
      }
      return TaskCatalogue.getSquashedItemTask(items);
   }

   private static String buildStepId(ItemTarget... items) {
      List<String> parts = new ArrayList<>();
      for (ItemTarget target : items) {
         if (target.isCatalogueItem()) {
            parts.add(target.getCatalogueName() + "x" + target.getTargetCount());
         } else if (target.getMatches().length == 1) {
            parts.add(ItemHelper.stripItemName(target.getMatches()[0]) + "x" + target.getTargetCount());
         } else {
            parts.add("multi");
         }
      }
      return "get:" + String.join(",", parts);
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      ItemList items;
      try {
         items = parser.get(ItemList.class);
      } catch (CommandException e) {
         // Input-gate rejection (item does not exist / invalid name): emit a player-facing chat
         // line BEFORE rethrowing so both audiences see the rejection. The model already gets the
         // standard "Command feedback: get FAILED. The error was <msg>." InfoMessage via the
         // executor's error route; this adds the matching human-readable line (DESIGN.md §3 /
         // AGENTS.md dual-audience requirement).
         mod.reportAgenticProgress(e.forPlayer(Component.translatable("message.playerengine.get.specify_item")), true);
         throw e;
      }
      // Capture who asked and the requested counts now: completion may arrive after another turn.
      this.getItems(mod, GiveFollowUp.of(this.commandRequester(mod), items.items), items.items);
   }
}
