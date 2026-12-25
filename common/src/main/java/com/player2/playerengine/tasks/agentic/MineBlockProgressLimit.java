package com.player2.playerengine.tasks.agentic;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;

/**
 * How long the mine task keeps one chosen target without progress. One object per target; it survives a transient
 * suspend. The owner calls {@link #tick} only on ticks that count, so a pause, a meal, a preemption or a chunk that
 * isn't ready stops both counts.
 */
final class MineBlockProgressLimit {
    /** 20 s: longer than a path calculation plus a normal stage. */
    static final int STALL_FLOOR_TICKS = 400;
    /** Margin over the time to the next new stage. */
    static final double STALL_FACTOR = 1.5;
    /** Mines shorter than the floor can still mark a stalled block. */
    static final int DEADLINE_MIN_IDLE_TICKS = 100;
    /** 60 s: walking alone can't keep a target longer. */
    static final int APPROACH_LIMIT_TICKS = 1_200;
    /** A two-high tunnel over the largest radius. Bounds memory; stages at further positions don't count. */
    static final int MAX_DUG_POSITIONS = 256;
    /** The last crack stage. The live counter goes on past it while a break doesn't finish: that isn't progress. */
    private static final int LAST_STAGE = 9;

    private final Set<Long> visitedFeet = new HashSet<>();
    private final Map<Long, Integer> bestStages = new HashMap<>();
    private final int approachLimitTicks;
    private int idleTicks;
    private int ticksSinceStage;
    /** Largest time to the next new stage, with its margin, seen since the last progress; 0 while nothing breaks. */
    private double neededTicks;

    MineBlockProgressLimit(BlockPos feet) {
        this(feet, APPROACH_LIMIT_TICKS);
    }

    /** @param approachLimitTicks for a walk whose length is known: how long it may go on without breaking anything */
    MineBlockProgressLimit(BlockPos feet, int approachLimitTicks) {
        this.approachLimitTicks = Math.max(APPROACH_LIMIT_TICKS, approachLimitTicks);
        visitedFeet.add(feet.asLong());
    }

    /**
     * One counted tick.
     *
     * @param feet          the companion's block position
     * @param breaking      the position being mined now, or null
     * @param stage         its crack stage
     * @param ticksPerStage its ticks per crack stage at the current speed; zero or less when it can't advance
     */
    void tick(BlockPos feet, BlockPos breaking, int stage, double ticksPerStage) {
        boolean newStage = breaking != null && recordStage(breaking.asLong(), Math.min(stage, LAST_STAGE));
        boolean newFeet = visitedFeet.add(feet.asLong());
        ticksSinceStage = newStage ? 0 : ticksSinceStage + 1;
        if (newStage || newFeet) {
            idleTicks = 0;
            neededTicks = 0.0;
        } else {
            idleTicks++;
        }
        if (breaking != null && ticksPerStage > 0.0 && Double.isFinite(ticksPerStage)) {
            // A restarted break replays (best + 1) stages before it can show a new one.
            int best = bestStages.getOrDefault(breaking.asLong(), 0);
            neededTicks = Math.max(neededTicks, STALL_FACTOR * (best + 2) * ticksPerStage);
        }
    }

    private boolean recordStage(long position, int stage) {
        if (stage < 0) return false;
        Integer best = bestStages.get(position);
        if (best == null ? bestStages.size() >= MAX_DUG_POSITIONS : stage <= best) return false;
        bestStages.put(position, stage);
        return true;
    }

    double allowance() {
        return Math.max(STALL_FLOOR_TICKS, neededTicks);
    }

    boolean stalled() {
        return idleTicks >= allowance() || ticksSinceStage >= Math.max(approachLimitTicks, allowance());
    }

    /** The weaker test at the mine's own deadline: without the floor. */
    boolean stalledAtDeadline() {
        return idleTicks >= DEADLINE_MIN_IDLE_TICKS && idleTicks >= neededTicks;
    }

    int idleTicks() {
        return idleTicks;
    }
}
