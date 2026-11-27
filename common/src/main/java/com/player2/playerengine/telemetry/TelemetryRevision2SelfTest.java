package com.player2.playerengine.telemetry;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.TaskOutcomeHookSelfTest;
import com.player2.playerengine.retrieval.locale.CommandLocalePolicy;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Answer;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.FakeEnv;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.collect.DiagnosticsRevision2SelfTest;
import com.player2.playerengine.telemetry.collect.TelemetrySelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFilesSelfTest;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.consent.TelemetryMode;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.TelemetryTranslationProbe;
import com.player2.playerengine.telemetry.record.TelemetryTranslationProbe.HostRetrieval;
import net.minecraft.server.packs.resources.ResourceManager;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.ACCOUNT_A;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.contractJson;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.envelopeOf;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.gzipMembers;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.validate;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.join;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.quit;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.record;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.runtime;
import static com.player2.playerengine.telemetry.TelemetryRuntimeSelfTest.set;

/**
 * The ZAR-656 re-review findings R1-R8 and R11, the ZAR-669 round-2 findings S1-S5, the ZAR-673 round-3 findings
 * T1-T2 (run tags; the ordered name boundary) and the ZAR-676 round-4 finding R4-T1 (no earlier run's log is read; a
 * crash report's whole file proves its owner), each on the production path
 * (TelemetryRuntime, the diagnostics collector, uploader, outbox, deletion coordinator, the conversation's completion
 * hook) with the loopback stub receiver and fault injection ({@link TelemetryFaults}): every relevant write and
 * delete is failed on its own (one half of an outbox pair included), then the runtime is restarted and the player opts
 * in again, a send is attempted and the disk state is inspected. Independent parts keep running after a failure; the
 * part fails at the end listing every failure.
 */
public final class TelemetryRevision2SelfTest {
    private static final String A = ACCOUNT_A.toString();

    private TelemetryRevision2SelfTest() {
    }

