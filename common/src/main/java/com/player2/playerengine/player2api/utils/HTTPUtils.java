package com.player2.playerengine.player2api.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionSendResult;

import org.jetbrains.annotations.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;

public class HTTPUtils {

    /** Default timeouts so shutdown and network stalls cannot block workers indefinitely (ms). */
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 30_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 120_000;

    /** Hard byte ceiling for any JSON response read by the shared Player2 transport. */
    public static final int MAX_RESPONSE_BODY_BYTES = 1_048_576;
    /** Hard UTF-16 character ceiling after UTF-8 decoding; keeps parser allocations bounded too. */
    public static final int MAX_RESPONSE_BODY_CHARS = 256 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 8 * 1024;
    private static final int MAX_ERROR_BODY_CHARS = 4 * 1024;

    /**
     * Extended read timeout for background mod-intelligence ingestion/enrichment calls.
     * Local LLMs (via the Player2 desktop app) can be significantly slower than cloud models;
     * enrichment runs on a background thread with no player-facing watchdog, so a longer ceiling
     * is safe. This is a production constant — NOT tied to any debug flag.
     * To revert: change callers in Player2HTTPUtils and ModIntelligenceEnrichmentClient back to
     * the no-timeout overloads, then remove this constant.
     */
    public static final int INGESTION_READ_TIMEOUT_MS = 600_000; // 10 minutes


    public static Map<String, JsonElement> sendRequest(String baseUrl, String endpoint, boolean postRequest, JsonObject requestBody,
                                                       @Nullable Map<String, String> extraHeaders)
            throws Exception {
        return sendRequest(baseUrl, endpoint, postRequest ? "POST" : "GET", requestBody, extraHeaders);
    }

    public static Map<String, JsonElement> sendRequest(String baseUrl, String endpoint, String method, JsonObject requestBody,
                                                       @Nullable Map<String, String> extraHeaders)
            throws Exception {
        return sendRequest(baseUrl, endpoint, method, requestBody, extraHeaders, DEFAULT_READ_TIMEOUT_MS);
    }

    /**
     * Like {@link #sendRequest(String, String, String, JsonObject, Map)} but with an explicit read
     * timeout. Use only for calls that require a non-default ceiling (e.g., background ingestion
     * against a slow local model — see {@link #INGESTION_READ_TIMEOUT_MS}).
     * All other callers must use the no-timeout-param overload.
     */
    public static Map<String, JsonElement> sendRequest(String baseUrl, String endpoint, String method, JsonObject requestBody,
                                                       @Nullable Map<String, String> extraHeaders,
                                                       int readTimeoutMs)
            throws Exception {
        URL url = new URI(baseUrl + endpoint).toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(readTimeoutMs);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("Accept", "application/json; charset=utf-8");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }

        if ((method.equals("POST") || method.equals("PUT")) && requestBody != null) {
            connection.setDoOutput(true);

            try (OutputStream os = connection.getOutputStream()) {
                byte[] input = requestBody.toString().getBytes(StandardCharsets.UTF_8);
                os.write(input, 0, input.length);
            } catch (Throwable v) {
            }
        }

        JsonObject jsonResponse = getJsonObject(connection);
        Map<String, JsonElement> responseMap = new HashMap<>();

        for (Entry<String, JsonElement> entry : jsonResponse.entrySet()) {
            responseMap.put(entry.getKey(), entry.getValue());
        }

