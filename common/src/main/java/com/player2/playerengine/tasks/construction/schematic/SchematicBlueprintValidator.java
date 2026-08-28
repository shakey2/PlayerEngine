package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Deterministic structural validation performed before a blueprint can enter a catalog entry. */
public final class SchematicBlueprintValidator {
    public static final int MAX_DIMENSION = 128;
    public static final int MAX_ABSOLUTE_COORDINATE = 512;
    public static final long MAX_VOLUME = 262_144L;
    public static final int MAX_CELLS = 131_072;
    public static final int MAX_AIR_CELLS = 131_072;
    public static final int MAX_CLEARANCE_CELLS = 131_072;
    public static final int MAX_PROPERTIES_PER_CELL = 64;
    public static final int MAX_IDENTIFIER_UTF8_BYTES = 256;
    public static final int MAX_PROPERTY_UTF8_BYTES = 256;
    public static final int MAX_PAYLOAD_DEPTH = 16;
    public static final int MAX_PAYLOAD_VALUES = 4_096;
    public static final int MAX_PAYLOAD_BYTES = 65_536;

    private SchematicBlueprintValidator() {
    }

    public enum Code {
        VALID,
        BLUEPRINT_MISSING,
        DIMENSIONS_NON_POSITIVE,
        DIMENSIONS_TOO_LARGE,
        VOLUME_OVERFLOW,
        VOLUME_TOO_LARGE,
        COORDINATE_OUT_OF_RANGE,
        OCCUPIED_BOUNDS_MISMATCH,
        TOO_MANY_CELLS,
        TOO_MANY_AIR_CELLS,
        TOO_MANY_CLEARANCE_CELLS,
        CELL_OUT_OF_BOUNDS,
        DUPLICATE_CELL,
        DUPLICATE_AIR_CELL,
        DUPLICATE_CLEARANCE_CELL,
        AIR_OVERLAPS_OCCUPIED,
        CLEARANCE_OVERLAPS_OCCUPIED,
        IDENTIFIER_TOO_LARGE,
        TOO_MANY_PROPERTIES,
        PROPERTY_TOO_LARGE,
        PAYLOAD_UNSAFE,
        PAYLOAD_TOO_DEEP,
        PAYLOAD_TOO_LARGE,
        EXPECTED_DIMENSIONS_MISMATCH
    }

    public record ValidationResult(boolean valid, Code code, String controlledReason) {
        public ValidationResult {
            if (valid != (code == Code.VALID)) {
                throw new IllegalArgumentException("validation result/code mismatch");
            }
            controlledReason = controlledReason == null ? "" : controlledReason;
        }

        public static ValidationResult ok() {
            return new ValidationResult(true, Code.VALID, "");
        }

        public static ValidationResult fail(Code code, String reason) {
            if (code == null || code == Code.VALID) {
                throw new IllegalArgumentException("failure code required");
            }
            return new ValidationResult(false, code, reason);
        }

        public void requireValid() {
            if (!valid) {
                throw new IllegalArgumentException(code.name().toLowerCase(java.util.Locale.ROOT));
            }
        }
    }

