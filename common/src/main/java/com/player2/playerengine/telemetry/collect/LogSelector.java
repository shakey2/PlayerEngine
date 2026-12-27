package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryRunTag;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;

/**
 * Plan section 6.2 selection: decides which log events are kept (K1 to K4), redacts and scrubs them, collapses
 * repeats and hands the kept lines to a {@link LineSink} (normally the {@link LogSpool}).
 *
 * <p>Two entry points share every rule: {@link #accept(Event)} for events that came from the appender and
 * {@link #acceptText(Event, boolean)} for events parsed from log text (pre-attach read, fallback tail reader). Text
 * events have no cross-mod context (K3). The static {@link #prefilter} is the O(1) test the appender runs on the
 * logging thread.
 *
 * <p>Not thread-safe: one telemetry thread drives it. Nothing unredacted is ever passed to the sink.
 */
public final class LogSelector {

    public static final int ERROR = 200;
    public static final int WARN = 300;
    public static final int INFO = 400;
    public static final int DEBUG = 500;
    public static final int TRACE = 600;

    /** Appender rule 3: the tap queue holds at most this many events. */
    public static final int QUEUE_CAPACITY = 1_024;
    public static final int MAX_MESSAGE_CHARS = 1_024;
    public static final int RING_EVENTS = 256;
    public static final int RING_MESSAGE_CHARS = 256;
    public static final int CONTEXT_MESSAGE_CHARS = 512;
    public static final int CONTEXT_BEFORE = 20;
    public static final int CONTEXT_AFTER = 5;
    public static final int K1_LINE_CAP = 20_000;
    public static final int K3_LINE_CAP = 5_000;
    public static final int K4_LINE_CAP = 200;
    public static final int REPEAT_AFTER = 20;
    private static final int MAX_REPEAT_KEYS = 2_048;
    private static final int MAX_EVENT_LINES = 48;

    public static final int PREFILTER_DISCARD = 0;
    public static final int PREFILTER_KEEP = 1;
    public static final int PREFILTER_CHAT = 2;

    private static final String[] MOD_LOGGER_PREFIXES = {"com.player2.playerengine", "com.goodbird.player2npc",
            "baritone"};
    private static final String[] MOD_PACKAGES = {"com.player2.playerengine", "com.goodbird.player2npc", "baritone."};
    private static final String[] MOD_IDS = {"playerengine", "player2npc"};
    private static final String[] STD_PREFIXES = {"ALTO CLEF:", "[TokenStorage]"};
    private static final String[] LOGGERLESS_MOD_PREFIXES = {"ALTO CLEF:", "[TokenStorage]", "[PlayerEngine]",
            "[Player2NPC]", "PlayerEngine", "Player2NPC"};

    /** {@link Event#nameSeq} of an event that has no number (text read from a file, or a self-test's event). */
    public static final long NO_SEQ = Long.MIN_VALUE;
    /** The message template of every withheld event (T2): its fingerprint depends on its logger only, never its text. */
    static final String WITHHELD_TEMPLATE = "<text withheld>";

    /** One log event as the selector sees it. */
    public static final class Event {
        final long epochMillis;
        final String timeText;
        final String thread;
        final int level;
        final String logger;
        final String message;
        final List<String> throwableLines;
        /** The {@link NameLedger} number the appender gave the event when it was logged (ZAR-673 T2), or {@link #NO_SEQ}. */
        final long nameSeq;

        /**
         * @param epochMillis    event time for appender events, or -1
         * @param timeText       time column of a text line, or {@code null}
         * @param logger         logger name, or {@code null} when the layout has none
         * @param throwableLines reduced throwable lines ({@code Caused by: type} and {@code at class.method(file:line)}),
         *                       or an empty list
         */
        public Event(long epochMillis, String timeText, String thread, int level, String logger, String message,
                     List<String> throwableLines) {
            this(epochMillis, timeText, thread, level, logger, message, throwableLines, NO_SEQ);
        }

