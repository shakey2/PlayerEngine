package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.player2api.decision.DecisionOutcome.ReservationState;
import com.player2.playerengine.player2api.decision.DecisionOutcome.TerminalCause;
import com.player2.playerengine.player2api.utils.Player2SendBound;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

/**
 * The one exactly-once terminal-cleanup owner of a decision turn (plan §2.5). Created at admission, it owns every
 * non-financial resource the decision step holds and releases them in {@link #close}, guarded by one CAS; every
 * later {@code close} is a no-op. Financial state (the spend ledger) is never touched here.
 *
 * <ul>
 *   <li>gate lease flag for the billing key (bucket busy, one in flight): always cleared;</li>
 *   <li>decisions-executor permit: returned if still held;</li>
 *   <li>deadline task: cancelled;</li>
 *   <li>send fence: aborted if still open; the decision window slot is kept once the fence committed, else returned;</li>
 *   <li>chat-slot reservation: left alone on {@code SUBMITTED} / {@code FALLBACK_SUBMITTED} (it was transferred to
 *       the accepted chat request), released on every other cause;</li>
 *   <li>bot processing: released unless the chat request was submitted.</li>
 * </ul>
 */
public final class DecisionTurnLease {
    /** What one {@link #close} released; for the status line and the offline self-tests. Holds no data. */
    public record Released(TerminalCause cause, boolean gateLease, boolean permit, boolean deadlineTask,
                           boolean fenceAborted, boolean windowSlotReturned, boolean chatSlotReleased,
                           boolean processingReleased) {
    }

    private final UUID botUuid;
    private final long turnTicket;
    private final DecisionEligibility.Admitted admitted;
    private final Player2SendBound bound;
    private final LongConsumer releaseProcessing;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<Runnable> permit = new AtomicReference<>();
    private final AtomicReference<Future<?>> deadlineTask = new AtomicReference<>();
    private volatile Released released;

    /**
     * @param releaseProcessing the conversation's ticket-guarded {@code releaseProcessing(ticket)}
     */
    public DecisionTurnLease(UUID botUuid, long turnTicket, DecisionEligibility.Admitted admitted,
            Player2SendBound bound, LongConsumer releaseProcessing) {
        this.botUuid = Objects.requireNonNull(botUuid, "botUuid");
        this.turnTicket = turnTicket;
        this.admitted = Objects.requireNonNull(admitted, "admitted");
        this.bound = Objects.requireNonNull(bound, "bound");
        this.releaseProcessing = Objects.requireNonNull(releaseProcessing, "releaseProcessing");
    }

    public UUID botUuid() {
        return botUuid;
    }

    public long turnTicket() {
        return turnTicket;
    }

    public DecisionEligibility.Admitted admitted() {
        return admitted;
    }

    public Player2SendBound bound() {
        return bound;
    }

    /** The chat slot this lease owns until it is transferred to the turn's accepted chat request. */
    public ChatSlotReservation chatSlot() {
        return admitted.chatSlot();
    }

    public String billingKey() {
        return admitted.billingKey();
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** What the winning {@link #close} released, or null while open. */
    public @Nullable Released released() {
        return released;
    }

    /** Hands the decisions-executor permit to the lease; returned exactly once by the job or by {@link #close}. */
    void holdPermit(Runnable release) {
        permit.set(release);
        if (closed.get()) {
            releasePermit();
        }
    }

    boolean releasePermit() {
        Runnable release = permit.getAndSet(null);
        if (release == null) return false;
        release.run();
        return true;
    }

    void holdDeadlineTask(Future<?> task) {
        deadlineTask.set(task);
        if (closed.get()) {
            cancelDeadlineTask();
        }
    }

    private boolean cancelDeadlineTask() {
        Future<?> task = deadlineTask.getAndSet(null);
        if (task == null) return false;
        task.cancel(false);
        return true;
    }

    /** Exactly-once terminal cleanup; returns false for every caller after the first. */
    public boolean close(TerminalCause cause) {
        Objects.requireNonNull(cause, "cause");
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        boolean submitted = cause == TerminalCause.SUBMITTED || cause == TerminalCause.FALLBACK_SUBMITTED;
        boolean fenceAborted = bound.abort();
        boolean windowSlotReturned;
        if (bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED) {
            admitted.gate().keepSlot();
            windowSlotReturned = false;
        } else {
            windowSlotReturned = admitted.gate().releaseSlot();
        }
        boolean timer = cancelDeadlineTask();
        boolean permitReturned = releasePermit();
        ChatSlotReservation slot = admitted.chatSlot();
        boolean chatSlotReleased = false;
        if (!submitted || slot.state() == ReservationState.RESERVED) {
            // A submitted turn whose handle was never transferred (no limit, or refused handoff) still owns it.
            chatSlotReleased = slot.release();
        }
        boolean gateLease = admitted.gate().closeLease();
        boolean processing = false;
        if (!submitted) {
            releaseProcessing.accept(turnTicket);
            processing = true;
        }
        released = new Released(cause, gateLease, permitReturned, timer, fenceAborted, windowSlotReturned,
                chatSlotReleased, processing);
        return true;
    }
}
