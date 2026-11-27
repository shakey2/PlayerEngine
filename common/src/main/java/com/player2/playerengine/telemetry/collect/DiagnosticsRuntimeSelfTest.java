package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryClientApi;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.upload.Uploader;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.envelopeOf;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;

/**
 * ZAR-641 diagnostics findings on the real {@link TelemetryRuntime} with a real {@link DiagnosticsCollector} on a
 * private Log4j context and the loopback stub receiver:
 * <ul>
 *   <li>{@code diagnosticsLocalToSend} (T01): lines captured while Diagnostics was Local never enter a bundle after
 *       a switch to Send, neither at save-and-quit nor in the recovered bundle after a crash; they stay local, also
 *       when the local write at the split fails once (the segment is committed later);</li>
 *   <li>{@code otherPlayerNamesScrubbed} (T10): names of players who logged in to the integrated server before the
 *       join and during the session (recorded by the login and player-list hooks before the server handles them,
 *       ZAR-673 T2) are scrubbed through the production path;</li>
 *   <li>{@code fingerprintReleasedOnDrop} (T16): a handled error's fingerprint is pending while its bundle waits,
 *       released when the bundle is dropped unsent, and enters the 7-day ledger only on stored:true.</li>
 * </ul>
 */
public final class DiagnosticsRuntimeSelfTest {
    private static final String A = ACCOUNT_A.toString();
    private static final String WORKER = "com.player2.playerengine.tasks.Worker";

    private DiagnosticsRuntimeSelfTest() {
    }

    public static void run() {
        Path root = tempDir("diag-runtime");
        try (StubReceiver rx = new StubReceiver()) {
            diagnosticsLocalToSend(root.resolve("t01"), rx);
            diagnosticsLocalToSendRecovery(root.resolve("t01-crash"), rx);
            diagnosticsSplitLocalWriteFails(root.resolve("t01-fault"), rx);
            otherPlayerNamesScrubbed(root.resolve("t10"), rx);
            fingerprintReleasedOnDrop(root.resolve("t16"), rx);
        } finally {
            TelemetryFaults.clearForSelfTest();
            TelemetryRecorder.disarm();
            deleteTree(root);
        }
    }

    /** FakeEnv plus a real collector on a private context; the collector is kept so a "dead JVM" can be stopped. */
    private static final class Env implements TelemetryRuntime.Env {
        final FakeEnv base;
        final LoggerContext ctx;
        @Nullable DiagnosticsCollector collector;

        Env(FakeEnv base, LoggerContext ctx) {
            this.base = base;
            this.ctx = ctx;
        }

        public Path gameDir() { return base.gameDir(); }
        public @Nullable TelemetryRuntime.AccountInfo account() { return base.account(); }
        public Executor clientExecutor() { return base.clientExecutor(); }
        public Envelope.Versions versions() { return base.versions(); }
        public TelemetryAccountFiles accountFiles() { return base.accountFiles(); }
        public Clock clock() { return base.clock(); }
        public Uploader.Transport transport() { return base.transport(); }
        public Duration startPassDelay() { return base.startPassDelay(); }
        public boolean schedulePeriodic() { return base.schedulePeriodic(); }
        public boolean uiPresent() { return base.uiPresent(); }
        public String runTag() { return base.runTag(); }

        @Override
        public @Nullable DiagnosticsCollector diagnostics(Path gameDir, Path spoolRoot) {
            collector = DiagnosticsCollector.createForTest(gameDir, spoolRoot,
                    () -> new DiagnosticsCollector.AccountFacts(ACCOUNT_A, "TestPilot_9"), () -> ctx);
            return collector;
        }
    }

    /** A new game run (a new JVM): its own run tag, and an empty name ledger (ZAR-673). */
    private static Env env(Path dir, StubReceiver rx, TestClock clock, LoggerContext ctx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime.resetClientWorldForSelfTest();
        return new Env(new FakeEnv(game, ACCOUNT_A, store, clock), ctx);
    }

    private static TelemetryRuntime start(Env env) {
        TelemetryRuntime r = new TelemetryRuntime(env);
        r.start();
        r.awaitIdle();
        return r;
    }

