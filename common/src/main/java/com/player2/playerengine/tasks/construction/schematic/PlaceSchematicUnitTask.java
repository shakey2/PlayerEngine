package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.entity.LivingEntityPlacementContext;
import com.player2.playerengine.automaton.api.entity.IInventoryProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.movement.ApproachNearBlockPosTask;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.DispensibleContainerItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Places exactly one frozen schematic unit through the normal right-click interaction path. */
public final class PlaceSchematicUnitTask extends Task implements TrackedTaskOutcomeProvider {
    public static final int MAX_ATTEMPTS = 8;
    public static final int MAX_NO_PROGRESS_TICKS = 80;
    /** Final active-travel bound even if a failed route keeps moving in a loop. */
    static final int MAX_APPROACH_TICKS = 20 * 60;
    public static final double DEFAULT_REACH = 4.5D;

    public enum ReceiptDisposition {
        PENDING,
        SETTLED,
        MATERIAL_DEFICIT,
        WORLD_DEFICIT,
        FOREIGN_DRIFT,
        INVALID
    }

    public record InteractionPolicy(
            boolean ignoreBuildReach,
            boolean freeBuilding,
            double reach,
            Predicate<BlockPos> hardProtected,
            Predicate<BlockPos> operationOwned,
            boolean newBuild
    ) {
        public InteractionPolicy {
            if (!Double.isFinite(reach) || reach <= 0.0D || reach > 64.0D) {
                throw new IllegalArgumentException("placement reach out of bounds");
            }
            hardProtected = Objects.requireNonNull(hardProtected, "hardProtected");
            operationOwned = Objects.requireNonNull(operationOwned, "operationOwned");
        }

        public InteractionPolicy(boolean ignoreBuildReach, boolean freeBuilding, double reach,
                                 Predicate<BlockPos> hardProtected, Predicate<BlockPos> operationOwned) {
            this(ignoreBuildReach, freeBuilding, reach, hardProtected, operationOwned, false);
        }

        public static InteractionPolicy survival() {
            return new InteractionPolicy(false, false, DEFAULT_REACH, ignored -> false, ignored -> false);
        }

        public static InteractionPolicy freeBuildingPolicy() {
            return new InteractionPolicy(false, true, DEFAULT_REACH, ignored -> false, ignored -> false);
        }
    }

    /**
     * Version-specific live payload seam.  The semantic blueprint never owns unbounded serialized metadata; a reviewed
     * 1.20.1 bridge may encode/load/decode it at this boundary and must prove the normalized value
     * after the load.  The default is fail-closed, so an absent bridge can never claim payload
     * success or silently strip a catalogued payload.
     */
    public interface PayloadRuntime {
        PayloadRuntime NONE = new PayloadRuntime() {
            @Override
            public boolean matches(BlockEntityPayloadBridge.Payload expected, BlockEntity live) {
                return expected == null;
            }

            @Override
            public boolean applyAndVerify(BlockEntityPayloadBridge.Payload expected, BlockEntity live) {
                return expected == null;
            }
        };

        boolean matches(BlockEntityPayloadBridge.Payload expected, BlockEntity live);

        boolean applyAndVerify(BlockEntityPayloadBridge.Payload expected, BlockEntity live);

        /** Rotates a reviewed semantic payload before the task freezes its oriented cell list. */
        default BlockEntityPayloadBridge.Payload rotate(
                BlockEntityPayloadBridge.Payload payload, String rotationToken) {
            return payload;
        }

        /** Adapts the reviewed 1.20.1 semantic bridge without exposing raw tags to the task root. */
        static PayloadRuntime bridge(BlockEntityPayloadBridge.Adapter adapter) {
            Objects.requireNonNull(adapter, "adapter");
            return new PayloadRuntime() {
                @Override
                public boolean matches(BlockEntityPayloadBridge.Payload payload, BlockEntity live) {
                    if (payload == null || live == null
                            || !compatible(payload, live)
                            || !BlockEntityPayloadBridge.safe(adapter, payload)) {
                        return false;
                    }
                    try {
                        return BlockEntityPayloadBridge.verify(adapter, live, payload);
                    } catch (RuntimeException unavailable) {
                        return false;
                    }
                }

                @Override
                public boolean applyAndVerify(BlockEntityPayloadBridge.Payload payload, BlockEntity live) {
                    if (payload == null || live == null
                            || !compatible(payload, live)
                            || !BlockEntityPayloadBridge.safe(adapter, payload)) {
                        return false;
                    }
                    try {
                        BlockEntityPayloadBridge.apply(adapter, live, payload);
                        live.setChanged();
                        return BlockEntityPayloadBridge.verify(adapter, live, payload);
                    } catch (RuntimeException unavailable) {
                        return false;
                    }
                }

                @Override
                public BlockEntityPayloadBridge.Payload rotate(
                        BlockEntityPayloadBridge.Payload payload, String rotationToken) {
                    if (payload == null) return null;
                    SchematicBlueprint.CardinalRotation rotation = switch (
                            Objects.requireNonNull(rotationToken, "rotationToken")
                                    .strip().toUpperCase(java.util.Locale.ROOT)) {
                        case "NORTH", "0", "R0", "DEGREES_0" ->
                                SchematicBlueprint.CardinalRotation.NORTH;
                        case "EAST", "90", "R90", "CW90", "CLOCKWISE_90" ->
                                SchematicBlueprint.CardinalRotation.EAST;
                        case "SOUTH", "180", "R180", "CW180", "CLOCKWISE_180" ->
                                SchematicBlueprint.CardinalRotation.SOUTH;
                        case "WEST", "270", "-90", "R270", "CCW90", "COUNTERCLOCKWISE_90" ->
                                SchematicBlueprint.CardinalRotation.WEST;
                        default -> throw new IllegalArgumentException("unknown cardinal rotation");
                    };
                    return BlockEntityPayloadBridge.rotate(adapter, payload, rotation);
                }

                private boolean compatible(BlockEntityPayloadBridge.Payload payload, BlockEntity live) {
                    if (!adapter.blockEntityId().equals(payload.blockEntityId())) return false;
                    net.minecraft.resources.ResourceLocation liveId =
                            BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(live.getType());
                    return liveId != null && liveId.toString().equals(payload.blockEntityId());
                }
            };
        }
    }

    public record Receipt(
            UUID operationId,
            UUID attemptId,
            BlockPos target,
            String beforeFingerprint,
            String afterFingerprint,
            int itemsBefore,
            int itemsAfter,
            boolean worldApplied,
            boolean itemDebited
    ) {
        public Receipt {
            operationId = Objects.requireNonNull(operationId, "operationId");
            attemptId = Objects.requireNonNull(attemptId, "attemptId");
            target = Objects.requireNonNull(target, "target").immutable();
            beforeFingerprint = requireFingerprint(beforeFingerprint, "beforeFingerprint");
            afterFingerprint = requireFingerprint(afterFingerprint, "afterFingerprint");
            if (itemsBefore < 0 || itemsAfter < 0) throw new IllegalArgumentException("item count negative");
        }

        /** Returns the verified inventory debit represented by this receipt. */
        public int itemUnits() {
            return itemDebited ? Math.max(0, itemsBefore - itemsAfter) : 0;
        }

        private static String requireFingerprint(String value, String field) {
            Objects.requireNonNull(value, field);
            if (value.length() < 1 || value.length() > 128) {
                throw new IllegalArgumentException(field + " out of bounds");
            }
            return value;
        }
    }

    private final BlockPos target;
    private final BlockPos support;
    private final Direction face;
    private final BlockState desired;
    private final Item item;
    private final int itemUnits;
    private final BlockEntityPayloadBridge.Payload payload;
    private final UUID operationId;
    private final InteractionPolicy policy;
    private final SchematicFaultPoint.Injector faults;
    private final PayloadRuntime payloadRuntime;
    /** Root-owned keyed attempt; null is retained for standalone legacy fixtures. */
    private final UUID requestedAttemptId;
    /** Frozen adapter-owned click/aim/secondary-use plan; never recomputed after intent begins. */
    private final VanillaPlacementRecipeResolver.InteractionPlan placementPlan;
    /** Exact current prestate chosen by the new-build root before its durable child intent. */
    private final BlockState constructionBefore;

