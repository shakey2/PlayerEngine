package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * The only class that touches the game's log files (plan section 6.6; Rule A of {@code check-log-egress.ps1}
 * allowlists exactly this file and {@link CrashReportLocator}). Exactly two kinds of read, both of the current log and
 * only of this run's own part of it, each with its own byte, time and heap budget, all streaming (a 64 KiB buffer,
 * never a whole file):
 * <ol>
 *   <li>the <b>pre-attach read</b> of the current log, from this run's own run-tag line to {@code attach_offset};</li>
 *   <li>the <b>fallback tail reader</b> used when the appender cannot be attached, from {@code attach_offset} on.</li>
 * </ol>
 * No earlier run's log file is read: no rolled {@code .log.gz}, nothing before this run's tag line in the current log
 * (round 5, ZAR-676 R4-T1: a log file can hold the lines of several runs, and an untagged run cannot be told apart).
 * Every line goes through the redactor and scrubber (via {@link LogSelector}) before it is kept anywhere, and none of
 * this ever reaches a model surface. Nothing here runs by itself: the telemetry runtime calls it.
 */
public final class GameLogLocator {

    public static final String LOGS_DIR_NAME = "logs";
    public static final String CURRENT_LOG_NAME = "latest.log";

    public static final long PRE_ATTACH_FULL_BYTES = 1L << 20;
    public static final long PRE_ATTACH_BUDGET_BYTES = 64L << 20;
    public static final long PRE_ATTACH_MILLIS = 10_000;

    public static final long TAIL_RATE_BYTES_PER_SECOND = 4L << 20;
    public static final long TAIL_SESSION_BYTES = 512L << 20;
    public static final long TAIL_MAX_LAG_BYTES = 64L << 20;

    private static final int CHUNK = 64 * 1024;
    private static final long DRAIN_EVERY_BYTES = 4L << 20;
    /** Bytes past a window that a marker starting inside it may need: the rest of the marker and its value. */
    private static final int MARKER_OVERLAP = TelemetryRunTag.MARKER.length() - 1 + TelemetryRunTag.VALUE_BYTES;

    private GameLogLocator() {
    }

    /** Why a read ended. */
    public enum Stop {
        NONE, READ_BUDGET, TIME_BUDGET, CANCELLED, READ_ERROR
    }

    /** What the pre-attach read found before the attach offset (ZAR-676 R4-T1). */
    public enum RunPart {
        /** The last run tag before the attach offset is this run's: the complete lines after its line were read. */
        OWN,
        /** The whole range holds no run tag (or this run has none): nothing was read. */
        NO_TAG,
        /** The last run tag before the attach offset is another run's, or unreadable: nothing was read. */
        OTHER_TAG,
        /** A budget, cancellation or a read error ended the search first: nothing was read. */
        NOT_FOUND
    }

