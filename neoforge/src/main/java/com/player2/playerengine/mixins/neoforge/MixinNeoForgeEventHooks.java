package com.player2.playerengine.mixins.neoforge;

import com.player2.playerengine.automaton.api.entity.LivingEntityPlacementContext;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.event.EventHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = EventHooks.class, remap = false)
public abstract class MixinNeoForgeEventHooks {
    @Inject(method = "onPlayerDestroyItem", at = @At("HEAD"), cancellable = true)
    private static void playerengine$skipNullNpcDestroyEvent(
            Player player, ItemStack stack, InteractionHand hand, CallbackInfo callback) {
        if (player == null && LivingEntityPlacementContext.peek() != null) {
            callback.cancel();
        }
    }
}