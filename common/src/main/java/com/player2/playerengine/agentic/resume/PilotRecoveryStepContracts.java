package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryStepContractEnvironment.CookingContract;
import com.player2.playerengine.agentic.resume.RecoveryStepContractEnvironment.FarmContract;
import com.player2.playerengine.agentic.resume.RecoveryStepContractEnvironment.HarvestContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepCompileContext;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepContractDraft;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepIdentity;
import com.player2.playerengine.agentic.resume.protocol.BlockHarvestRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.BlockStateEffectRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.ItemPickupRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecipeTransformRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Closed recovery-contract factories for the initial material/gather/farm pilot cohort. */
public final class PilotRecoveryStepContracts {

    private static final RetryContract RECOVERY_RETRY = new RetryContract(3, 2, 20L, 200L);
    private static final CustodyContract OWNER_CONSUMED = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED,
            false);
    private static final CustodyContract INITIAL_CONSUMED = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.EXTERNAL_INITIAL_STOCK,
            CustodyContract.Ownership.CONSUMED,
            false);

    private PilotRecoveryStepContracts() {}

    public static StepRecoveryContractRegistry create(RecoveryStepContractEnvironment environment) {
        Objects.requireNonNull(environment, "environment");
        return StepRecoveryContractRegistry.builder()
                .register(AgenticSchemas.STEP_MINE_BLOCK, 2,
                        (step, context) -> compileMine(step, context, environment))
                .register(AgenticSchemas.STEP_SMELT_ITEMS, 1,
                        (step, context) -> compileSmelt(step, context, environment))
                .register(AgenticSchemas.STEP_GATHER_LOOSE_ITEMS, 1,
                        (step, context) -> compileGather(step, context, environment))
                .register(AgenticSchemas.STEP_SETUP_FARM, 1,
                        (step, context) -> compileFarm(step, context, environment))
                .freeze();
    }

    private static StepContractDraft compileMine(
            AgenticStepSpec step,
            StepCompileContext context,
            RecoveryStepContractEnvironment environment
    ) {
        Map<String, String> args = normalizedArgs(step);
        requireOnly(args, Set.of("blockid", "block", "maxblocks", "radius", "timeoutseconds",
                "toolacquiremaxcontainers", "toolacquireclimbbudget"));
        String block = first(args, "blockid", "block")
                .orElseThrow(() -> new IllegalArgumentException("mine block missing"));
        long maxBlocks = boundedLong(args, "maxblocks", 16L, 1L, RecoverySchema.MAX_RECOVERY_ACTIONS);
        HarvestContract harvest = environment.harvest(block, maxBlocks)
                .orElseThrow(() -> new IllegalArgumentException("unsupported harvest contract"));
        YieldContract.BoundedLiveTarget yield = new YieldContract.BoundedLiveTarget(
                maxBlocks,
                3,
                Math.toIntExact(maxBlocks),
                new YieldContract.MinProgressPolicy(1L, 2));
        ResourceEffect output = new ResourceEffect(
                context.effectId("harvested_items"),
                context.batchGroupId("harvest_attempt"),
                harvest.observedItems(),
                yield,
                maxBlocks,
                BlockHarvestRecoveryProtocol.ID);
        Map<String, TypedValue> canonical = new LinkedHashMap<>();
        canonical.put("block", new TypedValue.TokenValue(block));
        canonical.put("max_blocks", new TypedValue.CountValue(maxBlocks));
        canonical.put("path_material_policy", new TypedValue.TokenValue("soft_support_v1"));
        canonical.put("path_material_mutation_limit",
                new TypedValue.CountValue(MineBlockRecoveryAdapter.MAX_PATH_MATERIAL_MUTATIONS));
        copyDecimal(args, canonical, "radius", "radius",
                Double.toString(com.player2.playerengine.tasks.agentic.MineBlockParams.DEFAULT_RADIUS));
        copyDecimal(args, canonical, "timeoutseconds", "timeout_seconds", "120.0");
        return draft(context, canonical, List.of(), List.of(output), List.of(),
                ReplayClass.RECEIPT_GUARDED, List.of());
    }

    private static StepContractDraft compileSmelt(
            AgenticStepSpec step,
            StepCompileContext context,
            RecoveryStepContractEnvironment environment
    ) {
        Map<String, String> args = normalizedArgs(step);
        requireOnly(args, Set.of("item", "count", "kind"));
        String item = Optional.ofNullable(args.get("item"))
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalArgumentException("smelt item missing"));
        long requestedUnits = boundedLong(
                args, "count", 1L, 1L, RecoverySchema.MAX_RESOURCE_UNITS);
        String kind = Optional.ofNullable(args.get("kind"))
                .filter(value -> !value.isBlank())
                .orElse("any");
        CookingContract recipe = environment.cooking(item, kind)
                .orElseThrow(() -> new IllegalArgumentException("unsupported cooking recipe"));
        if (!recipe.input().isConcrete() || !recipe.output().isConcrete()) {
            throw new IllegalArgumentException("pilot cooking recipe must be concrete");
        }
        long batches = ceilDiv(requestedUnits, recipe.inputUnitsPerBatch());
        if (batches > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("cooking recovery batch cap exceeded");
        }
        ResourceClaim input = new ResourceClaim(
                context.claimId("cooking_input"),
                recipe.input(),
                requestedUnits,
                ResourceClaim.ClaimKind.CONSUMPTIVE,
                OWNER_CONSUMED);
        long totalCookTicks = Math.multiplyExact(requestedUnits, recipe.cookTicksPerItem());
        long fuelUnits = ceilDiv(totalCookTicks, 1_600L);
        ResourceSelector fuelSelector = new ResourceSelector.Exact(
                ResourceKey.simple("minecraft:item", "minecraft:coal"));
        ResourceClaim fuel = new ResourceClaim(
                context.claimId("cooking_fuel"),
                fuelSelector,
                fuelUnits,
                ResourceClaim.ClaimKind.CONSUMPTIVE,
                OWNER_CONSUMED);
        ResourceEffect output = new ResourceEffect(
                context.effectId("cooking_output"),
                context.batchGroupId("cooking_batch"),
                recipe.output(),
                new YieldContract.FixedBatch(recipe.outputUnitsPerBatch()),
                batches,
                RecipeTransformRecoveryProtocol.ID);
        ResourceBinding binding = bindInput(context, input, recipe.input(), requestedUnits);
        ResourceBinding fuelBinding = bindInitial(
                context, fuel, fuelSelector, fuelUnits, "cooking_fuel_initial");
        Map<String, TypedValue> canonical = new LinkedHashMap<>();
        canonical.put("input", new TypedValue.ResourceValue(recipe.input().species().get(0)));
        canonical.put("requested_units", new TypedValue.CountValue(requestedUnits));
        canonical.put("kind", new TypedValue.TokenValue(kind));
        canonical.put("recipe", new TypedValue.TokenValue(recipe.recipeId()));
        canonical.put("recipe_type", new TypedValue.TokenValue(recipe.recipeTypeId()));
        canonical.put("reload_epoch", new TypedValue.CountValue(recipe.resourceReloadEpoch()));
        canonical.put("recipe_fingerprint", new TypedValue.DigestValue(
                "sha256", recipe.semanticFingerprint()));
        canonical.put("cook_ticks", new TypedValue.CountValue(recipe.cookTicksPerItem()));
        canonical.put("fuel_units", new TypedValue.CountValue(fuelUnits));
        return draft(context, canonical, List.of(input, fuel), List.of(output), List.of(),
                ReplayClass.RECEIPT_GUARDED, List.of(binding, fuelBinding));
    }

    private static ResourceBinding bindInput(
            StepCompileContext context,
            ResourceClaim claim,
            ResourceSelector selector,
            long requestedUnits
    ) {
        StepIdentity producer = null;
        for (StepIdentity candidate : context.planSteps()) {
            if (candidate.order() >= context.order()) {
                break;
            }
            if (AgenticSchemas.STEP_MINE_BLOCK.equals(candidate.stepKind())) {
                producer = candidate;
            }
        }
        if (producer != null) {
            StepCompileContext producerContext = new StepCompileContext(
                    producer.stepId(), producer.stepKind(), producer.order(), 1, context.planSteps());
            return new ResourceBinding(
                    context.bindingId("cooking_input_binding"),
                    new SupplySource.StepOutput(
                            producer.stepId(), producerContext.effectId("harvested_items")),
                    context.stepId(),
                    claim.demandId(),
                    selector,
                    0L,
                    ResourceBinding.BindingKind.LIVE_OBSERVED);
        }
        return new ResourceBinding(
                context.bindingId("cooking_input_initial"),
                new SupplySource.InitialStock(
                        "accepted_initial_stock",
                        INITIAL_CONSUMED,
                        RecoveryProtocolRegistry.INITIAL_STOCK_PROVIDER_ID),
                context.stepId(),
                claim.demandId(),
                selector,
                requestedUnits,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
    }

    private static ResourceBinding bindInitial(
            StepCompileContext context,
            ResourceClaim claim,
            ResourceSelector selector,
            long units,
            String bindingToken
    ) {
        return new ResourceBinding(
                context.bindingId(bindingToken),
                new SupplySource.InitialStock(
                        "accepted_initial_stock",
                        INITIAL_CONSUMED,
                        RecoveryProtocolRegistry.INITIAL_STOCK_PROVIDER_ID),
                context.stepId(),
                claim.demandId(),
                selector,
                units,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
    }

    private static StepContractDraft compileGather(
            AgenticStepSpec step,
            StepCompileContext context,
            RecoveryStepContractEnvironment environment
    ) {
        Map<String, String> args = normalizedArgs(step);
        requireOnly(args, Set.of("radius", "maxitems", "maxstacks", "settleseconds",
                "timeoutseconds", "freeinventoryiffull", "itemfilters"));
        List<String> filters = commaTokens(args.get("itemfilters"));
        if (filters.isEmpty()) {
            throw new IllegalArgumentException("unbounded gather filter is not durable");
        }
        ResourceSelector selector = environment.finiteItems(filters)
                .orElseThrow(() -> new IllegalArgumentException("unsupported gather selector"));
        long maxItems = boundedLong(
                args, "maxitems", 64L, 1L, RecoverySchema.MAX_RECOVERY_ACTIONS);
        ResourceEffect output = new ResourceEffect(
                context.effectId("picked_up_items"),
                context.batchGroupId("pickup_attempt"),
                selector,
                new YieldContract.BoundedLiveTarget(
                        maxItems,
                        3,
                        Math.toIntExact(maxItems),
                        new YieldContract.MinProgressPolicy(1L, 2)),
                maxItems,
                ItemPickupRecoveryProtocol.ID);
        Map<String, TypedValue> canonical = new LinkedHashMap<>();
        canonical.put("filters", new TypedValue.ResourceListValue(selector.species()));
        canonical.put("max_items", new TypedValue.CountValue(maxItems));
        copyDecimal(args, canonical, "radius", "radius", "16.0");
        copyDecimal(args, canonical, "timeoutseconds", "timeout_seconds", "120.0");
        return draft(context, canonical, List.of(), List.of(output), List.of(),
                ReplayClass.RECEIPT_GUARDED, List.of());
    }

    private static StepContractDraft compileFarm(
            AgenticStepSpec step,
            StepCompileContext context,
            RecoveryStepContractEnvironment environment
    ) {
        Map<String, String> args = normalizedArgs(step);
        requireOnly(args, Set.of("kind", "x", "y", "z"));
        String kind = args.getOrDefault("kind", "ordinary");
        if (args.containsKey("kind") && !kind.equals("sugar_cane")) {
            throw new IllegalArgumentException("unsupported farm kind");
        }
        if (!args.keySet().containsAll(Set.of("x", "y", "z")) || args.size() != (args.containsKey("kind") ? 4 : 3)) {
            throw new IllegalArgumentException("durable farm setup requires a frozen center");
        }
        TypedValue.CoordinateValue center = new TypedValue.CoordinateValue(
                environment.dimensionId(),
                Math.toIntExact(boundedLong(args, "x", 0L, Integer.MIN_VALUE, Integer.MAX_VALUE)),
                Math.toIntExact(boundedLong(args, "y", 0L, Integer.MIN_VALUE, Integer.MAX_VALUE)),
                Math.toIntExact(boundedLong(args, "z", 0L, Integer.MIN_VALUE, Integer.MAX_VALUE)));
        FarmContract farm = environment.farm(center)
                .orElseThrow(() -> new IllegalArgumentException("unsupported farm verifier"));
        WorldEffectContract effect = new WorldEffectContract(
                context.worldEffectId("farm_plot"),
                BlockStateEffectRecoveryProtocol.ID,
                center,
                farm.beforeFingerprint(),
                farm.afterFingerprint(),
                1,
                ReplayClass.RECEIPT_GUARDED,
                BlockStateEffectRecoveryProtocol.ID);
        return draft(context, Map.of("center", center, "kind", new TypedValue.TokenValue(kind)), List.of(), List.of(), List.of(effect),
                ReplayClass.RECEIPT_GUARDED, List.of());
    }

    private static StepContractDraft draft(
            StepCompileContext context,
            Map<String, TypedValue> args,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs,
            List<WorldEffectContract> worldEffects,
            ReplayClass replayClass,
            List<ResourceBinding> bindings
    ) {
        return new StepContractDraft(new StepRecoveryContract(
                context.stepId(),
                context.order(),
                context.stepKind(),
                context.codecVersion(),
                args,
                inputs,
                outputs,
                worldEffects,
                replayClass,
                RECOVERY_RETRY,
                RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID,
                RecoveryProtocolRegistry.LIVE_RECONCILER_ID), bindings);
    }

    private static Map<String, String> normalizedArgs(AgenticStepSpec step) {
        Map<String, String> result = new LinkedHashMap<>();
        if (step.args() == null) {
            return result;
        }
        for (Map.Entry<String, String> entry : step.args().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                throw new IllegalArgumentException("null durable argument");
            }
            String key = entry.getKey().trim().toLowerCase(Locale.ROOT).replace("_", "");
            if (key.isBlank() || result.putIfAbsent(key, entry.getValue().trim()) != null) {
                throw new IllegalArgumentException("invalid or duplicate durable argument");
            }
        }
        return result;
    }

    private static void requireOnly(Map<String, String> args, Set<String> allowed) {
        Set<String> unknown = new HashSet<>(args.keySet());
        unknown.removeAll(allowed);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("unknown durable argument");
        }
    }

    private static Optional<String> first(Map<String, String> args, String... keys) {
        for (String key : keys) {
            String value = args.get(key);
            if (value != null && !value.isBlank()) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    private static long boundedLong(
            Map<String, String> args,
            String key,
            long fallback,
            long minimum,
            long maximum
    ) {
        String raw = args.get(key);
        long value = raw == null || raw.isBlank() ? fallback : Long.parseLong(raw);
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException("numeric durable argument out of bounds");
        }
        return value;
    }

    private static void copyDecimal(
            Map<String, String> args,
            Map<String, TypedValue> canonical,
            String source,
            String target,
            String fallback
    ) {
        String raw = Optional.ofNullable(args.get(source)).filter(value -> !value.isBlank()).orElse(fallback);
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException("decimal durable argument invalid");
        }
        canonical.put(target, new TypedValue.TokenValue(Double.toString(value)));
    }

    private static List<String> commaTokens(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String part : raw.split(",")) {
            String value = part.trim().toLowerCase(Locale.ROOT);
            if (!value.isBlank() && !values.contains(value)) {
                values.add(value);
            }
        }
        if (values.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("gather selector too large");
        }
        return List.copyOf(values);
    }

    private static long ceilDiv(long numerator, long denominator) {
        return Math.addExact(numerator, denominator - 1L) / denominator;
    }
}
