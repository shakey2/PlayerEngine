package com.player2.playerengine.telemetry.outbox;

import com.player2.playerengine.telemetry.TelemetryFaults;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.bundle.BundleWriter;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Stream;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;

/**
 * Outbox bounds (plan 8.5): at most 24 files and 8 MiB, drop order (expired first, then oldest session/recovered,
 * then oldest crash), 30 days and 8 attempts, sidecar round trip, {@code sent/} last 5, export cap and count (waiting
 * and sent only), startup cleanup of stale tmp and orphans, the start-up sweep of a {@code local/} folder left by the
 * removed "Keep on this computer" choice (telemetry-qa-plan D3: whole folder, nothing outside the root, a failed sweep
 * reported and retried while the other steps still run); deletion notes are never touched by caps.
 */
public final class OutboxSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";
    private static final String B = "2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77";

    private OutboxSelfTest() {
    }

    public static void run() {
        Path root = tempDir("outbox");
        try {
            Outbox o = new Outbox(root.resolve("telemetry"));
            Instant t0 = Instant.parse("2026-11-01T00:00:00.000Z");
            // sidecar round trip
            OutboxItem first = item(A, "session", t0);
            require(o.add(first, new byte[100], t0).stored(), "stored");
            OutboxItem back = o.items().get(0);
            require(back.account().equals(A) && back.iid().equals(first.iid()) && back.bytes() == 100
                    && back.categories().equals(first.categories()) && back.envelopeBytes() == 40, "sidecar round trip");
            // a crash item, then fill to 24 files: the oldest session item is dropped first, crash kept
            OutboxItem crash = item(A, "crash", t0.plusSeconds(1));
            o.add(crash, new byte[100], t0.plusSeconds(1));
            for (int i = 0; i < 22; i++) {
                o.add(item(B, "session", t0.plusSeconds(10 + i)), new byte[100], t0.plusSeconds(10 + i));
            }
            require(o.items().size() == 24, "24 files");
            Outbox.AddResult r = o.add(item(B, "session", t0.plusSeconds(100)), new byte[100], t0.plusSeconds(100));
            require(r.stored() && r.dropped() == 1 && o.items().size() == 24, "25th item drops one");
            require(o.items().stream().noneMatch(i -> i.bundleId().equals(first.bundleId())), "oldest session dropped first");
            require(o.items().stream().anyMatch(i -> i.bundleId().equals(crash.bundleId())), "crash kept before sessions run out");
            require(o.state().account(A).droppedUnsent == 1, "drop counted as dropped_unsent for its account");

            // 8 MiB cap by bytes
            Outbox big = new Outbox(root.resolve("big"));
            for (int i = 0; i < 16; i++) {
                big.add(item(A, "session", t0.plusSeconds(i)), new byte[512 * 1024], t0.plusSeconds(i));
            }
            require(big.items().size() == 16, "16 x 512 KiB = 8 MiB fits");
            big.add(item(A, "session", t0.plusSeconds(99)), new byte[512 * 1024], t0.plusSeconds(99));
            long total = big.items().stream().mapToLong(OutboxItem::bytes).sum();
            require(total <= Outbox.MAX_TOTAL_BYTES && big.items().size() == 16, "8 MiB cap holds");

            // expiry: 30 days and 8 attempts are dropped first
            Outbox ex = new Outbox(root.resolve("expiry"));
            OutboxItem old = item(A, "session", t0);
            ex.add(old, new byte[10], t0);
            OutboxItem tried = item(A, "crash", t0.plusSeconds(5));
            ex.add(tried, new byte[10], t0.plusSeconds(5));
            for (int i = 0; i < 8; i++) {
                tried = tried.afterAttempt("timeout", null);
            }
            ex.update(tried);
            int dropped = ex.dropExpired(t0.plus(Duration.ofDays(31)));
            require(dropped == 2 && ex.items().isEmpty(), "30 days / 8 attempts dropped");

            // sent/: last 5 copies and index
            for (int i = 0; i < 7; i++) {
                OutboxItem s = item(i % 2 == 0 ? A : B, "session", t0.plusSeconds(200 + i));
                ex.add(s, BundleWriter.gzip(("x" + i).getBytes()), t0);
                ex.markSent(ex.items().get(0), t0.plusSeconds(300));
            }
            require(ex.sentIndex().size() == Outbox.SENT_MAX_ITEMS, "sent index keeps 5");
            require(Outbox.listFiles(ex.sentDir(), "*.tel.gz").size() == 5, "5 sent copies");
            require(ex.state().account(A).lastSentAt != null, "last_sent_at recorded");

            // fixture: a local/ folder written while "Keep on this computer" existed (nothing writes it any more)
            Path legacy = ex.localDir().resolve(TelemetryIds.acct8(A) + "-" + TelemetryIds.newUuid4() + ".json.gz");
            Path legacyNested = ex.localDir().resolve("sub").resolve(TelemetryIds.acct8(A) + "-x.json.gz");
            write(legacy, "old local-only data");
            write(legacyNested, "old local-only data");

            // export: a readable copy of waiting and sent data only, at most 3 folders
            ex.add(item(A, "session", t0.plusSeconds(400)), BundleWriter.gzip("hello".getBytes()), t0);
            for (int i = 0; i < 4; i++) {
                Outbox.Export e = ex.export(A, t0.plusSeconds(500 + i));
                require(e.ok() && e.folder() != null && Files.isDirectory(e.folder()), "export folder");
                for (String name : filesIn(e.folder())) {
                    require(name.startsWith("waiting-") || name.startsWith("sent-"), "export holds waiting and sent only");
                }
                require(filesIn(e.folder()).stream().anyMatch(n -> n.startsWith("waiting-"))
                        && filesIn(e.folder()).stream().anyMatch(n -> n.startsWith("sent-")), "waiting and sent exported");
            }
            require(Outbox.listDirs(ex.exportDir()).size() == Outbox.EXPORT_MAX_FOLDERS, "at most 3 exports");

            // startup cleanup: stale tmp (older than 1 h) and orphan bodies go; notes stay
            Path staleTmp = ex.outboxDir().resolve("x.tel.gz.tmp");
            Path freshTmp = ex.deletionDir().resolve("y.json.tmp");
            Path orphan = ex.outboxDir().resolve(TelemetryIds.newUuid4() + ".tel.gz");
            Path note = ex.deletionDir().resolve(TelemetryIds.newUuid4() + ".json");
            write(staleTmp, "t");
            write(freshTmp, "t");
            write(orphan, "o");
            write(note, "{}");
            // a file next to the telemetry root (outside it) must survive every sweep byte for byte
            Path sibling = root.resolve("next-to-telemetry-root.txt");
            write(sibling, "not usage data");
            byte[] siblingBytes = Files.readAllBytes(sibling);
            FileTime siblingTime = Files.getLastModifiedTime(sibling);
            Instant now = Instant.now();
            Files.setLastModifiedTime(staleTmp, FileTime.from(now.minus(Duration.ofHours(2))));
            Files.setLastModifiedTime(orphan, FileTime.from(now.minus(Duration.ofHours(2))));

            // a failed sweep: one file under local/ refuses deletion; the residual is reported (false), the other
            // steps still ran, and the next start (fault cleared) removes local/
            TelemetryFaults.installForSelfTest(new TelemetryFaults.Plan() {
                @Override
                public boolean failDelete(Path target) {
                    return target.equals(legacyNested);
                }
            });
            boolean swept;
            try {
                swept = ex.startupCleanup(now);
            } finally {
                TelemetryFaults.clearForSelfTest();
            }
            require(!swept && Files.exists(ex.localDir()) && Files.exists(legacyNested), "a failed sweep is reported");
            require(!Files.exists(legacy), "the rest of local/ is swept");
            require(!Files.exists(staleTmp) && Files.exists(freshTmp), "stale tmp removed, fresh kept");
            require(!Files.exists(orphan), "orphan body removed");
            require(Files.exists(note), "deletion notes are never cleaned up");
            require(ex.export(A, now).ok() && filesIn(ex.export(A, now.plusSeconds(1)).folder()).stream()
                    .allMatch(n -> n.startsWith("waiting-") || n.startsWith("sent-")), "a residue is never exported");

            require(ex.startupCleanup(now), "the next start removes local/");
            require(!Files.exists(ex.localDir()), "local/ gone");
            require(ex.startupCleanup(now), "idempotent without local/");
            require(Files.exists(ex.root()) && Files.exists(ex.outboxDir()), "the telemetry root itself stays");
            require(Arrays.equals(Files.readAllBytes(sibling), siblingBytes)
                    && Files.getLastModifiedTime(sibling).equals(siblingTime), "nothing outside the root is touched");
            require(!ex.deleteNote(root.resolve("elsewhere.json")), "deleteNote refuses paths outside deletion/");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        } finally {
            deleteTree(root);
        }
    }

    static OutboxItem item(String account, String kind, Instant created) {
        return new OutboxItem(TelemetryIds.newUuid4(), TelemetryIds.newUuid4(), account, TelemetryIds.newUuid4(), kind,
                0, null, created, null, EnumSet.of(TelemetryCategory.AI_USAGE), 40, 0, true);
    }

    private static List<String> filesIn(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).toList();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    static List<OutboxItem> items(Outbox o) {
        return o.items();
    }
}
