package com.player2.playerengine.tasks.resources;

import com.player2.playerengine.structureprotection.MadeBlocks;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.MiningRequirement;
import com.player2.playerengine.util.helpers.StorageHelper;
import java.util.Arrays;
import net.minecraft.world.item.Item;

public class GetBuildingMaterialsTask extends Task {
   private final int count;

   public GetBuildingMaterialsTask(int count) {
      this.count = count;
   }

   @Override
   protected void onStart() {
   }

   @Override
   protected Task onTick() {
      // Not bricks: paths don't place them, and those that stand around belong to somebody.
      Item[] throwaways = Arrays.stream(this.controller.getModSettings().getThrowawayItems(this.controller, true))
         .filter(item -> !MadeBlocks.isMadeItem(this.controller.getBaritoneSettings(), this.controller.getWorld(), item.getDefaultInstance()))
         .toArray(Item[]::new);
      return new MineAndCollectTask(new ItemTarget[]{new ItemTarget(throwaways, this.count)}, MiningRequirement.WOOD);
   }

   @Override
   protected void onStop(Task interruptTask) {
   }

   @Override
   protected boolean isEqual(Task other) {
      return other instanceof GetBuildingMaterialsTask task ? task.count == this.count : false;
   }

   @Override
   public boolean isFinished() {
      return StorageHelper.getBuildingMaterialCount(this.controller) >= this.count;
   }

   @Override
   protected String toDebugString() {
      return "Collecting " + this.count + " building materials.";
   }
}
