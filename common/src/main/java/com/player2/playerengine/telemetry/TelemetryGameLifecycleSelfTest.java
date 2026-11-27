package com.player2.playerengine.telemetry;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.collect.CrashReportLocator;
import com.player2.playerengine.telemetry.collect.DiagnosticsCollector;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.upload.Uploader;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.*;

/**
 * P4 lifecycle sender (plan 23.2 P4, ZAR-579 offline "Done when"): the real runtime, with Diagnostics on, sends its
 * save-and-quit session bundle, then dies mid-session; at the next start it finds the crash report and sends the
 * crash and recovered bundles. Real writer, outbox, uploader and HTTP to the loopback Worker only; synthetic identity.
 */
public final class TelemetryGameLifecycleSelfTest {
    private static final String CRASH_FIXTURE = "/telemetry-fixtures/crash-client-render.txt";

    private TelemetryGameLifecycleSelfTest() {}

    public static void main(String[] args) {
        // Runtime and collector threads must not keep a failed run alive: exit explicitly either way.
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static void run(String[] args) throws Exception {
        require(args.length == 2, "endpoint and timestamp required");
        // Do not accept an arbitrary URL even if test_marker would otherwise allow HTTPS.
        require("http://127.0.0.1:8787".equals(args[0]), "offline Worker endpoint only");
        // Every game time stays at or before the Worker's fixed clock.
        TestClock clock = new TestClock(Instant.parse(args[1]).minus(Duration.ofHours(2)));
        Path root = tempDir("p4-lifecycle");
        try {
            Path game = root.resolve("game");
            write(game.resolve("playerengine").resolve("telemetry_receiver.json"),
                    "{\"receiver_url\":\"" + args[0] + "\",\"test_marker\":true}");
            TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(root.resolve("appdata"));
            Env env = new Env(new FakeEnv(game, ACCOUNT_A, store, clock));

            // 1. Send on (two categories), one session, save-and-quit.
            TelemetryRuntime first = start(env);
            require(set(first, TelemetryCategory.AI_USAGE) && set(first, TelemetryCategory.DIAGNOSTICS), "Send on");
            String iid = first.consent().entry(ACCOUNT_A.toString()).iid;
            require(TelemetryIds.isUuid4(iid), "iid made at first Send");
            first.onJoin("singleplayer", "en_us", null);
            first.awaitIdle();
            for (int i = 0; i < 3; i++) {
                TelemetryRecorder.record(ACCOUNT_A, aiCall(i, i == 0 ? "http_5xx" : "ok"));
            }
            clock.advance(Duration.ofMinutes(10));
            first.flushNow();
            first.onQuit("save_quit");
            first.awaitIdle();
            require(first.layout().items().isEmpty() && first.layout().sentIndex().size() == 1,
                    "save-and-quit bundle stored by the Worker; outbox moved to sent");

            // 2. A second session dies with a crash report (the JVM stops: marker and spool stay).
            first.onJoin("singleplayer", "en_us", null);
            first.awaitIdle();
            TelemetryRecorder.record(ACCOUNT_A, aiCall(9, "ok"));
            clock.advance(Duration.ofMinutes(5));
            first.flushNow();
            first.awaitIdle();
            first.haltForSelfTest();
            Path crashDir = CrashReportLocator.crashDir(game);
            Files.createDirectories(crashDir);
            Path report = crashDir.resolve("crash-2026-11-22_11.30.00-client.txt");
            // the crash report carries the crashed run's own tag, as its system report detail (ZAR-673 T1)
            Files.writeString(report, fixture() + "\n\t" + TelemetryRunTag.line(env.base().runTag) + "\n",
                    StandardCharsets.UTF_8);
            Files.setLastModifiedTime(report, FileTime.from(clock.instant()));

            // 3. Next start (a new game run with its own tag): crash scan, recovered bundle, start pass sends both.
            clock.advance(Duration.ofMinutes(1));
            TelemetryRuntime next = start(new Env(new FakeEnv(game, ACCOUNT_A, store, clock)));
            int queued = next.layout().items().size();
            require(queued == 2, "crash and recovered bundles queued at the next start: " + queued);
            next.runStartPass();
            next.awaitIdle();
            require(next.layout().items().isEmpty() && next.layout().sentIndex().size() == 3,
                    "crash and recovered bundles stored by the Worker");
            next.haltForSelfTest();

            JsonObject result = new JsonObject();
            result.addProperty("iid", iid);
            result.addProperty("sent", next.layout().sentIndex().size());
            System.out.println("P4L_RESULT " + result);
        } finally {
            TelemetryRecorder.disarm();
            deleteTree(root);
        }
    }

    private static TelemetryRuntime start(Env env) {
        TelemetryRuntime r = new TelemetryRuntime(env);
        r.start();
        r.awaitIdle();
        return r;
    }

    private static boolean set(TelemetryRuntime r, TelemetryCategory c) {
        try {
            return r.setChoice(c, TelemetryMode.SEND, 1).get(30, TimeUnit.SECONDS) == TelemetryClientApi.SaveResult.OK;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String fixture() throws IOException {
        try (InputStream in = TelemetryGameLifecycleSelfTest.class.getResourceAsStream(CRASH_FIXTURE)) {
            require(in != null, "crash fixture on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The self-test environment with a real log/crash collector (the fake one has none). */
    private record Env(FakeEnv base) implements TelemetryRuntime.Env {
        public Path gameDir() { return base.gameDir(); }
        public @Nullable TelemetryRuntime.AccountInfo account() { return base.account(); }
        public Executor clientExecutor() { return base.clientExecutor(); }
        public com.player2.playerengine.telemetry.bundle.Envelope.Versions versions() { return base.versions(); }
        public TelemetryAccountFiles accountFiles() { return base.accountFiles(); }
        public Clock clock() { return base.clock(); }
        public Uploader.Transport transport() { return base.transport(); }
        public Duration startPassDelay() { return base.startPassDelay(); }
        public boolean schedulePeriodic() { return base.schedulePeriodic(); }
        public boolean uiPresent() { return base.uiPresent(); }
        public String runTag() { return base.runTag(); }

        @Override
        public @Nullable DiagnosticsCollector diagnostics(Path gameDir, Path spoolRoot) {
            return DiagnosticsCollector.create(gameDir, spoolRoot,
                    () -> new DiagnosticsCollector.AccountFacts(ACCOUNT_A, "TestPilot_9"));
        }
    }
}
