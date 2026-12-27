package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.automaton.api.entity.LivingEntityPlacementContext;
import com.player2.playerengine.automaton.api.utils.IBucketAccessor;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.mixins.BlockItemPlacementAccessor;
import com.player2.playerengine.schematics.SchematicBlueprintCodec;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.schematics.VanillaPlacementPolicy;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.DispensibleContainerItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BaseCoralPlantTypeBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EndRodBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.HangingRootsBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.PointedDripstoneBlock;
import net.minecraft.world.level.block.PitcherCropBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RootsBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.SculkSensorBlock;
import net.minecraft.world.level.block.SeagrassBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.SnowyDirtBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.SporeBlossomBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BellAttachType;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Resolves a desired vanilla block state to the exact normal item interaction that can create it.
 *
 * <p>The packaged placement policy is the executable allow-list. This class deliberately has no
 * generic BlockItem fallback: a row is usable only when its exact adapter, cardinal transform,
 * live verifier, and fixture contract are all the values implemented by this release.</p>
 */
public final class VanillaPlacementRecipeResolver {
    // [DEBUG-INSTR:schematic-site-authority-2026-09-11] One disk-only result per authority attempt.
    private static final ThreadLocal<SiteAuthorityProbe> SITE_AUTHORITY_PROBE = new ThreadLocal<>();

    private static final class SiteAuthorityProbe {
        final UUID operationId;
        final SchematicBuildSiteSelector.Selection selection;
        final SiteAuthorityProbe previous;
        String phase = "arguments";
        String failure;
        String livePreviewFailure;
        String exceptionCategory;
        SchematicScaffoldFeasibility.ActionPlan action;
        BlockPos affected;
        BlockState observed;
        BlockState frozenPrestate;
        BlockState liveSupport;
        BlockState projectedSupport;
        BlockState predicted;
        boolean issued;

        SiteAuthorityProbe(UUID operationId, SchematicBuildSiteSelector.Selection selection,
                SiteAuthorityProbe previous) {
            this.operationId = operationId;
            this.selection = selection;
            this.previous = previous;
        }
    }

    private static SiteAuthorityProbe debugAuthorityBegin(
            UUID operationId, SchematicBuildSiteSelector.Selection selection) {
        try {
            SiteAuthorityProbe probe = new SiteAuthorityProbe(operationId, selection, SITE_AUTHORITY_PROBE.get());
            SITE_AUTHORITY_PROBE.set(probe);
            return probe;
        } catch (Throwable ignored) { return null; }
    }