    private static void set(TelemetryRuntime r, TelemetryCategory c, TelemetryMode m) {
        try {
            TelemetryClientApi.SaveResult s = r.setChoice(c, m, 1).get(30, TimeUnit.SECONDS);
            require(s == TelemetryClientApi.SaveResult.OK, "setChoice " + c + "=" + m + ": " + s);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A single-player join on the production path: the integrated server's login and player-list hooks see the host
     * first (ZAR-673 T2), then the client's join.
     */
    private static void join(TelemetryRuntime r) {
        hostLogin("TestPilot_9");
        r.onJoin("singleplayer", "en_us", null);
        r.awaitIdle();
    }

    /** What the two integrated-server mixins call when a player (here the host) logs in and is placed. */
    static void hostLogin(String name) {
        TelemetryRuntime.serverPlayerLogin(name);
        TelemetryRuntime.serverPlayerPlaced(name);
    }

    private static void quit(TelemetryRuntime r) {
        r.flushNow();
        r.onQuit("save_quit");
        r.awaitIdle();
    }

    // ---- T01 ----------------------------------------------------------------------------------------------------

    static void diagnosticsLocalToSend(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t01-localsend");
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Env env = env(dir, rx, clock, ctx);
        TelemetryRuntime r = start(env);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.LOCAL);
            join(r);
            Logger mod = ctx.getLogger(WORKER);
            mod.warn("slow local step alpha took longer than expected");
            r.flushNow();
            r.awaitIdle();
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND); // Local -> Send mid-session
            mod.warn("slow send step omega took longer than expected");
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1, "one session bundle: " + bundles.size());
            String extract = memberText(bundles.get(0).body(), "log_extract.txt");
            require(extract.contains("omega"), "the line captured while Send is sent: " + extract);
            require(!extract.contains("alpha"), "the line captured while Local is never sent: " + extract);
            String local = localText(r);
            require(local.contains("alpha") && !local.contains("omega"), "the Local line stays on this computer only");
            require(r.layout().state().openSession == null && r.layout().spoolSessions().isEmpty(), "committed and cleared");
        } finally {
            r.haltForSelfTest();
            ctx.stop();
        }
    }

    static void diagnosticsLocalToSendRecovery(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t01-crash");
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Env env = env(dir, rx, clock, ctx);
        TelemetryRuntime r = start(env);
        TelemetryRuntime r2 = null;
        try {
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.LOCAL);
            join(r);
            Logger mod = ctx.getLogger(WORKER);
            mod.warn("slow local step beta took longer than expected");
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            mod.warn("slow send step gamma took longer than expected");
            r.flushNow();
            r.awaitIdle();
            r.haltForSelfTest(); // the JVM dies: marker and spool stay
            if (env.collector != null) {
                env.collector.detach(); // its capture thread died with the JVM
            }
            clock.advance(Duration.ofMinutes(5));
            r2 = start(env(dir, rx, clock, ctx));
            r2.runStartPass();
            r2.awaitIdle();
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1 && "recovered".equals(envelopeOf(bundles.get(0).body()).get("kind").getAsString()),
                    "one recovered bundle");
            String extract = memberText(bundles.get(0).body(), "log_extract.txt").replace("\\u003c", "<")
                    .replace("\\u003e", ">");
            // the dead run's player names are gone: the recovered text is withheld (ZAR-656 R3, ZAR-673 T2), so the
            // Send segment shows as its one WARN header with only the length of its message
            require(extract.split("/WARN]", -1).length - 1 == 1 && extract.contains(NameGuard.WITHHELD_PREFIX)
                    && !extract.contains("beta") && !extract.contains("gamma"),
                    "recovery sends only the Send segment, without free text: " + extract);
            require(localText(r2).contains("beta"), "the Local segment was committed locally at the split");
            require(r2.layout().state().openSession == null && r2.layout().spoolSessions().isEmpty(), "recovered once");
        } finally {
            r.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
            ctx.stop();
        }
    }

    static void diagnosticsSplitLocalWriteFails(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t01-fault");
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Env env = env(dir, rx, clock, ctx);
        TelemetryRuntime r = start(env);
        try {
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.LOCAL);
            join(r);
            Logger mod = ctx.getLogger(WORKER);
            mod.warn("slow local step delta took longer than expected");
            Path local = r.layout().localDir();
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(local);
                }
            });
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND); // the split's local write fails
            TelemetryFaults.clearForSelfTest();
            require(r.layout().localFiles(A).isEmpty(), "nothing written while the disk refused");
            mod.warn("slow send step epsilon took longer than expected");
            quit(r);
            String extract = memberText(rx.requests("/v1/bundle").get(0).body(), "log_extract.txt");
            require(extract.contains("epsilon") && !extract.contains("delta"), "the kept Local segment is never sent");
            require(localText(r).contains("delta"), "the kept segment is committed locally at the session's end");
        } finally {
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
            ctx.stop();
        }
    }

    // ---- T10 ----------------------------------------------------------------------------------------------------

    static void otherPlayerNamesScrubbed(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t10");
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Env env = env(dir, rx, clock, ctx);
        TelemetryRuntime r = start(env);
        try {
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.LOCAL);
            hostLogin("EarlyGuest77"); // logged in to the integrated server before the session's capture starts
            join(r);
            hostLogin("LateGuest88"); // joined during the session: recorded before the server handled the login
            Logger mod = ctx.getLogger(WORKER);
            mod.warn("trade with EarlyGuest77 failed at the market");
            mod.warn("lategueST88 left the trade early");
            quit(r);
            String local = localText(r);
            require(local.contains("trade with <player> failed") && local.contains("<player> left the trade"),
                    "names scrubbed as whole words: " + local);
            require(!local.toLowerCase(java.util.Locale.ROOT).contains("earlyguest77")
                    && !local.toLowerCase(java.util.Locale.ROOT).contains("lateguest88"), "no other player's name kept");
        } finally {
            r.haltForSelfTest();
            ctx.stop();
        }
    }

    // ---- T16 ----------------------------------------------------------------------------------------------------

    static void fingerprintReleasedOnDrop(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t16");
        rx.down();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Env env = env(dir, rx, clock, ctx);
        TelemetryRuntime r = start(env);
        try {
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            Logger mod = ctx.getLogger(WORKER);
            join(r);
            logError(mod, r);
            quit(r);
            List<OutboxItem> waiting = r.layout().items();
            require(waiting.size() == 1 && !waiting.get(0).fingerprints().isEmpty(), "bundle 1 waits with its fingerprint");
            String fp = waiting.get(0).fingerprints().iterator().next();
            require(!r.layout().state().account(A).sentFingerprints.containsKey(fp), "not in the sent ledger before stored:true");
            clock.advance(Duration.ofMinutes(5));
            join(r);
            logError(mod, r);
            quit(r);
            OutboxItem second = r.layout().items().get(1);
            require(!second.fingerprints().contains(fp), "pending: the same error is not repeated while bundle 1 waits");
            // both bundles age out unsent (dropped): the suppression is released
            clock.advance(Duration.ofDays(31));
            r.runStartPass();
            r.awaitIdle();
            require(r.layout().items().isEmpty() && !r.layout().state().account(A).sentFingerprints.containsKey(fp),
                    "dropped unsent: nothing suppresses the error now");
            rx.up();
            rx.clear();
            join(r);
            logError(mod, r);
            quit(r);
            List<Req> sent = rx.requests("/v1/bundle");
            require(sent.size() == 1 && hasException(envelopeOf(sent.get(0).body()), fp),
                    "the same error is sent again after the drop");
            require(r.layout().state().account(A).sentFingerprints.containsKey(fp), "ledger advanced on stored:true");
        } finally {
            r.haltForSelfTest();
            ctx.stop();
        }
    }

    private static void logError(Logger mod) {
        mod.error("task failed", new IllegalStateException("boom"));
    }

    private static void logError(Logger mod, TelemetryRuntime r) {
        logError(mod);
    }

    private static boolean hasException(JsonObject env, String fp) {
        for (JsonElement e : env.getAsJsonArray("events")) {
            JsonObject o = e.getAsJsonObject();
            if ("$exception".equals(o.get("event").getAsString()) && o.toString().contains(fp)) {
                return true;
            }
        }
        return false;
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /** Text of one bundle member (decompressed), or "" when absent. */
    static String memberText(byte[] body, String name) {
        JsonObject env = envelopeOf(body);
        JsonArray members = env.getAsJsonArray("members");
        for (int i = 0; i < members.size(); i++) {
            if (name.equals(members.get(i).getAsJsonObject().get("name").getAsString())) {
                byte[] m = gzipMembers(body).get(1 + i);
                if (m.length > 1 && (m[0] & 0xff) == 0x1f && (m[1] & 0xff) == 0x8b) {
                    m = BundleWriter.inflate(m, 64 << 20);
                }
                return new String(m, StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    /** Every local artifact of the account, decompressed and joined. */
    static String localText(TelemetryRuntime r) {
        StringBuilder b = new StringBuilder();
        for (Path p : r.layout().localFiles(A)) {
            try {
                b.append(new String(BundleWriter.inflate(Files.readAllBytes(p), 64 << 20), StandardCharsets.UTF_8)).append('\n');
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
        return b.toString().replace("\\u003c", "<").replace("\\u003e", ">");
    }
}
