package com.player2.playerengine.schematics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Cell;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Dimensions;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Point;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Executable cross-version contract for every checked-in blueprint-v1 reference vector. */
public final class SchematicFingerprintVectorSelfTest {
    private static final String RESOURCE =
            "/data/playerengine/schematic_catalog/v1/blueprint-v1-reference-vectors.json";

    private SchematicFingerprintVectorSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        JsonObject root;
        try (InputStream input = SchematicFingerprintVectorSelfTest.class.getResourceAsStream(RESOURCE)) {
            require(input != null, "reference vectors are packaged");
            root = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8))
                    .getAsJsonObject();
        }
        require(root.get("schemaVersion").getAsInt() == 1, "vector schema version");
        JsonArray vectors = root.getAsJsonArray("vectors");
        require(vectors.size() == 10, "complete vector set");
        for (JsonElement element : vectors) {
            JsonObject vector = element.getAsJsonObject();
            String id = vector.get("id").getAsString();
            SchematicBlueprint blueprint = blueprint(id);
            byte[] actual;
            if ("oriented".equals(vector.get("mode").getAsString())) {
                CardinalRotation rotation = CardinalRotation.valueOf(
                        vector.get("rotation").getAsString());
                actual = SchematicBlueprintCodec.orientedBytes(blueprint, rotation);
            } else {
                actual = SchematicBlueprintCodec.canonicalBytes(blueprint);
            }
            require(hex(actual).equals(vector.get("canonicalHex").getAsString()),
                    id + " canonical bytes");
            require(SchematicBlueprintCodec.sha256Hex(actual)
                            .equals(vector.get("sha256").getAsString()),
                    id + " digest");
        }

        require(java.util.Arrays.equals(
                        SchematicBlueprintCodec.canonicalBytes(propertyOrder(false)),
                        SchematicBlueprintCodec.canonicalBytes(propertyOrder(true))),
                "property insertion order is irrelevant");
        require(java.util.Arrays.equals(
                        SchematicBlueprintCodec.canonicalBytes(unicode("Cafe\u0301")),
                        SchematicBlueprintCodec.canonicalBytes(unicode("Caf\u00e9"))),
                "Unicode is NFC-normalized");

        BlockEntityPayloadBridge.Adapter adapter = BlockEntityPayloadBridge
                .adapterFor("minecraft:enchanting_table").orElseThrow();
        net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
        tag.putString("id", "minecraft:enchanting_table");
        BlockEntityPayloadBridge.Payload executablePayload = BlockEntityPayloadBridge.decode(
                "minecraft:enchanting_table", tag);
        require(SchematicBlueprintCodec.canonicalBytes(one(block(
                                new Point(0, 0, 0), "minecraft:enchanting_table", Map.of(),
                                executablePayload))).length > 0,
                "executable adapter payload enters fingerprint authority");
        BlockEntityPayloadBridge.Payload deniedPayload = new BlockEntityPayloadBridge.Payload(
                "minecraft:enchanting_table", adapter.adapterId(),
                BlockEntityPayloadBridge.SafetyClass.UNSAFE_DENIED,
                new BlockEntityPayloadBridge.MapValue(Map.of()));
        expectFingerprintReject(deniedPayload);
    }

    private static SchematicBlueprint blueprint(String id) {
        return switch (id) {
            case "empty" -> empty();
            case "minimal" -> one(stone(new Point(0, 0, 0)));
            case "multipart" -> multipart();
            case "property_order" -> propertyOrder(false);
            case "unicode_nfc" -> unicode("Cafe\u0301");
            case "safe_be" -> safeBlockEntity();
            case "rotation_north", "rotation_east", "rotation_south", "rotation_west" ->
                    rotationSource();
            default -> throw new AssertionError("unknown reference vector: " + id);
        };
    }

    private static SchematicBlueprint empty() {
        return new SchematicBlueprint(
                new Dimensions(1, 1, 1), new Point(0, 0, 0), List.of(), List.of(), List.of());
    }

    private static SchematicBlueprint one(Cell cell) {
        return new SchematicBlueprint(
                new Dimensions(1, 1, 1), new Point(0, 0, 0), List.of(cell), List.of(), List.of());
    }

    private static SchematicBlueprint multipart() {
        return new SchematicBlueprint(
                new Dimensions(2, 1, 1),
                new Point(0, 0, 0),
                List.of(block(new Point(1, 0, 0), "minecraft:oak_planks", Map.of(), null),
                        stone(new Point(0, 0, 0))),
                List.of(),
                List.of());
    }

    private static SchematicBlueprint propertyOrder(boolean reverse) {
        LinkedHashMap<String, String> properties = new LinkedHashMap<>();
        if (reverse) {
            properties.put("facing", "north");
            properties.put("half", "bottom");
            properties.put("waterlogged", "false");
        } else {
            properties.put("waterlogged", "false");
            properties.put("half", "bottom");
            properties.put("facing", "north");
        }
        return one(block(new Point(0, 0, 0), "minecraft:oak_stairs", properties, null));
    }

    private static SchematicBlueprint unicode(String value) {
        return one(block(new Point(0, 0, 0), "minecraft:stone", Map.of("label", value), null));
    }

    private static SchematicBlueprint safeBlockEntity() {
        LinkedHashMap<String, BlockEntityPayloadBridge.Value> data = new LinkedHashMap<>();
        data.put("zeta", new BlockEntityPayloadBridge.LongValue(7));
        data.put("name", new BlockEntityPayloadBridge.StringValue("Enchant\u0065\u0301"));
        data.put("enabled", new BlockEntityPayloadBridge.BooleanValue(true));
        data.put("bytes", new BlockEntityPayloadBridge.BytesValue(new byte[] {0, (byte) 0xff}));
        data.put("items", new BlockEntityPayloadBridge.ListValue(List.of(
                new BlockEntityPayloadBridge.BooleanValue(false),
                new BlockEntityPayloadBridge.StringValue("x"))));
        BlockEntityPayloadBridge.Payload payload = new BlockEntityPayloadBridge.Payload(
                "minecraft:enchanting_table",
                "playerengine:empty-enchanting-table-v1",
                BlockEntityPayloadBridge.SafetyClass.SAFE_METADATA,
                new BlockEntityPayloadBridge.MapValue(data));
        return one(block(
                new Point(0, 0, 0), "minecraft:enchanting_table", Map.of(), payload));
    }

    private static SchematicBlueprint rotationSource() {
        return new SchematicBlueprint(
                new Dimensions(2, 1, 1),
                new Point(0, 0, 1),
                List.of(stone(new Point(0, 0, 0)),
                        block(new Point(1, 0, 0), "minecraft:oak_planks", Map.of(), null)),
                List.of(new Point(0, 0, 1)),
                List.of(new Point(-1, 0, 1)));
    }

    private static Cell stone(Point point) {
        return block(point, "minecraft:stone", Map.of(), null);
    }

    private static Cell block(
            Point point,
            String blockId,
            Map<String, String> properties,
            BlockEntityPayloadBridge.Payload payload) {
        return new Cell(
                point,
                blockId,
                properties,
                "playerengine:schematic/" + blockId.replace(':', '/'),
                payload);
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) {
            value.append(Character.forDigit((item >>> 4) & 0x0f, 16));
            value.append(Character.forDigit(item & 0x0f, 16));
        }
        return value.toString();
    }

    private static void expectFingerprintReject(BlockEntityPayloadBridge.Payload payload) {
        try {
            SchematicBlueprintCodec.canonicalBytes(one(block(
                    new Point(0, 0, 0), "minecraft:enchanting_table", Map.of(), payload)));
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError("unsafe payload entered fingerprint authority");
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