    public static ValidationResult validate(SchematicBlueprint blueprint) {
        if (blueprint == null) {
            return fail(Code.BLUEPRINT_MISSING);
        }
        SchematicBlueprint.Dimensions dimensions = blueprint.dimensions();
        if (dimensions.width() <= 0 || dimensions.height() <= 0 || dimensions.depth() <= 0) {
            return fail(Code.DIMENSIONS_NON_POSITIVE);
        }
        if (dimensions.width() > MAX_DIMENSION || dimensions.height() > MAX_DIMENSION
                || dimensions.depth() > MAX_DIMENSION) {
            return fail(Code.DIMENSIONS_TOO_LARGE);
        }
        final long volume;
        try {
            volume = dimensions.checkedVolume();
        } catch (ArithmeticException overflow) {
            return fail(Code.VOLUME_OVERFLOW);
        }
        if (volume > MAX_VOLUME) {
            return fail(Code.VOLUME_TOO_LARGE);
        }
        if (!boundedCoordinate(blueprint.navigationAnchor())) {
            return fail(Code.COORDINATE_OUT_OF_RANGE);
        }
        if (blueprint.cells().size() > MAX_CELLS) {
            return fail(Code.TOO_MANY_CELLS);
        }
        if (blueprint.requiredAirCells().size() > MAX_AIR_CELLS) {
            return fail(Code.TOO_MANY_AIR_CELLS);
        }
        if (blueprint.actionClearanceCells().size() > MAX_CLEARANCE_CELLS) {
            return fail(Code.TOO_MANY_CLEARANCE_CELLS);
        }

        Set<SchematicBlueprint.Point> occupied = new HashSet<>();
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (SchematicBlueprint.Cell cell : blueprint.cells()) {
            if (!boundedCoordinate(cell.position())) {
                return fail(Code.COORDINATE_OUT_OF_RANGE);
            }
            if (!occupied.add(cell.position())) {
                return fail(Code.DUPLICATE_CELL);
            }
            minX = Math.min(minX, cell.position().x());
            minY = Math.min(minY, cell.position().y());
            minZ = Math.min(minZ, cell.position().z());
            maxX = Math.max(maxX, cell.position().x());
            maxY = Math.max(maxY, cell.position().y());
            maxZ = Math.max(maxZ, cell.position().z());
            if (utf8Length(cell.blockId()) > MAX_IDENTIFIER_UTF8_BYTES
                    || utf8Length(cell.logicalRecipeId()) > MAX_IDENTIFIER_UTF8_BYTES) {
                return fail(Code.IDENTIFIER_TOO_LARGE);
            }
            if (cell.properties().size() > MAX_PROPERTIES_PER_CELL) {
                return fail(Code.TOO_MANY_PROPERTIES);
            }
            for (Map.Entry<String, String> property : cell.properties().entrySet()) {
                if (utf8Length(property.getKey()) > MAX_PROPERTY_UTF8_BYTES
                        || utf8Length(property.getValue()) > MAX_PROPERTY_UTF8_BYTES) {
                    return fail(Code.PROPERTY_TOO_LARGE);
                }
            }
            ValidationResult payload = validatePayload(cell.blockEntityPayload());
            if (!payload.valid()) {
                return payload;
            }
        }
        if (!occupied.isEmpty()) {
            long occupiedWidth = (long) maxX - minX + 1L;
            long occupiedHeight = (long) maxY - minY + 1L;
            long occupiedDepth = (long) maxZ - minZ + 1L;
            if (occupiedWidth != dimensions.width()
                    || occupiedHeight != dimensions.height()
                    || occupiedDepth != dimensions.depth()) {
                return fail(Code.OCCUPIED_BOUNDS_MISMATCH);
            }
        }

        ValidationResult air = validatePointSet(
                blueprint.requiredAirCells(), occupied,
                Code.DUPLICATE_AIR_CELL, Code.AIR_OVERLAPS_OCCUPIED);
        if (!air.valid()) {
            return air;
        }
        ValidationResult clearance = validatePointSet(
                blueprint.actionClearanceCells(), occupied,
                Code.DUPLICATE_CLEARANCE_CELL, Code.CLEARANCE_OVERLAPS_OCCUPIED);
        return clearance.valid() ? ValidationResult.ok() : clearance;
    }

    public static ValidationResult validate(
            SchematicBlueprint blueprint, SchematicBlueprint.Dimensions expectedDimensions) {
        ValidationResult base = validate(blueprint);
        if (!base.valid()) {
            return base;
        }
        if (expectedDimensions == null || !expectedDimensions.equals(blueprint.dimensions())) {
            return fail(Code.EXPECTED_DIMENSIONS_MISMATCH);
        }
        return ValidationResult.ok();
    }

