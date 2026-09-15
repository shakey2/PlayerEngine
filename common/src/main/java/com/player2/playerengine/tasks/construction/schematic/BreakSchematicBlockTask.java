package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import com.player2.playerengine.tasks.farming.FarmRepairToolPlan;
import com.player2.playerengine.tasks.movement.ApproachNearBlockPosTask;
import com.player2.playerengine.util.slots.PlayerSlot;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Breaks one operation-owned block for repair or scaffold cleanup.  A changed foreign block is
 * never treated as a replacement target and is never broken by this task.
 */
public final class BreakSchematicBlockTask extends Task implements TrackedTaskOutcomeProvider {
    public static final int MAX_ATTEMPTS = 8;
    public static final int MAX_NO_PROGRESS_TICKS = 100;

    public enum ReceiptDisposition { PENDING, SETTLED, FOREIGN_DRIFT, INVALID }

    public record Receipt(
            UUID operationId,
            UUID attemptId,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            boolean worldApplied
    ) {
        public Receipt {
            operationId = Objects.requireNonNull(operationId, "operationId");
            attemptId = Objects.requireNonNull(attemptId, "attemptId");
            target = Objects.requireNonNull(target, "target").immutable();
            beforeFingerprint = bounded(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = bounded(afterFingerprint, "afterFingerprint");
        }

        private static String bounded(String value, String field) {
            Objects.requireNonNull(value, field);
            if (value.isBlank() || value.length() > 128) throw new IllegalArgumentException(field + " out of bounds");
            return value;
        }
    }

    private final BlockPos target;
    private final BlockState expected;
    private final Direction face;
    private final UUID operationId;
    private final Predicate<BlockState> ownedState;
    private final PlaceSchematicUnitTask.InteractionPolicy policy;
    private final SchematicFaultPoint.Injector faults;
    private final UUID requestedAttemptId;
    /** Non-null only for a frozen prestate clear; legacy owned-break callers retain old behavior. */
    private final FarmBreakToolRequirement toolRequirement;
    /** Rechecks exact frozen state/payload immediately before every left-click mutation. */
    private final BooleanSupplier preMutationGuard;
    private final String preMutationFailureReason;
    /** Full world-effect digests for a frozen prestate clear; legacy owned breaks leave these null. */
    private final String declaredBeforeFingerprint;
    private final String declaredAfterFingerprint;
    /** Exact compound closure and member index retained for the native pre/post-effect fence. */
    private final SchematicPrestateClearPlan.RemovalClosure reviewedRemovalClosure;
    private final int reviewedRemovalMemberIndex;

    private UUID attemptId;
    private String dimension;
    private int attempts;
    private final MiningProgressWatchdog progressWatchdog = new MiningProgressWatchdog();
    private boolean interactionIssued;
    private boolean breakStarted;
    private boolean startAttemptInFlight;
    /** Set only when the exact unchanged prestate proves that no world effect was applied. */
    private boolean effectNotApplied;
    private boolean terminal;
    private boolean successful;
    private String reason = "pending";
    private Receipt receipt;
    /** Retained after AIR is observed, before fingerprint/receipt persistence can fail. */
    private boolean effectObserved;
    private String effectAfterFingerprint;
    private boolean effectWorldApplied;
    private boolean reconciliationPending;
    private ApproachNearBlockPosTask approachTask;

    public BreakSchematicBlockTask(BlockPos target, BlockState expected) {
        this(target, expected, Direction.UP, UUID.randomUUID(),
                state -> expected != null && expected.equals(state),
                PlaceSchematicUnitTask.InteractionPolicy.survival(),
                SchematicFaultPoint.Injector.NONE);
    }

    public BreakSchematicBlockTask(
            BlockPos target,
            BlockState expected,
            Direction face,
            UUID operationId,
            Predicate<BlockState> ownedState,
            PlaceSchematicUnitTask.InteractionPolicy policy,
            SchematicFaultPoint.Injector faults) {
        this(target, expected, face, operationId, ownedState, policy, faults, null);
    }

    public BreakSchematicBlockTask(
            BlockPos target,
            BlockState expected,
            Direction face,
            UUID operationId,
            Predicate<BlockState> ownedState,
            PlaceSchematicUnitTask.InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            UUID attemptId) {
        this(target, expected, face, operationId, ownedState, policy, faults, attemptId,
                null, null, "foreign_target");
    }

    /** Prestate-clear constructor; existing BREAK_OWNED callers use the legacy overload. */
    public BreakSchematicBlockTask(
            BlockPos target,
            BlockState expected,
            Direction face,
            UUID operationId,
            Predicate<BlockState> ownedState,
            PlaceSchematicUnitTask.InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            UUID attemptId,
            FarmBreakToolRequirement toolRequirement,
            BooleanSupplier preMutationGuard,
            String preMutationFailureReason) {
        this(target, expected, face, operationId, ownedState, policy, faults, attemptId,
                toolRequirement, preMutationGuard, preMutationFailureReason, null, null);
    }

    /**
     * Prestate-clear constructor with the already-frozen full before/after world digests.  The
     * digests are supplied by the root so the physical child never re-canonicalizes block-entity
     * data or silently falls back to a BlockState-only receipt.
     */
    public BreakSchematicBlockTask(
            BlockPos target,
            BlockState expected,
            Direction face,
            UUID operationId,
            Predicate<BlockState> ownedState,
            PlaceSchematicUnitTask.InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            UUID attemptId,
            FarmBreakToolRequirement toolRequirement,
            BooleanSupplier preMutationGuard,
            String preMutationFailureReason,
            String declaredBeforeFingerprint,
            String declaredAfterFingerprint) {
        this(target, expected, face, operationId, ownedState, policy, faults, attemptId,
                toolRequirement, preMutationGuard, preMutationFailureReason,
                declaredBeforeFingerprint, declaredAfterFingerprint, null, -1);
    }

    /** Compound-prestate variant whose root owns the exact finite native mutation closure. */
    public BreakSchematicBlockTask(
            BlockPos target,
            BlockState expected,
            Direction face,
            UUID operationId,
            Predicate<BlockState> ownedState,
            PlaceSchematicUnitTask.InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            UUID attemptId,
            FarmBreakToolRequirement toolRequirement,
            BooleanSupplier preMutationGuard,
            String preMutationFailureReason,
            String declaredBeforeFingerprint,
            String declaredAfterFingerprint,
            SchematicPrestateClearPlan.RemovalClosure reviewedRemovalClosure,
            int reviewedRemovalMemberIndex) {
        this.target = Objects.requireNonNull(target, "target").immutable();
        this.expected = Objects.requireNonNull(expected, "expected");
        this.face = Objects.requireNonNull(face, "face");
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.ownedState = Objects.requireNonNull(ownedState, "ownedState");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.requestedAttemptId = attemptId;
        this.toolRequirement = toolRequirement;
        this.preMutationGuard = preMutationGuard;
        this.preMutationFailureReason = preMutationFailureReason == null
                ? "foreign_target" : preMutationFailureReason;
        if ((declaredBeforeFingerprint == null) != (declaredAfterFingerprint == null)) {
            throw new IllegalArgumentException("prestate receipt digests must be paired");
        }
        if (toolRequirement != null && declaredBeforeFingerprint == null) {
            throw new IllegalArgumentException("prestate clear requires full receipt digests");
        }
        this.declaredBeforeFingerprint = fullDigestOrNull(
                declaredBeforeFingerprint, "declaredBeforeFingerprint");
        this.declaredAfterFingerprint = fullDigestOrNull(
                declaredAfterFingerprint, "declaredAfterFingerprint");
        this.reviewedRemovalClosure = reviewedRemovalClosure;
        this.reviewedRemovalMemberIndex = reviewedRemovalMemberIndex;
        if (reviewedRemovalClosure != null && (toolRequirement == null
                || reviewedRemovalMemberIndex < 0
                || reviewedRemovalMemberIndex >= reviewedRemovalClosure.orderedMembers().size()
                || !reviewedRemovalClosure.orderedMembers().get(reviewedRemovalMemberIndex)
                .position().equals(this.target))) {
            throw new IllegalArgumentException("reviewed removal closure identity is invalid");
        }
        if (reviewedRemovalClosure == null && reviewedRemovalMemberIndex != -1) {
            throw new IllegalArgumentException("removal member index requires a reviewed closure");
        }
    }

    @Override
    protected void onStart() {
        attemptId = requestedAttemptId == null ? UUID.randomUUID() : requestedAttemptId;
        dimension = currentDimension();
        attempts = 0;
        progressWatchdog.reset();
        interactionIssued = false;
        breakStarted = false;
        startAttemptInFlight = false;
        effectNotApplied = false;
        terminal = false;
        successful = false;
        reason = "pending";
        receipt = null;
        effectObserved = false;
        effectAfterFingerprint = null;
        effectWorldApplied = false;
        reconciliationPending = false;
        approachTask = null;
        if (controller == null || controller.getEntity() == null || controller.getWorld() == null) {
            failPlacement("context_unavailable");
            return;
        }
        if (!resetMiningState()) {
            failPlacement("interaction_reset_failed");
            return;
        }
        if (!loaded(target)) {
            failPlacement("chunk_unloaded");
            return;
        }
        if (!loadedBreakHalo() || !mutationProtectionClear()) {
            failPlacement(!loadedBreakHalo() ? "chunk_unloaded" : "protected_target");
            return;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        if (live.isAir() || removalApplied(live)) {
            if (prestateAfterIdentityPresent() && !policy.newBuild()) failPlacement("foreign_target");
            else succeed("already_air");
        } else if (!ownedState.test(live)) {
            failPlacement("foreign_target");
        } else if (!preMutationStillAuthorized()) {
            failPlacement(preMutationFailureReason);
        }
    }

    @Override
    protected Task onTick() {
        if (terminal) return null;
        if (controller == null || controller.getEntity() == null || controller.getWorld() == null) {
            if (interactionIssued) markReconciliationPending("context_unavailable");
            else failPlacement("context_unavailable");
            return null;
        }
        if (!Objects.equals(dimension, currentDimension())) {
            if (interactionIssued) markReconciliationPending("dimension_changed");
            else failPlacement("dimension_changed");
            return null;
        }
        if (reconciliationPending) {
            ReceiptDisposition disposition = settlePendingTransition();
            if (disposition != ReceiptDisposition.PENDING) return null;
        }
        if (!loaded(target)) {
            if (interactionIssued) markReconciliationPending("chunk_unloaded");
            else failPlacement("chunk_unloaded");
            return null;
        }
        if (!loadedBreakHalo()) {
            if (interactionIssued) markReconciliationPending("chunk_unloaded");
            else failPlacement("chunk_unloaded");
            return null;
        }
        if (!mutationProtectionClear()) {
            if (interactionIssued) markReconciliationPending("protected_target");
            else failPlacement("protected_target");
            return null;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        if (live.isAir() || removalApplied(live)) {
            if (interactionIssued) {
                settlePendingTransition();
            } else {
                if (prestateAfterIdentityPresent() && !policy.newBuild()) failPlacement("foreign_target");
                else succeed("already_air");
            }
            return null;
        }
        if (!ownedState.test(live)) {
            if (interactionIssued) markReconciliationPending("foreign_drift");
            else failPlacement("foreign_target");
            return null;
        }
        if (!policy.ignoreBuildReach()
                && !PlaceSchematicUnitTask.withinReach(controller.getEntity(), target, policy.reach())) {
            if (approachTask != null && approachTask.isFinished()) {
                boolean routeFailed = approachTask.routeFailed();
                approachTask = null;
                failPlacement(routeFailed ? "approach_unreachable" : "approach_out_of_reach");
                return null;
            }
            setDebugState("approach_schematic_break");
            if (approachTask == null) {
                approachTask = new ApproachNearBlockPosTask(target, 4, true);
            }
            return approachTask;
        }
        approachTask = null;
        if (!preMutationStillAuthorized()) {
            if (interactionIssued) terminateBreakFailure(preMutationFailureReason);
            else failPlacement(preMutationFailureReason);
            return null;
        }
        try {
            faults.at(SchematicFaultPoint.BEFORE_BREAK, attemptId);
            if (!breakTarget()) return null;
            faults.at(SchematicFaultPoint.AFTER_BREAK, attemptId);
            observeMiningProgress();
            if (progressWatchdog.exceeded(attempts, breakStarted)) {
                terminateBreakFailure("break_timeout");
            }
        } catch (SchematicFaultPoint.InjectedFault fault) {
            reason = bounded(fault.point().token());
            if (!interactionIssued) failPlacement(fault.point().token());
            else markReconciliationPending(fault.point().token());
        } catch (RuntimeException unavailable) {
            if (!interactionIssued) failPlacement("break_failed");
            else if (startAttemptInFlight) terminateBreakFailure("break_target_rejected");
            else markReconciliationPending("break_pending_reconcile");
        }
        return null;
    }

    private boolean preMutationStillAuthorized() {
        if (controller == null || controller.getWorld() == null
                || !policy.newBuild() && !VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                controller.getWorld(), target, expected,
                reviewedRemovalClosure, reviewedRemovalMemberIndex, this::loaded)) {
            return false;
        }
        if (preMutationGuard != null && !preMutationGuard.getAsBoolean()) {
            return false;
        }
        if (toolRequirement == null) {
            return true;
        }
        LivingEntityInventory inventory = controller.getInventory();
        int slot = FarmRepairToolPlan.bestSlot(inventory, toolRequirement, 1);
        if (slot < 0 || slot >= inventory.main.size()) {
            return false;
        }
        ItemStack selected = inventory.main.get(slot);
        if (toolRequirement.requiresTool() && !toolRequirement.accepts(selected)) {
            return false;
        }
        controller.getSlotHandler().forceEquipSlot(
                controller, PlayerSlot.getMainSlot(inventory, slot));
        ItemStack mainHand = controller.getPlayer().getMainHandItem();
        return !toolRequirement.requiresTool() || toolRequirement.accepts(mainHand);
    }

    public ReceiptDisposition settlePendingTransition() {
        if (terminal) return successful ? ReceiptDisposition.SETTLED : ReceiptDisposition.INVALID;
        if (!interactionIssued || controller == null || controller.getWorld() == null) {
            return ReceiptDisposition.PENDING;
        }
        if (!loaded(target)) {
            markReconciliationPending("chunk_unloaded");
            return ReceiptDisposition.PENDING;
        }
        if (!loadedBreakHalo() || !mutationProtectionClear()) {
            markReconciliationPending(!loadedBreakHalo() ? "chunk_unloaded" : "protected_target");
            return ReceiptDisposition.PENDING;
        }
        if (receipt != null) {
            effectObserved = false;
            effectAfterFingerprint = null;
            effectWorldApplied = false;
            reconciliationPending = false;
            succeed("broken");
            return ReceiptDisposition.SETTLED;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        if (!removalApplied(live)) {
            if (!ownedState.test(live)) {
                markReconciliationPending("foreign_drift");
                return ReceiptDisposition.FOREIGN_DRIFT;
            }
            return ReceiptDisposition.PENDING;
        }
        if (prestateAfterIdentityPresent() && controller.getWorld().getBlockEntity(target) != null) {
            markReconciliationPending("foreign_drift");
            return ReceiptDisposition.FOREIGN_DRIFT;
        }
        String afterFingerprint = receiptAfterFingerprint(
                declaredAfterFingerprint, fingerprint(live));
        effectObserved = true;
        effectWorldApplied = true;
        effectAfterFingerprint = afterFingerprint;
        if ("state_fingerprint_unavailable".equals(afterFingerprint)) {
            reason = "fingerprint_unavailable_pending";
            return ReceiptDisposition.PENDING;
        }
        String beforeFingerprint = declaredBeforeFingerprint == null
                ? fingerprint(expected) : declaredBeforeFingerprint;
        if ("state_fingerprint_unavailable".equals(beforeFingerprint)) {
            reason = "fingerprint_unavailable_pending";
            return ReceiptDisposition.PENDING;
        }
        try {
            faults.at(SchematicFaultPoint.BEFORE_RECEIPT_PERSIST, attemptId);
            receipt = new Receipt(operationId, attemptId, target,
                    beforeFingerprint, afterFingerprint, true);
            faults.at(SchematicFaultPoint.AFTER_RECEIPT_PERSIST, attemptId);
        } catch (SchematicFaultPoint.InjectedFault fault) {
            reason = bounded(fault.point().token());
            return ReceiptDisposition.PENDING;
        }
        effectObserved = false;
        effectAfterFingerprint = null;
        effectWorldApplied = false;
        reconciliationPending = false;
        succeed("broken");
        return ReceiptDisposition.SETTLED;
    }

    /** Issues only the frozen target/face through the interaction API; no ray-traced click is held. */
    private boolean breakTarget() {
        BlockState live = controller.getWorld().getBlockState(target);
        if (live.isAir() || removalApplied(live)) {
            if (interactionIssued) settlePendingTransition();
            else succeed("already_air");
            return false;
        }
        if (!ownedState.test(live)) {
            if (interactionIssued) markReconciliationPending("foreign_drift");
            else failPlacement("foreign_target");
            return false;
        }
        // Recheck the frozen lease/tool immediately before the exact target-bound mutation.
        if (!preMutationStillAuthorized()) {
            if (interactionIssued) terminateBreakFailure(preMutationFailureReason);
            else failPlacement(preMutationFailureReason);
            return false;
        }
        controller.getInputControls().release(Input.CLICK_LEFT);
        interactionIssued = true;
        if (!breakStarted) {
            if (attempts >= MAX_ATTEMPTS) {
                terminateBreakFailure("break_timeout");
                return false;
            }
            attempts++;
            startAttemptInFlight = true;
            boolean accepted = controller.getInteractionManager().clickBlock(target, face);
            startAttemptInFlight = false;
            if (!accepted) {
                terminateBreakFailure("break_target_rejected");
                return false;
            }
            breakStarted = true;
        }
        // EntityInteractionController's delayed STOP uses its manager's miningPos. Confirm that
        // internal identity before allowing it to perform the actual world mutation.
        if (!miningTargetMatches()) {
            controller.getInteractionManager().resetBlockRemoving();
            breakStarted = false;
            return true;
        }
        if (!controller.getInteractionManager().onPlayerDamageBlock(target, face)) {
            controller.getInteractionManager().resetBlockRemoving();
            breakStarted = false;
        }
        setDebugState("schematic_break_attempt_" + attempts);
        return true;
    }

    private void observeMiningProgress() {
        if (!breakStarted || !(controller.getEntity() instanceof IInteractionManagerProvider provider)) {
            progressWatchdog.clear();
            return;
        }
        LivingEntityInteractionManager manager = provider.getInteractionManager();
        if (manager == null || !manager.isMining() || !target.equals(manager.getMiningPos())) {
            progressWatchdog.clear();
            return;
        }
        progressWatchdog.observe(manager.getBlockBreakingProgress());
    }

    static final class MiningProgressWatchdog {
        private int lastProgress = -1;
        private int noProgressTicks;

        void reset() {
            lastProgress = -1;
            noProgressTicks = 0;
        }

        void clear() {
            reset();
        }

        void observe(int progress) {
            if (progress < 0) {
                clear();
                return;
            }
            noProgressTicks = nextNoProgressTicks(lastProgress, progress, noProgressTicks);
            lastProgress = progress;
        }

        boolean exceeded(int attempts, boolean breakStarted) {
            return breakBudgetExceeded(attempts, breakStarted, noProgressTicks);
        }

        int noProgressTicks() {
            return noProgressTicks;
        }
    }

    static int nextNoProgressTicks(int previousProgress, int currentProgress, int previousNoProgressTicks) {
        if (currentProgress > previousProgress) return 0;
        return Math.min(MAX_NO_PROGRESS_TICKS, Math.max(0, previousNoProgressTicks) + 1);
    }

    static boolean breakBudgetExceeded(int attempts, boolean breakStarted, int noProgressTicks) {
        return noProgressTicks >= MAX_NO_PROGRESS_TICKS
                || (!breakStarted && attempts >= MAX_ATTEMPTS);
    }

    private void terminateBreakFailure(String failureReason) {
        boolean miningQuiesced = stopClick();
        if (miningQuiesced && unchangedPrestateProven()) effectNotApplied = true;
        terminal = true;
        successful = false;
        reason = bounded(failureReason);
    }

    private boolean unchangedPrestateProven() {
        if (!interactionIssued || controller == null || controller.getWorld() == null
                || !loaded(target) || !loadedBreakHalo() || !mutationProtectionClear()) return false;
        try {
            BlockState live = controller.getWorld().getBlockState(target);
            return live.equals(expected) && ownedState.test(live) && preMutationStillAuthorized();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean miningTargetMatches() {
        if (!(controller.getEntity() instanceof IInteractionManagerProvider provider)) {
            return false;
        }
        LivingEntityInteractionManager manager = provider.getInteractionManager();
        return manager != null && manager.isMining() && target.equals(manager.getMiningPos());
    }

    private boolean loaded(BlockPos position) {
        try {
            return controller.getChunkTracker().isChunkLoaded(position);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean loadedBreakHalo() {
        if (controller == null || controller.getWorld() == null) return false;
        return VanillaPlacementRecipeResolver.previewReadHalo(target, expected, target).stream()
                .allMatch(this::loaded);
    }

    private boolean mutationProtectionClear() {
        if (controller == null || controller.getWorld() == null) return false;
        if (!policy.newBuild() && VanillaPlacementRecipeResolver.isUnboundedLivePropagation(expected)) return false;
        List<BlockPos> readHalo = VanillaPlacementRecipeResolver.previewReadHalo(target, expected, target);
        if (!policy.newBuild() && !VanillaPlacementRecipeResolver.livePropagationSafe(
                controller.getWorld(), readHalo, this::loaded)) {
            return false;
        }
        try {
            BlockState live = controller.getWorld().getBlockState(target);
            boolean neighborFence = policy.newBuild() || (live.equals(expected)
                    ? VanillaPlacementRecipeResolver.removalTaskNeighborStatesUnchanged(
                    controller.getWorld(), target, expected,
                    reviewedRemovalClosure, reviewedRemovalMemberIndex, this::loaded)
                    : VanillaPlacementRecipeResolver.removalTaskAfterEffectNeighborStatesUnchanged(
                    controller.getWorld(), target, expected,
                    reviewedRemovalClosure, reviewedRemovalMemberIndex, this::loaded));
            if (!neighborFence) return false;
            if (!policy.newBuild() && !VanillaPlacementRecipeResolver.liveMutationClosureSafe(
                    controller.getWorld(), target, expected, this::loaded)) return false;
            for (BlockPos position : VanillaPlacementRecipeResolver.liveMutationFootprint(
                    controller.getWorld(), target, expected, this::loaded, policy.newBuild())) {
                if (!protectedOrOwned(position)) return false;
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
        return true;
    }

    private boolean protectedOrOwned(BlockPos position) {
        return !policy.hardProtected().test(position) || policy.operationOwned().test(position);
    }

    private void markReconciliationPending(String nextReason) {
        reconciliationPending = true;
        reason = bounded(nextReason);
    }

    private String currentDimension() {
        return controller == null || controller.getWorld() == null
                ? "unknown:missing" : controller.getWorld().dimension().location().toString();
    }

    private static String fingerprint(BlockState state) {
        try {
            return new MinecraftResourceKeyAdapter().stateFingerprint(Objects.requireNonNull(state, "state"));
        } catch (RuntimeException unavailable) {
            return "state_fingerprint_unavailable";
        }
    }

    static String receiptAfterFingerprint(String declaredAfterFingerprint, String observedStateFingerprint) {
        return declaredAfterFingerprint == null ? observedStateFingerprint : declaredAfterFingerprint;
    }

    String checkpointAfterFingerprint() {
        return declaredAfterFingerprint == null
                ? fingerprint(expectedAfterState())
                : declaredAfterFingerprint;
    }

    public BlockState expectedAfterState() {
        return removalAfterState(expected, policy.newBuild());
    }

    static BlockState removalAfterState(BlockState before, boolean newBuild) {
        return newBuild ? before.getFluidState().createLegacyBlock()
                : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
    }

    private boolean removalApplied(BlockState live) {
        return !expected.equals(live) && expectedAfterState().equals(live);
    }

    private boolean resetMiningState() {
        if (controller == null || controller.getInteractionManager() == null) return false;
        try {
            controller.getInteractionManager().resetBlockRemoving();
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void succeed(String nextReason) {
        stopClick();
        terminal = true;
        successful = true;
        reason = bounded(nextReason);
    }

    private void failPlacement(String nextReason) {
        stopClick();
        terminal = true;
        successful = false;
        reason = bounded(nextReason);
    }

    private boolean stopClick() {
        approachTask = null;
        boolean miningQuiesced = false;
        if (controller != null) {
            try {
                controller.getInputControls().release(Input.CLICK_LEFT);
            } catch (RuntimeException ignored) {
                // The typed terminal state remains authoritative when a runner is already stopping.
            }
            try {
                if (controller.getInteractionManager() != null) {
                    controller.getInteractionManager().resetBlockRemoving();
                    miningQuiesced = true;
                }
            } catch (RuntimeException ignored) {
                // A failed native reset leaves effect evidence unresolved.
            }
            try {
                controller.getBaritone().getPathingBehavior().forceCancel();
            } catch (RuntimeException ignored) {
                // The typed terminal state remains authoritative when a runner is already stopping.
            }
        }
        breakStarted = false;
        startAttemptInFlight = false;
        return miningQuiesced;
    }

    private static String bounded(String value) {
        if (value == null || value.isBlank()) return "internal_contract_failure";
        String token = value.strip().replaceAll("[^a-zA-Z0-9_.-]", "_").toLowerCase(java.util.Locale.ROOT);
        return token.length() <= 64 ? token : token.substring(0, 64);
    }

    public BlockPos target() { return target; }
    public BlockState expected() { return expected; }
    public UUID operationId() { return operationId; }
    public int attempts() { return attempts; }
    /** True when a terminal child still has unresolved post-intent effect evidence. */
    public boolean hasUnresolvedEffect() {
        return interactionIssued && !effectNotApplied && receipt == null;
    }
    public Optional<Receipt> receipt() { return Optional.ofNullable(receipt); }
    /** Durable break intent/effect evidence for the root checkpoint. */
    public Optional<SchematicBuildCheckpoint.PendingReceipt> checkpointPending(int sequence) {
        return checkpointPending(sequence,
                operationId + "/break/" + target.getX() + ":" + target.getY() + ":" + target.getZ());
    }

    /** Same evidence with the root's stable logical step identifier. */
    public Optional<SchematicBuildCheckpoint.PendingReceipt> checkpointPending(int sequence, String unitId) {
        // Interaction issuance itself is durable intent.  Only a quiesced child with an exact
        // unchanged prestate may expose empty evidence for a truthful NOT_APPLIED result.
        if (!interactionIssued || effectNotApplied) return Optional.empty();
        boolean worldApplied = effectObserved && effectWorldApplied;
        if (controller != null && controller.getWorld() != null && loadedBreakHalo()) {
            worldApplied = removalApplied(controller.getWorld().getBlockState(target))
                    && (!prestateAfterIdentityPresent()
                    || controller.getWorld().getBlockEntity(target) == null);
        }
        return Optional.of(new SchematicBuildCheckpoint.PendingReceipt(sequence,
                unitId, target,
                effectAfterFingerprint == null
                        ? checkpointAfterFingerprint()
                        : effectAfterFingerprint,
                0, 0,
                worldApplied, false));
    }

    private boolean prestateAfterIdentityPresent() {
        return toolRequirement != null;
    }

    private static String fullDigestOrNull(String value, String field) {
        if (value == null) return null;
        Objects.requireNonNull(value, field);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be SHA-256");
        }
        return value;
    }
    public ReceiptDisposition disposition() {
        return terminal && successful ? ReceiptDisposition.SETTLED : terminal
                ? ReceiptDisposition.INVALID : ReceiptDisposition.PENDING;
    }

    @Override public boolean isTerminal() { return terminal; }
    @Override public boolean isSuccessful() { return terminal && successful; }
    @Override public String controlledReason() { return reason; }
    @Override public boolean isFinished() { return terminal; }

    @Override
    protected void onStop(Task interruptTask) {
        stopClick();
        if (!terminal && interactionIssued) markReconciliationPending("stopped_after_intent");
        else if (!terminal && interruptTask == null) failPlacement("cancelled_operator");
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof BreakSchematicBlockTask task
                && target.equals(task.target)
                && expected.equals(task.expected)
                && operationId.equals(task.operationId);
    }

    @Override
    protected String toDebugString() {
        return "BreakSchematicBlockTask:" + target.toShortString();
    }
}
