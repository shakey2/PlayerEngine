package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.protocol.InventoryCustodyRecoveryProtocol;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Framework-free focused checks for deterministic R1-to-R3 claim conversion. */
public final class DurableClaimSnapshotAdapterSelfTest {

    private static final ResourceKey IRON = ResourceKey.simple("minecraft:item", "minecraft:iron_ingot");
    private static final ResourceKey PICKAXE = ResourceKey.simple("minecraft:item", "minecraft:iron_pickaxe");

    private DurableClaimSnapshotAdapterSelfTest() {}

    public static void runAll() {
        plannedOutputClaimStaysPendingUntilProducerCompletes();
        conversionIsDeterministicAndRejectsACompletionGap();
        registeredSemanticsCanSelectToolDurability();
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void plannedOutputClaimStaysPendingUntilProducerCompletes() {
        ResourceEffect output = new ResourceEffect(
                id("effect", "iron"), id("batch", "iron"), new ResourceSelector.Exact(IRON),
                new YieldContract.FixedBatch(1L), 4L, "test:inventory_verifier");
        StepRecoveryContract producer = step("produce", 0, List.of(), List.of(output));
        ResourceClaim input = consumedClaim("consumer_iron", IRON, 2L);
        StepRecoveryContract consumer = step("consume", 1, List.of(input), List.of());
        ResourceBinding binding = new ResourceBinding(
                id("binding", "iron"),
                new SupplySource.StepOutput(producer.stepId(), output.effectId()),
                consumer.stepId(),
                input.demandId(),
                input.selector(),
                4L,
                ResourceBinding.BindingKind.FIXED_CAPACITY);
        DurableChainSnapshot snapshot = snapshot("pending", List.of(producer, consumer), List.of(binding));

        DesiredClaim planned = only(DurableClaimSnapshotAdapter.convert(
                snapshot, "produce", Set.of(), DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults(),
                DurableClaimSnapshotAdapterSelfTest::identity));
        require(planned.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED, "future claim must remain planned");
        require(planned.productionState() == DesiredClaim.ProductionState.PENDING_PRODUCTION,
                "future producer output must not be counted as live stock");
        require(planned.sourceBindingIds().equals(List.of(binding.bindingId())),
                "binding lineage must survive conversion");

        DesiredClaim due = only(DurableClaimSnapshotAdapter.convert(
                snapshot, "consume", Set.of("produce"),
                DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults(),
                DurableClaimSnapshotAdapterSelfTest::identity));
        require(due.lifecycle() == DesiredClaim.DurableLifecycle.DUE, "current claim must be due");
        require(due.inFlight(), "current claim must be marked in flight");
        require(due.productionState() == DesiredClaim.ProductionState.EXPECTED_LIVE,
                "completed producer output must be recounted live");
    }

    private static void conversionIsDeterministicAndRejectsACompletionGap() {
        ResourceClaim firstInput = consumedClaim("first", IRON, 1L);
        ResourceClaim secondInput = consumedClaim("second", IRON, 1L);
        DurableChainSnapshot snapshot = snapshot(
                "deterministic",
                List.of(step("first", 0, List.of(firstInput), List.of()),
                        step("second", 1, List.of(secondInput), List.of())),
                List.of());
        List<DesiredClaim> left = DurableClaimSnapshotAdapter.convert(
                snapshot, "second", Set.of("first"),
                DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults(),
                DurableClaimSnapshotAdapterSelfTest::identity);
        List<DesiredClaim> right = DurableClaimSnapshotAdapter.convert(
                snapshot, "second", Set.of("first"),
                DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults(),
                DurableClaimSnapshotAdapterSelfTest::identity);
        require(left.equals(right), "claim conversion must be deterministic");
        require(left.stream().anyMatch(value -> value.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                        && value.reconciledUnits() == value.claim().requiredUnits()),
                "completed input must be fully reconciled");
        expectThrows(() -> DurableClaimSnapshotAdapter.convert(
                snapshot, "second", Set.of(),
                DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults(),
                DurableClaimSnapshotAdapterSelfTest::identity));
    }

    private static void registeredSemanticsCanSelectToolDurability() {
        ResourceClaim tool = new ResourceClaim(
                id("demand", "tool"),
                new ResourceSelector.Exact(PICKAXE),
                20L,
                ResourceClaim.ClaimKind.BORROWED_TOOL,
                new CustodyContract(
                        InventoryCustodyRecoveryProtocol.ID,
                        CustodyContract.Scope.OWNER_INVENTORY,
                        CustodyContract.Ownership.BORROWED,
                        true));
        DurableChainSnapshot snapshot = snapshot(
                "tool", List.of(step("mine", 0, List.of(tool), List.of())), List.of());
        DesiredClaim converted = only(DurableClaimSnapshotAdapter.convert(
                snapshot,
                "mine",
                Set.of(),
                (step, claim) -> new DurableClaimSnapshotAdapter.ClaimSemantics(
                        DesiredClaim.Mode.TOOL_DURABILITY,
                        new DesiredClaim.Lifetime(step.order(), step.order()),
                        claim.selector().species()),
                DurableClaimSnapshotAdapterSelfTest::identity));
        require(converted.mode() == DesiredClaim.Mode.TOOL_DURABILITY,
                "registered step semantics must preserve durability units");
    }

    private static CustodyIdentity identity(StepRecoveryContract step, ResourceClaim claim) {
        return CustodyIdentity.of(claim.custody(), "00000000-0000-0000-0000-000000000001");
    }

    private static DurableChainSnapshot snapshot(
            String token,
            List<StepRecoveryContract> steps,
            List<ResourceBinding> bindings
    ) {
        return DurableChainSnapshot.create(
                id("operation", token), id("execution", token), id("completion", token),
                steps, bindings, 4_102_444_800_000L, 72_000L);
    }

    private static StepRecoveryContract step(
            String stepId,
            int order,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs
    ) {
        return new StepRecoveryContract(
                stepId, order, "test_step", 1, Map.of(), inputs, outputs, List.of(),
                ReplayClass.RECEIPT_GUARDED, RetryContract.none(), "test:checkpoint", "test:reconciler");
    }

    private static ResourceClaim consumedClaim(String token, ResourceKey key, long units) {
        return new ResourceClaim(
                id("demand", token),
                new ResourceSelector.Exact(key),
                units,
                ResourceClaim.ClaimKind.CONSUMPTIVE,
                new CustodyContract(
                        InventoryCustodyRecoveryProtocol.ID,
                        CustodyContract.Scope.OWNER_INVENTORY,
                        CustodyContract.Ownership.CONSUMED,
                        false));
    }

    private static DesiredClaim only(List<DesiredClaim> values) {
        require(values.size() == 1, "expected exactly one converted claim");
        return values.get(0);
    }

    private static UUID id(String domain, String token) {
        return RecoveryIds.semanticId("test:" + domain, token);
    }

    private static void expectThrows(Runnable action) {
        try {
            action.run();
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
