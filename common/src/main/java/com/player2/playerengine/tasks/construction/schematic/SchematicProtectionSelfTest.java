package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

/** Hard-lease/foreign-replacement checks kept independent of the persisted protection store. */
public final class SchematicProtectionSelfTest {
    private SchematicProtectionSelfTest() {}

    public static void runAll() {
        require(SchematicBuildTask.sitesOverlap(
                        List.of(new BlockPos(0, 0, 0), new BlockPos(1, 0, 0)),
                        List.of(new BlockPos(1, 0, 0), new BlockPos(2, 0, 0))),
                "intersecting sites were not fenced");
        require(!SchematicBuildTask.sitesOverlap(
                        List.of(new BlockPos(0, 0, 0)), List.of(new BlockPos(2, 0, 0))),
                "disjoint sites were falsely fenced");
        SchematicRepairPlan.DesiredUnit unit = new SchematicRepairPlan.DesiredUnit(
                "protected", new BlockPos(0, 0, 0), Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(unit, new SchematicRepairPlan.Observation(
                Blocks.DIRT.defaultBlockState(), true, false, true, false))
                == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "foreign hard protection was not fail-closed");
        SchematicRepairPlan.DesiredUnit requiredAir = new SchematicRepairPlan.DesiredUnit(
                "required-air", new BlockPos(2, 0, 0), Blocks.AIR.defaultBlockState(),
                "minecraft:air", true, false);
        boolean ownLeaseProtection = SchematicBuildTask.policyProtectionCountsAsOther(
                true, true, false);
        require(!ownLeaseProtection,
                "the operation's own protected-only lease cell was treated as foreign protection");
        require(SchematicRepairPlan.classify(requiredAir, new SchematicRepairPlan.Observation(
                Blocks.AIR.defaultBlockState(), true, false, ownLeaseProtection, true))
                == SchematicRepairPlan.Classification.EXACT,
                "an already-air own protected-only cell was not exact");
        boolean foreignLeaseProtection = SchematicBuildTask.policyProtectionCountsAsOther(
                true, false, false);
        require(foreignLeaseProtection,
                "foreign hard-lease protection was accidentally exempted");
        require(SchematicRepairPlan.classify(requiredAir, new SchematicRepairPlan.Observation(
                Blocks.AIR.defaultBlockState(), true, false, foreignLeaseProtection, false))
                == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "foreign lease protection did not remain foreign");

        BlockPos target = new BlockPos(4, 64, -2);
        BlockPos support = target.below();
        Set<BlockPos> protectedCells = new HashSet<>(Set.of(target, support));
        Set<BlockPos> declaredMutations = new HashSet<>(Set.of(target));
        PlayerPlacedBlockStore.HardLease lease = new PlayerPlacedBlockStore.HardLease(
                "schematic-test-operation", "minecraft:overworld", protectedCells, declaredMutations);
        protectedCells.clear();
        declaredMutations.clear();
        require(lease.protectedCells().contains(target) && lease.protectedCells().contains(support),
                "hard lease did not freeze its protected site");
        require(lease.declaredMutations().equals(Set.of(target)),
                "hard lease declared mutation set changed after construction");
        boolean rejectedOutsideDeclaration = false;
        try {
            new PlayerPlacedBlockStore.HardLease(
                    "schematic-invalid-operation", "minecraft:overworld",
                    Set.of(target), Set.of(support));
        } catch (IllegalArgumentException expected) {
            rejectedOutsideDeclaration = true;
        }
        require(rejectedOutsideDeclaration, "hard lease accepted an undeclared mutation");

        // A declared lease cell is permission to issue a write, not proof that an observed
        // replacement was placed by this operation.  The live classifier must therefore reject
        // a non-air unowned replacement while still allowing a genuinely missing cell to repair.
        SchematicRepairPlan.DesiredUnit declaredTarget = new SchematicRepairPlan.DesiredUnit(
                "declared", target, Blocks.STONE.defaultBlockState(), "minecraft:stone", false, false);
        require(SchematicRepairPlan.classify(declaredTarget, new SchematicRepairPlan.Observation(
                Blocks.DIRT.defaultBlockState(), true, false, false, true))
                == SchematicRepairPlan.Classification.FOREIGN_CONFLICT,
                "hard-lease permission was mistaken for ownership provenance");
        require(SchematicRepairPlan.classify(declaredTarget, new SchematicRepairPlan.Observation(
                Blocks.AIR.defaultBlockState(), true, false, false, true))
                == SchematicRepairPlan.Classification.REPAIRABLE_MISSING,
                "missing declared lease cell was not repairable");

        // The non-loading radius-two read fence is not mutation authority.  A simple block keeps
        // an exact one-cell write set while family-specific closures include only reviewed writes.
        BlockPos simple = new BlockPos(12, 70, 12);
        List<BlockPos> simpleMutations = VanillaPlacementRecipeResolver.logicalMutationFootprint(
                simple, Blocks.STONE.defaultBlockState());
        require(simpleMutations.equals(List.of(simple)),
                "simple placement claimed read-halo cells as mutations");
        List<BlockPos> simpleHalo = VanillaPlacementRecipeResolver.previewReadHalo(
                simple, Blocks.STONE.defaultBlockState(), simple);
        require(simpleHalo.contains(simple.north().north())
                        && !simpleMutations.contains(simple.north()),
                "radius-two loaded fence was not separated from simple mutation authority");

        List<BlockPos> wallMutations = VanillaPlacementRecipeResolver.logicalMutationFootprint(
                simple, Blocks.COBBLESTONE_WALL.defaultBlockState());
        require(wallMutations.contains(simple.below()) && wallMutations.contains(simple.north()),
                "wall top-update closure omitted the support or horizontal neighbour");
        PlayerPlacedBlockStore.HardLease wallLease = new PlayerPlacedBlockStore.HardLease(
                "schematic-wall-operation", "minecraft:overworld",
                new HashSet<>(wallMutations), new HashSet<>(wallMutations));
        require(wallLease.declaredMutations().contains(simple.north()),
                "protected wall-adjacent mutation was omitted from the exact family lease");
        require(VanillaPlacementRecipeResolver.isNeighbourDerivedMutationFamily(
                        Blocks.OAK_FENCE.defaultBlockState()),
                "fence neighbour-derived family was not classified");
        require(!VanillaPlacementRecipeResolver.isNeighbourDerivedMutationFamily(
                        Blocks.STONE.defaultBlockState()),
                "simple stone was treated as a neighbour-derived mutation family");
        require(VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.REDSTONE_WIRE.defaultBlockState())
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                                Blocks.RAIL.defaultBlockState())
                        && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                                Blocks.SCAFFOLDING.defaultBlockState()),
                "unbounded live propagation families were not fail-closed");
        require(!VanillaPlacementRecipeResolver.isUnboundedLivePropagation(
                        Blocks.STONE.defaultBlockState()),
                "ordinary stone was falsely rejected as unbounded propagation");
        require(VanillaPlacementRecipeResolver.wallClosureStepSafe(0, true, true)
                        && VanillaPlacementRecipeResolver.wallClosureStepSafe(
                                VanillaPlacementRecipeResolver.MAX_WALL_VERTICAL_CLOSURE, true, false)
                        && !VanillaPlacementRecipeResolver.wallClosureStepSafe(
                                VanillaPlacementRecipeResolver.MAX_WALL_VERTICAL_CLOSURE, true, true)
                        && !VanillaPlacementRecipeResolver.wallClosureStepSafe(0, false, false),
                "wall vertical closure did not fail closed at unload or its bounded cap");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
