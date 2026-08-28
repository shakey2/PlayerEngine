package com.player2.playerengine.schematics;

import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Cell;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Dimensions;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Point;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprintValidator;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * Strict, single-read loader for the 1.21.1 packaged structure format.
 *
 * <p>The vanilla structure manager is deliberately not used here.  It reads with an unlimited
 * accounter, silently turns unknown blocks into air, and can create an empty template.  This class
 * owns the bounded resource read, the explicit data-version fence, and the fail-closed decode into
 * the immutable blueprint used by the catalog.</p>
 */
public final class BoundedStructureResourceLoader {
    public static final int MAX_COMPRESSED_BYTES = 256 * 1024;
    public static final int MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024;
    public static final long MAX_NBT_ACCOUNTED_BYTES = 2L * 1024L * 1024L;
    public static final long MAX_DFU_INPUT_BYTES = 2L * 1024L * 1024L;
    public static final long MAX_DFU_OUTPUT_BYTES = 2L * 1024L * 1024L;
    public static final int MAX_NBT_DEPTH = 32;
    public static final int MAX_NBT_NODES = 131_072;
    public static final int MAX_NBT_COLLECTION_ENTRIES = 16_384;
    public static final int MAX_NBT_STRING_BYTES = 4_096;
    public static final int MAX_NBT_ARRAY_ENTRIES = 131_072;
    public static final int MAX_PALETTE_ENTRIES = 4_096;
    public static final int MAX_BLOCK_ENTRIES = 131_072;
    public static final int MAX_ENTITY_ENTRIES = 0;
    public static final int MAX_RESOURCE_PATH_CHARS = 256;
    public static final String STRUCTURE_PATH_PREFIX = "structure/";
    public static final String STRUCTURE_SUFFIX = ".nbt";
    public static final String LOGICAL_RECIPE_PREFIX = "playerengine:schematic/";

    private static final int CURRENT_DATA_VERSION =
            SharedConstants.getCurrentVersion().getDataVersion().getVersion();
    private static final Set<String> ROOT_KEYS = Set.of(
            "DataVersion", "size", "palette", "blocks", "entities");
    private static final Set<String> PALETTE_KEYS = Set.of("Name", "Properties");
    private static final Set<String> BLOCK_KEYS = Set.of("pos", "state", "nbt");

    public enum Code {
        SUCCESS,
        INVALID_ARGUMENT,
        RESOURCE_NOT_ALLOWLISTED,
        RESOURCE_UNAVAILABLE,
        RESOURCE_OPEN_FAILED,
        COMPRESSED_TOO_LARGE,
        COMPRESSED_INVALID,
        DECOMPRESSED_TOO_LARGE,
        NBT_TOO_LARGE,
        NBT_MALFORMED,
        NBT_TRAILING_DATA,
        MISSING_DATA_VERSION,
        FUTURE_DATA_VERSION,
        DATAFIX_FAILED,
        STRUCTURE_SCHEMA_INVALID,
        SIZE_INVALID,
        PALETTE_INVALID,
        BLOCKS_INVALID,
        BLOCK_STATE_INVALID,
        BLOCK_ENTITY_UNSUPPORTED,
        BLOCK_ENTITY_MALFORMED,
        BLOCK_ENTITY_UNSAFE,
        BLOCK_ENTITY_PAYLOAD_TOO_LARGE,
        ENTITY_UNSUPPORTED,
        BLUEPRINT_INVALID,
        EXPECTED_HASH_INVALID,
        HASH_MISMATCH,
        INTERNAL_FAILURE
    }

    /** Immutable result whose failure text is a fixed, bounded reason token. */
    public record LoadResult(
            boolean success,
            Code code,
            String controlledReason,
            String payloadSha256,
            SchematicBlueprint blueprint) {
        public LoadResult {
            if (code == null || success != (code == Code.SUCCESS)) {
                throw new IllegalArgumentException("load result/code mismatch");
            }
            controlledReason = controlledReason == null ? "" : controlledReason;
            payloadSha256 = payloadSha256 == null ? "" : payloadSha256;
            if (success && (blueprint == null || payloadSha256.isEmpty())) {
                throw new IllegalArgumentException("successful load requires blueprint and digest");
            }
            if (!success && blueprint != null) {
                throw new IllegalArgumentException("failed load cannot retain blueprint");
            }
        }

        public boolean loaded() {
            return success;
        }

        public boolean available() {
            return success;
        }

        public String digest() {
            return payloadSha256;
        }

        private static LoadResult ok(String digest, SchematicBlueprint blueprint) {
            return new LoadResult(true, Code.SUCCESS, "", digest, blueprint);
        }

        private static LoadResult fail(Code code) {
            return new LoadResult(false, code, reason(code), "", null);
        }
    }

