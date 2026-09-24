package com.player2.playerengine.agentic.elliegps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Real store/CAS regression for the frozen cane planting refresh used at scan, commit, and cancel. */
public final class CaneExpectedRefreshSelfTest {
    private static final String DIMENSION = "minecraft:overworld";

    private CaneExpectedRefreshSelfTest() {}

    public static void runAll() throws Exception {
        Path root = Files.createTempDirectory("cane-expected-refresh");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSAccess access = runtime.registry().getOrLoad(EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-0000000000d1"), "cane-refresh"));
            BlockPos unchangedSource = new BlockPos(10, 70, 10);
            FarmWaypointObservation unchanged = observation(unchangedSource);
            WaypointRecord accepted = register(access, unchanged);
            WaypointMutationResult refreshed = FarmWaypointService.refreshCaneExpected(
                    access, accepted, access.mutationGeneration(), unchanged,
                    FarmPlantingRestrictionUpdate.preserve());
            require(committed(refreshed) && !refreshed.current().stale
                            && refreshed.current().id.equals(accepted.id),
                    "unchanged full farm did not refresh through frozen CAS");

            BlockPos deletedSource = new BlockPos(30, 70, 10);
            FarmWaypointObservation deletedObservation = observation(deletedSource);
            WaypointRecord deleted = register(access, deletedObservation);
            long deletedGeneration = access.mutationGeneration();
            require(committed(access.delete(deleted.id)), "delete fixture did not commit");
            require(!committed(FarmWaypointService.refreshCaneExpected(
                    access, deleted, deletedGeneration, deletedObservation,
                    FarmPlantingRestrictionUpdate.preserve()))
                            && access.byId(deleted.id) == null,
                    "scan/commit/cancel refresh recreated a deleted frozen farm");

            BlockPos replacedSource = new BlockPos(50, 70, 10);
            FarmWaypointObservation replacedObservation = observation(replacedSource);
            WaypointRecord replaced = register(access, replacedObservation);
            long replacedGeneration = access.mutationGeneration();
            WaypointRecord foreign = replaced.copy();
            foreign.description = "foreign same-ID farm owner";
            require(committed(access.upsert(foreign)), "same-ID replacement fixture did not commit");
            require(!committed(FarmWaypointService.refreshCaneExpected(
                    access, replaced, replacedGeneration, replacedObservation,
                    FarmPlantingRestrictionUpdate.preserve()))
                            && "foreign same-ID farm owner".equals(access.byId(replaced.id).description),
                    "frozen refresh overwrote another same-ID farm owner");

            BlockPos readdedSource = new BlockPos(70, 70, 10);
            FarmWaypointObservation readdedObservation = observation(readdedSource);
            WaypointRecord original = register(access, readdedObservation);
            long originalGeneration = access.mutationGeneration();
            require(committed(access.delete(original.id)) && committed(access.upsert(original.copy())),
                    "delete/readd fixture did not commit");
            require(!committed(FarmWaypointService.refreshCaneExpected(
                    access, original, originalGeneration, readdedObservation,
                    FarmPlantingRestrictionUpdate.preserve())),
                    "same-content delete/readd bypassed frozen generation");
        } finally {
            runtime.close();
        }
    }

    private static WaypointRecord register(EllieGPSAccess access, FarmWaypointObservation observation) {
        WaypointMutationResult result = FarmWaypointService.registerOrRefresh(
                access, observation, WaypointRecord.ORIGIN_BOT_PLACED);
        require(committed(result) && result.current() != null,
                "completed cane fixture did not register");
        return result.current();
    }

    private static FarmWaypointObservation observation(BlockPos source) {
        return FarmWaypointObservation.sugarCane(
                DIMENSION, source, Direction.NORTH, 18, 18, List.of(), 0);
    }

    private static boolean committed(WaypointMutationResult result) {
        return result != null && (result.status() == WaypointMutationStatus.COMMITTED
                || result.status() == WaypointMutationStatus.COMMITTED_INDEX_DEGRADED
                || result.status() == WaypointMutationStatus.NO_CHANGE
                || result.status() == WaypointMutationStatus.NO_CHANGE_INDEX_DEGRADED);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError("CaneExpectedRefreshSelfTest: " + reason);
    }
}
