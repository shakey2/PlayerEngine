package com.player2.playerengine.commands;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

/** Pure deterministic checks for near state, budgets, advisory memory, and prospect leases. */
public final class BlockScannerStateSelfTest {
    private BlockScannerStateSelfTest() {
    }

    public static void run() {
        geometryAndClassification();
        overlapDifferenceSets();
        schedulerBounds();
        advisoryCapsAndOrdering();
        unchangedNearFastPath();
        directAdvisoryIndexAndEviction();
        knowledgeRevision();
        prospectFencesAndCursor();
        exactReceiptLatch();
        twoStateIsolation();
    }

    private static void geometryAndClassification() {
        BlockScannerState state = new BlockScannerState("geometry-owner");
        Object world = new Object();
        BlockScannerState.WindowDelta initial = state.updateNearWindow(
                1L, world, "minecraft:overworld", 0, 64, 0);
        require(initial.rebuilt() && !initial.farRebuild(), "first window is a rebuild, not a far teleport");
        require(initial.cellCount() == BlockScannerState.NEAR_CELL_COUNT,
                "stationary near window has exactly 4,624 cells");
        require(initial.entering().size() == BlockScannerState.NEAR_CELL_COUNT,
                "first window queues every cell once");
        require(state.classification(initial.entering().get(0)).state()
                        == BlockScannerState.CellState.UNKNOWN,
                "entering cells begin UNKNOWN");

        BlockScannerState.WindowDelta oneCell = state.updateNearWindow(
                1L, world, "minecraft:overworld", 1, 64, 0);
        require(oneCell.entering().size() == 16 * 17
                        && oneCell.exiting().size() == 16 * 17,
                "one-cell movement reuses overlap and changes one x face");
        require(state.nearCellCount() == BlockScannerState.NEAR_CELL_COUNT,
                "overlap retains the exact window size");

        BlockScannerState retainedState = new BlockScannerState("retained-owner");
        Object retainedWorld = new Object();
        retainedState.updateNearWindow(1L, retainedWorld, "minecraft:overworld", 0, 64, 0);
        long retained = BlockPos.asLong(0, 64, 0);
        retainedState.classifyNear(retained, BlockScannerState.CellClassification.block(Blocks.STONE), 1L);
        BlockScannerState.WindowDelta retainedMove = retainedState.updateNearWindow(
                1L, retainedWorld, "minecraft:overworld", 1, 64, 0);
        require(retainedMove.entering().size() == 16 * 17
                        && retainedMove.exiting().size() == 16 * 17
                        && retainedState.classification(retained).block() == Blocks.STONE,
                "overlap slabs retain classifications while changing one exact face");
        require(isStrictlySorted(retainedMove.entering()) && isStrictlySorted(retainedMove.exiting()),
                "overlap delta ordering remains deterministic");

        long negative = BlockPos.asLong(-7, 56, -8);
        require(state.containsNearPosition(negative), "negative coordinates remain packable in the window");
        require(state.classifyNear(
                        negative,
                        BlockScannerState.CellClassification.block(Blocks.STONE),
                        10L),
                "a retained cell accepts one block classification");
        require(state.classification(negative).state() == BlockScannerState.CellState.BLOCK
                        && state.knownPositions(Blocks.STONE).contains(negative),
                "BLOCK classification updates the inverse index");
        state.classifyNear(negative, BlockScannerState.CellClassification.air(), 11L);
        require(state.classification(negative).state() == BlockScannerState.CellState.AIR
                        && !state.knownPositions(Blocks.STONE).contains(negative),
                "AIR is distinct from UNKNOWN and removes the inverse entry");
        state.markUnknown(negative);
        require(state.classification(negative).state() == BlockScannerState.CellState.UNKNOWN,
                "unknown coverage is retained rather than treated as AIR");

        BlockScannerState clipped = new BlockScannerState("clipped-owner");
        BlockScannerState.WindowDelta clippedDelta = clipped.updateNearWindow(
                1L, world, "minecraft:overworld", 0, 0, 0, 0, 384);
        require(clippedDelta.cellCount() == 8 * 17 * 17,
                "near geometry clips at the dimension build limit");
        BlockScannerState.WindowDelta far = state.updateNearWindow(
                2L, new Object(), "minecraft:the_nether", 100, 64, 100);
        require(far.rebuilt() && far.farRebuild()
                        && far.entering().size() == BlockScannerState.NEAR_CELL_COUNT,
                "world/epoch/far changes rebuild and invalidate the prior window");

        BlockScannerState farState = new BlockScannerState("far-owner");
        Object farWorld = new Object();
        farState.updateNearWindow(1L, farWorld, "minecraft:overworld", 0, 64, 0);
        farState.recordAdvisory(
                Blocks.STONE, BlockPos.asLong(0, 64, 0),
                BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED, 1L, 1L);
        BlockScannerState.ProspectLease farLease = farState.requestOrRefreshProspect(
                null, 1L, List.of("minecraft:stone"), 1L, 0L, 1);
        farState.blacklist(BlockPos.asLong(0, 64, 0));
        // The scanner counts its epoch up for a far move.
        farState.updateNearWindow(2L, farWorld, "minecraft:overworld", 100, 64, 100);
        require(farState.advisoryPositions(Blocks.STONE, false).equals(List.of(BlockPos.asLong(0, 64, 0)))
                        && farState.advisoryEntries(false).size() == 1,
                "a teleport in the same world keeps the blocks she knows, and gives unreachable ones another chance");
        require(farLease.status() == BlockScannerState.ProspectTerminal.CANCELLED,
                "a same-world far rebuild cancels prospect authority");
        farState.updateNearWindow(3L, farWorld, "minecraft:the_nether", 100, 64, 100);
        require(farState.advisorySize() == 0, "another dimension purges advisory history");
    }

