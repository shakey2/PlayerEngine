package com.player2.playerengine.retrieval;

import java.util.List;
import java.util.Set;

/**
 * Production retrieval seam shared by ordinary, retry, and deep-check callers.
 *
 * <p>The legacy overloads intentionally remain available for English-only callers.  New
 * production paths pass the immutable turn snapshot explicitly; implementations must not resolve
 * locale or learned state from mutable global settings during a lookup.</p>
 */
public interface ToolRetrievalService {
    List<RetrievalHit> retrieve(String goal, int topK);

    List<RetrievalHit> retrieve(String goal, int topK, Set<String> categoryFilter);

    RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                                           RetrievalConfidenceThresholds thresholds);

    ToolMetadataRegistry getRegistry();

    /**
     * Returns the service's committed turn fence. A composed service may replace one provisional
     * localized fence with an English fallback before prompt publication; canonical services return
     * {@code null} because they do not own locale policy.
     */
    default RetrievalTurnSnapshot effectiveSnapshot() { return null; }

    default RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                                                   RetrievalConfidenceThresholds thresholds,
                                                   RetrievalTurnSnapshot snapshot) {
        return retrieveWithConfidence(goal, topK, categoryFilter, thresholds);
    }

    default List<RetrievalHit> retrieve(String goal, int topK, RetrievalTurnSnapshot snapshot) {
        return retrieveWithConfidence(goal, topK, null, RetrievalConfidenceThresholds.defaults(), snapshot).hits();
    }

    /** Bounded source/status view suitable for diagnostics; never includes query text or phrases. */
    default List<RetrievalDiagnostic> diagnostics(RetrievalResult result) {
        if (result == null || result.hits() == null) return List.of();
        return result.hits().stream().limit(64)
                .map(hit -> new RetrievalDiagnostic(hit.toolId(), hit.evidenceKind(), hit.exactAuthority(),
                        hit.score(), hit.bm25Rank(), hit.minHashRank()))
                .toList();
    }

    record RetrievalDiagnostic(String commandId, RetrievalEvidenceKind source, boolean exact,
                               double score, int canonicalRank, int secondaryRank) {
        public RetrievalDiagnostic {
            if (commandId == null || source == null || !Double.isFinite(score) || score < 0.0) {
                throw new IllegalArgumentException("invalid retrieval diagnostic");
            }
        }
    }
}
