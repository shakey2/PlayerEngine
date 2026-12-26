package com.player2.playerengine;

import com.player2.playerengine.gate.CompanionWorkGate;
import com.player2.playerengine.gate.StagingExtensions;
import com.player2.playerengine.memory.AuxiliaryWork;
import com.player2.playerengine.automaton.AdditionalBaritoneSettings;
import com.player2.playerengine.chains.FoodChain;
import com.player2.playerengine.chains.MLGBucketFallChain;
import com.player2.playerengine.chains.ForceEquipGearChain;
import com.player2.playerengine.chains.MobDefenseChain;
import com.player2.playerengine.chains.PlayerDefenseChain;
import com.player2.playerengine.chains.PlayerInteractionFixChain;
import com.player2.playerengine.chains.PreEquipItemChain;
import com.player2.playerengine.chains.UnstuckChain;
import com.player2.playerengine.chains.UserTaskChain;
import com.player2.playerengine.chains.DefaultStateChain;
import com.player2.playerengine.chains.WorldSurvivalChain;
import com.player2.playerengine.chunkloading.ChunkLoadingGlobals;
import com.player2.playerengine.chunkloading.CompanionChunkHolds;
import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.control.InputControls;
import com.player2.playerengine.control.PlayerExtraController;
import com.player2.playerengine.control.SlotHandler;
import com.player2.playerengine.equip.ExplicitEquipPolicy;
import com.player2.playerengine.equip.PickupArmorEvalQueue;
import com.player2.playerengine.equip.PickupWeaponEvalQueue;

import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.player2api.AiConversationFeedback;
import com.player2.playerengine.player2api.AIPersistantData;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.Event;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;

import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.player2api.Character;
import com.player2.playerengine.tasks.agentic.MineTargetSkipList;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.movement.BodyLanguageTask;
import com.player2.playerengine.autonomy.AutonomyOrder;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.state.CompanionCharacterId;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultStateAuthorization;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStateService;
import com.player2.playerengine.state.CompanionDefaultStateServiceRegistry;
import com.player2.playerengine.state.CompanionDefaultStateTransitionRequest;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult;
import com.player2.playerengine.state.CompanionDefaultStateView;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import com.player2.playerengine.state.HeroGuardTether;
import com.player2.playerengine.trackers.*;
import com.player2.playerengine.trackers.storage.ContainerSubTracker;
import com.player2.playerengine.trackers.storage.ItemStorageTracker;
import com.player2.playerengine.trackers.storage.SurvivalConsumptionLedger;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingPortProvider;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardPort;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardProvider;
import com.player2.playerengine.enchanting.session.PendingEnchantOffer;
import com.player2.playerengine.automaton.api.utils.IEntityContext;
import com.player2.playerengine.automaton.api.utils.IInteractionController;
import com.player2.playerengine.trackers.CacheTracker;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import org.jetbrains.annotations.Nullable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.player2.playerengine.executor.IStepExecutorAdapter;
import com.player2.playerengine.executor.DurableStepOutcome;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.util.Playground;
import dev.architectury.event.events.common.LifecycleEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;

public class PlayerEngineController {
   private final IBaritone baritone;
   private AIPersistantData aiPersistantData;
   private Player2APIService player2apiService;
   private final IEntityContext ctx;
   private CommandExecutor commandExecutor;
   private TaskRunner taskRunner;
   private TrackerManager trackerManager;
   private BotBehaviour botBehaviour;
   private UserTaskChain userTaskChain;
   private DefaultStateChain defaultStateChain;
   private CompanionDefaultStateService defaultStateService;
   private final CompanionCharacterId companionCharacterId;
   private final CompanionDefaultStateAuthorization defaultStateAuthorization;
   private boolean canonicalDefaultStateBinding;
   /** The pulse this body is attached to while it has the canonical binding. */
   private volatile AutonomyPulse autonomyPulse;
   /** The autonomy value that the body shows now. */
   private volatile boolean autonomyOn;
   /** Set by {@code chatclef off} (since round 6 no longer by {@code set_attack_hostiles off}). */
   private volatile boolean chatClefDisabled;
   private CompanionDefaultStateView defaultStateBindingView;
   private final java.util.Set<UUID> queuedDefaultStateActions = ConcurrentHashMap.newKeySet();
   private volatile boolean defaultStateBindingMarshalQueued;
   private volatile MinecraftServer defaultStateServer;
   /** Runtime ordering only; never a persisted policy revision. */
   private volatile long defaultStateStopGeneration;
   private volatile int defaultStatesAskedFor;
   private TaskStepExecutorAdapter stepExecutorAdapter;
   private FoodChain foodChain;
   private MobDefenseChain mobDefenseChain;
   private ForceEquipGearChain forceEquipGearChain;
   private MLGBucketFallChain mlgBucketChain;
   private ItemStorageTracker storageTracker;
   private ContainerSubTracker containerSubTracker;
   private EntityTracker entityTracker;
   private BlockScanner blockScanner;
   private SimpleChunkTracker chunkTracker;
   private final MineTargetSkipList mineTargetSkipList = new MineTargetSkipList();
   private CacheTracker cacheTracker;
   private MiscBlockTracker miscBlockTracker;
   private CraftingRecipeTracker craftingRecipeTracker;
   private EntityStuckTracker entityStuckTracker;
   private UserBlockRangeTracker userBlockRangeTracker;
   private InputControls inputControls;
   private SlotHandler slotHandler;
   private final ExplicitEquipPolicy explicitEquipPolicy = new ExplicitEquipPolicy();
   private final SurvivalConsumptionLedger survivalConsumptionLedger = new SurvivalConsumptionLedger();
   private final PickupArmorEvalQueue pickupArmorEvalQueue;
   private final PickupWeaponEvalQueue pickupWeaponEvalQueue;
   private PlayerExtraController extraController;
   private PlayerEngineSettings settings;
   private PlayerEngineSettings stagedSettings;
   private Task observedUserTask;
   private int stagedAdoptionFailures;
   private volatile long settingsPublicationGeneration;
   private volatile SettingsLiveState settingsLiveState = SettingsLiveState.APPLIED;
   private boolean paused = false;
   private Task storedTask;
   public boolean isStopping = false;
   private Player owner;
    private UUID companionOwnerUuid;
    private String stableOwnerName;
    /** One-shot sealed retrieval provenance handed from the model conversation to agentic command execution. */
    private RetrievalTurnHandoff stagedAgenticRetrievalHandoff;
   public static HashMap<UUID, Player2APIService> staticAPIServices = new HashMap<>();
   /** Registry of all active PlayerEngineController instances by bot entity UUID. Used by server admin commands. */
   public static final ConcurrentHashMap<UUID, PlayerEngineController> staticControllers = new ConcurrentHashMap<>();
   static {
      // Staging-only extensions (none in public builds) register their lifecycle listeners first, so they are
      // invalidated before controllers close.
      StagingExtensions.initialize();
      // Memory work of a stopped server can no longer be applied (the staging-only capture runtime used to clear it).
      LifecycleEvent.SERVER_STOPPED.register(server -> AuxiliaryWork.clear());
      LifecycleEvent.SERVER_STOPPING.register(PlayerEngineController::onServerStopping);
   }
   /** PlayerEngine-owned additions, keyed by the identity of Baritone's shared mutable setting list. */
   private static final IdentityHashMap<List<Item>, LinkedHashSet<Item>> THROWAWAY_INJECTIONS =
         new IdentityHashMap<>();
   private static final AtomicLong SETTINGS_PUBLICATION_GENERATION = new AtomicLong();
   private boolean shouldDefendFromHostiles = false;
   /**
    * Owner request 2026-12-25 (round 6): whether she attacks mobs by herself (set_attack_hostiles). Off: no strike of
    * her own; she still gets away, shields and puts out fire, and a direct order or a fighting job still fights.
    * Per companion, saved with her by the companion entity like the follow mode; on by default.
    */
   private volatile boolean attackHostiles = true;
   /** FollowDiag beta logging (state-change-only); mirrors the LOGGER field on the other FollowDiag classes. */
   private static final Logger LOGGER = LogManager.getLogger();
   /** Per-companion follow behavior. Default NORMAL; setter drives shouldDefendFromHostiles as a derived side-effect. */
   private FollowMode followMode = FollowMode.NORMAL;
   private boolean enchantingRecoveryCancelIssued;
   /**
    * Once-only lifecycle close (removal, pruning, server stop, discard); 0 = open, 1 = started, never reset. A plain
    * field behind a static updater, so an instance made without its constructor (self-test fixtures) reads as open.
    */
   private volatile int lifecycleCloseStarted;
   private static final AtomicIntegerFieldUpdater<PlayerEngineController> LIFECYCLE_CLOSE_STARTED =
         AtomicIntegerFieldUpdater.newUpdater(PlayerEngineController.class, "lifecycleCloseStarted");
   /** 1d sticky skip-save: selected before disposal; a later remove, prune, stop or despawn cannot undo it. */
   private volatile boolean historySaveSkipped;
   private volatile ConversationHistory.SaveResult lifecycleCloseResult;

   /**
    * Throttle floor (ms) for non-milestone agentic progress lines. Identical across branches so a
    * given run produces the same broadcast cadence everywhere. Milestone/failure lines bypass this
    * interval (see {@link #reportAgenticProgress(String, boolean)}). Constant-only for C4; a runtime
    * config knob (agenticProgressMinIntervalMs) is deferred to a follow-up.
    */
   private static final long MIN_REPORT_INTERVAL_MS = 1500L;
   /** Last wall-clock time an agentic progress line was broadcast to a player for this bot. */
   private long lastAgenticReportMs = 0L;
   /** Last agentic progress message broadcast for this bot, for consecutive-duplicate suppression. */
   private String lastAgenticReportMessage = "";

   public PlayerEngineController(IBaritone baritone, Character character, String player2GameId) {
      this(baritone, character, player2GameId, null);
   }

   public PlayerEngineController(IBaritone baritone, Character character, String player2GameId, Player owner) {
      this.owner = owner;
      this.companionCharacterId = character == null || character.id() == null
            ? null : CompanionCharacterId.tryParse(character.id()).orElse(null);
      this.defaultStateAuthorization = new CompanionDefaultStateAuthorization(this.companionCharacterId);
      this.companionOwnerUuid = null;
      this.stableOwnerName = null;
      this.baritone = baritone;
      this.ctx = baritone.getEntityContext();
      this.defaultStateServer = this.ctx.world() == null ? null : this.ctx.world().getServer();
      this.commandExecutor = new CommandExecutor(this);
      this.taskRunner = new TaskRunner(this);
      this.trackerManager = new TrackerManager(this);
      this.userTaskChain = new UserTaskChain(this.taskRunner);
      this.defaultStateChain = new DefaultStateChain(this.taskRunner);
      this.stepExecutorAdapter = new TaskStepExecutorAdapter(this);
      this.mobDefenseChain = new MobDefenseChain(this.taskRunner);
      new PlayerInteractionFixChain(this.taskRunner);
      this.mlgBucketChain = new MLGBucketFallChain(this.taskRunner);
      new UnstuckChain(this.taskRunner);
      new PreEquipItemChain(this.taskRunner);
      new WorldSurvivalChain(this.taskRunner);
      this.foodChain = new FoodChain(this.taskRunner);
      this.forceEquipGearChain = new ForceEquipGearChain(this.taskRunner);
      new PlayerDefenseChain(this.taskRunner);
      this.storageTracker = new ItemStorageTracker(this, this.trackerManager,
            container -> this.containerSubTracker = container);
      this.entityTracker = new EntityTracker(this.trackerManager);
      this.blockScanner = new BlockScanner(this);
      this.chunkTracker = new SimpleChunkTracker(this);
      this.miscBlockTracker = new MiscBlockTracker(this);
      this.craftingRecipeTracker = new CraftingRecipeTracker(this.trackerManager);
      this.entityStuckTracker = new EntityStuckTracker(this.trackerManager);
      this.userBlockRangeTracker = new UserBlockRangeTracker(this.trackerManager);
      this.inputControls = new InputControls(this);
      this.slotHandler = new SlotHandler(this);
      this.pickupArmorEvalQueue = new PickupArmorEvalQueue(this);
      this.pickupWeaponEvalQueue = new PickupWeaponEvalQueue(this);
      this.extraController = new PlayerExtraController(this);
      this.initializeBaritoneSettings();
      this.botBehaviour = new BotBehaviour(this);
      this.cacheTracker = new CacheTracker(this);
      this.initializeCommands();
      PlayerEngineSettings.load(
            newSettings -> {
               this.applyInitiallyLoadedSettings(newSettings);
                this.getExtraBaritoneSettings().avoidBlockBreak(this.userBlockRangeTracker::isNearUserTrackedBlock);
               this.getExtraBaritoneSettings().avoidBlockPlace(this.entityStuckTracker::isBlockedByEntity);
            });
      Playground.IDLE_TEST_INIT_FUNCTION(this);

      // AI setup: (should be at end to ensure as many things are not null as
      // possible)
      ConversationManager.getOrCreateEventQueueData(this);
      this.aiPersistantData = new AIPersistantData(this, character);
      this.player2apiService = new Player2APIService(this, player2GameId);
      UUID entityUuid = this.getEntity().getUUID();
      publishGlobalRegistries(entityUuid, this.player2apiService, this,
            staticAPIServices, staticControllers);
   }

