package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendResult;
import com.player2.playerengine.player2api.utils.TokenSubject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Client side of the dedicated-server Player2 proxy: runs one decoded {@link Player2ProxyRequestCodec.ProxyRequest}
 * with the local player's own token and discovery, through {@link Player2HTTPUtils#sendAs}. No Minecraft client
 * types, so it runs headless in self-tests.
 *
 * <p>The client never recomputes routing: it attaches the server's trailer values (already checked by the
 * codec) to {@code POST /v1/chat/completions} only, and drops them for any other request.
 */
public final class Player2ProxyClientHandler {
    private static final Logger LOGGER = LogManager.getLogger();
    /** Failure text sent back to the server is short and bounded. */
    static final int MAX_FAILURE_MESSAGE_CHARS = 256;

    private Player2ProxyClientHandler() {
    }

    /** What the client answers in the (unchanged) response packet. */
    public record Outcome(boolean success, String payloadText) {
    }

    /** Never throws: any failure becomes {@code success=false} with a short message, as before. */
    public static Outcome execute(Player2ProxyRequestCodec.ProxyRequest request, TokenSubject subject) {
        try {
            JsonObject body = null;
            byte[] payload = request.body();
            if (payload != null && payload.length > 0) {
                body = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            }
            ChatRequestRouting routing = request.routing().orElse(null);
            if (routing != null && !Player2HTTPUtils.isRoutableChatRequest(request.method(), request.endpoint())) {
                routing = null;
            }
            LOGGER.info("Client: Player2 proxy {} {} {}", request.requestId(), request.method(), request.endpoint());
            LOGGER.debug("Client: Player2 proxy {} routing feature={} suggested={}", request.requestId(),
                    routing == null ? "none" : routing.featureKey(),
                    routing == null || routing.suggestedModel() == null ? "none" : routing.suggestedModel());

            Player2SendResult result = Player2HTTPUtils.sendAs(subject, request.clientId(), request.endpoint(),
                    request.method(), body, Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            JsonObject response = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : result.response().entrySet()) {
                response.add(entry.getKey(), entry.getValue());
            }
            return new Outcome(true, response.toString());
        } catch (Exception e) {
            LOGGER.warn("Client: Player2 proxy {} failed: {}", request.requestId(), e.getMessage());
            return new Outcome(false, boundedFailureMessage(e));
        }
    }

    static String boundedFailureMessage(Exception e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (message.length() > MAX_FAILURE_MESSAGE_CHARS) {
            int end = MAX_FAILURE_MESSAGE_CHARS;
            if (java.lang.Character.isHighSurrogate(message.charAt(end - 1))) {
                end--;
            }
            message = message.substring(0, end);
        }
        return message;
    }
}