    public BoundedStructureResourceLoader() {
    }

    /**
     * Opens exactly one allowlisted resource exactly once and decodes it without retaining raw NBT.
     * The expected digest is the SHA-256 of the complete compressed payload bytes.
     */
    public LoadResult load(
            HolderLookup.Provider registries,
            ResourceManager resourceManager,
            ResourceLocation resourceLocation,
            String expectedSha256) {
        if (registries == null || resourceManager == null || resourceLocation == null) {
            return LoadResult.fail(Code.INVALID_ARGUMENT);
        }
        if (!isAllowlisted(resourceLocation)) {
            return LoadResult.fail(Code.RESOURCE_NOT_ALLOWLISTED);
        }
        String expected = normalizeDigest(expectedSha256);
        if (expected == null) {
            return LoadResult.fail(Code.EXPECTED_HASH_INVALID);
        }

        final Optional<Resource> resource;
        try {
            resource = resourceManager.getResource(resourceLocation);
        } catch (RuntimeException unavailable) {
            return LoadResult.fail(Code.RESOURCE_UNAVAILABLE);
        }
        if (resource == null || resource.isEmpty()) {
            return LoadResult.fail(Code.RESOURCE_UNAVAILABLE);
        }

        MessageDigest digest = sha256();
        try (InputStream opened = resource.get().open();
                CappedDigestInputStream compressed =
                        new CappedDigestInputStream(opened, MAX_COMPRESSED_BYTES, digest);
                GZIPInputStream gzip = new GZIPInputStream(compressed);
                CappedInputStream decompressed =
                        new CappedInputStream(gzip, MAX_DECOMPRESSED_BYTES, false);
                DataInputStream input = new DataInputStream(decompressed)) {
            CompoundTag parsed;
            try {
                parsed = NbtIo.read(input, NbtAccounter.create(MAX_NBT_ACCOUNTED_BYTES));
            } catch (LimitExceededException tooLarge) {
                return LoadResult.fail(tooLarge.compressed
                        ? Code.COMPRESSED_TOO_LARGE : Code.DECOMPRESSED_TOO_LARGE);
            } catch (RuntimeException malformed) {
                return LoadResult.fail(Code.NBT_TOO_LARGE);
            } catch (IOException malformed) {
                return LoadResult.fail(Code.NBT_MALFORMED);
            }
            try {
                if (decompressed.read() != -1) {
                    return LoadResult.fail(Code.NBT_TRAILING_DATA);
                }
                if (compressed.read() != -1) {
                    return LoadResult.fail(Code.COMPRESSED_INVALID);
                }
            } catch (LimitExceededException tooLarge) {
                return LoadResult.fail(tooLarge.compressed
                        ? Code.COMPRESSED_TOO_LARGE : Code.DECOMPRESSED_TOO_LARGE);
            } catch (IOException malformed) {
                return LoadResult.fail(Code.COMPRESSED_INVALID);
            }

            CompoundTag fixed;
            try {
                fixed = boundedAndFixed(parsed);
            } catch (DecodeFailure failure) {
                return LoadResult.fail(failure.code);
            } catch (RuntimeException failure) {
                return LoadResult.fail(Code.DATAFIX_FAILED);
            }

            final SchematicBlueprint blueprint;
            try {
                validateVersionBridge(fixed);
                blueprint = decodeStructure(registries, fixed);
            } catch (DecodeFailure failure) {
                return LoadResult.fail(failure.code);
            } catch (RuntimeException failure) {
                return LoadResult.fail(Code.STRUCTURE_SCHEMA_INVALID);
            }

            SchematicBlueprintValidator.ValidationResult validation =
                    SchematicBlueprintValidator.validate(blueprint);
            if (!validation.valid()) {
                return LoadResult.fail(Code.BLUEPRINT_INVALID);
            }
            String actual = toHex(digest.digest());
            if (!actual.equals(expected)) {
                return LoadResult.fail(Code.HASH_MISMATCH);
            }
            return LoadResult.ok(actual, blueprint);
        } catch (LimitExceededException tooLarge) {
            return LoadResult.fail(tooLarge.compressed
                    ? Code.COMPRESSED_TOO_LARGE : Code.DECOMPRESSED_TOO_LARGE);
        } catch (java.util.zip.ZipException malformed) {
            return LoadResult.fail(Code.COMPRESSED_INVALID);
        } catch (IOException openOrReadFailure) {
            return LoadResult.fail(Code.RESOURCE_OPEN_FAILED);
        } catch (RuntimeException unexpected) {
            return LoadResult.fail(Code.INTERNAL_FAILURE);
        }
    }

