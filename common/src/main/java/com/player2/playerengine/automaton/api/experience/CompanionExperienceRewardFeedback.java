package com.player2.playerengine.automaton.api.experience;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.manager.ConversationManager;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/** Fixed two-audience degradation facts for native companion XP settlement. */
public enum CompanionExperienceRewardFeedback {
    RELEASED_TO_WORLD(
            "message.playerengine.experience.released_to_world",
            "Companion experience was released into the world because it could not be applied."),
    AMBIGUOUS_NOT_REPLAYED(
            "message.playerengine.experience.ambiguous_not_replayed",
            "Companion experience could not be confirmed, so it was not replayed."),
    FURNACE_LEDGER_PRESERVED(
            "message.playerengine.experience.furnace_ledger_preserved",
            "Furnace experience was preserved because the extraction could not be completed safely.");

    private final String playerTranslationKey;
    private final String modelNote;

    CompanionExperienceRewardFeedback(String playerTranslationKey, String modelNote) {
        this.playerTranslationKey = playerTranslationKey;
        this.modelNote = modelNote;
    }

    public String playerTranslationKey() {
        return playerTranslationKey;
    }

    public String modelNote() {
        return modelNote;
    }

    /** Reports model truth first, then the stable owner's localized player line. */
    public void report(PlayerEngineController controller) {
        if (controller == null) {
            return;
        }
        try {
            AiConversationFeedback.deferInfo(controller, modelNote);
        } catch (RuntimeException ignored) {
            // A detached conversation queue must not suppress the player-facing degradation.
        }
        reportPlayer(controller);
    }

    /**
     * Durably delivers the cold-recovery ambiguity fact at most once for one credit intent.
     * The model receipt is committed before the matching localized player line is sent.
     */
    public boolean reportRecoveryOnce(PlayerEngineController controller, UUID creditIntentId) {
        if (this != AMBIGUOUS_NOT_REPLAYED || controller == null || creditIntentId == null) {
            return false;
        }
        try {
            AgentConversationData destination =
                    ConversationManager.getOrCreateEventQueueData(controller);
            ConversationHistory.ReceiptReservationResult reservation =
                    destination.reserveRecoveryFeedbackReceipt(
                            creditIntentId, System.currentTimeMillis());
            if (reservation != ConversationHistory.ReceiptReservationResult.RESERVED
                    && reservation != ConversationHistory.ReceiptReservationResult.ALREADY_RESERVED) {
                return false;
            }
            ConversationHistory.AppendOnceResult delivery =
                    destination.enqueueRecoveryFeedbackOnce(
                            creditIntentId,
                            RecoveryFeedbackReceiptLedger.REASON_EXPERIENCE_AMBIGUOUS_NOT_REPLAYED);
            if (delivery == ConversationHistory.AppendOnceResult.APPENDED) {
                reportPlayer(controller);
            }
            if (delivery != ConversationHistory.AppendOnceResult.APPENDED
                    && delivery != ConversationHistory.AppendOnceResult.ALREADY_PRESENT) {
                return false;
            }
            ConversationHistory.ReceiptTerminalResult terminal =
                    destination.markRecoveryFeedbackReceiptTerminal(
                    creditIntentId,
                    RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED,
                    System.currentTimeMillis());
            return terminal == ConversationHistory.ReceiptTerminalResult.MARKED_TERMINAL
                    || terminal == ConversationHistory.ReceiptTerminalResult.ALREADY_TERMINAL;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Sends only the localized player copy when an agentic outcome already owns model feedback. */
    public void reportPlayer(PlayerEngineController controller) {
        if (controller == null) {
            return;
        }
        try {
            if (controller.getWorld() != null && controller.getOwner() instanceof ServerPlayer owner) {
                AgentSideEffects.broadcastChatToPlayer(
                        controller.getWorld().getServer(), Component.translatable(playerTranslationKey), owner);
            }
        } catch (RuntimeException ignored) {
            // Player delivery is best effort; the caller has already secured its bounded model route.
        }
    }
}
