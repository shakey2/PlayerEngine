package com.player2.playerengine.memory.retrieval;

import com.player2.playerengine.memory.MemoryGraph;
import com.player2.playerengine.memory.MergePlan;
import com.player2.playerengine.memory.ingest.MemoryExplicitFactExtractor;
import com.player2.playerengine.memory.retrieval.EgoGraphTraversal.EgoNode;
import com.player2.playerengine.memory.retrieval.MemoryRetrievalConfidence.BoundaryVerdict;
import com.player2.playerengine.retrieval.RetrievalHit;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight self-test for memory retrieval of explicit durable facts/preferences.
 *
 * <p>Run manually with assertions enabled: {@code java -ea ...MemoryRetrieverSelfTest}.
 */
public final class MemoryRetrieverSelfTest {
    private MemoryRetrieverSelfTest() {}

    public static void main(String[] args) {
        querySynonymsNormalize();
        askTellBoundaryGatesNoMemoryNote();
        durablePreferenceRetrievesThroughNormalizedQuery();
        System.out.println("MemoryRetrieverSelfTest: PASS");
    }

    private static void querySynonymsNormalize() {
        String normalized = MemoryRetriever.normalizeQueryText("What is my favourite colour and videogame?");
        assert normalized.equals("What is my favorite color and video game?") : normalized;
    }

    private static void askTellBoundaryGatesNoMemoryNote() {
        assert MemoryRetriever.isExplicitRecallRequest(
                "Do you remember how we fixed enchanting last session?");
        assert MemoryRetriever.isExplicitRecallRequest(
                "Do you recall the enchanting fix from our previous session?");
        assert MemoryRetriever.isExplicitRecallRequest(
                "What do you remember about our enchanting test yesterday?");
        assert MemoryRetriever.isExplicitRecallRequest(
                "Do you remember the enchanting fix from last session? Use it again.");

        assert !MemoryRetriever.isExplicitRecallRequest(
                "We fixed enchanting last time by moving the lapis first.");
        assert !MemoryRetriever.isExplicitRecallRequest("Try that enchanting fix again.");
        assert !MemoryRetriever.isExplicitRecallRequest("Remember to bring lapis.");
        assert !MemoryRetriever.isExplicitRecallRequest("Could you remember to drop those items?");
        assert !MemoryRetriever.isExplicitRecallRequest("Remember what to bring tomorrow.");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Remember when you go mining to bring lapis.");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Can you remember these coordinates for later?");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Can you recall the enchanting coordinates tomorrow?");
        assert !MemoryRetriever.isExplicitRecallRequest("Can you recall the coordinates later?");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Do you remember the lapis when we leave?");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Do you remember how we fixed enchanting?");
        assert !MemoryRetriever.isExplicitRecallRequest("I remember how we fixed enchanting.");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Last time you asked, \"do you remember the fix?\"");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Transcript: do you remember what happened last session?");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Luna, do you remember the enchanting fix from last session?");
        assert !MemoryRetriever.isExplicitRecallRequest(
                "Do you remember that you need to bring lapis? You forgot it last time.");

        MemoryGraph emptyGraph = new MemoryGraph();
        Optional<String> tellMiss = MemoryBlockSerializer.serialize(
                BoundaryVerdict.NO_MEMORY, List.of(), emptyGraph,
                MemoryBlockSerializer.DEFAULT_BLOCK_CHAR_CAP, false);
        assert tellMiss.isEmpty() : tellMiss;

        Optional<String> askMiss = MemoryBlockSerializer.serialize(
                BoundaryVerdict.NO_MEMORY, List.of(), emptyGraph,
                MemoryBlockSerializer.DEFAULT_BLOCK_CHAR_CAP, true);
        assert askMiss.isPresent();
        assert askMiss.get().contains("long-term graph memory") : askMiss.get();
        assert askMiss.get().contains("visible chat history") : askMiss.get();
    }

    private static void durablePreferenceRetrievesThroughNormalizedQuery() {
        MemoryGraph graph = new MemoryGraph();
        MergePlan plan = MemoryExplicitFactExtractor.buildPlan(MemoryExplicitFactExtractor.extract(
                "User Message: [shakey2]: my favorite color is green",
                "owner", "Ellie", "Ellie"), 100L);
        assert plan != null;
        String nodeId = plan.upserts().get(0).id;
        graph.apply(plan);

        MemoryRetriever retriever = new MemoryRetriever(null);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        List<String> seedIds = retriever.entityLinkSeeds(
                graph, "Do you remember my favourite colour?", deadline, null);
        assert seedIds.contains(nodeId) : seedIds;

        MemoryRetriever.Thresholds thresholds = MemoryRetriever.Thresholds.defaults();
        List<EgoNode> ego = EgoGraphTraversal.traverse(
                graph,
                seedIds,
                101L,
                thresholds.maxHops,
                thresholds.maxEgoNodes,
                thresholds.decayBase,
                thresholds.gameTimeUnit,
                deadline);
        List<RetrievalHit> ranked = EpisodicReranker.rerank(ego, 101L, thresholds.topK, null);
        int specificSeedMatches = MemoryRetriever.countSpecificSeedMatches(graph, seedIds, "Ellie", "shakey2");
        double confidence = MemoryRetrievalConfidence.confidence(
                normalizedTopScore(ranked), ranked.size(), seedIds.size());
        BoundaryVerdict verdict = MemoryRetrievalConfidence.verdict(
                false, confidence, seedIds.size(), specificSeedMatches, thresholds.minConfidence);
        assert verdict == BoundaryVerdict.HAS_MEMORY : verdict;

        Optional<String> block = MemoryBlockSerializer.serialize(
                verdict, ranked, graph, thresholds.blockCharCap, true);
        assert block.isPresent();
        assert block.get().contains("shakey2 favorite color") : block.get();
        assert block.get().contains("green") : block.get();
    }

    private static double normalizedTopScore(List<RetrievalHit> ranked) {
        if (ranked == null || ranked.isEmpty()) {
            return 0.0;
        }
        double max = 3.0 / (EpisodicReranker.RRF_K + 1.0);
        return Math.min(1.0, ranked.get(0).score() / max);
    }
}