    private static void overlapDifferenceSets() {
        BlockScannerState diagonal = new BlockScannerState("diagonal-owner");
        Object world = new Object();
        diagonal.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        long retainedStone = BlockPos.asLong(0, 64, 0);
        long retainedDirt = BlockPos.asLong(8, 70, 5);
        diagonal.classifyNear(
                retainedStone, BlockScannerState.CellClassification.block(Blocks.STONE), 1L);
        diagonal.classifyNear(
                retainedDirt, BlockScannerState.CellClassification.block(Blocks.DIRT), 1L);
        BlockScannerState.WindowBounds oldBounds = diagonal.nearBounds();
        BlockScannerState.WindowDelta moved = diagonal.updateNearWindow(
                1L, world, "minecraft:overworld", 2, 65, -3);
        assertExactDifference(oldBounds, diagonal.nearBounds(), moved, "simultaneous multi-axis overlap");
        require(!moved.rebuilt()
                        && diagonal.classification(retainedStone).block() == Blocks.STONE
                        && diagonal.classification(retainedDirt).block() == Blocks.DIRT,
                "multi-axis overlap retains classifications in the shared volume");

        BlockScannerState clipped = new BlockScannerState("clipped-overlap-owner");
        clipped.updateNearWindow(1L, world, "minecraft:overworld", 0, 0, 0, 0, 10);
        long clippedStone = BlockPos.asLong(0, 0, 0);
        long clippedDirt = BlockPos.asLong(0, 7, 0);
        clipped.classifyNear(
                clippedStone, BlockScannerState.CellClassification.block(Blocks.STONE), 1L);
        clipped.classifyNear(
                clippedDirt, BlockScannerState.CellClassification.block(Blocks.DIRT), 1L);
        BlockScannerState.WindowBounds clippedOld = clipped.nearBounds();
        BlockScannerState.WindowDelta clippedMove = clipped.updateNearWindow(
                1L, world, "minecraft:overworld", 1, 1, 1, 0, 10);
        assertExactDifference(
                clippedOld, clipped.nearBounds(), clippedMove, "build-height-clipped overlap");
        require(!clippedMove.rebuilt()
                        && clipped.classification(clippedStone).block() == Blocks.STONE
                        && clipped.classification(clippedDirt).block() == Blocks.DIRT,
                "build-height clipping retains classifications in the shared volume");
    }

