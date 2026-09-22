package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouteFailureReporter;
import com.player2.playerengine.agentic.elliegps.EllieGPSLeaseConsumer;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepFactoryRegistry;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimeRegistry;
import com.player2.playerengine.agentic.resume.ChainResumeWorldRuntime;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.GatherLooseItemsRecoveryAdapter;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.MineBlockRecoveryAdapter;
import com.player2.playerengine.agentic.resume.OperationGatedTask;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.OperationExecutionRegistry;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryPlanner;
import com.player2.playerengine.agentic.resume.RecoveryProgressFingerprint;
import com.player2.playerengine.agentic.resume.RecoveryProvider;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.SchematicBuildCheckpointAuthority;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.SetupFarmRecoveryAdapter;
import com.player2.playerengine.agentic.resume.SmeltDeferredRecoveryAdapter;
import com.player2.playerengine.agentic.resume.StepBoundaryRecord;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.cooking.FurnaceStateReader;
import com.player2.playerengine.tasks.cooking.SmeltDeferredTask;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildOutcome;
import com.player2.playerengine.tasks.construction.schematic.SchematicBuildTask;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.phys.Vec3;

/** Server-thread Minecraft implementation of the durable task/runtime seam. */
public final class MinecraftChainResumeRuntimePort implements ChainResumeRuntimePort {
    private static final int ACTIVE_TICK_JOURNAL_INTERVAL = 20;

    record ActiveTickAccounting(long unjournaledTicks, TickResult result) {
        ActiveTickAccounting {
            if (unjournaledTicks < 0L) throw new IllegalArgumentException("unjournaledTicks");
            Objects.requireNonNull(result, "result");
        }
    }

    private final AgenticStepFactoryRegistry taskFactories;
    private final LiveTaskRecoveryBridgeRegistry recoveryBridges;
    private final RecoveryFaultInjector faults;
    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, UUID> operationByBot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, SchematicBuildLiveTaskRecoveryBridge>
            schematicBridges = new ConcurrentHashMap<>();
    private volatile ChainResumeWorldRuntime worldRuntime;
    private volatile LifecycleDispatcher lifecycleDispatcher;

    // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] At most two sequential operations share one terminal-only diagnostic budget.
    private volatile UUID debugTerminalOperation;
    private volatile Handle debugTerminalHandle;
    private volatile boolean debugTerminalArmed;
    private final Map<String, String> debugTerminalStates = new HashMap<>();
    private int debugTerminalSelections;
    private int debugTerminalLines;
    private long debugTerminalNextHeartbeat;

    private void debugSelectTerminalOperation(Handle handle) {
        try {
            if (!(handle.task instanceof SchematicBuildTask)) return;
            UUID previous = debugTerminalOperation;
            ChainTicket completed = previous == null || worldRuntime == null ? null
                    : worldRuntime.store().get(previous).orElse(null);
            boolean mayAdvance = previous != null && !sessions.containsKey(previous)
                    && completed != null && completed.state().isTerminal()
                    && completed.completion().isDurablyComplete();
            synchronized (debugTerminalStates) {
                if (debugTerminalOperation == null || (Objects.equals(previous, debugTerminalOperation)
                        && mayAdvance && debugTerminalSelections < 2)) {
                    debugTerminalOperation = handle.prepared.operationId();
                    debugTerminalSelections++;
                    debugTerminalArmed = false;
                    debugTerminalStates.clear();
                    debugTerminalNextHeartbeat = 0L;
                }
                if (!debugTerminalOperation.equals(handle.prepared.operationId())) return;
                debugTerminalHandle = handle;
            }
            debugTerminalEvent(handle.prepared.operationId(), "selected", "schematic_selected",
                    "attempt=" + handle.prepared.attemptId(), false);
        } catch (RuntimeException ignored) { }
    }

