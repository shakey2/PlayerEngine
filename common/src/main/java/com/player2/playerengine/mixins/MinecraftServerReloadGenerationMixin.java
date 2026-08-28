package com.player2.playerengine.mixins;

import com.player2.playerengine.enchanting.EnchantingReloadGeneration;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Decorates the exact 1.21.1 reload future at RETURN (the authoritative
 * implementation is decompiled-sources/1.21.1/net/minecraft/server/MinecraftServer.java:1578-1619).
 * The dependent future advances the epoch only after the original global
 * resource/tag swap has completed successfully; exceptional completion remains
 * exceptional.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerReloadGenerationMixin {
    @Inject(
            method = "reloadResources(Ljava/util/Collection;)Ljava/util/concurrent/CompletableFuture;",
            at = @At("RETURN"),
            cancellable = true)
    private void playerengine$decorateReload(
            Collection<String> selectedIds,
            CallbackInfoReturnable<CompletableFuture<Void>> callback) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        CompletableFuture<Void> original = callback.getReturnValue();
        callback.setReturnValue(EnchantingReloadGeneration.decorateReloadFutureForMixin(server, original));
    }
}
