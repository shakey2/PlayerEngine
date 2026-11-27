package com.player2.playerengine.telemetry.collect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * Plan section 6.2 "Spool": the head is kept, the tail ring drops its oldest segment with a cut record, the total
 * stays within 4 MiB on disk, a recovered spool is readable, and a torn last line is ignored.
 */
public final class LogSpoolSelfTest {

    private LogSpoolSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("LogSpoolSelfTest: PASS");
    }

    public static void run() {
        Path dir = TelemetrySelfTestSupport.tempDir("spool");
        try {
            smallSpool(dir.resolve("small"));
            ringOverflow(dir.resolve("ring"));
            recovery(dir.resolve("recover"));
            extractFromOverflowedSpool(dir.resolve("extract"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static List<String> readAll(LogSpool spool) {
        List<String> out = new ArrayList<>();
        spool.readLines((kind, seq, text) -> {
            out.add(kind + ":" + seq + ":" + text);
            return true;
        });
        return out;
    }

    private static void smallSpool(Path dir) {
        try (LogSpool spool = new LogSpool(dir)) {
            spool.write('1', 1, "first", -1);
            spool.write('2', 2, "second äö …", -1);
            spool.write('M', -5, "#~ marker", -1);
            List<String> lines = readAll(spool);
            require(lines.equals(List.of("1:1:first", "2:2:second äö …", "M:-5:#~ marker")),
                    "round trip incl. UTF-8 and negative sequence numbers: " + lines);
            require(spool.cutInfo() == null && spool.bytesOnDisk() < 200, "nothing dropped");
        }
    }

    private static void ringOverflow(Path dir) {
        long total = 0;
        try (LogSpool spool = new LogSpool(dir)) {
            String text = "x".repeat(200);
            for (int i = 0; i < 60_000; i++) {
                spool.write('1', i, "line " + i + " " + text, -1);
            }
            spool.flush();
            total = spool.bytesOnDisk();
            require(total <= LogSpool.TOTAL_CAP_BYTES, "on disk " + total + " must be within 4 MiB");
            LogSpool.CutInfo cut = spool.cutInfo();
            require(cut != null && cut.droppedLines() > 0 && cut.fromSeq() > 0, "the ring dropped segments: " + cut);
            List<String> lines = readAll(spool);
            require(lines.get(0).startsWith("1:0:line 0 "), "the head is kept: " + lines.get(0));
            require(lines.get(lines.size() - 1).startsWith("1:59999:line 59999 "), "the newest line is kept");
            require(lines.size() + cut.droppedLines() == 60_000, "kept + dropped == written: " + lines.size() + "+"
                    + cut.droppedLines());
            long diskFiles = 0;
            try (var files = Files.list(dir)) {
                for (Path p : (Iterable<Path>) files::iterator) {
                    diskFiles += Files.size(p);
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            require(diskFiles <= LogSpool.TOTAL_CAP_BYTES, "real files on disk: " + diskFiles);
        }
    }

    private static void recovery(Path dir) throws IOException {
        try (LogSpool spool = new LogSpool(dir)) {
            for (int i = 0; i < 4_000; i++) {
                spool.write('2', i, "recover " + i + " " + "y".repeat(150), -1);
            }
            spool.flush();
        }
        // The JVM died mid-write: a torn last line without its line break.
        Path last;
        try (var files = Files.list(dir)) {
            last = files.filter(p -> p.getFileName().toString().startsWith(LogSpool.SEGMENT_PREFIX)).sorted()
                    .reduce((a, b) -> b).orElseThrow();
        }
        Files.write(last, "2zz\ttorn line without".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        try (LogSpool reopened = new LogSpool(dir)) {
            List<String> lines = readAll(reopened);
            require(lines.size() == 4_000 && !lines.get(lines.size() - 1).contains("torn"),
                    "a recovered spool reads back all complete lines and ignores the torn one: " + lines.size());
            reopened.delete();
            require(!Files.exists(dir), "delete removes the spool folder");
        }
    }

    private static void extractFromOverflowedSpool(Path dir) {
        try (LogSpool spool = new LogSpool(dir)) {
            LogSelector selector = new LogSelector(spool, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
            for (int i = 0; i < 40_000; i++) {
                selector.accept(new LogSelector.Event(i, null, "Server thread", LogSelector.WARN,
                        "com.player2.playerengine.Z", "problem " + letters(i) + " " + "z".repeat(80), List.of()));
            }
            LogExtract ex = LogExtractBuilder.build(spool, selector, TelemetrySelfTestSupport.NEVER, System::nanoTime, null);
            require(ex.complete() && ex.text().length <= LogExtractBuilder.MAX_EXTRACT_BYTES, "within the byte cap");
            List<String> lines = TelemetrySelfTestSupport.lines(ex.text());
            require(lines.size() <= LogExtractBuilder.MAX_EXTRACT_LINES, "within the line cap: " + lines.size());
            require(TelemetrySelfTestSupport.anyLineContains(lines, "kind=ring_overflow"), "ring_overflow marker");
            require(TelemetrySelfTestSupport.anyLineContains(lines, "kind=bundle_cap"), "bundle_cap marker");
            require(TelemetrySelfTestSupport.anyLineContains(lines, "problem a "), "the head is in the extract");
            require(lines.get(lines.size() - 1).contains("problem "), "the newest tail is in the extract");
            require(ex.summary().get("budgets_hit").toString().contains("bundle_cap"), "the summary names the budgets hit");
        }
    }

    private static String letters(int i) {
        StringBuilder b = new StringBuilder();
        int v = i;
        do {
            b.append((char) ('a' + v % 26));
            v /= 26;
        } while (v > 0);
        return b.toString();
    }
}
