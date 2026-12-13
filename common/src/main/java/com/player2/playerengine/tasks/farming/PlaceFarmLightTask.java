package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.automaton.api.utils.IEntityContext;
import com.player2.playerengine.automaton.api.utils.RayTraceUtils;
import com.player2.playerengine.automaton.api.utils.Rotation;
import com.player2.playerengine.automaton.api.utils.RotationUtils;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.movement.GetToBlockTask;
import com.player2.playerengine.util.helpers.LookHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Objects;
import java.util.Optional;

/**
 * Places one carried light block on the ground beside a cold cane site's water source. The cell is
 * outside every protected cane column, so no farm mutation permit is involved; the receipt is the
 * live block itself, which also makes a restarted attempt idempotent (a present light is success).
 * A sent input is only "input sent"; success means the light block was observed at the cell.
 */
public final class PlaceFarmLightTask extends Task implements SugarCaneLightSupply.Receipt {
    private static final int RETRY_DELAY_TICKS = 10;
    private static final double[] FACE_TANGENTS = {0.5, 0.25, 0.75};

    /**
     * Where the light is clicked: the ground's top face for an open cell, or the top of a single
     * snow layer, which vanilla replaces in place ({@code SnowLayerBlock.canBeReplaced} is true for
     * one layer and any non-snow item, so {@code BlockPlaceContext} keeps the clicked cell). The
     * layer's outline is hit before the ground below it, so aiming at the ground would never land.
     */
    record Aim(BlockPos clicked, Direction face, boolean replacesCover) {
    }

