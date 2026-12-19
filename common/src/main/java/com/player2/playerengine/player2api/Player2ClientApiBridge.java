package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.player2api.decision.DecisionAttemptContext;
import com.player2.playerengine.player2api.decision.DecisionLateReplySink;
import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionReplyValidator;
import com.player2.playerengine.player2api.decision.DecisionSendResult;
import com.player2.playerengine.player2api.decision.LateRelayReply;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.HttpApiException;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendBound;
import dev.architectury.networking.NetworkManager;
import dev.architectury.platform.Platform;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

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
    /** The command-decisions endpoint (server base {@code /v1} + {@code POST /decisions}). */
    public static final String DECISIONS_ENDPOINT = "/v1/decisions";
    /** Defensive ceiling for an accidental unbounded decisions call; bounded sends never use it. */
    private static final long DECISIONS_TIMEOUT_SECONDS = 10;
    /** Fixed cap of the decision correlation entries; inserting the 65th evicts the oldest. */
    public static final int DECISION_CORRELATION_CAP = 64;
    /** Bounded relay failure texts of a decision request (the response packet itself is unchanged). */
    public static final String DECISION_NOT_SENT_PREFIX = "pe-decisions:not_sent:";
    public static final String DECISION_FAILED_PREFIX = "pe-decisions:failed:";
    public static final String DECISION_UNKNOWN_PREFIX = "pe-decisions:unknown:";
    private static final Map<String, PendingRequest> PENDING_REQUESTS = new ConcurrentHashMap<>();
    /** Players for whom the relay-trailer note was already logged this session (no capability is tracked). */
    private static final Set<UUID> RELAY_NOTE_LOGGED = ConcurrentHashMap.newKeySet();
    /**
     * Financial correlation of committed decision relay requests, separate from the turn's wait
     * ({@link #PENDING_REQUESTS}): lets a late, authenticated reply reach the late-reply sink once. Synchronized,
     * access-ordered, capped at {@link #DECISION_CORRELATION_CAP}. Removed by the first authenticated reply,
     * by eviction or on server stop; player quit keeps it.
     */
    private static final Map<String, DecisionCorrelation> DECISION_CORRELATIONS = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DecisionCorrelation> eldest) {
                    return size() > DECISION_CORRELATION_CAP;
                }
            });
    private static final DecisionLateReplySink NO_OP_LATE_REPLY_SINK = (attemptId, reply) -> { };
    private static volatile DecisionLateReplySink decisionLateReplySink = NO_OP_LATE_REPLY_SINK;
    private static volatile @Nullable Runnable proxyResponseTestBarrier;

    /** One in-flight relay: a JSON waiter (every request but a decision) or a raw-bytes waiter (a decision). */
    private record PendingRequest(UUID playerId, @Nullable CompletableFuture<JsonObject> json,
                                  @Nullable CompletableFuture<byte[]> raw) {
        static PendingRequest json(UUID playerId, CompletableFuture<JsonObject> future) {
            return new PendingRequest(playerId, future, null);
        }

        static PendingRequest raw(UUID playerId, CompletableFuture<byte[]> future) {
            return new PendingRequest(playerId, null, future);
        }

        CompletableFuture<?> future() {
            return json != null ? json : raw;
        }
    }

    private record DecisionCorrelation(UUID expectedPlayerUuid, String attemptId, String billingKey) {
    }

    /** One decision relay destination: the payer's connection. Production wraps a {@link ServerPlayer}. */
    public interface DecisionRelayLink {
        UUID playerId();

        /** Encodes {@code request} without writing anything; the result is written at most once, after the commit. */
        PreparedRelayPacket prepare(Player2ProxyRequestCodec.ProxyRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface PreparedRelayPacket {
        void write() throws Exception;
    }

    private Player2ClientApiBridge() {
    }

    /** Endpoint-aware default timeout used by the unparameterised overloads. */
    public static long defaultTimeoutForEndpoint(String endpoint) {
        if (endpoint != null && endpoint.contains(CHAT_COMPLETION_ENDPOINT)) {
            return CHAT_COMPLETION_TIMEOUT_SECONDS;
        }
        if (DECISIONS_ENDPOINT.equals(endpoint)) {
            return DECISIONS_TIMEOUT_SECONDS;
        }
        return DEFAULT_REQUEST_TIMEOUT_SECONDS;
    }

    /**
     * Installs the financial late-reply sink (the spend ledger); {@code null} restores the no-op sink, which
     * leaves late attempts unknown. Called with the authenticated outcome of a decision relay reply, on time or
     * late, at most once per correlation entry.
     */
    public static void installDecisionLateReplySink(@Nullable DecisionLateReplySink sink) {
        decisionLateReplySink = sink == null ? NO_OP_LATE_REPLY_SINK : sink;
    }

    /**
     * TEST ONLY. Runs {@code barrier} in {@link #handleClientProxyResponse} after the player check (and the
     * sink call) and before the waiter's future is completed; {@code close()} removes it. Holds no data.
     */
    public static AutoCloseable installProxyResponseBarrierForTest(Runnable barrier) {
        proxyResponseTestBarrier = Objects.requireNonNull(barrier, "barrier");
        return () -> proxyResponseTestBarrier = null;
    }

    /**
     * Server side of one bounded decision relay to {@code payer}'s client. See
     * {@link #sendJsonBounded(DecisionRelayLink, String, String, byte[], Player2SendBound, DecisionAttemptContext)}.
     */
    public static DecisionSendResult sendJsonBounded(ServerPlayer payer, String clientId, String endpoint,
            byte[] body, Player2SendBound bound, DecisionAttemptContext ctx) {
        return sendJsonBounded(linkFor(payer), clientId, endpoint, body, bound, ctx);
    }

    /**
     * One bounded decision relay. Refused with {@code NotSent(relay_legacy_client)} unless the client announced
     * the bounded-send capability. Registers the financial correlation entry, encodes the request with a
     * version-2 trailer carrying {@code sendWindowMs} (the remaining milliseconds), commits the fence right before
     * the packet is written and waits at most the remaining milliseconds. Never resends. On timeout the pending
     * entry is removed and {@code Unknown(deadline)} returned; the correlation entry stays for a late reply.
     */
    public static DecisionSendResult sendJsonBounded(DecisionRelayLink link, String clientId, String endpoint,
            byte[] body, Player2SendBound bound, DecisionAttemptContext ctx) {
        Objects.requireNonNull(link, "link");
        Objects.requireNonNull(bound, "bound");
        Objects.requireNonNull(ctx, "ctx");
        UUID playerId = link.playerId();
        if (!Player2RelayCapabilities.supportsBoundedDecisions(playerId)) {
            bound.abort();
            return new DecisionSendResult.NotSent(DecisionOutcome.RELAY_LEGACY_CLIENT);
        }
        if (!DECISIONS_ENDPOINT.equals(endpoint) || body == null
                || (ctx.expectedPlayerUuid() != null && !ctx.expectedPlayerUuid().equals(playerId))) {
            bound.abort();
            return new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
        }
        if (bound.fence().state() != Player2SendBound.SendFence.State.OPEN || bound.remainingMs() < 1) {
            return new DecisionSendResult.NotSent(HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED));
        }

        String requestId = UUID.randomUUID().toString();
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        DecisionCorrelation correlation = new DecisionCorrelation(playerId, ctx.attemptId(), ctx.billingKey());
        PENDING_REQUESTS.put(requestId, PendingRequest.raw(playerId, future));
        DECISION_CORRELATIONS.put(requestId, correlation);
        boolean committed = false;
        try {
            int sendWindowMs = bound.remainingMs();
            PreparedRelayPacket packet;
            try {
                if (sendWindowMs < 1) {
                    return new DecisionSendResult.NotSent(
                            HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED));
                }
                packet = link.prepare(new Player2ProxyRequestCodec.ProxyRequest(requestId, clientId, "POST",
                        endpoint, body, Optional.empty(), OptionalLong.of(sendWindowMs)));
            } catch (Exception encodeFailure) {
                bound.abort();
                return new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
            }
            if (!bound.tryCommit()) {
                return new DecisionSendResult.NotSent(HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED));
            }
            committed = true;
            LOGGER.debug("Server: Player2 decision relay {} (window={}ms)", requestId, sendWindowMs);
            try {
                packet.write();
            } catch (Exception writeFailure) {
                return new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED);
            }
            try {
                // The client's original reply bytes, unparsed: validated strictly by the caller.
                return new DecisionSendResult.Answered(200,
                        future.get(Math.max(0, bound.remainingMs()), TimeUnit.MILLISECONDS));
            } catch (TimeoutException timeout) {
                return new DecisionSendResult.Unknown(DecisionOutcome.DEADLINE);
            } catch (CancellationException cancelled) {
                return new DecisionSendResult.Unknown(DecisionOutcome.CANCELLED);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new DecisionSendResult.Unknown(DecisionOutcome.CANCELLED);
            } catch (ExecutionException failed) {
                return resultForRelayFailure(failed.getCause());
            }
        } finally {
            PENDING_REQUESTS.remove(requestId);
            if (!committed) {
                // Nothing was sent: no reply can be owed to this attempt.
                DECISION_CORRELATIONS.remove(requestId, correlation);
            }
        }
    }

    private static DecisionRelayLink linkFor(ServerPlayer player) {
        Objects.requireNonNull(player, "player");
        return new DecisionRelayLink() {
            @Override
            public UUID playerId() {
                return player.getUUID();
            }

            @Override
            public PreparedRelayPacket prepare(Player2ProxyRequestCodec.ProxyRequest request) {
                RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), player.registryAccess());
                Player2ProxyRequestCodec.encodeRequest(buf, request);
                var packet = NetworkManager.toPacket(NetworkManager.Side.S2C,
                        PlayerEngine.CLIENT_PLAYER2_PROXY_REQUEST_PACKET_ID, buf);
                return () -> player.connection.send(packet);
            }
        };
    }

    /** The decision result of a relay reply that completed the waiter exceptionally. */
    private static DecisionSendResult resultForRelayFailure(@Nullable Throwable cause) {
        if (cause instanceof CancellationException) {
            return new DecisionSendResult.Unknown(DecisionOutcome.CANCELLED);
        }
        if (cause != null && cause.getClass() == RuntimeException.class) {
            return resultForRelayFailureText(cause.getMessage());
        }
        // Not a relay failure text (defensive: a decision waiter completes exceptionally with nothing else).
        return new DecisionSendResult.Unknown(DecisionOutcome.INVALID_REPLY);
    }

    /**
     * Parses a client's bounded decision failure text: {@code pe-decisions:not_sent:expired_relay} is a confirmed
     * not-sent ({@code Unknown(expired_relay)}: the packet was committed, the client sent no HTTP request);
     * {@code pe-decisions:failed:<status>:<kind>[:<retryAfter>]} is an HTTP status; anything else is UNKNOWN.
     */
    static DecisionSendResult resultForRelayFailureText(@Nullable String text) {
        if (text == null) {
            return new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED);
        }
        if (text.equals(DECISION_NOT_SENT_PREFIX + DecisionOutcome.EXPIRED_RELAY.code())) {
            return new DecisionSendResult.Unknown(DecisionOutcome.EXPIRED_RELAY);
        }
        if (text.startsWith(DECISION_FAILED_PREFIX)) {
            String[] parts = text.substring(DECISION_FAILED_PREFIX.length()).split(":", -1);
            if (parts.length == 2 || parts.length == 3) {
                Integer status = HTTPUtils.parseRetryAfterSeconds(parts[0]); // plain non-negative integer
                if (status != null && status >= 400 && status <= 599) {
                    HttpApiException.FailureKind kind = HttpApiException.kindForCode(parts[1]);
                    if (kind == null) {
                        kind = HttpApiException.classifyBoundedSend(status, null);
                    }
                    Integer retryAfter = parts.length == 3 ? HTTPUtils.parseRetryAfterSeconds(parts[2]) : null;
                    return Player2HTTPUtils.decisionResultForStatus(kind, status, retryAfter);
                }
            }
            return new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED);
        }
        if (text.startsWith(DECISION_UNKNOWN_PREFIX)) {
            String code = text.substring(DECISION_UNKNOWN_PREFIX.length());
            for (DecisionOutcome allowed : new DecisionOutcome[] {DecisionOutcome.DEADLINE,
                    DecisionOutcome.SERVER_ERROR, DecisionOutcome.RESPONSE_TOO_LARGE, DecisionOutcome.INVALID_REPLY}) {
                if (allowed.code().equals(code)) {
                    return new DecisionSendResult.Unknown(allowed);
                }
            }
        }
        return new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED);
    }

    /**
     * Financial evidence only: the allowlisted not-sent code of a failure reply, or the usage and echoed model of a
     * success reply under the validator's strict byte rules ({@link DecisionReplyValidator#financialEvidence}): an
     * over-limit, malformed, duplicate-member or non-object reply gives no usage and stays unknown and charged.
     */
    static LateRelayReply lateReplyFrom(boolean success, byte[] payload) {
        if (!success) {
            String text = new String(payload, StandardCharsets.UTF_8);
            return text.equals(DECISION_NOT_SENT_PREFIX + DecisionOutcome.EXPIRED_RELAY.code())
                    ? new LateRelayReply(null, DecisionOutcome.EXPIRED_RELAY.code())
                    : LateRelayReply.UNKNOWN;
        }
        return DecisionReplyValidator.financialEvidence(payload);
    }

    private static void reconcileDecision(DecisionCorrelation correlation, boolean success, byte[] payload) {
        try {
            decisionLateReplySink.reconcile(correlation.attemptId(), lateReplyFrom(success, payload));
        } catch (RuntimeException sinkFailure) {
            LOGGER.debug("Server: decision reply reconciliation failed ({})", sinkFailure.getClass().getSimpleName());
        }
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

    /** Clears every relay note and every decision correlation entry (call on server stop). */
    public static void onServerStopped() {
        RELAY_NOTE_LOGGED.clear();
        DECISION_CORRELATIONS.clear();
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
        PENDING_REQUESTS.put(requestId, PendingRequest.json(player.getUUID(), future));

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
        // The player is touched only when a matching entry exists (an unknown request id returns before).
        handleClientProxyResponse(player == null ? null : player.getUUID(),
                () -> player == null ? "unknown" : player.getName().getString(), requestId, success, payload);
    }

    /**
     * The response handler after the packet fields were read ({@code payload} is already bounded). Public so
     * self-tests can drive the production logic with a fake sender. An on-time reply passes today's player check
     * first; only then is a decision correlation entry removed, its outcome sent to the late-reply sink, and the
     * future completed. A reply with no pending entry reaches the sink only through its correlation entry and only
     * from the expected player; it never completes a future.
     */
    public static void handleClientProxyResponse(@Nullable UUID senderId, Supplier<String> senderName,
            String requestId, boolean success, byte[] payload) {
        PendingRequest pending = PENDING_REQUESTS.get(requestId);
        if (pending == null) {
            DecisionCorrelation correlation = DECISION_CORRELATIONS.get(requestId);
            if (correlation != null && correlation.expectedPlayerUuid().equals(senderId)) {
                if (DECISION_CORRELATIONS.remove(requestId, correlation)) {
                    reconcileDecision(correlation, success, payload);
                }
                return;
            }
            if (correlation != null) {
                LOGGER.warn("Server: Ignoring Player2 proxy response {} from unexpected player {}", requestId,
                        senderName.get());
                return;
            }
            LOGGER.warn("Server: Ignoring Player2 proxy response for unknown request {}", requestId);
            return;
        }
        if (!pending.playerId().equals(senderId)) {
            LOGGER.warn("Server: Ignoring Player2 proxy response {} from unexpected player {}", requestId,
                    senderName.get());
            return;
        }

        DecisionCorrelation correlation = DECISION_CORRELATIONS.get(requestId);
        if (correlation != null && correlation.expectedPlayerUuid().equals(senderId)
                && DECISION_CORRELATIONS.remove(requestId, correlation)) {
            reconcileDecision(correlation, success, payload);
        }
        Runnable barrier = proxyResponseTestBarrier;
        if (barrier != null) {
            barrier.run();
        }

        String responseText = new String(payload, StandardCharsets.UTF_8);
        if (!success) {
            pending.future().completeExceptionally(new RuntimeException(responseText));
            return;
        }
        if (pending.raw() != null) {
            // A decision: the original bytes, unparsed, at most one past the reply limit.
            pending.raw().complete(Arrays.copyOf(payload,
                    Math.min(payload.length, DecisionSendResult.Answered.MAX_RETAINED_BYTES)));
            return;
        }

        try {
            JsonObject response = JsonParser.parseString(responseText).getAsJsonObject();
            pending.json().complete(response);
        } catch (Exception e) {
            pending.json().completeExceptionally(e);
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
