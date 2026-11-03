package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import dev.architectury.networking.NetworkManager;
import dev.architectury.platform.Platform;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * S2C/C2S proxy for arbitrary Player2 API calls on the connected client (device auth + local app / web).
 */
public final class Player2ClientApiBridge {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final int MAX_PAYLOAD_BYTES = 1_048_576;
    /** Conservative ceiling for non-chat proxy calls (auth, characters, large payloads). */
    private static final long DEFAULT_REQUEST_TIMEOUT_SECONDS = 180;
    /**
     * Chat completion bridge calls drive the AI turn-by-turn loop and gate a per-billing bucket
     * while in flight. A multi-minute wait on a slow/disconnected client client used to wedge the
     * entire server; cap chat completions at this value so a stuck request unblocks the bucket
     * before the operator notices.
     */
    private static final long CHAT_COMPLETION_TIMEOUT_SECONDS = 45;
    private static final String CHAT_COMPLETION_ENDPOINT = "/v1/chat/completions";
    private static final Map<String, PendingRequest> PENDING_REQUESTS = new ConcurrentHashMap<>();
    /** Players for whom the relay-trailer note was already logged this session (no capability is tracked). */
    private static final Set<UUID> RELAY_NOTE_LOGGED = ConcurrentHashMap.newKeySet();

    private record PendingRequest(UUID playerId, CompletableFuture<JsonObject> future) {
    }

    private Player2ClientApiBridge() {
    }

    /** Endpoint-aware default timeout used by the unparameterised overloads. */
    public static long defaultTimeoutForEndpoint(String endpoint) {
        if (endpoint != null && endpoint.contains(CHAT_COMPLETION_ENDPOINT)) {
            return CHAT_COMPLETION_TIMEOUT_SECONDS;
        }
        return DEFAULT_REQUEST_TIMEOUT_SECONDS;
    }

    public static Map<String, JsonElement> sendJson(ServerPlayer player, String clientId, String method,
            String endpoint, JsonObject requestBody) throws Exception {
        return sendJson(player, clientId, method, endpoint, requestBody, defaultTimeoutForEndpoint(endpoint));
    }

    public static Map<String, JsonElement> sendJson(ServerPlayer player, String clientId, String method,
            String endpoint, JsonObject requestBody, long timeoutSeconds) throws Exception {
        return sendJson(player, clientId, method, endpoint, requestBody, timeoutSeconds, null);
    }

    /**
     * Routing-aware relay: the server-computed routing travels in the request packet trailer and the player's
     * game attaches the headers. The reply packet is unchanged, so the caller cannot learn whether it did.
     */
    public static Map<String, JsonElement> sendJson(ServerPlayer player, String clientId, String method,
            String endpoint, JsonObject requestBody, long timeoutSeconds, @Nullable ChatRequestRouting routing)
            throws Exception {
        JsonObject response = sendJsonObject(player, clientId, method, endpoint, requestBody, timeoutSeconds, routing);
        return toMap(response);
    }

    public static JsonObject sendJsonObject(ServerPlayer player, String clientId, String method, String endpoint,
            JsonObject requestBody) throws Exception {
        return sendJsonObject(player, clientId, method, endpoint, requestBody, defaultTimeoutForEndpoint(endpoint));
    }

