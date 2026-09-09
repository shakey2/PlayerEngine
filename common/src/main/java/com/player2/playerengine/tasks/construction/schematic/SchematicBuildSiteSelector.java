package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.elliegps.EllieGPSAccess;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.schematics.SchematicCatalogEntry;
import com.player2.playerengine.structureprotection.PlayerPlacedBlockStore;
import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Bounded, deterministic preflight selector for a new reviewed build. */
public final class SchematicBuildSiteSelector {
    public static final int MIN_RADIUS = 2;
    public static final int MAX_RADIUS = 8;
    public static final int MAX_CANDIDATES = 256;
    static final int MAX_DIAGNOSTIC_DETAIL_CHARS = 128;
    static final int MAX_DIAGNOSTIC_SUMMARY_CHARS = 2048;

    private SchematicBuildSiteSelector() {}

    public enum Status {
        SELECTED,
        NO_SAFE_SITE,
        CONTEXT_UNAVAILABLE,
        UNSUPPORTED_ROTATION
    }

    /** Permanent typed selector rejection category; no log text or exception is retained. */
    public enum RejectionReason {
        PAYLOAD_UNSAFE,
        ROTATED_PAYLOAD_UNSAFE,
        DUPLICATE_TARGET,
        FINAL_UNREADABLE,
        FINAL_PROTECTED,
        FINAL_CLEAR_UNSAFE,
        AIR_BLOCK_ENTITY,
        REPLACEMENT_PAYLOAD_MISMATCH,
        AIR_CONSTRAINT_UNREADABLE,
        AIR_CONSTRAINT_PROTECTED,
        AIR_CONSTRAINT_CLEAR_UNSAFE,
        FOOTPRINT_UNREADABLE,
        FOOTPRINT_PROTECTED,
        FOOTPRINT_CLEAR_UNSAFE,
        SCAFFOLD_UNAVAILABLE,
        CLEAR_PLAN_CONFLICT,
        CLEAR_PLAN_INVALID,
        NEIGHBOR_STATE_MUTATION,
        REMOVAL_CLOSURE_UNSAFE;

        String token() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum NextAction {
        NONE,
        RETRY_DIFFERENT_SITE,
        REVIEW_PROTECTION,
        REVIEW_PAYLOAD,
        REVIEW_WORLD_PHYSICS
    }

    /** Bounded, typed selector evidence retained for the caller and model-facing adapter. */
    public record SelectionDiagnostics(
            RejectionReason dominantCategory,
            Map<RejectionReason, Integer> histogram,
            Map<RejectionReason, String> representatives,
            NextAction allowedNextAction) {
        public SelectionDiagnostics {
            histogram = boundedHistogram(histogram);
            representatives = boundedRepresentatives(representatives);
            if (dominantCategory != null
                    && histogram.getOrDefault(dominantCategory, 0) <= 0) {
                throw new IllegalArgumentException("dominant rejection is absent from histogram");
            }
            if (dominantCategory == null && !histogram.isEmpty()) {
                throw new IllegalArgumentException("selector histogram lacks a dominant category");
            }
            for (RejectionReason reason : representatives.keySet()) {
                if (!histogram.containsKey(reason)) {
                    throw new IllegalArgumentException(
                            "selector representative lacks a histogram category");
                }
            }
            allowedNextAction = Objects.requireNonNull(allowedNextAction, "allowed next action");
        }

        public static SelectionDiagnostics empty() {
            return new SelectionDiagnostics(null, Map.of(), Map.of(), NextAction.NONE);
        }

        public RejectionReason dominantRejectionCategory() {
            return dominantCategory;
        }

        public Map<RejectionReason, Integer> rejectionHistogram() {
            return histogram;
        }

        private static Map<RejectionReason, Integer> boundedHistogram(
                Map<RejectionReason, Integer> source) {
            if (source == null || source.isEmpty()) return Map.of();
            EnumMap<RejectionReason, Integer> copy = new EnumMap<>(RejectionReason.class);
            int total = 0;
            for (Map.Entry<RejectionReason, Integer> item : source.entrySet()) {
                RejectionReason reason = Objects.requireNonNull(item.getKey(), "histogram category");
                int count = Objects.requireNonNull(item.getValue(), "histogram count");
                if (count <= 0 || count > MAX_CANDIDATES || total > MAX_CANDIDATES - count) {
                    throw new IllegalArgumentException("selector histogram is out of bounds");
                }
                total += count;
                copy.put(reason, count);
            }
            return Collections.unmodifiableMap(copy);
        }

        private static Map<RejectionReason, String> boundedRepresentatives(
                Map<RejectionReason, String> source) {
            if (source == null || source.isEmpty()) return Map.of();
            EnumMap<RejectionReason, String> copy = new EnumMap<>(RejectionReason.class);
            for (Map.Entry<RejectionReason, String> item : source.entrySet()) {
                RejectionReason reason = Objects.requireNonNull(item.getKey(), "representative category");
                String detail = item.getValue();
                if (detail == null || detail.isBlank()) continue;
                copy.put(reason, bounded(detail, MAX_DIAGNOSTIC_DETAIL_CHARS));
            }
            return Collections.unmodifiableMap(copy);
        }
    }

