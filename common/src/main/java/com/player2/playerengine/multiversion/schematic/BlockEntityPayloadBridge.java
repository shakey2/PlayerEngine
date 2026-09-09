package com.player2.playerengine.multiversion.schematic;

import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation;
import com.player2.playerengine.tasks.construction.schematic.BlockEntityPayloadContentRuntime;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Collections;
import java.util.LinkedHashMap;
import com.mojang.serialization.DynamicOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BannerPattern;
import net.minecraft.world.level.block.entity.BannerPatternLayers;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;

/**
 * Version seam for reviewed block-entity structural metadata and paid contents.
 *
 * <p>The common blueprint stores only the bounded semantic value tree below. Raw NBT, coordinates,
 * loot fields, and inventory contents are never blueprint authority. Per-Minecraft-version
 * adapters decode, rotate, apply, and verify an allowlisted payload explicitly.</p>
 */
public final class BlockEntityPayloadBridge {
    public static final int MAX_PAYLOAD_DEPTH = 16;
    public static final int MAX_PAYLOAD_VALUES = 4_096;
    public static final int MAX_PAYLOAD_BYTES = 65_536;
    public static final int MAX_PAYLOAD_STRING_BYTES = 4_096;
    public static final int MAX_PAYLOAD_MAP_ENTRIES = 4_096;
    public static final int MAX_INVENTORY_STACKS = 256;
    public static final int MAX_INVENTORY_SLOT = 4_095;
    public static final int SHULKER_SLOT_COUNT = 27;
    private static final int MAX_SHULKER_SLOT = SHULKER_SLOT_COUNT - 1;
    public static final int MAX_INVENTORY_COUNT = 127;
    public static final int MAX_STACK_TAG_DEPTH = 16;
    public static final int MAX_STACK_TAG_VALUES = 4_096;
    public static final int MAX_STACK_TAG_BYTES = 65_536;

    private static final String ENCHANTING_TABLE_ID = "minecraft:enchanting_table";
    private static final String ENCHANTING_TABLE_ADAPTER_ID =
            "playerengine:empty-enchanting-table-v1";
    private static final String SIGN_ID = "minecraft:sign";
    private static final String SIGN_ADAPTER_ID = "playerengine:safe-sign-metadata-v1";
    private static final String HANGING_SIGN_ID = "minecraft:hanging_sign";
    private static final String HANGING_SIGN_ADAPTER_ID =
            "playerengine:safe-hanging-sign-metadata-v1";
    private static final String BANNER_ID = "minecraft:banner";
    private static final String BANNER_ADAPTER_ID = "playerengine:safe-banner-metadata-v1";
    private static final String DECORATED_POT_ID = "minecraft:decorated_pot";
    private static final String DECORATED_POT_ADAPTER_ID =
            "playerengine:safe-decorated-pot-metadata-v1";
    private static final String SHULKER_BOX_ID = "minecraft:shulker_box";
    private static final String SHULKER_BOX_ADAPTER_ID =
            "playerengine:exact-shulker-contents-v1";
    private static final int MAX_SIGN_LINE_BYTES = 256;
    private static final int MAX_CUSTOM_NAME_BYTES = 256;
    private static final Set<String> EMPTY_ENCHANTING_TABLE_KEYS = Set.of("id");
    private static final Set<String> STRUCTURAL_METADATA_KEYS = Set.of("x", "y", "z");
    private static final Set<String> UNSAFE_STACK_KEYS = Set.of(
            "command", "commands", "autocommand", "loottable", "loottableseed",
            "spawndata", "spawnpotentials", "structure", "jigsaw", "entities", "entity", "entitytag",
            "capabilities", "forgecaps", "forgedata", "neoforgedata", "neoforge:attachments",
            "blockentitytag", "beacondata");
    private static final Set<String> WHOLESALE_APPLY_KEYS = Set.of(
            "items", "inventory", "loot", "loottable", "loottableseed", "command",
            "commands", "spawndata", "spawnpotentials", "neoforgedata", "neoforge:attachments");
    private static final Set<String> UNSAFE_ROOT_POLICY_FIELDS = Set.of(
            "NeoForgeData", "neoforge:attachments", "components");
    private static final Set<String> UNSAFE_COMPONENT_IDS = Set.of(
            "minecraft:entity_data", "minecraft:bucket_entity_data", "minecraft:block_entity_data",
            "minecraft:container", "minecraft:bundle_contents", "minecraft:charged_projectiles",
            "minecraft:container_loot");
    private static final Set<String> REVIEWED_REJECTED_EXECUTABLE_FIELDS = Set.of(
            "Command", "auto", "conditionMet", "powered", "LootTable", "LootTableSeed",
            "SpawnData", "SpawnPotentials", "ForgeCaps", "ForgeData", "Capabilities",
            "NeoForgeData", "neoforge:attachments", "components");

    private static final Adapter EMPTY_ENCHANTING_TABLE_ADAPTER =
            new EmptyEnchantingTableAdapter();
    private static final Adapter SIGN_ADAPTER = new SignAdapter(false);
    private static final Adapter HANGING_SIGN_ADAPTER = new SignAdapter(true);
    private static final Adapter BANNER_ADAPTER = new BannerAdapter();
    private static final Adapter DECORATED_POT_ADAPTER = new DecoratedPotAdapter();
    private static final Adapter SHULKER_BOX_ADAPTER = new ShulkerBoxAdapter();
    private static final Map<String, Adapter> ADAPTERS = Map.of(
            ENCHANTING_TABLE_ID, EMPTY_ENCHANTING_TABLE_ADAPTER,
            SIGN_ID, SIGN_ADAPTER,
            HANGING_SIGN_ID, HANGING_SIGN_ADAPTER,
            BANNER_ID, BANNER_ADAPTER,
            DECORATED_POT_ID, DECORATED_POT_ADAPTER,
            SHULKER_BOX_ID, SHULKER_BOX_ADAPTER);

    private BlockEntityPayloadBridge() {
    }

    public enum SafetyClass {
        SAFE_METADATA,
        PAID_INVENTORY_CONTENTS,
        UNSAFE_DENIED
    }

    /** Fixed decode/quarantine categories; messages intentionally contain no source data. */
    public enum DecodeCode {
        INVALID_TAG,
        MISSING_ID,
        UNKNOWN_TYPE,
        POLICY_DENIED,
        HOST_MISMATCH,
        UNKNOWN_FIELD,
        EXECUTABLE_FIELD,
        PAYLOAD_TOO_LARGE,
        UNSAFE_PAYLOAD,
        ADAPTER_FAILURE
    }

    /** Internal typed failure used by the strict structure loader and self-tests. */
    public static final class DecodeException extends IllegalArgumentException {
        private final DecodeCode code;

        private DecodeException(DecodeCode code) {
            super(code.name().toLowerCase(Locale.ROOT));
            this.code = Objects.requireNonNull(code, "code");
        }

        public DecodeCode code() {
            return code;
        }
    }

    /** Closed value algebra used by blueprint-v1's policy-owned semantic encoder. */
    public sealed interface Value permits BooleanValue, LongValue, StringValue,
            BytesValue, ListValue, MapValue {
    }

    public record BooleanValue(boolean value) implements Value {
    }

    public record LongValue(long value) implements Value {
    }

    public record StringValue(String value) implements Value {
        public StringValue {
            value = normalizeAllowEmpty(value, "string value");
            if (utf8Length(value) > MAX_PAYLOAD_STRING_BYTES) {
                throw new IllegalArgumentException("string value too large");
            }
        }
    }

    public record BytesValue(byte[] value) implements Value {
        public BytesValue {
            value = value == null ? new byte[0] : Arrays.copyOf(value, value.length);
            if (value.length > MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("byte value too large");
            }
        }

        @Override
        public byte[] value() {
            return Arrays.copyOf(value, value.length);
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof BytesValue bytes && Arrays.equals(value, bytes.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }
    }

    public record ListValue(List<Value> values) implements Value {
        public ListValue {
            values = immutableValues(values);
        }
    }

    public record MapValue(Map<String, Value> values) implements Value {
        public MapValue {
            if (values == null) {
                values = Map.of();
            } else {
                if (values.size() > MAX_PAYLOAD_MAP_ENTRIES) {
                    throw new IllegalArgumentException("map value too large");
                }
                LinkedHashMap<String, Value> copy = new LinkedHashMap<>();
                for (Map.Entry<String, Value> entry : values.entrySet()) {
                    String key = normalize(entry.getKey(), "map key");
                    if (utf8Length(key) > MAX_PAYLOAD_STRING_BYTES) {
                        throw new IllegalArgumentException("map key too large");
                    }
                    Value prior = copy.putIfAbsent(key,
                            Objects.requireNonNull(entry.getValue(), "map value"));
                    if (prior != null) {
                        throw new IllegalArgumentException("duplicate normalized map key");
                    }
                }
                values = Collections.unmodifiableMap(copy);
            }
        }
    }

    /** Immutable, version-independent payload pinned into the semantic blueprint fingerprint. */
    public record Payload(
            String blockEntityId,
            String adapterId,
            SafetyClass safetyClass,
            MapValue semanticData) {
        public Payload {
            blockEntityId = normalizeIdentifier(blockEntityId, "block entity id");
            adapterId = normalizeIdentifier(adapterId, "adapter id");
            safetyClass = Objects.requireNonNull(safetyClass, "safetyClass");
            semanticData = semanticData == null ? new MapValue(Map.of()) : semanticData;
            validateValue(semanticData, 0, new ValueBudget());
        }
    }

    /** Frozen policy metadata returned by each executable adapter. */
    public record AdapterPolicy(
            String classification,
            String blockEntityTypeId,
            Set<String> compatibleHostBlocks,
            Set<String> acceptedStructuralFields,
            Set<String> rejectedExecutableFields,
            int maximumSemanticPayloadBytes,
            String semanticNormalizer,
            String cardinalRotationAdapter,
            String versionApplyMethod,
            String liveVerifier,
            List<String> inventorySlotSchema,
            String exactContentCostRule,
            String freeBuildingBehavior,
            String fixture) {
        public AdapterPolicy {
            if (!Set.of("SURVIVAL_RECIPE", "OPERATOR_FREE_BUILD", "UNSAFE_DENIED")
                    .contains(classification)) {
                throw new IllegalArgumentException("invalid policy classification");
            }
            blockEntityTypeId = normalizeIdentifier(blockEntityTypeId, "block entity type id");
            compatibleHostBlocks = immutableIdentifiers(compatibleHostBlocks, "host block id");
            acceptedStructuralFields = immutableFields(
                    acceptedStructuralFields, "accepted structural field");
            rejectedExecutableFields = immutableFields(
                    rejectedExecutableFields, "rejected executable field");
            if (!Collections.disjoint(acceptedStructuralFields, rejectedExecutableFields)) {
                throw new IllegalArgumentException("policy field is both accepted and rejected");
            }
            if (maximumSemanticPayloadBytes < 0
                    || maximumSemanticPayloadBytes > MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("invalid policy payload cap");
            }
            semanticNormalizer = normalizeToken(semanticNormalizer, "semantic normalizer");
            cardinalRotationAdapter = normalizeToken(
                    cardinalRotationAdapter, "cardinal rotation adapter");
            versionApplyMethod = normalizeToken(versionApplyMethod, "version apply method");
            liveVerifier = normalizeToken(liveVerifier, "live verifier");
            inventorySlotSchema = immutableTokens(inventorySlotSchema, "inventory slot field");
            exactContentCostRule = normalizeToken(exactContentCostRule, "content cost rule");
            freeBuildingBehavior = normalizeToken(freeBuildingBehavior, "free-building behavior");
            fixture = normalizeToken(fixture, "fixture");
        }
    }

    /** Exact bounded item identity plus canonical safe tag data for later stack reconstruction. */
    public record InventoryStack(
            int slot,
            String itemId,
            int count,
            String stackFingerprintSha256,
            CompoundTag canonicalItemTag) {
        public InventoryStack {
            if (slot < 0 || slot > MAX_INVENTORY_SLOT) {
                throw new IllegalArgumentException("inventory slot out of range");
            }
            itemId = normalizeIdentifier(itemId, "inventory item id");
            if (count <= 0 || count > MAX_INVENTORY_COUNT) {
                throw new IllegalArgumentException("inventory count out of range");
            }
            canonicalItemTag = canonicalItemTag == null ? new CompoundTag() : canonicalItemTag.copy();
            validateStackTag(canonicalItemTag, 0, new StackTagBudget(), false, true);
            if (containsWholesaleApplyField(canonicalItemTag)) {
                throw failure(DecodeCode.EXECUTABLE_FIELD);
            }
            validateItemCount(itemId, canonicalItemTag, count);
            stackFingerprintSha256 = normalizeDigest(stackFingerprintSha256);
            if (!stackFingerprint(itemId, canonicalItemTag).equals(stackFingerprintSha256)) {
                throw new IllegalArgumentException("stack fingerprint does not match canonical tag");
            }
        }

        public InventoryStack(int slot, String itemId, int count, String stackFingerprintSha256) {
            this(slot, itemId, count, stackFingerprintSha256, new CompoundTag());
        }

        @Override
        public CompoundTag canonicalItemTag() {
            return canonicalItemTag.copy();
        }
    }

