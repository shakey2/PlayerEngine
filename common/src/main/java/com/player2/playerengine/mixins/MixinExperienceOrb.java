package com.player2.playerengine.mixins;

import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Cancels matching native awards before vanilla searches for a mergeable orb. */
@Mixin(ExperienceOrb.class)
public final class MixinExperienceOrb {
    @Inject(
            method = "award(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/phys/Vec3;I)V",
            at = @At("HEAD"),
            cancellable = true)
    private static void playerengine$capture(ServerLevel level, Vec3 position, int amount, CallbackInfo callback) {
        if (VanillaExperienceCapture.tryCapture(level, position, amount)) {
            callback.cancel();
        }
    }
}
