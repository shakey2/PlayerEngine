package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.elliegps.WaypointMutationResult;
import com.player2.playerengine.agentic.elliegps.WaypointMutationStatus;
import com.player2.playerengine.agentic.elliegps.FarmWaypointData;
import com.player2.playerengine.agentic.elliegps.FarmWaypointService;
import com.player2.playerengine.agentic.elliegps.FarmObservationResult;
import com.player2.playerengine.agentic.elliegps.FarmObservationStatus;
import com.player2.playerengine.agentic.elliegps.FarmWaypointObservation;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Server-free checks for the ordered planting root's resume and terminal barriers. */
public final class PlantFarmTaskSelfTest {
    private static final String DIMENSION = "minecraft:overworld";

    private PlantFarmTaskSelfTest() {
    }

    public static void runAll() {
        committedAutomaticCandidateCannotSwitch();
        completedRequestMayFillFinalSlot();
        caneStanceWithLowerBank();
        caneFootingAndClearance();
        caneEdgeArrival();
        transientDetachPreservesDurableCursorAndReceipt();
        issuedMutationRequiresTerminalReconciliation();
        unsettledCaneIntentCannotCommitOrCancelAsComplete();
        caneCommitRequiresFreshValidScan();
        terminalOutcomeResolutionIsExactOnce();
    }

    private static final class Trench implements BlockGetter {
        final Map<BlockPos, BlockState> cells = new HashMap<>();
        final ArmorStand viewer = new ArmorStand(EntityType.ARMOR_STAND, null);
        @Override public BlockState getBlockState(BlockPos pos) {
            return cells.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public int getHeight() { return 384; }
        @Override public int getMinBuildHeight() { return -64; }

        FarmStanceNavigation.CaneBedStance stance(BlockPos feet) {
            return FarmStanceNavigation.caneBedStance(this, feet, at -> true);
        }
    }

    private static FarmStanceNavigation.CaneReach aim(Trench level, BlockPos current, double reach) {
        return new FarmStanceNavigation.CaneReach(current, Vec3.atBottomCenterOf(current).add(0, 1.62, 0),
                1.62, reach, p -> true, (from, to) -> level.clip(new ClipContext(from, to,
                        ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE,
                        level.viewer)));
    }

