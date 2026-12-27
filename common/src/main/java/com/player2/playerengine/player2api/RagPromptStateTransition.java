package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.decision.DecisionOutcome;
import com.player2.playerengine.player2api.decision.DecisionRanking;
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
 * shortlist/full-catalogue decision and carries the exact active/cache/pending state that the conversation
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
        String pendingValidCommandsBlock,
        RagPromptBuilder.FullCommandCatalog fullCatalog,
        String decisionHint,
        RagPromptBuilder.Guidance guidance
) {

    static final String FALLBACK_FULL_PROMPT_SOURCE = "fallback_full_prompt";
    static final String REQUEST_BUDGET_FAILURE_SOURCE = "request_budget_failure";

    enum Mode {
        FULL_LIST,
        REDUCED_SUBSET,
        ALWAYS_INCLUDE_ONLY,
        /** Command decisions: core controls + ranked commands in full + name index + one hint (advisory). */
        DECISION_SUBSET
    }

    RagPromptStateTransition {
        source = source == null ? "" : source;
        activeRetrievalHits = activeRetrievalHits == null ? List.of() : List.copyOf(activeRetrievalHits);
        activePromptToolIds = activePromptToolIds == null ? Set.of() : Set.copyOf(activePromptToolIds);
        cachedRetrievalHits = cachedRetrievalHits == null ? List.of() : List.copyOf(cachedRetrievalHits);
    }

    RagPromptStateTransition(
            Mode mode,
            String source,
            List<RetrievalHit> activeRetrievalHits,
            Set<String> activePromptToolIds,
            List<RetrievalHit> cachedRetrievalHits,
            int cachedPromptIdHash,
            String cachedValidCommandsBlock,
            String pendingValidCommandsBlock,
            RagPromptBuilder.FullCommandCatalog fullCatalog) {
        this(mode, source, activeRetrievalHits, activePromptToolIds, cachedRetrievalHits, cachedPromptIdHash,
                cachedValidCommandsBlock, pendingValidCommandsBlock, fullCatalog, null, RagPromptBuilder.Guidance.NONE);
    }

    /** Derive additional help from the request before ranking. A suggestion alone must not expand the set. */
    static RagPromptStateTransition decisionBaseline(String goal) {
        var guidance = new RagPromptBuilder.Guidance(false, WaypointPromptContext.plantingOrSetup(goal));
        return fullList("decision_first").withGuidance(guidance.withGoal(goal));
    }

    /** Keep the input turn's guidance and cache separate from the decision ranking. */
    static RagPromptStateTransition fromDecision(
            DecisionRanking ranking,
            RagPromptStateTransition fallback,
            String source) {
        return fromDecision(ranking, fallback, source, false);
    }

    /** As above; with autonomous mode on, the hint of a request that may be ambiguous offers the resume field. */
    static RagPromptStateTransition fromDecision(
            DecisionRanking ranking,
            RagPromptStateTransition fallback,
            String source,
            boolean autonomyOn) {
        if (ranking == null || !ranking.informative() || ranking.top3().isEmpty()) {
            return fallback.withSource(DecisionOutcome.DECISION_FALLBACK.code());
        }
        List<RetrievalHit> ranked = ranking.top3().stream()
                .map(id -> new RetrievalHit(id, 0.0, new int[0]))
                .toList();
        return new RagPromptStateTransition(
                Mode.DECISION_SUBSET,
                source,
                ranked,
                Set.of(),
                fallback.cachedRetrievalHits(),
                fallback.cachedPromptIdHash(),
                fallback.cachedValidCommandsBlock(),
                null,
                null,
                ranking.hint(autonomyOn),
                fallback.guidance());
    }

    RagPromptStateTransition withSource(String newSource) {
        return new RagPromptStateTransition(mode, newSource, activeRetrievalHits, activePromptToolIds,
                cachedRetrievalHits, cachedPromptIdHash, cachedValidCommandsBlock, pendingValidCommandsBlock,
                fullCatalog, decisionHint, guidance);
    }

    RagPromptStateTransition withGoal(String goal) {
        return withGuidance(guidance.withGoal(goal));
    }

    RagPromptStateTransition withGuidance(RagPromptBuilder.Guidance newGuidance) {
        if (newGuidance.equals(guidance)) return this;
        return new RagPromptStateTransition(mode, source, activeRetrievalHits, activePromptToolIds,
                cachedRetrievalHits, cachedPromptIdHash, cachedValidCommandsBlock, pendingValidCommandsBlock,
                fullCatalog, decisionHint, newGuidance);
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
        // The renderer derives authority from the live executor, never the supplied candidate IDs.
        RagPromptBuilder.Guidance guidance = RagPromptBuilder.Guidance.fromHits(hits);
        if (hits.isEmpty() || activeResult.confidence() == null || activeResult.confidence().weak()) {
            return (fallbackToFullList ? fullList(source) : alwaysIncludeOnly(source)).withGuidance(guidance);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                hits,
                Set.of(),
                hits,
                0,
                null,
                null,
                null,
                null,
                guidance);
    }

    static RagPromptStateTransition fromCache(
            List<RetrievalHit> cachedHits,
            String cachedBlock,
            int cachedPromptIdHash,
            boolean fallbackToFullList,
            Set<String> fullCommandIds,
            String source) {
        if (cachedHits == null || cachedHits.isEmpty() || cachedBlock == null) {
            return fallbackToFullList ? fullList(source) : alwaysIncludeOnly(source);
        }
        return new RagPromptStateTransition(
                Mode.REDUCED_SUBSET,
                source,
                cachedHits,
                Set.of(),
                cachedHits,
                cachedPromptIdHash,
                cachedBlock,
                cachedBlock,
                null);
    }

    /** Render before publishing authority. Cache reuses candidates, never stale text or guessed IDs. */
    RagPromptStateTransition render(ToolMetadataRegistry registry, CommandExecutor executor) {
        if (mode == Mode.FULL_LIST) {
            RagPromptBuilder.FullCommandCatalog catalog = RagPromptBuilder.renderFullCommandCatalog(
                    executor, guidance, !DecisionOutcome.DECISION_RECOVERY.code().equals(source));
            // Empty pending text deliberately fails final preflight and reports the existing bounded
            // player/model failure instead of claiming an incomplete catalogue was published.
            String block = catalog == null ? "" : catalog.block();
            Set<String> ids = catalog == null ? Set.of() : catalog.toolIds();
            return new RagPromptStateTransition(Mode.FULL_LIST, source, List.of(), ids,
                    List.of(), ids.hashCode(), block, block, catalog, null, guidance);
        }
        // A controls-only fallback may be followed by a ranked answer. Retain its flags without exposing tasks yet.
        RagPromptBuilder.RenderedPrompt rendered = RagPromptBuilder.renderGuidedCommands(
                registry, activeRetrievalHits, executor,
                mode == Mode.ALWAYS_INCLUDE_ONLY ? RagPromptBuilder.Guidance.NONE : guidance, decisionHint);
        if (mode == Mode.DECISION_SUBSET) {
            if (rendered.hits().isEmpty()) {
                // No ranked command is registered any more: today's weak-turn prompt.
                return fullList("unusable_rendered_hits").withGuidance(guidance).render(registry, executor);
            }
            // Name-index ids stay outside the detailed set; the cache keeps the fallback's fields.
            return new RagPromptStateTransition(Mode.DECISION_SUBSET, source, rendered.hits(), rendered.toolIds(),
                    cachedRetrievalHits, cachedPromptIdHash, cachedValidCommandsBlock, rendered.block(), null,
                    decisionHint, guidance);
        }
        if (mode == Mode.REDUCED_SUBSET && rendered.hits().isEmpty()) {
            return fullList("unusable_rendered_hits").withGuidance(guidance).render(registry, executor);
        }
        return new RagPromptStateTransition(
                rendered.hits().isEmpty() ? Mode.ALWAYS_INCLUDE_ONLY : Mode.REDUCED_SUBSET,
                source,
                rendered.hits(),
                rendered.toolIds(),
                rendered.hits(),
                rendered.toolIds().hashCode(),
                rendered.block(),
                rendered.block(),
                null,
                null,
                guidance);
    }

    static boolean commandNeedsPostDecisionRetry(Set<String> activeToolIds, String commandId) {
        return commandId != null
                && !commandId.isBlank()
                && (activeToolIds == null || !activeToolIds.contains(commandId));
    }

    static RagPromptStateTransition requestBudgetFailure() {
        return alwaysIncludeOnly(REQUEST_BUDGET_FAILURE_SOURCE);
    }

    private static RagPromptStateTransition fullList(String source) {
        return new RagPromptStateTransition(Mode.FULL_LIST, source, List.of(), Set.of(),
                List.of(), 0, null, null, null);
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
                null,
                null);
    }

}
