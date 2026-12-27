package com.player2.playerengine.telemetry.collect;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Plan section 6.2 "Spool": the append-only, on-disk store of the kept (already redacted and scrubbed) lines of one
 * session. The first {@link #HEAD_BYTES} are kept in {@code log.spool} (the head); everything after goes into a ring
 * of {@link #MAX_SEGMENTS} segments of {@link #SEGMENT_BYTES} each ({@code log.spool.seg-NNNNNN}); when a new
 * segment is needed and the ring is full the oldest segment is deleted and a tiny {@code log.spool.cut} file records
 * what was dropped, so the extract can place a {@code ring_overflow} cut marker between head and ring.
 * Total size on disk is at most 4 MiB.
 *
 * <p>Each line is stored as {@code <kind><seq in base 36><TAB><text><LF>}. The caller flushes every 2 s.
 * One thread (the telemetry thread) uses an instance; methods are synchronised only to make flush/close safe.
 */
public final class LogSpool implements LineSink, Closeable {

    /** 512 KiB minus 1 KiB: head plus 14 segments plus the cut file stay within 4 MiB. */
    public static final long HEAD_BYTES = 511L * 1024;
    public static final long SEGMENT_BYTES = 256L * 1024;
    public static final int MAX_SEGMENTS = 14;
    public static final long TOTAL_CAP_BYTES = 4L * 1024 * 1024;

    static final String HEAD_NAME = "log.spool";
    static final String SEGMENT_PREFIX = "log.spool.seg-";
    static final String CUT_NAME = "log.spool.cut";

    /** What the ring dropped so far. */
    public record CutInfo(long droppedLines, long droppedBytes, long fromSeq, long toSeq) {
    }

    /** Callback for {@link #readLines}; return false to stop reading. */
    public interface LineReader {
        boolean onLine(char kind, long seq, String text);
    }

    private static final class Segment {
        final int index;
        final Path path;
        long bytes;
        long lines;
        long minSeq = Long.MAX_VALUE;
        long maxSeq = Long.MIN_VALUE;

        Segment(int index, Path path) {
            this.index = index;
            this.path = path;
        }

        void note(long seq) {
            lines++;
            minSeq = Math.min(minSeq, seq);
            maxSeq = Math.max(maxSeq, seq);
        }
    }

    private final Path dir;
    private final Path headPath;
    private final boolean createFolder;
    private final List<Segment> segments = new ArrayList<>();
    private long headBytes;
    private boolean headFull;
    private OutputStream current;
    private boolean currentIsHead;
    private int nextSegmentIndex = 1;
    private long cutLines;
    private long cutBytes;
    private long cutFrom = Long.MAX_VALUE;
    private long cutTo = Long.MIN_VALUE;
    private long linesWritten;

    /** Opens the spool in {@code dir} (created on the first write); existing spool files are picked up as they are. */
    public LogSpool(Path dir) {
        this(dir, true);
    }

    /**
     * @param createFolder false when the folder belongs to someone else (the runtime creates and deletes
     *                     {@code spool/<session_id>/}): a write into a missing folder then fails instead of creating it,
     *                     so nothing is resurrected after a wipe
     */
    public LogSpool(Path dir, boolean createFolder) {
        this.createFolder = createFolder;
        this.dir = dir;
        this.headPath = dir.resolve(HEAD_NAME);
        try {
            scanExisting();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Path directory() {
        return dir;
    }

    @Override
    public synchronized void write(char kind, long seq, String text, long sourcePos) {
        byte[] encoded = (kind + Long.toString(seq, 36) + "\t" + text + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            if (!headFull && headBytes + encoded.length <= HEAD_BYTES) {
                if (current == null || !currentIsHead) {
                    openHead();
                }
                current.write(encoded);
                headBytes += encoded.length;
            } else {
                headFull = true;
                Segment seg = segments.isEmpty() ? null : segments.get(segments.size() - 1);
                if (seg == null || seg.bytes + encoded.length > SEGMENT_BYTES) {
                    seg = rollSegment();
                } else if (current == null || currentIsHead) {
                    openCurrentSegment(seg);
                }
                current.write(encoded);
                seg.bytes += encoded.length;
                seg.note(seq);
            }
            linesWritten++;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void flush() {
        if (current != null) {
            try {
                current.flush();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public synchronized void close() {
        if (current != null) {
            try {
                current.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                current = null;
            }
        }
    }

    public synchronized long linesWritten() {
        return linesWritten;
    }

    public synchronized long bytesOnDisk() {
        long total = headBytes;
        for (Segment s : segments) {
            total += s.bytes;
        }
        return total + (cutLines > 0 ? cutFileText().getBytes(StandardCharsets.UTF_8).length : 0);
    }

    public synchronized CutInfo cutInfo() {
        return cutLines == 0 && cutBytes == 0 ? null : new CutInfo(cutLines, cutBytes, cutFrom, cutTo);
    }

    /** Reads head, then the ring from oldest to newest. Returns the bytes read. */
    public long readLines(LineReader reader) {
        List<Path> files = new ArrayList<>();
        synchronized (this) {
            flush();
            if (headBytes > 0) {
                files.add(headPath);
            }
            for (Segment s : segments) {
                files.add(s.path);
            }
        }
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        for (Path p : files) {
            long[] bytes = new long[1];
            boolean more = readFile(p, buf, reader, bytes);
            total += bytes[0];
            if (!more) {
                break;
            }
        }
        return total;
    }

    /**
     * Best-effort removal of a session folder's spool files and the collector's state file ({@code stateFileName}),
     * for a session with no open spool. Deletion stays in this class (plan 20, {@code check-telemetry-privacy.ps1}).
     */
    static void deleteSessionFiles(Path dir, String stateFileName) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String n = p.getFileName().toString();
                if (n.startsWith(HEAD_NAME) || n.startsWith(stateFileName)) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException e) {
            // best effort; the runtime's wipe removes the whole folder
        }
    }

    /** Deletes every spool file, and the folder when nothing else is in it. */
    public synchronized void delete() {
        close();
        try (Stream<Path> files = Files.exists(dir) ? Files.list(dir) : Stream.<Path>empty()) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String n = p.getFileName().toString();
                if (n.equals(HEAD_NAME) || n.equals(CUT_NAME) || n.startsWith(SEGMENT_PREFIX)) {
                    Files.deleteIfExists(p);
                }
            }
            try {
                Files.deleteIfExists(dir);
            } catch (java.nio.file.DirectoryNotEmptyException e) {
                // the runtime keeps its own files (session.json) in the folder and removes it itself
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        segments.clear();
        headBytes = 0;
        headFull = false;
    }

    // ------------------------------------------------------------------

    private boolean readFile(Path p, byte[] buf, LineReader reader, long[] bytesRead) {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream(256);
        try (InputStream in = Files.newInputStream(p)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                bytesRead[0] += n;
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\n') {
                        if (!emit(line, reader)) {
                            return false;
                        }
                        line.reset();
                    } else {
                        line.write(b);
                    }
                }
            }
        } catch (java.nio.file.NoSuchFileException e) {
            // the folder was wiped under us (deletion, discard): nothing to read
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // A torn last line (the JVM died mid-write) has no LF and is ignored.
        return true;
    }

    private static boolean emit(java.io.ByteArrayOutputStream line, LineReader reader) {
        String s = line.toString(StandardCharsets.UTF_8);
        int tab = s.indexOf('\t');
        if (tab < 2) {
            return true;
        }
        try {
            long seq = Long.parseLong(s.substring(1, tab), 36);
            return reader.onLine(s.charAt(0), seq, s.substring(tab + 1));
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private void openHead() throws IOException {
        closeCurrent();
        ensureFolder();
        current = new BufferedOutputStream(Files.newOutputStream(headPath, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND), 64 * 1024);
        currentIsHead = true;
    }

    private void openCurrentSegment(Segment seg) throws IOException {
        closeCurrent();
        current = new BufferedOutputStream(Files.newOutputStream(seg.path, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND), 64 * 1024);
        currentIsHead = false;
    }

    private Segment rollSegment() throws IOException {
        closeCurrent();
        ensureFolder();
        if (segments.size() >= MAX_SEGMENTS) {
            Segment oldest = segments.remove(0);
            cutLines += oldest.lines;
            cutBytes += oldest.bytes;
            cutFrom = Math.min(cutFrom, oldest.minSeq);
            cutTo = Math.max(cutTo, oldest.maxSeq);
            Files.deleteIfExists(oldest.path);
            Files.writeString(dir.resolve(CUT_NAME), cutFileText(), StandardCharsets.UTF_8);
        }
        Segment seg = new Segment(nextSegmentIndex, dir.resolve(String.format("%s%06d", SEGMENT_PREFIX,
                nextSegmentIndex)));
        nextSegmentIndex++;
        segments.add(seg);
        openCurrentSegment(seg);
        return seg;
    }

    private void ensureFolder() throws IOException {
        if (createFolder) {
            Files.createDirectories(dir);
        }
    }

    private String cutFileText() {
        return "ring_overflow dropped_lines=" + cutLines + " dropped_bytes=" + cutBytes + " from_seq=" + cutFrom
                + " to_seq=" + cutTo + "\n";
    }

    private void closeCurrent() throws IOException {
        if (current != null) {
            current.close();
            current = null;
        }
    }

    private void scanExisting() throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        if (Files.isRegularFile(headPath)) {
            headBytes = Files.size(headPath);
            headFull = headBytes > HEAD_BYTES - 512;
        }
        List<Path> found = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().startsWith(SEGMENT_PREFIX)).sorted().forEach(found::add);
        }
        for (Path p : found) {
            String name = p.getFileName().toString();
            int index = Integer.parseInt(name.substring(SEGMENT_PREFIX.length()));
            Segment seg = new Segment(index, p);
            seg.bytes = Files.size(p);
            long[] bytes = new long[1];
            readFile(p, new byte[64 * 1024], (k, seq, t) -> {
                seg.note(seq);
                return true;
            }, bytes);
            segments.add(seg);
            nextSegmentIndex = Math.max(nextSegmentIndex, index + 1);
            headFull = true;
        }
        Path cut = dir.resolve(CUT_NAME);
        if (Files.isRegularFile(cut)) {
            for (String part : Files.readString(cut, StandardCharsets.UTF_8).trim().split(" ")) {
                int eq = part.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                long v = Long.parseLong(part.substring(eq + 1));
                switch (part.substring(0, eq)) {
                    case "dropped_lines" -> cutLines = v;
                    case "dropped_bytes" -> cutBytes = v;
                    case "from_seq" -> cutFrom = v;
                    case "to_seq" -> cutTo = v;
                    default -> {
                    }
                }
            }
        }
    }
}