    /** The third base is beside a one-block drop. Both bases by the source are already planted. */
    private static void caneStanceWithLowerBank() {
        BlockPos source = new BlockPos(0, 64, 0);
        var unsafe = FarmStanceNavigation.CaneBedStance.UNSAFE;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            Trench level = new Trench();
            List<BlockPos> bases = SugarCaneFarmGeometry.baseCells(source, dir);
            for (BlockPos base : bases) level.cells.put(base.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            for (BlockPos channel : SugarCaneFarmGeometry.waterCells(source, dir)) {
                level.cells.put(channel, Blocks.WATER.defaultBlockState());
            }
            BlockPos prior = bases.get(0);
            BlockPos target = bases.get(2);
            BlockPos next = bases.get(4);
            BlockPos bank = target.relative(dir.getClockWise());
            BlockPos diagonal = bank.relative(dir);
            BlockPos offset = bank.relative(dir, 2);
            BlockPos across = target.relative(dir.getCounterClockWise(), 3);
            level.cells.put(bank.below(2), Blocks.GRASS_BLOCK.defaultBlockState());
            level.cells.put(prior, Blocks.SUGAR_CANE.defaultBlockState());
            level.cells.put(bases.get(1), Blocks.SUGAR_CANE.defaultBlockState());
            for (BlockPos p : List.of(diagonal, offset, across)) {
                level.cells.put(p.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            }

            var fromTarget = aim(level, target, 4.5);
            for (BlockPos only : List.of(diagonal, offset, across)) {
                require(only.equals(PlantFarmTask.chooseCaneStance(source, dir, target, fromTarget,
                        only::equals, at -> unsafe)), "step off target onto sole clear spot " + only);
            }
            require(offset.equals(PlantFarmTask.chooseCaneStance(source, dir, target, aim(level, offset, 4.5),
                    offset::equals, level::stance)), "stay if the current offset already has a clear click");
            require(PlantFarmTask.chooseCaneStance(source, dir, target, aim(level, target, 3.0),
                    across::equals, at -> unsafe) == null, "respect shorter controller reach");
            require(PlantFarmTask.chooseCaneStance(source, dir, target, fromTarget,
                    p -> p.equals(target) || p.equals(source.relative(dir).above()), at -> unsafe) == null,
                    "exclude target and channel");
            require(PlantFarmTask.chooseCaneStance(source, dir, source.above(), fromTarget,
                    at -> true, level::stance) == null, "reject planting on the channel");

            BlockPos screen = bases.get(3);
            level.cells.put(screen, Blocks.SUGAR_CANE.defaultBlockState());
            require(!fromTarget.canAim(across, target.below()), "a short stalk can intercept the cross-bank click");
            require(diagonal.equals(PlantFarmTask.chooseCaneStance(source, dir, target, aim(level, across, 4.5),
                    at -> at.equals(across) || at.equals(diagonal), at -> unsafe)),
                    "walk to a visible diagonal instead of clicking through the stalk");
            level.cells.remove(screen);
            require(next.equals(PlantFarmTask.chooseCaneStance(source, dir, target, fromTarget,
                    at -> false, at -> at.equals(next) ? level.stance(at) : unsafe)), "stand on an open bed");
            require(prior.equals(PlantFarmTask.chooseCaneStance(source, dir, target, fromTarget,
                    at -> false, at -> at.equals(prior) ? level.stance(at) : unsafe)), "stand in short cane");
            level.cells.put(prior.above(), Blocks.SUGAR_CANE.defaultBlockState());
            require(level.stance(prior) != unsafe && !fromTarget.canAim(prior, target.below()),
                    "tall cane is walkable but can block the eye ray");
            level.cells.put(prior.above(), Blocks.STONE.defaultBlockState());
            require(PlantFarmTask.chooseCaneStance(source, dir, target, fromTarget,
                    at -> false, at -> at.equals(prior) ? level.stance(at) : unsafe) == null, "blocked head");
            level.cells.remove(prior.above());

            for (int i = 2; i < bases.size(); i++) {
                BlockPos slot = bases.get(i);
                var preview = aim(level, slot, 4.5);
                BlockPos stance = PlantFarmTask.chooseCaneStance(source, dir, slot, preview,
                        p -> level.getBlockState(p.below()).is(Blocks.GRASS_BLOCK), level::stance);
                require(stance != null && !stance.equals(slot) && preview.canAim(stance, slot.below())
                        && !SugarCaneFarmGeometry.waterCells(source, dir).contains(stance.below()),
                        "remaining planting slots have dry stances with a clear click");
                level.cells.put(slot, Blocks.SUGAR_CANE.defaultBlockState());
            }
            require(SugarCaneFarmGeometry.containsProtectedColumn(source, dir, prior)
                    && level.getBlockState(prior).is(Blocks.SUGAR_CANE), "walking retains protected cane");
        }
    }

    private static void caneEdgeArrival() {
        Trench level = new Trench();
        BlockPos source = new BlockPos(0, 64, 0);
        Direction dir = Direction.SOUTH;
        BlockPos target = SugarCaneFarmGeometry.baseCells(source, dir).get(2);
        BlockPos far = target.offset(-4, 0, 1);
        BlockPos near = target.offset(-3, 0, 1);
        for (BlockPos cell : List.of(target, far, near)) {
            level.cells.put(cell.below(), Blocks.GRASS_BLOCK.defaultBlockState());
        }
        var center = aim(level, far, 4.5);
        var edge = new FarmStanceNavigation.CaneReach(far, center.eyes().add(-0.45, 0, 0),
                center.eyeHeight(), center.reach(), center.loaded(), center.trace());
        require(center.canAim(far, target.below()) && !edge.canAim(far, target.below()),
                "arrival at the edge can lose reach");
        require(!FarmStanceNavigation.walkableCaneSupport(Blocks.MAGMA_BLOCK.defaultBlockState())
                && !FarmStanceNavigation.walkableCaneSupport(Blocks.HONEY_BLOCK.defaultBlockState())
                && FarmStanceNavigation.walkableCaneSupport(Blocks.GRASS_BLOCK.defaultBlockState()),
                "reject sturdy banks that pathfinding forbids");
        var child = PlantFarmBlockTask.forSugarCane(target, far,
                FarmPlantingItemResolver.resolve(Items.SUGAR_CANE).descriptor(), source, dir, "edge", 1);
        require(!(boolean) invoke(child, "retryCaneApproach", new Class<?>[0]), "fixed setup stays fixed");
        child.withCaneRepositioning(missed -> PlantFarmTask.chooseCaneStance(source, dir, target, edge,
                at -> !missed.contains(at) && (at.equals(far) || at.equals(near)),
                at -> FarmStanceNavigation.CaneBedStance.UNSAFE));
        require((boolean) invoke(child, "retryCaneApproach", new Class<?>[0])
                && child.target().equals(target) && child.stance().equals(near) && !child.hasIssuedMutation(),
                "move closer before input while retaining the original target");
        require(!(boolean) invoke(child, "retryCaneApproach", new Class<?>[0]),
                "do not bounce back to earlier misses");
        set(child, "attempts", 1);
        child.withCaneRepositioning(missed -> { throw new AssertionError("must settle the receipt"); });
        require(!(boolean) invoke(child, "retryCaneApproach", new Class<?>[0]), "never move a pending receipt");
    }

    private static void caneFootingAndClearance() {
        BlockPos feet = new BlockPos(0, 65, 0);
        Trench level = new Trench();
        level.cells.put(feet.below(), Blocks.SAND.defaultBlockState());
        level.cells.put(feet, Blocks.SUGAR_CANE.defaultBlockState());
        var unsafe = FarmStanceNavigation.CaneBedStance.UNSAFE;
        require(level.stance(feet) == unsafe, "floating sand");
        level.cells.put(feet.below(2), Blocks.SAND.defaultBlockState());
        require(level.stance(feet) == unsafe, "falling floor under sand");
        level.cells.put(feet.below(2), Blocks.STONE.defaultBlockState());
        require(level.stance(feet) == FarmStanceNavigation.CaneBedStance.SHORT_CANE, "supported sand");
        for (BlockPos missing : List.of(feet.above(), feet, feet.below(), feet.below(2))) {
            require(FarmStanceNavigation.caneBedStance(level, feet, p -> !p.equals(missing)) == unsafe,
                    "reject unloaded cells");
        }
        level.cells.put(feet.below(), Blocks.DIRT.defaultBlockState());
        level.cells.put(feet.above(), Blocks.SUGAR_CANE.defaultBlockState());
        require(level.stance(feet) == FarmStanceNavigation.CaneBedStance.TALL_CANE, "dry tall cane is passable");
        level.cells.remove(feet);
        require(level.stance(feet) == unsafe, "detached upper cane");
        level.cells.remove(feet.above());
        for (var hazard : List.of(Blocks.WATER, Blocks.LAVA, Blocks.STONE, Blocks.CACTUS, Blocks.FIRE, Blocks.CHEST)) {
            level.cells.put(feet, hazard.defaultBlockState());
            require(level.stance(feet) == unsafe, "unsafe feet " + hazard);
            level.cells.put(feet, Blocks.SUGAR_CANE.defaultBlockState());
            level.cells.put(feet.above(), hazard.defaultBlockState());
            require(level.stance(feet) == unsafe, "unsafe head " + hazard);
            level.cells.remove(feet.above());
        }
        level.cells.put(feet.below(), Blocks.WATER.defaultBlockState());
        require(level.stance(feet) == unsafe, "water under cane");
        level.cells.remove(feet.below());
        require(level.stance(feet) == unsafe, "missing support");
    }

    private static void completedRequestMayFillFinalSlot() {
        require(PlantFarmTask.scanCapacityFailure(0, 0, false) == PlantFarmReason.NONE,
                "filling the final open slot is completion, not an all-farms-full failure");
        require(PlantFarmTask.scanCapacityFailure(0, 0, true) == PlantFarmReason.NONE,
                "filling an exact farm's final slot is completion, not an exact-full failure");
        require(PlantFarmTask.scanCapacityFailure(0, 1, false)
                        == PlantFarmReason.ALL_RECORDED_FARMS_FULL,
                "a genuinely outstanding automatic request still reports all farms full");
        require(PlantFarmTask.scanCapacityFailure(0, 1, true)
                        == PlantFarmReason.EXACT_FARM_FULL,
                "a genuinely outstanding exact request still reports that farm full");
        require(PlantFarmTask.scanCapacityFailure(4, 5, false)
                        == PlantFarmReason.INSUFFICIENT_OPEN_SLOTS,
                "a nonzero capacity shortfall remains distinct from a full farm");
        require(PlantFarmTask.scanCapacityFailure(5, 5, false) == PlantFarmReason.NONE,
                "capacity that fits the outstanding request remains valid");
    }

    private static void committedAutomaticCandidateCannotSwitch() {
        BlockPos firstCenter = new BlockPos(8, 64, 8);
        BlockPos secondCenter = new BlockPos(40, 64, 40);
        PlantFarmTask task = task(List.of(
                new FarmPlantingRequest("minecraft:carrot", 1)));
        set(task, "candidates", List.of(farm(firstCenter), farm(secondCenter)));
        invoke(task, "freezeCandidate", new Class<?>[]{WaypointRecord.class}, farm(firstCenter));
        set(task, "destinationCommitted", true);
        set(task, "phase", PlantFarmPhase.ACQUIRE);

        require(!PlantFarmTask.mayTryNextCandidate(false, true, false, true),
                "a committed live farm closes automatic candidate selection");
        invoke(task, "rejectCandidateOrFail",
                new Class<?>[]{PlantFarmReason.class}, PlantFarmReason.FARM_NEEDS_REPAIR);

        require((int) get(task, "candidateIndex") == 0,
                "acquisition-era rejection cannot advance to another farm");
        require(firstCenter.equals(get(task, "center")),
                "the first committed farm center remains frozen");
        require(task.isFinished()
                        && task.outcome().reason() == PlantFarmReason.FARM_NEEDS_REPAIR,
                "post-commit rejection terminates against the frozen farm");
        require(PlantFarmTask.mayTryNextCandidate(false, false, false, true),
                "pre-commit automatic evaluation may still try the next candidate");
    }

    private static void transientDetachPreservesDurableCursorAndReceipt() {
        BlockPos center = new BlockPos(-12, 70, 5);
        PlantFarmTask task = task(List.of(
                new FarmPlantingRequest("minecraft:carrot", 2),
                new FarmPlantingRequest("minecraft:wheat_seeds", 3)));
        invoke(task, "freezeCandidate", new Class<?>[]{WaypointRecord.class}, farm(center));
        set(task, "destinationCommitted", true);
        set(task, "requestIndex", 1);
        int[] plantedCounts = (int[]) get(task, "plantedCounts");
        plantedCounts[0] = 2;
        set(task, "wholeTicks", 7_345);
        set(task, "phase", PlantFarmPhase.PLANT);
        set(task, "mutationAttempted", true);

        FarmPlantingItemResolver.Result resolved =
                FarmPlantingItemResolver.resolve(Items.WHEAT_SEEDS);
        require(resolved.supported(), "wheat seed fixture resolves after registry bootstrap");
        PlantFarmBlockTask pendingReceipt = new PlantFarmBlockTask(
                center.offset(1, 1, 0), center.offset(2, 1, 0), resolved.descriptor());
        set(pendingReceipt, "attempts", 1);
        set(task, "pendingMutationReceipt", pendingReceipt);
        set(task, "pendingReceiptTicks", 19);

        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "priority interruption accepts the durable root checkpoint");
        task.afterChildrenStopped();
        invoke(task, "onStart", new Class<?>[0]);

        require(center.equals(get(task, "center")),
                "resume retains the frozen farm center");
        require((int) get(task, "requestIndex") == 1
                        && ((int[]) get(task, "plantedCounts"))[0] == 2,
                "resume retains the ordered request cursor and completed prefix");
        require((int) get(task, "wholeTicks") == 7_345,
                "resume retains the cumulative whole-operation deadline clock");
        require(get(task, "pendingMutationReceipt") == pendingReceipt
                        && pendingReceipt.hasIssuedMutation()
                        && (int) get(task, "pendingReceiptTicks") == 19,
                "resume retains the exact issued receipt object and settlement age");
        require(get(task, "phase") == PlantFarmPhase.SCAN,
                "resume reconciles live farm state before continuing the retained cursor");
        require(PlantFarmTask.resumePhase(true, false, true) == PlantFarmPhase.RESCAN,
                "a retained terminal-failure obligation resumes through rescan");
    }

