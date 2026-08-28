package com.player2.playerengine.agentic.elliegps;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, mutation-free selector for an explicitly requested saved structure waypoint.
 *
 * <p>The schema and thresholds are frozen retrieval-contract values.  A search degradation may
 * use the complete authoritative-store fallback, but no path relaxes the score or margin gates.</p>
 */
public final class StructureWaypointSelector {
    public static final String SCHEMA = "structure-waypoint-match-v1";
    public static final double RRF_K = 60.0;
    public static final double MIN_TOP_SCORE = 2.0 / 63.0;
    public static final double MIN_RELATIVE_MARGIN = 0.01;
    private static final double MARGIN_EPSILON = 1e-9;
    private static final Set<String> ALLOWED_TYPES = Set.of(
            WaypointTypes.IN_PROGRESS_BUILD, WaypointTypes.MY_STRUCTURE);

    private StructureWaypointSelector() {}

    public static Selection select(EllieGPSAccess access, String query, String currentDimension) {
        if (access == null || currentDimension == null || currentDimension.isBlank()) {
            return Selection.unavailable();
        }
        try {
            WaypointRankedSearchResult result = WaypointSearchService.findRanked(
                    access, query, currentDimension, ALLOWED_TYPES, true, 2);
            return evaluate(result);
        } catch (EllieGPSAccess.RuntimeClosedException closed) {
            return Selection.unavailable();
        } catch (RuntimeException failure) {
            return Selection.unavailable();
        }
    }

    /** Injectable pure seam used by boundary fixtures without mutating a store or acquiring a lease. */
    public static Selection evaluate(WaypointRankedSearchResult result) {
        Objects.requireNonNull(result, "result");
        if (result.status() != WaypointSearchStatus.INDEXED
                && result.status() != WaypointSearchStatus.FULL_STORE_FALLBACK) {
            return Selection.unavailable();
        }
        List<WaypointRankedHit> hits = result.hits();
        if (hits.isEmpty()) return Selection.noMatch(result.status());
        WaypointRankedHit top = hits.get(0);
        double topScore = top.score();
        if (!Double.isFinite(topScore) || topScore < MIN_TOP_SCORE) {
            return Selection.noMatch(result.status());
        }
        double secondScore = hits.size() < 2 ? 0.0 : hits.get(1).score();
        if (!Double.isFinite(secondScore) || secondScore < 0.0) return Selection.unavailable();
        double margin = (topScore - secondScore) / Math.max(topScore, MARGIN_EPSILON);
        if (!Double.isFinite(margin)) return Selection.unavailable();
        if (margin < MIN_RELATIVE_MARGIN) return Selection.ambiguous(top, margin, result.status());
        return Selection.match(top, margin, result.status());
    }

    public static Set<String> allowedTypes() { return new LinkedHashSet<>(ALLOWED_TYPES); }

    public enum Status { MATCH, AMBIGUOUS, NO_MATCH, SEARCH_UNAVAILABLE }

    public record Selection(
            Status status,
            WaypointRecord record,
            double topScore,
            double relativeMargin,
            WaypointSearchStatus searchStatus) {
        public Selection {
            status = Objects.requireNonNull(status, "status");
            record = record == null ? null : record.copy();
            if (!Double.isFinite(topScore) || topScore < 0.0) {
                throw new IllegalArgumentException("selection score must be finite and non-negative");
            }
            if (!Double.isFinite(relativeMargin)) {
                throw new IllegalArgumentException("selection margin must be finite");
            }
            if (searchStatus == null && status != Status.SEARCH_UNAVAILABLE) {
                throw new IllegalArgumentException("successful selection requires search status");
            }
        }

        static Selection match(WaypointRankedHit hit, double margin, WaypointSearchStatus status) {
            return new Selection(Status.MATCH, hit.record(), hit.score(), margin, status);
        }

        static Selection ambiguous(
                WaypointRankedHit hit, double margin, WaypointSearchStatus status) {
            return new Selection(Status.AMBIGUOUS, hit.record(), hit.score(), margin,
                    Objects.requireNonNull(status, "status"));
        }

        static Selection noMatch(WaypointSearchStatus status) {
            return new Selection(Status.NO_MATCH, null, 0.0, 1.0,
                    Objects.requireNonNull(status, "status"));
        }

        static Selection unavailable() {
            return new Selection(Status.SEARCH_UNAVAILABLE, null, 0.0, 0.0, null);
        }

        @Override
        public WaypointRecord record() {
            return record == null ? null : record.copy();
        }

        public boolean matched() { return status == Status.MATCH && record != null; }
    }
}
