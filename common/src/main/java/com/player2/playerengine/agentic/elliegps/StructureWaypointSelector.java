package com.player2.playerengine.agentic.elliegps;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;

/**
 * Pure, mutation-free selector for an explicitly requested saved structure waypoint.
 *
 * <p>Exact saved names/descriptions are checked over the complete bounded store before approximate
 * retrieval. Approximate thresholds remain frozen, including on full-store fallback. Location can
 * only distinguish duplicate records of the same saved structure near the companion.</p>
 */
public final class StructureWaypointSelector {
    public static final String SCHEMA = "structure-waypoint-match-v2";
    public static final String LOCATION_SCHEMA = "structure-waypoint-location-v2";
    public static final double RRF_K = 60.0;
    public static final double MIN_TOP_SCORE = 2.0 / 63.0;
    public static final double MIN_RELATIVE_MARGIN = 0.01;
    public static final int MAX_CURRENT_LOCATION_DISTANCE_BLOCKS = 32;
    private static final long MAX_CURRENT_LOCATION_DISTANCE_SQUARED =
            (long) MAX_CURRENT_LOCATION_DISTANCE_BLOCKS * MAX_CURRENT_LOCATION_DISTANCE_BLOCKS;
    static final double MARGIN_EPSILON = 1e-9;
    private static final Set<String> ALLOWED_TYPES = Set.of(
            WaypointTypes.IN_PROGRESS_BUILD, WaypointTypes.MY_STRUCTURE);

    private StructureWaypointSelector() {}

    public static Selection select(EllieGPSAccess access, String query, String currentDimension) {
        return select(access, query, currentDimension, null);
    }

    /**
     * Selects using the companion's current position as an additional deterministic evidence
     * source. Proximity can only distinguish exact semantic duplicates of one saved structure,
     * never different structures or lifecycle types.
     */
    public static Selection select(
            EllieGPSAccess access, String query, String currentDimension, BlockPos origin) {
        if (access == null || currentDimension == null || currentDimension.isBlank()) {
            return Selection.unavailable();
        }
        try {
            Selection exact = evaluateExact(WaypointSearchService.findExactStructures(
                    access.publishedRecords(), query, currentDimension), origin);
            if (exact.status() != Status.NO_MATCH) return exact;
            WaypointRankedSearchResult result = origin == null
                    ? WaypointSearchService.findRanked(
                            access, query, currentDimension, ALLOWED_TYPES, true, 2)
                    : WaypointSearchService.findRankedNearest(
                            access, query, currentDimension, ALLOWED_TYPES, true, origin, 2);
            return evaluate(result, origin);
        } catch (EllieGPSAccess.RuntimeClosedException closed) {
            return Selection.unavailable();
        } catch (RuntimeException failure) {
            return Selection.unavailable();
        }
    }

    /** Exact evidence carries no RRF score; every matching identity is checked before any cap. */
    static Selection evaluateExact(WaypointSearchResult result, BlockPos origin) {
        if (result.status() != WaypointSearchStatus.AUTHORITATIVE_EXACT) return Selection.unavailable();
        List<WaypointRecord> matches = result.records();
        if (matches.size() > WaypointSearchService.MAX_AUTHORITATIVE_RECORDS) return Selection.unavailable();
        if (matches.isEmpty()) return Selection.noMatch(result.status());
        WaypointRecord first = matches.get(0);
        if (matches.size() == 1) {
            return new Selection(Status.MATCH, first, 0.0, 1.0, result.status());
        }
        for (WaypointRecord match : matches) {
            if (!WaypointSearchService.sameStructureRetrievalIdentity(first, match)) {
                return new Selection(Status.AMBIGUOUS, first, 0.0, 0.0, result.status());
            }
        }
        if (origin == null) {
            return new Selection(Status.AMBIGUOUS, first, 0.0, 0.0, result.status());
        }
        List<WaypointRecord> nearest = new ArrayList<>(matches);
        nearest.sort(Comparator
                .comparingLong((WaypointRecord record) ->
                        WaypointSearchService.squaredDistanceSaturated(record, origin))
                .thenComparing(record -> record.id));
        first = nearest.get(0);
        double margin = proximityMargin(
                WaypointSearchService.squaredDistanceSaturated(first, origin),
                WaypointSearchService.squaredDistanceSaturated(nearest.get(1), origin));
        return new Selection(margin >= MIN_RELATIVE_MARGIN ? Status.MATCH : Status.AMBIGUOUS,
                first, 0.0, margin, result.status());
    }

