package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Plan sections 6.3 and 6.4: finds the crash reports of the previous run(s) at the next start. With Rule A of
 * {@code check-log-egress.ps1} this and {@link GameLogLocator} are the only classes allowed to name the log and crash
 * folders. Nothing is collected at crash time: a client crash ends the JVM, and an integrated-server crash makes the
 * client crash on its next tick and write the same report again.
 *
 * <p>The crash window is {@code (last_alive_at - 5 s, this run's start]}; it only selects which files are read, it never
 * proves whose a report is. The folder listing keeps at most 500 newest entries; of the report files inside the window
 * the newest 3 are read. In the runtime's scan each of them first passes the whole-file ownership scan (ZAR-676 R4-T1,
 * {@link #ownership}): every byte to the end of the file, at most {@value #OWNERSHIP_SCAN_BYTES} bytes, within the
 * crash scan's {@value #SCAN_MILLIS} ms; a report the scan cannot finish, or whose run tags are not exactly the
 * authorized one, is excluded before it is reduced. Reports are de-duplicated by content hash (description line, first
 * exception line and its top 5 frames after reduction), keeping the server copy, so the integrated server's two files
 * are one crash. Reports whose hash is in the caller's reported-hash set are skipped.
 */
public final class CrashReportLocator {

    public static final String CRASH_DIR_NAME = "crash-reports";
    public static final String FILE_PREFIX = "crash-";
    public static final String FILE_SUFFIX = ".txt";
    public static final String SERVER_COPY_SUFFIX = "-server.txt";
    public static final String CLIENT_COPY_SUFFIX = "-client.txt";

    public static final int MAX_LISTED_ENTRIES = 500;
    public static final int MAX_FILES_READ = 3;
    public static final int MAX_REPORTED_HASHES = 64;
    public static final int MAX_DISTINCT_PER_BUNDLE = 2;
    public static final long WINDOW_SLACK_MILLIS = 5_000;
    /** The ownership scan reads a report to its end only up to this size; a larger report is never used. */
    public static final long OWNERSHIP_SCAN_BYTES = 16L << 20;
    /** The crash scan's time limit (plan 6.2 "Finalisation budgets"); an ownership scan not finished by then fails. */
    public static final long SCAN_MILLIS = 20_000;
    /**
     * Run tags the ownership scan keeps (ZAR-686 F1): the first distinct one and the first other one after it. A second
     * distinct tag already makes the report ineligible, so no later tag is kept, whatever the report holds.
     */
    public static final int MAX_RETAINED_TAGS = 2;
    private static final int CHUNK = 64 * 1024;

    private CrashReportLocator() {
    }

    public static Path crashDir(Path gameDir) {
        return gameDir.resolve(CRASH_DIR_NAME);
    }

    /** {@code (startExclusive, endInclusive]} in epoch milliseconds. */
    public record Window(long startExclusiveMillis, long endInclusiveMillis) {
        public boolean contains(long mtimeMillis) {
            return mtimeMillis > startExclusiveMillis && mtimeMillis <= endInclusiveMillis;
        }
    }

    /** The crash window for a run that started at {@code runStartMillis}, after one that was last alive at {@code lastAliveMillis}. */
    public static Window window(long lastAliveMillis, long runStartMillis) {
        return new Window(lastAliveMillis - WINDOW_SLACK_MILLIS, runStartMillis);
    }

    /** A report file in the window. */
    public record Candidate(Path path, long mtimeMillis) {
    }

    /**
     * What a scan found. {@code crashes} are distinct reports, earliest first; {@code excluded} reports were read but
     * not proven the authorized run's own (ZAR-673 T1, ZAR-676 R4-T1): they are counted here only, never reduced, kept,
     * grouped or counted as dupes.
     */
    public record Scan(List<CrashReportReducer.Reduced> crashes, int filesRead, int dupes, int alreadyReported,
                       long bytesRead, boolean interrupted, int excluded) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("files_read", filesRead);
            m.put("crash_n", crashes.size());
            m.put("crash_dupes_n", dupes);
            m.put("already_reported", alreadyReported);
            m.put("bytes_read", bytesRead);
            m.put("interrupted", interrupted);
            return m;
        }
    }

    /** Report files whose modification time is in the window, newest first, at most {@value #MAX_FILES_READ}. */
    public static List<Candidate> list(Path crashDir, Window window) {
        if (!Files.isDirectory(crashDir)) {
            return List.of();
        }
        // The 500 newest entries of the folder, by modification time (bounded memory for huge folders).
        PriorityQueue<Candidate> newest = new PriorityQueue<>(Comparator.comparingLong(Candidate::mtimeMillis));
        try (Stream<Path> files = Files.list(crashDir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                long m;
                try {
                    m = Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    continue;
                }
                newest.add(new Candidate(p, m));
                if (newest.size() > MAX_LISTED_ENTRIES) {
                    newest.poll();
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        List<Candidate> inWindow = new ArrayList<>();
        for (Candidate c : newest) {
            String name = c.path().getFileName().toString();
            if (name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX) && window.contains(c.mtimeMillis())
                    && Files.isRegularFile(c.path())) {
                inWindow.add(c);
            }
        }
        inWindow.sort(Comparator.comparingLong(Candidate::mtimeMillis).reversed()
                .thenComparing(c -> c.path().getFileName().toString()));
        return inWindow.size() > MAX_FILES_READ ? new ArrayList<>(inWindow.subList(0, MAX_FILES_READ)) : inWindow;
    }

    /**
     * Reads, reduces and de-duplicates the reports in the window. Cancellation returns what was done with
     * {@code interrupted = true}; the caller must then not treat the scan as complete.
     */
    public static Scan scan(Path crashDir, Window window, Set<String> reportedHashes, TelemetryScrubber scrubber,
                            BooleanSupplier cancelled) {
        return scan(crashDir, window, reportedHashes, scrubber, NameGuard.known(List.of()), cancelled);
    }

    /** As above through a name guard (tools and self-tests; no ownership scan: every report in the window is read). */
    public static Scan scan(Path crashDir, Window window, Set<String> reportedHashes, TelemetryScrubber scrubber,
                            NameGuard guard, BooleanSupplier cancelled) {
        return scan(crashDir, window, reportedHashes, scrubber, guard, cancelled, null, System::nanoTime);
    }

    /**
     * The whole-file ownership scan of one report (ZAR-676 R4-T1). {@code complete} only when every byte up to the end
     * of the file was read (at most {@value #OWNERSHIP_SCAN_BYTES} bytes, before the crash scan's deadline, without a
     * read error) and the file ended where it ended when the scan began; {@code runTags} then holds the first distinct
     * run tag in those bytes and, when there is another, the first other one ({@link TelemetryRunTag#UNREADABLE} for a
     * damaged one), found byte by byte, whatever the lines or the reducer's read caps. At most
     * {@value #MAX_RETAINED_TAGS}: two tags mean a conflict, which no later tag can undo (ZAR-686 F1). An incomplete
     * scan reports no tags: it proves nothing.
     */
    public record Ownership(boolean complete, Set<String> runTags, long bytesScanned) {
    }

    /**
     * As above, keeping only the reports whose ownership scan {@code owned} accepts (the runtime: a complete scan with
     * exactly one run tag, the authorized one). The scan reads the whole report before anything else happens to it; a
     * report it does not accept is never reduced, grouped or counted, so it never makes an owned one a duplicate. An
     * accepted report is reduced from the same open file (only the bytes the scan read) and kept only if its size and
     * modification time are still those seen before the scan. The deadline is {@value #SCAN_MILLIS} ms after the scan
     * starts, on {@code nanoClock}.
     */
    public static Scan scan(Path crashDir, Window window, Set<String> reportedHashes, TelemetryScrubber scrubber,
                            NameGuard guard, BooleanSupplier cancelled, @Nullable Predicate<Ownership> owned,
                            LongSupplier nanoClock) {
        long deadline = nanoClock.getAsLong() + SCAN_MILLIS * 1_000_000L;
        List<Candidate> files = list(crashDir, window);
        Map<String, List<CrashReportReducer.Reduced>> byHash = new LinkedHashMap<>();
        long bytes = 0;
        int read = 0;
        int excluded = 0;
        for (Candidate c : files) {
            if (cancelled.getAsBoolean()) {
                return new Scan(List.of(), read, 0, 0, bytes, true, excluded);
            }
            if (owned == null) {
                try {
                    CrashReportReducer.Reduced r = CrashReportReducer.reduce(c.path(), c.mtimeMillis(), scrubber, guard);
                    bytes += r.bytesRead;
                    read++;
                    byHash.computeIfAbsent(r.contentHash, k -> new ArrayList<>()).add(r);
                } catch (IOException e) {
                    // An unreadable file is skipped; it is simply not reported.
                }
                continue;
            }
            read++;
            CrashReportReducer.Reduced r = null;
            try (RandomAccessFile raf = new RandomAccessFile(c.path().toFile(), "r")) {
                long size = raf.length();
                long mtime = Files.getLastModifiedTime(c.path()).toMillis();
                Ownership o = ownership(raf, c.path(), size, deadline, nanoClock);
                bytes += o.bytesScanned();
                if (o.complete() && owned.test(o)) {
                    CrashReportReducer.Reduced reduced = CrashReportReducer.reduce(raf, c.path().getFileName().toString(),
                            c.mtimeMillis(), size, scrubber, guard);
                    bytes += reduced.bytesRead;
                    if (raf.length() == size && Files.getLastModifiedTime(c.path()).toMillis() == mtime) {
                        r = reduced; // otherwise it changed while it was read: the text is not the text proven
                    }
                }
            } catch (IOException e) {
                // unreadable: its ownership is not proven
            }
            if (r == null) {
                excluded++;
                continue;
            }
            byHash.computeIfAbsent(r.contentHash, k -> new ArrayList<>()).add(r);
        }
        List<CrashReportReducer.Reduced> distinct = new ArrayList<>();
        int dupes = 0;
        int already = 0;
        for (Map.Entry<String, List<CrashReportReducer.Reduced>> e : byHash.entrySet()) {
            List<CrashReportReducer.Reduced> group = e.getValue();
            if (reportedHashes.contains(e.getKey())) {
                already += group.size();
                continue;
            }
            CrashReportReducer.Reduced keep = group.get(0);
            for (CrashReportReducer.Reduced r : group) {
                if (r.sourceName.endsWith(SERVER_COPY_SUFFIX)) {
                    keep = r;
                    break;
                }
            }
            dupes += group.size() - 1;
            distinct.add(keep);
        }
        distinct.sort(Comparator.comparingLong((CrashReportReducer.Reduced r) -> r.mtimeMillis)
                .thenComparing(r -> r.sourceName));
        return new Scan(distinct, read, dupes, already, bytes, false, excluded);
    }

    /**
     * Reads {@code raf} from its first byte to its end, every byte through {@link TelemetryRunTag.ByteScan}: complete only
     * when the end came after exactly {@code size} bytes (the length when the file was opened), no more than
     * {@value #OWNERSHIP_SCAN_BYTES}, before {@code deadlineNanos}, without a read error. Nothing is skipped: a separate
     * pass from the reducer's capped content read.
     */
    static Ownership ownership(RandomAccessFile raf, Path file, long size, long deadlineNanos, LongSupplier nanoClock) {
        if (size > OWNERSHIP_SCAN_BYTES) {
            return new Ownership(false, Set.of(), 0); // over the bound: its end is never reached
        }
        // Bounded whatever the report holds (ZAR-686 F1): once two distinct tags are kept the conflict is sticky.
        Set<String> tags = new LinkedHashSet<>();
        TelemetryRunTag.ByteScan scan = new TelemetryRunTag.ByteScan((tag, at) -> {
            if (tags.size() < MAX_RETAINED_TAGS) {
                tags.add(tag);
            }
        });
        byte[] buf = new byte[CHUNK];
        long read = 0;
        try {
            raf.seek(0);
            while (true) {
                if (nanoClock.getAsLong() - deadlineNanos > 0) {
                    return new Ownership(false, Set.of(), read); // the crash scan's time is up
                }
                if (TelemetryFaults.readFails(file)) {
                    throw new IOException("read fault (self-test)");
                }
                int n = raf.read(buf, 0, (int) Math.min(buf.length, OWNERSHIP_SCAN_BYTES + 1 - read));
                if (n < 0) {
                    break;
                }
                read += n;
                if (read > size) {
                    return new Ownership(false, Set.of(), read); // it grew while it was read
                }
                scan.feed(buf, 0, n);
            }
        } catch (IOException e) {
            return new Ownership(false, Set.of(), read);
        }
        scan.finish();
        return read == size ? new Ownership(true, Set.copyOf(tags), read) : new Ownership(false, Set.of(), read);
    }
}
