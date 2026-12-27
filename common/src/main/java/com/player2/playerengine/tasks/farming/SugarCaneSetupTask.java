package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.elliegps.*;
import com.player2.playerengine.agentic.resume.*;
import com.player2.playerengine.agentic.resume.minecraft.*;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.base.*;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Durable, bounded setup of one source and eighteen possible sugar-cane bases. */
public final class SugarCaneSetupTask extends Task implements TrackedTaskOutcomeProvider,
        TransientlyResumableTask, EllieGPSLeaseConsumer,
        LiveTaskCheckpointSource<SugarCaneSetupRecoveryAdapter.Checkpoint>,
        RecoverableTaskInterruptSource {
    public record Outcome(boolean terminal, boolean success, FarmTaskReason reason,
            BlockPos source, Direction direction, int plantedThisRun, int livingBases,
            int openSlots, WaypointMutationResult waypointResult) {
        /** Negative counts explicitly mean the terminal footprint could not be observed safely. */
        public boolean countsAvailable() { return livingBases >= 0 && openSlots >= 0; }
    }
    private final BlockPos anchor;
    private final BlockPos exactSource;
    private final String dimension;
    private final AgenticRunState runState;
    private final UUID operationId;
    private final UUID attemptId;
    private final RecoveryFaultInjector faults;
    private EllieGPSAccess access;
    private MaterialReservationService reservations;
    private FarmSiteWorldView view;
    private SugarCaneSitePlanner planner;
    private WaypointRecord initialRecord;
    private BlockPos supplyReturnStance;
    private int supplyReturnTicks;
    private Task returnChild;
    private SugarCaneSitePlanner.Plan plan;
    private BlockPos source;
    private Direction direction;
    private String waypointId;
    private SugarCaneSetupRecoveryAdapter.Phase phase = SugarCaneSetupRecoveryAdapter.Phase.PRECHECK;
    private SugarCaneSetupRecoveryAdapter.Phase restoredPhase;
    private SugarCaneSetupRecoveryAdapter.PendingMutation pending;
    private List<BlockPos> clearQueue = List.of();
    private int clearIndex, mutationUnits, sequenceHighWater, repairPasses, waterTicks;
    private int starterBudget = -1, plantedThisRun, livingBases = -1, openSlots = -1, settleTicks;
    private boolean sourceIssued, resumePending, terminal, successful;
    /**
     * Light facts of this root. {@code lightPlaced} means the light block was observed, never just
     * that an input was sent; {@code lightInputs} counts sent inputs across resumes against the one
     * attempt bound. The cell, item and pre-input count freeze with the first light child.
     */
    private boolean lightPlaced, lightDone;
    private int lightWaitTicks, lightInputs, lightCountBefore = -1;
    private BlockPos lightTarget;
    private net.minecraft.world.item.Item lightItemUsed;
    private Task lightChild;
    private static final int LIGHT_SETTLE_TICKS = 40;
    private FarmTaskReason reason = FarmTaskReason.NONE;
    private Task mutationChild, bucketChild, resourceChild;
    private WaypointMutationResult waypointResult;
    private long hardDeadline, activeTicks = FarmPlotPolicy.WHOLE_SETUP_TICKS;
    private RecoverableTaskInterruptSource.Signal recoverySignal;
    private RootIO io = new LiveIO();
    private String targetAttempts = SugarCaneSetupRecoveryAdapter.EMPTY_ATTEMPTS;

    /** External effects only: every adapter drives the same root phase methods below. */
    interface RootIO {
        boolean initialize();
        long now();
        long gameTime();
        String dimension();
        FarmSiteWorldView view(WaypointRecord owned);
        BlockState state(BlockPos at);
        boolean loaded(BlockPos at);
        WaypointRecord record(BlockPos at);
        WaypointRecord selectExisting(BlockPos anchor);
        WaypointMutationResult register(FarmWaypointObservation observation, boolean prepared);
        FarmObservationResult scan(WaypointRecord record);
        WaypointMutationResult beginLedger(WaypointRecord record);
        WaypointMutationResult continueLedger(WaypointRecord record);
        WaypointMutationResult advanceLedger(WaypointRecord record, BlockPos target, int repairs);
        boolean projectionReady();
        UUID botId();
        int count(net.minecraft.world.item.Item item);
        int freeCane();
        BlockPos stance(BlockPos target);
        /** Carried, unreserved light-source item for a cold site, or {@code null}. */
        net.minecraft.world.item.Item lightItem();
        /** Feet position to stand on while placing the light; never the light cell itself. */
        BlockPos lightStance(BlockPos target);
        /** Child must implement {@link SugarCaneLightSupply.Receipt}; budget is what remains. */
        Task placeLight(net.minecraft.world.item.Item item, BlockPos target, BlockPos stance,
                int attemptBudget);
        Task child(SugarCaneSetupRecoveryAdapter.MutationKind kind, BlockPos target,
                BlockPos stance, String before, int sequence, java.util.function.BooleanSupplier attemptGate);
        Task acquireBucket();
        Task acquireWater(BlockPos stance);
        MutationCycle.IO mutationIO();
        String footprint();
        void revoke(String operation);
        void quiesce();
    }

    SugarCaneSetupTask(BlockPos anchor, String dimension, BlockPos exactSource,
            UUID operationId, UUID attemptId, RecoveryFaultInjector faults,
            SugarCaneSetupRecoveryAdapter.RestartSpec restart, RootIO io) {
        this(anchor, dimension, exactSource, null, operationId, attemptId, faults, restart);
        this.io = Objects.requireNonNull(io);
        if (restart == null) hardDeadline = io.now() + FarmPlotPolicy.WHOLE_SETUP_TICKS * 50L;
    }

    public SugarCaneSetupTask(BlockPos anchor, String dimension,
            BlockPos exactSource, AgenticRunState runState) {
        this(anchor, dimension, exactSource, runState, UUID.randomUUID(),
                RecoveryIds.newAttemptId(), RecoveryFaultInjector.NONE, null);
    }

    /** Full recovery/fault seam retaining the task-local permit identity. */
    public SugarCaneSetupTask(BlockPos anchor, String dimension, BlockPos exactSource,
            AgenticRunState runState, UUID operationId, UUID attemptId,
            RecoveryFaultInjector faults, SugarCaneSetupRecoveryAdapter.RestartSpec restart) {
        this.anchor = Objects.requireNonNull(anchor).immutable();
        this.dimension = Objects.requireNonNull(dimension);
        if (dimension.isBlank()) throw new IllegalArgumentException("dimension");
        this.exactSource = exactSource == null ? null : exactSource.immutable();
        this.runState = runState;
        this.operationId = Objects.requireNonNull(operationId);
        this.attemptId = Objects.requireNonNull(attemptId);
        this.faults = Objects.requireNonNull(faults);
        hardDeadline = System.currentTimeMillis() + FarmPlotPolicy.WHOLE_SETUP_TICKS * 50L;
        if (restart != null) {
            var cp = restart.checkpoint();
            if (!operationId.equals(cp.operationId()) || !dimension.equals(cp.source().dimensionId())
                    || (exactSource != null && !exactSource.equals(pos(cp.source()))))
                throw new IllegalArgumentException("cane restart identity");
            source = pos(cp.source()); direction = cp.direction();
            restoredPhase = cp.phase();
            waypointId = cp.preparedWaypointId();
            mutationUnits = cp.mutationUnits(); sequenceHighWater = cp.sequenceHighWater();
            repairPasses = cp.repairPasses(); waterTicks = cp.waterSettleTicks();
            targetAttempts = cp.targetAttempts();
            starterBudget = cp.initialFreeStarters(); plantedThisRun = cp.plantedThisRun();
            sourceIssued = cp.sourcePlacementIssued(); pending = cp.pending();
            hardDeadline = cp.hardDeadlineEpochMs(); activeTicks = cp.remainingActiveTicks();
            resumePending = true;
        }
    }

    public UUID permitOperationId() { return operationId; }
    public int mutationSequenceHighWater() { return sequenceHighWater; }
    public void bindMaterialReservations(MaterialReservationService value) {
        if (reservations != null && reservations != value) throw new IllegalStateException("reservation lease");
        reservations = Objects.requireNonNull(value);
    }
    @Override public void bindEllieGpsAccess(EllieGPSAccess value) {
        if (access != null && access != value) throw new IllegalStateException("EllieGPS lease");
        access = Objects.requireNonNull(value);
    }

    @Override protected void onStart() {
        if (terminal) return;
        if (!io.initialize()) {
            fail(FarmTaskReason.STORE_UNAVAILABLE); return;
        }
        view = io.view(null);
        planner = null; plan = null; mutationChild = null; bucketChild = null; resourceChild = null;
        returnChild = null;
        // Light target/item/inputs are kept across a same-root resume; whether the light stands and
        // whether the source is lit are observed again before anything trusts them.
        lightChild = null; lightWaitTicks = 0; lightDone = false;
        clearQueue = List.of(); clearIndex = 0;
        phase = SugarCaneSetupRecoveryAdapter.Phase.PRECHECK;
        if (resumePending) { revoke(); resumePending = false; recoverySignal = null; }
    }

    @Override protected Task onTick() {
        if (terminal || recoverySignal != null) return null;
        if (io.now() >= hardDeadline || activeTicks <= 0) {
            fail(FarmTaskReason.SETUP_TIMEOUT); return null;
        }
        activeTicks--;
        if (!dimension.equals(io.dimension())) {
            fail(FarmTaskReason.DIMENSION_CHANGED); return null;
        }
        try {
            return switch (phase) {
                case PRECHECK -> precheck();
                case PREPARED -> prepared();
                case CLEAR -> clear();
                case SOURCE -> source();
                case WATER_SETTLE -> water();
                case PLANT -> plant();
                case VERIFY -> verify();
                case COMMIT -> commit();
                case DONE, FAILED -> null;
            };
        } catch (InjectedStop stop) {
            return null;
        } catch (RuntimeException failure) {
            fail(FarmTaskReason.INTERNAL_CONTRACT_FAILURE);
            return null;
        }
    }

    private Task precheck() {
        if (planner == null) {
            WaypointRecord existing = recorded();
            if (terminal) return null;
            if (existing != null) {
                // Only an initial site selection may adopt a previous command's ledger.
                // An interrupted or reconstructed root must never take the site back.
                if (source == null) initialRecord = existing.copy();
                else if (!ownsLedger(existing)) {
                    fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return null;
                }
                source = existing.canonicalBlockPos();
                direction = existing.farmData().direction().orElseThrow();
                waypointId = existing.id;
                if (supplyReturnStance != null) {
                    // Mining and collecting water can take us beyond the loaded chunks. Navigate
                    // toward the previously validated perimeter before making any new survey.
                    if (!trenchLoaded()) {
                        if (++supplyReturnTicks > FarmPlotPolicy.RESOURCE_RETURN_TICKS
                                || returnChild != null && returnChild.stopped()) {
                            fail(FarmTaskReason.RESOURCE_RETURN_FAILED); return null;
                        }
                        if (returnChild == null) returnChild = new GetToBlockTask(supplyReturnStance);
                        return returnChild;
                    }
                    supplyReturnStance = null;
                    supplyReturnTicks = 0;
                    if (returnChild != null) {
                        returnChild = null;
                        return null; // detach movement before surveying
                    }
                }
                view = io.view(existing);
            }
            boolean light = lightTarget != null || io.lightItem() != null;
            // Same-root resume: a light this root placed at its frozen cell is reconciled from the
            // world, so a still-settling light is kept instead of asking for a second, empty cell.
            BlockPos retained = lightTarget != null
                    && SugarCaneLightSupply.isPlacedLight(io.state(lightTarget), lightItemUsed)
                    ? lightTarget : null;
            planner = source != null ? SugarCaneSitePlanner.resume(view, source, direction, light, retained)
                    : exactSource != null ? SugarCaneSitePlanner.explicit(view, exactSource, light)
                    : SugarCaneSitePlanner.auto(view, anchor, light);
        }
        var result = planner.onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        if (result.status() == SugarCaneSitePlanner.Status.RUNNING) return null;
        if (result.status() != SugarCaneSitePlanner.Status.SELECTED || result.selectedPlan() == null) {
            fail(FarmTaskReason.forCaneSiteToken(result.reasonToken())); return null;
        }
        plan = result.selectedPlan();
        if (source != null && (!source.equals(plan.source()) || direction != plan.direction())) {
            fail(FarmTaskReason.STALE_CENTER); return null;
        }
        source = plan.source(); direction = plan.direction();
        if (!SugarCaneSitePlanner.revalidate(view, plan).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        WaypointRecord prior = io.record(source);
        if (!selectionStillCurrent(prior)) {
            fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return null;
        }
        if (completeAlreadyCommitted()) return null;
        if (prior != null && prior.stale) {
            var ledger = FarmWaypointService.readCaneAttemptLedger(prior);
            if (ledger.status() == FarmWaypointService.CaneLedgerStatus.MALFORMED) {
                fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return null;
            }
            if (ledger.status() == FarmWaypointService.CaneLedgerStatus.VALID
                    && !operationId.toString().equals(ledger.ledger().operationId())) {
                if (initialRecord == null || !io.projectionReady()
                        || !accepted(io.continueLedger(initialRecord))) {
                    fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return null;
                }
                // The legacy waypoint has click counts, not a checkpoint's mutation count.
                // Charge every prior click conservatively, including retries.
                mutationUnits = ledger.ledger().attempts().chars().map(c -> c - '0').sum();
                sequenceHighWater = mutationUnits;
            }
        } else if (prior != null) {
            var ledger = FarmWaypointService.readCaneAttemptLedger(prior);
            if (ledger.status() != FarmWaypointService.CaneLedgerStatus.VALID
                    || !operationId.toString().equals(ledger.ledger().operationId())) {
                if (initialRecord == null || !accepted(io.beginLedger(prior))) {
                    fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return null;
                }
            }
        }
        initialRecord = null;
        waypointResult = io.register(observation(), true);
        if (!accepted(waypointResult) || waypointResult.current() == null
                || !waypointResult.current().stale) {
            fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return null;
        }
        String id = waypointResult.current().id;
        if (waypointId != null && !waypointId.equals(id)) {
            fail(FarmTaskReason.STALE_CENTER); return null;
        }
        waypointId = id;
        phase = SugarCaneSetupRecoveryAdapter.Phase.PREPARED;
        return prepared();
    }
    private boolean selectionStillCurrent(WaypointRecord prior) {
        if (initialRecord != null) return initialRecord.semanticallyEquals(prior);
        if (waypointId == null) return prior == null;
        return ownsLedger(prior);
    }

    private boolean ownsLedger(WaypointRecord record) {
        var read = FarmWaypointService.readCaneAttemptLedger(record);
        return read.status() == FarmWaypointService.CaneLedgerStatus.VALID
                && operationId.toString().equals(read.ledger().operationId())
                && io.botId().toString().equals(read.ledger().botId());
    }

    private boolean trenchLoaded() {
        // The four corners cover every chunk touched by this axis-aligned 10 by 3 footprint.
        Direction side = direction.getClockWise();
        BlockPos first = source.relative(direction.getOpposite());
        BlockPos last = source.relative(direction, SugarCaneFarmGeometry.TRENCH_LENGTH);
        return io.loaded(first.relative(side)) && io.loaded(first.relative(side.getOpposite()))
                && io.loaded(last.relative(side)) && io.loaded(last.relative(side.getOpposite()));
    }

    private Task prepared() {
        if (!io.projectionReady()) {
            fail(FarmTaskReason.STORE_UNAVAILABLE); return null;
        }
        if (!mergeLedger()) return null;
        if (!inspectDurableIntent()) return null;
        if (pending != null && !reconcilePending()) return null;
        clearQueue = clearTargets(); clearIndex = 0;
        if (clearQueue.size() + mutationUnits + 19 > SugarCaneSetupRecoveryAdapter.MAX_MUTATIONS) {
            fail(FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED); return null;
        }
        phase = SugarCaneSetupRecoveryAdapter.Phase.CLEAR;
        return null;
    }

    private boolean completeAlreadyCommitted() {
        if (restoredPhase != SugarCaneSetupRecoveryAdapter.Phase.COMMIT
                && restoredPhase != SugarCaneSetupRecoveryAdapter.Phase.DONE) return false;
        // A committed site whose source would now freeze takes the normal path through its light step.
        if (lightRequired() && !SugarCaneSitePlanner.sourceLightSufficient(view, source)) return false;
        WaypointRecord record = io.record(source);
        if (record == null || record.stale || !waypointId.equals(record.id)) return false;
        if (!SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return true;
        }
        var scan = io.scan(record);
        if (scan.status() != FarmObservationStatus.OBSERVED
                || scan.observation().supportCount() != 18
                || scan.observation().openSlots()
                        + scan.observation().crops().stream().mapToInt(FarmCropCount::count).sum() != 18) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return true;
        }
        livingBases = scan.observation().crops().stream().mapToInt(FarmCropCount::count).sum();
        openSlots = scan.observation().openSlots();
        waypointResult = new WaypointMutationResult(
                WaypointMutationStatus.NO_CHANGE, record, record);
        terminal = true; successful = true;
        phase = SugarCaneSetupRecoveryAdapter.Phase.DONE;
        revoke(); return true;
    }
    private WaypointRecord recorded() {
        if (source != null || exactSource != null) {
            BlockPos at = source == null ? exactSource : source;
            WaypointRecord record = io.record(at);
            if (record != null && (record.farmData() == null
                    || !record.farmData().isSugarCaneTrench())) {
                fail(FarmTaskReason.TYPE_CONFLICT); return null;
            }
            if (source != null && (record == null || !Objects.equals(record.id, waypointId)
                    || record.farmData().direction().orElse(null) != direction)) {
                fail(FarmTaskReason.STALE_CENTER); return null;
            }
            return record;
        }
        return io.selectExisting(anchor);
    }

    /** Same stale-first, nearest-source choice used by automatic setup preflight. */
    public static WaypointRecord selectExistingAutoCane(
            EllieGPSAccess access, String dimension, BlockPos anchor) {
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(anchor, "anchor");
        if (!access.isUsable() || access.recordCount() > FarmPlotPolicy.MAX_CANDIDATE_CENTERS)
            throw new IllegalArgumentException("cane auto registry unavailable or over cap");
        return access.all().stream()
                .filter(r -> dimension.equals(r.dimension)
                        && r.farmData() != null && r.farmData().isSugarCaneTrench()
                        && r.canonicalBlockPos() != null)
                .filter(r -> FarmPlotGeometry.horizontalDistanceSquared(anchor, r.canonicalBlockPos())
                        <= (long) FarmPlotPolicy.AUTO_SEARCH_RADIUS * FarmPlotPolicy.AUTO_SEARCH_RADIUS)
                .min(Comparator.comparingInt((WaypointRecord r) -> r.stale ? 0 : 1)
                        .thenComparingLong(r -> FarmPlotGeometry.horizontalDistanceSquared(
                                anchor, r.canonicalBlockPos()))
                        .thenComparing(r -> r.id)).map(WaypointRecord::copy).orElse(null);
    }
    private FarmWaypointObservation observation() {
        int living = 0;
        for (BlockPos base : plan.baseCells())
            if (io.state(base).is(Blocks.SUGAR_CANE)) living++;
        List<FarmCropCount> crops = living == 0 ? List.of()
                : List.of(new FarmCropCount("minecraft:sugar_cane", "minecraft:sugar_cane", living));
        return FarmWaypointObservation.sugarCane(dimension, source, direction,
                18, 18 - living, crops, io.gameTime());
    }

    private List<BlockPos> clearTargets() {
        Set<BlockPos> targets = new HashSet<>();
        for (BlockPos cell : plan.waterCells()) {
            BlockState state = io.state(cell);
            if (!state.isAir() && !state.is(Blocks.WATER)) targets.add(cell);
        }
        for (BlockPos cell : SugarCaneFarmGeometry.verticalClearance(source, direction)) {
            BlockState state = io.state(cell);
            if (!state.isAir() && !state.is(Blocks.SUGAR_CANE)) targets.add(cell);
        }
        ArrayList<BlockPos> result = new ArrayList<>(targets);
        result.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).reversed()
                .thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        return List.copyOf(result);
    }

    private Task clear() {
        if (mutationChild != null) return settleChild(SugarCaneSetupRecoveryAdapter.Phase.CLEAR);
        while (clearIndex < clearQueue.size()) {
            BlockPos target = clearQueue.get(clearIndex);
            if (io.state(target).isAir()) { clearIndex++; continue; }
            BlockPos stance = stance(target);
            if (stance == null) { fail(FarmTaskReason.EXACT_SITE_NO_SAFE_STANCE); return null; }
            String before = FarmSiteWorldView.stateFingerprint(io.state(target));
            if (!begin(SugarCaneSetupRecoveryAdapter.MutationKind.CLEAR_CHANNEL,
                    target, Blocks.AIR.defaultBlockState(), 0)) return null;
            mutationChild = io.child(pending.kind(), target, stance, before,
                    pending.sequence(), this::reserveAttempt);
            return mutationChild;
        }
        phase = SugarCaneSetupRecoveryAdapter.Phase.SOURCE;
        return null;
    }

    private Task source() {
        if (mutationChild != null) return settleChild(SugarCaneSetupRecoveryAdapter.Phase.SOURCE);
        // Keep the original task, deadline and trench while the catalogue gathers materials.
        // Do not query the remote site for a stance on every mining or water-search tick.
        if (bucketChild != null) {
            if (io.count(Items.BUCKET) < 1 && io.count(Items.WATER_BUCKET) < 1) {
                if (bucketChild.stopped() || bucketChild.isFinished()) {
                    fail(FarmTaskReason.BUCKET_UNAVAILABLE); return null;
                }
                return bucketChild;
            }
            bucketChild = null;
            return recheckAfterSupply();
        }
        if (resourceChild != null) {
            if (!resourceChild.isFinished()) {
                if (resourceChild.stopped()) { fail(FarmTaskReason.BUCKET_UNAVAILABLE); return null; }
                return resourceChild;
            }
            if (resourceChild instanceof AcquireWaterBucketTask water && !water.isSuccessful()) {
                fail(water.reason()); return null;
            }
            if (io.count(Items.WATER_BUCKET) < 1) {
                fail(FarmTaskReason.BUCKET_UNAVAILABLE); return null;
            }
            resourceChild = null;
            return recheckAfterSupply();
        }
        // Site safety, independent of the bucket: water already standing in the source freezes too.
        if (lightRequired() && !lightDone) {
            Task light = lightStep();
            if (light != null || terminal || !lightDone) return light;
        }
        if (!sourceNeedsBucket(io.state(source))) {
            phase = SugarCaneSetupRecoveryAdapter.Phase.WATER_SETTLE; return null;
        }
        if (sourceIssued) { fail(FarmTaskReason.MANIFEST_DRIFT); return null; }
        BlockPos stance = stance(source);
        if (stance == null) { fail(FarmTaskReason.EXACT_SITE_NO_SAFE_STANCE); return null; }
        if (io.count(Items.WATER_BUCKET) < 1) {
            supplyReturnStance = stance.immutable();
            if (io.count(Items.BUCKET) < 1) {
                try {
                    bucketChild = io.acquireBucket();
                } catch (RuntimeException unavailable) {
                    fail(FarmTaskReason.BUCKET_UNAVAILABLE); return null;
                }
                if (bucketChild == null) fail(FarmTaskReason.BUCKET_UNAVAILABLE);
                return bucketChild;
            }
            resourceChild = io.acquireWater(stance);
            return resourceChild;
        }
        if (!begin(SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE,
                source, Blocks.WATER.defaultBlockState(),
                io.count(Items.WATER_BUCKET))) return null;
        sourceIssued = true;
        mutationChild = io.child(pending.kind(), source, stance, null,
                pending.sequence(), this::reserveAttempt);
        return mutationChild;
    }

    /**
     * Cold site: put the carried light beside the source cell, then wait for the light engine until
     * the source reaches freeze-safe block light. Not a durable farm mutation: the light cell is
     * outside the protected cane columns and the live block is the receipt. After a pause the world
     * and inventory are observed again: a light standing at the frozen cell is "placed"; an absent
     * light with the item still on hand is a proven unapplied input and is retried within the one
     * attempt bound; an absent light with the item gone is ambiguous and fails, never a second light.
     */
    private Task lightStep() {
        if (lightChild != null) {
            if (!lightChild.isFinished()) return lightChild;
            var receipt = (SugarCaneLightSupply.Receipt) lightChild;
            lightInputs += receipt.inputsSent();
            boolean placed = receipt.isSuccessful();
            lightChild = null;
            if (!placed) { fail(FarmTaskReason.LIGHT_NOT_PLACED); return null; }
            lightPlaced = true; lightWaitTicks = 0;
        }
        if (SugarCaneSitePlanner.sourceLightSufficient(view, source)) {
            lightDone = true; return null;
        }
        if (lightTarget != null && !lightPlaced) {
            if (SugarCaneLightSupply.isPlacedLight(io.state(lightTarget), lightItemUsed)) {
                lightPlaced = true; lightWaitTicks = 0; // placed before this root saw it acknowledged
            } else if (lightInputs > 0 && io.count(lightItemUsed) < lightCountBefore) {
                fail(FarmTaskReason.LIGHT_NOT_PLACED); return null;
            }
        }
        if (lightPlaced) {
            if (!SugarCaneLightSupply.isPlacedLight(io.state(lightTarget), lightItemUsed)) {
                fail(FarmTaskReason.LIGHT_NOT_PLACED); return null; // the kept flag no longer holds
            }
            if (++lightWaitTicks > LIGHT_SETTLE_TICKS) fail(FarmTaskReason.LIGHT_NOT_PLACED);
            return null;
        }
        if (lightInputs >= FarmPlotPolicy.MUTATION_MAX_ATTEMPTS) {
            fail(FarmTaskReason.LIGHT_NOT_PLACED); return null;
        }
        net.minecraft.world.item.Item item = lightTarget != null ? lightItemUsed : io.lightItem();
        if (item == null) { fail(FarmTaskReason.NO_SITE_FREEZE_RISK); return null; }
        BlockPos cell = lightTarget != null ? lightTarget : plan.lightCell();
        if (cell == null) { fail(FarmTaskReason.NO_SITE_FREEZE_RISK); return null; }
        BlockPos stance = io.lightStance(cell);
        if (stance == null) { fail(FarmTaskReason.EXACT_SITE_NO_SAFE_STANCE); return null; }
        if (lightTarget == null) {
            lightTarget = cell.immutable(); lightItemUsed = item; lightCountBefore = io.count(item);
        }
        lightChild = io.placeLight(item, cell, stance, FarmPlotPolicy.MUTATION_MAX_ATTEMPTS - lightInputs);
        return lightChild;
    }

    /** Re-survey the same waypoint after an excursion, without renewing the task's budgets. */
    private Task recheckAfterSupply() {
        planner = null;
        lightDone = false;
        phase = SugarCaneSetupRecoveryAdapter.Phase.PRECHECK;
        return null;
    }

    /** A planned light, or one this root already started, keeps the freeze rule in force. */
    private boolean lightRequired() {
        return (plan != null && plan.lightCell() != null) || lightTarget != null;
    }

    /** Before verify and commit: a site that needed a light must still be freeze-safe. */
    private boolean lightSafe() {
        if (!lightRequired() || SugarCaneSitePlanner.sourceLightSufficient(view, source)) return true;
        fail(FarmTaskReason.LIGHT_NOT_PLACED); return false;
    }

    static boolean sourceNeedsBucket(BlockState sourceState) {
        return !sourceState.is(Blocks.WATER);
    }
    private Task water() {
        if (SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            phase = SugarCaneSetupRecoveryAdapter.Phase.PLANT; waterTicks = 0; return null;
        }
        if (++waterTicks >= SugarCaneSetupRecoveryAdapter.WATER_SETTLE_TICKS)
            fail(FarmTaskReason.MANIFEST_DRIFT);
        return null;
    }

    private Task plant() {
        if (mutationChild != null) return settleChild(SugarCaneSetupRecoveryAdapter.Phase.PLANT);
        if (!SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        if (starterBudget < 0) starterBudget = starterCap(freeCane());
        if (plantedThisRun >= starterBudget) {
            phase = SugarCaneSetupRecoveryAdapter.Phase.VERIFY; return null;
        }
        BlockPos target = null;
        for (BlockPos base : plan.baseCells())
            if (io.state(base).isAir()) { target = base; break; }
        if (target == null || freeCane() < 1) {
            phase = SugarCaneSetupRecoveryAdapter.Phase.VERIFY; return null;
        }
        BlockPos stance = stance(target);
        if (stance == null) { fail(FarmTaskReason.EXACT_SITE_NO_SAFE_STANCE); return null; }
        if (!begin(SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE,
                target, Blocks.SUGAR_CANE.defaultBlockState(),
                io.count(Items.SUGAR_CANE))) return null;
        mutationChild = io.child(pending.kind(), target, stance, null,
                pending.sequence(), this::reserveAttempt);
        return mutationChild;
    }

    static int starterCap(int unreservedOnHand) {
        return Math.min(18, Math.max(0, unreservedOnHand));
    }
    private int freeCane() {
        return io.freeCane();
    }

    private Task verify() {
        if (!lightSafe()) return null;
        if (!SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        WaypointRecord record = io.record(source);
        if (record == null || !Objects.equals(record.id, waypointId)
                || record.farmData() == null
                || record.farmData().direction().orElse(null) != direction) {
            fail(FarmTaskReason.STALE_CENTER); return null;
        }
        FarmObservationResult observed = io.scan(record);
        if (observed.status() != FarmObservationStatus.OBSERVED
                || observed.observation().supportCount() != 18
                || observed.observation().openSlots()
                        + observed.observation().crops().stream().mapToInt(FarmCropCount::count).sum() != 18) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        livingBases = observed.observation().crops().stream().mapToInt(FarmCropCount::count).sum();
        openSlots = observed.observation().openSlots();
        phase = SugarCaneSetupRecoveryAdapter.Phase.COMMIT;
        return null;
    }

    private Task commit() {
        if (!lightSafe()) return null;
        WaypointRecord record = io.record(source);
        var scan = io.scan(record);
        if (scan.status() != FarmObservationStatus.OBSERVED
                || scan.observation().supportCount() != 18
                || scan.observation().openSlots() + scan.observation().crops().stream().mapToInt(FarmCropCount::count).sum() != 18
                || !SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        MutationCycle.commit(cycleIO(), () -> waypointResult =
                io.register(scan.observation(), false));
        if (!accepted(waypointResult) || waypointResult.current() == null
                || waypointResult.current().stale || !waypointId.equals(waypointResult.current().id)) {
            fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return null;
        }
        livingBases = scan.observation().crops().stream().mapToInt(FarmCropCount::count).sum();
        openSlots = scan.observation().openSlots();
        terminal = true; successful = true; phase = SugarCaneSetupRecoveryAdapter.Phase.DONE;
        revoke(); return null;
    }

    /** Persisted coordinate counters are authoritative even when the last intent was settled. */
    private boolean mergeLedger() {
        WaypointRecord record = io.record(source);
        if (record == null || !Objects.equals(record.id, waypointId)) {
            fail(FarmTaskReason.STALE_CENTER); return false;
        }
        var read = FarmWaypointService.readCaneAttemptLedger(record);
        if (read.status() == FarmWaypointService.CaneLedgerStatus.ABSENT
                && targetAttempts.equals(SugarCaneSetupRecoveryAdapter.EMPTY_ATTEMPTS)
                && repairPasses == 0) {
            if (!accepted(io.beginLedger(record))) {
                fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return false;
            }
            read = FarmWaypointService.readCaneAttemptLedger(io.record(source));
        }
        if (read.status() != FarmWaypointService.CaneLedgerStatus.VALID
                || !operationId.toString().equals(read.ledger().operationId())
                || !io.botId().toString().equals(read.ledger().botId())
                || read.ledger().repairPasses() < repairPasses) {
            fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return false;
        }
        String durable = read.ledger().attempts();
        for (int i = 0; i < targetAttempts.length(); i++) {
            if (durable.charAt(i) < targetAttempts.charAt(i)) {
                fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return false;
            }
        }
        targetAttempts = durable;
        repairPasses = read.ledger().repairPasses();
        return true;
    }

    /**
     * Cane has no fill/repair manifest. A repair wave is a coordinate's repeated physical
     * input ordinal: initial=0, first retry=1, second retry=2. Unrelated first inputs do
     * not consume another wave. Both counters are committed before dispatch, then the
     * exact intent permit is regranted against the resulting publication generation.
     */
    private boolean reserveAttempt() {
        if (terminal || pending == null || !mergeLedger()) return false;
        BlockPos target = pos(pending.target());
        int index = SugarCaneFarmGeometry.scanEnvelope(source, direction).indexOf(target);
        int used = index < 0 ? SugarCaneSetupRecoveryAdapter.MAX_ATTEMPTS_PER_TARGET
                : targetAttempts.charAt(index) - '0';
        int repairs = Math.max(repairPasses, used);
        if (used >= SugarCaneSetupRecoveryAdapter.MAX_ATTEMPTS_PER_TARGET
                || repairs > SugarCaneSetupRecoveryAdapter.MAX_REPAIR_PASSES) {
            fail(FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED); return false;
        }
        if (MutationCycle.observe(cycleIO(), pending) != SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return false;
        }
        if (!accepted(io.advanceLedger(io.record(source), target, repairs)) || !mergeLedger()) {
            fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return false;
        }
        String before = caneStateFingerprint(io.state(target));
        String after = caneStateFingerprint(switch (pending.kind()) {
            case CLEAR_CHANNEL -> Blocks.AIR.defaultBlockState();
            case PLACE_SOURCE -> Blocks.WATER.defaultBlockState();
            case PLANT_BASE -> Blocks.SUGAR_CANE.defaultBlockState();
        });
        if (!cycleIO().grant(pending, before, after)) {
            fail(FarmTaskReason.INTERACTION_DENIED); return false;
        }
        return true;
    }

    private boolean begin(SugarCaneSetupRecoveryAdapter.MutationKind kind, BlockPos target,
            BlockState afterState, int inventoryBefore) {
        int targetIndex = SugarCaneFarmGeometry.scanEnvelope(source, direction).indexOf(target);
        if (targetIndex < 0 || targetAttempts.charAt(targetIndex) - '0'
                >= SugarCaneSetupRecoveryAdapter.MAX_ATTEMPTS_PER_TARGET) {
            fail(FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED); return false;
        }
        if (pending != null || mutationUnits >= SugarCaneSetupRecoveryAdapter.MAX_MUTATIONS
                || sequenceHighWater >= SugarCaneSetupRecoveryAdapter.MAX_SEQUENCE
                || !io.projectionReady()) {
            fail(FarmTaskReason.EXACT_SITE_REPAIR_LIMIT_EXCEEDED); return false;
        }
        if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE
                && !SugarCaneSitePlanner.waterReady(view, source, direction).valid()) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return false;
        }
        String before = caneStateFingerprint(io.state(target));
        String after = caneStateFingerprint(afterState);
        int sequence = ++sequenceHighWater;
        pending = new SugarCaneSetupRecoveryAdapter.PendingMutation(sequence,
                RecoveryIds.semanticId("playerengine:cane_mutation",
                        operationId.toString(), Integer.toString(sequence)),
                kind, coordinate(target), SugarCaneSetupRecoveryAdapter.digest(before),
                SugarCaneSetupRecoveryAdapter.digest(after), inventoryBefore,
                SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED);
        if (!MutationCycle.prepare(cycleIO(), pending)) {
            fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return false;
        }
        MutationCycle.beforeInput(cycleIO(), kind);
        pending = pending.issued();
        if (!MutationCycle.arm(cycleIO(), pending, before, after)) {
            fail(FarmTaskReason.INTERACTION_DENIED); return false;
        }
        return true;
    }

    private Task settleChild(SugarCaneSetupRecoveryAdapter.Phase from) {
        Task child = mutationChild;
        FarmMutationReceipt receipt = (FarmMutationReceipt) child;
        if (receipt.hasIssuedMutation() && pending != null
                && pending.phase() == SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED)
            pending = pending.issued();
        if (!child.isFinished()) return child;
        if (!receipt.isSuccessful() || pending == null || !receipt.settlePendingTransition()) {
            fail(receipt.reason() == FarmTaskReason.NONE
                    ? FarmTaskReason.INTERACTION_DENIED : receipt.reason()); return null;
        }
        if (MutationCycle.observe(cycleIO(), pending)
                != SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED) {
            fail(FarmTaskReason.MANIFEST_DRIFT); return null;
        }
        SugarCaneSetupRecoveryAdapter.MutationKind kind = pending.kind();
        MutationCycle.afterInput(cycleIO(), kind);
        if (!MutationCycle.settle(cycleIO(), pending,
                SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED)) {
            fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return null;
        }
        settled(kind);
        if (from == SugarCaneSetupRecoveryAdapter.Phase.CLEAR) clearIndex++;
        if (from == SugarCaneSetupRecoveryAdapter.Phase.SOURCE)
            phase = SugarCaneSetupRecoveryAdapter.Phase.WATER_SETTLE;
        return null;
    }

    private void settled(SugarCaneSetupRecoveryAdapter.MutationKind kind) {
        mutationUnits++;
        if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLANT_BASE) plantedThisRun++;
        if (kind == SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE) sourceIssued = true;
        pending = null; mutationChild = null; settleTicks = 0; revoke();
    }

    private boolean inspectDurableIntent() {
        WaypointRecord record = io.record(source);
        if (record == null || !waypointId.equals(record.id)) {
            fail(FarmTaskReason.STALE_CENTER); return false;
        }
        var read = FarmWaypointService.readCaneIntent(record);
        if (read.status() == FarmWaypointService.CaneIntentStatus.MALFORMED) {
            fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return false;
        }
        if (read.status() == FarmWaypointService.CaneIntentStatus.ABSENT) return true;
        var durable = read.intent();
        if (!durable.botId().equals(io.botId().toString())) {
            fail(FarmTaskReason.INTERACTION_DENIED); return false;
        }
        UUID owner = UUID.fromString(durable.operationId());
        var inherited = new SugarCaneSetupRecoveryAdapter.PendingMutation(
                durable.sequence(), RecoveryIds.semanticId("playerengine:cane_mutation",
                        durable.operationId(), Integer.toString(durable.sequence())),
                SugarCaneSetupRecoveryAdapter.MutationKind.valueOf(durable.kind()),
                coordinate(durable.target()), durable.beforeDigest(), durable.afterDigest(),
                durable.inventoryBefore(), durable.inputIssued()
                        ? SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED
                        : SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED);
        if (!owner.equals(operationId) || pending != null && !pending.equals(inherited)) {
            fail(FarmTaskReason.CANE_RECOVERY_CONFLICT); return false;
        }
        pending = inherited;
        sequenceHighWater = Math.max(sequenceHighWater, inherited.sequence());
        return true;
    }
    private boolean reconcilePending() {
        BlockPos target = pos(pending.target());
        if (!io.loaded(target)) {
            if (++settleTicks > FarmPlotPolicy.TRANSIENT_RECEIPT_SETTLE_TICKS)
                fail(FarmTaskReason.CHUNK_UNLOADED);
            return false;
        }
        var state = MutationCycle.observe(cycleIO(), pending);
        if (state == SugarCaneSetupRecoveryAdapter.Reconcile.APPLIED) {
            if (!MutationCycle.settle(cycleIO(), pending, state)) {
                fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return false;
            }
            settled(pending.kind()); return true;
        }
        if (state == SugarCaneSetupRecoveryAdapter.Reconcile.UNAPPLIED) {
            if (!MutationCycle.settle(cycleIO(), pending, state)) {
                fail(FarmTaskReason.WAYPOINT_JSON_FAILURE); return false;
            }
            if (pending.kind() == SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE)
                sourceIssued = false;
            pending = null; settleTicks = 0; return true;
        }
        if (++settleTicks > FarmPlotPolicy.TRANSIENT_RECEIPT_SETTLE_TICKS)
            fail(FarmTaskReason.MANIFEST_DRIFT);
        return false;
    }

    private BlockPos stance(BlockPos target) { return io.stance(target); }
    private BlockPos liveStance(BlockPos target) { return liveStance(target, null); }
    private BlockPos liveStance(BlockPos target, BlockPos excluded) {
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        if (store == null || !store.farmProjectionReady()) return null;
        return selectPerimeterStance(source, direction, target, candidate ->
                !candidate.equals(excluded)
                        && io.loaded(candidate.below())
                        && io.loaded(candidate)
                        && io.loaded(candidate.above())
                        && !store.contains(dimension, candidate.below())
                        && !store.contains(dimension, candidate)
                        && !store.contains(dimension, candidate.above())
                        && FarmStanceNavigation.hasPlannerSafeLiveGeometry(controller, candidate));
    }

    /** Deterministic feet-level perimeter search shared by live navigation and flat-world tests. */
    static BlockPos selectPerimeterStance(BlockPos source, Direction direction, BlockPos target,
            java.util.function.Predicate<BlockPos> safe) {
        Direction across = direction.getClockWise();
        ArrayList<BlockPos> candidates = new ArrayList<>();
        for (int along = -2; along <= 9; along++) {
            for (int lateral = -2; lateral <= 2; lateral++) {
                boolean diagonalEndCorner = (along == -1 || along == 8)
                        && Math.abs(lateral) == 1;
                if (Math.abs(lateral) != 2 && along != -2 && along != 9
                        && !diagonalEndCorner) continue;
                BlockPos candidate = source.relative(direction, along)
                        .relative(across, lateral).above().immutable();
                if (!SugarCaneFarmGeometry.containsProtectedColumn(
                        source, direction, candidate)) candidates.add(candidate);
            }
        }
        candidates.sort(Comparator.comparingDouble((BlockPos at) -> at.distSqr(target))
                .thenComparingInt(BlockPos::getX)
                .thenComparingInt(BlockPos::getZ));
        for (BlockPos candidate : candidates) if (safe.test(candidate)) return candidate;
        return null;
    }
    private static boolean accepted(WaypointMutationResult result) {
        if (result == null) return false;
        return switch (result.status()) {
            case COMMITTED, COMMITTED_INDEX_DEGRADED, NO_CHANGE, NO_CHANGE_INDEX_DEGRADED -> true;
            default -> false;
        };
    }

    private static final class InjectedStop extends RuntimeException {}
    void fire(RecoveryFaultInjector.Hook hook) {
        try { faults.at(hook, attemptId); }
        catch (RecoveryFaultInjector.InjectedFault fault) {
            recoverySignal = new RecoverableTaskInterruptSource.Signal(
                    RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                    fault.attemptId(), fault.hook());
            throw new InjectedStop();
        }
    }
    private void revoke() { io.revoke(operationId.toString()); }
    private void fail(FarmTaskReason failure) {
        if (terminal) return;
        revoke();
        refreshTerminalCounts();
        reason = failure == FarmTaskReason.NONE ? FarmTaskReason.INTERNAL_CONTRACT_FAILURE : failure;
        terminal = true; successful = false; phase = SugarCaneSetupRecoveryAdapter.Phase.FAILED;
    }
    /** Read-only failure snapshot: never settles an intent or promotes the prepared waypoint. */
    private void refreshTerminalCounts() {
        livingBases = -1; openSlots = -1;
        if (source == null || direction == null || waypointId == null) return;
        try {
            if (!dimension.equals(io.dimension()) || !trenchLoaded()) return;
            WaypointRecord record = io.record(source);
            if (record == null || !waypointId.equals(record.id)
                    || !source.equals(record.canonicalBlockPos()) || !dimension.equals(record.dimension)
                    || record.farmData() == null || !record.farmData().isSugarCaneTrench()
                    || record.farmData().direction().orElse(null) != direction) return;
            FarmObservationResult observed = io.scan(record);
            if (observed.status() != FarmObservationStatus.OBSERVED) return;
            int living = observed.observation().crops().stream().mapToInt(FarmCropCount::count).sum();
            int open = observed.observation().openSlots();
            if (living < 0 || open < 0 || living + open > 18) return;
            livingBases = living; openSlots = open;
        } catch (RuntimeException unavailable) {
            // Failure reporting must not replace the original typed reason or invent a zero count.
        }
    }
    private void quiesce() { io.quiesce(); }
    private void liveQuiesce() {
        if (controller == null) return;
        controller.getInputControls().release(
                com.player2.playerengine.automaton.api.utils.input.Input.CLICK_LEFT);
        controller.getInputControls().release(
                com.player2.playerengine.automaton.api.utils.input.Input.CLICK_RIGHT);
        controller.getBaritone().getPathingBehavior().forceCancel();
    }

    @Override public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        if (terminal || cause == null) return false;
        restoredPhase = phase;
        quiesce();
        // Inputs sent count against the bound; only an observed light counts as placed. A light
        // that stands without the child's acknowledgment is found again by lightStep on resume.
        if (lightChild instanceof SugarCaneLightSupply.Receipt light) {
            lightInputs += light.inputsSent();
            if (light.isSuccessful()) lightPlaced = true;
            lightChild = null;
        }
        if (mutationChild instanceof FarmMutationReceipt receipt) {
            if (receipt.hasIssuedMutation() && pending != null) pending = pending.issued();
            receipt.prepareForTransientDetach();
        }
        revoke(); resumePending = true; return true;
    }
    @Override public void onTransientResumeAbandoned() { fail(FarmTaskReason.CANCELLED_OPERATOR); }
    @Override public void afterChildrenStopped() {
        mutationChild = null; bucketChild = null; resourceChild = null; lightChild = null; quiesce(); revoke();
        returnChild = null;
    }
    @Override protected void onStop(Task other) {
        if (!terminal) fail(FarmTaskReason.CANCELLED_OPERATOR);
        quiesce();
    }
    @Override protected boolean isEqual(Task other) { return this == other; }
    @Override protected String toDebugString() { return "Setup sugar cane " + phase; }
    @Override public boolean isFinished() { return terminal; }
    @Override public boolean isTerminal() { return terminal; }
    @Override public boolean isSuccessful() { return terminal && successful; }
    @Override public String controlledReason() { return reason.controlledReason(); }
    public Outcome outcome() {
        return new Outcome(terminal, successful, reason, source, direction,
                plantedThisRun, livingBases, openSlots, waypointResult);
    }
    @Override public Optional<RecoverableTaskInterruptSource.Signal> pendingRecoverableInterrupt() {
        return Optional.ofNullable(recoverySignal);
    }

    @Override public LiveTaskCheckpointCapture<SugarCaneSetupRecoveryAdapter.Checkpoint>
            captureLiveRecoveryCheckpoint(UUID ignored, long hard, long active) {
        if (source == null || direction == null || waypointId == null)
            return LiveTaskCheckpointCapture.failed("cane_identity_unfrozen");
        if (pending != null && mutationChild instanceof FarmMutationReceipt receipt
                && receipt.hasIssuedMutation()) pending = pending.issued();
        String footprint = io.footprint();
        if (footprint == null) return LiveTaskCheckpointCapture.failed("cane_footprint_unavailable");
        return LiveTaskCheckpointCapture.captured(new SugarCaneSetupRecoveryAdapter.Checkpoint(
                SugarCaneSetupRecoveryAdapter.VERSION, SugarCaneSetupRecoveryAdapter.KIND,
                operationId, coordinate(anchor), coordinate(source), direction, waypointId,
                phase, footprint, mutationUnits, sequenceHighWater, repairPasses, waterTicks,
                starterBudget, plantedThisRun, sourceIssued, pending, targetAttempts,
                Math.min(hardDeadline, hard), Math.min(activeTicks, active)));
    }

    public static String footprintDigest(ServerLevel world, BlockPos source, Direction direction) {
        StringBuilder value = new StringBuilder(8192);
        Set<BlockPos> upperGrowth = new HashSet<>();
        for (BlockPos base : SugarCaneFarmGeometry.baseCells(source, direction)) {
            upperGrowth.add(base.above()); upperGrowth.add(base.above(2));
        }
        for (BlockPos at : SugarCaneFarmGeometry.protectedColumns(source, direction)) {
            if (!ChunkReadiness.isReady(world, at)) return null;
            BlockState state = world.getBlockState(at);
            value.append(at.asLong()).append('=');
            value.append(footprintStateToken(state, upperGrowth.contains(at)));
            value.append(';');
        }
        return SugarCaneSetupRecoveryAdapter.digest(value.toString());
    }
    static String caneStateFingerprint(BlockState state) {
        return FarmSiteWorldView.caneActionFingerprint(state);
    }
    static String footprintStateToken(BlockState state, boolean upperGrowth) {
        return upperGrowth && (state.isAir() || state.is(Blocks.SUGAR_CANE))
                ? "natural_growth_slot" : caneStateFingerprint(state);
    }
    public static String targetDigest(ServerLevel world, BlockPos at) {
        if (world == null || at == null || !ChunkReadiness.isReady(world, at)) return null;
        return SugarCaneSetupRecoveryAdapter.digest(
                caneStateFingerprint(world.getBlockState(at)));
    }
    private TypedValue.CoordinateValue coordinate(BlockPos at) {
        return new TypedValue.CoordinateValue(dimension, at.getX(), at.getY(), at.getZ());
    }
    private FarmWaypointService.CaneMutationIntent durableIntent(
            SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
        return new FarmWaypointService.CaneMutationIntent(
                operationId.toString(), io.botId().toString(),
                intent.sequence(), intent.kind().name(), pos(intent.target()),
                intent.before(), intent.after(), intent.inventoryBefore(),
                intent.phase() == SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED);
    }

    private MutationCycle.IO cycleIO() { return io.mutationIO(); }
    private MutationCycle.IO liveCycleIO() {
        return new MutationCycle.IO() {
            @Override public void fault(RecoveryFaultInjector.Hook hook) { fire(hook); }
            @Override public boolean persist(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
                WaypointRecord current = io.record(source);
                if (current == null || !waypointId.equals(current.id)) return false;
                var result = FarmWaypointService.writeCaneIntent(
                        access, current, access.mutationGeneration(), durableIntent(intent));
                return accepted(result) && result.current() != null
                        && waypointId.equals(result.current().id)
                        && io.projectionReady();
            }
            @Override public boolean grant(SugarCaneSetupRecoveryAdapter.PendingMutation intent,
                    String beforeFingerprint, String afterFingerprint) {
                var permit = new PlayerPlacedBlockStore.FarmMutationPermit(
                        operationId.toString(), waypointId, dimension, source, direction,
                        intent.kind().name(), pos(intent.target()), beforeFingerprint,
                        afterFingerprint, intent.sequence(), access.mutationGeneration(),
                        System.currentTimeMillis() + 60_000L);
                return PlayerPlacedBlockStore.get().grantFarmMutationPermit(
                        access, io.botId(), permit);
            }
            @Override public boolean settle(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
                WaypointRecord current = io.record(source);
                if (current == null || !waypointId.equals(current.id)) return false;
                var read = FarmWaypointService.readCaneIntent(current);
                if (read.status() == FarmWaypointService.CaneIntentStatus.ABSENT) return true;
                if (read.status() != FarmWaypointService.CaneIntentStatus.VALID
                        || !read.intent().equals(durableIntent(intent))) return false;
                var result = FarmWaypointService.settleCaneIntent(
                        access, current, access.mutationGeneration(), read.intent());
                return accepted(result) && result.current() != null
                        && waypointId.equals(result.current().id)
                        && io.projectionReady();
            }
            @Override public String targetDigest(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
                return SugarCaneSetupTask.targetDigest(controller.getWorld(), pos(intent.target()));
            }
            @Override public int inventoryCount(SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
                if (intent.kind() == SugarCaneSetupRecoveryAdapter.MutationKind.CLEAR_CHANNEL) return 0;
                return io.count(
                        intent.kind() == SugarCaneSetupRecoveryAdapter.MutationKind.PLACE_SOURCE
                                ? Items.WATER_BUCKET : Items.SUGAR_CANE);
            }
            @Override public void revoke() { SugarCaneSetupTask.this.revoke(); }
        };
    }
    private final class LiveIO implements RootIO {
        @Override public boolean initialize() {
            if (controller == null || controller.getWorld() == null) return false;
            if (access == null) {
                var route = EllieGPSRouter.forServer(controller.getWorld().getServer()).resolve(controller);
                access = route.available() ? route.access() : null;
            }
            return access != null && access.isUsable() && PlayerPlacedBlockStore.get() != null;
        }
        @Override public long now() { return System.currentTimeMillis(); }
        @Override public long gameTime() { return controller.getWorld().getGameTime(); }
        @Override public String dimension() { return controller.getWorld().dimension().location().toString(); }
        @Override public FarmSiteWorldView view(WaypointRecord owned) {
            return owned == null ? FarmSiteWorldView.live(controller.getWorld(), access)
                    : FarmSiteWorldView.liveForOwnedCane(controller.getWorld(), access, owned);
        }
        @Override public BlockState state(BlockPos at) { return controller.getWorld().getBlockState(at); }
        @Override public boolean loaded(BlockPos at) { return ChunkReadiness.isReady(controller.getWorld(), at); }
        @Override public WaypointRecord record(BlockPos at) { return access.byPosition(dimension, at); }
        @Override public WaypointRecord selectExisting(BlockPos at) {
            if (access.recordCount() > FarmPlotPolicy.MAX_CANDIDATE_CENTERS) {
                fail(FarmTaskReason.SEARCH_SCAN_LIMIT); return null;
            }
            return selectExistingAutoCane(access, dimension, at);
        }
        @Override public WaypointMutationResult register(FarmWaypointObservation observed, boolean prepared) {
            return prepared ? FarmWaypointService.registerPrepared(access, observed, WaypointRecord.ORIGIN_BOT_PLACED)
                    : FarmWaypointService.registerOrRefresh(access, observed, WaypointRecord.ORIGIN_BOT_PLACED);
        }
        @Override public FarmObservationResult scan(WaypointRecord record) {
            return FarmCropScanner.scan(controller.getWorld(), record).observationResult();
        }
        @Override public WaypointMutationResult beginLedger(WaypointRecord record) {
            return FarmWaypointService.beginCaneAttemptLedger(access, record, access.mutationGeneration(),
                    operationId.toString(), botId().toString());
        }
        @Override public WaypointMutationResult continueLedger(WaypointRecord record) {
            var identity = EllieGPSRouter.forServer(controller.getWorld().getServer())
                    .scopeFor(controller).orElse(null);
            return FarmWaypointService.continueCaneAttemptLedger(access, record, access.mutationGeneration(),
                    operationId.toString(), botId().toString(), identity,
                    com.player2.playerengine.PlayerEngineController.staticControllers::containsKey);
        }
        @Override public WaypointMutationResult advanceLedger(WaypointRecord record, BlockPos target, int repairs) {
            return FarmWaypointService.advanceCaneAttemptLedger(access, record, access.mutationGeneration(),
                    operationId.toString(), botId().toString(), target, repairs);
        }
        @Override public boolean projectionReady() {
            return PlayerPlacedBlockStore.get() != null && PlayerPlacedBlockStore.get().farmProjectionReady();
        }
        @Override public UUID botId() { return controller.getEntity().getUUID(); }
        @Override public int count(net.minecraft.world.item.Item item) { return controller.getItemStorage().getItemCount(item); }
        @Override public int freeCane() {
            return reservations == null ? count(Items.SUGAR_CANE) : reservations.freeInventoryOnly(controller, Items.SUGAR_CANE);
        }
        @Override public BlockPos stance(BlockPos target) { return liveStance(target); }
        @Override public net.minecraft.world.item.Item lightItem() {
            return SugarCaneLightSupply.find(
                    item -> SugarCaneLightSupply.freeCount(controller, reservations, item));
        }
        @Override public BlockPos lightStance(BlockPos target) { return liveStance(target, target); }
        @Override public Task placeLight(net.minecraft.world.item.Item item, BlockPos target,
                BlockPos stance, int attemptBudget) {
            return new PlaceFarmLightTask(target, stance, item, attemptBudget);
        }
        @Override public Task child(SugarCaneSetupRecoveryAdapter.MutationKind kind, BlockPos target,
                BlockPos stance, String before, int sequence, java.util.function.BooleanSupplier gate) {
            return switch (kind) {
                case CLEAR_CHANNEL -> VerifiedBreakBlockTask.forSugarCaneOwnedClear(target, stance,
                        before, source, direction, operationId.toString(), sequence).withAttemptGate(gate);
                case PLACE_SOURCE -> PlaceFarmWaterTask.forSugarCaneSource(source, stance,
                        operationId.toString(), sequence).withAttemptGate(gate);
                case PLANT_BASE -> PlantFarmBlockTask.forSugarCane(target, stance,
                        FarmPlantingItemResolver.resolve(Items.SUGAR_CANE).descriptor(), source, direction,
                        operationId.toString(), sequence).withAttemptGate(gate);
            };
        }
        @Override public Task acquireBucket() { return TaskCatalogue.getItemTask(Items.BUCKET, 1); }
        @Override public Task acquireWater(BlockPos stance) { return new AcquireWaterBucketTask(source, stance); }
        @Override public MutationCycle.IO mutationIO() { return liveCycleIO(); }
        @Override public String footprint() {
            return controller == null || controller.getWorld() == null ? null
                    : footprintDigest(controller.getWorld(), source, direction);
        }
        @Override public void revoke(String operation) {
            PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
            if (store != null) store.revokeFarmMutationPermit(operation);
        }
        @Override public void quiesce() { liveQuiesce(); }
    }

    /** Live and scripted execution share the same durable intent and paired-receipt cycle. */
    static final class MutationCycle {
        interface IO {
            void fault(RecoveryFaultInjector.Hook hook);
            boolean persist(SugarCaneSetupRecoveryAdapter.PendingMutation intent);
            boolean grant(SugarCaneSetupRecoveryAdapter.PendingMutation intent,
                    String beforeFingerprint, String afterFingerprint);
            boolean settle(SugarCaneSetupRecoveryAdapter.PendingMutation intent);
            String targetDigest(SugarCaneSetupRecoveryAdapter.PendingMutation intent);
            int inventoryCount(SugarCaneSetupRecoveryAdapter.PendingMutation intent);
            void revoke();
        }
        private MutationCycle() {}
        static boolean prepare(IO io, SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            if (intent.phase() != SugarCaneSetupRecoveryAdapter.IntentPhase.PREPARED) return false;
            io.fault(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE);
            if (!io.persist(intent)) return false;
            io.fault(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
            return true;
        }
        static boolean arm(IO io, SugarCaneSetupRecoveryAdapter.PendingMutation intent,
                String beforeFingerprint, String afterFingerprint) {
            if (intent.phase() != SugarCaneSetupRecoveryAdapter.IntentPhase.INPUT_ISSUED) return false;
            io.fault(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE);
            if (!io.persist(intent)) return false;
            io.fault(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
            io.fault(RecoveryFaultInjector.Hook.BEFORE_MUTATION_GATE_OPEN);
            if (!io.grant(intent, beforeFingerprint, afterFingerprint)) return false;
            io.fault(RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN);
            return true;
        }
        static void beforeInput(IO io, SugarCaneSetupRecoveryAdapter.MutationKind kind) {
            io.fault(switch (kind) {
                case CLEAR_CHANNEL -> RecoveryFaultInjector.Hook.BEFORE_FARM_CLEAR;
                case PLACE_SOURCE -> RecoveryFaultInjector.Hook.BEFORE_FARM_PLACE_WATER;
                case PLANT_BASE -> RecoveryFaultInjector.Hook.BEFORE_FARM_TILL;
            });
        }
        static void afterInput(IO io, SugarCaneSetupRecoveryAdapter.MutationKind kind) {
            io.fault(switch (kind) {
                case CLEAR_CHANNEL -> RecoveryFaultInjector.Hook.AFTER_FARM_CLEAR;
                case PLACE_SOURCE -> RecoveryFaultInjector.Hook.AFTER_FARM_PLACE_WATER;
                case PLANT_BASE -> RecoveryFaultInjector.Hook.AFTER_FARM_TILL;
            });
        }
        static void commit(IO io, Runnable durableWaypointCommit) {
            io.fault(RecoveryFaultInjector.Hook.BEFORE_FARM_COMMIT);
            durableWaypointCommit.run();
            io.fault(RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT);
        }
        static SugarCaneSetupRecoveryAdapter.Reconcile observe(IO io,
                SugarCaneSetupRecoveryAdapter.PendingMutation intent) {
            return SugarCaneSetupRecoveryAdapter.reconcile(intent,
                    io.targetDigest(intent), io.inventoryCount(intent));
        }
        static boolean settle(IO io, SugarCaneSetupRecoveryAdapter.PendingMutation intent,
                SugarCaneSetupRecoveryAdapter.Reconcile expected) {
            if (expected == SugarCaneSetupRecoveryAdapter.Reconcile.AMBIGUOUS
                    || observe(io, intent) != expected) return false;
            io.fault(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE);
            if (!io.settle(intent)) return false;
            io.fault(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC);
            io.revoke();
            return true;
        }
    }
    private static BlockPos pos(TypedValue.CoordinateValue at) {
        return new BlockPos(at.x(), at.y(), at.z());
    }
}
