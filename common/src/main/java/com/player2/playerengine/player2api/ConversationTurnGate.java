package com.player2.playerengine.player2api;

import java.util.concurrent.atomic.AtomicLong;

/** Unique generation tickets that make superseded model responses stale before they can run side effects. */
final class ConversationTurnGate {
    private final AtomicLong generation = new AtomicLong();
    /** Advances only when an active turn is cancelled, so ordinary new turns do not stale command callbacks. */
    private final AtomicLong cancellationGeneration = new AtomicLong();

    long issueTicket() {
        return generation.incrementAndGet();
    }

    boolean accepts(long ticket) {
        return generation.get() == ticket;
    }

    long captureCancellationWatermark() {
        return cancellationGeneration.get();
    }

    boolean acceptsCancellationWatermark(long watermark) {
        return cancellationGeneration.get() == watermark;
    }

    /** Invalidates only the current model response; command callbacks remain valid across this replacement. */
    void invalidate() {
        generation.incrementAndGet();
    }

    /** Invalidates command callbacks captured before a terminal stop/clear barrier. */
    void invalidateCommandCallbacks() {
        cancellationGeneration.incrementAndGet();
    }
}
