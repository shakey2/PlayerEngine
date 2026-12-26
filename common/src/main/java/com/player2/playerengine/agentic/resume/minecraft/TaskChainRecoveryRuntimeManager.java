package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouteFailureReporter;
import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticGoalRequest;
import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepFactoryRegistry;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.ChainResumeCoordinator;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.ChainResumeWorldRuntime;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.ChainTicketStore;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CreditGuard;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.DurableClaimSnapshotAdapter;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.EffectIntentReconciler;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.PersistedIntentReconciliationGate;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryBudgetPolicy;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger;
import com.player2.playerengine.agentic.resume.RecoveryRetryBudget;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.SchematicBuildTruth;
import com.player2.playerengine.agentic.resume.SchematicMaterialAuthorityView;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.TicketMutationResult;
import com.player2.playerengine.agentic.resume.TicketOutboxDispatcher;
import com.player2.playerengine.agentic.resume.TypedValue;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.commands.ChainTicketCommandService;
import com.player2.playerengine.commands.ChainTicketCommandService.*;
import com.player2.playerengine.commands.ChainTicketCommands;
import com.player2.playerengine.commands.RecoveryCommandPolicy;
import com.player2.playerengine.commands.RecoveryPilotFixtures;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import com.player2.playerengine.commands.RecoveryPilotRuntime;
import com.player2.playerengine.commands.RecoveryPilotRuntime.ControlRequest;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.manager.ConversationManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.Function;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.cooking.FurnaceStateReader;
import com.player2.playerengine.tasks.farming.FarmFeedback;
import com.player2.playerengine.tasks.farming.FarmPlotRepairPlan;
import com.player2.playerengine.tasks.construction.schematic.SchematicFeedback;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

/** One per-server/save owner of durable ticket execution and adjacent terminal delivery. */
public final class TaskChainRecoveryRuntimeManager implements AutoCloseable {
    private static final long TERMINAL_LIFECYCLE_POLL_MS = 10L;
    public static final long CAPABILITY_BITMAP = 1L;
    private static final RecoveryServerRuntimeRegistry<MinecraftServer, TaskChainRecoveryRuntimeManager>
            SERVER_RUNTIMES = new RecoveryServerRuntimeRegistry<>();
    private static final ChainTicketCommandService.RuntimeAccess COMMAND_RUNTIME = new CommandRuntimeAccess();

    private final MinecraftServer server;
    private final String worldId;
    private final ChainTicketStore store;
    private final MinecraftChainResumeRuntimePort port;
    private final ChainResumeWorldRuntime runtime;
    private final RecoveryPilotRuntime pilots;
    private final ClaimAuthorityRegistry claimAuthorities = new ClaimAuthorityRegistry();
    private final TicketOutboxDispatcher outbox = new TicketOutboxDispatcher();
    private final Map<UUID, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    private final OperationLifecycleQueue<ChainResumeCoordinator.Result> lifecycle =
            new OperationLifecycleQueue<>();
    private final Queue<UUID> completedAttempts = new ConcurrentLinkedQueue<>();
    private final ShutdownDrainRegistry shutdownDrain = new ShutdownDrainRegistry();
    private final Map<UUID, ControlRequest> pendingPilotControls =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, CompletionStage<Void>> activeOutboxStages =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<UUID> playerOutboxDelivered = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<UUID> playerOutboxTerminalNotified =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<UUID> deliveredExperienceFeedbackReceipts =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final TerminalReceiptMarkerReconciler terminalReceiptMarkers =
            new TerminalReceiptMarkerReconciler();
    private final Map<UUID, PersistedIntentSession> persistedIntentSessions =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final SchematicBuildFactoryRegistry schematicTaskFactories =
            new SchematicBuildFactoryRegistry();
    private final SchematicBuildLiveTaskRecoveryBridge schematicCompatibilityBridge =
            SchematicBuildLiveTaskRecoveryBridge.unbound();
    private final RecoveryManagerStartup startup;
    /** Builds from before a restart that wait to go on, but the player has stopped her. */
    private final Set<UUID> stoppedWaitingBuilds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    private TaskChainRecoveryRuntimeManager(MinecraftServer server) {
        this.server = Objects.requireNonNull(server, "server");
        Path root = server.getWorldPath(LevelResource.ROOT);
        worldId = "playerengine:" + sha256(root.toAbsolutePath().normalize().toString()).substring(0, 32);
        LiveTaskRecoveryBridgeRegistry bridges = LiveTaskRecoveryBridgeRegistry.of(
                new GatherLooseItemsLiveTaskRecoveryBridge(),
                new MineBlockLiveTaskRecoveryBridge(),
                new SmeltDeferredLiveTaskRecoveryBridge(),
                new SetupFarmLiveTaskRecoveryBridge(),
                schematicCompatibilityBridge);
        ChainTicketStore.ExecutableCompatibility compatibility = ticket -> {
            if (!worldId.equals(ticket.identity().worldId())) return "world_identity_mismatch";
            if (ticket.plan().capabilityBitmap() != CAPABILITY_BITMAP) return "capability_bitmap_mismatch";
            for (StepRecoveryContract step : ticket.plan().snapshot().steps()) {
                if (bridges.find(step.kind()).isEmpty()) return "live_recovery_bridge_missing";
            }
            return null;
        };
        store = new ChainTicketStore(root, server::execute, RecoveryFaultInjector.NONE,
                System::currentTimeMillis, worldId.substring("playerengine:".length()), compatibility);
        pilots = new RecoveryPilotRuntime();
        AgenticStepFactoryRegistry taskFactories = new AgenticStepFactoryRegistry();
        taskFactories.register(AgenticSchemas.STEP_GATHER_LOOSE_ITEMS,
                new RecoveryPilotGatherStepFactory(pilots));
        taskFactories.register(AgenticSchemas.STEP_SETUP_FARM,
                new RecoveryPilotFarmStepFactory(pilots));
        port = new MinecraftChainResumeRuntimePort(taskFactories, bridges);
        runtime = new ChainResumeWorldRuntime(store, port, pilots);
        runtime.coordinator().setPreparedTaskHook(this::bindEllieGpsScopeBeforeTaskInstall);
        runtime.coordinator().setTerminalOutcomeObserver(this::observeDurableTaskBoundary);
        port.bindWorldRuntime(runtime);
        port.bindLifecycleDispatcher(new MinecraftChainResumeRuntimePort.LifecycleDispatcher() {
            @Override public void attemptCompleted(UUID operationId) {
                // The callback runs inside UserTaskChain's terminal frame. Only the manager tick
                // may drain this queue, after that frame has cleared its durable physical root.
                completedAttempts.add(operationId);
            }

            @Override public void commandCancelled(UUID operationId) {
                Session session = sessions.get(operationId);
                if (session == null || session.onTerminal == null
                        || !session.callbackDelivered.compareAndSet(false, true)) return;
                try {
                    session.onTerminal.accept(false, "cancelled");
                } catch (RuntimeException ignored) { }
            }

            @Override public CompletionStage<ChainResumeCoordinator.Result> beginHandoffAsync(
                    UUID operationId,
                    String causeToken,
                    String reactionKindToken,
                    long nowEpochMs
            ) {
                return submit(operationId, () -> runtime.beginHandoffAsync(
                        operationId, causeToken, reactionKindToken, nowEpochMs));
            }

            @Override public CompletionStage<ChainResumeCoordinator.Result> cancelAsync(
                    UUID operationId,
                    String reasonToken,
                    long nowEpochMs
            ) {
                return submitTerminal(operationId, () -> runtime.cancelAsync(
                        operationId, reasonToken, nowEpochMs));
            }
        });
        pilots.bind(new RecoveryPilotRuntime.Control() {
            @Override public Optional<RecoveryPilotRuntime.Observation> observationForAttempt(UUID attemptId) {
                return pilotObservationForAttempt(attemptId);
            }

            @Override public boolean closeGateAndRequestControlledInterrupt(ControlRequest request) {
                return closePilotGateAtBoundary(request);
            }
        });
        startup = RecoveryManagerStartup.begin(store, () -> !closed, this::recoverInFlightOutboxes);
        ChainTicketCommands.installRuntimeAccess(COMMAND_RUNTIME);
    }

    public static TaskChainRecoveryRuntimeManager forServer(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.establish(
                server, TaskChainRecoveryRuntimeManager::new);
        if (manager == null) throw new IllegalStateException("recovery runtime already shut down");
        return manager;
    }

    /** First global tick owns cold-start creation; retained tickets load but never auto-resume. */
    public static void tickServer(MinecraftServer server) {
        if (server == null) return;
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.establish(
                server, TaskChainRecoveryRuntimeManager::new);
        if (manager != null) manager.tick();
    }

    public static Set<UUID> activeOperationIds(MinecraftServer server) {
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(server);
        return manager == null ? Set.of() : manager.port.activeOperationIds();
    }

    /** True only while the live manager still owns terminal cleanup for this operation. */
    public static boolean retainsOperation(MinecraftServer server, UUID operationId) {
        if (server == null || operationId == null) return false;
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(server);
        return manager != null && manager.sessions.containsKey(operationId);
    }

    /** The companion has a saved plan, or one whose end is still being recorded. Until it is gone, no other one is accepted. */
    public static boolean hasSavedPlan(PlayerEngineController controller) {
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(controller.getWorld().getServer());
        return manager != null && manager.port.operationForBot(controller.getEntity().getUUID()) != null;
    }

    public static boolean cancelExisting(PlayerEngineController controller, String reasonToken) {
        if (controller == null || controller.getWorld() == null) return false;
        MinecraftServer server = controller.getWorld().getServer();
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(server);
        return manager != null && manager.cancelForController(controller, reasonToken);
    }

    /**
     * The player stopped her. A build from before a restart that still waits for its materials has nothing running that
     * a stop could reach, so it is marked here. Not for an unload, a death or a dismissal: after those it may go on.
     * And not for a command that the AI gives on its own, without a player who asked.
     */
    public static void stopWaitingBuilds(PlayerEngineController controller) {
        if (controller == null || controller.getWorld() == null) return;
        AutonomyRun command = AutonomyRun.current(); // NONE: a player's own command or words
        if (command != AutonomyRun.NONE && command.requesterName() == null) return;
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(controller.getWorld().getServer());
        if (manager == null) return;
        UUID botId = controller.getEntity().getUUID();
        for (ChainTicket ticket : manager.store.snapshot()) {
            if (botId.equals(ticket.identity().botUuid())
                    && SchematicBuildRecoveryContract.isRestartReattachEligible(ticket)) {
                manager.stoppedWaitingBuilds.add(ticket.operationId());
            }
        }
    }

    public static void unregisterExisting(PlayerEngineController controller, String reasonToken) {
        if (controller == null || controller.getWorld() == null) return;
        MinecraftServer server = controller.getWorld().getServer();
        TaskChainRecoveryRuntimeManager manager = SERVER_RUNTIMES.get(server);
        if (manager != null) manager.unregisterController(controller, reasonToken);
    }

    public static void shutdownAll() {
        SERVER_RUNTIMES.snapshot().forEach(TaskChainRecoveryRuntimeManager::close);
    }

    public boolean accept(
            PlayerEngineController controller,
            AgenticPlan plan,
            AgenticExecutionContext context,
            DurableChainSnapshot snapshot,
            RecoveryBudgetPolicy.FrozenBudget budget,
            BiConsumer<Boolean, String> onTerminal
    ) {
        return acceptWithAttempt(controller, plan, context, snapshot, budget,
                onTerminal, UUID.randomUUID());
    }

    /**
     * Registers the stable executable factory during server startup.  The key is contract/version
     * authority; catalog/site/mode values remain frozen in each {@link SchematicBuildRecoveryTask.TaskFactoryRequest}.
     */
    @Deprecated
    public SchematicBuildFactoryRegistry.Registration registerSchematicTaskFactory(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory taskFactory
    ) {
        return schematicTaskFactories.register(key, taskFactory);
    }

    /**
     * Complete server-start registration. The recovery bridge mints the child executor internally
     * after checkpoint admission; startup supplies only the stable factory and reconstruction
     * authority.
     */
    public SchematicBuildFactoryRegistry.Registration registerSchematicTaskFactory(
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory taskFactory,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        return schematicTaskFactories.register(key, taskFactory, reconstructionAuthority);
    }

    /** Server-start convenience used before retained-ticket scanning begins. */
    @Deprecated
    public static SchematicBuildFactoryRegistry.Registration registerSchematicTaskFactoryAtServerStart(
            MinecraftServer server,
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory taskFactory
    ) {
        return forServer(server).registerSchematicTaskFactory(key, taskFactory);
    }

    public static SchematicBuildFactoryRegistry.Registration registerSchematicTaskFactoryAtServerStart(
            MinecraftServer server,
            SchematicBuildRecoveryTask.FactoryKey key,
            SchematicBuildRecoveryTask.TaskFactory taskFactory,
            SchematicBuildReconstructionAuthority reconstructionAuthority
    ) {
        return forServer(server).registerSchematicTaskFactory(key, taskFactory,
                reconstructionAuthority);
    }

    /**
     * Compatibility overload for callers that only know the factory.  It deliberately creates an
     * incomplete binding; direct admission rejects it until the server-start child scheduler and
     * reconstruction authority are registered with the complete overload above.
     */
    @Deprecated
    public SchematicBuildFactoryRegistry.Registration registerSchematicTaskFactory(
            String ignoredCatalogGeneration,
            SchematicBuildRecoveryTask.TaskFactory taskFactory
    ) {
        RecoverySchema.requireToken(ignoredCatalogGeneration, "schematic catalog generation");
        return registerSchematicTaskFactory(SchematicBuildRecoveryTask.FactoryKey.canonical(), taskFactory);
    }

    /**
     * Direct one-step schematic admission.  It delegates to the ordinary ticket create/install/
     * outbox path; the supplied factory must be the identity-stable server-start registration,
     * while child scheduling and catalog/site reconstruction remain registered capabilities.  No
     * invocation factory or alternate claims ledger is installed here.
     */
    public boolean acceptDirectSchematic(SchematicBuildAdmissionRequest request) {
        return acceptDirectSchematicAdmission(request).accepted();
    }

    /**
     * Typed admission result for the later command integrator.  ACCEPTED means the normal durable
     * root admission was queued/committed to the manager path; terminal callback settlement remains
     * owned by the persisted completion receipt and the supplied callback, never by a new lineage.
     */
    public SchematicBuildAdmissionResult acceptDirectSchematicAdmission(
            SchematicBuildAdmissionRequest request
    ) {
        Objects.requireNonNull(request, "request");
        try {
            SchematicBuildRecoveryTask.FactoryKey key =
                    SchematicBuildRecoveryTask.FactoryKey.fromContract(request.contract());
            SchematicBuildFactoryRegistry.RegisteredFactory registered =
                    schematicTaskFactories.findBinding(key).orElse(null);
            if (registered == null || registered.taskFactory() != request.taskFactory()) {
                return SchematicBuildAdmissionResult.rejected(request.snapshot().operationId(),
                        "schematic_factory_not_registered");
            }
            if (!registered.complete()) {
                return SchematicBuildAdmissionResult.rejected(request.snapshot().operationId(),
                        "schematic_factory_capabilities_not_registered");
            }
            boolean accepted = acceptWithAttempt(request.controller(), request.plan(), request.context(),
                    request.snapshot(), request.budget(), request.onTerminal(), request.initialAttemptId());
            return accepted
                    ? SchematicBuildAdmissionResult.accepted(request.snapshot().operationId())
                    : SchematicBuildAdmissionResult.rejected(request.snapshot().operationId(),
                    "admission_rejected");
        } catch (RuntimeException rejected) {
            return SchematicBuildAdmissionResult.rejected(request.snapshot().operationId(),
                    "admission_contract_rejected");
        }
    }

    private boolean acceptWithAttempt(
            PlayerEngineController controller,
            AgenticPlan plan,
            AgenticExecutionContext context,
            DurableChainSnapshot snapshot,
            RecoveryBudgetPolicy.FrozenBudget budget,
            BiConsumer<Boolean, String> onTerminal,
            UUID initialAttemptId
    ) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(initialAttemptId, "initialAttemptId");
        AgentConversationData destination = ConversationManager.getOrCreateEventQueueData(controller);
        if (closed || controller.getOwner() == null || snapshot.steps().isEmpty()) {
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }

        UUID operationId = snapshot.operationId();
        if (sessions.containsKey(operationId) || store.get(operationId).isPresent()) {
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }
        SchematicBuildLiveTaskRecoveryBridge schematicBridge = null;
        if (snapshot.steps().size() == 1
                && SchematicBuildRecoveryContract.STEP_KIND.equals(snapshot.steps().get(0).kind())) {
            try {
                SchematicBuildRecoveryContract.FrozenSpec frozen =
                        SchematicBuildRecoveryContract.FrozenSpec.fromContract(snapshot.steps().get(0));
                if (plan.steps() == null || plan.steps().size() != 1
                        || !frozen.matchesWireArgs(plan.steps().get(0).args())
                        || controller.getWorld() == null
                        || !frozen.dimensionId().equals(controller.getWorld().dimension()
                        .location().toString())) {
                    rejectBeforeAccept(controller, "terminal_failure");
                    return false;
                }
                SchematicBuildFactoryRegistry.RegisteredFactory registered =
                        schematicTaskFactories.findBinding(
                                SchematicBuildRecoveryTask.FactoryKey.fromContract(
                                        snapshot.steps().get(0))).orElse(null);
                if (registered == null || !registered.complete()) {
                    rejectBeforeAccept(controller, "terminal_failure");
                    return false;
                }
                schematicBridge = SchematicBuildLiveTaskRecoveryBridge.serverStart(
                        registered.taskFactory(), registered.reconstructionAuthority());
            } catch (RuntimeException invalid) {
                rejectBeforeAccept(controller, "terminal_failure");
                return false;
            }
        }
        RetainedClaimMutationGate claimMutationGate = new RetainedClaimMutationGate(operationId,
                () -> runtime.runtimes().get(operationId).map(value -> value.gate()).orElse(null));
        TicketClaimMutationSink sink = new TicketClaimMutationSink(store, operationId,
                claimMutationGate::current,
                port::durableClaimWriteAcknowledged,
                port::durableReconciliationAcknowledged);
        DebitGuard guard = request -> debitDecision(request, snapshot.executionId());
        CreditGuard creditGuard = request -> creditDecision(request, snapshot.executionId());
        ClaimBackedReservationService.OpenResult opened = MinecraftDurableReservationFactory.openStrict(
                controller, snapshot, snapshot.steps().get(0).stepId(), Set.of(), UUID.randomUUID(),
                claimAuthorities, guard, creditGuard, sink,
                DurableClaimSnapshotAdapter.ClaimSemanticsResolver.defaults());
        if (opened.status() != ClaimBackedReservationService.OpenStatus.OPENED) {
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }
        ClaimBackedReservationService reservations = opened.service();

        ChainTicket ticket;
        try {
            ticket = initialTicket(controller, snapshot, budget, reservations, initialAttemptId);
        } catch (RuntimeException invalid) {
            claimAuthorities.release(opened.lease());
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }

        ConversationHistory.ReceiptReservationResult receipt = destination.reserveRecoveryFeedbackReceipt(
                snapshot.completionReceiptId(), budget.acceptedEpochMs());
        if (receipt != ConversationHistory.ReceiptReservationResult.RESERVED
                && receipt != ConversationHistory.ReceiptReservationResult.ALREADY_RESERVED) {
            claimAuthorities.release(opened.lease());
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }
        Session session = new Session(controller, context, destination, onTerminal, reservations,
                opened.lease(), claimMutationGate, operationId, snapshot.completionReceiptId(),
                claimAuthorities, false);
        if (schematicBridge != null) {
            schematicBridge.bindRuntime(operationId, context, reservations, snapshot.executionId(),
                    snapshot.completionReceiptId(), SchematicMaterialAuthorityView.beforeClaims(
                            operationId, reservations.desiredClaims(), reservations.allocationEpoch()));
        }
        if (sessions.putIfAbsent(operationId, session) != null
                || !port.registerSession(operationId, controller, plan, context, reservations)
                || (schematicBridge != null && !port.registerSchematicBridge(operationId, schematicBridge))
                || !shutdownDrain.register(session.terminalLifecycle)) {
            sessions.remove(operationId, session);
            port.unregisterSession(operationId);
            port.unregisterSchematicBridge(operationId);
            claimAuthorities.release(opened.lease());
            destination.abandonRecoveryFeedbackReceipt(snapshot.completionReceiptId());
            session.terminalLifecycle.complete(null);
            rejectBeforeAccept(controller, "terminal_failure");
            return false;
        }
        context.installDurableReservations(operationId, reservations);
        port.installHandoffHandler(controller);
        submit(operationId, () -> startup.completion().thenCompose(report -> report.success()
                ? runtime.acceptAsync(ticket, outcome -> terminalCommitted(operationId, outcome),
                System.currentTimeMillis())
                : CompletableFuture.completedFuture(
                ChainResumeCoordinator.Result.rejected(operationId, report.reasonToken()))))
                .whenComplete((result, failure) -> {
                    if (failure != null || result == null || !result.committed()) {
                        failAcceptance(operationId, "durable_accept_rejected");
                    }
                });
        return true;
    }

    public boolean cancelForController(PlayerEngineController controller, String reasonToken) {
        if (controller == null) return false;
        UUID operationId = port.operationForBot(controller.getEntity().getUUID());
        if (operationId == null) return false;
        Session session = sessions.get(operationId);
        // She was loaded again while her old plan is still being closed. That plan ends too, but it can't stop this body.
        boolean loadedAgain = session != null && session.controller != controller;
        if (session != null) {
            // The plan is over and only its result is under way: this stop is for what came after it.
            if (session.durableStopCompleted.get()) return false;
            if (!loadedAgain) {
                session.jobsAtStop = controller.getUserTaskChain().jobsAskedFor();
                session.statesAtStop = controller.defaultStatesAskedFor();
                session.stopReasonToken = bounded(reasonToken);
            }
            port.refuseNextStep(operationId);
        }
        runtime.runtimes().get(operationId).ifPresent(entry -> entry.gate().close());
        submitTerminal(operationId, () -> runtime.cancelAsync(
                operationId, bounded(reasonToken), System.currentTimeMillis()));
        return !loadedAgain;
    }

    /**
     * Binds the first EllieGPS route for a durable chain and invokes the supplied continuation only
     * after the v2 ticket revision has been durably acknowledged.
     */
    public <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            UUID operationId,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        Objects.requireNonNull(operationId, "operationId");
        ChainTicket staged = store.get(operationId).orElse(null);
        if (staged == null) {
            return CompletableFuture.failedFuture(
                    new com.player2.playerengine.agentic.resume.TicketWriteBarrier.ScopeBindingException(
                            "elliegps_scope_unavailable"));
        }
        return persistEllieGpsScopeBeforeEffectAsync(staged, gate, effect);
    }

    private <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            ChainTicket staged,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        Objects.requireNonNull(staged, "staged");
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(effect, "effect");
        UUID operationId = staged.operationId();
        Session session = sessions.get(operationId);
        ChainTicket persisted = store.get(operationId).orElse(null);
        if (session == null || persisted == null) {
            return CompletableFuture.failedFuture(
                    new com.player2.playerengine.agentic.resume.TicketWriteBarrier.ScopeBindingException(
                            "elliegps_scope_unavailable"));
        }
        if (!ChainTicketStore.ExpectedVersion.of(persisted).equals(
                ChainTicketStore.ExpectedVersion.of(staged))
                || !persisted.immutableFoundationEquals(staged)) {
            return CompletableFuture.failedFuture(
                    new com.player2.playerengine.agentic.resume.TicketWriteBarrier.ScopeBindingException(
                            "elliegps_scope_revision_stale"));
        }
        if (persisted.ellieGpsScopeToken() != null) {
            try {
                return Objects.requireNonNull(effect.apply(staged), "effect result");
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
        EllieGPSRouter.RouteResult route = session.controller.getWorld() == null
                ? new EllieGPSRouter.RouteResult(
                        null, EllieGPSRouter.RouteReason.IDENTITY_UNAVAILABLE)
                : EllieGPSRouter.forServer(session.controller.getWorld().getServer())
                        .resolve(session.controller);
        EllieGPSRouteFailureReporter.reportOnce(session.controller, route);
        if (!route.available()) {
            return CompletableFuture.failedFuture(
                    new com.player2.playerengine.agentic.resume.TicketWriteBarrier.ScopeBindingException(
                            "elliegps_scope_unavailable"));
        }
        var scope = route.access().scope();
        ChainTicket.EllieGPSScopeToken token = scope.isGlobal()
                ? ChainTicket.EllieGPSScopeToken.global()
                : ChainTicket.EllieGPSScopeToken.scoped(scope.ownerUuid(), scope.characterId());
        return store.persistEllieGpsScopeBeforeEffectAsync(
                persisted, staged, token, gate, effect);
    }

    /** Persists/injects a frozen EllieGPS lease immediately before installing a dependent task. */
    private CompletionStage<ChainTicket> bindEllieGpsScopeBeforeTaskInstall(
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask prepared,
            OperationMutationGate gate) {
        if (!port.isEllieGpsDependent(prepared)) {
            return CompletableFuture.completedFuture(ticket);
        }
        if (port.isPreparedTaskDeferred(prepared)) {
            return persistEllieGpsScopeBeforeEffectAsync(ticket, gate,
                    CompletableFuture::completedFuture);
        }
        return persistEllieGpsScopeBeforeEffectAsync(ticket, gate,
                bound -> {
                    ChainResumeRuntimePort.PortResult injected =
                            port.injectEllieGpsScope(prepared, bound);
                    if (!injected.succeeded()) {
                        return CompletableFuture.failedFuture(
                                new com.player2.playerengine.agentic.resume.TicketWriteBarrier.ScopeBindingException(
                                        injected.reasonToken()));
                    }
                    return CompletableFuture.completedFuture(bound);
                });
    }

    public void unregisterController(PlayerEngineController controller, String reasonToken) {
        if (controller == null) return;
        UUID operationId = port.operationForBot(controller.getEntity().getUUID());
        if (operationId != null) {
            runtime.runtimes().get(operationId).ifPresent(entry -> entry.gate().close());
            submitTerminal(operationId, () -> runtime.cancelAsync(operationId, bounded(reasonToken),
                    System.currentTimeMillis()));
        }
    }

    private void tick() {
        if (closed || startup.status() != RecoveryManagerStartup.Status.READY) return;
        long now = System.currentTimeMillis();
        drainCompletedAttempts();
        pollPersistedIntentReconciliations();
        runPendingPilotControls();
        reattachRetainedSchematics(now);
        for (UUID operationId : List.copyOf(sessions.keySet())) {
            if (lifecycle.isActive(operationId)) continue;
            ChainTicket ticket = store.get(operationId).orElse(null);
            if (ticket == null) {
                failAcceptance(operationId, "ticket_missing");
                continue;
            }
            observePilot(ticket);
            Session liveSession = sessions.get(operationId);
            if (liveSession != null) {
                if (ticket.state() == ChainTicketState.RECOVERY_PLANNED
                        || ticket.state() == ChainTicketState.REACQUIRING
                        || ticket.state() == ChainTicketState.REPLAYING) {
                    liveSession.notifier.notifyFirst(RecoveryStatusNotifier.Notice.RECOVERY_SCHEDULED);
                } else if (ticket.state() == ChainTicketState.WAITING_CONTEXT) {
                    liveSession.notifier.notifyFirst(RecoveryStatusNotifier.Notice.WAITING_CONTEXT);
                }
            }
            Supplier<CompletionStage<ChainResumeCoordinator.Result>> action = null;
            if (!ticket.state().isMutating() && !ticket.state().isTerminal()
                    && ticket.state() != ChainTicketState.COMPLETING
                    && runtime.runtimes().get(operationId).isPresent() && port.superseded(operationId)) {
                // Somebody gave her another job during the pause: the plan ends now and never comes back over that job.
                action = () -> runtime.cancelAsync(operationId, "cancelled", now);
            } else if (SchematicBuildRecoveryContract.isRestartReattachEligible(ticket)
                    && ticket.state() == ChainTicketState.WAITING_CONTEXT
                    && runtime.runtimes().get(operationId).isEmpty()
                    // The retained scan owns context discovery.  Do not hand a ticket with no
                    // exact owner/controller/dimension session to the coordinator: that would
                    // turn a temporarily unavailable context into a terminal failure.
                    && sessions.containsKey(operationId)) {
                action = stoppedWaitingBuilds.contains(operationId)
                        ? () -> runtime.cancelRetainedAsync(ticket, now)
                        : () -> runtime.reattachOriginalAsync(
                        ticket, outcome -> terminalCommitted(operationId, outcome), now);
            } else if (ticket.state().isMutating()) {
                action = () -> runtime.tickAsync(operationId, now);
            } else if (ticket.state() == ChainTicketState.COMPLETING) {
                action = () -> runtime.finalizeCompletingAsync(operationId);
            } else if (ticket.state() == ChainTicketState.INTERRUPTION_ACTIVE
                    // Past its deadline the plan waits for no fight. The next action then ends it.
                    && (now >= ticket.budget().absoluteHardDeadlineEpochMs() || port.reactionIsComplete(operationId))) {
                action = () -> runtime.reactionCompletedAsync(operationId);
            } else if (ticket.state() == ChainTicketState.PENDING_CASH_IN
                    || ticket.state() == ChainTicketState.WAITING_CONTEXT
                    || ticket.state() == ChainTicketState.VALIDATING
                    || ticket.state() == ChainTicketState.RECOVERY_PLANNED) {
                if (ticket.recovery().nextEligibleTick() <= server.getTickCount()) {
                    action = () -> runtime.cashInAsync(operationId, now);
                }
            } else if (ticket.state().isTerminal()) {
                if (runtime.runtimes().get(operationId).isPresent()) {
                    action = () -> runtime.finalizeTerminalRuntimeAsync(operationId);
                } else {
                    terminalCommitted(operationId, ticket.completion().terminalOutcome());
                }
            }
            if (action != null) {
                CompletionStage<ChainResumeCoordinator.Result> trackedAction = submit(operationId, action);
                trackedAction.whenComplete((result, failure) -> {
                    if (failure == null && result != null && result.ticket() != null) {
                        captureGatherCashInReconciliation(ticket.state(), result.ticket());
                        observePilot(result.ticket());
                    }
                    if (failure == null && result != null && result.committed()
                            && result.ticket() != null && liveSession != null
                            && repairSucceededTransition(
                            ticket.state(), ticket.recovery().overlay() != null,
                            result.ticket().state(), result.ticket().checkpoint().current() == null
                                    ? -1 : result.ticket().checkpoint().current().cursor(),
                            result.ticket().checkpoint().originalResumeCursor())) {
                        liveSession.repairTold = true;
                        liveSession.notifier.notifyFirst(RecoveryStatusNotifier.Notice.REPAIR_SUCCEEDED);
                    }
                });
            }
        }
        // Terminal delivery is store-owned, not session-owned.  A restart deliberately does not
        // resurrect execution, but it must continue the adjacent outbox whenever the original
        // bot/owner destination is live again.
        for (ChainTicket retained : store.snapshot()) {
            if (sessions.containsKey(retained.operationId()) || !retained.state().isTerminal()
                    || !retained.completion().isDurablyComplete()) continue;
            dispatchOutbox(retained, now);
        }
    }

    /**
     * Reattaches only startup-authenticated schematic tickets.  No new ticket/lineage is created;
     * an unavailable exact owner, dimension, generation factory, or custody epoch leaves the ticket
     * in WAITING_CONTEXT for a later tick.
     */
    private void reattachRetainedSchematics(long nowEpochMs) {
        for (ChainTicket ticket : store.snapshot()) {
            if (!SchematicBuildRecoveryContract.isRestartReattachEligible(ticket)
                    || ticket.state() != ChainTicketState.WAITING_CONTEXT
                    || sessions.containsKey(ticket.operationId())
                    || runtime.runtimes().get(ticket.operationId()).isPresent()) {
                continue;
            }
            if (!SchematicBuildRecoveryContract.beforeOriginalDeadline(ticket, nowEpochMs)) {
                // The coordinator performs the terminal CAS using the retained operation and
                // completion identities; no owner/session is needed to record deadline expiry.
                submit(ticket.operationId(), () -> runtime.expireRetainedAsync(ticket, nowEpochMs));
                continue;
            }
            if (stoppedWaitingBuilds.contains(ticket.operationId())) {
                if (!lifecycle.isActive(ticket.operationId())) {
                    submit(ticket.operationId(), () -> runtime.cancelRetainedAsync(ticket, nowEpochMs));
                }
                continue;
            }
            SchematicBuildRecoveryContract.FrozenSpec frozen;
            try {
                frozen = SchematicBuildRecoveryContract.FrozenSpec.fromContract(
                        ticket.plan().snapshot().steps().get(0));
            } catch (RuntimeException invalid) {
                continue;
            }
            SchematicBuildFactoryRegistry.RegisteredFactory registered =
                    schematicTaskFactories.findBinding(
                            SchematicBuildRecoveryTask.FactoryKey.fromContract(
                                    ticket.plan().snapshot().steps().get(0))).orElse(null);
            PlayerEngineController controller = schematicController(ticket);
            if (registered == null || !registered.complete() || controller == null
                    || controller.getWorld() == null
                    || !SchematicBuildRecoveryContract.matchesLiveIdentity(ticket,
                    controller.getOwner().getUUID(), controller.getEntity().getUUID(), worldId,
                    controller.getWorld().dimension().location().toString())) {
                continue;
            }
            AgenticPlan plan = wirePlanFromSnapshot(ticket.plan().snapshot());
            if (plan == null) continue;
            UUID operationId = ticket.operationId();
            AgenticRunState state = new AgenticRunState(operationId.toString(),
                    "schematic recovery", "schematic_recovery");
            AgenticExecutionContext context = new AgenticExecutionContext(controller, state);
            RetainedClaimMutationGate claimMutationGate = new RetainedClaimMutationGate(operationId,
                    () -> runtime.runtimes().get(operationId).map(value -> value.gate()).orElse(null));
            TicketClaimMutationSink sink = new TicketClaimMutationSink(store, operationId,
                    claimMutationGate::current, port::durableClaimWriteAcknowledged,
                    port::durableReconciliationAcknowledged);
            DebitGuard guard = request -> debitDecision(request, ticket.identity().executionId());
            CreditGuard creditGuard = request -> creditDecision(request, ticket.identity().executionId());
            UUID authorityId = UUID.nameUUIDFromBytes((operationId + ":schematic-resume-authority")
                    .getBytes(StandardCharsets.UTF_8));
            ClaimBackedReservationService.OpenResult opened =
                    MinecraftDurableReservationFactory.openStrictResume(
                            controller, operationId, ticket.claims().desiredClaims(),
                            ticket.claims().lastReconciliation(),
                            ticket.claims().lastReconciliation() == null
                                    ? 0L : ticket.claims().lastReconciliation().observationEpoch(),
                            ticket.claims().effectIntents(), ticket.claims().creditIntents(),
                            DurableClaimSnapshotAdapter.pendingProductionCapacity(
                                    ticket.plan().snapshot(), Set.of()),
                            authorityId, claimAuthorities, guard, creditGuard, sink);
            if (opened.status() != ClaimBackedReservationService.OpenStatus.OPENED) continue;
            ClaimBackedReservationService reservations = opened.service();
            SchematicMaterialAuthorityView.RehydrateResult material =
                    SchematicMaterialAuthorityView.rehydrate(
                            operationId, reservations, ticket.claims(),
                            ticket.checkpoint().current() == null
                                    ? new RecoveryCheckpoint(UUID.randomUUID(), 0,
                                    ticket.plan().snapshot().steps().get(0).stepId(),
                                    RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS,
                                    UUID.randomUUID(), ticket.budget().absoluteHardDeadlineEpochMs(),
                                    ticket.recovery().retryBudget().remainingActiveTickBudget(),
                                    ticket.plan().snapshot().steps().get(0).checkpointCodecId(),
                                    ticket.plan().snapshot().steps().get(0).codecVersion(),
                                    ticket.plan().snapshot().steps().get(0).canonicalArgs(), List.of())
                                    : ticket.checkpoint().current());
            if (!material.ready()) {
                claimAuthorities.release(opened.lease());
                continue;
            }
            SchematicBuildLiveTaskRecoveryBridge bridge =
                    SchematicBuildLiveTaskRecoveryBridge.serverStart(
                            registered.taskFactory(), registered.reconstructionAuthority());
            bridge.bindRuntime(operationId, context, reservations, ticket.identity().executionId(),
                    ticket.identity().completionReceiptId(), material.view());
            AgentConversationData destination = ConversationManager.getOrCreateEventQueueData(controller);
            ConversationHistory.ReceiptReservationResult receipt = destination
                    .reserveRecoveryFeedbackReceipt(ticket.identity().completionReceiptId(),
                            ticket.budget().createdEpochMs());
            if (receipt != ConversationHistory.ReceiptReservationResult.RESERVED
                    && receipt != ConversationHistory.ReceiptReservationResult.ALREADY_RESERVED) {
                claimAuthorities.release(opened.lease());
                continue;
            }
            Session session = new Session(controller, context, destination,
                    null, reservations, opened.lease(), claimMutationGate,
                    operationId, ticket.identity().completionReceiptId(), claimAuthorities, true);
            if (sessions.putIfAbsent(operationId, session) != null) {
                claimAuthorities.release(opened.lease());
                destination.abandonRecoveryFeedbackReceipt(ticket.identity().completionReceiptId());
                session.terminalLifecycle.complete(null);
                continue;
            }
            if (!port.registerSession(operationId, controller, plan, context, reservations)
                    || !port.registerSchematicBridge(operationId, bridge)
                    || !shutdownDrain.register(session.terminalLifecycle)) {
                sessions.remove(operationId, session);
                port.unregisterSession(operationId);
                port.unregisterSchematicBridge(operationId);
                claimAuthorities.release(opened.lease());
                destination.abandonRecoveryFeedbackReceipt(ticket.identity().completionReceiptId());
                session.terminalLifecycle.complete(null);
                continue;
            }
            context.installDurableReservations(operationId, reservations);
            AgenticRunRegistry.register(controller.getEntity().getUUID(), state);
            port.installHandoffHandler(controller);
            submit(operationId, () -> runtime.reattachOriginalAsync(
                    ticket, outcome -> terminalCommitted(operationId, outcome), nowEpochMs))
                    .whenComplete((result, failure) -> {
                    if (failure != null || result == null) {
                        handleRetainedReattachRejection(operationId, "schematic_reattach_rejected");
                    } else if (result.status() == ChainResumeCoordinator.Status.REJECTED
                            && !"schematic_material_authority_pending".equals(result.reasonToken())) {
                        handleRetainedReattachRejection(operationId, result.reasonToken());
                    } else if (result.status() == ChainResumeCoordinator.Status.DEFERRED
                                || "schematic_material_authority_pending".equals(
                                result.reasonToken())) {
                            deferSchematicReattach(operationId);
                        }
                    });
        }
    }

    /** Releases only the rebuilt live session after a custody wait; the durable ticket/claims stay. */
    private void deferSchematicReattach(UUID operationId) {
        Session session = sessions.remove(operationId);
        if (session == null) return;
        port.unregisterSession(operationId);
        port.unregisterSchematicBridge(operationId);
        claimAuthorities.release(session.authorityLease);
        session.destination.abandonRecoveryFeedbackReceipt(session.completionReceiptId);
        clearRun(session);
        finishStop(session);
        session.terminalLifecycle.complete(null);
    }

    /** A plan that came after this one has registered its own run already, and that one stays. */
    private static void clearRun(Session session) {
        UUID botUuid = session.controller.getEntity().getUUID();
        if (AgenticRunRegistry.get(botUuid).orElse(null) == session.context.runState()) {
            AgenticRunRegistry.clear(botUuid);
        }
    }

    /**
     * A coordinator rejection is only cancellable while this manager still owns its runtime entry.
     * If the coordinator already cleaned that entry, retain the authenticated ticket and tear down
     * only the speculative live session; the next exact-context tick can retry the same operation.
     */
    private void handleRetainedReattachRejection(UUID operationId, String reasonToken) {
        ChainTicket persisted = store.get(operationId).orElse(null);
        if (persisted != null && persisted.state().isTerminal()
                && persisted.completion().isDurablyComplete()) {
            terminalCommitted(operationId, persisted.completion().terminalOutcome());
            return;
        }
        if (runtime.runtimes().get(operationId).isEmpty()) {
            deferSchematicReattach(operationId);
        } else {
            failAcceptance(operationId, bounded(reasonToken));
        }
    }

    private PlayerEngineController schematicController(ChainTicket ticket) {
        for (PlayerEngineController controller : PlayerEngineController.staticControllers.values()) {
            if (controller == null || controller.getOwner() == null || controller.getWorld() == null
                    || controller.getWorld().getServer() != server
                    || !SchematicBuildRecoveryContract.matchesLiveIdentity(ticket,
                    controller.getOwner().getUUID(), controller.getEntity().getUUID(), worldId,
                    controller.getWorld().dimension().location().toString())) continue;
            return controller;
        }
        return null;
    }

    private void runPendingPilotControls() {
        for (Map.Entry<UUID, ControlRequest> entry : List.copyOf(pendingPilotControls.entrySet())) {
            if (lifecycle.isActive(entry.getKey())
                    || !pendingPilotControls.remove(entry.getKey(), entry.getValue())) continue;
            executePilotInterruptSafely(entry.getValue());
        }
    }

    /**
     * Called synchronously from OperationMutationGate.AFTER_MUTATION_GATE_OPEN. The next-step
     * ticket (including the verified mine boundary) is already durable, but root.open has not
     * returned to the coordinator and no scheduler tick can occur on the new physical task.
     */
    private boolean closePilotGateAtBoundary(ControlRequest request) {
        ChainTicket ticket = store.get(request.operationId()).orElse(null);
        var entry = runtime.runtimes().get(request.operationId()).orElse(null);
        var root = entry == null ? null : entry.root();
        if (ticket == null || entry == null || root == null || root.current() == null
                || !root.current().attemptId().equals(request.attemptId()) || entry.gate().isClosed()) {
            return false;
        }
        RecoveryPilotRuntime.Observation observation;
        try {
            observation = RecoveryPilotTicketObservation.from(ticket);
        } catch (RuntimeException invalid) {
            return false;
        }
        if (request.hook() == RecoveryPilotRuntime.PilotHook.AFTER_STEP_BOUNDARY_COMMIT
                && (!observation.mineBoundaryComplete()
                || !RecoveryPilotFixtures.SMELT_STEP_ID.equals(observation.currentStepId())
                || observation.oakLogDebitUnits() != 0L)) {
            return false;
        }
        RecoveryPilotRuntime.Registration registration = pilots.registration(
                request.operationId()).orElse(null);
        Session session = sessions.get(request.operationId());
        if (request.hook() == RecoveryPilotRuntime.PilotHook.AFTER_STEP_BOUNDARY_COMMIT
                && (registration == null || session == null
                || CommandRuntimeAccess.countOakLogs(session.controller)
                != RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT)) {
            return false;
        }
        root.closeAndQuiesce();
        if (!entry.gate().isClosed()) return false;
        return pendingPilotControls.putIfAbsent(request.operationId(), request) == null;
    }

    private Optional<RecoveryPilotRuntime.Observation> pilotObservationForAttempt(UUID attemptId) {
        for (ChainTicket ticket : store.snapshot()) {
            RecoveryCheckpoint checkpoint = ticket.checkpoint().current();
            if (checkpoint == null || !checkpoint.attemptId().equals(attemptId)
                    || pilots.result(ticket.operationId()).isEmpty()) continue;
            try {
                Session session = sessions.get(ticket.operationId());
                return Optional.of(RecoveryPilotTicketObservation.from(
                        ticket, session == null ? null : session.controller));
            } catch (RuntimeException controlledFailure) {
                pilots.controlFailed(ticket.operationId(), PilotFailure.IDENTITY_DRIFT);
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private void observePilot(ChainTicket ticket) {
        if (ticket == null || pilots.result(ticket.operationId()).isEmpty()) return;
        try {
            Session session = sessions.get(ticket.operationId());
            pilots.observe(RecoveryPilotTicketObservation.from(
                    ticket, session == null ? null : session.controller));
        } catch (RuntimeException controlledFailure) {
            pilots.controlFailed(ticket.operationId(), PilotFailure.IDENTITY_DRIFT);
        }
    }

    private void captureGatherCashInReconciliation(
            ChainTicketState priorState, ChainTicket committed) {
        RecoveryPilotRuntime.Registration registration = pilots.registration(
                committed.operationId()).orElse(null);
        if (registration == null || registration.fixture() != PilotFixture.GATHER
                || committed.claims().lastReconciliation() == null
                || committed.state() == ChainTicketState.WAITING_CONTEXT
                || committed.state() == ChainTicketState.VALIDATING
                || (priorState != ChainTicketState.PENDING_CASH_IN
                && priorState != ChainTicketState.WAITING_CONTEXT
                && priorState != ChainTicketState.VALIDATING)) {
            return;
        }
        try {
            pilots.gatherCashInReconciled(committed.operationId(),
                    RecoveryPilotTicketObservation.gatherCashInReconciliation(committed));
        } catch (RuntimeException invalidEvidence) {
            pilots.controlFailed(committed.operationId(), PilotFailure.IDENTITY_DRIFT);
        }
    }

    private void executePilotInterruptSafely(ControlRequest request) {
        try {
            executePilotInterrupt(request);
        } catch (RuntimeException controlledFailure) {
            pilots.controlFailed(request.operationId(), PilotFailure.HOOK_CONTROL_FAILED);
        }
    }

    private void executePilotInterrupt(ControlRequest request) {
        UUID operationId = request.operationId();
        if (lifecycle.isActive(operationId)) {
            pendingPilotControls.putIfAbsent(operationId, request);
            return;
        }
        Session session = sessions.get(operationId);
        ChainTicket ticket = store.get(operationId).orElse(null);
        var entry = runtime.runtimes().get(operationId).orElse(null);
        var root = entry == null ? null : entry.root();
        Task physical = session == null ? null : session.controller.getUserTaskChain().getCurrentTask();
        if (ticket == null || session == null || entry == null || root == null || physical == null
                || root.current() == null || !root.current().attemptId().equals(request.attemptId())) {
            pilots.controlFailed(operationId, PilotFailure.HANDOFF_FAILED);
            return;
        }
        root.closeAndQuiesce();
        if (!session.controller.getUserTaskChain().prepareForDurableHandoff(
                physical, TaskSuspensionCause.HIGHER_PRIORITY_CHAIN)) {
            boolean reopened = entry.liveOwner() != null
                    && root.open(ticket, entry.liveOwner(), System.currentTimeMillis(), pilots);
            pilots.controlFailed(operationId, PilotFailure.HANDOFF_FAILED);
            if (!reopened) submitTerminal(operationId, () -> runtime.cancelAsync(
                    operationId, "handoff_transition_failed", System.currentTimeMillis()));
            return;
        }
        pilots.controlledInterruptStarted(operationId);
        CompletionStage<ChainResumeCoordinator.Result> handoffStage = submit(operationId,
                () -> runtime.beginHandoffAsync(operationId,
                RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                System.currentTimeMillis()));
        handoffStage
                .whenComplete((handoff, failure) -> server.execute(() ->
                        continuePilotReaction(request, session, handoff, failure)));
    }

    private void continuePilotReaction(
            ControlRequest request,
            Session session,
            ChainResumeCoordinator.Result handoff,
            Throwable failure
    ) {
        UUID operationId = request.operationId();
        if (failure != null || handoff == null || !handoff.committed()
                || handoff.ticket() == null
                || handoff.ticket().state() != ChainTicketState.INTERRUPTION_ACTIVE) {
            pilots.controlFailed(operationId, PilotFailure.HANDOFF_FAILED);
            return;
        }
        observePilot(handoff.ticket());
        if (request.inventoryRemovalUnits() > 0) {
            RecoveryPilotRuntime.Registration registration = pilots.registration(operationId).orElse(null);
            long expectedCount = registration == null ? Long.MAX_VALUE
                    : RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT;
            if (CommandRuntimeAccess.removeOakLogs(session.controller,
                    request.inventoryRemovalUnits(), expectedCount)
                    && CommandRuntimeAccess.countOakLogs(session.controller)
                    == RecoveryPilotFixtures.MATERIAL_LOSS_COUNT) {
                pilots.mutationApplied(operationId, request.inventoryRemovalUnits());
            } else {
                pilots.controlFailed(operationId, PilotFailure.MUTATION_FAILED);
            }
        }
        pilots.cashInStarted(operationId);
        CompletionStage<ChainResumeCoordinator.Result> recoveryStage = submit(operationId, () ->
                runtime.reactionCompletedAsync(operationId).thenCompose(reaction -> {
            if (reaction == null || !reaction.committed() || reaction.ticket() == null) {
                return CompletableFuture.completedFuture(reaction);
            }
            observePilot(reaction.ticket());
            return runtime.cashInAsync(operationId, System.currentTimeMillis());
        }));
        recoveryStage.whenComplete((cashIn, cashFailure) -> server.execute(() -> {
            if (cashFailure != null || cashIn == null || !cashIn.committed()
                    || cashIn.ticket() == null) {
                pilots.controlFailed(operationId, PilotFailure.CASH_IN_FAILED);
            } else {
                observePilot(cashIn.ticket());
            }
        }));
    }

    private void pollPersistedIntentReconciliations() {
        Set<UUID> retained = new java.util.HashSet<>();
        Set<UUID> retainedExperienceReceipts = new java.util.HashSet<>();
        for (ChainTicket ticket : store.snapshot()) {
            retained.add(ticket.operationId());
            ambiguousExperienceIntents(ticket).stream()
                    .map(CreditIntent::intentId)
                    .forEach(retainedExperienceReceipts::add);
            // Retry durable ambiguity feedback independently of claim maintenance. This also covers a
            // process restart after the terminal credit CAS but before its receipt was delivered.
            deliverAmbiguousExperienceFeedback(ticket);
            if (!PersistedClaimMaintenancePolicy.requiresMaintenance(
                    ticket, sessions.containsKey(ticket.operationId()))) {
                closePersistedIntentSession(ticket.operationId());
                continue;
            }
            PersistedIntentSession session = persistedIntentSessions.get(ticket.operationId());
            if (session == null) {
                session = openPersistedIntentSession(ticket);
                if (session == null) continue;
                PersistedIntentSession raced = persistedIntentSessions.putIfAbsent(
                        ticket.operationId(), session);
                if (raced != null) {
                    releasePersistedIntentSession(session);
                    session = raced;
                }
            }
            PersistedIntentReconciliationGate.PollResult result;
            try {
                result = session.gate.poll();
            } catch (RuntimeException rejected) {
                closePersistedIntentSession(ticket.operationId());
                continue;
            }
            session.lastResult = result;
            if (result.status() == PersistedIntentReconciliationGate.GateStatus.CLEAR) {
                ChainTicket reconciled = store.get(ticket.operationId()).orElse(ticket);
                ambiguousExperienceIntents(reconciled).stream()
                        .map(CreditIntent::intentId)
                        .forEach(retainedExperienceReceipts::add);
                if (!deliverAmbiguousExperienceFeedback(reconciled)) {
                    continue;
                }
                if (reconciled.state().isTerminal()) {
                    ClaimBackedReservationService.TerminalReleaseResult release =
                            session.authority.releaseTerminal();
                    if (release.status()
                            == ClaimBackedReservationService.TerminalReleaseStatus.RELEASED
                            || release.status()
                            == ClaimBackedReservationService.TerminalReleaseStatus.PERSIST_REJECTED
                            || release.status()
                            == ClaimBackedReservationService.TerminalReleaseStatus.AUTHORITY_LOST) {
                        closePersistedIntentSession(ticket.operationId());
                    }
                } else {
                    closePersistedIntentSession(ticket.operationId());
                }
            } else if (result.status() == PersistedIntentReconciliationGate.GateStatus.RETRYABLE
                    || result.status() == PersistedIntentReconciliationGate.GateStatus.WAITING_CONTEXT) {
                closePersistedIntentSession(ticket.operationId());
            }
        }
        for (UUID operationId : List.copyOf(persistedIntentSessions.keySet())) {
            if (!retained.contains(operationId)) closePersistedIntentSession(operationId);
        }
        deliveredExperienceFeedbackReceipts.retainAll(retainedExperienceReceipts);
    }

    private boolean deliverAmbiguousExperienceFeedback(ChainTicket ticket) {
        List<CreditIntent> ambiguous = ambiguousExperienceIntents(ticket).stream()
                .filter(intent -> !deliveredExperienceFeedbackReceipts.contains(intent.intentId()))
                .toList();
        if (ambiguous.isEmpty()) {
            return true;
        }
        PlayerEngineController controller =
                PlayerEngineController.staticControllers.get(ticket.botUuid());
        if (controller == null) {
            return false;
        }
        for (CreditIntent intent : ambiguous) {
            if (!CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED
                    .reportRecoveryOnce(controller, intent.intentId())) {
                return false;
            }
            deliveredExperienceFeedbackReceipts.add(intent.intentId());
        }
        return true;
    }

    static List<CreditIntent> ambiguousExperienceIntents(ChainTicket ticket) {
        return ticket.claims().creditIntents().stream()
                .filter(intent -> intent.state() == CreditIntent.State.RECONCILED)
                .filter(intent -> intent.settlementReceipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS)
                .toList();
    }

    private PersistedIntentSession openPersistedIntentSession(ChainTicket ticket) {
        PlayerEngineController controller = PlayerEngineController.staticControllers.get(ticket.botUuid());
        RecoveryCheckpoint checkpoint = ticket.checkpoint().current();
        if (controller == null || checkpoint == null || controller.getOwner() == null
                || controller.getWorld() == null || controller.getWorld().getServer() != server
                || !controller.getOwner().getUUID().equals(ticket.identity().ownerUuid())
                || !controller.getWorld().dimension().location().toString()
                .equals(ticket.identity().dimensionId())) return null;
        OperationMutationGate writeGate = new OperationMutationGate(ticket.operationId());
        TicketClaimMutationSink sink = new TicketClaimMutationSink(store, ticket.operationId(),
                () -> writeGate, port::durableClaimWriteAcknowledged,
                port::durableReconciliationAcknowledged);
        Set<String> completed = ticket.checkpoint().boundaryRecords().stream()
                .filter(boundary -> boundary.kind()
                        == com.player2.playerengine.agentic.resume.StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE)
                .map(com.player2.playerengine.agentic.resume.StepBoundaryRecord::stepId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        long initialEpoch = ticket.claims().lastReconciliation() == null ? 0L
                : ticket.claims().lastReconciliation().observationEpoch();
        UUID authorityId = UUID.randomUUID();
        ClaimBackedReservationService.OpenResult opened = MinecraftDurableReservationFactory.openStrictResume(
                controller, ticket.operationId(), ticket.claims().desiredClaims(),
                ticket.claims().lastReconciliation(), initialEpoch,
                ticket.claims().effectIntents(), ticket.claims().creditIntents(),
                DurableClaimSnapshotAdapter.pendingProductionCapacity(ticket.plan().snapshot(), completed),
                authorityId, claimAuthorities,
                request -> debitDecision(request, ticket.identity().executionId()),
                request -> creditDecision(request, ticket.identity().executionId()), sink);
        if (opened.status() != ClaimBackedReservationService.OpenStatus.OPENED) return null;
        ClaimBackedReservationService authority = opened.service();
        try {
            authority.enterConsumer(checkpoint.activeStepId(), checkpoint.attemptId());
            PersistedIntentReconciliationGate gate = new PersistedIntentReconciliationGate(
                    authority, ticket.claims().effectIntents(), ticket.claims().creditIntents(),
                    intent -> debitReconciler(ticket, controller, intent),
                    intent -> new MinecraftFurnaceCreditIntentReconciler(controller));
            return new PersistedIntentSession(authority, opened.lease(), checkpoint.activeStepId(),
                    checkpoint.attemptId(), gate);
        } catch (RuntimeException invalid) {
            claimAuthorities.release(opened.lease());
            return null;
        }
    }

    private static EffectIntentReconciler debitReconciler(
            ChainTicket ticket, PlayerEngineController controller, EffectIntent intent) {
        RecoveryCheckpoint checkpoint = ticket.checkpoint().current();
        DesiredClaim claim = ticket.claims().desiredClaims().stream()
                .filter(candidate -> candidate.claimId().equals(intent.claimId())).findFirst().orElse(null);
        TypedValue furnaceValue = checkpoint == null ? null : checkpoint.state().get("furnace");
        TypedValue inputValue = checkpoint == null ? null : checkpoint.state().get("input");
        TypedValue fuelValue = checkpoint == null ? null : checkpoint.state().get("fuel");
        if (claim == null || !(furnaceValue instanceof TypedValue.CoordinateValue furnace)
                || !(inputValue instanceof TypedValue.ResourceValue input)) {
            return ignored -> new EffectIntentReconciler.Decision(
                    EffectIntentReconciler.Outcome.AMBIGUOUS, List.of(),
                    "persisted_debit_reconciler_missing");
        }
        ResourceKey fuel = fuelValue instanceof TypedValue.ResourceValue resource
                ? resource.value()
                : fuelValue instanceof TypedValue.TokenValue token && token.value().contains(":")
                && !"none".equals(token.value())
                ? ResourceKey.simple("minecraft:item", token.value()) : null;
        int slot = claim.claim().selector().accepts(input.value())
                ? FurnaceStateReader.SLOT_INPUT
                : fuel != null && claim.claim().selector().accepts(fuel)
                ? FurnaceStateReader.SLOT_FUEL : -1;
        if (slot < 0) {
            return ignored -> new EffectIntentReconciler.Decision(
                    EffectIntentReconciler.Outcome.AMBIGUOUS, List.of(),
                    "persisted_debit_custody_ambiguous");
        }
        return new MinecraftFurnaceTransferIntentReconciler(controller, furnace.dimensionId(),
                new BlockPos(furnace.x(), furnace.y(), furnace.z()), slot, claim.custodyIdentity());
    }

    private void closePersistedIntentSession(UUID operationId) {
        PersistedIntentSession removed = persistedIntentSessions.remove(operationId);
        if (removed != null) releasePersistedIntentSession(removed);
    }

    private void releasePersistedIntentSession(PersistedIntentSession session) {
        try {
            session.authority.leaveConsumer(session.stepId, session.attemptId);
        } catch (RuntimeException ignored) { }
        claimAuthorities.release(session.lease);
    }

    static boolean repairSucceededTransition(
            ChainTicketState beforeState,
            boolean beforeHadRecoveryOverlay,
            ChainTicketState afterState,
            int afterCursor,
            int originalResumeCursor
    ) {
        return beforeHadRecoveryOverlay
                && beforeState != null
                && !beforeState.isTerminal()
                && afterState == ChainTicketState.RUNNING
                && afterCursor == originalResumeCursor;
    }

    private CompletionStage<Void> dispatchOutbox(ChainTicket ticket, long now) {
        if (!ticket.completion().isDurablyComplete()) {
            return CompletableFuture.completedFuture(null);
        }
        return trackOutboxStage(ticket.operationId(), () -> dispatchOutboxOnce(ticket, now));
    }

    private CompletionStage<Void> trackOutboxStage(
            UUID operationId,
            Supplier<? extends CompletionStage<Void>> action
    ) {
        CompletableFuture<Void> tracked = new CompletableFuture<>();
        CompletionStage<Void> existing = activeOutboxStages.putIfAbsent(operationId, tracked);
        if (existing != null) return existing;
        Session session = sessions.get(operationId);
        boolean registered = session == null
                ? shutdownDrain.register(tracked)
                : shutdownDrain.registerChild(session.terminalLifecycle, tracked);
        if (!registered) {
            activeOutboxStages.remove(operationId, tracked);
            if (session != null && !session.terminalLifecycle.isDone()) {
                tracked.completeExceptionally(
                        new IllegalStateException("terminal outbox started outside retained shutdown scope"));
            } else {
                tracked.complete(null);
            }
            return tracked;
        }
        CompletionStage<Void> stage;
        try {
            stage = Objects.requireNonNull(action.get(), "outbox acknowledgement stage");
        } catch (RuntimeException failure) {
            stage = CompletableFuture.failedFuture(failure);
        }
        stage.whenComplete((ignored, failure) -> {
            if (failure == null) tracked.complete(null);
            else tracked.completeExceptionally(failure);
            activeOutboxStages.remove(operationId, tracked);
        });
        return tracked;
    }

    private CompletionStage<Void> dispatchOutboxOnce(ChainTicket ticket, long now) {
        TicketOutboxDispatcher.DeliveryRecord current = ticket.completion().delivery();
        TicketOutboxDispatcher.Decision decision = outbox.poll(current, now);
        return switch (decision.action()) {
            case PERSIST_THEN_DELIVER -> persistDelivery(
                    ticket, current, decision.candidate()).thenCompose(persisted ->
                    persisted == null ? CompletableFuture.completedFuture(null)
                            : deliverDestination(persisted, decision.candidate()));
            case PERSIST_UNDELIVERABLE -> persistDelivery(
                    ticket, current, decision.candidate()).thenAccept(persisted -> {
                        if (persisted != null) {
                            markDestinationTerminal(ticket.operationId(), decision.candidate(), false);
                            finishSession(ticket.operationId(), ticket.completion().terminalOutcome());
                        }
                    });
            case ACKNOWLEDGE_TICKET -> acknowledgeTicket(ticket, current, now);
            case WAIT_FOR_DESTINATION_CALLBACK -> {
                TicketOutboxDispatcher.DeliveryRecord recovered =
                        recoverOrphanedOutboxDelivery(outbox, decision);
                yield persistDelivery(ticket, current, recovered).thenApply(ignored -> null);
            }
            case WAIT_FOR_RETRY_TIME -> CompletableFuture.completedFuture(null);
            case NONE -> {
                if (current.state() == TicketOutboxDispatcher.DeliveryState.ACKNOWLEDGED) {
                    markDestinationTerminal(ticket.operationId(), current, true);
                    finishSession(ticket.operationId(), ticket.completion().terminalOutcome());
                } else if (current.state() == TicketOutboxDispatcher.DeliveryState.UNDELIVERABLE) {
                    markDestinationTerminal(ticket.operationId(), current, false);
                    finishSession(ticket.operationId(), ticket.completion().terminalOutcome());
                }
                yield CompletableFuture.completedFuture(null);
            }
            default -> CompletableFuture.completedFuture(null);
        };
    }

    private CompletionStage<Void> deliverDestination(
            ChainTicket ticket,
            TicketOutboxDispatcher.DeliveryRecord attempting
    ) {
        UUID operationId = ticket.operationId();
        DestinationTarget target = resolveDestination(ticket);
        if (target == null) {
            TicketOutboxDispatcher.DeliveryRecord next = outbox.onDestinationResult(
                    attempting, TicketOutboxDispatcher.DestinationResult.RETRYABLE_FAILURE,
                    System.currentTimeMillis());
            return persistDelivery(ticket, attempting, next).thenApply(ignored -> null);
        }
        SchematicBuildTruth truth = ticket.completion().outbox().truth();
        // The player who said stop has the answer to that already; the model still gets its line in the history.
        Session stopped = sessions.get(operationId);
        boolean droppedByStop = stopped != null && stopped.context.runState().autonomyRun().dropped();
        boolean failureTold = stopped != null && stopped.context.runState().isFailureToldToPlayer()
                && ticket.completion().terminalOutcome().terminalState() == ChainTicketState.FAILED;
        if (!droppedByStop && !failureTold && playerOutboxDelivered.add(attempting.receiptId())) {
            for (Component line : terminalPlayerLines(ticket, stopped != null && stopped.repairTold)) {
                target.controller.reportAgenticProgress(line, true);
            }
        }
        ConversationHistory.AppendOnceResult result = target.destination.enqueueRecoveryFeedbackOnce(
                attempting.receiptId(), truth == null
                        ? ticket.completion().outbox().modelReasonToken()
                        : SchematicFeedback.terminalModel(truth));
        TicketOutboxDispatcher.DestinationResult mapped = switch (result) {
            case APPENDED -> TicketOutboxDispatcher.DestinationResult.APPENDED;
            case ALREADY_PRESENT -> TicketOutboxDispatcher.DestinationResult.ALREADY_PRESENT;
            case DURABILITY_UNAVAILABLE, DURABILITY_FAILED ->
                    TicketOutboxDispatcher.DestinationResult.RETRYABLE_FAILURE;
            default -> TicketOutboxDispatcher.DestinationResult.PERMANENT_REJECTION;
        };
        TicketOutboxDispatcher.DeliveryRecord next = outbox.onDestinationResult(
                attempting, mapped, System.currentTimeMillis());
        ChainTicket latest = store.get(operationId).orElse(null);
        if (latest == null) return CompletableFuture.completedFuture(null);
        return persistDelivery(latest, attempting, next).thenCompose(persisted -> {
            if (persisted == null) return CompletableFuture.completedFuture(null);
            if (next.state() == TicketOutboxDispatcher.DeliveryState.UNDELIVERABLE) {
                markDestinationTerminal(operationId, next, false);
                finishSession(operationId, persisted.completion().terminalOutcome());
                return CompletableFuture.completedFuture(null);
            }
            return next.state() == TicketOutboxDispatcher.DeliveryState.DELIVERED_AWAITING_ACK
                    ? dispatchOutboxOnce(persisted, System.currentTimeMillis())
                    : CompletableFuture.completedFuture(null);
        });
    }

    private CompletionStage<Void> acknowledgeTicket(
            ChainTicket ticket,
            TicketOutboxDispatcher.DeliveryRecord delivered,
            long now
    ) {
        return store.acknowledgeOutboxAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket),
                delivered.receiptId(), new OperationMutationGate(ticket.operationId()))
                .thenCompose(result -> {
                    if (!result.committed()) {
                        ChainTicket latest = store.get(ticket.operationId()).orElse(null);
                        if (latest == null || !latest.completion().delivery().equals(delivered)) {
                            return CompletableFuture.completedFuture(null);
                        }
                        TicketOutboxDispatcher.DeliveryRecord retry = outbox.onAcknowledgementResult(
                                delivered, TicketOutboxDispatcher.AcknowledgementResult.RETRYABLE_FAILURE,
                                System.currentTimeMillis());
                        return persistDelivery(latest, delivered, retry).thenAccept(persisted -> {
                            if (persisted == null) return;
                            if (retry.state() == TicketOutboxDispatcher.DeliveryState.UNDELIVERABLE) {
                                markDestinationTerminal(ticket.operationId(), retry, false);
                                finishSession(ticket.operationId(), persisted.completion().terminalOutcome());
                            }
                        });
                    }
                    ChainTicket acknowledged = result.publishedTicket();
                    TicketOutboxDispatcher.DeliveryRecord next = outbox.onAcknowledgementResult(
                            delivered, TicketOutboxDispatcher.AcknowledgementResult.ACKNOWLEDGED, now);
                    return persistDelivery(acknowledged, delivered, next).thenAccept(persisted -> {
                        if (persisted == null) return;
                        markDestinationTerminal(ticket.operationId(), next, true);
                        finishSession(ticket.operationId(), persisted.completion().terminalOutcome());
                    });
                });
    }

    private CompletionStage<ChainTicket> persistDelivery(
            ChainTicket ticket,
            TicketOutboxDispatcher.DeliveryRecord expected,
            TicketOutboxDispatcher.DeliveryRecord next
    ) {
        return store.updateOutboxDeliveryAsync(ticket.operationId(), ChainTicketStore.ExpectedVersion.of(ticket),
                expected, next).handle((result, failure) -> failure == null && result != null
                && result.committed() ? result.publishedTicket() : null);
    }

    private boolean markDestinationTerminal(UUID operationId,
                                            TicketOutboxDispatcher.DeliveryRecord delivery,
                                            boolean acknowledged) {
        Session session = sessions.get(operationId);
        ChainTicket ticket = store.get(operationId).orElse(null);
        DestinationTarget target = session == null && ticket != null
                ? resolveDestination(ticket)
                : session == null ? null : new DestinationTarget(session.controller, session.destination);
        if (target == null) return false;
        boolean terminal = terminalReceiptMarkers.reconcile(delivery.receiptId(), () ->
                target.destination.markRecoveryFeedbackReceiptTerminal(delivery.receiptId(),
                        acknowledged ? RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED
                                : RecoveryFeedbackReceiptLedger.TerminalDisposition.UNDELIVERABLE,
                        System.currentTimeMillis()));
        if (terminal && !acknowledged && playerOutboxTerminalNotified.add(delivery.receiptId())) {
            target.controller.reportAgenticProgress(
                    Component.translatable("message.playerengine.recovery.outbox_undeliverable"), true);
        }
        return terminal;
    }

    private DestinationTarget resolveDestination(ChainTicket ticket) {
        PlayerEngineController controller = PlayerEngineController.staticControllers.get(ticket.botUuid());
        if (controller == null || controller.getWorld() == null
                || controller.getWorld().getServer() != server || controller.getOwner() == null
                || !controller.getOwner().getUUID().equals(ticket.identity().ownerUuid())) return null;
        return new DestinationTarget(controller, ConversationManager.getOrCreateEventQueueData(controller));
    }

    private void recoverInFlightOutboxes() {
        for (ChainTicket ticket : store.snapshot()) {
            if (!ticket.state().isTerminal() || !ticket.completion().isDurablyComplete()) continue;
            TicketOutboxDispatcher.DeliveryRecord persisted = ticket.completion().delivery();
            TicketOutboxDispatcher.DeliveryRecord recovered = outbox.recoverAfterRestart(persisted);
            if (!persisted.equals(recovered)) {
                trackOutboxStage(ticket.operationId(), () ->
                        persistDelivery(ticket, persisted, recovered).thenApply(ignored -> null));
            }
        }
    }

    private DebitGuard.Decision debitDecision(DebitGuard.Request request, UUID executionId) {
        ChainTicket ticket = store.get(request.operationId()).orElse(null);
        var entry = runtime.runtimes().get(request.operationId()).orElse(null);
        var owner = entry == null ? null : entry.liveOwner();
        if (ticket == null || ticket.ownership().leaseOwner() == null
                || ticket.ownership().leaseExpiryEpochMs() <= System.currentTimeMillis()) {
            return new DebitGuard.Decision(DebitGuard.Status.STALE_LEASE, "stale_lease");
        }
        if (ticket.budget().absoluteHardDeadlineEpochMs() <= System.currentTimeMillis()) {
            return new DebitGuard.Decision(DebitGuard.Status.DEADLINE_EXPIRED, "deadline_expired");
        }
        if (!ticket.identity().executionId().equals(executionId)
                || owner == null || !owner.executionId().equals(executionId)) {
            return new DebitGuard.Decision(DebitGuard.Status.WRONG_LIVE_OWNER, "wrong_live_owner");
        }
        boolean rootAttempt = owner.attemptId().equals(request.attemptId());
        if (!rootAttempt && !ticketAuthenticatedSchematicChildDebit(ticket, request)) {
            return new DebitGuard.Decision(DebitGuard.Status.WRONG_ATTEMPT, "wrong_attempt");
        }
        if (entry.gate().isClosed()) {
            return new DebitGuard.Decision(DebitGuard.Status.MUTATION_GATE_CLOSED,
                    "mutation_gate_closed");
        }
        boolean custody = ticket.claims().desiredClaims().stream().anyMatch(claim ->
                claim.claimId().equals(request.claimId())
                        && claim.consumerStepId().equals(request.stepId())
                        && claim.custodyIdentity().equals(request.custody()));
        return custody ? DebitGuard.Decision.authorized()
                : new DebitGuard.Decision(DebitGuard.Status.CUSTODY_MISMATCH, "custody_mismatch");
    }

    /** A schematic Place child may prepare under its own receipt attempt after its exact intent CAS. */
    private static boolean ticketAuthenticatedSchematicChildDebit(
            ChainTicket ticket,
            DebitGuard.Request request) {
        RecoveryCheckpoint checkpoint = ticket == null ? null : ticket.checkpoint().current();
        if (checkpoint == null || checkpoint.cursor() < 0
                || checkpoint.cursor() >= ticket.plan().snapshot().steps().size()) return false;
        StepRecoveryContract rootContract =
                ticket.plan().snapshot().steps().get(checkpoint.cursor());
        if (!SchematicBuildRecoveryContract.STEP_KIND.equals(rootContract.kind())
                || !rootContract.stepId().equals(checkpoint.activeStepId())
                || !request.stepId().equals(rootContract.stepId())) return false;
        Map<String, TypedValue> state = checkpoint.state();
        String attempt = tokenValue(state.get("schematic_child_attempt_id"));
        String kind = tokenValue(state.get("schematic_child_step_kind"));
        String status = tokenValue(state.get("schematic_child_status"));
        String effect = tokenValue(state.get("schematic_child_effect_kind"));
        return request.attemptId().toString().equals(attempt)
                && ("place".equals(kind) || "scaffold".equals(kind)
                || "storage_place".equals(kind))
                && ("intent".equals(status) || "retry_effect".equals(status))
                && "world_mutation".equals(effect);
    }

    private static String tokenValue(TypedValue value) {
        return value instanceof TypedValue.TokenValue token ? token.value() : null;
    }

    private CreditGuard.Decision creditDecision(CreditGuard.Request request, UUID executionId) {
        ChainTicket ticket = store.get(request.operationId()).orElse(null);
        var entry = runtime.runtimes().get(request.operationId()).orElse(null);
        var owner = entry == null ? null : entry.liveOwner();
        if (ticket == null || ticket.ownership().leaseOwner() == null
                || ticket.ownership().leaseExpiryEpochMs() <= System.currentTimeMillis()) {
            return new CreditGuard.Decision(CreditGuard.Status.STALE_LEASE, "stale_lease");
        }
        if (ticket.budget().absoluteHardDeadlineEpochMs() <= System.currentTimeMillis()) {
            return new CreditGuard.Decision(CreditGuard.Status.DEADLINE_EXPIRED, "deadline_expired");
        }
        if (!ticket.identity().executionId().equals(executionId)
                || !request.executionId().equals(executionId)
                || owner == null || !owner.executionId().equals(executionId)) {
            return new CreditGuard.Decision(CreditGuard.Status.WRONG_LIVE_OWNER, "wrong_live_owner");
        }
        if (!owner.attemptId().equals(request.attemptId())) {
            return new CreditGuard.Decision(CreditGuard.Status.WRONG_ATTEMPT, "wrong_attempt");
        }
        if (entry.gate().isClosed()) {
            return new CreditGuard.Decision(CreditGuard.Status.MUTATION_GATE_CLOSED,
                    "mutation_gate_closed");
        }
        boolean custody = ticket.claims().creditIntents().stream().anyMatch(intent ->
                intent.outputEffectId().equals(request.outputEffectId())
                        && intent.operationId().equals(request.operationId())
                        && intent.executionId().equals(request.executionId())
                        && intent.stepId().equals(request.stepId())
                        && intent.attemptId().equals(request.attemptId())
                        && intent.sourceFurnaceCustody().equals(request.sourceCustody())
                        && intent.targetBotCustody().equals(request.targetCustody()));
        return custody ? CreditGuard.Decision.authorized()
                : new CreditGuard.Decision(CreditGuard.Status.CUSTODY_MISMATCH, "custody_mismatch");
    }

    private ChainTicket initialTicket(
            PlayerEngineController controller,
            DurableChainSnapshot snapshot,
            RecoveryBudgetPolicy.FrozenBudget budget,
            ClaimBackedReservationService reservations,
            UUID attemptId
    ) {
        StepRecoveryContract first = snapshot.steps().get(0);
        RecoveryCheckpoint checkpoint = new RecoveryCheckpoint(UUID.randomUUID(), 0, first.stepId(),
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, attemptId,
                budget.hardDeadlineEpochMs(), budget.originalActiveTickBudget(),
                first.checkpointCodecId(), first.codecVersion(), first.canonicalArgs(), List.of());
        UUID ownerUuid = controller.getOwner().getUUID();
        ChainTicket.IdentityGroup identity = new ChainTicket.IdentityGroup(
                RecoverySchema.TICKET_SCHEMA_VERSION, snapshot.operationId(), snapshot.executionId(),
                snapshot.completionReceiptId(), snapshot.semanticPlanHash(),
                controller.getEntity().getUUID(), ownerUuid, worldId,
                controller.getWorld().dimension().location().toString(), "agentic_plan", "user_task_chain",
                null);
        ChainTicket.BudgetGroup budgetGroup = new ChainTicket.BudgetGroup(budget.acceptedEpochMs(),
                server.getTickCount(), budget.hardDeadlineEpochMs(),
                budget.originalActiveTickBudget());
        ChainTicket.CheckpointGroup checkpoints = new ChainTicket.CheckpointGroup(0, first.stepId(),
                null, checkpoint, null, List.of(), List.of(), List.of());
        return new ChainTicket(identity, budgetGroup,
                new ChainTicket.PlanGroup(snapshot, CAPABILITY_BITMAP), checkpoints,
                new ChainTicket.ClaimGroup(reservations.desiredClaims(), List.of(), List.of(), null,
                        "not_reconciled"),
                new ChainTicket.RecoveryGroup(null, RecoveryRetryBudget.initial(snapshot), 0L, "none"),
                new ChainTicket.OwnershipGroup(ChainTicketState.PLAN_ACCEPTING, 0L, null,
                        UUID.randomUUID(), 0L, UUID.randomUUID()), ChainTicket.CompletionGroup.empty());
    }

    /**
     * Observation only: the operation's committed terminal outcome reaches the companion's user task chain once, also
     * after a durable handoff detached its root, so a failure or cancellation ends that task there too. Runs before the
     * terminal callback; it changes no ticket, task, resume or deadline.
     */
    private void observeDurableTaskBoundary(UUID operationId, ChainTicket.TerminalOutcome outcome) {
        Session session = sessions.get(operationId);
        if (session == null || outcome == null) return;
        session.controller.getUserTaskChain().observeDurableTerminal(operationId, outcome.terminalState());
    }

    private void terminalCommitted(UUID operationId, ChainTicket.TerminalOutcome outcome) {
        Session session = sessions.get(operationId);
        if (session == null) return;
        session.pendingOutcome = outcome;
        advanceTerminalLifecycle(operationId, session);
    }

    private void advanceTerminalLifecycle(UUID operationId, Session session) {
        if (session.terminalLifecycle.isDone()
                || session.terminalRetryScheduled.get()
                || !session.terminalAdvancing.compareAndSet(false, true)) return;
        boolean retry = false;
        try {
            ChainTicket.TerminalOutcome outcome = session.pendingOutcome;
            if (outcome == null) return;
            if (!session.terminalLeaseGate.claimsReleased()) {
                RetainedTerminalClaimRelease.PollResult release = session.terminalClaimRelease.poll();
                if (release.status() == RetainedTerminalClaimRelease.Status.REJECTED
                        && release.firstRejection()) {
                    session.notifier.notifyFirst(RecoveryStatusNotifier.Notice.CLAIM_RELEASE_BLOCKED);
                }
                if (release.status() != RetainedTerminalClaimRelease.Status.RELEASED) {
                    retry = true;
                    return;
                }
                session.terminalLeaseGate.markClaimsReleased();
            }
            session.context.runState().terminal(switch (outcome.terminalState()) {
                case SUCCEEDED -> "succeeded";
                case CANCELLED -> "cancelled";
                default -> "failed";
            }, outcome.reasonToken());
            clearRun(session);
            finishStop(session);
            String stopReason = session.stopReasonToken;
            if (session.callbackDelivered.compareAndSet(false, true) && session.onTerminal != null) {
                Runnable report = () -> session.onTerminal.accept(outcome.terminalState() == ChainTicketState.SUCCEEDED,
                        terminalCallbackReason(outcome));
                try {
                    if (outcome.terminalState() == ChainTicketState.CANCELLED) {
                        session.controller.getUserTaskChain().reportCancelled(stopReason == null
                                ? StopReason.CANCELLED_SUPERSEDED : StopReason.CANCELLED_OPERATOR, report);
                    } else {
                        report.run();
                    }
                } catch (RuntimeException ignored) { }
            }
            if (session.outboxStarted.compareAndSet(false, true)) {
                ChainTicket ticket = store.get(operationId).orElse(null);
                CompletionStage<Void> delivery = ticket == null
                        ? CompletableFuture.completedFuture(null)
                        : dispatchOutbox(ticket, System.currentTimeMillis());
                delivery.whenComplete((ignored, failure) -> {
                    if (failure == null) {
                        // Outbox delivery can race the persisted claim-release poll.  Only the
                        // successful finishSession removal may close the lifecycle; otherwise a
                        // retry must remain schedulable instead of stranding the lease.
                        if (sessions.containsKey(operationId)) {
                            session.outboxStarted.set(false);
                            scheduleTerminalLifecycleRetry(operationId, session,
                                    terminalLifecycleRetryDelay(operationId,
                                            System.currentTimeMillis()));
                        } else {
                            session.terminalLifecycle.complete(null);
                        }
                    } else {
                        session.outboxStarted.set(false);
                        scheduleTerminalLifecycleRetry(operationId, session,
                                terminalLifecycleRetryDelay(operationId,
                                        System.currentTimeMillis()));
                    }
                });
            }
        } finally {
            session.terminalAdvancing.set(false);
            if (retry) scheduleTerminalLifecycleRetry(
                    operationId, session, TERMINAL_LIFECYCLE_POLL_MS);
        }
    }

    private void drainCompletedAttempts() {
        drainCompletedAttemptQueue(completedAttempts, operationId -> submit(operationId, () -> {
            ChainTicket ticket = store.get(operationId).orElse(null);
            if (closed || !sessions.containsKey(operationId) || ticket == null
                    || !ticket.state().isMutating()) {
                return CompletableFuture.completedFuture(
                        ChainResumeCoordinator.Result.rejected(
                                operationId, "completed_attempt_not_eligible"));
            }
            return runtime.tickAsync(operationId, System.currentTimeMillis());
        }));
    }

    /** Drains only an explicit manager-tick snapshot; physical callbacks merely enqueue. */
    static void drainCompletedAttemptQueue(Queue<UUID> pending, Consumer<UUID> submitter) {
        Objects.requireNonNull(pending, "completed attempt queue");
        Objects.requireNonNull(submitter, "completed attempt submitter");
        int availableAtTickStart = pending.size();
        for (int index = 0; index < availableAtTickStart; index++) {
            UUID operationId = pending.poll();
            if (operationId == null) return;
            submitter.accept(operationId);
        }
    }

    private void scheduleTerminalLifecycleRetry(UUID operationId, Session session) {
        scheduleTerminalLifecycleRetry(operationId, session, TERMINAL_LIFECYCLE_POLL_MS);
    }

    private void scheduleTerminalLifecycleRetry(
            UUID operationId,
            Session session,
            long delayMillis) {
        if (session.terminalLifecycle.isDone()
                || !session.terminalRetryScheduled.compareAndSet(false, true)) return;
        CompletableFuture.runAsync(() -> {
            if (server.isStopped()) {
                session.terminalRetryScheduled.set(false);
                session.terminalLifecycle.complete(null);
                return;
            }
            try {
                server.execute(() -> {
                    session.terminalRetryScheduled.set(false);
                    if (server.isStopped()) {
                        session.terminalLifecycle.complete(null);
                    } else {
                        advanceTerminalLifecycle(operationId, session);
                    }
                });
            } catch (RuntimeException unavailable) {
                session.terminalRetryScheduled.set(false);
            }
        }, CompletableFuture.delayedExecutor(
                Math.max(TERMINAL_LIFECYCLE_POLL_MS, delayMillis), TimeUnit.MILLISECONDS));
    }

    private long terminalLifecycleRetryDelay(UUID operationId, long nowEpochMs) {
        ChainTicket ticket = store.get(operationId).orElse(null);
        return terminalLifecycleRetryDelayMillis(ticket == null
                ? null : ticket.completion().delivery(), nowEpochMs);
    }

    static long terminalLifecycleRetryDelayMillis(
            TicketOutboxDispatcher.DeliveryRecord delivery,
            long nowEpochMs) {
        if (delivery == null || delivery.state().isTerminal()
                || delivery.nextEligibleEpochMs() <= nowEpochMs) {
            return TERMINAL_LIFECYCLE_POLL_MS;
        }
        return delivery.nextEligibleEpochMs() - nowEpochMs;
    }

    /** Stops the body, once, when the plan that took over a stop is over, or was never saved. */
    private static void finishStop(Session session) {
        if (terminalStopMayRun(session.durableStopCompleted, session.stopReasonToken)
                // "stop; goto ...": the stop is for the work that was there, not for what she was told after it.
                && session.jobsAtStop == session.controller.getUserTaskChain().jobsAskedFor()) {
            session.controller.completeDurableStop(session.stopReasonToken);
            // "stop", then "follow me": the state isn't part of the old work either.
            if (session.statesAtStop != session.controller.defaultStatesAskedFor()) {
                session.controller.getTaskRunner().enable();
            }
        }
    }

    static boolean terminalStopMayRun(AtomicBoolean completed, String stopReasonToken) {
        // Also marked without a stop: the plan's work is over, and a stop that comes later is for what she does then.
        return completed.compareAndSet(false, true) && stopReasonToken != null;
    }

    static TicketOutboxDispatcher.DeliveryRecord recoverOrphanedOutboxDelivery(
            TicketOutboxDispatcher dispatcher,
            TicketOutboxDispatcher.Decision decision) {
        if (decision.action()
                != TicketOutboxDispatcher.NextAction.WAIT_FOR_DESTINATION_CALLBACK) {
            throw new IllegalArgumentException("outbox delivery is not orphaned");
        }
        return dispatcher.recoverAfterRestart(decision.candidate());
    }

    private void finishSession(UUID operationId, ChainTicket.TerminalOutcome outcome) {
        Session session = sessions.get(operationId);
        if (session == null) return;
        // The terminal lifecycle polls the persisted claim-release marker before dispatching this
        // outbox.  Never release the local authority merely because a callback/outbox path fired.
        if (!session.terminalLeaseGate.claimsReleased()) {
            scheduleTerminalLifecycleRetry(operationId, session);
            return;
        }
        // This method is called only after the persisted outbox has reached a terminal
        // delivery state.  Keep the registry lease until both durable fences are true;
        // the gate makes retries and duplicate delivery callbacks harmless.
        if (!session.terminalLeaseGate.finishAfterOutbox()) {
            scheduleTerminalLifecycleRetry(operationId, session);
            return;
        }
        if (!sessions.remove(operationId, session)) return;
        port.unregisterSession(operationId);
        port.unregisterSchematicBridge(operationId);
        session.terminalLifecycle.complete(null);
    }

    private void failAcceptance(UUID operationId, String reason) {
        Session session = sessions.get(operationId);
        if (session == null) return;
        ChainTicket ticket = store.get(operationId).orElse(null);
        if (ticket != null) {
            if (ticket.state().isTerminal() && ticket.completion().isDurablyComplete()) {
                terminalCommitted(operationId, ticket.completion().terminalOutcome());
                return;
            }
            // A retained schematic rejection may arrive after the coordinator has already
            // removed its runtime entry.  Never submit cancelAsync for that absent owner: it
            // cannot perform a terminal CAS and would strand the speculative session/lease.
            if (session.retainedSchematic
                    && SchematicBuildRecoveryContract.isAuthenticated(ticket)
                    && runtime.runtimes().get(operationId).isEmpty()) {
                deferSchematicReattach(operationId);
                return;
            }
            runtime.runtimes().get(operationId).ifPresent(entry -> entry.gate().close());
            submitTerminal(operationId, () -> runtime.cancelAsync(operationId, "terminal_failure",
                    System.currentTimeMillis())).whenComplete((result, failure) -> {
                if (session.retainedSchematic
                        && runtime.runtimes().get(operationId).isEmpty()) {
                    ChainTicket settled = store.get(operationId).orElse(null);
                    if (settled != null && settled.state().isTerminal()
                            && settled.completion().isDurablyComplete()) {
                        terminalCommitted(operationId, settled.completion().terminalOutcome());
                    } else {
                        deferSchematicReattach(operationId);
                    }
                }
            });
            return;
        }
        if (!sessions.remove(operationId, session)) return;
        port.unregisterSession(operationId);
        port.unregisterSchematicBridge(operationId);
        claimAuthorities.release(session.authorityLease);
        session.destination.abandonRecoveryFeedbackReceipt(session.completionReceiptId);
        clearRun(session);
        session.context.runState().terminal("failed", bounded(reason));
        try {
            finishStop(session);
            rejectBeforeAccept(session.controller, "terminal_failure");
            if (session.callbackDelivered.compareAndSet(false, true) && session.onTerminal != null) {
                try {
                    session.onTerminal.accept(false, "terminal_failure");
                } catch (RuntimeException ignored) { }
            }
        } finally {
            session.terminalLifecycle.complete(null);
        }
    }

    private static void rejectBeforeAccept(PlayerEngineController controller, String closedReason) {
        controller.reportAgenticProgress(Component.translatable(playerKey(closedReason)), true);
        AiConversationFeedback.deferInfo(controller,
                "Durable task recovery rejected the operation before execution; no completion was established.");
    }

    private CompletionStage<ChainResumeCoordinator.Result> submit(
            UUID operationId,
            Supplier<CompletionStage<ChainResumeCoordinator.Result>> action
    ) {
        return lifecycle.submit(operationId, action);
    }

    private CompletionStage<ChainResumeCoordinator.Result> submitTerminal(
            UUID operationId,
            Supplier<CompletionStage<ChainResumeCoordinator.Result>> action
    ) {
        CompletableFuture<ChainResumeCoordinator.Result> terminal = new CompletableFuture<>();
        submitTerminalAttempt(operationId, action, terminal);
        return terminal;
    }

    private void submitTerminalAttempt(
            UUID operationId,
            Supplier<CompletionStage<ChainResumeCoordinator.Result>> action,
            CompletableFuture<ChainResumeCoordinator.Result> terminal
    ) {
        submit(operationId, action).whenComplete((result, failure) -> {
            if (failure != null) {
                terminal.completeExceptionally(failure);
            } else if (result != null && result.status() == ChainResumeCoordinator.Status.BUSY) {
                CompletableFuture.runAsync(() -> server.execute(() ->
                                submitTerminalAttempt(operationId, action, terminal)),
                        CompletableFuture.delayedExecutor(1L, TimeUnit.MILLISECONDS));
            } else {
                terminal.complete(result);
            }
        });
    }

    static String terminalCallbackReason(ChainTicket.TerminalOutcome outcome) {
        Objects.requireNonNull(outcome, "outcome");
        return outcome.terminalState() == ChainTicketState.SUCCEEDED ? "" : outcome.reasonToken();
    }

    /**
     * What the player still has to hear when a saved plan ends. The steps of a successful plan have told their results
     * already, so a plain success adds nothing. A farm has not: only a plan without a ticket tells its result. A plan
     * that the ticket records as repaired says so, unless the player heard it when the plan went on.
     */
    static List<Component> terminalPlayerLines(ChainTicket ticket, boolean repairTold) {
        ChainTicket.CompletionOutbox outbox = ticket.completion().outbox();
        if (outbox.truth() != null) return List.of(SchematicFeedback.terminalPlayer(outbox.truth()));
        if (ticket.completion().terminalOutcome().terminalState() != ChainTicketState.SUCCEEDED) {
            return List.of(playerTerminalComponent(outbox.playerReasonToken()));
        }
        List<Component> lines = new ArrayList<>();
        for (StepRecoveryContract step : ticket.plan().snapshot().steps()) {
            if (AgenticSchemas.STEP_SETUP_FARM.equals(step.kind())
                    && step.canonicalArgs().get("center") instanceof TypedValue.CoordinateValue center) {
                lines.add(Component.translatable("message.playerengine.farming.setup.ready",
                        FarmFeedback.formatCenter(new BlockPos(center.x(), center.y(), center.z()))));
            }
        }
        if (!repairTold && repaired(ticket.recovery().retryBudget())) {
            lines.add(playerTerminalComponent(outbox.playerReasonToken()));
        }
        return lines;
    }

    /** A repair leaves a round and its attempts. A pause for a fight leaves only fingerprints, which do not count. */
    private static boolean repaired(RecoveryRetryBudget budget) {
        return budget.recoveryRounds() > 0 || budget.totalExecutions() > 0;
    }

    private static Component playerTerminalComponent(String reason) {
        if (SchematicBuildRecoveryContract.CHECKPOINT_GRANT_UNAVAILABLE_REASON.equals(reason)) {
            return Component.translatable(
                    "command.playerengine.schematic.admission_rejected", reason);
        }
        return Component.translatable(playerKey(reason));
    }

    private static String playerKey(String reason) {
        return switch (reason) {
            case "succeeded" -> "message.playerengine.recovery.repair_succeeded";
            case "retry_exhausted" -> "message.playerengine.recovery.retry_exhausted";
            case "deadline_expired" -> "message.playerengine.recovery.deadline_expired";
            case "unsupported_replay" -> "message.playerengine.recovery.unsupported_replay";
            case "ambiguity" -> "message.playerengine.recovery.ambiguity";
            case "cancelled" -> "message.playerengine.recovery.cancelled";
            default -> "message.playerengine.recovery.terminal_failure";
        };
    }

    private static String bounded(String raw) {
        if (raw == null || raw.isBlank()) return "cancelled";
        String token = raw.replaceAll("[^A-Za-z0-9_.-]", "_");
        return token.length() > 64 ? token.substring(0, 64) : token;
    }

    private static AgenticPlan wirePlanFromSnapshot(DurableChainSnapshot snapshot) {
        try {
            List<AgenticStepSpec> steps = new ArrayList<>();
            for (StepRecoveryContract contract : snapshot.steps()) {
                Map<String, String> args = new LinkedHashMap<>();
                for (Map.Entry<String, TypedValue> entry : contract.canonicalArgs().entrySet()) {
                    TypedValue typed = entry.getValue();
                    String value;
                    if (typed instanceof TypedValue.TokenValue token) {
                        value = token.value();
                    } else if (typed instanceof TypedValue.ResourceValue resource) {
                        value = resource.value().resourceId();
                    } else if (typed instanceof TypedValue.CountValue count) {
                        value = Long.toString(count.value());
                    } else if (typed instanceof TypedValue.BooleanValue bool) {
                        value = Boolean.toString(bool.value());
                    } else if (typed instanceof TypedValue.ResourceListValue resources) {
                        value = resources.values().stream().map(ResourceKey::resourceId)
                                .collect(java.util.stream.Collectors.joining(","));
                    } else if (typed instanceof TypedValue.CoordinateValue coordinate) {
                        value = coordinate.dimensionId() + ":" + coordinate.x() + ":"
                                + coordinate.y() + ":" + coordinate.z();
                    } else if (typed instanceof TypedValue.DigestValue digest) {
                        value = digest.digest();
                    } else {
                        throw new IllegalArgumentException("unknown retained typed value");
                    }
                    args.put(entry.getKey(), value);
                }
                steps.add(new AgenticStepSpec(contract.stepId(), contract.kind(), Map.copyOf(args), null));
            }
            return steps.isEmpty() ? null : new AgenticPlan(
                    AgenticSchemas.PLAN_SCHEMA_VERSION, "retained schematic recovery",
                    List.copyOf(steps), null);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : digest) result.append(String.format("%02x", part & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class CommandRuntimeAccess implements ChainTicketCommandService.RuntimeAccess {
        @Override public boolean available() {
            return startupState() == RuntimeStartupState.READY;
        }

        @Override public RuntimeStartupState startupState() {
            boolean found = false;
            boolean loading = false;
            for (TaskChainRecoveryRuntimeManager manager : SERVER_RUNTIMES.snapshot()) {
                if (manager.closed) continue;
                found = true;
                RecoveryManagerStartup.Status status = manager.startup.status();
                if (status == RecoveryManagerStartup.Status.LOADING) loading = true;
                else if (status == RecoveryManagerStartup.Status.FAILED) {
                    return RuntimeStartupState.UNAVAILABLE;
                }
            }
            if (!found) return RuntimeStartupState.UNAVAILABLE;
            return loading ? RuntimeStartupState.STARTUP_PENDING : RuntimeStartupState.READY;
        }

        @Override public List<BoundedTicketView> listBoundedTickets() {
            List<BoundedTicketView> result = new ArrayList<>();
            for (TaskChainRecoveryRuntimeManager manager : SERVER_RUNTIMES.snapshot()) {
                for (ChainTicket ticket : manager.store.snapshot()) result.add(view(ticket));
            }
            return List.copyOf(result);
        }

        @Override public Optional<BoundedTicketView> findBoundedTicket(UUID operationId) {
            LocatedTicket located = locate(operationId);
            return located == null ? Optional.empty() : Optional.of(view(located.ticket));
        }

        @Override public Optional<PilotResult> findPilotResult(UUID operationId) {
            for (TaskChainRecoveryRuntimeManager manager : SERVER_RUNTIMES.snapshot()) {
                Optional<PilotResult> result = manager.pilots.result(operationId);
                if (result.isPresent()) return result;
            }
            return Optional.empty();
        }

        @Override public void recordOverride(OverrideAuditToken auditToken) {
            Objects.requireNonNull(auditToken, "auditToken");
            java.util.logging.Logger.getLogger(TaskChainRecoveryRuntimeManager.class.getName()).info(
                    "Recovery command override: actor=" + auditToken.actorId()
                            + " action=" + auditToken.action() + " operation="
                            + (auditToken.operationId() == null ? "none" : auditToken.operationId()));
        }

        @Override public CancelOutcome cancelTerminalAfterGateClose(CancelRequest request) {
            LocatedTicket located = locate(request.operationId());
            if (located == null) return new CancelOutcome(CancelStatus.NOT_FOUND,
                    TicketState.CANCELLED, OutcomeCode.NOT_FOUND);
            ChainTicket ticket = located.ticket;
            if (ticket.state().isTerminal()) return new CancelOutcome(CancelStatus.ALREADY_TERMINAL,
                    TicketState.valueOf(ticket.state().name()), OutcomeCode.OK);
            var entry = located.manager.runtime.runtimes().get(ticket.operationId()).orElse(null);
            if (entry == null) return new CancelOutcome(CancelStatus.REJECTED,
                    TicketState.valueOf(ticket.state().name()), OutcomeCode.CANCEL_REJECTED);
            entry.gate().close();
            located.manager.submitTerminal(ticket.operationId(), () -> located.manager.runtime.cancelAsync(
                    ticket.operationId(), "cancelled", System.currentTimeMillis()));
            return new CancelOutcome(CancelStatus.REQUESTED,
                    TicketState.valueOf(ticket.state().name()), OutcomeCode.OK);
        }

        @Override public AdoptionAssessment prepareAdoptionReadOnly(UUID operationId, ActorContext actor) {
            LocatedTicket located = locate(operationId);
            if (located == null) throw new IllegalStateException("ticket unavailable");
            ChainTicket ticket = located.ticket;
            PlayerEngineController controller = controllerFor(ticket.identity().ownerUuid(), actor.worldId());
            boolean ownerOnline = controller != null && controller.getOwner() != null;
            boolean sameBot = controller != null && controller.getEntity().getUUID().equals(ticket.botUuid());
            boolean sameWorld = located.manager == managerFor(controller);
            AdoptionBlocker blocker = adoptionBlocker(ticket, ownerOnline, sameBot, sameWorld);
            long now = System.currentTimeMillis();
            AgenticPlan adoptionPlan = wirePlan(ticket.plan().snapshot());
            long adoptionDeadline = Math.addExact(now, 1_000L);
            if (blocker == AdoptionBlocker.NONE && adoptionPlan == null) {
                blocker = AdoptionBlocker.INCOMPATIBLE;
            } else if (blocker == AdoptionBlocker.NONE) {
                adoptionDeadline = RecoveryBudgetPolicy.freeze(adoptionPlan, now).hardDeadlineEpochMs();
            }
            return new AdoptionAssessment(operationId, ticket.identity().ownerUuid(), ownerOnline, sameBot,
                    sameWorld, ticket.identity().dimensionId(), ticket.plan().capabilityBitmap() == CAPABILITY_BITMAP,
                    located.manager.store.snapshot().size() < ChainTicketStore.MAX_TICKETS_PER_WORLD,
                    blocker, ticket.recordRevision(), adoptionDeadline);
        }

        @Override public AdoptionOutcome confirmAdoptionNewLineage(AdoptionConfirmation confirmation) {
            LocatedTicket located = locate(confirmation.originalOperationId());
            if (located == null) return new AdoptionOutcome(false, null, OutcomeCode.NOT_FOUND);
            ChainTicket original = located.ticket;
            if (original.recordRevision() != confirmation.preparedRevision()
                    || !original.identity().ownerUuid().equals(confirmation.actor().actorId())) {
                return new AdoptionOutcome(false, null, OutcomeCode.INCOMPATIBLE);
            }
            PlayerEngineController controller = controllerFor(
                    original.identity().ownerUuid(), confirmation.actor().worldId());
            boolean ownerOnline = controller != null && controller.getOwner() != null;
            boolean sameBot = controller != null
                    && controller.getEntity().getUUID().equals(original.botUuid());
            boolean sameWorld = located.manager == managerFor(controller);
            if (adoptionBlocker(original, ownerOnline, sameBot, sameWorld) != AdoptionBlocker.NONE) {
                return new AdoptionOutcome(false, null, OutcomeCode.INCOMPATIBLE);
            }
            long now = System.currentTimeMillis();
            long remainingTicks = original.recovery().retryBudget().remainingActiveTickBudget();
            AgenticPlan plan = wirePlan(original.plan().snapshot());
            if (plan == null) return new AdoptionOutcome(false, null, OutcomeCode.INCOMPATIBLE);
            long policyDeadlineCeiling = RecoveryBudgetPolicy.freeze(plan, now).hardDeadlineEpochMs();
            if (now >= confirmation.authorizedDeadlineEpochMs()
                    || confirmation.authorizedDeadlineEpochMs() > policyDeadlineCeiling
                    || remainingTicks < 1L) {
                return new AdoptionOutcome(false, null, OutcomeCode.INCOMPATIBLE);
            }
            RecoveryBudgetPolicy.FrozenBudget budget = new RecoveryBudgetPolicy.FrozenBudget(
                    now, confirmation.authorizedDeadlineEpochMs(), remainingTicks);
            RecoveryContractCompiler.CompilationResult compiled = new RecoveryContractCompiler(
                    new AgenticStepFactoryRegistry().createRecoveryContractRegistry(
                            new com.player2.playerengine.agentic.resume.MinecraftRecoveryStepContractEnvironment(
                                    controller)),
                    RecoveryProtocolRegistry.standard()).compile(plan,
                    RecoveryContractCompiler.CompilationRequest.create(
                            budget.hardDeadlineEpochMs(), budget.originalActiveTickBudget(),
                            RecoverySchema.MAX_STEPS));
            if (!compiled.eligible()) {
                return new AdoptionOutcome(false, null, OutcomeCode.INCOMPATIBLE);
            }
            UUID operationId = compiled.snapshot().operationId();
            UUID attemptId = UUID.randomUUID();
            AgenticRunState state = new AgenticRunState(operationId.toString(),
                    plan.goalSummary(), "recovery_adoption");
            AgenticExecutionContext context = new AgenticExecutionContext(controller, state);
            AgenticRunRegistry.register(controller.getEntity().getUUID(), state);
            boolean accepted = located.manager.acceptWithAttempt(
                    controller, plan, context, compiled.snapshot(), budget,
                    (success, reason) -> { }, attemptId);
            if (!accepted) {
                AgenticRunRegistry.clear(controller.getEntity().getUUID());
                return new AdoptionOutcome(false, null, OutcomeCode.PRECONDITION_FAILED);
            }
            return new AdoptionOutcome(true, new NewLineage(
                    operationId, compiled.snapshot().executionId(), attemptId,
                    compiled.snapshot().completionReceiptId(), budget.hardDeadlineEpochMs()),
                    OutcomeCode.OK);
        }

        @Override public PilotAssessment preparePilotReadOnly(PilotFixture fixture, ActorContext actor) {
            boolean hooks = RecoveryCommandPolicy.testHooksEnabled(
                    System.getProperty(RecoveryCommandPolicy.TEST_HOOKS_PROPERTY));
            PlayerEngineController controller = controllerFor(actor.actorId(), actor.worldId());
            TaskChainRecoveryRuntimeManager manager = managerFor(controller);
            boolean worldReady = manager != null && controller != null && controller.getOwner() != null
                    && controller.getEntity() != null && controller.getWorld() != null
                    && manager.port.operationForBot(controller.getEntity().getUUID()) == null
                    && AgenticRunRegistry.get(controller.getEntity().getUUID()).isEmpty();
            boolean capacity = manager != null
                    && manager.store.snapshot().size() < ChainTicketStore.MAX_TICKETS_PER_WORLD
                    && manager.pilots.hasCapacity();
            CompiledPilot compiled = worldReady ? compilePilot(fixture, controller) : null;
            boolean eligible = compiled != null;
            FarmPilotReadiness farmReadiness = fixture == PilotFixture.FARM && worldReady
                    ? farmPilotReadiness(controller) : FarmPilotReadiness.NOT_READY;
            List<PilotPrecondition> conditions = new ArrayList<>();
            conditions.add(new PilotPrecondition(PilotPreconditionCode.FIXTURE_SUPPORTED, fixture != null));
            conditions.add(new PilotPrecondition(PilotPreconditionCode.TEST_HOOK_AVAILABLE, hooks));
            conditions.add(new PilotPrecondition(PilotPreconditionCode.WORLD_READY, worldReady));
            conditions.add(new PilotPrecondition(PilotPreconditionCode.STORE_CAPACITY, capacity));
            conditions.add(new PilotPrecondition(PilotPreconditionCode.FROZEN_CONTRACT_ELIGIBLE, eligible));
            if (fixture == PilotFixture.NO_DEFICIT || fixture == PilotFixture.MATERIAL_LOSS) {
                conditions.add(new PilotPrecondition(
                        PilotPreconditionCode.SIX_REACHABLE_OAK_LOG_BLOCKS,
                        worldReady && reachableOakLogs(controller)
                                >= RecoveryPilotFixtures.MATERIAL_REACHABLE_BLOCKS));
                conditions.add(new PilotPrecondition(PilotPreconditionCode.FURNACE_AVAILABLE,
                        worldReady && countInventoryItem(controller, Items.FURNACE) >= 1));
                conditions.add(new PilotPrecondition(PilotPreconditionCode.COAL_AVAILABLE,
                        worldReady && countInventoryItem(controller, Items.COAL) >= 1));
                conditions.add(new PilotPrecondition(PilotPreconditionCode.STARTING_OAK_LOGS_EMPTY,
                        worldReady && countOakLogs(controller) == 0));
                conditions.add(new PilotPrecondition(PilotPreconditionCode.LOGS_EXCLUDED_AS_FUEL,
                        compiled != null && compiled.logsExcludedAsFuel()));
            } else if (fixture == PilotFixture.GATHER) {
                conditions.add(new PilotPrecondition(PilotPreconditionCode.GATHER_CONTEXT_READY,
                        worldReady && gatherContextReady(controller)));
            } else if (fixture == PilotFixture.FARM) {
                conditions.add(new PilotPrecondition(PilotPreconditionCode.FARM_CENTER_FROZEN,
                        farmReadiness.centerReady()));
                conditions.add(new PilotPrecondition(PilotPreconditionCode.FARM_MUTATION_AVAILABLE,
                        farmReadiness.mutationAvailable()));
            }
            List<PilotPrecondition> frozenConditions = List.copyOf(conditions);
            boolean allowed = frozenConditions.stream().allMatch(PilotPrecondition::passed);
            long preparedRevision = allowed
                    ? pilotPreparedRevision(fixture, actor, manager, controller, compiled) : 0L;
            return new PilotAssessment(allowed, frozenConditions, preparedRevision,
                    allowed ? OutcomeCode.OK : OutcomeCode.PRECONDITION_FAILED);
        }

        @Override public PilotOutcome confirmPilot(PilotConfirmation confirmation) {
            PilotAssessment assessment = preparePilotReadOnly(confirmation.fixture(), confirmation.actor());
            if (!assessment.allowed() || assessment.preparedRevision() != confirmation.preparedRevision()) {
                return new PilotOutcome(false, null, null, OutcomeCode.PRECONDITION_FAILED);
            }
            PlayerEngineController controller = controllerFor(
                    confirmation.actor().actorId(), confirmation.actor().worldId());
            TaskChainRecoveryRuntimeManager manager = managerFor(controller);
            if (manager == null) {
                return new PilotOutcome(false, null, null, OutcomeCode.RUNTIME_UNAVAILABLE);
            }
            CompiledPilot pilot = compilePilot(confirmation.fixture(), controller);
            if (pilot == null) {
                return new PilotOutcome(false, null, null, OutcomeCode.INCOMPATIBLE);
            }
            UUID operationId = pilot.compiled().snapshot().operationId();
            UUID initialAttemptId = UUID.randomUUID();
            AgenticRunState state = new AgenticRunState(operationId.toString(),
                    pilot.plan().goalSummary(), "recovery_test_fixture");
            AgenticExecutionContext context = new AgenticExecutionContext(controller, state);
            AgenticRunRegistry.register(controller.getEntity().getUUID(), state);
            BlockPos center = controller.getEntity().blockPosition();
            long expectedFarmCenter = confirmation.fixture() == PilotFixture.FARM
                    ? center.asLong() : 0L;
            RecoveryPilotRuntime.Registration registration = new RecoveryPilotRuntime.Registration(
                    confirmation.fixture(), operationId, pilot.compiled().snapshot().executionId(),
                    pilot.compiled().snapshot().completionReceiptId(), initialAttemptId,
                    controller.getEntity().getUUID(), pilot.budget().hardDeadlineEpochMs(),
                    expectedFarmCenter, pilot.materialDemandUnits(),
                    0L,
                    pilot.recipeFingerprintAccepted(), pilot.logsExcludedAsFuel());
            try {
                manager.pilots.register(registration);
            } catch (RuntimeException registrationRejected) {
                AgenticRunRegistry.clear(controller.getEntity().getUUID());
                return new PilotOutcome(false, null, null, OutcomeCode.PRECONDITION_FAILED);
            }
            boolean accepted = manager.acceptWithAttempt(
                    controller, pilot.plan(), context, pilot.compiled().snapshot(), pilot.budget(),
                    (success, reason) -> manager.pilots.terminalCallback(operationId, success),
                    initialAttemptId);
            if (!accepted) {
                AgenticRunRegistry.clear(controller.getEntity().getUUID());
                manager.pilots.startRejected(operationId);
                manager.pilots.forget(operationId);
                return new PilotOutcome(false, null, null, OutcomeCode.PRECONDITION_FAILED);
            }
            manager.pilots.accepted(operationId);
            return new PilotOutcome(true, operationId,
                    manager.pilots.result(operationId).orElseThrow(), OutcomeCode.OK);
        }

        private static BoundedTicketView view(ChainTicket ticket) {
            RecoveryCheckpoint current = ticket.checkpoint().current();
            String currentStep = current == null ? "none" : current.activeStepId();
            int resumeCursor = ticket.checkpoint().originalResumeCursor();
            String resumeStep = resumeCursor >= 0 && resumeCursor < ticket.plan().snapshot().steps().size()
                    ? ticket.plan().snapshot().steps().get(resumeCursor).stepId() : "none";
            long claimed = 0L;
            for (var claim : ticket.claims().desiredClaims()) {
                claimed = RecoverySchema.checkedAdd(claimed, claim.reconciledUnits(), "inspect claimed units");
            }
            List<DeficitEntry> deficits = new ArrayList<>();
            long totalDeficit = 0L;
            ReconciliationReport report = ticket.claims().lastReconciliation();
            if (report != null) for (var deficit : report.deficits()) {
                String resource = deficit.selector().species().get(0).resourceId();
                deficits.add(new DeficitEntry(resource, deficit.missingUnits()));
                totalDeficit = RecoverySchema.checkedAdd(totalDeficit, deficit.missingUnits(),
                        "inspect deficit units");
            }
            String rewind = "none";
            List<String> replay = new ArrayList<>();
            List<String> reacquire = new ArrayList<>();
            if (ticket.recovery().overlay() != null) {
                var overlay = ticket.recovery().overlay();
                if (overlay.rewindFrontier() < ticket.plan().snapshot().steps().size()) {
                    rewind = ticket.plan().snapshot().steps().get(overlay.rewindFrontier()).stepId();
                }
                for (var action : overlay.actions()) {
                    if (action instanceof RecoveryOverlay.ReplayAction value) replay.add(value.stepId());
                    else if (action instanceof RecoveryOverlay.ReacquireAction value) {
                        reacquire.add(value.providerId());
                    }
                }
            }
            long remainingDeadline = Math.max(0L, ticket.budget().absoluteHardDeadlineEpochMs()
                    - System.currentTimeMillis());
            RecoveryRetryBudget retry = ticket.recovery().retryBudget();
            return new BoundedTicketView(ticket.operationId(), ticket.identity().ownerUuid(), ticket.botUuid(),
                    TicketState.valueOf(ticket.state().name()), currentStep, resumeStep,
                    ticket.identity().interruptionOriginToken(), ticket.claims().desiredClaims().size(),
                    claimed, totalDeficit, deficits, rewind, replay, reacquire, retry.recoveryRounds(),
                    retry.totalExecutions(), ticket.recovery().nextEligibleTick(), remainingDeadline,
                    terminalReason(ticket), outboxState(ticket), adoptionBlocker(ticket, true, true, true));
        }

        private static TerminalReason terminalReason(ChainTicket ticket) {
            if (!ticket.completion().isDurablyComplete()) return TerminalReason.NONE;
            return switch (ticket.completion().terminalOutcome().reasonToken()) {
                case "succeeded" -> TerminalReason.SUCCEEDED;
                case "cancelled" -> TerminalReason.CANCELLED;
                case "retry_exhausted" -> TerminalReason.RETRY_EXHAUSTED;
                case "unsupported_replay" -> TerminalReason.UNSUPPORTED_REPLAY;
                case "deadline_expired" -> TerminalReason.DEADLINE_EXPIRED;
                case "ambiguity" -> TerminalReason.AMBIGUITY;
                default -> TerminalReason.TERMINAL_FAILURE;
            };
        }

        private static OutboxAcknowledgement outboxState(ChainTicket ticket) {
            if (!ticket.completion().isDurablyComplete()) return OutboxAcknowledgement.NOT_REQUIRED;
            return switch (ticket.completion().delivery().state()) {
                case ACKNOWLEDGED -> OutboxAcknowledgement.ACKNOWLEDGED;
                case UNDELIVERABLE -> OutboxAcknowledgement.UNDELIVERABLE;
                default -> OutboxAcknowledgement.PENDING;
            };
        }

        private static AdoptionBlocker adoptionBlocker(
                ChainTicket ticket, boolean ownerOnline, boolean sameBot, boolean sameWorld) {
            if (ticket.state() != ChainTicketState.ORPHANED) return AdoptionBlocker.NOT_ORPHANED;
            AdoptionBlocker terminal = switch (ticket.identity().interruptionOriginToken()) {
                case "owner_cancelled", "operator_cancelled" -> AdoptionBlocker.OWNER_CANCELLED;
                case "owner_disconnected" -> AdoptionBlocker.OWNER_DISCONNECTED;
                case "owner_despawned" -> AdoptionBlocker.OWNER_DESPAWNED;
                case "runner_shutdown" -> AdoptionBlocker.ORDERLY_SHUTDOWN;
                default -> !ownerOnline ? AdoptionBlocker.OWNER_OFFLINE
                        : !sameBot ? AdoptionBlocker.NOT_CONTROLLING_SAME_BOT
                        : !sameWorld ? AdoptionBlocker.DIFFERENT_WORLD : AdoptionBlocker.NONE;
            };
            if (terminal != AdoptionBlocker.NONE) return terminal;
            if (ticket.plan().capabilityBitmap() != CAPABILITY_BITMAP) {
                return AdoptionBlocker.INCOMPATIBLE;
            }
            if (ticket.claims().lastReconciliation() != null
                    && !ticket.claims().lastReconciliation().ambiguities().isEmpty()) {
                return AdoptionBlocker.AMBIGUOUS;
            }
            if (ticket.claims().effectIntents().stream()
                    .anyMatch(intent -> intent.state() != EffectIntent.State.RECONCILED)
                    || ticket.claims().creditIntents().stream()
                    .anyMatch(intent -> intent.state() != CreditIntent.State.RECONCILED)) {
                return AdoptionBlocker.AMBIGUOUS;
            }
            if (ticket.plan().snapshot().steps().stream().anyMatch(step ->
                    step.replayClass() == com.player2.playerengine.agentic.resume.ReplayClass.NON_REPLAYABLE
                            || step.worldEffects().stream().anyMatch(effect ->
                            effect.replayClass()
                                    == com.player2.playerengine.agentic.resume.ReplayClass.NON_REPLAYABLE))) {
                return AdoptionBlocker.NON_REPLAYABLE;
            }
            RecoveryCheckpoint current = ticket.checkpoint().current();
            if (current == null || current.cursor() != 0
                    || current.phase() != RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS
                    || !ticket.checkpoint().receiptLedger().isEmpty()
                    || ticket.claims().desiredClaims().stream().anyMatch(claim ->
                    claim.reconciledUnits() != 0L)) {
                return AdoptionBlocker.INCOMPATIBLE;
            }
            return AdoptionBlocker.NONE;
        }

        private static AgenticPlan wirePlan(DurableChainSnapshot snapshot) {
            List<AgenticStepSpec> steps = new ArrayList<>();
            for (StepRecoveryContract contract : snapshot.steps()) {
                Map<String, String> args = new LinkedHashMap<>();
                for (Map.Entry<String, TypedValue> entry : contract.canonicalArgs().entrySet()) {
                    String value = wireValue(entry.getValue());
                    if (value == null) return null;
                    args.put(entry.getKey(), value);
                }
                steps.add(new AgenticStepSpec(contract.stepId(), contract.kind(), Map.copyOf(args), null));
            }
            return steps.isEmpty() ? null : new AgenticPlan(
                    AgenticSchemas.PLAN_SCHEMA_VERSION, "adopted durable recovery",
                    List.copyOf(steps), null);
        }

        private static String wireValue(TypedValue value) {
            if (value instanceof TypedValue.TokenValue token) return token.value();
            if (value instanceof TypedValue.ResourceValue resource) {
                return resource.value().resourceId();
            }
            if (value instanceof TypedValue.CountValue count) return Long.toString(count.value());
            if (value instanceof TypedValue.BooleanValue bool) return Boolean.toString(bool.value());
            if (value instanceof TypedValue.ResourceListValue resources) {
                return resources.values().stream().map(ResourceKey::resourceId)
                        .collect(java.util.stream.Collectors.joining(","));
            }
            return null;
        }

        private static LocatedTicket locate(UUID operationId) {
            for (TaskChainRecoveryRuntimeManager manager : SERVER_RUNTIMES.snapshot()) {
                ChainTicket ticket = manager.store.get(operationId).orElse(null);
                if (ticket != null) return new LocatedTicket(manager, ticket);
            }
            return null;
        }

        private static TaskChainRecoveryRuntimeManager managerFor(PlayerEngineController controller) {
            if (controller == null || controller.getWorld() == null) return null;
            return SERVER_RUNTIMES.get(controller.getWorld().getServer());
        }

        private static PlayerEngineController controllerFor(UUID ownerId, String dimensionId) {
            for (PlayerEngineController controller : PlayerEngineController.staticControllers.values()) {
                if (controller.getOwner() != null && controller.getOwner().getUUID().equals(ownerId)
                        && controller.getWorld() != null
                        && controller.getWorld().dimension().location().toString().equals(dimensionId)) {
                    return controller;
                }
            }
            return null;
        }

        private static AgenticPlan pilotPlan(PilotFixture fixture, PlayerEngineController controller) {
            return switch (fixture) {
                case NO_DEFICIT, MATERIAL_LOSS -> RecoveryPilotFixtures.materialPlan();
                case GATHER -> RecoveryPilotFixtures.gatherPlan();
                case FARM -> {
                    var center = controller.getEntity().blockPosition();
                    yield RecoveryPilotFixtures.farmPlan(
                            center.getX(), center.getY(), center.getZ());
                }
            };
        }

        private static CompiledPilot compilePilot(
                PilotFixture fixture, PlayerEngineController controller) {
            if (fixture == null || controller == null) return null;
            try {
                AgenticPlan plan = pilotPlan(fixture, controller);
                RecoveryBudgetPolicy.FrozenBudget budget = RecoveryBudgetPolicy.freeze(
                        plan, System.currentTimeMillis());
                RecoveryContractCompiler.CompilationResult compiled = new RecoveryContractCompiler(
                        new AgenticStepFactoryRegistry().createRecoveryContractRegistry(
                                new com.player2.playerengine.agentic.resume.MinecraftRecoveryStepContractEnvironment(
                                        controller)),
                        RecoveryProtocolRegistry.standard()).compile(plan,
                        RecoveryContractCompiler.CompilationRequest.create(
                                budget.hardDeadlineEpochMs(), budget.originalActiveTickBudget(),
                                RecoverySchema.MAX_STEPS));
                if (!compiled.eligible()) return null;
                long materialDemand = 0L;
                boolean recipeFingerprint = false;
                boolean logsExcludedAsFuel = false;
                if (fixture == PilotFixture.NO_DEFICIT || fixture == PilotFixture.MATERIAL_LOSS) {
                    StepRecoveryContract smelt = compiled.snapshot().steps().stream()
                            .filter(step -> RecoveryPilotFixtures.SMELT_STEP_ID.equals(step.stepId()))
                            .findFirst().orElse(null);
                    if (smelt == null) return null;
                    ResourceKey oakLog = ResourceKey.simple(
                            "minecraft:item", RecoveryPilotFixtures.OAK_LOG_ITEM_ID);
                    ResourceKey coal = ResourceKey.simple("minecraft:item", "minecraft:coal");
                    int oakClaims = 0;
                    boolean acceptedFuel = false;
                    for (var claim : smelt.inputs()) {
                        if (claim.selector().accepts(oakLog)) {
                            oakClaims++;
                            materialDemand = RecoverySchema.checkedAdd(
                                    materialDemand, claim.requiredUnits(), "pilot oak-log demand");
                        }
                        if (claim.selector().accepts(coal) && !claim.selector().accepts(oakLog)) {
                            acceptedFuel = true;
                        }
                    }
                    TypedValue fingerprint = smelt.canonicalArgs().get("recipe_fingerprint");
                    recipeFingerprint = fingerprint instanceof TypedValue.DigestValue digest
                            && "sha256".equals(digest.algorithm());
                    boolean charcoalFour = smelt.outputs().size() == 1
                            && smelt.outputs().get(0).selector().accepts(ResourceKey.simple(
                                    "minecraft:item", RecoveryPilotFixtures.CHARCOAL_ITEM_ID))
                            && smelt.outputs().get(0).maximumFixedUnits()
                                    == RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT;
                    logsExcludedAsFuel = oakClaims == 1 && acceptedFuel;
                    if (materialDemand != RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT
                            || !recipeFingerprint || !charcoalFour || !logsExcludedAsFuel) return null;
                }
                return new CompiledPilot(plan, budget, compiled, materialDemand,
                        recipeFingerprint, logsExcludedAsFuel);
            } catch (RuntimeException incompatible) {
                return null;
            }
        }

        private static long pilotPreparedRevision(
                PilotFixture fixture,
                ActorContext actor,
                TaskChainRecoveryRuntimeManager manager,
                PlayerEngineController controller,
                CompiledPilot compiled
        ) {
            BlockPos center = controller.getEntity().blockPosition();
            String material = fixture.fixtureId() + '|' + fixture.fixtureVersion() + '|'
                    + actor.kind().name() + '|' + actor.actorId() + '|' + actor.worldId() + '|'
                    + manager.worldId + '|' + manager.store.snapshot().size() + '|'
                    + center.asLong() + '|' + reachableOakLogs(controller) + '|'
                    + countOakLogs(controller) + '|' + countInventoryItem(controller, Items.FURNACE) + '|'
                    + countInventoryItem(controller, Items.COAL) + '|'
                    + compiled.compiled().snapshot().semanticPlanHash();
            return Long.parseUnsignedLong(sha256(material).substring(0, 16), 16) & Long.MAX_VALUE;
        }

        private static int countOakLogs(PlayerEngineController controller) {
            if (controller == null) return 0;
            var inventory = controller.getInventory();
            int count = 0;
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                if (inventory.getItem(slot).is(Items.OAK_LOG)) count += inventory.getItem(slot).getCount();
            }
            return count;
        }

        private static int reachableOakLogs(PlayerEngineController controller) {
            if (controller == null || controller.getWorld() == null) return 0;
            var origin = controller.getEntity().blockPosition();
            int count = 0;
            for (var pos : controller.getBlockScanner().getKnownLocations(Blocks.OAK_LOG)) {
                if (!controller.getBlockScanner().isUnreachable(pos)
                        && pos.distSqr(origin) <= 64.0 && ++count >= 6) return count;
            }
            return count;
        }

        private static boolean gatherContextReady(PlayerEngineController controller) {
            if (controller == null || controller.getEntity() == null
                    || controller.getEntityTracker() == null) return false;
            var drops = controller.getEntityTracker().getItemDropsWithin(
                    controller.getEntity().position(), RecoveryPilotFixtures.MATERIAL_RADIUS,
                    entity -> !entity.isRemoved() && !entity.getItem().isEmpty()
                            && entity.getItem().is(Items.OAK_LOG));
            if (drops.isEmpty()) return false;
            int[] stackUnits = drops.stream().mapToInt(
                    entity -> Math.max(1, entity.getItem().getCount())).toArray();
            return GatherLooseItemsTask.pickupCohortFitsRecoveryBounds(
                    stackUnits,
                    RecoveryPilotFixtures.GATHER_MAX_ITEMS,
                    RecoveryPilotFixtures.GATHER_MAX_ITEMS,
                    RecoveryPilotFixtures.GATHER_MAX_STACKS,
                    RecoveryPilotFixtures.GATHER_MAX_STACKS);
        }

        private static FarmPilotReadiness farmPilotReadiness(
                PlayerEngineController controller) {
            if (controller == null || controller.getWorld() == null
                    || controller.getEntity() == null) return FarmPilotReadiness.NOT_READY;
            try {
                FarmPlotRepairPlan.ScanResult scan = FarmPlotRepairPlan.scan(
                        controller.getWorld(), controller.getEntity().blockPosition());
                if (!scan.ready()) return FarmPilotReadiness.NOT_READY;
                FarmPlotRepairPlan plan = scan.plan();
                int mutations = Math.addExact(plan.clearActions().size(),
                        Math.addExact(plan.fillActions().size(), plan.tillActions().size()));
                if (!plan.centerHasWaterSource()) mutations = Math.addExact(mutations, 1);
                return new FarmPilotReadiness(true, mutations > 0);
            } catch (RuntimeException unavailable) {
                return FarmPilotReadiness.NOT_READY;
            }
        }

        private static int countInventoryItem(
                PlayerEngineController controller, net.minecraft.world.item.Item item) {
            if (controller == null || item == null) return 0;
            int count = 0;
            var inventory = controller.getInventory();
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (!stack.isEmpty() && stack.getItem() == item) count += stack.getCount();
            }
            return count;
        }

        private static boolean removeOakLogs(
                PlayerEngineController controller, int amount, long expectedCount) {
            if (controller == null || amount != RecoveryPilotFixtures.MATERIAL_LOSS_COUNT
                    || expectedCount != RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT
                    || countOakLogs(controller) != expectedCount) return false;
            var inventory = controller.getInventory();
            int remaining = amount;
            for (int slot = 0; slot < inventory.getContainerSize() && remaining > 0; slot++) {
                if (!inventory.getItem(slot).is(Items.OAK_LOG)) continue;
                int removed = Math.min(remaining, inventory.getItem(slot).getCount());
                inventory.removeItem(slot, removed);
                remaining -= removed;
            }
            inventory.setChanged();
            return remaining == 0
                    && countOakLogs(controller) == RecoveryPilotFixtures.MATERIAL_LOSS_COUNT;
        }

        private record CompiledPilot(
                AgenticPlan plan,
                RecoveryBudgetPolicy.FrozenBudget budget,
                RecoveryContractCompiler.CompilationResult compiled,
                long materialDemandUnits,
                boolean recipeFingerprintAccepted,
                boolean logsExcludedAsFuel
        ) {}

        private record FarmPilotReadiness(boolean centerReady, boolean mutationAvailable) {
            private static final FarmPilotReadiness NOT_READY =
                    new FarmPilotReadiness(false, false);
        }

        private record LocatedTicket(TaskChainRecoveryRuntimeManager manager, ChainTicket ticket) {}
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        List<CompletableFuture<?>> terminalizations = new ArrayList<>();
        terminalizations.add(shutdownDrain.seal());
        for (UUID operationId : List.copyOf(sessions.keySet())) {
            runtime.runtimes().get(operationId).ifPresent(entry -> entry.gate().close());
            Session session = sessions.get(operationId);
            if (session == null) continue;
            CompletionStage<ChainResumeCoordinator.Result> cancellation = submitTerminal(operationId,
                    () -> runtime.cancelAsync(operationId, "runner_shutdown",
                            System.currentTimeMillis()));
            CompletionStage<Void> terminalization = cancellation.handle((result, failure) -> null)
                    .thenCompose(ignored -> {
                        ChainTicket terminal = store.get(operationId).orElse(null);
                        if (terminal != null && terminal.state().isTerminal()
                                && terminal.completion().isDurablyComplete()) {
                            terminalCommitted(operationId, terminal.completion().terminalOutcome());
                        }
                        return session.terminalLifecycle;
                    });
            terminalizations.add(terminalization.toCompletableFuture());
        }
        SERVER_RUNTIMES.stop(server, this);
        closeAfterTerminalizations(terminalizations, () -> {
            for (UUID operationId : List.copyOf(persistedIntentSessions.keySet())) {
                closePersistedIntentSession(operationId);
            }
            store.close();
        }, 5_000L);
    }

    /** Never waits on the server thread for continuations which are themselves queued to it. */
    static void closeAfterTerminalizations(
            List<CompletableFuture<?>> terminalizations,
            Runnable closeAction,
            long fallbackDelayMs
    ) {
        ShutdownTerminalizationGate.closeAfter(terminalizations, closeAction, fallbackDelayMs);
    }

    private static final class PersistedIntentSession {
        private final ClaimBackedReservationService authority;
        private final ClaimAuthorityRegistry.AuthorityLease lease;
        private final String stepId;
        private final UUID attemptId;
        private final PersistedIntentReconciliationGate gate;
        private volatile PersistedIntentReconciliationGate.PollResult lastResult;

        private PersistedIntentSession(
                ClaimBackedReservationService authority,
                ClaimAuthorityRegistry.AuthorityLease lease,
                String stepId,
                UUID attemptId,
                PersistedIntentReconciliationGate gate
        ) {
            this.authority = Objects.requireNonNull(authority, "authority");
            this.lease = Objects.requireNonNull(lease, "lease");
            this.stepId = RecoverySchema.requireStepId(stepId, "stepId");
            this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
            this.gate = Objects.requireNonNull(gate, "gate");
        }
    }

    private static final class Session {
        private final PlayerEngineController controller;
        private final AgenticExecutionContext context;
        private final AgentConversationData destination;
        private final BiConsumer<Boolean, String> onTerminal;
        private final ClaimBackedReservationService reservations;
        private final ClaimAuthorityRegistry.AuthorityLease authorityLease;
        private final RetainedClaimMutationGate claimMutationGate;
        private final UUID completionReceiptId;
        private final RecoveryStatusNotifier notifier;
        private final RetainedTerminalClaimRelease terminalClaimRelease;
        private final java.util.concurrent.atomic.AtomicBoolean callbackDelivered =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final AtomicBoolean terminalAdvancing = new AtomicBoolean();
        private final AtomicBoolean terminalRetryScheduled = new AtomicBoolean();
        private final AtomicBoolean outboxStarted = new AtomicBoolean();
        private final AtomicBoolean durableStopCompleted = new AtomicBoolean();
        private final CompletableFuture<Void> terminalLifecycle = new CompletableFuture<>();
        private final SchematicBuildTerminalLeaseGate terminalLeaseGate;
        private final boolean retainedSchematic;
        private volatile ChainTicket.TerminalOutcome pendingOutcome;
        private volatile String stopReasonToken;
        /** {@link com.player2.playerengine.chains.UserTaskChain#jobsAskedFor} when that stop was asked for. */
        private volatile int jobsAtStop;
        /** {@link PlayerEngineController#defaultStatesAskedFor} at that moment. */
        private volatile int statesAtStop;
        private volatile boolean repairTold;

        private Session(PlayerEngineController controller, AgenticExecutionContext context,
                         AgentConversationData destination, BiConsumer<Boolean, String> onTerminal,
                          ClaimBackedReservationService reservations,
                          ClaimAuthorityRegistry.AuthorityLease authorityLease,
                         RetainedClaimMutationGate claimMutationGate,
                         UUID operationId,
                         UUID completionReceiptId,
                         ClaimAuthorityRegistry claimAuthorities,
                         boolean retainedSchematic) {
            this.controller = controller;
            this.context = context;
            this.destination = destination;
            this.onTerminal = onTerminal;
            this.reservations = reservations;
            this.authorityLease = authorityLease;
            this.claimMutationGate = Objects.requireNonNull(claimMutationGate, "claimMutationGate");
            this.completionReceiptId = completionReceiptId;
            this.terminalLeaseGate = new SchematicBuildTerminalLeaseGate(
                    claimAuthorities, authorityLease);
            this.retainedSchematic = retainedSchematic;
            this.notifier = new RecoveryStatusNotifier(controller);
            this.terminalClaimRelease = new RetainedTerminalClaimRelease(
                    context.memory(), operationId);
        }
    }

    private record DestinationTarget(PlayerEngineController controller, AgentConversationData destination) {}
}
