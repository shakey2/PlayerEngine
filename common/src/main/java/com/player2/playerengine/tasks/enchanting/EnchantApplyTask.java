package com.player2.playerengine.tasks.enchanting;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.enchanting.EnchantingKernel;
import com.player2.playerengine.enchanting.EnchantingOfferRow;
import com.player2.playerengine.enchanting.session.EnchantingOfferManager;
import com.player2.playerengine.enchanting.session.EnchantingOutcome;
import com.player2.playerengine.enchanting.session.PendingEnchantOffer;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import com.player2.playerengine.util.helpers.LookHelper;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/**
 * Physical claim/apply root.  It binds the claimed offer to the same table,
 * item, seed, proof, callback, and cumulative deadline and calls only the
 * neutral PlayerEngine -> Player2NPC commit port.
 */
public final class EnchantApplyTask extends Task implements TransientlyResumableTask {
    private enum Stage { APPROACHING, APPLYING, COMPLETE, FAILED }

    private final EnchantingOfferManager manager;
    private final EnchantingOfferManager.Claim claim;
    private final EnchantingTableLocator locator = new EnchantingTableLocator();
    private final UUID rootId = UUID.randomUUID();
    private final int row;
    private final PendingEnchantOffer offer;
    private Stage stage = Stage.APPROACHING;
    private EnchantingTableLocator.Attempt attempt;
    private boolean resumePending;
    private boolean commitInvoked;
    private boolean terminal;
    private boolean applyLeaseStarted;
    /** Bounded task-local presentation degradation carried into commit outcome. */
    private boolean applyPresentationDegraded;
    private long applyDeadlineTick;

    public EnchantApplyTask(EnchantingOfferManager manager, EnchantingOfferManager.Claim claim) {
        this.manager = Objects.requireNonNull(manager, "manager");
        this.claim = Objects.requireNonNull(claim, "claim");
        if (!claim.accepted()) throw new IllegalArgumentException("apply task needs an accepted claim");
        this.offer = claim.offer();
        this.row = claim.oneBasedRow();
        this.applyDeadlineTick = offer.applyDeadlineTick();
    }

    public UUID rootId() { return rootId; }
    public String token() { return offer.token(); }
    public int row() { return row; }
    public long deadlineTick() { return applyDeadlineTick; }
    public boolean commitInvoked() { return commitInvoked; }

    @Override
    protected void onStart() {
        if (!manager.markApplying(offer) || applyDeadlineTick < 0L) {
            fail(EnchantingOutcome.Kind.OFFER_INVALID, 0, row);
            return;
        }
        if (!restoreFrozenTargetSelection(
                controller == null ? null : controller.getInventory(),
                offer.targetSlot(), offer.targetStack())) {
            fail(EnchantingOutcome.Kind.OFFER_INVALID, 0, row);
            return;
        }
        if (resumePending && !resumeFromTransientPreemption()) {
            fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
            return;
        }
        if (resumePending) {
            resumePending = false;
            setDebugState("resumed");
        } else {
            setDebugState("approaching");
        }
    }

    /** Revalidates the frozen apply authority when the same task root resumes. */
    private boolean resumeFromTransientPreemption() {
        return controller != null && controller.getWorld() != null && controller.getEntity() != null
                && frozenAuthorityStillValid(controller);
    }

