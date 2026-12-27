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
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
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
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.filesUnder;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.resource;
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
            parts.put("T08 localPartitionIgnoredAtRecovery", () -> localPartitionIgnoredAtRecovery(root.resolve("t08"), rx));
            parts.put("T09 failedFinalisationKeepsOwnership", () -> failedFinalisationKeepsOwnership(root.resolve("t09"), rx));
            parts.put("T11 fullLockedOutboxKeepsSession", () -> fullLockedOutboxKeepsSession(root.resolve("t11"), rx));
            parts.put("T12 noClientThreadIo", () -> noClientThreadIo(root.resolve("t12"), rx));
            parts.put("T13 taskOutcomeProducers", TelemetryRevisionSelfTest::taskOutcomeProducers);
            parts.put("T14 languageStateWired", () -> languageStateWired(root.resolve("t14"), rx));
            parts.put("ZAR-643 serverKindFollowsLan", () -> serverKindFollowsLan(root.resolve("lan"), rx));
            parts.put("WS-A retiredLocalAtStart", () -> retiredLocalAtStart(root.resolve("wsa-start"), rx));
            parts.put("WS-A outsideFilesUntouched", () -> outsideFilesUntouched(root.resolve("wsa-outside"), rx));
            parts.put("WS-A sendWithoutReceiverWritesNothing",
                    () -> sendWithoutReceiverWritesNothing(root.resolve("wsa-noreceiver"), rx));
            parts.put("WS-A dataViewWaitingAndSentOnly", () -> dataViewWaitingAndSentOnly(root.resolve("wsa-view"), rx));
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

    /** Send -> Off -> Send before any drain: the revoked queued record is never admitted. */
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
            // the former Local -> Off -> Local case was removed with the Local choice (telemetry-qa-plan D1)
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
        // adding a category while another is on reads the file first (the former Local -> Send case no longer exists)
        Path d2 = dir.resolve("enable-" + TelemetryCategory.FEATURE_OUTCOMES.key());
        Path g2 = d2.resolve("game");
        rx.configure(g2);
        Path app2 = d2.resolve("appdata");
        TelemetryRuntime r2 = runtime(g2, TelemetryAccountFilesSelfTest.tempStore(app2), clock);
        try {
            set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            write(app2.resolve("account-" + A + ".json"), "{corrupt");
            require(set(r2, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND)
                    == TelemetryClientApi.SaveResult.ACCOUNT_FILE_READ_FAILED, "refused with text D");
            require(!r2.consent().anyOn(A), "and every category is Off");
        } finally {
            r2.haltForSelfTest();
        }
    }

    // ---- T08 ----------------------------------------------------------------------------------------------------

    /**
     * Recovery after a kill restores the Send partition only (telemetry-qa-plan D5): a {@code "local"} partition and a
     * {@code "local"} line an older version left in the spool snapshot are ignored, never bundled and never written to
     * {@code local/}.
     */
    static void localPartitionIgnoredAtRecovery(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        join(r);
        record(3);
        r.flushNow();
        r.awaitIdle();
        String sid = r.layout().state().openSession.get("session_id").getAsString();
        r.haltForSelfTest(); // killed: the marker and the spool stay
        Path snapshot = r.layout().spool(sid).resolve("records.jsonl");
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(snapshot, StandardCharsets.UTF_8));
            lines.removeIf(String::isBlank);
            JsonObject head = JsonParser.parseString(lines.get(0)).getAsJsonObject();
            require(head.has("send") && !head.has("local"), "this version writes the Send partition only");
            // fixture: the partition and line an older version wrote for the removed "Keep on this computer" choice,
            // valid under the old rules (the same generations as the Send partition)
            head.add("local", head.get("send").deepCopy());
            lines.set(0, head.toString());
            JsonObject old = aiCall(777, "ok").toJson();
            old.addProperty("$member", "ai_calls");
            JsonObject w = new JsonObject();
            w.addProperty("c", TelemetryCategory.AI_USAGE.key());
            w.addProperty("mode", "local");
            w.add("j", old);
            lines.add(w.toString());
            Files.write(snapshot, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        TelemetryRuntime r2 = runtime(game, store, clock);
        try {
            r2.runStartPass();
            r2.awaitIdle();
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1 && "recovered".equals(envelopeOf(bundles.get(0).body()).get("kind").getAsString()),
                    "one recovered bundle: " + bundles.size());
            String calls = member(bundles.get(0).body(), "ai_calls.jsonl");
            require(calls.contains("\"seq\":0") && calls.contains("\"seq\":2") && !calls.contains("\"seq\":777"),
                    "the Send records are recovered, the old local line never is: " + calls);
            require(!Files.exists(r2.layout().localDir()), "nothing is written to local/");
            require(r2.layout().state().openSession == null && r2.layout().spoolSessions().isEmpty(), "then cleared");
        } finally {
            r2.haltForSelfTest();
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
        // the former "a failed Local save keeps the session" case was removed with the Local choice (D1); the failed
        // outbox write above covers ownership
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
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            Path consentFile = game.resolve("playerengine").resolve("telemetry_consent.json");
            faults(new TelemetryFaults.Plan() {
                @Override
                public void beforeWrite(Path target) {
                    if (target.equals(consentFile)) {
                        TelemetryHttpSelfTestSleep.sleep(1500); // a slow disk
                    }
                }
            });
            CompletableFuture<TelemetryClientApi.SaveResult> f = r.setChoice(TelemetryCategory.LANGUAGE, TelemetryMode.SEND, 1);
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

    // ---- WS-A (telemetry-qa-plan): the removed "Keep on this computer" choice -------------------------------------

    /** A seeded file outside {@code playerengine/data/telemetry/}: path, bytes, size and modification time. */
    private record Seeded(Path path, byte[] bytes, long size, FileTime modified) {}

    /**
     * Seeds, in a self-test game folder, files no usage-data action may touch (owner's choice O5, plan rule 2): the
     * game's current, debug and rotated logs, a crash report, a mod debug file elsewhere under {@code playerengine/}
     * and a file next to the telemetry root. Each gets a fixed old modification time.
     */
    private static List<Seeded> seedOutsideTelemetry(Path game) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        // the game's current and debug logs and a crash report: their paths are non-Java fixtures (plan 6.6), the
        // same list LocalTelemetryWiperSelfTest protects
        for (String name : resource("telemetry-fixtures/wipe-protected-paths.txt").split("\\R")) {
            if (!name.isBlank()) {
                files.put(name.trim(), ("protected fixture bytes: " + name.trim() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        files.put("logs/2026-11-30-1.log.gz",
                BundleWriter.gzip("[09:00:00] [Render thread/INFO]: rotated log line\n".getBytes(StandardCharsets.UTF_8)));
        files.put("playerengine/debug/playerengine-debug.txt", "mod debug output\n".getBytes(StandardCharsets.UTF_8));
        files.put("playerengine/data/telemetry-sibling.txt", "next to the telemetry root\n".getBytes(StandardCharsets.UTF_8));
        FileTime old = FileTime.from(Instant.parse("2026-11-01T08:00:00.000Z"));
        List<Seeded> out = new ArrayList<>();
        try {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                Path p = game.resolve(f.getKey());
                Files.createDirectories(p.getParent());
                Files.write(p, f.getValue());
                Files.setLastModifiedTime(p, old);
                out.add(new Seeded(p, f.getValue(), Files.size(p), Files.getLastModifiedTime(p)));
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return out;
    }

    private static void requireUntouched(List<Seeded> seeded, String after) {
        try {
            for (Seeded s : seeded) {
                String name = s.path().getFileName().toString();
                require(Files.isRegularFile(s.path()), after + ": still exists: " + name);
                require(Arrays.equals(Files.readAllBytes(s.path()), s.bytes()) && Files.size(s.path()) == s.size()
                                && Files.getLastModifiedTime(s.path()).equals(s.modified()),
                        after + ": same bytes, size and modification time: " + name);
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The consent file of an older version in which account A chose "local" (the removed choice) twice. */
    private static void writeOldLocalConsent(Path game) {
        // fixture: written while "Keep on this computer" existed (stored value "local")
        write(game.resolve("playerengine").resolve("telemetry_consent.json"),
                "{\"schema\":2,\"instance_check\":\"0000000000000000\",\"accounts\":{\"" + A + "\":{"
                        + "\"consent_version\":1,\"categories\":{\"ai_usage\":\"local\",\"diagnostics\":\"local\"},"
                        + "\"generations\":{\"ai_usage\":{\"gen\":1,\"off\":0},\"diagnostics\":{\"gen\":2,\"off\":0}}}}}");
    }

    /** Fixture: the {@code local/} folder an older version wrote, with a nested folder; returns the nested file. */
    private static Path seedOldLocalFolder(Outbox layout) {
        write(layout.localDir().resolve(TelemetryIds.acct8(A) + "-" + TelemetryIds.newUuid4() + ".json.gz"), "{}");
        Path nested = layout.localDir().resolve("segments").resolve(TelemetryIds.acct8(A) + "-seg.json.gz");
        write(nested, "{}");
        return nested;
    }

    private static Outbox layoutOf(Path game) {
        return new Outbox(game.resolve("playerengine").resolve("data").resolve("telemetry"));
    }

    /**
     * D2/D3 on a real start: a consent file holding "local" and a {@code local/} folder. The start runs although every
     * category reads Off, rewrites the file as "off", sweeps {@code local/}, sends nothing and touches nothing outside
     * {@code playerengine/data/telemetry/}. With the sweep failing for one file the start still completes, the residue
     * is never listed, and the next start removes it; after that nothing runs while everything is Off (P3).
     */
    static void retiredLocalAtStart(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        writeOldLocalConsent(game);
        Outbox layout = layoutOf(game);
        Path nested = seedOldLocalFolder(layout);
        List<Seeded> outside = seedOutsideTelemetry(game);
        Path consentFile = game.resolve("playerengine").resolve("telemetry_consent.json");
        TelemetryAccountFiles st = store(dir);
        faults(new TelemetryFaults.Plan() {
            @Override
            public boolean failDelete(Path target) {
                return target.equals(nested);
            }
        });
        TelemetryRuntime r = runtime(game, st, clock);
        try {
            require(r.threadStarted(), "old Local data starts the telemetry thread");
            require(!r.consent().anyOn(A) && !r.consent().hasRetiredModes(), "Off, and the retired choices were rewritten");
            String text = fileText(consentFile);
            require(!text.contains("\"local\"") && text.contains("\"ai_usage\":\"off\"")
                    && text.contains("\"diagnostics\":\"off\""), "the file says off: " + text);
            require(filesUnder(layout.localDir()).size() == 1 && Files.exists(nested),
                    "a failed sweep leaves only the file it could not remove");
            require(r.dataView().isEmpty(), "the residue is never listed");
            requireUntouched(outside, "a start with old Local data and a failed sweep");
        } finally {
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
        }
        TelemetryRuntime r2 = runtime(game, st, clock);
        try {
            require(r2.threadStarted() && !Files.exists(layout.localDir()), "the next start removes local/");
            require(Files.isDirectory(layout.root()), "the telemetry root itself is kept");
            require(!r2.consent().anyOn(A) && !fileText(consentFile).contains("\"local\""), "still Off on disk");
            require(rx.requests().isEmpty(), "nothing is sent");
            requireUntouched(outside, "the retrying start");
        } finally {
            r2.haltForSelfTest();
        }
        TelemetryRuntime r3 = runtime(game, st, clock);
        try {
            require(!r3.threadStarted(), "once retired, nothing runs while everything is Off (P3)");
        } finally {
            r3.haltForSelfTest();
        }
    }

    /**
     * Owner's requirement (O5, plan rule 2): files outside {@code playerengine/data/telemetry/} (the game's logs and a
     * rotated log, a crash report, a mod debug file elsewhere under {@code playerengine/}, a file next to the telemetry
     * root) keep their bytes, size and modification time after (1) a start with old Local data, (2) every category
     * going Off, and (3) Delete (both scopes). Every game folder is a self-test temp folder.
     */
    static void outsideFilesUntouched(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        // 1. a runtime start with old Local data (a consent file with "local" and a pre-seeded local/ folder)
        Path g1 = dir.resolve("old-local").resolve("game");
        rx.configure(g1);
        rx.up();
        rx.clear();
        writeOldLocalConsent(g1);
        seedOldLocalFolder(layoutOf(g1));
        List<Seeded> outside1 = seedOutsideTelemetry(g1);
        TelemetryRuntime r1 = runtime(g1, store(dir.resolve("old-local")), clock);
        try {
            require(!Files.exists(r1.layout().localDir()) && !r1.consent().hasRetiredModes(), "old Local data retired");
            requireUntouched(outside1, "a start with old Local data");
        } finally {
            r1.haltForSelfTest();
        }
        // 2. every category going Off (onChoiceCommitted, all Off) with waiting and open usage data
        Path g2 = dir.resolve("all-off").resolve("game");
        rx.configure(g2);
        rx.down();
        rx.clear();
        List<Seeded> outside2 = seedOutsideTelemetry(g2);
        TelemetryRuntime r2 = runtime(g2, store(dir.resolve("all-off")), clock);
        try {
            set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r2, TelemetryCategory.DIAGNOSTICS, TelemetryMode.SEND);
            set(r2, TelemetryCategory.LANGUAGE, TelemetryMode.SEND);
            set(r2, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND);
            join(r2);
            record(2);
            quit(r2); // waits: the receiver is down
            join(r2);
            record(1);
            r2.flushNow();
            r2.awaitIdle();
            require(!r2.layout().items().isEmpty() && !r2.layout().spoolSessions().isEmpty(), "waiting and open data");
            // each category takes the real Send -> Off path, and the protected files are checked after every step
            for (TelemetryCategory category : new TelemetryCategory[] {TelemetryCategory.AI_USAGE,
                    TelemetryCategory.DIAGNOSTICS, TelemetryCategory.LANGUAGE, TelemetryCategory.FEATURE_OUTCOMES}) {
                require(set(r2, category, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK,
                        category.key() + " Off");
                requireUntouched(outside2, category.key() + " going Off");
            }
            require(!r2.consent().anyOn(A) && r2.layout().items().isEmpty() && r2.layout().spoolSessions().isEmpty(),
                    "the usage-data copies are removed");
            requireUntouched(outside2, "every category going Off");
        } finally {
            r2.haltForSelfTest();
        }
        // 3. Delete (DeletionCoordinator -> LocalTelemetryWiper), This instance then All instances
        Path g3 = dir.resolve("delete").resolve("game");
        rx.configure(g3);
        rx.down();
        rx.clear();
        List<Seeded> outside3 = seedOutsideTelemetry(g3);
        TelemetryRuntime r3 = runtime(g3, store(dir.resolve("delete")), clock);
        try {
            set(r3, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r3);
            record(2);
            quit(r3);
            seedOldLocalFolder(r3.layout()); // a residue of a failed sweep: the wiper removes the account's files
            require(!r3.layout().items().isEmpty(), "data to delete");
            delete(r3, TelemetryClientApi.DeletionScope.THIS_INSTANCE);
            require(r3.layout().items().isEmpty() && !r3.consent().anyOn(A), "wiped and Off");
            requireUntouched(outside3, "Delete (this instance)");
            delete(r3, TelemetryClientApi.DeletionScope.ALL_INSTANCES);
            requireUntouched(outside3, "Delete (all instances)");
        } finally {
            r3.haltForSelfTest();
        }
    }

    /** D4: Send chosen but no valid receiver address: a session writes nothing (no outbox item, no local file). */
    static void sendWithoutReceiverWritesNothing(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryAccountFiles st = store(dir);
        TelemetryRuntime r = runtime(game, st, clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        } finally {
            r.haltForSelfTest();
        }
        // plain http to a public host is refused: no valid receiver address
        write(game.resolve("playerengine").resolve(TelemetryEndpointResolver.FILE_NAME),
                "{\"receiver_url\":\"http://tel.example.dev\"}");
        TelemetryRuntime r2 = runtime(game, st, clock);
        try {
            require(!r2.endpoint().valid() && r2.consent().mode(A, TelemetryCategory.AI_USAGE) == TelemetryMode.SEND,
                    "Send chosen, no valid receiver");
            join(r2);
            record(3);
            clock.advance(Duration.ofMinutes(1));
            quit(r2);
            require(filesUnder(r2.layout().outboxDir()).isEmpty() && filesUnder(r2.layout().localDir()).isEmpty(),
                    "no file under outbox/ or local/");
            require(r2.layout().state().openSession == null && r2.layout().spoolSessions().isEmpty(),
                    "the spool is removed as before");
            require(rx.requests().isEmpty(), "nothing is sent");
        } finally {
            r2.haltForSelfTest();
        }
    }

    /** View and export work from waiting and sent data only; a {@code local/} residue is never listed or exported. */
    static void dataViewWaitingAndSentOnly(Path dir, StubReceiver rx) {
        TestClock clock = clock();
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(2);
            clock.advance(Duration.ofMinutes(1));
            quit(r); // sent
            rx.down();
            join(r);
            record(1);
            clock.advance(Duration.ofMinutes(1));
            quit(r); // waits
            seedOldLocalFolder(r.layout()); // fixture: a residue a failed sweep left behind
            r.runStartPass();
            r.awaitIdle();
            List<TelemetryClientApi.DataItemView> view = r.dataView();
            require(view.stream().allMatch(v -> v.state() == TelemetryClientApi.ItemState.WAITING
                    || v.state() == TelemetryClientApi.ItemState.SENT), "only WAITING and SENT rows: " + view);
            require(view.stream().anyMatch(v -> v.state() == TelemetryClientApi.ItemState.WAITING)
                    && view.stream().anyMatch(v -> v.state() == TelemetryClientApi.ItemState.SENT), "both rows: " + view);
            TelemetryClientApi.ExportResult ex = r.exportReadableCopy().get(30, TimeUnit.SECONDS);
            require(ex.ok() && ex.folder() != null, "export");
            for (String f : filesUnder(ex.folder())) {
                require(f.startsWith("waiting-") || f.startsWith("sent-"), "exported from waiting and sent data: " + f);
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            r.haltForSelfTest();
        }
    }
}
