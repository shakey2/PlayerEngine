package com.player2.playerengine.tasks.farming;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Incremental, read-only selector for a frozen sugar-cane trench footprint. Each candidate reads
 * one complete 150-cell envelope plus its world-level safety facts; no candidate mutates terrain.
 */
public final class SugarCaneSitePlanner {
    public enum Status {
        RUNNING,
        SELECTED,
        NO_SAFE_SITE,
        UNAVAILABLE
    }

    public record TickResult(
            Status status,
            Plan selectedPlan,
            int reads,
            int totalReads,
            int candidatesCompleted,
            int candidateLimit,
            int ticks,
            String reasonToken) {
    }

    public record RevalidationResult(boolean valid, int reads, String reasonToken) {
    }

    /** Immutable geometry and exact planning evidence for one source/direction pair. */
    public static final class Plan {
        private final BlockPos source;
        private final Direction direction;
        private final int cost;
        private final BlockPos lightCell;
        private final FarmSiteWorldView.WorldObservation worldObservation;
        private final Map<BlockPos, FarmSiteWorldView.CellObservation> observations;

        private Plan(
                BlockPos source,
                Direction direction,
                int cost,
                BlockPos lightCell,
                FarmSiteWorldView.WorldObservation worldObservation,
                Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
            this.source = Objects.requireNonNull(source, "source").immutable();
            requireHorizontal(direction);
            this.direction = direction;
            if (cost < 0) {
                throw new IllegalArgumentException("candidate cost cannot be negative");
            }
            this.cost = cost;
            this.lightCell = lightCell == null ? null : lightCell.immutable();
            this.worldObservation = Objects.requireNonNull(worldObservation, "worldObservation");
            this.observations = Collections.unmodifiableMap(new LinkedHashMap<>(observations));
        }

        public BlockPos source() {
            return source;
        }

        public Direction direction() {
            return direction;
        }

        public List<BlockPos> waterCells() {
            return SugarCaneFarmGeometry.waterCells(source, direction);
        }

        public List<BlockPos> supportCells() {
            return SugarCaneFarmGeometry.supportCells(source, direction);
        }

        public List<BlockPos> baseCells() {
            return SugarCaneFarmGeometry.baseCells(source, direction);
        }

        public int cost() {
            return cost;
        }

        /**
         * Cell beside the water source where the companion must place a carried light before the
         * source, or {@code null} when the site already passes the freeze rule without one.
         */
        public BlockPos lightCell() {
            return lightCell;
        }

        public Map<BlockPos, FarmSiteWorldView.CellObservation> observations() {
            return observations;
        }

        public FarmSiteWorldView.WorldObservation worldObservation() {
            return worldObservation;
        }
    }

    private record Candidate(BlockPos source, Direction direction) {
        private Candidate {
            source = Objects.requireNonNull(source, "source").immutable();
            requireHorizontal(direction);
        }
    }

    private static final List<Direction> DIRECTION_ORDER = List.of(
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST);
    private static final int MAX_SOURCE_CANDIDATES = 128;
    private static final int MAX_TICKS = FarmPlotPolicy.SITE_SELECTION_TICKS;

    private final FarmSiteWorldView worldView;
    private final BlockPos anchor;
    private final boolean lightAvailable;
    private final BlockPos retainedLight;
    private final List<Candidate> candidates;
    private CandidateCursor cursor;
    private int nextCandidate;
    private int ticks;
    private int totalReads;
    private int candidatesCompleted;
    private Status status = Status.RUNNING;
    private Plan bestPlan;
    private String bestFailureReason = "no_safe_site";
    private int failurePriority;

