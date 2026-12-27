package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.ChainResumeCoordinator;
import com.player2.playerengine.agentic.resume.ChainResumeWorldRuntime;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;

import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketCodec;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.CanonicalSemanticHasher;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.OperationExecutionRegistry;
import com.player2.playerengine.agentic.resume.OperationGatedTask;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TicketMutationResult;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildResumeSelfTest;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicScaffoldLifetimeSelfTest;
import net.minecraft.world.level.block.Blocks;
import com.player2.playerengine.executor.TaskStepExecutorAdapterSelfTest;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.chains.UserTaskChain;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Executable coverage for the sealed schematic child capability and its monotonic FSM. */
public final class SchematicBuildKeyedStepExecutorSelfTest {
    private static final String HASH =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private SchematicBuildKeyedStepExecutorSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("SchematicBuildKeyedStepExecutorSelfTest: OK");
    }

    public static void runAll() {
        publicSurfaceCannotMintAuthority();
        rootIdentitySurvivesChildLifecycle();
        retryAndExceptionEnterReconcileAndSettleOnce();
        reconcileNotAppliedReauthorizesSameChild();
        terminalUnknownSettlesWithoutEffectCredit();
        terminalMarkerProjectionIsBoundedAndRestartAuthenticated();
        canonicalCheckpointCompactionIsAllOrNothing();
        legacyReceiptHistorySettlesWithoutOverflow();
        wrongBindingAndLiveEvidenceAreRejected();
        delayedSettleCoalescesAndQuiescenceIsExplicit();
        grantCloseRacesAreFenced();
        duplicateGrantAckIsIdempotentAcrossRestart();
        factoryRegistrationIsServerStartOnly();
        publishedChildRuntimeWriteAutomaticallyRearmsRoot();
        publishedChildWriteRearmsOnlyCurrentRoot();
        settledChildClosesDurableOperation();
    }

    private static void legacyReceiptHistorySettlesWithoutOverflow() {
        legacyReceiptHistorySettlesWithoutOverflow(false);
        legacyReceiptHistorySettlesWithoutOverflow(true);
    }

    private static void legacyReceiptHistorySettlesWithoutOverflow(boolean reconcile) {
        Path storeRoot = null;
        MinecraftChainResumeRuntimePort.SchematicChildRuntime childRuntime = null;
        SchematicBuildCheckpointAuthority authority = null;
        try {
            storeRoot = Files.createTempDirectory("schematic-receipt-capacity-");
            try (ChainTicketStore store = new ChainTicketStore(storeRoot, Runnable::run, RecoveryFaultInjector.NONE,
                    System::currentTimeMillis, "schematic-receipt-capacity", ticket -> null)) {
                ChainTicket initial = authenticatedTicket(System.currentTimeMillis() + 60_000L, "schematic_build");
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket running = createRunning(store, initial, gate);
                openGate(gate, running);
                require(MinecraftChainResumeRuntimePort.SchematicChildRuntime
                                .checkpointReceipts(running, null).isEmpty(),
                        "an empty initial checkpoint fabricated receipt evidence");
                AtomicReference<SchematicBuildKeyedStepExecutor.ChildKey> appliedKey = new AtomicReference<>();
                AtomicReference<ResourceReceipt> appliedEvidence = new AtomicReference<>();
                SchematicBuildRecoveryTask recoveryTask = schematicRecoveryTask(appliedKey, appliedEvidence,
                        new AtomicReference<>(), new AtomicReference<>());
                childRuntime = new MinecraftChainResumeRuntimePort.SchematicChildRuntime(
                        store, gate, running, recoveryTask, (source, published) -> openGate(gate, published));
                SchematicBuildKeyedStepExecutor.ServerTemplate base = SchematicBuildKeyedStepExecutor
                        .serverTemplate(childRuntime, childRuntime, childRuntime);
                authority = new SchematicBuildCheckpointAuthority(store, gate, running.operationId(),
                        running.identity().executionId(), running, base.serverGeneration());
                childRuntime.bindAuthority(authority);
                SchematicBuildKeyedStepExecutor.ServerTemplate template = base.withAuthority(authority);
                SchematicBuildCheckpointAuthority.CASGrant grant = authority.acknowledgeGrantAsync(
                        running.checkpoint().current(), List.of(), List.of(), running.recovery())
                        .toCompletableFuture().join().orElseThrow();
                childRuntime.bindGrant(grant);
                openGate(gate, store.get(running.operationId()).orElseThrow());
                SchematicBuildKeyedStepExecutor.Bound bound = SchematicBuildKeyedStepExecutor
                        .serverOwned(template).bindServer(
                                SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(template, grant));
                SchematicBuildKeyedStepExecutor.RootOwnedChild child = bound.openChild(
                        bound.childKey("place-receipt-27", UUID.randomUUID(), "place_unit"), task());
                require(child.begin().toCompletableFuture().join().acknowledged(),
                        "capacity fixture child intent was not durably acknowledged");
                ChainTicket intent = store.get(running.operationId()).orElseThrow();
                RecoveryCheckpoint intentCheckpoint = intent.checkpoint().current();
                List<ResourceReceipt> history = new ArrayList<>();
                for (int sequence = 0; sequence < 26; sequence++) {
                    history.add(new ResourceReceipt(UUID.randomUUID(), intentCheckpoint.attemptId(),
                            intentCheckpoint.activeStepId(), sequence, new ResourceReceipt.WorldMutation(
                            UUID.randomUUID(), new TypedValue.CoordinateValue("minecraft:overworld", sequence, 64, 2),
                            "0".repeat(64), "1".repeat(64))));
                }
                RecoveryCheckpoint unpadded = checkpointWithReceiptHistory(intentCheckpoint,
                        intentCheckpoint.state(), history);
                Map<String, TypedValue> legacyState = new LinkedHashMap<>(intentCheckpoint.state());
                String storage = ((TypedValue.TokenValue) legacyState.get("schematic_storage_snapshot")).value();
                // Match the reported 8,046-byte legacy checkpoint with 26 complete world receipts.
                int padding = 8046 - checkpointBytes(unpadded);
                require(padding >= 0 && storage.length() + padding <= 128,
                        "legacy checkpoint padding exceeds the typed token bound");
                legacyState.put("schematic_storage_snapshot", new TypedValue.TokenValue(
                        storage + "x".repeat(padding)));
                RecoveryCheckpoint legacyCheckpoint = checkpointWithReceiptHistory(
                        intentCheckpoint, legacyState, history);
                require(checkpointBytes(legacyCheckpoint) == 8046, "legacy checkpoint byte fixture drifted");
                ChainTicket legacyCandidate = ticketWithReceiptHistory(intent, legacyCheckpoint, history);
                TicketMutationResult legacyWrite = store.compareAndSetAsync(intent.operationId(),
                        ChainTicketStore.ExpectedVersion.of(intent), (stored, nonce) -> stored.journalRevision(
                                legacyCandidate.checkpoint(), stored.claims(), stored.recovery(), nonce), gate)
                        .toCompletableFuture().join();
                require(legacyWrite.committed(), "legacy receipt fixture did not reach durable storage");
                ChainTicket legacy = legacyWrite.publishedTicket();
                openGate(gate, legacy);
                require(childRuntime.refreshDurableTicket(legacy).orElseThrow().equals(legacy),
                        "child runtime could not adopt the legacy checkpoint");

                List<ResourceReceipt> missing = new ArrayList<>(history);
                missing.remove(0);
                ChainTicket missingLedger = ticketWithReceiptHistory(legacy, legacyCheckpoint, missing);
                expectThrows(IllegalArgumentException.class, () -> MinecraftChainResumeRuntimePort
                                .SchematicChildRuntime.checkpointReceipts(missingLedger, null),
                        "checkpoint compaction dropped a receipt absent from the durable ledger");
                List<ResourceReceipt> conflicting = new ArrayList<>(history);
                ResourceReceipt first = history.get(0);
                conflicting.set(0, new ResourceReceipt(first.receiptId(), first.attemptId(), first.stepId(),
                        first.sequence(), new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                        new TypedValue.CoordinateValue("minecraft:overworld", 0, 64, 2),
                        "0".repeat(64), "2".repeat(64))));
                ChainTicket conflictingLedger = ticketWithReceiptHistory(legacy, legacyCheckpoint, conflicting);
                expectThrows(IllegalArgumentException.class, () -> MinecraftChainResumeRuntimePort
                                .SchematicChildRuntime.checkpointReceipts(conflictingLedger, null),
                        "checkpoint compaction accepted a matching receipt ID with conflicting evidence");
                require(MinecraftChainResumeRuntimePort.SchematicChildRuntime.checkpointReceipts(legacy, null)
                                .equals(List.of(history.get(25))),
                        "a legacy pending child did not retain the latest acknowledged effect anchor");

                ResourceReceipt childEvidence = new ResourceReceipt(child.intent().receiptId(),
                        child.key().attemptId(), child.key().stepId(), 26L,
                        new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                                new TypedValue.CoordinateValue("minecraft:overworld", 26, 64, 2),
                                "0".repeat(64), "1".repeat(64)));
                ResourceReceipt rootEvidence = new ResourceReceipt(childEvidence.receiptId(),
                        legacyCheckpoint.attemptId(), legacyCheckpoint.activeStepId(),
                        childEvidence.sequence(), childEvidence.payload());
                List<ResourceReceipt> allReceipts = new ArrayList<>(history);
                allReceipts.add(rootEvidence);
                Map<String, TypedValue> appliedState = new LinkedHashMap<>(legacyState);
                appliedState.put("schematic_child_status", new TypedValue.TokenValue("applied"));
                expectThrows(IllegalArgumentException.class, () -> checkpointWithReceiptHistory(
                                legacyCheckpoint, appliedState, allReceipts),
                        "receipt 27 no longer reproduces the original checkpoint overflow");
                require(child.markEffectStarted(), "capacity fixture never entered its one effect window");
                appliedKey.set(child.key());
                appliedEvidence.set(childEvidence);
                SchematicBuildKeyedStepExecutor.ChildObservation observation =
                        SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(child.intent(),
                                SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED, childEvidence);
                SchematicBuildKeyedStepExecutor.JournalResult result = reconcile
                        ? childRuntime.reconcile(observation).toCompletableFuture().join()
                        : child.settle().toCompletableFuture().join();
                ChainTicketCodec codec = new ChainTicketCodec();
                require(result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        "receipt 27 failed to settle through the real child runtime");
                ChainTicket settled = store.get(legacy.operationId()).orElseThrow();
                require(settled.checkpoint().receiptLedger().equals(allReceipts)
                                && settled.checkpoint().current().settledReceipts().equals(List.of(rootEvidence))
                                && settled.identity().equals(legacy.identity()) && settled.budget().equals(legacy.budget())
                                && settled.checkpoint().current().checkpointId().equals(legacyCheckpoint.checkpointId())
                                && settled.checkpoint().current().hardDeadlineEpochMs()
                                == legacyCheckpoint.hardDeadlineEpochMs(),
                        "receipt compaction lost history, authority, deadline or the current effect");
                require(childRuntime.settle(SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                                child.intent(), SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_APPLIED, childEvidence))
                                .toCompletableFuture().join().resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                                && childRuntime.reconcile(observation).toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                                && store.get(legacy.operationId()).orElseThrow().checkpoint().receiptLedger().equals(allReceipts),
                        "repeat settlement or live reconciliation duplicated a retired receipt");
                ChainTicket loaded = codec.roundTripValidate(store.get(legacy.operationId()).orElseThrow());
                require(MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                                loaded.checkpoint().current(), loaded.operationId(), loaded.identity().executionId(),
                                loaded.recordRevision()), "compacted checkpoint lost restart authentication");
                RecoveryCheckpoint complete = SchematicBuildResumeSelfTest.completedRecoveryCheckpoint(
                        loaded.operationId(), loaded.identity().executionId(), loaded.checkpoint().current());
                require(complete.settledReceipts().equals(List.of(rootEvidence))
                                && complete.hardDeadlineEpochMs() == legacyCheckpoint.hardDeadlineEpochMs()
                                && loaded.checkpoint().receiptLedger().equals(allReceipts),
                        "terminal recovery capture re-expanded history or lost durable evidence");
                ResourceReceipt conflict = new ResourceReceipt(childEvidence.receiptId(), childEvidence.attemptId(),
                        childEvidence.stepId(), childEvidence.sequence(), first.payload());
                require(!childRuntime.reconcile(SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                                child.intent(), SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED, conflict))
                                .toCompletableFuture().join().acknowledged()
                                && store.get(legacy.operationId()).orElseThrow().equals(loaded),
                        "compaction accepted conflicting replay evidence under an existing receipt ID");
                SchematicBuildKeyedStepExecutor.RootOwnedChild next = bound.openChild(
                        bound.childKey("pending-after-compaction", UUID.randomUUID(), "place_unit"), task());
                require(next.begin().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED,
                        "compacted settlement did not authorize the next child");
                requireCheckpointAnchor(store, legacy.operationId(), rootEvidence, allReceipts);
                require(next.markEffectStarted() && next.settle().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED,
                        "next child did not journal UNKNOWN without fabricating effect evidence");
                requireCheckpointAnchor(store, legacy.operationId(), rootEvidence, allReceipts);
                require(childRuntime.reconcile(SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                                next.intent(), SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_NOT_APPLIED))
                                .toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED,
                        "next child could not journal its not-applied reconciliation");
                requireCheckpointAnchor(store, legacy.operationId(), rootEvidence, allReceipts);
                require(childRuntime.settle(SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                                next.intent(), SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_NOT_APPLIED))
                                .toCompletableFuture().join().resolution() == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        "not-applied settlement failed after checkpoint compaction");
                requireCheckpointAnchor(store, legacy.operationId(), rootEvidence, allReceipts);
            }
        } catch (Exception failure) {
            throw new AssertionError("legacy receipt capacity regression failed", failure);
        } finally {
            if (childRuntime != null) childRuntime.close();
            if (authority != null) authority.close();
            deleteTree(storeRoot, "legacy receipt capacity cleanup failed");
        }
    }

    private static void requireCheckpointAnchor(ChainTicketStore store, UUID operation,
                                               ResourceReceipt anchor, List<ResourceReceipt> ledger) {
        ChainTicket current = store.get(operation).orElseThrow();
        require(current.checkpoint().current().settledReceipts().equals(List.of(anchor))
                        && current.checkpoint().receiptLedger().equals(ledger),
                "pending, UNKNOWN or not-applied child lost the latest effect anchor or historical ledger");
    }

    private static int checkpointBytes(RecoveryCheckpoint checkpoint) {
        return CanonicalSemanticHasher.encodedCheckpointSize(checkpoint.checkpointId(), checkpoint.cursor(),
                checkpoint.activeStepId(), checkpoint.phase(), checkpoint.attemptId(), checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget(), checkpoint.checkpointCodecId(), checkpoint.checkpointCodecVersion(),
                checkpoint.state(), checkpoint.settledReceipts());
    }

    private static RecoveryCheckpoint checkpointWithReceiptHistory(
            RecoveryCheckpoint before, Map<String, TypedValue> state, List<ResourceReceipt> receipts) {
        return new RecoveryCheckpoint(before.checkpointId(), before.cursor(), before.activeStepId(), before.phase(),
                before.attemptId(), before.hardDeadlineEpochMs(), before.remainingActiveTickBudget(),
                before.checkpointCodecId(), before.checkpointCodecVersion(), state, receipts);
    }

    private static ChainTicket ticketWithReceiptHistory(
            ChainTicket before, RecoveryCheckpoint checkpoint, List<ResourceReceipt> ledger) {
        ChainTicket.CheckpointGroup group = before.checkpoint();
        return new ChainTicket(before.identity(), before.budget(), before.plan(), new ChainTicket.CheckpointGroup(
                group.originalResumeCursor(), group.originalResumeStepId(), group.lastStableBoundary(), checkpoint,
                group.suspendedExecutorState(), group.boundaryRecords(), ledger, group.frozenIdentityFingerprints()),
                before.claims(), before.recovery(), before.ownership(), before.completion());
    }

    private static void settledChildClosesDurableOperation() {
        Path storeRoot = null;
        AtomicReference<MinecraftChainResumeRuntimePort.SchematicChildRuntime> childRuntimeRef =
                new AtomicReference<>();
        SchematicBuildCheckpointAuthority authority = null;
        try {
            storeRoot = Files.createTempDirectory("schematic-receipt-terminal-");
            try (ChainTicketStore store = new ChainTicketStore(storeRoot, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-receipt-terminal", ticket -> null)) {
                UserTaskChain scheduler = detachedUserTaskChain();
                Task physicalRoot = new CompletedSchematicCaptureTask();
                AtomicInteger physicalCallbacks = new AtomicInteger();
                AtomicInteger callbacks = new AtomicInteger();
                AtomicReference<OperationGatedTask> rootRef = new AtomicReference<>();
                AtomicReference<ChainResumeRuntimePort.TickResult> terminalTick = new AtomicReference<>();
                ChainResumeRuntimePort port = (ChainResumeRuntimePort) Proxy.newProxyInstance(
                        ChainResumeRuntimePort.class.getClassLoader(),
                        new Class<?>[] { ChainResumeRuntimePort.class }, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "prepareInitial" -> {
                            ChainTicket ticket = (ChainTicket) args[0];
                            RecoveryCheckpoint checkpoint = ticket.checkpoint().current();
                            yield ChainResumeRuntimePort.Preparation.ok(new ChainResumeRuntimePort.PreparedTask(
                                    ticket.operationId(), ticket.identity().executionId(),
                                    checkpoint.activeStepId(), checkpoint.attemptId(), UUID.randomUUID(),
                                    ChainResumeRuntimePort.TaskKind.ORIGINAL, checkpoint));
                        }
                        case "installGatedRoot" -> {
                            OperationGatedTask root = (OperationGatedTask) args[0];
                            rootRef.set(root);
                            scheduler.runTask(null, physicalRoot, physicalCallbacks::incrementAndGet);
                            require(scheduler.bindDurableRoot(root, physicalRoot),
                                    "terminal fixture did not bind the exact scheduler root");
                            yield ChainResumeRuntimePort.PortResult.ok();
                        }
                        case "tick", "retryTerminalBoundary" -> terminalTick.get();
                        case "captureTerminalTruth" -> ChainResumeRuntimePort.TerminalTruthCapture.ready(
                                terminalTick.get().terminalTruth());
                        case "terminateGatedRoot" -> {
                            require(scheduler.detachForDurableTerminal(physicalRoot),
                                    "coordinator did not detach the completed physical root");
                            childRuntimeRef.get().close();
                            yield ChainResumeRuntimePort.PortResult.ok();
                        }
                        case "quiesce", "clearDerivedAllocations" -> ChainResumeRuntimePort.PortResult.ok();
                        default -> throw new AssertionError("unexpected closeout port call: " + method.getName());
                    };
                });
                ChainResumeWorldRuntime runtime = new ChainResumeWorldRuntime(store, port, RecoveryFaultInjector.NONE);
                ChainTicket candidate = terminalCaptureTicket(System.currentTimeMillis() + 60_000L);
                ChainTicket accepting = new ChainTicket(candidate.identity(), candidate.budget(),
                        candidate.plan(), candidate.checkpoint(), candidate.claims(), candidate.recovery(),
                        new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null,
                                UUID.randomUUID(), 0L, candidate.ownership().completionOwnerKey()), candidate.completion());
                ClaimAuthorityRegistry registry = new ClaimAuthorityRegistry();
                ClaimAuthorityRegistry.AuthorityLease lease = registry.select(accepting.operationId(),
                        UUID.randomUUID(), ClaimAuthorityRegistry.ReservationMode.DURABLE_CLAIMS).lease();
                SchematicBuildTerminalLeaseGate leaseGate = new SchematicBuildTerminalLeaseGate(registry, lease);
                require(runtime.acceptAsync(accepting, outcome -> {
                    require(store.get(accepting.operationId()).orElseThrow().state() == ChainTicketState.SUCCEEDED
                                    && outcome.truth() != null,
                            "terminal callback preceded durable success or lost schematic truth");
                    callbacks.incrementAndGet();
                    leaseGate.markClaimsReleased();
                }, 2L).toCompletableFuture().join().committed(), "terminal fixture admission failed");
                ChainTicket running = store.get(accepting.operationId()).orElseThrow();
                OperationGatedTask root = rootRef.get();
                AtomicReference<SchematicBuildKeyedStepExecutor.ChildKey> appliedKey = new AtomicReference<>();
                AtomicReference<ResourceReceipt> appliedEvidence = new AtomicReference<>();
                SchematicBuildRecoveryTask recoveryTask = schematicRecoveryTask(appliedKey, appliedEvidence,
                        new AtomicReference<>("placement_obstruction:5160:-1:false"), new AtomicReference<>());
                MinecraftChainResumeRuntimePort.SchematicChildRuntime childRuntime =
                        new MinecraftChainResumeRuntimePort.SchematicChildRuntime(store, root.gate(), running,
                                recoveryTask, new MinecraftChainResumeRuntimePort.SchematicChildWriteAcknowledgement() {
                    @Override public void published(MinecraftChainResumeRuntimePort.SchematicChildRuntime source,
                                                    ChainTicket published) {
                        require(root.open(published, runtime.runtimes().get(published.operationId())
                                        .orElseThrow().liveOwner(), 3L, RecoveryFaultInjector.NONE),
                                "settled child could not rearm the exact root");
                    }
                    @Override public void rejected(MinecraftChainResumeRuntimePort.SchematicChildRuntime source,
                                                   ChainTicket current) {
                        throw new AssertionError("terminal fixture child checkpoint was rejected");
                    }
                });
                childRuntimeRef.set(childRuntime);
                SchematicBuildKeyedStepExecutor.ServerTemplate base =
                        SchematicBuildKeyedStepExecutor.serverTemplate(childRuntime, childRuntime, childRuntime);
                authority = new SchematicBuildCheckpointAuthority(store, root.gate(), running.operationId(),
                        running.identity().executionId(), running, base.serverGeneration());
                childRuntime.bindAuthority(authority);
                SchematicBuildKeyedStepExecutor.ServerTemplate template = base.withAuthority(authority);
                SchematicBuildCheckpointAuthority.CASGrant grant = authority.acknowledgeGrantAsync(
                        running.checkpoint().current(), List.of(), List.of(), running.recovery())
                        .toCompletableFuture().join().orElseThrow();
                childRuntime.bindGrant(grant);
                SchematicBuildKeyedStepExecutor.Bound bound = SchematicBuildKeyedStepExecutor.serverOwned(template)
                        .bindServer(SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(template, grant));
                SchematicBuildKeyedStepExecutor.RootOwnedChild child = bound.openChild(
                        bound.childKey("clear-grass", UUID.randomUUID(), "break_prestate"), task());
                require(child.begin().toCompletableFuture().join().acknowledged(),
                        "terminal fixture child intent was not durable");
                ChainTicket intent = store.get(running.operationId()).orElseThrow();
                expectThrows(IllegalStateException.class, () -> SchematicBuildResumeSelfTest
                                .completedRecoveryCheckpoint(intent.operationId(), intent.identity().executionId(),
                                        intent.checkpoint().current()),
                        "unsettled child gained terminal checkpoint authority");
                ResourceReceipt childReceipt = new ResourceReceipt(UUID.randomUUID(), child.key().attemptId(),
                        child.key().stepId(), 0L, new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                        new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                        "0".repeat(64), "1".repeat(64)));
                appliedKey.set(child.key());
                appliedEvidence.set(childReceipt);
                require(child.markEffectStarted() && child.settle().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        "terminal fixture child receipt did not settle");
                ChainTicket settled = store.get(running.operationId()).orElseThrow();
                RecoveryCheckpoint complete = SchematicBuildResumeSelfTest.completedRecoveryCheckpoint(
                        settled.operationId(), settled.identity().executionId(), settled.checkpoint().current());
                require(complete.settledReceipts().equals(settled.checkpoint().current().settledReceipts())
                                && complete.settledReceipts().size() == 1
                                && complete.settledReceipts().get(0).receiptId().equals(childReceipt.receiptId()),
                        "root completion replaced or duplicated the keyed child receipt");
                SchematicBuildTruth truth = new SchematicBuildTruth(settled.operationId(),
                        settled.identity().completionReceiptId(), SchematicBuildTruth.Status.SUCCESS,
                        SchematicBuildTruth.causeFor(SchematicBuildTruth.Status.SUCCESS, "complete"), "complete",
                        SchematicBuildTruth.ownerFor("complete"), SchematicBuildTruth.Mode.NEW_BUILD,
                        "minecraft:overworld", new SchematicBuildTruth.Coordinate(1, 64, 2), "NORTH",
                        new SchematicBuildTruth.ReviewedStructure("Reviewed Fixture",
                                "schematic.playerengine.fixture.name", "revision:test", "catalog:test",
                                HASH, HASH, HASH), true, 1, 0, 0, 1, 1, List.of(), List.of(), false, null,
                        SchematicBuildTruth.waitFor(SchematicBuildTruth.Status.SUCCESS, "complete"));
                ChainResumeRuntimePort.PreparedTask prepared = root.current();
                DurableStepOutcome outcome = new DurableStepOutcome(settled.operationId(), prepared.stepId(),
                        prepared.attemptId(), StepState.SUCCEEDED, "complete", truth);
                LiveTaskRecoveryBridge.CaptureResult captured = captureCompletedSchematic(
                        store, root, physicalRoot, settled, authority.bound(), bound);
                require(captured.status() == LiveTaskRecoveryBridge.Status.OK,
                        "real terminal bridge rejected the settled live projection: " + captured.reasonToken());
                settled = store.get(settled.operationId()).orElseThrow();
                require(captured.checkpoint().remainingActiveTickBudget()
                                < settled.recovery().retryBudget().remainingActiveTickBudget() - 1L,
                        "terminal fixture lost the live task/port tick-accounting divergence");
                MinecraftChainResumeRuntimePort.BoundaryEvidence evidence = MinecraftChainResumeRuntimePort
                        .terminalBoundary(prepared, settled.plan().snapshot().steps().get(0), settled, outcome, captured, 1L);
                require(evidence != null, "production terminal mapping refused the durable receipt projection");
                terminalTick.set(new ChainResumeRuntimePort.TickResult(
                        ChainResumeRuntimePort.TickStatus.TERMINAL_SUCCEEDED, settled.operationId(),
                        prepared.stepId(), prepared.attemptId(), evidence.boundary(), null, 1L,
                        evidence.receipts(), evidence.fingerprints(), "complete", truth));
                ChainResumeCoordinator.Result finished = runtime.tickAsync(settled.operationId(), 4L)
                        .toCompletableFuture().join();
                ChainTicket durable = store.get(settled.operationId()).orElseThrow();
                require(finished.committed() && durable.state() == ChainTicketState.SUCCEEDED
                                && durable.completion().outbox().truth().equals(truth)
                                && durable.checkpoint().receiptLedger().size() == 32
                                && durable.checkpoint().receiptLedger().containsAll(complete.settledReceipts())
                                && durable.recovery().retryBudget().remainingActiveTickBudget()
                                == captured.checkpoint().remainingActiveTickBudget()
                                && durable.budget().equals(settled.budget())
                                && callbacks.get() == 1 && physicalCallbacks.get() == 0
                                && scheduler.getCurrentTask() == null && runtime.runtimes().get(settled.operationId()).isEmpty(),
                        "keyed completion did not close ticket, scheduler, truth and callback ownership");
                require(leaseGate.claimsReleased() && !leaseGate.authorityReleased() && registry.owns(lease),
                        "terminal callback released authority before outbox settlement");
                require(leaseGate.finishAfterOutbox() && !registry.owns(lease),
                        "settled terminal session retained admission authority");
                require(!runtime.tickAsync(settled.operationId(), 5L).toCompletableFuture().join().committed()
                                && callbacks.get() == 1 && leaseGate.finishAfterOutbox(),
                        "duplicate terminal continuation redelivered its callback or reopened authority");
            }
        } catch (Exception failure) {
            throw new AssertionError("keyed receipt terminal closeout regression failed", failure);
        } finally {
            if (childRuntimeRef.get() != null) childRuntimeRef.get().close();
            if (authority != null) authority.close();
            deleteTree(storeRoot, "terminal receipt fixture cleanup failed");
        }
    }

    /** Replays the reported ledger/claim shape through the real material fence and live bridge. */
    private static LiveTaskRecoveryBridge.CaptureResult captureCompletedSchematic(
            ChainTicketStore store, OperationGatedTask root, Task physicalRoot, ChainTicket ticket,
            SchematicBuildCheckpointAuthority.Bound authority,
            SchematicBuildKeyedStepExecutor.Bound keyed) throws ReflectiveOperationException {
        AtomicReference<CompletionStage<ClaimMutationSink.WriteResult>> reportWrite = new AtomicReference<>();
        TicketClaimMutationSink durableSink = new TicketClaimMutationSink(
                store, ticket.operationId(), root::gate, ignored -> { });
        ClaimMutationSink sink = (ClaimMutationSink) Proxy.newProxyInstance(
                ClaimMutationSink.class.getClassLoader(), new Class<?>[] { ClaimMutationSink.class },
                (proxy, method, args) -> {
                    if (!method.getName().equals("persistReconciliation")) {
                        throw new AssertionError("terminal capture attempted a material mutation");
                    }
                    CompletionStage<ClaimMutationSink.WriteResult> write = durableSink.persistReconciliation(
                            (com.player2.playerengine.agentic.resume.ReconciliationReport) args[0]);
                    reportWrite.set(write);
                    return write;
                });
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), ticket.operationId(), UUID.randomUUID(),
                ticket.claims().desiredClaims(), new ClaimAllocator(),
                request -> new LiveClaimObservation(request.expectedEpoch(),
                        request.requiredCustodies().stream().map(custody ->
                                new LiveClaimObservation.CustodyContext(custody,
                                        LiveClaimObservation.ContextState.AVAILABLE,
                                        "owner_inventory_live")).toList(), List.of()),
                request -> com.player2.playerengine.agentic.resume.DebitGuard.Decision.authorized(),
                command -> { throw new AssertionError("terminal capture replayed an inventory effect"); },
                sink, true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "terminal capture material authority did not open");
        ClaimBackedReservationService reservations = opened.service();
        SchematicMaterialAuthorityView initial = SchematicMaterialAuthorityView.beforeClaims(
                ticket.operationId(), reservations.desiredClaims(), reservations.allocationEpoch());
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeType.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        // Capture stores this context but does not dereference its Minecraft-only members.
        var context = (com.player2.playerengine.agentic.AgenticExecutionContext)
                unsafeType.getMethod("allocateInstance", Class.class).invoke(singleton.get(null),
                        com.player2.playerengine.agentic.AgenticExecutionContext.class);
        SchematicBuildLiveTaskRecoveryBridge bridge = SchematicBuildLiveTaskRecoveryBridge.unbound();
        bridge.bindRuntime(ticket.operationId(), context, reservations, ticket.identity().executionId(),
                ticket.identity().completionReceiptId(), initial);
        require(bridge.installTaskCapabilities(ticket.operationId(), physicalRoot, authority, keyed),
                "terminal capture did not install the exact live root capabilities");
        LiveTaskRecoveryBridge.CaptureRequest request = new LiveTaskRecoveryBridge.CaptureRequest(
                ticket.operationId(), ticket.identity().executionId(), ticket.plan().snapshot().steps().get(0),
                ticket.checkpoint().current(), ticket.budget().absoluteHardDeadlineEpochMs(),
                ticket.recovery().retryBudget().remainingActiveTickBudget(), "terminal_completion");
        require(bridge.capture(physicalRoot, request).status() != LiveTaskRecoveryBridge.Status.OK,
                "stale admission authority unexpectedly authorized terminal capture");
        SchematicMaterialAuthorityView.RehydrateResult refreshed =
                SchematicMaterialAuthorityView.rehydrateForTerminalCapture(ticket.operationId(), reservations,
                        ticket.claims(), ticket.checkpoint().current(), true);
        if (refreshed.status() == SchematicMaterialAuthorityView.RehydrateStatus.PENDING) {
            require(reportWrite.get().toCompletableFuture().join().storedSuccessfully(),
                    "real terminal reconciliation write was rejected");
            refreshed = SchematicMaterialAuthorityView.rehydrateForTerminalCapture(
                    ticket.operationId(), reservations, ticket.claims(), ticket.checkpoint().current(), true);
        }
        require(refreshed.ready(), "terminal material refresh failed: " + refreshed.reasonToken());
        require(bridge.updateMaterialAuthority(ticket.operationId(), refreshed.view()),
                "real bridge rejected refreshed terminal material authority");
        return bridge.capture(physicalRoot, request);
    }

    private static final class CompletedSchematicCaptureTask extends Task implements SchematicBuildRecoveryTask {
        @Override public void bindSchematicCheckpointAuthority(SchematicBuildCheckpointAuthority.Bound ignored) { }
        @Override public void bindSchematicKeyedStepExecutor(SchematicBuildKeyedStepExecutor.Bound ignored) { }
        @Override public SchematicBuildRecoveryProjection captureSchematicRecoveryCheckpoint(CaptureRequest request) {
            RecoveryCheckpoint complete = SchematicBuildResumeSelfTest.completedRecoveryCheckpoint(
                    request.operationId(), request.executionId(), request.persistedCheckpoint());
            // The real schematic root counts ticks independently of the coordinator's journal.
            complete = new RecoveryCheckpoint(complete.checkpointId(), complete.cursor(),
                    complete.activeStepId(), complete.phase(), complete.attemptId(),
                    complete.hardDeadlineEpochMs(), complete.remainingActiveTickBudget() - 13L,
                    complete.checkpointCodecId(), complete.checkpointCodecVersion(), complete.state(),
                    complete.settledReceipts());
            return new SchematicBuildRecoveryProjection(request.operationId(), request.frozenSpec(), complete,
                    complete.settledReceipts(), List.of(HASH), request.materialAuthority());
        }
        @Override public boolean isFinished() { return true; }
        @Override protected void onStart() { }
        @Override protected Task onTick() { throw new AssertionError("terminal physical root was replayed"); }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return this == other; }
        @Override protected String toDebugString() { return "completed-schematic-capture-self-test"; }
    }

    private static ChainTicket terminalCaptureTicket(long deadline) {
        ChainTicket base = authenticatedTicket(deadline);
        CustodyContract custody = new CustodyContract("playerengine:inventory_custody",
                CustodyContract.Scope.OWNER_INVENTORY, CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity identity = new CustodyIdentity(custody.protocolId(), custody.scope(), base.botUuid().toString());
        List<DesiredClaim> claims = new ArrayList<>();
        for (String item : List.of("bookshelf", "enchanting_table", "chest")) {
            ResourceKey resource = ResourceKey.simple("minecraft:item", "minecraft:" + item);
            long units = item.equals("bookshelf") ? 15L : item.equals("chest") ? 2L : 1L;
            ResourceClaim demand = new ResourceClaim(UUID.randomUUID(), new ResourceSelector.Exact(resource),
                    units, ResourceClaim.ClaimKind.CONSUMPTIVE, custody);
            DesiredClaim claim = DesiredClaim.live(demand, "schematic", 0, true,
                    DesiredClaim.Mode.CONSUME, identity, List.of());
            claims.add(item.equals("chest") ? claim : claim.withReconciledUnits(units));
        }
        StepRecoveryContract contract = SchematicBuildRecoveryContract.step("schematic", frozen(),
                claims.stream().map(DesiredClaim::claim).toList(), List.of(), List.of(), RetryContract.none());
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(base.operationId(), base.identity().executionId(),
                base.identity().completionReceiptId(), List.of(contract), List.of(), deadline, 100L);
        List<ResourceReceipt> history = new ArrayList<>();
        for (int index = 0; index < 31; index++) {
            history.add(new ResourceReceipt(UUID.randomUUID(), base.checkpoint().current().attemptId(),
                    "schematic", index, new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                            new TypedValue.CoordinateValue("minecraft:overworld", index, 64, 2), HASH, HASH)));
        }
        ChainTicket.IdentityGroup id = base.identity();
        return new ChainTicket(new ChainTicket.IdentityGroup(id.schemaVersion(), id.operationId(), id.executionId(),
                id.completionReceiptId(), snapshot.semanticPlanHash(), id.botUuid(), id.ownerUuid(), id.worldId(),
                id.dimensionId(), id.interruptionOriginToken(), id.interruptionAuthorityToken()), base.budget(),
                new ChainTicket.PlanGroup(snapshot, 1L), new ChainTicket.CheckpointGroup(0, "schematic", null,
                        base.checkpoint().current(), null, List.of(), history, List.of()),
                new ChainTicket.ClaimGroup(claims, List.of(), null, "not_reconciled"),
                base.recovery(), base.ownership(), base.completion());
    }

    private static void publishedChildRuntimeWriteAutomaticallyRearmsRoot() {
        ConcurrentLinkedQueue<Runnable> queued = new ConcurrentLinkedQueue<>();
        AtomicBoolean holdWrites = new AtomicBoolean();
        AtomicReference<CountDownLatch> acknowledgementQueued =
                new AtomicReference<>(new CountDownLatch(1));
        Executor writer = command -> {
            if (holdWrites.get()) {
                queued.add(command);
                acknowledgementQueued.get().countDown();
            }
            else command.run();
        };
        Path storeRoot = null;
        MinecraftChainResumeRuntimePort.SchematicChildRuntime childRuntime = null;
        SchematicBuildCheckpointAuthority authority = null;
        try {
            storeRoot = Files.createTempDirectory("schematic-child-write-rearm-");
            try (ChainTicketStore store = new ChainTicketStore(storeRoot, writer,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-child-write-rearm", ticket -> null)) {
                ChainTicket initial = authenticatedTicket(System.currentTimeMillis() + 60_000L);
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket expected = createRunning(store, initial, gate);
                RecoveryCheckpoint checkpoint = expected.checkpoint().current();
                require(checkpoint.state().size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP,
                        "child-write fixture no longer reproduces the full initial checkpoint");
                ChainResumeRuntimePort.PreparedTask prepared = new ChainResumeRuntimePort.PreparedTask(
                        expected.operationId(), expected.identity().executionId(),
                        checkpoint.activeStepId(), checkpoint.attemptId(), UUID.randomUUID(),
                        ChainResumeRuntimePort.TaskKind.ORIGINAL, checkpoint);
                ChainResumeRuntimePort inertPort = (ChainResumeRuntimePort) Proxy.newProxyInstance(
                        ChainResumeRuntimePort.class.getClassLoader(),
                        new Class<?>[] { ChainResumeRuntimePort.class },
                        (proxy, method, args) -> method.getName().equals("quiesce")
                                ? ChainResumeRuntimePort.PortResult.ok() : null);
                OperationGatedTask root = new OperationGatedTask(
                        expected.operationId(), expected.identity().executionId(), gate, inertPort);
                require(root.installPrepared(prepared),
                        "real child-write fixture could not install its root");
                OperationExecutionRegistry.LiveOwner owner =
                        new OperationExecutionRegistry.LiveOwner(
                                expected.operationId(), expected.identity().executionId(),
                                checkpoint.attemptId(), UUID.randomUUID());
                require(root.open(expected, owner, 0L, RecoveryFaultInjector.NONE),
                        "real child-write fixture could not open its root");

                AtomicInteger physicalCompletions = new AtomicInteger();
                Task physicalRoot = task();
                UserTaskChain scheduler = detachedUserTaskChain();
                scheduler.runTask(null, physicalRoot, physicalCompletions::incrementAndGet);
                require(scheduler.bindDurableRoot(root, physicalRoot),
                        "fixture could not bind the real user-task scheduler");
                scheduler.tick();
                require(scheduler.getTasks().contains(physicalRoot),
                        "the open durable root did not reach the physical scheduler");

                AtomicInteger callbacks = new AtomicInteger();
                AtomicInteger rejections = new AtomicInteger();
                AtomicReference<MinecraftChainResumeRuntimePort.SchematicChildRuntime> runtimeRef =
                        new AtomicReference<>();
                AtomicReference<SchematicBuildKeyedStepExecutor.ChildKey> appliedKey =
                        new AtomicReference<>();
                AtomicReference<ResourceReceipt> appliedEvidence = new AtomicReference<>();
                AtomicReference<String> obstruction = new AtomicReference<>();
                AtomicReference<SchematicBuildRecoveryTask.CheckpointPublisher> publisher =
                        new AtomicReference<>();
                SchematicBuildRecoveryTask recoveryTask = schematicRecoveryTask(
                        appliedKey, appliedEvidence, obstruction, publisher);
                childRuntime = new MinecraftChainResumeRuntimePort.SchematicChildRuntime(
                        store, gate, expected, recoveryTask,
                        new MinecraftChainResumeRuntimePort.SchematicChildWriteAcknowledgement() {
                    @Override
                    public void published(MinecraftChainResumeRuntimePort.SchematicChildRuntime source,
                                          ChainTicket published) {
                    require(source == runtimeRef.get(),
                            "child write acknowledged a replaced runtime");
                    ChainTicket durableCurrent = store.get(published.operationId()).orElseThrow();
                    require(MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                                    root, root, prepared, owner, owner, published, durableCurrent,
                                    true, false),
                            "real child write did not pass the exact acknowledgement fence");
                    require(root.open(published, owner, 0L, RecoveryFaultInjector.NONE),
                            "real child write callback did not reopen its root");
                    callbacks.incrementAndGet();
                    }

                    @Override
                    public void rejected(MinecraftChainResumeRuntimePort.SchematicChildRuntime source,
                                         ChainTicket current) {
                        require(source == runtimeRef.get(), "rejected publication came from a stale runtime");
                        rejections.incrementAndGet();
                    }
                });
                runtimeRef.set(childRuntime);
                SchematicBuildKeyedStepExecutor.ServerTemplate baseTemplate =
                        SchematicBuildKeyedStepExecutor.serverTemplate(
                                childRuntime, childRuntime, childRuntime);
                authority = new SchematicBuildCheckpointAuthority(
                        store, gate, expected.operationId(), expected.identity().executionId(), expected,
                        baseTemplate.serverGeneration());
                childRuntime.bindAuthority(authority);
                SchematicBuildKeyedStepExecutor.ServerTemplate template =
                        baseTemplate.withAuthority(authority);
                SchematicBuildCheckpointAuthority.CASGrant grant = authority
                        .acknowledgeGrantAsync(checkpoint, expected.checkpoint().receiptLedger(),
                                expected.checkpoint().frozenIdentityFingerprints(), expected.recovery())
                        .toCompletableFuture().join().orElseThrow();
                childRuntime.bindGrant(grant);
                SchematicBuildKeyedStepExecutor.Bound bound =
                        SchematicBuildKeyedStepExecutor.serverOwned(template).bindServer(
                                SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                        template, grant));
                SchematicBuildKeyedStepExecutor.RootOwnedChild child = bound.openChild(
                        bound.childKey("clear-prestate", UUID.randomUUID(), "break_prestate"), task());

                holdWrites.set(true);
                CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> pending = child.begin();
                require(child.state() == SchematicBuildKeyedStepExecutor.State.BEGIN_PENDING,
                        "real child begin did not remain pending at the durable write barrier");
                require(gate.isClosed(),
                        "child write did not close the mutation gate before acknowledgement");
                require(!root.isTaskTickAllowed(),
                        "child write did not suppress the root scheduler tick");
                require(!pending.toCompletableFuture().isDone(),
                        "child begin completed before queued acknowledgement");
                require(awaitLatch(acknowledgementQueued.get()) && !queued.isEmpty(),
                        "real child begin did not reach the durable write barrier");
                require(callbacks.get() == 0,
                        "child write callback ran before queued acknowledgement");
                holdWrites.set(false);
                Runnable acknowledgement;
                while ((acknowledgement = queued.poll()) != null) acknowledgement.run();

                require(pending.toCompletableFuture().join().acknowledged(),
                        "real child begin was not durably acknowledged");
                ChainTicket published = store.get(expected.operationId()).orElseThrow();
                RecoveryCheckpoint publishedCheckpoint = published.checkpoint().current();
                require(expected.plan().snapshot().steps().get(0).canonicalArgs().keySet().stream()
                                .noneMatch(publishedCheckpoint.state()::containsKey)
                                && publishedCheckpoint.state().containsKey("schematic_child_intent_id")
                                && publishedCheckpoint.state().containsKey("schematic_child_effect_kind")
                                && !publishedCheckpoint.state().containsKey("schematic_task_phase")
                                && publishedCheckpoint.state().size()
                                == RecoverySchema.MAX_TYPED_ARGS_PER_STEP,
                        "child intent CAS did not replace duplicate plan args with its marker");
                require(MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                                publishedCheckpoint, published.operationId(),
                                published.identity().executionId(), published.recordRevision()),
                        "migrated child marker was not restart-authenticated");
                require(callbacks.get() == 1 && root.isTaskTickAllowed(),
                        "published child CAS did not automatically rearm the exact root");

                ChainTicket beforeActiveTick = store.get(expected.operationId()).orElseThrow();
                RecoveryCheckpoint beforeActiveCheckpoint = beforeActiveTick.checkpoint().current();
                RecoveryCheckpoint afterActiveCheckpoint = new RecoveryCheckpoint(
                        beforeActiveCheckpoint.checkpointId(), beforeActiveCheckpoint.cursor(),
                        beforeActiveCheckpoint.activeStepId(), beforeActiveCheckpoint.phase(),
                        beforeActiveCheckpoint.attemptId(),
                        beforeActiveCheckpoint.hardDeadlineEpochMs(),
                        beforeActiveCheckpoint.remainingActiveTickBudget() - 1L,
                        beforeActiveCheckpoint.checkpointCodecId(),
                        beforeActiveCheckpoint.checkpointCodecVersion(),
                        beforeActiveCheckpoint.state(), beforeActiveCheckpoint.settledReceipts());
                ChainTicket.CheckpointGroup beforeGroup = beforeActiveTick.checkpoint();
                ChainTicket.CheckpointGroup afterActiveGroup = new ChainTicket.CheckpointGroup(
                        beforeGroup.originalResumeCursor(), beforeGroup.originalResumeStepId(),
                        beforeGroup.lastStableBoundary(), afterActiveCheckpoint,
                        beforeGroup.suspendedExecutorState(), beforeGroup.boundaryRecords(),
                        beforeGroup.receiptLedger(), beforeGroup.frozenIdentityFingerprints());
                RecoveryRetryBudget.Update spent = beforeActiveTick.recovery().retryBudget()
                        .spendActiveTicks(1L, 1L);
                ChainTicket.RecoveryGroup afterActiveRecovery = new ChainTicket.RecoveryGroup(
                        beforeActiveTick.recovery().overlay(), spent.budget(),
                        beforeActiveTick.recovery().nextEligibleTick(), "active_tick_journal");
                TicketMutationResult activeTickWrite = store.compareAndSetAsync(
                                beforeActiveTick.operationId(),
                                ChainTicketStore.ExpectedVersion.of(beforeActiveTick),
                                (stored, nonce) -> stored.journalRevision(afterActiveGroup,
                                        stored.claims(), afterActiveRecovery, nonce), gate)
                        .toCompletableFuture().join();
                require(activeTickWrite.committed(),
                        "fixture could not advance the active-tick checkpoint revision");
                ChainTicket afterActiveTick = activeTickWrite.publishedTicket();
                require(afterActiveTick.equals(
                                childRuntime.refreshDurableTicket(afterActiveTick).orElse(null)),
                        "same-checkpoint active-tick revision did not refresh child authority");
                require(root.open(afterActiveTick, owner, 1L, RecoveryFaultInjector.NONE),
                        "active-tick checkpoint refresh did not reopen its exact root");
                ResourceReceipt childEvidence = new ResourceReceipt(
                        child.intent().receiptId(), child.key().attemptId(), child.key().stepId(), 7L,
                        new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                                "0".repeat(64), "1".repeat(64)));
                appliedKey.set(child.key());
                appliedEvidence.set(childEvidence);
                require(child.markEffectStarted(),
                        "maximum-shape child could not enter its effect window");
                require(child.settle().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                                && child.state() == SchematicBuildKeyedStepExecutor.State.SETTLED,
                        "applied child receipt did not settle through the real checkpoint fence");
                ChainTicket appliedTicket = store.get(expected.operationId()).orElseThrow();
                RecoveryCheckpoint appliedCheckpoint = appliedTicket.checkpoint().current();
                require(!appliedCheckpoint.activeStepId().equals(child.key().stepId())
                                && !appliedCheckpoint.attemptId().equals(child.key().attemptId()),
                        "applied child receipt reused the parent step or attempt identity");
                require(appliedCheckpoint.settledReceipts().size() == 1,
                        "applied child receipt was not projected exactly once");
                ResourceReceipt rootEvidence = appliedCheckpoint.settledReceipts().get(0);
                require(rootEvidence.receiptId().equals(childEvidence.receiptId())
                                && rootEvidence.sequence() == childEvidence.sequence()
                                && rootEvidence.payload().equals(childEvidence.payload())
                                && rootEvidence.stepId().equals(appliedCheckpoint.activeStepId())
                                && rootEvidence.attemptId().equals(appliedCheckpoint.attemptId()),
                        "applied child receipt did not preserve evidence under the parent identity");
                require(appliedTicket.checkpoint().receiptLedger().size() == 1
                                && appliedTicket.checkpoint().receiptLedger().get(0).equals(rootEvidence),
                        "applied child receipt did not enter the root receipt ledger");
                require(childRuntime.settle(
                                SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                                        child.intent(),
                                        SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_APPLIED,
                                        childEvidence))
                        .toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        "replayed applied child receipt did not settle idempotently");
                RecoveryCheckpoint replayed = store.get(expected.operationId()).orElseThrow()
                        .checkpoint().current();
                require(replayed.settledReceipts().size() == 1
                                && replayed.settledReceipts().get(0).equals(rootEvidence),
                        "replayed applied receipt duplicated or changed the root ledger entry");
                ChainTicket replayedTicket = store.get(expected.operationId()).orElseThrow();
                require(replayedTicket.checkpoint().receiptLedger().size() == 1
                                && replayedTicket.checkpoint().receiptLedger().get(0).equals(rootEvidence),
                        "replayed applied receipt duplicated or changed the durable receipt ledger");
                require(childRuntime.reconcile(
                                SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                                        child.intent(),
                                        SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED,
                                        childEvidence))
                        .toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        "replayed applied live evidence did not reconcile idempotently");
                ChainTicket reconciledAppliedTicket = store.get(expected.operationId()).orElseThrow();
                require(reconciledAppliedTicket.checkpoint().receiptLedger().size() == 1
                                && reconciledAppliedTicket.checkpoint().receiptLedger().get(0)
                                .equals(rootEvidence),
                        "replayed applied live evidence duplicated the durable receipt ledger");
                SchematicBuildKeyedStepExecutor.ChildKey nextKey = bound.childKey(
                        "place-after-rebind", UUID.randomUUID(), "place_unit");
                require(!nextKey.equals(child.key())
                                && !nextKey.stepId().equals(child.key().stepId())
                                && !nextKey.attemptId().equals(child.key().attemptId()),
                        "next child did not receive a distinct step and attempt identity");
                SchematicBuildKeyedStepExecutor.RootOwnedChild nextChild = bound.openChild(
                        nextKey, task());
                require(nextChild.begin().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED
                                && nextChild.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED,
                        "next child was not admitted after the applied child settled");
                require(nextChild.markEffectStarted(),
                        "next child could not enter its effect window");
                require(nextChild.settle().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED,
                        "next child did not enter UNKNOWN reconciliation state");
                RecoveryCheckpoint reconciled = store.get(expected.operationId()).orElseThrow()
                        .checkpoint().current();
                require(reconciled.state().size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                                && !reconciled.state().containsKey("schematic_task_phase")
                                && reconciled.state().containsKey("schematic_child_effect_payload")
                                && reconciled.state().containsKey("schematic_storage_snapshot")
                                && callbacks.get() == 6 && root.isTaskTickAllowed(),
                        "subsequent child CAS re-added the redundant phase or lost recovery evidence");

                require(publisher.get() == childRuntime && publisher.get().permitsEffects(),
                        "the root did not receive its authenticated publisher capability");
                obstruction.set("placement_obstruction:0:1000:true");
                acknowledgementQueued.set(new CountDownLatch(1));
                holdWrites.set(true);
                CompletionStage<Boolean> reservation = publisher.get().publish();
                require(awaitLatch(acknowledgementQueued.get()) && !queued.isEmpty()
                                && !reservation.toCompletableFuture().isDone()
                                && !publisher.get().permitsEffects() && !root.isTaskTickAllowed()
                                && callbacks.get() == 6
                                && !store.get(expected.operationId()).orElseThrow().checkpoint().current()
                                .state().containsKey(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY),
                        "volatile obstruction state was treated as durable before the writer acknowledged it");
                holdWrites.set(false);
                while ((acknowledgement = queued.poll()) != null) acknowledgement.run();
                require(Boolean.TRUE.equals(reservation.toCompletableFuture().join())
                                && callbacks.get() == 7 && root.isTaskTickAllowed()
                                && publisher.get().permitsEffects(),
                        "delayed obstruction acknowledgement did not converge and rearm the live root");
                ChainTicket reservedTicket = store.get(expected.operationId()).orElseThrow();
                RecoveryCheckpoint reservedCheckpoint = reservedTicket.checkpoint().current();
                require(reservedCheckpoint.state().size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                                && reservedCheckpoint.state().containsKey("schematic_storage_snapshot")
                                && !reservedCheckpoint.state().containsKey("final_observed")
                                && SchematicBuildRecoveryTask.PlacementRuntimeState
                                .read(reservedCheckpoint.state()).orElseThrow().obstruction().equals(obstruction.get())
                                && SchematicBuildRecoveryTask.finalObservedDigest(reservedCheckpoint, "0".repeat(64))
                                .equals(HASH)
                                && reservedTicket.checkpoint().receiptLedger()
                                .equals(reconciledAppliedTicket.checkpoint().receiptLedger()),
                        "real obstruction CAS lost full child/storage evidence, changed the digest or fabricated a receipt");

                // The coordinator reopens a periodic active-tick journal without calling the
                // schematic child's refresh hook. Publication must adopt that exact lineage itself.
                ChainTicket afterObstructionTick = journalActiveTick(store, gate, reservedTicket);
                scheduler.tick();
                require(scheduler.getTasks().isEmpty() && scheduler.getCurrentTask() == physicalRoot
                                && physicalCompletions.get() == 0 && !physicalRoot.stopped(),
                        "an active-tick write stopped or completed the installed physical root");
                require(root.open(afterObstructionTick, owner, 1L, RecoveryFaultInjector.NONE),
                        "the coordinator-style active-tick reopen failed");
                obstruction.set("placement_obstruction:200:-1:true");
                require(publisher.get().publish().toCompletableFuture().join()
                                && callbacks.get() == 8 && rejections.get() == 0,
                        "clearance publication cancelled the root after an unrefreshed active-tick journal");
                ChainTicket clearedTicket = store.get(expected.operationId()).orElseThrow();
                scheduler.tick();
                require(scheduler.getCurrentTask() == physicalRoot
                                && scheduler.getTasks().contains(physicalRoot)
                                && !physicalRoot.stopped() && physicalCompletions.get() == 0,
                        "clearance publication lost the same live root or fired its terminal callback");
                require(clearedTicket.plan().equals(reservedTicket.plan())
                                && clearedTicket.budget().equals(reservedTicket.budget())
                                && clearedTicket.checkpoint().current().hardDeadlineEpochMs()
                                == reservedCheckpoint.hardDeadlineEpochMs()
                                && clearedTicket.checkpoint().receiptLedger()
                                .equals(reservedTicket.checkpoint().receiptLedger())
                                && clearedTicket.checkpoint().current().state().get("schematic_child_intent_id")
                                .equals(reservedCheckpoint.state().get("schematic_child_intent_id"))
                                && SchematicBuildRecoveryTask.PlacementRuntimeState.read(
                                clearedTicket.checkpoint().current().state()).orElseThrow()
                                .obstruction().equals(obstruction.get()),
                        "clearance changed site/deadline/child identity, duplicated a receipt or lost the wait budget");

                gate.close();
                require(!publisher.get().publish().toCompletableFuture().join() && rejections.get() == 1
                                && !publisher.get().permitsEffects(),
                        "rejected obstruction publication did not resolve through its terminal liveness callback");
                require(root.open(clearedTicket, owner, 1L, RecoveryFaultInjector.NONE),
                        "fixture could not restore its root after the explicit rejection check");

                ChainTicket beforeReplacement = store.get(expected.operationId()).orElseThrow();
                RecoveryCheckpoint replacedCheckpoint = beforeReplacement.checkpoint().current();
                RecoveryCheckpoint nextCheckpointIdentity = new RecoveryCheckpoint(
                        UUID.randomUUID(), replacedCheckpoint.cursor(),
                        replacedCheckpoint.activeStepId(), replacedCheckpoint.phase(),
                        replacedCheckpoint.attemptId(), replacedCheckpoint.hardDeadlineEpochMs(),
                        replacedCheckpoint.remainingActiveTickBudget(),
                        replacedCheckpoint.checkpointCodecId(),
                        replacedCheckpoint.checkpointCodecVersion(), replacedCheckpoint.state(),
                        replacedCheckpoint.settledReceipts());
                ChainTicket.CheckpointGroup replacedGroup = beforeReplacement.checkpoint();
                ChainTicket.CheckpointGroup nextIdentityGroup = new ChainTicket.CheckpointGroup(
                        replacedGroup.originalResumeCursor(), replacedGroup.originalResumeStepId(),
                        replacedGroup.lastStableBoundary(), nextCheckpointIdentity,
                        replacedGroup.suspendedExecutorState(), replacedGroup.boundaryRecords(),
                        replacedGroup.receiptLedger(), replacedGroup.frozenIdentityFingerprints());
                TicketMutationResult replacementWrite = store.compareAndSetAsync(
                                beforeReplacement.operationId(),
                                ChainTicketStore.ExpectedVersion.of(beforeReplacement),
                                (stored, nonce) -> stored.journalRevision(nextIdentityGroup,
                                        stored.claims(), stored.recovery(), nonce), gate)
                        .toCompletableFuture().join();
                require(replacementWrite.committed()
                                && childRuntime.refreshDurableTicket(
                                replacementWrite.publishedTicket()).isEmpty(),
                        "child authority crossed into a replacement checkpoint identity");
                require(root.open(replacementWrite.publishedTicket(), owner, 1L, RecoveryFaultInjector.NONE)
                                && !publisher.get().publish().toCompletableFuture().join()
                                && rejections.get() == 2
                                && store.get(expected.operationId()).orElseThrow()
                                .equals(replacementWrite.publishedTicket()),
                        "obstruction publication accepted or rewrote a foreign installed checkpoint");
            }
        } catch (Exception failure) {
            throw new AssertionError("real child-write rearm fixture failed", failure);
        } finally {
            if (childRuntime != null) childRuntime.close();
            if (authority != null) authority.close();
            deleteTree(storeRoot, "real child-write rearm cleanup failed");
        }
    }

    private static UserTaskChain detachedUserTaskChain() throws ReflectiveOperationException {
        Class<?> mode = Class.forName(UserTaskChain.class.getName() + "$RuntimeMode");
        Constructor<UserTaskChain> constructor = UserTaskChain.class.getDeclaredConstructor(TaskRunner.class, mode);
        constructor.setAccessible(true);
        Object detached = java.util.Arrays.stream(mode.getEnumConstants())
                .filter(value -> value.toString().equals("DETACHED_SELF_TEST")).findFirst().orElseThrow();
        return constructor.newInstance(new TaskRunner(null), detached);
    }

    private static ChainTicket journalActiveTick(ChainTicketStore store, OperationMutationGate gate,
                                                 ChainTicket before) {
        RecoveryCheckpoint old = before.checkpoint().current();
        RecoveryCheckpoint next = new RecoveryCheckpoint(old.checkpointId(), old.cursor(),
                old.activeStepId(), old.phase(), old.attemptId(), old.hardDeadlineEpochMs(),
                old.remainingActiveTickBudget() - 1L, old.checkpointCodecId(),
                old.checkpointCodecVersion(), old.state(), old.settledReceipts());
        ChainTicket.CheckpointGroup group = before.checkpoint();
        ChainTicket.CheckpointGroup updated = new ChainTicket.CheckpointGroup(group.originalResumeCursor(),
                group.originalResumeStepId(), group.lastStableBoundary(), next, group.suspendedExecutorState(),
                group.boundaryRecords(), group.receiptLedger(), group.frozenIdentityFingerprints());
        ChainTicket.RecoveryGroup recovery = new ChainTicket.RecoveryGroup(before.recovery().overlay(),
                before.recovery().retryBudget().spendActiveTicks(1L, 1L).budget(),
                before.recovery().nextEligibleTick(), "active_tick_journal");
        TicketMutationResult write = store.compareAndSetAsync(before.operationId(),
                ChainTicketStore.ExpectedVersion.of(before),
                (stored, nonce) -> stored.journalRevision(updated, stored.claims(), recovery, nonce), gate)
                .toCompletableFuture().join();
        require(write.committed(), "fixture active-tick journal failed");
        return write.publishedTicket();
    }

    private static void canonicalCheckpointCompactionIsAllOrNothing() {
        ChainTicket ticket = authenticatedTicket();
        Map<String, TypedValue> canonical =
                ticket.plan().snapshot().steps().get(0).canonicalArgs();
        Map<String, TypedValue> fullWithDynamic = new LinkedHashMap<>(canonical);
        TypedValue dynamic = new TypedValue.DigestValue("sha256", HASH);
        fullWithDynamic.put("final_observed", dynamic);
        Map<String, TypedValue> compact = MinecraftChainResumeRuntimePort.SchematicChildRuntime
                .compactCanonicalState(fullWithDynamic, canonical);
        require(compact.equals(Map.of("final_observed", dynamic)),
                "canonical compaction changed noncanonical recovery evidence");
        require(MinecraftChainResumeRuntimePort.SchematicChildRuntime
                        .compactCanonicalState(compact, canonical).equals(compact),
                "an already-compact checkpoint was not idempotent");

        Map.Entry<String, TypedValue> first = canonical.entrySet().iterator().next();
        expectThrows(IllegalArgumentException.class,
                () -> MinecraftChainResumeRuntimePort.SchematicChildRuntime.compactCanonicalState(
                        Map.of(first.getKey(), first.getValue()), canonical),
                "a partial canonical mirror was laundered into a child checkpoint");
        Map<String, TypedValue> mismatched = new LinkedHashMap<>(canonical);
        mismatched.put(first.getKey(), new TypedValue.TokenValue("canonical_drift"));
        expectThrows(IllegalArgumentException.class,
                () -> MinecraftChainResumeRuntimePort.SchematicChildRuntime.compactCanonicalState(
                        mismatched, canonical),
                "a mismatched canonical mirror was laundered into a child checkpoint");
    }

    private static void publishedChildWriteRearmsOnlyCurrentRoot() {
        ChainTicket acknowledged = authenticatedTicket();
        RecoveryCheckpoint checkpoint = acknowledged.checkpoint().current();
        OperationMutationGate gate = new OperationMutationGate(acknowledged.operationId());
        ChainResumeRuntimePort.PreparedTask prepared = new ChainResumeRuntimePort.PreparedTask(
                acknowledged.operationId(), acknowledged.identity().executionId(),
                checkpoint.activeStepId(), checkpoint.attemptId(), UUID.randomUUID(),
                ChainResumeRuntimePort.TaskKind.ORIGINAL, checkpoint);
        ChainResumeRuntimePort inertPort = (ChainResumeRuntimePort) Proxy.newProxyInstance(
                ChainResumeRuntimePort.class.getClassLoader(),
                new Class<?>[] { ChainResumeRuntimePort.class },
                (proxy, method, args) -> method.getName().equals("quiesce")
                        ? ChainResumeRuntimePort.PortResult.ok() : null);
        OperationGatedTask root = new OperationGatedTask(
                acknowledged.operationId(), acknowledged.identity().executionId(), gate, inertPort);
        require(root.installPrepared(prepared), "child-write fixture could not install its root");
        OperationExecutionRegistry.LiveOwner owner = new OperationExecutionRegistry.LiveOwner(
                acknowledged.operationId(), acknowledged.identity().executionId(),
                checkpoint.attemptId(), UUID.randomUUID());
        require(root.open(acknowledged, owner, 0L, RecoveryFaultInjector.NONE),
                "child-write fixture could not open its root");

        OperationMutationGate.GateToken claimWriteClose = gate.close();
        require(!root.isTaskTickAllowed(), "child-write submission did not close the gate");
        require(MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false),
                "the exact published child write was not eligible to rearm its root");
        require(MinecraftChainResumeRuntimePort.claimWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false, false,
                        gate.isCurrentGeneration(claimWriteClose.generation())),
                "the exact published claim write was not eligible to rearm its root");
        require(root.openIfGateGeneration(acknowledged, owner, 0L,
                        RecoveryFaultInjector.NONE, claimWriteClose.generation())
                        && root.isTaskTickAllowed(),
                "the exact published child write did not rearm its root");

        gate.close();
        ChainTicket newer = acknowledged.journalLease(
                acknowledged.ownership().leaseOwner(),
                acknowledged.ownership().leaseExpiryEpochMs(), UUID.randomUUID());
        require(!MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, newer, true, false),
                "a stale child acknowledgement could rearm a newer durable revision");
        require(!MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, true),
                "an active interruption could rearm the child gate");
        require(!MinecraftChainResumeRuntimePort.claimWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, true, false, true)
                        && gate.isClosed() && !root.isTaskTickAllowed(),
                "a queued claim acknowledgement reopened across a handoff closure");
        require(!MinecraftChainResumeRuntimePort.claimWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false, true, true),
                "a claim acknowledgement bypassed an unsettled active-tick journal");
        OperationMutationGate.GateToken pendingCancelClaim = gate.close();
        gate.close();
        require(!MinecraftChainResumeRuntimePort.claimWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false, false,
                        gate.isCurrentGeneration(pendingCancelClaim.generation()))
                        && !root.openIfGateGeneration(acknowledged, owner, 0L,
                        RecoveryFaultInjector.NONE, pendingCancelClaim.generation())
                        && gate.isClosed() && !root.isTaskTickAllowed(),
                "a pending claim acknowledgement reopened after operator cancellation");
        OperationMutationGate.GateToken pendingShutdownClaim = gate.close();
        gate.close();
        require(!MinecraftChainResumeRuntimePort.claimWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false, false,
                        gate.isCurrentGeneration(pendingShutdownClaim.generation()))
                        && !root.openIfGateGeneration(acknowledged, owner, 0L,
                        RecoveryFaultInjector.NONE, pendingShutdownClaim.generation())
                        && gate.isClosed() && !root.isTaskTickAllowed(),
                "a pending claim acknowledgement reopened after runner shutdown");
        require(!MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, false, false),
                "a replaced child runtime could rearm the gate");
        OperationExecutionRegistry.LiveOwner replacementOwner =
                new OperationExecutionRegistry.LiveOwner(
                        owner.operationId(), owner.executionId(), owner.attemptId(), UUID.randomUUID());
        require(!MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, replacementOwner,
                        acknowledged, acknowledged, true, false),
                "a replacement live-owner token inherited an old child acknowledgement");
        require(gate.isClosed() && !root.isTaskTickAllowed(),
                "a rejected child acknowledgement changed the closed gate");

        root.markDetached();
        require(!MinecraftChainResumeRuntimePort.schematicChildWriteMayRearm(
                        root, root, prepared, owner, owner,
                        acknowledged, acknowledged, true, false),
                "a detached child root could be rearmed");

        AtomicInteger cancellations = new AtomicInteger();
        AtomicReference<String> cancellationReason = new AtomicReference<>();
        MinecraftChainResumeRuntimePort.LifecycleDispatcher dispatcher =
                new MinecraftChainResumeRuntimePort.LifecycleDispatcher() {
                    @Override
                    public void attemptCompleted(UUID operationId) { }

                    @Override
                    public CompletionStage<ChainResumeCoordinator.Result> beginHandoffAsync(
                            UUID operationId, String causeToken, String reactionKindToken,
                            long nowEpochMs) {
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public CompletionStage<ChainResumeCoordinator.Result> cancelAsync(
                            UUID operationId, String reasonToken, long nowEpochMs) {
                        require(operationId.equals(acknowledged.operationId()),
                                "rearm failure cancelled the wrong operation");
                        cancellationReason.set(reasonToken);
                        cancellations.incrementAndGet();
                        return CompletableFuture.completedFuture(null);
                    }
                };
        MinecraftChainResumeRuntimePort.cancelSchematicChildRearmFailure(
                dispatcher, acknowledged.operationId(), 0L).toCompletableFuture().join();
        require(cancellations.get() == 1
                        && "schematic_child_gate_rearm_failed".equals(cancellationReason.get()),
                "exact-current rearm failure was not routed to controlled cancellation");
    }

    private static void terminalUnknownSettlesWithoutEffectCredit() {
        Fixture fixture = new Fixture(false);
        SchematicBuildKeyedStepExecutor.RootOwnedChild child = child(fixture);
        require(child.begin().toCompletableFuture().join().acknowledged()
                        && child.markEffectStarted() && child.markEffectQuiesced(),
                "terminal-unknown fixture did not reach quiesced reconciliation");
        SchematicBuildKeyedStepExecutor.JournalResult settled =
                child.settleTerminalUnknown("timeout", "deadline_expired")
                        .toCompletableFuture().join();
        require(settled.acknowledged()
                        && settled.resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.TERMINAL_UNRESOLVED
                        && child.state() == SchematicBuildKeyedStepExecutor.State.SETTLED
                        && fixture.terminalSettleCalls == 1,
                "terminal UNKNOWN was not durably settled without applied credit");
        require(child.settleTerminalUnknown("timeout", "deadline_expired")
                        .toCompletableFuture().join().acknowledged()
                        && fixture.terminalSettleCalls == 1,
                "terminal UNKNOWN replay wrote a second child settlement");
    }

    private static void terminalMarkerProjectionIsBoundedAndRestartAuthenticated() {
        SchematicBuildKeyedStepExecutor.ChildIntent intent = child(new Fixture(false)).intent();
        RecoveryCheckpoint seed = authenticatedTicket().checkpoint().current();
        Map<String, TypedValue> state = new LinkedHashMap<>();
        state.put("schematic_child_intent_id",
                new TypedValue.TokenValue(intent.intentId().toString()));
        state.put("schematic_child_checkpoint_id",
                new TypedValue.TokenValue(intent.checkpointId().toString()));
        state.put("schematic_child_checkpoint_revision",
                new TypedValue.CountValue(intent.checkpointRevision()));
        state.put("schematic_child_step_id", new TypedValue.TokenValue(intent.key().stepId()));
        state.put("schematic_child_attempt_id",
                new TypedValue.TokenValue(intent.key().attemptId().toString()));
        state.put("schematic_child_step_kind", new TypedValue.TokenValue(intent.stepKind()));
        state.put("schematic_child_status", new TypedValue.TokenValue("unknown"));
        state.put("schematic_child_effect_kind", new TypedValue.TokenValue("world_mutation"));
        state.put("schematic_child_effect_target",
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2));
        state.put("schematic_child_effect_before", new TypedValue.DigestValue("sha256", HASH));
        state.put("schematic_child_effect_after", new TypedValue.DigestValue("sha256", HASH));
        state.put("schematic_child_effect_payload", new TypedValue.DigestValue("sha256", HASH));
        state.put("schematic_child_effect_resource",
                new TypedValue.ResourceValue(ResourceKey.simple(
                        "minecraft:item", "minecraft:stone")));
        state.put("schematic_child_effect_units", new TypedValue.CountValue(1L));
        state.put("final_observed", new TypedValue.DigestValue("sha256", HASH));
        state.put("schematic_storage_snapshot", new TypedValue.TokenValue("storage_snapshot_1"));
        require(state.size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP,
                "terminal projection fixture no longer covers the maximum checkpoint shape");

        RecoveryCheckpoint base = checkpointWithState(seed, intent.checkpointId(), state);
        RecoveryCheckpoint terminal = MinecraftChainResumeRuntimePort
                .projectSchematicTerminalMarker(base, intent, "timeout", "deadline_expired");
        require(terminal.state().size() <= RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                        && terminal.state().keySet().stream()
                        .noneMatch(key -> key.startsWith("schematic_child_effect_"))
                        && terminal.state().containsKey("final_observed")
                        && terminal.state().containsKey("schematic_storage_snapshot"),
                "terminal production CAS projection retained descriptors or exceeded its field cap");

        long persistedRevision = Math.addExact(intent.checkpointRevision(), 1L);
        require(MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        terminal, intent.operationId(), intent.executionId(), persistedRevision),
                "valid compact terminal marker failed restart authentication");
        for (String key : List.of("schematic_child_intent_id", "schematic_child_checkpoint_id",
                "schematic_child_checkpoint_revision", "schematic_child_step_id",
                "schematic_child_attempt_id", "schematic_child_step_kind",
                "schematic_child_status")) {
            Map<String, TypedValue> malformed = new LinkedHashMap<>(terminal.state());
            malformed.remove(key);
            require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                            checkpointWithState(terminal, terminal.checkpointId(), malformed),
                            intent.operationId(), intent.executionId(), persistedRevision),
                    "partial terminal marker restored without " + key);
        }

        Map<String, TypedValue> malformed = new LinkedHashMap<>(terminal.state());
        malformed.put("schematic_child_attempt_id", new TypedValue.TokenValue("not_a_uuid"));
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "malformed terminal attempt identity restored");
        for (Map.Entry<String, TypedValue> corruption : Map.<String, TypedValue>of(
                "schematic_child_checkpoint_id",
                new TypedValue.TokenValue(UUID.randomUUID().toString()),
                "schematic_child_step_id", new TypedValue.TokenValue("other_step"),
                "schematic_child_step_kind", new TypedValue.TokenValue("break_unit")).entrySet()) {
            malformed = new LinkedHashMap<>(terminal.state());
            malformed.put(corruption.getKey(), corruption.getValue());
            require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                            checkpointWithState(terminal, terminal.checkpointId(), malformed),
                            intent.operationId(), intent.executionId(), persistedRevision),
                    "corrupt terminal identity restored through " + corruption.getKey());
        }
        malformed = new LinkedHashMap<>(terminal.state());
        malformed.put("schematic_child_checkpoint_revision",
                new TypedValue.TokenValue(Long.toString(intent.checkpointRevision())));
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "terminal marker accepted a non-count revision field");
        malformed = new LinkedHashMap<>(terminal.state());
        malformed.put("schematic_child_checkpoint_revision",
                new TypedValue.CountValue(persistedRevision));
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "terminal marker accepted a revision that was never durably published before it");
        malformed = new LinkedHashMap<>(terminal.state());
        malformed.remove("schematic_child_terminal_reason");
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "partial terminal decision restored authority");
        malformed = new LinkedHashMap<>();
        malformed.put("schematic_child_effect_kind", new TypedValue.TokenValue("world_mutation"));
        malformed.put("final_observed", new TypedValue.DigestValue("sha256", HASH));
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "orphan child effect descriptor was treated as an absent marker");
        malformed = new LinkedHashMap<>(terminal.state());
        malformed.put("schematic_child_effect_kind", new TypedValue.TokenValue("world_mutation"));
        require(!MinecraftChainResumeRuntimePort.schematicChildMarkerRestartStateValid(
                        checkpointWithState(terminal, terminal.checkpointId(), malformed),
                        intent.operationId(), intent.executionId(), persistedRevision),
                "terminal marker restored with a stale child effect descriptor");
    }

    private static void publicSurfaceCannotMintAuthority() {
        require(Modifier.isFinal(SchematicBuildKeyedStepExecutor.class.getModifiers()),
                "schematic capability can be subclassed as a fake marker");
        require(Modifier.isFinal(SchematicBuildKeyedStepExecutor.ChildReceipt.class.getModifiers()),
                "child receipt can be subclassed as a fake receipt");
        require(Modifier.isFinal(SchematicBuildKeyedStepExecutor.JournalResult.class.getModifiers()),
                "journal result can be subclassed as a fake result");
        require(Modifier.isFinal(SchematicBuildKeyedStepExecutor.ChildObservation.class.getModifiers()),
                "live observation can be subclassed as a fake observation");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildKeyedStepExecutor.ChildIntent.class).getModifiers()),
                "caller can construct a child intent");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildKeyedStepExecutor.ChildReceipt.class).getModifiers()),
                "caller can construct a child receipt");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildKeyedStepExecutor.JournalResult.class).getModifiers()),
                "caller can construct a journal result");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildKeyedStepExecutor.ChildObservation.class).getModifiers()),
                "caller can construct a live observation");
        require(Modifier.isFinal(SchematicBuildCheckpointAuthority.CASGrant.class.getModifiers()),
                "CAS grant can be subclassed as a fake checkpoint publication");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildCheckpointAuthority.CASGrant.class).getModifiers()),
                "CAS grant constructor escaped the checkpoint authority");
        require(Modifier.isFinal(SchematicBuildKeyedStepExecutor.ServerGeneration.class.getModifiers()),
                "server generation token can be subclassed as a caller marker");
        require(Modifier.isPrivate(singleConstructor(
                        SchematicBuildKeyedStepExecutor.ServerGeneration.class).getModifiers()),
                "server generation token constructor escaped recovery admission");
        boolean typedGenerationConstructor = false;
        for (Constructor<?> constructor : SchematicBuildCheckpointAuthority.class
                .getDeclaredConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (parameters.length == 6) {
                typedGenerationConstructor = parameters[5]
                        == SchematicBuildKeyedStepExecutor.ServerGeneration.class;
            }
        }
        require(typedGenerationConstructor,
                "grant-capable authority accepted a caller-owned Object generation token");
        try {
            Method probe = SchematicBuildCheckpointAuthority.class.getDeclaredMethod(
                    "installGrantPublicationProbesForTest", Runnable.class, Runnable.class);
            require(!Modifier.isPublic(probe.getModifiers()),
                    "grant lifecycle race probe escaped the internal test seam");
        } catch (NoSuchMethodException missingProbe) {
            throw new AssertionError("grant lifecycle race probe disappeared", missingProbe);
        }
        try {
            Field registryField = SchematicBuildCheckpointAuthority.class
                    .getDeclaredField("grantRegistry");
            require(!Modifier.isStatic(registryField.getModifiers()),
                    "CAS grant registry escaped the authority lifecycle as a static field");
            Field issuedField = registryField.getType().getDeclaredField("issued");
            require(java.util.WeakHashMap.class.isAssignableFrom(issuedField.getType()),
                    "CAS grant registry retained strong grant keys");
        } catch (NoSuchFieldException missingLifecycleFence) {
            throw new AssertionError("CAS grant lifecycle registry shape changed", missingLifecycleFence);
        }
        for (Method method : SchematicBuildCheckpointAuthority.CASGrant.class.getDeclaredMethods()) {
            require(!Modifier.isPublic(method.getModifiers()) || !method.getName().equals("issued"),
                    "CAS grant issuer escaped the checkpoint authority");
        }
        for (Method method : SchematicBuildKeyedStepExecutor.class.getDeclaredMethods()) {
            require(!Modifier.isPublic(method.getModifiers())
                            || (!method.getName().equals("serverOwned")
                            && !method.getName().equals("serverTemplate")
                            && !method.getName().equals("bindServer")),
                    "server authority factory escaped the recovery package");
        }
        for (Class<?> nested : SchematicBuildKeyedStepExecutor.class.getDeclaredClasses()) {
            require(!nested.getSimpleName().equals("AuthenticatedRoot"),
                    "legacy caller-mintable authenticated root remains");
        }
        for (Method method : SchematicBuildKeyedStepExecutor.Bound.class.getDeclaredMethods()) {
            require(!Modifier.isPublic(method.getModifiers())
                            || !method.getName().equals("authenticated"),
                    "bound capability exposed a caller-forgeable authentication marker");
        }
        for (Method method : SchematicBuildCheckpointAuthority.Bound.class.getDeclaredMethods()) {
            require(!Modifier.isPublic(method.getModifiers())
                            || !method.getName().equals("acknowledgeGrantAsync"),
                    "task-facing checkpoint capability can mint a child grant");
        }
        SchematicBuildKeyedStepExecutor incomplete =
                SchematicBuildKeyedStepExecutor.incomplete();
        require(!incomplete.isServerOwnedCapability(),
                "incomplete public placeholder passed the private server seal");
        expectThrows(UnsupportedOperationException.class,
                () -> incomplete.submitKeyed(UUID.randomUUID(), "root", UUID.randomUUID(),
                        "schematic_root", task(), null, ignored -> { }),
                "public placeholder exposed a root-replacing child submission");
        try {
            GrantBinding issued = issueGrant(new Fixture(true));
            Constructor<?> constructor = singleConstructor(
                    SchematicBuildCheckpointAuthority.CASGrant.class);
            Field registryField = SchematicBuildCheckpointAuthority.CASGrant.class
                    .getDeclaredField("registry");
            registryField.setAccessible(true);
            constructor.setAccessible(true);
            UUID operationId = UUID.randomUUID();
            UUID executionId = UUID.randomUUID();
            UUID checkpointId = UUID.randomUUID();
            SchematicBuildCheckpointAuthority.CASGrant forged =
                    (SchematicBuildCheckpointAuthority.CASGrant) constructor.newInstance(
                            registryField.get(issued.grant()), operationId, executionId,
                            checkpointId, 1L, 0L);
            require(!forged.matches(operationId, executionId, checkpointId, 1L),
                    "reflectively constructed CAS grant passed the issuer identity fence");
            expectThrows(IllegalArgumentException.class,
                    () -> SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                            issued.template(), forged),
                    "reflectively forged CAS grant crossed the executor binding fence");
        } catch (ReflectiveOperationException inaccessible) {
            // A runtime that blocks private reflection still satisfies the private-constructor
            // shape assertion above; the normal self-test runtime exercises the identity registry.
        }
    }

    private static void rootIdentitySurvivesChildLifecycle() {
        Fixture fixture = new Fixture(true);
        BoundArtifacts artifacts = artifacts(fixture);
        SchematicBuildKeyedStepExecutor.Bound bound = artifacts.bound();
        SchematicBuildKeyedStepExecutor.ChildKey identityKey = bound.childKey(
                "identity-probe", UUID.randomUUID(), "identity_probe");
        require(identityKey.executionId().equals(bound.executionId()),
                "authenticated bound lost the exact execution identity");

        TaskStepExecutorAdapterSelfTest.ChainPreflightHarness adapter =
                new TaskStepExecutorAdapterSelfTest.ChainPreflightHarness(() -> false);
        StepExecution installedRoot = adapter.createRunningExecution(
                "schematic-root", "schematic_build", "installed_authoritatively");
        AtomicInteger rootCallbacks = new AtomicInteger();
        Task rootTask = task();
        adapter.seedAuthoritative(installedRoot, rootTask, rootCallbacks::incrementAndGet);

        SchematicBuildKeyedStepExecutor.ChildKey key =
                bound.childKey("place-0", UUID.randomUUID(), "place_unit");
        SchematicBuildKeyedStepExecutor.Bound childBound = bound.forChild(key);
        require("place-0".equals(childBound.stepId())
                        && key.attemptId().equals(childBound.attemptId())
                        && key.stepKind().equals(childBound.stepKind()),
                "child-bound capability lost exact step/attempt identity");
        SchematicBuildKeyedStepExecutor.ChildKey mutatedKey =
                new SchematicBuildKeyedStepExecutor.ChildKey(
                        key.operationId(), key.executionId(), key.stepId(), key.attemptId(),
                        "verify_unit");
        expectThrows(IllegalArgumentException.class,
                () -> childBound.forChild(mutatedKey),
                "mutated child step kind crossed the exact-key narrowing fence");
        expectThrows(IllegalArgumentException.class,
                () -> childBound.openChild(mutatedKey, task()),
                "mutated child step kind crossed the exact-key fence");
        SchematicBuildKeyedStepExecutor.RootOwnedChild child = childBound.openChild(key, task());
        require(child.begin().toCompletableFuture().join().acknowledged(),
                "child intent did not cross its durable CAS fence");
        require(child.markEffectStarted() && child.effectMayRun(),
                "child became effect-capable before authorization");
        require(adapter.getActiveExecution().orElse(null) == installedRoot,
                "root-owned child replaced the installed adapter root");
        require(child.settle().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "trusted adapter receipt did not settle the child");
        require(adapter.getActiveExecution().orElse(null) == installedRoot
                        && rootCallbacks.get() == 0,
                "child settlement terminalized/replaced the root callback");
    }

    private static void retryAndExceptionEnterReconcileAndSettleOnce() {
        Fixture retryFixture = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild retry = child(retryFixture);
        require(retry.begin().toCompletableFuture().join().acknowledged()
                        && retry.markEffectStarted(), "retry fixture did not start");
        retryFixture.failNextSettle = true;
        SchematicBuildKeyedStepExecutor.JournalResult retryResult = retry.settle()
                .toCompletableFuture().join();
        require(retryResult.status() == SchematicBuildKeyedStepExecutor.Status.RETRY
                        && retry.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING,
                "receipt RETRY stranded the child in SETTLE_PENDING");
        require(retryFixture.settleCalls == 1, "receipt retry duplicated the settle CAS");
        require(retry.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                        && retry.state() == SchematicBuildKeyedStepExecutor.State.SETTLED,
                "receipt RETRY did not reconcile to one terminal settlement");
        retry.reconcile().toCompletableFuture().join();
        retry.begin().toCompletableFuture().join();
        retry.settle().toCompletableFuture().join();
        require(retryFixture.settleCalls == 1 && retryFixture.reconcileCalls == 1,
                "late/duplicate callbacks regressed or repeated terminal settlement");

        Fixture exceptionalFixture = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild exceptional = child(exceptionalFixture);
        require(exceptional.begin().toCompletableFuture().join().acknowledged()
                        && exceptional.markEffectStarted(), "exception fixture did not start");
        exceptionalFixture.throwNextSettle = true;
        SchematicBuildKeyedStepExecutor.JournalResult exceptionResult = exceptional.settle()
                .toCompletableFuture().join();
        require(exceptionResult.status() == SchematicBuildKeyedStepExecutor.Status.RETRY
                        && exceptional.state()
                        == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING,
                "exceptional receipt persist left a null SETTLE_PENDING future");
        require(exceptional.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "exceptional receipt persist did not recover through live reconciliation");

        Fixture duplicateFixture = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild duplicate = child(duplicateFixture);
        require(duplicate.begin().toCompletableFuture().join().acknowledged()
                        && duplicate.markEffectStarted(), "duplicate callback fixture did not start");
        duplicateFixture.duplicateSettleCallbacks = true;
        require(duplicate.settle().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                        && duplicate.state() == SchematicBuildKeyedStepExecutor.State.SETTLED,
                "first settlement callback did not settle the child");
        require(duplicateFixture.settleCalls == 1,
                "duplicate settlement callback invoked the journal twice");
    }

    /** Registry-backed physical children; invoked by the bootstrapped schematic suite. */
    public static void resourceDispatchWaitsForBegin() {
        for (boolean cancelBeforeAck : new boolean[]{false, true}) {
            Fixture fixture = new Fixture(false);
            fixture.delayBegin = true;
            fixture.delayReconcile = true;
            fixture.observationKind = SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_NOT_APPLIED;
            issueGrant(fixture, (issued, authority) -> {
                var bound = SchematicBuildKeyedStepExecutor.serverOwned(issued.template()).bindServer(
                        SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                issued.template(), issued.grant()));
                SchematicBuildResumeSelfTest.resourceDispatchWaitsForBegin(bound, authority, () -> {
                    require(fixture.delayedBegin != null && fixture.intents.size() == 1,
                            "repeated root dispatch did not retain exactly one pending begin");
                    fixture.delayedBegin.complete(SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            fixture.delayedBeginIntent,
                            SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED));
                }, () -> {
                    require(fixture.delayedReconcile != null && fixture.reconcileCalls == 1,
                            "cold cancellation did not retain exactly one pending no-effect settlement");
                    fixture.settled.add(fixture.delayedReconcileIntent.key());
                    fixture.delayedReconcile.complete(SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            fixture.delayedReconcileIntent, SchematicBuildKeyedStepExecutor.Resolution.SETTLED));
                }, cancelBeforeAck);
            });
            require(fixture.reconcileCalls == 1 && fixture.settleCalls == 0 && fixture.settled.size() == 1,
                    "cold cancellation skipped its journal fence or credited a physical gather receipt");
        }
    }

    private static void reconcileNotAppliedReauthorizesSameChild() {
        Fixture fixture = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild child = child(fixture);
        SchematicBuildKeyedStepExecutor.ChildKey originalKey = child.key();
        require(child.begin().toCompletableFuture().join().acknowledged()
                        && child.markEffectStarted() && child.markEffectQuiesced(),
                "not-applied fixture did not enter reconcile ownership");
        fixture.reconcileNotApplied = true;
        SchematicBuildKeyedStepExecutor.JournalResult result = child.reconcile()
                .toCompletableFuture().join();
        require(result.resolution() == SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED
                        && child.state() == SchematicBuildKeyedStepExecutor.State.AUTHORIZED,
                "proven not-applied effect did not reauthorize the durable child");
        require(originalKey.equals(child.key()) && child.markEffectStarted()
                        && child.state() == SchematicBuildKeyedStepExecutor.State.IN_FLIGHT
                        && fixture.reconcileCalls == 1,
                "not-applied reconciliation minted or duplicated a child attempt");
    }

    public static void legacyFoundationCleanupSettlesWithoutBreaking() {
        for (var observed : List.of(Blocks.DIRT.defaultBlockState(), Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState())) {
            Fixture fixture = new Fixture(false);
            fixture.reconcileNotApplied = true;
            fixture.observationKind = SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_NOT_APPLIED;
            SchematicBuildKeyedStepExecutor.Bound bound = artifacts(fixture).bound();
            SchematicScaffoldLifetimeSelfTest.legacyFoundationCleanupRecovery(bound, observed, root -> {
                fixture.foundationRecoveryRoot = root;
                SchematicBuildTask.KeyedStep original = root.activeKeyedStep();
                fixture.intents.add(bound.childKey(original.stepId(), original.attemptId(), "clean_scaffold"));
            });
            boolean unchanged = observed.is(Blocks.DIRT);
            require(fixture.settleCalls == (unchanged ? 1 : 0)
                            && fixture.reconcileCalls == (unchanged ? 1 : 0),
                    "legacy foundation cleanup did not settle exactly one no-effect child, or credited drift");
        }
    }

    private static void wrongBindingAndLiveEvidenceAreRejected() {
        Fixture firstFixture = new Fixture(true);
        Fixture wrongFixture = new Fixture(true);
        SchematicBuildKeyedStepExecutor.Bound first = artifacts(firstFixture).bound();
        SchematicBuildKeyedStepExecutor.Bound wrong = artifacts(wrongFixture).bound();
        SchematicBuildKeyedStepExecutor.RootOwnedChild wrongChild = wrong.openChild(
                wrong.childKey("wrong", UUID.randomUUID(), "place_unit"), task());
        SchematicBuildKeyedStepExecutor.RootOwnedChild firstChild = first.openChild(
                first.childKey("first", UUID.randomUUID(), "place_unit"), task());
        firstFixture.overrideBegin = SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                wrongChild.intent(), SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED);
        require(firstChild.begin().toCompletableFuture().join().reason()
                        == SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT
                        && firstChild.state() == SchematicBuildKeyedStepExecutor.State.REJECTED,
                "journal result from a different checkpoint authority was accepted");

        Fixture nonLive = new Fixture(false);
        SchematicBuildKeyedStepExecutor.RootOwnedChild uncertain = child(nonLive);
        require(uncertain.begin().toCompletableFuture().join().acknowledged()
                        && uncertain.markEffectStarted(), "non-live fixture did not start");
        SchematicBuildKeyedStepExecutor.JournalResult missing = uncertain.settle()
                .toCompletableFuture().join();
        require(missing.reason() == SchematicBuildKeyedStepExecutor.Reason.EFFECT_EVIDENCE_MISSING
                        && uncertain.state()
                        == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING
                        && nonLive.settleCalls == 0 && nonLive.receiptCalls == 1,
                "non-live EFFECT_APPLIED evidence crossed the receipt fence");
        nonLive.observationKind = SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED;
        require(uncertain.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "trusted live observation did not settle the uncertain child");
    }

    private static void delayedSettleCoalescesAndQuiescenceIsExplicit() {
        Fixture delayed = new Fixture(true);
        delayed.delaySettle = true;
        SchematicBuildKeyedStepExecutor.RootOwnedChild child = child(delayed);
        require(child.begin().toCompletableFuture().join().acknowledged()
                        && child.markEffectStarted(), "delayed fixture did not start");
        CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> first = child.settle();
        CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> second = child.settle();
        require(first == second && delayed.receiptCalls == 1 && delayed.settleCalls == 1,
                "second settle queried evidence or issued a second CAS while pending");
        delayed.completeDelayedSettle();
        require(first.toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                        && child.state() == SchematicBuildKeyedStepExecutor.State.SETTLED,
                "delayed settle did not resolve the original future exactly once");

        Fixture throwingReceipt = new Fixture(true);
        throwingReceipt.throwReceipt = true;
        SchematicBuildKeyedStepExecutor.RootOwnedChild throwing = child(throwingReceipt);
        require(throwing.begin().toCompletableFuture().join().acknowledged()
                        && throwing.markEffectStarted(), "throwing receipt fixture did not start");
        require(throwing.settle().toCompletableFuture().join().reason()
                        == SchematicBuildKeyedStepExecutor.Reason.EFFECT_EVIDENCE_MISSING
                        && throwing.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING,
                "receipt provider exception did not enter reconcile-owned state");
        require(throwing.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "receipt provider exception did not recover through reconciliation");

        Fixture mismatch = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild mismatched = child(mismatch);
        SchematicBuildKeyedStepExecutor.RootOwnedChild foreign = child(new Fixture(true));
        mismatch.mismatchedIntent = foreign.intent();
        require(mismatched.begin().toCompletableFuture().join().acknowledged()
                        && mismatched.markEffectStarted(), "mismatched receipt fixture did not start");
        require(mismatched.settle().toCompletableFuture().join().reason()
                        == SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT
                        && mismatched.state()
                        == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING,
                "mismatched receipt was allowed to cross the settlement fence");
        require(mismatched.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "mismatched receipt did not recover through reconciliation");

        Fixture inFlight = new Fixture(true);
        SchematicBuildKeyedStepExecutor.RootOwnedChild inFlightChild = child(inFlight);
        require(inFlightChild.begin().toCompletableFuture().join().acknowledged()
                        && inFlightChild.markEffectStarted(), "in-flight reconcile fixture did not start");
        require(inFlightChild.reconcile().toCompletableFuture().join().reason()
                        == SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT
                        && inFlight.reconcileCalls == 0,
                "live reconcile was allowed while the physical task was still in flight");
        require(inFlightChild.markEffectQuiesced(),
                "physical task could not enter the reconcile-owned state");
        require(inFlightChild.reconcile().toCompletableFuture().join().resolution()
                        == SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                "quiesced task did not reconcile through the trusted live path");
    }

    private static void grantCloseRacesAreFenced() {
        fastPathCloseBeforeGrantRegistrationIsEmpty();
        asyncCompletionCloseBeforeGrantRegistrationIsEmpty();
    }

    private static void fastPathCloseBeforeGrantRegistrationIsEmpty() {
        Fixture publisherFixture = new Fixture(true);
        Fixture raceFixture = new Fixture(true);
        Path root = null;
        try {
            root = Files.createTempDirectory("schematic-grant-close-fast-path-");
            try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-grant-close-fast-path", ticket -> null)) {
                SchematicBuildKeyedStepExecutor.ServerTemplate publisherTemplate =
                        SchematicBuildKeyedStepExecutor.serverTemplate(
                                publisherFixture, publisherFixture, publisherFixture);
                ChainTicket initial = authenticatedTicket();
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket expected = createRunning(store, initial, gate);
                openGate(gate, expected);
                SchematicBuildCheckpointAuthority publisher =
                        new SchematicBuildCheckpointAuthority(store, gate,
                                expected.operationId(), expected.identity().executionId(), expected,
                                publisherTemplate.serverGeneration());
                SchematicBuildKeyedStepExecutor.ServerTemplate boundPublisherTemplate =
                        publisherTemplate.withAuthority(publisher);
                GrantRequest request = nextRequest(expected);
                SchematicBuildCheckpointAuthority.CASGrant publishedGrant = publisher
                        .acknowledgeGrantAsync(request.checkpoint(),
                                request.receipts(), request.frozenIdentityFingerprints(),
                                request.nextRecovery()).toCompletableFuture().join().orElseThrow();
                publisher.close();
                require(!publishedGrant.matches(publishedGrant.operationId(),
                                publishedGrant.executionId(), publishedGrant.checkpointId(),
                                publishedGrant.publishedRevision()),
                        "revoked grant remained authoritative after server close");
                expectThrows(IllegalArgumentException.class,
                        () -> SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                boundPublisherTemplate, publishedGrant),
                        "closed issuer accepted a revoked grant binding");

                ChainTicket persisted = store.get(initial.operationId()).orElseThrow();
                SchematicBuildKeyedStepExecutor.ServerTemplate raceTemplate =
                        SchematicBuildKeyedStepExecutor.serverTemplate(
                                raceFixture, raceFixture, raceFixture);
                SchematicBuildCheckpointAuthority raceAuthority =
                        new SchematicBuildCheckpointAuthority(store, gate,
                                persisted.operationId(), persisted.identity().executionId(), persisted,
                                raceTemplate.serverGeneration());
                installPublicationProbes(raceAuthority, raceAuthority::close, () -> { });
                require(raceAuthority.acknowledgeGrantAsync(request.checkpoint(),
                                request.receipts(), request.frozenIdentityFingerprints(),
                                request.nextRecovery()).toCompletableFuture().join().isEmpty(),
                        "close between fast-path validation and grant registration returned a grant");
                require(store.get(initial.operationId()).orElseThrow().recordRevision()
                                == persisted.recordRevision(),
                        "fast-path close race performed an unexpected checkpoint CAS");
            }
        } catch (Exception failure) {
            throw new AssertionError("fast-path grant close race fixture failed", failure);
        } finally {
            deleteTree(root, "fast-path grant close race cleanup failed");
        }
    }

    private static void asyncCompletionCloseBeforeGrantRegistrationIsEmpty() {
        Fixture fixture = new Fixture(true);
        ConcurrentLinkedQueue<Runnable> queued = new ConcurrentLinkedQueue<>();
        CountDownLatch acknowledgementQueued = new CountDownLatch(1);
        AtomicBoolean holdWrites = new AtomicBoolean();
        Executor writer = command -> {
            if (holdWrites.get()) {
                queued.add(command);
                acknowledgementQueued.countDown();
            } else command.run();
        };
        Path root = null;
        try {
            root = Files.createTempDirectory("schematic-grant-close-async-");
            try (ChainTicketStore store = new ChainTicketStore(root, writer,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-grant-close-async", ticket -> null)) {
                ChainTicket initial = authenticatedTicket();
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket expected = createRunning(store, initial, gate);
                openGate(gate, expected);
                SchematicBuildKeyedStepExecutor.ServerTemplate template =
                        SchematicBuildKeyedStepExecutor.serverTemplate(fixture, fixture, fixture);
                SchematicBuildCheckpointAuthority authority =
                        new SchematicBuildCheckpointAuthority(store, gate,
                                expected.operationId(), expected.identity().executionId(), expected,
                                template.serverGeneration());
                GrantRequest request = nextRequest(expected);
                holdWrites.set(true);
                CompletionStage<Optional<SchematicBuildCheckpointAuthority.CASGrant>> pending =
                        authority.acknowledgeGrantAsync(request.checkpoint(),
                                 request.receipts(), request.frozenIdentityFingerprints(),
                                 request.nextRecovery());
                require(awaitLatch(acknowledgementQueued),
                        "async grant fixture did not reach the post-write acknowledgement barrier");
                installPublicationProbes(authority, () -> { }, authority::close);
                holdWrites.set(false);
                Runnable queuedWrite;
                while ((queuedWrite = queued.poll()) != null) queuedWrite.run();
                require(pending.toCompletableFuture().join().isEmpty(),
                        "close during async completion/register returned a grant");
                require(store.get(initial.operationId()).orElseThrow().checkpoint().current()
                                .equals(request.checkpoint()),
                        "async close race lost the already-published checkpoint");
            }
        } catch (Exception failure) {
            throw new AssertionError("async grant close race fixture failed", failure);
        } finally {
            deleteTree(root, "async grant close race cleanup failed");
        }
    }

    private static void duplicateGrantAckIsIdempotentAcrossRestart() {
        Fixture fixture = new Fixture(true);
        Fixture restartFixture = new Fixture(true);
        Path root = null;
        try {
            root = Files.createTempDirectory("schematic-grant-idempotence-");
            try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-grant-idempotence", ticket -> null)) {
                SchematicBuildKeyedStepExecutor.ServerTemplate baseTemplate =
                        SchematicBuildKeyedStepExecutor.serverTemplate(fixture, fixture, fixture);
                ChainTicket initial = authenticatedTicket();
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket expected = createRunning(store, initial, gate);
                openGate(gate, expected);
                SchematicBuildCheckpointAuthority authority =
                        new SchematicBuildCheckpointAuthority(store, gate,
                                expected.operationId(), expected.identity().executionId(), expected,
                                baseTemplate.serverGeneration());
                SchematicBuildKeyedStepExecutor.ServerTemplate template =
                        baseTemplate.withAuthority(authority);
                SchematicBuildCheckpointAuthority customAuthority =
                        new SchematicBuildCheckpointAuthority(store,
                                new OperationMutationGate(initial.operationId()),
                                expected.operationId(), expected.identity().executionId(), expected,
                                baseTemplate.serverGeneration());
                expectThrows(IllegalArgumentException.class,
                        () -> baseTemplate.withAuthority(customAuthority),
                        "same-generation custom authority replaced the canonical owner");
                GrantRequest request = nextRequest(expected);

                SchematicBuildCheckpointAuthority.CASGrant first = authority
                        .acknowledgeGrantAsync(request.checkpoint(), request.receipts(),
                                request.frozenIdentityFingerprints(), request.nextRecovery())
                        .toCompletableFuture().join().orElseThrow();
                long publishedRevision = store.get(initial.operationId()).orElseThrow()
                        .recordRevision();
                SchematicBuildCheckpointAuthority.CASGrant duplicate = authority
                        .acknowledgeGrantAsync(request.checkpoint(), request.receipts(),
                                request.frozenIdentityFingerprints(), request.nextRecovery())
                        .toCompletableFuture().join().orElseThrow();
                require(first == duplicate,
                        "same-authority duplicate acknowledgement minted a second grant object");
                require(store.get(initial.operationId()).orElseThrow().recordRevision()
                                == publishedRevision,
                        "same-authority duplicate acknowledgement performed another ticket CAS");

                SchematicBuildKeyedStepExecutor executor =
                        SchematicBuildKeyedStepExecutor.serverOwned(template);
                SchematicBuildKeyedStepExecutor.Bound bound = executor.bindServer(
                        SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                template, first));
                SchematicBuildKeyedStepExecutor.ChildKey key = bound.childKey(
                        "place-duplicate", UUID.randomUUID(), "place_unit");
                SchematicBuildKeyedStepExecutor.ChildIntent firstIntent = bound.openChild(
                        key, task()).intent();

                ChainTicket persisted = store.get(initial.operationId()).orElseThrow();
                SchematicBuildKeyedStepExecutor.ServerTemplate restartBase =
                        SchematicBuildKeyedStepExecutor.serverTemplate(
                                restartFixture, restartFixture, restartFixture);
                OperationMutationGate restartGate = new OperationMutationGate(initial.operationId());
                openGate(restartGate, persisted);
                SchematicBuildCheckpointAuthority restartedAuthority =
                        new SchematicBuildCheckpointAuthority(store, restartGate,
                                persisted.operationId(), persisted.identity().executionId(), persisted,
                                restartBase.serverGeneration());
                SchematicBuildKeyedStepExecutor.ServerTemplate restartTemplate =
                        restartBase.withAuthority(restartedAuthority);
                SchematicBuildCheckpointAuthority.CASGrant restarted = restartedAuthority
                        .acknowledgeGrantAsync(request.checkpoint(), request.receipts(),
                                request.frozenIdentityFingerprints(), request.nextRecovery())
                        .toCompletableFuture().join().orElseThrow();
                require(first.operationId().equals(restarted.operationId())
                                && first.executionId().equals(restarted.executionId())
                                && first.checkpointId().equals(restarted.checkpointId())
                                && first.publishedRevision() == restarted.publishedRevision(),
                        "restart retry changed the durable grant identity or revision");
                require(store.get(initial.operationId()).orElseThrow().recordRevision()
                                == publishedRevision,
                        "restart retry performed a second checkpoint CAS");

                SchematicBuildKeyedStepExecutor restartExecutor =
                        SchematicBuildKeyedStepExecutor.serverOwned(restartTemplate);
                SchematicBuildKeyedStepExecutor.Bound restartBound = restartExecutor.bindServer(
                        SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                restartTemplate, restarted));
                expectThrows(IllegalArgumentException.class,
                        () -> SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                restartTemplate, first),
                        "old-generation grant crossed the restarted server template fence");
                expectThrows(IllegalArgumentException.class,
                        () -> SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                template, restarted),
                        "different authority grant crossed the canonical template fence");
                SchematicBuildKeyedStepExecutor.ChildIntent restartIntent = restartBound.openChild(
                        key, task()).intent();
                require(firstIntent.intentId().equals(restartIntent.intentId())
                                && firstIntent.receiptId().equals(restartIntent.receiptId()),
                        "restart retry changed deterministic child intent/receipt identity");

                SchematicBuildKeyedStepExecutor.RootOwnedChild child = bound.openChild(key, task());
                require(child.begin().toCompletableFuture().join().acknowledged()
                                && child.markEffectStarted(),
                        "idempotence fixture could not authorize the one physical effect");
                require(child.settle().toCompletableFuture().join().resolution()
                                == SchematicBuildKeyedStepExecutor.Resolution.SETTLED
                                && fixture.settleCalls == 1,
                        "duplicate/restart acknowledgement caused more than one physical effect");

                require(authority.consumeGrant(first),
                        "terminal child grant was not consumed exactly once");
                require(!first.matches(first.operationId(), first.executionId(), first.checkpointId(),
                                first.publishedRevision()),
                        "consumed grant remained authoritative");
                expectThrows(IllegalArgumentException.class,
                        () -> SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                template, first),
                        "consumed grant remained consumable by the executor");
                authority.revokeIssuedGrants();
                require(authority.acknowledgeGrantAsync(request.checkpoint(), request.receipts(),
                                request.frozenIdentityFingerprints(), request.nextRecovery())
                        .toCompletableFuture().join().isEmpty(),
                        "server-shutdown authority minted a grant for an old generation");
                restartedAuthority.close();
            }
        } catch (Exception failure) {
            throw new AssertionError("grant idempotence fixture failed", failure);
        } finally {
            if (root != null) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                } catch (Exception cleanup) {
                    throw new AssertionError("grant idempotence cleanup failed", cleanup);
                }
            }
        }
    }

    /** Public for the broader recovery selftest; registration itself remains server-package-only. */
    public static void factoryRegistrationIsServerStartOnly() {
        Fixture fixture = new Fixture(true);
        BoundArtifacts artifacts = artifacts(fixture);
        SchematicBuildRecoveryTask.FactoryKey key = SchematicBuildRecoveryTask.FactoryKey.canonical();
        SchematicBuildRecoveryTask.TaskFactory stable = request -> task();
        SchematicBuildReconstructionAuthority reconstruction = request ->
                SchematicBuildReconstructionAuthority.ReconstructionResult.ready(
                        new SchematicBuildReconstructionAuthority.ReconstructionSeed(
                                "playerengine:test-authority", "catalog_generation_1", HASH, HASH,
                                HASH, List.of(), List.of()));
        SchematicBuildFactoryRegistry registry = new SchematicBuildFactoryRegistry();
        require(registry.register(key, stable, artifacts.executor, reconstruction).status()
                        == SchematicBuildFactoryRegistry.Status.REGISTERED,
                "complete server-start binding was not registered");
        require(registry.register(key, stable, artifacts.executor, reconstruction).status()
                        == SchematicBuildFactoryRegistry.Status.ALREADY_REGISTERED,
                "same-generation registration was not identity-stable");
        SchematicBuildKeyedStepExecutor incomplete =
                SchematicBuildKeyedStepExecutor.incomplete();
        require(registry.register(key, stable, incomplete, reconstruction).status()
                        == SchematicBuildFactoryRegistry.Status.INCOMPLETE
                        && registry.find(key).orElseThrow() == stable,
                "incomplete caller capability poisoned the complete binding");
        require(registry.register(key, request -> task(), artifacts.executor, reconstruction).status()
                        == SchematicBuildFactoryRegistry.Status.CONFLICT,
                "capturing invocation factory replaced the server-start binding");

        SchematicBuildFactoryRegistry restarted = new SchematicBuildFactoryRegistry();
        require(restarted.register(key, stable, artifacts.executor, reconstruction).accepted()
                        && restarted.find(key).orElseThrow() == stable,
                "restart did not restore the same server-start factory identity");
        SchematicBuildFactoryRegistry incompleteRegistry = new SchematicBuildFactoryRegistry();
        require(incompleteRegistry.register(key, stable).status()
                        == SchematicBuildFactoryRegistry.Status.INCOMPLETE
                        && incompleteRegistry.findBinding(key).isEmpty(),
                "incomplete invocation registration was inserted");
        require(incompleteRegistry.register(key, stable, artifacts.executor, reconstruction).accepted(),
                "complete registration could not follow rejected incomplete registration");
    }

    private static SchematicBuildKeyedStepExecutor.RootOwnedChild child(Fixture fixture) {
        SchematicBuildKeyedStepExecutor.Bound bound = artifacts(fixture).bound();
        return bound.openChild(bound.childKey("child", UUID.randomUUID(), "place_unit"), task());
    }

    /** The lifecycle race fixtures reach this package-private hook only reflectively. */
    private static void installPublicationProbes(
            SchematicBuildCheckpointAuthority authority,
            Runnable beforeRegistration,
            Runnable afterRegistration
    ) {
        try {
            Method method = SchematicBuildCheckpointAuthority.class.getDeclaredMethod(
                    "installGrantPublicationProbesForTest", Runnable.class, Runnable.class);
            method.setAccessible(true);
            method.invoke(authority, beforeRegistration, afterRegistration);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("grant lifecycle probe was not installed", failure);
        }
    }

    private static void deleteTree(Path root, String message) {
        if (root == null) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (Exception failure) {
            throw new AssertionError(message, failure);
        }
    }

    private static BoundArtifacts artifacts(Fixture fixture) {
        SchematicBuildKeyedStepExecutor.ServerTemplate template =
                SchematicBuildKeyedStepExecutor.serverTemplate(fixture, fixture, fixture);
        return new BoundArtifacts(fixture, template,
                SchematicBuildKeyedStepExecutor.serverOwned(template));
    }

    private static Constructor<?> singleConstructor(Class<?> type) {
        Constructor<?>[] constructors = type.getDeclaredConstructors();
        require(constructors.length == 1, type.getSimpleName() + " has unexpected constructors");
        return constructors[0];
    }

    private static Task task() {
        return new Task() {
            @Override public boolean isFinished() { return false; }
            @Override protected void onStart() { }
            @Override protected Task onTick() { return null; }
            @Override protected void onStop(Task interruptTask) { }
            @Override protected boolean isEqual(Task other) { return this == other; }
            @Override protected String toDebugString() { return "schematic-keyed-self-test"; }
        };
    }

    private static SchematicBuildRecoveryTask schematicRecoveryTask(
            AtomicReference<SchematicBuildKeyedStepExecutor.ChildKey> appliedKey,
            AtomicReference<ResourceReceipt> appliedEvidence,
            AtomicReference<String> obstruction,
            AtomicReference<SchematicBuildRecoveryTask.CheckpointPublisher> publisher
    ) {
        Objects.requireNonNull(appliedKey, "applied child key");
        Objects.requireNonNull(appliedEvidence, "applied child evidence");
        return new SchematicBuildRecoveryTask() {
            @Override
            public void bindSchematicCheckpointPublisher(CheckpointPublisher capability) {
                require(publisher.compareAndSet(null, capability), "fixture publisher was rebound");
            }
            @Override
            public void bindSchematicCheckpointAuthority(
                    SchematicBuildCheckpointAuthority.Bound authority) { }

            @Override
            public void bindSchematicKeyedStepExecutor(
                    SchematicBuildKeyedStepExecutor.Bound executor) { }

            @Override
            public SchematicBuildRecoveryProjection captureSchematicRecoveryCheckpoint(
                    CaptureRequest request) {
                throw new UnsupportedOperationException("unused child-write fixture capture");
            }

            @Override
            public ChildRecoveryDescriptor childRecoveryDescriptor(
                    SchematicBuildKeyedStepExecutor.ChildKey key) {
                return ChildRecoveryDescriptor.worldWithMaterialBaseline(
                        new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                        HASH, HASH, HASH,
                        ResourceKey.simple("minecraft:item", "minecraft:stone"), 1L);
            }

            @Override
            public ChildEvidence childReceiptEvidence(
                    SchematicBuildKeyedStepExecutor.ChildKey key) {
                ResourceReceipt receipt = appliedEvidence.get();
                return Objects.equals(key, appliedKey.get()) && receipt != null
                        ? ChildEvidence.applied(receipt) : ChildEvidence.unknown();
            }

            @Override
            public Map<String, TypedValue> schematicCheckpointStateOverlay() {
                Map<String, TypedValue> overlay = new LinkedHashMap<>(Map.of(
                        "final_observed", new TypedValue.DigestValue("sha256", HASH),
                        "schematic_task_phase", new TypedValue.TokenValue("prestate_clear"),
                        "schematic_storage_snapshot", new TypedValue.TokenValue("storage_snapshot_1")));
                if (obstruction.get() != null) {
                    overlay.put(PLACEMENT_RUNTIME_KEY, new PlacementRuntimeState(HASH, obstruction.get()).encoded());
                    overlay.remove("final_observed");
                }
                return Map.copyOf(overlay);
            }
        };
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static boolean awaitLatch(CountDownLatch latch) {
        try {
            return latch.await(5L, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static RecoveryCheckpoint checkpointWithState(
            RecoveryCheckpoint base,
            UUID checkpointId,
            Map<String, TypedValue> state
    ) {
        return new RecoveryCheckpoint(checkpointId, base.cursor(), base.activeStepId(),
                base.phase(), base.attemptId(), base.hardDeadlineEpochMs(),
                base.remainingActiveTickBudget(), base.checkpointCodecId(),
                base.checkpointCodecVersion(), Map.copyOf(state), base.settledReceipts());
    }

    private static <T extends Throwable> void expectThrows(
            Class<T> type, Runnable action, String message) {
        try {
            action.run();
        } catch (Throwable thrown) {
            if (type.isInstance(thrown)) return;
            throw new AssertionError(message + ": wrong exception " + thrown, thrown);
        }
        throw new AssertionError(message);
    }

    private static GrantBinding issueGrant(Fixture fixture) {
        return issueGrant(fixture, null);
    }

    private static GrantBinding issueGrant(Fixture fixture,
            BiConsumer<GrantBinding, SchematicBuildCheckpointAuthority.Bound> verifyWhileOpen) {
        Path root = null;
        try {
            root = Files.createTempDirectory("schematic-child-grant-");
            try (ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                    RecoveryFaultInjector.NONE, System::currentTimeMillis,
                    "schematic-child-grant", ticket -> null)) {
                SchematicBuildKeyedStepExecutor.ServerTemplate baseTemplate =
                        SchematicBuildKeyedStepExecutor.serverTemplate(fixture, fixture, fixture);
                ChainTicket initial = authenticatedTicket();
                OperationMutationGate gate = new OperationMutationGate(initial.operationId());
                ChainTicket expected = createRunning(store, initial, gate);
                openGate(gate, expected);
                SchematicBuildCheckpointAuthority authority =
                        new SchematicBuildCheckpointAuthority(store, gate,
                                expected.operationId(), expected.identity().executionId(), expected,
                                baseTemplate.serverGeneration());
                SchematicBuildKeyedStepExecutor.ServerTemplate template =
                        baseTemplate.withAuthority(authority);
                GrantRequest request = nextRequest(expected);
                SchematicBuildCheckpointAuthority.CASGrant grant = authority
                        .acknowledgeGrantAsync(request.checkpoint(), request.receipts(),
                                request.frozenIdentityFingerprints(), request.nextRecovery())
                        .toCompletableFuture().join().orElseThrow();
                GrantBinding issued = new GrantBinding(template, grant);
                if (verifyWhileOpen != null) verifyWhileOpen.accept(issued, authority.bound());
                return issued;
            }
        } catch (Exception failure) {
            throw new AssertionError("could not issue a durable child grant", failure);
        } finally {
            if (root != null) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                } catch (Exception cleanup) {
                    throw new AssertionError("child grant cleanup failed", cleanup);
                }
            }
        }
    }

    private static GrantRequest nextRequest(ChainTicket expected) {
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
                expected.recovery().nextEligibleTick(), "schematic_child_cas");
        return new GrantRequest(next, List.of(), List.of(HASH), nextRecovery);
    }

    private static void openGate(OperationMutationGate gate, ChainTicket ticket) {
        OperationMutationGate.GateToken token = gate.close();
        OperationExecutionRegistry.LiveOwner owner = new OperationExecutionRegistry.LiveOwner(
                ticket.operationId(), ticket.identity().executionId(),
                ticket.checkpoint().current().attemptId(), UUID.randomUUID());
        require(gate.tryOpen(token, OperationMutationGate.OpenPermit.from(ticket, owner, 0L, true),
                        RecoveryFaultInjector.NONE),
                "child grant fixture could not open the durable mutation gate");
    }

    private static ChainTicket createRunning(
            ChainTicketStore store,
            ChainTicket candidate,
            OperationMutationGate gate
    ) {
        ChainTicket accepting = new ChainTicket(
                candidate.identity(), candidate.budget(), candidate.plan(), candidate.checkpoint(),
                candidate.claims(), candidate.recovery(), new ChainTicket.OwnershipGroup(
                        ChainTicketState.PLAN_ACCEPTING, 0L, null, UUID.randomUUID(), 0L,
                        candidate.ownership().completionOwnerKey()), candidate.completion());
        TicketMutationResult created = store.createAsync(accepting, gate).toCompletableFuture().join();
        require(created.committed(), "child grant fixture create failed");
        ChainTicket persisted = store.get(accepting.operationId()).orElseThrow();
        TicketMutationResult started = store.compareAndSetAsync(
                accepting.operationId(), ChainTicketStore.ExpectedVersion.of(persisted),
                (current, nonce) -> current.advanceStateAndLease(
                        ChainTicketState.RUNNING, UUID.randomUUID(),
                        current.budget().absoluteHardDeadlineEpochMs(), nonce), gate)
                .toCompletableFuture().join();
        require(started.committed(), "child grant fixture RUNNING transition failed");
        return started.publishedTicket();
    }

    private static ChainTicket authenticatedTicket() {
        return authenticatedTicket(1_000L);
    }

    private static ChainTicket authenticatedTicket(long deadline) {
        return authenticatedTicket(deadline, "schematic");
    }

    private static ChainTicket authenticatedTicket(long deadline, String stepId) {
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        SchematicBuildRecoveryContract.FrozenSpec frozen = frozen();
        StepRecoveryContract contract = SchematicBuildRecoveryContract.step(
                stepId, frozen, List.of(), List.of(), List.of(), RetryContract.none());
        DurableChainSnapshot snapshot = DurableChainSnapshot.create(operationId, executionId,
                completionReceiptId, List.of(contract), List.of(), deadline, 100L);
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0,
                contract.stepId(), RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(),
                deadline, 100L, contract.checkpointCodecId(), contract.codecVersion(),
                contract.canonicalArgs(), List.of());
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, operationId, executionId, completionReceiptId,
                snapshot.semanticPlanHash(), UUID.randomUUID(), UUID.randomUUID(),
                "playerengine:schematic-child", "minecraft:overworld", "test_origin",
                "test_authority");
        return new ChainTicket(identity, new ChainTicket.BudgetGroup(1L, 1L, deadline, 100L),
                new ChainTicket.PlanGroup(snapshot, 1L), new ChainTicket.CheckpointGroup(
                        0, contract.stepId(), null, checkpoint, null, List.of(), List.of(), List.of()),
                new ChainTicket.ClaimGroup(List.of(), List.of(), null, "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.RUNNING, 1L, UUID.randomUUID(),
                        UUID.randomUUID(), deadline, UUID.randomUUID()), ChainTicket.CompletionGroup.empty());
    }

    private static SchematicBuildRecoveryContract.FrozenSpec frozen() {
        return new SchematicBuildRecoveryContract.FrozenSpec(
                "new_build", "catalog_generation_1", HASH, HASH, HASH,
                "waypoint_1", "in_progress_build", "minecraft:overworld",
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                "north", new SchematicBuildRecoveryContract.Dimensions(2, 3, 4),
                false, false, 4, true, HASH);
    }

    private record GrantBinding(
            SchematicBuildKeyedStepExecutor.ServerTemplate template,
            SchematicBuildCheckpointAuthority.CASGrant grant
    ) { }

    private record GrantRequest(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) { }

    private record BoundArtifacts(
            Fixture fixture,
            SchematicBuildKeyedStepExecutor.ServerTemplate template,
            SchematicBuildKeyedStepExecutor executor
    ) {
        SchematicBuildKeyedStepExecutor.Bound bound() {
            GrantBinding issued = issueGrant(fixture);
            SchematicBuildKeyedStepExecutor.ServerBinding binding =
                    SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                            issued.template(), issued.grant());
            return SchematicBuildKeyedStepExecutor.serverOwned(issued.template())
                    .bindServer(binding);
        }
    }

    private static final class Fixture implements
            SchematicBuildKeyedStepExecutor.CheckpointJournal,
            SchematicBuildKeyedStepExecutor.LiveReconciler,
            SchematicBuildKeyedStepExecutor.EffectReceiptProvider {
        private final boolean provideReceipt;
        private SchematicBuildTask foundationRecoveryRoot;
        private final Set<SchematicBuildKeyedStepExecutor.ChildKey> intents = new HashSet<>();
        private final Set<SchematicBuildKeyedStepExecutor.ChildKey> settled = new HashSet<>();
        private boolean failNextSettle;
        private boolean throwNextSettle;
        private boolean duplicateSettleCallbacks;
        private boolean delaySettle;
        private boolean delayBegin;
        private boolean delayReconcile;
        private CompletableFuture<SchematicBuildKeyedStepExecutor.JournalResult> delayedReconcile;
        private SchematicBuildKeyedStepExecutor.ChildIntent delayedReconcileIntent;
        private CompletableFuture<SchematicBuildKeyedStepExecutor.JournalResult> delayedBegin;
        private SchematicBuildKeyedStepExecutor.ChildIntent delayedBeginIntent;
        private boolean throwReceipt;
        private SchematicBuildKeyedStepExecutor.ChildIntent mismatchedIntent;
        private CompletableFuture<SchematicBuildKeyedStepExecutor.JournalResult> delayedSettle;
        private int receiptCalls;
        private int settleCalls;
        private int reconcileCalls;
        private int terminalSettleCalls;
        private boolean reconcileNotApplied;
        private SchematicBuildKeyedStepExecutor.JournalResult overrideBegin;
        private SchematicBuildKeyedStepExecutor.ObservationKind observationKind =
                SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED;

        private Fixture(boolean provideReceipt) {
            this.provideReceipt = provideReceipt;
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> begin(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            if (overrideBegin != null) return CompletableFuture.completedFuture(overrideBegin);
            if (settled.contains(intent.key())) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                intent, SchematicBuildKeyedStepExecutor.Resolution.SETTLED));
            }
            if (!intents.add(intent.key())) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                intent, SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED));
            }
            if (delayBegin) {
                delayedBeginIntent = intent;
                delayedBegin = new CompletableFuture<>();
                return delayedBegin;
            }
            return CompletableFuture.completedFuture(
                    SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            intent, SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED));
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> settle(
                SchematicBuildKeyedStepExecutor.ChildReceipt receipt) {
            settleCalls++;
            if (delaySettle) {
                delayedSettle = new CompletableFuture<>();
                delayedSettleReceiptIntent = receipt.intent();
                return delayedSettle;
            }
            if (throwNextSettle) {
                throwNextSettle = false;
                return failed();
            }
            if (failNextSettle) {
                failNextSettle = false;
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.retry(
                                receipt.intent(),
                                SchematicBuildKeyedStepExecutor.Reason.RECEIPT_PERSIST_FAILED));
            }
            settled.add(receipt.key());
            SchematicBuildKeyedStepExecutor.JournalResult result =
                    SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            receipt.intent(), SchematicBuildKeyedStepExecutor.Resolution.SETTLED);
            if (duplicateSettleCallbacks) return new DoubleCallbackFuture<>(result);
            return CompletableFuture.completedFuture(result);
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> reconcile(
                SchematicBuildKeyedStepExecutor.ChildObservation observation) {
            reconcileCalls++;
            if (!intents.contains(observation.key())) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                                observation.intent(),
                                SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            if (delayReconcile) {
                delayedReconcileIntent = observation.intent();
                delayedReconcile = new CompletableFuture<>();
                return delayedReconcile;
            }
            if (reconcileNotApplied) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                observation.intent(),
                                SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED));
            }
            settled.add(observation.key());
            return CompletableFuture.completedFuture(
                    SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                    observation.intent(), SchematicBuildKeyedStepExecutor.Resolution.SETTLED));
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> settleTerminalUnknown(
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String terminalStatus,
                String terminalReason) {
            terminalSettleCalls++;
            if (!"timeout".equals(terminalStatus)
                    || !"deadline_expired".equals(terminalReason)) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                                intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            if (!intents.contains(intent.key())) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                                intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            settled.add(intent.key());
            return CompletableFuture.completedFuture(
                    SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            intent, SchematicBuildKeyedStepExecutor.Resolution.TERMINAL_UNRESOLVED));
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.ChildObservation> observe(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            return CompletableFuture.completedFuture(
                    SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(intent, observationKind));
        }

        @Override
        public SchematicBuildKeyedStepExecutor.ChildReceipt receiptFor(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            receiptCalls++;
            if (foundationRecoveryRoot != null) {
                return foundationRecoveryRoot.childReceiptEvidence(intent.key()).kind()
                        == SchematicBuildRecoveryTask.ChildEvidence.Kind.NOT_APPLIED
                        ? SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(intent,
                        SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_NOT_APPLIED) : null;
            }
            if (throwReceipt) throw new IllegalStateException("receipt provider outage");
            return provideReceipt
                    ? SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                    mismatchedIntent == null ? intent : mismatchedIntent,
                    SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_APPLIED)
                    : null;
        }

        private void completeDelayedSettle() {
            require(delayedSettle != null, "delayed settle fixture was not entered");
            SchematicBuildKeyedStepExecutor.ChildIntent intent =
                    delayedSettleReceiptIntent;
            // The receipt is retained by the journal callback path through this fixture field;
            // completion is only used after the child has coalesced a second settle call.
            require(intent != null, "delayed settle lost its trusted intent");
            SchematicBuildKeyedStepExecutor.JournalResult result =
                    SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                            intent, SchematicBuildKeyedStepExecutor.Resolution.SETTLED);
            settled.add(intent.key());
            delayedSettle.complete(result);
        }

        private SchematicBuildKeyedStepExecutor.ChildIntent delayedSettleReceiptIntent;

        private static CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> failed() {
            CompletableFuture<SchematicBuildKeyedStepExecutor.JournalResult> failed =
                    new CompletableFuture<>();
            failed.completeExceptionally(new IllegalStateException("fixture outage"));
            return failed;
        }
    }

    /** Invokes a stage callback twice to prove the child fence ignores duplicate callbacks. */
    private static final class DoubleCallbackFuture<T> extends CompletableFuture<T> {
        private final T value;

        private DoubleCallbackFuture(T value) {
            this.value = Objects.requireNonNull(value, "value");
        }

        @Override
        public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            Objects.requireNonNull(action, "action").accept(value, null);
            action.accept(value, null);
            return this;
        }
    }
}
