package com.player2.playerengine.tasks.construction.schematic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A bounded, immutable live scan of one frozen schematic site.  It is deliberately not a persisted
 * action list: every pass is derived from the current world and the root's settled ownership proof.
 */
public final class SchematicRepairPlan {
    public static final int MAX_UNITS = 65_536;

    public enum Classification {
        EXACT,
        REPAIRABLE_MISSING,
        REPAIRABLE_OWNED_DRIFT,
        CONSTRUCTION_OBSTACLE,
        FOREIGN_CONFLICT,
        UNLOADED,
        UNSAFE
    }

    public record DesiredUnit(
            String unitId,
            BlockPos target,
            BlockState desired,
            String recipeId,
            boolean requiredAir,
            boolean actionClearance,
            boolean payloadRequired
    ) {
        public DesiredUnit(String unitId, BlockPos target, BlockState desired, String recipeId,
                           boolean requiredAir, boolean actionClearance) {
            this(unitId, target, desired, recipeId, requiredAir, actionClearance, false);
        }

        public DesiredUnit {
            unitId = token(unitId, "unitId");
            target = Objects.requireNonNull(target, "target").immutable();
            desired = Objects.requireNonNull(desired, "desired");
            recipeId = token(recipeId, "recipeId");
        }
    }

    public record Observation(
            BlockState observed,
            boolean loaded,
            boolean ownedByOperation,
            boolean protectedByOther,
            boolean safeToMutate,
            boolean payloadExact
    ) {
        public Observation(BlockState observed, boolean loaded, boolean ownedByOperation,
                           boolean protectedByOther, boolean safeToMutate) {
            this(observed, loaded, ownedByOperation, protectedByOther, safeToMutate, true);
        }

        public Observation {
            observed = Objects.requireNonNull(observed, "observed");
        }

        public static Observation unloaded() {
            return new Observation(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                    false, false, false, false, false);
        }
    }

    public record Unit(
            DesiredUnit desired,
            BlockState observed,
            Classification classification,
            String reasonToken
    ) {
        public Unit {
            desired = Objects.requireNonNull(desired, "desired");
            observed = Objects.requireNonNull(observed, "observed");
            classification = Objects.requireNonNull(classification, "classification");
            reasonToken = token(reasonToken, "reasonToken");
        }

        public BlockPos target() { return desired.target(); }
        public BlockState desiredState() { return desired.desired(); }
        public String unitId() { return desired.unitId(); }
        public boolean actionable() {
            return classification == Classification.REPAIRABLE_MISSING
                    || classification == Classification.REPAIRABLE_OWNED_DRIFT
                    || classification == Classification.CONSTRUCTION_OBSTACLE;
        }
    }

    private final List<Unit> units;
    private final int pass;
    private final int noProgressRepeats;

    public SchematicRepairPlan(List<Unit> units, int pass, int noProgressRepeats) {
        Objects.requireNonNull(units, "units");
        if (units.size() > MAX_UNITS || pass < 0 || noProgressRepeats < 0) {
            throw new IllegalArgumentException("repair plan bounds exceeded");
        }
        List<Unit> ordered = new ArrayList<>(units);
        ordered.sort(Comparator.comparing(Unit::classification)
                .thenComparingInt(unit -> unit.target().getY())
                .thenComparingInt(unit -> unit.target().getX())
                .thenComparingInt(unit -> unit.target().getZ())
                .thenComparing(Unit::unitId));
        this.units = List.copyOf(ordered);
        this.pass = pass;
        this.noProgressRepeats = noProgressRepeats;
    }

    /** Freshly scans every desired unit using a live-state observer. */
    public static SchematicRepairPlan scan(
            List<DesiredUnit> desiredUnits,
            Function<BlockPos, Observation> observer,
            int pass,
            int noProgressRepeats) {
        return scan(desiredUnits, observer, pass, noProgressRepeats, false);
    }

    /** New construction clears current obstacles without claiming that it placed them. */
    public static SchematicRepairPlan scan(
            List<DesiredUnit> desiredUnits,
            Function<BlockPos, Observation> observer,
            int pass,
            int noProgressRepeats,
            boolean newBuild) {
        Objects.requireNonNull(desiredUnits, "desiredUnits");
        Objects.requireNonNull(observer, "observer");
        if (desiredUnits.size() > MAX_UNITS) throw new IllegalArgumentException("too many schematic units");
        List<Unit> scanned = new ArrayList<>(desiredUnits.size());
        for (DesiredUnit desired : desiredUnits) {
            Observation observation = Objects.requireNonNull(observer.apply(desired.target()),
                    "live observation");
            Classification classification = newBuild
                    ? classifyConstruction(desired, observation) : classify(desired, observation);
            scanned.add(new Unit(desired, observation.observed(), classification,
                    newBuild && classification == Classification.REPAIRABLE_MISSING ? "missing"
                            : classification == Classification.CONSTRUCTION_OBSTACLE
                            ? "construction_obstacle" : reason(desired, observation)));
        }
        return new SchematicRepairPlan(scanned, pass, noProgressRepeats);
    }

