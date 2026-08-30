package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.tasks.farming.FarmBreakToolRequirement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable NEW_BUILD before-state authority for block-to-air clears. */
public final class SchematicPrestateClearPlan {
    /**
     * Covers every distinct clear cell in the already-bounded valid site geometry: final,
     * required-air and clearance sets, every action footprint, and the complete dirt footprint.
     * Occupancy therefore adds work but cannot independently make a valid site inadmissible.
     */
    public static final int MAX_ENTRIES =
            3 * SchematicScaffoldFeasibility.MAX_EXCLUDED_CELLS
                    + SchematicScaffoldFeasibility.MAX_ACTIONS
                    * (VanillaPlacementRecipeResolver.MAX_ITEM_UNITS_PER_UNIT + 1)
                    + SchematicScaffoldFeasibility.MAX_SCAFFOLD_BLOCKS;

    private static final Comparator<BlockPos> POSITION_ORDER = Comparator
            .comparingInt((BlockPos position) -> position.getX())
            .thenComparingInt(position -> position.getY())
            .thenComparingInt(position -> position.getZ());

    public enum Reason {
        FINAL_CONFLICT,
        REQUIRED_AIR,
        ACTION_CLEARANCE,
        SCAFFOLD_SECONDARY
    }

    /** One exact live prestate; raw block-entity NBT is never retained here. */
    public record Entry(
            BlockPos position,
            BlockState expectedState,
            String blockEntityContentSha256,
            FarmBreakToolRequirement toolRequirement,
            Reason reason) {
        public Entry {
            position = Objects.requireNonNull(position, "clear position").immutable();
            expectedState = Objects.requireNonNull(expectedState, "expected clear state");
            if (expectedState.isAir()) {
                throw new IllegalArgumentException("clear state must be non-air");
            }
            blockEntityContentSha256 = Objects.requireNonNull(
                    blockEntityContentSha256, "block-entity content hash");
            if (!blockEntityContentSha256.isEmpty()
                    && !blockEntityContentSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("block-entity content hash must be empty or SHA-256");
            }
            toolRequirement = Objects.requireNonNull(toolRequirement, "tool requirement");
            if (!expectedState.equals(toolRequirement.expectedState())) {
                throw new IllegalArgumentException("tool requirement state does not match clear state");
            }
            reason = Objects.requireNonNull(reason, "clear reason");
        }

        public boolean hasBlockEntityContent() {
            return !blockEntityContentSha256.isEmpty();
        }
    }

    private final List<Entry> entries;

    public SchematicPrestateClearPlan(List<Entry> entries) {
        if (entries == null || entries.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("prestate clear entries are out of bounds");
        }
        ArrayList<Entry> copy = new ArrayList<>(entries.size());
        Set<BlockPos> positions = new HashSet<>();
        for (Entry entry : entries) {
            Entry immutable = Objects.requireNonNull(entry, "clear entry");
            if (!positions.add(immutable.position())) {
                throw new IllegalArgumentException("duplicate prestate clear position");
            }
            copy.add(immutable);
        }
        copy.sort(Comparator.comparing(Entry::position, POSITION_ORDER));
        this.entries = List.copyOf(copy);
    }

    public static SchematicPrestateClearPlan none() {
        return new SchematicPrestateClearPlan(List.of());
    }

    public List<Entry> entries() {
        return entries;
    }

    /** Stable x/y/z order used by later authority codecs and hard-lease construction. */
    public List<BlockPos> positions() {
        return entries.stream().map(Entry::position).toList();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public boolean contains(BlockPos position) {
        return position != null && entries.stream().anyMatch(entry -> entry.position().equals(position));
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof SchematicPrestateClearPlan plan
                && entries.equals(plan.entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }
}