        /** As above for an appender event numbered {@code nameSeq} by the {@link NameLedger} when it was logged. */
        public Event(long epochMillis, String timeText, String thread, int level, String logger, String message,
                     List<String> throwableLines, long nameSeq) {
            this.epochMillis = epochMillis;
            this.timeText = timeText;
            this.thread = thread == null ? "" : thread;
            this.level = level;
            this.logger = logger;
            this.message = message == null ? "" : message;
            this.throwableLines = throwableLines == null ? List.of() : throwableLines;
            this.nameSeq = nameSeq;
        }
    }

    /** Counts that stay complete even when lines are cut (the summary reports them). */
    public static final class Stats {
        public long seen;
        public long discardedNonMod;
        public long chatDropped;
        public long queueDropped;
        public long keptK1Lines;
        public long keptK2Lines;
        public long keptK3Lines;
        public long keptK4Lines;
        public long k1CapDropped;
        public long k3CapDropped;
        public long k4CapDropped;
        public long repeatCollapsed;
        public long k2Events;
        public long modWarnN;
        public long modErrorN;
        public long unrelatedErrorN;
        /** Messages kept only in the withheld form (ZAR-673 T2); counted into the summary's {@code redacted_n}. */
        public long withheldLines;

        public Map<String, Long> toMap() {
            Map<String, Long> m = new LinkedHashMap<>();
            m.put("events_seen", seen);
            m.put("discarded_non_mod", discardedNonMod);
            m.put("chat_dropped", chatDropped);
            m.put("queue_dropped", queueDropped);
            m.put("kept_k1_lines", keptK1Lines);
            m.put("kept_k2_lines", keptK2Lines);
            m.put("kept_k3_lines", keptK3Lines);
            m.put("kept_k4_lines", keptK4Lines);
            m.put("k1_cap_dropped", k1CapDropped);
            m.put("k3_cap_dropped", k3CapDropped);
            m.put("k4_cap_dropped", k4CapDropped);
            m.put("repeat_collapsed", repeatCollapsed);
            m.put("k2_events", k2Events);
            m.put("mod_warn_n", modWarnN);
            m.put("mod_error_n", modErrorN);
            m.put("unrelated_error_n", unrelatedErrorN);
            return m;
        }
    }

    private static final class RingEntry {
        final long seq;
        final String line;
        final boolean withheld;
        boolean written;

        RingEntry(long seq, String line, boolean withheld) {
            this.seq = seq;
            this.line = line;
            this.withheld = withheld;
        }
    }

    private static final class RepeatEntry {
        int count;
        String firstLine;
    }

    private final LineSink sink;
    private final TelemetryScrubber scrubber;
    private final TelemetryRedactor redactor;
    private final Stats stats = new Stats();
    private final ArrayDeque<RingEntry> ring = new ArrayDeque<>();
    private final Map<String, RepeatEntry> repeats = new HashMap<>();
    private ErrorFingerprints fingerprints = new ErrorFingerprints();
    private long liveSeq;
    private long preSeq = CutMarker.PRE_ATTACH_SEQ_BASE;
    private int followRemaining;
    private boolean k1CapMarked;
    private boolean k4CapMarked;
    private boolean namesUncertain;
    private @Nullable LongPredicate lineCoverage;

    public LogSelector(LineSink sink, TelemetryScrubber scrubber, TelemetryRedactor redactor) {
        this.sink = sink;
        this.scrubber = scrubber;
        this.redactor = redactor;
    }

    /**
     * Whether the events handed in now may name a player no recorded name source covers (ZAR-673 T2): text read from
     * a file while the {@link NameLedger} is not complete, or text whose names are gone. While true, every kept line is
     * written in the withheld form ({@link NameGuard#withheld}): time, thread, level, logger, exception class and frames
     * stay; the message and the exception message keep only their length. Returns the previous setting.
     */
    public boolean setNamesUncertain(boolean uncertain) {
        boolean was = namesUncertain;
        namesUncertain = uncertain;
        return was;
    }

    /**
     * The order test for appender events ({@link NameLedger#covers}): an event whose number it rejects is written in the
     * withheld form. Without one (the collector's own tests) a numbered event is covered.
     */
    public void setLineCoverage(@Nullable LongPredicate coverage) {
        this.lineCoverage = coverage;
    }

    public Stats stats() {
        return stats;
    }

    ErrorFingerprints fingerprints() {
        return fingerprints;
    }

