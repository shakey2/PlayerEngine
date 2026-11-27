package com.player2.playerengine.telemetry.collect;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory;
import org.apache.logging.log4j.core.config.builder.impl.BuiltConfiguration;

/** Shared helpers of the telemetry collect self-tests (not used by production code). */
public final class TelemetrySelfTestSupport {

    static final UUID ACCOUNT_UUID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    static final String ACCOUNT_NAME = "TestPilot_9";
    static final String OS_USER = "ospilot";
    static final String HOME_DIR = "C:\\Users\\RealHome";
    static final BooleanSupplier NEVER = () -> false;

    /** One line per measurement; the suite prints them after its table. */
    private static final List<String> METRICS = Collections.synchronizedList(new ArrayList<>());

    /** The measurements recorded so far (times, heap, bytes read); the suite prints them after its table. */
    public static List<String> metrics() {
        synchronized (METRICS) {
            return new ArrayList<>(METRICS);
        }
    }

    private TelemetrySelfTestSupport() {
    }

    static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    /** Records and prints one measurement line. */
    public static void metric(String line) {
        METRICS.add(line);
        System.out.println("  metric: " + line);
    }

    static TelemetryScrubber scrubber() {
        TelemetryScrubber s = new TelemetryScrubber(ACCOUNT_UUID, ACCOUNT_NAME, OS_USER, HOME_DIR);
        s.addPlayerName("Bob_Seen");
        return s;
    }

