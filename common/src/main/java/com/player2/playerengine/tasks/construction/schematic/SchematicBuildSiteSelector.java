package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.elliegps.WaypointTypes;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;

/** Bounded, deterministic preflight selector for a new reviewed build. */
public final class SchematicBuildSiteSelector {
    public static final int MIN_RADIUS = 2;
    public static final int MAX_RADIUS = 8;
    public static final int MAX_CANDIDATES = 256;

    private SchematicBuildSiteSelector() {}

    public enum Status {
        SELECTED,
        NO_SAFE_SITE,
        SAVED_STRUCTURE_AT_SITE,
        CONTEXT_UNAVAILABLE,
        UNSUPPORTED_ROTATION
    }

    public record Selection(
            Status status,
            BlockPos origin,
            String rotationToken,
            BlockPos collisionAnchor,
            int candidatesInspected,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            SchematicPrestateClearPlan prestateClearPlan) {
        public Selection {
            status = Objects.requireNonNull(status, "status");
            origin = origin == null ? null : origin.immutable();
            rotationToken = rotationToken == null ? "NORTH" : rotationToken;
            collisionAnchor = collisionAnchor == null ? null : collisionAnchor.immutable();
            scaffoldPlan = scaffoldPlan == null
                    ? SchematicScaffoldFeasibility.Plan.none() : scaffoldPlan;
            prestateClearPlan = prestateClearPlan == null
                    ? SchematicPrestateClearPlan.none() : prestateClearPlan;
            if (candidatesInspected < 0 || candidatesInspected > MAX_CANDIDATES) {
                throw new IllegalArgumentException("candidate count is out of bounds");
            }
            if (status == Status.SELECTED && !scaffoldPlan.feasible()) {
                throw new IllegalArgumentException("selected site requires a feasible scaffold proof");
            }
            if (status != Status.SELECTED && !prestateClearPlan.isEmpty()) {
                throw new IllegalArgumentException("rejected site must not authorize prestate clearing");
            }
        }

        /** Compatibility constructor for callers that only need the selected origin. */
        public Selection(
                Status status,
                BlockPos origin,
                String rotationToken,
                BlockPos collisionAnchor,
                int candidatesInspected) {
            this(status, origin, rotationToken, collisionAnchor, candidatesInspected,
                    SchematicScaffoldFeasibility.Plan.none(), SchematicPrestateClearPlan.none());
        }

        /** Compatibility constructor for callers that already carry only a scaffold proof. */
        public Selection(
                Status status,
                BlockPos origin,
                String rotationToken,
                BlockPos collisionAnchor,
                int candidatesInspected,
                SchematicScaffoldFeasibility.Plan scaffoldPlan) {
            this(status, origin, rotationToken, collisionAnchor, candidatesInspected,
                    scaffoldPlan, SchematicPrestateClearPlan.none());
        }

        public boolean selected() {
            return status == Status.SELECTED && origin != null;
        }
    }

