package com.player2.playerengine.tasks.construction.schematic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Read-only first-release proof for the small dirt scaffold a new schematic site may require.
 *
 * <p>The planner never edits the world.  It derives each action's exact vanilla support candidates
 * and logical footprint from {@link VanillaPlacementRecipeResolver}, then proves a dirt-only path
 * for the lexicographically lowest candidate that is legal in the live view.  A path is deliberately
 * bounded and its exact footprint is returned in stable x/y/z order for the side-effect owner to
 * freeze.</p>
 */
public final class SchematicScaffoldFeasibility {
    /** The first release never attempts an unbounded scaffold or an unbounded world scan. */
    public static final int MAX_SUPPORT_TARGETS = 256;
    public static final int MAX_ACTIONS = 256;
    public static final int MAX_SCAFFOLD_BLOCKS = 512;
    public static final int MAX_VERTICAL_DEPTH = 64;
    public static final int MAX_EXCLUDED_CELLS = 2_048;

    private static final Comparator<BlockPos> LEXICOGRAPHIC = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    /** Matches the bottom-up order used by SchematicBuildTask and SchematicRepairPlan. */
    private static final Comparator<BlockPos> EXECUTION_ORDER = Comparator
            .comparingInt((BlockPos position) -> position.getY())
            .thenComparingInt(position -> position.getX())
            .thenComparingInt(position -> position.getZ());

    private SchematicScaffoldFeasibility() {
    }

    /**
     * Generated dirt directly beneath a final cell, and its contiguous generated column, is
     * permanent foundation. Derive this from frozen positions, never live dirt or the chosen
     * click face, so restart preserves both the footprint and the original receipt identities.
     */
    static List<BlockPos> permanentFoundationPositions(
            List<BlockPos> finalCells, Set<BlockPos> generatedSupports) {
        Set<BlockPos> remaining = new HashSet<>(generatedSupports);
        List<BlockPos> foundation = new ArrayList<>();
        for (BlockPos cell : finalCells) {
            for (BlockPos below = cell.below(); remaining.remove(below); below = below.below()) {
                foundation.add(below.immutable());
            }
        }
        foundation.sort(LEXICOGRAPHIC);
        return List.copyOf(foundation);
    }

    /** A source of already-loaded observations; implementations must not load chunks. */
    @FunctionalInterface
    public interface ObservationSource {
        SchematicBuildSiteSelector.CellObservation observe(BlockPos position);

        /** Proves that a final state stays exact after this temporary direct support is removed. */
        default boolean finalStateSurvivesSupportRemoval(
                BlockPos dependent, BlockState desired, BlockPos support) {
            return false;
        }
    }

    /** Exact before-state evidence for a NEW_BUILD clear mutation. */
    public record Prestate(
            BlockPos position,
            BlockState state,
            String stateFingerprint,
            String blockEntityFingerprint) {
        public Prestate {
            position = Objects.requireNonNull(position, "prestate position").immutable();
            state = Objects.requireNonNull(state, "prestate state");
            stateFingerprint = Objects.requireNonNull(stateFingerprint, "prestate state fingerprint");
            if (!stateFingerprint.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("prestate state fingerprint must be sha256");
            }
            blockEntityFingerprint = blockEntityFingerprint == null ? "" : blockEntityFingerprint;
            if (blockEntityFingerprint.length() > 256
                    || !blockEntityFingerprint.matches("[A-Za-z0-9_.:@|/-]*")) {
                throw new IllegalArgumentException("prestate block-entity fingerprint is out of bounds");
            }
        }

        public boolean hasBlockEntity() {
            return !blockEntityFingerprint.isEmpty();
        }
    }

    public enum Status {
        NOT_NEEDED,
        FEASIBLE,
        REJECTED
    }

    /** One rotated logical action whose live placement recipe must remain frozen with the site. */
    public record ActionRequest(
            BlockPos target,
            BlockState desired,
            boolean requiresPlacement,
            String payloadSemanticSha256) {
        public ActionRequest {
            target = Objects.requireNonNull(target, "action target").immutable();
            desired = Objects.requireNonNull(desired, "action state");
            payloadSemanticSha256 = payloadSemanticSha256 == null
                    ? null : sha256Token(payloadSemanticSha256, "payload semantic digest");
            if (payloadSemanticSha256 != null && !desired.hasBlockEntity()) {
                throw new IllegalArgumentException("payload digest requires a block-entity state");
            }
        }

        public ActionRequest(BlockPos target, BlockState desired, boolean requiresPlacement) {
            this(target, desired, requiresPlacement, null);
        }
    }

    /** The lifetime contract for one frozen support-path step. */
    public enum SupportLifetime {
        /** Generated dirt placement; the frozen final footprint determines foundation retention. */
        PLACEMENT_ONLY,
        /** Existing support is part of the settled world and may not be removed by cleanup. */
        MUST_REMAIN,
        /** A lower final action or settled existing structure is the authoritative dependency. */
        FINAL_DEPENDENCY
    }

