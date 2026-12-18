package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Choose the next cut at action time. The scan continues to define the finite, top-down work list. */
final class CaneHarvestRoute {
    private CaneHarvestRoute() {}

    /** A route failure can be transient between Baritone's two dispatches in the same tick. */
    static final class Approach {
        private static final int STALLED_TICKS = 60;
        private double closest = Double.POSITIVE_INFINITY;
        private int stalled;

        boolean blocked(BlockPos feet, BlockPos goal, boolean pathFailed) {
            double distance = feet.distSqr(goal);
            boolean requested = Double.isFinite(closest);
            if (distance < closest) {
                closest = distance;
                stalled = 0;
            } else {
                stalled++;
            }
            return (requested && pathFailed) || stalled >= STALLED_TICKS;
        }
    }

    static int nextIndex(List<BlockPos> targets, int start, Vec3 feet, BlockPos previous,
            Predicate<BlockPos> inReach) {
        Set<BlockPos> columns = new HashSet<>();
        int best = -1;
        boolean ready = false;
        double bestDistance = Double.POSITIVE_INFINITY;
        double bestTie = Double.POSITIVE_INFINITY;
        for (int i = start; i < targets.size(); i++) {
            BlockPos p = targets.get(i);
            // The next lower segment must wait even if it has a better view than the top.
            if (!columns.add(new BlockPos(p.getX(), 0, p.getZ()))) continue;
            double dx = p.getX() + 0.5 - feet.x;
            double dz = p.getZ() + 0.5 - feet.z;
            double distance = dx * dx + dz * dz;
            double tie = previous == null ? 0 : FarmPlotGeometry.horizontalDistanceSquared(p, previous);
            boolean closer = distance < bestDistance || distance == bestDistance && tie < bestTie;
            if (ready && !closer) continue;
            boolean visible = inReach.test(p);
            if (best < 0 || (visible && !ready) || (visible == ready && closer)) {
                best = i;
                ready = visible;
                bestDistance = distance;
                bestTie = tie;
            }
        }
        return best;
    }

    static void promoteNext(PlayerEngineController controller, List<BlockPos> targets, int start,
            BlockPos previous, BlockPos source, Direction dir) {
        if (start + 1 >= targets.size()) return;
        var aim = FarmStanceNavigation.CaneReach.live(controller);
        boolean canStay = safe(controller, source, dir, aim.current());
        int index = nextIndex(targets, start, controller.getPlayer().position(), previous,
                p -> canStay && !sameColumn(aim.current(), p) && aim.upperPoint(aim.current(), p).isPresent());
        // Move instead of swapping so other columns keep their top-to-bottom scan order.
        if (index > start) targets.add(start, targets.remove(index));
    }

    // Cutting underneath live growth would pop the top without its own authorization or receipt.
    // Check the live column at selection, during approach, and again at the actual left click.
    static boolean intactTop(BlockGetter level, BlockPos source, Direction dir, BlockPos target) {
        int height = target.getY() - (source.getY() + 1);
        if (height != 1 && height != 2) return false;
        BlockPos base = target.below(height);
        return SugarCaneFarmGeometry.baseCells(source, dir).contains(base)
                && FarmCropScanner.isSugarCaneSoil(level.getBlockState(base.below()))
                && level.getBlockState(base).is(Blocks.SUGAR_CANE)
                && level.getBlockState(target.below()).is(Blocks.SUGAR_CANE)
                && level.getBlockState(target).is(Blocks.SUGAR_CANE)
                && !level.getBlockState(target.above()).is(Blocks.SUGAR_CANE);
    }

    static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }

    static BlockPos select(PlayerEngineController controller, BlockPos source, Direction dir,
            BlockPos upper, Set<BlockPos> missed) {
        return choose(source, dir, upper, FarmStanceNavigation.CaneReach.live(controller),
                at -> !missed.contains(at) && bank(controller, at),
                at -> missed.contains(at) ? FarmStanceNavigation.CaneBedStance.UNSAFE
                        : FarmStanceNavigation.caneBedStance(controller, at));
    }

    static BlockPos choose(BlockPos source, Direction dir, BlockPos upper, FarmStanceNavigation.CaneReach aim,
            Predicate<BlockPos> safeBank, Function<BlockPos, FarmStanceNavigation.CaneBedStance> bed) {
        int height = upper.getY() - (source.getY() + 1);
        if (height != 1 && height != 2) return null;
        return FarmStanceNavigation.chooseCaneStance(source, dir, upper.below(height), aim, safeBank, bed,
                at -> aim.upperPoint(at, upper).isPresent());
    }

    /** An intact bed can be traversed. Never waive the external stance protection checks. */
    static boolean safe(PlayerEngineController controller, BlockPos source, Direction dir, BlockPos feet) {
        if (feet.getY() != source.getY() + 1) return false;
        if (SugarCaneFarmGeometry.baseCells(source, dir).contains(feet)) {
            return FarmStanceNavigation.caneBedStance(controller, feet) != FarmStanceNavigation.CaneBedStance.UNSAFE;
        }
        return !SugarCaneFarmGeometry.waterCells(source, dir).contains(feet.below()) && bank(controller, feet);
    }

    private static boolean bank(PlayerEngineController controller, BlockPos feet) {
        if (!FarmStanceNavigation.safeCaneBank(controller, feet)) return false;
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        if (store == null) return false;
        String dimension = controller.getWorld().dimension().location().toString();
        return !FarmStanceNavigation.stanceProtectionDenied(false, store.contains(dimension, feet),
                FarmStanceNavigation.isPassableCropStance(controller, feet), store.contains(dimension, feet.above()));
    }
}
