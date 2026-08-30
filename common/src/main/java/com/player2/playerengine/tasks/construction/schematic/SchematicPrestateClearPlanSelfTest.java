package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Focused construction and tamper-boundary checks for immutable clear authority. */
public final class SchematicPrestateClearPlanSelfTest {
    private SchematicPrestateClearPlanSelfTest() {}

    public static void runAll() {
        constructionAndOrdering();
        duplicateAndBoundedValidation();
        hashAndToolValidation();
        positionsAreImmutable();
    }

    private static void constructionAndOrdering() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        FarmBreakToolRequirement requirement = FarmBreakToolRequirement.none(stone);
        SchematicPrestateClearPlan.Entry later = new SchematicPrestateClearPlan.Entry(
                new BlockPos(2, 70, 1), stone, "", requirement,
                SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY);
        SchematicPrestateClearPlan.Entry first = new SchematicPrestateClearPlan.Entry(
                new BlockPos(-1, 70, 4), stone, "", requirement,
                SchematicPrestateClearPlan.Reason.FINAL_CONFLICT);
        SchematicPrestateClearPlan plan = new SchematicPrestateClearPlan(List.of(later, first));
        require(plan.entries().equals(List.of(first, later)), "entries must sort by x/y/z");
        require(plan.positions().equals(List.of(first.position(), later.position())),
                "positions must follow canonical entry order");
    }

    private static void duplicateAndBoundedValidation() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        FarmBreakToolRequirement requirement = FarmBreakToolRequirement.none(stone);
        int completeSiteCapacity = 3 * SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS
                + SchematicScaffoldFeasibility.MAX_ACTIONS
                * (VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT + 1)
                + SchematicScaffoldFeasibility.MAX_SCAFFOLD_BLOCKS;
        require(SchematicPrestateClearPlan.MAX_ENTRIES == completeSiteCapacity
                        && completeSiteCapacity > SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS,
                "clear capacity must cover complete valid geometry, not the old obstruction cap");
        SchematicPrestateClearPlan.Entry entry = new SchematicPrestateClearPlan.Entry(
                new BlockPos(0, 64, 0), stone, "", requirement,
                SchematicPrestateClearPlan.Reason.REQUIRED_AIR);
        expectFailure(() -> new SchematicPrestateClearPlan(List.of(entry, entry)),
                "duplicate positions must reject");
        ArrayList<SchematicPrestateClearPlan.Entry> atCapacity = new ArrayList<>();
        for (int index = 0; index < SchematicPrestateClearPlan.MAX_ENTRIES; index++) {
            atCapacity.add(new SchematicPrestateClearPlan.Entry(
                    new BlockPos(index, 64, 0), stone, "", requirement,
                    SchematicPrestateClearPlan.Reason.REQUIRED_AIR));
        }
        require(new SchematicPrestateClearPlan(atCapacity).entries().size()
                        == SchematicPrestateClearPlan.MAX_ENTRIES,
                "every obstruction in a maximum valid site must remain admissible");
        ArrayList<SchematicPrestateClearPlan.Entry> tooMany = new ArrayList<>(atCapacity);
        tooMany.add(new SchematicPrestateClearPlan.Entry(
                new BlockPos(SchematicPrestateClearPlan.MAX_ENTRIES, 64, 0),
                stone, "", requirement, SchematicPrestateClearPlan.Reason.REQUIRED_AIR));
        expectFailure(() -> new SchematicPrestateClearPlan(tooMany),
                "entry cap must reject unbounded authority");
    }

    private static void hashAndToolValidation() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        FarmBreakToolRequirement requirement = FarmBreakToolRequirement.none(stone);
        SchematicPrestateClearPlan.Entry valid = new SchematicPrestateClearPlan.Entry(
                new BlockPos(0, 64, 0), stone, "a".repeat(64), requirement,
                SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE);
        require(valid.hasBlockEntityContent(), "a SHA-256 content hash must be retained");
        expectFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(0, 64, 1), stone, "A".repeat(64), requirement,
                        SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE),
                "uppercase content hashes must reject");
        expectFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(0, 64, 1), stone, "not-a-hash", requirement,
                        SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE),
                "unbounded content hashes must reject");
        expectFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(0, 64, 1), Blocks.DIRT.defaultBlockState(), "",
                        requirement, SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE),
                "tool/state mismatch must reject");
        expectFailure(() -> new SchematicPrestateClearPlan.Entry(
                        new BlockPos(0, 64, 1), Blocks.AIR.defaultBlockState(), "",
                        FarmBreakToolRequirement.none(Blocks.AIR.defaultBlockState()),
                        SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE),
                "air cannot be a clear prestate");
    }

    private static void positionsAreImmutable() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        FarmBreakToolRequirement requirement = FarmBreakToolRequirement.none(stone);
        BlockPos mutable = new BlockPos(4, 64, 4);
        SchematicPrestateClearPlan plan = new SchematicPrestateClearPlan(List.of(
                new SchematicPrestateClearPlan.Entry(
                        mutable, stone, "", requirement,
                        SchematicPrestateClearPlan.Reason.FINAL_CONFLICT)));
        mutable = mutable.offset(10, 10, 10);
        require(plan.positions().get(0).equals(new BlockPos(4, 64, 4)),
                "entry positions must be immutable snapshots");
        expectFailure(() -> plan.positions().add(new BlockPos(9, 9, 9)),
                "positions must be immutable");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }
}
