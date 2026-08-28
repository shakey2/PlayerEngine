package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.player2api.ConversationHistory;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Regression for startup reassertion without per-tick history rewrites. */
public final class TerminalReceiptMarkerReconcilerSelfTest {
    private TerminalReceiptMarkerReconcilerSelfTest() {}

    public static void main(String[] args) {
        runAll();
    }

    public static void runAll() {
        successfulMarkerWritesOnlyOncePerProcess();
        failedMarkerRemainsRetryable();
    }

    private static void successfulMarkerWritesOnlyOncePerProcess() {
        TerminalReceiptMarkerReconciler reconciler = new TerminalReceiptMarkerReconciler();
        UUID receiptId = UUID.randomUUID();
        AtomicInteger writes = new AtomicInteger();
        require(reconciler.reconcile(receiptId, () -> {
            writes.incrementAndGet();
            return ConversationHistory.ReceiptTerminalResult.MARKED_TERMINAL;
        }), "first terminal marker did not commit");
        require(reconciler.reconcile(receiptId, () -> {
            writes.incrementAndGet();
            return ConversationHistory.ReceiptTerminalResult.ALREADY_TERMINAL;
        }), "cached terminal marker was not authoritative");
        require(writes.get() == 1, "successful marker rewrote history more than once");
    }

    private static void failedMarkerRemainsRetryable() {
        TerminalReceiptMarkerReconciler reconciler = new TerminalReceiptMarkerReconciler();
        UUID receiptId = UUID.randomUUID();
        AtomicInteger writes = new AtomicInteger();
        require(!reconciler.reconcile(receiptId, () -> {
            writes.incrementAndGet();
            return ConversationHistory.ReceiptTerminalResult.DURABILITY_FAILED;
        }), "failed marker was cached as reconciled");
        require(reconciler.reconcile(receiptId, () -> {
            writes.incrementAndGet();
            return ConversationHistory.ReceiptTerminalResult.ALREADY_TERMINAL;
        }), "failed marker was not retried");
        require(writes.get() == 2, "marker retry count mismatch");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
