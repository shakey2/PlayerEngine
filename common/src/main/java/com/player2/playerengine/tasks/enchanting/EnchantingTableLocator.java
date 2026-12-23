package com.player2.playerengine.tasks.enchanting;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.tasks.movement.GetCloseToBlockTask;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import com.player2.playerengine.util.helpers.LookHelper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

/**
 * Bounded loaded-table discovery for the physical enchanting command.  The
 * locator never loads chunks, places a table, or chooses a second target after
 * a table has been frozen.
 */
public final class EnchantingTableLocator {
    public static final int WINDOW_VISITS = 40;
    public static final int SCANNER_CYCLE_BOUND = 4096;
    public static final double SEARCH_RADIUS_BLOCKS = 48.0D;
    public static final double INTERACTION_REACH_BLOCKS = 3.5D;
    public static final int MAX_CANDIDATE_ATTEMPTS = 8;
    public static final int APPROACH_STALL_TICKS = 200;
    public static final int NEGATIVE_CACHE_ALLOWED_FAILURES = 1;

    public record CandidateRound(List<BlockPos> candidates, int nextCursor, int visited) {
        public CandidateRound {
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
            if (nextCursor < 0 || visited < 0) throw new IllegalArgumentException("round bounds are negative");
        }
    }

    public record Attempt(BlockPos position, long startedTick, int attemptNumber) {
        public Attempt {
            position = Objects.requireNonNull(position, "position").immutable();
            if (startedTick < 0L || attemptNumber < 1 || attemptNumber > MAX_CANDIDATE_ATTEMPTS) {
                throw new IllegalArgumentException("attempt is outside the bounded contract");
            }
        }
    }

    public CandidateRound scanRound(
            BlockScanner scanner,
            ServerLevel level,
            ResourceKey<Level> frozenDimension,
            BlockPos frozenOrigin,
            int cursor,
            Set<BlockPos> attempted) {
        Objects.requireNonNull(scanner, "scanner");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(frozenDimension, "frozenDimension");
        Objects.requireNonNull(frozenOrigin, "frozenOrigin");
        Set<BlockPos> seen = attempted == null ? Set.of() : new HashSet<>(attempted);
        BlockScanner.KnownLocationWindow window = scanner.getKnownLocationsWindow(
                normalizeCursor(cursor), WINDOW_VISITS, SCANNER_CYCLE_BOUND, Blocks.ENCHANTING_TABLE);
        double radiusSquared = SEARCH_RADIUS_BLOCKS * SEARCH_RADIUS_BLOCKS;
        List<BlockPos> candidates = new ArrayList<>();
        if (level.dimension().equals(frozenDimension)) {
            for (BlockPos position : window.locations()) {
                BlockPos immutable = position.immutable();
                if (seen.contains(immutable) || scanner.isUnreachable(immutable)
                        || !ChunkReadiness.isReady(level, immutable)
                        || !level.getBlockState(immutable).is(Blocks.ENCHANTING_TABLE)
                        || frozenOrigin.distSqr(immutable) > radiusSquared) {
                    continue;
                }
                candidates.add(immutable);
            }
        }
        candidates = new ArrayList<>(sortCandidates(candidates, frozenOrigin));
        return new CandidateRound(candidates, window.nextCursor(), window.visited());
    }

    /** Pure deterministic distance/signed-packed-position ordering fixture seam. */
    public static List<BlockPos> sortCandidates(List<BlockPos> candidates, BlockPos frozenOrigin) {
        Objects.requireNonNull(candidates, "candidates");
        Objects.requireNonNull(frozenOrigin, "frozenOrigin");
        List<BlockPos> copy = new ArrayList<>();
        for (BlockPos candidate : candidates) {
            if (candidate != null) copy.add(candidate.immutable());
        }
        copy.sort(Comparator
                .comparingDouble((BlockPos pos) -> frozenOrigin.distSqr(pos))
                .thenComparingLong(BlockPos::asLong));
        return List.copyOf(copy);
    }

    public Optional<BlockPos> firstUnattempted(CandidateRound round, Set<BlockPos> attempted) {
        if (round == null) return Optional.empty();
        Set<BlockPos> seen = attempted == null ? Set.of() : attempted;
        return round.candidates().stream().filter(position -> !seen.contains(position)).findFirst();
    }

    public GetCloseToBlockTask approachTask(BlockPos position) {
        return new GetCloseToBlockTask(Objects.requireNonNull(position, "position").immutable());
    }

    /** Center-distance gate followed by the existing exact ray-trace reach seam. */
    public boolean isReached(PlayerEngineController controller, BlockPos position) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(position, "position");
        if (controller.getWorld() == null || !ChunkReadiness.isReady(controller.getWorld(), position)
                || !controller.getWorld().getBlockState(position).is(Blocks.ENCHANTING_TABLE)) {
            return false;
        }
        if (controller.getEntity() == null
                || controller.getEntity().position().distanceToSqr(position.getX() + 0.5D,
                position.getY() + 0.5D, position.getZ() + 0.5D)
                >= INTERACTION_REACH_BLOCKS * INTERACTION_REACH_BLOCKS) {
            return false;
        }
        return LookHelper.getReach(controller, position, null).isPresent();
    }

    public boolean stalled(long nowTick, Attempt attempt) {
        return attempt != null && nowTick >= attempt.startedTick()
                && nowTick - attempt.startedTick() >= APPROACH_STALL_TICKS;
    }

    /** Records one bounded failure in the existing scanner cache; no second cache is invented. */
    public void recordFailure(BlockScanner scanner, BlockPos position) {
        Objects.requireNonNull(scanner, "scanner").requestBlockUnreachable(
                Objects.requireNonNull(position, "position").immutable(), NEGATIVE_CACHE_ALLOWED_FAILURES);
    }

    public boolean attemptBudgetExhausted(int attempts) {
        return attempts >= MAX_CANDIDATE_ATTEMPTS;
    }

    private static int normalizeCursor(int cursor) {
        if (cursor < 0 || cursor >= SCANNER_CYCLE_BOUND) {
            throw new IllegalArgumentException("cursor must be within scanner cycle bound");
        }
        return cursor;
    }
}
