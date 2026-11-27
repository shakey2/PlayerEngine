package com.player2.playerengine.telemetry.upload;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The one telemetry HTTP path (plan 8.3; owner requirement "one sending path"): {@link HttpURLConnection}, the same
 * {@code java.net} client the mod's other HTTP code uses (ZAR-643: {@code java.net.http} is not proven on a
 * Forge/NeoForge launch). HTTPS only (plain http only for loopback test receivers; also enforced by
 * {@code TelemetryEndpointResolver}), connect timeout 5 s, no redirects, no proxy, no cookies (a request is refused
 * while any JVM-wide cookie handler is installed), no caches, no authentication prompts, no Player2 headers, answer
 * body read to at most 4 KiB. Tests and live use run this same code; only the address differs.
 *
 * <p>One deadline and one cancellation owner cover the whole exchange, response body included (ZAR-641 T05): the
 * exchange runs on a short-lived daemon thread while the caller waits; on the deadline, on {@code cancel} or on an
 * interrupt the caller returns at once and the connection is closed, which ends any blocked read. A stalled receiver
 * can therefore never hold the telemetry thread past {@link #REQUEST_TIMEOUT}. No Minecraft classes.
 */
public final class TelemetryHttp implements Uploader.Transport {
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** Whole-request deadline: connect, send, answer headers and answer body. */
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    public static final int MAX_ANSWER_BYTES = 4096;
    private static final long CANCEL_POLL_MS = 50L;
    private static final int WRITE_CHUNK = 8192;

    /**
     * One answer. {@code status} is -1 when no HTTP answer arrived (timeout, IO error, cancelled); {@code body} is at
     * most 4 KiB; {@code retryAfterSeconds} is the parsed {@code Retry-After} header, if any.
     */
    public record Response(int status, String body, @Nullable Long retryAfterSeconds, boolean timedOut,
                           boolean cancelled) {
        public static Response failed(boolean timedOut) {
            return new Response(-1, "", null, timedOut, false);
        }

        public static Response cancelledResponse() {
            return new Response(-1, "", null, false, true);
        }
    }

    private final Duration connectTimeout;
    private final Duration requestTimeout;

    public TelemetryHttp() {
        this(CONNECT_TIMEOUT, REQUEST_TIMEOUT);
    }

    /** Self-tests use shorter deadlines on the same code path. */
    TelemetryHttp(Duration connectTimeout, Duration requestTimeout) {
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
    }

    @Override
    public Response post(URI uri, Map<String, String> headers, byte[] body, BooleanSupplier cancel) {
        if (cancel.getAsBoolean()) {
            return Response.cancelledResponse();
        }
        if (!allowedTarget(uri) || CookieHandler.getDefault() != null) {
            return Response.failed(false);
        }
        long deadline = System.nanoTime() + requestTimeout.toNanos();
        Exchange ex = new Exchange(uri, headers, body, deadline);
        Thread t = new Thread(ex, "playerengine-telemetry-http");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        try {
            t.start();
        } catch (RuntimeException | OutOfMemoryError e) {
            return Response.failed(false);
        }
        try {
            while (true) {
                if (cancel.getAsBoolean()) {
                    ex.abort();
                    return Response.cancelledResponse();
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    ex.abort();
                    return Response.failed(true);
                }
                if (ex.done.await(Math.min(TimeUnit.NANOSECONDS.toMillis(left) + 1, CANCEL_POLL_MS),
                        TimeUnit.MILLISECONDS)) {
                    Response r = ex.result;
                    return r == null ? Response.failed(false) : r;
                }
            }
        } catch (InterruptedException e) {
            ex.abort();
            Thread.currentThread().interrupt();
            return Response.cancelledResponse();
        }
    }

    /** HTTPS, or plain http to a loopback address (local test receivers only). */
    static boolean allowedTarget(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("https".equals(scheme)) {
            return uri.getHost() != null;
        }
        if (!"http".equals(scheme) || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost();
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        try {
            // a literal address only: no name lookup for anything but the two forms above
            return (host.matches("[0-9.]+") || host.startsWith("[")) && InetAddress.getByName(host).isLoopbackAddress();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** One request on its own daemon thread; {@link #abort} closes the connection to end blocked reads. */
    private final class Exchange implements Runnable {
        private final URI uri;
        private final Map<String, String> headers;
        private final byte[] body;
        private final long deadline;
        final CountDownLatch done = new CountDownLatch(1);
        volatile @Nullable Response result;
        private volatile boolean aborted;
        private volatile @Nullable HttpURLConnection connection;

        Exchange(URI uri, Map<String, String> headers, byte[] body, long deadline) {
            this.uri = uri;
            this.headers = headers;
            this.body = body;
            this.deadline = deadline;
        }

        void abort() {
            aborted = true;
            HttpURLConnection c = connection;
            if (c != null) {
                // closing may wait for a lock the exchange holds; never on the caller's thread
                Thread closer = new Thread(c::disconnect, "playerengine-telemetry-http-close");
                closer.setDaemon(true);
                try {
                    closer.start();
                } catch (RuntimeException | OutOfMemoryError ignored) {
                    // the read timeout still ends the exchange
                }
            }
        }

        private int remainingMs() {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0 || aborted) {
                throw new AbortedException();
            }
            return (int) Math.max(1, Math.min(Integer.MAX_VALUE, left));
        }

        @Override
        public void run() {
            HttpURLConnection c = null;
            try {
                URL url = uri.toURL();
                c = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
                connection = c;
                if (aborted) {
                    return;
                }
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setAllowUserInteraction(false);
                c.setAuthenticator(NoAuthentication.INSTANCE);
                c.setConnectTimeout((int) Math.min(connectTimeout.toMillis(), remainingMs()));
                c.setReadTimeout(remainingMs());
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    c.setRequestProperty(h.getKey(), h.getValue());
                }
                try (OutputStream out = c.getOutputStream()) {
                    for (int off = 0; off < body.length; off += WRITE_CHUNK) {
                        remainingMs();
                        out.write(body, off, Math.min(WRITE_CHUNK, body.length - off));
                    }
                }
                c.setReadTimeout(remainingMs());
                int status = c.getResponseCode();
                Long retryAfter = parseRetryAfter(c.getHeaderField("Retry-After"));
                InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                String answer = readCapped(c, in);
                result = new Response(status, answer, retryAfter, false, false);
            } catch (AbortedException e) {
                result = Response.failed(true);
            } catch (SocketTimeoutException e) {
                result = Response.failed(true);
            } catch (IOException | RuntimeException e) {
                result = Response.failed(false);
            } finally {
                if (c != null) {
                    c.disconnect();
                }
                done.countDown();
            }
        }

        /** At most 4 KiB; each read is bounded by the time left, and the loop stops once the caller gave up. */
        private String readCapped(HttpURLConnection c, @Nullable InputStream in) throws IOException {
            if (in == null) {
                return "";
            }
            byte[] buf = new byte[MAX_ANSWER_BYTES];
            int total = 0;
            try (in) {
                int n;
                while (total < buf.length) {
                    c.setReadTimeout(remainingMs());
                    n = in.read(buf, total, buf.length - total);
                    if (n < 0) {
                        break;
                    }
                    total += n;
                }
            }
            return new String(buf, 0, total, StandardCharsets.UTF_8);
        }
    }

    /** The deadline passed or the caller gave up. */
    private static final class AbortedException extends RuntimeException {
        AbortedException() {
            super(null, null, false, false);
        }
    }

    /** Answers no authentication request (the receiver never asks; nothing is ever prompted). */
    private static final class NoAuthentication extends Authenticator {
        static final NoAuthentication INSTANCE = new NoAuthentication();
    }

    static @Nullable Long parseRetryAfter(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (!v.matches("[0-9]{1,9}")) {
            return null;
        }
        return Long.parseLong(v);
    }
}