    /**
     * Exercise the exact target-version vanilla structure decoder after the bounded parse/DFU fence.
     * The immutable manual decode below remains authoritative because vanilla substitutes unknown
     * states with air; this bridge is only the version-format oracle required by the catalog contract.
     */
    private static void validateVersionBridge(CompoundTag fixed) {
        StructureTemplate template = new StructureTemplate();
        template.load(BuiltInRegistries.BLOCK.asLookup(), fixed.copy());
        ListTag dimensions = exactIntList(fixed, "size", 3, Code.SIZE_INVALID);
        if (template.getSize().getX() != dimensions.getInt(0)
                || template.getSize().getY() != dimensions.getInt(1)
                || template.getSize().getZ() != dimensions.getInt(2)) {
            throw new DecodeFailure(Code.SIZE_INVALID);
        }
    }

    private static boolean isAllowlisted(ResourceLocation location) {
        String namespace = location.getNamespace();
        String path = location.getPath();
        return "playerengine".equals(namespace)
                && path.length() <= MAX_RESOURCE_PATH_CHARS
                && path.startsWith(STRUCTURE_PATH_PREFIX)
                && path.endsWith(STRUCTURE_SUFFIX)
                && !path.contains("..")
                && !path.contains("//")
                && path.length() > STRUCTURE_PATH_PREFIX.length() + STRUCTURE_SUFFIX.length();
    }

    private static CompoundTag boundedAndFixed(CompoundTag parsed) {
        validateTagTree(parsed, 0, new NbtBudget(MAX_DFU_INPUT_BYTES));
        if (!parsed.contains("DataVersion", 3)) {
            throw new DecodeFailure(Code.MISSING_DATA_VERSION);
        }
        int version = parsed.getInt("DataVersion");
        if (version < 0) {
            throw new DecodeFailure(Code.NBT_MALFORMED);
        }
        if (version > CURRENT_DATA_VERSION) {
            throw new DecodeFailure(Code.FUTURE_DATA_VERSION);
        }
        CompoundTag fixed;
        try {
            fixed = DataFixTypes.STRUCTURE.update(
                    DataFixers.getDataFixer(), parsed, version, CURRENT_DATA_VERSION);
        } catch (RuntimeException failure) {
            throw new DecodeFailure(Code.DATAFIX_FAILED);
        }
        if (fixed == null) {
            throw new DecodeFailure(Code.DATAFIX_FAILED);
        }
        validateTagTree(fixed, 0, new NbtBudget(MAX_DFU_OUTPUT_BYTES));
        if (!fixed.contains("DataVersion", 3)
                || fixed.getInt("DataVersion") > CURRENT_DATA_VERSION) {
            throw new DecodeFailure(Code.DATAFIX_FAILED);
        }
        return fixed;
    }

