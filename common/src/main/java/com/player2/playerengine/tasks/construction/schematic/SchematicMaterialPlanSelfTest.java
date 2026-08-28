package com.player2.playerengine.tasks.construction.schematic;

import java.util.List;

/** Focused pure checks for receipt-driven material depletion and live deficit selection. */
public final class SchematicMaterialPlanSelfTest {
    private SchematicMaterialPlanSelfTest() {
    }

    public static void run() {
        require(SchematicBuildTask.materialRemainingAfterDebits(4, 0) == 4,
                "fresh demand must equal the frozen shopping list");
        require(SchematicBuildTask.materialRemainingAfterDebits(4, 1) == 3,
                "one settled placement debit must remove exactly one unit");
        require(SchematicBuildTask.materialRemainingAfterDebits(4, 4) == 0,
                "settled debits must exhaust demand");
        require(SchematicBuildTask.materialRemainingAfterDebits(4, 1, 1) == 4,
                "one missing settled unit must reopen exactly one replacement demand");
        require(SchematicBuildTask.materialRemainingAfterDebits(4, 1, 2) == 3,
                "replacement settlement must debit only the replacement unit");
        require(SchematicBuildTask.materialLiveDeficit(4, 1, 1) == 2,
                "live deficit must use remaining demand, not the original total");
        require(SchematicBuildTask.materialLiveDeficit(4, 1, 3) == 0,
                "carried stock covering remaining demand must not trigger a gather");
        require(SchematicBuildTask.materialLiveDeficit(4, 4, 0) == 0,
                "fully debited material must never be gathered again");
        require(SchematicBuildTask.materialLiveDeficit(8, 4, 8, 0) == 4,
                "a four-layer theft must reopen exactly four replacement uses");
        require(SchematicBuildTask.materialLiveDeficit(8, 4, 9, 0) == 3,
                "one settled replacement use must reduce layered demand by one");
        require(SchematicBuildTask.materialLiveDeficit(2, 1, 2, 0) == 1,
                "a half double-slab theft must reopen one replacement use");
        require(SchematicBuildTask.exactAcquisitionTarget(3, 2) == 5,
                "same-item wrong-key stock must offset an item-only gather target");
        require(SchematicBuildTask.exactAcquisitionDeficit(2, 0) == 2,
                "wrong-key stock must not reduce the exact-key deficit");
        require(!SchematicBuildTask.exactAcquisitionSatisfied(1, 2),
                "an incomplete exact-key acquisition must not pass its postcondition");
        require(SchematicBuildTask.exactAcquisitionSatisfied(2, 2),
                "a completed exact-key acquisition must pass its postcondition");
        require(SchematicBuildTask.normalizeRestoredMaterialPhase(SchematicBuildTask.Phase.GATHER)
                        == SchematicBuildTask.Phase.RECONCILE,
                "reconstructed gather phases must rescan before material planning");
        require(SchematicBuildTask.normalizeRestoredMaterialPhase(SchematicBuildTask.Phase.BUILD_LAYER)
                        == SchematicBuildTask.Phase.RECONCILE,
                "restored build phases must reconstruct the frozen material view before mutation");
        require(SchematicBuildTask.statusAfterCommitFault(false, false)
                        == SchematicBuildOutcome.Status.PERSISTENCE_FAILURE,
                "pre-soft-commit failure must remain persistence failure");
        require(SchematicBuildTask.statusAfterCommitFault(true, false)
                        == SchematicBuildOutcome.Status.SUCCESS,
                "AFTER_SOFT_COMMIT failure must preserve physical success");
        require(SchematicBuildTask.statusAfterCommitFault(true, true)
                        == SchematicBuildOutcome.Status.SUCCESS,
                "AFTER_PROMOTION failure must preserve success");
        require(SchematicBuildTask.statusAfterCommitFault(false, true)
                        == SchematicBuildOutcome.Status.SUCCESS,
                "confirmed promotion must preserve success during recovery");
        List<String> degradation = SchematicBuildTask.successDegradationTokens(true, true);
        require(degradation.equals(List.of(
                        "waypoint_promotion_pending", "structure_waypoint_index_degraded")),
                "success degradation must aggregate and order promotion/index warnings");
        require(SchematicBuildTask.successDegradationTokens(true, true).equals(degradation),
                "success degradation tokens must be deterministic and deduplicated");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
