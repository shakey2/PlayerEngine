package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.List;

/** Deterministic typed farm preselection checks. */
public final class FarmPlantingSelectorSelfTest {
    private FarmPlantingSelectorSelfTest() {
    }

    public static void runAll() {
        exactCanePlantingKeepsTheFixedCrop();
        List<FarmPlantingRequest> carrots = List.of(
                new FarmPlantingRequest("minecraft:carrot", 10));
        WaypointRecord farther = farm(new BlockPos(20, 64, 0), 20, null);
        WaypointRecord nearestFull = farm(new BlockPos(4, 64, 0), 0, null);
        FarmPlantingSelector.Selection selected = FarmPlantingSelector.automatic(
                List.of(farther, nearestFull),
                "minecraft:overworld",
                BlockPos.ZERO,
                carrots);
        require(selected.successful()
                        && nearestFull.id.equals(selected.candidates().get(0).id)
                        && farther.id.equals(selected.candidates().get(1).id),
                "cached capacity must not suppress nearest-first live reconciliation");

        FarmPlantingSelector.Selection full = FarmPlantingSelector.automatic(
                List.of(nearestFull), "minecraft:overworld", BlockPos.ZERO, carrots);
        require(full.successful() && full.candidates().size() == 1,
                "a cached-full farm must still be live-scanned before rejection");

        require(FarmPlantingSelector.exactMetadataFailure(
                        nearestFull, carrots, FarmPlantingPolicy.preserve())
                        == PlantFarmReason.NONE,
                "exact cached capacity must also defer to the live scan");

        WaypointRecord wheatOnly = farm(
                new BlockPos(2, 64, 0), 20, "minecraft:wheat_seeds");
        FarmPlantingSelector.Selection policy = FarmPlantingSelector.automatic(
                List.of(wheatOnly), "minecraft:overworld", BlockPos.ZERO, carrots);
        require(policy.failure() == PlantFarmReason.NO_POLICY_COMPATIBLE_FARM,
                "planting restriction conflict needs a distinct outcome");
    }

    private static void exactCanePlantingKeepsTheFixedCrop() {
        BlockPos center = new BlockPos(12, 64, -4);
        WaypointRecord trench = farm(center, 18, null);
        trench.data = FarmWaypointData.sugarCane(Direction.NORTH, 18, 18, List.of(), null);
        for (String suffix : List.of("single", "single:sugar_cane", "single:minecraft:sugar_cane", "preserve", "")) {
            var parsed = FarmPlantingRequestParser.parse("sugar_cane=7", center, suffix);
            require(parsed.valid() && parsed.totalCount() == 7 && center.equals(parsed.exactCenter())
                            && parsed.policy().equals(FarmPlantingPolicy.preserve()),
                    "exact cane quantity, center and fixed crop must survive " + suffix);
            require(FarmPlantingSelector.exactMetadataFailure(trench, parsed.requests(), parsed.policy())
                            == PlantFarmReason.NONE, "valid cane request must reach the live scan");
            require(FarmPlantingSelector.exactMetadataFailure(farm(center, 18, null), parsed.requests(), parsed.policy())
                            == PlantFarmReason.UNSUPPORTED_FARM_DATA, "ordinary plots cannot grow cane");
        }
        for (String raw : List.of("carrot=1,sugar_cane=7", "minecraft:sugar_cane=7,carrot=1")) {
            for (String policy : List.of("", "preserve", "mixed")) {
                require(!FarmPlantingRequestParser.parse(raw, center, policy).valid()
                                && !FarmPlantingRequestParser.parse(raw, null, policy).valid(),
                        "cane and ordinary crops require separate farms");
            }
            var combined = FarmPlantingRequestParser.parseRequests(raw);
            var ordinary = farm(center, 18, null);
            require(FarmPlantingSelector.exactMetadataFailure(ordinary, combined, FarmPlantingPolicy.preserve())
                            == PlantFarmReason.TYPE_CONFLICT
                            && FarmPlantingSelector.automatic(List.of(ordinary), ordinary.dimension, center, combined)
                            .failure() == PlantFarmReason.TYPE_CONFLICT, "direct selection must also refuse mixed cane");
        }
        var splitCane = List.of(new FarmPlantingRequest("sugar_cane", 4),
                new FarmPlantingRequest("minecraft:sugar_cane", 3));
        var ordinary = farm(center.offset(4, 0, 0), 18, null);
        var onlyTrench = FarmPlantingSelector.automatic(List.of(ordinary, trench), trench.dimension, center, splitCane);
        require(onlyTrench.successful() && onlyTrench.candidates().size() == 1
                        && onlyTrench.candidates().get(0).id.equals(trench.id)
                        && FarmPlantingSelector.exactMetadataFailure(ordinary, splitCane, FarmPlantingPolicy.preserve())
                        == PlantFarmReason.UNSUPPORTED_FARM_DATA
                        && FarmPlantingSelector.exactMetadataFailure(trench, splitCane, FarmPlantingPolicy.preserve())
                        == PlantFarmReason.NONE, "split cane entries still require a cane trench");
        var duplicate = FarmPlantingRequestParser.parseArgs(java.util.Map.of(
                "requests", "minecraft:sugar_cane=4,sugar_cane=3", "farm_policy", "single",
                "x", "12", "y", "64", "z", "-4"));
        require(duplicate.valid() && duplicate.totalCount() == 7 && duplicate.requests().size() == 1
                        && duplicate.policy().equals(FarmPlantingPolicy.preserve()), "merge aliases before validating");
        require(FarmPlantingRequestParser.parse("carrot=1,wheat_seeds=7", center, "mixed").valid(),
                "ordinary mixed planting is still valid");
        var mixed = FarmPlantingRequestParser.parse("minecraft:sugar_cane=7", center, "mixed");
        require(mixed.valid() && FarmPlantingSelector.exactMetadataFailure(trench, mixed.requests(), mixed.policy())
                        == PlantFarmReason.EXACT_FARM_POLICY_CONFLICT, "never clear a trench restriction");
        require(!FarmPlantingRequestParser.parse("sugar_cane=7", center, "single:carrot").valid()
                        && !FarmPlantingRequestParser.parse("sugar_cane=7", center, "single:").valid()
                        && !FarmPlantingRequestParser.parse("carrot=7", center, "single").valid()
                        && !FarmPlantingRequestParser.parse("sugar_cane=7,carrot=1", center, "single").valid()
                        && !FarmPlantingRequestParser.parse("sugar_cane=7", null, "single").valid()
                        && !FarmPlantingRequestParser.parse("sugar_cane=7", null, "single:sugar_cane").valid(),
                "only an exact, unambiguous cane request gets the shorthand");
    }

    private static WaypointRecord farm(BlockPos center, int open, String restriction) {
        WaypointRecord record = new WaypointRecord();
        record.id = WaypointRecord.idFor("minecraft:overworld", center);
        record.type = WaypointTypes.FARM;
        record.dimension = "minecraft:overworld";
        record.pos = new int[]{center.getX(), center.getY(), center.getZ()};
        record.data = new FarmWaypointData(4, 80, open, List.of(), restriction);
        return record;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
