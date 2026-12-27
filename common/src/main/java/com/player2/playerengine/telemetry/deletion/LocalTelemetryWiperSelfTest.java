package com.player2.playerengine.telemetry.deletion;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.resource;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.snapshot;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;

/**
 * P16 (owner 1.7): a fake game folder with {@code saves/}, {@code config/},
 * {@code options.txt}, another mod's folder, other {@code playerengine/} files, a symbolic link pointing out of
 * {@code data/telemetry/}, and telemetry files of two accounts. After the wipe exactly the plan-13.3 list of the
 * account is gone; every other file is byte-identical; the link's target is untouched; the wiper refuses paths
 * outside the telemetry root and inside {@code deletion/}.
 */
public final class LocalTelemetryWiperSelfTest {
    static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";
    static final String B = "2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77";

    private LocalTelemetryWiperSelfTest() {
    }

    public static void run() {
        Path game = tempDir("wiper");
        try {
            // Rule A's two-locator boundary stays exact; protected fake paths are non-Java fixtures (plan 6.6).
            for (String name : resource("telemetry-fixtures/wipe-protected-paths.txt").split("\\R")) {
                if (!name.isBlank()) write(game.resolve(name), "protected fixture bytes: " + name);
            }
            write(game.resolve("saves/World/level.dat"), "save");
            write(game.resolve("config/othermod.toml"), "cfg");
            write(game.resolve("options.txt"), "opts");
            write(game.resolve("othermod/data.json"), "{}");
            write(game.resolve("playerengine/settings.txt"), "s");
            write(game.resolve("playerengine/telemetry_consent.json"), "{}");
            write(game.resolve("playerengine/telemetry_receiver.json"), "{}");
            write(game.resolve("playerengine/data/rag_index/x.bin"), "rag");
            Path outside = game.resolve("outside-target/keep.txt");
            write(outside, "target");

            Outbox o = new Outbox(game.resolve("playerengine/data/telemetry"));
            Instant now = Instant.parse("2026-11-22T10:00:00.000Z");
            String sa = seed(o, A, now);
            String sb = seed(o, B, now);
            write(o.deletionDir().resolve(TelemetryIds.newUuid4() + ".json"), "{\"note\":1}");
            Outbox.State st = o.state();
            st.addCrashHash("abc");
            st.lastAliveAt = now;
            JsonObject marker = new JsonObject();
            marker.addProperty("session_id", sa);
            marker.addProperty("account", A);
            st.openSession = marker;
            st.account(A).rejected = 3;
            st.account(B).rejected = 4;
            o.saveState();
            // an unreadable sidecar and an unreadable session.json (both telemetry-only: deleted)
            write(o.outboxDir().resolve(TelemetryIds.newUuid4() + ".meta.json"), "{broken");
            write(o.spoolDir().resolve(TelemetryIds.newUuid4()).resolve("session.json"), "{broken");
            boolean linked = tryLink(o.spoolDir().resolve(TelemetryIds.newUuid4()), outside.getParent());

            Map<String, String> before = snapshot(game);
            LocalTelemetryWiper w = new LocalTelemetryWiper(o);
            int removed = w.wipeAccount(A);
            Map<String, String> after = snapshot(game);
            require(removed > 0, "something wiped");
            String acct8 = TelemetryIds.acct8(A);
            for (Map.Entry<String, String> e : after.entrySet()) {
                String k = e.getKey();
                if (k.equals("playerengine/data/telemetry/state.json") || k.equals("playerengine/data/telemetry/sent/sent.jsonl")) {
                    continue; // rewritten without A's entries (checked below)
                }
                require(e.getValue().equals(before.get(k)), "kept byte-identical: " + k);
            }
            for (String k : before.keySet()) {
                if (!after.containsKey(k)) {
                    require(k.startsWith("playerengine/data/telemetry/") && !k.contains("/deletion/"),
                            "only telemetry-only files removed: " + k);
                }
            }
            for (String keep : new String[] {"saves/World/level.dat", "config/othermod.toml", "options.txt", "othermod/data.json",
                    "playerengine/settings.txt", "playerengine/telemetry_consent.json",
                    "playerengine/telemetry_receiver.json", "playerengine/data/rag_index/x.bin"}) {
                require(after.containsKey(keep), "never touched: " + keep);
            }
            require(after.keySet().stream().noneMatch(k -> k.contains("/spool/") && !k.contains(sb)),
                    "A's and unreadable spool folders gone");
            require(after.keySet().stream().filter(k -> k.endsWith(".meta.json")).count() == o.items().size(),
                    "unreadable sidecar gone");
            require(!Files.exists(o.spool(sa)) && Files.exists(o.spool(sb)), "A's spool gone, B's kept");
            require(o.items().stream().noneMatch(i -> i.account().equals(A))
                    && o.items().stream().anyMatch(i -> i.account().equals(B)), "A's outbox gone, B's kept");
            require(!Files.exists(legacyLocal(o, A, sa)) && Files.exists(legacyLocal(o, B, sb)),
                    "residual local/ files (a failed start-up sweep) per account");
            require(o.sentIndex().stream().allMatch(l -> B.equals(l.get("account").getAsString()))
                    && o.sentIndex().size() == 1, "sent.jsonl keeps only B's line");
            require(Files.exists(o.exportDir().resolve("20261122-100000-" + TelemetryIds.acct8(B))), "B's export kept");
            require(!Files.exists(o.exportDir().resolve("20261122-100000-" + acct8)), "A's export gone");
            o.reloadState();
            Outbox.State s2 = o.state();
            require(s2.openSession == null && !s2.accounts.containsKey(A) && s2.accounts.get(B).rejected == 4
                    && s2.crashHashes.contains("abc") && s2.lastAliveAt != null, "state.json: only A's entries removed");
            require(Files.exists(outside), "the link target is untouched");
            if (linked) {
                require(Files.readString(outside).equals("target"), "link target content untouched");
            }
            // guard
            require(!w.isAllowed(game.resolve("saves/World/level.dat")), "refuses a path outside the telemetry root");
            require(!w.isAllowed(o.deletionDir().resolve("x.json")), "refuses deletion/");
            require(!w.isAllowed(o.root()), "refuses the root itself");
            require(w.deleteTarget(game.resolve("options.txt")) == 0 && Files.exists(game.resolve("options.txt")),
                    "deleteTarget refuses outside paths");
            require(Files.list(o.deletionDir()).count() == 1, "notes are never wiped");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        } finally {
            deleteTree(game);
        }
    }

