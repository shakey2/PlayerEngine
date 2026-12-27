package com.player2.playerengine.telemetry.upload;

import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Answer;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.TelemetryEndpointResolver;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;

/**
 * ZAR-641 T05 / ZAR-643 transport, T11 and T15 on the real production paths ({@link TelemetryHttp}, {@link Uploader},
 * {@link Outbox}), against loopback test servers only:
 * <ul>
 *   <li>{@code httpStalledBodyTimesOut}: headers, then a body that never finishes, ends at the one deadline;</li>
 *   <li>{@code httpCancelAfterHeaders}: cancellation after the headers ends the wait at once;</li>
 *   <li>{@code httpShutdownInterrupt}: an interrupted (shut-down) caller returns at once;</li>
 *   <li>{@code httpRules}: HTTPS or loopback only, no cookie handler, 4 KiB answer cap, redirects not followed;</li>
 *   <li>{@code deferredAttemptsExhaust}: mixed 503/502/429/timeout answers count as attempts until the 8-attempt drop;</li>
 *   <li>{@code lockedFullOutbox}: a full outbox whose victims cannot be removed refuses the new item, bounded.</li>
 * </ul>
 */
public final class TelemetryHttpSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";

    private TelemetryHttpSelfTest() {
    }

    public static void run() {
        httpStalledBodyTimesOut();
        httpCancelAfterHeaders();
        httpShutdownInterrupt();
        httpRules();
        deferredAttemptsExhaust();
        lockedFullOutbox();
    }

    // ---- T05 ----------------------------------------------------------------------------------------------------

    static void httpStalledBodyTimesOut() {
        try (RawServer s = new RawServer("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 200\r\n\r\n{\"stored\":", true)) {
            TelemetryHttp http = new TelemetryHttp(Duration.ofSeconds(2), Duration.ofMillis(1500));
            long t0 = System.nanoTime();
            TelemetryHttp.Response r = http.post(s.uri(), Map.of("Content-Type", "application/gzip"), new byte[64], () -> false);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(s.headersSent.get(), "the server answered with headers first");
            require(r.status() == -1 && r.timedOut() && !r.cancelled(), "a never-finishing body ends as a timeout: " + r);
            require(ms < 3500, "the deadline covers the body read: " + ms + " ms");
        }
    }

    static void httpCancelAfterHeaders() {
        try (RawServer s = new RawServer("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n{", true)) {
            TelemetryHttp http = new TelemetryHttp(Duration.ofSeconds(2), Duration.ofSeconds(20));
            AtomicBoolean cancel = new AtomicBoolean();
            Thread canceller = new Thread(() -> {
                long end = System.nanoTime() + 5_000_000_000L;
                while (!s.headersSent.get() && System.nanoTime() < end) {
                    sleep(10);
                }
                sleep(200);
                cancel.set(true);
            });
            canceller.setDaemon(true);
            canceller.start();
            long t0 = System.nanoTime();
            TelemetryHttp.Response r = http.post(s.uri(), Map.of(), new byte[16], cancel::get);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(r.cancelled(), "cancelled after the headers: " + r);
            require(ms < 3000, "cancellation does not wait for the body: " + ms + " ms");
        }
    }

    static void httpShutdownInterrupt() {
        try (RawServer s = new RawServer("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n{", true)) {
            TelemetryHttp http = new TelemetryHttp(Duration.ofSeconds(2), Duration.ofSeconds(20));
            AtomicReference<TelemetryHttp.Response> out = new AtomicReference<>();
            AtomicBoolean stillInterrupted = new AtomicBoolean();
            Thread worker = new Thread(() -> {
                out.set(http.post(s.uri(), Map.of(), new byte[16], () -> false));
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            });
            worker.setDaemon(true);
            long t0 = System.nanoTime();
            worker.start();
            long end = System.nanoTime() + 5_000_000_000L;
            while (!s.headersSent.get() && System.nanoTime() < end) {
                sleep(10);
            }
            worker.interrupt(); // the runtime's shutdownNow interrupts its thread
            try {
                worker.join(5000);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(!worker.isAlive() && out.get() != null && out.get().cancelled(), "shutdown ends the request: " + out.get());
            require(stillInterrupted.get() && ms < 4000, "interrupt kept, returned at once: " + ms + " ms");
        }
    }

    static void httpRules() {
        require(TelemetryHttp.allowedTarget(URI.create("https://receiver.example/v1/bundle")), "https allowed");
        require(TelemetryHttp.allowedTarget(URI.create("http://127.0.0.1:8787/v1/bundle")), "loopback http allowed");
        require(TelemetryHttp.allowedTarget(URI.create("http://[::1]:8787/v1/bundle")), "IPv6 loopback allowed");
        require(!TelemetryHttp.allowedTarget(URI.create("http://receiver.example/v1/bundle")), "plain http refused");
        require(!TelemetryHttp.allowedTarget(URI.create("http://10.0.0.1/v1/bundle")), "non-loopback http refused");
        require(!TelemetryHttp.allowedTarget(URI.create("ftp://127.0.0.1/x")), "other schemes refused");
        TelemetryHttp http = new TelemetryHttp(Duration.ofSeconds(2), Duration.ofSeconds(5));
        require(http.post(URI.create("http://receiver.example/v1/bundle"), Map.of(), new byte[1], () -> false).status() == -1,
                "a refused target sends nothing");
        StringBuilder big = new StringBuilder("{\"stored\":true,\"pad\":\"");
        while (big.length() < 10_000) {
            big.append('x');
        }
        big.append("\"}");
        try (StubReceiver rx = new StubReceiver()) {
            rx.answer(q -> new Answer(200, big.toString(), Map.of()));
            TelemetryHttp.Response r = http.post(URI.create(rx.base() + "/v1/bundle"), Map.of(), new byte[8], () -> false);
            require(r.status() == 200 && r.body().length() <= TelemetryHttp.MAX_ANSWER_BYTES, "answer capped at 4 KiB");
            rx.answer(q -> new Answer(302, "", Map.of("Location", rx.base() + "/elsewhere")));
            rx.clear();
            require(http.post(URI.create(rx.base() + "/v1/bundle"), Map.of(), new byte[8], () -> false).status() == 302
                    && rx.requests().size() == 1, "a redirect is never followed");
            rx.up();
            rx.clear();
            CookieHandler before = CookieHandler.getDefault();
            try {
                CookieHandler.setDefault(new CookieManager());
                TelemetryHttp.Response c = http.post(URI.create(rx.base() + "/v1/bundle"), Map.of(), new byte[8], () -> false);
                require(c.status() == -1 && rx.requests().isEmpty(), "nothing is sent while a JVM cookie handler exists");
            } finally {
                CookieHandler.setDefault(before);
            }
            require(http.post(URI.create(rx.base() + "/v1/bundle"), Map.of(), new byte[8], () -> false).status() == 200
                    && rx.requests().get(0).header("Cookie") == null, "sent again without the handler, no Cookie header");
        }
    }

    // ---- T15 ----------------------------------------------------------------------------------------------------

    static void deferredAttemptsExhaust() {
        Path root = tempDir("t15");
        try (StubReceiver rx = new StubReceiver()) {
            TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
            Uploader up = new Uploader(new TelemetryHttp(Duration.ofSeconds(2), Duration.ofMillis(800)), "1.4.0", clock);
            TelemetryEndpointResolver.Endpoint ep = TelemetryEndpointResolver.fromUrl(rx.base().toString(), true);
            Outbox o = new Outbox(root.resolve("telemetry"));
            o.add(item(clock.instant()), BundleWriter.gzip("x".getBytes()), clock.instant());
            String[] answers = {"503", "502", "429", "timeout", "503", "429", "502", "503"};
            AtomicInteger next = new AtomicInteger();
            rx.answer(q -> {
                String a = answers[Math.min(next.getAndIncrement(), answers.length - 1)];
                return switch (a) {
                    case "503" -> Answer.retryAfter(503, "capacity", 30);
                    case "429" -> Answer.retryAfter(429, "player_limit", 30);
                    case "timeout" -> {
                        sleep(1500);
                        yield Answer.stored();
                    }
                    default -> Answer.down();
                };
            });
            Uploader.Listener l = new Uploader.Listener() {
                public void rejected(String account, String code) { }
                public void notEligible(String account) { }
                public void modTooOld() { }
            };
            for (int i = 1; i <= answers.length; i++) {
                require(o.items().size() == 1, "kept before attempt " + i);
                OutboxItem it = o.items().get(0);
                require(it.attempts() == i - 1, "attempt count before request " + i + ": " + it.attempts());
                Instant before = clock.instant();
                up.sendBundle(ep, o, it, () -> false, l);
                if (answers[i - 1].equals("timeout")) {
                    sleep(1200); // the stub's single handler thread finishes the slow answer first
                }
                if (i < answers.length) {
                    OutboxItem after = o.items().get(0);
                    if (answers[i - 1].equals("503") || answers[i - 1].equals("429")) {
                        require(!after.nextAttemptAt().isBefore(before.plusSeconds(30)), "Retry-After stays the lower bound");
                    }
                    clock.set(after.nextAttemptAt().plusSeconds(1));
                }
            }
            require(o.items().isEmpty() && o.state().account(A).droppedUnsent == 1,
                    "dropped after 8 requests, 429/503 included, counted once");
            // deletion requests keep their exception: never refused for attempts
            rx.answer(q -> Answer.retryAfter(503, "capacity", 30));
            DeletionNote note = new DeletionNote(TelemetryIds.newUuid4(), DeletionNote.SCOPE_INSTANCE, A, List.of(),
                    clock.instant(), clock.instant(), false, 40, null, "503", null);
            require(up.sendDeletion(ep, note, () -> false).outcome() == Uploader.DeletionOutcome.DEFERRED,
                    "a deletion request past 8 attempts is still sent");
        } finally {
            deleteTree(root);
        }
    }

    // ---- T11 ----------------------------------------------------------------------------------------------------

    static void lockedFullOutbox() {
        Path root = tempDir("t11");
        try {
            Instant now = Instant.parse("2026-11-22T10:00:00.000Z");
            Outbox o = new Outbox(root.resolve("telemetry"));
            for (int i = 0; i < Outbox.MAX_FILES; i++) {
                require(o.add(item(now.plusMillis(i)), BundleWriter.gzip(("b" + i).getBytes()), now).stored(), "fill " + i);
            }
            Path outbox = o.outboxDir();
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failDelete(Path target) {
                    return target.startsWith(outbox); // every outbox file is locked
                }
            });
            long t0 = System.nanoTime();
            Outbox.AddResult r = o.add(item(now.plusSeconds(5)), BundleWriter.gzip("new".getBytes()), now);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(!r.stored() && r.dropped() == 0, "refused: nothing could be reclaimed: " + r);
            require(ms < 5000, "bounded: " + ms + " ms");
            require(o.items().size() == Outbox.MAX_FILES && o.state().account(A).droppedUnsent == 0,
                    "no item lost, nothing counted as dropped");
            TelemetryFaults.clearForSelfTest();
            Outbox.AddResult r2 = o.add(item(now.plusSeconds(6)), BundleWriter.gzip("new".getBytes()), now);
            require(r2.stored() && r2.dropped() == 1 && o.state().account(A).droppedUnsent == 1,
                    "with the lock gone: one real drop, counted once");
        } finally {
            TelemetryFaults.clearForSelfTest();
            deleteTree(root);
        }
    }

    static OutboxItem item(Instant createdAt) {
        return new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), A, TelemetryIds.newUuid4(), "session", 0,
                null, createdAt, null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A one-connection-at-a-time loopback HTTP server that sends a fixed answer prefix, then stalls. */
    static final class RawServer implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private final List<Socket> open = new ArrayList<>();
        final AtomicBoolean headersSent = new AtomicBoolean();
        private volatile boolean closed;

        RawServer(String answerPrefix, boolean stall) {
            try {
                server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            thread = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket s = server.accept();
                        synchronized (open) {
                            open.add(s);
                        }
                        readRequest(s.getInputStream());
                        OutputStream out = s.getOutputStream();
                        out.write(answerPrefix.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        headersSent.set(true);
                        while (stall && !closed && !s.isClosed()) {
                            sleep(20);
                        }
                    } catch (IOException e) {
                        if (closed) {
                            return;
                        }
                    }
                }
            }, "telemetry-selftest-raw-server");
            thread.setDaemon(true);
            thread.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getLocalPort() + "/v1/bundle");
        }

        private static void readRequest(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) >= 0) {
                head.write(b);
                byte[] h = head.toByteArray();
                int n = h.length;
                if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n' && h[n - 2] == '\r' && h[n - 1] == '\n') {
                    break;
                }
            }
            int length = 0;
            for (String line : head.toString(StandardCharsets.UTF_8).split("\r\n")) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(15).trim());
                }
            }
            for (int i = 0; i < length && in.read() >= 0; i++) {
                // the request body is consumed and ignored
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException ignored) {
                // test server
            }
            synchronized (open) {
                for (Socket s : open) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                        // test server
                    }
                }
            }
        }
    }
}