   /**
    * Publishes the two global authority entries as the constructor's final commit. If either
    * registry rejects the publication, remove both entries before propagating the failure.
    */
   static void publishGlobalRegistries(
         UUID entityUuid,
         Player2APIService apiService,
         PlayerEngineController controller,
         Map<UUID, Player2APIService> apiRegistry,
         Map<UUID, PlayerEngineController> controllerRegistry) {
      publishRegistryPair(
            entityUuid, apiService, controller, apiRegistry, controllerRegistry,
            PlayerEngineController::closeBlockScanner);
   }

   static <A, C> void publishRegistryPair(
         UUID entityUuid,
         A apiService,
         C controller,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         Consumer<C> closeController) {
      A previousApi = apiRegistry.get(entityUuid);
      C previousController = controllerRegistry.get(entityUuid);
      try {
         apiRegistry.put(entityUuid, apiService);
         controllerRegistry.put(entityUuid, controller);
      } catch (RuntimeException | Error publicationFailure) {
         restoreRegistryEntry(controllerRegistry, entityUuid, previousController);
         restoreRegistryEntry(apiRegistry, entityUuid, previousApi);
         if (controller != null && controller != previousController) {
            closeController.accept(controller);
         }
         throw publicationFailure;
      }
      if (previousController != null && previousController != controller) {
         closeController.accept(previousController);
      }
   }

   private static <T> void restoreRegistryEntry(Map<UUID, T> registry, UUID entityUuid, T previous) {
      if (previous == null) {
         registry.remove(entityUuid);
      } else {
         registry.put(entityUuid, previous);
      }
   }

   private void closeBlockScanner() {
      if (this.blockScanner != null) {
         this.blockScanner.close();
      }
   }

   /**
    * Authorizes default-state authority only after Player2NPC proves this is the canonical body.
    * Repeating the exact identity is idempotent; conflicting or malformed identities are rejected.
    */
   public synchronized boolean authorizeCompanionDefaultStateBinding(
         UUID authenticatedOwnerUuid, String stableOwnerName) {
      CompanionDefaultStateAuthorization.Decision decision =
            this.defaultStateAuthorization.authorize(authenticatedOwnerUuid, stableOwnerName);
      if (!decision.accepted()) return false;
      if (decision == CompanionDefaultStateAuthorization.Decision.FIRST_AUTHORIZED) {
         this.companionOwnerUuid = authenticatedOwnerUuid;
         this.stableOwnerName = stableOwnerName;
      }
      if (shouldRetryDefaultStateBinding(decision, hasCanonicalDefaultStateBinding())) {
         initializeDefaultStateBinding();
      }
      return hasCanonicalDefaultStateBinding();
   }

   static boolean shouldRetryDefaultStateBinding(
         CompanionDefaultStateAuthorization.Decision decision,
         boolean canonicalBinding) {
      return decision.accepted() && !canonicalBinding;
   }

   private synchronized void initializeDefaultStateBinding() {
      if (!this.defaultStateAuthorization.bindingAuthorized()
            || this.companionOwnerUuid == null || this.companionCharacterId == null) return;
      DefaultStateSchedulingGuard scheduling = defaultStateScheduling();
      if (scheduling == null || scheduling.stopped()) return;
      if (!scheduling.sameThread()) {
         if (!this.defaultStateBindingMarshalQueued) {
            this.defaultStateBindingMarshalQueued = true;
            try {
               scheduling.execute(() -> {
                  this.defaultStateBindingMarshalQueued = false;
                  if (scheduling.stopped() || !scheduling.sameThread()) return;
                  initializeDefaultStateBinding();
               });
            } catch (RuntimeException queueFailure) {
               this.defaultStateBindingMarshalQueued = false;
            }
         }
         return;
      }
      this.defaultStateService = scheduling.service();
      String legacyIdle = this.settings == null ? "" : this.settings.getIdleCommand();
      this.defaultStateBindingView = this.defaultStateService.bindController(this.companionOwnerUuid, this.companionCharacterId,
            legacyIdle, this.stableOwnerName, this, this.defaultStateChain);
      this.canonicalDefaultStateBinding = this.defaultStateService.isBoundController(
            this.companionOwnerUuid, this.companionCharacterId, this);
      if (this.canonicalDefaultStateBinding) {
         attachAutonomy();
         this.defaultStateBindingView.controlledReasonToken()
               .flatMap(DefaultStateRuntimeEvent::fromMigrationReasonToken)
               .ifPresent(event -> {
                  if (this.defaultStateService.claimMigrationNotice(this.companionOwnerUuid,
                        this.companionCharacterId, event.name())) {
                     reportDefaultStateRuntimeEvent(event);
                  }
               });
      }
   }

   private synchronized void unbindDefaultState() {
      this.defaultStateStopGeneration++;
      this.defaultStateAuthorization.stop();
      CompanionDefaultStateService service = this.defaultStateService;
      this.defaultStateService = null;
      this.canonicalDefaultStateBinding = false;
      if (service != null) service.unbindController(this);
      else if (this.defaultStateChain != null) this.defaultStateChain.detach();
      detachAutonomy();
      if (this.defaultStateChain != null) {
         CompanionDefaultStateView stopped = this.defaultStateChain.currentView();
         this.defaultStateBindingView = new CompanionDefaultStateView(stopped.desiredState(),
                CompanionDefaultExecutionStatus.STOPPED, stopped.persistenceRevision(),
                stopped.controlledReasonToken(), stopped.heroGuardView());
      }
   }

   public void serverTick() {
      ServerLevel tickWorld = this.ctx.world();
      if (tickWorld != null) this.defaultStateServer = tickWorld.getServer();
      if (isCompanionEnchantingRecoveryQuarantined()) {
         forceCancelForEnchantingRecovery();
         return;
      }
      this.observeSettingsTaskBoundary();
      this.inputControls.onTickPre();
      this.storageTracker.setDirty();
      this.miscBlockTracker.tick();
      this.trackerManager.tick();
      this.blockScanner.tick();
      if (this.defaultStateService != null && this.canonicalDefaultStateBinding) {
         refreshAutonomy();
         this.defaultStateService.reconcileBoundController(this, this.getWorld().getGameTime());
      }
      this.taskRunner.tick();
      this.cacheTracker.tick();
      this.inputControls.onTickPost();
      this.baritone.serverTick();
      this.player2apiService.trySendHeartbeat();
   }

   public static void staticServerTick(MinecraftServer server) {
      com.player2.playerengine.util.time.TimerGame.incrementServerTick();
      // Work gate first (staging-only feature; nothing runs here in public builds), before ordinary dispatch.
      CompanionWorkGate.onServerTick();
      ConversationManager.injectOnTick(server);
      com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.tickServer(server);
      if (server != null && server.getTickCount() % 200 == 0) {
         pruneStaleControllers(server);
      }
      // Last: it sees this tick's registrations, removals and moves, after vanilla's ticket purge in the level ticks.
      if (server != null) {
         CompanionChunkHolds.tick(server);
      }
   }

   private static void onServerStopping(MinecraftServer server) {
      try {
         closeControllersForServer(server);
      } finally {
         // Only the records go; vanilla removes the tickets when it closes the levels.
         CompanionChunkHolds.serverStopping(server);
      }
   }

   /**
    * Removes this controller from global registries (admin commands, API routing, agentic snapshots).
    * Call when the companion entity is removed or discarded — not on {@link #stop()} alone.
    */
   public void unregisterFromGlobalRegistry() {
      unregisterFromGlobalRegistryWithReason("controller_unregistered");
   }

   /**
    * Preserving removal with a bounded lifecycle reason token for the history log line (for example
    * {@code return_retire} for a disconnect-return hand-over). Same ordered close as {@link #unregisterFromGlobalRegistry()}.
    */
   public void unregisterFromGlobalRegistryWithReason(String reasonToken) {
      UUID entityUuid = this.getEntity().getUUID();
      unregisterLifecycleAuthority(entityUuid, this, this.player2apiService,
            staticAPIServices, staticControllers,
            controller -> controller.closeLifecycle(reasonToken, null, false),
            () -> AgenticRunRegistry.clear(entityUuid));
   }

   /**
    * 1d non-persisting removal for a body that is being thrown away (explicit discard, deletion, rejected spawn,
    * quarantine, orphan/clone): the history is closed as SKIPPED at the fence, before terminal cleanup, so no write
    * path can reach disk; then the same terminal cleanup, scanner close and owned-registry removal, with no flush.
    * The skip is sticky: it is set before disposal and no later remove, prune, stop or despawn can undo it.
    */
   public void unregisterFromGlobalRegistryWithoutHistorySave() {
      this.historySaveSkipped = true;
      unregisterFromGlobalRegistry();
   }

   /** Once-only lifecycle close of this controller (preserving unless the sticky skip-save was selected). */
   public ConversationHistory.SaveResult closeForLifecycle(String reason) {
      return closeLifecycle(reason, null, false);
   }

   /** True once this controller's lifecycle close started; never reset. */
   public boolean isLifecycleClosed() {
      return this.lifecycleCloseStarted != 0;
   }

   /** The first lifecycle close's result, or null while open. */
   public @Nullable ConversationHistory.SaveResult lifecycleCloseResult() {
      return this.lifecycleCloseResult;
   }

   private ConversationHistory.SaveResult closeLifecycle(
         String reasonToken, @Nullable MinecraftServer explicitServer, boolean serverStopping) {
      if (!LIFECYCLE_CLOSE_STARTED.compareAndSet(this, 0, 1)) {
         // Repeated close: no second fence, teardown or flush. Scanner close stays idempotent.
         closeBlockScanner();
         ConversationHistory.SaveResult cached = this.lifecycleCloseResult;
         return cached != null ? cached : ConversationHistory.SaveResult.NO_HISTORY;
      }
      boolean persistHistory = !this.historySaveSkipped;
      String historyReason = persistHistory ? reasonToken : "discard";
      UUID entityUuid = lifecycleEntityUuidOrNull();
      AgentConversationData conversation = ConversationManager.lifecycleConversationFor(entityUuid, this);
      ConversationHistory.SaveResult result = closeLifecycleResources(this.aiPersistantData, conversation,
            lifecycleTerminalCleanup(explicitServer, reasonToken, serverStopping), this::closeBlockScanner,
            historyReason, persistHistory);
      this.lifecycleCloseResult = result;
      ConversationManager.removeClosedConversation(entityUuid, conversation);
      return result;
   }

   public static ConversationHistory.SaveResult closeLifecycleResources(
         @Nullable AIPersistantData data,
         @Nullable AgentConversationData conversation,
         Runnable terminalCleanup,
         Runnable closeScanner,
         String reason) {
      return closeLifecycleResources(data, conversation, terminalCleanup, closeScanner, reason, true);
   }

