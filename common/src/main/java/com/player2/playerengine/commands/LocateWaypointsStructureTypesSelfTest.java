package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.elliegps.StructureWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import java.util.Set;
import java.util.List;

/** Exact domain and query-free structure rendering contract for locate_waypoints revision 2. */
public final class LocateWaypointsStructureTypesSelfTest {
    private LocateWaypointsStructureTypesSelfTest() {
    }

    public static void runAll() {
        String boundedFallback = LocateWaypointsCommand.resultPayload(
                List.of("(24,69,71) " + "long structure description ".repeat(100)), true);
        require(boundedFallback.startsWith(WaypointReportFormatter.searchFallbackModel()),
                "long waypoint descriptions must not truncate the model's fallback notice");
        require(boundedFallback.equals(WaypointReportFormatter.boundModel(boundedFallback)),
                "the combined waypoint result must remain bounded");
        require(LocateWaypointsCommand.supportedTypes().equals(Set.of(
                        WaypointTypes.INVENTORY,
                        WaypointTypes.FARM,
                        WaypointTypes.IN_PROGRESS_BUILD,
                        WaypointTypes.MY_STRUCTURE)),
                "locate domain must contain exactly the four reviewed waypoint types");
        StructureWaypointData data = new StructureWaypointData(
                "maximum_level_enchanting_station/compact_two_tier",
                1,
                "00dcb8b3c5be64c5bb9cec47c99fb5962d4adaec65f64cae2cdaa748a4bb6098",
                "11dcb8b3c5be64c5bb9cec47c99fb5962d4adaec65f64cae2cdaa748a4bb6098",
                "Maximum-Level Enchanting Station — Compact Two-Tier",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.name",
                "Maximum-level enchanting station, compact two-tier, 15 bookshelves.",
                "schematic.playerengine.maximum_level_enchanting_station.compact_two_tier.completed_description",
                "00000000-0000-0000-0000-000000000001",
                StructureWaypointData.OperationMode.NEW_BUILD,
                StructureWaypointData.Activity.COMPLETE,
                new int[] {0, 64, 0},
                new int[] {0, 64, 1},
                new int[] {-2, 64, -2},
                new int[] {2, 65, 0},
                new int[] {5, 2, 3},
                "NORTH",
                16,
                16,
                10L,
                "11dcb8b3c5be64c5bb9cec47c99fb5962d4adaec65f64cae2cdaa748a4bb6098",
                "NONE");
        String model = WaypointReportFormatter.structureLocateHitModel(
                "0 64 1", WaypointTypes.MY_STRUCTURE, data, false);
        require(model.contains(data.canonicalNameSnapshot()), "model row uses reviewed name snapshot");
        require(model.contains(data.shortDescriptionSnapshot()), "model row uses reviewed lifecycle snapshot");
        require(!model.contains("secret request"), "model row has no query input seam");
        require(WaypointReportFormatter.nearestResultsModel().contains("clear top-matching")
                        && WaypointReportFormatter.nearestResultsModel().contains("nearest-first")
                        && WaypointReportFormatter.nearestResultsModel().contains(
                        "other matches keep their relative relevance order")
                        && WaypointReportFormatter.nearestResultsModel().contains(
                        "distinct relevance ambiguity stays unresolved"),
                "structure-identity proximity ordering is not exposed to the model");
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("LocateWaypointsStructureTypesSelfTest: all checks passed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