    /** Injectable pure seam used by boundary fixtures without mutating a store or acquiring a lease. */
    public static Selection evaluate(WaypointRankedSearchResult result) {
        Objects.requireNonNull(result, "result");
        if (!usable(result.status())) return Selection.unavailable();
        List<WaypointRankedHit> hits = result.hits();
        if (hits.size() > 2) return Selection.unavailable();
        return evaluateFrozenText(hits, result.status());
    }

    /**
     * Evaluates ranked rows with bounded current-location evidence.  Search may spatially reorder
     * duplicate records whose retrieval text is identical, so this path computes their relevance
     * maximum independently.  All non-duplicate rows retain the frozen text-only behavior.
     */
    public static Selection evaluate(WaypointRankedSearchResult result, BlockPos origin) {
        Objects.requireNonNull(result, "result");
        if (origin == null) return evaluate(result);
        if (!usable(result.status())) return Selection.unavailable();
        List<WaypointRankedHit> hits = result.hits();
        if (hits.size() > 2) return Selection.unavailable();
        if (hits.size() != 2) {
            return evaluateFrozenText(hits, result.status());
        }
        WaypointRankedHit first = hits.get(0);
        WaypointRankedHit second = hits.get(1);
        double firstScore = first.score();
        double secondScore = second.score();
        if (!Double.isFinite(firstScore) || firstScore < 0.0
                || !Double.isFinite(secondScore) || secondScore < 0.0) {
            return Selection.unavailable();
        }
        if (!WaypointSearchService.sameStructureRetrievalIdentity(
                first.record(), second.record())) {
            return evaluateFrozenText(
                    firstScore >= secondScore ? hits : List.of(second, first), result.status());
        }
        WaypointRankedHit relevanceTop = secondScore > firstScore ? second : first;
        double topScore = Math.max(firstScore, secondScore);
        if (topScore < MIN_TOP_SCORE) {
            return Selection.noMatch(result.status());
        }
        double runnerUpScore = Math.min(firstScore, secondScore);
        double textMargin = (topScore - runnerUpScore) / Math.max(topScore, MARGIN_EPSILON);
        if (!Double.isFinite(textMargin)) return Selection.unavailable();

        long firstDistance = WaypointSearchService.squaredDistanceSaturated(first.record(), origin);
        long secondDistance = WaypointSearchService.squaredDistanceSaturated(second.record(), origin);
        double proximityMargin = proximityMargin(firstDistance, secondDistance);
        if (proximityMargin < MIN_RELATIVE_MARGIN) {
            return Selection.ambiguous(relevanceTop, textMargin, result.status());
        }
        WaypointRankedHit nearer = firstDistance < secondDistance ? first : second;
        return new Selection(
                Status.MATCH, nearer.record(), topScore, proximityMargin, result.status());
    }

    private static double proximityMargin(long firstDistance, long secondDistance) {
        long nearDistance = Math.min(firstDistance, secondDistance);
        if (firstDistance == Long.MAX_VALUE
                || secondDistance == Long.MAX_VALUE
                || firstDistance == secondDistance
                || nearDistance > MAX_CURRENT_LOCATION_DISTANCE_SQUARED) {
            return 0.0;
        }
        long farDistance = Math.max(firstDistance, secondDistance);
        double proximityMargin = ((double) farDistance - nearDistance)
                / Math.max((double) farDistance, 1.0D);
        return Double.isFinite(proximityMargin) ? proximityMargin : 0.0;
    }

    private static Selection evaluateFrozenText(
            List<WaypointRankedHit> hits, WaypointSearchStatus status) {
        if (hits.isEmpty()) return Selection.noMatch(status);
        WaypointRankedHit top = hits.get(0);
        double topScore = top.score();
        if (!Double.isFinite(topScore) || topScore < MIN_TOP_SCORE) {
            return Selection.noMatch(status);
        }
        double secondScore = hits.size() < 2 ? 0.0 : hits.get(1).score();
        if (!Double.isFinite(secondScore) || secondScore < 0.0) {
            return Selection.unavailable();
        }
        double margin = (topScore - secondScore) / Math.max(topScore, MARGIN_EPSILON);
        if (!Double.isFinite(margin)) return Selection.unavailable();
        if (margin < MIN_RELATIVE_MARGIN) return Selection.ambiguous(top, margin, status);
        return Selection.match(top, margin, status);
    }

    private static boolean usable(WaypointSearchStatus status) {
        return status == WaypointSearchStatus.INDEXED
                || status == WaypointSearchStatus.FULL_STORE_FALLBACK;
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
