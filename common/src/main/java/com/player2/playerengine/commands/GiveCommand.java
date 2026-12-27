package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.entity.GiveItemToPlayerTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.FuzzySearchHelper;
import com.player2.playerengine.util.helpers.ItemHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

public class GiveCommand extends Command {
   public GiveCommand() throws CommandException {
      super(
         "give",
         "Give or drop an item to a player; the username comes first. Examples: `give Steve diamond 3` gives player Steve 3 diamonds. Without a username the player who asked receives the items (the owner only when no player asked); if the recipient is not nearby, nothing is handed over.",
         new Arg<>(String.class, "username", null, 2),
         new Arg<>(String.class, "item"),
         new Arg<>(Integer.class, "count", 1, 1)
      );
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      String username = parser.get(String.class);
      String item = parser.get(String.class);
      int count = parser.get(Integer.class);
      if (username == null) {
         username = defaultRecipient(this.commandRequester(mod), this.ownerName(mod));
         if (username == null) {
            Debug.logWarning("give without a username: no player asked and there is no owner.");
            this.finishWithError("give did not run: no player was named and no player asked; name one with "
                  + "`give <username> <item> <count>`");
            return;
         }
      }

      ItemTarget target = null;
      if (TaskCatalogue.taskExists(item)) {
         target = TaskCatalogue.getItemTarget(item, count);
      } else {
         for (int i = 0; i < mod.getInventory().getContainerSize(); i++) {
            ItemStack stack = mod.getInventory().getItem(i);
            if (!stack.isEmpty()) {
               String name = ItemHelper.stripItemName(stack.getItem());
               if (name.equals(item)) {
                  target = new ItemTarget(stack.getItem(), count);
                  break;
               }
            }
         }
      }

      if (!this.isPlayerLoaded(mod, username)) {
         List<String> nearby = this.loadedPlayerNames(mod);
         Debug.logMessage(
            "No user in render distance found with username \""
               + username
               + "\". Maybe this was a typo or there is a user with a similar name around? Nearby users: ["
               + String.join(",", nearby)
               + "]."
         );
         // M1: never redirect to someone else; keep the items and tell both audiences nothing was handed over.
         this.reportPlayer(mod, Component.translatable("message.playerengine.give.recipient_not_nearby",
               bounded(username, MAX_NAME_CHARS), bounded(item, MAX_ITEM_CHARS)));
         this.finishWithError(notNearbyFeedback(username, item, count, nearby));
      } else {
         if (target != null) {
            this.startDelivery(mod, username, item, target);
         } else {
            Set<String> validNames = new HashSet<>(TaskCatalogue.resourceNames());

            for (int ix = 0; ix < mod.getInventory().getContainerSize(); ix++) {
               ItemStack stack = mod.getInventory().getItem(ix);
               if (!stack.isEmpty()) {
                  String name = ItemHelper.stripItemName(stack.getItem());
                  validNames.add(name);
               }
            }

            String closestMatch = FuzzySearchHelper.getClosestMatchMinecraftItems(item, validNames);
            mod.log("Item not found or task does not exist for item: \"" + item + "\". Does the user mean \"" + closestMatch + "\"?");
            this.finish();
         }
      }
   }

   /** Starts the tracked delivery (obtaining missing items first); a seam so tests can run the real {@link #call}. */
   void startDelivery(PlayerEngineController mod, String recipient, String item, ItemTarget target) {
      boolean alreadyHaveItems = StorageHelper.itemTargetsMet(mod, target);
      ResourceTask obtainTask = alreadyHaveItems ? null : TaskCatalogue.getItemTask(target);
      if (!alreadyHaveItems && obtainTask == null) {
         mod.log(
            "Cannot give \""
               + item
               + "\": no catalogue task to obtain that item and it is not already in inventory."
         );
         this.finish();
         return;
      }

      Debug.logMessage("USER: " + recipient + " : ITEM: " + item + " x " + target.getTargetCount());
      GiveItemToPlayerTask task = new GiveItemToPlayerTask(recipient, target);
      mod.runUserTaskTracked(
            buildStepId(recipient, target),
            "give_items",
            task,
            RollbackPolicy.NONE,
            () -> this.finishFromOutcome(mod, recipient, task));
   }

   /** The player whose turn issued this command line (see {@link AgentConversationData#getCommandRequester}). */
   final String commandRequester(PlayerEngineController mod) {
      return this.conversation(mod).getCommandRequester();
   }

   /** The bot's conversation; a seam so offline tests can bind their own (the requester lookup stays real). */
   AgentConversationData conversation(PlayerEngineController mod) {
      return ConversationManager.getOrCreateEventQueueData(mod);
   }

