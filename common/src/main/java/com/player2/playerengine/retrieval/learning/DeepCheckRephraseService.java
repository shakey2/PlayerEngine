package com.player2.playerengine.retrieval.learning;

import com.google.gson.JsonObject;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.AiTaskClass;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * Calls Player2 Default profile (RERANKING) for bounded retry queries and optional learn hints.
 */
public final class DeepCheckRephraseService {

    private static final Logger LOGGER = LogManager.getLogger(DeepCheckRephraseService.class);

    private DeepCheckRephraseService() {}

    public static DeepCheckAttemptResult run(
            Player2APIService apiService,
            CommandExecutor commandExecutor,
            String ownerUtterance,
            List<RetrievalHit> firstPassHits,
            ToolMetadataRegistry registry,
            RetrievalConfidence confidence,
            Player2PayerResolution.ApiBillingContext billing) {
        DeepCheckBudgetGate.SkipReason skip = DeepCheckBudgetGate.preflight(billing);
        if (skip != DeepCheckBudgetGate.SkipReason.NONE) {
            return DeepCheckAttemptResult.skipped(skip.name().toLowerCase());
        }
        if (!DeepCheckBudgetGate.reserveDeepCheckSlot(billing)) {
            return DeepCheckAttemptResult.skipped("deep_check_cap_skip");
        }
        return runWithoutBudgetReserve(
                apiService, commandExecutor, ownerUtterance, firstPassHits, registry, confidence, billing);
    }

    /** Caller must preflight and reserve the deep-check slot when using this directly. */
    public static DeepCheckAttemptResult runWithoutBudgetReserve(
            Player2APIService apiService,
            CommandExecutor commandExecutor,
            String ownerUtterance,
            List<RetrievalHit> firstPassHits,
            ToolMetadataRegistry registry,
            RetrievalConfidence confidence,
            Player2PayerResolution.ApiBillingContext billing) {
        String prompt = DeepCheckPrompt.buildUserPrompt(ownerUtterance, firstPassHits, registry, confidence);
        return request(apiService, prompt).validate(commandExecutor);
    }

    /** The I/O worker never reads a live command registry. Validation belongs to the continuation. */
    public record Reply(JsonObject json, String skipReason) {
        public DeepCheckAttemptResult validate(CommandExecutor executor) {
            if (json == null) return DeepCheckAttemptResult.skipped(skipReason);
            try {
                return DeepCheckResponseValidator.validate(json, executor);
            } catch (RuntimeException invalid) {
                return DeepCheckAttemptResult.skipped("malformed_json");
            }
        }
    }

    public static Reply request(Player2APIService apiService, String prompt) {
        ConversationHistory history = new ConversationHistory(
                "You output strict JSON only for command retrieval repair.", null);
        history.addUserMessage(prompt, apiService);

        try {
            String content = apiService.completeConversationToString(history, AiTaskClass.RERANKING,
                    Player2Feature.FINDING_ACTIONS);
            JsonObject json = DeepCheckJsonParser.parseOrExtract(content);
            if (json == null) {
                LOGGER.warn("[B5] deep-check malformed_json");
                return new Reply(null, "malformed_json");
            }
            return new Reply(json, "");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (msg.contains("budget_hard")) {
                return new Reply(null, "budget_hard_skip");
            }
            LOGGER.warn("[B5] deep-check failed: {}", e.getClass().getSimpleName());
            return new Reply(null, "deep_check_request_failed");
        }
    }
}