    /**
     * One exact bottom-up support-path receipt.  The prestate is deliberately retained even for
     * temporary dirt (normally AIR after the clear closure has settled); no support may be inferred
     * from a later live read.
     */
    public record SupportPathStep(
            BlockPos position,
            BlockState expectedPrestate,
            String expectedBlockEntitySha256,
            BlockPos dependentAction,
            SupportLifetime lifetime) {
        public SupportPathStep {
            position = Objects.requireNonNull(position, "support path position").immutable();
            expectedPrestate = Objects.requireNonNull(expectedPrestate, "support path prestate");
            expectedBlockEntitySha256 = expectedBlockEntitySha256 == null
                    ? "" : expectedBlockEntitySha256;
            if ((!expectedBlockEntitySha256.isEmpty()
                    && expectedBlockEntitySha256.length() != 64)
                    || expectedBlockEntitySha256.length() > 64
                    || !expectedBlockEntitySha256.matches("[0-9a-f]*")) {
                throw new IllegalArgumentException("support path block-entity hash is out of bounds");
            }
            dependentAction = Objects.requireNonNull(dependentAction, "support dependent action").immutable();
            lifetime = Objects.requireNonNull(lifetime, "support path lifetime");
            if (lifetime == SupportLifetime.PLACEMENT_ONLY
                    && (!expectedPrestate.isAir() || !expectedBlockEntitySha256.isEmpty())) {
                throw new IllegalArgumentException("temporary support must start as empty AIR");
            }
            if (lifetime != SupportLifetime.PLACEMENT_ONLY && expectedPrestate.isAir()) {
                throw new IllegalArgumentException("settled support must be non-air");
            }
            if (lifetime == SupportLifetime.MUST_REMAIN
                    && expectedPrestate.hasBlockEntity()
                    && expectedBlockEntitySha256.isEmpty()) {
                throw new IllegalArgumentException("must-remain block entity lacks exact hash");
            }
        }

        public String dependentActionIdentity() {
            return dependentAction.getX() + "," + dependentAction.getY() + ","
                    + dependentAction.getZ();
        }
    }

    /**
     * One exact resolver footprint and the support candidate frozen for a logical action.
     * A credited exact action has no support candidate because it will not execute an interaction.
     * The resolver interaction is attached by the checkpoint owner once live preview has supplied
     * the exact hit/aim/secondary-use values.
     */
    public record ActionPlan(
            BlockPos target,
            BlockState desired,
            VanillaPlacementRecipeResolver.SupportHint support,
            VanillaPlacementRecipeResolver.InteractionPlan interactionPlan,
            List<BlockPos> footprint,
            boolean requiresPlacement,
            String payloadSemanticSha256,
            List<SupportPathStep> supportPath) {
        public ActionPlan {
            target = Objects.requireNonNull(target, "action target").immutable();
            desired = Objects.requireNonNull(desired, "action state");
            payloadSemanticSha256 = payloadSemanticSha256 == null
                    ? null : sha256Token(payloadSemanticSha256, "payload semantic digest");
            if (payloadSemanticSha256 != null && !desired.hasBlockEntity()) {
                throw new IllegalArgumentException("payload digest requires a block-entity state");
            }
            if (footprint == null || footprint.isEmpty()
                    || footprint.size() > VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT + 1) {
                throw new IllegalArgumentException("placement footprint is out of bounds");
            }
            ArrayList<BlockPos> copy = new ArrayList<>(footprint.size());
            Set<BlockPos> seen = new HashSet<>();
            for (BlockPos position : footprint) {
                BlockPos immutable = Objects.requireNonNull(position, "footprint position").immutable();
                if (!seen.add(immutable)) throw new IllegalArgumentException("duplicate footprint position");
                copy.add(immutable);
            }
            if (!seen.contains(target)) throw new IllegalArgumentException("footprint omits target");
            footprint = List.copyOf(copy);
            if (supportPath == null || supportPath.size() > MAX_VERTICAL_DEPTH + 1) {
                throw new IllegalArgumentException("support path is out of bounds");
            }
            ArrayList<SupportPathStep> pathCopy = new ArrayList<>(supportPath.size());
            Set<BlockPos> pathPositions = new HashSet<>();
            for (SupportPathStep step : supportPath) {
                SupportPathStep immutable = Objects.requireNonNull(step, "support path step");
                if (!target.equals(immutable.dependentAction())
                        || !pathPositions.add(immutable.position())) {
                    throw new IllegalArgumentException("support path identity drift");
                }
                pathCopy.add(immutable);
            }
            for (int index = 1; index < pathCopy.size(); index++) {
                SupportPathStep prior = pathCopy.get(index - 1);
                SupportPathStep current = pathCopy.get(index);
                if (!prior.position().above().equals(current.position())) {
                    throw new IllegalArgumentException("support path is not bottom-up");
                }
            }
            supportPath = List.copyOf(pathCopy);
            if (!requiresPlacement && support != null) {
                throw new IllegalArgumentException("credited action must not freeze a support candidate");
            }
            if (requiresPlacement && support == null) {
                throw new IllegalArgumentException("placement action must freeze a support candidate");
            }
            if (interactionPlan != null) {
                if (!target.equals(interactionPlan.target())
                        || !footprint.equals(interactionPlan.footprint())
                        || (support != null
                        && (!support.clickedPos().equals(interactionPlan.clickedPos())
                        || support.face() != interactionPlan.face()))) {
                    throw new IllegalArgumentException("resolver interaction drift");
                }
            }
        }

        /** Compatibility constructor for plans produced before aim data was frozen. */
        public ActionPlan(
                BlockPos target,
                BlockState desired,
                VanillaPlacementRecipeResolver.SupportHint support,
                List<BlockPos> footprint,
                boolean requiresPlacement) {
            this(target, desired, support, null, footprint, requiresPlacement, null, List.of());
        }

        public ActionPlan(
                BlockPos target,
                BlockState desired,
                VanillaPlacementRecipeResolver.SupportHint support,
                List<BlockPos> footprint,
                boolean requiresPlacement,
                String payloadSemanticSha256) {
            this(target, desired, support, null, footprint, requiresPlacement, payloadSemanticSha256,
                    List.of());
        }

        public ActionPlan(
                BlockPos target,
                BlockState desired,
                VanillaPlacementRecipeResolver.SupportHint support,
                VanillaPlacementRecipeResolver.InteractionPlan interactionPlan,
                List<BlockPos> footprint,
                boolean requiresPlacement) {
            this(target, desired, support, interactionPlan, footprint, requiresPlacement, null, List.of());
        }

        public ActionPlan(
                BlockPos target,
                BlockState desired,
                VanillaPlacementRecipeResolver.SupportHint support,
                VanillaPlacementRecipeResolver.InteractionPlan interactionPlan,
                List<BlockPos> footprint,
                boolean requiresPlacement,
                String payloadSemanticSha256) {
            this(target, desired, support, interactionPlan, footprint, requiresPlacement,
                    payloadSemanticSha256, List.of());
        }

        /** Compatibility constructor for a resolver plan with a frozen support path but no aim data. */
        public ActionPlan(
                BlockPos target,
                BlockState desired,
                VanillaPlacementRecipeResolver.SupportHint support,
                List<BlockPos> footprint,
                boolean requiresPlacement,
                String payloadSemanticSha256,
                List<SupportPathStep> supportPath) {
            this(target, desired, support, null, footprint, requiresPlacement,
                    payloadSemanticSha256, supportPath);
        }

        /** Package-private resolver seam; callers must use an opaque preview receipt. */
        ActionPlan withInteractionPlan(
                VanillaPlacementRecipeResolver.InteractionPlan frozenInteraction) {
            return new ActionPlan(target, desired, support, frozenInteraction, footprint,
                    requiresPlacement, payloadSemanticSha256, supportPath);
        }

        public boolean hasSupportCandidate() {
            return support != null;
        }

        public VanillaPlacementRecipeResolver.SupportHint supportHint() {
            return support;
        }

        public List<BlockPos> placementFootprint() {
            return footprint;
        }

        public boolean hasInteractionPlan() {
            return interactionPlan != null;
        }

        public List<SupportPathStep> supportPath() {
            return supportPath;
        }
    }

