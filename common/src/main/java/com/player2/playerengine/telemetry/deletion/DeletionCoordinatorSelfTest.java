package com.player2.playerengine.telemetry.deletion;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.TelemetryClientApi;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Answer;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.aiCall;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;

/**
 * P10 (deletion button, both choices) and P15 (a crash between each deletion step), driven through the runtime with
 * a local stub receiver: the note is written first; the account's telemetry-only files go; every category Off and
 * the {@code iid} cleared; the body's scope/iids; PENDING (B3) until {@code 202}, then RECEIVED; re-sent at each
 * start and each world exit, never otherwise; no bundle of the account while the note is unconfirmed, even after a
 * re-opt-in; All instances writes the account-file date; an instance that never sent still sends {@code iids: []};
 * every crash point ends confirmed with the same {@code request_id}, wiped and Off, and a re-opt-in made after step 3
 * is never wiped by a replay.
 */
public final class DeletionCoordinatorSelfTest {
    static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";

    /** Thrown by the step hook to stop the deletion as a JVM exit would. */
    static final class SimulatedCrash extends RuntimeException {
        SimulatedCrash(String step) {
            super("simulated crash after " + step, null, false, false);
        }
    }

    private DeletionCoordinatorSelfTest() {
    }

    public static void run() {
        Path root = tempDir("deletion");
        try (StubReceiver rx = new StubReceiver()) {
            thisInstance(root.resolve("p10a"), rx);
            allInstancesWithReOptIn(root.resolve("p10b"), rx);
            neverSent(root.resolve("p10c"), rx);
            for (DeletionCoordinator.Step step : DeletionCoordinator.Step.values()) {
                crashAfter(root.resolve("p15-" + step.name().toLowerCase()), rx, step);
            }
            crashAfterSendBeforeAnswer(root.resolve("p15-lost-answer"), rx);
            reOptInSurvivesReplay(root.resolve("p15-reoptin"), rx);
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

    static void on(TelemetryRuntime r, TelemetryCategory c, TelemetryMode m) {
        try {
            TelemetryClientApi.SaveResult s = r.setChoice(c, m, 1).get(30, TimeUnit.SECONDS);
            require(s == TelemetryClientApi.SaveResult.OK, "setChoice " + c + "=" + m + ": " + s);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void session(TelemetryRuntime r, int calls) {
        r.onJoin("singleplayer", "en_us", null);
        r.awaitIdle();
        for (int i = 0; i < calls; i++) {
            TelemetryRecorder.record(ACCOUNT_A, aiCall(i, i == 0 ? "timeout" : "ok"));
        }
        r.flushNow();
        r.onQuit("save_quit");
        r.awaitIdle();
    }

    static TelemetryClientApi.DeletionView delete(TelemetryRuntime r, TelemetryClientApi.DeletionScope scope) {
        try {
            return r.requestDeletion(scope).get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void thisInstance(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        String iid = r.consent().entry(A).iid;
        session(r, 3); // sent -> sent/ copy
        rx.down();
        clock.advance(Duration.ofMinutes(1));
        session(r, 2); // stays in the outbox
        require(!r.layout().items().isEmpty() && !r.layout().sentIndex().isEmpty(), "account has outbox and sent data");
        // fixture: a local/ file of the removed "Keep on this computer" lane that a failed start-up sweep left behind
        Path residue = LocalTelemetryWiperSelfTest.legacyLocal(r.layout(), A, "residue");
        com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write(residue, "{}");
        try {
            require(r.exportReadableCopy().get(30, TimeUnit.SECONDS).ok(), "export");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        String otherSpool = LocalTelemetryWiperSelfTest.seed(r.layout(), LocalTelemetryWiperSelfTest.B, clock.instant());
        rx.clear();
        TelemetryClientApi.DeletionView v = delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
        require(v.state() == TelemetryClientApi.DeletionState.PENDING
                && v.scope() == TelemetryClientApi.DeletionScope.THIS_INSTANCE, "B3 while not received: " + v);
        List<Req> dels = rx.requests("/v1/deletion");
        require(dels.size() == 1, "exactly one attempt at the press");
        JsonObject body = dels.get(0).json();
        require("instance".equals(body.get("scope").getAsString()) && body.getAsJsonArray("iids").size() == 1
                && iid.equals(body.getAsJsonArray("iids").get(0).getAsString()), "This-instance body: " + body);
        require(A.equals(dels.get(0).header("X-Tel-Account")), "account in the header only");
        require(r.layout().items().stream().noneMatch(i -> i.account().equals(A)), "A's outbox wiped");
        require(!Files.exists(residue), "A's residual local/ file wiped");
        require(r.layout().sentIndex().stream().noneMatch(l -> A.equals(l.get("account").getAsString())), "A's sent wiped");
        require(r.layout().items().stream().anyMatch(i -> i.account().equals(LocalTelemetryWiperSelfTest.B))
                && Files.exists(r.layout().spool(otherSpool)), "the other account untouched");
        require(!r.consent().anyOn(A) && r.consent().entry(A).iid == null, "every category Off and iid cleared");
        require(DeletionNote.loadAll(r.layout().deletionDir()).size() == 1, "note kept until 202");
        // world exit replays; nothing otherwise
        r.onJoin("singleplayer", "en_us", null);
        r.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 1, "no attempt while playing");
        r.onQuit("save_quit");
        r.awaitIdle();
        require(rx.requests("/v1/deletion").size() == 2, "replayed at world exit");
        // next start with the receiver up: received -> B1
        r.haltForSelfTest();
        rx.up();
        TelemetryRuntime r2 = runtime(game, store, clock);
        r2.runStartPass();
        r2.awaitIdle();
        Set<String> ids = new HashSet<>();
        rx.requests("/v1/deletion").forEach(q -> ids.add(q.json().get("request_id").getAsString()));
        require(rx.requests("/v1/deletion").size() == 3 && ids.size() == 1, "replayed at start, same request_id");
        TelemetryClientApi.DeletionView after = r2.deletion().view(A);
        require(after.state() == TelemetryClientApi.DeletionState.RECEIVED
                && after.scope() == TelemetryClientApi.DeletionScope.THIS_INSTANCE, "B1 after 202: " + after);
        require(DeletionNote.loadAll(r2.layout().deletionDir()).isEmpty(), "note deleted on 202");
        require(r2.consent().entry(A).lastDeletion != null, "last_deletion recorded");
        r2.haltForSelfTest();
    }

    private static void allInstancesWithReOptIn(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        rx.down();
        clock.advance(Duration.ofMinutes(1));
        rx.clear();
        TelemetryClientApi.DeletionView v = delete(r, TelemetryClientApi.DeletionScope.ALL_INSTANCES);
        require(v.state() == TelemetryClientApi.DeletionState.PENDING && !v.accountFileSaveFailed(), "B3: " + v);
        JsonObject body = rx.requests("/v1/deletion").get(0).json();
        require("account".equals(body.get("scope").getAsString()) && body.getAsJsonArray("iids").isEmpty(),
                "All-instances body with iids []");
        require(clock.instant().equals(store.read(A).allInstancesAt()), "account-file date written");
        // re-opt-in while the note is unconfirmed: allowed, its data waits
        clock.advance(Duration.ofMinutes(1));
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        session(r, 2);
        require(rx.requests("/v1/bundle").isEmpty(), "no bundle of the account while the note is unconfirmed");
        require(!r.layout().items().isEmpty(), "re-opt-in data waits in the outbox");
        rx.up();
        r.runStartPass();
        r.awaitIdle();
        List<Req> all = rx.requests();
        require(rx.requests("/v1/deletion").size() == 3 && rx.requests("/v1/bundle").size() == 1,
                "press + world exit + start pass, then one bundle: " + all.size());
        require(all.get(all.size() - 1).path().equals("/v1/bundle"), "the bundle goes only after the deletion is received");
        require(r.layout().items().isEmpty(), "re-opt-in data kept and sent after receipt");
        r.haltForSelfTest();
    }

    private static void neverSent(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        require(r.consent().entry(A).iid == null, "never turned on: no iid");
        rx.clear();
        TelemetryClientApi.DeletionView v = delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
        require(v.state() == TelemetryClientApi.DeletionState.RECEIVED, "received: " + v);
        require(rx.requests("/v1/deletion").get(0).json().getAsJsonArray("iids").isEmpty(), "never-sent: iids []");
        r.haltForSelfTest();
    }

    private static void crashAfter(Path dir, StubReceiver rx, DeletionCoordinator.Step crashStep) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        rx.down();
        session(r, 2);
        require(!r.layout().items().isEmpty(), "data to wipe");
        rx.up();
        rx.clear();
        boolean[] noteSeenAtWipe = {false};
        DeletionCoordinator.installStepHookForSelfTest(r.deletion(), (step, note) -> {
            if (step == DeletionCoordinator.Step.WIPED) {
                noteSeenAtWipe[0] = Files.exists(DeletionNote.file(r.layout().deletionDir(), note.requestId()));
            }
            if (step == crashStep) {
                throw new SimulatedCrash(step.name());
            }
        });
        delete(r, TelemetryClientApi.DeletionScope.ALL_INSTANCES);
        r.haltForSelfTest();
        if (crashStep != DeletionCoordinator.Step.NOTE_WRITTEN) {
            require(noteSeenAtWipe[0], "no wipe without a note on disk (" + crashStep + ")");
        }
        TelemetryRuntime r2 = runtime(game, store, clock);
        r2.runStartPass();
        r2.awaitIdle();
        Set<String> ids = new HashSet<>();
        rx.requests("/v1/deletion").forEach(q -> ids.add(q.json().get("request_id").getAsString()));
        require(ids.size() == 1 && !rx.requests("/v1/deletion").isEmpty(), "same request_id (" + crashStep + ")");
        require(r2.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED, "confirmed (" + crashStep + ")");
        require(r2.layout().items().isEmpty() && !r2.consent().anyOn(A), "wiped and Off (" + crashStep + ")");
        require(store.read(A).allInstancesAt() != null, "account-file date (" + crashStep + ")");
        require(rx.requests("/v1/bundle").isEmpty(), "no bundle of the wiped data was ever sent (" + crashStep + ")");
        r2.haltForSelfTest();
    }

    private static void crashAfterSendBeforeAnswer(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        rx.clear();
        rx.answer(q -> new Answer(504, "", java.util.Map.of())); // the receiver got it; the answer is lost
        delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
        r.haltForSelfTest();
        rx.up();
        TelemetryRuntime r2 = runtime(game, store, clock);
        r2.runStartPass();
        r2.awaitIdle();
        Set<String> ids = new HashSet<>();
        rx.requests("/v1/deletion").forEach(q -> ids.add(q.json().get("request_id").getAsString()));
        require(rx.requests("/v1/deletion").size() == 2 && ids.size() == 1, "re-sent with the same request_id");
        require(r2.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED, "confirmed after the lost answer");
        r2.haltForSelfTest();
    }

    private static void reOptInSurvivesReplay(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        rx.clear();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
        TelemetryAccountFiles store = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime r = runtime(game, store, clock);
        on(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        DeletionCoordinator.installStepHookForSelfTest(r.deletion(), (step, note) -> {
            if (step == DeletionCoordinator.Step.LOCAL_DONE) {
                throw new SimulatedCrash(step.name());
            }
        });
        delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
        r.haltForSelfTest();
        clock.advance(Duration.ofMinutes(5));
        TelemetryRuntime r2 = runtime(game, store, clock);
        on(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND); // re-opt-in after step 3
        session(r2, 2);
        int waiting = r2.layout().items().size();
        require(waiting == 1, "re-opt-in data waits behind the unconfirmed note");
        r2.haltForSelfTest();
        TelemetryRuntime r3 = runtime(game, store, clock); // replay at start
        r3.runStartPass();
        r3.awaitIdle();
        require(r3.consent().anyOn(A) && r3.layout().items().size() == 1, "a replay never wipes a later re-opt-in");
        rx.up();
        r3.runStartPass();
        r3.awaitIdle();
        require(r3.layout().items().isEmpty() && rx.requests("/v1/bundle").size() == 1, "sent after the receipt");
        r3.haltForSelfTest();
    }
}
