package com.player2.playerengine.telemetry;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.collect.DiagnosticsCollector;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.upload.TelemetryHttp;
import com.player2.playerengine.telemetry.upload.Uploader;
import com.sun.net.httpserver.HttpServer;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Shared helpers of the lane-D telemetry self-tests (not used by production code): temp folders (never the real
 * app-data folder), a local stub receiver on 127.0.0.1 driven through the real {@link TelemetryHttp}, a small JSON
 * Schema subset validator for the frozen contract, and a fake runtime environment.
 */
public final class TelemetryCoreSelfTestSupport {
    public static final UUID ACCOUNT_A = UUID.fromString("f81d4fae-7dec-41d0-a765-00a0c91e6bf6");
    public static final UUID ACCOUNT_B = UUID.fromString("2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77");
    public static final UUID OFFLINE_STEVE = UUID.fromString("5627dd98-e6be-3c21-b8a8-e92344183641");

    private TelemetryCoreSelfTestSupport() {
    }

    public static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    public static Path tempDir(String prefix) {
        try {
            return Files.createTempDirectory("telemetry-core-" + prefix + "-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void deleteTree(@Nullable Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort: a temp folder
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }

    public static String resource(String name) {
        try (InputStream in = TelemetryCoreSelfTestSupport.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new AssertionError("test resource missing: " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("test resource unreadable: " + name, e);
        }
    }

    public static JsonObject contractJson(String file) {
        return JsonParser.parseString(resource("telemetry-contract/" + file)).getAsJsonObject();
    }

    public static void write(Path p, String text) {
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] readBytes(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every file below {@code root} (relative path -> SHA-256), for "byte-identical" checks. */
    public static Map<String, String> snapshot(Path root) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.exists(root)) {
            return out;
        }
        try (var walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).sorted().forEach(p ->
                    out.put(root.relativize(p).toString().replace('\\', '/'), TelemetryIds.sha256Hex(readBytes(p))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    public static List<String> filesUnder(Path root) {
        return new ArrayList<>(snapshot(root).keySet());
    }

    /** Splits a multi-member gzip body (as written by GZIPOutputStream: 10-byte header, no extra fields) into members. */
    public static List<byte[]> gzipMembers(byte[] body) {
        List<byte[]> out = new ArrayList<>();
        int pos = 0;
        while (pos < body.length) {
            require(body.length - pos >= 18 && (body[pos] & 0xff) == 0x1f && (body[pos + 1] & 0xff) == 0x8b
                    && body[pos + 3] == 0, "gzip member header expected at " + pos);
            java.util.zip.Inflater inf = new java.util.zip.Inflater(true);
            inf.setInput(body, pos + 10, body.length - pos - 10);
            java.io.ByteArrayOutputStream expanded = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try {
                while (!inf.finished()) {
                    int n = inf.inflate(buf);
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) {
                        throw new AssertionError("truncated gzip member at " + pos);
                    }
                    expanded.write(buf, 0, n);
                }
            } catch (java.util.zip.DataFormatException e) {
                throw new AssertionError("bad gzip member at " + pos, e);
            }
            int consumed = body.length - pos - 10 - inf.getRemaining();
            inf.end();
            out.add(expanded.toByteArray());
            pos += 10 + consumed + 8;
        }
        return out;
    }

    /** Compressed length of each member of a multi-member gzip body. */
    public static List<Integer> gzipMemberLengths(byte[] body) {
        List<Integer> out = new ArrayList<>();
        int pos = 0;
        while (pos < body.length) {
            java.util.zip.Inflater inf = new java.util.zip.Inflater(true);
            inf.setInput(body, pos + 10, body.length - pos - 10);
            byte[] buf = new byte[8192];
            try {
                while (!inf.finished()) {
                    if (inf.inflate(buf) == 0 && inf.needsInput()) {
                        throw new AssertionError("truncated gzip member at " + pos);
                    }
                }
            } catch (java.util.zip.DataFormatException e) {
                throw new AssertionError("bad gzip member at " + pos, e);
            }
            int len = 10 + (body.length - pos - 10 - inf.getRemaining()) + 8;
            inf.end();
            out.add(len);
            pos += len;
        }
        return out;
    }

    // ---- fake records -------------------------------------------------------------------------------------------

    /** A {@code tel-ai-call/1} line record (lane E's aggregator counts only its own record types; lines still flow). */
    public static com.player2.playerengine.telemetry.record.TelemetryRecord aiCall(int seq, String outcome) {
        return new com.player2.playerengine.telemetry.record.TelemetryRecord() {
            @Override
            public com.player2.playerengine.telemetry.consent.TelemetryCategory category() {
                return com.player2.playerengine.telemetry.consent.TelemetryCategory.AI_USAGE;
            }

            @Override
            public String member() {
                return "ai_calls";
            }

            @Override
            public JsonObject toJson() {
                JsonObject j = new JsonObject();
                j.addProperty("t", "2026-11-22T10:00:00.000Z");
                j.addProperty("seq", seq);
                j.addProperty("call_kind", "chat");
                j.addProperty("ai_task_class", "DECISION");
                j.add("feature", com.google.gson.JsonNull.INSTANCE);
                j.addProperty("transport", "direct");
                j.addProperty("model", "test-model");
                j.addProperty("prompt_tokens", 10);
                j.addProperty("completion_tokens", 5);
                j.addProperty("total_tokens", 15);
                j.addProperty("usage_available", true);
                j.addProperty("latency_ms", 120);
                j.addProperty("outcome", outcome);
                j.add("http_status", com.google.gson.JsonNull.INSTANCE);
                j.add("exception_class", com.google.gson.JsonNull.INSTANCE);
                j.add("json_mode", com.google.gson.JsonNull.INSTANCE);
                return j;
            }
        };
    }

    /** Envelope of an uploaded body (member 1). */
    public static JsonObject envelopeOf(byte[] body) {
        return JsonParser.parseString(new String(gzipMembers(body).get(0), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    // ---- mutable clock ------------------------------------------------------------------------------------------

    public static final class TestClock extends Clock {
        private volatile Instant now;

        public TestClock(Instant start) {
            this.now = start;
        }

        public void advance(Duration d) {
            now = now.plus(d);
        }

        public void set(Instant t) {
            now = t;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    // ---- stub receiver ------------------------------------------------------------------------------------------

    public record Req(String method, String path, Map<String, String> headers, byte[] body) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public JsonObject json() {
            return JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    public record Answer(int status, String body, Map<String, String> headers) {
        public static Answer stored() {
            return new Answer(200, "{\"stored\":true,\"ph\":\"ok\"}", Map.of());
        }

        public static Answer received() {
            return new Answer(202, "{\"received\":true}", Map.of());
        }

        public static Answer down() {
            return new Answer(502, "<html>error code: 1027</html>", Map.of());
        }

        public static Answer error(int status, String code) {
            return new Answer(status, "{\"error\":\"" + code + "\"}", Map.of());
        }

        public static Answer retryAfter(int status, String code, long seconds) {
            return new Answer(status, "{\"error\":\"" + code + "\"}", Map.of("Retry-After", Long.toString(seconds)));
        }
    }

    /** A local HTTP receiver on 127.0.0.1 (ephemeral port) recording every request; answers are programmable. */
    public static final class StubReceiver implements AutoCloseable {
        private final HttpServer server;
        private final List<Req> requests = new ArrayList<>();
        private volatile Function<Req, Answer> handler = r -> r.path().endsWith("/v1/deletion")
                ? Answer.received() : Answer.stored();

        public StubReceiver() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            server.createContext("/", ex -> {
                Map<String, String> headers = new LinkedHashMap<>();
                ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
                byte[] body = ex.getRequestBody().readAllBytes();
                Req req = new Req(ex.getRequestMethod(), ex.getRequestURI().getPath(), headers, body);
                synchronized (requests) {
                    requests.add(req);
                }
                Answer a = handler.apply(req);
                byte[] out = a.body().getBytes(StandardCharsets.UTF_8);
                a.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(a.status(), out.length == 0 ? -1 : out.length);
                if (out.length > 0) {
                    ex.getResponseBody().write(out);
                }
                ex.close();
            });
            server.start();
        }

        public URI base() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        public void answer(Function<Req, Answer> h) {
            handler = h;
        }

        public void down() {
            handler = r -> Answer.down();
        }

        public void up() {
            handler = r -> r.path().endsWith("/v1/deletion") ? Answer.received() : Answer.stored();
        }

        public List<Req> requests() {
            synchronized (requests) {
                return new ArrayList<>(requests);
            }
        }

        public List<Req> requests(String pathSuffix) {
            List<Req> out = new ArrayList<>();
            for (Req r : requests()) {
                if (r.path().endsWith(pathSuffix)) {
                    out.add(r);
                }
            }
            return out;
        }

        public void clear() {
            synchronized (requests) {
                requests.clear();
            }
        }

        /** Writes {@code telemetry_receiver.json} pointing a game folder at this receiver. */
        public void configure(Path gameDir) {
            write(gameDir.resolve("playerengine").resolve("telemetry_receiver.json"),
                    "{\"receiver_url\":\"" + base() + "\",\"test_marker\":true}");
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // ---- fake runtime environment -------------------------------------------------------------------------------

    public static final class FakeEnv implements TelemetryRuntime.Env {
        public final Path gameDir;
        public final @Nullable TelemetryRuntime.AccountInfo account;
        public final TelemetryAccountFiles accountFiles;
        public final TestClock clock;
        public Uploader.Transport transport = new TelemetryHttp();
        public boolean uiPresent = true;
        /** Each FakeEnv is one simulated game run: it has its own run tag (ZAR-673 T1). */
        public final String runTag = TelemetryRunTag.newTag();

        public FakeEnv(Path gameDir, @Nullable UUID account, TelemetryAccountFiles accountFiles, TestClock clock) {
            this.gameDir = gameDir;
            this.account = account == null ? null : new TelemetryRuntime.AccountInfo(account, "TestPilot_9",
                    account.version() != 4);
            this.accountFiles = accountFiles;
            this.clock = clock;
        }

        @Override
        public Path gameDir() {
            return gameDir;
        }

        @Override
        public TelemetryRuntime.AccountInfo account() {
            return account;
        }

        @Override
        public Executor clientExecutor() {
            return Runnable::run;
        }

        @Override
        public Envelope.Versions versions() {
            return new Envelope.Versions("1.4.0", "1.4.0", "1.21.1", "fabric", 21, "windows", "4to8g", 42,
                    "a".repeat(64));
        }

        @Override
        public TelemetryAccountFiles accountFiles() {
            return accountFiles;
        }

        @Override
        public Clock clock() {
            return clock;
        }

        @Override
        public Uploader.Transport transport() {
            return transport;
        }

        @Override
        public @Nullable DiagnosticsCollector diagnostics(Path gameDir, Path spoolRoot) {
            return null; // log capture is lane F's; these tests run with log_capture=unavailable
        }

        @Override
        public Duration startPassDelay() {
            return Duration.ofMillis(-1);
        }

        @Override
        public boolean schedulePeriodic() {
            return false;
        }

        @Override
        public boolean uiPresent() {
            return uiPresent;
        }

        @Override
        public String runTag() {
            return runTag;
        }
    }

    // ---- JSON Schema subset validator (contract README rule 4) --------------------------------------------------

    /** Returns the list of violations of {@code value} against {@code schema} (empty = valid). */
    public static List<String> validate(JsonObject schema, JsonElement value) {
        List<String> errors = new ArrayList<>();
        check(schema, schema, value, "$", errors);
        return errors;
    }

    private static void check(JsonObject root, JsonObject s, @Nullable JsonElement v, String path, List<String> errors) {
        if (s.has("$ref")) {
            String ref = s.get("$ref").getAsString();
            String name = ref.substring(ref.lastIndexOf('/') + 1);
            check(root, root.getAsJsonObject("$defs").getAsJsonObject(name), v, path, errors);
        }
        if (v == null) {
            return;
        }
        if (s.has("type") && !typeMatches(s.get("type"), v)) {
            errors.add(path + ": type " + s.get("type") + " expected, got " + v);
            return;
        }
        if (s.has("const") && !s.get("const").equals(v)) {
            errors.add(path + ": const " + s.get("const") + " expected, got " + v);
        }
        if (s.has("enum")) {
            boolean found = false;
            for (JsonElement e : s.getAsJsonArray("enum")) {
                if (e.equals(v)) {
                    found = true;
                }
            }
            if (!found) {
                errors.add(path + ": not in enum: " + v);
            }
        }
        if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
            double d = v.getAsDouble();
            if (s.has("minimum") && d < s.get("minimum").getAsDouble()) {
                errors.add(path + ": below minimum");
            }
            if (s.has("maximum") && d > s.get("maximum").getAsDouble()) {
                errors.add(path + ": above maximum");
            }
        }
        if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
            String str = v.getAsString();
            if (s.has("maxLength") && str.codePointCount(0, str.length()) > s.get("maxLength").getAsInt()) {
                errors.add(path + ": longer than maxLength");
            }
            if (s.has("pattern") && !Pattern.compile(s.get("pattern").getAsString()).matcher(str).find()) {
                errors.add(path + ": pattern " + s.get("pattern").getAsString() + " not matched by " + str);
            }
        }
        if (v.isJsonArray()) {
            JsonArray a = v.getAsJsonArray();
            if (s.has("minItems") && a.size() < s.get("minItems").getAsInt()) {
                errors.add(path + ": fewer than minItems");
            }
            if (s.has("maxItems") && a.size() > s.get("maxItems").getAsInt()) {
                errors.add(path + ": more than maxItems");
            }
            if (s.has("uniqueItems") && s.get("uniqueItems").getAsBoolean()) {
                Set<JsonElement> seen = new HashSet<>();
                for (JsonElement e : a) {
                    if (!seen.add(e)) {
                        errors.add(path + ": duplicate item");
                    }
                }
            }
            if (s.has("items") && s.get("items").isJsonObject()) {
                for (int i = 0; i < a.size(); i++) {
                    check(root, s.getAsJsonObject("items"), a.get(i), path + "[" + i + "]", errors);
                }
            }
        }
        if (v.isJsonObject()) {
            JsonObject o = v.getAsJsonObject();
            if (s.has("required")) {
                for (JsonElement r : s.getAsJsonArray("required")) {
                    if (!o.has(r.getAsString())) {
                        errors.add(path + ": missing " + r.getAsString());
                    }
                }
            }
            if (s.has("maxProperties") && o.size() > s.get("maxProperties").getAsInt()) {
                errors.add(path + ": more than maxProperties");
            }
            JsonObject props = s.has("properties") ? s.getAsJsonObject("properties") : new JsonObject();
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if (s.has("propertyNames")) {
                    check(root, s.getAsJsonObject("propertyNames"), new com.google.gson.JsonPrimitive(e.getKey()),
                            path + "<" + e.getKey() + ">", errors);
                }
                if (props.has(e.getKey())) {
                    check(root, props.getAsJsonObject(e.getKey()), e.getValue(), path + "." + e.getKey(), errors);
                } else if (s.has("additionalProperties")) {
                    JsonElement ap = s.get("additionalProperties");
                    if (ap.isJsonPrimitive() && !ap.getAsBoolean()) {
                        errors.add(path + ": unexpected property " + e.getKey());
                    } else if (ap.isJsonObject()) {
                        check(root, ap.getAsJsonObject(), e.getValue(), path + "." + e.getKey(), errors);
                    }
                }
            }
        }
        if (s.has("oneOf")) {
            int ok = 0;
            for (JsonElement alt : s.getAsJsonArray("oneOf")) {
                List<String> sub = new ArrayList<>();
                check(root, alt.getAsJsonObject(), v, path, sub);
                if (sub.isEmpty()) {
                    ok++;
                }
            }
            if (ok != 1) {
                errors.add(path + ": oneOf matched " + ok);
            }
        }
        if (s.has("allOf")) {
            for (JsonElement part : s.getAsJsonArray("allOf")) {
                JsonObject p = part.getAsJsonObject();
                if (p.has("if")) {
                    List<String> cond = new ArrayList<>();
                    check(root, p.getAsJsonObject("if"), v, path, cond);
                    if (cond.isEmpty() && p.has("then")) {
                        check(root, p.getAsJsonObject("then"), v, path, errors);
                    }
                } else {
                    check(root, p, v, path, errors);
                }
            }
        }
    }

    private static boolean typeMatches(JsonElement type, JsonElement v) {
        if (type.isJsonArray()) {
            for (JsonElement t : type.getAsJsonArray()) {
                if (typeMatches(t, v)) {
                    return true;
                }
            }
            return false;
        }
        return switch (type.getAsString()) {
            case "object" -> v.isJsonObject();
            case "array" -> v.isJsonArray();
            case "string" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isString();
            case "boolean" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean();
            case "null" -> v.isJsonNull();
            case "integer" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()
                    && v.getAsDouble() == Math.rint(v.getAsDouble());
            case "number" -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber();
            default -> false;
        };
    }
}
