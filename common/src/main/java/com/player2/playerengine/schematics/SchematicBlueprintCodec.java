package com.player2.playerengine.schematics;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Cell;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Point;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprintValidator;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Exact deterministic blueprint-v1 and oriented-blueprint-v1 semantic encoding. */
public final class SchematicBlueprintCodec {
    private static final byte[] BLUEPRINT_MAGIC =
            "playerengine:blueprint-v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ORIENTED_MAGIC =
            "playerengine:oriented-blueprint-v1".getBytes(StandardCharsets.US_ASCII);

    private SchematicBlueprintCodec() {
    }

    /** Policy seam for state properties and block-entity metadata whose direction must rotate. */
    public interface RotationTransformer {
        Map<String, String> rotateProperties(Cell cell, CardinalRotation rotation);

        BlockEntityPayloadBridge.Payload rotatePayload(Cell cell, CardinalRotation rotation);
    }

    public static byte[] canonicalBytes(SchematicBlueprint blueprint) {
        SchematicBlueprintValidator.requireValid(blueprint);
        return encode(blueprint, BLUEPRINT_MAGIC, null);
    }

    public static String semanticFingerprintSha256(SchematicBlueprint blueprint) {
        return sha256Hex(canonicalBytes(blueprint));
    }

    public static byte[] orientedBytes(
            SchematicBlueprint blueprint,
            CardinalRotation rotation,
            RotationTransformer transformer) {
        Objects.requireNonNull(rotation, "rotation");
        SchematicBlueprint oriented = orient(blueprint, rotation, transformer);
        SchematicBlueprintValidator.requireValid(oriented);
        return encode(oriented, ORIENTED_MAGIC, rotation);
    }

    /** Safe convenience for directionless cells; directional state/payload requires an explicit adapter. */
    public static byte[] orientedBytes(
            SchematicBlueprint blueprint, CardinalRotation rotation) {
        return orientedBytes(blueprint, rotation, directionlessTransformer(blueprint, rotation));
    }

    public static String orientedFingerprintSha256(
            SchematicBlueprint blueprint,
            CardinalRotation rotation,
            RotationTransformer transformer) {
        return sha256Hex(orientedBytes(blueprint, rotation, transformer));
    }

    public static String orientedFingerprintSha256(
            SchematicBlueprint blueprint, CardinalRotation rotation) {
        return sha256Hex(orientedBytes(blueprint, rotation));
    }

