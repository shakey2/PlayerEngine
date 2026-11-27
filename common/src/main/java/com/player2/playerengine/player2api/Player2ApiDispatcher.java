package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendResult;
import com.player2.playerengine.player2api.utils.TokenSubject;
import com.player2.playerengine.telemetry.record.Player2CallObserver;
import com.player2.playerengine.telemetry.record.TelemetryCallContext;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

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
        return route(controller, clientId, method, endpoint, body, billing, null);
    }

    /**
     * Routing-aware dispatch; same branch order (proxy → stored token → online payer). A non-null
     * {@code routing} is allowed only on {@code POST /v1/chat/completions} ({@link IllegalArgumentException}).
     *
     * <p>Logging per branch: the online-payer and stored-token branches log {@link Player2SendResult#routingUsed()}
     * (the routing of the attempt that succeeded, e.g. the non-patron suggestion after a changed-token 402
     * resend) as {@code suggested=}. The dedicated-proxy branch gets no acknowledgement back (the reply packet is
     * unchanged), so it logs its own computed routing as {@code suggestionComputed=}.
     */
    public static Map<String, JsonElement> route(PlayerEngineController controller, String clientId, String method,
            String endpoint, JsonObject body,
            Player2PayerResolution.ApiBillingContext billing, @Nullable ChatRequestRouting routing) throws Exception {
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
            Map<String, JsonElement> response;
            try {
                response = Player2ClientApiBridge.sendJson(
                        billing.onlinePayer(), clientId, method, endpoint, body,
                        Player2ClientApiBridge.defaultTimeoutForEndpoint(endpoint), routing);
            } catch (Exception e) {
                observe(method, endpoint, Player2ResponseModelLogger.Transport.DEDICATED_PROXY,
                        routing, startedNanos, null, e);
                throw e;
            }
            observe(method, endpoint, Player2ResponseModelLogger.Transport.DEDICATED_PROXY,
                    routing, startedNanos, response, null);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DEDICATED_PROXY, routing);
            return response;
        }

        if (billing.useStoredToken() && billing.storedTokenUsername() != null) {
            long startedNanos = System.nanoTime();
            Player2SendResult result;
            try {
                result = Player2HTTPUtils.sendRequestWithStoredToken(
                        billing.storedTokenUsername(), clientId, endpoint, method, body,
                        Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            } catch (Exception e) {
                observe(method, endpoint, Player2ResponseModelLogger.Transport.STORED_TOKEN,
                        routing, startedNanos, null, e);
                throw e;
            }
            Map<String, JsonElement> response = result.response();
            observe(method, endpoint, Player2ResponseModelLogger.Transport.STORED_TOKEN,
                    result.routingUsed(), startedNanos, response, null);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.STORED_TOKEN, result.routingUsed());
            return response;
        }

        if (billing.onlinePayer() != null) {
            long startedNanos = System.nanoTime();
            Player2SendResult result;
            try {
                result = Player2HTTPUtils.sendAs(TokenSubject.of(billing.onlinePayer()), clientId,
                        endpoint, method, body, Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            } catch (Exception e) {
                observe(method, endpoint, Player2ResponseModelLogger.Transport.DIRECT,
                        routing, startedNanos, null, e);
                throw e;
            }
            Map<String, JsonElement> response = result.response();
            observe(method, endpoint, Player2ResponseModelLogger.Transport.DIRECT,
                    result.routingUsed(), startedNanos, response, null);
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DIRECT, result.routingUsed());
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
            Map<String, JsonElement> response;
            try (TelemetryCallContext ignored = TelemetryCallContext.withSubject(player.getUUID())) {
                try {
                    response = Player2ClientApiBridge.sendJson(player, clientId, method, endpoint, body);
                } catch (Exception e) {
                    observe(method, endpoint, Player2ResponseModelLogger.Transport.DEDICATED_PROXY,
                            null, startedNanos, null, e);
                    throw e;
                }
                observe(method, endpoint, Player2ResponseModelLogger.Transport.DEDICATED_PROXY,
                        null, startedNanos, response, null);
            }
            Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                    Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                    Player2ResponseModelLogger.Transport.DEDICATED_PROXY);
            return response;
        }
        long startedNanos = System.nanoTime();
        Map<String, JsonElement> response;
        try (TelemetryCallContext ignored = TelemetryCallContext.withSubject(player.getUUID())) {
            try {
                response = Player2HTTPUtils.sendRequest(player, clientId, endpoint, method, body);
            } catch (Exception e) {
                observe(method, endpoint, Player2ResponseModelLogger.Transport.DIRECT,
                        null, startedNanos, null, e);
                throw e;
            }
            observe(method, endpoint, Player2ResponseModelLogger.Transport.DIRECT,
                    null, startedNanos, response, null);
        }
        Player2ResponseModelLogger.logSuccessfulResponse(method, endpoint, response,
                Player2ResponseModelLogger.elapsedMillisSince(startedNanos),
                Player2ResponseModelLogger.Transport.DIRECT);
        return response;
    }

    private static void observe(String method, String endpoint, Player2ResponseModelLogger.Transport transport,
            @Nullable ChatRequestRouting routing, long startedNanos, Map<String, JsonElement> response,
            Throwable failure) {
        Player2CallObserver.onCall(method, endpoint, transport, routing, startedNanos, response, failure);
    }
}
