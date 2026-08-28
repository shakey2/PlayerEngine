package com.player2.playerengine.player2api;

import com.player2.playerengine.retrieval.RagPromptBuilder;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalResult;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure per-turn RAG prompt/cache state transition used by {@link AgentConversationData}.
 *
 * <p>The transition is deliberately independent of the model and Minecraft runtime. It makes the
 * full-list safety decision and carries the exact active/cache/pending state that the conversation
 * object installs, so deterministic tests exercise the production state path rather than a parallel
 * test-only policy.
 */
record RagPromptStateTransition(
        Mode mode,
        String source,
        List<RetrievalHit> activeRetrievalHits,
        Set<String> activePromptToolIds,
        List<RetrievalHit> cachedRetrievalHits,
        int cachedPromptIdHash,
        String cachedValidCommandsBlock,
        String pendingValidCommandsBlock
) {

    static final String FALLBACK_FULL_PROMPT_SOURCE = "fallback_full_prompt";

    enum Mode {
        FULL_LIST,
        REDUCED_SUBSET,
        ALWAYS_INCLUDE_ONLY
    }

    RagPromptStateTransition {
        source = source == null ? "" : source;
        activeRetrievalHits = activeRetrievalHits == null ? List.of() : List.copyOf(activeRetrievalHits);
        activePromptToolIds = activePromptToolIds == null ? Set.of() : Set.copyOf(activePromptToolIds);
        cachedRetrievalHits = cachedRetrievalHits == null ? List.of() : List.copyOf(cachedRetrievalHits);
    }

    static RagPromptStateTransition fromActiveResult(
            RetrievalResult activeResult,
            boolean fallbackToFullList,
            Set<String> fullCommandIds,
            Set<String> reducedToolIds,
            String source) {
        List<RetrievalHit> hits = activeResult == null || activeResult.hits() == null
                ? List.of()
                : activeResult.hits();
        boolean useFullFallback = activeResult != null
                && activeResult.confidence() != null
                && activeResult.confidence().shouldFallbackToFullList(fallbackToFullList);
        if (useFullFallback) {
            return fullList(FALLBACK_FULL_PROMPT_SOURCE, fullCommandIds);
        }
        if (hits.isEmpty()) {
            return fallbackToFullList
                    ? fullList(source, fullCommandIds)
                    : alwaysIncludeOnly(source);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                hits,
                reducedToolIds,
                hits,
                0,
                null,
                null);
    }

    static RagPromptStateTransition fromCache(
            List<RetrievalHit> cachedHits,
            String cachedBlock,
            int cachedPromptIdHash,
            boolean fallbackToFullList,
            Set<String> fullCommandIds,
            String source) {
        if (cachedHits == null || cachedHits.isEmpty() || cachedBlock == null) {
            return fallbackToFullList
                    ? fullList(FALLBACK_FULL_PROMPT_SOURCE, fullCommandIds)
                    : alwaysIncludeOnly(source);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                cachedHits,
                toolIdsFromHits(cachedHits),
                cachedHits,
                cachedPromptIdHash,
                cachedBlock,
                cachedBlock);
    }

    RagPromptStateTransition withReducedPromptBlock(int promptIdHash, String block) {
        if (mode != Mode.REDUCED_SUBSET) {
            return this;
        }
        return new RagPromptStateTransition(
                mode,
                source,
                activeRetrievalHits,
                activePromptToolIds,
                cachedRetrievalHits,
                promptIdHash,
                block,
                block);
    }

    static boolean commandNeedsPostDecisionRetry(Set<String> activeToolIds, String commandId) {
        return commandId != null
                && !commandId.isBlank()
                && (activeToolIds == null || !activeToolIds.contains(commandId));
    }

    private static RagPromptStateTransition fullList(String source, Set<String> fullCommandIds) {
        return new RagPromptStateTransition(
                Mode.FULL_LIST,
                source,
                List.of(),
                fullCommandIds,
                List.of(),
                0,
                null,
                null);
    }

    private static RagPromptStateTransition alwaysIncludeOnly(String source) {
        return new RagPromptStateTransition(
                Mode.ALWAYS_INCLUDE_ONLY,
                source,
                List.of(),
                Set.of(),
                List.of(),
                0,
                null,
                null);
    }

    private static Set<String> toolIdsFromHits(List<RetrievalHit> hits) {
        Set<String> ids = new HashSet<>();
        for (RetrievalHit hit : hits) {
            ids.add(hit.toolId());
        }
        ids.addAll(RagPromptBuilder.ALWAYS_INCLUDE_IDS);
        return ids;
    }
}
