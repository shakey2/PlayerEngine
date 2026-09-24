package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationRequest;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationResult;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Pure adoption-gate checks for the initial real-step recovery contract cohort. */
public final class PilotRecoveryStepContractsSelfTest {

    private static final String RECIPE_HASH = "1".repeat(64);
    private static final String FARM_BEFORE = "2".repeat(64);
    private static final String FARM_AFTER = "3".repeat(64);

    private PilotRecoveryStepContractsSelfTest() {}

    public static void runAll() {
        materialPilotCompilesWithLiveProducerBinding();
        gatherRequiresFiniteFilters();
        farmRequiresFrozenCenter();
        unknownArgumentsFailClosed();
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void materialPilotCompilesWithLiveProducerBinding() {
        CompilationResult result = compiler().compile(
                new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "pilot", List.of(
                        new AgenticStepSpec("mine_logs", AgenticSchemas.STEP_MINE_BLOCK,
                                Map.of("blockId", "minecraft:oak_log", "maxBlocks", "4",
                                        "radius", "8", "timeoutSeconds", "120"), "discarded"),
                        new AgenticStepSpec("smelt_logs", AgenticSchemas.STEP_SMELT_ITEMS,
                                Map.of("item", "minecraft:oak_log", "count", "4",
                                        "kind", "smelting"), "discarded")), null), request());
        check(result.eligible(), "material pilot should be durable eligible: " + result.failures());
        check(result.snapshot().steps().size() == 2, "complete plan snapshot missing steps");
        check(result.snapshot().bindings().size() == 2,
                "input and fuel lineage bindings must both be frozen");
        check(result.snapshot().bindings().stream().anyMatch(binding -> binding.kind()
                        == ResourceBinding.BindingKind.LIVE_OBSERVED),
                "live-target mine output must not invent fixed capacity");
        ResourceEffect mineOutput = result.snapshot().steps().get(0).outputs().get(0);
        check(mineOutput.yield() instanceof YieldContract.BoundedLiveTarget,
                "mine output must be live-target verified");
        ResourceClaim smeltInput = result.snapshot().steps().get(1).inputs().get(0);
        check(smeltInput.requiredUnits() == 4L, "smelt desired claim lost requested count");
        ResourceClaim fuel = result.snapshot().steps().get(1).inputs().get(1);
        check(fuel.requiredUnits() == 1L, "four vanilla smelts require one coal/charcoal unit");
        check(fuel.selector().species().stream().map(ResourceKey::resourceId).toList()
                        .equals(List.of("minecraft:coal")),
                "durable fuel claim must freeze the supported concrete fuel");
    }

    private static void gatherRequiresFiniteFilters() {
        CompilationResult missing = compiler().compile(new AgenticPlan(1, "gather", List.of(
                new AgenticStepSpec("gather", AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                        Map.of("maxItems", "4"), null)), null), request());
        check(!missing.eligible(), "unbounded gather selector admitted");
        CompilationResult finite = compiler().compile(new AgenticPlan(1, "gather", List.of(
                new AgenticStepSpec("gather", AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                        Map.of("maxItems", "4", "itemFilters", "minecraft:oak_log,examplemod:bark"),
                        null)), null), request());
        check(finite.eligible(), "finite namespace-neutral gather selector rejected");
    }

