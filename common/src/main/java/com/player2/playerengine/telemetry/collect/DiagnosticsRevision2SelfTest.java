package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryClientApi;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.upload.Uploader;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.zip.GZIPOutputStream;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.envelopeOf;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;

/**
 * ZAR-656 findings R1 and R3 and ZAR-673 findings T1 and T2 on the production {@link TelemetryRuntime} with a real
 * {@link DiagnosticsCollector} on a private Log4j context, the loopback stub receiver and real files (each restart is a
 * new runtime on the same folders, and a new game run: its own run tag and an empty name ledger):
 * <ul>
 *   <li>R1 pre-attach: the run's log prefix is read only under the Diagnostics grant the run started with (Off at
 *       start then Send, Send-Off-Send never read it; an unchanged Send does), and on a remote server it is withheld;</li>
 *   <li>R1 crash path: crash data carries the crashed run's own Diagnostics authority (a crash under Off is neither
 *       kept nor sent later, and nothing is kept on this computer only); the log member (the {@code prev_log_unavailable} marker) only when that run's grant never changed; no
 *       grant evidence, no crash data;</li>
 *   <li>T1: a crash report is a run's only when its whole file carries exactly that run's recorded tag: the reviewer's
 *       case (A Send crashes; B without the tab, no roll, both boundary writes failing, crashes; C), the other
 *       roll/write variants, an untagged, a foreign, a conflicting, a repeated tag, a run whose own record could not be
 *       written, and the positive control; no earlier run's log archive is read in any of them;</li>
 *   <li>R4-T1 (ZAR-676): no earlier run's log is ever read. An untagged run B appended to A's log, then crashed before
 *       PlayerEngine started: nothing of B is kept or sent and no log file is read at the crash scan; a conflicting tag
 *       in the middle of an oversized report the reducer skips; ownership scans that cannot finish (over 16 MiB, a read
 *       error, the time limit); the pre-attach read of a log that earlier runs wrote (no roll) starts at this run's own
 *       tag line, and without that line reads nothing;</li>
 *   <li>T2: an ordered name boundary, never a timer: the reviewer's case (player-info updates omitting the guest for
 *       longer than the old settling time, then a WARN naming the guest, then the quit) on a remote server and on this
 *       client's integrated server, the final drain, recovery after the JVM died, overflow, unproven hooks and a name
 *       too short to scrub.</li>
 * </ul>
 */
public final class DiagnosticsRevision2SelfTest {
    private static final String A = ACCOUNT_A.toString();
    private static final String WORKER = "com.player2.playerengine.tasks.Worker";

    private DiagnosticsRevision2SelfTest() {
    }

