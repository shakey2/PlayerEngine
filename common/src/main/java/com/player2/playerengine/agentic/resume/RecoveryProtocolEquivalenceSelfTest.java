package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationRequest;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationResult;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepCompileContext;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepContractDraft;
import com.player2.playerengine.agentic.resume.protocol.BoundedItemIdentityAccessImpl;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecipeTransformRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Namespace-equivalence and opaque-semantics fail-closed checks for generic recovery protocols. */
public final class RecoveryProtocolEquivalenceSelfTest {
    private static final long DEADLINE = 9_000_000L;
    private static final long ACTIVE_TICKS = 4_000L;
    private static final CustodyContract CONSUMED = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED,
            false);
    private static final CompilationRequest REQUEST = new CompilationRequest(
            id("operation"), id("execution"), id("completion"), DEADLINE, ACTIVE_TICKS, 8);

    private RecoveryProtocolEquivalenceSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("RecoveryProtocolEquivalenceSelfTest: all checks passed");
    }

    public static void runAll() {
        namespaceVariantsAreCanonicalAndKeyOnlyEquivalent();
        opaqueComponentAndMachineSemanticsFailClosed();
    }

    private static void namespaceVariantsAreCanonicalAndKeyOnlyEquivalent() {
        RecoveryContractCompiler compiler = new RecoveryContractCompiler(
                equivalenceRegistry(), RecoveryProtocolRegistry.standard());
        CompilationResult vanilla = compiler.compile(plan("minecraft", false), REQUEST);
        CompilationResult vanillaPermuted = compiler.compile(plan("minecraft", true), REQUEST);
        CompilationResult modded = compiler.compile(plan("examplemod", false), REQUEST);
        require(vanilla.eligible(),
                "minecraft registry/tag/recipe fixture did not compile: " + vanilla.failures());
        require(vanillaPermuted.eligible(),
                "permuted minecraft fixture did not compile: " + vanillaPermuted.failures());
        require(modded.eligible(),
                "examplemod registry/tag/recipe fixture did not compile: " + modded.failures());

        byte[] vanillaBytes = semanticBytes(vanilla);
        byte[] vanillaPermutedBytes = semanticBytes(vanillaPermuted);
        byte[] moddedBytes = semanticBytes(modded);
        require(Arrays.equals(vanillaBytes, vanillaPermutedBytes),
                "finite tag/recipe fixture did not canonicalize independently of enumeration order");
        require(vanilla.snapshot().semanticPlanHash().equals(
                        vanillaPermuted.snapshot().semanticPlanHash()),
                "equivalent enumeration order changed the semantic plan hash");
        require(!Arrays.equals(vanillaBytes, moddedBytes),
                "raw canonical bytes erased the concrete registry keys");

        byte[] normalizedVanilla = normalizedSemanticBytes(vanilla.snapshot());
        byte[] normalizedModded = normalizedSemanticBytes(modded.snapshot());
        require(Arrays.equals(normalizedVanilla, normalizedModded),
                "minecraft/examplemod fixtures differ outside their registry/tag/recipe keys");
        require(vanilla.snapshot().steps().size() == modded.snapshot().steps().size()
                        && vanilla.snapshot().bindings().size() == modded.snapshot().bindings().size(),
                "namespace substitution changed protocol topology");
    }

    private static void opaqueComponentAndMachineSemanticsFailClosed() {
        BoundedItemIdentityAccessImpl identity =
                new BoundedItemIdentityAccessImpl(Set.of("minecraft:custom_name"));
        expectRejected(() -> identity.identify(
                "minecraft:item", "examplemod:machine_part",
                Map.of("examplemod:opaque_machine_state", "private-state")),
                "unallowlisted opaque component was accepted directly");

        StepRecoveryContractRegistry componentRegistry = StepRecoveryContractRegistry.builder()
                .register("opaque_component_fixture", 1, (wire, context) -> {
                    identity.identify("minecraft:item", wire.args().get("resource"),
                            Map.of("examplemod:opaque_machine_state", "private-state"));
                    return new StepContractDraft(emptyContract(context), List.of());
                }).freeze();
        CompilationResult component = new RecoveryContractCompiler(
                componentRegistry, RecoveryProtocolRegistry.standard()).compile(
                new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "opaque component",
                        List.of(new AgenticStepSpec(
                                "opaque_component", "opaque_component_fixture",
                                Map.of("resource", "examplemod:machine_part"), null)), null),
                REQUEST);
        require(!component.eligible() && component.failures().stream().anyMatch(failure ->
                        failure.code() == RecoveryContractCompiler.FailureCode.FACTORY_REJECTED),
                "opaque component semantics did not fail closed through compilation");

        StepRecoveryContractRegistry machineRegistry = StepRecoveryContractRegistry.builder()
                .register("opaque_machine_fixture", 1, (wire, context) -> {
                    ResourceEffect output = new ResourceEffect(
                            context.effectId("machine_output"), context.batchGroupId("machine_batch"),
                            new ResourceSelector.Exact(ResourceKey.simple(
                                    "minecraft:item", "examplemod:machine_output")),
                            new YieldContract.FixedBatch(1L), 1L,
                            "examplemod:opaque_machine_protocol");
                    return new StepContractDraft(new StepRecoveryContract(
                            context.stepId(), context.order(), context.stepKind(), context.codecVersion(),
                            Map.of(), List.of(), List.of(output), List.of(), ReplayClass.IDEMPOTENT,
                            RetryContract.none(), RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID,
                            RecoveryProtocolRegistry.LIVE_RECONCILER_ID), List.of());
                }).freeze();
        CompilationResult machine = new RecoveryContractCompiler(
                machineRegistry, RecoveryProtocolRegistry.standard()).compile(
                new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "opaque machine",
                        List.of(new AgenticStepSpec(
                                "opaque_machine", "opaque_machine_fixture", Map.of(), null)), null),
                REQUEST);
        require(!machine.eligible() && machine.failures().stream().anyMatch(failure ->
                        failure.code() == RecoveryContractCompiler.FailureCode.CONTRACT_INVALID),
                "unregistered opaque machine protocol semantics did not fail closed");
    }

    private static StepRecoveryContractRegistry equivalenceRegistry() {
        return StepRecoveryContractRegistry.builder()
                .register("protocol_fixture", 1, (wire, context) -> protocolDraft(wire, context))
                .freeze();
    }

    private static StepContractDraft protocolDraft(
            AgenticStepSpec wire,
            StepCompileContext context
    ) {
        String namespace = wire.args().get("namespace");
        if (!"minecraft".equals(namespace) && !"examplemod".equals(namespace)) {
            throw new IllegalArgumentException("unsupported fixture namespace");
        }
        ResourceKey oak = ResourceKey.simple("minecraft:item", namespace + ":oak_log");
        ResourceKey spruce = ResourceKey.simple("minecraft:item", namespace + ":spruce_log");
        List<ResourceKey> tagMembers = new ArrayList<>(List.of(oak, spruce));
        if (Boolean.parseBoolean(wire.args().getOrDefault("reverse", "false"))) {
            java.util.Collections.reverse(tagMembers);
        }
        ResourceSelector.Tag logs = new ResourceSelector.Tag(
                "minecraft:item", namespace + ":logs", tagMembers, 7L,
                sha256(namespace + ":oak_log|" + namespace + ":spruce_log"));
        ResourceKey recipe = ResourceKey.simple(
                "minecraft:recipe", namespace + ":logs_to_planks");
        ResourceKey planks = ResourceKey.simple(
                "minecraft:item", namespace + ":planks");
        ResourceClaim input = new ResourceClaim(
                context.claimId("logs"), logs, 2L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
        ResourceEffect output = new ResourceEffect(
                context.effectId("planks"), context.batchGroupId("recipe"),
                new ResourceSelector.Exact(planks), new YieldContract.FixedBatch(4L), 2L,
                RecipeTransformRecoveryProtocol.ID);
        Map<String, TypedValue> args = new LinkedHashMap<>();
        args.put("recipe", new TypedValue.ResourceValue(recipe));
        args.put("tag_members", new TypedValue.ResourceListValue(tagMembers));
        args.put("result", new TypedValue.ResourceValue(planks));
        StepRecoveryContract contract = new StepRecoveryContract(
                context.stepId(), context.order(), context.stepKind(), context.codecVersion(),
                args, List.of(input), List.of(output), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID,
                RecoveryProtocolRegistry.LIVE_RECONCILER_ID);
        ResourceBinding binding = new ResourceBinding(
                context.bindingId("initial_logs"),
                new SupplySource.RecoveryProvider(RecoveryProtocolRegistry.INITIAL_STOCK_PROVIDER_ID),
                context.stepId(), input.demandId(), new ResourceSelector.Exact(oak), 2L,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
        return new StepContractDraft(contract, List.of(binding));
    }

    private static AgenticPlan plan(String namespace, boolean reverse) {
        return new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "namespace-equivalence fixture",
                List.of(new AgenticStepSpec(
                        "transform", "protocol_fixture",
                        Map.of("namespace", namespace, "reverse", Boolean.toString(reverse)),
                        "model prose is intentionally excluded")),
                null);
    }

    private static StepRecoveryContract emptyContract(StepCompileContext context) {
        return new StepRecoveryContract(
                context.stepId(), context.order(), context.stepKind(), context.codecVersion(),
                Map.of(), List.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID,
                RecoveryProtocolRegistry.LIVE_RECONCILER_ID);
    }

    private static byte[] semanticBytes(CompilationResult result) {
        return CanonicalSemanticHasher.encodeSemantic(
                result.snapshot().steps(), result.snapshot().bindings());
    }

    private static byte[] normalizedSemanticBytes(DurableChainSnapshot snapshot) {
        List<StepRecoveryContract> steps = snapshot.steps().stream()
                .map(RecoveryProtocolEquivalenceSelfTest::normalizeStep).toList();
        List<ResourceBinding> bindings = snapshot.bindings().stream()
                .map(RecoveryProtocolEquivalenceSelfTest::normalizeBinding).toList();
        return CanonicalSemanticHasher.encodeSemantic(steps, bindings);
    }

    private static StepRecoveryContract normalizeStep(StepRecoveryContract step) {
        Map<String, TypedValue> args = new LinkedHashMap<>();
        step.canonicalArgs().forEach((key, value) -> args.put(key, normalizeValue(value)));
        List<ResourceClaim> inputs = step.inputs().stream()
                .map(RecoveryProtocolEquivalenceSelfTest::normalizeClaim).toList();
        List<ResourceEffect> outputs = step.outputs().stream()
                .map(RecoveryProtocolEquivalenceSelfTest::normalizeEffect).toList();
        require(step.worldEffects().isEmpty(), "equivalence fixture unexpectedly gained world effects");
        return new StepRecoveryContract(
                step.stepId(), step.order(), step.kind(), step.codecVersion(), args, inputs, outputs,
                List.of(), step.replayClass(), step.retry(), step.checkpointCodecId(), step.reconcilerId());
    }

    private static ResourceClaim normalizeClaim(ResourceClaim claim) {
        return new ResourceClaim(
                claim.demandId(), normalizeSelector(claim.selector()), claim.requiredUnits(),
                claim.kind(), claim.custody());
    }

    private static ResourceEffect normalizeEffect(ResourceEffect effect) {
        return new ResourceEffect(
                effect.effectId(), effect.batchGroupId(), normalizeSelector(effect.selector()),
                effect.yield(), effect.maxActionExecutions(), effect.liveVerifierId());
    }

    private static ResourceBinding normalizeBinding(ResourceBinding binding) {
        return new ResourceBinding(
                binding.bindingId(), normalizeSource(binding.source()), binding.consumerStepId(),
                binding.consumerDemandId(), normalizeSelector(binding.compatibleSelector()),
                binding.maxAssignableUnits(), binding.kind());
    }

    private static SupplySource normalizeSource(SupplySource source) {
        if (source instanceof SupplySource.StepOutput step) return step;
        if (source instanceof SupplySource.RecoveryProvider provider) {
            return new SupplySource.RecoveryProvider(normalizeNamespacedId(provider.providerId()));
        }
        if (source instanceof SupplySource.InitialStock initial) {
            return new SupplySource.InitialStock(
                    initial.sourceToken(), initial.custody(),
                    normalizeNamespacedId(initial.recoveryProviderId()));
        }
        if (source instanceof SupplySource.ReusablePresence reusable) return reusable;
        throw new IllegalArgumentException("unknown supply source");
    }

    private static TypedValue normalizeValue(TypedValue value) {
        if (value instanceof TypedValue.ResourceValue resource) {
            return new TypedValue.ResourceValue(normalizeKey(resource.value()));
        }
        if (value instanceof TypedValue.ResourceListValue resources) {
            return new TypedValue.ResourceListValue(
                    resources.values().stream().map(RecoveryProtocolEquivalenceSelfTest::normalizeKey).toList());
        }
        if (value instanceof TypedValue.CoordinateValue coordinate) {
            return new TypedValue.CoordinateValue(
                    normalizeNamespacedId(coordinate.dimensionId()),
                    coordinate.x(), coordinate.y(), coordinate.z());
        }
        return value;
    }

    private static ResourceSelector normalizeSelector(ResourceSelector selector) {
        if (selector instanceof ResourceSelector.Exact exact) {
            return new ResourceSelector.Exact(normalizeKey(exact.key()));
        }
        if (selector instanceof ResourceSelector.Finite finite) {
            return new ResourceSelector.Finite(
                    finite.species().stream().map(RecoveryProtocolEquivalenceSelfTest::normalizeKey).toList());
        }
        ResourceSelector.Tag tag = (ResourceSelector.Tag) selector;
        List<ResourceKey> species = tag.species().stream()
                .map(RecoveryProtocolEquivalenceSelfTest::normalizeKey).toList();
        return new ResourceSelector.Tag(
                tag.registryId(), normalizeNamespacedId(tag.tagId()), species,
                tag.resourceReloadEpoch(), sha256(species.toString()));
    }

    private static ResourceKey normalizeKey(ResourceKey key) {
        require(key.componentFingerprint().equals(ComponentFingerprint.empty()),
                "equivalence fixture unexpectedly gained component semantics");
        return ResourceKey.simple(key.registryId(), normalizeNamespacedId(key.resourceId()));
    }

    private static String normalizeNamespacedId(String value) {
        int separator = value.indexOf(':');
        require(separator > 0 && separator < value.length() - 1, "invalid fixture namespaced ID");
        return "fixture:" + value.substring(separator + 1);
    }

    private static UUID id(String token) {
        return RecoveryIds.semanticId("playerengine:protocol_equivalence", token);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte item : digest) hex.append(String.format("%02x", item & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void expectRejected(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
