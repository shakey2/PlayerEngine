package com.player2.playerengine.telemetry.collect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Builds the session log extract (the {@code log_extract.txt} member) from the spool at save-and-quit, within the
 * plan's finalisation budgets: at most {@link #MAX_EXTRACT_BYTES} expanded and {@link #MAX_EXTRACT_LINES} lines, one
 * streaming read of at most {@link #SPOOL_READ_CAP_BYTES}, at most {@link #TIME_BUDGET_MILLIS}, and a heap that
 * holds only the bounded buffers below (never the whole spool as strings).
 *
 * <p>Selection when the spool is over the extract cap (plan section 6.2): the head, then the lines around each K2
 * event (latest first), then the newest tail; one {@code bundle_cap} cut marker states what is left out, and a
 * {@code ring_overflow} marker states what the spool ring dropped. Cancellation (the {@code cancelled} supplier)
 * returns an interrupted result without text.
 */
public final class LogExtractBuilder {

    public static final long MAX_EXTRACT_BYTES = 2L * 1024 * 1024;
    public static final int MAX_EXTRACT_LINES = 20_000;
    public static final long SPOOL_READ_CAP_BYTES = LogSpool.TOTAL_CAP_BYTES + 64 * 1024;
    public static final long TIME_BUDGET_MILLIS = 10_000;

    static final long HEAD_BYTES = 504L * 1024;
    static final int HEAD_LINES = 3_900;
    static final long K2_BYTES = 640L * 1024;
    static final int K2_LINES = 7_900;
    static final long TAIL_BYTES = 768L * 1024;
    static final int TAIL_LINES = 7_900;
    static final int MAX_MARKERS = 300;
    private static final long MARKER_RESERVE = 512;
    static final int COMPRESSED_MARGIN = 4 * 1024;
    private static final long PROBE_INTERVAL_BYTES = 256L * 1024;

    private LogExtractBuilder() {
    }

    /**
     * @param probe optional hook called about every 256 KiB of spool read (tests sample the heap here); may be null
     */
    public static LogExtract build(LogSpool spool, LogSelector selector, BooleanSupplier cancelled,
                                   LongSupplier nanoClock, Runnable probe) {
        return build(spool, selector, cancelled, nanoClock, probe, MAX_EXTRACT_BYTES, null, new long[1]);
    }

    /**
     * Builds the extract so that its gzip form fits {@code compressedCapBytes} (the bundle writer's cap for the member,
     * less a margin): when the first build is too large the expanded cap is lowered in proportion and the spool is read
     * again (only when the cap is exceeded; the summary reports the passes and all bytes read).
     */
    public static LogExtract buildWithinCompressedCap(LogSpool spool, LogSelector selector, int compressedCapBytes,
                                                      BooleanSupplier cancelled, LongSupplier nanoClock, Runnable probe) {
        return buildWithinCompressedCap(spool, selector, compressedCapBytes, cancelled, nanoClock, probe, null);
    }

    /**
     * As above; every line read from the spool (and every repeat summary) first passes {@code lineFilter} (the
     * extraction's name guard, ZAR-656 R3), so the caps are applied to the text that is actually handed on. A null
     * result leaves the line out. A null filter keeps every line as spooled.
     */
    public static LogExtract buildWithinCompressedCap(LogSpool spool, LogSelector selector, int compressedCapBytes,
                                                      BooleanSupplier cancelled, LongSupplier nanoClock, Runnable probe,
                                                      java.util.function.UnaryOperator<String> lineFilter) {
        return buildWithinCompressedCap(spool, selector, compressedCapBytes, cancelled, nanoClock, probe, lineFilter,
                null);
    }

    /**
     * As above; {@code changedLines} (may be null) receives how many spool lines and repeat lines {@code lineFilter}
     * changed in the pass that built the returned extract (each pass reads the spool again, so this is counted once).
     */
    public static LogExtract buildWithinCompressedCap(LogSpool spool, LogSelector selector, int compressedCapBytes,
                                                      BooleanSupplier cancelled, LongSupplier nanoClock, Runnable probe,
                                                      java.util.function.UnaryOperator<String> lineFilter,
                                                      java.util.function.LongConsumer changedLines) {
        long maxBytes = MAX_EXTRACT_BYTES;
        long totalRead = 0;
        int passes = 0;
        long target = Math.max(1024, compressedCapBytes - COMPRESSED_MARGIN);
        long[] changed = new long[1];
        while (true) {
            changed[0] = 0;
            LogExtract ex = build(spool, selector, cancelled, nanoClock, probe, maxBytes, lineFilter, changed);
            passes++;
            if (!ex.complete()) {
                return ex;
            }
            totalRead += ((Number) ex.summary().get("bytes_read")).longValue();
            long gz = gzipSize(ex.text());
            if (gz <= target || passes >= 6 || maxBytes <= 4096) {
                ex.summary().put("compressed_bytes", gz);
                ex.summary().put("compressed_cap_bytes", compressedCapBytes);
                ex.summary().put("passes", passes);
                ex.summary().put("bytes_read", totalRead);
                if (changedLines != null) {
                    changedLines.accept(changed[0]);
                }
                return ex;
            }
            maxBytes = Math.max(4096, (long) (ex.text().length * (target / (double) gz) * 0.9));
        }
    }

    static long gzipSize(byte[] text) {
        long[] count = new long[1];
        try (java.util.zip.GZIPOutputStream out = new java.util.zip.GZIPOutputStream(new java.io.OutputStream() {
            @Override
            public void write(int b) {
                count[0]++;
            }

            @Override
            public void write(byte[] b, int off, int len) {
                count[0] += len;
            }
        })) {
            out.write(text);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return count[0];
    }

    private static LogExtract build(LogSpool spool, LogSelector selector, BooleanSupplier cancelled,
                                    LongSupplier nanoClock, Runnable probe, long maxExtractBytes,
                                    java.util.function.UnaryOperator<String> lineFilter, long[] changed) {
        long startNanos = nanoClock.getAsLong();
        State st = new State();
        boolean[] stopped = new boolean[2]; // [0] cancelled, [1] time budget
        long[] sinceProbe = new long[1];
        long bytesRead = spool.readLines((kind, seq, text) -> {
            if (cancelled.getAsBoolean()) {
                stopped[0] = true;
                return false;
            }
            if ((nanoClock.getAsLong() - startNanos) / 1_000_000 > TIME_BUDGET_MILLIS) {
                stopped[1] = true;
                return false;
            }
            String kept = lineFilter == null || kind == 'M' ? text : lineFilter.apply(text);
            if (kept != null) {
                if (!kept.equals(text)) {
                    changed[0]++;
                }
                st.add(kind, seq, kept);
            }
            sinceProbe[0] += text.length() + 8;
            if (probe != null && sinceProbe[0] >= PROBE_INTERVAL_BYTES) {
                sinceProbe[0] = 0;
                probe.run();
            }
            return true;
        });
        if (stopped[0]) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("complete", false);
            summary.put("interrupted", true);
            summary.put("bytes_read", bytesRead);
            return new LogExtract(false, null, 0, summary);
        }
        if (probe != null) {
            probe.run();
        }

        List<ExtractLine> fixed = new ArrayList<>(st.markers);
        List<String> budgetsHit = new ArrayList<>();
        int idx = st.nextIdx;
        LogSpool.CutInfo cut = spool.cutInfo();
        if (cut != null) {
            fixed.add(markerLine(st.lastHeadSeq, st.lastHeadIdx, CutMarker.format(CutMarker.RING_OVERFLOW,
                    cut.droppedLines(), cut.droppedBytes(), cut.fromSeq(), cut.toSeq())));
            budgetsHit.add(CutMarker.RING_OVERFLOW);
        }
        if (stopped[1]) {
            fixed.add(markerLine(Long.MAX_VALUE - 2, idx++, CutMarker.format(CutMarker.TIME_BUDGET, -1, -1,
                    CutMarker.UNKNOWN_SEQ, CutMarker.UNKNOWN_SEQ)));
            budgetsHit.add(CutMarker.TIME_BUDGET);
        }
        for (String repeat : selector.repeatSummaryLines()) {
            String kept = lineFilter == null ? repeat : lineFilter.apply(repeat);
            if (kept != null) {
                if (!kept.equals(repeat)) {
                    changed[0]++;
                }
                fixed.add(new ExtractLine(Long.MAX_VALUE - 1, idx++, 'R', kept));
            }
        }

        List<Iterable<ExtractLine>> groups = new ArrayList<>();
        groups.add(st.head);
        groups.add(ExtractAssembler.newestFirst(st.k2));
        groups.add(ExtractAssembler.newestFirst(st.k3));
        groups.add(ExtractAssembler.newestFirst(st.tail));
        // One line and a few hundred bytes stay reserved for the bundle_cap marker.
        ExtractAssembler.Output out = ExtractAssembler.assemble(groups, fixed, maxExtractBytes - MARKER_RESERVE,
                MAX_EXTRACT_LINES - 1, st.evicted);
        long keptBytes = out.bytes;
        if (out.dropped.lines > 0) {
            String marker = CutMarker.format(CutMarker.BUNDLE_CAP, out.dropped.lines, out.dropped.bytes,
                    out.dropped.minSeq, out.dropped.maxSeq);
            ExtractLine cap = markerLine(st.lastHeadSeq == Long.MIN_VALUE ? 0 : st.lastHeadSeq, st.lastHeadIdx,
                    marker);
            ExtractAssembler.insertSorted(out.admitted, cap);
            keptBytes += cap.size();
            budgetsHit.add(CutMarker.BUNDLE_CAP);
        }
        byte[] text = ExtractAssembler.render(out.admitted, keptBytes);
        int lines = out.admitted.size();
        long elapsedMillis = (nanoClock.getAsLong() - startNanos) / 1_000_000;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("complete", true);
        Map<String, Object> bounds = new LinkedHashMap<>();
        bounds.put("max_extract_bytes", maxExtractBytes);
        bounds.put("max_lines", MAX_EXTRACT_LINES);
        bounds.put("spool_read_cap_bytes", SPOOL_READ_CAP_BYTES);
        bounds.put("time_budget_ms", TIME_BUDGET_MILLIS);
        bounds.put("head_bytes", HEAD_BYTES);
        bounds.put("k2_context_bytes", K2_BYTES);
        bounds.put("tail_bytes", TAIL_BYTES);
        summary.put("bounds", bounds);
        summary.put("bytes_read", bytesRead);
        summary.put("lines_read", st.linesRead);
        summary.put("lines_kept", lines);
        summary.put("bytes_kept", text.length);
        summary.put("lines_dropped", out.dropped.lines);
        summary.put("bytes_dropped", out.dropped.bytes);
        summary.put("budgets_hit", budgetsHit);
        summary.put("elapsed_ms", elapsedMillis);
        summary.put("peak_held_bytes", st.peakHeldBytes);
        summary.put("selection", selector.stats().toMap());
        summary.put("redactions", selector.redactor().counts());
        summary.put("scrubs", selector.scrubber().counts());
        return new LogExtract(true, text, lines, summary);
    }

    private static ExtractLine markerLine(long seq, int idx, String text) {
        return new ExtractLine(seq, idx, 'M', text);
    }

    /** The bounded buffers filled by the single pass over the spool. */
    private static final class State {
        final List<ExtractLine> head = new ArrayList<>();
        final ArrayDeque<ExtractLine> k2 = new ArrayDeque<>();
        final ArrayDeque<ExtractLine> k3 = new ArrayDeque<>();
        final ArrayDeque<ExtractLine> tail = new ArrayDeque<>();
        final List<ExtractLine> markers = new ArrayList<>();
        final ExtractAssembler.Dropped evicted = new ExtractAssembler.Dropped();
        long headBytes;
        boolean headFull;
        long k23Bytes;
        long tailBytes;
        long heldBytes;
        long peakHeldBytes;
        long linesRead;
        int nextIdx;
        long lastHeadSeq = Long.MIN_VALUE;
        int lastHeadIdx;

        void add(char kind, long seq, String text) {
            linesRead++;
            ExtractLine l = new ExtractLine(seq, nextIdx++, kind, text);
            if (kind == 'M') {
                if (markers.size() < MAX_MARKERS) {
                    l.refs = 1;
                    markers.add(l);
                    hold(l.size());
                } else {
                    hold(l.size());
                    evict(l);
                }
                return;
            }
            if (!headFull && headBytes + l.size() <= HEAD_BYTES && head.size() < HEAD_LINES) {
                l.refs = 1;
                head.add(l);
                headBytes += l.size();
                lastHeadSeq = Math.max(lastHeadSeq, seq);
                lastHeadIdx = l.idx;
                hold(l.size());
                return;
            }
            headFull = true;
            if (kind == '2' || kind == '3') {
                ArrayDeque<ExtractLine> q = kind == '2' ? k2 : k3;
                l.refs++;
                q.addLast(l);
                k23Bytes += l.size();
                hold(l.size());
                trimK23();
            }
            l.refs++;
            tail.addLast(l);
            tailBytes += l.size();
            if (kind != '2' && kind != '3') {
                hold(l.size());
            }
            while (tailBytes > TAIL_BYTES || tail.size() > TAIL_LINES) {
                ExtractLine old = tail.removeFirst();
                tailBytes -= old.size();
                release(old);
            }
        }

        private void trimK23() {
            while (k23Bytes > K2_BYTES || k2.size() + k3.size() > K2_LINES) {
                ExtractLine old = !k3.isEmpty() ? k3.removeFirst() : k2.removeFirst();
                k23Bytes -= old.size();
                release(old);
            }
        }

        private void release(ExtractLine l) {
            l.refs--;
            if (l.refs <= 0) {
                evict(l);
            }
        }

        private void evict(ExtractLine l) {
            if (!l.droppedCounted) {
                l.droppedCounted = true;
                evicted.note(l);
            }
            heldBytes -= l.size();
        }

        private void hold(long n) {
            heldBytes += n;
            peakHeldBytes = Math.max(peakHeldBytes, heldBytes);
        }

    }
}