    /**
     * Immutable exact dirt footprint.  Positions are the only blocks the proof authorizes; the
     * side-effect owner must place {@link #dirtState()} at exactly these positions if it proceeds.
     */
    public static final class Plan {
        private final Status status;
        private final List<BlockPos> positions;
        private final List<ActionPlan> actions;
        private final List<BlockPos> finalCells;
        private final List<BlockPos> requiredAirCells;
        private final List<BlockPos> clearanceCells;
        private final String plannerProof;
        private final String resolverPreviewDigest;

        public Plan(Status status, List<BlockPos> positions, List<ActionPlan> actions) {
            this(status, positions, actions, List.of(), List.of(), List.of(), null, null);
        }

        /** Compatibility constructor for callers that only need the dirt footprint. */
        public Plan(Status status, List<BlockPos> positions) {
            this(status, positions, List.of());
        }

        private Plan(Status status, List<BlockPos> positions, List<ActionPlan> actions,
                      List<BlockPos> finalCells,
                      List<BlockPos> requiredAirCells,
                      List<BlockPos> clearanceCells,
                      String plannerProof,
                      String resolverPreviewDigest) {
            this(status, positions, actions, finalCells, requiredAirCells, clearanceCells,
                    plannerProof, resolverPreviewDigest, false);
        }

        private Plan(Status status, List<BlockPos> positions, List<ActionPlan> actions,
                     List<BlockPos> finalCells,
                     List<BlockPos> requiredAirCells,
                     List<BlockPos> clearanceCells,
                     String plannerProof,
                     String resolverPreviewDigest,
                     boolean skipProofValidation) {
            this.status = Objects.requireNonNull(status, "status");
            if (positions == null || positions.size() > MAX_SCAFFOLD_BLOCKS) {
                throw new IllegalArgumentException("scaffold footprint is out of bounds");
            }
            ArrayList<BlockPos> copy = new ArrayList<>(positions.size());
            Set<BlockPos> seen = new HashSet<>();
            for (BlockPos position : positions) {
                BlockPos immutable = Objects.requireNonNull(position, "scaffold position").immutable();
                if (!seen.add(immutable)) {
                    throw new IllegalArgumentException("duplicate scaffold position");
                }
                copy.add(immutable);
            }
            copy.sort(LEXICOGRAPHIC);
            positions = List.copyOf(copy);
            this.positions = positions;
            if (actions == null || actions.size() > MAX_ACTIONS) {
                throw new IllegalArgumentException("action plan is out of bounds");
            }
            ArrayList<ActionPlan> actionCopy = new ArrayList<>(actions.size());
            Set<BlockPos> actionTargets = new HashSet<>();
            for (ActionPlan action : actions) {
                ActionPlan immutable = Objects.requireNonNull(action, "action plan");
                if (!actionTargets.add(immutable.target())) {
                    throw new IllegalArgumentException("duplicate action target");
                }
                actionCopy.add(immutable);
            }
            actionCopy.sort(Comparator.comparing(ActionPlan::target, LEXICOGRAPHIC));
            actions = List.copyOf(actionCopy);
            this.actions = actions;
            this.finalCells = immutableInputPositions(finalCells, "final cells");
            this.requiredAirCells = immutableInputPositions(requiredAirCells, "required-air cells");
            this.clearanceCells = immutableInputPositions(clearanceCells, "clearance cells");
            validateSupportPathMembership(this.actions, this.positions, this.finalCells);
            if (status == Status.NOT_NEEDED && !positions.isEmpty()) {
                throw new IllegalArgumentException("not-needed scaffold must be empty");
            }
            if (status == Status.FEASIBLE && positions.isEmpty()) {
                throw new IllegalArgumentException("feasible scaffold must have a footprint");
            }
            if (status == Status.REJECTED && !positions.isEmpty()) {
                throw new IllegalArgumentException("rejected scaffold must not authorize edits");
            }
            if (!skipProofValidation && plannerProof != null
                    && !plannerProof.equals(proofFor(status, positions, actions,
                    this.finalCells, this.requiredAirCells, this.clearanceCells))) {
                throw new IllegalArgumentException("scaffold planner proof does not match its plan");
            }
            if (resolverPreviewDigest != null) {
                if (plannerProof == null) {
                    throw new IllegalArgumentException("resolver preview lacks planner proof");
                }
                resolverPreviewDigest = sha256Token(resolverPreviewDigest, "resolver preview digest");
            }
            this.plannerProof = plannerProof;
            this.resolverPreviewDigest = resolverPreviewDigest;
        }

