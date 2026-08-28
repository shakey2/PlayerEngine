package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.player2api.ConversationHistory;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Per-process receipt-marker repair cache; failures remain eligible for a later retry. */
final class TerminalReceiptMarkerReconciler {
    private final Set<UUID> reconciledReceipts = ConcurrentHashMap.newKeySet();

    boolean reconcile(
            UUID receiptId,
            Supplier<ConversationHistory.ReceiptTerminalResult> write
    ) {
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(write, "write");
        if (reconciledReceipts.contains(receiptId)) return true;
        ConversationHistory.ReceiptTerminalResult result;
        try {
            result = write.get();
        } catch (RuntimeException unavailable) {
            return false;
        }
        boolean terminal = result == ConversationHistory.ReceiptTerminalResult.MARKED_TERMINAL
                || result == ConversationHistory.ReceiptTerminalResult.ALREADY_TERMINAL;
        if (terminal) reconciledReceipts.add(receiptId);
        return terminal;
    }
}
