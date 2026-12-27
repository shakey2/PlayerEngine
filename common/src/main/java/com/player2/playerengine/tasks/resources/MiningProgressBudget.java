package com.player2.playerengine.tasks.resources;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Active-tick accounting for one logical gather, including its interrupted/replaced target children. */
final class MiningProgressBudget<T> {
    static final int MAX_PATH_FAILURES = 3;
    static final int MAX_TARGET_IDLE_TICKS = 20 * 60;
    static final int MAX_NO_PROGRESS_TICKS = 20 * 120;
    static final int MAX_REJECTED_TARGETS = 8;

    private final Map<T, Integer> pathFailures = new HashMap<>();
    private final Map<T, Integer> breakHighWater = new HashMap<>();
    private T currentTarget;
    private double closestDistance = Double.POSITIVE_INFINITY;
    private int targetIdleTicks;
    private int noProgressTicks;
    private int rejectedTargets;
    private int heldHighWater = -1;
    private boolean failed;

    /** Only a completed failed calculation calls this; a running or revalidated path is not evidence. */
    boolean pathFailed(T target) {
        return pathFailures.merge(target, 1, Integer::sum) >= MAX_PATH_FAILURES;
    }

    void observe(T target, double distance, T breakingBlock, int breakStage, int held, boolean blockCompleted) {
        if (failed) return;
        boolean resourcesIncreased = heldHighWater >= 0 && held > heldHighWater;
        heldHighWater = Math.max(heldHighWater, held);
        boolean durableProgress = resourcesIncreased || blockCompleted;
        if (durableProgress) {
            rejectedTargets = 0;
            pathFailures.clear();
            breakHighWater.clear();
        }

        boolean breakAdvanced = false;
        if (breakingBlock != null && breakStage >= 0) {
            Integer previous = breakHighWater.putIfAbsent(breakingBlock, breakStage);
            if (previous != null && breakStage > previous) {
                breakHighWater.put(breakingBlock, breakStage);
                breakAdvanced = true;
            }
        }
        // Repeating an old crack stage after preemption is not new progress. Slow legitimate breaking
        // can refresh this clock as its actual server-side crack stages advance.
        noProgressTicks = durableProgress || breakAdvanced ? 0 : noProgressTicks + 1;

        if (!Objects.equals(currentTarget, target)) {
            currentTarget = target;
            closestDistance = distance;
            targetIdleTicks = 0;
        } else {
            boolean approached = distance + 0.25 < closestDistance;
            if (approached) closestDistance = distance;
            if (approached || breakAdvanced) pathFailures.remove(target);
            targetIdleTicks = durableProgress || breakAdvanced || approached ? 0 : targetIdleTicks + 1;
        }
        failed = noProgressTicks >= MAX_NO_PROGRESS_TICKS;
    }

    boolean targetStalled() {
        return currentTarget != null && targetIdleTicks >= MAX_TARGET_IDLE_TICKS;
    }

    void rejectTarget() {
        rejectedTargets++;
        failed |= rejectedTargets >= MAX_REJECTED_TARGETS;
        currentTarget = null;
        closestDistance = Double.POSITIVE_INFINITY;
        targetIdleTicks = 0;
    }

    boolean failed() {
        return failed;
    }
}
