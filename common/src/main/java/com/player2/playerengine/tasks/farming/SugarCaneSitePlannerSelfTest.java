package com.player2.playerengine.tasks.farming;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SugarCaneBlock;

import java.util.HashMap;
import java.util.Map;

/** Fake-world preflight for candidate bounds, read partitions, safety rejection, and revalidation. */
public final class SugarCaneSitePlannerSelfTest {
    private static final BlockPos SOURCE = new BlockPos(24, 70, -18);

    private SugarCaneSitePlannerSelfTest() {
    }

    public static void runAll() {
        explicitSelectionIsIncrementalAndRevalidates();
        sandRequiresStableFooting();
        existingCaneUsesItsExactBlockIdentity();
        naturalCaneAgeDoesNotInvalidateFrozenObservation();
        protectedFootprintsAreRejected();
        waterGateRequiresOneSourceAndFarFlow();
        unavailableProtectionFailsClosed();
        automaticSearchHonorsCandidateAndReadBounds();
        selectionWatchdogIsBounded();
    }

    private static void explicitSelectionIsIncrementalAndRevalidates() {
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        SugarCaneSitePlanner planner = SugarCaneSitePlanner.explicit(view, SOURCE);
        SugarCaneSitePlanner.TickResult result = null;
        while (!planner.isFinished()) {
            result = planner.onTick(4);
            require(result.reads() <= 4, "requested read partition honored");
            require(result.status() == SugarCaneSitePlanner.Status.RUNNING
                            || result.status() == SugarCaneSitePlanner.Status.SELECTED,
                    "explicit fixture reaches a safe site");
        }
        require(result != null && result.status() == SugarCaneSitePlanner.Status.SELECTED,
                "explicit selection completes");
        SugarCaneSitePlanner.Plan plan = planner.selectedPlan();
        require(plan != null && plan.direction() == Direction.NORTH,
                "equal-cost directions select NORTH");
        require(plan.waterCells().size() == 8 && plan.supportCells().size() == 18
                        && plan.baseCells().size() == 18,
                "plan freezes the exact cane footprint");
        SugarCaneSitePlanner.RevalidationResult unchanged =
                SugarCaneSitePlanner.revalidate(view, plan);
        require(unchanged.valid() && unchanged.reads() == 151,
                "action-time revalidation reads the full exact envelope");

        BlockPos headroom = SugarCaneFarmGeometry.baseCells(SOURCE, Direction.NORTH).get(0).above();
        view.set(headroom, view.cell(FarmSiteWorldView.BlockKind.STONE, false, true));
        SugarCaneSitePlanner.RevalidationResult drift =
                SugarCaneSitePlanner.revalidate(view, plan);
        require(!drift.valid() && "site_facts_changed".equals(drift.reasonToken()),
                "changed headroom invalidates the frozen plan");
    }

