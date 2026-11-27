package com.player2.playerengine.telemetry.collect;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.appender.FileAppender;
import org.apache.logging.log4j.core.appender.RandomAccessFileAppender;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.apache.logging.log4j.core.appender.RollingRandomAccessFileAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Plan section 6.2: the in-process Log4j2 appender that sees every log event as a structured object at the moment it
 * is logged. It runs on the logging thread, so the work per event is O(1) and never blocks: events below WARN from
 * loggers other than the mods' (and the vanilla chat shapes) are dropped at once (appender rules 1 and 2); the rest is
 * put into a bounded queue of {@value LogSelector#QUEUE_CAPACITY} events (drop and count when full). The telemetry
 * thread drains the queue into a {@link LogSelector} every 2 s.
 *
 * <p>The tap attaches nothing by itself: the runtime calls {@link #attach} only while Diagnostics is on and
 * {@link #detach} when it goes Off. It never logs, so it cannot re-enter Log4j.
 *
 * <p>WS3 spike result (plan section 24): {@code log4j-core} is on the compile classpath of {@code common}; the same
 * source compiles against log4j-core 2.19.0 (Minecraft 1.20.1) and 2.22.1 (Minecraft 1.21.1) without change.
 */
public final class TelemetryLogTap extends AbstractAppender {

    public static final String APPENDER_NAME = "PlayerEngineTelemetryTap";

    private static final int MAX_CAUSES = 5;
    private static final int MAX_FRAMES = 32;

    private final ArrayBlockingQueue<LogSelector.Event> queue = new ArrayBlockingQueue<>(LogSelector.QUEUE_CAPACITY);
    private final AtomicLong offered = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong chatDropped = new AtomicLong();
    private final AtomicLong discarded = new AtomicLong();
    private long droppedReported;
    private long discardedReported;
    private long chatReported;
    private volatile LoggerContext context;
    private volatile boolean attached;

    private TelemetryLogTap() {
        super(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY);
    }

    /**
     * Adds the tap to the root logger configuration of {@code context} (the running context when {@code null}).
     *
     * @throws IllegalStateException when the running logging backend is not Log4j core
     */
    public static TelemetryLogTap attach(LoggerContext context) {
        LoggerContext ctx = context != null ? context : currentContext();
        TelemetryLogTap tap = new TelemetryLogTap();
        Configuration config = ctx.getConfiguration();
        tap.start();
        config.addAppender(tap);
        config.getRootLogger().addAppender(tap, null, null);
        tap.context = ctx;
        tap.attached = true;
        return tap;
    }

    /** A tap that is not attached to any logger configuration (self-tests feed it directly). */
    static TelemetryLogTap unattached() {
        return new TelemetryLogTap();
    }

    private static LoggerContext currentContext() {
        Object ctx = LogManager.getContext(false);
        if (ctx instanceof LoggerContext core) {
            return core;
        }
        throw new IllegalStateException("The running logging backend is not Log4j core");
    }

    /** Removes the tap from the root logger configuration. Idempotent; events already queued can still be drained. */
    public synchronized void detach() {
        if (!attached) {
            return;
        }
        attached = false;
        LoggerContext ctx = context;
        if (ctx != null) {
            Configuration config = ctx.getConfiguration();
            LoggerConfig root = config.getRootLogger();
            root.removeAppender(APPENDER_NAME);
            config.getAppenders().remove(APPENDER_NAME);
        }
        stop();
    }

    public boolean isAttached() {
        return attached;
    }

    public long offered() {
        return offered.get();
    }

    /** Events dropped because the queue was full. */
    public long dropped() {
        return dropped.get();
    }

    /** Events dropped by appender rule 2 (vanilla chat shapes). */
    public long chatDropped() {
        return chatDropped.get();
    }

    /** Events dropped by appender rule 1 (non-mod events below WARN). */
    public long discarded() {
        return discarded.get();
    }

    public int queued() {
        return queue.size();
    }

    @Override
    public void append(LogEvent event) {
        try {
            String logger = event.getLoggerName();
            int level = event.getLevel().intLevel();
            String message = null;
            if (LogSelector.needsMessageForPrefilter(logger, level)) {
                message = event.getMessage() == null ? "" : event.getMessage().getFormattedMessage();
            }
            offerFields(logger, level, event.getThreadName(), event.getTimeMillis(), message, event.getThrown());
        } catch (RuntimeException ignored) {
            // An appender must never throw into the logging thread.
        }
    }

    /**
     * The O(1) work per event, on the logging thread: appender rules 1 and 2, then a bounded queue. {@code message}
     * may be null only when {@link LogSelector#needsMessageForPrefilter} said it is not needed. Package-visible so the
     * self-tests can stream millions of events without building a Log4j event object for each.
     */
    void offerFields(String logger, int level, String thread, long millis, String message, Throwable thrown) {
        int decision = LogSelector.prefilter(logger, level, message);
        if (decision == LogSelector.PREFILTER_CHAT) {
            chatDropped.incrementAndGet();
            return;
        }
        if (decision != LogSelector.PREFILTER_KEEP) {
            discarded.incrementAndGet();
            return;
        }
        offered.incrementAndGet();
        List<String> reduced = thrown == null ? List.of() : reduce(thrown);
        // numbered when it is logged: the name sources recorded before it are the ones that can cover it (ZAR-673 T2)
        LogSelector.Event e = new LogSelector.Event(millis, null, thread, level, logger,
                LogSelector.truncateMessage(message), reduced, NameLedger.jvm().lineSeq());
        if (!queue.offer(e)) {
            dropped.incrementAndGet();
        }
    }

    /**
     * Moves up to {@code max} queued events into the selector (telemetry thread). Queue drops since the last call
     * are reported to the selector once.
     *
     * @return the number of events drained
     */
    public int drainTo(LogSelector selector, int max) {
        return drainTo(selector, max, null);
    }

    /**
     * As above in the order the name boundary needs (ZAR-673 T2): up to {@code max} events are first taken from the
     * queue, then {@code afterTake} runs (the capture reads the names recorded so far, which then hold every name
     * recorded before any taken event was logged), then the events go to the selector. Nothing waits for a time.
     */
    public int drainTo(LogSelector selector, int max, Runnable afterTake) {
        List<LogSelector.Event> batch = new ArrayList<>(Math.min(Math.max(0, max), LogSelector.QUEUE_CAPACITY));
        int n = queue.drainTo(batch, Math.max(0, max));
        if (afterTake != null) {
            afterTake.run();
        }
        for (LogSelector.Event e : batch) {
            selector.accept(e);
        }
        long dis = discarded.get();
        long chat = chatDropped.get();
        if (dis > discardedReported || chat > chatReported) {
            selector.noteTapDiscards(dis - discardedReported, chat - chatReported);
            discardedReported = dis;
            chatReported = chat;
        }
        long d = dropped.get();
        if (d > droppedReported) {
            selector.noteQueueDrop(d - droppedReported);
            droppedReported = d;
        }
        return n;
    }

    /** At most 5 causes of at most 32 frames, as class names and {@code class.method(file:line)} strings. */
    static List<String> reduce(Throwable thrown) {
        List<String> out = new ArrayList<>();
        Throwable t = thrown;
        int causes = 0;
        while (t != null && causes < MAX_CAUSES) {
            out.add((causes == 0 ? "Exception: " : "Caused by: ") + t.getClass().getName());
            StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < frames.length && i < MAX_FRAMES; i++) {
                StackTraceElement f = frames[i];
                String file = f.getFileName() == null ? "Unknown Source" : f.getFileName();
                out.add("    at " + f.getClassName() + "." + f.getMethodName() + "(" + file
                        + (f.getLineNumber() >= 0 ? ":" + f.getLineNumber() : "") + ")");
            }
            causes++;
            Throwable cause = t.getCause();
            t = cause == t ? null : cause;
        }
        return out;
    }

    /**
     * The file the running Log4j configuration writes the game log to (the appender named {@code File}, else the
     * first file appender that is not the debug one), or {@code null} when there is none.
     */
    public static Path discoverLogFile(LoggerContext context) {
        LoggerContext ctx = context != null ? context : currentContext();
        Path fallback = null;
        for (Appender a : ctx.getConfiguration().getAppenders().values()) {
            String file = fileName(a);
            if (file == null) {
                continue;
            }
            if ("File".equals(a.getName())) {
                return Paths.get(file);
            }
            if (fallback == null && !a.getName().toLowerCase(java.util.Locale.ROOT).contains("debug")) {
                fallback = Paths.get(file);
            }
        }
        return fallback;
    }

    private static String fileName(Appender a) {
        if (a instanceof RollingRandomAccessFileAppender r) {
            return r.getFileName();
        }
        if (a instanceof RollingFileAppender r) {
            return r.getFileName();
        }
        if (a instanceof RandomAccessFileAppender r) {
            return r.getFileName();
        }
        if (a instanceof FileAppender r) {
            return r.getFileName();
        }
        return null;
    }
}