    public static SchematicBlueprint requireValid(SchematicBlueprint blueprint) {
        validate(blueprint).requireValid();
        return blueprint;
    }

    private static ValidationResult validatePointSet(
            Iterable<SchematicBlueprint.Point> points,
            Set<SchematicBlueprint.Point> occupied,
            Code duplicateCode,
            Code overlapCode) {
        Set<SchematicBlueprint.Point> seen = new HashSet<>();
        for (SchematicBlueprint.Point point : points) {
            if (!boundedCoordinate(point)) {
                return fail(Code.COORDINATE_OUT_OF_RANGE);
            }
            if (!seen.add(point)) {
                return fail(duplicateCode);
            }
            if (occupied.contains(point)) {
                return fail(overlapCode);
            }
        }
        return ValidationResult.ok();
    }

    private static ValidationResult validatePayload(BlockEntityPayloadBridge.Payload payload) {
        if (payload == null) {
            return ValidationResult.ok();
        }
        if (payload.safetyClass() == BlockEntityPayloadBridge.SafetyClass.UNSAFE_DENIED) {
            return fail(Code.PAYLOAD_UNSAFE);
        }
        PayloadBudget budget = new PayloadBudget();
        try {
            countPayload(payload.semanticData(), 0, budget);
        } catch (PayloadLimitException limit) {
            return fail(limit.code);
        }
        return ValidationResult.ok();
    }

    private static void countPayload(
            BlockEntityPayloadBridge.Value value, int depth, PayloadBudget budget) {
        if (depth > MAX_PAYLOAD_DEPTH) {
            throw new PayloadLimitException(Code.PAYLOAD_TOO_DEEP);
        }
        if (++budget.values > MAX_PAYLOAD_VALUES) {
            throw new PayloadLimitException(Code.PAYLOAD_TOO_LARGE);
        }
        if (value instanceof BlockEntityPayloadBridge.BooleanValue) {
            budget.add(2);
        } else if (value instanceof BlockEntityPayloadBridge.LongValue) {
            budget.add(9);
        } else if (value instanceof BlockEntityPayloadBridge.StringValue text) {
            budget.add(5L + utf8Length(text.value()));
        } else if (value instanceof BlockEntityPayloadBridge.BytesValue bytes) {
            budget.add(5L + bytes.value().length);
        } else if (value instanceof BlockEntityPayloadBridge.ListValue list) {
            budget.add(5);
            for (BlockEntityPayloadBridge.Value child : list.values()) {
                countPayload(child, depth + 1, budget);
            }
        } else if (value instanceof BlockEntityPayloadBridge.MapValue map) {
            budget.add(5);
            for (Map.Entry<String, BlockEntityPayloadBridge.Value> entry : map.values().entrySet()) {
                budget.add(4L + utf8Length(entry.getKey()));
                countPayload(entry.getValue(), depth + 1, budget);
            }
        } else {
            throw new PayloadLimitException(Code.PAYLOAD_UNSAFE);
        }
    }

    private static boolean boundedCoordinate(SchematicBlueprint.Point point) {
        return point != null
                && Math.abs((long) point.x()) <= MAX_ABSOLUTE_COORDINATE
                && Math.abs((long) point.y()) <= MAX_ABSOLUTE_COORDINATE
                && Math.abs((long) point.z()) <= MAX_ABSOLUTE_COORDINATE;
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static ValidationResult fail(Code code) {
        return ValidationResult.fail(code, code.name().toLowerCase(java.util.Locale.ROOT));
    }

    private static final class PayloadBudget {
        private long bytes;
        private int values;

        private void add(long amount) {
            bytes = Math.addExact(bytes, amount);
            if (bytes > MAX_PAYLOAD_BYTES) {
                throw new PayloadLimitException(Code.PAYLOAD_TOO_LARGE);
            }
        }
    }

    private static final class PayloadLimitException extends RuntimeException {
        private final Code code;

        private PayloadLimitException(Code code) {
            this.code = code;
        }
    }
}