   /**
    * The ordered lifecycle close shared by removal, UUID removal, pruning, server stop and the 1d discard:
    * (non-persisting only: SKIPPED write block) -> conversation fence -> terminal cleanup -> the real
    * {@code AIPersistantData#flushHistoryForLifecycle} -> {@code ConversationHistory#flushForLifecycle} chain ->
    * scanner close in finally. Null data yields NO_HISTORY; a null conversation still runs cleanup, flush and
    * scanner. Never throws and never waits on an executor; registry removal follows in the caller.
    */
   public static ConversationHistory.SaveResult closeLifecycleResources(
         @Nullable AIPersistantData data,
         @Nullable AgentConversationData conversation,
         Runnable terminalCleanup,
         Runnable closeScanner,
         String reason,
         boolean persistHistory) {
      AtomicReference<ConversationHistory.SaveResult> result =
            new AtomicReference<>(ConversationHistory.SaveResult.NO_HISTORY);
      try {
         if (!persistHistory && data != null) {
            // 1d: block every write path before terminal cleanup can append on a save boundary.
            result.set(data.closeHistoryWithoutSaveForLifecycle(reason));
         }
         Runnable flushAndClose = () -> {
            try {
               result.set(data == null ? ConversationHistory.SaveResult.NO_HISTORY
                     : data.flushHistoryForLifecycle(reason));
            } catch (RuntimeException failed) {
               result.set(ConversationHistory.SaveResult.WRITE_FAILED);
            }
         };
         if (conversation != null) {
            conversation.closeForLifecycle(terminalCleanup, flushAndClose);
         } else {
            try {
               terminalCleanup.run();
            } catch (RuntimeException failed) {
               LOGGER.warn("controller_lifecycle_close step=terminal_cleanup failure={}",
                     failed.getClass().getSimpleName());
            } finally {
               flushAndClose.run();
            }
         }
      } catch (RuntimeException failed) {
         LOGGER.warn("controller_lifecycle_close step=fence failure={}", failed.getClass().getSimpleName());
      } finally {
         try {
            closeScanner.run();
         } catch (RuntimeException failed) {
            LOGGER.warn("controller_lifecycle_close step=scanner failure={}", failed.getClass().getSimpleName());
         }
      }
      return result.get();
   }

   /**
    * Existing removal teardown, moved behind the fence. Server stop keeps its previous cleanup set (no recovery
    * cancellation, enchanting abandonment or default-state unbind, which the stop handlers own) so a restart can
    * still resume them. Each step is isolated: a failure is logged with its class token and skips nothing else.
    */
   private Runnable lifecycleTerminalCleanup(
         @Nullable MinecraftServer explicitServer, String reasonToken, boolean serverStopping) {
      return () -> {
         UUID entityUuid = lifecycleEntityUuidOrNull();
         if (!serverStopping) {
            runLifecycleCleanupStep("enchanting_teardown", () -> {
               MinecraftServer server = explicitServer != null ? explicitServer
                     : this.getWorld() == null ? null : this.getWorld().getServer();
               if (server != null && entityUuid != null) {
                  PlayerEngine.enchantingOfferManager().teardownBody(server, entityUuid);
               }
            });
            runLifecycleCleanupStep("default_state", this::unbindDefaultState);
         }
         runLifecycleCleanupStep("retrieval_handoff", this::clearAgenticRetrievalHandoff);
         if (!serverStopping) {
            runLifecycleCleanupStep("task_chain_recovery", () ->
                  com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.unregisterExisting(
                        this, reasonToken));
            // Optional notification after fencing; the public hooks stay allow-all and never fence.
            runLifecycleCleanupStep("work_gate", () -> {
               if (entityUuid != null) CompanionWorkGate.onBodyRemoved(entityUuid);
            });
         }
      };
   }

   private static void runLifecycleCleanupStep(String step, Runnable cleanup) {
      try {
         cleanup.run();
      } catch (RuntimeException failed) {
         LOGGER.warn("controller_lifecycle_cleanup step={} failure={}", step, failed.getClass().getSimpleName());
      }
   }

   private @Nullable UUID lifecycleEntityUuidOrNull() {
      try {
         LivingEntity entity = this.getEntity();
         return entity == null ? null : entity.getUUID();
      } catch (RuntimeException unavailable) {
         return null;
      }
   }

   /**
    * Instance, UUID and pruning removal all delegate here: the expected controller's ordered lifecycle close
    * (fence -> terminal cleanup -> flush -> scanner) first, then compare/remove of only the entries it owns.
    */
   public static <A, C> boolean unregisterLifecycleAuthority(
         UUID entityUuid,
         C expectedController,
         A expectedApi,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         Consumer<C> closeLifecycle,
         Runnable clearOwnedState) {
      return disposeExpectedRegistryAuthority(entityUuid, expectedController, expectedApi,
            apiRegistry, controllerRegistry, closeLifecycle, clearOwnedState);
   }

   /**
    * UUID removal: look the expected controller up first and route it through {@link #unregisterLifecycleAuthority};
    * no registry entry is removed before its flush, and a successor published meanwhile is never removed. With no
    * controller, the existing orphan-registry cleanup runs.
    */
   public static <A, C> boolean unregisterLifecycleAuthorityByUuid(
         UUID entityUuid,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         Function<C, A> apiForController,
         Consumer<C> closeLifecycle,
         Consumer<UUID> clearOwnedState) {
      if (entityUuid == null) return false;
      C expected = controllerRegistry.get(entityUuid);
      if (expected == null) {
         apiRegistry.remove(entityUuid);
         clearOwnedState.accept(entityUuid);
         return false;
      }
      return unregisterLifecycleAuthority(entityUuid, expected, apiForController.apply(expected),
            apiRegistry, controllerRegistry, closeLifecycle, () -> clearOwnedState.accept(entityUuid));
   }

   /** Server-stop matching loop: every controller of the scope goes through {@link #unregisterLifecycleAuthority}. */
   public static <S, A, C> int closeServerLifecycleAuthorities(
         S scope,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         BiPredicate<C, S> belongsToScope,
         Function<C, A> apiForController,
         Consumer<C> closeLifecycle,
         Consumer<UUID> clearOwnedState) {
      int removed = 0;
      for (Map.Entry<UUID, C> entry : new ArrayList<>(controllerRegistry.entrySet())) {
         C controller = entry.getValue();
         if (controller == null || !belongsToScope.test(controller, scope)) continue;
         UUID entityUuid = entry.getKey();
         if (unregisterLifecycleAuthority(entityUuid, controller, apiForController.apply(controller),
               apiRegistry, controllerRegistry, closeLifecycle, () -> clearOwnedState.accept(entityUuid))) {
            removed++;
         }
      }
      return removed;
   }

   static <A, C> boolean disposeExpectedRegistryAuthority(
         UUID entityUuid,
         C expectedController,
         A expectedApi,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         Consumer<C> closeController,
         Runnable clearOwnedState) {
      if (entityUuid == null || expectedController == null) return false;
      closeController.accept(expectedController);
      if (!controllerRegistry.remove(entityUuid, expectedController)) return false;
      apiRegistry.remove(entityUuid, expectedApi);
      clearOwnedState.run();
      return true;
   }

   public static void unregisterFromGlobalRegistry(UUID entityUuid) {
      unregisterLifecycleAuthorityByUuid(entityUuid, staticAPIServices, staticControllers,
            controller -> controller.player2apiService,
            controller -> controller.closeLifecycle("controller_unregistered", null, false),
            AgenticRunRegistry::clear);
   }

   /**
    * Idempotent server-stop entry, registered on SERVER_STOPPING and called first by the MCCommands stop handler:
    * the first invocation fences, flushes and removes each matching controller; the second finds none.
    */
   static void closeControllersForServer(MinecraftServer server) {
      closeServerLifecycleAuthorities(
            server, staticAPIServices, staticControllers,
            PlayerEngineController::belongsToServer,
            controller -> controller.player2apiService,
            controller -> controller.closeLifecycle("server_stopping", server, true),
            AgenticRunRegistry::clear);
   }

   static <S, A, C> int disposeMatchingRegistryAuthorities(
         S scope,
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         BiPredicate<C, S> belongsToScope,
         Function<C, A> apiForController,
         Consumer<C> closeController,
         Consumer<UUID> clearOwnedState) {
      int removed = 0;
      for (Map.Entry<UUID, C> entry : new ArrayList<>(controllerRegistry.entrySet())) {
         C controller = entry.getValue();
         if (controller == null || !belongsToScope.test(controller, scope)) continue;
         UUID entityUuid = entry.getKey();
         if (disposeExpectedRegistryAuthority(
               entityUuid, controller, apiForController.apply(controller),
               apiRegistry, controllerRegistry, closeController,
               () -> clearOwnedState.accept(entityUuid))) {
            removed++;
         }
      }
      return removed;
   }

   /** Stale-controller pruning loop: each stale entry goes through {@link #unregisterLifecycleAuthority}. */
   public static <A, C> int pruneLifecycleAuthorities(
         Map<UUID, A> apiRegistry,
         Map<UUID, C> controllerRegistry,
         BiPredicate<UUID, C> isStale,
         Function<C, A> apiForController,
         Consumer<C> closeLifecycle,
         Consumer<UUID> clearOwnedState) {
      int removed = 0;
      for (Map.Entry<UUID, C> entry : new ArrayList<>(controllerRegistry.entrySet())) {
         UUID entityUuid = entry.getKey();
         C controller = entry.getValue();
         if (controller == null || !isStale.test(entityUuid, controller)) continue;
         if (unregisterLifecycleAuthority(entityUuid, controller, apiForController.apply(controller),
               apiRegistry, controllerRegistry, closeLifecycle, () -> clearOwnedState.accept(entityUuid))) {
            removed++;
         }
      }
      return removed;
   }

   private boolean belongsToServer(MinecraftServer server) {
      if (server == null) {
         return false;
      }
      ServerLevel world = this.ctx.world();
      return world != null ? world.getServer() == server : this.defaultStateServer == server;
   }

   /**
    * Drops registry entries whose entity no longer exists on the server (despawn, world unload, death).
    *
    * @return number of stale entries removed
    */
   public static int pruneStaleControllers(MinecraftServer server) {
      if (server == null || staticControllers.isEmpty()) {
         return 0;
      }
      // Teardown moved behind the fence: same ordered close as removal, matching identity only.
      return pruneLifecycleAuthorities(staticAPIServices, staticControllers,
            (uuid, controller) -> !isControllerEntityActive(server, controller, uuid),
            controller -> controller.player2apiService,
            stale -> stale.closeLifecycle("controller_pruned", server, false),
            AgenticRunRegistry::clear);
   }

   private static boolean isControllerEntityActive(MinecraftServer server,
                                                   PlayerEngineController controller,
                                                   UUID entityUuid) {
      if (controller == null) {
         return false;
      }
      try {
         LivingEntity entity = controller.getEntity();
         if (entity == null || entity.isRemoved()) {
            return false;
         }
         if (!entity.isAlive()) {
            return false;
         }
         if (entity.level() instanceof ServerLevel serverLevel && serverLevel.getEntity(entityUuid) == entity) {
            return true;
         }
         for (ServerLevel level : server.getAllLevels()) {
            if (level.getEntity(entityUuid) == entity) {
               return true;
            }
         }
         // Chunk unloaded: keep registry entry until the entity is actually removed.
         return true;
      } catch (RuntimeException ignored) {
         return false;
      }
   }

   /** Label for {@code chain status}: character display name + short entity id. */
   public String getChainStatusDisplayName() {
      Character character = this.getAIPersistantData() != null ? this.getAIPersistantData().getCharacter() : null;
      String name = character != null ? character.shortName() : this.getEntity().getName().getString();
      String shortId = this.getEntity().getUUID().toString().substring(0, 8);
      return name + " (" + shortId + ")";
   }

   /**
    * Stops Baritone/input and cancels the user task chain. When a tracked step is running,
    * {@link StopReason#CANCELLED_OPERATOR} is recorded on the step execution log.
    */
   public void stop() {
      stop(StopReason.CANCELLED_OPERATOR);
   }

   /** Narrow read-only state seam used by the native enchanting admission gate. */
   public Optional<CompanionEnchantingStatePort> enchantingStatePort() {
      if (!(getEntity() instanceof CompanionEnchantingPortProvider provider)) {
         return Optional.empty();
      }
      try {
         return Optional.ofNullable(provider.enchantingStatePort());
      } catch (RuntimeException ignored) {
         return Optional.empty();
      }
   }

   /** Narrow reward seam used by native mining/furnace XP capture. */
   public Optional<CompanionExperienceRewardPort> companionExperienceRewardPort() {
      if (!(getEntity() instanceof CompanionExperienceRewardProvider provider)) {
         return Optional.empty();
      }
      try {
         return Optional.ofNullable(provider.experienceRewardPort());
      } catch (RuntimeException ignored) {
         return Optional.empty();
      }
   }

   /** Recovery quarantine is authoritative: no new enchanting mutation may enter while pending. */
   public boolean isCompanionEnchantingRecoveryQuarantined() {
      Optional<CompanionEnchantingStatePort> port = enchantingStatePort();
      if (port.isEmpty()) return false;
      boolean pending = recoveryQuarantined(port.get());
      if (!pending) enchantingRecoveryCancelIssued = false;
      return pending;
   }

