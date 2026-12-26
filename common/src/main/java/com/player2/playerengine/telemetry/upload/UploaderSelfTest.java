package com.player2.playerengine.telemetry.upload;

import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Answer;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.Req;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.StubReceiver;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.TestClock;
import com.player2.playerengine.telemetry.TelemetryEndpointResolver;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.deletion.DeletionNote;
import com.player2.playerengine.telemetry.outbox.Outbox;
import com.player2.playerengine.telemetry.outbox.OutboxItem;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;

/**
 * The one sending path against a local receiver (plan 8.3, 8.4; {@code contract/receiver-api.md}), through the real
 * {@link TelemetryHttp}: headers, every answer class (200, 410 deleted/stale, 400/422 rejected, 403, 426, 429/503
 * with {@code Retry-After}, other/non-JSON with backoff), no redirects followed, at most 8 requests per pass, the
 * stop flag, cancellation, the address rules, and the deletion answers.
 */
public final class UploaderSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";

    private UploaderSelfTest() {
    }

    public static void run() {
        endpointRules();
        Path root = tempDir("uploader");
        try (StubReceiver rx = new StubReceiver()) {
            TestClock clock = new TestClock(Instant.parse("2026-11-22T10:00:00.000Z"));
            Uploader up = new Uploader(new TelemetryHttp(), "1.4.0", clock);
            TelemetryEndpointResolver.Endpoint ep = TelemetryEndpointResolver.fromUrl(rx.base().toString(), true);
            require(ep.valid(), "loopback http is allowed for a test receiver");
            Outbox o = new Outbox(root.resolve("telemetry"));
            Listener l = new Listener();

            // 200: stored -> sent/, headers exact
            OutboxItem i1 = add(o, clock.instant());
            require(up.sendBundle(ep, o, i1, () -> false, l) == Uploader.BundleOutcome.STORED, "200 stored");
            Req r = rx.requests("/v1/bundle").get(0);
            require("application/gzip".equals(r.header("Content-Type")) && "tel/1".equals(r.header("X-Tel-Schema"))
                    && A.equals(r.header("X-Tel-Account")) && i1.iid().equals(r.header("X-Tel-Instance"))
                    && i1.bundleId().equals(r.header("X-Tel-Bundle")) && "40".equals(r.header("X-Tel-Envelope-Bytes"))
                    && "1.4.0".equals(r.header("X-Tel-Mod-Version"))
                    && "PlayerEngineTelemetry/1.4.0".equals(r.header("User-Agent"))
                    && TelemetryIds.parseInstant(r.header("X-Tel-Sent-At")) != null, "bundle headers: " + r.headers());
            require(r.header("Authorization") == null && r.header("Cookie") == null, "no Player2 or cookie headers");
            require(o.items().isEmpty() && o.sentIndex().size() == 1, "removed and copied to sent/");

            // 410 deleted / stale -> removed, no retry
            rx.answer(q -> Answer.error(410, "deleted"));
            require(up.sendBundle(ep, o, add(o, clock.instant()), () -> false, l) == Uploader.BundleOutcome.DELETED, "410 deleted");
            rx.answer(q -> Answer.error(410, "stale"));
            require(up.sendBundle(ep, o, add(o, clock.instant()), () -> false, l) == Uploader.BundleOutcome.STALE, "410 stale");
            require(o.items().isEmpty(), "410 items removed");
            // 422 rejected -> removed and counted with the code
            rx.answer(q -> Answer.error(422, "too_many_events"));
            require(up.sendBundle(ep, o, add(o, clock.instant()), () -> false, l) == Uploader.BundleOutcome.REJECTED, "422");
            require(l.rejected.contains("422:too_many_events") && o.items().isEmpty(), "rejected counted with its code");
            // 403 -> removed, listener turns the account off
            rx.answer(q -> Answer.error(403, "account_not_eligible"));
            up.sendBundle(ep, o, add(o, clock.instant()), () -> false, l);
            require(l.notEligible.contains(A), "403 reported");
            // 503 + Retry-After -> kept, deferred no earlier than Retry-After; the request counts as an attempt (T15)
            rx.answer(q -> Answer.retryAfter(503, "capacity", 120));
            OutboxItem d = add(o, clock.instant());
            require(up.sendBundle(ep, o, d, () -> false, l) == Uploader.BundleOutcome.DEFERRED, "503 deferred");
            OutboxItem dd = o.items().get(0);
            require(dd.attempts() == 1 && dd.nextAttemptAt().equals(clock.instant().plusSeconds(120)),
                    "Retry-After honoured and the attempt counted");
            o.removeItem(dd);
            // non-JSON 502 -> kept, backoff 10 min after the first failed attempt
            rx.down();
            OutboxItem u = add(o, clock.instant());
            require(up.sendBundle(ep, o, u, () -> false, l) == Uploader.BundleOutcome.RETRY, "unknown answer retries");
            OutboxItem uu = o.items().get(0);
            require(uu.attempts() == 1 && uu.nextAttemptAt().equals(clock.instant().plus(Duration.ofMinutes(10))),
                    "backoff 10 min after attempt 1");
            // 200 without stored:true is not success
            rx.answer(q -> new Answer(200, "<html>ok</html>", Map.of()));
            require(up.sendBundle(ep, o, uu, () -> false, l) == Uploader.BundleOutcome.RETRY, "200 without stored:true retries");
            o.removeItem(o.items().get(0));
            // redirects are never followed
            rx.answer(q -> new Answer(302, "", Map.of("Location", "http://127.0.0.1:1/elsewhere")));
            OutboxItem red = add(o, clock.instant());
            require(up.sendBundle(ep, o, red, () -> false, l) == Uploader.BundleOutcome.RETRY, "302 not followed");
            o.removeItem(o.items().get(0));
            // 426 -> listener, pass stops
            rx.answer(q -> Answer.error(426, "mod_too_old"));
            add(o, clock.instant());
            add(o, clock.instant().plusMillis(1));
            rx.clear();
            Uploader.PassResult pr = up.uploadPass(ep, o, it -> true, () -> false, a -> () -> false, l);
            require(l.modTooOld && pr.requests() == 1 && pr.stoppedEarly(), "426 ends the pass");
            o.removeIf(it -> true);

            // pass limits: at most 8 requests; the stop flag (joined a world) ends the pass
            rx.up();
            for (int i = 0; i < 10; i++) {
                add(o, clock.instant().plusMillis(i));
            }
            rx.clear();
            Uploader.PassResult p1 = up.uploadPass(ep, o, it -> true, () -> false, a -> () -> false, l);
            require(p1.requests() == 8 && p1.stored() == 8 && o.items().size() == 2, "8 requests per pass");
            AtomicBoolean inWorld = new AtomicBoolean(true);
            Uploader.PassResult p2 = up.uploadPass(ep, o, it -> true, inWorld::get, a -> () -> false, l);
            require(p2.requests() == 0 && o.items().size() == 2, "nothing is sent while in a world");
            Uploader.PassResult p3 = up.uploadPass(ep, o, it -> false, () -> false, a -> () -> false, l);
            require(p3.requests() == 0, "items refused by the gate wait");
            // cancellation closes the request
            rx.answer(q -> {
                sleep(3000);
                return Answer.stored();
            });
            AtomicBoolean cancel = new AtomicBoolean();
            Thread canceller = new Thread(() -> {
                sleep(300);
                cancel.set(true);
            });
            canceller.start();
            long start = System.nanoTime();
            require(up.sendBundle(ep, o, o.items().get(0), cancel::get, l) == Uploader.BundleOutcome.CANCELLED, "cancelled");
            require((System.nanoTime() - start) / 1_000_000L < 2500, "cancel does not wait for the answer");
            require(o.items().size() == 2 && o.items().get(0).attempts() == 0, "a cancelled upload is kept, no attempt counted");
            o.removeIf(it -> true);

            // deletion answers
            rx.up();
            rx.clear();
            DeletionNote note = new DeletionNote(TelemetryIds.newUuid4(), DeletionNote.SCOPE_INSTANCE, A, List.of(),
                    clock.instant(), clock.instant(), false, 0, null, null, null);
            require(up.sendDeletion(ep, note, () -> false).outcome() == Uploader.DeletionOutcome.RECEIVED, "202 received");
            Req dr = rx.requests("/v1/deletion").get(0);
            require("application/json".equals(dr.header("Content-Type")) && A.equals(dr.header("X-Tel-Account"))
                    && dr.header("X-Tel-Instance") == null && "1.4.0".equals(dr.header("X-Tel-Mod-Version"))
                    && dr.json().get("test").getAsBoolean(), "deletion headers and test flag");
            rx.answer(q -> new Answer(202, "{}", Map.of()));
            require(up.sendDeletion(ep, note, () -> false).outcome() == Uploader.DeletionOutcome.RETRY,
                    "202 without received:true is not a receipt");
            rx.answer(q -> Answer.error(422, "bad_scope"));
            Uploader.DeletionAnswer rej = up.sendDeletion(ep, note, () -> false);
            require(rej.outcome() == Uploader.DeletionOutcome.REJECTED
                    && rej.retryAt().equals(clock.instant().plus(Duration.ofHours(24))), "4xx: keep, retry after 24 h");
            rx.answer(q -> Answer.retryAfter(429, "player_limit", 3600));
            require(up.sendDeletion(ep, note, () -> false).retryAt().equals(clock.instant().plusSeconds(3600)), "429 Retry-After");
            rx.answer(q -> Answer.error(403, "account_not_eligible"));
            require(up.sendDeletion(ep, note, () -> false).outcome() == Uploader.DeletionOutcome.NOT_ELIGIBLE, "403");
            rx.down();
            require(up.sendDeletion(ep, note, () -> false).outcome() == Uploader.DeletionOutcome.RETRY, "unknown -> retry");
            // no status endpoint is ever called (section 27 Q17)
            for (Req q : rx.requests()) {
                require(q.path().equals("/v1/bundle") || q.path().equals("/v1/deletion"), "only bundle/deletion paths: " + q.path());
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void endpointRules() {
        require(TelemetryEndpointResolver.fromUrl("https://tel.example.workers.dev", false).valid(), "https ok");
        require(!TelemetryEndpointResolver.fromUrl("http://tel.example.workers.dev", false).valid(), "plain http refused");
        require(TelemetryEndpointResolver.fromUrl("http://localhost:8787", false).valid(), "http localhost ok");
        require(!TelemetryEndpointResolver.fromUrl("https://1.2.3.4", false).valid(), "IP host refused");
        require(!TelemetryEndpointResolver.fromUrl("https://user:pw@tel.example.dev", false).valid(), "credentials refused");
        require(!TelemetryEndpointResolver.fromUrl("https://x.dev/" + "a".repeat(200), false).valid(), "> 200 chars refused");
        require(TelemetryEndpointResolver.fromUrl("", false).state() == TelemetryEndpointResolver.State.NONE, "empty = none");
        // Only the release build scripts add the built-in address, to the loader jars: the self-test classpath has
        // none, so no self-test can ever reach a real receiver (backlog M11).
        TelemetryEndpointResolver.Endpoint none = TelemetryEndpointResolver.builtIn();
        require(none.state() == TelemetryEndpointResolver.State.NONE, "no built-in address on the self-test classpath");
        TelemetryEndpointResolver.Endpoint staging = TelemetryEndpointResolver.parse(
                "{\"receiver_url\":\"https://built-in-staging.example.workers.dev\",\"test_marker\":true}".getBytes(StandardCharsets.UTF_8));
        TelemetryEndpointResolver.Endpoint production = TelemetryEndpointResolver.parse(
                "{\"receiver_url\":\"https://built-in-production.example.workers.dev\",\"test_marker\":false}".getBytes(StandardCharsets.UTF_8));
        require(staging.valid() && staging.testMarker(), "built-in staging address is valid and marked as test");
        require(production.valid() && !production.testMarker(), "built-in production address is valid and not test");
        require(TelemetryEndpointResolver.parse("{\"receiver_url\":\"\"}".getBytes(StandardCharsets.UTF_8)).state()
                == TelemetryEndpointResolver.State.INVALID, "built-in file with an empty address is invalid");
        require(TelemetryEndpointResolver.parse("{\"receiver_url\":\"http://tel.example.dev\"}".getBytes(StandardCharsets.UTF_8)).state()
                == TelemetryEndpointResolver.State.INVALID, "built-in file follows the address rules");
        require(TelemetryEndpointResolver.parse("not json".getBytes(StandardCharsets.UTF_8)).state()
                == TelemetryEndpointResolver.State.INVALID, "unreadable built-in file is invalid");
        Path dir = tempDir("endpoint");
        try {
            require(TelemetryEndpointResolver.resolve(dir).state() == TelemetryEndpointResolver.State.NONE,
                    "no file + no built-in address = sending off");
            TelemetryEndpointResolver.Endpoint b = TelemetryEndpointResolver.resolve(dir, staging);
            require(b.valid() && b.testMarker()
                            && b.resolve("/v1/bundle").equals(URI.create("https://built-in-staging.example.workers.dev/v1/bundle")),
                    "no file = built-in address used, with its test marker");
            require(!TelemetryEndpointResolver.resolve(dir, production).testMarker(), "built-in production address is not test");
            com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write(dir.resolve("telemetry_receiver.json"),
                    "{\"receiver_url\":\"ftp://x\"}");
            require(TelemetryEndpointResolver.resolve(dir).state() == TelemetryEndpointResolver.State.INVALID, "invalid file");
            require(TelemetryEndpointResolver.resolve(dir, staging).state() == TelemetryEndpointResolver.State.INVALID,
                    "an invalid game-folder file still wins over the built-in address");
            com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write(dir.resolve("telemetry_receiver.json"),
                    "{\"receiver_url\":\"https://tel.example.workers.dev\",\"test_marker\":true}");
            TelemetryEndpointResolver.Endpoint e = TelemetryEndpointResolver.resolve(dir);
            require(e.valid() && e.testMarker() && e.resolve("/v1/bundle").equals(URI.create("https://tel.example.workers.dev/v1/bundle")),
                    "file address used");
            TelemetryEndpointResolver.Endpoint over = TelemetryEndpointResolver.resolve(dir, production);
            require(over.valid() && !over.testMarker()
                            && over.resolve("/v1/bundle").equals(URI.create("https://built-in-production.example.workers.dev/v1/bundle")),
                    "a public release ignores the game-folder file");
            TelemetryEndpointResolver.Endpoint broken = TelemetryEndpointResolver.parse("not json".getBytes(StandardCharsets.UTF_8));
            require(TelemetryEndpointResolver.resolve(dir, broken).state() == TelemetryEndpointResolver.State.INVALID,
                    "an unreadable built-in address turns sending off instead of falling back to the file");
            TelemetryEndpointResolver.Endpoint tester = TelemetryEndpointResolver.resolve(dir, staging);
            require(tester.valid() && tester.resolve("/v1/bundle").equals(URI.create("https://tel.example.workers.dev/v1/bundle")),
                    "a test build uses the game-folder file");
            com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write(dir.resolve("telemetry_receiver.json"),
                    "{\"receiver_url\":\"https://tel.example.workers.dev\"}");
            require(!TelemetryEndpointResolver.resolve(dir, staging).testMarker(),
                    "a game-folder file without test_marker is not test, even over a staging built-in");
        } finally {
            deleteTree(dir);
        }
    }

    private static OutboxItem add(Outbox o, Instant created) {
        OutboxItem item = new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), A, TelemetryIds.newUuid4(),
                "session", 0, null, created, null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
        require(o.add(item, BundleWriter.gzip("body".getBytes()), created).stored(), "item stored");
        for (OutboxItem i : o.items()) {
            if (i.bundleId().equals(item.bundleId())) {
                return i;
            }
        }
        throw new AssertionError("item not listed");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Listener implements Uploader.Listener {
        final List<String> rejected = new ArrayList<>();
        final List<String> notEligible = new ArrayList<>();
        boolean modTooOld;

        @Override
        public void rejected(String account, String code) {
            rejected.add(code);
        }

        @Override
        public void notEligible(String account) {
            notEligible.add(account);
        }

        @Override
        public void modTooOld() {
            modTooOld = true;
        }
    }
}