    /** Targeting choice for the light cell; {@code null} when the cell is neither open nor one layer. */
    static Aim aimFor(BlockPos target, BlockState open) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(open, "open");
        if (!open.getFluidState().isEmpty()) {
            return null;
        }
        if (open.isAir()) {
            return new Aim(target.below().immutable(), Direction.UP, false);
        }
        if (SugarCaneLightSupply.isSingleSnowLayer(open)) {
            return new Aim(target.immutable(), Direction.UP, true);
        }
        return null;
    }

    private final BlockPos target;
    private final BlockPos stance;
    private final Item item;
    private final int attemptBudget;

    private String dimension;
    private boolean terminal;
    private boolean successful;
    private FarmTaskReason reason = FarmTaskReason.NONE;
    private int attempts;
    private int noProgressTicks;
    private int ticksSinceAttempt;

    /** {@code attemptBudget} is what remains of the root's light input bound across resumes. */
    public PlaceFarmLightTask(BlockPos target, BlockPos stance, Item item, int attemptBudget) {
        this.target = Objects.requireNonNull(target, "target").immutable();
        this.stance = Objects.requireNonNull(stance, "stance").immutable();
        this.item = Objects.requireNonNull(item, "item");
        if (!SugarCaneLightSupply.isLightItem(item) || !(item instanceof BlockItem)) {
            throw new IllegalArgumentException("not a supported light item");
        }
        if (attemptBudget < 1 || attemptBudget > FarmPlotPolicy.MUTATION_MAX_ATTEMPTS) {
            throw new IllegalArgumentException("light attempt budget");
        }
        this.attemptBudget = attemptBudget;
    }

    @Override
    protected void onStart() {
        dimension = currentDimension();
        terminal = false;
        successful = false;
        reason = FarmTaskReason.NONE;
        attempts = 0;
        noProgressTicks = 0;
        ticksSinceAttempt = RETRY_DELAY_TICKS;
        if (!loaded(target) || !loaded(target.below()) || !loaded(stance)
                || !loaded(stance.below()) || !loaded(stance.above())) {
            fail(FarmTaskReason.CHUNK_UNLOADED);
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
        BlockState open = controller.getWorld().getBlockState(target);
        if (SugarCaneLightSupply.isPlacedLight(open, item)) {
            succeed();
            return null;
        }
        noProgressTicks++;
        ticksSinceAttempt++;
        if (noProgressTicks >= FarmPlotPolicy.MUTATION_NO_PROGRESS_TICKS
                || (attempts >= attemptBudget && ticksSinceAttempt >= RETRY_DELAY_TICKS)) {
            fail(FarmTaskReason.LIGHT_NOT_PLACED);
            return null;
        }
        BlockPos ground = target.below();
        BlockState floor = controller.getWorld().getBlockState(ground);
        Aim aim = aimFor(target, open);
        if (aim == null
                || !floor.isFaceSturdy(controller.getWorld(), ground, Direction.UP)
                || !FarmStanceNavigation.hasPlannerSafeLiveGeometry(controller, stance)) {
            fail(FarmTaskReason.MANIFEST_DRIFT);
            return null;
        }
        if (!FarmStanceNavigation.isAtFrozenStance(controller, stance)) {
            setDebugState("Moving to the light stance");
            return new GetToBlockTask(stance);
        }
        if (ticksSinceAttempt < RETRY_DELAY_TICKS || attempts >= attemptBudget) {
            return null;
        }
        if (controller.getItemStorage().getItemCountInventoryOnly(item) < 1
                || !controller.getSlotHandler().forceEquipItem(item)
                || !controller.getPlayer().getMainHandItem().is(item)) {
            fail(FarmTaskReason.LIGHT_NOT_PLACED);
            return null;
        }
        Optional<Rotation> reach = reach(aim);
        if (reach.isEmpty()) {
            fail(FarmTaskReason.LIGHT_NOT_PLACED);
            return null;
        }
        if (!LookHelper.isLookingAt(controller, reach.get())) {
            LookHelper.lookAt(controller, reach.get());
            return null;
        }
        HitResult mouseOver = controller.getBaritone().getEntityContext().objectMouseOver();
        if (!FarmInteractionDispatcher.isExpectedBlockFace(mouseOver, aim.clicked(), aim.face())) {
            LookHelper.lookAt(controller, reach.get());
            return null;
        }
        Optional<?> interaction = FarmInteractionDispatcher.dispatchMainHandBlockUseAtFace(
                controller, mouseOver, aim.clicked(), aim.face(), () -> {
                    attempts++;
                    ticksSinceAttempt = 0;
                });
        if (interaction.isEmpty()) {
            LookHelper.lookAt(controller, reach.get());
        }
        setDebugState("Placing a light (attempt " + attempts + "/"
                + attemptBudget + ")");
        return null;
    }

    /**
     * Ground: the shared full-face reach. Snow layer: points just under the top of its outline
     * shape, accepted only when the ray really hits that layer's UP face.
     */
    private Optional<Rotation> reach(Aim aim) {
        if (!aim.replacesCover()) {
            return LookHelper.getReach(controller, aim.clicked(), aim.face());
        }
        IEntityContext context = controller.getBaritone().getEntityContext();
        double reachDistance = context.playerController().getBlockReachDistance();
        VoxelShape shape = controller.getWorld().getBlockState(aim.clicked())
                .getShape(controller.getWorld(), aim.clicked());
        if (shape.isEmpty()) {
            return Optional.empty();
        }
        double top = shape.max(Direction.Axis.Y) - 0.001;
        BlockPos at = aim.clicked();
        for (double first : FACE_TANGENTS) {
            for (double second : FACE_TANGENTS) {
                Vec3 point = new Vec3(at.getX() + first, at.getY() + top, at.getZ() + second);
                Optional<Rotation> rotation = RotationUtils.reachableOffset(
                        context.entity(), at, point, reachDistance, false);
                if (rotation.isPresent() && LookHelper.isBlockFaceHit(RayTraceUtils.rayTraceTowards(
                        context.entity(), rotation.get(), reachDistance, false), at, Direction.UP)) {
                    return rotation;
                }
            }
        }
        return Optional.empty();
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
    protected void onStop(Task interruptTask) {
        quiesce();
        if (!terminal && interruptTask == null) {
            fail(FarmTaskReason.CANCELLED_OPERATOR);
        }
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

    /** Input sent, not placement observed; the root never treats this alone as a placed light. */
    @Override
    public boolean hasIssuedMutation() {
        return attempts > 0;
    }

    @Override
    public int inputsSent() {
        return attempts;
    }

    /** The live block is the receipt: a present light is success, anything else stays pending. */
    @Override
    public boolean settlePendingTransition() {
        return true;
    }

    @Override
    public void prepareForTransientDetach() {
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof PlaceFarmLightTask task
                && task.target.equals(target) && task.stance.equals(stance) && task.item == item
                && task.attemptBudget == attemptBudget;
    }

    @Override
    protected String toDebugString() {
        return "Place light at " + target.toShortString();
    }
}