    private static void sandRequiresStableFooting() {
        FakeWorld unsupportedSand = new FakeWorld();
        prepareNorthSite(unsupportedSand);
        BlockPos sand = SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(0);
        unsupportedSand.set(sand, unsupportedSand.cell(
                FarmSiteWorldView.BlockKind.SAND, true, false));
        unsupportedSand.set(sand.below(), unsupportedSand.cell(
                FarmSiteWorldView.BlockKind.AIR, false, false));
        SugarCaneSitePlanner.TickResult rejected = runToEnd(
                SugarCaneSitePlanner.resume(unsupportedSand, SOURCE, Direction.NORTH),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(rejected.status() == SugarCaneSitePlanner.Status.NO_SAFE_SITE
                        && "unsafe_soil".equals(rejected.reasonToken()),
                "sand without stable footing is rejected");

        FakeWorld supportedSand = new FakeWorld();
        prepareNorthSite(supportedSand);
        supportedSand.set(sand, supportedSand.cell(
                FarmSiteWorldView.BlockKind.SAND, true, false));
        SugarCaneSitePlanner.TickResult accepted = runToEnd(
                SugarCaneSitePlanner.resume(supportedSand, SOURCE, Direction.NORTH),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(accepted.status() == SugarCaneSitePlanner.Status.SELECTED,
                "production-shaped Fallable sand on stable impermeable footing is accepted");

        FakeWorld fallingHeadroom = new FakeWorld();
        prepareNorthSite(fallingHeadroom);
        BlockPos clearance = SugarCaneFarmGeometry.baseCells(SOURCE, Direction.NORTH)
                .get(0).above();
        fallingHeadroom.set(clearance, fallingHeadroom.cell(
                FarmSiteWorldView.BlockKind.SAND, true, false));
        SugarCaneSitePlanner.TickResult unsafe = runToEnd(
                SugarCaneSitePlanner.resume(fallingHeadroom, SOURCE, Direction.NORTH),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(unsafe.status() == SugarCaneSitePlanner.Status.NO_SAFE_SITE
                        && "unsafe_site".equals(unsafe.reasonToken()),
                "Fallable sand outside a supported cane-soil cell is rejected");
    }

    private static void waterGateRequiresOneSourceAndFarFlow() {
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        installFlow(view, SOURCE, Direction.NORTH);
        SugarCaneSitePlanner.RevalidationResult ready =
                SugarCaneSitePlanner.waterReady(view, SOURCE, Direction.NORTH);
        require(ready.valid() && ready.reads() == 150, "full far-end flow passes water gate");

        BlockPos leak = SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(0);
        view.set(leak, view.cell(
                FarmSiteWorldView.BlockKind.OTHER,
                FarmSiteWorldView.FluidKind.FLOWING_WATER,
                false,
                false));
        SugarCaneSitePlanner.RevalidationResult leaked =
                SugarCaneSitePlanner.waterReady(view, SOURCE, Direction.NORTH);
        require(!leaked.valid() && "blocked_flow".equals(leaked.reasonToken()),
                "water outside the trench fails the gate");

        view = new FakeWorld();
        prepareNorthSite(view);
        installFlow(view, SOURCE, Direction.NORTH);
        BlockPos secondSource = SOURCE.relative(Direction.NORTH, 4);
        view.set(secondSource, view.cell(
                FarmSiteWorldView.BlockKind.STANDALONE_WATER,
                FarmSiteWorldView.FluidKind.STANDALONE_WATER_SOURCE,
                false,
                false));
        SugarCaneSitePlanner.RevalidationResult multiple =
                SugarCaneSitePlanner.waterReady(view, SOURCE, Direction.NORTH);
        require(!multiple.valid() && "blocked_flow".equals(multiple.reasonToken()),
                "second source in trench fails the gate");

        BlockPos[] removedStructures = {
                SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(0),
                SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(16),
                SugarCaneFarmGeometry.waterCells(SOURCE, Direction.NORTH).get(0).below()
        };
        String[] expectedReasons = {"unsafe_soil", "unsafe_soil", "unsafe_floor"};
        for (int i = 0; i < removedStructures.length; i++) {
            FakeWorld damaged = flowingSite();
            var water = SugarCaneFarmGeometry.waterCells(SOURCE, Direction.NORTH);
            Map<BlockPos, FarmSiteWorldView.CellObservation> unchangedFlow = new HashMap<>();
            for (BlockPos waterCell : water) {
                unchangedFlow.put(waterCell, damaged.observe(waterCell));
            }
            damaged.set(removedStructures[i], damaged.cell(
                    FarmSiteWorldView.BlockKind.AIR, false, true));
            SugarCaneSitePlanner.RevalidationResult result =
                    SugarCaneSitePlanner.waterReady(damaged, SOURCE, Direction.NORTH);
            require(!result.valid() && expectedReasons[i].equals(result.reasonToken()),
                    "water gate rejects missing support/end cap/floor with lingering fluids " + i);
            for (BlockPos waterCell : water) {
                require(unchangedFlow.get(waterCell).equals(damaged.observe(waterCell)),
                        "structural-removal fixture leaves the water cells unchanged");
            }
        }

        FakeWorld supportedSand = flowingSite();
        BlockPos sandSupport = SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(1);
        supportedSand.set(sandSupport, supportedSand.cell(
                FarmSiteWorldView.BlockKind.SAND, true, false));
        require(SugarCaneSitePlanner.waterReady(supportedSand, SOURCE, Direction.NORTH).valid(),
                "water gate accepts a Fallable sand support with stable footing");
        supportedSand.set(sandSupport.below(), supportedSand.cell(
                FarmSiteWorldView.BlockKind.AIR, false, true));
        require(!SugarCaneSitePlanner.waterReady(supportedSand, SOURCE, Direction.NORTH).valid(),
                "water gate rejects sand when its footing is removed");

        FakeWorld registeredStructure = flowingSite();
        BlockPos registeredSupport = SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(0);
        registeredStructure.set(registeredSupport, registeredStructure.protectedDirt());
        require(SugarCaneSitePlanner.waterReady(
                        registeredStructure, SOURCE, Direction.NORTH).valid(),
                "physical gate accepts a valid support already covered by its registered protection projection");
    }

    private static void existingCaneUsesItsExactBlockIdentity() {
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        BlockPos base = SugarCaneFarmGeometry.baseCells(SOURCE, Direction.NORTH).get(0);
        for (int height = 0; height < 3; height++) {
            view.set(base.above(height), view.cell(
                    FarmSiteWorldView.BlockKind.OTHER,
                    FarmSiteWorldView.FluidKind.NONE,
                    false,
                    false,
                    "minecraft:sugar_cane|age=0"));
        }
        SugarCaneSitePlanner.TickResult result = runToEnd(
                SugarCaneSitePlanner.resume(view, SOURCE, Direction.NORTH),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(result.status() == SugarCaneSitePlanner.Status.SELECTED,
                "existing sugar cane remains valid even when generic block classification is OTHER");
    }

    private static void naturalCaneAgeDoesNotInvalidateFrozenObservation() {
        var young = Blocks.SUGAR_CANE.defaultBlockState();
        var old = young.setValue(SugarCaneBlock.AGE, 15);
        String youngToken = FarmSiteWorldView.caneActionFingerprint(young);
        String oldToken = FarmSiteWorldView.caneActionFingerprint(old);
        require(youngToken.equals(oldToken)
                        && !FarmSiteWorldView.stateFingerprint(young)
                        .equals(FarmSiteWorldView.stateFingerprint(old)),
                "cane AGE normalization must preserve block identity while ignoring natural age");
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        BlockPos base = SugarCaneFarmGeometry.baseCells(SOURCE, Direction.NORTH).get(0);
        FarmSiteWorldView.CellObservation youngFacts = view.caneCell(young);
        FarmSiteWorldView.CellObservation oldFacts = view.caneCell(old);
        require(youngFacts.equals(oldFacts),
                "full cane observation including tool requirement must ignore AGE only");
        view.set(base, youngFacts);
        SugarCaneSitePlanner planner = SugarCaneSitePlanner.resume(view, SOURCE, Direction.NORTH);
        require(runToEnd(planner, FarmPlotPolicy.MAX_WORLD_READS_PER_TICK).status()
                        == SugarCaneSitePlanner.Status.SELECTED,
                "existing base fixture must freeze a selected plan");
        view.set(base, oldFacts);
        require(SugarCaneSitePlanner.revalidate(view, planner.selectedPlan()).valid(),
                "natural cane AGE tick must not invalidate the frozen plan");
        require(!FarmSiteWorldView.caneActionFingerprint(Blocks.DIRT.defaultBlockState())
                        .equals(FarmSiteWorldView.caneActionFingerprint(Blocks.STONE.defaultBlockState())),
                "non-cane block identity must remain exact");
    }
    private static void unavailableProtectionFailsClosed() {
        FakeWorld view = new FakeWorld();
        view.worldObservation = new FarmSiteWorldView.WorldObservation(false, false, true, false);
        SugarCaneSitePlanner.TickResult result = runToEnd(
                SugarCaneSitePlanner.auto(view, SOURCE),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(result.status() == SugarCaneSitePlanner.Status.UNAVAILABLE
                        && "protection_unavailable".equals(result.reasonToken())
                        && result.candidatesCompleted() == 1,
                "site planning fails closed when protection state is unavailable");
    }

    private static void protectedFootprintsAreRejected() {
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        BlockPos support = SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH).get(0);
        view.set(support, view.protectedDirt());
        SugarCaneSitePlanner.TickResult result = runToEnd(
                SugarCaneSitePlanner.resume(view, SOURCE, Direction.NORTH),
                FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
        require(result.status() == SugarCaneSitePlanner.Status.NO_SAFE_SITE
                        && "protected".equals(result.reasonToken()),
                "a protected planting support rejects the candidate");
    }

    private static void automaticSearchHonorsCandidateAndReadBounds() {
        FakeWorld view = new FakeWorld();
        SugarCaneSitePlanner planner = SugarCaneSitePlanner.auto(view, SOURCE);
        int observedReads = 0;
        SugarCaneSitePlanner.TickResult result = null;
        while (!planner.isFinished()) {
            result = planner.onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK + 50);
            require(result.reads() <= FarmPlotPolicy.MAX_WORLD_READS_PER_TICK,
                    "per-tick cap enforced");
            observedReads += result.reads();
        }
        require(result != null && result.status() == SugarCaneSitePlanner.Status.NO_SAFE_SITE,
                "empty automatic search ends without a site");
        int expectedPairs = Math.min(128, FarmPlotGeometry.autoCandidateCenters(SOURCE).size()) * 4;
        require(result.candidateLimit() == expectedPairs
                        && result.candidatesCompleted() == expectedPairs
                        && result.candidateLimit() <= FarmPlotPolicy.MAX_CANDIDATE_CENTERS,
                "at most 128 source positions expand to the shared pair cap");
        require(result.ticks() <= FarmPlotPolicy.SITE_SELECTION_TICKS,
                "automatic search completes within the selection watchdog");
        require(observedReads == expectedPairs * 151 && result.totalReads() == observedReads,
                "each pair reads one world fact and 150 envelope cells");
    }

    private static void selectionWatchdogIsBounded() {
        SugarCaneSitePlanner planner = SugarCaneSitePlanner.auto(new FakeWorld(), SOURCE);
        SugarCaneSitePlanner.TickResult result = null;
        for (int i = 0; i < FarmPlotPolicy.SITE_SELECTION_TICKS && !planner.isFinished(); i++) {
            result = planner.onTick(1);
        }
        require(planner.isFinished(), "selection terminates at its tick bound");
        require(result != null && result.status() == SugarCaneSitePlanner.Status.UNAVAILABLE
                        && "selection_timeout".equals(result.reasonToken()),
                "partial search cannot outlive 200 ticks");
        require(result.ticks() == FarmPlotPolicy.SITE_SELECTION_TICKS,
                "selection tick boundary is exact");
    }

    private static SugarCaneSitePlanner.TickResult runToEnd(
            SugarCaneSitePlanner planner,
            int readBudget) {
        SugarCaneSitePlanner.TickResult result = null;
        while (!planner.isFinished()) {
            result = planner.onTick(readBudget);
        }
        return result;
    }

    private static void prepareNorthSite(FakeWorld view) {
        for (BlockPos floor : SugarCaneFarmGeometry.waterCells(SOURCE, Direction.NORTH)) {
            view.set(floor.below(), view.cell(FarmSiteWorldView.BlockKind.STONE, true, false));
        }
        for (BlockPos support : SugarCaneFarmGeometry.supportCells(SOURCE, Direction.NORTH)) {
            view.set(support, view.cell(FarmSiteWorldView.BlockKind.DIRT, true, false));
            view.set(support.below(), view.cell(FarmSiteWorldView.BlockKind.STONE, true, false));
        }
        view.set(SOURCE, view.cell(FarmSiteWorldView.BlockKind.AIR, false, true));
    }

    private static void installFlow(FakeWorld view, BlockPos source, Direction direction) {
        var water = SugarCaneFarmGeometry.waterCells(source, direction);
        view.set(water.get(0), view.cell(
                FarmSiteWorldView.BlockKind.STANDALONE_WATER,
                FarmSiteWorldView.FluidKind.STANDALONE_WATER_SOURCE,
                false,
                false));
        for (int i = 1; i < water.size(); i++) {
            view.set(water.get(i), view.cell(
                    FarmSiteWorldView.BlockKind.OTHER,
                    FarmSiteWorldView.FluidKind.FLOWING_WATER,
                    false,
                    false));
        }
    }

    private static FakeWorld flowingSite() {
        FakeWorld view = new FakeWorld();
        prepareNorthSite(view);
        installFlow(view, SOURCE, Direction.NORTH);
        return view;
    }

    private static final class FakeWorld implements FarmSiteWorldView {
        private final Map<BlockPos, CellObservation> cells = new HashMap<>();
        private WorldObservation worldObservation = new WorldObservation(false, true, true, false);

        @Override
        public void assertServerThread() {
        }

        @Override
        public CellObservation observe(BlockPos position) {
            return cells.getOrDefault(position, cell(BlockKind.AIR, false, true));
        }

        @Override
        public WorldObservation observeWorld(BlockPos center) {
            return worldObservation;
        }

        private void set(BlockPos position, CellObservation facts) {
            cells.put(position.immutable(), facts);
        }

        private CellObservation cell(BlockKind kind, boolean solidTop, boolean replaceable) {
            String fingerprint = switch (kind) {
                case AIR -> "minecraft:air|air";
                case DIRT -> "minecraft:dirt|dirt";
                case GRASS_BLOCK -> "minecraft:grass_block|grass_block";
                case SAND -> "minecraft:sand|sand";
                case STONE -> "minecraft:stone|stone";
                case STANDALONE_WATER -> "minecraft:water|water";
                case CROP -> "minecraft:sugar_cane|age=0";
                default -> "minecraft:other|other";
            };
            FluidKind fluid = kind == BlockKind.STANDALONE_WATER
                    ? FluidKind.STANDALONE_WATER_SOURCE
                    : FluidKind.NONE;
            return cell(kind, fluid, replaceable, solidTop, fingerprint);
        }

        private CellObservation caneCell(net.minecraft.world.level.block.state.BlockState state) {
            CellObservation template = cell(BlockKind.OTHER, FluidKind.NONE, false, false,
                    FarmSiteWorldView.caneActionFingerprint(state));
            return new CellObservation(
                    template.loaded(), template.inBuildHeight(), template.withinWorldBorder(),
                    template.blockKind(), template.fluidKind(), template.replaceable(),
                    template.collisionEmpty(), template.recognizedCrop(), template.blockEntity(),
                    template.fallingHazard(), template.unbreakable(), template.solidTopSupport(),
                    template.nonWaterloggable(), template.playerProtected(),
                    template.warmEnoughToRain(), template.blockLight(),
                    template.stateFingerprint(), FarmSiteWorldView.canePlanningToolRequirement(state));
        }
        private CellObservation protectedDirt() {
            return new CellObservation(
                    true, true, true,
                    BlockKind.DIRT, FluidKind.NONE,
                    false, false, false,
                    false, false, false,
                    true, true,
                    true, true,
                    15, "minecraft:dirt|protected-fixture");
        }

        private CellObservation cell(
                BlockKind kind,
                FluidKind fluid,
                boolean replaceable,
                boolean solidTop) {
            return cell(kind, fluid, replaceable, solidTop,
                    "minecraft:" + kind.name().toLowerCase(java.util.Locale.ROOT) + "|fixture");
        }

        private CellObservation cell(
                BlockKind kind,
                FluidKind fluid,
                boolean replaceable,
                boolean solidTop,
                String fingerprint) {
            return new CellObservation(
                    true,
                    true,
                    true,
                    kind,
                    fluid,
                    replaceable,
                    kind == BlockKind.AIR || kind == BlockKind.CROP,
                    kind == BlockKind.CROP,
                    false,
                    kind == BlockKind.SAND,
                    false,
                    solidTop,
                    true,
                    false,
                    true,
                    15,
                    fingerprint);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
