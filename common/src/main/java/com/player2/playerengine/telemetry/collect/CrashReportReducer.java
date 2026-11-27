package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Plan sections 6.3 and 6.4: reads one crash report with a bounded read and reduces it to what the study needs, then
 * scrubs it. Streaming: lines are processed one at a time, so even a report with a huge mod list never needs more
 * than the bounded buffers below (at most 64 KiB of mod-list lines are held, plus the kept output of at most
 * {@link #MAX_REDUCED_BYTES}).
 *
 * <p>Read cap: {@link #READ_CAP_BYTES}; a larger file is read as its first 1 MiB and its last 512 KiB with a
 * {@code read_budget} cut marker between them. Kept, in order: header and description; the first exception with at
 * most 128 stack lines and its causes; the {@code Head} and {@code Affected level} sections (at most 100 lines
 * each); from the system details only the Minecraft version, loader and version, Java version, OS family, memory,
 * CPU count and the mod list. A mod list over 64 KiB keeps the count, a hash of the sorted entries, every entry of a
 * mod named in the stack trace or the suspected-mods line, our two mods and the first 200 entries, with a
 * {@code mod_list_cap} marker. A line that carries a run tag (ZAR-673 T1) is dropped, wherever it stands. Whose report
 * it is was decided before this reduction, by the whole-file ownership scan of {@link CrashReportLocator} (ZAR-676
 * R4-T1); the read caps here bound only what is kept, never ownership.
 */
public final class CrashReportReducer {

    public static final long READ_CAP_BYTES = 4L << 20;
    public static final long READ_HEAD_BYTES = 1L << 20;
    public static final long READ_TAIL_BYTES = 512L << 10;
    public static final int MAX_REDUCED_BYTES = 384 * 1024;
    public static final int MAX_STACK_LINES = 128;
    public static final int MAX_SECTION_LINES = 100;
    public static final int MOD_LIST_WHOLE_BYTES = 64 * 1024;
    public static final int MOD_LIST_FIRST_ENTRIES = 200;
    public static final int MAX_EXCEPTION_FRAMES = 50;
    public static final int MAX_EXCEPTION_VALUE_CHARS = 512;

    private static final String SEPARATOR_WALKTHROUGH = "A detailed walkthrough";
    private static final String[] OUR_MOD_IDS = {"playerengine", "player2npc"};

    /** A reduced, scrubbed crash report. */
    public static final class Reduced {
        public final String sourceName;
        public final long mtimeMillis;
        public final byte[] text;
        public final String contentHash;
        public final String crashKind;
        public final String exceptionType;
        public final String exceptionValue;
        public final List<String> frames;
        final List<ExceptionData.Exc> exceptions;
        public final int modCount;
        public final String modListHash;
        public final long bytesRead;
        public final boolean readCapped;
        public final boolean modListCapped;

        Reduced(String sourceName, long mtimeMillis, byte[] text, String contentHash, String crashKind,
                String exceptionType, String exceptionValue, List<String> frames, List<ExceptionData.Exc> exceptions,
                int modCount, String modListHash, long bytesRead, boolean readCapped, boolean modListCapped) {
            this.exceptions = exceptions;
            this.sourceName = sourceName;
            this.mtimeMillis = mtimeMillis;
            this.text = text;
            this.contentHash = contentHash;
            this.crashKind = crashKind;
            this.exceptionType = exceptionType;
            this.exceptionValue = exceptionValue;
            this.frames = frames;
            this.modCount = modCount;
            this.modListHash = modListHash;
            this.bytesRead = bytesRead;
            this.readCapped = readCapped;
            this.modListCapped = modListCapped;
        }
    }

    private CrashReportReducer() {
    }

    /**
     * Reads and reduces one crash report file.
     *
     */
    public static Reduced reduce(java.nio.file.Path file, long mtimeMillis, TelemetryScrubber scrubber)
            throws IOException {
        return reduce(file, mtimeMillis, scrubber, NameGuard.known(List.of()));
    }

    /**
     * As {@link #reduce(java.nio.file.Path, long, TelemetryScrubber)} through a name guard (ZAR-656 R3): the crash
     * path runs with {@link NameGuard#unavailable()}, so free-text values (description, exception messages, unlisted
     * detail values) are removed while the structure, exception types, frames and system details stay.
     */
    public static Reduced reduce(java.nio.file.Path file, long mtimeMillis, TelemetryScrubber scrubber, NameGuard guard)
            throws IOException {
        if (TelemetryFaults.readFails(file)) {
            throw new IOException("read fault (self-test)");
        }
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            return reduce(raf, file.getFileName().toString(), mtimeMillis, raf.length(), scrubber, guard);
        }
    }

    /**
     * As above from a file already open: the first {@code length} bytes of {@code raf}, the bytes its ownership scan
     * read to the end (ZAR-676 R4-T1), so the text reduced is the text whose ownership was proven.
     */
    static Reduced reduce(RandomAccessFile raf, String name, long mtimeMillis, long length, TelemetryScrubber scrubber,
                          NameGuard guard) throws IOException {
        State st = new State(scrubber, guard);
        long[] bytesRead = new long[1];
        boolean capped = readLines(raf, length, st::line, st::readCut, bytesRead);
        return st.finish(name, mtimeMillis, bytesRead[0], capped);
    }

    /** Reduces report text given as lines (tests and tools); the read cap does not apply. */
    public static Reduced reduceLines(String name, long mtimeMillis, List<String> lines, TelemetryScrubber scrubber) {
        return reduceLines(name, mtimeMillis, lines, scrubber, NameGuard.known(List.of()));
    }

    public static Reduced reduceLines(String name, long mtimeMillis, List<String> lines, TelemetryScrubber scrubber,
                                      NameGuard guard) {
        State st = new State(scrubber, guard);
        for (String l : lines) {
            st.line(l);
        }
        return st.finish(name, mtimeMillis, 0, false);
    }

    // ------------------------------------------------------------------ bounded read

    /** Returns true when the file was larger than the cap and only head + tail were read. */
    private static boolean readLines(RandomAccessFile raf, long size, Consumer<String> lines, Consumer<Long> cut,
                                     long[] bytesRead) throws IOException {
        if (size <= READ_CAP_BYTES) {
            bytesRead[0] = splitLines(raf, 0, size, false, false, lines);
            return false;
        }
        long head = splitLines(raf, 0, READ_HEAD_BYTES, false, true, lines);
        long tailStart = size - READ_TAIL_BYTES;
        cut.accept(tailStart - READ_HEAD_BYTES);
        long tail = splitLines(raf, tailStart, READ_TAIL_BYTES, true, false, lines);
        bytesRead[0] = head + tail;
        return true;
    }

    /** Splits [start, start+length) into lines; drops a torn first and/or last line when asked. */
    private static long splitLines(RandomAccessFile raf, long start, long length, boolean dropFirst,
                                   boolean dropLast, Consumer<String> sink) throws IOException {
        raf.seek(start);
        byte[] buf = new byte[64 * 1024];
        ByteArrayOutputStream line = new ByteArrayOutputStream(256);
        long remaining = length;
        boolean first = dropFirst;
        boolean overlong = false;
        while (remaining > 0) {
            int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n <= 0) {
                break;
            }
            remaining -= n;
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n') {
                    if (first) {
                        first = false;
                    } else if (!overlong) {
                        sink.accept(decode(line));
                    }
                    line.reset();
                    overlong = false;
                } else if (line.size() < 16 * 1024) {
                    line.write(b);
                } else {
                    overlong = true;
                }
            }
        }
        if (!dropLast && !first && line.size() > 0) {
            sink.accept(decode(line));
        }
        return length - remaining;
    }

    private static String decode(ByteArrayOutputStream line) {
        String s = line.toString(StandardCharsets.UTF_8);
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }

    // ------------------------------------------------------------------ reduction state machine

    private enum Section {
        HEADER, EXCEPTION, HEAD, AFFECTED_LEVEL, SYSTEM_DETAILS, OTHER
    }

    private static final class State {
        private final TelemetryScrubber scrubber;
        private final NameGuard guard;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
        private boolean outputFull;
        private Section section = Section.HEADER;
        private int sectionLines;

        // exception block
        private boolean afterDescription;
        private boolean inExceptionBlock;
        private boolean exceptionDone;
        private int stackLines;
        private String description = "";
        private String firstExceptionLine;
        private final List<String> frames = new ArrayList<>();
        private final List<ExceptionData.Exc> chain = new ArrayList<>();
        private final List<List<ExceptionData.Frame>> chainFrames = new ArrayList<>();
        private final StringBuilder stackText = new StringBuilder();

        // head
        private String threadName;
        private String suspectedLower = "";

        // mod list
        private boolean inModList;
        private int modEntries;
        private boolean modListCapped;
        private int modBytes;
        private final List<String> heldEntries = new ArrayList<>();
        private final List<String> heldIds = new ArrayList<>();
        private long modLinesDropped;
        private byte[] digests = new byte[32 * 256];
        private int digestCount;

        State(TelemetryScrubber scrubber, NameGuard guard) {
            this.scrubber = scrubber;
            this.guard = guard;
        }

        void readCut(Long skippedBytes) {
            emit(CutMarker.format(CutMarker.READ_BUDGET, -1, skippedBytes, CutMarker.UNKNOWN_SEQ,
                    CutMarker.UNKNOWN_SEQ));
        }

        void line(String raw) {
            String l = raw;
            if (TelemetryRunTag.marks(l)) {
                return; // the run tag stays on this computer: its line is never kept (T1)
            }
            if (l.startsWith("-- ") && l.endsWith(" --")) {
                endModList();
                String name = l.substring(3, l.length() - 3).trim();
                sectionLines = 0;
                switch (name) {
                    case "Head" -> section = Section.HEAD;
                    case "Affected level" -> section = Section.AFFECTED_LEVEL;
                    case "System Details" -> section = Section.SYSTEM_DETAILS;
                    default -> section = Section.OTHER;
                }
                if (section != Section.OTHER) {
                    emit(l);
                }
                return;
            }
            switch (section) {
                case HEADER, EXCEPTION -> headerLine(l);
                case HEAD -> headLine(l);
                case AFFECTED_LEVEL -> affectedLine(l);
                case SYSTEM_DETAILS -> systemDetailsLine(l);
                default -> {
                }
            }
        }

        private void headerLine(String l) {
            if (l.startsWith(SEPARATOR_WALKTHROUGH)) {
                inExceptionBlock = false;
                exceptionDone = true;
                section = Section.OTHER;
                return;
            }
            if (!afterDescription) {
                if (l.startsWith("Description:")) {
                    afterDescription = true;
                    description = l;
                }
                if (guard.namesKnown() || l.startsWith("----") || l.startsWith("Time:") || l.isBlank()) {
                    emit(guard.text(scrub(l)));
                } else if (l.startsWith("Description:")) {
                    emit("Description: " + NameGuard.REMOVED);
                } else {
                    emit(NameGuard.REMOVED); // the report's comment line
                }
                return;
            }
            if (exceptionDone) {
                return;
            }
            if (!inExceptionBlock) {
                if (l.isBlank()) {
                    return;
                }
                inExceptionBlock = true;
                firstExceptionLine = l;
                startChainEntry(l);
                emit("");
                emit(guard.exceptionHeader(scrub(l)));
                return;
            }
            if (l.isBlank()) {
                inExceptionBlock = false;
                exceptionDone = true;
                return;
            }
            String t = l.stripLeading();
            if (t.startsWith("at ")) {
                if (stackLines < MAX_STACK_LINES) {
                    stackLines++;
                    String frameText = scrub(t.substring(3).strip());
                    if (chain.size() <= 1 && frames.size() < MAX_EXCEPTION_FRAMES) {
                        frames.add(frameText);
                    }
                    addChainFrame(frameText);
                    stackText.append(t).append('\n');
                    emit(scrub(l));
                }
                return;
            }
            // Cause headers and "... n more".
            if (l.startsWith("Caused by:") || t.startsWith("...") || t.startsWith("Suppressed:")) {
                if (l.startsWith("Caused by:")) {
                    startChainEntry(l.substring("Caused by:".length()).strip());
                }
                if (stackText.length() < 64 * 1024) {
                    stackText.append(t).append('\n');
                }
                if (guard.namesKnown() || t.startsWith("...")) {
                    emit(guard.text(scrub(l)));
                } else if (t.startsWith("Suppressed:")) {
                    String lead = l.substring(0, l.length() - t.length());
                    emit(lead + "Suppressed: " + guard.exceptionHeader(scrub(t.substring("Suppressed:".length()).strip())));
                } else {
                    emit(guard.exceptionHeader(scrub(l)));
                }
            }
        }

        /** A new exception of the chain: the exception itself and at most two causes (type and scrubbed message). */
        private void startChainEntry(String headerText) {
            if (chain.size() >= ExceptionData.MAX_ENTRIES) {
                chainFrames.add(null);
                chain.add(null);
                return;
            }
            String e = headerText.strip();
            int colon = e.indexOf(':');
            String type = colon < 0 ? e : e.substring(0, colon).strip();
            String value = colon < 0 ? "" : guard.value(scrub(e.substring(colon + 1).strip()));
            if (value.length() > MAX_EXCEPTION_VALUE_CHARS) {
                value = value.substring(0, MAX_EXCEPTION_VALUE_CHARS);
            }
            chainFrames.add(new ArrayList<>());
            chain.add(new ExceptionData.Exc(type, value, null));
        }

        private void addChainFrame(String frameText) {
            if (chainFrames.isEmpty()) {
                return;
            }
            List<ExceptionData.Frame> current = chainFrames.get(chainFrames.size() - 1);
            if (current == null || current.size() >= ExceptionData.MAX_FRAMES) {
                return;
            }
            ExceptionData.Frame f = ExceptionData.parseFrame(frameText);
            if (f != null) {
                current.add(f);
            }
        }

        private List<ExceptionData.Exc> finishChain() {
            List<ExceptionData.Exc> out = new ArrayList<>();
            for (int i = 0; i < chain.size() && out.size() < ExceptionData.MAX_ENTRIES; i++) {
                ExceptionData.Exc c = chain.get(i);
                if (c != null) {
                    out.add(new ExceptionData.Exc(c.type(), c.value(), chainFrames.get(i)));
                }
            }
            return out;
        }

        private void headLine(String l) {
            if (l.startsWith("Thread:")) {
                threadName = l.substring("Thread:".length()).strip();
            }
            String t = l.stripLeading();
            if (t.startsWith("at ") && stackText.length() < 64 * 1024) {
                stackText.append(t).append('\n');
            }
            sectionLine(l);
        }

        private void affectedLine(String l) {
            String t = l.stripLeading();
            String s = l;
            if (t.startsWith("All players:")) {
                s = "\tAll players: <redacted>";
            } else if (t.startsWith("Level name:") || t.startsWith("Level Name:")) {
                s = "\tLevel name: <redacted>";
            }
            sectionLine(s);
        }

        private void sectionLine(String l) {
            if (sectionLines < MAX_SECTION_LINES) {
                sectionLines++;
                emit(guard.crashDetail(scrub(l)));
            }
        }

        private void systemDetailsLine(String l) {
            if (l.isBlank()) {
                return;
            }
            if (inModList) {
                int depth = indentDepth(l);
                if (depth >= 2) {
                    modEntry(l);
                    return;
                }
                endModList();
            }
            String t = l.strip();
            int colon = t.indexOf(':');
            if (colon < 0) {
                return;
            }
            String key = t.substring(0, colon).strip();
            String value = t.substring(colon + 1).strip();
            String lower = key.toLowerCase(Locale.ROOT);
            switch (lower) {
                case "minecraft version", "minecraft version id", "cpus", "memory" ->
                        emit("\t" + key + ": " + scrub(value));
                case "operating system" -> emit("\t" + key + ": " + osFamily(value));
                case "java version" -> emit("\t" + key + ": " + javaVersion(value));
                case "suspected mods" -> {
                    suspectedLower = value.toLowerCase(Locale.ROOT);
                    emit("\t" + key + ": " + scrub(value));
                }
                case "mod list", "fabric mods", "loaded mods", "mods" -> {
                    emit("\t" + key + ":");
                    inModList = true;
                    modEntries = 0;
                    heldEntries.clear();
                    heldIds.clear();
                    modBytes = 0;
                    modListCapped = false;
                }
                default -> {
                    if (lower.startsWith("neoforge") || lower.startsWith("forge") || lower.startsWith("fml")
                            || lower.startsWith("fabric loader") || lower.startsWith("modlauncher")
                            || lower.startsWith("mod loader")) {
                        emit("\t" + key + ": " + scrub(value));
                    }
                }
            }
        }

        private static int indentDepth(String l) {
            int tabs = 0;
            int i = 0;
            while (i < l.length() && (l.charAt(i) == '\t' || l.charAt(i) == ' ')) {
                tabs += l.charAt(i) == '\t' ? 1 : 0;
                i++;
            }
            return tabs;
        }

        private static String osFamily(String value) {
            String v = value.toLowerCase(Locale.ROOT);
            if (v.startsWith("windows")) {
                return "Windows";
            }
            if (v.startsWith("mac") || v.startsWith("darwin")) {
                return "macOS";
            }
            if (v.startsWith("linux")) {
                return "Linux";
            }
            return "other";
        }

        private static String javaVersion(String value) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?")
                    .matcher(value);
            if (!m.find()) {
                return "unknown";
            }
            StringBuilder b = new StringBuilder(m.group(1));
            if (m.group(2) != null) {
                b.append('.').append(m.group(2));
            }
            if (m.group(3) != null) {
                b.append('.').append(m.group(3));
            }
            return b.toString();
        }

        // ---- mod list

        private void modEntry(String line) {
            modEntries++;
            digest(line.strip());
            String id = modId(line);
            if (!modListCapped) {
                modBytes += line.length() + 1;
                heldEntries.add(line);
                heldIds.add(id);
                if (modBytes > MOD_LIST_WHOLE_BYTES) {
                    modListCapped = true;
                    List<String> lines = new ArrayList<>(heldEntries);
                    List<String> ids = new ArrayList<>(heldIds);
                    heldEntries.clear();
                    heldIds.clear();
                    for (int i = 0; i < lines.size(); i++) {
                        keepIfWanted(lines.get(i), ids.get(i), i + 1);
                    }
                }
                return;
            }
            keepIfWanted(line, id, modEntries);
        }

        private void keepIfWanted(String line, String id, int ordinal) {
            boolean wanted = ordinal <= MOD_LIST_FIRST_ENTRIES || isOurs(id) || inStackOrSuspected(id);
            if (wanted) {
                emit(scrubber.scrubModListEntry(line));
            } else {
                modLinesDropped++;
            }
        }

        private static boolean isOurs(String id) {
            for (String o : OUR_MOD_IDS) {
                if (o.equalsIgnoreCase(id)) {
                    return true;
                }
            }
            return false;
        }

        private boolean inStackOrSuspected(String id) {
            if (id == null || id.length() < 4) {
                return false;
            }
            String lower = id.toLowerCase(Locale.ROOT);
            return suspectedLower.contains(lower) || stackLower().contains(lower);
        }

        private String stackLowerCache;
        private int stackLowerLen = -1;

        private String stackLower() {
            if (stackLowerLen != stackText.length()) {
                stackLowerCache = stackText.toString().toLowerCase(Locale.ROOT);
                stackLowerLen = stackText.length();
            }
            return stackLowerCache;
        }

        private static String modId(String line) {
            String t = line.strip();
            if (t.indexOf('|') >= 0) {
                String[] cols = t.split("\\|");
                return cols.length >= 3 ? cols[2].strip() : cols[0].strip();
            }
            int colon = t.indexOf(':');
            return colon > 0 ? t.substring(0, colon).strip() : t;
        }

        private void endModList() {
            if (!inModList) {
                return;
            }
            inModList = false;
            if (!modListCapped) {
                for (String e : heldEntries) {
                    emit(scrubber.scrubModListEntry(e));
                }
            }
            String hash = modListHash();
            emit("\t\t(mod list: count=" + modEntries + " sha256=" + hash + ")");
            if (modListCapped) {
                emit(CutMarker.format(CutMarker.MOD_LIST_CAP, modLinesDropped, -1, CutMarker.UNKNOWN_SEQ,
                        CutMarker.UNKNOWN_SEQ));
            }
            modListCappedEver |= modListCapped;
            lastModCount = modEntries;
            lastModHash = hash;
            heldEntries.clear();
            heldIds.clear();
        }

        private boolean modListCappedEver;
        private int lastModCount;
        private String lastModHash = "";

        private void digest(String entry) {
            MessageDigest md = sha256();
            byte[] d = md.digest(entry.getBytes(StandardCharsets.UTF_8));
            if ((digestCount + 1) * 32 > digests.length) {
                digests = Arrays.copyOf(digests, digests.length * 2);
            }
            System.arraycopy(d, 0, digests, digestCount * 32, 32);
            digestCount++;
        }

        /** SHA-256 over the sorted per-entry digests: independent of the order of the entries. */
        private String modListHash() {
            byte[][] all = new byte[digestCount][];
            for (int i = 0; i < digestCount; i++) {
                all[i] = Arrays.copyOfRange(digests, i * 32, i * 32 + 32);
            }
            Arrays.sort(all, Arrays::compare);
            MessageDigest md = sha256();
            for (byte[] d : all) {
                md.update(d);
            }
            digestCount = 0;
            return hex(md.digest());
        }

        // ---- output

        private String scrub(String s) {
            return scrubber.scrub(s);
        }

        private void emit(String line) {
            if (outputFull) {
                return;
            }
            byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8);
            if (out.size() + b.length > MAX_REDUCED_BYTES - 256) {
                outputFull = true;
                byte[] m = (CutMarker.format(CutMarker.BUNDLE_CAP, -1, -1, CutMarker.UNKNOWN_SEQ,
                        CutMarker.UNKNOWN_SEQ) + "\n").getBytes(StandardCharsets.UTF_8);
                out.write(m, 0, m.length);
                return;
            }
            out.write(b, 0, b.length);
        }

        Reduced finish(String name, long mtimeMillis, long bytesRead, boolean readCapped) {
            endModList();
            String exceptionType = "";
            String exceptionValue = "";
            if (firstExceptionLine != null) {
                String e = firstExceptionLine.strip();
                int colon = e.indexOf(':');
                exceptionType = colon < 0 ? e : e.substring(0, colon).strip();
                exceptionValue = colon < 0 ? "" : guard.value(scrub(e.substring(colon + 1).strip()));
                if (exceptionValue.length() > MAX_EXCEPTION_VALUE_CHARS) {
                    exceptionValue = exceptionValue.substring(0, MAX_EXCEPTION_VALUE_CHARS);
                }
            }
            String kind = crashKind(threadName, name);
            StringBuilder hashInput = new StringBuilder(scrub(description)).append('\n')
                    .append(firstExceptionLine == null ? "" : scrub(firstExceptionLine.strip())).append('\n');
            for (int i = 0; i < Math.min(5, frames.size()); i++) {
                hashInput.append(frames.get(i)).append('\n');
            }
            String hash = hex(sha256().digest(hashInput.toString().getBytes(StandardCharsets.UTF_8)));
            return new Reduced(name, mtimeMillis, out.toByteArray(), hash, kind, exceptionType, exceptionValue,
                    List.copyOf(frames), finishChain(), lastModCount, lastModHash, bytesRead, readCapped, modListCappedEver);
        }
    }

    /** Thread line of the head section decides; the file name suffix is only a tie-breaker. */
    static String crashKind(String thread, String fileName) {
        if (thread != null && !thread.isEmpty()) {
            if (thread.equals("Server thread")) {
                return "integrated_server";
            }
            if (thread.equals("Render thread") || thread.equals("main")) {
                return "client";
            }
            return "other";
        }
        if (fileName != null && fileName.endsWith("-server.txt")) {
            return "integrated_server";
        }
        if (fileName != null && fileName.endsWith("-client.txt")) {
            return "client";
        }
        return "other";
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) {
            s.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return s.toString();
    }
}
