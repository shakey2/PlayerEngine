package com.player2.playerengine.agentic.resume.minecraft;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Regression for scheduler handoff racing a terminal lifecycle request. */
public final class OperationLifecycleQueueSelfTest {
    private OperationLifecycleQueueSelfTest() {}

    public static void runAll() throws Exception {
        terminalRequestWaitsBehindHandoffAndDeliversExactlyOnce();
    }

    static void terminalRequestWaitsBehindHandoffAndDeliversExactlyOnce() throws Exception {
        OperationLifecycleQueue<String> lifecycle = new OperationLifecycleQueue<>();
        UUID operationId = UUID.randomUUID();
        CompletableFuture<String> handoffWrite = new CompletableFuture<>();
        List<String> order = new ArrayList<>();
        AtomicBoolean terminalDurable = new AtomicBoolean();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger outboxDispatches = new AtomicInteger();

        var handoff = lifecycle.submit(operationId, () -> {
            order.add("handoff_started");
            return handoffWrite;
        });
        var terminal = lifecycle.submit(operationId, () -> {
            order.add("terminal_started");
            terminalDurable.set(true);
            callbacks.incrementAndGet();
            outboxDispatches.incrementAndGet();
            return CompletableFuture.completedFuture("terminal");
        });

        require(lifecycle.isActive(operationId), "operation was not retained while handoff was pending");
        require(!terminal.toCompletableFuture().isDone() && !terminalDurable.get(),
                "terminal request bypassed the in-flight handoff");
        handoffWrite.complete("handoff");
        require("handoff".equals(handoff.toCompletableFuture().get(5L, TimeUnit.SECONDS)),
                "handoff result was lost");
        require("terminal".equals(terminal.toCompletableFuture().get(5L, TimeUnit.SECONDS)),
                "queued terminal request was lost");
        require(order.equals(List.of("handoff_started", "terminal_started")),
                "per-operation lifecycle order changed: " + order);
        require(terminalDurable.get() && callbacks.get() == 1 && outboxDispatches.get() == 1,
                "terminal outcome/callback/outbox did not resolve exactly once");
        require(!lifecycle.isActive(operationId), "completed lifecycle tail was retained");
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("OperationLifecycleQueueSelfTest: all checks passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
