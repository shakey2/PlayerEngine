package com.player2.playerengine.telemetry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticRunRegistry.DegradationLevel;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.collect.DiagnosticsRuntimeSelfTest;
import com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.record.SessionAggregator;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetrySessionSink;
import com.player2.playerengine.telemetry.record.TelemetryTranslationProbe;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;
import com.player2.playerengine.telemetry.upload.TelemetryHttpSelfTest;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.aiCall;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.contractJson;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.envelopeOf;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.validate;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.join;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.quit;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.record;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.runtime;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.set;

/**
 * The ZAR-641 runtime review findings and the ZAR-643 items, each on the real production path (TelemetryRuntime,
 * collectors, uploader, outbox, deletion) with the loopback stub receiver and fault injection for failed writes and
 * deletes ({@link TelemetryFaults}); disk state is checked after restarts and after re-opt-in. One line per finding;
 * independent findings keep running after a failure, and the part fails at the end listing every failure.
 */
public final class TelemetryRevisionSelfTest {
    private static final String A = ACCOUNT_A.toString();
    private static final UUID BOT = UUID.fromString("0f8e5a3c-1b2d-4c6e-9a7b-3d5f7e9a1c2b");

    private TelemetryRevisionSelfTest() {
    }

    public static void run() {
        Path root = tempDir("revision");
        Map<String, Runnable> parts = new LinkedHashMap<>();
        try (StubReceiver rx = new StubReceiver()) {
            parts.put("T05 T11 T15 + ZAR-643 transport (TelemetryHttpSelfTest)", TelemetryHttpSelfTest::run);
            parts.put("T01 T10 T16 diagnostics (DiagnosticsRuntimeSelfTest)", DiagnosticsRuntimeSelfTest::run);
            parts.put("T02 rapidRevocationWithoutDrain", () -> rapidRevocationWithoutDrain(root.resolve("t02"), rx));
            parts.put("T03 wipeDeleteFailureThenReOptIn", () -> wipeDeleteFailureThenReOptIn(root.resolve("t03"), rx));
            parts.put("T04 noteRewriteFaults", () -> noteRewriteFaults(root.resolve("t04"), rx));
            parts.put("T06 movedFolderRotatesIid", () -> movedFolderRotatesIid(root.resolve("t06"), rx));
            parts.put("T07 accountFileReadFailureLive", () -> accountFileReadFailureLive(root.resolve("t07"), rx));
            parts.put("T08 localAndMixedRecovery", () -> localAndMixedRecovery(root.resolve("t08"), rx));
            parts.put("T09 failedFinalisationKeepsOwnership", () -> failedFinalisationKeepsOwnership(root.resolve("t09"), rx));
            parts.put("T11 fullLockedOutboxKeepsSession", () -> fullLockedOutboxKeepsSession(root.resolve("t11"), rx));
            parts.put("T12 noClientThreadIo", () -> noClientThreadIo(root.resolve("t12"), rx));
            parts.put("T13 taskOutcomeProducers", TelemetryRevisionSelfTest::taskOutcomeProducers);
            parts.put("T14 languageStateWired", () -> languageStateWired(root.resolve("t14"), rx));
            parts.put("ZAR-643 serverKindFollowsLan", () -> serverKindFollowsLan(root.resolve("lan"), rx));
            List<String> failures = new ArrayList<>();
            for (Map.Entry<String, Runnable> p : parts.entrySet()) {
                long start = System.nanoTime();
                String result = "PASS";
                try {
                    p.getValue().run();
                } catch (Throwable t) {
                    result = "FAIL";
                    failures.add(p.getKey() + ": " + t);
                    t.printStackTrace(System.out);
                } finally {
                    TelemetryFaults.clearForSelfTest();
                    TelemetryRecorder.disarm();
                }
                TelemetrySelfTestSupport.metric(String.format("revision %-56s %s %d ms", p.getKey(), result,
                        (System.nanoTime() - start) / 1_000_000L));
            }
            if (!failures.isEmpty()) {
                throw new AssertionError("revision self-tests failed (" + failures.size() + "): "
                        + String.join(" | ", failures));
            }
        } finally {
            TelemetryFaults.clearForSelfTest();
            TelemetryRecorder.disarm();
            deleteTree(root);
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static TestClock clock() {
        return new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
    }

    private static TelemetryAccountFiles store(Path dir) {
        return TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
    }

    private static void faults(TelemetryFaults.Plan plan) {
        TelemetryFaults.installForSelfTest(plan);
    }

    private static TelemetryClientApi.DeletionView delete(TelemetryRuntime r, TelemetryClientApi.DeletionScope scope) {
        try {
            return r.requestDeletion(scope).get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static boolean flag(TelemetryRuntime r, String key) {
        return Boolean.TRUE.equals(r.debugStateForSelfTest().get(key));
    }

    /** Every member of a bundle body, decompressed and joined. */
    private static String bodyText(byte[] body) {
        StringBuilder b = new StringBuilder();
        for (byte[] m : gzipMembers(body)) {
            byte[] plain = m.length > 1 && (m[0] & 0xff) == 0x1f && (m[1] & 0xff) == 0x8b ? BundleWriter.inflate(m, 64 << 20) : m;
            b.append(new String(plain, StandardCharsets.UTF_8)).append('\n');
        }
        return b.toString();
    }

    private static String member(byte[] body, String name) {
        JsonArray members = envelopeOf(body).getAsJsonArray("members");
        for (int i = 0; i < members.size(); i++) {
            if (name.equals(members.get(i).getAsJsonObject().get("name").getAsString())) {
                return new String(gzipMembers(body).get(1 + i), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String localText(TelemetryRuntime r) {
        StringBuilder b = new StringBuilder();
        for (Path p : r.layout().localFiles(A)) {
            try {
                b.append(new String(BundleWriter.inflate(Files.readAllBytes(p), 64 << 20), StandardCharsets.UTF_8)).append('\n');
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
        return b.toString();
    }

    private static String fileText(Path p) {
        try {
            return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void copyTree(Path from, Path to) {
        try (var walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static TelemetryRecord taskOutcome(String type) {
        return new TaskOutcomeRecord(Instant.parse("2026-11-22T10:00:00.000Z"), 1, type, "error", null, 3, List.of());
    }

    // ---- T02 ----------------------------------------------------------------------------------------------------

    /** Send -> Off -> Send (and Local -> Off -> Local) before any drain: the revoked queued record is never admitted. */
    static void rapidRevocationWithoutDrain(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TestClock clock = clock();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND); // another category stays on
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            TelemetryRecorder.record(ACCOUNT_A, aiCall(1, "ok")); // queued under the old generation, not drained
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK, "Off");
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "Send again");
            TelemetryRecorder.record(ACCOUNT_A, aiCall(2, "ok"));
            quit(r);
            String lines = member(rx.requests("/v1/bundle").get(0).body(), "ai_calls.jsonl");
            require(lines.contains("\"seq\":2") && !lines.contains("\"seq\":1"), "the revoked record is not sent: " + lines);
            // Local -> Off -> Local
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL) == TelemetryClientApi.SaveResult.OK, "Local");
            join(r);
            TelemetryRecorder.record(ACCOUNT_A, aiCall(3, "ok"));
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.OFF);
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL);
            TelemetryRecorder.record(ACCOUNT_A, aiCall(4, "ok"));
            quit(r);
            String local = localText(r);
            require(local.contains("\"seq\":4") && !local.contains("\"seq\":3"), "an Off discards the queued Local record");
        } finally {
            r.haltForSelfTest();
        }
        // a persisted snapshot that survived a revocation (its rewrite failed) is never recovered
        Path game2 = dir.resolve("game2");
        rx.configure(game2);
        rx.clear();
        TelemetryRuntime r1 = runtime(game2, store(dir.resolve("b")), clock);
        TelemetryRuntime r2 = null;
        try {
            set(r1, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND);
            set(r1, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r1);
            TelemetryRecorder.record(ACCOUNT_A, aiCall(7, "ok"));
            r1.flushNow();
            r1.awaitIdle();
            String sid = r1.layout().state().openSession.get("session_id").getAsString();
            Path records = r1.layout().spool(sid).resolve("records.jsonl");
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.equals(records);
                }
            });
            set(r1, TelemetryCategory.AI_USAGE, TelemetryMode.OFF);
            set(r1, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            require(fileText(records).contains("\"seq\":7"), "the stale snapshot is still on disk");
            r1.haltForSelfTest(); // crash before the next snapshot
            TelemetryFaults.clearForSelfTest();
            r2 = runtime(game2, store(dir.resolve("b")), clock);
            r2.runStartPass();
            r2.awaitIdle();
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1 && "recovered".equals(envelopeOf(bundles.get(0).body()).get("kind").getAsString()),
                    "one recovered bundle");
            require(!bodyText(bundles.get(0).body()).contains("\"seq\":7"), "the revoked generation is never recovered");
        } finally {
            r1.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
        }
    }

    // ---- T03 ----------------------------------------------------------------------------------------------------

    static void wipeDeleteFailureThenReOptIn(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TestClock clock = clock();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            String iid1 = r.consent().entry(A).iid;
            rx.down();
            join(r);
            record(2);
            quit(r);
            OutboxItem old = r.layout().items().get(0);
            rx.up();
            rx.clear();
            Path outbox = r.layout().outboxDir();
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failDelete(Path target) {
                    return target.startsWith(outbox); // the never-sent pair is locked
                }
            });
            TelemetryClientApi.DeletionView v = delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
            require(v.state() == TelemetryClientApi.DeletionState.PENDING, "B3 while the local wipe is unfinished: " + v);
            require(rx.requests("/v1/deletion").isEmpty(), "the request waits for a verified local wipe");
            List<DeletionNote> notes = DeletionNote.loadAll(r.layout().deletionDir());
            require(notes.size() == 1 && notes.get(0).localDoneAt() == null, "the note keeps the local obligation");
            require(Files.exists(r.layout().meta(old)) && !r.consent().anyOn(A), "the locked item survived; usage data is Off");
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.WRITE_FAILED,
                    "turning on again is refused while the wipe is unverified");
            TelemetryFaults.clearForSelfTest();
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK,
                    "allowed once the wipe completed");
            require(!Files.exists(r.layout().meta(old)) && !Files.exists(r.layout().body(old)), "the old item is wiped");
            String iid2 = r.consent().entry(A).iid;
            require(iid2 != null && !iid2.equals(iid1), "a new generation and iid");
            clock.advance(Duration.ofMinutes(1));
            join(r);
            record(1);
            quit(r); // the quit pass sends the deletion first, then the new data
            require(r.deletion().notes().isEmpty() && rx.requests("/v1/deletion").size() == 1, "deletion sent and received");
            List<Req> bundles = rx.requests("/v1/bundle");
            require(!bundles.isEmpty(), "new data sent after the receipt");
            for (Req q : bundles) {
                require(iid2.equals(q.header("X-Tel-Instance")) && !old.bundleId().equals(q.header("X-Tel-Bundle")),
                        "never-sent data of the deleted generation never uploads");
            }
            // the admission gate: an item of a deleted identity that survived anyhow is never uploaded
            OutboxItem foreign = new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), A, iid1, "session", 0,
                    null, clock.instant(), null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
            require(r.layout().add(foreign, BundleWriter.gzip("{}".getBytes(StandardCharsets.UTF_8)), clock.instant()).stored(),
                    "planted");
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty() && r.layout().items().isEmpty(), "an old-iid item never uploads");
        } finally {
            r.haltForSelfTest();
        }
    }

    // ---- T04 ----------------------------------------------------------------------------------------------------

    static void noteRewriteFaults(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        TelemetryRuntime r2 = null;
        TelemetryRuntime r3 = null;
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            Path del = r.layout().deletionDir();
            AtomicInteger noteWrites = new AtomicInteger();
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(del) && noteWrites.incrementAndGet() >= 2; // the first save works
                }
            });
            TelemetryClientApi.DeletionView v = delete(r, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
            require(v.state() == TelemetryClientApi.DeletionState.PENDING && rx.requests("/v1/deletion").isEmpty(),
                    "local_done could not be saved: nothing sent: " + v);
            List<DeletionNote> notes = DeletionNote.loadAll(del);
            require(notes.size() == 1 && notes.get(0).localDoneAt() == null, "the note on disk keeps the earlier phase");
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.WRITE_FAILED,
                    "re-enabling needs a durable local completion");
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
            r2 = runtime(game, store, clock); // replay: local steps finish and are saved
            require(DeletionNote.loadAll(del).get(0).localDoneAt() != null, "local completion saved at the replay");
            r2.runStartPass();
            r2.awaitIdle();
            require(DeletionNote.loadAll(del).isEmpty() && rx.requests("/v1/deletion").size() == 1
                    && r2.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED, "received after the replay");
            require(set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "re-opt-in");
            clock.advance(Duration.ofMinutes(1));
            join(r2);
            record(1);
            quit(r2);
            r2.haltForSelfTest();
            r3 = runtime(game, store, clock);
            require(r3.consent().anyOn(A) && r3.consent().entry(A).iid != null, "a restart never wipes the newer consent");
            // a receipt that cannot be saved is not shown and is asked again
            rx.down();
            delete(r3, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(del);
                }
            });
            rx.up();
            rx.clear();
            r3.runStartPass();
            r3.awaitIdle();
            require(rx.requests("/v1/deletion").size() == 1
                    && r3.deletion().view(A).state() == TelemetryClientApi.DeletionState.PENDING,
                    "the 202 arrived but could not be saved: still B3");
            TelemetryFaults.clearForSelfTest();
            r3.runStartPass();
            r3.awaitIdle();
            List<Req> dels = rx.requests("/v1/deletion");
            require(dels.size() == 2 && dels.get(0).json().get("request_id").equals(dels.get(1).json().get("request_id"))
                    && r3.deletion().view(A).state() == TelemetryClientApi.DeletionState.RECEIVED,
                    "asked again with the same request_id, then received");
        } finally {
            r.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
            if (r3 != null) {
                r3.haltForSelfTest();
            }
        }
    }

    // ---- T06 ----------------------------------------------------------------------------------------------------

    static void movedFolderRotatesIid(Path dir, StubReceiver rx) {
        Path gameA = dir.resolve("gameA");
        rx.configure(gameA);
        rx.up();
        rx.clear();
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime a = runtime(gameA, store, clock);
        set(a, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        String iid1 = a.consent().entry(A).iid;
        join(a);
        record(1);
        quit(a);
        a.haltForSelfTest();
        Path gameB = dir.resolve("gameB");
        copyTree(gameA, gameB);
        TelemetryRuntime b = runtime(gameB, store, clock);
        TelemetryRuntime c = null;
        try {
            require(b.consent().entry(A).iid == null && b.consent().entry(A).priorIids.contains(iid1),
                    "a moved copy moves its iid to prior_iids");
            rx.clear();
            clock.advance(Duration.ofMinutes(1));
            join(b); // an ordinary session; no settings touched
            record(1);
            quit(b);
            List<Req> bundles = rx.requests("/v1/bundle");
            String iid2 = b.consent().entry(A).iid;
            require(bundles.size() == 1 && iid2 != null && !iid2.equals(iid1)
                    && iid2.equals(bundles.get(0).header("X-Tel-Instance")), "sent under a new iid: " + bundles.size());
            require(b.consent().entry(A).priorIids.contains(iid1), "the earlier iid stays listed");
            JsonObject file = JsonParser.parseString(fileText(gameB.resolve("playerengine/telemetry_consent.json")))
                    .getAsJsonObject();
            require(TelemetryIds.instanceCheck(gameB).equals(file.get("instance_check").getAsString())
                    && iid2.equals(file.getAsJsonObject("accounts").getAsJsonObject(A).get("iid").getAsString()),
                    "the new iid and instance_check are saved");
            b.haltForSelfTest();
            // a copy whose new iid cannot be saved: a visible, retryable finalisation failure
            Path gameC = dir.resolve("gameC");
            copyTree(gameA, gameC);
            c = runtime(gameC, store, clock);
            rx.clear();
            join(c);
            record(1);
            Path consentC = gameC.resolve("playerengine/telemetry_consent.json");
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.equals(consentC);
                }
            });
            quit(c);
            require(rx.requests("/v1/bundle").isEmpty() && flag(c, "pending_close") && c.statusView().consentWriteFailed()
                    && c.layout().state().openSession != null, "not sent, kept, and shown as a settings write failure");
            TelemetryFaults.clearForSelfTest();
            c.runStartPass();
            c.awaitIdle();
            String iid3 = c.consent().entry(A).iid;
            require(iid3 != null && !iid3.equals(iid1) && rx.requests("/v1/bundle").size() == 1
                    && iid3.equals(rx.requests("/v1/bundle").get(0).header("X-Tel-Instance"))
                    && !flag(c, "pending_close"), "retried and sent under the copy's own new iid");
        } finally {
            b.haltForSelfTest();
            if (c != null) {
                c.haltForSelfTest();
            }
        }
    }

    // ---- T07 ----------------------------------------------------------------------------------------------------

    static void accountFileReadFailureLive(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = clock();
        Path appdata = dir.resolve("appdata");
        TelemetryRuntime r = runtime(game, TelemetryAccountFilesSelfTest.tempStore(appdata), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(1);
            quit(r); // one unsent item waits
            join(r);
            record(2);
            r.flushNow();
            r.awaitIdle();
            require(r.layout().items().size() == 1 && flag(r, "session_open"), "a session is open, an item waits");
            write(appdata.resolve("account-" + A + ".json"), "{corrupt");
            r.refreshAccountFile(); // the Telemetry tab opened
            r.awaitIdle();
            require(!r.consent().anyOn(A) && !TelemetryRecorder.isArmed() && !flag(r, "session_open"),
                    "Off at once: recorder disarmed, session discarded");
            require(r.layout().items().isEmpty() && r.layout().spoolSessions().isEmpty()
                    && r.layout().state().openSession == null, "unsent data discarded (Q19)");
            require(r.accountFileView().state() == TelemetryClientApi.AccountFileState.READ_FAILED, "text D");
        } finally {
            r.haltForSelfTest();
        }
        // adding a category while another is on, and Local -> Send, both read the file first
        for (TelemetryCategory added : new TelemetryCategory[] {TelemetryCategory.FEATURE_OUTCOMES, TelemetryCategory.AI_USAGE}) {
            Path d2 = dir.resolve("enable-" + added.key());
            Path g2 = d2.resolve("game");
            rx.configure(g2);
            Path app2 = d2.resolve("appdata");
            TelemetryRuntime r2 = runtime(g2, TelemetryAccountFilesSelfTest.tempStore(app2), clock);
            try {
                set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL);
                write(app2.resolve("account-" + A + ".json"), "{corrupt");
                TelemetryMode to = added == TelemetryCategory.AI_USAGE ? TelemetryMode.SEND : TelemetryMode.LOCAL;
                require(set(r2, added, to) == TelemetryClientApi.SaveResult.ACCOUNT_FILE_READ_FAILED,
                        "refused with text D: " + added + "=" + to);
                require(!r2.consent().anyOn(A), "and every category is Off");
            } finally {
                r2.haltForSelfTest();
            }
        }
    }

    // ---- T08 ----------------------------------------------------------------------------------------------------

    static void localAndMixedRecovery(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        // Local only, killed: the next start commits the local artifact before clearing the marker
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        set(r, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL);
        join(r);
        record(3);
        r.flushNow();
        r.awaitIdle();
        r.haltForSelfTest();
        require(r.layout().localFiles(A).isEmpty(), "nothing local before the recovery");
        TelemetryRuntime r2 = runtime(game, store, clock);
        try {
            String local = localText(r2);
            require(r2.layout().localFiles(A).size() == 1 && local.contains("\"seq\":0") && local.contains("\"seq\":2"),
                    "the Local records were recovered locally");
            require(r2.layout().state().openSession == null && r2.layout().spoolSessions().isEmpty(), "then cleared");
            require(rx.requests("/v1/bundle").isEmpty(), "nothing local is ever sent");
        } finally {
            r2.haltForSelfTest();
        }
        // mixed modes, and a failed write of the recovered local artifact
        Path gm = dir.resolve("mixed");
        rx.configure(gm);
        rx.clear();
        TelemetryAccountFiles storeM = store(dir.resolve("m"));
        TelemetryRuntime m = runtime(gm, storeM, clock);
        set(m, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        set(m, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.LOCAL);
        join(m);
        record(2);
        TelemetryRecorder.record(ACCOUNT_A, taskOutcome("MineOreTask"));
        m.flushNow();
        m.awaitIdle();
        String sid = m.layout().state().openSession.get("session_id").getAsString();
        m.haltForSelfTest();
        Path localDir = m.layout().localDir();
        faults(new TelemetryFaults.Plan() {
            @Override
            public boolean failWrite(Path target) {
                return target.startsWith(localDir);
            }
        });
        TelemetryRuntime m2 = runtime(gm, storeM, clock);
        TelemetryRuntime m3 = null;
        try {
            require(m2.layout().state().openSession != null && Files.exists(m2.layout().spool(sid))
                    && m2.layout().localFiles(A).isEmpty(), "a failed local write keeps the marker and the spool");
            require(m2.layout().items().size() == 1, "the Send part is stored once");
            m2.haltForSelfTest();
            TelemetryFaults.clearForSelfTest();
            m3 = runtime(gm, storeM, clock);
            require(m3.layout().items().size() == 1, "no second bundle at the retry");
            require(localText(m3).contains("task_outcome") && m3.layout().state().openSession == null
                    && m3.layout().spoolSessions().isEmpty(), "the Local part committed, then the marker cleared");
            m3.runStartPass();
            m3.awaitIdle();
            String sent = bodyText(rx.requests("/v1/bundle").get(0).body());
            require(sent.contains("\"seq\":1") && !sent.contains("task_outcome"), "Send part sent; Local part never");
        } finally {
            m2.haltForSelfTest();
            if (m3 != null) {
                m3.haltForSelfTest();
            }
        }
    }

    // ---- T09 ----------------------------------------------------------------------------------------------------

    static void failedFinalisationKeepsOwnership(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        TelemetryRuntime r2 = null;
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(2);
            String sid1 = r.layout().state().openSession.get("session_id").getAsString();
            Path outbox = r.layout().outboxDir();
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(outbox); // full or failing disk
                }
            });
            quit(r);
            require(flag(r, "pending_close") && sid1.equals(r.layout().state().openSession.get("session_id").getAsString())
                    && Files.exists(r.layout().spool(sid1)), "a failed quit keeps its marker, spool and ownership");
            join(r); // a second world in the same JVM
            require(!flag(r, "session_open") && sid1.equals(r.layout().state().openSession.get("session_id").getAsString()),
                    "the second join cannot overwrite the pending session");
            r.onQuit("save_quit");
            r.awaitIdle();
            TelemetryFaults.clearForSelfTest();
            join(r); // the pending close commits first, then the new session opens
            require(flag(r, "session_open") && !flag(r, "pending_close"), "committed, then opened");
            record(1);
            clock.advance(Duration.ofMinutes(1));
            quit(r);
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 2 && sid1.equals(envelopeOf(bundles.get(0).body()).get("session_id").getAsString()),
                    "both sessions sent, the first one once");
            // failed quit, then the JVM exits: the next start recovers it, marked as a clean close
            rx.clear();
            join(r);
            record(1);
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(outbox);
                }
            });
            quit(r);
            r.haltForSelfTest();
            TelemetryFaults.clearForSelfTest();
            r2 = runtime(game, store, clock);
            r2.runStartPass();
            r2.awaitIdle();
            List<Req> rec = rx.requests("/v1/bundle");
            require(rec.size() == 1 && "recovered".equals(envelopeOf(rec.get(0).body()).get("kind").getAsString()),
                    "recovered at the next start");
            require(!envelopeOf(rec.get(0).body()).toString().contains("unclean_exit"), "a clean close is not an unclean exit");
            r2.haltForSelfTest();
        } finally {
            r.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
        }
        // a failed Local save keeps the session too
        Path gl = dir.resolve("local");
        rx.configure(gl);
        TelemetryRuntime l = runtime(gl, store(dir.resolve("l")), clock);
        try {
            set(l, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL);
            join(l);
            record(2);
            Path localDir = l.layout().localDir();
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failWrite(Path target) {
                    return target.startsWith(localDir);
                }
            });
            quit(l);
            require(flag(l, "pending_close") && l.layout().state().openSession != null && l.layout().localFiles(A).isEmpty(),
                    "a failed local write keeps ownership");
            TelemetryFaults.clearForSelfTest();
            join(l);
            require(l.layout().localFiles(A).size() == 1 && flag(l, "session_open"), "committed at the next join");
            quit(l);
            require(l.layout().localFiles(A).size() == 2, "both sessions kept locally");
        } finally {
            l.haltForSelfTest();
        }
    }

    // ---- T11 (runtime) ------------------------------------------------------------------------------------------

    static void fullLockedOutboxKeepsSession(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            String iid = r.consent().entry(A).iid;
            Outbox o = r.layout();
            for (int i = 0; i < Outbox.MAX_FILES; i++) {
                o.add(new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), A, iid, "session", 0, null,
                        clock.instant().minusSeconds(100 - i), null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true),
                        BundleWriter.gzip(("f" + i).getBytes(StandardCharsets.UTF_8)), clock.instant());
            }
            Path outbox = o.outboxDir();
            faults(new TelemetryFaults.Plan() {
                @Override
                public boolean failDelete(Path target) {
                    return target.startsWith(outbox);
                }
            });
            join(r);
            record(1);
            String sid = o.state().openSession.get("session_id").getAsString();
            long t0 = System.nanoTime();
            quit(r);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(ms < 30_000, "the worker never spins: " + ms + " ms");
            require(flag(r, "pending_close") && Files.exists(o.spool(sid)) && o.items().size() == Outbox.MAX_FILES
                    && o.state().account(A).droppedUnsent == 0, "refused visibly as a pending close; source kept, no false drop");
            TelemetryFaults.clearForSelfTest();
            r.runStartPass();
            r.awaitIdle();
            require(!flag(r, "pending_close") && o.findBySession(sid, OutboxItem.KIND_SESSION) != null
                    && o.state().account(A).droppedUnsent == 1, "stored once space could be reclaimed");
        } finally {
            r.haltForSelfTest();
        }
    }

    // ---- T12 ----------------------------------------------------------------------------------------------------

    static void noClientThreadIo(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL);
            Path consentFile = game.resolve("playerengine").resolve("telemetry_consent.json");
            faults(new TelemetryFaults.Plan() {
                @Override
                public void beforeWrite(Path target) {
                    if (target.equals(consentFile)) {
                        TelemetryHttpSelfTestSleep.sleep(1500); // a slow disk
                    }
                }
            });
            CompletableFuture<TelemetryClientApi.SaveResult> f = r.setChoice(TelemetryCategory.LANGUAGE, TelemetryMode.LOCAL, 1);
            TelemetryHttpSelfTestSleep.sleep(300);
            long t0 = System.nanoTime();
            r.consent().choices(A);
            r.consent().mode(A, TelemetryCategory.AI_USAGE);
            r.consent().needingNewChoice(A);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            require(ms < 500, "client-thread reads never wait for a settings write: " + ms + " ms");
            require(f.get(30, TimeUnit.SECONDS) == TelemetryClientApi.SaveResult.OK, "the write completes");
            TelemetryFaults.clearForSelfTest();
            // the language probe runs on the telemetry thread
            AtomicReference<String> probeThread = new AtomicReference<>();
            r.onJoin("singleplayer", "en_us", () -> {
                probeThread.set(Thread.currentThread().getName());
                return List.of();
            });
            r.awaitIdle();
            require("playerengine-telemetry".equals(probeThread.get()), "probe thread: " + probeThread.get());
            quit(r);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            r.haltForSelfTest();
        }
        // the client start reads nothing on the calling thread
        Path g2 = dir.resolve("async");
        rx.configure(g2);
        List<Runnable> queued = new ArrayList<>();
        AtomicInteger made = new AtomicInteger();
        TelemetryAccountFiles s2 = store(dir.resolve("async"));
        TelemetryRuntime.startClientAsync(() -> {
            made.incrementAndGet();
            return new FakeEnv(g2, ACCOUNT_A, s2, clock);
        }, queued::add);
        require(made.get() == 0 && queued.size() == 1, "construction is handed to the background executor");
        queued.get(0).run();
        TelemetryRuntime started = TelemetryRuntime.current();
        require(made.get() == 1 && started != null, "started there");
        started.haltForSelfTest();
    }

    /** Sleep helper (kept separate so the fault plan's lambda stays small). */
    private static final class TelemetryHttpSelfTestSleep {
        static void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- T13 ----------------------------------------------------------------------------------------------------

    static void taskOutcomeProducers() {
        List<TelemetryRecord> got = new ArrayList<>();
        TelemetryRecorder.armHost(ACCOUNT_A, new TelemetrySessionSink() {
            @Override
            public boolean accepts(TelemetryCategory category) {
                return true;
            }

            @Override
            public void offer(TelemetryRecord record) {
                got.add(record);
            }
        });
        try {
            // a degraded success: codes come from the run's typed levels, captured where the run ends
            AgenticRunState run = new AgenticRunState("run-1", "store iron", "selftest");
            run.setDepositDegraded(DegradationLevel.PARTIAL, "container_full");
            run.setLabelDegraded(DegradationLevel.SKIPPED, "no_sign_item");
            TaskOutcomeTelemetry.Command deposit = TaskOutcomeTelemetry.commandStarted(BOT);
            TaskOutcomeTelemetry.dispatch(deposit, () -> AgenticRunRegistry.register(BOT, run)); // the command's run
            AgenticRunRegistry.clear(BOT); // the production terminal of every run
            TaskOutcomeTelemetry.commandFinished(ACCOUNT_A, deposit, new CommandExecutionStopReason.Finished(
                    "deposit_items", "deposited 3 item(s) into NOTE_TEXT_MARKER"), System.nanoTime() - 2_000_000_000L);
            require(got.size() == 1 && got.get(0) instanceof TaskOutcomeRecord, "one F2 row");
            TaskOutcomeRecord ok = (TaskOutcomeRecord) got.get(0);
            JsonObject j = ok.toJson();
            require("finished".equals(ok.outcome()) && j.getAsJsonArray("degradation_codes").toString()
                    .equals("[\"DEPOSIT_PARTIAL\",\"LABEL_SKIPPED\"]"), "typed degradation codes: " + j);
            require(!j.toString().contains("NOTE_TEXT_MARKER") && !j.toString().contains("container_full")
                    && !j.toString().contains("no_sign_item"), "no note, reason or model text");
            // a durable task-chain failure (DurablyReported) is recorded too
            TaskOutcomeTelemetry.commandFinished(ACCOUNT_A, TaskOutcomeTelemetry.commandStarted(BOT),
                    new CommandExecutionStopReason.DurablyReported("setup_farm", false), System.nanoTime());
            require(got.size() == 2, "durable terminal recorded");
            TaskOutcomeRecord failed = (TaskOutcomeRecord) got.get(1);
            require("error".equals(failed.outcome()) && failed.candidateEvent() != null
                    && "task_failed".equals(failed.candidateEvent().event()), "durable failure -> task_failed");
            SessionAggregator agg = new SessionAggregator(UUID.randomUUID());
            agg.add(ok);
            agg.add(failed);
            JsonObject features = agg.summarySection().getAsJsonObject("features");
            require(features.get("tasks_succeeded").getAsLong() == 1 && features.get("tasks_failed").getAsLong() == 1,
                    "F2 counters: " + features);
            List<String> errors = validate(contractJson("tel-failure.schema.json"), ok.toJson());
            require(errors.isEmpty(), "row valid against tel-failure: " + errors);
            // codes of a run no captured command started never reach a later command
            AgenticRunState stale = new AgenticRunState("run-2", "mine", "selftest");
            stale.setMineDegraded(DegradationLevel.PARTIAL, "timeout");
            AgenticRunRegistry.register(BOT, stale);
            AgenticRunRegistry.clear(BOT);
            TaskOutcomeTelemetry.commandFinished(ACCOUNT_A, TaskOutcomeTelemetry.commandStarted(BOT),
                    new CommandExecutionStopReason.Finished("follow", null), 0L);
            require(((TaskOutcomeRecord) got.get(2)).toJson().getAsJsonArray("degradation_codes").isEmpty(),
                    "no stale codes");
        } finally {
            TelemetryRecorder.disarm();
        }
    }

    // ---- T14 ----------------------------------------------------------------------------------------------------

    static void languageStateWired(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        ResourceManager rm = resources(Map.of(
                "playerengine:lang/en_us.json", "{\"pe.one\":\"One\",\"pe.two\":\"Two\"}",
                "playerengine:lang/de_de.json", "{\"pe.one\":\"Eins\"}",
                "player2npc:lang/en_us.json", "{\"screen.player2npc.ui.telemetry.title\":\"Usage data\","
                        + "\"screen.player2npc.ui.tab.telemetry\":\"Telemetry\"}",
                "player2npc:lang/de_de.json", "{\"screen.player2npc.ui.telemetry.title\":\"Nutzungsdaten\","
                        + "\"screen.player2npc.ui.tab.telemetry\":\"Telemetrie\"}"));
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.LANGUAGE, TelemetryMode.SEND);
            r.onJoin("singleplayer", "de_de", () -> TelemetryTranslationProbe.languageProbe(rm, "de_de"));
            r.awaitIdle();
            quit(r); // no command was executed
            JsonObject summary = JsonParser.parseString(member(rx.requests("/v1/bundle").get(0).body(), "summary.json"))
                    .getAsJsonObject();
            require(validate(contractJson("tel-summary.schema.json"), summary).isEmpty(), "summary valid");
            JsonObject lang = summary.getAsJsonObject("language");
            // this probe has no host preference: the retrieval facts are unavailable, never guessed (ZAR-669 S4)
            require(lang != null && "de_de".equals(lang.get("game_lang").getAsString())
                    && "unavailable".equals(lang.get("retrieval_locale").getAsString())
                    && "unavailable".equals(lang.get("locale_resolution").getAsString())
                    && lang.get("consent_translation_reviewed").getAsBoolean()
                    && lang.get("translation_missing_n").getAsLong() == 1, "language state at open: " + lang);
            // Language enabled mid-session, then the game language changes
            set(r, TelemetryCategory.LANGUAGE, TelemetryMode.OFF);
            rx.clear();
            r.onJoin("singleplayer", "de_de", () -> TelemetryTranslationProbe.languageProbe(rm, "de_de"));
            r.awaitIdle();
            record(1);
            set(r, TelemetryCategory.LANGUAGE, TelemetryMode.SEND);
            r.onLanguageChanged("fr_fr", () -> TelemetryTranslationProbe.languageProbe(rm, "fr_fr"));
            r.awaitIdle();
            quit(r);
            Req b = rx.requests("/v1/bundle").get(0);
            JsonObject lang2 = JsonParser.parseString(member(b.body(), "summary.json")).getAsJsonObject()
                    .getAsJsonObject("language");
            require(lang2 != null && "fr_fr".equals(lang2.get("game_lang").getAsString())
                    && "unavailable".equals(lang2.get("retrieval_locale").getAsString())
                    && !lang2.get("consent_translation_reviewed").getAsBoolean()
                    && lang2.get("translation_missing_n").getAsLong() == 4, "after enabling and a change: " + lang2);
            require("fr_fr".equals(envelopeOf(b.body()).get("game_lang").getAsString()), "envelope game_lang follows");
            // F10: unavailable game language never guesses English or changes opt-in.
            for (String unknown : new String[] {null, "not_a_locale"}) {
                rx.clear();
                var choices = r.consent().choices(A);
                r.onJoin("singleplayer", unknown, () -> TelemetryTranslationProbe.languageProbe(rm, unknown));
                r.awaitIdle();
                TelemetryRecorder.record(ACCOUNT_A, com.player2.playerengine.telemetry.record.records.SummaryContributionRecord
                        .retrieval("de_de", "matched", 3, "explicit"));
                r.awaitIdle();
                quit(r);
                Req unknownRequest = rx.requests("/v1/bundle").get(0);
                JsonObject unknownSummary = JsonParser.parseString(member(unknownRequest.body(), "summary.json"))
                        .getAsJsonObject();
                require(validate(contractJson("tel-summary.schema.json"), unknownSummary).isEmpty(), "unknown summary valid");
                JsonObject invalidClaim = unknownSummary.deepCopy();
                invalidClaim.getAsJsonObject("language").addProperty("consent_translation_reviewed", true);
                require(!validate(contractJson("tel-summary.schema.json"), invalidClaim).isEmpty(),
                        "schema rejects a review claim without a game language");
                JsonObject unknownLanguage = unknownSummary.getAsJsonObject("language");
                require(!unknownLanguage.has("game_lang") && !unknownLanguage.has("consent_translation_reviewed")
                        && !unknownLanguage.has("translation_missing_n") && !unknownLanguage.has("translation_missing_keys"),
                        "unknown language must not make translation claims: " + unknownLanguage);
                require(unknownLanguage.getAsJsonObject("by_locale").getAsJsonObject("de_de")
                        .get("understood").getAsLong() == 1, "valid retrieval counts survive unknown game language");
                JsonObject unknownEnvelope = envelopeOf(unknownRequest.body());
                require(!unknownEnvelope.has("game_lang")
                        && "send".equals(unknownEnvelope.getAsJsonObject("categories").get("language").getAsString()),
                        "unknown envelope preserves Language Send");
                for (var event : unknownEnvelope.getAsJsonArray("events")) {
                    JsonObject ev = event.getAsJsonObject();
                    require(!"translation_missing".equals(ev.get("event").getAsString()), "no guessed probe event");
                    if ("session_summary".equals(ev.get("event").getAsString())) {
                        require(ev.getAsJsonObject("properties").get("understood").getAsLong() == 1,
                                "retrieval counts reach forwarded summary");
                    }
                }
                require(choices.equals(r.consent().choices(A)), "all opt-in choices unchanged");
            }

        } finally {
            r.haltForSelfTest();
        }
    }

    /** A resource manager serving only the given lang files (the probe uses getResource only). */
    static ResourceManager resources(Map<String, String> files) {
        return (ResourceManager) java.lang.reflect.Proxy.newProxyInstance(ResourceManager.class.getClassLoader(),
                new Class<?>[] {ResourceManager.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getResource": {
                            ResourceLocation loc = (ResourceLocation) args[0];
                            String text = files.get(loc.getNamespace() + ":" + loc.getPath());
                            if (text == null) {
                                return Optional.empty();
                            }
                            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                            return Optional.of(new Resource(null, () -> new ByteArrayInputStream(bytes)));
                        }
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "SelfTestResources";
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    // ---- ZAR-643 low: server_kind after opening to LAN ----------------------------------------------------------

    static void serverKindFollowsLan(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryRuntime r = runtime(game, store(dir), clock());
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            r.onServerKindChanged("lan_host"); // opened to LAN after the join
            r.awaitIdle();
            record(1);
            quit(r);
            require("lan_host".equals(envelopeOf(rx.requests("/v1/bundle").get(0).body()).get("server_kind").getAsString()),
                    "server_kind follows the LAN opening");
        } finally {
            r.haltForSelfTest();
        }
    }
}
