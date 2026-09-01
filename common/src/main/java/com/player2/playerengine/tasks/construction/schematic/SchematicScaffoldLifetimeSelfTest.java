package com.player2.playerengine.tasks.construction.schematic;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;

/** Deterministic checks for ordered support paths and cleanup lifetimes. */
public final class SchematicScaffoldLifetimeSelfTest {
    private SchematicScaffoldLifetimeSelfTest() {}

    public static void runAll() {
        bottomUpPathRetainsLifetimes();
        reversedPathFailsClosed();
        temporarySupportRequiresExactAirPrestate();
        cleanupOwnershipIsPlacementOnly();
        runCleanupAuthorityAcceptance();
    }

    private static void bottomUpPathRetainsLifetimes() {
        BlockPos target = new BlockPos(3, 4, 3);
        BlockPos foundation = target.below(2);
        BlockPos temporary = target.below();
        List<SchematicScaffoldFeasibility.SupportPathStep> path = List.of(
                new SchematicScaffoldFeasibility.SupportPathStep(
                        foundation, Blocks.STONE.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                new SchematicScaffoldFeasibility.SupportPathStep(
                        temporary, Blocks.AIR.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY));
        SchematicScaffoldFeasibility.ActionPlan action =
                new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.STONE.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(temporary, Direction.UP),
                        List.of(target), true, null, path);
        require(action.supportPath().equals(path), "support path was not retained exactly");
        require(action.supportPath().get(0).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN
                        && action.supportPath().get(1).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "support lifetime changed during action-plan construction");
    }

    private static void reversedPathFailsClosed() {
        BlockPos target = new BlockPos(5, 4, 5);
        BlockPos foundation = target.below(2);
        BlockPos temporary = target.below();
        expectFailure(() -> new SchematicScaffoldFeasibility.ActionPlan(
                        target, Blocks.STONE.defaultBlockState(),
                        new VanillaPlacementRecipeResolver.SupportHint(temporary, Direction.UP),
                        List.of(target), true, null, List.of(
                                new SchematicScaffoldFeasibility.SupportPathStep(
                                        temporary, Blocks.AIR.defaultBlockState(), "", target,
                                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY),
                                new SchematicScaffoldFeasibility.SupportPathStep(
                                        foundation, Blocks.STONE.defaultBlockState(), "", target,
                                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN))),
                "support path admitted top-down execution order");
    }

    private static void temporarySupportRequiresExactAirPrestate() {
        BlockPos target = new BlockPos(7, 4, 7);
        expectFailure(() -> new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(), Blocks.DIRT.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY),
                "temporary support admitted a non-air prestate");
    }

    private static void cleanupOwnershipIsPlacementOnly() {
        String digest = "a".repeat(64);
        SchematicBuildCheckpoint.ScaffoldSupportIdentity temporary =
                new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        require(temporary.lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "placement-only support lost cleanup ownership");
        expectFailure(() -> new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.MUST_REMAIN),
                "must-remain support minted cleanup ownership");
        expectFailure(() -> new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        digest, "action", 0, 2,
                        SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY),
                "final dependency minted cleanup ownership");

        BlockPos target = new BlockPos(9, 4, 9);
        SchematicScaffoldFeasibility.SupportPathStep finalDependency =
                new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(2), Blocks.STONE.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY);
        SchematicScaffoldFeasibility.SupportPathStep temporaryStep =
                new SchematicScaffoldFeasibility.SupportPathStep(
                        target.below(), Blocks.AIR.defaultBlockState(), "", target,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        SchematicScaffoldFeasibility.ActionPlan plan = new SchematicScaffoldFeasibility.ActionPlan(
                target, Blocks.STONE.defaultBlockState(),
                new VanillaPlacementRecipeResolver.SupportHint(target.below(), Direction.UP),
                List.of(target), true, null, List.of(finalDependency, temporaryStep));
        require(plan.supportPath().get(0).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.FINAL_DEPENDENCY
                        && plan.supportPath().get(1).lifetime()
                        == SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY,
                "final dependency did not remain ordered before temporary support");
    }

    public static void runCleanupAuthorityAcceptance() {
        BlockPos target = new BlockPos(11, 4, 11);
        SchematicBuildCheckpoint.ScaffoldSupportIdentity identity =
                new SchematicBuildCheckpoint.ScaffoldSupportIdentity(
                        "b".repeat(64), "action", 0, 1,
                        SchematicScaffoldFeasibility.SupportLifetime.PLACEMENT_ONLY);
        String dirt = SchematicBuildTask.stateFingerprint(Blocks.DIRT.defaultBlockState());
        String air = SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState());
        SchematicBuildCheckpoint.PendingReceipt admitted =
                new SchematicBuildCheckpoint.PendingReceipt(
                        7, identity.unitId(), target, air, 0, 0,
                        false, false, null, identity, dirt);

        SchematicBuildTask.ScaffoldCleanupReconciliation recovered =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        admitted, true, identity, target, air);
        SchematicBuildCheckpoint.UnitReceipt receipt = recovered.receipt();
        require(recovered.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.RECOVERED
                        && receipt != null && receipt.sequence() == admitted.sequence()
                        && receipt.scaffoldSupport().equals(identity)
                        && receipt.target().equals(target)
                        && receipt.beforeFingerprint().equals(dirt)
                        && receipt.afterFingerprint().equals(air)
                        && receipt.worldApplied() && receipt.itemUnits() == 0 && !receipt.itemDebited(),
                "durably admitted cleanup did not recover exactly one exact dirt-to-air receipt");

        SchematicBuildTask.ScaffoldCleanupReconciliation unadmitted =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        admitted, false, identity, target, air);
        SchematicBuildTask.ScaffoldCleanupReconciliation external =
                SchematicBuildTask.reconcileScaffoldCleanup(
                        null, false, identity, target, air);
        require(unadmitted.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.FOREIGN_DRIFT
                        && unadmitted.receipt() == null
                        && external.state()
                        == SchematicBuildTask.ScaffoldCleanupReconciliationState.FOREIGN_DRIFT
                        && external.receipt() == null,
                "unauthorized external scaffold removal minted receipt or success");
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new IllegalStateException(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
