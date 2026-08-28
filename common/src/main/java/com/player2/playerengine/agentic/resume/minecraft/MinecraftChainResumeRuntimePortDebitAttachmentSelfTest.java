package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CreditGuard;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ReplayClass;
import com.player2.playerengine.agentic.resume.ResourceBinding;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.SupplySource;
import com.player2.playerengine.agentic.resume.YieldContract;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Restart proof for port selection and pre-gate reattachment of staged smelt debits. */
public final class MinecraftChainResumeRuntimePortDebitAttachmentSelfTest {

    private static final long CREATED_MS = 10_000L;
    private static final long DEADLINE_MS = 200_000L;

    private MinecraftChainResumeRuntimePortDebitAttachmentSelfTest() {}

    public static void runAll() throws Exception {
        restartSelectsAndResumesInputAndFuelBeforeGateOpen();
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("MinecraftChainResumeRuntimePortDebitAttachmentSelfTest: all checks passed");
    }

    private static void restartSelectsAndResumesInputAndFuelBeforeGateOpen() throws Exception {
        Fixture fixture = fixture();
        Path root = Files.createTempDirectory("smelt-debit-attachment-");
        try {
            try (ChainTicketStore store = store(root)) {
                OperationMutationGate createGate = new OperationMutationGate(fixture.ticket.operationId());
                require(store.createAsync(fixture.ticket, createGate).toCompletableFuture()
                                .get(10L, TimeUnit.SECONDS).committed(),
                        "staged debit fixture did not persist before restart");
            }

            try (ChainTicketStore restarted = store(root)) {
                require(restarted.loadAtStartupAsync().toCompletableFuture()
                                .get(10L, TimeUnit.SECONDS).success(),
                        "staged debit fixture did not reload");
                ChainTicket loaded = restarted.get(fixture.ticket.operationId()).orElseThrow();
                OperationMutationGate gate = new OperationMutationGate(loaded.operationId());
                require(gate.isClosed(), "restart mutation gate opened before debit attachment");

                StepRecoveryContract smelt = loaded.plan().snapshot().steps().get(0);
                List<EffectIntent> selected = MinecraftChainResumeRuntimePort.pendingDebits(loaded, smelt);
                require(selected.size() == 2, "port did not select both staged smelt debits");
                require(destinationSlot(selected.get(0)) == 0 && destinationSlot(selected.get(1)) == 1,
                        "port did not order staged debits by frozen furnace destination slot");
                require(MinecraftChainResumeRuntimePort.pendingTransferAttempt(
                                null, selected, UUID.randomUUID()).equals(fixture.attemptId),
                        "port did not preserve the staged debit attempt across restart");

                AtomicInteger physicalMutations = new AtomicInteger();
                DebitMutationPort mutation = command -> {
                    physicalMutations.incrementAndGet();
                    return new DebitMutationPort.MutationResult(
                            DebitMutationPort.Status.REJECTED, List.of(), "unexpected_pre_gate_mutation");
                };
                TicketClaimMutationSink sink = new TicketClaimMutationSink(
                        restarted, loaded.operationId(), () -> gate, ignored -> {});
                ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                        new ClaimAuthorityRegistry(), loaded.operationId(), UUID.randomUUID(),
                        loaded.claims().desiredClaims(), loaded.claims().lastReconciliation(), 0L,
                        new ClaimAllocator(), request -> observation(request.expectedEpoch(), fixture),
                        request -> DebitGuard.Decision.authorized(),
                        request -> CreditGuard.Decision.authorized(), mutation, sink,
                        loaded.claims().effectIntents(), loaded.claims().creditIntents(), Map.of(),
                        true, RecoveryFaultInjector.NONE);
                require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                        "restart authority did not hydrate staged debit intents: " + opened.status());

                MaterialReservationService ledger = new MaterialReservationService();
                ledger.installDurableAuthority(loaded.operationId(), opened.service());
                ledger.enterDurableStep(loaded.operationId(), "smelt", fixture.attemptId);
                AtomicInteger attachments = new AtomicInteger();
                boolean attached = MinecraftChainResumeRuntimePort.attachDebits(selected, intent -> {
                    MaterialReservationService.DebitStartResult resumed =
                            ledger.resumeCurrentDebit(intent, mutation);
                    if (resumed.status() == MaterialReservationService.DebitStartStatus.STARTED
                            && resumed.operation() != null) {
                        attachments.incrementAndGet();
                        return true;
                    }
                    return false;
                });
                require(attached && attachments.get() == 2,
                        "port did not attach both staged debits through the production ledger seam");
                require(gate.isClosed() && physicalMutations.get() == 0,
                        "reattaching staged debits mutated custody or opened the gate");
            }
        } finally {
            deleteTree(root);
        }
    }

    private static Fixture fixture() {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        ResourceKey input = ResourceKey.simple("minecraft:item", "minecraft:cobblestone");
        ResourceKey fuel = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract custody = new CustodyContract("playerengine:owner_inventory",
                CustodyContract.Scope.OWNER_INVENTORY, CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity inventory = CustodyIdentity.of(custody, "owner_inventory");
        ResourceClaim inputDemand = demand(input, custody);
        ResourceClaim fuelDemand = demand(fuel, custody);
        UUID inputBindingId = UUID.randomUUID();
        UUID fuelBindingId = UUID.randomUUID();
        DesiredClaim inputClaim = desired(inputDemand, input, inventory, inputBindingId);
        DesiredClaim fuelClaim = desired(fuelDemand, fuel, inventory, fuelBindingId);
        ResourceEffect output = new ResourceEffect(UUID.randomUUID(), UUID.randomUUID(),
                new ResourceSelector.Exact(ResourceKey.simple("minecraft:item", "minecraft:stone")),
                new YieldContract.FixedBatch(1L), 1L, "playerengine:test_smelt_output");
        StepRecoveryContract smelt = new StepRecoveryContract("smelt", 0,
                AgenticSchemas.STEP_SMELT_ITEMS, 1, Map.of(),
                List.of(inputDemand, fuelDemand), List.of(output), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), "playerengine:test_checkpoint", "playerengine:test_reconciler");
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, List.of(smelt), List.of(
                        binding(inputBindingId, inputDemand, input, "playerengine:test_input"),
                        binding(fuelBindingId, fuelDemand, fuel, "playerengine:test_fuel")),
                DEADLINE_MS, 400L);
        LiveClaimObservation live = observation(0L,
                new FixtureResources(input, fuel, inventory));
        InventoryDigest digest = InventoryDigest.fresh(live);
        CustodyTransferJournal inputTransfer = transfer(input, 5, 0,
                CustodyTransferJournal.Phase.PLANNED);
        EffectIntent inputIntent = EffectIntent.prepared(UUID.randomUUID(), operationId, "smelt",
                attemptId, inputClaim, 1L, digest,
                List.of(new ClaimAllocation.ResourceAmount(input, 1L)))
                .withTransferJournal(inputTransfer);
        inputIntent = inputIntent.withTransferJournal(
                inputIntent.transferJournal().acknowledgeFurnaceOutputLock());
        inputIntent = inputIntent.withTransferJournal(
                inputIntent.transferJournal().acknowledgeNextSourceSlot());
        inputIntent = inputIntent.withTransferJournal(
                inputIntent.transferJournal().advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
        EffectIntent fuelIntent = EffectIntent.prepared(UUID.randomUUID(), operationId, "smelt",
                attemptId, fuelClaim, 1L, digest,
                List.of(new ClaimAllocation.ResourceAmount(fuel, 1L)))
                .withTransferJournal(transfer(fuel, 6, 1,
                        CustodyTransferJournal.Phase.PLANNED));
        require(inputIntent.transferJournal().phase()
                        == CustodyTransferJournal.Phase.SOURCE_REMOVED
                        && inputIntent.transferJournal().sourceProgressSlots()
                        == inputIntent.transferJournal().sourceSlots().size()
                        && inputIntent.transferJournal().furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.HELD,
                "input debit fixture did not stage the intended source-removed state");
        require(fuelIntent.transferJournal().phase() == CustodyTransferJournal.Phase.PLANNED
                        && fuelIntent.transferJournal().sourceProgressSlots() == 0
                        && fuelIntent.transferJournal().furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED,
                "fuel debit fixture did not preserve the intended fresh planned state");
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, "smelt",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId, DEADLINE_MS, 400L,
                "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainTicket ticket = new ChainTicket(new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority"),
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, 400L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, "smelt", null, checkpoint, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(inputClaim, fuelClaim),
                        List.of(inputIntent, fuelIntent), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.RUNNING, 0L, UUID.randomUUID(),
                        UUID.randomUUID(), DEADLINE_MS, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
        return new Fixture(ticket, attemptId, input, fuel, inventory);
    }

    private static ResourceClaim demand(ResourceKey resource, CustodyContract custody) {
        return new ResourceClaim(UUID.randomUUID(), new ResourceSelector.Exact(resource), 1L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, custody);
    }

    private static DesiredClaim desired(
            ResourceClaim demand,
            ResourceKey resource,
            CustodyIdentity inventory,
            UUID bindingId
    ) {
        return new DesiredClaim(demand, "smelt", 0, true, DesiredClaim.Mode.CONSUME,
                DesiredClaim.DurableLifecycle.DUE, DesiredClaim.ProductionState.EXPECTED_LIVE,
                inventory, new DesiredClaim.Lifetime(0, 0), List.of(resource),
                List.of(bindingId), 0L);
    }

    private static ResourceBinding binding(
            UUID bindingId,
            ResourceClaim demand,
            ResourceKey resource,
            String providerId
    ) {
        return new ResourceBinding(bindingId, new SupplySource.RecoveryProvider(providerId),
                "smelt", demand.demandId(), new ResourceSelector.Exact(resource), 1L,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
    }

    private static CustodyTransferJournal transfer(
            ResourceKey resource,
            int sourceSlot,
            int destinationSlot,
            CustodyTransferJournal.Phase phase
    ) {
        return new CustodyTransferJournal(CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER, phase,
                UUID.randomUUID(), UUID.randomUUID(), resource, 1L,
                "item_stack_v1", "eA==", "a".repeat(64), 1L, 0L,
                List.of(new CustodyTransferJournal.SlotPlan(
                        sourceSlot, resource, 1L, 1L, "b".repeat(64))),
                List.of(new CustodyTransferJournal.SlotPlan(
                        destinationSlot, resource, 0L, 1L, "b".repeat(64))),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        UUID.randomUUID(), "", "", "", ""));
    }

    private static int destinationSlot(EffectIntent intent) {
        return intent.transferJournal().destinationSlots().get(0).slot();
    }

    private static LiveClaimObservation observation(long epoch, Fixture fixture) {
        return observation(epoch, new FixtureResources(
                fixture.input, fixture.fuel, fixture.inventory));
    }

    private static LiveClaimObservation observation(long epoch, FixtureResources fixture) {
        return new LiveClaimObservation(epoch,
                List.of(new LiveClaimObservation.CustodyContext(
                        fixture.inventory, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                List.of(new LiveClaimObservation.ObservedStock(
                                fixture.inventory, fixture.input, 1L, 0L,
                                LiveClaimObservation.Evidence.LIVE_OBSERVED),
                        new LiveClaimObservation.ObservedStock(
                                fixture.inventory, fixture.fuel, 1L, 0L,
                                LiveClaimObservation.Evidence.LIVE_OBSERVED)));
    }

    private static ChainTicketStore store(Path root) {
        return new ChainTicketStore(root, Runnable::run, RecoveryFaultInjector.NONE,
                () -> CREATED_MS + 1L, "smelt-debit-attachment-selftest", ticket -> null);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Fixture(
            ChainTicket ticket,
            UUID attemptId,
            ResourceKey input,
            ResourceKey fuel,
            CustodyIdentity inventory
    ) {}

    private record FixtureResources(
            ResourceKey input,
            ResourceKey fuel,
            CustodyIdentity inventory
    ) {}
}