    private static void assertExactDifference(
            BlockScannerState.WindowBounds oldBounds,
            BlockScannerState.WindowBounds newBounds,
            BlockScannerState.WindowDelta delta,
            String description) {
        Set<Long> expectedEntering = new HashSet<>(newBounds.positions());
        expectedEntering.removeAll(oldBounds.positions());
        Set<Long> expectedExiting = new HashSet<>(oldBounds.positions());
        expectedExiting.removeAll(newBounds.positions());
        Set<Long> actualEntering = new HashSet<>(delta.entering());
        Set<Long> actualExiting = new HashSet<>(delta.exiting());
        require(actualEntering.equals(expectedEntering)
                        && actualExiting.equals(expectedExiting)
                        && actualEntering.size() == delta.entering().size()
                        && actualExiting.size() == delta.exiting().size(),
                description + " emits the exact entering/exiting sets without duplicates");
    }

    private static void schedulerBounds() {
        int[] demands = {0, 1, 63, 64, 128, 232, 512, 4_096};
        BlockScannerState state = new BlockScannerState("scheduler-owner");
        for (int prospect : demands) {
            for (int priority : demands) {
                for (int reconciliation : demands) {
                    BlockScannerState.WorkBudget budget = state.allocateBudget(
                            prospect,
                            priority,
                            reconciliation,
                            99,
                            true);
                    require(budget.totalCellReads() <= BlockScannerState.SCANNER_CELL_READ_HARD_CAP,
                            "every scheduler combination obeys the shared 512 cap");
                    require(budget.prospectCellReads() <= BlockScannerState.PROSPECT_CELL_READ_MAX,
                            "prospect cell demand is capped at 128");
                    require(budget.prospectSectionProbes()
                                    <= BlockScannerState.PROSPECT_SECTION_PROBE_MAX,
                            "section probes are capped at four");
                    if (reconciliation >= BlockScannerState.NEAR_RECONCILE_FLOOR) {
                        require(budget.nearReconciliationReads()
                                        >= BlockScannerState.NEAR_RECONCILE_FLOOR,
                                "demanded reconciliation keeps its 64-read floor");
                    }
                }
            }
        }
        BlockScannerState.WorkBudget idle = state.allocateBudget(4_096, 4_096, 4_096, 4_096, false);
        require(idle.prospectCellReads() == 0 && idle.prospectSectionProbes() == 0,
                "idle prospecting performs no prospect work");

        require((BlockScannerState.NEAR_CELL_COUNT + 231) / 232 == 20,
                "232-read reconciliation converges in 20 ticks");
        require((BlockScannerState.NEAR_CELL_COUNT + 63) / 64 == 73,
                "64-read priority pressure converges in 73 readable ticks");

        BlockScannerState.WorkBudget quiescent = state.allocateBudget(128, 0, 4_624, 4, true);
        require(quiescent.nearReconciliationReads() == 232,
                "quiescent rolling reconciliation stops at its 232 target");
        BlockScannerState.WorkBudget workConserving = state.allocateBudget(0, 400, 4_624, 0, true);
        require(workConserving.nearPriorityReads() == 400,
                "unused prospect allowance returns to eligible near priority work");
        BlockScannerState.WorkBudget pressured = state.allocateBudget(128, 4_096, 4_624, 4, true);
        require(pressured.prospectCellReads() == 128
                        && pressured.nearPriorityReads() == 320
                        && pressured.nearReconciliationReads() == 64,
                "prospect-first scheduling still preserves the reconciliation floor");

        state.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        long oneRead = BlockPos.asLong(0, 64, 0);
        state.beginTick();
        require(state.recordNearCellRead(oneRead) && !state.recordNearCellRead(oneRead),
                "one packed cell cannot be read twice in one scanner tick");
        require(state.recordProspectSectionProbes(20) == 4,
                "actual section probes are capped per tick");
        require(state.recordProspectCellReads(200) == 128,
                "actual prospect reads are capped per tick");
        require(state.recordNearCellReads(400) == 383,
                "near reads consume only the remaining shared budget");
        require(state.metrics().totalCellReads() == 512,
                "actual counters obey the shared hard cap");
    }

