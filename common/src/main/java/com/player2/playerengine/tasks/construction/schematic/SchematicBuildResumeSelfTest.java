package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import java.util.concurrent.atomic.AtomicInteger;
import com.player2.playerengine.agentic.resume.DebitResult;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryAdapter;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutorSelfTest;
import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import com.player2.playerengine.automaton.api.pathing.goals.GoalNear;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.Blocks;

/** Resume/cancellation invariants for the same-root, cumulative-deadline contract. */
public final class SchematicBuildResumeSelfTest {
    private SchematicBuildResumeSelfTest() {}

    public static void runAll() {
        placementObstructionCheckpointKeepsBudget();
        placementObstructionSurvivesGenericRecovery();
        reconstructKeepsRootAndDeadline();
        checkpointRetainsCanonicalWaypointId();
        descriptorOwnedProcessLossStaysOnExactChild();
        prestateRecoveryBindsExactBlockEntityEvidence();
        beforeReceiptPersistRetainsPrestateDigest();
        checkpointDoesNotProbeUnstartedResourceChild();
        childStartupLifecycleAndCancellation();
        SchematicBuildKeyedStepExecutorSelfTest.resourceDispatchWaitsForBegin();
        prestatePhaseSurvivesProcessRecovery();
        preClaimTransientProjectionDoesNotInventMutation();
        preflightFailureProjectionDoesNotInventClaims();
        maximumChildRecoveryProjectionStaysBounded();
        prestateNotAppliedBreakResumesFrozenClear();
        breakMiningLivenessAndTerminalDrain();
        placementReachAndTravelBudget();
        partialMaterialDebitCountsAsSettledChild();
        terminalDrainFreezesOneDecision();
        callbackOwnershipIsExactOnce();
        recoveryProjectionPreservesDurableReceipts();
    }


    private static void checkpointDoesNotProbeUnstartedResourceChild() {
        ResourceTask gather = unstartedResourceChild();
        require(!SchematicBuildTask.hasPendingMutationReceipt(gather)
                        && !SchematicBuildTask.hasPendingMutationReceipt(null),
                "non-interaction children must not be probed for pending mutation receipts");
        var desired = Blocks.BOOKSHELF.defaultBlockState();
        PlaceSchematicUnitTask place = new PlaceSchematicUnitTask(
                BlockPos.ZERO, desired, desired.getBlock().asItem());
        BreakSchematicBlockTask broken = new BreakSchematicBlockTask(BlockPos.ZERO, desired);
        require(SchematicBuildTask.hasPendingMutationReceipt(place)
                        && SchematicBuildTask.hasPendingMutationReceipt(broken),
                "unstarted placement and break children must still journal their pre-interaction receipt");
    }

    private static ResourceTask unstartedResourceChild() {
        return unstartedResourceChild(new AtomicInteger());
    }

    private static ResourceTask unstartedResourceChild(AtomicInteger completionProbes) {
        // Count probes while retaining the real controller-dependent completion implementation.
        return new ResourceTask(Blocks.BOOKSHELF.asItem(), 1) {
            @Override public boolean isFinished() {
                completionProbes.incrementAndGet();
                return super.isFinished();
            }
            @Override protected boolean shouldAvoidPickingUp(PlayerEngineController mod) { return false; }
            @Override protected void onResourceStart(PlayerEngineController mod) { }
            @Override protected Task onResourceTick(PlayerEngineController mod) { return null; }
            @Override protected void onResourceStop(PlayerEngineController mod, Task task) { }
            @Override protected boolean isEqualResource(ResourceTask task) { return task == this; }
            @Override protected String toDebugStringName() { return "unstarted schematic material"; }
        };
    }

