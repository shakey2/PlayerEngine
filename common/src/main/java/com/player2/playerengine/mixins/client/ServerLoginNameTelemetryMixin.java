package com.player2.playerengine.mixins.client;

import com.player2.playerengine.telemetry.TelemetryRuntime;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opt-in telemetry (user telemetry plan 6.5, ZAR-673 T2): the integrated server (single player, LAN host; this mixin is
 * client-only) learns a connecting player's name from the hello packet. The name is recorded in this game's name
 * ledger here, before the server handles it, so it is known before any log line can name that player. Names only,
 * memory only. Optional target, every failure contained: the game is never affected; a game in which this hook never
 * runs is treated as uncovered (the runtime checks the host's own login before its join).
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class ServerLoginNameTelemetryMixin {
    @Inject(method = "handleHello", at = @At("HEAD"), require = 0)
    private void playerengine$telemetryLoginName(ServerboundHelloPacket packet, CallbackInfo callback) {
        try {
            TelemetryRuntime.serverPlayerLogin(packet.name());
        } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects the game
        }
    }
}