    private static void debugAuthorityPhase(String phase) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) probe.phase = phase;
        } catch (Throwable ignored) { }
    }

    private static boolean debugAuthorityReject(boolean rejected, String check, BlockPos affected) {
        if (rejected) {
            try {
                SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
                if (probe != null && probe.failure == null) {
                    probe.failure = check;
                    probe.affected = affected;
                }
            } catch (Throwable ignored) { }
        }
        return rejected;
    }

    private static Predicate<BlockPos> debugAuthorityPredicate(Predicate<BlockPos> predicate, String check) {
        return position -> {
            boolean accepted = predicate.test(position);
            debugAuthorityReject(!accepted, check, position);
            return accepted;
        };
    }

    private static void debugAuthorityAction(SchematicScaffoldFeasibility.ActionPlan action) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.action = action;
                probe.failure = null;
                probe.affected = null;
                probe.observed = null;
                probe.frozenPrestate = null;
                probe.liveSupport = null;
                probe.projectedSupport = null;
                probe.predicted = null;
                probe.livePreviewFailure = null;
                probe.exceptionCategory = null;
            }
        } catch (Throwable ignored) { }
    }

    private static BlockState debugAuthorityObserved(BlockState observed, BlockState frozenPrestate) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.observed = observed;
                probe.frozenPrestate = frozenPrestate;
            }
        } catch (Throwable ignored) { }
        return observed;
    }

    private static void debugAuthoritySupport(BlockState projected, BlockState live) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.projectedSupport = projected;
                probe.liveSupport = live;
            }
        } catch (Throwable ignored) { }
    }

    private static void debugAuthorityPrediction(BlockState predicted) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) probe.predicted = predicted;
        } catch (Throwable ignored) { }
    }

    private static void debugAuthorityFallback() {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.livePreviewFailure = probe.failure == null ? null : probe.failure
                        + (probe.exceptionCategory == null ? "" : ":" + probe.exceptionCategory);
                probe.failure = null;
                probe.affected = null;
                probe.exceptionCategory = null;
                probe.phase = "projected_support";
            }
        } catch (Throwable ignored) { }
    }

    private static void debugAuthorityClearFailure() {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.failure = null;
                probe.affected = null;
                probe.exceptionCategory = null;
            }
        } catch (Throwable ignored) { }
    }

    private static void debugAuthorityException(RuntimeException failure) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) {
                probe.failure = probe.phase + "_exception";
                probe.exceptionCategory = failure instanceof NullPointerException ? "null_pointer"
                        : failure instanceof IllegalArgumentException ? "illegal_argument"
                        : failure instanceof IllegalStateException ? "illegal_state"
                        : failure instanceof IndexOutOfBoundsException ? "index_bounds"
                        : failure instanceof ClassCastException ? "class_cast"
                        : failure instanceof UnsupportedOperationException ? "unsupported_operation"
                        : "runtime_exception";
            }
        } catch (Throwable ignored) { }
    }

    private static <T> T debugAuthorityIssued(T authority) {
        try {
            SiteAuthorityProbe probe = SITE_AUTHORITY_PROBE.get();
            if (probe != null) probe.issued = authority != null;
        } catch (Throwable ignored) { }
        return authority;
    }

    private static String debugAuthorityToken(Object value) {
        String text = String.valueOf(value).replace('\r', ' ').replace('\n', ' ');
        return text.substring(0, Math.min(160, text.length()));
    }

    private static void debugAuthorityFinish(SiteAuthorityProbe probe) {
        if (probe == null) return;
        try {
            String message = "[DBG schematic-site-authority-2026-09-11] operation=" + probe.operationId
                    + " check=" + (probe.issued ? "authority_issued"
                    : probe.failure == null ? probe.phase + "_rejected" : probe.failure)
                    + " phase=" + probe.phase + " exception=" + probe.exceptionCategory
                    + " origin=" + debugAuthorityToken(probe.selection == null ? null : probe.selection.origin())
                    + " rotation=" + debugAuthorityToken(probe.selection == null ? null : probe.selection.rotationToken());
            if (!probe.issued) {
                message += " target=" + debugAuthorityToken(probe.action == null ? null : probe.action.target())
                        + " affected=" + debugAuthorityToken(probe.affected)
                        + " desired=" + debugAuthorityToken(probe.action == null ? null : probe.action.desired())
                        + " observed=" + debugAuthorityToken(probe.observed)
                        + " frozenPrestate=" + debugAuthorityToken(probe.frozenPrestate)
                        + " frozenSupport=" + debugAuthorityToken(probe.action == null ? null : probe.action.supportHint())
                        + " liveSupport=" + debugAuthorityToken(probe.liveSupport)
                        + " projectedSupport=" + debugAuthorityToken(probe.projectedSupport)
                        + " predicted=" + debugAuthorityToken(probe.predicted)
                        + " livePreviewCheck=" + debugAuthorityToken(probe.livePreviewFailure);
            }
            com.player2.playerengine.PlayerEngine.LOGGER.info(message.substring(0, Math.min(2048, message.length())));
        } catch (Throwable ignored) {
            // Diagnostics cannot turn a rejected or accepted authority into a different result.
        } finally {
            try {
                if (probe.previous == null) SITE_AUTHORITY_PROBE.remove();
                else SITE_AUTHORITY_PROBE.set(probe.previous);
            } catch (Throwable ignored) { }
        }
    }
    // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]

    /** Layer/count blocks have at most eight vanilla right-click actions in 1.20.1. */
    public static final int MAX_ITEM_UNITS_PER_UNIT = 8;
    /** Wall top-update closure is bounded; a deeper or unloaded column is denied. */
    public static final int MAX_WALL_VERTICAL_CLOSURE = 8;
    /** Vanilla vibration listeners can be reached at most this far by reviewed host effects. */
    public static final int MAX_VIBRATION_LISTENER_RADIUS = 16;
    /** Canonical logical-unit namespace: namespace and path are kept as distinct segments. */
    public static final String RECIPE_PREFIX = "playerengine:schematic/";
    public static final String POLICY_RESOURCE =
            "/data/playerengine/schematic_catalog/v1/vanilla-placement-policy.json";

    private static final Set<String> IMPLEMENTED_POLICY_ADAPTERS = Set.of(
            "adapter.amethyst_attachment.v2", "adapter.axis_solid.v2", "adapter.axis_wood.v2",
            "adapter.bell_attachment.v2", "adapter.button_face.v2", "adapter.chest_pair.v2",
            "adapter.colored_solid.v2", "adapter.counted_layers.v2", "adapter.earth_terrain.v2",
            "adapter.door.v2", "adapter.bed.v2", "adapter.double_plant.v2",
            "adapter.potted_insert.v2", "adapter.crop_seed.v2",
            "adapter.cauldron_water.v2", "adapter.cauldron_lava.v2",
            "adapter.cauldron_powder_snow.v2", "adapter.fluid_source.v2",
            "adapter.empty_block_entity_host.v2", "adapter.empty_pot_host.v2",
            "adapter.enchanting_bookshelf.v2", "adapter.enchanting_table.v2",
            "adapter.end_rod_attachment.v2", "adapter.fence_gate_neighbor.v2",
            "adapter.fence_neighbor.v2", "adapter.iron_bars_neighbor.v2",
            "adapter.ladder_attachment.v2", "adapter.leaf_decay.v2", "adapter.lever_attachment.v2",
            "adapter.lightning_rod_attachment.v2", "adapter.masonry_solid.v2", "adapter.ore_exposed.v2",
            "adapter.ornamental_plant.v2", "adapter.pointed_dripstone_attachment.v2",
            "adapter.pressure_plate.v2", "adapter.resource_solid.v2", "adapter.single_plant.v2",
            "adapter.slab_double.v2", "adapter.snow_layers.v2", "adapter.stair_neighbor.v2",
            "adapter.surface_attachment.v2", "adapter.tilled_soil.v2",
            "adapter.transparent_pane_neighbor.v2", "adapter.transparent_panel.v2",
            "adapter.trapdoor_face.v2", "adapter.utility_block.v2",
            "adapter.water_surface_plant.v2", "adapter.waterlogged_coral.v2",
            "adapter.wood_plank.v2");
    private static final Set<String> IMPLEMENTED_REMAINING_USE_RULES = Set.of(
            "remaining_uses.exact_one.v2", "remaining_uses.counted_layers.v2",
            "remaining_uses.slab_double.v2", "remaining_uses.snow_layers.v2",
            "remaining_uses.chest_pair.v2", "remaining_uses.multipart_one_item.v2",
            "remaining_uses.potted_insert.v2", "remaining_uses.crop_seed.v2",
            "remaining_uses.cauldron_water.v2", "remaining_uses.cauldron_lava.v2",
            "remaining_uses.cauldron_powder_snow.v2", "remaining_uses.fluid_source.v2");
    private static final Set<String> REVIEWED_HIT_FACES = Set.of(
            "up", "down", "north", "east", "south", "west");
    private static final Set<String> REVIEWED_CARDINAL_YAW = Set.of(
            "north", "east", "south", "west");
    private static final Set<String> REVIEWED_PITCH = Set.of("pitch:-90..90");
    private static final PolicyAuthority POLICY_AUTHORITY = loadPolicy();
    private static final Map<String, PolicyRow> POLICY = POLICY_AUTHORITY.rows();
    /** Test-only scoped authority; production callers never install an alternate policy. */
    private static final ThreadLocal<PolicyAuthority> PREVIEW_TEST_AUTHORITY = new ThreadLocal<>();
    private static final Set<String> UNBOUNDED_LIVE_PROPAGATION_IDS = Set.of(
            "minecraft:redstone_wire", "minecraft:observer", "minecraft:redstone_torch",
            "minecraft:redstone_wall_torch", "minecraft:repeater", "minecraft:comparator",
            "minecraft:tripwire", "minecraft:tripwire_hook", "minecraft:tnt",
            "minecraft:piston", "minecraft:sticky_piston", "minecraft:piston_head",
            "minecraft:moving_piston", "minecraft:dispenser", "minecraft:dropper",
            "minecraft:daylight_detector", "minecraft:note_block", "minecraft:target",
            "minecraft:sculk_sensor", "minecraft:calibrated_sculk_sensor",
            "minecraft:fire", "minecraft:soul_fire", "minecraft:campfire",
            "minecraft:soul_campfire", "minecraft:water", "minecraft:lava",
            "minecraft:bubble_column", "minecraft:scaffolding",
            "minecraft:vine", "minecraft:cave_vines", "minecraft:cave_vines_plant",
            "minecraft:weeping_vines", "minecraft:twisting_vines", "minecraft:bamboo",
            "minecraft:sugar_cane", "minecraft:cactus", "minecraft:kelp",
            "minecraft:kelp_plant", "minecraft:seagrass", "minecraft:tall_seagrass");
    private final MinecraftResourceKeyAdapter resourceKeys;

    public VanillaPlacementRecipeResolver() {
        this(new MinecraftResourceKeyAdapter());
    }

    public VanillaPlacementRecipeResolver(MinecraftResourceKeyAdapter resourceKeys) {
        this.resourceKeys = Objects.requireNonNull(resourceKeys, "resourceKeys");
    }

    public enum Kind {
        SUPPORTED,
        AIR,
        FLUID,
        UNSUPPORTED_ITEM,
        TRANSIENT_STATE,
        INVALID
    }

    /** The only two policy-authorized placement authorities. */
    public enum ExecutionMode {
        SURVIVAL_RECIPE,
        OPERATOR_FREE_BUILD
    }

    /** Stable logical family label used by coverage fixtures and the build planner. */
    public enum Family {
        SIMPLE,
        DIRECTIONAL,
        LAYERED,
        PLANT,
        MULTI_CELL,
        POTTED,
        CROP,
        CAULDRON,
        FLUID,
        CHEST_PAIR,
        ATTACHED,
        BLOCK_ENTITY,
        UNKNOWN
    }

    /**
     * The immutable hit/aim contract shared by preview and the live useOn attempt.  The clicked
     * block is deliberately separate from the target: slabs, vines, hanging roots, and chests
     * are not correctly expressible as target.below()/UP for every legal state.
     */
    public static final class InteractionPlan {
        private final BlockPos target;
        private final BlockPos clickedPos;
        private final Direction face;
        private final Vec3 hitLocation;
        private final float yaw;
        private final float pitch;
        private final boolean secondaryUse;
        private final List<BlockPos> footprint;
        private final HostInteractionPlan hostHandoff;

        public InteractionPlan(
                BlockPos target,
                BlockPos clickedPos,
                Direction face,
                Vec3 hitLocation,
                float yaw,
                float pitch,
                boolean secondaryUse,
                List<BlockPos> footprint) {
            this(target, clickedPos, face, hitLocation, yaw, pitch, secondaryUse, footprint, null);
        }

        private InteractionPlan(
                BlockPos target,
                BlockPos clickedPos,
                Direction face,
                Vec3 hitLocation,
                float yaw,
                float pitch,
                boolean secondaryUse,
                List<BlockPos> footprint,
                HostInteractionPlan hostHandoff) {
            this.target = Objects.requireNonNull(target, "target").immutable();
            this.clickedPos = Objects.requireNonNull(clickedPos, "clickedPos").immutable();
            this.face = Objects.requireNonNull(face, "face");
            this.hitLocation = Objects.requireNonNull(hitLocation, "hitLocation");
            if (!Float.isFinite(yaw) || !Float.isFinite(pitch)
                    || !Double.isFinite(hitLocation.x) || !Double.isFinite(hitLocation.y)
                    || !Double.isFinite(hitLocation.z)) {
                throw new IllegalArgumentException("placement aim is not finite");
            }
            this.yaw = yaw;
            this.pitch = pitch;
            this.secondaryUse = secondaryUse;
            if (footprint == null || footprint.isEmpty() || footprint.size() > 4) {
                throw new IllegalArgumentException("placement footprint out of bounds");
            }
            List<BlockPos> copy = new ArrayList<>(footprint.size());
            for (BlockPos position : footprint) copy.add(Objects.requireNonNull(position).immutable());
            this.footprint = List.copyOf(new java.util.LinkedHashSet<>(copy));
            this.hostHandoff = hostHandoff;
        }

        public BlockPos target() { return target; }
        public BlockPos clickedPos() { return clickedPos; }
        public Direction face() { return face; }
        public Vec3 hitLocation() { return hitLocation; }
        public float yaw() { return yaw; }
        public float pitch() { return pitch; }
        public boolean secondaryUse() { return secondaryUse; }
        public List<BlockPos> footprint() { return footprint; }
        public boolean needsSolidSupport() { return !clickedPos.equals(target); }

        /** Resolver-only typed host/container handoff carried with the sealed preview geometry. */
        HostInteractionPlan hostHandoff() { return hostHandoff; }

        InteractionPlan withHostHandoff(HostInteractionPlan handoff) {
            Objects.requireNonNull(handoff, "host handoff");
            if (handoff.geometry() != this) {
                throw new IllegalArgumentException("host handoff geometry drift");
            }
            return new InteractionPlan(target, clickedPos, face, hitLocation, yaw, pitch,
                    secondaryUse, footprint, handoff);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof InteractionPlan plan)) return false;
            return Float.compare(yaw, plan.yaw) == 0
                    && Float.compare(pitch, plan.pitch) == 0
                    && secondaryUse == plan.secondaryUse
                    && target.equals(plan.target)
                    && clickedPos.equals(plan.clickedPos)
                    && face == plan.face
                    && hitLocation.equals(plan.hitLocation)
                    && footprint.equals(plan.footprint)
                    && Objects.equals(hostHandoff, plan.hostHandoff);
        }

        @Override
        public int hashCode() {
            return Objects.hash(target, clickedPos, face, hitLocation, yaw, pitch,
                    secondaryUse, footprint, hostHandoff);
        }
    }

    sealed interface TypedInteractionPlan
            permits PottedInsertPlan, CauldronInteractionPlan, FluidSourcePlan,
            CropOperatorMutationPlan, CompoundCauldronPlan {
        BlockPos target();
    }

    /** Typed, non-BlockItem FlowerPotBlock.use handoff.  PlaceTask must invoke the host interaction. */
    record PottedInsertPlan(
            BlockPos target,
            BlockState expectedHost,
            BlockState expectedFinal,
            Item inputItem,
            int inputUnits,
            boolean requiresFlowerPotUse
    ) implements TypedInteractionPlan {
        PottedInsertPlan {
            target = Objects.requireNonNull(target, "target").immutable();
            expectedHost = Objects.requireNonNull(expectedHost, "expectedHost");
            expectedFinal = Objects.requireNonNull(expectedFinal, "expectedFinal");
            inputItem = Objects.requireNonNull(inputItem, "inputItem");
            if (inputUnits != 1 || !requiresFlowerPotUse) {
                throw new IllegalArgumentException("potted insert must be one host interaction");
            }
            if (!(expectedHost.getBlock() instanceof FlowerPotBlock pot)
                    || pot.getPotted() != Blocks.AIR
                    || !(inputItem instanceof BlockItem plant)
                    || pottedFinalState(pot, plant.getBlock()).filter(expectedFinal::equals).isEmpty()) {
                throw new IllegalArgumentException("potted insert envelope is not vanilla exact");
            }
        }
    }

    /** Exact host-block cauldron interaction handoff; normal BlockItem.useOn is not sufficient. */
    record CauldronInteractionPlan(
            BlockPos target,
            CauldronActionPlan action,
            Item inputItem,
            boolean requiresCauldronUse
    ) implements TypedInteractionPlan {
        CauldronInteractionPlan {
            target = Objects.requireNonNull(target, "target").immutable();
            action = Objects.requireNonNull(action, "action");
            inputItem = Objects.requireNonNull(inputItem, "inputItem");
            if (!requiresCauldronUse) throw new IllegalArgumentException("cauldron host action required");
            if (!itemIdMatches(inputItem, action.transfer().inputItemId())
                    || itemById(action.transfer().outputItemId()) == null) {
                throw new IllegalArgumentException("cauldron transfer item drift");
            }
        }
    }

    /** Exact DispensibleContainerItem.emptyContents handoff after a bounded containment/protection preflight. */
    record FluidSourcePlan(
            BlockPos target,
            BlockState expectedObserved,
            BlockState expectedFinal,
            Item inputItem,
            ActionTransfer transfer,
            List<BlockPos> mutationFootprint,
            boolean requiresBucketEmptyContents
    ) implements TypedInteractionPlan {
        FluidSourcePlan {
            target = Objects.requireNonNull(target, "target").immutable();
            expectedObserved = Objects.requireNonNull(expectedObserved, "expectedObserved");
            expectedFinal = Objects.requireNonNull(expectedFinal, "expectedFinal");
            inputItem = Objects.requireNonNull(inputItem, "inputItem");
            transfer = Objects.requireNonNull(transfer, "transfer");
            mutationFootprint = mutationFootprint == null || mutationFootprint.isEmpty()
                    ? List.of(target) : immutablePositions(mutationFootprint);
            if (!(inputItem instanceof DispensibleContainerItem) || !requiresBucketEmptyContents) {
                throw new IllegalArgumentException(
                        "fluid source requires DispensibleContainerItem.emptyContents");
            }
            if (!itemIdMatches(inputItem, transfer.inputItemId())
                    || itemById(transfer.outputItemId()) == null) {
                throw new IllegalArgumentException("fluid transfer item drift");
            }
        }

        FluidSourcePlan(
                BlockPos target,
                BlockState expectedFinal,
                Item inputItem,
                ActionTransfer transfer,
                List<BlockPos> mutationFootprint,
                boolean requiresBucketEmptyContents) {
            this(target, Blocks.AIR.defaultBlockState(), expectedFinal, inputItem, transfer,
                    mutationFootprint, requiresBucketEmptyContents);
        }
    }

    /**
     * Ordinary-plan handoff envelope for host interactions which are not BlockItem.useOn calls.
     * Exactly one typed action is present; its nested receipt carries the returned container and
     * final-state verifier needed by the protected executor.
     */
    record HostInteractionPlan(
            InteractionPlan geometry,
            PottedInsertPlan potted,
            CauldronInteractionPlan cauldron,
            FluidSourcePlan fluid,
            CropOperatorMutationPlan crop,
            CompoundCauldronPlan compound,
            String reconciliationVerifier
    ) {
        HostInteractionPlan(
                InteractionPlan geometry,
                PottedInsertPlan potted,
                CauldronInteractionPlan cauldron,
                FluidSourcePlan fluid,
                String reconciliationVerifier) {
            this(geometry, potted, cauldron, fluid, null, null, reconciliationVerifier);
        }

        HostInteractionPlan {
            geometry = Objects.requireNonNull(geometry, "geometry");
            int typedActions = (potted == null ? 0 : 1) + (cauldron == null ? 0 : 1)
                    + (fluid == null ? 0 : 1) + (crop == null ? 0 : 1)
                    + (compound == null ? 0 : 1);
            if (typedActions != 1) throw new IllegalArgumentException("host handoff must be singular");
            reconciliationVerifier = Objects.requireNonNull(reconciliationVerifier,
                    "reconciliationVerifier");
            if (!reconciliationVerifier.startsWith("verify.")) {
                throw new IllegalArgumentException("host handoff verifier is not typed");
            }
            TypedInteractionPlan typed = potted != null ? potted
                    : cauldron != null ? cauldron
                    : fluid != null ? fluid
                    : crop != null ? crop : compound;
            if (!geometry.target().equals(typed.target())) {
                throw new IllegalArgumentException("host handoff target drift");
            }
        }

        public boolean isPotted() {
            return potted != null;
        }

        public boolean isCauldron() {
            return cauldron != null;
        }

        public boolean isFluid() {
            return fluid != null;
        }

        public boolean isCrop() {
            return crop != null;
        }

        public boolean isCompound() {
            return compound != null;
        }

        TypedInteractionPlan typedAction() {
            return potted != null ? potted : cauldron != null ? cauldron
                    : fluid != null ? fluid : crop != null ? crop : compound;
        }
    }

    /**
     * Immutable material/world handoff for one already-frozen resolver interaction.
     *
     * <p>This value is deliberately derived from the frozen interaction and the two observed
     * states only.  It never calls the placement preview, chooses a support, or derives a new
     * geometry plan.  A compound handoff therefore returns the exact next step (and its returned
     * container) while retaining the complete remaining input sequence for shopping/recovery.</p>
     */
    record PlacementExecutionView(
            BlockState expectedBefore,
            BlockState expectedAfter,
            ItemStack nextInput,
            Item outputContainer,
            int outputContainerCount,
            List<ItemStack> remainingInputs,
            int remainingInputUnits
    ) {
        PlacementExecutionView {
            expectedBefore = Objects.requireNonNull(expectedBefore, "expectedBefore");
            expectedAfter = Objects.requireNonNull(expectedAfter, "expectedAfter");
            nextInput = copyStack(Objects.requireNonNull(nextInput, "nextInput"));
            outputContainer = Objects.requireNonNull(outputContainer, "outputContainer");
            if (outputContainerCount < 0 || outputContainerCount > 1
                    || (outputContainerCount == 0 && outputContainer != Items.AIR)) {
                throw new IllegalArgumentException("output container is out of bounds");
            }
            remainingInputs = copyStacks(Objects.requireNonNull(remainingInputs, "remainingInputs"));
            if (remainingInputUnits < 0 || remainingInputUnits > MAX_ITEM_UNITS_PER_UNIT
                    || remainingInputUnits != remainingInputs.stream().mapToInt(ItemStack::getCount).sum()) {
                throw new IllegalArgumentException("remaining input demand is inconsistent");
            }
        }

        @Override
        public ItemStack nextInput() {
            return copyStack(nextInput);
        }

        @Override
        public List<ItemStack> remainingInputs() {
            return copyStacks(remainingInputs);
        }

        boolean complete() {
            return remainingInputUnits == 0;
        }

        Item nextInputItem() {
            return nextInput.isEmpty() ? Items.AIR : nextInput.getItem();
        }
    }

    /** Complete AIR-origin material demand, including every input in a compound host sequence. */
    record PlacementInputDemand(List<ItemStack> inputs, int totalInputUnits) {
        PlacementInputDemand {
            inputs = copyStacks(Objects.requireNonNull(inputs, "inputs"));
            if (totalInputUnits < 0 || totalInputUnits > MAX_ITEM_UNITS_PER_UNIT
                    || totalInputUnits != inputs.stream().mapToInt(ItemStack::getCount).sum()) {
                throw new IllegalArgumentException("input demand is inconsistent");
            }
        }

        @Override
        public List<ItemStack> inputs() {
            return copyStacks(inputs);
        }
    }

    /** Exact item/container transfer for cauldron and contained-fluid interactions. */
    public record ActionTransfer(
            String inputItemId,
            int inputCount,
            String outputItemId,
            int outputCount,
            String inputVariant,
            String outputVariant
    ) {
        public ActionTransfer(String inputItemId, int inputCount, String outputItemId, int outputCount) {
            this(inputItemId, inputCount, outputItemId, outputCount, "default", "default");
        }

        public ActionTransfer {
            inputItemId = requireTransferToken(inputItemId, "inputItemId");
            outputItemId = requireTransferToken(outputItemId, "outputItemId");
            inputVariant = requireVariantToken(inputVariant, "inputVariant");
            outputVariant = requireVariantToken(outputVariant, "outputVariant");
            if (inputCount != 1 || outputCount != 1) {
                throw new IllegalArgumentException("vanilla container transfer must be one-for-one");
            }
        }

        private static String requireTransferToken(String value, String field) {
            Objects.requireNonNull(value, field);
            if (!value.matches("minecraft:[a-z0-9_]+")) {
                throw new IllegalArgumentException(field + " is not a vanilla item id");
            }
            return value;
        }

        private static String requireVariantToken(String value, String field) {
            Objects.requireNonNull(value, field);
            if (!value.matches("[a-z0-9_]{1,32}")) {
                throw new IllegalArgumentException(field + " is not a bounded variant");
            }
            return value;
        }
    }

    /** State-aware cauldron action; the transfer is part of the receipt, never inferred later. */
    public record CauldronActionPlan(
            BlockState observedState,
            BlockState resultingState,
            ActionTransfer transfer
    ) {
        public CauldronActionPlan {
            observedState = Objects.requireNonNull(observedState, "observedState");
            resultingState = Objects.requireNonNull(resultingState, "resultingState");
            transfer = Objects.requireNonNull(transfer, "transfer");
        }
    }

    enum CompoundStepKind {
        HOST_PLACEMENT,
        CAULDRON_INTERACTION
    }

    /** One exact, resumable action in an air-to-filled-cauldron compound recipe. */
    record CompoundCauldronStep(
            int order,
            BlockState observedState,
            BlockState resultingState,
            Item inputItem,
            String inputVariant,
            Item outputItem,
            int outputCount,
            String outputVariant,
            CompoundStepKind kind
    ) {
        CompoundCauldronStep {
            if (order < 1 || order > MAX_ITEM_UNITS_PER_UNIT) {
                throw new IllegalArgumentException("compound cauldron order is out of bounds");
            }
            observedState = Objects.requireNonNull(observedState, "observedState");
            resultingState = Objects.requireNonNull(resultingState, "resultingState");
            inputItem = Objects.requireNonNull(inputItem, "inputItem");
            inputVariant = ActionTransfer.requireVariantToken(inputVariant, "inputVariant");
            outputItem = Objects.requireNonNull(outputItem, "outputItem");
            outputVariant = ActionTransfer.requireVariantToken(outputVariant, "outputVariant");
            kind = Objects.requireNonNull(kind, "kind");
            if (outputCount < 0 || outputCount > 1) {
                throw new IllegalArgumentException("compound cauldron output is out of bounds");
            }
            if (kind == CompoundStepKind.HOST_PLACEMENT) {
                if (inputItem != Items.CAULDRON || !"default".equals(inputVariant)
                        || outputItem != Items.AIR || outputCount != 0
                        || !"none".equals(outputVariant)
                        || !observedState.isAir()
                        || resultingState.getBlock() != Blocks.CAULDRON) {
                    throw new IllegalArgumentException("compound cauldron host step is not exact");
                }
            } else {
                boolean potion = inputItem == Items.POTION && "water_potion".equals(inputVariant)
                        && outputItem == Items.GLASS_BOTTLE && outputCount == 1
                        && "empty".equals(outputVariant);
                boolean bucket = inputItem == Items.WATER_BUCKET && "water".equals(inputVariant)
                        && outputItem == Items.BUCKET && outputCount == 1
                        && "empty".equals(outputVariant);
                if ((!potion && !bucket)
                        || (observedState.getBlock() != Blocks.CAULDRON
                        && observedState.getBlock() != Blocks.WATER_CAULDRON)
                        || resultingState.getBlock() != Blocks.WATER_CAULDRON
                        || (potion && !canonicalPotionTransition(observedState, resultingState))
                        || (bucket && !canonicalBucketTransition(observedState, resultingState))) {
                    throw new IllegalArgumentException("compound cauldron interaction is not exact");
                }
            }
        }

        ItemStack inputTemplate() {
            ItemStack stack = new ItemStack(inputItem);
            if (inputItem == Items.POTION && "water_potion".equals(inputVariant)) {
                stack.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
            }
            return stack;
        }

        Optional<ActionTransfer> hostTransfer() {
            if (kind != CompoundStepKind.CAULDRON_INTERACTION) return Optional.empty();
            ResourceLocation inputId = BuiltInRegistries.ITEM.getKey(inputItem);
            ResourceLocation outputId = BuiltInRegistries.ITEM.getKey(outputItem);
            if (inputId == null || outputId == null) return Optional.empty();
            return Optional.of(new ActionTransfer(inputId.toString(), 1, outputId.toString(),
                    outputCount, inputVariant, outputVariant));
        }
    }

    /** Frozen full sequence plus the first action not yet observed in the live world. */
    record CompoundCauldronPlan(
            BlockPos target,
            BlockState desiredState,
            String recipeId,
            String contractId,
            List<CompoundCauldronStep> steps,
            int nextStepIndex,
            int totalInputUnits
    ) implements TypedInteractionPlan {
        CompoundCauldronPlan {
            target = Objects.requireNonNull(target, "target").immutable();
            desiredState = Objects.requireNonNull(desiredState, "desiredState");
            recipeId = Objects.requireNonNull(recipeId, "recipeId");
            contractId = Objects.requireNonNull(contractId, "contractId");
            steps = List.copyOf(Objects.requireNonNull(steps, "steps"));
            if (steps.size() < 2 || steps.size() > MAX_ITEM_UNITS_PER_UNIT
                    || nextStepIndex < 0 || nextStepIndex > steps.size()
                    || totalInputUnits != steps.size()) {
                throw new IllegalArgumentException("compound cauldron sequence is out of bounds");
            }
            for (int i = 0; i < steps.size(); i++) {
                CompoundCauldronStep step = steps.get(i);
                if (step.order() != i + 1
                        || (i > 0 && !steps.get(i - 1).resultingState()
                        .equals(step.observedState()))) {
                    throw new IllegalArgumentException("compound cauldron sequence is discontinuous");
                }
            }
            if (!steps.get(steps.size() - 1).resultingState().equals(desiredState)) {
                throw new IllegalArgumentException("compound cauldron sequence misses final state");
            }
            if (!canonicalWaterCauldronSequence(desiredState, steps)) {
                throw new IllegalArgumentException("compound cauldron sequence is not canonical");
            }
        }

        boolean complete() {
            return nextStepIndex == steps.size();
        }

        Optional<CompoundCauldronStep> nextStep() {
            return complete() ? Optional.empty() : Optional.of(steps.get(nextStepIndex));
        }

        CompoundCauldronPlan withNextStepIndex(int nextIndex) {
            return new CompoundCauldronPlan(target, desiredState, recipeId, contractId, steps,
                    nextIndex, totalInputUnits);
        }

        int remainingInputUnits() {
            return steps.size() - nextStepIndex;
        }
    }

    private static boolean canonicalPotionTransition(BlockState observed, BlockState resulting) {
        if (resulting.getBlock() != Blocks.WATER_CAULDRON
                || !resulting.hasProperty(LayeredCauldronBlock.LEVEL)) return false;
        int after = resulting.getValue(LayeredCauldronBlock.LEVEL);
        if (observed.getBlock() == Blocks.CAULDRON) {
            return after == LayeredCauldronBlock.MIN_FILL_LEVEL;
        }
        return observed.getBlock() == Blocks.WATER_CAULDRON
                && observed.hasProperty(LayeredCauldronBlock.LEVEL)
                && observed.getValue(LayeredCauldronBlock.LEVEL)
                == LayeredCauldronBlock.MIN_FILL_LEVEL
                && after == LayeredCauldronBlock.MIN_FILL_LEVEL + 1;
    }

    private static boolean canonicalBucketTransition(BlockState observed, BlockState resulting) {
        return observed.getBlock() == Blocks.CAULDRON
                && resulting.getBlock() == Blocks.WATER_CAULDRON
                && resulting.hasProperty(LayeredCauldronBlock.LEVEL)
                && resulting.getValue(LayeredCauldronBlock.LEVEL)
                == LayeredCauldronBlock.MAX_FILL_LEVEL;
    }

    private static boolean canonicalWaterCauldronSequence(
            BlockState desired, List<CompoundCauldronStep> steps) {
        if (desired.getBlock() != Blocks.WATER_CAULDRON
                || !desired.hasProperty(LayeredCauldronBlock.LEVEL)
                || steps == null || steps.isEmpty()
                || steps.get(0).kind() != CompoundStepKind.HOST_PLACEMENT) return false;
        int level = desired.getValue(LayeredCauldronBlock.LEVEL);
        if (level == 1) {
            return steps.size() == 2
                    && steps.get(1).kind() == CompoundStepKind.CAULDRON_INTERACTION
                    && steps.get(1).inputItem() == Items.POTION
                    && canonicalPotionTransition(
                    steps.get(1).observedState(), steps.get(1).resultingState());
        }
        if (level == 2) {
            return steps.size() == 3
                    && steps.get(1).kind() == CompoundStepKind.CAULDRON_INTERACTION
                    && steps.get(2).kind() == CompoundStepKind.CAULDRON_INTERACTION
                    && steps.get(1).inputItem() == Items.POTION
                    && steps.get(2).inputItem() == Items.POTION
                    && canonicalPotionTransition(
                    steps.get(1).observedState(), steps.get(1).resultingState())
                    && canonicalPotionTransition(
                    steps.get(2).observedState(), steps.get(2).resultingState());
        }
        return level == 3 && steps.size() == 2
                && steps.get(1).kind() == CompoundStepKind.CAULDRON_INTERACTION
                && steps.get(1).inputItem() == Items.WATER_BUCKET
                && canonicalBucketTransition(
                steps.get(1).observedState(), steps.get(1).resultingState());
    }

    /**
     * Opaque operation/site/resource capability for a zero-debit crop-age mutation.  Only the
     * resolver can mint it, after binding the exact action in the frozen site authority to one
     * pristine seed stack and the active policy digest.
     */
    static final class CropOperatorAuthority {
        private final UUID operationId;
        private final String siteAuthorityDigest;
        private final String policyAuthorityToken;
        private final boolean freeBuilding;
        private final BlockPos target;
        private final BlockState desiredState;
        private final ResourceKey pristineItemKey;
        private final String contractId;

        private CropOperatorAuthority(
                UUID operationId,
                String siteAuthorityDigest,
                String policyAuthorityToken,
                boolean freeBuilding,
                BlockPos target,
                BlockState desiredState,
                ResourceKey pristineItemKey,
                String contractId) {
            this.operationId = Objects.requireNonNull(operationId, "operationId");
            this.siteAuthorityDigest = requireSha256(siteAuthorityDigest, "siteAuthorityDigest");
            this.policyAuthorityToken = requireSha256(policyAuthorityToken, "policyAuthorityToken");
            if (!freeBuilding) {
                throw new IllegalArgumentException("crop operator requires frozen Free Building authority");
            }
            this.freeBuilding = true;
            this.target = Objects.requireNonNull(target, "target").immutable();
            this.desiredState = Objects.requireNonNull(desiredState, "desiredState");
            this.pristineItemKey = Objects.requireNonNull(pristineItemKey, "pristineItemKey");
            this.contractId = Objects.requireNonNull(contractId, "contractId");
        }

        UUID operationId() { return operationId; }
        String siteAuthorityDigest() { return siteAuthorityDigest; }
        String policyAuthorityToken() { return policyAuthorityToken; }
        boolean freeBuilding() { return freeBuilding; }
        BlockPos target() { return target; }
        ResourceKey pristineItemKey() { return pristineItemKey; }
        String contractId() { return contractId; }

        private boolean matches(
                UUID expectedOperation,
                BlockPos expectedTarget,
                BlockState expectedState,
                ResourceKey expectedPristineKey,
                String expectedPolicy,
                boolean expectedFreeBuilding,
                VanillaPlacementPolicy.Contract expectedContract) {
            return operationId.equals(expectedOperation)
                    && target.equals(expectedTarget)
                    && desiredState.equals(expectedState)
                    && pristineItemKey.equals(expectedPristineKey)
                    && policyAuthorityToken.equals(expectedPolicy)
                    && freeBuilding == expectedFreeBuilding
                    && expectedContract != null
                    && contractId.equals(expectedContract.contractId());
        }
    }

    /**
     * Authorized, zero-debit high-age crop mutation handoff; not a survival seed recipe.
     *
     * <p>The constructor is private on purpose. A caller cannot mint a free-build receipt by
     * supplying a contract, footprint, or authorization string; the resolver's live factory is the
     * only issuance path and performs the loaded/protection/live-closure checks first.</p>
     */
    public static final class CropOperatorMutationPlan implements TypedInteractionPlan {
        private final BlockPos target;
        private final BlockState desiredState;
        private final BlockState expectedObserved;
        private final List<BlockPos> mutationFootprint;
        private final UUID operationId;
            private final String siteAuthorityDigest;
            private final String policyAuthorityToken;
            private final boolean freeBuilding;
        private final ResourceKey pristineItemKey;
        private final VanillaPlacementPolicy.Contract authorityContract;
        private final String authorization;
        private final int debitUnits;

        private CropOperatorMutationPlan(
                BlockPos target,
                BlockState desiredState,
                BlockState expectedObserved,
                List<BlockPos> mutationFootprint,
                CropOperatorAuthority authority,
                VanillaPlacementPolicy.Contract authorityContract,
                String authorization,
                int debitUnits) {
            this.target = Objects.requireNonNull(target, "target").immutable();
            this.desiredState = Objects.requireNonNull(desiredState, "desiredState");
            this.expectedObserved = Objects.requireNonNull(expectedObserved, "expectedObserved");
            this.mutationFootprint = mutationFootprint == null || mutationFootprint.isEmpty()
                    ? List.of(this.target) : immutablePositions(mutationFootprint);
            if (!operatorMutationFootprintBounded(this.target, this.mutationFootprint)) {
                throw new IllegalArgumentException("crop operator mutation footprint out of bounds");
            }
            authority = Objects.requireNonNull(authority, "authority");
            this.operationId = authority.operationId();
            this.siteAuthorityDigest = authority.siteAuthorityDigest();
            this.policyAuthorityToken = authority.policyAuthorityToken();
            this.freeBuilding = authority.freeBuilding();
            this.pristineItemKey = authority.pristineItemKey();
            this.authorityContract = Objects.requireNonNull(authorityContract, "authorityContract");
            if (!operatorMutationAuthorizationAllowed(this.authorityContract, authorization, debitUnits)) {
                throw new IllegalArgumentException("crop operator authorization is not typed zero-debit authority");
            }
            this.authorization = authorization;
            this.debitUnits = debitUnits;
        }

        public BlockPos target() { return target; }
        public BlockState desiredState() { return desiredState; }
        public BlockState expectedObserved() { return expectedObserved; }
        public List<BlockPos> mutationFootprint() { return mutationFootprint; }
        public UUID operationId() { return operationId; }
        public String siteAuthorityDigest() { return siteAuthorityDigest; }
        public String policyAuthorityToken() { return policyAuthorityToken; }
        public boolean freeBuilding() { return freeBuilding; }
        public ResourceKey pristineItemKey() { return pristineItemKey; }
        public VanillaPlacementPolicy.Contract authorityContract() { return authorityContract; }
        public String authorization() { return authorization; }
        public int debitUnits() { return debitUnits; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof CropOperatorMutationPlan plan)) return false;
            return freeBuilding == plan.freeBuilding
                    && debitUnits == plan.debitUnits
                    && target.equals(plan.target)
                    && desiredState.equals(plan.desiredState)
                    && expectedObserved.equals(plan.expectedObserved)
                    && mutationFootprint.equals(plan.mutationFootprint)
                    && operationId.equals(plan.operationId)
                    && siteAuthorityDigest.equals(plan.siteAuthorityDigest)
                    && policyAuthorityToken.equals(plan.policyAuthorityToken)
                    && pristineItemKey.equals(plan.pristineItemKey)
                    && authorityContract.equals(plan.authorityContract)
                    && authorization.equals(plan.authorization);
        }

        @Override
        public int hashCode() {
            return Objects.hash(target, desiredState, expectedObserved, mutationFootprint,
                    operationId, siteAuthorityDigest, policyAuthorityToken, freeBuilding,
                    pristineItemKey, authorityContract, authorization, debitUnits);
        }
    }

    static boolean operatorMutationFootprintBounded(BlockPos target, List<BlockPos> footprint) {
        return target != null && footprint != null && footprint.size() <= 2
                && footprint.stream().allMatch(Objects::nonNull)
                && footprint.contains(target);
    }

    private static List<BlockPos> immutablePositions(List<BlockPos> positions) {
        ArrayList<BlockPos> copy = new ArrayList<>(Objects.requireNonNull(positions, "positions").size());
        for (BlockPos position : positions) {
            copy.add(Objects.requireNonNull(position, "position").immutable());
        }
        return List.copyOf(copy);
    }

    private static ItemStack copyStack(ItemStack stack) {
        return Objects.requireNonNull(stack, "stack").copy();
    }

    private static List<ItemStack> copyStacks(List<ItemStack> stacks) {
        ArrayList<ItemStack> copy = new ArrayList<>(Objects.requireNonNull(stacks, "stacks").size());
        for (ItemStack stack : stacks) copy.add(copyStack(stack));
        return List.copyOf(copy);
    }

    static boolean operatorMutationAuthorizationAllowed(
            VanillaPlacementPolicy.Contract contract, String authorization, int debitUnits) {
        return contract != null
                && contract.safetyClassification()
                        == VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD
                && contract.exactCost().count() == 0
                && "minecraft:air".equals(contract.exactCost().itemId())
                && contract.prerequisites().contains("operator_free_build_authorized")
                && "operator_authorized_age_override".equals(authorization)
                && debitUnits == 0;
    }

    private record Candidate(BlockPos clickedPos, Direction face, Vec3 hitLocation, boolean secondaryUse) {}

    private record VirtualPlacement(BlockPos placementPos, BlockState state) {}

    public record SupportHint(BlockPos clickedPos, Direction face) {
        public SupportHint {
            clickedPos = Objects.requireNonNull(clickedPos, "clickedPos").immutable();
            face = Objects.requireNonNull(face, "face");
        }
    }

    /** One ordinary chest-item use in a two-cell logical chest unit. */
    public record ChestPairAction(
            BlockPos target, BlockState expectedState, boolean mate, int itemUnits) {
        public ChestPairAction {
            target = Objects.requireNonNull(target, "target").immutable();
            expectedState = Objects.requireNonNull(expectedState, "expectedState");
            if (itemUnits != 1) throw new IllegalArgumentException("chest action must cost one item");
        }
    }

    /**
     * Live chest-pair progress.  The receipt deficit is intentionally separate from remaining
     * actions: a world observation can prove a use happened before its item receipt was persisted,
     * while a later theft must still reopen the missing live action instead of trusting history.
     */
    public record ChestPairPlan(
            List<ChestPairAction> actions,
            int observedActions,
            int remainingItemUnits,
            int settledDebitUnits,
            int debitReceiptDeficit,
            String reasonToken) {
        public ChestPairPlan {
            actions = actions == null ? List.of() : List.copyOf(actions);
            if (observedActions < 0 || observedActions > 2
                    || remainingItemUnits < 0 || remainingItemUnits > 2
                    || settledDebitUnits < 0 || settledDebitUnits > 2
                    || debitReceiptDeficit < 0 || debitReceiptDeficit > 2
                    || actions.size() != remainingItemUnits) {
                throw new IllegalArgumentException("chest pair progress out of bounds");
            }
            reasonToken = boundedReason(reasonToken);
        }

        public boolean executable() {
            return "supported".equals(reasonToken);
        }

        public boolean foreignState() {
            return "chest_pair_foreign_or_unpairable".equals(reasonToken);
        }
    }


    /** Typed v2 row binding retained as a small compatibility view for placement callers/tests. */
    public record PolicyRow(VanillaPlacementPolicy.Row authority) {
        public PolicyRow {
            authority = Objects.requireNonNull(authority, "authority");
        }

        public String blockId() {
            return authority.blockId();
        }

        public String classification() {
            return authority.safetyClassification().name();
        }

        public String placementAdapter() {
            return authority.contract().actionSequence().isEmpty()
                    ? "" : authority.contract().actionSequence().get(0).adapterId();
        }

        public String stateRotationAdapter() {
            return authority.contract().allowedYaw().containsAll(
                    List.of("north", "east", "south", "west"))
                    ? "vanilla_cardinal_state_v2" : "";
        }

        public String liveVerifier() {
            return authority.contract().reconciliationVerifier();
        }

        public String fixture() {
            return String.join(",", authority.fixtureIds());
        }

        public String logicalRecipeId() {
            return authority.recipeId();
        }

        public VanillaPlacementPolicy.Contract contract() {
            return authority.contract();
        }

        public boolean executable() {
            return authority.executable();
        }

        public boolean survivalRecipe() {
            return authority.safetyClassification()
                    == VanillaPlacementPolicy.SafetyClassification.SURVIVAL_RECIPE;
        }

        public boolean operatorFreeBuild() {
            return authority.safetyClassification()
                    == VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD;
        }

        public boolean permanentlyDenied() {
            return authority.safetyClassification()
                    == VanillaPlacementPolicy.SafetyClassification.UNSAFE_DENIED;
        }
    }

    private record PolicyAuthority(
            VanillaPlacementPolicy.Policy policy,
            Map<String, PolicyRow> rows,
            String failureToken
    ) {
        private PolicyAuthority {
            rows = Map.copyOf(Objects.requireNonNull(rows, "rows"));
            failureToken = failureToken == null || failureToken.isBlank()
                    ? null : boundedReason(failureToken);
        }

        private boolean available() {
            return policy != null && failureToken == null && policy.reviewBinding().approved();
        }
    }

    /**
     * Opaque preview material handed to the receipt class.  Its private constructor is
     * intentional: only this resolver can assemble the exact interaction list after previewing
     * every action, while the receipt can still canonicalize and seal that batch without exposing
     * a caller-supplied list/hash factory.
     */
    static final class ResolverPreviewBatch {
        private final String plannerProof;
        private final List<InteractionPlan> interactions;

        private ResolverPreviewBatch(String plannerProof, List<InteractionPlan> interactions) {
            this.plannerProof = Objects.requireNonNull(plannerProof, "planner proof");
            this.interactions = List.copyOf(Objects.requireNonNull(interactions, "interactions"));
        }

        String plannerProof() {
            return plannerProof;
        }

        List<InteractionPlan> interactions() {
            return interactions;
        }
    }

    @FunctionalInterface
    private interface PreviewOracle {
        Optional<InteractionPlan> preview(
                SchematicScaffoldFeasibility.ActionPlan action, PlacementRecipe recipe);
    }

    /**
     * A bounded, approved-policy fixture returned only to the same-package self-test.  The
     * production authority remains the packaged policy and is never changed by this value.
     */
    static record ApprovedPreviewFixture(
            SchematicBuildSiteSelector.Selection selection,
            SchematicBuildSiteSelectionCodec.Identity identity,
            SchematicBlueprint.Dimensions dimensions,
            String orientedFingerprint,
            SchematicResolverPreviewReceipt receipt,
            SchematicCatalogEntry entry
    ) {
    }

    /**
     * Admission-only regression result for an ordered plan whose supports are not live yet.
     * The projection used to obtain this result is never a world mutation or an execution receipt.
     */
    static record SequencePreviewFixture(
            boolean issuedAgainstEmptyLiveSupport,
            boolean invalidPlanRejected,
            boolean typedProjectionRejected,
            boolean frozenTargetClearAccepted,
            boolean previewUsedExecutionOrder,
            boolean receiptRetainedCanonicalOrder
    ) {
    }

    /** Pure geometry result shared by live admission and the deterministic projection fixture. */
    static record ProjectedSupportGeometry(
            BlockPos target,
            BlockPos clickedPos,
            Direction face,
            Vec3 hitLocation,
            List<BlockPos> footprint
    ) {
    }

    static record ApprovedCropAuthorityFixture(
            CropOperatorAuthority authority,
            CropOperatorMutationPlan mutationPlan,
            boolean taggedRejected,
            boolean countedRejected,
            boolean targetRejected,
            boolean operationMismatchRejected
    ) {
    }

    static record ApprovedCompoundCauldronFixture(
            boolean canonicalSequences,
            boolean canonicalResumeStates,
            boolean foreignRejected,
            boolean exactInputsAndReturns,
            boolean prestateClearReceiptAccepted,
            CompoundCauldronPlan levelOneFromAir,
            CompoundCauldronPlan levelOneHostResume,
            CompoundCauldronPlan levelOneResume,
            PlacementInputDemand admissionDemand
    ) {
    }

    public record PlacementRecipe(
            String recipeId,
            ResourceKey itemKey,
            Item item,
            int itemUnits,
            Family family,
            boolean carriesBlockEntityPayload,
            boolean supportsWaterlogging,
            VanillaPlacementPolicy.Contract contract
    ) {
        public PlacementRecipe {
            recipeId = requireToken(recipeId, "recipeId");
            Objects.requireNonNull(itemKey, "itemKey");
            Objects.requireNonNull(item, "item");
            if (itemUnits < 1 || itemUnits > MAX_ITEM_UNITS_PER_UNIT) {
                throw new IllegalArgumentException("itemUnits out of bounds");
            }
            Objects.requireNonNull(family, "family");
            Objects.requireNonNull(contract, "contract");
        }

        private static String requireToken(String value, String field) {
            Objects.requireNonNull(value, field);
            if (value.length() < 1 || value.length() > 128 || !value.matches("[a-z0-9_./:-]+")) {
                throw new IllegalArgumentException(field + " is not a bounded token");
            }
            return value;
        }
    }

    public record Resolution(
            Kind kind,
            String reasonToken,
            BlockState desiredState,
            PlacementRecipe recipe
    ) {
        public Resolution {
            Objects.requireNonNull(kind, "kind");
            reasonToken = boundedReason(reasonToken);
            if (kind == Kind.SUPPORTED) {
                Objects.requireNonNull(desiredState, "desiredState");
                Objects.requireNonNull(recipe, "recipe");
            }
        }

        public boolean supported() {
            return kind == Kind.SUPPORTED;
        }
    }

    /** Returns the immutable, packaged policy view used by this resolver. */
    public static List<PolicyRow> policyRows() {
        return List.copyOf(POLICY.values());
    }

    /** True only when the typed schema-v2 authority loaded and matched the live vanilla registry. */
    public static boolean policyAuthorityAvailable() {
        return POLICY_AUTHORITY.available();
    }

    /** The exact loaded policy SHA-256 authority token; no policy bytes or caller token are exposed. */
    public static Optional<String> loadedPolicyAuthoritySha256() {
        return Optional.ofNullable(loadedPolicyAuthorityDigest());
    }

    private static PolicyAuthority activePolicyAuthority() {
        PolicyAuthority testAuthority = PREVIEW_TEST_AUTHORITY.get();
        return testAuthority == null ? POLICY_AUTHORITY : testAuthority;
    }

    private static Map<String, PolicyRow> activePolicyRows() {
        return activePolicyAuthority().rows();
    }

    /** Exposes the bounded review gate without exposing raw policy/resource text. */
    public static boolean policyReviewApproved() {
        return POLICY_AUTHORITY.policy() != null
                && POLICY_AUTHORITY.policy().reviewBinding().approved();
    }

    public static Optional<PolicyRow> policyRow(ResourceLocation blockId) {
        Objects.requireNonNull(blockId, "blockId");
        return Optional.ofNullable(POLICY.get(blockId.toString()));
    }

    /** Package-visible typed contract seam used by family fixtures; no synthetic contract is built here. */
    static Optional<VanillaPlacementPolicy.Contract> policyContract(String contractId) {
        PolicyAuthority authority = activePolicyAuthority();
        return authority.policy() == null ? Optional.empty() : authority.policy().contract(contractId);
    }

    /**
     * Builds one bounded approved-authority fixture from the exact loaded policy.  This is a
     * package-private self-test seam: it copies the immutable parsed policy, changes only the review
     * status in memory, and scopes the copy to the resolver-owned issuance call.  The packaged
     * authority and {@link #policyAuthorityAvailable()} remain pending in the shipped resource.
     * The no-argument shape is intentional: callers cannot supply a catalog row or plan to approve.
     */
    Optional<ApprovedPreviewFixture> approvedPreviewFixture() {
        PolicyAuthority approvedAuthority = approvedTestAuthority();
        if (approvedAuthority == null) return Optional.empty();
        VanillaPlacementPolicy.ReviewBinding approvedBinding =
                approvedAuthority.policy().reviewBinding();
        PolicyAuthority prior = PREVIEW_TEST_AUTHORITY.get();
        PREVIEW_TEST_AUTHORITY.set(approvedAuthority);
        try {
            // Fixed self-test catalog identity; never replace this with a caller-supplied entry.
            SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
            SchematicBlueprint blueprint = entry.blueprint();
            if (blueprint.cells().size() != 1) return Optional.empty();
            BlockPos origin = new BlockPos(8, 64, 8);
            SchematicBlueprint.Cell cell = blueprint.cells().get(0);
            BlockPos target = SchematicBuildSiteSelector.transformed(
                    origin, cell.position(), "NORTH");
            BlockState desired = SchematicBuildSiteSelector.stateOf(cell);
            List<SupportHint> supports = supportHints(target, desired);
            if (supports.isEmpty()) return Optional.empty();
            SupportHint support = supports.get(0);
            List<BlockPos> footprint = footprint(target, desired);
            SchematicScaffoldFeasibility.ActionPlan action =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            target, desired, support, footprint, true);
            Set<BlockPos> finalCells = new HashSet<>();
            for (SchematicBlueprint.Cell expected : blueprint.cells()) {
                finalCells.add(SchematicBuildSiteSelector.transformed(
                        origin, expected.position(), "NORTH"));
            }
            Set<BlockPos> requiredAir = new HashSet<>();
            for (SchematicBlueprint.Point point : entry.requiredAirCells()) {
                requiredAir.add(SchematicBuildSiteSelector.transformed(origin, point, "NORTH"));
            }
            Set<BlockPos> clearance = new HashSet<>();
            for (SchematicBlueprint.Point point : entry.actionClearanceCells()) {
                clearance.add(SchematicBuildSiteSelector.transformed(origin, point, "NORTH"));
            }
            SchematicScaffoldFeasibility.Plan plan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            List.of(action), finalCells, requiredAir, clearance);
            String orientedFingerprint = SchematicBlueprintCodec.orientedFingerprintSha256(
                    blueprint, SchematicBlueprint.CardinalRotation.NORTH);
            SchematicBuildSiteSelectionCodec.Identity identity =
                    SchematicBuildSiteSelectionCodec.Identity.from(
                            entry, approvedBinding.placementPolicySha256());
            Optional<SchematicResolverPreviewReceipt> receipt = issuePreviewReceipt(
                    identity, orientedFingerprint, plan, (frozenAction, recipe) -> {
                        BlockPos clicked = frozenAction.supportHint().clickedPos();
                        Direction face = frozenAction.supportHint().face();
                        Vec3 hit = Vec3.atCenterOf(clicked).add(
                                face.getStepX() * 0.5D, face.getStepY() * 0.5D,
                                face.getStepZ() * 0.5D);
                        return Optional.of(new InteractionPlan(
                                frozenAction.target(), clicked, face, hit,
                                0.0F, 0.0F, false, frozenAction.placementFootprint()));
                    });
            if (receipt.isEmpty()) return Optional.empty();
            SchematicBuildSiteSelector.Selection selection =
                    new SchematicBuildSiteSelector.Selection(
                            SchematicBuildSiteSelector.Status.SELECTED, origin, "NORTH", null, 1, plan);
            return Optional.of(new ApprovedPreviewFixture(selection, identity,
                    entry.dimensions(), orientedFingerprint, receipt.get(), entry));
        } finally {
            if (prior == null) PREVIEW_TEST_AUTHORITY.remove();
            else PREVIEW_TEST_AUTHORITY.set(prior);
        }
    }

    /**
     * Deterministic two-tier enchanting admission fixture.  Both live support cells start as AIR;
     * the only support visible to the preview oracle is the planner's read-only dirt projection.
     * The second half deliberately uses a support outside that projection and must fail closed.
     */
    Optional<SequencePreviewFixture> sequenceAwarePreviewFixture() {
        PolicyAuthority approvedAuthority = approvedTestAuthority();
        if (approvedAuthority == null) return Optional.empty();
        VanillaPlacementPolicy.ReviewBinding approvedBinding =
                approvedAuthority.policy().reviewBinding();
        PolicyAuthority prior = PREVIEW_TEST_AUTHORITY.get();
        PREVIEW_TEST_AUTHORITY.set(approvedAuthority);
        try {
            SchematicCatalogEntry entry = SchematicBuildSiteSelectorSelfTest.entry();
            SchematicBlueprint blueprint = entry.blueprint();
            if (blueprint.cells().size() != 1) return Optional.empty();
            BlockState desired = SchematicBuildSiteSelector.stateOf(blueprint.cells().get(0));
            BlockPos lower = new BlockPos(8, 64, 8);
            BlockPos upper = lower.above();
            Set<BlockPos> finalCells = Set.of(lower, upper);
            SchematicScaffoldFeasibility.ObservationSource emptySupportWorld =
                    new SchematicScaffoldFeasibility.ObservationSource() {
                @Override
                public SchematicBuildSiteSelector.CellObservation observe(BlockPos position) {
                    boolean sturdy = position.getY() <= 62;
                    return new SchematicBuildSiteSelector.CellObservation(
                            true, true, true, sturdy ? Blocks.STONE.defaultBlockState()
                                    : Blocks.AIR.defaultBlockState(), false, sturdy);
                }

                @Override
                public boolean finalStateSurvivesSupportRemoval(
                        BlockPos dependent, BlockState finalState, BlockPos support) {
                    return true;
                }
            };
            SchematicScaffoldFeasibility.Plan plan = SchematicScaffoldFeasibility.plan(
                    emptySupportWorld, finalCells, Set.of(), Set.of(),
                    List.of(new SchematicScaffoldFeasibility.ActionRequest(lower, desired, true),
                            new SchematicScaffoldFeasibility.ActionRequest(upper, desired, true)));
            if (!plan.plannerProven() || !plan.feasible() || plan.actionPlans().size() != 2
                    || plan.dirtPositions().isEmpty()
                    || plan.dirtPositions().stream().anyMatch(position ->
                            !emptySupportWorld.observe(position).state().isAir())) {
                return Optional.empty();
            }
            String orientedFingerprint = SchematicBlueprintCodec.orientedFingerprintSha256(
                    blueprint, SchematicBlueprint.CardinalRotation.NORTH);
            SchematicBuildSiteSelectionCodec.Identity identity =
                    SchematicBuildSiteSelectionCodec.Identity.from(
                            entry, approvedBinding.placementPolicySha256());
            Map<BlockPos, BlockState> projectedStates = projectedPreviewStates(plan);
            Optional<SchematicResolverPreviewReceipt> issued = issuePreviewReceipt(
                    identity, orientedFingerprint, plan,
                    (action, recipe) -> projectedFixtureInteraction(recipe, action, projectedStates));

            SchematicScaffoldFeasibility.ActionPlan lowerAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            lower, desired,
                            new SupportHint(lower.below(), Direction.UP), List.of(lower), true);
            SchematicScaffoldFeasibility.ActionPlan upperAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            upper, desired,
                            new SupportHint(lower, Direction.UP), List.of(upper), true);
            Resolution ordinary = resolve(desired, ExecutionMode.SURVIVAL_RECIPE);
            boolean frozenTargetClearAccepted = ordinary.supported()
                    && projectedAdmissionGeometry(
                    ordinary.recipe(), lowerAction, Blocks.AIR.defaultBlockState(),
                    null, false, Blocks.STONE.defaultBlockState(), true,
                    Blocks.AIR.defaultBlockState(), Blocks.TALL_GRASS.defaultBlockState()).isPresent()
                    && projectedAdmissionGeometry(
                    ordinary.recipe(), lowerAction, Blocks.AIR.defaultBlockState(),
                    null, false, Blocks.STONE.defaultBlockState(), true,
                    null, Blocks.TALL_GRASS.defaultBlockState()).isEmpty();
            SchematicScaffoldFeasibility.Plan priorPlacementPlan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            List.of(lowerAction, upperAction), finalCells, Set.of(), Set.of());
            Map<BlockPos, BlockState> priorProjection = new HashMap<>();
            priorProjection.put(lower.below(), Blocks.DIRT.defaultBlockState());
            Optional<SchematicResolverPreviewReceipt> priorPlacement = issuePreviewReceipt(
                    identity, orientedFingerprint, priorPlacementPlan,
                    (action, recipe) -> projectedFixtureInteraction(recipe, action, priorProjection));

            SchematicScaffoldFeasibility.ActionPlan outsideSupportAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            upper, desired,
                            new SupportHint(new BlockPos(900, 64, 900), Direction.UP),
                            List.of(upper), true);
            SchematicScaffoldFeasibility.Plan invalidPlan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            List.of(lowerAction, outsideSupportAction), finalCells, Set.of(), Set.of());
            Map<BlockPos, BlockState> invalidProjection = new HashMap<>();
            invalidProjection.put(lower.below(), Blocks.DIRT.defaultBlockState());
            Optional<SchematicResolverPreviewReceipt> invalid = issuePreviewReceipt(
                    identity, orientedFingerprint, invalidPlan,
                    (action, recipe) -> projectedFixtureInteraction(recipe, action, invalidProjection));

            Resolution cropResolution = resolve(Blocks.WHEAT.defaultBlockState(), ExecutionMode.SURVIVAL_RECIPE);
            Resolution pottedResolution = resolve(
                    Blocks.POTTED_OAK_SAPLING.defaultBlockState(), ExecutionMode.SURVIVAL_RECIPE);
            if (!cropResolution.supported() || !pottedResolution.supported()) return Optional.empty();
            BlockPos cropTarget = new BlockPos(20, 64, 20);
            BlockPos pottedTarget = new BlockPos(22, 64, 20);
            SchematicScaffoldFeasibility.ActionPlan cropAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            cropTarget, Blocks.WHEAT.defaultBlockState(),
                            new SupportHint(cropTarget.below(), Direction.UP), List.of(cropTarget), true);
            SchematicScaffoldFeasibility.ActionPlan pottedAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            pottedTarget, Blocks.POTTED_OAK_SAPLING.defaultBlockState(),
                            new SupportHint(pottedTarget.below(), Direction.UP), List.of(pottedTarget), true);
            Map<BlockPos, BlockState> typedProjection = new HashMap<>();
            typedProjection.put(cropTarget.below(), Blocks.DIRT.defaultBlockState());
            typedProjection.put(pottedTarget.below(), Blocks.DIRT.defaultBlockState());
            boolean typedProjectionRejected = projectedFixtureInteraction(
                    cropResolution.recipe(), cropAction, typedProjection).isEmpty()
                    && projectedFixtureInteraction(
                    pottedResolution.recipe(), pottedAction, typedProjection).isEmpty();

            // Force canonical x/y/z order to disagree with runtime y/x/z order. Preview must
            // execute bottom-up, while the opaque receipt and attached plan remain canonical.
            BlockPos runtimeFirst = new BlockPos(20, 64, 20);
            BlockPos canonicalFirst = new BlockPos(8, 65, 8);
            SchematicScaffoldFeasibility.ActionPlan runtimeFirstAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            runtimeFirst, desired,
                            new SupportHint(runtimeFirst.below(), Direction.UP),
                            List.of(runtimeFirst), true);
            SchematicScaffoldFeasibility.ActionPlan canonicalFirstAction =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            canonicalFirst, desired,
                            new SupportHint(canonicalFirst.below(), Direction.UP),
                            List.of(canonicalFirst), true);
            SchematicScaffoldFeasibility.Plan orderConflictPlan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            List.of(runtimeFirstAction, canonicalFirstAction),
                            Set.of(runtimeFirst, canonicalFirst), Set.of(), Set.of());
            Map<BlockPos, BlockState> orderProjection = new HashMap<>();
            orderProjection.put(runtimeFirst.below(), Blocks.DIRT.defaultBlockState());
            orderProjection.put(canonicalFirst.below(), Blocks.DIRT.defaultBlockState());
            List<BlockPos> previewOrder = new ArrayList<>();
            Optional<SchematicResolverPreviewReceipt> orderedReceipt = issuePreviewReceipt(
                    identity, orientedFingerprint, orderConflictPlan, (action, recipe) -> {
                        previewOrder.add(action.target());
                        return projectedFixtureInteraction(recipe, action, orderProjection);
                    });
            boolean previewUsedExecutionOrder = previewOrder.equals(
                    List.of(runtimeFirst, canonicalFirst));
            boolean receiptRetainedCanonicalOrder = orderedReceipt
                    .map(receipt -> receipt.attachTo(orderConflictPlan))
                    .filter(attachedPlan -> attachedPlan.actionPlans().stream()
                            .map(SchematicScaffoldFeasibility.ActionPlan::target)
                            .toList().equals(List.of(canonicalFirst, runtimeFirst)))
                    .filter(attachedPlan -> SchematicResolverPreviewReceipt.expectedDigest(
                            identity, orientedFingerprint, attachedPlan) != null)
                    .isPresent();
            return Optional.of(new SequencePreviewFixture(
                    issued.isPresent() && priorPlacement.isPresent(), invalid.isEmpty(),
                    typedProjectionRejected, frozenTargetClearAccepted,
                    previewUsedExecutionOrder, receiptRetainedCanonicalOrder));
        } finally {
            if (prior == null) PREVIEW_TEST_AUTHORITY.remove();
            else PREVIEW_TEST_AUTHORITY.set(prior);
        }
    }

    /** Regression seam: an exact state preview at the clicked AIR cell is not a preview at the upper target. */
    boolean offTargetPlacementPreviewRejectedFixture() {
        BlockPos clickedAir = new BlockPos(8, 64, 8);
        BlockPos requestedUpper = clickedAir.above();
        BlockState bookshelf = Blocks.BOOKSHELF.defaultBlockState();
        return placementStateAtTarget(
                requestedUpper, new VirtualPlacement(clickedAir, bookshelf)).isEmpty()
                && placementStateAtTarget(
                requestedUpper, new VirtualPlacement(requestedUpper, bookshelf))
                .filter(bookshelf::equals).isPresent();
    }

    private static Optional<InteractionPlan> projectedFixtureInteraction(
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            Map<BlockPos, BlockState> projectedStates) {
        if (recipe == null || action == null || projectedStates == null) return Optional.empty();
        SupportHint support = action.supportHint();
        BlockState projectedSupport = support == null ? null : projectedStates.get(support.clickedPos());
        Optional<ProjectedSupportGeometry> geometry = projectedSupportGeometry(
                recipe, action, Blocks.AIR.defaultBlockState(), projectedSupport,
                projectedSupport != null && !projectedSupport.isAir(), false);
        if (geometry.isEmpty()) return Optional.empty();
        rememberProjectedAction(projectedStates, action);
        ProjectedSupportGeometry value = geometry.get();
        return Optional.of(new InteractionPlan(value.target(), value.clickedPos(), value.face(),
                value.hitLocation(), 0.0F, 0.0F, false, value.footprint()));
    }

    Optional<ApprovedCropAuthorityFixture> approvedCropAuthorityFixture() {
        PolicyAuthority approvedAuthority = approvedTestAuthority();
        if (approvedAuthority == null) return Optional.empty();
        PolicyAuthority prior = PREVIEW_TEST_AUTHORITY.get();
        PREVIEW_TEST_AUTHORITY.set(approvedAuthority);
        try {
            UUID operationId = UUID.nameUUIDFromBytes(
                    "approved-crop-operator-fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            BlockPos target = new BlockPos(12, 64, 12);
            BlockState desired = Blocks.WHEAT.defaultBlockState()
                    .setValue(BlockStateProperties.AGE_7, 7);
            SupportHint support = new SupportHint(target.below(), Direction.UP);
            Vec3 hit = Vec3.atCenterOf(support.clickedPos()).add(0.0D, 0.5D, 0.0D);
            InteractionPlan interaction = new InteractionPlan(target, support.clickedPos(),
                    support.face(), hit, 0.0F, 0.0F, false, List.of(target));
            SchematicScaffoldFeasibility.ActionPlan action =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            target, desired, support, interaction, List.of(target), true);
            SchematicScaffoldFeasibility.Plan plan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(List.of(action));
            SchematicBuildSiteSelector.Selection selection =
                    new SchematicBuildSiteSelector.Selection(
                            SchematicBuildSiteSelector.Status.SELECTED, target, "NORTH", null, 1, plan);
            String policyDigest = loadedPolicyAuthorityDigest();
            SchematicBuildSiteSelectionCodec.Identity identity =
                    new SchematicBuildSiteSelectionCodec.Identity(
                            "crop_fixture@1:" + "a".repeat(64), 1, "a".repeat(64),
                            "b".repeat(64), policyDigest, true);
            SchematicBuildSiteSelectionCodec.Authority siteAuthority =
                    SchematicBuildSiteSelectionCodec.Authority.freeze(
                            selection, identity, new SchematicBlueprint.Dimensions(1, 1, 1),
                            "c".repeat(64));
            ItemStack pristine = new ItemStack(Items.WHEAT_SEEDS);
            CropOperatorAuthority authority = issueCropOperatorAuthority(
                    operationId, siteAuthority, target, desired, pristine, true).orElseThrow();
            ItemStack tagged = pristine.copy();
            CompoundTag foreignTag = new CompoundTag();
            foreignTag.putString("fixture", "foreign");
            CustomData.set(DataComponents.CUSTOM_DATA, tagged, foreignTag);
            ItemStack counted = pristine.copy();
            counted.setCount(2);
            PolicyRow row = policyRowForState(desired);
            VanillaPlacementPolicy.Contract contract = operatorFreeCropContract(row).orElseThrow();
            CropOperatorMutationPlan mutationPlan = new CropOperatorMutationPlan(
                    target, desired, Blocks.AIR.defaultBlockState(), List.of(target), authority,
                    contract, "operator_authorized_age_override", 0);
            boolean operationMismatch = !authority.matches(
                     UUID.nameUUIDFromBytes("other-operation".getBytes(
                             java.nio.charset.StandardCharsets.UTF_8)),
                     target, desired, resourceKeys.key(pristine), policyDigest, true, contract);
            return Optional.of(new ApprovedCropAuthorityFixture(
                    authority, mutationPlan,
                    issueCropOperatorAuthority(operationId, siteAuthority, target, desired, tagged,
                            true).isEmpty(),
                    issueCropOperatorAuthority(operationId, siteAuthority, target, desired, counted,
                            true).isEmpty(),
                    issueCropOperatorAuthority(operationId, siteAuthority, target.above(), desired,
                            pristine, true).isEmpty(),
                    operationMismatch));
        } finally {
            if (prior == null) PREVIEW_TEST_AUTHORITY.remove();
            else PREVIEW_TEST_AUTHORITY.set(prior);
        }
    }

    Optional<ApprovedCompoundCauldronFixture> approvedCompoundCauldronFixture() {
        PolicyAuthority approvedAuthority = approvedTestAuthority();
        if (approvedAuthority == null) return Optional.empty();
        PolicyAuthority prior = PREVIEW_TEST_AUTHORITY.get();
        PREVIEW_TEST_AUTHORITY.set(approvedAuthority);
        try {
            BlockPos target = new BlockPos(16, 64, 16);
            BlockState empty = Blocks.CAULDRON.defaultBlockState();
            BlockState waterOne = Blocks.WATER_CAULDRON.defaultBlockState()
                    .setValue(LayeredCauldronBlock.LEVEL, 1);
            BlockState waterTwo = waterOne.setValue(LayeredCauldronBlock.LEVEL, 2);
            BlockState waterThree = waterOne.setValue(LayeredCauldronBlock.LEVEL, 3);
            List<CompoundCauldronPlan> fresh = List.of(
                    compoundCauldronPlan(target, waterOne, Blocks.AIR.defaultBlockState()).orElseThrow(),
                    compoundCauldronPlan(target, waterTwo, Blocks.AIR.defaultBlockState()).orElseThrow(),
                    compoundCauldronPlan(target, waterThree, Blocks.AIR.defaultBlockState()).orElseThrow());
            CompoundCauldronPlan emptyResume =
                    compoundCauldronPlan(target, waterTwo, empty).orElseThrow();
            CompoundCauldronPlan levelOneResume =
                    compoundCauldronPlan(target, waterTwo, waterOne).orElseThrow();
            CompoundCauldronPlan complete =
                    compoundCauldronPlan(target, waterTwo, waterTwo).orElseThrow();
            CompoundCauldronPlan levelOne = fresh.get(0);
            CompoundCauldronPlan levelTwo = fresh.get(1);
            CompoundCauldronPlan levelThree = fresh.get(2);
            boolean canonicalSequences = canonicalWaterCauldronSequence(waterOne, levelOne.steps())
                    && canonicalWaterCauldronSequence(waterTwo, levelTwo.steps())
                    && canonicalWaterCauldronSequence(waterThree, levelThree.steps())
                    && levelOne.nextStepIndex() == 0 && levelTwo.nextStepIndex() == 0
                    && levelThree.nextStepIndex() == 0;
            boolean canonicalResumeStates = emptyResume.nextStepIndex() == 1
                    && levelOneResume.nextStepIndex() == 2
                    && complete.complete() && complete.remainingInputUnits() == 0
                    && compoundCauldronPlan(target, waterOne, empty).orElseThrow()
                    .nextStepIndex() == 1
                    && compoundCauldronPlan(target, waterThree, empty).orElseThrow()
                    .nextStepIndex() == 1;
            net.minecraft.core.HolderLookup.Provider testRegistries =
                    net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            boolean exactInputsAndReturns = true;
            for (CompoundCauldronPlan plan : fresh) {
                for (CompoundCauldronStep step : plan.steps()) {
                    ItemStack template = step.inputTemplate();
                    exactInputsAndReturns &= compoundInputMatches(testRegistries, step, template);
                    if (step.kind() == CompoundStepKind.HOST_PLACEMENT) {
                        exactInputsAndReturns &= step.outputItem() == Items.AIR
                                && step.outputCount() == 0;
                    } else if (step.inputItem() == Items.POTION) {
                        exactInputsAndReturns &= template
                                .getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY)
                                .is(Potions.WATER)
                                && step.outputItem() == Items.GLASS_BOTTLE
                                && step.outputCount() == 1
                                && !compoundInputMatches(testRegistries, step, new ItemStack(Items.POTION));
                    } else {
                        exactInputsAndReturns &= step.inputItem() == Items.WATER_BUCKET
                                && step.outputItem() == Items.BUCKET && step.outputCount() == 1;
                    }
                }
            }
            boolean foreignRejected = compoundCauldronPlan(target, waterOne, waterTwo).isEmpty()
                    && compoundCauldronPlan(target, waterTwo, waterThree).isEmpty()
                    && compoundCauldronPlan(target, waterThree, waterOne).isEmpty()
                    && compoundCauldronPlan(target, waterThree, waterTwo).isEmpty()
                    && compoundCauldronPlan(target, waterTwo,
                    Blocks.LAVA_CAULDRON.defaultBlockState()).isEmpty();
            PlacementInputDemand admissionDemand = admissionInputDemand(waterOne).orElseThrow();
            CompoundCauldronPlan levelOneHostResume = compoundCauldronPlan(
                    target, waterOne, Blocks.CAULDRON.defaultBlockState()).orElseThrow();
            boolean prestateClearReceiptAccepted = compoundPrestateClearReceiptAccepted(
                    target, waterOne, levelOne);
            return Optional.of(new ApprovedCompoundCauldronFixture(
                    canonicalSequences, canonicalResumeStates, foreignRejected,
                    exactInputsAndReturns, prestateClearReceiptAccepted,
                    levelOne, levelOneHostResume, levelOneResume, admissionDemand));
        } finally {
            if (prior == null) PREVIEW_TEST_AUTHORITY.remove();
            else PREVIEW_TEST_AUTHORITY.set(prior);
        }
    }

    /** Durable regression for a reviewed compound host placed after one exact terrain clear. */
    private boolean compoundPrestateClearReceiptAccepted(
            BlockPos target,
            BlockState desired,
            CompoundCauldronPlan compound) {
        try {
            Resolution resolution = resolve(desired, ExecutionMode.SURVIVAL_RECIPE);
            if (!resolution.supported()) return false;
            SchematicScaffoldFeasibility.ActionPlan action =
                    new SchematicScaffoldFeasibility.ActionPlan(
                            target, desired, new SupportHint(target, Direction.UP),
                            List.of(target), true);
            if (!projectedCompoundCauldronAccepted(resolution.recipe(), action, compound)) {
                return false;
            }
            SchematicScaffoldFeasibility.Plan plan =
                    SchematicScaffoldFeasibility.Plan.plannerWithoutScaffold(
                            List.of(action), Set.of(target), Set.of(), Set.of());
            String fingerprint = "d".repeat(64);
            SchematicBuildSiteSelectionCodec.Identity identity =
                    new SchematicBuildSiteSelectionCodec.Identity(
                            "compound_clear_fixture@1:" + fingerprint, 1, fingerprint,
                            "e".repeat(64), loadedPolicyAuthorityDigest(), true);
            Optional<SchematicResolverPreviewReceipt> issued = issuePreviewReceipt(
                    identity, "f".repeat(64), plan, (frozenAction, frozenRecipe) -> {
                        if (!projectedCompoundCauldronAccepted(
                                frozenRecipe, frozenAction, compound)) {
                            return Optional.empty();
                        }
                        Vec3 hit = Vec3.atCenterOf(target).add(0.0D, 0.5D, 0.0D);
                        InteractionPlan geometry = new InteractionPlan(
                                target, target, Direction.UP, hit,
                                0.0F, 0.0F, false, frozenAction.placementFootprint());
                        HostInteractionPlan handoff = new HostInteractionPlan(
                                geometry, null, null, null, null, compound,
                                frozenRecipe.contract().reconciliationVerifier());
                        return Optional.of(geometry.withHostHandoff(handoff));
                    });
            if (issued.isEmpty()) return false;
            BlockState stone = Blocks.STONE.defaultBlockState();
            SchematicPrestateClearPlan clearPlan = new SchematicPrestateClearPlan(List.of(
                    new SchematicPrestateClearPlan.Entry(
                            target, stone, "", FarmBreakToolRequirement.none(stone),
                            SchematicPrestateClearPlan.Reason.FINAL_CONFLICT)));
            SchematicBuildSiteSelector.Selection selection =
                    new SchematicBuildSiteSelector.Selection(
                            SchematicBuildSiteSelector.Status.SELECTED, target, "NORTH", null, 1,
                            plan, clearPlan);
            SchematicBuildSiteSelector.Selection sealed =
                    SchematicBuildSiteSelectionCodec.withResolverInteractions(
                            selection, issued.orElseThrow());
            SchematicBuildSiteSelectionCodec.Authority restored =
                    SchematicBuildSiteSelectionCodec.decode(
                            SchematicBuildSiteSelectionCodec.encode(
                                    SchematicBuildSiteSelectionCodec.Authority.freeze(
                                            sealed, identity,
                                            new SchematicBlueprint.Dimensions(1, 1, 1),
                                            "f".repeat(64))));
            InteractionPlan restoredInteraction = restored.selection().scaffoldPlan()
                    .actionPlans().get(0).interactionPlan();
            return restored.selection().prestateClearPlan().contains(target)
                    && restoredInteraction != null
                    && restoredInteraction.hostHandoff() != null
                    && restoredInteraction.hostHandoff().isCompound()
                    && restoredInteraction.hostHandoff().compound().equals(compound);
        } catch (RuntimeException invalidFixture) {
            return false;
        }
    }

    private static PolicyAuthority approvedTestAuthority() {
        VanillaPlacementPolicy.Policy loaded = POLICY_AUTHORITY.policy();
        if (loaded == null) return null;
        VanillaPlacementPolicy.ReviewBinding binding = loaded.reviewBinding();
        VanillaPlacementPolicy.ReviewBinding approvedBinding = new VanillaPlacementPolicy.ReviewBinding(
                binding.schemaVersion(), "APPROVED", binding.authorityResource(),
                binding.placementPolicySha256(), binding.blockEntityPolicySha256(),
                binding.fixtureVectorCorpusSha256(), binding.normalizerDigest(),
                binding.payloadIdentities(), binding.decodedReviewFacts());
        VanillaPlacementPolicy.Policy approvedPolicy = new VanillaPlacementPolicy.Policy(
                loaded.schemaVersion(), loaded.minecraftVersion(), loaded.policyId(),
                loaded.registrySource(), loaded.exactRegisteredCount(), loaded.registryBlockIds(),
                loaded.rows(), loaded.contracts(), loaded.fixtures(), loaded.compoundRecipes(), approvedBinding);
        approvedPolicy.requireExactRegistry(loaded.registryBlockIds());
        Map<String, PolicyRow> approvedRows = new LinkedHashMap<>();
        for (VanillaPlacementPolicy.Row row : approvedPolicy.rows()) {
            approvedRows.put(row.blockId(), new PolicyRow(row));
        }
        return new PolicyAuthority(approvedPolicy, approvedRows, null);
    }

    /**
     * Issues the opaque site-preview receipt only after this resolver has produced every
     * interaction from the frozen planner actions and the loaded policy authority.  The caller
     * supplies site identity/fingerprint context, but never an interaction list, planner digest,
     * or preview digest.  This compatibility overload has no protection predicate and therefore
     * cannot issue a host/container receipt; the fenced overload below is the production seam.
     */
    Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            Level level,
            LivingEntity placer) {
        if (level == null || placer == null) {
            return Optional.empty();
        }
        return issuePreviewReceipt(identity, orientedFingerprint, scaffoldPlan, level, placer,
                position -> ChunkReadiness.isReady(level, position), position -> false);
    }

    /**
     * Fenced live issuance seam.  Host/container/fluid actions are previewed through their typed
     * handoff and only enter the sealed receipt when the caller supplies the same loaded and
     * protection predicates used by ordinary execution.
     */
    Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            Level level,
            LivingEntity placer,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        return issuePreviewReceipt(identity, orientedFingerprint, scaffoldPlan, level, placer,
                loaded, writable, Map.of());
    }

    /** Fenced issuance seam with resolver-minted operator crop handoffs supplied by the authority owner. */
    Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            Level level,
            LivingEntity placer,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable,
            Map<BlockPos, CropOperatorMutationPlan> cropPlans) {
        return issuePreviewReceipt(identity, orientedFingerprint, scaffoldPlan, level, placer,
                loaded, writable, cropPlans, Map.of());
    }

    /** Fenced issuance with selector-owned exact clear prestates projected as read-only AIR. */
    private Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            Level level,
            LivingEntity placer,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable,
            Map<BlockPos, CropOperatorMutationPlan> cropPlans,
            Map<BlockPos, BlockState> prestateExpectedStates) {
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Prestate checks precede the first ordered action.
        debugAuthorityAction(null);
        debugAuthorityPhase("live_preview_context");
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        if (level == null || placer == null || loaded == null || writable == null) {
            return Optional.empty();
        }
        if (cropPlans == null || prestateExpectedStates == null) return Optional.empty();
        if (scaffoldPlan == null) return Optional.empty();
        // Admission projects only the frozen scaffold/final states.  It never writes to Level;
        // PlaceSchematicUnitTask must still repeat its live target/support/footprint checks before
        // each actual interaction.
        Map<BlockPos, BlockState> projectedStates = projectedPreviewStates(
                scaffoldPlan, prestateExpectedStates);
        debugAuthorityPhase("live_clear_prestate"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        for (Map.Entry<BlockPos, BlockState> prestate : prestateExpectedStates.entrySet()) {
            debugAuthorityAction(null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] An unread row has no inherited observation.
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Preserve short-circuiting and each original Level read.
            if (prestate.getKey() == null || prestate.getValue() == null
                    || !loaded.test(prestate.getKey()) || !writable.test(prestate.getKey())
                    || debugAuthorityReject(!debugAuthorityObserved(level.getBlockState(prestate.getKey()),
                    prestate.getValue()).equals(prestate.getValue()), "clear_prestate_mismatch", prestate.getKey())
                    || debugAuthorityReject(!removalNeighborStatesUnchanged(level, prestate.getKey(), loaded),
                    "clear_prestate_neighbor_change", prestate.getKey())) {
                debugAuthorityReject(true, "clear_prestate_invalid_row", prestate.getKey());
                return Optional.empty();
            }
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        }
        return issuePreviewReceipt(identity, orientedFingerprint, scaffoldPlan, (action, recipe) -> {
            BlockState liveObserved = level.getBlockState(action.target());
            BlockState frozenPrestate = prestateExpectedStates.get(action.target());
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Snapshots already read by the production oracle.
            debugAuthorityObserved(liveObserved, frozenPrestate);
            debugAuthorityPhase("live_action_prestate");
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            if (frozenPrestate != null && !liveObserved.equals(frozenPrestate)) {
                debugAuthorityReject(true, "action_prestate_mismatch", action.target()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            BlockState observed = frozenPrestate == null
                    ? liveObserved : Blocks.AIR.defaultBlockState();
            CropOperatorMutationPlan crop = cropPlans.get(action.target());
            if (crop != null) {
                debugAuthorityPhase("crop_preview"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                if (frozenPrestate != null) return Optional.empty();
                if (!crop.target().equals(action.target()) || !crop.desiredState().equals(action.desired())
                        || !observed.equals(crop.expectedObserved())) return Optional.empty();
                if (!hasLoadedPreviewHalo(level, action.target(), action.desired(), action.target())
                        || !listenerFenceSafe(level, action.target(), loaded, writable)
                        || !livePropagationSafe(level,
                        previewReadHalo(action.target(), action.desired(), action.target()), loaded)
                        || !liveMutationClosureSafe(level, action.target(), action.desired(), loaded)) {
                    return Optional.empty();
                }
                for (BlockPos position : crop.mutationFootprint()) {
                    if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
                }
                Vec3 hit = Vec3.atCenterOf(action.target()).add(0.0D, 0.5D, 0.0D);
                float[] aim = aim(placer, hit);
                InteractionPlan geometry = new InteractionPlan(action.target(), action.target(),
                        Direction.UP, hit, aim[0], aim[1], false, action.placementFootprint());
                rememberProjectedAction(projectedStates, action);
                return Optional.of(geometry.withHostHandoff(new HostInteractionPlan(
                        geometry, null, null, null, crop, null,
                        crop.authorityContract().reconciliationVerifier())));
            }
            if (debugAuthorityReject(recipe == null, "preview_recipe_missing", action.target())) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            String adapter = resolve(action.desired()).supported()
                    && !resolve(action.desired()).recipe().contract().actionSequence().isEmpty()
                    ? resolve(action.desired()).recipe().contract().actionSequence().get(0).adapterId() : "";
            Optional<CompoundCauldronPlan> compound = isCauldronAdapter(adapter)
                    ? compoundCauldronPlan(action.target(), action.desired(), observed) : Optional.empty();
            boolean projectedCompound = frozenPrestate != null
                    && compound.filter(value -> projectedCompoundCauldronAccepted(
                    recipe, action, value)).isPresent();
            if (frozenPrestate != null && (isPottedAdapter(adapter)
                    || isFluidSourceAdapter(adapter) || isCropAdapter(adapter)
                    || isCauldronAdapter(adapter) && !projectedCompound)) {
                debugAuthorityReject(true, "typed_adapter_projected_clear_denied", action.target()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            ItemStack stack = compound.flatMap(CompoundCauldronPlan::nextStep)
                    .map(CompoundCauldronStep::inputTemplate)
                    .orElseGet(() -> new ItemStack(recipe.item(), recipe.itemUnits()));
            BlockPos clicked = action.supportHint() == null
                    ? action.target() : action.supportHint().clickedPos();
            debugAuthorityPhase("preview_halo"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            if (!hasLoadedPreviewHalo(level, action.target(), action.desired(), clicked)) {
                return Optional.empty();
            }
            // Every ordinary or typed placement may emit a game event. Fence the complete
            // listener radius before issuing any opaque interaction receipt, not only host paths.
            debugAuthorityPhase("listener_fence"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            if (!listenerFenceSafe(level, action.target(), loaded, writable)) {
                return Optional.empty();
            }
            if (isPottedAdapter(adapter) || isCauldronAdapter(adapter)
                    || isFluidSourceAdapter(adapter) || isCropAdapter(adapter)) {
                debugAuthorityPhase("typed_interaction_preview"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                Optional<InteractionPlan> preview = projectedCompound
                        ? previewCompoundAgainstProjectedClear(
                        level, placer, recipe, action, compound.orElseThrow(), loaded, writable)
                        : plan(level, placer, stack, action.target(), action.desired(), observed,
                        loaded, writable).map(value -> value.geometry().withHostHandoff(value));
                preview.ifPresent(value -> rememberProjectedAction(projectedStates, action));
                return preview;
            }
            debugAuthorityPhase("ordinary_interaction_preview"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            Optional<InteractionPlan> preview = plan(level, placer, stack, action.target(),
                    action.desired(), observed, action.supportHint());
            if (preview.isEmpty()) {
                debugAuthorityFallback(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] A failed live candidate may still recover.
                preview = previewAgainstProjectedSupport(level, placer, recipe, action, observed,
                        loaded, writable, projectedStates);
            }
            preview.ifPresent(value -> rememberProjectedAction(projectedStates, action));
            return preview;
        }, cropPlans);
    }

    private static Map<BlockPos, BlockState> projectedPreviewStates(
            SchematicScaffoldFeasibility.Plan scaffoldPlan) {
        return projectedPreviewStates(scaffoldPlan, Map.of());
    }

    private static Map<BlockPos, BlockState> projectedPreviewStates(
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            Map<BlockPos, BlockState> prestateExpectedStates) {
        Map<BlockPos, BlockState> projected = new HashMap<>();
        if (prestateExpectedStates != null) {
            for (BlockPos position : prestateExpectedStates.keySet()) {
                projected.put(position.immutable(), Blocks.AIR.defaultBlockState());
            }
        }
        for (BlockPos position : scaffoldPlan.dirtPositions()) {
            projected.put(position.immutable(), SchematicScaffoldFeasibility.Plan.dirtState());
        }
        return projected;
    }

    private static void rememberProjectedAction(
            Map<BlockPos, BlockState> projectedStates,
            SchematicScaffoldFeasibility.ActionPlan action) {
        projectedStates.put(action.target().immutable(), action.desired());
    }

    /**
     * Read-only admission fallback for an ordinary item whose frozen support or target differs from
     * the future clear/placement projection. The exact frozen support remains authoritative. This
     * does not preview typed host/crop handoffs and never changes the live Level.
     */
    private static Optional<InteractionPlan> previewAgainstProjectedSupport(
            Level level,
            LivingEntity placer,
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            BlockState observed,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable,
            Map<BlockPos, BlockState> projectedStates) {
        if (level == null || placer == null || loaded == null || writable == null
                || projectedStates == null || action == null) {
            return Optional.empty();
        }
        SupportHint support = action.supportHint();
        if (support == null) return Optional.empty();
        BlockPos clicked = support.clickedPos();
        BlockState projectedSupport = projectedStates.get(clicked);
        BlockState liveSupport = level.getBlockState(clicked);
        debugAuthoritySupport(projectedSupport, liveSupport); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        BlockState projectedTarget = projectedStates.get(action.target());
        BlockState liveTarget = level.getBlockState(action.target());
        Optional<ProjectedSupportGeometry> geometry = projectedAdmissionGeometry(
                recipe, action, observed,
                projectedSupport,
                projectedSupport != null
                        && projectedSupport.isFaceSturdy(level, clicked, support.face()),
                liveSupport, liveSupport.isFaceSturdy(level, clicked, support.face()),
                projectedTarget, liveTarget);
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Inner geometry checks retain their first failure.
        if (debugAuthorityReject(geometry.isEmpty(), "projected_geometry_unavailable", clicked)
                || !loaded.test(clicked)
                || !writable.test(clicked)
                || !hasLoadedPreviewHalo(level, action.target(), action.desired(), clicked)
                || !listenerFenceSafe(level, action.target(), loaded, writable)) {
            return Optional.empty();
        }
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        for (BlockPos position : action.placementFootprint()) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        float[] aim = aim(placer, geometry.get().hitLocation());
        return Optional.of(new InteractionPlan(
                geometry.get().target(), geometry.get().clickedPos(), geometry.get().face(),
                geometry.get().hitLocation(), aim[0], aim[1], false, geometry.get().footprint()));
    }

    /**
     * Read-only admission of the reviewed AIR-to-water-cauldron compound sequence after an exact
     * selector-owned clear. The live target is still the frozen prestate here; the clear receipt
     * independently proves its AIR transition before the compound host placement may execute.
     */
    private static Optional<InteractionPlan> previewCompoundAgainstProjectedClear(
            Level level,
            LivingEntity placer,
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            CompoundCauldronPlan compound,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || placer == null || loaded == null || writable == null
                || !projectedCompoundCauldronAccepted(recipe, action, compound)) {
            return Optional.empty();
        }
        BlockPos target = action.target();
        if (!loaded.test(target) || !writable.test(target)
                || !hasLoadedPreviewHalo(level, target, action.desired(), target)
                || !listenerFenceSafe(level, target, loaded, writable)
                || !livePropagationSafe(level, previewReadHalo(target, action.desired(), target), loaded)
                || !liveMutationClosureSafe(level, target, action.desired(), loaded)) {
            return Optional.empty();
        }
        for (BlockPos position : action.placementFootprint()) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        try {
            for (BlockPos position : liveMutationFootprint(level, target, action.desired(), loaded)) {
                if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
            }
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        Vec3 hit = Vec3.atCenterOf(target).add(0.0D, 0.5D, 0.0D);
        float[] aim = aim(placer, hit);
        InteractionPlan geometry = new InteractionPlan(target, target, Direction.UP, hit,
                aim[0], aim[1], false, action.placementFootprint());
        HostInteractionPlan handoff = new HostInteractionPlan(
                geometry, null, null, null, null, compound,
                recipe.contract().reconciliationVerifier());
        return Optional.of(geometry.withHostHandoff(handoff));
    }

    /** Pure identity/geometry gate shared by live admission and the durable-authority regression. */
    static boolean projectedCompoundCauldronAccepted(
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            CompoundCauldronPlan compound) {
        if (recipe == null || action == null || compound == null
                || recipe.contract().safetyClassification()
                != VanillaPlacementPolicy.SafetyClassification.SURVIVAL_RECIPE
                || recipe.contract().actionSequence().isEmpty()
                || !isCauldronAdapter(recipe.contract().actionSequence().get(0).adapterId())
                || !recipe.contract().contractId().equals(compound.contractId())
                || !action.target().equals(compound.target())
                || !action.desired().equals(compound.desiredState())
                || action.supportHint() == null
                || !action.supportHint().clickedPos().equals(action.target())
                || action.supportHint().face() != Direction.UP
                || !recipe.contract().hitFaces().contains(faceToken(Direction.UP))
                || !action.placementFootprint().equals(footprint(action.target(), action.desired()))) {
            return false;
        }
        return compound.nextStep()
                .filter(step -> step.kind() == CompoundStepKind.HOST_PLACEMENT)
                .filter(step -> compoundCauldronStepSafe(Blocks.AIR.defaultBlockState(), step))
                .isPresent();
    }

    /** Pure decision shared by the live wrapper and projected-clear regression fixture. */
    static Optional<ProjectedSupportGeometry> projectedAdmissionGeometry(
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            BlockState observed,
            BlockState projectedSupport,
            boolean projectedFaceSturdy,
            BlockState liveSupport,
            boolean liveFaceSturdy,
            BlockState projectedTarget,
            BlockState liveTarget) {
        Optional<ProjectedSupportGeometry> geometry = projectedSupportGeometry(
                recipe, action, observed, projectedSupport,
                projectedFaceSturdy, liveFaceSturdy);
        boolean targetWillBeCleared = projectedTarget != null && projectedTarget.isAir()
                && liveTarget != null && !liveTarget.isAir();
        if (geometry.isPresent() || !targetWillBeCleared) return geometry;
        debugAuthorityClearFailure(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] The projected-clear alternative may recover.
        BlockState effectiveSupport = projectedSupport == null ? liveSupport : projectedSupport;
        boolean effectiveFaceSturdy = projectedSupport == null
                ? liveFaceSturdy : projectedFaceSturdy;
        return frozenSupportGeometry(
                recipe, action, observed, effectiveSupport, effectiveFaceSturdy);
    }

    /**
     * Pure projected-support admission rule.  The live wrapper supplies sturdy/live-state and
     * loaded/protection evidence; the fixture calls this exact rule with deterministic evidence.
     */
    static Optional<ProjectedSupportGeometry> projectedSupportGeometry(
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            BlockState observed,
            BlockState projectedSupport,
            boolean projectedFaceSturdy,
            boolean liveFaceSturdy) {
        if (debugAuthorityReject(liveFaceSturdy, "projected_support_live_face_already_sturdy", null)) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        return frozenSupportGeometry(
                recipe, action, observed, projectedSupport, projectedFaceSturdy);
    }

    private static Optional<ProjectedSupportGeometry> frozenSupportGeometry(
            PlacementRecipe recipe,
            SchematicScaffoldFeasibility.ActionPlan action,
            BlockState observed,
            BlockState supportState,
            boolean supportFaceSturdy) {
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Each wrapper returns its exact original boolean.
        if (debugAuthorityReject(recipe == null, "projected_recipe_missing", null)
                || debugAuthorityReject(action == null, "projected_action_missing", null)
                || debugAuthorityReject(observed == null, "projected_observed_missing", null)
                || debugAuthorityReject(supportState == null, "projected_support_state_missing", null)
                || debugAuthorityReject(recipe.contract().safetyClassification()
                        != VanillaPlacementPolicy.SafetyClassification.SURVIVAL_RECIPE, "projected_recipe_not_survival", null)
                || debugAuthorityReject(!recipe.contract().support().required(), "projected_contract_support_not_required", null)
                || debugAuthorityReject(recipe.contract().secondaryUse() == VanillaPlacementPolicy.SecondaryUse.REQUIRED,
                        "projected_secondary_use_required", null)
                || debugAuthorityReject(action.supportHint() == null, "projected_frozen_support_missing", null)
                || debugAuthorityReject(!observed.isAir(), "projected_target_not_air", action.target())
                || debugAuthorityReject(supportState.isAir(), "projected_support_is_air", null)
                || debugAuthorityReject(!supportFaceSturdy, "projected_support_face_not_sturdy", null)) {
            return Optional.empty();
        }
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        String adapter = recipe.contract().actionSequence().isEmpty()
                ? "" : recipe.contract().actionSequence().get(0).adapterId();
        if (isPottedAdapter(adapter) || isCauldronAdapter(adapter)
                || isFluidSourceAdapter(adapter) || isCropAdapter(adapter)) {
            debugAuthorityReject(true, "projected_support_typed_adapter", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        SupportHint support = action.supportHint();
        if (!recipe.contract().hitFaces().contains(faceToken(support.face()))) {
            debugAuthorityReject(true, "projected_support_face_not_in_contract", support.clickedPos()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        Vec3 hit = Vec3.atCenterOf(support.clickedPos()).add(
                support.face().getStepX() * 0.5D,
                support.face().getStepY() * 0.5D,
                support.face().getStepZ() * 0.5D);
        return Optional.of(new ProjectedSupportGeometry(
                action.target(), support.clickedPos(), support.face(), hit,
                action.placementFootprint()));
    }

    /**
     * Reconstructs the selector's frozen rows before allowing its clear positions to become
     * projected AIR.  A caller cannot turn an unrelated clear list into placement authority.
     */
    private static Optional<Map<BlockPos, BlockState>> selectorPrestateExpectedStates(
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry) {
        if (selection == null || entry == null || !selection.selected()
                || selection.origin() == null || !selection.scaffoldPlan().plannerProven()) {
            debugAuthorityReject(true, "selector_prestate_selection_unproven", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        try {
            Map<BlockPos, BlockState> expectedRows = new HashMap<>();
            for (SchematicBlueprint.Cell cell : entry.blueprint().cells()) {
                BlockPos target = SchematicBuildSiteSelector.transformed(
                        selection.origin(), cell.position(), selection.rotationToken());
                BlockState expected = SchematicBuildSiteSelector.rotateState(
                        SchematicBuildSiteSelector.stateOf(cell), selection.rotationToken());
                // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Observe the original put exactly once.
                if (debugAuthorityReject(expectedRows.put(target, expected) != null,
                        "selector_prestate_duplicate_target", target)) return Optional.empty();
                // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            }
            if (expectedRows.size() != selection.scaffoldPlan().actionPlans().size()) {
                debugAuthorityReject(true, "selector_prestate_action_count", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            Set<BlockPos> allowedClearPositions = new HashSet<>();
            allowedClearPositions.addAll(selection.scaffoldPlan().finalCells());
            allowedClearPositions.addAll(selection.scaffoldPlan().requiredAirCells());
            allowedClearPositions.addAll(selection.scaffoldPlan().clearanceCells());
            allowedClearPositions.addAll(selection.scaffoldPlan().dirtPositions());
            for (SchematicScaffoldFeasibility.ActionPlan action
                    : selection.scaffoldPlan().actionPlans()) {
                debugAuthorityAction(action); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                BlockState expected = expectedRows.remove(action.target());
                // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Capture frozen row identity without another world read.
                debugAuthorityObserved(expected, action.desired());
                if (debugAuthorityReject(expected == null || !expected.equals(action.desired()),
                        "selector_prestate_desired_mismatch", action.target())) return Optional.empty();
                // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
                allowedClearPositions.addAll(action.placementFootprint());
            }
            if (debugAuthorityReject(!expectedRows.isEmpty(), "selector_prestate_unmatched_rows", null)) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            Map<BlockPos, BlockState> prestates = new HashMap<>();
            for (SchematicPrestateClearPlan.Entry clear
                    : selection.prestateClearPlan().entries()) {
                debugAuthorityAction(null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Clear-list validation is not the preceding action.
                if (debugAuthorityReject(!allowedClearPositions.contains(clear.position()), "selector_prestate_clear_outside_plan", clear.position())) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                prestates.put(clear.position(), clear.expectedState());
            }
            return Optional.of(Map.copyOf(prestates));
        } catch (RuntimeException invalid) {
            debugAuthorityException(invalid); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
    }

    /**
     * Freezes the complete site authority through the resolver-owned preview receipt.  Callers may
     * supply selection/catalog/live context and protection predicates, but cannot supply an
     * interaction list, preview digest, or policy token.
     */
    public Optional<SchematicBuildSiteSelectionCodec.Authority> issueSiteAuthority(
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String orientedFingerprint,
            Level level,
            LivingEntity placer,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        return issueSiteAuthority(selection, entry, orientedFingerprint, level, placer,
                false, loaded, writable);
    }

    /**
     * Free Building is an operation-start authority bit, not a task-local debit switch.  It is
     * copied into the catalog/site identity before the resolver preview is sealed.
     */
    public Optional<SchematicBuildSiteSelectionCodec.Authority> issueSiteAuthority(
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String orientedFingerprint,
            Level level,
            LivingEntity placer,
            boolean freeBuilding,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (selection == null || entry == null || orientedFingerprint == null
                || level == null || placer == null || loaded == null || writable == null) {
            return Optional.empty();
        }
        String policyDigest = loadedPolicyAuthorityDigest();
        if (policyDigest == null) return Optional.empty();
        try {
            Map<BlockPos, BlockState> prestateExpectedStates = selectorPrestateExpectedStates(
                    selection, entry).orElse(null);
            if (prestateExpectedStates == null) return Optional.empty();
            SchematicBuildSiteSelectionCodec.Identity identity =
                    SchematicBuildSiteSelectionCodec.Identity.from(entry, policyDigest, freeBuilding);
            return issuePreviewReceipt(identity, orientedFingerprint, selection.scaffoldPlan(), level,
                    placer, loaded, writable, Map.of(), prestateExpectedStates).map(receipt ->
                    SchematicBuildSiteSelectionCodec.Authority.freeze(
                            SchematicBuildSiteSelectionCodec.withResolverInteractions(selection, receipt),
                            entry, policyDigest, orientedFingerprint, freeBuilding));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /**
     * Operation-bound issuance path used by production.  High-age crop actions receive their
     * zero-debit operator capability here, before the opaque resolver receipt is sealed; callers
     * never receive or construct the crop authority itself.
     */
    public Optional<SchematicBuildSiteSelectionCodec.Authority> issueSiteAuthority(
            UUID operationId,
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String orientedFingerprint,
            Level level,
            LivingEntity placer,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        return issueSiteAuthority(operationId, selection, entry, orientedFingerprint, level, placer,
                false, loaded, writable);
    }

    /** Operation-bound issuance with the frozen Free Building authorization bit. */
    public Optional<SchematicBuildSiteSelectionCodec.Authority> issueSiteAuthority(
            UUID operationId,
            SchematicBuildSiteSelector.Selection selection,
            SchematicCatalogEntry entry,
            String orientedFingerprint,
            Level level,
            LivingEntity placer,
            boolean freeBuilding,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Scope includes every production exit.
        SiteAuthorityProbe debugProbe = debugAuthorityBegin(operationId, selection);
        try {
        if (debugAuthorityReject(operationId == null, "operation_id_missing", null)
                || debugAuthorityReject(selection == null, "selection_missing", null)
                || debugAuthorityReject(entry == null, "catalog_entry_missing", null)
                || debugAuthorityReject(orientedFingerprint == null, "fingerprint_missing", null)
                || debugAuthorityReject(level == null, "level_missing", null)
                || debugAuthorityReject(placer == null, "placer_missing", null)
                || debugAuthorityReject(loaded == null, "loaded_predicate_missing", null)
                || debugAuthorityReject(writable == null, "writable_predicate_missing", null)) return Optional.empty();
        loaded = debugAuthorityPredicate(loaded, "unloaded");
        writable = debugAuthorityPredicate(writable, "not_writable");
        debugAuthorityPhase("policy_digest");
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        String policyDigest = loadedPolicyAuthorityDigest();
        if (policyDigest == null) return Optional.empty();
        try {
            debugAuthorityPhase("selector_prestate"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            Map<BlockPos, BlockState> prestateExpectedStates = selectorPrestateExpectedStates(
                    selection, entry).orElse(null);
            if (prestateExpectedStates == null) return Optional.empty();
            debugAuthorityAction(null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Identity validation belongs to the whole selected site.
            debugAuthorityPhase("authority_identity"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            SchematicBuildSiteSelectionCodec.Identity identity =
                    SchematicBuildSiteSelectionCodec.Identity.from(entry, policyDigest, freeBuilding);
            String bindingDigest = sha256Hex(operationId + "|" + entry.revisionKey().stableId()
                    + "|" + orientedFingerprint + "|" + policyDigest + "|"
                    + freeBuilding + "|"
                    + selection.origin().getX() + "," + selection.origin().getY() + ","
                    + selection.origin().getZ() + "|" + selection.rotationToken());
            Map<BlockPos, CropOperatorMutationPlan> cropPlans = new HashMap<>();
            for (SchematicScaffoldFeasibility.ActionPlan action
                    : selection.scaffoldPlan().actionPlans()) {
                PolicyRow row = policyRowForState(action.desired());
                Optional<VanillaPlacementPolicy.Contract> operator = row == null
                        ? Optional.empty() : operatorFreeCropContract(row);
                if (cropPlacementBaseline(action.desired())) continue;
                if (!operatorCropDesiredAllowed(row, action.desired(), operator.orElse(null))) continue;
                // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Only operator crop actions enter this branch.
                debugAuthorityAction(action);
                debugAuthorityPhase("operator_crop_requires_free_building");
                // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
                if (!freeBuilding) return Optional.empty();
                debugAuthorityPhase("operator_crop_item"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                Item item = itemForContract(row, action.desired());
                if (item == null) return Optional.empty();
                ResourceKey pristine = resourceKeys.key(item);
                CropOperatorAuthority cropAuthority = new CropOperatorAuthority(
                        operationId, bindingDigest, policyDigest, freeBuilding,
                        action.target(), action.desired(),
                        pristine, operator.get().contractId());
                debugAuthorityPhase("operator_crop_plan"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                CropOperatorMutationPlan plan = cropOperatorMutationPlan(
                        level, operationId, action.target(), action.desired(), new ItemStack(item),
                        cropAuthority, loaded, writable).orElse(null);
                if (plan == null || cropPlans.put(action.target(), plan) != null) {
                    return Optional.empty();
                }
            }
            debugAuthorityPhase("receipt_preview"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Freeze exceptions stay in the original catch.
            return issuePreviewReceipt(identity, orientedFingerprint, selection.scaffoldPlan(), level,
                    placer, loaded, writable, cropPlans, prestateExpectedStates).map(receipt -> {
                    debugAuthorityAction(null);
                    debugAuthorityPhase("authority_freeze");
                    return debugAuthorityIssued(SchematicBuildSiteSelectionCodec.Authority.freeze(
                     SchematicBuildSiteSelectionCodec.withResolverInteractions(selection, receipt),
                             entry, policyDigest, orientedFingerprint, freeBuilding));
                    });
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        } catch (RuntimeException invalid) {
            debugAuthorityException(invalid); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Always remove this attempt's scoped context.
        } finally {
            debugAuthorityFinish(debugProbe);
        }
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte element : digest) result.append(String.format("%02x", element & 0xff));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /**
     * Resolver-owned issuance core.  The live entry point above supplies the actual Level preview;
     * the package self-test supplies only a deterministic preview oracle while a private scoped
     * approved authority is installed.  No caller can provide interactions or their digest.
     */
    private Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            PreviewOracle oracle) {
        return issuePreviewReceipt(identity, orientedFingerprint, scaffoldPlan, oracle, Map.of());
    }

    private Optional<SchematicResolverPreviewReceipt> issuePreviewReceipt(
            SchematicBuildSiteSelectionCodec.Identity identity,
            String orientedFingerprint,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            PreviewOracle oracle,
            Map<BlockPos, CropOperatorMutationPlan> cropPlans) {
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Seal prerequisites are distinct from live preview.
        debugAuthorityAction(null);
        debugAuthorityPhase("receipt_contract");
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
        if (identity == null || orientedFingerprint == null || scaffoldPlan == null || oracle == null
                || !scaffoldPlan.plannerProven()
                || !orientedFingerprint.matches("[0-9a-f]{64}")
                || !activePolicyAuthority().available()) {
            debugAuthorityReject(true, "receipt_identity_plan_fingerprint_or_policy_invalid", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        if (cropPlans == null) return Optional.empty();
        String loadedPolicyDigest = loadedPolicyAuthorityDigest();
        if (loadedPolicyDigest == null
                || !loadedPolicyDigest.equals(identity.policyAuthorityToken())) {
            debugAuthorityReject(true, "receipt_policy_digest_mismatch", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        Set<BlockPos> actionTargets = new HashSet<>();
        for (SchematicScaffoldFeasibility.ActionPlan action : scaffoldPlan.actionPlans()) {
            if (debugAuthorityReject(!actionTargets.add(action.target()), "receipt_duplicate_target", action.target())) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        }
        if (cropPlans.keySet().stream().anyMatch(position -> position == null
                || !actionTargets.contains(position))) {
            debugAuthorityReject(true, "receipt_crop_target_outside_plan", null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        Map<BlockPos, InteractionPlan> interactionsByTarget = new HashMap<>();
        for (SchematicScaffoldFeasibility.ActionPlan action
                : SchematicScaffoldFeasibility.executionOrderedActions(scaffoldPlan.actionPlans())) {
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] At most this action's final failure is retained.
            debugAuthorityAction(action);
            debugAuthorityPhase("receipt_action");
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            // A checkpoint action may not bring its own InteractionPlan into the receipt.  The
            // resolver must derive it from the live state and the typed policy row below.
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Preserve the original short-circuit evaluation.
            if (debugAuthorityReject(action.interactionPlan() != null, "receipt_action_preissued_interaction", action.target())
                    || debugAuthorityReject(action.requiresPlacement() && action.supportHint() == null,
                    "receipt_action_frozen_support_missing", action.target())) {
                return Optional.empty();
            }
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            CropOperatorMutationPlan crop = cropPlans.get(action.target());
            Resolution resolution = resolve(action.desired(), ExecutionMode.SURVIVAL_RECIPE);
            if (!resolution.supported() && crop == null) {
                debugAuthorityReject(true, "receipt_desired_state_unsupported", action.target()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            String adapter = crop != null ? "adapter.crop_seed.v2" : resolution.recipe().contract().actionSequence().isEmpty()
                    ? "" : resolution.recipe().contract().actionSequence().get(0).adapterId();
            Optional<InteractionPlan> preview;
            try {
                preview = oracle.preview(action, resolution.recipe());
            } catch (RuntimeException invalidPreview) {
                debugAuthorityException(invalidPreview); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Only empty final preview is decisive; recovered candidates are cleared.
            if (debugAuthorityReject(preview.isEmpty(), "interaction_preview_empty", action.target())) return Optional.empty();
            debugAuthorityClearFailure();
            debugAuthorityPhase("receipt_interaction");
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            InteractionPlan interaction = preview.get();
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Exact mismatch against the frozen action.
            if (debugAuthorityReject(!interaction.target().equals(action.target()), "receipt_interaction_target_mismatch", action.target())
                    || debugAuthorityReject(!interaction.footprint().equals(action.placementFootprint()), "receipt_interaction_footprint_mismatch", action.target())
                    || (action.supportHint() != null
                    && (debugAuthorityReject(!interaction.clickedPos().equals(action.supportHint().clickedPos()),
                    "receipt_interaction_support_position_mismatch", interaction.clickedPos())
                    || debugAuthorityReject(interaction.face() != action.supportHint().face(),
                    "receipt_interaction_support_face_mismatch", interaction.clickedPos())))) {
                return Optional.empty();
            }
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            boolean typedAdapter = isPottedAdapter(adapter) || isCauldronAdapter(adapter)
                    || isFluidSourceAdapter(adapter) || isCropAdapter(adapter);
            if (typedAdapter != (interaction.hostHandoff() != null)
                    || (typedAdapter && !hostHandoffMatchesAdapter(interaction.hostHandoff(), adapter))) {
                debugAuthorityReject(true, "receipt_typed_handoff_mismatch", action.target()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
            if (interactionsByTarget.put(action.target(), interaction) != null) {
                debugAuthorityReject(true, "receipt_duplicate_interaction", action.target()); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
                return Optional.empty();
            }
        }
        List<InteractionPlan> interactions = new ArrayList<>(scaffoldPlan.actionPlans().size());
        debugAuthorityAction(null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Ordering is a fresh check of the complete receipt.
        debugAuthorityPhase("receipt_interaction_order"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        for (SchematicScaffoldFeasibility.ActionPlan action : scaffoldPlan.actionPlans()) {
            debugAuthorityAction(action); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] A missing interaction belongs only to this iteration.
            InteractionPlan interaction = interactionsByTarget.get(action.target());
            if (interaction == null) return Optional.empty();
            interactions.add(interaction);
        }
        debugAuthorityAction(null); // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Empty-batch and seal failures have no per-action observation.
        if (debugAuthorityReject(interactions.isEmpty(), "receipt_no_interactions", null)) return Optional.empty(); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        debugAuthorityPhase("receipt_seal"); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        ResolverPreviewBatch batch = new ResolverPreviewBatch(
                scaffoldPlan.plannerProofToken(), interactions);
        return Optional.of(SchematicResolverPreviewReceipt.issueFromResolver(
                identity, orientedFingerprint, batch));
    }

    static boolean hostHandoffMatchesAdapter(HostInteractionPlan handoff, String adapter) {
        if (handoff == null || adapter == null) return false;
        if (isPottedAdapter(adapter)) return handoff.isPotted();
        if (isFluidSourceAdapter(adapter)) return handoff.isFluid();
        if (isCauldronAdapter(adapter)) return handoff.isCauldron() || handoff.isCompound();
        if (isCropAdapter(adapter)) return handoff.isCrop();
        return !handoff.isPotted() && !handoff.isCauldron() && !handoff.isFluid()
                && !handoff.isCrop() && !handoff.isCompound();
    }

    /** Canonical opaque-receipt material for the complete typed handoff, including every state. */
    static String hostHandoffDigestToken(HostInteractionPlan handoff) {
        if (handoff == null) return "none";
        StringBuilder token = new StringBuilder(512).append(handoff.reconciliationVerifier()).append('|');
        if (handoff.isPotted()) {
            PottedInsertPlan value = handoff.potted();
            token.append("potted|").append(canonicalStateToken(value.expectedHost())).append('|')
                    .append(canonicalStateToken(value.expectedFinal())).append('|')
                    .append(canonicalItemToken(value.inputItem())).append('|')
                    .append(value.inputUnits()).append('|').append(value.requiresFlowerPotUse());
        } else if (handoff.isCauldron()) {
            CauldronInteractionPlan value = handoff.cauldron();
            token.append("cauldron|").append(canonicalStateToken(value.action().observedState())).append('|')
                    .append(canonicalStateToken(value.action().resultingState())).append('|');
            appendTransferToken(token, value.action().transfer());
            token.append('|').append(canonicalItemToken(value.inputItem())).append('|')
                    .append(value.requiresCauldronUse());
        } else if (handoff.isFluid()) {
            FluidSourcePlan value = handoff.fluid();
            token.append("fluid|").append(canonicalStateToken(value.expectedObserved())).append('|')
                    .append(canonicalStateToken(value.expectedFinal())).append('|');
            appendTransferToken(token, value.transfer());
            appendPositionsToken(token, value.mutationFootprint());
            token.append('|').append(canonicalItemToken(value.inputItem())).append('|')
                    .append(value.requiresBucketEmptyContents());
        } else if (handoff.isCrop()) {
            CropOperatorMutationPlan value = handoff.crop();
             token.append("crop|").append(canonicalStateToken(value.expectedObserved())).append('|')
                     .append(canonicalStateToken(value.desiredState())).append('|')
                     .append(value.operationId()).append('|').append(value.siteAuthorityDigest()).append('|')
                     .append(value.policyAuthorityToken()).append('|')
                     .append(value.freeBuilding()).append('|')
                     .append(value.pristineItemKey()).append('|').append(value.authorityContract().contractId())
                    .append('|').append(value.authorization()).append('|').append(value.debitUnits());
            appendPositionsToken(token, value.mutationFootprint());
        } else {
            CompoundCauldronPlan value = handoff.compound();
            token.append("compound|").append(value.recipeId()).append('|').append(value.contractId())
                    .append('|').append(canonicalStateToken(value.desiredState())).append('|')
                    .append(value.nextStepIndex()).append('|').append(value.totalInputUnits());
            for (CompoundCauldronStep step : value.steps()) {
                token.append('|').append(step.order()).append('|')
                        .append(canonicalStateToken(step.observedState())).append('|')
                        .append(canonicalStateToken(step.resultingState())).append('|')
                        .append(canonicalItemToken(step.inputItem())).append('|').append(step.inputVariant())
                        .append('|').append(canonicalItemToken(step.outputItem())).append('|')
                        .append(step.outputCount()).append('|').append(step.outputVariant()).append('|')
                        .append(step.kind().name());
            }
        }
        return token.toString();
    }

    private static void appendTransferToken(StringBuilder token, ActionTransfer transfer) {
        token.append(transfer.inputItemId()).append('|').append(transfer.inputCount()).append('|')
                .append(transfer.outputItemId()).append('|').append(transfer.outputCount()).append('|')
                .append(transfer.inputVariant()).append('|').append(transfer.outputVariant());
    }

    private static void appendPositionsToken(StringBuilder token, List<BlockPos> positions) {
        token.append('|').append(positions.size());
        for (BlockPos position : positions) {
            token.append('|').append(position.getX()).append(',').append(position.getY()).append(',')
                    .append(position.getZ());
        }
    }

    private static String canonicalItemToken(Item item) {
        ResourceLocation id = item == null ? null : BuiltInRegistries.ITEM.getKey(item);
        return id == null ? "<unregistered>" : id.toString();
    }

    private static String canonicalStateToken(BlockState state) {
        if (state == null) return "<null>";
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        StringBuilder token = new StringBuilder(id == null ? "<unregistered>" : id.toString());
        state.getValues().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().getName()))
                .forEach(entry -> token.append('[').append(entry.getKey().getName()).append('=')
                        .append(entry.getValue()).append(']'));
        return token.toString();
    }

    /** True only for a reviewed, typed operator contract that passes the same adapter checks. */
    public static boolean operatorFreeContractAllowed(PolicyRow row) {
        if (!activePolicyAuthority().available() || row == null) return false;
        return operatorFreeCropContract(row)
                .map(contract -> operatorContractReady(row, contract)).orElseGet(
                        () -> row.operatorFreeBuild()
                                && implementedRow(row, ExecutionMode.OPERATOR_FREE_BUILD));
    }

    /** Returns only the explicitly packaged operator crop contract for this exact block row. */
    public static Optional<VanillaPlacementPolicy.Contract> operatorFreeCropContract(PolicyRow row) {
        if (row == null || !row.executable() || !row.survivalRecipe()
                || !isCropAdapter(row.placementAdapter())
                || !row.contract().prerequisites().contains("operator_authorized_age_override")
                || !implementedRow(row, ExecutionMode.SURVIVAL_RECIPE)) {
            return Optional.empty();
        }
        return activePolicyAuthority().policy() == null ? Optional.empty()
                : activePolicyAuthority().policy().operatorContract(row.blockId())
                        .filter(contract -> operatorContractReady(row, contract));
    }

    /** Classifies a paid, player-like canonical state without touching the world. */
    public Resolution resolve(BlockState desiredState) {
        return resolve(desiredState, ExecutionMode.SURVIVAL_RECIPE);
    }

    /**
     * Resolves a state under an explicit policy authority.  Free Building is not a switch that
     * turns a survival recipe into a free action: only a typed OPERATOR_FREE_BUILD contract can
     * enter that mode, and the same adapter/preview/receipt/final-verifier checks still apply.
     */
    public Resolution resolveOperatorFree(BlockState desiredState) {
        return resolve(desiredState, ExecutionMode.OPERATOR_FREE_BUILD);
    }

    public Resolution resolve(BlockState desiredState, ExecutionMode mode) {
        Objects.requireNonNull(mode, "mode");
        if (desiredState == null) {
            return rejected(Kind.INVALID, "state_missing");
        }
        if (desiredState.isAir() || desiredState.getBlock() == Blocks.AIR) {
            return rejected(Kind.AIR, "air_is_not_a_placement_unit");
        }
        if (desiredState.getBlock().getClass().getSimpleName().contains("Moving")) {
            return rejected(Kind.TRANSIENT_STATE, "transient_block_state");
        }

        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(desiredState.getBlock());
        if (blockId == null) {
            return rejected(Kind.UNSUPPORTED_ITEM, "block_not_in_registry");
        }
        if (!"minecraft".equals(blockId.getNamespace())) {
            return rejected(Kind.UNSUPPORTED_ITEM, "modded_block_requires_registered_recipe");
        }
        if (!activePolicyAuthority().available()) {
            return rejected(Kind.UNSUPPORTED_ITEM,
                    activePolicyAuthority().failureToken() == null
                            ? "policy_authority_unavailable" : activePolicyAuthority().failureToken());
        }
        PolicyRow row = activePolicyRows().get(blockId.toString());
        if (row == null) {
            return rejected(Kind.UNSUPPORTED_ITEM, "policy_row_missing");
        }
        if (!row.executable()) {
            return rejected(Kind.UNSUPPORTED_ITEM, row.contract().safetyReason());
        }
        if (mode == ExecutionMode.SURVIVAL_RECIPE && !row.survivalRecipe()) {
            return rejected(Kind.UNSUPPORTED_ITEM, row.operatorFreeBuild()
                    ? "operator_recipe_requires_free_authority" : "operator_recipe_not_supported");
        }
        if (mode == ExecutionMode.OPERATOR_FREE_BUILD && !row.operatorFreeBuild()
                && !(isCropAdapter(row.placementAdapter()) && operatorFreeCropContract(row).isPresent())) {
            return rejected(Kind.UNSUPPORTED_ITEM, row.survivalRecipe()
                    ? "survival_recipe_requires_paid_authority" : "operator_recipe_not_supported");
        }
        String adapter = row.placementAdapter();
        boolean crop = isCropAdapter(adapter);
        boolean cauldron = isCauldronAdapter(adapter);
        boolean fluidSource = isFluidSourceAdapter(adapter);
        boolean waterSurfacePlant = isWaterSurfacePlantAdapter(adapter);
        boolean waterloggedCoral = isWaterloggedCoralAdapter(adapter);
        if (crop && !cropPlacementBaseline(desiredState)) {
            return rejected(Kind.UNSUPPORTED_ITEM,
                    mode == ExecutionMode.OPERATOR_FREE_BUILD
                            ? "operator_authorization_required"
                            : desiredState.getBlock() instanceof PitcherCropBlock
                            && integerProperty(desiredState, "age") != null
                            && integerProperty(desiredState, "age") >= 3
                            ? "crop_age.pitcher_double_cell_operator_plan_unimplemented"
                            : "crop_age_requires_operator_override");
        }
        if (mode == ExecutionMode.OPERATOR_FREE_BUILD && crop && row.survivalRecipe()) {
            return rejected(Kind.UNSUPPORTED_ITEM, "operator_authorization_required");
        }
        if (cauldron && !cauldronStateActionable(desiredState, adapter)) {
            return rejected(Kind.UNSUPPORTED_ITEM, "cauldron_partial_level_not_reachable_by_container_action");
        }
        if (fluidSource && !fluidSourceState(desiredState, adapter)) {
            return rejected(Kind.FLUID, "fluid_source_requires_source_state");
        }
        if (waterSurfacePlant && !waterSurfacePlantState(desiredState, adapter)) {
            return rejected(Kind.FLUID, "water_surface_plant_requires_sealed_source_water");
        }
        if (waterloggedCoral && !waterloggedCoralState(desiredState)) {
            return rejected(Kind.FLUID, "waterlogged_coral_requires_waterlogged_state");
        }
        // Rail placement is not a one-cell BlockItem transition in 1.20.1.  RailState.place
        // derives curves/slopes from horizontal and vertical neighbours after useOn, so the
        // preview/reconciliation contract must deny it until a bounded rail oracle is reviewed.
        if (desiredState.getBlock() instanceof BaseRailBlock) {
            return rejected(Kind.UNSUPPORTED_ITEM, "rail_state_oracle_unimplemented");
        }
        if (isUnboundedPlacementPropagation(desiredState) && !fluidSource) {
            return rejected(Kind.UNSUPPORTED_ITEM, "live_propagation_unbounded");
        }
        if (isUnsupportedAttachmentState(desiredState)) {
            return rejected(Kind.UNSUPPORTED_ITEM, "attachment_state_requires_multiple_actions");
        }
        if (!implementedRow(row, mode)) {
            return rejected(Kind.UNSUPPORTED_ITEM, "policy_adapter_unimplemented");
        }
        VanillaPlacementPolicy.Contract executionContract = row.contract();
        if (cauldron && "adapter.cauldron_water.v2".equals(adapter)
                && desiredState.hasProperty(LayeredCauldronBlock.LEVEL)) {
            int level = desiredState.getValue(LayeredCauldronBlock.LEVEL);
            executionContract = waterCauldronContract(level).orElse(null);
            if (executionContract == null) {
                return rejected(Kind.UNSUPPORTED_ITEM, "cauldron_level_contract_missing");
            }
        }
        if (isSecondaryState(desiredState)
                || row.contract().secondaryUse() == VanillaPlacementPolicy.SecondaryUse.REQUIRED) {
            return rejected(Kind.UNSUPPORTED_ITEM, "multipart_secondary_requires_host");
        }

        Item item = itemForContract(row, desiredState);
        boolean waterlogged = desiredState.hasProperty(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(desiredState.getValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED));
        if (!desiredState.getFluidState().isEmpty()
                && (item == null || item == net.minecraft.world.item.Items.AIR
                || (!waterlogged && !fluidSource && !waterSurfacePlant))) {
            return rejected(Kind.FLUID, "fluid_requires_explicit_recipe");
        }
        if (item == null || item == net.minecraft.world.item.Items.AIR
                || (!(item instanceof BlockItem)
                && !isMultipartAdapter(adapter) && !isPottedAdapter(adapter)
                && !crop && !cauldron && !fluidSource)) {
            return rejected(Kind.UNSUPPORTED_ITEM, "block_has_no_normal_item");
        }

        Family family = family(row, desiredState);
        int units = itemUnits(desiredState, row);
        if (units < 1 || units > MAX_ITEM_UNITS_PER_UNIT) {
            return rejected(Kind.UNSUPPORTED_ITEM, "policy_item_multiplicity_unavailable");
        }
        boolean payload = desiredState.getBlock() instanceof EntityBlock;
        ResourceKey itemKey;
        try {
            itemKey = resourceKeys.key(item);
        } catch (RuntimeException unavailable) {
            return rejected(Kind.UNSUPPORTED_ITEM, "item_identity_unavailable");
        }
        PlacementRecipe recipe = new PlacementRecipe(
                executionContract.recipeId(), itemKey, item, units, family, payload, waterlogged,
                executionContract);
        return new Resolution(Kind.SUPPORTED, "supported", desiredState, recipe);
    }

    /**
     * Exact number of normal item actions still required for a desired state from one observed
     * live state.  This is intentionally adapter-owned: layered counts and double slabs consume
     * only their delta, a neighbour-derived predecessor consumes no new item, and a chest SINGLE
     * host leaves the item debit to its missing mate.
     */
    public int remainingItemUnits(BlockState desiredState, BlockState observedState) {
        Resolution resolution = resolve(desiredState);
        if (!resolution.supported()) return -1;
        VanillaPlacementPolicy.Contract contract = resolution.recipe().contract();
        String remainingRule = contract.remainingUsesRule();
        if (!IMPLEMENTED_REMAINING_USE_RULES.contains(remainingRule)) return -1;
        if (remainingRule.equals("remaining_uses.multipart_one_item.v2")
                || remainingRule.equals("remaining_uses.potted_insert.v2")) {
            if (desiredState.equals(observedState)) return 0;
            return observedState == null || observedState.isAir()
                    || (remainingRule.equals("remaining_uses.potted_insert.v2")
                    && observedState.getBlock() instanceof FlowerPotBlock
                    && ((FlowerPotBlock) observedState.getBlock()).getPotted() == Blocks.AIR)
                    ? resolution.recipe().itemUnits() : -1;
        }
        if (remainingRule.equals("remaining_uses.chest_pair.v2")) {
            return remainingChestHostUnits(desiredState, observedState);
        }
        if (observedState == null || observedState.isAir()) return resolution.recipe().itemUnits();
        if (desiredState.equals(observedState)
                || neighborDerivedPredecessor(desiredState, observedState)) return 0;
        // Cauldron progress is a same-family level transition.  It must run before the generic
        // different-block shortcut, otherwise a water/lava/powder-snow host could be reported as a
        // one-item replacement even when vanilla has no interaction for that pair.
        if (isCauldronAdapter(contract.actionSequence().get(0).adapterId())) {
            return cauldronRemainingUnits(desiredState, observedState);
        }
        if (desiredState.getBlock() != observedState.getBlock()) {
            return resolution.recipe().itemUnits();
        }
        return switch (remainingRule) {
            case "remaining_uses.exact_one.v2" -> -1;
            case "remaining_uses.chest_pair.v2" -> -1;
            case "remaining_uses.crop_seed.v2", "remaining_uses.fluid_source.v2" -> -1;
            case "remaining_uses.counted_layers.v2", "remaining_uses.snow_layers.v2" ->
                    countedRemainingUnits(desiredState, observedState, resolution.recipe().itemUnits());
            case "remaining_uses.slab_double.v2" -> slabRemainingUnits(
                    desiredState, observedState, resolution.recipe().itemUnits());
            default -> -1;
        };
    }

    /**
     * Material/world view for a frozen interaction.  The caller supplies the live observation; a
     * foreign state, a missing typed handoff, or a non-executable policy row fails closed.
     */
    Optional<PlacementExecutionView> frozenExecutionView(
            InteractionPlan frozen, BlockState desired, BlockState observed) {
        if (frozen == null || desired == null || observed == null) {
            return Optional.empty();
        }
        HostInteractionPlan host = frozen.hostHandoff();
        try {
            if (host == null) {
                Resolution resolution = resolve(desired, ExecutionMode.SURVIVAL_RECIPE);
                if (!resolution.supported()) return Optional.empty();
                int remaining = desired.equals(observed) ? 0 : remainingItemUnits(desired, observed);
                if (remaining < 0 || remaining > MAX_ITEM_UNITS_PER_UNIT) return Optional.empty();
                ItemStack next = remaining == 0
                        ? ItemStack.EMPTY : new ItemStack(resolution.recipe().item(), 1);
                List<ItemStack> inputs = remaining == 0
                        ? List.of() : List.of(new ItemStack(resolution.recipe().item(), remaining));
                BlockState expectedAfter = remaining == 0 ? desired
                        : nextActionState(desired, observed).orElse(desired);
                return Optional.of(new PlacementExecutionView(observed, expectedAfter, next, Items.AIR, 0,
                        inputs, remaining));
            }
            if (!frozen.target().equals(host.typedAction().target())) return Optional.empty();
            if (host.isPotted()) {
                PottedInsertPlan value = host.potted();
                if (!desired.equals(value.expectedFinal()) || !observed.equals(value.expectedHost())) {
                    return Optional.empty();
                }
                ItemStack input = new ItemStack(value.inputItem(), value.inputUnits());
                return Optional.of(new PlacementExecutionView(value.expectedHost(), value.expectedFinal(),
                        input, Items.AIR, 0, List.of(input), value.inputUnits()));
            }
            if (host.isCauldron()) {
                CauldronInteractionPlan value = host.cauldron();
                CauldronActionPlan action = value.action();
                if (!desired.equals(action.resultingState()) || !observed.equals(action.observedState())) {
                    return Optional.empty();
                }
                ItemStack input = stackForVariant(value.inputItem(), action.transfer().inputVariant());
                Item output = itemById(action.transfer().outputItemId());
                if (input.isEmpty() || output == null) return Optional.empty();
                return Optional.of(new PlacementExecutionView(action.observedState(), action.resultingState(),
                        input, output, action.transfer().outputCount(), List.of(input),
                        action.transfer().inputCount()));
            }
            if (host.isFluid()) {
                FluidSourcePlan value = host.fluid();
                if (!desired.equals(value.expectedFinal()) || !observed.equals(value.expectedObserved())) {
                    return Optional.empty();
                }
                Item output = itemById(value.transfer().outputItemId());
                if (output == null) return Optional.empty();
                ItemStack input = stackForVariant(value.inputItem(), value.transfer().inputVariant());
                if (input.isEmpty()) return Optional.empty();
                return Optional.of(new PlacementExecutionView(value.expectedObserved(), value.expectedFinal(),
                        input, output, value.transfer().outputCount(), List.of(input),
                        value.transfer().inputCount()));
            }
            if (host.isCrop()) {
                CropOperatorMutationPlan value = host.crop();
                if (!desired.equals(value.desiredState()) || !observed.equals(value.expectedObserved())) {
                    return Optional.empty();
                }
                Item item = resourceKeys.item(value.pristineItemKey()).orElse(null);
                if (item == null) return Optional.empty();
                // The operator contract explicitly costs zero items; the pristine seed remains in
                // the handoff as the exact authority material but is not a shopping demand.
                return Optional.of(new PlacementExecutionView(value.expectedObserved(),
                        value.desiredState(), new ItemStack(item), Items.AIR, 0, List.of(), 0));
            }
            if (host.isCompound()) {
                CompoundCauldronPlan value = host.compound();
                if (!desired.equals(value.desiredState())) return Optional.empty();
                if (value.complete()) {
                    return desired.equals(observed)
                            ? Optional.of(new PlacementExecutionView(desired, desired, ItemStack.EMPTY,
                            Items.AIR, 0, List.of(), 0)) : Optional.empty();
                }
                CompoundCauldronStep step = value.nextStep().orElseThrow();
                if (!observed.equals(step.observedState())) return Optional.empty();
                List<ItemStack> remaining = new ArrayList<>();
                for (int index = value.nextStepIndex(); index < value.steps().size(); index++) {
                    remaining.add(value.steps().get(index).inputTemplate());
                }
                Item output = step.outputItem();
                return Optional.of(new PlacementExecutionView(step.observedState(), step.resultingState(),
                        step.inputTemplate(), output, step.outputCount(), remaining,
                        remaining.stream().mapToInt(ItemStack::getCount).sum()));
            }
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * Complete material demand for one desired state starting at AIR.  Compound cauldron demand is
     * expanded to the host plus every fill item; returned containers are intentionally not demand.
     */
    Optional<PlacementInputDemand> admissionInputDemand(BlockState desired) {
        if (desired == null || desired.isAir()) return Optional.empty();
        try {
            PolicyRow row = policyRowForState(desired);
        Optional<CompoundCauldronPlan> compound = compoundCauldronPlan(
                    BlockPos.ZERO, desired, Blocks.AIR.defaultBlockState());
            if (compound.isPresent()) {
                List<ItemStack> inputs = compound.get().steps().stream()
                        .map(CompoundCauldronStep::inputTemplate).toList();
                return Optional.of(new PlacementInputDemand(inputs, inputs.stream()
                        .mapToInt(ItemStack::getCount).sum()));
            }
            Resolution resolution = resolve(desired, ExecutionMode.SURVIVAL_RECIPE);
            if (!resolution.supported()) return Optional.empty();
            ItemStack input = new ItemStack(resolution.recipe().item(), resolution.recipe().itemUnits());
            return Optional.of(new PlacementInputDemand(List.of(input), input.getCount()));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** Stable alias for callers that describe the operation as an AIR-origin material query. */
    Optional<PlacementInputDemand> inputDemandFromAir(BlockState desired) {
        return admissionInputDemand(desired);
    }

    /**
     * Advances one already-frozen compound interaction after its exact intermediate state is
     * observed.  Geometry, policy rows, and step contents are copied from the frozen handoff; no
     * fresh preview or desired-state resolution is permitted here.
     */
    Optional<InteractionPlan> resumeFrozenCompoundInteraction(
            InteractionPlan frozen, BlockState observedAfter) {
        if (frozen == null || observedAfter == null || frozen.hostHandoff() == null
                || !frozen.hostHandoff().isCompound()) {
            return Optional.empty();
        }
        HostInteractionPlan host = frozen.hostHandoff();
        CompoundCauldronPlan compound = host.compound();
        if (compound.complete() || compound.nextStep().isEmpty()) return Optional.empty();
        CompoundCauldronStep current = compound.nextStep().orElseThrow();
        if (!observedAfter.equals(current.resultingState())) return Optional.empty();
        CompoundCauldronPlan resumed = compound.withNextStepIndex(compound.nextStepIndex() + 1);
        return Optional.of(frozen.withHostHandoff(new HostInteractionPlan(
                frozen, null, null, null, null, resumed, host.reconciliationVerifier())));
    }

    private static Item itemById(String itemId) {
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        return id == null || !BuiltInRegistries.ITEM.containsKey(id)
                ? null : BuiltInRegistries.ITEM.get(id);
    }

    private static boolean itemIdMatches(Item item, String itemId) {
        ResourceLocation actual = item == null ? null : BuiltInRegistries.ITEM.getKey(item);
        return actual != null && actual.toString().equals(itemId);
    }

    static ItemStack stackForVariant(Item item, String variant) {
        ItemStack stack = new ItemStack(item);
        if (item == Items.POTION && "water_potion".equals(variant)) {
            stack.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
        }
        return stack;
    }

    /** Exact vanilla cauldron transfer, including the container returned to the actor. */
    public static Optional<CauldronActionPlan> cauldronActionPlan(
            BlockState desired, BlockState observed) {
        if (desired == null || observed == null) return Optional.empty();
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || !isCauldronAdapter(row.placementAdapter())) return Optional.empty();
        String adapter = row.placementAdapter();
        if (desired.equals(observed)) return Optional.empty();
        if ("adapter.cauldron_water.v2".equals(adapter)) {
            if (!desired.hasProperty(LayeredCauldronBlock.LEVEL)) return Optional.empty();
            int desiredLevel = desired.getValue(LayeredCauldronBlock.LEVEL);
            if (desiredLevel < LayeredCauldronBlock.MIN_FILL_LEVEL
                    || desiredLevel > LayeredCauldronBlock.MAX_FILL_LEVEL) return Optional.empty();
            VanillaPlacementPolicy.Contract levelContract = waterCauldronContract(desiredLevel).orElse(null);
            if (levelContract == null) return Optional.empty();
            if (observed.getBlock() == Blocks.CAULDRON) {
                if (desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    return Optional.of(new CauldronActionPlan(observed, desired,
                            waterCauldronTransfer(levelContract)));
                }
                if (desiredLevel == LayeredCauldronBlock.MIN_FILL_LEVEL) {
                    return Optional.of(new CauldronActionPlan(observed, desired,
                            waterCauldronTransfer(levelContract)));
                }
                return Optional.empty();
            }
            if (observed.getBlock() != Blocks.WATER_CAULDRON
                    || !observed.hasProperty(LayeredCauldronBlock.LEVEL)) return Optional.empty();
             int observedLevel = observed.getValue(LayeredCauldronBlock.LEVEL);
              if (desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL
                      && observedLevel < LayeredCauldronBlock.MAX_FILL_LEVEL) {
                  return Optional.of(new CauldronActionPlan(observed, desired,
                          waterCauldronTransfer(levelContract)));
              }
              if (observedLevel < LayeredCauldronBlock.MAX_FILL_LEVEL
                     && desiredLevel == observedLevel + 1) {
                 return Optional.of(new CauldronActionPlan(observed, desired,
                         waterCauldronTransfer(levelContract)));
            }
            return Optional.empty();
        }
        if ("adapter.cauldron_powder_snow.v2".equals(adapter)
                && observed.getBlock() == Blocks.POWDER_SNOW_CAULDRON
                && observed.hasProperty(LayeredCauldronBlock.LEVEL)
                && observed.getValue(LayeredCauldronBlock.LEVEL)
                        < LayeredCauldronBlock.MAX_FILL_LEVEL
                && cauldronFull(desired, adapter)) {
            return Optional.of(new CauldronActionPlan(observed, desired,
                    new ActionTransfer("minecraft:powder_snow_bucket", 1,
                            "minecraft:bucket", 1)));
        }
        if (observed.getBlock() != Blocks.CAULDRON || !cauldronFull(desired, adapter)) {
            return Optional.empty();
        }
        String input = "adapter.cauldron_lava.v2".equals(adapter)
                ? "minecraft:lava_bucket" : "minecraft:powder_snow_bucket";
        return Optional.of(new CauldronActionPlan(observed, desired,
                new ActionTransfer(input, 1, "minecraft:bucket", 1)));
    }

    private static Optional<VanillaPlacementPolicy.Contract> waterCauldronContract(int level) {
        if (level < LayeredCauldronBlock.MIN_FILL_LEVEL
                || level > LayeredCauldronBlock.MAX_FILL_LEVEL) return Optional.empty();
        return policyContract("recipe.water_cauldron.level" + level + ".v2")
                .filter(contract -> contract.safetyClassification()
                        == VanillaPlacementPolicy.SafetyClassification.SURVIVAL_RECIPE
                        && contract.exactCost().count() == 1
                        && contract.actionSequence().size() == 1
                        && "adapter.cauldron_water.v2".equals(
                                contract.actionSequence().get(0).adapterId()));
    }

    private static ActionTransfer waterCauldronTransfer(
            VanillaPlacementPolicy.Contract contract) {
        String input = contract.exactCost().itemId();
        if ("minecraft:potion".equals(input)) {
            return new ActionTransfer(input, 1, "minecraft:glass_bottle", 1,
                    "water_potion", "empty");
        }
        if ("minecraft:water_bucket".equals(input)) {
            return new ActionTransfer(input, 1, "minecraft:bucket", 1);
        }
        throw new IllegalStateException("water_cauldron_contract_cost");
    }

    public static Optional<ActionTransfer> cauldronActionTransfer(
            BlockState desired, BlockState observed) {
        return cauldronActionPlan(desired, observed).map(CauldronActionPlan::transfer);
    }

    /** Exact drain action for a filled cauldron, including the resulting level/container. */
    public static Optional<CauldronActionPlan> cauldronDrainActionPlan(BlockState observed) {
        return cauldronDrainActionPlan(observed, null);
    }

    /** Exact drain action selected by the actor's container item (bucket or glass bottle). */
    public static Optional<CauldronActionPlan> cauldronDrainActionPlan(
            BlockState observed, ItemStack inputStack) {
        if (observed == null) return Optional.empty();
        PolicyRow row = policyRowForState(observed);
        if (row == null || !row.executable() || !implementedRow(row)
                || !isCauldronAdapter(row.placementAdapter())) return Optional.empty();
        if (observed.getBlock() == Blocks.WATER_CAULDRON
                && observed.hasProperty(LayeredCauldronBlock.LEVEL)) {
            int level = observed.getValue(LayeredCauldronBlock.LEVEL);
            if (level < 1 || level > LayeredCauldronBlock.MAX_FILL_LEVEL) return Optional.empty();
            if (inputStack != null && inputStack.getItem() == Items.BUCKET
                    && level == LayeredCauldronBlock.MAX_FILL_LEVEL) {
                return Optional.of(new CauldronActionPlan(observed, Blocks.CAULDRON.defaultBlockState(),
                        new ActionTransfer("minecraft:bucket", 1,
                                "minecraft:water_bucket", 1)));
            }
            if (inputStack != null && inputStack.getItem() != Items.GLASS_BOTTLE) {
                return Optional.empty();
            }
            BlockState resulting = level == 1 ? Blocks.CAULDRON.defaultBlockState()
                    : observed.setValue(LayeredCauldronBlock.LEVEL, level - 1);
            return Optional.of(new CauldronActionPlan(observed, resulting,
                    new ActionTransfer("minecraft:glass_bottle", 1,
                            "minecraft:potion", 1,
                            "empty", "water_potion")));
        }
        if (observed.getBlock() == Blocks.LAVA_CAULDRON) {
            if (inputStack != null && inputStack.getItem() != Items.BUCKET) return Optional.empty();
            return Optional.of(new CauldronActionPlan(observed, Blocks.CAULDRON.defaultBlockState(),
                    new ActionTransfer("minecraft:bucket", 1,
                            "minecraft:lava_bucket", 1)));
        }
        if (observed.getBlock() == Blocks.POWDER_SNOW_CAULDRON
                && observed.hasProperty(LayeredCauldronBlock.LEVEL)
                && observed.getValue(LayeredCauldronBlock.LEVEL)
                        == LayeredCauldronBlock.MAX_FILL_LEVEL) {
            if (inputStack != null && inputStack.getItem() != Items.BUCKET) return Optional.empty();
            return Optional.of(new CauldronActionPlan(observed, Blocks.CAULDRON.defaultBlockState(),
                    new ActionTransfer("minecraft:bucket", 1,
                            "minecraft:powder_snow_bucket", 1)));
        }
        return Optional.empty();
    }

    /** Bucket source placement has one exact input and returns one ordinary empty bucket. */
    public static Optional<ActionTransfer> fluidSourceActionTransfer(BlockState desired) {
        if (desired == null) return Optional.empty();
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || !isFluidSourceAdapter(row.placementAdapter())
                || !fluidSourceState(desired, row.placementAdapter())) return Optional.empty();
        return Optional.of(new ActionTransfer(row.contract().exactCost().itemId(), 1,
                "minecraft:bucket", 1));
    }

    private static boolean cauldronStackAllowed(
            BlockState desired, BlockState observed, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        Optional<CauldronActionPlan> plan = cauldronActionPlan(desired, observed);
        if (plan.isEmpty()) return false;
        ActionTransfer transfer = plan.get().transfer();
        ResourceLocation input = ResourceLocation.tryParse(transfer.inputItemId());
        if (input == null || !BuiltInRegistries.ITEM.containsKey(input)
                || BuiltInRegistries.ITEM.get(input) != stack.getItem()) return false;
        return !"water_potion".equals(transfer.inputVariant())
                || (stack.getItem() == Items.POTION
                && stack.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY)
                        .is(Potions.WATER));
    }

    private static int cauldronRemainingUnits(BlockState desired, BlockState observed) {
        if (desired.equals(observed)) return 0;
        PolicyRow row = policyRowForState(desired);
        if (row == null || !isCauldronAdapter(row.placementAdapter())) return -1;
        if ("adapter.cauldron_water.v2".equals(row.placementAdapter())
                && desired.hasProperty(LayeredCauldronBlock.LEVEL)) {
            int desiredLevel = desired.getValue(LayeredCauldronBlock.LEVEL);
            if (observed.getBlock() == Blocks.CAULDRON) {
                if (desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL
                        || desiredLevel == LayeredCauldronBlock.MIN_FILL_LEVEL) return 1;
                if (desiredLevel == 2) return 2;
                return -1;
            }
            if (observed.getBlock() == Blocks.WATER_CAULDRON
                    && observed.hasProperty(LayeredCauldronBlock.LEVEL)) {
                int observedLevel = observed.getValue(LayeredCauldronBlock.LEVEL);
                if (desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL
                        && observedLevel < LayeredCauldronBlock.MAX_FILL_LEVEL) return 1;
                if (desiredLevel > observedLevel
                        && desiredLevel <= LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    return desiredLevel - observedLevel;
                }
            }
            return -1;
        }
        return cauldronActionPlan(desired, observed).isPresent() ? 1 : -1;
    }

    private static boolean cauldronProgress(BlockState desired, BlockState observed) {
        return cauldronActionPlan(desired, observed).isPresent();
    }

    private static Optional<BlockState> nextCauldronActionState(BlockState desired, BlockState observed) {
        if (desired.equals(observed)) return Optional.empty();
        PolicyRow row = policyRowForState(desired);
        if (row == null) return Optional.empty();
        if ("adapter.cauldron_water.v2".equals(row.placementAdapter())
                && desired.hasProperty(LayeredCauldronBlock.LEVEL)) {
            int desiredLevel = desired.getValue(LayeredCauldronBlock.LEVEL);
            if (observed.getBlock() == Blocks.CAULDRON) {
                if (desiredLevel == LayeredCauldronBlock.MIN_FILL_LEVEL
                        || desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    return Optional.of(desired);
                }
                if (desiredLevel == 2) {
                    return Optional.of(desired.setValue(LayeredCauldronBlock.LEVEL, 1));
                }
                return Optional.empty();
            }
            if (observed.getBlock() == Blocks.WATER_CAULDRON
                    && observed.hasProperty(LayeredCauldronBlock.LEVEL)) {
                int observedLevel = observed.getValue(LayeredCauldronBlock.LEVEL);
                if (desiredLevel == LayeredCauldronBlock.MAX_FILL_LEVEL
                        && observedLevel < LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    return Optional.of(desired);
                }
                if (observedLevel < desiredLevel && observedLevel < LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    int nextLevel = Math.min(observedLevel + 1, desiredLevel);
                    return Optional.of(desired.setValue(LayeredCauldronBlock.LEVEL, nextLevel));
                }
            }
        }
        if ("adapter.cauldron_powder_snow.v2".equals(row.placementAdapter())
                && observed.getBlock() == Blocks.POWDER_SNOW_CAULDRON
                && observed.hasProperty(LayeredCauldronBlock.LEVEL)
                && observed.getValue(LayeredCauldronBlock.LEVEL)
                        < LayeredCauldronBlock.MAX_FILL_LEVEL
                && cauldronFull(desired, row.placementAdapter())) {
            return Optional.of(desired);
        }
        return observed.getBlock() == Blocks.CAULDRON && cauldronFull(desired, row.placementAdapter())
                ? Optional.of(desired) : Optional.empty();
    }

    private static boolean cauldronStateActionable(BlockState state, String adapter) {
        if ("adapter.cauldron_water.v2".equals(adapter)) {
            return state.hasProperty(LayeredCauldronBlock.LEVEL)
                    && state.getValue(LayeredCauldronBlock.LEVEL) >= 1
                    && state.getValue(LayeredCauldronBlock.LEVEL) <= 3;
        }
        return cauldronFull(state, adapter);
    }

    private static boolean cauldronFull(BlockState state, String adapter) {
        if ("adapter.cauldron_lava.v2".equals(adapter)) return state.getBlock() == Blocks.LAVA_CAULDRON;
        if ("adapter.cauldron_powder_snow.v2".equals(adapter)) {
            return state.getBlock() == Blocks.POWDER_SNOW_CAULDRON
                    && state.hasProperty(LayeredCauldronBlock.LEVEL)
                    && state.getValue(LayeredCauldronBlock.LEVEL) == LayeredCauldronBlock.MAX_FILL_LEVEL;
        }
        return state.getBlock() == Blocks.WATER_CAULDRON
                && state.hasProperty(LayeredCauldronBlock.LEVEL)
                && state.getValue(LayeredCauldronBlock.LEVEL) == LayeredCauldronBlock.MAX_FILL_LEVEL;
    }

    /**
     * Computes both ordinary actions of a double chest from live host/mate observations.  The
     * first action is the host when both cells are empty; once a SINGLE host exists, only the mate
     * is actionable.  A foreign mate is never overwritten, regardless of prior debit receipts.
     */
    public static ChestPairPlan chestPairActionPlan(
            BlockPos target,
            BlockState desired,
            BlockState observedHost,
            BlockState observedMate,
            int settledDebitUnits) {
        if (target == null || desired == null || !(desired.getBlock() instanceof ChestBlock)
                || !desired.hasProperty(ChestBlock.TYPE)
                || desired.getValue(ChestBlock.TYPE) == ChestType.SINGLE
                || settledDebitUnits < 0 || settledDebitUnits > 2) {
            return chestPairFailure(settledDebitUnits, "chest_pair_state_invalid");
        }
        BlockState expectedMate = pairedState(desired);
        if (expectedMate == null) return chestPairFailure(settledDebitUnits, "chest_pair_state_invalid");

        boolean hostAir = observedHost == null || observedHost.isAir();
        boolean mateAir = observedMate == null || observedMate.isAir();
        boolean hostExact = desired.equals(observedHost);
        boolean mateExact = expectedMate.equals(observedMate);
        boolean hostSingle = isCompatibleSingleChest(desired, observedHost);
        boolean mateSingle = isCompatibleSingleChest(expectedMate, observedMate);

        // Anything other than AIR, SINGLE, or the exact desired half is foreign.  In particular,
        // a different facing/LEFT/RIGHT value must not be “repaired” by placing over it.
        if ((!hostAir && !hostExact && !hostSingle)
                || (!mateAir && !mateExact && !mateSingle)) {
            return chestPairFailure(settledDebitUnits, "chest_pair_foreign_or_unpairable");
        }

        int observedActions;
        List<ChestPairAction> actions = new ArrayList<>(2);
        BlockPos matePosition = target.relative(ChestBlock.getConnectedDirection(desired)).immutable();
        if (hostExact && mateExact) {
            observedActions = 2;
        } else if (hostAir && mateAir) {
            observedActions = 0;
            // Stable host-first order makes the second action a deliberate mate-priority retry
            // after a persisted SINGLE host, never a second use on the occupied host.
            BlockState firstHost = desired.setValue(ChestBlock.TYPE, ChestType.SINGLE);
            actions.add(new ChestPairAction(target, firstHost, false, 1));
            actions.add(new ChestPairAction(matePosition, expectedMate, true, 1));
        } else if ((hostSingle || hostExact) && mateAir) {
            observedActions = 1;
            actions.add(new ChestPairAction(matePosition, expectedMate, true, 1));
        } else if (hostAir && (mateSingle || mateExact)) {
            observedActions = 1;
            actions.add(new ChestPairAction(target, desired, false, 1));
        } else {
            // Two SINGLE halves cannot be safely joined without a reviewed break/reconcile path.
            return chestPairFailure(settledDebitUnits, "chest_pair_foreign_or_unpairable");
        }
        int remaining = actions.size();
        int receiptDeficit = Math.max(0, observedActions - settledDebitUnits);
        return new ChestPairPlan(actions, observedActions, remaining, settledDebitUnits,
                receiptDeficit, "supported");
    }

    /** Host-only compatibility view used by the existing material planner. */
    public static int remainingChestPairUnits(
        BlockState desired, BlockState observedHost, BlockState observedMate) {
        ChestPairPlan plan = chestPairActionPlan(
                new BlockPos(0, 0, 0), desired, observedHost, observedMate, 0);
        return plan.executable() ? plan.remainingItemUnits() : -1;
    }

    private static ChestPairPlan chestPairFailure(int settledDebitUnits, String reason) {
        return new ChestPairPlan(List.of(), 0, 0,
                Math.max(0, Math.min(2, settledDebitUnits)), 0, reason);
    }

    private static int remainingChestHostUnits(BlockState desired, BlockState observed) {
        if (!(desired.getBlock() instanceof ChestBlock) || !desired.hasProperty(ChestBlock.TYPE)
                || desired.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return observed == null || observed.isAir() ? 1 : desired.equals(observed) ? 0 : -1;
        }
        if (observed == null || observed.isAir()) return 2;
        if (desired.equals(observed)) return 0;
        return isCompatibleSingleChest(desired, observed) ? 1 : -1;
    }

    private static boolean isCompatibleSingleChest(BlockState expectedPairHalf, BlockState state) {
        return state != null && state.getBlock() instanceof ChestBlock
                && state.hasProperty(ChestBlock.TYPE)
                && state.getValue(ChestBlock.TYPE) == ChestType.SINGLE
                && expectedPairHalf != null
                && sameExcept(expectedPairHalf, state, ChestBlock.TYPE.getName());
    }

    private static int countedRemainingUnits(
            BlockState desired, BlockState observed, int fullUnits) {
        for (String property : List.of("layers", "candles", "pickles", "eggs", "flower_amount")) {
            Integer desiredValue = integerProperty(desired, property);
            Integer observedValue = integerProperty(observed, property);
            if (desiredValue == null || observedValue == null) continue;
            if (observedValue >= desiredValue || !sameExcept(desired, observed, property)) return -1;
            return Math.min(Math.min(MAX_ITEM_UNITS_PER_UNIT, fullUnits), desiredValue - observedValue);
        }
        return -1;
    }

    private static int slabRemainingUnits(BlockState desired, BlockState observed, int fullUnits) {
        if (!(desired.getBlock() instanceof SlabBlock)
                || !desired.hasProperty(SlabBlock.TYPE) || !observed.hasProperty(SlabBlock.TYPE)
                || desired.getValue(SlabBlock.TYPE) != SlabType.DOUBLE
                || observed.getValue(SlabBlock.TYPE) == SlabType.DOUBLE) return -1;
        return sameExcept(desired, observed, "type") ? Math.min(1, fullUnits) : -1;
    }

    /** Returns the bounded, version-independent logical recipe identifier for a registry block. */
    public static String canonicalRecipeId(ResourceLocation blockId) {
        Objects.requireNonNull(blockId, "blockId");
        return RECIPE_PREFIX + blockId.getNamespace() + "/" + blockId.getPath();
    }

    /** Computes the state a normal BlockItem interaction would attempt. */
    public Optional<BlockState> preview(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockPos support,
            Direction face) {
        return preview(level, placer, stack, hit(support, face), placer.getYRot(),
                placer.getXRot(), placer.isShiftKeyDown());
    }

    /**
     * Runs the same BlockItem update-placement/get-placement-state pipeline as the live item
     * without mutating the world.  The orientation and secondary-use flags are scoped and always
     * restored, because both BlockPlaceContext and vanilla directional blocks consult the entity.
     */
    public Optional<BlockState> preview(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockHitResult hit,
            float yaw,
            float pitch,
            boolean secondaryUse) {
        return preview(level, placer, stack, hit, yaw, pitch, secondaryUse, null);
    }

    private Optional<BlockState> preview(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockHitResult hit,
            float yaw,
            float pitch,
            boolean secondaryUse,
            BlockPos expectedPlacementTarget) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(placer, "placer");
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(hit, "hit");
        if (stack.isEmpty()) {
            return Optional.empty();
        }
        Optional<BlockState> cauldron = previewCauldron(level, stack, hit);
        if (cauldron.isPresent()) return cauldron;
        Optional<BlockState> fluid = previewFluidSource(level, stack, hit);
        if (fluid.isPresent()) return fluid;
        Optional<BlockState> potted = previewPottedInsert(level, stack, hit);
        if (potted.isPresent()) return potted;
        if (!(stack.getItem() instanceof BlockItem blockItem)) return Optional.empty();
        float oldYaw = placer.getYRot();
        float oldPitch = placer.getXRot();
        boolean oldSecondary = placer.isShiftKeyDown();
        placer.setYRot(yaw);
        placer.setXRot(pitch);
        placer.setShiftKeyDown(secondaryUse);
        try {
            return LivingEntityPlacementContext.withEntity(placer, () -> {
                final Player vanillaPlayer = placer instanceof Player player ? player : null;
                BlockPlaceContext place = new BlockPlaceContext(
                        level, vanillaPlayer, InteractionHand.MAIN_HAND, stack, hit) {
                    @Override
                    public Direction getHorizontalDirection() {
                        return Direction.fromYRot(placer.getYRot());
                    }

                    @Override
                    public float getRotation() {
                        return placer.getYRot();
                    }

                    @Override
                    public boolean isSecondaryUseActive() {
                        return secondaryUse;
                    }

                    @Override
                    public Direction getNearestLookingDirection() {
                        return Direction.orderedByNearest(placer)[0];
                    }

                    @Override
                    public Direction getNearestLookingVerticalDirection() {
                        return Direction.getFacingAxis(placer, Direction.Axis.Y);
                    }

                    @Override
                    public Direction[] getNearestLookingDirections() {
                        Direction[] directions = Direction.orderedByNearest(placer);
                        if (replacingClickedOnBlock()) return directions;
                        Direction clickedFace = getClickedFace();
                        int index = 0;
                        while (index < directions.length
                                && directions[index] != clickedFace.getOpposite()) index++;
                        if (index > 0) {
                            System.arraycopy(directions, 0, directions, 1, index);
                            directions[0] = clickedFace.getOpposite();
                        }
                        return directions;
                    }
                };
                VirtualPlacement placement = virtualPlacement(blockItem, place);
                return expectedPlacementTarget == null
                        ? Optional.ofNullable(placement).map(VirtualPlacement::state)
                        : placementStateAtTarget(expectedPlacementTarget, placement);
            });
        } catch (RuntimeException invalidPlacement) {
            debugAuthorityException(invalidPlacement); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        } finally {
            placer.setYRot(oldYaw);
            placer.setXRot(oldPitch);
            placer.setShiftKeyDown(oldSecondary);
        }
    }

    /** Pure preview of FlowerPotBlock.use: the host pot is mutated, not replaced by BlockItem.useOn. */
    private static Optional<BlockState> previewPottedInsert(Level level, ItemStack stack, BlockHitResult hit) {
        if (!(stack.getItem() instanceof BlockItem blockItem)
                || !(level.getBlockState(hit.getBlockPos()).getBlock() instanceof FlowerPotBlock pot)) {
            return Optional.empty();
        }
        return pottedFinalState(pot, blockItem.getBlock());
    }

    private static Optional<BlockState> previewCauldron(Level level, ItemStack stack, BlockHitResult hit) {
        BlockState observed = level.getBlockState(hit.getBlockPos());
        if (observed == null) return Optional.empty();
        if (stack.getItem() == Items.WATER_BUCKET
                && (observed.getBlock() == Blocks.CAULDRON
                || observed.getBlock() == Blocks.WATER_CAULDRON)) {
            return Optional.of(Blocks.WATER_CAULDRON.defaultBlockState()
                    .setValue(LayeredCauldronBlock.LEVEL, 3));
        }
        if (stack.getItem() == Items.LAVA_BUCKET && observed.getBlock() == Blocks.CAULDRON) {
            return Optional.of(Blocks.LAVA_CAULDRON.defaultBlockState());
        }
        if (stack.getItem() == Items.POWDER_SNOW_BUCKET
                && (observed.getBlock() == Blocks.CAULDRON
                || observed.getBlock() == Blocks.POWDER_SNOW_CAULDRON)) {
            return Optional.of(Blocks.POWDER_SNOW_CAULDRON.defaultBlockState()
                    .setValue(LayeredCauldronBlock.LEVEL, 3));
        }
        if (stack.getItem() == Items.POTION
                && stack.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY)
                        .is(Potions.WATER)) {
            if (observed.getBlock() == Blocks.CAULDRON) {
                return Optional.of(Blocks.WATER_CAULDRON.defaultBlockState()
                        .setValue(LayeredCauldronBlock.LEVEL, 1));
            }
            if (observed.getBlock() == Blocks.WATER_CAULDRON
                    && observed.hasProperty(LayeredCauldronBlock.LEVEL)) {
                int fillLevel = observed.getValue(LayeredCauldronBlock.LEVEL);
                if (fillLevel < LayeredCauldronBlock.MAX_FILL_LEVEL) {
                    return Optional.of(observed.setValue(LayeredCauldronBlock.LEVEL, fillLevel + 1));
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<BlockState> previewFluidSource(Level level, ItemStack stack, BlockHitResult hit) {
        if (!(stack.getItem() instanceof BucketItem bucket)) return Optional.empty();
        Fluid fluid = bucket instanceof IBucketAccessor accessor ? accessor.getFluid() : null;
        if (fluid == null || fluid == Fluids.EMPTY || fluid.defaultFluidState().isEmpty()) {
            return Optional.empty();
        }
        BlockPos target = hit.getBlockPos().relative(hit.getDirection());
        BlockState observed = level.getBlockState(target);
        if (observed != null && observed.getBlock() instanceof LiquidBlockContainer) {
            return Optional.empty();
        }
        if (observed != null && !observed.isAir() && !observed.canBeReplaced(fluid)) {
            return Optional.empty();
        }
        return Optional.of(fluid.defaultFluidState().createLegacyBlock());
    }

    /**
     * Typed live handoff for FlowerPotBlock.use.  BlockItem.useOn cannot perform this interaction;
     * callers must lease/protect the host and invoke the host block action with this exact input.
     */
    public Optional<PottedInsertPlan> pottedInsertPlan(
            Level level,
            BlockPos target,
            BlockState desired,
            ItemStack stack,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || target == null || desired == null || stack == null
                || loaded == null || writable == null || stack.isEmpty()
                || !activePolicyAuthority().available()) return Optional.empty();
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || !isPottedAdapter(row.placementAdapter())
                || stack.getItem() != itemForContract(row, desired)) return Optional.empty();
        if (!loaded.test(target) || !hasLoadedPreviewHalo(level, target, desired, target)
                || !listenerFenceSafe(level, target, loaded, writable)) {
            return Optional.empty();
        }
        List<BlockPos> readHalo = previewReadHalo(target, desired, target);
        if (!livePropagationSafe(level, readHalo, loaded)
                || !liveMutationClosureSafe(level, target, desired, loaded)) return Optional.empty();
        List<BlockPos> mutationFootprint;
        try {
            mutationFootprint = liveMutationFootprint(level, target, desired, loaded);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        for (BlockPos position : mutationFootprint) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        BlockState host = level.getBlockState(target);
        if (!(host.getBlock() instanceof FlowerPotBlock pot) || pot.getPotted() != Blocks.AIR) {
            return Optional.empty();
        }
        BlockItem plant = stack.getItem() instanceof BlockItem blockItem ? blockItem : null;
        if (plant == null) return Optional.empty();
        Optional<BlockState> finalState = pottedFinalState(pot, plant.getBlock());
        if (finalState.isEmpty() || !finalState.get().equals(desired)) return Optional.empty();
        return Optional.of(new PottedInsertPlan(target, host, finalState.get(), stack.getItem(), 1, true));
    }

    private static Optional<BlockState> pottedFinalState(FlowerPotBlock pot,
            net.minecraft.world.level.block.Block plant) {
        if (pot == null || plant == null || pot.getPotted() != Blocks.AIR) return Optional.empty();
        ResourceLocation plantId = BuiltInRegistries.BLOCK.getKey(plant);
        if (plantId == null || !"minecraft".equals(plantId.getNamespace())) return Optional.empty();
        String pottedPath = switch (plantId.getPath()) {
            case "azalea" -> "potted_azalea_bush";
            case "flowering_azalea" -> "potted_flowering_azalea_bush";
            default -> "potted_" + plantId.getPath();
        };
        ResourceLocation pottedId = ResourceLocation.tryParse("minecraft:" + pottedPath);
        if (pottedId == null || !BuiltInRegistries.BLOCK.containsKey(pottedId)) return Optional.empty();
        net.minecraft.world.level.block.Block block = BuiltInRegistries.BLOCK.get(pottedId);
        if (!(block instanceof FlowerPotBlock fullPot) || fullPot.getPotted() != plant) {
            return Optional.empty();
        }
        return Optional.of(block.defaultBlockState());
    }

    /**
     * Protected, loaded cauldron host handoff.  The caller must invoke AbstractCauldronBlock.use
     * with the returned item; a generic placement-item debit is never substituted.
     */
    public Optional<CauldronInteractionPlan> cauldronInteractionPlan(
            Level level,
            BlockPos target,
            BlockState desired,
            BlockState observed,
            ItemStack stack,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || target == null || desired == null || observed == null || stack == null
                || loaded == null || writable == null || stack.isEmpty()
                || !activePolicyAuthority().available() || !loaded.test(target)) {
            return Optional.empty();
        }
        if (!hasLoadedPreviewHalo(level, target, desired, target)
                || !listenerFenceSafe(level, target, loaded, writable)
                || !livePropagationSafe(level, previewReadHalo(target, desired, target), loaded)
                || !liveMutationClosureSafe(level, target, desired, loaded)) {
            return Optional.empty();
        }
        List<BlockPos> mutationFootprint;
        try {
            mutationFootprint = liveMutationFootprint(level, target, desired, loaded);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        for (BlockPos position : mutationFootprint) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        Optional<CauldronActionPlan> action = cauldronActionPlan(desired, observed);
        if (action.isEmpty()) return Optional.empty();
        if (!observed.equals(level.getBlockState(target))) return Optional.empty();
        if (!cauldronStackAllowed(desired, observed, stack)) return Optional.empty();
        return Optional.of(new CauldronInteractionPlan(target, action.get(), stack.getItem(), true));
    }

    /**
     * Compiles the reviewed air-to-filled-cauldron recipe and derives the exact resume index from
     * the observed state.  No caller may substitute a generic potion, omit the returned container,
     * or restart the sequence after the empty host has already been placed.
     */
    public Optional<CompoundCauldronPlan> compoundCauldronPlan(
            BlockPos target,
            BlockState desired,
            BlockState observed) {
        PolicyAuthority authority = activePolicyAuthority();
        if (target == null || desired == null || observed == null || !authority.available()
                || authority.policy() == null || desired.getBlock() != Blocks.WATER_CAULDRON
                || !desired.hasProperty(LayeredCauldronBlock.LEVEL)) {
            return Optional.empty();
        }
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !isCauldronAdapter(row.placementAdapter())) {
            return Optional.empty();
        }
        VanillaPlacementPolicy.Contract desiredContract = waterCauldronContract(
                desired.getValue(LayeredCauldronBlock.LEVEL)).orElse(null);
        if (desiredContract == null) return Optional.empty();
        Optional<VanillaPlacementPolicy.CompoundRecipe> configured =
                authority.policy().compoundRecipe(desiredContract.contractId());
        if (configured.isEmpty()) return Optional.empty();
        VanillaPlacementPolicy.CompoundRecipe recipe = configured.get();
        ResourceLocation desiredId = BuiltInRegistries.BLOCK.getKey(desired.getBlock());
        Optional<BlockState> configuredFinal = compoundCauldronState(recipe.finalStatePredicate());
        if (desiredId == null || !recipe.blockId().equals(desiredId.toString())
                || !recipe.contractId().equals(desiredContract.contractId())
                || !"state.compound.cauldron.air_host".equals(recipe.hostStatePredicate())
                || configuredFinal.isEmpty() || !configuredFinal.get().equals(desired)
                || recipe.totalInputUnits() != recipe.actions().size()) {
            return Optional.empty();
        }
        List<CompoundCauldronStep> steps = new ArrayList<>(recipe.actions().size());
        Set<BlockState> observedStates = new HashSet<>();
        for (VanillaPlacementPolicy.CompoundAction action : recipe.actions()) {
            Optional<BlockState> before = compoundCauldronState(action.observedStatePredicate());
            Optional<BlockState> after = compoundCauldronState(action.resultingStatePredicate());
            Item input = compoundItem(action.inputItemId());
            Item output = compoundItem(action.outputItemId());
            if (before.isEmpty() || after.isEmpty() || input == null || output == null
                    || action.inputCount() != 1 || !observedStates.add(before.get())) {
                return Optional.empty();
            }
            CompoundStepKind kind = action.order() == 1
                    ? CompoundStepKind.HOST_PLACEMENT : CompoundStepKind.CAULDRON_INTERACTION;
            try {
                steps.add(new CompoundCauldronStep(
                        action.order(), before.get(), after.get(), input, action.inputVariant(),
                        output, action.outputCount(), action.outputVariant(), kind));
            } catch (IllegalArgumentException invalidPolicy) {
                return Optional.empty();
            }
        }
        if (steps.isEmpty() || !steps.get(0).observedState().isAir()
                || !steps.get(steps.size() - 1).resultingState().equals(desired)) {
            return Optional.empty();
        }
        int next = observed.equals(desired) ? steps.size() : -1;
        for (int i = 0; i < steps.size() && next < 0; i++) {
            if (steps.get(i).observedState().equals(observed)) next = i;
        }
        if (next < 0) return Optional.empty();
        try {
            return Optional.of(new CompoundCauldronPlan(
                    target, desired, recipe.recipeId(), recipe.contractId(), steps, next,
                    recipe.totalInputUnits()));
        } catch (IllegalArgumentException invalidPolicy) {
            return Optional.empty();
        }
    }

    boolean compoundInputMatches(CompoundCauldronStep step, ItemStack stack) {
        if (step == null || stack == null || stack.isEmpty() || stack.getCount() < 1) return false;
        try {
            return resourceKeys.key(stack).equals(resourceKeys.key(step.inputTemplate()));
        } catch (RuntimeException invalidIdentity) {
            return false;
        }
    }

    private boolean compoundInputMatches(
            net.minecraft.core.HolderLookup.Provider registries,
            CompoundCauldronStep step,
            ItemStack stack) {
        if (step == null || stack == null || stack.isEmpty() || stack.getCount() < 1) return false;
        try {
            return resourceKeys.key(registries, stack).equals(
                    resourceKeys.key(registries, step.inputTemplate()));
        } catch (RuntimeException invalidIdentity) {
            return false;
        }
    }

    private static Optional<BlockState> compoundCauldronState(String predicate) {
        if (predicate == null) return Optional.empty();
        return switch (predicate) {
            case "state.compound.air" -> Optional.of(Blocks.AIR.defaultBlockState());
            case "state.compound.cauldron.empty" -> Optional.of(Blocks.CAULDRON.defaultBlockState());
            case "state.cauldron_water.level1.target_exact" -> Optional.of(
                    Blocks.WATER_CAULDRON.defaultBlockState()
                            .setValue(LayeredCauldronBlock.LEVEL, 1));
            case "state.cauldron_water.level2.target_exact" -> Optional.of(
                    Blocks.WATER_CAULDRON.defaultBlockState()
                            .setValue(LayeredCauldronBlock.LEVEL, 2));
            case "state.cauldron_water.level3.target_exact" -> Optional.of(
                    Blocks.WATER_CAULDRON.defaultBlockState()
                            .setValue(LayeredCauldronBlock.LEVEL, 3));
            default -> Optional.empty();
        };
    }

    private static Item compoundItem(String itemId) {
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        return id == null || !BuiltInRegistries.ITEM.containsKey(id)
                ? null : BuiltInRegistries.ITEM.get(id);
    }

    /** Protected, loaded DispensibleContainerItem.emptyContents handoff for a contained source. */
    public Optional<FluidSourcePlan> fluidSourcePlan(
            Level level,
            BlockPos target,
            BlockState desired,
            ItemStack stack,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || target == null || desired == null || stack == null
                || loaded == null || writable == null || stack.isEmpty()
                || !activePolicyAuthority().available()
                || !(stack.getItem() instanceof DispensibleContainerItem)) return Optional.empty();
        if (desired.getBlock() == Blocks.WATER && level.dimensionType().ultraWarm()) {
            return Optional.empty();
        }
        Resolution resolution = resolve(desired);
        if (!resolution.supported() || !isFluidSourceAdapter(
                resolution.recipe().contract().actionSequence().get(0).adapterId())
                || stack.getItem() != resolution.recipe().item()) return Optional.empty();
        if (!hasLoadedPreviewHalo(level, target, desired, target)
                || !listenerFenceSafe(level, target, loaded, writable)
                || !livePropagationSafe(level, previewReadHalo(target, desired, target), loaded)
                || !liveMutationClosureSafe(level, target, desired, loaded)) return Optional.empty();
        List<BlockPos> mutationFootprint;
        try {
            mutationFootprint = liveMutationFootprint(level, target, desired, loaded);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        for (BlockPos position : mutationFootprint) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        BlockState expectedObserved = level.getBlockState(target);
        if (expectedObserved == null) return Optional.empty();
        Optional<ActionTransfer> transfer = fluidSourceActionTransfer(desired);
        return transfer.map(value -> new FluidSourcePlan(target, expectedObserved, desired, stack.getItem(), value,
                mutationFootprint, true));
    }

    /**
     * Ordinary protected-plan overload for host interactions.  The returned geometry is not a
     * generic BlockItem recipe: exactly one nested typed handoff must be consumed by the executor,
     * and the loaded/writable predicates fence its host/containment receipt before side effects.
     */
    public Optional<HostInteractionPlan> plan(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockPos target,
            BlockState desired,
            BlockState observed,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || placer == null || stack == null || target == null || desired == null
                || observed == null || loaded == null || writable == null || stack.isEmpty()) {
            return Optional.empty();
        }
        Resolution resolution = resolve(desired);
        if (!resolution.supported()) return Optional.empty();
        String adapter = resolution.recipe().contract().actionSequence().isEmpty()
                ? "" : resolution.recipe().contract().actionSequence().get(0).adapterId();
        if (!isPottedAdapter(adapter) && !isCauldronAdapter(adapter)
                && !isFluidSourceAdapter(adapter)) return Optional.empty();
        Optional<CompoundCauldronPlan> compound = isCauldronAdapter(adapter)
                ? compoundCauldronPlan(target, desired, observed) : Optional.empty();
        Optional<CompoundCauldronStep> nextCompoundStep = compound.flatMap(CompoundCauldronPlan::nextStep);
        boolean exactItem = stack.getItem() == resolution.recipe().item();
        boolean dynamicCauldron = isCauldronAdapter(adapter)
                && cauldronStackAllowed(desired, observed, stack);
        boolean exactCompoundItem = nextCompoundStep.isPresent()
                && compoundInputMatches(level.registryAccess(), nextCompoundStep.get(), stack);
        if (!exactItem && !dynamicCauldron && !exactCompoundItem) return Optional.empty();
        BlockPos clicked = isFluidSourceAdapter(adapter) ? target.below().immutable() : target.immutable();
        if (!loaded.test(clicked) || !hasLoadedPreviewHalo(level, target, desired, clicked)
                || !placementFootprintSafe(level, target, desired, loaded, writable,
                nextCompoundStep.orElse(null))) {
            return Optional.empty();
        }
        if (!livePropagationSafe(level, previewReadHalo(target, desired, clicked), loaded)
                || !listenerFenceSafe(level, target, loaded, writable)
                || !liveMutationClosureSafe(level, target, desired, loaded)) {
            return Optional.empty();
        }
        List<BlockPos> liveFootprint;
        try {
            liveFootprint = liveMutationFootprint(level, target, desired, loaded);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        for (BlockPos position : liveFootprint) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        Direction face = Direction.UP;
        Vec3 hitLocation = Vec3.atCenterOf(clicked).add(0.0D, 0.5D, 0.0D);
        float[] aim = aim(placer, hitLocation);
        InteractionPlan geometry = new InteractionPlan(target, clicked, face, hitLocation,
                aim[0], aim[1], false, footprint(target, desired));
        if (nextCompoundStep.isPresent()) {
            return Optional.of(new HostInteractionPlan(geometry, null, null, null, null,
                    compound.get(), resolution.recipe().contract().reconciliationVerifier()));
        }
        if (isPottedAdapter(adapter)) {
            return pottedInsertPlan(level, target, desired, stack, loaded, writable)
                    .map(value -> new HostInteractionPlan(geometry, value, null, null,
                            resolution.recipe().contract().reconciliationVerifier()));
        }
        if (isCauldronAdapter(adapter)) {
            return cauldronInteractionPlan(level, target, desired, observed, stack, loaded, writable)
                    .map(value -> new HostInteractionPlan(geometry, null, value, null,
                            resolution.recipe().contract().reconciliationVerifier()));
        }
        return fluidSourcePlan(level, target, desired, stack, loaded, writable)
                .map(value -> new HostInteractionPlan(geometry, null, null, value,
                        resolution.recipe().contract().reconciliationVerifier()));
    }

    /**
     * Fences and freezes an already resolver-minted operator crop mutation as an executable host
     * handoff.  The authority carries the exact observed state and mutation footprint; this method
     * never resolves a replacement seed recipe or chooses another target.
     */
    public Optional<HostInteractionPlan> cropHostInteractionPlan(
            Level level,
            LivingEntity placer,
            CropOperatorMutationPlan crop,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || placer == null || crop == null || loaded == null || writable == null) {
            return Optional.empty();
        }
        BlockPos target = crop.target();
        if (!loaded.test(target) || !writable.test(target)
                || !level.getBlockState(target).equals(crop.expectedObserved())
                || !hasLoadedPreviewHalo(level, target, crop.desiredState(), target)
                || !listenerFenceSafe(level, target, loaded, writable)
                || !livePropagationSafe(level, previewReadHalo(target, crop.desiredState(), target), loaded)
                || !liveMutationClosureSafe(level, target, crop.desiredState(), loaded)) {
            return Optional.empty();
        }
        for (BlockPos position : crop.mutationFootprint()) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        Vec3 hitLocation = Vec3.atCenterOf(target).add(0.0D, 0.5D, 0.0D);
        float[] aim = aim(placer, hitLocation);
        InteractionPlan geometry = new InteractionPlan(target, target, Direction.UP, hitLocation,
                aim[0], aim[1], false, footprint(target, crop.desiredState()));
        return Optional.of(new HostInteractionPlan(geometry, null, null, null, crop, null,
                crop.authorityContract().reconciliationVerifier()));
    }

    /**
     * Resolver-owned typed handoff fixture.  Valid host envelopes are issued here rather than by a
     * caller constructing a public container record; the ordinary plan above remains the only live
     * issuance path and carries its loaded/writable/containment checks before calling these records.
     */
    HostInteractionPlan hostHandoffEnvelopeFixture() {
        BlockPos target = BlockPos.ZERO;
        InteractionPlan geometry = new InteractionPlan(
                target, target, Direction.UP, Vec3.atCenterOf(target),
                0.0F, 0.0F, false, List.of(target));
        PottedInsertPlan potted = new PottedInsertPlan(
                target, Blocks.FLOWER_POT.defaultBlockState(),
                Blocks.POTTED_OAK_SAPLING.defaultBlockState(), Blocks.OAK_SAPLING.asItem(), 1, true);
        return new HostInteractionPlan(geometry, potted, null, null,
                "verify.reconcile.potted_insert.receipt_v2");
    }

    /** Mints the opaque crop capability from one exact operation-bound frozen site action. */
    Optional<CropOperatorAuthority> issueCropOperatorAuthority(
            UUID operationId,
            SchematicBuildSiteSelectionCodec.Authority siteAuthority,
            BlockPos target,
            BlockState desired,
            ItemStack pristineStack) {
        return issueCropOperatorAuthority(operationId, siteAuthority, target, desired,
                pristineStack, false);
    }

    Optional<CropOperatorAuthority> issueCropOperatorAuthority(
            UUID operationId,
            SchematicBuildSiteSelectionCodec.Authority siteAuthority,
            BlockPos target,
            BlockState desired,
            ItemStack pristineStack,
            boolean freeBuilding) {
        PolicyAuthority policy = activePolicyAuthority();
        if (operationId == null || siteAuthority == null || target == null || desired == null
                || pristineStack == null || pristineStack.isEmpty() || pristineStack.getCount() != 1
                || !policy.available() || !freeBuilding || cropPlacementBaseline(desired)
                || !siteAuthority.identity().freeBuilding()) {
            return Optional.empty();
        }
        String policyDigest = loadedPolicyAuthorityDigest();
        if (policyDigest == null
                || !policyDigest.equals(siteAuthority.identity().policyAuthorityToken())
                || !siteAuthority.selection().selected()
                || !siteAuthority.selection().scaffoldPlan().plannerProven()) {
            return Optional.empty();
        }
        long matchingActions = siteAuthority.selection().scaffoldPlan().actionPlans().stream()
                .filter(action -> action.requiresPlacement()
                        && action.target().equals(target)
                        && action.desired().equals(desired))
                .count();
        if (matchingActions != 1L) return Optional.empty();
        PolicyRow row = policyRowForState(desired);
        Optional<VanillaPlacementPolicy.Contract> operatorContract = row == null
                ? Optional.empty() : operatorFreeCropContract(row);
        if (!operatorCropDesiredAllowed(row, desired, operatorContract.orElse(null))) {
            return Optional.empty();
        }
        Item expectedItem = itemForContract(row, desired);
        if (expectedItem == null || pristineStack.getItem() != expectedItem) return Optional.empty();
        ResourceKey expectedKey;
        ResourceKey observedKey;
        try {
            expectedKey = resourceKeys.key(expectedItem);
            observedKey = resourceKeys.key(pristineStack);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        if (!expectedKey.equals(observedKey)) return Optional.empty();
        return Optional.of(new CropOperatorAuthority(
                operationId, siteAuthority.digest(), policyDigest, freeBuilding,
                target, desired, expectedKey,
                operatorContract.get().contractId()));
    }

    /**
     * Explicit operator-only crop age handoff.  The caller must supply the operation's explicit
     * authorization fence; it is deliberately a separate contract from resolve(): no paid seed
     * recipe may claim that it can manufacture an arbitrary age.
     */
    public Optional<CropOperatorMutationPlan> cropOperatorMutationPlan(
            Level level,
            UUID operationId,
            BlockPos target,
            BlockState desired,
            ItemStack pristineStack,
            CropOperatorAuthority authority,
            Predicate<BlockPos> loaded,
            Predicate<BlockPos> writable) {
        if (level == null || operationId == null || target == null || desired == null
                || pristineStack == null || authority == null || loaded == null || writable == null
                || pristineStack.isEmpty() || pristineStack.getCount() != 1
                || !activePolicyAuthority().available() || cropPlacementBaseline(desired)
                || !authority.freeBuilding()) {
            return Optional.empty();
        }
        PolicyRow row = policyRowForState(desired);
        Optional<VanillaPlacementPolicy.Contract> operatorContract = row == null
                ? Optional.empty() : operatorFreeCropContract(row);
        if (!operatorCropDesiredAllowed(row, desired, operatorContract.orElse(null))) {
            return Optional.empty();
        }
        Item expectedItem = itemForContract(row, desired);
        ResourceKey pristineKey;
        try {
            if (expectedItem == null || pristineStack.getItem() != expectedItem) return Optional.empty();
            pristineKey = resourceKeys.key(pristineStack);
            if (!pristineKey.equals(resourceKeys.key(expectedItem))) return Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        String policyDigest = loadedPolicyAuthorityDigest();
        if (policyDigest == null || !authority.matches(operationId, target, desired, pristineKey,
                policyDigest, true, operatorContract.get())) return Optional.empty();
        if (!loaded.test(target) || !writable.test(target)) return Optional.empty();
        for (VanillaPlacementPolicy.Offset offset : row.contract().previewReadHalo()) {
            if (!loaded.test(target.offset(offset.x(), offset.y(), offset.z()))) return Optional.empty();
        }
        List<BlockPos> readHalo = previewReadHalo(target, desired, target);
        if (!livePropagationSafe(level, readHalo, loaded)
                || !liveMutationClosureSafe(level, target, desired, loaded)) return Optional.empty();
        List<BlockPos> mutationFootprint;
        try {
            mutationFootprint = liveMutationFootprint(level, target, desired, loaded);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        for (BlockPos position : mutationFootprint) {
            if (!loaded.test(position) || !writable.test(position)) return Optional.empty();
        }
        if (!desired.canSurvive(level, target)) return Optional.empty();
        BlockState observed = level.getBlockState(target);
        if (observed == null || (!observed.isAir() && observed.getBlock() != desired.getBlock())) {
            return Optional.empty();
        }
        return Optional.of(new CropOperatorMutationPlan(target, desired, observed, mutationFootprint,
                authority, operatorContract.get(), "operator_authorized_age_override", 0));
    }

    /** Rehydrates only the resolver-minted crop capability carried by a decoded authority. */
    static Optional<CropOperatorMutationPlan> rehydrateCropOperatorMutationPlan(
            BlockPos target,
            BlockState desired,
            BlockState expectedObserved,
            List<BlockPos> mutationFootprint,
            UUID operationId,
            String siteAuthorityDigest,
            String policyAuthorityToken,
            ResourceKey pristineItemKey,
            String contractId,
            String authorization,
            int debitUnits) {
        return rehydrateCropOperatorMutationPlan(target, desired, expectedObserved,
                mutationFootprint, operationId, siteAuthorityDigest, policyAuthorityToken,
                pristineItemKey, contractId, authorization, debitUnits, false);
    }

    static Optional<CropOperatorMutationPlan> rehydrateCropOperatorMutationPlan(
            BlockPos target,
            BlockState desired,
            BlockState expectedObserved,
            List<BlockPos> mutationFootprint,
            UUID operationId,
            String siteAuthorityDigest,
            String policyAuthorityToken,
            ResourceKey pristineItemKey,
            String contractId,
            String authorization,
            int debitUnits,
            boolean freeBuilding) {
        if (target == null || desired == null || expectedObserved == null || operationId == null
                || siteAuthorityDigest == null || policyAuthorityToken == null
                || pristineItemKey == null || contractId == null || authorization == null
                || !freeBuilding) {
            return Optional.empty();
        }
        PolicyAuthority policy = activePolicyAuthority();
        String loadedDigest = loadedPolicyAuthorityDigest();
        if (!policy.available() || loadedDigest == null || !loadedDigest.equals(policyAuthorityToken)) {
            return Optional.empty();
        }
        PolicyRow row = policyRowForState(desired);
        Optional<VanillaPlacementPolicy.Contract> operatorContract = row == null
                ? Optional.empty() : operatorFreeCropContract(row);
        if (!operatorCropDesiredAllowed(row, desired, operatorContract.orElse(null))
                || operatorContract.get().contractId().equals(contractId) == false
                || !operatorMutationAuthorizationAllowed(operatorContract.get(), authorization, debitUnits)) {
            return Optional.empty();
        }
        Item expectedItem = itemForContract(row, desired);
        if (expectedItem == null || resourceKeyFor(expectedItem).isEmpty()
                || !resourceKeyFor(expectedItem).get().equals(pristineItemKey)) {
            return Optional.empty();
        }
        try {
            CropOperatorAuthority authority = new CropOperatorAuthority(
                    operationId, siteAuthorityDigest, policyAuthorityToken, freeBuilding,
                    target, desired,
                    pristineItemKey, contractId);
            return Optional.of(new CropOperatorMutationPlan(target, desired, expectedObserved,
                    mutationFootprint, authority, operatorContract.get(), authorization, debitUnits));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private static Optional<ResourceKey> resourceKeyFor(Item item) {
        try {
            return Optional.of(new MinecraftResourceKeyAdapter().key(item));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static boolean operatorCropDesiredAllowed(
            PolicyRow row,
            BlockState desired,
            VanillaPlacementPolicy.Contract operatorContract) {
        return row != null && desired != null && row.executable()
                && implementedRow(row, ExecutionMode.SURVIVAL_RECIPE)
                && isCropAdapter(row.placementAdapter())
                && !(desired.getBlock() instanceof PitcherCropBlock
                && integerProperty(desired, "age") != null
                && integerProperty(desired, "age") >= 3)
                && row.contract().prerequisites().contains("operator_authorized_age_override")
                && operatorContractReady(row, operatorContract);
    }

    /**
     * Finds a deterministic vanilla hit that predicts the requested state.  Candidate order is
     * adapter-owned: hanging/attached states try their supporting face first, upper halves use a
     * side upper-half hit, and chest pairing uses ordinary (non-secondary) placement.  Every
     * accepted candidate is previewed through the scoped BlockItem pipeline and must predict the
     * exact requested target state; a state with no proven footprint is rejected before useOn.
     */
    public Optional<InteractionPlan> plan(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockPos target,
            BlockState desired,
            BlockState observed) {
        return plan(level, placer, stack, target, desired, observed, null);
    }

    private Optional<InteractionPlan> plan(
            Level level,
            LivingEntity placer,
            ItemStack stack,
            BlockPos target,
            BlockState desired,
            BlockState observed,
            SupportHint frozenSupport) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(placer, "placer");
        Objects.requireNonNull(stack, "stack");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        Resolution resolution = resolve(desired);
        boolean exactRecipeItem = resolution.supported() && !stack.isEmpty()
                && stack.getItem() == resolution.recipe().item();
        boolean dynamicCauldronItem = resolution.supported()
                && isCauldronAdapter(resolution.recipe().contract().actionSequence().get(0).adapterId())
                && cauldronStackAllowed(desired, observed, stack);
        if (!resolution.supported() || (!exactRecipeItem && !dynamicCauldronItem)) {
            debugAuthorityReject(true, "ordinary_recipe_or_item_mismatch", target); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return Optional.empty();
        }
        String resolvedAdapter = resolution.recipe().contract().actionSequence().get(0).adapterId();
        // These are not BlockItem.useOn transitions in 1.20.1.  Keep the generic plan seam
        // fail-closed until the caller consumes the typed host/container handoff below.
        if (isPottedAdapter(resolvedAdapter) || isCauldronAdapter(resolvedAdapter)
                || isFluidSourceAdapter(resolvedAdapter)) {
            return Optional.empty();
        }
        BlockPos placementTarget = multipartRoot(target, desired);
        List<Candidate> candidates = candidates(placementTarget, desired, observed,
                resolution.recipe().family());
        for (Candidate candidate : candidates) {
            if (!matchesFrozenSupport(frozenSupport, candidate.clickedPos(), candidate.face())) continue;
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Keep the last attempted matching candidate's reason and snapshot together.
            debugAuthorityClearFailure();
            debugAuthorityPrediction(null);
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            if (debugAuthorityReject(!resolution.recipe().contract().hitFaces().contains(faceToken(candidate.face())), "ordinary_frozen_face_not_in_contract", candidate.clickedPos())) continue; // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            if (candidate.secondaryUse()
                    && resolution.recipe().contract().secondaryUse()
                    != VanillaPlacementPolicy.SecondaryUse.ALLOWED) continue;
            if (!hasLoadedPreviewHalo(level, target, desired, candidate.clickedPos())) continue;
            BlockHitResult hit = new BlockHitResult(candidate.hitLocation(), candidate.face(),
                    candidate.clickedPos(), false);
            float[] aim = aim(placer, candidate.hitLocation());
            Optional<BlockState> predicted = preview(level, placer, stack, hit, aim[0], aim[1],
                    candidate.secondaryUse(), placementTarget);
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Retain one candidate failure; a later success still wins normally.
            predicted.ifPresent(VanillaPlacementRecipeResolver::debugAuthorityPrediction);
            if (debugAuthorityReject(predicted.isEmpty(), "ordinary_prediction_empty", target)
                    || debugAuthorityReject((!predicted.get().equals(desired)
                    && !multipartPredictionMatches(desired, predicted.get())
                    && !neighborDerivedPredecessor(desired, predicted.get())), "ordinary_predicted_state_mismatch", target)) continue;
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            Resolution predictedResolution = resolve(predicted.get());
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Preserve the predicted contract check exactly.
            if (debugAuthorityReject(!predictedResolution.supported()
                    || !predictedResolution.recipe().contract().contractId()
                            .equals(resolution.recipe().contract().contractId()), "ordinary_predicted_contract_mismatch", target)) continue;
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            List<BlockPos> footprint = footprint(target, desired);
            return Optional.of(new InteractionPlan(target, candidate.clickedPos(), candidate.face(),
                    candidate.hitLocation(), aim[0], aim[1], candidate.secondaryUse(), footprint));
        }
        debugAuthorityReject(true, "ordinary_no_usable_frozen_support_candidate", target); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        return Optional.empty();
    }

    /**
     * Chooses an interaction for the current construction step without approving its site.
     * Native previews may choose the hit/aim, but cannot prevent the actual attempt. Typed
     * container transfers retain the same recipe-owned inputs, outputs and reconciliation view.
     */
    Optional<InteractionPlan> constructionPlan(
            Level level, LivingEntity placer, BlockPos target, BlockState desired, BlockState observed) {
        Resolution resolution = resolve(desired);
        if (!resolution.supported()) return Optional.empty();
        PlacementRecipe recipe = resolution.recipe();
        String adapter = recipe.contract().actionSequence().get(0).adapterId();
        BlockState next = constructionNextState(level, target, desired, observed).orElse(null);
        if (next == null) return Optional.empty();
        ItemStack stack = new ItemStack(recipe.item());
        BlockPos clicked = target;
        Vec3 location = Vec3.atCenterOf(clicked).add(0.0D, 0.5D, 0.0D);
        float[] aim = aim(placer, location);
        InteractionPlan geometry = new InteractionPlan(target, clicked, Direction.UP, location,
                aim[0], aim[1], false, footprint(target, desired));
        if (isCauldronAdapter(adapter)) {
            Optional<CompoundCauldronPlan> compound = compoundCauldronPlan(target, desired, observed);
            if (compound.isPresent()) {
                return Optional.of(geometry.withHostHandoff(new HostInteractionPlan(
                        geometry, null, null, null, null, compound.get(),
                        recipe.contract().reconciliationVerifier())));
            }
            Optional<CauldronActionPlan> action = cauldronActionPlan(desired, observed);
            if (action.isPresent()) {
                Item input = itemById(action.get().transfer().inputItemId());
                if (input == null) return Optional.empty();
                return Optional.of(geometry.withHostHandoff(new HostInteractionPlan(geometry, null,
                        new CauldronInteractionPlan(target, action.get(), input, true), null,
                        recipe.contract().reconciliationVerifier())));
            }
        }
        if (isPottedAdapter(adapter) && observed.getBlock() instanceof FlowerPotBlock pot
                && pot.getPotted() == Blocks.AIR) {
            return Optional.of(geometry.withHostHandoff(new HostInteractionPlan(geometry,
                    new PottedInsertPlan(target, observed, desired, recipe.item(), 1, true),
                    null, null, recipe.contract().reconciliationVerifier())));
        }
        if (isFluidSourceAdapter(adapter)) {
            Optional<ActionTransfer> transfer = fluidSourceActionTransfer(desired);
            if (transfer.isEmpty()) return Optional.empty();
            return Optional.of(geometry.withHostHandoff(new HostInteractionPlan(geometry,
                    null, null, new FluidSourcePlan(target, observed, desired, recipe.item(), transfer.get(),
                    footprint(target, desired), true), recipe.contract().reconciliationVerifier())));
        }
        Optional<InteractionPlan> aimed = plan(level, placer, stack, target, next, observed);
        if (aimed.isPresent()) return aimed;
        List<Candidate> choices = candidates(multipartRoot(target, next), next, observed, recipe.family());
        if (!choices.isEmpty()) {
            Candidate candidate = choices.get(0);
            // Contextual replacement (for example same-item slabs) may redirect a support click.
            // Direct-address the requested root; native placement still decides whether it can act.
            BlockPos click = multipartRoot(target, next);
            Vec3 hit = hitLocation(click, candidate.face(), 0.5D);
            if (stack.getItem() instanceof BlockItem && !constructionAddressMatches(
                    level, placer, stack, new BlockHitResult(hit, candidate.face(), click, false), click)) {
                return Optional.empty();
            }
            float[] angles = aim(placer, hit);
            geometry = new InteractionPlan(target, click, candidate.face(), hit,
                    angles[0], angles[1], candidate.secondaryUse(), footprint(target, next));
        }
        return Optional.of(geometry);
    }

    private static Optional<BlockState> constructionNextState(
            Level level, BlockPos target, BlockState desired, BlockState observed) {
        if (isChestPair(desired) && pairedState(desired) != null) {
            BlockPos mate = target.relative(ChestBlock.getConnectedDirection(desired));
            ChestPairPlan pair = chestPairActionPlan(target, desired, observed, level.getBlockState(mate), 0);
            if (!pair.executable()) return Optional.empty();
            if (pair.actions().isEmpty()) return Optional.of(desired);
            ChestPairAction action = pair.actions().get(0);
            return action.target().equals(target) ? Optional.of(action.expectedState()) : Optional.empty();
        }
        return Optional.of(nextActionState(desired, observed).orElse(desired));
    }

    Optional<PlacementExecutionView> constructionExecutionView(
            Level level, BlockPos target, InteractionPlan interaction, BlockState desired, BlockState observed) {
        return frozenExecutionView(interaction, desired, observed).flatMap(view -> {
            if (interaction.hostHandoff() != null || view.complete()) return Optional.of(view);
            return constructionNextState(level, target, desired, observed).map(next ->
                    new PlacementExecutionView(view.expectedBefore(), next, view.nextInput(),
                            view.outputContainer(), view.outputContainerCount(),
                            isChestPair(desired) ? List.of(view.nextInput()) : view.remainingInputs(),
                            isChestPair(desired) ? view.nextInput().getCount() : view.remainingInputUnits()));
        });
    }

    /** New builds account for each authored chest half separately, including before obstacles clear. */
    int constructionRemainingItemUnits(BlockState desired, BlockState observed) {
        if (!isChestPair(desired)) return remainingItemUnits(desired, observed);
        if (observed == null || observed.isAir()) return 1;
        if (desired.equals(observed) || isCompatibleSingleChest(desired, observed)) return 0;
        return -1;
    }

    static boolean constructionAddressMatches(
            Level level, LivingEntity placer, ItemStack stack, BlockHitResult hit, BlockPos root) {
        return LivingEntityPlacementContext.withEntity(placer, () -> {
            Player player = placer instanceof Player value ? value : null;
            BlockPlaceContext context = new BlockPlaceContext(
                    level, player, InteractionHand.MAIN_HAND, stack, hit) { };
            return context.getClickedPos().equals(root);
        });
    }

    private static boolean matchesFrozenSupport(
            SupportHint frozenSupport, BlockPos clickedPos, Direction face) {
        return frozenSupport == null
                || frozenSupport.clickedPos().equals(clickedPos) && frozenSupport.face() == face;
    }

    /** Regression fixture for two legal supports whose unconstrained and frozen order differ. */
    boolean frozenSupportOrderingFixture() {
        BlockPos target = new BlockPos(8, 64, 8);
        List<Candidate> ordered = candidates(target, Blocks.BOOKSHELF.defaultBlockState(),
                Blocks.AIR.defaultBlockState(), Family.SIMPLE);
        if (ordered.size() < 2) return false;
        Candidate unconstrained = ordered.get(0);
        Candidate frozenCandidate = ordered.get(1);
        SupportHint frozen = new SupportHint(
                frozenCandidate.clickedPos(), frozenCandidate.face());
        return !matchesFrozenSupport(frozen, unconstrained.clickedPos(), unconstrained.face())
                && matchesFrozenSupport(
                frozen, frozenCandidate.clickedPos(), frozenCandidate.face());
    }

    /** One finite physics dependency admitted by the removal-closure authority. */
    public record RemovalDependencyHint(
            BlockPos dependent,
            BlockPos prerequisite,
            SchematicPrestateClearPlan.ClosureFamily family) {
        public RemovalDependencyHint {
            dependent = Objects.requireNonNull(dependent, "dependent").immutable();
            prerequisite = Objects.requireNonNull(prerequisite, "prerequisite").immutable();
            family = Objects.requireNonNull(family, "removal family");
            if (dependent.equals(prerequisite)) {
                throw new IllegalArgumentException("removal dependency cannot self-reference");
            }
        }
    }

    /**
     * Returns only reviewed, finite removal dependencies.  Double plants always include their mate;
     * attachment support is merely an edge candidate and is admitted by the selector only when the
     * support is already part of the explicit clear set.  No generic neighbor graph is inferred.
     */
    public static List<RemovalDependencyHint> removalDependencyHints(
            BlockPos target, BlockState state) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(state, "state");
        ArrayList<RemovalDependencyHint> result = new ArrayList<>();
        if (state.getBlock() instanceof DoublePlantBlock
                && state.hasProperty(DoublePlantBlock.HALF)) {
            DoubleBlockHalf half = state.getValue(DoublePlantBlock.HALF);
            BlockPos lower = half == DoubleBlockHalf.UPPER ? target.below() : target;
            BlockPos upper = lower.above();
            result.add(new RemovalDependencyHint(upper, lower,
                    SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT));
        }
        Optional<SupportHint> support = exclusiveSupportHint(target, state);
        if (support.isPresent() && !support.get().clickedPos().equals(target)
                && !(state.getBlock() instanceof DoublePlantBlock)) {
            result.add(new RemovalDependencyHint(target, support.get().clickedPos(),
                    SchematicPrestateClearPlan.ClosureFamily.ATTACHED_SUPPORT));
        }
        return List.copyOf(result);
    }

    /** Ordered support/hit candidates used by the root's frozen scaffold plan. */
    public static List<SupportHint> supportHints(BlockPos target, BlockState desired) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        if (isUnsupportedAttachmentState(desired)) return List.of();
        PolicyRow row = policyRowForState(desired);
        if (row != null && isMultipartAdapter(row.placementAdapter())) {
            target = multipartRoot(target, desired);
        }
        if (row != null && row.executable() && implementedRow(row)
                && !row.contract().support().required()) return List.of();
        Optional<SupportHint> exclusive = exclusiveSupportHint(target, desired);
        if (exclusive.isPresent()) return List.of(exclusive.get());
        if (row != null && row.executable() && implementedRow(row)
                && row.contract().support().allowedBlockPredicates().stream()
                        .anyMatch(predicate -> predicate.endsWith("_state_derived"))) {
            List<SupportHint> derived = stateDerivedSupportHints(target, desired, row.placementAdapter());
            if (!derived.isEmpty()) return derived;
            return List.of();
        }
        List<SupportHint> hints = new ArrayList<>();
        boolean hanging = Boolean.TRUE.equals(booleanProperty(desired, "hanging"))
                || desired.getBlock() instanceof HangingRootsBlock;
        boolean sideAttached = desired.getBlock() instanceof VineBlock
                || desired.getBlock() instanceof WallBlock;
        boolean upper = hasEnum(desired, "half", Half.TOP)
                || hasEnum(desired, "type", SlabType.TOP);
        if (hanging) hints.add(new SupportHint(target.above(), Direction.DOWN));
        if (upper) hints.add(new SupportHint(target.above(), Direction.DOWN));
        if (!hanging && !upper && !sideAttached) hints.add(new SupportHint(target.below(), Direction.UP));
        for (Direction direction : List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST)) {
            hints.add(new SupportHint(target.relative(direction), direction.getOpposite()));
        }
        if (upper || sideAttached) hints.add(new SupportHint(target.below(), Direction.UP));
        if (hints.isEmpty()) hints.add(new SupportHint(target.below(), Direction.UP));
        return List.copyOf(hints);
    }

    /**
     * State-derived support for blocks whose attachment face is part of the frozen state.  These
     * are exclusive: trying target.below() first can preview a different orientation or mutate an
     * unrelated support block before the real adapter gets a chance to reject it.
     */
    private static Optional<SupportHint> exclusiveSupportHint(BlockPos target, BlockState desired) {
        PolicyRow row = policyRowForState(desired);
        String adapter = row == null ? "" : row.placementAdapter();
        if (isPottedAdapter(adapter)) return Optional.of(new SupportHint(target, Direction.UP));
        if (isCauldronAdapter(adapter)) return Optional.of(new SupportHint(target, Direction.UP));
        if (isFluidSourceAdapter(adapter)) return Optional.of(new SupportHint(target.below(), Direction.UP));
        if (desired.getBlock() instanceof SnowLayerBlock) {
            return Optional.of(new SupportHint(target.below(), Direction.UP));
        }
        if ("adapter.amethyst_attachment.v2".equals(adapter)) {
            return directionalSupport(target, directionProperty(desired, "facing"));
        }
        if ("adapter.surface_attachment.v2".equals(adapter)
                && (desired.getBlock() instanceof LanternBlock
                || desired.getBlock() instanceof HangingRootsBlock)) {
            return Boolean.TRUE.equals(booleanProperty(desired, "hanging"))
                    ? Optional.of(new SupportHint(target.above(), Direction.DOWN))
                    : Optional.of(new SupportHint(target.below(), Direction.UP));
        }
        if (desired.getBlock() instanceof EndRodBlock
                || desired.getBlock() instanceof LightningRodBlock) {
            Direction facing = desired.getValue(BlockStateProperties.FACING);
            return directionalSupport(target, facing);
        }
        if (desired.getBlock() instanceof PointedDripstoneBlock
                && desired.hasProperty(PointedDripstoneBlock.TIP_DIRECTION)) {
            Direction tip = desired.getValue(PointedDripstoneBlock.TIP_DIRECTION);
            return directionalSupport(target, tip);
        }
        if (desired.getBlock() instanceof LadderBlock) {
            Direction facing = desired.getValue(LadderBlock.FACING);
            return horizontalSupport(target, facing);
        }
        if (desired.getBlock() instanceof TripWireHookBlock) {
            Direction facing = desired.getValue(TripWireHookBlock.FACING);
            return horizontalSupport(target, facing);
        }
        if (desired.getBlock() instanceof WallBlock) {
            return Optional.of(new SupportHint(target.below(), Direction.UP));
        }
        if (desired.getBlock() instanceof FaceAttachedHorizontalDirectionalBlock
                && desired.hasProperty(FaceAttachedHorizontalDirectionalBlock.FACE)
                && desired.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            AttachFace face = desired.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
            Direction facing = desired.getValue(BlockStateProperties.HORIZONTAL_FACING);
            return switch (face) {
                case FLOOR -> Optional.of(new SupportHint(target.below(), Direction.UP));
                case CEILING -> Optional.of(new SupportHint(target.above(), Direction.DOWN));
                case WALL -> horizontalSupport(target, facing);
            };
        }
        if (desired.getBlock() instanceof BellBlock
                && desired.hasProperty(BellBlock.ATTACHMENT)
                && desired.hasProperty(BellBlock.FACING)) {
            BellAttachType attachment = desired.getValue(BellBlock.ATTACHMENT);
            Direction facing = desired.getValue(BellBlock.FACING);
            return switch (attachment) {
                case FLOOR -> Optional.of(new SupportHint(target.below(), Direction.UP));
                case CEILING -> Optional.of(new SupportHint(target.above(), Direction.DOWN));
                case SINGLE_WALL, DOUBLE_WALL ->
                        attachment == BellAttachType.DOUBLE_WALL
                                ? Optional.empty()
                                : Optional.of(new SupportHint(target.relative(facing), facing.getOpposite()));
            };
        }
        if (desired.getBlock() instanceof MultifaceBlock) {
            Direction face = singleMultifaceFace(desired);
            return face == null ? Optional.empty()
                    : Optional.of(new SupportHint(target.relative(face), face));
        }
        if (desired.getBlock() instanceof VineBlock) {
            Direction face = singleVineFace(desired);
            return face == null ? Optional.empty()
                    : Optional.of(new SupportHint(target.relative(face), face));
        }
        return Optional.empty();
    }

    private static List<SupportHint> stateDerivedSupportHints(
            BlockPos target, BlockState desired, String adapter) {
        if (!"adapter.surface_attachment.v2".equals(adapter)) return List.of();
        if (desired.getBlock() instanceof ChainBlock && desired.hasProperty(BlockStateProperties.AXIS)) {
            Direction.Axis axis = desired.getValue(BlockStateProperties.AXIS);
            return switch (axis) {
                case X -> List.of(
                        new SupportHint(target.west(), Direction.EAST),
                        new SupportHint(target.east(), Direction.WEST));
                case Z -> List.of(
                        new SupportHint(target.north(), Direction.SOUTH),
                        new SupportHint(target.south(), Direction.NORTH));
                case Y -> List.of(
                        new SupportHint(target.below(), Direction.UP),
                        new SupportHint(target.above(), Direction.DOWN));
            };
        }
        if (desired.getBlock() instanceof RootsBlock) {
            return List.of(new SupportHint(target.below(), Direction.UP));
        }
        if (desired.getBlock() instanceof SporeBlossomBlock) {
            return List.of(new SupportHint(target.above(), Direction.DOWN));
        }
        // Surface-attachment rows without an orientation property (roots variants and sea lanterns)
        // use the ordinary host face.  The row still remains typed and the candidate order is
        // deterministic; it is never a generic BlockItem adapter fallback.
        return List.of(
                new SupportHint(target.below(), Direction.UP),
                new SupportHint(target.north(), Direction.SOUTH),
                new SupportHint(target.east(), Direction.WEST),
                new SupportHint(target.south(), Direction.NORTH),
                new SupportHint(target.west(), Direction.EAST));
    }

    private static Direction directionProperty(BlockState state, String name) {
        for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
            if (name.equals(property.getName()) && state.getValue(property) instanceof Direction direction) {
                return direction;
            }
        }
        return null;
    }

    private static String faceToken(Direction face) {
        return face.getName().toLowerCase(Locale.ROOT);
    }

    private static Optional<SupportHint> horizontalSupport(BlockPos target, Direction facing) {
        if (facing == null || !facing.getAxis().isHorizontal()) return Optional.empty();
        return Optional.of(new SupportHint(target.relative(facing.getOpposite()), facing));
    }

    private static Optional<SupportHint> directionalSupport(BlockPos target, Direction direction) {
        if (direction == null) return Optional.empty();
        return Optional.of(new SupportHint(target.relative(direction.getOpposite()), direction));
    }

    private static boolean isUnsupportedAttachmentState(BlockState state) {
        if (state == null) return true;
        if (state.getBlock() instanceof BellBlock
                && state.hasProperty(BellBlock.ATTACHMENT)
                && state.getValue(BellBlock.ATTACHMENT) == BellAttachType.DOUBLE_WALL) return true;
        if (state.getBlock() instanceof MultifaceBlock) {
            return singleMultifaceFace(state) == null;
        }
        if (state.getBlock() instanceof VineBlock) {
            return singleVineFace(state) == null;
        }
        return false;
    }

    private static Direction singleMultifaceFace(BlockState state) {
        Direction selected = null;
        for (Direction direction : Direction.values()) {
            BooleanProperty property = MultifaceBlock.getFaceProperty(direction);
            if (property != null && state.hasProperty(property)
                    && Boolean.TRUE.equals(state.getValue(property))) {
                if (selected != null) return null;
                selected = direction;
            }
        }
        return selected;
    }

    private static Direction singleVineFace(BlockState state) {
        Direction selected = null;
        for (Direction direction : List.of(Direction.UP, Direction.NORTH, Direction.EAST,
                Direction.SOUTH, Direction.WEST)) {
            BooleanProperty property = VineBlock.PROPERTY_BY_DIRECTION.get(direction);
            if (property != null && state.hasProperty(property)
                    && Boolean.TRUE.equals(state.getValue(property))) {
                if (selected != null) return null;
                selected = direction;
            }
        }
        return selected;
    }

    public static List<BlockPos> footprint(BlockPos target, BlockState desired) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        Set<BlockPos> footprint = new java.util.LinkedHashSet<>();
        PolicyRow row = policyRowForState(desired);
        BlockPos root = multipartRoot(target, desired);
        if (row != null && row.executable() && implementedRow(row)) {
            if (isMultipartAdapter(row.placementAdapter())) {
                footprint.add(root);
                if ("adapter.bed.v2".equals(row.placementAdapter())) {
                    Direction facing = desired.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                            ? desired.getValue(BlockStateProperties.HORIZONTAL_FACING) : Direction.NORTH;
                    footprint.add(root.relative(facing));
                } else {
                    footprint.add(root.above());
                }
            } else {
                footprint.addAll(contractPositions(target, row.contract().producedFootprintCells()));
            }
        }
        if (footprint.isEmpty()) footprint.add(target.immutable());
        if (desired.getBlock() instanceof ChestBlock && desired.hasProperty(ChestBlock.TYPE)
                && desired.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            footprint.add(target.relative(ChestBlock.getConnectedDirection(desired)).immutable());
        }
        if (requiresSecondaryFootprint(desired)) {
            footprint.add(secondaryPosition(target, desired).immutable());
        } else if (isSecondaryState(desired)) {
            footprint.add(hostPosition(target, desired).immutable());
        }
        return List.copyOf(footprint);
    }

    /** Exact mutation set for one logical vanilla action, including neighbour-derived updates. */
    public static List<BlockPos> logicalMutationFootprint(BlockPos target, BlockState desired) {
        Set<BlockPos> positions = new java.util.LinkedHashSet<>();
        PolicyRow row = policyRowForState(desired);
        if (row != null && row.executable() && implementedRow(row)) {
            if (!isMultipartAdapter(row.placementAdapter())) {
                positions.addAll(contractPositions(target, row.contract().affectedFootprintCells()));
            }
        }
        positions.addAll(footprint(target, desired));
        if (desired.getBlock() instanceof FenceBlock
                || desired.getBlock() instanceof WallBlock
                || desired.getBlock() instanceof StairBlock
                || desired.getBlock() instanceof IronBarsBlock) {
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                positions.add(target.relative(direction).immutable());
            }
        }
        // WallBlock.topUpdate can recompute the block immediately below the host when the
        // vertical post/support changes.  It is an exact family mutation, not a generic halo cell.
        if (desired.getBlock() instanceof WallBlock) {
            positions.add(target.below().immutable());
        }
        PolicyRow fluidRow = policyRowForState(desired);
        if (fluidRow != null && fluidRow.executable() && isFluidSourceAdapter(fluidRow.placementAdapter())) {
            for (Direction direction : Direction.values()) {
                positions.add(target.relative(direction).immutable());
            }
        }
        return List.copyOf(positions);
    }

    /**
     * Exact conservative mutation set after the already-loaded live neighbour family is known.
     * Read-only halo cells are deliberately not returned here: they are never mutation authority.
     */
    /**
     * Exact live mutation closure with a caller-owned non-loading fence.  Wall top-update can
     * cascade down a contiguous column, so the bounded walk includes every already-loaded wall and
     * one terminating non-wall cell.  An unloaded continuation or the depth cap is unsafe.
     */
    public static List<BlockPos> liveMutationFootprint(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded) {
        return liveMutationFootprint(level, target, desired, loaded, false);
    }

    /** New builds retain every loaded/protected cell check without forecasting site suitability. */
    public static List<BlockPos> liveMutationFootprint(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded, boolean newBuild) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        Objects.requireNonNull(loaded, "loaded");
        Set<BlockPos> positions = baseLiveMutationFootprint(level, target, desired, loaded, newBuild);
        if (!(newBuild ? extendLoadedWallProtection(level, target, desired, loaded, positions)
                : extendWallMutationClosure(level, target, desired, loaded, positions))) {
            throw new IllegalStateException("wall_mutation_closure_unavailable");
        }
        return List.copyOf(positions);
    }

    /** Read/protection preflight for the exact closure; unlike the read halo it grants no writes. */
    public static boolean liveMutationClosureSafe(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded) {
        if (level == null || target == null || desired == null || loaded == null) return false;
        try {
            Set<BlockPos> positions = baseLiveMutationFootprint(level, target, desired, loaded);
            return extendWallMutationClosure(level, target, desired, loaded, positions);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Immutable native-removal stages, indexed by the count of ordered members already removed. */
    public record RemovalClosurePrestateProof(List<List<BlockState>> statesByPrefix) {
        public RemovalClosurePrestateProof {
            Objects.requireNonNull(statesByPrefix, "removal closure stages");
            ArrayList<List<BlockState>> immutable = new ArrayList<>(statesByPrefix.size());
            for (List<BlockState> stage : statesByPrefix) {
                immutable.add(List.copyOf(Objects.requireNonNull(stage, "removal closure stage")));
            }
            statesByPrefix = List.copyOf(immutable);
        }

        public List<BlockState> statesAtPrefix(int prefix) {
            if (prefix < 0 || prefix >= statesByPrefix.size()) {
                throw new IllegalArgumentException("removal closure prefix is out of bounds");
            }
            return statesByPrefix.get(prefix);
        }
    }

    private record RemovalShapeEvent(BlockPos position, BlockState state) {}

    /**
     * Replays the frozen dependent-before-support order without writing the world. Every native
     * updateShape transition must stay inside the closure. The only non-final intermediate retained
     * today is vanilla's exact snowy-dirt transition after its owned snow cover is removed.
     */
    public static RemovalClosurePrestateProof removalClosurePrestateProof(
            LevelAccessor level,
            SchematicPrestateClearPlan.RemovalClosure closure,
            Predicate<BlockPos> loaded) {
        if (level == null || closure == null || loaded == null) return null;
        try {
            List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
            if (members.isEmpty()
                    || members.size() > SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS
                    || !closure.footprint().containsAll(members.stream()
                    .map(SchematicPrestateClearPlan.RemovalMember::position).toList())) {
                return null;
            }

            Map<BlockPos, SchematicPrestateClearPlan.RemovalMember> byPosition = new HashMap<>();
            boolean compound = closure.compound();
            LevelAccessor staged = level;
            for (SchematicPrestateClearPlan.RemovalMember member : members) {
                BlockPos position = member.position();
                BlockState after = member.expectedAfterState();
                if (byPosition.put(position, member) != null
                        || !loaded.test(position)
                        || !after.equals(member.expectedState().getFluidState().createLegacyBlock())) {
                    return null;
                }
                if (compound) {
                    staged = removalPreviewLevel(staged, position, member.expectedState());
                }
            }

            if (!compound) {
                // A singleton has no closure-local shape cascade to replay. Its physical child is
                // still fenced by removalNeighborStatesUnchanged/liveMutationClosureSafe before
                // mutation and by the matching post-effect fence afterward. Keeping the frozen
                // two-stage proof independent of a synthetic LevelAccessor prevents harmless
                // vegetation clears from being rejected by compound-only preview behavior.
                SchematicPrestateClearPlan.RemovalMember member = members.get(0);
                return new RemovalClosurePrestateProof(List.of(
                        List.of(member.expectedState()),
                        List.of(member.expectedAfterState())));
            }

            ArrayList<List<BlockState>> stages = new ArrayList<>(members.size() + 1);
            stages.add(removalClosureSnapshot(staged, members));
            for (SchematicPrestateClearPlan.RemovalMember member : members) {
                BlockState current = staged.getBlockState(member.position());
                if (!current.equals(member.expectedAfterState())) {
                    if (!current.equals(member.expectedState())
                            && !ownedSnowyDirtIntermediate(member, member.position().above(),
                            Blocks.AIR.defaultBlockState(), current)) {
                        return null;
                    }
                    staged = applyRemovalShapeCascade(
                            staged, member, byPosition, loaded);
                    if (staged == null) return null;
                }
                stages.add(removalClosureSnapshot(staged, members));
            }
            List<BlockState> finalStage = stages.get(stages.size() - 1);
            for (int index = 0; index < members.size(); index++) {
                if (!finalStage.get(index).equals(members.get(index).expectedAfterState())) return null;
            }
            return new RemovalClosurePrestateProof(stages);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static List<BlockState> removalClosureSnapshot(
            LevelAccessor staged,
            List<SchematicPrestateClearPlan.RemovalMember> members) {
        ArrayList<BlockState> result = new ArrayList<>(members.size());
        for (SchematicPrestateClearPlan.RemovalMember member : members) {
            result.add(staged.getBlockState(member.position()));
        }
        return List.copyOf(result);
    }

    private static LevelAccessor applyRemovalShapeCascade(
            LevelAccessor staged,
            SchematicPrestateClearPlan.RemovalMember active,
            Map<BlockPos, SchematicPrestateClearPlan.RemovalMember> byPosition,
            Predicate<BlockPos> loaded) {
        BlockState replacement = active.expectedAfterState();
        staged = removalPreviewLevel(staged, active.position(), replacement);
        ArrayList<RemovalShapeEvent> queue = new ArrayList<>();
        queue.add(new RemovalShapeEvent(active.position(), replacement));
        int transitionCap = Math.multiplyExact(
                SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS, 2);
        for (int cursor = 0; cursor < queue.size(); cursor++) {
            if (queue.size() > transitionCap) return null;
            RemovalShapeEvent event = queue.get(cursor);
            for (Direction changedToNeighbor : List.of(
                    Direction.WEST, Direction.EAST, Direction.NORTH,
                    Direction.SOUTH, Direction.DOWN, Direction.UP)) {
                BlockPos neighbor = event.position().relative(changedToNeighbor).immutable();
                if (!loaded.test(neighbor)) return null;
                BlockState neighborState = staged.getBlockState(neighbor);
                if (neighborState == null) return null;
                BlockState updated = neighborState.updateShape(
                        changedToNeighbor.getOpposite(), event.state(),
                        staged, neighbor, event.position());
                if (updated == null) return null;
                if (neighborState.equals(updated)) continue;
                SchematicPrestateClearPlan.RemovalMember owned = byPosition.get(neighbor);
                if (owned == null || !authorizedRemovalClosureTransition(
                        owned, event.position(), event.state(), neighborState, updated)) {
                    return null;
                }
                staged = removalPreviewLevel(staged, neighbor, updated);
                queue.add(new RemovalShapeEvent(neighbor, updated));
            }
        }
        return staged;
    }

    private static boolean authorizedRemovalClosureTransition(
            SchematicPrestateClearPlan.RemovalMember member,
            BlockPos changedPosition,
            BlockState changedState,
            BlockState current,
            BlockState updated) {
        return updated.equals(member.expectedAfterState())
                || ownedSnowyDirtIntermediate(member, changedPosition, changedState, updated)
                && (current.equals(member.expectedState())
                || ownedSnowyDirtIntermediate(member, changedPosition, changedState, current));
    }

    private static boolean ownedSnowyDirtIntermediate(
            SchematicPrestateClearPlan.RemovalMember member,
            BlockPos changedPosition,
            BlockState changedState,
            BlockState candidate) {
        BlockState frozen = member.expectedState();
        return frozen.getBlock() instanceof SnowyDirtBlock
                && frozen.hasProperty(SnowyDirtBlock.SNOWY)
                && Boolean.TRUE.equals(frozen.getValue(SnowyDirtBlock.SNOWY))
                && member.position().above().equals(changedPosition)
                && !changedState.is(net.minecraft.tags.BlockTags.SNOW)
                && candidate.equals(frozen.setValue(SnowyDirtBlock.SNOWY, false));
    }

    /** Staged read-only proof for one frozen removal closure. */
    public static boolean removalClosureNeighborStatesUnchanged(
            LevelAccessor level,
            SchematicPrestateClearPlan.RemovalClosure closure,
            Predicate<BlockPos> loaded) {
        if (level == null || closure == null || loaded == null) return false;
        try {
            List<SchematicPrestateClearPlan.RemovalMember> members = closure.orderedMembers();
            if (members.isEmpty()
                    || members.size() > SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS
                    || !closure.footprint().containsAll(members.stream()
                    .map(SchematicPrestateClearPlan.RemovalMember::position).toList())) {
                return false;
            }
            if (!closure.compound()) {
                SchematicPrestateClearPlan.RemovalMember member = members.get(0);
                return level.getBlockState(member.position()).equals(member.expectedState())
                        && removalNeighborStatesUnchanged(level, member.position(), loaded);
            }

            Set<BlockPos> closurePositions = new HashSet<>();
            for (SchematicPrestateClearPlan.RemovalMember member : members) {
                BlockPos position = member.position();
                BlockState after = member.expectedAfterState();
                if (!closurePositions.add(position)
                        || !loaded.test(position)
                        || !level.getBlockState(position).equals(member.expectedState())
                        || !after.equals(member.expectedState().getFluidState().createLegacyBlock())) {
                    return false;
                }
            }
            return removalClosurePrestateProof(level, closure, loaded) != null;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Live pre-effect fence used by one physical child of an exact frozen closure. */
    public static boolean removalTaskNeighborStatesUnchanged(
            LevelAccessor level,
            BlockPos target,
            BlockState expected,
            SchematicPrestateClearPlan.RemovalClosure reviewedRemovalClosure,
            int memberIndex,
            Predicate<BlockPos> loaded) {
        if (level == null || target == null || expected == null || loaded == null) return false;
        if (reviewedRemovalClosure == null) {
            if (!loaded.test(target) || !level.getBlockState(target).equals(expected)) return false;
            return removalNeighborStatesUnchanged(level, target, loaded);
        }
        List<SchematicPrestateClearPlan.RemovalMember> members =
                reviewedRemovalClosure.orderedMembers();
        if (memberIndex < 0 || memberIndex >= members.size()
                || !members.get(memberIndex).position().equals(target)) return false;
        RemovalClosurePrestateProof proof = removalClosurePrestateProof(
                level, reviewedRemovalClosure, loaded);
        if (proof == null) return false;
        List<BlockState> stage = proof.statesAtPrefix(memberIndex);
        if (!expected.equals(stage.get(memberIndex))
                || expected.equals(members.get(memberIndex).expectedAfterState())) return false;
        for (int index = 0; index < members.size(); index++) {
            if (!loaded.test(members.get(index).position())
                    || !level.getBlockState(members.get(index).position()).equals(stage.get(index))) {
                return false;
            }
        }
        return true;
    }

    /** Live post-effect fence used when the child reconciles a completed removal. */
    public static boolean removalTaskAfterEffectNeighborStatesUnchanged(
            LevelAccessor level,
            BlockPos target,
            BlockState expected,
            SchematicPrestateClearPlan.RemovalClosure reviewedRemovalClosure,
            int memberIndex,
            Predicate<BlockPos> loaded) {
        if (level == null || target == null || expected == null || loaded == null) return false;
        if (reviewedRemovalClosure != null) {
            List<SchematicPrestateClearPlan.RemovalMember> members =
                    reviewedRemovalClosure.orderedMembers();
            if (memberIndex < 0 || memberIndex >= members.size()
                    || !members.get(memberIndex).position().equals(target)) return false;
            RemovalClosurePrestateProof proof = removalClosurePrestateProof(
                    level, reviewedRemovalClosure, loaded);
            if (proof == null) return false;
            List<BlockState> stage = proof.statesAtPrefix(memberIndex + 1);
            for (int index = 0; index < members.size(); index++) {
                if (!loaded.test(members.get(index).position())
                        || !level.getBlockState(members.get(index).position()).equals(stage.get(index))) {
                    return false;
                }
            }
            return true;
        }
        BlockState live = level.getBlockState(target);
        if (live.equals(expected)) {
            return removalTaskNeighborStatesUnchanged(
                    level, target, expected, null, -1, loaded);
        }
        BlockState after = level.getFluidState(target).createLegacyBlock();
        return live.equals(after) && removalNeighborStatesUnchanged(level, target, loaded);
    }

    /**
     * Read-only exact-state proof for removing one temporary support after a final placement.
     * Both the dependent final state and the support's fluid replacement are overlaid without a
     * world write; native survival and update-shape behavior must retain the desired state exactly.
     */
    public static boolean finalStateSurvivesSupportRemoval(
            LevelAccessor level,
            BlockPos dependent,
            BlockState desired,
            BlockPos support,
            Predicate<BlockPos> loaded) {
        if (level == null || dependent == null || desired == null || support == null || loaded == null
                || desired.isAir() || dependent.equals(support)
                || !loaded.test(dependent) || !loaded.test(support)) return false;
        Direction supportDirection = null;
        for (Direction direction : Direction.values()) {
            if (dependent.relative(direction).equals(support)) {
                supportDirection = direction;
                break;
            }
        }
        if (supportDirection == null) return false;
        try {
            BlockState replacement = level.getFluidState(support).createLegacyBlock();
            LevelAccessor supportRemoved = removalPreviewLevel(level, support, replacement);
            LevelAccessor finalView = removalPreviewLevel(supportRemoved, dependent, desired);
            BlockState updated = desired.updateShape(
                    supportDirection, replacement, finalView, dependent, support);
            return desired.canSurvive(finalView, dependent) && desired.equals(updated);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Read-only preflight for removing one target with vanilla's fluid replacement.  Level
     * removal notifies all six neighbors; a neighbor's updateShape result is an additional world
     * mutation even when it is not one of the reviewed live-family positions.  The target overlay
     * exists only for updateShape implementations (such as wall torches) that query the live
     * support position instead of trusting the supplied neighbor state; it performs no world write.
     */
    public static boolean removalNeighborStatesUnchanged(
            LevelAccessor level, BlockPos target, Predicate<BlockPos> loaded) {
        if (level == null || target == null || loaded == null) return false;
        try {
            BlockState replacement = level.getFluidState(target).createLegacyBlock();
            LevelAccessor removalView = removalPreviewLevel(level, target, replacement);
            for (Direction targetToNeighbor : Direction.values()) {
                BlockPos neighborPos = target.relative(targetToNeighbor).immutable();
                if (!loaded.test(neighborPos)) return false;
                BlockState neighborState = level.getBlockState(neighborPos);
                if (neighborState == null) return false;
                BlockState updated = neighborState.updateShape(
                        targetToNeighbor.getOpposite(), replacement, removalView, neighborPos, target);
                if (updated == null || !neighborState.equals(updated)) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Read-only LevelAccessor view in which only the removed target has its post-removal state. */
    static LevelAccessor removalPreviewLevel(
            LevelAccessor level, BlockPos target, BlockState replacement) {
        return (LevelAccessor) Proxy.newProxyInstance(
                LevelAccessor.class.getClassLoader(), new Class<?>[] {LevelAccessor.class},
                (proxy, method, args) -> {
                    if ("getBlockState".equals(method.getName()) && args != null
                            && args.length == 1 && target.equals(args[0])) {
                        return replacement;
                    }
                    if ("getFluidState".equals(method.getName()) && args != null
                            && args.length == 1 && target.equals(args[0])) {
                        return replacement.getFluidState();
                    }
                    if (!"getBlockState".equals(method.getName())
                            && !"getFluidState".equals(method.getName())) {
                        throw new UnsupportedOperationException(
                                "removal preview only permits block/fluid state reads");
                    }
                    try {
                        return method.invoke(level, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    /** Pure cap seam used by closure fixtures; a wall cell at the cap cannot continue downward. */
    static boolean wallClosureStepSafe(int depth, boolean terminatingCellLoaded, boolean wallContinues) {
        return depth >= 0 && terminatingCellLoaded
                && (!wallContinues || depth < MAX_WALL_VERTICAL_CLOSURE);
    }

    private static Set<BlockPos> baseLiveMutationFootprint(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded) {
        return baseLiveMutationFootprint(level, target, desired, loaded, false);
    }

    private static Set<BlockPos> baseLiveMutationFootprint(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded, boolean newBuild) {
        PolicyRow row = policyRowForState(desired);
        if (!newBuild && row != null && row.executable() && isFluidSourceAdapter(row.placementAdapter())
                && !fluidContainmentSafe(level, target, desired, loaded)) {
            throw new IllegalStateException("fluid_containment_unavailable");
        }
        Set<BlockPos> positions = new java.util.LinkedHashSet<>(logicalMutationFootprint(target, desired));
        for (BlockPos host : footprint(target, desired)) {
            for (Direction direction : Direction.values()) {
                BlockPos neighbour = host.relative(direction).immutable();
                if (!loaded.test(neighbour)) throw new IllegalStateException("live_mutation_halo_unloaded");
                if (isNeighbourDerivedMutationFamily(level.getBlockState(neighbour))) {
                    positions.add(neighbour);
                }
            }
        }
        return positions;
    }

    private static boolean extendLoadedWallProtection(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded,
            Set<BlockPos> positions) {
        Set<BlockPos> explicit = new java.util.LinkedHashSet<>(footprint(target, desired));
        for (BlockPos root : List.copyOf(positions)) {
            if (!loaded.test(root)) return false;
            if (!(explicit.contains(root) && desired.getBlock() instanceof WallBlock)
                    && !isWallState(level, root, loaded)) continue;
            for (BlockPos cursor = root.below(); cursor.getY() >= level.getMinBuildHeight(); cursor = cursor.below()) {
                if (!loaded.test(cursor)) return false;
                if (!(level.getBlockState(cursor).getBlock() instanceof WallBlock)) break;
                positions.add(cursor.immutable());
            }
        }
        return true;
    }

    private static boolean extendWallMutationClosure(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded,
            Set<BlockPos> positions) {
        Set<BlockPos> roots = new java.util.LinkedHashSet<>(positions);
        Set<BlockPos> explicit = new java.util.LinkedHashSet<>(footprint(target, desired));
        for (BlockPos root : roots) {
            if (!loaded.test(root)) return false;
            boolean desiredWall = explicit.contains(root) && desired.getBlock() instanceof WallBlock;
            if (!desiredWall && !isWallState(level, root, loaded)) continue;
            BlockPos cursor = root.below().immutable();
            for (int depth = 0; depth <= MAX_WALL_VERTICAL_CLOSURE; depth++) {
                if (!loaded.test(cursor)) return false;
                BlockState state = level.getBlockState(cursor);
                boolean wallContinues = state.getBlock() instanceof WallBlock;
                if (!wallClosureStepSafe(depth, true, wallContinues)) return false;
                // This root is complete, but other roots may still start an independent wall
                // column.  Returning here used to skip those roots and silently under-claim the
                // mutation/protection closure.  Only terminate this root's downward walk.
                if (!wallContinues) break;
                positions.add(cursor);
                if (depth == MAX_WALL_VERTICAL_CLOSURE) return false;
                cursor = cursor.below().immutable();
            }
        }
        return true;
    }

    private static boolean isWallState(Level level, BlockPos position, Predicate<BlockPos> loaded) {
        return loaded.test(position) && level.getBlockState(position).getBlock() instanceof WallBlock;
    }

    /** Live-family veto with an explicit caller-owned non-loading fence for every read. */
    public static boolean livePropagationSafe(
            Level level, Iterable<BlockPos> readHalo, Predicate<BlockPos> loaded) {
        if (level == null || readHalo == null) return false;
        try {
            for (BlockPos position : readHalo) {
                if (loaded == null || !loaded.test(position)) return false;
                if (isUnboundedLivePropagation(level.getBlockState(position))) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Fences vibration listeners before a host/container action can emit a game event. The
     * listener radius is deliberately larger than the state-preview halo: ordinary sensors listen
     * at eight blocks and calibrated sensors at sixteen. Every cell in the bounded listener shell
     * must already be loaded for the read-only listener proof, while only the action target must be
     * protection-writable. A listener itself is denied because its scheduled activation is not part
     * of the placement receipt's exact mutation closure.
     */
    public static boolean listenerFenceSafe(
            Level level, BlockPos target, Predicate<BlockPos> loaded, Predicate<BlockPos> writable) {
        if (level == null || target == null || loaded == null || writable == null) return false;
        try {
            if (!loaded.test(target) || !writable.test(target)) return false;
            for (int x = -MAX_VIBRATION_LISTENER_RADIUS;
                    x <= MAX_VIBRATION_LISTENER_RADIUS; x++) {
                for (int y = -MAX_VIBRATION_LISTENER_RADIUS;
                        y <= MAX_VIBRATION_LISTENER_RADIUS; y++) {
                    for (int z = -MAX_VIBRATION_LISTENER_RADIUS;
                            z <= MAX_VIBRATION_LISTENER_RADIUS; z++) {
                        if (!listenerOffsetInRange(x, y, z)) continue;
                        BlockPos position = target.offset(x, y, z).immutable();
                        if (!loaded.test(position)) return false;
                        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] The first listener-backed position is decisive.
                        if (isListenerBackedState(level.getBlockState(position))) {
                            debugAuthorityReject(true, "listener_backed_state", position);
                            return false;
                        }
                        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
                    }
                }
            }
            return true;
        } catch (RuntimeException unavailable) {
            debugAuthorityException(unavailable); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return false;
        }
    }

    /** Pure boundary fixture for the same squared-Euclidean listener shell contract. */
    static boolean listenerFencePredicate(
            int x, int y, int z, boolean loaded, boolean writable, boolean listenerBacked) {
        return listenerOffsetInRange(x, y, z) && loaded && writable && !listenerBacked;
    }

    private static boolean listenerOffsetInRange(int x, int y, int z) {
        int radiusSquared = MAX_VIBRATION_LISTENER_RADIUS * MAX_VIBRATION_LISTENER_RADIUS;
        return x * x + y * y + z * z <= radiusSquared;
    }

    private static boolean isListenerBackedState(BlockState state) {
        return state != null && state.getBlock() instanceof SculkSensorBlock;
    }

    /** Pure fixture seam for the exact live-family filter. */
    public static boolean isNeighbourDerivedMutationFamily(BlockState state) {
        if (state == null) return false;
        return state.getBlock() instanceof FenceBlock
                || state.getBlock() instanceof WallBlock
                || state.getBlock() instanceof StairBlock
                || state.getBlock() instanceof IronBarsBlock;
    }

    /** Pure fixture seam for the fail-closed live propagation veto. */
    public static boolean isUnboundedLivePropagation(BlockState state) {
        if (state == null || state.isAir()) return false;
        return (state.hasProperty(BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.WATERLOGGED)))
                || isUnboundedPlacementPropagation(state);
    }

    /** Waterlogging is a reviewed placement transition, but remains unsafe to clear generically. */
    public static boolean isUnboundedPlacementPropagation(BlockState state) {
        if (state == null || state.isAir()) return false;
        if (state.getBlock() instanceof RedStoneWireBlock
                || state.getBlock() instanceof BaseRailBlock
                || state.getBlock() instanceof ScaffoldingBlock
                || state.getBlock() instanceof FallingBlock
                || state.getBlock() instanceof LeavesBlock
                || state.getBlock() instanceof PointedDripstoneBlock
                || state.getBlock() instanceof LiquidBlock) {
            return true;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id != null && UNBOUNDED_LIVE_PROPAGATION_IDS.contains(id.toString());
    }

    /**
     * Bounded non-loading read set for the vanilla placement-state pipeline.  In addition to the
     * adapter's explicit reads, vanilla setBlock/removeBlock notification recomputes every direct
     * neighbour of every mutated footprint cell.  Callers must fence this complete set before
     * invoking updatePlacementContext/getPlacementState, useOn, or a break.
     */
    public static List<BlockPos> previewReadHalo(BlockPos target, BlockState desired, BlockPos clickedPos) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        Objects.requireNonNull(clickedPos, "clickedPos");
        Set<BlockPos> positions = new java.util.LinkedHashSet<>();
        PolicyRow row = policyRowForState(desired);
        boolean typedExecutable = row != null && row.executable() && implementedRow(row);
        if (typedExecutable) {
            for (VanillaPlacementPolicy.Offset offset : row.contract().previewReadHalo()) {
                positions.add(target.offset(offset.x(), offset.y(), offset.z()).immutable());
            }
        } else {
            positions.add(target.immutable());
        }
        positions.add(clickedPos.immutable());
        Set<BlockPos> footprint = new java.util.LinkedHashSet<>(footprint(target, desired));
        // Level.setBlock/removeBlock can synchronously inspect all six adjacent states. A live
        // neighbour can itself rewrite its connections, so the read-only fence covers the bounded
        // Manhattan-radius-two closure of every explicit footprint cell. This set is never a write
        // lease; callers derive exact mutation/protection cells separately from live families.
        if (!typedExecutable) {
            for (BlockPos footprintPosition : footprint) {
                positions.add(footprintPosition.immutable());
                for (Direction first : Direction.values()) {
                    BlockPos neighbour = footprintPosition.relative(first).immutable();
                    positions.add(neighbour);
                    for (Direction second : Direction.values()) {
                        positions.add(neighbour.relative(second).immutable());
                    }
                }
            }
        } else {
            // The typed halo is the reviewed read authority.  Include the actual clicked/produced
            // cells and direct notification neighbours, but do not turn this read fence into a
            // generic mutation lease.
            for (BlockPos footprintPosition : footprint) {
                positions.add(footprintPosition.immutable());
                for (Direction direction : Direction.values()) {
                    positions.add(footprintPosition.relative(direction).immutable());
                }
            }
        }
        for (Direction direction : Direction.values()) {
            positions.add(clickedPos.relative(direction).immutable());
        }
        return List.copyOf(positions);
    }

    private static boolean hasLoadedPreviewHalo(
            Level level, BlockPos target, BlockState desired, BlockPos clickedPos) {
        for (BlockPos position : previewReadHalo(target, desired, clickedPos)) {
            if (debugAuthorityReject(!ChunkReadiness.isReady(level, position), "preview_halo_unloaded", position)) return false; // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
        }
        return true;
    }

    public static boolean requiresSecondaryFootprint(BlockState desired) {
        if (desired == null) return false;
        if (desired.getBlock() instanceof DoublePlantBlock) {
            return !desired.hasProperty(DoublePlantBlock.HALF)
                    || desired.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER;
        }
        if (desired.getBlock() instanceof DoorBlock) {
            return !desired.hasProperty(DoorBlock.HALF)
                    || desired.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER;
        }
        return desired.getBlock() instanceof BedBlock && desired.hasProperty(BedBlock.PART)
                && desired.getValue(BedBlock.PART) == BedPart.FOOT;
    }

    public static boolean isSecondaryState(BlockState state) {
        if (state == null) return false;
        if (state.getBlock() instanceof DoublePlantBlock) {
            return state.hasProperty(DoublePlantBlock.HALF)
                    && state.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.UPPER;
        }
        if (state.getBlock() instanceof DoorBlock) {
            return state.hasProperty(DoorBlock.HALF)
                    && state.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER;
        }
        return state.getBlock() instanceof BedBlock && state.hasProperty(BedBlock.PART)
                && state.getValue(BedBlock.PART) == BedPart.HEAD;
    }

    public static BlockPos secondaryPosition(BlockPos target, BlockState host) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(host, "host");
        if (host.getBlock() instanceof BedBlock) {
            return target.relative(BedBlock.getConnectedDirection(host));
        }
        return target.above();
    }

    public static BlockPos hostPosition(BlockPos target, BlockState secondary) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(secondary, "secondary");
        if (secondary.getBlock() instanceof BedBlock) {
            return target.relative(BedBlock.getConnectedDirection(secondary));
        }
        return target.below();
    }

    /** Canonical lower/foot coordinate for a desired two-cell state. */
    private static BlockPos multipartRoot(BlockPos target, BlockState state) {
        PolicyRow row = policyRowForState(state);
        if (row == null || !isMultipartAdapter(row.placementAdapter()) || !isSecondaryState(state)) {
            return target.immutable();
        }
        if ("adapter.bed.v2".equals(row.placementAdapter())) {
            return hostPosition(target, state).immutable();
        }
        return target.below().immutable();
    }

    private static boolean multipartPredictionMatches(BlockState desired, BlockState predicted) {
        PolicyRow row = policyRowForState(desired);
        if (row == null || !isMultipartAdapter(row.placementAdapter()) || predicted == null
                || predicted.getBlock() != desired.getBlock()) return false;
        if (!isSecondaryState(desired)) return false;
        if ("adapter.bed.v2".equals(row.placementAdapter())
                && desired.hasProperty(BedBlock.PART) && predicted.hasProperty(BedBlock.PART)) {
            return desired.setValue(BedBlock.PART, BedPart.FOOT).equals(predicted);
        }
        if (desired.hasProperty(DoublePlantBlock.HALF)
                && predicted.hasProperty(DoublePlantBlock.HALF)) {
            return desired.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER).equals(predicted);
        }
        if (desired.hasProperty(DoorBlock.HALF) && predicted.hasProperty(DoorBlock.HALF)) {
            return desired.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER).equals(predicted);
        }
        return false;
    }

    public static boolean footprintExact(Level level, BlockPos target, BlockState desired) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(desired, "desired");
        for (BlockPos position : footprint(target, desired)) {
            if (!ChunkReadiness.isReady(level, position)) return false;
        }
        BlockPos root = multipartRoot(target, desired);
        if (isMultipartState(desired)) {
            BlockState expectedRoot = isSecondaryState(desired) ? lowerOrFoot(desired) : desired;
            if (!expectedRoot.equals(level.getBlockState(root))) return false;
            BlockPos mate = matePosition(root, expectedRoot);
            return mate != null && ChunkReadiness.isReady(level, mate)
                    && upperOrHead(expectedRoot).equals(level.getBlockState(mate));
        }
        if (!desired.equals(level.getBlockState(target))) return false;
        if (desired.getBlock() instanceof ChestBlock && desired.hasProperty(ChestBlock.TYPE)
                && desired.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos mate = target.relative(ChestBlock.getConnectedDirection(desired));
            if (!ChunkReadiness.isReady(level, mate)) return false;
            BlockState expectedMate = pairedState(desired);
            return expectedMate != null && expectedMate.equals(level.getBlockState(mate));
        }
        if (!requiresSecondaryFootprint(desired)) return true;
        BlockState secondary;
        if (desired.getBlock() instanceof BedBlock && desired.hasProperty(BedBlock.PART)) {
            secondary = desired.setValue(BedBlock.PART, BedPart.HEAD);
        } else {
            secondary = desired;
        }
        if (desired.getBlock() instanceof DoublePlantBlock && desired.hasProperty(DoublePlantBlock.HALF)) {
            secondary = desired.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        } else if (desired.getBlock() instanceof DoorBlock && desired.hasProperty(DoorBlock.HALF)) {
            secondary = desired.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        }
        return secondary.equals(level.getBlockState(secondaryPosition(target, desired)));
    }

    /**
     * Pre-side-effect fence for the reviewed multi-cell and pot receipts.  A foreign mate/content,
     * unloaded cell, or protected mutation cell is terminal; retries never select a second root.
     */
    public static boolean placementFootprintSafe(
            Level level, BlockPos target, BlockState desired,
            Predicate<BlockPos> loaded, Predicate<BlockPos> writable) {
        return placementFootprintSafe(level, target, desired, loaded, writable, null);
    }

    private static boolean placementFootprintSafe(
            Level level, BlockPos target, BlockState desired,
            Predicate<BlockPos> loaded, Predicate<BlockPos> writable,
            CompoundCauldronStep compoundStep) {
        if (level == null || target == null || desired == null || loaded == null || writable == null) {
            return false;
        }
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || (!isMultipartAdapter(row.placementAdapter()) && !isPottedAdapter(row.placementAdapter())
                && !isFluidSourceAdapter(row.placementAdapter())
                && !isCauldronAdapter(row.placementAdapter())
                && !isWaterSurfacePlantAdapter(row.placementAdapter())
                && !isWaterloggedCoralAdapter(row.placementAdapter()))) {
            return false;
        }
        try {
            List<BlockPos> cells = footprint(target, desired);
            for (BlockPos cell : cells) {
                if (!loaded.test(cell) || !writable.test(cell)) return false;
            }
            boolean hostOrFluid = isPottedAdapter(row.placementAdapter())
                    || isCauldronAdapter(row.placementAdapter())
                    || isFluidSourceAdapter(row.placementAdapter());
            if (hostOrFluid) {
                if (!hasLoadedPreviewHalo(level, target, desired, target)
                        || !listenerFenceSafe(level, target, loaded, writable)
                        || !livePropagationSafe(level, previewReadHalo(target, desired, target), loaded)
                        || !liveMutationClosureSafe(level, target, desired, loaded)) return false;
                for (BlockPos position : liveMutationFootprint(level, target, desired, loaded)) {
                    if (!loaded.test(position) || !writable.test(position)) return false;
                }
            }
            if (isWaterSurfacePlantAdapter(row.placementAdapter())
                    || isWaterloggedCoralAdapter(row.placementAdapter())) {
                return waterPlacementSafe(level, target, desired, loaded, writable);
            }
            if (isCauldronAdapter(row.placementAdapter())) {
                BlockState observed = level.getBlockState(target);
                if (compoundStep != null) {
                    return compoundCauldronStepSafe(observed, compoundStep);
                }
                return observed != null && cauldronActionPlan(desired, observed).isPresent();
            }
            if (isFluidSourceAdapter(row.placementAdapter())) {
                for (BlockPos cell : logicalMutationFootprint(target, desired)) {
                    if (!loaded.test(cell) || !writable.test(cell)) return false;
                }
                return fluidContainmentSafe(level, target, desired, loaded);
            }
            if (isPottedAdapter(row.placementAdapter())) {
                BlockState host = level.getBlockState(target);
                return host.getBlock() instanceof FlowerPotBlock pot && pot.getPotted() == Blocks.AIR;
            }
            BlockPos root = multipartRoot(target, desired);
            BlockState expectedRoot = lowerOrFoot(desired);
            BlockState expectedMate = upperOrHead(expectedRoot);
            BlockState observedRoot = level.getBlockState(root);
            BlockState observedMate = level.getBlockState(matePosition(root, expectedRoot));
            boolean rootOpen = observedRoot.isAir() || observedRoot.equals(expectedRoot);
            boolean mateOpen = observedMate.isAir() || observedMate.equals(expectedMate);
            return rootOpen && mateOpen;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Exact next-action gate used by compound plans instead of a final-state shortcut. */
    static boolean compoundCauldronStepSafe(
            BlockState observed, CompoundCauldronStep step) {
        if (observed == null || step == null || !observed.equals(step.observedState())
                || observed.equals(step.resultingState())) return false;
        if (step.kind() == CompoundStepKind.HOST_PLACEMENT) {
            return observed.isAir() && step.resultingState().getBlock() == Blocks.CAULDRON
                    && step.inputItem() == Items.CAULDRON;
        }
        Optional<CauldronActionPlan> next = cauldronActionPlan(
                step.resultingState(), observed);
        Optional<ActionTransfer> transfer = step.hostTransfer();
        return next.isPresent() && transfer.isPresent()
                && next.get().observedState().equals(step.observedState())
                && next.get().resultingState().equals(step.resultingState())
                && next.get().transfer().equals(transfer.get());
    }

    /**
     * Exact source-water plant/coral fence.  The target must already contain a full water source,
     * its sturdy support and all six neighbours must be loaded, and the shell must be solid so the
     * scheduled water tick cannot escape into an unbounded flow.  Only the target is writable.
     */
    public static boolean waterPlacementSafe(
            Level level, BlockPos target, BlockState desired,
            Predicate<BlockPos> loaded, Predicate<BlockPos> writable) {
        if (level == null || target == null || desired == null || loaded == null || writable == null) {
            return false;
        }
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || (!isWaterSurfacePlantAdapter(row.placementAdapter())
                && !isWaterloggedCoralAdapter(row.placementAdapter()))) return false;
        if ((isWaterSurfacePlantAdapter(row.placementAdapter())
                && !waterSurfacePlantState(desired, row.placementAdapter()))
                || (isWaterloggedCoralAdapter(row.placementAdapter())
                && !waterloggedCoralState(desired))) return false;
        try {
            if (!loaded.test(target) || !writable.test(target) || !loaded.test(target.below())) return false;
            FluidState source = level.getFluidState(target);
            if (!source.is(FluidTags.WATER) || source.getAmount() != 8) return false;
            BlockState support = level.getBlockState(target.below());
            if (support == null || !support.isFaceSturdy(level, target.below(), Direction.UP)
                    || !desired.canSurvive(level, target)) return false;
            BlockState observed = level.getBlockState(target);
            // A dry waterloggable block is not a source-water placement target.  Its
            // LiquidBlockContainer interaction is a separate, explicitly reviewed
            // waterlogging recipe; BucketItem.emptyContents must not be laundered into
            // this contained source path.
            if (observed == null || observed.getBlock() instanceof LiquidBlockContainer
                    || (!observed.isAir()
                    && !observed.getFluidState().is(FluidTags.WATER)
                    && !observed.canBeReplaced(Fluids.WATER))) return false;
            for (Direction direction : Direction.values()) {
                BlockPos neighbour = target.relative(direction).immutable();
                if (!loaded.test(neighbour)) return false;
                BlockState state = level.getBlockState(neighbour);
                if (!fluidShellCellSafe(level, neighbour, state, direction)) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * A contained bucket action may be executed only in a sealed six-neighbour shell.  This fence
     * is intentionally stricter than BucketItem.emptyContents, whose vanilla implementation may
     * recurse into the adjacent cell and create an unbounded flow receipt.
     */
    public static boolean fluidContainmentSafe(
            Level level, BlockPos target, BlockState desired, Predicate<BlockPos> loaded) {
        if (level == null || target == null || desired == null || loaded == null) return false;
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)
                || !isFluidSourceAdapter(row.placementAdapter())
                || !fluidSourceState(desired, row.placementAdapter())) return false;
        try {
            if (!loaded.test(target)) return false;
            BlockState observed = level.getBlockState(target);
            Fluid content = fluidContent(desired);
            // SolidBucketItem (powder snow) has a stricter 1.20.1 implementation than
            // BucketItem.emptyContents: it succeeds only when the target is literally empty,
            // never on a merely replaceable block.  Keep this typed handoff from claiming a
            // replaceable-target success that vanilla will reject.
            if (desired.getBlock() == Blocks.POWDER_SNOW && !observed.isAir()) {
                return false;
            } else if (content != null) {
                if (observed.getBlock() instanceof LiquidBlockContainer
                        || (!observed.isAir() && !observed.canBeReplaced(content))) return false;
            } else if (!observed.isAir() && !observed.canBeReplaced()) {
                return false;
            }
            for (Direction direction : Direction.values()) {
                BlockPos neighbour = target.relative(direction).immutable();
                if (!loaded.test(neighbour)) return false;
                BlockState state = level.getBlockState(neighbour);
                if (!fluidShellCellSafe(level, neighbour, state, direction)) return false;
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Conservative shell equivalent of FlowingFluid's private canHoldFluid/isSolidFace checks.
     * The shell is a protection lease, so LiquidBlockContainer and non-motion-blocking cells are
     * denied even when a particular vanilla block happens to report replaceable for this fluid.
     */
    static boolean fluidShellCellSafe(
            Level level, BlockPos position, BlockState state, Direction flowFace) {
        if (level == null || position == null || state == null || flowFace == null
                || state.getBlock() instanceof LiquidBlockContainer
                || !state.getFluidState().isEmpty()
                || !state.blocksMotion()
                || !state.isSolidRender(level, position)
                || !state.isFaceSturdy(level, position, flowFace)) {
            return false;
        }
        return true;
    }

    /** Pure boundary fixture for the same shell contract without constructing a Level. */
    static boolean fluidShellPredicate(
            boolean liquidContainer, boolean hasFluid, boolean blocksMotion,
            boolean solidRender, boolean faceSturdy) {
        return !liquidContainer && !hasFluid && blocksMotion && solidRender && faceSturdy;
    }

    /** Pure source-target boundary: liquid containers require a distinct reviewed waterlogging path. */
    static boolean fluidSourceTargetPredicate(boolean liquidContainer, boolean replaceable) {
        return !liquidContainer && replaceable;
    }

    private static boolean isMultipartState(BlockState state) {
        PolicyRow row = policyRowForState(state);
        return row != null && isMultipartAdapter(row.placementAdapter());
    }

    /** Exact direct writes for one concrete native placement; no neighbor-state forecasting. */
    static Map<BlockPos, BlockState> constructionResultStates(BlockPos target, BlockState desired) {
        if (isMultipartState(desired)) {
            BlockPos root = multipartRoot(target, desired);
            BlockState lower = lowerOrFoot(desired);
            return Map.of(root, lower, matePosition(root, lower), upperOrHead(lower));
        }
        BlockState paired = pairedState(desired);
        if (isChestPair(desired) && paired != null) {
            return Map.of(target, desired,
                    target.relative(ChestBlock.getConnectedDirection(desired)), paired);
        }
        return Map.of(target, desired);
    }

    private static BlockState lowerOrFoot(BlockState state) {
        if (state.getBlock() instanceof BedBlock && state.hasProperty(BedBlock.PART)) {
            return state.setValue(BedBlock.PART, BedPart.FOOT);
        }
        if (state.getBlock() instanceof DoorBlock && state.hasProperty(DoorBlock.HALF)) {
            return state.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
        }
        if (state.getBlock() instanceof DoublePlantBlock && state.hasProperty(DoublePlantBlock.HALF)) {
            return state.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
        }
        return state;
    }

    private static BlockState upperOrHead(BlockState state) {
        if (state.getBlock() instanceof BedBlock && state.hasProperty(BedBlock.PART)) {
            return state.setValue(BedBlock.PART, BedPart.HEAD);
        }
        if (state.getBlock() instanceof DoorBlock && state.hasProperty(DoorBlock.HALF)) {
            return state.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        }
        if (state.getBlock() instanceof DoublePlantBlock && state.hasProperty(DoublePlantBlock.HALF)) {
            return state.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        }
        return state;
    }

    private static BlockPos matePosition(BlockPos root, BlockState lowerOrFoot) {
        if (lowerOrFoot.getBlock() instanceof BedBlock
                && lowerOrFoot.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            return root.relative(lowerOrFoot.getValue(BlockStateProperties.HORIZONTAL_FACING)).immutable();
        }
        return root.above().immutable();
    }

    public static BlockState pairedState(BlockState chestState) {
        if (chestState == null || !(chestState.getBlock() instanceof ChestBlock)
                || !chestState.hasProperty(ChestBlock.TYPE)) return null;
        ChestType type = chestState.getValue(ChestBlock.TYPE);
        return type == ChestType.LEFT
                ? chestState.setValue(ChestBlock.TYPE, ChestType.RIGHT)
                : type == ChestType.RIGHT
                ? chestState.setValue(ChestBlock.TYPE, ChestType.LEFT) : null;
    }

    /** State transform used by the canonical four-cardinal orientation fixture. */
    public static BlockState rotate(BlockState state, net.minecraft.world.level.block.Rotation rotation) {
        return Objects.requireNonNull(state, "state").rotate(Objects.requireNonNull(rotation, "rotation"));
    }

    public static BlockHitResult hit(BlockPos support, Direction face) {
        Objects.requireNonNull(support, "support");
        Objects.requireNonNull(face, "face");
        return new BlockHitResult(hitLocation(support, face, 0.0D), face, support, false);
    }

    public static BlockHitResult hit(BlockPos clickedPos, Direction face, Vec3 hitLocation) {
        return new BlockHitResult(Objects.requireNonNull(hitLocation, "hitLocation"),
                Objects.requireNonNull(face, "face"), Objects.requireNonNull(clickedPos, "clickedPos"),
                false);
    }

    private static List<Candidate> candidates(
            BlockPos target, BlockState desired, BlockState observed, Family family) {
        List<Candidate> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (family == Family.POTTED) {
            addCandidates(candidates, seen, target, desired, true, false, false);
            return candidates;
        }
        if (family == Family.CAULDRON) {
            addCandidates(candidates, seen, target, desired, true, false, false);
            return candidates;
        }
        if (family == Family.FLUID) {
            addCandidate(candidates, seen, target.below(), Direction.UP,
                    hitLocation(target.below(), Direction.UP, 0.0D), false);
            for (Direction direction : List.of(Direction.NORTH, Direction.EAST,
                    Direction.SOUTH, Direction.WEST)) {
                BlockPos clicked = target.relative(direction);
                addCandidate(candidates, seen, clicked, direction.getOpposite(),
                        hitLocation(clicked, direction.getOpposite(), 0.0D), false);
            }
            return candidates;
        }
        boolean upper = hasEnum(desired, "half", Half.TOP)
                || hasEnum(desired, "type", SlabType.TOP)
                || Boolean.TRUE.equals(booleanProperty(desired, "hanging"));
        boolean hanging = Boolean.TRUE.equals(booleanProperty(desired, "hanging"))
                || desired.getBlock() instanceof HangingRootsBlock;
        boolean attached = family == Family.ATTACHED || family == Family.PLANT
                && (desired.getBlock() instanceof VineBlock || desired.getBlock() instanceof HangingRootsBlock);

        // A pre-existing replaceable/progress state must be clicked directly.  This is what turns
        // a missing secondary slab/chest action into one exact use instead of another full unit.
        if (observed != null && !observed.isAir() && validProgress(desired, observed)) {
            addCandidates(candidates, seen, target, desired, true, upper, false);
        }

        if (hanging) {
            addCandidate(candidates, seen, target.above(), Direction.DOWN,
                    hitLocation(target.above(), Direction.DOWN, 0.0D), false);
        }
        if (upper) {
            // A top slab is created by the ordinary underside hit on the block above.
            addCandidate(candidates, seen, target.above(), Direction.DOWN,
                    hitLocation(target.above(), Direction.DOWN, 0.0D), false);
        }
        if (!hanging) {
            addCandidate(candidates, seen, target.below(), Direction.UP,
                    hitLocation(target.below(), Direction.UP, 0.0D), false);
        }

        // Side attachments and upper halves need an explicit side hit; target.below()/UP cannot
        // express those states.  The vertical offsets are inside the clicked block and remain
        // deterministic across all four cardinal directions.
        List<Direction> horizontals = List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST);
        for (Direction direction : horizontals) {
            BlockPos clicked = target.relative(direction);
            Direction face = direction.getOpposite();
            double vertical = upper ? 0.24D : -0.24D;
            addCandidate(candidates, seen, clicked, face, hitLocation(clicked, face, vertical), false);
        }
        if (attached || family == Family.DIRECTIONAL || family == Family.CHEST_PAIR) {
            addCandidates(candidates, seen, target, desired, false, upper, false);
        }
        // A secondary-use retry is only permitted for a reviewed chest state.  It is last so an
        // ordinary player-like placement remains the canonical path.
        if (family == Family.CHEST_PAIR) {
            addCandidate(candidates, seen, target.below(), Direction.UP,
                    hitLocation(target.below(), Direction.UP, 0.0D), true);
        }
        return candidates;
    }

    private static void addCandidates(
            List<Candidate> out, Set<String> seen, BlockPos clicked, BlockState desired,
            boolean direct, boolean upper, boolean secondary) {
        for (Direction face : Direction.values()) {
            double vertical = face.getAxis() == Direction.Axis.Y ? 0.0D : (upper ? 0.24D : -0.24D);
            addCandidate(out, seen, clicked, face, hitLocation(clicked, face, vertical), secondary);
        }
    }

    private static void addCandidate(
            List<Candidate> out, Set<String> seen, BlockPos clicked, Direction face,
            Vec3 location, boolean secondary) {
        String key = clicked.asLong() + ":" + face.get3DDataValue() + ":"
                + Math.round(location.y * 100.0D) + ":" + secondary;
        if (seen.add(key)) out.add(new Candidate(clicked.immutable(), face, location, secondary));
    }

    private static Vec3 hitLocation(BlockPos clicked, Direction face, double verticalOffset) {
        Vec3 center = Vec3.atCenterOf(clicked);
        return center.add(face.getStepX() * 0.5D,
                face.getStepY() * 0.5D + (face.getAxis() == Direction.Axis.Y ? 0.0D : verticalOffset),
                face.getStepZ() * 0.5D);
    }

    private static float[] aim(LivingEntity placer, Vec3 hitLocation) {
        Vec3 delta = hitLocation.subtract(placer.getEyePosition(1.0F));
        double horizontal = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
        float yaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        float pitch = (float) Math.toDegrees(-Math.atan2(delta.y, horizontal));
        return new float[] {yaw, pitch};
    }

    private static Optional<BlockState> placementStateAtTarget(
            BlockPos expectedTarget, VirtualPlacement placement) {
        // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Distinguish a null preview from an off-target vanilla placement.
        return debugAuthorityReject(placement == null, "virtual_placement_missing", expectedTarget)
                || debugAuthorityReject(!placement.placementPos().equals(expectedTarget),
                "virtual_placement_target_mismatch", placement.placementPos())
                ? Optional.empty() : Optional.ofNullable(placement.state());
        // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
    }

    private static VirtualPlacement virtualPlacement(BlockItem item, BlockPlaceContext context) {
        try {
            BlockPlaceContext updated = item.updatePlacementContext(context);
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Observe existing null gates without retrying vanilla code.
            if (debugAuthorityReject(updated == null, "virtual_context_null", null)) return null;
            if (!(item instanceof BlockItemPlacementAccessor accessor)) {
                debugAuthorityReject(true, "virtual_placement_accessor_missing", null);
                return null;
            }
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            BlockState state = accessor.playerengine$invokeGetPlacementState(updated);
            // [DEBUG-INSTR:schematic-site-authority-2026-09-11] Capture the returned state only, without world/NBT reads.
            debugAuthorityPrediction(state);
            debugAuthorityReject(state == null, "virtual_placement_state_null", null);
            // [/DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return state == null ? null : new VirtualPlacement(updated.getClickedPos().immutable(), state);
        } catch (RuntimeException unavailable) {
            debugAuthorityException(unavailable); // [DEBUG-INSTR:schematic-site-authority-2026-09-11]
            return null;
        }
    }

    private static boolean hasEnum(BlockState state, String name, Enum<?> expected) {
        for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
            if (name.equals(property.getName()) && Objects.equals(state.getValue(property), expected)) return true;
        }
        return false;
    }

    private static Boolean booleanProperty(BlockState state, String name) {
        for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
            if (name.equals(property.getName()) && state.getValue(property) instanceof Boolean value) return value;
        }
        return null;
    }

    /** Policy-backed family; no family is executable when the typed row is absent or denied. */
    public static Family family(BlockState state) {
        Objects.requireNonNull(state, "state");
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        PolicyRow row = id == null ? null : activePolicyRows().get(id.toString());
        return row == null || !row.executable() || !row.survivalRecipe()
                || !implementedRow(row) ? Family.UNKNOWN : family(row, state);
    }

    /** True when a same-block state is a normal one-action predecessor of the desired state. */
    public static boolean validProgress(BlockState desired, BlockState observed) {
        if (desired == null || observed == null) return false;
        if (desired.equals(observed)) return true;
        PolicyRow row = policyRowForState(desired);
        if (row != null && isPottedAdapter(row.placementAdapter())
                && observed.getBlock() instanceof FlowerPotBlock
                && ((FlowerPotBlock) observed.getBlock()).getPotted() == Blocks.AIR) return true;
        if (row != null && isFluidSourceAdapter(row.placementAdapter())
                && (observed.isAir() || observed.canBeReplaced())) return true;
        if (row != null && isCropAdapter(row.placementAdapter())
                && (observed.isAir() || observed.canBeReplaced())) return true;
        if (row != null && isCauldronAdapter(row.placementAdapter())
                && cauldronProgress(desired, observed)) return true;
        if (desired.getBlock() != observed.getBlock()) return false;
        if (row != null && isMultipartAdapter(row.placementAdapter())
                && isSecondaryState(desired) && observed.getBlock() == desired.getBlock()) {
            return lowerOrFoot(desired).equals(observed);
        }
        if (desired.getBlock() instanceof SlabBlock
                && desired.hasProperty(SlabBlock.TYPE) && observed.hasProperty(SlabBlock.TYPE)) {
            return desired.getValue(SlabBlock.TYPE) == SlabType.DOUBLE
                    && observed.getValue(SlabBlock.TYPE) != SlabType.DOUBLE;
        }
        for (String property : List.of("layers", "candles", "pickles", "eggs", "flower_amount")) {
            Integer desiredValue = integerProperty(desired, property);
            Integer observedValue = integerProperty(observed, property);
            if (desiredValue != null && observedValue != null && observedValue < desiredValue
                    && sameExcept(desired, observed, property)) {
                return true;
            }
        }
        if (desired.getBlock() instanceof ChestBlock
                && desired.hasProperty(ChestBlock.TYPE) && observed.hasProperty(ChestBlock.TYPE)
                && observed.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return true;
        return neighborDerivedPredecessor(desired, observed);
    }

    /** Live-aware progress predicate for stair dependencies; ordinary families keep pure semantics. */
    public static boolean validProgress(
            Level level, BlockPos target, BlockState desired, BlockState observed,
            Predicate<BlockPos> operationOwned) {
        return validProgress(desired, observed)
                || neighborDerivedPredecessor(level, target, desired, observed, operationOwned);
    }

    /**
     * A reviewed predecessor for neighbor-derived vanilla families. Fence/wall connections and
     * stair shape are recomputed by vanilla neighbor updates, so the first host action may produce
     * a valid same-block base with weaker connections/STRAIGHT shape. No unrelated property may
     * differ, and a predecessor may never already contain a connection stronger than the frozen
     * final state.
     */
    public static boolean neighborDerivedPredecessor(BlockState desired, BlockState observed) {
        if (desired == null || observed == null || desired.equals(observed)
                || desired.getBlock() != observed.getBlock()) return false;
        boolean fence = desired.getBlock() instanceof FenceBlock;
        boolean wall = desired.getBlock() instanceof WallBlock;
        boolean stair = desired.getBlock() instanceof StairBlock;
        if (!fence && !wall && !stair) return false;
        for (net.minecraft.world.level.block.state.properties.Property<?> property : desired.getProperties()) {
            String name = property.getName();
            if (!observed.hasProperty(property)) return false;
            Object expected = desired.getValue(property);
            Object actual = observed.getValue(property);
            if ((fence || wall) && isHorizontalConnection(name)) {
                if (fence) {
                    if (!(expected instanceof Boolean expectedValue)
                            || !(actual instanceof Boolean actualValue)
                            || (actualValue && !expectedValue)) return false;
                } else if (wallRank(actual) > wallRank(expected)) {
                    return false;
                }
                continue;
            }
            // WallBlock.UP is recomputed from the post/side shape during neighbour updates.  It
            // is not a stable predecessor discriminator while a line is assembled, so do not
            // require an impossible exact value before the adjacent wall actions run.
            if (wall && "up".equals(name)) continue;
            if (stair && "shape".equals(name)) {
                if (actual != StairsShape.STRAIGHT) return false;
                continue;
            }
            if (!Objects.equals(expected, actual)) return false;
        }
        return true;
    }

    /**
     * Live stair predecessor seam. Vanilla may preview INNER/OUTER while an owned dependency stair
     * is still being assembled; an arbitrary foreign neighbour is never sufficient authority.
     */
    public static boolean neighborDerivedPredecessor(
            Level level, BlockPos target, BlockState desired, BlockState observed,
            Predicate<BlockPos> operationOwned) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(operationOwned, "operationOwned");
        if (neighborDerivedPredecessor(desired, observed)) return true;
        if (!(desired != null && observed != null && desired.getBlock() instanceof StairBlock
                && observed.getBlock() == desired.getBlock())) return false;
        if (!stairStateDiffersOnlyByShape(desired, observed)) return false;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos dependency = target.relative(direction);
            BlockState neighbour = level.getBlockState(dependency);
            if (stairPredecessorWithOwnedDependency(desired, observed, neighbour,
                    operationOwned.test(dependency))) {
                return true;
            }
        }
        return false;
    }

    /** Pure seam for the reviewed stair dependency rule used by the live world overload. */
    static boolean stairPredecessorWithOwnedDependency(
            BlockState desired, BlockState observed, BlockState dependency, boolean dependencyOwned) {
        return dependencyOwned
                && dependency != null
                && dependency.getBlock() instanceof StairBlock
                && sameStairHalf(desired, dependency)
                && stairStateDiffersOnlyByShape(desired, observed);
    }

    private static boolean stairStateDiffersOnlyByShape(BlockState desired, BlockState observed) {
        if (observed == null || !observed.hasProperty(StairBlock.SHAPE)
                || observed.getValue(StairBlock.SHAPE) == StairsShape.STRAIGHT) return false;
        for (net.minecraft.world.level.block.state.properties.Property<?> property : desired.getProperties()) {
            if ("shape".equals(property.getName())) continue;
            if (!observed.hasProperty(property)
                    || !Objects.equals(desired.getValue(property), observed.getValue(property))) return false;
        }
        return true;
    }

    private static boolean sameStairHalf(BlockState desired, BlockState neighbour) {
        return desired.hasProperty(StairBlock.HALF) && neighbour.hasProperty(StairBlock.HALF)
                && Objects.equals(desired.getValue(StairBlock.HALF), neighbour.getValue(StairBlock.HALF));
    }

    private static boolean isHorizontalConnection(String propertyName) {
        return "north".equals(propertyName) || "east".equals(propertyName)
                || "south".equals(propertyName) || "west".equals(propertyName);
    }

    private static int wallRank(Object value) {
        if (value == WallSide.NONE) return 0;
        if (value == WallSide.LOW) return 1;
        if (value == WallSide.TALL) return 2;
        return Integer.MAX_VALUE;
    }

    /** Returns the next state expected after one ordinary item use, or empty when no action fits. */
    public static Optional<BlockState> nextActionState(BlockState desired, BlockState observed) {
        Objects.requireNonNull(desired, "desired");
        Objects.requireNonNull(observed, "observed");
        PolicyRow row = policyRowForState(desired);
        if (row == null || !row.executable() || !implementedRow(row)) return Optional.empty();
        String remainingRule = row.contract().remainingUsesRule();
        if (desired.equals(observed)) return Optional.empty();
        if (remainingRule.equals("remaining_uses.potted_insert.v2")
                && observed.getBlock() instanceof FlowerPotBlock
                && ((FlowerPotBlock) observed.getBlock()).getPotted() == Blocks.AIR) {
            return Optional.of(desired);
        }
        if (isCauldronAdapter(row.placementAdapter())) {
            Optional<BlockState> next = nextCauldronActionState(desired, observed);
            if (next.isPresent()) return next;
        }
        if ((isCropAdapter(row.placementAdapter()) || isFluidSourceAdapter(row.placementAdapter()))
                && (observed.isAir() || observed.canBeReplaced())) {
            return Optional.of(desired);
        }
        if (observed.isAir()) {
            if (remainingRule.equals("remaining_uses.counted_layers.v2")
                    || remainingRule.equals("remaining_uses.snow_layers.v2")) {
                for (String property : List.of("layers", "candles", "pickles", "eggs", "flower_amount")) {
                    Integer desiredValue = integerProperty(desired, property);
                    if (desiredValue != null && desiredValue > 1) {
                        return Optional.of(setIntegerProperty(desired, property, 1));
                    }
                }
            }
            if (remainingRule.equals("remaining_uses.chest_pair.v2")
                    && desired.getBlock() instanceof ChestBlock && desired.hasProperty(ChestBlock.TYPE)) {
                return Optional.of(desired.setValue(ChestBlock.TYPE, ChestType.SINGLE));
            }
            if (remainingRule.equals("remaining_uses.slab_double.v2")
                    && desired.getBlock() instanceof SlabBlock && desired.hasProperty(SlabBlock.TYPE)
                    && desired.getValue(SlabBlock.TYPE) == SlabType.DOUBLE) {
                return Optional.of(desired.setValue(SlabBlock.TYPE, SlabType.BOTTOM));
            }
            if (remainingRule.equals("remaining_uses.exact_one.v2")) return Optional.of(desired);
            return Optional.of(desired);
        }
        if (remainingRule.equals("remaining_uses.counted_layers.v2")
                || remainingRule.equals("remaining_uses.snow_layers.v2")) {
            for (String property : List.of("layers", "candles", "pickles", "eggs", "flower_amount")) {
                Integer desiredValue = integerProperty(desired, property);
                Integer observedValue = integerProperty(observed, property);
                if (desiredValue != null && observedValue != null && observedValue < desiredValue
                        && sameExcept(desired, observed, property)) {
                    return Optional.of(setIntegerProperty(desired, property, observedValue + 1));
                }
            }
        }
        if (remainingRule.equals("remaining_uses.slab_double.v2")
                && desired.getBlock() instanceof SlabBlock && desired.hasProperty(SlabBlock.TYPE)
                && observed.hasProperty(SlabBlock.TYPE)
                && desired.getValue(SlabBlock.TYPE) == SlabType.DOUBLE
                && observed.getValue(SlabBlock.TYPE) != SlabType.DOUBLE
                && sameExcept(desired, observed, "type")) {
            return Optional.of(desired);
        }
        if (remainingRule.equals("remaining_uses.chest_pair.v2")
                && desired.getBlock() instanceof ChestBlock && desired.hasProperty(ChestBlock.TYPE)
                && observed.hasProperty(ChestBlock.TYPE)
                && observed.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return Optional.of(desired);
        }
        return Optional.empty();
    }

    /** Context-aware chest action selection; foreign mates cannot be hidden by a host retry. */
    public static Optional<BlockState> nextActionState(
            BlockState desired, BlockState observed, BlockState observedMate) {
        if (desired != null && desired.getBlock() instanceof ChestBlock
                && desired.hasProperty(ChestBlock.TYPE)
                && desired.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            ChestPairPlan plan = chestPairActionPlan(
                    new BlockPos(0, 0, 0), desired, observed, observedMate, 0);
            if (!plan.executable() || plan.actions().isEmpty()) return Optional.empty();
            return Optional.of(plan.actions().get(0).expectedState());
        }
        return nextActionState(desired, observed);
    }

    public static boolean isChestPair(BlockState state) {
        return state != null && family(state) == Family.CHEST_PAIR;
    }

    private static Resolution rejected(Kind kind, String reason) {
        return new Resolution(kind, reason, null, null);
    }

    /** Resolves the exact input item named by the reviewed contract, including potted inserts. */
    private static Item itemForContract(PolicyRow row, BlockState desired) {
        String itemId = row.contract().exactCost().itemId();
        if ("adapter.cauldron_water.v2".equals(row.placementAdapter())
                && desired != null && desired.hasProperty(LayeredCauldronBlock.LEVEL)) {
            itemId = waterCauldronContract(desired.getValue(LayeredCauldronBlock.LEVEL))
                    .map(contract -> contract.exactCost().itemId()).orElse(itemId);
        }
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return null;
        Item item = BuiltInRegistries.ITEM.get(id);
        if (item == null || item == net.minecraft.world.item.Items.AIR) return null;
        return item;
    }

    private static boolean isMultipartAdapter(String adapter) {
        return Set.of("adapter.door.v2", "adapter.bed.v2", "adapter.double_plant.v2")
                .contains(adapter);
    }

    private static boolean isPottedAdapter(String adapter) {
        return "adapter.potted_insert.v2".equals(adapter);
    }

    private static boolean isCropAdapter(String adapter) {
        return "adapter.crop_seed.v2".equals(adapter);
    }

    private static boolean isCauldronAdapter(String adapter) {
        return adapter != null && adapter.startsWith("adapter.cauldron_") && adapter.endsWith(".v2");
    }

    private static boolean isFluidSourceAdapter(String adapter) {
        return "adapter.fluid_source.v2".equals(adapter);
    }

    private static boolean isWaterSurfacePlantAdapter(String adapter) {
        return "adapter.water_surface_plant.v2".equals(adapter);
    }

    private static boolean isWaterloggedCoralAdapter(String adapter) {
        return "adapter.waterlogged_coral.v2".equals(adapter);
    }

    private static boolean waterSurfacePlantState(BlockState state, String adapter) {
        return isWaterSurfacePlantAdapter(adapter) && state != null
                && state.getBlock() instanceof SeagrassBlock;
    }

    private static boolean waterloggedCoralState(BlockState state) {
        return state != null && state.getBlock() instanceof BaseCoralPlantTypeBlock
                && state.hasProperty(BlockStateProperties.WATERLOGGED)
                && Boolean.TRUE.equals(state.getValue(BlockStateProperties.WATERLOGGED));
    }

    private static boolean cropPlacementBaseline(BlockState state) {
        if (state == null) return false;
        if (state.getBlock() == Blocks.MANGROVE_PROPAGULE) {
            Integer age = integerProperty(state, "age");
            Boolean hanging = booleanProperty(state, "hanging");
            // MangrovePropaguleBlock.getStateForPlacement always promotes a ground propagule
            // to AGE=4; AGE=0 is only the registry default and is not the placed baseline.
            return age != null && age == 4 && Boolean.FALSE.equals(hanging);
        }
        for (String property : List.of("age", "stage")) {
            Integer value = integerProperty(state, property);
            if (value != null && value != 0) return false;
        }
        return true;
    }

    private static boolean fluidSourceState(BlockState state, String adapter) {
        if (!isFluidSourceAdapter(adapter) || state == null || state.getFluidState().isEmpty()) {
            return "adapter.fluid_source.v2".equals(adapter)
                    && state != null && state.getBlock() == Blocks.POWDER_SNOW;
        }
        return state.getFluidState().isSource();
    }

    private static Fluid fluidContent(BlockState desired) {
        if (desired == null) return null;
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(desired.getBlock());
        if (id == null) return null;
        return switch (id.toString()) {
            case "minecraft:water" -> Fluids.WATER;
            case "minecraft:lava" -> Fluids.LAVA;
            default -> null;
        };
    }

    private static boolean implementedRow(PolicyRow row) {
        return implementedRow(row, ExecutionMode.SURVIVAL_RECIPE);
    }

    private static boolean operatorContractReady(
            PolicyRow row, VanillaPlacementPolicy.Contract contract) {
        if (row == null || contract == null
                || contract.safetyClassification()
                        != VanillaPlacementPolicy.SafetyClassification.OPERATOR_FREE_BUILD
                || !contract.blockIds().contains(row.blockId())
                || !isCropAdapter(row.placementAdapter())
                || !contract.stateFamilyPredicate().startsWith("state.crop_seed.operator_free")
                || !contract.predecessorStatePredicate().startsWith("state.crop_seed.")
                || contract.recipeRevision() < 1
                || contract.actionSequence().isEmpty()
                || contract.producedFootprintCells().isEmpty()
                || contract.affectedFootprintCells().isEmpty()
                || contract.previewReadHalo().isEmpty()
                || contract.logicalItemMultiplicity() != 0
                || contract.exactCost().count() != 0
                || !"minecraft:air".equals(contract.exactCost().itemId())
                || !contract.prerequisites().contains("pristine_item_stack")
                || !contract.prerequisites().contains("operator_authorized_age_override")
                || !contract.prerequisites().contains("operator_free_build_authorized")
                || !contract.support().required()
                || contract.support().allowedBlockPredicates().isEmpty()
                || contract.hitFaces().isEmpty() || contract.allowedYaw().isEmpty()
                || contract.allowedPitch().isEmpty()
                || !REVIEWED_HIT_FACES.containsAll(contract.hitFaces())
                || !REVIEWED_CARDINAL_YAW.containsAll(contract.allowedYaw())
                || !REVIEWED_PITCH.containsAll(contract.allowedPitch())
                || contract.secondaryUse() == VanillaPlacementPolicy.SecondaryUse.REQUIRED
                || contract.reconciliationVerifier().isBlank()
                || contract.finalVerifier().isBlank()
                || !contract.reconciliationVerifier().startsWith("verify.")
                || !contract.finalVerifier().startsWith("verify.")
                || contract.fixtureIds().isEmpty()) {
            return false;
        }
        return validActionSequence(contract, row.placementAdapter());
    }

    private static boolean implementedRow(PolicyRow row, ExecutionMode mode) {
        if (row == null || mode == null || !row.executable()
                || (mode == ExecutionMode.SURVIVAL_RECIPE && !row.survivalRecipe())
                || (mode == ExecutionMode.OPERATOR_FREE_BUILD && !row.operatorFreeBuild())) return false;
        VanillaPlacementPolicy.Contract contract = row.contract();
        ResourceLocation id = ResourceLocation.tryParse(row.blockId());
        if (id == null || !row.authority().contractId().equals(contract.contractId())
                || !canonicalRecipeId(id).equals(contract.recipeId())
                || contract.recipeRevision() < 1
                || !contract.stateFamilyPredicate().startsWith("state.")
                || !contract.predecessorStatePredicate().startsWith("state.")
                || !contract.safetyReason().startsWith("supported.")
                || !IMPLEMENTED_POLICY_ADAPTERS.contains(row.placementAdapter())
                || VanillaPlacementPolicy.isForbiddenAdapterId(row.placementAdapter())
                || !validActionSequence(contract, row.placementAdapter())
                || contract.producedFootprintCells().isEmpty()
                || contract.affectedFootprintCells().isEmpty()
                || contract.previewReadHalo().isEmpty()
                || !contract.prerequisites().contains("pristine_item_stack")
                || !contract.prerequisites().contains("host_stack_exact_item")
                || !contract.prerequisites().contains("clicked_face_allowed")
                || !contract.prerequisites().contains("yaw_allowed")
                || !contract.prerequisites().contains("pitch_allowed")
                || !contract.prerequisites().contains("world_receipt_reconciled")
                || !contract.support().required()
                || contract.support().allowedBlockPredicates().isEmpty()
                || contract.hitFaces().isEmpty()
                || contract.allowedYaw().isEmpty()
                || contract.allowedPitch().isEmpty()
                || !REVIEWED_HIT_FACES.containsAll(contract.hitFaces())
                || !REVIEWED_CARDINAL_YAW.containsAll(contract.allowedYaw())
                || !REVIEWED_PITCH.containsAll(contract.allowedPitch())
                || contract.secondaryUse() == VanillaPlacementPolicy.SecondaryUse.REQUIRED
                || !IMPLEMENTED_REMAINING_USE_RULES.contains(contract.remainingUsesRule())
                || contract.reconciliationVerifier().isBlank()
                || contract.finalVerifier().isBlank()
                || !contract.reconciliationVerifier().startsWith("verify.")
                || !contract.finalVerifier().startsWith("verify.")
                || contract.logicalItemMultiplicity() < 0
                || contract.logicalItemMultiplicity() > MAX_ITEM_UNITS_PER_UNIT
                 || (mode == ExecutionMode.SURVIVAL_RECIPE
                         && (contract.exactCost().count() < 1
                         || contract.logicalItemMultiplicity() != contract.exactCost().count()
                         || !exactCostItemAvailable(contract)))
                || (mode == ExecutionMode.OPERATOR_FREE_BUILD && contract.exactCost().count() != 0)) {
            return false;
        }
        return true;
    }

    private static boolean exactCostItemAvailable(VanillaPlacementPolicy.Contract contract) {
        ResourceLocation id = ResourceLocation.tryParse(contract.exactCost().itemId());
        return id != null && BuiltInRegistries.ITEM.containsKey(id)
                && BuiltInRegistries.ITEM.get(id) != net.minecraft.world.item.Items.AIR;
    }

    private static boolean validActionSequence(
            VanillaPlacementPolicy.Contract contract, String firstAdapter) {
        if (contract.actionSequence().isEmpty()
                || contract.actionSequence().size() > VanillaPlacementPolicy.MAX_ACTIONS) return false;
        Set<Integer> produced = new HashSet<>();
        contract.producedFootprintCells().forEach(cell -> produced.add(cell.index()));
        Set<Integer> actionCells = new HashSet<>();
        for (int index = 0; index < contract.actionSequence().size(); index++) {
            VanillaPlacementPolicy.ActionStep action = contract.actionSequence().get(index);
            String actionAdapter = action.adapterId();
            if (action.order() != index + 1
                    || (index == 0 && !firstAdapter.equals(actionAdapter))
                    || !IMPLEMENTED_POLICY_ADAPTERS.contains(actionAdapter)
                    || VanillaPlacementPolicy.isForbiddenAdapterId(actionAdapter)
                    || !expectedOperation(actionAdapter).equals(action.operation())
                    || action.footprintCellIndexes().isEmpty()) return false;
            actionCells.addAll(action.footprintCellIndexes());
        }
        return actionCells.equals(produced);
    }

    private static PolicyRow policyRowForState(BlockState state) {
        if (state == null) return null;
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id == null ? null : activePolicyRows().get(id.toString());
    }

    private static List<BlockPos> contractPositions(
            BlockPos target, List<VanillaPlacementPolicy.FootprintCell> cells) {
        Set<BlockPos> positions = new java.util.LinkedHashSet<>();
        if (cells == null) return List.of();
        cells.stream()
                .sorted(Comparator.comparingInt(VanillaPlacementPolicy.FootprintCell::index))
                .forEach(cell -> {
                    VanillaPlacementPolicy.Offset offset = cell.offset();
                    positions.add(target.offset(offset.x(), offset.y(), offset.z()).immutable());
                });
        return List.copyOf(positions);
    }

    private static Family family(PolicyRow row, BlockState state) {
        String adapter = row.placementAdapter();
        if (isMultipartAdapter(adapter)) return Family.MULTI_CELL;
        if (isPottedAdapter(adapter)) return Family.POTTED;
        if (isCropAdapter(adapter)) return Family.CROP;
        if (isCauldronAdapter(adapter)) return Family.CAULDRON;
        if (isFluidSourceAdapter(adapter)) return Family.FLUID;
        if ("adapter.chest_pair.v2".equals(adapter)) return Family.CHEST_PAIR;
        if (Set.of("adapter.counted_layers.v2", "adapter.slab_double.v2",
                "adapter.snow_layers.v2").contains(adapter)) return Family.LAYERED;
        if (state.getBlock() instanceof LanternBlock
                || state.getBlock() instanceof HangingRootsBlock
                || state.getBlock() instanceof VineBlock
                || state.getBlock() instanceof WallBlock) return Family.ATTACHED;
        if (Set.of("adapter.single_plant.v2", "adapter.ornamental_plant.v2",
                "adapter.water_surface_plant.v2").contains(adapter)) return Family.PLANT;
        if (Set.of("adapter.amethyst_attachment.v2", "adapter.bell_attachment.v2",
                "adapter.button_face.v2", "adapter.end_rod_attachment.v2",
                "adapter.ladder_attachment.v2", "adapter.lever_attachment.v2",
                "adapter.lightning_rod_attachment.v2", "adapter.pointed_dripstone_attachment.v2",
                "adapter.surface_attachment.v2", "adapter.trapdoor_face.v2").contains(adapter)) {
            return Family.ATTACHED;
        }
        if (Set.of("adapter.axis_solid.v2", "adapter.axis_wood.v2",
                "adapter.fence_gate_neighbor.v2", "adapter.fence_neighbor.v2",
                "adapter.iron_bars_neighbor.v2", "adapter.stair_neighbor.v2",
                "adapter.transparent_pane_neighbor.v2", "adapter.transparent_panel.v2")
                .contains(adapter)) return Family.DIRECTIONAL;
        if (Set.of("adapter.empty_block_entity_host.v2", "adapter.empty_pot_host.v2",
                "adapter.enchanting_bookshelf.v2", "adapter.enchanting_table.v2")
                .contains(adapter) || state.getBlock() instanceof EntityBlock) return Family.BLOCK_ENTITY;
        return Family.SIMPLE;
    }

    private static int itemUnits(BlockState state, PolicyRow row) {
        String adapter = row.placementAdapter();
        // Operator-only contracts may intentionally carry no survival cost.  The execution seam
        // still needs one pristine synthetic BlockItem stack for the real useOn path; the zero
        // cost is represented by the authority, not by an invalid zero-sized ItemStack.
        int maximum = Math.max(1, row.contract().logicalItemMultiplicity());
        if (Set.of("adapter.counted_layers.v2", "adapter.snow_layers.v2").contains(adapter)) {
            for (String property : List.of("layers", "candles", "pickles", "eggs", "flower_amount")) {
                Integer value = integerProperty(state, property);
                if (value != null) return Math.max(1, Math.min(maximum, value));
            }
        }
        if ("adapter.slab_double.v2".equals(adapter)
                && state.getBlock() instanceof SlabBlock && state.hasProperty(SlabBlock.TYPE)
                && state.getValue(SlabBlock.TYPE) == SlabType.DOUBLE) return maximum;
        if ("adapter.slab_double.v2".equals(adapter)) return 1;
        if (isMultipartAdapter(adapter) || isPottedAdapter(adapter)
                || isCropAdapter(adapter) || isCauldronAdapter(adapter)
                || isFluidSourceAdapter(adapter)) return 1;
        return 1;
    }

    private static String expectedOperation(String adapter) {
        if (adapter == null || !adapter.startsWith("adapter.") || !adapter.endsWith(".v2")) return "";
        String suffix = adapter.substring("adapter.".length(), adapter.length() - ".v2".length());
        if ("counted_layers".equals(suffix)) suffix = "counted_layer";
        if ("slab_double".equals(suffix)) suffix = "slab_or_double";
        return "place." + suffix + ".v2";
    }

    private static Integer integerProperty(BlockState state, String name) {
        if (state == null) return null;
        for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
            if (name.equals(property.getName()) && state.getValue(property) instanceof Integer value) return value;
        }
        return null;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState setIntegerProperty(BlockState state, String name, int value) {
        for (net.minecraft.world.level.block.state.properties.Property<?> property : state.getProperties()) {
            if (name.equals(property.getName())) {
                return state.setValue((net.minecraft.world.level.block.state.properties.Property) property, value);
            }
        }
        return state;
    }

    private static boolean sameExcept(BlockState expected, BlockState observed, String ignored) {
        if (expected.getBlock() != observed.getBlock()) return false;
        for (net.minecraft.world.level.block.state.properties.Property<?> property : expected.getProperties()) {
            if (ignored.equals(property.getName()) || !observed.hasProperty(property)) continue;
            if (!Objects.equals(expected.getValue(property), observed.getValue(property))) return false;
        }
        return true;
    }

    private static PolicyAuthority loadPolicy() {
        Map<String, PolicyRow> rows = new LinkedHashMap<>();
        try {
            VanillaPlacementPolicy.Policy policy = VanillaPlacementPolicy.loadPackaged();
            Set<String> liveVanillaRegistry = new HashSet<>();
            for (ResourceLocation id : BuiltInRegistries.BLOCK.keySet()) {
                if ("minecraft".equals(id.getNamespace())) liveVanillaRegistry.add(id.toString());
            }
            policy.requireExactRegistry(liveVanillaRegistry);
            for (VanillaPlacementPolicy.Row typedRow : policy.rows()) {
                PolicyRow row = new PolicyRow(typedRow);
                if (rows.put(row.blockId(), row) != null) {
                    throw new IllegalStateException("duplicate_typed_policy_row");
                }
            }
            String reviewFailure = policy.reviewBinding().approved()
                    ? null : "policy_review_pending";
            return new PolicyAuthority(policy, rows, reviewFailure);
        } catch (java.io.IOException | RuntimeException unavailable) {
            return new PolicyAuthority(null, Map.of(), "policy_authority_unavailable");
        }
    }

    private static String loadedPolicyAuthorityDigest() {
        return activePolicyAuthority().policy() == null
                ? null : activePolicyAuthority().policy().reviewBinding().placementPolicySha256();
    }

    private static String requireSha256(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " is not a SHA-256 token");
        }
        return value;
    }

    private static String boundedReason(String reason) {
        if (reason == null || reason.isBlank()) return "invalid";
        String token = reason.strip().replaceAll("[^a-zA-Z0-9_.-]", "_").toLowerCase(Locale.ROOT);
        return token.length() <= 64 ? token : token.substring(0, 64);
    }
}
