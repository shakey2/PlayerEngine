package com.player2.playerengine.tasks.farming;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Frozen, deterministic footprint geometry for an eight-cell sugar-cane trench. */
public final class SugarCaneFarmGeometry {
    public static final int TRENCH_LENGTH = 8;
    public static final int PLANTING_POSITION_COUNT = 18;
    public static final int SCAN_LENGTH = 10;
    public static final int SCAN_WIDTH = 3;
    public static final int SCAN_HEIGHT = 5;
    public static final int SCAN_CELL_COUNT = SCAN_LENGTH * SCAN_WIDTH * SCAN_HEIGHT;

    private SugarCaneFarmGeometry() {
    }

    /** The sole source and seven downstream trench cells, in source-to-far-end order. */
    public static List<BlockPos> waterCells(BlockPos source, Direction direction) {
        requireHorizontal(direction);
        ArrayList<BlockPos> cells = new ArrayList<>(TRENCH_LENGTH);
        for (int i = 0; i < TRENCH_LENGTH; i++) {
            cells.add(offset(source, direction, i));
        }
        return List.copyOf(cells);
    }

    /** Eighteen soil supports, ordered as each pair of sides followed by the two end caps. */
    public static List<BlockPos> supportCells(BlockPos source, Direction direction) {
        requireHorizontal(direction);
        Direction perpendicular = direction.getClockWise();
        ArrayList<BlockPos> cells = new ArrayList<>(PLANTING_POSITION_COUNT);
        for (int i = 0; i < TRENCH_LENGTH; i++) {
            BlockPos along = offset(source, direction, i);
            cells.add(along.relative(perpendicular).immutable());
            cells.add(along.relative(perpendicular.getOpposite()).immutable());
        }
        cells.add(source.relative(direction.getOpposite()).immutable());
        cells.add(offset(source, direction, TRENCH_LENGTH).immutable());
        return List.copyOf(cells);
    }

    /** Cane bases are the air cells directly above each of the eighteen soil supports. */
    public static List<BlockPos> baseCells(BlockPos source, Direction direction) {
        return supportCells(source, direction).stream().map(BlockPos::above).toList();
    }

    /** Three vertical cells occupied by a cane from its base through two upper growth blocks. */
    public static List<BlockPos> verticalClearance(BlockPos source, Direction direction) {
        ArrayList<BlockPos> cells = new ArrayList<>(PLANTING_POSITION_COUNT * 3);
        for (BlockPos base : baseCells(source, direction)) {
            cells.add(base);
            cells.add(base.above());
            cells.add(base.above(2));
        }
        return List.copyOf(cells);
    }

    /**
     * Horizontal structural protection is the trench plus each cane support column. The query
     * deliberately ignores Y so protection survives upper growth and arbitrary block height.
     */
    public static List<BlockPos> protectedColumns(BlockPos source, Direction direction) {
        ArrayList<BlockPos> positions = new ArrayList<>(
                TRENCH_LENGTH * 2 + PLANTING_POSITION_COUNT * 5);
        for (BlockPos water : waterCells(source, direction)) {
            positions.add(water);
            positions.add(water.below().immutable());
        }
        for (BlockPos support : supportCells(source, direction)) {
            positions.add(support.below().immutable()); // Required stable footing for sand supports/caps.
            positions.add(support);
            positions.add(support.above());
            positions.add(support.above(2));
            positions.add(support.above(3));
        }
        return List.copyOf(positions);
    }

    public static boolean containsProtectedColumn(
            BlockPos source,
            Direction direction,
            BlockPos position) {
        Objects.requireNonNull(position, "position");
        for (BlockPos protectedCell : protectedColumns(source, direction)) {
            if (protectedCell.getX() == position.getX()
                    && protectedCell.getZ() == position.getZ()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Bounded inspection prism: ten positions along the channel including both caps, three
     * positions across channel and cane rows, and Y-1 through Y+3 (150 cells total).
     */
    public static List<BlockPos> scanEnvelope(BlockPos source, Direction direction) {
        requireHorizontal(direction);
        Direction perpendicular = direction.getClockWise();
        ArrayList<BlockPos> cells = new ArrayList<>(SCAN_CELL_COUNT);
        for (int dy = -1; dy <= 3; dy++) {
            for (int along = -1; along <= TRENCH_LENGTH; along++) {
                for (int across = -1; across <= 1; across++) {
                    cells.add(offset(source, direction, along)
                            .relative(perpendicular, across)
                            .above(dy)
                            .immutable());
                }
            }
        }
        return List.copyOf(cells);
    }

    private static BlockPos offset(BlockPos source, Direction direction, int distance) {
        Objects.requireNonNull(source, "source");
        return source.relative(direction, distance).immutable();
    }

    private static void requireHorizontal(Direction direction) {
        Objects.requireNonNull(direction, "direction");
        if (direction != Direction.NORTH && direction != Direction.EAST
                && direction != Direction.SOUTH && direction != Direction.WEST) {
            throw new IllegalArgumentException("sugar-cane trench direction must be horizontal");
        }
    }

}
