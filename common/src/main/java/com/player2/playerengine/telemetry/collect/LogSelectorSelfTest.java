package com.player2.playerengine.telemetry.collect;

import java.util.ArrayList;
import java.util.List;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * Plan section 6.2 selection rules K1 to K4 on the consumer side: which events are kept, the context rule, repeat
 * collapse, the line caps, the throwable reduction and the O(1) appender prefilter.
 */
public final class LogSelectorSelfTest {

    private static final class ListSink implements LineSink {
        final List<String> lines = new ArrayList<>();
        final List<Character> kinds = new ArrayList<>();

        @Override
        public void write(char kind, long seq, String text, long sourcePos) {
            kinds.add(kind);
            lines.add(text);
        }

        int count(char kind) {
            int n = 0;
            for (char k : kinds) {
                if (k == kind) {
                    n++;
                }
            }
            return n;
        }

        boolean has(String needle) {
            return TelemetrySelfTestSupport.anyLineContains(lines, needle);
        }
    }

    private LogSelectorSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("LogSelectorSelfTest: PASS");
    }

    public static void run() {
        prefilter();
        kindsAndDiscards();
        context();
        repeatCollapse();
        caps();
        throwables();
        textMode();
        textThrowablesAreCodeOnly();
        truncation();
    }

    private static LogSelector.Event ev(String logger, int level, String message, String... throwable) {
        return new LogSelector.Event(1_000, null, "Server thread", level, logger, message, List.of(throwable));
    }

    private static LogSelector selector(ListSink sink) {
        return new LogSelector(sink, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
    }

    private static void prefilter() {
        require(LogSelector.prefilter("net.minecraft.Foo", LogSelector.INFO, "x") == LogSelector.PREFILTER_DISCARD,
                "non-mod INFO is discarded");
        require(LogSelector.prefilter("net.minecraft.Foo", LogSelector.DEBUG, "x") == LogSelector.PREFILTER_DISCARD,
                "non-mod DEBUG is discarded");
        require(LogSelector.prefilter("net.minecraft.Foo", LogSelector.WARN, "x") == LogSelector.PREFILTER_KEEP,
                "WARN is a candidate");
        require(LogSelector.prefilter("PlayerEngine", LogSelector.INFO, "x") == LogSelector.PREFILTER_KEEP, "mod logger");
        require(LogSelector.prefilter("baritone.Thing", LogSelector.INFO, "x") == LogSelector.PREFILTER_KEEP, "baritone");
        require(LogSelector.prefilter("STDOUT", LogSelector.INFO, "ALTO CLEF: x") == LogSelector.PREFILTER_KEEP,
                "STDOUT with the mod prefix");
        require(LogSelector.prefilter("STDOUT", LogSelector.INFO, "other") == LogSelector.PREFILTER_DISCARD,
                "STDOUT without it");
        require(LogSelector.prefilter("net.minecraft.client.gui.components.ChatComponent", LogSelector.WARN,
                "[CHAT] hi") == LogSelector.PREFILTER_CHAT, "chat at WARN is dropped");
        require(!LogSelector.needsMessageForPrefilter("net.minecraft.Foo", LogSelector.INFO),
                "the message is not even formatted for non-mod INFO");
    }

    private static void kindsAndDiscards() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        s.accept(ev("net.minecraft.Foo", LogSelector.INFO, "vanilla info"));
        s.accept(ev("com.player2.playerengine.X", LogSelector.INFO, "k1 line"));
        s.accept(ev("othermod.Y", LogSelector.WARN, "plain warning"));
        s.accept(ev("othermod.Y", LogSelector.WARN, "mentions playerengine in text"));
        s.accept(ev("othermod.Y", LogSelector.WARN, "frame", "Exception: java.lang.Error",
                "    at com.player2.playerengine.Foo.bar(Foo.java:1)"));
        s.accept(ev("othermod.Z", LogSelector.ERROR, "unrelated error"));
        s.accept(ev("net.minecraft.client.gui.components.ChatComponent", LogSelector.WARN, "[CHAT] <a> b"));
        require(!sink.has("vanilla info"), "non-mod INFO never kept");
        require(sink.has("k1 line"), "mod INFO is K1");
        for (int i = 0; i < sink.lines.size(); i++) {
            require(!sink.lines.get(i).contains("plain warning") || sink.kinds.get(i) == '3',
                    "a plain foreign warning is only ever context, never kept by itself");
        }
        require(sink.has("mentions playerengine"), "a warning naming a mod id is K2");
        require(sink.has("] [othermod.Y]: frame"), "a warning with a mod frame is K2");
        require(sink.has("unrelated error"), "a foreign ERROR is K4");
        require(!sink.has("[CHAT]"), "chat is dropped even at WARN");
        require(sink.count('1') == 1 && sink.count('2') >= 2 && sink.count('4') == 1, "kinds: " + sink.kinds);
        require(s.stats().chatDropped == 1 && s.stats().discardedNonMod == 1, "counts: " + s.stats().toMap());
    }

    private static void context() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        for (int i = 0; i < 30; i++) {
            s.accept(ev("othermod.W", LogSelector.WARN, "before " + i + " word"));
            s.accept(ev("net.minecraft.Info", LogSelector.INFO, "never context " + i));
        }
        s.accept(ev("com.player2.playerengine.Z", LogSelector.WARN, "the key event"));
        for (int i = 0; i < 8; i++) {
            s.accept(ev("othermod.W", LogSelector.WARN, "after " + i + " word"));
            s.accept(ev("net.minecraft.Info", LogSelector.INFO, "never after " + i));
        }
        require(sink.has("the key event"), "K2 kept");
        require(sink.count('3') == LogSelector.CONTEXT_BEFORE + LogSelector.CONTEXT_AFTER,
                "20 events before and 5 after: " + sink.count('3'));
        require(sink.has("before 29 word") && sink.has("before 10 word") && !sink.has("before 9 word"),
                "the 20 newest preceding events");
        require(sink.has("after 4 word") && !sink.has("after 5 word"), "the 5 following events");
        require(!sink.has("never"), "a non-mod INFO line is never context");
    }

    private static void repeatCollapse() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        for (int i = 0; i < 50; i++) {
            s.accept(ev("com.player2.playerengine.R", LogSelector.INFO, "polled " + i + " items"));
        }
        require(sink.count('1') == LogSelector.REPEAT_AFTER, "20 kept: " + sink.count('1'));
        List<String> summary = s.repeatSummaryLines();
        require(summary.size() == 1 && summary.get(0).startsWith("[telemetry] repeated 50× : "),
                "one summary line with the total: " + summary);
        require(s.stats().repeatCollapsed == 30, "counted: " + s.stats().repeatCollapsed);
    }

    private static void caps() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        for (int i = 0; i < LogSelector.K1_LINE_CAP + 500; i++) {
            s.accept(ev("com.player2.playerengine.C", LogSelector.INFO, "unique " + letters(i) + "x"));
        }
        require(s.stats().keptK1Lines == LogSelector.K1_LINE_CAP, "K1 capped at 20,000: " + s.stats().keptK1Lines);
        require(s.stats().k1CapDropped > 0 && sink.has(CutMarker.PREFIX + "kind=line_cap"), "a line_cap marker");
        for (int i = 0; i < LogSelector.K4_LINE_CAP + 50; i++) {
            s.accept(ev("othermod.E", LogSelector.ERROR, "bad " + Long.toString(i, 36) + "y"));
        }
        require(s.stats().keptK4Lines == LogSelector.K4_LINE_CAP, "K4 capped at 200: " + s.stats().keptK4Lines);
        s.noteQueueDrop(7);
        require(sink.has("kind=queue_full dropped_lines=7"), "queue drops are marked");
    }

    /** Letters only, so the message template (digits collapsed) is different for every i. */
    private static String letters(int i) {
        StringBuilder b = new StringBuilder();
        int v = i;
        do {
            b.append((char) ('a' + v % 26));
            v /= 26;
        } while (v > 0);
        return b.toString();
    }

    private static void throwables() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        s.accept(ev("com.player2.playerengine.T", LogSelector.ERROR, "boom", "Exception: java.lang.IllegalStateException",
                "    at com.player2.playerengine.A.b(A.java:1)", "Caused by: java.lang.NullPointerException"));
        require(sink.has("Exception: java.lang.IllegalStateException") && sink.has("Caused by: java.lang.NullPointerException")
                && sink.has("at com.player2.playerengine.A.b(A.java:1)"), "reduced throwable lines are kept");
        // The tap reduces a real throwable to at most 5 causes of 32 frames, and never keeps an exception message.
        Throwable t = new IllegalStateException("secret message TESTPILOT");
        for (int i = 0; i < 8; i++) {
            t = new RuntimeException("cause " + i, t);
        }
        List<String> reduced = TelemetryLogTap.reduce(t);
        int causes = 0;
        for (String l : reduced) {
            if (l.startsWith("Exception: ") || l.startsWith("Caused by: ")) {
                causes++;
            }
            require(!l.contains("TESTPILOT") && !l.contains("cause "), "no exception message: " + l);
        }
        require(causes == 5, "5 causes at most: " + causes);
        require(reduced.size() <= 5 * (1 + 32), "frames bounded: " + reduced.size());
    }

    private static void textMode() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        // With a logger column: same rules. Without: only the stream prefixes, mod ids and mod frames.
        s.acceptText(new LogSelector.Event(-1, "10:00:00", "main", LogSelector.INFO, null, "plain info", List.of()), true);
        s.acceptText(new LogSelector.Event(-1, "10:00:00", "main", LogSelector.INFO, null, "ALTO CLEF: ok", List.of()), true);
        s.acceptText(new LogSelector.Event(-1, "10:00:00", "main", LogSelector.WARN, null, "playerengine warn", List.of()), true);
        s.acceptText(new LogSelector.Event(-1, "10:00:00", "main", LogSelector.WARN, null, "foreign warn", List.of()), true);
        s.acceptText(new LogSelector.Event(-1, "10:00:00", "main", LogSelector.ERROR, null, "foreign error", List.of()), true);
        require(!sink.has("plain info") && sink.has("ALTO CLEF: ok") && sink.has("playerengine warn")
                && !sink.has("foreign warn") && sink.has("foreign error"), "logger-less text rules: " + sink.lines);
        require(sink.count('3') == 0, "text mode has no cross-mod context");
        require(sink.lines.get(0).startsWith("[10:00:00] [main/INFO]: ALTO CLEF"), "layout of a kept line: " + sink.lines.get(0));
    }

    /**
     * ZAR-673 T2: a throwable line read from a log file is kept only when it is code (an exception class, or a frame with
     * its source location, also behind a loader or module prefix); text that only starts like one ("at ...",
     * "Caused by: ...") may name a player and is used nowhere: not in the line, not in the withheld form, not as the
     * exception type of the fingerprint data.
     */
    private static void textThrowablesAreCodeOnly() {
        require("    at knot//net.minecraft.class_310.method_1514(class_310.java:870)".equals(
                        NameGuard.codeLine("\tat knot//net.minecraft.class_310.method_1514(class_310.java:870)")),
                "a Fabric frame with its loader prefix is code");
        require(("    at TRANSFORMER/minecraft@1.21.1/net.minecraft.server.MinecraftServer.tickServer"
                        + "(MinecraftServer.java:900)").equals(NameGuard.codeLine("\tat TRANSFORMER/minecraft@1.21.1/"
                        + "net.minecraft.server.MinecraftServer.tickServer(MinecraftServer.java:900) "
                        + "~[server-1.21.1.jar%23154!/:?] {re:mixin}")),
                "a NeoForge frame keeps its method and location, its jar suffix goes");
        require("    at java.base/java.lang.Thread.run(Thread.java:1583)".equals(
                NameGuard.codeLine("\tat java.base/java.lang.Thread.run(Thread.java:1583)")), "a JDK module frame is code");
        require("Caused by: java.lang.NullPointerException".equals(
                NameGuard.codeLine("Caused by: java.lang.NullPointerException")), "a qualified cause class is code");
        require(NameGuard.codeLine("    at home of FrameGuest44") == null
                        && NameGuard.codeLine("    at FrameGuest44's door") == null
                        && NameGuard.codeLine("Caused by: FrameGuest44") == null,
                "text that only looks like a frame or a cause is not code");
        for (boolean withheld : new boolean[] {false, true}) {
            ListSink sink = new ListSink();
            LogSelector s = selector(sink);
            s.setNamesUncertain(withheld);
            s.acceptText(new LogSelector.Event(-1, "10:00:00", "Server thread", LogSelector.ERROR,
                    "com.player2.playerengine.T", "trade failed", List.of("Exception: java.lang.IllegalStateException",
                    "    at FrameGuest44's door", "Caused by: FrameGuest44",
                    "    at com.player2.playerengine.A.b(A.java:1)")), false);
            String all = String.join("\n", sink.lines);
            require(!all.toLowerCase(java.util.Locale.ROOT).contains("frameguest44")
                            && all.contains("Exception: java.lang.IllegalStateException")
                            && all.contains("at com.player2.playerengine.A.b(A.java:1)"),
                    "text-mode throwable lines keep only code (withheld=" + withheld + "): " + all);
            ErrorFingerprints.Entry best = s.fingerprints().bestHandled();
            require(best != null && best.chain != null && best.chain.stream()
                            .noneMatch(x -> x.type().toLowerCase(java.util.Locale.ROOT).contains("frameguest44")),
                    "no exception type of the fingerprint data comes from text (withheld=" + withheld + ")");
        }
    }

    private static void truncation() {
        ListSink sink = new ListSink();
        LogSelector s = selector(sink);
        String big = "x".repeat(5_000);
        s.accept(ev("com.player2.playerengine.Big", LogSelector.INFO, big));
        String line = sink.lines.get(0);
        require(line.length() < 1_200 && line.contains("chars]"), "long messages are cut with a count: " + line.length());
        String pre = LogSelector.truncateMessage(big);
        require(pre.length() <= LogSelector.MAX_MESSAGE_CHARS && LogSelector.truncateMessage(pre).equals(pre),
                "truncation is idempotent");
    }
}
