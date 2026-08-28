package com.player2.playerengine.schematics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import net.minecraft.core.registries.BuiltInRegistries;

/**
 * Strict, immutable view of the reviewed 1.20.1 forward placement policy.
 *
 * <p>The resource is an exact registry ledger.  Rows which do not have an independently reviewed
 * executable contract are still present, but are materialized as explicit zero-action
 * {@link SafetyClassification#UNSAFE_DENIED} rows.  A missing contract can therefore never turn
 * into an ordinary block-item fallback.</p>
 */
public final class VanillaPlacementPolicy {
    public static final String RESOURCE_PATH =
            "/data/playerengine/schematic_catalog/v1/vanilla-placement-policy.json";
    public static final int SCHEMA_VERSION = 2;
    public static final String POLICY_ID = "vanilla-placement-policy-v2";
    public static final String REGISTRY_SOURCE =
            "schematic-catalog/coverage/vanilla-placement-1.20.1.json";
    public static final int MAX_POLICY_BYTES = 2 * 1024 * 1024;
    public static final int MAX_REGISTRY_ROWS = 2_000;
    public static final int MAX_ACTIONS = 8;
    public static final int MAX_FOOTPRINT_CELLS = 16;
    public static final int MAX_HALO_OFFSETS = 32;
    public static final int MAX_FIXTURES = 2_000;
    public static final String DENIED_CONTRACT_PREFIX = "deny.row.";
    public static final String DENIED_FIXTURE_PREFIX = "fixture.row.";

    private static final Pattern TOKEN = Pattern.compile("[a-z0-9_.:/-]{1,192}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> ROOT_KEYS = Set.of(
            "schemaVersion", "minecraftVersion", "policyId", "registrySource",
            "exactRegisteredCount", "registryBlockIds", "rows", "contracts", "fixtures",
            "compoundRecipes",
            "deniedRowContractPrefix", "deniedRowFixturePrefix", "reviewBinding");
    private static final Set<String> ROW_KEYS = Set.of(
            "blockId", "contractId", "safetyClassification", "fixtureIds");
    private static final Set<String> CONTRACT_KEYS = Set.of(
            "contractId", "blockIds", "stateFamilyPredicate", "recipeId", "recipeRevision",
            "actionSequence", "producedFootprintCells", "affectedFootprintCells", "logicalItemMultiplicity", "prerequisites",
            "support", "hitFaces", "allowedYaw", "allowedPitch", "secondaryUse",
            "predecessorStatePredicate", "remainingUsesRule", "reconciliationVerifier", "finalVerifier", "safetyReason",
            "exactCost", "safetyClassification",
            "fixtureIds", "previewReadHalo");
    private static final Set<String> ACTION_KEYS = Set.of(
            "order", "adapterId", "operation", "footprintCellIndexes");
    private static final Set<String> FOOTPRINT_KEYS = Set.of(
            "index", "offset", "statePredicate");
    private static final Set<String> SUPPORT_KEYS = Set.of(
            "required", "allowedBlockPredicates");
    private static final Set<String> COST_KEYS = Set.of("itemId", "count");
    private static final Set<String> FIXTURE_KEYS = Set.of(
            "fixtureId", "blockIds", "safetyClassification", "executable", "actionOrders",
            "footprintCellIndexes", "affectedFootprintCellIndexes", "logicalItemMultiplicity", "finalVerifier",
            "progressCases");
    private static final Set<String> PROGRESS_CASE_KEYS = Set.of(
            "caseId", "desiredStatePredicate", "observedStatePredicate", "remainingUses", "terminal");
    private static final Set<String> COMPOUND_RECIPE_KEYS = Set.of(
            "recipeId", "contractId", "blockId", "hostStatePredicate", "finalStatePredicate",
            "actions", "totalInputUnits");
    private static final Set<String> COMPOUND_ACTION_KEYS = Set.of(
            "order", "inputItemId", "inputCount", "inputVariant", "outputItemId", "outputCount",
            "outputVariant", "observedStatePredicate", "resultingStatePredicate");
    private static final Set<String> REVIEW_KEYS = Set.of(
            "schemaVersion", "status", "authorityResource", "placementPolicySha256",
            "blockEntityPolicySha256", "fixtureVectorCorpusSha256", "normalizerDigest",
            "payloadIdentities", "decodedReviewFacts");
    private static final Set<String> PAYLOAD_KEYS = Set.of("resource", "sha256");
    private static final Set<String> FACT_KEYS = Set.of(
            "registeredRows", "executableRows", "deniedRows", "groupContracts", "fixtureCount",
            "maxActionSequence", "maxFootprintCells", "maxAffectedFootprintCells", "maxPreviewReadHalo",
            "maxLogicalItemMultiplicity");
    private static final Set<String> REQUIRED_GROUPS = Set.of(
            "family.doors.v1", "family.beds.v1", "family.tall_plants.v1", "family.chest_pairs.v1",
            "family.signs_wall_standing.v1", "family.torches_side.v1", "family.slabs_stairs.v1",
            "family.layers_counts.v1", "family.waterlogged_fluids.v1", "family.crop_age.v1",
            "family.pots_containers.v1", "family.air_clearance.v1", "family.rails_propagation.v1",
            "family.redstone_propagation.v1", "family.attachments_propagation.v1",
            "family.scheduled_effects.v1", "family.multi_face_attachments.v1",
            "family.stateful_growth.v1", "family.wall_dynamic_cascade.v1",
            "family.falling_block_stability.v1");
    private static final Set<String> FORBIDDEN_ADAPTERS = Set.of(
            "normal_block_item_v1", "directional_block_item_v1", "layered_count_v1",
            "plant_block_item_v1", "vanilla_cardinal_state_v1", "denied_v1");
    private static final Set<String> REQUIRED_PAYLOAD_LINES = Set.of("1.20.1", "1.21.1");

    private VanillaPlacementPolicy() {
    }

    public enum SafetyClassification {
        SURVIVAL_RECIPE,
        OPERATOR_FREE_BUILD,
        UNSAFE_DENIED
    }

    public enum SecondaryUse {
        REQUIRED,
        ALLOWED,
        FORBIDDEN
    }

    public record Offset(int x, int y, int z) {
        public Offset {
            if (x < -32 || x > 32 || y < -32 || y > 32 || z < -32 || z > 32) {
                throw failure("offset_bounds");
            }
        }
    }

    public record FootprintCell(int index, Offset offset, String statePredicate) {
        public FootprintCell {
            if (index < 0 || index >= MAX_FOOTPRINT_CELLS) throw failure("footprint_index");
            Objects.requireNonNull(offset, "offset");
            statePredicate = bounded(statePredicate, "state_predicate");
            if (statePredicate.isBlank()) throw failure("state_predicate_empty");
        }
    }

    public record ActionStep(int order, String adapterId, String operation, List<Integer> footprintCellIndexes) {
        public ActionStep {
            if (order < 1 || order > MAX_ACTIONS) throw failure("action_order");
            adapterId = token(adapterId, "adapter_id");
            rejectGenericAdapter(adapterId);
            operation = token(operation, "action_operation");
            footprintCellIndexes = immutableInts(footprintCellIndexes, MAX_FOOTPRINT_CELLS, "action_cells");
        }
    }

    public record SupportConstraint(boolean required, List<String> allowedBlockPredicates) {
        public SupportConstraint {
            allowedBlockPredicates = immutableText(allowedBlockPredicates, 16, "support_predicates");
            if (required && allowedBlockPredicates.isEmpty()) throw failure("support_predicates_empty");
        }
    }

