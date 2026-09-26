package com.player2.playerengine.mixins.baritone;

import com.player2.playerengine.automaton.api.utils.IBucketAccessor;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin({BucketItem.class})
public class MixinBucketItem implements IBucketAccessor {
   @Shadow
   @Final
   private Fluid content;

   @Override
   // Forge's supplier-backed BucketItem stores null in content and implements native getFluid().
   @Unique(silent = true)
   public Fluid getFluid() {
      return this.content;
   }
}