    public static void run() {
        Path root = tempDir("revision2");
        Map<String, Runnable> parts = new LinkedHashMap<>();
        try (StubReceiver rx = new StubReceiver()) {
            parts.put("R1 preAttachKeepsStartAuthority",
                    () -> DiagnosticsRevision2SelfTest.preAttachKeepsStartAuthority(root.resolve("r1"), rx));
            parts.put("R1 crashKeepsCrashedRunAuthority",
                    () -> DiagnosticsRevision2SelfTest.crashKeepsCrashedRunAuthority(root.resolve("r1c"), rx));
            parts.put("T1 runTagOwnsCrashData",
                    () -> DiagnosticsRevision2SelfTest.runTagOwnsCrashData(root.resolve("t1"), rx));
            parts.put("R4-T1 earlierRunLogOwnership",
                    () -> DiagnosticsRevision2SelfTest.earlierRunLogOwnership(root.resolve("r4t1"), rx));
            parts.put("R2 revokedItemFencedByGeneration", () -> revokedItemFenced(root.resolve("r2"), rx));
            parts.put("R2 halfPairAndAllOff", () -> halfPairAndAllOff(root.resolve("r2b"), rx));
            parts.put("T2 orderedNameBoundary",
                    () -> DiagnosticsRevision2SelfTest.orderedNameBoundary(root.resolve("t2"), rx));
            parts.put("R4 accountFileWipeOwnership", () -> accountFileWipeOwnership(root.resolve("r4"), rx));
            parts.put("R5 attemptsReservedDurably", () -> attemptsReservedDurably(root.resolve("r5"), rx));
            parts.put("S3 nextDayDeferralAcrossRestart", () -> nextDayDeferral(root.resolve("s3"), rx));
            parts.put("R6 physicalCapacity (outbox)", () -> physicalCapacity(root.resolve("r6")));
            parts.put("R6 physicalCapacity (runtime)", () -> physicalCapacityRuntime(root.resolve("r6r"), rx));
            parts.put("R7 asyncStartLifecycle", () -> asyncStartLifecycle(root.resolve("r7"), rx));
            parts.put("R8 retrievalPreference", () -> retrievalPreference(root.resolve("r8"), rx));
            parts.put("R11 completion hook (TaskOutcomeHookSelfTest)", TaskOutcomeHookSelfTest::run);
            List<String> failures = new ArrayList<>();
            for (Map.Entry<String, Runnable> p : parts.entrySet()) {
                long start = System.nanoTime();
                String result = "PASS";
                try {
                    rx.up();
                    rx.clear();
                    p.getValue().run();
                } catch (Throwable t) {
                    result = "FAIL";
                    failures.add(p.getKey() + ": " + t);
                    t.printStackTrace(System.out);
                } finally {
                    TelemetryFaults.clearForSelfTest();
                    TelemetryRecorder.disarm();
                    TelemetryRuntime.resetClientWorldForSelfTest();
                }
                TelemetrySelfTestSupport.metric(String.format("revision2 %-48s %s %d ms", p.getKey(), result,
                        (System.nanoTime() - start) / 1_000_000L));
            }
            if (!failures.isEmpty()) {
                throw new AssertionError("revision2 self-tests failed (" + failures.size() + "): "
                        + String.join(" | ", failures));
            }
        } finally {
            TelemetryFaults.clearForSelfTest();
            TelemetryRecorder.disarm();
            TelemetryRuntime.resetClientWorldForSelfTest();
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

    private static TelemetryFaults.Plan failDelete(java.util.function.Predicate<Path> which) {
        return new TelemetryFaults.Plan() {
            @Override
            public boolean failDelete(Path target) {
                return which.test(target);
            }
        };
    }

    private static TelemetryFaults.Plan failWrite(java.util.function.Predicate<Path> which) {
        return new TelemetryFaults.Plan() {
            @Override
            public boolean failWrite(Path target) {
                return which.test(target);
            }
        };
    }

    private static boolean flag(TelemetryRuntime r, String key) {
        return Boolean.TRUE.equals(r.debugStateForSelfTest().get(key));
    }

    private static boolean sent(StubReceiver rx, String bundleId) {
        for (Req q : rx.requests("/v1/bundle")) {
            if (bundleId.equals(q.header("X-Tel-Bundle"))) {
                return true;
            }
        }
        return false;
    }

    private static OutboxItem only(TelemetryRuntime r) {
        List<OutboxItem> items = r.layout().items();
        require(items.size() == 1, "one waiting item: " + items.size());
        return items.get(0);
    }

    private static TelemetryClientApi.DeletionView delete(TelemetryRuntime r, TelemetryClientApi.DeletionScope scope) {
        try {
            return r.requestDeletion(scope).get(60, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static JsonObject summaryOfOnlyBundle(StubReceiver rx) {
        List<Req> bundles = rx.requests("/v1/bundle");
        require(bundles.size() == 1, "one bundle: " + bundles.size());
        byte[] body = bundles.get(0).body();
        var members = envelopeOf(body).getAsJsonArray("members");
        for (int i = 0; i < members.size(); i++) {
            if ("summary.json".equals(members.get(i).getAsJsonObject().get("name").getAsString())) {
                return JsonParser.parseString(new String(gzipMembers(body).get(1 + i), StandardCharsets.UTF_8))
                        .getAsJsonObject();
            }
        }
        throw new AssertionError("no summary member");
    }

    private static OutboxItem plantedItem(String iid, Instant createdAt, Map<TelemetryCategory, Long> gens) {
        return new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), A, iid, "session", 0, null, createdAt,
                null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true, java.util.Set.of(), gens);
    }

    // ---- R2 -----------------------------------------------------------------------------------------------------

    /**
     * Ordinary revocation (Send to Local) while the bundle's files cannot be deleted, then Send again (a new
     * generation), a send attempt, a restart with the files still locked, and the lock going away.
     */
    static void revokedItemFenced(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        TelemetryRuntime r2 = null;
        try {
            set(r, TelemetryCategory.FEATURE_OUTCOMES, TelemetryMode.SEND); // another category keeps sharing
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(2);
            quit(r);
            OutboxItem old = only(r);
            require(old.gens().get(TelemetryCategory.AI_USAGE) == r.consent().entry(A).generation(TelemetryCategory.AI_USAGE),
                    "finalised with the generation it was captured under: " + old.gens());
            Path meta = r.layout().meta(old);
            Path body = r.layout().body(old);
            faults(failDelete(p -> p.equals(meta) || p.equals(body)));
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.LOCAL) == TelemetryClientApi.SaveResult.OK, "revoked");
            require(Files.exists(meta) && Files.exists(body), "the revoked pair survived its failed delete");
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK,
                    "Send again: a new generation");
            require(!TelemetryRuntime.authorized(old, r.consent().entry(A)), "the item's own authority is gone");
            rx.up();
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(!sent(rx, old.bundleId()) && Files.exists(meta), "not uploaded after the re-opt-in; still on disk");
            r.haltForSelfTest();
            r2 = runtime(game, store, clock); // the fence is restored from the sidecar
            r2.runStartPass();
            r2.awaitIdle();
            require(!sent(rx, old.bundleId()) && Files.exists(meta), "not uploaded after a restart");
            TelemetryFaults.clearForSelfTest();
            r2.runStartPass();
            r2.awaitIdle();
            require(!Files.exists(meta) && !Files.exists(body) && !sent(rx, old.bundleId()),
                    "removed once it can be, never sent");
            clock.advance(Duration.ofMinutes(1));
            join(r2);
            record(1);
            quit(r2);
            List<Req> bundles = rx.requests("/v1/bundle");
            require(bundles.size() == 1 && !old.bundleId().equals(bundles.get(0).header("X-Tel-Bundle")),
                    "data of the new generation is sent normally");
            // an item without generation evidence (an older sidecar) has no proven authority
            OutboxItem legacy = plantedItem(r2.consent().entry(A).iid, clock.instant(), Map.of());
            require(r2.layout().add(legacy, BundleWriter.gzip("{}".getBytes(StandardCharsets.UTF_8)), clock.instant())
                    .stored(), "planted");
            rx.clear();
            r2.runStartPass();
            r2.awaitIdle();
            require(!sent(rx, legacy.bundleId()), "missing generation evidence fails closed");
        } finally {
            r.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
        }
    }

