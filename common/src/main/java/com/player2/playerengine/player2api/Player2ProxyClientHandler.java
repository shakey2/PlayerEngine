package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionReplyValidator;
import com.player2.playerengine.player2api.decision.DecisionSendResult;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendBound;
import com.player2.playerengine.player2api.utils.Player2SendResult;
import com.player2.playerengine.player2api.utils.TokenSubject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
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

    /** Upper bound of a carried decision send window on the client. */
    static final long MAX_DECISION_SEND_WINDOW_MS = 10_000L;
    /** Length of the relayed stand-in for a decision reply over the limit: one byte past it. */
    static final int OVER_LIMIT_STAND_IN_BYTES = DecisionReplyValidator.MAX_RESPONSE_BYTES + 1;

    /** Never throws: any failure becomes {@code success=false} with a short message, as before. */
    public static Outcome execute(Player2ProxyRequestCodec.ProxyRequest request, TokenSubject subject) {
        return execute(request, subject, System.nanoTime());
    }

    /**
     * {@code receivedNanos} is this client's monotonic clock at packet receipt. A {@code POST /v1/decisions}
     * runs only with a carried send window, through {@link Player2HTTPUtils#sendAsBounded} with the client bound
     * {@code receivedNanos + min(sendWindowMs, 10 s)}; it is never sent with {@code sendAs}. Every other request
     * runs exactly as before.
     */
    public static Outcome execute(Player2ProxyRequestCodec.ProxyRequest request, TokenSubject subject,
            long receivedNanos) {
        if (Player2ClientApiBridge.DECISIONS_ENDPOINT.equals(request.endpoint())) {
            return executeDecision(request, subject, receivedNanos);
        }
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

    private static Outcome executeDecision(Player2ProxyRequestCodec.ProxyRequest request, TokenSubject subject,
            long receivedNanos) {
        if (!"POST".equals(request.method()) || request.sendWindowMs().isEmpty()) {
            LOGGER.warn("Client: Player2 decision relay {} refused: not a bounded POST", request.requestId());
            return new Outcome(false, expiredRelayText());
        }
        long windowMs = Math.min(request.sendWindowMs().getAsLong(), MAX_DECISION_SEND_WINDOW_MS);
        Player2SendBound bound = new Player2SendBound(receivedNanos + windowMs * 1_000_000L);
        if (bound.remainingMs() < 1) {
            bound.abort();
            return new Outcome(false, expiredRelayText());
        }
        LOGGER.info("Client: Player2 decision relay {} (window={}ms)", request.requestId(), windowMs);
        DecisionSendResult result;
        try {
            result = Player2HTTPUtils.sendAsBounded(subject, request.clientId(), request.endpoint(),
                    request.body(), bound);
        } catch (RuntimeException unexpected) {
            result = bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED
                    ? new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED)
                    : new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
        }
        return decisionOutcome(result);
    }

    /**
     * The bounded reply text of a decision result; never contains an error body. A 200 is relayed as its original
     * bytes, unparsed, for the server's strict validation. The response packet carries text, so the two replies
     * whose bytes text cannot carry are relayed as stand-ins the server classifies exactly as the original:
     * over 65,536 bytes as {@link #OVER_LIMIT_STAND_IN_BYTES} spaces (rejected unparsed as too large), and invalid
     * UTF-8 as an empty text (rejected as malformed). Neither yields usage, so the attempt stays unknown and charged.
     */
    static Outcome decisionOutcome(DecisionSendResult result) {
        if (result instanceof DecisionSendResult.Answered answered) {
            byte[] original = answered.body();
            if (original.length > DecisionReplyValidator.MAX_RESPONSE_BYTES) {
                return new Outcome(true, " ".repeat(OVER_LIMIT_STAND_IN_BYTES));
            }
            try {
                return new Outcome(true, StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(original)).toString());
            } catch (CharacterCodingException notUtf8) {
                return new Outcome(true, "");
            }
        }
        if (result instanceof DecisionSendResult.NotSent notSent) {
            DecisionOutcome reason = notSent.reason();
            // Only a missed window is a confirmed not-sent; other local failures stay unknown to the server.
            return reason == DecisionOutcome.EXPIRED_AUTH || reason == DecisionOutcome.EXPIRED_QUEUED
                    || reason == DecisionOutcome.EXPIRED_RELAY || reason == DecisionOutcome.CANCELLED
                    ? new Outcome(false, expiredRelayText())
                    : new Outcome(false, Player2ClientApiBridge.DECISION_UNKNOWN_PREFIX
                            + DecisionOutcome.REQUEST_FAILED.code());
        }
        if (result instanceof DecisionSendResult.Failed failed) {
            return new Outcome(false, Player2ClientApiBridge.DECISION_FAILED_PREFIX + failed.status() + ":"
                    + failed.kind().code()
                    + (failed.retryAfterSeconds() == null ? "" : ":" + failed.retryAfterSeconds()));
        }
        DecisionSendResult.Unknown unknown = (DecisionSendResult.Unknown) result;
        return new Outcome(false, Player2ClientApiBridge.DECISION_UNKNOWN_PREFIX + unknown.reason().code());
    }

    private static String expiredRelayText() {
        return Player2ClientApiBridge.DECISION_NOT_SENT_PREFIX + DecisionOutcome.EXPIRED_RELAY.code();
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
