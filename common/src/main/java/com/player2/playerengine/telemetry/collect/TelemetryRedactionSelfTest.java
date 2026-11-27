package com.player2.playerengine.telemetry.collect;

import com.player2.playerengine.telemetry.TelemetryRunTag;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilder;
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory;
import org.apache.logging.log4j.core.config.builder.impl.BuiltConfiguration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.ACCOUNT_NAME;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.NEVER;
import static com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.require;

/**
 * Plan check P11: no private value and no typed, spoken or model text survives in any output. The redaction fixture
 * ({@code telemetry-fixtures/redaction-lines.txt}) holds the exact lines of every R1 to R8 source site with a marker
 * text for each placeholder, both vanilla chat shapes, and every scrubber pattern. It is fed through the appender path
 * (a real Log4j event stream into {@link TelemetryLogTap}) and the pre-attach text path (Forge layout and the
 * logger-less vanilla layout, each after this run's tag line); every marker and private value must be gone from every
 * extract while the non-text fields of each mod line survive.
 */
public final class TelemetryRedactionSelfTest {

    /** This run's tag: the pre-attach read starts at its line (ZAR-676 R4-T1). */
    private static final String RUN_TAG = TelemetryRunTag.newTag();

    private static final String[] PRIVATE_VALUES = {ACCOUNT_NAME, "ospilot", "RealHome", "realhome",
            "11111111-2222-3333-4444-555555555555", "11111111222233334444555555555555",
            "aaaaaaaabbbbccccddddeeeeeeeeeeee", "0a1b2c3d-4e5f-6789-abcd-ef0123456789",
            "22222222-3333-4444-5555-666666666666", "eyJhbGci", "phx_", "phc_", "192.168.1.77", "10.0.0.5",
            "2001:db8", "mc.example.net", "play.example.com", "someone@example.org", "Bob_Seen", "Bearer MARKER",
            "019e1d58-aaaa-bbbb-cccc-111122223333"};

    private record Rec(String level, String logger, String message, List<String> expects) {
    }