    private static void issuedMutationRequiresTerminalReconciliation() {
        require(PlantFarmTask.failureTransition(
                        true, true, PlantFarmPhase.PLANT, true, true)
                        == PlantFarmTask.FailureTransition.RESCAN,
                "failure after issued input routes to RESCAN");
        require(PlantFarmTask.cancellationTransition(true, true, true, true)
                        == PlantFarmTask.FailureTransition.RESCAN,
                "cancellation after issued input uses the same RESCAN barrier");
        require(PlantFarmTask.phaseAfterObservedRescan() == PlantFarmPhase.COMMIT,
                "successful terminal RESCAN must flow to COMMIT");
        require(PlantFarmTask.failureTransition(
                        false, true, PlantFarmPhase.PLANT, true, true)
                        == PlantFarmTask.FailureTransition.TERMINAL,
                "a pre-input failure may terminate directly");
        require(PlantFarmTask.failureTransition(
                        true, true, PlantFarmPhase.COMMIT, true, true)
                        == PlantFarmTask.FailureTransition.TERMINAL,
                "commit failure terminates instead of looping reconciliation");
    }

    private static void unsettledCaneIntentCannotCommitOrCancelAsComplete() {
        BlockPos source = new BlockPos(40, 70, -8);
        WaypointRecord cane = farm(source);
        cane.data = FarmWaypointData.sugarCane(Direction.NORTH, 18, 17, List.of(),
                new com.google.gson.JsonObject());
        cane.stale = true;
        FarmWaypointService.CaneMutationIntent pending = new FarmWaypointService.CaneMutationIntent(
                "00000000-0000-0000-0000-0000000000b1",
                "00000000-0000-0000-0000-0000000000c1", 1, "PLANT_BASE",
                SugarCaneFarmGeometry.baseCells(source, Direction.NORTH).get(0),
                "1".repeat(64), "2".repeat(64), 1, true);
        PlantFarmTask commit = task(List.of(new FarmPlantingRequest("minecraft:sugar_cane", 1)));
        invoke(commit, "freezeCandidate", new Class<?>[]{WaypointRecord.class}, cane);
        set(commit, "pendingCaneIntent", pending);
        set(commit, "phase", PlantFarmPhase.COMMIT);
        invoke(commit, "tickCommit", new Class<?>[0]);
        require(commit.isFinished() && !commit.isSuccessful()
                        && commit.outcome().reason() == PlantFarmReason.INTERACTION_DENIED,
                "unsettled durable planting intent cannot promote metadata");

        PlantFarmTask cancelled = task(List.of(new FarmPlantingRequest("minecraft:sugar_cane", 1)));
        invoke(cancelled, "freezeCandidate", new Class<?>[]{WaypointRecord.class}, cane);
        set(cancelled, "pendingCaneIntent", pending);
        invoke(cancelled, "terminalizeCancellation", new Class<?>[0]);
        require(cancelled.isFinished() && !cancelled.isSuccessful()
                        && cancelled.outcome().reason() == PlantFarmReason.INTERACTION_DENIED,
                "operator cancellation retains unresolved durable planting authority");
    }

