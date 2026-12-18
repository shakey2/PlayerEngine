package com.player2.playerengine.tasks.farming;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.List;

import static com.player2.playerengine.tasks.farming.FarmStanceNavigation.CaneBedStance.UNSAFE;
import static com.player2.playerengine.tasks.farming.PlantFarmTaskSelfTest.aim;

/** Server-free route checks using the same outline clips as the planting fixtures. */
final class CaneHarvestRouteSelfTest {
    private CaneHarvestRouteSelfTest() {}

    static void runAll() {
        cutOrder();
        onlyLiveTop();
        approachFailure();
        for (Direction dir : Direction.Plane.HORIZONTAL) lowerBank(dir);
        exactReach();
    }

    private static void approachFailure() {
        var approach = new CaneHarvestRoute.Approach();
        BlockPos goal = new BlockPos(182, 68, 187);
        require(!approach.blocked(goal.north(4), goal, true), "ignore failure from an earlier route");
        require(approach.blocked(goal.north(4), goal, true), "failed approach must try another angle");
        approach = new CaneHarvestRoute.Approach();
        for (int i = 0; i < 50; i++) {
            require(!approach.blocked(goal.north(3), goal, false), "allow time to walk around obstacles");
        }
        boolean stalled = false;
        for (int i = 0; i < 60; i++) {
            stalled |= approach.blocked(goal.north(2), goal, false);
        }
        require(!stalled && approach.blocked(goal.north(2), goal, false),
                "actual progress restarts only the local stall window");
    }

    private static void onlyLiveTop() {
        var level = new PlantFarmTaskSelfTest.Trench();
        Direction dir = Direction.SOUTH;
        BlockPos source = new BlockPos(183, 67, 185);
        BlockPos base = SugarCaneFarmGeometry.baseCells(source, dir).get(2);
        BlockPos middle = base.above();
        BlockPos top = middle.above();
        level.cells.put(base.below(), Blocks.GRASS_BLOCK.defaultBlockState());
        for (BlockPos part : List.of(base, middle, top)) level.cells.put(part, Blocks.SUGAR_CANE.defaultBlockState());
        require(CaneHarvestRoute.intactTop(level, source, dir, top)
                && !CaneHarvestRoute.intactTop(level, source, dir, middle)
                && !CaneHarvestRoute.intactTop(level, source, dir, base),
                "a denied top never authorizes breaking underneath it");
        level.cells.remove(top);
        require(CaneHarvestRoute.intactTop(level, source, dir, middle), "verified top removal exposes middle");
        level.cells.put(top, Blocks.SUGAR_CANE.defaultBlockState());
        require(!CaneHarvestRoute.intactTop(level, source, dir, middle), "new growth invalidates the cut");
        level.cells.remove(middle);
        require(!CaneHarvestRoute.intactTop(level, source, dir, top), "disconnected top");
        level.cells.remove(top);
        require(!CaneHarvestRoute.intactTop(level, source, dir, base), "never break a lone base");
    }

    private static void cutOrder() {
        BlockPos last = new BlockPos(0, 66, 0);
        BlockPos across = last.east(2);
        BlockPos next = last.south();
        BlockPos top = next.above();
        List<BlockPos> scan = List.of(last, across, top, next);
        Vec3 here = Vec3.atBottomCenterOf(last.below());
        require(CaneHarvestRoute.nextIndex(scan, 1, here, last, p -> true) == 2,
                "cut along the row before crossing, ignoring height and the consumed prefix");
        require(CaneHarvestRoute.nextIndex(scan, 1, here, last, across::equals) == 1,
                "cut a visible stalk before walking to the closer hidden one");
        require(CaneHarvestRoute.nextIndex(scan, 1, here, last, next::equals) == 2,
                "a visible lower segment must wait for its hidden top");
        require(CaneHarvestRoute.nextIndex(List.of(last, top, across, next), 2, here, top, p -> true) == 3,
                "after cutting the top its lower segment becomes eligible");
        Vec3 moved = Vec3.atBottomCenterOf(across.below().east());
        require(CaneHarvestRoute.nextIndex(scan, 1, moved, last, p -> false) == 1,
                "after moving, walk to the closest remaining column from the live feet");
        Vec3 middle = Vec3.atBottomCenterOf(last.east().below());
        require(CaneHarvestRoute.nextIndex(scan, 0, middle, null, p -> true) == 0
                && CaneHarvestRoute.nextIndex(scan, 0, middle, across.south(), p -> true) == 1,
                "equal distances retain scan order unless the previous cut breaks the tie");
    }