    /**
     * Completes any in-flight proxy futures for {@code playerId} so disconnect does not wait for
     * {@link #sendJsonObject} {@code future.get} timeouts (Phase A3).
     */
    public static void cancelPendingForPlayer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        for (Iterator<Map.Entry<String, PendingRequest>> it = PENDING_REQUESTS.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, PendingRequest> e = it.next();
            if (playerId.equals(e.getValue().playerId())) {
                e.getValue().future().completeExceptionally(
                        new CancellationException(StopReason.CANCELLED_DISCONNECT.name()));
                it.remove();
            }
        }
    }

    /**
     * Logs once per player per session that routing went out in the relay trailer. The server can't tell an
     * older client, which ignores the trailer and uses the player's own default model.
     *
     * @return true when this call logged the note
     */
    static boolean noteRelayTrailer(UUID playerId, String playerName) {
        if (playerId == null || !RELAY_NOTE_LOGGED.add(playerId)) {
            return false;
        }
        LOGGER.info("Player2 routing for {} is sent in the relay trailer; clients older than PlayerEngine {} "
                + "ignore it and use the player's own default model", playerName, modVersionForLog());
        return true;
    }

    /** Clears the relay note for one player (call on {@code PLAYER_QUIT}). */
    public static void onPlayerQuit(UUID playerId) {
        if (playerId != null) {
            RELAY_NOTE_LOGGED.remove(playerId);
        }
    }

    /** Clears every relay note (call on server stop). */
    public static void onServerStopped() {
        RELAY_NOTE_LOGGED.clear();
    }

    private static String modVersionForLog() {
        try {
            return Platform.getMod(PlayerEngine.MOD_ID).getVersion();
        } catch (Throwable unavailable) {
            // Diagnostic only (and headless self-tests have no platform): fall back to a fixed phrase.
            return "this version";
        }
    }

    public static JsonObject sendJsonObject(ServerPlayer player, String clientId, String method, String endpoint,
            JsonObject requestBody, long timeoutSeconds) throws Exception {
        return sendJsonObject(player, clientId, method, endpoint, requestBody, timeoutSeconds, null);
    }

    /**
     * Sends one proxy request. A non-null {@code routing} is allowed only on {@code POST /v1/chat/completions}
     * ({@link IllegalArgumentException} otherwise). The total encoded size, trailer included, is checked
     * against the payload ceiling before anything is sent.
     */
    public static JsonObject sendJsonObject(ServerPlayer player, String clientId, String method, String endpoint,
            JsonObject requestBody, long timeoutSeconds, @Nullable ChatRequestRouting routing) throws Exception {
        if (routing != null && !Player2HTTPUtils.isRoutableChatRequest(method, endpoint)) {
            throw new IllegalArgumentException("Player2 routing is only allowed on POST "
                    + Player2HTTPUtils.CHAT_COMPLETIONS_ENDPOINT);
        }
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        PENDING_REQUESTS.put(requestId, new PendingRequest(player.getUUID(), future));

        try {
            byte[] payload = requestBody == null ? new byte[0]
                    : requestBody.toString().getBytes(StandardCharsets.UTF_8);

            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), player.registryAccess());
            boolean trailerWritten = Player2ProxyRequestCodec.encodeRequest(buf,
                    new Player2ProxyRequestCodec.ProxyRequest(requestId, clientId, method, endpoint, payload,
                            Optional.ofNullable(routing)));

            LOGGER.info("Server: Player2 proxy {} {} {} (timeout={}s) -> client {}",
                    requestId, method, endpoint, timeoutSeconds, player.getName().getString());
            if (trailerWritten) {
                noteRelayTrailer(player.getUUID(), player.getName().getString());
            }
            player.connection.send(NetworkManager.toPacket(NetworkManager.Side.S2C,
                    PlayerEngine.CLIENT_PLAYER2_PROXY_REQUEST_PACKET_ID, buf));

            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } finally {
            PENDING_REQUESTS.remove(requestId);
        }
    }

    public static void handleClientProxyResponse(RegistryFriendlyByteBuf buf, ServerPlayer player) {
        String requestId = buf.readUtf();
        boolean success = buf.readBoolean();
        byte[] payload = buf.readByteArray(MAX_PAYLOAD_BYTES);
        String responseText = new String(payload, StandardCharsets.UTF_8);

        PendingRequest pending = PENDING_REQUESTS.get(requestId);
        if (pending == null) {
            LOGGER.warn("Server: Ignoring Player2 proxy response for unknown request {}", requestId);
            return;
        }
        if (!pending.playerId().equals(player.getUUID())) {
            LOGGER.warn("Server: Ignoring Player2 proxy response {} from unexpected player {}", requestId,
                    player.getName().getString());
            return;
        }

        if (!success) {
            pending.future().completeExceptionally(new RuntimeException(responseText));
            return;
        }

        try {
            JsonObject response = JsonParser.parseString(responseText).getAsJsonObject();
            pending.future().complete(response);
        } catch (Exception e) {
            pending.future().completeExceptionally(e);
        }
    }

    public static Map<String, JsonElement> toMap(JsonObject response) {
        Map<String, JsonElement> responseMap = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : response.entrySet()) {
            responseMap.put(entry.getKey(), entry.getValue());
        }
        return responseMap;
    }
}
