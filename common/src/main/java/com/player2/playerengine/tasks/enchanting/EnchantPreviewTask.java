package com.player2.playerengine.tasks.enchanting;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.enchanting.EnchantingKernel;
import com.player2.playerengine.enchanting.EnchantingOffer;
import com.player2.playerengine.enchanting.session.EnchantingOfferManager;
import com.player2.playerengine.enchanting.session.EnchantingOutcome;
import com.player2.playerengine.enchanting.session.PendingEnchantOffer;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import com.player2.playerengine.util.helpers.LookHelper;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/**
 * Physical preview root.  It owns one cumulative deadline and reconstructs its
 * remaining scanner/approach work from live state after a transient scheduler
 * interruption; it never reselects after publication.
 */
public final class EnchantPreviewTask extends Task implements TransientlyResumableTask {
    private enum Stage { SCANNING, APPROACHING, COMPLETE, FAILED }

    private final EnchantingOfferManager manager;
    private final EnchantingOfferManager.PreviewContext context;
    private final EnchantingTableLocator locator = new EnchantingTableLocator();
    private final UUID rootId = UUID.randomUUID();
    private final Set<BlockPos> attempted = new HashSet<>();
    private Stage stage = Stage.SCANNING;
    private BlockPos frozenCandidate;
    private EnchantingTableLocator.Attempt attempt;
    private int scannerCursor;
    private int scannerVisits;
    private int candidateAttempts;
    private boolean swingSent;
    private boolean terminalCallback;
    private boolean resumePending;
    private boolean previewLeaseStarted;
    /** Bounded task-local presentation degradation carried into the frozen offer. */
    private boolean previewPresentationDegraded;

    public EnchantPreviewTask(
            EnchantingOfferManager manager,
            EnchantingOfferManager.PreviewContext context) {
        this.manager = java.util.Objects.requireNonNull(manager, "manager");
        this.context = java.util.Objects.requireNonNull(context, "context");
        this.scannerCursor = 0;
    }

    public UUID rootId() { return rootId; }
    public String token() { return context.token(); }
    public BlockPos frozenTable() { return frozenCandidate; }
    public long deadlineTick() { return context.admission().nowTick()
            + PendingEnchantOffer.PHYSICAL_TASK_DEADLINE_TICKS; }
    public int candidateAttempts() { return candidateAttempts; }
    public boolean swingSent() { return swingSent; }

    @Override
    protected void onStart() {
        if (resumePending) {
            resumePending = false;
            setDebugState("resumed");
        } else {
            setDebugState("scanning");
        }
    }

    @Override
    protected Task onTick() {
        if (stage == Stage.COMPLETE || stage == Stage.FAILED) return null;
        PlayerEngineController controller = this.controller;
        if (controller == null || controller.getWorld() == null || controller.getEntity() == null) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            return null;
        }
        long now = controller.getWorld().getGameTime();
        if (now >= deadlineTick()) {
            fail(EnchantingOutcome.Kind.NO_TABLE);
            return null;
        }
        if (stage == Stage.APPROACHING) {
            if (frozenCandidate == null) {
                fail(EnchantingOutcome.Kind.NO_TABLE);
                return null;
            }
            if (locator.isReached(controller, frozenCandidate)) {
                stopChildNonthrowing();
                freezeAndPublish();
                return null;
            }
            if (attempt != null && locator.stalled(now, attempt)) {
                stopChildNonthrowing();
                locator.recordFailure(controller.getBlockScanner(), frozenCandidate);
                attempted.add(frozenCandidate.immutable());
                frozenCandidate = null;
                attempt = null;
                stage = Stage.SCANNING;
                setDebugState("candidate stalled");
                return null;
            }
            if (getSub() == null || getSub().stopped()) {
                return locator.approachTask(frozenCandidate);
            }
            return getSub();
        }