    @Override
    protected Task onTick() {
        if (stage == Stage.COMPLETE || stage == Stage.FAILED) return null;
        PlayerEngineController controller = this.controller;
        if (controller == null || controller.getWorld() == null || controller.getEntity() == null) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, 0, row);
            return null;
        }
        final long now;
        try {
            now = claim.admission().clock().getAsLong();
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, 0, row);
            return null;
        }
        if (now >= applyDeadlineTick) {
            terminalFailure(EnchantingOutcome.Kind.CANCELLED, 0, row);
            return null;
        }
        if (!restoreFrozenTargetSelection(
                controller.getInventory(), offer.targetSlot(), offer.targetStack())) {
            fail(EnchantingOutcome.Kind.OFFER_INVALID, 0, row);
            return null;
        }
        if (stage == Stage.APPROACHING) {
            if (!frozenAuthorityStillValid(controller)) {
                fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
                return null;
            }
            BlockPos anchorBlock = BlockPos.containing(offer.interactionAnchor());
            if (atFrozenAnchor(controller) && locator.isReached(controller, offer.tablePosition())) {
                try {
                    if (getSub() != null && !getSub().stopped()) getSub().stop(this);
                    LookHelper.lookAt(controller, offer.tablePosition());
                } catch (RuntimeException failure) {
                    fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
                    return null;
                }
                if (!commitPostureStillValid(controller)) {
                    fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
                    return null;
                }
                try {
                    claim.admission().applyPort().startApplyLease(controller, offer);
                    applyLeaseStarted = true;
                } catch (RuntimeException leaseFailure) {
                    fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
                    return null;
                }
                stage = Stage.APPLYING;
                setDebugState("applying row " + row);
                return null;
            }
            if (attempt == null) attempt = new EnchantingTableLocator.Attempt(anchorBlock, now, 1);
            if (locator.stalled(now, attempt)) {
                fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
                return null;
            }
            if (getSub() == null || getSub().stopped()) {
                return new GetToBlockTask(anchorBlock);
            }
            return getSub();
        }

        applyOnce(controller);
        return null;
    }

    private void applyOnce(PlayerEngineController controller) {
        if (terminal || stage != Stage.APPLYING) return;
        if (!commitPostureStillValid(controller)) {
            fail(EnchantingOutcome.Kind.TABLE_CHANGED, 0, row);
            return;
        }
        EnchantingOfferRow selected = offer.offer().row(row);
        final CompanionEnchantingSnapshot snapshot;
        try {
            snapshot = claim.admission().statePort().snapshot();
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, selected.displayedMinimum(), row);
            return;
        }
        if (snapshot == null
                || snapshot.availability() != CompanionEnchantingSnapshot.Availability.AVAILABLE
                || !offer.offer().stateGeneration().equals(snapshot.stateGeneration())
                || !offer.offer().dimension().equals(controller.getWorld().dimension())) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, selected.displayedMinimum(), row);
            return;
        }
        if (!offer.offer().matchesEnchantmentSeed(snapshot.enchantmentSeed())) {
            fail(EnchantingOutcome.Kind.OFFER_INVALID, selected.displayedMinimum(), row);
            return;
        }
        int requiredLevel = Math.max(selected.displayedMinimum(), selected.charge());
        if (snapshot.experienceLevel() < requiredLevel) {
            fail(EnchantingOutcome.Kind.INSUFFICIENT_LEVEL, requiredLevel, row);
            return;
        }
        final List<ItemStack> inventory;
        try {
            inventory = inventorySnapshot(controller);
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, requiredLevel, row);
            return;
        }
        ItemStack liveTarget = offer.targetSlot() < inventory.size()
                ? inventory.get(offer.targetSlot()) : ItemStack.EMPTY;
        if (!EnchantingKernel.matchesOfferTarget(offer.targetStack(), liveTarget)) {
            fail(EnchantingOutcome.Kind.OFFER_INVALID, requiredLevel, row);
            return;
        }
        UUID transactionId = UUID.randomUUID();
        final CompanionEnchantingCommitRequest request;
        try {
            request = new CompanionEnchantingCommitRequest(
                    offer.canonicalKey(), transactionId, offer.offerGeneration(), snapshot.stateGeneration(),
                    offer.offer().seed(), snapshot.revision(), selected.displayedMinimum(), selected.charge(),
                    offer.targetSlot(), liveTarget, offer.dimension(), offer.tablePosition(),
                    offer.offer().reloadGeneration(), offer.offer().contextFingerprint(), offer.offer().candidateDigest(),
                    selected.hiddenDigest(), detached -> {
                        try {
                            return CompanionEnchantingCommitRequest.PreparationResult.ready(
                                    EnchantingKernel.recomputeForApply(
                                             claim.admission().platform(), controller.getWorld(), offer.offer(), row,
                                             detached));
                        } catch (RuntimeException failure) {
                            return CompanionEnchantingCommitRequest.PreparationResult.rejected(
                                    CompanionEnchantingCommitRequest.PreparationResult.Failure.INVALID_RESULT);
                        }
                    }, claim.admission().platform()::isEnchantingFuel);
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, requiredLevel, row);
            return;
        }
        commitInvoked = true;
        CompanionEnchantingCommitResult result;
        try {
            result = claim.admission().statePort().commit(request);
        } catch (RuntimeException failure) {
            // The port owns the PREPARED boundary. An exception after that boundary is recovery-only.
            terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
            return;
        }
        if (result == null) {
            terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
            return;
        }
        switch (result.outcome()) {
            case PRE_COMMIT_REJECTED -> {
                // An explicit pre-commit rejection proves the PREPARED boundary
                // was not crossed; allow the ordinary uncharged abort path.
                commitInvoked = false;
                fail(mapFailure(result.failureReason()), selected.displayedMinimum(), row);
            }
            case RECOVERY_PENDING -> {
                if (!manager.markPrepared(offer)) {
                    terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
                    return;
                }
                terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
            }
            case COMMITTED -> {
                if (!manager.markPrepared(offer)) {
                    terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
                    return;
                }
                completeCommitted(EnchantingOutcome.Kind.COMMITTED);
            }
            case COMMITTED_WITH_PRESENTATION_DEGRADATION -> {
                if (!manager.markPrepared(offer)) {
                    terminalFailure(EnchantingOutcome.Kind.RECOVERY_PENDING, row, row);
                    return;
                }
                completeCommitted(EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED);
            }
            default -> fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE, selected.displayedMinimum(), row);
        }
    }

    private EnchantingOutcome.Kind mapFailure(CompanionEnchantingCommitResult.FailureReason reason) {
        if (reason == null) return EnchantingOutcome.Kind.STATE_UNAVAILABLE;
        return switch (reason) {
            case INSUFFICIENT_LEVEL -> EnchantingOutcome.Kind.INSUFFICIENT_LEVEL;
            case INSUFFICIENT_FUEL -> EnchantingOutcome.Kind.INSUFFICIENT_FUEL;
            case NO_INVENTORY_CAPACITY -> EnchantingOutcome.Kind.NO_RESULT_SPACE;
            case TARGET_MISMATCH, STALE_PROOF -> EnchantingOutcome.Kind.OFFER_INVALID;
            case RECOVERY_REQUIRED -> EnchantingOutcome.Kind.RECOVERY_PENDING;
            case PLATFORM_REJECTED -> EnchantingOutcome.Kind.ITEM_REJECTED;
            case UNAVAILABLE, NONE -> EnchantingOutcome.Kind.STATE_UNAVAILABLE;
        };
    }

    private boolean frozenAuthorityStillValid(PlayerEngineController controller) {
        int targetSlot = offer.targetSlot();
        return offer.server() == controller.getWorld().getServer()
                && controller.getEntity().getUUID().equals(offer.bodyUuid())
                && com.player2.playerengine.enchanting.EnchantingReloadGeneration.isActive(
                offer.server(), offer.offer().reloadGeneration())
                && offer.dimension().equals(controller.getWorld().dimension())
                && ChunkReadiness.isReady(controller.getWorld(), offer.tablePosition())
                && controller.getWorld().getBlockState(offer.tablePosition())
                .is(net.minecraft.world.level.block.Blocks.ENCHANTING_TABLE)
                && targetSlot >= 0 && targetSlot < LivingEntityInventory.getHotbarSize()
                && targetSlot < controller.getInventory().getContainerSize()
                && EnchantingKernel.matchesOfferTarget(
                offer.targetStack(), controller.getInventory().getItem(targetSlot));
    }

    /**
     * Restores only the frozen hotbar selection.  It never searches for,
     * moves, or substitutes a matching stack.
     */
    static boolean restoreFrozenTargetSelection(
            LivingEntityInventory inventory, int targetSlot, ItemStack expectedStack) {
        if (inventory == null || expectedStack == null
                || targetSlot < 0 || targetSlot >= LivingEntityInventory.getHotbarSize()
                || targetSlot >= inventory.getContainerSize()
                || !EnchantingKernel.matchesOfferTarget(expectedStack, inventory.getItem(targetSlot))) {
            return false;
        }
        inventory.selectedSlot = targetSlot;
        return EnchantingKernel.matchesOfferTarget(expectedStack, inventory.getMainHandStack());
    }

    private boolean atFrozenAnchor(PlayerEngineController controller) {
        return controller.getEntity().blockPosition().equals(BlockPos.containing(offer.interactionAnchor()));
    }

    private boolean commitPostureStillValid(PlayerEngineController controller) {
        return frozenAuthorityStillValid(controller)
                && atFrozenAnchor(controller)
                && locator.isReached(controller, offer.tablePosition());
    }

    private static List<ItemStack> inventorySnapshot(PlayerEngineController controller) {
        int size = controller.getInventory().getContainerSize();
        List<ItemStack> snapshot = new ArrayList<>(size);
        for (int slot = 0; slot < size; slot++) snapshot.add(controller.getInventory().getItem(slot).copy());
        return List.copyOf(snapshot);
    }

    private void fail(EnchantingOutcome.Kind kind, int required, int charge) {
        terminalFailure(kind, required, charge);
    }

    private void terminalFailure(EnchantingOutcome.Kind kind, int required, int charge) {
        if (terminal) return;
        terminal = true;
        stage = Stage.FAILED;
        try {
            stopApplyResources();
        } finally {
            if (commitInvoked && kind != EnchantingOutcome.Kind.RECOVERY_PENDING
                    && kind != EnchantingOutcome.Kind.COMMITTED
                    && kind != EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED) {
                manager.markPrepared(offer);
                manager.complete(offer, EnchantingOutcome.Kind.RECOVERY_PENDING, row, charge);
            } else if (kind == EnchantingOutcome.Kind.RECOVERY_PENDING) {
                manager.markPrepared(offer);
                manager.complete(offer, kind, row, charge);
            } else {
                manager.abortApply(offer, kind, row, required, charge);
            }
        }
        setDebugState("terminal:" + kind.name());
    }

    private void completeCommitted(EnchantingOutcome.Kind kind) {
        try {
            stopApplyResources();
        } finally {
            try {
                EnchantingOutcome.Kind finalKind = kind == EnchantingOutcome.Kind.COMMITTED
                        && applyPresentationDegraded
                        ? EnchantingOutcome.Kind.COMMITTED_VISUAL_DEGRADED : kind;
                manager.complete(offer, finalKind, row, row);
            } finally {
                stage = Stage.COMPLETE;
                terminal = true;
            }
        }
    }

    @Override
    protected void onStop(Task interruptTask) {
        stopApplyResources();
        if (!terminal) terminalFailure(commitInvoked
                ? EnchantingOutcome.Kind.RECOVERY_PENDING : EnchantingOutcome.Kind.CANCELLED, 0, row);
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        Objects.requireNonNull(cause, "cause");
        if (terminal || stage == Stage.COMPLETE) return false;
        resumePending = true;
        stage = Stage.APPROACHING;
        attempt = null;
        stopApplyResources();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        resumePending = false;
        terminalFailure(commitInvoked ? EnchantingOutcome.Kind.RECOVERY_PENDING
                : EnchantingOutcome.Kind.CANCELLED, 0, row);
    }

    @Override
    public void afterChildrenStopped() {
        stopApplyResources();
    }

    private void stopApplyResources() {
        if (applyLeaseStarted) {
            boolean stopped = false;
            try {
                if (controller != null) {
                    stopped = claim.admission().applyPort().stopApplyLease(controller, offer);
                }
            } catch (RuntimeException failure) {
                applyPresentationDegraded = true;
            }
            if (!stopped) {
                applyPresentationDegraded = true;
            }
            applyLeaseStarted = false;
        }
        try {
            if (controller != null && controller.getBaritone() != null) {
                controller.getBaritone().getPathingBehavior().forceCancel();
            }
        } catch (RuntimeException failure) {
            applyPresentationDegraded = true;
        }
        try {
            if (controller != null && controller.getBaritone() != null) {
                controller.getBaritone().getInputOverrideHandler().clearAllKeys();
            }
        } catch (RuntimeException failure) {
            applyPresentationDegraded = true;
        }
    }

    @Override
    public boolean isFinished() { return stage == Stage.COMPLETE || stage == Stage.FAILED; }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof EnchantApplyTask task && rootId.equals(task.rootId);
    }

    @Override
    protected String toDebugString() {
        return "EnchantApply[" + rootId.toString().substring(0, 8) + ",row=" + row + "]";
    }
}