    public record ExactCost(String itemId, int count) {
        public ExactCost {
            itemId = token(itemId, "cost_item");
            if (count < 0 || count > 64) throw failure("cost_count");
        }
    }

    /** One complete executable or denied contract, with no implicit defaults. */
    public record Contract(
            String contractId,
            List<String> blockIds,
            String stateFamilyPredicate,
            String recipeId,
            int recipeRevision,
            List<ActionStep> actionSequence,
            List<FootprintCell> producedFootprintCells,
            List<FootprintCell> affectedFootprintCells,
            int logicalItemMultiplicity,
            List<String> prerequisites,
            SupportConstraint support,
            List<String> hitFaces,
            List<String> allowedYaw,
            List<String> allowedPitch,
            SecondaryUse secondaryUse,
            String predecessorStatePredicate,
            String remainingUsesRule,
            String reconciliationVerifier,
            String finalVerifier,
            String safetyReason,
            ExactCost exactCost,
            SafetyClassification safetyClassification,
            List<String> fixtureIds,
            List<Offset> previewReadHalo
    ) {
        public Contract {
            contractId = token(contractId, "contract_id");
            blockIds = immutableTokens(blockIds, MAX_REGISTRY_ROWS, "contract_blocks");
            stateFamilyPredicate = bounded(stateFamilyPredicate, "state_family_predicate");
            recipeId = recipeId == null ? "" : bounded(recipeId, "recipe_id");
            if (recipeRevision < 0 || recipeRevision > 1_000_000) throw failure("recipe_revision");
            actionSequence = List.copyOf(Objects.requireNonNull(actionSequence, "action_sequence"));
            if (actionSequence.size() > MAX_ACTIONS) throw failure("action_sequence_cap");
            producedFootprintCells = List.copyOf(
                    Objects.requireNonNull(producedFootprintCells, "produced_footprint"));
            if (producedFootprintCells.size() > MAX_FOOTPRINT_CELLS) throw failure("footprint_cap");
            affectedFootprintCells = List.copyOf(
                    Objects.requireNonNull(affectedFootprintCells, "affected_footprint"));
            if (affectedFootprintCells.size() > MAX_FOOTPRINT_CELLS) throw failure("affected_footprint_cap");
            if (logicalItemMultiplicity < 0 || logicalItemMultiplicity > 64) {
                throw failure("item_multiplicity");
            }
            prerequisites = immutableText(prerequisites, 32, "prerequisites");
            support = Objects.requireNonNull(support, "support");
            hitFaces = immutableText(hitFaces, 8, "hit_faces");
            allowedYaw = immutableText(allowedYaw, 8, "allowed_yaw");
            allowedPitch = immutableText(allowedPitch, 8, "allowed_pitch");
            secondaryUse = Objects.requireNonNull(secondaryUse, "secondary_use");
            predecessorStatePredicate = bounded(predecessorStatePredicate, "predecessor_predicate");
            remainingUsesRule = token(remainingUsesRule, "remaining_uses_rule");
            reconciliationVerifier = bounded(reconciliationVerifier, "reconciliation_verifier");
            finalVerifier = bounded(finalVerifier, "final_verifier");
            safetyReason = bounded(safetyReason, "safety_reason");
            if (safetyReason.isBlank()) throw failure("safety_reason_empty");
            exactCost = Objects.requireNonNull(exactCost, "exact_cost");
            safetyClassification = Objects.requireNonNull(safetyClassification, "safety_classification");
            fixtureIds = immutableTokens(fixtureIds, 32, "fixture_ids");
            previewReadHalo = List.copyOf(Objects.requireNonNull(previewReadHalo, "preview_halo"));
            if (previewReadHalo.isEmpty() || previewReadHalo.size() > MAX_HALO_OFFSETS) {
                throw failure("preview_halo_cap");
            }
        }

        public boolean executable() {
            return safetyClassification != SafetyClassification.UNSAFE_DENIED;
        }

    }

    /** A row is the exact block-to-contract binding consumed by placement_fsm. */
    public record Row(String blockId, String contractId, SafetyClassification safetyClassification,
                      List<String> fixtureIds, Contract contract) {
        public Row {
            blockId = token(blockId, "block_id");
            contractId = token(contractId, "row_contract_id");
            safetyClassification = Objects.requireNonNull(safetyClassification, "row_safety");
            fixtureIds = immutableTokens(fixtureIds, 32, "row_fixture_ids");
            contract = Objects.requireNonNull(contract, "row_contract");
            if (contract.safetyClassification() != safetyClassification) throw failure("row_contract_safety");
            if (!contract.blockIds().contains(blockId)) throw failure("row_contract_block");
            if (!contract.fixtureIds().equals(fixtureIds)) throw failure("row_contract_fixtures");
        }

        public boolean executable() {
            return contract.executable();
        }

        public String recipeId() {
            return contract.recipeId();
        }

        public int logicalItemMultiplicity() {
            return contract.logicalItemMultiplicity();
        }
    }

    /** Adapter-owned progress expectation for a full or partially materialized target state. */
    public record ProgressCase(
            String caseId,
            String desiredStatePredicate,
            String observedStatePredicate,
            int remainingUses,
            boolean terminal
    ) {
        public ProgressCase {
            caseId = token(caseId, "progress_case_id");
            desiredStatePredicate = bounded(desiredStatePredicate, "progress_desired_predicate");
            observedStatePredicate = bounded(observedStatePredicate, "progress_observed_predicate");
            if (desiredStatePredicate.isBlank() || observedStatePredicate.isBlank()) {
                throw failure("progress_predicate_empty");
            }
            if (remainingUses < 0 || remainingUses > 64) throw failure("progress_remaining_uses");
            if (terminal && remainingUses != 0) throw failure("progress_terminal_remaining");
        }
    }

    public record Fixture(
            String fixtureId,
            List<String> blockIds,
            SafetyClassification safetyClassification,
            boolean executable,
            List<Integer> actionOrders,
            List<Integer> footprintCellIndexes,
            List<Integer> affectedFootprintCellIndexes,
            int logicalItemMultiplicity,
            String finalVerifier,
            List<ProgressCase> progressCases
    ) {
        public Fixture {
            fixtureId = token(fixtureId, "fixture_id");
            blockIds = immutableTokens(blockIds, MAX_REGISTRY_ROWS, "fixture_blocks");
            safetyClassification = Objects.requireNonNull(safetyClassification, "fixture_safety");
            actionOrders = immutableInts(actionOrders, MAX_ACTIONS, "fixture_actions");
            footprintCellIndexes = immutableInts(footprintCellIndexes, MAX_FOOTPRINT_CELLS, "fixture_cells");
            affectedFootprintCellIndexes = immutableInts(
                    affectedFootprintCellIndexes, MAX_FOOTPRINT_CELLS, "fixture_affected_cells");
            if (logicalItemMultiplicity < 0 || logicalItemMultiplicity > 64) {
                throw failure("fixture_multiplicity");
            }
            finalVerifier = bounded(finalVerifier, "fixture_verifier");
            progressCases = List.copyOf(Objects.requireNonNull(progressCases, "progress_cases"));
            Set<String> caseIds = new HashSet<>();
            for (ProgressCase progressCase : progressCases) {
                if (!caseIds.add(progressCase.caseId())) throw failure("duplicate_progress_case");
            }
            if (executable != (safetyClassification != SafetyClassification.UNSAFE_DENIED)) {
                throw failure("fixture_executable_safety");
            }
        }
    }