    boolean debugTerminalObservationEnabled(UUID operationId) {
        try {
            Handle handle = debugTerminalHandle;
            return debugTerminalOperation != null && debugTerminalOperation.equals(operationId)
                    && handle != null && handle.prepared.operationId().equals(operationId)
                    && (debugTerminalArmed || handle.outcome.get() != null
                    || handle.task instanceof SchematicBuildTask schematic && schematic.isTerminal());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    void debugTerminalEvent(UUID operationId, String point, String state, String detail, boolean heartbeat) {
        try {
            if (debugTerminalOperation == null || !debugTerminalOperation.equals(operationId)) return;
            Handle handle = debugTerminalHandle;
            boolean terminal = handle != null && handle.prepared.operationId().equals(operationId)
                    && (handle.outcome.get() != null
                    || handle.task instanceof SchematicBuildTask schematic && schematic.isTerminal());
            long now = System.currentTimeMillis();
            synchronized (debugTerminalStates) {
                if (!operationId.equals(debugTerminalOperation) || debugTerminalLines >= 96) return;
                if (terminal) debugTerminalArmed = true;
                if (!debugTerminalArmed && !"selected".equals(point)) return;
                if (state.equals(debugTerminalStates.get(point))
                        && (!heartbeat || now < debugTerminalNextHeartbeat)) return;
                debugTerminalStates.put(point, state);
                if (heartbeat) debugTerminalNextHeartbeat = now + 30_000L;
                String line = "[DBG schematic-terminal-handoff-2026-09-22] op=" + operationId
                        + " point=" + point + " " + state + (detail.isEmpty() ? "" : " " + detail);
                line = line.replace('\r', ' ').replace('\n', ' ');
                if (line.length() > 1_120) line = line.substring(0, 1_120);
                if (++debugTerminalLines == 96) line += " limit=96 future_events_suppressed";
                com.player2.playerengine.util.Debug.LOGGER.info("{}", line);
            }
        } catch (RuntimeException ignored) { }
    }

    private void debugTerminalFailure(UUID operationId, String point, RuntimeException failure) {
        try {
            if (!debugTerminalObservationEnabled(operationId)) return;
            String frame = "not_in_first_64";
            StackTraceElement[] frames = failure.getStackTrace();
            for (int index = 0; index < Math.min(64, frames.length); index++) {
                StackTraceElement candidate = frames[index];
                if (candidate.getClassName().startsWith("com.player2.playerengine.")) {
                    frame = candidate.getClassName() + "#" + candidate.getMethodName()
                            + ":" + candidate.getLineNumber();
                    break;
                }
            }
            debugTerminalEvent(operationId, point,
                    "exceptionClass=" + failure.getClass().getName() + " projectFrame=" + frame, "", false);
        } catch (RuntimeException ignored) { }
    }

    void debugTerminalSnapshot(UUID operationId, boolean lifecycleActive) {
        try {
            if (!debugTerminalObservationEnabled(operationId)) return;
            Handle handle = debugTerminalHandle;
            SchematicBuildTask physical = handle != null && handle.task instanceof SchematicBuildTask schematic
                    ? schematic : null;
            DurableStepOutcome outcome = handle == null ? null : handle.outcome.get();
            boolean terminal = physical != null && physical.isTerminal();
            Session session = sessions.get(operationId);
            ChainResumeWorldRuntime runtime = worldRuntime;
            var entry = runtime == null ? null : runtime.runtimes().get(operationId).orElse(null);
            OperationGatedTask root = entry == null ? null : entry.root();
            PreparedTask current = root == null ? null : root.current();
            ChainTicket ticket = runtime == null ? null : runtime.store().get(operationId).orElse(null);
            var settlement = entry == null ? null : entry.pendingTerminalSettlement();
            debugTerminalEvent(operationId, "manager", "lifecycleActive=" + lifecycleActive
                            + " physicalTerminal=" + terminal
                            + " physicalOutcome=" + (physical != null && physical.outcome().isPresent())
                            + " publishedOutcome=" + (outcome != null)
                            + " activeHandle=" + (session != null && session.activeHandle == handle)
                            + " currentPhysical=" + (session != null && handle != null
                            && session.controller.getUserTaskChain().getCurrentTask() == handle.task)
                            + " runtime=" + (entry != null) + " root=" + (root != null)
                            + " preparedMatch=" + (current != null && handle != null
                            && current.opaqueHandleId().equals(handle.prepared.opaqueHandleId()))
                            + " gateClosed=" + (entry == null || entry.gate().isClosed())
                            + " tickAllowed=" + (root != null && root.isTaskTickAllowed())
                            + " activeJournal=" + (entry != null && entry.pendingActiveTickJournal() != null)
                            + " terminalRetained=" + (settlement != null)
                            + " boundaryPresent=" + (settlement != null && settlement.tick() != null
                            && settlement.tick().boundary() != null)
                            + " boundaryJournaled=" + (settlement != null && settlement.boundaryJournaled())
                            + " ticket=" + (ticket == null ? "absent" : ticket.state()),
                    "attempt=" + (handle == null ? "absent" : handle.prepared.attemptId())
                            + " revision=" + (ticket == null ? -1L : ticket.recordRevision()), true);
        } catch (RuntimeException ignored) { }
    }
    // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]

    public MinecraftChainResumeRuntimePort(
            AgenticStepFactoryRegistry taskFactories,
            LiveTaskRecoveryBridgeRegistry recoveryBridges
    ) {
        this(taskFactories, recoveryBridges, RecoveryFaultInjector.NONE);
    }

    public MinecraftChainResumeRuntimePort(
            AgenticStepFactoryRegistry taskFactories,
            LiveTaskRecoveryBridgeRegistry recoveryBridges,
            RecoveryFaultInjector faults
    ) {
        this.taskFactories = Objects.requireNonNull(taskFactories, "taskFactories");
        this.recoveryBridges = Objects.requireNonNull(recoveryBridges, "recoveryBridges");
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    public void bindWorldRuntime(ChainResumeWorldRuntime runtime) {
        if (worldRuntime != null) throw new IllegalStateException("world runtime already bound");
        worldRuntime = Objects.requireNonNull(runtime, "runtime");
    }

    void bindLifecycleDispatcher(LifecycleDispatcher dispatcher) {
        if (lifecycleDispatcher != null) {
            throw new IllegalStateException("lifecycle dispatcher already bound");
        }
        lifecycleDispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    public boolean registerSession(
            UUID operationId,
            PlayerEngineController controller,
            AgenticPlan plan,
            AgenticExecutionContext context,
            ClaimBackedReservationService reservations
    ) {
        Session session = new Session(operationId, controller, plan, context, reservations);
        UUID botId = controller.getEntity().getUUID();
        if (operationByBot.putIfAbsent(botId, operationId) != null) return false;
        if (sessions.putIfAbsent(operationId, session) != null) {
            operationByBot.remove(botId, operationId);
            return false;
        }
        return true;
    }

    public void unregisterSession(UUID operationId) {
        Session removed = sessions.remove(operationId);
        if (removed == null) return;
        removed.closeSchematicCapabilities();
        SchematicBuildLiveTaskRecoveryBridge schematic = schematicBridges.remove(operationId);
        if (schematic != null) schematic.unbindRuntime(operationId);
        operationByBot.remove(removed.botId, operationId);
        removed.controller.getUserTaskChain().setDurableHandoffHandler(null);
        removed.controller.getStepExecutorAdapter().forgetDurableOperation(operationId);
    }

    public Set<UUID> activeOperationIds() {
        return Set.copyOf(sessions.keySet());
    }

    public UUID operationForBot(UUID botId) {
        return operationByBot.get(botId);
    }

    /** Registers the per-operation schematic bridge; the durable ticket remains the authority. */
    public boolean registerSchematicBridge(
            UUID operationId,
            SchematicBuildLiveTaskRecoveryBridge bridge
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(bridge, "bridge");
        if (!SchematicBuildRecoveryContract.STEP_KIND.equals(bridge.stepKind())) return false;
        return schematicBridges.putIfAbsent(operationId, bridge) == null;
    }

    public void unregisterSchematicBridge(UUID operationId) {
        SchematicBuildLiveTaskRecoveryBridge bridge = schematicBridges.remove(operationId);
        Session session = sessions.get(operationId);
        if (session != null) session.closeSchematicCapabilities();
        if (bridge != null) bridge.unbindRuntime(operationId);
    }

    public void installHandoffHandler(PlayerEngineController controller) {
        controller.getUserTaskChain().setDurableHandoffHandler(
                new com.player2.playerengine.chains.UserTaskChain.DurableHandoffHandler() {
                    @Override public boolean begin(Task exactRoot, TaskChain interruptingChain) {
                        return closeSchedulerGate(controller, exactRoot, interruptingChain);
                    }

                    @Override public void afterFrameworkQuiesce(
                            Task exactRoot, TaskChain interruptingChain, boolean checkpointPrepared) {
                        completeSchedulerHandoff(controller, exactRoot, interruptingChain,
                                checkpointPrepared);
                    }
                });
    }

    public void durableClaimWriteAcknowledged(
            ChainTicket ticket, long claimGateCloseGeneration) {
        ChainResumeWorldRuntime runtime = worldRuntime;
        if (runtime == null || ticket == null) return;
        ChainTicket acknowledged = refreshDurableClaimTicket(ticket);
        if (acknowledged == null) return;
        Session session = sessions.get(ticket.operationId());
        ChainResumeRuntimeRegistry.Entry entry = runtime.runtimes()
                .get(ticket.operationId()).orElse(null);
        Handle handle = session == null ? null : session.activeHandle;
        OperationGatedTask root = entry == null ? null : entry.root();
        OperationExecutionRegistry.LiveOwner owner = entry == null ? null : entry.liveOwner();
        ChainTicket durableCurrent = runtime.store().get(ticket.operationId()).orElse(null);
        boolean exactHandleInstalled = handle != null
                && session.activeHandle == handle
                && handle.installed
                && !handle.detachedFromChain
                && !handle.executorSuspended;
        boolean interruptionActive = session == null
                || session.interruptingChain != null
                || session.reactionHandle != null
                || (entry != null && entry.reaction() != null);
        boolean activeTickJournalPending = entry != null
                && entry.pendingActiveTickJournal() != null;
        boolean claimGateGenerationCurrent = entry != null
                && entry.gate().isCurrentGeneration(claimGateCloseGeneration);
        if (!claimWriteMayRearm(root, root, handle == null ? null : handle.prepared,
                owner, owner, acknowledged, durableCurrent, exactHandleInstalled,
                interruptionActive, activeTickJournalPending, claimGateGenerationCurrent)) {
            return;
        }
        root.openIfGateGeneration(acknowledged, owner, System.currentTimeMillis(),
                RecoveryFaultInjector.NONE, claimGateCloseGeneration);
    }

    /** Refreshes claim/reconciliation authority without granting physical-task execution. */
    public void durableReconciliationAcknowledged(ChainTicket ticket) {
        if (ticket != null) refreshDurableClaimTicket(ticket);
    }

    private ChainTicket refreshDurableClaimTicket(ChainTicket ticket) {
        Session session = sessions.get(ticket.operationId());
        Handle handle = session == null ? null : session.activeHandle;
        if (handle == null || handle.schematicRuntime == null) return ticket;
        return handle.schematicRuntime.refreshDurableTicket(ticket).orElse(null);
    }

    /** Rearms only the exact live root whose schematic-child write just became durable. */
    private void durableSchematicChildWriteAcknowledged(
            OperationGatedTask expectedRoot,
            Handle expectedHandle,
            SchematicChildRuntime expectedRuntime,
            OperationExecutionRegistry.LiveOwner expectedOwner,
            ChainTicket acknowledged
    ) {
        ChainResumeWorldRuntime runtime = worldRuntime;
        Session session = acknowledged == null ? null : sessions.get(acknowledged.operationId());
        ChainResumeRuntimeRegistry.Entry entry = runtime == null || acknowledged == null
                ? null : runtime.runtimes().get(acknowledged.operationId()).orElse(null);
        OperationExecutionRegistry.LiveOwner currentOwner = entry == null ? null : entry.liveOwner();
        ChainTicket durableCurrent = runtime == null || acknowledged == null
                ? null : runtime.store().get(acknowledged.operationId()).orElse(null);
        boolean exactHandleInstalled = session != null
                && session.activeHandle == expectedHandle
                && expectedHandle.installed
                && !expectedHandle.detachedFromChain
                && expectedHandle.schematicRuntime == expectedRuntime;
        boolean interruptionActive = session == null
                || session.interruptingChain != null
                || session.reactionHandle != null
                || (entry != null && entry.reaction() != null);
        if (!schematicChildWriteMayRearm(expectedRoot,
                entry == null ? null : entry.root(), expectedHandle.prepared,
                expectedOwner, currentOwner, acknowledged, durableCurrent,
                exactHandleInstalled, interruptionActive)) {
            return;
        }
        long nowEpochMs = System.currentTimeMillis();
        boolean reopened;
        try {
            reopened = expectedRoot.open(acknowledged, currentOwner, nowEpochMs,
                    RecoveryFaultInjector.NONE);
        } catch (RuntimeException reopenFailure) {
            reopened = false;
        }
        if (!reopened) {
            cancelSchematicChildRearmFailure(
                    lifecycleDispatcher, acknowledged.operationId(), nowEpochMs);
        }
    }

    /** Exact-current rearm failures cannot remain as an authorized child behind a closed gate. */
    static CompletionStage<com.player2.playerengine.agentic.resume.ChainResumeCoordinator.Result>
    cancelSchematicChildRearmFailure(
            LifecycleDispatcher dispatcher,
            UUID operationId,
            long nowEpochMs
    ) {
        Objects.requireNonNull(dispatcher, "schematic child lifecycle dispatcher");
        Objects.requireNonNull(operationId, "schematic child operation");
        CompletionStage<com.player2.playerengine.agentic.resume.ChainResumeCoordinator.Result> cancellation =
                dispatcher.cancelAsync(operationId, "schematic_child_gate_rearm_failed", nowEpochMs);
        return Objects.requireNonNull(cancellation, "schematic child cancellation");
    }

    /** Package-private regression seam for the exact child-write acknowledgement fence. */
    static boolean schematicChildWriteMayRearm(
            OperationGatedTask expectedRoot,
            OperationGatedTask registeredRoot,
            PreparedTask prepared,
            OperationExecutionRegistry.LiveOwner expectedOwner,
            OperationExecutionRegistry.LiveOwner currentOwner,
            ChainTicket acknowledged,
            ChainTicket durableCurrent,
            boolean exactHandleInstalled,
            boolean interruptionActive
    ) {
        if (!exactHandleInstalled || interruptionActive || expectedRoot == null
                || registeredRoot != expectedRoot || expectedRoot.isDetached()
                || prepared == null || expectedRoot.current() != prepared
                || expectedOwner == null || currentOwner != expectedOwner
                || acknowledged == null || durableCurrent == null
                || !acknowledged.equals(durableCurrent)
                || acknowledged.checkpoint().current() == null) {
            return false;
        }
        RecoveryCheckpoint checkpoint = acknowledged.checkpoint().current();
        return acknowledged.state().isMutating()
                && expectedRoot.operationId().equals(acknowledged.operationId())
                && expectedRoot.executionId().equals(acknowledged.identity().executionId())
                && prepared.operationId().equals(acknowledged.operationId())
                && prepared.executionId().equals(acknowledged.identity().executionId())
                && prepared.attemptId().equals(checkpoint.attemptId())
                && expectedOwner.operationId().equals(acknowledged.operationId())
                && expectedOwner.executionId().equals(acknowledged.identity().executionId())
                && expectedOwner.attemptId().equals(prepared.attemptId());
    }

    /** Package-private regression seam for claim acknowledgements racing scheduler handoff. */
    static boolean claimWriteMayRearm(
            OperationGatedTask expectedRoot,
            OperationGatedTask registeredRoot,
            PreparedTask prepared,
            OperationExecutionRegistry.LiveOwner expectedOwner,
            OperationExecutionRegistry.LiveOwner currentOwner,
            ChainTicket acknowledged,
            ChainTicket durableCurrent,
            boolean exactHandleInstalled,
            boolean interruptionActive,
            boolean activeTickJournalPending,
            boolean claimGateGenerationCurrent
    ) {
        return claimGateGenerationCurrent
                && !activeTickJournalPending
                && schematicChildWriteMayRearm(
                expectedRoot, registeredRoot, prepared, expectedOwner, currentOwner,
                acknowledged, durableCurrent, exactHandleInstalled, interruptionActive);
    }

    private boolean closeSchedulerGate(
            PlayerEngineController controller,
            Task exactRoot,
            TaskChain interruptingChain
    ) {
        UUID operationId = operationByBot.get(controller.getEntity().getUUID());
        Session session = operationId == null ? null : sessions.get(operationId);
        ChainResumeWorldRuntime runtime = worldRuntime;
        if (session == null || runtime == null || interruptingChain == null
                || session.activeHandle == null || session.activeHandle.task != exactRoot) {
            return false;
        }
        var entry = runtime.runtimes().get(operationId).orElse(null);
        OperationGatedTask gated = entry == null ? null : entry.root();
        if (gated == null) return false;
        gated.closeAndQuiesce();
        session.interruptingChain = interruptingChain;
        return true;
    }

    private void completeSchedulerHandoff(
            PlayerEngineController controller,
            Task exactRoot,
            TaskChain interruptingChain,
            boolean checkpointPrepared
    ) {
        UUID operationId = operationByBot.get(controller.getEntity().getUUID());
        Session session = operationId == null ? null : sessions.get(operationId);
        ChainResumeWorldRuntime runtime = worldRuntime;
        boolean beforeFirstTick = session != null && session.activeHandle != null
                && session.activeHandle.task == exactRoot && checkpointPrepared
                && exactRoot.stopped() && !exactRoot.isTransientlySuspended();
        if (session == null || runtime == null || session.activeHandle == null
                || session.activeHandle.task != exactRoot || !checkpointPrepared
                || (!exactRoot.isTransientlySuspended() && !beforeFirstTick)) {
            LifecycleDispatcher dispatcher = lifecycleDispatcher;
            if (dispatcher != null && operationId != null) {
                dispatcher.cancelAsync(operationId, "transient_checkpoint_prepare_failed",
                        System.currentTimeMillis());
            }
            return;
        }
        session.activeHandle.assignedBeforeFirstTickHandoff = beforeFirstTick;
        LifecycleDispatcher dispatcher = lifecycleDispatcher;
        if (dispatcher == null) return;
        dispatcher.beginHandoffAsync(operationId, "scheduler_preemption",
                reactionToken(interruptingChain), System.currentTimeMillis())
                .whenComplete((result, failure) -> resolveHandoffCompletion(
                        operationId, result, failure));
    }

    private void resolveHandoffCompletion(
            UUID operationId,
            com.player2.playerengine.agentic.resume.ChainResumeCoordinator.Result result,
            Throwable failure
    ) {
        ChainResumeWorldRuntime runtime = worldRuntime;
        if (runtime == null) return;
        ChainTicket ticket = runtime.store().get(operationId).orElse(null);
        var entry = runtime.runtimes().get(operationId).orElse(null);
        if (failure == null && result != null && result.committed()) return;
        if (ticket != null && ticket.state() == ChainTicketState.RUNNING && entry != null
                && entry.root() != null && entry.liveOwner() != null) {
            if (entry.root().open(ticket, entry.liveOwner(), System.currentTimeMillis(),
                    com.player2.playerengine.agentic.resume.RecoveryFaultInjector.NONE)) return;
        }
        if (ticket != null && !ticket.state().isTerminal()) {
            LifecycleDispatcher dispatcher = lifecycleDispatcher;
            if (dispatcher != null) {
                dispatcher.cancelAsync(operationId, "handoff_transition_failed",
                        System.currentTimeMillis());
            }
        }
    }

    @Override
    public Preparation prepareInitial(ChainTicket ticket) {
        Session session = session(ticket);
        RecoveryCheckpoint current = ticket.checkpoint().current();
        if (session == null || current == null) return Preparation.failed("initial_session_missing");
        return prepareOriginal(session, ticket, current.cursor(), current.attemptId(), current);
    }

    @Override
    public Preparation prepareOriginalResume(ChainTicket ticket) {
        Session session = session(ticket);
        if (session == null) return Preparation.failed("resume_session_missing");
        int cursor = ticket.checkpoint().originalResumeCursor();
        StepRecoveryContract contract = contractAt(ticket, cursor);
        AgenticStepSpec step = wireStep(session, cursor, contract);
        LiveTaskRecoveryBridge bridge = bridgeFor(ticket, contract.kind());
        RecoveryCheckpoint persisted = persistedCheckpoint(ticket, contract);
        if (bridge == null || persisted == null) {
            return Preparation.failed("live_recovery_bridge_missing");
        }
        CreditIntent persistedCredit;
        List<EffectIntent> persistedDebits;
        UUID attemptId;
        try {
            persistedCredit = pendingCredit(ticket, contract);
            persistedDebits = pendingDebits(ticket, contract);
            attemptId = pendingTransferAttempt(persistedCredit, persistedDebits, UUID.randomUUID());
        } catch (IllegalStateException ambiguous) {
            return Preparation.failed("smelt_transfer_intent_ambiguous");
        }
        // A retry attempt is a new durable identity.  Rebind the checkpoint first and pass that
        // exact object to material rehydration, the task factory, and registerPrepared; otherwise
        // the task could observe an old attempt while its reservation gate owns the new one.
        RecoveryCheckpoint reconstructionCheckpoint = bridge
                instanceof SchematicBuildLiveTaskRecoveryBridge
                ? reboundSchematicCheckpoint(persisted, cursor, contract.stepId(), attemptId,
                        ticket.recovery().retryBudget().remainingActiveTickBudget())
                : persisted;
        SchematicMaterialAuthorityView materialAuthority = null;
        if (bridge instanceof SchematicBuildLiveTaskRecoveryBridge schematic) {
            SchematicMaterialAuthorityView.RehydrateResult rehydrated =
                    SchematicMaterialAuthorityView.rehydrate(
                            ticket.operationId(), session.reservations, ticket.claims(),
                            reconstructionCheckpoint);
            if (!rehydrated.ready()) return Preparation.failed(rehydrated.reasonToken());
            materialAuthority = rehydrated.view();
            if (!schematic.updateMaterialAuthority(ticket.operationId(), materialAuthority)) {
                return Preparation.failed("schematic_material_authority_binding_drift");
            }
        }
        RecoveryCheckpoint checkpoint = bridge instanceof SchematicBuildLiveTaskRecoveryBridge
                ? reconstructionCheckpoint
                : copyAttempt(persisted, cursor, contract.stepId(), attemptId,
                        ticket.recovery().retryBudget().remainingActiveTickBudget());
        enterReservationStep(session, ticket.operationId(), contract.stepId(), attemptId);
        if (!bindCreditContext(session, ticket, contract, persistedCredit)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_credit_context_invalid");
        }
        LiveTaskRecoveryBridge.ReconstructionResult reconstructed = bridge.reconstructOriginal(
                new LiveTaskRecoveryBridge.ReconstructionRequest(
                        step, contract, reconstructionCheckpoint, session.context));
        if (reconstructed.status() != LiveTaskRecoveryBridge.Status.OK) {
            leaveReservationStep(session, null);
            return Preparation.failed(reconstructed.reasonToken());
        }
        if (!attachDebits(reconstructed.task(), persistedDebits)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_debit_resume_identity_mismatch");
        }
        if (!attachCredit(reconstructed.task(), persistedCredit)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_credit_resume_identity_mismatch");
        }
        return registerPrepared(session, ticket, reconstructed.task(), contract, checkpoint,
                TaskKind.ORIGINAL);
    }

    @Override
    public Preparation prepareRecovery(ChainTicket ticket, RecoveryOverlay.Action action) {
        Session session = session(ticket);
        if (session == null || action == null) return Preparation.failed("recovery_session_missing");
        if (action instanceof RecoveryOverlay.ReacquireAction reacquire) {
            RecoveryProvider provider = session.providers.find(reacquire.providerId()).orElse(null);
            if (provider == null) return Preparation.failed("recovery_provider_missing");
            ProviderRecoveryTask task = new ProviderRecoveryTask(provider, reacquire);
            StepRecoveryContract contract = contractAt(ticket, reacquire.consumerStepOrder());
            RecoveryCheckpoint checkpoint = checkpointForAction(ticket, contract, action,
                    RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS);
            return registerPrepared(session, ticket, task, contract, checkpoint,
                    TaskKind.RECOVERY_REACQUIRE);
        }
        RecoveryOverlay.ReplayAction replay = (RecoveryOverlay.ReplayAction) action;
        StepRecoveryContract contract = contractAt(ticket, replay.stepOrder());
        AgenticStepSpec step = wireStep(session, replay.stepOrder(), contract);
        LiveTaskRecoveryBridge bridge = bridgeFor(ticket, contract.kind());
        RecoveryCheckpoint persisted = persistedCheckpoint(ticket, contract);
        if (bridge == null || persisted == null) {
            return Preparation.failed("live_recovery_bridge_missing");
        }
        CreditIntent persistedCredit;
        List<EffectIntent> persistedDebits;
        UUID selectedAttempt;
        try {
            persistedCredit = pendingCredit(ticket, contract);
            persistedDebits = pendingDebits(ticket, contract);
            selectedAttempt = pendingTransferAttempt(
                    persistedCredit, persistedDebits, action.attemptId());
        } catch (IllegalStateException ambiguous) {
            return Preparation.failed("smelt_transfer_intent_ambiguous");
        }
        RecoveryCheckpoint reconstructionCheckpoint = bridge
                instanceof SchematicBuildLiveTaskRecoveryBridge
                ? reboundSchematicCheckpoint(persisted, contract.order(), contract.stepId(), selectedAttempt,
                        action.remainingActiveTickBudget())
                : persisted;
        SchematicMaterialAuthorityView materialAuthority = null;
        if (bridge instanceof SchematicBuildLiveTaskRecoveryBridge schematic) {
            SchematicMaterialAuthorityView.RehydrateResult rehydrated =
                    SchematicMaterialAuthorityView.rehydrate(
                            ticket.operationId(), session.reservations, ticket.claims(),
                            reconstructionCheckpoint);
            if (!rehydrated.ready()) return Preparation.failed(rehydrated.reasonToken());
            materialAuthority = rehydrated.view();
            if (!schematic.updateMaterialAuthority(ticket.operationId(), materialAuthority)) {
                return Preparation.failed("schematic_material_authority_binding_drift");
            }
        }
        enterReservationStep(session, ticket.operationId(), contract.stepId(), selectedAttempt);
        if (!bindCreditContext(session, ticket, contract, persistedCredit)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_credit_context_invalid");
        }
        LiveTaskRecoveryBridge.ReconstructionResult reconstructed = bridge.reconstructReplay(
                new LiveTaskRecoveryBridge.ReconstructionRequest(
                        step, contract, reconstructionCheckpoint, session.context), replay);
        if (reconstructed.status() != LiveTaskRecoveryBridge.Status.OK) {
            leaveReservationStep(session, null);
            return Preparation.failed(reconstructed.reasonToken());
        }
        if (!attachDebits(reconstructed.task(), persistedDebits)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_debit_resume_identity_mismatch");
        }
        if (!attachCredit(reconstructed.task(), persistedCredit)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_credit_resume_identity_mismatch");
        }
        RecoveryCheckpoint checkpoint = bridge instanceof SchematicBuildLiveTaskRecoveryBridge
                ? reconstructionCheckpoint
                : checkpointForAction(ticket, contract, action,
                        RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS);
        if (!checkpoint.attemptId().equals(selectedAttempt)) {
            checkpoint = copyAttempt(checkpoint, checkpoint.cursor(), checkpoint.activeStepId(),
                    selectedAttempt, checkpoint.remainingActiveTickBudget());
        }
        return registerPrepared(session, ticket, reconstructed.task(), contract, checkpoint,
                TaskKind.RECOVERY_REPLAY);
    }

    @Override
    public PortResult installGatedRoot(OperationGatedTask root) {
        return installCurrent(root);
    }

    @Override
    public PortResult replaceGatedRoot(OperationGatedTask root) {
        return installCurrent(root);
    }

    @Override
    public StepActivation stepActivation(ChainTicket ticket, PreparedTask nextTask) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(nextTask, "nextTask");
        Session session = sessions.get(nextTask.operationId());
        Handle handle = session == null ? null : session.handles.get(nextTask.opaqueHandleId());
        DurableStepActivationHandoff candidate =
                handle == null ? null : handle.stepActivation;
        if (candidate == null) {
            return StepActivation.failed("step_activation_candidate_mismatch");
        }
        try {
            return StepActivation.ok(candidate.claimsFor(ticket, nextTask));
        } catch (RuntimeException mismatch) {
            return StepActivation.failed("step_activation_candidate_mismatch");
        }
    }

    /** Returns whether this prepared handle's frozen step contract consumes EllieGPS. */
    public boolean isEllieGpsDependent(PreparedTask prepared) {
        Handle handle = prepared == null ? null : handle(prepared);
        return handle != null
                && isEllieGpsStep(handle.contract.kind())
                && (handle.task instanceof EllieGPSLeaseConsumer
                || (handle.task == null && handle.stepActivation != null));
    }

    /** True for next-step activation handles whose physical task is created after the boundary CAS. */
    public boolean isPreparedTaskDeferred(PreparedTask prepared) {
        Handle handle = prepared == null ? null : handle(prepared);
        return handle != null && handle.task == null && handle.stepActivation != null;
    }

    /** Reacquires and injects the exact durable EllieGPS token before a farm task is installed. */
    public PortResult injectEllieGpsScope(PreparedTask prepared, ChainTicket ticket) {
        Handle handle = prepared == null ? null : handle(prepared);
        if (handle == null || !isEllieGpsStep(handle.contract.kind())) {
            return PortResult.failed("elliegps_task_handle_missing");
        }
        ChainTicket.EllieGPSScopeToken token = ticket.ellieGpsScopeToken();
        if (token == null) return PortResult.failed("elliegps_scope_unavailable");
        Session session = sessions.get(prepared.operationId());
        if (session == null) return PortResult.failed("elliegps_scope_unavailable");
        PlayerEngineController controller = session.controller;
        if (controller.getWorld() == null) {
            EllieGPSRouteFailureReporter.reportOnce(controller,
                    new EllieGPSRouter.RouteResult(
                            null, EllieGPSRouter.RouteReason.IDENTITY_UNAVAILABLE));
            return PortResult.failed("elliegps_scope_unavailable");
        }
        if (token.isScoped()
                && (!Objects.equals(token.ownerUuid(), controller.getCompanionOwnerUuid())
                || controller.getCompanionCharacterId() == null
                || !token.characterId().equals(controller.getCompanionCharacterId().value()))) {
            EllieGPSRouteFailureReporter.reportOnce(controller,
                    new EllieGPSRouter.RouteResult(
                            null, EllieGPSRouter.RouteReason.SCOPE_MISMATCH));
            return PortResult.failed("elliegps_scope_mismatch");
        }
        EllieGPSRouter.RouteResult route = EllieGPSRouter.forServer(
                controller.getWorld().getServer()).resolveScope(token.toStorageScope());
        if (!route.available()) {
            EllieGPSRouteFailureReporter.reportOnce(controller, route);
            return PortResult.failed("elliegps_scope_unavailable");
        }
        if (!(handle.task instanceof EllieGPSLeaseConsumer consumer)) {
            return PortResult.failed("elliegps_task_consumer_missing");
        }
        try {
            consumer.bindEllieGpsAccess(route.access());
        } catch (RuntimeException failure) {
            return PortResult.failed("elliegps_task_consumer_bind_failed");
        }
        return PortResult.ok();
    }

    private Handle handle(PreparedTask prepared) {
        Session session = sessions.get(prepared.operationId());
        return session == null ? null : session.handles.get(prepared.opaqueHandleId());
    }

    private static boolean isEllieGpsStep(String kind) {
        return AgenticSchemas.STEP_SETUP_FARM.equals(kind)
                || AgenticSchemas.STEP_PLANT_FARM.equals(kind)
                || AgenticSchemas.STEP_HARVEST_FARM.equals(kind);
    }

    @Override
    public PortResult installStepActivation(ChainTicket ticket, PreparedTask nextTask) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(nextTask, "nextTask");
        Session session = sessions.get(nextTask.operationId());
        Handle handle = session == null ? null : session.handles.get(nextTask.opaqueHandleId());
        if (handle == null || handle.stepActivation == null) {
            return PortResult.failed("step_activation_candidate_missing");
        }
        if (handle.activationInstalled && handle.task != null) return PortResult.ok();
        if (handle.task != null || !ticket.operationId().equals(nextTask.operationId())
                || !ticket.identity().executionId().equals(nextTask.executionId())) {
            return PortResult.failed("step_activation_identity_mismatch");
        }
        try {
            handle.stepActivation.install(ticket, nextTask);
            session.context.enterDurableReservationStep(
                    ticket.operationId(), nextTask.stepId(), nextTask.attemptId());
            session.activeReservationStep = nextTask.stepId();
            session.activeReservationAttempt = nextTask.attemptId();
            if (!bindCreditContext(session, ticket, handle.contract, null)) {
                leaveReservationStep(session, nextTask);
                return PortResult.failed("smelt_credit_context_invalid");
            }
            AgenticStepSpec step = wireStep(session, handle.contract.order(), handle.contract);
            Task task = taskFactories.createTask(step, session.context).orElse(null);
            if (task == null) {
                leaveReservationStep(session, nextTask);
                return PortResult.failed("physical_task_factory_missing");
            }
            handle.task = task;
            handle.activationInstalled = true;
            if (isEllieGpsStep(handle.contract.kind())) {
                PortResult injected = injectEllieGpsScope(nextTask, ticket);
                if (!injected.succeeded()) {
                    handle.task = null;
                    handle.activationInstalled = false;
                    leaveReservationStep(session, nextTask);
                    return injected;
                }
            }
            return PortResult.ok();
        } catch (RuntimeException rejected) {
            leaveReservationStep(session, nextTask);
            return PortResult.failed("step_activation_install_failed");
        }
    }

    private PortResult installCurrent(OperationGatedTask root) {
        Session session = sessions.get(root.operationId());
        PreparedTask prepared = root.current();
        Handle handle = session == null || prepared == null
                ? null : session.handles.get(prepared.opaqueHandleId());
        if (handle == null || handle.installed) return PortResult.failed("prepared_handle_missing");
        if (session.activeHandle != null && session.activeHandle != handle) {
            closeSchematicCapability(session.activeHandle);
        }
        ChainResumeWorldRuntime runtime = worldRuntime;
        ChainResumeRuntimeRegistry.Entry entry = runtime == null ? null
                : runtime.runtimes().get(root.operationId()).orElse(null);
        OperationExecutionRegistry.LiveOwner installedOwner = entry == null ? null : entry.liveOwner();
        ChainTicket durable = runtime == null ? null : runtime.store().get(root.operationId()).orElse(null);
        RecoveryCheckpoint durableCurrent = durable == null ? null : durable.checkpoint().current();
        if (entry == null || entry.root() != root || entry.executionId() == null
                || installedOwner == null
                || durable == null || !root.operationId().equals(durable.operationId())
                || !root.executionId().equals(durable.identity().executionId())
                || !root.executionId().equals(entry.executionId())
                || durableCurrent == null || !prepared.checkpoint().equals(durableCurrent)
                || !prepared.attemptId().equals(durableCurrent.attemptId())) {
            return PortResult.failed("schematic_install_durable_identity_mismatch");
        }

        SchematicBuildCheckpointAuthority checkpointAuthority = null;
        SchematicChildRuntime schematicRuntime = null;
        if (SchematicBuildRecoveryContract.STEP_KIND.equals(handle.contract.kind())) {
            SchematicBuildLiveTaskRecoveryBridge bridge = schematicBridges.get(root.operationId());
            if (bridge == null || !(handle.task instanceof SchematicBuildRecoveryTask)) {
                return PortResult.failed("schematic_install_bridge_missing");
            }
            if (lifecycleDispatcher == null) {
                return PortResult.failed("schematic_install_lifecycle_dispatcher_missing");
            }
            try {
                schematicRuntime = new SchematicChildRuntime(runtime.store(), entry.gate(),
                        durable, (SchematicBuildRecoveryTask) handle.task,
                        new SchematicChildWriteAcknowledgement() {
                            @Override
                            public void published(SchematicChildRuntime source, ChainTicket acknowledged) {
                                durableSchematicChildWriteAcknowledged(
                                        root, handle, source, installedOwner, acknowledged);
                            }

                            @Override
                            public void rejected(SchematicChildRuntime source, ChainTicket current) {
                                Session live = sessions.get(root.operationId());
                                if (live != null && live.activeHandle == handle && handle.installed
                                        && !handle.detachedFromChain && handle.schematicRuntime == source) {
                                    lifecycleDispatcher.cancelAsync(root.operationId(),
                                            "placement_obstruction_persist_failed", System.currentTimeMillis());
                                }
                            }
                        });
                RecoveryCheckpoint recoveredCheckpoint = durable.checkpoint().current();
                if (!schematicChildMarkerRestartStateValid(recoveredCheckpoint,
                        durable.operationId(), durable.identity().executionId(),
                        durable.recordRevision())) {
                    schematicRuntime.close();
                    return PortResult.failed("schematic_child_reconstruction_failed");
                }
                SchematicChildRuntime.ChildMarker recoveredMarker =
                        SchematicChildRuntime.marker(recoveredCheckpoint);
                if (recoveredMarker.hasTerminalUnresolvedStatus()) {
                    if (!recoveredMarker.isTerminalUnresolved()
                            || !((SchematicBuildRecoveryTask) handle.task)
                            .restoreSchematicTerminalDecision(
                                    recoveredMarker.terminalStatus(),
                                    recoveredMarker.terminalReason())) {
                        schematicRuntime.close();
                        return PortResult.failed("schematic_terminal_reconstruction_failed");
                    }
                } else if (recoveredMarker.present() && !recoveredMarker.isSettled()) {
                    SchematicBuildRecoveryTask.RecoveredChild recoveredChild =
                            SchematicChildRuntime.recoveredChild(durable.checkpoint().current());
                    if (recoveredChild == null
                            || !((SchematicBuildRecoveryTask) handle.task)
                            .restoreSchematicChild(recoveredChild)) {
                        schematicRuntime.close();
                        return PortResult.failed("schematic_child_reconstruction_failed");
                    }
                }
                SchematicBuildKeyedStepExecutor.ServerTemplate template =
                        SchematicBuildKeyedStepExecutor.serverTemplate(
                                schematicRuntime, schematicRuntime, schematicRuntime);
                checkpointAuthority = new SchematicBuildCheckpointAuthority(
                        runtime.store(), entry.gate(), durable.operationId(),
                        durable.identity().executionId(), durable,
                        template.serverGeneration());
                schematicRuntime.bindAuthority(checkpointAuthority);
                template = template.withAuthority(checkpointAuthority);
                Optional<SchematicBuildCheckpointAuthority.CASGrant> grant =
                        completedGrant(checkpointAuthority.acknowledgeGrantAsync(
                                durableCurrent, durable.checkpoint().receiptLedger(),
                                durable.checkpoint().frozenIdentityFingerprints(), durable.recovery()));
                if (grant.isEmpty()) {
                    schematicRuntime.close();
                    checkpointAuthority.close();
                    return PortResult.failed(
                            SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON);
                }
                SchematicBuildKeyedStepExecutor.ServerBinding binding =
                        SchematicBuildKeyedStepExecutor.ServerBinding.afterCheckpointCas(
                                template, grant.get());
                SchematicBuildKeyedStepExecutor.Bound keyedRoot =
                        SchematicBuildKeyedStepExecutor.serverOwned(template).bindServer(binding);
                if (!keyedRoot.authenticated()
                        || !bridge.installTaskCapabilities(root.operationId(), handle.task,
                        checkpointAuthority.bound(), keyedRoot)) {
                    schematicRuntime.close();
                    checkpointAuthority.close();
                    return PortResult.failed("schematic_task_capability_install_failed");
                }
                schematicRuntime.bindGrant(grant.get());
                handle.schematicRuntime = schematicRuntime;
                handle.schematicAuthority = checkpointAuthority;
            } catch (RuntimeException rejected) {
                if (schematicRuntime != null) schematicRuntime.close();
                if (checkpointAuthority != null) checkpointAuthority.close();
                return PortResult.failed("schematic_install_capability_failed");
            }
        }

        try {
            session.context.runState().setActiveStep(handle.contract.order(), handle.contract.kind());
            session.controller.runUserTaskTrackedKeyed(prepared.operationId(), prepared.stepId(),
                    prepared.attemptId(), handle.contract.kind(), handle.task, RollbackPolicy.NONE,
                    outcome -> publishAttemptOutcome(handle.outcome,
                            outcome.withSchematicTruth(
                                    handle.task instanceof SchematicBuildTask schematic
                                            ? schematic.outcome().map(SchematicBuildOutcome::truth).orElse(null)
                                            : null),
                            () -> {
                                LifecycleDispatcher dispatcher = lifecycleDispatcher;
                                // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Observe the existing outcome publication.
                                debugTerminalEvent(prepared.operationId(), "outcome_published",
                                        "successful=" + outcome.successful() + " dispatcher=" + (dispatcher != null),
                                        "attempt=" + prepared.attemptId(), false);
                                // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
                                if (dispatcher != null) {
                                    dispatcher.attemptCompleted(prepared.operationId());
                                }
                            }));
            if (!session.controller.getUserTaskChain().bindDurableRoot(root, handle.task)) {
                session.controller.getStepExecutorAdapter().forgetDurableOperation(root.operationId());
                closeSchematicCapability(handle);
                return PortResult.failed("user_chain_gate_bind_failed");
            }
            handle.installed = true;
            session.activeHandle = handle;
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Select the first schematic, then at most one after durable closeout.
            debugSelectTerminalOperation(handle);
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
            return PortResult.ok();
        } catch (RuntimeException schedulingFailure) {
            session.controller.getStepExecutorAdapter().forgetDurableOperation(root.operationId());
            closeSchematicCapability(handle);
            return PortResult.failed("user_task_schedule_failed");
        }
    }

    private static Optional<SchematicBuildCheckpointAuthority.CASGrant> completedGrant(
            CompletionStage<Optional<SchematicBuildCheckpointAuthority.CASGrant>> stage) {
        try {
            CompletableFuture<Optional<SchematicBuildCheckpointAuthority.CASGrant>> future =
                    stage.toCompletableFuture();
            return future.isDone() ? future.getNow(Optional.empty()) : Optional.empty();
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    /** Publishes one physical attempt outcome and queues its durable continuation exactly once. */
    static boolean publishAttemptOutcome(
            AtomicReference<DurableStepOutcome> target,
            DurableStepOutcome outcome,
            Runnable durableContinuation) {
        Objects.requireNonNull(target, "attempt outcome target");
        Objects.requireNonNull(outcome, "attempt outcome");
        Objects.requireNonNull(durableContinuation, "durable continuation");
        if (!target.compareAndSet(null, outcome)) return false;
        durableContinuation.run();
        return true;
    }

    private static void closeSchematicCapability(Handle handle) {
        if (handle == null) return;
        if (handle.schematicRuntime != null) handle.schematicRuntime.close();
        if (handle.schematicAuthority != null) handle.schematicAuthority.close();
        handle.schematicRuntime = null;
        handle.schematicAuthority = null;
    }

    @Override
    public PortResult detachGatedRoot(OperationGatedTask root) {
        Session session = sessions.get(root.operationId());
        Handle handle = session == null ? null : session.activeHandle;
        if (handle == null) return PortResult.ok();
        if (!handle.detachedFromChain) {
            boolean detached = session.controller.getUserTaskChain().detachForDurableHandoff(handle.task);
            if (!detached) return PortResult.failed("exact_root_detach_failed");
            session.controller.getUserTaskChain().clearDurableRoot(root, handle.task);
            handle.detachedFromChain = true;
        }
        if (!handle.executorSuspended) {
            boolean suspended = session.controller.getStepExecutorAdapter().suspendKeyed(root.operationId(),
                    handle.prepared.stepId(), handle.prepared.attemptId(), "durable_handoff").isPresent();
            if (!suspended) {
                suspended = session.controller.getStepExecutorAdapter().getExecution(root.operationId(),
                                handle.prepared.stepId(), handle.prepared.attemptId())
                        .map(execution -> execution.getState() == StepState.SUSPENDED).orElse(false);
            }
            if (!suspended) return PortResult.failed("keyed_executor_suspend_failed");
            handle.executorSuspended = true;
        }
        return PortResult.ok();
    }

    @Override
    public PortResult terminateGatedRoot(OperationGatedTask root) {
        Session session = sessions.get(root.operationId());
        Handle handle = session == null ? null : session.activeHandle;
        if (handle == null) return PortResult.ok();
        closeSchematicCapability(handle);
        if (!handle.detachedFromChain) {
            boolean detached = session.controller.getUserTaskChain()
                    .detachForDurableTerminal(handle.task);
            if (!detached) return PortResult.failed("exact_root_terminal_detach_failed");
            session.controller.getUserTaskChain().clearDurableRoot(root, handle.task);
            session.controller.getStepExecutorAdapter().forgetDurableOperation(root.operationId());
            handle.detachedFromChain = true;
        }
        return PortResult.ok();
    }

    @Override
    public TerminalTruthCapture captureTerminalTruth(
            OperationGatedTask root,
            ChainTicketState target,
            String reasonToken,
            UUID deliveryId) {
        if (root == null || target == null || reasonToken == null || deliveryId == null) {
            return TerminalTruthCapture.retry("terminal_truth_capture_invalid");
        }
        Session session = sessions.get(root.operationId());
        Handle handle = session == null ? null : session.activeHandle;
        if (handle == null || !(handle.task instanceof SchematicBuildTask schematic)) {
            return TerminalTruthCapture.notApplicable();
        }
        SchematicBuildOutcome.Status status = switch (target) {
            case SUCCEEDED -> SchematicBuildOutcome.Status.SUCCESS;
            case CANCELLED -> SchematicBuildOutcome.Status.CANCELLED;
            case FAILED -> externalFailureStatus(reasonToken);
            default -> null;
        };
        if (status == null) return TerminalTruthCapture.retry("terminal_truth_status_invalid");
        SchematicBuildTruth truth = schematic.prepareExternalTerminalTruth(
                status, reasonToken, deliveryId);
        return truth == null
                ? TerminalTruthCapture.retry("terminal_truth_reconciliation_pending")
                : TerminalTruthCapture.ready(truth);
    }

    private static SchematicBuildOutcome.Status externalFailureStatus(String reasonToken) {
        String reason = reasonToken.toLowerCase(java.util.Locale.ROOT);
        if (reason.contains("chunk") || reason.contains("dimension")) {
            return SchematicBuildOutcome.Status.UNLOADED;
        }
        if (reason.contains("deadline") || reason.contains("timeout")) {
            return SchematicBuildOutcome.Status.TIMEOUT;
        }
        if (reason.contains("material") || reason.contains("inventory") || reason.contains("claim")) {
            return SchematicBuildOutcome.Status.RESOURCE_DEFICIT;
        }
        if (reason.contains("foreign") || reason.contains("protected") || reason.contains("lease")) {
            return SchematicBuildOutcome.Status.FOREIGN_CONFLICT;
        }
        if (reason.contains("unsafe")) return SchematicBuildOutcome.Status.UNSAFE;
        if (reason.contains("unsupported")) return SchematicBuildOutcome.Status.UNSUPPORTED;
        if (reason.contains("checkpoint") || reason.contains("persistence")
                || reason.contains("ticket") || reason.contains("callback")) {
            return SchematicBuildOutcome.Status.PERSISTENCE_FAILURE;
        }
        return SchematicBuildOutcome.Status.INTERNAL_FAILURE;
    }

    @Override
    public PortResult quiesce(PreparedTask task) {
        Session session = sessions.get(task.operationId());
        if (session == null) return PortResult.failed("quiesce_session_missing");
        session.controller.getBaritone().getPathingBehavior().forceCancel();
        session.controller.getBaritone().getInputOverrideHandler().clearAllKeys();
        return PortResult.ok();
    }

    @Override
    public TickResult tick(PreparedTask task) {
        Session session = sessions.get(task.operationId());
        Handle handle = session == null ? null : session.handles.get(task.opaqueHandleId());
        if (handle == null || session.activeHandle != handle) {
            return terminalTick(task, TickStatus.TERMINAL_FAILED, "active_handle_missing", null, 0L,
                    List.of(), List.of());
        }
        DurableStepOutcome outcome = handle.outcome.get();
        if (outcome == null) {
            if (handle.task instanceof RecoverableTaskInterruptSource source) {
                var signal = source.pendingRecoverableInterrupt().orElse(null);
                if (signal != null && !handle.recoverableInterruptScheduled) {
                    if (!signal.attemptId().equals(task.attemptId())) {
                        return terminalTick(task, TickStatus.TERMINAL_FAILED,
                                "recoverable_interrupt_identity_mismatch", null, 0L,
                                List.of(), List.of());
                    }
                    ChainResumeWorldRuntime runtime = worldRuntime;
                    var entry = runtime == null ? null : runtime.runtimes().get(task.operationId()).orElse(null);
                    if (entry == null) {
                        return terminalTick(task, TickStatus.TERMINAL_FAILED,
                                "recoverable_interrupt_runtime_missing", null, 0L,
                                List.of(), List.of());
                    }
                    entry.gate().close();
                    session.controller.getBaritone().getPathingBehavior().forceCancel();
                    session.controller.getBaritone().getInputOverrideHandler().clearAllKeys();
                    if (!session.controller.getUserTaskChain().prepareForDurableHandoff(
                            handle.task, TaskSuspensionCause.HIGHER_PRIORITY_CHAIN)) {
                        return terminalTick(task, TickStatus.TERMINAL_FAILED,
                                "recoverable_interrupt_checkpoint_failed", null, 0L,
                                List.of(), List.of());
                    }
                    handle.recoverableInterruptScheduled = true;
                    LifecycleDispatcher dispatcher = lifecycleDispatcher;
                    if (dispatcher == null) {
                        return terminalTick(task, TickStatus.TERMINAL_FAILED,
                                "recoverable_interrupt_runtime_missing", null, 0L,
                                List.of(), List.of());
                    }
                    session.controller.getWorld().getServer().execute(() ->
                            dispatcher.beginHandoffAsync(task.operationId(), signal.causeToken(),
                                            RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                                            System.currentTimeMillis())
                                    .whenComplete((result, failure) ->
                                            resolveHandoffCompletion(task.operationId(), result, failure)));
                    return new TickResult(TickStatus.PAUSED, task.operationId(), task.stepId(),
                            task.attemptId(), null, null, 0L, List.of(), List.of(),
                            "recoverable_interrupt_scheduled");
                }
            }
            ActiveTickAccounting accounting = accountActiveTick(task, handle.task,
                    session.controller.getUserTaskChain().getCurrentTask(), handle.unjournaledTicks);
            handle.unjournaledTicks = accounting.unjournaledTicks();
            return accounting.result();
        }
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] The original gated tick observed the completion.
        debugTerminalEvent(task.operationId(), "outcome_observed", "successful=" + outcome.successful(),
                "attempt=" + task.attemptId(), false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        long spent = Math.max(1L, handle.unjournaledTicks);
        handle.unjournaledTicks = 0L;
        ChainTicket ticket = worldRuntime == null ? null
                : worldRuntime.store().get(task.operationId()).orElse(null);
        if (ticket == null) {
            return terminalTick(task, TickStatus.TERMINAL_FAILED,
                    "terminal_ticket_missing", null, spent, List.of(), List.of());
        }
        SchematicBuildTruth terminalTruth = outcome.schematicTruth() == null
                ? null : outcome.schematicTruth().withDeliveryId(
                        ticket.identity().completionReceiptId());
        BoundaryEvidence evidence;
        try {
            evidence = completedBoundary(handle, ticket, outcome);
        } catch (RuntimeException unavailable) {
            evidence = null;
        }
        if (evidence == null) {
            boolean terminalOutcome = !outcome.successful()
                    || (task.kind() == TaskKind.ORIGINAL
                    && handle.contract.order() + 1 >= session.plan.steps().size());
            if (terminalOutcome) {
                return new TickResult(outcome.successful()
                        ? TickStatus.TERMINAL_SUCCEEDED : TickStatus.TERMINAL_FAILED,
                        task.operationId(), task.stepId(), task.attemptId(), null, null, spent,
                        List.of(), List.of(), outcome.successful() ? "succeeded" : outcome.controlledReason(),
                        terminalTruth);
            }
            return terminalTick(task, TickStatus.TERMINAL_FAILED,
                    "terminal_checkpoint_capture_failed", null, spent, List.of(), List.of());
        }
        StepBoundaryRecord boundary = evidence.boundary();
        leaveReservationStep(session, task);
        if (!outcome.successful()) {
            return terminalTick(task, TickStatus.TERMINAL_FAILED, outcome.controlledReason(), boundary,
                    spent, evidence.receipts(), evidence.fingerprints(), terminalTruth);
        }
        if (task.kind() != TaskKind.ORIGINAL) {
            return new TickResult(TickStatus.STEP_COMPLETED, task.operationId(), task.stepId(),
                    task.attemptId(), boundary, null, spent, evidence.receipts(),
                    evidence.fingerprints(), "recovery_action_complete");
        }
        int nextCursor = handle.contract.order() + 1;
        if (nextCursor >= session.plan.steps().size()) {
            return new TickResult(TickStatus.TERMINAL_SUCCEEDED, task.operationId(), task.stepId(),
                    task.attemptId(), boundary, null, spent, evidence.receipts(),
                    evidence.fingerprints(), "succeeded", terminalTruth);
        }
        StepRecoveryContract nextContract = contractAt(ticket, nextCursor);
        UUID nextAttempt = UUID.randomUUID();
        RecoveryCheckpoint nextCheckpoint = freshCheckpoint(ticket, nextContract, nextAttempt,
                ticket.recovery().retryBudget().remainingActiveTickBudget());
        DurableStepActivationHandoff activation;
        try {
            activation = DurableStepActivationHandoff.prepare(session.reservations, ticket,
                    handle.contract.stepId(), nextContract, nextAttempt);
        } catch (RuntimeException rejected) {
            return terminalTick(task, TickStatus.TERMINAL_FAILED,
                    "step_activation_prepare_failed", boundary, spent,
                    evidence.receipts(), evidence.fingerprints());
        }
        Preparation next = registerDeferredPrepared(
                session, ticket, nextContract, nextCheckpoint, activation);
        if (next.status() != Status.OK) {
            return terminalTick(task, TickStatus.TERMINAL_FAILED,
                    next.reasonToken(), boundary, spent, evidence.receipts(), evidence.fingerprints());
        }
        return new TickResult(TickStatus.STEP_COMPLETED, task.operationId(), task.stepId(),
                task.attemptId(), boundary, next.task(), spent, evidence.receipts(),
                evidence.fingerprints(), "step_completed");
    }

    static ActiveTickAccounting accountActiveTick(
            PreparedTask task,
            Task registeredRoot,
            Task currentUserTask,
            long unjournaledTicks
    ) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(registeredRoot, "registeredRoot");
        if (unjournaledTicks < 0L || unjournaledTicks >= ACTIVE_TICK_JOURNAL_INTERVAL) {
            throw new IllegalArgumentException("unjournaledTicks out of range");
        }
        if (registeredRoot != currentUserTask) {
            return new ActiveTickAccounting(unjournaledTicks,
                    new TickResult(TickStatus.PAUSED, task.operationId(), task.stepId(),
                            task.attemptId(), null, null, 0L, List.of(), List.of(),
                            "physical_root_suspended"));
        }
        long next = unjournaledTicks + 1L;
        if (next < ACTIVE_TICK_JOURNAL_INTERVAL) {
            return new ActiveTickAccounting(next,
                    new TickResult(TickStatus.RUNNING, task.operationId(), task.stepId(),
                            task.attemptId(), null, null, 0L, List.of(), List.of(), "running"));
        }
        return new ActiveTickAccounting(0L,
                new TickResult(TickStatus.RUNNING, task.operationId(), task.stepId(),
                        task.attemptId(), null, null, next, List.of(), List.of(), "running"));
    }

    @Override
    public HandoffCapture captureHandoff(ChainTicket ticket, PreparedTask task, String causeToken) {
        Session session = session(ticket);
        Handle handle = session == null ? null : session.handles.get(task.opaqueHandleId());
        if (handle == null || handle.task != session.controller.getUserTaskChain().getCurrentTask()) {
            return new HandoffCapture(Status.FAILED, null, "handoff_exact_root_missing");
        }
        if (handle.assignedBeforeFirstTickHandoff) {
            RecoveryCheckpoint current = ticket.checkpoint().current();
            if (current == null || current.phase() != RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                    || !current.attemptId().equals(task.attemptId())) {
                return new HandoffCapture(Status.FAILED, null,
                        "before_first_tick_checkpoint_mismatch");
            }
            return new HandoffCapture(Status.OK, ticket.checkpoint(),
                    "assigned_before_first_tick_captured");
        }
        LiveTaskRecoveryBridge bridge = bridgeFor(ticket, handle.contract.kind());
        if (bridge == null) {
            return new HandoffCapture(Status.FAILED, null, "live_recovery_bridge_missing");
        }
        LiveTaskRecoveryBridge.CaptureResult captured = bridge.capture(handle.task,
                new LiveTaskRecoveryBridge.CaptureRequest(ticket.operationId(),
                        ticket.identity().executionId(), handle.contract, task.checkpoint(),
                        ticket.budget().absoluteHardDeadlineEpochMs(),
                        ticket.recovery().retryBudget().remainingActiveTickBudget(), causeToken));
        if (captured.status() != LiveTaskRecoveryBridge.Status.OK) {
            return new HandoffCapture(Status.FAILED, null, captured.reasonToken());
        }
        ArrayList<ResourceReceipt> receipts = new ArrayList<>(ticket.checkpoint().receiptLedger());
        receipts.addAll(captured.receipts());
        ArrayList<String> fingerprints = new ArrayList<>(ticket.checkpoint().frozenIdentityFingerprints());
        fingerprints.addAll(captured.frozenIdentityFingerprints());
        ChainTicket.CheckpointGroup checkpoint = new ChainTicket.CheckpointGroup(
                ticket.checkpoint().originalResumeCursor(), ticket.checkpoint().originalResumeStepId(),
                ticket.checkpoint().lastStableBoundary(), captured.checkpoint(), ticket.state(),
                ticket.checkpoint().boundaryRecords(), receipts, fingerprints);
        return new HandoffCapture(Status.OK, checkpoint, "handoff_captured");
    }

    @Override
    public ReactionInstall installReaction(UUID operationId, String reactionKindToken) {
        Session session = sessions.get(operationId);
        boolean controlled = RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT
                .equals(reactionKindToken);
        if (session == null || (!controlled && session.interruptingChain == null)) {
            return new ReactionInstall(Status.FAILED, null, "reaction_chain_missing");
        }
        ReactionHandle handle = new ReactionHandle(operationId, UUID.randomUUID(), reactionKindToken);
        session.reactionHandle = handle;
        session.lastTerminalReaction = null;
        session.controlledReactionComplete = controlled;
        return new ReactionInstall(Status.OK, handle, "reaction_attested");
    }

    @Override
    public PortResult markReactionTerminal(ReactionHandle reaction) {
        Session session = sessions.get(reaction.operationId());
        if (session == null) {
            return PortResult.failed("reaction_identity_mismatch");
        }
        if (reaction.equals(session.lastTerminalReaction)) return PortResult.ok();
        if (!reaction.equals(session.reactionHandle)) return PortResult.failed("reaction_identity_mismatch");
        session.reactionHandle = null;
        session.interruptingChain = null;
        session.controlledReactionComplete = false;
        session.lastTerminalReaction = reaction;
        return PortResult.ok();
    }

    public boolean reactionIsComplete(UUID operationId) {
        Session session = sessions.get(operationId);
        return session != null && ((session.reactionHandle != null
                && (session.controlledReactionComplete
                || (session.interruptingChain != null && !session.interruptingChain.isActive())))
                || session.lastTerminalReaction != null);
    }

    @Override
    public PortResult clearDerivedAllocations(UUID operationId) {
        Session session = sessions.get(operationId);
        if (session == null) return PortResult.ok();
        leaveReservationStep(session, session.activeHandle == null ? null : session.activeHandle.prepared);
        return PortResult.ok();
    }

    @Override
    public CashInObservation observeForCashIn(ChainTicket ticket) {
        Session session = session(ticket);
        if (session == null) return failedObservation("cash_in_session_missing");
        ClaimBackedReservationService.RecountResult recount = session.reservations.recount();
        if (recount.status() != ClaimBackedReservationService.RecountStatus.FRESH) {
            return failedObservation(recount.status()
                    == ClaimBackedReservationService.RecountStatus.PERSIST_PENDING
                    ? "cash_in_recount_pending" : "cash_in_recount_failed");
        }
        ReconciliationReport report = recount.report();
        List<DesiredClaim> claims = session.reservations.desiredClaims();
        LinkedHashSet<com.player2.playerengine.agentic.resume.CustodyIdentity> custodies =
                new LinkedHashSet<>();
        claims.forEach(claim -> custodies.add(claim.custodyIdentity()));
        LiveCustodyObserver observer = new MinecraftLiveCustodyObserver(
                session.controller, new MinecraftResourceKeyAdapter());
        LiveClaimObservation raw = observer.observe(new LiveCustodyObserver.ObservationRequest(
                ticket.operationId(), report.observationEpoch(), List.copyOf(custodies)));
        for (LiveClaimObservation.CustodyContext context : raw.custodyContexts()) {
            if (context.state() == LiveClaimObservation.ContextState.UNAVAILABLE) {
                return failedObservation("cash_in_custody_unavailable");
            }
        }
        Map<ResourceKey, Long> liveCounts = new LinkedHashMap<>();
        for (LiveClaimObservation.ObservedStock stock : raw.stock()) {
            liveCounts.merge(stock.resource(), stock.units(),
                    (left, right) -> RecoverySchema.checkedAdd(left, right, "live stock"));
        }
        Set<String> verified = new HashSet<>();
        Set<String> replayCertified = new HashSet<>();
        for (StepRecoveryContract contract : ticket.plan().snapshot().steps()) {
            if (bridgeFor(ticket, contract.kind()) != null) replayCertified.add(contract.stepId());
        }
        Set<UUID> ambiguities = new HashSet<>();
        Map<UUID, RecoveryProgressFingerprint.WorldVerification> worldEffects = new LinkedHashMap<>();
        if (!report.ambiguities().isEmpty()) {
            ticket.plan().snapshot().steps().forEach(step -> {
                step.outputs().forEach(effect -> ambiguities.add(effect.effectId()));
                step.worldEffects().forEach(effect -> ambiguities.add(effect.effectId()));
            });
        }

        Map<String, RecoveryCheckpoint> latestByStep = new LinkedHashMap<>();
        Set<String> completedBoundaries = new HashSet<>();
        for (StepBoundaryRecord boundary : ticket.checkpoint().boundaryRecords()) {
            latestByStep.put(boundary.stepId(), boundary.checkpoint());
            if (boundary.kind() == StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE) {
                completedBoundaries.add(boundary.stepId());
            }
        }
        RecoveryCheckpoint currentCheckpoint = ticket.checkpoint().current();
        if (currentCheckpoint != null) {
            latestByStep.put(currentCheckpoint.activeStepId(), currentCheckpoint);
        }
        for (StepRecoveryContract contract : ticket.plan().snapshot().steps()) {
            RecoveryCheckpoint checkpoint = latestByStep.get(contract.stepId());
            if (checkpoint == null) continue;
            StepLiveEvidence evidence = reconcileLiveStep(
                    session, ticket, contract, checkpoint, liveCounts);
            if (evidence.status() == EvidenceStatus.WAITING_CONTEXT) {
                return failedObservation(evidence.reasonToken());
            }
            foldLiveEvidence(contract, checkpoint,
                    completedBoundaries.contains(contract.stepId()), evidence,
                    verified, ambiguities, worldEffects);
        }
        RecoveryPlanner.LiveObservation live = new RecoveryPlanner.LiveObservation(
                liveCounts, verified, replayCertified, ambiguities, worldEffects);
        // Live counts are validation evidence, not an executable reacquisition source.
        session.providers = RecoveryProvider.Registry.empty();
        return new CashInObservation(Status.OK, live, session.providers, claims, report,
                session.controller.getWorld().getServer().getTickCount(),
                ticket.recovery().nextEligibleTick(), "cash_in_observed");
    }

    private StepLiveEvidence reconcileLiveStep(
            Session session,
            ChainTicket ticket,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            Map<ResourceKey, Long> liveCounts
    ) {
        AgenticStepSpec frozenStep;
        try {
            frozenStep = wireStep(session, contract.order(), contract);
        } catch (RuntimeException invalid) {
            return StepLiveEvidence.ambiguous("cash_in_step_identity_drift");
        }
        LiveTaskRecoveryBridge bridge = bridgeFor(ticket, contract.kind());
        if (bridge == null) return StepLiveEvidence.ambiguous("cash_in_bridge_missing");
        try {
            RecoveryOverlay.ActionOutcome outcome;
            if (bridge instanceof GatherLooseItemsLiveTaskRecoveryBridge) {
                outcome = reconcileGather(session, ticket, frozenStep, contract, checkpoint, liveCounts);
            } else if (bridge instanceof MineBlockLiveTaskRecoveryBridge) {
                StepLiveEvidence mine = reconcileMine(
                        session, ticket, frozenStep, contract, checkpoint, liveCounts);
                if (mine.status() != EvidenceStatus.OBSERVED) return mine;
                outcome = mine.outcome();
            } else if (bridge instanceof SetupFarmLiveTaskRecoveryBridge farm) {
                StepLiveEvidence setup = reconcileFarm(
                        farm, session, ticket, frozenStep, contract, checkpoint);
                if (setup.status() != EvidenceStatus.OBSERVED) return setup;
                outcome = setup.outcome();
            } else if (bridge instanceof SmeltDeferredLiveTaskRecoveryBridge smelt) {
                StepLiveEvidence cooking = reconcileSmelt(
                        smelt, session, ticket, frozenStep, contract, checkpoint);
                if (cooking.status() != EvidenceStatus.OBSERVED) return cooking;
                outcome = cooking.outcome();
            } else {
                return StepLiveEvidence.ambiguous("cash_in_bridge_unsupported");
            }
            return StepLiveEvidence.observed(outcome);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return StepLiveEvidence.ambiguous("cash_in_checkpoint_invalid");
        }
    }

    private static RecoveryOverlay.ActionOutcome reconcileGather(
            Session session,
            ChainTicket ticket,
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            Map<ResourceKey, Long> liveCounts
    ) {
        GatherLooseItemsRecoveryAdapter.RestartSpec spec =
                GatherLooseItemsLiveTaskRecoveryBridge.decode(frozenStep, contract, checkpoint);
        long confirmed = spec.maximumItems() - spec.remainingItems();
        int confirmedStacks = spec.maximumStacks() - spec.remainingStacks();
        GatherLooseItemsRecoveryAdapter.Checkpoint local =
                new GatherLooseItemsRecoveryAdapter.Checkpoint(
                        GatherLooseItemsRecoveryAdapter.CHECKPOINT_VERSION,
                        ticket.operationId(), spec.itemFilters(), Math.round(spec.radius() * 1000.0),
                        Math.round(spec.settleSeconds() * 1000.0),
                        Math.round(spec.timeoutSeconds() * 1000.0), spec.maximumItems(),
                        spec.maximumStacks(), spec.freeInventoryIfFull(),
                        LiveTaskRecoverySupport.token(checkpoint.state(), "local_phase"),
                        confirmed, confirmedStacks, List.of(), checkpoint.hardDeadlineEpochMs(),
                        checkpoint.remainingActiveTickBudget());
        long inventory = matchingInventoryUnits(liveCounts, spec.itemFilters());
        long drops = 0L;
        Vec3 origin = session.controller.getEntity().position();
        for (ItemEntity entity : session.controller.getEntityTracker().getItemDropsWithin(
                origin, spec.radius(), value -> !value.isRemoved()
                        && matchesGatherFilter(value.getItem(), spec.itemFilters()))) {
            drops = RecoverySchema.checkedAdd(drops, entity.getItem().getCount(), "gather live drops");
        }
        return GatherLooseItemsRecoveryAdapter.reconcile(local,
                new GatherLooseItemsRecoveryAdapter.LiveObservation(true, inventory, drops));
    }

    private static StepLiveEvidence reconcileMine(
            Session session,
            ChainTicket ticket,
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            Map<ResourceKey, Long> liveCounts
    ) {
        MineBlockRecoveryAdapter.RestartSpec spec =
                MineBlockLiveTaskRecoveryBridge.decode(frozenStep, contract, checkpoint);
        MineBlockRecoveryAdapter.HarvestReceipt pending = spec.pendingHarvest();
        int priorMutated = spec.maximumBlocks() - spec.remainingBlocks();
        MineBlockRecoveryAdapter.Checkpoint local = new MineBlockRecoveryAdapter.Checkpoint(
                MineBlockRecoveryAdapter.CHECKPOINT_VERSION, ticket.operationId(),
                spec.targetBlockToken(), spec.maximumBlocks(), Math.round(spec.radius() * 1000.0),
                Math.round(spec.timeoutSeconds() * 1000.0), spec.toolAcquireMaximumContainers(),
                spec.toolAcquireClimbBudget(),
                LiveTaskRecoverySupport.token(checkpoint.state(), "local_phase"), priorMutated,
                LiveTaskRecoverySupport.count(checkpoint.state(), "credited_units"),
                pending == null ? List.of() : List.of(pending), checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
        boolean loaded = true;
        String blockId = null;
        String liveDimension = session.controller.getWorld().dimension().location().toString();
        Vec3 dropOrigin = session.controller.getEntity().position();
        if (pending != null) {
            if (!liveDimension.equals(pending.position().dimensionId())) {
                return StepLiveEvidence.waiting("cash_in_mine_dimension_unavailable");
            }
            BlockPos position = new BlockPos(
                    pending.position().x(), pending.position().y(), pending.position().z());
            loaded = session.controller.getWorld().hasChunkAt(position);
            if (!loaded) return StepLiveEvidence.waiting("cash_in_mine_chunk_unloaded");
            ResourceLocation liveBlock = BuiltInRegistries.BLOCK.getKey(
                    session.controller.getWorld().getBlockState(position).getBlock());
            blockId = liveBlock == null ? null : liveBlock.toString();
            dropOrigin = Vec3.atCenterOf(position);
        }
        List<ResourceKey> outputs = pending != null && pending.outputItemId() != null
                ? List.of(ResourceKey.simple("minecraft:item", pending.outputItemId()))
                : contract.outputs().stream()
                .flatMap(effect -> effect.selector().species().stream()).distinct().toList();
        long inventory = matchingUnits(liveCounts, outputs);
        long drops = matchingDropUnits(session, dropOrigin, Math.max(2.0, spec.radius()), outputs);
        RecoveryOverlay.ActionOutcome outcome = MineBlockRecoveryAdapter.reconcile(local,
                new MineBlockRecoveryAdapter.LiveObservation(
                        true, liveDimension, loaded, blockId, inventory, drops, null));
        return StepLiveEvidence.observed(outcome);
    }

    private static StepLiveEvidence reconcileSmelt(
            SmeltDeferredLiveTaskRecoveryBridge bridge,
            Session session,
            ChainTicket ticket,
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint
    ) {
        LiveTaskRecoveryBridge.ReconstructionRequest request =
                new LiveTaskRecoveryBridge.ReconstructionRequest(
                        frozenStep, contract, checkpoint, session.context);
        SmeltDeferredRecoveryAdapter.Checkpoint local = bridge.decode(request);
        String liveDimension = session.controller.getWorld().dimension().location().toString();
        if (!liveDimension.equals(local.furnace().dimensionId())) {
            return StepLiveEvidence.waiting("cash_in_smelt_dimension_unavailable");
        }
        BlockPos furnacePos = new BlockPos(
                local.furnace().x(), local.furnace().y(), local.furnace().z());
        if (!session.controller.getWorld().hasChunkAt(furnacePos)) {
            return StepLiveEvidence.waiting("cash_in_smelt_chunk_unloaded");
        }
        String furnaceType = registryId(session.controller.getWorld().getBlockState(furnacePos).getBlock());
        String inputId = null;
        long inputUnits = 0L;
        String outputId = null;
        long outputUnits = 0L;
        if (session.controller.getWorld().getBlockEntity(furnacePos)
                instanceof AbstractFurnaceBlockEntity furnace) {
            ItemStack input = furnace.getItem(FurnaceStateReader.SLOT_INPUT);
            ItemStack output = furnace.getItem(FurnaceStateReader.SLOT_RESULT);
            inputId = input.isEmpty() ? null : registryId(input.getItem());
            inputUnits = input.isEmpty() ? 0L : input.getCount();
            outputId = output.isEmpty() ? null : registryId(output.getItem());
            outputUnits = output.isEmpty() ? 0L : output.getCount();
        }
        long reconciledCredits = 0L;
        for (CreditIntent intent : ticket.claims().creditIntents()) {
            if (intent.stepId().equals(contract.stepId())
                    && intent.state() == CreditIntent.State.RECONCILED) {
                reconciledCredits = RecoverySchema.checkedAdd(
                        reconciledCredits, intent.units(), "smelt reconciled credits");
            }
        }
        long creditedSinceCheckpoint = Math.max(
                0L, reconciledCredits - local.collectedOutputUnits());
        RecoveryOverlay.ActionOutcome outcome = SmeltDeferredRecoveryAdapter.reconcile(local,
                new SmeltDeferredRecoveryAdapter.LiveObservation(
                        true, true, furnaceType, local.recipeEvidence().semanticFingerprint(),
                        inputId, inputUnits, outputId, outputUnits, creditedSinceCheckpoint));
        return StepLiveEvidence.observed(outcome);
    }

    private static StepLiveEvidence reconcileFarm(
            SetupFarmLiveTaskRecoveryBridge bridge,
            Session session,
            ChainTicket ticket,
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint
    ) {
        SetupFarmRecoveryAdapter.RestartSpec spec =
                SetupFarmLiveTaskRecoveryBridge.decode(frozenStep, contract, checkpoint);
        String liveDimension = session.controller.getWorld().dimension().location().toString();
        if (!liveDimension.equals(spec.exactCenter().dimensionId())) {
            return StepLiveEvidence.waiting("cash_in_farm_dimension_unavailable");
        }
        SetupFarmRecoveryAdapter.Checkpoint local = new SetupFarmRecoveryAdapter.Checkpoint(
                SetupFarmRecoveryAdapter.CHECKPOINT_VERSION, ticket.operationId(),
                spec.commandAnchor(), spec.exactCenter(), spec.preparedWaypointId(),
                spec.lastPhaseToken(), false, spec.plannedMutationUnits(), spec.settledMutations(),
                spec.pendingMutation(), checkpoint.hardDeadlineEpochMs(),
                checkpoint.remainingActiveTickBudget());
        SetupFarmRecoveryAdapter.LiveObservation live = bridge.observeLive(
                ticket.operationId(), checkpoint, session.controller);
        if (live.mutations().stream().anyMatch(value -> !value.loaded())) {
            return StepLiveEvidence.waiting("cash_in_farm_chunk_unloaded");
        }
        return StepLiveEvidence.observed(SetupFarmRecoveryAdapter.reconcile(local, live));
    }

    static void foldLiveEvidence(
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            boolean durableBoundaryComplete,
            StepLiveEvidence evidence,
            Set<String> verified,
            Set<UUID> ambiguities,
            Map<UUID, RecoveryProgressFingerprint.WorldVerification> worldEffects
    ) {
        RecoveryOverlay.ActionOutcome outcome = evidence.outcome();
        if (outcome instanceof RecoveryOverlay.AmbiguityTerminal) {
            contract.outputs().forEach(effect -> ambiguities.add(effect.effectId()));
            contract.worldEffects().forEach(effect -> {
                ambiguities.add(effect.effectId());
                worldEffects.put(effect.effectId(),
                        RecoveryProgressFingerprint.WorldVerification.AMBIGUOUS);
            });
            return;
        }
        boolean fullyVerified = outcome instanceof RecoveryOverlay.ReplayVerifiedRemainder replay
                && replay.remainingUnits() == 0L;
        if (fullyVerified && (durableBoundaryComplete
                || checkpoint.phase() == RecoveryCheckpoint.Phase.COMPLETE)) {
            verified.add(contract.stepId());
        }
        RecoveryProgressFingerprint.WorldVerification world = fullyVerified
                ? RecoveryProgressFingerprint.WorldVerification.VERIFIED
                : RecoveryProgressFingerprint.WorldVerification.MISSING;
        contract.worldEffects().forEach(effect -> worldEffects.put(effect.effectId(), world));
    }

    private static long matchingInventoryUnits(
            Map<ResourceKey, Long> liveCounts, List<String> filters) {
        long total = 0L;
        for (Map.Entry<ResourceKey, Long> entry : liveCounts.entrySet()) {
            if (matchesGatherFilter(entry.getKey().resourceId(), filters)) {
                total = RecoverySchema.checkedAdd(total, entry.getValue(), "gather live inventory");
            }
        }
        return total;
    }

    private static long matchingUnits(Map<ResourceKey, Long> liveCounts, List<ResourceKey> keys) {
        long total = 0L;
        for (ResourceKey key : keys) {
            total = RecoverySchema.checkedAdd(
                    total, liveCounts.getOrDefault(key, 0L), "matching live inventory");
        }
        return total;
    }

    private static long matchingDropUnits(
            Session session, Vec3 origin, double radius, List<ResourceKey> keys) {
        Set<String> ids = keys.stream().map(ResourceKey::resourceId).collect(
                java.util.stream.Collectors.toUnmodifiableSet());
        long total = 0L;
        for (ItemEntity entity : session.controller.getEntityTracker().getItemDropsWithin(
                origin, radius, value -> !value.isRemoved()
                        && ids.contains(registryId(value.getItem().getItem())))) {
            total = RecoverySchema.checkedAdd(total, entity.getItem().getCount(), "matching live drops");
        }
        return total;
    }

    private static boolean matchesGatherFilter(ItemStack stack, List<String> filters) {
        return !stack.isEmpty() && matchesGatherFilter(registryId(stack.getItem()), filters);
    }

    private static boolean matchesGatherFilter(String itemId, List<String> filters) {
        String normalized = itemId.toLowerCase(java.util.Locale.ROOT);
        String path = normalized.contains(":")
                ? normalized.substring(normalized.indexOf(':') + 1) : normalized;
        for (String filter : filters) {
            String value = filter.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains(value) || value.contains(normalized)
                    || path.contains(value) || value.contains(path)) return true;
        }
        return false;
    }

    private static String registryId(Object value) {
        ResourceLocation id;
        if (value instanceof net.minecraft.world.item.Item item) {
            id = BuiltInRegistries.ITEM.getKey(item);
        } else if (value instanceof net.minecraft.world.level.block.Block block) {
            id = BuiltInRegistries.BLOCK.getKey(block);
        } else {
            throw new IllegalArgumentException("unsupported registry value");
        }
        return id == null ? "minecraft:air" : id.toString();
    }

    private Preparation prepareOriginal(
            Session session,
            ChainTicket ticket,
            int cursor,
            UUID attemptId,
            RecoveryCheckpoint checkpoint
    ) {
        StepRecoveryContract contract = contractAt(ticket, cursor);
        AgenticStepSpec step = wireStep(session, cursor, contract);
        enterReservationStep(session, ticket.operationId(), contract.stepId(), attemptId);
        if (!bindCreditContext(session, ticket, contract, null)) {
            leaveReservationStep(session, null);
            return Preparation.failed("smelt_credit_context_invalid");
        }
        Task task;
        if (SchematicBuildRecoveryContract.STEP_KIND.equals(contract.kind())) {
            LiveTaskRecoveryBridge registered = bridgeFor(ticket, contract.kind());
            if (!(registered instanceof SchematicBuildLiveTaskRecoveryBridge schematic)) {
                leaveReservationStep(session, null);
                return Preparation.failed("schematic_live_recovery_bridge_missing");
            }
            SchematicMaterialAuthorityView materialAuthority =
                    SchematicMaterialAuthorityView.beforeClaims(
                            ticket.operationId(), session.reservations.desiredClaims(),
                            session.reservations.allocationEpoch());
            SchematicBuildLiveTaskRecoveryBridge.ReconstructionResult created = schematic.createInitial(
                    step, contract, checkpoint, session.context, session.reservations,
                    materialAuthority, ticket.operationId(),
                    ticket.identity().executionId(),
                    ticket.identity().completionReceiptId());
            task = created.status() == LiveTaskRecoveryBridge.Status.OK ? created.task() : null;
            if (task == null) {
                leaveReservationStep(session, null);
                return Preparation.failed(created.reasonToken());
            }
        } else {
            task = taskFactories.createTask(step, session.context).orElse(null);
        }
        if (task == null) {
            leaveReservationStep(session, new PreparedTask(ticket.operationId(),
                    ticket.identity().executionId(), contract.stepId(), attemptId, UUID.randomUUID(),
                    TaskKind.ORIGINAL, checkpoint));
            return Preparation.failed("physical_task_factory_missing");
        }
        return registerPrepared(session, ticket, task, contract, checkpoint, TaskKind.ORIGINAL);
    }

    private Preparation registerPrepared(
            Session session,
            ChainTicket ticket,
            Task task,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            TaskKind kind
    ) {
        UUID handleId = UUID.randomUUID();
        PreparedTask prepared = new PreparedTask(ticket.operationId(), ticket.identity().executionId(),
                contract.stepId(), checkpoint.attemptId(), handleId, kind, checkpoint);
        Handle handle = new Handle(prepared, task, contract);
        session.handles.put(handleId, handle);
        return Preparation.ok(prepared);
    }

    private Preparation registerDeferredPrepared(
            Session session,
            ChainTicket ticket,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            DurableStepActivationHandoff activation
    ) {
        UUID handleId = UUID.randomUUID();
        PreparedTask prepared = new PreparedTask(ticket.operationId(), ticket.identity().executionId(),
                contract.stepId(), checkpoint.attemptId(), handleId, TaskKind.ORIGINAL, checkpoint);
        Handle handle = new Handle(prepared, null, contract);
        handle.stepActivation = Objects.requireNonNull(activation, "activation");
        session.handles.put(handleId, handle);
        return Preparation.ok(prepared);
    }

    private void enterReservationStep(Session session, UUID operationId, String stepId, UUID attemptId) {
        if (session.activeReservationAttempt != null) {
            session.context.leaveDurableReservationStep(operationId,
                    session.activeReservationStep, session.activeReservationAttempt);
        }
        session.context.enterDurableReservationStep(operationId, stepId, attemptId);
        session.activeReservationStep = stepId;
        session.activeReservationAttempt = attemptId;
    }

    private void leaveReservationStep(Session session, PreparedTask task) {
        if (session.activeReservationAttempt == null) return;
        if (task != null && (!task.stepId().equals(session.activeReservationStep)
                || !task.attemptId().equals(session.activeReservationAttempt))) return;
        session.context.leaveDurableReservationStep(session.operationId,
                session.activeReservationStep, session.activeReservationAttempt);
        session.activeReservationStep = null;
        session.activeReservationAttempt = null;
    }

    private boolean bindCreditContext(
            Session session,
            ChainTicket ticket,
            StepRecoveryContract contract,
            CreditIntent persisted
    ) {
        if (!AgenticSchemas.STEP_SMELT_ITEMS.equals(contract.kind())) return true;
        if (contract.outputs().size() != 1) return false;
        UUID outputEffectId = contract.outputs().get(0).effectId();
        UUID receiptId = persisted == null
                ? RecoveryIds.semanticId("playerengine:smelt_credit_receipt",
                        ticket.operationId().toString(), contract.stepId(), outputEffectId.toString())
                : persisted.receiptId();
        if (persisted != null && !persisted.outputEffectId().equals(outputEffectId)) return false;
        session.context.reservations().bindCurrentCreditContext(
                ticket.identity().executionId(), outputEffectId, receiptId, faults);
        return true;
    }

    private static CreditIntent pendingCredit(ChainTicket ticket, StepRecoveryContract contract) {
        if (!AgenticSchemas.STEP_SMELT_ITEMS.equals(contract.kind())) return null;
        List<CreditIntent> matches = ticket.claims().creditIntents().stream()
                .filter(intent -> intent.stepId().equals(contract.stepId()))
                .filter(intent -> intent.state() != CreditIntent.State.RECONCILED)
                .toList();
        if (matches.size() > 1) throw new IllegalStateException("multiple pending credit intents");
        return matches.isEmpty() ? null : matches.get(0);
    }

    static List<EffectIntent> pendingDebits(ChainTicket ticket, StepRecoveryContract contract) {
        if (!AgenticSchemas.STEP_SMELT_ITEMS.equals(contract.kind())) return List.of();
        List<EffectIntent> matches = ticket.claims().effectIntents().stream()
                .filter(intent -> intent.stepId().equals(contract.stepId()))
                .filter(intent -> intent.state() == EffectIntent.State.PREPARED)
                .sorted(java.util.Comparator
                        .comparingInt(MinecraftChainResumeRuntimePort::destinationSlot)
                        .thenComparing(intent -> intent.claimId().toString()))
                .toList();
        if (matches.size() > 2) {
            throw new IllegalStateException("too many pending smelt debit intents");
        }
        return matches;
    }

    private static int destinationSlot(EffectIntent intent) {
        List<com.player2.playerengine.agentic.resume.CustodyTransferJournal.SlotPlan> slots =
                intent.transferJournal().destinationSlots();
        return slots.size() == 1 ? slots.get(0).slot() : Integer.MAX_VALUE;
    }

    static UUID pendingTransferAttempt(
            CreditIntent credit,
            List<EffectIntent> debits,
            UUID fallback
    ) {
        Objects.requireNonNull(debits, "debits");
        UUID selected = credit == null ? null : credit.attemptId();
        for (EffectIntent debit : debits) {
            Objects.requireNonNull(debit, "debit");
            if (selected == null) {
                selected = debit.attemptId();
            } else if (!selected.equals(debit.attemptId())) {
                throw new IllegalStateException("pending smelt transfer attempts disagree");
            }
        }
        return selected == null ? Objects.requireNonNull(fallback, "fallback") : selected;
    }

    private static boolean attachDebits(Task task, List<EffectIntent> persisted) {
        if (persisted.isEmpty()) return true;
        if (!(task instanceof SmeltDeferredTask smelt)) return false;
        return attachDebits(persisted,
                intent -> smelt.attachPersistedDurableDebit(intent).attached());
    }

    static boolean attachDebits(
            List<EffectIntent> persisted,
            java.util.function.Predicate<EffectIntent> attachment
    ) {
        Objects.requireNonNull(persisted, "persisted");
        Objects.requireNonNull(attachment, "attachment");
        for (EffectIntent intent : persisted) {
            if (!attachment.test(intent)) return false;
        }
        return true;
    }

    private static boolean attachCredit(Task task, CreditIntent persisted) {
        if (persisted == null) return true;
        return task instanceof SmeltDeferredTask smelt
                && smelt.attachPersistedDurableCredit(persisted).attached();
    }

    private Session session(ChainTicket ticket) {
        Session session = sessions.get(ticket.operationId());
        return session != null && session.botId.equals(ticket.botUuid()) ? session : null;
    }

    private LiveTaskRecoveryBridge bridgeFor(ChainTicket ticket, String kind) {
        if (ticket != null && SchematicBuildRecoveryContract.STEP_KIND.equals(kind)) {
            LiveTaskRecoveryBridge direct = schematicBridges.get(ticket.operationId());
            if (direct != null) return direct;
        }
        return recoveryBridges.find(kind).orElse(null);
    }

    private static StepRecoveryContract contractAt(ChainTicket ticket, int cursor) {
        if (cursor < 0 || cursor >= ticket.plan().snapshot().steps().size()) {
            throw new IllegalArgumentException("ticket cursor out of bounds");
        }
        return ticket.plan().snapshot().steps().get(cursor);
    }

    private static AgenticStepSpec wireStep(Session session, int cursor, StepRecoveryContract contract) {
        AgenticStepSpec step = session.plan.steps().get(cursor);
        if (step == null || !contract.stepId().equals(step.id()) || !contract.kind().equals(step.kind())) {
            throw new IllegalStateException("wire/frozen step identity drift");
        }
        return step;
    }

    private static RecoveryCheckpoint freshCheckpoint(
            ChainTicket ticket,
            StepRecoveryContract contract,
            UUID attemptId,
            long remainingTicks
    ) {
        return new RecoveryCheckpoint(UUID.randomUUID(), contract.order(), contract.stepId(),
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                ticket.budget().absoluteHardDeadlineEpochMs(), remainingTicks,
                contract.checkpointCodecId(), contract.codecVersion(),
                contract.canonicalArgs(), List.of());
    }

    private static RecoveryCheckpoint copyAttempt(
            RecoveryCheckpoint source,
            int cursor,
            String stepId,
            UUID attemptId,
            long remainingTicks
    ) {
        return new RecoveryCheckpoint(UUID.randomUUID(), cursor, stepId,
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                source.hardDeadlineEpochMs(), remainingTicks, source.checkpointCodecId(),
                source.checkpointCodecVersion(), source.state(), source.settledReceipts());
    }

    /** Rebinds the retained schematic checkpoint before the exact selected task attempt is built. */
    private static RecoveryCheckpoint reboundSchematicCheckpoint(
            RecoveryCheckpoint persisted,
            int cursor,
            String stepId,
            UUID attemptId,
            long remainingTicks
    ) {
        // Rebind only the selected attempt identity.  Preserve the persisted phase/state so a
        // post-claim BUILD_LAYER/VERIFY/CLEAN/FINALIZE resume cannot be downgraded to admission.
        return new RecoveryCheckpoint(UUID.randomUUID(), cursor, stepId, persisted.phase(), attemptId,
                persisted.hardDeadlineEpochMs(), remainingTicks, persisted.checkpointCodecId(),
                persisted.checkpointCodecVersion(), persisted.state(), persisted.settledReceipts());
    }

    private static RecoveryCheckpoint checkpointForAction(
            ChainTicket ticket,
            StepRecoveryContract contract,
            RecoveryOverlay.Action action,
            RecoveryCheckpoint.Phase phase
    ) {
        Map<String, TypedValue> state = Map.of(
                "action", new TypedValue.TokenValue(action.actionId().toString()),
                "kind", new TypedValue.TokenValue(action instanceof RecoveryOverlay.ReplayAction
                        ? "replay" : "reacquire"));
        return new RecoveryCheckpoint(UUID.randomUUID(), contract.order(), contract.stepId(), phase,
                action.attemptId(), action.hardDeadlineEpochMs(), action.remainingActiveTickBudget(),
                contract.checkpointCodecId(), contract.codecVersion(), state, List.of());
    }

    @Override
    public TickResult retryTerminalBoundary(PreparedTask task, TickResult pending) {
        Session session = sessions.get(task.operationId());
        Handle handle = session == null ? null : session.handles.get(task.opaqueHandleId());
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Passive eligibility for the existing bookkeeping retry.
        if (pending != null) debugTerminalEvent(task.operationId(), "retry_guard",
                "activeHandle=" + (handle != null && session.activeHandle == handle)
                        + " preparedMatch=" + (handle != null && task.equals(handle.prepared))
                        + " pendingTerminal=" + pending.status().isTerminal()
                        + " boundaryPresent=" + (pending.boundary() != null)
                        + " operationMatch=" + task.operationId().equals(pending.operationId())
                        + " stepMatch=" + task.stepId().equals(pending.stepId())
                        + " attemptMatch=" + task.attemptId().equals(pending.attemptId()), "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        if (handle == null || session.activeHandle != handle || !task.equals(handle.prepared)
                || !pending.status().isTerminal() || pending.boundary() != null
                || !task.operationId().equals(pending.operationId())
                || !task.stepId().equals(pending.stepId())
                || !task.attemptId().equals(pending.attemptId())) return pending;
        DurableStepOutcome outcome = handle.outcome.get();
        ChainTicket ticket = worldRuntime == null ? null
                : worldRuntime.store().get(task.operationId()).orElse(null);
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Distinguish missing outcome/ticket from capture refusal.
        debugTerminalEvent(task.operationId(), "retry_outcome", "outcomePresent=" + (outcome != null)
                        + " ticketPresent=" + (ticket != null) + " successMatches=" + (outcome != null
                        && outcome.successful() == (pending.status() == TickStatus.TERMINAL_SUCCEEDED)), "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        if (outcome == null || ticket == null
                || outcome.successful() != (pending.status() == TickStatus.TERMINAL_SUCCEEDED)) return pending;
        BoundaryEvidence evidence = completedBoundary(handle, ticket, outcome);
        if (evidence == null) return pending;
        leaveReservationStep(session, task);
        return new TickResult(pending.status(), pending.operationId(), pending.stepId(),
                pending.attemptId(), evidence.boundary(), null, pending.activeTicksConsumed(),
                evidence.receipts(), evidence.fingerprints(), pending.reasonToken(), pending.terminalTruth());
    }

    private BoundaryEvidence completedBoundary(
            Handle handle, ChainTicket ticket, DurableStepOutcome outcome) {
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Observe failures without changing their propagation.
        try {
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        LiveTaskRecoveryBridge bridge = bridgeFor(ticket, handle.contract.kind());
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Capture entry prerequisites.
        debugTerminalEvent(ticket.operationId(), "bridge", bridge == null ? "bridge_missing" : "bridge_present",
                "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        if (bridge == null) return null;
        RecoveryCheckpoint before = ticket.checkpoint().current();
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Exact checkpoint and attempt identity, never checkpoint contents.
        debugTerminalEvent(ticket.operationId(), "checkpoint", "present=" + (before != null)
                        + " checkpointMatch=" + (before != null
                        && before.checkpointId().equals(handle.prepared.checkpoint().checkpointId()))
                        + " attemptMatch=" + (before != null && before.attemptId().equals(handle.prepared.attemptId())),
                "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        if (before == null || !before.checkpointId().equals(handle.prepared.checkpoint().checkpointId())
                || !before.attemptId().equals(handle.prepared.attemptId())) return null;
        if (bridge instanceof SchematicBuildLiveTaskRecoveryBridge schematic) {
            Session session = sessions.get(ticket.operationId());
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Separate missing session from material refresh refusal.
            debugTerminalEvent(ticket.operationId(), "material_session",
                    session == null ? "session_missing" : "session_present", "", false);
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
            if (session == null) return null;
            boolean terminalCapture = !outcome.successful()
                    || (handle.prepared.kind() == TaskKind.ORIGINAL
                    && handle.contract.order() + 1 >= session.plan.steps().size());
            SchematicMaterialAuthorityView.RehydrateResult refreshed = terminalCapture
                    ? SchematicMaterialAuthorityView.rehydrateForTerminalCapture(
                            ticket.operationId(), session.reservations, ticket.claims(), before, outcome.successful())
                    : SchematicMaterialAuthorityView.rehydrate(
                            ticket.operationId(), session.reservations, ticket.claims(), before);
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Preserve short-circuiting and evaluate the existing update once.
            debugTerminalEvent(ticket.operationId(), "material_refresh",
                    "status=" + refreshed.status() + " reason=" + refreshed.reasonToken(), "", false);
            boolean debugMaterialUpdated = refreshed.ready()
                    && schematic.updateMaterialAuthority(ticket.operationId(), refreshed.view());
            debugTerminalEvent(ticket.operationId(), "material_update",
                    !refreshed.ready() ? "not_attempted" : debugMaterialUpdated ? "accepted" : "rejected", "", false);
            if (!debugMaterialUpdated) return null;
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
            // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Request-owned operation identity shares the existing cap and terminal gate.
            schematic.debugObserveCaptureFailures((operationId, failure) ->
                    debugTerminalFailure(operationId, "capture_exception", failure));
            // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        }
        LiveTaskRecoveryBridge.CaptureResult captured = bridge.capture(handle.task,
                new LiveTaskRecoveryBridge.CaptureRequest(ticket.operationId(),
                        ticket.identity().executionId(), handle.contract, before,
                        ticket.budget().absoluteHardDeadlineEpochMs(),
                        ticket.recovery().retryBudget().remainingActiveTickBudget(),
                        "terminal_completion"));
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Observe the one production capture result.
        debugTerminalEvent(ticket.operationId(), "capture", "status=" + (captured == null ? "absent" : captured.status())
                + " reason=" + (captured == null || captured.reasonToken() == null ? "none" : captured.reasonToken()), "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        BoundaryEvidence evidence = terminalBoundary(handle.prepared, handle.contract,
                ticket, outcome, captured, handle.boundarySequence);
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Boundary construction accepted or absent.
        debugTerminalEvent(ticket.operationId(), "boundary", evidence == null ? "absent" : "accepted", "", false);
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
        if (evidence != null) handle.boundarySequence++;
        return evidence;
        // [DEBUG-INSTR:schematic-terminal-handoff-2026-09-22] Class and one project frame only, then rethrow the identical failure.
        } catch (RuntimeException debugFailure) {
            debugTerminalFailure(ticket.operationId(), "boundary_exception", debugFailure);
            throw debugFailure;
        }
        // [/DEBUG-INSTR:schematic-terminal-handoff-2026-09-22]
    }

    static BoundaryEvidence terminalBoundary(
            PreparedTask prepared,
            StepRecoveryContract contract,
            ChainTicket ticket,
            DurableStepOutcome outcome,
            LiveTaskRecoveryBridge.CaptureResult captured,
            long boundarySequence
    ) {
        if (captured.status() != LiveTaskRecoveryBridge.Status.OK) return null;
        RecoveryCheckpoint before = prepared.checkpoint();
        RecoveryCheckpoint raw = captured.checkpoint();
        boolean preEffectFailure = !outcome.successful()
                && SchematicBuildRecoveryContract.STEP_KIND.equals(contract.kind())
                && !SchematicMaterialAuthorityView.requiresPostClaimAuthority(raw)
                && !SchematicMaterialAuthorityView.requiresPostClaimAuthority(before)
                && ticket.checkpoint().current() != null
                && !SchematicMaterialAuthorityView.requiresPostClaimAuthority(
                        ticket.checkpoint().current())
                && raw.settledReceipts().isEmpty() && captured.receipts().isEmpty()
                && ticket.checkpoint().receiptLedger().isEmpty()
                && ticket.claims().effectIntents().isEmpty()
                && ticket.claims().creditIntents().isEmpty()
                && ticket.claims().desiredClaims().stream().allMatch(claim ->
                        claim.reconciledUnits() == 0L
                                && (claim.lifecycle() == DesiredClaim.DurableLifecycle.PLANNED
                                || claim.lifecycle() == DesiredClaim.DurableLifecycle.DUE));
        if ((!preEffectFailure && raw.phase() != RecoveryCheckpoint.Phase.COMPLETE)
                || !outcome.operationId().equals(prepared.operationId())
                || !outcome.stepId().equals(prepared.stepId())
                || !outcome.attemptId().equals(prepared.attemptId())
                || raw.cursor() != before.cursor()
                || !raw.activeStepId().equals(before.activeStepId())
                || !raw.attemptId().equals(before.attemptId())) return null;
        LinkedHashSet<ResourceReceipt> settled = new LinkedHashSet<>(raw.settledReceipts());
        settled.addAll(captured.receipts());
        RecoveryCheckpoint complete = new RecoveryCheckpoint(raw.checkpointId(), raw.cursor(),
                raw.activeStepId(), raw.phase(), raw.attemptId(), raw.hardDeadlineEpochMs(),
                raw.remainingActiveTickBudget(), raw.checkpointCodecId(),
                raw.checkpointCodecVersion(), raw.state(), List.copyOf(settled));
        StepBoundaryRecord boundary = new StepBoundaryRecord(UUID.randomUUID(), boundarySequence,
                before.activeStepId(), before.cursor(), preEffectFailure
                        ? StepBoundaryRecord.BoundaryKind.BEFORE_STEP
                        : StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE,
                complete, sha256(prepared.operationId() + ":" + before.activeStepId()
                        + ":" + before.attemptId()
                        + (preEffectFailure ? ":pre_effect_failure" : ":verified")));
        return new BoundaryEvidence(boundary, captured.receipts(),
                captured.frozenIdentityFingerprints());
    }

    private static TickResult terminalTick(
            PreparedTask task,
            TickStatus status,
            String reason,
            StepBoundaryRecord boundary,
            long spent,
            List<ResourceReceipt> receipts,
            List<String> fingerprints
    ) {
        StepBoundaryRecord checked = boundary == null
                ? syntheticBoundary(task) : boundary;
        return new TickResult(status, task.operationId(), task.stepId(), task.attemptId(),
                checked, null, spent, receipts, fingerprints, boundedReason(reason));
    }

    static TickResult terminalTick(
            PreparedTask task,
            TickStatus status,
            String reason,
            StepBoundaryRecord boundary,
            long spent,
            List<ResourceReceipt> receipts,
            List<String> fingerprints,
            SchematicBuildTruth terminalTruth
    ) {
        StepBoundaryRecord checked = boundary == null
                ? syntheticBoundary(task) : boundary;
        return new TickResult(status, task.operationId(), task.stepId(), task.attemptId(),
                checked, null, spent, receipts, fingerprints, boundedReason(reason), terminalTruth);
    }

    private static RecoveryCheckpoint persistedCheckpoint(
            ChainTicket ticket,
            StepRecoveryContract contract
    ) {
        List<StepBoundaryRecord> boundaries = ticket.checkpoint().boundaryRecords();
        for (int index = boundaries.size() - 1; index >= 0; index--) {
            RecoveryCheckpoint checkpoint = boundaries.get(index).checkpoint();
            if (checkpoint.cursor() == contract.order()
                    && checkpoint.activeStepId().equals(contract.stepId())) return checkpoint;
        }
        RecoveryCheckpoint current = ticket.checkpoint().current();
        return current != null && current.cursor() == contract.order()
                && current.activeStepId().equals(contract.stepId()) ? current : null;
    }

    record BoundaryEvidence(
            StepBoundaryRecord boundary,
            List<ResourceReceipt> receipts,
            List<String> fingerprints
    ) { }

    enum EvidenceStatus { OBSERVED, WAITING_CONTEXT, AMBIGUOUS }

    record StepLiveEvidence(
            EvidenceStatus status,
            RecoveryOverlay.ActionOutcome outcome,
            String reasonToken
    ) {
        StepLiveEvidence {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "live evidence reason");
            if ((status == EvidenceStatus.WAITING_CONTEXT) == (outcome != null)) {
                throw new IllegalArgumentException("live evidence status/outcome mismatch");
            }
        }

        static StepLiveEvidence observed(RecoveryOverlay.ActionOutcome outcome) {
            return new StepLiveEvidence(EvidenceStatus.OBSERVED,
                    Objects.requireNonNull(outcome, "outcome"), "cash_in_live_observed");
        }

        static StepLiveEvidence waiting(String reasonToken) {
            return new StepLiveEvidence(EvidenceStatus.WAITING_CONTEXT, null, reasonToken);
        }

        static StepLiveEvidence ambiguous(String reasonToken) {
            return new StepLiveEvidence(EvidenceStatus.AMBIGUOUS,
                    new RecoveryOverlay.AmbiguityTerminal(reasonToken), reasonToken);
        }
    }

    private static StepBoundaryRecord syntheticBoundary(PreparedTask task) {
        return new StepBoundaryRecord(UUID.randomUUID(), 0L, task.stepId(),
                task.checkpoint().cursor(), StepBoundaryRecord.BoundaryKind.BEFORE_STEP,
                task.checkpoint(), sha256(task.operationId() + ":" + task.stepId() + ":failed"));
    }

    private static CashInObservation failedObservation(String reason) {
        return new CashInObservation(Status.FAILED, null, null, null, null,
                0L, 0L, boundedReason(reason));
    }

    private static String reactionToken(TaskChain chain) {
        String simple = chain.getClass().getSimpleName().replaceAll("[^A-Za-z0-9_]", "_")
                .toLowerCase(java.util.Locale.ROOT);
        return boundedReason(simple.isBlank() ? "scheduler_reaction" : simple);
    }

    private static String boundedReason(String raw) {
        if (raw == null || raw.isBlank()) return "runtime_rejected";
        String token = raw.replaceAll("[^A-Za-z0-9_.:-]", "_");
        return token.length() > 96 ? token.substring(0, 96) : token;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte part : digest) hex.append(String.format("%02x", part & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Package-private regression seam for the exact terminal child CAS projection. */
    static RecoveryCheckpoint projectSchematicTerminalMarker(
            RecoveryCheckpoint base,
            SchematicBuildKeyedStepExecutor.ChildIntent intent,
            String terminalStatus,
            String terminalReason
    ) {
        return SchematicChildRuntime.markTerminalUnresolved(
                base, intent, terminalStatus, terminalReason);
    }

    /** Validates an optional durable child marker before any restart authority is restored. */
    static boolean schematicChildMarkerRestartStateValid(
            RecoveryCheckpoint checkpoint,
            UUID operationId,
            UUID executionId,
            long recordRevision
    ) {
        SchematicChildRuntime.ChildMarker marker = SchematicChildRuntime.marker(checkpoint);
        return !marker.anyPresent() || marker.authenticForRestart(
                checkpoint, operationId, executionId, recordRevision);
    }

    @FunctionalInterface
    interface SchematicChildWriteAcknowledgement {
        void published(SchematicChildRuntime source, ChainTicket acknowledged);
        default void rejected(SchematicChildRuntime source, ChainTicket current) { }
    }

    /** Runtime-owned durable child authorities for one installed schematic root. */
    static final class SchematicChildRuntime implements
            SchematicBuildKeyedStepExecutor.CheckpointJournal,
            SchematicBuildKeyedStepExecutor.LiveReconciler,
            SchematicBuildKeyedStepExecutor.EffectReceiptProvider,
            SchematicBuildRecoveryTask.CheckpointPublisher {
        private static final String INTENT_ID = "schematic_child_intent_id";
        private static final String CHECKPOINT_ID = "schematic_child_checkpoint_id";
        private static final String CHECKPOINT_REVISION = "schematic_child_checkpoint_revision";
        private static final String STEP_ID = "schematic_child_step_id";
        private static final String ATTEMPT_ID = "schematic_child_attempt_id";
        private static final String STEP_KIND = "schematic_child_step_kind";
        private static final String STATUS = "schematic_child_status";
        private static final String TERMINAL_STATUS = "schematic_child_terminal_outcome";
        private static final String TERMINAL_REASON = "schematic_child_terminal_reason";
        private static final String EFFECT_KIND = "schematic_child_effect_kind";
        private static final String EFFECT_TARGET = "schematic_child_effect_target";
        private static final String EFFECT_BEFORE = "schematic_child_effect_before";
        private static final String EFFECT_AFTER = "schematic_child_effect_after";
        private static final String EFFECT_PAYLOAD = "schematic_child_effect_payload";
        private static final String EFFECT_RESOURCE = "schematic_child_effect_resource";
        private static final String EFFECT_UNITS = "schematic_child_effect_units";
        private static final String TASK_PHASE = "schematic_task_phase";

        private final ChainTicketStore store;
        private final OperationMutationGate gate;
        private final AtomicReference<ChainTicket> expected;
        private final SchematicBuildRecoveryTask task;
        private final SchematicChildWriteAcknowledgement writeAcknowledgement;
        private final AtomicReference<SchematicBuildCheckpointAuthority> authority =
                new AtomicReference<>();
        private final AtomicReference<SchematicBuildCheckpointAuthority.CASGrant> grant =
                new AtomicReference<>();
        private volatile boolean closed;

        SchematicChildRuntime(
                ChainTicketStore store,
                OperationMutationGate gate,
                ChainTicket expected,
                SchematicBuildRecoveryTask task,
                SchematicChildWriteAcknowledgement writeAcknowledgement
        ) {
            this.store = Objects.requireNonNull(store, "schematic child store");
            this.gate = Objects.requireNonNull(gate, "schematic child gate");
            this.expected = new AtomicReference<>(Objects.requireNonNull(
                    expected, "schematic child expected ticket"));
            this.task = Objects.requireNonNull(task, "schematic child task");
            this.writeAcknowledgement = Objects.requireNonNull(
                    writeAcknowledgement, "schematic child write acknowledgement");
            task.bindSchematicCheckpointPublisher(this);
            if (!expected.operationId().equals(gate.operationId())) {
                throw new IllegalArgumentException("schematic child gate identity drift");
            }
        }

        @Override
        public boolean permitsEffects() {
            if (closed || gate.isClosed() || authority.get() == null) return false;
            // Active-tick journals reopen the scheduler directly. Adopt only a newer durable
            // revision of this installed checkpoint, as the keyed child journal already does.
            ChainTicket current = refreshDurableTicket(expected.get()).orElse(null);
            return current != null && !gate.isClosed()
                    && current.state().isMutating()
                    && current.equals(store.get(current.operationId()).orElse(null))
                    && current.checkpoint().current() != null
                    && System.currentTimeMillis() < current.checkpoint().current().hardDeadlineEpochMs();
        }

        @Override
        public CompletionStage<Boolean> publish() {
            boolean permitted = permitsEffects();
            SchematicBuildCheckpointAuthority currentAuthority = authority.get();
            ChainTicket current = expected.get();
            if (!permitted || currentAuthority == null || current == null) {
                if (!closed && current != null) writeAcknowledgement.rejected(this, current);
                return CompletableFuture.completedFuture(false);
            }
            try {
                RecoveryCheckpoint next = mergeTaskOverlay(current.checkpoint().current(), null);
                return currentAuthority.bound().acknowledgeAsync(next, List.of(), List.of(),
                                current.recovery()).handle((acknowledgement, failure) -> {
                    if (closed) return false;
                    if (failure == null && acknowledgement != null && acknowledgement.published()) {
                        ChainTicket published = acknowledgement.publishedTicket();
                        expected.set(published);
                        writeAcknowledgement.published(this, published);
                        return true;
                    }
                    writeAcknowledgement.rejected(this, current);
                    return false;
                });
            } catch (RuntimeException rejected) {
                writeAcknowledgement.rejected(this, current);
                return CompletableFuture.completedFuture(false);
            }
        }

        void bindAuthority(SchematicBuildCheckpointAuthority next) {
            Objects.requireNonNull(next, "schematic child authority");
            if (!expected.get().operationId().equals(next.operationId())
                    || !expected.get().identity().executionId().equals(next.executionId())) {
                throw new IllegalArgumentException("schematic child authority identity drift");
            }
            if (!authority.compareAndSet(null, next) && authority.get() != next) {
                throw new IllegalArgumentException("schematic child authority replacement");
            }
        }

        void bindGrant(SchematicBuildCheckpointAuthority.CASGrant next) {
            Objects.requireNonNull(next, "schematic child grant");
            if (authority.get() == null || !next.operationId().equals(operationId())
                    || !next.executionId().equals(executionId())
                    || !next.checkpointId().equals(expected.get().checkpoint().current().checkpointId())) {
                throw new IllegalArgumentException("schematic child grant identity drift");
            }
            grant.set(next);
        }

        /** Converges checkpoint and claim authorities on the latest durable installed checkpoint. */
        Optional<ChainTicket> refreshDurableTicket(ChainTicket acknowledged) {
            SchematicBuildCheckpointAuthority currentAuthority = authority.get();
            if (closed || currentAuthority == null || acknowledged == null) return Optional.empty();
            Optional<ChainTicket> refreshed = currentAuthority.refreshDurableTicket(acknowledged);
            if (refreshed.isEmpty()) return Optional.empty();
            ChainTicket candidate = refreshed.get();
            while (true) {
                ChainTicket current = expected.get();
                if (current == null || !current.operationId().equals(candidate.operationId())
                        || !current.identity().executionId().equals(
                        candidate.identity().executionId())
                        || !sameInstalledCheckpoint(current, candidate)) {
                    return Optional.empty();
                }
                if (candidate.recordRevision() < current.recordRevision()) {
                    return Optional.of(current);
                }
                if (candidate.recordRevision() == current.recordRevision()) {
                    return current.equals(candidate) ? Optional.of(current) : Optional.empty();
                }
                if (expected.compareAndSet(current, candidate)) return Optional.of(candidate);
            }
        }

        private UUID operationId() { return expected.get().operationId(); }
        private UUID executionId() { return expected.get().identity().executionId(); }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> begin(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            if (!authorized(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT));
            }
            ChainTicket current = currentFor(intent);
            if (current == null) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            ChildMarker marker = marker(current.checkpoint().current());
            if (marker.matches(intent)) {
                return completed(marker.isSettled()
                        ? SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                intent, SchematicBuildKeyedStepExecutor.Resolution.SETTLED)
                        : SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                intent, SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED));
            }
            if (marker.present() && !marker.isSettled()) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor;
            try {
                descriptor = task.childRecoveryDescriptor(intent.key());
            } catch (RuntimeException unavailable) {
                descriptor = null;
            }
            if (descriptor == null) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.EFFECT_EVIDENCE_MISSING));
            }
            return cas(intent, current, mark(current, intent,
                            "intent", null, descriptor),
                    List.of(), SchematicBuildKeyedStepExecutor.Resolution.INTENT_ACKNOWLEDGED,
                    SchematicBuildKeyedStepExecutor.Reason.INTENT_PERSIST_FAILED);
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> settle(
                SchematicBuildKeyedStepExecutor.ChildReceipt receipt) {
            Objects.requireNonNull(receipt, "schematic child receipt");
            SchematicBuildKeyedStepExecutor.ChildIntent intent = receipt.intent();
            if (!authorized(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT));
            }
            ChainTicket current = currentFor(intent);
            if (current == null) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            ChildMarker marker = marker(current.checkpoint().current());
            if (!marker.matches(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            return switch (receipt.kind()) {
                case EFFECT_UNKNOWN -> cas(intent, current,
                        mark(current, intent, "unknown", null), List.of(),
                        SchematicBuildKeyedStepExecutor.Resolution.RECONCILE_REQUIRED,
                        SchematicBuildKeyedStepExecutor.Reason.RECEIPT_PERSIST_FAILED);
                case EFFECT_NOT_APPLIED -> cas(intent, current,
                        mark(current, intent, "not_applied", null), List.of(),
                        SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                        SchematicBuildKeyedStepExecutor.Reason.RECEIPT_PERSIST_FAILED);
                case EFFECT_APPLIED -> {
                    ResourceReceipt evidence = receipt.evidence();
                    if (evidence == null) {
                        yield completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                                intent, SchematicBuildKeyedStepExecutor.Reason.EFFECT_EVIDENCE_MISSING));
                    }
                    ResourceReceipt rootEvidence = rebindChildReceipt(current, intent, evidence);
                    yield cas(intent, current,
                            mark(current, intent, "applied", rootEvidence),
                            List.of(rootEvidence), SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                            SchematicBuildKeyedStepExecutor.Reason.RECEIPT_PERSIST_FAILED);
                }
            };
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> reconcile(
                SchematicBuildKeyedStepExecutor.ChildObservation observation) {
            Objects.requireNonNull(observation, "schematic child observation");
            SchematicBuildKeyedStepExecutor.ChildIntent intent = observation.intent();
            if (!authorized(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT));
            }
            ChainTicket current = currentFor(intent);
            if (current == null || !marker(current.checkpoint().current()).matches(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            return switch (observation.kind()) {
                case EFFECT_UNKNOWN -> completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                        intent, SchematicBuildKeyedStepExecutor.Reason.RECONCILE_FAILED));
                case EFFECT_NOT_APPLIED -> cas(intent, current,
                        mark(current, intent, "retry_effect", null), List.of(),
                        SchematicBuildKeyedStepExecutor.Resolution.EFFECT_NOT_APPLIED,
                        SchematicBuildKeyedStepExecutor.Reason.RECONCILE_FAILED);
                case EFFECT_APPLIED -> {
                    ResourceReceipt evidence = observation.evidence();
                    if (evidence == null) {
                        yield completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                                intent, SchematicBuildKeyedStepExecutor.Reason.RECONCILE_FAILED));
                    }
                    ResourceReceipt rootEvidence = rebindChildReceipt(current, intent, evidence);
                    yield cas(intent, current,
                            mark(current, intent, "applied", rootEvidence),
                            List.of(rootEvidence), SchematicBuildKeyedStepExecutor.Resolution.SETTLED,
                            SchematicBuildKeyedStepExecutor.Reason.RECONCILE_FAILED);
                }
            };
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> settleTerminalUnknown(
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String terminalStatus,
                String terminalReason) {
            Objects.requireNonNull(intent, "schematic terminal child intent");
            terminalStatus = RecoverySchema.requireToken(
                    terminalStatus, "schematic child terminal status");
            terminalReason = RecoverySchema.requireToken(
                    terminalReason, "schematic child terminal reason");
            if (!authorized(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT));
            }
            ChainTicket current = currentFor(intent);
            if (current == null || !marker(current.checkpoint().current()).matches(intent)) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(
                        intent, SchematicBuildKeyedStepExecutor.Reason.STATE_CONFLICT));
            }
            return cas(intent, current,
                    projectSchematicTerminalMarker(current.checkpoint().current(), intent,
                            terminalStatus, terminalReason),
                    List.of(), SchematicBuildKeyedStepExecutor.Resolution.TERMINAL_UNRESOLVED,
                    SchematicBuildKeyedStepExecutor.Reason.TERMINAL_SETTLEMENT_FAILED);
        }

        @Override
        public CompletionStage<SchematicBuildKeyedStepExecutor.ChildObservation> observe(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            try {
                SchematicBuildRecoveryTask.ChildEvidence evidence = task.childLiveEvidence(intent.key());
                return CompletableFuture.completedFuture(observation(intent, evidence));
            } catch (RuntimeException unavailable) {
                return CompletableFuture.completedFuture(
                        SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                                intent, SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_UNKNOWN));
            }
        }

        @Override
        public SchematicBuildKeyedStepExecutor.ChildReceipt receiptFor(
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            SchematicBuildRecoveryTask.ChildEvidence evidence = task.childReceiptEvidence(intent.key());
            return receipt(intent, evidence);
        }

        private CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> cas(
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                ChainTicket current,
                RecoveryCheckpoint next,
                List<ResourceReceipt> evidence,
                SchematicBuildKeyedStepExecutor.Resolution resolution,
                SchematicBuildKeyedStepExecutor.Reason failureReason
        ) {
            SchematicBuildCheckpointAuthority currentAuthority = authority.get();
            if (currentAuthority == null || closed) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.rejected(
                        intent, SchematicBuildKeyedStepExecutor.Reason.AUTHORITY_DRIFT));
            }
            try {
                RecoveryCheckpoint committed = mergeTaskOverlay(next, intent);
                return currentAuthority.bound().acknowledgeAsync(committed, evidence, List.of(),
                                current.recovery())
                        .thenApply(acknowledgement -> {
                            if (acknowledgement.published()) {
                                ChainTicket published = acknowledgement.publishedTicket();
                                expected.set(published);
                                writeAcknowledgement.published(this, published);
                                return SchematicBuildKeyedStepExecutor.JournalResult.acknowledge(
                                        intent, resolution);
                            }
                            return SchematicBuildKeyedStepExecutor.JournalResult.retry(intent, failureReason);
                        });
            } catch (RuntimeException failure) {
                return completed(SchematicBuildKeyedStepExecutor.JournalResult.retry(intent, failureReason));
            }
        }

        private static ResourceReceipt rebindChildReceipt(
                ChainTicket current,
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                ResourceReceipt evidence
        ) {
            RecoveryCheckpoint root = Objects.requireNonNull(current.checkpoint().current(),
                    "schematic child root checkpoint");
            if (evidence == null
                    || !evidence.stepId().equals(intent.key().stepId())
                    || !evidence.attemptId().equals(intent.key().attemptId())) {
                throw new IllegalArgumentException("schematic child receipt evidence identity drift");
            }
            return new ResourceReceipt(evidence.receiptId(), root.attemptId(),
                    root.activeStepId(), evidence.sequence(), evidence.payload());
        }
        private RecoveryCheckpoint mergeTaskOverlay(
                RecoveryCheckpoint base,
                SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            Map<String, TypedValue> overlay = task.schematicCheckpointStateOverlay();
            if (overlay == null || overlay.isEmpty()) return base;
            Map<String, TypedValue> state = new LinkedHashMap<>(base.state());
            boolean childDescriptorOwnsExactPhase = (intent == null
                    ? marker(base).present() : marker(base).matches(intent)) && descriptor(base) != null;
            overlay.forEach((key, value) -> {
                String checked = RecoverySchema.requireToken(key, "schematic checkpoint overlay key");
                if (checked.startsWith("schematic_child_") || value == null) {
                    throw new IllegalArgumentException("schematic checkpoint overlay is not task-owned");
                }
                if (TASK_PHASE.equals(checked) && childDescriptorOwnsExactPhase) return;
                state.put(checked, value);
            });
            if (state.containsKey(SchematicBuildRecoveryTask.PLACEMENT_RUNTIME_KEY)) {
                SchematicBuildRecoveryTask.PlacementRuntimeState.read(state);
                state.remove("final_observed");
            }
            if (childDescriptorOwnsExactPhase) state.remove(TASK_PHASE);
            return new RecoveryCheckpoint(base.checkpointId(), base.cursor(), base.activeStepId(),
                    base.phase(), base.attemptId(), base.hardDeadlineEpochMs(),
                    base.remainingActiveTickBudget(), base.checkpointCodecId(),
                    base.checkpointCodecVersion(), Map.copyOf(state), base.settledReceipts());
        }

        private ChainTicket currentFor(SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            ChainTicket current = expected.get();
            if (current == null) return null;
            ChainTicket durable = store.get(current.operationId()).orElse(null);
            if (durable == null) return null;
            if (!current.equals(durable)) {
                Optional<ChainTicket> refreshed = refreshDurableTicket(durable);
                if (refreshed.isEmpty()) return null;
                current = refreshed.get();
            }
            RecoveryCheckpoint checkpoint = current == null ? null : current.checkpoint().current();
            if (current == null || checkpoint == null || !operationId().equals(current.operationId())
                    || !executionId().equals(current.identity().executionId())
                    || !intent.checkpointId().equals(checkpoint.checkpointId())
                    || current.recordRevision() < intent.checkpointRevision()) return null;
            return current;
        }

        private static boolean sameInstalledCheckpoint(ChainTicket left, ChainTicket right) {
            RecoveryCheckpoint leftCheckpoint = left.checkpoint().current();
            RecoveryCheckpoint rightCheckpoint = right.checkpoint().current();
            return leftCheckpoint != null
                    && rightCheckpoint != null
                    && leftCheckpoint.checkpointId().equals(rightCheckpoint.checkpointId())
                    && leftCheckpoint.cursor() == rightCheckpoint.cursor()
                    && leftCheckpoint.activeStepId().equals(rightCheckpoint.activeStepId())
                    && leftCheckpoint.phase() == rightCheckpoint.phase()
                    && leftCheckpoint.attemptId().equals(rightCheckpoint.attemptId())
                    && leftCheckpoint.hardDeadlineEpochMs()
                    == rightCheckpoint.hardDeadlineEpochMs()
                    && leftCheckpoint.checkpointCodecId()
                    .equals(rightCheckpoint.checkpointCodecId())
                    && leftCheckpoint.checkpointCodecVersion()
                    == rightCheckpoint.checkpointCodecVersion();
        }

        private boolean authorized(SchematicBuildKeyedStepExecutor.ChildIntent intent) {
            SchematicBuildCheckpointAuthority.CASGrant issued = grant.get();
            return !closed && intent != null && issued != null
                    && operationId().equals(intent.operationId())
                    && executionId().equals(intent.executionId())
                    && issued.matches(intent.operationId(), intent.executionId(),
                    intent.checkpointId(), intent.checkpointRevision());
        }

        private static SchematicBuildKeyedStepExecutor.ChildReceipt receipt(
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                SchematicBuildRecoveryTask.ChildEvidence evidence) {
            if (evidence == null) evidence = SchematicBuildRecoveryTask.ChildEvidence.unknown();
            return switch (evidence.kind()) {
                case APPLIED -> SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                        intent, SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_APPLIED,
                        evidence.receipt());
                case NOT_APPLIED -> SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                        intent, SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_NOT_APPLIED);
                case UNKNOWN -> SchematicBuildKeyedStepExecutor.ChildReceipt.fromTrustedProvider(
                        intent, SchematicBuildKeyedStepExecutor.ReceiptKind.EFFECT_UNKNOWN);
            };
        }

        private static SchematicBuildKeyedStepExecutor.ChildObservation observation(
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                SchematicBuildRecoveryTask.ChildEvidence evidence) {
            if (evidence == null) evidence = SchematicBuildRecoveryTask.ChildEvidence.unknown();
            return switch (evidence.kind()) {
                case APPLIED -> SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                        intent, SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_APPLIED,
                        evidence.receipt());
                case NOT_APPLIED -> SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                        intent, SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_NOT_APPLIED);
                case UNKNOWN -> SchematicBuildKeyedStepExecutor.ChildObservation.fromLive(
                        intent, SchematicBuildKeyedStepExecutor.ObservationKind.EFFECT_UNKNOWN);
            };
        }

        private static RecoveryCheckpoint mark(
                ChainTicket current,
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String status,
                ResourceReceipt evidence
        ) {
            return mark(current, intent, status, evidence, null);
        }

        private static RecoveryCheckpoint mark(
                ChainTicket current,
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String status,
                ResourceReceipt evidence,
                SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor
        ) {
            if (!SchematicBuildRecoveryContract.isAuthenticated(current)) {
                throw new IllegalArgumentException("schematic child ticket is not authenticated");
            }
            RecoveryCheckpoint base = current.checkpoint().current();
            StepRecoveryContract contract = current.plan().snapshot().steps().get(base.cursor());
            // The immutable plan is the canonical source for these values. The initial checkpoint
            // mirrors them, so remove that duplicate copy atomically with the first child intent;
            // otherwise the sixteen plan fields leave no bounded room for the child marker.
            Map<String, TypedValue> state = compactCanonicalState(
                    base.state(), contract.canonicalArgs());
            putMarker(state, intent, status);
            if (descriptor != null) putDescriptor(state, descriptor);
            if (descriptor(state) != null) state.remove(TASK_PHASE);
            return new RecoveryCheckpoint(base.checkpointId(), base.cursor(), base.activeStepId(),
                    base.phase(), base.attemptId(), base.hardDeadlineEpochMs(),
                    base.remainingActiveTickBudget(), base.checkpointCodecId(),
                    base.checkpointCodecVersion(), state, checkpointReceipts(current, evidence));
        }

        /** Legacy canonical mirrors may be removed only as one exact, authenticated copy. */
        static Map<String, TypedValue> compactCanonicalState(
                Map<String, TypedValue> persistedState,
                Map<String, TypedValue> canonicalArgs
        ) {
            Map<String, TypedValue> state = new LinkedHashMap<>(Objects.requireNonNull(
                    persistedState, "schematic child persisted state"));
            Map<String, TypedValue> canonical = Objects.requireNonNull(
                    canonicalArgs, "schematic child canonical args");
            int present = 0;
            for (Map.Entry<String, TypedValue> entry : canonical.entrySet()) {
                if (!state.containsKey(entry.getKey())) continue;
                present++;
                if (!entry.getValue().equals(state.get(entry.getKey()))) {
                    throw new IllegalArgumentException("schematic child canonical checkpoint drift");
                }
            }
            if (present == 0) return state;
            if (present != canonical.size()) {
                throw new IllegalArgumentException("schematic child canonical checkpoint is partial");
            }
            canonical.keySet().forEach(state::remove);
            return state;
        }

        private static void putMarker(
                Map<String, TypedValue> state,
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String status
        ) {
            state.put(INTENT_ID, new TypedValue.TokenValue(intent.intentId().toString()));
            state.put(CHECKPOINT_ID, new TypedValue.TokenValue(intent.checkpointId().toString()));
            state.put(CHECKPOINT_REVISION, new TypedValue.CountValue(intent.checkpointRevision()));
            state.put(STEP_ID, new TypedValue.TokenValue(intent.key().stepId()));
            state.put(ATTEMPT_ID, new TypedValue.TokenValue(intent.key().attemptId().toString()));
            state.put(STEP_KIND, new TypedValue.TokenValue(intent.stepKind()));
            state.put(STATUS, new TypedValue.TokenValue(RecoverySchema.requireToken(status,
                    "schematic child status")));
            state.remove(TERMINAL_STATUS);
            state.remove(TERMINAL_REASON);
        }

        private static RecoveryCheckpoint markTerminalUnresolved(
                RecoveryCheckpoint base,
                SchematicBuildKeyedStepExecutor.ChildIntent intent,
                String terminalStatus,
                String terminalReason) {
            Map<String, TypedValue> state = new LinkedHashMap<>(base.state());
            removeDescriptor(state);
            putMarker(state, intent, "terminal_unresolved");
            state.put(TERMINAL_STATUS, new TypedValue.TokenValue(
                    RecoverySchema.requireToken(terminalStatus,
                            "schematic child terminal status")));
            state.put(TERMINAL_REASON, new TypedValue.TokenValue(
                    RecoverySchema.requireToken(terminalReason,
                            "schematic child terminal reason")));
            return new RecoveryCheckpoint(base.checkpointId(), base.cursor(),
                    base.activeStepId(), base.phase(), base.attemptId(),
                    base.hardDeadlineEpochMs(), base.remainingActiveTickBudget(),
                    base.checkpointCodecId(), base.checkpointCodecVersion(),
                    Map.copyOf(state), base.settledReceipts());
        }

        static List<ResourceReceipt> checkpointReceipts(
                ChainTicket current, ResourceReceipt evidence) {
            List<ResourceReceipt> settled = current.checkpoint().current().settledReceipts();
            // Retire checkpoint copies only after their exact evidence is durable in the ledger.
            if (!current.checkpoint().receiptLedger().containsAll(settled)) {
                throw new IllegalArgumentException("schematic checkpoint receipt ledger incomplete");
            }
            if (evidence != null) return List.of(evidence);
            // Preserve post-effect authority while the next child intent is pending.
            return settled.isEmpty() ? List.of()
                    : List.of(settled.get(settled.size() - 1));
        }

        private static ChildMarker marker(RecoveryCheckpoint checkpoint) {
            Map<String, TypedValue> state = checkpoint.state();
            String intent = token(state.get(INTENT_ID));
            String operationStep = token(state.get(STEP_ID));
            String attempt = token(state.get(ATTEMPT_ID));
            String kind = token(state.get(STEP_KIND));
            String checkpointId = token(state.get(CHECKPOINT_ID));
            String revision = tokenOrCount(state.get(CHECKPOINT_REVISION));
            String status = token(state.get(STATUS));
            String terminalStatus = token(state.get(TERMINAL_STATUS));
            String terminalReason = token(state.get(TERMINAL_REASON));
            boolean anyPresent = state.keySet().stream()
                    .anyMatch(key -> key.startsWith("schematic_child_"));
            boolean effectPresent = state.keySet().stream()
                    .anyMatch(key -> key.startsWith("schematic_child_effect_"));
            return new ChildMarker(anyPresent, effectPresent, intent, checkpointId, revision,
                    operationStep, attempt, kind, status, terminalStatus, terminalReason);
        }

        private static void putDescriptor(
                Map<String, TypedValue> state,
                SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor) {
            removeDescriptor(state);
            state.put(EFFECT_KIND, new TypedValue.TokenValue(
                    descriptor.kind().name().toLowerCase(java.util.Locale.ROOT)));
            switch (descriptor.kind()) {
                case WORLD_MUTATION -> {
                    state.put(EFFECT_TARGET, descriptor.target());
                    state.put(EFFECT_BEFORE, new TypedValue.DigestValue("sha256",
                            descriptor.beforeDigest()));
                    state.put(EFFECT_AFTER, new TypedValue.DigestValue("sha256",
                            descriptor.afterDigest()));
                    if (descriptor.payloadDigest() != null) {
                        state.put(EFFECT_PAYLOAD, new TypedValue.DigestValue("sha256",
                                descriptor.payloadDigest()));
                    }
                    if (descriptor.resource() != null) {
                        state.put(EFFECT_RESOURCE, new TypedValue.ResourceValue(descriptor.resource()));
                        state.put(EFFECT_UNITS, new TypedValue.CountValue(descriptor.expectedUnits()));
                    }
                }
                case MATERIAL_PRESENCE -> {
                    state.put(EFFECT_RESOURCE, new TypedValue.ResourceValue(descriptor.resource()));
                    state.put(EFFECT_UNITS, new TypedValue.CountValue(descriptor.expectedUnits()));
                }
                case STORAGE_TRANSFER -> { }
            }
        }

        private static void removeDescriptor(Map<String, TypedValue> state) {
            state.remove(EFFECT_KIND);
            state.remove(EFFECT_TARGET);
            state.remove(EFFECT_BEFORE);
            state.remove(EFFECT_AFTER);
            state.remove(EFFECT_PAYLOAD);
            state.remove(EFFECT_RESOURCE);
            state.remove(EFFECT_UNITS);
        }

        private static SchematicBuildRecoveryTask.RecoveredChild recoveredChild(
                RecoveryCheckpoint checkpoint) {
            ChildMarker marker = marker(checkpoint);
            SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor = descriptor(checkpoint);
            if (!marker.present() || marker.isSettled() || descriptor == null) return null;
            try {
                return new SchematicBuildRecoveryTask.RecoveredChild(
                        marker.stepId(), UUID.fromString(marker.attemptId()), marker.stepKind(),
                        marker.status(), descriptor);
            } catch (RuntimeException invalid) {
                return null;
            }
        }

        private static SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor(
                RecoveryCheckpoint checkpoint) {
            return descriptor(checkpoint.state());
        }

        private static SchematicBuildRecoveryTask.ChildRecoveryDescriptor descriptor(
                Map<String, TypedValue> state) {
            String rawKind = token(state.get(EFFECT_KIND));
            if (rawKind == null) return null;
            try {
                SchematicBuildRecoveryTask.ChildRecoveryDescriptor.EffectKind kind =
                        SchematicBuildRecoveryTask.ChildRecoveryDescriptor.EffectKind.valueOf(
                                rawKind.toUpperCase(java.util.Locale.ROOT));
                return switch (kind) {
                    case WORLD_MUTATION -> {
                        TypedValue target = state.get(EFFECT_TARGET);
                        TypedValue before = state.get(EFFECT_BEFORE);
                        TypedValue after = state.get(EFFECT_AFTER);
                        TypedValue payload = state.get(EFFECT_PAYLOAD);
                        TypedValue resource = state.get(EFFECT_RESOURCE);
                        TypedValue units = state.get(EFFECT_UNITS);
                        if (!(target instanceof TypedValue.CoordinateValue coordinate)
                                || !(before instanceof TypedValue.DigestValue beforeDigest)
                                || !(after instanceof TypedValue.DigestValue afterDigest)
                                || (payload != null && !(payload instanceof TypedValue.DigestValue))) {
                            yield null;
                        }
                        String payloadDigest = payload == null ? null
                                : ((TypedValue.DigestValue) payload).digest();
                        if (resource == null && units == null) {
                            yield SchematicBuildRecoveryTask.ChildRecoveryDescriptor.world(
                                    coordinate, beforeDigest.digest(), afterDigest.digest(), payloadDigest);
                        }
                        if (!(resource instanceof TypedValue.ResourceValue exact)
                                || !(units instanceof TypedValue.CountValue count)) yield null;
                        yield SchematicBuildRecoveryTask.ChildRecoveryDescriptor.worldWithMaterialBaseline(
                                coordinate, beforeDigest.digest(), afterDigest.digest(), payloadDigest,
                                exact.value(), count.value());
                    }
                    case MATERIAL_PRESENCE -> {
                        TypedValue resource = state.get(EFFECT_RESOURCE);
                        TypedValue units = state.get(EFFECT_UNITS);
                        if (state.get(EFFECT_TARGET) != null || state.get(EFFECT_BEFORE) != null
                                || state.get(EFFECT_AFTER) != null || state.get(EFFECT_PAYLOAD) != null) {
                            yield null;
                        }
                        if (!(resource instanceof TypedValue.ResourceValue exact)
                                || !(units instanceof TypedValue.CountValue count)) yield null;
                        yield SchematicBuildRecoveryTask.ChildRecoveryDescriptor.material(
                                exact.value(), count.value());
                    }
                    case STORAGE_TRANSFER -> state.get(EFFECT_TARGET) == null
                            && state.get(EFFECT_BEFORE) == null && state.get(EFFECT_AFTER) == null
                            && state.get(EFFECT_PAYLOAD) == null && state.get(EFFECT_RESOURCE) == null
                            && state.get(EFFECT_UNITS) == null
                            ? SchematicBuildRecoveryTask.ChildRecoveryDescriptor.storageTransfer()
                            : null;
                };
            } catch (RuntimeException invalid) {
                return null;
            }
        }

        private static String token(TypedValue value) {
            return value instanceof TypedValue.TokenValue token ? token.value() : null;
        }

        private static String tokenOrCount(TypedValue value) {
            if (value instanceof TypedValue.TokenValue token) return token.value();
            return value instanceof TypedValue.CountValue count ? Long.toString(count.value()) : null;
        }

        private static CompletionStage<SchematicBuildKeyedStepExecutor.JournalResult> completed(
                SchematicBuildKeyedStepExecutor.JournalResult result) {
            return CompletableFuture.completedFuture(result);
        }

        void close() { closed = true; }

        private record ChildMarker(
                boolean anyPresent,
                boolean effectPresent,
                String intentId,
                String checkpointId,
                String revision,
                String stepId,
                String attemptId,
                String stepKind,
                String status,
                String terminalStatus,
                String terminalReason
        ) {
            private boolean present() { return intentId != null; }

            private boolean authenticForRestart(
                    RecoveryCheckpoint checkpoint,
                    UUID operationId,
                    UUID executionId,
                long recordRevision
            ) {
                if (!present() || checkpointId == null || revision == null || stepId == null
                        || attemptId == null || stepKind == null || status == null
                        || !(checkpoint.state().get(CHECKPOINT_REVISION)
                        instanceof TypedValue.CountValue)) return false;
                try {
                    UUID parsedIntent = UUID.fromString(intentId);
                    UUID parsedCheckpoint = UUID.fromString(checkpointId);
                    UUID.fromString(attemptId);
                    long parsedRevision = Long.parseLong(revision);
                    RecoverySchema.requireToken(stepId, "schematic child step id");
                    RecoverySchema.requireToken(stepKind, "schematic child step kind");
                    RecoverySchema.requireToken(status, "schematic child status");
                    if (!parsedCheckpoint.equals(checkpoint.checkpointId())
                            || parsedRevision < 0L || parsedRevision >= recordRevision
                            || !Set.of("intent", "unknown", "not_applied", "applied",
                            "retry_effect", "terminal_unresolved").contains(status)) return false;
                    UUID expectedIntent = RecoveryIds.semanticId(
                            "playerengine:schematic-child-intent",
                            operationId.toString(), executionId.toString(), stepId, attemptId,
                            stepKind, checkpointId, Long.toString(parsedRevision));
                    if (!expectedIntent.equals(parsedIntent)) return false;
                    if (hasTerminalUnresolvedStatus()) {
                        return !effectPresent && terminalStatus != null && terminalReason != null
                                && terminalStatus.equals(RecoverySchema.requireToken(terminalStatus,
                                "schematic child terminal status"))
                                && terminalReason.equals(RecoverySchema.requireToken(terminalReason,
                                "schematic child terminal reason"));
                    }
                    return terminalStatus == null && terminalReason == null;
                } catch (RuntimeException invalid) {
                    return false;
                }
            }

            private boolean matches(SchematicBuildKeyedStepExecutor.ChildIntent intent) {
                return present() && intent.intentId().toString().equals(intentId)
                        && intent.checkpointId().toString().equals(checkpointId)
                        && Long.toString(intent.checkpointRevision()).equals(revision)
                        && intent.key().stepId().equals(stepId)
                        && intent.key().attemptId().toString().equals(attemptId)
                        && intent.stepKind().equals(stepKind);
            }

            private boolean isSettled() {
                return "applied".equals(status) || "not_applied".equals(status)
                        || "terminal_unresolved".equals(status);
            }

            private boolean isTerminalUnresolved() {
                return hasTerminalUnresolvedStatus()
                        && terminalStatus != null && terminalReason != null;
            }

            private boolean hasTerminalUnresolvedStatus() {
                return present() && "terminal_unresolved".equals(status);
            }
        }
    }

    private static final class Session {
        private final UUID operationId;
        private final UUID botId;
        private final PlayerEngineController controller;
        private final AgenticPlan plan;
        private final AgenticExecutionContext context;
        private final ClaimBackedReservationService reservations;
        private final Map<UUID, Handle> handles = new HashMap<>();
        private Handle activeHandle;
        private String activeReservationStep;
        private UUID activeReservationAttempt;
        private TaskChain interruptingChain;
        private ReactionHandle reactionHandle;
        private ReactionHandle lastTerminalReaction;
        private boolean controlledReactionComplete;
        private RecoveryProvider.Registry providers = RecoveryProvider.Registry.empty();

        private void closeSchematicCapabilities() {
            for (Handle handle : handles.values()) closeSchematicCapability(handle);
        }

        private Session(UUID operationId, PlayerEngineController controller, AgenticPlan plan,
                        AgenticExecutionContext context, ClaimBackedReservationService reservations) {
            this.operationId = Objects.requireNonNull(operationId, "operationId");
            this.controller = Objects.requireNonNull(controller, "controller");
            this.botId = controller.getEntity().getUUID();
            this.plan = Objects.requireNonNull(plan, "plan");
            this.context = Objects.requireNonNull(context, "context");
            this.reservations = Objects.requireNonNull(reservations, "reservations");
        }
    }

    private static final class Handle {
        private final PreparedTask prepared;
        private Task task;
        private final StepRecoveryContract contract;
        private final AtomicReference<DurableStepOutcome> outcome = new AtomicReference<>();
        private DurableStepActivationHandoff stepActivation;
        private boolean activationInstalled;
        private boolean installed;
        private boolean detachedFromChain;
        private boolean executorSuspended;
        private boolean recoverableInterruptScheduled;
        private boolean assignedBeforeFirstTickHandoff;
        private long unjournaledTicks;
        private long boundarySequence;
        private SchematicChildRuntime schematicRuntime;
        private SchematicBuildCheckpointAuthority schematicAuthority;

        private Handle(PreparedTask prepared, Task task, StepRecoveryContract contract) {
            this.prepared = prepared;
            this.task = task;
            this.contract = contract;
        }
    }

    private static final class ProviderRecoveryTask extends Task implements TrackedTaskOutcomeProvider {
        private final RecoveryProvider provider;
        private final RecoveryOverlay.ReacquireAction action;
        private boolean terminal;
        private boolean successful;
        private String reason = "provider_not_run";

        private ProviderRecoveryTask(RecoveryProvider provider, RecoveryOverlay.ReacquireAction action) {
            this.provider = provider;
            this.action = action;
        }

        @Override protected void onStart() {
            RecoveryOverlay.ActionOutcome outcome = provider.reacquire(new RecoveryProvider.Request(
                    action.operationId(), action.executionId(), action.actionId(), action.attemptId(),
                    action.bindingId(), action.selector(), action.outstandingUnits(),
                    action.hardDeadlineEpochMs(), action.remainingActiveTickBudget()));
            successful = outcome instanceof RecoveryOverlay.ReplayVerifiedRemainder verified
                    && verified.remainingUnits() == 0L;
            reason = successful ? "provider_verified" : "provider_reacquire_incomplete";
            terminal = true;
        }

        @Override protected Task onTick() {
            if (!successful) stop(this);
            return null;
        }

        @Override public boolean isFinished() { return terminal && successful; }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "Durable provider reacquire"; }
        @Override public boolean isTerminal() { return terminal; }
        @Override public boolean isSuccessful() { return successful; }
        @Override public String controlledReason() { return reason; }
    }

    interface LifecycleDispatcher {
        void attemptCompleted(UUID operationId);

        java.util.concurrent.CompletionStage<
                com.player2.playerengine.agentic.resume.ChainResumeCoordinator.Result> beginHandoffAsync(
                UUID operationId,
                String causeToken,
                String reactionKindToken,
                long nowEpochMs);

        java.util.concurrent.CompletionStage<
                com.player2.playerengine.agentic.resume.ChainResumeCoordinator.Result> cancelAsync(
                UUID operationId,
                String reasonToken,
                long nowEpochMs);
    }
}