    static Classification classifyConstruction(DesiredUnit desired, Observation observation) {
        if (!observation.loaded()) return Classification.UNLOADED;
        if (observation.protectedByOther()) return Classification.FOREIGN_CONFLICT;
        if (!observation.safeToMutate() && !desired.desired().equals(observation.observed())) {
            return Classification.UNSAFE;
        }
        if (desired.desired().equals(observation.observed())
                && (!desired.payloadRequired() || observation.payloadExact())) return Classification.EXACT;
        if (observation.observed().isAir()) return Classification.REPAIRABLE_MISSING;
        if (!desired.desired().isAir() && (observation.observed().canBeReplaced()
                || VanillaPlacementRecipeResolver.nextActionState(
                        desired.desired(), observation.observed()).isPresent())) {
            return Classification.REPAIRABLE_MISSING;
        }
        if (observation.ownedByOperation() && !desired.desired().isAir()) {
            return Classification.REPAIRABLE_OWNED_DRIFT;
        }
        return Classification.CONSTRUCTION_OBSTACLE;
    }

    /** Deterministic classifier used by both the live root and the pure test matrix. */
    public static Classification classify(DesiredUnit desired, Observation observation) {
        Objects.requireNonNull(desired, "desired");
        Objects.requireNonNull(observation, "observation");
        if (!observation.loaded()) return Classification.UNLOADED;
        if (observation.protectedByOther()) return Classification.FOREIGN_CONFLICT;
        if (!observation.safeToMutate() && !desired.desired().equals(observation.observed())) {
            return Classification.UNSAFE;
        }
        if (desired.desired().equals(observation.observed())) {
            if (!desired.payloadRequired() || observation.payloadExact()) return Classification.EXACT;
            if (desired.requiredAir() || desired.actionClearance()) return Classification.UNSAFE;
            return observation.ownedByOperation()
                    ? Classification.REPAIRABLE_OWNED_DRIFT : Classification.FOREIGN_CONFLICT;
        }
        if (desired.requiredAir() || desired.actionClearance() || desired.desired().isAir()) {
            return Classification.UNSAFE;
        }
        if (observation.observed().isAir()) return Classification.REPAIRABLE_MISSING;
        if (observation.ownedByOperation()) return Classification.REPAIRABLE_OWNED_DRIFT;
        return Classification.FOREIGN_CONFLICT;
    }

    public static String reason(DesiredUnit desired, Observation observation) {
        return switch (classify(desired, observation)) {
            case EXACT -> "exact";
            case REPAIRABLE_MISSING -> "missing";
            case REPAIRABLE_OWNED_DRIFT -> "owned_drift";
            case CONSTRUCTION_OBSTACLE -> "construction_obstacle";
            case FOREIGN_CONFLICT -> "foreign_conflict";
            case UNLOADED -> "unloaded";
            case UNSAFE -> "unsafe";
        };
    }

    public List<Unit> units() { return units; }
    public int pass() { return pass; }
    public int noProgressRepeats() { return noProgressRepeats; }
    public long exactCount() { return units.stream().filter(unit -> unit.classification() == Classification.EXACT).count(); }
    public long missingCount() { return units.stream().filter(unit -> unit.classification() == Classification.REPAIRABLE_MISSING).count(); }
    public long ownedDriftCount() { return units.stream().filter(unit -> unit.classification() == Classification.REPAIRABLE_OWNED_DRIFT).count(); }
    public boolean hasForeignConflict() { return units.stream().anyMatch(unit ->
            unit.classification() == Classification.FOREIGN_CONFLICT);
    }
    public boolean hasUnsafe() { return units.stream().anyMatch(unit ->
            unit.classification() == Classification.UNSAFE);
    }
    public boolean hasUnloaded() { return units.stream().anyMatch(unit -> unit.classification() == Classification.UNLOADED); }
    public boolean finalExact() { return units.stream().allMatch(unit -> unit.classification() == Classification.EXACT); }

    /** Bottom-up actions; exact and unsafe cells never become an executable action. */
    public List<Unit> actionableUnits() {
        return units.stream().filter(Unit::actionable)
                .sorted(Comparator.comparingInt((Unit unit) -> unit.target().getY())
                        .thenComparingInt(unit -> unit.target().getX())
                        .thenComparingInt(unit -> unit.target().getZ())
                        .thenComparing(Unit::unitId))
                .toList();
    }

    private static String token(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || value.length() > 128 || !value.matches("[A-Za-z0-9_.:/-]+")) {
            throw new IllegalArgumentException(field + " is not a bounded token");
        }
        return value;
    }
}
