package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.OperationExecutionRegistry;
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
import com.player2.playerengine.executor.TaskStepExecutorAdapterSelfTest;
import com.player2.playerengine.tasks.base.Task;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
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
        wrongBindingAndLiveEvidenceAreRejected();
        delayedSettleCoalescesAndQuiescenceIsExplicit();
        grantCloseRacesAreFenced();
        duplicateGrantAckIsIdempotentAcrossRestart();
        factoryRegistrationIsServerStartOnly();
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
                return new GrantBinding(template, grant);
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
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID completionReceiptId = UUID.randomUUID();
        SchematicBuildRecoveryContract.FrozenSpec frozen = frozen();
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
        private final Set<SchematicBuildKeyedStepExecutor.ChildKey> intents = new HashSet<>();
        private final Set<SchematicBuildKeyedStepExecutor.ChildKey> settled = new HashSet<>();
        private boolean failNextSettle;
        private boolean throwNextSettle;
        private boolean duplicateSettleCallbacks;
        private boolean delaySettle;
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
