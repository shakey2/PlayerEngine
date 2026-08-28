package com.player2.playerengine.player2api;

import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalResult;

import java.util.List;
import java.util.Set;

/** Deterministic checks for the production RAG prompt/cache state transition. */
public final class RagPromptStateTransitionSelfTest {

    private RagPromptStateTransitionSelfTest() {}

    public static void runAll() {
        RetrievalHit weakHit = new RetrievalHit("chatclef", 0.02, 1, 2);
        RetrievalResult weak = new RetrievalResult(
                List.of(weakHit),
                new RetrievalConfidence(0.02, 0.01, 0.5, 0.1, false, true,
                        RetrievalConfidence.REASON_LOW_COVERAGE));
        Set<String> fullIds = Set.of("get", "chatclef", "idle");
        Set<String> reducedIds = Set.of("chatclef", "idle");

        RagPromptStateTransition weakFull = RagPromptStateTransition.fromActiveResult(
                weak, true, fullIds, reducedIds, "first_pass");
        require(weakFull.mode() == RagPromptStateTransition.Mode.FULL_LIST,
                "weak fallback-enabled result must select full-list mode");
        require(RagPromptStateTransition.FALLBACK_FULL_PROMPT_SOURCE.equals(weakFull.source()),
                "weak fallback must record the stable full-prompt source");
        require(weakFull.activeRetrievalHits().isEmpty()
                        && weakFull.cachedRetrievalHits().isEmpty()
                        && weakFull.cachedPromptIdHash() == 0
                        && weakFull.cachedValidCommandsBlock() == null
                        && weakFull.pendingValidCommandsBlock() == null,
                "weak fallback must clear active, cached, and pending reduced state");
        require(weakFull.activePromptToolIds().equals(fullIds),
                "full-list fallback must expose every registered command id");

        RagPromptStateTransition infoOnlyFull = RagPromptStateTransition.fromCache(
                weakFull.cachedRetrievalHits(),
                weakFull.cachedValidCommandsBlock(),
                weakFull.cachedPromptIdHash(),
                true,
                fullIds,
                "first_pass");
        require(infoOnlyFull.mode() == RagPromptStateTransition.Mode.FULL_LIST
                        && RagPromptStateTransition.FALLBACK_FULL_PROMPT_SOURCE.equals(infoOnlyFull.source())
                        && infoOnlyFull.activePromptToolIds().equals(fullIds),
                "cache-empty info-only reuse must remain on the full-list path");
        require(!RagPromptStateTransition.commandNeedsPostDecisionRetry(
                        infoOnlyFull.activePromptToolIds(), "get"),
                "a full-list info-only turn must not qualify for post-decision retry");

        RagPromptStateTransition weakSubset = RagPromptStateTransition.fromActiveResult(
                weak, false, fullIds, reducedIds, "first_pass");
        require(weakSubset.mode() == RagPromptStateTransition.Mode.REDUCED_SUBSET
                        && weakSubset.activeRetrievalHits().equals(List.of(weakHit))
                        && weakSubset.cachedRetrievalHits().equals(List.of(weakHit))
                        && weakSubset.activePromptToolIds().equals(reducedIds),
                "weak fallback-disabled result must preserve reduced active/cache state");
        RagPromptStateTransition weakSubsetCached = weakSubset.withReducedPromptBlock(17, "reduced-block");
        RagPromptStateTransition infoOnlySubset = RagPromptStateTransition.fromCache(
                weakSubsetCached.cachedRetrievalHits(),
                weakSubsetCached.cachedValidCommandsBlock(),
                weakSubsetCached.cachedPromptIdHash(),
                false,
                fullIds,
                "first_pass");
        require(infoOnlySubset.mode() == RagPromptStateTransition.Mode.REDUCED_SUBSET
                        && "reduced-block".equals(infoOnlySubset.pendingValidCommandsBlock())
                        && infoOnlySubset.activePromptToolIds().contains("chatclef"),
                "cache reuse with fallback disabled must preserve the reduced subset");

        RetrievalResult strong = new RetrievalResult(
                List.of(new RetrievalHit("get", 0.03, 1, 1)),
                new RetrievalConfidence(0.03, 0.01, 0.66, 1.0, false, false,
                        RetrievalConfidence.REASON_STRONG));
        RagPromptStateTransition strongSubset = RagPromptStateTransition.fromActiveResult(
                strong, true, fullIds, Set.of("get", "idle"), "first_pass");
        require(strongSubset.mode() == RagPromptStateTransition.Mode.REDUCED_SUBSET
                        && strongSubset.activeRetrievalHits().size() == 1
                        && strongSubset.cachedRetrievalHits().size() == 1,
                "strong result must preserve reduced active/cache state");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
