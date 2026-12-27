package com.player2.playerengine.agentic.resume.minecraft;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicInteger;

/** Deterministic weak-identity tombstone checks; no forced-GC timing dependency. */
public final class RecoveryServerRuntimeRegistrySelfTest {
    private RecoveryServerRuntimeRegistrySelfTest() {}

    public static void runAll() {
        liveStoppedIdentityCannotRecreateAndStaleTombstoneIsPurged();
    }

    static void liveStoppedIdentityCannotRecreateAndStaleTombstoneIsPurged() {
        RecoveryServerRuntimeRegistry<EqualServerKey, Object> registry =
                new RecoveryServerRuntimeRegistry<>();
        EqualServerKey stoppedServer = new EqualServerKey("same-equality-value");
        EqualServerKey equalButDistinctServer = new EqualServerKey("same-equality-value");
        AtomicInteger creations = new AtomicInteger();
        Object runtime = registry.establish(stoppedServer, ignored -> {
            creations.incrementAndGet();
            return new Object();
        });
        registry.stop(stoppedServer, runtime);

        require(registry.establish(stoppedServer, ignored -> {
            creations.incrementAndGet();
            return new Object();
        }) == null && creations.get() == 1,
                "live stopped server identity recreated its runtime");
        require(registry.establish(equalButDistinctServer, ignored -> {
            creations.incrementAndGet();
            return new Object();
        }) != null && creations.get() == 2,
                "registry used equality instead of server identity");
        require(registry.stoppedEntryCountForTest() == 1,
                "stopped server did not retain exactly one weak tombstone");

        WeakReference<EqualServerKey> observer = new WeakReference<>(stoppedServer);
        require(registry.clearAndEnqueueStoppedEntryForTest(stoppedServer),
                "test seam could not enqueue the stopped weak tombstone");
        require(observer.get() == stoppedServer,
                "deterministic cleanup unexpectedly depended on forced GC");
        require(registry.drainStoppedEntriesForTest() == 1
                        && registry.stoppedEntryCountForTest() == 0,
                "reference-queue drain did not purge the cleared tombstone");
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("RecoveryServerRuntimeRegistrySelfTest: all checks passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record EqualServerKey(String value) { }
}
