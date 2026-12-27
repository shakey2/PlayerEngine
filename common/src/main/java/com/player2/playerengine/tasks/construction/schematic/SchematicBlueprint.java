package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Immutable decoded schematic semantics; raw resources are never retained or reread by a task. */
public final class SchematicBlueprint {
    public static final Comparator<Point> CANONICAL_POINT_ORDER = Comparator
            .comparingInt(Point::y)
            .thenComparingInt(Point::z)
            .thenComparingInt(Point::x);

    private final Dimensions dimensions;
    private final Point navigationAnchor;
    private final List<Cell> cells;
    private final List<Point> requiredAirCells;
    private final List<Point> actionClearanceCells;
    private final Map<Point, Cell> cellsByPosition;

    public SchematicBlueprint(
            Dimensions dimensions,
            Point navigationAnchor,
            List<Cell> cells,
            List<Point> requiredAirCells,
            List<Point> actionClearanceCells) {
        this.dimensions = Objects.requireNonNull(dimensions, "dimensions");
        this.navigationAnchor = Objects.requireNonNull(navigationAnchor, "navigationAnchor");
        this.cells = immutableList(cells, "cell");
        this.requiredAirCells = immutableList(requiredAirCells, "required-air cell");
        this.actionClearanceCells = immutableList(actionClearanceCells, "action-clearance cell");

        LinkedHashMap<Point, Cell> indexed = new LinkedHashMap<>();
        for (Cell cell : this.cells) {
            Cell prior = indexed.putIfAbsent(cell.position(), cell);
            if (prior != null) {
                throw new IllegalArgumentException("duplicate occupied blueprint position");
            }
        }
        this.cellsByPosition = Collections.unmodifiableMap(indexed);
    }

    public Dimensions dimensions() {
        return dimensions;
    }

    public int width() {
        return dimensions.width();
    }

    public int height() {
        return dimensions.height();
    }

    public int depth() {
        return dimensions.depth();
    }

    public Point navigationAnchor() {
        return navigationAnchor;
    }

    public List<Cell> cells() {
        return cells;
    }

    public List<Point> requiredAirCells() {
        return requiredAirCells;
    }

    public List<Point> actionClearanceCells() {
        return actionClearanceCells;
    }

    public Optional<Cell> cellAt(Point position) {
        return Optional.ofNullable(cellsByPosition.get(position));
    }

    public Set<Point> occupiedPositions() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(cellsByPosition.keySet()));
    }

    public List<Cell> canonicalCells() {
        ArrayList<Cell> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.comparing(Cell::position, CANONICAL_POINT_ORDER));
        return List.copyOf(sorted);
    }

    public List<Point> canonicalRequiredAirCells() {
        return canonicalPoints(requiredAirCells);
    }

    public List<Point> canonicalActionClearanceCells() {
        return canonicalPoints(actionClearanceCells);
    }

    private static List<Point> canonicalPoints(List<Point> source) {
        ArrayList<Point> sorted = new ArrayList<>(source);
        sorted.sort(CANONICAL_POINT_ORDER);
        return List.copyOf(sorted);
    }

    private static <T> List<T> immutableList(List<T> source, String label) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        ArrayList<T> copy = new ArrayList<>(source.size());
        for (T value : source) {
            copy.add(Objects.requireNonNull(value, label));
        }
        return List.copyOf(copy);
    }

    public record Dimensions(int width, int height, int depth) {
        public long checkedVolume() {
            return Math.multiplyExact(Math.multiplyExact((long) width, height), depth);
        }

        public Dimensions rotated(CardinalRotation rotation) {
            Objects.requireNonNull(rotation, "rotation");
            return rotation.swapsHorizontalAxes()
                    ? new Dimensions(depth, height, width)
                    : this;
        }
    }

    public record Point(int x, int y, int z) {
        public Point rotate(CardinalRotation rotation, Dimensions sourceDimensions) {
            return Objects.requireNonNull(rotation, "rotation")
                    .rotate(this, Objects.requireNonNull(sourceDimensions, "sourceDimensions"));
        }
    }

    public record Cell(
            Point position,
            String blockId,
            Map<String, String> properties,
            String logicalRecipeId,
            BlockEntityPayloadBridge.Payload blockEntityPayload) {
        public Cell {
            position = Objects.requireNonNull(position, "position");
            blockId = normalizeIdentifier(blockId, "blockId");
            logicalRecipeId = normalizeIdentifier(logicalRecipeId, "logicalRecipeId");
            if (properties == null || properties.isEmpty()) {
                properties = Map.of();
            } else {
                LinkedHashMap<String, String> copy = new LinkedHashMap<>();
                for (Map.Entry<String, String> property : properties.entrySet()) {
                    String key = normalizeToken(property.getKey(), "property key");
                    String value = normalizeToken(property.getValue(), "property value");
                    if (copy.putIfAbsent(key, value) != null) {
                        throw new IllegalArgumentException("duplicate normalized property key");
                    }
                }
                properties = Collections.unmodifiableMap(copy);
            }
        }

        public Cell withPosition(Point newPosition) {
            return new Cell(newPosition, blockId, properties, logicalRecipeId, blockEntityPayload);
        }

        public Cell withPlacementSemantics(
                Point newPosition,
                Map<String, String> rotatedProperties,
                BlockEntityPayloadBridge.Payload rotatedPayload) {
            return new Cell(newPosition, blockId, rotatedProperties, logicalRecipeId, rotatedPayload);
        }
    }

    /** Rotation ordinal is frozen by blueprint-v1: NORTH=0, EAST=1, SOUTH=2, WEST=3. */
    public enum CardinalRotation {
        NORTH,
        EAST,
        SOUTH,
        WEST;

        public int wireOrdinal() {
            return ordinal();
        }

        public boolean swapsHorizontalAxes() {
            return this == EAST || this == WEST;
        }

        public Point rotate(Point point, Dimensions sourceDimensions) {
            Objects.requireNonNull(sourceDimensions, "sourceDimensions");
            return switch (this) {
                case NORTH -> point;
                case EAST -> new Point(-point.z(), point.y(), point.x());
                case SOUTH -> new Point(-point.x(), point.y(), -point.z());
                case WEST -> new Point(point.z(), point.y(), -point.x());
            };
        }
    }

    private static String normalizeIdentifier(String value, String label) {
        String normalized = normalizeToken(value, label);
        if (!normalized.matches("[a-z0-9_.-]+(?::[a-z0-9_./-]+)?")) {
            throw new IllegalArgumentException("invalid " + label);
        }
        return normalized;
    }

    private static String normalizeToken(String value, String label) {
        if (value == null) {
            throw new IllegalArgumentException(label + " is required");
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT).strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(label + " is blank");
        }
        return normalized;
    }
}
