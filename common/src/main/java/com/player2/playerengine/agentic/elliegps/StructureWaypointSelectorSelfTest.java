package com.player2.playerengine.agentic.elliegps;

import java.util.List;

/** Boundary fixtures for the frozen scored selector contract. */
public final class StructureWaypointSelectorSelfTest {
    private StructureWaypointSelectorSelfTest() {}

    public static void runAll() {
        exactMinimumScoreMatches();
        thresholdAndMarginBoundariesAbstainOrMatch();
        tiesAreAmbiguousAndUnavailableIsNeverAHit();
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

    private static WaypointRankedHit hit(double score) {
        WaypointRecord record = StructureWaypointService.newInProgressRecord(
                "minecraft:overworld", new net.minecraft.core.BlockPos(1, 64, 2),
                StructureWaypointDataSelfTest.sample(), 0L, WaypointRecord.ORIGIN_BOT_PLACED);
        return new WaypointRankedHit(record, score, 1, 1);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
