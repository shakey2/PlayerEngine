package com.player2.playerengine.telemetry.collect;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Incremental splitter and parser for the text form of a game log (pre-attach read, fallback tail reader). Bytes are
 * fed in order; complete lines are parsed into events (a header line plus its continuation
 * lines) and handed to the sink. No whole-file buffer: one line buffer of at most {@link #MAX_LINE_BYTES} is kept, so
 * an overlong line is cut (the rest is skipped and counted) and cannot grow the heap.
 *
 * <p>Recognised layouts (plan section 24, "Per-loader log facts"):
 * <ul>
 *   <li>Forge and NeoForge file layout: {@code [ddMMMyyyy HH:mm:ss.SSS] [thread/LEVEL] [logger/marker]: message}</li>
 *   <li>vanilla launcher layout (no logger column): {@code [HH:mm:ss] [thread/LEVEL]: message}</li>
 *   <li>Fabric console layout: {@code [HH:mm:ss] [thread/LEVEL] (logger) message}</li>
 * </ul>
 * Throwables are reduced to class names and frames (at most 5 causes of 32 frames each); exception messages are
 * never kept.
 */
final class TextLogScanner {

    interface EventSink {
        void onEvent(LogSelector.Event event, long sourcePos);
    }

    static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_CAUSES = 5;
    private static final int MAX_FRAMES_PER_CAUSE = 32;
    private static final int MAX_CONTINUATION_LINES = 12;
    private static final int MAX_CONTINUATION_CHARS = 4 * 1024;

    private final EventSink sink;
    private final byte[] lineBuf = new byte[MAX_LINE_BYTES];
    private int lineLen;
    private long lineStart;
    private long overflowBytes;
    private boolean lineOverflowed;
    private long streamPos;

    private long overlongLines;
    private long overlongBytes;
    private long linesSeen;

    // pending event
    private boolean pending;
    private long pendingPos;
    private String pTime;
    private String pThread;
    private int pLevel;
    private String pLogger;
    private StringBuilder pMessage;
    private List<String> pThrowable;
    private int pCauses;
    private int pFrames;
    private int pContinuation;
    private boolean pThrowableStarted;

    TextLogScanner(EventSink sink) {
        this.sink = sink;
    }

    long overlongLines() {
        return overlongLines;
    }

    long overlongBytes() {
        return overlongBytes;
    }

    long linesSeen() {
        return linesSeen;
    }

    void feed(byte[] buf, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) {
            byte b = buf[i];
            if (b == '\n') {
                endLine();
                lineStart = streamPos + (i - off) + 1;
            } else if (lineLen < MAX_LINE_BYTES) {
                lineBuf[lineLen++] = b;
            } else {
                lineOverflowed = true;
                overflowBytes++;
            }
        }
        streamPos += len;
    }

    /** Flushes the last partial line and the pending event (end of input). */
    void finish() {
        if (lineLen > 0 || lineOverflowed) {
            endLine();
        }
        flushPending();
    }

    /** Drops the partial line and the pending event (after skipping ahead in the file). */
    void discardPartial(long newPos) {
        lineLen = 0;
        lineOverflowed = false;
        overflowBytes = 0;
        pending = false;
        streamPos = newPos;
        lineStart = newPos;
    }

    private void endLine() {
        if (lineOverflowed) {
            overlongLines++;
            overlongBytes += overflowBytes;
        }
        int len = lineLen;
        if (len > 0 && lineBuf[len - 1] == '\r') {
            len--;
        }
        String line = new String(lineBuf, 0, len, StandardCharsets.UTF_8);
        lineLen = 0;
        lineOverflowed = false;
        overflowBytes = 0;
        linesSeen++;
        processLine(line, lineStart);
    }

    private void processLine(String line, long pos) {
        if (parseHeader(line, pos)) {
            return;
        }
        if (!pending) {
            return;
        }
        addContinuation(line);
    }

    private boolean parseHeader(String line, long pos) {
        int n = line.length();
        if (n < 12 || line.charAt(0) != '[' || !Character.isDigit(line.charAt(1))) {
            return false;
        }
        int i1 = line.indexOf(']', 1);
        if (i1 < 0 || i1 > 40 || !line.startsWith(" [", i1 + 1)) {
            return false;
        }
        int i2 = line.indexOf(']', i1 + 3);
        if (i2 < 0) {
            return false;
        }
        String threadLevel = line.substring(i1 + 3, i2);
        int slash = threadLevel.lastIndexOf('/');
        if (slash <= 0) {
            return false;
        }
        int level = LogSelector.levelFromName(threadLevel.substring(slash + 1));
        if (level < 0) {
            return false;
        }
        String thread = threadLevel.substring(0, slash);
        int p = i2 + 1;
        String logger = null;
        String message;
        if (line.startsWith(": ", p)) {
            message = line.substring(p + 2);
        } else if (p + 1 == n && line.charAt(p) == ':') {
            message = "";
        } else if (line.startsWith(" [", p)) {
            int close = line.indexOf("]: ", p + 2);
            if (close < 0) {
                return false;
            }
            String loggerMarker = line.substring(p + 2, close);
            int s2 = loggerMarker.lastIndexOf('/');
            logger = s2 >= 0 ? loggerMarker.substring(0, s2) : loggerMarker;
            message = line.substring(close + 3);
        } else if (line.startsWith(" (", p)) {
            int close = line.indexOf(") ", p + 2);
            if (close < 0) {
                return false;
            }
            logger = line.substring(p + 2, close);
            message = line.substring(close + 2);
        } else {
            return false;
        }
        flushPending();
        pending = true;
        pendingPos = pos;
        pTime = line.substring(1, i1);
        pThread = thread;
        pLevel = level;
        pLogger = logger;
        pMessage = new StringBuilder(message);
        pThrowable = null;
        pCauses = 0;
        pFrames = 0;
        pContinuation = 0;
        pThrowableStarted = false;
        return true;
    }

    private void addContinuation(String line) {
        String t = line;
        String trimmed = t.stripLeading();
        if (trimmed.startsWith("at ") && (t.startsWith("\t") || t.startsWith("    "))) {
            if (pCauses <= MAX_CAUSES && pFrames < MAX_FRAMES_PER_CAUSE) {
                throwable().add("    at " + trimmed.substring(3).strip());
                pFrames++;
            }
            return;
        }
        if (trimmed.startsWith("... ") || trimmed.startsWith("Suppressed: ")) {
            return;
        }
        if (t.startsWith("Caused by: ")) {
            pCauses++;
            pFrames = 0;
            if (pCauses <= MAX_CAUSES) {
                throwable().add("Caused by: " + className(t.substring("Caused by: ".length())));
            }
            return;
        }
        if (!pThrowableStarted && pThrowable == null && !t.startsWith("\t") && !t.startsWith(" ")
                && looksLikeExceptionHeader(t)) {
            pThrowableStarted = true;
            pCauses = 1;
            throwable().add("Exception: " + className(t));
            return;
        }
        if (pContinuation < MAX_CONTINUATION_LINES && pMessage.length() < MAX_CONTINUATION_CHARS) {
            pMessage.append('\n').append(t);
            pContinuation++;
        }
    }

    private List<String> throwable() {
        if (pThrowable == null) {
            pThrowable = new ArrayList<>();
        }
        return pThrowable;
    }

    private static boolean looksLikeExceptionHeader(String s) {
        int colon = s.indexOf(':');
        String cls = colon < 0 ? s : s.substring(0, colon);
        if (cls.isEmpty() || cls.indexOf(' ') >= 0 || cls.indexOf('.') < 0) {
            return false;
        }
        return cls.endsWith("Exception") || cls.endsWith("Error") || cls.endsWith("Throwable");
    }

    private static String className(String s) {
        int end = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':' || c == ' ') {
                end = i;
                break;
            }
        }
        return s.substring(0, end);
    }

    private void flushPending() {
        if (!pending) {
            return;
        }
        pending = false;
        sink.onEvent(new LogSelector.Event(-1, pTime, pThread, pLevel, pLogger, pMessage.toString(),
                pThrowable == null ? List.of() : pThrowable), pendingPos);
    }
}
