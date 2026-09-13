package com.player2.playerengine.player2api;

import com.player2.playerengine.retrieval.RagPromptBuilder;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.commands.base.CommandExecutor;

import java.util.List;
import java.util.Set;

/**
 * Pure per-turn RAG prompt/cache state transition used by {@link AgentConversationData}.
 *
 * <p>The transition is deliberately independent of the model and Minecraft runtime. It makes the
 * bounded-list decision and carries the exact active/cache/pending state that the conversation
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
    static final String REQUEST_BUDGET_FAILURE_SOURCE = "request_budget_failure";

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
        // Retain the legacy parameters for callers, but never expand an active RAG turn to all tools.
        if (hits.isEmpty()) {
            return alwaysIncludeOnly(source);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                hits,
                Set.of(),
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
            return alwaysIncludeOnly(source);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                cachedHits,
                Set.of(),
                cachedHits,
                cachedPromptIdHash,
                cachedBlock,
                cachedBlock);
    }

    /** Render before publishing authority. Cache reuses candidates, never stale text or guessed IDs. */
    RagPromptStateTransition render(ToolMetadataRegistry registry, CommandExecutor executor) {
        RagPromptBuilder.RenderedPrompt rendered = RagPromptBuilder.renderValidCommands(
                registry, activeRetrievalHits, executor, RagPromptBuilder.ALWAYS_INCLUDE_IDS);
        return new RagPromptStateTransition(
                rendered.hits().isEmpty() ? Mode.ALWAYS_INCLUDE_ONLY : Mode.REDUCED_SUBSET,
                source,
                rendered.hits(),
                rendered.toolIds(),
                rendered.hits(),
                rendered.toolIds().hashCode(),
                rendered.block(),
                rendered.block());
    }

    static boolean commandNeedsPostDecisionRetry(Set<String> activeToolIds, String commandId) {
        return commandId != null
                && !commandId.isBlank()
                && (activeToolIds == null || !activeToolIds.contains(commandId));
    }

    static RagPromptStateTransition requestBudgetFailure() {
        return alwaysIncludeOnly(REQUEST_BUDGET_FAILURE_SOURCE);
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

}
