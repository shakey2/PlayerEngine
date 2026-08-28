package com.player2.playerengine.schematics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;

/**
 * Deterministic production-policy coverage gate. The packaged bytes are parsed only by the typed
 * policy API; this test deliberately does not maintain a second JSON schema or a resolver fallback.
 */
public final class VanillaPlacementPolicyCoverageSelfTest {
    private static final int EXPECTED_REGISTRY_ROWS = 1_060;
    private static final int EXPECTED_EXECUTABLE_ROWS = 704;
    private static final int EXPECTED_DENIED_ROWS = 356;
    private static final int EXPECTED_TYPED_CONTRACTS = 1_107;
    private static final int EXPECTED_TYPED_FIXTURES = 452;
    private static final String EXPECTED_REGISTRY_SOURCE = VanillaPlacementPolicy.REGISTRY_SOURCE;
    private static final String EXPECTED_NORMALIZER_DIGEST =
            "91ed336e376c7edfeb592a53c4a422bd55af9b07c50e1d64dd5d89b1e390ee44";
    private static final String EXPECTED_BLOCK_ENTITY_POLICY_SHA256 =
            "95720456ef93b89137b91cd595f8c46888915b656292794d5f6851be701e7623";
    private static final String EXPECTED_CANONICAL_PLACEMENT_DIGEST =
            "0b332f6afeecd1aaf655133baecdac56670d22846edd54c7608a654c76dab632";
    private static final Set<String> REQUIRED_FAMILY_DENIALS = Set.of(
            "family.doors.v1", "family.beds.v1", "family.tall_plants.v1", "family.chest_pairs.v1",
            "family.signs_wall_standing.v1", "family.torches_side.v1", "family.slabs_stairs.v1",
            "family.layers_counts.v1", "family.waterlogged_fluids.v1", "family.crop_age.v1",
            "family.pots_containers.v1", "family.air_clearance.v1", "family.rails_propagation.v1",
            "family.redstone_propagation.v1", "family.attachments_propagation.v1",
            "family.scheduled_effects.v1", "family.multi_face_attachments.v1",
            "family.stateful_growth.v1", "family.wall_dynamic_cascade.v1",
            "family.falling_block_stability.v1");
    private static final Set<String> EXPECTED_ADAPTERS = Set.of(
            "adapter.amethyst_attachment.v2", "adapter.axis_solid.v2", "adapter.axis_wood.v2",
            "adapter.button_face.v2", "adapter.chest_pair.v2",
            "adapter.colored_solid.v2", "adapter.counted_layers.v2", "adapter.earth_terrain.v2",
            "adapter.door.v2", "adapter.bed.v2", "adapter.double_plant.v2", "adapter.potted_insert.v2",
            "adapter.crop_seed.v2", "adapter.cauldron_water.v2", "adapter.cauldron_lava.v2",
            "adapter.cauldron_powder_snow.v2", "adapter.fluid_source.v2",
            "adapter.empty_block_entity_host.v2",
            "adapter.empty_pot_host.v2", "adapter.enchanting_bookshelf.v2", "adapter.enchanting_table.v2",
            "adapter.end_rod_attachment.v2", "adapter.fence_gate_neighbor.v2", "adapter.fence_neighbor.v2",
            "adapter.lightning_rod_attachment.v2",
            "adapter.masonry_solid.v2", "adapter.ore_exposed.v2", "adapter.ornamental_plant.v2",
            "adapter.pressure_plate.v2",
            "adapter.resource_solid.v2", "adapter.single_plant.v2", "adapter.slab_double.v2",
            "adapter.bell_attachment.v2", "adapter.ladder_attachment.v2", "adapter.lever_attachment.v2",
            "adapter.snow_layers.v2",
            "adapter.stair_neighbor.v2", "adapter.surface_attachment.v2",
            "adapter.tilled_soil.v2",
            "adapter.transparent_panel.v2", "adapter.transparent_pane_neighbor.v2",
            "adapter.trapdoor_face.v2", "adapter.utility_block.v2", "adapter.iron_bars_neighbor.v2",
            "adapter.water_surface_plant.v2", "adapter.waterlogged_coral.v2",
            "adapter.wood_plank.v2");
    private static final Map<String, String> EXPECTED_OPERATIONS = Map.ofEntries(
            Map.entry("adapter.amethyst_attachment.v2", "place.amethyst_attachment.v2"),
            Map.entry("adapter.axis_solid.v2", "place.axis_solid.v2"),
            Map.entry("adapter.axis_wood.v2", "place.axis_wood.v2"),
            Map.entry("adapter.bell_attachment.v2", "place.bell_attachment.v2"),
            Map.entry("adapter.button_face.v2", "place.button_face.v2"),
            Map.entry("adapter.door.v2", "place.door.v2"),
            Map.entry("adapter.bed.v2", "place.bed.v2"),
            Map.entry("adapter.double_plant.v2", "place.double_plant.v2"),
            Map.entry("adapter.potted_insert.v2", "place.potted_insert.v2"),
            Map.entry("adapter.crop_seed.v2", "place.crop_seed.v2"),
            Map.entry("adapter.cauldron_water.v2", "place.cauldron_water.v2"),
            Map.entry("adapter.cauldron_lava.v2", "place.cauldron_lava.v2"),
            Map.entry("adapter.cauldron_powder_snow.v2", "place.cauldron_powder_snow.v2"),
            Map.entry("adapter.fluid_source.v2", "place.fluid_source.v2"),
            Map.entry("adapter.chest_pair.v2", "place.chest_pair.v2"),
            Map.entry("adapter.colored_solid.v2", "place.colored_solid.v2"),
            Map.entry("adapter.counted_layers.v2", "place.counted_layer.v2"),
            Map.entry("adapter.earth_terrain.v2", "place.earth_terrain.v2"),
            Map.entry("adapter.empty_block_entity_host.v2", "place.empty_block_entity_host.v2"),
            Map.entry("adapter.empty_pot_host.v2", "place.empty_pot_host.v2"),
            Map.entry("adapter.enchanting_bookshelf.v2", "place.enchanting_bookshelf.v2"),
            Map.entry("adapter.enchanting_table.v2", "place.enchanting_table.v2"),
            Map.entry("adapter.end_rod_attachment.v2", "place.end_rod_attachment.v2"),
            Map.entry("adapter.fence_gate_neighbor.v2", "place.fence_gate_neighbor.v2"),
            Map.entry("adapter.fence_neighbor.v2", "place.fence_neighbor.v2"),
            Map.entry("adapter.iron_bars_neighbor.v2", "place.iron_bars_neighbor.v2"),
            Map.entry("adapter.ladder_attachment.v2", "place.ladder_attachment.v2"),
            Map.entry("adapter.lever_attachment.v2", "place.lever_attachment.v2"),
            Map.entry("adapter.lightning_rod_attachment.v2", "place.lightning_rod_attachment.v2"),
            Map.entry("adapter.masonry_solid.v2", "place.masonry_solid.v2"),
            Map.entry("adapter.ore_exposed.v2", "place.ore_exposed.v2"),
            Map.entry("adapter.ornamental_plant.v2", "place.ornamental_plant.v2"),
            Map.entry("adapter.pressure_plate.v2", "place.pressure_plate.v2"),
            Map.entry("adapter.resource_solid.v2", "place.resource_solid.v2"),
            Map.entry("adapter.single_plant.v2", "place.single_plant.v2"),
            Map.entry("adapter.slab_double.v2", "place.slab_or_double.v2"),
            Map.entry("adapter.snow_layers.v2", "place.snow_layers.v2"),
            Map.entry("adapter.stair_neighbor.v2", "place.stair_neighbor.v2"),
            Map.entry("adapter.surface_attachment.v2", "place.surface_attachment.v2"),
            Map.entry("adapter.tilled_soil.v2", "place.tilled_soil.v2"),
            Map.entry("adapter.transparent_pane_neighbor.v2", "place.transparent_pane_neighbor.v2"),
            Map.entry("adapter.transparent_panel.v2", "place.transparent_panel.v2"),
            Map.entry("adapter.trapdoor_face.v2", "place.trapdoor_face.v2"),
            Map.entry("adapter.utility_block.v2", "place.utility_block.v2"),
            Map.entry("adapter.water_surface_plant.v2", "place.water_surface_plant.v2"),
            Map.entry("adapter.waterlogged_coral.v2", "place.waterlogged_coral.v2"),
            Map.entry("adapter.wood_plank.v2", "place.wood_plank.v2"));
    private static final Set<String> NEIGHBOR_DERIVED_ADAPTERS = Set.of(
            "adapter.chest_pair.v2", "adapter.fence_gate_neighbor.v2", "adapter.fence_neighbor.v2",
            "adapter.iron_bars_neighbor.v2", "adapter.stair_neighbor.v2",
            "adapter.transparent_pane_neighbor.v2");
    private static final Map<String, String> STATE_DERIVED_SUPPORT_ADAPTERS = Map.of(
            "adapter.amethyst_attachment.v2", "support:amethyst_face_state_derived",
            "adapter.button_face.v2", "support:button_face_state_derived",
            "adapter.bell_attachment.v2", "support:bell_face_or_ceiling_state_derived",
            "adapter.ladder_attachment.v2", "support:ladder_face_state_derived",
            "adapter.lever_attachment.v2", "support:lever_face_state_derived",
            "adapter.end_rod_attachment.v2", "support:end_rod_face_state_derived",
            "adapter.lightning_rod_attachment.v2", "support:lightning_rod_face_state_derived",
            "adapter.surface_attachment.v2", "support:attachment_face_state_derived");
    private static final Set<String> REPRESENTATIVE_DENIALS = Set.of(
            "minecraft:oak_sign", "minecraft:wall_torch", "minecraft:tripwire",
            "minecraft:cake", "minecraft:bubble_column",
            "minecraft:decorated_pot", "minecraft:attached_melon_stem",
            "minecraft:fire", "minecraft:rail", "minecraft:redstone_block", "minecraft:target",
            "minecraft:campfire", "minecraft:tripwire_hook",
            "minecraft:tnt", "minecraft:vine", "minecraft:glow_lichen", "minecraft:cobblestone_wall",
            "minecraft:sand", "minecraft:anvil", "minecraft:white_concrete_powder",
            "minecraft:carved_pumpkin", "minecraft:jack_o_lantern", "minecraft:sniffer_egg",
            "minecraft:sculk_sensor",
            "minecraft:big_dripleaf_stem",
            "minecraft:big_dripleaf", "minecraft:chorus_plant", "minecraft:brown_mushroom_block",
            "minecraft:red_mushroom_block", "minecraft:mushroom_stem");

    private VanillaPlacementPolicyCoverageSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        VanillaPlacementPolicy.Policy policy = loadCoveragePolicyFixture();
        require(policy.schemaVersion() == VanillaPlacementPolicy.SCHEMA_VERSION, "typed schema version");
        require("1.21.1".equals(policy.minecraftVersion()), "typed Minecraft authority");
        require(VanillaPlacementPolicy.POLICY_ID.equals(policy.policyId()), "typed policy authority");
        require(EXPECTED_REGISTRY_ROWS == policy.exactRegisteredCount(), "typed registry count");
        require(EXPECTED_REGISTRY_SOURCE.equals(policy.registrySource()), "typed registry authority");
        require(policy.contracts().size() == EXPECTED_TYPED_CONTRACTS, "all typed contracts parsed");
        require(policy.fixtures().size() == EXPECTED_TYPED_FIXTURES, "all typed fixtures parsed");
        checkEmptyFamilyGroupBindings(policy);
        checkSupplementalContracts(policy);
        checkDeniedHaloShapes(policy);
        checkMalformedHaloRejected();
        checkSchemaArrayShapes();
        checkCanonicalDigestFixture();

        Set<String> liveRegistry = BuiltInRegistries.BLOCK.keySet().stream()
                .filter(location -> "minecraft".equals(location.getNamespace()))
                .map(Object::toString)
                .collect(Collectors.toSet());
        policy.requireExactRegistry(liveRegistry);
        require(policy.rows().size() == EXPECTED_REGISTRY_ROWS, "typed row count");
        require(policy.registryBlockIds().size() == EXPECTED_REGISTRY_ROWS, "typed registry IDs");
        require(policy.executableRows().size() == EXPECTED_EXECUTABLE_ROWS, "typed executable count");
        require(policy.deniedRows().size() == EXPECTED_DENIED_ROWS, "typed denied count");
        require(policy.reviewBinding().schemaVersion() == 1, "review binding schema");
        require(policy.reviewBinding().approved()
                        && "APPROVED".equals(policy.reviewBinding().status()),
                "approved review fixture");
        require(EXPECTED_REGISTRY_SOURCE.equals(policy.reviewBinding().authorityResource()),
                "review authority resource");
        require(EXPECTED_CANONICAL_PLACEMENT_DIGEST.equals(
                                policy.reviewBinding().placementPolicySha256()),
                "review canonical placement authority digest");
        require(EXPECTED_BLOCK_ENTITY_POLICY_SHA256.equals(
                                policy.reviewBinding().blockEntityPolicySha256()),
                "review block-entity policy authority");
        require(EXPECTED_NORMALIZER_DIGEST.equals(policy.reviewBinding().normalizerDigest()),
                "review normalizer authority");