    /** Parts run by {@code TelemetryRevision2SelfTest} (one failure line each). */
    public static void preAttachKeepsStartAuthority(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("r1-preattach");
        TestClock clock = clock();
        rx.up();
        TelemetryRuntime r = null;
        try {
            // an earlier run saved Diagnostics Off (AI usage Send)
            r = start(env(dir, rx, clock, ctx));
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            r.haltForSelfTest();
            // this run starts under Off: its startup WARN is written then; Send is chosen in the menu
            Env e1 = env(dir, rx, clock, ctx);
            writeCurrentLog(dir, e1, "STARTUP_LOCAL_MARKER");
            r = start(e1);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            rx.clear();
            joinHost(r, "singleplayer");
            settle(e1);
            ctx.getLogger(WORKER).warn("live send line omega one");
            settle(e1);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            String sent = extractOfOnlyBundle(rx);
            require(sent.contains("omega one"), "the line captured under Send is sent: " + sent);
            require(!sent.contains("STARTUP_LOCAL_MARKER"),
                    "log bytes of an Off period never reach Send through the pre-attach read");
            require(!DiagnosticsRuntimeSelfTest.localText(r).contains("STARTUP_LOCAL_MARKER"),
                    "the prefix is not read at all under a changed grant");
            r.haltForSelfTest();
            // restart: Send was saved before this run and is unchanged: this run's own prefix is read (positive control),
            // at once: nothing waits for a name update (T2)
            Env e2 = env(dir, rx, clock, ctx);
            writeCurrentLog(dir, e2, "STARTUP_SEND_MARKER");
            r = start(e2);
            rx.clear();
            joinHost(r, "singleplayer");
            settle(e2);
            require(spoolText(r.layout().spoolDir()).contains("STARTUP_SEND_MARKER"),
                    "T2: the covered prefix is on disk after the first drain, with its text");
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            require(extractOfOnlyBundle(rx).contains("STARTUP_SEND_MARKER"),
                    "an unchanged Send grant reads its run's log prefix (the path the fix gates is exercised)");
            r.haltForSelfTest();
            // a run that starts under Send, goes Off and Send again before the first world never reads the Off period
            Env e3 = env(dir, rx, clock, ctx);
            writeCurrentLog(dir, e3, "STARTUP_OFF_MARKER");
            r = start(e3);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.OFF);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            rx.clear();
            joinHost(r, "singleplayer");
            settle(e3);
            ctx.getLogger(WORKER).warn("live send line omega three");
            settle(e3);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            String third = extractOfOnlyBundle(rx);
            require(third.contains("omega three") && !third.contains("STARTUP_OFF_MARKER"),
                    "Send-Off-Send before the first world: the prefix is not read: " + third);
            r.haltForSelfTest();
            // T2: an unchanged Send, but the first world is on a remote server: the prefix is read withheld; text lines
            // that only look like a frame or a cause (they name a guest) are not code and are dropped, real frames stay
            Env e4 = env(dir, rx, clock, ctx);
            writeCurrentLogText(dir, tagLine(e4) + "[22Nov2026 10:00:00.000] [main/WARN] [com.player2.playerengine.Boot/]: "
                    + "STARTUP_REMOTE_MARKER from the loading phase\n"
                    + "\tat PrefixGuest19's shop door\n"
                    + "Caused by: PrefixGuest19 left early\n"
                    + "\tat com.player2.playerengine.Boot.load(Boot.java:12)\n");
            r = start(e4);
            rx.clear();
            joinRemote(r);
            settle(e4);
            String disk = spoolText(r.layout().spoolDir());
            require(!disk.contains("STARTUP_REMOTE_MARKER") && disk.contains("Boot]: " + NameGuard.WITHHELD_PREFIX)
                            && !lower(disk).contains("prefixguest19")
                            && disk.contains("at com.player2.playerengine.Boot.load(Boot.java:12)"),
                    "T2: on a remote server the prefix keeps its header, its length and its code frames only: " + disk);
        } finally {
            if (r != null) {
                r.haltForSelfTest();
            }
            ctx.stop();
        }
    }

    public static void crashKeepsCrashedRunAuthority(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("r1-crash");
        TestClock clock = clock();
        rx.up();
        TelemetryRuntime r = null;
        try {
            // run 1: Diagnostics Off (AI usage Send); the game crashes outside a world (no session spool); its report
            // carries its tag
            Env e1 = env(dir, rx, clock, ctx);
            r = start(e1);
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            r.haltForSelfTest();
            writeCrash(dir, "crash-2026-11-22_10.01.00-server.txt", clock.instant().plusSeconds(60), TYPE_A, FRAME_A,
                    List.of(e1.base.runTag));
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            r = start(env(dir, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            require(crashBundles(rx).isEmpty(), "a crash of a run with Diagnostics Off is never sent");
            require(DiagnosticsRuntimeSelfTest.localText(r).isEmpty() && !Files.exists(r.layout().localDir()),
                    "nothing of it is kept on this computer (no Local choice any more)");
            // the player then chooses Send: the earlier crash under Off still never becomes Send
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.runStartPass();
            r.awaitIdle();
            require(crashBundles(rx).isEmpty(), "crash data of an Off run never gains Send authority later");
            r.haltForSelfTest();

            // run 2 started under Off and switched to Send before it crashed (outside a world): the report is sent,
            // but a log member would stand for its Off period too and is left out
            Path dir2 = dir.resolve("mixed");
            r = start(env(dir2, rx, clock, ctx));
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            r.haltForSelfTest();
            Env m2 = env(dir2, rx, clock, ctx);
            r = start(m2); // this run starts under Off
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Instant crashAt = clock.instant().plusSeconds(60);
            writeCrash(dir2, "crash-2026-11-22_10.03.00-server.txt", crashAt, TYPE_A, FRAME_A, List.of(m2.base.runTag));
            writeRolledLog(dir2, 1, crashAt.plusSeconds(30), 0, new Segment(m2.base.runTag, A_THREAD));
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            r = start(env(dir2, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            List<Req> crashes = crashBundles(rx);
            require(crashes.size() == 1, "the crash under Send is sent: " + crashes.size());
            String report = DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "crash_1.txt");
            require(report.contains("java.lang.IllegalStateException") && !lower(report).contains("crashguest42")
                            && report.contains("Description: " + NameGuard.REMOVED) && !report.contains(m2.base.runTag),
                    "types and frames stay, free text and the tag go: " + report);
            require(DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "log_extract.txt").isEmpty(),
                    "a run whose grant changed gets no log member");
            r.haltForSelfTest();

            // run 3 kept Send unchanged from its start: its report is sent (positive control); its archived log, though it
            // carries the run's tag alone, is not read (ZAR-676 R4-T1): the bundle carries the marker only
            Path dir3 = dir.resolve("steady");
            r = start(env(dir3, rx, clock, ctx));
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Env s2 = env(dir3, rx, clock, ctx);
            r = start(s2); // starts under Send; marks itself alive with its tag
            r.haltForSelfTest();
            crashAt = clock.instant().plusSeconds(60);
            writeCrash(dir3, "crash-2026-11-22_10.05.00-server.txt", crashAt, TYPE_A, FRAME_A, List.of(s2.base.runTag));
            writeRolledLog(dir3, 1, crashAt.plusSeconds(30), 0, new Segment(s2.base.runTag, A_THREAD));
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            r = start(env(dir3, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            crashes = crashBundles(rx);
            String slice = crashes.size() == 1
                    ? DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "log_extract.txt") : "";
            String sentReport = crashes.size() == 1
                    ? DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "crash_1.txt") : "";
            require(sentReport.contains(TYPE_A) && isMarkerOnly(slice) && !slice.contains(A_THREAD)
                            && !lower(slice).contains("sliceguest31") && !slice.contains(s2.base.runTag),
                    "an unchanged grant: the report and the prev_log_unavailable marker, no archived line: " + slice);
            r.haltForSelfTest();

            // a crash during play: the run saved the names it saw, so the report keeps its text without them; on a remote
            // server the names cover nothing, so the text still goes (owner decision, 2026-12-04)
            for (String kind : List.of("lan_host", "remote")) {
                Path dir5 = dir.resolve("named-" + kind);
                Env c1 = env(dir5, rx, clock, ctx);
                r = start(c1);
                set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
                if (kind.equals("remote")) {
                    joinRemote(r);
                } else {
                    joinHost(r, kind);
                }
                guestLogin("CrashGuest42"); // the crash follows before the next drain
                r.awaitIdle();
                r.haltForSelfTest();
                if (c1.collector != null) {
                    c1.collector.detach(); // its capture thread died with the JVM
                }
                writeCrash(dir5, "crash-2026-11-22_10.06.00-server.txt", clock.instant().plusSeconds(60), TYPE_A, FRAME_A,
                        List.of(c1.base.runTag));
                clock.advance(Duration.ofMinutes(2));
                rx.clear();
                r = start(env(dir5, rx, clock, ctx));
                r.runStartPass();
                r.awaitIdle();
                crashes = crashBundles(rx);
                report = crashes.size() == 1
                        ? DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "crash_1.txt") : "";
                require(report.contains(TYPE_A) && !lower(report).contains("crashguest42")
                                && report.contains("Description: " + (kind.equals("remote") ? NameGuard.REMOVED
                                        : "Ticking player <player>"))
                                && report.contains("Trade with <player> failed") != kind.equals("remote"),
                        kind + ": only the names go when they are known: " + report);
                r.haltForSelfTest();
            }

            // no grant evidence (a state file written before the grants existed): no crash data at all
            Path dir4 = dir.resolve("legacy");
            Env l1 = env(dir4, rx, clock, ctx);
            r = start(l1);
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Path state = dir4.resolve("game/playerengine/data/telemetry/state.json");
            String json = Files.readString(state, StandardCharsets.UTF_8)
                    .replaceAll("\"diag_grant\":\\{[^}]*\\},?", "").replaceAll("\"diag_grant_run_start\":\\{[^}]*\\},?", "");
            Files.writeString(state, json, StandardCharsets.UTF_8);
            writeCrash(dir4, "crash-2026-11-22_10.07.00-server.txt", clock.instant().plusSeconds(60), TYPE_A, FRAME_A,
                    List.of(l1.base.runTag)); // the tag matches: only the grant is missing
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            r = start(env(dir4, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            require(crashBundles(rx).isEmpty() && !DiagnosticsRuntimeSelfTest.localText(r).contains("\"kind\":\"crash\""),
                    "missing grant evidence fails closed");
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            if (r != null) {
                r.haltForSelfTest();
            }
            ctx.stop();
        }
    }

    private static final String TYPE_A = "java.lang.IllegalStateException";
    private static final String TYPE_B = "java.lang.UnsupportedOperationException";
    private static final String TYPE_C = "java.lang.ArithmeticException";
    private static final String TYPE_D = "java.lang.NegativeArraySizeException";
    private static final String FRAME_A = "com.player2.playerengine.tasks.ExampleTask.tick(ExampleTask.java:123)";
    private static final String FRAME_B = "com.player2.playerengine.tasks.OtherTask.run(OtherTask.java:77)";
    private static final String FRAME_C = "com.player2.playerengine.tasks.ThirdTask.step(ThirdTask.java:9)";
    private static final String FRAME_D = "com.player2.playerengine.tasks.FourthTask.go(FourthTask.java:31)";
    /** The thread column of a run's own log lines: survives the withheld form, so a slice shows whose lines it has. */
    private static final String A_THREAD = "A-run-worker";
    private static final String B_THREAD = "B-run-worker";

    /**
     * ZAR-673 T1 on the production runtime: crash data is a run's only when it carries exactly that run's recorded tag.
     * The A/B/C matrix (B without the Telemetry tab, with and without the roll of A's log at its game start, with the
     * boundary writes succeeding, the state write failing, and both failing; the last without the roll is the
     * reviewer's case), the positive control and the evidence cases. Since ZAR-676 R4-T1 no archive is read in any.
     */
    public static void runTagOwnsCrashData(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t1-run-tag");
        try {
            laterRun(dir.resolve("boundary"), rx, ctx, true, false, false);
            laterRun(dir.resolve("noroll"), rx, ctx, false, false, false);
            laterRun(dir.resolve("voided"), rx, ctx, true, true, false);
            laterRun(dir.resolve("nowrite"), rx, ctx, true, true, true);
            laterRun(dir.resolve("reviewer"), rx, ctx, false, true, true);
            directSuccessor(dir.resolve("control"), rx, ctx);
            ownRecordNotWritten(dir.resolve("unrecorded"), rx, ctx);
            tagEvidence(dir.resolve("evidence"), rx, ctx);
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            TelemetryFaults.clearForSelfTest();
            ctx.stop();
        }
    }

    /**
     * A (Send, from its start) crashes; B starts without the Telemetry tab (it collects and records nothing) and
     * crashes too; C starts with the tab and the consent unchanged. B's crash and log are never kept or sent; A's crash
     * is sent (unless the extra-safety marker voided A's authority) with the {@code prev_log_unavailable} marker: no
     * archive is read, not even one that carries A's tag alone (ZAR-676 R4-T1).
     */
    private static void laterRun(Path dir, StubReceiver rx, LoggerContext ctx, boolean bRollsLog, boolean failState,
                                 boolean failMarker) throws IOException {
        String label = dir.getFileName().toString();
        TestClock clock = clock();
        Instant t0 = clock.instant();
        rx.up();
        TelemetryRuntime r = start(env(dir, rx, clock, ctx)); // an earlier run chooses Send
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Env ea = env(dir, rx, clock, ctx);
            r = start(ea); // run A starts under Send and records its tag before it collects anything
            String tagA = ea.base.runTag;
            require(stateText(dir).contains("\"run_tag\":\"" + tagA + "\""), label + ": A's tag is recorded");
            r.haltForSelfTest(); // A crashes outside a world
            writeCrash(dir, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A, List.of(tagA));
            if (bRollsLog) {
                writeRolledLog(dir, 1, t0.plusSeconds(90), 0, new Segment(tagA, A_THREAD)); // B's game start
            }
            // run B without the Telemetry tab: it collects and records nothing; its start ends A's authority first
            clock.advance(Duration.ofMinutes(2));
            Env eb = env(dir, rx, clock, ctx);
            eb.base.uiPresent = false;
            String tagB = eb.base.runTag;
            Path telemetry = dir.resolve("game/playerengine/data/telemetry");
            Path state = telemetry.resolve("state.json");
            String before = Files.readString(state, StandardCharsets.UTF_8);
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    String name = target.getFileName().toString();
                    return (failState && name.equals("state.json"))
                            || (failMarker && name.startsWith("authority-void-"));
                }
            });
            TelemetryRuntime b = new TelemetryRuntime(eb);
            b.start();
            TelemetryFaults.clearForSelfTest();
            require(!b.threadStarted() && !TelemetryRecorder.isArmed(), label + ": run B collects nothing");
            String afterB = Files.readString(state, StandardCharsets.UTF_8);
            boolean marker = voidMarkers(telemetry) > 0;
            if (failState) {
                require(afterB.equals(before), label + ": the failed boundary left state.json as it was");
            } else {
                require(afterB.contains("\"authority_until\":\""), label + ": B's start bounds A's authority: " + afterB);
            }
            require(!afterB.contains(tagB), label + ": B never records its tag");
            require(marker == (failState && !failMarker),
                    label + ": A's authority is voided exactly when its boundary could not be saved");
            b.haltForSelfTest();
            writeCrash(dir, "crash-2026-11-22_10.03.00-client.txt", t0.plusSeconds(180), TYPE_B, FRAME_B, List.of(tagB));
            // C's game start archives B's log: alone when B's start archived A's, else B wrote on in A's log
            if (bRollsLog) {
                writeRolledLog(dir, 2, t0.plusSeconds(240), 0, new Segment(tagB, B_THREAD));
            } else {
                writeRolledLog(dir, 2, t0.plusSeconds(240), 0, new Segment(tagA, A_THREAD),
                        new Segment(tagB, B_THREAD));
            }
            // run C: the tab is back and the consent unchanged; every file it reads is recorded
            clock.advance(Duration.ofSeconds(140));
            rx.clear();
            Env ec = env(dir, rx, clock, ctx);
            List<Path> reads = observeReads();
            try {
                r = start(ec);
                r.runStartPass();
                r.awaitIdle();
            } finally {
                TelemetryFaults.clearForSelfTest();
            }
            require(noLogRead(reads, dir), label + ": no log file is read at the crash scan: " + reads);
            List<Req> crashes = crashBundles(rx);
            StringBuilder sent = new StringBuilder();
            for (Req q : crashes) {
                sent.append(DiagnosticsRuntimeSelfTest.memberText(q.body(), "crash_1.txt"))
                        .append(DiagnosticsRuntimeSelfTest.memberText(q.body(), "crash_2.txt"))
                        .append(DiagnosticsRuntimeSelfTest.memberText(q.body(), "log_extract.txt"))
                        .append(envelopeOf(q.body()));
            }
            String all = sent.toString();
            String local = DiagnosticsRuntimeSelfTest.localText(r);
            require(!all.contains(TYPE_B) && !local.contains(TYPE_B) && !all.contains(B_THREAD) && !local.contains(B_THREAD),
                    label + ": B's crash and log are never kept or sent: " + all);
            require(!all.contains(TelemetryRunTag.MARKER) && !all.contains(tagA) && !all.contains(tagB)
                    && !local.contains(TelemetryRunTag.MARKER), label + ": no run tag leaves the computer");
            if (failState && !failMarker) {
                require(crashes.isEmpty() && !local.contains("\"kind\":\"crash\""),
                        label + ": A's authority was voided (extra safety): nothing at all");
            } else {
                require(crashes.size() == 1 && all.contains(TYPE_A), label + ": A's own crash is sent: " + crashes.size());
                String slice = DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "log_extract.txt");
                require(isMarkerOnly(slice) && !slice.contains(A_THREAD),
                        label + ": no archive is read, even one with A's tag alone: the marker only: " + slice);
                // B's report is read (and excluded) only when no boundary ended A's window at B's start
                require(ec.collector.lastCrashExcludedForTest() == (failState ? 1 : 0),
                        label + ": B's report excluded locally: " + ec.collector.lastCrashExcludedForTest());
            }
            require(voidMarkers(telemetry) == 0, label + ": C's own authority is on disk, the void marker is gone");
        } finally {
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
        }
    }

    /**
     * The positive control: A (Send, from its start) crashes and the next start is C's: A's report is sent with the
     * {@code prev_log_unavailable} marker (A's archived log is not read, ZAR-676 R4-T1), the tag removed from the whole
     * bundle.
     */
    private static void directSuccessor(Path dir, StubReceiver rx, LoggerContext ctx) throws IOException {
        TestClock clock = clock();
        Instant t0 = clock.instant();
        rx.up();
        TelemetryRuntime r = start(env(dir, rx, clock, ctx));
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Env ea = env(dir, rx, clock, ctx);
            r = start(ea);
            r.haltForSelfTest();
            String tagA = ea.base.runTag;
            writeCrash(dir, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A, List.of(tagA));
            writeRolledLog(dir, 1, t0.plusSeconds(90), 0, new Segment(tagA, A_THREAD)); // C's game start archives it
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            r = start(env(dir, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            List<Req> crashes = crashBundles(rx);
            require(crashes.size() == 1, "control: A's crash is sent under A's unchanged Send grant: " + crashes.size());
            String report = DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "crash_1.txt");
            String slice = DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "log_extract.txt");
            String envelope = envelopeOf(crashes.get(0).body()).toString();
            require(report.contains(TYPE_A) && report.contains(FRAME_A) && isMarkerOnly(slice)
                            && !slice.contains(A_THREAD) && !lower(slice).contains("sliceguest31"),
                    "control: A's own report is recovered, with the marker only: " + slice);
            require(!report.contains(TelemetryRunTag.MARKER) && !slice.contains(TelemetryRunTag.MARKER)
                            && !report.contains(tagA) && !slice.contains(tagA) && !envelope.contains(tagA),
                    "control: the tag is removed from everything sent");
        } finally {
            r.haltForSelfTest();
        }
    }

    /**
     * A (Send, from its start) cannot write its record: every state and void-marker write fails while it starts (so
     * neither its record nor the extra-safety boundary reaches disk). Its history is never authorized (fail closed):
     * its crash, though it carries A's own tag, is not the recorded run's, and is excluded.
     */
    private static void ownRecordNotWritten(Path dir, StubReceiver rx, LoggerContext ctx) throws IOException {
        TestClock clock = clock();
        Instant t0 = clock.instant();
        rx.up();
        TelemetryRuntime r = start(env(dir, rx, clock, ctx));
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            clock.advance(Duration.ofSeconds(30));
            Env ea = env(dir, rx, clock, ctx);
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    String name = target.getFileName().toString();
                    return name.equals("state.json") || name.startsWith("authority-void-");
                }
            });
            r = start(ea);
            TelemetryFaults.clearForSelfTest();
            require(!stateText(dir).contains(ea.base.runTag), "A's record could not be written");
            r.haltForSelfTest();
            writeCrash(dir, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A,
                    List.of(ea.base.runTag));
            clock.advance(Duration.ofMinutes(2));
            rx.clear();
            Env ec = env(dir, rx, clock, ctx);
            r = start(ec);
            r.runStartPass();
            r.awaitIdle();
            require(crashBundles(rx).isEmpty() && !DiagnosticsRuntimeSelfTest.localText(r).contains("\"kind\":\"crash\"")
                            && ec.collector.lastCrashExcludedForTest() == 1,
                    "a run whose record never reached disk has no authorized history");
        } finally {
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
        }
    }

    /**
     * The evidence rules on the production path. Round 1: A's own report is sent; an untagged report (a crash before
     * PlayerEngine started) and one with the tag of a run that never recorded it are excluded. Round 2: one report with
     * A's tag and another; a report larger than the reducer's read cap with A's tag in the part it reads and another
     * run's tag in the middle it skips (ZAR-676 R4-T1: the ownership scan reads the whole file); and a report that
     * repeats A's tag (one distinct tag: kept).
     */
    private static void tagEvidence(Path dir, StubReceiver rx, LoggerContext ctx) throws IOException {
        for (int round = 1; round <= 2; round++) {
            Path d = dir.resolve("round" + round);
            TestClock clock = clock();
            Instant t0 = clock.instant();
            rx.up();
            TelemetryRuntime r = start(env(d, rx, clock, ctx));
            try {
                set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
                set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
                r.haltForSelfTest();
                Env ea = env(d, rx, clock, ctx);
                r = start(ea);
                r.haltForSelfTest();
                String tagA = ea.base.runTag;
                String other = TelemetryRunTag.newTag();
                if (round == 1) {
                    writeCrash(d, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A,
                            List.of(tagA));
                    writeCrash(d, "crash-2026-11-22_10.01.01-client.txt", t0.plusSeconds(61), TYPE_C, FRAME_C, List.of());
                    writeCrash(d, "crash-2026-11-22_10.01.02-client.txt", t0.plusSeconds(62), TYPE_B, FRAME_B,
                            List.of(other));
                } else {
                    writeCrash(d, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_C, FRAME_C,
                            List.of(tagA, other));
                    writeBigCrash(d, "crash-2026-11-22_10.01.01-client.txt", t0.plusSeconds(61), TYPE_D, FRAME_D, tagA,
                            other, 9L << 19);
                    writeCrash(d, "crash-2026-11-22_10.01.02-client.txt", t0.plusSeconds(62), TYPE_A, FRAME_A,
                            List.of(tagA, tagA));
                }
                clock.advance(Duration.ofMinutes(2));
                rx.clear();
                Env ec = env(d, rx, clock, ctx);
                r = start(ec);
                r.runStartPass();
                r.awaitIdle();
                List<Req> crashes = crashBundles(rx);
                StringBuilder sent = new StringBuilder();
                for (Req q : crashes) {
                    sent.append(DiagnosticsRuntimeSelfTest.memberText(q.body(), "crash_1.txt"))
                            .append(DiagnosticsRuntimeSelfTest.memberText(q.body(), "crash_2.txt"))
                            .append(envelopeOf(q.body()));
                }
                String all = sent.toString();
                require(crashes.size() == 1 && all.contains(TYPE_A) && !all.contains(TYPE_B) && !all.contains(TYPE_C)
                                && !all.contains(TYPE_D) && !all.contains(TelemetryRunTag.MARKER) && !all.contains(tagA),
                        "round " + round + ": only the report carrying A's tag alone is sent: " + all);
                require(ec.collector.lastCrashExcludedForTest() == 2,
                        "round " + round + ": the other two are excluded locally: " + ec.collector.lastCrashExcludedForTest());
                require(envelopeOf(crashes.get(0).body()).toString().contains("\"crash_n\":1")
                                || !envelopeOf(crashes.get(0).body()).toString().contains("crash_n"),
                        "round " + round + ": excluded reports are not counted in what is sent");
            } finally {
                r.haltForSelfTest();
            }
        }
    }

    /**
     * ZAR-676 R4-T1 on the production runtime: no earlier run's log is read, and a crash report counts only when its
     * whole file proves the authorized owner.
     * <ol>
     *   <li>{@link #untaggedAppendedRun}: A (Send) crashes outside a world; B starts without a roll, appends WARN and
     *       ERROR lines to A's log and crashes before PlayerEngine logs its tag (no B runtime, no B tag anywhere); C
     *       starts under A's grant, once after its game start rolled the shared log and once without a roll. Nothing of
     *       B (header, frame, type, count) is kept or sent, no log file is read by the crash scan, no archive at all,
     *       A's report is sent with the marker only, and C's own pre-attach read reads C's lines only;</li>
     *   <li>{@link #wholeFileOwnership}: a conflicting tag in the middle of an oversized report the reducer skips; an
     *       oversized report whose only tag, A's, stands there (kept: the positive control); a report over 16 MiB; a
     *       read error part-way; the crash scan's time limit. The excluded ones never reach grouping or counts;</li>
     *   <li>{@link #preAttachOwnPartOnly}: the current log (no roll) holds an earlier run's lines, tagged and untagged,
     *       before this run's tag line: none of them reaches the spool or the upload, this run's lines do; without this
     *       run's tag line there is no pre-attach read, only the marker.</li>
     * </ol>
     */
    public static void earlierRunLogOwnership(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("r4-t1-ownership");
        try {
            untaggedAppendedRun(dir.resolve("appended-roll"), rx, ctx, true);
            untaggedAppendedRun(dir.resolve("appended-noroll"), rx, ctx, false);
            wholeFileOwnership(dir.resolve("whole-file"), rx, ctx);
            preAttachOwnPartOnly(dir.resolve("pre-attach"), rx, ctx);
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            TelemetryFaults.clearForSelfTest();
            ctx.stop();
        }
    }

    private static void untaggedAppendedRun(Path dir, StubReceiver rx, LoggerContext ctx, boolean cRolls)
            throws IOException {
        String label = dir.getFileName().toString();
        TestClock clock = clock();
        Instant t0 = clock.instant();
        rx.up();
        String tagA = crashedSendRun(dir, rx, clock, ctx); // A crashes outside a world: no spool
        writeCrash(dir, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A, List.of(tagA));
        String aPart = tagLine(tagA) + runLines(A_THREAD, "A_OWN_LINE");
        // B: no roll at its game start, so it writes on in A's log; it crashes before PlayerEngine logs its tag, so
        // there is no B runtime, no B record and no tag of B anywhere (its crash report carries none either)
        String bPart = "[22Nov2026 10:02:00.000] [" + B_THREAD + "/WARN] [" + WORKER + "/]: B_ONLY startup warning\n"
                + "[22Nov2026 10:02:01.000] [" + B_THREAD + "/ERROR] [" + WORKER + "/]: B_ONLY failed to load\n"
                + TYPE_B + ": B_ONLY detail\n\tat " + FRAME_B + "\n";
        writeCrash(dir, "crash-2026-11-22_10.03.00-client.txt", t0.plusSeconds(180), TYPE_B, FRAME_B, List.of());
        // C's game start rolls the shared log into an archive (A's and B's lines), or it does not roll it
        clock.advance(Duration.ofMinutes(4));
        Env ec = env(dir, rx, clock, ctx);
        String cPart = tagLine(ec) + "[22Nov2026 10:04:00.000] [main/WARN] [com.player2.playerengine.Boot/]: "
                + "C_OWN_STARTUP line\n";
        if (cRolls) {
            writeRolledLogText(dir, 1, t0.plusSeconds(240), aPart + bPart);
            writeCurrentLogText(dir, cPart);
        } else {
            writeCurrentLogText(dir, aPart + bPart + cPart);
        }
        rx.clear();
        List<Path> reads = observeReads();
        TelemetryRuntime r = null;
        try {
            r = start(ec);
            r.runStartPass();
            r.awaitIdle();
            require(noLogRead(reads, dir), label + ": the crash scan reads no log file: " + reads);
            List<Req> crashes = crashBundles(rx);
            require(crashes.size() == 1, label + ": A's crash alone is sent: " + crashes.size());
            byte[] crashBody = crashes.get(0).body();
            String report = DiagnosticsRuntimeSelfTest.memberText(crashBody, "crash_1.txt");
            require(report.contains(TYPE_A) && report.contains(FRAME_A)
                            && DiagnosticsRuntimeSelfTest.memberText(crashBody, "crash_2.txt").isEmpty()
                            && isMarkerOnly(DiagnosticsRuntimeSelfTest.memberText(crashBody, "log_extract.txt")),
                    label + ": A's report and the prev_log_unavailable marker only: " + sentText(crashBody));
            require(ec.collector.lastCrashExcludedForTest() == 1, label + ": B's report excluded locally");
            // C plays a session under the grant it started with: its pre-attach read takes C's own lines only
            joinHost(r, "singleplayer");
            settle(ec);
            String disk = spoolText(r.layout().spoolDir());
            require(disk.contains("C_OWN_STARTUP") && !disk.contains("A_OWN_LINE") && !disk.contains("B_ONLY")
                            && !disk.contains(A_THREAD) && !disk.contains(B_THREAD) && !disk.contains(TYPE_B)
                            && !disk.contains(FRAME_B) && !disk.contains(TelemetryRunTag.MARKER),
                    label + ": the spool holds C's lines only: " + disk);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            StringBuilder all = new StringBuilder();
            byte[] session = null;
            for (Req q : rx.requests("/v1/bundle")) {
                all.append(sentText(q.body())).append('\n');
                if ("session".equals(envelopeOf(q.body()).get("kind").getAsString())) {
                    session = q.body();
                }
            }
            String sent = all.toString();
            String local = DiagnosticsRuntimeSelfTest.localText(r);
            require(sent.contains("C_OWN_STARTUP") && !sent.contains("A_OWN_LINE") && !sent.contains("B_ONLY")
                            && !sent.contains(B_THREAD) && !sent.contains(TYPE_B) && !sent.contains(FRAME_B)
                            && !local.contains(B_THREAD) && !local.contains(TYPE_B) && !local.contains(FRAME_B)
                            && !sent.contains(TelemetryRunTag.MARKER) && !sent.contains(tagA) && !sent.contains(ec.base.runTag),
                    label + ": nothing of B (nor A's log lines) is sent or kept: " + sent);
            require(session != null && diagCount(session, "mod_warn_n") == 1 && diagCount(session, "mod_error_n") == 0,
                    label + ": the session's counts hold C's one warning only");
            for (Path p : reads) {
                String name = p.getFileName().toString();
                require(!name.endsWith(".gz") && (!p.startsWith(dir.resolve("game").resolve(GameLogLocator.LOGS_DIR_NAME))
                                || p.equals(GameLogLocator.currentLogFile(dir.resolve("game"), null))),
                        label + ": no archive is read at all, only the current log by the pre-attach read: " + p);
            }
        } finally {
            TelemetryFaults.clearForSelfTest();
            if (r != null) {
                r.haltForSelfTest();
            }
            if (ec.collector != null) {
                ec.collector.detach();
            }
        }
    }

    private static void wholeFileOwnership(Path dir, StubReceiver rx, LoggerContext ctx) throws IOException {
        // 1. read caps are not ownership: A's tag in the first MiB and another run's in the skipped middle (excluded);
        //    A's tag alone in that middle (kept); a report over 16 MiB with A's tag alone (excluded)
        Path d = dir.resolve("caps");
        TestClock clock = clock();
        Instant t0 = clock.instant();
        rx.up();
        String tagA = crashedSendRun(d, rx, clock, ctx);
        String other = TelemetryRunTag.newTag();
        writeBigCrash(d, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_B, FRAME_B, tagA, other,
                9L << 19);
        writeBigCrash(d, "crash-2026-11-22_10.01.01-client.txt", t0.plusSeconds(61), TYPE_A, FRAME_A, null, tagA,
                9L << 19);
        writeBigCrash(d, "crash-2026-11-22_10.01.02-client.txt", t0.plusSeconds(62), TYPE_C, FRAME_C, tagA, null,
                17L << 20);
        Env ec = nextStart(d, rx, clock, ctx, null);
        List<Req> crashes = crashBundles(rx);
        String sent = crashes.isEmpty() ? "" : sentText(crashes.get(0).body());
        require(crashes.size() == 1 && sent.contains(TYPE_A) && sent.contains("kind=read_budget")
                        && DiagnosticsRuntimeSelfTest.memberText(crashes.get(0).body(), "crash_2.txt").isEmpty()
                        && !sent.contains(TYPE_B) && !sent.contains(FRAME_B) && !sent.contains(TYPE_C)
                        && !sent.contains(FRAME_C) && !sent.contains(TelemetryRunTag.MARKER) && !sent.contains(tagA)
                        && !sent.contains(other) && ec.collector.lastCrashExcludedForTest() == 2,
                "only the oversized report whose whole file holds A's tag alone is sent: " + crashes.size() + " "
                        + ec.collector.lastCrashExcludedForTest());

        // 2. a read error part-way through a report: excluded; A's other report is kept
        d = dir.resolve("read-error");
        clock = clock();
        t0 = clock.instant();
        rx.up();
        tagA = crashedSendRun(d, rx, clock, ctx);
        String failing = "crash-2026-11-22_10.01.00-server.txt";
        writeBigCrash(d, failing, t0.plusSeconds(60), TYPE_B, FRAME_B, tagA, null, 9L << 19);
        writeCrash(d, "crash-2026-11-22_10.01.01-client.txt", t0.plusSeconds(61), TYPE_A, FRAME_A, List.of(tagA));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public boolean failRead(Path source) {
                return source.getFileName().toString().equals(failing) && reads.incrementAndGet() > 3;
            }
        });
        try {
            ec = nextStart(d, rx, clock, ctx, null);
        } finally {
            TelemetryFaults.clearForSelfTest();
        }
        crashes = crashBundles(rx);
        sent = crashes.isEmpty() ? "" : sentText(crashes.get(0).body());
        require(reads.get() > 3 && crashes.size() == 1 && sent.contains(TYPE_A) && !sent.contains(TYPE_B)
                        && !sent.contains(FRAME_B) && ec.collector.lastCrashExcludedForTest() == 1,
                "a report its scan could not read to the end is excluded: " + ec.collector.lastCrashExcludedForTest());

        // 3. the crash scan's 20 s limit has passed before any scan ends: nothing is used, sent or kept
        d = dir.resolve("time-limit");
        clock = clock();
        t0 = clock.instant();
        rx.up();
        tagA = crashedSendRun(d, rx, clock, ctx);
        writeCrash(d, "crash-2026-11-22_10.01.00-server.txt", t0.plusSeconds(60), TYPE_A, FRAME_A, List.of(tagA));
        writeCrash(d, "crash-2026-11-22_10.01.01-client.txt", t0.plusSeconds(61), TYPE_B, FRAME_B, List.of(tagA));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ec = nextStart(d, rx, clock, ctx, () -> calls.incrementAndGet() == 1 ? 0 : 30_000_000_000L);
        require(crashBundles(rx).isEmpty() && ec.collector.lastCrashExcludedForTest() == 2
                        && !DiagnosticsRuntimeSelfTest.localText(ec.runtime).contains(TYPE_A),
                "after the time limit no report is used: " + ec.collector.lastCrashExcludedForTest());
    }

    private static void preAttachOwnPartOnly(Path dir, StubReceiver rx, LoggerContext ctx) {
        TestClock clock = clock();
        rx.up();
        TelemetryRuntime r = null;
        try {
            r = start(env(dir, rx, clock, ctx)); // an earlier run saved Send; the log has not been rolled since
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            String earlier = tagLine(TelemetryRunTag.newTag())
                    + "[22Nov2026 09:00:01.000] [Earlier-tagged/WARN] [com.player2.playerengine.Boot/]: EARLIER_TAGGED_LINE\n"
                    + "[22Nov2026 09:30:00.000] [Earlier-untagged/ERROR] [com.player2.playerengine.Boot/]: "
                    + "EARLIER_UNTAGGED_LINE\n" + TYPE_B + ": earlier\n\tat " + FRAME_B + "\n";
            Env e = env(dir, rx, clock, ctx);
            writeCurrentLogText(dir, earlier + tagLine(e)
                    + "[22Nov2026 10:00:01.000] [main/WARN] [com.player2.playerengine.Boot/]: OWN_PREFIX_LINE\n");
            r = start(e);
            rx.clear();
            joinHost(r, "singleplayer");
            settle(e);
            String disk = spoolText(r.layout().spoolDir());
            require(disk.contains("OWN_PREFIX_LINE") && !disk.contains("EARLIER_") && !disk.contains("Earlier-")
                            && !disk.contains(TYPE_B) && !disk.contains(FRAME_B) && !disk.contains(TelemetryRunTag.MARKER),
                    "no roll: only this run's lines after its tag line reach the spool: " + disk);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1, "one session bundle: " + bundles.size());
            String sent = sentText(bundles.get(0).body());
            require(sent.contains("OWN_PREFIX_LINE") && !sent.contains("EARLIER_") && !sent.contains("Earlier-")
                            && !sent.contains(TYPE_B) && !sent.contains(FRAME_B)
                            && diagCount(bundles.get(0).body(), "mod_warn_n") == 1
                            && diagCount(bundles.get(0).body(), "mod_error_n") == 0,
                    "nothing of the earlier run is sent or counted: " + sent);
            r.haltForSelfTest();

            // this run's start-up tag line is missing (only another run's tag): no pre-attach read, the marker only
            Env e2 = env(dir, rx, clock, ctx);
            writeCurrentLogText(dir, earlier
                    + "[22Nov2026 11:00:01.000] [main/WARN] [com.player2.playerengine.Boot/]: UNPROVEN_PREFIX_LINE\n");
            r = start(e2);
            rx.clear();
            joinHost(r, "singleplayer");
            settle(e2);
            disk = spoolText(r.layout().spoolDir());
            require(!disk.contains("UNPROVEN_PREFIX_LINE") && !disk.contains("EARLIER_")
                            && disk.contains(CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes=? from_seq=pre"),
                    "without this run's tag line nothing is read; the marker says so: " + disk);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            sent = extractOfOnlyBundle(rx);
            require(!sent.contains("UNPROVEN_PREFIX_LINE") && !sent.contains("EARLIER_")
                            && sent.contains("kind=read_budget dropped_lines=? dropped_bytes=?"),
                    "the upload carries the marker, no line: " + sent);
        } finally {
            if (r != null) {
                r.haltForSelfTest();
            }
        }
    }

    /** An earlier run chooses Send; run A starts under it (its tag recorded) and crashes outside a world. */
    private static String crashedSendRun(Path dir, StubReceiver rx, TestClock clock, LoggerContext ctx) {
        TelemetryRuntime r = start(env(dir, rx, clock, ctx));
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.haltForSelfTest();
            Env ea = env(dir, rx, clock, ctx);
            r = start(ea);
            return ea.base.runTag;
        } finally {
            r.haltForSelfTest();
        }
    }

    /**
     * The next start, under the crashed run's unchanged grant: its start pass and crash scan, then it ends (its
     * runtime stays in {@link Env#runtime} for the files it left).
     */
    private static Env nextStart(Path dir, StubReceiver rx, TestClock clock, LoggerContext ctx,
                                 @Nullable LongSupplier crashScanClock) {
        clock.advance(Duration.ofMinutes(2));
        rx.clear();
        Env ec = env(dir, rx, clock, ctx);
        ec.crashScanClock = crashScanClock;
        TelemetryRuntime r = start(ec);
        ec.runtime = r;
        try {
            r.runStartPass();
            r.awaitIdle();
        } finally {
            r.haltForSelfTest();
        }
        return ec;
    }

    private static int voidMarkers(Path telemetry) throws IOException {
        if (!Files.isDirectory(telemetry)) {
            return 0;
        }
        try (var files = Files.list(telemetry)) {
            return (int) files.filter(p -> p.getFileName().toString().startsWith("authority-void-")).count();
        }
    }

    /**
     * ZAR-673 T2 on the production runtime and collector: an ordered name boundary covers a line only when every name
     * source that could name a player in it was recorded before the line was logged; otherwise the line is written in
     * the withheld form at once. Elapsed time never makes a name known.
     * <ol>
     *   <li>the reviewer's case on a remote server: player-info updates keep omitting a guest for longer than the old
     *       1 s settling time, a WARN names the guest, the spool on disk is inspected before any late update (withheld,
     *       no raw name), a late update changes nothing, a WARN just before the quit is withheld by the final drain
     *       (inspected while a failed commit keeps the spool), nothing sent names the guest, the summary counts both;</li>
     *   <li>the same on this client's integrated server (LAN host): the guest's login is recorded before the server
     *       handles it, so the server's WARN is covered at once and keeps its text, the name scrubbed (positive
     *       control); then a session whose JVM died: its text is withheld at recovery (control);</li>
     *   <li>more names than the ledger holds: every later line is withheld;</li>
     *   <li>an integrated-server join whose server hooks never ran (not proven): withheld;</li>
     *   <li>a name too short to scrub: every later line is withheld.</li>
     * </ol>
     */
    public static void orderedNameBoundary(Path dir, StubReceiver rx) {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("t2-names");
        TestClock clock = clock();
        rx.up();
        TelemetryRuntime r = null;
        try {
            Logger mod = ctx.getLogger(WORKER);
            // 1. the reviewer's case on a remote server
            Env e = env(dir.resolve("remote"), rx, clock, ctx);
            r = start(e);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            rx.clear();
            Path spool = r.layout().spoolDir();
            joinRemote(r);
            updatesOmitting(e, List.of("RemoteHost1", "Bystander22"));
            mod.warn("GuestLate77 left the trade early"); // the guest's own update has not come
            for (int i = 0; i < 3; i++) {
                TelemetryRuntime.clientPlayersSeen(List.of("RemoteHost1", "Bystander22"));
                settle(e);
            }
            String disk = spoolText(spool);
            require(!lower(disk).contains("guestlate77") && !disk.contains("left the trade")
                            && disk.contains("/WARN] [" + WORKER + "]: " + NameGuard.WITHHELD_PREFIX),
                    "1: on disk before any late update: the header and the length only, no name: " + disk);
            TelemetryRuntime.clientPlayersSeen(List.of("GuestLate77")); // the late update
            settle(e);
            mod.warn("GuestLate77 waved goodbye just before the quit"); // never drained before the quit
            Path outbox = r.layout().outboxDir();
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(outbox); // the commit fails: the spool stays to be inspected
                }
            });
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            TelemetryFaults.clearForSelfTest();
            require(Boolean.TRUE.equals(r.debugStateForSelfTest().get("pending_close")), "1: the spool is kept");
            disk = spoolText(spool);
            require(!lower(disk).contains("guestlate77") && !disk.contains("waved goodbye")
                            && count(disk, NameGuard.WITHHELD_PREFIX) >= 2,
                    "1: the final drain wrote the last line withheld too: " + disk);
            r.runStartPass(); // the commit is retried
            r.awaitIdle();
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1, "1: one bundle: " + bundles.size());
            String sent = DiagnosticsRuntimeSelfTest.memberText(bundles.get(0).body(), "log_extract.txt");
            require(!lower(sent).contains("guestlate77") && count(sent, NameGuard.WITHHELD_PREFIX) >= 2,
                    "1: nothing sent names the guest: " + sent);
            require(redactedN(bundles.get(0).body()) >= 2, "1: the withheld lines are counted in the summary's redacted_n");
            r.haltForSelfTest();

            // 2. the reviewer's original scenario on this client's integrated server, opened to LAN
            Path lan = dir.resolve("lan");
            Env e2 = env(lan, rx, clock, ctx);
            r = start(e2);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            rx.clear();
            spool = r.layout().spoolDir();
            joinHost(r, "lan_host");
            guestLogin("GuestLan88"); // recorded before the integrated server handles the login
            updatesOmitting(e2, List.of("TestPilot_9")); // the client's player-info update for the guest is late
            mod.warn("GuestLan88 waved from the dock");
            settle(e2);
            disk = spoolText(spool);
            require(disk.contains("<player> waved from the dock") && !lower(disk).contains("guestlan88"),
                    "2: covered by the ordered login hook: the text is kept, the name scrubbed before disk: " + disk);
            clock.advance(Duration.ofMinutes(10));
            quit(r);
            sent = extractOfOnlyBundle(rx);
            require(sent.contains("<player> waved from the dock") && !lower(sent).contains("guestlan88"),
                    "2: sent scrubbed: " + sent);
            // a later session of the same run whose JVM dies: only the names it saved are removed at recovery
            rx.clear();
            joinHost(r, "lan_host");
            guestLogin("KnownGuest55");
            mod.warn("KnownGuest55 opened the shared chest");
            settle(e2);
            r.flushNow();
            r.awaitIdle();
            r.haltForSelfTest();
            if (e2.collector != null) {
                e2.collector.detach(); // its capture thread died with the JVM
            }
            clock.advance(Duration.ofMinutes(5));
            rx.clear();
            r = start(env(lan, rx, clock, ctx));
            r.runStartPass();
            r.awaitIdle();
            bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1 && "recovered".equals(envelopeOf(bundles.get(0).body()).get("kind").getAsString()),
                    "2: one recovered bundle: " + bundles.size());
            String recovered = DiagnosticsRuntimeSelfTest.memberText(bundles.get(0).body(), "log_extract.txt");
            require(recovered.contains("<player> opened the shared chest") && !lower(recovered).contains("knownguest55"),
                    "2: recovered with its text, the saved names removed: " + recovered);
            r.haltForSelfTest();

            // 3. more names than the ledger holds: every later line is withheld before disk
            Env e3 = env(dir.resolve("overflow"), rx, clock, ctx);
            r = start(e3);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            joinHost(r, "lan_host"); // the host is name 1
            for (int i = 0; i < NameLedger.MAX_NAMES - 1; i++) {
                guestLogin(String.format(Locale.ROOT, "Crowd%03d", i)); // names 2 to 256
            }
            mod.warn("Crowd007 sold a fence post");
            settle(e3);
            Path spool3 = r.layout().spoolDir();
            require(spoolText(spool3).contains("<player> sold a fence post"), "3: within the bound, covered");
            guestLogin("OverflowGuest"); // name 257: the ledger cannot hold it
            mod.warn("OverflowGuest bought the fence post");
            settle(e3);
            disk = spoolText(spool3);
            require(!lower(disk).contains("overflowguest") && !disk.contains("bought the fence post")
                            && disk.contains("/WARN] [" + WORKER + "]: " + NameGuard.WITHHELD_PREFIX)
                            && disk.contains("<player> sold a fence post"),
                    "3: withheld once a name cannot be held: " + disk);
            endRun(r, e3);

            // 4. an integrated-server join whose server hooks never ran in this game: the order is not proven
            Env e4 = env(dir.resolve("unproven"), rx, clock, ctx);
            r = start(e4);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            r.onJoin("singleplayer", "en_us", null, List.of());
            r.awaitIdle();
            mod.warn("UnprovenGuest12 lit the beacon");
            settle(e4);
            disk = spoolText(r.layout().spoolDir());
            require(!lower(disk).contains("unprovenguest12") && !disk.contains("lit the beacon")
                            && disk.contains(NameGuard.WITHHELD_PREFIX),
                    "4: hooks not proven to run: withheld: " + disk);
            endRun(r, e4);

            // 5. a name too short to scrub: from then on no line is covered
            Env e5 = env(dir.resolve("short"), rx, clock, ctx);
            r = start(e5);
            set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            joinHost(r, "lan_host");
            mod.warn("the gate opened for the morning");
            settle(e5);
            guestLogin("Al");
            mod.warn("Al waited at the gate");
            settle(e5);
            disk = spoolText(r.layout().spoolDir());
            require(disk.contains("the gate opened for the morning") && !disk.contains("Al waited")
                            && disk.contains(NameGuard.WITHHELD_PREFIX),
                    "5: a name that cannot be scrubbed ends coverage: " + disk);
            endRun(r, e5);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        } finally {
            TelemetryFaults.clearForSelfTest();
            if (r != null) {
                r.haltForSelfTest();
            }
            ctx.stop();
        }
    }

    /**
     * The run ends without a quit (its JVM dies): its capture stops with it, so the next run's appender (same name, same
     * private Log4j context) can attach.
     */
    private static void endRun(TelemetryRuntime r, Env e) {
        r.haltForSelfTest();
        if (e.collector != null) {
            e.collector.detach();
        }
    }

    /** Player-info updates that list only {@code listed}, with drains, for longer than the old 1 s settling time. */
    private static void updatesOmitting(Env e, List<String> listed) throws InterruptedException {
        long until = System.nanoTime() + 1_500_000_000L;
        while (System.nanoTime() < until) {
            TelemetryRuntime.clientPlayersSeen(listed);
            settle(e);
            Thread.sleep(100);
        }
    }

    private static int count(String s, String part) {
        int n = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + part.length())) {
            n++;
        }
        return n;
    }

    /** The {@code diagnostics.redacted_n} of a session bundle's summary. */
    private static long redactedN(byte[] body) {
        String summary = DiagnosticsRuntimeSelfTest.memberText(body, "summary.json");
        return JsonParser.parseString(summary).getAsJsonObject().getAsJsonObject("diagnostics").get("redacted_n")
                .getAsLong();
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    /** Every file under the spool folder as text (the spool lines are plain text). */
    private static String spoolText(Path spool) {
        StringBuilder b = new StringBuilder();
        if (!Files.isDirectory(spool)) {
            return "";
        }
        try (var files = Files.walk(spool)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                // names.json keeps the names on purpose (owner decision, 2026-12-04); no other file may
                if (Files.isRegularFile(p) && !p.getFileName().toString().equals("names.json")) {
                    b.append(Files.readString(p, StandardCharsets.UTF_8)).append('\n');
                }
            }
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
        return b.toString().replace("\\u003c", "<").replace("\\u003e", ">");
    }

    private static String stateText(Path dir) throws IOException {
        Path state = dir.resolve("game/playerengine/data/telemetry/state.json");
        return Files.isRegularFile(state) ? Files.readString(state, StandardCharsets.UTF_8) : "";
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static TestClock clock() {
        return new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
    }

    /** FakeEnv plus a real collector on a private context. */
    private static final class Env implements TelemetryRuntime.Env {
        final FakeEnv base;
        final LoggerContext ctx;
        @Nullable DiagnosticsCollector collector;
        /** When set: the clock of this run's crash-scan time limit (the scan itself is the production one). */
        @Nullable LongSupplier crashScanClock;
        /** The runtime of this run, when a helper keeps it for inspection after the run ended. */
        @Nullable TelemetryRuntime runtime;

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
            if (crashScanClock != null) {
                collector.crashScanClockForTest(crashScanClock);
            }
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
     * A join on this client's integrated server: its login and player-list hooks see the host first, as the host's
     * own login passes them before its client joins (T2).
     */
    private static void joinHost(TelemetryRuntime r, String serverKind) {
        DiagnosticsRuntimeSelfTest.hostLogin("TestPilot_9");
        r.onJoin(serverKind, "en_us", null, List.of());
        r.awaitIdle();
    }

    /** A join on a remote server (T2: from now on in this game no line is covered). */
    private static void joinRemote(TelemetryRuntime r) {
        r.onJoin("remote", "en_us", null, List.of());
        r.awaitIdle();
    }

    /** A player connects to this client's integrated server: what its two mixins call, in their order. */
    private static void guestLogin(String name) {
        DiagnosticsRuntimeSelfTest.hostLogin(name);
    }

    private static void quit(TelemetryRuntime r) {
        r.flushNow();
        r.onQuit("save_quit");
        r.awaitIdle();
    }

    /** Waits for the first drain and drains every capture again (the runtime owns the capture ids). */
    private static void settle(Env e) {
        try {
            if (e.collector != null) {
                e.collector.settleAllForTest();
            }
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    private static String extractOfOnlyBundle(StubReceiver rx) {
        List<Req> bundles = rx.requests("/v1/bundle");
        require(bundles.size() == 1, "one bundle: " + bundles.size());
        return DiagnosticsRuntimeSelfTest.memberText(bundles.get(0).body(), "log_extract.txt");
    }

    private static List<Req> crashBundles(StubReceiver rx) {
        List<Req> out = new ArrayList<>();
        for (Req q : rx.requests("/v1/bundle")) {
            if ("crash".equals(envelopeOf(q.body()).get("kind").getAsString())) {
                out.add(q);
            }
        }
        return out;
    }

    /**
     * This run's current game log: its start-up tag line, then one mod WARN written before any session (the run's log
     * prefix; the pre-attach read starts at the tag line, ZAR-676 R4-T1).
     */
    private static void writeCurrentLog(Path dir, Env run, String marker) {
        writeCurrentLogText(dir, tagLine(run) + "[22Nov2026 10:00:00.000] [main/WARN] [com.player2.playerengine.Boot/]: "
                + marker + " from the loading phase\n");
    }

    /** The start-up line with the run tag, as {@code PlayerEngineClient} logs it. */
    private static String tagLine(String tag) {
        return "[22Nov2026 10:00:00.000] [Render thread/INFO] [PlayerEngine/]: " + TelemetryRunTag.line(tag) + "\n";
    }

    private static String tagLine(Env run) {
        return tagLine(run.base.runTag);
    }

    /** A run's mod WARN lines on its own thread; they name a guest. */
    private static String runLines(String thread, String text) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            b.append("[22Nov2026 10:0").append(i % 10).append(":00.000] [").append(thread).append("/WARN] [")
                    .append(WORKER).append("/]: ").append(text).append(" SliceGuest31 waited at step ").append(i)
                    .append('\n');
        }
        return b.toString();
    }

    /**
     * True when a crash bundle's log member is the {@code prev_log_unavailable} marker and nothing else (after the
     * member's own {@code #~ TEL-FILE} header line, which the bundle writer puts first).
     */
    private static boolean isMarkerOnly(String member) {
        List<String> lines = new ArrayList<>();
        for (String l : member.split("\n")) {
            if (!l.isBlank() && !l.startsWith("#~ TEL-FILE ")) {
                lines.add(l);
            }
        }
        return lines.size() == 1
                && lines.get(0).startsWith(CutMarker.PREFIX + "kind=" + CutMarker.PREV_LOG_UNAVAILABLE);
    }

    /** Records every game log or crash report telemetry reads from now on (until the fault plan is cleared). */
    private static List<Path> observeReads() {
        List<Path> reads = new java.util.concurrent.CopyOnWriteArrayList<>();
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public void beforeRead(Path source) {
                reads.add(source);
            }
        });
        return reads;
    }

    /** True when none of {@code reads} is a game log: neither the current log nor any archive of one. */
    private static boolean noLogRead(List<Path> reads, Path dir) {
        Path logs = dir.resolve("game").resolve(GameLogLocator.LOGS_DIR_NAME);
        for (Path p : reads) {
            String name = p.getFileName().toString();
            if (p.startsWith(logs) || name.endsWith(".gz") || name.endsWith(".log")) {
                return false;
            }
        }
        return true;
    }

    /** Everything a bundle sent: its envelope and every member, as text. */
    private static String sentText(byte[] body) {
        JsonObject env = envelopeOf(body);
        StringBuilder b = new StringBuilder(env.toString());
        JsonArray members = env.getAsJsonArray("members");
        for (int i = 0; i < members.size(); i++) {
            b.append('\n').append(DiagnosticsRuntimeSelfTest.memberText(body,
                    members.get(i).getAsJsonObject().get("name").getAsString()));
        }
        return b.toString().replace("\\u003c", "<").replace("\\u003e", ">");
    }

    /** A count of a session bundle's summary ({@code diagnostics.<key>}). */
    private static long diagCount(byte[] body, String key) {
        String summary = DiagnosticsRuntimeSelfTest.memberText(body, "summary.json");
        return JsonParser.parseString(summary).getAsJsonObject().getAsJsonObject("diagnostics").get(key).getAsLong();
    }

    private static void writeCurrentLogText(Path dir, String text) {
        Path log = GameLogLocator.currentLogFile(dir.resolve("game"), null);
        try {
            Files.createDirectories(log.getParent());
            Files.writeString(log, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A crash report whose exception type and top frame make it a distinct crash (its own content hash); its system
     * details carry {@code tags} as that JVM's {@code SystemReportRunTagMixin} writes them (none: a crash before
     * PlayerEngine started).
     */
    private static void writeCrash(Path dir, String name, Instant at, String type, String frame, List<String> tags)
            throws IOException {
        StringBuilder details = new StringBuilder();
        for (String tag : tags) {
            details.append('\t').append(TelemetryRunTag.line(tag)).append('\n');
        }
        writeReport(dir, name, at, reportHead(type, frame) + "-- System Details --\nDetails:\n\tMinecraft Version: 1.21.1\n"
                + details + "\tJava Version: 21.0.4, Eclipse Adoptium\n");
    }

    /**
     * A crash report larger than the reducer's read cap ({@code totalBytes}): the reducer reads only its first MiB and
     * its last 512 KiB. {@code headTag} (or none) stands in that first MiB, {@code middleTag} (or none) in the middle the
     * reducer skips; the whole-file ownership scan (ZAR-676 R4-T1) reads both.
     */
    private static void writeBigCrash(Path dir, String name, Instant at, String type, String frame,
                                      @Nullable String headTag, @Nullable String middleTag, long totalBytes)
            throws IOException {
        StringBuilder b = new StringBuilder(reportHead(type, frame));
        b.append("-- Block entity being ticked --\nDetails:\n");
        if (headTag != null) {
            b.append('\t').append(TelemetryRunTag.line(headTag)).append('\n');
        }
        while (b.length() < totalBytes / 2) { // the system details start in the middle
            b.append("\tFiller detail: ").append(b.length()).append(" of the block entity being ticked\n");
        }
        b.append("-- System Details --\nDetails:\n\tMinecraft Version: 1.21.1\n");
        if (middleTag != null) {
            b.append('\t').append(TelemetryRunTag.line(middleTag)).append('\n');
        }
        b.append("\tFabric Mods:\n");
        int i = 0;
        while (b.length() < totalBytes) {
            b.append("\t\tfillermod").append(i).append(": Filler Mod ").append(i++).append(" 1.0.0\n");
        }
        writeReport(dir, name, at, b.toString());
    }

    private static String reportHead(String type, String frame) {
        return String.join("\n",
                "---- Minecraft Crash Report ----",
                "// Who set us up the TNT?",
                "",
                "Time: 2026-11-22 10:05:00",
                "Description: Ticking player CrashGuest42",
                "",
                type + ": Trade with CrashGuest42 failed",
                "\tat " + frame,
                "\tat net.minecraft.server.MinecraftServer.tickServer(MinecraftServer.java:900)",
                "",
                "",
                "A detailed walkthrough of the error, its code path and all known details is as follows:",
                "---------------------------------------------------------------------------------------",
                "",
                "-- Head --",
                "Thread: Server thread",
                "Stacktrace:",
                "\tat " + frame,
                "",
                "-- Affected level --",
                "Details:",
                "\tAll players: 2 total; [ServerPlayer['TestPilot_9'/1], ServerPlayer['CrashGuest42'/2]]",
                "\tLevel dimension: minecraft:overworld",
                "\tLevel name: CrashGuest42 world",
                "\tWeather note: CrashGuest42 made it rain",
                "") + "\n";
    }

    private static void writeReport(Path dir, String name, Instant at, String report) throws IOException {
        Path crashes = CrashReportLocator.crashDir(dir.resolve("game"));
        Files.createDirectories(crashes);
        Path p = crashes.resolve(name);
        Files.writeString(p, report, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(p, FileTime.from(at));
    }

    /** One run's part of a game log: its start-up tag line, then its mod WARN lines on its own thread. */
    private record Segment(String tag, String thread) {
    }

    /**
     * A rolled game log as the next game start makes it ({@code <date>-<n>.log.gz}): {@code leadBytes} of loading-phase
     * lines first, then each segment (a run that wrote to this log). The WARN lines name a guest. Since ZAR-676 R4-T1
     * no archive is read; the tests write them to show that.
     */
    private static void writeRolledLog(Path dir, int n, Instant rolledAt, int leadBytes, Segment... segments)
            throws IOException {
        StringBuilder b = new StringBuilder();
        while (b.length() < leadBytes) {
            b.append("[22Nov2026 09:59:00.000] [Lead-thread/WARN] [").append(WORKER)
                    .append("/]: a long loading phase, line ").append(b.length()).append('\n');
        }
        for (Segment s : segments) {
            b.append(tagLine(s.tag())).append(runLines(s.thread(), "segment"));
        }
        writeRolledLogText(dir, n, rolledAt, b.toString());
    }

    /** A rolled game log ({@code 2026-11-22-<n>.log.gz} in the logs folder) holding {@code text}. */
    private static void writeRolledLogText(Path dir, int n, Instant rolledAt, String text) throws IOException {
        Path logs = dir.resolve("game").resolve(GameLogLocator.LOGS_DIR_NAME);
        Files.createDirectories(logs);
        Path rolled = logs.resolve("2026-11-22-" + n + ".log.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(rolled))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        Files.setLastModifiedTime(rolled, FileTime.from(rolledAt));
    }
}