    private static void advisoryCapsAndOrdering() {
        BlockScannerState state = new BlockScannerState("memory-owner");
        state.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        for (int i = 0; i < 45; i++) {
            state.recordAdvisory(
                    "minecraft:stone",
                    BlockPos.asLong(i, 64, 0),
                    BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED,
                    i,
                    1L);
        }
        require(state.advisoryPositions("minecraft:stone", true).size()
                        == BlockScannerState.ADVISORY_PER_BLOCK_CAP,
                "advisory memory keeps at most 40 positions per block");
        long duplicate = BlockPos.asLong(44, 64, 0);
        state.recordAdvisory(
                "minecraft:stone",
                duplicate,
                BlockScannerState.AdvisoryOrigin.OWN_MUTATION,
                100L,
                1L);
        require(state.advisoryPositions("minecraft:stone", true).size()
                        == BlockScannerState.ADVISORY_PER_BLOCK_CAP,
                "provenance updates deduplicate by position");
        BlockScannerState.AdvisoryMetrics promotionMetrics = state.advisoryMetricsSnapshot();
        require(promotionMetrics.nearPromotions() == 45L
                        && promotionMetrics.nearEvictions() == 5L
                        && promotionMetrics.ownMutationPromotions() == 1L,
                "aggregate advisory evidence retains promotions and evictions by provenance");
        state.blacklist(duplicate);
        require(!state.advisoryPositions("minecraft:stone", false).contains(duplicate),
                "blacklisted advisory positions are omitted from actionable views");
        List<Long> ordered = state.advisoryPositions("minecraft:stone", true);
        for (int i = 1; i < ordered.size(); i++) {
            require(ordered.get(i - 1) < ordered.get(i), "advisory output order is stable packed order");
        }

        for (int block = 0; block < 210; block++) {
            for (int offset = 0; offset < BlockScannerState.ADVISORY_PER_BLOCK_CAP; offset++) {
                state.recordAdvisory(
                        "block-" + block,
                        BlockPos.asLong(block * 40 + offset, 128, 0),
                        BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                        block * 40L + offset,
                        1L);
            }
        }
        require(state.advisorySize() == BlockScannerState.ADVISORY_AGGREGATE_CAP,
                "aggregate advisory memory is capped at 8,192 entries");

        BlockScannerState denseNear = new BlockScannerState("dense-near-owner");
        denseNear.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        List<Long> densePositions = denseNear.retainedNearPositions();
        for (int i = 0; i < 45; i++) {
            denseNear.classifyNear(
                    densePositions.get(i),
                    BlockScannerState.CellClassification.block(Blocks.STONE),
                    i);
        }
        require(denseNear.knownPositions(Blocks.STONE).size() == 45
                        && denseNear.advisoryPositions(Blocks.STONE, true).size()
                                == BlockScannerState.ADVISORY_PER_BLOCK_CAP,
                "exact near truth remains complete while advisory metadata obeys its per-block cap");
    }

    private static void unchangedNearFastPath() {
        BlockScannerState state = new BlockScannerState("dense-production-owner");
        state.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        List<Long> positions = state.retainedNearPositions().subList(0, 45);
        for (int i = 0; i < positions.size(); i++) {
            state.classifyNear(
                    positions.get(i),
                    BlockScannerState.CellClassification.block(Blocks.STONE),
                    BlockScannerState.Priority.ENTERING,
                    BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED,
                    i);
        }
        List<BlockScannerState.AdvisoryEntry> beforeEntries = state.advisoryEntries(true);
        BlockScannerState.AdvisoryMetrics beforeMetrics = state.advisoryMetricsSnapshot();
        long beforeRevision = state.knowledgeRevision();
        for (int i = 0; i < positions.size(); i++) {
            state.enqueuePriority(positions.get(i), BlockScannerState.Priority.DIRTY);
            state.classifyNear(
                    positions.get(i),
                    BlockScannerState.CellClassification.block(Blocks.STONE),
                    BlockScannerState.Priority.DIRTY,
                    BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED,
                    10_000L + i);
        }
        require(state.advisoryEntries(true).equals(beforeEntries)
                        && state.advisoryMetricsSnapshot().equals(beforeMetrics)
                        && state.knowledgeRevision() == beforeRevision
                        && state.advisoryPositions(Blocks.STONE, true).size()
                                == BlockScannerState.ADVISORY_PER_BLOCK_CAP,
                "unchanged dense near reconciliation performs no advisory churn or revision change");
    }