    private String dimension;
    private UUID attemptId;
    private int attempts;
    private final PlacementProgressWatchdog progressWatchdog = new PlacementProgressWatchdog();
    private PlacementApproachTask approachTask;
    private SchematicPlacementObstruction obstructionRecovery = new SchematicPlacementObstruction();
    private java.util.function.Supplier<java.util.concurrent.CompletionStage<Boolean>> persistObstruction =
            () -> java.util.concurrent.CompletableFuture.completedFuture(true);
    private BooleanSupplier permitsObstructionEffects = () -> false;
    private boolean allowObstructionNudge;
    private int itemBaseline;
    private int outputBaseline;
    private ItemStack baselineInputStack = ItemStack.EMPTY;
    private String beforeFingerprint;
    private boolean baselineCaptured;
    private boolean interactionIssued;
    private boolean terminal;
    private boolean successful;
    private String reason = "pending";
    private Receipt receipt;
    /** Set as soon as live world/item evidence exists, before fingerprint/payload persistence. */
    private boolean effectObserved;
    private String effectAfterFingerprint;
    private boolean effectWorldApplied;
    private boolean effectItemDebited;
    private int effectItemCountBefore;
    private boolean reconciliationPending;
    /** Free-Building's detached hand is restored before returned-container custody is inserted. */
    private ItemStack freeBuildingOriginalStack = ItemStack.EMPTY;
    /** A successful exact exchange already restored/updated the real selected hand. */
    private boolean freeBuildingExchangeCommitted;

    public PlaceSchematicUnitTask(BlockPos target, BlockState desired, Item item) {
        this(target, target == null ? null : target.below(), Direction.UP, desired, item, 1,
                UUID.randomUUID(), InteractionPolicy.survival(), SchematicFaultPoint.Injector.NONE);
    }

    public PlaceSchematicUnitTask(
            BlockPos target,
            BlockPos support,
            Direction face,
            BlockState desired,
            Item item,
            int itemUnits,
            UUID operationId,
            InteractionPolicy policy,
            SchematicFaultPoint.Injector faults) {
        this(target, support, face, desired, item, itemUnits, operationId, policy, faults, null);
    }

    public PlaceSchematicUnitTask(
            BlockPos target,
            BlockPos support,
            Direction face,
            BlockState desired,
            Item item,
            int itemUnits,
            UUID operationId,
            InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            BlockEntityPayloadBridge.Payload payload) {
        this(target, support, face, desired, item, itemUnits, operationId, policy, faults, payload,
                PayloadRuntime.NONE);
    }

    public PlaceSchematicUnitTask(
            BlockPos target,
            BlockPos support,
            Direction face,
            BlockState desired,
            Item item,
            int itemUnits,
            UUID operationId,
            InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            BlockEntityPayloadBridge.Payload payload,
            PayloadRuntime payloadRuntime) {
        this(target, support, face, desired, item, itemUnits, operationId, policy, faults, payload,
                payloadRuntime, null);
    }

    public PlaceSchematicUnitTask(
            BlockPos target,
            BlockPos support,
            Direction face,
            BlockState desired,
            Item item,
            int itemUnits,
            UUID operationId,
            InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            BlockEntityPayloadBridge.Payload payload,
            PayloadRuntime payloadRuntime,
            UUID attemptId) {
        this(target, support, face, desired, item, itemUnits, operationId, policy, faults, payload,
                payloadRuntime, attemptId, null);
    }

    public PlaceSchematicUnitTask(
            BlockPos target,
            BlockPos support,
            Direction face,
            BlockState desired,
            Item item,
            int itemUnits,
            UUID operationId,
            InteractionPolicy policy,
            SchematicFaultPoint.Injector faults,
            BlockEntityPayloadBridge.Payload payload,
            PayloadRuntime payloadRuntime,
            UUID attemptId,
            VanillaPlacementRecipeResolver.InteractionPlan placementPlan) {
        this(target, support, face, desired, item, itemUnits, operationId, policy, faults, payload,
                payloadRuntime, attemptId, placementPlan, null);
    }

    public PlaceSchematicUnitTask(
            BlockPos target, BlockPos support, Direction face, BlockState desired, Item item, int itemUnits,
            UUID operationId, InteractionPolicy policy, SchematicFaultPoint.Injector faults,
            BlockEntityPayloadBridge.Payload payload, PayloadRuntime payloadRuntime, UUID attemptId,
            VanillaPlacementRecipeResolver.InteractionPlan placementPlan, BlockState constructionBefore) {
        this.target = Objects.requireNonNull(target, "target").immutable();
        this.constructionBefore = constructionBefore;
        this.placementPlan = placementPlan == null
                ? new VanillaPlacementRecipeResolver.InteractionPlan(
                        target, Objects.requireNonNull(support, "support").immutable(),
                        Objects.requireNonNull(face, "face"),
                        VanillaPlacementRecipeResolver.hit(support, face).getLocation(),
                        0.0F, 0.0F, false, List.of(target))
                : placementPlan;
        if (!this.placementPlan.target().equals(this.target)) {
            throw new IllegalArgumentException("placement plan target mismatch");
        }
        this.support = this.placementPlan.clickedPos();
        this.face = this.placementPlan.face();
        this.desired = Objects.requireNonNull(desired, "desired");
        this.item = Objects.requireNonNull(item, "item");
        if (itemUnits < 1 || itemUnits > VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT) {
            throw new IllegalArgumentException("itemUnits out of bounds");
        }
        this.itemUnits = itemUnits;
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.payload = payload;
        this.payloadRuntime = Objects.requireNonNull(payloadRuntime, "payloadRuntime");
        this.requestedAttemptId = attemptId;
    }

