package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.multiversion.item.ItemVer;
import com.player2.playerengine.tasks.misc.EatFoodTask;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;

public class EatFoodCommand extends Command {
   public EatFoodCommand() throws CommandException {
      super("eat_food", "Eats food item from your inventory. ONLY CALL IF hunger < 20");
   }

   @Override
   protected void call(PlayerEngineController controller, ArgParser parser) throws CommandException {
      if(controller.getBaritone().getEntityContext().hungerManager().getFoodLevel() >= 20){
         throw new CommandException("Tried to call eatFood, but hunger was too high. You may not eat if hunger is full.");
      }

      if (parser.getArgUnits().length != 1) {
        this.finishWithError("eat_food needs exactly one food item, for example `eat_food bread`.",
              CommandFailureCode.INVALID_ARGUMENT);
        return;
      }
      String itemNameAsString = parser.getArgUnits()[0].toLowerCase();
      // Resolve via the item registry so modded foods are accepted.
      // The AI passes either "bread" (minecraft namespace implied) or "namespace:path" for modded items.
      // 1.21.1: ResourceLocation no longer has a new ResourceLocation(String) constructor;
      // use ResourceLocation.tryParse(String), null if invalid, which handles both "namespace:path" and bare "path" forms.
      String resourceString = itemNameAsString.contains(":") ? itemNameAsString : "minecraft:" + itemNameAsString;
      ResourceLocation location = ResourceLocation.tryParse(resourceString);
      Item a = location == null ? null : BuiltInRegistries.ITEM.get(location);
      if (a == null || !ItemVer.isFood(a)) {
        this.finishWithError("that is not a food item; name one food item from the inventory.",
              CommandFailureCode.INVALID_ARGUMENT);
        return;
      }
      controller.runUserTask(new EatFoodTask(a), () -> this.finish());
   }
}