    private static void directAdvisoryIndexAndEviction() {
        BlockScannerState state = new BlockScannerState("advisory-index-owner");
        Object world = new Object();
        state.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        long replaced = BlockPos.asLong(100, 64, 100);
        state.recordAdvisory("alpha", replaced, BlockScannerState.AdvisoryOrigin.OWN_MUTATION, 1L, 1L);
        state.recordAdvisory("beta", replaced, BlockScannerState.AdvisoryOrigin.OWN_MUTATION, 2L, 1L);
        require(!state.advisoryPositions("alpha", true).contains(replaced)
                        && state.advisoryPositions("beta", true).equals(List.of(replaced)),
                "block replacement updates the direct advisory position index");
        require(state.removeAdvisory(replaced)
                        && state.advisoryPositions("beta", true).isEmpty(),
                "advisory removal removes the indexed position");

        BlockScannerState epochState = new BlockScannerState("epoch-index-owner");
        Object firstWorld = new Object();
        epochState.updateNearWindow(1L, firstWorld, "minecraft:overworld", 0, 64, 0);
        long oldEpochPosition = BlockPos.asLong(1, 64, 1);
        epochState.recordAdvisory(
                "old-epoch", oldEpochPosition, BlockScannerState.AdvisoryOrigin.OWN_MUTATION, 1L, 1L);
        epochState.updateNearWindow(2L, new Object(), "minecraft:the_nether", 0, 64, 0);
        require(epochState.advisorySize() == 0
                        && epochState.advisoryPositions("old-epoch", true).isEmpty(),
                "epoch replacement clears every direct advisory index");

        List<Long> current = state.retainedNearPositions().subList(0, 20);
        for (int i = 0; i < current.size(); i++) {
            state.classifyNear(
                    current.get(i),
                    BlockScannerState.CellClassification.block(Blocks.DIRT),
                    i);
        }
        for (int i = 0; i < 20; i++) {
            state.recordAdvisory(
                    Blocks.DIRT,
                    BlockPos.asLong(1_000 + i, 64, 1_000),
                    BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                    i < 2 ? 500L : 600L + i,
                    1L);
        }
        long addedStale = BlockPos.asLong(2_000, 64, 2_000);
        long perBlockVisitsBefore = state.perBlockEvictionCandidateVisitsForSelfTest();
        state.recordAdvisory(
                Blocks.DIRT, addedStale, BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED, 10_000L, 1L);
        long perBlockVisitDelta = state.perBlockEvictionCandidateVisitsForSelfTest()
                - perBlockVisitsBefore;
        require(state.advisoryPositions(Blocks.DIRT, true).size()
                        == BlockScannerState.ADVISORY_PER_BLOCK_CAP
                        && state.knownPositions(Blocks.DIRT).containsAll(current)
                        && !state.advisoryPositions(Blocks.DIRT, true).contains(BlockPos.asLong(1_000, 64, 1_000))
                        && state.advisoryPositions(Blocks.DIRT, true).contains(BlockPos.asLong(1_001, 64, 1_000))
                        && perBlockVisitDelta == BlockScannerState.ADVISORY_PER_BLOCK_CAP + 1,
                "per-block eviction prefers stale entries, oldest tick/tie position, and examines only 41 candidates");

        BlockScannerState aggregate = new BlockScannerState("aggregate-index-owner");
        aggregate.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        long currentPosition = BlockPos.asLong(0, 64, 0);
        aggregate.classifyNear(
                currentPosition,
                BlockScannerState.CellClassification.block(Blocks.STONE),
                1L);
        for (int i = 0; i < BlockScannerState.ADVISORY_PER_BLOCK_CAP - 1; i++) {
            aggregate.recordAdvisory(
                    Blocks.STONE,
                    BlockPos.asLong(1_000 + i, 64, 1_000),
                    BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                    500L + i,
                    1L);
        }
        long aggregateOtherEntries = BlockScannerState.ADVISORY_AGGREGATE_CAP
                - BlockScannerState.ADVISORY_PER_BLOCK_CAP;
        for (int i = 0; i < aggregateOtherEntries; i++) {
            long packed = i == 0
                    ? BlockPos.asLong(10_000, 64, 10_000)
                    : i == 1
                            ? BlockPos.asLong(10_001, 64, 10_000)
                            : BlockPos.asLong(20_000 + i, 64, 20_000);
            aggregate.recordAdvisory(
                    "stale-" + i,
                    packed,
                    BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                    i < 2 ? 7L : 10_000L + i,
                    1L);
        }
        long largePerBlockVisitsBefore = aggregate.perBlockEvictionCandidateVisitsForSelfTest();
        long largePerBlockSelectionsBefore = aggregate.aggregateEvictionSelectionsForSelfTest();
        aggregate.recordAdvisory(
                Blocks.STONE,
                BlockPos.asLong(2_000, 64, 2_000),
                BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                100_000L,
                1L);
        long largePerBlockVisitDelta = aggregate.perBlockEvictionCandidateVisitsForSelfTest()
                - largePerBlockVisitsBefore;
        long aggregateSelectionsBefore = aggregate.aggregateEvictionSelectionsForSelfTest();
        aggregate.recordAdvisory(
                "new-entry",
                BlockPos.asLong(30_000, 64, 30_000),
                BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                100_000L,
                1L);
        long aggregateSelectionDelta = aggregate.aggregateEvictionSelectionsForSelfTest()
                - aggregateSelectionsBefore;
        long advisoryVisitsBefore = aggregate.advisoryIndexVisitsForSelfTest();
        List<Long> aggregateStonePositions = aggregate.advisoryPositions(Blocks.STONE, true);
        long advisoryVisitDelta = aggregate.advisoryIndexVisitsForSelfTest() - advisoryVisitsBefore;
        require(aggregate.advisorySize() == BlockScannerState.ADVISORY_AGGREGATE_CAP
                        && aggregate.knownPositions(Blocks.STONE).contains(currentPosition)
                        && aggregateStonePositions.size() == BlockScannerState.ADVISORY_PER_BLOCK_CAP
                        && aggregateStonePositions.contains(currentPosition)
                        && !aggregateStonePositions.contains(BlockPos.asLong(1_000, 64, 1_000))
                        && aggregateStonePositions.contains(BlockPos.asLong(1_001, 64, 1_000))
                        && aggregate.advisoryPositions("stale-0", true).isEmpty()
                        && aggregate.advisoryPositions("stale-1", true)
                                .contains(BlockPos.asLong(10_001, 64, 10_000))
                        && largePerBlockVisitDelta == BlockScannerState.ADVISORY_PER_BLOCK_CAP + 1
                        && largePerBlockSelectionsBefore == aggregateSelectionsBefore
                        && aggregateSelectionDelta == 1L
                        && advisoryVisitDelta == BlockScannerState.ADVISORY_PER_BLOCK_CAP,
                "large aggregate state still bounds per-block eviction at 41, then picks the exact aggregate victim with one ordered selection; block queries visit only 40 indexed positions");
    }

