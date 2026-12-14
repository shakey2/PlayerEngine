package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.minecraft.DurableStepActivationHandoff;
import com.player2.playerengine.agentic.resume.minecraft.TicketClaimMutationSink;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Production store/sink/handoff regression for one mine -> smelt boundary. */
public final class DurableStepActivationIntegrationSelfTest {
    private static final long CREATED_MS = 1_700_000_000_000L;
    private static final long DEADLINE_MS = CREATED_MS + 120_000L;

    private DurableStepActivationIntegrationSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
    }

    public static void runAll() throws Exception {
        crashBeforeBoundaryAckKeepsOldCursorAndPlannedClaims();
        crashAfterAckBeforeInstallReloadsNewCursorAndDueClaimsBehindClosedGate();
        reconciliationFailureStaysObservableWithoutClosingLiveGate();
        lateReconciliationCommitCannotReopenInterruptedRoot();
        installedActivationAllowsBothInputAndFuelDebitsThroughProductionSink();
    }

    private static void crashBeforeBoundaryAckKeepsOldCursorAndPlannedClaims() throws Exception {
        Path root = Files.createTempDirectory("step-activation-before-ack-");
        ArmableWriteFault faults = new ArmableWriteFault();
        Fixture fixture = fixture();
        try {
            try (ChainTicketStore store = store(root, faults)) {
                OperationMutationGate gate = new OperationMutationGate(fixture.ticket.operationId());
                require(await(store.createAsync(fixture.ticket, gate)).committed(),
                        "before-ack fixture create failed");
                Scenario scenario = scenario(store, gate, fixture);
                faults.arm();
                TicketMutationResult result = await(commitBoundary(store, gate, scenario));
                require(!result.committed(), "injected pre-ack crash published the boundary");
                ChainTicket retained = store.get(fixture.ticket.operationId()).orElseThrow();
                assertCursorAndLifecycle(retained, 0, DesiredClaim.DurableLifecycle.PLANNED);
                require(!scenario.handoff.installed() && gate.isClosed(),
                        "pre-ack crash installed activation or opened the gate");
            }
            try (ChainTicketStore restarted = store(root, RecoveryFaultInjector.NONE)) {
                require(await(restarted.loadAtStartupAsync()).success(),
                        "pre-ack restart load failed");
                assertCursorAndLifecycle(restarted.get(fixture.ticket.operationId()).orElseThrow(),
                        0, DesiredClaim.DurableLifecycle.PLANNED);
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void crashAfterAckBeforeInstallReloadsNewCursorAndDueClaimsBehindClosedGate()
            throws Exception {
        Path root = Files.createTempDirectory("step-activation-after-ack-");
        Fixture fixture = fixture();
        try {
            try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
                OperationMutationGate gate = new OperationMutationGate(fixture.ticket.operationId());
                require(await(store.createAsync(fixture.ticket, gate)).committed(),
                        "after-ack fixture create failed");
                Scenario scenario = scenario(store, gate, fixture);
                TicketMutationResult result = await(commitBoundary(store, gate, scenario));
                require(result.committed(), "boundary+claim CAS did not commit: "
                        + result.status() + "/" + result.reasonToken());
                assertCursorAndLifecycle(result.publishedTicket(), 1,
                        DesiredClaim.DurableLifecycle.DUE);
                require(!scenario.handoff.installed()
                                && scenario.service.desiredClaims().stream().allMatch(claim ->
                                claim.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED)
                                && gate.isClosed(),
                        "post-ack/pre-install window mutated live authority or opened the gate");
            }
            try (ChainTicketStore restarted = store(root, RecoveryFaultInjector.NONE)) {
                require(await(restarted.loadAtStartupAsync()).success(),
                        "post-ack restart load failed");
                assertCursorAndLifecycle(restarted.get(fixture.ticket.operationId()).orElseThrow(),
                        1, DesiredClaim.DurableLifecycle.DUE);
            }
        } finally {
            deleteTree(root);
        }
    }

    private static void installedActivationAllowsBothInputAndFuelDebitsThroughProductionSink()
            throws Exception {
        Path root = Files.createTempDirectory("step-activation-installed-");
        Fixture fixture = fixture();
        try (ChainTicketStore store = store(root, RecoveryFaultInjector.NONE)) {
            OperationMutationGate gate = new OperationMutationGate(fixture.ticket.operationId());
            require(await(store.createAsync(fixture.ticket, gate)).committed(),
                    "installed fixture create failed");
            Scenario scenario = scenario(store, gate, fixture);
            ClaimBackedReservationService.DebitPoll before = scenario.service
                    .beginConsumeAgainstClaim(fixture.ticket.operationId(), "smelt", fixture.nextAttempt,
                            fixture.inputClaim.claimId(), 1L).poll();
            require(before.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE
                            && before.result().status() == DebitResult.Status.WRONG_STEP,
                    "smelt input debit was possible before durable activation install");

            TicketMutationResult committed = await(commitBoundary(store, gate, scenario));
            require(committed.committed(), "installed boundary+claim CAS failed: "
                    + committed.status() + "/" + committed.reasonToken());
            scenario.handoff.install(committed.publishedTicket(), fixture.nextTask);
            require(scenario.handoff.installed(), "durable activation acknowledgement was not installed");
            require(scenario.service.desiredClaims().stream().allMatch(claim ->
                            claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE && claim.inFlight()),
                    "input/fuel claims were not both activated as DUE/in-flight");

            DebitResult input = pollDebit(scenario.service.beginConsumeAgainstClaim(
                    fixture.ticket.operationId(), "smelt", fixture.nextAttempt,
                    fixture.inputClaim.claimId(), 1L));
            DebitResult fuel = pollDebit(scenario.service.beginConsumeAgainstClaim(
                    fixture.ticket.operationId(), "smelt", fixture.nextAttempt,
                    fixture.fuelClaim.claimId(), 1L));
            require(input.status() == DebitResult.Status.SUCCESS
                            && fuel.status() == DebitResult.Status.SUCCESS,
                    "production sink could not debit both activated smelt input and fuel: "
                            + input.status() + "/" + fuel.status());
            ChainTicket latest = store.get(fixture.ticket.operationId()).orElseThrow();
            require(latest.claims().desiredClaims().stream().allMatch(claim ->
                            claim.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED),
                    "production sink did not durably reconcile both smelt claims");
        } finally {
            deleteTree(root);
        }
    }

    private static void reconciliationFailureStaysObservableWithoutClosingLiveGate()
            throws Exception {
        Path root = Files.createTempDirectory("reconciliation-gate-open-");
        ArmableWriteFault faults = new ArmableWriteFault();
        Fixture fixture = fixture();
        try (ChainTicketStore store = store(root, faults)) {
            OperationMutationGate gate = new OperationMutationGate(fixture.ticket.operationId());
            require(await(store.createAsync(fixture.ticket, gate)).committed(),
                    "reconciliation fixture create failed");
            ChainTicket revisionOne = establishLiveRevision(store, gate, fixture);
            openGate(gate, revisionOne);
            Scenario scenario = scenario(store, gate, fixture);

            faults.arm();
            ClaimBackedReservationService.RecountResult result = scenario.service.recount();
            require(!gate.isClosed(),
                    "submitting reconciliation closed the live physical-task gate");
            // Background work gets real time (30 s), not a fixed number of 1 ms waits: a loaded machine is not a failure.
            for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                    System.nanoTime() - waitDeadline < 0
                            && result.status() == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING; ) {
                Thread.sleep(1L);
                result = scenario.service.recount();
            }
            require(result.status() == ClaimBackedReservationService.RecountStatus.PERSIST_REJECTED,
                    "reconciliation write failure did not become observable to the live task");
            require(!gate.isClosed(),
                    "reconciliation rejection stranded the live physical-task gate closed");
            ChainTicket retained = store.get(fixture.ticket.operationId()).orElseThrow();
            require("not_reconciled".equals(retained.claims().reconciliationSummaryToken())
                            && retained.claims().effectIntents().isEmpty()
                            && retained.checkpoint().receiptLedger().isEmpty(),
                    "failed reconciliation published authority or physical-effect evidence");
        } finally {
            deleteTree(root);
        }
    }

    private static void lateReconciliationCommitCannotReopenInterruptedRoot()
            throws Exception {
        Path root = Files.createTempDirectory("reconciliation-late-ack-");
        BlockingWriteFault faults = new BlockingWriteFault();
        Fixture fixture = fixture();
        try (ChainTicketStore store = store(root, faults)) {
            try {
                OperationMutationGate gate = new OperationMutationGate(fixture.ticket.operationId());
                require(await(store.createAsync(fixture.ticket, gate)).committed(),
                        "late-ack fixture create failed");
                ChainTicket revisionOne = establishLiveRevision(store, gate, fixture);
                ChainResumeRuntimePort.PreparedTask currentTask = new ChainResumeRuntimePort.PreparedTask(
                        revisionOne.operationId(), revisionOne.identity().executionId(),
                        revisionOne.checkpoint().current().activeStepId(),
                        revisionOne.checkpoint().current().attemptId(), UUID.randomUUID(),
                        ChainResumeRuntimePort.TaskKind.ORIGINAL,
                        revisionOne.checkpoint().current());
                OperationGatedTask gatedRoot = new OperationGatedTask(
                        revisionOne.operationId(), revisionOne.identity().executionId(), gate,
                        new ChainResumeCoordinatorSelfTest.FakePort());
                require(gatedRoot.installPrepared(currentTask),
                        "late-ack fixture could not install its exact root");
                OperationExecutionRegistry.LiveOwner owner = new OperationExecutionRegistry.LiveOwner(
                        revisionOne.operationId(), revisionOne.identity().executionId(),
                        currentTask.attemptId(), UUID.randomUUID());
                require(gatedRoot.open(revisionOne, owner, CREATED_MS + 1L,
                                RecoveryFaultInjector.NONE),
                        "late-ack fixture could not open its exact root");

                AtomicInteger physicalOpenAcknowledgements = new AtomicInteger();
                AtomicInteger reconciliationRefreshes = new AtomicInteger();
                TicketClaimMutationSink sink = new TicketClaimMutationSink(
                        store, fixture.ticket.operationId(), () -> gate,
                        acknowledged -> {
                            physicalOpenAcknowledgements.incrementAndGet();
                            gatedRoot.open(acknowledged, owner, CREATED_MS + 1L,
                                    RecoveryFaultInjector.NONE);
                        },
                        ignored -> reconciliationRefreshes.incrementAndGet());
                Scenario scenario = scenario(fixture, sink);

                faults.arm();
                ClaimBackedReservationService.RecountResult result = scenario.service.recount();
                require(result.status() == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING
                                && faults.awaitEntered(),
                        "late-ack reconciliation write never reached the controlled in-flight window");
                gatedRoot.closeAndQuiesce();
                faults.release();
                for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                        System.nanoTime() - waitDeadline < 0
                                && result.status()
                                == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING; ) {
                    Thread.sleep(1L);
                    result = scenario.service.recount();
                }
                require(result.status() == ClaimBackedReservationService.RecountStatus.FRESH,
                        "late-ack reconciliation did not durably commit");
                require(reconciliationRefreshes.get() == 1
                                && physicalOpenAcknowledgements.get() == 0,
                        "reconciliation commit used the physical-gate acknowledgement path");
                require(gate.isClosed() && !gatedRoot.isTaskTickAllowed(),
                        "late reconciliation acknowledgement reopened an interrupted exact root");
            } finally {
                faults.release();
            }
        } finally {
            deleteTree(root);
        }
    }

    private static Scenario scenario(
            ChainTicketStore store,
            OperationMutationGate gate,
            Fixture fixture
    ) {
        TicketClaimMutationSink sink = new TicketClaimMutationSink(
                store, fixture.ticket.operationId(), () -> gate, ignored -> { });
        return scenario(fixture, sink);
    }

    private static Scenario scenario(
            Fixture fixture,
            TicketClaimMutationSink sink
    ) {
        LiveCustodyObserver observer = request -> new LiveClaimObservation(
                request.expectedEpoch(), request.requiredCustodies().stream()
                .map(identity -> new LiveClaimObservation.CustodyContext(
                        identity, LiveClaimObservation.ContextState.AVAILABLE, "live_observed"))
                .toList(), List.of(
                new LiveClaimObservation.ObservedStock(fixture.inputClaim.custodyIdentity(),
                        fixture.inputResource, 1L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED),
                new LiveClaimObservation.ObservedStock(fixture.fuelClaim.custodyIdentity(),
                        fixture.fuelResource, 1L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        DebitMutationPort mutation = command -> new DebitMutationPort.MutationResult(
                DebitMutationPort.Status.APPLIED,
                command.authorizedAllocation().stream().map(amount ->
                        new ClaimAllocation.ResourceAmount(amount.resource(),
                                Math.min(amount.units(), command.amount()))).limit(1).toList(),
                "fixture_applied");
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), fixture.ticket.operationId(), UUID.randomUUID(),
                fixture.ticket.claims().desiredClaims(), null, 0L, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(),
                request -> CreditGuard.Decision.authorized(), mutation, sink,
                List.of(), List.of(), Map.of(fixture.inputClaim.claimId(), 1L), true,
                RecoveryFaultInjector.NONE);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "activation fixture authority did not open");
        ClaimBackedReservationService service = opened.service();
        DurableStepActivationHandoff handoff = DurableStepActivationHandoff.prepare(
                service, fixture.ticket, "mine", fixture.smeltStep, fixture.nextAttempt);
        return new Scenario(fixture, service, handoff,
                handoff.claimsFor(fixture.ticket, fixture.nextTask));
    }

    private static CompletionStage<TicketMutationResult> commitBoundary(
            ChainTicketStore store,
            OperationMutationGate gate,
            Scenario scenario
    ) {
        Fixture fixture = scenario.fixture;
        RecoveryRetryBudget.Update spent = fixture.ticket.recovery().retryBudget()
                .spendActiveTicks(CREATED_MS + 1L, 1L);
        require(spent.allowed(), "activation fixture could not spend completed-step ticks");
        ChainTicket.RecoveryGroup activatedRecovery = new ChainTicket.RecoveryGroup(
                fixture.ticket.recovery().overlay(), spent.budget(),
                fixture.ticket.recovery().nextEligibleTick(),
                fixture.ticket.recovery().statusReasonToken());
        ChainResumeCoordinator.stepActivationBoundaryRevision(fixture.ticket, fixture.boundary,
                fixture.nextCheckpoint, List.of(), List.of(), scenario.activatedClaims,
                activatedRecovery, UUID.randomUUID());
        return store.compareAndSetAsync(fixture.ticket.operationId(),
                ChainTicketStore.ExpectedVersion.of(fixture.ticket),
                (current, nonce) -> ChainResumeCoordinator.stepActivationBoundaryRevision(
                        current, fixture.boundary, fixture.nextCheckpoint, List.of(), List.of(),
                        scenario.activatedClaims, activatedRecovery, nonce), gate);
    }

    private static DebitResult pollDebit(ClaimBackedReservationService.DebitOperation operation)
            throws Exception {
        for (long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
                System.nanoTime() - waitDeadline < 0; ) {
            ClaimBackedReservationService.DebitPoll result = operation.poll();
            if (result.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE) {
                return result.result();
            }
            Thread.sleep(1L);
        }
        throw new AssertionError("production debit did not settle within 30 s");
    }

    private static Fixture fixture() {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        ResourceKey input = ResourceKey.simple("minecraft:item", "minecraft:cobblestone");
        ResourceKey fuel = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract custody = new CustodyContract("playerengine:owner_inventory",
                CustodyContract.Scope.OWNER_INVENTORY, CustodyContract.Ownership.CONSUMED, false);
        ResourceClaim inputDemand = new ResourceClaim(UUID.randomUUID(),
                new ResourceSelector.Exact(input), 1L, ResourceClaim.ClaimKind.CONSUMPTIVE, custody);
        ResourceClaim fuelDemand = new ResourceClaim(UUID.randomUUID(),
                new ResourceSelector.Exact(fuel), 1L, ResourceClaim.ClaimKind.CONSUMPTIVE, custody);
        ResourceEffect mined = new ResourceEffect(UUID.randomUUID(), UUID.randomUUID(),
                new ResourceSelector.Exact(input), new YieldContract.FixedBatch(1L), 1L,
                "playerengine:test_mine_output");
        StepRecoveryContract mine = new StepRecoveryContract("mine", 0, "mine_block", 1,
                Map.of(), List.of(), List.of(mined), List.of(), ReplayClass.IDEMPOTENT,
                RetryContract.none(), "playerengine:test_checkpoint", "playerengine:test_reconciler");
        StepRecoveryContract smelt = new StepRecoveryContract("smelt", 1, "smelt_items", 1,
                Map.of(), List.of(inputDemand, fuelDemand), List.of(), List.of(),
                ReplayClass.IDEMPOTENT, RetryContract.none(), "playerengine:test_checkpoint",
                "playerengine:test_reconciler");
        UUID inputBindingId = UUID.randomUUID();
        UUID fuelBindingId = UUID.randomUUID();
        ResourceBinding inputBinding = new ResourceBinding(inputBindingId,
                new SupplySource.StepOutput("mine", mined.effectId()), "smelt",
                inputDemand.demandId(), inputDemand.selector(), 1L,
                ResourceBinding.BindingKind.FIXED_CAPACITY);
        ResourceBinding fuelBinding = new ResourceBinding(fuelBindingId,
                new SupplySource.RecoveryProvider("playerengine:test_fuel"), "smelt",
                fuelDemand.demandId(), fuelDemand.selector(), 1L,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, List.of(mine, smelt), List.of(inputBinding, fuelBinding),
                DEADLINE_MS, 400L);
        CustodyIdentity identity = CustodyIdentity.of(custody, "owner_inventory");
        DesiredClaim inputClaim = new DesiredClaim(inputDemand, "smelt", 1, false,
                DesiredClaim.Mode.CONSUME, DesiredClaim.DurableLifecycle.PLANNED,
                DesiredClaim.ProductionState.PENDING_PRODUCTION, identity,
                new DesiredClaim.Lifetime(1, 1), inputDemand.selector().species(),
                List.of(inputBindingId), 0L);
        DesiredClaim fuelClaim = new DesiredClaim(fuelDemand, "smelt", 1, false,
                DesiredClaim.Mode.CONSUME, DesiredClaim.DurableLifecycle.PLANNED,
                DesiredClaim.ProductionState.EXPECTED_LIVE, identity,
                new DesiredClaim.Lifetime(1, 1), fuelDemand.selector().species(),
                List.of(fuelBindingId), 0L);
        UUID mineAttempt = UUID.randomUUID();
        RecoveryCheckpoint current = new RecoveryCheckpoint(UUID.randomUUID(), 0, "mine",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, mineAttempt, DEADLINE_MS, 400L,
                "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainTicket ticket = new ChainTicket(new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(),
                "minecraft:test_world", "minecraft:overworld", "test_origin", "test_authority"),
                new ChainTicket.BudgetGroup(CREATED_MS, 1L, DEADLINE_MS, 400L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, "mine", null, current, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(inputClaim, fuelClaim), List.of(), List.of(),
                        null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.RUNNING, 0L, UUID.randomUUID(),
                        UUID.randomUUID(), DEADLINE_MS, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
        RecoveryCheckpoint complete = new RecoveryCheckpoint(UUID.randomUUID(), 0, "mine",
                RecoveryCheckpoint.Phase.COMPLETE, mineAttempt, DEADLINE_MS, 399L,
                "playerengine:test_checkpoint", 1, Map.of(), List.of());
        StepBoundaryRecord boundary = new StepBoundaryRecord(UUID.randomUUID(), 0L, "mine", 0,
                StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE, complete, "0".repeat(64));
        UUID nextAttempt = UUID.randomUUID();
        RecoveryCheckpoint nextCheckpoint = new RecoveryCheckpoint(UUID.randomUUID(), 1, "smelt",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, nextAttempt, DEADLINE_MS, 399L,
                "playerengine:test_checkpoint", 1, Map.of(), List.of());
        ChainResumeRuntimePort.PreparedTask nextTask = new ChainResumeRuntimePort.PreparedTask(
                operationId, executionId, "smelt", nextAttempt, UUID.randomUUID(),
                ChainResumeRuntimePort.TaskKind.ORIGINAL, nextCheckpoint);
        return new Fixture(ticket, smelt, inputClaim, fuelClaim, input, fuel, nextAttempt,
                nextTask, boundary, nextCheckpoint);
    }

    private static void assertCursorAndLifecycle(
            ChainTicket ticket,
            int cursor,
            DesiredClaim.DurableLifecycle lifecycle
    ) {
        require(ticket.checkpoint().current().cursor() == cursor,
                "unexpected durable cursor " + ticket.checkpoint().current().cursor());
        require(ticket.claims().desiredClaims().stream().allMatch(claim ->
                        claim.lifecycle() == lifecycle),
                "claims/checkpoint were durably skewed");
    }

    private static ChainTicketStore store(Path root, RecoveryFaultInjector faults) {
        return new ChainTicketStore(root, Runnable::run, faults, () -> CREATED_MS + 1L,
                "step-activation-selftest", ticket -> null);
    }

    private static ChainTicket establishLiveRevision(
            ChainTicketStore store,
            OperationMutationGate gate,
            Fixture fixture
    ) throws Exception {
        TicketMutationResult revisionResult = await(store.compareAndSetAsync(
                fixture.ticket.operationId(),
                ChainTicketStore.ExpectedVersion.of(fixture.ticket),
                (current, nonce) -> current.journalRevision(
                        current.checkpoint(), current.claims(), current.recovery(), nonce),
                gate));
        require(revisionResult.committed(),
                "reconciliation fixture live revision did not commit");
        ChainTicket revisionOne = revisionResult.publishedTicket();
        require(revisionOne.recordRevision() >= 1L,
                "reconciliation fixture did not establish a durable live revision");
        return revisionOne;
    }

    private static void openGate(OperationMutationGate gate, ChainTicket ticket) {
        OperationMutationGate.GateToken token = gate.close();
        OperationMutationGate.OpenPermit permit = new OperationMutationGate.OpenPermit(
                ticket.operationId(), ticket.state(), ticket.recordRevision(),
                ticket.ownership().leaseOwner(), ticket.recordNonce(), UUID.randomUUID(),
                ticket.checkpoint().current().attemptId(), true);
        require(gate.tryOpen(token, permit, RecoveryFaultInjector.NONE),
                "reconciliation fixture could not open its live operation gate");
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10L, TimeUnit.SECONDS);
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
            StepRecoveryContract smeltStep,
            DesiredClaim inputClaim,
            DesiredClaim fuelClaim,
            ResourceKey inputResource,
            ResourceKey fuelResource,
            UUID nextAttempt,
            ChainResumeRuntimePort.PreparedTask nextTask,
            StepBoundaryRecord boundary,
            RecoveryCheckpoint nextCheckpoint
    ) {}

    private record Scenario(
            Fixture fixture,
            ClaimBackedReservationService service,
            DurableStepActivationHandoff handoff,
            ChainTicket.ClaimGroup activatedClaims
    ) {}

    private static final class ArmableWriteFault implements RecoveryFaultInjector {
        private boolean armed;

        private void arm() {
            armed = true;
        }

        @Override public void at(Hook hook, UUID attemptId) throws InjectedFault {
            if (armed && hook == Hook.BEFORE_TICKET_WRITE) {
                armed = false;
                throw new InjectedFault(hook, attemptId);
            }
        }
    }

    private static final class BlockingWriteFault implements RecoveryFaultInjector {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private boolean armed;

        private void arm() {
            armed = true;
        }

        private boolean awaitEntered() throws InterruptedException {
            return entered.await(5L, TimeUnit.SECONDS);
        }

        private void release() {
            release.countDown();
        }

        @Override public void at(Hook hook, UUID attemptId) throws InjectedFault {
            if (!armed || hook != Hook.BEFORE_TICKET_WRITE) return;
            armed = false;
            entered.countDown();
            try {
                if (!release.await(5L, TimeUnit.SECONDS)) {
                    throw new InjectedFault(hook, attemptId);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InjectedFault(hook, attemptId);
            }
        }
    }
}
