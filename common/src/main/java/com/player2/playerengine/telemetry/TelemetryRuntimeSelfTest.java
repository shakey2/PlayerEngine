package com.player2.playerengine.telemetry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import org.apache.logging.log4j.LogManager;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.aiCall;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.contractJson;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.envelopeOf;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.filesUnder;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.validate;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;

/**
 * Runtime lifecycle self-tests: P3 (nothing collected, written or sent while every category is Off, apart from the
 * deletion request), a full Send session through the real uploader to a local receiver (schema-valid envelope,
 * headers, sent/ copy), Send -> Off revocation and mid-session opt-in, the start-up sweep of a {@code local/} folder
 * left by the removed "Keep on this computer" choice after all categories went Off, recovery of a killed session at the next
 * start, P17 (two instances around an All-instances deletion) and P18 (account-file read/save failures at runtime).
 */
public final class TelemetryRuntimeSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";

    private TelemetryRuntimeSelfTest() {
    }

    public static void run() {
        Path root = tempDir("runtime");
        try (StubReceiver rx = new StubReceiver()) {
            allOff(root.resolve("p3"), rx);
            fullSession(root.resolve("session"), rx);
            recovery(root.resolve("recovery"), rx);
            twoInstances(root.resolve("p17"), rx);
            accountFileFailures(root.resolve("p18"), rx);
            uiAbsent(root.resolve("no-ui"), rx);
        } finally {
            TelemetryRecorder.disarm();
            deleteTree(root);
        }
    }

    static TelemetryRuntime runtime(Path game, TelemetryAccountFiles store, TestClock clock) {
        TelemetryRuntime r = new TelemetryRuntime(new FakeEnv(game, ACCOUNT_A, store, clock));
        r.start();
        r.awaitIdle();
        return r;
    }

    static TelemetryClientApi.SaveResult set(TelemetryRuntime r, TelemetryCategory c, TelemetryMode m) {
        try {
            return r.setChoice(c, m, 1).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void join(TelemetryRuntime r) {
        r.onJoin("singleplayer", "en_us", null);
        r.awaitIdle();
    }

    static void quit(TelemetryRuntime r) {
        r.flushNow();
        r.onQuit("save_quit");
        r.awaitIdle();
    }

    static void record(int n) {
        for (int i = 0; i < n; i++) {
            TelemetryRecorder.record(ACCOUNT_A, aiCall(i, i % 2 == 0 ? "ok" : "http_5xx"));
        }
    }

    private static Set<String> appenders() {
        return new HashSet<>(((org.apache.logging.log4j.core.Logger) LogManager.getRootLogger()).getAppenders().keySet());
    }

    /** P3. */
    private static void allOff(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        Path appdata = dir.resolve("appdata");
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(appdata);
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        Set<String> before = appenders();
        TelemetryRuntime r = new TelemetryRuntime(new FakeEnv(game, ACCOUNT_A, store, clock));
        r.start();
        r.onJoin("singleplayer", "en_us", null);
        record(5);
        r.onQuit("save_quit");
        r.onClientStopping();
        TelemetryRuntime next = new TelemetryRuntime(new FakeEnv(game, ACCOUNT_A, store, clock));
        next.start();
        next.onJoin("singleplayer", "en_us", null);
        next.onQuit("save_quit");
        require(!r.threadStarted() && !next.threadStarted(), "no telemetry thread while Off");
        require(!TelemetryRecorder.isArmed(), "recorder never armed while Off");
        require(appenders().equals(before), "no appender attached");
        require(!Files.exists(game.resolve("playerengine/data/telemetry")), "no file under data/telemetry");
        require(rx.requests().isEmpty(), "zero requests");
        require(TelemetryAccountFilesSelfTest.readCount(store) == 0 && !Files.exists(appdata), "account file neither read nor created");
        // Delete -> This instance with the receiver down: one attempt at the press, one per start and world exit
        rx.down();
        try {
            TelemetryClientApi.DeletionView v = next.requestDeletion(TelemetryClientApi.DeletionScope.THIS_INSTANCE)
                    .get(30, TimeUnit.SECONDS);
            require(v.state() == TelemetryClientApi.DeletionState.PENDING, "B3 shown: " + v);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        require(rx.requests("/v1/deletion").size() == 1, "one attempt at the press");
        List<String> files = filesUnder(game.resolve("playerengine"));
        for (String f : files) {
            require(f.equals("telemetry_receiver.json") || f.equals("telemetry_consent.json")
                    || f.matches("data/telemetry/deletion/[0-9a-f-]{36}\\.json"), "only settings + note: " + f);
        }
        require(files.stream().anyMatch(f -> f.startsWith("data/telemetry/deletion/")), "the note exists");
        next.onJoin("singleplayer", "en_us", null);
        next.awaitIdle();
        next.runStartPass(); // the start pass does not run while in a world
        next.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 1, "none while playing");
        next.onQuit("save_quit");
        next.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 2, "one per world exit");
        next.haltForSelfTest();
        TelemetryRuntime third = runtime(game, store, clock);
        require(third.threadStarted(), "a pending note starts the thread");
        third.runStartPass();
        third.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 3, "one per start");
        rx.up();
        third.haltForSelfTest();
        TelemetryRuntime fourth = runtime(game, store, clock);
        fourth.runStartPass();
        fourth.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 4
                && fourth.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED, "received after 202");
        require(rx.requests().stream().allMatch(q -> q.path().equals("/v1/deletion")), "no status request, no bundle");
        require(TelemetryAccountFilesSelfTest.createCount(store) == 0 && !Files.exists(appdata),
                "the account file is never created by a This-instance deletion");
        require(!TelemetryRecorder.isArmed() && appenders().equals(before), "still nothing armed or attached");
        fourth.haltForSelfTest();
    }

    private static void fullSession(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "Send on");
        require(store.read(A).state() == TelemetryAccountFiles.State.OK, "account file created at opt-in");
        String iid = r.consent().entry(A).iid;
        require(TelemetryIds.isUuid4(iid) && r.consent().entry(A).consentId != null, "iid and consent_id made at first Send");
        join(r);
        require(TelemetryRecorder.isArmed(), "armed in a session");
        require(r.layout().state().openSession != null, "open_session written before arming");
        record(6);
        clock.advance(Duration.ofMinutes(10));
        quit(r);
        require(!TelemetryRecorder.isArmed(), "disarmed at quit");
        List<Req> bundles = rx.requests("/v1/bundle");
        require(bundles.size() == 1, "one session bundle sent at save-and-quit");
        Req b = bundles.get(0);
        require(A.equals(b.header("X-Tel-Account")) && iid.equals(b.header("X-Tel-Instance")), "account and iid in headers");
        JsonObject env = envelopeOf(b.body());
        List<String> errors = validate(contractJson("tel-envelope.schema.json"), env);
        require(errors.isEmpty(), "uploaded envelope valid: " + errors);
        require(env.get("bundle_id").getAsString().equals(b.header("X-Tel-Bundle")), "X-Tel-Bundle = envelope bundle_id");
        require("session".equals(env.get("kind").getAsString()) && env.get("test").getAsBoolean(), "kind and test marker");
        require(!new String(gzipMembers(b.body()).get(0), StandardCharsets.UTF_8).contains(A), "no account UUID in the envelope");
        JsonArray members = env.getAsJsonArray("members");
        Set<String> names = new HashSet<>();
        members.forEach(m -> names.add(m.getAsJsonObject().get("name").getAsString()));
        require(names.contains("summary.json") && names.contains("ai_calls.jsonl"), "members: " + names);
        String aiCalls = new String(gzipMembers(b.body()).get(1 + indexOf(members, "ai_calls.jsonl")),
                StandardCharsets.UTF_8);
        require(aiCalls.split("\n").length == 1 + 6, "6 ai_calls lines + header");
        require(r.layout().items().isEmpty() && r.layout().sentIndex().size() == 1, "sent/ copy kept");
        require(r.statusView().lastSent() != null && r.statusView().waiting() == 0, "status updated");
        require(r.layout().state().openSession == null && r.layout().spoolSessions().isEmpty(), "marker and spool cleared");

        // Send -> Off: outbox bundles containing it are deleted (Language stays Send, so the session stays open)
        rx.down();
        join(r);
        record(2);
        quit(r);
        require(r.layout().items().size() == 1, "kept while the receiver is down");
        require(set(r, TelemetryCategory.LANGUAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "Language Send");
        require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK, "to Off");
        require(r.layout().items().isEmpty(), "sharing revoked: the outbox bundle is deleted");
        // Off -> Send mid-session: records made while Off are never recorded, kept or sent
        rx.up();
        rx.clear();
        join(r);
        record(3); // made while AI usage is Off
        r.flushNow();
        r.awaitIdle();
        require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "to Send");
        TelemetryRecorder.record(ACCOUNT_A, aiCall(99, "ok")); // recorded while Send
        quit(r);
        Req mid = rx.requests("/v1/bundle").get(0);
        JsonObject menv = envelopeOf(mid.body());
        require(menv.getAsJsonObject("session").get("consent_changed_mid_session").getAsBoolean(), "marked mid-session");
        String lines = new String(gzipMembers(mid.body()).get(1 + indexOf(menv.getAsJsonArray("members"), "ai_calls.jsonl")),
                StandardCharsets.UTF_8);
        require(lines.split("\n").length == 2 && lines.contains("\"seq\":99"), "only records made while Send are sent");
        require(!Files.exists(r.layout().localDir()), "nothing is kept on this computer only");
        // all categories Off: outbox deleted; a local/ folder of the removed lane is swept at the next start
        rx.down();
        join(r);
        record(1);
        quit(r);
        require(!r.layout().items().isEmpty(), "waiting while the receiver is down");
        // fixture: a file the removed "Keep on this computer" lane wrote before this version
        write(r.layout().localDir().resolve(TelemetryIds.acct8(A) + "-old.json.gz"), "{}");
        require(set(r, TelemetryCategory.LANGUAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK
                && set(r, TelemetryCategory.AI_USAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK, "Off");
        require(r.layout().items().isEmpty(), "outbox deleted");
        r.haltForSelfTest();
        TelemetryRuntime next = runtime(game, store, clock);
        require(next.threadStarted() && !Files.exists(next.layout().localDir()), "outbox deleted, local swept at next start");
        require(!next.consent().anyOn(A), "still Off after the sweep");
        next.haltForSelfTest();
    }

    private static int indexOf(JsonArray members, String name) {
        for (int i = 0; i < members.size(); i++) {
            if (name.equals(members.get(i).getAsJsonObject().get("name").getAsString())) {
                return i;
            }
        }
        throw new AssertionError("member missing: " + name);
    }

    /** A killed session (JVM exit mid-session) becomes one {@code recovered} bundle at the next start. */
    private static void recovery(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        set(r, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
        join(r);
        record(4);
        r.flushNow();
        r.awaitIdle();
        String sid = r.layout().state().openSession.get("session_id").getAsString();
        r.haltForSelfTest(); // the JVM dies: spool + marker stay
        require(Files.exists(r.layout().spool(sid).resolve("records.jsonl")), "spool snapshot on disk");
        clock.advance(Duration.ofMinutes(30));
        TelemetryRuntime r2 = runtime(game, store, clock);
        List<OutboxItem> items = r2.layout().items();
        require(items.size() == 1 && OutboxItem.KIND_RECOVERED.equals(items.get(0).kind())
                && items.get(0).sessionId().equals(sid), "one recovered bundle");
        require(r2.layout().state().openSession == null && r2.layout().spoolSessions().isEmpty(),
                "marker cleared only after the outbox item exists");
        r2.runStartPass();
        r2.awaitIdle();
        Req b = rx.requests("/v1/bundle").get(0);
        JsonObject env = envelopeOf(b.body());
        require(validate(contractJson("tel-envelope.schema.json"), env).isEmpty(), "recovered envelope valid");
        require("recovered".equals(env.get("kind").getAsString())
                && "recovered".equals(env.getAsJsonObject("session").get("ended_by").getAsString()), "kind recovered");
        boolean unclean = false;
        for (var e : env.getAsJsonArray("events")) {
            unclean |= "unclean_exit".equals(e.getAsJsonObject().get("event").getAsString());
        }
        require(unclean, "unclean_exit when no crash report was found");
        TelemetryRuntime r3 = runtime(game, store, clock);
        require(r3.layout().items().isEmpty(), "recovered exactly once");
        r2.haltForSelfTest();
        r3.haltForSelfTest();
    }

    /** P17: instance B is in a session while instance A deletes All instances; one account folder. */
    private static void twoInstances(Path dir, StubReceiver rx) {
        Path gameA = dir.resolve("gameA");
        Path gameB = dir.resolve("gameB");
        rx.configure(gameA);
        rx.configure(gameB);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles storeA = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryAccountFiles storeB = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime a = runtime(gameA, storeA, clock);
        TelemetryRuntime b = runtime(gameB, storeB, clock);
        set(a, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        String iidB = b.consent().entry(A).iid;
        // B has an older item waiting (receiver was down)
        rx.down();
        join(b);
        record(2);
        quit(b);
        require(b.layout().items().size() == 1, "B has unsent data");
        rx.up();
        rx.clear();
        join(b); // B is playing
        record(3);
        clock.advance(Duration.ofMinutes(1));
        try {
            TelemetryClientApi.DeletionView v = a.requestDeletion(TelemetryClientApi.DeletionScope.ALL_INSTANCES)
                    .get(30, TimeUnit.SECONDS);
            require(v.state() == TelemetryClientApi.DeletionState.RECEIVED
                    && v.scope() == TelemetryClientApi.DeletionScope.ALL_INSTANCES, "A: B2 after 202: " + v);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        require(storeA.read(A).allInstancesAt() != null, "account-file date written");
        clock.advance(Duration.ofMinutes(1));
        quit(b); // B saves and quits: re-reads the file, discards its session and outbox, turns Off
        for (Req q : rx.requests("/v1/bundle")) {
            require(!iidB.equals(q.header("X-Tel-Instance")), "B sent nothing of the covered opt-in");
        }
        require(!b.consent().anyOn(A) && b.layout().items().isEmpty(), "B is Off with nothing unsent");
        require(b.consent().entry(A).iid == null, "B's iid cleared by the account-file rule");
        // B opts in again after the date: text C first, then kept and sent
        TelemetryClientApi.AccountFileView fv = b.accountFileView();
        require(fv.showReenableNotice() && fv.allInstancesAt() != null, "text C before turning on again: " + fv);
        clock.advance(Duration.ofMinutes(1));
        require(set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "B re-opt-in");
        String newIid = b.consent().entry(A).iid;
        join(b);
        record(1);
        quit(b);
        require(rx.requests("/v1/bundle").stream().anyMatch(q -> newIid.equals(q.header("X-Tel-Instance"))),
                "B's re-opt-in after the date is kept and sent");
        a.haltForSelfTest();
        b.haltForSelfTest();
    }

    /** P18 at runtime: refusals with the right states and folder; Off at start on a read failure; a pending date write. */
    private static void accountFileFailures(Path dir, StubReceiver rx) {
        rx.up();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        // unusable folder -> read failure, refused, text D with the folder
        Path g1 = dir.resolve("g1");
        rx.configure(g1);
        Path notFolder = dir.resolve("not-a-folder");
        write(notFolder, "x");
        TelemetryRuntime r1 = runtime(g1, TelemetryAccountFilesSelfTest.tempStore(notFolder), clock);
        require(set(r1, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.ACCOUNT_FILE_READ_FAILED,
                "turning on refused on a read failure");
        TelemetryClientApi.AccountFileView v1 = r1.accountFileView();
        require(v1.state() == TelemetryClientApi.AccountFileState.READ_FAILED && v1.folder().equals(notFolder), "text D (read): " + v1);
        require(!r1.consent().anyOn(A), "still Off");
        r1.haltForSelfTest();
        // lock held elsewhere -> save failure
        Path g2 = dir.resolve("g2");
        rx.configure(g2);
        Path appdata2 = dir.resolve("appdata2");
        TelemetryAccountFiles store2 = TelemetryAccountFilesSelfTest.tempStore(appdata2);
        TelemetryRuntime r2 = runtime(g2, store2, clock);
        try {
            Files.createDirectories(appdata2);
            try (FileChannel ch = FileChannel.open(appdata2.resolve("account-" + A + ".lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE); FileLock held = ch.lock()) {
                require(set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND)
                        == TelemetryClientApi.SaveResult.ACCOUNT_FILE_SAVE_FAILED, "turning on refused on a save failure");
                require(r2.accountFileView().state() == TelemetryClientApi.AccountFileState.SAVE_FAILED, "text D (save)");
                require(held.isValid(), "lock held");
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        require(set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK,
                "checked again at the next attempt");
        // an opted-in instance turns Off at start on a read failure, and its unsent data is discarded (Q19 default)
        rx.down();
        join(r2);
        record(1);
        quit(r2);
        require(r2.layout().items().size() == 1, "unsent item");
        r2.haltForSelfTest();
        write(appdata2.resolve("account-" + A + ".json"), "{corrupt");
        TelemetryRuntime r3 = runtime(g2, store2, clock);
        require(!r3.consent().anyOn(A) && r3.layout().items().isEmpty(), "Off at start on a read failure, unsent discarded");
        require(r3.accountFileView().state() == TelemetryClientApi.AccountFileState.READ_FAILED, "text D at start");
        r3.haltForSelfTest();
        // an All-instances deletion is still sent when the date can't be saved; the write is retried on replay
        Path g3 = dir.resolve("g3");
        rx.configure(g3);
        Path appdata3 = dir.resolve("appdata3");
        TelemetryAccountFiles store3 = TelemetryAccountFilesSelfTest.tempStore(appdata3);
        TelemetryRuntime r4 = runtime(g3, store3, clock);
        set(r4, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        rx.up();
        rx.clear();
        try (FileChannel ch = FileChannel.open(appdata3.resolve("account-" + A + ".lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); FileLock held = ch.lock()) {
            TelemetryClientApi.DeletionView v = r4.requestDeletion(TelemetryClientApi.DeletionScope.ALL_INSTANCES)
                    .get(60, TimeUnit.SECONDS);
            require(v.state() == TelemetryClientApi.DeletionState.RECEIVED && v.accountFileSaveFailed(),
                    "sent and received; text D (save) beside B2: " + v);
            require(held.isValid() && rx.requests("/v1/deletion").size() == 1, "the request went out anyway");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        require(store3.read(A).allInstancesAt() == null, "date not saved yet");
        r4.haltForSelfTest();
        TelemetryRuntime r5 = runtime(g3, store3, clock);
        require(store3.read(A).allInstancesAt() != null, "the date write is retried on replay");
        require(r5.deletion().notes().isEmpty(), "note removed once the date is saved");
        for (Req q : rx.requests()) {
            String all = new String(q.body(), StandardCharsets.UTF_8) + q.headers();
            require(!all.contains("all_instances_at") && !all.contains(appdata3.toString()), "the account file is never sent");
        }
        r5.haltForSelfTest();
    }

    /** Without Player2NPC every category counts as Off (no session, no bundle), but a pending note is replayed (5.2). */
    private static void uiAbsent(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        join(r);
        record(2);
        quit(r); // one item waits (receiver down)
        r.haltForSelfTest();
        rx.up();
        rx.clear();
        FakeEnv env = new FakeEnv(game, ACCOUNT_A, store, clock);
        env.uiPresent = false;
        TelemetryRuntime noUi = new TelemetryRuntime(env);
        noUi.start();
        noUi.onJoin("singleplayer", "en_us", null);
        record(3);
        noUi.onQuit("save_quit");
        require(!noUi.threadStarted() && !TelemetryRecorder.isArmed() && rx.requests().isEmpty(),
                "no UI: nothing recorded or sent");
        require(noUi.layout().items().size() == 1, "no UI: waiting data is kept, not sent");
        noUi.haltForSelfTest();
        // a note pressed earlier is still replayed without the UI
        TelemetryRuntime withUi = runtime(game, store, clock);
        rx.down();
        try {
            withUi.requestDeletion(TelemetryClientApi.DeletionScope.THIS_INSTANCE).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        withUi.haltForSelfTest();
        rx.up();
        rx.clear();
        TelemetryRuntime noUi2 = new TelemetryRuntime(env);
        noUi2.start();
        noUi2.runStartPass();
        noUi2.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 1 && rx.requests("/v1/bundle").isEmpty(),
                "no UI: the deletion note is replayed, no bundle is sent");
        require(noUi2.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED, "received");
        noUi2.haltForSelfTest();
    }
}