    private static void caneCommitRequiresFreshValidScan() {
        BlockPos source = new BlockPos(40, 70, -8);
        FarmCropScanner.ScanResult waterOrSupportLost = new FarmCropScanner.ScanResult(
                new FarmObservationResult(FarmObservationStatus.STALE_CENTER, null,
                        "trench or support changed"), List.of(), List.of());
        require(PlantFarmTask.caneCommitScanFailure(waterOrSupportLost)
                        == PlantFarmReason.STALE_FARM,
                "fresh scanner rejects water/support loss after an earlier RESCAN");
        var incomplete = FarmWaypointObservation.sugarCane(DIMENSION, source,
                Direction.NORTH, 17, 17, List.of(), 0);
        FarmCropScanner.ScanResult missingSupport = new FarmCropScanner.ScanResult(
                new FarmObservationResult(FarmObservationStatus.OBSERVED, incomplete, ""),
                List.of(), SugarCaneFarmGeometry.baseCells(source, Direction.NORTH)
                        .subList(0, 17));
        require(PlantFarmTask.caneCommitScanFailure(missingSupport)
                        == PlantFarmReason.FARM_NEEDS_REPAIR,
                "fresh scanner cannot promote a 17-support cane farm");
        var complete = FarmWaypointObservation.sugarCane(DIMENSION, source,
                Direction.NORTH, 18, 18, List.of(), 0);
        FarmCropScanner.ScanResult unchanged = new FarmCropScanner.ScanResult(
                new FarmObservationResult(FarmObservationStatus.OBSERVED, complete, ""),
                List.of(), SugarCaneFarmGeometry.baseCells(source, Direction.NORTH));
        require(PlantFarmTask.caneCommitScanFailure(unchanged) == PlantFarmReason.NONE,
                "unchanged full structure remains eligible for exact CAS");
    }