    private TelemetryRedactionSelfTest() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("TelemetryRedactionSelfTest: PASS");
    }

    public static void run() {
        scrubberRules();
        redactorRules();
        List<Rec> recs = readFixture();
        List<String> markers = markers(recs);
        require(markers.size() >= 25, "fixture should carry many markers, found " + markers.size());
        appenderPath(recs, markers);
        textPaths(recs, markers);
    }

    // ------------------------------------------------------------------ rule-level checks

    private static void scrubberRules() {
        TelemetryScrubber s = TelemetrySelfTestSupport.scrubber();
        eq("Bearer <secret>".replace("Bearer ", ""), s.scrub("Bearer abc123"), "bearer");
        eq("a <secret> b", s.scrub("a --accessToken tok_123 b"), "access token argument");
        require(s.scrub("token=abc").equals("token=<secret>"), "key=value keeps the key: " + s.scrub("token=abc"));
        require(s.scrub("\"password\":\"hunter2\"").equals("\"password\":<secret>")
                        || s.scrub("\"password\":\"hunter2\"").contains("<secret>"),
                "json value: " + s.scrub("\"password\":\"hunter2\""));
        eq("tokens: 5", s.scrub("tokens: 5"), "'tokens:' is not a key");
        eq("id <uuid> x", s.scrub("id 0a1b2c3d-4e5f-6789-abcd-ef0123456789 x"), "foreign uuid");
        eq("me <player-uuid>", s.scrub("me 11111111222233334444555555555555"), "account uuid, plain form");
        eq("at 12:34:56 now", s.scrub("at 12:34:56 now"), "a clock time is not an address");
        eq("Class::method", s.scrub("Class::method"), "a method reference is not an address");
        eq("v 1.21.1 ok", s.scrub("v 1.21.1 ok"), "a three-part version is not an address");
        eq("x <address> y", s.scrub("x 8.8.8.8 y"), "ipv4");
        eq("x <address> y", s.scrub("x 8.8.8.8:25565 y"), "ipv4 with port");
        eq("x <address> y", s.scrub("x fe80::1 y"), "ipv6");
        eq("(Foo.java:12)", s.scrub("(Foo.java:12)"), "a frame location is not host:port");
        eq("mod 2.0.0.5 ok", s.scrubModListEntry("mod 2.0.0.5 ok"), "mod list versions keep four parts");
        eq("<home>\\x", s.scrub("C:\\Users\\Someone\\x"), "windows home");
        eq("see https://example.org/\u2026 ok", s.scrub("see https://user:pw@example.org:8443/a/b?c=d ok"),
                "url keeps scheme and host");
        require(s.counts().get("secret") > 0 && s.counts().get("uuid") > 0 && s.counts().get("address") > 0,
                "counts are recorded: " + s.counts());
    }

    private static void redactorRules() {
        TelemetryRedactor r = new TelemetryRedactor();
        String mod = "com.player2.playerengine.player2api.utils.STTUtils";
        // R1 on a truncated line (no closing quote): redacted to the end of the line.
        String cut = r.redact(mod, "STT: x (len=3, preview=\"hello wor", true);
        require(cut.equals("STT: x (len=3, preview=<redacted len=9>"), "truncated preview: " + cut);
        // R1 with a quote inside the preview text.
        String inner = r.redact(mod, "STT: x (preview=\"he said \"yes\" ok\")", true);
        require(!inner.contains("yes") && inner.startsWith("STT: x (preview=<redacted len="), "inner quotes: " + inner);
        // R3 unmatched opening quote runs to the end.
        String open = r.redact(mod, "odd \"leak after quote", true);
        require(!open.contains("leak"), "unmatched quote: " + open);
        // R3 and R1 apply only on the right lines; other mods keep their quotes.
        String other = r.redact("othermod.Core", "Loading \"textures\" now", false);
        require(other.equals("Loading \"textures\" now"), "other mods' quotes stay: " + other);
        // R7 any logger, R5 formatting codes.
        require(r.redact("STDOUT", "ASDF ARGS: 1, 2, 3, q, d", false).equals("ASDF ARGS: <redacted>"), "R7 args");
        require(r.redact("STDOUT", "ALTO CLEF: \u00a7r<Lina>\u00a7r hi", true).equals("ALTO CLEF: <companion-message len=2>"),
                "R5 formatting");
        // R8 shapes, with and without the logger.
        require(TelemetryRedactor.isChatLine("net.minecraft.client.gui.components.ChatComponent", "[CHAT] hi"), "R8 client");
        require(TelemetryRedactor.isChatLine("net.minecraft.server.MinecraftServer", "<Bob> hi"), "R8 server");
        require(TelemetryRedactor.isChatLine(null, "<Bob> hi"), "R8 without logger");
        require(!TelemetryRedactor.isChatLine("net.minecraft.server.MinecraftServer", "Starting server"), "R8 negative");
        require(r.counts().get("r1_preview") >= 2 && r.counts().get("r3_quoted_span") >= 1, "counts: " + r.counts());
    }

    private static void eq(String expected, String actual, String what) {
        require(expected.equals(actual), what + ": expected <" + expected + "> but was <" + actual + ">");
    }

    // ------------------------------------------------------------------ fixture

    private static List<Rec> readFixture() {
        List<Rec> out = new ArrayList<>();
        for (String line : TelemetrySelfTestSupport.fixtureLines("redaction-lines.txt")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("@@@", -1);
            require(parts.length == 4, "fixture record needs 4 fields: " + line);
            List<String> expects = new ArrayList<>();
            for (String e : parts[3].split("\\|\\|")) {
                if (!e.isEmpty()) {
                    expects.add(e);
                }
            }
            out.add(new Rec(parts[0], parts[1], parts[2], expects));
        }
        return out;
    }

    private static List<String> markers(List<Rec> recs) {
        Pattern p = Pattern.compile("MARKER_[A-Z0-9_]+");
        List<String> out = new ArrayList<>();
        for (Rec r : recs) {
            Matcher m = p.matcher(r.message);
            while (m.find()) {
                out.add(m.group());
            }
        }
        for (String v : PRIVATE_VALUES) {
            out.add(v);
        }
        return out;
    }

    // ------------------------------------------------------------------ the paths

    private static LoggerContext privateContext(String name) {
        ConfigurationBuilder<BuiltConfiguration> cb = ConfigurationBuilderFactory.newConfigurationBuilder();
        cb.add(cb.newRootLogger(Level.ALL));
        LoggerContext ctx = new LoggerContext(name);
        ctx.start(cb.build());
        return ctx;
    }

    private static void appenderPath(List<Rec> recs, List<String> markers) {
        LoggerContext ctx = privateContext("telemetry-redaction-selftest");
        Path dir = TelemetrySelfTestSupport.tempDir("redaction-appender");
        TelemetryLogTap tap = null;
        try (LogSpool spool = new LogSpool(dir.resolve("spool"))) {
            tap = TelemetryLogTap.attach(ctx);
            for (Rec r : recs) {
                ctx.getLogger(r.logger).log(Level.toLevel(r.level), r.message);
            }
            LogSelector selector = new LogSelector(spool, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
            tap.drainTo(selector, 100_000);
            require(tap.chatDropped() >= 2, "the tap drops vanilla chat shapes at WARN and above: " + tap.chatDropped());
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            check("appender path", ex.text(), recs, markers, true);
            require(selector.stats().keptK1Lines > 0 && selector.stats().k2Events > 0, "K1 and K2 lines were kept");
            Object scrubs = ex.summary().get("scrubs");
            require(scrubs.toString().contains("secret"), "the summary reports the scrub counts: " + scrubs);
        } finally {
            if (tap != null) {
                tap.detach();
            }
            ctx.stop();
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static void textPaths(List<Rec> recs, List<String> markers) {
        Path dir = TelemetrySelfTestSupport.tempDir("redaction-text");
        try {
            // Forge/NeoForge layout: logger column present.
            // This run's part of the log begins at its tag line (ZAR-676 R4-T1).
            Path forge = dir.resolve("forge-layout.txt");
            Files.writeString(forge, "[22Nov2026 10:00:00.000] [Render thread/INFO] [PlayerEngine/]: "
                    + TelemetryRunTag.line(RUN_TAG) + "\n" + layout(recs, true), StandardCharsets.UTF_8);
            byte[] pre = preAttachExtract(forge, dir.resolve("spool-pre"));
            check("pre-attach text path", pre, recs, markers, true);

            // Vanilla launcher layout: no logger column. Nothing but the mods' stream prefixes can be attributed.
            Path vanilla = dir.resolve("vanilla-layout.txt");
            Files.writeString(vanilla, "[10:00:00] [Render thread/INFO]: " + TelemetryRunTag.line(RUN_TAG) + "\n"
                    + layout(recs, false), StandardCharsets.UTF_8);
            byte[] van = preAttachExtract(vanilla, dir.resolve("spool-vanilla"));
            check("pre-attach text path (no logger column)", van, recs, markers, false);
            String vanText = new String(van, StandardCharsets.UTF_8);
            require(vanText.contains("ALTO CLEF: <companion-message len=")
                            && vanText.contains("[TokenStorage]: Storing token for player <player>"),
                    "logger-less layout still keeps the stream-prefixed mod lines, redacted: " + vanText);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            TelemetrySelfTestSupport.deleteTree(dir);
        }
    }

    private static byte[] preAttachExtract(Path file, Path spoolDir) throws IOException {
        try (LogSpool spool = new LogSpool(spoolDir)) {
            LogSelector selector = new LogSelector(spool, TelemetrySelfTestSupport.scrubber(), new TelemetryRedactor());
            GameLogLocator.ReadReport report = GameLogLocator.preAttachRead(file, Files.size(file), RUN_TAG, selector,
                    NEVER, System::nanoTime);
            require(report.stop() == GameLogLocator.Stop.NONE && report.part() == GameLogLocator.RunPart.OWN,
                    "the fixture is far under every budget, read from this run's tag line: " + report);
            LogExtract ex = LogExtractBuilder.build(spool, selector, NEVER, System::nanoTime, null);
            require(selector.stats().chatDropped > 0 || file.getFileName().toString().startsWith("vanilla"),
                    "chat lines were dropped and counted: " + selector.stats().toMap());
            return ex.text();
        }
    }

    private static String layout(List<Rec> recs, boolean withLogger) {
        StringBuilder b = new StringBuilder();
        for (Rec r : recs) {
            if (withLogger) {
                b.append("[22Nov2026 10:00:00.123] [Render thread/").append(r.level).append("] [").append(r.logger)
                        .append("/]: ").append(r.message).append('\n');
            } else {
                b.append("[10:00:00] [Render thread/").append(r.level).append("]: ").append(r.message).append('\n');
            }
        }
        return b.toString();
    }

    private static void check(String path, byte[] text, List<Rec> recs, List<String> markers, boolean expectFields) {
        require(text != null, path + ": no extract");
        String all = new String(text, StandardCharsets.UTF_8);
        for (String m : markers) {
            require(!all.contains(m), path + ": private value or marker text survived: " + m + "\n" + all);
            require(!all.toLowerCase(Locale.ROOT).contains(m.toLowerCase(Locale.ROOT)) || m.length() < 5,
                    path + ": private value survived in another case: " + m);
        }
        require(!all.contains("othermod.Core"), path + ": a non-mod INFO line appeared: " + all);
        if (expectFields) {
            for (Rec r : recs) {
                for (String e : r.expects) {
                    require(all.contains(e), path + ": expected field is missing: <" + e + ">\n" + all);
                }
            }
        }
    }
}