    private static void knowledgeRevision() {
        BlockScannerState state = new BlockScannerState("revision-owner");
        Object world = new Object();
        state.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        long position = BlockPos.asLong(0, 64, 0);
        long afterWindow = state.knowledgeRevision();
        state.classifyNear(position, BlockScannerState.CellClassification.block(Blocks.STONE), 1L);
        long afterStone = state.knowledgeRevision();
        require(afterStone > afterWindow, "known block membership advances knowledge revision");
        state.classifyNear(
                position,
                BlockScannerState.CellClassification.block(Blocks.STONE),
                BlockScannerState.Priority.DIRTY,
                BlockScannerState.AdvisoryOrigin.NEAR_OBSERVED,
                2L);
        require(state.knowledgeRevision() == afterStone,
                "unchanged near classification leaves knowledge revision stable");
        state.classifyNear(position, BlockScannerState.CellClassification.block(Blocks.DIRT), 3L);
        long afterIdentity = state.knowledgeRevision();
        require(afterIdentity > afterStone
                        && !state.knownPositions(Blocks.STONE).contains(position)
                        && state.knownPositions(Blocks.DIRT).contains(position),
                "known block identity change advances revision");
        state.classifyNear(position, BlockScannerState.CellClassification.air(), 4L);
        require(state.knowledgeRevision() > afterIdentity
                        && state.knownPositions(Blocks.DIRT).isEmpty()
                        && state.advisoryPositions(Blocks.DIRT, true).isEmpty(),
                "known and advisory removal advances revision");
        long stable = state.knowledgeRevision();
        state.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        require(state.knowledgeRevision() == stable,
                "unchanged window reconciliation leaves knowledge revision stable");
    }