   /** Keeps the controller tick gate independent of snapshot/persistence work. */
   static boolean recoveryQuarantined(CompanionEnchantingStatePort port) {
      if (port == null) return true;
      try {
         return port.recoveryQuarantined();
      } catch (RuntimeException ignored) {
         return true;
      }
   }

   public boolean admitCompanionEnchantingMutation() {
      if (getWorld() == null || getEntity() == null || getEntity().isRemoved()
            || !getEntity().isAlive()
            || isCompanionEnchantingRecoveryQuarantined()) {
         return false;
      }
      return !enchantingStatePort().isEmpty();
   }

   /** Claim revalidation is bound to the exact data-only frozen offer. */
   public boolean admitCompanionEnchantingClaim(PendingEnchantOffer expectedOffer) {
      if (expectedOffer == null || getWorld() == null || getEntity() == null || getEntity().isRemoved()
            || !getEntity().isAlive() || isCompanionEnchantingRecoveryQuarantined()
            || getWorld().getServer() != expectedOffer.server()
            || !getWorld().dimension().equals(expectedOffer.dimension())
            || !getEntity().getUUID().equals(expectedOffer.bodyUuid())) {
         return false;
      }
      UUID ownerUuid = getCompanionOwnerUuid();
      CompanionCharacterId characterId = getCompanionCharacterId();
      if (ownerUuid == null || characterId == null) return false;
      String expectedCanonicalKey = CompanionEnchantingCommitRequest.formatCanonicalKey(
            getWorld().dimension().location().toString(), ownerUuid, characterId.value());
      if (!expectedCanonicalKey.equals(expectedOffer.canonicalKey())) return false;
      return !enchantingStatePort().isEmpty();
   }

   /** Quiesces movement/input without cancelling the owning enchanting root task. */
   public void forceCancelForEnchanting() {
      tryForceCancelForEnchanting();
   }

   private boolean tryForceCancelForEnchanting() {
      if (getBaritone() == null) return true;
      boolean success = true;
      try {
         getBaritone().getPathingBehavior().forceCancel();
      } catch (RuntimeException ignored) {
         success = false;
      }
      try {
         getBaritone().getInputOverrideHandler().clearAllKeys();
      } catch (RuntimeException ignored) {
         success = false;
      }
      return success;
   }

   /** Cancels ordinary work once when the neutral Player2NPC port enters recovery quarantine. */
   public void forceCancelForEnchantingRecovery() {
      if (enchantingRecoveryCancelIssued) return;
      boolean success = true;
      try {
         this.getUserTaskChain().cancel(this);
      } catch (RuntimeException ignored) {
         success = false;
      }
      try {
         if (this.taskRunner.getCurrentTaskChain() != null) {
            this.taskRunner.getCurrentTaskChain().stop();
         }
      } catch (RuntimeException ignored) {
         success = false;
      }
      success &= tryForceCancelForEnchanting();
      enchantingRecoveryCancelIssued = success;
   }

   /**
    * Same as {@link #stop()} but records {@code trackedStepCancelReason} on the active
    * {@link TaskStepExecutorAdapter} when applicable (e.g. disconnect policy).
    */
   public void stop(StopReason trackedStepCancelReason) {
      reportStopToAutonomy();
      beginAutomationStop(trackedStepCancelReason);
      clearAgenticRetrievalHandoff();
      try {
         if (this.getWorld() != null && this.getEntity() != null) {
            PlayerEngine.enchantingOfferManager().teardownBody(
                  this.getWorld().getServer(), this.getEntity().getUUID());
         }
      } catch (RuntimeException ignored) {
         // teardown is best effort during terminal shutdown
      }
      if (requestDurableStop(trackedStepCancelReason == null
            ? "cancelled" : trackedStepCancelReason.name().toLowerCase(java.util.Locale.ROOT))) {
         return;
      }
      completeDurableStop(trackedStepCancelReason == null
            ? "cancelled" : trackedStepCancelReason.name().toLowerCase(java.util.Locale.ROOT));
   }

   /** Counts the default states she was told to take, for the late stop of a saved plan. */
   public int defaultStatesAskedFor() {
      return this.defaultStatesAskedFor;
   }

   /** Somebody told her to follow, to guard or to stay: that ends an earlier stop. */
   public void resumeForDefaultState() {
      this.defaultStatesAskedFor++;
      this.getTaskRunner().enable();
   }

   /** Durable admission may retain cleanup/outbox ownership after accepting this stop. */
   protected boolean requestDurableStop(String reasonToken) {
      return com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.cancelExisting(
            this, reasonToken);
   }

   private synchronized void beginAutomationStop(StopReason reason) {
      this.defaultStateStopGeneration++;
      // Revoke at request time: durable cleanup can be deferred, skipped after its once gate,
      // or observe a later operator reason. None of those may restore terminal body authority.
      if (reason != null && reason != StopReason.CANCELLED_OPERATOR) this.unbindDefaultState();
   }

   /** Initial authority may bind after stop, but only a fresh task/state request may start it. */
   public boolean mayAutomaticallyStartDefaultState() {
      return this.defaultStateStopGeneration == 0L;
   }

   /** Cancels automation only after a durable operation has committed its terminal ticket. */
   public void completeDurableStop(String reasonToken) {
      StopReason trackedStepCancelReason;
      try {
         trackedStepCancelReason = StopReason.valueOf(
               reasonToken == null ? "CANCELLED_OPERATOR" : reasonToken.toUpperCase(java.util.Locale.ROOT));
      } catch (IllegalArgumentException invalid) {
         trackedStepCancelReason = StopReason.CANCELLED_OPERATOR;
      }
      beginAutomationStop(trackedStepCancelReason);
      this.stepExecutorAdapter.armPendingChainCancel(trackedStepCancelReason);
      clearAgenticRetrievalHandoff();
      this.getUserTaskChain().cancel(this, trackedStepCancelReason);
      if (this.taskRunner.getCurrentTaskChain() != null) {
         this.taskRunner.getCurrentTaskChain().stop();
      }

      this.getTaskRunner().disable();
      this.getBaritone().getPathingBehavior().forceCancel();
      this.getBaritone().getInputOverrideHandler().clearAllKeys();
   }

   /**
    * Despawn/dismiss/removal hook (cross-mod contract with Player2NPC). When the companion is torn
    * down while a task or agentic run is in flight, the run silently vanished and the model's next
    * turn began with a fresh greeting and no knowledge of what was running — so the model could (and
    * did) falsely claim the task succeeded. This emits the interruption to BOTH audiences (DESIGN.md
    * §3) before {@code stop} cancels the chains:
    * <ul>
    *   <li>the player gets a concise chat line (only when an owner ServerPlayer is online);</li>
    *   <li>the model gets an InfoMessage on THIS companion's conversation queue, enqueued BEFORE the
    *       call site's {@code ConversationManager.despwnCompanion} wipes that queue.</li>
    * </ul>
    * MUST be called by Player2NPC despawn sites in place of {@code stop()}, ahead of
    * {@code unregisterFromGlobalRegistry()} and {@code despwnCompanion(uuid)}. {@code ownerPlayer} may
    * be {@code null} (e.g. the entity {@code remove} path with the owner offline): the player line is
    * then skipped but the model InfoMessage is still enqueued, preserving truthfulness.
    */
   public void stopWithRespawnNotification(ServerPlayer ownerPlayer) {
      boolean active = this.hasActiveNonIdleUserTask()
            || AgenticRunRegistry.get(this.getEntity().getUUID()).isPresent();
      if (active) {
         // Model-facing (truthfulness-directed): enqueue onto THIS companion's queue before it is wiped.
         AiConversationFeedback.enqueueInfo(this,
               "You were despawned while a task was running. The task has been cancelled and will not"
                     + " resume. Do not claim the task completed or succeeded.");
         // Player-facing: concise human chat line, only when the owner is an online ServerPlayer.
         if (ownerPlayer != null && ownerPlayer.getServer() != null) {
            Character character = this.getAIPersistantData() != null
                  ? this.getAIPersistantData().getCharacter() : null;
            Component nameComponent = character != null && character.shortName() != null
                  ? Component.literal(character.shortName())
                  : Component.translatable("message.playerengine.agent.companion_default_name");
            AgentSideEffects.broadcastChatToPlayer(ownerPlayer.getServer(),
                  Component.translatable("message.playerengine.agent.despawned_with_task", nameComponent),
                  ownerPlayer);
         }
      }
      this.stop(StopReason.CANCELLED_RESPAWN);
   }

   private void initializeBaritoneSettings() {
      this.getExtraBaritoneSettings().canWalkOnEndPortal(false);
      this.getExtraBaritoneSettings().avoidBlockPlace(this.entityStuckTracker::isBlockedByEntity);
      this.getExtraBaritoneSettings().avoidBlockBreak(this.userBlockRangeTracker::isNearUserTrackedBlock);
      this.getBaritoneSettings().freeLook.set(false);
      this.getBaritoneSettings().overshootTraverse.set(true);
      this.getBaritoneSettings().allowOvershootDiagonalDescend.set(true);
      this.getBaritoneSettings().allowInventory.set(true);
      this.getBaritoneSettings().allowParkour.set(false);
      this.getBaritoneSettings().allowParkourAscend.set(false);
      this.getBaritoneSettings().allowParkourPlace.set(false);
      this.getBaritoneSettings().allowDiagonalDescend.set(false);
      this.getBaritoneSettings().allowDiagonalAscend.set(false);
      this.getBaritoneSettings().fadePath.set(true);
      this.getBaritoneSettings().mineScanDroppedItems.set(false);
      this.getBaritoneSettings().mineDropLoiterDurationMSThanksLouca.set(0L);
      this.getExtraBaritoneSettings().configurePlaceBucketButDontFall(true);
      this.getBaritoneSettings().randomLooking.set(0.0);
      this.getBaritoneSettings().randomLooking113.set(0.0);
      this.getBaritoneSettings().failureTimeoutMS.reset();
      this.getBaritoneSettings().planAheadFailureTimeoutMS.reset();
      this.getBaritoneSettings().movementTimeoutTicks.reset();
   }

   private void initializeCommands() {
      try {
         PlayerEngineCommands.init(this);
      } catch (Exception var2) {
         var2.printStackTrace();
      }
   }

   public void runUserTask(Task task, Runnable onFinish) {
      this.userTaskChain.runTask(this, task, onFinish);
   }

   public void runUserTask(Task task) {
      this.runUserTask(task, () -> {
      });
   }

   /**
    * Submit a task for tracked execution through the Phase A2 executor adapter.
    *
    * The adapter validates preconditions, records PENDING -> RUNNING ->
    * SUCCEEDED/FAILED state transitions, and always invokes {@code onComplete}
    * at the terminal state so CommandExecutor's sequential chain is preserved.
    *
    * @param stepId         Stable log identifier for this step.
    * @param stepKind       Action family descriptor (e.g. {@code follow_player}).
    * @param task           Pre-built Task to execute on UserTaskChain.
    * @param rollbackPolicy Compensating action policy on failure.
    * @param onComplete     Callback invoked at any terminal state.
    * @return The StepExecution tracker for observing state and log.
    */
   public StepExecution runUserTaskTracked(String stepId, String stepKind,
                                           Task task, RollbackPolicy rollbackPolicy,
                                           Runnable onComplete) {
      return this.stepExecutorAdapter.submit(stepId, stepKind, task, rollbackPolicy, onComplete);
   }

   /** Durable continuation path keyed by operation, stable step, and unique attempt. */
   public StepExecution runUserTaskTrackedKeyed(
         UUID operationId,
         String stepId,
         UUID attemptId,
         String stepKind,
         Task task,
         RollbackPolicy rollbackPolicy,
         Consumer<DurableStepOutcome> onComplete) {
      return this.stepExecutorAdapter.submitKeyed(
            operationId, stepId, attemptId, stepKind, task, rollbackPolicy, onComplete);
   }

   public IStepExecutorAdapter getStepExecutorAdapter() {
      return this.stepExecutorAdapter;
   }

   public void cancelUserTask() {
      this.userTaskChain.cancel(this);
   }

   public CommandExecutor getCommandExecutor() {
      return this.commandExecutor;
   }

   /** Stages one immutable, sealed conversation handoff for the next agentic command. */
   public synchronized void stageAgenticRetrievalHandoff(RetrievalTurnHandoff handoff) {
      this.stagedAgenticRetrievalHandoff = handoff;
   }

