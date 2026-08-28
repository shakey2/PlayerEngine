package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ComponentFingerprint;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Bounded, namespace-neutral conversion between Minecraft item registry identities and R1 keys. */
public final class MinecraftResourceKeyAdapter {

    public static final String ITEM_REGISTRY_ID = "minecraft:item";
    public static final String BLOCK_STATE_REGISTRY_ID = "minecraft:block_state";
    public static final String BLOCK_ENTITY_PAYLOAD_REGISTRY_ID = "minecraft:block_entity_payload";

    /** Component id used for the bounded, exact item-tag identity below. */
    public static final String ITEM_TAG_COMPONENT_ID = "minecraft:item_tag";

    /** Limits for saved item identity residue; raw values are rejected before they become identity. */
    static final int MAX_ITEM_TAG_DEPTH = 16;
    static final int MAX_ITEM_TAG_BYTES = 2_048;
    static final int MAX_ITEM_TAG_STRING_BYTES = 1_024;
    static final int MAX_ITEM_TAG_LIST_ELEMENTS = 256;
    static final int MAX_ITEM_TAG_COMPOUND_ENTRIES = 256;
    static final int MAX_ITEM_TAG_ARRAY_ELEMENTS = 512;
    private static final String FORGE_CAPS_KEY = "ForgeCaps";

