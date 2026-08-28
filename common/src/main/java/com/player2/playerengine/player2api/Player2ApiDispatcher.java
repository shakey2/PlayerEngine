package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;

/**
 * Routes Player2 HTTP either through the connected client, server JVM with player auth, or stored token.
 */
public final class Player2ApiDispatcher {

    private Player2ApiDispatcher() {
    }

    public static Map<String, JsonElement> route(PlayerEngineController controller, String clientId, String method,
            String endpoint, JsonObject body,
            Player2PayerResolution.ApiBillingContext billing) throws Exception {
        var cfg = Player2ServerConfigHolder.get();

        if (billing == null) {
            billing = Player2PayerResolution.resolve(controller, null, clientId);
        }

        if (cfg.isDedicatedClientProxy()) {
            if (billing.onlinePayer() == null) {
                throw new IllegalStateException(
                        "Dedicated client-proxy mode requires the billing player to be online.");
            }
            long startedNanos = System.nanoTime();
            Map<String, JsonElement> response = Player2ClientApiBridge.sendJson(
                    billing.onlinePayer(), clientId, method, endpoint, body);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DEDICATED_PROXY);
            return response;
        }

        if (billing.useStoredToken() && billing.storedTokenUsername() != null) {
            long startedNanos = System.nanoTime();
            Map<String, JsonElement> response = Player2HTTPUtils.sendRequestWithStoredToken(
                    billing.storedTokenUsername(), clientId, endpoint, method, body);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.STORED_TOKEN);
            return response;
        }

        if (billing.onlinePayer() != null) {
            long startedNanos = System.nanoTime();
            Map<String, JsonElement> response = Player2HTTPUtils.sendRequest(
                    billing.onlinePayer(), clientId, endpoint, method, body);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DIRECT);
            return response;
        }

        throw new IllegalStateException(
                "No billing player available for Player2 API call (offline or missing token).");
    }

    /** Single-player context calls (e.g. character list) where {@link PlayerEngineController} is not available. */
    public static Map<String, JsonElement> routeSimple(ServerPlayer player, String clientId, String method,
            String endpoint, JsonObject body) throws Exception {
        var cfg = Player2ServerConfigHolder.get();
        if (cfg.isDedicatedClientProxy()) {
            long startedNanos = System.nanoTime();
            Map<String, JsonElement> response = Player2ClientApiBridge.sendJson(player, clientId, method, endpoint, body);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DEDICATED_PROXY);
            return response;
        }
        long startedNanos = System.nanoTime();
        Map<String, JsonElement> response = Player2HTTPUtils.sendRequest(player, clientId, endpoint, method, body);
        Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                Player2ResponseModelLogger.Transport.DIRECT);
        return response;
    }
}