    private static SchematicBlueprint decodeStructure(
            HolderLookup.Provider registries, CompoundTag root) {
        if (!root.getAllKeys().equals(ROOT_KEYS)) {
            throw new DecodeFailure(Code.STRUCTURE_SCHEMA_INVALID);
        }
        ListTag sizeTag = exactIntList(root, "size", 3, Code.SIZE_INVALID);
        int width = sizeTag.getInt(0);
        int height = sizeTag.getInt(1);
        int depth = sizeTag.getInt(2);
        if (width <= 0 || height <= 0 || depth <= 0
                || width > SchematicBlueprintValidator.MAX_DIMENSION
                || height > SchematicBlueprintValidator.MAX_DIMENSION
                || depth > SchematicBlueprintValidator.MAX_DIMENSION) {
            throw new DecodeFailure(Code.SIZE_INVALID);
        }
        try {
            if (Math.multiplyExact(Math.multiplyExact((long) width, height), depth)
                    > SchematicBlueprintValidator.MAX_VOLUME) {
                throw new DecodeFailure(Code.SIZE_INVALID);
            }
        } catch (ArithmeticException overflow) {
            throw new DecodeFailure(Code.SIZE_INVALID);
        }

        if (!root.contains("palette", 9) || root.contains("palettes")) {
            throw new DecodeFailure(Code.PALETTE_INVALID);
        }
        Tag paletteValue = root.get("palette");
        if (!(paletteValue instanceof ListTag rawPaletteTag)
                || (!rawPaletteTag.isEmpty() && rawPaletteTag.getElementType() != 10)) {
            throw new DecodeFailure(Code.PALETTE_INVALID);
        }
        ListTag paletteTag = root.getList("palette", 10);
        if (paletteTag.isEmpty() || paletteTag.size() > MAX_PALETTE_ENTRIES) {
            throw new DecodeFailure(Code.PALETTE_INVALID);
        }
        List<ParsedState> palette = new ArrayList<>(paletteTag.size());
        for (int index = 0; index < paletteTag.size(); index++) {
            Tag tag = paletteTag.get(index);
            if (!(tag instanceof CompoundTag stateTag)
                    || !stateTag.getAllKeys().stream().allMatch(PALETTE_KEYS::contains)
                    || !stateTag.contains("Name", 8)) {
                throw new DecodeFailure(Code.PALETTE_INVALID);
            }
            palette.add(parseState(stateTag));
        }

        if (!root.contains("blocks", 9) || root.getTagType("blocks") != 9) {
            throw new DecodeFailure(Code.BLOCKS_INVALID);
        }
        Tag blocksValue = root.get("blocks");
        if (!(blocksValue instanceof ListTag rawBlocksTag)
                || (!rawBlocksTag.isEmpty() && rawBlocksTag.getElementType() != 10)) {
            throw new DecodeFailure(Code.BLOCKS_INVALID);
        }
        ListTag blocksTag = root.getList("blocks", 10);
        if (blocksTag.size() > MAX_BLOCK_ENTRIES) {
            throw new DecodeFailure(Code.BLOCKS_INVALID);
        }
        ArrayList<Cell> cells = new ArrayList<>(blocksTag.size());
        Set<Point> occupied = new HashSet<>();
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (int index = 0; index < blocksTag.size(); index++) {
            Tag tag = blocksTag.get(index);
            if (!(tag instanceof CompoundTag blockTag)
                    || !blockTag.getAllKeys().stream().allMatch(BLOCK_KEYS::contains)
                    || !blockTag.contains("pos", 9)
                    || !blockTag.contains("state", 3)) {
                throw new DecodeFailure(Code.BLOCKS_INVALID);
            }
            ListTag position = exactIntList(blockTag, "pos", 3, Code.BLOCKS_INVALID);
            int stateIndex = blockTag.getInt("state");
            if (stateIndex < 0 || stateIndex >= palette.size()) {
                throw new DecodeFailure(Code.BLOCKS_INVALID);
            }
            Point point = new Point(position.getInt(0), position.getInt(1), position.getInt(2));
            if (!coordinateWithinDeclaredBounds(point, width, height, depth)) {
                throw new DecodeFailure(Code.BLOCKS_INVALID);
            }
            if (!occupied.add(point)) {
                throw new DecodeFailure(Code.BLOCKS_INVALID);
            }
            if (Math.abs((long) point.x()) > SchematicBlueprintValidator.MAX_ABSOLUTE_COORDINATE
                    || Math.abs((long) point.y()) > SchematicBlueprintValidator.MAX_ABSOLUTE_COORDINATE
                    || Math.abs((long) point.z()) > SchematicBlueprintValidator.MAX_ABSOLUTE_COORDINATE) {
                throw new DecodeFailure(Code.BLOCKS_INVALID);
            }
            minX = Math.min(minX, point.x());
            minY = Math.min(minY, point.y());
            minZ = Math.min(minZ, point.z());
            maxX = Math.max(maxX, point.x());
            maxY = Math.max(maxY, point.y());
            maxZ = Math.max(maxZ, point.z());
            ParsedState state = palette.get(stateIndex);
            BlockEntityPayloadBridge.Payload blockEntityPayload = null;
            if (blockTag.contains("nbt")) {
                if (!blockTag.contains("nbt", 10)) {
                    throw new DecodeFailure(Code.BLOCK_ENTITY_MALFORMED);
                }
                try {
                    blockEntityPayload = BlockEntityPayloadBridge.decode(
                            registries, state.blockId, blockTag.getCompound("nbt"));
                } catch (BlockEntityPayloadBridge.DecodeException invalid) {
                    throw new DecodeFailure(blockEntityCode(invalid.code()));
                }
            }
            cells.add(new Cell(point, state.blockId, state.properties,
                    logicalRecipeId(state.blockId), blockEntityPayload));
        }
        if (cells.isEmpty()
                || maxX - minX + 1 > width
                || maxY - minY + 1 > height
                || maxZ - minZ + 1 > depth) {
            throw new DecodeFailure(Code.BLOCKS_INVALID);
        }

        if (!root.contains("entities", 9)) {
            throw new DecodeFailure(Code.ENTITY_UNSUPPORTED);
        }
        Tag entitiesValue = root.get("entities");
        if (!(entitiesValue instanceof ListTag rawEntitiesTag)
                || (!rawEntitiesTag.isEmpty() && rawEntitiesTag.getElementType() != 10)) {
            throw new DecodeFailure(Code.ENTITY_UNSUPPORTED);
        }
        if (rawEntitiesTag.size() > MAX_ENTITY_ENTRIES || !rawEntitiesTag.isEmpty()) {
            throw new DecodeFailure(Code.ENTITY_UNSUPPORTED);
        }

        // Vanilla structure NBT has no catalog navigation metadata.  The catalog replaces this
        // neutral anchor with its reviewed anchor while retaining these exact decoded cells.
        return new SchematicBlueprint(
                new Dimensions(width, height, depth), new Point(0, 0, 0), cells, List.of(), List.of());
    }

