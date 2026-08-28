package com.player2.playerengine.agentic.resume.minecraft;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Nonblocking close gate: only completed terminal dependencies may close the durable store. */
final class ShutdownTerminalizationGate {
    private ShutdownTerminalizationGate() {}

    static void closeAfter(
            List<CompletableFuture<?>> terminalizations,
            Runnable closeAction,
            long watchdogDelayMs
    ) {
        Objects.requireNonNull(terminalizations, "terminalizations");
        Objects.requireNonNull(closeAction, "closeAction");
        if (watchdogDelayMs < 1L || watchdogDelayMs > 5_000L) {
            throw new IllegalArgumentException("shutdown watchdog delay out of bounds");
        }
        AtomicBoolean closedOnce = new AtomicBoolean();
        Runnable closeOnce = () -> {
            if (closedOnce.compareAndSet(false, true)) closeAction.run();
        };
        CompletableFuture.allOf(terminalizations.toArray(CompletableFuture[]::new))
                .whenComplete((ignored, failure) -> closeOnce.run());
        // Deliberately no timeout close: an unfinished future may own an acknowledged-write
        // dependency. The caller may observe/log the watchdog interval without bypassing allOf.
    }
}