    /**
     * One half of an outbox pair locked (the body alone: the whole item stays and is fenced; the sidecar alone: the
     * data is gone and the leftover sidecar is never listed), and all-Off with a surviving pair, re-opt-in, restart.
     */
    static void halfPairAndAllOff(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        TelemetryRuntime r2 = null;
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(1);
            quit(r);
            OutboxItem bodyLocked = only(r);
            Path body = r.layout().body(bodyLocked);
            faults(failDelete(p -> p.equals(body)));
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK, "all Off");
            require(Files.exists(body) && Files.exists(r.layout().meta(bodyLocked)) && r.layout().items().size() == 1,
                    "body locked: the whole item stays (nothing half-removed)");
            clock.advance(Duration.ofMinutes(1));
            require(set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "re-opt-in");
            require(bodyLocked.iid().equals(r.consent().entry(A).iid), "same iid: only the generation fences it");
            rx.up();
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(!sent(rx, bodyLocked.bundleId()), "all-Off then re-opt-in: the surviving pair is not uploaded");
            r.haltForSelfTest();
            r2 = runtime(game, store, clock);
            r2.runStartPass();
            r2.awaitIdle();
            require(!sent(rx, bodyLocked.bundleId()) && Files.exists(body), "not after a restart either");
            TelemetryFaults.clearForSelfTest();
            r2.runStartPass();
            r2.awaitIdle();
            require(r2.layout().items().isEmpty() && !Files.exists(body), "removed once deletable");
            // the sidecar alone is locked: the data goes; the leftover is never listed or sent
            rx.down();
            join(r2);
            record(1);
            quit(r2);
            OutboxItem metaLocked = only(r2);
            Path meta2 = r2.layout().meta(metaLocked);
            faults(failDelete(p -> p.equals(meta2)));
            require(set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.OFF) == TelemetryClientApi.SaveResult.OK, "Off");
            require(!Files.exists(r2.layout().body(metaLocked)) && Files.exists(meta2) && r2.layout().items().isEmpty(),
                    "the body (data) is deleted; the sidecar leftover is no item");
            require(set(r2, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK, "on again");
            rx.up();
            rx.clear();
            r2.runStartPass();
            r2.awaitIdle();
            require(!sent(rx, metaLocked.bundleId()), "a leftover sidecar is never sent");
        } finally {
            r.haltForSelfTest();
            if (r2 != null) {
                r2.haltForSelfTest();
            }
        }
    }

    // ---- R4 -----------------------------------------------------------------------------------------------------

    /**
     * Instance A deletes All instances; instance B's wipe of its own unsent data fails (a locked item), then its phase
     * write fails; B restarts and opts in again. The account-file wipe has the same durable owner as the button.
     */
    static void accountFileWipeOwnership(Path dir, StubReceiver rx) {
        Path gameA = dir.resolve("gameA");
        Path gameB = dir.resolve("gameB");
        rx.configure(gameA);
        rx.configure(gameB);
        rx.down();
        TestClock clock = clock();
        TelemetryAccountFiles storeA = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryAccountFiles storeB = TelemetryAccountFilesSelfTest.tempStore(dir.resolve("appdata"));
        TelemetryRuntime a = runtime(gameA, storeA, clock);
        TelemetryRuntime b = runtime(gameB, storeB, clock);
        try {
            set(a, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            String iidB = b.consent().entry(A).iid;
            join(b);
            record(2);
            quit(b);
            OutboxItem old = only(b);
            Path oldMeta = b.layout().meta(old);
            clock.advance(Duration.ofMinutes(1));
            rx.up();
            rx.clear();
            require(delete(a, TelemetryClientApi.DeletionScope.ALL_INSTANCES).state()
                    == TelemetryClientApi.DeletionState.RECEIVED, "A's All-instances request received");
            require(storeA.read(A).allInstancesAt() != null, "the account-file date is written");
            clock.advance(Duration.ofMinutes(1));
            Path outboxB = b.layout().outboxDir();
            faults(failDelete(p -> p.startsWith(outboxB)));
            b.runStartPass(); // the pass reads the account file: the rule covers B's opt-in
            b.awaitIdle();
            List<DeletionNote> notes = DeletionNote.loadAll(b.layout().deletionDir());
            require(notes.size() == 1 && notes.get(0).localOnly() && notes.get(0).localDoneAt() == null,
                    "a durable local obligation owns the failed wipe: " + notes);
            require(!b.consent().anyOn(A) && b.consent().entry(A).iid == null, "Off, identity cleared");
            require(Files.exists(oldMeta) && !sent(rx, old.bundleId()), "the locked item survived and is not sent");
            require(rx.requests("/v1/deletion").size() == 1, "B sends no request of its own (A's request covers it)");
            require(b.deletion().view(A).state() == TelemetryClientApi.DeletionState.NONE,
                    "the obligation is not shown as a request of this instance");
            require(set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.WRITE_FAILED,
                    "turning on again is refused while the wipe is unfinished");
            b.haltForSelfTest();
            b = runtime(gameB, storeB, clock); // restart, lock still held
            require(DeletionNote.loadAll(b.layout().deletionDir()).size() == 1
                    && DeletionNote.loadAll(b.layout().deletionDir()).get(0).localDoneAt() == null
                    && !b.consent().anyOn(A), "still owned after a restart; Off on disk");
            require(set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.WRITE_FAILED,
                    "still refused after a restart");
            // the lock goes, but the phase write (local completion) fails
            Path delB = b.layout().deletionDir();
            faults(failWrite(p -> p.startsWith(delB)));
            b.runStartPass();
            b.awaitIdle();
            require(!Files.exists(oldMeta) && DeletionNote.loadAll(delB).get(0).localDoneAt() == null,
                    "wiped, but the phase was not saved: still pending");
            require(set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.WRITE_FAILED,
                    "refused until local completion is durable");
            TelemetryFaults.clearForSelfTest();
            b.haltForSelfTest();
            b = runtime(gameB, storeB, clock); // the replay at start completes and retires the obligation
            require(DeletionNote.loadAll(delB).isEmpty(), "retired once its local steps are durably done");
            clock.advance(Duration.ofMinutes(1));
            require(set(b, TelemetryCategory.AI_USAGE, TelemetryMode.SEND) == TelemetryClientApi.SaveResult.OK,
                    "a new opt-in after the date is allowed");
            String newIid = b.consent().entry(A).iid;
            require(newIid != null && !newIid.equals(iidB), "a new identity");
            rx.clear();
            join(b);
            record(1);
            quit(b);
            List<Req> bundles = rx.requests("/v1/bundle");
            require(!bundles.isEmpty(), "new data is sent");
            for (Req q : bundles) {
                require(newIid.equals(q.header("X-Tel-Instance")) && !old.bundleId().equals(q.header("X-Tel-Bundle")),
                        "only the new opt-in's data");
            }
            b.haltForSelfTest();
            b = runtime(gameB, storeB, clock); // a later start never wipes the newer opt-in
            require(b.consent().anyOn(A) && newIid.equals(b.consent().entry(A).iid), "the newer generation is kept");
        } finally {
            a.haltForSelfTest();
            b.haltForSelfTest();
        }
    }

    // ---- R5 -----------------------------------------------------------------------------------------------------

    static void attemptsReservedDurably(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            rx.answer(q -> q.path().endsWith("/v1/bundle") ? Answer.retryAfter(503, "capacity", 120) : Answer.received());
            rx.clear();
            join(r);
            record(1);
            quit(r); // the quit pass: one 503, counted
            OutboxItem it = only(r);
            require(it.attempts() == 1 && it.nextAttemptAt().equals(clock.instant().plusSeconds(120)),
                    "attempt 1 counted, Retry-After kept: " + it);
            Path meta = r.layout().meta(it);
            Path body = r.layout().body(it);
            // (a) the sidecar cannot be rewritten: no durable reservation, so no request
            faults(failWrite(p -> p.equals(meta)));
            clock.advance(Duration.ofMinutes(10));
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty() && only(r).attempts() == 1,
                    "not sent while its attempt cannot be reserved on disk");
            // (b) the reservation is saved, the answer's bookkeeping is not: the attempt stays counted, Retry-After held
            AtomicInteger writes = new AtomicInteger();
            faults(failWrite(p -> p.equals(meta) && writes.incrementAndGet() >= 2));
            rx.answer(q -> q.path().endsWith("/v1/bundle") ? Answer.retryAfter(429, "player_limit", 7200) : Answer.received());
            Instant deadline = clock.instant().plusSeconds(7200); // the answer's own deadline (a lower bound)
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").size() == 1 && only(r).attempts() == 2,
                    "the reserved attempt is on disk: " + only(r));
            require(only(r).nextAttemptAt().isAfter(deadline),
                    "the reservation on disk covers the two-hour Retry-After its answer could not save: " + only(r));
            TelemetryFaults.clearForSelfTest();
            clock.advance(Duration.ofMinutes(90)); // past the old one-hour hold, before the two-hour Retry-After
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty(), "Retry-After is honoured although its write failed");
            // (c) a restart before the deadline (ZAR-669 S3): zero requests until the two hours have passed; the attempt
            // count on disk stays; the answer never reached disk, so its reservation's cover holds it (fail closed)
            r.haltForSelfTest();
            r = runtime(game, store, clock);
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty() && only(r).attempts() == 2,
                    "a restart never shortens Retry-After: " + only(r));
            clock.advance(Duration.between(clock.instant(), deadline).minusMinutes(1)); // one minute before the deadline
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty(), "nothing before the original deadline");
            clock.advance(Duration.ofMinutes(2)); // the deadline has passed; the unrecorded answer still holds it
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty(), "an answer that never reached disk keeps its cover");
            clock.advance(Duration.between(clock.instant(), only(r).nextAttemptAt()).plusMinutes(1));
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").size() == 1 && only(r).attempts() == 3,
                    "after the deadline and its cover: one request, counted on: " + only(r));
            // (d) the eighth attempt is deferred and the item cannot be removed: exhausted on disk, never sent again
            OutboxItem cur = only(r);
            OutboxItem seven = cur;
            while (seven.attempts() < 7) {
                seven = seven.afterAttempt("503", clock.instant());
            }
            require(r.layout().update(seven), "attempt 7 on disk");
            faults(failDelete(p -> p.equals(meta) || p.equals(body)));
            rx.answer(q -> q.path().endsWith("/v1/bundle") ? Answer.retryAfter(503, "capacity", 60) : Answer.received());
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").size() == 1 && only(r).attempts() == 8,
                    "the eighth request; its exhausted state is on disk although the removal failed");
            clock.advance(Duration.ofDays(2));
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty(), "never sent again");
            r.haltForSelfTest();
            r = runtime(game, store, clock);
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty() && Files.exists(body), "not after a restart; still locked");
            int droppedBefore = r.layout().state().account(A).droppedUnsent;
            TelemetryFaults.clearForSelfTest();
            r.runStartPass();
            r.awaitIdle();
            require(r.layout().items().isEmpty() && rx.requests("/v1/bundle").isEmpty()
                    && r.layout().state().account(A).droppedUnsent == droppedBefore + 1, "dropped once, counted once");
        } finally {
            r.haltForSelfTest();
        }
    }

    /**
     * ZAR-669 S3, the daily cap: a {@code 429 player_limit} whose {@code Retry-After} points to the next 00:00 UTC
     * (almost a whole day away) is answered while the sidecar cannot be rewritten, then the game restarts. No request
     * is made before the next UTC day across the restart; the attempt stays counted; after the reservation's cover the
     * item is sent once more.
     */
    static void nextDayDeferral(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = new TestClock(Instant.parse("2026-11-22T00:05:00.000Z"));
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r = runtime(game, store, clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            join(r);
            record(1);
            quit(r); // the receiver is down: attempt 1 counted, normal backoff
            OutboxItem first = only(r);
            require(first.attempts() == 1, "attempt 1: " + first);
            Path meta = r.layout().meta(first);
            rx.up();
            clock.advance(Duration.between(clock.instant(), first.nextAttemptAt()).plusSeconds(1));
            Instant nextDay = Instant.parse("2026-11-23T00:00:00.000Z");
            long untilNextDay = Duration.between(clock.instant(), nextDay).getSeconds();
            require(untilNextDay > 23 * 3600, "the daily cap's deadline is almost a day away: " + untilNextDay);
            rx.answer(q -> q.path().endsWith("/v1/bundle")
                    ? Answer.retryAfter(429, "player_limit", untilNextDay) : Answer.received());
            AtomicInteger writes = new AtomicInteger();
            faults(failWrite(p -> p.equals(meta) && writes.incrementAndGet() >= 2)); // reservation ok, answer fails
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").size() == 1 && only(r).attempts() == 2
                    && only(r).nextAttemptAt().isAfter(nextDay), "attempt 2 reserved past the next UTC day: " + only(r));
            TelemetryFaults.clearForSelfTest();
            r.haltForSelfTest();
            r = runtime(game, store, clock);
            for (Duration step : List.of(Duration.ofMinutes(1), Duration.ofHours(12), Duration.ofHours(11))) {
                clock.advance(step);
                rx.clear();
                r.runStartPass();
                r.awaitIdle();
                require(clock.instant().isBefore(nextDay) && rx.requests("/v1/bundle").isEmpty()
                        && only(r).attempts() == 2, "nothing before the next UTC day at " + clock.instant());
            }
            r.haltForSelfTest();
            r = runtime(game, store, clock);
            clock.advance(Duration.between(clock.instant(), only(r).nextAttemptAt()).plusMinutes(1));
            rx.answer(q -> Answer.stored());
            rx.clear();
            r.runStartPass();
            r.awaitIdle();
            require(clock.instant().isAfter(nextDay) && rx.requests("/v1/bundle").size() == 1
                    && r.layout().items().isEmpty(), "sent once after the next UTC day and the cover");
        } finally {
            r.haltForSelfTest();
        }
    }

    // ---- R6 -----------------------------------------------------------------------------------------------------

    static void physicalCapacity(Path dir) {
        Instant now = Instant.parse("2026-11-22T10:00:00.000Z");
        Path telemetry = dir.resolve("telemetry");
        Outbox o = new Outbox(telemetry);
        String iid = TelemetryIds.newUuid4();
        for (int i = 0; i < Outbox.MAX_FILES; i++) {
            require(o.add(plantedItem(iid, now.plusMillis(i), Map.of(TelemetryCategory.AI_USAGE, 1L)),
                    BundleWriter.gzip(("b" + i).getBytes(StandardCharsets.UTF_8)), now).stored(), "fill " + i);
        }
        // (a) every body is locked: nothing is freed, nothing is admitted, nothing is dropped on paper
        faults(failDelete(p -> p.getFileName().toString().endsWith(".tel.gz")));
        for (int k = 0; k < 3; k++) {
            long t0 = System.nanoTime();
            Outbox.AddResult r = o.add(plantedItem(iid, now.plusSeconds(10 + k), Map.of()), BundleWriter.gzip(
                    "new".getBytes(StandardCharsets.UTF_8)), now);
            require(!r.stored() && r.dropped() == 0 && o.usage().files() == Outbox.MAX_FILES
                    && o.items().size() == Outbox.MAX_FILES, "bodies locked: refused, nothing lost: " + r);
            require((System.nanoTime() - t0) / 1_000_000L < 5000, "bounded");
        }
        // (b) one victim's sidecar is locked: its data goes, its leftover keeps counting; never above the cap
        OutboxItem oldest = o.items().get(0);
        Path oldestMeta = o.meta(oldest);
        faults(failDelete(p -> p.equals(oldestMeta)));
        Outbox.AddResult r1 = o.add(plantedItem(iid, now.plusSeconds(20), Map.of()),
                BundleWriter.gzip("new".getBytes(StandardCharsets.UTF_8)), now);
        require(!r1.stored() && r1.dropped() == 1 && Files.exists(oldestMeta) && !Files.exists(o.body(oldest))
                && o.usage().files() == Outbox.MAX_FILES, "a partial removal frees nothing on paper: " + r1);
        for (int k = 0; k < 4; k++) {
            o.add(plantedItem(iid, now.plusSeconds(30 + k), Map.of()),
                    BundleWriter.gzip(("more" + k).getBytes(StandardCharsets.UTF_8)), now);
            require(o.usage().files() <= Outbox.MAX_FILES && Files.exists(oldestMeta),
                    "repeated admissions never exceed the file cap: " + o.usage());
        }
        // (c) restart: a new layout on the same folder accounts the same physical files
        Outbox o2 = new Outbox(telemetry);
        require(o2.usage().equals(o.usage()), "the bound survives a restart: " + o2.usage());
        TelemetryFaults.clearForSelfTest();
        int droppedBefore = o2.state().account(A).droppedUnsent;
        Outbox.AddResult r3 = o2.add(plantedItem(iid, now.plusSeconds(40), Map.of()),
                BundleWriter.gzip("last".getBytes(StandardCharsets.UTF_8)), now);
        require(r3.stored() && !Files.exists(oldestMeta) && o2.usage().files() <= Outbox.MAX_FILES,
                "the leftover is reclaimed first: " + r3);
        require(o2.state().account(A).droppedUnsent == droppedBefore + r3.dropped(), "only real items count as dropped");
        // (d) the byte cap counts the bodies actually on disk
        Path bodies = o2.outboxDir();
        long onDisk = 0;
        try (var s = Files.list(bodies)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (p.getFileName().toString().endsWith(".tel.gz")) {
                    onDisk += Files.size(p);
                }
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        require(o2.usage().bytes() == onDisk, "bytes are the real body sizes: " + o2.usage() + " vs " + onDisk);
    }

    /**
     * The runtime path: a session's finalisation meets a full outbox whose oldest sidecar cannot be deleted. The
     * first admission is refused (the slot is free only on paper) and the session stays owned; the quit pass's retry
     * reclaims a real slot. Two drops prove the leftover was never counted as freed room.
     */
    static void physicalCapacityRuntime(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = clock();
        TelemetryRuntime r = runtime(game, store(dir), clock);
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            String iid = r.consent().entry(A).iid;
            Map<TelemetryCategory, Long> gens = Map.of(TelemetryCategory.AI_USAGE,
                    r.consent().entry(A).generation(TelemetryCategory.AI_USAGE));
            Outbox o = r.layout();
            for (int i = 0; i < Outbox.MAX_FILES; i++) {
                o.add(plantedItem(iid, clock.instant().minusSeconds(100 - i), gens),
                        BundleWriter.gzip(("f" + i).getBytes(StandardCharsets.UTF_8)), clock.instant());
            }
            OutboxItem oldest = o.items().get(0);
            Path oldestMeta = o.meta(oldest);
            faults(failDelete(p -> p.equals(oldestMeta)));
            join(r);
            record(1);
            String sid = o.state().openSession.get("session_id").getAsString();
            quit(r); // finalisation refused once, then the quit pass retries the pending close
            require(!flag(r, "pending_close") && o.findBySession(sid, OutboxItem.KIND_SESSION) != null,
                    "stored by the retry");
            require(o.usage().files() <= Outbox.MAX_FILES && Files.exists(oldestMeta) && !Files.exists(o.body(oldest)),
                    "within the physical cap; the leftover still counts: " + o.usage());
            require(o.state().account(A).droppedUnsent == 2,
                    "the partially removed item did not free room on paper: a second real drop was needed: "
                            + o.state().account(A).droppedUnsent);
        } finally {
            r.haltForSelfTest();
        }
    }

    // ---- R7 -----------------------------------------------------------------------------------------------------

    static void asyncStartLifecycle(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.down();
        TestClock clock = clock();
        TelemetryAccountFiles store = store(dir);
        TelemetryRuntime r0 = runtime(game, store, clock);
        set(r0, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
        join(r0);
        record(1);
        quit(r0); // one bundle waits from an earlier run
        r0.haltForSelfTest();
        TelemetryRuntime r = null;
        try {
            // the player joins while the runtime is still being built in the background
            rx.up();
            rx.clear();
            TelemetryRuntime.resetClientWorldForSelfTest();
            List<Runnable> queued = new ArrayList<>();
            TelemetryRuntime.startClientAsync(() -> new FakeEnv(game, ACCOUNT_A, store, clock), queued::add);
            TelemetryRuntime.clientJoined("singleplayer", "en_us", null, List.of("AsyncGuest01"));
            require(TelemetryRuntime.current() == null && queued.size() == 1, "not published yet");
            clock.advance(Duration.ofMinutes(11)); // the waiting bundle is due again (its backoff after attempt 1)
            queued.get(0).run(); // the background start completes after the join
            r = TelemetryRuntime.current();
            require(r != null, "published");
            r.awaitIdle();
            require(r.inWorld() && flag(r, "session_open") && TelemetryRecorder.isArmed(),
                    "the join is reconciled at publication: the session is armed");
            require(r.layout().spoolSessions().size() == 1, "exactly one session: " + r.layout().spoolSessions());
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").isEmpty(), "nothing is sent while the player is in a world");
            record(1);
            r.flushNow();
            TelemetryRuntime.clientQuit("save_quit");
            r.awaitIdle();
            require(!r.inWorld() && rx.requests("/v1/bundle").size() == 2,
                    "after the quit: the waiting bundle and this session: " + rx.requests("/v1/bundle").size());
            r.haltForSelfTest();
            // join and quit both happen before the start completes: no session, the start pass may send
            rx.down();
            TelemetryRuntime w = runtime(game, store, clock);
            join(w);
            record(1);
            quit(w);
            w.haltForSelfTest();
            rx.up();
            rx.clear();
            TelemetryRuntime.resetClientWorldForSelfTest();
            queued.clear();
            TelemetryRuntime.startClientAsync(() -> new FakeEnv(game, ACCOUNT_A, store, clock), queued::add);
            TelemetryRuntime.clientJoined("singleplayer", "en_us", null, List.of());
            TelemetryRuntime.clientQuit("save_quit");
            clock.advance(Duration.ofMinutes(11)); // the new waiting bundle is due again
            queued.get(0).run();
            r = TelemetryRuntime.current();
            require(r != null, "published");
            r.awaitIdle();
            require(!r.inWorld() && !flag(r, "session_open"), "join then quit before publication: out of a world");
            r.runStartPass();
            r.awaitIdle();
            require(rx.requests("/v1/bundle").size() == 1, "out of the world: the waiting bundle goes");
            r.haltForSelfTest();
            r = null;
            // a start that fails leaves the hooks harmless
            TelemetryRuntime.resetClientWorldForSelfTest();
            queued.clear();
            TelemetryRuntime.startClientAsync(() -> {
                throw new IllegalStateException("no game folder");
            }, queued::add);
            TelemetryRuntime.clientJoined("singleplayer", "en_us", null, List.of());
            queued.get(0).run();
            TelemetryRuntime.clientQuit("save_quit");
            TelemetryRuntime.clientStopping();
            require(TelemetryRuntime.current() == null, "nothing published after a failed start");
        } finally {
            if (r != null) {
                r.haltForSelfTest();
            }
            TelemetryRuntime.resetClientWorldForSelfTest();
        }
    }

    // ---- R8 -----------------------------------------------------------------------------------------------------

    /** A probe like the client glue's: the host's preference read through the real resolver, changeable mid-session. */
    private static TelemetryRuntime.LanguageProbe probe(ResourceManager rm, String gameLang,
                                                        AtomicReference<HostRetrieval> host) {
        return new TelemetryRuntime.LanguageProbe() {
            @Override
            public List<TelemetryRecord> probe() {
                return TelemetryTranslationProbe.languageProbe(rm, gameLang, host.get());
            }

            @Override
            public Object retrievalPreference() {
                return host.get();
            }
        };
    }

    static void retrievalPreference(Path dir, StubReceiver rx) {
        Path game = dir.resolve("game");
        rx.configure(game);
        rx.up();
        rx.clear();
        ResourceManager rm = TelemetryRevisionSelfTest.resources(Map.of(
                "playerengine:lang/en_us.json", "{\"pe.one\":\"One\"}",
                "playerengine:lang/de_de.json", "{\"pe.one\":\"Eins\"}",
                "player2npc:lang/en_us.json", "{\"screen.player2npc.ui.tab.telemetry\":\"Telemetry\"}",
                "player2npc:lang/de_de.json", "{\"screen.player2npc.ui.tab.telemetry\":\"Telemetrie\"}"));
        ProductionLocaleCatalogLoader.LoadResult catalog =
                ProductionLocaleCatalogLoader.load(TelemetryRevision2SelfTest.class.getClassLoader());
        CommandLocalePolicy.Resolution explicit = CommandLocalePolicy.resolve(ACCOUNT_A, "es_es", "de_de", true, catalog, 0);
        CommandLocalePolicy.Resolution follow = CommandLocalePolicy.resolve(ACCOUNT_A, "follow_minecraft", "fr_fr", true,
                catalog, 0);
        CommandLocalePolicy.Resolution killed = CommandLocalePolicy.resolve(ACCOUNT_A, "es_es", "de_de", false, catalog, 0);
        AtomicReference<HostRetrieval> host = new AtomicReference<>(HostRetrieval.of(explicit));
        TelemetryRuntime r = runtime(game, store(dir), clock());
        try {
            set(r, TelemetryCategory.AI_USAGE, TelemetryMode.SEND);
            set(r, TelemetryCategory.LANGUAGE, TelemetryMode.SEND);
            // game language de_de, explicit command language es_es, no command run in the session
            r.onJoin("singleplayer", "de_de", probe(rm, "de_de", host));
            r.awaitIdle();
            quit(r);
            JsonObject s1 = summaryOfOnlyBundle(rx);
            require(validate(contractJson("tel-summary.schema.json"), s1).isEmpty(), "summary valid");
            JsonObject l1 = s1.getAsJsonObject("language");
            HostRetrieval h1 = HostRetrieval.of(explicit);
            require(l1 != null && "de_de".equals(l1.get("game_lang").getAsString())
                    && h1.locale().equals(l1.get("retrieval_locale").getAsString())
                    && h1.resolution().equals(l1.get("locale_resolution").getAsString()),
                    "L1 is the host's resolution, not the game-language projection: " + l1 + " vs " + h1);
            if (!explicit.isFallback()) {
                require("es_es".equals(l1.get("retrieval_locale").getAsString())
                        && "explicit".equals(l1.get("locale_resolution").getAsString()), "the explicit preference: " + l1);
            }
            // the preference changes during a session without any command
            rx.clear();
            r.onJoin("singleplayer", "de_de", probe(rm, "de_de", host));
            r.awaitIdle();
            host.set(HostRetrieval.of(follow));
            r.checkLanguageNow();
            r.awaitIdle();
            quit(r);
            JsonObject l2 = summaryOfOnlyBundle(rx).getAsJsonObject("language");
            HostRetrieval h2 = HostRetrieval.of(follow);
            require(h2.locale().equals(l2.get("retrieval_locale").getAsString())
                    && h2.resolution().equals(l2.get("locale_resolution").getAsString()),
                    "a preference change is recorded at the change: " + l2 + " vs " + h2);
            // the operator's switch forces English: reported as the fallback, never as the preference
            host.set(HostRetrieval.of(killed));
            rx.clear();
            r.onJoin("singleplayer", "de_de", probe(rm, "de_de", host));
            r.awaitIdle();
            quit(r);
            JsonObject l3 = summaryOfOnlyBundle(rx).getAsJsonObject("language");
            require("en_us".equals(l3.get("retrieval_locale").getAsString())
                    && "fallback_en".equals(l3.get("locale_resolution").getAsString()), "fallback reported: " + l3);
            // ZAR-669 S4: a remote server keeps the owner's command-language setting to itself (the client glue's
            // probe has no host preference there): both retrieval facts are "unavailable", never the game language
            // as a guess; the rest of L1 is collected as before, and the event carries the same allowlisted values
            rx.clear();
            r.onJoin("remote", "de_de", probe(rm, "de_de", new AtomicReference<>()));
            r.awaitIdle();
            r.checkLanguageNow(); // the periodic check finds no preference to report either
            r.awaitIdle();
            quit(r);
            JsonObject s4 = summaryOfOnlyBundle(rx);
            List<String> errors = validate(contractJson("tel-summary.schema.json"), s4);
            require(errors.isEmpty(), "the remote summary is valid against tel-summary: " + errors);
            JsonObject l4 = s4.getAsJsonObject("language");
            require(l4 != null && "de_de".equals(l4.get("game_lang").getAsString())
                    && "unavailable".equals(l4.get("retrieval_locale").getAsString())
                    && "unavailable".equals(l4.get("locale_resolution").getAsString())
                    && l4.get("consent_translation_reviewed").getAsBoolean()
                    && l4.getAsJsonObject("by_locale").size() == 0, "remote: unavailable, not a guess: " + l4);
            JsonObject ev = sessionSummaryProperties(rx);
            JsonObject allowed = contractJson("events-allowlist.json").getAsJsonObject("events")
                    .getAsJsonObject("session_summary").getAsJsonObject("properties");
            for (String k : List.of("retrieval_locale", "locale_resolution")) {
                require(ev.has(k) && "unavailable".equals(ev.get(k).getAsString()), "session_summary " + k + ": " + ev);
                require(allowed.getAsJsonObject(k).getAsJsonArray("enum")
                        .contains(new com.google.gson.JsonPrimitive("unavailable")), "allowlisted value for " + k);
            }
        } finally {
            r.haltForSelfTest();
        }
    }

    /** The properties of the {@code session_summary} event of the only bundle sent. */
    private static JsonObject sessionSummaryProperties(StubReceiver rx) {
        List<Req> bundles = rx.requests("/v1/bundle");
        require(bundles.size() == 1, "one bundle: " + bundles.size());
        for (var e : envelopeOf(bundles.get(0).body()).getAsJsonArray("events")) {
            JsonObject o = e.getAsJsonObject();
            if ("session_summary".equals(o.get("event").getAsString())) {
                return o.getAsJsonObject("properties");
            }
        }
        throw new AssertionError("no session_summary event");
    }
}
