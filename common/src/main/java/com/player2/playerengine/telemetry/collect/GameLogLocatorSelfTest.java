package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.NEVER;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.anyLineContains;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.lines;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.metric;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.mib;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * Plan checks P2 (huge logs) and the WS3 exit: generated logs of 10 KB, 50 MB and 2 GB streamed through the appender
 * path and the fallback tail reader produce extracts within caps, with cut markers, kept-line rules, finalisation in
 * at most 10 s and at most 8 MiB of live heap. The pre-attach read reads only this run's own part of the current log
 * (ZAR-676 R4-T1): on a 2 GB log that earlier runs wrote it reads the lines after this run's tag line and nothing else;
 * another run's tag after it, a missing tag, a 200 MB range, an overlong line, a tag hidden in an overlong line, the
 * time budget and cancellation end it with a marker, within its budgets. A read error after real bytes came back (in the
 * search or in the read after it, after a whole window or part of a channel read) keeps every byte returned in the
 * report (ZAR-690 R6-F2-E1); a close of the log that throws after that keeps the result (ZAR-692 R7-F2-E1). The tail
 * reader stops when the file is rolled.
 * An interrupted extraction leaves nothing that is treated as complete. Large logs are generated in a temp folder and
 * never kept.
 */
public final class GameLogLocatorSelfTest {

    private static final long KB10 = 10L * 1024;
    private static final long MB50 = 50L << 20;
    private static final long GB2 = 2L << 30;
    private static final long MIB = 1L << 20;
    private static final long HEAP_LIMIT = 8 * MIB;
    private static final long FINALISE_LIMIT_MILLIS = 10_000;
    private static final long SEARCH_BUDGET = GameLogLocator.PRE_ATTACH_FULL_BYTES
            + GameLogLocator.PRE_ATTACH_BUDGET_BYTES;
    /** This run's tag, and another run's, as their start-up lines carry them. */
    private static final String OWN_TAG = TelemetryRunTag.newTag();
    private static final String OTHER_TAG = TelemetryRunTag.newTag();
    private static final String UNKNOWN_MARKER = CutMarker.PREFIX
            + "kind=read_budget dropped_lines=? dropped_bytes=? from_seq=pre to_seq=pre";