    private SugarCaneSitePlanner(
            FarmSiteWorldView worldView,
            BlockPos anchor,
            boolean lightAvailable,
            BlockPos retainedLight,
            List<Candidate> candidates) {
        this.worldView = Objects.requireNonNull(worldView, "worldView");
        this.anchor = Objects.requireNonNull(anchor, "anchor").immutable();
        this.lightAvailable = lightAvailable;
        this.retainedLight = retainedLight == null ? null : retainedLight.immutable();
        if (candidates.isEmpty()
                || candidates.size() > FarmPlotPolicy.MAX_CANDIDATE_CENTERS) {
            throw new IllegalArgumentException("sugar-cane candidate list is outside fixed bounds");
        }
        this.candidates = List.copyOf(candidates);
    }

    /** Searches the nearest 128 deterministic source positions, each in N/E/S/W direction order. */
    public static SugarCaneSitePlanner auto(FarmSiteWorldView worldView, BlockPos anchor) {
        return auto(worldView, anchor, false);
    }

    /**
     * Same search; when {@code lightAvailable} the companion carries a light source, so a cold,
     * dark site that is otherwise valid is accepted with a planned {@link Plan#lightCell()}.
     */
    public static SugarCaneSitePlanner auto(
            FarmSiteWorldView worldView, BlockPos anchor, boolean lightAvailable) {
        Objects.requireNonNull(anchor, "anchor");
        List<BlockPos> sampled = FarmPlotGeometry.autoCandidateCenters(anchor);
        ArrayList<Candidate> candidates = new ArrayList<>(MAX_SOURCE_CANDIDATES * 4);
        for (int i = 0; i < Math.min(MAX_SOURCE_CANDIDATES, sampled.size()); i++) {
            for (Direction direction : DIRECTION_ORDER) {
                candidates.add(new Candidate(sampled.get(i), direction));
            }
        }
        if (candidates.size() > FarmPlotPolicy.MAX_CANDIDATE_CENTERS) {
            throw new IllegalStateException("sugar-cane candidate pairs exceeded the shared cap");
        }
        return new SugarCaneSitePlanner(worldView, anchor, lightAvailable, null, candidates);
    }

    /** Evaluates the four cardinal layouts rooted at the exact requested source cell. */
    public static SugarCaneSitePlanner explicit(
            FarmSiteWorldView worldView,
            BlockPos source) {
        return explicit(worldView, source, false);
    }

    public static SugarCaneSitePlanner explicit(
            FarmSiteWorldView worldView,
            BlockPos source,
            boolean lightAvailable) {
        Objects.requireNonNull(source, "source");
        ArrayList<Candidate> candidates = new ArrayList<>(4);
        for (Direction direction : DIRECTION_ORDER) {
            candidates.add(new Candidate(source, direction));
        }
        return new SugarCaneSitePlanner(worldView, source, lightAvailable, null, candidates);
    }

    /** Rechecks exactly the already-frozen orientation after a transient interruption. */
    public static SugarCaneSitePlanner resume(
            FarmSiteWorldView worldView,
            BlockPos source,
            Direction frozenDirection) {
        return resume(worldView, source, frozenDirection, false);
    }

    public static SugarCaneSitePlanner resume(
            FarmSiteWorldView worldView,
            BlockPos source,
            Direction frozenDirection,
            boolean lightAvailable) {
        return resume(worldView, source, frozenDirection, lightAvailable, null);
    }

    /**
     * Same-root resume after this root already placed its light: {@code retainedLight} is the frozen
     * light cell whose placed light the caller observed. A cold site keeps that light as its plan's
     * light cell (it must still be one of the two light corners with a usable floor and no fluid or
     * protection) instead of asking for a second, empty cell; the freeze rule itself is unchanged.
     */
    public static SugarCaneSitePlanner resume(
            FarmSiteWorldView worldView,
            BlockPos source,
            Direction frozenDirection,
            boolean lightAvailable,
            BlockPos retainedLight) {
        Objects.requireNonNull(source, "source");
        requireHorizontal(frozenDirection);
        return new SugarCaneSitePlanner(
                worldView,
                source,
                lightAvailable,
                retainedLight,
                List.of(new Candidate(source, frozenDirection)));
    }

    public TickResult onTick() {
        return onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
    }