    public record CellObservation(
            boolean loaded,
            boolean inWorldBounds,
            boolean withinWorldBorder,
            BlockState state,
            BlockEntity blockEntity,
            boolean protectedCell,
            boolean solidTopSupport,
            Set<Direction> sturdyFaces,
            float destroySpeed) {
        public CellObservation {
            state = Objects.requireNonNull(state, "state");
            EnumSet<Direction> faces = EnumSet.noneOf(Direction.class);
            if (sturdyFaces != null) faces.addAll(sturdyFaces);
            if (solidTopSupport) faces.add(Direction.UP);
            sturdyFaces = Set.copyOf(faces);
            if (Float.isNaN(destroySpeed)) {
                throw new IllegalArgumentException("destroy speed is not finite");
            }
        }

        /** Compatibility constructor; unknown non-air breakability stays reject-only. */
        public CellObservation(
                boolean loaded,
                boolean inWorldBounds,
                boolean withinWorldBorder,
                BlockState state,
                BlockEntity blockEntity,
                boolean protectedCell,
                boolean solidTopSupport,
                Set<Direction> sturdyFaces) {
            this(loaded, inWorldBounds, withinWorldBorder, state, blockEntity, protectedCell,
                    solidTopSupport, sturdyFaces, state != null && state.isAir() ? 0.0F : -1.0F);
        }

        /** Compatibility fixture constructor; live views pass the loaded block entity explicitly. */
        public CellObservation(
                boolean loaded,
                boolean inWorldBounds,
                boolean withinWorldBorder,
                BlockState state,
                BlockEntity blockEntity,
                boolean protectedCell,
                boolean solidTopSupport) {
            this(loaded, inWorldBounds, withinWorldBorder, state, blockEntity,
                    protectedCell, solidTopSupport,
                    solidTopSupport ? Set.of(Direction.UP) : Set.of(),
                    state != null && state.isAir() ? 0.0F : -1.0F);
        }

        /** Compatibility fixture constructor for observations without a block entity. */
        public CellObservation(
                boolean loaded,
                boolean inWorldBounds,
                boolean withinWorldBorder,
                BlockState state,
                boolean protectedCell,
                boolean solidTopSupport) {
            this(loaded, inWorldBounds, withinWorldBorder, state, null,
                    protectedCell, solidTopSupport,
                    solidTopSupport ? Set.of(Direction.UP) : Set.of(),
                    state != null && state.isAir() ? 0.0F : -1.0F);
        }

        public boolean faceSturdy(Direction face) {
            return face != null && sturdyFaces.contains(face);
        }

        public boolean readable() {
            return loaded && inWorldBounds && withinWorldBorder;
        }
    }

    /** Small read-only seam keeps candidate ordering and rejection fixtures independent of a live level. */
    public interface WorldView extends SchematicScaffoldFeasibility.ObservationSource {
        void assertServerThread();

        boolean contextAvailable();

        int surfaceY(int x, int z);

        @Override
        CellObservation observe(BlockPos position);

        /**
         * Payload-bound, non-mutating verification seam.  Production uses the bridge directly;
         * executable fixtures may override this method with a bounded verdict without inventing a
         * live block entity.
         */
        default boolean verifyPayload(CellObservation observation,
                                      BlockEntityPayloadBridge.Payload expected) {
            return observation != null
                    && observation.blockEntity() != null
                    && BlockEntityPayloadBridge.verify(observation.blockEntity(), expected);
        }

        boolean savedStructureAt(BlockPos navigationAnchor);

        /** Production removal preflight; executable fixtures may leave ordinary clears accepted. */
        default boolean removalNeighborStatesUnchanged(BlockPos target, BlockState expected) {
            return true;
        }
    }