   /** Consumes the one-shot conversation handoff; direct agentic commands must create their own turn. */
   public synchronized RetrievalTurnHandoff consumeAgenticRetrievalHandoff() {
      RetrievalTurnHandoff handoff = this.stagedAgenticRetrievalHandoff;
      this.stagedAgenticRetrievalHandoff = null;
      return handoff;
   }

   public synchronized void clearAgenticRetrievalHandoff() {
      this.stagedAgenticRetrievalHandoff = null;
   }

   public LivingEntity getEntity() {
      return this.ctx.entity();
   }

   public ServerLevel getWorld() {
      return this.ctx.world();
   }

   public IInteractionController getInteractionManager() {
      return this.ctx.playerController();
   }

   public IBaritone getBaritone() {
      return this.baritone;
   }

   public com.player2.playerengine.automaton.api.Settings getBaritoneSettings() {
      return this.baritone.settings();
   }

   public AdditionalBaritoneSettings getExtraBaritoneSettings() {
      return ((Baritone) this.baritone).getExtraBaritoneSettings();
   }

   public TaskRunner getTaskRunner() {
      return this.taskRunner;
   }

   public UserTaskChain getUserTaskChain() {
      return this.userTaskChain;
   }

   public DefaultStateChain getDefaultStateChain() {
      return this.defaultStateChain;
   }

   public CompanionDefaultStateView getCompanionDefaultStateView() {
      if (!this.canonicalDefaultStateBinding && this.defaultStateBindingView != null) {
         return this.defaultStateBindingView;
      }
      if (this.defaultStateService != null && this.companionOwnerUuid != null && this.companionCharacterId != null) {
         return this.defaultStateService.view(this.companionOwnerUuid, this.companionCharacterId);
      }
      return this.defaultStateChain == null
            ? new CompanionDefaultStateView(CompanionDefaultState.IDLE,
                  CompanionDefaultExecutionStatus.UNLOADED, 0L, Optional.empty())
            : this.defaultStateChain.currentView();
   }

   /** Unconditional controller/model transition; persistence and exact live apply are one service operation. */
   public synchronized CompanionDefaultStateTransitionResult transitionDefaultState(
          CompanionDefaultState desiredState, String sourceToken, UUID actionId) {
      if (!this.canonicalDefaultStateBinding || this.defaultStateService == null
            || this.companionOwnerUuid == null || this.companionCharacterId == null) {
         CompanionDefaultStateView current = cachedDefaultStateView();
         return new CompanionDefaultStateTransitionResult(
               CompanionDefaultStateTransitionResult.Outcome.REJECTED, actionId,
               current.persistenceRevision(), current.persistenceRevision(), current.desiredState(),
               current.executionStatus(), Optional.of("NO_CANONICAL_BINDING"), current);
      }
      CompanionDefaultStateTransitionRequest request = new CompanionDefaultStateTransitionRequest(
            this.companionOwnerUuid, this.companionCharacterId, desiredState, OptionalLong.empty(),
            sourceToken, actionId);
      DefaultStateSchedulingGuard scheduling = defaultStateScheduling();
      if (scheduling == null) {
         CompanionDefaultStateView current = this.defaultStateBindingView != null
               ? this.defaultStateBindingView : this.defaultStateChain.currentView();
         return new CompanionDefaultStateTransitionResult(
               CompanionDefaultStateTransitionResult.Outcome.REJECTED, actionId,
               current.persistenceRevision(), current.persistenceRevision(), current.desiredState(),
               CompanionDefaultExecutionStatus.APPLY_FAILED, Optional.of("WRONG_THREAD_RETRY_FAILED"), current);
      }
      if (scheduling.stopped()) {
         CompanionDefaultStateView current = this.defaultStateBindingView != null
               ? this.defaultStateBindingView : this.defaultStateChain.currentView();
         return new CompanionDefaultStateTransitionResult(
               CompanionDefaultStateTransitionResult.Outcome.REJECTED, actionId,
               current.persistenceRevision(), current.persistenceRevision(), current.desiredState(),
               CompanionDefaultExecutionStatus.APPLY_FAILED, Optional.of("WRONG_THREAD_RETRY_FAILED"), current);
      }
      if (!scheduling.sameThread()) {
         CompanionDefaultStateView current = this.defaultStateBindingView != null
               ? this.defaultStateBindingView
               : this.defaultStateChain.currentView();
         if (this.queuedDefaultStateActions.add(actionId)) {
            long admittedGeneration = this.defaultStateStopGeneration;
            try {
               scheduling.execute(() -> {
                  synchronized (this) {
                     try {
                        if (scheduling.stopped() || !scheduling.sameThread()) return;
                        if (admittedGeneration != this.defaultStateStopGeneration) {
                           reportDefaultStateRuntimeEvent(DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED);
                           return;
                        }
                        CompanionDefaultStateTransitionResult queued = this.defaultStateService.transition(request, this);
                        reportDefaultStateRuntimeEvent(eventForTransition(queued, true));
                     } catch (RuntimeException failure) {
                        reportDefaultStateRuntimeEvent(DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED);
                     } finally {
                        this.queuedDefaultStateActions.remove(actionId);
                     }
                  }
               });
            } catch (RuntimeException queueFailure) {
               this.queuedDefaultStateActions.remove(actionId);
               return new CompanionDefaultStateTransitionResult(
                     CompanionDefaultStateTransitionResult.Outcome.REJECTED, actionId,
                     current.persistenceRevision(), current.persistenceRevision(), current.desiredState(),
                     CompanionDefaultExecutionStatus.APPLY_FAILED, Optional.of("WRONG_THREAD_RETRY_FAILED"), current);
            }
         }
         // Keep the shared result enum source-compatible; this pre-commit rejection is
         // distinguishable by its bounded retry reason and APPLY_PENDING status.
         return new CompanionDefaultStateTransitionResult(
               CompanionDefaultStateTransitionResult.Outcome.REJECTED, actionId,
               current.persistenceRevision(), current.persistenceRevision(), current.desiredState(),
               CompanionDefaultExecutionStatus.APPLY_PENDING, Optional.of("WRONG_THREAD_RETRY_QUEUED"), current);
      }
      return this.defaultStateService.transition(request, this);
   }

   /** Whether autonomous mode is on for this companion now. */
   public boolean isAutonomyOn() {
      return readAutonomyEffective();
   }

   /**
    * The order form of {@link #transitionDefaultState}, for use while autonomy is on: the order is kept by
    * {@code AutonomyService}, the body runs it, and the saved default state is not written. Revisions and
    * {@code currentView} in the result are those of the saved state. The reason {@code SAVE_FAILED} beside a
    * non-rejected outcome means that the order holds but could not be saved. Server thread only.
    */
   public synchronized CompanionDefaultStateTransitionResult giveAutonomyOrder(CompanionDefaultState state) {
      java.util.Objects.requireNonNull(state, "state");
      if (!this.canonicalDefaultStateBinding || this.defaultStateService == null) {
         return orderRejected(state, "NO_CANONICAL_BINDING");
      }
      DefaultStateSchedulingGuard scheduling = defaultStateScheduling();
      if (scheduling == null || scheduling.stopped() || !scheduling.sameThread()) {
         return orderRejected(state, "WRONG_THREAD_RETRY_FAILED");
      }
      if (!readAutonomyEffective()) return orderRejected(state, "AUTONOMOUS_MODE_OFF");
      AutonomyOrder prior = readAutonomyOrder().orElse(null);
      boolean unchanged = prior != null && prior.state() == state;
      // The same order again keeps its guard place.
      HeroGuardTether anchor = unchanged ? prior.anchor() : null;
      if (state == CompanionDefaultState.HERO && anchor == null) {
         anchor = this.defaultStateService.captureGuardPlace(this).orElse(null);
         if (anchor == null) return orderRejected(state, "HERO_ANCHOR_INVALID");
      }
      AutonomyService.UpdateResult saved = saveAutonomyOrder(state, anchor, AutonomyRun.current());
      refreshAutonomy();
      // A failed save still leaves the order live until the owner leaves, so ask what holds now.
      if (saved != AutonomyService.UpdateResult.OK
            && !readAutonomyOrder().map(order -> order.state() == state).orElse(false)) {
         return orderRejected(state, "SAVE_FAILED");
      }
      this.getTaskRunner().enable();
      CompanionDefaultStateView view = getCompanionDefaultStateView();
      CompanionDefaultExecutionStatus status = this.defaultStateChain.currentView().executionStatus();
      CompanionDefaultStateTransitionResult.Outcome outcome;
      if (unchanged) {
         outcome = CompanionDefaultStateTransitionResult.Outcome.UNCHANGED;
      } else if (status == CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND) {
         outcome = CompanionDefaultStateTransitionResult.Outcome.SAVED_DEFERRED;
      } else if (status == CompanionDefaultExecutionStatus.APPLY_PENDING) {
         outcome = CompanionDefaultStateTransitionResult.Outcome.SAVED_APPLY_PENDING;
      } else {
         outcome = CompanionDefaultStateTransitionResult.Outcome.SAVED_ACTIVE;
      }
      return new CompanionDefaultStateTransitionResult(outcome, UUID.randomUUID(), view.persistenceRevision(),
            view.persistenceRevision(), state, status,
            saved == AutonomyService.UpdateResult.OK ? Optional.empty() : Optional.of("SAVE_FAILED"), view);
   }

   private CompanionDefaultStateTransitionResult orderRejected(CompanionDefaultState state, String reasonToken) {
      CompanionDefaultStateView current = cachedDefaultStateView();
      return new CompanionDefaultStateTransitionResult(CompanionDefaultStateTransitionResult.Outcome.REJECTED,
            UUID.randomUUID(), current.persistenceRevision(), current.persistenceRevision(), state,
            current.executionStatus(), Optional.of(reasonToken), current);
   }

   /** The pulse this body is attached to, or null. */
   public AutonomyPulse currentAutonomyPulse() {
      return this.autonomyPulse;
   }

   /** The run whose work is being done: the one in scope, else the open run of the pulse, else NONE. */
   public AutonomyRun currentAutonomyRun() {
      AutonomyRun run = AutonomyRun.current();
      AutonomyPulse pulse = this.autonomyPulse;
      return run != AutonomyRun.NONE || pulse == null ? run : pulse.openRun();
   }

   /**
    * The service for a model call inside the command of {@code run}. A run that was accepted with autonomy on is billed
    * to the payer of its own turn; any other work to the companion's current payer. Server thread.
    */
   public Player2APIService getPlayer2APIService(AutonomyRun run) {
      Player2APIService billed = run.billedService();
      return billed == null ? this.player2apiService : billed.withPresentPayer();
   }

   /**
    * Asks for the autonomy value and the order and gives the body the matching state. Runs every tick (the answers
    * come from memory), so a change needs no call into the body. A body without the canonical binding is left
    * alone. Server thread only.
    */
   protected synchronized void refreshAutonomy() {
      if (!this.canonicalDefaultStateBinding || this.defaultStateService == null) return;
      // The service gives a new pulse after it removed the old one, as when the owner was away.
      AutonomyPulse pulse = resolveAutonomyPulse();
      if (pulse != this.autonomyPulse) attachAutonomyPulse(pulse);
      boolean wasOn = this.autonomyOn;
      applyAutonomyBody();
      if (wasOn == this.autonomyOn) return;
      // Switched: the new body starts, unless the chat bridge (and with it the runner) is off.
      if (!this.chatClefDisabled) this.getTaskRunner().enable();
      if (!this.autonomyOn) this.defaultStateService.requestPendingResolution(this);
   }

   private void attachAutonomy() {
      reloadAutonomy();
      attachAutonomyPulse(resolveAutonomyPulse());
      applyAutonomyBody();
   }

   private void attachAutonomyPulse(AutonomyPulse pulse) {
      AutonomyPulse prior = this.autonomyPulse;
      this.autonomyPulse = pulse;
      if (prior != null && prior != pulse) prior.detach(this);
      if (pulse != null) {
         pulse.attach(this, getWorld() == null ? "" : getWorld().dimension().location().toString());
      }
   }

   private void detachAutonomy() {
      AutonomyPulse pulse = this.autonomyPulse;
      this.autonomyPulse = null;
      this.autonomyOn = false;
      if (this.defaultStateChain != null) this.defaultStateChain.clearBodyOverride();
      if (pulse != null) pulse.detach(this);
   }