    /** Seeds one account's telemetry files; returns its spool session id. */
    static String seed(Outbox o, String account, Instant now) {
        String sid = TelemetryIds.newUuid4();
        JsonObject sj = new JsonObject();
        sj.addProperty("session_id", sid);
        sj.addProperty("account", account);
        o.createSpool(sid, sj, null);
        o.writeSpoolFile(sid, "records.jsonl", "{}\n".getBytes());
        OutboxItem item = new OutboxItem(TelemetryIds.newUuid4(), sid, account, TelemetryIds.newUuid4(), "session", 0,
                null, now, null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
        o.add(item, BundleWriter.gzip("x".getBytes()), now);
        OutboxItem sent = new OutboxItem(TelemetryIds.newUuid4(), sid, account, TelemetryIds.newUuid4(), "session", 0,
                null, now, null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
        o.add(sent, BundleWriter.gzip("y".getBytes()), now);
        for (OutboxItem i : o.items()) {
            if (i.bundleId().equals(sent.bundleId())) {
                o.markSent(i, now);
            }
        }
        // fixture: a local/ file the removed "Keep on this computer" lane wrote and a failed start-up sweep left behind
        write(legacyLocal(o, account, sid), "{}");
        write(o.exportDir().resolve("20261122-100000-" + TelemetryIds.acct8(account)).resolve("a.txt"), "export");
        return sid;
    }

    static Path legacyLocal(Outbox o, String account, String sid) {
        return o.localDir().resolve(TelemetryIds.acct8(account) + "-" + sid + ".json.gz");
    }

    private static boolean tryLink(Path link, Path target) {
        try {
            Files.createDirectories(link.getParent());
            Files.createSymbolicLink(link, target);
            return true;
        } catch (java.io.IOException | UnsupportedOperationException | SecurityException e) {
            // Windows without the symlink privilege: the link case cannot be built here (recorded, not failed)
            com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport.metric(
                    "P16 symlink case skipped: " + e.getClass().getSimpleName());
            return false;
        }
    }
}
