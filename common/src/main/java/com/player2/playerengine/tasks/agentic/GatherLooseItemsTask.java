package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.resume.GatherLooseItemsRecoveryAdapter;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.minecraft.GatherRecoveryPilotBoundary;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointCapture;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskCheckpointSource;
import com.player2.playerengine.agentic.resume.minecraft.RecoverableTaskInterruptSource;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.tasks.crafting.DescribesProgress;
import com.player2.playerengine.tasks.movement.GetToEntityTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.util.helpers.ItemHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import com.player2.playerengine.util.slots.Slot;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/** Bounded nearby loose-item gather step for agentic C1 plans. */
public final class GatherLooseItemsTask extends Task implements DescribesProgress,
        TransientlyResumableTask,
        LiveTaskCheckpointSource<GatherLooseItemsRecoveryAdapter.Checkpoint>,
        RecoverableTaskInterruptSource {

    /** Well within the reach in which she picks things up. */
    private static final double MAKE_ROOM_WITHIN = 2.5;

    private enum Phase {
        SCANNING, MOVING_TO_DROP, SETTLING, DONE, PARTIAL, FAILED
    }

    /**
     * Ending lifecycle. RUNNING covers transient suspension (same root, no terminal report). STOPPING
     * means inputs are quiesced and children are being stopped; nothing is decided yet. FINALIZED means
     * the receipts were reconciled and one count/outcome/reason was frozen and reported, exactly once.
     */
    private enum Lifecycle {
        RUNNING, STOPPING, FINALIZED
    }

    /** Why a run ends. The final phase and reason come from the count reconciled after child cleanup. */
    enum EndCause {
        TIMEOUT(Phase.PARTIAL, "timeout after partial gather", Phase.FAILED, "timeout with drops still nearby"),
        INVENTORY_FULL(Phase.PARTIAL, "inventory full", Phase.FAILED, "inventory full"),
        NO_REACHABLE_DROPS(Phase.PARTIAL, "no reachable drops", Phase.DONE, "no reachable drops"),
        SETTLED(Phase.DONE, "gather complete", Phase.DONE, "no eligible drops nearby"),
        REACHED_MAX_ITEMS(Phase.DONE, "reached maxItems", Phase.DONE, "reached maxItems"),
        REACHED_MAX_STACKS(Phase.DONE, "reached maxStacks", Phase.DONE, "reached maxStacks"),
        INTERRUPTED(Phase.FAILED, "interrupted", Phase.FAILED, "interrupted"),
        CANCELLED(Phase.FAILED, "cancelled", Phase.FAILED, "cancelled");

        private final Phase withPickups;
        private final String withPickupsReason;
        private final Phase withoutPickups;
        private final String withoutPickupsReason;

        EndCause(Phase withPickups, String withPickupsReason, Phase withoutPickups, String withoutPickupsReason) {
            this.withPickups = withPickups;
            this.withPickupsReason = withPickupsReason;
            this.withoutPickups = withoutPickups;
            this.withoutPickupsReason = withoutPickupsReason;
        }
    }

    /** Public view of a frozen ending; NOT_FINISHED only when no ending was finalized. */
    public enum Ending {
        DONE, PARTIAL, FAILED, NOT_FINISHED
    }

    /**
     * The one count, outcome and reason both the player line and the AI feedback use. {@code countsVerified}
     * is false when the last receipt check could not run, so the counts are only those confirmed so far.
     * {@code playerLine} is null after an outside stop: whoever stopped the run tells the player.
     * {@code acquired} holds this attempt's receipts only. The line and the outcome count the whole step: a saved
     * plan that was paused goes on with a new task, which knows how much the earlier attempts confirmed.
     */
    public record EndingFacts(
            Ending ending, String reason, Component playerLine, Map<String, Integer> acquired, boolean countsVerified) {
    }

    private final GatherLooseItemsParams params;
    private final AgenticRunRegistry.AgenticRunState runState;
    private final int durableMaximumItems;
    private final int durableMaximumStacks;
    private final long priorConfirmedUnits;
    private final int priorConfirmedStacks;
    private final GatherRecoveryPilotBoundary recoveryPilotBoundary;
    private Vec3 origin;
    private Phase phase = Phase.SCANNING;
    private boolean finished;
    private int gatheredItems;
    private int skippedUnreachable;
    private long startMs;
    private long settleStartMs = -1;
    private GetToEntityTask pickupChild;
    private ItemEntity currentTarget;
    private final Set<Integer> blacklistedEntityIds = new HashSet<>();
    private int inventoryBaselineCount;
    private boolean triedFreeInventory;
    private Item currentTargetItem;
    private int currentTargetExpected;
    private int currentTargetRemainingBaseline;
    private int currentTargetInventoryBaseline;
    private boolean currentTargetStackConfirmed;
    private final Map<Integer, TrackedDrop> pickupCohort = new LinkedHashMap<>();
    private final Map<Item, Integer> cohortInventoryBaselines = new LinkedHashMap<>();
    private final Map<String, Integer> confirmedAcquired = new LinkedHashMap<>();
    private int confirmedStacks;
    private boolean resumeStartPending;
    private RecoverableTaskInterruptSource.Signal pendingRecoverableInterrupt;
    /** Offline-test seam: stands in for the live cohort/inventory observation (never set in production). */
    private Runnable pickupObserverOverride;
    private Lifecycle lifecycle = Lifecycle.RUNNING;
    private EndCause endCause;
    private EndingFacts terminalFacts;

    public GatherLooseItemsTask(GatherLooseItemsParams params, AgenticRunRegistry.AgenticRunState runState) {
        this(params, runState, params.maxItems(), params.maxStacks(), 0L, 0);
    }

    /** Recovered-root constructor preserving the original maxima and already-settled progress. */
    public GatherLooseItemsTask(
            GatherLooseItemsParams params,
            AgenticRunRegistry.AgenticRunState runState,
            int durableMaximumItems,
            int durableMaximumStacks,
            long priorConfirmedUnits,
            int priorConfirmedStacks) {
        this(params, runState, durableMaximumItems, durableMaximumStacks, priorConfirmedUnits,
                priorConfirmedStacks, null, RecoveryFaultInjector.NONE);
    }

    /** Pilot-only constructor enabling the typed scan/pickup recovery boundary for one attempt. */
    public GatherLooseItemsTask(
            GatherLooseItemsParams params,
            AgenticRunRegistry.AgenticRunState runState,
            int durableMaximumItems,
            int durableMaximumStacks,
            long priorConfirmedUnits,
            int priorConfirmedStacks,
            UUID recoveryAttemptId,
            RecoveryFaultInjector recoveryFaults) {
        this.params = params;
        this.runState = runState;
        if (durableMaximumItems < 1 || durableMaximumStacks < 1
                || priorConfirmedUnits < 0L || priorConfirmedUnits > durableMaximumItems
                || priorConfirmedStacks < 0 || priorConfirmedStacks > durableMaximumStacks) {
            throw new IllegalArgumentException("invalid recovered gather bounds");
        }
        this.durableMaximumItems = durableMaximumItems;
        this.durableMaximumStacks = durableMaximumStacks;
        this.priorConfirmedUnits = priorConfirmedUnits;
        this.priorConfirmedStacks = priorConfirmedStacks;
        java.util.Objects.requireNonNull(recoveryFaults, "recoveryFaults");
        if (recoveryAttemptId == null && recoveryFaults != RecoveryFaultInjector.NONE) {
            throw new IllegalArgumentException("gather recovery faults require an attempt id");
        }
        this.recoveryPilotBoundary = recoveryAttemptId == null
                ? null : new GatherRecoveryPilotBoundary(recoveryAttemptId, recoveryFaults);
    }

    /**
     * The facts of this run's ending, from this task's own pickup records (item id to units, zero never
     * recorded; never an inventory difference). Once the ending is finalized this is the frozen record the
     * player line was built from, so later observations cannot change it. Before that (a task that never
     * ended, e.g. never started) it is a provisional copy, marked unverified while an ending is in progress.
     */
    public EndingFacts endingFacts() {
        if (terminalFacts != null) return terminalFacts;
        boolean observed = reconcilePickupReceipts();
        return new EndingFacts(Ending.NOT_FINISHED, null, null,
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(confirmedAcquired)),
                observed && lifecycle == Lifecycle.RUNNING);
    }

    /** The ending for the model of a saved plan, as one bounded token. {@code pickedUp}: everything of this step, by item. */
    public String resultToken(Map<String, Long> pickedUp) {
        return GatherResultToken.of(endCause, confirmedUnitTotal(), pickedUp);
    }

    /**
     * Credits a pickup that landed since the last check, using the same corroborated cohort receipts as
     * the per-tick path (never a bare inventory difference). Idempotent: once the cohort baseline is
     * updated, a repeat call records nothing. A finalized run is frozen and observes nothing more.
     *
     * @return false when the check could not run (body/controller gone), so counts are only those so far
     */
    private boolean reconcilePickupReceipts() {
        if (lifecycle == Lifecycle.FINALIZED) return true;
        try {
            if (pickupObserverOverride != null) {
                pickupObserverOverride.run();
                return true;
            }
            if (pickupCohort.isEmpty()) return true;
            if (controller == null) return false;
            detectGatheredFromInventory();
            return true;
        } catch (RuntimeException unreachableInventory) {
            // Body or controller already gone (disconnect/despawn): keep the receipts confirmed so far.
            return false;
        }
    }

    /** Offline-test seam: replaces the live pickup observation, which needs a controller and world entities. */
    void overridePickupObserverForTest(Runnable observer) {
        this.pickupObserverOverride = observer;
    }

    /** Durable recovery state deliberately excludes transient entity/path/child identity. */
    public GatherLooseItemsRecoveryAdapter.Checkpoint durableRecoveryCheckpoint(
            UUID operationId, long hardDeadlineEpochMs, long remainingActiveTickBudget) {
        List<GatherLooseItemsRecoveryAdapter.AcquiredReceipt> receipts = confirmedAcquired.entrySet()
                .stream()
                .map(entry -> new GatherLooseItemsRecoveryAdapter.AcquiredReceipt(
                        entry.getKey(), entry.getValue()))
                .toList();
        return new GatherLooseItemsRecoveryAdapter.Checkpoint(
                GatherLooseItemsRecoveryAdapter.CHECKPOINT_VERSION,
                operationId,
                params.itemIdFilters(),
                Math.round(params.radius() * 1000.0),
                Math.round(params.settleSeconds() * 1000.0),
                Math.round(params.timeoutSeconds() * 1000.0),
                durableMaximumItems,
                durableMaximumStacks,
                params.freeInventoryIfFull(),
                phase.name().toLowerCase(Locale.ROOT),
                priorConfirmedUnits,
                priorConfirmedStacks + confirmedStacks,
                receipts,
                hardDeadlineEpochMs,
                remainingActiveTickBudget);
    }

    @Override
    public LiveTaskCheckpointCapture<GatherLooseItemsRecoveryAdapter.Checkpoint>
            captureLiveRecoveryCheckpoint(
                    UUID operationId,
                    long hardDeadlineEpochMs,
                    long remainingActiveTickBudget) {
        if (!resumeStartPending && !finished && !isTerminalPhase()) {
            return LiveTaskCheckpointCapture.failed("gather_not_quiesced");
        }
        return LiveTaskCheckpointCapture.captured(durableRecoveryCheckpoint(
                operationId, hardDeadlineEpochMs, remainingActiveTickBudget));
    }

    @Override
    public boolean isFinished() {
        return finished;
    }

    @Override
    public String describeProgress() {
        int remaining = controller == null ? 0 : countEligibleDrops();
        String target = currentTarget != null && !currentTarget.getItem().isEmpty()
                ? ItemHelper.stripItemName(currentTarget.getItem().getItem())
                : "none";
        return String.format(
                Locale.ROOT,
                "phase=%s gathered=%d skipped=%d remaining=%d target=%s",
                phase.name().toLowerCase(Locale.ROOT),
                confirmedUnitTotal(),
                skippedUnreachable,
                remaining,
                target);
    }

    @Override
    protected void onStart() {
        boolean resuming = resumeStartPending;
        resumeStartPending = false;
        if (!resuming) {
            this.origin = this.controller.getPlayer().position();
            this.startMs = System.currentTimeMillis();
        }
        this.inventoryBaselineCount = countInventoryItems(this.controller);
        this.phase = Phase.SCANNING;
        updateRunProgress();
        report(startLine(), false);
    }

    @Override
    protected Task onTick() {
        if (finished || lifecycle != Lifecycle.RUNNING) {
            return null;
        }
        if (pendingRecoverableInterrupt != null) {
            quiesceMovement();
            return null;
        }
        double elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0;
        if (elapsedSec >= params.timeoutSeconds()) {
            // Partial or failed is decided only after child cleanup and the last receipt check.
            endRun(EndCause.TIMEOUT);
            return null;
        }
        int beforeGathered = gatheredItems;
        detectGatheredFromInventory();
        if (gatheredItems > beforeGathered) {
            if (emitRecoveryPilotBoundary()) return null;
            clearCurrentTarget();
            updateRunProgress();
            return null;
        }
        if (confirmedUnitTotal() >= durableMaximumItems
                || currentAttemptConfirmedUnits() >= params.maxItems()) {
            endRun(EndCause.REACHED_MAX_ITEMS);
            return null;
        }
        if (priorConfirmedStacks + confirmedStacks >= durableMaximumStacks
                || confirmedStacks >= params.maxStacks()) {
            endRun(EndCause.REACHED_MAX_STACKS);
            return null;
        }

        List<ItemEntity> physicalDrops = matchingPhysicalDrops();
        if (physicalDrops.isEmpty()) {
            this.phase = Phase.SETTLING;
            if (settleStartMs < 0) {
                settleStartMs = System.currentTimeMillis();
            }
            double settleElapsed = (System.currentTimeMillis() - settleStartMs) / 1000.0;
            if (settleElapsed >= params.settleSeconds()) {
                endRun(EndCause.SETTLED);
                return null;
            }
            updateRunProgress();
            return null;
        }
        settleStartMs = -1;

        if (!pickupCohortFitsRecoveryBounds(
                physicalDrops.stream().mapToInt(entity ->
                        Math.max(1, entity.getItem().getCount())).toArray(),
                durableMaximumItems - confirmedUnitTotal(),
                params.maxItems() - currentAttemptConfirmedUnits(),
                durableMaximumStacks - priorConfirmedStacks - confirmedStacks,
                params.maxStacks() - confirmedStacks)) {
            endRun(EndCause.NO_REACHABLE_DROPS);
            return null;
        }
        refreshPickupCohort(physicalDrops);
        if (emitRecoveryPilotBoundary()) return null;
        List<ItemEntity> drops = eligibleDrops(physicalDrops);

        List<ItemEntity> fitting = drops.stream().filter(drop -> fitsInventory(drop.getItem())).toList();
        if (fitting.isEmpty() && !drops.isEmpty()) {
            Optional<Slot> junk = triedFreeInventory ? Optional.empty() : junkSlot();
            if (junk.isEmpty()) {
                endRun(EndCause.INVENTORY_FULL);
                return null;
            }
            // She makes room when she is there: on the way she would pick up again what she threw.
            if (drops.stream().anyMatch(drop -> drop.distanceTo(this.controller.getPlayer()) < MAKE_ROOM_WITHIN)) {
                report(text("freeing_slot"), false);
                throwAway(junk.get());
            }
            fitting = drops;
        } else {
            triedFreeInventory = false;
        }

        ItemEntity nearest = pickNearest(fitting);
        if (nearest == null) {
            endRun(EndCause.NO_REACHABLE_DROPS);
            return null;
        }

        if (pickupChild == null || currentTarget == null || currentTarget.getId() != nearest.getId()
                || pickupChild.stopped()) {
            currentTarget = nearest;
            Item item = nearest.getItem().getItem();
            int count = Math.max(1, nearest.getItem().getCount());
            int targetUnits = boundedPickupUnitsForRecovery(
                    count,
                    durableMaximumItems - confirmedUnitTotal(),
                    params.maxItems() - currentAttemptConfirmedUnits(),
                    durableMaximumStacks - priorConfirmedStacks - confirmedStacks,
                    params.maxStacks() - confirmedStacks);
            if (targetUnits != count) {
                // Vanilla pickup is entity-stack atomic unless inventory capacity happens to split it.
                // Never path into an oversized entity and then hide the excess by clamping receipts.
                clearCurrentTarget();
                updateRunProgress();
                return null;
            }
            currentTargetItem = item;
            currentTargetExpected = targetUnits;
            currentTargetRemainingBaseline = count;
            currentTargetInventoryBaseline = countInventoryItem(this.controller, item);
            currentTargetStackConfirmed = false;
            // Target this exact entity. PickupDroppedItemTask may retarget another same-item entity,
            // including an oversized stack that would violate the remaining durable allowance.
            pickupChild = new GetToEntityTask(nearest);
            this.phase = Phase.MOVING_TO_DROP;
            report(text("moving", ItemHelper.displayName(item)), false);
        }

        if (currentTarget.isRemoved() || currentTarget.getItem().isEmpty()) {
            // Disappearance alone is not acquisition evidence: the drop may have burned, despawned,
            // merged, or been taken by another actor. Only corroborated live deltas are durable.
            clearCurrentTarget();
            updateRunProgress();
            return null;
        }

        updateRunProgress();
        return pickupChild;
    }

    @Override
    protected void onStop(Task interruptTask) {
        // An outside stop (operator, replacement, disconnect): quiesce and record why, but decide nothing
        // yet. Task.stop() stops the children next and then calls afterChildrenStopped(), which reconciles
        // the last receipts and freezes the outcome. A finalized run (including the self-stop a FAILED
        // ending issues) is left alone, so the real failure reason is never overwritten.
        if (lifecycle == Lifecycle.RUNNING && !finished) {
            beginEnding(EndCause.INTERRUPTED);
        }
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        java.util.Objects.requireNonNull(cause, "cause");
        if (lifecycle != Lifecycle.RUNNING || finished || isTerminalPhase()) return false;
        reconcilePickupReceipts();
        resumeStartPending = true;
        quiesceMovement();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        resumeStartPending = false;
        // Task.stop() follows this with child cleanup and afterChildrenStopped(), which finalizes.
        if (lifecycle == Lifecycle.RUNNING && !finished) {
            beginEnding(EndCause.CANCELLED);
        }
        quiesceMovement();
    }

    @Override
    public void afterChildrenStopped() {
        if (lifecycle == Lifecycle.STOPPING) {
            // Outside stop: children are stopped now, so their cleanup has landed. Reconcile, then freeze.
            finalizeEnding(true, false);
            return;
        }
        // Transient suspension: the same root resumes later with a fresh bounded scan and reports nothing
        // terminal now. Child cleanup may still land one pickup, so observe it before discarding every
        // transient entity/path identity. A finalized run is frozen and observes nothing.
        reconcilePickupReceipts();
        clearCurrentTarget();
        quiesceMovement();
    }

    /**
     * Ending decided by this task's own tick. Stops inputs and the active child first (its cleanup may
     * land one last pickup), reconciles this task's own receipts, and only then freezes one outcome.
     */
    private void endRun(EndCause cause) {
        beginEnding(cause);
        boolean childrenQuiesced = false;
        try {
            Task child = getSub();
            if (child != null && !child.stopped()) {
                child.stop(this);
            }
            childrenQuiesced = true;
        } finally {
            finalizeEnding(childrenQuiesced, true);
        }
    }

    private void beginEnding(EndCause cause) {
        lifecycle = Lifecycle.STOPPING;
        endCause = cause;
        quiesceMovement();
        // Observation before child cleanup. Idempotent; it keeps these receipts if cleanup throws.
        reconcilePickupReceipts();
    }

    /**
     * Final receipt check, then one frozen count/outcome/reason, then the terminal report. Runs once:
     * every later hook sees FINALIZED and changes nothing.
     */
    private void finalizeEnding(boolean childrenQuiesced, boolean selfStopOnFailure) {
        if (lifecycle != Lifecycle.STOPPING) return;
        boolean countsVerified = reconcilePickupReceipts() && childrenQuiesced;
        lifecycle = Lifecycle.FINALIZED;
        clearCurrentTarget();
        quiesceMovement();
        boolean pickedUp = confirmedUnitTotal() > 0;
        finishRun(
                pickedUp ? endCause.withPickups : endCause.withoutPickups,
                pickedUp ? endCause.withPickupsReason : endCause.withoutPickupsReason,
                countsVerified,
                selfStopOnFailure);
    }

    private boolean isTerminalPhase() {
        return phase == Phase.DONE || phase == Phase.PARTIAL || phase == Phase.FAILED;
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof GatherLooseItemsTask task && task.params.equals(this.params);
    }

    @Override
    protected String toDebugString() {
        return "GatherLooseItems";
    }

    private List<ItemEntity> matchingPhysicalDrops() {
        return this.controller.getEntityTracker().getItemDropsWithin(
                origin,
                params.radius(),
                entity -> !entity.isRemoved()
                        && matchesFilter(entity));
    }

    private List<ItemEntity> eligibleDrops(List<ItemEntity> physicalDrops) {
        return physicalDrops.stream()
                .filter(entity -> !blacklistedEntityIds.contains(entity.getId())
                        && boundedPickupUnitsForRecovery(
                                Math.max(1, entity.getItem().getCount()),
                                durableMaximumItems - confirmedUnitTotal(),
                                params.maxItems() - currentAttemptConfirmedUnits(),
                                durableMaximumStacks - priorConfirmedStacks - confirmedStacks,
                                params.maxStacks() - confirmedStacks)
                                == Math.max(1, entity.getItem().getCount()))
                .toList();
    }

    private List<ItemEntity> eligibleDrops() {
        return eligibleDrops(matchingPhysicalDrops());
    }

    private int countEligibleDrops() {
        return eligibleDrops().size();
    }

    private boolean matchesFilter(ItemEntity entity) {
        return matchesFilter(entity.getItem().getItem());
    }

    private boolean matchesFilter(Item item) {
        if (params.itemIdFilters().isEmpty()) {
            return true;
        }
        String name = ItemHelper.stripItemName(item).toLowerCase(Locale.ROOT);
        for (String filter : params.itemIdFilters()) {
            if (name.contains(filter) || filter.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private ItemEntity pickNearest(List<ItemEntity> drops) {
        Vec3 pos = this.controller.getPlayer().position();
        return drops.stream()
                .filter(e -> this.controller.getEntityTracker().isEntityReachable(e))
                .min(Comparator.comparingDouble(e -> e.distanceToSqr(pos)))
                .orElseGet(() -> {
                    if (!drops.isEmpty()) {
                        ItemEntity blocked = drops.get(0);
                        blacklistedEntityIds.add(blocked.getId());
                        this.controller.getEntityTracker().requestEntityUnreachable(blocked);
                        skippedUnreachable++;
                    }
                    return null;
                });
    }

    private void detectGatheredFromInventory() {
        int now = countInventoryItems(this.controller);
        inventoryBaselineCount = now;
        if (pickupCohort.isEmpty()) return;

        Map<Item, Integer> priorEntityUnits = new LinkedHashMap<>();
        Map<Item, Integer> liveEntityUnits = new LinkedHashMap<>();
        Map<Item, List<TrackedDrop>> decreases = new LinkedHashMap<>();
        for (TrackedDrop tracked : pickupCohort.values()) {
            int liveRemaining = tracked.entity.isRemoved() || tracked.entity.getItem().isEmpty()
                    ? 0 : Math.max(0, tracked.entity.getItem().getCount());
            priorEntityUnits.merge(tracked.item, tracked.remaining, Math::addExact);
            liveEntityUnits.merge(tracked.item, liveRemaining, Math::addExact);
            if (liveRemaining < tracked.remaining) {
                decreases.computeIfAbsent(tracked.item, ignored -> new java.util.ArrayList<>())
                        .add(tracked);
            }
            tracked.liveRemaining = liveRemaining;
        }
        int recordedTotal = 0;
        for (Map.Entry<Item, Integer> entry : priorEntityUnits.entrySet()) {
            Item item = entry.getKey();
            int inventoryNow = countInventoryItem(this.controller, item);
            int inventoryBefore = cohortInventoryBaselines.getOrDefault(item, inventoryNow);
            int corroborated = corroboratedPickupUnits(
                    inventoryNow - inventoryBefore,
                    entry.getValue(), liveEntityUnits.getOrDefault(item, 0));
            for (TrackedDrop tracked : decreases.getOrDefault(item, List.of())) {
                if (corroborated <= 0) break;
                int entityDecrease = tracked.remaining - tracked.liveRemaining;
                int candidate = Math.min(entityDecrease, corroborated);
                int recorded = recordConfirmedAcquired(item, candidate);
                if (recorded > 0 && !tracked.stackConfirmed) {
                    confirmedStacks++;
                    tracked.stackConfirmed = true;
                }
                corroborated -= recorded;
                recordedTotal += recorded;
            }
            cohortInventoryBaselines.put(item, inventoryNow);
        }
        pickupCohort.values().forEach(tracked -> tracked.remaining = tracked.liveRemaining);
        gatheredItems = Math.addExact(gatheredItems, recordedTotal);
    }

    private void refreshPickupCohort(List<ItemEntity> physicalDrops) {
        for (ItemEntity entity : physicalDrops) {
            pickupCohort.computeIfAbsent(entity.getId(), ignored -> {
                Item item = entity.getItem().getItem();
                cohortInventoryBaselines.putIfAbsent(
                        item, countInventoryItem(this.controller, item));
                return new TrackedDrop(entity, item, Math.max(0, entity.getItem().getCount()));
            });
        }
    }

    private int recordConfirmedAcquired(Item item, int units) {
        int remaining = (int) Math.min(
                Math.max(0L, durableMaximumItems - confirmedUnitTotal()),
                Math.max(0L, params.maxItems() - currentAttemptConfirmedUnits()));
        int bounded = Math.min(units, remaining);
        if (bounded < 1) return 0;
        var id = BuiltInRegistries.ITEM.getKey(item);
        if (id == null) return 0;
        confirmedAcquired.merge(id.toString(), bounded, Math::addExact);
        return bounded;
    }

    /**
     * Offers the pilot hook once per physical task, and only after a real bounded scan or a
     * corroborated pickup has already been observed. Ordinary tasks have no attempt id and are inert.
     */
    private boolean emitRecoveryPilotBoundary() {
        if (recoveryPilotBoundary == null) return false;
        try {
            recoveryPilotBoundary.afterScanOrVerifiedPickup();
            return false;
        } catch (GatherRecoveryPilotBoundary.InjectedGatherBoundaryFault fault) {
            pendingRecoverableInterrupt = controlledRecoverySignal(fault);
            quiesceMovement();
            setDebugState("TEST_RECOVERABLE_INTERRUPT:" + fault.hook().name());
            return true;
        }
    }

    /** Closed conversion shared by the task catch boundary and deterministic pilot tests. */
    public static RecoverableTaskInterruptSource.Signal controlledRecoverySignal(
            GatherRecoveryPilotBoundary.InjectedGatherBoundaryFault fault) {
        java.util.Objects.requireNonNull(fault, "fault");
        return new RecoverableTaskInterruptSource.Signal(
                RecoverableTaskInterruptSource.TEST_RECOVERABLE_INTERRUPT,
                fault.attemptId(), fault.hook());
    }

    /**
     * Returns the exact entity-stack size that may be pursued without exceeding either durable or
     * per-replay item/stack bounds. Zero means the whole physical entity must be left alone.
     */
    public static int boundedPickupUnitsForRecovery(
            int entityStackUnits,
            long durableRemainingItems,
            long replayRemainingItems,
            int durableRemainingStacks,
            int replayRemainingStacks) {
        if (entityStackUnits < 1 || durableRemainingItems < 1L || replayRemainingItems < 1L
                || durableRemainingStacks < 1 || replayRemainingStacks < 1) {
            return 0;
        }
        long itemAllowance = Math.min(durableRemainingItems, replayRemainingItems);
        return entityStackUnits <= itemAllowance ? entityStackUnits : 0;
    }

    /** Entire matching physical cohort must fit because walking can collect adjacent entities. */
    public static boolean pickupCohortFitsRecoveryBounds(
            int[] entityStackUnits,
            long durableRemainingItems,
            long replayRemainingItems,
            int durableRemainingStacks,
            int replayRemainingStacks) {
        java.util.Objects.requireNonNull(entityStackUnits, "entityStackUnits");
        long units = 0L;
        for (int value : entityStackUnits) {
            if (value < 1) return false;
            units = Math.addExact(units, value);
        }
        long itemAllowance = Math.min(durableRemainingItems, replayRemainingItems);
        int stackAllowance = Math.min(durableRemainingStacks, replayRemainingStacks);
        return entityStackUnits.length > 0
                && units <= itemAllowance && entityStackUnits.length <= stackAllowance;
    }

    /** Inventory growth is credited only when the tracked physical cohort shrank by the same item. */
    public static int corroboratedPickupUnits(
            int inventoryIncrease, int priorEntityUnits, int liveEntityUnits) {
        if (inventoryIncrease <= 0 || priorEntityUnits < 0 || liveEntityUnits < 0) return 0;
        return Math.min(inventoryIncrease, Math.max(0, priorEntityUnits - liveEntityUnits));
    }

    /** Everything confirmed in this step, earlier attempts included. */
    private long confirmedUnitTotal() {
        long total = priorConfirmedUnits;
        for (int units : confirmedAcquired.values()) total = Math.addExact(total, units);
        return total;
    }

    private long currentAttemptConfirmedUnits() {
        long total = 0L;
        for (int units : confirmedAcquired.values()) total = Math.addExact(total, units);
        return total;
    }

    private void clearCurrentTarget() {
        pickupChild = null;
        currentTarget = null;
        currentTargetItem = null;
        currentTargetExpected = 0;
        currentTargetRemainingBaseline = 0;
        currentTargetInventoryBaseline = 0;
        currentTargetStackConfirmed = false;
        pickupCohort.clear();
        cohortInventoryBaselines.clear();
    }

    private static final class TrackedDrop {
        private final ItemEntity entity;
        private final Item item;
        private int remaining;
        private int liveRemaining;
        private boolean stackConfirmed;

        private TrackedDrop(ItemEntity entity, Item item, int remaining) {
            this.entity = entity;
            this.item = item;
            this.remaining = remaining;
            this.liveRemaining = remaining;
        }
    }

    private void quiesceMovement() {
        if (controller == null || controller.getBaritone() == null) return;
        controller.getBaritone().getPathingBehavior().forceCancel();
        controller.getBaritone().getInputOverrideHandler().clearAllKeys();
    }

    private static int countInventoryItems(PlayerEngineController mod) {
        int total = 0;
        var inv = mod.getBaritone().getEntityContext().inventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static int countInventoryItem(PlayerEngineController mod, Item item) {
        int total = 0;
        var inv = mod.getBaritone().getEntityContext().inventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem() == item) total += stack.getCount();
        }
        return total;
    }

    /** As a pickup does it: on a stack that has room, or in an empty slot. An empty armour slot takes nothing. */
    private boolean fitsInventory(ItemStack stack) {
        var inv = this.controller.getBaritone().getEntityContext().inventory();
        return inv.getOccupiedSlotWithRoomForStack(stack) >= 0 || inv.getEmptySlot() >= 0;
    }

    /**
     * The smallest pile that may go to make room. Only an item of the throwaway list, and none that she is here to pick
     * up. Without such a thing {@link StorageHelper#getGarbageSlot} takes anything that isn't protected, emeralds too.
     */
    private Optional<Slot> junkSlot() {
        if (!params.freeInventoryIfFull()) return Optional.empty();
        var main = this.controller.getBaritone().getEntityContext().inventory().main;
        return IntStream.range(0, main.size()).filter(slot -> isJunk(main.get(slot))).boxed()
                .min(Comparator.comparingInt(slot -> main.get(slot).getCount())).map(slot -> new Slot(main, slot));
    }

    private boolean isJunk(ItemStack stack) {
        return !stack.isEmpty() && this.controller.getModSettings().isThrowaway(stack.getItem())
                && ItemHelper.canThrowAwayStack(this.controller, stack) && !matchesFilter(stack.getItem());
    }

    /** In one go, so that nothing else can come into the slot or into her hand in between. */
    private void throwAway(Slot junk) {
        var slots = this.controller.getSlotHandler();
        triedFreeInventory = slots.getCursorStack().isEmpty(); // Else what she held is in the slot now.
        slots.clickSlot(junk, 0, ClickType.PICKUP);
        slots.clickSlot(Slot.UNDEFINED, 0, ClickType.PICKUP);
    }

    /** Only {@link #finalizeEnding} calls this, after the last receipt check. */
    private void finishRun(Phase endPhase, String message, boolean countsVerified, boolean selfStopOnFailure) {
        this.phase = endPhase;
        // Map the outcome to the correct tracked step state (see TaskStepExecutorAdapter):
        //  - DONE (clean) and PARTIAL (some items gathered) -> finished=true -> SUCCEEDED step,
        //    with a clear partial/degradation note kept in run state (part-c1-plan Workstream 5/7:
        //    a partial gather that made progress is an acceptable, visible outcome).
        //  - genuine FAILED (zero net progress) -> self-stop without finished so the chain takes
        //    the forced-stop path (stopped()==true while isFinished()==false) -> FAILED step.
        // Marking a FAILED outcome finished=true (the previous behavior) wrongly mapped to SUCCEEDED.
        boolean failure = endPhase == Phase.FAILED;
        this.finished = !failure;
        this.setDebugState(endPhase.name());
        if (runState != null) {
            runState.setGatherProgress(describeProgress() + " — " + message);
            if (endPhase == Phase.PARTIAL) {
                runState.setGatherDegraded(
                        AgenticRunRegistry.DegradationLevel.PARTIAL, message);
            }
        }
        if (this.controller != null) {
            this.controller.log("[Agentic] gather_loose_items: " + message + " (" + describeProgress() + ")");
        }
        // Terminal player note (milestone -> bypasses the interval throttle). PARTIAL outcomes are
        // surfaced explicitly so a degraded gather is visible, not silently treated as a clean done.
        // Whoever stops a run from outside tells the player so. A line from here would be a second one, and wrong:
        // a run that was replaced or cancelled did not fail.
        boolean stoppedFromOutside = endCause == EndCause.INTERRUPTED || endCause == EndCause.CANCELLED;
        Component playerLine = stoppedFromOutside ? null : resultLine(endPhase, endCause, confirmedUnitTotal());
        // Freeze before reporting: the player line and the AI feedback read the same record.
        this.terminalFacts = new EndingFacts(
                Ending.valueOf(endPhase.name()), message, playerLine,
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(confirmedAcquired)), countsVerified);
        if (playerLine != null) {
            report(playerLine, true);
            if (!countsVerified && (runState == null || !runState.isTerminal()) && this.controller != null) {
                this.controller.reportAgenticProgress(Component.translatable("message.playerengine.gather.counts_unverified"), true);
            }
        }
        // An outside stop is already stopping this task; only an ending decided here self-stops.
        if (failure && selfStopOnFailure && !this.stopped()) {
            this.stop(this);
        }
    }

    private void updateRunProgress() {
        if (runState != null) {
            runState.setGatherProgress(describeProgress());
        }
        this.setDebugState(phase.name());
    }

    /** Names the items to look for, when the step names any. */
    private Component startLine() {
        if (params.itemIdFilters().isEmpty()) {
            return text("started");
        }
        MutableComponent names = Component.empty();
        for (String filter : params.itemIdFilters()) {
            ResourceLocation id = ResourceLocation.tryParse(filter);
            Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
            if (!names.getSiblings().isEmpty()) names.append(", ");
            // A filter can also be a part of a name, like "ore"; there is no translated name for that.
            names.append(item == null ? Component.literal(filter) : ItemHelper.displayName(item));
        }
        return text("started_items", names);
    }

    /** What the player reads at the end. The AI and the saved run keep the {@link EndCause}'s own English reason. */
    private static Component resultLine(Phase endPhase, EndCause cause, long pickedUp) {
        Component why = text("reason." + switch (cause) {
            case TIMEOUT -> "timeout";
            case INVENTORY_FULL -> "inventory_full";
            case NO_REACHABLE_DROPS -> "none_reachable";
            case SETTLED -> pickedUp > 0 ? "all_done" : "nothing_there";
            case REACHED_MAX_ITEMS, REACHED_MAX_STACKS -> "enough";
            case INTERRUPTED, CANCELLED -> "cancelled";
        });
        return switch (endPhase) {
            case PARTIAL -> text("partial", pickedUp, why);
            case FAILED -> text("failed", why);
            default -> text("done", pickedUp, why);
        };
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("message.playerengine.gather." + key, args);
    }

    /**
     * Player-facing progress note via the controller seam (WS1/WS2). Guarded by the run-state
     * terminal flag so a late callback cannot overwrite a failure line after the run has terminated.
     * Uses {@code this.controller} (the Task base-class field): this task has no AgenticExecutionContext.
     */
    private void report(Component message, boolean milestone) {
        if (runState != null && runState.isTerminal()) {
            return;
        }
        if (this.controller != null) {
            this.controller.reportAgenticProgress(message, milestone);
        }
    }

    @Override
    public java.util.Optional<RecoverableTaskInterruptSource.Signal> pendingRecoverableInterrupt() {
        return java.util.Optional.ofNullable(pendingRecoverableInterrupt);
    }
}