    private static void lowerBank(Direction dir) {
        var level = new PlantFarmTaskSelfTest.Trench();
        BlockPos source = new BlockPos(0, 64, 0);
        List<BlockPos> bases = SugarCaneFarmGeometry.baseCells(source, dir);
        for (BlockPos cell : SugarCaneFarmGeometry.waterCells(source, dir)) {
            level.cells.put(cell, Blocks.WATER.defaultBlockState());
        }
        for (BlockPos cell : bases) {
            level.cells.put(cell.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            level.cells.put(cell, Blocks.SUGAR_CANE.defaultBlockState());
        }
        // Two neighboring uncut stalks beside a drop. The outer bank rises again one row later.
        BlockPos first = bases.get(2);
        BlockPos second = bases.get(4);
        BlockPos upper = second.above();
        BlockPos shortCane = bases.get(6);
        Direction side = dir.getClockWise();
        BlockPos bank = second.relative(side);
        BlockPos diagonal = bank.relative(dir);
        BlockPos across = bases.get(5).relative(side.getOpposite());
        level.cells.put(first.above(), Blocks.SUGAR_CANE.defaultBlockState());
        level.cells.put(upper, Blocks.SUGAR_CANE.defaultBlockState());
        for (int row = 0; row <= 2; row++) {
            level.cells.put(bank.relative(dir.getOpposite(), row).below(2), Blocks.GRASS_BLOCK.defaultBlockState());
        }
        level.cells.put(diagonal.below(), Blocks.GRASS_BLOCK.defaultBlockState());
        level.cells.put(across.below(), Blocks.GRASS_BLOCK.defaultBlockState());

        var view = aim(level, bank.below(), 4.5);
        for (BlockPos only : List.of(diagonal, across)) {
            require(only.equals(CaneHarvestRoute.choose(source, dir, upper, view, only::equals, p -> UNSAFE)),
                    "reach upper from sole dry stance " + only + " facing " + dir);
        }
        BlockPos water = second.relative(side.getOpposite());
        require(CaneHarvestRoute.choose(source, dir, upper, view, water::equals,
                p -> p.equals(second) ? level.stance(p) : UNSAFE) == null,
                "never stand in the water or in the stalk being cut");
        level.cells.put(bases.get(5).above(), Blocks.SUGAR_CANE.defaultBlockState());
        require(CaneHarvestRoute.choose(source, dir, upper, view, across::equals, p -> UNSAFE) == null,
                "a nearer stalk intercepting the ray is not the requested upper");
        level.cells.put(shortCane.above(), Blocks.STONE.defaultBlockState());
        require(CaneHarvestRoute.choose(source, dir, upper, view, p -> false,
                p -> p.equals(shortCane) ? level.stance(p) : UNSAFE) == null,
                "obstructed headroom disqualifies even a protected bed");
        level.cells.remove(shortCane.above());

        BlockPos feet = shortCane;
        for (BlockPos base : List.of(second, first)) {
            var from = aim(level, feet, 4.5);
            require(feet.equals(CaneHarvestRoute.choose(source, dir, base.above(), from,
                    diagonal::equals, level::stance)), "finish the pair from intact short cane " + dir);
            level.cells.remove(base.above());
            require(level.getBlockState(base).is(Blocks.SUGAR_CANE)
                    && from.upperPoint(feet, base.above()).isEmpty(), "no hit on a missing upper");
            feet = base;
        }
    }

    private static void exactReach() {
        var level = new PlantFarmTaskSelfTest.Trench();
        BlockPos upper = new BlockPos(0, 66, 0);
        BlockPos feet = new BlockPos(3, 65, 0);
        level.cells.put(upper, Blocks.SUGAR_CANE.defaultBlockState());
        var view = aim(level, feet, 4.5);
        // The nearest interior sample at x = 0.8 is exactly three blocks from these live eyes.
        Vec3 eyes = new Vec3(3.8, 66.5, 0.5);
        for (double reach : new double[]{3.0, Math.nextDown(3.0)}) {
            var edge = new FarmStanceNavigation.CaneReach(feet, eyes, 1.5, reach, view.loaded(), view.trace());
            require(edge.upperPoint(feet, upper).isPresent() == (reach == 3.0),
                    "use the actual eye position at the reach boundary " + reach);
        }
        BlockPos source = new BlockPos(1, 64, 0);
        level.cells.remove(upper);
        for (BlockPos invalid : List.of(upper.below(), upper.above(2), upper.west())) {
            level.cells.put(invalid, Blocks.SUGAR_CANE.defaultBlockState());
            require(CaneHarvestRoute.choose(source, Direction.SOUTH, invalid, view, p -> true,
                    level::stance) == null, "reject base, excess height and out-of-bed targets " + invalid);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