    private static void terminalOutcomeResolutionIsExactOnce() {
        PlantFarmTask failed = task(List.of(
                new FarmPlantingRequest("minecraft:carrot", 1)));
        invoke(failed, "finalizeFailure",
                new Class<?>[]{PlantFarmReason.class, PlantFarmPhase.class},
                PlantFarmReason.INTERACTION_DENIED, PlantFarmPhase.RESOLVE);
        PlantFarmOutcome firstFailure = failed.outcome();
        invoke(failed, "finalizeFailure",
                new Class<?>[]{PlantFarmReason.class, PlantFarmPhase.class},
                PlantFarmReason.STORE_UNAVAILABLE, PlantFarmPhase.SCAN);
        invoke(failed, "succeed", new Class<?>[0]);
        require(failed.outcome() == firstFailure
                        && failed.outcome().reason() == PlantFarmReason.INTERACTION_DENIED,
                "first failed terminal outcome wins and remains identity-stable");

        BlockPos center = new BlockPos(3, 65, -9);
        PlantFarmTask succeeded = task(List.of(
                new FarmPlantingRequest("minecraft:carrot", 1)));
        invoke(succeeded, "freezeCandidate",
                new Class<?>[]{WaypointRecord.class}, farm(center));
        ((int[]) get(succeeded, "plantedCounts"))[0] = 1;
        set(succeeded, "openSlotsAfter", 79);
        set(succeeded, "waypointResult", new WaypointMutationResult(
                WaypointMutationStatus.NO_CHANGE, null, null));
        invoke(succeeded, "succeed", new Class<?>[0]);
        PlantFarmOutcome firstSuccess = succeeded.outcome();
        invoke(succeeded, "succeed", new Class<?>[0]);
        invoke(succeeded, "finalizeFailure",
                new Class<?>[]{PlantFarmReason.class, PlantFarmPhase.class},
                PlantFarmReason.INTERNAL_CONTRACT_FAILURE, PlantFarmPhase.COMMIT);
        require(succeeded.outcome() == firstSuccess && succeeded.isSuccessful(),
                "first successful terminal outcome wins and remains identity-stable");
    }

