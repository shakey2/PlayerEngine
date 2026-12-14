package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Production-barrier checks that no completion continuation escapes the acknowledgement executor. */
public final class TicketWriteBarrierSelfTest {
    private TicketWriteBarrierSelfTest() {}

    public static void runAll() throws Exception {
        successAndIoFailureSettleOnAcknowledgementExecutor();
        busyAndWriterRejectionSettleOnAcknowledgementExecutor();
        acknowledgementExecutorRejectionRetriesOnAcknowledgementThread();
        timeoutAndCloseSettleOnAcknowledgementExecutor();
    }

    private static void acknowledgementExecutorRejectionRetriesOnAcknowledgementThread()
            throws Exception {
        try (AckHarness ack = new AckHarness("ticket-ack-retry")) {
            java.util.concurrent.atomic.AtomicBoolean rejectOnce =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            Executor flaky = command -> {
                if (rejectOnce.compareAndSet(true, false)) {
                    throw new java.util.concurrent.RejectedExecutionException("fixture reject once");
                }
                ack.executor.execute(command);
            };
            try (TicketWriteBarrier barrier = new TicketWriteBarrier(
                    flaky, RecoveryFaultInjector.NONE, "thread-affinity-ack-retry", 100L)) {
                require("acknowledged".equals(awaitOnAck(
                                barrier.submit(submission(UUID.randomUUID(), () -> "written")), ack)),
                        "acknowledgement executor rejection did not retry on its executor");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("TicketWriteBarrierSelfTest: all checks passed");
    }

    private static void successAndIoFailureSettleOnAcknowledgementExecutor() throws Exception {
        try (AckHarness ack = new AckHarness("ticket-ack-success")) {
            try (TicketWriteBarrier barrier = new TicketWriteBarrier(
                    ack.executor, RecoveryFaultInjector.NONE, "thread-affinity-success", 100L)) {
                require("acknowledged".equals(awaitOnAck(
                                barrier.submit(submission(UUID.randomUUID(), () -> "written")), ack)),
                        "successful write did not acknowledge");
                require("write_failed".equals(awaitOnAck(
                                barrier.submit(submission(UUID.randomUUID(), () -> {
                                    throw new IllegalStateException("fixture write failure");
                                })), ack)),
                        "I/O failure did not fail closed");
            }
        }
    }

    private static void busyAndWriterRejectionSettleOnAcknowledgementExecutor() throws Exception {
        try (AckHarness ack = new AckHarness("ticket-ack-reject")) {
            TicketWriteBarrier barrier = new TicketWriteBarrier(
                    ack.executor, RecoveryFaultInjector.NONE, "thread-affinity-reject", 500L);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            UUID busyOperation = UUID.randomUUID();
            CompletionStage<String> owner = barrier.submit(submission(busyOperation, () -> {
                entered.countDown();
                release.await();
                return "written";
            }));
            require(entered.await(5L, TimeUnit.SECONDS), "blocking writer never started");
            require("busy".equals(awaitOnAck(
                            barrier.submit(submission(busyOperation, () -> "unexpected")), ack)),
                    "duplicate operation was not rejected as busy");

            List<CompletionStage<String>> queued = new ArrayList<>();
            for (int index = 0; index < TicketWriteBarrier.MAX_QUEUE_DEPTH; index++) {
                queued.add(barrier.submit(submission(UUID.randomUUID(), () -> "queued")));
            }
            CompletionStage<String> rejected = barrier.submit(
                    submission(UUID.randomUUID(), () -> "unexpected"));
            require("queue_full".equals(awaitOnAck(rejected, ack)),
                    "writer executor rejection was not surfaced on the acknowledgement executor");
            barrier.close();
            release.countDown();
            ack.release(queued.size() + 1);
            owner.toCompletableFuture().get(10L, TimeUnit.SECONDS);
            for (CompletionStage<String> stage : queued) {
                stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
            }
        }
    }

    private static void timeoutAndCloseSettleOnAcknowledgementExecutor() throws Exception {
        try (AckHarness ack = new AckHarness("ticket-ack-timeout")) {
            CountDownLatch release = new CountDownLatch(1);
            TicketWriteBarrier timeoutBarrier = new TicketWriteBarrier(
                    ack.executor, RecoveryFaultInjector.NONE, "thread-affinity-timeout", 25L);
            CompletionStage<String> timedOut = timeoutBarrier.submit(submission(UUID.randomUUID(), () -> {
                release.await();
                return "late";
            }));
            require("timeout".equals(awaitOnAck(timedOut, ack)),
                    "timeout did not settle on the acknowledgement executor");
            release.countDown();
            timeoutBarrier.close();
        }
        try (AckHarness ack = new AckHarness("ticket-ack-close")) {
            CountDownLatch closeEntered = new CountDownLatch(1);
            CountDownLatch closeRelease = new CountDownLatch(1);
            TicketWriteBarrier closeBarrier = new TicketWriteBarrier(
                    ack.executor, RecoveryFaultInjector.NONE, "thread-affinity-close", 500L);
            CompletionStage<String> pending = closeBarrier.submit(submission(UUID.randomUUID(), () -> {
                closeEntered.countDown();
                closeRelease.await();
                return "late";
            }));
            require(closeEntered.await(5L, TimeUnit.SECONDS), "close fixture writer never started");
            closeBarrier.close();
            closeRelease.countDown();
            require("closed".equals(awaitOnAck(pending, ack)),
                    "close continuation did not settle on acknowledgement executor");
            ack.releaseOne();
            ack.awaitExecuted(2);
            require("closed".equals(awaitOnAck(
                            closeBarrier.submit(submission(UUID.randomUUID(), () -> "unexpected")), ack)),
                    "post-close submission did not settle on acknowledgement executor");
        }
    }

    private static TicketWriteBarrier.Submission<String, String> submission(
            UUID operationId,
            java.util.concurrent.Callable<String> io
    ) {
        return new TicketWriteBarrier.Submission<>(operationId, UUID.randomUUID(), null, io,
                ignored -> "acknowledged", () -> "busy", () -> "queue_full", () -> "timeout",
                () -> "write_failed", () -> "closed");
    }

    private static String awaitOnAck(CompletionStage<String> stage, AckHarness ack) throws Exception {
        AtomicReference<String> completionThread = new AtomicReference<>();
        CompletableFuture<String> observed = stage.whenComplete((ignored, failure) ->
                completionThread.set(Thread.currentThread().getName())).toCompletableFuture();
        ack.releaseOne();
        String result = observed.get(10L, TimeUnit.SECONDS);
        require(ack.threadName.equals(completionThread.get()),
                "continuation escaped acknowledgement executor: " + completionThread.get());
        return result;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class AckHarness implements AutoCloseable {
        private final String threadName;
        private final ExecutorService worker;
        private final Semaphore permits = new Semaphore(0);
        private final java.util.concurrent.atomic.AtomicInteger executed =
                new java.util.concurrent.atomic.AtomicInteger();
        private final Executor executor;

        private AckHarness(String threadName) {
            this.threadName = threadName;
            this.worker = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, threadName);
                thread.setDaemon(true);
                return thread;
            });
            this.executor = command -> worker.execute(() -> {
                try {
                    permits.acquire();
                    command.run();
                    executed.incrementAndGet();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        private void releaseOne() {
            permits.release();
        }

        private void release(int count) {
            permits.release(count);
        }

        private void awaitExecuted(int expected) throws InterruptedException {
            // Background work gets real time (30 s), not a fixed number of 1 ms waits: a loaded machine is not a failure.
            for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                    System.nanoTime() - waitDeadline < 0 && executed.get() < expected; ) {
                Thread.sleep(1L);
            }
            require(executed.get() >= expected,
                    "acknowledgement executor did not drain expected continuation");
        }

        @Override public void close() throws InterruptedException {
            worker.shutdownNow();
            require(worker.awaitTermination(5L, TimeUnit.SECONDS),
                    "acknowledgement executor did not stop");
        }
    }
}