    /** One exact shopping/debit/returned-container step in a compound host recipe. */
    public record CompoundAction(
            int order,
            String inputItemId,
            int inputCount,
            String inputVariant,
            String outputItemId,
            int outputCount,
            String outputVariant,
            String observedStatePredicate,
            String resultingStatePredicate
    ) {
        public CompoundAction {
            if (order < 1 || order > MAX_ACTIONS) throw failure("compound_action_order");
            inputItemId = itemToken(inputItemId, "compound_input_item");
            outputItemId = itemToken(outputItemId, "compound_output_item");
            if (inputCount < 1 || inputCount > 64 || outputCount < 0 || outputCount > 64) {
                throw failure("compound_action_count");
            }
            inputVariant = variant(inputVariant, "compound_input_variant");
            outputVariant = variant(outputVariant, "compound_output_variant");
            observedStatePredicate = bounded(observedStatePredicate, "compound_observed_state");
            resultingStatePredicate = bounded(resultingStatePredicate, "compound_resulting_state");
            if (observedStatePredicate.isBlank() || resultingStatePredicate.isBlank()) {
                throw failure("compound_state_predicate_empty");
            }
        }
    }

    /** Complete host placement plus every exact fill action for a filled cauldron target. */
    public record CompoundRecipe(
            String recipeId,
            String contractId,
            String blockId,
            String hostStatePredicate,
            String finalStatePredicate,
            List<CompoundAction> actions,
            int totalInputUnits
    ) {
        public CompoundRecipe {
            recipeId = token(recipeId, "compound_recipe_id");
            contractId = token(contractId, "compound_contract_id");
            blockId = token(blockId, "compound_block_id");
            hostStatePredicate = bounded(hostStatePredicate, "compound_host_state");
            finalStatePredicate = bounded(finalStatePredicate, "compound_final_state");
            actions = List.copyOf(Objects.requireNonNull(actions, "compound_actions"));
            if (actions.isEmpty() || actions.size() > MAX_ACTIONS) throw failure("compound_action_count");
            int expectedOrder = 1;
            int calculatedUnits = 0;
            for (CompoundAction action : actions) {
                if (action.order() != expectedOrder++) throw failure("compound_action_order");
                calculatedUnits += action.inputCount();
            }
            if (totalInputUnits != calculatedUnits || totalInputUnits < 1 || totalInputUnits > 64) {
                throw failure("compound_total_input_units");
            }
            if (hostStatePredicate.isBlank() || finalStatePredicate.isBlank()) {
                throw failure("compound_recipe_state_empty");
            }
        }
    }

    public record PayloadIdentity(String resource, String sha256) {
        public PayloadIdentity {
            resource = token(resource, "payload_resource");
            sha256 = digest(sha256, "payload_digest");
        }
    }

    public record DecodedReviewFacts(
            int registeredRows,
            int executableRows,
            int deniedRows,
            int groupContracts,
            int fixtureCount,
            int maxActionSequence,
            int maxFootprintCells,
            int maxAffectedFootprintCells,
            int maxPreviewReadHalo,
            int maxLogicalItemMultiplicity
    ) {
        public DecodedReviewFacts {
            if (registeredRows < 0 || executableRows < 0 || deniedRows < 0 || groupContracts < 0
                    || fixtureCount < 0 || maxActionSequence < 0 || maxFootprintCells < 0
                    || maxAffectedFootprintCells < 0
                    || maxPreviewReadHalo < 0 || maxLogicalItemMultiplicity < 0) {
                throw failure("review_fact_bounds");
            }
        }
    }

    public record ReviewBinding(
            int schemaVersion,
            String status,
            String authorityResource,
            String placementPolicySha256,
            String blockEntityPolicySha256,
            String fixtureVectorCorpusSha256,
            String normalizerDigest,
            Map<String, PayloadIdentity> payloadIdentities,
            DecodedReviewFacts decodedReviewFacts
    ) {
        public ReviewBinding {
            if (schemaVersion != 1) throw failure("review_schema");
            if (!Set.of("APPROVED", "PENDING_INDEPENDENT_REVIEW").contains(status)) {
                throw failure("review_status");
            }
            authorityResource = token(authorityResource, "review_authority");
            placementPolicySha256 = digest(placementPolicySha256, "placement_policy_digest");
            blockEntityPolicySha256 = digest(blockEntityPolicySha256, "block_entity_policy_digest");
            fixtureVectorCorpusSha256 = digest(fixtureVectorCorpusSha256, "fixture_vector_digest");
            normalizerDigest = digest(normalizerDigest, "normalizer_digest");
            payloadIdentities = Map.copyOf(Objects.requireNonNull(payloadIdentities, "payload_identities"));
            if (!payloadIdentities.keySet().equals(REQUIRED_PAYLOAD_LINES)) throw failure("payload_lines");
            decodedReviewFacts = Objects.requireNonNull(decodedReviewFacts, "decoded_review_facts");
        }

        public boolean approved() {
            return "APPROVED".equals(status);
        }
    }

    public record Policy(
            int schemaVersion,
            String minecraftVersion,
            String policyId,
            String registrySource,
            int exactRegisteredCount,
            Set<String> registryBlockIds,
            List<Row> rows,
            Map<String, Contract> contracts,
            Map<String, Fixture> fixtures,
            Map<String, CompoundRecipe> compoundRecipes,
            ReviewBinding reviewBinding
    ) {
        public Policy {
            if (schemaVersion != SCHEMA_VERSION || !"1.20.1".equals(minecraftVersion)) {
                throw failure("policy_version");
            }
            policyId = token(policyId, "policy_id");
            registrySource = token(registrySource, "registry_source");
            if (!POLICY_ID.equals(policyId) || !REGISTRY_SOURCE.equals(registrySource)) {
                throw failure("policy_authority");
            }
            if (exactRegisteredCount < 0 || exactRegisteredCount > MAX_REGISTRY_ROWS) {
                throw failure("registry_count");
            }
            registryBlockIds = Set.copyOf(Objects.requireNonNull(registryBlockIds, "registry_ids"));
            rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
            contracts = Map.copyOf(Objects.requireNonNull(contracts, "contracts"));
            fixtures = Map.copyOf(Objects.requireNonNull(fixtures, "fixtures"));
            compoundRecipes = Map.copyOf(Objects.requireNonNull(compoundRecipes, "compound_recipes"));
            reviewBinding = Objects.requireNonNull(reviewBinding, "review_binding");
            if (!registrySource.equals(reviewBinding.authorityResource())) {
                throw failure("review_authority_mismatch");
            }
        }

        public Optional<Row> row(String blockId) {
            return rows.stream().filter(row -> row.blockId().equals(blockId)).findFirst();
        }

        public Optional<Contract> contract(String contractId) {
            return Optional.ofNullable(contracts.get(contractId));
        }

        public Optional<CompoundRecipe> compoundRecipe(String contractId) {
            return compoundRecipes.values().stream()
                    .filter(recipe -> recipe.contractId().equals(contractId))
                    .findFirst();
        }

        /** Returns the packaged operator contract bound to this exact crop block. */
        public Optional<Contract> operatorContract(String blockId) {
            return contracts.values().stream()
                    .filter(contract -> contract.safetyClassification() == SafetyClassification.OPERATOR_FREE_BUILD
                            && contract.blockIds().contains(blockId))
                    .findFirst();
        }

        public List<Row> executableRows() {
            return rows.stream().filter(Row::executable).toList();
        }

        public List<Row> deniedRows() {
            return rows.stream().filter(row -> !row.executable()).toList();
        }

        /** Production consumers must never execute a pending or unbound policy. */
        public void requireApproved() {
            if (!reviewBinding.approved()) throw failure("review_not_approved");
            if (!registrySource.equals(reviewBinding.authorityResource())) {
                throw failure("review_authority_mismatch");
            }
        }

        /** Registry-backed exact-set gate; callers must not replace this with Java fallthrough. */
        public void requireExactRegistry(Set<String> actualRegistryIds) {
            Set<String> actual = Set.copyOf(Objects.requireNonNull(actualRegistryIds, "registry"));
            if (!registryBlockIds.equals(actual) || exactRegisteredCount != actual.size()
                    || rows.size() != actual.size()) {
                throw failure("registry_exact_set_mismatch");
            }
            Set<String> rowIds = new HashSet<>();
            for (Row row : rows) if (!rowIds.add(row.blockId())) throw failure("duplicate_policy_row");
            if (!rowIds.equals(actual)) throw failure("policy_row_set_mismatch");
        }
    }

