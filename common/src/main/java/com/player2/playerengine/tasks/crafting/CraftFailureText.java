package com.player2.playerengine.tasks.crafting;

import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.ItemHelper;
import java.util.Arrays;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.Item;

/** What a player reads when a craft can't be finished. The English reason beside each line is for the AI and the log. */
final class CraftFailureText {
   private CraftFailureText() {}

   static Component line(String key, Object... args) {
      return Component.translatable("message.playerengine.craft." + key, args);
   }

   /** The items that are still missing, or a general line when none is known. */
   static Component stillNeeded(Item output, List<ItemTarget> owed) {
      MutableComponent missing = Component.empty();
      for (ItemTarget target : owed) {
         if (ItemTarget.nullOrEmpty(target) || target.getTargetCount() <= 0) continue;
         if (!missing.getSiblings().isEmpty()) missing.append(", ");
         missing.append(Component.translatable("message.playerengine.item.count", target.getTargetCount(), name(target)));
      }
      return missing.getSiblings().isEmpty()
            ? line("no_source", ItemHelper.displayName(output))
            : line("still_needed", ItemHelper.displayName(output), missing);
   }

   /** A target that takes any wood is named so; any other one by its first item. */
   static Component name(ItemTarget target) {
      Item[] items = target.getMatches();
      if (items == null || items.length == 0) return ItemHelper.displayName((Item) null);
      if (items.length > 1 && isAll(items, ItemHelper.LOG)) return Component.translatable("message.playerengine.item.any_log");
      if (items.length > 1 && isAll(items, ItemHelper.PLANKS)) return Component.translatable("message.playerengine.item.any_planks");
      return ItemHelper.displayName(items[0]);
   }

   private static boolean isAll(Item[] items, Item[] family) {
      return Arrays.asList(family).containsAll(Arrays.asList(items));
   }
}
