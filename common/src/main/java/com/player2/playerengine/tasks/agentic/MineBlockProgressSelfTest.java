package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.tasks.agentic.MineBlockTask.SkipFilter;
import com.player2.playerengine.tasks.agentic.MineBlockTask.TargetCase;
import com.player2.playerengine.tasks.agentic.MineBlockTask.TargetFacts;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** The mine task's progress limit, skip list and decisions, with fake clocks and positions. */
public final class MineBlockProgressSelfTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private static final BlockPos TARGET = new BlockPos(3, 64, 0);
    private static final BlockPos ON_THE_WAY = new BlockPos(1, 64, 0);
    private static final String WORLD = "minecraft:overworld";
    private static final String ORE = "minecraft:iron_ore";

    private MineBlockProgressSelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        endlessBreakEndsAtItsAllowance();
        slowBreakIsNeverGivenUp();
        oldProgressDoesNotCount();
        walkingIsBounded();
        furtherDugPositionsDoNotCount();
        deadlineUsesNoFloor();
        skipListEntries();
        selectionCountsEarlierSkips();
        targetCasesInOrder();
        resultsWithoutTarget();
        fluidCountsAsBroken();
        System.out.println("MineBlockProgressSelfTest passed");
    }

    /** Ticks until the target is given up; -1 when it isn't within {@code limit}. */
    private static int stallsAfter(MineBlockProgressLimit progress, BlockPos feet, BlockPos breaking, int stage,
            double ticksPerStage, int limit) {
        for (int tick = 1; tick <= limit; tick++) {
            progress.tick(feet, breaking, stage, ticksPerStage);
            if (progress.stalled()) return tick;
        }
        return -1;
    }

    private static void endlessBreakEndsAtItsAllowance() {
        // The first tick shows stage 0, which is new; the idle ticks start after it.
        check(stallsAfter(limit(), FEET, TARGET, 0, 10.0, 5_000) == 401, "a fast block ends at the floor");
        check(stallsAfter(limit(), FEET, TARGET, 0, 500.0, 5_000) == 1_501, "obsidian by hand starts at 1,500 ticks");
        check(stallsAfter(limit(), FEET, TARGET, 0, 0.0, 5_000) == 401, "without speed the floor applies");
        check(stallsAfter(limit(), FEET, null, -1, 0.0, 5_000) == 400, "standing still without a break");
        // The live counter goes on past the last stage while the break doesn't finish.
        MineBlockProgressLimit counting = limit();
        int tick = 0;
        while (!counting.stalled() && tick < 5_000) counting.tick(FEET, TARGET, tick++ / 10, 10.0);
        check(tick == 91 + 400, "stages past the last one are no progress: " + tick);
        // One tick off the ground makes the block five times slower, or faster again: the larger value stays.
        MineBlockProgressLimit jumped = limit();
        jumped.tick(FEET, TARGET, 0, 300.0);
        jumped.tick(FEET, TARGET, 0, 1_500.0);
        jumped.tick(FEET, TARGET, 0, 300.0);
        check(jumped.allowance() == 4_500.0, "allowance " + jumped.allowance());
    }

    private static void slowBreakIsNeverGivenUp() {
        MineBlockProgressLimit progress = limit();
        for (int tick = 0; tick < 5_000; tick++) {
            progress.tick(FEET, TARGET, tick / 500, 500.0);
            check(!progress.stalled(), "gave up a slow break at tick " + tick);
        }
        // Interrupted at stage 7 and started again: 8 stages are replayed before a new one shows.
        MineBlockProgressLimit restarted = limit();
        for (int tick = 0; tick < 4_000; tick++) restarted.tick(FEET, TARGET, tick / 500, 500.0);
        for (int tick = 0; tick < 5_000; tick++) {
            restarted.tick(FEET, TARGET, tick / 500, 500.0);
            check(!restarted.stalled(), "gave up a restarted break at tick " + tick);
        }
    }

    private static void oldProgressDoesNotCount() {
        MineBlockProgressLimit replayed = limit();
        for (int tick = 0; tick < 50; tick++) replayed.tick(FEET, TARGET, tick / 10, 10.0);
        int idle = replayed.idleTicks();
        for (int tick = 0; tick < 50; tick++) replayed.tick(FEET, TARGET, tick / 10, 10.0);
        check(replayed.idleTicks() == idle + 50, "a restarted break looked like progress");

        MineBlockProgressLimit pacing = limit();
        int ticks = 0;
        while (!pacing.stalled() && ticks < 5_000) pacing.tick(FEET.offset(ticks++ % 3, 0, 0), null, -1, 0.0);
        check(ticks == 403, "walking back and forth put the limit off: " + ticks);
        // Pause, meal, preemption and an unready chunk: the owner doesn't tick, and nothing else moves the counts.
        MineBlockProgressLimit paused = limit();
        for (int tick = 0; tick < 399; tick++) paused.tick(FEET, null, -1, 0.0);
        check(!paused.stalled() && paused.idleTicks() == 399, "only counted ticks count");
        paused.tick(FEET, null, -1, 0.0);
        check(paused.stalled(), "the count goes on where it stopped");
    }

    private static void walkingIsBounded() {
        MineBlockProgressLimit wandering = limit();
        int ticks = 0;
        while (!wandering.stalled() && ticks < 5_000) wandering.tick(FEET.offset(0, 0, ++ticks), null, -1, 0.0);
        check(ticks == MineBlockProgressLimit.APPROACH_LIMIT_TICKS, "new positions alone lasted " + ticks);

        MineBlockProgressLimit detour = limit();
        for (int tick = 1; tick < MineBlockProgressLimit.APPROACH_LIMIT_TICKS; tick++) {
            detour.tick(FEET.offset(0, 0, -tick / 4), null, -1, 0.0);
            check(!detour.stalled(), "a detour was given up at tick " + tick);
        }
        detour.tick(FEET, TARGET, 0, 10.0);
        check(!detour.stalled() && detour.idleTicks() == 0, "the first crack ends the approach");
    }

    private static void furtherDugPositionsDoNotCount() {
        MineBlockProgressLimit digging = limit();
        for (int i = 0; i < MineBlockProgressLimit.MAX_DUG_POSITIONS; i++) {
            digging.tick(FEET, ON_THE_WAY.offset(0, 0, i), 0, 10.0);
            check(digging.idleTicks() == 0, "digging on the way is progress");
        }
        digging.tick(FEET, TARGET.offset(50, 0, 0), 0, 10.0);
        check(digging.idleTicks() == 1, "one position too many counted");
        digging.tick(FEET, ON_THE_WAY, 1, 10.0);
        check(digging.idleTicks() == 0, "a known position still counts");
    }

    private static void deadlineUsesNoFloor() {
        MineBlockProgressLimit fast = limit();
        for (int tick = 0; tick < 100; tick++) fast.tick(FEET, TARGET, 0, 10.0);
        check(!fast.stalledAtDeadline(), "99 idle ticks are too few");
        fast.tick(FEET, TARGET, 0, 10.0);
        check(fast.stalledAtDeadline() && !fast.stalled(), "100 idle ticks are enough at the deadline");
        MineBlockProgressLimit slow = limit();
        for (int tick = 0; tick < 300; tick++) slow.tick(FEET, TARGET, 0, 100.0);
        check(!slow.stalledAtDeadline(), "a slow block needs its own time");
        slow.tick(FEET, TARGET, 0, 100.0);
        check(slow.stalledAtDeadline(), "300 idle ticks are 1.5 times two stages");
    }

    private static void skipListEntries() {
        MineTargetSkipList skips = new MineTargetSkipList();
        BlockPos.MutableBlockPos cursor = TARGET.mutable();
        skips.add(WORLD, cursor, ORE, 7, 1_000);
        cursor.set(0, 0, 0);
        check(skips.find(WORLD, TARGET, ORE, 6_999).orElseThrow()
                .equals(new MineTargetSkipList.Entry(WORLD, TARGET, ORE, 7_000, 7)), "the entry keeps its request");
        check(skips.find("minecraft:the_nether", TARGET, ORE, 1_000).isEmpty() && skips.size() == 1,
                "another dimension");
        check(skips.find(WORLD, TARGET, ORE, 7_000).isEmpty() && skips.size() == 0, "expired after 6,000 ticks");
        skips.add(WORLD, TARGET, ORE, 7, 1_000);
        check(skips.find(WORLD, TARGET, "minecraft:stone", 1_001).isEmpty() && skips.size() == 0, "a changed block");

        for (int i = 0; i < MineTargetSkipList.MAX_ENTRIES; i++) {
            skips.add(WORLD, TARGET.above(i), ORE, 7, i == 5 ? 10 : 100 + i);
        }
        skips.add(WORLD, TARGET.above(6), ORE, 8, 500);
        check(skips.size() == 256 && skips.find(WORLD, TARGET.above(5), ORE, 500).isPresent(),
                "adding a known block needs no room");
        skips.add(WORLD, TARGET.above(300), ORE, 8, 500);
        check(skips.size() == 256 && skips.find(WORLD, TARGET.above(5), ORE, 500).isEmpty(),
                "the entry that expires soonest makes room");
        check(skips.find(WORLD, TARGET, ORE, 500).isPresent(), "the others stay");
        skips.add(WORLD, TARGET.above(301), ORE, 8, 6_200);
        check(skips.size() < 256 && skips.find(WORLD, TARGET.above(300), ORE, 6_200).isPresent(),
                "expired entries go first");
    }

    private static void selectionCountsEarlierSkips() {
        MineTargetSkipList skips = new MineTargetSkipList();
        skips.add(WORLD, new BlockPos(1, 64, 0), ORE, 1, 0);
        skips.add(WORLD, new BlockPos(2, 64, 0), ORE, 2, 0);
        skips.add(WORLD, new BlockPos(40, 64, 0), ORE, 1, 0);
        SkipFilter filter = new SkipFilter(skips, WORLD, 10, 2, Vec3.atBottomCenterOf(FEET), 32.0);
        check(!filter.allows(new BlockPos(1, 64, 0), ORE) && !filter.allows(new BlockPos(2, 64, 0), ORE)
                && !filter.allows(new BlockPos(40, 64, 0), ORE), "skipped blocks are left out");
        check(filter.allows(TARGET, ORE), "other blocks are not");
        check(filter.earlier() == 1, "only another request's entry in range counts: " + filter.earlier());
        check(filter.allows(new BlockPos(1, 64, 0), "minecraft:stone") && filter.earlier() == 1, "a changed block");
    }

    private static void targetCasesInOrder() {
        // Each row turns off the first remaining cause; everything after it still holds.
        cases(TargetCase.PENDING_HARVEST, new TargetFacts(true, false, true, false, true, true, true));
        cases(TargetCase.MISSING_CHUNK, new TargetFacts(false, false, true, false, true, true, true));
        cases(TargetCase.BROKEN, new TargetFacts(false, true, true, false, true, true, true));
        cases(TargetCase.CHANGED_TARGET, new TargetFacts(false, true, true, false, false, true, true));
        cases(TargetCase.CHANGED_TARGET, new TargetFacts(false, true, false, false, true, true, true));
        cases(TargetCase.FAILED_ROUTE, new TargetFacts(false, true, true, true, false, true, true));
        cases(TargetCase.STALLED_BREAK, new TargetFacts(false, true, true, true, false, false, true));
        cases(TargetCase.STALLED_BREAK, new TargetFacts(false, true, false, true, false, false, true));
        cases(TargetCase.WORKING, new TargetFacts(false, true, true, true, false, false, false));
    }

    private static void cases(TargetCase expected, TargetFacts facts) {
        TargetCase actual = MineBlockTask.classifyTarget(facts);
        check(actual == expected, facts + " is " + actual + ", not " + expected);
    }

    private static void resultsWithoutTarget() {
        for (boolean mined : new boolean[]{false, true}) {
            for (boolean skipped : new boolean[]{false, true}) {
                // Rule 1: the last target given up since the last broken block decides.
                for (String last : new String[]{"path_material_route_unknown", "path_material_target_unreachable",
                        "path_material_chunk_unavailable", "path_material_target_changed", MineSkipReport.REASON}) {
                    result(last, last, skipped, mined);
                }
            }
            result(MineSkipReport.REASON, null, true, mined);
        }
        result("no_target_block_in_range", null, false, false);
        result("no_more_blocks_in_range", null, false, true);
        // The cause that rule 1 and rule 2 name.
        check(new MineSkipReport(1, 0, 3).kind() == MineSkipReport.Kind.STALLED
                && new MineSkipReport(1, 1, 3).kind() == MineSkipReport.Kind.MIXED
                && new MineSkipReport(0, 2, 3).kind() == MineSkipReport.Kind.NO_ROUTE
                && new MineSkipReport(0, 0, 3).kind() == MineSkipReport.Kind.EARLIER, "the cause of a skip result");
    }

    private static void result(String expected, String lastGivenUp, boolean skippedInRange, boolean mined) {
        String actual = MineBlockTask.resultWithoutTarget(lastGivenUp, skippedInRange, mined);
        check(expected.equals(actual), expected + " expected, not " + actual);
    }

    private static void fluidCountsAsBroken() {
        check(MineBlockTask.brokenAway(Blocks.AIR.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.CAVE_AIR.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.WATER.defaultBlockState())
                && MineBlockTask.brokenAway(Blocks.LAVA.defaultBlockState()), "air and plain fluids");
        check(!MineBlockTask.brokenAway(Blocks.STONE.defaultBlockState())
                && !MineBlockTask.brokenAway(Blocks.SEAGRASS.defaultBlockState()), "blocks");
    }

    private static MineBlockProgressLimit limit() {
        return new MineBlockProgressLimit(FEET);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