    private static void prospectFencesAndCursor() {
        Object owner = new Object();
        Object world = new Object();
        BlockScannerState state = new BlockScannerState(owner);
        state.updateNearWindow(7L, world, "minecraft:overworld", 0, 64, 0);
        BlockScannerState.ProspectLease lease = state.requestOrRefreshProspect(
                null,
                12L,
                List.of("minecraft:dirt", "minecraft:stone", "minecraft:dirt"),
                10L,
                33L,
                2);
        require(lease != null && lease.targetKeys().equals(List.of("minecraft:dirt", "minecraft:stone")),
                "target identity is sorted and deduplicated canonically");
        require(lease.deadlineTick() == 10L + BlockScannerState.PROSPECT_ABSOLUTE_TICK_CAP,
                "prospect deadline is absolute and fixed at creation");
        long requestId = lease.requestId();
        long deadline = lease.deadlineTick();
        BlockScannerState.ProspectLease heartbeat = state.requestOrRefreshProspect(
                lease,
                12L,
                List.of("minecraft:stone", "minecraft:dirt"),
                11L,
                34L,
                2);
        require(heartbeat == lease && heartbeat.requestId() == requestId
                        && heartbeat.deadlineTick() == deadline
                        && heartbeat.lastRefreshTick() == 11L,
                "heartbeat refreshes liveness but never extends the deadline");
        require(heartbeat.currentColumn() == 33L,
                "admitting a later occupied column preserves insertion-order traversal");

        for (int i = 0; i < BlockScannerState.PROSPECT_COLUMN_CAP - 2; i++) {
            require(state.admitProspectColumn(lease, 1_000L + i, 2),
                    "personally occupied columns admit while below the cap");
        }
        require(lease.columnCount() == BlockScannerState.PROSPECT_COLUMN_CAP,
                "a request retains at most 64 columns");
        require(!state.admitProspectColumn(lease, 9_999L, 2),
                "the 65th column is rejected without eviction/re-admission");

        BlockScannerState cursorState = new BlockScannerState("cursor-owner");
        cursorState.updateNearWindow(7L, new Object(), "minecraft:overworld", 0, 64, 0);
        BlockScannerState.ProspectLease cursorLease = cursorState.requestOrRefreshProspect(
                null, 4L, List.of("minecraft:stone"), 0L, 77L, 2);
        BlockScannerState.ProspectCursor first = cursorState.nextProspectCursor(cursorLease, 0L).orElseThrow();
        require(first.sectionIndex() == 0 && first.cellIndex() == 0,
                "prospect traversal starts at the bottom section and cell zero");
        for (int i = 0; i < 4_096; i++) {
            require(cursorState.advanceProspectCursor(cursorLease), "cell cursor advances exactly once");
        }
        BlockScannerState.ProspectCursor second = cursorState.nextProspectCursor(cursorLease, 1L).orElseThrow();
        require(second.sectionIndex() == 1 && second.cellIndex() == 0,
                "a section advances only after its 4,096 cells");

        require(!state.publishProspect(
                        lease,
                        lease.requestId(),
                        owner,
                        7L,
                        12L,
                        lease.targetKeys(),
                        new Object(),
                        11L,
                        "minecraft:stone",
                        BlockPos.asLong(3, 64, 3)),
                "wrong opaque handle cannot publish prospect evidence");
        require(!state.publishProspect(
                        lease,
                        lease.requestId(),
                        owner,
                        7L,
                        12L,
                        List.of("minecraft:stone"),
                        lease.handle(),
                        11L,
                        "minecraft:stone",
                        BlockPos.asLong(3, 64, 3)),
                "a target digest/list mismatch cannot publish on a matching-looking request");
        require(state.publishProspect(
                        lease,
                        owner,
                        7L,
                        12L,
                        lease.targetKeys(),
                        lease.handle(),
                        11L,
                        "minecraft:stone",
                        BlockPos.asLong(3, 64, 3)),
                "all prospect fences admit a matching publication");

        BlockScannerState terminalState = new BlockScannerState("terminal-owner");
        terminalState.updateNearWindow(1L, new Object(), "minecraft:overworld", 0, 64, 0);
        BlockScannerState.ProspectLease terminal = terminalState.requestOrRefreshProspect(
                null, 3L, List.of("minecraft:stone"), 0L, 1L, 1);
        for (int i = 0; i < 4_096; i++) {
            terminalState.advanceProspectCursor(terminal);
        }
        require(terminalState.nextProspectCursor(terminal, 1L).isEmpty()
                        && terminal.status() == BlockScannerState.ProspectTerminal.ACTIVE,
                "a searched partial footprint remains admission-capable in the same episode");
        require(terminalState.requestOrRefreshProspect(
                        terminal, 3L, List.of("minecraft:stone"), 1L, 2L, 1) == terminal
                        && terminalState.nextProspectCursor(terminal, 1L).orElseThrow().columnKey() == 2L,
                "a later personally occupied column joins the same immutable request");
        terminalState.skipProspectSection(terminal);
        for (int i = 3; i <= BlockScannerState.PROSPECT_COLUMN_CAP; i++) {
            require(terminalState.admitProspectColumn(terminal, i, 0),
                    "the bounded footprint remains open through its 64th distinct column");
        }
        require(terminalState.nextProspectCursor(terminal, 2L).isEmpty()
                        && terminal.status() == BlockScannerState.ProspectTerminal.EXHAUSTED,
                "a fully searched capped footprint becomes terminal");
        require(terminalState.requestOrRefreshProspect(
                        terminal, 3L, List.of("minecraft:stone"), 2L, 1L, 1) == terminal,
                "a terminal request is not recreated in one logical episode");
        BlockScannerState.ProspectLease nextEpisode = terminalState.requestOrRefreshProspect(
                terminal, 4L, List.of("minecraft:stone"), 3L, 1L, 1);
        require(nextEpisode != terminal && nextEpisode.requestId() > terminal.requestId(),
                "a later logical episode receives a new request id");

        BlockScannerState.ProspectLease expired = terminalState.requestOrRefreshProspect(
                nextEpisode, 5L, List.of("minecraft:stone"), 4L, 2L, 1);
        require(expired != null, "a new episode can create a fresh lease");
        require(terminalState.nextProspectCursor(expired, expired.lastRefreshTick() + 2L).isEmpty()
                        && expired.status() == BlockScannerState.ProspectTerminal.EXPIRED,
                "missed heartbeat and deadline fences expire a lease defensively");
    }

