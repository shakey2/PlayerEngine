package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.ResourceKey;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Executable pure checks for temporary-storage capacity and deterministic site selection. */
public final class TemporaryStoragePlannerSelfTest {

    private TemporaryStoragePlannerSelfTest() {
    }

    public static void runAll() {
        noStorageTriggerDoesNotSelectCandidates();
        triggerSelectsFrozenSafeCandidatesLexicographically();
        insufficientCandidatesAreTypedAndBounded();
        predicateFailureIsContextUnavailable();
        exactKeyPackingUsesPhysicalSlots();
        candidateWorldBoundsAndPairSafetyAreApplied();
        plannedDoubleChestUsesExplicitPairSemantics();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("TemporaryStoragePlannerSelfTest: all checks passed");
    }

    private static void noStorageTriggerDoesNotSelectCandidates() {
        CountingPredicates predicates = new CountingPredicates();
        TemporaryStoragePlan.SelectionInput input = input(
                List.of(new BlockPos(5, 64, 5)),
                List.of(), List.of(), List.of(), List.of(),
                predicates,
                new TemporaryStoragePlan.StorageNeed(10, 10, 27, 2));
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input);
        require(result.code() == TemporaryStoragePlanner.SelectionCode.NOT_NEEDED,
                "available capacity must suppress storage placement");
        require(result.positions().isEmpty() && predicates.calls == 0,
                "no-trigger planning must not probe or select a candidate");
    }

    private static void triggerSelectsFrozenSafeCandidatesLexicographically() {
        CountingPredicates predicates = new CountingPredicates();
        predicates.blockedProtection.add(new BlockPos(5, 64, 5));
        TemporaryStoragePlan.SelectionInput input = input(
                List.of(
                        new BlockPos(8, 64, 5),
                        new BlockPos(2, 64, 5),
                        new BlockPos(5, 64, 5),
                        new BlockPos(3, 64, 5),
                        new BlockPos(1, 64, 5)),
                List.of(new BlockPos(1, 64, 5)),
                List.of(new BlockPos(2, 64, 5)),
                List.of(new BlockPos(9, 64, 9)),
                List.of(new BlockPos(7, 64, 7)),
                predicates,
                new TemporaryStoragePlan.StorageNeed(55, 1, 27, 3));
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input);
        require(result.code() == TemporaryStoragePlanner.SelectionCode.SELECTED,
                "a shortfall must trigger bounded storage selection");
        require(result.positions().equals(List.of(
                        new BlockPos(3, 64, 5), new BlockPos(8, 64, 5))),
                "selection must be lexicographic after all frozen exclusions and predicates");
        require(result.containersRequired() == 2 && result.shortfallUnits() == 54,
                "selection reports exact bounded shortfall and chest count");
    }

    private static void insufficientCandidatesAreTypedAndBounded() {
        TemporaryStoragePlan.SelectionInput input = input(
                List.of(new BlockPos(0, 64, 0)),
                List.of(), List.of(), List.of(), List.of(),
                new CountingPredicates(),
                new TemporaryStoragePlan.StorageNeed(100, 0, 27, 2));
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input);
        require(result.code() == TemporaryStoragePlanner.SelectionCode.CAPACITY_UNAVAILABLE,
                "a shortage without enough safe sites is typed capacity unavailability");
        require(result.positions().isEmpty()
                        && result.degradation() == TemporaryStoragePlan.DegradationToken.CAPACITY_UNAVAILABLE
                        && "capacity_unavailable".equals(result.degradationToken()),
                "unavailable selection never returns a partial candidate list");
    }

    private static void predicateFailureIsContextUnavailable() {
        TemporaryStoragePlan.CandidatePredicates predicates = new TemporaryStoragePlan.CandidatePredicates() {
            @Override
            public boolean isLoaded(BlockPos position) {
                throw new IllegalStateException("fixture context unavailable");
            }

            @Override
            public boolean hasSupport(BlockPos position) {
                return true;
            }

            @Override
            public boolean protectionAllows(BlockPos position) {
                return true;
            }

            @Override
            public boolean targetAirOrReplaceable(BlockPos position) {
                return true;
            }

            @Override
            public boolean withinBuildHeight(BlockPos position) {
                return true;
            }

            @Override
            public boolean withinWorldBorder(BlockPos position) {
                return true;
            }

            @Override
            public boolean pairCompatible(
                    BlockPos candidate, List<BlockPos> selected, boolean plannedDoubleChest) {
                return true;
            }
        };
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input(
                List.of(new BlockPos(0, 64, 0)), List.of(), List.of(), List.of(), List.of(),
                predicates, new TemporaryStoragePlan.StorageNeed(2, 0, 27, 1)));
        require(result.code() == TemporaryStoragePlanner.SelectionCode.CONTEXT_UNAVAILABLE
                        && result.degradation() == TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT
                        && "waiting_context".equals(result.degradationToken()),
                "predicate faults fail closed as waiting context rather than a partial plan");
    }

    private static void exactKeyPackingUsesPhysicalSlots() {
        TemporaryStoragePlan.StackDemand unstackable = new TemporaryStoragePlan.StackDemand(
                ResourceKey.simple("minecraft:item", "minecraft:unstackable-fixture"),
                27, 0, 1);
        TemporaryStoragePlan.StackDemand stackable = new TemporaryStoragePlan.StackDemand(
                ResourceKey.simple("minecraft:item", "minecraft:stackable-fixture"),
                64, 0, 64);
        TemporaryStoragePlan.StorageNeed need = new TemporaryStoragePlan.StorageNeed(
                91, 0, 27, 4, List.of(unstackable, stackable));
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input(
                List.of(new BlockPos(0, 64, 0), new BlockPos(3, 64, 0)),
                List.of(), List.of(), List.of(), List.of(), new CountingPredicates(), need));
        require(result.code() == TemporaryStoragePlanner.SelectionCode.SELECTED
                        && result.containersRequired() == 2
                        && need.slotsRequired() == 28,
                "distinct exact keys and unstackable stack sizes pack by physical slots");
    }

    private static void candidateWorldBoundsAndPairSafetyAreApplied() {
        CountingPredicates predicates = new CountingPredicates();
        predicates.blockedAir.add(new BlockPos(0, 64, 0));
        predicates.blockedHeight.add(new BlockPos(1, 64, 0));
        predicates.blockedBorder.add(new BlockPos(2, 64, 0));
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input(
                List.of(
                        new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                        new BlockPos(3, 64, 0), new BlockPos(4, 64, 0), new BlockPos(6, 64, 0)),
                List.of(), List.of(), List.of(), List.of(), predicates,
                new TemporaryStoragePlan.StorageNeed(54, 0, 27, 2)));
        require(result.selected()
                        && result.positions().equals(List.of(
                        new BlockPos(3, 64, 0), new BlockPos(6, 64, 0))),
                "air/height/border and pair-aware nonadjacency gates are applied before selection");
    }

    private static void plannedDoubleChestUsesExplicitPairSemantics() {
        CountingPredicates predicates = new CountingPredicates();
        TemporaryStoragePlan.SelectionInput input = new TemporaryStoragePlan.SelectionInput(
                "minecraft:overworld",
                List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0)),
                List.of(), List.of(), List.of(), List.of(), predicates,
                new TemporaryStoragePlan.StorageNeed(54, 0, 27, 2), true);
        TemporaryStoragePlanner.SelectionResult result = TemporaryStoragePlanner.select(input);
        require(result.selected()
                        && result.positions().equals(List.of(
                        new BlockPos(0, 64, 0), new BlockPos(1, 64, 0))),
                "a planned double chest explicitly permits its adjacent pair");
    }

    private static TemporaryStoragePlan.SelectionInput input(
            List<BlockPos> candidates,
            List<BlockPos> footprint,
            List<BlockPos> clearance,
            List<BlockPos> finalCells,
            List<BlockPos> requiredAir,
            TemporaryStoragePlan.CandidatePredicates predicates,
            TemporaryStoragePlan.StorageNeed need) {
        return new TemporaryStoragePlan.SelectionInput(
                "minecraft:overworld", candidates, footprint, clearance, finalCells, requiredAir,
                predicates, need, false);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class CountingPredicates implements TemporaryStoragePlan.CandidatePredicates {
        private final Set<BlockPos> blockedProtection = new HashSet<>();
        private final Set<BlockPos> blockedAir = new HashSet<>();
        private final Set<BlockPos> blockedHeight = new HashSet<>();
        private final Set<BlockPos> blockedBorder = new HashSet<>();
        private int calls;

        @Override
        public boolean isLoaded(BlockPos position) {
            calls++;
            return true;
        }

        @Override
        public boolean hasSupport(BlockPos position) {
            calls++;
            return true;
        }

        @Override
        public boolean protectionAllows(BlockPos position) {
            calls++;
            return !blockedProtection.contains(position);
        }

        @Override
        public boolean targetAirOrReplaceable(BlockPos position) {
            calls++;
            return !blockedAir.contains(position);
        }

        @Override
        public boolean withinBuildHeight(BlockPos position) {
            calls++;
            return !blockedHeight.contains(position);
        }

        @Override
        public boolean withinWorldBorder(BlockPos position) {
            calls++;
            return !blockedBorder.contains(position);
        }

        @Override
        public boolean pairCompatible(
                BlockPos candidate,
                List<BlockPos> selected,
                boolean plannedDoubleChest) {
            calls++;
            if (plannedDoubleChest) {
                if (selected.isEmpty()) return true;
                if (selected.size() != 1) return false;
                BlockPos first = selected.get(0);
                return Math.abs((long) first.getX() - candidate.getX())
                        + Math.abs((long) first.getY() - candidate.getY())
                        + Math.abs((long) first.getZ() - candidate.getZ()) == 1L;
            }
            for (BlockPos previous : selected) {
                if (Math.abs((long) previous.getX() - candidate.getX())
                        + Math.abs((long) previous.getY() - candidate.getY())
                        + Math.abs((long) previous.getZ() - candidate.getZ()) <= 1L) {
                    return false;
                }
            }
            return true;
        }
    }
}
