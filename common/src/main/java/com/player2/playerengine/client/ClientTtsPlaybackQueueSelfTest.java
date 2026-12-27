package com.player2.playerengine.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Deterministic concurrency checks for the client-wide TTS message FIFO. */
public final class ClientTtsPlaybackQueueSelfTest {
    private ClientTtsPlaybackQueueSelfTest() {
    }

    public static void runAll() {
        preservesFifoAndSinglePlayback();
        failedMessageDoesNotStopQueue();
        shutdownRejectsNewMessages();
    }

    private static void preservesFifoAndSinglePlayback() {
        ClientTtsPlaybackQueue queue = new ClientTtsPlaybackQueue("tts-fifo-self-test");
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch firstPlaybackFinished = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(3);
        CompletableFuture<Void> firstAckDispatched = new CompletableFuture<>();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());

        try {
            require(queue.submit(() -> {
                runTracked(1, order, active, maxActive, finished, () -> {
                    firstStarted.countDown();
                    await(releaseFirst, "first queued message was not released");
                });
                firstPlaybackFinished.countDown();
                return firstAckDispatched;
            }), "first message must be accepted");
            await(firstStarted, "first queued message did not start");

            require(queue.submit(() -> {
                secondStarted.countDown();
                runTracked(2, order, active, maxActive, finished, () -> {
                });
                return CompletableFuture.completedFuture(null);
            }), "second message must be accepted");
            require(queue.submit(() -> {
                runTracked(3, order, active, maxActive, finished, () -> {
                });
                return CompletableFuture.completedFuture(null);
            }), "third message must be accepted");

            require(active.get() == 1, "later messages must not overlap the blocked first message");
            releaseFirst.countDown();
            await(firstPlaybackFinished, "first message playback did not finish");
            require(secondStarted.getCount() == 1,
                    "next message must wait for the prior message's completion dispatch");
            firstAckDispatched.complete(null);
            await(finished, "queued messages did not all finish");

            require(order.equals(List.of(1, 2, 3)), "messages must execute in packet submission order: " + order);
            require(maxActive.get() == 1, "at most one complete message may play at once");
        } finally {
            releaseFirst.countDown();
            firstAckDispatched.complete(null);
            queue.shutdown();
        }
    }

    private static void failedMessageDoesNotStopQueue() {
        ClientTtsPlaybackQueue queue = new ClientTtsPlaybackQueue("tts-failure-self-test");
        CountDownLatch successorFinished = new CountDownLatch(1);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        try {
            require(queue.submit(() -> {
                order.add(1);
                throw new IllegalStateException("expected self-test failure");
            }), "failing message must be accepted");
            require(queue.submit(() -> {
                order.add(2);
                successorFinished.countDown();
                return CompletableFuture.completedFuture(null);
            }), "successor message must be accepted");

            await(successorFinished, "a failed message must not stall its successor");
            require(order.equals(List.of(1, 2)), "queue must continue in FIFO order after failure: " + order);
        } finally {
            queue.shutdown();
        }
    }

    private static void shutdownRejectsNewMessages() {
        ClientTtsPlaybackQueue queue = new ClientTtsPlaybackQueue("tts-shutdown-self-test");
        AtomicInteger executions = new AtomicInteger();
        queue.shutdown();
        require(!queue.submit(() -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }), "shutdown queue must reject new messages");
        require(executions.get() == 0, "rejected message must never execute");
    }

    private static void runTracked(int id, List<Integer> order, AtomicInteger active, AtomicInteger maxActive,
            CountDownLatch finished, Runnable body) {
        int nowActive = active.incrementAndGet();
        maxActive.accumulateAndGet(nowActive, Math::max);
        order.add(id);
        try {
            body.run();
        } finally {
            active.decrementAndGet();
            finished.countDown();
        }
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            require(latch.await(3, TimeUnit.SECONDS), message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, interrupted);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
