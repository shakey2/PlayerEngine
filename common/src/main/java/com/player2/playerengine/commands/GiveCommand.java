package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.entity.GiveItemToPlayerTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.FuzzySearchHelper;
import com.player2.playerengine.util.helpers.ItemHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

public class GiveCommand extends Command {
   public GiveCommand() throws CommandException {
      super(
         "give",
         "Give or drop an item to a player. Examples: `give Ellie diamond 3` to give player with username Ellie 3 diamonds.",
         new Arg<>(String.class, "username", null, 2),
         new Arg<>(String.class, "item"),
         new Arg<>(Integer.class, "count", 1, 1)
      );
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      String username = parser.get(String.class);
      if (username == null) {
         if (mod.getOwner() == null) {
            mod.logWarning("No butler user currently present. Running this command with no user argument can ONLY be done via butler.");
            this.finish();
            return;
         }

         username = mod.getOwner().getName().getString();
      }

      String item = parser.get(String.class);
      int count = parser.get(Integer.class);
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

      if (!mod.getEntityTracker().isPlayerLoaded(username)) {
         String nearbyUsernames = String.join(",", mod.getEntityTracker().getAllLoadedPlayerUsernames());
         Debug.logMessage(
            "No user in render distance found with username \""
               + username
               + "\". Maybe this was a typo or there is a user with a similar name around? Nearby users: ["
               + nearbyUsernames
               + "]."
         );
         this.finish();
      } else {
         if (target != null) {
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

            Debug.logMessage("USER: " + username + " : ITEM: " + item + " x " + count);
            String recipient = username;
            GiveItemToPlayerTask task = new GiveItemToPlayerTask(recipient, target);
            mod.runUserTaskTracked(
                  buildStepId(recipient, target),
                  "give_items",
                  task,
                  RollbackPolicy.NONE,
                  () -> this.finishFromOutcome(mod, recipient, task));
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