        Map<String, VanillaPlacementPolicy.Fixture> fixtures = policy.fixtures();
        Map<String, Integer> adapters = new HashMap<>();
        Map<String, String> adapterFamilies = new HashMap<>();
        Set<String> stateFamilies = new HashSet<>();
        for (VanillaPlacementPolicy.Row row : policy.rows()) {
            VanillaPlacementPolicy.Contract contract = row.contract();
            require(contract.blockIds().contains(row.blockId()), "contract row binding: " + row.blockId());
            require(contract.safetyClassification() == row.safetyClassification(),
                    "row safety binding: " + row.blockId());
            require(!row.fixtureIds().isEmpty(), "row fixture named: " + row.blockId());
            if (row.executable()) {
                require(!row.blockId().endsWith("rail")
                                && !row.blockId().contains("redstone")
                                && !row.blockId().contains("piston")
                                && !row.blockId().contains("observer")
                                && !row.blockId().contains("repeater")
                                && !row.blockId().contains("comparator")
                                && !row.blockId().matches(".*:(calibrated_sculk_sensor|sculk_sensor|sculk_shrieker|sculk_catalyst|carved_pumpkin|jack_o_lantern|sniffer_egg|tnt|dispenser|dropper|daylight_detector|note_block|target|campfire|soul_campfire)$")
                                 && !row.blockId().matches(".*:(big_dripleaf|chorus_plant|brown_mushroom_block|red_mushroom_block|mushroom_stem)$")
                                && !row.blockId().endsWith("_wall")
                                && !row.blockId().contains("vine")
                                && !row.blockId().contains("lichen")
                                && !row.blockId().contains("sculk_vein")
                                && !row.blockId().contains("concrete_powder")
                                && !row.blockId().endsWith(":sand")
                                && !row.blockId().endsWith(":gravel")
                                && !row.blockId().contains("anvil"),
                        "unbounded propagation must be denied: " + row.blockId());
                require(policy.contracts().containsKey(row.contractId()),
                        "executable row contract exists: " + row.blockId());
                require(EXPECTED_ADAPTERS.contains(contract.actionSequence().get(0).adapterId()),
                        "implemented adapter: " + row.blockId());
                require(!VanillaPlacementPolicy.isForbiddenAdapterId(
                                contract.actionSequence().get(0).adapterId()),
                        "non-generic adapter: " + row.blockId());
                for (VanillaPlacementPolicy.ActionStep action : contract.actionSequence()) {
                    require(EXPECTED_ADAPTERS.contains(action.adapterId())
                                    && EXPECTED_OPERATIONS.get(action.adapterId()) != null
                                    && EXPECTED_OPERATIONS.get(action.adapterId()).equals(action.operation())
                                    && !VanillaPlacementPolicy.isForbiddenAdapterId(action.adapterId()),
                            "every action is implemented and named: " + row.blockId());
                }
                require(contract.recipeId().equals(canonicalRecipeId(row.blockId())),
                        "concrete recipe identity: " + row.blockId());
                require(contract.recipeRevision() >= 1, "recipe revision: " + row.blockId());
                require(contract.actionSequence().size() >= 1, "named action: " + row.blockId());
                require(!contract.producedFootprintCells().isEmpty(), "produced footprint: " + row.blockId());
                require(!contract.affectedFootprintCells().isEmpty(), "affected footprint: " + row.blockId());
                require(!contract.previewReadHalo().isEmpty(), "preview halo: " + row.blockId());
                require(contract.prerequisites().contains("pristine_item_stack"),
                        "pristine stack prerequisite: " + row.blockId());
                require(contract.support().required() && !contract.support().allowedBlockPredicates().isEmpty(),
                        "support prerequisite: " + row.blockId());
                require(!contract.hitFaces().isEmpty() && !contract.allowedYaw().isEmpty()
                                && !contract.allowedPitch().isEmpty(),
                        "click face/yaw/pitch prerequisite: " + row.blockId());
                require(contract.exactCost().count() == contract.logicalItemMultiplicity()
                                && !contract.exactCost().itemId().equals("minecraft:air"),
                        "exact cost/multiplicity: " + row.blockId());
                ResourceLocation costId = ResourceLocation.tryParse(contract.exactCost().itemId());
                require(costId != null && BuiltInRegistries.ITEM.containsKey(costId)
                                && BuiltInRegistries.ITEM.get(costId) != Items.AIR,
                        "exact cost resolves to a registered item: " + row.blockId());
                require(!contract.remainingUsesRule().isBlank(), "remaining-uses rule: " + row.blockId());
                require(contract.stateFamilyPredicate().startsWith("state."),
                        "explicit state family predicate: " + row.blockId());
                String adapter = contract.actionSequence().get(0).adapterId();
                require(EXPECTED_OPERATIONS.get(adapter) != null
                                && EXPECTED_OPERATIONS.get(adapter).equals(
                                contract.actionSequence().get(0).operation()),
                        "implemented operation: " + row.blockId());
                checkAffectedFootprint(contract, adapter, row.blockId());
                String expectedSupportPredicate = STATE_DERIVED_SUPPORT_ADAPTERS.get(adapter);
                if (expectedSupportPredicate != null) {
                    require(contract.support().allowedBlockPredicates().contains(expectedSupportPredicate),
                            "state-derived support predicate: " + row.blockId());
                }
                stateFamilies.add(contract.stateFamilyPredicate());
                String previousFamily = adapterFamilies.putIfAbsent(adapter, contract.stateFamilyPredicate());
                require(previousFamily == null || previousFamily.equals(contract.stateFamilyPredicate()),
                        "adapter state-family binding: " + adapter);
                adapters.merge(adapter, 1, Integer::sum);
                checkFixtures(row, fixtures);
            } else {
                require(policy.contracts().containsKey(row.contractId()),
                        "denied row explicit contract: " + row.blockId());
                for (String fixtureId : row.fixtureIds()) {
                    require(fixtures.containsKey(fixtureId),
                            "denied row named fixture: " + row.blockId());
                }
                require(row.contractId().startsWith(VanillaPlacementPolicy.DENIED_CONTRACT_PREFIX),
                        "denied row contract prefix: " + row.blockId());
                require(contract.actionSequence().isEmpty() && contract.recipeId().isEmpty(),
                        "denied row has no executable action: " + row.blockId());
                require(contract.safetyReason().startsWith("denied."),
                        "denied row safety reason: " + row.blockId());
                require(contract.safetyReason().split("\\.").length >= 3,
                        "denied row precise safety reason: " + row.blockId());
                require(contract.remainingUsesRule().startsWith("remaining_uses.denied."),
                        "denied row progress rule: " + row.blockId());
                if (row.blockId().endsWith("rail")) {
                    require(contract.safetyReason().startsWith("denied.rails_propagation."),
                            "rail propagation denial: " + row.blockId());
                } else if (row.blockId().contains("redstone") || row.blockId().contains("piston")
                        || row.blockId().contains("observer") || row.blockId().contains("repeater")
                        || row.blockId().contains("comparator")) {
                    require(contract.safetyReason().startsWith("denied.redstone_propagation."),
                            "redstone propagation denial: " + row.blockId());
                } else if (row.blockId().contains("tripwire")) {
                    require(contract.safetyReason().startsWith("denied.attachments_propagation."),
                            "attachment propagation denial: " + row.blockId());
                } else if (row.blockId().matches(".*:(calibrated_sculk_sensor|sculk_sensor|sculk_shrieker|sculk_catalyst|carved_pumpkin|jack_o_lantern|sniffer_egg|tnt|dispenser|dropper|daylight_detector|note_block|target|campfire|soul_campfire)$")) {
                    require(contract.safetyReason().startsWith("denied.scheduled_effects."),
                            "scheduled-effect denial: " + row.blockId());
                } else if (row.blockId().matches(".*:(attached_melon_stem|attached_pumpkin_stem|big_dripleaf_stem)$")
                        || row.blockId().endsWith("_sapling")) {
                    require(contract.safetyReason().startsWith("denied.crop_age."),
                            "growth-age denial: " + row.blockId());
                } else if (row.blockId().endsWith(":pitcher_plant")) {
                    require(contract.safetyReason().startsWith("denied.tall_plants."),
                            "pitcher-plant denial: " + row.blockId());
                } else if (row.blockId().matches(".*:(big_dripleaf|chorus_plant|brown_mushroom_block|red_mushroom_block|mushroom_stem)$")) {
                    require(contract.safetyReason().startsWith("denied.stateful_growth."),
                            "stateful-growth denial: " + row.blockId());
                } else if (row.blockId().contains("vine") || row.blockId().contains("lichen")
                        || row.blockId().contains("sculk_vein")) {
                    require(contract.safetyReason().startsWith("denied.multi_face_attachments."),
                            "multi-face attachment denial: " + row.blockId());
                } else if (row.blockId().endsWith("_wall")) {
                    require(contract.safetyReason().startsWith("denied.wall_dynamic_cascade."),
                            "wall downward-cascade denial: " + row.blockId());
                } else if (row.blockId().contains("concrete_powder")
                        || row.blockId().endsWith(":sand") || row.blockId().endsWith(":gravel")
                        || row.blockId().contains("anvil")) {
                    require(contract.safetyReason().startsWith("denied.falling_block_stability."),
                            "falling-block denial: " + row.blockId());
                }
            }
        }

