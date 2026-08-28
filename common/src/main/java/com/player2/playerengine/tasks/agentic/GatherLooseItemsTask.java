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
import com.player2.playerengine.tasks.slot.EnsureFreeInventorySlotTask;
import com.player2.playerengine.util.helpers.ItemHelper;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/** Bounded nearby loose-item gather step for agentic C1 plans. */
public final class GatherLooseItemsTask extends Task implements DescribesProgress,
        TransientlyResumableTask,
        LiveTaskCheckpointSource<GatherLooseItemsRecoveryAdapter.Checkpoint>,
        RecoverableTaskInterruptSource {

    private enum Phase {
        SCANNING, MOVING_TO_DROP, FREEING_INVENTORY, SETTLING, DONE, PARTIAL, FAILED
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
        int remaining = countEligibleDrops();
        String target = currentTarget != null && !currentTarget.getItem().isEmpty()
                ? ItemHelper.stripItemName(currentTarget.getItem().getItem())
                : "none";
        return String.format(
                Locale.ROOT,
                "phase=%s gathered=%d skipped=%d remaining=%d target=%s",
                phase.name().toLowerCase(Locale.ROOT),
                gatheredItems,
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
        report("gathering loose " + describeFilter(), false);
    }

    @Override
    protected Task onTick() {
        if (finished) {
            return null;
        }
        if (pendingRecoverableInterrupt != null) {
            quiesceMovement();
            return null;
        }
        double elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0;
        if (elapsedSec >= params.timeoutSeconds()) {
            if (gatheredItems > 0) {
                finishRun(Phase.PARTIAL, "timeout after partial gather");
            } else {
                finishRun(Phase.FAILED, "timeout with drops still nearby");
            }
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
            finishRun(Phase.DONE, "reached maxItems");
            return null;
        }
        if (priorConfirmedStacks + confirmedStacks >= durableMaximumStacks
                || confirmedStacks >= params.maxStacks()) {
            finishRun(Phase.DONE, "reached maxStacks");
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
                if (gatheredItems == 0) {
                    finishRun(Phase.DONE, "no eligible drops nearby");
                } else {
                    finishRun(Phase.DONE, "gather complete");
                }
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
            clearCurrentTarget();
            quiesceMovement();
            finishRun(gatheredItems > 0 ? Phase.PARTIAL : Phase.DONE, "no reachable drops");
            return null;
        }
        refreshPickupCohort(physicalDrops);
        if (emitRecoveryPilotBoundary()) return null;
        List<ItemEntity> drops = eligibleDrops(physicalDrops);

        if (!hasFreeInventorySlot(this.controller)) {
            if (params.freeInventoryIfFull() && !triedFreeInventory) {
                this.phase = Phase.FREEING_INVENTORY;
                triedFreeInventory = true;
                updateRunProgress();
                report("inventory full; freeing a slot", false);
                return new EnsureFreeInventorySlotTask();
            }
            if (gatheredItems > 0) {
                finishRun(Phase.PARTIAL, "inventory full");
            } else {
                finishRun(Phase.FAILED, "inventory full");
            }
            return null;
        }
        triedFreeInventory = false;

        ItemEntity nearest = pickNearest(drops);
        if (nearest == null) {
            finishRun(gatheredItems > 0 ? Phase.PARTIAL : Phase.DONE, "no reachable drops");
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
            report("moving to " + ItemHelper.stripItemName(item) + " drop", false);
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
        // Only treat this as a fresh interruption if the task has not already reached a terminal
        // phase. finishRun(Phase.FAILED, ...) self-stops, which re-enters onStop; without this
        // guard that would recurse and overwrite the real failure reason with "interrupted".
        if (!finished && !isTerminalPhase()) {
            finishRun(Phase.FAILED, "interrupted");
        }
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        java.util.Objects.requireNonNull(cause, "cause");
        if (finished || isTerminalPhase()) return false;
        if (controller != null) detectGatheredFromInventory();
        resumeStartPending = true;
        quiesceMovement();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        resumeStartPending = false;
        if (!finished && !isTerminalPhase()) {
            finishRun(Phase.FAILED, "cancelled");
        }
        quiesceMovement();
    }

    @Override
    public void afterChildrenStopped() {
        // Child cleanup may land one final pickup. Observe it before discarding every transient
        // entity/path identity; the resumed root always performs a fresh bounded scan.
        if (controller != null && resumeStartPending) detectGatheredFromInventory();
        clearCurrentTarget();
        quiesceMovement();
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
        if (params.itemIdFilters().isEmpty()) {
            return true;
        }
        String name = ItemHelper.stripItemName(entity.getItem().getItem()).toLowerCase(Locale.ROOT);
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

    private static boolean hasFreeInventorySlot(PlayerEngineController mod) {
        var inv = mod.getBaritone().getEntityContext().inventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private void finishRun(Phase endPhase, String message) {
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
        this.controller.log("[Agentic] gather_loose_items: " + message + " (" + describeProgress() + ")");
        // Terminal player note (milestone -> bypasses the interval throttle). PARTIAL outcomes are
        // surfaced explicitly so a degraded gather is visible, not silently treated as a clean done.
        String prefix = switch (endPhase) {
            case PARTIAL -> "gather partial: ";
            case FAILED -> "gather failed: ";
            default -> "gathered " + gatheredItems + " item(s): ";
        };
        report(prefix + message, true);
        if (failure && !this.stopped()) {
            this.stop(this);
        }
    }

    private void updateRunProgress() {
        if (runState != null) {
            runState.setGatherProgress(describeProgress());
        }
        this.setDebugState(phase.name());
    }

    /** Human-readable summary of the gather filter for the start note. */
    private String describeFilter() {
        if (params.itemIdFilters().isEmpty()) {
            return "items nearby";
        }
        return String.join(", ", params.itemIdFilters());
    }

    /**
     * Player-facing progress note via the controller seam (WS1/WS2). Guarded by the run-state
     * terminal flag so a late callback cannot overwrite a failure line after the run has terminated.
     * Uses {@code this.controller} (the Task base-class field): this task has no AgenticExecutionContext.
     */
    private void report(String message, boolean milestone) {
        if (runState != null && runState.isTerminal()) {
            return;
        }
        this.controller.reportAgenticProgress(message, milestone);
    }

    @Override
    public java.util.Optional<RecoverableTaskInterruptSource.Signal> pendingRecoverableInterrupt() {
        return java.util.Optional.ofNullable(pendingRecoverableInterrupt);
    }
}
