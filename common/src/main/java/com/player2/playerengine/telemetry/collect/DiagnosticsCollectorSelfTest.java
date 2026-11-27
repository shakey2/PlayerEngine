package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import org.apache.logging.log4j.core.LoggerContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.ACCOUNT_NAME;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.ACCOUNT_UUID;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.anyLineContains;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.lines;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.metric;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * The {@link DiagnosticsCollector} facade (frozen interface 8): attach and detach leave the logging configuration as
 * found and nothing is attached by construction; a session's log extract, counts and events; the compressed cap; the
 * spool of a session that ended by a crash; discard removes only this class's files; the pre-attach read happens only
 * when consent predates the run, and reads only this run's part of the log (from its tag line, ZAR-676 R4-T1); the
 * tail-reader fallback; the crash scan (ownership by a whole-file scan for the run tag, de-duplication, no earlier
 * run's log file read at all: the {@code prev_log_unavailable} marker when no session spool exists); and every
 * event's properties against the frozen contract.
 */
public final class DiagnosticsCollectorSelfTest {

    private static final int CAP = 256 * 1024;

    private DiagnosticsCollectorSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("DiagnosticsCollectorSelfTest: PASS");
    }

    public static void run() {
        Path dir = TelemetrySelfTestSupport.tempDir("diag");
        try {
            sessionFlow(dir.resolve("s1"));
            compressedCap(dir.resolve("s2"));
            recoveryAfterCrash(dir.resolve("s3"));
            discard(dir.resolve("s4"));
            noResurrectionAfterWipe(dir.resolve("s4b"));
            preAttachOnlyWhenConsentPredatesRun(dir.resolve("s5"));
            tailReaderFallback(dir.resolve("s6"));
            crashScan(dir.resolve("s7"));
            eventShapesAgainstContract();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static DiagnosticsCollector collector(Path root, LoggerContext ctx) {
        return DiagnosticsCollector.createForTest(root.resolve("game"), root.resolve("spool"),
                () -> new DiagnosticsCollector.AccountFacts(ACCOUNT_UUID, ACCOUNT_NAME), () -> ctx);
    }

    /** The runtime creates {@code spool/<session_id>/} and its {@code session.json} before the collector writes. */
    private static UUID openSession(Path root) throws IOException {
        UUID id = UUID.randomUUID();
        Path folder = root.resolve("spool").resolve(id.toString());
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("session.json"), "{\"runtime\":\"file\"}", StandardCharsets.UTF_8);
        return id;
    }

    private static List<String> text(DiagnosticsMembers m) {
        return lines(m.logExtractMember());
    }

    private static List<String> appenders(LoggerContext ctx) {
        return List.copyOf(new java.util.TreeSet<>(ctx.getConfiguration().getRootLogger().getAppenders().keySet()));
    }

    // ------------------------------------------------------------------ a normal session

    private static void sessionFlow(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-session");
        try {
            DiagnosticsCollector dc = collector(root, ctx);
            List<String> before = appenders(ctx);
            UUID id = openSession(root);
            require(appenders(ctx).equals(before), "creating the collector attaches nothing");
            LogCaptureState state = dc.attach(id);
            require(state == LogCaptureState.APPENDER && appenders(ctx).contains(TelemetryLogTap.APPENDER_NAME),
                    "attach adds the appender: " + state);

            org.apache.logging.log4j.Logger mod = ctx.getLogger("com.player2.playerengine.tasks.Worker");
            org.apache.logging.log4j.Logger other = ctx.getLogger("othermod.Core");
            mod.info("worker started for " + ACCOUNT_NAME + " with preview=\"MARKER_TYPED_TEXT\"");
            for (int i = 0; i < 3; i++) {
                mod.warn("slow step " + i + " took longer than expected");
            }
            for (int i = 0; i < 5; i++) {
                mod.error("task failed", new IllegalStateException("message that must not be kept " + ACCOUNT_NAME));
            }
            other.error("unrelated mixin problem");
            ctx.getLogger("net.minecraft.client.gui.components.ChatComponent").warn("[CHAT] <" + ACCOUNT_NAME + "> hi MARKER_CHAT");
            ctx.getLogger("net.minecraft.world.level.Level").info("vanilla chatter MARKER_VANILLA");
            dc.drainNowForTest(id);

            int rejectedBefore = DiagnosticsCollector.REJECTED_EVENTS.get();
            DiagnosticsMembers m = dc.finishSession(id, CAP);
            List<String> out = text(m);
            require(appenders(ctx).equals(before), "finishing a session removes the appender: " + appenders(ctx));
            require(anyLineContains(out, "worker started for <player> with preview=<redacted len=")
                            && anyLineContains(out, "slow step 2") && anyLineContains(out, "task failed")
                            && anyLineContains(out, "unrelated mixin problem")
                            && anyLineContains(out, "Exception: java.lang.IllegalStateException"),
                    "the extract holds the mod lines, the error with its reduced stack and the unrelated error: " + out);
            String all = String.join("\n", out);
            for (String bad : new String[] {"MARKER_", ACCOUNT_NAME, "must not be kept", "chatter"}) {
                require(!all.contains(bad), "the extract must not hold <" + bad + ">: " + all);
            }
            JsonObject c = m.counts();
            require(c.get("mod_warn_n").getAsInt() == 3 && c.get("mod_error_n").getAsInt() == 5
                            && c.get("unrelated_error_n").getAsInt() == 1 && c.get("redacted_n").getAsInt() > 0
                            && !c.get("log_cut").getAsBoolean() && c.get("log_lines_selected").getAsInt() > 0
                            && c.get("crash_n").getAsInt() == 0 && c.get("crash_dupes_n").getAsInt() == 0,
                    "counts: " + c);
            JsonArray top = c.getAsJsonArray("top_fingerprints");
            require(top.size() >= 1 && top.get(0).getAsJsonObject().get("n").getAsInt() == 5
                            && top.get(0).getAsJsonObject().get("fp").getAsString().matches("[0-9a-f]{16}"),
                    "the most frequent fingerprint leads: " + top);
            require(c.getAsJsonObject("extract_summary").getAsJsonObject("bounds") != null, "the summary reports the bounds used");
            require(LogExtractBuilder.gzipSize(m.logExtractMember()) <= CAP, "within the compressed cap");
            Path folder = root.resolve("spool").resolve(id.toString());
            require(Files.isRegularFile(folder.resolve("session.json")) && Files.isRegularFile(folder.resolve(LogSpool.HEAD_NAME)),
                    "finishSession leaves the spool for the runtime to delete");

            boolean accepted = DiagnosticsCollector.REJECTED_EVENTS.get() == rejectedBefore;
            if (accepted) {
                require(m.events().size() == 2 && m.events().get(0).event().equals("log_error_summary")
                                && m.events().get(1).event().equals("$exception"),
                        "log_error_summary and one handled $exception: " + m.events());
                for (CandidateEvent e : m.events()) {
                    require(TelemetryContractCheck.validateEvent(e.event(), e.properties()).isEmpty(),
                            e.event() + " conforms to the contract: " + TelemetryContractCheck.validateEvent(e.event(), e.properties()));
                }
                JsonObject handled = m.events().get(1).properties();
                require(!handled.toString().contains("must not be kept")
                                && handled.getAsJsonArray("$exception_list").get(0).getAsJsonObject().getAsJsonObject("mechanism")
                                .get("handled").getAsBoolean(), "handled exception without the exception message");
            } else {
                metric("NOTE: CandidateEvent (record package) refuses log_error_summary / $exception, so finishSession returns no events yet");
            }
            metric("facade session: " + out.size() + " extract lines, counts " + c.get("mod_warn_n") + " warn / " + c.get("mod_error_n")
                    + " error, events " + m.events().size());
        } finally {
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ the compressed cap

    private static void compressedCap(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-cap");
        try {
            DiagnosticsCollector dc = collector(root, ctx);
            UUID id = openSession(root);
            dc.attach(id);
            Random rnd = new Random(7);
            org.apache.logging.log4j.Logger mod = ctx.getLogger("com.player2.playerengine.noise.Noisy");
            String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
            for (int i = 0; i < 3_000; i++) {
                StringBuilder b = new StringBuilder("noise ");
                for (int k = 0; k < 90; k++) {
                    b.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
                    if (k % 9 == 8) {
                        b.append(' ');
                    }
                }
                mod.warn(b.toString());
                if (i % 200 == 0) {
                    dc.drainNowForTest(id);
                }
            }
            dc.drainNowForTest(id);
            int cap = 24 * 1024;
            DiagnosticsMembers m = dc.finishSession(id, cap);
            long gz = LogExtractBuilder.gzipSize(m.logExtractMember());
            require(gz <= cap - LogExtractBuilder.COMPRESSED_MARGIN, "gzip form " + gz + " within the cap " + cap);
            List<String> out = text(m);
            require(anyLineContains(out, "kind=bundle_cap") && out.get(0).contains("noise") && m.counts().get("log_cut").getAsBoolean(),
                    "the cut is marked, the head is kept, log_cut is true");
            JsonObject summary = m.counts().getAsJsonObject("extract_summary");
            require(summary.get("passes").getAsInt() > 1 && summary.get("compressed_bytes").getAsLong() == gz,
                    "the extract was rebuilt under a lower expanded cap: " + summary);
            metric("facade compressed cap: " + gz + " bytes gzip for a " + cap + "-byte cap in " + summary.get("passes") + " passes, "
                    + m.logExtractMember().length + " bytes expanded");
        } finally {
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ a crash of the session itself

    private static void recoveryAfterCrash(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-recover");
        DiagnosticsCollector first = collector(root, ctx);
        try {
            UUID id = openSession(root);
            first.attach(id);
            org.apache.logging.log4j.Logger mod = ctx.getLogger("com.player2.playerengine.tasks.Worker");
            for (int i = 0; i < 4; i++) {
                mod.error("late failure", new IllegalArgumentException("x"));
            }
            mod.warn("a warning before the crash");
            // drained and its counts persisted (the periodic task writes the state only every 5 ticks, and its first
            // tick may run between the lines above)
            first.drainAndPersistForTest(id);
            // The JVM dies here: a new process finishes the session from the files alone.
            DiagnosticsCollector second = collector(root, TelemetrySelfTestSupport.privateContext("telemetry-diag-recover-2"));
            DiagnosticsMembers m = second.finishSession(id, CAP);
            require(anyLineContains(text(m), "late failure") && anyLineContains(text(m), "a warning before the crash"),
                    "the recovered extract holds what was flushed: " + text(m));
            require(m.counts().get("mod_error_n").getAsInt() == 4 && m.counts().get("mod_warn_n").getAsInt() == 1
                            && m.counts().get("redacted_n").getAsInt() >= 0,
                    "the counts were restored from the state file: " + m.counts());
            require(m.counts().getAsJsonArray("top_fingerprints").size() >= 1, "fingerprints restored");
            // A session with no spool at all finishes empty, without failing.
            DiagnosticsMembers none = second.finishSession(UUID.randomUUID(), CAP);
            require(none.logExtractMember().length == 0 && none.events().isEmpty(), "an unknown session finishes empty");
            metric("facade recovery: extract and counts rebuilt from spool + state file after a simulated JVM death");
        } finally {
            first.detach();
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ discard

    private static void discard(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-discard");
        try {
            DiagnosticsCollector dc = collector(root, ctx);
            List<String> before = appenders(ctx);
            UUID id = openSession(root);
            dc.attach(id);
            ctx.getLogger("com.player2.playerengine.tasks.Worker").warn("to be discarded");
            dc.drainNowForTest(id);
            Path folder = root.resolve("spool").resolve(id.toString());
            Files.writeString(folder.resolve("records.jsonl"), "runtime file", StandardCharsets.UTF_8);
            require(Files.isRegularFile(folder.resolve(LogSpool.HEAD_NAME)) && Files.isRegularFile(folder.resolve(DiagnosticsCollector.STATE_FILE)),
                    "the spool and the state file exist before the discard");
            dc.discardSession(id);
            dc.discardSession(id);
            try (var files = Files.list(folder)) {
                List<String> left = files.map(p -> p.getFileName().toString()).sorted().toList();
                require(left.equals(List.of("records.jsonl", "session.json")),
                        "only this class's files are removed, the runtime's stay: " + left);
            }
            require(appenders(ctx).equals(before), "discard detaches the appender");
            DiagnosticsMembers after = dc.finishSession(id, CAP);
            require(after.logExtractMember().length == 0, "nothing is left to extract");
            metric("facade discard: log.spool*, log.stats.json removed; session.json and the runtime's files untouched");
        } finally {
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ a wipe by the runtime

    private static void noResurrectionAfterWipe(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-wipe");
        try {
            DiagnosticsCollector dc = collector(root, ctx);
            UUID id = openSession(root);
            dc.attach(id);
            Path folder = root.resolve("spool").resolve(id.toString());
            ctx.getLogger("com.player2.playerengine.tasks.Worker").warn("first");
            dc.drainNowForTest(id);
            TelemetrySelfTestSupport.deleteTree(folder);
            ctx.getLogger("com.player2.playerengine.tasks.Worker").warn("second after the wipe");
            dc.drainNowForTest(id);
            dc.detach();
            dc.finishSession(id, CAP);
            require(!Files.exists(folder), "the collector never recreates a spool folder the runtime removed");
            metric("facade wipe: nothing is resurrected after the runtime removes the spool folder");
        } finally {
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ consent never reaches back

    private static void preAttachOnlyWhenConsentPredatesRun(Path root) throws Exception {
        Path logFile = GameLogLocator.currentLogFile(root.resolve("game"), null);
        Files.createDirectories(logFile.getParent());
        // an earlier run wrote into the same file (no roll at this run's start); this run's part starts at its tag line
        Files.writeString(logFile, "[22Nov2026 09:00:00.000] [main/WARN] [com.player2.playerengine.Boot/]: EARLIER_RUN_MARKER\n"
                        + "[22Nov2026 10:00:00.000] [Render thread/INFO] [PlayerEngine/]: "
                        + TelemetryRunTag.line(TelemetryRunTag.current()) + "\n"
                        + "[22Nov2026 10:00:00.000] [main/WARN] [com.player2.playerengine.Boot/]: BEFORE_ATTACH_MARKER from the loading phase\n",
                StandardCharsets.UTF_8);
        for (boolean predates : new boolean[] {false, true}) {
            LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-pre-" + predates);
            try {
                Path sub = root.resolve(predates ? "yes" : "no");
                DiagnosticsCollector dc = DiagnosticsCollector.createForTest(root.resolve("game"), sub.resolve("spool"),
                        () -> new DiagnosticsCollector.AccountFacts(ACCOUNT_UUID, ACCOUNT_NAME), () -> ctx);
                UUID id = UUID.randomUUID();
                Files.createDirectories(sub.resolve("spool").resolve(id.toString()));
                dc.attach(id, predates);
                dc.waitForPreAttachForTest(id);
                ctx.getLogger("com.player2.playerengine.tasks.Worker").warn("after attach line");
                dc.drainNowForTest(id);
                List<String> out = text(dc.finishSession(id, CAP));
                require(anyLineContains(out, "after attach line"), "the live line is captured");
                require(anyLineContains(out, "BEFORE_ATTACH_MARKER") == predates,
                        "the log from before the attach is read only when consent predates the run (predates=" + predates + "): " + out);
                require(!anyLineContains(out, "EARLIER_RUN_MARKER") && !anyLineContains(out, TelemetryRunTag.MARKER),
                        "nothing before this run's tag line, and not the tag line itself: " + out);
            } finally {
                ctx.stop();
            }
        }
        metric("facade pre-attach: the old log is read only when Diagnostics was already on before this run");
    }

    // ------------------------------------------------------------------ fallback

    private static void tailReaderFallback(Path root) throws Exception {
        LoggerContext ctx = TelemetrySelfTestSupport.privateContext("telemetry-diag-tail");
        try {
            DiagnosticsCollector dc = collector(root, ctx).forceTailReaderForTest();
            UUID none = UUID.randomUUID();
            require(dc.attach(none) == LogCaptureState.UNAVAILABLE, "no appender and no log file: unavailable");
            Path logFile = GameLogLocator.currentLogFile(root.resolve("game"), null);
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, "[22Nov2026 10:00:00.000] [main/WARN] [com.player2.playerengine.Boot/]: OLD_LINE_NOT_READ\n", StandardCharsets.UTF_8);
            UUID id = openSession(root);
            require(dc.attach(id) == LogCaptureState.TAIL_READER, "the tail reader takes over when Log4j core cannot be used");
            Files.writeString(logFile, "[22Nov2026 10:05:00.000] [Server thread/WARN] [com.player2.playerengine.tasks.Worker/]: appended after attach\n",
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            Thread.sleep(300);
            dc.drainNowForTest(id);
            List<String> out = text(dc.finishSession(id, CAP));
            require(anyLineContains(out, "appended after attach") && !anyLineContains(out, "OLD_LINE_NOT_READ"),
                    "only bytes appended since the session opened are read: " + out);
            metric("facade fallback: tail reader used when the appender cannot be attached; unavailable without a log file");
        } finally {
            ctx.stop();
        }
    }

    // ------------------------------------------------------------------ crashes

    private static void crashScan(Path root) throws Exception {
        Path game = root.resolve("game");
        Path spool = root.resolve("spool");
        Path crashes = CrashReportLocator.crashDir(game);
        Files.createDirectories(crashes);
        long start = 1_900_000_000_000L;
        long lastAlive = start - 3_600_000;
        String tagA = TelemetryRunTag.newTag(); // the crashed run's own tag, as its state.json records it (ZAR-673 T1)
        String tagB = TelemetryRunTag.newTag(); // a later run's, never recorded
        String server = TelemetrySelfTestSupport.fixture("crash-integrated-server.txt");
        Path a = crashes.resolve("crash-2026-11-22_10.00.00-server.txt");
        Path b = crashes.resolve("crash-2026-11-22_10.00.01-client.txt");
        Files.writeString(a, tagged(server, tagA), StandardCharsets.UTF_8);
        Files.writeString(b, tagged(server.replace("1234567 bytes", "7654321 bytes"), tagA), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(a, FileTime.fromMillis(start - 600_000));
        Files.setLastModifiedTime(b, FileTime.fromMillis(start - 599_000));
        DiagnosticsCollector dc = DiagnosticsCollector.createForTest(game, spool,
                () -> new DiagnosticsCollector.AccountFacts(ACCOUNT_UUID, ACCOUNT_NAME), () -> null);

        require(dc.scanCrashes(null, Instant.ofEpochMilli(start), tagA).isEmpty(), "no last_alive_at: nothing is scanned");
        require(dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), null).isEmpty(),
                "no authorized run tag: no report can be shown to be the run's own");
        // the tag proves the reports. No earlier run's log is read (ZAR-676 R4-T1), not even an archive that carries the
        // run's tag alone, nor the current log: the bundle says so (prev_log_unavailable), and no log file is opened
        Path logs = game.resolve(GameLogLocator.LOGS_DIR_NAME);
        Files.createDirectories(logs);
        writeArchive(logs.resolve("2026-11-22-1.log.gz"), start - 5_000, tagA);
        Files.writeString(GameLogLocator.currentLogFile(game, null), "[22Nov2026 10:00:00.000] [Render thread/INFO] "
                + "[PlayerEngine/]: " + TelemetryRunTag.line(tagA) + "\n[22Nov2026 10:00:01.000] [main/WARN] "
                + "[com.player2.playerengine.Boot/]: CURRENT_LOG_LINE\n", StandardCharsets.UTF_8);
        int rejectedBefore = DiagnosticsCollector.REJECTED_EVENTS.get();
        List<Path> reads = new java.util.concurrent.CopyOnWriteArrayList<>();
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public void beforeRead(Path source) {
                reads.add(source);
            }
        });
        List<CrashFinding> found;
        try {
            found = dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA);
        } finally {
            TelemetryFaults.clearForSelfTest();
        }
        require(found.size() == 1, "server + client copy of one tagged crash: one finding: " + found.size());
        require(!reads.isEmpty() && reads.stream().allMatch(p -> p.startsWith(crashes)),
                "the scan reads crash reports only, never a log file: " + reads);
        CrashFinding f = found.get(0);
        String report = new String(f.crashMember(), StandardCharsets.UTF_8);
        // the crashed run's player names are not known now: free text is removed, types and frames stay (ZAR-656 R3)
        require(f.contentHash().matches("[0-9a-f]{64}") && report.contains("Description: " + NameGuard.REMOVED)
                        && report.contains("java.lang.IllegalStateException") && !report.contains("Companion tick failed")
                        && report.contains("at com.player2.playerengine.tasks.ExampleTask.tick")
                        && !report.contains("TestPilot") && !report.contains("Lina")
                        && !report.contains(TelemetryRunTag.MARKER) && !report.contains(tagA)
                        && f.counts().get("crash_dupes_n").getAsInt() == 1
                        && f.counts().get("crash_kind").getAsString().equals("integrated_server"),
                "finding: " + f.counts() + "\n" + report);
        List<String> member = lines(f.logSliceMember());
        require(member.size() == 1 && member.get(0).startsWith(CutMarker.PREFIX + "kind=prev_log_unavailable")
                        && dc.lastCrashExcludedForTest() == 0,
                "no spool: the bundle's log member is the prev_log_unavailable marker alone: " + member);
        boolean accepted = DiagnosticsCollector.REJECTED_EVENTS.get() == rejectedBefore;
        if (accepted) {
            CandidateEvent ev = f.exceptionEvent();
            require(ev != null && ev.event().equals("$exception") && ev.properties().get("crash_kind").getAsString().equals("integrated_server")
                            && TelemetryContractCheck.validateEvent("$exception", ev.properties()).isEmpty(),
                    "crash $exception conforms to the contract: " + (ev == null ? null : TelemetryContractCheck.validateEvent("$exception", ev.properties())));
        } else {
            require(f.exceptionEvent() == null, "a refused event is omitted, not faked");
            metric("NOTE: CandidateEvent (record package) refuses the crash $exception event, so CrashFinding.exceptionEvent is null yet");
        }

        // A recovered session reports the crash counts of this run's scan.
        UUID sid = UUID.randomUUID();
        Path sessionFolder = spool.resolve(sid.toString());
        Files.createDirectories(sessionFolder);
        try (LogSpool s = new LogSpool(sessionFolder)) {
            s.write('2', 1, "[10:00:00.000] [main/WARN] [com.player2.playerengine.X]: before the crash", -1);
        }
        // With a session spool present the crash bundle does not carry a slice (the recovered bundle has the extract).
        List<CrashFinding> withSpool = dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA);
        require(withSpool.size() == 1 && withSpool.get(0).logSliceMember() == null, "the crashed session's spool carries the log: no slice");
        DiagnosticsMembers rec = dc.finishSession(sid, CAP);
        require(rec.counts().get("crash_n").getAsInt() == 1 && rec.counts().get("crash_dupes_n").getAsInt() == 1
                        && anyLineContains(text(rec), "before the crash"),
                "the recovered session reports this scan's crash counts: " + rec.counts());

        // Reports that are not the authorized run's own (ZAR-673 T1): untagged (a crash before PlayerEngine started),
        // another run's tag, two different tags in one file. Each is excluded before the copies are grouped: no
        // finding, no duplicate, no crash count; only the local exclusion count.
        Files.writeString(a, server, StandardCharsets.UTF_8);
        Files.writeString(b, tagged(server.replace("1234567 bytes", "7654321 bytes"), tagB), StandardCharsets.UTF_8);
        Path c = crashes.resolve("crash-2026-11-22_10.00.02-client.txt");
        Files.writeString(c, tagged(tagged(server, tagA), tagB), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(a, FileTime.fromMillis(start - 600_000));
        Files.setLastModifiedTime(b, FileTime.fromMillis(start - 599_000));
        Files.setLastModifiedTime(c, FileTime.fromMillis(start - 598_000));
        require(dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA).isEmpty()
                        && dc.lastCrashExcludedForTest() == 3,
                "untagged, foreign-tagged and double-tagged reports are excluded: " + dc.lastCrashExcludedForTest());
        // the same tag twice is still one run's report (one distinct tag)
        Files.writeString(c, tagged(tagged(server, tagA), tagA), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(c, FileTime.fromMillis(start - 598_000));
        require(dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA).size() == 1
                        && dc.lastCrashExcludedForTest() == 2,
                "a report that repeats its own tag is kept: " + dc.lastCrashExcludedForTest());

        // ZAR-676 R4-T1: the whole file must prove its owner, whatever the reducer's read caps. (1) 6 MiB, the authorized
        // tag in the first MiB and another run's in the middle the reducer skips: excluded. (2) 6 MiB whose only tag,
        // the authorized one, stands in that middle: kept, the scan read it (the reducer reads head and tail). (3) Over
        // 16 MiB with the authorized tag alone: excluded, its end is never reached.
        writeBigReport(a, server.replace("java.lang.IllegalStateException", "java.lang.ArithmeticException"), tagA, tagB,
                6L << 20, start - 600_000);
        writeBigReport(b, server.replace("java.lang.IllegalStateException", "java.lang.NegativeArraySizeException"), null,
                tagA, 6L << 20, start - 599_000);
        writeBigReport(c, server.replace("java.lang.IllegalStateException", "java.lang.UnsupportedOperationException"),
                tagA, null, 17L << 20, start - 598_000);
        found = dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA);
        String kept = found.size() == 1 ? new String(found.get(0).crashMember(), StandardCharsets.UTF_8) : "";
        require(found.size() == 1 && kept.contains("java.lang.NegativeArraySizeException")
                        && kept.contains("kind=read_budget") && !kept.contains(TelemetryRunTag.MARKER)
                        && found.get(0).counts().get("read_capped").getAsBoolean()
                        && found.get(0).counts().get("crash_n").getAsInt() == 1
                        && found.get(0).counts().get("crash_dupes_n").getAsInt() == 0
                        && dc.lastCrashExcludedForTest() == 2,
                "only the report whose whole file carries the authorized tag alone is kept: " + found.size() + ", excluded "
                        + dc.lastCrashExcludedForTest());
        // (4) A read error part-way through a report: excluded. (5) The crash scan's 20 s limit passes: excluded.
        Files.delete(c);
        Files.writeString(a, tagged(server, tagA), StandardCharsets.UTF_8);
        Files.writeString(b, tagged(server.replace("java.lang.IllegalStateException", "java.lang.ArithmeticException"),
                tagA), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(a, FileTime.fromMillis(start - 600_000));
        Files.setLastModifiedTime(b, FileTime.fromMillis(start - 599_000));
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public boolean failRead(Path source) {
                return source.equals(a);
            }
        });
        try {
            found = dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA);
        } finally {
            TelemetryFaults.clearForSelfTest();
        }
        require(found.size() == 1 && new String(found.get(0).crashMember(), StandardCharsets.UTF_8)
                        .contains("java.lang.ArithmeticException") && dc.lastCrashExcludedForTest() == 1,
                "a report the scan could not read to its end is excluded: " + dc.lastCrashExcludedForTest());
        java.util.concurrent.atomic.AtomicInteger clockCalls = new java.util.concurrent.atomic.AtomicInteger();
        dc.crashScanClockForTest(() -> clockCalls.incrementAndGet() == 1 ? 0 : 30_000_000_000L);
        try {
            found = dc.scanCrashes(Instant.ofEpochMilli(lastAlive), Instant.ofEpochMilli(start), tagA);
        } finally {
            dc.crashScanClockForTest(System::nanoTime);
        }
        require(found.isEmpty() && dc.lastCrashExcludedForTest() == 2,
                "after the time limit no scan completes: everything excluded: " + dc.lastCrashExcludedForTest());
        metric("facade crash scan: proven by a whole-file scan for the run tag; pair -> 1 finding (crash_dupes_n=1); "
                + "untagged/foreign/double tag, a tag in the unread middle, over 16 MiB, a read error and the time limit "
                + "excluded; no log file read (prev_log_unavailable)");
    }

    /** A crash report as the run tagged {@code tag} writes it: its system details carry the tag (ZAR-673 T1). */
    private static String tagged(String report, String tag) {
        return report + (report.endsWith("\n") ? "" : "\n") + "\t" + TelemetryRunTag.line(tag) + "\n";
    }

    /**
     * A report over the reducer's 4 MiB read cap ({@code totalBytes}): {@code headTag} (or none) right after the
     * report's own text, inside the first MiB the reducer reads; {@code middleTag} (or none) in the middle it skips.
     */
    private static void writeBigReport(Path p, String report, String headTag, String middleTag, long totalBytes,
                                       long mtimeMillis) throws IOException {
        try (java.io.OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(p), 1 << 16)) {
            byte[] head = (headTag == null ? report : tagged(report, headTag)).getBytes(StandardCharsets.UTF_8);
            out.write(head);
            byte[] filler = "\tFiller Detail: a long system detail of a big modpack\n".repeat(1024)
                    .getBytes(StandardCharsets.UTF_8);
            long written = head.length;
            boolean placed = middleTag == null;
            while (written < totalBytes) {
                if (!placed && written >= totalBytes / 2) {
                    byte[] t = ("\t" + TelemetryRunTag.line(middleTag) + "\n").getBytes(StandardCharsets.UTF_8);
                    out.write(t);
                    written += t.length;
                    placed = true;
                }
                out.write(filler);
                written += filler.length;
            }
        }
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtimeMillis));
    }

    /** An archived game log whose start-up lines carry {@code tags}, then ordinary selected lines (never read now). */
    private static void writeArchive(Path rolled, long mtimeMillis, String... tags) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String tag : tags) {
            b.append("[22Nov2026 10:00:00.000] [Render thread/INFO] [PlayerEngine/]: ").append(TelemetryRunTag.line(tag))
                    .append('\n');
        }
        b.append(new String(TelemetrySelfTestSupport.textBlocks(true, 1, 1 << 20)[0], StandardCharsets.UTF_8));
        try (java.io.OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(rolled))) {
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
        Files.setLastModifiedTime(rolled, FileTime.fromMillis(mtimeMillis));
    }

    // ------------------------------------------------------------------ event shapes against the contract

    private static void eventShapesAgainstContract() {
        // Built from the same code paths as the facade, whatever the record package accepts.
        ErrorFingerprints fp = new ErrorFingerprints();
        List<String> lines = List.of("Exception: java.lang.IllegalStateException",
                "    at com.player2.playerengine.tasks.A.run(A.java:12)", "    at net.minecraft.server.Main.tick(Main.java:9)",
                "Caused by: java.lang.NullPointerException", "    at com.player2.playerengine.tasks.B.call(B.java:30)");
        for (int i = 0; i < 3; i++) {
            ErrorFingerprints.Entry e = fp.note("com.player2.playerengine.tasks.A", LogSelector.ERROR, "failed #", lines);
            if (fp.wantsData(e, LogSelector.ERROR, lines)) {
                fp.setData(e, lines, "task failed in <home>");
            }
        }
        LogSelector.Stats st = new LogSelector.Stats();
        st.modErrorN = 3;
        st.modWarnN = 2;
        JsonObject summary = DiagnosticsCollector.logErrorSummaryProperties(st, fp, true);
        List<String> errors = TelemetryContractCheck.validateEvent("log_error_summary", summary);
        require(errors.isEmpty(), "log_error_summary: " + errors);
        JsonObject handled = ExceptionData.eventProperties(fp.bestHandled().chain, true, null);
        errors = TelemetryContractCheck.validateEvent("$exception", handled);
        require(errors.isEmpty(), "handled $exception: " + errors);
        require(handled.getAsJsonArray("$exception_list").size() == 2 && handled.get("$exception_fingerprint").getAsString().length() == 16,
                "one exception and one cause");
        // A crash chain from the reducer.
        CrashReportReducer.Reduced r = CrashReportReducer.reduceLines("crash-x-server.txt", 1L,
                List.of(TelemetrySelfTestSupport.fixture("crash-integrated-server.txt").split("\n")), TelemetrySelfTestSupport.scrubber());
        require(r.exceptions.size() == 2, "the exception and its cause: " + r.exceptions.size());
        JsonObject crash = ExceptionData.eventProperties(r.exceptions, false, r.crashKind);
        errors = TelemetryContractCheck.validateEvent("$exception", crash);
        require(errors.isEmpty(), "crash $exception: " + errors);
        require(!crash.toString().contains("TestPilot") && !crash.toString().contains("192.168"), "crash values are scrubbed");
        // The checker itself rejects a bad shape.
        JsonObject bad = handled.deepCopy();
        bad.addProperty("$exception_fingerprint", "NOT-HEX");
        require(!TelemetryContractCheck.validateEvent("$exception", bad).isEmpty(), "the contract check catches a bad fingerprint");
        metric("event shapes: log_error_summary, handled and crash $exception conform to events-allowlist.json");
    }
}