        public Status status() {
            return status;
        }

        public List<BlockPos> positions() {
            return positions;
        }

        public List<ActionPlan> actions() {
            return actions;
        }

        /** Exact canonical final target input set used by the feasibility proof. */
        public List<BlockPos> finalCells() {
            return finalCells;
        }

        /** Exact canonical required-air input set used by the feasibility proof. */
        public List<BlockPos> requiredAirCells() {
            return requiredAirCells;
        }

        /** Exact canonical clearance input set used by the feasibility proof. */
        public List<BlockPos> clearanceCells() {
            return clearanceCells;
        }

        /** True only for a plan carrying the deterministic planner proof bound to all plan fields. */
        public boolean plannerProven() {
            return plannerProof != null;
        }

        /** Package-private codec/store seam; callers cannot inject a proof into a public constructor. */
        String plannerProofToken() {
            return plannerProof;
        }

        /** Package-private durable binding for the opaque resolver preview receipt. */
        String resolverPreviewDigest() {
            return resolverPreviewDigest;
        }

        public static Plan none() {
            return new Plan(Status.NOT_NEEDED, List.of(), List.of());
        }

        public static Plan rejected() {
            return new Plan(Status.REJECTED, List.of(), List.of());
        }

        public static Plan feasible(List<BlockPos> positions) {
            return new Plan(Status.FEASIBLE, positions, List.of());
        }

        public static Plan feasible(List<BlockPos> positions, List<ActionPlan> actions) {
            return new Plan(Status.FEASIBLE, positions, actions);
        }

        public static Plan withoutScaffold(List<ActionPlan> actions) {
            return new Plan(Status.NOT_NEEDED, List.of(), actions);
        }

        static Plan plannerWithoutScaffold(List<ActionPlan> actions) {
            Set<BlockPos> targets = new HashSet<>();
            for (ActionPlan action : actions) targets.add(action.target());
            return plannerWithoutScaffold(actions, targets, Set.of(), Set.of());
        }

        static Plan plannerWithoutScaffold(
                List<ActionPlan> actions,
                Set<BlockPos> finalCells,
                Set<BlockPos> requiredAirCells,
                Set<BlockPos> clearanceCells) {
            return plannerPlan(Status.NOT_NEEDED, List.of(), actions,
                    finalCells, requiredAirCells, clearanceCells);
        }

        private static Plan plannerFeasible(
                List<BlockPos> positions,
                List<ActionPlan> actions,
                Set<BlockPos> finalCells,
                Set<BlockPos> requiredAirCells,
                Set<BlockPos> clearanceCells) {
            return plannerPlan(Status.FEASIBLE, positions, actions,
                    finalCells, requiredAirCells, clearanceCells);
        }

        private static Plan plannerPlan(
                Status status,
                List<BlockPos> positions,
                List<ActionPlan> actions,
                Set<BlockPos> finalCells,
                Set<BlockPos> requiredAirCells,
                Set<BlockPos> clearanceCells) {
            Plan normalized = new Plan(status, positions, actions,
                    new ArrayList<>(finalCells), new ArrayList<>(requiredAirCells),
                    new ArrayList<>(clearanceCells), null, null);
            return new Plan(normalized.status, normalized.positions, normalized.actions,
                    normalized.finalCells, normalized.requiredAirCells, normalized.clearanceCells,
                    proofFor(normalized.status, normalized.positions, normalized.actions,
                            normalized.finalCells, normalized.requiredAirCells, normalized.clearanceCells),
                    null);
        }

        static Plan rehydrate(Status status, List<BlockPos> positions,
                              List<ActionPlan> actions,
                              List<BlockPos> finalCells,
                              List<BlockPos> requiredAirCells,
                              List<BlockPos> clearanceCells,
                              String plannerProof,
                              String resolverPreviewDigest) {
            return new Plan(status, positions, actions, finalCells, requiredAirCells,
                    clearanceCells, plannerProof, resolverPreviewDigest);
        }

        /**
         * Strictly migrates a pre-support-path authority.  The legacy planner proof is checked
         * against the exact legacy fields before a new proof is issued; callers may then rebind the
         * opaque resolver receipt to the migrated proof.
         */
        static Plan rehydrateLegacy(Status status, List<BlockPos> positions,
                                    List<ActionPlan> actions,
                                    List<BlockPos> finalCells,
                                    List<BlockPos> requiredAirCells,
                                    List<BlockPos> clearanceCells,
                                    String legacyPlannerProof) {
            if (legacyPlannerProof == null
                    || !legacyPlannerProof.equals(legacyProofFor(status, positions, actions,
                    finalCells, requiredAirCells, clearanceCells))) {
                throw new IllegalArgumentException("legacy scaffold planner proof mismatch");
            }
            Plan normalized = new Plan(status, positions, actions, finalCells, requiredAirCells,
                    clearanceCells, null, null);
            return new Plan(normalized.status, normalized.positions, normalized.actions,
                    normalized.finalCells, normalized.requiredAirCells, normalized.clearanceCells,
                    proofFor(normalized.status, normalized.positions, normalized.actions,
                            normalized.finalCells, normalized.requiredAirCells,
                    normalized.clearanceCells), null);
        }