    public static SchematicBlueprint orient(
            SchematicBlueprint blueprint,
            CardinalRotation rotation,
            RotationTransformer transformer) {
        SchematicBlueprintValidator.requireValid(blueprint);
        Objects.requireNonNull(rotation, "rotation");
        Objects.requireNonNull(transformer, "transformer");
        SchematicBlueprint.Dimensions source = blueprint.dimensions();
        ArrayList<Cell> cells = new ArrayList<>(blueprint.cells().size());
        for (Cell cell : blueprint.cells()) {
            cells.add(cell.withPlacementSemantics(
                    cell.position().rotate(rotation, source),
                    Objects.requireNonNull(transformer.rotateProperties(cell, rotation),
                            "rotated properties"),
                    transformer.rotatePayload(cell, rotation)));
        }
        return new SchematicBlueprint(
                source.rotated(rotation),
                blueprint.navigationAnchor().rotate(rotation, source),
                cells,
                rotatePoints(blueprint.requiredAirCells(), rotation, source),
                rotatePoints(blueprint.actionClearanceCells(), rotation, source));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static byte[] encode(
            SchematicBlueprint blueprint, byte[] magic, CardinalRotation rotation) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            output.write(magic);
            output.writeByte(0);
            if (rotation != null) {
                output.writeByte(rotation.wireOrdinal());
            }
            writeBody(output, blueprint);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory blueprint encoding failed", impossible);
        }
    }

    private static void writeBody(DataOutputStream output, SchematicBlueprint blueprint)
            throws IOException {
        output.writeInt(blueprint.width());
        output.writeInt(blueprint.height());
        output.writeInt(blueprint.depth());
        writePoint(output, blueprint.navigationAnchor());

        List<Cell> cells = blueprint.canonicalCells();
        output.writeInt(cells.size());
        for (Cell cell : cells) {
            writePoint(output, cell.position());
            writeString(output, cell.blockId());
            List<Map.Entry<String, String>> properties = new ArrayList<>(cell.properties().entrySet());
            properties.sort(Map.Entry.comparingByKey(UNSIGNED_UTF8_ORDER));
            output.writeInt(properties.size());
            for (Map.Entry<String, String> property : properties) {
                writeString(output, property.getKey());
                writeString(output, property.getValue());
            }
            writeString(output, cell.logicalRecipeId());
            writePayload(output, cell.blockEntityPayload(), cell.blockId());
        }
        writePoints(output, blueprint.canonicalRequiredAirCells());
        writePoints(output, blueprint.canonicalActionClearanceCells());
    }

    private static void writePayload(
            DataOutputStream output,
            BlockEntityPayloadBridge.Payload payload,
            String hostBlockId) throws IOException {
        if (payload == null) {
            output.writeByte(0);
            return;
        }
        if (!hostBlockId.equals(payload.blockEntityId())) {
            throw new IllegalArgumentException("block-entity host mismatch");
        }
        BlockEntityPayloadBridge.requireSafe(payload);
        output.writeByte(1);
        writeString(output, payload.blockEntityId());
        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payloadOutput = new DataOutputStream(payloadBytes);
        writeValue(payloadOutput, payload.semanticData());
        payloadOutput.flush();
        byte[] encoded = payloadBytes.toByteArray();
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static void writeValue(DataOutputStream output, BlockEntityPayloadBridge.Value value)
            throws IOException {
        if (value instanceof BlockEntityPayloadBridge.BooleanValue bool) {
            output.writeByte(0x01);
            output.writeByte(bool.value() ? 1 : 0);
        } else if (value instanceof BlockEntityPayloadBridge.LongValue integer) {
            output.writeByte(0x02);
            output.writeLong(integer.value());
        } else if (value instanceof BlockEntityPayloadBridge.StringValue text) {
            output.writeByte(0x03);
            writeString(output, text.value());
        } else if (value instanceof BlockEntityPayloadBridge.BytesValue bytes) {
            output.writeByte(0x04);
            byte[] valueBytes = bytes.value();
            output.writeInt(valueBytes.length);
            output.write(valueBytes);
        } else if (value instanceof BlockEntityPayloadBridge.ListValue list) {
            output.writeByte(0x05);
            output.writeInt(list.values().size());
            for (BlockEntityPayloadBridge.Value child : list.values()) {
                writeValue(output, child);
            }
        } else if (value instanceof BlockEntityPayloadBridge.MapValue map) {
            output.writeByte(0x06);
            List<Map.Entry<String, BlockEntityPayloadBridge.Value>> entries =
                    new ArrayList<>(map.values().entrySet());
            entries.sort(Map.Entry.comparingByKey(UNSIGNED_UTF8_ORDER));
            output.writeInt(entries.size());
            for (Map.Entry<String, BlockEntityPayloadBridge.Value> entry : entries) {
                writeString(output, entry.getKey());
                writeValue(output, entry.getValue());
            }
        } else {
            throw new IllegalArgumentException("unsupported semantic payload value");
        }
    }

    private static void writePoints(DataOutputStream output, List<Point> points) throws IOException {
        output.writeInt(points.size());
        for (Point point : points) {
            writePoint(output, point);
        }
    }

    private static void writePoint(DataOutputStream output, Point point) throws IOException {
        output.writeInt(point.x());
        output.writeInt(point.y());
        output.writeInt(point.z());
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] encoded = Normalizer.normalize(value, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static List<Point> rotatePoints(
            List<Point> points,
            CardinalRotation rotation,
            SchematicBlueprint.Dimensions source) {
        ArrayList<Point> rotated = new ArrayList<>(points.size());
        for (Point point : points) {
            rotated.add(point.rotate(rotation, source));
        }
        return List.copyOf(rotated);
    }

    private static RotationTransformer directionlessTransformer(
            SchematicBlueprint blueprint, CardinalRotation rotation) {
        if (rotation != CardinalRotation.NORTH) {
            for (Cell cell : blueprint.cells()) {
                if (!cell.properties().isEmpty() || cell.blockEntityPayload() != null) {
                    throw new IllegalArgumentException(
                            "directional state or payload requires a rotation transformer");
                }
            }
        }
        return new RotationTransformer() {
            @Override
            public Map<String, String> rotateProperties(Cell cell, CardinalRotation ignored) {
                return new LinkedHashMap<>(cell.properties());
            }

            @Override
            public BlockEntityPayloadBridge.Payload rotatePayload(
                    Cell cell, CardinalRotation ignored) {
                return cell.blockEntityPayload();
            }
        };
    }

    private static final Comparator<String> UNSIGNED_UTF8_ORDER = (left, right) -> {
        byte[] leftBytes = Normalizer.normalize(left, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = Normalizer.normalize(right, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        int shared = Math.min(leftBytes.length, rightBytes.length);
        for (int index = 0; index < shared; index++) {
            int comparison = Integer.compare(
                    Byte.toUnsignedInt(leftBytes[index]), Byte.toUnsignedInt(rightBytes[index]));
            if (comparison != 0) {
                return comparison;
            }
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    };
}