    private static ParsedState parseState(CompoundTag stateTag) {
        String rawId = stateTag.getString("Name");
        final ResourceLocation id;
        try {
            id = ResourceLocation.parse(rawId);
        } catch (RuntimeException invalidId) {
            throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
        }
        Block block = BuiltInRegistries.BLOCK.get(id);
        if (block == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
            throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
        }
        ResourceLocation registeredId = BuiltInRegistries.BLOCK.getKey(block);
        if (registeredId == null || !registeredId.equals(id)) {
            throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
        }
        LinkedHashMap<String, String> properties = new LinkedHashMap<>();
        if (stateTag.contains("Properties")) {
            if (!stateTag.contains("Properties", 10)) {
                throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
            }
            CompoundTag propertyTag = stateTag.getCompound("Properties");
            if (propertyTag.size() > SchematicBlueprintValidator.MAX_PROPERTIES_PER_CELL) {
                throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
            }
            for (String propertyName : propertyTag.getAllKeys()) {
                if (!propertyTag.contains(propertyName, 8)) {
                    throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
                }
                Property<?> property = block.getStateDefinition().getProperty(propertyName);
                if (property == null) {
                    throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
                }
                String value = propertyTag.getString(propertyName);
                if (value.isBlank()) {
                    throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
                }
                setProperty(block.defaultBlockState(), property, value);
                properties.put(propertyName, value);
            }
        }
        return new ParsedState(id.toString(), properties);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState setProperty(BlockState state, Property<?> property, String value) {
        Optional<?> parsed = property.getValue(value);
        if (parsed.isEmpty()) {
            throw new DecodeFailure(Code.BLOCK_STATE_INVALID);
        }
        return state.setValue((Property) property, (Comparable) parsed.get());
    }

    private static String logicalRecipeId(String blockId) {
        return LOGICAL_RECIPE_PREFIX + blockId.replace(':', '/');
    }

    /** Declared dimensions are extents around the signed structure origin, not a 0-based rebasing. */
    static boolean coordinateWithinDeclaredBounds(Point point, int width, int height, int depth) {
        return point != null
                && point.x() >= 1 - width && point.x() < width
                && point.y() >= 1 - height && point.y() < height
                && point.z() >= 1 - depth && point.z() < depth;
    }

    private static Code blockEntityCode(BlockEntityPayloadBridge.DecodeCode code) {
        return switch (code) {
            case PAYLOAD_TOO_LARGE -> Code.BLOCK_ENTITY_PAYLOAD_TOO_LARGE;
            case EXECUTABLE_FIELD, UNKNOWN_FIELD, UNSAFE_PAYLOAD -> Code.BLOCK_ENTITY_UNSAFE;
            case INVALID_TAG, MISSING_ID, HOST_MISMATCH -> Code.BLOCK_ENTITY_MALFORMED;
            case UNKNOWN_TYPE, POLICY_DENIED, ADAPTER_FAILURE -> Code.BLOCK_ENTITY_UNSUPPORTED;
        };
    }

    private static ListTag exactIntList(
            CompoundTag parent, String key, int expectedSize, Code failureCode) {
        if (!parent.contains(key, 9)) {
            throw new DecodeFailure(failureCode);
        }
        ListTag list = parent.getList(key, 3);
        if (list.size() != expectedSize || (!list.isEmpty() && list.getElementType() != 3)) {
            throw new DecodeFailure(failureCode);
        }
        return list;
    }

    private static void validateTagTree(Tag tag, int depth, NbtBudget budget) {
        if (tag == null || depth > MAX_NBT_DEPTH || ++budget.nodes > MAX_NBT_NODES) {
            throw new DecodeFailure(Code.NBT_TOO_LARGE);
        }
        budget.add(8L);
        if (tag instanceof CompoundTag compound) {
            if (compound.size() > MAX_NBT_COLLECTION_ENTRIES) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            for (String key : compound.getAllKeys()) {
                boundedString(key);
                budget.add(4L + key.getBytes(StandardCharsets.UTF_8).length);
                validateTagTree(compound.get(key), depth + 1, budget);
            }
        } else if (tag instanceof ListTag list) {
            if (list.size() > MAX_NBT_COLLECTION_ENTRIES) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            budget.add(4L + 4L * list.size());
            for (int index = 0; index < list.size(); index++) {
                validateTagTree(list.get(index), depth + 1, budget);
            }
        } else if (tag instanceof StringTag string) {
            boundedString(string.getAsString());
            budget.add(4L + string.getAsString().getBytes(StandardCharsets.UTF_8).length);
        } else if (tag instanceof ByteArrayTag bytes) {
            int length = bytes.getAsByteArray().length;
            if (length > MAX_NBT_ARRAY_ENTRIES) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            budget.add(4L + length);
        } else if (tag instanceof IntArrayTag ints) {
            int length = ints.getAsIntArray().length;
            if (length > MAX_NBT_ARRAY_ENTRIES) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            budget.add(4L + 4L * length);
        } else if (tag instanceof LongArrayTag longs) {
            int length = longs.getAsLongArray().length;
            if (length > MAX_NBT_ARRAY_ENTRIES) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            budget.add(4L + 8L * length);
        }
    }

    private static void boundedString(String value) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length > MAX_NBT_STRING_BYTES) {
            throw new DecodeFailure(Code.NBT_TOO_LARGE);
        }
    }

    private static String normalizeDigest(String value) {
        if (value == null) {
            return null;
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip().toLowerCase(Locale.ROOT);
        return normalized.matches("[0-9a-f]{64}") ? normalized : null;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            hex.append(Character.forDigit(value & 0x0f, 16));
        }
        return hex.toString();
    }

    private static String reason(Code code) {
        return switch (code) {
            case SUCCESS -> "ok";
            case INVALID_ARGUMENT -> "invalid_argument";
            case RESOURCE_NOT_ALLOWLISTED -> "resource_not_allowlisted";
            case RESOURCE_UNAVAILABLE -> "resource_unavailable";
            case RESOURCE_OPEN_FAILED -> "resource_open_failed";
            case COMPRESSED_TOO_LARGE -> "compressed_too_large";
            case COMPRESSED_INVALID -> "compressed_invalid";
            case DECOMPRESSED_TOO_LARGE -> "decompressed_too_large";
            case NBT_TOO_LARGE -> "nbt_too_large";
            case NBT_MALFORMED -> "nbt_malformed";
            case NBT_TRAILING_DATA -> "nbt_trailing_data";
            case MISSING_DATA_VERSION -> "missing_data_version";
            case FUTURE_DATA_VERSION -> "future_data_version";
            case DATAFIX_FAILED -> "datafix_failed";
            case STRUCTURE_SCHEMA_INVALID -> "structure_schema_invalid";
            case SIZE_INVALID -> "size_invalid";
            case PALETTE_INVALID -> "palette_invalid";
            case BLOCKS_INVALID -> "blocks_invalid";
            case BLOCK_STATE_INVALID -> "block_state_invalid";
            case BLOCK_ENTITY_UNSUPPORTED -> "block_entity_unsupported";
            case BLOCK_ENTITY_MALFORMED -> "block_entity_malformed";
            case BLOCK_ENTITY_UNSAFE -> "block_entity_unsafe";
            case BLOCK_ENTITY_PAYLOAD_TOO_LARGE -> "block_entity_payload_too_large";
            case ENTITY_UNSUPPORTED -> "entity_unsupported";
            case BLUEPRINT_INVALID -> "blueprint_invalid";
            case EXPECTED_HASH_INVALID -> "expected_hash_invalid";
            case HASH_MISMATCH -> "hash_mismatch";
            case INTERNAL_FAILURE -> "internal_failure";
        };
    }

    private record ParsedState(String blockId, Map<String, String> properties) {
    }

    private static final class NbtBudget {
        private final long maximum;
        private int nodes;

        private long bytes;

        private NbtBudget(long maximum) {
            this.maximum = maximum;
        }

        private void add(long amount) {
            try {
                bytes = Math.addExact(bytes, amount);
            } catch (ArithmeticException overflow) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
            if (bytes > maximum) {
                throw new DecodeFailure(Code.NBT_TOO_LARGE);
            }
        }
    }

    private static final class DecodeFailure extends RuntimeException {
        private final Code code;

        private DecodeFailure(Code code) {
            this.code = code;
        }
    }

    private static final class LimitExceededException extends IOException {
        private final boolean compressed;

        private LimitExceededException(boolean compressed) {
            this.compressed = compressed;
        }
    }

    private static class CappedInputStream extends FilterInputStream {
        private final long maximum;
        private final boolean compressed;
        private long count;

        private CappedInputStream(InputStream input, long maximum, boolean compressed) {
            super(input);
            this.maximum = maximum;
            this.compressed = compressed;
        }

        @Override
        public int read() throws IOException {
            if (count >= maximum) {
                if (super.read() != -1) {
                    throw new LimitExceededException(compressed);
                }
                return -1;
            }
            int value = super.read();
            if (value != -1) {
                count++;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (count >= maximum) {
                if (super.read() != -1) {
                    throw new LimitExceededException(compressed);
                }
                return -1;
            }
            int allowed = (int) Math.min((long) length, maximum - count);
            int read = super.read(bytes, offset, allowed);
            if (read > 0) {
                count += read;
            }
            return read;
        }
    }

    private static final class CappedDigestInputStream extends CappedInputStream {
        private final MessageDigest digest;

        private CappedDigestInputStream(InputStream input, long maximum, MessageDigest digest) {
            super(input, maximum, true);
            this.digest = digest;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value != -1) {
                digest.update((byte) value);
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = super.read(bytes, offset, length);
            if (read > 0) {
                digest.update(bytes, offset, read);
            }
            return read;
        }
    }
}
