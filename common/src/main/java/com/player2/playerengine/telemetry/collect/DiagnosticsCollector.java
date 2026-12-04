package com.player2.playerengine.telemetry.collect;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import org.apache.logging.log4j.core.LoggerContext;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The facade the telemetry runtime calls for Diagnostics (frozen interface 8 of the plan's lane map; plan sections 6.2
 * to 6.6). It owns the log capture of one session and the next-start crash scan, and nothing here attaches or reads
 * anything by itself: {@link #attach} is called only while Diagnostics is Send.
 *
 * <ul>
 *   <li>{@link #attach}: adds the {@link TelemetryLogTap} (or, when Log4j core cannot be used, starts the bounded
 *       tail reader) and one daemon drain thread (every 2 s: tap queue to selector to spool, flush, state file);</li>
 *   <li>{@link #detach}: removes the appender (Diagnostics Off or session end), keeping the spool;</li>
 *   <li>{@link #finishSession}: builds the log extract within the compressed cap, the counts and the candidate events;
 *       it never deletes the spool (the runtime does, after the outbox item exists), and works on the spool of a
 *       session that ended by a crash (state file {@code log.stats.json} next to the spool);</li>
 *   <li>{@link #discardSession}: Off, deletion, or the account-file rule: removes this class's files from the
 *       session's spool folder;</li>
 *   <li>{@link #scanCrashes}: the crash window, whole-file ownership scan, content de-duplication and reduction of
 *       {@link CrashReportLocator}; when the crashed run had no session spool, the {@code prev_log_unavailable} marker
 *       (no earlier run's log file is read, ZAR-676 R4-T1).</li>
 * </ul>
 *
 * <p>Files are written only inside {@code spoolRoot/<session_id>/} and deleted only there ({@code log.spool*},
 * {@code log.stats.json}); the folder, its {@code session.json} and the account-scoped wipe belong to the runtime.
 * Nothing in this class reads an authentication value; the account facts for scrubbing are the signed-in UUID and name.
 */
public final class DiagnosticsCollector {

    /** The signed-in account facts the scrubber needs (never a token). */
    public record AccountFacts(UUID uuid, String name) {
    }

    static final String STATE_FILE = "log.stats.json";
    private static final long DRAIN_PERIOD_MILLIS = 2_000;
    private static final int DRAIN_BATCH = 8_192;
    private static final int STATE_EVERY_TICKS = 5;
    private static final int PRIORITY_LOG_ERROR_SUMMARY = 300;
    private static final int PRIORITY_HANDLED_EXCEPTION = 500;
    private static final int PRIORITY_CRASH_EXCEPTION = 900;

    private final Path gameDir;
    private final Path spoolRoot;
    private final Supplier<AccountFacts> account;
    private final Supplier<LoggerContext> contextSupplier;
    private boolean forceTailReader;
    private final Map<UUID, Capture> captures = new ConcurrentHashMap<>();
    private Capture active;
    private volatile int lastCrashN;
    private volatile int lastCrashDupes;
    /** Reports the last scan read but excluded (ZAR-673 T1): counted on this computer only, never sent or shown. */
    private volatile int lastCrashExcluded;
    private volatile LongSupplier crashScanClock = System::nanoTime;

    private DiagnosticsCollector(Path gameDir, Path spoolRoot, Supplier<AccountFacts> account,
                                 Supplier<LoggerContext> contextSupplier) {
        this.gameDir = gameDir;
        this.spoolRoot = spoolRoot;
        this.account = account;
        this.contextSupplier = contextSupplier;
    }

    /** The collector for a client: the account facts are read from the Minecraft user when needed. */
    public static DiagnosticsCollector create(Path gameDir, Path spoolRoot) {
        return new DiagnosticsCollector(gameDir, spoolRoot, McAccount::read, () -> null);
    }

    /** As {@link #create(Path, Path)} with the account facts given (tools and self-tests). */
    public static DiagnosticsCollector create(Path gameDir, Path spoolRoot, Supplier<AccountFacts> account) {
        return new DiagnosticsCollector(gameDir, spoolRoot, account, () -> null);
    }

    /** Self-tests: a private Log4j context instead of the running one. */
    static DiagnosticsCollector createForTest(Path gameDir, Path spoolRoot, Supplier<AccountFacts> account,
                                              Supplier<LoggerContext> contextSupplier) {
        return new DiagnosticsCollector(gameDir, spoolRoot, account, contextSupplier);
    }

    /** Self-tests: behave as if Log4j core were unusable, so the fallback tail reader is exercised. */
    DiagnosticsCollector forceTailReaderForTest() {
        this.forceTailReader = true;
        return this;
    }

    /** Loaded only when the account is read, so the Minecraft classes are not needed by the rest of the class. */
    private static final class McAccount {
        static @Nullable AccountFacts read() {
            try {
                Minecraft mc = Minecraft.getInstance();
                User user = mc == null ? null : mc.getUser();
                if (user == null || user.getProfileId() == null) {
                    return null;
                }
                return new AccountFacts(user.getProfileId(), user.getName());
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private TelemetryScrubber newScrubber() {
        AccountFacts a = null;
        try {
            a = account.get();
        } catch (RuntimeException e) {
            // no account facts: the generic rules still apply
        }
        return new TelemetryScrubber(a == null ? null : a.uuid(), a == null ? null : a.name(),
                TelemetryAccountFiles.osUserName(), TelemetryAccountFiles.userHome());
    }

    // ------------------------------------------------------------------ attach / detach

    /**
     * Starts capturing the log for a session; only while Diagnostics is Send. The log before this call is
     * <b>not</b> read (consent never reaches back past the moment it was given); see {@link #attach(UUID, boolean)}.
     */
    public LogCaptureState attach(UUID sessionId) {
        return attach(sessionId, false);
    }

    /**
     * @param consentPredatesRun true only when Diagnostics was already on before this run started (consent given in an
     *                           earlier run): then this run's own part of the log, from its run-tag line to now, is read
     *                           once, within its budgets (plan section 6.2 "Pre-attach lines", ZAR-676 R4-T1)
     */
    public synchronized LogCaptureState attach(UUID sessionId, boolean consentPredatesRun) {
        return attach(sessionId, spoolRoot.resolve(sessionId.toString()), consentPredatesRun, List.of());
    }

    /**
     * The ordered other-player name boundary a capture writes under (ZAR-673 T2), supplied by the runtime from the
     * {@link NameLedger}: the names recorded so far, whether they cover an appender line by the number it got when it
     * was logged, and whether they cover everything logged until now (for text read from the log file). A covered line
     * is written with those names scrubbed; any other line is written in the withheld form at once (header, exception
     * class and frames; the message keeps only its length). Nothing waits and no time is compared.
     */
    public interface NameBoundary {
        java.util.Collection<String> names();

        boolean covers(long lineSeq);

        boolean complete();

        /** Fixed names that cover every line (tools and self-tests of the collector alone). */
        static NameBoundary fixed(java.util.Collection<String> names) {
            List<String> copy = List.copyOf(names);
            return new NameBoundary() {
                @Override
                public java.util.Collection<String> names() {
                    return copy;
                }

                @Override
                public boolean covers(long lineSeq) {
                    return true;
                }

                @Override
                public boolean complete() {
                    return true;
                }
            };
        }

        /** The boundary of a game run: its {@link NameLedger}. */
        static NameBoundary of(NameLedger ledger) {
            return new NameBoundary() {
                @Override
                public java.util.Collection<String> names() {
                    return ledger.names();
                }

                @Override
                public boolean covers(long lineSeq) {
                    return ledger.covers(lineSeq);
                }

                @Override
                public boolean complete() {
                    return ledger.complete();
                }
            };
        }
    }

    /**
     * Starts capturing into {@code dir} (one consent segment of a session, ZAR-641 T01: a segment holds only lines
     * captured under one Diagnostics mode and generation). {@code playerNames} are the players already seen, scrubbed
     * before any line (pre-attach lines included) can reach the spool (T10); they cover every line (no later player).
     */
    public synchronized LogCaptureState attach(UUID captureId, Path dir, boolean consentPredatesRun,
                                               java.util.Collection<String> playerNames) {
        return attach(captureId, dir, consentPredatesRun, NameBoundary.fixed(playerNames));
    }

    /**
     * As above under the runtime's ordered name boundary (ZAR-656 R3, ZAR-673 T2): the capture takes each batch of
     * appender lines first and reads the boundary's names after, so every name recorded before a taken line was logged
     * scrubs it; a line the boundary does not cover by its number, and text read from the log file while the boundary
     * is not complete, is written in the withheld form at once. This JVM's run tag marks where its part of the log
     * begins.
     */
    public synchronized LogCaptureState attach(UUID captureId, Path dir, boolean consentPredatesRun,
                                               NameBoundary playerNames) {
        return attach(captureId, dir, consentPredatesRun, TelemetryRunTag.current(), playerNames);
    }

    /**
     * As above for the run tagged {@code runTag} (the runtime's own, ZAR-676 R4-T1): the pre-attach read starts at that
     * tag's line in the current log, so no line an earlier run wrote into the same file is read; without the tag (or
     * when another run's tag follows it) there is no pre-attach read, only a cut marker.
     */
    public synchronized LogCaptureState attach(UUID captureId, Path dir, boolean consentPredatesRun,
                                               @Nullable String runTag, NameBoundary playerNames) {
        if (active != null) {
            detachActive();
        }
        TelemetryScrubber scrubber = newScrubber();
        for (String name : playerNames.names()) {
            scrubber.addPlayerName(name);
        }
        TelemetryRedactor redactor = new TelemetryRedactor();
        UUID sessionId = captureId;
        LoggerContext ctx = contextSupplier.get();
        Path discovered = null;
        try {
            discovered = TelemetryLogTap.discoverLogFile(ctx);
        } catch (RuntimeException | LinkageError e) {
            // not Log4j core: the default location is used
        }
        Path logFile = GameLogLocator.currentLogFile(gameDir, discovered);
        long attachOffset = GameLogLocator.currentLength(logFile);

        LogSpool spool = new LogSpool(dir, false);
        LogSelector selector = new LogSelector(spool, scrubber, redactor);
        Capture c = new Capture(sessionId, dir, spool, selector, scrubber, redactor, logFile, attachOffset, runTag,
                playerNames);
        selector.setLineCoverage(c::covers);
        try {
            if (forceTailReader) {
                throw new IllegalStateException("Log4j core not used (self-test)");
            }
            c.tap = TelemetryLogTap.attach(ctx);
            c.state = LogCaptureState.APPENDER;
        } catch (RuntimeException | LinkageError e) {
            if (Files.isRegularFile(logFile)) {
                c.tail = new GameLogLocator.TailReader(logFile, attachOffset, selector,
                        GameLogLocator.TailLimits.standard(), System::nanoTime);
                c.state = LogCaptureState.TAIL_READER;
            } else {
                c.state = LogCaptureState.UNAVAILABLE;
            }
        }
        if (c.state == LogCaptureState.UNAVAILABLE) {
            spool.close();
            return LogCaptureState.UNAVAILABLE;
        }
        c.start(consentPredatesRun && attachOffset > 0);
        captures.put(sessionId, c);
        active = c;
        return c.state;
    }

    /** Removes the appender (Diagnostics Off, or the session ends). The spool stays for {@link #finishSession}. */
    public synchronized void detach() {
        detachActive();
    }

    private void detachActive() {
        Capture c = active;
        active = null;
        if (c != null) {
            c.quiesce();
        }
    }

    /** Names of players seen this session (join events) are scrubbed as whole words from then on. */
    public synchronized void notePlayerName(String name) {
        if (active != null) {
            active.scrubber.addPlayerName(name);
        }
    }

    /**
     * The players currently seen (the runtime forwards the client's player list); added to the active capture's
     * scrubber before its next drain, so a line naming them is never written to the spool unscrubbed.
     */
    public synchronized void notePlayerNames(java.util.Collection<String> names) {
        if (active != null) {
            for (String n : names) {
                active.scrubber.addPlayerName(n);
            }
        }
    }

    // ------------------------------------------------------------------ finish / discard

    /**
     * Builds what the bundle writer needs from the session's spool: the log extract (gzip form within
     * {@code compressedCapBytes}), the diagnostics counts and the candidate events. Safe to call for a session that
     * ended by a crash: the spool and its state file are read from disk. The spool is left in place.
     */
    public DiagnosticsMembers finishSession(UUID sessionId, int compressedCapBytes) {
        return finishSession(sessionId, spoolRoot.resolve(sessionId.toString()), compressedCapBytes);
    }

    /** As {@link #finishSession(UUID, int)} for a capture segment kept in {@code segmentDir}. */
    public DiagnosticsMembers finishSession(UUID sessionId, Path segmentDir, int compressedCapBytes) {
        return finishSession(sessionId, segmentDir, compressedCapBytes, NameGuard.known(List.of()));
    }

    /**
     * As above through the extraction's name boundary (ZAR-656 R3): every extract line and exception message passes
     * {@code guard} before it is sized and handed on. The runtime gives the names of every player seen in this run, or
     * {@link NameGuard#unavailable()} for a spool an earlier run left behind.
     */
    public DiagnosticsMembers finishSession(UUID sessionId, Path segmentDir, int compressedCapBytes, NameGuard guard) {
        Capture c = captures.remove(sessionId);
        synchronized (this) {
            if (active == c && c != null) {
                active = null;
            }
        }
        LogSpool spool;
        LogSelector selector;
        long redactedN;
        if (c != null) {
            c.quiesce();
            spool = c.spool;
            selector = c.selector;
            redactedN = c.redactedTotal();
        } else {
            Path dir = segmentDir;
            if (!Files.isDirectory(dir)) {
                return new DiagnosticsMembers(new byte[0], emptyCounts(), List.of());
            }
            TelemetryScrubber scrubber = newScrubber();
            spool = new LogSpool(dir, false);
            selector = new LogSelector(spool, scrubber, new TelemetryRedactor());
            redactedN = loadState(dir, selector);
        }
        try {
            long[] withheldNow = new long[1];
            LogExtract ex = LogExtractBuilder.buildWithinCompressedCap(spool, selector, compressedCapBytes,
                    () -> false, System::nanoTime, null, guard::line,
                    n -> withheldNow[0] = guard.namesKnown() ? 0 : n); // lines withheld now (a recovered spool, T2)
            byte[] text = ex.text() == null ? new byte[0] : ex.text();
            LogSelector.Stats st = selector.stats();
            boolean cut = !((List<?>) ex.summary().getOrDefault("budgets_hit", List.of())).isEmpty()
                    || st.queueDropped > 0 || st.k1CapDropped > 0 || st.k3CapDropped > 0 || st.k4CapDropped > 0;
            JsonObject counts = counts(st, selector.fingerprints(), cut, redactedN + withheldNow[0],
                    c != null ? 0 : lastCrashN, c != null ? 0 : lastCrashDupes);
            counts.add("extract_summary", JsonParser.parseString(ex.summaryJson()));
            return new DiagnosticsMembers(text, counts, events(st, selector.fingerprints(), cut, guard));
        } finally {
            spool.close();
        }
    }

    /** Off, deletion or the account-file rule: stops capturing for the session and removes this class's spool files. */
    public void discardSession(UUID sessionId) {
        discardSession(sessionId, spoolRoot.resolve(sessionId.toString()));
    }

    /** As {@link #discardSession(UUID)} for a capture segment kept in {@code segmentDir}. */
    public void discardSession(UUID sessionId, Path segmentDir) {
        Capture c = captures.remove(sessionId);
        synchronized (this) {
            if (active == c && c != null) {
                active = null;
            }
        }
        if (c != null) {
            c.quiesce();
            c.spool.delete();
        }
        LogSpool.deleteSessionFiles(segmentDir, STATE_FILE);
    }

    // ------------------------------------------------------------------ counts and events

    private static JsonObject emptyCounts() {
        return counts(new LogSelector.Stats(), new ErrorFingerprints(), false, 0, 0, 0);
    }

    private static JsonObject counts(LogSelector.Stats st, ErrorFingerprints fp, boolean cut, long redactedN,
                                     int crashN, int crashDupes) {
        JsonObject o = new JsonObject();
        o.addProperty("log_lines_selected", st.keptK1Lines + st.keptK2Lines + st.keptK3Lines + st.keptK4Lines);
        o.addProperty("log_cut", cut);
        o.addProperty("mod_warn_n", st.modWarnN);
        o.addProperty("mod_error_n", st.modErrorN);
        o.addProperty("unrelated_error_n", st.unrelatedErrorN);
        o.addProperty("crash_n", crashN);
        o.addProperty("crash_dupes_n", crashDupes);
        o.addProperty("redacted_n", redactedN);
        o.add("top_fingerprints", fp.topJson());
        return o;
    }

    /** The properties of the {@code log_error_summary} event (plan 10.2), or null when no mod warning or error was seen. */
    static JsonObject logErrorSummaryProperties(LogSelector.Stats st, ErrorFingerprints fp, boolean cut) {
        if (st.modWarnN + st.modErrorN == 0) {
            return null;
        }
        JsonObject p = new JsonObject();
        p.addProperty("mod_warn_n", st.modWarnN);
        p.addProperty("mod_error_n", st.modErrorN);
        p.add("top_fingerprints", fp.topJson());
        p.addProperty("cut", cut);
        return p;
    }

    /** Events the runtime would have received but the record package refused to construct (see {@link #candidate}). */
    static final java.util.concurrent.atomic.AtomicInteger REJECTED_EVENTS = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * A candidate event, or null when {@link CandidateEvent} refuses it. The log extract and the counts must never be
     * lost because of an event shape, so a refusal only drops that event (counted in {@link #REJECTED_EVENTS}).
     */
    static @Nullable CandidateEvent candidate(String event, Instant t, int priority, JsonObject properties) {
        try {
            return new CandidateEvent(event, t, priority, properties);
        } catch (IllegalArgumentException e) {
            REJECTED_EVENTS.incrementAndGet();
            return null;
        }
    }

    private static List<CandidateEvent> events(LogSelector.Stats st, ErrorFingerprints fp, boolean cut,
                                               NameGuard guard) {
        List<CandidateEvent> out = new ArrayList<>(2);
        Instant now = Instant.now();
        JsonObject summary = logErrorSummaryProperties(st, fp, cut);
        if (summary != null) {
            CandidateEvent e = candidate("log_error_summary", now, PRIORITY_LOG_ERROR_SUMMARY, summary);
            if (e != null) {
                out.add(e);
            }
        }
        ErrorFingerprints.Entry best = fp.bestHandled();
        if (best != null) {
            List<ExceptionData.Exc> chain = new ArrayList<>();
            for (ExceptionData.Exc x : best.chain == null ? List.<ExceptionData.Exc>of() : best.chain) {
                chain.add(new ExceptionData.Exc(x.type(), guard.value(x.value()), x.frames()));
            }
            CandidateEvent e = candidate("$exception", now, PRIORITY_HANDLED_EXCEPTION,
                    ExceptionData.eventProperties(chain, true, null));
            if (e != null) {
                out.add(e);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ crashes

    /**
     * At the next start: the distinct crashes in {@code (lastAliveAt - 5 s, runtimeStartedAt]} owned by the run tagged
     * {@code authorizedTag} (see the four-argument form), earliest first. {@code lastAliveAt == null} (Diagnostics was
     * never on before this run) scans nothing. Cancellation is not offered: the scan is bounded (at most 3 files, each
     * read to its end by the ownership scan, at most 16 MiB, then at most 4 MiB of its content; 20 s).
     */
    public List<CrashFinding> scanCrashes(@Nullable Instant lastAliveAt, Instant runtimeStartedAt,
                                          @Nullable String authorizedTag) {
        return scanCrashes(lastAliveAt, runtimeStartedAt, true, authorizedTag);
    }

    /**
     * The runtime's crash scan (ZAR-656 R1, R3; ZAR-673 T1; ZAR-676 R4-T1) for the run that recorded
     * {@code authorizedTag} and was last alive at {@code lastAliveAt}. The window {@code (lastAliveAt - 5 s, windowEnd]}
     * only selects which reports are read; a report is used only when a scan of the whole file, to its end, finds
     * exactly one run tag and that tag is {@code authorizedTag}. No tag (a crash before PlayerEngine started), another
     * run's tag, two different tags, a damaged tag, or a scan that cannot reach the end (over 16 MiB, a read error, the
     * 20 s limit, a file that changes while it is read) exclude it before it is reduced, grouped or counted (counted on
     * this computer only, never sent). No earlier run's log file is read: when {@code logMember} (the run's Diagnostics
     * grant never changed during it) and that run left no session spool, the crash bundle carries the
     * {@code prev_log_unavailable} marker only; with a spool, the recovered bundle carries its lines. No time, order or
     * roll proves anything. The reports and the exception messages pass the name boundary the crashed run left with its
     * session; without one, {@link NameGuard#unavailable()}: free text is removed, structure, types, frames and system
     * details stay. The tag's own line is in none of them.
     */
    public List<CrashFinding> scanCrashes(@Nullable Instant lastAliveAt, Instant windowEnd, boolean logMember,
                                          @Nullable String authorizedTag) {
        return scanCrashes(lastAliveAt, windowEnd, logMember, authorizedTag, NameGuard.unavailable());
    }

    /** As above through the name boundary the crashed run left (owner decision, 2026-12-04). */
    public List<CrashFinding> scanCrashes(@Nullable Instant lastAliveAt, Instant windowEnd, boolean logMember,
                                          @Nullable String authorizedTag, NameGuard guard) {
        lastCrashN = 0;
        lastCrashDupes = 0;
        lastCrashExcluded = 0;
        if (lastAliveAt == null || authorizedTag == null) {
            return List.of(); // no authorized run: no report can be shown to be its own
        }
        TelemetryScrubber scrubber = newScrubber();
        CrashReportLocator.Window window = CrashReportLocator.window(lastAliveAt.toEpochMilli(),
                windowEnd.toEpochMilli());
        CrashReportLocator.Scan scan = CrashReportLocator.scan(CrashReportLocator.crashDir(gameDir), window, Set.of(),
                scrubber, guard, () -> false, o -> ownedBy(o, authorizedTag), crashScanClock);
        lastCrashN = scan.crashes().size();
        lastCrashDupes = scan.dupes();
        lastCrashExcluded = scan.excluded();
        if (scan.crashes().isEmpty()) {
            return List.of();
        }
        byte[] slice = logMember && !hasSessionSpool() ? guardText(prevLogUnavailable(), guard) : null;
        List<CrashFinding> out = new ArrayList<>(scan.crashes().size());
        for (CrashReportReducer.Reduced r : scan.crashes()) {
            List<ExceptionData.Exc> chain = r.exceptions.isEmpty()
                    ? List.of(new ExceptionData.Exc(r.exceptionType.isEmpty() ? "unknown" : r.exceptionType,
                            r.exceptionValue, List.of()))
                    : r.exceptions;
            CandidateEvent event = candidate("$exception", Instant.ofEpochMilli(r.mtimeMillis),
                    PRIORITY_CRASH_EXCEPTION, ExceptionData.eventProperties(chain, false, r.crashKind));
            JsonObject counts = new JsonObject();
            counts.addProperty("crash_kind", r.crashKind);
            counts.addProperty("crash_n", scan.crashes().size());
            counts.addProperty("crash_dupes_n", scan.dupes());
            counts.addProperty("mod_count", r.modCount);
            counts.addProperty("read_capped", r.readCapped);
            counts.addProperty("mod_list_capped", r.modListCapped);
            out.add(new CrashFinding(r.contentHash, r.text, slice, event, counts));
        }
        return out;
    }

    /**
     * A report is the authorized run's own only when its ownership scan read the whole file and found exactly one run
     * tag, that run's (ZAR-673 T1, ZAR-676 R4-T1). Saw the tag is not enough: the scan must also be complete.
     */
    static boolean ownedBy(CrashReportLocator.Ownership o, String authorizedTag) {
        return o != null && o.complete() && o.runTags().size() == 1 && o.runTags().contains(authorizedTag);
    }

    /** The one line a crash bundle carries for a crashed run that left no session spool: no earlier-run log is read. */
    static byte[] prevLogUnavailable() {
        ExtractLine m = new ExtractLine(0, 0, 'M', CutMarker.format(CutMarker.PREV_LOG_UNAVAILABLE, -1, -1,
                CutMarker.UNKNOWN_SEQ, CutMarker.UNKNOWN_SEQ));
        return ExtractAssembler.render(List.of(m), m.size());
    }

    /** Self-tests: crash reports the last scan read but excluded (not the authorized run's own); never sent. */
    int lastCrashExcludedForTest() {
        return lastCrashExcluded;
    }

    /** Self-tests: the clock of the crash scan's 20 s limit (the scan is the production one). */
    DiagnosticsCollector crashScanClockForTest(LongSupplier nanoClock) {
        this.crashScanClock = nanoClock;
        return this;
    }

    /** Passes every line of a rendered extract through the guard (lines it drops are left out); null stays null. */
    static @Nullable byte[] guardText(@Nullable byte[] text, NameGuard guard) {
        if (text == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(text.length);
        for (String line : new String(text, StandardCharsets.UTF_8).split("\n")) {
            String kept = guard.line(line);
            if (kept != null) {
                b.append(kept).append('\n');
            }
        }
        int n = b.length();
        if (n > 0 && (text.length == 0 || text[text.length - 1] != '\n')) {
            b.setLength(n - 1); // keep the original's trailing-newline form
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** True when the crashed run left a session spool with log lines (its recovered bundle carries the extract). */
    private boolean hasSessionSpool() {
        if (!Files.isDirectory(spoolRoot)) {
            return false;
        }
        try (Stream<Path> dirs = Files.list(spoolRoot)) {
            for (Path d : (Iterable<Path>) dirs::iterator) {
                if (Files.isRegularFile(d.resolve(LogSpool.HEAD_NAME))) {
                    return true;
                }
                if (Files.isDirectory(d)) {
                    // consent segments of a session live in spool/<session_id>/diag-<n>/
                    try (Stream<Path> segs = Files.list(d)) {
                        for (Path s : (Iterable<Path>) segs::iterator) {
                            if (s.getFileName().toString().startsWith("diag-")
                                    && Files.isRegularFile(s.resolve(LogSpool.HEAD_NAME))) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            return false;
        }
        return false;
    }

    // ------------------------------------------------------------------ state file (recovery)

    private static void writeState(Path dir, LogSelector selector, long redactedN) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("v", 1);
        JsonObject stats = new JsonObject();
        for (Map.Entry<String, Long> e : selector.stats().toMap().entrySet()) {
            stats.addProperty(e.getKey(), e.getValue());
        }
        o.add("stats", stats);
        o.addProperty("redacted_n", redactedN);
        o.add("fingerprints", selector.fingerprints().toStateJson());
        Path tmp = dir.resolve(STATE_FILE + ".tmp");
        Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, dir.resolve(STATE_FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Restores the counts of a session that ended without a clean finish; returns its {@code redacted_n}. */
    private static long loadState(Path dir, LogSelector selector) {
        Path p = dir.resolve(STATE_FILE);
        try {
            if (!Files.isRegularFile(p)) {
                return 0;
            }
            JsonObject o = JsonParser.parseString(Files.readString(p, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject s = o.getAsJsonObject("stats");
            LogSelector.Stats st = selector.stats();
            st.seen = num(s, "events_seen");
            st.discardedNonMod = num(s, "discarded_non_mod");
            st.chatDropped = num(s, "chat_dropped");
            st.queueDropped = num(s, "queue_dropped");
            st.keptK1Lines = num(s, "kept_k1_lines");
            st.keptK2Lines = num(s, "kept_k2_lines");
            st.keptK3Lines = num(s, "kept_k3_lines");
            st.keptK4Lines = num(s, "kept_k4_lines");
            st.k1CapDropped = num(s, "k1_cap_dropped");
            st.k3CapDropped = num(s, "k3_cap_dropped");
            st.k4CapDropped = num(s, "k4_cap_dropped");
            st.repeatCollapsed = num(s, "repeat_collapsed");
            st.k2Events = num(s, "k2_events");
            st.modWarnN = num(s, "mod_warn_n");
            st.modErrorN = num(s, "mod_error_n");
            st.unrelatedErrorN = num(s, "unrelated_error_n");
            selector.restoreFingerprints(ErrorFingerprints.fromStateJson(o.getAsJsonObject("fingerprints")));
            return o.has("redacted_n") ? o.get("redacted_n").getAsLong() : 0;
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    private static long num(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || !e.isJsonPrimitive() ? 0 : e.getAsLong();
    }

    // ------------------------------------------------------------------ one session's capture

    private final class Capture {
        final UUID id;
        final Path dir;
        final LogSpool spool;
        final LogSelector selector;
        final TelemetryScrubber scrubber;
        final TelemetryRedactor redactor;
        final Path logFile;
        final long attachOffset;
        final @Nullable String runTag;
        final NameBoundary names;
        TelemetryLogTap tap;
        GameLogLocator.TailReader tail;
        LogCaptureState state = LogCaptureState.UNAVAILABLE;
        private ScheduledExecutorService executor;
        private java.util.concurrent.Future<?> firstTick;
        private volatile boolean cancelled;
        private boolean quiesced;
        private boolean preAttachPending;
        private volatile boolean namesFailed;
        private int ticks;

        Capture(UUID id, Path dir, LogSpool spool, LogSelector selector, TelemetryScrubber scrubber,
                TelemetryRedactor redactor, Path logFile, long attachOffset, @Nullable String runTag,
                NameBoundary names) {
            this.id = id;
            this.dir = dir;
            this.spool = spool;
            this.selector = selector;
            this.scrubber = scrubber;
            this.redactor = redactor;
            this.logFile = logFile;
            this.attachOffset = attachOffset;
            this.runTag = runTag;
            this.names = names;
        }

        /**
         * The names recorded so far reach the scrubber (R3). Called only after the lines it scrubs were logged (taken
         * from the queue, or below a log length measured before), so it holds every name recorded before them.
         */
        private void syncNames() {
            try {
                java.util.Collection<String> seen = names.names();
                if (seen != null) {
                    for (String n : seen) {
                        scrubber.addPlayerName(n);
                    }
                }
            } catch (RuntimeException e) {
                namesFailed = true; // from now on nothing of this capture keeps its text
            }
        }

        /** Whether everything logged until now is covered (both ledger steps that end coverage are sticky). */
        private boolean complete() {
            try {
                return !namesFailed && names.complete();
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** Whether the names cover an appender line by its number; a boundary that failed covers nothing. */
        boolean covers(long lineSeq) {
            try {
                return !namesFailed && names.covers(lineSeq);
            } catch (RuntimeException e) {
                return false;
            }
        }

        long redactedTotal() {
            long n = scrubber.total() + selector.stats().withheldLines;
            for (long v : redactor.counts().values()) {
                n += v;
            }
            return n;
        }

        void start(boolean preAttach) {
            executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "playerengine-telemetry-collect");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            preAttachPending = preAttach; // read at the first tick
            firstTick = executor.submit(this::tick);
            executor.scheduleWithFixedDelay(this::tick, DRAIN_PERIOD_MILLIS, DRAIN_PERIOD_MILLIS, TimeUnit.MILLISECONDS);
        }

        /** The 2 s tick: queue to selector to spool, tail poll, flush, state file. Never throws. */
        void tick() {
            try {
                synchronized (this) {
                    if (quiesced) {
                        return;
                    }
                    drain();
                    spool.flush();
                    if (ticks++ % STATE_EVERY_TICKS == 0) {
                        writeState(dir, selector, redactedTotal());
                    }
                }
            } catch (Throwable t) {
                // keep the periodic task alive; the next tick tries again
            }
        }

        /**
         * Writes what was logged so far, each line in its final form at once (ZAR-673 T2): the run's log prefix (first
         * tick only), the queued appender lines, the tail. Nothing waits for a name update or a time.
         */
        private void drain() {
            if (preAttachPending) {
                preAttachPending = false;
                preAttachRead();
            }
            drainTap();
            if (tail != null) {
                pollTail();
            }
        }

        /**
         * Appender lines in batches: each batch is taken from the queue first, then the names are read, then each line
         * is written by its own number ({@link #covers}: scrubbed text, or the withheld form).
         */
        private void drainTap() {
            if (tap == null) {
                return;
            }
            int n;
            do {
                n = tap.drainTo(selector, DRAIN_BATCH, this::syncNames);
            } while (n >= DRAIN_BATCH);
        }

        /**
         * The run's own log prefix, from its run-tag line to the attach offset (ZAR-676 R4-T1: nothing an earlier run
         * wrote into the same file): every byte below the attach offset was logged before the attach, so the names read
         * now hold every name recorded before it. It keeps its text only while the boundary is complete now (and so was
         * complete for all of it); otherwise it is withheld.
         */
        private void preAttachRead() {
            boolean complete = complete();
            syncNames();
            boolean was = selector.setNamesUncertain(!complete || namesFailed);
            try {
                GameLogLocator.preAttachRead(logFile, attachOffset, runTag, selector, () -> cancelled,
                        System::nanoTime, this::drainTap); // keeps the appender queue from filling during a long read
            } catch (Throwable t) {
                // a failed pre-attach read leaves the appender capture intact
            } finally {
                selector.setNamesUncertain(was);
            }
        }

        /**
         * The fallback tail: the log length is measured first, then the boundary is read, so every byte read (up to
         * that length) was logged before the names and the completeness used for it.
         */
        private void pollTail() {
            long length = GameLogLocator.currentLength(logFile);
            boolean complete = complete();
            syncNames();
            boolean was = selector.setNamesUncertain(!complete || namesFailed);
            try {
                tail.poll(() -> cancelled, length);
            } finally {
                selector.setNamesUncertain(was);
            }
        }

        /**
         * Stops the thread, then the final drain: the lines still queued are written like every other (by their own
         * numbers); the tail's last held line under the boundary read now. Flushes and persists the state. Idempotent.
         */
        void quiesce() {
            cancelled = true;
            ScheduledExecutorService ex = executor;
            if (ex != null) {
                ex.shutdown();
                try {
                    ex.awaitTermination(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (this) {
                if (quiesced) {
                    return;
                }
                try {
                    if (tap != null) {
                        tap.detach();
                    }
                    drainTap();
                    if (tail != null) {
                        boolean complete = complete();
                        syncNames();
                        boolean was = selector.setNamesUncertain(!complete || namesFailed);
                        try {
                            tail.close(); // the line it still holds was read below a length measured earlier
                        } finally {
                            selector.setNamesUncertain(was);
                        }
                        tail = null;
                    }
                    spool.flush();
                    writeState(dir, selector, redactedTotal());
                } catch (Throwable t) {
                    // the spool keeps what was written; the extract is built from it
                } finally {
                    quiesced = true;
                }
            }
        }
    }

    /** Test hook: waits until the first drain of the session (with the pre-attach read, if any) has finished. */
    void waitForPreAttachForTest(UUID sessionId) throws Exception {
        Capture c = captures.get(sessionId);
        if (c != null && c.firstTick != null) {
            c.firstTick.get(30, TimeUnit.SECONDS);
        }
    }

    /** Test hook: runs one drain tick now (the periodic task runs every 2 s). */
    void drainNowForTest(UUID sessionId) {
        Capture c = captures.get(sessionId);
        if (c != null) {
            c.tick();
        }
    }

    /**
     * Test hook: one drain tick now, then the state file now (the periodic task writes it only every
     * {@value #STATE_EVERY_TICKS} ticks), so a test that simulates a JVM death knows which counts are on disk.
     */
    void drainAndPersistForTest(UUID sessionId) throws IOException {
        Capture c = captures.get(sessionId);
        if (c != null) {
            c.tick();
            synchronized (c) {
                writeState(c.dir, c.selector, c.redactedTotal());
            }
        }
    }

    /**
     * Test hook (the runtime owns the capture ids): waits for every capture's first drain (the pre-attach read
     * included), then drains every capture.
     */
    void settleAllForTest() throws Exception {
        for (Capture c : captures.values()) {
            if (c.firstTick != null) {
                c.firstTick.get(30, TimeUnit.SECONDS);
            }
            c.tick();
        }
    }
}
