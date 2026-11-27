package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryRunTag;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.NEVER;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.metric;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.mib;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * Plan sections 6.3 and 6.4 and the crash half of P2: the crash window, content de-duplication of the integrated
 * server's two files (one crash, {@code crash_dupes_n = 1}), the crash kind from the report itself, the reducer for
 * huge mod lists and over-size files, scrubbing of the reduced text, a crash in a run whose runtime never started,
 * the whole-file ownership scan (ZAR-676 R4-T1: every byte to the end, byte by byte, bounded; incomplete scans prove
 * nothing), and cancellation.
 */
public final class CrashReportSelfTest {

    private static final long T = 1_800_000_000_000L;

    private CrashReportSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("CrashReportSelfTest: PASS");
    }

    public static void run() {
        Path dir = TelemetrySelfTestSupport.tempDir("crash");
        try {
            reduceServerReport(dir);
            integratedServerPair(dir);
            distinctAndWindow(dir);
            hugeModList(dir);
            overSizeFile(dir);
            crashInRunWithoutRuntime(dir);
            ownershipScan(dir);
            ownershipConflictBound(dir);
            cancellation(dir);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static Path write(Path folder, String name, String text, long mtime) throws IOException {
        Files.createDirectories(folder);
        Path p = folder.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
        return p;
    }

    private static String text(CrashReportReducer.Reduced r) {
        return new String(r.text, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ the reducer

    private static void reduceServerReport(Path root) throws IOException {
        Path f = write(root.resolve("reduce"), "crash-2026-11-22_10.00.00-server.txt",
                TelemetrySelfTestSupport.fixture("crash-integrated-server.txt"), T);
        CrashReportReducer.Reduced r = CrashReportReducer.reduce(f, T, TelemetrySelfTestSupport.scrubber());
        String t = text(r);
        require(r.text.length <= CrashReportReducer.MAX_REDUCED_BYTES, "reduced size cap");
        for (String keep : new String[] {"Description: Exception in server tick loop", "-- Head --", "Thread: Server thread",
                "All players: <redacted>", "Level name: <redacted>", "Minecraft Version: 1.21.1", "Operating System: Windows",
                "Java Version: 21.0.11", "CPUs: 8", "NeoForge: net.neoforged:neoforge:21.1.201", "FML: 4.0.41",
                "Suspected Mods: Player2NPC (player2npc)", "playerengine-1.21.1-1.4.0-neoforge.jar", "|examplemod ",
                "(mod list: count=5 sha256=", "2.0.0.5", "Caused by: java.lang.NullPointerException",
                "at com.player2.playerengine.tasks.ExampleTask.tick(ExampleTask.java:123)"}) {
            require(t.contains(keep), "the reduced report keeps <" + keep + ">:\n" + t);
        }
        for (String drop : new String[] {"Processor Name", "JVM Flags", "Entity Type", "Java VM Version", "192.168.1.50",
                "TestPilot_9", "RealHome", "Crash Report UUID", "Player Count", "Eclipse Adoptium", "10.0.0.5"}) {
            require(!t.contains(drop), "the reduced report drops <" + drop + ">:\n" + t);
        }
        require(t.contains("<address> lost") && t.contains("<home>\\saves\\World"), "the exception line is scrubbed:\n" + t);
        require(r.crashKind.equals("integrated_server") && r.exceptionType.equals("java.lang.IllegalStateException"),
                "kind and type: " + r.crashKind + " " + r.exceptionType);
        require(r.exceptionValue.length() <= 512 && r.exceptionValue.contains("<player>") && !r.exceptionValue.contains("TestPilot"),
                "exception value scrubbed and bounded: " + r.exceptionValue);
        require(r.frames.size() >= 5 && r.frames.size() <= CrashReportReducer.MAX_EXCEPTION_FRAMES
                && r.frames.get(0).equals("com.player2.playerengine.tasks.ExampleTask.tick(ExampleTask.java:123)"),
                "frames: " + r.frames);
        require(r.modCount == 5 && r.modListHash.length() == 64 && !r.modListCapped, "mod list facts: " + r.modCount);
        require(CrashReportReducer.crashKind(null, "crash-x-client.txt").equals("client")
                && CrashReportReducer.crashKind(null, "crash-x-server.txt").equals("integrated_server")
                && CrashReportReducer.crashKind("Netty Server IO #1", "crash-x-server.txt").equals("other"),
                "crash kind: thread decides, the file suffix is only the tie-breaker");
        // The fixture holds the original: nothing of it is kept verbatim where scrubbing applies.
        Path fabric = write(root.resolve("reduce"), "crash-2026-11-22_11.30.00-client.txt",
                TelemetrySelfTestSupport.fixture("crash-client-render.txt"), T);
        CrashReportReducer.Reduced c = CrashReportReducer.reduce(fabric, T, TelemetrySelfTestSupport.scrubber());
        require(c.crashKind.equals("client") && c.modCount == 6 && text(c).contains("Operating System: Linux")
                && text(c).contains("fabric-api-base: Fabric API Base 0.4.42") && !text(c).contains("Loaded Shaderpack"),
                "fabric-style report: " + c.crashKind + " mods=" + c.modCount + "\n" + text(c));
        metric("crash reducer: server fixture " + r.text.length + " bytes kept (hash " + r.contentHash.substring(0, 12) + "...)");
    }

    // ------------------------------------------------------------------ de-duplication

    private static void integratedServerPair(Path root) throws IOException {
        Path crashes = CrashReportLocator.crashDir(root.resolve("pair"));
        String server = TelemetrySelfTestSupport.fixture("crash-integrated-server.txt");
        // The client copy is the same report written again by the client; its system details differ.
        String client = server.replace("\tCPUs: 8\n", "\tCPUs: 8\n\tLaunched Version: neoforge-21.1.201\n")
                .replace("1234567 bytes", "7654321 bytes");
        require(!client.equals(server), "the copies differ in their system details");
        write(crashes, "crash-2026-11-22_10.00.00-server.txt", server, T - 2_000);
        write(crashes, "crash-2026-11-22_10.00.01-client.txt", client, T - 1_000);
        CrashReportLocator.Window w = CrashReportLocator.window(T - 600_000, T);
        CrashReportLocator.Scan scan = CrashReportLocator.scan(crashes, w, Set.of(), TelemetrySelfTestSupport.scrubber(), NEVER);
        require(scan.crashes().size() == 1 && scan.dupes() == 1 && scan.filesRead() == 2 && !scan.interrupted(),
                "-server.txt + -client.txt with the same report: one crash, crash_dupes_n=1: " + scan.toMap());
        CrashReportReducer.Reduced one = scan.crashes().get(0);
        require(one.sourceName.endsWith("-server.txt") && one.crashKind.equals("integrated_server"),
                "the server copy is kept: " + one.sourceName);
        // Already reported hashes (the state keeps up to 64) are skipped.
        CrashReportLocator.Scan again = CrashReportLocator.scan(crashes, w, Set.of(one.contentHash),
                TelemetrySelfTestSupport.scrubber(), NEVER);
        require(again.crashes().isEmpty() && again.alreadyReported() == 2, "reported content is not sent twice: " + again.toMap());
        metric("crash de-duplication: server + client copy -> 1 crash, crash_dupes_n=1, kind=" + one.crashKind);
    }

    private static void distinctAndWindow(Path root) throws IOException {
        Path crashes = CrashReportLocator.crashDir(root.resolve("window"));
        long lastAlive = T - 3_600_000;
        long start = T;
        write(crashes, "crash-before-server.txt", TelemetrySelfTestSupport.fixture("crash-integrated-server.txt"), lastAlive - 5_001);
        write(crashes, "crash-edge-client.txt", TelemetrySelfTestSupport.fixture("crash-integrated-server.txt"), lastAlive - 5_000);
        write(crashes, "crash-late-client.txt", TelemetrySelfTestSupport.fixture("crash-integrated-server.txt"), start + 1);
        write(crashes, "notes.txt", "not a crash", T - 100);
        Path inside = write(crashes, "crash-2026-11-22_11.30.00-client.txt",
                TelemetrySelfTestSupport.fixture("crash-client-render.txt"), T - 500);
        write(crashes, "crash-at-start-server.txt", TelemetrySelfTestSupport.fixture("crash-integrated-server.txt"), start);
        CrashReportLocator.Window w = CrashReportLocator.window(lastAlive, start);
        List<CrashReportLocator.Candidate> listed = CrashReportLocator.list(crashes, w);
        List<String> names = new ArrayList<>();
        for (CrashReportLocator.Candidate c : listed) {
            names.add(c.path().getFileName().toString());
        }
        require(names.equals(List.of("crash-at-start-server.txt", inside.getFileName().toString())),
                "(last_alive_at - 5 s, start]: exclusive start, inclusive end, only crash-*.txt: " + names);
        CrashReportLocator.Scan scan = CrashReportLocator.scan(crashes, w, Set.of(), TelemetrySelfTestSupport.scrubber(), NEVER);
        require(scan.crashes().size() == 2 && scan.crashes().get(0).mtimeMillis <= scan.crashes().get(1).mtimeMillis,
                "two distinct crashes, earliest first: " + scan.toMap());
        require(CrashReportLocator.MAX_DISTINCT_PER_BUNDLE == 2, "two reports per crash bundle");

        // More files than the read limit: only the newest three are read.
        Path many = CrashReportLocator.crashDir(root.resolve("many"));
        for (int i = 0; i < 7; i++) {
            write(many, "crash-n" + i + "-client.txt", "---- Minecraft Crash Report ----\nDescription: d" + i + "\n\njava.lang.Error: e" + i
                    + "\n\tat a.B.c(B.java:1)\n", T - 100 - i);
        }
        List<CrashReportLocator.Candidate> newest = CrashReportLocator.list(many, CrashReportLocator.window(T - 60_000, T));
        require(newest.size() == 3 && newest.get(0).path().getFileName().toString().equals("crash-n0-client.txt"),
                "the newest 3 are read: " + newest.size());
        // A big folder: only the 500 newest entries are looked at (the newest crash is still found).
        Path big = CrashReportLocator.crashDir(root.resolve("big"));
        Files.createDirectories(big);
        for (int i = 0; i < 700; i++) {
            Path p = big.resolve("other-" + i + ".dat");
            Files.write(p, new byte[1]);
            Files.setLastModifiedTime(p, FileTime.fromMillis(T - 1_000_000 + i));
        }
        write(big, "crash-newest-client.txt", "---- Minecraft Crash Report ----\nDescription: x\n", T - 10);
        require(CrashReportLocator.list(big, CrashReportLocator.window(T - 2_000_000, T)).size() == 1, "folder listing is bounded and finds the crash");
        metric("crash window: exclusive start / inclusive end, newest 3, other files ignored");
    }

    // ------------------------------------------------------------------ big reports

    private static String bigReport(int mods, boolean padTail) {
        String head = TelemetrySelfTestSupport.fixture("crash-integrated-server.txt");
        int at = head.indexOf("\tMod List:\n");
        String before = head.substring(0, at);
        StringBuilder b = new StringBuilder(before);
        b.append("\tMod List:\n");
        // The crash's stack names com.player2.playerengine, so that mod is wanted; examplemod is named by the
        // suspected mods line and must be kept too; the rest beyond the first 200 entries is dropped.
        for (int i = 0; i < mods; i++) {
            String id = i == mods / 2 ? "playerengine" : i == mods / 3 ? "player2npc" : "filler" + i;
            b.append("\t\tfiller-").append(i).append(".jar").append(" ".repeat(20)).append("|Filler Mod ").append(i)
                    .append(" ".repeat(10)).append('|').append(id).append(" ".repeat(10)).append("|1.0.").append(i % 7)
                    .append(" ".repeat(10)).append("|Manifest: NOSIGNATURE\n");
        }
        b.append("\tCrash Report UUID: 0a1b2c3d-4e5f-6789-abcd-ef0123456789\n\tServer Running: true\n");
        if (padTail) {
            b.append("\tMore: ").append("z".repeat(200)).append('\n');
        }
        return b.toString();
    }

    private static void hugeModList(Path root) throws IOException {
        String report = bigReport(20_000, false);
        require(report.length() > 2_000_000 && report.length() < CrashReportReducer.READ_CAP_BYTES, "a 2 MB report: " + report.length());
        Path f = write(root.resolve("huge"), "crash-2026-11-22_12.00.00-server.txt", report, T);
        TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
        long start = System.nanoTime();
        CrashReportReducer.Reduced r = CrashReportReducer.reduce(f, T, TelemetrySelfTestSupport.scrubber());
        long millis = (System.nanoTime() - start) / 1_000_000;
        long peak = heap.stopAndGetPeak();
        String t = text(r);
        require(r.text.length <= CrashReportReducer.MAX_REDUCED_BYTES, "within 384 KiB: " + r.text.length);
        require(r.modListCapped && r.modCount == 20_000 && r.modListHash.length() == 64, "mod list capped, counted and hashed: " + r.modCount);
        require(t.contains("kind=mod_list_cap") && t.contains("(mod list: count=20000 sha256=" + r.modListHash + ")"), "mod_list_cap marker");
        require(t.contains("|playerengine") && t.contains("|player2npc"), "our two mods are kept");
        require(t.contains("filler-0.jar") && t.contains("filler-199.jar") && !t.contains("filler-5000.jar"),
                "the first 200 entries are kept, the middle is not");
        require(peak <= 8L << 20, "heap " + mib(peak) + " must stay within 8 MiB");
        // The hash is independent of entry order.
        List<String> reordered = new ArrayList<>(List.of(report.split("\n")));
        java.util.Collections.reverse(reordered.subList(reordered.indexOf("\tMod List:") + 1, reordered.size() - 2));
        CrashReportReducer.Reduced r2 = CrashReportReducer.reduceLines("crash-x-server.txt", T, reordered, TelemetrySelfTestSupport.scrubber());
        require(r2.modListHash.equals(r.modListHash), "the mod list hash does not depend on the order");
        metric("crash reducer, 20,000-mod report (" + mib(report.length()) + "): " + r.text.length + " bytes kept in " + millis
                + " ms, heap " + mib(peak) + ", mod_list_cap marker");
    }

    private static void overSizeFile(Path root) throws IOException {
        String report = bigReport(45_000, true);
        require(report.length() > CrashReportReducer.READ_CAP_BYTES, "over the 4 MiB read cap: " + report.length());
        Path f = write(root.resolve("over"), "crash-2026-11-22_12.30.00-server.txt", report, T);
        TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
        CrashReportReducer.Reduced r = CrashReportReducer.reduce(f, T, TelemetrySelfTestSupport.scrubber());
        long peak = heap.stopAndGetPeak();
        long skipped = Files.size(f) - CrashReportReducer.READ_HEAD_BYTES - CrashReportReducer.READ_TAIL_BYTES;
        require(r.readCapped && r.bytesRead <= CrashReportReducer.READ_HEAD_BYTES + CrashReportReducer.READ_TAIL_BYTES,
                "head 1 MiB + tail 512 KiB only: " + r.bytesRead);
        require(text(r).contains("kind=read_budget dropped_lines=? dropped_bytes=" + skipped),
                "read_budget marker with the unread bytes (" + skipped + "):\n" + text(r).substring(Math.max(0, text(r).indexOf("TELEMETRY-CUT") - 50)));
        require(r.text.length <= CrashReportReducer.MAX_REDUCED_BYTES && peak <= 8L << 20, "bounds: " + r.text.length + " bytes, heap " + mib(peak));
        require(text(r).contains("Description: Exception in server tick loop") && text(r).contains("kind=mod_list_cap"),
                "the beginning of the report survived the cut");
        metric("crash reducer, over-size report (" + mib(Files.size(f)) + "): read " + mib(r.bytesRead) + ", skipped " + mib(skipped)
                + ", kept " + r.text.length + " bytes, heap " + mib(peak));
    }

    // ------------------------------------------------------------------ crash in a run without the runtime

    private static void crashInRunWithoutRuntime(Path root) throws IOException {
        // The previous run that had the runtime was last alive at T0; a later run crashed while loading (no runtime,
        // no spool); this run (start T3) finds the crash file. No earlier run's log file is read (ZAR-676 R4-T1): the
        // crash bundle carries the prev_log_unavailable marker instead (DiagnosticsCollectorSelfTest).
        Path game = root.resolve("game");
        long lastAlive = T - 7_200_000;
        long crashTime = T - 1_800_000;
        long runStart = T;
        Path crashes = CrashReportLocator.crashDir(game);
        write(crashes, "crash-old-client.txt", TelemetrySelfTestSupport.fixture("crash-client-render.txt"), lastAlive - 3_600_000);
        write(crashes, "crash-loading-client.txt", TelemetrySelfTestSupport.fixture("crash-integrated-server.txt")
                .replace("Thread: Server thread", "Thread: main"), crashTime);

        CrashReportLocator.Scan scan = CrashReportLocator.scan(crashes, CrashReportLocator.window(lastAlive, runStart), Set.of(),
                TelemetrySelfTestSupport.scrubber(), NEVER);
        require(scan.crashes().size() == 1 && scan.crashes().get(0).sourceName.equals("crash-loading-client.txt")
                        && scan.crashes().get(0).crashKind.equals("client"),
                "only the crash inside the window is picked (the older one is not): " + scan.toMap());
        metric("crash without runtime start: crash inside (last_alive_at - 5 s, start] picked, older one ignored");
    }

    // ------------------------------------------------------------------ whole-file ownership scan (ZAR-676 R4-T1)

    private static void ownershipScan(Path root) throws IOException {
        Path dir = root.resolve("ownership");
        Files.createDirectories(dir);
        String a = TelemetryRunTag.newTag();
        String b = TelemetryRunTag.newTag();
        String report = TelemetrySelfTestSupport.fixture("crash-integrated-server.txt");
        LongSupplier clock = System::nanoTime;
        long far = System.nanoTime() + 60_000_000_000L;

        CrashReportLocator.Ownership o = own(dir, "one.txt", report + "\t" + TelemetryRunTag.line(a), far, clock);
        require(o.complete() && o.runTags().equals(Set.of(a)), "one tag, read to the end (no line break after it): " + o);
        o = own(dir, "twice.txt", report + "\t" + TelemetryRunTag.line(a) + "\n\t" + TelemetryRunTag.line(a) + "\n", far, clock);
        require(o.complete() && o.runTags().equals(Set.of(a)), "the same tag twice is one tag: " + o);
        o = own(dir, "none.txt", report, far, clock);
        require(o.complete() && o.runTags().isEmpty(), "no tag: " + o);
        // the marker straddles the boundary of two reads (64 KiB)
        String pad = "x".repeat(64 * 1024 - 10);
        o = own(dir, "split.txt", pad + TelemetryRunTag.line(b) + "\n" + report, far, clock);
        require(o.complete() && o.runTags().equals(Set.of(b)), "a tag across two reads is found: " + o);
        // a tag deep inside a 100 KiB line (the reducer keeps 16 KiB of a line; the ownership scan reads every byte)
        o = own(dir, "overlong.txt", report + "\tLong detail: " + "y".repeat(100 * 1024) + " " + TelemetryRunTag.line(b)
                + " " + "y".repeat(1024) + "\n\t" + TelemetryRunTag.line(a) + "\n", far, clock);
        require(o.complete() && o.runTags().equals(Set.of(a, b)), "a tag inside an overlong line is found: " + o);
        // damaged markers count as a tag of their own that no record holds
        String digits = a.substring(0, 31);
        for (String damaged : new String[] {TelemetryRunTag.MARKER + ": 0123456789ABCDEF0123456789ABCDEF",
                TelemetryRunTag.MARKER + ": " + digits + "\n", TelemetryRunTag.MARKER + ": " + a + "Z",
                TelemetryRunTag.MARKER + ":  " + a, TelemetryRunTag.MARKER + " " + a}) {
            o = own(dir, "damaged.txt", report + "\t" + damaged + "\n\t" + TelemetryRunTag.line(a) + "\n", far, clock);
            require(o.complete() && o.runTags().equals(Set.of(TelemetryRunTag.UNREADABLE, a)),
                    "a damaged marker is unreadable <" + damaged.replace("\n", "\\n") + ">: " + o);
        }
        o = own(dir, "nospace.txt", report + "\t" + TelemetryRunTag.MARKER + ":" + a + "\n", far, clock);
        require(o.complete() && o.runTags().equals(Set.of(a)), "the space after the colon is optional: " + o);
        o = own(dir, "glued.txt", report + "\t" + TelemetryRunTag.MARKER + TelemetryRunTag.line(a) + "\n", far, clock);
        require(o.complete() && o.runTags().equals(Set.of(TelemetryRunTag.UNREADABLE, a)),
                "a marker cut short and the next one: " + o);
        // a 6 MiB report: the authorized tag in its first MiB, another in the middle the reducer does not read
        Path big = dir.resolve("big.txt");
        try (OutputStream out = Files.newOutputStream(big)) {
            out.write((report + "\t" + TelemetryRunTag.line(a) + "\n").getBytes(StandardCharsets.UTF_8));
            byte[] filler = "\t\tfillermod: Filler Mod 1.0.0\n".repeat(4096).getBytes(StandardCharsets.UTF_8);
            for (long n = 0; n < 3L << 20; n += filler.length) {
                out.write(filler);
            }
            out.write(("\t" + TelemetryRunTag.line(b) + "\n").getBytes(StandardCharsets.UTF_8));
            for (long n = 0; n < 3L << 20; n += filler.length) {
                out.write(filler);
            }
        }
        o = scanFile(big, far, clock);
        require(o.complete() && o.runTags().equals(Set.of(a, b)) && o.bytesScanned() == Files.size(big),
                "the tag in the skipped middle of a 6 MiB report is found: " + o);
        // over the 16 MiB bound: never complete, nothing read
        Path huge = dir.resolve("huge.txt");
        try (OutputStream out = Files.newOutputStream(huge)) {
            out.write((report + "\t" + TelemetryRunTag.line(a) + "\n").getBytes(StandardCharsets.UTF_8));
            byte[] mib = new byte[1 << 20];
            java.util.Arrays.fill(mib, (byte) 'z');
            for (int i = 0; i < 16; i++) {
                out.write(mib);
            }
        }
        o = scanFile(huge, far, clock);
        require(!o.complete() && o.runTags().isEmpty() && o.bytesScanned() == 0,
                "over " + mib(CrashReportLocator.OWNERSHIP_SCAN_BYTES) + ": incomplete: " + o);
        // a read error part-way: incomplete
        AtomicInteger reads = new AtomicInteger();
        TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
            @Override
            public boolean failRead(Path source) {
                return source.equals(big) && reads.incrementAndGet() > 2;
            }
        });
        try {
            o = scanFile(big, far, clock);
        } finally {
            TelemetryFaults.clearForSelfTest();
        }
        require(!o.complete() && o.runTags().isEmpty() && o.bytesScanned() == 2L * 64 * 1024,
                "a read error after two reads: incomplete: " + o);
        // the crash scan's time limit passes part-way: incomplete
        AtomicInteger ticks = new AtomicInteger();
        o = scanFile(big, 10, () -> ticks.incrementAndGet());
        require(!o.complete() && o.runTags().isEmpty() && o.bytesScanned() < Files.size(big),
                "the time limit part-way: incomplete: " + o);
        metric("ownership scan: tags across reads, in overlong lines and in the skipped middle found; damaged tags "
                + "unreadable; over 16 MiB, a read error and the time limit leave it incomplete");
    }

    /**
     * ZAR-686 F1: a report just under the 16 MiB ownership bound holding about 300,000 distinct, well-formed run tags
     * (the authorized one first). Through the runtime's ownership path it is excluded before it is reduced, grouped or
     * counted, and the ownership scan keeps at most {@link CrashReportLocator#MAX_RETAINED_TAGS} tags, within the crash
     * scan's 8 MiB heap (keeping every tag would hold well over 8 MiB).
     */
    private static void ownershipConflictBound(Path root) throws IOException {
        Path crashes = CrashReportLocator.crashDir(root.resolve("ownership-many"));
        Files.createDirectories(crashes);
        Path f = crashes.resolve("crash-2026-11-22_13.00.00-client.txt");
        String authorized = TelemetryRunTag.newTag();
        long tags = 1;
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(f), 1 << 20)) {
            byte[] head = (TelemetrySelfTestSupport.fixture("crash-integrated-server.txt") + "\t"
                    + TelemetryRunTag.line(authorized) + "\n").getBytes(StandardCharsets.UTF_8);
            out.write(head);
            long size = head.length;
            byte[] line = ("\t" + TelemetryRunTag.line(String.format("%032x", 0L)) + "\n").getBytes(StandardCharsets.UTF_8);
            for (long i = 1; size + line.length <= CrashReportLocator.OWNERSHIP_SCAN_BYTES - 4096; i++, tags++) {
                out.write(("\t" + TelemetryRunTag.line(String.format("%032x", i)) + "\n").getBytes(StandardCharsets.UTF_8));
                size += line.length;
            }
        }
        Files.setLastModifiedTime(f, FileTime.fromMillis(T - 1_000));
        long fileSize = Files.size(f);
        require(fileSize > 15L << 20 && fileSize <= CrashReportLocator.OWNERSHIP_SCAN_BYTES && tags > 280_000,
                "a report near 16 MiB with " + tags + " distinct tags: " + fileSize);

        List<CrashReportLocator.Ownership> seen = new ArrayList<>();
        TelemetrySelfTestSupport.HeapSampler heap = new TelemetrySelfTestSupport.HeapSampler();
        CrashReportLocator.Scan scan = CrashReportLocator.scan(crashes, CrashReportLocator.window(T - 60_000, T), Set.of(),
                TelemetrySelfTestSupport.scrubber(), NameGuard.known(List.of()), NEVER, o -> {
                    seen.add(o);
                    return DiagnosticsCollector.ownedBy(o, authorized);
                }, System::nanoTime);
        long peak = heap.stopAndGetPeak();
        require(scan.excluded() == 1 && scan.crashes().isEmpty() && scan.dupes() == 0 && scan.alreadyReported() == 0
                        && scan.filesRead() == 1 && scan.bytesRead() == fileSize && !scan.interrupted(),
                "excluded before reduction, grouping and counts (only the ownership scan's bytes were read): " + scan.toMap());
        require(seen.size() == 1, "one ownership decision: " + seen.size());
        CrashReportLocator.Ownership o = seen.get(0);
        require(o.complete() && o.bytesScanned() == fileSize && o.runTags().size() == CrashReportLocator.MAX_RETAINED_TAGS
                        && o.runTags().contains(authorized) && o.runTags().contains(String.format("%032x", 1L)),
                "the scan read to the end and kept only the first tag and the first conflicting one, not " + tags + ": "
                        + o.runTags());
        require(peak <= 8L << 20, "ownership scan heap " + mib(peak) + " must stay within 8 MiB");
        Files.delete(f);
        // the conflict is sticky: two other tags first, the authorized one after them is not kept
        String report = TelemetrySelfTestSupport.fixture("crash-integrated-server.txt");
        CrashReportLocator.Ownership last = own(root.resolve("ownership"), "sticky.txt", report + "\t"
                        + TelemetryRunTag.line(String.format("%032x", 7L)) + "\n\t" + TelemetryRunTag.line(String.format("%032x", 8L))
                        + "\n\t" + TelemetryRunTag.line(authorized) + "\n\t" + TelemetryRunTag.line(authorized) + "\n",
                System.nanoTime() + 60_000_000_000L, System::nanoTime);
        require(last.complete() && last.runTags().equals(Set.of(String.format("%032x", 7L), String.format("%032x", 8L)))
                        && !DiagnosticsCollector.ownedBy(last, authorized),
                "a conflict is sticky: the authorized tag after it is not kept and does not make it eligible: " + last);
        metric("ownership scan, " + mib(fileSize) + " report with " + tags + " distinct tags: excluded before reduction, "
                + o.runTags().size() + " tags kept, heap " + mib(peak));
    }

    private static CrashReportLocator.Ownership own(Path dir, String name, String text, long deadline, LongSupplier clock)
            throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return scanFile(p, deadline, clock);
    }

    private static CrashReportLocator.Ownership scanFile(Path p, long deadline, LongSupplier clock) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(p.toFile(), "r")) {
            return CrashReportLocator.ownership(raf, p, raf.length(), deadline, clock);
        }
    }

    private static void cancellation(Path root) throws IOException {
        Path crashes = CrashReportLocator.crashDir(root.resolve("cancel"));
        for (int i = 0; i < 3; i++) {
            write(crashes, "crash-c" + i + "-client.txt", "---- Minecraft Crash Report ----\nDescription: d" + i + "\n", T - 10 - i);
        }
        AtomicInteger calls = new AtomicInteger();
        CrashReportLocator.Scan scan = CrashReportLocator.scan(crashes, CrashReportLocator.window(T - 60_000, T), Set.of(),
                TelemetrySelfTestSupport.scrubber(), () -> calls.incrementAndGet() > 1);
        require(scan.interrupted() && scan.crashes().isEmpty(), "a cancelled scan reports nothing as complete: " + scan.toMap());
        require(scan.bytesRead() <= CrashReportReducer.READ_CAP_BYTES, "and stays within bounds");
    }
}