   private void applyAutonomyBody() {
      this.autonomyOn = readAutonomyEffective();
      if (!this.autonomyOn) {
         this.defaultStateChain.clearBodyOverride();
         return;
      }
      AutonomyOrder order = readAutonomyOrder().orElse(null);
      // No order, or a guard order without a usable place: the autonomous body is Idle.
      if (order == null || (order.state() == CompanionDefaultState.HERO && (order.anchor() == null
            || order.anchor().anchorState() != HeroGuardTether.AnchorState.RESOLVED))) {
         this.defaultStateChain.setBodyOverride(CompanionDefaultState.IDLE, null);
      } else {
         this.defaultStateChain.setBodyOverride(order.state(), order.anchor());
      }
   }

   /**
    * Only a {@code stop} command has a run in scope; the stop of a removed body sets no hold and keeps the order.
    * The order ends after the hold has begun, so its end starts no wait.
    */
   private void reportStopToAutonomy() {
      AutonomyRun run = AutonomyRun.current();
      AutonomyPulse pulse = this.autonomyPulse;
      if (run == AutonomyRun.NONE || pulse == null) return;
      pulse.stopped(run);
      if (!readAutonomyEffective()) return;
      endAutonomyOrder();
      refreshAutonomy();
   }

   // The autonomy calls of this body, apart so that lifecycle self-tests can answer them.

   protected void reloadAutonomy() {
      if (hasAutonomyIdentity()) {
         AutonomyService.reload(this.defaultStateServer, this.companionOwnerUuid, this.companionCharacterId.value());
      }
   }

   protected boolean readAutonomyEffective() {
      return hasAutonomyIdentity() && AutonomyService.effective(this.defaultStateServer,
            this.companionOwnerUuid, this.companionCharacterId.value());
   }

   protected Optional<AutonomyOrder> readAutonomyOrder() {
      return hasAutonomyIdentity() ? AutonomyService.order(this.defaultStateServer,
            this.companionOwnerUuid, this.companionCharacterId.value()) : Optional.empty();
   }

   protected AutonomyService.UpdateResult saveAutonomyOrder(CompanionDefaultState state, HeroGuardTether anchor,
         AutonomyRun by) {
      return hasAutonomyIdentity() ? AutonomyService.giveOrder(this.defaultStateServer, this.companionOwnerUuid,
            this.companionCharacterId.value(), state, anchor, by) : AutonomyService.UpdateResult.INVALID_VALUE;
   }

   protected void endAutonomyOrder() {
      if (hasAutonomyIdentity()) {
         AutonomyService.endOrder(this.defaultStateServer, this.companionOwnerUuid, this.companionCharacterId.value());
      }
   }

   protected AutonomyPulse resolveAutonomyPulse() {
      return hasAutonomyIdentity() ? AutonomyService.pulse(this.defaultStateServer, this.companionOwnerUuid,
            this.companionCharacterId.value()) : null;
   }

   private boolean hasAutonomyIdentity() {
      return this.defaultStateServer != null && this.companionOwnerUuid != null
            && this.companionCharacterId != null;
   }

   private CompanionDefaultStateView cachedDefaultStateView() {
      return this.defaultStateBindingView != null
            ? this.defaultStateBindingView
            : this.defaultStateChain.currentView();
   }

    static DefaultStateRuntimeEvent eventForTransition(
         CompanionDefaultStateTransitionResult result, boolean queued) {
      if (result != null && result.controlledReasonToken().orElse("").equals("REVISION_EXHAUSTED")) {
         return DefaultStateRuntimeEvent.REVISION_EXHAUSTED;
      }
      if (result == null) return DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED;
      if (queued && !result.isRetryDisposition()
            && result.outcome() != CompanionDefaultStateTransitionResult.Outcome.REJECTED
            && result.outcome() != CompanionDefaultStateTransitionResult.Outcome.STALE_REVISION) {
         return DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_APPLIED;
      }
      return DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED;
   }

   /** Server effects are isolated so lifecycle tests can drain the actual queued controller work. */
   protected DefaultStateSchedulingGuard defaultStateScheduling() {
      MinecraftServer server = this.defaultStateServer;
      return server == null ? null : new DefaultStateSchedulingGuard(
            server::isStopped, server::isSameThread, server::execute,
            () -> CompanionDefaultStateServiceRegistry.forServer(server));
   }

   public static final class DefaultStateSchedulingGuard {
      private final BooleanSupplier stopped;
      private final BooleanSupplier sameThread;
      private final Consumer<Runnable> dispatcher;
      private final java.util.function.Supplier<CompanionDefaultStateService> service;

      public DefaultStateSchedulingGuard(BooleanSupplier stopped, BooleanSupplier sameThread) {
         this(stopped, sameThread,
               task -> { throw new IllegalStateException("dispatcher unavailable"); },
               () -> { throw new IllegalStateException("service unavailable"); });
      }

      public DefaultStateSchedulingGuard(BooleanSupplier stopped, BooleanSupplier sameThread,
            Consumer<Runnable> dispatcher,
            java.util.function.Supplier<CompanionDefaultStateService> service) {
         this.stopped = java.util.Objects.requireNonNull(stopped, "stopped");
         this.sameThread = java.util.Objects.requireNonNull(sameThread, "sameThread");
         this.dispatcher = java.util.Objects.requireNonNull(dispatcher, "dispatcher");
         this.service = java.util.Objects.requireNonNull(service, "service");
      }

      public boolean stopped() { return this.stopped.getAsBoolean(); }
      public boolean sameThread() { return this.sameThread.getAsBoolean(); }
      public boolean mayQueue() { return !stopped() && !sameThread(); }
      public void execute(Runnable task) { this.dispatcher.accept(task); }
      public CompanionDefaultStateService service() { return this.service.get(); }
   }

   public boolean isDefaultStateHeroActuallyExecuting() {
      return this.defaultStateChain != null && this.defaultStateChain.isHeroActuallyExecuting();
   }

   /**
    * Delivers a closed default-state runtime event to both audiences without resolving a command callback.
    * Player chat is scoped to the stable owner UUID; the model note is fixed and bounded by the enum.
    */
   public void reportDefaultStateRuntimeEvent(DefaultStateRuntimeEvent event) {
      DefaultStateRuntimeEvent boundedEvent = java.util.Objects.requireNonNull(event, "event");
      MinecraftServer server = this.defaultStateServer;
      if (server == null || server.isStopped() || !server.isSameThread()) return;
      AiConversationFeedback.deferInfo(this, boundedEvent.modelNote());
      ServerPlayer stableOwner = this.companionOwnerUuid == null
            ? null : server.getPlayerList().getPlayer(this.companionOwnerUuid);
      if (stableOwner != null) {
         AgentSideEffects.broadcastChatToPlayer(server,
               Component.translatable(boundedEvent.playerTranslationKey()), stableOwner);
      }
   }

   /**
    * Queues bounded command feedback without touching world/player state on the caller thread. The
    * closure is the sole owner of server/player access; a missing server or rejected queue is a bounded
    * unavailable delivery and never causes a duplicate immediate broadcast.
    */
   public boolean queuePlayerFeedbackOnServerThread(String translationKey, Object... args) {
      java.util.Objects.requireNonNull(translationKey, "translationKey");
      Object[] boundedArgs = args == null ? new Object[0] : args.clone();
      MinecraftServer server = this.defaultStateServer;
      if (server == null) return false;
      try {
         server.execute(() -> {
            if (server.isStopped() || !server.isSameThread()) return;
            ServerPlayer stableOwner = this.companionOwnerUuid == null
                  ? null : server.getPlayerList().getPlayer(this.companionOwnerUuid);
            if (stableOwner != null) {
               AgentSideEffects.broadcastChatToPlayer(server,
                     Component.translatable(translationKey, boundedArgs), stableOwner);
            }
         });
         return true;
      } catch (RuntimeException queueFailure) {
         return false;
      }
   }

   public boolean hasCanonicalDefaultStateBinding() {
      return this.canonicalDefaultStateBinding && this.defaultStateService != null && this.companionOwnerUuid != null
            && this.companionCharacterId != null
            && this.defaultStateService.isBoundController(this.companionOwnerUuid,
                  this.companionCharacterId, this);
   }

   /** Like {@link #hasCanonicalDefaultStateBinding()}, but from memory only, for the autonomy tick. */
   public boolean isDefaultStateBoundInMemory() {
      return this.canonicalDefaultStateBinding && this.defaultStateService != null && this.companionOwnerUuid != null
            && this.companionCharacterId != null && this.defaultStateService.isBoundInMemory(this);
   }

   public boolean hasActiveNonIdleUserTask() {
      return this.userTaskChain.hasActiveNonIdleUserTask();
   }

   public java.util.Optional<com.player2.playerengine.executor.StepExecution> getActiveTrackedStep() {
      return this.stepExecutorAdapter.getRunningExecution();
   }

   public BotBehaviour getBehaviour() {
      return this.botBehaviour;
   }

   public boolean isPaused() {
      return this.paused;
   }

   public void setPaused(boolean pausing) {
      this.paused = pausing;
   }

   public Task getStoredTask() {
      return this.storedTask;
   }

   public void setStoredTask(Task currentTask) {
      this.storedTask = currentTask;
   }

   public ItemStorageTracker getItemStorage() {
      return this.storageTracker;
   }

   public SurvivalConsumptionLedger getSurvivalConsumptionLedger() {
      return this.survivalConsumptionLedger;
   }

   public EntityTracker getEntityTracker() {
      return this.entityTracker;
   }

   public CraftingRecipeTracker getCraftingRecipeTracker() {
      return this.craftingRecipeTracker;
   }

   public BlockScanner getBlockScanner() {
      return this.blockScanner;
   }

   public SimpleChunkTracker getChunkTracker() {
      return this.chunkTracker;
   }

   /** The blocks this companion's mine task gave up on, for every request of this controller. */
   public MineTargetSkipList getMineTargetSkipList() {
      return this.mineTargetSkipList;
   }

   public MiscBlockTracker getMiscBlockTracker() {
      return this.miscBlockTracker;
   }

   public PlayerEngineSettings getModSettings() {
      if (this.settings == null) {
         this.settings = new PlayerEngineSettings();
      }
      return this.settings;
   }

   public record SettingsPublicationOutcome(int controllerCount, int appliedCount,
                                            int pendingCount, int failedCount) {
      public boolean fullyApplied() {
         return this.pendingCount == 0 && this.failedCount == 0;
      }

      public boolean hasFailures() {
         return this.failedCount > 0;
      }
   }

   public enum SettingsLiveState {
      APPLIED,
      PENDING,
      FAILED
   }

   private enum ControllerPublicationState {
      APPLIED,
      PENDING,
      FAILED
   }

   public static SettingsPublicationOutcome publishSettingsFromAdmin(PlayerEngineSettings settings) {
      if (settings == null) {
         return new SettingsPublicationOutcome(1, 0, 0, 1);
      }
      // Live at once, also for companions without a controller.
      ChunkLoadingGlobals.publish(settings);
      List<PlayerEngineController> controllers;
      try {
         controllers = List.copyOf(staticControllers.values());
      } catch (RuntimeException e) {
         LOGGER.warn("Unable to snapshot PlayerEngine controllers for an admin settings publication.", e);
         return new SettingsPublicationOutcome(1, 0, 0, 1);
      }
      long generation = SETTINGS_PUBLICATION_GENERATION.incrementAndGet();
      int applied = 0;
      int pending = 0;
      int failed = 0;
      for (PlayerEngineController controller : controllers) {
         ControllerPublicationState state = ControllerPublicationState.FAILED;
         try {
            LivingEntity player = controller.getPlayer();
            MinecraftServer server = player == null ? null : player.getServer();
            if (server == null) {
               controller.markSettingsPublicationState(generation, SettingsLiveState.FAILED);
               state = ControllerPublicationState.FAILED;
            } else {
               PlayerEngineSettings controllerCopy = settings.defensiveCopy();
               if (server.isSameThread()) {
                  state = applyAdminSettingsSafely(controller, controllerCopy, server, generation, true);
               } else {
                  controller.markSettingsPublicationState(generation, SettingsLiveState.PENDING);
                  server.execute(() -> applyAdminSettingsSafely(
                        controller, controllerCopy, server, generation, true));
                  state = ControllerPublicationState.PENDING;
               }
            }
         } catch (RuntimeException e) {
            controller.markSettingsPublicationState(generation, SettingsLiveState.FAILED);
            LOGGER.warn("Unable to publish admin settings to one PlayerEngine controller; continuing.", e);
         }
         switch (state) {
            case APPLIED -> applied++;
            case PENDING -> pending++;
            case FAILED -> failed++;
         }
      }
      return new SettingsPublicationOutcome(controllers.size(), applied, pending, failed);
   }

