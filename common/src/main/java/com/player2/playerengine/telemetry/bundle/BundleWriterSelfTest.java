package com.player2.playerengine.telemetry.bundle;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.records.CommandNotUnderstoodRecord;
import com.player2.playerengine.telemetry.upload.TelemetryHttp;
import com.player2.playerengine.telemetry.upload.Uploader;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.contractJson;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMemberLengths;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.validate;

/**
 * Bundle format and caps (plan 7.1, 7.2, 10.2): a multi-member gzip whose first member is a schema-valid envelope
 * (checked against {@code contract/tel-envelope.schema.json}), member headers and table (sizes and SHA-256), the
 * {@code X-Tel-Envelope-Bytes} value, a huge log extract cut under 256 KiB with a marker, record caps with failures
 * kept, the event caps (24 / 18 + 1 / crash = one {@code $exception}), Send-only filtering, and a {@code tel-del/2}
 * body valid against {@code contract/tel-deletion.schema.json}.
 */
public final class BundleWriterSelfTest {
    private BundleWriterSelfTest() {
    }

    public static void run() {
        JsonObject envelopeSchema = contractJson("tel-envelope.schema.json");
        Map<TelemetryCategory, TelemetryMode> modes = new EnumMap<>(TelemetryCategory.class);
        for (TelemetryCategory c : TelemetryCategory.values()) {
            modes.put(c, TelemetryMode.OFF);
        }
        modes.put(TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        modes.put(TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
        modes.put(TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.OFF); // Off and Send only (telemetry-qa-plan D6)
        Instant t = Instant.parse("2026-11-20T18:40:49.165Z");

        // members
        JsonObject summary = new JsonObject();
        summary.addProperty("schema", "tel-summary/1");
        summary.addProperty("duration_s", 600);
        summary.addProperty("ended_by", "save_quit");
        summary.addProperty("mod_count", 42);
        summary.addProperty("java_major", 21);
        summary.addProperty("os_family", "windows");
        summary.addProperty("dropped_records", 0);
        JsonObject ai = new JsonObject();
        ai.addProperty("calls", 3);
        ai.addProperty("ok", 2);
        summary.add("ai", ai);
        JsonObject features = new JsonObject();
        features.addProperty("commands", 9);
        summary.add("features", features);
        BundleWriter.Member sm = BundleWriter.jsonMember("summary.json", "tel-summary/1", summary, BundleWriter.SUMMARY);
        List<JsonObject> calls = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            JsonObject c = new JsonObject();
            c.addProperty("seq", i);
            c.addProperty("outcome", i % 100 == 0 ? "timeout" : "ok");
            calls.add(c);
        }
        BundleWriter.Member am = BundleWriter.recordsMember("ai_calls.jsonl", "tel-ai-call/1", calls,
                BundleWriter.AI_CALLS, o -> "ok".equals(o.get("outcome").getAsString()));
        String aiText = new String(stripHeader(gzipMembers(am.gz()).get(0)), StandardCharsets.UTF_8);
        String[] aiLines = aiText.split("\n");
        require(aiLines.length <= 1500, "ai_calls <= 1,500 records");
        require(aiText.contains("\"seq\":0,") && aiText.contains("\"seq\":100,"), "failures kept when successes are dropped");
        require(!aiText.contains("\"seq\":1,"), "oldest successes dropped first");
        // a huge, poorly compressible log extract is cut under 256 KiB compressed with a marker
        StringBuilder log = new StringBuilder();
        Random rnd = new Random(7);
        for (int i = 0; i < 40000; i++) {
            log.append("[12:00:00] [Render thread/WARN] [playerengine/]: line ").append(i).append(' ')
                    .append(Long.toHexString(rnd.nextLong())).append(Long.toHexString(rnd.nextLong())).append('\n');
        }
        BundleWriter.Member lm = BundleWriter.textMember("log_extract.txt", "tel-log/1",
                log.toString().getBytes(StandardCharsets.UTF_8), BundleWriter.LOG_EXTRACT);
        require(lm.compressedBytes() <= BundleWriter.LOG_EXTRACT.compressed(), "log member within 256 KiB compressed");
        require(lm.expandedBytes() <= BundleWriter.LOG_EXTRACT.expanded(), "log member within 2 MiB expanded");
        String lt = new String(gzipMembers(lm.gz()).get(0), StandardCharsets.UTF_8);
        require(lt.startsWith("#~ TEL-FILE name=log_extract.txt schema=tel-log/1 bytes=" + lm.expandedBytes() + "\n"),
                "member header line");
        require(lt.contains("#~ CUT reason=bundle_cap"), "cut marker");
        require(lt.split("\n").length - 1 <= 20000 + 1, "<= 20,000 lines");
        // a gzip member produced by a collector is accepted too
        BundleWriter.Member pre = BundleWriter.textMember("log_extract.txt", "tel-log/1",
                BundleWriter.gzip("a\nb\n".getBytes(StandardCharsets.UTF_8)), BundleWriter.LOG_EXTRACT);
        require(pre.expandedBytes() == 4, "gzip input re-written as plain content");

        // events: Send filtering and caps
        List<EventBuilder.Candidate> cands = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            JsonObject p = new JsonObject();
            p.addProperty("call_kind", "chat");
            p.addProperty("ai_task_class", "DECISION");
            p.addProperty("transport", "direct");
            p.addProperty("model", "test-model");
            p.addProperty("outcome", "timeout");
            p.add("http_status", com.google.gson.JsonNull.INSTANCE);
            p.addProperty("latency_ms", 15000);
            p.add("exception_class", com.google.gson.JsonNull.INSTANCE);
            p.addProperty("seq", i);
            EventBuilder.Candidate c = EventBuilder.fromCandidate(
                    new CandidateEvent("ai_call_failed", t.plusSeconds(i), 10, p), modes, "session");
            require(c != null && c.event().getAsJsonObject("properties").size() == 9, "allowlisted properties kept");
            cands.add(c);
        }
        JsonObject tp = new JsonObject();
        tp.addProperty("task_type", "MineTask");
        tp.addProperty("outcome", "error");
        tp.addProperty("stop_reason", "FATAL");
        tp.addProperty("duration_s", 12);
        tp.add("degradation_codes", new JsonArray());
        tp.addProperty("seq", 3);
        require(EventBuilder.fromCandidate(new CandidateEvent("task_failed", t, 10, tp), modes, "session") == null,
                "events of a Local category are never in a bundle");
        EventBuilder.Candidate ss = EventBuilder.sessionSummary(summary, modes, t, "session");
        require(ss != null && ss.event().getAsJsonObject("properties").has("ai_calls")
                && !ss.event().getAsJsonObject("properties").has("commands"), "session_summary only Send fields");
        cands.add(ss);
        for (int i = 0; i < 3; i++) {
            cands.add(exception(t.plusSeconds(i), i));
        }
        List<EventBuilder.Candidate> sel = EventBuilder.select(cands, "session");
        long nonEx = sel.stream().filter(c -> !c.name().equals("$exception")).count();
        long ex = sel.stream().filter(c -> c.name().equals("$exception")).count();
        long failed = sel.stream().filter(c -> c.name().equals("ai_call_failed")).count();
        require(sel.size() <= 24 && nonEx <= 18 && ex == 1 && failed == 5, "event caps: " + sel.size() + "/" + nonEx + "/" + ex + "/" + failed);
        require(sel.stream().anyMatch(c -> c.name().equals("session_summary")), "summary always kept");
        List<EventBuilder.Candidate> crashSel = EventBuilder.select(cands, "crash");
        require(crashSel.size() == 1 && crashSel.get(0).name().equals("$exception"), "crash bundle: one $exception only");

        // whole bundle
        Envelope env = new Envelope();
        env.consentVersion = 1;
        env.consentId = TelemetryIds.newUuid4();
        env.consentAt = t;
        env.categories.putAll(modes);
        env.sessionId = TelemetryIds.newUuid4();
        env.bundleId = TelemetryIds.newUuid4();
        env.kind = "session";
        env.session = new Envelope.Session(t, t.plusSeconds(600), 600000, "save_quit", false);
        env.finalisedAt = t.plusSeconds(601);
        env.versions = new Envelope.Versions("1.4.0", null, "1.21.1", "neoforge", 21, "linux", "8to16g", 120,
                "b".repeat(64));
        env.serverKind = "singleplayer";
        env.gameLang = "fr_fr"; // Language is not Send: must be omitted
        env.test = true;
        BundleWriter.Built built = BundleWriter.build(env, List.of(sm, am, lm), cands);
        require(built.body().length <= BundleWriter.BODY_COMPRESSED_CAP, "body <= 512 KiB");
        List<byte[]> members = gzipMembers(built.body());
        require(members.size() == 4, "envelope + 3 members");
        require(gzipMemberLengths(built.body()).get(0) == built.envelopeBytes(), "X-Tel-Envelope-Bytes = member 1 length");
        JsonObject envelope = JsonParser.parseString(new String(members.get(0), StandardCharsets.UTF_8)).getAsJsonObject();
        List<String> errors = validate(envelopeSchema, envelope);
        require(errors.isEmpty(), "envelope valid against the frozen schema: " + errors);
        require(!envelope.has("game_lang"), "game_lang only when Language is Send");
        for (TelemetryMode language : List.of(TelemetryMode.OFF, TelemetryMode.SEND)) {
            EventBuilder.Candidate c = EventBuilder.fromCandidate(
                    new CommandNotUnderstoodRecord(t, 1, "fr_fr", "no_match", null, null).candidateEvent(),
                    Map.of(TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND, TelemetryCategory.LANGUAGE, language),
                    "session");
            require((language == TelemetryMode.SEND ? "fr_fr" : "unavailable").equals(c.event().getAsJsonObject("properties")
                    .get("retrieval_locale").getAsString()), "the command language only when Language is Send: " + language);
        }
        String text = envelope.toString();
        require(!text.contains(com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A.toString()),
                "envelope never holds the account UUID");
        JsonArray table = envelope.getAsJsonArray("members");
        for (int i = 0; i < table.size(); i++) {
            JsonObject m = table.get(i).getAsJsonObject();
            byte[] content = stripHeader(members.get(i + 1));
            require(m.get("expanded_bytes").getAsInt() == content.length, "member expanded bytes " + i);
            require(m.get("sha256").getAsString().equals(TelemetryIds.sha256Hex(content)), "member sha256 " + i);
            require(m.get("compressed_bytes").getAsInt() == gzipMemberLengths(built.body()).get(i + 1), "member compressed bytes " + i);
        }
        require(envelope.getAsJsonArray("events").size() <= 24, "events <= 24");

        // deletion body (tel-del/2)
        JsonObject delSchema = contractJson("tel-deletion.schema.json");
        Uploader up = new Uploader(new TelemetryHttp(), "1.4.0", Clock.systemUTC());
        DeletionNote inst = new DeletionNote(TelemetryIds.newUuid4(), DeletionNote.SCOPE_INSTANCE,
                "f81d4fae-7dec-41d0-a765-00a0c91e6bf6", List.of(TelemetryIds.newUuid4(), TelemetryIds.newUuid4()), t,
                null, false, 0, null, null, null);
        DeletionNote acct = new DeletionNote(TelemetryIds.newUuid4(), DeletionNote.SCOPE_ACCOUNT,
                "f81d4fae-7dec-41d0-a765-00a0c91e6bf6", List.of(TelemetryIds.newUuid4()), t, null, false, 0, null, null, null);
        JsonObject b1 = JsonParser.parseString(new String(up.deletionBody(inst, true), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject b2 = JsonParser.parseString(new String(up.deletionBody(acct, false), StandardCharsets.UTF_8)).getAsJsonObject();
        require(validate(delSchema, b1).isEmpty(), "This-instance body valid: " + validate(delSchema, b1));
        require(validate(delSchema, b2).isEmpty() && b2.getAsJsonArray("iids").isEmpty(), "All-instances body valid with iids []");
        require(!b1.toString().contains("f81d4fae"), "the account UUID is never in the deletion body");
    }

    private static EventBuilder.Candidate exception(Instant t, int i) {
        JsonObject e = new JsonObject();
        e.addProperty("event", "$exception");
        e.addProperty("uuid", TelemetryIds.newUuid4());
        e.addProperty("t", TelemetryIds.formatInstant(t));
        JsonObject p = new JsonObject();
        p.addProperty("$exception_fingerprint", String.format("%016x", i));
        e.add("properties", p);
        return new EventBuilder.Candidate(e, 50, String.format("%016x", i));
    }

    private static byte[] stripHeader(byte[] member) {
        int nl = 0;
        while (nl < member.length && member[nl] != '\n') {
            nl++;
        }
        return java.util.Arrays.copyOfRange(member, Math.min(member.length, nl + 1), member.length);
    }
}