    private static void childStartupLifecycleAndCancellation() {
        TaskChain chain = new TaskChain(new TaskRunner(null)) {
            @Override protected void onStop() { }
            @Override public void onInterrupt(TaskChain other) { }
            @Override protected void onTick() { }
            @Override public float getPriority() { return 0; }
            @Override public boolean isActive() { return true; }
            @Override public String getName() { return "schematic child lifecycle fixture"; }
        };
        StartupProbe child = new StartupProbe();
        SchematicBuildTask root = rootWithChild(UUID.randomUUID(), child, new AtomicInteger());
        require(root.placementChildForScheduler() == child && !child.hasStarted() && child.queries == 0,
                "selecting a cold child probed completion or pretended to start it");
        child.reset();
        require(child.isAssigned() && !child.hasStarted(), "assignment counted as startup");
        child.tick(chain);
        require(child.hasStarted() && child.starts == 1
                        && root.placementChildForScheduler() == child,
                "the real first tick did not admit normal unfinished-child dispatch");
        child.interrupt(null);
        require(child.hasStarted() && child.isTransientlySuspended(),
                "a transient checkpoint lost the child's completed-start evidence");
        require(child.detachAfterDurableCheckpoint() && child.hasStarted() && child.stopped()
                        && root.placementChildForScheduler() == null,
                "a durable detach lost initialization evidence or restarted its stopped child");
        child.reset();
        require(!child.hasStarted() && root.placementChildForScheduler() == child,
                "explicit reset retained startup evidence from the previous activation");
        child.tick(chain);
        child.finished = true;
        require(root.placementChildForScheduler() == null,
                "a started completed child was dispatched again");
        child.stop();
        require(child.hasStarted() && child.stopped()
                        && Boolean.TRUE.equals(invoke(root, "childFinished", new Class<?>[]{Task.class}, child)),
                "stopping a started child discarded its ordinary completion result");
        child.reset();
        child.stop();
        require(!child.hasStarted() && child.stopped() && root.placementChildForScheduler() == null,
                "an assigned child cancelled before its first tick was restarted");
        child.reset();
        require(child.discardAssignedBeforeFirstTick() && !child.hasStarted()
                        && root.placementChildForScheduler() == null,
                "callback-free pre-start discard became runnable");

        ResourceTask gather = unstartedResourceChild();
        AtomicInteger callbacks = new AtomicInteger();
        SchematicBuildTask cancelled = rootWithChild(UUID.randomUUID(), gather, callbacks);
        cancelled.reset();
        cancelled.stop();
        cancelled.onTransientResumeAbandoned();
        require(cancelled.isFinished() && cancelled.outcome().orElseThrow().status()
                        == SchematicBuildOutcome.Status.CANCELLED && callbacks.get() == 1
                        && cancelled.placementChildForScheduler() == null && !gather.hasStarted(),
                "cold-resource cancellation crashed, ran later, or delivered its callback twice");
        var legacyPolicy = new SchematicBuildTask.BuildPolicy(false, false, true,
                System.currentTimeMillis() + 60_000L, 1_000L, 1, 1,
                ignored -> false, ignored -> false, SchematicBuildTask.CheckpointStore.NONE,
                SchematicBuildTask.FinalizedProtection.NONE);
        SchematicBuildTask paused = rootWithChild(
                UUID.randomUUID(), unstartedResourceChild(), new AtomicInteger(), legacyPolicy);
        require(paused.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN)
                        && paused.placementChildForScheduler() == null,
                "quiescence probed or retained an unstarted resource child");
    }

    /** Shared with the authenticated journal fixture in SchematicBuildKeyedStepExecutorSelfTest. */
    public static void resourceDispatchWaitsForBegin(
            SchematicBuildKeyedStepExecutor.Bound bound,
            com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority.Bound authority,
            Runnable acknowledgeBegin, Runnable acknowledgeNoEffect, boolean cancelBeforeAck) {
        AtomicInteger completionProbes = new AtomicInteger();
        ResourceTask gather = unstartedResourceChild(completionProbes);
        AtomicInteger callbacks = new AtomicInteger();
        SchematicBuildTask root = rootWithChild(bound.operationId(), gather, callbacks);
        root.bindSchematicCheckpointAuthority(authority);
        root.bindSchematicKeyedStepExecutor(bound);
        for (int attempt = 0; attempt < 4; attempt++) {
            // Scheduler admission and the parent's active-child branch share childNeedsTick.
            require(root.placementChildForScheduler() == null && completionProbes.get() == 0
                            && !gather.hasStarted() && gather.controller == null && callbacks.get() == 0,
                    "pending journal begin probed, dispatched, or completed the cold resource child");
        }
        if (cancelBeforeAck) {
            root.onTransientResumeAbandoned();
            for (int attempt = 0; attempt < 4; attempt++) root.onTick();
            root.acknowledgeDurableTerminalSettlement();
            require(!root.isFinished() && callbacks.get() == 0 && completionProbes.get() == 0,
                    "cancellation bypassed pending begin admission or probed cold completion");
        }
        acknowledgeBegin.run();
        if (cancelBeforeAck) {
            require(root.placementChildForScheduler() == null,
                    "a late begin acknowledgement restarted an operator-cancelled child");
        } else {
            require(root.placementChildForScheduler() == gather && !gather.hasStarted()
                            && completionProbes.get() == 0 && callbacks.get() == 0,
                    "begin acknowledgement did not admit the exact still-unstarted child");
            root.onTransientResumeAbandoned();
        }
        var keyed = (SchematicBuildKeyedStepExecutor.RootOwnedChild) field(root, "keyedActiveChild");
        for (int attempt = 0; attempt < 4; attempt++) root.onTick();
        root.acknowledgeDurableTerminalSettlement();
        root.onTransientResumeAbandoned();
        require(!root.isFinished() && callbacks.get() == 0
                        && keyed.state() == SchematicBuildKeyedStepExecutor.State.RECONCILE_PENDING
                        && root.placementChildForScheduler() == null && completionProbes.get() == 0,
                "cold cancellation bypassed its pending no-effect journal settlement");
        acknowledgeNoEffect.run();
        for (int attempt = 0; attempt < 4 && !root.isFinished(); attempt++) root.onTick();
        require(root.isFinished() && root.outcome().orElseThrow().status()
                        == SchematicBuildOutcome.Status.CANCELLED
                        && keyed.state() == SchematicBuildKeyedStepExecutor.State.SETTLED
                        && Boolean.TRUE.equals(field(root, "terminalSettlementPending"))
                        && callbacks.get() == 0 && completionProbes.get() == 0
                        && !gather.hasStarted() && gather.controller == null,
                "child settlement released the callback before durable terminal acknowledgement");
        root.onTransientResumeAbandoned();
        root.afterChildrenStopped();
        require(callbacks.get() == 0 && root.placementChildForScheduler() == null,
                "duplicate cleanup bypassed the durable terminal acknowledgement fence");
        // The manager owns this acknowledgement; exercise the real root release/callback hook.
        root.acknowledgeDurableTerminalSettlement();
        root.acknowledgeDurableTerminalSettlement();
        root.onTransientResumeAbandoned();
        root.afterChildrenStopped();
        require(callbacks.get() == 1 && !Boolean.TRUE.equals(field(root, "terminalSettlementPending"))
                        && root.placementChildForScheduler() == null && completionProbes.get() == 0
                        && !gather.hasStarted(),
                "durable terminal acknowledgement duplicated the callback or rescheduled the cold child");
    }

    private static SchematicBuildTask rootWithChild(UUID operation, Task child, AtomicInteger callbacks) {
        return rootWithChild(operation, child, callbacks, SchematicBuildTask.BuildPolicy.survival());
    }

    private static SchematicBuildTask rootWithChild(UUID operation, Task child, AtomicInteger callbacks,
                                                   SchematicBuildTask.BuildPolicy policy) {
        SchematicBuildTask root = new SchematicBuildTask(null, SchematicBuildSiteSelectorSelfTest.entry(),
                SchematicBuildTask.OperationMode.NEW_BUILD, BlockPos.ZERO, "NORTH",
                policy, ignored -> callbacks.incrementAndGet(),
                SchematicFaultPoint.Injector.NONE, null, operation, null);
        field(root, "activeChild", child);
        field(root, "activeStepId", "gather-startup-test");
        field(root, "activeAttemptId", UUID.randomUUID());
        return root;
    }

    private static Object field(SchematicBuildTask root, String name, Object... value) {
        try {
            var field = SchematicBuildTask.class.getDeclaredField(name);
            field.setAccessible(true);
            if (value.length != 0) field.set(root, value[0]);
            return field.get(root);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("schematic child fixture field " + name, failure);
        }
    }

    private static Object invoke(SchematicBuildTask root, String name, Class<?>[] signature, Object... args) {
        try {
            var method = SchematicBuildTask.class.getDeclaredMethod(name, signature);
            method.setAccessible(true);
            return method.invoke(root, args);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("schematic child fixture method " + name, failure);
        }
    }

    private static final class StartupProbe extends Task implements TransientlyResumableTask {
        private int starts;
        private int queries;
        private boolean finished;
        @Override protected void onStart() { starts++; finished = false; }
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task other) { }
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "schematic startup probe"; }
        @Override public boolean isFinished() {
            require(hasStarted(), "completion was probed before the real onStart");
            queries++;
            return finished;
        }
        @Override public boolean prepareForTransientResume(TaskSuspensionCause cause) { return true; }
        @Override public void onTransientResumeAbandoned() { }
    }


    private static void recoveryProjectionPreservesDurableReceipts() {
        UUID operation = UUID.randomUUID();
        UUID execution = UUID.randomUUID();
        UUID originalAttempt = UUID.randomUUID();
        UUID currentAttempt = UUID.randomUUID();
        ResourceReceipt original = new ResourceReceipt(UUID.randomUUID(), originalAttempt,
                "schematic", 0L, new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                "0".repeat(64), "1".repeat(64)));
        ResourceReceipt current = new ResourceReceipt(UUID.randomUUID(), currentAttempt,
                "schematic", 1L, new ResourceReceipt.WorldMutation(UUID.randomUUID(),
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 3),
                "0".repeat(64), "2".repeat(64)));
        RecoveryCheckpoint before = new RecoveryCheckpoint(UUID.randomUUID(), 0, "schematic",
                RecoveryCheckpoint.Phase.MUTATING, currentAttempt, 1_900_000_000_000L, 90L,
                SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION, Map.of(), List.of(original, current));
        RecoveryCheckpoint completed = completedRecoveryCheckpoint(operation, execution, before);
        require(completed.phase() == RecoveryCheckpoint.Phase.COMPLETE
                        && completed.settledReceipts().equals(before.settledReceipts())
                        && completed.settledReceipts().get(0).attemptId().equals(originalAttempt)
                        && completed.remainingActiveTickBudget() == before.remainingActiveTickBudget(),
                "terminal projection replaced durable receipt identity, rebound a prior attempt, or renewed budget");
        require(completedRecoveryCheckpoint(operation, execution, completed).settledReceipts()
                        .equals(completed.settledReceipts()),
                "repeated terminal capture duplicated a settled effect");
        try {
            completed.settledReceipts().clear();
            throw new AssertionError("terminal receipt projection exposed a mutable durable ledger");
        } catch (UnsupportedOperationException expected) { }
    }

    /** Composes the production state/phase/receipt projection for the durable coordinator regression. */
    public static RecoveryCheckpoint completedRecoveryCheckpoint(
            UUID operationId, UUID executionId, RecoveryCheckpoint before) {
        Map<String, TypedValue> state = SchematicBuildTask.boundedRecoveryState(
                operationId, executionId, before, "0".repeat(64),
                Map.of("schematic_task_phase", new TypedValue.TokenValue("terminal")), false);
        return new RecoveryCheckpoint(before.checkpointId(), before.cursor(), before.activeStepId(),
                SchematicBuildTask.recoveryProjectionPhase(
                        true, true, SchematicBuildTask.Phase.TERMINAL, true),
                before.attemptId(), before.hardDeadlineEpochMs(), before.remainingActiveTickBudget(),
                before.checkpointCodecId(), before.checkpointCodecVersion(), state,
                SchematicBuildTask.recoveryReceipts(before));
    }

    private static void placementObstructionCheckpointKeepsBudget() {
        SchematicPlacementObstruction state = new SchematicPlacementObstruction();
        state.observe(true, 1_000L);
        require(state.reserveNudge(UUID.randomUUID(), () -> CompletableFuture.completedFuture(true)),
                "fixture reserves the one nudge before effect");
        SchematicBuildCheckpoint saved = checkpointWithWaypoint(
                "minecraft:overworld|24,69,70", List.of("custody:test", state.checkpointToken()));
        SchematicBuildCheckpoint resumed = saved.withPhase(
                SchematicBuildTask.Phase.RECONCILE, 0, 99L, saved.attemptId(), List.of(), null);
        SchematicPlacementObstruction restored = new SchematicPlacementObstruction();
        restored.restore(resumed.custodyState());
        require(saved.sameRoot(resumed) && saved.hardDeadlineEpochMs() == resumed.hardDeadlineEpochMs()
                        && restored.elapsed(7_000L) == 6_000L && restored.nudgeReserved()
                        && !restored.reserveNudge(UUID.randomUUID(),
                        () -> CompletableFuture.completedFuture(true)),
                "a reconstructed checkpoint retains the deadline, elapsed obstruction and one-shot cap");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70",
                        List.of("placement_obstruction:60001:-1:false")),
                "oversized obstruction budget accepted by the root checkpoint");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70",
                        List.of("placement_obstruction:0:-2:false")),
                "invalid obstruction clock accepted by the root checkpoint");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70",
                        List.of("placement_obstruction:0:-1:maybe")),
                "ambiguous nudge reservation accepted by the root checkpoint");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70",
                        List.of("placement_obstruction:0:-1:true", "placement_obstruction:0:-1:false")),
                "conflicting nudge reservations accepted by the root checkpoint");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70",
                        List.of("placement_obstruction:0:1900000000001:false")),
                "obstruction clock extended beyond the original deadline");
    }

    private static void placementObstructionSurvivesGenericRecovery() {
        UUID operation = UUID.randomUUID();
        String digest = "a".repeat(64);
        SchematicPlacementObstruction original = new SchematicPlacementObstruction();
        original.observe(true, 1_000L);
        original.reserveNudge(UUID.randomUUID(), () -> CompletableFuture.completedFuture(true));
        RecoveryCheckpoint previous = recoveryCheckpoint(UUID.randomUUID(), Map.of());
        Map<String, TypedValue> encoded = SchematicBuildTask.boundedRecoveryState(
                operation, UUID.randomUUID(), previous, digest, Map.of(
                        "schematic_task_phase", new TypedValue.TokenValue("build_layer"),
                        SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY,
                        new SchematicBuildRecoveryTask.PlacementRuntimeState(
                                digest, original.checkpointToken()).encoded()), false);
        RecoveryCheckpoint persisted = recoveryCheckpoint(previous.checkpointId(), encoded);
        SchematicBuildRecoveryContract.FrozenSpec frozen = new SchematicBuildRecoveryContract.FrozenSpec(
                "new_build", "catalog_generation_1", digest, digest, digest,
                "waypoint_1", "in_progress_build", "minecraft:overworld",
                new TypedValue.CoordinateValue("minecraft:overworld", 24, 69, 70),
                "north", new SchematicBuildRecoveryContract.Dimensions(1, 1, 1),
                false, false, 4, true, digest);
        SchematicBuildSiteAuthorityStore.Reference reference = new SchematicBuildSiteAuthorityStore.Reference(
                new SchematicBuildSiteAuthorityStore.Key(operation, frozen.catalogGeneration(),
                        digest, digest, digest), digest, 0);
        SchematicBuildCheckpoint recovered = SchematicBuildTask.checkpointFromRecovery(
                operation, frozen, persisted, "catalog:revision", "minecraft:overworld|24,69,70",
                frozen.waypointType(), "in_progress", "b".repeat(64), reference, digest);
        require(recovered != null && recovered.operationId().equals(operation)
                        && recovered.hardDeadlineEpochMs() == previous.hardDeadlineEpochMs()
                        && recovered.finalObservedFingerprint().equals(digest),
                "generic reconstruction lost root, original deadline, or exact observed digest");
        SchematicPlacementObstruction restored = new SchematicPlacementObstruction();
        restored.restore(recovered.custodyState());
        require(restored.elapsed(7_000L) == 6_000L && restored.nudgeReserved()
                        && !restored.reserveNudge(UUID.randomUUID(),
                        () -> CompletableFuture.completedFuture(true)),
                "generic recovery reset the obstruction budget or one-nudge cap");
        require(!restored.consumeNudge(7_000L, true, candidate -> true, candidate -> {
            throw new AssertionError("reconstruction replayed an uncertain nudge reservation");
        }), "reconstructed state retained a live nudge continuation");
        require(SchematicBuildRecoveryTask.finalObservedDigest(
                        recoveryCheckpoint(UUID.randomUUID(), Map.of("final_observed",
                                new TypedValue.DigestValue("sha256", digest))), "b".repeat(64)).equals(digest),
                "legacy checkpoint digest reader regressed");
    }

    private static void reconstructKeepsRootAndDeadline() {
        UUID operation = UUID.nameUUIDFromBytes("schematic-resume".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID attempt = UUID.nameUUIDFromBytes("schematic-attempt".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long deadline = 1_900_000_000_000L;
        SchematicBuildRecoveryAdapter.Checkpoint checkpoint = new SchematicBuildRecoveryAdapter.Checkpoint(
                1, operation, "build_layer", 1, deadline, 900L,
                List.of(new SchematicBuildRecoveryAdapter.MutationReceipt(0, attempt, "done",
                        new BlockPos(0, 0, 0), "before", "after", 1, true, true)), null);
        SchematicBuildRecoveryAdapter.Restart restart = SchematicBuildRecoveryAdapter.reconstruct(
                checkpoint, List.of("done", "next"));
        require(restart.remainingUnitIds().equals(List.of("next")), "resume replayed a settled unit");
        require(restart.deadlineEpochMs() == deadline, "resume extended the frozen deadline");
        require(restart.checkpoint().operationId().equals(operation), "resume changed root identity");
    }

    private static void maximumChildRecoveryProjectionStaysBounded() {
        String digest = "a".repeat(64);
        UUID operationId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        UUID checkpointId = UUID.randomUUID();
        UUID childAttemptId = UUID.randomUUID();
        String stepId = "place_1";
        String stepKind = "place";
        long checkpointRevision = 1L;
        UUID intentId = RecoveryIds.semanticId("playerengine:schematic-child-intent",
                operationId.toString(), executionId.toString(), stepId,
                childAttemptId.toString(), stepKind, checkpointId.toString(),
                Long.toString(checkpointRevision));
        Map<String, TypedValue> child = new LinkedHashMap<>();
        child.put("schematic_child_intent_id", new TypedValue.TokenValue(intentId.toString()));
        child.put("schematic_child_checkpoint_id", new TypedValue.TokenValue(checkpointId.toString()));
        child.put("schematic_child_checkpoint_revision", new TypedValue.CountValue(checkpointRevision));
        child.put("schematic_child_step_id", new TypedValue.TokenValue(stepId));
        child.put("schematic_child_attempt_id", new TypedValue.TokenValue(childAttemptId.toString()));
        child.put("schematic_child_step_kind", new TypedValue.TokenValue(stepKind));
        child.put("schematic_child_status", new TypedValue.TokenValue("intent"));
        child.put("schematic_child_effect_kind", new TypedValue.TokenValue("world_mutation"));
        child.put("schematic_child_effect_target",
                new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2));
        child.put("schematic_child_effect_before", new TypedValue.DigestValue("sha256", digest));
        child.put("schematic_child_effect_after", new TypedValue.DigestValue("sha256", digest));
        child.put("schematic_child_effect_payload", new TypedValue.DigestValue("sha256", digest));
        child.put("schematic_child_effect_resource", new TypedValue.ResourceValue(
                ResourceKey.simple("minecraft:item", "minecraft:stone")));
        child.put("schematic_child_effect_units", new TypedValue.CountValue(1L));
        RecoveryCheckpoint unresolved = recoveryCheckpoint(checkpointId, child);
        Map<String, TypedValue> overlay = Map.of(
                "schematic_task_phase", new TypedValue.TokenValue("build_layer"),
                "schematic_storage_snapshot", new TypedValue.TokenValue("storage_snapshot_1"));
        Map<String, TypedValue> bounded = SchematicBuildTask.boundedRecoveryState(
                operationId, executionId, unresolved, digest, overlay, true);
        require(bounded.size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                        && !bounded.containsKey("schematic_task_phase")
                        && bounded.containsKey("schematic_storage_snapshot")
                        && bounded.containsKey("final_observed")
                        && child.entrySet().stream().allMatch(entry ->
                        entry.getValue().equals(bounded.get(entry.getKey()))),
                "maximum child recovery projection lost evidence or exceeded its schema bound");
        Map<String, TypedValue> runtimeOverlay = new LinkedHashMap<>(overlay);
        SchematicBuildRecoveryTask.PlacementRuntimeState runtime =
                new SchematicBuildRecoveryTask.PlacementRuntimeState(
                        digest, "placement_obstruction:60000:1900000000000:true");
        runtimeOverlay.put(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY, runtime.encoded());
        Map<String, TypedValue> withRuntime = SchematicBuildTask.boundedRecoveryState(
                operationId, executionId, unresolved, digest, runtimeOverlay, true);
        require(withRuntime.size() == RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                        && !withRuntime.containsKey("final_observed")
                        && !withRuntime.containsKey("schematic_task_phase")
                        && withRuntime.containsKey("schematic_storage_snapshot")
                        && runtime.equals(SchematicBuildRecoveryTask.PlacementRuntimeState.read(withRuntime)
                        .orElseThrow())
                        && child.entrySet().stream().allMatch(entry ->
                        entry.getValue().equals(withRuntime.get(entry.getKey()))),
                "full child plus runtime and storage projection lost evidence or exceeded its field bound");
        try {
            SchematicBuildTask.boundedRecoveryState(
                    operationId, executionId, unresolved, digest, overlay, false);
            throw new AssertionError("unresolved child without a live owner was captured");
        } catch (IllegalStateException expected) {
            // Fail closed: only a settled authenticated marker may lose its descriptor.
        }

        Map<String, TypedValue> settledState = new LinkedHashMap<>(child);
        settledState.put("schematic_child_status", new TypedValue.TokenValue("applied"));
        Map<String, TypedValue> settled = SchematicBuildTask.boundedRecoveryState(
                operationId, executionId, recoveryCheckpoint(checkpointId, settledState),
                digest, overlay, false);
        require(settled.size() < RecoverySchema.MAX_TYPED_ARGS_PER_STEP
                        && settled.keySet().stream()
                        .noneMatch(key -> key.startsWith("schematic_child_effect_"))
                        && settled.containsKey("schematic_child_intent_id")
                        && settled.containsKey("schematic_task_phase")
                        && settled.containsKey("schematic_storage_snapshot"),
                "settled child capture retained an obsolete descriptor or lost root state");

        RecoveryCheckpoint rootOnly = recoveryCheckpoint(UUID.randomUUID(), Map.of());
        require(SchematicBuildTask.boundedRecoveryState(
                        operationId, executionId, rootOnly, digest,
                        Map.of("schematic_task_phase",
                                new TypedValue.TokenValue("prestate_clear")), false)
                        .containsKey("schematic_task_phase"),
                "root-only recovery unnecessarily discarded its exact task phase");
    }

    private static RecoveryCheckpoint recoveryCheckpoint(
            UUID checkpointId,
            Map<String, TypedValue> state) {
        return new RecoveryCheckpoint(checkpointId, 0, "schematic",
                RecoveryCheckpoint.Phase.MUTATING, UUID.randomUUID(),
                1_900_000_000_000L, 100L,
                SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION, state, List.of());
    }

    private static void checkpointRetainsCanonicalWaypointId() {
        String waypointId = "minecraft:overworld|24,69,70";
        String negativeWaypointId = "minecraft:overworld|-24,69,-70";
        SchematicBuildCheckpoint checkpoint = checkpointWithWaypoint(waypointId);
        require(checkpoint.waypointId().equals(waypointId),
                "checkpoint changed the canonical EllieGPS waypoint id");
        require(checkpoint.waypointIdentity().equals(waypointId),
                "checkpoint changed the durable waypoint identity");
        require(checkpointWithWaypoint(negativeWaypointId).waypointId().equals(negativeWaypointId),
                "checkpoint rejected negative canonical coordinates");
        require(checkpoint.sameRoot(checkpoint.withPhase(
                        SchematicBuildTask.Phase.RECONCILE, 0, 99L,
                        checkpoint.attemptId(), List.of(), null)),
                "checkpoint resume lost the canonical waypoint root");
        requireRejected(() -> checkpointWithWaypoint(""),
                "blank waypoint id was accepted");
        requireRejected(() -> checkpointWithWaypoint("a".repeat(161)),
                "oversized waypoint id was accepted");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70 "),
                "whitespace in waypoint id was accepted");
        requireRejected(() -> checkpointWithWaypoint("minecraft:overworld|24,69,70;"),
                "unsafe waypoint id was accepted");
    }

    private static SchematicBuildCheckpoint checkpointWithWaypoint(String waypointId) {
        return checkpointWithWaypoint(waypointId, List.of("custody:test"));
    }

    private static SchematicBuildCheckpoint checkpointWithWaypoint(String waypointId, List<String> custody) {
        UUID operationId = UUID.nameUUIDFromBytes(
                "schematic-waypoint-checkpoint".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new SchematicBuildCheckpoint(
                SchematicBuildCheckpoint.CURRENT_VERSION,
                operationId,
                SchematicBuildTask.OperationMode.NEW_BUILD,
                SchematicBuildTask.Phase.FREEZE,
                "minecraft:overworld",
                new BlockPos(24, 69, 70),
                "NORTH",
                "1x1x1",
                "catalog:revision",
                "catalog:generation",
                "0".repeat(64),
                "1".repeat(64),
                "2".repeat(64),
                "3".repeat(64),
                waypointId,
                "in_progress_build",
                waypointId,
                "active",
                "settings:test",
                "policy:test",
                List.of("shopping:test"),
                List.of("claim:test"),
                custody,
                List.of("storage_stage:ready"),
                "callback:test",
                "terminal:durable",
                List.of("action:test"),
                List.of(),
                false,
                false,
                "clear:test",
                "root",
                UUID.nameUUIDFromBytes(
                        "schematic-waypoint-attempt".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                0,
                0,
                0,
                1_900_000_000_000L,
                100L,
                List.of(),
                null,
                List.of(),
                List.of(),
                false);
    }

    private static void requireRejected(Runnable operation, String message) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void callbackOwnershipIsExactOnce() {
        require(SchematicBuildRecoveryAdapter.callbackMaySettle(false, false), "fresh callback was denied");
        require(!SchematicBuildRecoveryAdapter.callbackMaySettle(true, false), "settled callback could fire twice");
        require(!SchematicBuildRecoveryAdapter.callbackMaySettle(false, true), "fired callback could fire twice");
    }

    private static void descriptorOwnedProcessLossStaysOnExactChild() {
        BlockPos earlierMissing = new BlockPos(0, 0, 0);
        BlockPos descriptorTarget = new BlockPos(8, 0, 0);
        require(SchematicBuildTask.descriptorTargetIsAuthoritative(
                        List.of(earlierMissing, descriptorTarget), descriptorTarget),
                "recovery lost the descriptor target when an earlier unit was missing");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "before")
                        == SchematicBuildTask.RecoveredWorldDisposition.BEFORE,
                "exact-before recovery did not choose NOT_APPLIED");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "after")
                        == SchematicBuildTask.RecoveredWorldDisposition.APPLIED,
                "exact-after recovery did not choose APPLIED");
        require(SchematicBuildTask.recoveredWorldDisposition("before", "after", "foreign")
                        == SchematicBuildTask.RecoveredWorldDisposition.FOREIGN,
                "foreign recovery was inferred as an earlier-unit result");
        require(SchematicBuildTask.freezeTerminalDecision(
                                null, SchematicBuildOutcome.Status.FOREIGN_CONFLICT)
                        == SchematicBuildOutcome.Status.FOREIGN_CONFLICT,
                "foreign descriptor did not freeze a typed terminal decision");
    }

    private static void prestatePhaseSurvivesProcessRecovery() {
        require(SchematicBuildTask.recoverableTaskPhase(
                        RecoveryCheckpoint.Phase.MUTATING,
                        Map.of("schematic_task_phase", new TypedValue.TokenValue("prestate_clear")))
                        == SchematicBuildTask.Phase.PRESTATE_CLEAR,
                "process recovery skipped the frozen prestate-clear phase");
        require(SchematicBuildTask.recoverableTaskPhase(
                        RecoveryCheckpoint.Phase.MUTATING, Map.of())
                        == SchematicBuildTask.Phase.RECONCILE,
                "legacy recovery did not retain its conservative reconcile fallback");
        require(SchematicBuildTask.recoverableTaskPhase(
                        RecoveryCheckpoint.Phase.MUTATING,
                        Map.of("schematic_task_phase", new TypedValue.TokenValue("terminal"))) == null,
                "a mutating checkpoint accepted a forged terminal task phase");
    }

    private static void preClaimTransientProjectionDoesNotInventMutation() {
        boolean pausedAuthorizedChild = SchematicBuildTask.liveKeyedChildHasPostClaimOrEffectEvidence(
                true, SchematicBuildKeyedStepExecutor.State.AUTHORIZED, true);
        require(!pausedAuthorizedChild,
                "an explicitly pre-effect paused keyed child became mutation evidence");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.RECONCILE, pausedAuthorizedChild)
                        == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                "a paused authorized keyed child projected mutation during reconcile");

        boolean authorizedChildWithoutFence = SchematicBuildTask.liveKeyedChildHasPostClaimOrEffectEvidence(
                true, SchematicBuildKeyedStepExecutor.State.AUTHORIZED, false);
        require(authorizedChildWithoutFence,
                "an authorized keyed child without the pre-effect fence lost mutation evidence");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.RECONCILE, authorizedChildWithoutFence)
                        == RecoveryCheckpoint.Phase.MUTATING,
                "an authorized keyed child without the pre-effect fence projected before effects");
        require(SchematicBuildTask.liveKeyedChildHasPostClaimOrEffectEvidence(
                        false, SchematicBuildKeyedStepExecutor.State.IN_FLIGHT, true),
                "an in-flight keyed child lost mutation evidence");
        require(SchematicBuildTask.liveKeyedChildHasPostClaimOrEffectEvidence(
                        false, SchematicBuildKeyedStepExecutor.State.SETTLED, true),
                "a settled keyed child lost mutation evidence");
        require(SchematicBuildTask.liveKeyedChildHasPostClaimOrEffectEvidence(
                        true, null, true),
                "an unkeyed live child lost mutation evidence");

        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.RECONCILE, false)
                        == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                "a pre-claim reconcile checkpoint invented post-claim mutation authority");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.CLAIM, false)
                        == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                "a pending material claim became a mutating recovery checkpoint");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.RECONCILE, true)
                        == RecoveryCheckpoint.Phase.MUTATING,
                "a reconcile checkpoint with effect evidence lost its mutating fence");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        false, false, SchematicBuildTask.Phase.VERIFY, false)
                        == RecoveryCheckpoint.Phase.VERIFYING,
                "verification recovery lost its verification fence");
    }

    private static void preflightFailureProjectionDoesNotInventClaims() {
        RecoveryCheckpoint before = new RecoveryCheckpoint(UUID.randomUUID(), 0, "schematic",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(),
                1_900_000_000_000L, 100L, SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                SchematicBuildRecoveryContract.CODEC_VERSION, Map.of(), List.of());
        RecoveryCheckpoint failed = preflightFailureCheckpoint(
                UUID.randomUUID(), UUID.randomUUID(), before);
        SchematicMaterialAuthorityView beforeClaims = SchematicMaterialAuthorityView.beforeClaims(
                UUID.randomUUID(), List.of(), 0L);
        require(failed.phase() == RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                        && SchematicMaterialAuthorityView.permitsPostClaimEffect(
                        failed, List.of(), beforeClaims),
                "preflight failure required material custody merely to complete");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        true, true, SchematicBuildTask.Phase.TERMINAL, false)
                        == RecoveryCheckpoint.Phase.COMPLETE,
                "successful terminal capture lost complete verification");
        require(SchematicBuildTask.recoveryProjectionPhase(
                        true, false, SchematicBuildTask.Phase.TERMINAL, true)
                        == RecoveryCheckpoint.Phase.COMPLETE,
                "post-effect failure lost material authority verification");
        RecoveryCheckpoint complete = new RecoveryCheckpoint(before.checkpointId(), before.cursor(),
                before.activeStepId(), RecoveryCheckpoint.Phase.COMPLETE, before.attemptId(),
                before.hardDeadlineEpochMs(), before.remainingActiveTickBudget(),
                before.checkpointCodecId(), before.checkpointCodecVersion(), Map.of(), List.of());
        require(!SchematicMaterialAuthorityView.permitsPostClaimEffect(
                        complete, List.of(), beforeClaims),
                "complete capture accepted an unobserved material authority");
    }

    /** Shared production phase/state fixture for the runtime's terminal journal regression. */
    public static RecoveryCheckpoint preflightFailureCheckpoint(
            UUID operationId, UUID executionId, RecoveryCheckpoint before) {
        Map<String, TypedValue> state = SchematicBuildTask.boundedRecoveryState(
                operationId, executionId, before, "0".repeat(64),
                Map.of("schematic_task_phase", new TypedValue.TokenValue("terminal")), false);
        return new RecoveryCheckpoint(before.checkpointId(), before.cursor(), before.activeStepId(),
                SchematicBuildTask.recoveryProjectionPhase(
                        true, false, SchematicBuildTask.Phase.TERMINAL, false),
                before.attemptId(), before.hardDeadlineEpochMs(), before.remainingActiveTickBudget(),
                before.checkpointCodecId(), before.checkpointCodecVersion(), state, List.of());
    }

    private static void prestateRecoveryBindsExactBlockEntityEvidence() {
        String beforeWithFrozenBlockEntity = "a".repeat(64);
        String afterAirWithoutBlockEntity = "b".repeat(64);
        String changedBlockEntity = "c".repeat(64);
        String unexpectedBlockEntityOnAir = "d".repeat(64);
        require(SchematicBuildTask.recoveredWorldDisposition(
                        beforeWithFrozenBlockEntity, afterAirWithoutBlockEntity,
                        changedBlockEntity)
                        == SchematicBuildTask.RecoveredWorldDisposition.FOREIGN,
                "changed frozen block-entity content must be FOREIGN");
        require(SchematicBuildTask.recoveredWorldDisposition(
                        beforeWithFrozenBlockEntity, afterAirWithoutBlockEntity,
                        unexpectedBlockEntityOnAir)
                        == SchematicBuildTask.RecoveredWorldDisposition.FOREIGN,
                "unexpected block-entity presence on AIR must be FOREIGN");
        require(SchematicBuildTask.recoveredWorldDisposition(
                        beforeWithFrozenBlockEntity, afterAirWithoutBlockEntity,
                        beforeWithFrozenBlockEntity)
                        == SchematicBuildTask.RecoveredWorldDisposition.BEFORE,
                "exact frozen prestate must remain BEFORE after restart");
        require(SchematicBuildTask.recoveredWorldDisposition(
                        beforeWithFrozenBlockEntity, afterAirWithoutBlockEntity,
                        afterAirWithoutBlockEntity)
                        == SchematicBuildTask.RecoveredWorldDisposition.APPLIED,
                "exact AIR without a block entity must remain APPLIED after restart");
    }

    private static void beforeReceiptPersistRetainsPrestateDigest() {
        UUID attempt = UUID.nameUUIDFromBytes(
                "prestate-before-receipt".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final boolean[] injected = {false};
        SchematicFaultPoint.Injector injector = (point, id) -> {
            if (point == SchematicFaultPoint.BEFORE_RECEIPT_PERSIST) {
                injected[0] = true;
                throw new SchematicFaultPoint.InjectedFault(point, id);
            }
        };
        try {
            injector.at(SchematicFaultPoint.BEFORE_RECEIPT_PERSIST, attempt);
        } catch (SchematicFaultPoint.InjectedFault expected) {
            require(expected.point() == SchematicFaultPoint.BEFORE_RECEIPT_PERSIST,
                    "fault-window injection changed identity");
        }
        require(injected[0], "BEFORE_RECEIPT_PERSIST fault window was not exercised");

        String fullAfterDigest = "e".repeat(64);
        String stateOnlyAirFingerprint = "f".repeat(64);
        BlockPos target = new BlockPos(3, 4, 5);
        var expected = Blocks.STONE.defaultBlockState();
        BreakSchematicBlockTask prestateChild = new BreakSchematicBlockTask(
                target, expected, net.minecraft.core.Direction.UP, attempt,
                state -> true, PlaceSchematicUnitTask.InteractionPolicy.survival(),
                SchematicFaultPoint.Injector.NONE, attempt,
                FarmBreakToolRequirement.none(expected), () -> true, "foreign_target",
                "a".repeat(64), fullAfterDigest);
        require(prestateChild.checkpointPending(0, "prestate_clear_3_4_5").isEmpty(),
                "pre-interaction prestate child acquired a pending receipt");
        SchematicBuildCheckpoint.PendingReceipt prestateFallback =
                SchematicBuildTask.checkpointReceiptForBreak(
                        prestateChild, 0, "prestate_clear_3_4_5");
        String airFingerprint = SchematicBuildTask.stateFingerprint(Blocks.AIR.defaultBlockState());
        require(prestateFallback.expectedAfterFingerprint().equals(fullAfterDigest)
                        && !prestateFallback.expectedAfterFingerprint().equals(airFingerprint),
                "root synthetic fallback authority downgraded the frozen prestate digest");
        BreakSchematicBlockTask ordinaryBreak = new BreakSchematicBlockTask(target, expected);
        SchematicBuildCheckpoint.PendingReceipt ordinaryFallback =
                SchematicBuildTask.checkpointReceiptForBreak(ordinaryBreak, 0, "break_owned");
        require(ordinaryFallback.expectedAfterFingerprint().equals(airFingerprint),
                "legacy ordinary break changed its AIR checkpoint fallback");
        String pendingDigest = BreakSchematicBlockTask.receiptAfterFingerprint(
                fullAfterDigest, stateOnlyAirFingerprint);
        require(pendingDigest.equals(fullAfterDigest),
                "pre-receipt checkpoint downgraded full prestate evidence to BlockState-only evidence");

        SchematicBuildRecoveryAdapter.PendingMutation pending =
                new SchematicBuildRecoveryAdapter.PendingMutation(
                        0, attempt, "prestate_clear_3_4_5", new BlockPos(3, 4, 5),
                        pendingDigest, 0, 0, true, false);
        require(SchematicBuildRecoveryAdapter.reconcile(
                        pending, new SchematicBuildRecoveryAdapter.LiveObservation(
                                true, true, fullAfterDigest, 0, false)).state()
                        == SchematicBuildRecoveryAdapter.ReceiptState.SETTLED,
                "full BE-aware after digest did not settle the pre-receipt crash window");
        require(SchematicBuildRecoveryAdapter.reconcile(
                        pending, new SchematicBuildRecoveryAdapter.LiveObservation(
                                true, true, stateOnlyAirFingerprint, 0, false)).state()
                        == SchematicBuildRecoveryAdapter.ReceiptState.PENDING,
                "state-only AIR evidence incorrectly settled a BE-aware pending receipt");
    }

    private static void prestateNotAppliedBreakResumesFrozenClear() {
        BlockPos target = new BlockPos(3, 4, 5);
        var expected = Blocks.STONE.defaultBlockState();
        SchematicPrestateClearPlan.Entry entry = new SchematicPrestateClearPlan.Entry(
                target, expected, "", FarmBreakToolRequirement.none(expected),
                SchematicPrestateClearPlan.Reason.REQUIRED_AIR);
        SchematicPrestateClearPlan frozenPlan = new SchematicPrestateClearPlan(List.of(entry));
        require(frozenPlan.contains(target),
                "recovered prestate break lost its frozen clear target");
        String beforeDigest = "a".repeat(64);
        require(SchematicBuildTask.exactPrestateNotAppliedEvidence(
                        SchematicBuildRecoveryTask.ChildEvidence.notApplied(),
                        beforeDigest, beforeDigest),
                "exact pre-effect NOT_APPLIED evidence remained blocked behind the AIR after-state");
        require(!SchematicBuildTask.exactPrestateNotAppliedEvidence(
                        SchematicBuildRecoveryTask.ChildEvidence.notApplied(),
                        beforeDigest, "b".repeat(64)),
                "foreign live prestate was accepted as a retryable untouched block");
        require(!SchematicBuildTask.exactPrestateNotAppliedEvidence(
                        SchematicBuildRecoveryTask.ChildEvidence.unknown(),
                        beforeDigest, beforeDigest),
                "UNKNOWN child evidence acquired NOT_APPLIED authority");
        require(SchematicBuildTask.phaseAfterNotAppliedChild("break_prestate")
                        == SchematicBuildTask.Phase.PRESTATE_CLEAR,
                "NOT_APPLIED BREAK_PRESTATE resumed through ordinary reconcile");
        require(SchematicBuildTask.phaseAfterNotAppliedChild("break_owned")
                        == SchematicBuildTask.Phase.RECONCILE,
                "ordinary BREAK_OWNED recovery phase changed");
    }

    private static void breakMiningLivenessAndTerminalDrain() {
        BreakSchematicBlockTask.MiningProgressWatchdog watchdog =
                new BreakSchematicBlockTask.MiningProgressWatchdog();
        int[] progressTrace = {0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5,
                6, 6, 7, 7, 8, 8, 9, 9, 10};
        int observedProgress = -1;
        for (int progress : progressTrace) {
            watchdog.observe(progress);
            observedProgress = progress;
            require(!watchdog.exceeded(1, true),
                    "progressive mining expired after the old eight-tick attempt cap");
        }
        require(observedProgress >= 10,
                "progress trace never reached the native STOP threshold");
        require(!watchdog.exceeded(BreakSchematicBlockTask.MAX_ATTEMPTS, true),
                "active native mining was still bounded by restart attempts");
        require(watchdog.exceeded(BreakSchematicBlockTask.MAX_ATTEMPTS, false),
                "restart attempts lost their finite cap");

        watchdog.clear();
        watchdog.observe(0);
        for (int tick = 0; tick < BreakSchematicBlockTask.MAX_NO_PROGRESS_TICKS; tick++) {
            watchdog.observe(0);
            if (tick + 1 < BreakSchematicBlockTask.MAX_NO_PROGRESS_TICKS) {
                require(!watchdog.exceeded(1, true),
                        "no-progress watchdog expired before its bounded limit");
            }
        }
        require(watchdog.exceeded(1, true)
                        && watchdog.noProgressTicks() == BreakSchematicBlockTask.MAX_NO_PROGRESS_TICKS,
                "unchanged native mining never reached its terminal timeout");
        require(SchematicBuildTask.terminalFailedBreakNeedsDrain(true, false, true),
                "unresolved terminal break did not enter keyed terminal routing");
        require(!SchematicBuildTask.terminalFailedBreakNeedsDrain(true, false, false)
                        && !SchematicBuildTask.terminalFailedBreakNeedsDrain(true, true, true),
                "settled or exact no-effect break was incorrectly routed as unresolved");
        require(!SchematicBuildTask.keyedTerminalDrainMayFinish(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false)
                        && SchematicBuildTask.keyedTerminalSettlementRequired(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false),
                "uncertain terminal break bypassed the keyed unresolved drain");
    }

    private static void placementReachAndTravelBudget() {
        double reach = PlaceSchematicUnitTask.DEFAULT_REACH;
        BlockPos target = new BlockPos(-1347, 80, 605);
        BlockPos oldFeet = new BlockPos(-1347, 80, 600);
        Vec3 oldEye = new Vec3(-1346.5D, 81.62D, 600.5D);
        var survival = PlaceSchematicUnitTask.InteractionPolicy.survival();
        require(new GoalNear(target.north(), 4).isInGoal(oldFeet)
                        && PlaceSchematicUnitTask.needsApproach(survival, oldEye, target),
                "concrete support-near but target-unreachable geometry was not reproduced");
        var approach = new PlaceSchematicUnitTask.PlacementApproachTask(target, reach, 1.62D);
        var goal = approach.newGoal(null);
        require(approach.isNonDestructive() && !goal.isInGoal(oldFeet),
                "production placement approach still accepts the old unreachable feet cell");
        require(approach.getFenceUnstuckTask() == null,
                "placement approach can still schedule the attack-bearing manual unstuck fallback");
        require(goal.isInGoal(-1347, 80, 602), "reachable nearby stance was excluded");
        for (double dx : new double[]{0.0D, 0.999D}) {
            for (double dy : new double[]{0.0D, 0.999D}) {
                for (double dz : new double[]{0.0D, 0.999D}) {
                    require(PlaceSchematicUnitTask.withinReach(
                                    new Vec3(-1347 + dx, 81.62D + dy, 602 + dz), target, reach),
                            "accepted feet cell contains an unreachable fractional eye position");
                }
            }
        }
        var originGoal = new PlaceSchematicUnitTask.PlacementReachGoal(BlockPos.ZERO, reach, 1.62D);
        require(PlaceSchematicUnitTask.withinReach(new Vec3(4.5D, 1.62D, 3.5D), BlockPos.ZERO, reach)
                        && !PlaceSchematicUnitTask.withinReach(
                                new Vec3(4.99D, 1.62D, 3.99D), BlockPos.ZERO, reach)
                        && !originGoal.isInGoal(4, 0, 3),
                "horizontal feet rounding still admits a target-unreachable stance");
        require(PlaceSchematicUnitTask.withinReach(new Vec3(0.5D, 4.62D, 0.5D), BlockPos.ZERO, reach)
                        && !PlaceSchematicUnitTask.withinReach(
                                new Vec3(0.5D, 5.61D, 0.5D), BlockPos.ZERO, reach)
                        && !originGoal.isInGoal(0, 3, 0) && originGoal.isInGoal(0, -6, 0),
                "vertical eye height or fractional feet offsets diverged from placement reach");
        require(!PlaceSchematicUnitTask.needsApproach(survival,
                        new Vec3(-1346.5D, 81.62D, 602.5D), target),
                "an in-range placement unnecessarily requires movement");
        var bypass = new PlaceSchematicUnitTask.InteractionPolicy(
                true, false, reach, ignored -> false, ignored -> false);
        require(!PlaceSchematicUnitTask.needsApproach(bypass, oldEye, target)
                        && PlaceSchematicUnitTask.needsApproach(
                                PlaceSchematicUnitTask.InteractionPolicy.freeBuildingPolicy(), oldEye, target),
                "reach bypass or free-building reach behavior changed");

        var watchdog = new PlaceSchematicUnitTask.PlacementProgressWatchdog();
        for (int tick = 0; tick < 200; tick++) {
            watchdog.observe(true, new Vec3(tick / 32.0D, 0.0D, 0.0D));
            require(!watchdog.exceeded(true, false) && !watchdog.exceeded(false, false),
                    "healthy slow travel longer than 80 ticks spent the interaction budget");
        }
        watchdog.reset();
        for (int tick = 0; tick <= PlaceSchematicUnitTask.MAX_NO_PROGRESS_TICKS; tick++) {
            watchdog.observe(true, Vec3.ZERO);
            require(!watchdog.exceeded(true, false), "stalled approach expired before its limit");
        }
        watchdog.observe(true, Vec3.ZERO);
        require(watchdog.exceeded(true, false), "motionless approach never reached its finite timeout");
        watchdog.reset();
        require(watchdog.exceeded(true, true), "failed non-destructive route was retried forever");
        for (int tick = 1; tick <= PlaceSchematicUnitTask.MAX_APPROACH_TICKS; tick++) {
            watchdog.observe(true, new Vec3((tick % 2) * 0.5D, 0.0D, 0.0D));
            require(watchdog.exceeded(true, false) == (tick == PlaceSchematicUnitTask.MAX_APPROACH_TICKS),
                    "moving but unreachable approach lost its total active-travel bound");
        }
        watchdog.reset();
        for (int tick = 0; tick <= PlaceSchematicUnitTask.MAX_NO_PROGRESS_TICKS; tick++) {
            watchdog.observe(false, Vec3.ZERO);
        }
        require(watchdog.exceeded(false, false), "in-range interaction timeout was removed");
        watchdog.interactionAttempted();
        require(!watchdog.exceeded(false, false), "actual placement attempt did not reset interaction budget");
    }

    private static void partialMaterialDebitCountsAsSettledChild() {
        require(SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.PARTIAL_SUCCESS, true, EffectIntent.State.RECONCILED, 1L, 1L),
                "a fully applied child debit was rejected while its larger claim remained due");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.PARTIAL_SUCCESS, true, EffectIntent.State.APPLIED, 1L, 1L),
                "a non-reconciled partial debit was accepted as settled");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.PARTIAL_SUCCESS, true, EffectIntent.State.RECONCILED, 0L, 1L),
                "an under-applied partial debit was accepted as settled");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.PARTIAL_SUCCESS, true, EffectIntent.State.RECONCILED, 2L, 1L),
                "an over-applied partial debit was accepted as settled");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.PARTIAL_SUCCESS, false, null, 1L, 1L),
                "a partial debit without an intent was accepted as settled");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.APPLIED_PENDING_RECONCILIATION, true,
                        EffectIntent.State.RECONCILED, 1L, 1L),
                "an unreconciled debit was incorrectly accepted as settled");
        require(!SchematicBuildTask.materialDebitSettlementAccepted(
                        DebitResult.Status.AMBIGUOUS, true, EffectIntent.State.RECONCILED, 1L, 1L),
                "an ambiguous debit was incorrectly accepted as settled");
    }

    private static void terminalDrainFreezesOneDecision() {
        require(!SchematicBuildTask.keyedTerminalDrainMayFinish(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS - 1, false),
                "UNKNOWN terminal drain exhausted early");
        require(!SchematicBuildTask.keyedTerminalDrainMayFinish(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false)
                        && SchematicBuildTask.keyedTerminalSettlementRequired(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, false),
                "UNKNOWN exhaustion bypassed the required typed terminal settlement");
        require(SchematicBuildTask.keyedTerminalDrainMayFinish(0, true),
                "settled terminal child was not admitted immediately");
        require(!SchematicBuildTask.keyedTerminalSettlementRequired(
                        SchematicBuildTask.MAX_KEYED_TERMINAL_DRAIN_ATTEMPTS, true),
                "already-settled child requested a second terminal record");
        require(SchematicBuildTask.freezeTerminalDecision(null,
                                SchematicBuildOutcome.Status.TIMEOUT)
                        == SchematicBuildOutcome.Status.TIMEOUT,
                "timeout terminal decision was not admitted");
        require(SchematicBuildTask.freezeTerminalDecision(
                                SchematicBuildOutcome.Status.TIMEOUT,
                                SchematicBuildOutcome.Status.CANCELLED)
                        == SchematicBuildOutcome.Status.TIMEOUT,
                "cancel replaced the frozen timeout decision");
        require(SchematicBuildRecoveryAdapter.callbackMaySettle(false, false),
                "timeout/cancel did not retain callback ownership");
        require(!SchematicBuildRecoveryAdapter.callbackMaySettle(false, true),
                "terminal drain could deliver the original callback twice");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