        return responseMap;
    }

    /** Opens the (not yet connected) connection of a bounded send; replaced only by self-tests. */
    public interface BoundedConnectionOpener {
        HttpURLConnection open(URL url) throws IOException;
    }

    /** Restores the previous opener on {@link #close()}; closing twice is a no-op. */
    public interface BoundedOpenerInstall extends AutoCloseable {
        @Override
        void close();
    }

    private static final Object BOUNDED_OPENER_LOCK = new Object();
    private static volatile BoundedConnectionOpener installedBoundedOpener;

    /**
     * TEST ONLY. Installs a recording connection opener for {@link #sendBoundedPost} until the handle is closed.
     * Holds no data; never call from production code.
     */
    public static BoundedOpenerInstall installBoundedConnectionOpenerForTest(BoundedConnectionOpener opener) {
        java.util.Objects.requireNonNull(opener, "opener");
        final BoundedConnectionOpener previous;
        synchronized (BOUNDED_OPENER_LOCK) {
            previous = installedBoundedOpener;
            installedBoundedOpener = opener;
        }
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                synchronized (BOUNDED_OPENER_LOCK) {
                    installedBoundedOpener = previous;
                }
            }
        };
    }

    /**
     * The fence refused the send: nothing was written and no connection was opened. {@link #reason()} is
     * {@code cancelled}, {@code expired_queued}, {@code expired_auth} or {@code internal_error}.
     */
    public static final class BoundedSendNotSentException extends Exception {
        private final DecisionOutcome reason;

        public BoundedSendNotSentException(DecisionOutcome reason) {
            super("Player2 bounded send not sent: " + reason.code());
            this.reason = reason;
        }

        public DecisionOutcome reason() {
            return reason;
        }
    }

    /**
     * Why a fence that will not commit refuses: an aborted fence with time left was cancelled; otherwise the
     * deadline passed during {@code expiredReason}'s stage. Aborts an expired fence.
     */
    public static DecisionOutcome notSentReason(Player2SendBound bound, DecisionOutcome expiredReason) {
        if (bound.fence().state() == Player2SendBound.SendFence.State.ABORTED) {
            return bound.remainingMs() >= 1 ? DecisionOutcome.CANCELLED : expiredReason;
        }
        bound.abort();
        return expiredReason;
    }

    /**
     * Decision-only hardened POST (used only through {@link Player2Transport#sendBounded}). Pre-serialized body
     * bytes, fixed-length streaming, no redirects, no caches, {@code Connection: close}, connect and read
     * timeouts equal to the remaining milliseconds at commit. {@link Player2SendBound#tryCommit()} is the last
     * call before {@link HttpURLConnection#getOutputStream()} (which opens the connection); if it fails, nothing
     * is sent and {@link BoundedSendNotSentException} is thrown. After the commit every failure is a possibly-sent
     * attempt and is never retried here. The existing {@link #sendRequest} overloads are unchanged.
     *
     * @return the original 200 response bytes, unparsed and untrimmed: at most 65,537 are read, so a reply past the
     *         65,536-byte limit comes back one byte over it and {@code DecisionReplyValidator} rejects it unparsed
     * @throws HttpApiException for any status other than 200 (with {@code Retry-After} parsed), classified by
     *         {@link HttpApiException#classifyBoundedSend}
     */
    public static byte[] sendBoundedPost(String baseUrl, String endpoint, byte[] body,
            Map<String, String> headers, Player2SendBound bound) throws Exception {
        java.util.Objects.requireNonNull(body, "body");
        java.util.Objects.requireNonNull(bound, "bound");
        BoundedConnectionOpener opener = installedBoundedOpener;
        if (opener == null && Boolean.getBoolean(Player2HTTPUtils.SELFTEST_OFFLINE_PROPERTY)) {
            throw new IllegalStateException(Player2HTTPUtils.SELFTEST_REFUSAL);
        }
        if (bound.fence().state() != Player2SendBound.SendFence.State.OPEN || bound.remainingMs() < 1) {
            throw new BoundedSendNotSentException(notSentReason(bound, DecisionOutcome.EXPIRED_AUTH));
        }
        HttpURLConnection connection;
        try {
            URL url = new URI(baseUrl + endpoint).toURL();
            connection = opener != null ? opener.open(url) : (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setFixedLengthStreamingMode(body.length);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json; charset=utf-8");
            connection.setRequestProperty("Connection", "close");
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    connection.setRequestProperty(entry.getKey(), entry.getValue());
                }
            }
        } catch (Exception setupFailure) {
            // Nothing was opened or written: the fence never committed.
            bound.abort();
            throw new BoundedSendNotSentException(DecisionOutcome.INTERNAL_ERROR);
        }

        int remainingMs = bound.remainingMs();
        if (remainingMs < 1) {
            throw new BoundedSendNotSentException(notSentReason(bound, DecisionOutcome.EXPIRED_AUTH));
        }
        connection.setConnectTimeout(remainingMs);
        connection.setReadTimeout(remainingMs);
        if (!bound.tryCommit()) {
            throw new BoundedSendNotSentException(notSentReason(bound, DecisionOutcome.EXPIRED_AUTH));
        }
        try {
            try (OutputStream os = connection.getOutputStream()) {
                os.write(body, 0, body.length);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                Integer retryAfter = parseRetryAfterSeconds(connection.getHeaderField("Retry-After"));
                String errorBody = status >= 400 ? readBoundedErrorBody(connection) : null;
                throw HttpApiException.forBoundedSend(status, errorBody, retryAfter);
            }
            return readCappedBody(connection.getInputStream(), DecisionSendResult.Answered.MAX_RETAINED_BYTES);
        } finally {
            connection.disconnect();
        }
    }

    /** Reads at most {@code maxBytes} bytes, whatever length the server advertises; the rest is never read. */
    static byte[] readCappedBody(@Nullable InputStream input, int maxBytes) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        try (InputStream body = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(
                maxBytes, 8192))) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while (total < maxBytes
                    && (read = body.read(buffer, 0, Math.min(buffer.length, maxBytes - total))) != -1) {
                bytes.write(buffer, 0, read);
                total += read;
            }
            return bytes.toByteArray();
        }
    }

    /** {@code Retry-After} delta-seconds (0..86400); an HTTP-date or anything else is ignored (null). */
    public static @Nullable Integer parseRetryAfterSeconds(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 6) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        int seconds = Integer.parseInt(trimmed);
        return seconds <= 86_400 ? seconds : null;
    }

    private static JsonObject getJsonObject(HttpURLConnection connection) throws IOException {
        int responseCode = connection.getResponseCode();

        if (responseCode >= 400) {
            HttpApiException failure = HttpApiException.fromResponse(responseCode, readBoundedErrorBody(connection));
            connection.disconnect();
            throw failure;
        }

        if (responseCode != 200) {
            connection.disconnect();
            throw HttpApiException.fromResponse(responseCode, null);
        }

        String response = readBoundedResponseBody(connection);

        // Some endpoints (e.g. /v1/stt/start) return an empty body on HTTP 200 by contract; a few may
        // return a non-object JSON value. Treat either as "no fields" instead of throwing
        // IllegalStateException ("Not a JSON Object: null"), which previously turned a successful
        // empty-body response into a spurious failure. Genuine errors still surface via the 4xx/5xx
        // branches above (with their JSON error body).
        String body = response.trim();
        if (body.isEmpty()) {
            return new JsonObject();
        }
        JsonElement parsed = JsonParser.parseString(body);
        return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();

    }

    private static String readBoundedResponseBody(HttpURLConnection connection) throws IOException {
        return readBoundedBody(connection.getInputStream(), connection.getContentLengthLong(),
                MAX_RESPONSE_BODY_BYTES, MAX_RESPONSE_BODY_CHARS);
    }

    /** Reads a successful response without ever allocating beyond the shared byte/character ceilings. */
    static String readBoundedBody(InputStream input, long advertisedLength) throws IOException {
        return readBoundedBody(input, advertisedLength, MAX_RESPONSE_BODY_BYTES, MAX_RESPONSE_BODY_CHARS);
    }

    private static String readBoundedErrorBody(HttpURLConnection connection) {
        InputStream input = connection.getErrorStream();
        if (input == null) {
            return null;
        }
        try {
            return readBoundedBody(input, connection.getContentLengthLong(),
                    MAX_ERROR_BODY_BYTES, MAX_ERROR_BODY_CHARS);
        } catch (IOException ignored) {
            // Error bodies are diagnostic input only. A read/size failure must not replace the
            // deterministic status classification or leak an external exception string.
            return null;
        }
    }

    private static String readBoundedBody(
            InputStream input,
            long advertisedLength,
            int maxBytes,
            int maxChars) throws IOException {
        if (advertisedLength > maxBytes) {
            throw new ResponseBodyLimitException();
        }
        if (input == null) {
            return "";
        }

        try (InputStream body = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(
                maxBytes, 8192))) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = body.read(buffer)) != -1) {
                if (read > maxBytes - total) {
                    throw new ResponseBodyLimitException();
                }
                bytes.write(buffer, 0, read);
                total += read;
            }
            String response = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            if (response.length() > maxChars) {
                throw new ResponseBodyLimitException();
            }
            return response;
        }
    }

    /** Safe, body-free signal used by the conversation error path when a response is oversized. */
    public static final class ResponseBodyLimitException extends IOException {
        private ResponseBodyLimitException() {
            super("Player2 API response exceeded the safe size limit.");
        }
    }
}