    static Path tempDir(String prefix) {
        try {
            return Files.createTempDirectory("telemetry-selftest-" + prefix + "-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort: a temp folder
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }

    // ------------------------------------------------------------------ fixtures

    static String fixture(String name) {
        try (InputStream in = TelemetrySelfTestSupport.class.getClassLoader()
                .getResourceAsStream("telemetry-fixtures/" + name)) {
            require(in != null, "fixture resource missing: telemetry-fixtures/" + name
                    + " (the telemetrySelfTest classpath must include src/test/resources)");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> fixtureLines(String name) {
        return List.of(fixture(name).split("\\r?\\n", -1));
    }

    // ------------------------------------------------------------------ heap measurement

    static long usedHeap() {
        Runtime rt = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return rt.totalMemory() - rt.freeMemory();
    }

    /** Samples the live heap (after a collection) each time it is run; reports the largest growth. */
    static final class HeapProbe implements Runnable {
        private final long baseline;
        private long peak;
        private int samples;

        HeapProbe() {
            this.baseline = usedHeap();
        }

        @Override
        public void run() {
            peak = Math.max(peak, usedHeap() - baseline);
            samples++;
        }

        long peakBytes() {
            return Math.max(0, peak);
        }

        int samples() {
            return samples;
        }
    }

    /** Samples the live heap from a second thread while a single long call runs; reports the largest growth. */
    static final class HeapSampler implements AutoCloseable {
        private final long baseline;
        private volatile long peak;
        private volatile boolean stop;
        private final Thread thread;

        HeapSampler() {
            this.baseline = usedHeap();
            this.thread = new Thread(() -> {
                while (!stop) {
                    System.gc();
                    Runtime rt = Runtime.getRuntime();
                    peak = Math.max(peak, rt.totalMemory() - rt.freeMemory() - baseline);
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "telemetry-selftest-heap-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        long stopAndGetPeak() {
            stop = true;
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Math.max(0, peak);
        }

        @Override
        public void close() {
            stopAndGetPeak();
        }
    }

    /** A started private Log4j context whose root logger accepts every level and has no appender. */
    static LoggerContext privateContext(String name) {
        ConfigurationBuilder<BuiltConfiguration> cb = ConfigurationBuilderFactory.newConfigurationBuilder();
        cb.add(cb.newRootLogger(Level.ALL));
        LoggerContext ctx = new LoggerContext(name);
        ctx.start(cb.build());
        return ctx;
    }

    static String mib(long bytes) {
        return String.format("%.2f MiB", bytes / (1024.0 * 1024.0));
    }

    // ------------------------------------------------------------------ synthetic game log

    /** One synthetic event. */
    static final class Ev {
        String logger;
        int level;
        String thread = "Server thread";
        String message;
        Throwable thrown;
        /** Approximate size of the event as one text line. */
        int textBytes;
    }

    /** Deterministic generator of a realistic mix of log events (about 90% vanilla INFO). */
    static final class SyntheticLog {
        private static final String[] VANILLA = {"net.minecraft.server.level.ServerLevel",
                "net.minecraft.world.level.chunk.storage.ChunkSerializer", "net.minecraft.server.MinecraftServer",
                "com.mojang.authlib.yggdrasil.YggdrasilMinecraftSessionService", "net.minecraft.client.Minecraft",
                "net.minecraft.server.network.ServerGamePacketListenerImpl", "net.minecraft.advancements.AdvancementTree",
                "net.minecraft.world.level.Level"};
        private final boolean unique;
        private final String[] pool = new String[256];
        private final Throwable[] throwables = new Throwable[8];

        SyntheticLog(boolean unique) {
            this.unique = unique;
            for (int i = 0; i < pool.length; i++) {
                pool[i] = "event " + i + " handled for dimension minecraft:overworld at section " + (i * 7) + " ok";
            }
            for (int i = 0; i < throwables.length; i++) {
                throwables[i] = deep(i, 4);
            }
        }

        private static Throwable deep(int seed, int depth) {
            if (depth == 0) {
                return new IllegalStateException("synthetic " + seed);
            }
            return deep(seed, depth - 1);
        }

        void fill(long n, Ev e) {
            int slot = (int) (n % 1000);
            e.thrown = null;
            e.thread = "Server thread";
            if (slot < 900) {
                e.logger = VANILLA[(int) (n % VANILLA.length)];
                e.level = LogSelector.INFO;
                e.message = pool[(int) (n % pool.length)];
            } else if (slot < 950) {
                e.logger = "othermod.Core";
                e.level = LogSelector.INFO;
                e.message = pool[(int) ((n / 3) % pool.length)];
            } else if (slot < 970) {
                e.logger = "com.player2.playerengine.tasks.Task" + (n % 16);
                e.level = LogSelector.INFO;
                e.message = unique ? "Task step " + Long.toString(n, 36) + " finished" : pool[(int) (n % pool.length)];
            } else if (slot < 980) {
                e.logger = "othermod.Warn";
                e.level = LogSelector.WARN;
                e.message = "Deprecated call " + pool[(int) (n % pool.length)];
            } else if (slot < 983) {
                e.logger = "com.player2.playerengine.player2api.Client" + (n % 4);
                e.level = LogSelector.WARN;
                e.message = "Request problem " + (unique ? Long.toString(n, 36) : pool[(int) (n % pool.length)]);
                e.thrown = throwables[(int) (n % throwables.length)];
            } else if (slot < 988) {
                e.logger = "othermod.Err";
                e.level = LogSelector.ERROR;
                e.message = "Mixin apply failed " + (unique ? Long.toString(n, 36) : pool[(int) (n % pool.length)]);
            } else if (slot < 991) {
                e.logger = "net.minecraft.client.gui.components.ChatComponent";
                e.level = LogSelector.WARN;
                e.message = "[CHAT] <Someone> hello " + (n % 10);
            } else {
                e.logger = "STDOUT";
                e.level = LogSelector.INFO;
                e.message = "ALTO CLEF: status " + (unique ? Long.toString(n, 36) : pool[(int) (n % pool.length)]);
            }
            e.textBytes = 48 + e.logger.length() + e.message.length();
        }

        /** The same event in the Forge/NeoForge file layout (several lines when it has a throwable). */
        static void appendText(StringBuilder b, long n, Ev e) {
            b.append("[22Nov2026 10:").append(String.format("%02d:%02d", (n / 1000) % 60, (n / 60_000) % 60))
                    .append(".123] [").append(e.thread).append('/').append(LogSelector.levelName(e.level)).append("] [")
                    .append(e.logger).append("/]: ").append(e.message).append('\n');
            if (e.thrown != null) {
                b.append("java.lang.IllegalStateException: synthetic\n");
                for (StackTraceElement f : e.thrown.getStackTrace()) {
                    b.append("\tat ").append(f).append('\n');
                    if (b.length() > 64 * 1024) {
                        break;
                    }
                }
            }
        }
    }

    /** A cycle of text blocks (about 1 MiB each) of the synthetic log in the Forge layout. */
    static byte[][] textBlocks(boolean unique, int blocks, int blockBytes) {
        SyntheticLog log = new SyntheticLog(unique);
        Ev e = new Ev();
        byte[][] out = new byte[blocks][];
        long n = 0;
        for (int i = 0; i < blocks; i++) {
            StringBuilder b = new StringBuilder(blockBytes + 4096);
            while (b.length() < blockBytes) {
                log.fill(n, e);
                SyntheticLog.appendText(b, n, e);
                n++;
            }
            out[i] = b.toString().getBytes(StandardCharsets.UTF_8);
        }
        return out;
    }

    /** Writes about {@code targetBytes} of synthetic log text (cycling through the blocks). */
    static long writeLogText(OutputStream out, long targetBytes, byte[][] blocks) throws IOException {
        long written = 0;
        int i = 0;
        while (written < targetBytes) {
            byte[] block = blocks[i++ % blocks.length];
            out.write(block);
            written += block.length;
        }
        return written;
    }

    static void writeLogFile(Path file, long targetBytes, byte[][] blocks) throws IOException {
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20)) {
            writeLogText(out, targetBytes, blocks);
        }
    }

    static List<String> lines(byte[] text) {
        return List.of(new String(text, StandardCharsets.UTF_8).split("\n"));
    }

    static boolean anyLineContains(List<String> lines, String needle) {
        for (String l : lines) {
            if (l.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    static int count(List<String> lines, String needle) {
        int n = 0;
        for (String l : lines) {
            if (l.contains(needle)) {
                n++;
            }
        }
        return n;
    }
}
