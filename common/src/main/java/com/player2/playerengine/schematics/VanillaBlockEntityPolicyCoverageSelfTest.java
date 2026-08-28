package com.player2.playerengine.schematics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;

/** Fails closed if any vanilla block-entity type lacks one exact reviewed policy row. */
public final class VanillaBlockEntityPolicyCoverageSelfTest {
    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    private static final String RESOURCE =
            "/data/playerengine/schematic_catalog/v1/vanilla-block-entity-policy.json";

    private VanillaBlockEntityPolicyCoverageSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        JsonObject root;
        try (InputStream input = VanillaBlockEntityPolicyCoverageSelfTest.class
                .getResourceAsStream(RESOURCE)) {
            require(input != null, "block-entity policy packaged");
            root = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8))
                    .getAsJsonObject();
        }
        require(root.get("schemaVersion").getAsInt() == 1, "block-entity policy schema");
        JsonArray rows = root.getAsJsonArray("rows");
        require(root.get("exactRegisteredCount").getAsInt() == rows.size(),
                "declared block-entity row count");
        Set<String> policyIds = new HashSet<>();
        Set<String> executableIds = new HashSet<>();
        for (JsonElement element : rows) {
            JsonObject row = element.getAsJsonObject();
            String id = required(row, "blockEntityTypeId");
            require(id.startsWith("minecraft:") && id.indexOf('*') < 0,
                    "exact vanilla block-entity id");
            require(policyIds.add(id), "duplicate block-entity row: " + id);
            String classification = required(row, "classification");
            require(Set.of("SURVIVAL_RECIPE", "OPERATOR_FREE_BUILD", "UNSAFE_DENIED")
                            .contains(classification),
                    "known block-entity classification");
            for (String field : Set.of(
                    "semanticNormalizer", "cardinalRotationAdapter", "versionApplyMethod",
                    "liveVerifier", "exactContentCostRule", "freeBuildingBehavior", "fixture")) {
                required(row, field);
            }
            if ("UNSAFE_DENIED".equals(classification)) {
                require(!row.has("adapterId"), "denied block-entity names no adapter: " + id);
                require(row.get("maximumSemanticPayloadBytes").getAsInt() == 0,
                        "denied block-entity payload cap: " + id);
                require("denied_v1".equals(required(row, "semanticNormalizer")),
                        "denied block-entity normalizer");
                require("denied_v1".equals(required(row, "cardinalRotationAdapter")),
                        "denied block-entity rotation adapter: " + id);
                require("denied_v1".equals(required(row, "versionApplyMethod")),
                        "denied block-entity apply seam: " + id);
                require("denied_v1".equals(required(row, "liveVerifier")),
                        "denied block-entity verifier: " + id);
                require(strings(row.getAsJsonArray("acceptedStructuralFields")).isEmpty(),
                        "denied block-entity structural fields: " + id);
                require(strings(row.getAsJsonArray("inventorySlotSchema")).isEmpty(),
                        "denied block-entity inventory schema: " + id);
                require("none".equals(required(row, "exactContentCostRule")),
                        "denied block-entity content cost: " + id);
                require("denied".equals(required(row, "freeBuildingBehavior")),
                        "denied block-entity free-building behavior: " + id);
                require("denial_v1".equals(required(row, "fixture")),
                        "denied block-entity fixture: " + id);
                require(BlockEntityPayloadBridge.adapterFor(id).isEmpty(),
                        "denied block-entity has no executable adapter: " + id);
            } else {
                require(!"denied_v1".equals(required(row, "semanticNormalizer")),
                        "supported block-entity normalizer");
                String adapterId = required(row, "adapterId");
                BlockEntityPayloadBridge.Adapter adapter =
                        BlockEntityPayloadBridge.adapterFor(id).orElse(null);
                require(adapter != null, "supported block-entity adapter: " + id);
                require(adapterId.equals(adapter.adapterId()), "adapter identity: " + id);
                executableIds.add(id);
                BlockEntityPayloadBridge.AdapterPolicy policy = adapter.policy();
                require(classification.equals(policy.classification()),
                        "adapter classification: " + id);
                require(id.equals(policy.blockEntityTypeId()), "adapter type id: " + id);
                require(new HashSet<>(strings(row.getAsJsonArray("compatibleHostBlocks")))
                                .equals(policy.compatibleHostBlocks()),
                        "adapter host blocks: " + id);
                List<String> acceptedFields = strings(row.getAsJsonArray("acceptedStructuralFields"));
                require(acceptedFields.size() == policy.acceptedStructuralFields().size()
                                && new HashSet<>(acceptedFields)
                                        .equals(policy.acceptedStructuralFields()),
                        "adapter accepted structural fields: " + id);
                List<String> rejectedFields = strings(row.getAsJsonArray("rejectedExecutableFields"));
                require(rejectedFields.size() == policy.rejectedExecutableFields().size()
                                && new HashSet<>(rejectedFields)
                                        .equals(policy.rejectedExecutableFields()),
                        "adapter rejected executable fields: " + id);
                require(row.get("maximumSemanticPayloadBytes").getAsInt()
                                == policy.maximumSemanticPayloadBytes(),
                        "adapter payload cap: " + id);
                require(required(row, "semanticNormalizer").equals(policy.semanticNormalizer()),
                        "adapter semantic normalizer: " + id);
                require(required(row, "cardinalRotationAdapter")
                                .equals(policy.cardinalRotationAdapter()),
                        "adapter rotation adapter: " + id);
                require(required(row, "versionApplyMethod").equals(policy.versionApplyMethod()),
                        "adapter apply seam: " + id);
                require(required(row, "liveVerifier").equals(policy.liveVerifier()),
                        "adapter verifier seam: " + id);
                require(strings(row.getAsJsonArray("inventorySlotSchema"))
                                .equals(policy.inventorySlotSchema()),
                        "adapter inventory schema: " + id);
                require(required(row, "exactContentCostRule")
                                .equals(policy.exactContentCostRule()),
                        "adapter content cost: " + id);
                require(required(row, "freeBuildingBehavior")
                                .equals(policy.freeBuildingBehavior()),
                        "adapter free-building behavior: " + id);
                require(required(row, "fixture").equals(policy.fixture()),
                        "adapter fixture: " + id);
            }
        }
        Set<String> registryIds = new HashSet<>();
        BuiltInRegistries.BLOCK_ENTITY_TYPE.keySet().forEach(location -> {
            if ("minecraft".equals(location.getNamespace())) {
                registryIds.add(location.toString());
            }
        });
        require(policyIds.equals(registryIds), "block-entity policy exact live-registry coverage");
        require(executableIds.equals(BlockEntityPayloadBridge.registeredAdapterIds()),
                "executable adapter set exactly matches safe policy rows");
        require("91ed336e376c7edfeb592a53c4a422bd55af9b07c50e1d64dd5d89b1e390ee44"
                        .equals(BlockEntityPayloadBridge.normalizerDigest()),
                "reviewed executable normalizer digest");

        CompoundTag safeTag = new CompoundTag();
        safeTag.putString("id", "minecraft:enchanting_table");
        BlockEntityPayloadBridge.Adapter adapter =
                BlockEntityPayloadBridge.adapterFor("minecraft:enchanting_table").orElseThrow();
        BlockEntityPayloadBridge.Payload payload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:enchanting_table", safeTag);
        require(BlockEntityPayloadBridge.requireAdapter(payload) == adapter,
                "payload-bound adapter selection");
        require(payload.semanticData().values().isEmpty(), "empty enchanting payload canonical");
        require(BlockEntityPayloadBridge.decode(TEST_REGISTRIES, adapter, safeTag).equals(payload),
                "adapter decode parity");
        require(BlockEntityPayloadBridge.rotate(
                        payload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.WEST).equals(payload),
                "empty enchanting payload rotation parity");
        require(BlockEntityPayloadBridge.encode(TEST_REGISTRIES, adapter, payload).isEmpty(),
                "empty enchanting payload encodes to empty structural data");
        EnchantingTableBlockEntity blockEntity = new EnchantingTableBlockEntity(
                BlockPos.ZERO, Blocks.ENCHANTING_TABLE.defaultBlockState());
        BlockEntityPayloadBridge.apply(TEST_REGISTRIES, blockEntity, payload);
        require(BlockEntityPayloadBridge.verify(TEST_REGISTRIES, blockEntity, payload),
                "1.21.1 apply/verify seam parity");
        BlockEntityPayloadBridge.Adapter impostor = new BlockEntityPayloadBridge.Adapter() {
            @Override public String adapterId() { return adapter.adapterId(); }
            @Override public String blockEntityId() { return adapter.blockEntityId(); }
            @Override public BlockEntityPayloadBridge.Payload decode(CompoundTag tag) {
                return adapter.decode(tag);
            }
            @Override public BlockEntityPayloadBridge.Payload rotate(
                    BlockEntityPayloadBridge.Payload value,
                    com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                            .CardinalRotation rotation) {
                return adapter.rotate(value, rotation);
            }
            @Override public CompoundTag encode(BlockEntityPayloadBridge.Payload value) {
                return adapter.encode(value);
            }
            @Override public boolean safe(BlockEntityPayloadBridge.Payload value) {
                return adapter.safe(value);
            }
        };
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.apply(TEST_REGISTRIES, impostor, blockEntity, payload));

        expectDecode(BlockEntityPayloadBridge.DecodeCode.UNKNOWN_FIELD, () -> {
            CompoundTag malformed = safeTag.copy();
            malformed.putString("CustomName", "denied");
            BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:enchanting_table", malformed);
        });
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD, () -> {
            CompoundTag unsafe = safeTag.copy();
            unsafe.putString("Command", "say denied");
            BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:enchanting_table", unsafe);
        });
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED, () -> {
            CompoundTag denied = new CompoundTag();
            denied.putString("id", "minecraft:chest");
            BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:chest", denied);
        });

        safeMetadataFixtures();
        unsafeAndRawBypassFixtures(adapter, blockEntity);
    }

    private static String required(JsonObject object, String field) {
        require(object.has(field) && object.get(field).isJsonPrimitive(), "field " + field);
        String value = object.get(field).getAsString();
        require(!value.isBlank(), "nonblank " + field);
        return value;
    }

    private static List<String> strings(JsonArray array) {
        ArrayList<String> values = new ArrayList<>();
        for (JsonElement element : array) {
            require(element.isJsonPrimitive() && element.getAsJsonPrimitive().isString(),
                    "string array value");
            values.add(element.getAsString());
        }
        return List.copyOf(values);
    }

    private static void safeMetadataFixtures() {
        CompoundTag sign = signTag("minecraft:sign", "front line", "back line");
        BlockEntityPayloadBridge.Payload signPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:oak_sign", sign);
        require(BlockEntityPayloadBridge.rotate(signPayload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.EAST).equals(signPayload),
                "sign local-frame rotation is stable");
        require(!BlockEntityPayloadBridge.encode(TEST_REGISTRIES, signPayload).contains("x"),
                "coordinates never encode into sign payload");
        CompoundTag emptyFilteredSign = signTag("minecraft:sign", "front line", "back line");
        ListTag emptyFilteredLines = new ListTag();
        for (int index = 0; index < 4; index++) {
            emptyFilteredLines.add(StringTag.valueOf("{\"text\":\"\"}"));
        }
        emptyFilteredSign.getCompound("front_text").put("filtered_messages", emptyFilteredLines);
        CompoundTag filteredEmptyEncoded = BlockEntityPayloadBridge.encode(
                TEST_REGISTRIES,
                BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:oak_sign", emptyFilteredSign));
        require(!filteredEmptyEncoded.getCompound("front_text").contains("filtered_messages"),
                "empty filtered sign lines normalize to vanilla raw text");
        filteredEmptyEncoded.putString("id", signPayload.blockEntityId());
        require(BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:oak_sign", filteredEmptyEncoded)
                        .equals(BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:oak_sign", emptyFilteredSign)),
                "empty filtered sign normalization is reload stable");
        SignBlockEntity signEntity = new SignBlockEntity(
                BlockPos.ZERO, Blocks.OAK_SIGN.defaultBlockState());
        BlockEntityPayloadBridge.apply(TEST_REGISTRIES, signEntity, signPayload);
        require(BlockEntityPayloadBridge.verify(TEST_REGISTRIES, signEntity, signPayload),
                "sign typed apply/verify");
        SignBlockEntity capabilityTaintedSign = new SignBlockEntity(
                BlockPos.ZERO, Blocks.OAK_SIGN.defaultBlockState()) {
            @Override
            protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
                super.saveAdditional(tag, registries);
                tag.put("NeoForgeData", new CompoundTag());
            }
        };
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.apply(
                        TEST_REGISTRIES, capabilityTaintedSign, signPayload));
        require(capabilityTaintedSign.getFrontText().getMessage(0, false).getString().isEmpty(),
                "live capability preflight rejects before sign mutation");

        CompoundTag hanging = signTag("minecraft:hanging_sign", "hanging", "back");
        BlockEntityPayloadBridge.Payload hangingPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:oak_hanging_sign", hanging);
        require(BlockEntityPayloadBridge.rotate(hangingPayload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.SOUTH).equals(hangingPayload),
                "hanging sign local-frame rotation is stable");
        HangingSignBlockEntity hangingEntity = new HangingSignBlockEntity(
                BlockPos.ZERO, Blocks.OAK_HANGING_SIGN.defaultBlockState());
        BlockEntityPayloadBridge.apply(TEST_REGISTRIES, hangingEntity, hangingPayload);
        require(BlockEntityPayloadBridge.verify(TEST_REGISTRIES, hangingEntity, hangingPayload),
                "hanging sign typed apply/verify");

        CompoundTag banner = new CompoundTag();
        banner.putString("id", "minecraft:banner");
        ListTag patterns = new ListTag();
        banner.put("patterns", patterns);
        banner.putString("CustomName", "{\"text\":\"banner\"}");
        BlockEntityPayloadBridge.Payload bannerPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:white_banner", banner);
        require(BlockEntityPayloadBridge.rotate(bannerPayload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.WEST).equals(bannerPayload),
                "banner local-frame rotation is stable");
        BannerBlockEntity bannerEntity = new BannerBlockEntity(
                BlockPos.ZERO, Blocks.WHITE_BANNER.defaultBlockState());
        BlockEntityPayloadBridge.apply(TEST_REGISTRIES, bannerEntity, bannerPayload);
        require(BlockEntityPayloadBridge.verify(TEST_REGISTRIES, bannerEntity, bannerPayload),
                "banner typed apply/verify");

        CompoundTag pot = new CompoundTag();
        pot.putString("id", "minecraft:decorated_pot");
        ListTag sherds = new ListTag();
        sherds.add(StringTag.valueOf("minecraft:brick"));
        sherds.add(StringTag.valueOf("minecraft:angler_pottery_sherd"));
        sherds.add(StringTag.valueOf("minecraft:brick"));
        sherds.add(StringTag.valueOf("minecraft:snort_pottery_sherd"));
        pot.put("sherds", sherds);
        BlockEntityPayloadBridge.Payload potPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:decorated_pot", pot);
        require(BlockEntityPayloadBridge.rotate(potPayload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.NORTH).equals(potPayload),
                "decorated-pot ordered sherd rotation is stable");
        require(BlockEntityPayloadBridge.inventoryContents(potPayload).stacks().size() == 4,
                "decorated-pot exact four-sherd content extraction");
        CompoundTag potExtra = pot.copy();
        potExtra.putString("foreign", "denied");
        expectDecode(BlockEntityPayloadBridge.DecodeCode.UNKNOWN_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:decorated_pot", potExtra));
        CompoundTag potUnknownSherd = pot.copy();
        potUnknownSherd.getList("sherds", 8).set(
                0, StringTag.valueOf("minecraft:unknown_pottery_sherd"));
        expectDecode(BlockEntityPayloadBridge.DecodeCode.UNKNOWN_TYPE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:decorated_pot", potUnknownSherd));
        CompoundTag potForgeData = pot.copy();
        potForgeData.put("ForgeData", new CompoundTag());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:decorated_pot", potForgeData));
        DecoratedPotBlockEntity potEntity = new DecoratedPotBlockEntity(
                BlockPos.ZERO, Blocks.DECORATED_POT.defaultBlockState());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.apply(TEST_REGISTRIES, potEntity, potPayload));

        CompoundTag shulker = new CompoundTag();
        shulker.putString("id", "minecraft:shulker_box");
        ListTag items = new ListTag();
        CompoundTag stack = new CompoundTag();
        stack.putByte("Slot", (byte) 3);
        stack.putString("id", "minecraft:stone");
        stack.putByte("count", (byte) 4);
        items.add(stack);
        shulker.put("Items", items);
        BlockEntityPayloadBridge.Payload shulkerPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:shulker_box", shulker);
        require(BlockEntityPayloadBridge.rotate(shulkerPayload,
                        com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                                .CardinalRotation.WEST).equals(shulkerPayload),
                "shulker exact contents rotation is stable");
        require(BlockEntityPayloadBridge.inventoryContents(shulkerPayload).stacks().size() == 1,
                "shulker exact content extraction");
        ShulkerBoxBlockEntity shulkerEntity = new ShulkerBoxBlockEntity(
                BlockPos.ZERO, Blocks.SHULKER_BOX.defaultBlockState());
        shulkerEntity.setItem(3, new ItemStack(Items.STONE, 4));
        BlockEntityPayloadBridge.apply(TEST_REGISTRIES, shulkerEntity, shulkerPayload);
        require(BlockEntityPayloadBridge.verify(TEST_REGISTRIES, shulkerEntity, shulkerPayload),
                "shulker exact live content verify");
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED, () -> {
            ShulkerBoxBlockEntity empty = new ShulkerBoxBlockEntity(
                    BlockPos.ZERO, Blocks.SHULKER_BOX.defaultBlockState());
            BlockEntityPayloadBridge.apply(TEST_REGISTRIES, empty, shulkerPayload);
        });
    }

    private static CompoundTag signTag(String id, String front, String back) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", id);
        tag.putInt("x", 700);
        tag.putInt("y", -4);
        tag.putInt("z", 12);
        tag.put("front_text", signFace(front, "black", false));
        tag.put("back_text", signFace(back, "black", false));
        tag.putBoolean("is_waxed", false);
        return tag;
    }

    private static CompoundTag signFace(String line, String color, boolean glowing) {
        CompoundTag tag = new CompoundTag();
        ListTag messages = new ListTag();
        messages.add(StringTag.valueOf("{\"text\":\"" + line + "\"}"));
        messages.add(StringTag.valueOf("{\"text\":\"\"}"));
        messages.add(StringTag.valueOf("{\"text\":\"\"}"));
        messages.add(StringTag.valueOf("{\"text\":\"\"}"));
        tag.put("messages", messages);
        ListTag filtered = new ListTag();
        filtered.add(StringTag.valueOf("{\"text\":\"" + line + " filtered\"}"));
        filtered.add(StringTag.valueOf("{\"text\":\"\"}"));
        filtered.add(StringTag.valueOf("{\"text\":\"\"}"));
        filtered.add(StringTag.valueOf("{\"text\":\"\"}"));
        tag.put("filtered_messages", filtered);
        tag.putString("color", color);
        tag.putBoolean("has_glowing_text", glowing);
        return tag;
    }

    private static void unsafeAndRawBypassFixtures(
            BlockEntityPayloadBridge.Adapter adapter, EnchantingTableBlockEntity table) {
        CompoundTag unsafeSign = signTag("minecraft:sign", "unsafe", "");
        unsafeSign.getCompound("front_text").getList("messages", 8).set(
                0, StringTag.valueOf(
                        "{\"text\":\"unsafe\",\"clickEvent\":{\"action\":\"run_command\",\"value\":\"say x\"}}"));
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:oak_sign", unsafeSign));
        CompoundTag paidSignFeature = signTag("minecraft:sign", "restricted", "");
        paidSignFeature.getCompound("front_text").putString("color", "blue");
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:oak_sign", paidSignFeature));

        CompoundTag patternedBanner = new CompoundTag();
        patternedBanner.putString("id", "minecraft:banner");
        ListTag deniedPatterns = new ListTag();
        CompoundTag deniedPattern = new CompoundTag();
        deniedPattern.putString("pattern", "minecraft:base");
        deniedPattern.putString("color", "black");
        deniedPatterns.add(deniedPattern);
        patternedBanner.put("patterns", deniedPatterns);
        patternedBanner.putString("CustomName", "{\"text\":\"banner\"}");
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:white_banner", patternedBanner));

        CompoundTag unsafeContents = new CompoundTag();
        unsafeContents.putString("id", "minecraft:shulker_box");
        ListTag items = new ListTag();
        CompoundTag loot = new CompoundTag();
        loot.putByte("Slot", (byte) 0);
        loot.putString("id", "minecraft:stone");
        loot.putByte("count", (byte) 1);
        loot.putString("LootTable", "minecraft:chests/simple_dungeon");
        items.add(loot);
        unsafeContents.put("Items", items);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", unsafeContents));
        CompoundTag forgeCaps = emptyShulkerTag();
        forgeCaps.put("ForgeCaps", new CompoundTag());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", forgeCaps));
        CompoundTag forgeData = emptyShulkerTag();
        forgeData.put("ForgeData", new CompoundTag());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", forgeData));
        CompoundTag capabilities = emptyShulkerTag();
        capabilities.put("Capabilities", new CompoundTag());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", capabilities));
        for (String rootKey : List.of("NeoForgeData", "neoforge:attachments", "components")) {
            CompoundTag rootState = emptyShulkerTag();
            rootState.put(rootKey, new CompoundTag());
            expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                    () -> BlockEntityPayloadBridge.decode(
                            TEST_REGISTRIES, "minecraft:shulker_box", rootState));
        }
        for (String componentId : List.of(
                "minecraft:entity_data", "minecraft:bucket_entity_data",
                "minecraft:block_entity_data", "minecraft:container",
                "minecraft:bundle_contents", "minecraft:charged_projectiles",
                "minecraft:container_loot")) {
            CompoundTag componentState = singleStoneShulkerTag(0, 1);
            CompoundTag components = new CompoundTag();
            components.put(componentId, new CompoundTag());
            componentState.getList("Items", 10).getCompound(0).put("components", components);
            expectDecode(BlockEntityPayloadBridge.DecodeCode.EXECUTABLE_FIELD,
                    () -> BlockEntityPayloadBridge.decode(
                            TEST_REGISTRIES, "minecraft:shulker_box", componentState));
        }
        CompoundTag unknownInventoryField = singleStoneShulkerTag(0, 1);
        unknownInventoryField.getList("Items", 10).getCompound(0)
                .putString("foreign", "denied");
        expectDecode(BlockEntityPayloadBridge.DecodeCode.UNKNOWN_FIELD,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", unknownInventoryField));
        CompoundTag outOfRangeSlot = singleStoneShulkerTag(0, 1);
        outOfRangeSlot.getList("Items", 10).getCompound(0).putByte("Slot", (byte) 27);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.PAYLOAD_TOO_LARGE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", outOfRangeSlot));
        CompoundTag overstacked = singleStoneShulkerTag(0, 1);
        overstacked.getList("Items", 10).getCompound(0).putByte("count", (byte) 65);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.PAYLOAD_TOO_LARGE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", overstacked));
        CompoundTag unstackable = singleStoneShulkerTag(0, 1);
        unstackable.getList("Items", 10).getCompound(0)
                .putString("id", "minecraft:diamond_sword");
        unstackable.getList("Items", 10).getCompound(0).putByte("count", (byte) 2);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.PAYLOAD_TOO_LARGE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", unstackable));
        CompoundTag nestedShulker = new CompoundTag();
        nestedShulker.putString("id", "minecraft:shulker_box");
        ListTag nestedItems = new ListTag();
        CompoundTag nestedStack = new CompoundTag();
        nestedStack.putByte("Slot", (byte) 0);
        nestedStack.putString("id", "minecraft:shulker_box");
        nestedStack.putByte("count", (byte) 1);
        nestedItems.add(nestedStack);
        nestedShulker.put("Items", nestedItems);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", nestedShulker));
        BlockEntityPayloadBridge.MapValue nestedEntry = new BlockEntityPayloadBridge.MapValue(
                Map.of(
                        "slot", new BlockEntityPayloadBridge.LongValue(0),
                         "item", new BlockEntityPayloadBridge.StringValue("minecraft:shulker_box"),
                         "count", new BlockEntityPayloadBridge.LongValue(1),
                         "fingerprint", new BlockEntityPayloadBridge.StringValue(
                                 BlockEntityPayloadBridge.taglessStackFingerprint("minecraft:shulker_box")),
                         "tag", new BlockEntityPayloadBridge.BytesValue(
                                 new byte[] {10, 0, 0, 0, 0})));
        BlockEntityPayloadBridge.Payload nestedSemantic = new BlockEntityPayloadBridge.Payload(
                "minecraft:shulker_box",
                "playerengine:exact-shulker-contents-v1",
                BlockEntityPayloadBridge.SafetyClass.PAID_INVENTORY_CONTENTS,
                new BlockEntityPayloadBridge.MapValue(Map.of(
                        "contents", new BlockEntityPayloadBridge.ListValue(List.of(nestedEntry)))));
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> BlockEntityPayloadBridge.inventoryContents(nestedSemantic));
        CompoundTag tagged = new CompoundTag();
        tagged.putString("id", "minecraft:shulker_box");
        ListTag taggedItems = new ListTag();
        CompoundTag taggedStack = new CompoundTag();
        taggedStack.putByte("Slot", (byte) 1);
        taggedStack.putString("id", "minecraft:stone");
        taggedStack.putByte("count", (byte) 64);
        CompoundTag ordinaryTag = new CompoundTag();
        ordinaryTag.putInt("minecraft:custom_model_data", 17);
        taggedStack.put("components", ordinaryTag);
        taggedItems.add(taggedStack);
        tagged.put("Items", taggedItems);
        BlockEntityPayloadBridge.Payload taggedPayload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:shulker_box", tagged);
        require(BlockEntityPayloadBridge.inventoryContents(taggedPayload).stacks().get(0).count() == 64
                        && BlockEntityPayloadBridge.inventoryContents(taggedPayload).stacks().get(0)
                                .canonicalItemTag().equals(ordinaryTag),
                "ordinary tagged stack uses item tag max-stack semantics");
        canonicalNumericTagFixtures();
        CompoundTag taggedUnstackable = tagged.copy();
        CompoundTag taggedSword = taggedUnstackable.getList("Items", 10).getCompound(0);
        taggedSword.putString("id", "minecraft:diamond_sword");
        taggedSword.putByte("count", (byte) 2);
        expectDecode(BlockEntityPayloadBridge.DecodeCode.PAYLOAD_TOO_LARGE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", taggedUnstackable));
        CompoundTag duplicateSlot = singleStoneShulkerTag(0, 1);
        duplicateSlot.getList("Items", 10).add(duplicateSlot.getList("Items", 10).getCompound(0).copy());
        expectDecode(BlockEntityPayloadBridge.DecodeCode.ADAPTER_FAILURE,
                () -> BlockEntityPayloadBridge.decode(TEST_REGISTRIES, "minecraft:shulker_box", duplicateSlot));

        BlockEntityPayloadBridge.Adapter defaultOnly = new BlockEntityPayloadBridge.Adapter() {
            @Override public String adapterId() { return adapter.adapterId(); }
            @Override public String blockEntityId() { return adapter.blockEntityId(); }
            @Override public BlockEntityPayloadBridge.Payload decode(CompoundTag value) {
                return adapter.decode(value);
            }
            @Override public BlockEntityPayloadBridge.Payload rotate(
                    BlockEntityPayloadBridge.Payload value,
                    com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint
                            .CardinalRotation rotation) {
                return value;
            }
            @Override public CompoundTag encode(BlockEntityPayloadBridge.Payload value) {
                return new CompoundTag();
            }
            @Override public boolean safe(BlockEntityPayloadBridge.Payload value) { return true; }
        };
        expectDecode(BlockEntityPayloadBridge.DecodeCode.POLICY_DENIED,
                () -> defaultOnly.apply(table, BlockEntityPayloadBridge.decode(
                        TEST_REGISTRIES, "minecraft:enchanting_table", enchantingTag())));
    }

    private static CompoundTag enchantingTag() {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", "minecraft:enchanting_table");
        return tag;
    }

    private static void canonicalNumericTagFixtures() {
        CompoundTag original = new CompoundTag();
        CompoundTag nested = new CompoundTag();
        nested.putByte("byte", (byte) -7);
        nested.putShort("short", (short) -321);
        nested.putInt("int", -1234567);
        nested.putLong("long", -9876543210L);
        nested.putFloat("float", Float.intBitsToFloat(0x7fc12345));
        nested.putDouble("double", Double.longBitsToDouble(0x7ff8000000001234L));
        CompoundTag customData = new CompoundTag();
        customData.put("nested", nested);
        original.put("minecraft:custom_data", customData);

        CompoundTag shulker = singleStoneShulkerTag(2, 1);
        shulker.getList("Items", 10).getCompound(0).put("components", original);
        BlockEntityPayloadBridge.Payload payload = BlockEntityPayloadBridge.decode(
                TEST_REGISTRIES, "minecraft:shulker_box", shulker);
        CompoundTag roundTripped = BlockEntityPayloadBridge.inventoryContents(payload)
                .stacks().get(0).canonicalItemTag();
        require(BlockEntityPayloadBridge.canonicalTagSha256(original)
                        .equals(BlockEntityPayloadBridge.canonicalTagSha256(roundTripped)),
                "nested numeric item tag canonical roundtrip digest");
        CompoundTag decoded = roundTripped.getCompound("minecraft:custom_data").getCompound("nested");
        require(decoded.get("byte").getId() == 1
                        && decoded.get("short").getId() == 2
                        && decoded.get("int").getId() == 3
                        && decoded.get("long").getId() == 4
                        && decoded.get("float").getId() == 5
                        && decoded.get("double").getId() == 6,
                "nested numeric item tag preserves native NBT type ids");
        require(((NumericTag) decoded.get("byte")).getAsByte() == (byte) -7
                        && ((NumericTag) decoded.get("short")).getAsShort() == (short) -321
                        && ((NumericTag) decoded.get("int")).getAsInt() == -1234567
                        && ((NumericTag) decoded.get("long")).getAsLong() == -9876543210L
                        && Float.floatToRawIntBits(((NumericTag) decoded.get("float")).getAsFloat())
                                == 0x7fc12345
                        && Double.doubleToRawLongBits(((NumericTag) decoded.get("double")).getAsDouble())
                                == 0x7ff8000000001234L,
                "nested numeric item tag preserves exact scalar values");

        BlockEntityPayloadBridge.ListValue entries =
                (BlockEntityPayloadBridge.ListValue) payload.semanticData().values().get("contents");
        BlockEntityPayloadBridge.MapValue entry =
                (BlockEntityPayloadBridge.MapValue) entries.values().get(0);
        BlockEntityPayloadBridge.BytesValue encodedTag =
                (BlockEntityPayloadBridge.BytesValue) entry.values().get("tag");
        byte[] trailing = java.util.Arrays.copyOf(
                encodedTag.value(), encodedTag.value().length + 1);
        trailing[trailing.length - 1] = 0x7f;
        java.util.LinkedHashMap<String, BlockEntityPayloadBridge.Value> modifiedEntry =
                new java.util.LinkedHashMap<>(entry.values());
        modifiedEntry.put("tag", new BlockEntityPayloadBridge.BytesValue(trailing));
        BlockEntityPayloadBridge.Payload trailingPayload = new BlockEntityPayloadBridge.Payload(
                payload.blockEntityId(), payload.adapterId(), payload.safetyClass(),
                new BlockEntityPayloadBridge.MapValue(Map.of(
                        "contents", new BlockEntityPayloadBridge.ListValue(List.of(
                                new BlockEntityPayloadBridge.MapValue(modifiedEntry))))));
        expectDecode(BlockEntityPayloadBridge.DecodeCode.INVALID_TAG,
                () -> BlockEntityPayloadBridge.inventoryContents(trailingPayload));
    }

    private static CompoundTag emptyShulkerTag() {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", "minecraft:shulker_box");
        tag.put("Items", new ListTag());
        return tag;
    }

    private static CompoundTag singleStoneShulkerTag(int slot, int count) {
        CompoundTag tag = emptyShulkerTag();
        CompoundTag stack = new CompoundTag();
        stack.putByte("Slot", (byte) slot);
        stack.putString("id", "minecraft:stone");
        stack.putByte("count", (byte) count);
        tag.getList("Items", 10).add(stack);
        return tag;
    }

    private static void expectDecode(
            BlockEntityPayloadBridge.DecodeCode expected, Runnable action) {
        try {
            action.run();
        } catch (BlockEntityPayloadBridge.DecodeException actual) {
            require(actual.code() == expected,
                    "typed BE decode code: expected " + expected + " got " + actual.code());
            return;
        }
        throw new AssertionError("expected BE decode failure: " + expected);
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