    private static void twoStateIsolation() {
        Object world = new Object();
        BlockScannerState first = new BlockScannerState("first");
        BlockScannerState second = new BlockScannerState("second");
        first.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        second.updateNearWindow(1L, world, "minecraft:overworld", 0, 64, 0);
        BlockScannerState.ProspectLease firstLease = first.requestOrRefreshProspect(
                null, 1L, List.of("minecraft:stone"), 0L, 10L, 1);
        require(second.activeProspect() == null, "overlapping physical columns do not share requests");
        first.recordAdvisory(
                "minecraft:stone",
                BlockPos.asLong(0, 64, 0),
                BlockScannerState.AdvisoryOrigin.TARGET_PROSPECTED,
                1L,
                1L);
        require(second.advisorySize() == 0 && first.activeProspect() == firstLease,
                "advisory memory and leases remain scanner-instance private");
    }

    private static void exactReceiptLatch() {
        CompanionBlockObservationBridge.ExactReceiptLatch latch =
                new CompanionBlockObservationBridge.ExactReceiptLatch();
        require(!latch.claim(false) && !latch.published(),
                "failed or cancelled actions publish no exact mutation receipt");
        require(latch.claim(true) && latch.published(),
                "the first verified success owns one exact mutation receipt");
        require(!latch.claim(true),
                "repeated successful-condition polling cannot duplicate a receipt");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("BlockScanner state self-test failed: " + message);
        }
    }

    private static boolean isStrictlySorted(List<Long> values) {
        for (int i = 1; i < values.size(); i++) {
            if (values.get(i - 1) >= values.get(i)) return false;
        }
        return true;
    }
}