    private GameLogLocatorSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("GameLogLocatorSelfTest: PASS");
    }

    public static void run() {
        Path dir = TelemetrySelfTestSupport.tempDir("logs");
        try {
            for (long size : new long[] {KB10, MB50, GB2}) {
                appenderStream(size);
            }
            byte[][] blocks = TelemetrySelfTestSupport.textBlocks(true, 4, (int) MIB);
            for (long size : new long[] {KB10, MB50, GB2}) {
                tailReaderFile(dir, size, blocks);
            }
            tailReaderLimits(dir, blocks);
            tailReaderStopsAtRoll(dir);
            preAttach200Mb(dir, blocks);
            preAttachSharedBudget(dir, blocks);
            preAttachReadErrors(dir, blocks);
            preAttachCloseErrors(dir, blocks);
            preAttachTimeBudget(dir, blocks);
            overlongLines(dir);
            interruption(dir, blocks);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static String label(long size) {
        return size == KB10 ? "10 KB" : size == MB50 ? "50 MB" : "2 GB";
    }

    private static LogSelector newSelector(LineSink sink) {
        return new LogSelector(sink, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
    }

    /** A run's start-up line with its tag, as {@code PlayerEngineClient} logs it. */
    private static byte[] tagLine(String tag) {
        return ("[22Nov2026 10:00:00.000] [Render thread/INFO] [PlayerEngine/]: " + TelemetryRunTag.line(tag) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Where the marker stands in a tag line: the pre-attach read starts there and skips the rest of that line. */
    private static long markerOffset() {
        return new String(tagLine(OWN_TAG), StandardCharsets.UTF_8).indexOf(TelemetryRunTag.MARKER);
    }

    private static byte[] warn(String logger, String message) {
        return ("[22Nov2026 10:00:01.000] [main/WARN] [" + logger + "/]: " + message + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static void append(Path file, byte[]... parts) throws IOException {
        try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (byte[] p : parts) {
                out.write(p);
            }
        }
    }

    /** A spool that counts the lines it is handed (only the read after this run's tag line writes any). */
    private static final class CountingSink implements LineSink {
        final LogSpool spool;
        final AtomicLong lines = new AtomicLong();

        CountingSink(LogSpool spool) {
            this.spool = spool;
        }

        @Override
        public void write(char kind, long seq, String text, long sourcePos) {
            lines.incrementAndGet();
            spool.write(kind, seq, text, sourcePos);
        }
    }

    // ------------------------------------------------------------------ appender path

    private static void appenderStream(long target) {
        Path dir = TelemetrySelfTestSupport.tempDir("appender");
        try (LogSpool spool = new LogSpool(dir.resolve("spool"))) {
            TelemetrySelfTestSupport.SyntheticLog gen = new TelemetrySelfTestSupport.SyntheticLog(true);
            TelemetrySelfTestSupport.Ev e = new TelemetrySelfTestSupport.Ev();
            LogSelector selector = newSelector(spool);
            TelemetryLogTap tap = TelemetryLogTap.unattached();
            TelemetrySelfTestSupport.HeapProbe streamHeap = new TelemetrySelfTestSupport.HeapProbe();
            long start = System.nanoTime();
            tap.offerFields("com.player2.playerengine.Sentinel", LogSelector.WARN, "main", 0, "SENTINEL_FIRST", null);
            long n = 0;
            long bytes = 0;
            while (bytes < target) {
                gen.fill(n, e);
                tap.offerFields(e.logger, e.level, e.thread, n, e.message, e.thrown);
                bytes += e.textBytes;
                n++;
                if ((n & 511) == 0) {
                    tap.drainTo(selector, 4_096);
                }
                if ((n & ((1 << 22) - 1)) == 0) {
                    streamHeap.run();
                }
            }
            tap.offerFields("com.player2.playerengine.Sentinel", LogSelector.WARN, "main", n, "SENTINEL_LAST", null);
            tap.drainTo(selector, 4_096);
            streamHeap.run();
            spool.flush();
            long streamMillis = (System.nanoTime() - start) / 1_000_000;

            TelemetrySelfTestSupport.HeapProbe finHeap = new TelemetrySelfTestSupport.HeapProbe();
            long finStart = System.nanoTime();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, finHeap);
            long finMillis = (System.nanoTime() - finStart) / 1_000_000;
            List<String> out = lines(ex.text());

            require(ex.complete(), label(target) + ": complete");
            require(ex.text().length <= LogExtractBuilder.MAX_EXTRACT_BYTES && out.size() <= LogExtractBuilder.MAX_EXTRACT_LINES,
                    label(target) + ": extract within caps: " + ex.text().length + " bytes, " + out.size() + " lines");
            require(finMillis <= FINALISE_LIMIT_MILLIS, label(target) + ": finalisation " + finMillis + " ms > 10 s");
            require(finHeap.peakBytes() <= HEAP_LIMIT, label(target) + ": finalisation heap " + mib(finHeap.peakBytes()));
            long specified = ((Number) ex.summary().get("bytes_read")).longValue();
            require(specified <= LogExtractBuilder.SPOOL_READ_CAP_BYTES, "bytes read within the spool cap: " + specified);
            require(anyLineContains(out, "SENTINEL_FIRST") && anyLineContains(out, "SENTINEL_LAST"),
                    label(target) + ": the head and the newest K2 lines are kept");
            require(target == KB10 || anyLineContains(out, "Request problem"), label(target) + ": K2 lines kept");
            // K1-K4 rules hold on the stream: nothing from vanilla INFO or other mods' INFO, no chat, caps respected.
            require(!anyLineContains(out, "net.minecraft.server.level.ServerLevel")
                            && !anyLineContains(out, "othermod.Core") && !anyLineContains(out, "[CHAT]")
                            && !anyLineContains(out, "Someone"), label(target) + ": non-mod INFO and chat never appear");
            LogSelector.Stats st = selector.stats();
            require(st.keptK1Lines <= LogSelector.K1_LINE_CAP && st.keptK4Lines <= LogSelector.K4_LINE_CAP
                    && st.keptK3Lines <= LogSelector.K3_LINE_CAP, label(target) + ": caps: " + st.toMap());
            require(st.discardedNonMod > 0 && tap.chatDropped() > 0 || target == KB10, "discards were counted: " + st.toMap());
            boolean cut = anyLineContains(out, "kind=ring_overflow") || anyLineContains(out, "kind=bundle_cap");
            if (target == KB10) {
                require(!cut && !anyLineContains(out, CutMarker.PREFIX), "10 KB: nothing is cut");
            } else {
                require(cut, label(target) + ": cut markers present");
                require(streamHeap.peakBytes() <= 16 * MIB, label(target) + ": streaming heap " + mib(streamHeap.peakBytes()));
            }
            metric("appender path " + label(target) + ": " + n + " events (" + mib(bytes) + " of log text) streamed in "
                    + streamMillis + " ms, stream heap " + mib(streamHeap.peakBytes()) + "; finalisation " + finMillis
                    + " ms, heap " + mib(finHeap.peakBytes()) + " (" + finHeap.samples() + " samples), spool read "
                    + mib(specified) + ", extract " + ex.text().length + " bytes / " + out.size() + " lines, kept K1/K2/K3/K4="
                    + st.keptK1Lines + "/" + st.keptK2Lines + "/" + st.keptK3Lines + "/" + st.keptK4Lines
                    + ", budgets_hit=" + ex.summary().get("budgets_hit"));
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    // ------------------------------------------------------------------ fallback tail reader

    private static void tailReaderFile(Path root, long size, byte[][] bigBlocks) throws IOException {
        Path file = root.resolve("tail-" + size + ".txt");
        byte[][] blocks = size < MIB ? TelemetrySelfTestSupport.textBlocks(true, 1, (int) size) : bigBlocks;
        long t0 = System.nanoTime();
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write("[22Nov2026 10:00:00.000] [main/WARN] [com.player2.playerengine.Sentinel/]: SENTINEL_FIRST_TEXT\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, size, blocks);
            out.write("[22Nov2026 10:59:59.999] [main/WARN] [com.player2.playerengine.Sentinel/]: SENTINEL_LAST_TEXT\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        long fileSize = Files.size(file);
        long genMillis = (System.nanoTime() - t0) / 1_000_000;
        Path spoolDir = root.resolve("tail-spool-" + size);
        try (LogSpool spool = new LogSpool(spoolDir)) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.TailReader reader = new GameLogLocator.TailReader(file, 0, selector,
                    new GameLogLocator.TailLimits(0, GameLogLocator.TAIL_SESSION_BYTES, GameLogLocator.TAIL_MAX_LAG_BYTES),
                    System::nanoTime);
            long start = System.nanoTime();
            int polls = 0;
            while (!reader.exhausted() && polls < 100) {
                polls++;
                if (reader.poll(NEVER) == 0) {
                    break;
                }
            }
            reader.close();
            long readMillis = (System.nanoTime() - start) / 1_000_000;
            spool.flush();
            TelemetrySelfTestSupport.HeapProbe heap = new TelemetrySelfTestSupport.HeapProbe();
            long finStart = System.nanoTime();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, heap);
            long finMillis = (System.nanoTime() - finStart) / 1_000_000;
            List<String> out = lines(ex.text());

            require(reader.bytesRead() <= GameLogLocator.TAIL_SESSION_BYTES, label(size) + ": session budget");
            require(ex.text().length <= LogExtractBuilder.MAX_EXTRACT_BYTES && out.size() <= LogExtractBuilder.MAX_EXTRACT_LINES,
                    label(size) + ": tail extract within caps");
            require(finMillis <= FINALISE_LIMIT_MILLIS && heap.peakBytes() <= HEAP_LIMIT, label(size)
                    + ": finalisation " + finMillis + " ms, heap " + mib(heap.peakBytes()));
            require(anyLineContains(out, "SENTINEL_LAST_TEXT"), label(size) + ": the newest K2 line is kept");
            require(ex.summary().get("bounds") instanceof java.util.Map<?, ?>, label(size) + ": the summary reports the bounds used");
            if (fileSize <= GameLogLocator.TAIL_MAX_LAG_BYTES) {
                require(reader.bytesRead() == fileSize && reader.bytesSkipped() == 0, label(size) + ": read everything");
                require(anyLineContains(out, "SENTINEL_FIRST_TEXT"), label(size) + ": the first K2 line is kept");
            } else {
                require(reader.bytesRead() <= GameLogLocator.TAIL_MAX_LAG_BYTES + GameLogLocator.PRE_ATTACH_FULL_BYTES,
                        label(size) + ": skipped ahead to the newest 64 MiB, read " + reader.bytesRead());
                require(reader.bytesSkipped() >= fileSize - GameLogLocator.TAIL_MAX_LAG_BYTES - 1, "skipped bytes counted");
                require(anyLineContains(out, CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes="
                        + reader.bytesSkipped()), label(size) + ": read_budget marker with the skipped bytes");
            }
            metric("tail reader " + label(size) + " (file " + mib(fileSize) + ", generated in " + genMillis + " ms): read "
                    + mib(reader.bytesRead()) + ", skipped " + mib(reader.bytesSkipped()) + " in " + readMillis
                    + " ms; finalisation " + finMillis + " ms, heap " + mib(heap.peakBytes()) + ", extract "
                    + ex.text().length + " bytes / " + out.size() + " lines, budgets_hit=" + ex.summary().get("budgets_hit"));
        }
        if (size == GB2) {
            preAttachOnHugeLog(root, file);
        }
        Files.delete(file);
    }

    private static void tailReaderLimits(Path root, byte[][] blocks) throws IOException {
        // Rate: 4 MiB/s with a fake clock that advances 2 s per poll reads at most 8 MiB per poll.
        Path file = root.resolve("tail-rate.txt");
        TelemetrySelfTestSupport.writeLogFile(file, 40 * MIB, blocks);
        AtomicLong clock = new AtomicLong();
        try (LogSpool spool = new LogSpool(root.resolve("tail-rate-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.TailReader reader = new GameLogLocator.TailReader(file, 0, selector,
                    GameLogLocator.TailLimits.standard(), clock::get);
            long total = 0;
            for (int poll = 1; poll <= 6; poll++) {
                clock.addAndGet(2_000_000_000L);
                long n = reader.poll(NEVER);
                require(n <= 8 * MIB + 1, "poll " + poll + " read " + n + " > 4 MiB/s x 2 s");
                total += n;
            }
            require(total > 40 * MIB - 8 * MIB && total <= 48 * MIB, "paced reading made progress: " + total);
            reader.close();
        }
        // Session budget: 10 MiB in total, then the reader stops for good and says so.
        Path grow = root.resolve("tail-grow.txt");
        Files.write(grow, new byte[0]);
        try (LogSpool spool = new LogSpool(root.resolve("tail-grow-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.TailReader reader = new GameLogLocator.TailReader(grow, 0, selector,
                    new GameLogLocator.TailLimits(0, 10 * MIB, 4 * MIB), System::nanoTime);
            for (int i = 0; i < 20 && !reader.exhausted(); i++) {
                Files.write(grow, blocks[i % blocks.length], java.nio.file.StandardOpenOption.APPEND);
                reader.poll(NEVER);
            }
            reader.close();
            require(reader.exhausted() && reader.bytesRead() >= 10 * MIB && reader.bytesRead() <= 10 * MIB + 64 * 1024,
                    "the session budget stops the reader: " + reader.bytesRead());
            long before = reader.bytesRead();
            Files.write(grow, blocks[0], java.nio.file.StandardOpenOption.APPEND);
            reader.poll(NEVER);
            require(reader.bytesRead() == before, "an exhausted reader reads nothing more");
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(anyLineContains(lines(ex.text()), "kind=read_budget"), "the exhausted session leaves a read_budget marker");
        }
        metric("tail reader limits: 4 MiB/s pacing and the per-session budget hold");
    }

    /**
     * ZAR-676 R4-T1: the log is rolled (or truncated) while the tail reader runs. The new file is not known to hold this
     * run's lines alone (another game started in the same folder writes its own there), so the reader stops with a
     * marker instead of reading the new file from its beginning.
     */
    private static void tailReaderStopsAtRoll(Path root) throws IOException {
        Path file = root.resolve("tail-roll.txt");
        Files.write(file, new byte[0]);
        try (LogSpool spool = new LogSpool(root.resolve("tail-roll-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.TailReader reader = new GameLogLocator.TailReader(file, 0, selector,
                    new GameLogLocator.TailLimits(0, GameLogLocator.TAIL_SESSION_BYTES, GameLogLocator.TAIL_MAX_LAG_BYTES),
                    System::nanoTime);
            append(file, warn("com.player2.playerengine.Worker", "OWN_RUN_LINE before the roll"),
                    warn("com.player2.playerengine.Worker", "OWN_RUN_LINE_TWO before the roll"));
            reader.poll(NEVER);
            // the roll: a new, shorter file, written by another game run
            Files.write(file, warn("com.player2.playerengine.Worker", "NEW_FILE_LINE"));
            require(reader.poll(NEVER) == 0 && reader.exhausted(), "a rolled file stops the reader");
            append(file, warn("com.player2.playerengine.Worker", "NEW_FILE_LATER of another run"));
            require(reader.poll(NEVER) == 0, "nothing is read after the roll");
            reader.close();
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(anyLineContains(out, "OWN_RUN_LINE before") && anyLineContains(out, "OWN_RUN_LINE_TWO")
                            && !anyLineContains(out, "NEW_FILE_LINE") && !anyLineContains(out, "NEW_FILE_LATER")
                            && anyLineContains(out, CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes=?"),
                    "the lines before the roll stay, none of the new file, one marker: " + out);
        }
        Files.delete(file);
        metric("tail reader: a rolled log stops it with a read_budget marker; the new file is never read");
    }

    // ------------------------------------------------------------------ pre-attach

    /**
     * ZAR-676 R4-T1 on the 2 GB log of {@link #tailReaderFile} (earlier runs wrote it; no roll at this run's start):
     * this run appends its tag line and its own lines. Only those are read; no earlier line reaches the spool, and the
     * search for the tag stops inside the last 64 KiB window. Another run's tag after it: nothing is read. This run's tag
     * missing from the range: the search stops at its 1 MiB + 64 MiB budget, nothing is read. Each ends with its marker,
     * within its budgets and the 8 MiB heap; the extract's summary reports the bounds used.
     */
    private static void preAttachOnHugeLog(Path root, Path file) throws IOException {
        long earlier = Files.size(file);
        append(file, tagLine(OWN_TAG), warn("com.player2.playerengine.Sentinel", "SENTINEL_OWN_PART first"),
                warn("com.player2.playerengine.Sentinel", "SENTINEL_OWN_PART last"));
        long attach = Files.size(file);
        try (LogSpool spool = new LogSpool(root.resolve("pre-huge-spool"))) {
            LogSelector selector = newSelector(spool);
            TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
            long start = System.nanoTime();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, attach, OWN_TAG, selector, NEVER,
                    System::nanoTime);
            long millis = (System.nanoTime() - start) / 1_000_000;
            long heapPeak = heap.stopAndGetPeak();
            long own = attach - earlier - markerOffset();
            require(r.part() == GameLogLocator.RunPart.OWN && r.stop() == GameLogLocator.Stop.NONE
                            && r.bytesRead() == own && r.bytesNotRead() == 0 && r.bytesScanned() >= own
                            && r.bytesScanned() <= 64 * 1024 && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                    "2 GB: exactly this run's part, from its tag to the attach offset (" + own + "): " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            List<String> out = lines(ex.text());
            require(anyLineContains(out, "SENTINEL_OWN_PART first") && anyLineContains(out, "SENTINEL_OWN_PART last")
                            && !anyLineContains(out, "SENTINEL_FIRST_TEXT") && !anyLineContains(out, "SENTINEL_LAST_TEXT")
                            && !anyLineContains(out, "Request problem") && !anyLineContains(out, TelemetryRunTag.MARKER)
                            && !anyLineContains(out, OWN_TAG),
                    "2 GB: this run's lines only, none of the earlier runs', no tag: " + out);
            require(ex.complete() && ex.summary().get("bounds") instanceof java.util.Map<?, ?> && heapPeak <= HEAP_LIMIT,
                    "2 GB: complete, bounds in the summary, heap " + mib(heapPeak));
            metric("pre-attach on a 2 GB log of earlier runs: searched " + r.bytesScanned() + " bytes, read "
                    + r.bytesRead() + " (this run's part) in " + millis + " ms, heap " + mib(heapPeak));
        }
        // another run's tag after this run's (two games writing the same file): nothing is read
        append(file, tagLine(OTHER_TAG), warn("com.player2.playerengine.Sentinel", "SENTINEL_OTHER_RUN"));
        try (LogSpool spool = new LogSpool(root.resolve("pre-huge-other-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    NEVER, System::nanoTime);
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(r.part() == GameLogLocator.RunPart.OTHER_TAG && r.bytesRead() == 0 && r.bytesNotRead() == -1
                            && !anyLineContains(out, "SENTINEL") && anyLineContains(out, UNKNOWN_MARKER),
                    "another run's tag after this run's: no pre-attach read, the marker only: " + r + " " + out);
        }
        // this run's tag is not in the range: the search stops at its budget; nothing is read
        try (LogSpool spool = new LogSpool(root.resolve("pre-huge-none-spool"))) {
            LogSelector selector = newSelector(spool);
            TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
            long start = System.nanoTime();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, earlier, OWN_TAG, selector, NEVER,
                    System::nanoTime);
            long millis = (System.nanoTime() - start) / 1_000_000;
            long heapPeak = heap.stopAndGetPeak();
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(r.part() == GameLogLocator.RunPart.NOT_FOUND && r.stop() == GameLogLocator.Stop.READ_BUDGET
                            && r.bytesScanned() <= SEARCH_BUDGET && r.bytesScanned() > SEARCH_BUDGET - 64 * 1024
                            && r.bytesRead() == 0 && millis <= GameLogLocator.PRE_ATTACH_MILLIS + 2_000
                            && heapPeak <= HEAP_LIMIT,
                    "2 GB without this run's tag: the search stops at 1 MiB + 64 MiB: " + r + ", " + millis + " ms, heap "
                            + mib(heapPeak));
            require(out.size() == 1 && anyLineContains(out, UNKNOWN_MARKER), "nothing but the marker: " + out);
            metric("pre-attach on 2 GB without this run's tag: searched " + mib(r.bytesScanned()) + " in " + millis
                    + " ms, heap " + mib(heapPeak) + ", nothing read (read_budget marker, counts unknown)");
        }
    }

    /**
     * A 200 MB pre-attach range that is this run's own (its tag line first): the search for the tag stops at its read
     * budget, so the range is not proven this run's and nothing is read. A 30 MB own range is read in full, its first
     * line kept.
     */
    private static void preAttach200Mb(Path root, byte[][] blocks) throws IOException {
        Path file = root.resolve("pre-attach-200.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write("[22Nov2026 10:00:00.000] [main/ERROR] [com.player2.playerengine.Sentinel/]: SENTINEL_PRE_FIRST\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, 200 * MIB, blocks);
        }
        long attachOffset = Files.size(file);
        try (LogSpool spool = new LogSpool(root.resolve("pre-spool"))) {
            LogSelector probing = newSelector(spool);
            TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
            long start = System.nanoTime();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, attachOffset, OWN_TAG, probing, NEVER,
                    System::nanoTime);
            long millis = (System.nanoTime() - start) / 1_000_000;
            long heapPeak = heap.stopAndGetPeak();
            require(r.stop() == GameLogLocator.Stop.READ_BUDGET && r.part() == GameLogLocator.RunPart.NOT_FOUND,
                    "200 MB range: the search stops at its read budget: " + r);
            require(r.bytesScanned() <= SEARCH_BUDGET && r.bytesScanned() > SEARCH_BUDGET - 64 * 1024
                    && r.bytesRead() == 0 && r.bytesNotRead() == -1, "searched <= 1 MiB + 64 MiB, read nothing: " + r);
            require(millis <= GameLogLocator.PRE_ATTACH_MILLIS + 2_000, "within its time budget: " + millis);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, probing, NEVER, System::nanoTime, null);
            List<String> out = lines(ex.text());
            require(!anyLineContains(out, "SENTINEL_PRE_FIRST") && anyLineContains(out, UNKNOWN_MARKER),
                    "no line, one read_budget marker with unknown counts");
            metric("pre-attach 200 MB: searched " + mib(r.bytesScanned()) + " in " + millis + " ms, tag not reached, "
                    + "nothing read (read_budget marker), heap during search " + mib(heapPeak));
            require(heapPeak <= HEAP_LIMIT, "pre-attach heap " + mib(heapPeak));
        }
        Files.delete(file);
        Path own = root.resolve("pre-attach-30.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(own), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write("[22Nov2026 10:00:00.000] [main/ERROR] [com.player2.playerengine.Sentinel/]: SENTINEL_OWN_FIRST\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, 30 * MIB, blocks);
        }
        try (LogSpool spool = new LogSpool(root.resolve("pre-30-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(own, Files.size(own), OWN_TAG, selector, NEVER,
                    System::nanoTime);
            long part = Files.size(own) - markerOffset();
            require(r.part() == GameLogLocator.RunPart.OWN && r.stop() == GameLogLocator.Stop.NONE
                            && r.bytesRead() == part && r.bytesScanned() >= part
                            && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                    "a 30 MB own range is read whole, search and read within the one allowance: " + r);
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(anyLineContains(out, "SENTINEL_OWN_FIRST") && !anyLineContains(out, CutMarker.PREFIX + "kind=read_budget")
                    && !anyLineContains(out, TelemetryRunTag.MARKER), "its first line is kept, no marker, no tag");
        }
        Files.delete(own);
    }

    /**
     * ZAR-686 F2: this run's own part (40 MiB) is larger than half the 1 MiB + 64 MiB allowance. The search reads back
     * to the tag line through all of it, so the read after it gets only what is left: the bytes read by both together
     * stay within the one allowance, and the read ends with a {@code read_budget} marker stating this run's unread bytes.
     * The number of reads of the file is counted apart from the read report: the two phases each reading the whole
     * part (about 1,280 reads of 64 KiB) would exceed it.
     */
    private static void preAttachSharedBudget(Path root, byte[][] blocks) throws IOException {
        Path file = root.resolve("pre-attach-shared.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write("[22Nov2026 10:00:00.000] [main/ERROR] [com.player2.playerengine.Sentinel/]: SENTINEL_SHARED_FIRST\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, 40 * MIB, blocks);
        }
        long part = Files.size(file) - markerOffset();
        require(part > SEARCH_BUDGET / 2 && part < SEARCH_BUDGET, "this run's part is over half the allowance: " + part);
        AtomicInteger reads = new AtomicInteger();
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public boolean failRead(Path source) {
                if (source.equals(file)) {
                    reads.incrementAndGet();
                }
                return false;
            }
        });
        try (LogSpool spool = new LogSpool(root.resolve("pre-shared-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r;
            try {
                r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector, NEVER, System::nanoTime);
            } finally {
                TelemetryFaults.clearForSelfTest();
            }
            long total = r.bytesScanned() + r.bytesRead();
            require(r.part() == GameLogLocator.RunPart.OWN && r.stop() == GameLogLocator.Stop.READ_BUDGET
                            && r.bytesScanned() >= part && total <= SEARCH_BUDGET && total > SEARCH_BUDGET - 64 * 1024
                            && r.bytesRead() > GameLogLocator.PRE_ATTACH_FULL_BYTES && r.bytesNotRead() > 0
                            && r.bytesRead() + r.bytesNotRead() == part,
                    "search and read together within 1 MiB + 64 MiB (" + total + " of " + SEARCH_BUDGET + "): " + r);
            require(reads.get() <= SEARCH_BUDGET / (64 * 1024) + 4,
                    "physical reads of the file fit the one allowance: " + reads.get());
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(anyLineContains(out, "SENTINEL_SHARED_FIRST")
                            && anyLineContains(out, CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes="
                            + r.bytesNotRead() + " from_seq=pre") && !anyLineContains(out, TelemetryRunTag.MARKER),
                    "its first line is kept, one read_budget marker with this run's unread bytes, no tag");
            metric("pre-attach shared allowance: own part " + mib(part) + ", searched " + mib(r.bytesScanned())
                    + " + read " + mib(r.bytesRead()) + " = " + mib(total) + " (<= " + mib(SEARCH_BUDGET) + "), "
                    + reads.get() + " reads, " + mib(r.bytesNotRead()) + " not read (read_budget marker)");
        }
        Files.delete(file);
    }

    /**
     * The log's channel, wrapped (ZAR-690 R6-F2-E1): counts every byte a read returns, can hand it out in slices of a few
     * bytes (so a channel read returns part of what was asked), and throws on a chosen read after earlier reads have
     * returned real bytes. {@code armAt} >= 0 starts the fault count at the first read of that position (the read after
     * the tag line starts at the tag's position, which no search window does); -1 starts it with the first read.
     * {@code failOnCall} 0 never fails a read. {@code failClose} makes {@code close()} throw after it closed the channel
     * (ZAR-692 R7-F2-E1).
     */
    private static final class FaultingSource implements GameLogLocator.LogSource {
        private final FileChannel channel;
        private final long armAt;
        private final int slice;
        private final int failOnCall;
        private final boolean failClose;
        long returned;
        long armedReturned;
        int armedCalls;
        int closeCalls;
        private boolean armed;

        FaultingSource(FileChannel channel, long armAt, int slice, int failOnCall, boolean failClose) {
            this.channel = channel;
            this.armAt = armAt;
            this.slice = slice;
            this.failOnCall = failOnCall;
            this.failClose = failClose;
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            if (!armed && (armAt < 0 || position == armAt)) {
                armed = true;
            }
            if (armed && ++armedCalls == failOnCall) {
                throw new IOException("read fault after real bytes (self-test)");
            }
            int limit = dst.limit();
            if (slice > 0) {
                dst.limit(Math.min(limit, dst.position() + slice));
            }
            int r;
            try {
                r = channel.read(dst, position);
            } finally {
                dst.limit(limit);
            }
            if (r > 0) {
                returned += r;
                if (armed) {
                    armedReturned += r;
                }
            }
            return r;
        }

        @Override
        public void close() throws IOException {
            closeCalls++;
            channel.close();
            if (failClose) {
                throw new IOException("close fault after the read (self-test)");
            }
        }
    }

    /** One pre-attach read through a {@link FaultingSource}, and the extract built from what it kept. */
    private record FaultRun(GameLogLocator.ReadReport report, FaultingSource source, List<String> extract) {
    }

    private static FaultRun faultRun(Path root, String name, Path file, long armAt, int slice, int failOnCall)
            throws IOException {
        return faultRun(root, name, file, armAt, slice, failOnCall, false);
    }

    private static FaultRun faultRun(Path root, String name, Path file, long armAt, int slice, int failOnCall,
                                     boolean failClose) throws IOException {
        FaultingSource[] opened = new FaultingSource[1];
        try (LogSpool spool = new LogSpool(root.resolve(name + "-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    GameLogLocator.PRE_ATTACH_BUDGET_BYTES, GameLogLocator.PRE_ATTACH_MILLIS, NEVER, System::nanoTime,
                    null, f -> opened[0] = new FaultingSource(FileChannel.open(f, StandardOpenOption.READ), armAt,
                            slice, failOnCall, failClose));
            spool.flush();
            return new FaultRun(r, opened[0],
                    lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text()));
        }
    }

    /**
     * ZAR-690 R6-F2-E1: a read error after real bytes were returned keeps them in the report. A completed window or
     * chunk, or a channel read that returned part of what was asked, is followed by a read that throws: the report
     * counts every byte the channel returned (checked against the wrapper's own count), search and read together stay
     * within the one allowance, nothing is read again, a failed search leaves no extracted content, and a failed read
     * leaves its {@code read_budget} marker with the bytes of this run's part it did not read.
     */
    private static void preAttachReadErrors(Path root, byte[][] blocks) throws IOException {
        Path file = root.resolve("pre-attach-fault.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write("[22Nov2026 10:00:00.000] [main/ERROR] [com.player2.playerengine.Sentinel/]: SENTINEL_FAULT_FIRST\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, MIB, blocks);
        }
        long part = Files.size(file) - markerOffset();
        long window = 64 * 1024;

        // Search: a whole window returned, then the next read throws before it returns anything.
        FaultRun a = faultRun(root, "fault-search-window", file, -1, 0, 3);
        GameLogLocator.ReadReport r = a.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.NOT_FOUND
                        && a.source().armedCalls == 3 && r.bytesScanned() == a.source().returned
                        && r.bytesScanned() > window && r.bytesRead() == 0 && r.bytesNotRead() == -1
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "search failure after a completed window keeps its bytes, no retry: " + r + " of " + a.source().returned);
        require(!anyLineContains(a.extract(), "SENTINEL_FAULT_FIRST") && anyLineContains(a.extract(), UNKNOWN_MARKER),
                "a failed search extracts nothing, one marker with unknown counts");

        // Search: a window and a part of the next one returned in slices, then a read throws.
        FaultRun b = faultRun(root, "fault-search-partial", file, -1, 1_000, 100);
        r = b.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.NOT_FOUND
                        && b.source().armedCalls == 100 && r.bytesScanned() == b.source().returned
                        && r.bytesScanned() > window && r.bytesScanned() % window != 0 && r.bytesRead() == 0
                        && r.bytesNotRead() == -1 && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "search failure after a partial channel read keeps its bytes, no retry: " + r + " of " + b.source().returned);
        require(!anyLineContains(b.extract(), "SENTINEL_FAULT_FIRST") && anyLineContains(b.extract(), UNKNOWN_MARKER),
                "a failed search extracts nothing, one marker with unknown counts");

        // Read after the tag line: only slices of the first chunk returned, then a read throws.
        FaultRun c = faultRun(root, "fault-read-partial", file, markerOffset(), 1_000, 3);
        r = c.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.OWN
                        && c.source().armedCalls == 3 && c.source().armedReturned == 2_000 && r.bytesRead() == 2_000
                        && r.bytesScanned() == c.source().returned - c.source().armedReturned && r.bytesScanned() > 0
                        && r.bytesRead() + r.bytesNotRead() == part && r.bytesNotRead() > 0
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "read failure after a partial channel read keeps its bytes, no retry: " + r);
        require(anyLineContains(c.extract(), CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes="
                + r.bytesNotRead() + " from_seq=pre"), "the read failure keeps its cut marker with the unread bytes");

        // Read after the tag line: a whole chunk read and kept, then slices of the next, then a read throws.
        FaultRun d = faultRun(root, "fault-read-chunk", file, markerOffset(), 1_000, 70);
        r = d.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.OWN
                        && d.source().armedCalls == 70 && r.bytesRead() == d.source().armedReturned
                        && r.bytesRead() > window && r.bytesRead() % window != 0
                        && r.bytesScanned() == d.source().returned - d.source().armedReturned
                        && r.bytesRead() + r.bytesNotRead() == part && r.bytesNotRead() > 0
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "read failure after a completed chunk and a partial read keeps its bytes, no retry: " + r);
        require(anyLineContains(d.extract(), "SENTINEL_FAULT_FIRST") && anyLineContains(d.extract(),
                        CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes=" + r.bytesNotRead()
                                + " from_seq=pre") && !anyLineContains(d.extract(), TelemetryRunTag.MARKER),
                "the completed chunk is kept and the read failure keeps its cut marker, no tag");
        Files.delete(file);
        metric("pre-attach read errors: search and read failures after real bytes keep every returned byte ("
                + a.report().bytesScanned() + " and " + b.report().bytesScanned() + " searched; "
                + c.report().bytesRead() + " and " + d.report().bytesRead() + " read)");
    }

    /**
     * ZAR-692 R7-F2-E1: a close of the log that throws after the read does not replace its result. A complete read, a
     * read error after real bytes and a search error are each followed by a failing close: the report keeps both
     * phases' physical counts (checked against the wrapper's own count), search and read together stay within the one
     * allowance, the source is closed once, and the extract and markers agree with the report.
     */
    private static void preAttachCloseErrors(Path root, byte[][] blocks) throws IOException {
        Path file = root.resolve("pre-attach-close.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write("[22Nov2026 10:00:00.000] [main/ERROR] [com.player2.playerengine.Sentinel/]: SENTINEL_CLOSE_FIRST\n"
                    .getBytes(StandardCharsets.UTF_8));
            TelemetrySelfTestSupport.writeLogText(out, MIB, blocks);
        }
        long part = Files.size(file) - markerOffset();
        long window = 64 * 1024;

        // The search and the whole read return real bytes, then the close throws.
        FaultRun a = faultRun(root, "close-after-read", file, markerOffset(), 0, 0, true);
        GameLogLocator.ReadReport r = a.report();
        require(r.stop() == GameLogLocator.Stop.NONE && r.part() == GameLogLocator.RunPart.OWN
                        && a.source().closeCalls == 1 && r.bytesRead() == a.source().armedReturned
                        && r.bytesScanned() == a.source().returned - a.source().armedReturned && r.bytesScanned() > 0
                        && r.bytesRead() == part && r.bytesNotRead() == 0
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "a failing close after a complete read keeps both counts and the result: " + r + " of "
                        + a.source().returned);
        require(anyLineContains(a.extract(), "SENTINEL_CLOSE_FIRST")
                        && !anyLineContains(a.extract(), CutMarker.PREFIX + "kind=read_budget")
                        && !anyLineContains(a.extract(), CutMarker.PREFIX + "kind=time_budget")
                        && !anyLineContains(a.extract(), TelemetryRunTag.MARKER),
                "the complete read keeps its lines and writes no cut marker, no tag");

        // The read after the tag line: a whole chunk and slices of the next, a read throws, then the close throws.
        FaultRun b = faultRun(root, "close-after-read-error", file, markerOffset(), 1_000, 70, true);
        r = b.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.OWN
                        && b.source().armedCalls == 70 && b.source().closeCalls == 1
                        && r.bytesRead() == b.source().armedReturned && r.bytesRead() > window
                        && r.bytesScanned() == b.source().returned - b.source().armedReturned && r.bytesScanned() > 0
                        && r.bytesRead() + r.bytesNotRead() == part && r.bytesNotRead() > 0
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "a failing close after a read error keeps both counts and the read error: " + r);
        require(anyLineContains(b.extract(), "SENTINEL_CLOSE_FIRST") && anyLineContains(b.extract(),
                        CutMarker.PREFIX + "kind=read_budget dropped_lines=? dropped_bytes=" + r.bytesNotRead()
                                + " from_seq=pre") && !anyLineContains(b.extract(), UNKNOWN_MARKER)
                        && !anyLineContains(b.extract(), TelemetryRunTag.MARKER),
                "the read error keeps its lines and its cut marker with the unread bytes, no tag");

        // The search: a whole window returned, a read throws, then the close throws.
        FaultRun c = faultRun(root, "close-after-search-error", file, -1, 0, 3, true);
        r = c.report();
        require(r.stop() == GameLogLocator.Stop.READ_ERROR && r.part() == GameLogLocator.RunPart.NOT_FOUND
                        && c.source().armedCalls == 3 && c.source().closeCalls == 1
                        && r.bytesScanned() == c.source().returned && r.bytesScanned() > window
                        && r.bytesRead() == 0 && r.bytesNotRead() == -1
                        && r.bytesScanned() + r.bytesRead() <= SEARCH_BUDGET,
                "a failing close after a search error keeps the search's bytes: " + r + " of " + c.source().returned);
        require(!anyLineContains(c.extract(), "SENTINEL_CLOSE_FIRST") && anyLineContains(c.extract(), UNKNOWN_MARKER),
                "a failed search extracts nothing, one marker with unknown counts");
        Files.delete(file);
        metric("pre-attach close errors: a failing close keeps the result (" + a.report().bytesScanned() + " searched + "
                + a.report().bytesRead() + " read complete; " + b.report().bytesRead() + " read before a read error; "
                + c.report().bytesScanned() + " searched before a search error)");
    }

    private static void preAttachTimeBudget(Path root, byte[][] blocks) throws IOException {
        Path file = root.resolve("pre-attach-time.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            TelemetrySelfTestSupport.writeLogText(out, 30 * MIB, blocks);
        }
        // The search: a fake clock that jumps 1 s per call runs out of the 10 s budget after about ten windows.
        AtomicInteger calls = new AtomicInteger();
        try (LogSpool spool = new LogSpool(root.resolve("pre-time-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    GameLogLocator.PRE_ATTACH_BUDGET_BYTES, 10_000, NEVER, () -> calls.incrementAndGet() * 1_000_000_000L,
                    null);
            require(r.stop() == GameLogLocator.Stop.TIME_BUDGET && r.part() == GameLogLocator.RunPart.NOT_FOUND
                    && r.bytesRead() == 0, "time budget during the search: " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(anyLineContains(lines(ex.text()), "kind=time_budget dropped_lines=? dropped_bytes=? from_seq=pre"),
                    "time_budget marker, counts unknown");
        }
        // The read after the tag line: the clock starts once its first line is written, past 1 MiB it runs out.
        AtomicInteger later = new AtomicInteger();
        try (LogSpool spool = new LogSpool(root.resolve("pre-time-read-spool"))) {
            CountingSink sink = new CountingSink(spool);
            LogSelector selector = newSelector(sink);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    GameLogLocator.PRE_ATTACH_BUDGET_BYTES, 10_000, NEVER,
                    () -> sink.lines.get() == 0 ? 0 : later.incrementAndGet() * 1_000_000_000L, null);
            require(r.stop() == GameLogLocator.Stop.TIME_BUDGET && r.part() == GameLogLocator.RunPart.OWN
                            && r.bytesRead() >= GameLogLocator.PRE_ATTACH_FULL_BYTES
                            && r.bytesRead() + r.bytesNotRead() == Files.size(file) - markerOffset(),
                    "time budget during the read of this run's part: " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(anyLineContains(lines(ex.text()), "kind=time_budget dropped_lines=? dropped_bytes=" + r.bytesNotRead()),
                    "time_budget marker with this run's unread bytes");
        }
        Files.delete(file);
        metric("pre-attach time budget: stops the search (counts unknown) or the read (unread bytes) with a time_budget marker");
    }

    private static void overlongLines(Path root) throws IOException {
        byte[] chunk = new byte[1 << 20];
        java.util.Arrays.fill(chunk, (byte) 'x');
        // An earlier run's 300 MB line with no line break, then this run's tag line and lines: only those are read.
        Path earlier = root.resolve("overlong-earlier.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(earlier), 1 << 20)) {
            out.write(warn("com.player2.playerengine.A", "EARLIER_RUN before the long line"));
            out.write("[22Nov2026 10:00:01.000] [main/WARN] [com.player2.playerengine.B/]: ".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 300; i++) {
                out.write(chunk);
            }
            out.write('\n');
            out.write(tagLine(OWN_TAG));
            out.write(warn("com.player2.playerengine.C", "OWN_RUN after the long line"));
        }
        try (LogSpool spool = new LogSpool(root.resolve("overlong-earlier-spool"))) {
            LogSelector selector = newSelector(spool);
            TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(earlier, Files.size(earlier), OWN_TAG, selector,
                    NEVER, System::nanoTime);
            long heapPeak = heap.stopAndGetPeak();
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(r.part() == GameLogLocator.RunPart.OWN && r.stop() == GameLogLocator.Stop.NONE
                            && r.bytesScanned() <= 64 * 1024 && r.overlongLines() == 0 && heapPeak <= HEAP_LIMIT,
                    "an earlier run's overlong line is never read: " + r + ", heap " + mib(heapPeak));
            require(anyLineContains(out, "OWN_RUN after") && !anyLineContains(out, "EARLIER_RUN")
                    && !anyLineContains(out, "xxxx"), "only this run's line: " + out);
        }
        Files.delete(earlier);
        // This run's tag line, then a 300 MB line of its own: the search cannot reach the tag inside its budget.
        Path own = root.resolve("overlong-own.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(own), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            out.write(warn("com.player2.playerengine.A", "before the long line"));
            out.write("[22Nov2026 10:00:01.000] [main/WARN] [com.player2.playerengine.B/]: ".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 300; i++) {
                out.write(chunk);
            }
            out.write("\n[22Nov2026 10:00:02.000] [main/WARN] [com.player2.playerengine.C/]: after the long line\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        try (LogSpool spool = new LogSpool(root.resolve("overlong-spool"))) {
            LogSelector selector = newSelector(spool);
            TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
            long start = System.nanoTime();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(own, Files.size(own), OWN_TAG, selector, NEVER,
                    System::nanoTime);
            long millis = (System.nanoTime() - start) / 1_000_000;
            long heapPeak = heap.stopAndGetPeak();
            require(r.stop() == GameLogLocator.Stop.READ_BUDGET && r.part() == GameLogLocator.RunPart.NOT_FOUND
                            && r.bytesScanned() <= SEARCH_BUDGET && r.bytesRead() == 0 && heapPeak <= HEAP_LIMIT,
                    "an overlong line stops the search at its budget: " + r + ", heap " + mib(heapPeak));
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(!anyLineContains(out, "long line") && anyLineContains(out, UNKNOWN_MARKER),
                    "nothing read, one marker: " + out);
            metric("overlong 300 MB line: the search stopped at " + mib(r.bytesScanned()) + " in " + millis
                    + " ms, nothing read (read_budget marker)");
        }
        Files.delete(own);
        // A 50 KB line after this run's tag line is cut to the line limit; the lines around it are still read.
        Path small = root.resolve("overlong-small.txt");
        String longText = "y".repeat(50_000);
        append(small, tagLine(OWN_TAG), warn("com.player2.playerengine.A", "one"),
                warn("com.player2.playerengine.B", longText), warn("com.player2.playerengine.C", "three"));
        try (LogSpool spool = new LogSpool(root.resolve("overlong-small-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(small, Files.size(small), OWN_TAG, selector,
                    NEVER, System::nanoTime);
            require(r.stop() == GameLogLocator.Stop.NONE && r.part() == GameLogLocator.RunPart.OWN
                    && r.overlongLines() == 1 && r.overlongBytes() > 30_000, "an overlong line inside the budget is cut and counted: " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            List<String> out = lines(ex.text());
            require(anyLineContains(out, ": one") && anyLineContains(out, ": three") && anyLineContains(out, "kind=line_cap"),
                    "neighbours kept, line_cap marker: " + out.size());
            for (String l : out) {
                require(l.length() < 1_300, "the long line is cut: " + l.length());
            }
        }
        // Another run's tag hidden past the line limit of an overlong line after this run's: found byte by byte.
        Path hidden = root.resolve("overlong-hidden.txt");
        append(hidden, tagLine(OWN_TAG), warn("com.player2.playerengine.A", "HIDDEN_CASE before"),
                warn("com.player2.playerengine.B", "z".repeat(40_000) + " " + TelemetryRunTag.line(OTHER_TAG) + " tail"),
                warn("com.player2.playerengine.C", "HIDDEN_CASE after"));
        try (LogSpool spool = new LogSpool(root.resolve("overlong-hidden-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(hidden, Files.size(hidden), OWN_TAG, selector,
                    NEVER, System::nanoTime);
            spool.flush();
            List<String> out = lines(LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null).text());
            require(r.part() == GameLogLocator.RunPart.OTHER_TAG && r.bytesRead() == 0
                            && !anyLineContains(out, "HIDDEN_CASE") && anyLineContains(out, UNKNOWN_MARKER),
                    "a tag inside an overlong line is seen: no pre-attach read: " + r + " " + out);
        }
        metric("overlong lines: an earlier run's is never read; a tag hidden past the line limit is still found");
    }

    // ------------------------------------------------------------------ interruption

    private static void interruption(Path root, byte[][] blocks) throws IOException {
        // Builder cancelled part-way: no text, nothing complete.
        try (LogSpool spool = new LogSpool(root.resolve("cancel-spool"))) {
            LogSelector selector = newSelector(spool);
            for (int i = 0; i < 5_000; i++) {
                selector.accept(new LogSelector.Event(i, null, "main", LogSelector.WARN, "com.player2.playerengine.Q",
                        "line " + Long.toString(i, 36) + "q", List.of()));
            }
            AtomicInteger polls = new AtomicInteger();
            LogExtract ex = LogExtractBuilder.build(spool, selector, () -> polls.incrementAndGet() > 1_000, System::nanoTime, null);
            require(!ex.complete() && ex.text() == null && ex.lines() == 0, "an interrupted extract has no text");
            long read = ((Number) ex.summary().get("bytes_read")).longValue();
            require(read <= LogExtractBuilder.SPOOL_READ_CAP_BYTES, "and stayed within bounds: " + read);
        }
        Path file = root.resolve("cancel.txt");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            out.write(tagLine(OWN_TAG));
            TelemetrySelfTestSupport.writeLogText(out, 20 * MIB, blocks);
        }
        // Pre-attach cancelled while it searches for the tag: stops quickly, reads nothing, says so.
        try (LogSpool spool = new LogSpool(root.resolve("cancel-pre-spool"))) {
            LogSelector selector = newSelector(spool);
            AtomicInteger polls = new AtomicInteger();
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    () -> polls.incrementAndGet() > 5, System::nanoTime);
            require(r.stop() == GameLogLocator.Stop.CANCELLED && r.part() == GameLogLocator.RunPart.NOT_FOUND
                    && r.bytesScanned() <= 6 * 64 * 1024 && r.bytesRead() == 0, "cancelled early: " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(lines(ex.text()).size() == 1 && anyLineContains(lines(ex.text()), UNKNOWN_MARKER),
                    "a cancelled search leaves the marker only");
        }
        // Pre-attach cancelled while it reads this run's part: the marker states the unread bytes.
        try (LogSpool spool = new LogSpool(root.resolve("cancel-read-spool"))) {
            CountingSink sink = new CountingSink(spool);
            LogSelector selector = newSelector(sink);
            GameLogLocator.ReadReport r = GameLogLocator.preAttachRead(file, Files.size(file), OWN_TAG, selector,
                    () -> sink.lines.get() > 100, System::nanoTime);
            require(r.stop() == GameLogLocator.Stop.CANCELLED && r.part() == GameLogLocator.RunPart.OWN
                    && r.bytesRead() > 0 && r.bytesNotRead() > 0
                    && r.bytesRead() + r.bytesNotRead() == Files.size(file) - markerOffset(),
                    "cancelled part-way through this run's part: " + r);
            spool.flush();
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(anyLineContains(lines(ex.text()), "kind=read_budget dropped_lines=? dropped_bytes=" + r.bytesNotRead()),
                    "a cancelled read leaves a marker with the unread bytes");
        }
        // Tail reader cancelled between chunks.
        try (LogSpool spool = new LogSpool(root.resolve("cancel-tail-spool"))) {
            LogSelector selector = newSelector(spool);
            GameLogLocator.TailReader reader = new GameLogLocator.TailReader(file, 0, selector,
                    new GameLogLocator.TailLimits(0, GameLogLocator.TAIL_SESSION_BYTES, GameLogLocator.TAIL_MAX_LAG_BYTES),
                    System::nanoTime);
            AtomicInteger c = new AtomicInteger();
            long n = reader.poll(() -> c.incrementAndGet() > 3);
            require(n <= 4 * 64 * 1024, "the tail reader honours cancellation: " + n);
            reader.close();
        }
        Files.delete(file);
        metric("interruption: builder, pre-attach search and read, and tail reader stop cleanly when cancelled");
    }
}
