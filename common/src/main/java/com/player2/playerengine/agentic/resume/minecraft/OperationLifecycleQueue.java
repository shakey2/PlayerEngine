package com.player2.playerengine.agentic.resume.minecraft;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Nonblocking per-operation serializer for coordinator transitions.
 *
 * <p>The returned stage belongs to the submitted action, while the private tail remains installed
 * until all completion observers have had a chance to enqueue follow-up work. Different operations
 * remain independent.
 */
final class OperationLifecycleQueue<T> {
    private final Object monitor = new Object();
    private final Map<UUID, CompletableFuture<Void>> tails = new HashMap<>();

    CompletionStage<T> submit(UUID operationId, Supplier<? extends CompletionStage<T>> action) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(action, "action");
        CompletableFuture<T> outcome = new CompletableFuture<>();
        CompletableFuture<Void> released = new CompletableFuture<>();
        CompletableFuture<Void> predecessor;
        synchronized (monitor) {
            predecessor = tails.put(operationId, released);
        }

        Runnable start = () -> start(operationId, action, outcome, released);
        if (predecessor == null) {
            start.run();
        } else {
            predecessor.whenComplete((ignored, failure) -> start.run());
        }
        return outcome;
    }

    boolean isActive(UUID operationId) {
        Objects.requireNonNull(operationId, "operationId");
        synchronized (monitor) {
            return tails.containsKey(operationId);
        }
    }

    private void start(
            UUID operationId,
            Supplier<? extends CompletionStage<T>> action,
            CompletableFuture<T> outcome,
            CompletableFuture<Void> released
    ) {
        CompletionStage<? extends T> stage;
        try {
            stage = Objects.requireNonNull(action.get(), "lifecycle action stage");
        } catch (RuntimeException failure) {
            finish(operationId, outcome, released, null, failure);
            return;
        }
        stage.whenComplete((result, failure) ->
                finish(operationId, outcome, released, result, failure));
    }

    private void finish(
            UUID operationId,
            CompletableFuture<T> outcome,
            CompletableFuture<Void> released,
            T result,
            Throwable failure
    ) {
        if (failure == null) outcome.complete(result);
        else outcome.completeExceptionally(failure);
        released.complete(null);
        synchronized (monitor) {
            tails.remove(operationId, released);
        }
    }
}