    public record Selection(
            Status status,
            BlockPos origin,
            String rotationToken,
            BlockPos collisionAnchor,
            int candidatesInspected,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            SchematicPrestateClearPlan prestateClearPlan,
            SelectionDiagnostics diagnostics) {
        public Selection {
            status = Objects.requireNonNull(status, "status");
            origin = origin == null ? null : origin.immutable();
            rotationToken = rotationToken == null ? "NORTH" : rotationToken;
            collisionAnchor = collisionAnchor == null ? null : collisionAnchor.immutable();
            scaffoldPlan = scaffoldPlan == null
                    ? SchematicScaffoldFeasibility.Plan.none() : scaffoldPlan;
            prestateClearPlan = prestateClearPlan == null
                    ? SchematicPrestateClearPlan.none() : prestateClearPlan;
            diagnostics = diagnostics == null ? SelectionDiagnostics.empty() : diagnostics;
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
                    SchematicScaffoldFeasibility.Plan.none(), SchematicPrestateClearPlan.none(),
                    SelectionDiagnostics.empty());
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

        public Selection(
                Status status,
                BlockPos origin,
                String rotationToken,
                BlockPos collisionAnchor,
                int candidatesInspected,
                SchematicScaffoldFeasibility.Plan scaffoldPlan,
                SchematicPrestateClearPlan prestateClearPlan) {
            this(status, origin, rotationToken, collisionAnchor, candidatesInspected, scaffoldPlan,
                    prestateClearPlan, SelectionDiagnostics.empty());
        }

        public boolean selected() {
            return status == Status.SELECTED && origin != null;
        }

        public RejectionReason dominantRejectionCategory() {
            return diagnostics.dominantCategory();
        }

        public Map<RejectionReason, Integer> rejectionHistogram() {
            return diagnostics.histogram();
        }

        public NextAction allowedNextAction() {
            return diagnostics.allowedNextAction();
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

        /** Production removal preflight; executable fixtures may leave ordinary clears accepted. */
        default boolean removalNeighborStatesUnchanged(BlockPos target, BlockState expected) {
            return true;
        }

        /** Complete finite closure proof; production overrides this with native staged physics. */
        default boolean removalClosureNeighborStatesUnchanged(
                SchematicPrestateClearPlan.RemovalClosure closure) {
            if (closure == null || closure.orderedMembers().isEmpty()) return false;
            for (SchematicPrestateClearPlan.RemovalMember member : closure.orderedMembers()) {
                if (!removalNeighborStatesUnchanged(
                        member.position(), member.expectedState())) return false;
            }
            return true;
        }

        /** Read-only proof that a final state remains exact after one temporary support is removed. */
        default boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            return false;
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
        EnumMap<RejectionReason, Integer> rejectionCounts = new EnumMap<>(RejectionReason.class);
        EnumMap<RejectionReason, String> representatives = new EnumMap<>(RejectionReason.class);
        for (Offset offset : candidateOffsets()) {
            if (inspected >= MAX_CANDIDATES) break;
            int x = botPosition.getX() + offset.x();
            int z = botPosition.getZ() + offset.z();
            // The build request owns the decision to remodel this environment. Keep the bounded
            // horizontal search, but never replace an underground/interior intent with heightmap Y.
            BlockPos origin = new BlockPos(x, botPosition.getY(), z);
            inspected++;
            Candidate candidate;
            try {
                candidate = inspect(world, entry, origin, rotation, false);
            } catch (RuntimeException unavailable) {
                return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, inspected);
            }
            if (!candidate.safe() && candidate.rejectionReason() != null) {
                rejectionCounts.merge(candidate.rejectionReason(), 1, Integer::sum);
                String representative = "candidate=" + offset.x() + "/0/" + offset.z();
                if (!candidate.rejectionDetail().isEmpty()) {
                    representative += ";" + candidate.rejectionDetail();
                }
                representatives.putIfAbsent(candidate.rejectionReason(),
                        bounded(representative, MAX_DIAGNOSTIC_DETAIL_CHARS));
            }
            if (candidate.safe()) {
                return new Selection(Status.SELECTED, origin, rotation, null, inspected,
                        candidate.scaffoldPlan(), candidate.prestateClearPlan(),
                        diagnostics(rejectionCounts, representatives));
            }
        }
        return new Selection(Status.NO_SAFE_SITE, null, rotation, null, inspected,
                SchematicScaffoldFeasibility.Plan.none(),
                SchematicPrestateClearPlan.none(), diagnostics(rejectionCounts, representatives));
    }