    /** Restores the fingerprint table of a recovered session (state file). */
    void restoreFingerprints(ErrorFingerprints restored) {
        this.fingerprints = restored;
    }

    public TelemetryScrubber scrubber() {
        return scrubber;
    }

    public TelemetryRedactor redactor() {
        return redactor;
    }

    // ------------------------------------------------------------------ appender-thread prefilter (O(1))

    /** True for the mods' own logger names (K1 list). */
    public static boolean isModLogger(String logger) {
        if (logger == null) {
            return false;
        }
        if (logger.equals("PlayerEngine") || logger.equals("Player2NPC")) {
            return true;
        }
        for (String p : MOD_LOGGER_PREFIXES) {
            if (logger.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** True for the console streams' events whose message starts with one of the mods' prefixes (K1 list). */
    public static boolean isModStdStream(String logger, String message) {
        if (logger == null || message == null || !(logger.equals("STDOUT") || logger.equals("STDERR"))) {
            return false;
        }
        for (String p : STD_PREFIXES) {
            if (message.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Appender rules 1 and 2 on the logging thread.
     *
     * @param message the formatted message, or {@code null} when it has not been built yet (only the console
     *                streams and the two chat loggers need it; see {@link #needsMessageForPrefilter})
     */
    public static int prefilter(String logger, int level, String message) {
        boolean mod = isModLogger(logger) || isModStdStream(logger, message);
        if (level > WARN && !mod) {
            return PREFILTER_DISCARD;
        }
        if (TelemetryRedactor.isChatLine(logger, message)) {
            return PREFILTER_CHAT;
        }
        return PREFILTER_KEEP;
    }

    /** Whether {@link #prefilter} must see the message to decide (so the tap formats it only when needed). */
    public static boolean needsMessageForPrefilter(String logger, int level) {
        return level <= WARN || isModLogger(logger) || "STDOUT".equals(logger) || "STDERR".equals(logger);
    }

    // ------------------------------------------------------------------ consumer side

    /** An event that came from the appender (live band, context, ring). */
    public void accept(Event e) {
        process(e, true, ++liveSeq);
    }

    /** A message that predates the appender, or an event parsed by the fallback tail reader. */
    public void acceptText(Event e, boolean preAttach) {
        process(e, false, preAttach ? ++preSeq : ++liveSeq);
    }

    /** Events the appender discarded by rules 1 and 2 (they never reached the queue); counted for the summary. */
    public void noteTapDiscards(long nonMod, long chat) {
        stats.discardedNonMod += nonMod;
        stats.chatDropped += chat;
        stats.seen += nonMod + chat;
    }

    /** The appender dropped events because the queue was full; records one marker and the count. */
    public void noteQueueDrop(long dropped) {
        if (dropped <= 0) {
            return;
        }
        stats.queueDropped += dropped;
        sink.write('M', liveSeq, CutMarker.format(CutMarker.QUEUE_FULL, dropped, -1, liveSeq, liveSeq), -1);
    }

    public void writeMarker(String kind, long droppedLines, long droppedBytes, long fromSeq, long toSeq) {
        sink.write('M', toSeq == CutMarker.UNKNOWN_SEQ ? liveSeq : toSeq,
                CutMarker.format(kind, droppedLines, droppedBytes, fromSeq, toSeq), -1);
    }

    /** One {@code [telemetry] repeated N x : first line} line per collapsed message, written at finalisation. */
    public List<String> repeatSummaryLines() {
        List<String> out = new ArrayList<>();
        for (RepeatEntry r : repeats.values()) {
            if (r.count > REPEAT_AFTER) {
                out.add("[telemetry] repeated " + r.count + "× : " + r.firstLine);
            }
        }
        return out;
    }

    private void process(Event e, boolean live, long seq) {
        if (TelemetryRunTag.marks(e.message)) {
            return; // the run tag stays on this computer: never written, kept in the ring, counted or fingerprinted (T1)
        }
        stats.seen++;
        String logger = e.logger;
        boolean mod = live ? (isModLogger(logger) || isModStdStream(logger, e.message))
                : isModTextLine(logger, e.message);
        if (e.level > WARN && !mod) {
            stats.discardedNonMod++;
            return;
        }
        String message = truncateMessage(e.message);
        if (TelemetryRedactor.isChatLine(logger, message)) {
            stats.chatDropped++;
            redactor.noteChatDropped();
            return;
        }
        // a line read from a log file keeps only real exception classes and code frames: text that merely looks like
        // one (it may name a player) is used nowhere, not for the fingerprint or the exception type either (T2)
        List<String> throwable = live ? e.throwableLines : codeLines(e.throwableLines);
        boolean k2 = e.level <= WARN && (mod || mentionsMod(e.message) || hasModFrame(throwable));
        boolean k4 = !k2 && e.level <= ERROR && !mod;
        char kind = k2 ? '2' : mod ? '1' : k4 ? '4' : '0';

        // an ordered name boundary covers the text, or the message keeps only its length (ZAR-673 T2); nothing else
        // derived from a withheld message is kept either (its fingerprint and repeat key use a fixed template)
        boolean withhold = namesUncertain || (live && e.nameSeq != NO_SEQ && lineCoverage != null
                && !lineCoverage.test(e.nameSeq));
        String messageTemplate = withhold ? WITHHELD_TEMPLATE : template(message);

        // Counts that stay complete when lines are cut or collapsed (the log_error_summary event reads them).
        ErrorFingerprints.Entry fingerprint = null;
        if ((kind == '1' || kind == '2') && e.level <= WARN) {
            if (e.level <= ERROR) {
                stats.modErrorN++;
            } else {
                stats.modWarnN++;
            }
            fingerprint = fingerprints.note(logger == null ? "" : logger, e.level, messageTemplate, throwable);
        } else if (kind == '4') {
            stats.unrelatedErrorN++;
        }

        // Counted-only cases are decided before any redaction work: repeats and capped kinds.
        RepeatEntry repeat = null;
        if (kind == '1' || kind == '2') {
            String key = logger + "|" + e.level + "|" + messageTemplate;
            repeat = repeats.get(key);
            if (repeat == null && repeats.size() < MAX_REPEAT_KEYS) {
                repeat = new RepeatEntry();
                repeats.put(key, repeat);
            }
            if (repeat != null && ++repeat.count > REPEAT_AFTER) {
                stats.repeatCollapsed++;
                return;
            }
        }
        if ((kind == '1' && stats.keptK1Lines >= K1_LINE_CAP) || (kind == '4' && stats.keptK4Lines >= K4_LINE_CAP)) {
            if (kind == '1') {
                stats.k1CapDropped++;
            } else {
                stats.k4CapDropped++;
            }
            if (kind == '1' ? !k1CapMarked : !k4CapMarked) {
                if (kind == '1') {
                    k1CapMarked = true;
                } else {
                    k4CapMarked = true;
                }
                sink.write('M', seq, CutMarker.format(CutMarker.LINE_CAP, -1, -1, seq, CutMarker.UNKNOWN_SEQ), -1);
            }
            return;
        }

        boolean withThrowable = kind == '2' || kind == '1' || kind == '4';
        String redacted = withhold ? null : redactor.redact(logger, message, mod);
        List<String> lines = withhold ? formatWithheld(e, message, throwable, withThrowable)
                : formatEvent(e, redacted, throwable, withThrowable);
        String first = lines.get(0);
        if (fingerprint != null && fingerprints.wantsData(fingerprint, e.level, throwable)) {
            String value = withhold ? NameGuard.withheld(message.length())
                    : scrubber.scrub(redacted.split("\r?\n", 2)[0]);
            fingerprints.setData(fingerprint, throwable,
                    value.length() > ExceptionData.MAX_VALUE_CHARS ? value.substring(0, ExceptionData.MAX_VALUE_CHARS) : value);
        }
        if (repeat != null && repeat.firstLine == null) {
            repeat.firstLine = truncate(first, 200);
        }

        boolean written = false;
        if (kind != '0') {
            written = keep(kind, seq, lines);
            noteWithheld(withhold);
        }
        if (live) {
            // Cross-mod context (K3).
            if (kind == '2' && written) {
                writeContextBefore(seq);
                followRemaining = CONTEXT_AFTER;
            } else if (followRemaining > 0) {
                followRemaining--;
                if (!written) {
                    String ctx = truncate(first, CONTEXT_MESSAGE_CHARS);
                    if (stats.keptK3Lines < K3_LINE_CAP) {
                        sink.write('3', seq, ctx, -1);
                        stats.keptK3Lines++;
                        noteWithheld(withhold);
                        written = true;
                    } else {
                        stats.k3CapDropped++;
                    }
                }
            }
            addToRing(seq, truncate(first, RING_MESSAGE_CHARS + 64), written, withhold);
        }
    }

    /** One message written in the withheld form (the summary's {@code redacted_n} counts it, ZAR-673 T2). */
    private void noteWithheld(boolean withheld) {
        if (withheld) {
            stats.withheldLines++;
        }
    }

    private boolean keep(char kind, long seq, List<String> lines) {
        for (String line : lines) {
            sink.write(kind, seq, line, -1);
        }
        switch (kind) {
            case '1' -> stats.keptK1Lines += lines.size();
            case '2' -> {
                stats.keptK2Lines += lines.size();
                stats.k2Events++;
            }
            default -> stats.keptK4Lines += lines.size();
        }
        return true;
    }

    private void writeContextBefore(long k2Seq) {
        List<RingEntry> before = new ArrayList<>(CONTEXT_BEFORE);
        for (java.util.Iterator<RingEntry> it = ring.descendingIterator(); it.hasNext() && before.size() < CONTEXT_BEFORE;) {
            RingEntry r = it.next();
            if (!r.written) {
                before.add(r);
            }
        }
        for (int i = before.size() - 1; i >= 0; i--) {
            RingEntry r = before.get(i);
            if (stats.keptK3Lines >= K3_LINE_CAP) {
                stats.k3CapDropped++;
                continue;
            }
            sink.write('3', r.seq, truncate(r.line, CONTEXT_MESSAGE_CHARS), -1);
            stats.keptK3Lines++;
            noteWithheld(r.withheld);
            r.written = true;
        }
    }

    private void addToRing(long seq, String line, boolean written, boolean withheld) {
        if (ring.size() >= RING_EVENTS) {
            ring.removeFirst();
        }
        RingEntry r = new RingEntry(seq, line, withheld);
        r.written = written;
        ring.addLast(r);
    }

    /** Header line, message lines, then throwable lines; each is scrubbed. */
    private List<String> formatEvent(Event e, String redactedMessage, List<String> throwable, boolean withThrowable) {
        String header = header(e);
        String[] messageLines = redactedMessage.split("\\r?\\n", -1);
        List<String> out = new ArrayList<>(Math.min(MAX_EVENT_LINES, messageLines.length + 1));
        out.add(clean(scrubber.scrub(header + messageLines[0])));
        for (int i = 1; i < messageLines.length && out.size() < MAX_EVENT_LINES; i++) {
            out.add(clean("    " + scrubber.scrub(messageLines[i])));
        }
        if (withThrowable) {
            addThrowable(throwable, out);
        }
        return out;
    }

    /**
     * The withheld form (ZAR-673 T2): the scrubbed header (time, thread, level, logger), the message as
     * {@code <text withheld len=n>}, then the exception classes and code frames ({@link NameGuard#codeLine}: a line
     * that only looks like one is dropped). No word of the message is kept.
     */
    private List<String> formatWithheld(Event e, String message, List<String> throwable, boolean withThrowable) {
        List<String> out = new ArrayList<>(Math.min(MAX_EVENT_LINES, throwable.size() + 1));
        out.add(clean(scrubber.scrub(header(e)) + NameGuard.withheld(message.length())));
        if (withThrowable) {
            for (String t : throwable) {
                if (out.size() >= MAX_EVENT_LINES) {
                    break;
                }
                String code = NameGuard.codeLine(t);
                if (code != null) {
                    out.add(clean(code));
                }
            }
        }
        return out;
    }

    /** Only the lines {@link NameGuard#codeLine} accepts, in their code form (text read from a log file, T2). */
    private static List<String> codeLines(List<String> lines) {
        if (lines.isEmpty()) {
            return lines;
        }
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            String code = NameGuard.codeLine(line);
            if (code != null) {
                out.add(code);
            }
        }
        return out;
    }

    private static String header(Event e) {
        StringBuilder header = new StringBuilder(96);
        header.append('[').append(e.timeText != null ? e.timeText : formatTime(e.epochMillis)).append("] [")
                .append(e.thread).append('/').append(levelName(e.level)).append(']');
        if (e.logger != null) {
            header.append(" [").append(e.logger).append(']');
        }
        return header.append(": ").toString();
    }

    /** Exception classes and code frames only (the reduction keeps no exception message). */
    private void addThrowable(List<String> throwable, List<String> out) {
        for (String t : throwable) {
            if (out.size() >= MAX_EVENT_LINES) {
                break;
            }
            out.add(clean(TelemetryScrubber.isPlainCode(t) ? t : scrubber.scrub(t)));
        }
    }

    private static String clean(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                if (b == null) {
                    b = new StringBuilder(s);
                }
                b.setCharAt(i, ' ');
            }
        }
        String out = b == null ? s : b.toString();
        return out.length() > 1_100 ? out.substring(0, 1_100) : out;
    }

    static String template(String line) {
        int start = line.indexOf("]: ");
        String s = start >= 0 ? line.substring(start + 3) : line;
        if (s.length() > 120) {
            s = s.substring(0, 120);
        }
        StringBuilder b = new StringBuilder(s.length());
        boolean inDigits = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (!inDigits) {
                    b.append('#');
                }
                inDigits = true;
            } else {
                inDigits = false;
                b.append(c);
            }
        }
        return b.toString();
    }

    /** Messages are cut to {@value #MAX_MESSAGE_CHARS} chars; the cut states how many chars were left out. */
    public static String truncateMessage(String message) {
        if (message == null) {
            return "";
        }
        if (message.length() <= MAX_MESSAGE_CHARS) {
            return message;
        }
        int keep = MAX_MESSAGE_CHARS - 20;
        return message.substring(0, keep) + " 2026[+" + (message.length() - keep) + " chars]";
    }

    static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static String levelName(int level) {
        if (level <= 100) {
            return "FATAL";
        }
        if (level <= ERROR) {
            return "ERROR";
        }
        if (level <= WARN) {
            return "WARN";
        }
        if (level <= INFO) {
            return "INFO";
        }
        return level <= 500 ? "DEBUG" : "TRACE";
    }

    public static int levelFromName(String name) {
        return switch (name) {
            case "FATAL" -> 100;
            case "ERROR" -> ERROR;
            case "WARN", "WARNING" -> WARN;
            case "INFO" -> INFO;
            case "DEBUG" -> 500;
            case "TRACE" -> 600;
            default -> -1;
        };
    }

    private static String formatTime(long epochMillis) {
        if (epochMillis < 0) {
            return "--:--:--.---";
        }
        long dayMillis = epochMillis % TimeUnit.DAYS.toMillis(1);
        long h = dayMillis / 3_600_000;
        long m = dayMillis / 60_000 % 60;
        long s = dayMillis / 1_000 % 60;
        long ms = dayMillis % 1_000;
        return String.format("%02d:%02d:%02d.%03d", h, m, s, ms);
    }

    // ------------------------------------------------------------------ classification helpers

    /** Mod line decision for text with an optional logger column. */
    static boolean isModTextLine(String logger, String message) {
        if (logger != null) {
            return isModLogger(logger) || isModStdStream(logger, message);
        }
        for (String p : LOGGERLESS_MOD_PREFIXES) {
            if (message.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    static boolean mentionsMod(String message) {
        for (String id : MOD_IDS) {
            if (containsIgnoreCase(message, id)) {
                return true;
            }
        }
        for (String p : MOD_PACKAGES) {
            if (message.contains(p)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasModFrame(List<String> throwableLines) {
        for (String t : throwableLines) {
            for (String p : MOD_PACKAGES) {
                if (t.contains(p)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean containsIgnoreCase(String s, String lowerNeedle) {
        int n = lowerNeedle.length();
        int max = s.length() - n;
        char first = lowerNeedle.charAt(0);
        for (int i = 0; i <= max; i++) {
            char c = s.charAt(i);
            if (c != first && Character.toLowerCase(c) != first) {
                continue;
            }
            if (s.regionMatches(true, i, lowerNeedle, 0, n)) {
                return true;
            }
        }
        return false;
    }
}
