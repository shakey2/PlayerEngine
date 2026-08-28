package com.player2.playerengine.mixins.client;

import com.player2.playerengine.enchanting.visual.EnchantingBookAnimationBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.EnchantmentTableBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.21.1 client-only table target; registration is owned by serial integration. */
@Mixin(EnchantmentTableBlockEntity.class)
public abstract class EnchantingTableBlockEntityMixin {
    @Shadow
    @Final
    private static RandomSource RANDOM;

    @Inject(method = "bookAnimationTick", at = @At("HEAD"), cancellable = true)
    private static void playerengine$animateLeasedCompanion(
            Level level,
            BlockPos pos,
            BlockState state,
            EnchantmentTableBlockEntity table,
            CallbackInfo callback) {
        if (EnchantingBookAnimationBridge.animate(level, pos, state, table, RANDOM)
                == EnchantingBookAnimationBridge.AnimationResult.HANDLED) {
            callback.cancel();
        }
    }
}
