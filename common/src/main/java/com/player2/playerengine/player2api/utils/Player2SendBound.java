package com.player2.playerengine.player2api.utils;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** One absolute monotonic deadline and one irrevocable send fence, shared across all local hops. */
public record Player2SendBound(long deadlineNanos, SendFence fence) {
    public Player2SendBound {
        Objects.requireNonNull(fence, "fence");
    }

    public Player2SendBound(long deadlineNanos) {
        this(deadlineNanos, new SendFence());
    }

    /** Ceil to milliseconds, with zero on expiry and an int cap for HTTP timeout APIs. */
    public int remainingMs() {
        long nanos = deadlineNanos - System.nanoTime();
        if (nanos <= 0) return 0;
        return (int) Math.min(Integer.MAX_VALUE, 1 + (nanos - 1) / 1_000_000L);
    }

    /** Last operation before opening the HTTP output stream or writing the relay packet. */
    public boolean tryCommit() {
        return fence.tryCommit(deadlineNanos);
    }

    public boolean abort() {
        return fence.abort();
    }

    public static final class SendFence {
        public enum State { OPEN, COMMITTED, ABORTED }

        private final AtomicReference<State> state = new AtomicReference<>(State.OPEN);

        public State state() { return state.get(); }

        /** OPEN -> ABORTED only; committed bytes cannot be recalled. */
        public boolean abort() { return state.compareAndSet(State.OPEN, State.ABORTED); }

        /** OPEN -> COMMITTED only before the absolute deadline; an expired fence is aborted. */
        public boolean tryCommit(long deadlineNanos) {
            if (deadlineNanos - System.nanoTime() <= 0) {
                abort();
                return false;
            }
            return state.compareAndSet(State.OPEN, State.COMMITTED);
        }
    }
}
