package com.player2.playerengine.telemetry.collect;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.builder.api.AppenderComponentBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory;
import org.apache.logging.log4j.core.config.builder.impl.BuiltConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * WS3 step 1 spike and appender checks (plan section 6.2): {@code log4j-core} is usable from {@code common}; the tap
 * attaches to and detaches from the root logger configuration of a private context and leaves its appender list as it
 * found it; it attaches nothing by itself; events flow through the O(1) prefilter into the bounded queue (drop and
 * count when full); a real Log4j event stream produces kept lines; the running configuration's file appender is found.
 */
public final class TelemetryLogTapSelfTest {

    private TelemetryLogTapSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("TelemetryLogTapSelfTest: PASS");
    }

    public static void run() {
        Path dir = TelemetrySelfTestSupport.tempDir("tap");
        try {
            nothingAttachesByItself();
            attachDetach();
            streamAndQueue(dir);
            discoverFileAppender(dir);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static LoggerContext context(String name, Level rootLevel, AppenderComponentBuilder... extra) {
        ConfigurationBuilder<BuiltConfiguration> cb = ConfigurationBuilderFactory.newConfigurationBuilder();
        for (AppenderComponentBuilder a : extra) {
            cb.add(a);
        }
        cb.add(cb.newRootLogger(rootLevel));
        LoggerContext ctx = new LoggerContext(name);
        ctx.start(cb.build());
        return ctx;
    }

    private static TreeSet<String> rootAppenders(LoggerContext ctx) {
        return new TreeSet<>(ctx.getConfiguration().getRootLogger().getAppenders().keySet());
    }

    private static void nothingAttachesByItself() {
        // Using every collect class must not touch the running logging configuration.
        Object running = LogManager.getContext(false);
        TreeSet<String> before = new TreeSet<>();
        if (running instanceof LoggerContext core) {
            before = rootAppenders(core);
        }
        new LogSelector(new LogSpool(Path.of("never-created-telemetry-selftest")), TelemetryScrubber.generic(),
                new TelemetryRedactor());
        TelemetryLogTap.unattached();
        if (running instanceof LoggerContext core) {
            require(before.equals(rootAppenders(core)), "constructing collect objects changes no appender list");
        }
        require(!Files.exists(Path.of("never-created-telemetry-selftest")), "a spool creates nothing until it is written to");
    }

    private static void attachDetach() {
        LoggerContext ctx = context("telemetry-tap-attach", Level.INFO);
        try {
            TreeSet<String> before = rootAppenders(ctx);
            TelemetryLogTap tap = TelemetryLogTap.attach(ctx);
            require(tap.isAttached() && rootAppenders(ctx).contains(TelemetryLogTap.APPENDER_NAME), "attached to the root");
            require(ctx.getConfiguration().getAppenders().containsKey(TelemetryLogTap.APPENDER_NAME), "registered");
            tap.detach();
            tap.detach();
            require(!tap.isAttached() && before.equals(rootAppenders(ctx)), "detach restores the appender list: "
                    + rootAppenders(ctx));
            require(!ctx.getConfiguration().getAppenders().containsKey(TelemetryLogTap.APPENDER_NAME), "unregistered");
            ctx.getLogger("com.player2.playerengine.X").warn("after detach");
            require(tap.queued() == 0, "a detached tap receives nothing");
        } finally {
            ctx.stop();
        }
    }

    private static void streamAndQueue(Path dir) {
        // A vanilla-like root at INFO: mod DEBUG never arrives, INFO and above does.
        LoggerContext ctx = context("telemetry-tap-stream", Level.INFO);
        TelemetryLogTap tap = TelemetryLogTap.attach(ctx);
        try (LogSpool spool = new LogSpool(dir.resolve("spool"))) {
            Logger mod = ctx.getLogger("com.player2.playerengine.tasks.T");
            Logger vanilla = ctx.getLogger("net.minecraft.world.level.Level");
            Logger other = ctx.getLogger("othermod.Core");
            mod.debug("debug below the root level");
            mod.info("mod info line");
            vanilla.info("vanilla info line");
            other.warn("other warning");
            other.error("other error", new IllegalStateException("exception message must not be kept"));
            mod.error("mod error", new IllegalStateException("another message"));
            ctx.getLogger("STDOUT").info("ALTO CLEF: stream line");
            ctx.getLogger("STDOUT").info("plain stdout line");
            ctx.getLogger("net.minecraft.server.MinecraftServer").info("<Someone> chat shape");
            require(tap.offered() == 5, "only mod lines, WARN+ lines and the mod stream line are offered: " + tap.offered());
            LogSelector selector = new LogSelector(spool, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
            tap.drainTo(selector, 10_000);
            LogExtract ex = LogExtractBuilder.build(spool, selector, TelemetrySelfTestSupport.NEVER, System::nanoTime, null);
            List<String> lines = TelemetrySelfTestSupport.lines(ex.text());
            require(TelemetrySelfTestSupport.anyLineContains(lines, "mod info line")
                            && TelemetrySelfTestSupport.anyLineContains(lines, "other error")
                            && TelemetrySelfTestSupport.anyLineContains(lines, "ALTO CLEF: stream line")
                            && TelemetrySelfTestSupport.anyLineContains(lines, "Exception: java.lang.IllegalStateException"),
                    "kept lines: " + lines);
            require(!TelemetrySelfTestSupport.anyLineContains(lines, "vanilla info")
                            && !TelemetrySelfTestSupport.anyLineContains(lines, "plain stdout")
                            && !TelemetrySelfTestSupport.anyLineContains(lines, "exception message must not")
                            && !TelemetrySelfTestSupport.anyLineContains(lines, "another message")
                            && !TelemetrySelfTestSupport.anyLineContains(lines, "debug below"),
                    "dropped lines and exception messages are absent: " + lines);

            // Bounded queue: past 1,024 undrained events the tap drops and counts; the selector gets one marker.
            for (int i = 0; i < 3_000; i++) {
                mod.warn("flood " + i);
            }
            require(tap.queued() == LogSelector.QUEUE_CAPACITY && tap.dropped() == 3_000 - LogSelector.QUEUE_CAPACITY,
                    "bounded queue: queued=" + tap.queued() + " dropped=" + tap.dropped());
            List<String> sunk = new ArrayList<>();
            LogSelector markerSelector = new LogSelector((k, s, t, p) -> sunk.add(t), TelemetryScrubber.generic(),
                    new TelemetryRedactor());
            int drained = tap.drainTo(markerSelector, 1_000_000);
            require(drained == LogSelector.QUEUE_CAPACITY && TelemetrySelfTestSupport.anyLineContains(sunk, "kind=queue_full"),
                    "drain empties the queue and reports the drops");
        } finally {
            tap.detach();
            ctx.stop();
        }
    }

    private static void discoverFileAppender(Path dir) {
        Path file = dir.resolve("game-log-name.txt");
        ConfigurationBuilder<BuiltConfiguration> probe = ConfigurationBuilderFactory.newConfigurationBuilder();
        AppenderComponentBuilder fileAppender = probe.newAppender("File", "File").addAttribute("fileName", file.toString());
        fileAppender.add(probe.newLayout("PatternLayout").addAttribute("pattern", "%m%n"));
        AppenderComponentBuilder debugAppender = probe.newAppender("DebugFile", "File")
                .addAttribute("fileName", dir.resolve("debug-name.txt").toString());
        debugAppender.add(probe.newLayout("PatternLayout").addAttribute("pattern", "%m%n"));
        LoggerContext ctx = context("telemetry-tap-discover", Level.ALL, debugAppender, fileAppender);
        try {
            Path found = TelemetryLogTap.discoverLogFile(ctx);
            require(found != null && found.getFileName().toString().equals("game-log-name.txt"),
                    "the appender named File is the game log: " + found);
            Appender any = ctx.getConfiguration().getAppender("File");
            require(any != null, "configured");
        } finally {
            ctx.stop();
        }
        LoggerContext none = context("telemetry-tap-none", Level.ALL);
        try {
            require(TelemetryLogTap.discoverLogFile(none) == null, "no file appender: the default location is used");
        } finally {
            none.stop();
        }
    }
}