   public static SettingsLiveState currentSettingsLiveState() {
      SettingsLiveState aggregate = SettingsLiveState.APPLIED;
      try {
         for (PlayerEngineController controller : staticControllers.values()) {
            if (controller == null) {
               continue;
            }
            SettingsLiveState state = controller.settingsLiveState;
            if (state == SettingsLiveState.FAILED) {
               return SettingsLiveState.FAILED;
            }
            if (state == SettingsLiveState.PENDING) {
               aggregate = SettingsLiveState.PENDING;
            }
         }
      } catch (RuntimeException e) {
         LOGGER.warn("Unable to inspect PlayerEngine live settings state.", e);
         return SettingsLiveState.FAILED;
      }
      return aggregate;
   }

   private static ControllerPublicationState applyAdminSettingsSafely(
         PlayerEngineController controller,
         PlayerEngineSettings settings,
         MinecraftServer server,
         long generation,
      boolean retryAllowed) {
      try {
         return controller.applyAdminSettings(settings, generation);
      } catch (RuntimeException e) {
         LOGGER.warn("Unable to apply admin settings to one PlayerEngine controller.", e);
         if (retryAllowed && server != null) {
            try {
               server.tell(new TickTask(server.getTickCount() + 1,
                     () -> applyAdminSettingsSafely(controller, settings, server, generation, false)));
               controller.markSettingsPublicationState(generation, SettingsLiveState.PENDING);
               return ControllerPublicationState.PENDING;
            } catch (RuntimeException retryScheduleFailure) {
               LOGGER.warn("Unable to schedule one PlayerEngine admin settings retry.", retryScheduleFailure);
            }
         }
         controller.markSettingsPublicationState(generation, SettingsLiveState.FAILED);
         return ControllerPublicationState.FAILED;
      }
   }

   private void applyInitiallyLoadedSettings(PlayerEngineSettings newSettings) {
      PlayerEngineSettings initial = newSettings != null
            ? newSettings.defensiveCopy() : new PlayerEngineSettings();
      this.reconcileAcceptableThrowawayItems(initial);
      this.settings = initial;
      ChunkLoadingGlobals.publish(initial);
      this.stagedSettings = null;
      this.stagedAdoptionFailures = 0;
      this.settingsLiveState = SettingsLiveState.APPLIED;
   }

   private synchronized ControllerPublicationState applyAdminSettings(
         PlayerEngineSettings newSettings, long generation) {
      if (newSettings == null) {
         throw new IllegalArgumentException("Admin settings publication cannot be null");
      }
      if (generation < this.settingsPublicationGeneration) {
         return switch (this.settingsLiveState) {
            case APPLIED -> ControllerPublicationState.APPLIED;
            case PENDING -> ControllerPublicationState.PENDING;
            case FAILED -> ControllerPublicationState.FAILED;
         };
      }
      PlayerEngineSettings desired = newSettings.defensiveCopy();
      Task currentTask = this.userTaskChain == null ? null : this.userTaskChain.getCurrentTask();
      boolean activeRealTask = this.userTaskChain != null
            && this.userTaskChain.hasActiveNonIdleUserTask();
      if (activeRealTask) {
         PlayerEngineSettings live = desired.defensiveCopy();
         live.copyNextTaskValuesFrom(this.getModSettings());
         this.settings = live;
         this.stagedSettings = desired;
         this.stagedAdoptionFailures = 0;
         if (!(currentTask instanceof BodyLanguageTask)) {
            this.observedUserTask = currentTask;
         }
         this.settingsPublicationGeneration = generation;
         this.settingsLiveState = SettingsLiveState.PENDING;
         return ControllerPublicationState.PENDING;
      }

      this.reconcileAcceptableThrowawayItems(desired);
      this.settings = desired;
      this.stagedSettings = null;
      this.observedUserTask = null;
      this.stagedAdoptionFailures = 0;
      this.settingsPublicationGeneration = generation;
      this.settingsLiveState = SettingsLiveState.APPLIED;
      return ControllerPublicationState.APPLIED;
   }

   private synchronized void markSettingsPublicationState(long generation, SettingsLiveState state) {
      if (state != null && generation >= this.settingsPublicationGeneration) {
         this.settingsPublicationGeneration = generation;
         this.settingsLiveState = state;
      }
   }

   private void observeSettingsTaskBoundary() {
      if (this.userTaskChain == null) {
         return;
      }
      Task currentTask = this.userTaskChain.getCurrentTask();
      if (currentTask instanceof BodyLanguageTask) {
         // A transient gesture is an overlay, not a next-task boundary. Preserve the underlying
         // task identity so resuming it cannot activate staged settings mid-task.
         return;
      }
      if (!this.userTaskChain.hasActiveNonIdleUserTask() || currentTask == null) {
         this.observedUserTask = null;
         this.adoptStagedSettings();
      } else if (this.observedUserTask == null) {
         this.observedUserTask = currentTask;
      } else if (this.observedUserTask != currentTask) {
         this.observedUserTask = currentTask;
         this.adoptStagedSettings();
      }
   }

   private void adoptStagedSettings() {
      if (this.stagedSettings == null || this.stagedAdoptionFailures >= 2) {
         return;
      }
      PlayerEngineSettings desired = this.stagedSettings;
      try {
         this.reconcileAcceptableThrowawayItems(desired);
         this.settings = desired;
         this.stagedSettings = null;
         this.stagedAdoptionFailures = 0;
         this.settingsLiveState = SettingsLiveState.APPLIED;
      } catch (RuntimeException e) {
         this.stagedAdoptionFailures++;
         this.settingsLiveState = this.stagedAdoptionFailures >= 2
               ? SettingsLiveState.FAILED : SettingsLiveState.PENDING;
         LOGGER.warn("Unable to adopt staged PlayerEngine settings at a task boundary (attempt {}/2).",
               this.stagedAdoptionFailures, e);
      }
   }

   private void reconcileAcceptableThrowawayItems(PlayerEngineSettings newSettings) {
      List<Item> acceptable = this.getBaritoneSettings().acceptableThrowawayItems.get();
      LinkedHashSet<Item> configured = new LinkedHashSet<>();
      for (Item item : newSettings.getThrowawayItems(this, true)) {
         if (item != null) {
            configured.add(item);
         }
      }
      synchronized (THROWAWAY_INJECTIONS) {
         List<Item> underlying = new ArrayList<>(acceptable);
         LinkedHashSet<Item> previouslyInjected = THROWAWAY_INJECTIONS.get(acceptable);
         if (previouslyInjected != null) {
            for (Item item : previouslyInjected) {
               underlying.remove(item);
            }
         }

         LinkedHashSet<Item> underlyingItems = new LinkedHashSet<>(underlying);
         LinkedHashSet<Item> newlyInjected = new LinkedHashSet<>();
         for (Item item : configured) {
            if (underlyingItems.add(item)) {
               underlying.add(item);
               newlyInjected.add(item);
            }
         }

         acceptable.clear();
         acceptable.addAll(underlying);
         if (newlyInjected.isEmpty()) {
            THROWAWAY_INJECTIONS.remove(acceptable);
         } else {
            THROWAWAY_INJECTIONS.put(acceptable, newlyInjected);
         }
      }
   }

   public FoodChain getFoodChain() {
      return this.foodChain;
   }

   public MobDefenseChain getMobDefenseChain() {
      return this.mobDefenseChain;
   }

   public MLGBucketFallChain getMLGBucketChain() {
      return this.mlgBucketChain;
   }

   public void log(String message) {
      Debug.logMessage(message);
   }

   public void logWarning(String message) {
      Debug.logWarning(message);
   }

   public static boolean inGame() {
      return true;
   }

   public LivingEntity getPlayer() {
      return this.ctx.entity();
   }

   public InputControls getInputControls() {
      return this.inputControls;
   }

   public SlotHandler getSlotHandler() {
      return this.slotHandler;
   }

   public PickupArmorEvalQueue getPickupArmorEvalQueue() {
      return this.pickupArmorEvalQueue;
   }

   public PickupWeaponEvalQueue getPickupWeaponEvalQueue() {
      return this.pickupWeaponEvalQueue;
   }

   public ExplicitEquipPolicy getExplicitEquipPolicy() {
      return this.explicitEquipPolicy;
   }

   public LivingEntityInventory getInventory() {
      return this.getBaritone().getEntityContext().inventory();
   }

   public PlayerExtraController getControllerExtras() {
      return this.extraController;
   }

   public void setChatClefEnabled(boolean enabled) {
      ConversationManager.getOrCreateEventQueueData(this).setEnabled(enabled);

      if (!enabled) {
         // A saved plan that waits for the end of a fight has no task here to cancel, and would come back.
         com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.stopWaitingBuilds(this);
         requestDurableStop(StopReason.CANCELLED_OPERATOR.name().toLowerCase(java.util.Locale.ROOT));
         this.getUserTaskChain().cancel(this);
         this.getTaskRunner().disable();
      }
      applyChatClefToAutonomy(enabled);
   }

   /** Autonomy's part of {@link #setChatClefEnabled}; apart from it so that a self-test can drive it. */
   protected void applyChatClefToAutonomy(boolean enabled) {
      boolean wasDisabled = this.chatClefDisabled;
      this.chatClefDisabled = !enabled;
      if (!enabled) return;
      AutonomyPulse pulse = this.autonomyPulse;
      boolean runnerWasOff = !this.getTaskRunner().isActive();
      // After a player's stop the runner stays off until that hold ends.
      if (this.autonomyOn && (pulse == null || !pulse.stopHeld())) this.getTaskRunner().enable();
      if (pulse != null && (wasDisabled || runnerWasOff)) pulse.enter(AutonomyPulse.Entry.RUNNER_ON);
   }

   public void logCharacterMessage(String message, Character character, boolean isPublic) {
      int maxLength = 256;
      int start = 0;

      while (start < message.length()) {
         int end = Math.min(start + maxLength, message.length());
         String chunk = message.substring(start, end);
         if (chunk.length() > 0 && !chunk.isBlank()) {
            Debug.logCharacterMessage(chunk, character, isPublic);
         }

         start = end;
      }
   }

   public Player getOwner() {
      return this.owner;
   }

   public UUID getCompanionOwnerUuid() {
      return this.companionOwnerUuid;
   }

   /** Canonical validated character identity paired with {@link #getCompanionOwnerUuid()}. */
   public CompanionCharacterId getCompanionCharacterId() {
      return this.companionCharacterId;
   }

   public Optional<String> getStableOwnerName() {
      return Optional.ofNullable(this.stableOwnerName);
   }

   public void setOwner(Player owner) {
      this.owner = owner;
      if (aiPersistantData != null && !isLifecycleClosed()) {
         AIPersistantData data = aiPersistantData;
         rebindOwnerHistoryAndReport(data::rebindOwnerPersistenceIfChanged, data::updateSystemPrompt,
               this::reportConversationHistoryNotSaved);
      }
   }

   /**
    * 1d owner rebind sequence: the serialized rebind ({@code AIPersistantData#rebindHistoryIfChanged} under the
    * history-path monitor), the system-prompt refresh, then the refused-save report to the same controller (the
    * conversation stays open). Every result continues; a null result (nothing rebound) reports nothing.
    */
   @Nullable
   public static ConversationHistory.SaveResult rebindOwnerHistoryAndReport(
         Supplier<ConversationHistory.SaveResult> rebind,
         Runnable refreshSystemPrompt,
         Predicate<ConversationHistory.SaveResult> reportToSameController) {
      ConversationHistory.SaveResult oldHistorySave = rebind.get();
      refreshSystemPrompt.run();
      reportToSameController.test(oldHistorySave);
      return oldHistorySave;
   }

   /** Model-facing note for a hand-over whose checked history save did not succeed (raw English, bounded). */
   public static final String HISTORY_NOT_SAVED_MODEL_NOTE =
         "Note: your recent conversation could not be saved, so the last few exchanges may be missing later. "
         + "Do not claim they were saved.";

   /** The player line's lang key for {@link #reportConversationHistoryNotSaved}. */
   public static final String HISTORY_NOT_SAVED_KEY = "message.playerengine.conversation.history_not_saved";