    private static SelectionDiagnostics diagnostics(
            Map<RejectionReason, Integer> counts,
            Map<RejectionReason, String> representatives) {
        RejectionReason dominant = null;
        int dominantCount = 0;
        for (RejectionReason reason : RejectionReason.values()) {
            int count = counts.getOrDefault(reason, 0);
            if (count > dominantCount) {
                dominant = reason;
                dominantCount = count;
            }
        }
        NextAction next;
        if (dominant == null) {
            next = NextAction.NONE;
        } else {
            next = switch (dominant) {
                case PAYLOAD_UNSAFE, ROTATED_PAYLOAD_UNSAFE, REPLACEMENT_PAYLOAD_MISMATCH ->
                        NextAction.REVIEW_PAYLOAD;
                case FINAL_PROTECTED, AIR_CONSTRAINT_PROTECTED, FOOTPRINT_PROTECTED ->
                        NextAction.REVIEW_PROTECTION;
                case NEIGHBOR_STATE_MUTATION, REMOVAL_CLOSURE_UNSAFE ->
                        NextAction.REVIEW_WORLD_PHYSICS;
                default -> NextAction.RETRY_DIFFERENT_SITE;
            };
        }
        return new SelectionDiagnostics(dominant, counts, representatives, next);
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
        return inspectLiveCandidate(level, entry, origin, rotationToken, true);
    }

    /** Exact live-world new-build candidate proof used by loader GameTests. */
    public static Selection inspectBuildCandidate(
            ServerLevel level,
            SchematicCatalogEntry entry,
            BlockPos origin,
            String rotationToken) {
        return inspectLiveCandidate(level, entry, origin, rotationToken, false);
    }

    private static Selection inspectLiveCandidate(
            ServerLevel level,
            SchematicCatalogEntry entry,
            BlockPos origin,
            String rotationToken,
            boolean allowReplacement) {
        return inspectCandidate(level == null ? null : new LiveWorldView(
                level, null, PlayerPlacedBlockStore.get(), false, true),
                entry, origin, rotationToken, allowReplacement);
    }

    static Selection inspectFixed(
            WorldView world, SchematicCatalogEntry entry, BlockPos origin, String rotationToken) {
        return inspectCandidate(world, entry, origin, rotationToken, true);
    }

