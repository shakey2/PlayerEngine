package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.utils.RayTraceUtils;
import com.player2.playerengine.util.helpers.LookHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/** Keeps frozen farm-action arrival checks aligned with Baritone's logical feet coordinates. */
final class FarmStanceNavigation {
    private static final double MAX_STEP_SAFE_CROP_COLLISION_Y = 0.5D;

    private FarmStanceNavigation() {
    }

    static boolean isAtFrozenStance(
            PlayerEngineController controller, BlockPos frozenStance) {
        return controller != null
                && isAtFrozenStance(
                        controller.getBaritone().getEntityContext().feetPos(), frozenStance);
    }

    static boolean isAtFrozenStance(
            BlockPos logicalFeetPosition, BlockPos frozenStance) {
        return frozenStance != null && frozenStance.equals(logicalFeetPosition);
    }

    /**
     * A player-protection marker on the feet cell normally denies a frozen stance. The sole farm
     * traversal exception is an intact, registry-recognized crop whose live state is either
     * collision-empty or explicitly declares a low step-safe crop collision. Fluid, block entities,
     * unbreakable states, and arbitrary colliding mod crops remain denied. Standing through it does
     * not authorize mutating the crop; action targets and stance headroom keep their ordinary
     * protection gates, and setup/repair mutations also keep the stance-support gate.
     */
    static boolean isPassableCropStance(
            PlayerEngineController controller, BlockPos stance) {
        if (controller == null || stance == null
                || !controller.getChunkTracker().isChunkLoaded(stance)) {
            return false;
        }
        Level level = controller.getWorld();
        BlockState state = level.getBlockState(stance);
        HarvestBehavior behavior = HarvestBehaviorRegistry.DEFAULT.resolve(state).orElse(null);
        if (behavior == null) {
            return false;
        }
        VoxelShape collision = state.getCollisionShape(level, stance);
        return cropStanceGeometryAllowed(
                true,
                behavior.allowsLowCollisionStance(state),
                collision.isEmpty(),
                collision.isEmpty() ? 0.0D : collision.max(Direction.Axis.Y),
                state.getFluidState().isEmpty(),
                state.hasBlockEntity(),
                state.getDestroySpeed(level, stance));
    }

    /** Short-lived reach preview. The actual interaction still verifies the face from the live pose. */
    record CaneReach(BlockPos current, Vec3 eyes, double eyeHeight, double reach,
                     Predicate<BlockPos> loaded, BiFunction<Vec3, Vec3, HitResult> trace) {
        static CaneReach live(PlayerEngineController controller) {
            var context = controller.getBaritone().getEntityContext();
            var entity = context.entity();
            return new CaneReach(context.feetPos().immutable(), entity.getEyePosition(1.0F), entity.getEyeHeight(),
                    context.playerController().getBlockReachDistance(), controller.getChunkTracker()::isChunkLoaded,
                    (from, to) -> controller.getWorld().clip(new ClipContext(from, to,
                            ClipContext.Block.OUTLINE, RayTraceUtils.fluidHandling, entity)));
        }

        // The normal controller reports 4.5 blocks. Bound even a modded reach to a local 11 x 11 search.
        int radius() {
            return Double.isFinite(reach) && reach > 0 ? Math.min(5, (int) Math.ceil(reach)) : 0;
        }

        private Vec3 eyesAt(BlockPos at) {
            return current.equals(at) ? eyes : Vec3.atBottomCenterOf(at).add(0.0, eyeHeight, 0.0);
        }

        private boolean loadedRay(BlockPos at, BlockPos target) {
            // A short diagonal can cross either corner chunk. Never load a new chunk to test an angle.
            return loaded.test(at) && loaded.test(target)
                    && loaded.test(new BlockPos(at.getX(), at.getY(), target.getZ()))
                    && loaded.test(new BlockPos(target.getX(), at.getY(), at.getZ()));
        }

        // Interior samples of the cane outline. Never accept a hit on the retained base or another stalk.
        private static final double[] SAMPLES = {0.5, 0.2, 0.8};

        Optional<Vec3> upperPoint(BlockPos at, BlockPos upper) {
            if (radius() == 0 || !loadedRay(at, upper)) return Optional.empty();
            Vec3 from = eyesAt(at);
            for (double y : SAMPLES) {
                for (double x : SAMPLES) {
                    for (double z : SAMPLES) {
                        Vec3 p = new Vec3(upper.getX() + x, upper.getY() + y, upper.getZ() + z);
                        if (from.distanceToSqr(p) <= reach * reach
                                && trace.apply(from, p) instanceof BlockHitResult hit
                                && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(upper)) {
                            return Optional.of(p);
                        }
                    }
                }
            }
            return Optional.empty();
        }

        boolean canAim(BlockPos at, BlockPos support) {
            if (!loadedRay(at, support)) return false;
            Vec3 from = eyesAt(at);
            for (Vec3 point : LookHelper.faceTargetPoints(support, Direction.UP)) {
                if (from.distanceToSqr(point) <= reach * reach
                        && LookHelper.isBlockFaceHit(trace.apply(from, point), support, Direction.UP)) return true;
            }
            return false;
        }
    }