   /**
    * 1d hand-over degradation (disconnect-return, relocation, owner rebind): when a checked save did not succeed and
    * a live consumer remains (owner online and this conversation still open), sends one keyed player line through
    * the existing progress broadcast and one bounded raw-English note through {@code deferInfo}. Never wakes the
    * model, never recreates a queue. The caller sends it once per history and result.
    *
    * @return true when the degradation was delivered
    */
   public boolean reportConversationHistoryNotSaved(@Nullable ConversationHistory.SaveResult result) {
      return reportHistoryNotSaved(result,
            () -> getOwner() instanceof ServerPlayer owner && !owner.isRemoved(),
            () -> ConversationManager.lifecycleConversationFor(lifecycleEntityUuidOrNull(), this),
            line -> reportAgenticProgress(line, true),
            AgentConversationData::deferInfo);
   }

   /**
    * The hand-over report with its dependencies injected (the production method above passes the owner check, the
    * lookup-only conversation, the progress broadcast and {@code deferInfo}). Non-SAVED/SKIPPED/null with a live
    * owner and an open conversation: exactly one raw-English model note, then one keyed player line. Anything else
    * sends nothing. Never throws.
    */
   public static boolean reportHistoryNotSaved(
         @Nullable ConversationHistory.SaveResult result,
         BooleanSupplier ownerLive,
         Supplier<AgentConversationData> conversationLookup,
         Consumer<Component> playerSink,
         BiPredicate<AgentConversationData, Event.InfoMessage> modelSink) {
      if (result == null || result == ConversationHistory.SaveResult.SAVED
            || result == ConversationHistory.SaveResult.SKIPPED) {
         return false;
      }
      try {
         AgentConversationData conversation = conversationLookup.get();
         if (conversation == null || conversation.isLifecycleClosed() || !ownerLive.getAsBoolean()) {
            return false;
         }
         modelSink.test(conversation, new Event.InfoMessage(HISTORY_NOT_SAVED_MODEL_NOTE));
         playerSink.accept(Component.translatable(HISTORY_NOT_SAVED_KEY));
         return true;
      } catch (RuntimeException failed) {
         LOGGER.warn("conversation_history_not_saved_report failure={}", failed.getClass().getSimpleName());
         return false;
      }
   }

   public boolean isOwner(UUID playerToCheck) {
      return playerToCheck.equals(owner.getUUID());
   }

   public AIPersistantData getAIPersistantData() {
      return this.aiPersistantData;
   }

   public Player2APIService getPlayer2APIService() {
      return this.player2apiService;
   }

   public String getOwnerUsername() {
      if (getOwner() == null) {
         return "UNKNOWN OWNER";
      }
      return getOwner().getName().getString();
   }

   public Optional<ServerPlayer> getClosestPlayer() {
      return this.getWorld().players().stream().sorted((a, b) -> {
         float adist = a.distanceTo(this.getEntity());
         float bdist = b.distanceTo(this.getEntity());
         return Float.compare(adist, bdist);
      }).findFirst();
   }

   /**
    * Player-facing agentic progress broadcast (non-milestone). Convenience overload that applies the
    * {@link #MIN_REPORT_INTERVAL_MS} throttle. See {@link #reportAgenticProgress(String, boolean)}.
    */
   public void reportAgenticProgress(String message) {
      reportAgenticProgress(message, false);
   }

   /**
    * Deterministic, throttled/deduplicated agentic progress reporting to the OWNING player. Reuses
    * the existing chat channel ({@link AgentSideEffects#broadcastChatToPlayer}); it adds NO Player2
    * API call and consumes no model budget — the {@code message} is a pre-built deterministic string
    * (a step's {@code describeProgress()} output or a fixed milestone/failure note).
    *
    * <p>Audience is OWNER-SCOPED: it targets {@link #getOwner()} when that owner is an online
    * {@link ServerPlayer}, else the nearest player, else no-ops. This INTENTIONALLY differs from
    * {@link AgentSideEffects#onEntityMessage} which broadcasts AI dialogue to ALL players (its
    * owner-filter is commented out). Progress is a private status feed for the owner, not dialogue —
    * do not "fix" this to all-players.
    *
    * <p>Throttle/dedup: non-milestone lines are skipped when fired within {@link #MIN_REPORT_INTERVAL_MS}
    * of the last broadcast. Milestone/failure lines ({@code milestone == true}) BYPASS the interval so a
    * failure is never swallowed by the rate limit, but ALL lines still dedup against the last broadcast
    * message for this bot. No-ops on null/blank message, missing server, or no resolvable player.
    *
    * @param message   pre-built deterministic progress/failure text (no model call)
    * @param milestone when true, bypass the interval throttle (still deduplicated)
    */
   public void reportAgenticProgress(String message, boolean milestone) {
      // 1. blank guard.
      if (message == null || message.isBlank()) {
         return;
      }
      // 2. resolve server — there is no getServer() on the controller; use getPlayer().getServer().
      MinecraftServer server = (getPlayer() != null) ? getPlayer().getServer() : null;
      if (server == null) {
         return;
      }
      // 3. resolve target ServerPlayer. getOwner() returns Player (NOT ServerPlayer), so the
      //    instanceof-cast is required; fall back to the nearest player; else no-op.
      ServerPlayer target;
      if (getOwner() instanceof ServerPlayer sp) {
         target = sp;
      } else {
         target = getClosestPlayer().orElse(null);
      }
      if (target == null) {
         return;
      }
      long now = System.currentTimeMillis();
      // 4. throttle (non-milestone only): skip if too soon after the last broadcast.
      if (!milestone && (now - lastAgenticReportMs) < MIN_REPORT_INTERVAL_MS) {
         return;
      }
      // 5. dedup: skip identical consecutive messages (applies to milestones too).
      if (message.equals(lastAgenticReportMessage)) {
         return;
      }
      // 6. broadcast via the single existing player-chat path, prefixed with the bot name.
      AgentSideEffects.broadcastChatToPlayer(server,
            Component.translatable("message.playerengine.agent.progress_prefix",
                  agenticReportBotName(), message),
            target);
      // 7. update throttle/dedup state.
      lastAgenticReportMs = now;
      lastAgenticReportMessage = message;
   }

   /**
    * Client-localized agentic progress broadcast (non-milestone). Convenience overload that applies
    * the {@link #MIN_REPORT_INTERVAL_MS} throttle. See {@link #reportAgenticProgress(Component, boolean)}.
    */
   public void reportAgenticProgress(Component message) {
      reportAgenticProgress(message, false);
   }

   /**
    * Component variant of {@link #reportAgenticProgress(String, boolean)}: the player-facing
    * {@code message} is passed UNRESOLVED into the prefix template's {@code %2$s} arg so the CLIENT
    * resolves the translation (the {@code String} overload resolves on the server, always en_us).
    * Throttle/dedup behavior is preserved — dedup keys on {@code message.getString()}, the same
    * English text the {@code String} path used.
    *
    * @param message   pre-built deterministic progress/failure {@link Component} (no model call)
    * @param milestone when true, bypass the interval throttle (still deduplicated)
    */
   public void reportAgenticProgress(Component message, boolean milestone) {
      // 1. null guard.
      if (message == null) {
         return;
      }
      // 1b. blank guard / dedup key (resolved server-side only for throttle/dedup, NOT broadcast).
      String dedupKey = message.getString();
      if (dedupKey.isBlank()) {
         return;
      }
      // 2. resolve server — there is no getServer() on the controller; use getPlayer().getServer().
      MinecraftServer server = (getPlayer() != null) ? getPlayer().getServer() : null;
      if (server == null) {
         return;
      }
      // 3. resolve target ServerPlayer. getOwner() returns Player (NOT ServerPlayer), so the
      //    instanceof-cast is required; fall back to the nearest player; else no-op.
      ServerPlayer target;
      if (getOwner() instanceof ServerPlayer sp) {
         target = sp;
      } else {
         target = getClosestPlayer().orElse(null);
      }
      if (target == null) {
         return;
      }
      long now = System.currentTimeMillis();
      // 4. throttle (non-milestone only): skip if too soon after the last broadcast.
      if (!milestone && (now - lastAgenticReportMs) < MIN_REPORT_INTERVAL_MS) {
         return;
      }
      // 5. dedup: skip identical consecutive messages (applies to milestones too).
      if (dedupKey.equals(lastAgenticReportMessage)) {
         return;
      }
      // 6. broadcast via the single existing player-chat path; the UNRESOLVED message is nested as the
      //    prefix template's %2$s arg so the client resolves the whole thing in its own locale.
      AgentSideEffects.broadcastChatToPlayer(server,
            Component.translatable("message.playerengine.agent.progress_prefix",
                  agenticReportBotName(), message),
            target);
      // 7. update throttle/dedup state.
      lastAgenticReportMs = now;
      lastAgenticReportMessage = dedupKey;
   }

   /** Short bot name used as the {@code [<botName>] } prefix on agentic progress/failure lines. */
   private String agenticReportBotName() {
      Character character = this.getAIPersistantData() != null ? this.getAIPersistantData().getCharacter() : null;
      if (character != null && character.shortName() != null && !character.shortName().isBlank()) {
         return character.shortName();
      }
      return this.getEntity().getName().getString();
   }

   /**
    * Owner request 2026-12-25 (round 6, item 19): a portal takes her only on her way through it: a job or an order runs,
    * or she follows her owner. Standing or pushed into one while idle (no job, any other state) does nothing. The body
    * asks this before the game moves it through a portal; a relocation to her owner is not a portal and is not asked.
    */
   public boolean onHerWayThroughPortals() {
      // Round 6 (A1 review): a gesture alone (a nod) is no job; a job paused under an overlay still counts.
      if (this.getUserTaskChain() != null && this.getUserTaskChain().hasActiveJob()) return true;
      // The follow intent with her owner online, also while she waits for the owner who already crossed.
      DefaultStateChain chain = this.getDefaultStateChain();
      return chain != null && chain.followsOwnerIntent() && this.companionOwnerUuid != null && this.getWorld() != null
            && this.getWorld().getServer() != null
            && this.getWorld().getServer().getPlayerList().getPlayer(this.companionOwnerUuid) != null;
   }

   /** Owner request 2026-12-25 (round 6): see {@link #attackHostiles}. */
   public boolean isAttackHostilesOn() {
      return this.attackHostiles;
   }

   /** Owner request 2026-12-25 (round 6): changes only her own attacks; job, following, chat and autonomy go on. */
   public void setAttackHostiles(boolean on) {
      if (on != this.attackHostiles) {
         LOGGER.info("[FollowDiag] ATTACK-HOSTILES: {} -> {}", this.attackHostiles ? "on" : "off", on ? "on" : "off");
      }
      this.attackHostiles = on;
      // Round 6 (A1 review): a fight she chose herself ends with the switch; a player's order to fight goes on.
      AutonomyPulse pulse = this.autonomyPulse;
      AutonomyRun open = pulse == null ? AutonomyRun.NONE : pulse.openRun();
      com.player2.playerengine.tasks.base.Task job = this.getUserTaskChain() == null ? null
            : this.getUserTaskChain().getCurrentTask();
      if (!on && open != AutonomyRun.NONE && open.ownChoice() && job != null
            && job.thisOrChildSatisfies(t -> t instanceof com.player2.playerengine.tasks.entity.FightingOrder
                  || t instanceof com.player2.playerengine.tasks.entity.AbstractKillEntityTask
                  || t instanceof com.player2.playerengine.tasks.entity.KillEntitiesTask)) {
         AutonomyRun.inScope(open, () -> this.getUserTaskChain().cancel(this));
      }
   }

   public boolean getShouldDefendFromHostiles(){
      return this.shouldDefendFromHostiles;
   }
   public void setShouldDefendFromHostiles(boolean toSet){
      this.shouldDefendFromHostiles = toSet;
   }

   public FollowMode getFollowMode() { return this.followMode; }

   public void setFollowMode(FollowMode mode) {
      FollowMode resolved = (mode == null) ? FollowMode.NORMAL : mode;
      if (resolved != this.followMode) {
         LOGGER.info("[FollowDiag] MODE-CHANGE: {} -> {}", this.followMode, resolved);
      }
      this.followMode = resolved;
      // Derived side-effect: COWARD suppresses MobDefenseChain; NORMAL/DEFENDER keep it active.
      // Keep shouldDefendFromHostiles independently settable; this is the driver, not the store.
      this.setShouldDefendFromHostiles(this.followMode == FollowMode.COWARD);
   }
}
