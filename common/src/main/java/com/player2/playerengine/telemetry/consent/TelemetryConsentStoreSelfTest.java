package com.player2.playerengine.telemetry.consent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;

/**
 * The instance settings file (plan 5.2, 5.3): default Off, schema 2 round trip, per-account entries (a second
 * account starts Off), a failed write keeps the previous choices, a consent-version bump resets only changed
 * categories, a moved/copied folder moves {@code iid} to {@code prior_iids} (at most 8, newest kept), and a stored
 * {@code "local"} (the removed "Keep on this computer" choice) loads as Off and is rewritten as {@code "off"} with the
 * Off bookkeeping by {@code rewriteRetiredModes} (telemetry-qa-plan D2), also after a failed first write.
 */
public final class TelemetryConsentStoreSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";
    private static final String B = "2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77";

    private TelemetryConsentStoreSelfTest() {
    }

    public static void run() {
        Path root = tempDir("consent");
        try {
            Path pe = root.resolve("playerengine");
            TelemetryConsentStore s = TelemetryConsentStore.load(pe, "0123456789abcdef");
            for (TelemetryCategory c : TelemetryCategory.values()) {
                require(s.mode(A, c) == TelemetryMode.OFF, "default Off: " + c);
            }
            require(!s.anyOn(A) && !Files.exists(pe.resolve(TelemetryConsentStore.FILE_NAME)), "nothing written by load");
            require(!s.allows(A, TelemetryCategory.AI_USAGE, TelemetryMode.SEND), "allows() false while Off");

            TelemetryConsentStore.Entry e = s.entry(A);
            e.categories.put(TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            e.optInAt = Instant.parse("2026-11-22T10:00:00.000Z");
            e.iid = "9a3e1f20-5c4b-4d6e-8f7a-1b2c3d4e5f60";
            e.consentId = "3d6f0a2e-8b1c-4e5f-9a7d-2c4b6e8f0a1c";
            e.consentAt = e.optInAt;
            require(s.commit(A, e), "commit");
            require(s.allows(A, TelemetryCategory.AI_USAGE, TelemetryMode.SEND), "Send allows Send");
            require(!s.allows(A, TelemetryCategory.LANGUAGE, TelemetryMode.SEND)
                    && !s.allows(A, TelemetryCategory.LANGUAGE, TelemetryMode.OFF), "Off allows nothing");
            require(!s.anyOn(B) && s.mode(B, TelemetryCategory.AI_USAGE) == TelemetryMode.OFF,
                    "a second account in the same instance starts Off");

            JsonObject file = JsonParser.parseString(Files.readString(pe.resolve(TelemetryConsentStore.FILE_NAME)))
                    .getAsJsonObject();
            require(file.get("schema").getAsInt() == 2 && file.has("instance_check"), "schema 2 file");
            JsonObject acc = file.getAsJsonObject("accounts").getAsJsonObject(A);
            require("send".equals(acc.getAsJsonObject("categories").get("ai_usage").getAsString()), "category stored");
            require(acc.get("last_deletion").isJsonNull() && acc.getAsJsonArray("prior_iids").isEmpty(), "keys stored");

            TelemetryConsentStore again = TelemetryConsentStore.load(pe, "0123456789abcdef");
            require(again.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.SEND, "round trip");
            require("9a3e1f20-5c4b-4d6e-8f7a-1b2c3d4e5f60".equals(again.entry(A).iid), "iid kept in the same folder");

            // moved or copied folder: iid -> prior_iids, choices kept
            TelemetryConsentStore moved = TelemetryConsentStore.load(pe, "fedcba9876543210");
            require(moved.entry(A).iid == null && moved.entry(A).priorIids.contains("9a3e1f20-5c4b-4d6e-8f7a-1b2c3d4e5f60"),
                    "instance_check mismatch moves the iid to prior_iids");
            require(moved.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.SEND, "choices kept after a copy");
            TelemetryConsentStore.Entry many = new TelemetryConsentStore.Entry();
            for (int i = 0; i < 12; i++) {
                TelemetryConsentStore.addPrior(many, String.format("00000000-0000-4000-8000-%012d", i));
            }
            require(many.priorIids.size() == TelemetryConsentStore.MAX_PRIOR_IIDS
                    && many.priorIids.get(7).endsWith("000000000011"), "prior_iids <= 8, newest kept");

            // a failed write keeps the previous choices and flags it
            Path blocker = pe.resolve(TelemetryConsentStore.FILE_NAME + ".tmp");
            Files.createDirectories(blocker);
            TelemetryConsentStore.Entry off = again.entry(A);
            off.categories.put(TelemetryCategory.AI_USAGE, TelemetryMode.OFF);
            require(!again.commit(A, off), "write fails while the tmp path is blocked");
            require(again.writeFailed() && again.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.SEND,
                    "failed write keeps the previous choice in memory");
            require(TelemetryConsentStore.load(pe, "0123456789abcdef").mode(A, TelemetryCategory.AI_USAGE)
                    == TelemetryMode.SEND, "failed write keeps the previous choice on disk");
            deleteTree(blocker);

            // consent_version bump simulation: an entry chosen under version 0 starts Off and needs a new choice
            write(pe.resolve(TelemetryConsentStore.FILE_NAME), "{\"schema\":2,\"instance_check\":\"0123456789abcdef\","
                    + "\"accounts\":{\"" + A + "\":{\"consent_version\":0,\"categories\":{\"ai_usage\":\"send\"}}}}");
            TelemetryConsentStore bumped = TelemetryConsentStore.load(pe, "0123456789abcdef");
            require(bumped.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.OFF,
                    "a category changed after the entry's version starts Off");
            require(bumped.needingNewChoice(A).contains(TelemetryCategory.AI_USAGE), "new-choice notice");
            require(bumped.needingNewChoice(B).isEmpty(), "no notice for an account without an entry");

            retiredLocal(pe);

            // deletion turn-off clears iid, prior_iids, opt_in_at
            TelemetryConsentStore.Entry d = again.entry(A);
            d.priorIids.add("0e7d6c5b-4a39-4281-b0f1-e2d3c4b5a697");
            d.allOff(Instant.now(), true);
            require(!d.anyOn() && d.iid == null && d.priorIids.isEmpty() && d.optInAt == null, "deletion clears ids");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        } finally {
            deleteTree(root);
        }
    }

    /** D2: a stored "local" loads as Off and the file is rewritten as "off" (Off bookkeeping, no consent_version change). */
    private static void retiredLocal(Path pe) throws java.io.IOException {
        Path file = pe.resolve(TelemetryConsentStore.FILE_NAME);
        // fixture: an old file written while "Keep on this computer" existed (stored value "local"), two accounts
        write(file, "{\"schema\":2,\"instance_check\":\"0123456789abcdef\",\"accounts\":{"
                + "\"" + A + "\":{\"consent_version\":1,\"categories\":{\"ai_usage\":\"local\",\"language\":\"send\","
                + "\"diagnostics\":\"local\"},\"generations\":{\"ai_usage\":{\"gen\":3,\"off\":1},"
                + "\"language\":{\"gen\":4,\"off\":0},\"diagnostics\":{\"gen\":2,\"off\":0}}},"
                + "\"" + B + "\":{\"consent_version\":1,\"categories\":{\"feature_outcomes\":\"local\"}}}}");
        TelemetryConsentStore s = TelemetryConsentStore.load(pe, "0123456789abcdef");
        require(s.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.OFF
                && s.mode(A, TelemetryCategory.DIAGNOSTICS) == TelemetryMode.OFF
                && s.mode(B, TelemetryCategory.FEATURE_OUTCOMES) == TelemetryMode.OFF, "a stored local loads as Off");
        require(s.mode(A, TelemetryCategory.LANGUAGE) == TelemetryMode.SEND, "Send is kept");
        require(s.hasRetiredModes() && Files.readString(file).contains("\"local\""), "load never writes; retired remembered");

        // a failed first write: memory stays Off, the file keeps its old value, the next attempt retries
        Path blocker = pe.resolve(TelemetryConsentStore.FILE_NAME + ".tmp");
        Files.createDirectories(blocker);
        require(!s.rewriteRetiredModes(Instant.parse("2026-12-02T10:00:00.000Z")), "rewrite fails while blocked");
        require(s.hasRetiredModes() && s.mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.OFF
                && Files.readString(file).contains("\"local\""), "a failed rewrite stays Off and is retried");
        deleteTree(blocker);

        Instant now = Instant.parse("2026-12-02T10:01:00.000Z");
        require(s.rewriteRetiredModes(now), "rewritten");
        require(!s.hasRetiredModes() && !s.rewriteRetiredModes(now), "rewritten once");
        String text = Files.readString(file);
        require(!text.contains("\"local\""), "no local value left on disk");
        JsonObject a = JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("accounts").getAsJsonObject(A);
        JsonObject cats = a.getAsJsonObject("categories");
        require("off".equals(cats.get("ai_usage").getAsString()) && "off".equals(cats.get("diagnostics").getAsString())
                && "send".equals(cats.get("language").getAsString()), "stored as off; Send untouched");
        require(a.get("consent_version").getAsInt() == 1, "consent_version untouched (nobody is asked again)");
        TelemetryConsentStore again = TelemetryConsentStore.load(pe, "0123456789abcdef");
        TelemetryConsentStore.Entry e = again.entry(A);
        require(!again.hasRetiredModes() && e.mode(TelemetryCategory.AI_USAGE) == TelemetryMode.OFF, "reload: plain Off");
        long g1 = e.generation(TelemetryCategory.AI_USAGE);
        long g2 = e.generation(TelemetryCategory.DIAGNOSTICS);
        require(g1 > 4 && g2 > 4 && g1 != g2, "each retired category advances to a new generation");
        require(e.offGeneration(TelemetryCategory.AI_USAGE) == g1 && e.offGeneration(TelemetryCategory.DIAGNOSTICS) == g2,
                "the new generation is also the off generation (old Local grants are invalidated)");
        require(now.equals(e.changedAt.get(TelemetryCategory.AI_USAGE)), "changed_at stamped");
        require(e.generation(TelemetryCategory.LANGUAGE) == 4, "Send generation unchanged");
        require(again.mode(B, TelemetryCategory.FEATURE_OUTCOMES) == TelemetryMode.OFF
                && again.entry(B).offGeneration(TelemetryCategory.FEATURE_OUTCOMES) > 0, "every account is rewritten");
    }
}