    private static void farmRequiresFrozenCenter() {
        CompilationResult implicit = compiler().compile(new AgenticPlan(1, "farm", List.of(
                new AgenticStepSpec("farm", AgenticSchemas.STEP_SETUP_FARM, Map.of(), null)), null),
                request());
        check(!implicit.eligible(), "implicit farm destination admitted into durable contract");
        CompilationResult fixed = compiler().compile(new AgenticPlan(1, "farm", List.of(
                new AgenticStepSpec("farm", AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("x", "10", "y", "64", "z", "-2"), null)), null), request());
        check(fixed.eligible(), "frozen farm destination rejected");
        check(fixed.snapshot().steps().get(0).worldEffects().size() == 1,
                "farm verifier contract missing");
        CompilationResult cane = compiler().compile(new AgenticPlan(1, "cane", List.of(
                new AgenticStepSpec("cane", AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("kind", "sugar_cane", "x", "10", "y", "64", "z", "-2"), null)), null),
                request());
        check(cane.eligible()
                        && "sugar_cane".equals(((TypedValue.TokenValue) cane.snapshot().steps().get(0)
                                .canonicalArgs().get("kind")).value()),
                "frozen cane source and kind rejected");
        CompilationResult partialCane = compiler().compile(new AgenticPlan(1, "cane", List.of(
                new AgenticStepSpec("cane", AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("kind", "sugar_cane", "x", "10", "y", "64"), null)), null),
                request());
        check(!partialCane.eligible(), "partial cane source admitted into durable contract");
        CompilationResult unknownKind = compiler().compile(new AgenticPlan(1, "farm", List.of(
                new AgenticStepSpec("farm", AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("kind", "ordinary", "x", "10", "y", "64", "z", "-2"), null)), null),
                request());
        check(!unknownKind.eligible(), "explicit unknown farm kind admitted");


    }

    private static void unknownArgumentsFailClosed() {
        CompilationResult result = compiler().compile(new AgenticPlan(1, "mine", List.of(
                new AgenticStepSpec("mine", AgenticSchemas.STEP_MINE_BLOCK,
                        Map.of("blockId", "minecraft:oak_log", "arbitrary", "payload"), null)), null),
                request());
        check(!result.eligible(), "unknown raw argument entered durable snapshot");
    }

    private static RecoveryContractCompiler compiler() {
        FixtureEnvironment environment = new FixtureEnvironment();
        return new RecoveryContractCompiler(
                PilotRecoveryStepContracts.create(environment), RecoveryProtocolRegistry.standard());
    }

    private static CompilationRequest request() {
        return CompilationRequest.create(System.currentTimeMillis() + 60_000L, 1_200L, 64);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class FixtureEnvironment implements RecoveryStepContractEnvironment {
        @Override
        public Optional<ResourceSelector> itemSelector(String resourceToken) {
            return key(resourceToken).map(key -> new ResourceSelector.Exact(key));
        }

        @Override
        public Optional<HarvestContract> harvest(String blockToken, long maximumTargetUnits) {
            return itemSelector(blockToken).map(HarvestContract::new);
        }

        @Override
        public Optional<CookingContract> cooking(String inputToken, String requestedKind) {
            if (!"minecraft:oak_log".equals(inputToken)) {
                return Optional.empty();
            }
            return Optional.of(new CookingContract(
                    "minecraft:charcoal",
                    "minecraft:smelting",
                    itemSelector(inputToken).orElseThrow(),
                    1L,
                    itemSelector("minecraft:charcoal").orElseThrow(),
                    1L,
                    200L,
                    0L,
                    RECIPE_HASH));
        }

        @Override
        public Optional<ResourceSelector> finiteItems(List<String> resourceTokens) {
            List<ResourceKey> keys = new ArrayList<>();
            for (String token : resourceTokens) {
                Optional<ResourceKey> key = key(token);
                if (key.isEmpty()) return Optional.empty();
                keys.add(key.get());
            }
            if (keys.size() == 1) {
                return Optional.of(new ResourceSelector.Exact(keys.get(0)));
            }
            return Optional.of(new ResourceSelector.Finite(keys));
        }

        @Override
        public Optional<FarmContract> farm(TypedValue.CoordinateValue center) {
            return Optional.of(new FarmContract(FARM_BEFORE, FARM_AFTER));
        }

        @Override
        public String dimensionId() {
            return "minecraft:overworld";
        }

        private Optional<ResourceKey> key(String token) {
            if (token == null || token.isBlank()) return Optional.empty();
            String id = token.toLowerCase(Locale.ROOT);
            if (!id.contains(":")) id = "minecraft:" + id;
            try {
                return Optional.of(ResourceKey.simple("minecraft:item", id));
            } catch (IllegalArgumentException invalid) {
                return Optional.empty();
            }
        }
    }
}
