package com.player2.playerengine.mixins.client;

import com.mojang.authlib.GameProfile;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Opt-in telemetry (user telemetry plan 6.5, ZAR-673 T2): the names of the players this client starts to see are
 * recorded in this game's name ledger before the packet is handled (the first call runs on the network thread, before
 * the handler is queued to the client thread), so the scrubber knows them before the client can log anything about
 * them. Names only, memory only. Optional target, every failure contained: the game is never affected.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPlayerInfoTelemetryMixin {
    @Inject(method = "handlePlayerInfoUpdate", at = @At("HEAD"), require = 0)
    private void playerengine$telemetryPlayersSeen(ClientboundPlayerInfoUpdatePacket packet, CallbackInfo callback) {
        try {
            List<String> names = new ArrayList<>();
            for (ClientboundPlayerInfoUpdatePacket.Entry entry : packet.newEntries()) {
                GameProfile profile = entry.profile();
                if (profile != null && profile.getName() != null) {
                    names.add(profile.getName());
                }
            }
            if (!names.isEmpty()) {
                TelemetryRuntime.clientPlayersSeen(names);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects the game
        }
    }
}