    public record InventoryContents(List<InventoryStack> stacks) {
        public InventoryContents {
            if (stacks == null || stacks.size() > MAX_INVENTORY_STACKS) {
                throw new IllegalArgumentException("inventory content count out of range");
            }
            ArrayList<InventoryStack> copy = new ArrayList<>();
            HashSet<Integer> slots = new HashSet<>();
            for (InventoryStack stack : stacks) {
                InventoryStack checked = Objects.requireNonNull(stack, "inventory stack");
                if (!slots.add(checked.slot())) {
                    throw new IllegalArgumentException("duplicate inventory slot");
                }
                copy.add(checked);
            }
            copy.sort(Comparator.comparingInt(InventoryStack::slot));
            stacks = List.copyOf(copy);
        }
    }

    /** Result of a typed metadata application; callers decide whether to send the update packet. */
    public record ApplyResult(boolean changed, boolean clientUpdateRequired) {
    }

    /** A branch-specific adapter owns all raw-NBT contact and live application/verification. */
    public interface Adapter {
        String adapterId();

        String blockEntityId();

        Payload decode(CompoundTag boundedStructuralTag);

        Payload rotate(Payload payload, CardinalRotation rotation);

        CompoundTag encode(Payload payload);

        boolean safe(Payload payload);

        default Set<String> compatibleHostBlocks() {
            return Set.of();
        }

        /** Safe metadata adapters publish that clients must be refreshed after an apply. */
        default boolean clientUpdateRequired() {
            return true;
        }

        default AdapterPolicy policy() {
            return defaultPolicy(this);
        }

