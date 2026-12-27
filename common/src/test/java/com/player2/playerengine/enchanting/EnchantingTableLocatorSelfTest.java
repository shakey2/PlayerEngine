package com.player2.playerengine.enchanting;

import com.player2.playerengine.tasks.enchanting.EnchantingTableLocator;
import java.util.List;
import net.minecraft.core.BlockPos;

/** Pure bounds/tie-break checks for the loaded-table locator seam. */
public final class EnchantingTableLocatorSelfTest {
    private EnchantingTableLocatorSelfTest() {
    }

    public static void main(String[] args) {
        constantsAreFrozen();
        distanceThenSignedPositionOrderIsDeterministic();
        attemptStallAndBudgetAreBounded();
        candidateRoundIsImmutable();
    }

    private static void constantsAreFrozen() {
        assert EnchantingTableLocator.WINDOW_VISITS == 40;
        assert EnchantingTableLocator.SCANNER_CYCLE_BOUND == 4096;
        assert EnchantingTableLocator.SEARCH_RADIUS_BLOCKS == 48.0D;
        assert EnchantingTableLocator.INTERACTION_REACH_BLOCKS == 3.5D;
        assert EnchantingTableLocator.MAX_CANDIDATE_ATTEMPTS == 8;
        assert EnchantingTableLocator.APPROACH_STALL_TICKS == 200;
        assert EnchantingTableLocator.NEGATIVE_CACHE_ALLOWED_FAILURES == 1;
    }

    private static void distanceThenSignedPositionOrderIsDeterministic() {
        BlockPos origin = new BlockPos(0, 64, 0);
        BlockPos nearPositive = new BlockPos(1, 64, 0);
        BlockPos nearNegative = new BlockPos(-1, 64, 0);
        BlockPos far = new BlockPos(0, 64, 2);
        List<BlockPos> sorted = EnchantingTableLocator.sortCandidates(
                List.of(far, nearPositive, nearNegative), origin);
        assert sorted.size() == 3;
        assert sorted.get(0).distSqr(origin) == 1.0D;
        assert sorted.get(1).distSqr(origin) == 1.0D;
        assert Long.compare(sorted.get(0).asLong(), sorted.get(1).asLong()) < 0;
        assert sorted.get(2).equals(far);
    }

    private static void attemptStallAndBudgetAreBounded() {
        EnchantingTableLocator locator = new EnchantingTableLocator();
        EnchantingTableLocator.Attempt attempt =
                new EnchantingTableLocator.Attempt(new BlockPos(0, 64, 0), 10L, 1);
        assert !locator.stalled(209L, attempt);
        assert locator.stalled(210L, attempt);
        assert !locator.attemptBudgetExhausted(7);
        assert locator.attemptBudgetExhausted(8);
    }

    private static void candidateRoundIsImmutable() {
        EnchantingTableLocator.CandidateRound round = new EnchantingTableLocator.CandidateRound(
                List.of(new BlockPos(1, 2, 3)), 40, 40);
        boolean rejected = false;
        try {
            round.candidates().add(new BlockPos(4, 5, 6));
        } catch (UnsupportedOperationException expected) {
            rejected = true;
        }
        assert rejected : "candidate round must be immutable";
    }
}