    public static Policy loadPackaged() throws IOException {
        try (InputStream input = VanillaPlacementPolicy.class.getResourceAsStream(RESOURCE_PATH)) {
            if (input == null) throw failure("policy_resource_missing");
            // Pending review is still a valid packaged authority: retain its parsed, typed rows so
            // execution can report the review gate instead of collapsing to an empty policy.
            Policy policy = parse(input);
            Set<String> liveVanillaRegistry = new HashSet<>();
            for (var id : BuiltInRegistries.BLOCK.keySet()) {
                if ("minecraft".equals(id.getNamespace())) liveVanillaRegistry.add(id.toString());
            }
            policy.requireExactRegistry(liveVanillaRegistry);
            return policy;
        }
    }

    public static Policy parse(InputStream input) throws IOException {
        Objects.requireNonNull(input, "input");
        byte[] bytes = boundedBytes(input);
        try {
            JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) throw failure("policy_root_object");
            JsonObject root = element.getAsJsonObject();
            Policy policy = parse(root);
            String canonicalDigest = sha256Utf8(canonicalPayload(root));
            if (!canonicalDigest.equals(policy.reviewBinding().placementPolicySha256())) {
                throw failure("placement_policy_digest_mismatch");
            }
            return policy;
        } catch (PolicyException failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw failure("policy_malformed");
        }
    }

    public static Policy parse(JsonObject root) {
        exactKeys(root, ROOT_KEYS, "policy_root_keys");
        int schemaVersion = integer(root, "schemaVersion", 1, SCHEMA_VERSION);
        String minecraftVersion = text(root, "minecraftVersion", 16);
        String policyId = token(text(root, "policyId", 192), "policy_id");
        String registrySource = token(text(root, "registrySource", 192), "registry_source");
        if (!DENIED_CONTRACT_PREFIX.equals(text(root, "deniedRowContractPrefix", 64))
                || !DENIED_FIXTURE_PREFIX.equals(text(root, "deniedRowFixturePrefix", 64))) {
            throw failure("denied_prefix_binding");
        }
        int exactRegisteredCount = integer(root, "exactRegisteredCount", 0, MAX_REGISTRY_ROWS);
        List<String> registryIds = tokens(root.get("registryBlockIds"), MAX_REGISTRY_ROWS, "registry_ids");
        if (new HashSet<>(registryIds).size() != registryIds.size()) throw failure("duplicate_registry_id");
        if (registryIds.size() != exactRegisteredCount) throw failure("registry_count_mismatch");
        List<Contract> parsedContracts = parseContracts(root.get("contracts"));
        Map<String, Contract> contracts = uniqueContracts(parsedContracts);
        List<Fixture> parsedFixtures = parseFixtures(root.get("fixtures"));
        Map<String, Fixture> fixtures = uniqueFixtures(parsedFixtures);
        List<CompoundRecipe> parsedCompoundRecipes = parseCompoundRecipes(root.get("compoundRecipes"));
        Map<String, CompoundRecipe> compoundRecipes = uniqueCompoundRecipes(parsedCompoundRecipes);
        List<Row> rows = parseRows(root.get("rows"), contracts);
        ReviewBinding reviewBinding = parseReviewBinding(root.get("reviewBinding"));
        Policy policy = new Policy(schemaVersion, minecraftVersion, policyId, registrySource,
                exactRegisteredCount, new LinkedHashSet<>(registryIds), rows, contracts, fixtures,
                compoundRecipes, reviewBinding);
        validatePolicy(policy);
        return policy;
    }

    /** True for old broad adapters and for textual generic/catch-all aliases. */
    public static boolean isForbiddenAdapterId(String adapterId) {
        if (adapterId == null) return true;
        String lower = adapterId.toLowerCase(Locale.ROOT);
        return FORBIDDEN_ADAPTERS.contains(lower)
                || lower.contains("generic") || lower.contains("catch_all") || lower.contains("catchall")
                || lower.contains("ordinary_block");
    }

    private static void validatePolicy(Policy policy) {
        Set<String> registry = policy.registryBlockIds();
        if (registry.size() != policy.exactRegisteredCount() || registry.size() > MAX_REGISTRY_ROWS) {
            throw failure("registry_exact_set");
        }
        Set<String> rowIds = new HashSet<>();
        int executableRows = 0;
        int maxActions = 0;
        int maxFootprint = 0;
        int maxAffectedFootprint = 0;
        int maxHalo = 0;
        int maxMultiplicity = 0;
        for (Row row : policy.rows()) {
            if (!rowIds.add(row.blockId()) || !registry.contains(row.blockId())) {
                throw failure("row_registry_binding");
            }
            Contract contract = row.contract();
            if (!contract.blockIds().contains(row.blockId())) throw failure("contract_registry_binding");
            if (row.executable()) executableRows++;
            maxActions = Math.max(maxActions, contract.actionSequence().size());
            maxFootprint = Math.max(maxFootprint, contract.producedFootprintCells().size());
            maxAffectedFootprint = Math.max(maxAffectedFootprint, contract.affectedFootprintCells().size());
            maxHalo = Math.max(maxHalo, contract.previewReadHalo().size());
            maxMultiplicity = Math.max(maxMultiplicity, contract.logicalItemMultiplicity());
            validateContract(contract, row.blockId());
            validateRowFixtures(row, policy.fixtures());
        }
        if (!rowIds.equals(registry) || policy.rows().size() != registry.size()) {
            throw failure("missing_or_extra_policy_row");
        }
        Set<String> contractBlocks = new HashSet<>();
        for (Contract contract : policy.contracts().values()) {
            // Family-level denial contracts are typed group records with empty block bindings;
            // only non-empty contracts can overlap a registry row.
            boolean supplemental = isSupplementalContract(contract);
            if (!contract.blockIds().isEmpty() && !supplemental
                    && !contractBlocks.addAll(contract.blockIds())) {
                throw failure("overlapping_contract_blocks");
            }
            for (String blockId : contract.blockIds()) {
                if (!registry.contains(blockId)) throw failure("unknown_contract_block");
                Row row = policy.row(blockId).orElseThrow(() -> failure("contract_row_missing"));
                if (!supplemental && !row.contractId().equals(contract.contractId())) {
                    throw failure("contract_row_mismatch");
                }
            }
            validateContract(contract, contract.blockIds().isEmpty() ? null : contract.blockIds().get(0));
            validateContractFixtures(contract, policy.fixtures());
        }
        for (CompoundRecipe recipe : policy.compoundRecipes().values()) {
            Contract contract = policy.contract(recipe.contractId())
                    .orElseThrow(() -> failure("compound_contract_missing"));
            if (!contract.blockIds().contains(recipe.blockId())
                    || contract.safetyClassification() != SafetyClassification.SURVIVAL_RECIPE
                    || recipe.actions().size() < 2) {
                throw failure("compound_contract_binding");
            }
            Set<String> observedStates = new HashSet<>();
            for (CompoundAction action : recipe.actions()) {
                if (!observedStates.add(action.observedStatePredicate())) {
                    throw failure("compound_observed_state_reused");
                }
            }
        }
        for (String requiredGroup : REQUIRED_GROUPS) {
            Contract group = policy.contracts().get(requiredGroup);
            if (group == null || group.safetyClassification() != SafetyClassification.UNSAFE_DENIED
                    || !group.contractId().startsWith("family.")) {
                throw failure("required_group_missing");
            }
        }
        DecodedReviewFacts facts = policy.reviewBinding().decodedReviewFacts();
        if (facts.registeredRows() != policy.rows().size()
                || facts.executableRows() != executableRows
                || facts.deniedRows() != policy.deniedRows().size()
                || facts.groupContracts() != policy.contracts().values().stream()
                        .filter(contract -> contract.contractId().startsWith("family.")).count()
                || facts.fixtureCount() != policy.fixtures().size()
                || facts.maxActionSequence() != maxActions
                || facts.maxFootprintCells() != maxFootprint
                || facts.maxAffectedFootprintCells() != maxAffectedFootprint
                || facts.maxPreviewReadHalo() != maxHalo
                || facts.maxLogicalItemMultiplicity() != maxMultiplicity) {
            throw failure("decoded_review_facts_mismatch");
        }
    }

    private static void validateContract(Contract contract, String rowBlockId) {
        if (rowBlockId != null && !contract.blockIds().contains(rowBlockId)) {
            throw failure("contract_row_block");
        }
        Set<Integer> footprintIndexes = new HashSet<>();
        for (FootprintCell cell : contract.producedFootprintCells()) {
            if (!footprintIndexes.add(cell.index())) throw failure("duplicate_footprint_index");
        }
        Set<Integer> affectedFootprintIndexes = new HashSet<>();
        for (FootprintCell cell : contract.affectedFootprintCells()) {
            if (!affectedFootprintIndexes.add(cell.index())) throw failure("duplicate_affected_footprint_index");
        }
        int expectedOrder = 1;
        for (ActionStep action : contract.actionSequence()) {
            if (action.order() != expectedOrder++) throw failure("action_order_not_contiguous");
            if (action.footprintCellIndexes().isEmpty()) throw failure("action_footprint_missing");
            for (Integer cellIndex : action.footprintCellIndexes()) {
                if (!footprintIndexes.contains(cellIndex)) throw failure("action_footprint_binding");
            }
            if (isForbiddenAdapterId(action.adapterId())) throw failure("generic_adapter_id");
        }
        Set<Offset> halo = new HashSet<>(contract.previewReadHalo());
        if (halo.size() != contract.previewReadHalo().size()) throw failure("duplicate_preview_halo");
        if (contract.safetyClassification() == SafetyClassification.UNSAFE_DENIED) {
            if (!contract.recipeId().isEmpty() || contract.recipeRevision() != 0
                    || !contract.actionSequence().isEmpty() || !contract.producedFootprintCells().isEmpty()
                    || !contract.affectedFootprintCells().isEmpty()
                    || contract.logicalItemMultiplicity() != 0
                    || contract.exactCost().count() != 0 || !"minecraft:air".equals(contract.exactCost().itemId())
                    || !contract.finalVerifier().startsWith("verify.denied.")) {
                throw failure("denied_contract_executable");
            }
        } else if (contract.safetyClassification() == SafetyClassification.OPERATOR_FREE_BUILD) {
            if (contract.recipeId().isEmpty() || contract.recipeRevision() < 1
                    || contract.actionSequence().isEmpty() || contract.producedFootprintCells().isEmpty()
                    || contract.affectedFootprintCells().isEmpty()
                    || contract.logicalItemMultiplicity() != 0
                    || contract.exactCost().count() != 0
                    || !"minecraft:air".equals(contract.exactCost().itemId())
                    || !contract.prerequisites().contains("pristine_item_stack")
                    || !contract.prerequisites().contains("operator_authorized_age_override")
                    || !contract.prerequisites().contains("operator_free_build_authorized")
                    || contract.fixtureIds().isEmpty()) {
                throw failure("operator_contract_incomplete");
            }
            if (contract.previewReadHalo().isEmpty()) throw failure("operator_preview_halo_missing");
            if (contract.hitFaces().isEmpty() || contract.allowedYaw().isEmpty()
                    || contract.allowedPitch().isEmpty() || contract.prerequisites().isEmpty()
                    || !contract.support().required() || contract.reconciliationVerifier().isBlank()
                    || !contract.safetyReason().startsWith("supported.")
                    || !contract.remainingUsesRule().startsWith("remaining_uses.")) {
                throw failure("operator_interaction_contract_incomplete");
            }
        } else {
            if (contract.recipeId().isEmpty() || contract.recipeRevision() < 1
                    || contract.actionSequence().isEmpty() || contract.producedFootprintCells().isEmpty()
                    || contract.affectedFootprintCells().isEmpty()
                    || contract.logicalItemMultiplicity() < 1 || contract.exactCost().count() < 1
                    || "minecraft:air".equals(contract.exactCost().itemId())
                    || contract.exactCost().count() != contract.logicalItemMultiplicity()
                    || !contract.prerequisites().contains("pristine_item_stack")
                    || contract.fixtureIds().isEmpty()) {
                throw failure("executable_contract_incomplete");
            }
            if (contract.previewReadHalo().isEmpty()) throw failure("executable_preview_halo_missing");
            if (contract.hitFaces().isEmpty() || contract.allowedYaw().isEmpty()
                    || contract.allowedPitch().isEmpty() || contract.prerequisites().isEmpty()
                    || !contract.support().required() || contract.reconciliationVerifier().isBlank()
                    || !contract.safetyReason().startsWith("supported.")
                    || !contract.remainingUsesRule().startsWith("remaining_uses.")) {
                throw failure("executable_interaction_contract_incomplete");
            }
        }
        if (contract.safetyClassification() == SafetyClassification.UNSAFE_DENIED
                && (!contract.stateFamilyPredicate().startsWith("denied:")
                || !contract.safetyReason().startsWith("denied.")
                || !contract.remainingUsesRule().startsWith("remaining_uses.denied."))) {
            throw failure("denied_contract_reason");
        }
    }

    private static boolean isSupplementalContract(Contract contract) {
        String id = contract.contractId();
        return id.startsWith("operator.crop_seed.") || id.startsWith("recipe.water_cauldron.level");
    }

    /** Every packaged supplemental contract carries the same typed execution/fixture binding as a row. */
    private static void validateContractFixtures(Contract contract, Map<String, Fixture> fixtures) {
        if (contract.fixtureIds().isEmpty()) throw failure("contract_fixture_missing");
        List<Integer> actions = contract.actionSequence().stream().map(ActionStep::order).toList();
        List<Integer> produced = contract.producedFootprintCells().stream().map(FootprintCell::index).toList();
        List<Integer> affected = contract.affectedFootprintCells().stream().map(FootprintCell::index).toList();
        for (String fixtureId : contract.fixtureIds()) {
            Fixture fixture = fixtures.get(fixtureId);
            if (fixture == null) throw failure("unknown_contract_fixture");
            if (!fixture.blockIds().containsAll(contract.blockIds())
                    || fixture.safetyClassification() != contract.safetyClassification()
                    || fixture.executable() != contract.executable()) {
                throw failure("fixture_contract_binding");
            }
            if (!fixture.executable()) continue;
            if (!fixture.actionOrders().equals(actions)
                    || !fixture.footprintCellIndexes().equals(produced)
                    || !fixture.affectedFootprintCellIndexes().equals(affected)
                    || fixture.logicalItemMultiplicity() != contract.logicalItemMultiplicity()
                    || !fixture.finalVerifier().equals(contract.finalVerifier())
                    || fixture.progressCases().isEmpty()
                    || fixture.progressCases().stream().noneMatch(
                            progress -> progress.terminal() && progress.remainingUses() == 0)
                    || fixture.progressCases().stream().noneMatch(
                            progress -> progress.caseId().equals("full"))) {
                throw failure("fixture_contract_drift");
            }
        }
    }

    private static void validateRowFixtures(Row row, Map<String, Fixture> fixtures) {
        if (row.fixtureIds().isEmpty()) throw failure("row_fixture_missing");
        for (String fixtureId : row.fixtureIds()) {
            Fixture fixture = fixtures.get(fixtureId);
            if (fixture == null) {
                throw failure("unknown_fixture");
            }
            if (!fixture.blockIds().contains(row.blockId())
                    || fixture.safetyClassification() != row.safetyClassification()
                    || fixture.executable() != row.executable()) {
                throw failure("fixture_row_mismatch");
            }
            if (fixture.executable()) {
                if (!fixture.actionOrders().equals(row.contract().actionSequence().stream()
                                .map(ActionStep::order).toList())
                        || !fixture.footprintCellIndexes().equals(row.contract().producedFootprintCells().stream()
                                .map(FootprintCell::index).toList())
                        || !fixture.affectedFootprintCellIndexes().equals(row.contract().affectedFootprintCells().stream()
                                .map(FootprintCell::index).toList())
                        || fixture.logicalItemMultiplicity() != row.logicalItemMultiplicity()
                        || !fixture.finalVerifier().equals(row.contract().finalVerifier())) {
                    throw failure("fixture_contract_drift");
                }
                if (fixture.progressCases().isEmpty()) throw failure("fixture_progress_missing");
                Set<String> progressIds = fixture.progressCases().stream()
                        .map(ProgressCase::caseId).collect(java.util.stream.Collectors.toSet());
                if (!progressIds.contains("full")) throw failure("fixture_full_progress_missing");
                ProgressCase full = fixture.progressCases().stream()
                        .filter(progress -> progress.caseId().equals("full")).findFirst().orElseThrow();
                if (row.contract().remainingUsesRule().equals("remaining_uses.exact_one.v2")
                        && full.remainingUses() != row.contract().logicalItemMultiplicity()) {
                    throw failure("fixture_exact_one_progress_drift");
                }
                if ((row.contract().remainingUsesRule().contains("counted_layers")
                        || row.contract().remainingUsesRule().contains("snow_layers")
                        || row.contract().remainingUsesRule().contains("slab_double")
                        || row.contract().remainingUsesRule().contains("chest_pair"))
                        && full.remainingUses() != row.contract().logicalItemMultiplicity()) {
                    throw failure("fixture_multiplicity_progress_drift");
                }
                if (fixture.progressCases().stream().noneMatch(
                        progress -> progress.terminal() && progress.remainingUses() == 0)) {
                    throw failure("fixture_terminal_progress_missing");
                }
                if (row.contract().remainingUsesRule().contains("counted_layers")
                        || row.contract().remainingUsesRule().contains("snow_layers")
                        || row.contract().remainingUsesRule().contains("slab_double")) {
                    if (!progressIds.contains("partial")) throw failure("fixture_partial_progress_missing");
                    ProgressCase partial = fixture.progressCases().stream()
                            .filter(progress -> progress.caseId().equals("partial")).findFirst().orElseThrow();
                    int expectedFull = row.contract().remainingUsesRule().contains("snow_layers") ? 8
                            : row.contract().remainingUsesRule().contains("slab_double") ? 2 : 4;
                    if (full.remainingUses() != expectedFull
                            || full.remainingUses() <= partial.remainingUses()
                            || partial.remainingUses() < 1
                            || full.desiredStatePredicate().equals(partial.observedStatePredicate())) {
                        throw failure("fixture_progress_count_drift");
                    }
                }
            }
        }
    }

    private static List<Row> parseRows(JsonElement element, Map<String, Contract> contracts) {
        JsonArray array = array(element, MAX_REGISTRY_ROWS, "rows");
        ArrayList<Row> rows = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "row");
            exactKeys(object, ROW_KEYS, "row_keys");
            String blockId = token(text(object, "blockId", 192), "block_id");
            String contractId = token(text(object, "contractId", 192), "row_contract_id");
            SafetyClassification safety = safety(text(object, "safetyClassification", 32));
            List<String> fixtureIds = tokens(object.get("fixtureIds"), 32, "row_fixture_ids");
            Contract contract = contracts.get(contractId);
            if (contract == null) throw failure("unknown_contract");
            rows.add(new Row(blockId, contractId, safety, fixtureIds, contract));
        }
        return List.copyOf(rows);
    }

    private static List<Contract> parseContracts(JsonElement element) {
        JsonArray array = array(element, MAX_REGISTRY_ROWS, "contracts");
        ArrayList<Contract> contracts = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "contract");
            exactKeys(object, CONTRACT_KEYS, "contract_keys");
            contracts.add(parseContract(object));
        }
        return List.copyOf(contracts);
    }

    private static Contract parseContract(JsonObject object) {
        String id = token(text(object, "contractId", 192), "contract_id");
        return new Contract(id,
                tokens(object.get("blockIds"), MAX_REGISTRY_ROWS, "contract_blocks"),
                text(object, "stateFamilyPredicate", 256),
                text(object, "recipeId", 256),
                 integer(object, "recipeRevision", 0, 1_000_000),
                 parseActions(object.get("actionSequence")),
                 parseFootprint(object.get("producedFootprintCells")),
                 parseFootprint(object.get("affectedFootprintCells")),
                 integer(object, "logicalItemMultiplicity", 0, 64),
                tokens(object.get("prerequisites"), 32, "prerequisites"),
                parseSupport(object.get("support")),
                tokens(object.get("hitFaces"), 8, "hit_faces"),
                tokens(object.get("allowedYaw"), 8, "allowed_yaw"),
                tokens(object.get("allowedPitch"), 8, "allowed_pitch"),
                secondary(text(object, "secondaryUse", 32)),
                text(object, "predecessorStatePredicate", 256),
                token(text(object, "remainingUsesRule", 192), "remaining_uses_rule"),
                text(object, "reconciliationVerifier", 256),
                text(object, "finalVerifier", 256),
                text(object, "safetyReason", 256),
                parseCost(object.get("exactCost")),
                safety(text(object, "safetyClassification", 32)),
                tokens(object.get("fixtureIds"), 32, "fixture_ids"),
                parseOffsets(object.get("previewReadHalo"), MAX_HALO_OFFSETS, "preview_halo"));
    }

    private static List<Fixture> parseFixtures(JsonElement element) {
        JsonArray array = array(element, MAX_FIXTURES, "fixtures");
        ArrayList<Fixture> fixtures = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "fixture");
            exactKeys(object, FIXTURE_KEYS, "fixture_keys");
            fixtures.add(new Fixture(
                    token(text(object, "fixtureId", 192), "fixture_id"),
                    tokens(object.get("blockIds"), MAX_REGISTRY_ROWS, "fixture_blocks"),
                    safety(text(object, "safetyClassification", 32)),
                     bool(object, "executable"),
                     ints(object.get("actionOrders"), MAX_ACTIONS, "fixture_actions"),
                     ints(object.get("footprintCellIndexes"), MAX_FOOTPRINT_CELLS, "fixture_cells"),
                     ints(object.get("affectedFootprintCellIndexes"), MAX_FOOTPRINT_CELLS, "fixture_affected_cells"),
                     integer(object, "logicalItemMultiplicity", 0, 64),
                     text(object, "finalVerifier", 256),
                     parseProgressCases(object.get("progressCases"))));
        }
        return List.copyOf(fixtures);
    }

    private static List<CompoundRecipe> parseCompoundRecipes(JsonElement element) {
        JsonArray array = array(element, 64, "compound_recipes");
        ArrayList<CompoundRecipe> recipes = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "compound_recipe");
            exactKeys(object, COMPOUND_RECIPE_KEYS, "compound_recipe_keys");
            recipes.add(new CompoundRecipe(
                    token(text(object, "recipeId", 192), "compound_recipe_id"),
                    token(text(object, "contractId", 192), "compound_contract_id"),
                    token(text(object, "blockId", 192), "compound_block_id"),
                    text(object, "hostStatePredicate", 256),
                    text(object, "finalStatePredicate", 256),
                    parseCompoundActions(object.get("actions")),
                    integer(object, "totalInputUnits", 1, 64)));
        }
        return List.copyOf(recipes);
    }

    private static List<CompoundAction> parseCompoundActions(JsonElement element) {
        JsonArray array = array(element, MAX_ACTIONS, "compound_actions");
        ArrayList<CompoundAction> actions = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "compound_action");
            exactKeys(object, COMPOUND_ACTION_KEYS, "compound_action_keys");
            actions.add(new CompoundAction(
                    integer(object, "order", 1, MAX_ACTIONS),
                    text(object, "inputItemId", 192),
                    integer(object, "inputCount", 1, 64),
                    text(object, "inputVariant", 32),
                    text(object, "outputItemId", 192),
                    integer(object, "outputCount", 0, 64),
                    text(object, "outputVariant", 32),
                    text(object, "observedStatePredicate", 256),
                    text(object, "resultingStatePredicate", 256)));
        }
        return List.copyOf(actions);
    }

    private static List<ProgressCase> parseProgressCases(JsonElement element) {
        JsonArray array = array(element, 16, "progress_cases");
        ArrayList<ProgressCase> cases = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "progress_case");
            exactKeys(object, PROGRESS_CASE_KEYS, "progress_case_keys");
            cases.add(new ProgressCase(
                    token(text(object, "caseId", 128), "progress_case_id"),
                    text(object, "desiredStatePredicate", 256),
                    text(object, "observedStatePredicate", 256),
                    integer(object, "remainingUses", 0, 64),
                    bool(object, "terminal")));
        }
        return List.copyOf(cases);
    }

    private static ReviewBinding parseReviewBinding(JsonElement element) {
        JsonObject object = object(element, "review_binding");
        exactKeys(object, REVIEW_KEYS, "review_binding_keys");
        JsonObject payloads = object(object.get("payloadIdentities"), "payload_identities");
        if (!payloads.keySet().equals(REQUIRED_PAYLOAD_LINES)) throw failure("payload_line_set");
        Map<String, PayloadIdentity> identities = new LinkedHashMap<>();
        for (String line : REQUIRED_PAYLOAD_LINES) {
            JsonObject payload = object(payloads.get(line), "payload_identity");
            exactKeys(payload, PAYLOAD_KEYS, "payload_identity_keys");
            identities.put(line, new PayloadIdentity(
                    token(text(payload, "resource", 256), "payload_resource"),
                    digest(text(payload, "sha256", 64), "payload_digest")));
        }
        JsonObject facts = object(object.get("decodedReviewFacts"), "decoded_review_facts");
        exactKeys(facts, FACT_KEYS, "decoded_fact_keys");
        return new ReviewBinding(
                integer(object, "schemaVersion", 1, 1),
                text(object, "status", 64),
                token(text(object, "authorityResource", 256), "review_authority"),
                digest(text(object, "placementPolicySha256", 64), "placement_policy_digest"),
                digest(text(object, "blockEntityPolicySha256", 64), "block_entity_policy_digest"),
                digest(text(object, "fixtureVectorCorpusSha256", 64), "fixture_vector_digest"),
                digest(text(object, "normalizerDigest", 64), "normalizer_digest"),
                identities,
                new DecodedReviewFacts(
                        integer(facts, "registeredRows", 0, MAX_REGISTRY_ROWS),
                        integer(facts, "executableRows", 0, MAX_REGISTRY_ROWS),
                        integer(facts, "deniedRows", 0, MAX_REGISTRY_ROWS),
                        integer(facts, "groupContracts", 0, MAX_REGISTRY_ROWS),
                        integer(facts, "fixtureCount", 0, MAX_FIXTURES),
                        integer(facts, "maxActionSequence", 0, MAX_ACTIONS),
                        integer(facts, "maxFootprintCells", 0, MAX_FOOTPRINT_CELLS),
                        integer(facts, "maxAffectedFootprintCells", 0, MAX_FOOTPRINT_CELLS),
                        integer(facts, "maxPreviewReadHalo", 0, MAX_HALO_OFFSETS),
                        integer(facts, "maxLogicalItemMultiplicity", 0, 64)));
    }

    private static List<ActionStep> parseActions(JsonElement element) {
        JsonArray array = array(element, MAX_ACTIONS, "action_sequence");
        ArrayList<ActionStep> actions = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "action");
            exactKeys(object, ACTION_KEYS, "action_keys");
            actions.add(new ActionStep(
                    integer(object, "order", 1, MAX_ACTIONS),
                    token(text(object, "adapterId", 192), "adapter_id"),
                    token(text(object, "operation", 64), "action_operation"),
                    ints(object.get("footprintCellIndexes"), MAX_FOOTPRINT_CELLS, "action_cells")));
        }
        return List.copyOf(actions);
    }

    private static List<FootprintCell> parseFootprint(JsonElement element) {
        JsonArray array = array(element, MAX_FOOTPRINT_CELLS, "footprint");
        ArrayList<FootprintCell> cells = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            JsonObject object = object(entry, "footprint_cell");
            exactKeys(object, FOOTPRINT_KEYS, "footprint_cell_keys");
            cells.add(new FootprintCell(
                    integer(object, "index", 0, MAX_FOOTPRINT_CELLS - 1),
                    parseOffset(object.get("offset"), "footprint_offset"),
                    text(object, "statePredicate", 256)));
        }
        return List.copyOf(cells);
    }

    private static SupportConstraint parseSupport(JsonElement element) {
        JsonObject object = object(element, "support");
        exactKeys(object, SUPPORT_KEYS, "support_keys");
        return new SupportConstraint(bool(object, "required"),
                tokens(object.get("allowedBlockPredicates"), 16, "support_predicates"));
    }

    private static ExactCost parseCost(JsonElement element) {
        JsonObject object = object(element, "exact_cost");
        exactKeys(object, COST_KEYS, "cost_keys");
        return new ExactCost(token(text(object, "itemId", 192), "cost_item"),
                integer(object, "count", 0, 64));
    }

    private static List<Offset> parseOffsets(JsonElement element, int cap, String label) {
        JsonArray array = array(element, cap, label);
        ArrayList<Offset> offsets = new ArrayList<>(array.size());
        for (JsonElement entry : array) offsets.add(parseOffset(entry, label));
        return List.copyOf(offsets);
    }

    private static Offset parseOffset(JsonElement element, String label) {
        JsonArray array = array(element, 3, label);
        if (array.size() != 3) throw failure(label + "_shape");
        return new Offset(integer(array.get(0), -32, 32, label), integer(array.get(1), -32, 32, label),
                integer(array.get(2), -32, 32, label));
    }

    private static Map<String, Contract> uniqueContracts(List<Contract> values) {
        Map<String, Contract> result = new LinkedHashMap<>();
        for (Contract value : values) if (result.put(value.contractId(), value) != null) {
            throw failure("duplicate_contract");
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, Fixture> uniqueFixtures(List<Fixture> values) {
        Map<String, Fixture> result = new LinkedHashMap<>();
        for (Fixture value : values) if (result.put(value.fixtureId(), value) != null) {
            throw failure("duplicate_fixture");
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, CompoundRecipe> uniqueCompoundRecipes(List<CompoundRecipe> values) {
        Map<String, CompoundRecipe> result = new LinkedHashMap<>();
        for (CompoundRecipe value : values) if (result.put(value.recipeId(), value) != null) {
            throw failure("duplicate_compound_recipe");
        }
        return Collections.unmodifiableMap(result);
    }

    private static byte[] boundedBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4_096];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > MAX_POLICY_BYTES) throw failure("policy_byte_cap");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    /** Canonical authority payload: the embedded digest is replaced with a fixed zero token. */
    private static String canonicalPayload(JsonObject root) {
        JsonObject review = root.getAsJsonObject("reviewBinding");
        if (review == null || !review.has("placementPolicySha256")) {
            throw failure("placement_policy_digest_missing");
        }
        JsonElement claimed = review.get("placementPolicySha256");
        review.addProperty("placementPolicySha256", "0".repeat(64));
        try {
            return root.toString();
        } finally {
            review.add("placementPolicySha256", claimed);
        }
    }

    private static String sha256Utf8(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte valueByte : bytes) result.append(String.format(Locale.ROOT, "%02x", valueByte));
            return result.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("sha256_unavailable", unavailable);
        }
    }

    private static void exactKeys(JsonObject object, Set<String> expected, String label) {
        if (object == null || object.size() != expected.size() || !object.keySet().equals(expected)) {
            throw failure(label);
        }
    }

    private static JsonObject object(JsonElement element, String label) {
        if (element == null || !element.isJsonObject()) throw failure(label + "_object");
        return element.getAsJsonObject();
    }

    private static JsonArray array(JsonElement element, int cap, String label) {
        if (element == null || !element.isJsonArray()) throw failure(label + "_array");
        JsonArray array = element.getAsJsonArray();
        if (array.size() > cap) throw failure(label + "_cap");
        return array;
    }

    private static String text(JsonObject object, String field, int max) {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw failure(field + "_text");
        }
        String value = element.getAsString();
        return bounded(value, field, max);
    }

    private static String text(JsonObject object, String field, int max, boolean allowEmpty) {
        String value = text(object, field, max);
        if (!allowEmpty && value.isEmpty()) throw failure(field + "_empty");
        return value;
    }

    private static String bounded(String value, String label) {
        return bounded(value, label, 256);
    }

    private static String bounded(String value, String label, int max) {
        if (value == null || value.length() > max || value.indexOf('\u0000') >= 0) {
            throw failure(label + "_bounds");
        }
        return value;
    }

    private static String token(String value, String label) {
        if (value == null || !TOKEN.matcher(value).matches()) throw failure(label + "_token");
        return value;
    }

    private static String itemToken(String value, String label) {
        if (value == null || !value.matches("minecraft:[a-z0-9_]+")) {
            throw failure(label + "_item");
        }
        return value;
    }

    private static String variant(String value, String label) {
        if (value == null || !value.matches("[a-z0-9_]{1,32}")) {
            throw failure(label + "_variant");
        }
        return value;
    }

    private static String digest(String value, String label) {
        if (value == null || !DIGEST.matcher(value).matches()) throw failure(label + "_digest");
        return value;
    }

    private static int integer(JsonObject object, String field, int min, int max) {
        return integer(object.get(field), min, max, field);
    }

    private static int integer(JsonElement element, int min, int max, String label) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw failure(label + "_int");
        }
        try {
            int value = element.getAsInt();
            if (value < min || value > max) throw failure(label + "_bounds");
            return value;
        } catch (NumberFormatException invalid) {
            throw failure(label + "_int");
        }
    }

    private static boolean bool(JsonObject object, String field) {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw failure(field + "_bool");
        }
        return element.getAsBoolean();
    }

    private static List<String> tokens(JsonElement element, int cap, String label) {
        JsonArray array = array(element, cap, label);
        ArrayList<String> values = new ArrayList<>(array.size());
        for (JsonElement entry : array) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) throw failure(label + "_text");
            values.add(token(entry.getAsString(), label));
        }
        return List.copyOf(values);
    }

    private static List<String> immutableTokens(List<String> values, int cap, String label) {
        if (values == null || values.size() > cap) throw failure(label + "_cap");
        ArrayList<String> copy = new ArrayList<>(values.size());
        for (String value : values) copy.add(token(value, label));
        return List.copyOf(copy);
    }

    private static List<String> immutableText(List<String> values, int cap, String label) {
        if (values == null || values.size() > cap) throw failure(label + "_cap");
        ArrayList<String> copy = new ArrayList<>(values.size());
        for (String value : values) copy.add(bounded(value, label));
        return List.copyOf(copy);
    }

    private static List<Integer> ints(JsonElement element, int cap, String label) {
        JsonArray array = array(element, cap, label);
        ArrayList<Integer> values = new ArrayList<>(array.size());
        for (JsonElement entry : array) values.add(integer(entry, 0, MAX_FOOTPRINT_CELLS - 1, label));
        return List.copyOf(values);
    }

    private static List<Integer> immutableInts(List<Integer> values, int cap, String label) {
        if (values == null || values.size() > cap) throw failure(label + "_cap");
        ArrayList<Integer> copy = new ArrayList<>(values.size());
        for (Integer value : values) {
            if (value == null || value < 0 || value >= MAX_FOOTPRINT_CELLS) throw failure(label + "_value");
            copy.add(value);
        }
        return List.copyOf(copy);
    }

    private static SafetyClassification safety(String value) {
        try {
            return SafetyClassification.valueOf(value);
        } catch (RuntimeException invalid) {
            throw failure("safety_classification");
        }
    }

    private static SecondaryUse secondary(String value) {
        try {
            return SecondaryUse.valueOf(value);
        } catch (RuntimeException invalid) {
            throw failure("secondary_use");
        }
    }

    private static void rejectGenericAdapter(String adapterId) {
        if (isForbiddenAdapterId(adapterId)) throw failure("generic_adapter_id");
    }

    private static PolicyException failure(String reason) {
        return new PolicyException(reason);
    }

    public static final class PolicyException extends IllegalArgumentException {
        public PolicyException(String reason) {
            super(reason);
        }
    }
}
