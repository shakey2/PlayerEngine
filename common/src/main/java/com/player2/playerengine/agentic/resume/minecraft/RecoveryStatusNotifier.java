package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.player2api.AiConversationFeedback;
import java.util.EnumSet;
import java.util.Objects;
import net.minecraft.network.chat.Component;

/** First-transition-only, fixed-token recovery notices; no ticket data enters either audience. */
public final class RecoveryStatusNotifier {
    private final PlayerEngineController controller;
    private final EnumSet<Notice> delivered = EnumSet.noneOf(Notice.class);

    public RecoveryStatusNotifier(PlayerEngineController controller) {
        this.controller = Objects.requireNonNull(controller, "controller");
    }

    public synchronized boolean notifyFirst(Notice notice) {
        Objects.requireNonNull(notice, "notice");
        if (!delivered.add(notice)) return false;
        controller.reportAgenticProgress(Component.translatable(notice.playerKey), true);
        // Terminal truth is delivered by the durable receipt-aware outbox exactly once.  Only
        // transient state changes are deferred here, so no second terminal model-history entry exists.
        if (!notice.terminal) {
            AiConversationFeedback.deferInfo(controller, notice.modelText);
        }
        return true;
    }

    public enum Notice {
        RECOVERY_SCHEDULED("message.playerengine.recovery.scheduled",
                "The interrupted task entered durable recovery; do not claim completion yet.", false),
        WAITING_CONTEXT("message.playerengine.recovery.waiting_context",
                "Task recovery is waiting for required live world context; completion is not established.", false),
        REPAIR_SUCCEEDED("message.playerengine.recovery.repair_succeeded",
                "Durable recovery repaired the interrupted work and resumed the original plan.", false),
        CLAIM_RELEASE_BLOCKED("message.playerengine.recovery.claim_release_blocked",
                "Task completion is blocked because durable resource claims could not be released safely; do not claim completion yet.", false),
        RETRY_EXHAUSTED("message.playerengine.recovery.retry_exhausted", "", true),
        DEADLINE_EXPIRED("message.playerengine.recovery.deadline_expired", "", true),
        UNSUPPORTED_REPLAY("message.playerengine.recovery.unsupported_replay", "", true),
        AMBIGUITY("message.playerengine.recovery.ambiguity", "", true),
        CANCELLED("message.playerengine.recovery.cancelled", "", true),
        TERMINAL_FAILURE("message.playerengine.recovery.terminal_failure", "", true);

        private final String playerKey;
        private final String modelText;
        private final boolean terminal;

        Notice(String playerKey, String modelText, boolean terminal) {
            this.playerKey = playerKey;
            this.modelText = modelText;
            this.terminal = terminal;
        }
    }
}
