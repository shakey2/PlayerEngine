package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationRequest;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationResult;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepCompileContext;
import com.player2.playerengine.agentic.resume.StepRecoveryContractRegistry.StepContractDraft;
import com.player2.playerengine.agentic.resume.protocol.BlockHarvestRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.BoundedItemIdentityAccessImpl;
import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecipeTransformRecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Detached executable assertions for the R1 contract/compiler/simulator foundation. */
public final class RecoveryContractSelfTest {

    private static final String ZERO_HASH = "0".repeat(64);
    private static final ResourceKey WOOD = ResourceKey.simple("minecraft:item", "minecraft:oak_log");
    private static final ResourceKey BARK = ResourceKey.simple("minecraft:item", "examplemod:bark");
    private static final ResourceKey WRENCH = ResourceKey.simple("minecraft:item", "examplemod:wrench");
    private static final ResourceKey APPLE = ResourceKey.simple("minecraft:item", "minecraft:apple");
    private static final RecoveryProtocolRegistry PROTOCOLS = RecoveryProtocolRegistry.standard();
    private static final CustodyContract CONSUMED_INVENTORY = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED,
            false);
    private static final CustodyContract PRESENCE_INVENTORY = new CustodyContract(
            InventoryCustodyRecoveryProtocol.ID,
            CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.PRESENCE,
            true);

    private RecoveryContractSelfTest() {}

    public static void main(String[] args) {
        runAll();
    }

    public static void runAll() {
        canonicalHashAndOrderingAreStable();
        duplicateAndBlankIdsFailClosed();
        cyclesAndForwardBindingsFailClosed();
        unknownCodecsFailClosed();
        exactBoundsAndOpaqueIdentityFailClosed();
        overflowAndInfeasibleFlowFailClosed();
        ambiguousSelectorsAndUnsupportedReplayFailClosed();
        fixedMultiOutputBatchesConserveMass();
        liveTargetPresenceAndProviderAreExplicit();
        receiptAmbiguityFailsClosed();
        namespaceNeutralProtocolsAcceptModdedKeys();
        standaloneOneStepPlanRemainsRepresentable();
    }

    private static void canonicalHashAndOrderingAreStable() {
        RecoveryContractCompiler compiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.IDEMPOTENT, false, 4L, 4L, 2L, 4L), PROTOCOLS);
        AgenticPlan firstPlan = plan(
                step("producer", "fake_producer", Map.of("ignored_model_field", "alpha"), "first rationale"),
                step("consumer", "fake_consumer", Map.of(), "second rationale"));
        AgenticPlan changedProse = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "different model goal prose",
                List.of(
                        step("producer", "fake_producer", Map.of("ignored_model_field", "beta"), "changed"),
                        step("consumer", "fake_consumer", Map.of(), "changed")),
                "different planner note");
        CompilationResult first = compile(compiler, firstPlan);
        CompilationResult second = compile(compiler, changedProse);
        check(first.eligible() && second.eligible(), "canonical fixture must compile");
        check(first.snapshot().semanticPlanHash().equals(second.snapshot().semanticPlanHash()),
                "model prose/raw ignored fields changed semantic hash");
        byte[] firstBytes = CanonicalSemanticHasher.encodeSemantic(
                first.snapshot().steps(), first.snapshot().bindings());
        byte[] secondBytes = CanonicalSemanticHasher.encodeSemantic(
                second.snapshot().steps(), second.snapshot().bindings());
        check(java.util.Arrays.equals(firstBytes, secondBytes), "canonical semantic bytes changed");
        check(first.snapshot().steps().get(0).stepId().equals("producer"), "step order not canonical");
    }

    private static void duplicateAndBlankIdsFailClosed() {
        RecoveryContractCompiler compiler = new RecoveryContractCompiler(emptyRegistry("noop"), PROTOCOLS);
        CompilationResult duplicate = compile(compiler, plan(
                step("same", "noop", Map.of(), null),
                step("same", "noop", Map.of(), null)));
        check(!duplicate.eligible() && hasFailure(duplicate, "duplicate_step"), "duplicate IDs admitted");
        CompilationResult blank = compile(compiler, plan(step(" ", "noop", Map.of(), null)));
        check(!blank.eligible(), "blank ID admitted");
    }

    private static void cyclesAndForwardBindingsFailClosed() {
        RecoveryContractCompiler cycleCompiler = new RecoveryContractCompiler(cycleRegistry(), PROTOCOLS);
        CompilationResult cycle = compile(cycleCompiler, plan(
                step("cycle_a", "cycle_a_kind", Map.of(), null),
                step("cycle_b", "cycle_b_kind", Map.of(), null)));
        check(!cycle.eligible() && hasFailure(cycle, "dependency_cycle"), "dependency cycle admitted");

        RecoveryContractCompiler forwardCompiler = new RecoveryContractCompiler(forwardRegistry(), PROTOCOLS);
        CompilationResult forward = compile(forwardCompiler, plan(
                step("early_consumer", "early_consumer_kind", Map.of(), null),
                step("late_producer", "late_producer_kind", Map.of(), null)));
        check(!forward.eligible() && hasFailure(forward, "forward_dependency"),
                "forward producer binding admitted");
    }

    private static void unknownCodecsFailClosed() {
        StepRecoveryContractRegistry registry = StepRecoveryContractRegistry.builder()
                .register("bad_codec", 1, (wire, context) -> new StepContractDraft(
                        contract(context, Map.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT,
                                "playerengine:missing_checkpoint", RecoveryProtocolRegistry.LIVE_RECONCILER_ID),
                        List.of()))
                .freeze();
        CompilationResult result = compile(new RecoveryContractCompiler(registry, PROTOCOLS),
                plan(step("bad", "bad_codec", Map.of(), null)));
        check(!result.eligible() && hasFailure(result, "unknown_codec"), "unknown codec admitted");
    }

    private static void exactBoundsAndOpaqueIdentityFailClosed() {
        RecoveryContractCompiler noop = new RecoveryContractCompiler(emptyRegistry("noop"), PROTOCOLS);
        List<AgenticStepSpec> tooMany = new ArrayList<>();
        for (int i = 0; i <= RecoverySchema.MAX_STEPS; i++) {
            tooMany.add(step("s" + i, "noop", Map.of(), null));
        }
        check(!compile(noop, new AgenticPlan(1, null, tooMany, null)).eligible(), "65-step plan admitted");
        expectRejected(() -> RecoverySchema.requireStepId("x".repeat(65), "id"), "65-char ID admitted");
        expectRejected(() -> RecoverySchema.requireStepId("bad\nid", "id"), "control character admitted");

        StepRecoveryContractRegistry argOverflow = StepRecoveryContractRegistry.builder()
                .register("arg_overflow", 1, (wire, context) -> {
                    Map<String, TypedValue> args = new HashMap<>();
                    for (int i = 0; i <= RecoverySchema.MAX_TYPED_ARGS_PER_STEP; i++) {
                        args.put("arg" + i, new TypedValue.CountValue(i));
                    }
                    return new StepContractDraft(contract(context, args, List.of(), List.of(),
                            ReplayClass.IDEMPOTENT), List.of());
                }).freeze();
        check(!compile(new RecoveryContractCompiler(argOverflow, PROTOCOLS),
                plan(step("args", "arg_overflow", Map.of(), null))).eligible(), "17 typed args admitted");

        List<ResourceKey> nineSpecies = new ArrayList<>();
        for (int i = 0; i <= RecoverySchema.MAX_SELECTOR_SPECIES; i++) {
            nineSpecies.add(ResourceKey.simple("minecraft:item", "examplemod:item_" + i));
        }
        expectRejected(() -> new ResourceSelector.Finite(nineSpecies), "9-species selector admitted");
        BoundedItemIdentityAccessImpl identity = new BoundedItemIdentityAccessImpl(Set.of("minecraft:custom_name"));
        expectRejected(() -> identity.identify("minecraft:item", "examplemod:opaque",
                Map.of("examplemod:opaque_machine_state", "secret")), "opaque component admitted");
    }

    private static void overflowAndInfeasibleFlowFailClosed() {
        RecoveryContractCompiler overflowCompiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.IDEMPOTENT, false,
                        RecoverySchema.MAX_RESOURCE_UNITS, RecoverySchema.MAX_RESOURCE_UNITS,
                        RecoverySchema.MAX_RESOURCE_UNITS, 2L), PROTOCOLS);
        CompilationResult overflow = compile(overflowCompiler, fixedPlan());
        check(!overflow.eligible() && hasFailure(overflow, "arithmetic_overflow"), "fixed capacity overflow admitted");

        RecoveryContractCompiler infeasibleCompiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.IDEMPOTENT, false, 4L, 2L, 1L, 2L), PROTOCOLS);
        CompilationResult infeasible = compile(infeasibleCompiler, fixedPlan());
        check(!infeasible.eligible() && hasFailure(infeasible, "infeasible_flow"),
                "infeasible fixed flow admitted");
    }

    private static void ambiguousSelectorsAndUnsupportedReplayFailClosed() {
        RecoveryContractCompiler ambiguousCompiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.IDEMPOTENT, true, 4L, 4L, 2L, 4L), PROTOCOLS);
        CompilationResult ambiguous = compile(ambiguousCompiler, fixedPlan());
        check(!ambiguous.eligible() && hasFailure(ambiguous, "ambiguous_selector"),
                "ambiguous quantitative selector admitted");

        RecoveryContractCompiler replayCompiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.NON_REPLAYABLE, false, 4L, 4L, 2L, 4L), PROTOCOLS);
        CompilationResult replay = compile(replayCompiler, fixedPlan());
        check(!replay.eligible() && hasFailure(replay, "unsupported_replay"),
                "non-replayable producer admitted");
    }

    private static void fixedMultiOutputBatchesConserveMass() {
        RecoveryContractCompiler compiler = new RecoveryContractCompiler(
                fixedRegistry(ReplayClass.RECEIPT_GUARDED, false, 4L, 4L, 2L, 4L), PROTOCOLS);
        CompilationResult compiled = compile(compiler, fixedPlan());
        check(compiled.eligible(), "fixed multi-output fixture did not compile");
        RecoveryContractSimulator.SimulationResult simulated = RecoveryContractSimulator.simulate(
                compiled.snapshot(), new RecoveryContractSimulator.LiveState(Map.of(), PROTOCOLS));
        check(simulated.valid(), "fixed multi-output simulation invalid");
        check(simulated.remainingDeficits().values().stream().allMatch(units -> units == 0L),
                "fixed simulation left a covered deficit");
        check(simulated.supplyPlan().batches().size() == 1
                        && simulated.supplyPlan().batches().get(0).batchCount() == 2L,
                "fixed batch multiplicity incorrect");
        long produced = simulated.supplyPlan().fixedBalances().stream()
                .mapToLong(RecoverySupplyPlan.FixedEffectBalance::producedUnits).sum();
        long assigned = simulated.supplyPlan().fixedBalances().stream()
                .mapToLong(RecoverySupplyPlan.FixedEffectBalance::assignedUnits).sum();
        long surplus = simulated.supplyPlan().fixedBalances().stream()
                .mapToLong(RecoverySupplyPlan.FixedEffectBalance::surplusUnits).sum();
        check(produced == assigned + surplus, "multi-output fixed mass was not conserved");
        check(simulated.supplyPlan().fixedBalances().stream().anyMatch(balance ->
                        balance.surplusUnits() == 2L), "coupled byproduct was not credited");
    }

    private static void liveTargetPresenceAndProviderAreExplicit() {
        RecoveryContractCompiler liveCompiler = new RecoveryContractCompiler(livePresenceRegistry(), PROTOCOLS);
        CompilationResult liveCompiled = compile(liveCompiler, plan(
                step("observer", "live_producer", Map.of(), null),
                step("live_consumer", "live_consumer", Map.of(), null)));
        check(liveCompiled.eligible(), "live/presence fixture did not compile");
        RecoveryContractSimulator.SimulationResult live = RecoveryContractSimulator.simulate(
                liveCompiled.snapshot(), new RecoveryContractSimulator.LiveState(Map.of(), PROTOCOLS));
        check(live.valid() && live.supplyPlan().liveTargets().size() == 1,
                "BOUNDED_LIVE_TARGET was not persisted explicitly");
        check(live.supplyPlan().assignments().isEmpty(), "live target invented output capacity");
        check(live.supplyPlan().presenceChecks().size() == 1,
                "PRESENCE was not persisted explicitly");

        RecoveryContractCompiler providerCompiler = new RecoveryContractCompiler(providerRegistry(), PROTOCOLS);
        CompilationResult providerCompiled = compile(providerCompiler,
                plan(step("external", "provider_consumer", Map.of(), null)));
        check(providerCompiled.eligible(), "external provider fixture did not compile");
        RecoveryContractSimulator.SimulationResult provider = RecoveryContractSimulator.simulate(
                providerCompiled.snapshot(), new RecoveryContractSimulator.LiveState(Map.of(), PROTOCOLS));
        check(provider.valid() && provider.supplyPlan().providerRequests().size() == 1,
                "deterministic provider request was not explicit");
    }

    private static void receiptAmbiguityFailsClosed() {
        UUID receiptId = RecoveryIds.newReceiptId();
        UUID attemptId = RecoveryIds.newAttemptId();
        UUID memberId = RecoveryIds.newClaimId();
        ResourceReceipt debit = new ResourceReceipt(receiptId, attemptId, "step", 1L,
                new ResourceReceipt.ResourceDelta(memberId, WOOD, 1L,
                        ResourceReceipt.DeltaKind.DEBIT, CONSUMED_INVENTORY));
        ResourceReceipt credit = new ResourceReceipt(receiptId, attemptId, "step", 2L,
                new ResourceReceipt.ResourceDelta(memberId, WOOD, 1L,
                        ResourceReceipt.DeltaKind.CREDIT, CONSUMED_INVENTORY));
        expectRejected(() -> new RecoveryCheckpoint(
                RecoveryIds.semanticId("playerengine:test_checkpoint", "receipt"),
                0, "step", RecoveryCheckpoint.Phase.DEBITING, attemptId,
                1L, 1L, RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID, 1,
                Map.of(), List.of(debit, credit)), "ambiguous duplicate receipt admitted");
    }

    private static void namespaceNeutralProtocolsAcceptModdedKeys() {
        ResourceKey modded = ResourceKey.simple("minecraft:item", "examplemod:gear");
        ResourceKey vanilla = ResourceKey.simple("minecraft:item", "minecraft:stick");
        new ResourceSelector.Exact(modded).requireBounded();
        new ResourceSelector.Exact(vanilla).requireBounded();
        check(PROTOCOLS.protocols().stream().allMatch(protocol -> protocol.semantics().namespaceNeutral()),
                "standard protocol registry contains a content-namespace-specific adapter");
    }

    private static void standaloneOneStepPlanRemainsRepresentable() {
        CompilationResult result = compile(
                new RecoveryContractCompiler(emptyRegistry("standalone"), PROTOCOLS),
                plan(step("only_step", "standalone", Map.of(), "discarded rationale")));
        check(result.eligible() && result.snapshot().steps().size() == 1,
                "one-step standalone plan not representable");
    }

    private static StepRecoveryContractRegistry fixedRegistry(
            ReplayClass producerReplay,
            boolean ambiguous,
            long requiredUnits,
            long bindingCapacity,
            long woodUnitsPerBatch,
            long maxBatches
    ) {
        ResourceSelector selector = ambiguous
                ? new ResourceSelector.Finite(List.of(WOOD, APPLE))
                : new ResourceSelector.Exact(WOOD);
        return StepRecoveryContractRegistry.builder()
                .register("fake_producer", 1, (wire, context) -> {
                    UUID batch = context.batchGroupId("recipe");
                    ResourceEffect wood = new ResourceEffect(
                            context.effectId("main"), batch, selector,
                            new YieldContract.FixedBatch(woodUnitsPerBatch), maxBatches,
                            RecipeTransformRecoveryProtocol.ID);
                    ResourceEffect bark = new ResourceEffect(
                            context.effectId("byproduct"), batch, new ResourceSelector.Exact(BARK),
                            new YieldContract.FixedBatch(1L), maxBatches,
                            RecipeTransformRecoveryProtocol.ID);
                    Map<String, TypedValue> args = new LinkedHashMap<>();
                    args.put("resource", new TypedValue.ResourceValue(WOOD));
                    args.put("max_batches", new TypedValue.CountValue(maxBatches));
                    return new StepContractDraft(contract(context, args, List.of(), List.of(bark, wood),
                            producerReplay), List.of());
                })
                .register("fake_consumer", 1, (wire, context) -> {
                    UUID demandId = context.claimId("input");
                    ResourceClaim demand = new ResourceClaim(
                            demandId, selector, requiredUnits,
                            ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED_INVENTORY);
                    UUID producerEffect = semanticId("producer", "fake_producer", "effect", "main");
                    ResourceBinding binding = new ResourceBinding(
                            context.bindingId("producer_input"),
                            new SupplySource.StepOutput("producer", producerEffect),
                            context.stepId(), demandId, selector, bindingCapacity,
                            ResourceBinding.BindingKind.FIXED_CAPACITY);
                    return new StepContractDraft(contract(context, Map.of(), List.of(demand), List.of(),
                            ReplayClass.IDEMPOTENT), List.of(binding));
                })
                .freeze();
    }

    private static StepRecoveryContractRegistry cycleRegistry() {
        StepRecoveryContractRegistry.Builder builder = StepRecoveryContractRegistry.builder();
        builder.register("cycle_a_kind", 1, (wire, context) -> cycleDraft(
                context, "cycle_b", "cycle_b_kind", "cycle_b_output"));
        builder.register("cycle_b_kind", 1, (wire, context) -> cycleDraft(
                context, "cycle_a", "cycle_a_kind", "cycle_a_output"));
        return builder.freeze();
    }

    private static StepContractDraft cycleDraft(
            StepCompileContext context,
            String producerStep,
            String producerKind,
            String bindingLabel
    ) {
        UUID claimId = context.claimId("input");
        ResourceClaim claim = new ResourceClaim(claimId, new ResourceSelector.Exact(WOOD), 1L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED_INVENTORY);
        ResourceEffect output = new ResourceEffect(
                context.effectId("output"), context.batchGroupId("batch"), new ResourceSelector.Exact(WOOD),
                new YieldContract.FixedBatch(1L), 1L, RecipeTransformRecoveryProtocol.ID);
        ResourceBinding binding = new ResourceBinding(context.bindingId(bindingLabel),
                new SupplySource.StepOutput(producerStep,
                        semanticId(producerStep, producerKind, "effect", "output")),
                context.stepId(), claimId, new ResourceSelector.Exact(WOOD), 1L,
                ResourceBinding.BindingKind.FIXED_CAPACITY);
        return new StepContractDraft(contract(context, Map.of(), List.of(claim), List.of(output),
                ReplayClass.IDEMPOTENT), List.of(binding));
    }

    private static StepRecoveryContractRegistry forwardRegistry() {
        return StepRecoveryContractRegistry.builder()
                .register("early_consumer_kind", 1, (wire, context) -> {
                    UUID claimId = context.claimId("input");
                    ResourceClaim claim = new ResourceClaim(claimId, new ResourceSelector.Exact(WOOD), 1L,
                            ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED_INVENTORY);
                    ResourceBinding binding = new ResourceBinding(context.bindingId("late"),
                            new SupplySource.StepOutput("late_producer",
                                    semanticId("late_producer", "late_producer_kind", "effect", "output")),
                            context.stepId(), claimId, new ResourceSelector.Exact(WOOD), 1L,
                            ResourceBinding.BindingKind.FIXED_CAPACITY);
                    return new StepContractDraft(contract(context, Map.of(), List.of(claim), List.of(),
                            ReplayClass.IDEMPOTENT), List.of(binding));
                })
                .register("late_producer_kind", 1, (wire, context) -> {
                    ResourceEffect output = new ResourceEffect(context.effectId("output"),
                            context.batchGroupId("batch"), new ResourceSelector.Exact(WOOD),
                            new YieldContract.FixedBatch(1L), 1L, RecipeTransformRecoveryProtocol.ID);
                    return new StepContractDraft(contract(context, Map.of(), List.of(), List.of(output),
                            ReplayClass.IDEMPOTENT), List.of());
                }).freeze();
    }

    private static StepRecoveryContractRegistry livePresenceRegistry() {
        return StepRecoveryContractRegistry.builder()
                .register("live_producer", 1, (wire, context) -> {
                    ResourceEffect live = new ResourceEffect(context.effectId("live"),
                            context.batchGroupId("live_group"), new ResourceSelector.Exact(APPLE),
                            new YieldContract.BoundedLiveTarget(4L, 3, 8,
                                    new YieldContract.MinProgressPolicy(1L, 2)),
                            3L, BlockHarvestRecoveryProtocol.ID);
                    ResourceEffect presence = new ResourceEffect(context.effectId("presence"),
                            context.batchGroupId("presence_group"), new ResourceSelector.Exact(WRENCH),
                            new YieldContract.Presence(), 1L, InventoryCustodyRecoveryProtocol.ID);
                    return new StepContractDraft(contract(context, Map.of(), List.of(), List.of(live, presence),
                            ReplayClass.IDEMPOTENT), List.of());
                })
                .register("live_consumer", 1, (wire, context) -> {
                    ResourceClaim liveClaim = new ResourceClaim(context.claimId("live_input"),
                            new ResourceSelector.Exact(APPLE), 4L,
                            ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED_INVENTORY);
                    ResourceClaim presenceClaim = new ResourceClaim(context.claimId("tool"),
                            new ResourceSelector.Exact(WRENCH), 1L,
                            ResourceClaim.ClaimKind.PRESENCE, PRESENCE_INVENTORY);
                    ResourceBinding liveBinding = new ResourceBinding(context.bindingId("live_source"),
                            new SupplySource.StepOutput("observer",
                                    semanticId("observer", "live_producer", "effect", "live")),
                            context.stepId(), liveClaim.demandId(), new ResourceSelector.Exact(APPLE), 0L,
                            ResourceBinding.BindingKind.LIVE_OBSERVED);
                    ResourceBinding presenceBinding = new ResourceBinding(context.bindingId("presence_source"),
                            new SupplySource.StepOutput("observer",
                                    semanticId("observer", "live_producer", "effect", "presence")),
                            context.stepId(), presenceClaim.demandId(), new ResourceSelector.Exact(WRENCH), 1L,
                            ResourceBinding.BindingKind.REUSABLE_PRESENCE);
                    return new StepContractDraft(contract(context, Map.of(),
                            List.of(liveClaim, presenceClaim), List.of(), ReplayClass.IDEMPOTENT),
                            List.of(presenceBinding, liveBinding));
                }).freeze();
    }

    private static StepRecoveryContractRegistry providerRegistry() {
        return StepRecoveryContractRegistry.builder()
                .register("provider_consumer", 1, (wire, context) -> {
                    ResourceClaim claim = new ResourceClaim(context.claimId("external"),
                            new ResourceSelector.Exact(WOOD), 4L,
                            ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED_INVENTORY);
                    ResourceBinding binding = new ResourceBinding(context.bindingId("external_provider"),
                            new SupplySource.RecoveryProvider(RecoveryProtocolRegistry.INITIAL_STOCK_PROVIDER_ID),
                            context.stepId(), claim.demandId(), new ResourceSelector.Exact(WOOD), 4L,
                            ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
                    return new StepContractDraft(contract(context, Map.of(), List.of(claim), List.of(),
                            ReplayClass.IDEMPOTENT), List.of(binding));
                }).freeze();
    }

    private static StepRecoveryContractRegistry emptyRegistry(String kind) {
        return StepRecoveryContractRegistry.builder()
                .register(kind, 1, (wire, context) -> new StepContractDraft(
                        contract(context, Map.of(), List.of(), List.of(), ReplayClass.IDEMPOTENT), List.of()))
                .freeze();
    }

    private static StepRecoveryContract contract(
            StepCompileContext context,
            Map<String, TypedValue> args,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs,
            ReplayClass replayClass
    ) {
        return contract(context, args, inputs, outputs, replayClass,
                RecoveryProtocolRegistry.TYPED_CHECKPOINT_CODEC_ID,
                RecoveryProtocolRegistry.LIVE_RECONCILER_ID);
    }

    private static StepRecoveryContract contract(
            StepCompileContext context,
            Map<String, TypedValue> args,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs,
            ReplayClass replayClass,
            String checkpointCodecId,
            String reconcilerId
    ) {
        return new StepRecoveryContract(
                context.stepId(), context.order(), context.stepKind(), context.codecVersion(),
                args, inputs, outputs, List.of(), replayClass, RetryContract.none(),
                checkpointCodecId, reconcilerId);
    }

    private static UUID semanticId(
            String stepId,
            String stepKind,
            String memberKind,
            String semanticLabel
    ) {
        return RecoveryIds.semanticId("playerengine:recovery_contract_member",
                stepId, stepKind, memberKind, semanticLabel);
    }

    private static AgenticPlan fixedPlan() {
        return plan(
                step("producer", "fake_producer", Map.of(), "discarded"),
                step("consumer", "fake_consumer", Map.of(), "discarded"));
    }

    private static AgenticPlan plan(AgenticStepSpec... steps) {
        return new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, null, List.of(steps), null);
    }

    private static AgenticStepSpec step(
            String id,
            String kind,
            Map<String, String> args,
            String rationale
    ) {
        return new AgenticStepSpec(id, kind, args, rationale);
    }

    private static CompilationResult compile(RecoveryContractCompiler compiler, AgenticPlan plan) {
        return compiler.compile(plan, CompilationRequest.create(1L, 20_000L, RecoverySchema.MAX_STEPS));
    }

    private static boolean hasFailure(CompilationResult result, String detail) {
        return result.failures().stream().anyMatch(failure -> failure.detailToken().equals(detail));
    }

    private static void expectRejected(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
