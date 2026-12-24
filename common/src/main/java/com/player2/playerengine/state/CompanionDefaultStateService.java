package com.player2.playerengine.state;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.chains.DefaultStateChain;
import com.player2.playerengine.state.CompanionDefaultStateStore.LoadResult;
import com.player2.playerengine.state.CompanionDefaultStateStore.LoadStatus;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult.Outcome;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Single serialized desired-state authority for one server/save root. */
public final class CompanionDefaultStateService implements AutoCloseable {
    private final CompanionDefaultStateStore store;
    private final CanonicalAnchorSampler anchorSampler;
    private final Predicate<PlayerEngineController> serverThreadPredicate;
    private final ConcurrentHashMap<Path, Object> pathLocks = new ConcurrentHashMap<>();
    private final Map<Path, LiveBinding> liveBindings =
            java.util.Collections.synchronizedMap(new HashMap<>());
    private final Map<PlayerEngineController, Path> controllerPaths =
            java.util.Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<ActionKey, ActionRecord> actionResults = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75F, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<ActionKey, ActionRecord> eldest) {
                    return size() > 256;
                }
            });
    private final Set<MigrationNoticeKey> claimedMigrationNotices = ConcurrentHashMap.newKeySet();
    /** Is autonomy on for this owner and character? While it is, the saved state is not changed. */
    private final BiPredicate<UUID, CompanionCharacterId> autonomyOn;
    private volatile boolean closed;

    CompanionDefaultStateService(Path worldRoot) {
        this(worldRoot, (ownerUuid, characterId) -> false);
    }

    /** Public for the body and lock self-tests; the game gets its instance from the registry. */
    public CompanionDefaultStateService(Path worldRoot, BiPredicate<UUID, CompanionCharacterId> autonomyOn) {
        this(new CompanionDefaultStateStore(worldRoot),
                CompanionDefaultStateService::sampleLiveAnchor,
                CompanionDefaultStateService::isServerThread,
                autonomyOn);
    }

    /** Package-visible deterministic seam: promotion, canonical capture, and thread ownership are injectable. */
    CompanionDefaultStateService(Path worldRoot,
                                 CompanionDefaultStateStore.PromotionStrategy promotionStrategy,
                                 CanonicalAnchorSampler anchorSampler,
                                 Predicate<PlayerEngineController> serverThreadPredicate) {
        this(worldRoot, promotionStrategy, anchorSampler, serverThreadPredicate, (ownerUuid, characterId) -> false);
    }

    /** As above, with the autonomy question injectable too. */
    CompanionDefaultStateService(Path worldRoot,
                                 CompanionDefaultStateStore.PromotionStrategy promotionStrategy,
                                 CanonicalAnchorSampler anchorSampler,
                                 Predicate<PlayerEngineController> serverThreadPredicate,
                                 BiPredicate<UUID, CompanionCharacterId> autonomyOn) {
        this(new CompanionDefaultStateStore(worldRoot, promotionStrategy), anchorSampler, serverThreadPredicate,
                autonomyOn);
    }

    private CompanionDefaultStateService(CompanionDefaultStateStore store,
                                         CanonicalAnchorSampler anchorSampler,
                                         Predicate<PlayerEngineController> serverThreadPredicate,
                                         BiPredicate<UUID, CompanionCharacterId> autonomyOn) {
        this.autonomyOn = Objects.requireNonNull(autonomyOn, "autonomyOn");
        this.store = Objects.requireNonNull(store, "store");
        this.anchorSampler = Objects.requireNonNull(anchorSampler, "anchorSampler");
        this.serverThreadPredicate = Objects.requireNonNull(serverThreadPredicate, "serverThreadPredicate");
    }

    public CompanionDefaultStateView view(UUID ownerUuid, CompanionCharacterId characterId) {
        if (this.closed) return stoppedFallback();
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            if (this.closed) return stoppedFallback();
            LoadResult loaded = this.store.load(ownerUuid, characterId);
            return combineWithLive(path, loaded.view());
        }
    }

    public CompanionDefaultStateView loadOrMigrate(UUID ownerUuid, CompanionCharacterId characterId,
                                                    String legacyIdleCommand, String stableOwnerName) {
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            if (this.closed) return stoppedFallback();
            LoadResult loaded = this.store.loadOrMigrate(ownerUuid, characterId,
                    legacyIdleCommand, stableOwnerName);
            return combineWithLive(path, loaded.view());
        }
    }

    /**
     * Atomically claims one bounded migration notice per canonical behavior path and fixed reason.
     * Live and offline callers share this service-lifetime receipt.
     */
    public boolean claimMigrationNotice(UUID ownerUuid, CompanionCharacterId characterId,
                                        String reasonToken) {
        synchronized (this.claimedMigrationNotices) {
            if (this.closed || (!"MIGRATION_UNREPRESENTABLE".equals(reasonToken)
                    && !"MIGRATION_SAVE_FAILED".equals(reasonToken))) {
                return false;
            }
            Path path = this.store.behaviorPath(Objects.requireNonNull(ownerUuid, "ownerUuid"),
                    Objects.requireNonNull(characterId, "characterId"));
            return this.claimedMigrationNotices.add(new MigrationNoticeKey(path, reasonToken));
        }
    }

    /**
     * Binds the canonical live body and applies the exact persisted revision. A second body for the
     * same owner/character receives no authority.
     */
    public CompanionDefaultStateView bindController(UUID ownerUuid, CompanionCharacterId characterId,
                                                     String legacyIdleCommand, String stableOwnerName,
                                                     PlayerEngineController controller,
                                                     DefaultStateChain defaultStateChain) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(defaultStateChain, "defaultStateChain");
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            if (this.closed) return stoppedFallback();
            LiveBinding existing = this.liveBindings.get(path);
            if (existing != null
                    && differentControllerRemainsBound(existing.identity(), controller)) {
                CompanionDefaultStateView disk = this.store.load(ownerUuid, characterId).view();
                return new CompanionDefaultStateView(disk.desiredState(),
                        CompanionDefaultExecutionStatus.IDENTITY_CONFLICT,
                        disk.persistenceRevision(), Optional.of("IDENTITY_CONFLICT"),
                        disk.heroGuardView().map(view -> view.withActivity(
                                HeroGuardView.HeroGuardActivity.AUTHORITY_BLOCKED,
                                Optional.of("IDENTITY_CONFLICT"))));
            }
            if (existing != null) {
                return combineWithLive(path, this.store.load(ownerUuid, characterId).view());
            }
            LoadResult loaded = this.store.loadOrMigrate(ownerUuid, characterId,
                    legacyIdleCommand, stableOwnerName);
            defaultStateChain.bind(ownerUuid, loaded.policy());
            LiveBinding binding = new LiveBinding(ownerUuid, characterId, controller, defaultStateChain);
            this.liveBindings.put(path, binding);
            this.controllerPaths.put(controller, path);
            if (controller.mayAutomaticallyStartDefaultState()) {
                controller.getTaskRunner().enable();
            }
            if (loaded.policy().desiredState() == CompanionDefaultState.HERO
                    && loaded.policy().heroGuard().orElseThrow().anchorState()
                    == HeroGuardTether.AnchorState.PENDING) {
                resolvePendingUnderLock(binding, binding.currentTick(this));
            }
            return combineWithLive(path, this.store.load(ownerUuid, characterId).view());
        }
    }

    /**
     * Package-visible live-binding seam for deterministic service matrices. It exercises the same
     * canonical binding, pending-anchor reconciliation, transition, merge, and deletion paths as a
     * controller-backed binding without manufacturing a Minecraft entity graph in a self-test.
     */
    boolean bindProbeForSelfTest(UUID ownerUuid, CompanionCharacterId characterId, BindingProbe probe) {
        Objects.requireNonNull(probe, "probe");
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            if (this.closed) return false;
            LiveBinding existing = this.liveBindings.get(path);
            if (existing != null) {
                return !differentControllerRemainsBound(existing.identity(), probe.identity());
            }
            LoadResult loaded = this.store.loadOrMigrate(ownerUuid, characterId, "", "");
            LiveBinding binding = new LiveBinding(ownerUuid, characterId, probe);
            probe.apply(loaded.policy());
            this.liveBindings.put(path, binding);
            if (loaded.policy().desiredState() == CompanionDefaultState.HERO
                    && loaded.policy().heroGuard().orElseThrow().anchorState()
                    == HeroGuardTether.AnchorState.PENDING) {
                resolvePendingUnderLock(binding, binding.currentTick(this));
            }
            return true;
        }
    }

    /** Package-visible reconcile hook paired with {@link #bindProbeForSelfTest}. */
    void reconcileProbeForSelfTest(UUID ownerUuid, CompanionCharacterId characterId, long nowTick) {
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            if (binding == null || binding.probe() == null || !binding.reconcileDue
                    || nowTick < binding.nextReconcileTick) return;
            binding.reconcileDue = false;
            resolvePendingUnderLock(binding, nowTick);
        }
    }

    public void unbindController(PlayerEngineController controller) {
        if (controller == null) return;
        Path path;
        synchronized (this.liveBindings) {
            path = this.controllerPaths.get(controller);
        }
        if (path == null) return;
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            if (binding != null && binding.identity() == controller) {
                binding.detach();
                this.liveBindings.remove(path);
            }
            this.controllerPaths.remove(controller);
        }
    }

    /** Exact-body authority proof for receipt-authorized cross-mod callers. */
    public boolean isBoundController(UUID ownerUuid, CompanionCharacterId characterId,
                                     PlayerEngineController controller) {
        if (controller == null || this.closed) return false;
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            return binding != null && binding.identity() == controller
                    && binding.currentView().executionStatus()
                    != CompanionDefaultExecutionStatus.IDENTITY_CONFLICT;
        }
    }

    /**
     * The same question for a caller that asks every tick: from memory only, without the checks of the folder on disk
     * (about 2.5 ms on Windows). It is no authority proof; use {@link #isBoundController} for that.
     */
    public boolean isBoundInMemory(PlayerEngineController controller) {
        if (controller == null || this.closed) return false;
        Path path;
        synchronized (this.liveBindings) { path = this.controllerPaths.get(controller); }
        if (path == null) return false;
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            return binding != null && binding.identity() == controller
                    && binding.currentView().executionStatus()
                    != CompanionDefaultExecutionStatus.IDENTITY_CONFLICT;
        }
    }

    public CompanionDefaultStateTransitionResult transition(
            CompanionDefaultStateTransitionRequest request) {
        Objects.requireNonNull(request, "request");
        Path path = this.store.behaviorPath(request.ownerUuid(), request.characterId());
        synchronized (lockFor(path)) {
            ActionRecord priorAction = this.actionResults.get(new ActionKey(path, request.actionId()));
            if (priorAction != null) {
                return priorAction.sameRequest(request) ? priorAction.result()
                        : rejected(request, view(request.ownerUuid(), request.characterId()),
                                "DUPLICATE_ACTION_MISMATCH");
            }
            if (this.closed) return remember(request, rejected(request, stoppedFallback(), "SERVICE_CLOSED"));

            LiveBinding binding = this.liveBindings.get(path);
            if (binding != null && !binding.serverThread(this)) {
                return retryOnServerThread(request, binding.currentView());
            }

            if (this.autonomyOn.test(request.ownerUuid(), request.characterId())) {
                return remember(request, rejected(request, combineWithLive(path,
                        this.store.load(request.ownerUuid(), request.characterId()).view()),
                        "AUTONOMOUS_MODE_ON"));
            }

            LoadResult loaded = this.store.load(request.ownerUuid(), request.characterId());
            CompanionDefaultStatePolicy currentPolicy = loaded.policy();
            CompanionDefaultStateView current = combineWithLive(path, loaded.view());
            if (loaded.status() == LoadStatus.NEWER_SCHEMA) {
                return remember(request, rejected(request, current, "NEWER_SCHEMA"));
            }
            if (request.expectedRevision().isPresent()
                    && request.expectedRevision().getAsLong() != currentPolicy.persistenceRevision()) {
                CompanionDefaultStateTransitionResult stale = result(Outcome.STALE_REVISION, request,
                        currentPolicy.persistenceRevision(), currentPolicy.persistenceRevision(), current,
                        Optional.of("STALE_REVISION"));
                return remember(request, stale);
            }
            boolean unchanged = loaded.status() == LoadStatus.VALID
                    && currentPolicy.desiredState() == request.desiredState();
            if (unchanged && binding == null) {
                return remember(request, result(Outcome.UNCHANGED, request,
                        currentPolicy.persistenceRevision(), currentPolicy.persistenceRevision(), current,
                        current.controlledReasonToken()));
            }
            long priorRevision = currentPolicy.persistenceRevision();
            if (!unchanged && priorRevision == Long.MAX_VALUE) {
                CompanionDefaultStateTransitionResult exhausted = result(Outcome.REJECTED, request,
                        priorRevision, priorRevision, current, Optional.of("REVISION_EXHAUSTED"));
                return remember(request, exhausted);
            }
            long nextRevision = unchanged ? priorRevision : priorRevision + 1L;
            CompanionDefaultStatePolicy nextPolicy = currentPolicy;
            if (!unchanged) {
                Optional<HeroGuardTether> tether = Optional.empty();
                if (request.desiredState() == CompanionDefaultState.HERO && binding != null) {
                    CaptureResult capture = binding.capture(this);
                    if (capture.status() == CaptureStatus.RETRY_ON_SERVER_THREAD) {
                        return retryOnServerThread(request, current);
                    }
                    if (capture.status() == CaptureStatus.INVALID) {
                        return remember(request, result(Outcome.REJECTED, request, priorRevision, priorRevision,
                                current, Optional.of("HERO_ANCHOR_INVALID")));
                    }
                    tether = Optional.of(HeroGuardTether.resolved(capture.dimension(), capture.position()));
                } else if (request.desiredState() == CompanionDefaultState.HERO) {
                    tether = Optional.of(HeroGuardTether.pending());
                }
                nextPolicy = new CompanionDefaultStatePolicy(request.desiredState(), nextRevision, tether);
                CompanionDefaultStateStore.SaveResult saved = this.store.save(request.ownerUuid(),
                        request.characterId(), nextPolicy);
                if (!saved.saved()) {
                    if (binding != null) {
                        binding.reconcileReason = "SAVE_FAILED";
                        binding.reconcileDue = false;
                    }
                    CompanionDefaultStateView authoritative = combineWithLive(path, saved.view());
                    return remember(request, result(Outcome.REJECTED, request, priorRevision,
                            authoritative.persistenceRevision(), authoritative, Optional.of("SAVE_FAILED")));
                }
            }

            CompanionDefaultStateView applied;
            Outcome outcome;
            if (binding == null) {
                applied = nextPolicy.desiredState() == CompanionDefaultState.HERO
                        ? new CompanionDefaultStateView(request.desiredState(), CompanionDefaultExecutionStatus.APPLY_PENDING,
                        nextRevision, Optional.of("HERO_ANCHOR_PENDING"), nextPolicy.heroGuard().map(HeroGuardView::inactive))
                        : CompanionDefaultStateStore.viewForPolicy(nextPolicy);
                outcome = Outcome.SAVED_APPLY_PENDING;
            } else {
                try {
                    DefaultStateChain.PolicyApplyResult apply = binding.apply(nextPolicy);
                    if (apply == DefaultStateChain.PolicyApplyResult.APPLIED
                            || apply == DefaultStateChain.PolicyApplyResult.IDEMPOTENT) {
                        // Only an accepted fresh request resumes operator-stopped automation.
                        // Replays returned above and background reconciliation never enable it.
                        binding.resumeAutomation();
                    }
                    applied = binding.currentView();
                    outcome = apply == DefaultStateChain.PolicyApplyResult.APPLIED
                            && applied.executionStatus() == CompanionDefaultExecutionStatus.DEFERRED_FOREGROUND
                            ? Outcome.SAVED_DEFERRED
                            : apply == DefaultStateChain.PolicyApplyResult.APPLIED
                    && isAcceptedLiveStatus(applied.executionStatus())
                            ? Outcome.SAVED_ACTIVE : Outcome.SAVED_APPLY_PENDING;
                    boolean waitingForAnchor = nextPolicy.heroGuard()
                            .map(tether -> tether.anchorState() == HeroGuardTether.AnchorState.PENDING)
                            .orElse(false);
                    if (apply != DefaultStateChain.PolicyApplyResult.REJECTED_EQUAL_REVISION_CONFLICT
                            && !waitingForAnchor) {
                        binding.reconcileReason = null;
                        binding.reconcileDue = false;
                        binding.reconcileEventGate.observeHeroReason(null, binding.currentTick(this));
                    }
                } catch (RuntimeException applyFailure) {
                    Optional<HeroGuardView> failedHero = nextPolicy.heroGuard().map(heroTether ->
                            new HeroGuardView(heroTether, HeroGuardView.HeroGuardActivity.APPLY_FAILED,
                                    Optional.of("LIVE_APPLY_FAILED")));
                    applied = new CompanionDefaultStateView(request.desiredState(),
                            CompanionDefaultExecutionStatus.APPLY_FAILED, nextRevision,
                            Optional.of("LIVE_APPLY_FAILED"), failedHero);
                    outcome = Outcome.SAVED_APPLY_PENDING;
                    binding.reconcileReason = "LIVE_APPLY_FAILED";
                    binding.reconcileDue = true;
                    binding.nextReconcileTick = binding.currentTick(this) + 20L;
                }
            }
            return remember(request, result(unchanged ? Outcome.UNCHANGED : outcome, request, priorRevision, nextRevision,
                    applied, applied.controlledReasonToken()));
        }
    }

    /**
     * Receipt-authorized transition. Binding identity is verified under the same canonical path lock
     * held through persistence and live apply, so callers do not have a preflight/apply TOCTOU gap.
     */
    public CompanionDefaultStateTransitionResult transition(
            CompanionDefaultStateTransitionRequest request,
            PlayerEngineController expectedBoundController) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(expectedBoundController, "expectedBoundController");
        Path path = this.store.behaviorPath(request.ownerUuid(), request.characterId());
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            if (binding == null || binding.identity() != expectedBoundController) {
                return rejected(request, combineWithLive(path,
                        this.store.load(request.ownerUuid(), request.characterId()).view()),
                        "BINDING_MISMATCH");
            }
            return transition(request);
        }
    }

    /** Atomic offline transition: proves no live binding exists through CAS/save completion. */
    public CompanionDefaultStateTransitionResult transitionExpectingNoBinding(
            CompanionDefaultStateTransitionRequest request) {
        Objects.requireNonNull(request, "request");
        Path path = this.store.behaviorPath(request.ownerUuid(), request.characterId());
        synchronized (lockFor(path)) {
            if (this.liveBindings.containsKey(path)) {
                return rejected(request, combineWithLive(path,
                        this.store.load(request.ownerUuid(), request.characterId()).view()),
                        "BINDING_PRESENT");
            }
            return transition(request);
        }
    }

    /** Lock-safe behavior authority deletion for explicit character-data purge. */
    public boolean delete(UUID ownerUuid, CompanionCharacterId characterId) {
        Path path = this.store.behaviorPath(ownerUuid, characterId);
        synchronized (lockFor(path)) {
            if (this.closed) return false;
            LiveBinding binding = this.liveBindings.remove(path);
            if (binding != null) {
                binding.detach();
                if (binding.controller() != null) this.controllerPaths.remove(binding.controller());
            }
            try {
                return this.store.delete(ownerUuid, characterId);
            } catch (IOException failure) {
                return false;
            }
        }
    }

    /** Cheap flagged reconcile hook; callers invoke it on the owning server thread before the runner. */
    public void reconcileBoundController(PlayerEngineController controller, long nowTick) {
        if (controller == null || this.closed) return;
        Path path;
        synchronized (this.liveBindings) { path = this.controllerPaths.get(controller); }
        if (path == null) return;
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            if (binding == null || binding.identity() != controller || !binding.reconcileDue
                    || nowTick < binding.nextReconcileTick) return;
            binding.reconcileDue = false;
            resolvePendingUnderLock(binding, nowTick);
        }
    }

    /** The guard place where this body stands now; empty off the server thread or if the place is not valid. */
    public Optional<HeroGuardTether> captureGuardPlace(PlayerEngineController controller) {
        CaptureResult sampled = capture(controller);
        return sampled.status() == CaptureStatus.RESOLVED
                ? Optional.of(HeroGuardTether.resolved(sampled.dimension(), sampled.position()))
                : Optional.empty();
    }

    /** Autonomy went off: a saved guard place that waited for that is asked for again at the next reconcile. */
    public void requestPendingResolution(PlayerEngineController controller) {
        if (controller == null || this.closed) return;
        Path path;
        synchronized (this.liveBindings) { path = this.controllerPaths.get(controller); }
        if (path == null) return;
        synchronized (lockFor(path)) {
            LiveBinding binding = this.liveBindings.get(path);
            if (binding == null || binding.identity() != controller) return;
            boolean pending = binding.currentPolicy().heroGuard()
                    .map(tether -> tether.anchorState() == HeroGuardTether.AnchorState.PENDING)
                    .orElse(false);
            if (!pending) return;
            binding.reconcileDue = true;
            binding.nextReconcileTick = 0L;
        }
    }

    private void resolvePendingUnderLock(LiveBinding binding, long nowTick) {
        LoadResult loaded = this.store.load(binding.ownerUuid, binding.characterId);
        if (loaded.status() != LoadStatus.VALID) {
            return;
        }
        CompanionDefaultStatePolicy policy = loaded.policy();
        if (policy.desiredState() == CompanionDefaultState.HERO
                && policy.heroGuard().orElseThrow().anchorState() == HeroGuardTether.AnchorState.PENDING) {
            // Resolved after switching off, where the companion then stands: see requestPendingResolution.
            if (this.autonomyOn.test(binding.ownerUuid, binding.characterId)) return;
            CaptureResult capture = binding.capture(this);
            if (capture.status() == CaptureStatus.INVALID) {
                binding.reconcileDue = false;
                binding.reconcileReason = "HERO_ANCHOR_INVALID";
                reportReconcileReason(binding, nowTick);
                return;
            }
            if (capture.status() != CaptureStatus.RESOLVED) {
                binding.reconcileReason = "HERO_PENDING_SAVE_RETRY";
                reportReconcileReason(binding, nowTick);
                scheduleReconcile(binding, nowTick);
                return;
            }
            long prior = policy.persistenceRevision();
            if (prior == Long.MAX_VALUE) {
                binding.reconcileDue = false;
                binding.reconcileReason = "REVISION_EXHAUSTED";
                reportReconcileReason(binding, nowTick);
                return;
            }
            policy = CompanionDefaultStatePolicy.hero(prior + 1L,
                    HeroGuardTether.resolved(capture.dimension(), capture.position()));
            CompanionDefaultStateStore.SaveResult saved = this.store.save(binding.ownerUuid, binding.characterId, policy);
            if (!saved.saved()) {
                binding.reconcileReason = "HERO_PENDING_SAVE_RETRY";
                reportReconcileReason(binding, nowTick);
                scheduleReconcile(binding, nowTick);
                return;
            }
        }
        try {
            DefaultStateChain.PolicyApplyResult apply = binding.apply(policy);
            if (apply == DefaultStateChain.PolicyApplyResult.REJECTED_EQUAL_REVISION_CONFLICT) {
                binding.reconcileReason = "POLICY_REVISION_CONFLICT";
                scheduleReconcile(binding, nowTick);
            } else {
                binding.reconcileReason = null;
                binding.reconcileEventGate.observeHeroReason(null, nowTick);
            }
        } catch (RuntimeException failure) {
            binding.reconcileReason = "LIVE_APPLY_FAILED";
            scheduleReconcile(binding, nowTick);
        }
    }

    private static void reportReconcileReason(LiveBinding binding, long nowTick) {
        DefaultStateRuntimeEvent event = switch (binding.reconcileReason) {
            case "HERO_PENDING_SAVE_RETRY" -> DefaultStateRuntimeEvent.HERO_PENDING_SAVE_RETRY;
            case "HERO_ANCHOR_INVALID" -> DefaultStateRuntimeEvent.HERO_ANCHOR_INVALID;
            case "REVISION_EXHAUSTED" -> DefaultStateRuntimeEvent.REVISION_EXHAUSTED;
            default -> null;
        };
        if (event != null) {
            binding.reconcileEventGate.observeHeroReason(event, nowTick)
                    .ifPresent(binding::report);
        }
    }

    private static void scheduleReconcile(LiveBinding binding, long nowTick) {
        binding.reconcileDue = true;
        binding.nextReconcileTick = nowTick + 20L;
    }

    private CaptureResult capture(PlayerEngineController controller) {
        try {
            if (!this.serverThreadPredicate.test(controller)) return CaptureResult.retry();
            CaptureResult sampled = this.anchorSampler.sample(controller);
            if (sampled == null) return CaptureResult.invalid();
            if (sampled.status() == CaptureStatus.RESOLVED) {
                HeroGuardTether.resolved(sampled.dimension(), sampled.position());
            }
            return sampled;
        } catch (RuntimeException failure) {
            return CaptureResult.invalid();
        }
    }

    private static CaptureResult sampleLiveAnchor(PlayerEngineController controller) {
        if (controller == null || controller.getWorld() == null || controller.getPlayer() == null) {
            return CaptureResult.invalid();
        }
        ResourceKey<Level> dimension = controller.getWorld().dimension();
        Vec3 position = controller.getPlayer().position();
        String token = dimension.location().toString();
        if (token.length() > HeroGuardTether.MAX_DIMENSION_TOKEN_CHARS
                || ResourceLocation.tryParse(token) == null
                || position == null || !Double.isFinite(position.x) || !Double.isFinite(position.y)
                || !Double.isFinite(position.z)
                || Math.abs(position.x) > HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE
                || Math.abs(position.y) > HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE
                || Math.abs(position.z) > HeroGuardTether.MAX_ABS_ANCHOR_COORDINATE) {
            return CaptureResult.invalid();
        }
        return CaptureResult.resolved(token, new HeroGuardTether.AnchorPosition(position.x, position.y, position.z));
    }

    private static boolean isServerThread(PlayerEngineController controller) {
        if (controller == null || controller.getPlayer() == null) {
            return false;
        }
        MinecraftServer server = controller.getPlayer().getServer();
        return server != null && server.isSameThread();
    }

    private static long currentTick(PlayerEngineController controller) {
        return controller == null || controller.getWorld() == null ? 0L : controller.getWorld().getGameTime();
    }

    @Override
    public void close() {
        this.closed = true;
        LiveBinding[] bindings;
        synchronized (this.liveBindings) {
            bindings = this.liveBindings.values().toArray(LiveBinding[]::new);
        }
        for (LiveBinding binding : bindings) binding.detach();
        this.liveBindings.clear();
        this.controllerPaths.clear();
        this.actionResults.clear();
        synchronized (this.claimedMigrationNotices) {
            this.claimedMigrationNotices.clear();
        }
        this.pathLocks.clear();
    }

    public boolean isClosed() { return this.closed; }

    /** Pure identity rule: chain status never grants replacement; only explicit unbind removes authority. */
    static boolean differentControllerRemainsBound(Object existingController, Object candidateController) {
        return existingController != null && existingController != candidateController;
    }

    private Object lockFor(Path path) {
        return this.pathLocks.computeIfAbsent(path.toAbsolutePath().normalize(), ignored -> new Object());
    }

    private CompanionDefaultStateView combineWithLive(Path path, CompanionDefaultStateView disk) {
        LiveBinding binding = this.liveBindings.get(path);
        if (binding == null) return disk;
        CompanionDefaultStateView live = binding.currentView();
        CompanionDefaultStatePolicy diskPolicy = policyOf(disk);
        CompanionDefaultStatePolicy livePolicy = binding.currentPolicy();
        if (!diskPolicy.equals(livePolicy)) {
            boolean conflict = diskPolicy.persistenceRevision() == livePolicy.persistenceRevision();
            CompanionDefaultExecutionStatus status = conflict
                    ? CompanionDefaultExecutionStatus.APPLY_FAILED : CompanionDefaultExecutionStatus.APPLY_PENDING;
            String reason = conflict ? "POLICY_REVISION_CONFLICT" : "LIVE_APPLY_PENDING";
            Optional<HeroGuardView> hero = disk.heroGuardView().map(v -> v.withActivity(
                    conflict ? HeroGuardView.HeroGuardActivity.APPLY_FAILED
                            : HeroGuardView.HeroGuardActivity.APPLY_PENDING,
                    Optional.of(reason)));
            return new CompanionDefaultStateView(disk.desiredState(), status, disk.persistenceRevision(),
                    Optional.of(reason), hero);
        }
        Optional<HeroGuardView> hero = disk.heroGuardView();
        if (live.heroGuardView().isPresent()) hero = live.heroGuardView();
        if (binding.reconcileReason != null) {
            boolean failed = binding.reconcileReason.equals("HERO_ANCHOR_INVALID")
                    || binding.reconcileReason.equals("POLICY_REVISION_CONFLICT")
                    || binding.reconcileReason.equals("REVISION_EXHAUSTED")
                    || binding.reconcileReason.equals("SAVE_FAILED")
                    || binding.reconcileReason.equals("LIVE_APPLY_FAILED");
            CompanionDefaultExecutionStatus status = failed
                    ? CompanionDefaultExecutionStatus.APPLY_FAILED
                    : CompanionDefaultExecutionStatus.APPLY_PENDING;
            Optional<HeroGuardView> reconciledHero = hero.map(v -> {
                HeroGuardView.HeroGuardActivity activity;
                if (v.tether().anchorState() == HeroGuardTether.AnchorState.PENDING
                        && binding.reconcileReason.equals("HERO_PENDING_SAVE_RETRY")) {
                    activity = HeroGuardView.HeroGuardActivity.PENDING_ANCHOR;
                } else {
                    activity = failed ? HeroGuardView.HeroGuardActivity.APPLY_FAILED
                            : HeroGuardView.HeroGuardActivity.APPLY_PENDING;
                }
                return v.withActivity(activity, Optional.of(binding.reconcileReason));
            });
            return new CompanionDefaultStateView(disk.desiredState(), status,
                    disk.persistenceRevision(), Optional.of(binding.reconcileReason), reconciledHero);
        }
        return new CompanionDefaultStateView(disk.desiredState(), live.executionStatus(),
                disk.persistenceRevision(), disk.controlledReasonToken().isPresent()
                ? disk.controlledReasonToken() : live.controlledReasonToken(), hero);
    }

    private static CompanionDefaultStatePolicy policyOf(CompanionDefaultStateView view) {
        return new CompanionDefaultStatePolicy(view.desiredState(), view.persistenceRevision(),
                view.heroGuardView().map(HeroGuardView::tether));
    }

    private static boolean isAcceptedLiveStatus(CompanionDefaultExecutionStatus status) {
        return status == CompanionDefaultExecutionStatus.ACTIVE_IDLE
                || status == CompanionDefaultExecutionStatus.ACTIVE_HERO
                || status == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER
                || status == CompanionDefaultExecutionStatus.WAITING_FOR_OWNER
                || status == CompanionDefaultExecutionStatus.PREEMPTED_SAFETY;
    }

    private CompanionDefaultStateTransitionResult remember(
            CompanionDefaultStateTransitionRequest request,
            CompanionDefaultStateTransitionResult result) {
        Path path = this.store.behaviorPath(request.ownerUuid(), request.characterId());
        this.actionResults.put(new ActionKey(path, request.actionId()), new ActionRecord(request, result));
        return result;
    }

    private static CompanionDefaultStateTransitionResult rejected(
            CompanionDefaultStateTransitionRequest request, CompanionDefaultStateView current,
            String reasonToken) {
        return result(Outcome.REJECTED, request, current.persistenceRevision(),
                current.persistenceRevision(), current, Optional.of(reasonToken));
    }

    private static CompanionDefaultStateTransitionResult retryOnServerThread(
            CompanionDefaultStateTransitionRequest request, CompanionDefaultStateView current) {
        // The existing REJECTED outcome is truthful here: no commit occurred; the bounded
        // WRONG_THREAD_RETRY_REQUIRED reason carries the retry classification without expanding
        // the shared result enum consumed by Player2NPC.
        return result(Outcome.REJECTED, request, current.persistenceRevision(),
                current.persistenceRevision(), current, Optional.of("WRONG_THREAD_RETRY_REQUIRED"));
    }

    private static CompanionDefaultStateTransitionResult result(
            Outcome outcome, CompanionDefaultStateTransitionRequest request,
            long priorRevision, long newRevision, CompanionDefaultStateView current,
            Optional<String> reason) {
        return new CompanionDefaultStateTransitionResult(outcome, request.actionId(), priorRevision,
                newRevision, current.desiredState(), current.executionStatus(), reason, current);
    }

    private static CompanionDefaultStateView stoppedFallback() {
        return new CompanionDefaultStateView(CompanionDefaultState.IDLE,
                CompanionDefaultExecutionStatus.STOPPED, 0L, Optional.of("SERVICE_CLOSED"));
    }

    private static final class LiveBinding {
        private final UUID ownerUuid;
        private final CompanionCharacterId characterId;
        private final PlayerEngineController controller;
        private final DefaultStateChain chain;
        private final BindingProbe probe;
        private boolean reconcileDue;
        private long nextReconcileTick;
        private String reconcileReason;
        private final DefaultStateRuntimeEventGate reconcileEventGate = new DefaultStateRuntimeEventGate();

        private LiveBinding(UUID ownerUuid, CompanionCharacterId characterId,
                            PlayerEngineController controller, DefaultStateChain chain) {
            this.ownerUuid = ownerUuid;
            this.characterId = characterId;
            this.controller = controller;
            this.chain = chain;
            this.probe = null;
        }

        private LiveBinding(UUID ownerUuid, CompanionCharacterId characterId, BindingProbe probe) {
            this.ownerUuid = ownerUuid;
            this.characterId = characterId;
            this.controller = null;
            this.chain = null;
            this.probe = Objects.requireNonNull(probe, "probe");
        }

        PlayerEngineController controller() { return this.controller; }
        BindingProbe probe() { return this.probe; }
        Object identity() { return this.probe == null ? this.controller : this.probe.identity(); }
        boolean serverThread(CompanionDefaultStateService service) {
            return this.probe == null ? service.serverThreadPredicate.test(this.controller) : this.probe.serverThread();
        }
        long currentTick(CompanionDefaultStateService service) {
            return this.probe == null ? service.currentTick(this.controller) : this.probe.currentTick();
        }
        CaptureResult capture(CompanionDefaultStateService service) {
            return this.probe == null ? service.capture(this.controller) : this.probe.capture();
        }
        CompanionDefaultStateView currentView() {
            return this.probe == null ? this.chain.currentView() : this.probe.currentView();
        }
        CompanionDefaultStatePolicy currentPolicy() {
            return this.probe == null ? this.chain.currentPolicy() : this.probe.currentPolicy();
        }
        DefaultStateChain.PolicyApplyResult apply(CompanionDefaultStatePolicy policy) {
            return this.probe == null ? this.chain.applyPersistedPolicy(policy) : this.probe.apply(policy);
        }
        void resumeAutomation() {
            if (this.probe == null) this.controller.getTaskRunner().enable();
            else this.probe.resumeAutomation();
        }
        void detach() {
            if (this.probe == null) this.chain.detach();
            else this.probe.detach();
        }
        void report(DefaultStateRuntimeEvent event) {
            if (this.probe == null) this.controller.reportDefaultStateRuntimeEvent(event);
            else this.probe.report(event);
        }
    }

    /** Narrow live-body contract used only to drive the production service path in self-tests. */
    interface BindingProbe {
        Object identity();
        boolean serverThread();
        long currentTick();
        CaptureResult capture();
        CompanionDefaultStateView currentView();
        CompanionDefaultStatePolicy currentPolicy();
        DefaultStateChain.PolicyApplyResult apply(CompanionDefaultStatePolicy policy);
        default void resumeAutomation() { }
        void detach();
        void report(DefaultStateRuntimeEvent event);
    }

    enum CaptureStatus { RESOLVED, RETRY_ON_SERVER_THREAD, INVALID }
    @FunctionalInterface
    interface CanonicalAnchorSampler {
        CaptureResult sample(PlayerEngineController controller);
    }

    record CaptureResult(CaptureStatus status, String dimension,
                         HeroGuardTether.AnchorPosition position) {
        CaptureResult {
            status = Objects.requireNonNull(status, "status");
            if (status == CaptureStatus.RESOLVED) {
                Objects.requireNonNull(dimension, "dimension");
                Objects.requireNonNull(position, "position");
            }
        }

        static CaptureResult resolved(String dimension, HeroGuardTether.AnchorPosition position) {
            return new CaptureResult(CaptureStatus.RESOLVED, dimension, position);
        }
        static CaptureResult retry() { return new CaptureResult(CaptureStatus.RETRY_ON_SERVER_THREAD, null, null); }
        static CaptureResult invalid() { return new CaptureResult(CaptureStatus.INVALID, null, null); }
    }

    /** Action IDs deduplicate within one canonical behavior authority, never across characters. */
    private record ActionKey(Path behaviorPath, UUID actionId) {}

    private record MigrationNoticeKey(Path behaviorPath, String reasonToken) {}

    private record ActionRecord(CompanionDefaultStateTransitionRequest request,
                                CompanionDefaultStateTransitionResult result) {
        boolean sameRequest(CompanionDefaultStateTransitionRequest candidate) {
            return this.request.equals(candidate);
        }
    }
}