    /**
     * What one read did. {@code bytesScanned}: bytes the search for this run's tag line read from the file (backward from
     * the attach offset; every window whole, with its overlap); {@code bytesRead}: bytes the read after it read from the
     * file. Both count physical bytes read; for the pre-attach read their sum is at most the one 1 MiB + 64 MiB allowance
     * (ZAR-686 F2). {@code bytesNotRead} is -1 when unknown (nothing of the range is known to be this run's).
     */
    public record ReadReport(Stop stop, RunPart part, long bytesScanned, long bytesRead, long bytesNotRead,
                             long linesParsed, long overlongLines, long overlongBytes, long elapsedMillis) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stop", stop.name().toLowerCase(java.util.Locale.ROOT));
            m.put("part", part.name().toLowerCase(java.util.Locale.ROOT));
            m.put("bytes_scanned", bytesScanned);
            m.put("bytes_read", bytesRead);
            m.put("bytes_not_read", bytesNotRead);
            m.put("lines_parsed", linesParsed);
            m.put("overlong_lines", overlongLines);
            m.put("overlong_bytes", overlongBytes);
            m.put("elapsed_ms", elapsedMillis);
            return m;
        }
    }

    // ------------------------------------------------------------------ file location

    /** The current log: the file the running Log4j configuration writes to, else {@code logs/latest.log}. */
    public static Path currentLogFile(Path gameDir, Path discoveredFromLog4j) {
        return discoveredFromLog4j != null ? discoveredFromLog4j
                : gameDir.resolve(LOGS_DIR_NAME).resolve(CURRENT_LOG_NAME);
    }

    /** Length of the current log in bytes, or 0 when it does not exist (the {@code attach_offset}). */
    public static long currentLength(Path logFile) {
        try {
            return Files.isRegularFile(logFile) ? Files.size(logFile) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ 1. pre-attach read

    /**
     * Reads this run's own part of the current log below {@code attachOffset} (ZAR-676 R4-T1). The log is not rolled
     * at every start, so the file can begin with lines of earlier runs, some with no run tag at all; only the lines
     * after this run's own tag line are this run's for certain. So the read first searches backward from
     * {@code attachOffset} for the last run tag (byte by byte, every byte, within the 1 MiB + 64 MiB read budget and the
     * 10 s time budget). Only when that tag is {@code runTag} are the complete lines after its line read, forward to
     * the attach offset: the first 1 MiB without the time budget, all within what the search left of the same read
     * budget (ZAR-686 F2: the search and the read share one allowance of bytes read). Lines of this run before its tag
     * line are not read. When the tag is not found (no tag, a budget, cancellation, a read error, or {@code runTag} is
     * null) or another run's tag (or a damaged one) comes after it, nothing is read and one {@code read_budget} (or
     * {@code time_budget}) marker with unknown counts says so. When a budget ends the read after the tag line, the
     * marker records this run's bytes not read, so a partial read is never mistaken for a complete one. The selected
     * lines go through {@code selector} (pre-attach band).
     */
    public static ReadReport preAttachRead(Path logFile, long attachOffset, @Nullable String runTag,
                                           LogSelector selector, BooleanSupplier cancelled, LongSupplier nanoClock) {
        return preAttachRead(logFile, attachOffset, runTag, selector, PRE_ATTACH_BUDGET_BYTES, PRE_ATTACH_MILLIS,
                cancelled, nanoClock, null);
    }

    /**
     * As above; {@code betweenChunks} (may be null) runs about every 4 MiB so the caller can drain the live appender
     * queue while the old log is read (the queue holds 1,024 events).
     */
    public static ReadReport preAttachRead(Path logFile, long attachOffset, @Nullable String runTag,
                                           LogSelector selector, BooleanSupplier cancelled, LongSupplier nanoClock,
                                           Runnable betweenChunks) {
        return preAttachRead(logFile, attachOffset, runTag, selector, PRE_ATTACH_BUDGET_BYTES, PRE_ATTACH_MILLIS,
                cancelled, nanoClock, betweenChunks);
    }

    static ReadReport preAttachRead(Path logFile, long attachOffset, @Nullable String runTag, LogSelector selector,
                                    long budgetBytes, long budgetMillis, BooleanSupplier cancelled,
                                    LongSupplier nanoClock, @Nullable Runnable betweenChunks) {
        return preAttachRead(logFile, attachOffset, runTag, selector, budgetBytes, budgetMillis, cancelled, nanoClock,
                betweenChunks, GameLogLocator::openChannel);
    }

    /** As above, reading through {@code opener} (a self-test breaks a read after real bytes came back). */
    static ReadReport preAttachRead(Path logFile, long attachOffset, @Nullable String runTag, LogSelector selector,
                                    long budgetBytes, long budgetMillis, BooleanSupplier cancelled,
                                    LongSupplier nanoClock, @Nullable Runnable betweenChunks, SourceOpener opener) {
        long start = nanoClock.getAsLong();
        long size = currentLength(logFile);
        long limit = Math.min(attachOffset, size);
        if (limit <= 0) {
            return new ReadReport(Stop.NONE, RunPart.NO_TAG, 0, 0, 0, 0, 0, 0, 0);
        }
        Drain drain = new Drain(betweenChunks);
        // One allowance of bytes read for the search and the read after it together (ZAR-686 F2).
        long allowance = PRE_ATTACH_FULL_BYTES + budgetBytes;
        ReadCount searched = new ReadCount(); // survives an exception: the search's bytes are read whatever happens next
        TagSearch found;
        // Only a failing open or search read reaches the catch: a failing close does not (ZAR-692 R7-F2-E1).
        try (LogSource ch = closingQuietly(opener.open(logFile))) {
            found = runTag == null ? new TagSearch(Stop.NONE, RunPart.NO_TAG, -1, -1, 0)
                    : lastRunTag(ch, logFile, limit, runTag, allowance, budgetMillis, start, cancelled, nanoClock,
                    drain, searched);
            if (found.part() == RunPart.OWN) {
                return readOwnPart(ch, logFile, found, selector, allowance - found.scanned(), budgetMillis, start,
                        cancelled, nanoClock, drain);
            }
        } catch (IOException e) {
            found = new TagSearch(Stop.READ_ERROR, RunPart.NOT_FOUND, -1, -1, searched.bytes);
        }
        // Not this run's part for certain: nothing is read, and the marker does not count another run's bytes.
        String kind = found.stop() == Stop.TIME_BUDGET ? CutMarker.TIME_BUDGET : CutMarker.READ_BUDGET;
        selector.writeMarker(kind, -1, -1, CutMarker.PRE_ATTACH_SEQ_BASE, CutMarker.PRE_ATTACH_SEQ_BASE);
        return new ReadReport(found.stop(), found.part(), found.scanned(), 0, -1, 0, 0, 0,
                millisSince(nanoClock, start));
    }

    /**
     * Where the search ended: {@code markerPos} is the first byte of the last run tag before the limit (or -1),
     * {@code lastNewline} the last line end before the limit (or -1 when none was seen), {@code scanned} the bytes it
     * read from the file.
     */
    private record TagSearch(Stop stop, RunPart part, long markerPos, long lastNewline, long scanned) {
    }

    /**
     * Searches {@code [0, limit)} backward, a 64 KiB window at a time, for the last run tag; every byte of a window goes
     * through {@link TelemetryRunTag.ByteScan}, with the bytes just past the window that a marker starting in it may
     * need. At most {@code maxBytes} are read, overlaps included, before {@code budgetMillis} has passed since
     * {@code start}.
     */
    private static TagSearch lastRunTag(LogSource ch, Path file, long limit, String runTag, long maxBytes,
                                        long budgetMillis, long start, BooleanSupplier cancelled,
                                        LongSupplier nanoClock, Drain drain, ReadCount read) throws IOException {
        byte[] buf = new byte[CHUNK + MARKER_OVERLAP];
        long end = limit;
        long lastNewline = -1;
        while (end > 0) {
            if (cancelled.getAsBoolean()) {
                return new TagSearch(Stop.CANCELLED, RunPart.NOT_FOUND, -1, lastNewline, read.bytes);
            }
            long to = Math.min(limit, end + MARKER_OVERLAP);
            long room = maxBytes - read.bytes - (to - end); // what the window itself may take, besides its overlap
            if (room <= 0) {
                return new TagSearch(Stop.READ_BUDGET, RunPart.NOT_FOUND, -1, lastNewline, read.bytes);
            }
            if (millisSince(nanoClock, start) > budgetMillis) {
                return new TagSearch(Stop.TIME_BUDGET, RunPart.NOT_FOUND, -1, lastNewline, read.bytes);
            }
            long from = Math.max(0, end - Math.min(CHUNK, room));
            int n = (int) (to - from);
            if (TelemetryFaults.readFails(file)) {
                return new TagSearch(Stop.READ_ERROR, RunPart.NOT_FOUND, -1, lastNewline, read.bytes);
            }
            int got = readFully(ch, buf, from, n, read);
            if (got < n) {
                return new TagSearch(Stop.READ_ERROR, RunPart.NOT_FOUND, -1, lastNewline, read.bytes);
            }
            int window = (int) (end - from);
            for (int i = window - 1; i >= 0 && lastNewline < 0; i--) {
                if (buf[i] == '\n') {
                    lastNewline = from + i;
                }
            }
            long[] last = {-1};
            String[] lastTag = {null};
            TelemetryRunTag.ByteScan scan = new TelemetryRunTag.ByteScan((tag, at) -> {
                if (at < window && at > last[0]) { // a marker starting past the window was seen by the later one
                    last[0] = at;
                    lastTag[0] = tag;
                }
            });
            scan.feed(buf, 0, n);
            if (to == limit) {
                scan.finish(); // the range ends here: a tag cut off by the attach offset is unreadable
            }
            if (last[0] >= 0) {
                RunPart part = runTag.equals(lastTag[0]) ? RunPart.OWN : RunPart.OTHER_TAG;
                return new TagSearch(Stop.NONE, part, from + last[0], lastNewline, read.bytes);
            }
            end = from;
            drain.advance(n);
        }
        return new TagSearch(Stop.NONE, RunPart.NO_TAG, -1, lastNewline, read.bytes);
    }

    /**
     * Reads the complete lines after this run's tag line, forward to the last line end before the attach offset (a line
     * cut by the attach offset is not read), at most {@code allowance} bytes (what the search left of the one read
     * budget, ZAR-686 F2); the time budget applies after the first 1 MiB.
     */
    private static ReadReport readOwnPart(LogSource ch, Path file, TagSearch found, LogSelector selector,
                                          long allowance, long budgetMillis, long start, BooleanSupplier cancelled,
                                          LongSupplier nanoClock, Drain drain) {
        long from = found.markerPos();
        long end = found.lastNewline() > from ? found.lastNewline() + 1 : from;
        TextLogScanner scanner = new TextLogScanner((e, pos) -> selector.acceptText(e, true));
        byte[] buf = new byte[CHUNK];
        long pos = from;
        ReadCount read = new ReadCount(); // every byte a channel read returned, also those of a read that then threw
        boolean inTagLine = true; // the tag line itself is never read into anything
        Stop stop = Stop.NONE;
        try {
            while (pos < end) {
                if (cancelled.getAsBoolean()) {
                    stop = Stop.CANCELLED;
                    break;
                }
                long rel = pos - from; // the bytes this read has read so far
                if (rel >= allowance) {
                    stop = Stop.READ_BUDGET;
                    break;
                }
                if (rel >= PRE_ATTACH_FULL_BYTES && millisSince(nanoClock, start) > budgetMillis) {
                    stop = Stop.TIME_BUDGET;
                    break;
                }
                long want = Math.min(Math.min(CHUNK, end - pos), allowance - rel);
                if (rel < PRE_ATTACH_FULL_BYTES) {
                    want = Math.min(want, PRE_ATTACH_FULL_BYTES - rel);
                }
                if (TelemetryFaults.readFails(file)) {
                    throw new IOException("read fault (self-test)");
                }
                int n = readFully(ch, buf, pos, (int) want, read);
                if (n <= 0) {
                    stop = Stop.READ_ERROR; // the file is shorter than when the tag was found
                    break;
                }
                int skip = 0;
                if (inTagLine) {
                    while (skip < n && buf[skip] != '\n') {
                        skip++;
                    }
                    if (skip < n) {
                        skip++;
                        inTagLine = false;
                    }
                }
                if (skip < n) {
                    scanner.feed(buf, skip, n - skip);
                }
                pos += n;
                drain.advance(n);
            }
        } catch (IOException e) {
            stop = Stop.READ_ERROR;
        }
        scanner.finish();
        long notRead = stop == Stop.NONE ? 0 : end - from - read.bytes;
        if (scanner.overlongLines() > 0) {
            selector.writeMarker(CutMarker.LINE_CAP, scanner.overlongLines(), scanner.overlongBytes(),
                    CutMarker.PRE_ATTACH_SEQ_BASE, CutMarker.PRE_ATTACH_SEQ_BASE);
        }
        if (stop != Stop.NONE) {
            String kind = stop == Stop.TIME_BUDGET ? CutMarker.TIME_BUDGET : CutMarker.READ_BUDGET;
            selector.writeMarker(kind, -1, notRead, CutMarker.PRE_ATTACH_SEQ_BASE, CutMarker.PRE_ATTACH_SEQ_BASE);
        }
        return new ReadReport(stop, RunPart.OWN, found.scanned(), read.bytes, notRead, scanner.linesSeen(),
                scanner.overlongLines(), scanner.overlongBytes(), millisSince(nanoClock, start));
    }

    /**
     * Reads {@code n} bytes at {@code position} into {@code buf}; returns how many there were (fewer at the end). Each
     * successful channel read is added to {@code read} before the next one, so a later read that throws leaves the
     * bytes already returned counted.
     */
    private static int readFully(LogSource ch, byte[] buf, long position, int n, ReadCount read) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
        int total = 0;
        while (bb.hasRemaining()) {
            int r = ch.read(bb, position + total);
            if (r <= 0) {
                break; // the end of the file (a positional read of a file returns at least one byte otherwise)
            }
            total += r;
            read.bytes += r;
        }
        return total;
    }

    /** Bytes the channel reads of one phase of a pre-attach read have returned so far. */
    private static final class ReadCount {
        long bytes;
    }

    /** A positional read of the log; the file's channel in production, wrapped by a self-test to break a read. */
    interface LogSource extends java.io.Closeable {
        int read(ByteBuffer dst, long position) throws IOException;
    }

    /** Opens the log for a pre-attach read. */
    @FunctionalInterface
    interface SourceOpener {
        LogSource open(Path file) throws IOException;
    }

    /**
     * {@code source}, with a close that does not throw (ZAR-692 R7-F2-E1). The log is only read: when it is closed,
     * every byte its reads returned is counted and the content and markers are written, so a failing close changes
     * nothing of the result and must not replace it.
     */
    private static LogSource closingQuietly(LogSource source) {
        return new LogSource() {
            @Override
            public int read(ByteBuffer dst, long position) throws IOException {
                return source.read(dst, position);
            }

            @Override
            public void close() {
                try {
                    source.close();
                } catch (IOException ignored) {
                    // Nothing to do: the read is over and its result already stands.
                }
            }
        };
    }

    private static LogSource openChannel(Path file) throws IOException {
        FileChannel ch = FileChannel.open(file, StandardOpenOption.READ);
        return new LogSource() {
            @Override
            public int read(ByteBuffer dst, long position) throws IOException {
                return ch.read(dst, position);
            }

            @Override
            public void close() throws IOException {
                ch.close();
            }
        };
    }

    /** Runs the caller's queue drain about every 4 MiB of file read. */
    private static final class Drain {
        private final @Nullable Runnable run;
        private long since;

        Drain(@Nullable Runnable run) {
            this.run = run;
        }

        void advance(long bytes) {
            since += bytes;
            if (run != null && since >= DRAIN_EVERY_BYTES) {
                since = 0;
                run.run();
            }
        }
    }

    // ------------------------------------------------------------------ 2. fallback tail reader

    /** Limits of the fallback tail reader; a rate of 0 or less means unpaced (tests). */
    public record TailLimits(long bytesPerSecond, long sessionBytes, long maxLagBytes) {
        public static TailLimits standard() {
            return new TailLimits(TAIL_RATE_BYTES_PER_SECOND, TAIL_SESSION_BYTES, TAIL_MAX_LAG_BYTES);
        }
    }

    /**
     * The fallback when the appender cannot be attached: a bounded tail reader of the current log. It reads only
     * bytes appended after {@code startOffset} (the length when the session opened, after this run's tag line), at most
     * {@code bytesPerSecond} and {@code sessionBytes} in total; when the unread backlog exceeds {@code maxLagBytes} it
     * skips ahead to the newest {@code maxLagBytes} and writes a {@code read_budget} marker with the skipped bytes. When
     * the file is rolled or truncated it stops for good (a {@code read_budget} marker): the new file is not known to
     * hold only this run's lines (ZAR-676 R4-T1). {@link #poll} runs on the telemetry thread.
     */
    public static final class TailReader implements AutoCloseable {
        private final Path file;
        private final LogSelector selector;
        private final TailLimits limits;
        private final LongSupplier nanoClock;
        private final TextLogScanner scanner;
        private long offset;
        private long totalRead;
        private long skippedTotal;
        private long lastPollNanos;
        private boolean exhausted;
        private boolean alignToLine;

        public TailReader(Path file, long startOffset, LogSelector selector, TailLimits limits,
                          LongSupplier nanoClock) {
            this.file = file;
            this.offset = startOffset;
            this.selector = selector;
            this.limits = limits;
            this.nanoClock = nanoClock;
            this.lastPollNanos = nanoClock.getAsLong();
            this.scanner = new TextLogScanner((e, pos) -> selector.acceptText(e, false));
        }

        public long bytesRead() {
            return totalRead;
        }

        public long bytesSkipped() {
            return skippedTotal;
        }

        public boolean exhausted() {
            return exhausted;
        }

        /** Reads what the rate and session budgets allow; returns the bytes read by this call. */
        public long poll(BooleanSupplier cancelled) {
            return poll(cancelled, Long.MAX_VALUE);
        }

        /**
         * As above, never past {@code limitOffset}: the capture passes the length it measured before it read the name
         * boundary, so every byte read was logged before that boundary was read (ZAR-673 T2).
         */
        public long poll(BooleanSupplier cancelled, long limitOffset) {
            if (exhausted || !Files.isRegularFile(file)) {
                return 0;
            }
            long now = nanoClock.getAsLong();
            long size = Math.min(currentLength(file), Math.max(offset, limitOffset));
            if (size < offset) {
                // The file was rolled or truncated: what it holds now is not known to be this run's alone, so the
                // reader stops instead of starting again from its beginning (ZAR-676 R4-T1); what it already read
                // from the old file is this run's and is flushed by close().
                exhausted = true;
                selector.writeMarker(CutMarker.READ_BUDGET, -1, -1, CutMarker.UNKNOWN_SEQ, CutMarker.UNKNOWN_SEQ);
                return 0;
            }
            long backlog = size - offset;
            long remaining = limits.sessionBytes() - totalRead;
            long allowance = limits.bytesPerSecond() <= 0 ? Long.MAX_VALUE : Math.min(
                    (long) ((now - lastPollNanos) / 1e9 * limits.bytesPerSecond()), 4L * limits.bytesPerSecond());
            lastPollNanos = now;
            if (backlog <= 0) {
                return 0;
            }
            if (backlog > limits.maxLagBytes()) {
                long keep = Math.min(limits.maxLagBytes(), Math.max(0, remaining));
                long newOffset = size - keep;
                long skipped = newOffset - offset;
                skippedTotal += skipped;
                selector.writeMarker(CutMarker.READ_BUDGET, -1, skipped, CutMarker.UNKNOWN_SEQ,
                        CutMarker.UNKNOWN_SEQ);
                offset = newOffset;
                scanner.discardPartial(offset);
                alignToLine = offset > 0;
                backlog = size - offset;
                if (keep <= 0) {
                    exhausted = true;
                    return 0;
                }
            }
            long toRead = Math.min(Math.min(backlog, allowance), remaining);
            long readNow = 0;
            byte[] buf = new byte[CHUNK];
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
                ch.position(offset);
                ByteBuffer bb = ByteBuffer.wrap(buf);
                while (readNow < toRead) {
                    if (cancelled.getAsBoolean()) {
                        break;
                    }
                    if (TelemetryFaults.readFails(file)) {
                        throw new IOException("read fault (self-test)");
                    }
                    bb.clear();
                    bb.limit((int) Math.min(CHUNK, toRead - readNow));
                    int n = ch.read(bb);
                    if (n <= 0) {
                        break;
                    }
                    int from = 0;
                    if (alignToLine) {
                        while (from < n && buf[from] != '\n') {
                            from++;
                        }
                        if (from < n) {
                            from++;
                            alignToLine = false;
                        }
                    }
                    if (from < n) {
                        scanner.feed(buf, from, n - from);
                    }
                    readNow += n;
                    offset += n;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            totalRead += readNow;
            if (totalRead >= limits.sessionBytes()) {
                exhausted = true;
                selector.writeMarker(CutMarker.READ_BUDGET, -1, Math.max(-1, currentLength(file) - offset),
                        CutMarker.UNKNOWN_SEQ, CutMarker.UNKNOWN_SEQ);
            }
            return readNow;
        }

        /** Flushes the last event; call when the session ends. */
        @Override
        public void close() {
            scanner.finish();
            if (scanner.overlongLines() > 0) {
                selector.writeMarker(CutMarker.LINE_CAP, scanner.overlongLines(), scanner.overlongBytes(),
                        CutMarker.UNKNOWN_SEQ, CutMarker.UNKNOWN_SEQ);
            }
        }
    }

    private static long millisSince(LongSupplier nanoClock, long startNanos) {
        return (nanoClock.getAsLong() - startNanos) / 1_000_000;
    }
}