        require(adapters.keySet().equals(EXPECTED_ADAPTERS), "every adapter is exercised");
        require(EXPECTED_OPERATIONS.keySet().equals(EXPECTED_ADAPTERS),
                "every adapter has a named operation");
        require(adapterFamilies.keySet().equals(EXPECTED_ADAPTERS), "every adapter state family is bound");
        require(stateFamilies.size() == EXPECTED_ADAPTERS.size(), "every state family is exercised");
        require(stateFamilies.equals(new HashSet<>(adapterFamilies.values())),
                "state family set matches implemented adapters");
        require(policy.contracts().keySet().stream()
                        .filter(contractId -> contractId.startsWith("family."))
                        .collect(Collectors.toSet()).equals(REQUIRED_FAMILY_DENIALS),
                "required family denial contract set");
        for (String familyId : REQUIRED_FAMILY_DENIALS) {
            VanillaPlacementPolicy.Contract family = policy.contracts().get(familyId);
            require(family != null && family.safetyClassification()
                            == VanillaPlacementPolicy.SafetyClassification.UNSAFE_DENIED,
                    "family denial classification: " + familyId);
            require(family.blockIds().isEmpty() && family.actionSequence().isEmpty(),
                    "family denial is non-executable: " + familyId);
            require(family.fixtureIds().size() == 1 && fixtures.containsKey(family.fixtureIds().get(0)),
                    "family denial fixture: " + familyId);
            require(family.safetyReason().startsWith("denied.")
                            && family.safetyReason().split("\\.").length >= 3,
                    "family denial precise reason: " + familyId);
        }

