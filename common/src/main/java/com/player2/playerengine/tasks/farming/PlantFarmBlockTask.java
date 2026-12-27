package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.automaton.api.utils.Rotation;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.trackers.storage.SurvivalConsumptionLedger;
import com.player2.playerengine.util.helpers.LookHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import java.util.Optional;

/** Plants one frozen open farm cell through a normal right-click and exact paired receipt. */
public final class PlantFarmBlockTask extends Task implements FarmMutationReceipt {
    private static final int RETRY_DELAY_TICKS = 10;

    private final BlockPos target;
    private final BlockPos initialStance;
    private BlockPos stance;
    private Function<Set<BlockPos>, BlockPos> reselect;
    private final Set<BlockPos> missedStances = new HashSet<>();
    private final FarmPlantingItemResolver.Descriptor descriptor;
    private final BlockPos caneSource;
    private final Direction caneDirection;
    private final String operationId;
    private final int receiptSequence;

    private String dimension;
    private BlockState expectedTarget;
    private boolean terminal;
    private boolean successful;
    private FarmTaskReason reason = FarmTaskReason.NONE;
    private boolean inventoryBaselineCaptured;
    private int itemCountBefore;
    private SurvivalConsumptionLedger.Snapshot survivalConsumptionBaseline;
    private int attempts;
    private int noProgressTicks;
    private int ticksSinceAttempt;
    private boolean transientReceiptDetached;
    private BooleanSupplier attemptGate = () -> false;

    public PlantFarmBlockTask(
            BlockPos target,
            BlockPos stance,
            FarmPlantingItemResolver.Descriptor descriptor) {
        this(target, stance, descriptor, null, null, null, 0);
    }

    private PlantFarmBlockTask(
            BlockPos target, BlockPos stance,
            FarmPlantingItemResolver.Descriptor descriptor,
            BlockPos caneSource, Direction caneDirection,
            String operationId, int receiptSequence) {
        this.target = Objects.requireNonNull(target, "target").immutable();
        this.initialStance = Objects.requireNonNull(stance, "stance").immutable();
        this.stance = initialStance;
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.caneSource = caneSource == null ? null : caneSource.immutable();
        this.caneDirection = caneDirection;
        this.operationId = operationId;
        this.receiptSequence = receiptSequence;
    }

    public static PlantFarmBlockTask forSugarCane(
            BlockPos target, BlockPos stance,
            FarmPlantingItemResolver.Descriptor descriptor,
            BlockPos source, Direction direction,
            String operationId, int receiptSequence) {
        if (descriptor == null || descriptor.placementBlock() != Blocks.SUGAR_CANE
                || source == null || direction == null || operationId == null
                || receiptSequence < 1
                || !SugarCaneFarmGeometry.baseCells(source, direction).contains(target)) {
            throw new IllegalArgumentException("invalid cane planting target or operation");
        }
        return new PlantFarmBlockTask(target, stance, descriptor, source, direction,
                operationId, receiptSequence);
    }

    /** Cane-only root budget fence, called once per physical right-click attempt. */
    public PlantFarmBlockTask withAttemptGate(BooleanSupplier gate) {
        if (!isCane()) throw new IllegalStateException("attempt gate is cane-only");
        attemptGate = Objects.requireNonNull(gate, "gate");
        return this;
    }

    private boolean allowAttempt() {
        try {
            return attemptGate.getAsBoolean();
        } catch (RuntimeException failedFence) {
            return false;
        }
    }

    private boolean isCane() {
        return caneSource != null;
    }

    @Override
    protected void onStart() {
        dimension = currentDimension();
        terminal = false;
        successful = false;
        reason = FarmTaskReason.NONE;
        inventoryBaselineCaptured = false;
        itemCountBefore = 0;
        survivalConsumptionBaseline = null;
        attempts = 0;
        noProgressTicks = 0;
        ticksSinceAttempt = RETRY_DELAY_TICKS;
        transientReceiptDetached = false;

        if (!loaded(target) || !loaded(target.below()) || !loaded(stance)
                || !loaded(stance.below()) || !loaded(stance.above())) {
            fail(FarmTaskReason.CHUNK_UNLOADED);
            return;
        }
        expectedTarget = controller.getWorld().getBlockState(target);
        if (!expectedTarget.isAir()
                || !(isCane() ? validCaneSupport() : controller.getWorld()
                .getBlockState(target.below()).is(Blocks.FARMLAND))) {
            fail(FarmTaskReason.MANIFEST_DRIFT);
            return;
        }
        if (!safePlantingStance()) {
            fail(FarmTaskReason.INTERACTION_DENIED);
        }
    }