    private static PlantFarmTask task(List<FarmPlantingRequest> requests) {
        return new PlantFarmTask(
                BlockPos.ZERO,
                DIMENSION,
                requests,
                null,
                FarmPlantingPolicy.preserve(),
                null);
    }

    private static WaypointRecord farm(BlockPos center) {
        WaypointRecord record = new WaypointRecord();
        record.id = WaypointRecord.idFor(DIMENSION, center);
        record.type = WaypointTypes.FARM;
        record.dimension = DIMENSION;
        record.pos = new int[]{center.getX(), center.getY(), center.getZ()};
        record.data = new FarmWaypointData(4, 80, 80, List.of(), null);
        return record;
    }

    private static Object get(Object target, String fieldName) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("missing lifecycle field " + fieldName, failure);
        }
    }

    private static void set(Object target, String fieldName, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("cannot set lifecycle field " + fieldName, failure);
        }
    }

    private static Object invoke(
            Object target,
            String methodName,
            Class<?>[] parameterTypes,
            Object... arguments) {
        try {
            Method method = target.getClass().getDeclaredMethod(methodName, parameterTypes);
            method.setAccessible(true);
            return method.invoke(target, arguments);
        } catch (InvocationTargetException wrapped) {
            Throwable failure = wrapped.getCause();
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw new AssertionError("lifecycle method failed: " + methodName, failure);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("missing lifecycle method " + methodName, failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("PlantFarmTask self-test failed: " + message);
        }
    }
}