    public static Selection select(
            ServerLevel level,
            EllieGPSAccess waypointAccess,
            SchematicCatalogEntry entry,
            BlockPos botPosition,
            Direction botFacing) {
        if (level == null) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, "NORTH", null, 0);
        }
        return select(new LiveWorldView(
                        level, waypointAccess, PlayerPlacedBlockStore.get(), true, true),
                entry, botPosition, botFacing);
    }

    public static Selection select(
            WorldView world,
            SchematicCatalogEntry entry,
            BlockPos botPosition,
            Direction botFacing) {
        if (world == null || entry == null || botPosition == null || botFacing == null) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, "NORTH", null, 0);
        }
        world.assertServerThread();
        String rotation = rotationForFacing(botFacing);
        if (!entry.allowedRotations().contains(cardinalRotation(rotation))) {
            return new Selection(Status.UNSUPPORTED_ROTATION, null, rotation, null, 0);
        }
        if (!world.contextAvailable()) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, 0);
        }

        int inspected = 0;
        BlockPos firstSavedAnchor = null;
        for (Offset offset : candidateOffsets()) {
            if (inspected >= MAX_CANDIDATES) break;
            int x = botPosition.getX() + offset.x();
            int z = botPosition.getZ() + offset.z();
            BlockPos origin = new BlockPos(x, world.surfaceY(x, z), z);
            inspected++;
            Candidate candidate;
            try {
                candidate = inspect(world, entry, origin, rotation, false, false);
            } catch (RuntimeException unavailable) {
                return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, inspected);
            }
            if (candidate.savedAnchor() != null && firstSavedAnchor == null) {
                firstSavedAnchor = candidate.savedAnchor();
            }
            if (candidate.safe()) {
                return new Selection(Status.SELECTED, origin, rotation, null, inspected,
                        candidate.scaffoldPlan(), candidate.prestateClearPlan());
            }
        }
        return firstSavedAnchor == null
                ? new Selection(Status.NO_SAFE_SITE, null, rotation, null, inspected)
                : new Selection(Status.SAVED_STRUCTURE_AT_SITE, null, rotation, firstSavedAnchor, inspected);
    }

    /**
     * Re-proves one already-pinned saved structure site without searching or moving its origin.
     * Repair may inspect soft-protected final cells and replacement candidates, but the returned
     * plan grants no ownership: the root's live repair classification and hard lease still decide
     * whether any non-exact cell can be mutated.
     */
    public static Selection inspectFixed(
            ServerLevel level,
            SchematicCatalogEntry entry,
            BlockPos origin,
            String rotationToken) {
        if (level == null || entry == null || origin == null || rotationToken == null) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, "NORTH", null, 0);
        }
        String rotation = rotationToken.toUpperCase(java.util.Locale.ROOT);
        final SchematicBlueprint.CardinalRotation cardinal;
        try {
            cardinal = cardinalRotation(rotation);
        } catch (RuntimeException invalid) {
            return new Selection(Status.UNSUPPORTED_ROTATION, null, rotation, null, 0);
        }
        if (!entry.allowedRotations().contains(cardinal)) {
            return new Selection(Status.UNSUPPORTED_ROTATION, null, rotation, null, 0);
        }
        WorldView world = new LiveWorldView(
                level, null, PlayerPlacedBlockStore.get(), false, true);
        world.assertServerThread();
        if (!world.contextAvailable()) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, 0);
        }
        try {
            Candidate candidate = inspect(world, entry, origin, rotation, true, false);
            return candidate.safe()
                    ? new Selection(Status.SELECTED, origin, rotation, null, 1,
                    candidate.scaffoldPlan(), candidate.prestateClearPlan())
                    : new Selection(Status.NO_SAFE_SITE, null, rotation, null, 1);
        } catch (RuntimeException unavailable) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, 1);
        }
    }

    public static String rotationForFacing(Direction facing) {
        return switch (Objects.requireNonNull(facing, "facing")) {
            case SOUTH -> "NORTH";
            case WEST -> "EAST";
            case NORTH -> "SOUTH";
            case EAST -> "WEST";
            case UP, DOWN -> "NORTH";
        };
    }

    static List<Offset> candidateOffsets() {
        ArrayList<Offset> offsets = new ArrayList<>();
        for (int x = -MAX_RADIUS; x <= MAX_RADIUS; x++) {
            for (int z = -MAX_RADIUS; z <= MAX_RADIUS; z++) {
                int radius = Math.max(Math.abs(x), Math.abs(z));
                if (radius >= MIN_RADIUS && radius <= MAX_RADIUS) {
                    offsets.add(new Offset(x, z));
                }
            }
        }
        offsets.sort(Comparator.comparingInt(Offset::distanceSquared)
                .thenComparingInt(Offset::radius)
                .thenComparingInt(Offset::x)
                .thenComparingInt(Offset::z));
        return List.copyOf(offsets.subList(0, Math.min(offsets.size(), MAX_CANDIDATES)));
    }

    private static Candidate inspect(
            WorldView world,
            SchematicCatalogEntry entry,
            BlockPos origin,
            String rotation,
            boolean allowReplacement,
            boolean rejectSavedStructure) {
        SchematicBlueprint blueprint = entry.blueprint();
        Map<BlockPos, PlannedCell> planned = new HashMap<>();
        for (SchematicBlueprint.Cell cell : blueprint.cells()) {
            BlockPos target = transformed(origin, cell.position(), rotation);
            BlockState expected = rotateState(stateOf(cell), rotation);
            BlockEntityPayloadBridge.Payload payload = cell.blockEntityPayload();
            if (payload != null) {
                if (!payloadSafe(payload)) return Candidate.rejected();
                payload = BlockEntityPayloadBridge.rotate(
                        payload, cardinalRotation(rotation));
                if (!payloadSafe(payload)) return Candidate.rejected();
            }
            if (planned.putIfAbsent(target, new PlannedCell(expected, payload)) != null) {
                return Candidate.rejected();
            }
        }

        BlockPos navigationAnchor = transformed(origin, blueprint.navigationAnchor(), rotation);
        if (rejectSavedStructure && world.savedStructureAt(navigationAnchor)) {
            return Candidate.saved(navigationAnchor);
        }

        boolean newBuild = !allowReplacement;
        Map<BlockPos, SchematicPrestateClearPlan.Entry> clearEntries = new HashMap<>();
        List<SchematicScaffoldFeasibility.ActionRequest> actions = new ArrayList<>();
        for (Map.Entry<BlockPos, PlannedCell> cell : planned.entrySet()) {
            CellObservation observed = world.observe(cell.getKey());
            if (observed == null || !observed.readable() || observed.protectedCell()) {
                return Candidate.rejected();
            }
            PlannedCell expectedCell = cell.getValue();
            boolean stateExact = observed.state().equals(expectedCell.state());
            boolean exact = stateExact && payloadExact(world, observed, expectedCell.payload());
            if (newBuild && !exact && !observed.state().isAir()
                    && !addClearEntry(clearEntries, cell.getKey(), observed,
                    SchematicPrestateClearPlan.Reason.FINAL_CONFLICT)) {
                return Candidate.rejected();
            }
            if (newBuild && observed.state().isAir() && observed.blockEntity() != null) {
                return Candidate.rejected();
            }
            if (!newBuild && stateExact && !exact) {
                return Candidate.rejected();
            }
            actions.add(new SchematicScaffoldFeasibility.ActionRequest(
                    cell.getKey(), expectedCell.state(), !exact,
                    payloadSemanticSha256(expectedCell.payload())));
        }

        Set<BlockPos> requiredAir = new HashSet<>();
        Set<BlockPos> clearance = new HashSet<>();
        for (SchematicBlueprint.Point point : blueprint.requiredAirCells()) {
            requiredAir.add(transformed(origin, point, rotation));
        }
        for (SchematicBlueprint.Point point : blueprint.actionClearanceCells()) {
            clearance.add(transformed(origin, point, rotation));
        }
        Set<BlockPos> allAir = new HashSet<>(requiredAir);
        allAir.addAll(clearance);
        for (BlockPos position : allAir) {
            CellObservation observed = world.observe(position);
            if (observed == null || !observed.readable() || observed.protectedCell()) {
                return Candidate.rejected();
            }
            if (!observed.state().isAir() || observed.blockEntity() != null) {
                if (!newBuild || !addClearEntry(clearEntries, position, observed,
                        requiredAir.contains(position)
                                ? SchematicPrestateClearPlan.Reason.REQUIRED_AIR
                                : SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE)) {
                    return Candidate.rejected();
                }
            }
        }

        if (newBuild) {
            for (SchematicScaffoldFeasibility.ActionRequest action : actions) {
                for (BlockPos position : VanillaPlacementRecipeResolver.footprint(
                        action.target(), action.desired())) {
                    if (planned.containsKey(position)) continue;
                    CellObservation observed = world.observe(position);
                    if (observed == null || !observed.readable() || observed.protectedCell()) {
                        return Candidate.rejected();
                    }
                    if ((!observed.state().isAir() || observed.blockEntity() != null)
                            && !addClearEntry(clearEntries, position, observed,
                            SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY)) {
                        return Candidate.rejected();
                    }
                }
            }
        }
        Map<BlockPos, SchematicPrestateClearPlan.Entry> speculativeScaffoldClears = new HashMap<>();
        SchematicScaffoldFeasibility.ObservationSource scaffoldView = position -> {
            CellObservation live = world.observe(position);
            if (clearEntries.containsKey(position)) return projectedAir(live);
            if (newBuild && live != null && live.readable() && !live.protectedCell()
                    && !live.state().isAir() && live.sturdyFaces().isEmpty()
                    && addClearEntry(speculativeScaffoldClears, position, live,
                    SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY)) {
                return projectedAir(live);
            }
            return live;
        };
        SchematicScaffoldFeasibility.Plan scaffold = SchematicScaffoldFeasibility.plan(
                scaffoldView, planned.keySet(), requiredAir, clearance, actions);
        if (!scaffold.feasible()) return Candidate.rejected();
        for (BlockPos position : scaffold.dirtPositions()) {
            SchematicPrestateClearPlan.Entry speculative = speculativeScaffoldClears.get(position);
            if (speculative == null) continue;
            SchematicPrestateClearPlan.Entry previous = clearEntries.putIfAbsent(position, speculative);
            if (previous != null && (!previous.expectedState().equals(speculative.expectedState())
                    || !previous.blockEntityContentSha256().equals(
                    speculative.blockEntityContentSha256())
                    || !previous.toolRequirement().equals(speculative.toolRequirement()))) {
                return Candidate.rejected();
            }
        }
        final SchematicPrestateClearPlan clearPlan;
        try {
            clearPlan = new SchematicPrestateClearPlan(new ArrayList<>(clearEntries.values()));
        } catch (RuntimeException invalid) {
            return Candidate.rejected();
        }
        for (SchematicPrestateClearPlan.Entry clear : clearPlan.entries()) {
            if (!world.removalNeighborStatesUnchanged(clear.position(), clear.expectedState())) {
                return Candidate.rejected();
            }
        }
        return Candidate.accepted(scaffold, clearPlan);
    }

    private static boolean addClearEntry(
            Map<BlockPos, SchematicPrestateClearPlan.Entry> entries,
            BlockPos requested,
            CellObservation observed,
            SchematicPrestateClearPlan.Reason reason) {
        if (entries == null || requested == null || observed == null || observed.state().isAir()
                || observed.protectedCell() || observed.destroySpeed() < 0.0F
                || !observed.state().getFluidState().isEmpty()
                || VanillaPlacementRecipeResolver.isUnboundedLivePropagation(observed.state())) {
            return false;
        }
        if (!entries.containsKey(requested)
                && entries.size() >= SchematicPrestateClearPlan.MAX_ENTRIES) {
            return false;
        }
        if (observed.state().hasBlockEntity() != (observed.blockEntity() != null)) {
            return false;
        }
        final String blockEntityHash;
        try {
            blockEntityHash = blockEntityContentSha256(observed.blockEntity());
        } catch (RuntimeException invalid) {
            return false;
        }
        SchematicPrestateClearPlan.Entry entry;
        try {
            entry = new SchematicPrestateClearPlan.Entry(requested, observed.state(),
                    blockEntityHash, FarmBreakToolRequirement.resolve(observed.state()), reason);
        } catch (RuntimeException invalid) {
            return false;
        }
        SchematicPrestateClearPlan.Entry previous = entries.putIfAbsent(entry.position(), entry);
        return previous == null
                || previous.expectedState().equals(entry.expectedState())
                && previous.blockEntityContentSha256().equals(entry.blockEntityContentSha256())
                && previous.toolRequirement().equals(entry.toolRequirement());
    }

    static String blockEntityContentSha256(BlockEntity blockEntity) {
        if (blockEntity == null) return "";
        HolderLookup.Provider registries = blockEntity.getLevel() == null
                ? RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)
                : blockEntity.getLevel().registryAccess();
        return blockEntityContentSha256(registries, blockEntity);
    }

    static String blockEntityContentSha256(
            HolderLookup.Provider registries, BlockEntity blockEntity) {
        return blockEntity == null ? ""
                : BlockEntityPayloadBridge.rawCanonicalTagSha256(
                        blockEntity.saveWithFullMetadata(Objects.requireNonNull(registries, "registries")));
    }

    private static CellObservation projectedAir(CellObservation observed) {
        if (observed == null) return null;
        return new CellObservation(observed.loaded(), observed.inWorldBounds(),
                observed.withinWorldBorder(),
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), null,
                observed.protectedCell(), false, Set.of(), 0.0F);
    }

    private static boolean payloadExact(
            WorldView world,
            CellObservation observed,
            BlockEntityPayloadBridge.Payload expected) {
        if (expected == null) {
            // An exact state with a live BE but no reviewed payload is foreign to this build.
            return !observed.state().hasBlockEntity() && observed.blockEntity() == null;
        }
        if (!observed.state().hasBlockEntity()) return false;
        if (!payloadSafe(expected)) return false;
        return world.verifyPayload(observed, expected);
    }

    private static boolean payloadSafe(BlockEntityPayloadBridge.Payload payload) {
        try {
            return BlockEntityPayloadBridge.safe(
                    BlockEntityPayloadBridge.requireAdapter(payload), payload);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String payloadSemanticSha256(BlockEntityPayloadBridge.Payload payload) {
        return payload == null ? null : BlockEntityPayloadBridge.semanticPayloadSha256(payload);
    }

    static BlockPos transformed(
            BlockPos origin, SchematicBlueprint.Point point, String rotation) {
        BlockPos relative = new BlockPos(point.x(), point.y(), point.z());
        return origin.offset(SchematicBuildTask.rotate(relative, rotation));
    }

    static BlockState rotateState(BlockState state, String rotation) {
        return switch (rotation) {
            case "NORTH" -> state;
            case "EAST" -> state.rotate(Rotation.CLOCKWISE_90);
            case "SOUTH" -> state.rotate(Rotation.CLOCKWISE_180);
            case "WEST" -> state.rotate(Rotation.COUNTERCLOCKWISE_90);
            default -> throw new IllegalArgumentException("invalid cardinal rotation");
        };
    }

    private static SchematicBlueprint.CardinalRotation cardinalRotation(String rotation) {
        return SchematicBlueprint.CardinalRotation.valueOf(rotation);
    }

    static BlockState stateOf(SchematicBlueprint.Cell cell) {
        ResourceLocation id = ResourceLocation.tryParse(cell.blockId());
        if (id == null) throw new IllegalArgumentException("invalid reviewed block id");
        Block block = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        if (block == null || !id.equals(BuiltInRegistries.BLOCK.getKey(block))) {
            throw new IllegalArgumentException("unregistered reviewed block id");
        }
        BlockState state = block.defaultBlockState();
        for (Map.Entry<String, String> propertyValue : cell.properties().entrySet()) {
            Property<?> property = block.getStateDefinition().getProperty(propertyValue.getKey());
            if (property == null) throw new IllegalArgumentException("unregistered reviewed property");
            state = setProperty(state, property, propertyValue.getValue());
        }
        return state;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState setProperty(BlockState state, Property<?> property, String value) {
        Optional<?> parsed = property.getValue(value);
        if (parsed.isEmpty()) throw new IllegalArgumentException("invalid reviewed property value");
        return state.setValue((Property) property, (Comparable) parsed.get());
    }

    public record Offset(int x, int z) {
        int distanceSquared() { return x * x + z * z; }

        int radius() { return Math.max(Math.abs(x), Math.abs(z)); }
    }

    private record PlannedCell(
            BlockState state,
            BlockEntityPayloadBridge.Payload payload) {
    }

    private record Candidate(
            boolean safe,
            BlockPos savedAnchor,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            SchematicPrestateClearPlan prestateClearPlan) {
        static Candidate accepted(
                SchematicScaffoldFeasibility.Plan scaffoldPlan,
                SchematicPrestateClearPlan prestateClearPlan) {
            return new Candidate(true, null, scaffoldPlan, prestateClearPlan);
        }

        static Candidate rejected() {
            return new Candidate(false, null, SchematicScaffoldFeasibility.Plan.none(),
                    SchematicPrestateClearPlan.none());
        }

        static Candidate saved(BlockPos anchor) {
            return new Candidate(false, anchor.immutable(), SchematicScaffoldFeasibility.Plan.none(),
                    SchematicPrestateClearPlan.none());
        }
    }

    private static final class LiveWorldView implements WorldView {
        private final ServerLevel level;
        private final EllieGPSAccess waypointAccess;
        private final PlayerPlacedBlockStore protectionStore;
        private final String dimensionId;
        private final boolean requireWaypointContext;
        private final boolean allowSoftProtection;

        private LiveWorldView(
                ServerLevel level,
                EllieGPSAccess waypointAccess,
                PlayerPlacedBlockStore protectionStore) {
            this.level = Objects.requireNonNull(level, "level");
            this.waypointAccess = waypointAccess;
            this.protectionStore = protectionStore;
            this.dimensionId = level.dimension().location().toString();
            this.requireWaypointContext = true;
            this.allowSoftProtection = false;
        }

        private LiveWorldView(
                ServerLevel level,
                EllieGPSAccess waypointAccess,
                PlayerPlacedBlockStore protectionStore,
                boolean requireWaypointContext,
                boolean allowSoftProtection) {
            this.level = Objects.requireNonNull(level, "level");
            this.waypointAccess = waypointAccess;
            this.protectionStore = protectionStore;
            this.dimensionId = level.dimension().location().toString();
            this.requireWaypointContext = requireWaypointContext;
            this.allowSoftProtection = allowSoftProtection;
        }

        @Override
        public void assertServerThread() {
            MinecraftServer server = level.getServer();
            if (server == null || !server.isSameThread()) {
                throw new IllegalStateException("schematic site selection must run on the server thread");
            }
        }

        @Override
        public boolean contextAvailable() {
            return protectionStore != null
                    && PlayerPlacedBlockStore.get() == protectionStore
                    && (!requireWaypointContext
                    || waypointAccess != null && waypointAccess.isUsable());
        }

        @Override
        public int surfaceY(int x, int z) {
            assertServerThread();
            return level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        }

        @Override
        public CellObservation observe(BlockPos requested) {
            assertServerThread();
            BlockPos position = requested.immutable();
            boolean inBounds = level.isInWorldBounds(position);
            boolean loaded = inBounds && level.isLoaded(position);
            boolean withinBorder = inBounds && level.getWorldBorder().isWithinBounds(position);
            if (!loaded || !withinBorder) {
                return new CellObservation(
                        loaded, inBounds, withinBorder,
                        net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState(),
                        null, true, false);
            }
            BlockState state = level.getBlockState(position);
            BlockEntity blockEntity = level.getBlockEntity(position);
            PlayerPlacedBlockStore.ProtectionLevel protection =
                    protectionStore.protectionLevel(dimensionId, position);
            boolean protectedCell = protection == PlayerPlacedBlockStore.ProtectionLevel.HARD
                    || protection == PlayerPlacedBlockStore.ProtectionLevel.SOFT
                    && !allowSoftProtection;
            EnumSet<Direction> sturdyFaces = EnumSet.noneOf(Direction.class);
            if (state.getFluidState().isEmpty()) {
                for (Direction face : Direction.values()) {
                    if (state.isFaceSturdy(level, position, face)) sturdyFaces.add(face);
                }
            }
            return new CellObservation(true, true, true, state, blockEntity, protectedCell,
                    sturdyFaces.contains(Direction.UP), sturdyFaces,
                    state.getDestroySpeed(level, position));
        }

        @Override
        public boolean savedStructureAt(BlockPos navigationAnchor) {
            assertServerThread();
            if (waypointAccess == null) return false;
            WaypointRecord record = waypointAccess.byPosition(dimensionId, navigationAnchor);
            return record != null && (WaypointTypes.IN_PROGRESS_BUILD.equals(record.type)
                    || WaypointTypes.MY_STRUCTURE.equals(record.type));
        }

        @Override
        public boolean removalNeighborStatesUnchanged(BlockPos target, BlockState expected) {
            assertServerThread();
            return target != null && expected != null
                    && level.getBlockState(target).equals(expected)
                    && VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                            level, target, level::isLoaded);
        }
    }
}
