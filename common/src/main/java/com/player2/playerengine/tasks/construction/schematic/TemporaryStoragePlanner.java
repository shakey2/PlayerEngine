package com.player2.playerengine.tasks.construction.schematic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Pure, deterministic temporary-storage site selection. */
public final class TemporaryStoragePlanner {

    /** Lexicographic order is frozen as x, then y, then z. */
    private static final Comparator<BlockPos> LEXICOGRAPHIC = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    public enum SelectionCode {
        NOT_NEEDED,
        SELECTED,
        CAPACITY_UNAVAILABLE,
        CONTEXT_UNAVAILABLE
    }

    public record SelectionResult(
            SelectionCode code,
            List<BlockPos> positions,
            long shortfallUnits,
            int containersRequired,
            TemporaryStoragePlan.DegradationToken degradation
    ) {
        public SelectionResult {
            code = java.util.Objects.requireNonNull(code, "code");
            positions = positions.stream().map(position -> position.immutable()).toList();
            if (shortfallUnits < 0L || containersRequired < 0) {
                throw new IllegalArgumentException("selection quantities must be non-negative");
            }
            degradation = degradation == null
                    ? TemporaryStoragePlan.DegradationToken.NONE
                    : degradation;
        }

        public boolean selected() {
            return code == SelectionCode.SELECTED;
        }

        public String degradationToken() {
            return degradation.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private TemporaryStoragePlanner() {
    }

    /**
     * Selects the smallest bounded lexicographic set outside every frozen exclusion.  A
     * predicate returning false simply rejects that candidate; an exception fails closed as a
     * typed context degradation.  No predicate is called for unloaded chunks by this class: the
     * implementation supplied to {@link TemporaryStoragePlan.CandidatePredicates} owns that
     * non-loading guarantee.
     */
    public static SelectionResult select(TemporaryStoragePlan.SelectionInput input) {
        if (input == null) {
            throw new IllegalArgumentException("selection input is required");
        }
        TemporaryStoragePlan.StorageNeed need = input.need();
        if (!need.needsStorage()) {
            return new SelectionResult(
                    SelectionCode.NOT_NEEDED,
                    List.of(),
                    0L,
                    0,
                    TemporaryStoragePlan.DegradationToken.NONE);
        }

        int required = need.containersRequired();
        if (required < 1 || required > need.maxContainers()) {
            return unavailable(
                    SelectionCode.CAPACITY_UNAVAILABLE,
                    need,
                    TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE);
        }

        Set<BlockPos> excluded = new HashSet<>();
        addAll(excluded, input.frozenFootprint());
        addAll(excluded, input.clearance());
        addAll(excluded, input.finalCells());
        addAll(excluded, input.requiredAir());

        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos candidate : input.candidates()) {
            if (!excluded.contains(candidate)) candidates.add(candidate.immutable());
        }
        candidates.sort(LEXICOGRAPHIC);

        List<BlockPos> selected = new ArrayList<>(required);
        BlockPos previous = null;
        try {
            for (BlockPos candidate : candidates) {
                if (candidate.equals(previous)) continue;
                previous = candidate;
                TemporaryStoragePlan.CandidatePredicates predicates = input.predicates();
                if (!predicates.isLoaded(candidate)
                        || !predicates.hasSupport(candidate)
                        || !predicates.protectionAllows(candidate)
                        || !predicates.targetAirOrReplaceable(candidate)
                        || !predicates.withinBuildHeight(candidate)
                        || !predicates.withinWorldBorder(candidate)
                        || !predicates.pairCompatible(
                                candidate, List.copyOf(selected), input.plannedDoubleChest())) {
                    continue;
                }
                selected.add(candidate);
                if (selected.size() == required) {
                    return new SelectionResult(
                            SelectionCode.SELECTED,
                            selected,
                            need.shortfallUnits(),
                            required,
                            TemporaryStoragePlan.DegradationToken.NONE);
                }
            }
        } catch (RuntimeException unavailable) {
            return unavailable(
                    SelectionCode.CONTEXT_UNAVAILABLE,
                    need,
                    TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        }
        return unavailable(
                SelectionCode.CAPACITY_UNAVAILABLE,
                need,
                TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE);
    }

    private static SelectionResult unavailable(
            SelectionCode code,
            TemporaryStoragePlan.StorageNeed need,
            TemporaryStoragePlan.DegradationToken token) {
        return new SelectionResult(
                code,
                List.of(),
                need.shortfallUnits(),
                need.containersRequired(),
                token);
    }

    private static void addAll(Set<BlockPos> destination, List<BlockPos> positions) {
        for (BlockPos position : positions) destination.add(position);
    }
}
