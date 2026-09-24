package com.player2.playerengine.tasks.farming;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Pure rotation, uniqueness, cap, and scan-bound checks for the frozen cane footprint. */
public final class SugarCaneFarmGeometrySelfTest {
    private static final BlockPos SOURCE = new BlockPos(17, 64, -23);
    private static final List<Direction> DIRECTIONS = List.of(
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST);

    private SugarCaneFarmGeometrySelfTest() {
    }

    public static void runAll() {
        everyRotationHasTheFrozenFootprint();
        scanEnvelopeIsBoundedAndComplete();
        verticalProtectionCoversOnlyStructuralColumns();
        verticalDirectionsAreRejected();
    }

    private static void everyRotationHasTheFrozenFootprint() {
        for (Direction direction : DIRECTIONS) {
            List<BlockPos> water = SugarCaneFarmGeometry.waterCells(SOURCE, direction);
            List<BlockPos> supports = SugarCaneFarmGeometry.supportCells(SOURCE, direction);
            List<BlockPos> bases = SugarCaneFarmGeometry.baseCells(SOURCE, direction);
            require(water.size() == 8, direction + " water count");
            require(new HashSet<>(water).size() == 8, direction + " unique water cells");
            require(water.get(0).equals(SOURCE), direction + " source is first");
            require(water.get(7).equals(SOURCE.relative(direction, 7)), direction + " far end");
            require(supports.size() == 18, direction + " support count");
            require(new HashSet<>(supports).size() == 18, direction + " unique supports");
            require(bases.size() == 18, direction + " base count");
            require(new HashSet<>(bases).size() == 18, direction + " unique bases");
            require(bases.equals(supports.stream().map(BlockPos::above).toList()),
                    direction + " base positions above support");
            require(SugarCaneFarmGeometry.verticalClearance(SOURCE, direction).size() == 54,
                    direction + " three cells of clearance per base");
            require(supports.contains(SOURCE.relative(direction.getOpposite())),
                    direction + " source-end cap");
            require(supports.contains(SOURCE.relative(direction, 8)),
                    direction + " far-end cap");
            require(supports.stream().noneMatch(cell -> water.contains(cell)),
                    direction + " cane positions do not overlap trench");
            require(SugarCaneFarmGeometry.protectedColumns(SOURCE, direction).size() == 106,
                    direction + " complete structural projection");
            require(SugarCaneFarmGeometry.protectedColumns(SOURCE, direction)
                            .containsAll(supports.stream().map(BlockPos::below).toList()),
                    direction + " side and end-cap footings are protected");

            Direction side = direction.getClockWise();
            for (int end : new int[]{-1, 8}) {
                for (int across : new int[]{-1, 1}) {
                    BlockPos corner = SOURCE.relative(direction, end).relative(side, across);
                    require(!SugarCaneFarmGeometry.containsProtectedColumn(
                                    SOURCE, direction, corner),
                            direction + " corner excluded");
                }
            }
        }
    }

    private static void scanEnvelopeIsBoundedAndComplete() {
        for (Direction direction : DIRECTIONS) {
            List<BlockPos> envelope = SugarCaneFarmGeometry.scanEnvelope(SOURCE, direction);
            require(envelope.size() == 150, direction + " 10x3x5 envelope");
            require(envelope.size() == SugarCaneFarmGeometry.SCAN_CELL_COUNT,
                    direction + " declared envelope count");
            require(new HashSet<>(envelope).size() == 150, direction + " envelope unique");
            require(envelope.contains(SOURCE.below()), direction + " trench floor included");
            require(envelope.contains(SOURCE.relative(direction, 7).above(3)),
                    direction + " far cane headroom included");
            require(envelope.contains(SOURCE.relative(direction.getOpposite())),
                    direction + " source cap included");
            require(envelope.contains(SOURCE.relative(direction, 8)),
                    direction + " far cap included");
            require(envelope.equals(SugarCaneFarmGeometry.scanEnvelope(SOURCE, direction)),
                    direction + " stable deterministic order");
        }
    }

    private static void verticalProtectionCoversOnlyStructuralColumns() {
        Direction direction = Direction.NORTH;
        List<BlockPos> protection = SugarCaneFarmGeometry.protectedColumns(SOURCE, direction);
        Set<BlockPos> uniquePositions = new HashSet<>(protection);
        require(uniquePositions.size() == protection.size(), "projection has no duplicate positions");
        for (BlockPos position : protection) {
            require(SugarCaneFarmGeometry.containsProtectedColumn(SOURCE, direction,
                    position.atY(-40)), "protected column applies at lower Y");
            require(SugarCaneFarmGeometry.containsProtectedColumn(SOURCE, direction,
                    position.atY(300)), "protected column applies at upper Y");
        }
        BlockPos outside = SOURCE.offset(2, 0, 0);
        require(!SugarCaneFarmGeometry.containsProtectedColumn(SOURCE, direction, outside),
                "neighboring non-structural column excluded");
    }

    private static void verticalDirectionsAreRejected() {
        for (Direction direction : List.of(Direction.UP, Direction.DOWN)) {
            expectIllegal(() -> SugarCaneFarmGeometry.waterCells(SOURCE, direction));
            expectIllegal(() -> SugarCaneFarmGeometry.supportCells(SOURCE, direction));
            expectIllegal(() -> SugarCaneFarmGeometry.scanEnvelope(SOURCE, direction));
        }
    }

    private static void expectIllegal(Runnable action) {
        try {
            action.run();
            throw new AssertionError("vertical direction accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