   String ownerName(PlayerEngineController mod) {
      return mod.getOwner() == null ? null : mod.getOwner().getName().getString();
   }

   boolean isPlayerLoaded(PlayerEngineController mod, String username) {
      return mod.getEntityTracker().isPlayerLoaded(username);
   }

   List<String> loadedPlayerNames(PlayerEngineController mod) {
      return mod.getEntityTracker().getAllLoadedPlayerUsernames();
   }

   void reportPlayer(PlayerEngineController mod, Component message) {
      mod.reportAgenticProgress(message, true);
   }

   private static final int MAX_NAME_CHARS = 32;
   private static final int MAX_ITEM_CHARS = 64;
   private static final int MAX_NEARBY_NAMES = 8;

   /** Short, bounded model feedback for a recipient who is not nearby (M1): nothing handed over, items kept. */
   static String notNearbyFeedback(String recipient, String item, int count, List<String> nearby) {
      List<String> shown = nearby.stream().limit(MAX_NEARBY_NAMES).map(name -> bounded(name, MAX_NAME_CHARS)).toList();
      return "give did not deliver: " + bounded(recipient, MAX_NAME_CHARS) + " is not nearby, so nothing was handed "
            + "over and you keep any " + bounded(item, MAX_ITEM_CHARS) + " x" + count + " you hold; tell them, and give "
            + "it when they are nearby. Nearby players: [" + String.join(", ", shown)
            + (nearby.size() > MAX_NEARBY_NAMES ? ", ..." : "") + "]";
   }

   private static String bounded(String value, int max) {
      return value.length() > max ? value.substring(0, max) : value;
   }

   private void finishFromOutcome(
         PlayerEngineController mod, String recipient, GiveItemToPlayerTask task) {
      int delivered = task.totalDelivered();
      int requested = task.totalRequested();
      switch (task.outcome()) {
         case SUCCEEDED -> this.finishWithInfo(
               "item delivery completed: dropped " + delivered + " of " + requested
                     + " requested items for " + recipient);
         case TARGET_UNAVAILABLE -> {
            mod.reportAgenticProgress(Component.translatable(
                  "message.playerengine.give.target_unavailable",
                  recipient, delivered, requested), true);
            this.finishWithError(
                  "give failed after dropping " + delivered + " of " + requested
                        + " requested items because " + recipient + " is no longer nearby");
         }
         case ITEM_UNAVAILABLE -> {
            mod.reportAgenticProgress(Component.translatable(
                  "message.playerengine.give.item_unavailable",
                  recipient, delivered, requested), true);
            this.finishWithError(
                  "give failed after dropping " + delivered + " of " + requested
                        + " requested items because the remaining items could not be obtained");
         }
         case TRANSFER_FAILED -> {
            mod.reportAgenticProgress(Component.translatable(
                  "message.playerengine.give.transfer_failed",
                  recipient, delivered, requested), true);
            this.finishWithError(
                  "give failed after dropping " + delivered + " of " + requested
                        + " requested items because the remaining inventory-to-world transfer could not complete safely");
         }
         case CANCELLED -> {
            mod.reportAgenticProgress(Component.translatable(
                  "message.playerengine.give.cancelled",
                  recipient, delivered, requested), true);
            this.finishWithNote(
                  "item delivery stopped after dropping " + delivered + " of " + requested
                        + " requested items for " + recipient + "; do not assume the remainder was dropped");
         }
         case RUNNING -> {
            mod.reportAgenticProgress(Component.translatable(
                  "message.playerengine.give.cancelled",
                  recipient, delivered, requested), true);
            this.finishWithError(
                  "give stopped before recording a terminal outcome; do not assume any remaining items were dropped");
         }
      }
   }

   /**
    * Recipient when the username is omitted: the player whose turn issued the command (the "named or
    * prompting player" scope), online or not; the owner only when no player asked; {@code null} when neither
    * (M1). An unavailable requester is reported as non-delivery by {@link #call}, never redirected.
    */
   static String defaultRecipient(String requester, String ownerName) {
      if (requester != null && !requester.isBlank()) {
         return requester;
      }
      return ownerName;
   }

   private static String buildStepId(String recipient, ItemTarget target) {
      String itemId;
      if (target.isCatalogueItem()) {
         itemId = target.getCatalogueName();
      } else if (target.getMatches().length == 1) {
         itemId = ItemHelper.stripItemName(target.getMatches()[0]);
      } else {
         itemId = "multi";
      }
      if (itemId.length() > 64) {
         itemId = itemId.substring(0, 64);
      }
      return "give:" + recipient + ":" + itemId + "x" + target.getTargetCount();
   }
}
