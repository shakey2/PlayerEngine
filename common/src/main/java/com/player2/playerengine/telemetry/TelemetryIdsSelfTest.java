package com.player2.playerengine.telemetry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.contractJson;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;

/**
 * Checks {@link TelemetryIds} against {@code contract/id-vectors.json} (the same vectors the receiver's
 * {@code ids.test.mjs} uses): {@code N(u)}, eligibility, and, through {@code N(u)}, the receiver's keyed IDs and the
 * fence hash. The keyed derivations are computed here, in the self-test only: the game never derives a
 * {@code player_id} or {@code ikey} (plan 4.1).
 */
public final class TelemetryIdsSelfTest {
    private TelemetryIdsSelfTest() {
    }

    public static void run() {
        JsonObject v = contractJson("id-vectors.json");
        int n = 0;
        for (JsonElement e : v.getAsJsonArray("normalization")) {
            JsonObject c = e.getAsJsonObject();
            String expected = c.get("normalized").isJsonNull() ? null : c.get("normalized").getAsString();
            String got = TelemetryIds.normalize(c.get("input").getAsString());
            require(expected == null ? got == null : expected.equals(got),
                    "N() vector " + c.get("id").getAsString() + ": expected " + expected + ", got " + got);
            require(TelemetryIds.isEligible(got) == c.get("eligible").getAsBoolean(),
                    "eligibility vector " + c.get("id").getAsString());
            n++;
        }
        require(n >= 12, "at least 12 normalisation vectors");
        byte[] key = HexFormat.of().parseHex(v.get("test_pid_key_hex").getAsString());
        for (JsonElement e : v.getAsJsonArray("player_id")) {
            JsonObject c = e.getAsJsonObject();
            String pid = "p1-" + hmacHex(key, "player2-telemetry/pid/v1|" + TelemetryIds.normalize(c.get("uuid").getAsString())).substring(0, 32);
            require(pid.equals(c.get("player_id").getAsString()), "player_id vector " + c.get("id").getAsString());
        }
        for (JsonElement e : v.getAsJsonArray("instance_key")) {
            JsonObject c = e.getAsJsonObject();
            String u = TelemetryIds.normalize(c.get("uuid").getAsString());
            String iid = TelemetryIds.normalize(c.get("iid").getAsString());
            String ikey = "i1-" + hmacHex(key, "player2-telemetry/iid/v1|" + u + "|" + iid).substring(0, 16);
            String pid = "p1-" + hmacHex(key, "player2-telemetry/pid/v1|" + u).substring(0, 32);
            require(ikey.equals(c.get("ikey").getAsString()), "ikey vector " + c.get("id").getAsString());
            require((pid + ":" + ikey).equals(c.get("distinct_id").getAsString()), "distinct_id vector " + c.get("id").getAsString());
        }
        for (JsonElement e : v.getAsJsonArray("fence_hash")) {
            JsonObject c = e.getAsJsonObject();
            String fh = TelemetryIds.sha256Hex(("player2-telemetry/fence/v1|"
                    + TelemetryIds.normalize(c.get("bundle_id").getAsString())).getBytes(StandardCharsets.UTF_8)).substring(0, 16);
            require(fh.equals(c.get("fence_hash").getAsString()), "fence_hash vector " + c.get("id").getAsString());
        }
        // times: UTC ISO-8601 with ms and Z; strict parse
        Instant t = Instant.parse("2026-11-20T18:40:49.165Z");
        require("2026-11-20T18:40:49.165Z".equals(TelemetryIds.formatInstant(t)), "instant format");
        require("2026-11-20T18:40:49.000Z".equals(TelemetryIds.formatInstant(Instant.parse("2026-11-20T18:40:49Z"))),
                "instant format pads ms");
        require(TelemetryIds.parseInstant("2026-11-20T18:40:49Z") == null, "instant parse requires ms");
        require(TelemetryIds.isUuid4(TelemetryIds.newUuid4()), "new ids are v4");
        require(TelemetryIds.acct8("f81d4fae-7dec-41d0-a765-00a0c91e6bf6").equals("f81d4fae"), "acct8");
    }

    private static String hmacHex(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