    private static Selection inspectCandidate(
            WorldView world, SchematicCatalogEntry entry, BlockPos origin,
            String rotationToken, boolean allowReplacement) {
        if (world == null || entry == null || origin == null || rotationToken == null) {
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
        world.assertServerThread();
        if (!world.contextAvailable()) {
            return new Selection(Status.CONTEXT_UNAVAILABLE, null, rotation, null, 0);
        }
        try {
            Candidate candidate = inspect(world, entry, origin, rotation, allowReplacement);
            EnumMap<RejectionReason, Integer> counts = new EnumMap<>(RejectionReason.class);
            EnumMap<RejectionReason, String> representatives = new EnumMap<>(RejectionReason.class);
            if (!candidate.safe() && candidate.rejectionReason() != null) {
                counts.put(candidate.rejectionReason(), 1);
                representatives.put(candidate.rejectionReason(),
                        bounded(candidate.rejectionDetail(), MAX_DIAGNOSTIC_DETAIL_CHARS));
            }
            SelectionDiagnostics diagnostics = diagnostics(counts, representatives);
            return candidate.safe()
                    ? new Selection(Status.SELECTED, origin, rotation, null, 1,
                    candidate.scaffoldPlan(), candidate.prestateClearPlan(), diagnostics)
                    : new Selection(Status.NO_SAFE_SITE, null, rotation, null, 1,
                    SchematicScaffoldFeasibility.Plan.none(),
                    SchematicPrestateClearPlan.none(), diagnostics);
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
            boolean allowReplacement) {
        SchematicBlueprint blueprint = entry.blueprint();
        Map<BlockPos, PlannedCell> planned = new HashMap<>();
        for (SchematicBlueprint.Cell cell : blueprint.cells()) {
            BlockPos target = transformed(origin, cell.position(), rotation);
            BlockState expected = rotateState(stateOf(cell), rotation);
            BlockEntityPayloadBridge.Payload payload = cell.blockEntityPayload();
            if (payload != null) {
                if (!payloadSafe(payload)) {
                    return Candidate.rejected(RejectionReason.PAYLOAD_UNSAFE,
                            observationDetail(origin, target, expected, null));
                }
                payload = BlockEntityPayloadBridge.rotate(
                        payload, cardinalRotation(rotation));
                if (!payloadSafe(payload)) {
                    return Candidate.rejected(RejectionReason.ROTATED_PAYLOAD_UNSAFE,
                            observationDetail(origin, target, expected, null));
                }
            }
            if (planned.putIfAbsent(target, new PlannedCell(expected, payload)) != null) {
                return Candidate.rejected(RejectionReason.DUPLICATE_TARGET,
                        observationDetail(origin, target, expected, null));
            }
        }

        boolean newBuild = !allowReplacement;
        Map<BlockPos, SchematicPrestateClearPlan.Entry> clearEntries = new HashMap<>();
        List<SchematicScaffoldFeasibility.ActionRequest> actions = new ArrayList<>();
        for (Map.Entry<BlockPos, PlannedCell> cell : planned.entrySet()) {
            CellObservation observed = world.observe(cell.getKey());
            if (observed == null || !observed.readable()) {
                return Candidate.rejected(RejectionReason.FINAL_UNREADABLE,
                        observationDetail(origin, cell.getKey(), null, observed));
            }
            if (observed.protectedCell()) {
                return Candidate.rejected(RejectionReason.FINAL_PROTECTED,
                        observationDetail(origin, cell.getKey(), null, observed));
            }
            PlannedCell expectedCell = cell.getValue();
            boolean stateExact = observed.state().equals(expectedCell.state());
            boolean exact = stateExact && payloadExact(world, observed, expectedCell.payload());
            if (newBuild && !exact && !observed.state().isAir()
                    && !addClearEntry(clearEntries, cell.getKey(), observed,
                    SchematicPrestateClearPlan.Reason.FINAL_CONFLICT)) {
                return Candidate.rejected(RejectionReason.FINAL_CLEAR_UNSAFE,
                        clearRejectionDetail(origin, cell.getKey(), observed, clearEntries));
            }
            if (newBuild && observed.state().isAir() && observed.blockEntity() != null) {
                return Candidate.rejected(RejectionReason.AIR_BLOCK_ENTITY,
                        observationDetail(origin, cell.getKey(), null, observed));
            }
            if (!newBuild && stateExact && !exact) {
                return Candidate.rejected(RejectionReason.REPLACEMENT_PAYLOAD_MISMATCH,
                        observationDetail(origin, cell.getKey(), null, observed));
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
            if (observed == null || !observed.readable()) {
                return Candidate.rejected(RejectionReason.AIR_CONSTRAINT_UNREADABLE,
                        observationDetail(origin, position, null, observed));
            }
            if (observed.protectedCell()) {
                return Candidate.rejected(RejectionReason.AIR_CONSTRAINT_PROTECTED,
                        observationDetail(origin, position, null, observed));
            }
            if (!observed.state().isAir() || observed.blockEntity() != null) {
                if (!newBuild || !addClearEntry(clearEntries, position, observed,
                        requiredAir.contains(position)
                                ? SchematicPrestateClearPlan.Reason.REQUIRED_AIR
                                : SchematicPrestateClearPlan.Reason.ACTION_CLEARANCE)) {
                    return Candidate.rejected(RejectionReason.AIR_CONSTRAINT_CLEAR_UNSAFE,
                            clearRejectionDetail(origin, position, observed, clearEntries));
                }
            }
        }

        if (newBuild) {
            for (SchematicScaffoldFeasibility.ActionRequest action : actions) {
                for (BlockPos position : VanillaPlacementRecipeResolver.footprint(
                        action.target(), action.desired())) {
                    if (planned.containsKey(position)) continue;
                    CellObservation observed = world.observe(position);
                    if (observed == null || !observed.readable()) {
                        return Candidate.rejected(RejectionReason.FOOTPRINT_UNREADABLE,
                                observationDetail(origin, position, null, observed));
                    }
                    if (observed.protectedCell()) {
                        return Candidate.rejected(RejectionReason.FOOTPRINT_PROTECTED,
                                observationDetail(origin, position, null, observed));
                    }
                    if ((!observed.state().isAir() || observed.blockEntity() != null)
                            && !addClearEntry(clearEntries, position, observed,
                            SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY)) {
                        return Candidate.rejected(RejectionReason.FOOTPRINT_CLEAR_UNSAFE,
                                clearRejectionDetail(origin, position, observed, clearEntries));
                    }
                }
            }
        }
        Map<BlockPos, SchematicPrestateClearPlan.Entry> speculativeScaffoldClears = new HashMap<>();
        SchematicScaffoldFeasibility.ObservationSource scaffoldView =
                new SchematicScaffoldFeasibility.ObservationSource() {
            @Override
            public CellObservation observe(BlockPos position) {
                CellObservation live = world.observe(position);
                if (clearEntries.containsKey(position)) return projectedAir(live);
                if (newBuild && live != null && live.readable() && !live.protectedCell()
                        && !live.state().isAir() && live.sturdyFaces().isEmpty()
                        && addClearEntry(speculativeScaffoldClears, position, live,
                        SchematicPrestateClearPlan.Reason.SCAFFOLD_SECONDARY)) {
                    return projectedAir(live);
                }
                return live;
            }

            @Override
            public boolean finalStateSurvivesSupportRemoval(
                    BlockPos dependent, BlockState desired, BlockPos support) {
                return world.finalStateSurvivesSupportRemoval(dependent, desired, support);
            }
        };
        SchematicScaffoldFeasibility.Plan scaffold = SchematicScaffoldFeasibility.plan(
                scaffoldView, planned.keySet(), requiredAir, clearance, actions);
        if (!scaffold.feasible()) {
            return Candidate.rejected(RejectionReason.SCAFFOLD_UNAVAILABLE,
                    "origin=0/0/0;status=" + scaffold.status().name().toLowerCase(Locale.ROOT));
        }
        for (BlockPos position : scaffold.dirtPositions()) {
            SchematicPrestateClearPlan.Entry speculative = speculativeScaffoldClears.get(position);
            if (speculative == null) continue;
            SchematicPrestateClearPlan.Entry previous = clearEntries.putIfAbsent(position, speculative);
            if (previous != null && (!previous.expectedState().equals(speculative.expectedState())
                    || !previous.blockEntityContentSha256().equals(
                    speculative.blockEntityContentSha256())
                    || !previous.toolRequirement().equals(speculative.toolRequirement()))) {
                return Candidate.rejected(RejectionReason.CLEAR_PLAN_CONFLICT,
                        observationDetail(origin, position, speculative.expectedState(), null));
            }
        }
        RemovalPlanResult removal = buildRemovalPlan(world, origin, clearEntries);
        if (!removal.admitted()) {
            return Candidate.rejected(removal.rejectionReason(), removal.detail());
        }
        return Candidate.accepted(scaffold, removal.plan());
    }

    /**
     * Builds only the reviewed finite closure families. A double plant expands to its exact mate
     * under the same bounded clear authority; attachment supports become edges only when the
     * support is independently present in the explicit clear set.
     */
    private static RemovalPlanResult buildRemovalPlan(
            WorldView world,
            BlockPos origin,
            Map<BlockPos, SchematicPrestateClearPlan.Entry> clearEntries) {
        try {
            Map<BlockPos, SchematicPrestateClearPlan.Entry> entries = new HashMap<>(clearEntries);
            Map<BlockPos, List<VanillaPlacementRecipeResolver.RemovalDependencyHint>> hints = new HashMap<>();
            ArrayList<BlockPos> pending = new ArrayList<>(entries.keySet());
            Set<BlockPos> analyzed = new HashSet<>();
            for (int cursor = 0; cursor < pending.size(); cursor++) {
                BlockPos position = pending.get(cursor);
                if (!analyzed.add(position)) continue;
                CellObservation observation = world.observe(position);
                if (observation == null || !observation.readable() || observation.protectedCell()) {
                    return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                            observationDetail(origin, position, null, observation));
                }
                if (!entryMatchesObservation(entries.get(position), observation)) {
                    return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                            observationDetail(origin, position, entries.get(position).expectedState(), observation));
                }
                List<VanillaPlacementRecipeResolver.RemovalDependencyHint> dependencies =
                        VanillaPlacementRecipeResolver.removalDependencyHints(position, observation.state());
                hints.put(position, dependencies);
                for (VanillaPlacementRecipeResolver.RemovalDependencyHint dependency : dependencies) {
                    if (dependency.family()
                            != SchematicPrestateClearPlan.ClosureFamily.DOUBLE_PLANT) continue;
                    CellObservation dependentObservation = world.observe(dependency.dependent());
                    CellObservation prerequisiteObservation = world.observe(dependency.prerequisite());
                    if (!validDoublePlantPair(dependency, dependentObservation,
                            prerequisiteObservation)) {
                        return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                observationDetail(origin, position, observation.state(), observation)
                                        + ";cause=double_plant_pair_invalid");
                    }
                    SchematicPrestateClearPlan.Reason reason = entries.get(position).reason();
                    for (Map.Entry<BlockPos, CellObservation> pair : List.of(
                            Map.entry(dependency.dependent(), dependentObservation),
                            Map.entry(dependency.prerequisite(), prerequisiteObservation))) {
                        boolean newlyAdded = !entries.containsKey(pair.getKey());
                        if (!addClearEntry(entries, pair.getKey(), pair.getValue(), reason)
                                || !entryMatchesObservation(entries.get(pair.getKey()), pair.getValue())) {
                            return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                    observationDetail(origin, pair.getKey(), null, pair.getValue())
                                            + ";cause=double_plant_expansion_rejected");
                        }
                        if (newlyAdded) pending.add(pair.getKey());
                    }
                }
            }

            Set<BlockPos> visited = new HashSet<>();
            ArrayList<SchematicPrestateClearPlan.RemovalClosure> closures = new ArrayList<>();
            for (SchematicPrestateClearPlan.Entry entry : entries.values()) {
                if (!visited.add(entry.position())) continue;
                Set<BlockPos> component = new HashSet<>();
                component.add(entry.position());
                SchematicPrestateClearPlan.ClosureFamily family =
                        SchematicPrestateClearPlan.ClosureFamily.SINGLETON;
                ArrayList<VanillaPlacementRecipeResolver.RemovalDependencyHint> componentEdges =
                        new ArrayList<>();
                ArrayList<BlockPos> queue = new ArrayList<>();
                queue.add(entry.position());
                for (int cursor = 0; cursor < queue.size(); cursor++) {
                    BlockPos current = queue.get(cursor);
                    for (VanillaPlacementRecipeResolver.RemovalDependencyHint dependency
                            : hints.getOrDefault(current, List.of())) {
                        if (!entries.containsKey(dependency.dependent())
                                || !entries.containsKey(dependency.prerequisite())) continue;
                        if (family != SchematicPrestateClearPlan.ClosureFamily.SINGLETON
                                && family != dependency.family()) {
                            return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                    "closure_family_conflict");
                        }
                        family = dependency.family();
                        if (component.add(dependency.dependent())) queue.add(dependency.dependent());
                        if (component.add(dependency.prerequisite())) queue.add(dependency.prerequisite());
                        if (component.size() > SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS) {
                            return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                    "closure_member_cap");
                        }
                        if (!componentEdges.contains(dependency)) componentEdges.add(dependency);
                    }
                    for (Map.Entry<BlockPos, List<VanillaPlacementRecipeResolver.RemovalDependencyHint>>
                            other : hints.entrySet()) {
                        for (VanillaPlacementRecipeResolver.RemovalDependencyHint dependency : other.getValue()) {
                            if ((!component.contains(dependency.dependent())
                                    && !component.contains(dependency.prerequisite()))
                                    || !entries.containsKey(dependency.dependent())
                                    || !entries.containsKey(dependency.prerequisite())) continue;
                            if (family != SchematicPrestateClearPlan.ClosureFamily.SINGLETON
                                    && family != dependency.family()) {
                                return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                        "closure_family_conflict");
                            }
                            family = dependency.family();
                            if (component.add(dependency.dependent())) queue.add(dependency.dependent());
                            if (component.add(dependency.prerequisite())) queue.add(dependency.prerequisite());
                            if (component.size() > SchematicPrestateClearPlan.MAX_CLOSURE_MEMBERS) {
                                return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                                        "closure_member_cap");
                            }
                            if (!componentEdges.contains(dependency)) componentEdges.add(dependency);
                        }
                    }
                }
                visited.addAll(component);
                ArrayList<SchematicPrestateClearPlan.Entry> memberEntries = new ArrayList<>();
                for (BlockPos position : component) memberEntries.add(entries.get(position));
                SchematicPrestateClearPlan.ClosureFamily resolvedFamily = family;
                List<SchematicPrestateClearPlan.RemovalDependency> edges =
                        componentEdges.stream().map(dependency -> {
                            String dependent = SchematicPrestateClearPlan.RemovalClosure.memberId(
                                    resolvedFamily, dependency.dependent());
                            String prerequisite = SchematicPrestateClearPlan.RemovalClosure.memberId(
                                    resolvedFamily, dependency.prerequisite());
                            return new SchematicPrestateClearPlan.RemovalDependency(
                                    dependent, prerequisite);
                        }).toList();
                closures.add(resolvedFamily == SchematicPrestateClearPlan.ClosureFamily.SINGLETON
                        ? SchematicPrestateClearPlan.RemovalClosure.singleton(memberEntries.get(0))
                        : SchematicPrestateClearPlan.RemovalClosure.create(resolvedFamily, memberEntries, edges));
            }
            SchematicPrestateClearPlan plan = new SchematicPrestateClearPlan(
                    new ArrayList<>(entries.values()), closures);
            for (SchematicPrestateClearPlan.RemovalClosure closure : plan.closures()) {
                if (!world.removalClosureNeighborStatesUnchanged(closure)) {
                    SchematicPrestateClearPlan.RemovalMember member =
                            closure.orderedMembers().get(0);
                    return RemovalPlanResult.rejected(RejectionReason.NEIGHBOR_STATE_MUTATION,
                            observationDetail(origin, member.position(), member.expectedState(), null));
                }
            }
            return RemovalPlanResult.accepted(plan);
        } catch (RuntimeException invalid) {
            return RemovalPlanResult.rejected(RejectionReason.REMOVAL_CLOSURE_UNSAFE,
                    "clear_count=" + clearEntries.size());
        }
    }

    private static boolean entryMatchesObservation(
            SchematicPrestateClearPlan.Entry expected,
            CellObservation observed) {
        if (expected == null || observed == null || !observed.readable()
                || !expected.expectedState().equals(observed.state())
                || observed.state().hasBlockEntity() != (observed.blockEntity() != null)) {
            return false;
        }
        try {
            return expected.blockEntityContentSha256().equals(
                    blockEntityContentSha256(observed.blockEntity()));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean validDoublePlantPair(
            VanillaPlacementRecipeResolver.RemovalDependencyHint dependency,
            CellObservation dependent,
            CellObservation prerequisite) {
        if (dependent == null || prerequisite == null
                || !dependent.readable() || !prerequisite.readable()
                || dependent.protectedCell() || prerequisite.protectedCell()
                || !dependency.dependent().equals(dependency.prerequisite().above())) {
            return false;
        }
        BlockState upper = dependent.state();
        BlockState lower = prerequisite.state();
        return upper.getBlock() instanceof DoublePlantBlock
                && lower.getBlock() == upper.getBlock()
                && upper.hasProperty(DoublePlantBlock.HALF)
                && lower.hasProperty(DoublePlantBlock.HALF)
                && upper.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.UPPER
                && lower.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER
                && !upper.isAir() && !lower.isAir()
                && upper.hasBlockEntity() == (dependent.blockEntity() != null)
                && lower.hasBlockEntity() == (prerequisite.blockEntity() != null);
    }

    private static String clearRejectionDetail(
            BlockPos origin,
            BlockPos position,
            CellObservation observed,
            Map<BlockPos, SchematicPrestateClearPlan.Entry> entries) {
        String cause;
        if (observed == null) {
            cause = "missing_observation";
        } else if (observed.state().isAir()) {
            cause = "air";
        } else if (observed.protectedCell()) {
            cause = "protected";
        } else if (observed.destroySpeed() < 0.0F) {
            cause = "unbreakable";
        } else if (!observed.state().getFluidState().isEmpty()) {
            cause = "fluid";
        } else if (VanillaPlacementRecipeResolver.isUnboundedLivePropagation(observed.state())) {
            cause = "live_propagation";
        } else if (entries != null && !entries.containsKey(position)
                && entries.size() >= SchematicPrestateClearPlan.MAX_ENTRIES) {
            cause = "clear_cap";
        } else if (observed.state().hasBlockEntity() != (observed.blockEntity() != null)) {
            cause = "block_entity_presence";
        } else {
            cause = "receipt_or_duplicate_conflict";
        }
        return bounded(observationDetail(origin, position, null, observed)
                + ";cause=" + cause + ";clear_count=" + (entries == null ? -1 : entries.size()),
                MAX_DIAGNOSTIC_DETAIL_CHARS);
    }

    private static String observationDetail(
            BlockPos origin,
            BlockPos position,
            BlockState expected,
            CellObservation observed) {
        BlockPos relative = position.subtract(origin);
        StringBuilder detail = new StringBuilder("rel=")
                .append(relative.getX()).append('/').append(relative.getY()).append('/')
                .append(relative.getZ());
        BlockState state = observed == null ? expected : observed.state();
        if (state != null) {
            detail.append(";block=").append(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        }
        if (observed == null && expected == null) {
            detail.append(";observation=missing");
        } else if (observed != null && !observed.readable()) {
            detail.append(";loaded=").append(observed.loaded())
                    .append(";bounds=").append(observed.inWorldBounds())
                    .append(";border=").append(observed.withinWorldBorder());
        }
        return bounded(detail.toString(), MAX_DIAGNOSTIC_DETAIL_CHARS);
    }

    static String diagnosticSummary(
            String schematicId,
            BlockPos botPosition,
            String rotation,
            int inspected,
            Map<RejectionReason, Integer> counts,
            Map<RejectionReason, String> representatives) {
        StringJoiner countJoiner = new StringJoiner(",");
        StringJoiner representativeJoiner = new StringJoiner(",");
        for (RejectionReason reason : RejectionReason.values()) {
            int count = counts == null ? 0 : counts.getOrDefault(reason, 0);
            if (count <= 0) continue;
            countJoiner.add(reason.token() + ":" + count);
            String representative = representatives == null ? null : representatives.get(reason);
            if (representative != null && !representative.isBlank()) {
                representativeJoiner.add(reason.token() + "@"
                        + bounded(representative, MAX_DIAGNOSTIC_DETAIL_CHARS));
            }
        }
        String summary = "schematic=" + bounded(schematicId, MAX_DIAGNOSTIC_DETAIL_CHARS)
                + " bot=" + botPosition.getX() + "/" + botPosition.getY() + "/" + botPosition.getZ()
                + " rotation=" + bounded(rotation, 16)
                + " inspected=" + inspected
                + " counts=" + (countJoiner.length() == 0 ? "none" : countJoiner)
                + " representatives="
                + (representativeJoiner.length() == 0 ? "none" : representativeJoiner);
        return bounded(summary, MAX_DIAGNOSTIC_SUMMARY_CHARS);
    }

    private static String bounded(String value, int maxChars) {
        String safe = value == null ? "null" : value.replace('\n', ' ').replace('\r', ' ');
        return safe.length() <= maxChars ? safe : safe.substring(0, maxChars);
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
            if (!observed.state().hasBlockEntity()) return observed.blockEntity() == null;
            expected = BlockEntityPayloadBridge.defaultPayload(
                    BuiltInRegistries.BLOCK.getKey(observed.state().getBlock()).toString()).orElse(null);
            if (expected == null) return false;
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

    private record RemovalPlanResult(
            boolean admitted,
            SchematicPrestateClearPlan plan,
            RejectionReason rejectionReason,
            String detail) {
        static RemovalPlanResult accepted(SchematicPrestateClearPlan plan) {
            return new RemovalPlanResult(true, Objects.requireNonNull(plan, "removal plan"), null, "");
        }

        static RemovalPlanResult rejected(RejectionReason reason, String detail) {
            return new RemovalPlanResult(false, SchematicPrestateClearPlan.none(),
                    Objects.requireNonNull(reason, "removal rejection"),
                    bounded(detail, MAX_DIAGNOSTIC_DETAIL_CHARS));
        }
    }

    private record Candidate(
            boolean safe,
            SchematicScaffoldFeasibility.Plan scaffoldPlan,
            SchematicPrestateClearPlan prestateClearPlan,
            RejectionReason rejectionReason,
            String rejectionDetail) {
        static Candidate accepted(
                SchematicScaffoldFeasibility.Plan scaffoldPlan,
                SchematicPrestateClearPlan prestateClearPlan) {
            return new Candidate(true, scaffoldPlan, prestateClearPlan, null, "");
        }

        static Candidate rejected(RejectionReason reason, String detail) {
            return new Candidate(false, SchematicScaffoldFeasibility.Plan.none(),
                    SchematicPrestateClearPlan.none(), Objects.requireNonNull(reason, "reason"),
                    bounded(detail, MAX_DIAGNOSTIC_DETAIL_CHARS));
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
        public boolean removalNeighborStatesUnchanged(BlockPos target, BlockState expected) {
            assertServerThread();
            return target != null && expected != null
                    && level.getBlockState(target).equals(expected)
                    && VanillaPlacementRecipeResolver.removalNeighborStatesUnchanged(
                            level, target, level::isLoaded);
        }

        @Override
        public boolean removalClosureNeighborStatesUnchanged(
                SchematicPrestateClearPlan.RemovalClosure closure) {
            assertServerThread();
            return VanillaPlacementRecipeResolver.removalClosureNeighborStatesUnchanged(
                    level, closure, level::isLoaded);
        }

        @Override
        public boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            assertServerThread();
            return VanillaPlacementRecipeResolver.finalStateSurvivesSupportRemoval(
                    level, dependent, desired, support, level::isLoaded);
        }
    }
}
