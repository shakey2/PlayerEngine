package com.player2.playerengine.retrieval.learning;

import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.ToolRetrievalService;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Shared deep-check apply: HTTP rephrase, merge retry queries, resolve learn suggestion conflicts.
 */
public final class RagDeepCheckPipeline {

    private RagDeepCheckPipeline() {}

    public record ApplyResult(
            RetrievalResult activeResult,
            String promptSource,
            Optional<AliasLearnSuggestion> learnSuggestion,
            boolean deepCheckAttempted,
            boolean success
    ) {
        public static ApplyResult noOp(RetrievalResult firstPass) {
            return new ApplyResult(firstPass, "first_pass", Optional.empty(), false, false);
        }

        public static ApplyResult skipped(RetrievalResult firstPass, String skipReason) {
            String reason = skipReason != null && skipReason.matches("[a-zA-Z0-9_]{1,64}")
                    ? skipReason.toLowerCase(java.util.Locale.ROOT) : "unavailable";
            return new ApplyResult(firstPass, "deep_check_skipped_" + reason, Optional.empty(), true, false);
        }
    }

    /**
     * Runs deep-check rephrase and merges retry queries into retrieval results.
     *
     * @param reserveSlot when false, caller already called {@link DeepCheckBudgetGate#reserveDeepCheckSlot}
     */
    public static ApplyResult apply(
            ToolRetrievalService retriever,
            String goalText,
            int topK,
            Set<String> categoryFilter,
            RetrievalConfidenceThresholds thresholds,
            RetrievalResult firstPass,
            Player2APIService apiService,
            CommandExecutor commandExecutor,
            Player2PayerResolution.ApiBillingContext billing,
            boolean reserveSlot,
            String logContext) {
        return apply(retriever, null, goalText, topK, categoryFilter, thresholds, firstPass,
                apiService, commandExecutor, billing, reserveSlot, logContext);
    }

    public static ApplyResult apply(
            ToolRetrievalService retriever,
            RetrievalTurnSnapshot snapshot,
            String goalText,
            int topK,
            Set<String> categoryFilter,
            RetrievalConfidenceThresholds thresholds,
            RetrievalResult firstPass,
            Player2APIService apiService,
            CommandExecutor commandExecutor,
            Player2PayerResolution.ApiBillingContext billing,
            boolean reserveSlot,
            String logContext) {
        if (reserveSlot) {
            DeepCheckBudgetGate.SkipReason skip = DeepCheckBudgetGate.preflight(billing);
            if (skip != DeepCheckBudgetGate.SkipReason.NONE) {
                return ApplyResult.skipped(firstPass, skip.name());
            }
            if (!DeepCheckBudgetGate.reserveDeepCheckSlot(billing)) {
                return ApplyResult.skipped(firstPass, "deep_check_cap_skip");
            }
        }

        DeepCheckAttemptResult attempt = DeepCheckRephraseService.runWithoutBudgetReserve(
                apiService,
                commandExecutor,
                goalText,
                firstPass.hits(),
                retriever.getRegistry(),
                firstPass.confidence(),
                billing);
        return mergeAttempt(retriever, snapshot, goalText, topK, categoryFilter, thresholds, firstPass, attempt);
    }

    /** Local half shared by the initial, asynchronously resolved fallback and legacy chat-worker repairs. */
    public static ApplyResult mergeAttempt(ToolRetrievalService retriever, RetrievalTurnSnapshot snapshot,
            String goalText, int topK, Set<String> categoryFilter, RetrievalConfidenceThresholds thresholds,
            RetrievalResult firstPass, DeepCheckAttemptResult attempt) {
        if (attempt.response().isEmpty()) {
            return ApplyResult.skipped(firstPass, attempt.skipReason());
        }

        DeepCheckResponse response = attempt.response().get();
        RetrievalResult best = mergeRetries(
                retriever, snapshot, goalText, topK, categoryFilter, thresholds, firstPass, response.retryQueries());
        String source = best == firstPass ? "first_pass" : "retry_query";

        Optional<AliasLearnSuggestion> learn = response.learn();
        if (learn.isPresent() && !best.hits().isEmpty()) {
            String topId = best.hits().get(0).toolId();
            if (!topId.equals(learn.get().toolId())) {
                learn = Optional.empty();
            }
        }

        return new ApplyResult(best, source, learn, true, true);
    }

    public static RetrievalResult mergeRetries(
            ToolRetrievalService retriever,
            String goalText,
            int topK,
            Set<String> categoryFilter,
            RetrievalConfidenceThresholds thresholds,
            RetrievalResult firstPass,
            List<String> retryQueries) {
        return mergeRetries(retriever, null, goalText, topK, categoryFilter, thresholds, firstPass, retryQueries);
    }

    public static RetrievalResult mergeRetries(
            ToolRetrievalService retriever,
            RetrievalTurnSnapshot snapshot,
            String goalText,
            int topK,
            Set<String> categoryFilter,
            RetrievalConfidenceThresholds thresholds,
            RetrievalResult firstPass,
            List<String> retryQueries) {
        RetrievalResult best = firstPass;
        for (String query : retryQueries) {
            RetrievalResult retry = retriever.retrieveWithConfidence(
                    query, topK, categoryFilter, thresholds, snapshot);
            if (!retry.hits().isEmpty()
                    && (best.hits().isEmpty() || retry.confidence().topScore() > best.confidence().topScore())) {
                best = retry;
            }
        }
        return best;
    }
}
