package com.player2.playerengine.agentic.resume.minecraft;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Regression for SERVER_STOPPING: returning must not wait on a server-executor continuation. */
public final class ShutdownLifecycleSelfTest {
    private ShutdownLifecycleSelfTest() {}

    public static void runAll() throws Exception {
        liveTerminalizationNeverUsesTimeoutClose();
        productionManagerDrainRetainsSessionlessAndRestartOutboxes();
    }

    static void liveTerminalizationNeverUsesTimeoutClose() throws Exception {
        CompletableFuture<Void> coordinatorAcknowledgement = new CompletableFuture<>();
        CompletableFuture<Void> terminalDelivery = new CompletableFuture<>();
        CompletableFuture<Void> shutdownTerminalization = coordinatorAcknowledgement
                .thenCompose(ignored -> terminalDelivery);
        ShutdownDrainRegistry drain = new ShutdownDrainRegistry();
        require(drain.register(shutdownTerminalization),
                "live terminal lifecycle was not registered before shutdown");
        CompletableFuture<Void> shutdownDrain = drain.seal();
        require(drain.registerChild(shutdownTerminalization, terminalDelivery),
                "sealed drain rejected the retained terminal lifecycle's outbox child");
        AtomicInteger closes = new AtomicInteger();
        long started = System.nanoTime();
        ShutdownTerminalizationGate.closeAfter(
                List.of(shutdownDrain, shutdownTerminalization), closes::incrementAndGet, 25L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        require(elapsedMs < 250L, "SERVER_STOPPING blocked for " + elapsedMs + "ms");
        require(closes.get() == 0, "store closed before runner_shutdown acknowledgement");
        coordinatorAcknowledgement.complete(null);
        Thread.sleep(50L);
        require(closes.get() == 0,
                "shutdown fallback closed the store while terminal claim/callback delivery was pending");
        terminalDelivery.complete(null);
        // Background work gets real time (30 s), not a fixed number of 1 ms waits: a loaded machine is not a failure.
        for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                System.nanoTime() - waitDeadline < 0 && closes.get() == 0; ) Thread.sleep(1L);
        require(closes.get() == 1, "fully delivered shutdown did not close exactly once");
        coordinatorAcknowledgement.complete(null);
        terminalDelivery.complete(null);
        require(closes.get() == 1, "duplicate shutdown completion closed the store more than once");
    }

    static void productionManagerDrainRetainsSessionlessAndRestartOutboxes() throws Exception {
        ShutdownDrainRegistry drain = new ShutdownDrainRegistry();
        CompletableFuture<Void> retainedSessionlessAcknowledgement = new CompletableFuture<>();
        CompletableFuture<Void> restartRecoveryPersistence = new CompletableFuture<>();
        require(drain.register(retainedSessionlessAcknowledgement),
                "retained sessionless outbox was not registered");
        require(drain.register(restartRecoveryPersistence),
                "restart-recovery persistence was not registered");

        AtomicInteger closes = new AtomicInteger();
        long started = System.nanoTime();
        ShutdownTerminalizationGate.closeAfter(
                List.of(drain.seal()), closes::incrementAndGet, 25L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        require(elapsedMs < 250L, "outbox shutdown drain blocked for " + elapsedMs + "ms");
        require(!drain.register(new CompletableFuture<>()),
                "shutdown drain admitted a new sessionless outbox root after sealing");
        Thread.sleep(50L);
        require(closes.get() == 0,
                "store closed over retained sessionless/restart outbox persistence");

        retainedSessionlessAcknowledgement.complete(null);
        require(closes.get() == 0,
                "store closed before restart-recovery persistence settled");
        restartRecoveryPersistence.complete(null);
        // Background work gets real time (30 s), not a fixed number of 1 ms waits: a loaded machine is not a failure.
        for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                System.nanoTime() - waitDeadline < 0 && closes.get() == 0; ) Thread.sleep(1L);
        require(closes.get() == 1,
                "store did not close once after both outbox stages settled");
        retainedSessionlessAcknowledgement.complete(null);
        restartRecoveryPersistence.complete(null);
        require(closes.get() == 1, "outbox drain closed the store more than once");
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("ShutdownLifecycleSelfTest: all checks passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
