package com.player2.playerengine.agentic.resume;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutorSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildReconstructionAuthority;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildTerminalLeaseGate;
import com.player2.playerengine.agentic.resume.minecraft.RetainedTerminalClaimReleaseSelfTest;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;

/** Executable pure coverage for the schematic recovery contract and its adjacent durable ledgers. */
public final class SchematicBuildRecoveryRuntimeSelfTest {
    private static final String HASH =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private SchematicBuildRecoveryRuntimeSelfTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("SchematicBuildRecoveryRuntimeSelfTest: OK");
    }

    public static void runAll() throws Exception {
        canonicalContractRoundTripAndDrift();
        protocolRegistrationIsCanonical();
        stableFactoryRegistrationIsServerStartOnly();
        reconstructionSeedIsBoundedAndDimensionFenced();
        terminalLeaseReleaseWaitsForOutboxAndIsIdempotent();
        frozenDimensionsAreBounded();
        retainedPostClaimWaitsForMaterialRehydration();
        captureProjectionCarriesReceiptOwnership();
        checkpointCasPublishesBeforeEffect();
        checkpointAdmissionFailsClosedOnWriteOutage();
        startupAuthenticationIsFailClosed();
        retainedReattachRegistrationFailureCleansRuntime();

        // Drive the shared coordinator admission/CAS, retained handoff, deadline, and orderly
        // shutdown paths.  The schematic-specific executable fixtures above cover the contract,
        // authority, material fence, receipt ownership, and write-outage seams; the real
        // task/world/inventory callback matrix remains the central task integrator's seam.
        ChainResumeCoordinatorSelfTest.runAll();

        // These existing executable suites cover the shared codec/quarantine, before/after-CAS,
        // authority reuse, terminal claim release, and exactly-once outbox ledgers used by this
        // bridge.  Keeping the calls here makes the schematic runtime self-test standalone.
        ChainTicketStoreSelfTest.runAll();
        RecoveryFaultMatrixSelfTest.runAll();
        ClaimAllocatorSelfTest.runAll();
        RetainedTerminalClaimReleaseSelfTest.runAll();
        TicketOutboxDispatcherSelfTest.runAll();
    }

    private static void canonicalContractRoundTripAndDrift() {
        SchematicBuildRecoveryContract.FrozenSpec frozen = frozen();
        StepRecoveryContract contract = SchematicBuildRecoveryContract.step(
                "schematic", frozen, List.of(), List.of(), List.of(), RetryContract.none());
        require(contract.canonicalArgs().size() == 16, "schematic args are not fully frozen");
        require(SchematicBuildRecoveryContract.FrozenSpec.fromContract(contract).equals(frozen),
                "schematic canonical args did not round-trip");
        require(frozen.matchesWireArgs(frozen.canonicalWireArgs()),
                "schematic wire args did not round-trip");
        Map<String, String> wireDrift = new java.util.LinkedHashMap<>(frozen.canonicalWireArgs());
        wireDrift.put("rotation", "east");
        require(!frozen.matchesWireArgs(wireDrift), "live plan argument drift was accepted");
        Map<String, TypedValue> drifted = new java.util.LinkedHashMap<>(contract.canonicalArgs());
        drifted.put("catalog_generation", new TypedValue.TokenValue("different_generation"));
        StepRecoveryContract changed = new StepRecoveryContract(
                contract.stepId(), contract.order(), contract.kind(), contract.codecVersion(), drifted,
                contract.inputs(), contract.outputs(), contract.worldEffects(), contract.replayClass(),
                contract.retry(), contract.checkpointCodecId(), contract.reconcilerId());
        require(!frozen.matches(changed), "catalog identity drift was accepted");
        try {
            Map<String, TypedValue> unknown = new java.util.LinkedHashMap<>(contract.canonicalArgs());
            unknown.remove("rotation");
            unknown.put("unknown", new TypedValue.TokenValue("x"));
            StepRecoveryContract unknownContract = new StepRecoveryContract(
                    contract.stepId(), contract.order(), contract.kind(),
                    contract.codecVersion(), unknown, contract.inputs(), contract.outputs(),
                    contract.worldEffects(), contract.replayClass(), contract.retry(),
                    contract.checkpointCodecId(), contract.reconcilerId());
            SchematicBuildRecoveryContract.FrozenSpec.fromContract(unknownContract);
            throw new AssertionError("unknown schematic canonical argument accepted");
        } catch (IllegalArgumentException expected) {
            // Replacing one known field keeps the generic 16-field limit satisfied, proving that
            // the schematic projection itself rejects unknown executable fields.
        }
    }

    private static void frozenDimensionsAreBounded() {
        try {
            new SchematicBuildRecoveryContract.Dimensions(128, 128, 16);
        } catch (RuntimeException invalid) {
            throw new AssertionError("catalog-cap schematic dimensions rejected", invalid);
        }
        try {
            new SchematicBuildRecoveryContract.Dimensions(1000, 1000, 1000);
            throw new AssertionError("1000^3 schematic fixture escaped catalog caps");
        } catch (IllegalArgumentException expected) { }
        try {
            new SchematicBuildRecoveryContract.Dimensions(129, 1, 1);
            throw new AssertionError("axis-over-cap schematic dimension accepted");
        } catch (IllegalArgumentException expected) { }
        try {
            new SchematicBuildRecoveryContract.Dimensions(128, 128, 17);
            throw new AssertionError("volume-over-cap schematic dimension accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void protocolRegistrationIsCanonical() {
        RecoveryProtocolRegistry protocols = RecoveryProtocolRegistry.standard();
        require(protocols.contains(SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                        RecoveryProtocol.Capability.CHECKPOINT_CODEC),
                "schematic checkpoint protocol was not registered");
        require(protocols.contains(SchematicBuildRecoveryContract.RECONCILER_ID,
                        RecoveryProtocol.Capability.RECONCILER),
                "schematic reconciler protocol was not registered");
    }

    private static void stableFactoryRegistrationIsServerStartOnly() {
        SchematicBuildKeyedStepExecutorSelfTest.factoryRegistrationIsServerStartOnly();
    }

    private static void terminalLeaseReleaseWaitsForOutboxAndIsIdempotent() {
        ClaimAuthorityRegistry registry = new ClaimAuthorityRegistry();
        UUID operationId = UUID.randomUUID();
        ClaimAuthorityRegistry.AuthorityLease lease = registry.select(operationId,
                UUID.randomUUID(), ClaimAuthorityRegistry.ReservationMode.DURABLE_CLAIMS).lease();
        SchematicBuildTerminalLeaseGate gate = new SchematicBuildTerminalLeaseGate(registry, lease);
        require(!gate.finishAfterOutbox() && registry.owns(lease),
                "outbox completion released claims before durable claim release");
        require(gate.markClaimsReleased() && gate.authorityReleased()
                        && !registry.owns(lease),
                "terminal gate did not release authority after both durable fences");

        ClaimAuthorityRegistry.AuthorityLease replacement = registry.select(operationId,
                UUID.randomUUID(), ClaimAuthorityRegistry.ReservationMode.DURABLE_CLAIMS).lease();
        gate.markClaimsReleased();
        gate.finishAfterOutbox();
        require(registry.owns(replacement),
                "duplicate terminal callbacks released a replacement lease");
        registry.release(replacement);

        CompletionOwnerRegistry owners = new CompletionOwnerRegistry(RecoveryFaultInjector.NONE);
        UUID ownerKey = UUID.randomUUID();
        AtomicInteger callbacks = new AtomicInteger();
        require(owners.registerInactive(ownerKey, ignored -> callbacks.incrementAndGet()),
                "terminal callback owner registration failed");
        UUID attemptId = UUID.randomUUID();
        require(owners.compareAndSet(ownerKey, CompletionOwnerRegistry.OwnerState.INACTIVE,
                        CompletionOwnerRegistry.OwnerState.RUNNER_OWNED, attemptId)
                        == CompletionOwnerRegistry.CasResult.CHANGED,
                "terminal callback runner ownership was not fenced");
        require(owners.compareAndSet(ownerKey, CompletionOwnerRegistry.OwnerState.RUNNER_OWNED,
                        CompletionOwnerRegistry.OwnerState.TICKET_OWNED, attemptId)
                        == CompletionOwnerRegistry.CasResult.CHANGED,
                "terminal callback ticket ownership was not fenced");
        ChainTicket.TerminalOutcome outcome = new ChainTicket.TerminalOutcome(
                ChainTicketState.FAILED, "fixture_failure", 1L);
        require(owners.fire(ownerKey, CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                        outcome, attemptId) == CompletionOwnerRegistry.FireResult.FIRED,
                "terminal callback did not fire");
        require(owners.fire(ownerKey, CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                        outcome, attemptId) == CompletionOwnerRegistry.FireResult.ALREADY_FIRED
                        && callbacks.get() == 1,
                "terminal callback/outbox fixture fired more than once");
    }

    private static void reconstructionSeedIsBoundedAndDimensionFenced() {
        SchematicBuildReconstructionAuthority.ReconstructionSeed wrongDimension =
                new SchematicBuildReconstructionAuthority.ReconstructionSeed(
                        "playerengine:test-site",
                        frozen().catalogGeneration(), frozen().payloadHash(),
                        frozen().semanticHash(), frozen().orientedHash(),
                        List.of(new SchematicBuildReconstructionAuthority.Position(
                                "minecraft:the_nether", 1, 2, 3)), List.of());
        try {
            wrongDimension.validateFor(frozen());
            throw new AssertionError("reconstruction position dimension drift was accepted");
        } catch (IllegalArgumentException expected) { }
        try {
            new SchematicBuildReconstructionAuthority.ReconstructionSeed(
                    "playerengine:test-site",
                    frozen().catalogGeneration(), frozen().payloadHash(),
                    frozen().semanticHash(), frozen().orientedHash(),
                    java.util.Collections.nCopies(
                            RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION + 1,
                            new SchematicBuildReconstructionAuthority.Position(
                                    "minecraft:overworld", 1, 2, 3)), List.of());
            throw new AssertionError("unbounded reconstruction positions were accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void retainedPostClaimWaitsForMaterialRehydration() {
        UUID operationId = UUID.randomUUID();
        SchematicMaterialAuthorityView view = SchematicMaterialAuthorityView.beforeClaims(
                operationId, List.of(), 0L);
        require(!view.readyForPostClaimEffect(), "pre-claim view authorized a post-claim effect");
        RecoveryCheckpoint buildLayer = new RecoveryCheckpoint(
                UUID.randomUUID(), 0, "schematic", RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                UUID.randomUUID(), 1L, 1L, SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION,
                Map.of("phase", new TypedValue.TokenValue("BUILD_LAYER")), List.of());
        require(SchematicMaterialAuthorityView.requiresPostClaimAuthority(buildLayer),
                "BUILD_LAYER checkpoint did not require material rehydration");
        require(!SchematicMaterialAuthorityView.permitsRetainedTask(
                        buildLayer, List.of(), view),
                "post-claim retained ticket ran with an empty, pre-claim authority view");
        ReconciliationReport report = new ReconciliationReport(
                0L, List.of(), List.of(), List.of(), List.of(),
                new InventoryDigest(0L, InventoryDigest.Freshness.FRESH, HASH, 0, 0L, 0L),
                ReconciliationReport.Freshness.FRESH);
        SchematicMaterialAuthorityView rehydrated = new SchematicMaterialAuthorityView(
                operationId, List.of(), report, 0L,
                SchematicMaterialAuthorityView.RestorePhase.POST_CLAIM_READY,
                "material_authority_rehydrated");
        require(SchematicMaterialAuthorityView.permitsRetainedTask(
                        buildLayer, List.of(), rehydrated),
                "rehydrated material authority did not release the retained-task fence");
        try {
            new SchematicMaterialAuthorityView(view.operationId(), List.of(), null, 0L,
                    SchematicMaterialAuthorityView.RestorePhase.POST_CLAIM_READY,
                    "material_authority_rehydrated");
            throw new AssertionError("post-claim view without live custody was accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void captureProjectionCarriesReceiptOwnership() {
        UUID operationId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(
                UUID.randomUUID(), 0, "schematic", RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                attemptId, 1_000L, 10L, SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION, Map.of(), List.of());
        ResourceReceipt receipt = new ResourceReceipt(
                UUID.randomUUID(), attemptId, "schematic", 0L,
                new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                        new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2), HASH, HASH));
        SchematicBuildRecoveryTask.SchematicBuildRecoveryProjection projection =
                new SchematicBuildRecoveryTask.SchematicBuildRecoveryProjection(
                        operationId, frozen(), checkpoint, List.of(receipt), List.of(HASH),
                        SchematicMaterialAuthorityView.beforeClaims(operationId, List.of(), 0L));
        require(projection.receiptOwnership().size() == 1
                        && projection.receiptOwnership().get(0).operationId().equals(operationId)
                        && projection.receiptOwnership().get(0).attemptId().equals(attemptId),
                "capture projection did not carry operation/attempt receipt ownership");
        try {
            new SchematicBuildRecoveryTask.SchematicBuildRecoveryProjection(
                    operationId, frozen(), checkpoint, List.of(receipt), List.of(HASH),
                    SchematicMaterialAuthorityView.beforeClaims(operationId, List.of(), 0L),
                    List.of(new SchematicBuildRecoveryTask.ReceiptOwnership(
                            UUID.randomUUID(), receipt.stepId(), receipt.attemptId(), receipt.receiptId())));
            throw new AssertionError("receipt operation drift escaped projection fence");
        } catch (IllegalArgumentException expected) { }
    }

    private static void startupAuthenticationIsFailClosed() {
        require(!SchematicBuildRecoveryContract.isAuthenticated(null),
                "null startup ticket authenticated");
        SchematicBuildRecoveryContract.FrozenSpec frozen = frozen();
        ChainTicket active = authenticatedTicket(frozen, frozen.dimensionId(),
                "playerengine:test-world");
        require(SchematicBuildRecoveryContract.isAuthenticated(active),
                "authenticated schematic ticket was rejected");
        ChainTicket retained = active.startupCandidate(10L, UUID.randomUUID());
        require(retained.state() == ChainTicketState.WAITING_CONTEXT,
                "schematic startup did not wait for exact live owner");
        require(retained.operationId().equals(active.operationId())
                        && retained.identity().executionId().equals(active.identity().executionId())
                        && retained.identity().completionReceiptId()
                        .equals(active.identity().completionReceiptId()),
                "schematic startup changed durable lineage identity");
        require(SchematicBuildRecoveryContract.matchesLiveIdentity(retained,
                        retained.identity().ownerUuid(), retained.identity().botUuid(),
                        retained.identity().worldId(), retained.identity().dimensionId()),
                "exact live identity fence rejected the retained owner");
        require(!SchematicBuildRecoveryContract.matchesLiveIdentity(retained,
                        UUID.randomUUID(), retained.identity().botUuid(),
                        retained.identity().worldId(), retained.identity().dimensionId()),
                "owner drift passed retained identity fence");
        require(!SchematicBuildRecoveryContract.matchesLiveIdentity(retained,
                        retained.identity().ownerUuid(), retained.identity().botUuid(),
                        retained.identity().worldId(), "minecraft:the_nether"),
                "dimension drift passed retained identity fence");
        require(SchematicBuildRecoveryContract.beforeOriginalDeadline(retained, 10L),
                "retained ticket deadline was not preserved");
        require(!SchematicBuildRecoveryContract.beforeOriginalDeadline(retained,
                        retained.budget().absoluteHardDeadlineEpochMs()),
                "retained ticket renewed its original deadline");

        for (ChainTicketState restartSafe : SchematicBuildRecoveryContract.restartReattachStates()) {
            ChainTicket candidate = withState(active, restartSafe);
            require(candidate.startupCandidate(10L, UUID.randomUUID()).state()
                            == ChainTicketState.WAITING_CONTEXT,
                    "restart-safe state was not retained: " + restartSafe);
        }
        for (ChainTicketState sameProcessOnly : List.of(
                ChainTicketState.PLAN_ACCEPTING, ChainTicketState.QUIESCING,
                ChainTicketState.HANDOFF_PREPARED, ChainTicketState.HANDOFF_OWNED,
                ChainTicketState.INTERRUPTION_ACTIVE)) {
            ChainTicket candidate = withState(active, sameProcessOnly);
            require(SchematicBuildRecoveryContract.isSameProcessOnly(candidate),
                    "same-process state was not classified explicitly: " + sameProcessOnly);
            ChainTicketState expected = candidate.state().startupDisposition()
                    == ChainTicketState.StartupDisposition.FAIL_BEFORE_START
                    ? ChainTicketState.FAILED : ChainTicketState.ORPHANED;
            require(candidate.startupCandidate(10L, UUID.randomUUID()).state()
                            == expected,
                    "same-process state was reattached: " + sameProcessOnly);
        }
    }

    private static void retainedReattachRegistrationFailureCleansRuntime() throws Exception {
        Path root = Files.createTempDirectory("schematic-reattach-registration-");
        AtomicInteger callbacks = new AtomicInteger();
        try {
            ChainTicket source = authenticatedTicket(frozen(), "minecraft:overworld",
                    "playerengine:reattach-selftest");
            OperationMutationGate gate = new OperationMutationGate(source.operationId());
            try (ChainTicketStore bootstrap = new ChainTicketStore(root, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-reattach-selftest", ticket -> null)) {
                ChainTicket accepting = accepting(source);
                TicketMutationResult created = bootstrap.createAsync(accepting, gate)
                        .toCompletableFuture().join();
                require(created.committed(), "retained reattach fixture create failed");
                ChainTicket persisted = bootstrap.get(source.operationId()).orElseThrow();
                TicketMutationResult running = bootstrap.compareAndSetAsync(source.operationId(),
                        ChainTicketStore.ExpectedVersion.of(persisted),
                        (current, nonce) -> current.advanceStateAndLease(
                                ChainTicketState.RUNNING, UUID.randomUUID(),
                                current.budget().absoluteHardDeadlineEpochMs(), nonce), gate)
                        .toCompletableFuture().join();
                require(running.committed(), "retained reattach fixture RUNNING transition failed");
            }

            try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-reattach-selftest", ticket -> null)) {
                ChainTicketStore.StartupReport startup = store.loadAtStartupAsync()
                        .toCompletableFuture().join();
                require(startup.success() && startup.loadedTickets() == 1
                                && startup.quarantinedTickets() == 0,
                        "retained reattach startup scan failed");
                ChainTicket retained = store.get(source.operationId()).orElseThrow();
                require(retained.state() == ChainTicketState.WAITING_CONTEXT,
                        "retained reattach fixture did not publish WAITING_CONTEXT");

                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(
                        store, new ChainResumeCoordinatorSelfTest.FakePort(),
                        RecoveryFaultInjector.NONE);
                UUID ownerKey = retained.ownership().completionOwnerKey();
                require(runtime.completionOwners().registerInactive(ownerKey,
                        ignored -> callbacks.incrementAndGet()),
                        "pre-registration callback owner fixture failed");
                ChainResumeCoordinator.Result rejected = runtime.reattachOriginalAsync(
                        retained, ignored -> callbacks.incrementAndGet(), 2L)
                        .toCompletableFuture().join();
                require(rejected.status() == ChainResumeCoordinator.Status.REJECTED
                                && "reattach_identity_in_use".equals(rejected.reasonToken()),
                        "retained reattach owner rejection was not surfaced");
                require(runtime.runtimes().get(source.operationId()).isEmpty(),
                        "rejected retained reattach stranded a coordinator runtime entry");
                require(store.get(source.operationId()).orElseThrow().state()
                                == ChainTicketState.WAITING_CONTEXT,
                        "rejected retained reattach changed the durable ticket unexpectedly");
                require(callbacks.get() == 0,
                        "rejected retained reattach invoked a synthetic terminal callback");
                require(runtime.completionOwners().removeInactive(ownerKey),
                        "pre-registration owner fixture did not clean up");
                ChainResumeCoordinator.Result reattached = runtime.reattachOriginalAsync(
                        retained, ignored -> callbacks.incrementAndGet(), 3L)
                        .toCompletableFuture().join();
                require(reattached.committed()
                                && runtime.runtimes().get(source.operationId()).isPresent(),
                        "retained reattach did not recover after the owner cleanup");
                ChainResumeCoordinator.Result cancelled = runtime.cancelAsync(
                        source.operationId(), "fixture_cleanup", 4L)
                        .toCompletableFuture().join();
                require(cancelled.committed()
                                && runtime.runtimes().get(source.operationId()).isEmpty()
                                && callbacks.get() == 1,
                        "reattached runtime did not clean up with one terminal callback");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void checkpointCasPublishesBeforeEffect() throws Exception {
        Path root = Files.createTempDirectory("schematic-recovery-runtime-");
        try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                RecoveryFaultInjector.NONE, System::currentTimeMillis, "schematic-selftest",
                ticket -> null)) {
            ChainTicket initial = authenticatedTicket(frozen(), "minecraft:overworld",
                    "playerengine:schematic-selftest");
            OperationMutationGate gate = new OperationMutationGate(initial.operationId());
            ChainTicket expected = createRunning(store, initial, gate);
            openGate(gate, expected);
            SchematicBuildCheckpointAuthority authority = new SchematicBuildCheckpointAuthority(
                    store, gate, expected.operationId(), expected.identity().executionId());
            require(authority.isDurableAuthority(),
                    "schematic checkpoint authority was not marked durable");
            RecoveryCheckpoint before = expected.checkpoint().current();
            RecoveryCheckpoint next = new RecoveryCheckpoint(
                    UUID.randomUUID(), before.cursor(), before.activeStepId(),
                    RecoveryCheckpoint.Phase.MUTATING, before.attemptId(),
                    before.hardDeadlineEpochMs(), before.remainingActiveTickBudget() - 1L,
                    before.checkpointCodecId(), before.checkpointCodecVersion(),
                    Map.of("phase", new TypedValue.TokenValue("BUILD_LAYER")), List.of());
            RecoveryRetryBudget.Update spent = expected.recovery().retryBudget()
                    .spendActiveTicks(1L, 1L);
            ChainTicket.RecoveryGroup nextRecovery = new ChainTicket.RecoveryGroup(
                    expected.recovery().overlay(), spent.budget(),
                    expected.recovery().nextEligibleTick(), "schematic_checkpoint_published");
            AtomicBoolean effectRan = new AtomicBoolean();
            SchematicBuildCheckpointFence.EffectResult<String> applied =
                    authority.afterAcknowledgedAsync(
                            expected, next, List.of(), List.of(HASH), nextRecovery,
                            () -> {
                                effectRan.set(true);
                                return CompletableFuture.completedFuture("published-effect");
                            }).toCompletableFuture().join();
            require(applied.applied() && effectRan.get(),
                    "schematic effect did not wait for the checkpoint publication: "
                            + applied.status() + "/" + applied.reasonToken());
            require(store.get(initial.operationId()).orElseThrow().checkpoint().current().equals(next),
                    "published schematic checkpoint was not durable before effect");

            ChainTicket boundExpected = store.get(initial.operationId()).orElseThrow();
            SchematicBuildCheckpointAuthority.Bound boundAuthority =
                    new SchematicBuildCheckpointAuthority(store, gate, boundExpected.operationId(),
                            boundExpected.identity().executionId(), boundExpected).bound();
            openGate(gate, boundExpected);
            AtomicBoolean boundEffectRan = new AtomicBoolean();
            SchematicBuildCheckpointFence.EffectResult<String> boundApplied =
                    boundAuthority.afterAcknowledgedAsync(
                            next, List.of(), List.of(HASH), nextRecovery,
                            () -> {
                                boundEffectRan.set(true);
                                return CompletableFuture.completedFuture("bound-effect");
                            }).toCompletableFuture().join();
            require(boundApplied.applied() && boundEffectRan.get(),
                    "bound checkpoint authority did not own the acknowledged ticket version");

            AtomicBoolean staleEffectRan = new AtomicBoolean();
            openGate(gate, boundExpected);
            SchematicBuildCheckpointFence.EffectResult<String> rejected =
                    SchematicBuildCheckpointFence.afterAcknowledgedAsync(
                            store, expected, next, List.of(), List.of(HASH), gate, nextRecovery,
                            () -> {
                                staleEffectRan.set(true);
                                return CompletableFuture.completedFuture("must-not-run");
                            }).toCompletableFuture().join();
            require(!rejected.applied() && !staleEffectRan.get(),
                    "stale schematic checkpoint fence ran an effect");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void checkpointAdmissionFailsClosedOnWriteOutage() throws Exception {
        AtomicBoolean outage = new AtomicBoolean();
        RecoveryFaultInjector faults = (hook, attemptId) -> {
            if (outage.get() && hook == RecoveryFaultInjector.Hook.BEFORE_TICKET_ACK) {
                throw new RecoveryFaultInjector.InjectedFault(hook, attemptId);
            }
        };
        Path root = Files.createTempDirectory("schematic-recovery-outage-");
        try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run, faults,
                System::currentTimeMillis, "schematic-outage-selftest", ticket -> null)) {
            ChainTicket initial = authenticatedTicket(frozen(), "minecraft:overworld",
                    "playerengine:schematic-outage");
            OperationMutationGate gate = new OperationMutationGate(initial.operationId());
            ChainTicket expected = createRunning(store, initial, gate);
            openGate(gate, expected);
            SchematicBuildCheckpointAuthority authority = new SchematicBuildCheckpointAuthority(
                    store, gate, expected.operationId(), expected.identity().executionId());
            RecoveryCheckpoint before = expected.checkpoint().current();
            RecoveryCheckpoint next = new RecoveryCheckpoint(
                    UUID.randomUUID(), before.cursor(), before.activeStepId(),
                    RecoveryCheckpoint.Phase.COMPLETE, before.attemptId(),
                    before.hardDeadlineEpochMs(), before.remainingActiveTickBudget(),
                    before.checkpointCodecId(), before.checkpointCodecVersion(),
                    Map.of("phase", new TypedValue.TokenValue("FINALIZE")), List.of());
            ChainTicket.RecoveryGroup nextRecovery = expected.recovery();
            outage.set(true);
            AtomicBoolean terminalRan = new AtomicBoolean();
            SchematicBuildCheckpointFence.EffectResult<String> failed =
                    authority.afterDurableAsync(
                            expected, next, List.of(), List.of(HASH), nextRecovery,
                            () -> {
                                terminalRan.set(true);
                                return CompletableFuture.completedFuture("must-wait");
                            }).toCompletableFuture().join();
            require(!failed.applied() && !terminalRan.get(),
                    "terminal continuation ran during a durable receipt outage");
            SchematicBuildCheckpointFence.TerminalAdmission admission =
                    authority.admitTerminalAsync(
                            expected, next, List.of(), List.of(HASH), nextRecovery)
                            .toCompletableFuture().join();
            require(admission.status() == SchematicBuildCheckpointFence.AdmissionStatus.RETRY,
                    "closed mutation gate did not fail closed for retry");
            require(store.get(initial.operationId()).orElseThrow().checkpoint().current().equals(before),
                    "failed receipt admission changed the published checkpoint");

            openGate(gate, expected);
            SchematicBuildCheckpointFence.TerminalAdmission reconcile =
                    authority.admitTerminalAsync(
                            expected, next, List.of(), List.of(HASH), nextRecovery)
                            .toCompletableFuture().join();
            require(reconcile.status() == SchematicBuildCheckpointFence.AdmissionStatus.RECONCILE,
                    "durable outage was not surfaced as reconcile-required");
            outage.set(false);
            openGate(gate, expected);
            SchematicBuildCheckpointFence.TerminalAdmission retry =
                    authority.admitTerminalAsync(
                            expected, next, List.of(), List.of(HASH), nextRecovery)
                            .toCompletableFuture().join();
            require(retry.status() == SchematicBuildCheckpointFence.AdmissionStatus.RECONCILE
                            && retry.reasonToken().equals("durability_ambiguous"),
                    "retry did not retain the same root for durable reconciliation");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void openGate(OperationMutationGate gate, ChainTicket ticket) {
        OperationMutationGate.GateToken token = gate.close();
        OperationExecutionRegistry.LiveOwner owner = new OperationExecutionRegistry.LiveOwner(
                ticket.operationId(), ticket.identity().executionId(),
                ticket.checkpoint().current().attemptId(), UUID.randomUUID());
        require(gate.tryOpen(token, OperationMutationGate.OpenPermit.from(ticket, owner, 0L, true),
                        RecoveryFaultInjector.NONE),
                "schematic self-test could not open the durable mutation gate");
    }

    private static ChainTicket createRunning(
            ChainTicketStore store,
            ChainTicket runningCandidate,
            OperationMutationGate gate
    ) {
        ChainTicket accepting = new ChainTicket(
                runningCandidate.identity(), runningCandidate.budget(), runningCandidate.plan(),
                runningCandidate.checkpoint(), runningCandidate.claims(), runningCandidate.recovery(),
                new ChainTicket.OwnershipGroup(
                        ChainTicketState.PLAN_ACCEPTING, 0L, null, UUID.randomUUID(), 0L,
                        runningCandidate.ownership().completionOwnerKey()),
                runningCandidate.completion());
        TicketMutationResult created = store.createAsync(accepting, gate).toCompletableFuture().join();
        require(created.committed(), "schematic checkpoint fixture create failed: "
                + created.status() + "/" + created.reasonToken());
        ChainTicket persisted = store.get(accepting.operationId()).orElseThrow();
        TicketMutationResult started = store.compareAndSetAsync(
                accepting.operationId(), ChainTicketStore.ExpectedVersion.of(persisted),
                (current, nonce) -> current.advanceStateAndLease(
                        ChainTicketState.RUNNING, UUID.randomUUID(),
                        current.budget().absoluteHardDeadlineEpochMs(), nonce), gate)
                .toCompletableFuture().join();
        require(started.committed(), "schematic checkpoint fixture RUNNING transition failed");
        return started.publishedTicket();
    }

    private static ChainTicket authenticatedTicket(
            SchematicBuildRecoveryContract.FrozenSpec frozen,
            String dimensionId,
            String worldId
    ) {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        StepRecoveryContract contract = SchematicBuildRecoveryContract.step(
                "schematic", frozen, List.of(), List.of(), List.of(), RetryContract.none());
        long deadline = 1_000L;
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, List.of(contract), List.of(), deadline, 100L);
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0,
                contract.stepId(), RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(),
                deadline, 100L, contract.checkpointCodecId(), contract.codecVersion(),
                contract.canonicalArgs(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(), worldId,
                dimensionId, "test_origin", "test_authority");
        return new ChainTicket(identity, new ChainTicket.BudgetGroup(1L, 1L, deadline, 100L),
                new ChainTicket.PlanGroup(snapshot, 1L),
                new ChainTicket.CheckpointGroup(0, contract.stepId(), null, checkpoint, null,
                        List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.RUNNING, 1L, UUID.randomUUID(),
                        UUID.randomUUID(), deadline, UUID.randomUUID()),
                ChainTicket.CompletionGroup.empty());
    }

    static ChainTicket freshAcceptingTicket() {
        return accepting(authenticatedTicket(frozen(), "minecraft:overworld",
                "playerengine:schematic-admission-selftest"));
    }

    private static ChainTicket withState(ChainTicket source, ChainTicketState state) {
        UUID leaseOwner = state.isMutating() ? UUID.randomUUID() : null;
        long leaseExpiry = state.isMutating()
                ? source.budget().absoluteHardDeadlineEpochMs() : 0L;
        return new ChainTicket(source.identity(), source.budget(), source.plan(), source.checkpoint(),
                source.claims(), source.recovery(), new ChainTicket.OwnershipGroup(
                state, source.recordRevision() + 1L, leaseOwner, UUID.randomUUID(),
                        leaseExpiry, source.ownership().completionOwnerKey()), source.completion());
    }

    private static ChainTicket accepting(ChainTicket source) {
        return new ChainTicket(source.identity(), source.budget(), source.plan(), source.checkpoint(),
                source.claims(), source.recovery(), new ChainTicket.OwnershipGroup(
                ChainTicketState.PLAN_ACCEPTING, 0L, null, UUID.randomUUID(), 0L,
                source.ownership().completionOwnerKey()), source.completion());
    }

    private static SchematicBuildRecoveryContract.FrozenSpec frozen() {
        return new SchematicBuildRecoveryContract.FrozenSpec(
                "new_build", "catalog_generation_1", HASH, HASH, HASH,
                "waypoint_1", "in_progress_build", "minecraft:overworld",
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                "north", new SchematicBuildRecoveryContract.Dimensions(2, 3, 4),
                false, false, 4, true, HASH);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
