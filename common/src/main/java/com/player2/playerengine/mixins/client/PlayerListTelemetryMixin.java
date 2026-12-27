package com.player2.playerengine.mixins.client;

import com.mojang.authlib.GameProfile;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opt-in telemetry (user telemetry plan 6.5, ZAR-673 T2): every player the integrated server places into its player
 * list (this mixin is client-only), also one a mod adds without a login, is recorded in this game's name ledger before
 * the server handles the placement. Names only, memory only. Optional target, every failure contained: the game is
 * never affected; a game in which this hook never runs is treated as uncovered. In 1.20.1 the method has no
 * {@code CommonListenerCookie} parameter.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListTelemetryMixin {
    @Inject(method = "placeNewPlayer", at = @At("HEAD"), require = 0)
    private void playerengine$telemetryPlacedName(Connection connection, ServerPlayer player,
                                                  CommonListenerCookie cookie, CallbackInfo callback) {
        try {
            GameProfile profile = player == null ? null : player.getGameProfile();
            if (profile != null && profile.getName() != null) {
                TelemetryRuntime.serverPlayerPlaced(profile.getName());
            }
        } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects the game
        }
    }
}