    /** Keep a clear current stance first. Otherwise minimize movement across the entire level reach area. */
    static BlockPos chooseCaneStance(BlockPos source, Direction direction, BlockPos target,
            CaneReach aim,
            Predicate<BlockPos> safeOutside,
            Function<BlockPos, CaneBedStance> bed,
            Predicate<BlockPos> visible) {
        List<BlockPos> bases = SugarCaneFarmGeometry.baseCells(source, direction);
        int radius = aim.radius();
        if (!bases.contains(target) || radius == 0) return null;
        List<BlockPos> channel = SugarCaneFarmGeometry.waterCells(source, direction);
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos at = target.offset(dx, 0, dz);
                if (!channel.contains(at.below())) candidates.add(at);
            }
        }
        candidates.sort(Comparator.comparingDouble((BlockPos at) -> at.distSqr(aim.current()))
                .thenComparingDouble(at -> at.distSqr(target)));
        for (BlockPos at : candidates) {
            if (bases.contains(at)) {
                if (bed.apply(at) == CaneBedStance.UNSAFE) continue;
            } else if (!safeOutside.test(at)) {
                continue;
            }
            if (visible.test(at)) return at.immutable();
        }
        return null;
    }

    static boolean safeCaneBank(PlayerEngineController controller, BlockPos feet) {
        return hasPlannerSafeLiveGeometry(controller, feet)
                && walkableCaneSupport(controller.getWorld().getBlockState(feet.below()));
    }

    // The farm planner can build on sturdy blocks that the pathfinder refuses to walk on.
    static boolean walkableCaneSupport(BlockState support) {
        return !support.is(Blocks.MAGMA_BLOCK) && !support.is(Blocks.HONEY_BLOCK);
    }

    // Movement only. An outline can intercept the planting ray even when the collision shape is empty.
    enum CaneBedStance { OPEN, SHORT_CANE, TALL_CANE, UNSAFE }

    static CaneBedStance caneBedStance(PlayerEngineController controller, BlockPos feet) {
        if (controller == null) return CaneBedStance.UNSAFE;
        return caneBedStance(controller.getWorld(), feet, controller.getChunkTracker()::isChunkLoaded);
    }

    /** Only for the selected trench's planting cells. Never a permit to change the stance. */
    static CaneBedStance caneBedStance(BlockGetter level, BlockPos feet,
            Predicate<BlockPos> loaded) {
        BlockPos soilPos = feet.below();
        BlockPos head = feet.above();
        if (!loaded.test(soilPos) || !loaded.test(feet) || !loaded.test(head)) return CaneBedStance.UNSAFE;
        BlockState soil = level.getBlockState(soilPos);
        if (!FarmCropScanner.isSugarCaneSoil(soil) || !soil.isFaceSturdy(level, soilPos, Direction.UP)
                || !soil.getFluidState().isEmpty() || soil.hasBlockEntity()
                || soil.getDestroySpeed(level, soilPos) < 0) return CaneBedStance.UNSAFE;
        // Trench soil may be sand. Check the stable floor beneath it, never relax the general falling-block gate.
        if (soil.is(Blocks.SAND)) {
            BlockPos floorPos = soilPos.below();
            if (!loaded.test(floorPos)) return CaneBedStance.UNSAFE;
            BlockState floor = level.getBlockState(floorPos);
            if (!floor.isFaceSturdy(level, floorPos, Direction.UP)
                    || !supportGeometryAllowed(floor, true, floor.getCollisionShape(level, floorPos).isEmpty(),
                            floor.getFluidState().isEmpty(), floor.getDestroySpeed(level, floorPos), true)) {
                return CaneBedStance.UNSAFE;
            }
        }
        BlockState base = level.getBlockState(feet);
        BlockState upper = level.getBlockState(head);
        if (!openCaneCell(level, feet, base) || !openCaneCell(level, head, upper)) return CaneBedStance.UNSAFE;
        if (base.isAir()) return upper.isAir() ? CaneBedStance.OPEN : CaneBedStance.UNSAFE;
        return upper.isAir() ? CaneBedStance.SHORT_CANE : CaneBedStance.TALL_CANE;
    }

    private static boolean openCaneCell(BlockGetter level, BlockPos position, BlockState state) {
        return (state.isAir() || state.is(Blocks.SUGAR_CANE))
                && state.getCollisionShape(level, position).isEmpty()
                && state.getFluidState().isEmpty() && !state.hasBlockEntity()
                && state.getDestroySpeed(level, position) >= 0;
    }

    /** Relaxed stable support gate for non-mutating mature-harvest perimeter navigation. */
    static boolean hasSafeLiveGeometry(
            PlayerEngineController controller, BlockPos stance) {
        return hasSafeLiveGeometry(controller, stance, false);
    }

    /** Planner-matching support gate for setup, repair, tilling, and water placement. */
    static boolean hasPlannerSafeLiveGeometry(
            PlayerEngineController controller, BlockPos stance) {
        return hasSafeLiveGeometry(controller, stance, true);
    }

    private static boolean hasSafeLiveGeometry(
            PlayerEngineController controller,
            BlockPos stance,
            boolean requirePlannerSafeSupport) {
        if (controller == null || stance == null
                || !controller.getChunkTracker().isChunkLoaded(stance.below())
                || !controller.getChunkTracker().isChunkLoaded(stance)
                || !controller.getChunkTracker().isChunkLoaded(stance.above())) {
            return false;
        }
        Level level = controller.getWorld();
        BlockPos supportPos = stance.below();
        BlockState support = level.getBlockState(supportPos);
        boolean stableTop = support.isFaceSturdy(level, supportPos, Direction.UP);
        return supportGeometryAllowed(
                support,
                stableTop,
                support.getCollisionShape(level, supportPos).isEmpty(),
                support.getFluidState().isEmpty(),
                support.getDestroySpeed(level, supportPos),
                requirePlannerSafeSupport)
                && isOpenStanceCell(controller, stance, true)
                && isOpenStanceCell(controller, stance.above(), false);
    }

    /** Package-visible combined support seam for setup-clear and harvest-perimeter regressions. */
    static boolean supportGeometryAllowed(
            BlockState support,
            boolean sturdyTop,
            boolean collisionEmpty,
            boolean fluidEmpty,
            float destroySpeed,
            boolean requirePlannerSafeSupport) {
        if (support == null
                || support.hasBlockEntity()
                || support.getBlock() instanceof Fallable
                || collisionEmpty
                || !fluidEmpty
                || destroySpeed < 0.0F) {
            return false;
        }
        if (!requirePlannerSafeSupport) {
            return true;
        }
        boolean normalizableFarmSupport = support.is(Blocks.GRASS_BLOCK)
                || support.is(Blocks.DIRT)
                || support.is(Blocks.STONE)
                || support.is(Blocks.FARMLAND);
        return !(support.getBlock() instanceof LiquidBlockContainer)
                && (sturdyTop || normalizableFarmSupport);
    }

    private static boolean isOpenStanceCell(
            PlayerEngineController controller,
            BlockPos position,
            boolean allowLowCropCollision) {
        Level level = controller.getWorld();
        BlockState state = level.getBlockState(position);
        if (state.isAir()) {
            return true;
        }
        HarvestBehavior behavior = HarvestBehaviorRegistry.DEFAULT.resolve(state).orElse(null);
        VoxelShape collision = state.getCollisionShape(level, position);
        if (behavior != null && allowLowCropCollision) {
            return cropStanceGeometryAllowed(
                    true,
                    behavior.allowsLowCollisionStance(state),
                    collision.isEmpty(),
                    collision.isEmpty() ? 0.0D : collision.max(Direction.Axis.Y),
                    state.getFluidState().isEmpty(),
                    state.hasBlockEntity(),
                    state.getDestroySpeed(level, position));
        }
        return (behavior != null
                || FarmSiteWorldView.isClearableGroundCover(state, state.getFluidState()))
                && collision.isEmpty()
                && state.getFluidState().isEmpty()
                && !state.hasBlockEntity()
                && state.getDestroySpeed(level, position) >= 0.0F;
    }

    /** Pure geometry gate proving the low-collision exception cannot admit arbitrary hazards. */
    static boolean cropStanceGeometryAllowed(
            boolean recognizedCrop,
            boolean behaviorAllowsLowCollision,
            boolean collisionEmpty,
            double collisionMaxY,
            boolean fluidEmpty,
            boolean blockEntity,
            float destroySpeed) {
        if (!recognizedCrop || !fluidEmpty || blockEntity || destroySpeed < 0.0F) {
            return false;
        }
        if (collisionEmpty) {
            return true;
        }
        return behaviorAllowsLowCollision
                && Double.isFinite(collisionMaxY)
                && collisionMaxY >= 0.0D
                && collisionMaxY <= MAX_STEP_SAFE_CROP_COLLISION_Y;
    }

    /** Pure protection seam shared by the planner/root and every farm mutation child. */
    static boolean stanceProtectionDenied(
            boolean supportProtected,
            boolean feetProtected,
            boolean feetIsPassableCrop,
            boolean headProtected) {
        return supportProtected || (feetProtected && !feetIsPassableCrop) || headProtected;
    }
}