        EnchantingTableLocator.CandidateRound round = locator.scanRound(
                controller.getBlockScanner(), controller.getWorld(),
                context.admission().dimension(), context.admission().origin(),
                scannerCursor, attempted);
        scannerCursor = round.nextCursor();
        scannerVisits += round.visited();
        Optional<BlockPos> next = locator.firstUnattempted(round, attempted);
        if (next.isEmpty()) {
            if (scannerVisits >= EnchantingTableLocator.SCANNER_CYCLE_BOUND
                    || (round.visited() == 0 && round.nextCursor() == scannerCursor)) {
                fail(EnchantingOutcome.Kind.NO_TABLE);
                return null;
            }
            return null;
        }
        frozenCandidate = next.get().immutable();
        if (candidateAttempts >= EnchantingTableLocator.MAX_CANDIDATE_ATTEMPTS) {
            fail(EnchantingOutcome.Kind.NO_TABLE);
            return null;
        }
        candidateAttempts++;
        attempt = new EnchantingTableLocator.Attempt(frozenCandidate, now, candidateAttempts);
        stage = Stage.APPROACHING;
        setDebugState("approaching " + frozenCandidate.toShortString());
        return locator.approachTask(frozenCandidate);
    }

    private void freezeAndPublish() {
        if (context.admission().server() == null || !EnchantingReloadGenerationBridge.active(context)) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            return;
        }
        int targetSlot = context.admission().targetSlot();
        ItemStack live = targetSlot < 0 || targetSlot >= this.controller.getInventory().getContainerSize()
                ? ItemStack.EMPTY : this.controller.getInventory().getItem(targetSlot);
        if (!ItemStack.matches(live, context.admission().targetStack())) {
            fail(EnchantingOutcome.Kind.NO_ITEM);
            return;
        }
        if (!controllerTableStillValid(frozenCandidate)) {
            fail(EnchantingOutcome.Kind.TABLE_CHANGED);
            return;
        }
        try {
            if (!previewLeaseStarted) {
                context.admission().previewPort().startPreviewLease(this.controller, frozenCandidate);
                previewLeaseStarted = true;
            }
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.DISPATCH_FAILED);
            return;
        }
        final CompanionEnchantingSnapshot snapshot;
        try {
            LookHelper.lookAt(this.controller, frozenCandidate);
            if (!swingSent) {
                this.controller.getEntity().swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                swingSent = true;
            }
            snapshot = context.admission().statePort().snapshot();
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            return;
        }
        CompanionEnchantingSnapshot admissionSnapshot = context.admission().snapshot();
        if (snapshot == null || admissionSnapshot == null
                || snapshot.availability() != CompanionEnchantingSnapshot.Availability.AVAILABLE
                || !admissionSnapshot.stateGeneration().equals(snapshot.stateGeneration())) {
            fail(EnchantingOutcome.Kind.STATE_UNAVAILABLE);
            return;
        }
        EnchantingOffer offer;
        try {
            offer = EnchantingKernel.preview(
                    context.admission().platform(), this.controller.getWorld(), frozenCandidate,
                    targetSlot, context.admission().targetStack(), snapshot.enchantmentSeed(),
                    context.offerGeneration(), snapshot.stateGeneration(), context.admission().reloadGeneration(),
                    snapshot.experienceLevel(), inventorySnapshot(this.controller),
                    context.admission().platform()::isEnchantingFuel);
        } catch (RuntimeException failure) {
            // This is a pre-PREPARED construction failure. The bounded terminal path never exposes the exception.
            fail(EnchantingOutcome.Kind.TABLE_CHANGED);
            return;
        }
        stopPreviewResources();
        boolean previewDegraded = previewPresentationDegraded;
        try {
            previewDegraded |= context.admission().previewPort()
                    .previewPresentationDegraded(this.controller, frozenCandidate);
        } catch (RuntimeException failure) {
            previewDegraded = true;
        }
        final EnchantingOfferManager.PublishResult published;
        try {
            published = manager.publish(
                    context, offer, this.controller.getEntity().position(),
                    this.controller.getEntity().getYRot(), this.controller.getEntity().getXRot(),
                    previewDegraded);
        } catch (RuntimeException failure) {
            fail(EnchantingOutcome.Kind.DISPATCH_FAILED);
            return;
        }
        if (!published.accepted()) {
            fail(published.outcome().kind());
            return;
        }
        stage = Stage.COMPLETE;
        terminalCallback = true;
        setDebugState("published");
    }

    private boolean controllerTableStillValid(BlockPos position) {
        return position != null && ChunkReadiness.isReady(this.controller.getWorld(), position)
                && this.controller.getWorld().getBlockState(position)
                .is(net.minecraft.world.level.block.Blocks.ENCHANTING_TABLE)
                && locator.isReached(this.controller, position);
    }

    private static java.util.List<ItemStack> inventorySnapshot(PlayerEngineController controller) {
        int size = controller.getInventory().getContainerSize();
        java.util.List<ItemStack> snapshot = new java.util.ArrayList<>(size);
        for (int slot = 0; slot < size; slot++) snapshot.add(controller.getInventory().getItem(slot).copy());
        return java.util.List.copyOf(snapshot);
    }

    private void fail(EnchantingOutcome.Kind kind) {
        if (stage == Stage.COMPLETE || stage == Stage.FAILED) return;
        stage = Stage.FAILED;
        terminalCallback = true;
        try {
            stopPreviewResources();
        } finally {
            manager.abandonPreview(context, kind);
        }
        setDebugState("failed:" + kind.name());
    }

    /** Releases task-local presentation and movement resources before any terminal callback. */
    private void stopPreviewResources() {
        if (previewLeaseStarted) {
            boolean stopped = false;
            try {
                if (this.controller != null && frozenCandidate != null) {
                    stopped = context.admission().previewPort()
                            .stopPreviewLease(this.controller, frozenCandidate);
                }
            } catch (RuntimeException failure) {
                previewPresentationDegraded = true;
            }
            if (!stopped) {
                previewPresentationDegraded = true;
            }
            previewLeaseStarted = false;
        }
        try {
            if (controller != null && controller.getBaritone() != null) {
                controller.getBaritone().getPathingBehavior().forceCancel();
            }
        } catch (RuntimeException failure) {
            previewPresentationDegraded = true;
        }
        try {
            if (controller != null && controller.getBaritone() != null) {
                controller.getBaritone().getInputOverrideHandler().clearAllKeys();
            }
        } catch (RuntimeException failure) {
            previewPresentationDegraded = true;
        }
    }

    private void stopChildNonthrowing() {
        try {
            if (getSub() != null && !getSub().stopped()) getSub().stop(this);
        } catch (RuntimeException ignored) {
            // Parent cleanup and the receipt terminal path remain authoritative.
        }
    }

    @Override
    protected void onStop(Task interruptTask) {
        stopPreviewResources();
        if (stage != Stage.COMPLETE && stage != Stage.FAILED) {
            fail(EnchantingOutcome.Kind.CANCELLED);
        }
    }

    @Override
    public boolean prepareForTransientResume(TaskSuspensionCause cause) {
        java.util.Objects.requireNonNull(cause, "cause");
        if (stage == Stage.COMPLETE || stage == Stage.FAILED || terminalCallback) return false;
        resumePending = true;
        stopPreviewResources();
        return true;
    }

    @Override
    public void onTransientResumeAbandoned() {
        resumePending = false;
        fail(EnchantingOutcome.Kind.CANCELLED);
    }

    @Override
    public void afterChildrenStopped() {
        // Child pathing is deliberately reconstructed from frozenCandidate on the next tick.
    }

    @Override
    public boolean isFinished() {
        return stage == Stage.COMPLETE || stage == Stage.FAILED;
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof EnchantPreviewTask task && rootId.equals(task.rootId);
    }

    @Override
    protected String toDebugString() {
        return "EnchantPreview[" + rootId.toString().substring(0, 8) + "]";
    }

    /** Small bridge keeps this task independent of the shared reload integration file. */
    private static final class EnchantingReloadGenerationBridge {
        private static boolean active(EnchantingOfferManager.PreviewContext context) {
            return com.player2.playerengine.enchanting.EnchantingReloadGeneration.isActive(
                    context.admission().server(), context.admission().reloadGeneration());
        }
    }
}
