package com.player2.playerengine.telemetry.consent;

import com.player2.playerengine.telemetry.TelemetryIds;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.deleteTree;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.require;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.tempDir;
import static com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport.write;

/**
 * P18 (account-file part): the per-OS folder from injected {@code os.name}/{@code user.home}/environment values,
 * absent/created/read states, every read-failure shape (corrupt, extra key, UUID differing from the name, too large,
 * unusable folder), a lock held elsewhere as a save failure, {@code max(existing, requested)} and two writers at once
 * keeping the later date. Temp folders only ({@link TelemetryAccountFiles#forTests}).
 */
public final class TelemetryAccountFilesSelfTest {
    private static final String A = "f81d4fae-7dec-41d0-a765-00a0c91e6bf6";

    private TelemetryAccountFilesSelfTest() {
    }

    /** A temp-folder store for self-tests in other packages (P10, P15, P17, P18). */
    public static TelemetryAccountFiles tempStore(Path folder) {
        return TelemetryAccountFiles.forTests(folder);
    }

    public static int readCount(TelemetryAccountFiles store) {
        return store.readCount();
    }

    public static int createCount(TelemetryAccountFiles store) {
        return store.createCount();
    }

    public static void run() {
        folders();
        Path root = tempDir("accountfile");
        try {
            states(root.resolve("a"));
            failures(root.resolve("b"));
            lockAndRace(root.resolve("c"));
        } finally {
            deleteTree(root);
        }
    }

    private static void folders() {
        Path w = TelemetryAccountFiles.folderFor("Windows 11", "C:\\Users\\x",
                Map.of("LOCALAPPDATA", "C:\\Users\\x\\AppData\\Local", "USERPROFILE", "C:\\Users\\x"));
        require(w != null && w.equals(Path.of("C:\\Users\\x\\AppData\\Local", "PlayerEngineTelemetry")), "windows folder: " + w);
        Path wf = TelemetryAccountFiles.folderFor("Windows 10", "C:\\Users\\x", Map.of("USERPROFILE", "C:\\Users\\y"));
        require(wf != null && wf.equals(Path.of("C:\\Users\\y", "AppData", "Local", "PlayerEngineTelemetry")),
                "windows fallback folder: " + wf);
        require(TelemetryAccountFiles.folderFor("Windows 10", "C:\\Users\\x", Map.of("LOCALAPPDATA", "relative")) == null,
                "windows: no absolute folder -> none");
        Path mac = TelemetryAccountFiles.folderFor("Mac OS X", "/Users/x", Map.of());
        require(mac != null && mac.equals(Path.of("/Users/x", "Library", "Application Support", "PlayerEngineTelemetry")),
                "mac folder: " + mac);
        Path xdg = TelemetryAccountFiles.folderFor("Linux", "/home/x", Map.of("XDG_DATA_HOME", "/data/x"));
        require(xdg != null && xdg.equals(Path.of("/data/x", "PlayerEngineTelemetry")), "linux XDG folder: " + xdg);
        Path xdgRel = TelemetryAccountFiles.folderFor("Linux", "/home/x", Map.of("XDG_DATA_HOME", "rel/x"));
        require(xdgRel != null && xdgRel.equals(Path.of("/home/x", ".local", "share", "PlayerEngineTelemetry")),
                "linux relative XDG ignored: " + xdgRel);
        require(TelemetryAccountFiles.folderFor("FreeBSD", null, Map.of()) == null, "no home -> no folder");
        require(TelemetryAccountFiles.forTests(null).read(A).state() == TelemetryAccountFiles.State.READ_FAILED,
                "no usable folder is a read failure");
    }

