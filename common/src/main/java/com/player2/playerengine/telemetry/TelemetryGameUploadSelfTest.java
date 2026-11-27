package com.player2.playerengine.telemetry;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.bundle.EventBuilder;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.upload.TelemetryHttp;
import com.player2.playerengine.telemetry.upload.Uploader;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.*;

/** P4 sender: production writer, disk outbox, uploader and HTTP, using synthetic identity and loopback only. */
public final class TelemetryGameUploadSelfTest {
    private TelemetryGameUploadSelfTest() {}

    public static void main(String[] args) {
        require(args.length == 4, "endpoint, synthetic account, instance, timestamp required");
        require(Set.of(ACCOUNT_A.toString(), ACCOUNT_B.toString()).contains(args[1]), "synthetic account only");
        require(TelemetryIds.isUuid4(args[2]), "synthetic instance UUIDv4");
        // Do not accept an arbitrary URL even if test_marker would otherwise allow HTTPS.
        require("http://127.0.0.1:8787".equals(args[0]), "offline Worker endpoint only");
        Instant at = Instant.parse(args[3]);
        Clock clock = Clock.fixed(at, ZoneOffset.UTC);
        Path root = tempDir("p4-game-uploader");
        try {
            Envelope env = new Envelope();
            env.consentVersion = 1;
            env.consentId = TelemetryIds.newUuid4();
            env.consentAt = at;
            for (TelemetryCategory category : TelemetryCategory.values()) env.categories.put(category, TelemetryMode.OFF);
            env.categories.put(TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            env.sessionId = TelemetryIds.newUuid4();
            env.bundleId = TelemetryIds.newUuid4();
            env.session = new Envelope.Session(at, at, 1000, "save_quit", false);
            env.finalisedAt = at;
            env.versions = new Envelope.Versions("1.4.0", null, "1.21.1", "fabric", 21, "other", "4to8g", 1, "0".repeat(64));
            env.serverKind = "singleplayer";
            env.test = true;
            JsonObject summary = new JsonObject();
            summary.addProperty("schema", "tel-summary/1");
            summary.addProperty("session_id", env.sessionId);
            summary.addProperty("duration_s", 1);
            summary.addProperty("ended_by", "save_quit");
            summary.addProperty("mod_count", 1);
            summary.addProperty("java_major", 21);
            summary.addProperty("os_family", "other");
            summary.addProperty("dropped_records", 0);
            summary.addProperty("consent_changed_mid_session", false);
            summary.addProperty("truncated", false);
            require(validate(contractJson("tel-summary.schema.json"), summary).isEmpty(), "summary matches frozen schema");
            EventBuilder.Candidate event = EventBuilder.sessionSummary(summary, env.categories, at, "session");
            require(event != null, "session event required");
            BundleWriter.Built built = BundleWriter.build(env,
                    List.of(BundleWriter.jsonMember("summary.json", "tel-summary/1", summary, BundleWriter.SUMMARY)), List.of(event));
            require(validate(contractJson("tel-envelope.schema.json"), built.envelope()).isEmpty(), "envelope matches frozen schema");
            Outbox outbox = new Outbox(root);
            OutboxItem item = new OutboxItem(env.bundleId, env.sessionId, args[1], args[2], "session", 0,
                    null, at, null, EnumSet.of(TelemetryCategory.AI_USAGE), built.envelopeBytes(), 0, true);
            require(outbox.add(item, built.body(), at).stored(), "real disk outbox admission");
            OutboxItem queued = outbox.items().get(0);
            TelemetryHttp http = new TelemetryHttp();
            Uploader uploader = new Uploader((uri, headers, bytes, cancel) -> {
                require(!headers.containsKey("Authorization") && !headers.containsKey("Cookie"), "no private headers");
                TelemetryHttp.Response answer = http.post(uri, headers, bytes, cancel);
                require(answer.status() == 200 && !answer.body().contains("player_id"), "200 without player_id");
                return answer;
            }, "1.4.0", clock);
            Uploader.Listener listener = new Uploader.Listener() {
                public void rejected(String account, String code) { throw new AssertionError("rejected: " + code); }
                public void notEligible(String account) { throw new AssertionError("synthetic UUID rejected"); }
                public void modTooOld() { throw new AssertionError("test mod version rejected"); }
            };
            require(uploader.sendBundle(TelemetryEndpointResolver.fromUrl(args[0], true), outbox, queued, () -> false, listener)
                    == Uploader.BundleOutcome.STORED, "production uploader stored outcome");
            require(outbox.items().isEmpty() && outbox.sentIndex().size() == 1, "stored moves outbox to sent");
            JsonObject result = new JsonObject();
            result.addProperty("bundle_id", env.bundleId);
            result.addProperty("session_id", env.sessionId);
            result.addProperty("stored", true);
            System.out.println("P4_RESULT " + result);
        } finally {
            deleteTree(root);
        }
    }
}