        checkEnchantingFixture(policy);
        checkMultiplicityFixtures(policy);
        checkStableFamilyFixtures(policy);
        for (String representative : REPRESENTATIVE_DENIALS) {
            VanillaPlacementPolicy.Row row = policy.row(representative).orElseThrow(
                    () -> new AssertionError("missing representative deny row: " + representative));
            require(!row.executable(), "representative transition is denied: " + representative);
            if (representative.endsWith("rail")) {
                require(row.contract().safetyReason().startsWith("denied.rails_propagation."),
                        "rail propagation denial reason: " + representative);
                require(row.contract().stateFamilyPredicate().startsWith("denied:rails_propagation/"),
                        "rail propagation denial family: " + representative);
            } else if (representative.contains("redstone") || representative.contains("piston")) {
                require(row.contract().safetyReason().startsWith("denied.redstone_propagation."),
                        "redstone propagation denial reason: " + representative);
                require(row.contract().stateFamilyPredicate().startsWith("denied:redstone_propagation/"),
                        "redstone propagation denial family: " + representative);
            } else if (representative.contains("wheat") || representative.contains("crop")) {
                require(row.contract().safetyReason().startsWith("denied.crop_age."),
                        "crop-age denial reason: " + representative);
            } else if (representative.contains("pot")) {
                require(row.contract().safetyReason().startsWith("denied.pots_containers."),
                        "pot-container denial reason: " + representative);
            } else if (representative.contains("tripwire")) {
                require(row.contract().safetyReason().startsWith("denied.attachments_propagation."),
                        "attachment propagation denial reason: " + representative);
            } else if (representative.matches(".*:(calibrated_sculk_sensor|sculk_sensor|sculk_shrieker|sculk_catalyst|carved_pumpkin|jack_o_lantern|sniffer_egg|tnt|dispenser|dropper|daylight_detector|note_block|target|campfire|soul_campfire)$")) {
                require(row.contract().safetyReason().startsWith("denied.scheduled_effects."),
                        "scheduled-effect denial reason: " + representative);
            } else if (representative.matches(".*:(attached_melon_stem|attached_pumpkin_stem|big_dripleaf_stem)$")
                    || representative.endsWith("_sapling")) {
                require(row.contract().safetyReason().startsWith("denied.crop_age."),
                        "growth-age denial reason: " + representative);
            } else if (representative.endsWith(":pitcher_plant")) {
                require(row.contract().safetyReason().startsWith("denied.tall_plants."),
                        "pitcher-plant denial reason: " + representative);
            } else if (representative.matches(".*:(big_dripleaf|chorus_plant|brown_mushroom_block|red_mushroom_block|mushroom_stem)$")) {
                require(row.contract().safetyReason().startsWith("denied.stateful_growth."),
                        "stateful-growth denial reason: " + representative);
            } else if (representative.contains("vine") || representative.contains("lichen")
                    || representative.contains("sculk_vein")) {
                require(row.contract().safetyReason().startsWith("denied.multi_face_attachments."),
                        "multi-face denial reason: " + representative);
                require(row.contract().stateFamilyPredicate().startsWith("denied:multi_face_attachments/"),
                        "multi-face denial family: " + representative);
            } else if (representative.endsWith("_wall")) {
                require(row.contract().safetyReason().startsWith("denied.wall_dynamic_cascade."),
                        "wall downward-cascade denial reason: " + representative);
                require(row.contract().stateFamilyPredicate().startsWith("denied:wall_dynamic_cascade/"),
                        "wall downward-cascade denial family: " + representative);
            } else if (representative.contains("concrete_powder") || representative.endsWith(":sand")
                    || representative.endsWith(":gravel") || representative.contains("anvil")) {
                require(row.contract().safetyReason().startsWith("denied.falling_block_stability."),
                        "falling-block denial reason: " + representative);
                require(row.contract().stateFamilyPredicate().startsWith("denied:falling_block_stability/"),
                        "falling-block denial family: " + representative);
            }
        }
    }

    private static void checkAffectedFootprint(
            VanillaPlacementPolicy.Contract contract, String adapter, String blockId) {
        Set<VanillaPlacementPolicy.Offset> offsets = contract.affectedFootprintCells().stream()
                .map(VanillaPlacementPolicy.FootprintCell::offset)
                .collect(Collectors.toSet());
        if (NEIGHBOR_DERIVED_ADAPTERS.contains(adapter)) {
            Set<VanillaPlacementPolicy.Offset> expectedOffsets = Set.of(
                            new VanillaPlacementPolicy.Offset(0, 0, 0),
                            new VanillaPlacementPolicy.Offset(0, 0, -1),
                            new VanillaPlacementPolicy.Offset(1, 0, 0),
                            new VanillaPlacementPolicy.Offset(0, 0, 1),
                            new VanillaPlacementPolicy.Offset(-1, 0, 0));
            require(offsets.equals(expectedOffsets),
                    "neighbor-derived affected footprint: " + blockId);
            require(contract.affectedFootprintCells().size() == expectedOffsets.size(),
                    "neighbor-derived affected footprint bound: " + blockId);
        } else if (Set.of("adapter.door.v2", "adapter.bed.v2", "adapter.double_plant.v2")
                .contains(adapter)) {
            Set<VanillaPlacementPolicy.Offset> expectedMultipartOffsets = adapter.equals("adapter.bed.v2")
                    ? Set.of(new VanillaPlacementPolicy.Offset(0, 0, 0),
                            new VanillaPlacementPolicy.Offset(1, 0, 0))
                    : Set.of(new VanillaPlacementPolicy.Offset(0, 0, 0),
                            new VanillaPlacementPolicy.Offset(0, 1, 0));
            require(offsets.equals(expectedMultipartOffsets),
                    "multipart affected footprint: " + blockId);
            require(contract.affectedFootprintCells().size() == 2,
                    "multipart affected footprint bound: " + blockId);
        } else if ("adapter.fluid_source.v2".equals(adapter)) {
            Set<VanillaPlacementPolicy.Offset> expectedFluidOffsets = Set.of(
                    new VanillaPlacementPolicy.Offset(0, 0, 0),
                    new VanillaPlacementPolicy.Offset(0, 1, 0),
                    new VanillaPlacementPolicy.Offset(0, -1, 0),
                    new VanillaPlacementPolicy.Offset(0, 0, -1),
                    new VanillaPlacementPolicy.Offset(1, 0, 0),
                    new VanillaPlacementPolicy.Offset(0, 0, 1),
                    new VanillaPlacementPolicy.Offset(-1, 0, 0));
            require(offsets.equals(expectedFluidOffsets)
                            && contract.affectedFootprintCells().size() == 7,
                    "contained-fluid affected footprint: " + blockId);
        } else if ("adapter.crop_seed.v2".equals(adapter)
                && "minecraft:bamboo".equals(blockId)) {
            Set<VanillaPlacementPolicy.Offset> expectedBambooOffsets = Set.of(
                    new VanillaPlacementPolicy.Offset(0, 0, 0),
                    new VanillaPlacementPolicy.Offset(0, -1, 0));
            require(offsets.equals(expectedBambooOffsets)
                            && contract.affectedFootprintCells().size() == 2,
                    "bamboo operator update-shape footprint: " + blockId);
        } else {
            require(contract.affectedFootprintCells().size() == 1
                            && offsets.contains(new VanillaPlacementPolicy.Offset(0, 0, 0)),
                    "single-host affected footprint: " + blockId);
        }
        require(contract.previewReadHalo().size() == 25,
                "radius-2 preview halo: " + blockId);
    }

    private static void checkFixtures(
            VanillaPlacementPolicy.Row row, Map<String, VanillaPlacementPolicy.Fixture> fixtures) {
        VanillaPlacementPolicy.Contract contract = row.contract();
        for (String fixtureId : row.fixtureIds()) {
            VanillaPlacementPolicy.Fixture fixture = fixtures.get(fixtureId);
            require(fixture != null && fixture.executable(), "named executable fixture: " + row.blockId());
            require(fixture.blockIds().contains(row.blockId()), "fixture block binding: " + row.blockId());
            require(fixture.actionOrders().equals(contract.actionSequence().stream()
                            .map(VanillaPlacementPolicy.ActionStep::order).toList()),
                    "fixture action drift: " + row.blockId());
            require(fixture.footprintCellIndexes().equals(contract.producedFootprintCells().stream()
                            .map(VanillaPlacementPolicy.FootprintCell::index).toList()),
                    "fixture footprint drift: " + row.blockId());
            require(fixture.affectedFootprintCellIndexes().equals(contract.affectedFootprintCells().stream()
                            .map(VanillaPlacementPolicy.FootprintCell::index).toList()),
                    "fixture affected footprint drift: " + row.blockId());
            require(fixture.logicalItemMultiplicity() == contract.logicalItemMultiplicity(),
                    "fixture multiplicity drift: " + row.blockId());
            require(fixture.finalVerifier().equals(contract.finalVerifier()),
                    "fixture verifier drift: " + row.blockId());
            require(fixture.progressCases().stream().anyMatch(progress -> progress.caseId().equals("full")),
                    "fixture full-progress case: " + row.blockId());
            VanillaPlacementPolicy.ProgressCase full = fixture.progressCases().stream()
                    .filter(progress -> progress.caseId().equals("full")).findFirst().orElseThrow();
            String adapter = contract.actionSequence().isEmpty()
                    ? "" : contract.actionSequence().get(0).adapterId();
            if (adapter.equals("adapter.crop_seed.v2")) {
                String expectedCropPredecessor = row.blockId().equals("minecraft:mangrove_propagule")
                        ? "state.crop_seed.mangrove_propagule_ground_age4_predecessor"
                        : "state.crop_seed.air_or_baseline_predecessor";
                require(full.observedStatePredicate().equals(expectedCropPredecessor),
                        "fixture crop predecessor: " + row.blockId());
            } else if (adapter.equals("adapter.cauldron_water.v2")) {
                require(full.observedStatePredicate().equals("state.cauldron.empty_or_lower_water_layer"),
                        "fixture water-cauldron predecessor: " + row.blockId());
            } else if (adapter.equals("adapter.cauldron_lava.v2")
                    || adapter.equals("adapter.cauldron_powder_snow.v2")) {
                require(full.observedStatePredicate().equals("state.cauldron.empty_only"),
                        "fixture filled-cauldron predecessor: " + row.blockId());
            } else if (adapter.equals("adapter.fluid_source.v2")) {
                require(full.observedStatePredicate().equals(
                                "state.fluid_source.air_or_replaceable_contained"),
                        "fixture contained-fluid predecessor: " + row.blockId());
            }
            if (contract.remainingUsesRule().equals("remaining_uses.exact_one.v2")) {
                require(full.remainingUses() == contract.logicalItemMultiplicity(),
                        "fixture exact-one remaining uses: " + row.blockId());
            }
            if (contract.remainingUsesRule().contains("counted_layers")
                    || contract.remainingUsesRule().contains("snow_layers")
                    || contract.remainingUsesRule().contains("slab_double")) {
                VanillaPlacementPolicy.ProgressCase partial = fixture.progressCases().stream()
                        .filter(progress -> progress.caseId().equals("partial")).findFirst().orElseThrow();
                require(full.remainingUses() > partial.remainingUses() && partial.remainingUses() > 0,
                        "fixture partial remaining uses: " + row.blockId());
                int expectedFull = contract.remainingUsesRule().contains("snow_layers") ? 8
                        : contract.remainingUsesRule().contains("slab_double") ? 2 : 4;
                require(full.remainingUses() == expectedFull,
                        "fixture full remaining uses: " + row.blockId());
            }
            require(fixture.progressCases().stream().anyMatch(
                            progress -> progress.terminal() && progress.remainingUses() == 0),
                    "fixture terminal-progress case: " + row.blockId());
        }
    }

    private static void checkEnchantingFixture(VanillaPlacementPolicy.Policy policy) {
        VanillaPlacementPolicy.Row table = policy.row("minecraft:enchanting_table").orElseThrow();
        VanillaPlacementPolicy.Row bookshelf = policy.row("minecraft:bookshelf").orElseThrow();
        require(table.executable() && bookshelf.executable(), "enchanting survival rows");
        require(table.recipeId().equals(canonicalRecipeId("minecraft:enchanting_table")),
                "enchanting table concrete recipe");
        require(bookshelf.recipeId().equals(canonicalRecipeId("minecraft:bookshelf")),
                "bookshelf concrete recipe");
        require(table.fixtureIds().contains("fixture.safe.enchanting_table.v2"),
                "enchanting table fixture");
        require(bookshelf.fixtureIds().contains("fixture.safe.enchanting_bookshelf.v2"),
                "bookshelf fixture");
    }

    private static void checkDeniedHaloShapes(VanillaPlacementPolicy.Policy policy) {
        VanillaPlacementPolicy.Offset zero = new VanillaPlacementPolicy.Offset(0, 0, 0);
        for (VanillaPlacementPolicy.Row row : policy.deniedRows()) {
            require(row.contract().previewReadHalo().size() == 1
                            && row.contract().previewReadHalo().get(0).equals(zero),
                    "denied contract nested halo: " + row.blockId());
        }
        VanillaPlacementPolicy.Row representative = policy.row("minecraft:decorated_pot").orElseThrow();
        require(!representative.executable()
                        && representative.contract().previewReadHalo().equals(java.util.List.of(zero)),
                "representative denied halo shape");
    }

    /** Family-only denial contracts intentionally have no row bindings; parsing must retain them. */
    private static void checkEmptyFamilyGroupBindings(VanillaPlacementPolicy.Policy policy) {
        for (String contractId : REQUIRED_FAMILY_DENIALS) {
            VanillaPlacementPolicy.Contract contract = policy.contracts().get(contractId);
            require(contract != null && contract.blockIds().isEmpty()
                            && contract.safetyClassification()
                            == VanillaPlacementPolicy.SafetyClassification.UNSAFE_DENIED,
                    "empty family group binding: " + contractId);
        }
    }

    private static void checkSupplementalContracts(VanillaPlacementPolicy.Policy policy) {
        long operatorContracts = policy.contracts().values().stream()
                .filter(contract -> contract.safetyClassification()
                        == VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD)
                .count();
        require(operatorContracts == 24, "packaged operator crop contract count");
        VanillaPlacementPolicy.Contract wheatOperator = policy
                .operatorContract("minecraft:wheat").orElseThrow();
        require(wheatOperator.stateFamilyPredicate().equals("state.crop_seed.operator_free_age_override")
                        && wheatOperator.exactCost().itemId().equals("minecraft:air")
                        && wheatOperator.exactCost().count() == 0
                        && wheatOperator.logicalItemMultiplicity() == 0
                        && wheatOperator.prerequisites().contains("operator_free_build_authorized")
                        && wheatOperator.fixtureIds().size() == 1,
                "packaged operator crop state-family contract");
        VanillaPlacementPolicy.Fixture operatorFixture = policy.fixtures()
                .get(wheatOperator.fixtureIds().get(0));
        require(operatorFixture != null && operatorFixture.executable()
                        && operatorFixture.logicalItemMultiplicity() == 0
                        && operatorFixture.progressCases().stream().anyMatch(
                                progress -> progress.caseId().equals("full")
                                        && progress.remainingUses() == 0),
                "packaged operator crop authorization fixture");
        for (int level = 1; level <= 3; level++) {
            VanillaPlacementPolicy.Contract contract = policy.contract(
                    "recipe.water_cauldron.level" + level + ".v2").orElseThrow();
            String expectedCost = level < 3 ? "minecraft:potion" : "minecraft:water_bucket";
            String returned = level < 3 ? "returned_container_glass_bottle" : "returned_container_bucket";
            require(contract.blockIds().equals(java.util.List.of("minecraft:water_cauldron"))
                            && contract.exactCost().itemId().equals(expectedCost)
                            && contract.exactCost().count() == 1
                            && contract.actionSequence().size() == 1
                            && contract.prerequisites().contains(returned)
                            && contract.fixtureIds().size() == 1,
                    "water cauldron level contract " + level);
            VanillaPlacementPolicy.Fixture fixture = policy.fixtures()
                    .get(contract.fixtureIds().get(0));
            require(fixture != null && fixture.executable()
                            && fixture.actionOrders().equals(java.util.List.of(1))
                            && fixture.progressCases().stream().anyMatch(
                                    progress -> progress.caseId().equals("full")
                                            && progress.remainingUses() == 1),
                    "water cauldron level fixture " + level);
        }
    }

    /** The shipped pending resource is still parsed and registry-validated; execution gates later. */
    private static VanillaPlacementPolicy.Policy loadCoveragePolicyFixture() throws Exception {
        try (InputStream input = VanillaPlacementPolicy.class.getResourceAsStream(
                VanillaPlacementPolicy.RESOURCE_PATH)) {
            require(input != null, "packaged policy bytes for coverage fixture");
            JsonObject root = JsonParser.parseString(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject review = root.getAsJsonObject("reviewBinding");
            require(review != null, "packaged review binding");
            if ("APPROVED".equals(review.get("status").getAsString())) {
                return VanillaPlacementPolicy.loadPackaged();
            }
            VanillaPlacementPolicy.Policy pending = VanillaPlacementPolicy.loadPackaged();
            require(pending.rows().size() == EXPECTED_REGISTRY_ROWS,
                    "pending packaged policy retains typed rows");
            require(!pending.reviewBinding().approved(), "coverage fixture remains review-pending");
            return pending;
        }
    }

    /** The production parser must reject the old flat singleton halo shape. */
    private static void checkMalformedHaloRejected() throws Exception {
        try (InputStream input = VanillaPlacementPolicy.class.getResourceAsStream(
                VanillaPlacementPolicy.RESOURCE_PATH)) {
            require(input != null, "packaged policy bytes for malformed fixture");
            JsonObject root = JsonParser.parseString(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray contracts = root.getAsJsonArray("contracts");
            JsonObject representative = null;
            for (JsonElement element : contracts) {
                JsonObject contract = element.getAsJsonObject();
                if ("deny.row.decorated_pot".equals(contract.get("contractId").getAsString())) {
                    representative = contract;
                    break;
                }
            }
            require(representative != null, "malformed halo representative contract");
            JsonArray flatHalo = new JsonArray();
            flatHalo.add(0);
            flatHalo.add(0);
            flatHalo.add(0);
            representative.add("previewReadHalo", flatHalo);
            boolean rejected = false;
            try {
                VanillaPlacementPolicy.parse(root);
            } catch (VanillaPlacementPolicy.PolicyException expected) {
                rejected = true;
            }
            require(rejected, "flat singleton halo must be rejected");
        }
    }

    /** A changed canonical payload or stale embedded token must fail the loaded-authority parser. */
    private static void checkCanonicalDigestFixture() throws Exception {
        try (InputStream input = VanillaPlacementPolicy.class.getResourceAsStream(
                VanillaPlacementPolicy.RESOURCE_PATH)) {
            require(input != null, "packaged policy bytes for digest fixture");
            String source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject staleRoot = JsonParser.parseString(source).getAsJsonObject();
            staleRoot.getAsJsonObject("reviewBinding").addProperty(
                    "placementPolicySha256", "0".repeat(64));
            boolean rejected = false;
            try (ByteArrayInputStream stale = new ByteArrayInputStream(
                    staleRoot.toString().getBytes(StandardCharsets.UTF_8))) {
                VanillaPlacementPolicy.parse(stale);
            } catch (VanillaPlacementPolicy.PolicyException expected) {
                rejected = true;
            }
            require(rejected, "stale canonical policy digest must be rejected");

            JsonObject tampered = JsonParser.parseString(source).getAsJsonObject();
            tampered.addProperty("policyId", "vanilla-placement-policy-tampered");
            rejected = false;
            try (ByteArrayInputStream changed = new ByteArrayInputStream(
                    tampered.toString().getBytes(StandardCharsets.UTF_8))) {
                VanillaPlacementPolicy.parse(changed);
            } catch (VanillaPlacementPolicy.PolicyException expected) {
                rejected = true;
            }
            require(rejected, "tampered canonical policy payload must be rejected");
        }
    }

    /** Packaged bytes must retain arrays even when a field currently has one value. */
    private static void checkSchemaArrayShapes() throws Exception {
        try (InputStream input = VanillaPlacementPolicy.class.getResourceAsStream(
                VanillaPlacementPolicy.RESOURCE_PATH)) {
            require(input != null, "packaged policy bytes for array-shape fixture");
            JsonObject root = JsonParser.parseString(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            for (String key : java.util.List.of("registryBlockIds", "rows", "contracts", "fixtures")) {
                require(root.get(key) != null && root.get(key).isJsonArray(), "root array shape: " + key);
            }
            for (JsonElement element : root.getAsJsonArray("rows")) {
                JsonObject row = element.getAsJsonObject();
                requireArray(row, "fixtureIds", "row." + row.get("blockId").getAsString());
            }
            for (JsonElement element : root.getAsJsonArray("contracts")) {
                JsonObject contract = element.getAsJsonObject();
                String id = contract.get("contractId").getAsString();
                for (String key : java.util.List.of("blockIds", "actionSequence", "producedFootprintCells",
                        "affectedFootprintCells", "prerequisites", "hitFaces", "allowedYaw",
                        "allowedPitch", "fixtureIds", "previewReadHalo")) {
                    requireArray(contract, key, "contract." + id);
                }
                for (JsonElement actionElement : contract.getAsJsonArray("actionSequence")) {
                    JsonObject action = actionElement.getAsJsonObject();
                    requireArray(action, "footprintCellIndexes", "action." + id);
                }
                for (String key : java.util.List.of("producedFootprintCells", "affectedFootprintCells")) {
                    for (JsonElement cellElement : contract.getAsJsonArray(key)) {
                        requireArray(cellElement.getAsJsonObject(), "offset", "contract." + id + "." + key);
                    }
                }
                requireArray(contract.getAsJsonObject("support"), "allowedBlockPredicates",
                        "contract." + id + ".support");
            }
            for (JsonElement element : root.getAsJsonArray("fixtures")) {
                JsonObject fixture = element.getAsJsonObject();
                String id = fixture.get("fixtureId").getAsString();
                for (String key : java.util.List.of("blockIds", "actionOrders", "footprintCellIndexes",
                        "affectedFootprintCellIndexes", "progressCases")) {
                    requireArray(fixture, key, "fixture." + id);
                }
            }

            JsonObject malformed = JsonParser.parseString(root.toString()).getAsJsonObject();
            JsonObject chestFixture = null;
            for (JsonElement element : malformed.getAsJsonArray("fixtures")) {
                JsonObject fixture = element.getAsJsonObject();
                if ("fixture.safe.chest_pair.v2".equals(fixture.get("fixtureId").getAsString())) {
                    chestFixture = fixture;
                    break;
                }
            }
            require(chestFixture != null, "array-shape chest fixture");
            chestFixture.addProperty("actionOrders", 1);
            boolean rejected = false;
            try {
                VanillaPlacementPolicy.parse(malformed);
            } catch (VanillaPlacementPolicy.PolicyException expected) {
                rejected = true;
            }
            require(rejected, "singleton actionOrders must be rejected");
        }
    }

    private static void requireArray(JsonObject object, String key, String locus) {
        JsonElement value = object.get(key);
        require(value != null && value.isJsonArray(), "array shape: " + locus + "." + key);
    }

    private static void checkMultiplicityFixtures(VanillaPlacementPolicy.Policy policy) {
        checkProgressFixture(policy, "minecraft:snow", "remaining_uses.snow_layers.v2", 8, 4);
        checkProgressFixture(policy, "minecraft:oak_slab", "remaining_uses.slab_double.v2", 2, 1);
        checkProgressFixture(policy, "minecraft:candle", "remaining_uses.counted_layers.v2", 4, 2);
        checkProgressFixture(policy, "minecraft:sea_pickle", "remaining_uses.counted_layers.v2", 4, 2);
        checkProgressFixture(policy, "minecraft:pink_petals", "remaining_uses.counted_layers.v2", 4, 2);
        checkProgressFixture(policy, "minecraft:chest", "remaining_uses.chest_pair.v2", 2, 1);
        VanillaPlacementPolicy.Row chest = policy.row("minecraft:chest").orElseThrow();
        require(chest.contract().actionSequence().size() == 2,
                "double-chest two ordinary item actions");
        require(chest.contract().actionSequence().stream()
                        .map(VanillaPlacementPolicy.ActionStep::order).toList()
                        .equals(java.util.List.of(1, 2)),
                "double-chest action order");
        require(chest.contract().actionSequence().stream()
                        .allMatch(action -> action.adapterId().equals("adapter.chest_pair.v2")
                                && action.operation().equals("place.chest_pair.v2")),
                "double-chest explicit adapter actions");
        require(chest.contract().producedFootprintCells().size() == 2
                        && chest.contract().producedFootprintCells().stream()
                        .map(VanillaPlacementPolicy.FootprintCell::index).toList()
                        .equals(java.util.List.of(0, 1)),
                "double-chest two produced cells");
        VanillaPlacementPolicy.FootprintCell neighbor = chest.contract().producedFootprintCells().get(1);
        require(neighbor.statePredicate().equals("state.chest_pair.neighbor_expected_left_or_right"),
                "double-chest state-derived neighbor cell");
        VanillaPlacementPolicy.Fixture fixture = policy.fixtures().get(chest.fixtureIds().get(0));
        VanillaPlacementPolicy.ProgressCase partial = fixture.progressCases().stream()
                .filter(progress -> progress.caseId().equals("partial")).findFirst().orElseThrow();
        require(partial.observedStatePredicate().equals("state.chest_pair.single_host")
                        && partial.remainingUses() == 1,
                "double-chest one-item partial progress");
    }

    private static void checkStableFamilyFixtures(VanillaPlacementPolicy.Policy policy) {
        VanillaPlacementPolicy.Row pot = policy.row("minecraft:flower_pot").orElseThrow();
        require(pot.executable()
                        && pot.contract().actionSequence().get(0).adapterId()
                        .equals("adapter.empty_pot_host.v2"),
                "empty pot host executable fixture");
        VanillaPlacementPolicy.Row coral = policy.row("minecraft:brain_coral").orElseThrow();
        require(coral.executable()
                        && coral.contract().actionSequence().get(0).adapterId()
                        .equals("adapter.waterlogged_coral.v2"),
                "waterlogged coral executable fixture");
        VanillaPlacementPolicy.Row stair = policy.row("minecraft:oak_stairs").orElseThrow();
        require(stair.executable()
                        && stair.contract().actionSequence().get(0).adapterId()
                        .equals("adapter.stair_neighbor.v2")
                        && stair.contract().affectedFootprintCells().size() == 5,
                "neighbor-derived stair executable fixture");
    }

    private static void checkProgressFixture(
            VanillaPlacementPolicy.Policy policy, String blockId, String rule,
            int fullRemaining, int partialRemaining) {
        VanillaPlacementPolicy.Row row = policy.row(blockId).orElseThrow();
        require(row.executable() && row.contract().remainingUsesRule().equals(rule),
                "multiplicity fixture rule: " + blockId);
        VanillaPlacementPolicy.Fixture fixture = policy.fixtures().get(row.fixtureIds().get(0));
        VanillaPlacementPolicy.ProgressCase full = fixture.progressCases().stream()
                .filter(progress -> progress.caseId().equals("full")).findFirst().orElseThrow();
        VanillaPlacementPolicy.ProgressCase partial = fixture.progressCases().stream()
                .filter(progress -> progress.caseId().equals("partial")).findFirst().orElseThrow();
        require(row.contract().logicalItemMultiplicity() == fullRemaining
                        && row.contract().exactCost().count() == fullRemaining
                        && full.remainingUses() == fullRemaining
                        && partial.remainingUses() == partialRemaining,
                "multiplicity fixture counts: " + blockId);
    }

    private static String canonicalRecipeId(String blockId) {
        return "playerengine:schematic/" + blockId.replace(':', '/');
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
