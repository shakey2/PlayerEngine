package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.overlay.ToolOverlayMerger;

import java.util.Collection;
import java.util.List;

/**
 * Lightweight harness for retrieval confidence cases (run from dev main if needed).
 */
public final class RetrievalConfidenceSelfTest {

    private RetrievalConfidenceSelfTest() {}

    public static boolean runAll() {
        ToolMetadataRegistry registry =
                ToolMetadataRegistry.create(ToolOverlayMerger.merge(SeedToolMetadata.retrievable(), List.of()));
        if (registry.getDocument("enchant_choose") != null
                || !registry.documents().keySet().equals(SeedToolMetadata.retrievableIds())) {
            return false;
        }
        ToolRetriever retriever = ToolRetriever.buildInMemory(registry);
        RetrievalConfidenceThresholds thresholds = RetrievalConfidenceThresholds.defaults();

        RetrievalResult empty = retriever.retrieveWithConfidence("xyzzy_nonexistent_q", 5, null, thresholds);
        if (!empty.confidence().empty() || !empty.confidence().weak()) {
            return false;
        }

        RetrievalResult strong = retriever.retrieveWithConfidence("get wood logs", 5, null, thresholds);
        if (strong.confidence().empty() || strong.hits().isEmpty()) {
            return false;
        }

        RetrievalConfidence repeatedCoverage = RetrievalConfidenceCalculator.compute(
                "wood wood logs",
                List.of(new RetrievalHit("get", 1.0, 1, 1)),
                registry,
                thresholds);
        RetrievalConfidence uniqueCoverage = RetrievalConfidenceCalculator.compute(
                "wood logs",
                List.of(new RetrievalHit("get", 1.0, 1, 1)),
                registry,
                thresholds);
        if (Double.compare(repeatedCoverage.queryTokenCoverage(), 1.0) != 0
                || Double.compare(repeatedCoverage.queryTokenCoverage(), uniqueCoverage.queryTokenCoverage()) != 0) {
            return false;
        }

        // Regression for the live French request that previously made an irrelevant chatclef hit look
        // confident: coverage must intersect normalized tokens, never match short tokens as substrings.
        RetrievalResult french = retriever.retrieveWithConfidence(
                "mina j'ai besoin de tron d'arbre peut tu en recuperer", 12, null, thresholds);
        if (french.hits().isEmpty()
                || !french.confidence().weak()
                || french.confidence().queryTokenCoverage() >= thresholds.weakTokenCoverage()
                || !french.confidence().shouldFallbackToFullList(true)
                || french.confidence().shouldFallbackToFullList(false)) {
            return false;
        }

        RetrievalConfidence knownStrong = new RetrievalConfidence(
                1.0, 0.1, 0.9, 1.0, false, false, RetrievalConfidence.REASON_STRONG);
        if (knownStrong.shouldFallbackToFullList(true)
                || knownStrong.shouldFallbackToFullList(false)) {
            return false;
        }

        RetrievalConfidenceThresholds strict = new RetrievalConfidenceThresholds(1.0, 1.0, 1.0, true);
        RetrievalResult lowScore = retriever.retrieveWithConfidence("get wood", 5, null, strict);
        if (!lowScore.confidence().weak()) {
            return false;
        }

        return true;
    }
}