    public ResourceKey key(Item item) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(Objects.requireNonNull(item, "item"));
        if (id == null) {
            throw new IllegalArgumentException("item is not present in the built-in item registry");
        }
        return ResourceKey.simple(ITEM_REGISTRY_ID, id.toString());
    }

    /**
     * Resolves an item stack without a registry provider only when it has no explicit component patch.
     * Component-bearing stacks must use {@link #key(HolderLookup.Provider, ItemStack)} so their
     * registry-backed values can be encoded exactly.
     */
    public ResourceKey key(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) throw new IllegalArgumentException("empty stack has no resource identity");
        if (!stack.getComponentsPatch().isEmpty()) {
            throw new IllegalArgumentException("component-bearing stack requires registry provider");
        }
        return key(stack.getItem());
    }

    /**
     * Registry-aware exact item identity. The saved 1.21 representation is bounded and canonicalized;
     * the lowercase registry id and quantity fields are transport metadata, not identity.
     */
    public ResourceKey key(HolderLookup.Provider registries, ItemStack stack) {
        Objects.requireNonNull(registries, "registries");
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) throw new IllegalArgumentException("empty stack has no resource identity");
        rejectTransientComponents(stack.getComponentsPatch());
        ResourceKey base = key(stack.getItem());
        Tag saved = stack.save(registries);
        if (!(saved instanceof CompoundTag compound)) {
            throw new IllegalArgumentException("saved item stack is not a compound tag");
        }
        CompoundTag residue = compound.copy();
        residue.remove("id");
        residue.remove("count");
        if (residue.isEmpty()) return base;
        String fingerprint = itemTagFingerprint(residue);
        return new ResourceKey(base.registryId(), base.resourceId(),
                new ComponentFingerprint(java.util.List.of(
                        new ComponentFingerprint.Entry(ITEM_TAG_COMPONENT_ID, fingerprint))));
    }

    public ResourceSelector.Exact selector(Item item) {
        return new ResourceSelector.Exact(key(item));
    }

    /** Resolves only simple item keys; arbitrary component fingerprints are never discarded. */
    public Optional<Item> item(ResourceKey key) {
        Objects.requireNonNull(key, "key");
        if (!ITEM_REGISTRY_ID.equals(key.registryId())
                || !ComponentFingerprint.empty().equals(key.componentFingerprint())) {
            return Optional.empty();
        }
        ResourceLocation id = ResourceLocation.tryParse(key.resourceId());
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return Optional.empty();
        return Optional.of(BuiltInRegistries.ITEM.get(id));
    }

    /** Conservative remaining durability capacity for one physical stack. */
    public long remainingDurabilityPerUnit(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty() || !stack.isDamageableItem()) return 0L;
        return Math.max(0, stack.getMaxDamage() - stack.getDamageValue());
    }

    public boolean carriesDurability(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        return !stack.isEmpty() && stack.isDamageableItem();
    }

    /** Exact registry identity plus the sorted vanilla property vector for one block state. */
    public ResourceKey key(BlockState state) {
        Objects.requireNonNull(state, "state");
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) throw new IllegalArgumentException("block is not present in the built-in registry");
        return new ResourceKey(BLOCK_STATE_REGISTRY_ID, id.toString(),
                new ComponentFingerprint(java.util.List.of(
                        new ComponentFingerprint.Entry("minecraft:state", stateFingerprint(state)))));
    }

    /** Stable, bounded state fingerprint; no NBT or diagnostic text is retained. */
    public String stateFingerprint(BlockState state) {
        Objects.requireNonNull(state, "state");
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) throw new IllegalArgumentException("block is not present in the built-in registry");
        StringBuilder canonical = new StringBuilder(id.toString());
        state.getValues().entrySet().stream()
                .sorted(java.util.Comparator.comparing(entry -> entry.getKey().getName()))
                .forEach(entry -> canonical.append('|').append(entry.getKey().getName())
                        .append('=').append(entry.getValue()));
        return sha256(canonical.toString());
    }

    /** Bounded payload identity supplied by the WS1 block-entity bridge. */
    public ResourceKey blockEntityPayloadKey(String blockEntityTypeId, String payloadFingerprint) {
        return new ResourceKey(BLOCK_ENTITY_PAYLOAD_REGISTRY_ID,
                requireNamespaced(blockEntityTypeId, "blockEntityTypeId"),
                new ComponentFingerprint(java.util.List.of(
                        new ComponentFingerprint.Entry("minecraft:payload", requireFingerprint(payloadFingerprint)))));
    }

    /** Type-only identity for a live block entity when no payload is being transferred. */
    public ResourceKey key(BlockEntity entity) {
        Objects.requireNonNull(entity, "entity");
        ResourceLocation id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        if (id == null) throw new IllegalArgumentException("block entity type is not registered");
        return ResourceKey.simple(BLOCK_ENTITY_PAYLOAD_REGISTRY_ID, id.toString());
    }

    /** Converts only the bridge's bounded semantic payload algebra; unbounded metadata is rejected. */
    public Optional<ResourceKey> key(BlockEntityPayloadBridge.Payload payload) {
        if (payload == null || payload.safetyClass() == BlockEntityPayloadBridge.SafetyClass.UNSAFE_DENIED) {
            return Optional.empty();
        }
        try {
            return Optional.of(blockEntityPayloadKey(payload.blockEntityId(), payloadFingerprint(payload)));
        } catch (RuntimeException ignored) {
            // A payload with no bounded bridge identity is unsupported, never guessed.
        }
        return Optional.empty();
    }

    /** Legacy object boundary retained for existing custody callers; only typed payloads pass. */
    public Optional<ResourceKey> key(Object payload) {
        return payload instanceof BlockEntityPayloadBridge.Payload typed ? key(typed) : Optional.empty();
    }

    private static void rejectTransientComponents(DataComponentPatch patch) {
        Objects.requireNonNull(patch, "patch");
        for (var entry : patch.entrySet()) {
            if (entry.getKey().isTransient()) {
                throw new IllegalArgumentException("transient item component is unsupported");
            }
        }
    }

    private static String payloadFingerprint(BlockEntityPayloadBridge.Payload payload) {
        StringBuilder canonical = new StringBuilder();
        appendBounded(canonical, payload.blockEntityId());
        appendBounded(canonical, payload.adapterId());
        appendBounded(canonical, payload.safetyClass().name());
        appendValue(canonical, payload.semanticData(), 0);
        return sha256(canonical.toString());
    }

    private static void appendValue(
            StringBuilder output, BlockEntityPayloadBridge.Value value, int depth) {
        if (depth > 16) throw new IllegalArgumentException("payload depth out of bounds");
        if (value instanceof BlockEntityPayloadBridge.BooleanValue bool) {
            appendBounded(output, bool.value() ? "b:1" : "b:0");
        } else if (value instanceof BlockEntityPayloadBridge.LongValue number) {
            appendBounded(output, "l:" + number.value());
        } else if (value instanceof BlockEntityPayloadBridge.StringValue text) {
            appendBounded(output, "s:" + text.value());
        } else if (value instanceof BlockEntityPayloadBridge.BytesValue bytes) {
            output.append("x:");
            for (byte entry : bytes.value()) {
                appendBounded(output, Integer.toHexString(Byte.toUnsignedInt(entry)));
            }
        } else if (value instanceof BlockEntityPayloadBridge.ListValue list) {
            appendBounded(output, "[");
            for (BlockEntityPayloadBridge.Value child : list.values()) {
                appendValue(output, child, depth + 1);
            }
            appendBounded(output, "]");
        } else if (value instanceof BlockEntityPayloadBridge.MapValue map) {
            appendBounded(output, "{");
            map.values().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                    .forEach(entry -> {
                        appendBounded(output, entry.getKey());
                        appendValue(output, entry.getValue(), depth + 1);
                    });
            appendBounded(output, "}");
        } else {
            throw new IllegalArgumentException("unknown payload value");
        }
    }

    private static void appendBounded(StringBuilder output, String value) {
        if (value == null || value.length() > 65_536
                || output.length() > 65_536 - value.length()) {
            throw new IllegalArgumentException("payload fingerprint exceeds bound");
        }
        output.append(value.length()).append(':').append(value).append(';');
    }

    private static String sha256(String canonical) {
        return sha256(canonical.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] canonical) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String itemTagFingerprint(CompoundTag tag) {
        BoundedNbtWriter writer = new BoundedNbtWriter();
        writer.writeTag(tag, 0);
        return sha256(writer.toByteArray());
    }

    /** Canonical, type-preserving, bounded NBT encoder; compound key order is never map order. */
    private static final class BoundedNbtWriter {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        void writeTag(Tag tag, int depth) {
            Objects.requireNonNull(tag, "tag");
            if (depth > MAX_ITEM_TAG_DEPTH) {
                throw new IllegalArgumentException("item tag depth exceeds bound");
            }
            writeByte(tag.getId());
            switch (tag.getId()) {
                case Tag.TAG_END -> throw new IllegalArgumentException("end tag is unsupported");
                case Tag.TAG_BYTE -> writeByte(((ByteTag) tag).getAsByte());
                case Tag.TAG_SHORT -> writeShort(((ShortTag) tag).getAsShort());
                case Tag.TAG_INT -> writeInt(((IntTag) tag).getAsInt());
                case Tag.TAG_LONG -> writeLong(((LongTag) tag).getAsLong());
                case Tag.TAG_FLOAT -> writeInt(Float.floatToIntBits(((FloatTag) tag).getAsFloat()));
                case Tag.TAG_DOUBLE -> writeLong(Double.doubleToLongBits(((DoubleTag) tag).getAsDouble()));
                case Tag.TAG_BYTE_ARRAY -> writeByteArray((ByteArrayTag) tag);
                case Tag.TAG_STRING -> writeString(((StringTag) tag).getAsString());
                case Tag.TAG_LIST -> writeList((ListTag) tag, depth);
                case Tag.TAG_COMPOUND -> writeCompound((CompoundTag) tag, depth);
                case Tag.TAG_INT_ARRAY -> writeIntArray((IntArrayTag) tag);
                case Tag.TAG_LONG_ARRAY -> writeLongArray((LongArrayTag) tag);
                default -> throw new IllegalArgumentException("unsupported item tag type");
            }
        }

        byte[] toByteArray() {
            return output.toByteArray();
        }

        private void writeCompound(CompoundTag compound, int depth) {
            if (compound.getAllKeys().size() > MAX_ITEM_TAG_COMPOUND_ENTRIES) {
                throw new IllegalArgumentException("item tag compound exceeds bound");
            }
            ArrayList<String> keys = new ArrayList<>(compound.getAllKeys());
            keys.sort(MinecraftResourceKeyAdapter::compareUnsignedUtf8);
            writeInt(keys.size());
            for (String key : keys) {
                if (isUnsupportedCapabilityKey(key)) {
                    throw new IllegalArgumentException("ForgeCaps item data is unsupported");
                }
                writeString(key);
                Tag child = compound.get(key);
                if (child == null) throw new IllegalArgumentException("item tag contains null value");
                writeTag(child, depth + 1);
            }
        }

        private void writeList(ListTag list, int depth) {
            if (list.size() > MAX_ITEM_TAG_LIST_ELEMENTS) {
                throw new IllegalArgumentException("item tag list exceeds bound");
            }
            int elementType = Byte.toUnsignedInt(list.getElementType());
            writeByte(elementType);
            writeInt(list.size());
            for (int i = 0; i < list.size(); i++) {
                Tag child = list.get(i);
                if (child == null || Byte.toUnsignedInt(child.getId()) != elementType) {
                    throw new IllegalArgumentException("item tag list is not homogeneous");
                }
                writeTag(child, depth + 1);
            }
        }

        private void writeByteArray(ByteArrayTag tag) {
            checkArraySize(tag.size());
            byte[] values = tag.getAsByteArray();
            writeInt(values.length);
            writeBytes(values);
        }

        private void writeIntArray(IntArrayTag tag) {
            checkArraySize(tag.size());
            int[] values = tag.getAsIntArray();
            writeInt(values.length);
            for (int value : values) writeInt(value);
        }

        private void writeLongArray(LongArrayTag tag) {
            checkArraySize(tag.size());
            long[] values = tag.getAsLongArray();
            writeInt(values.length);
            for (long value : values) writeLong(value);
        }

        private void checkArraySize(int size) {
            if (size > MAX_ITEM_TAG_ARRAY_ELEMENTS) {
                throw new IllegalArgumentException("item tag array exceeds bound");
            }
        }

        private void writeString(String value) {
            Objects.requireNonNull(value, "item tag string");
            if (value.length() > MAX_ITEM_TAG_STRING_BYTES) {
                throw new IllegalArgumentException("item tag string exceeds bound");
            }
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_ITEM_TAG_STRING_BYTES) {
                throw new IllegalArgumentException("item tag string exceeds bound");
            }
            writeInt(bytes.length);
            writeBytes(bytes);
        }

        private void writeByte(int value) {
            ensureCapacity(1);
            output.write(value & 0xff);
        }

        private void writeShort(short value) {
            writeByte(value >>> 8);
            writeByte(value);
        }

        private void writeInt(int value) {
            writeByte(value >>> 24);
            writeByte(value >>> 16);
            writeByte(value >>> 8);
            writeByte(value);
        }

        private void writeLong(long value) {
            writeInt((int) (value >>> 32));
            writeInt((int) value);
        }

        private void writeBytes(byte[] values) {
            ensureCapacity(values.length);
            output.write(values, 0, values.length);
        }

        private void ensureCapacity(int additional) {
            if (additional < 0 || output.size() > MAX_ITEM_TAG_BYTES - additional) {
                throw new IllegalArgumentException("item tag fingerprint exceeds bound");
            }
        }
    }

    private static String requireNamespaced(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException(field + " must be a namespaced id");
        }
        return value;
    }

    private static int compareUnsignedUtf8(String left, String right) {
        byte[] leftBytes = left.getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = right.getBytes(StandardCharsets.UTF_8);
        int shared = Math.min(leftBytes.length, rightBytes.length);
        for (int index = 0; index < shared; index++) {
            int comparison = Integer.compare(
                    Byte.toUnsignedInt(leftBytes[index]), Byte.toUnsignedInt(rightBytes[index]));
            if (comparison != 0) return comparison;
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    }

    private static boolean isUnsupportedCapabilityKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT);
        return FORGE_CAPS_KEY.toLowerCase(Locale.ROOT).equals(normalized)
                || "capabilities".equals(normalized)
                || "forgedata".equals(normalized);
    }

    private static String requireFingerprint(String value) {
        Objects.requireNonNull(value, "payloadFingerprint");
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("payloadFingerprint must be SHA-256");
        }
        return value;
    }
}
