package com.player2.playerengine.retrieval;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Assesses lexical support for the leading candidate. RRF scores describe rank, not relevance.
 */
final class RetrievalConfidenceCalculator {

    private static final double EPSILON = 1e-9;

    private RetrievalConfidenceCalculator() {}

    static RetrievalConfidence compute(
            String goal,
            List<RetrievalHit> hits,
            ToolMetadataRegistry registry,
            RetrievalConfidenceThresholds thresholds) {
        if (hits == null || hits.isEmpty()) {
            boolean weak = thresholds.forceDeepCheckOnEmpty();
            return new RetrievalConfidence(
                    0.0, 0.0, 0.0, 0.0, true, weak, RetrievalConfidence.REASON_EMPTY);
        }

        double topScore = hits.get(0).score();
        double secondScore = hits.size() > 1 ? hits.get(1).score() : 0.0;
        double gapRatio = (topScore - secondScore) / Math.max(topScore, EPSILON);
        double coverage = queryTokenCoverage(goal, hits.get(0).toolId(), registry);

        String reason = RetrievalConfidence.REASON_STRONG;
        boolean weak = false;

        // A BM25-only RRF top-two gap is always 1/62, regardless of the query's support.
        // Keep fused scores for diagnostics only; ambiguity does not invalidate the shortlist.
        if (coverage < thresholds.weakTokenCoverage()) {
            weak = true;
            reason = RetrievalConfidence.REASON_LOW_COVERAGE;
        }

        return new RetrievalConfidence(topScore, secondScore, gapRatio, coverage, false, weak, reason);
    }

    private static double queryTokenCoverage(String goal, String topToolId, ToolMetadataRegistry registry) {
        Set<String> queryTokens = new HashSet<>();
        for (String token : RetrievalTokenizer.tokenize(goal)) {
            queryTokens.add(token);
        }
        if (queryTokens.isEmpty()) {
            return 1.0;
        }
        ToolDocument doc = registry.getDocument(topToolId);
        if (doc == null) {
            return 0.0;
        }
        Set<String> searchableTokens = new HashSet<>();
        for (String token : RetrievalTokenizer.tokenize(doc.indexedText())) {
            searchableTokens.add(token);
        }
        searchableTokens.retainAll(queryTokens);
        return (double) searchableTokens.size() / queryTokens.size();
    }
}