        /** Package-private codec seam used only to reproduce the pre-v6 digest before migration. */
        static Plan legacyFields(Status status, List<BlockPos> positions,
                                 List<ActionPlan> actions,
                                 List<BlockPos> finalCells,
                                 List<BlockPos> requiredAirCells,
                                 List<BlockPos> clearanceCells,
                                 String plannerProof,
                                 String resolverPreviewDigest) {
            return new Plan(status, positions, actions, finalCells, requiredAirCells,
                    clearanceCells, plannerProof, resolverPreviewDigest, true);
        }

        static Plan attachResolverPreview(
                Plan base, List<ActionPlan> actions, String resolverPreviewDigest) {
            Objects.requireNonNull(base, "base plan");
            if (!base.plannerProven()) throw new IllegalArgumentException("resolver preview lacks planner proof");
            return new Plan(base.status, base.positions, actions, base.finalCells,
                    base.requiredAirCells, base.clearanceCells, base.plannerProof,
                    resolverPreviewDigest);
        }

        public boolean feasible() {
            return status == Status.NOT_NEEDED || status == Status.FEASIBLE;
        }

        public boolean requiresScaffold() {
            return status == Status.FEASIBLE;
        }

        /** Alias that makes the dirt-only side-effect contract explicit at call sites. */
        public List<BlockPos> dirtPositions() {
            return positions;
        }

        public List<ActionPlan> actionPlans() {
            return actions;
        }

        /** Fixture/construction convenience for the single-action proof cases. */
        public ActionPlan selectedAction() {
            if (actions.size() != 1) throw new IllegalStateException("expected one action plan");
            return actions.get(0);
        }