    private static void states(Path folder) {
        TelemetryAccountFiles s = TelemetryAccountFiles.forTests(folder);
        require(s.read(A).state() == TelemetryAccountFiles.State.ABSENT, "absent file is ABSENT (not an error)");
        require(!Files.exists(folder), "read never creates anything");
        TelemetryAccountFiles.Result c = s.readOrCreate(A);
        require(c.state() == TelemetryAccountFiles.State.OK && c.allInstancesAt() == null, "created {uuid}");
        require(Files.exists(folder.resolve("account-" + A + ".json")), "file created");
        Instant t1 = Instant.parse("2026-11-22T10:00:00.000Z");
        Instant t0 = Instant.parse("2026-11-01T10:00:00.000Z");
        require(s.writeAllInstancesAt(A, t1).allInstancesAt().equals(t1), "date written");
        require(s.writeAllInstancesAt(A, t0).allInstancesAt().equals(t1), "max(existing, requested) keeps the later date");
        TelemetryAccountFiles.Result r = s.read(A);
        require(r.state() == TelemetryAccountFiles.State.OK && t1.equals(r.allInstancesAt()), "date read back");
        String other = TelemetryIds.normalize("2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77");
        require(s.read(other).state() == TelemetryAccountFiles.State.ABSENT, "accounts are separate files");
    }

    private static void failures(Path folder) {
        TelemetryAccountFiles s = TelemetryAccountFiles.forTests(folder);
        Path f = folder.resolve("account-" + A + ".json");
        write(f, "{\"uuid\":\"" + A + "\"");
        require(s.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "corrupt file");
        require(s.readOrCreate(A).state() == TelemetryAccountFiles.State.READ_FAILED, "corrupt file is never overwritten by turn-on");
        require(s.writeAllInstancesAt(A, Instant.now()).state() == TelemetryAccountFiles.State.SAVE_FAILED,
                "corrupt file: the date can't be saved");
        write(f, "{\"uuid\":\"" + A + "\",\"extra\":1}");
        require(s.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "extra key");
        write(f, "{\"uuid\":\"2c1f7d2b-9e8a-4f3b-b6d5-a1e0c4f98b77\"}");
        require(s.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "uuid differs from file name");
        write(f, "{\"uuid\":\"" + A + "\",\"all_instances_at\":\"2026-11-22\"}");
        require(s.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "bad date");
        write(f, "{\"uuid\":\"" + A + "\"}" + " ".repeat(300));
        require(s.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "more than 256 bytes");
        // the folder is unusable (a file where the folder should be)
        Path notDir = folder.resolveSibling("not-a-folder");
        write(notDir, "x");
        TelemetryAccountFiles bad = TelemetryAccountFiles.forTests(notDir);
        require(bad.read(A).state() == TelemetryAccountFiles.State.READ_FAILED, "unreadable folder");
        require(bad.readOrCreate(A).failed(), "unreadable folder: turning on fails");
        require(bad.writeAllInstancesAt(A, Instant.now()).state() == TelemetryAccountFiles.State.SAVE_FAILED,
                "unreadable folder: save failure");
    }

    private static void lockAndRace(Path folder) {
        TelemetryAccountFiles s1 = TelemetryAccountFiles.forTests(folder);
        TelemetryAccountFiles s2 = TelemetryAccountFiles.forTests(folder);
        require(s1.readOrCreate(A).state() == TelemetryAccountFiles.State.OK, "created");
        try (FileChannel ch = FileChannel.open(folder.resolve("account-" + A + ".lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); FileLock held = ch.lock()) {
            long start = System.nanoTime();
            require(s2.writeAllInstancesAt(A, Instant.now()).state() == TelemetryAccountFiles.State.SAVE_FAILED,
                    "a lock held elsewhere is a save failure");
            long ms = (System.nanoTime() - start) / 1_000_000L;
            require(ms >= 1500 && ms < 10_000, "lock retried for about 2 s, took " + ms + " ms");
            require(held.isValid(), "lock still held");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        // two writers at once: the later date wins
        Instant early = Instant.parse("2026-11-10T00:00:00.000Z");
        Instant late = Instant.parse("2026-11-20T00:00:00.000Z");
        CountDownLatch go = new CountDownLatch(1);
        Thread a = new Thread(() -> {
            await(go);
            s1.writeAllInstancesAt(A, late);
        });
        Thread b = new Thread(() -> {
            await(go);
            s2.writeAllInstancesAt(A, early);
        });
        a.start();
        b.start();
        go.countDown();
        join(a);
        join(b);
        require(late.equals(s1.read(A).allInstancesAt()), "two writers at once keep the later date");
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Thread t) {
        try {
            t.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
