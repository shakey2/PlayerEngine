package com.player2.playerengine.player2api.utils;

import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.JoulesCache;
import com.player2.playerengine.player2api.auth.AuthKey;
import com.player2.playerengine.player2api.auth.AuthenticationManager;
import com.player2.playerengine.player2api.auth.TokenStorage;
import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionSendResult;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class Player2HTTPUtils {
    private static final Logger LOGGER = LogManager.getLogger();

    private static final String WEB_API_URL = "https://api.player2.game";

    /** Default read ceiling for Player2 sends (same value as {@link HTTPUtils}'s package default). */
    public static final int DEFAULT_READ_TIMEOUT_MS = HTTPUtils.DEFAULT_READ_TIMEOUT_MS;

    /** The production transport: interactive auth, token storage, discovery and the real HTTP client. */
    private static final Player2Transport REAL_TRANSPORT = new Player2Transport() {
        @Override
        public String token(TokenSubject subject, String clientId) throws Exception {
            if (subject.player() == null) {
                throw new IllegalStateException("Player2 token lookup needs a player");
            }
            return AuthenticationManager.getInstance().authenticate(subject.player(), clientId).get();
        }

        @Override
        public void invalidateToken(TokenSubject subject, String clientId) {
            if (subject.player() != null) {
                AuthenticationManager.getInstance().invalidateToken(subject.player(), clientId);
            }
        }

        @Override
        public String storedToken(String username, String clientId) {
            return TokenStorage.getToken(username, clientId);
        }

        @Override
        public String baseUrl() {
            return LocalAPIDiscovery.getPreferredApiUrl(WEB_API_URL);
        }

        @Override
        public Map<String, JsonElement> send(String baseUrl, String endpoint, String method, JsonObject body,
                Map<String, String> headers, int readTimeoutMs) throws Exception {
            return HTTPUtils.sendRequest(baseUrl, endpoint, method, body, headers, readTimeoutMs);
        }

        @Override
        public byte[] sendBounded(String baseUrl, String endpoint, byte[] body, Map<String, String> headers,
                Player2SendBound bound) throws Exception {
            return HTTPUtils.sendBoundedPost(baseUrl, endpoint, body, headers, bound);
        }
    };

    /** System property that puts every Player2 send into refusal mode unless a test transport is installed. */
    public static final String SELFTEST_OFFLINE_PROPERTY = "playerengine.selftest.offline";
    /** Message of the {@link IllegalStateException} every refused transport operation throws. */
    public static final String SELFTEST_REFUSAL = "player2_network_refused_in_selftest";

    /** Self-test mode with no fake installed: every operation throws before any token, discovery or socket. */
    private static final Player2Transport REFUSING_TRANSPORT = new Player2Transport() {
        @Override
        public String token(TokenSubject subject, String clientId) {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }

        @Override
        public void invalidateToken(TokenSubject subject, String clientId) {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }

        @Override
        public String storedToken(String username, String clientId) {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }

        @Override
        public String baseUrl() {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }

        @Override
        public Map<String, JsonElement> send(String baseUrl, String endpoint, String method, JsonObject body,
                Map<String, String> headers, int readTimeoutMs) {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }

        @Override
        public byte[] sendBounded(String baseUrl, String endpoint, byte[] body, Map<String, String> headers,
                Player2SendBound bound) {
            throw new IllegalStateException(SELFTEST_REFUSAL);
        }
    };

    private static final Object TEST_TRANSPORT_LOCK = new Object();
    private static volatile Player2Transport installedTestTransport;

    /**
     * The transport every Player2 send goes through: the installed test transport if there is one; otherwise,
     * when {@code playerengine.selftest.offline} is true, a transport that refuses every operation
     * ({@link #SELFTEST_REFUSAL}); otherwise the real transport.
     */
    public static Player2Transport transport() {
        Player2Transport installed = installedTestTransport;
        if (installed != null) {
            return installed;
        }
        if (Boolean.getBoolean(SELFTEST_OFFLINE_PROPERTY)) {
            return REFUSING_TRANSPORT;
        }
        return REAL_TRANSPORT;
    }

    /** Restores the previously installed transport on {@link #close()}; never throws a checked exception. */
    public interface TestTransportInstall extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * TEST ONLY. Installs {@code fake} as {@link #transport()} until the returned handle is closed, which
     * restores the previous one. Never call from production code. Closing twice is a no-op.
     */
    public static TestTransportInstall installTestTransport(Player2Transport fake) {
        Objects.requireNonNull(fake, "fake");
        final Player2Transport previous;
        synchronized (TEST_TRANSPORT_LOCK) {
            previous = installedTestTransport;
            installedTestTransport = fake;
        }
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                synchronized (TEST_TRANSPORT_LOCK) {
                    installedTestTransport = previous;
                }
            }
        };
    }

    /** Routing headers belong only on this endpoint (with {@code POST}). */
    public static final String CHAT_COMPLETIONS_ENDPOINT = "/v1/chat/completions";

    /** True only for {@code POST /v1/chat/completions}, the one request that may carry routing headers. */
    public static boolean isRoutableChatRequest(@Nullable String method, @Nullable String endpoint) {
        return method != null && "POST".equalsIgnoreCase(method) && CHAT_COMPLETIONS_ENDPOINT.equals(endpoint);
    }

    /** Server-side guard: routing on any other request is a programming error. */
    private static void requireRoutingAllowed(String method, String endpoint, @Nullable ChatRequestRouting routing) {
        if (routing != null && !isRoutableChatRequest(method, endpoint)) {
            throw new IllegalArgumentException("Player2 routing is only allowed on POST "
                    + CHAT_COMPLETIONS_ENDPOINT);
        }
    }

    // Track players who have already attempted reauth for 402 errors (retry once only)
    private static final Set<AuthKey> energyRetryAttempted = ConcurrentHashMap.newKeySet();

    public static Map<String, JsonElement> sendRequest(Player player, String clientId, String endpoint,
            boolean postRequest, JsonObject requestBody) throws Exception {
        return sendRequest(player, clientId, endpoint, postRequest ? "POST" : "GET", requestBody);
    }

    public static Map<String, JsonElement> sendRequest(Player player, String clientId, String endpoint,
            String method, JsonObject requestBody) throws Exception {
        return sendRequest(player, clientId, endpoint, method, requestBody, HTTPUtils.DEFAULT_READ_TIMEOUT_MS);
    }

    /**
     * Like {@link #sendRequest(Player, String, String, String, JsonObject)} but with an explicit read
     * timeout. Use only for calls that require a non-default ceiling — specifically background
     * mod-intelligence ingestion (see {@link HTTPUtils#INGESTION_READ_TIMEOUT_MS}).
     * All other callers must use the no-timeout-param overload.
     */
    public static Map<String, JsonElement> sendRequest(Player player, String clientId, String endpoint,
            String method, JsonObject requestBody, int readTimeoutMs) throws Exception {
        return sendRequest(player, clientId, endpoint, method, requestBody, readTimeoutMs, null);
    }

    /**
     * Routing-aware online-payer send. Compatibility wrapper over {@link #sendAs} for callers that don't need
     * the attempt metadata.
     */
    public static Map<String, JsonElement> sendRequest(Player player, String clientId, String endpoint,
            String method, JsonObject requestBody, int readTimeoutMs, @Nullable ChatRequestRouting routing)
            throws Exception {
        return sendAs(TokenSubject.of(player), clientId, endpoint, method, requestBody, readTimeoutMs, routing)
                .response();
    }

    /**
     * The single subject-based send entry point: holds the only copy of the auth + 401/402 logic. Token, base
     * URL and sender come from {@link #transport()}.
     *
     * <p>A non-null {@code routing} is allowed only on {@code POST /v1/chat/completions}
     * ({@link IllegalArgumentException} otherwise, before any transport operation). A changed-token 402 resend
     * carries {@code routing.forAccountSwitch()} (the non-patron suggestion); {@link Player2SendResult#routingUsed()}
     * is the routing of the attempt that succeeded.
     */
    public static Player2SendResult sendAs(TokenSubject subject, String clientId, String endpoint, String method,
            @Nullable JsonObject requestBody, int readTimeoutMs, @Nullable ChatRequestRouting routing)
            throws Exception {
        requireRoutingAllowed(method, endpoint, routing);
        Player2Transport transport = transport();
        String token = transport.token(subject, clientId);
        Map<String, String> headers = buildHeaders(clientId, token, routing);

        try {
            return new Player2SendResult(
                    transport.send(transport.baseUrl(), endpoint, method, requestBody, headers, readTimeoutMs),
                    routing);
        } catch (HttpApiException e) {
            AuthKey authKey = new AuthKey(subject.playerUuid(), clientId);

            if (e.getStatusCode() == 401) {
                LOGGER.warn("Received 401 Unauthorized for {}. Invalidating token.", authKey);
                transport.invalidateToken(subject, clientId);
                throw new Exception("Token expired, re-authentication started.", e);
            }

            // Handle HTTP 402 "insufficient_credits" (out of energy) - reauth and check if account changed
            if (e.getStatusCode() == 402 && !energyRetryAttempted.contains(authKey)) {
                LOGGER.warn("Received 402 insufficient credits for {}. Attempting reauth.", authKey);
                energyRetryAttempted.add(authKey);
                String oldToken = token;
                transport.invalidateToken(subject, clientId);

                // Wait for reauth to complete
                String newToken = transport.token(subject, clientId);

                // If token changed (different account), retry the request once. The new account may not be a
                // patron, so a routed chat request carries its non-patron suggestion; null and feature-only
                // routings stay exactly as they were.
                if (!oldToken.equals(newToken)) {
                    LOGGER.info("Token changed after reauth for {}, retrying request.", authKey);
                    ChatRequestRouting resendRouting = routing == null ? null : routing.forAccountSwitch();
                    Map<String, String> newHeaders = buildHeaders(clientId, newToken, resendRouting);
                    return new Player2SendResult(transport.send(transport.baseUrl(), endpoint, method, requestBody,
                            newHeaders, readTimeoutMs), resendRouting);
                }

                // Same token = same account, Joules exhausted — show error and invalidate Joules cache
                LOGGER.warn("User {} is out of Joules (same account after reauth)", subject.playerName());
                JoulesCache.invalidate(authKey.playerUuid().toString());
                if (subject.player() instanceof ServerPlayer serverPlayer) {
                    serverPlayer.sendSystemMessage(Component.translatable("message.playerengine.budget.insufficient_joules").withStyle(ChatFormatting.RED));
                }
                throw new Exception(StopReason.USER_ACTION_REQUIRED.name() + ":insufficient_joules_402");
            }

            throw e;
        }
    }

    /**
     * One bounded, fenced decision send for {@code subject} (online payer on the server, or the local player on an
     * updated relay client). Never throws and never retries. Unlike {@link #sendAs}: no routing headers, and a 401
     * or 402 is returned as {@code Failed} without invalidating the token, re-authenticating, resending after an
     * account switch, touching the 402 retry set or sending a player line. Fence check 3 runs after the token
     * returns; the commit is the last step before the connection opens ({@link HTTPUtils#sendBoundedPost}).
     */
    public static DecisionSendResult sendAsBounded(TokenSubject subject, String clientId, String endpoint,
            byte[] body, Player2SendBound bound) {
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(bound, "bound");
        Player2Transport transport = transport();
        String token;
        try {
            token = transport.token(subject, clientId);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new DecisionSendResult.NotSent(notSentAfterLocalFailure(bound));
        }
        if (bound.fence().state() != Player2SendBound.SendFence.State.OPEN || bound.remainingMs() < 1) {
            return new DecisionSendResult.NotSent(HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_AUTH));
        }
        Map<String, String> headers = buildHeaders(clientId, token, null);
        try {
            byte[] response = transport.sendBounded(transport.baseUrl(), endpoint, body, headers, bound);
            // The original bytes, unparsed: the validator applies the strict byte checks before anything else.
            return new DecisionSendResult.Answered(200, response == null ? new byte[0] : response);
        } catch (HTTPUtils.BoundedSendNotSentException notSent) {
            return new DecisionSendResult.NotSent(notSent.reason());
        } catch (HttpApiException httpFailure) {
            return decisionResultForStatus(httpFailure.getFailureKind(), httpFailure.getStatusCode(),
                    httpFailure.getRetryAfterSeconds());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (bound.fence().state() != Player2SendBound.SendFence.State.COMMITTED) {
                return new DecisionSendResult.NotSent(notSentAfterLocalFailure(bound));
            }
            if (e instanceof java.net.SocketTimeoutException) {
                return new DecisionSendResult.Unknown(DecisionOutcome.DEADLINE);
            }
            if (e instanceof HTTPUtils.ResponseBodyLimitException) {
                return new DecisionSendResult.Unknown(DecisionOutcome.RESPONSE_TOO_LARGE);
            }
            if (e instanceof com.google.gson.JsonParseException) {
                return new DecisionSendResult.Unknown(DecisionOutcome.INVALID_REPLY);
            }
            return new DecisionSendResult.Unknown(DecisionOutcome.REQUEST_FAILED);
        }
    }

    /**
     * The decision result for a non-200 HTTP status that came back: a 5xx other than 503 is UNKNOWN (possibly
     * processed); every other status is {@code Failed} with its classification and {@code Retry-After}.
     */
    public static DecisionSendResult decisionResultForStatus(HttpApiException.FailureKind kind, int status,
            @Nullable Integer retryAfterSeconds) {
        if (status >= 500 && status <= 599 && status != 503) {
            return new DecisionSendResult.Unknown(DecisionOutcome.SERVER_ERROR);
        }
        return new DecisionSendResult.Failed(kind, status, retryAfterSeconds);
    }

    /** A local failure before the commit: the fence is aborted so nothing can start later. */
    private static DecisionOutcome notSentAfterLocalFailure(Player2SendBound bound) {
        if (bound.fence().state() == Player2SendBound.SendFence.State.ABORTED || bound.remainingMs() < 1) {
            return HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_AUTH);
        }
        bound.abort();
        return DecisionOutcome.INTERNAL_ERROR;
    }

    /**
     * A fresh header map per request: game key and {@code Authorization} first, then the routing headers
     * ({@code player2-resource}, and {@code player2-suggested-model} when the routing has a suggestion). Only
     * builds; the endpoint guard lives in the send entry points.
     */
    static Map<String, String> buildHeaders(String clientId, String token, @Nullable ChatRequestRouting routing) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("player2-game-key", clientId);
        headers.put("Authorization", "Bearer " + token);
        if (routing != null) {
            headers.putAll(routing.headers());
        }
        return headers;
    }

    /** Interactive token for {@code player}, through {@link #transport()} (refused in self-test mode). */
    public static String awaitToken(Player player, String clientId) throws Exception {
        return transport().token(TokenSubject.of(player), clientId);
    }

    /**
     * Server-side HTTP using only {@link TokenStorage} (no interactive auth). Used for owner-offline continuation.
     */
    public static Map<String, JsonElement> sendRequestWithStoredToken(String username, String clientId, String endpoint,
            String method, JsonObject requestBody) throws Exception {
        return sendRequestWithStoredToken(username, clientId, endpoint, method, requestBody, HTTPUtils.DEFAULT_READ_TIMEOUT_MS);
    }

    /**
     * Like {@link #sendRequestWithStoredToken(String, String, String, String, JsonObject)} but with an
     * explicit read timeout. Use only for background ingestion calls against slow local models
     * (see {@link HTTPUtils#INGESTION_READ_TIMEOUT_MS}). All other callers use the no-timeout overload.
     */
    public static Map<String, JsonElement> sendRequestWithStoredToken(String username, String clientId, String endpoint,
            String method, JsonObject requestBody, int readTimeoutMs) throws Exception {
        return sendRequestWithStoredToken(username, clientId, endpoint, method, requestBody, readTimeoutMs, null)
                .response();
    }

    /**
     * Routing-aware stored-token send (no resend). Token, base URL and sender come from {@link #transport()}.
     * A non-null {@code routing} is allowed only on {@code POST /v1/chat/completions}
     * ({@link IllegalArgumentException} otherwise, before any transport operation).
     */
    public static Player2SendResult sendRequestWithStoredToken(String username, String clientId, String endpoint,
            String method, @Nullable JsonObject requestBody, int readTimeoutMs, @Nullable ChatRequestRouting routing)
            throws Exception {
        requireRoutingAllowed(method, endpoint, routing);
        Player2Transport transport = transport();
        String token = transport.storedToken(username, clientId);
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("No stored Player2 token for user " + username);
        }
        Map<String, String> headers = buildHeaders(clientId, token, routing);
        return new Player2SendResult(
                transport.send(transport.baseUrl(), endpoint, method, requestBody, headers, readTimeoutMs), routing);
    }

}