    @Override
    protected void onStart() {
        attempts = 0;
        progressWatchdog.reset();
        approachTask = null;
        baselineCaptured = false;
        outputBaseline = 0;
        baselineInputStack = ItemStack.EMPTY;
        beforeFingerprint = null;
        interactionIssued = false;
        terminal = false;
        successful = false;
        reason = "pending";
        receipt = null;
        effectObserved = false;
        effectAfterFingerprint = null;
        effectWorldApplied = false;
        effectItemDebited = false;
        effectItemCountBefore = 0;
        reconciliationPending = false;
        freeBuildingOriginalStack = ItemStack.EMPTY;
        freeBuildingExchangeCommitted = false;
        attemptId = requestedAttemptId == null ? UUID.randomUUID() : requestedAttemptId;
        dimension = currentDimension();
        if (controller == null || controller.getEntity() == null || controller.getWorld() == null) {
            failPlacement("context_unavailable");
            return;
        }
        if (!loaded(target) || !loaded(support)) {
            failPlacement("chunk_unloaded");
            return;
        }
        if (!loadedPreviewHalo()) {
            failPlacement("chunk_unloaded");
            return;
        }
        if (!placementProtectionClear()) {
            failPlacement("protected_target");
            return;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        if (desired.equals(live) && loadedFootprint()
                && VanillaPlacementRecipeResolver.footprintExact(controller.getWorld(), target, desired)) {
            if (!payloadExact()) {
                if (interactionIssued) {
                    settlePendingTransition();
                    return;
                }
                failPlacement("payload_mismatch");
                return;
            }
            successful = true;
            terminal = true;
            reason = "already_exact";
            return;
        }
        if (constructionBefore != null ? !constructionBefore.equals(live)
                : placementPlan.hostHandoff() != null ? !typedPreconditionMatches(live)
                : (!live.isAir() && !VanillaPlacementRecipeResolver.validProgress(
                controller.getWorld(), target, desired, live, policy.operationOwned()))) {
            failPlacement("foreign_target");
            return;
        }
        if (!policy.newBuild() && placementPlan.needsSolidSupport()
                && !controller.getWorld().getBlockState(support)
                        .isFaceSturdy(controller.getWorld(), support, face)) {
            failPlacement("unsafe_support");
            return;
        }
        // The live preview includes entity collisions. It is rechecked in onTick only after
        // the bounded obstruction gate, before inventory selection or a placement attempt.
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
        if (!loaded(target) || !loaded(support)) {
            if (interactionIssued) markReconciliationPending("chunk_unloaded");
            else failPlacement("chunk_unloaded");
            return null;
        }
        if (!loadedPreviewHalo()) {
            if (interactionIssued) markReconciliationPending("chunk_unloaded");
            else reason = "chunk_unloaded";
            return null;
        }
        if (!placementProtectionClear()) {
            if (interactionIssued) markReconciliationPending("protected_target");
            else failPlacement("protected_target");
            return null;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        if (desired.equals(live) && loadedFootprint()
                && VanillaPlacementRecipeResolver.footprintExact(controller.getWorld(), target, desired)) {
            if (!payloadExact()) {
                if (interactionIssued) settlePendingTransition();
                else failPlacement("payload_mismatch");
                return null;
            }
            ReceiptDisposition disposition = settlePendingTransition();
            if (disposition == ReceiptDisposition.SETTLED || !interactionIssued) {
                succeed("placed");
            }
            return null;
        }
        if (interactionIssued && typedStepApplied(live)) {
            ReceiptDisposition disposition = settlePendingTransition();
            if (disposition == ReceiptDisposition.SETTLED) succeed("placed");
            return null;
        }
        if (constructionBefore != null ? !constructionBefore.equals(live)
                : placementPlan.hostHandoff() != null ? !typedPreconditionMatches(live)
                : (!live.isAir() && !VanillaPlacementRecipeResolver.validProgress(
                controller.getWorld(), target, desired, live, policy.operationOwned()))) {
            if (interactionIssued) markReconciliationPending("foreign_drift");
            else failPlacement("foreign_target");
            return null;
        }
        if (interactionIssued) {
            ReceiptDisposition disposition = settlePendingTransition();
            if (disposition != ReceiptDisposition.PENDING) return null;
        }
        SchematicPlacementObstruction.Recovery recovery;
        try {
            recovery = obstructionRecovery.tick(controller, target, desired,
                    allowObstructionNudge, persistObstruction, permitsObstructionEffects);
        } catch (RuntimeException unavailable) {
            if (interactionIssued) markReconciliationPending("placement_preview_mismatch");
            else failPlacement("placement_preview_mismatch");
            return null;
        }
        if (!placementReady(recovery, this::previewMatchesLivePipeline)) return recovery.movement();
        LivingEntity entity = controller.getEntity();
        boolean approaching = needsApproach(policy, entity.getEyePosition(1.0F), target);
        progressWatchdog.observe(approaching, entity.position());
        if (progressWatchdog.exceeded(approaching, approachTask != null && approachTask.routeFailed())) {
            if (interactionIssued) markReconciliationPending("interaction_timeout");
            else failPlacement("interaction_timeout");
            return null;
        }
        if (approaching) {
            if (approachTask == null || approachTask.stopped()
                    || Double.compare(approachTask.goal.eyeHeight, entity.getEyeHeight()) != 0) {
                approachTask = new PlacementApproachTask(target, policy.reach(), entity.getEyeHeight());
            }
            setDebugState("approach_schematic_target_reach");
            return approachTask;
        }
        if (attempts >= MAX_ATTEMPTS) {
            if (interactionIssued) markReconciliationPending("interaction_denied");
            else failPlacement("interaction_denied");
            return null;
        }
        ItemStack requiredInput = placementPlan.hostHandoff() != null
                ? exactTypedInput(live) : new ItemStack(item, itemUnits);
        boolean requiresMaterial = expectedDebitUnits() > 0;
        if (!policy.freeBuilding() && requiresMaterial
                && (requiredInput.isEmpty()
                || countStack(requiredInput) < requiredInput.getCount())) {
            if (interactionIssued) markReconciliationPending("material_deficit");
            else failPlacement("material_deficit");
            return null;
        }
        if (!policy.freeBuilding() && requiresMaterial) {
            try {
                faults.at(SchematicFaultPoint.BEFORE_ITEM_TRANSFER, attemptId);
                ItemStack expected = requiredInput;
                if (expected.isEmpty() || !forceEquipExact(expected)) {
                    if (interactionIssued) markReconciliationPending("equip_failed");
                    else failPlacement("equip_failed");
                    return null;
                }
                ItemStack held = controller.getEntity().getMainHandItem();
                if (placementPlan.hostHandoff() != null
                        ? !ItemStack.isSameItemSameTags(held, expected)
                                || held.getCount() < expected.getCount()
                        : !isPristineHostStack(held, item)) {
                    if (interactionIssued) markReconciliationPending("host_stack_not_pristine");
                    else failPlacement("host_stack_not_pristine");
                    return null;
                }
                faults.at(SchematicFaultPoint.AFTER_ITEM_TRANSFER, attemptId);
            } catch (SchematicFaultPoint.InjectedFault fault) {
                if (interactionIssued) markReconciliationPending(fault.point().token());
                else failPlacement(fault.point().token());
                return null;
            } catch (RuntimeException unavailable) {
                if (interactionIssued) markReconciliationPending("equip_failed");
                else failPlacement("equip_failed");
                return null;
            }
        }

        attempts++;
        progressWatchdog.interactionAttempted();
        if (!baselineCaptured) {
            baselineInputStack = requiredInput.copy();
            itemBaseline = countStack(baselineInputStack);
            outputBaseline = countStack(expectedOutputStack());
            baselineCaptured = true;
        }
        try {
            if (!loadedPreviewHalo()) {
                if (interactionIssued) markReconciliationPending("chunk_unloaded");
                else reason = "chunk_unloaded";
                return null;
            }
            if (!placementProtectionClear()) {
                if (interactionIssued) markReconciliationPending("protected_target");
                else failPlacement("protected_target");
                return null;
            }
            faults.at(SchematicFaultPoint.BEFORE_ITEM_DEBIT, attemptId);
            beforeFingerprint = fingerprint(live);
            faults.at(SchematicFaultPoint.BEFORE_USE_ON, attemptId);
            // The intent fence is set immediately before entering vanilla. Any exception after
            // this line is reconciled from live world/item state instead of being terminalized.
            interactionIssued = true;
            InteractionResult result = interactNormally();
            faults.at(SchematicFaultPoint.AFTER_USE_ON, attemptId);
            faults.at(SchematicFaultPoint.AFTER_ITEM_DEBIT, attemptId);
            if (result != null && result.consumesAction()) {
                controller.getEntity().swing(InteractionHand.MAIN_HAND);
            }
            setDebugState("schematic_place_attempt_" + attempts);
        } catch (SchematicFaultPoint.InjectedFault fault) {
            reason = boundedReason(fault.point().token());
            if (!interactionIssued) failPlacement(fault.point().token());
            else markReconciliationPending(fault.point().token());
        } catch (RuntimeException unavailable) {
            if (!interactionIssued) failPlacement("use_on_failed");
            else markReconciliationPending("use_on_pending_reconcile");
        }
        return null;
    }

    /** Shared by the live gate and deterministic obstruction-to-clear lifecycle fixtures. */
    boolean placementReady(SchematicPlacementObstruction.Recovery recovery, BooleanSupplier preview) {
        if (terminal) return false;
        if (recovery.waiting()) {
            reason = recovery.reason();
            if (recovery.failed()) {
                if (interactionIssued) markReconciliationPending(recovery.reason());
                else failPlacement(recovery.reason());
            }
            return false;
        }
        if (!preview.getAsBoolean()) {
            if (interactionIssued) markReconciliationPending("placement_preview_mismatch");
            else failPlacement("placement_preview_mismatch");
            return false;
        }
        return true;
    }

    /** Reconciles the one issued world/item effect from live state; no receipt is guessed. */
    public ReceiptDisposition settlePendingTransition() {
        if (terminal) return successful ? ReceiptDisposition.SETTLED : ReceiptDisposition.INVALID;
        if (!interactionIssued || controller == null || controller.getWorld() == null) {
            return ReceiptDisposition.PENDING;
        }
        if (!loaded(target)) {
            markReconciliationPending("chunk_unloaded");
            return ReceiptDisposition.PENDING;
        }
        if (!loadedPreviewHalo()) {
            markReconciliationPending("chunk_unloaded");
            return ReceiptDisposition.PENDING;
        }
        if (receipt != null) {
            effectObserved = false;
            effectAfterFingerprint = null;
            effectWorldApplied = false;
            effectItemDebited = false;
            effectItemCountBefore = 0;
            reconciliationPending = false;
            successful = true;
            terminal = true;
            reason = "placed";
            return ReceiptDisposition.SETTLED;
        }
        BlockState live = controller.getWorld().getBlockState(target);
        ItemStack inputProbe = baselineInputStack.isEmpty() ? new ItemStack(item) : baselineInputStack;
        int after = countStack(inputProbe);
        ItemStack outputProbe = expectedOutputStack();
        int outputAfter = countStack(outputProbe);
        boolean worldApplied = loadedFootprint() && placementFootprintApplied(live);
        int debitUnits = expectedDebitUnits();
        boolean itemDebited = policy.freeBuilding() || after == itemBaseline - debitUnits;
        boolean outputReturned = outputProbe.isEmpty()
                || outputAfter == outputBaseline + outputProbe.getCount();
        effectWorldApplied = worldApplied;
        effectItemDebited = itemDebited;
        effectItemCountBefore = baselineCaptured ? itemBaseline : after;
        if (worldApplied) {
            // Retain split-effect authority before any fingerprint, payload, or receipt callback
            // can throw.  A transient restart can therefore classify the live world and inventory.
            effectObserved = true;
            effectAfterFingerprint = fingerprint(live);
        } else if (itemDebited && !policy.freeBuilding()) {
            // Preserve the opposite split effect as well; recovery must see the debit even when
            // the world side is still absent or unloaded.
            effectObserved = true;
            effectAfterFingerprint = fingerprint(live);
        }
        if (worldApplied && itemDebited && outputReturned) {
            String afterFingerprint = fingerprint(live);
            if ("state_fingerprint_unavailable".equals(afterFingerprint)) {
                reason = "fingerprint_unavailable_pending";
                return ReceiptDisposition.PENDING;
            }
            if (payload != null && !applyAndVerifyPayload()) {
                reason = reason.startsWith("before_") || reason.startsWith("after_")
                        ? reason : "payload_apply_pending";
                return ReceiptDisposition.PENDING;
            }
            try {
                String before = beforeFingerprint == null ? fingerprint(live) : beforeFingerprint;
                if ("state_fingerprint_unavailable".equals(before)) {
                    reason = "fingerprint_unavailable_pending";
                    return ReceiptDisposition.PENDING;
                }
                faults.at(SchematicFaultPoint.BEFORE_RECEIPT_PERSIST, attemptId);
                receipt = new Receipt(operationId, attemptId, target,
                        before,
                        afterFingerprint, itemBaseline, after, true, !policy.freeBuilding());
                faults.at(SchematicFaultPoint.AFTER_RECEIPT_PERSIST, attemptId);
            } catch (SchematicFaultPoint.InjectedFault fault) {
                reason = boundedReason(fault.point().token());
                return ReceiptDisposition.PENDING;
            }
            effectObserved = false;
            effectAfterFingerprint = null;
            effectWorldApplied = false;
            effectItemDebited = false;
            effectItemCountBefore = 0;
            reconciliationPending = false;
            successful = true;
            terminal = true;
            reason = "placed";
            return ReceiptDisposition.SETTLED;
        }
        if (worldApplied && itemDebited && !outputReturned) {
            markReconciliationPending("output_container_missing");
            return ReceiptDisposition.MATERIAL_DEFICIT;
        }
        if (worldApplied) {
            markReconciliationPending("world_applied_without_item_debit");
            return ReceiptDisposition.WORLD_DEFICIT;
        }
        if (!policy.freeBuilding() && after < itemBaseline) {
            markReconciliationPending("item_debited_without_world");
            return ReceiptDisposition.MATERIAL_DEFICIT;
        }
        if (placementPlan.hostHandoff() != null && typedPreconditionMatches(live)) {
            // A typed host can legitimately remain non-air when vanilla rejected the use or an
            // exception happened before its world mutation.  Preserve the frozen next step for a
            // retry; only an observation outside that exact handoff is foreign drift.
            return ReceiptDisposition.PENDING;
        }
        if (!live.isAir()) {
            markReconciliationPending("foreign_drift");
            return ReceiptDisposition.FOREIGN_DRIFT;
        }
        return ReceiptDisposition.PENDING;
    }

    private InteractionResult interactNormally() {
        LivingEntity entity = Objects.requireNonNull(controller.getEntity(), "entity");
        BlockHitResult hit = VanillaPlacementRecipeResolver.hit(
                placementPlan.clickedPos(), placementPlan.face(), placementPlan.hitLocation());
        float oldYaw = entity.getYRot();
        float oldPitch = entity.getXRot();
        boolean oldSecondary = entity.isShiftKeyDown();
        ItemStack original = null;
        if (policy.freeBuilding()) {
            // Free Building waives acquisition/debit, but still uses the ordinary useOn path. A
            // detached synthetic stack makes an empty inventory legal and is restored even when
            // vanilla mutates/throws after the world side effect.
            original = entity.getItemInHand(InteractionHand.MAIN_HAND).copy();
            freeBuildingOriginalStack = original.copy();
            freeBuildingExchangeCommitted = false;
            ItemStack typedInput = exactTypedInput(controller.getWorld().getBlockState(target));
            entity.setItemInHand(InteractionHand.MAIN_HAND,
                    typedInput.isEmpty() ? new ItemStack(item, itemUnits) : typedInput);
        }
        try {
            entity.setShiftKeyDown(placementPlan.secondaryUse());
            // The resolver froze these angles with the predicted hit.  Recomputing from the
            // post-approach eye position would silently change stairs/chest/attached orientation.
            entity.setYRot(placementPlan.yaw());
            entity.setXRot(placementPlan.pitch());
            if (placementPlan.hostHandoff() != null) {
                return interactTyped(entity, hit);
            }
            return LivingEntityPlacementContext.withEntity(entity, () -> {
                // Schematic preview models BlockItem.useOn only. Calling the generic manager first
                // would let an interactive support block (button, container, trapdoor, etc.)
                // mutate outside the frozen footprint before the item is used. Route both ordinary
                // and secondary plans through the scoped item-only context.
                return useItemWithoutSupportUse(entity, hit, placementPlan.secondaryUse());
            });
        } finally {
            // A placement can throw after BlockPlaceContext has consulted entity orientation. Restore
            // both values on every boundary; the next task must inherit no schematic-facing state.
            entity.setYRot(oldYaw);
            entity.setXRot(oldPitch);
            entity.setShiftKeyDown(oldSecondary);
            if (original != null) {
                ItemStack current = entity.getItemInHand(InteractionHand.MAIN_HAND);
                ItemStack finalHand = finalFreeBuildingHand(
                        original, current, freeBuildingExchangeCommitted);
                if (finalHand != current) {
                    entity.setItemInHand(InteractionHand.MAIN_HAND, finalHand);
                }
            }
        }
    }

    private InteractionResult interactTyped(LivingEntity entity, BlockHitResult hit) {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        if (host == null || controller == null || controller.getWorld() == null) {
            return InteractionResult.FAIL;
        }
        BlockState observed = controller.getWorld().getBlockState(target);
        VanillaPlacementRecipeResolver.PlacementExecutionView view =
                exactTypedView(observed).orElse(null);
        if (view == null || !observed.equals(view.expectedBefore())) return InteractionResult.FAIL;
        ItemStack expectedInput = view.remainingInputUnits() > 0
                ? view.nextInput() : ItemStack.EMPTY;
        ItemStack held = entity.getItemInHand(InteractionHand.MAIN_HAND);
        if (!expectedInput.isEmpty()
                && (!ItemStack.isSameItemSameTags(held, expectedInput)
                || held.getCount() < expectedInput.getCount())) {
            return InteractionResult.FAIL;
        }
        if (host.isCrop()) {
            boolean changed = controller.getWorld().setBlock(target, view.expectedAfter(), Block.UPDATE_ALL);
            return changed && view.expectedAfter().equals(controller.getWorld().getBlockState(target))
                    ? InteractionResult.SUCCESS : InteractionResult.FAIL;
        }
        if (host.isFluid()) {
            return interactFluid(entity, hit, expectedInput, view);
        }
        if (host.isPotted() || host.isCauldron()) {
            if (host.isPotted()) {
                return interactPotted(entity, expectedInput, host.potted());
            }
            return interactCauldron(entity, expectedInput, host.cauldron().action());
        }
        if (host.isCompound()) {
            VanillaPlacementRecipeResolver.CompoundCauldronStep step =
                    host.compound().nextStep().orElse(null);
            if (step == null) return InteractionResult.FAIL;
            return switch (step.kind()) {
                case HOST_PLACEMENT -> useItemWithoutSupportUse(entity, hit, placementPlan.secondaryUse());
                case CAULDRON_INTERACTION -> step.hostTransfer()
                        .map(transfer -> interactCauldron(entity, expectedInput,
                                new VanillaPlacementRecipeResolver.CauldronActionPlan(
                                        step.observedState(), step.resultingState(), transfer)))
                        .orElse(InteractionResult.FAIL);
            };
        }
        return InteractionResult.FAIL;
    }

    private InteractionResult interactPotted(
            LivingEntity entity,
            ItemStack expectedInput,
            VanillaPlacementRecipeResolver.PottedInsertPlan potted) {
        if (potted == null || !canExactExchange(expectedInput, ItemStack.EMPTY)) {
            return InteractionResult.FAIL;
        }
        BlockState observed = controller.getWorld().getBlockState(target);
        if (!observed.equals(potted.expectedHost())) return InteractionResult.FAIL;
        if (!controller.getWorld().setBlock(target, potted.expectedFinal(), Block.UPDATE_ALL)
                || !potted.expectedFinal().equals(controller.getWorld().getBlockState(target))) {
            return InteractionResult.FAIL;
        }
        controller.getWorld().gameEvent(entity, GameEvent.BLOCK_CHANGE, target);
        return exchangeExact(expectedInput, ItemStack.EMPTY)
                ? InteractionResult.sidedSuccess(controller.getWorld().isClientSide)
                : InteractionResult.FAIL;
    }

    private InteractionResult interactCauldron(
            LivingEntity entity,
            ItemStack expectedInput,
            VanillaPlacementRecipeResolver.CauldronActionPlan action) {
        if (action == null) return InteractionResult.FAIL;
        ItemStack output = transferStack(action.transfer().outputItemId(),
                action.transfer().outputVariant(), action.transfer().outputCount());
        if (!canExactExchange(expectedInput, output)) return InteractionResult.FAIL;
        BlockState observed = controller.getWorld().getBlockState(target);
        if (!observed.equals(action.observedState())) return InteractionResult.FAIL;
        SoundEvent sound = cauldronEmptySound(expectedInput.getItem());
        if (sound == null || !controller.getWorld().setBlockAndUpdate(target, action.resultingState())
                || !action.resultingState().equals(controller.getWorld().getBlockState(target))) {
            return InteractionResult.FAIL;
        }
        controller.getWorld().playSound(null, target, sound, SoundSource.BLOCKS, 1.0F, 1.0F);
        controller.getWorld().gameEvent(null, GameEvent.FLUID_PLACE, target);
        return exchangeExact(expectedInput, output)
                ? InteractionResult.sidedSuccess(controller.getWorld().isClientSide)
                : InteractionResult.FAIL;
    }

    private InteractionResult interactFluid(
            LivingEntity entity,
            BlockHitResult hit,
            ItemStack expectedInput,
            VanillaPlacementRecipeResolver.PlacementExecutionView view) {
        ItemStack held = entity.getItemInHand(InteractionHand.MAIN_HAND);
        if (!(held.getItem() instanceof DispensibleContainerItem container)) {
            return InteractionResult.FAIL;
        }
        String outputVariant = placementPlan.hostHandoff().fluid().transfer().outputVariant();
        ItemStack output = transferStack(view.outputContainer(), outputVariant, view.outputContainerCount());
        if (!canExactExchange(expectedInput, output)) return InteractionResult.FAIL;
        Player player = entity instanceof Player value ? value : null;
        if (!container.emptyContents(player, controller.getWorld(), target, hit)) {
            return InteractionResult.FAIL;
        }
        container.checkExtraContent(player, controller.getWorld(), held, target);
        return exchangeExact(expectedInput, output)
                ? InteractionResult.sidedSuccess(controller.getWorld().isClientSide)
                : InteractionResult.FAIL;
    }

    static SoundEvent cauldronEmptySound(Item input) {
        if (input == Items.POTION) return SoundEvents.BOTTLE_EMPTY;
        if (input == Items.WATER_BUCKET) return SoundEvents.BUCKET_EMPTY;
        if (input == Items.LAVA_BUCKET) return SoundEvents.BUCKET_EMPTY_LAVA;
        if (input == Items.POWDER_SNOW_BUCKET) return SoundEvents.BUCKET_EMPTY_POWDER_SNOW;
        return null;
    }

    private Optional<VanillaPlacementRecipeResolver.PlacementExecutionView> exactTypedView(
            BlockState observed) {
        if (placementPlan.hostHandoff() == null) return Optional.empty();
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        BlockState goal = host.isCompound() ? host.compound().desiredState() : desired;
        return new VanillaPlacementRecipeResolver().frozenExecutionView(placementPlan, goal, observed)
                .filter(view -> !policy.newBuild() || view.expectedAfter().equals(desired));
    }

    private ItemStack exactTypedInput(BlockState observed) {
        return exactTypedView(observed)
                .filter(view -> view.remainingInputUnits() > 0)
                .map(VanillaPlacementRecipeResolver.PlacementExecutionView::nextInput)
                .orElse(ItemStack.EMPTY);
    }

    private boolean typedPreconditionMatches(BlockState observed) {
        return placementPlan.hostHandoff() == null
                || desired.equals(observed) || exactTypedView(observed).isPresent();
    }

    private boolean typedStepApplied(BlockState live) {
        return placementPlan.hostHandoff() != null
                && exactTypedView(live).isEmpty()
                && live.equals(typedExpectedAfter());
    }

    private BlockState typedExpectedAfter() {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        if (host == null) return desired;
        if (host.isPotted()) return host.potted().expectedFinal();
        if (host.isCauldron()) return host.cauldron().action().resultingState();
        if (host.isFluid()) return host.fluid().expectedFinal();
        if (host.isCrop()) return host.crop().desiredState();
        return host.compound().nextStep().map(
                VanillaPlacementRecipeResolver.CompoundCauldronStep::resultingState).orElse(desired);
    }

    /**
     * Vanilla suppresses the clicked block's use callback while sneaking unless it explicitly
     * bypasses sneak-use.  The generic living-entity interaction manager cannot see that policy,
     * so every schematic placement invokes the item directly and cannot toggle a container or
     * mutate a support block outside the frozen footprint.
     */
    private InteractionResult useItemWithoutSupportUse(
            LivingEntity entity, BlockHitResult hit, boolean secondaryUse) {
        final net.minecraft.world.entity.player.Player vanillaPlayer =
                entity instanceof net.minecraft.world.entity.player.Player player ? player : null;
        ItemStack stack = entity.getItemInHand(InteractionHand.MAIN_HAND);
        net.minecraft.world.item.context.UseOnContext context =
                new net.minecraft.world.item.context.UseOnContext(
                        entity.level(), vanillaPlayer, InteractionHand.MAIN_HAND, stack, hit) {
                    @Override
                    public Direction getHorizontalDirection() {
                        return vanillaPlayer != null ? super.getHorizontalDirection()
                                : Direction.fromYRot(entity.getYRot());
                    }

                    @Override
                    public float getRotation() {
                        return vanillaPlayer != null ? super.getRotation() : entity.getYRot();
                    }

                    @Override
                    public boolean isSecondaryUseActive() {
                        return secondaryUse;
                    }
                };
        return stack.useOn(context);
    }

    private boolean previewMatchesLivePipeline() {
        if (controller == null || controller.getWorld() == null || controller.getEntity() == null) return false;
        if (policy.newBuild()) return true;
        try {
            if (placementPlan.hostHandoff() != null) {
                return exactTypedView(controller.getWorld().getBlockState(target)).isPresent();
            }
            for (BlockPos position : VanillaPlacementRecipeResolver.previewReadHalo(
                    target, desired, placementPlan.clickedPos())) {
                if (!loaded(position)) return false;
            }
            ItemStack stack = new ItemStack(item, Math.max(1, itemUnits));
            return new VanillaPlacementRecipeResolver()
                    .preview(controller.getWorld(), controller.getEntity(), stack,
                            VanillaPlacementRecipeResolver.hit(placementPlan.clickedPos(),
                                    placementPlan.face(), placementPlan.hitLocation()),
                            placementPlan.yaw(), placementPlan.pitch(), placementPlan.secondaryUse())
                    .map(predicted -> predicted.equals(desired)
                            || VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                            controller.getWorld(), target, desired, predicted, policy.operationOwned()))
                    .orElse(false);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean loadedFootprint() {
        if (!VanillaPlacementRecipeResolver.footprint(target, desired).stream().allMatch(this::loaded)) {
            return false;
        }
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        if (host == null) return true;
        List<BlockPos> typed = host.isFluid() ? host.fluid().mutationFootprint()
                : host.isCrop() ? host.crop().mutationFootprint() : List.of(target);
        return typed.stream().allMatch(this::loaded);
    }

    private boolean placementFootprintApplied(BlockState live) {
        if (placementPlan.hostHandoff() != null) return typedWorldApplied(live);
        return VanillaPlacementRecipeResolver.footprintExact(controller.getWorld(), target, desired)
                || VanillaPlacementRecipeResolver.neighborDerivedPredecessor(
                controller.getWorld(), target, desired, live, policy.operationOwned());
    }

    private boolean loadedPreviewHalo() {
        return controller != null && controller.getWorld() != null
                && VanillaPlacementRecipeResolver.previewReadHalo(
                         target, desired, placementPlan.clickedPos()).stream().allMatch(this::loaded);
    }

    /** Read-only halo is fenced separately; only exact live mutation cells require write authority. */
    private boolean placementProtectionClear() {
        if (controller == null || controller.getWorld() == null) return false;
        if (!policy.newBuild() && VanillaPlacementRecipeResolver.isUnboundedPlacementPropagation(desired)) return false;
        List<BlockPos> readHalo = VanillaPlacementRecipeResolver.previewReadHalo(
                target, desired, placementPlan.clickedPos());
        if (!policy.newBuild() && !VanillaPlacementRecipeResolver.livePropagationSafe(
                controller.getWorld(), readHalo, this::loaded)) {
            return false;
        }
        if (!policy.newBuild() && !VanillaPlacementRecipeResolver.listenerFenceSafe(
                controller.getWorld(), target, this::loaded, position ->
                        !policy.hardProtected().test(position) || policy.operationOwned().test(position))) {
            return false;
        }
        try {
            if (!policy.newBuild() && !VanillaPlacementRecipeResolver.liveMutationClosureSafe(
                    controller.getWorld(), target, desired, this::loaded)) return false;
            for (BlockPos position : VanillaPlacementRecipeResolver.liveMutationFootprint(
                    controller.getWorld(), target, desired, this::loaded, policy.newBuild())) {
                if (policy.hardProtected().test(position) && !policy.operationOwned().test(position)) {
                    return false;
                }
            }
            VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
            if (host != null) {
                List<BlockPos> typedFootprint = host.isFluid() ? host.fluid().mutationFootprint()
                        : host.isCrop() ? host.crop().mutationFootprint() : List.of(target);
                for (BlockPos position : typedFootprint) {
                    if (!loaded(position)
                            || (policy.hardProtected().test(position)
                            && !policy.operationOwned().test(position))) return false;
                }
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
        return true;
    }

    private boolean typedWorldApplied(BlockState live) {
        if (live == null || placementPlan.hostHandoff() == null) return false;
        return live.equals(typedExpectedAfter());
    }

    private int expectedDebitUnits() {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        if (host == null) return itemUnits;
        if (host.isCrop()) return host.crop().debitUnits();
        if (host.isPotted()) return host.potted().inputUnits();
        if (host.isCauldron()) return host.cauldron().action().transfer().inputCount();
        if (host.isFluid()) return host.fluid().transfer().inputCount();
        return host.compound().nextStep().map(step -> step.inputTemplate().getCount()).orElse(0);
    }

    private Item expectedOutputItem() {
        return expectedOutputStack().getItem();
    }

    private int expectedOutputCount() {
        ItemStack output = expectedOutputStack();
        return output.isEmpty() ? 0 : output.getCount();
    }

    private ItemStack expectedOutputStack() {
        VanillaPlacementRecipeResolver.HostInteractionPlan host = placementPlan.hostHandoff();
        if (host == null) return ItemStack.EMPTY;
        if (host.isCauldron()) {
            VanillaPlacementRecipeResolver.ActionTransfer transfer = host.cauldron().action().transfer();
            return transferStack(transfer.outputItemId(), transfer.outputVariant(), transfer.outputCount());
        }
        if (host.isFluid()) {
            VanillaPlacementRecipeResolver.ActionTransfer transfer = host.fluid().transfer();
            return transferStack(transfer.outputItemId(), transfer.outputVariant(), transfer.outputCount());
        }
        if (host.isCompound()) {
            return host.compound().nextStep().map(step -> transferStack(
                    step.outputItem(), step.outputVariant(), step.outputCount()))
                    .orElse(ItemStack.EMPTY);
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack transferStack(String itemId, String variant, int count) {
        return transferStack(outputItem(itemId), variant, count);
    }

    private static ItemStack transferStack(Item output, String variant, int count) {
        if (output == null || output == Items.AIR || count < 1) return ItemStack.EMPTY;
        ItemStack stack = VanillaPlacementRecipeResolver.stackForVariant(output, variant);
        stack.setCount(count);
        return stack;
    }

    private static Item outputItem(String id) {
        try {
            net.minecraft.resources.ResourceLocation key = net.minecraft.resources.ResourceLocation.tryParse(id);
            return key == null || !BuiltInRegistries.ITEM.containsKey(key)
                    ? net.minecraft.world.item.Items.AIR : BuiltInRegistries.ITEM.get(key);
        } catch (RuntimeException unavailable) {
            return net.minecraft.world.item.Items.AIR;
        }
    }

    private void markReconciliationPending(String nextReason) {
        reconciliationPending = true;
        reason = boundedReason(nextReason);
    }

    private static boolean isPristineHostStack(ItemStack stack, Item expectedItem) {
        if (stack == null || stack.isEmpty() || stack.getItem() != expectedItem
                || stack.getTag() != null || stack.isEnchanted() || stack.hasCustomHoverName()) {
            return false;
        }
        return ItemStack.isSameItemSameTags(stack, new ItemStack(expectedItem));
    }

    /** Equips the exact frozen stack, including potion/component identity; item-only selection is not enough. */
    private boolean forceEquipExact(ItemStack expected) {
        if (controller == null || controller.getEntity() == null || expected == null || expected.isEmpty()) {
            return false;
        }
        try {
            LivingEntityInventory inventory = ((IInventoryProvider) controller.getEntity()).getLivingInventory();
            ItemStack held = inventory.getMainHandStack();
            if (ItemStack.isSameItemSameTags(held, expected) && held.getCount() >= expected.getCount()) {
                return true;
            }
            for (int slot = 0; slot < inventory.main.size(); slot++) {
                ItemStack candidate = inventory.getItem(slot);
                if (!ItemStack.isSameItemSameTags(candidate, expected)
                        || candidate.getCount() < expected.getCount()) continue;
                if (slot < LivingEntityInventory.getHotbarSize()) {
                    inventory.selectedSlot = slot;
                } else {
                    ItemStack displaced = inventory.getMainHandStack();
                    inventory.setItem(inventory.selectedSlot, candidate);
                    inventory.setItem(slot, displaced);
                }
                ItemStack equipped = inventory.getMainHandStack();
                return ItemStack.isSameItemSameTags(equipped, expected)
                        && equipped.getCount() >= expected.getCount();
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
        return false;
    }

    private int countStack(ItemStack targetStack) {
        try {
            if (targetStack == null || targetStack.isEmpty()
                    || controller == null || controller.getEntity() == null
                    || !(controller.getEntity() instanceof IInventoryProvider provider)) {
                return 0;
            }
            return exactStackCount(provider.getLivingInventory().main, targetStack);
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    static int exactStackCount(Iterable<ItemStack> stacks, ItemStack targetStack) {
        if (stacks == null || targetStack == null || targetStack.isEmpty()) return 0;
        int total = 0;
        for (ItemStack stack : stacks) {
            if (stack != null && !stack.isEmpty()
                    && ItemStack.isSameItemSameTags(stack, targetStack)) {
                total += stack.getCount();
            }
        }
        return Math.max(0, total);
    }

    static boolean canInsertExact(
            Iterable<ItemStack> stacks,
            ItemStack input,
            ItemStack output,
            boolean debitInput,
            int inventoryMaxStackSize) {
        if (output == null || output.isEmpty() || output.getCount() < 1
                || inventoryMaxStackSize < 1) return output == null || output.isEmpty();
        int remaining = output.getCount();
        for (ItemStack stack : stacks) {
            ItemStack existing = stack == null ? ItemStack.EMPTY : stack;
            int projected = existing.isEmpty() ? 0 : existing.getCount();
            if (debitInput && input != null && !input.isEmpty()
                    && ItemStack.isSameItemSameTags(existing, input)) {
                projected = Math.max(0, projected - input.getCount());
            }
            int capacity = 0;
            int max = Math.min(output.getMaxStackSize(), inventoryMaxStackSize);
            if (projected == 0) {
                capacity = max;
            } else if (ItemStack.isSameItemSameTags(existing, output)) {
                capacity = Math.max(0, max - projected);
            }
            remaining -= capacity;
            if (remaining <= 0) return true;
        }
        return false;
    }

    private boolean canExactExchange(ItemStack input, ItemStack output) {
        try {
            if (!policy.freeBuilding() && input != null && !input.isEmpty()) {
                ItemStack held = controller.getEntity().getItemInHand(InteractionHand.MAIN_HAND);
                if (!ItemStack.isSameItemSameTags(held, input) || held.getCount() < input.getCount()) {
                    return false;
                }
            }
            if (output == null || output.isEmpty()) return true;
            if (!(controller.getEntity() instanceof IInventoryProvider provider)) return false;
            LivingEntityInventory inventory = provider.getLivingInventory();
            Iterable<ItemStack> projectedInventory = inventory.main;
            if (policy.freeBuilding() && input != null && !input.isEmpty()
                    && ItemStack.isSameItemSameTags(inventory.getMainHandStack(), input)
                    && inventory.selectedSlot >= 0 && inventory.selectedSlot < inventory.main.size()) {
                java.util.ArrayList<ItemStack> projected = new java.util.ArrayList<>(inventory.main);
                projected.set(inventory.selectedSlot, freeBuildingOriginalStack.copy());
                projectedInventory = projected;
            }
            return canInsertExact(projectedInventory, input, output, !policy.freeBuilding(),
                    inventory.getMaxStackSize());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean exchangeExact(ItemStack input, ItemStack output) {
        try {
            if (!(controller.getEntity() instanceof IInventoryProvider provider)) return false;
            LivingEntityInventory inventory = provider.getLivingInventory();
            if (policy.freeBuilding()) {
                controller.getEntity().setItemInHand(InteractionHand.MAIN_HAND,
                        freeBuildingOriginalStack.copy());
            }
            if (!canExactExchange(input, output)) return false;
            if (!policy.freeBuilding() && input != null && !input.isEmpty()) {
                ItemStack held = controller.getEntity().getItemInHand(InteractionHand.MAIN_HAND);
                if (!ItemStack.isSameItemSameTags(held, input) || held.getCount() < input.getCount()) {
                    return false;
                }
                held.shrink(input.getCount());
            }
            if (output != null && !output.isEmpty()) {
                ItemStack remainder = output.copy();
                if (!inventory.insertStack(remainder) || !remainder.isEmpty()) return false;
            }
            if (policy.freeBuilding()) freeBuildingExchangeCommitted = true;
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Pure regression seam: a committed returned-container exchange owns the selected hand. */
    static ItemStack finalFreeBuildingHand(
            ItemStack original, ItemStack current, boolean exchangeCommitted) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(current, "current");
        return exchangeCommitted ? current : original.copy();
    }

    private void aim(LivingEntity entity, Vec3 point) {
        Vec3 delta = point.subtract(entity.getEyePosition(1.0F));
        double horizontal = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
        entity.setYRot((float) Math.toDegrees(Math.atan2(-delta.x, delta.z)));
        entity.setXRot((float) Math.toDegrees(-Math.atan2(delta.y, horizontal)));
    }

    public static boolean withinReach(LivingEntity entity, BlockPos target, double reach) {
        return withinReach(Objects.requireNonNull(entity, "entity").getEyePosition(1.0F), target, reach);
    }

    static boolean withinReach(Vec3 eye, BlockPos target, double reach) {
        Objects.requireNonNull(eye, "eye");
        return distanceToTargetSquared(eye.x, eye.y, eye.z, target) <= reach * reach;
    }

    static boolean needsApproach(InteractionPolicy policy, Vec3 eye, BlockPos target) {
        return !policy.ignoreBuildReach() && !withinReach(eye, target, policy.reach());
    }

    private static double distanceToTargetSquared(double x, double y, double z, BlockPos target) {
        Objects.requireNonNull(target, "target");
        double dx = clampDistance(x, target.getX(), target.getX() + 1.0D);
        double dy = clampDistance(y, target.getY(), target.getY() + 1.0D);
        double dz = clampDistance(z, target.getZ(), target.getZ() + 1.0D);
        return dx * dx + dy * dy + dz * dz;
    }

    /** Every eye position in an accepted feet cell satisfies the actual placement reach rule. */
    static final class PlacementReachGoal implements Goal {
        private final BlockPos target;
        private final double reach;
        private final double eyeHeight;

        PlacementReachGoal(BlockPos target, double reach, double eyeHeight) {
            this.target = target.immutable();
            this.reach = reach;
            this.eyeHeight = eyeHeight;
        }

        private double farthestEyeDistanceSquared(int x, int y, int z) {
            return distanceToTargetSquared(
                    farthest(x, x + 1.0D, target.getX() + 0.5D),
                    farthest(y + eyeHeight, y + 1.0D + eyeHeight, target.getY() + 0.5D),
                    farthest(z, z + 1.0D, target.getZ() + 0.5D), target);
        }

        private static double farthest(double min, double max, double center) {
            return center - min > max - center ? min : max;
        }

        @Override public boolean isInGoal(int x, int y, int z) {
            return farthestEyeDistanceSquared(x, y, z) <= reach * reach;
        }

        @Override public double heuristic(int x, int y, int z) {
            return Math.max(0.0D, Math.sqrt(farthestEyeDistanceSquared(x, y, z)) - reach);
        }
    }

    /** Reuses route-failure detection, input cleanup, and the non-destructive break-setting guard. */
    static final class PlacementApproachTask extends ApproachNearBlockPosTask {
        private final PlacementReachGoal goal;
        private boolean allowPlaceCaptured;
        private boolean savedAllowPlace;

        PlacementApproachTask(BlockPos target, double reach, double eyeHeight) {
            super(target, 1, true);
            goal = new PlacementReachGoal(target, reach, eyeHeight);
        }

        @Override protected Goal newGoal(PlayerEngineController mod) { return goal; }

        // SafeRandomShimmyTask forces CLICK_LEFT independently of Baritone's allowBreak setting.
        // The placement watchdog bounds this blocked route without an unowned world mutation.
        @Override protected Task getFenceUnstuckTask() { return null; }

        @Override public boolean isFinished() {
            return routeFailed() || (controller != null && controller.getEntity() != null
                    && withinReach(controller.getEntity(), goal.target, goal.reach));
        }

        @Override protected void onStart() {
            savedAllowPlace = controller.getBaritoneSettings().allowPlace.get();
            allowPlaceCaptured = true;
            controller.getBaritoneSettings().allowPlace.set(false);
            try {
                super.onStart();
            } catch (RuntimeException failure) {
                restoreAllowPlace();
                throw failure;
            }
        }

        @Override protected void onStop(Task interruptTask) {
            try {
                super.onStop(interruptTask);
            } finally {
                restoreAllowPlace();
            }
        }

        @Override public void reset() {
            restoreAllowPlace();
            super.reset();
        }

        private void restoreAllowPlace() {
            if (allowPlaceCaptured && controller != null) {
                controller.getBaritoneSettings().allowPlace.set(savedAllowPlace);
                allowPlaceCaptured = false;
            }
        }

        @Override protected boolean isEqual(Task other) {
            return other instanceof PlacementApproachTask task && super.isEqual(task)
                    && Double.compare(goal.reach, task.goal.reach) == 0
                    && Double.compare(goal.eyeHeight, task.goal.eyeHeight) == 0;
        }

        @Override protected String toDebugString() {
            return "ApproachSchematicTargetReach:" + goal.target.toShortString();
        }
    }

    /** Travel progress cannot spend the interaction budget, and neither phase can wait forever. */
    static final class PlacementProgressWatchdog {
        private Vec3 movementAnchor;
        private int stalledApproachTicks;
        private int approachTicks;
        private int interactionTicks;

        void reset() {
            movementAnchor = null;
            stalledApproachTicks = 0;
            approachTicks = 0;
            interactionTicks = 0;
        }

        void observe(boolean approaching, Vec3 feet) {
            if (!approaching) {
                movementAnchor = null;
                stalledApproachTicks = 0;
                interactionTicks = Math.min(MAX_NO_PROGRESS_TICKS + 1, interactionTicks + 1);
                return;
            }
            approachTicks = Math.min(MAX_APPROACH_TICKS, approachTicks + 1);
            // Accumulate slow movement as well as detours; sub-block jitter alone is not progress.
            if (movementAnchor == null || movementAnchor.distanceToSqr(feet) >= 0.25D * 0.25D) {
                movementAnchor = feet;
                stalledApproachTicks = 0;
            } else {
                stalledApproachTicks = Math.min(MAX_NO_PROGRESS_TICKS + 1, stalledApproachTicks + 1);
            }
        }

        void interactionAttempted() { interactionTicks = 0; }

        boolean exceeded(boolean approaching, boolean routeFailed) {
            return approaching
                    ? routeFailed || stalledApproachTicks > MAX_NO_PROGRESS_TICKS
                            || approachTicks >= MAX_APPROACH_TICKS
                    : interactionTicks > MAX_NO_PROGRESS_TICKS;
        }
    }

    private static double clampDistance(double point, double min, double max) {
        return point < min ? min - point : point > max ? point - max : 0.0D;
    }

    private boolean loaded(BlockPos pos) {
        try {
            return controller.getChunkTracker().isChunkLoaded(pos);
        } catch (RuntimeException unavailable) {
            return false;
        }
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

    private boolean applyAndVerifyPayload() {
        if (controller == null || controller.getWorld() == null || !loaded(target)) return false;
        BlockEntity entity =
                controller.getWorld().getBlockEntity(target);
        if (entity == null) return false;
        try {
            BlockState stateBefore = controller.getWorld().getBlockState(target);
            faults.at(SchematicFaultPoint.BEFORE_PAYLOAD_APPLY, attemptId);
            boolean verified = payloadRuntime.applyAndVerify(payload, entity);
            faults.at(SchematicFaultPoint.AFTER_PAYLOAD_APPLY, attemptId);
            if (verified) {
                controller.getWorld().sendBlockUpdated(target, stateBefore, stateBefore, Block.UPDATE_CLIENTS);
            }
            return verified;
        } catch (SchematicFaultPoint.InjectedFault fault) {
            reason = boundedReason(fault.point().token());
            return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean payloadExact() {
        if (payload == null) return true;
        if (controller == null || controller.getWorld() == null || !loaded(target)) return false;
        BlockEntity entity = controller.getWorld().getBlockEntity(target);
        try {
            return entity != null && payloadRuntime.matches(payload, entity);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Default payload matcher remains fail-closed until a reviewed version bridge is supplied. */
    public static boolean payloadMatches(BlockEntityPayloadBridge.Payload expected, BlockEntity live) {
        return PayloadRuntime.NONE.matches(expected, live);
    }

    private void succeed(String nextReason) {
        terminal = true;
        successful = true;
        reason = boundedReason(nextReason);
    }

    private void failPlacement(String nextReason) {
        terminal = true;
        successful = false;
        reason = boundedReason(nextReason);
    }

    private static String boundedReason(String value) {
        if (value == null || value.isBlank()) return "internal_contract_failure";
        String token = value.strip().replaceAll("[^a-zA-Z0-9_.-]", "_").toLowerCase(java.util.Locale.ROOT);
        return token.length() <= 64 ? token : token.substring(0, 64);
    }

    public BlockPos target() { return target; }
    public BlockPos support() { return support; }
    public VanillaPlacementRecipeResolver.InteractionPlan placementPlan() { return placementPlan; }
    public BlockState desired() { return desired; }
    public Item item() { return item; }
    public int itemUnits() { return itemUnits; }
    public BlockEntityPayloadBridge.Payload payload() { return payload; }
    public UUID operationId() { return operationId; }
    public Optional<Receipt> receipt() { return Optional.ofNullable(receipt); }
    /** Durable intent/effect evidence for the root checkpoint while this unit is active. */
    public Optional<SchematicBuildCheckpoint.PendingReceipt> checkpointPending(int sequence) {
        return checkpointPending(sequence,
                operationId + "/" + target.getX() + ":" + target.getY() + ":" + target.getZ());
    }

    /** Same evidence with the root's stable logical step identifier. */
    public Optional<SchematicBuildCheckpoint.PendingReceipt> checkpointPending(int sequence, String unitId) {
        // Interaction issuance itself is durable intent.  A terminal child with no observed effect
        // still exposes an unknown receipt so the root can admit and reconcile it before cleanup.
        if (!interactionIssued) return Optional.empty();
        ItemStack inputProbe = baselineInputStack.isEmpty() ? new ItemStack(item) : baselineInputStack;
        int after = countStack(inputProbe);
        boolean worldApplied = effectObserved && effectWorldApplied;
        boolean itemDebited = !policy.freeBuilding() && effectObserved && effectItemDebited;
        int before = effectObserved ? effectItemCountBefore : (baselineCaptured ? itemBaseline : after);
        if (controller != null && controller.getWorld() != null && loadedFootprint()) {
            worldApplied = placementFootprintApplied(controller.getWorld().getBlockState(target));
            itemDebited = !policy.freeBuilding() && baselineCaptured
                    && after == itemBaseline - expectedDebitUnits();
        }
        return Optional.of(new SchematicBuildCheckpoint.PendingReceipt(sequence,
                unitId, target,
                effectAfterFingerprint == null ? fingerprint(desired) : effectAfterFingerprint,
                policy.freeBuilding() ? 0 : expectedDebitUnits(),
                before,
                worldApplied, itemDebited));
    }
    /** Every disposable child of a build shares its persisted operation-level recovery budget. */
    void bindObstructionRecovery(SchematicPlacementObstruction recovery,
            java.util.function.Supplier<java.util.concurrent.CompletionStage<Boolean>> persist,
            BooleanSupplier permitsEffects) {
        obstructionRecovery = Objects.requireNonNull(recovery, "recovery");
        persistObstruction = Objects.requireNonNull(persist, "persist");
        permitsObstructionEffects = Objects.requireNonNull(permitsEffects, "permitsEffects");
        allowObstructionNudge = true;
    }

    public int attempts() { return attempts; }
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
        if (!terminal && interactionIssued) markReconciliationPending("stopped_after_intent");
        else if (!terminal && interruptTask == null) failPlacement("cancelled_operator");
        if (controller != null) {
            try {
                controller.getBaritone().getPathingBehavior().forceCancel();
            } catch (RuntimeException ignored) {
                // Input cleanup is best-effort; the typed task outcome remains authoritative.
            }
        }
    }

    @Override
    protected boolean isEqual(Task other) {
        return other instanceof PlaceSchematicUnitTask task
                && target.equals(task.target)
                && desired.equals(task.desired)
                && operationId.equals(task.operationId);
    }

    @Override
    protected String toDebugString() {
        return "PlaceSchematicUnitTask:" + target.toShortString();
    }
}
