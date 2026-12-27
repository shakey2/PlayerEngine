package com.player2.playerengine.agentic.elliegps;

import java.util.List;
import net.minecraft.core.BlockPos;

/** Boundary fixtures for the frozen scored and proximity-aware selector contract. */
public final class StructureWaypointSelectorSelfTest {
    private StructureWaypointSelectorSelfTest() {}

    public static void runAll() {
        exactMinimumScoreMatches();
        thresholdAndMarginBoundariesAbstainOrMatch();
        tiesAreAmbiguousAndUnavailableIsNeverAHit();
        nearbyEvidenceBreaksEqualRelevanceTies();
        nearbyEvidenceBreaksSmallRelevanceDifferences();
        nearbyEqualDistanceRemainsAmbiguous();
        distantDuplicatesRemainAmbiguous();
        nearbyEvidenceNeverBypassesScoreThreshold();
        nearbyEvidenceNeverOverridesDistinctClearRelevance();
    }

    private static void exactMinimumScoreMatches() {
        WaypointRankedHit hit = hit(StructureWaypointSelector.MIN_TOP_SCORE);
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(List.of(hit), WaypointSearchStatus.FULL_STORE_FALLBACK));
        require(selection.status() == StructureWaypointSelector.Status.MATCH,
                "exact 2/63 fallback score was rejected");
        require(selection.searchStatus() == WaypointSearchStatus.FULL_STORE_FALLBACK,
                "fallback degradation status was lost");
    }

    private static void thresholdAndMarginBoundariesAbstainOrMatch() {
        StructureWaypointSelector.Selection low = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(hit(StructureWaypointSelector.MIN_TOP_SCORE - 1e-12)),
                        WaypointSearchStatus.INDEXED));
        require(low.status() == StructureWaypointSelector.Status.NO_MATCH,
                "below-threshold score was accepted");

        StructureWaypointSelector.Selection margin = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(hit(1.0), hit(0.99 - 1e-12)), WaypointSearchStatus.INDEXED));
        require(margin.status() == StructureWaypointSelector.Status.MATCH,
                "one-percent margin above the boundary was rejected");
    }

    private static void tiesAreAmbiguousAndUnavailableIsNeverAHit() {
        StructureWaypointSelector.Selection tie = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(List.of(hit(1.0), hit(1.0)), WaypointSearchStatus.INDEXED));
        require(tie.status() == StructureWaypointSelector.Status.AMBIGUOUS,
                "tied structure candidates were not ambiguous");
        StructureWaypointSelector.Selection unavailable = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(List.of(hit(1.0)), WaypointSearchStatus.FAILED_SEARCH_ERROR));
        require(unavailable.status() == StructureWaypointSelector.Status.SEARCH_UNAVAILABLE,
                "failed search was treated as a match");
    }

    private static void nearbyEvidenceBreaksEqualRelevanceTies() {
        BlockPos origin = new BlockPos(0, 64, 0);
        WaypointRankedHit near = hit(1.0, new BlockPos(1, 64, 0));
        WaypointRankedHit far = hit(1.0, new BlockPos(16, 64, 0));
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(List.of(near, far), WaypointSearchStatus.INDEXED), origin);
        require(selection.status() == StructureWaypointSelector.Status.MATCH,
                "clear nearest position did not disambiguate equal relevance scores");
        require(selection.record().id.equals(near.record().id),
                "nearest-position evidence selected the wrong structure");
        require(selection.relativeMargin() >= StructureWaypointSelector.MIN_RELATIVE_MARGIN,
                "nearest-position evidence did not report its deterministic margin");
    }

    private static void nearbyEqualDistanceRemainsAmbiguous() {
        BlockPos origin = new BlockPos(0, 64, 0);
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(hit(1.0, new BlockPos(1, 64, 0)), hit(1.0, new BlockPos(-1, 64, 0))),
                        WaypointSearchStatus.INDEXED),
                origin);
        require(selection.status() == StructureWaypointSelector.Status.AMBIGUOUS,
                "equal-distance equal-text structures were silently selected");
    }

    private static void nearbyEvidenceBreaksSmallRelevanceDifferences() {
        BlockPos origin = new BlockPos(0, 64, 0);
        WaypointRankedHit near = hit(2.0 / 64.0, new BlockPos(1, 64, 0));
        WaypointRankedHit far = hit(2.0 / 61.0, new BlockPos(16, 64, 0));
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(List.of(near, far), WaypointSearchStatus.INDEXED),
                origin);
        require(selection.status() == StructureWaypointSelector.Status.MATCH
                        && selection.record().id.equals(near.record().id),
                "semantic-equivalence cohort did not rescue the nearby fourth RRF rank");
        require(selection.topScore() >= StructureWaypointSelector.MIN_TOP_SCORE,
                "semantic-equivalence cohort lost its relevance score floor");
    }

    private static void distantDuplicatesRemainAmbiguous() {
        BlockPos origin = new BlockPos(0, 64, 0);
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(
                                hit(1.0, new BlockPos(64, 64, 0)),
                                hit(0.5, new BlockPos(96, 64, 0))),
                        WaypointSearchStatus.INDEXED),
                origin);
        require(selection.status() == StructureWaypointSelector.Status.AMBIGUOUS,
                "location evidence selected between duplicate structures far from the companion");
    }

    private static void nearbyEvidenceNeverBypassesScoreThreshold() {
        BlockPos origin = new BlockPos(0, 64, 0);
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(
                                hit(StructureWaypointSelector.MIN_TOP_SCORE - 1e-12,
                                        new BlockPos(1, 64, 0)),
                                hit(StructureWaypointSelector.MIN_TOP_SCORE - 2e-12,
                                        new BlockPos(16, 64, 0))),
                        WaypointSearchStatus.INDEXED),
                origin);
        require(selection.status() == StructureWaypointSelector.Status.NO_MATCH,
                "nearby evidence bypassed the minimum relevance score");
    }

    private static void nearbyEvidenceNeverOverridesDistinctClearRelevance() {
        BlockPos origin = new BlockPos(0, 64, 0);
        WaypointRankedHit relevantFar = hit(1.0, new BlockPos(16, 64, 0));
        WaypointRankedHit weakerNear = hit(
                0.5, new BlockPos(1, 64, 0), WaypointTypes.MY_STRUCTURE);
        StructureWaypointSelector.Selection selection = StructureWaypointSelector.evaluate(
                new WaypointRankedSearchResult(
                        List.of(weakerNear, relevantFar), WaypointSearchStatus.INDEXED),
                origin);
        require(selection.status() == StructureWaypointSelector.Status.MATCH
                        && selection.record().id.equals(relevantFar.record().id),
                "nearby evidence overrode a distinct clear relevance winner");
    }

    private static WaypointRankedHit hit(double score) {
        return hit(score, new BlockPos(1, 64, 2));
    }

    private static WaypointRankedHit hit(double score, BlockPos position) {
        return hit(score, position, WaypointTypes.IN_PROGRESS_BUILD);
    }

    private static WaypointRankedHit hit(double score, BlockPos position, String type) {
        WaypointRecord record = StructureWaypointService.newInProgressRecord(
                "minecraft:overworld", position,
                StructureWaypointDataSelfTest.sample(), 0L, WaypointRecord.ORIGIN_BOT_PLACED);
        record.type = type;
        return new WaypointRankedHit(record, score, 1, 1);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