        default Payload decode(String hostBlockId, CompoundTag boundedStructuralTag) {
            String host = normalizeIdentifier(hostBlockId, "host block id");
            if (!compatibleHostBlocks().contains(host)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return decode(boundedStructuralTag);
        }

        /**
         * Applying block-entity data is type-specific.  A raw {@link BlockEntity#load} default is
         * unsafe for container subclasses because even a metadata-only tag can replace inventory
         * state.  Every registered adapter must therefore opt in with a merge/preserve-safe
         * implementation.
         */
        default void apply(BlockEntity target, Payload payload) {
            throw failure(DecodeCode.POLICY_DENIED);
        }

        /** Legacy seam retained for custom adapters that do not touch registry-aware APIs. */
        default boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        default Payload decode(HolderLookup.Provider registries, CompoundTag boundedStructuralTag) {
            requireProvider(registries);
            return decode(boundedStructuralTag);
        }

        default Payload decode(
                HolderLookup.Provider registries,
                String hostBlockId,
                CompoundTag boundedStructuralTag) {
            requireProvider(registries);
            String host = normalizeIdentifier(hostBlockId, "host block id");
            if (!compatibleHostBlocks().contains(host)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return decode(registries, boundedStructuralTag);
        }

        default CompoundTag encode(HolderLookup.Provider registries, Payload payload) {
            requireProvider(registries);
            return encode(payload);
        }

        default boolean safe(HolderLookup.Provider registries, Payload payload) {
            requireProvider(registries);
            return safe(payload);
        }

        default void apply(HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            apply(target, payload);
        }

        /** 1.21 seam: compares the adapter-owned normalized save with the intended payload. */
        default boolean verify(HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            try {
                CompoundTag encoded = encodeChecked(registries, this, payload);
                if (containsWholesaleApplyField(encoded)) {
                    return false;
                }
                CompoundTag actual = Objects.requireNonNull(target, "target")
                        .saveWithoutMetadata(registries);
                return Arrays.equals(canonicalNbtBytes(actual),
                        canonicalNbtBytes(encoded));
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    public static Payload decode(Adapter adapter, CompoundTag boundedStructuralTag) {
        if (adapter == null || boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        try {
            CompoundTag sanitized = stripCoordinates(boundedStructuralTag);
            validateStackTag(sanitized, 0, new StackTagBudget());
            Payload payload = Objects.requireNonNull(
                    adapter.decode(sanitized), "decoded payload");
            requireAdapterIdentity(adapter, payload);
            requireSafePayload(payload);
            requirePolicyPayload(adapter, payload);
            if (!adapter.safe(payload)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
            return payload;
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    /** Registry-aware decode seam for 1.21 item/component and text codecs. */
    public static Payload decode(
            HolderLookup.Provider registries, Adapter adapter, CompoundTag boundedStructuralTag) {
        requireProvider(registries);
        if (adapter == null || boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        try {
            CompoundTag sanitized = stripCoordinates(boundedStructuralTag);
            validateStackTag(sanitized, 0, new StackTagBudget());
            Payload payload = Objects.requireNonNull(
                    adapter.decode(registries, sanitized), "decoded payload");
            requireAdapterIdentity(adapter, payload);
            requireSafePayload(payload);
            requirePolicyPayload(adapter, payload);
            if (!adapter.safe(registries, payload)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
            return payload;
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    /** Decode only a registered, host-compatible production adapter. */
    public static Payload decode(String hostBlockId, CompoundTag boundedStructuralTag) {
        if (boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (!boundedStructuralTag.contains("id", 8)) {
            throw failure(DecodeCode.MISSING_ID);
        }
        String blockEntityId;
        try {
            blockEntityId = normalizeIdentifier(
                    boundedStructuralTag.getString("id"), "block entity id");
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        Adapter adapter = ADAPTERS.get(blockEntityId);
        if (adapter == null) {
            if (isRegisteredBlockEntity(blockEntityId)) {
                throw failure(DecodeCode.POLICY_DENIED);
            }
            throw failure(DecodeCode.UNKNOWN_TYPE);
        }
        return decode(adapter, hostBlockId, boundedStructuralTag);
    }

    /** Decode only a registered, host-compatible production adapter with explicit registries. */
    public static Payload decode(
            HolderLookup.Provider registries, String hostBlockId, CompoundTag boundedStructuralTag) {
        requireProvider(registries);
        if (boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (!boundedStructuralTag.contains("id", 8)) {
            throw failure(DecodeCode.MISSING_ID);
        }
        String blockEntityId;
        try {
            blockEntityId = normalizeIdentifier(
                    boundedStructuralTag.getString("id"), "block entity id");
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        Adapter adapter = ADAPTERS.get(blockEntityId);
        if (adapter == null) {
            if (isRegisteredBlockEntity(blockEntityId)) {
                throw failure(DecodeCode.POLICY_DENIED);
            }
            throw failure(DecodeCode.UNKNOWN_TYPE);
        }
        return decode(registries, adapter, hostBlockId, boundedStructuralTag);
    }

    public static Payload decode(
            Adapter adapter, String hostBlockId, CompoundTag boundedStructuralTag) {
        if (adapter == null || boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        try {
            String host = normalizeIdentifier(hostBlockId, "host block id");
            if (!adapter.compatibleHostBlocks().contains(host)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return decode(adapter, boundedStructuralTag);
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    public static Payload decode(
            HolderLookup.Provider registries,
            Adapter adapter,
            String hostBlockId,
            CompoundTag boundedStructuralTag) {
        requireProvider(registries);
        if (adapter == null || boundedStructuralTag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        try {
            String host = normalizeIdentifier(hostBlockId, "host block id");
            if (!adapter.compatibleHostBlocks().contains(host)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return decode(registries, adapter, boundedStructuralTag);
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    public static Optional<Adapter> adapterFor(String blockEntityId) {
        if (blockEntityId == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(ADAPTERS.get(normalizeIdentifier(
                    blockEntityId, "block entity id")));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /** Only explicitly reviewed empty hosts may omit their authored block-entity payload. */
    public static Optional<Payload> defaultPayload(String hostBlockId) {
        return ENCHANTING_TABLE_ID.equals(hostBlockId)
                ? Optional.of(EmptyEnchantingTableAdapter.EMPTY) : Optional.empty();
    }

    /** Resolves the executable version adapter from immutable payload identity, never from raw NBT. */
    public static Adapter requireAdapter(Payload payload) {
        if (payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return adapterFor(payload.blockEntityId()).orElseThrow(
                () -> failure(DecodeCode.UNKNOWN_TYPE));
    }

    public static Set<String> registeredAdapterIds() {
        return ADAPTERS.keySet();
    }

    /**
     * Stable digest of the executable normalizer policy set.  The catalog trust gate compares this
     * against the reviewed release value before accepting any resource-pack generation.
     */
    public static String normalizerDigest() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digestString(digest, "playerengine:schematic-normalizer-set-v1");
            ArrayList<Adapter> adapters = new ArrayList<>(ADAPTERS.values());
            adapters.sort(Comparator.comparing(Adapter::blockEntityId));
            for (Adapter adapter : adapters) {
                AdapterPolicy policy = adapter.policy();
                digestString(digest, adapter.adapterId());
                digestString(digest, adapter.blockEntityId());
                digestString(digest, policy.classification());
                ArrayList<String> hosts = new ArrayList<>(policy.compatibleHostBlocks());
                hosts.sort(UNSIGNED_UTF8_ORDER);
                for (String host : hosts) digestString(digest, host);
                digestString(digest, "acceptedStructuralFields");
                ArrayList<String> acceptedFields = new ArrayList<>(policy.acceptedStructuralFields());
                acceptedFields.sort(UNSIGNED_UTF8_ORDER);
                for (String field : acceptedFields) digestString(digest, field);
                digestString(digest, "rejectedExecutableFields");
                ArrayList<String> rejectedFields = new ArrayList<>(policy.rejectedExecutableFields());
                rejectedFields.sort(UNSIGNED_UTF8_ORDER);
                for (String field : rejectedFields) digestString(digest, field);
                digest.update(ByteBuffer.allocate(4)
                        .putInt(policy.maximumSemanticPayloadBytes()).array());
                digestString(digest, policy.semanticNormalizer());
                digestString(digest, policy.cardinalRotationAdapter());
                digestString(digest, policy.versionApplyMethod());
                digestString(digest, policy.liveVerifier());
                for (String field : policy.inventorySlotSchema()) digestString(digest, field);
                digestString(digest, policy.exactContentCostRule());
                digestString(digest, policy.freeBuildingBehavior());
                digestString(digest, policy.fixture());
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            return "";
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    public static Payload rotate(Adapter adapter, Payload payload, CardinalRotation rotation) {
        if (adapter == null || payload == null || rotation == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        requireAdapterIdentity(adapter, payload);
        Payload rotated;
        try {
            rotated = Objects.requireNonNull(adapter.rotate(payload, rotation), "rotated payload");
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        requireAdapterIdentity(adapter, rotated);
        requireSafePayload(rotated);
        requirePolicyPayload(adapter, rotated);
        try {
            if (!adapter.safe(rotated)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        return rotated;
    }

    /** Payload-bound rotation entry point used by placement; supports multiple safe BE adapters. */
    public static Payload rotate(Payload payload, CardinalRotation rotation) {
        Adapter adapter = requireAdapter(payload);
        return rotate(adapter, payload, rotation);
    }

    public static CompoundTag encode(Adapter adapter, Payload payload) {
        return encodeChecked(adapter, payload);
    }

    public static CompoundTag encode(
            HolderLookup.Provider registries, Adapter adapter, Payload payload) {
        return encodeChecked(registries, adapter, payload);
    }

    public static CompoundTag encode(HolderLookup.Provider registries, Payload payload) {
        return encodeChecked(registries, requireAdapter(payload), payload);
    }

    public static void apply(Adapter adapter, BlockEntity target, Payload payload) {
        applyWithResult(adapter, target, payload);
    }

    /** Applies only adapter-owned metadata and reports the required client refresh seam. */
    public static ApplyResult applyWithResult(
            Adapter adapter, BlockEntity target, Payload payload) {
        if (adapter == null || target == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return applyWithResult(requireRegistryAccess(target), adapter, target, payload);
    }

    /** Explicit registry boundary for callers whose block entity is not yet level-attached. */
    public static ApplyResult applyWithResult(
            HolderLookup.Provider registries,
            Adapter adapter,
            BlockEntity target,
            Payload payload) {
        requireProvider(registries);
        if (adapter == null || target == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        requireLiveIdentity(target, payload);
        requireAdapterIdentity(adapter, payload);
        requireSafePayload(payload);
        requirePolicyPayload(adapter, payload);
        try {
            if (!adapter.safe(registries, payload)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        requireLiveApplyPreflight(adapter, target, registries);
        try {
            adapter.apply(registries, target, payload);
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        return new ApplyResult(true, adapter.clientUpdateRequired());
    }

    /** Payload-bound application entry point used by placement; selects the adapter per cell. */
    public static void apply(BlockEntity target, Payload payload) {
        apply(requireAdapter(payload), target, payload);
    }

    public static void apply(
            HolderLookup.Provider registries,
            Adapter adapter,
            BlockEntity target,
            Payload payload) {
        applyWithResult(registries, adapter, target, payload);
    }

    public static void apply(
            HolderLookup.Provider registries, BlockEntity target, Payload payload) {
        applyWithResult(registries, requireAdapter(payload), target, payload);
    }

    /**
     * Receipt-gated atomic decorated-pot seam.  The ordinary adapter path deliberately cannot
     * apply pot decorations: 1.21.1 stores all four sides in one private Decorations record, so a
     * full typed load is only authorized after the content runtime has settled every ingredient.
     */
    public static ApplyResult applyDecoratedPotAtomically(
            BlockEntity target,
            Payload payload,
            BlockEntityPayloadContentRuntime.DecoratedPotRuntime runtime) {
        if (target == null || payload == null || runtime == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return applyDecoratedPotAtomically(
                requireRegistryAccess(target), target, payload, runtime);
    }

    public static ApplyResult applyDecoratedPotAtomically(
            HolderLookup.Provider registries,
            BlockEntity target,
            Payload payload,
            BlockEntityPayloadContentRuntime.DecoratedPotRuntime runtime) {
        requireProvider(registries);
        if (target == null || payload == null || runtime == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        requireLiveIdentity(target, payload);
        requireAdapterIdentity(DECORATED_POT_ADAPTER, payload);
        requireSafePayload(payload);
        requirePolicyPayload(DECORATED_POT_ADAPTER, payload);
        if (!DECORATED_POT_ADAPTER.safe(registries, payload)
                || !runtime.authorizesAtomicApply(payload)) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
        requireLiveApplyPreflight(DECORATED_POT_ADAPTER, target, registries);
        InventoryContents before = runtime.authorizedTargetBefore().orElseThrow(
                () -> failure(DecodeCode.POLICY_DENIED));
        if (!before.equals(readDecoratedPotContents(registries, target))) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
        ((DecoratedPotAdapter) DECORATED_POT_ADAPTER).applyAtomic(registries, target, payload);
        if (!DECORATED_POT_ADAPTER.verify(registries, target, payload)) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        return new ApplyResult(true, true);
    }

    public static boolean verify(Adapter adapter, BlockEntity target, Payload payload) {
        if (adapter == null || target == null || payload == null) {
            return false;
        }
        try {
            return verify(requireRegistryAccess(target), adapter, target, payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static boolean verify(
            HolderLookup.Provider registries,
            Adapter adapter,
            BlockEntity target,
            Payload payload) {
        if (adapter == null || target == null || payload == null) {
            return false;
        }
        try {
            requireProvider(registries);
            requireLiveIdentity(target, payload);
            requireAdapterIdentity(adapter, payload);
            requireSafePayload(payload);
            requirePolicyPayload(adapter, payload);
            if (!adapter.safe(registries, payload)) {
                return false;
            }
            return adapter.verify(registries, target, payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static boolean verify(
            HolderLookup.Provider registries, BlockEntity target, Payload payload) {
        if (payload == null) return false;
        try {
            return verify(registries, requireAdapter(payload), target, payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Payload-bound verification entry point used by placement; selects the adapter per cell. */
    public static boolean verify(BlockEntity target, Payload payload) {
        return verify(requireAdapter(payload), target, payload);
    }

    public static boolean safe(Adapter adapter, Payload payload) {
        if (adapter == null || payload == null
                || payload.safetyClass() == SafetyClass.UNSAFE_DENIED) {
            return false;
        }
        try {
            requireAdapterIdentity(adapter, payload);
            requireSafePayload(payload);
            requirePolicyPayload(adapter, payload);
            return adapter.safe(payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Validates the closed semantic payload before it becomes fingerprint authority. */
    public static void requireSafe(Payload payload) {
        requireSafePayload(payload);
    }

    /**
     * Extract exact paid inventory identity with only bounded safe canonical item components
     * retained.  The registry provider is deliberately explicit: 1.21 item codecs are registry
     * aware and must never be decoded through a null or process-global provider.
     */
    public static InventoryContents extractInventoryContents(
            HolderLookup.Provider registries, CompoundTag parent, String fieldName) {
        requireProvider(registries);
        if (parent == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        String field = normalizeToken(fieldName, "inventory field");
        if (!parent.contains(field)) {
            return new InventoryContents(List.of());
        }
        if (!parent.contains(field, 9)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        Tag rawValue = parent.get(field);
        if (!(rawValue instanceof ListTag rawItems)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (rawItems.size() > MAX_INVENTORY_STACKS) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        if (!rawItems.isEmpty() && rawItems.getElementType() != 10) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        ListTag items = rawItems;
        ArrayList<InventoryStack> stacks = new ArrayList<>(items.size());
        for (int index = 0; index < items.size(); index++) {
            Tag element = items.get(index);
            if (!(element instanceof CompoundTag stack)) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            Set<String> allowed = Set.of("Slot", "id", "count", "components");
            for (String key : stack.getAllKeys()) {
                if (!allowed.contains(key)) {
                    throw unsafeKey(key);
                }
            }
            if (!stack.contains("Slot") || !stack.contains("id", 8)
                    || !stack.contains("count")) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            int slot = boundedNumeric(stack, "Slot", 0, MAX_SHULKER_SLOT);
            int count = boundedNumeric(stack, "count", 1, MAX_INVENTORY_COUNT);
            String itemId = normalizeIdentifier(stack.getString("id"), "inventory item id");
            requireKnownItem(itemId);
            requireShulkerItem(itemId);
            CompoundTag encoded = stack.copy();
            encoded.remove("Slot");
            ItemStack parsed = ItemStack.parse(registries, encoded)
                    .filter(value -> !value.isEmpty())
                    .orElseThrow(() -> failure(DecodeCode.INVALID_TAG));
            if (!itemId.equals(normalizeIdentifier(
                    BuiltInRegistries.ITEM.getKey(parsed.getItem()).toString(), "inventory item id"))) {
                throw failure(DecodeCode.UNKNOWN_TYPE);
            }
            CompoundTag saved = (CompoundTag) parsed.save(registries);
            CompoundTag itemTag = saved.contains("components", 10)
                    ? saved.getCompound("components") : new CompoundTag();
            validateStackTag(itemTag, 0, new StackTagBudget(), false, true);
            if (containsWholesaleApplyField(itemTag)) {
                throw failure(DecodeCode.EXECUTABLE_FIELD);
            }
            validateItemCount(registries, itemId, itemTag, count);
            stacks.add(new InventoryStack(
                    slot, itemId, count, stackFingerprint(registries, itemId, itemTag), itemTag));
        }
        return new InventoryContents(stacks);
    }

    /** Raw 1.21 inventory decoding without a registry provider is intentionally fail-closed. */
    public static InventoryContents extractInventoryContents(
            CompoundTag parent, String fieldName) {
        if (parent == null) throw failure(DecodeCode.INVALID_TAG);
        String field = normalizeToken(fieldName, "inventory field");
        if (!parent.contains(field)) return new InventoryContents(List.of());
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    /** Returns the bounded exact content units embedded in a shulker or reviewed pot payload. */
    public static InventoryContents inventoryContents(Payload payload) {
        if (payload == null) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        if (SHULKER_BOX_ID.equals(payload.blockEntityId())) {
            if (payload.safetyClass() != SafetyClass.PAID_INVENTORY_CONTENTS) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
            requireAdapterIdentity(SHULKER_BOX_ADAPTER, payload);
            requireSafePayload(payload);
            requirePolicyPayload(SHULKER_BOX_ADAPTER, payload);
            requireSemanticKeys(payload.semanticData(), Set.of("contents"));
            Value raw = payload.semanticData().values().get("contents");
            if (!(raw instanceof ListValue list)) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            return inventoryContentsFromValue(list);
        }
        if (!DECORATED_POT_ID.equals(payload.blockEntityId())
                || payload.safetyClass() != SafetyClass.SAFE_METADATA) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        requireAdapterIdentity(DECORATED_POT_ADAPTER, payload);
        requireSafePayload(payload);
        requirePolicyPayload(DECORATED_POT_ADAPTER, payload);
        requirePot(payload);
        ListValue sherds = listValue(payload.semanticData().values().get("sherds"), "sherds");
        ArrayList<InventoryStack> stacks = new ArrayList<>(4);
        for (int index = 0; index < sherds.values().size(); index++) {
            Value value = sherds.values().get(index);
            if (!(value instanceof StringValue item)) throw failure(DecodeCode.INVALID_TAG);
            stacks.add(new InventoryStack(
                    index, item.value(), 1, decoratedPotSherdFingerprint(item.value())));
        }
        return new InventoryContents(stacks);
    }

    /** Canonical count-independent identity for an ordinary tagless registered item stack. */
    public static String taglessStackFingerprint(String itemId) {
        String normalized = normalizeIdentifier(itemId, "item id");
        requireKnownItem(normalized);
        return stackFingerprint(normalized, new CompoundTag());
    }

    /** Canonical count-independent stack identity for one reviewed decorated-pot ingredient. */
    public static String decoratedPotSherdFingerprint(String itemId) {
        String normalized = normalizeIdentifier(itemId, "sherd item id");
        if (!isAllowedSherd(normalized)) throw failure(DecodeCode.UNKNOWN_TYPE);
        return taglessStackFingerprint(normalized);
    }

    /** True only for a canonical ordinary stack with no bounded item tag to reconstruct. */
    public static boolean isTaglessStackFingerprint(InventoryStack stack) {
        if (stack == null) return false;
        try {
            return stack.canonicalItemTag().isEmpty()
                    && stackFingerprint(stack.itemId(), new CompoundTag())
                            .equals(stack.stackFingerprintSha256());
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Exact 1.21.1 shulker-slot eligibility for a target content item. */
    public static boolean isShulkerContentItem(String itemId) {
        try {
            requireShulkerItem(normalizeIdentifier(itemId, "shulker content item id"));
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static boolean isDecoratedPotSherd(String itemId) {
        try {
            return isAllowedSherd(normalizeIdentifier(itemId, "sherd item id"));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /** Atomic 1.21.1 default pot prestate: four brick decoration identities. */
    public static InventoryContents decoratedPotPristineContents() {
        String brick = "minecraft:brick";
        String fingerprint = decoratedPotSherdFingerprint(brick);
        return new InventoryContents(List.of(
                new InventoryStack(0, brick, 1, fingerprint),
                new InventoryStack(1, brick, 1, fingerprint),
                new InventoryStack(2, brick, 1, fingerprint),
                new InventoryStack(3, brick, 1, fingerprint)));
    }

    public static String canonicalTagSha256(CompoundTag tag) {
        if (tag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        validateStackTag(tag, 0, new StackTagBudget(), false, true);
        return sha256Hex(canonicalNbtBytes(tag));
    }

    /**
     * Exact raw-NBT identity used by schematic prestate custody.
     *
     * <p>Unlike the semantic payload/item identity above, this preserves the Java spelling of
     * string values and compound keys.  Keep this path scoped to custody checks: reviewed payload
     * hashes intentionally retain their semantic NFC normalization.</p>
     */
    public static String rawCanonicalTagSha256(CompoundTag tag) {
        if (tag == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        validateStackTag(tag, 0, new StackTagBudget(), false, true);
        return sha256Hex(rawCanonicalNbtBytes(tag));
    }

    /**
     * Returns the bounded semantic identity of an already decoded payload.
     *
     * <p>This is deliberately independent of an operation id and an inventory slot.  The target
     * unit id is supplied by the content plan; this digest freezes the adapter-owned payload
     * meaning so two block entities with the same slot number cannot share an idempotence key by
     * accident.</p>
     */
    public static String semanticPayloadSha256(Payload payload) {
        if (payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        Adapter adapter = adapterFor(payload.blockEntityId())
                .orElseThrow(() -> failure(DecodeCode.POLICY_DENIED));
        requireAdapterIdentity(adapter, payload);
        requireSafePayload(payload);
        requirePolicyPayload(adapter, payload);
        if (!adapter.safe(payload)) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            writeString(output, payload.blockEntityId());
            writeString(output, payload.adapterId());
            writeString(output, payload.safetyClass().name());
            writeCanonicalValue(output, payload.semanticData());
            output.flush();
            return sha256Hex(bytes.toByteArray());
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory payload encoding failed", impossible);
        }
    }

    private static CompoundTag requireCompound(CompoundTag parent, String key) {
        if (!parent.contains(key, 10)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return parent.getCompound(key);
    }

    private static int boundedNumeric(CompoundTag tag, String key, int minimum, int maximum) {
        Tag raw = tag.get(key);
        if (!(raw instanceof NumericTag numeric) || raw.getId() < 1 || raw.getId() > 4) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        long value = numeric.getAsLong();
        if (value < minimum || value > maximum) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        return (int) value;
    }

    /** Canonical count-independent item-plus-safe-tag identity used by exact content plans. */
    public static String stackFingerprint(String itemId, CompoundTag itemTag) {
        String normalized = normalizeIdentifier(itemId, "inventory item id");
        CompoundTag safeTag = itemTag == null ? new CompoundTag() : itemTag.copy();
        validateStackTag(safeTag, 0, new StackTagBudget(), false, true);
        if (containsWholesaleApplyField(safeTag)) {
            throw failure(DecodeCode.EXECUTABLE_FIELD);
        }
        validateItemCount(normalized, safeTag, 1);
        CompoundTag stack = new CompoundTag();
        stack.putString("id", normalized);
        if (!safeTag.isEmpty()) stack.put("components", safeTag);
        return sha256Hex(canonicalNbtBytes(stack));
    }

    /** Registry-aware 1.21 canonical item identity; the count is intentionally excluded. */
    public static String stackFingerprint(
            HolderLookup.Provider registries, String itemId, CompoundTag itemTag) {
        requireProvider(registries);
        String normalized = normalizeIdentifier(itemId, "inventory item id");
        CompoundTag safeTag = itemTag == null ? new CompoundTag() : itemTag.copy();
        validateStackTag(safeTag, 0, new StackTagBudget(), false, true);
        if (containsWholesaleApplyField(safeTag)) {
            throw failure(DecodeCode.EXECUTABLE_FIELD);
        }
        validateItemCount(registries, normalized, safeTag, 1);
        CompoundTag encoded = new CompoundTag();
        encoded.putString("id", normalized);
        encoded.putInt("count", 1);
        if (!safeTag.isEmpty()) encoded.put("components", safeTag.copy());
        ItemStack parsed = ItemStack.parse(registries, encoded)
                .filter(value -> !value.isEmpty())
                .orElseThrow(() -> failure(DecodeCode.INVALID_TAG));
        CompoundTag canonical = (CompoundTag) parsed.save(registries);
        canonical.remove("count");
        return sha256Hex(canonicalNbtBytes(canonical));
    }

    private static CompoundTag stripCoordinates(CompoundTag source) {
        CompoundTag copy = source.copy();
        for (String key : STRUCTURAL_METADATA_KEYS) {
            copy.remove(key);
        }
        return copy;
    }

    private static void requireExactKeys(CompoundTag tag, Set<String> allowed) {
        for (String key : tag.getAllKeys()) {
            if (!allowed.contains(key)) {
                throw unsafeKey(key);
            }
        }
    }

    private static void requireId(CompoundTag tag, String expectedId) {
        if (!tag.contains("id", 8)
                || !expectedId.equals(normalizeIdentifier(tag.getString("id"), "block entity id"))) {
            throw failure(DecodeCode.HOST_MISMATCH);
        }
    }

    private static MapValue mapValue(Value value, String label) {
        if (!(value instanceof MapValue map)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return map;
    }

    private static ListValue listValue(Value value, String label) {
        if (!(value instanceof ListValue list)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return list;
    }

    private static String stringValue(MapValue map, String key, boolean required) {
        Value value = map.values().get(key);
        if (value == null && !required) return null;
        if (!(value instanceof StringValue text)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return text.value();
    }

    private static boolean booleanValue(MapValue map, String key) {
        Value value = map.values().get(key);
        if (!(value instanceof BooleanValue bool)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        return bool.value();
    }

    private static MapValue mapOf(Object... values) {
        if ((values.length & 1) != 0) throw new IllegalArgumentException("map pairs required");
        LinkedHashMap<String, Value> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put((String) values[index], (Value) values[index + 1]);
        }
        return new MapValue(result);
    }

    private static Set<String> compatibleHostBlocks(BlockEntityType<?> type) {
        ArrayList<String> ids = new ArrayList<>();
        for (net.minecraft.world.level.block.Block block : BuiltInRegistries.BLOCK) {
            if (type.isValid(block.defaultBlockState())) {
                ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
                if (key != null) {
                    ids.add(normalizeIdentifier(key.toString(), "host block id"));
                }
            }
        }
        ids.sort(UNSIGNED_UTF8_ORDER);
        return Collections.unmodifiableSet(new LinkedHashSet<>(ids));
    }

    private static InventoryContents inventoryContentsFromValue(ListValue value) {
        ArrayList<InventoryStack> stacks = new ArrayList<>();
        for (Value entry : value.values()) {
            MapValue map = mapValue(entry, "inventory entry");
            if (!Set.of("slot", "item", "count", "fingerprint", "tag")
                    .equals(map.values().keySet())) {
                throw failure(DecodeCode.UNKNOWN_FIELD);
            }
            Value rawSlot = map.values().get("slot");
            Value rawCount = map.values().get("count");
            if (!(rawSlot instanceof LongValue slotValue)
                    || !(rawCount instanceof LongValue countValue)) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            String item = stringValue(map, "item", true);
            String fingerprint = stringValue(map, "fingerprint", true);
            Value rawTag = map.values().get("tag");
            if (!(rawTag instanceof BytesValue tagBytes)) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            CompoundTag itemTag = canonicalTagFromBytes(tagBytes.value());
            requireKnownItem(item);
            requireShulkerItem(item);
            long rawSlotValue = slotValue.value();
            long rawCountValue = countValue.value();
            if (rawSlotValue < 0 || rawSlotValue >= SHULKER_SLOT_COUNT
                    || rawCountValue < 1 || rawCountValue > MAX_INVENTORY_COUNT) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            int slot = (int) rawSlotValue;
            int count = (int) rawCountValue;
            validateItemCount(item, itemTag, count);
            stacks.add(new InventoryStack(
                    slot, item, count, fingerprint, itemTag));
        }
        return new InventoryContents(stacks);
    }

    private static void requireKnownItem(String itemId) {
        knownItem(itemId);
    }

    /** Mirrors the exact 1.21.1 shulker insertion guard, including nested-shulker rejection. */
    private static void requireShulkerItem(String itemId) {
        Item item = knownItem(itemId);
        if (!item.canFitInsideContainerItems()
                || Block.byItem(item) instanceof ShulkerBoxBlock) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
    }

    private static void validateItemCount(String itemId, int count) {
        validateItemCount(itemId, new CompoundTag(), count);
    }

    private static void validateItemCount(String itemId, CompoundTag itemTag, int count) {
        Item item = knownItem(itemId);
        ItemStack stack = new ItemStack(item, count);
        if (count > stack.getMaxStackSize()) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
    }

    private static void validateItemCount(
            HolderLookup.Provider registries, String itemId, CompoundTag itemTag, int count) {
        requireProvider(registries);
        String normalized = normalizeIdentifier(itemId, "inventory item id");
        CompoundTag encoded = new CompoundTag();
        encoded.putString("id", normalized);
        encoded.putInt("count", count);
        if (itemTag != null && !itemTag.isEmpty()) {
            encoded.put("components", itemTag.copy());
        }
        ItemStack stack = ItemStack.parse(registries, encoded)
                .filter(value -> !value.isEmpty())
                .orElseThrow(() -> failure(DecodeCode.INVALID_TAG));
        if (stack.getCount() != count || count > stack.getMaxStackSize()) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
    }

    private static Item knownItem(String itemId) {
        try {
            ResourceLocation location = ResourceLocation.tryParse(itemId);
            if (location == null) throw failure(DecodeCode.INVALID_TAG);
            Item item = BuiltInRegistries.ITEM.get(location);
            if (item == null || item == Items.AIR || !BuiltInRegistries.ITEM.containsKey(location)) {
                throw failure(DecodeCode.UNKNOWN_TYPE);
            }
            return item;
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.INVALID_TAG);
        }
    }

    private static ListValue inventoryValue(InventoryContents contents) {
        ArrayList<Value> values = new ArrayList<>();
        for (InventoryStack stack : contents.stacks()) {
            values.add(mapOf(
                    "slot", new LongValue(stack.slot()),
                    "item", new StringValue(stack.itemId()),
                    "count", new LongValue(stack.count()),
                    "fingerprint", new StringValue(stack.stackFingerprintSha256()),
                    "tag", new BytesValue(canonicalNbtBytes(stack.canonicalItemTag()))));
        }
        return new ListValue(values);
    }

    private static Payload encodePayload(String blockEntityId, SafetyClass safetyClass,
            String adapterId, MapValue semanticData) {
        return new Payload(blockEntityId, adapterId, safetyClass, semanticData);
    }

    private static CompoundTag encodeChecked(Adapter adapter, Payload payload) {
        if (adapter == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        requireAdapterIdentity(adapter, payload);
        requireSafePayload(payload);
        requirePolicyPayload(adapter, payload);
        try {
            CompoundTag encoded = Objects.requireNonNull(adapter.encode(payload), "encoded payload");
            if (!adapter.safe(payload)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
            validateStackTag(encoded, 0, new StackTagBudget());
            return encoded.copy();
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    private static CompoundTag encodeChecked(
            HolderLookup.Provider registries, Adapter adapter, Payload payload) {
        requireProvider(registries);
        if (adapter == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        requireAdapterIdentity(adapter, payload);
        requireSafePayload(payload);
        requirePolicyPayload(adapter, payload);
        try {
            CompoundTag encoded = Objects.requireNonNull(
                    adapter.encode(registries, payload), "encoded payload");
            if (!adapter.safe(registries, payload)) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
            validateStackTag(encoded, 0, new StackTagBudget());
            return encoded.copy();
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    private static void requireSafePayload(Payload payload) {
        if (payload == null || payload.safetyClass() == SafetyClass.UNSAFE_DENIED) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        validateValue(payload.semanticData(), 0, new ValueBudget());
    }

    private static void requirePolicyPayload(Adapter adapter, Payload payload) {
        if (adapter == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        AdapterPolicy policy;
        try {
            policy = Objects.requireNonNull(adapter.policy(), "adapter policy");
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        ValueBudget budget = new ValueBudget();
        validateValue(payload.semanticData(), 0, budget);
        long semanticBytes = payload.semanticData() instanceof MapValue map
                && map.values().isEmpty() ? 0L : budget.bytes;
        if (semanticBytes > policy.maximumSemanticPayloadBytes()) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
    }

    private static void requireAdapterIdentity(Adapter adapter, Payload payload) {
        if (adapter == null || payload == null) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (ADAPTERS.get(payload.blockEntityId()) != adapter) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
        try {
            if (!normalizeIdentifier(adapter.adapterId(), "adapter id").equals(payload.adapterId())
                    || !normalizeIdentifier(adapter.blockEntityId(), "block entity id")
                    .equals(payload.blockEntityId())) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    private static void requireLiveIdentity(BlockEntity target, Payload payload) {
        try {
            ResourceLocation actual = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(target.getType());
            if (actual == null || !normalizeIdentifier(actual.toString(), "block entity id")
                    .equals(payload.blockEntityId())) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    /** Reject live capability/executable state before any adapter can mutate the block entity. */
    private static void requireLiveApplyPreflight(
            Adapter adapter, BlockEntity target, HolderLookup.Provider registries) {
        requireProvider(registries);
        CompoundTag live;
        try {
            live = Objects.requireNonNull(target, "target").saveWithoutMetadata(registries);
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
        if (containsUnsafeLiveField(live, adapter.policy(), true)) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
    }

    private static HolderLookup.Provider requireProvider(HolderLookup.Provider registries) {
        if (registries == null) throw failure(DecodeCode.ADAPTER_FAILURE);
        return registries;
    }

    private static HolderLookup.Provider requireRegistryAccess(BlockEntity target) {
        try {
            BlockEntity checked = Objects.requireNonNull(target, "target");
            if (checked.getLevel() == null) throw failure(DecodeCode.ADAPTER_FAILURE);
            return requireProvider(checked.getLevel().registryAccess());
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }
    }

    private static boolean containsUnsafeLiveField(Tag tag, AdapterPolicy policy, boolean root) {
        return containsUnsafeLiveField(tag, policy, root, false);
    }

    private static boolean containsUnsafeLiveField(
            Tag tag, AdapterPolicy policy, boolean root, boolean componentContext) {
        if (tag instanceof CompoundTag compound) {
            for (String key : compound.getAllKeys()) {
                String normalized = normalize(key, "NBT key").toLowerCase(Locale.ROOT);
                boolean acceptedStructural = root && containsPolicyField(
                        policy.acceptedStructuralFields(), key);
                boolean explicitlyRejected = containsPolicyField(
                        policy.rejectedExecutableFields(), key);
                boolean exactRootPolicyField = root && containsPolicyField(
                        UNSAFE_ROOT_POLICY_FIELDS, key);
                boolean unsafeComponent = componentContext && UNSAFE_COMPONENT_IDS.contains(normalized);
                if (exactRootPolicyField || unsafeComponent || explicitlyRejected
                        || (!acceptedStructural && (UNSAFE_STACK_KEYS.contains(normalized)
                        || WHOLESALE_APPLY_KEYS.contains(normalized)))) {
                    return true;
                }
                if (containsUnsafeLiveField(
                        compound.get(key), policy, false,
                        componentContext || "components".equals(normalized))) {
                    return true;
                }
            }
        } else if (tag instanceof ListTag list) {
            for (int index = 0; index < list.size(); index++) {
                if (containsUnsafeLiveField(list.get(index), policy, false, componentContext)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsPolicyField(Set<String> fields, String candidate) {
        for (String field : fields) {
            if (field.equals(candidate) || field.equalsIgnoreCase(candidate)) return true;
        }
        return false;
    }

    private static AdapterPolicy defaultPolicy(Adapter adapter) {
        return new AdapterPolicy(
                "SURVIVAL_RECIPE",
                adapter.blockEntityId(),
                adapter.compatibleHostBlocks(),
                Set.of(),
                REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                MAX_PAYLOAD_BYTES,
                adapter.adapterId(),
                adapter.adapterId(),
                adapter.adapterId(),
                adapter.adapterId(),
                List.of(),
                "none",
                "host_debit_policy_only",
                adapter.adapterId());
    }

    private static boolean isRegisteredBlockEntity(String blockEntityId) {
        try {
            ResourceLocation location = ResourceLocation.tryParse(blockEntityId);
            return location != null && BuiltInRegistries.BLOCK_ENTITY_TYPE.containsKey(location);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean containsWholesaleApplyField(Tag tag) {
        return containsWholesaleApplyField(tag, false);
    }

    private static boolean containsWholesaleApplyField(Tag tag, boolean componentContext) {
        if (tag instanceof CompoundTag compound) {
            for (String key : compound.getAllKeys()) {
                String normalized = normalize(key, "NBT key").toLowerCase(Locale.ROOT);
                if (WHOLESALE_APPLY_KEYS.contains(normalized)
                        || (!componentContext && "components".equals(normalized))
                        || (componentContext && UNSAFE_COMPONENT_IDS.contains(normalized))) {
                    return true;
                }
                if (containsWholesaleApplyField(
                        compound.get(key), componentContext || "components".equals(normalized))) {
                    return true;
                }
            }
        } else if (tag instanceof ListTag list) {
            for (int index = 0; index < list.size(); index++) {
                if (containsWholesaleApplyField(list.get(index), componentContext)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Value> immutableValues(List<Value> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        if (values.size() > MAX_PAYLOAD_VALUES) {
            throw new IllegalArgumentException("list value too large");
        }
        ArrayList<Value> copy = new ArrayList<>(values.size());
        for (Value value : values) {
            copy.add(Objects.requireNonNull(value, "list value"));
        }
        return List.copyOf(copy);
    }

    private static void validateValue(Value value, int depth, ValueBudget budget) {
        if (value == null || depth > MAX_PAYLOAD_DEPTH || ++budget.values > MAX_PAYLOAD_VALUES) {
            throw new IllegalArgumentException("payload value limit");
        }
        if (value instanceof BooleanValue) {
            budget.add(2);
        } else if (value instanceof LongValue) {
            budget.add(9);
        } else if (value instanceof StringValue text) {
            budget.add(5L + utf8Length(text.value()));
        } else if (value instanceof BytesValue bytes) {
            budget.add(5L + bytes.value().length);
        } else if (value instanceof ListValue list) {
            budget.add(5);
            for (Value child : list.values()) validateValue(child, depth + 1, budget);
        } else if (value instanceof MapValue map) {
            budget.add(5);
            for (Map.Entry<String, Value> entry : map.values().entrySet()) {
                budget.add(4L + utf8Length(entry.getKey()));
                validateValue(entry.getValue(), depth + 1, budget);
            }
        } else {
            throw new IllegalArgumentException("unsupported payload value");
        }
    }

    private static void validateStackTag(Tag tag, int depth, StackTagBudget budget) {
        validateStackTag(tag, depth, budget, false, false);
    }

    private static void validateStackTag(
            Tag tag, int depth, StackTagBudget budget,
            boolean componentContext, boolean canonicalItemTag) {
        if (tag == null || depth > MAX_STACK_TAG_DEPTH || ++budget.values > MAX_STACK_TAG_VALUES) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        budget.add(8);
        if (tag instanceof CompoundTag compound) {
            if (compound.size() > MAX_PAYLOAD_MAP_ENTRIES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            for (String key : compound.getAllKeys()) {
                String normalized = normalize(key, "NBT key").toLowerCase(Locale.ROOT);
                boolean directCanonicalComponent = canonicalItemTag && depth == 0;
                if ((directCanonicalComponent || componentContext)
                        && UNSAFE_COMPONENT_IDS.contains(normalized)) {
                    throw unsafeKey(key);
                }
                boolean itemComponentContainer = "components".equals(normalized)
                        && isRawItemStackCompound(compound);
                if (UNSAFE_STACK_KEYS.contains(normalized)
                        || ("components".equals(normalized)
                                && (!itemComponentContainer || depth == 0))
                        || (depth == 0 && containsPolicyField(UNSAFE_ROOT_POLICY_FIELDS, key))) {
                    throw unsafeKey(key);
                }
                budget.add(4L + utf8Length(key));
                validateStackTag(compound.get(key), depth + 1, budget,
                        componentContext || itemComponentContainer,
                        false);
            }
        } else if (tag instanceof ListTag list) {
            if (list.size() > MAX_PAYLOAD_MAP_ENTRIES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            budget.add(4L + 4L * list.size());
            for (int index = 0; index < list.size(); index++) {
                validateStackTag(list.get(index), depth + 1, budget, componentContext, false);
            }
        } else if (tag instanceof StringTag string) {
            if (utf8Length(string.getAsString()) > MAX_PAYLOAD_STRING_BYTES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            budget.add(4L + utf8Length(string.getAsString()));
        } else if (tag instanceof ByteArrayTag bytes) {
            if (bytes.getAsByteArray().length > MAX_STACK_TAG_VALUES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            budget.add(4L + bytes.getAsByteArray().length);
        } else if (tag instanceof IntArrayTag ints) {
            if (ints.getAsIntArray().length > MAX_STACK_TAG_VALUES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            budget.add(4L + 4L * ints.getAsIntArray().length);
        } else if (tag instanceof LongArrayTag longs) {
            if (longs.getAsLongArray().length > MAX_STACK_TAG_VALUES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            budget.add(4L + 8L * longs.getAsLongArray().length);
        } else if (!(tag instanceof NumericTag)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
    }

    private static boolean isRawItemStackCompound(CompoundTag compound) {
        return compound.contains("id", 8) && compound.contains("count")
                && (compound.contains("Slot") || compound.contains("slot"));
    }

    private static byte[] canonicalNbtBytes(CompoundTag tag) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            writeCanonicalTag(output, tag);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory NBT encoding failed", impossible);
        }
    }

    private static byte[] rawCanonicalNbtBytes(CompoundTag tag) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            writeRawCanonicalTag(output, tag);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory NBT encoding failed", impossible);
        }
    }

    private static CompoundTag canonicalTagFromBytes(byte[] bytes) {
        if (bytes == null || bytes.length > MAX_STACK_TAG_BYTES) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        try {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
            Tag decoded = readCanonicalTag(input, 0, new StackTagBudget());
            if (!(decoded instanceof CompoundTag compound) || input.available() != 0) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            validateStackTag(compound, 0, new StackTagBudget(), false, true);
            if (!Arrays.equals(bytes, canonicalNbtBytes(compound))) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            if (containsWholesaleApplyField(compound)) {
                throw failure(DecodeCode.EXECUTABLE_FIELD);
            }
            return compound;
        } catch (DecodeException invalid) {
            throw invalid;
        } catch (IOException | RuntimeException invalid) {
            throw failure(DecodeCode.INVALID_TAG);
        }
    }

    private static Tag readCanonicalTag(
            DataInputStream input, int depth, StackTagBudget budget) throws IOException {
        if (depth > MAX_STACK_TAG_DEPTH) throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        int type = input.readUnsignedByte();
        budget.add(1);
        budget.values++;
        if (budget.values > MAX_STACK_TAG_VALUES) throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        return switch (type) {
            case 0 -> EndTag.INSTANCE;
            case 1 -> ByteTag.valueOf(input.readByte());
            case 2 -> ShortTag.valueOf(input.readShort());
            case 3 -> IntTag.valueOf(input.readInt());
            case 4 -> LongTag.valueOf(input.readLong());
            case 5 -> FloatTag.valueOf(Float.intBitsToFloat(input.readInt()));
            case 6 -> DoubleTag.valueOf(Double.longBitsToDouble(input.readLong()));
            case 7 -> {
                int length = boundedEncodedLength(input.readInt(), MAX_STACK_TAG_VALUES);
                byte[] value = new byte[length];
                input.readFully(value);
                yield new ByteArrayTag(value);
            }
            case 8 -> StringTag.valueOf(readCanonicalString(input, budget));
            case 9 -> {
                int elementType = input.readUnsignedByte();
                int length = boundedEncodedLength(input.readInt(), MAX_PAYLOAD_MAP_ENTRIES);
                ListTag list = new ListTag();
                if (length > 0 && elementType == 0) throw failure(DecodeCode.INVALID_TAG);
                for (int index = 0; index < length; index++) {
                    Tag element = readCanonicalTag(input, depth + 1, budget);
                    if (element.getId() != elementType) throw failure(DecodeCode.INVALID_TAG);
                    list.add(element);
                }
                yield list;
            }
            case 10 -> {
                int length = boundedEncodedLength(input.readInt(), MAX_PAYLOAD_MAP_ENTRIES);
                CompoundTag compound = new CompoundTag();
                for (int index = 0; index < length; index++) {
                    String key = readCanonicalString(input, budget);
                    compound.put(key, readCanonicalTag(input, depth + 1, budget));
                }
                yield compound;
            }
            case 11 -> {
                int length = boundedEncodedLength(input.readInt(), MAX_STACK_TAG_VALUES);
                int[] value = new int[length];
                for (int index = 0; index < length; index++) value[index] = input.readInt();
                yield new IntArrayTag(value);
            }
            case 12 -> {
                int length = boundedEncodedLength(input.readInt(), MAX_STACK_TAG_VALUES);
                long[] value = new long[length];
                for (int index = 0; index < length; index++) value[index] = input.readLong();
                yield new LongArrayTag(value);
            }
            default -> throw failure(DecodeCode.INVALID_TAG);
        };
    }

    private static String readCanonicalString(DataInputStream input, StackTagBudget budget)
            throws IOException {
        int length = boundedEncodedLength(input.readInt(), MAX_PAYLOAD_STRING_BYTES);
        byte[] value = new byte[length];
        input.readFully(value);
        budget.add(4L + length);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static int boundedEncodedLength(int length, int maximum) {
        if (length < 0 || length > maximum) throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        return length;
    }

    private static void writeCanonicalTag(DataOutputStream output, Tag tag) throws IOException {
        writeCanonicalTag(output, tag, UNSIGNED_UTF8_ORDER, true);
    }

    private static void writeRawCanonicalTag(DataOutputStream output, Tag tag) throws IOException {
        writeCanonicalTag(output, tag, RAW_UNSIGNED_UTF8_ORDER, false);
    }

    private static void writeCanonicalTag(
            DataOutputStream output,
            Tag tag,
            Comparator<String> keyOrder,
            boolean normalizeStrings) throws IOException {
        output.writeByte(tag.getId());
        if (tag instanceof CompoundTag compound) {
            List<String> keys = new ArrayList<>(compound.getAllKeys());
            keys.sort(keyOrder);
            output.writeInt(keys.size());
            for (String key : keys) {
                writeFramedString(output, key, normalizeStrings);
                writeCanonicalTag(output, compound.get(key), keyOrder, normalizeStrings);
            }
        } else if (tag instanceof ListTag list) {
            output.writeByte(list.getElementType());
            output.writeInt(list.size());
            for (int index = 0; index < list.size(); index++) {
                writeCanonicalTag(output, list.get(index), keyOrder, normalizeStrings);
            }
        } else if (tag instanceof StringTag string) {
            writeFramedString(output, string.getAsString(), normalizeStrings);
        } else if (tag instanceof ByteArrayTag bytes) {
            byte[] value = bytes.getAsByteArray();
            output.writeInt(value.length);
            output.write(value);
        } else if (tag instanceof IntArrayTag ints) {
            int[] value = ints.getAsIntArray();
            output.writeInt(value.length);
            for (int item : value) output.writeInt(item);
        } else if (tag instanceof LongArrayTag longs) {
            long[] value = longs.getAsLongArray();
            output.writeInt(value.length);
            for (long item : value) output.writeLong(item);
        } else if (tag instanceof NumericTag numeric) {
            switch (tag.getId()) {
                case 1 -> output.writeByte(numeric.getAsByte());
                case 2 -> output.writeShort(numeric.getAsShort());
                case 3 -> output.writeInt(numeric.getAsInt());
                case 4 -> output.writeLong(numeric.getAsLong());
                case 5 -> output.writeInt(Float.floatToRawIntBits(numeric.getAsFloat()));
                case 6 -> output.writeLong(Double.doubleToRawLongBits(numeric.getAsDouble()));
                default -> throw failure(DecodeCode.INVALID_TAG);
            }
        } else {
            throw failure(DecodeCode.INVALID_TAG);
        }
    }

    private static void writeFramedString(
            DataOutputStream output, String value, boolean normalizeStrings) throws IOException {
        String framed = normalizeStrings ? Normalizer.normalize(value, Normalizer.Form.NFC) : value;
        byte[] encoded = framed.getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static void writeCanonicalValue(DataOutputStream output, Value value) throws IOException {
        if (value instanceof BooleanValue booleanValue) {
            output.writeByte(1);
            output.writeBoolean(booleanValue.value());
        } else if (value instanceof LongValue longValue) {
            output.writeByte(2);
            output.writeLong(longValue.value());
        } else if (value instanceof StringValue stringValue) {
            output.writeByte(3);
            writeString(output, stringValue.value());
        } else if (value instanceof BytesValue bytesValue) {
            output.writeByte(4);
            byte[] bytes = bytesValue.value();
            output.writeInt(bytes.length);
            output.write(bytes);
        } else if (value instanceof ListValue listValue) {
            output.writeByte(5);
            output.writeInt(listValue.values().size());
            for (Value item : listValue.values()) writeCanonicalValue(output, item);
        } else if (value instanceof MapValue mapValue) {
            output.writeByte(6);
            List<String> keys = new ArrayList<>(mapValue.values().keySet());
            keys.sort(UNSIGNED_UTF8_ORDER);
            output.writeInt(keys.size());
            for (String key : keys) {
                writeString(output, key);
                writeCanonicalValue(output, mapValue.values().get(key));
            }
        } else {
            throw failure(DecodeCode.INVALID_TAG);
        }
    }

    private static DecodeException unsafeKey(String key) {
        String normalized = normalize(key, "NBT key").toLowerCase(Locale.ROOT);
        return failure(UNSAFE_STACK_KEYS.contains(normalized)
                || UNSAFE_COMPONENT_IDS.contains(normalized)
                || "components".equals(normalized)
                || containsPolicyField(UNSAFE_ROOT_POLICY_FIELDS, key)
                ? DecodeCode.EXECUTABLE_FIELD : DecodeCode.UNKNOWN_FIELD);
    }

    private static DecodeException failure(DecodeCode code) {
        return new DecodeException(code);
    }

    private static String normalizeIdentifier(String value, String label) {
        String normalized = normalize(value, label).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9_.-]+(?::[a-z0-9_./-]+)?")) {
            throw new IllegalArgumentException("invalid " + label);
        }
        return normalized;
    }

    private static Set<String> immutableIdentifiers(Set<String> values, String label) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String value : values) {
            if (!copy.add(normalizeIdentifier(value, label))) {
                throw new IllegalArgumentException("duplicate " + label);
            }
        }
        return Collections.unmodifiableSet(copy);
    }

    private static Set<String> immutableFields(Set<String> values, String label) {
        if (values == null || values.isEmpty()) return Set.of();
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String value : values) {
            String normalized = normalize(value, label);
            if (utf8Length(normalized) > MAX_PAYLOAD_STRING_BYTES) {
                throw new IllegalArgumentException(label + " too large");
            }
            if (!copy.add(normalized)) throw new IllegalArgumentException("duplicate " + label);
        }
        return Collections.unmodifiableSet(copy);
    }

    private static List<String> immutableTokens(List<String> values, String label) {
        if (values == null || values.isEmpty()) return List.of();
        ArrayList<String> copy = new ArrayList<>(values.size());
        for (String value : values) copy.add(normalizeToken(value, label));
        return List.copyOf(copy);
    }

    private static String normalizeToken(String value, String label) {
        String normalized = normalize(value, label);
        if (utf8Length(normalized) > MAX_PAYLOAD_STRING_BYTES) {
            throw new IllegalArgumentException(label + " too large");
        }
        return normalized;
    }

    private static String normalize(String value, String label) {
        if (value == null) {
            throw new IllegalArgumentException(label + " is required");
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(label + " is blank");
        }
        return normalized;
    }

    private static String normalizeAllowEmpty(String value, String label) {
        if (value == null) {
            throw new IllegalArgumentException(label + " is required");
        }
        return Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String normalizeDigest(String value) {
        String normalized = normalize(value, "digest").toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid digest");
        }
        return normalized;
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] encoded = Normalizer.normalize(value, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            hex.append(Character.forDigit(value & 0x0f, 16));
        }
        return hex.toString();
    }

    private static void digestString(MessageDigest digest, String value) {
        byte[] encoded = Normalizer.normalize(value, Normalizer.Form.NFC)
                .getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
        digest.update(encoded);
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
            if (comparison != 0) return comparison;
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    };

    private static final Comparator<String> RAW_UNSIGNED_UTF8_ORDER = (left, right) -> {
        byte[] leftBytes = left.getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = right.getBytes(StandardCharsets.UTF_8);
        int shared = Math.min(leftBytes.length, rightBytes.length);
        for (int index = 0; index < shared; index++) {
            int comparison = Integer.compare(
                    Byte.toUnsignedInt(leftBytes[index]), Byte.toUnsignedInt(rightBytes[index]));
            if (comparison != 0) return comparison;
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    };

    private static final class ValueBudget {
        private long bytes;
        private int values;

        private void add(long amount) {
            try {
                bytes = Math.addExact(bytes, amount);
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("payload value limit");
            }
            if (bytes > MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("payload value limit");
            }
        }
    }

    private static final class StackTagBudget {
        private long bytes;
        private int values;

        private void add(long amount) {
            try {
                bytes = Math.addExact(bytes, amount);
            } catch (ArithmeticException overflow) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
            if (bytes > MAX_STACK_TAG_BYTES) {
                throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
            }
        }
    }

    private static void requireSemanticKeys(MapValue map, Set<String> allowed) {
        if (!allowed.equals(map.values().keySet())) {
            throw failure(DecodeCode.UNKNOWN_FIELD);
        }
    }

    private static boolean booleanTag(CompoundTag tag, String key) {
        if (!tag.contains(key, 1)) throw failure(DecodeCode.INVALID_TAG);
        return tag.getBoolean(key);
    }

    private static MapValue emptySignFace() {
        ListValue empty = new ListValue(List.of(
                new StringValue(""), new StringValue(""),
                new StringValue(""), new StringValue("")));
        return mapOf(
                "lines", empty,
                "filtered", empty,
                "filtered_present", new BooleanValue(false),
                "color", new StringValue(DyeColor.BLACK.getSerializedName()),
                "glowing", new BooleanValue(false));
    }

    private static MapValue decodeSignFace(CompoundTag tag) {
        requireExactKeys(tag, Set.of("messages", "filtered_messages", "color", "has_glowing_text"));
        if (!tag.contains("messages", 9) || tag.getList("messages", 8).size() != 4) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        ListValue lines = decodeTextList(tag.getList("messages", 8));
        boolean filteredPresent = false;
        ListValue filtered = lines;
        if (tag.contains("filtered_messages")) {
            ListValue encodedFiltered = decodeTextList(requireList(tag, "filtered_messages"));
            ArrayList<Value> canonicalFiltered = new ArrayList<>(4);
            for (int index = 0; index < 4; index++) {
                String raw = signStringValueAt(lines, index);
                String filteredText = signStringValueAt(encodedFiltered, index);
                // SignText.load treats an empty filtered component as the raw component.  Apply
                // the same normalization here so reload/save verification is stable.
                if (filteredText.isEmpty()) filteredText = raw;
                if (!filteredText.equals(raw)) filteredPresent = true;
                canonicalFiltered.add(new StringValue(filteredText));
            }
            filtered = new ListValue(canonicalFiltered);
        }
        String color = tag.contains("color")
                ? normalizeColor(tag.getString("color")) : DyeColor.BLACK.getSerializedName();
        boolean glowing = tag.contains("has_glowing_text")
                && booleanTag(tag, "has_glowing_text");
        return mapOf(
                "lines", lines,
                "filtered", filtered,
                "filtered_present", new BooleanValue(filteredPresent),
                "color", new StringValue(color),
                "glowing", new BooleanValue(glowing));
    }

    private static MapValue decodeSignFace(
            CompoundTag tag, HolderLookup.Provider registries) {
        requireExactKeys(tag, Set.of("messages", "filtered_messages", "color", "has_glowing_text"));
        if (!tag.contains("messages", 9) || tag.getList("messages", 8).size() != 4) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        ListValue lines = decodeTextList(tag.getList("messages", 8), registries);
        boolean filteredPresent = false;
        ListValue filtered = lines;
        if (tag.contains("filtered_messages")) {
            ListValue encodedFiltered = decodeTextList(requireList(tag, "filtered_messages"), registries);
            ArrayList<Value> canonicalFiltered = new ArrayList<>(4);
            for (int index = 0; index < 4; index++) {
                String raw = signStringValueAt(lines, index);
                String filteredText = signStringValueAt(encodedFiltered, index);
                if (filteredText.isEmpty()) filteredText = raw;
                if (!filteredText.equals(raw)) filteredPresent = true;
                canonicalFiltered.add(new StringValue(filteredText));
            }
            filtered = new ListValue(canonicalFiltered);
        }
        String color = tag.contains("color")
                ? normalizeColor(tag.getString("color")) : DyeColor.BLACK.getSerializedName();
        boolean glowing = tag.contains("has_glowing_text")
                && booleanTag(tag, "has_glowing_text");
        return mapOf(
                "lines", lines,
                "filtered", filtered,
                "filtered_present", new BooleanValue(filteredPresent),
                "color", new StringValue(color),
                "glowing", new BooleanValue(glowing));
    }

    private static String signStringValueAt(ListValue values, int index) {
        Value value = values.values().get(index);
        if (!(value instanceof StringValue text)) throw failure(DecodeCode.INVALID_TAG);
        return text.value();
    }

    private static ListTag requireList(CompoundTag tag, String key) {
        if (!tag.contains(key, 9)) throw failure(DecodeCode.INVALID_TAG);
        ListTag list = tag.getList(key, 8);
        if (list.size() != 4) throw failure(DecodeCode.INVALID_TAG);
        return list;
    }

    private static ListValue decodeTextList(ListTag list) {
        if (list.size() != 4) throw failure(DecodeCode.INVALID_TAG);
        ArrayList<Value> values = new ArrayList<>(4);
        for (int index = 0; index < 4; index++) {
            Tag raw = list.get(index);
            if (!(raw instanceof StringTag)) throw failure(DecodeCode.INVALID_TAG);
            values.add(new StringValue(safePlainComponent(
                    raw.getAsString(), MAX_SIGN_LINE_BYTES)));
        }
        return new ListValue(values);
    }

    private static ListValue decodeTextList(
            ListTag list, HolderLookup.Provider registries) {
        requireProvider(registries);
        if (list.size() != 4) throw failure(DecodeCode.INVALID_TAG);
        ArrayList<Value> values = new ArrayList<>(4);
        for (int index = 0; index < 4; index++) {
            Tag raw = list.get(index);
            if (!(raw instanceof StringTag)) throw failure(DecodeCode.INVALID_TAG);
            values.add(new StringValue(safePlainComponent(
                    raw.getAsString(), MAX_SIGN_LINE_BYTES, registries)));
        }
        return new ListValue(values);
    }

    private static ListValue decodeSherds(CompoundTag tag) {
        if (!tag.contains("sherds", 9)) throw failure(DecodeCode.INVALID_TAG);
        ListTag list = tag.getList("sherds", 8);
        if (list.size() != 4 || (!list.isEmpty() && list.getElementType() != 8)) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        ArrayList<Value> values = new ArrayList<>(4);
        for (int index = 0; index < 4; index++) {
            String item = normalizeIdentifier(list.getString(index), "decorated-pot sherd id");
            if (!isAllowedSherd(item)) throw failure(DecodeCode.UNKNOWN_TYPE);
            values.add(new StringValue(item));
        }
        return new ListValue(values);
    }

    private static ListTag encodeSherds(ListValue values) {
        if (values.values().size() != 4) throw failure(DecodeCode.INVALID_TAG);
        ListTag list = new ListTag();
        for (Value value : values.values()) {
            if (!(value instanceof StringValue item)) throw failure(DecodeCode.INVALID_TAG);
            String normalized = normalizeIdentifier(item.value(), "decorated-pot sherd id");
            if (!isAllowedSherd(normalized)) throw failure(DecodeCode.UNKNOWN_TYPE);
            list.add(StringTag.valueOf(normalized));
        }
        return list;
    }

    private static boolean isAllowedSherd(String itemId) {
        try {
            String normalized = normalizeIdentifier(itemId, "decorated-pot sherd id");
            if (!normalized.startsWith("minecraft:")) return false;
            String path = normalized.substring("minecraft:".length());
            if (!("brick".equals(path) || path.endsWith("_pottery_sherd"))) return false;
            ResourceLocation location = ResourceLocation.tryParse(normalized);
            if (location == null) return false;
            Item item = BuiltInRegistries.ITEM.get(location);
            return item != null && item != Items.AIR && BuiltInRegistries.ITEM.containsKey(location);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String safePlainComponent(String json, int maximumBytes) {
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    private static String safePlainComponent(
            String json, int maximumBytes, HolderLookup.Provider registries) {
        requireProvider(registries);
        String source = normalize(json, "component");
        if (utf8Length(source) > MAX_PAYLOAD_STRING_BYTES) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        Component component;
        try {
            component = Component.Serializer.fromJson(source, registries);
        } catch (RuntimeException invalid) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (component == null
                || !(component.getContents() instanceof PlainTextContents)
                || !component.getSiblings().isEmpty()
                || component.getStyle().getClickEvent() != null
                || component.getStyle().getHoverEvent() != null) {
            throw failure(DecodeCode.EXECUTABLE_FIELD);
        }
        String text = component.getString();
        if (utf8Length(text) > maximumBytes) throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        return text;
    }

    private static CompoundTag encodeSignFace(MapValue face) {
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    private static CompoundTag encodeSignFace(
            MapValue face, HolderLookup.Provider registries) {
        requireProvider(registries);
        requireSemanticKeys(face, SignAdapter.FACE_KEYS);
        ListValue lines = listValue(face.values().get("lines"), "lines");
        ListValue filtered = listValue(face.values().get("filtered"), "filtered");
        if (lines.values().size() != 4 || filtered.values().size() != 4) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        boolean filteredPresent = booleanValue(face, "filtered_present");
        if (!filteredPresent && !lines.equals(filtered)) {
            throw failure(DecodeCode.UNKNOWN_FIELD);
        }
        CompoundTag tag = new CompoundTag();
        tag.put("messages", encodeTextList(lines, registries));
        if (filteredPresent) {
            tag.put("filtered_messages", encodeTextList(filtered, registries));
        }
        tag.putString("color", normalizeColor(stringValue(face, "color", true)));
        tag.putBoolean("has_glowing_text", booleanValue(face, "glowing"));
        return tag;
    }

    private static ListTag encodeTextList(ListValue values) {
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    private static ListTag encodeTextList(
            ListValue values, HolderLookup.Provider registries) {
        requireProvider(registries);
        ListTag result = new ListTag();
        for (Value value : values.values()) {
            if (!(value instanceof StringValue text)) throw failure(DecodeCode.INVALID_TAG);
            result.add(StringTag.valueOf(Component.Serializer.toJson(Component.literal(
                    safeText(text.value(), MAX_SIGN_LINE_BYTES)), registries)));
        }
        return result;
    }

    private static String safeText(String text, int maximumBytes) {
        String normalized = normalizeAllowEmpty(text, "text");
        if (utf8Length(normalized) > maximumBytes) throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        return normalized;
    }

    private static String normalizeColor(String color) {
        String normalized = normalize(color, "dye color").toLowerCase(Locale.ROOT);
        DyeColor value = DyeColor.byName(normalized, null);
        if (value == null) throw failure(DecodeCode.INVALID_TAG);
        return value.getSerializedName();
    }

    private static ListValue decodeBannerPatterns(CompoundTag tag) {
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    private static ListValue decodeBannerPatterns(
            CompoundTag tag, HolderLookup.Provider registries) {
        requireProvider(registries);
        if (!tag.contains("patterns")) return new ListValue(List.of());
        Tag raw = tag.get("patterns");
        if (!(raw instanceof ListTag list)) throw failure(DecodeCode.INVALID_TAG);
        if (!list.isEmpty() && list.getElementType() != 10) {
            throw failure(DecodeCode.INVALID_TAG);
        }
        if (list.size() > BannerBlockEntity.MAX_PATTERNS) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        if (!list.isEmpty()) {
            // Pattern layers consume dyes (and may require a loom template).  v1 has no
            // reviewed source-custody lane for those ingredients, so deny before codec parsing.
            throw failure(DecodeCode.POLICY_DENIED);
        }
        DynamicOps<Tag> ops = registries.createSerializationContext(NbtOps.INSTANCE);
        BannerPatternLayers layers = BannerPatternLayers.CODEC.parse(ops, list)
                .resultOrPartial(message -> { })
                .orElseThrow(() -> failure(DecodeCode.INVALID_TAG));
        ArrayList<Value> values = new ArrayList<>(layers.layers().size());
        for (BannerPatternLayers.Layer layer : layers.layers()) {
            String hash = layer.pattern().unwrapKey()
                    .map(key -> key.location().getPath())
                    .orElseThrow(() -> failure(DecodeCode.UNKNOWN_TYPE));
            values.add(mapOf("pattern", new StringValue(hash),
                    "color", new LongValue(layer.color().getId())));
        }
        return new ListValue(values);
    }

    private static ListTag encodeBannerPatterns(ListValue values) {
        throw failure(DecodeCode.ADAPTER_FAILURE);
    }

    private static ListTag encodeBannerPatterns(
            ListValue values, HolderLookup.Provider registries) {
        requireProvider(registries);
        if (values.values().size() > BannerBlockEntity.MAX_PATTERNS) {
            throw failure(DecodeCode.PAYLOAD_TOO_LARGE);
        }
        if (!values.values().isEmpty()) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
        BannerPatternLayers layers = BannerPatternLayers.EMPTY;
        DynamicOps<Tag> ops = registries.createSerializationContext(NbtOps.INSTANCE);
        Tag encoded = BannerPatternLayers.CODEC.encodeStart(ops, layers)
                .resultOrPartial(message -> { })
                .orElseThrow(() -> failure(DecodeCode.ADAPTER_FAILURE));
        if (!(encoded instanceof ListTag result)) throw failure(DecodeCode.INVALID_TAG);
        return result;
    }

    private static void requireBannerTagShape(CompoundTag tag) {
        Set<String> keys = tag.getAllKeys();
        if (!keys.equals(Set.of("id"))
                && !keys.equals(Set.of("id", "CustomName"))
                && !keys.equals(Set.of("id", "patterns"))
                && !keys.equals(Set.of("id", "patterns", "CustomName"))) {
            throw failure(DecodeCode.UNKNOWN_FIELD);
        }
    }

    private static boolean verifyDecoded(
            HolderLookup.Provider registries, Adapter adapter, BlockEntity target, Payload payload) {
        try {
            requireProvider(registries);
            if (target == null || payload == null) return false;
            CompoundTag actual = target.saveWithoutMetadata(registries);
            actual.putString("id", adapter.blockEntityId());
            return BlockEntityPayloadBridge.decode(registries, adapter, actual).equals(payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static InventoryContents readDecoratedPotContents(
            HolderLookup.Provider registries, BlockEntity target) {
        requireProvider(registries);
        if (!(target instanceof DecoratedPotBlockEntity)) {
            throw failure(DecodeCode.HOST_MISMATCH);
        }
        CompoundTag live = target.saveWithoutMetadata(registries);
        live.putString("id", DECORATED_POT_ID);
        return inventoryContents(decode(registries, DECORATED_POT_ADAPTER, live));
    }

    private static void requireSign(Payload payload, SignAdapter adapter) {
        if (payload == null || !adapter.blockEntityId.equals(payload.blockEntityId())
                || !adapter.adapterId.equals(payload.adapterId())
                || payload.safetyClass() != SafetyClass.SAFE_METADATA) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        requireSemanticKeys(payload.semanticData(), Set.of("front", "back", "waxed"));
        if (booleanValue(payload.semanticData(), "waxed")
                || !freeSignFace(mapValue(payload.semanticData().values().get("front"), "front"))
                || !freeSignFace(mapValue(payload.semanticData().values().get("back"), "back"))) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
    }

    private static boolean freeSignFace(MapValue face) {
        return DyeColor.BLACK.getSerializedName().equals(stringValue(face, "color", true))
                && !booleanValue(face, "glowing");
    }

    private static void requireBanner(Payload payload) {
        if (payload == null || !BANNER_ID.equals(payload.blockEntityId())
                || !BANNER_ADAPTER_ID.equals(payload.adapterId())
                || payload.safetyClass() != SafetyClass.SAFE_METADATA) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        requireBannerSemanticKeys(payload.semanticData());
    }

    private static void requireBannerSemanticKeys(MapValue map) {
        Set<String> keys = map.values().keySet();
        if (!(keys.equals(Set.of("patterns")) || keys.equals(Set.of("patterns", "name")))) {
            throw failure(DecodeCode.UNKNOWN_FIELD);
        }
        if (!listValue(map.values().get("patterns"), "patterns").values().isEmpty()) {
            throw failure(DecodeCode.POLICY_DENIED);
        }
        if (keys.contains("name")) {
            safeText(stringValue(map, "name", true), MAX_CUSTOM_NAME_BYTES);
        }
    }

    private static void requireShulker(Payload payload) {
        if (payload == null || !SHULKER_BOX_ID.equals(payload.blockEntityId())
                || !SHULKER_BOX_ADAPTER_ID.equals(payload.adapterId())
                || payload.safetyClass() != SafetyClass.PAID_INVENTORY_CONTENTS) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        requireSemanticKeys(payload.semanticData(), Set.of("contents"));
        inventoryContents(payload);
    }

    private static void requirePot(Payload payload) {
        if (payload == null || !DECORATED_POT_ID.equals(payload.blockEntityId())
                || !DECORATED_POT_ADAPTER_ID.equals(payload.adapterId())
                || payload.safetyClass() != SafetyClass.SAFE_METADATA) {
            throw failure(DecodeCode.UNSAFE_PAYLOAD);
        }
        requireSemanticKeys(payload.semanticData(), Set.of("sherds"));
        ListValue sherds = listValue(payload.semanticData().values().get("sherds"), "sherds");
        if (sherds.values().size() != 4) throw failure(DecodeCode.INVALID_TAG);
        encodeSherds(sherds);
    }

    private static final class SignAdapter implements Adapter {
        private static final Set<String> FACE_KEYS = Set.of(
                "lines", "filtered", "filtered_present", "color", "glowing");
        private final boolean hanging;
        private final String blockEntityId;
        private final String adapterId;
        private final AdapterPolicy policy;

        private SignAdapter(boolean hanging) {
            this.hanging = hanging;
            this.blockEntityId = hanging ? HANGING_SIGN_ID : SIGN_ID;
            this.adapterId = hanging ? HANGING_SIGN_ADAPTER_ID : SIGN_ADAPTER_ID;
            this.policy = new AdapterPolicy(
                     "SURVIVAL_RECIPE",
                     blockEntityId,
                 BlockEntityPayloadBridge.compatibleHostBlocks(
                         hanging ? BlockEntityType.HANGING_SIGN : BlockEntityType.SIGN),
                     Set.of("front_text", "back_text", "is_waxed"),
                     REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                     16_384,
                     "plain_text_black_unwaxed_v1",
                    "identity_local_frame_v1",
                    "typed_sign_load_preserve_v1",
                    "typed_sign_semantic_v1",
                    List.of(),
                     "plain_black_unwaxed_v1",
                    "host_debit_policy_only",
                    hanging ? "hanging_sign_text_rotation_v1" : "sign_text_rotation_v1");
        }

        @Override
        public String adapterId() {
            return adapterId;
        }

        @Override
        public String blockEntityId() {
            return blockEntityId;
        }

        @Override
        public Set<String> compatibleHostBlocks() {
            return policy.compatibleHostBlocks();
        }

        @Override
        public AdapterPolicy policy() {
            return policy;
        }

        @Override
        public Payload decode(CompoundTag tag) {
            requireExactKeys(tag, Set.of("id", "front_text", "back_text", "is_waxed"));
            requireId(tag, blockEntityId);
            if ((tag.contains("front_text") && !tag.contains("front_text", 10))
                    || (tag.contains("back_text") && !tag.contains("back_text", 10))) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            MapValue front = tag.contains("front_text", 10)
                    ? decodeSignFace(tag.getCompound("front_text")) : emptySignFace();
            MapValue back = tag.contains("back_text", 10)
                    ? decodeSignFace(tag.getCompound("back_text")) : emptySignFace();
            boolean waxed = tag.contains("is_waxed")
                    ? booleanTag(tag, "is_waxed") : false;
            Payload payload = encodePayload(blockEntityId, SafetyClass.SAFE_METADATA, adapterId,
                    mapOf("front", front, "back", back, "waxed", new BooleanValue(waxed)));
            requireSign(payload, this);
            return payload;
        }

        @Override
        public Payload decode(HolderLookup.Provider registries, CompoundTag tag) {
            requireProvider(registries);
            requireExactKeys(tag, Set.of("id", "front_text", "back_text", "is_waxed"));
            requireId(tag, blockEntityId);
            if ((tag.contains("front_text") && !tag.contains("front_text", 10))
                    || (tag.contains("back_text") && !tag.contains("back_text", 10))) {
                throw failure(DecodeCode.INVALID_TAG);
            }
            MapValue front = tag.contains("front_text", 10)
                    ? decodeSignFace(tag.getCompound("front_text"), registries) : emptySignFace();
            MapValue back = tag.contains("back_text", 10)
                    ? decodeSignFace(tag.getCompound("back_text"), registries) : emptySignFace();
            boolean waxed = tag.contains("is_waxed")
                    ? booleanTag(tag, "is_waxed") : false;
            Payload payload = encodePayload(blockEntityId, SafetyClass.SAFE_METADATA, adapterId,
                    mapOf("front", front, "back", back, "waxed", new BooleanValue(waxed)));
            requireSign(payload, this);
            return payload;
        }

        @Override
        public Payload rotate(Payload payload, CardinalRotation rotation) {
            requireSign(payload, this);
            return payload;
        }

        @Override
        public CompoundTag encode(Payload payload) {
            requireSign(payload, this);
            MapValue root = payload.semanticData();
            requireSemanticKeys(root, Set.of("front", "back", "waxed"));
            CompoundTag tag = new CompoundTag();
            tag.put("front_text", encodeSignFace(mapValue(root.values().get("front"), "front")));
            tag.put("back_text", encodeSignFace(mapValue(root.values().get("back"), "back")));
            tag.putBoolean("is_waxed", booleanValue(root, "waxed"));
            return tag;
        }

        @Override
        public CompoundTag encode(HolderLookup.Provider registries, Payload payload) {
            requireProvider(registries);
            requireSign(payload, this);
            MapValue root = payload.semanticData();
            requireSemanticKeys(root, Set.of("front", "back", "waxed"));
            CompoundTag tag = new CompoundTag();
            tag.put("front_text", encodeSignFace(
                    mapValue(root.values().get("front"), "front"), registries));
            tag.put("back_text", encodeSignFace(
                    mapValue(root.values().get("back"), "back"), registries));
            tag.putBoolean("is_waxed", booleanValue(root, "waxed"));
            return tag;
        }

        @Override
        public boolean safe(Payload payload) {
            try {
                requireSign(payload, this);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public boolean safe(HolderLookup.Provider registries, Payload payload) {
            try {
                requireProvider(registries);
                requireSign(payload, this);
                encode(registries, payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public void apply(BlockEntity target, Payload payload) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }

        @Override
        public void apply(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            requireSign(payload, this);
            SignBlockEntity sign = requireSignTarget(target);
            sign.loadWithComponents(encode(registries, payload), registries);
            sign.setChanged();
        }

        @Override
        public boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        @Override
        public boolean verify(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            return verifyDecoded(registries, this, target, payload);
        }

        private static SignBlockEntity requireSignTarget(BlockEntity target) {
            if (!(target instanceof SignBlockEntity sign)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return sign;
        }

    }

    private static final class BannerAdapter implements Adapter {
        private final AdapterPolicy policy = new AdapterPolicy(
                 "SURVIVAL_RECIPE",
                 BANNER_ID,
                 BlockEntityPayloadBridge.compatibleHostBlocks(BlockEntityType.BANNER),
                  Set.of("patterns", "CustomName"),
                 REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                 4_096,
                "bounded_empty_patterns_plain_name_v1",
                "identity_local_frame_v1",
                "typed_banner_load_preserve_v1",
                "typed_banner_semantic_v1",
                List.of(),
                "patterns_denied_v1",
                "host_debit_policy_only",
                "banner_patterns_name_rotation_v1");

        @Override
        public String adapterId() {
            return BANNER_ADAPTER_ID;
        }

        @Override
        public String blockEntityId() {
            return BANNER_ID;
        }

        @Override
        public Set<String> compatibleHostBlocks() {
            return policy.compatibleHostBlocks();
        }

        @Override
        public AdapterPolicy policy() {
            return policy;
        }

        @Override
        public Payload decode(CompoundTag tag) {
            requireBannerTagShape(tag);
            requireId(tag, BANNER_ID);
            ListValue patterns = decodeBannerPatterns(tag);
            String name = tag.contains("CustomName")
                    ? safePlainComponent(tag.getString("CustomName"), MAX_CUSTOM_NAME_BYTES)
                    : null;
            LinkedHashMap<String, Value> data = new LinkedHashMap<>();
            data.put("patterns", patterns);
            if (name != null) data.put("name", new StringValue(name));
            return encodePayload(BANNER_ID, SafetyClass.SAFE_METADATA, BANNER_ADAPTER_ID,
                    new MapValue(data));
        }

        @Override
        public Payload decode(HolderLookup.Provider registries, CompoundTag tag) {
            requireProvider(registries);
            requireBannerTagShape(tag);
            requireId(tag, BANNER_ID);
            ListValue patterns = decodeBannerPatterns(tag, registries);
            String name = tag.contains("CustomName")
                    ? safePlainComponent(
                            tag.getString("CustomName"), MAX_CUSTOM_NAME_BYTES, registries)
                    : null;
            LinkedHashMap<String, Value> data = new LinkedHashMap<>();
            data.put("patterns", patterns);
            if (name != null) data.put("name", new StringValue(name));
            return encodePayload(BANNER_ID, SafetyClass.SAFE_METADATA, BANNER_ADAPTER_ID,
                    new MapValue(data));
        }

        @Override
        public Payload rotate(Payload payload, CardinalRotation rotation) {
            requireBanner(payload);
            return payload;
        }

        @Override
        public CompoundTag encode(Payload payload) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }

        @Override
        public CompoundTag encode(HolderLookup.Provider registries, Payload payload) {
            requireProvider(registries);
            requireBanner(payload);
            requireBannerSemanticKeys(payload.semanticData());
            CompoundTag tag = new CompoundTag();
            tag.put("patterns", encodeBannerPatterns(
                    listValue(payload.semanticData().values().get("patterns"), "patterns"),
                    registries));
            String name = stringValue(payload.semanticData(), "name", false);
            if (name != null) {
                tag.putString("CustomName", Component.Serializer.toJson(
                        Component.literal(name), registries));
            }
            return tag;
        }

        @Override
        public boolean safe(Payload payload) {
            try {
                requireBanner(payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public boolean safe(HolderLookup.Provider registries, Payload payload) {
            try {
                requireProvider(registries);
                requireBanner(payload);
                encode(registries, payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public void apply(BlockEntity target, Payload payload) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }

        @Override
        public void apply(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            requireBanner(payload);
            if (!(target instanceof BannerBlockEntity banner)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            ItemStack item = banner.getItem();
            item.set(DataComponents.BANNER_PATTERNS, BannerPatternLayers.EMPTY);
            String name = stringValue(payload.semanticData(), "name", false);
            if (name == null) {
                item.remove(DataComponents.CUSTOM_NAME);
            } else {
                item.set(DataComponents.CUSTOM_NAME, Component.literal(name));
            }
            banner.fromItem(item, banner.getBaseColor());
            banner.setChanged();
        }

        @Override
        public boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        @Override
        public boolean verify(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            return verifyDecoded(registries, this, target, payload);
        }
    }

    private static final class DecoratedPotAdapter implements Adapter {
        private final AdapterPolicy policy = new AdapterPolicy(
                 "SURVIVAL_RECIPE",
                 DECORATED_POT_ID,
                 BlockEntityPayloadBridge.compatibleHostBlocks(BlockEntityType.DECORATED_POT),
                 Set.of("sherds"),
                 REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                 1_024,
                "four_known_sherds_v1",
                "identity_local_frame_v1",
                "receipt_gated_decorated_pot_load_v1",
                "typed_decorated_pot_semantic_v1",
                List.of(),
                "exact_sherd_items_v1",
                "free_records_no_acquisition_or_debit_v1",
                "decorated_pot_atomic_sherd_receipt_v1");

        @Override
        public String adapterId() {
            return DECORATED_POT_ADAPTER_ID;
        }

        @Override
        public String blockEntityId() {
            return DECORATED_POT_ID;
        }

        @Override
        public Set<String> compatibleHostBlocks() {
            return policy.compatibleHostBlocks();
        }

        @Override
        public AdapterPolicy policy() {
            return policy;
        }

        @Override
        public Payload decode(CompoundTag tag) {
            requireExactKeys(tag, Set.of("id", "sherds"));
            requireId(tag, DECORATED_POT_ID);
            return encodePayload(
                    DECORATED_POT_ID,
                    SafetyClass.SAFE_METADATA,
                    DECORATED_POT_ADAPTER_ID,
                    mapOf("sherds", decodeSherds(tag)));
        }

        @Override
        public Payload rotate(Payload payload, CardinalRotation rotation) {
            requirePot(payload);
            return payload;
        }

        @Override
        public CompoundTag encode(Payload payload) {
            requirePot(payload);
            CompoundTag tag = new CompoundTag();
            tag.put("sherds", encodeSherds(
                    listValue(payload.semanticData().values().get("sherds"), "sherds")));
            return tag;
        }

        @Override
        public boolean safe(Payload payload) {
            try {
                requirePot(payload);
                encode(payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public void apply(BlockEntity target, Payload payload) {
            // A pot's four decorations are one atomic host-owned record.  Only the content runtime
            // may authorize the typed load through applyDecoratedPotAtomically.
            throw failure(DecodeCode.POLICY_DENIED);
        }

        private void applyAtomic(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            requirePot(payload);
            if (!(target instanceof DecoratedPotBlockEntity pot)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            pot.loadWithComponents(encode(registries, payload), registries);
            pot.setChanged();
        }

        @Override
        public boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        @Override
        public boolean verify(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            return verifyDecoded(registries, this, target, payload);
        }
    }

    private static final class ShulkerBoxAdapter implements Adapter {
        private final AdapterPolicy policy = new AdapterPolicy(
                 "SURVIVAL_RECIPE",
                 SHULKER_BOX_ID,
                 BlockEntityPayloadBridge.compatibleHostBlocks(BlockEntityType.SHULKER_BOX),
                 Set.of("Items"),
                 REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                 32_768,
                "exact_slot_item_fingerprint_v1",
                "identity_local_frame_v1",
                "typed_shulker_metadata_only_v1",
                "exact_slot_contents_v1",
                 List.of("slot", "item", "count", "fingerprint", "tag"),
                "exact_slot_contents_v1",
                "free_records_no_acquisition_or_debit_v1",
                "shulker_exact_contents_transfer_v1");

        @Override
        public String adapterId() {
            return SHULKER_BOX_ADAPTER_ID;
        }

        @Override
        public String blockEntityId() {
            return SHULKER_BOX_ID;
        }

        @Override
        public Set<String> compatibleHostBlocks() {
            return policy.compatibleHostBlocks();
        }

        @Override
        public AdapterPolicy policy() {
            return policy;
        }

        @Override
        public Payload decode(CompoundTag tag) {
            requireExactKeys(tag, Set.of("id", "Items"));
            requireId(tag, SHULKER_BOX_ID);
            InventoryContents contents = extractInventoryContents(tag, "Items");
            return encodePayload(SHULKER_BOX_ID, SafetyClass.PAID_INVENTORY_CONTENTS,
                    SHULKER_BOX_ADAPTER_ID, mapOf("contents", inventoryValue(contents)));
        }

        @Override
        public Payload decode(HolderLookup.Provider registries, CompoundTag tag) {
            requireProvider(registries);
            requireExactKeys(tag, Set.of("id", "Items"));
            requireId(tag, SHULKER_BOX_ID);
            InventoryContents contents = extractInventoryContents(registries, tag, "Items");
            return encodePayload(SHULKER_BOX_ID, SafetyClass.PAID_INVENTORY_CONTENTS,
                    SHULKER_BOX_ADAPTER_ID, mapOf("contents", inventoryValue(contents)));
        }

        @Override
        public Payload rotate(Payload payload, CardinalRotation rotation) {
            requireShulker(payload);
            return payload;
        }

        @Override
        public CompoundTag encode(Payload payload) {
            requireShulker(payload);
            // Inventory is never wholesale-loaded. The exact transfer runtime owns Items.
            return new CompoundTag();
        }

        @Override
        public boolean safe(Payload payload) {
            try {
                requireShulker(payload);
                inventoryContents(payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public void apply(BlockEntity target, Payload payload) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }

        @Override
        public void apply(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            requireShulker(payload);
            if (!(target instanceof ShulkerBoxBlockEntity shulker)) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            CompoundTag liveTag = shulker.saveWithoutMetadata(registries);
            liveTag.putString("id", SHULKER_BOX_ID);
            if (!payload.equals(BlockEntityPayloadBridge.decode(registries, this, liveTag))) {
                throw failure(DecodeCode.POLICY_DENIED);
            }
            // A matching live container is already settled; no raw inventory load is permitted.
            shulker.setChanged();
        }

        @Override
        public boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        @Override
        public boolean verify(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            try {
                requireProvider(registries);
                requireShulker(payload);
                if (!(target instanceof ShulkerBoxBlockEntity shulker)) return false;
                CompoundTag liveTag = shulker.saveWithoutMetadata(registries);
                liveTag.putString("id", SHULKER_BOX_ID);
                return payload.equals(BlockEntityPayloadBridge.decode(registries, this, liveTag));
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    private static final class EmptyEnchantingTableAdapter implements Adapter {
        private static final AdapterPolicy POLICY = new AdapterPolicy(
                 "SURVIVAL_RECIPE",
                 ENCHANTING_TABLE_ID,
                 Set.of(ENCHANTING_TABLE_ID),
                 Set.of(),
                 REVIEWED_REJECTED_EXECUTABLE_FIELDS,
                 0,
                "empty_payload_v1",
                "identity_empty_v1",
                "host_default_no_payload_apply",
                "payload_absent_v1",
                List.of(),
                "none",
                "host_debit_policy_only",
                "enchanting_table_empty_payload_v1");

        private static final Payload EMPTY = encodePayload(
                ENCHANTING_TABLE_ID,
                SafetyClass.SAFE_METADATA,
                ENCHANTING_TABLE_ADAPTER_ID,
                new MapValue(Map.of()));

        @Override
        public String adapterId() {
            return ENCHANTING_TABLE_ADAPTER_ID;
        }

        @Override
        public String blockEntityId() {
            return ENCHANTING_TABLE_ID;
        }

        @Override
        public Set<String> compatibleHostBlocks() {
            return POLICY.compatibleHostBlocks();
        }

        @Override
        public AdapterPolicy policy() {
            return POLICY;
        }

        @Override
        public Payload decode(CompoundTag boundedStructuralTag) {
            if (!boundedStructuralTag.getAllKeys().equals(EMPTY_ENCHANTING_TABLE_KEYS)) {
                for (String key : boundedStructuralTag.getAllKeys()) {
                    if (UNSAFE_STACK_KEYS.contains(normalize(key, "NBT key").toLowerCase(Locale.ROOT))) {
                        throw unsafeKey(key);
                    }
                }
                throw failure(DecodeCode.UNKNOWN_FIELD);
            }
            if (!boundedStructuralTag.contains("id", 8)
                    || !ENCHANTING_TABLE_ID.equals(normalizeIdentifier(
                    boundedStructuralTag.getString("id"), "block entity id"))) {
                throw failure(DecodeCode.HOST_MISMATCH);
            }
            return EMPTY;
        }

        @Override
        public Payload rotate(Payload payload, CardinalRotation rotation) {
            requireEmpty(payload);
            return EMPTY;
        }

        @Override
        public CompoundTag encode(Payload payload) {
            requireEmpty(payload);
            return new CompoundTag();
        }

        @Override
        public boolean safe(Payload payload) {
            try {
                requireEmpty(payload);
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        @Override
        public void apply(BlockEntity target, Payload payload) {
            throw failure(DecodeCode.ADAPTER_FAILURE);
        }

        @Override
        public void apply(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            requireProvider(registries);
            requireEmpty(payload);
            BlockEntity checked = Objects.requireNonNull(target, "target");
            checked.loadWithComponents(new CompoundTag(), registries);
            checked.setChanged();
        }

        @Override
        public boolean verify(BlockEntity target, Payload payload) {
            return false;
        }

        @Override
        public boolean verify(
                HolderLookup.Provider registries, BlockEntity target, Payload payload) {
            try {
                requireProvider(registries);
                requireEmpty(payload);
                return Objects.requireNonNull(target, "target")
                        .saveWithoutMetadata(registries).isEmpty();
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private static void requireEmpty(Payload payload) {
            if (payload == null
                    || !ENCHANTING_TABLE_ID.equals(payload.blockEntityId())
                    || !ENCHANTING_TABLE_ADAPTER_ID.equals(payload.adapterId())
                    || payload.safetyClass() != SafetyClass.SAFE_METADATA
                    || !payload.semanticData().values().isEmpty()) {
                throw failure(DecodeCode.UNSAFE_PAYLOAD);
            }
        }
    }
}