    @Override
    protected Task onTick() {
        if (terminal) {
            return null;
        }
        if (!Objects.equals(dimension, currentDimension())) {
            fail(FarmTaskReason.DIMENSION_CHANGED);
            return null;
        }
        if (!loaded(target) || !loaded(target.below()) || !loaded(stance)
                || !loaded(stance.below()) || !loaded(stance.above())) {
            fail(FarmTaskReason.CHUNK_UNLOADED);
            return null;
        }

        FarmPlantingReceiptClassifier.Disposition receipt = receiptDisposition();
        if (receipt == FarmPlantingReceiptClassifier.Disposition.SUCCESS) {
            succeed();
            return null;
        }
        if (receipt == FarmPlantingReceiptClassifier.Disposition.INVALID) {
            fail(FarmTaskReason.MANIFEST_DRIFT);
            return null;
        }

        noProgressTicks++;
        ticksSinceAttempt++;
        if (noProgressTicks >= FarmPlotPolicy.MUTATION_NO_PROGRESS_TICKS
                || attempts >= FarmPlotPolicy.MUTATION_MAX_ATTEMPTS) {
            fail(FarmTaskReason.INTERACTION_DENIED);
            return null;
        }
        if (!validPrecondition()
                || !safePlantingStance()) {
            fail(FarmTaskReason.MANIFEST_DRIFT);
            return null;
        }
        if (!FarmStanceNavigation.isAtFrozenStance(controller, stance)) {
            setDebugState("Moving to fixed planting stance");
            return new GetToBlockTask(stance);
        }
        if (ticksSinceAttempt < RETRY_DELAY_TICKS) {
            return null;
        }
        Item item = descriptor.item();
        if (countRequestedItem() < 1
                || !controller.getSlotHandler().forceEquipItem(item)
                || !controller.getPlayer().getMainHandItem().is(item)) {
            fail(FarmTaskReason.INTERACTION_DENIED);
            return null;
        }

        BlockPos support = target.below();
        Optional<Rotation> reach = LookHelper.getReach(controller, support, Direction.UP);
        if (reach.isEmpty()) {
            if (!retryCaneApproach()) fail(FarmTaskReason.INTERACTION_DENIED);
            return null;
        }
        if (!LookHelper.isLookingAt(controller, reach.get())) {
            LookHelper.lookAt(controller, reach.get());
            return null;
        }

        HitResult mouseOver = controller.getBaritone().getEntityContext().objectMouseOver();
        if (isCane() && !FarmInteractionDispatcher.isExpectedBlockFace(
                mouseOver, support, Direction.UP)) {
            LookHelper.lookAt(controller, reach.get());
            return null;
        }
        // The root persists this physical attempt before refreshing the permit. Dispatch is
        // synchronous, and its exact-face guard runs again before ordinary block input.
        if (isCane() && !allowAttempt()) {
            fail(FarmTaskReason.INTERACTION_DENIED);
            return null;
        }
        if (isCane() && !canePermitAllows()) {
            fail(FarmTaskReason.INTERACTION_DENIED);
            return null;
        }
        Optional<InteractionResult> interaction =
                FarmInteractionDispatcher.dispatchMainHandBlockUseAtFace(
                controller,
                mouseOver,
                support,
                Direction.UP,
                () -> {
                    if (!inventoryBaselineCaptured) {
                        itemCountBefore = countRequestedItem();
                        survivalConsumptionBaseline = controller.getSurvivalConsumptionLedger()
                                .snapshot();
                        inventoryBaselineCaptured = true;
                    }
                    attempts++;
                    ticksSinceAttempt = 0;
                });
        if (interaction.isEmpty()) {
            LookHelper.lookAt(controller, reach.get());
            return null;
        }
        setDebugState("Planting and verifying crop (attempt " + attempts + "/"
                + FarmPlotPolicy.MUTATION_MAX_ATTEMPTS + ")");
        return null;
    }

    private FarmPlantingReceiptClassifier.Disposition receiptDisposition() {
        BlockState observed = controller.getWorld().getBlockState(target);
        String observedCanonical = isCane() && observed.is(Blocks.SUGAR_CANE)
                ? "minecraft:sugar_cane"
                : HarvestBehaviorRegistry.DEFAULT.resolve(observed)
                .flatMap(behavior -> behavior.canonicalCropId(observed))
                .map(Object::toString)
                .orElse(null);
        int confirmedSurvivalConsumptions = inventoryBaselineCaptured
                ? controller.getSurvivalConsumptionLedger()
                .consumedSince(descriptor.item(), survivalConsumptionBaseline)
                .orElse(-1)
                : 0;
        return FarmPlantingReceiptClassifier.classify(
                attempts,
                inventoryBaselineCaptured,
                observed.equals(expectedTarget),
                isCane() ? validCaneSupport() : controller.getWorld()
                        .getBlockState(target.below()).is(Blocks.FARMLAND),
                descriptor.canonicalCropId().toString(),
                observedCanonical,
                confirmedSurvivalConsumptions,
                itemCountBefore,
                countRequestedItem());
    }

    /** Only ordered planting opts in. Setup retains its fixed stance. */
    PlantFarmBlockTask withCaneRepositioning(Function<Set<BlockPos>, BlockPos> selector) {
        if (!isCane()) throw new IllegalStateException("repositioning is cane-only");
        reselect = Objects.requireNonNull(selector);
        return this;
    }