    /** Read-budget partition seam used by production and deterministic preflight checks. */
    public TickResult onTick(int requestedReadBudget) {
        if (status != Status.RUNNING) {
            return result(0);
        }
        if (requestedReadBudget <= 0) {
            throw new IllegalArgumentException("requested read budget must be positive");
        }
        worldView.assertServerThread();
        ticks++;
        int budget = Math.min(requestedReadBudget, FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        int reads = 0;
        try {
            while (reads < budget && status == Status.RUNNING) {
                if (cursor == null) {
                    if (nextCandidate >= candidates.size()) {
                        finishSelection();
                        break;
                    }
                    cursor = new CandidateCursor(candidates.get(nextCandidate++));
                }

                if (cursor.worldObservation == null) {
                    cursor.worldObservation = worldView.observeWorld(cursor.candidate.source());
                    reads++;
                    totalReads++;
                    String worldFailure = rejectWorld(cursor.worldObservation);
                    if (worldFailure != null) {
                        reject(worldFailure);
                        if ("protection_unavailable".equals(worldFailure)) {
                            status = Status.UNAVAILABLE;
                        }
                        completeCandidate();
                    }
                    continue;
                }

                if (cursor.nextPosition < cursor.positions.size()) {
                    BlockPos position = cursor.positions.get(cursor.nextPosition++);
                    cursor.observations.put(position, worldView.observe(position));
                    reads++;
                    totalReads++;
                }

                if (cursor.nextPosition == cursor.positions.size()) {
                    String failure = validateCandidate(cursor);
                    if (failure == null) {
                        Plan candidatePlan = createPlan(cursor);
                        if (bestPlan == null || compare(candidatePlan, bestPlan) < 0) {
                            bestPlan = candidatePlan;
                        }
                    } else {
                        reject(failure);
                    }
                    completeCandidate();
                }
            }
        } catch (RuntimeException viewFailure) {
            status = Status.UNAVAILABLE;
            bestFailureReason = "world_view_failed";
        }

        if (status == Status.RUNNING && cursor == null && nextCandidate >= candidates.size()) {
            finishSelection();
        }
        if (status == Status.RUNNING && ticks >= MAX_TICKS) {
            status = Status.UNAVAILABLE;
            bestFailureReason = "selection_timeout";
        }
        return result(reads);
    }

    public boolean isFinished() {
        return status != Status.RUNNING;
    }

    public Status status() {
        return status;
    }

    public Plan selectedPlan() {
        return bestPlan;
    }

    /** Re-reads and compares the complete frozen 150-cell envelope and world-level facts. */
    public static RevalidationResult revalidate(FarmSiteWorldView worldView, Plan plan) {
        Objects.requireNonNull(worldView, "worldView");
        Objects.requireNonNull(plan, "plan");
        worldView.assertServerThread();
        try {
            FarmSiteWorldView.WorldObservation world = worldView.observeWorld(plan.source());
            int reads = 1;
            if (!Objects.equals(world, plan.worldObservation())) {
                return new RevalidationResult(false, reads, "site_facts_changed");
            }
            for (BlockPos position : SugarCaneFarmGeometry.scanEnvelope(
                    plan.source(), plan.direction())) {
                FarmSiteWorldView.CellObservation current = worldView.observe(position);
                reads++;
                if (!Objects.equals(current, plan.observations().get(position))) {
                    return new RevalidationResult(false, reads, "site_facts_changed");
                }
            }
            return new RevalidationResult(true, reads, "");
        } catch (RuntimeException failure) {
            return new RevalidationResult(false, 0, "world_view_failed");
        }
    }

    /**
     * Rechecks the live source and all seven downstream flow cells and rejects water outside the
     * channel at its water level. This gate is safe to call before every cane placement.
     */
    public static RevalidationResult waterReady(
            FarmSiteWorldView worldView,
            BlockPos source,
            Direction direction) {
        Objects.requireNonNull(worldView, "worldView");
        requireHorizontal(direction);
        worldView.assertServerThread();
        int reads = 0;
        try {
            List<BlockPos> water = SugarCaneFarmGeometry.waterCells(source, direction);
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations = new LinkedHashMap<>();
            for (BlockPos position : SugarCaneFarmGeometry.scanEnvelope(source, direction)) {
                FarmSiteWorldView.CellObservation facts = worldView.observe(position);
                reads++;
                if (!facts.isReadable()) {
                    return new RevalidationResult(false, reads, "unloaded");
                }
                observations.put(position, facts);
            }
            for (int i = 0; i < water.size(); i++) {
                FarmSiteWorldView.CellObservation facts = observations.get(water.get(i));
                boolean correct = i == 0
                        ? facts.isStandaloneWaterSource()
                        : facts.fluidKind() == FarmSiteWorldView.FluidKind.FLOWING_WATER;
                if (!correct) {
                    return new RevalidationResult(false, reads, "blocked_flow");
                }
            }
            String infrastructureFailure = validateWaterInfrastructure(
                    source, direction, water, observations);
            if (infrastructureFailure != null) {
                return new RevalidationResult(false, reads, infrastructureFailure);
            }
            for (Map.Entry<BlockPos, FarmSiteWorldView.CellObservation> entry : observations.entrySet()) {
                BlockPos position = entry.getKey();
                if (!water.contains(position) && entry.getValue().hasFluid()) {
                    return new RevalidationResult(false, reads, "blocked_flow");
                }
            }
            return new RevalidationResult(true, reads, "");
        } catch (RuntimeException failure) {
            return new RevalidationResult(false, reads, "world_view_failed");
        }
    }

    /** Server-level convenience entry for read-only consumers that do not retain a worldview. */
    public static boolean waterReady(ServerLevel level, BlockPos source, Direction direction) {
        Objects.requireNonNull(level, "level");
        return waterReady(FarmSiteWorldView.live(level), source, direction).valid();
    }

    private String validateCandidate(CandidateCursor candidate) {
        FarmSiteWorldView.WorldObservation world = candidate.worldObservation;
        String worldFailure = rejectWorld(world);
        if (worldFailure != null) {
            return worldFailure;
        }

        BlockPos source = candidate.candidate.source();
        Direction direction = candidate.candidate.direction();
        List<BlockPos> waterCells = SugarCaneFarmGeometry.waterCells(source, direction);
        List<BlockPos> supportCells = SugarCaneFarmGeometry.supportCells(source, direction);
        List<BlockPos> clearance = SugarCaneFarmGeometry.verticalClearance(source, direction);
        List<BlockPos> envelope = candidate.positions;
        for (BlockPos position : envelope) {
            FarmSiteWorldView.CellObservation facts = candidate.observations.get(position);
            if (facts == null || !facts.isReadable()) {
                return "unloaded";
            }
            if (facts.playerProtected()) {
                return "protected";
            }
            if (facts.fallingHazard()) {
                if (!supportCells.contains(position)
                        || facts.blockKind() != FarmSiteWorldView.BlockKind.SAND) {
                    return "unsafe_site";
                }
                if (!stableFloor(candidate.observations.get(position.below()))) {
                    return "unsafe_soil";
                }
            }
            if (facts.hasFluid() && !waterCells.contains(position)) {
                return "blocked_flow";
            }
            if (facts.blockEntity() && (waterCells.contains(position)
                    || supportCells.contains(position) || clearance.contains(position))) {
                return "unsafe_site";
            }
        }

        for (BlockPos water : waterCells) {
            FarmSiteWorldView.CellObservation channel = candidate.observations.get(water);
            if (channel == null || channel.unbreakable() || channel.blockEntity()) {
                return "unsafe_site";
            }
            FarmSiteWorldView.FluidKind fluid = channel.fluidKind();
            if (fluid != FarmSiteWorldView.FluidKind.NONE) {
                boolean correct = water.equals(source)
                        ? channel.isStandaloneWaterSource()
                        : fluid == FarmSiteWorldView.FluidKind.FLOWING_WATER;
                if (!correct) {
                    return "blocked_flow";
                }
            }
            FarmSiteWorldView.CellObservation floor = candidate.observations.get(water.below());
            if (!stableFloor(floor)) {
                return floor == null || !floor.isReadable() ? "unloaded" : "unsafe_floor";
            }
        }

        for (BlockPos support : supportCells) {
            FarmSiteWorldView.CellObservation soil = candidate.observations.get(support);
            if (soil == null || !soil.isReadable()) {
                return "unloaded";
            }
            if (!isCaneSoil(soil) || !soil.solidTopSupport()
                    || !soil.nonWaterloggable() || soil.hasFluid()
                    || soil.blockEntity()
                    || (soil.fallingHazard()
                    && soil.blockKind() != FarmSiteWorldView.BlockKind.SAND)
                    || soil.unbreakable()) {
                return "unsafe_soil";
            }
            FarmSiteWorldView.CellObservation footing = candidate.observations.get(support.below());
            if (!stableFloor(footing)) {
                return footing == null || !footing.isReadable() ? "unloaded" : "unsafe_soil";
            }
        }

        for (BlockPos cell : clearance) {
            FarmSiteWorldView.CellObservation facts = candidate.observations.get(cell);
            if (facts == null || !facts.isReadable()) {
                return "unloaded";
            }
            if (facts.hasFluid() || facts.blockEntity() || facts.fallingHazard() || facts.unbreakable()) {
                return "unsafe_headroom";
            }
            if (isSugarCane(facts) || facts.blockKind() == FarmSiteWorldView.BlockKind.AIR) {
                continue;
            }
            if (facts.replaceable()
                    || facts.blockKind() == FarmSiteWorldView.BlockKind.REPLACEABLE_VEGETATION) {
                continue;
            }
            return "unsafe_headroom";
        }

        FarmSiteWorldView.CellObservation sourceFacts = candidate.observations.get(source);
        if (wouldFreeze(source, sourceFacts, candidate.observations)) {
            // A retained light never falls back to a second cell: one light per root.
            BlockPos light = retainedLight != null
                    ? retainedLightCell(source, direction, retainedLight, candidate.observations)
                    : lightAvailable ? chooseLightCell(source, direction, candidate.observations) : null;
            if (light == null) {
                return "freeze_risk";
            }
            candidate.lightCell = light;
        }
        return null;
    }

    /**
     * A carried light goes on the ground beside the cap behind the source (diagonal to the water
     * source, so it is about three light steps away and outside every planted/protected column).
     * Open air is preferred; the only accepted cover is one snow layer, which the placement itself
     * replaces ({@link PlaceFarmLightTask#aimFor}). Stacked layers, snow blocks, powder snow and
     * other plants are never a light cell.
     */
    private static BlockPos chooseLightCell(
            BlockPos source,
            Direction direction,
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
        BlockPos cap = source.relative(direction.getOpposite());
        BlockPos coverCell = null;
        for (Direction side : List.of(direction.getClockWise(), direction.getCounterClockWise())) {
            BlockPos ground = cap.relative(side);
            BlockPos cell = ground.above();
            FarmSiteWorldView.CellObservation open = observations.get(cell);
            if (!lightCellUsable(observations.get(ground), open)) {
                continue;
            }
            if (open.blockKind() == FarmSiteWorldView.BlockKind.AIR) {
                return cell;
            }
            if (coverCell == null && open.replaceable()
                    && open.blockKind() == FarmSiteWorldView.BlockKind.REPLACEABLE_VEGETATION
                    && SugarCaneLightSupply.isSingleSnowLayer(open)) {
                coverCell = cell;
            }
        }
        return coverCell;
    }

    /** The retained light cell, if it is still one of the two light corners and still usable. */
    private static BlockPos retainedLightCell(
            BlockPos source,
            Direction direction,
            BlockPos retained,
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
        BlockPos cap = source.relative(direction.getOpposite());
        for (Direction side : List.of(direction.getClockWise(), direction.getCounterClockWise())) {
            BlockPos ground = cap.relative(side);
            if (ground.above().equals(retained)
                    && lightCellUsable(observations.get(ground), observations.get(retained))) {
                return retained;
            }
        }
        return null;
    }

    private static boolean lightCellUsable(
            FarmSiteWorldView.CellObservation floor, FarmSiteWorldView.CellObservation open) {
        return floor != null && open != null && floor.isReadable() && open.isReadable()
                && floor.solidTopSupport() && !floor.hasFluid() && !floor.blockEntity()
                && !floor.playerProtected() && !open.hasFluid() && !open.blockEntity()
                && !open.playerProtected() && !open.fallingHazard();
    }

    private Plan createPlan(CandidateCursor cursor) {
        int cost = 0;
        List<BlockPos> waterCells = SugarCaneFarmGeometry.waterCells(
                cursor.candidate.source(), cursor.candidate.direction());
        FarmSiteWorldView.CellObservation sourceFacts =
                cursor.observations.get(cursor.candidate.source());
        if (!sourceFacts.isStandaloneWaterSource()) {
            cost++; // one source placement is required on fresh construction
        }
        for (BlockPos water : waterCells) {
            FarmSiteWorldView.CellObservation facts = cursor.observations.get(water);
            boolean expectedExistingWater = water.equals(cursor.candidate.source())
                    ? facts.isStandaloneWaterSource()
                    : facts.fluidKind() == FarmSiteWorldView.FluidKind.FLOWING_WATER;
            if (facts.blockKind() != FarmSiteWorldView.BlockKind.AIR && !expectedExistingWater) {
                cost++;
            }
        }
        for (BlockPos cell : SugarCaneFarmGeometry.verticalClearance(
                cursor.candidate.source(), cursor.candidate.direction())) {
            FarmSiteWorldView.CellObservation facts = cursor.observations.get(cell);
            if (facts.blockKind() != FarmSiteWorldView.BlockKind.AIR && !isSugarCane(facts)) {
                cost++;
            }
        }
        if (cursor.lightCell != null) {
            cost++; // one light placement before the water source
        }
        return new Plan(
                cursor.candidate.source(),
                cursor.candidate.direction(),
                cost,
                cursor.lightCell,
                cursor.worldObservation,
                cursor.observations);
    }

    private int compare(Plan left, Plan right) {
        int result = Integer.compare(left.cost(), right.cost());
        if (result != 0) {
            return result;
        }
        result = Long.compare(
                FarmPlotGeometry.horizontalDistanceSquared(anchor, left.source()),
                FarmPlotGeometry.horizontalDistanceSquared(anchor, right.source()));
        if (result != 0) {
            return result;
        }
        result = Integer.compare(directionIndex(left.direction()), directionIndex(right.direction()));
        if (result != 0) {
            return result;
        }
        result = Integer.compare(left.source().getX(), right.source().getX());
        return result != 0 ? result : Integer.compare(left.source().getZ(), right.source().getZ());
    }

    private static boolean isCaneSoil(FarmSiteWorldView.CellObservation facts) {
        return facts.blockKind() == FarmSiteWorldView.BlockKind.GRASS_BLOCK
                || facts.blockKind() == FarmSiteWorldView.BlockKind.DIRT
                || facts.blockKind() == FarmSiteWorldView.BlockKind.SAND;
    }

    private static boolean stableFloor(FarmSiteWorldView.CellObservation facts) {
        return facts != null && facts.isReadable() && facts.solidTopSupport()
                && facts.nonWaterloggable() && !facts.hasFluid() && !facts.blockEntity()
                && !facts.fallingHazard();
    }

    /** Structural checks shared by both water gates after the single bounded envelope read. */
    private static String validateWaterInfrastructure(
            BlockPos source,
            Direction direction,
            List<BlockPos> water,
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
        List<BlockPos> supports = SugarCaneFarmGeometry.supportCells(source, direction);
        List<BlockPos> clearance = SugarCaneFarmGeometry.verticalClearance(source, direction);
        for (Map.Entry<BlockPos, FarmSiteWorldView.CellObservation> entry : observations.entrySet()) {
            BlockPos position = entry.getKey();
            FarmSiteWorldView.CellObservation facts = entry.getValue();
            if (facts.fallingHazard()) {
                if (!supports.contains(position)
                        || facts.blockKind() != FarmSiteWorldView.BlockKind.SAND) {
                    return "unsafe_site";
                }
                if (!stableFloor(observations.get(position.below()))) {
                    return "unsafe_soil";
                }
            }
            if (facts.hasFluid() && !water.contains(position)) {
                return "blocked_flow";
            }
            if (facts.blockEntity()
                    && (water.contains(position) || supports.contains(position)
                    || clearance.contains(position))) {
                return "unsafe_site";
            }
        }

        for (BlockPos channel : water) {
            FarmSiteWorldView.CellObservation floor = observations.get(channel.below());
            if (!stableFloor(floor)) {
                return floor == null || !floor.isReadable() ? "unloaded" : "unsafe_floor";
            }
        }
        for (BlockPos support : supports) {
            FarmSiteWorldView.CellObservation soil = observations.get(support);
            if (soil == null || !soil.isReadable()) {
                return "unloaded";
            }
            if (!isCaneSoil(soil) || !soil.solidTopSupport() || !soil.nonWaterloggable()
                    || soil.hasFluid() || soil.blockEntity() || soil.unbreakable()
                    || (soil.fallingHazard()
                    && soil.blockKind() != FarmSiteWorldView.BlockKind.SAND)) {
                return "unsafe_soil";
            }
            FarmSiteWorldView.CellObservation footing = observations.get(support.below());
            if (!stableFloor(footing)) {
                return footing == null || !footing.isReadable() ? "unloaded" : "unsafe_soil";
            }
        }
        for (BlockPos cell : clearance) {
            FarmSiteWorldView.CellObservation facts = observations.get(cell);
            if (facts == null || !facts.isReadable()) {
                return "unloaded";
            }
            if (facts.hasFluid() || facts.blockEntity() || facts.fallingHazard()
                    || facts.unbreakable()) {
                return "unsafe_headroom";
            }
            if (isSugarCane(facts) || facts.blockKind() == FarmSiteWorldView.BlockKind.AIR
                    || facts.replaceable()
                    || facts.blockKind() == FarmSiteWorldView.BlockKind.REPLACEABLE_VEGETATION) {
                continue;
            }
            return "unsafe_headroom";
        }
        return null;
    }

    private static boolean isSugarCane(FarmSiteWorldView.CellObservation facts) {
        return facts.stateFingerprint().startsWith("minecraft:sugar_cane|");
    }

    /**
     * Block light the source cell has once it holds water. A solid ground cell stores no light, so
     * the value it would get after the dig is the brightest neighbour minus one step.
     */
    private static int effectiveSourceLight(
            BlockPos source,
            FarmSiteWorldView.CellObservation sourceFacts,
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
        int light = sourceFacts.blockLight();
        for (Direction side : Direction.values()) {
            FarmSiteWorldView.CellObservation neighbor = observations.get(source.relative(side));
            if (neighbor != null && neighbor.isReadable()) {
                light = Math.max(light, neighbor.blockLight() - 1);
            }
        }
        return light;
    }

    /**
     * Live check used after a light is placed and the channel is cleared: the water source cell
     * must reach block light 10 or more (the vanilla freeze threshold) in a cold biome.
     */
    public static boolean sourceLightSufficient(FarmSiteWorldView worldView, BlockPos source) {
        Objects.requireNonNull(worldView, "worldView");
        Objects.requireNonNull(source, "source");
        worldView.assertServerThread();
        try {
            Map<BlockPos, FarmSiteWorldView.CellObservation> around = new LinkedHashMap<>();
            FarmSiteWorldView.CellObservation sourceFacts = worldView.observe(source);
            if (!sourceFacts.isReadable()) {
                return false;
            }
            if (sourceFacts.warmEnoughToRain()) {
                return true;
            }
            for (Direction side : Direction.values()) {
                BlockPos neighbor = source.relative(side);
                around.put(neighbor, worldView.observe(neighbor));
            }
            return effectiveSourceLight(source, sourceFacts, around) > 9;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static boolean wouldFreeze(
            BlockPos source,
            FarmSiteWorldView.CellObservation sourceFacts,
            Map<BlockPos, FarmSiteWorldView.CellObservation> observations) {
        if (sourceFacts.warmEnoughToRain()
                || effectiveSourceLight(source, sourceFacts, observations) > 9) {
            return false;
        }
        for (Direction direction : DIRECTION_ORDER) {
            FarmSiteWorldView.CellObservation neighbor = observations.get(source.relative(direction));
            if (neighbor == null || (neighbor.fluidKind() != FarmSiteWorldView.FluidKind.STANDALONE_WATER_SOURCE
                    && neighbor.fluidKind() != FarmSiteWorldView.FluidKind.OTHER_WATER_SOURCE
                    && neighbor.fluidKind() != FarmSiteWorldView.FluidKind.FLOWING_WATER)) {
                return true;
            }
        }
        return false;
    }

    private static String rejectWorld(FarmSiteWorldView.WorldObservation world) {
        if (world.ultraWarm()) {
            return "ultra_warm";
        }
        if (!world.protectionStoreAvailable() || !world.waypointStoreAvailable()) {
            return "protection_unavailable";
        }
        if (world.waypointCollision()) {
            return "protected";
        }
        return null;
    }

    private void reject(String reason) {
        int priority = reasonPriority(reason);
        if (priority > failurePriority) {
            bestFailureReason = reason;
            failurePriority = priority;
        }
    }

    private static int reasonPriority(String reason) {
        return switch (reason) {
            case "unloaded" -> 100;
            case "protected", "protection_unavailable" -> 90;
            case "ultra_warm" -> 80;
            case "unsafe_soil", "unsafe_floor", "unsafe_site" -> 70;
            case "blocked_flow" -> 60;
            case "unsafe_headroom" -> 50;
            case "freeze_risk" -> 95; // every other rule passed: the most actionable refusal
            default -> 1;
        };
    }

    private void completeCandidate() {
        candidatesCompleted++;
        cursor = null;
    }

    private void finishSelection() {
        if (bestPlan != null) {
            status = Status.SELECTED;
        } else {
            status = Status.NO_SAFE_SITE;
            if (failurePriority == 0) {
                bestFailureReason = "no_safe_site";
            }
        }
    }

    private TickResult result(int reads) {
        return new TickResult(
                status,
                bestPlan,
                reads,
                totalReads,
                candidatesCompleted,
                candidates.size(),
                ticks,
                status == Status.SELECTED ? "" : bestFailureReason);
    }

    private static int directionIndex(Direction direction) {
        return DIRECTION_ORDER.indexOf(direction);
    }

    private static void requireHorizontal(Direction direction) {
        Objects.requireNonNull(direction, "direction");
        if (directionIndex(direction) < 0) {
            throw new IllegalArgumentException("sugar-cane trench direction must be horizontal");
        }
    }

    private final class CandidateCursor {
        private final Candidate candidate;
        private final List<BlockPos> positions;
        private final LinkedHashMap<BlockPos, FarmSiteWorldView.CellObservation> observations =
                new LinkedHashMap<>();
        private FarmSiteWorldView.WorldObservation worldObservation;
        private BlockPos lightCell;
        private int nextPosition;

        private CandidateCursor(Candidate candidate) {
            this.candidate = candidate;
            this.positions = SugarCaneFarmGeometry.scanEnvelope(
                    candidate.source(), candidate.direction());
        }
    }
}
