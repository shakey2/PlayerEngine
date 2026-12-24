package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.overlay.ToolOverlayMerger;

import java.util.Collection;
import java.util.List;

/**
 * Lightweight harness for retrieval confidence cases (run from dev main if needed).
 */
public final class RetrievalConfidenceSelfTest {

    private RetrievalConfidenceSelfTest() {}

    public static void main(String[] args) {
        if (!runAll()) {
            throw new AssertionError("RetrievalConfidenceSelfTest failed");
        }
    }

    public static boolean runAll() {
        ToolMetadataRegistry registry =
                ToolMetadataRegistry.create(ToolOverlayMerger.merge(SeedToolMetadata.retrievable(), List.of()));
        if (registry.getDocument("enchant_choose") != null
                || !registry.documents().keySet().equals(SeedToolMetadata.retrievableIds())) {
            return false;
        }
        ToolRetriever retriever = ToolRetriever.buildInMemory(registry);
        RetrievalConfidenceThresholds thresholds = RetrievalConfidenceThresholds.defaults();

        boolean autonomyProbeMismatch = false;
        for (String probe : List.of("guard this place", "wait here", "come here", "follow me", "stop")) {
            RetrievalResult result = retriever.retrieveWithConfidence(probe, 5, null, thresholds);
            String first = result.hits().isEmpty() ? "<none>" : result.hits().get(0).toolId();
            System.out.println("AutonomyEnglishProbe query=" + probe + " first=" + first);
            String expected = switch (probe) {
                case "guard this place" -> "set_default_state";
                case "wait here" -> "set_default_state";
                case "come here" -> "goto";
                case "follow me" -> "follow";
                case "stop" -> "stop";
                default -> throw new AssertionError("Unexpected probe: " + probe);
            };
            autonomyProbeMismatch |= !expected.equals(first);
        }
        RetrievalResult autonomyOff = retriever.retrieveWithConfidence("turn off autonomous mode", 5, null, thresholds);
        System.out.println("AutonomyEnglishProbe query=turn off autonomous mode hits="
                + autonomyOff.hits().stream().limit(3).map(hit -> hit.toolId() + ":" + hit.score()).toList()
                + " weak=" + autonomyOff.confidence().weak());
        // This hit was already strong before the English contract change; preserve the baseline and its warning.
        ToolDocument chatclef = registry.getDocument("chatclef");
        if (autonomyOff.hits().isEmpty()
                || !"chatclef".equals(autonomyOff.hits().get(0).toolId())
                || chatclef == null
                || !chatclef.whenToUse().contains(
                        "This is not the switch for autonomous mode; that switch is on the companion's card.")) {
            return false;
        }
        if (autonomyProbeMismatch) return false;

        RetrievalResult empty = retriever.retrieveWithConfidence("xyzzy_nonexistent_q", 5, null, thresholds);
        if (!empty.confidence().empty() || !empty.confidence().weak()) {
            return false;
        }

        RetrievalResult strong = retriever.retrieveWithConfidence("get wood logs", 5, null, thresholds);
        if (strong.confidence().empty() || strong.hits().isEmpty() || strong.confidence().weak()
                || !"get".equals(strong.hits().get(0).toolId())) {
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

        // Saved score/gap knobs cannot reinstate the rank-confidence defect. Coverage still gates
        // unsupported words; scores are neither confidence probabilities nor BM25 thresholds.
        RetrievalConfidenceThresholds retiredKnobs = new RetrievalConfidenceThresholds(1.0, 1.0, 0.35, true);
        RetrievalResult supported = retriever.retrieveWithConfidence("get wood", 5, null, retiredKnobs);
        if (supported.confidence().weak()) {
            return false;
        }
        RetrievalConfidenceThresholds strictCoverage = new RetrievalConfidenceThresholds(0, 0, 1.0, true);
        RetrievalResult unsupported = retriever.retrieveWithConfidence("get wood zqxv", 5, null, strictCoverage);
        if (!unsupported.confidence().weak()
                || !RetrievalConfidence.REASON_LOW_COVERAGE.equals(unsupported.confidence().reason())) {
            return false;
        }

        return true;
    }
}