    // Arrival can be at the edge of the cell. Try another angle before any physical input.
    // One visit per candidate, still under the original no-progress deadline and receipt.
    private boolean retryCaneApproach() {
        if (reselect == null || hasIssuedMutation() || !missedStances.add(stance)) return false;
        BlockPos alternative = reselect.apply(Set.copyOf(missedStances));
        if (alternative == null || alternative.equals(target) || missedStances.contains(alternative)) return false;
        stance = alternative.immutable();
        return true;
    }

    /** Recheck the same movement exception at start and on every approach tick, including after growth. */
    private boolean safePlantingStance() {
        if (reselect == null) return FarmStanceNavigation.hasPlannerSafeLiveGeometry(controller, stance);
        if (SugarCaneFarmGeometry.containsProtectedColumn(caneSource, caneDirection, stance)) {
            return !stance.equals(target)
                    && SugarCaneFarmGeometry.baseCells(caneSource, caneDirection).contains(stance)
                    && FarmStanceNavigation.caneBedStance(controller, stance)
                            != FarmStanceNavigation.CaneBedStance.UNSAFE;
        }
        return FarmStanceNavigation.safeCaneBank(controller, stance);
    }

    private boolean validPrecondition() {
        return controller.getWorld().getBlockState(target).equals(expectedTarget)
                && expectedTarget.isAir()
                && (isCane() ? validCaneSupport() && canePermitAllows()
                : controller.getWorld().getBlockState(target.below()).is(Blocks.FARMLAND))
                && descriptor.placementBlock().defaultBlockState().canSurvive(
                controller.getWorld(), target);
    }

    private boolean validCaneSupport() {
        return FarmCropScanner.isSugarCaneSoil(controller.getWorld().getBlockState(target.below()))
                && controller.getWorld().getFluidState(target.below()).isEmpty()
                && SugarCaneSitePlanner.waterReady(
                        controller.getWorld(), caneSource, caneDirection)
                && Blocks.SUGAR_CANE.defaultBlockState().canSurvive(
                        controller.getWorld(), target);
    }

    private boolean canePermitAllows() {
        PlayerPlacedBlockStore store = PlayerPlacedBlockStore.get();
        return store != null && store.allowsFarmMutation(
                operationId, dimension, target,
                FarmSiteWorldView.stateFingerprint(controller.getWorld().getBlockState(target)),
                receiptSequence, "PLANT_BASE");
    }

    @Override
    public boolean settlePendingTransition() {
        if (terminal) {
            return successful;
        }
        if (controller == null || expectedTarget == null || attempts <= 0) {
            return true;
        }
        if (!Objects.equals(dimension, currentDimension())) {
            fail(FarmTaskReason.DIMENSION_CHANGED);
            return false;
        }
        if (!loaded(target) || !loaded(target.below())) {
            fail(FarmTaskReason.CHUNK_UNLOADED);
            return false;
        }
        FarmPlantingReceiptClassifier.Disposition receipt = receiptDisposition();
        if (receipt == FarmPlantingReceiptClassifier.Disposition.SUCCESS) {
            succeed();
            return true;
        }
        if (receipt == FarmPlantingReceiptClassifier.Disposition.INVALID) {
            fail(FarmTaskReason.MANIFEST_DRIFT);
            return false;
        }
        return true;
    }

    @Override
    public boolean hasIssuedMutation() {
        return attempts > 0;
    }

    @Override
    public void prepareForTransientDetach() {
        transientReceiptDetached = true;
    }

    @Override
    protected void onStop(Task interruptTask) {
        quiesce();
        if (!terminal && interruptTask == null && !transientReceiptDetached) {
            fail(FarmTaskReason.CANCELLED_OPERATOR);
        }
    }

    private int countRequestedItem() {
        return controller.getItemStorage().getItemCountInventoryOnly(descriptor.item());
    }

    private boolean loaded(BlockPos position) {
        return controller.getChunkTracker().isChunkLoaded(position);
    }

    private String currentDimension() {
        return controller.getWorld().dimension().location().toString();
    }

    private void quiesce() {
        if (controller != null) {
            controller.getInputControls().release(Input.CLICK_RIGHT);
            controller.getBaritone().getPathingBehavior().forceCancel();
        }
    }

    private void succeed() {
        terminal = true;
        successful = true;
        reason = FarmTaskReason.NONE;
        controller.getEntity().swing(InteractionHand.MAIN_HAND);
    }

    private void fail(FarmTaskReason failure) {
        terminal = true;
        successful = false;
        reason = Objects.requireNonNull(failure, "failure");
    }

    @Override
    public boolean isFinished() {
        return terminal;
    }

    @Override
    public boolean isSuccessful() {
        return terminal && successful;
    }

    @Override
    public FarmTaskReason reason() {
        return reason;
    }

    public BlockPos target() {
        return target;
    }

    public BlockPos stance() {
        return stance;
    }

    public FarmPlantingItemResolver.Descriptor descriptor() {
        return descriptor;
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof PlantFarmBlockTask task
                && task.target.equals(target)
                && task.initialStance.equals(initialStance)
                && task.descriptor.item() == descriptor.item();
    }

    @Override
    protected String toDebugString() {
        return "Plant verified crop " + descriptor.plantingItemId()
                + " at " + target.toShortString();
    }
}
