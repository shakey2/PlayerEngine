package com.player2.playerengine.executor;

import com.player2.playerengine.player2api.decision.DecisionOutcome.ReservationState;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One reserved chat-call slot for a billing key, taken by command-decision admission so the turn's own chat request
 * keeps its capacity while the decision runs. Exactly one owner at a time (admission, then the turn lease, then the
 * accepted chat request); only that owner settles it. Every transition is a CAS, so a second settle is a no-op.
 *
 * <p>Counter effects live in {@link BudgetTracker}: {@link #release()} and the consume overload of
 * {@link BudgetTracker#checkAndRecord(String, com.player2.playerengine.player2api.config.BudgetThresholds,
 * ChatSlotReservation)} are the only ways a live handle leaves the reserved count.
 */
public final class ChatSlotReservation {
    /** Returned when no call limit is configured: holds nothing, every operation is a no-op. */
    public static final ChatSlotReservation NONE = new ChatSlotReservation(null, null, 0L, ReservationState.RELEASED);

    private final String billingKey;
    /** The {@code BudgetTracker} window this handle was counted in; a different object or start is stale. */
    final Object windowOwner;
    private final long windowStartMs;
    private final AtomicReference<ReservationState> state;
    private final AtomicLong transferredRequestId = new AtomicLong(-1L);

    ChatSlotReservation(String billingKey, Object windowOwner, long windowStartMs, ReservationState initial) {
        this.billingKey = billingKey;
        this.windowOwner = windowOwner;
        this.windowStartMs = windowStartMs;
        this.state = new AtomicReference<>(initial);
    }

    public boolean isNone() {
        return this == NONE;
    }

    public String billingKey() {
        return billingKey;
    }

    public long windowStartMs() {
        return windowStartMs;
    }

    public ReservationState state() {
        return state.get();
    }

    /** Chat request id the handle was handed to, or -1 before {@link #transferTo}. */
    public long transferredRequestId() {
        return transferredRequestId.get();
    }

    /** Hand the slot to an accepted chat request: {@code RESERVED -> TRANSFERRED}; no counter change. */
    public boolean transferTo(long requestId) {
        if (isNone() || !state.compareAndSet(ReservationState.RESERVED, ReservationState.TRANSFERRED)) {
            return false;
        }
        transferredRequestId.set(requestId);
        return true;
    }

    /**
     * Give the slot back: {@code RESERVED | TRANSFERRED -> RELEASED}. The reserved count drops only when the handle
     * belongs to the key's current window; never touches the call count. No-op for {@link #NONE} or a settled handle.
     */
    public boolean release() {
        return BudgetTracker.release(this);
    }

    boolean settle(ReservationState target) {
        if (isNone()) return false;
        return state.compareAndSet(ReservationState.RESERVED, target)
                || state.compareAndSet(ReservationState.TRANSFERRED, target);
    }

    boolean casState(ReservationState from, ReservationState to) {
        return !isNone() && state.compareAndSet(from, to);
    }
}
