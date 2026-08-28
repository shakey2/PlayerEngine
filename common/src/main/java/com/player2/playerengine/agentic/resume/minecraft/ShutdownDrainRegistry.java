package com.player2.playerengine.agentic.resume.minecraft;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Tracks durable shutdown dependencies without blocking their server-thread continuations.
 * New roots are rejected once sealed; a dependency of an already-retained parent may still join
 * the drain so live terminalization can finish its outbox chain during shutdown.
 */
final class ShutdownDrainRegistry {
    private final Object monitor = new Object();
    private final Set<CompletableFuture<?>> active =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private boolean sealed;

    boolean register(CompletableFuture<?> dependency) {
        return registerChild(null, dependency);
    }

    boolean registerChild(
            CompletableFuture<?> retainedParent,
            CompletableFuture<?> dependency
    ) {
        Objects.requireNonNull(dependency, "dependency");
        synchronized (monitor) {
            if (sealed && (retainedParent == null || !active.contains(retainedParent))) {
                return false;
            }
            active.add(dependency);
        }
        dependency.whenComplete((ignored, failure) -> completed(dependency));
        return true;
    }

    CompletableFuture<Void> seal() {
        boolean complete;
        synchronized (monitor) {
            sealed = true;
            complete = active.isEmpty();
        }
        if (complete) drained.complete(null);
        return drained;
    }

    private void completed(CompletableFuture<?> dependency) {
        boolean complete;
        synchronized (monitor) {
            active.remove(dependency);
            complete = sealed && active.isEmpty();
        }
        if (complete) drained.complete(null);
    }
}