        public static BlockState dirtState() {
            return Blocks.DIRT.defaultBlockState();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Plan plan)) return false;
            return status == plan.status && Objects.equals(plannerProof, plan.plannerProof)
                    && Objects.equals(resolverPreviewDigest, plan.resolverPreviewDigest)
                    && positions.equals(plan.positions) && actions.equals(plan.actions)
                    && finalCells.equals(plan.finalCells)
                    && requiredAirCells.equals(plan.requiredAirCells)
                    && clearanceCells.equals(plan.clearanceCells);
        }

        @Override
        public int hashCode() {
            return Objects.hash(status, positions, actions, finalCells, requiredAirCells,
                    clearanceCells, plannerProof, resolverPreviewDigest);
        }

        @Override
        public String toString() {
            return "Plan[status=" + status + ", positions=" + positions
                    + ", actions=" + actions + ", plannerProven=" + plannerProven() + "]";
        }

        private static String proofFor(
                Status status,
                List<BlockPos> positions,
                List<ActionPlan> actions,
                List<BlockPos> finalCells,
                List<BlockPos> requiredAirCells,
                List<BlockPos> clearanceCells) {
            StringBuilder canonical = new StringBuilder(256);
            canonical.append(status.name()).append('|');
            for (BlockPos position : positions) {
                canonical.append(position.getX()).append(',').append(position.getY()).append(',')
                        .append(position.getZ()).append(';');
            }
            canonical.append('|');
            appendCanonicalPositions(canonical, finalCells);
            canonical.append('|');
            appendCanonicalPositions(canonical, requiredAirCells);
            canonical.append('|');
            appendCanonicalPositions(canonical, clearanceCells);
            canonical.append('|');
            for (ActionPlan action : actions) {
                canonical.append(action.target().getX()).append(',').append(action.target().getY())
                        .append(',').append(action.target().getZ()).append('|')
                        .append(action.desired()).append('|').append(action.requiresPlacement())
                        .append('|').append(action.payloadSemanticSha256()).append('|');
                if (action.supportHint() != null) {
                    canonical.append(action.supportHint().clickedPos().getX()).append(',')
                            .append(action.supportHint().clickedPos().getY()).append(',')
                            .append(action.supportHint().clickedPos().getZ()).append(',')
                            .append(action.supportHint().face().name());
                }
                canonical.append('|');
                canonical.append('|').append(action.footprint()).append('|')
                        .append(action.supportPath().size()).append(':');
                for (SupportPathStep step : action.supportPath()) {
                    canonical.append(step.position()).append('|')
                            .append(step.expectedPrestate()).append('|')
                            .append(step.expectedBlockEntitySha256()).append('|')
                            .append(step.dependentAction()).append('|')
                            .append(step.lifetime()).append(';');
                }
                canonical.append(';');
            }
            return sha256Hex(canonical.toString());
        }

        private static String legacyProofFor(
                Status status,
                List<BlockPos> positions,
                List<ActionPlan> actions,
                List<BlockPos> finalCells,
                List<BlockPos> requiredAirCells,
                List<BlockPos> clearanceCells) {
            StringBuilder canonical = new StringBuilder(256);
            canonical.append(status.name()).append('|');
            for (BlockPos position : positions) {
                canonical.append(position.getX()).append(',').append(position.getY()).append(',')
                        .append(position.getZ()).append(';');
            }
            canonical.append('|');
            appendCanonicalPositions(canonical, finalCells);
            canonical.append('|');
            appendCanonicalPositions(canonical, requiredAirCells);
            canonical.append('|');
            appendCanonicalPositions(canonical, clearanceCells);
            canonical.append('|');
            for (ActionPlan action : actions) {
                canonical.append(action.target().getX()).append(',').append(action.target().getY())
                        .append(',').append(action.target().getZ()).append('|')
                        .append(action.desired()).append('|').append(action.requiresPlacement())
                        .append('|').append(action.payloadSemanticSha256()).append('|');
                if (action.supportHint() != null) {
                    canonical.append(action.supportHint().clickedPos().getX()).append(',')
                            .append(action.supportHint().clickedPos().getY()).append(',')
                            .append(action.supportHint().clickedPos().getZ()).append(',')
                            .append(action.supportHint().face().name());
                }
                canonical.append('|');
                canonical.append('|').append(action.footprint()).append(';');
            }
            return sha256Hex(canonical.toString());
        }

        private static void appendCanonicalPositions(StringBuilder canonical, List<BlockPos> positions) {
            canonical.append(positions.size()).append(':');
            for (BlockPos position : positions) {
                canonical.append(position.getX()).append(',').append(position.getY()).append(',')
                        .append(position.getZ()).append(';');
            }
        }

        private static List<BlockPos> immutableInputPositions(List<BlockPos> source, String field) {
            if (source == null || source.size() > MAX_EXCLUDED_CELLS) {
                throw new IllegalArgumentException(field + " are out of bounds");
            }
            ArrayList<BlockPos> copy = new ArrayList<>(source.size());
            Set<BlockPos> seen = new HashSet<>();
            for (BlockPos position : source) {
                BlockPos immutable = Objects.requireNonNull(position, field).immutable();
                if (!seen.add(immutable)) throw new IllegalArgumentException("duplicate " + field);
                copy.add(immutable);
            }
            copy.sort(LEXICOGRAPHIC);
            return List.copyOf(copy);
        }

        private static void validateSupportPathMembership(
                List<ActionPlan> actions,
                List<BlockPos> scaffoldPositions,
                List<BlockPos> finalCells) {
            Set<BlockPos> scaffold = new HashSet<>(scaffoldPositions);
            Set<BlockPos> finalTargets = new HashSet<>(finalCells);
            for (ActionPlan action : actions) {
                for (SupportPathStep step : action.supportPath()) {
                    boolean isScaffold = scaffold.contains(step.position());
                    boolean isFinal = finalTargets.contains(step.position());
                    switch (step.lifetime()) {
                        case PLACEMENT_ONLY -> {
                            if (!isScaffold || isFinal) {
                                throw new IllegalArgumentException(
                                        "temporary support is outside the scaffold footprint");
                            }
                        }
                        case MUST_REMAIN -> {
                            if (isScaffold || isFinal) {
                                throw new IllegalArgumentException(
                                        "must-remain support overlaps mutable authority");
                            }
                        }
                        case FINAL_DEPENDENCY -> {
                            if (isScaffold) {
                                throw new IllegalArgumentException(
                                        "final dependency uses disposable scaffold");
                            }
                            // A non-scaffold position is an existing settled support; a final
                            // position is a lower settled action. Both are immutable dependencies.
                        }
                    }
                }
            }
        }
    }

    /**
     * Proves a deterministic dirt footprint for the supplied rotated logical actions. Final cells,
     * required-air cells, action-clearance cells, and resolver footprints are hard exclusions.
     * Existing support is usable only on the exact resolver candidate face; a previously staged
     * final cell is usable only when its desired state proves that same face sturdy. Every dirt
     * position must be loaded, in bounds, unprotected, block-entity-free, and strict live AIR. The
     * path below a chosen candidate ends at a live or staged sturdy face.
     */
    public static Plan plan(
            ObservationSource source,
            Set<BlockPos> finalCells,
            Set<BlockPos> requiredAirCells,
            Set<BlockPos> clearanceCells,
            List<ActionRequest> requestedActions) {
        if (source == null || finalCells == null || requiredAirCells == null
                || clearanceCells == null || requestedActions == null
                || requestedActions.size() > MAX_ACTIONS
                || finalCells.size() > MAX_EXCLUDED_CELLS
                || requiredAirCells.size() > MAX_EXCLUDED_CELLS
                || clearanceCells.size() > MAX_EXCLUDED_CELLS) {
            return Plan.rejected();
        }

        Set<BlockPos> finalSet = new HashSet<>();
        Set<BlockPos> excluded = new HashSet<>();
        if (!copyPositions(finalSet, finalCells)
                || !copyPositions(excluded, finalCells)
                || !copyPositions(excluded, requiredAirCells)
                || !copyPositions(excluded, clearanceCells)) {
            return Plan.rejected();
        }

        ArrayList<ActionRequest> actions = new ArrayList<>(requestedActions.size());
        Set<BlockPos> uniqueTargets = new HashSet<>();
        try {
            for (ActionRequest action : requestedActions) {
                ActionRequest immutable = Objects.requireNonNull(action, "action request");
                if (!finalSet.contains(immutable.target()) || !uniqueTargets.add(immutable.target())) {
                    return Plan.rejected();
                }
                actions.add(immutable);
            }
        } catch (RuntimeException invalid) {
            return Plan.rejected();
        }
        if (uniqueTargets.size() != finalSet.size()) {
            // Every canonical final cell must carry its exact desired state in the action plan;
            // an untyped extra final position would make the proof non-authoritative.
            return Plan.rejected();
        }
        // Support may come from a lower final cell, but only after the runtime has placed that
        // cell. Keep this planning order separate from Plan's persisted x/y/z canonical order.
        actions.sort(Comparator.comparing(ActionRequest::target, EXECUTION_ORDER));

        // Resolve and fence every exact logical footprint before selecting any support path. This
        // prevents a dirt path for one action from hiding a multipart mate or secondary cell.
        Set<BlockPos> recipeExcluded = new HashSet<>(excluded);
        ArrayList<ResolvedAction> resolved = new ArrayList<>(actions.size());
        LinkedHashSet<BlockPos> footprint = new LinkedHashSet<>();
        try {
            for (ActionRequest action : actions) {
                List<BlockPos> recipeFootprint = VanillaPlacementRecipeResolver.footprint(
                        action.target(), action.desired());
                if (recipeFootprint.isEmpty() || recipeFootprint.size() > 4
                        || !recipeFootprint.contains(action.target())) {
                    return Plan.rejected();
                }
                for (BlockPos position : recipeFootprint) {
                    BlockPos immutable = position.immutable();
                    if (finalSet.contains(immutable)) continue;
                    if (!airAndSafe(source, immutable)) return Plan.rejected();
                    recipeExcluded.add(immutable);
                }
                resolved.add(new ResolvedAction(action, List.copyOf(recipeFootprint)));
            }
        } catch (RuntimeException unavailable) {
            // A view/resolver failure is not permission to mutate or to guess a safe plan.
            return Plan.rejected();
        }

        ArrayList<ActionPlan> plans = new ArrayList<>(resolved.size());
        Map<BlockPos, StagedFinalSupport> stagedFinalSupports = new HashMap<>();
        // The selector already proved credited cells exact, including their payloads. They are
        // settled final dependencies even when their canonical action sorts after the next repair.
        for (ActionRequest action : actions) {
            if (!action.requiresPlacement()) {
                stagedFinalSupports.put(action.target(), new StagedFinalSupport(
                        action.desired(), action.payloadSemanticSha256()));
            }
        }
        try {
            for (ResolvedAction action : resolved) {
                VanillaPlacementRecipeResolver.SupportHint selected = null;
                List<SupportPathStep> selectedPath = List.of();
                if (action.request().requiresPlacement()) {
                    List<VanillaPlacementRecipeResolver.SupportHint> candidates = new ArrayList<>(
                            VanillaPlacementRecipeResolver.supportHints(
                                    action.request().target(), action.request().desired()));
                    candidates.sort(SUPPORT_LEXICOGRAPHIC);
                    CandidateChoice best = null;
                    for (VanillaPlacementRecipeResolver.SupportHint candidate : candidates) {
                        LinkedHashSet<BlockPos> trial = new LinkedHashSet<>(footprint);
                        SupportPathResult path = buildSupportPath(source, candidate, recipeExcluded, trial,
                                stagedFinalSupports, action.request().target(), action.request().desired());
                        if (path != null) {
                            CandidateChoice choice = new CandidateChoice(
                                    candidate, trial, addedPositions(footprint, trial), path.steps());
                            if (best == null || CHOICE_LEXICOGRAPHIC.compare(choice, best) < 0) {
                                best = choice;
                            }
                        }
                    }
                    if (best == null) return Plan.rejected();
                    footprint.clear();
                    footprint.addAll(best.footprint());
                    selected = best.support();
                    selectedPath = best.path();
                }
                plans.add(new ActionPlan(action.request().target(), action.request().desired(), selected,
                        action.footprint(), action.request().requiresPlacement(),
                        action.request().payloadSemanticSha256(),
                        selectedPath));
                if (action.request().requiresPlacement()) {
                    stagedFinalSupports.put(action.request().target(), new StagedFinalSupport(
                            action.request().desired(),
                            action.request().payloadSemanticSha256() == null
                                    ? "" : action.request().payloadSemanticSha256()));
                }
            }
        } catch (RuntimeException unavailable) {
            return Plan.rejected();
        }
        if (footprint.isEmpty()) {
            return Plan.plannerWithoutScaffold(plans, finalSet, requiredAirCells, clearanceCells);
        }
        if (footprint.size() > MAX_SCAFFOLD_BLOCKS) {
            return Plan.rejected();
        }
        return Plan.plannerFeasible(new ArrayList<>(footprint), plans,
                finalSet, requiredAirCells, clearanceCells);
    }

    private static SupportPathResult buildSupportPath(
            ObservationSource source,
            VanillaPlacementRecipeResolver.SupportHint support,
            Set<BlockPos> excluded,
            Set<BlockPos> footprint,
            Map<BlockPos, StagedFinalSupport> stagedFinalSupports,
            BlockPos dependentAction,
            BlockState desired) {
        BlockPos current = support.clickedPos().immutable();
        ArrayList<BlockPos> temporary = new ArrayList<>();
        for (int depth = 0; depth <= MAX_VERTICAL_DEPTH; depth++) {
            Direction requiredFace = depth == 0 ? support.face() : Direction.UP;
            // A dirt position is a full block and therefore supports every resolver face.
            if (footprint.contains(current)) {
                if (depth == 0 && !source.finalStateSurvivesSupportRemoval(
                        dependentAction, desired, current)) return null;
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(current, Blocks.AIR.defaultBlockState(), "",
                                dependentAction, SupportLifetime.PLACEMENT_ONLY)));
            }
            StagedFinalSupport staged = stagedFinalSupports.get(current);
            if (staged != null && plannedSupportFace(staged.state(), current, requiredFace)) {
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(current, staged.state(), staged.blockEntitySha256(),
                                dependentAction, SupportLifetime.FINAL_DEPENDENCY)));
            }
            SchematicBuildSiteSelector.CellObservation observation = source.observe(current);
            if (observation == null || !observation.readable() || observation.protectedCell()) {
                return null;
            }
            if (observation.faceSturdy(requiredFace)) {
                // Existing support is borrowed, never replaced or included in the dirt footprint.
                String blockEntityHash;
                try {
                    blockEntityHash = observation.blockEntity() == null
                            ? "" : SchematicBuildSiteSelector.blockEntityContentSha256(
                            observation.blockEntity());
                } catch (RuntimeException invalid) {
                    return null;
                }
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(current, observation.state(), blockEntityHash,
                                dependentAction, SupportLifetime.MUST_REMAIN)));
            }
            if (excluded.contains(current)) return null;
            BlockState state = observation.state();
            if (!state.isAir()) return null;
            if (state.hasBlockEntity() || observation.blockEntity() != null) return null;
            if (depth == 0 && !source.finalStateSurvivesSupportRemoval(
                    dependentAction, desired, current)) return null;
            if (!footprint.add(current.immutable())) {
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(current, Blocks.AIR.defaultBlockState(), "",
                                dependentAction, SupportLifetime.PLACEMENT_ONLY)));
            }
            temporary.add(current);
            if (footprint.size() > MAX_SCAFFOLD_BLOCKS) return null;
            BlockPos below = current.below().immutable();
            if (footprint.contains(below)) {
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(below, Blocks.AIR.defaultBlockState(), "",
                                dependentAction, SupportLifetime.PLACEMENT_ONLY)));
            }
            StagedFinalSupport stagedBelow = stagedFinalSupports.get(below);
            if (stagedBelow != null && plannedSupportFace(stagedBelow.state(), below, Direction.UP)) {
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(below, stagedBelow.state(), stagedBelow.blockEntitySha256(),
                                dependentAction, SupportLifetime.FINAL_DEPENDENCY)));
            }
            SchematicBuildSiteSelector.CellObservation belowObservation = source.observe(below);
            if (belowObservation == null || !belowObservation.readable()
                    || belowObservation.protectedCell()) return null;
            if (belowObservation.faceSturdy(Direction.UP)) {
                String blockEntityHash;
                try {
                    blockEntityHash = belowObservation.blockEntity() == null
                            ? "" : SchematicBuildSiteSelector.blockEntityContentSha256(
                            belowObservation.blockEntity());
                } catch (RuntimeException invalid) {
                    return null;
                }
                return new SupportPathResult(pathWithTerminal(temporary,
                        new SupportPathStep(below, belowObservation.state(), blockEntityHash,
                                dependentAction, SupportLifetime.MUST_REMAIN)));
            }
            current = below;
        }
        return null;
    }

    private static ArrayList<SupportPathStep> pathWithTerminal(
            List<BlockPos> temporary, SupportPathStep terminal) {
        ArrayList<SupportPathStep> steps = new ArrayList<>(temporary.size() + 1);
        steps.add(terminal);
        for (int index = temporary.size() - 1; index >= 0; index--) {
            steps.add(new SupportPathStep(temporary.get(index), Blocks.AIR.defaultBlockState(), "",
                    terminal.dependentAction(), SupportLifetime.PLACEMENT_ONLY));
        }
        return steps;
    }

    private static boolean plannedSupportFace(BlockState state, BlockPos position, Direction face) {
        if (state == null || position == null || face == null || state.isAir()) return false;
        try {
            return state.isFaceSturdy(EmptyBlockGetter.INSTANCE, position, face);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean airAndSafe(ObservationSource source, BlockPos position) {
        SchematicBuildSiteSelector.CellObservation observation = source.observe(position);
        if (observation == null || !observation.readable() || observation.protectedCell()) return false;
        BlockState state = observation.state();
        return state.isAir() && !state.hasBlockEntity() && observation.blockEntity() == null;
    }

    private static final Comparator<VanillaPlacementRecipeResolver.SupportHint> SUPPORT_LEXICOGRAPHIC =
            Comparator.comparing(VanillaPlacementRecipeResolver.SupportHint::clickedPos, LEXICOGRAPHIC)
                    .thenComparingInt(hint -> hint.face().get3DDataValue());

    /** Prefer no dirt, then the lexicographically lowest dirt path and resolver candidate. */
    private static final Comparator<CandidateChoice> CHOICE_LEXICOGRAPHIC =
            Comparator.comparingInt((CandidateChoice choice) -> choice.added().size())
                    .thenComparing(CandidateChoice::added, SchematicScaffoldFeasibility::comparePositions)
                    .thenComparing(CandidateChoice::support, SUPPORT_LEXICOGRAPHIC);

    private static List<BlockPos> addedPositions(Set<BlockPos> before, Set<BlockPos> after) {
        ArrayList<BlockPos> added = new ArrayList<>();
        for (BlockPos position : after) {
            if (!before.contains(position)) added.add(position);
        }
        added.sort(LEXICOGRAPHIC);
        return List.copyOf(added);
    }

    private static int comparePositions(List<BlockPos> left, List<BlockPos> right) {
        int count = Math.min(left.size(), right.size());
        for (int index = 0; index < count; index++) {
            int compared = LEXICOGRAPHIC.compare(left.get(index), right.get(index));
            if (compared != 0) return compared;
        }
        return Integer.compare(left.size(), right.size());
    }

    private record ResolvedAction(ActionRequest request, List<BlockPos> footprint) {}

    private record CandidateChoice(
            VanillaPlacementRecipeResolver.SupportHint support,
            LinkedHashSet<BlockPos> footprint,
            List<BlockPos> added,
            List<SupportPathStep> path) {}

    private record StagedFinalSupport(BlockState state, String blockEntitySha256) {
        private StagedFinalSupport {
            state = Objects.requireNonNull(state, "staged final support");
            blockEntitySha256 = blockEntitySha256 == null ? "" : blockEntitySha256;
            if (!blockEntitySha256.isEmpty()) {
                sha256Token(blockEntitySha256, "staged final support block-entity hash");
            }
        }
    }

    private record SupportPathResult(List<SupportPathStep> steps) {
        private SupportPathResult {
            steps = List.copyOf(Objects.requireNonNull(steps, "support path"));
        }
    }

    /** Returns action plans in bottom-up runtime order without changing persisted canonical order. */
    static List<ActionPlan> executionOrderedActions(List<ActionPlan> actions) {
        Objects.requireNonNull(actions, "actions");
        ArrayList<ActionPlan> ordered = new ArrayList<>(actions);
        ordered.sort(Comparator.comparing(ActionPlan::target, EXECUTION_ORDER));
        return List.copyOf(ordered);
    }

    private static boolean copyPositions(Set<BlockPos> destination, Set<BlockPos> source) {
        try {
            for (BlockPos position : source) {
                destination.add(Objects.requireNonNull(position, "excluded position").immutable());
            }
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String sha256Token(String value, String field) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(field + " must be lowercase SHA-256");
        }
        return value;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte entry : digest) {
                int unsigned = entry & 0xff;
                result.append(Character.forDigit(unsigned >>> 4, 16));
                result.append(Character.forDigit(unsigned & 0x0f, 16));
            }
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
