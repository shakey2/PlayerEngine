package com.player2.playerengine.tasks.resources;

/** Deterministic regressions for the accounting used by the live generic mining callback and tick path. */
public final class MiningProgressBudgetSelfTest {
    public static void main(String[] args) {
        failedCalculationsHaveATargetBound();
        realApproachAndResourceReceiptsRenewRecovery();
        slowBreakingUsesIncreasingServerProgress();
        targetChurnAndPathOwnershipDoNotRenewTheGather();
        interruptionDoesNotRefillBudgetsOrReplayCrackProgress();
        System.out.println("MiningProgressBudgetSelfTest passed");
    }

    private static void failedCalculationsHaveATargetBound() {
        MiningProgressBudget<String> budget = new MiningProgressBudget<>();
        require(!budget.pathFailed("upper_log"), "first calculation may retry");
        // An existing/recalculated path with no motion is deliberately absent from the progress API.
        for (int i = 0; i < 40; i++) budget.observe("upper_log", 25, null, -1, 27, false);
        require(!budget.pathFailed("upper_log"), "second failed calculation may retry");
        require(budget.pathFailed("upper_log"), "third failed calculation must reject the target");
        require(!budget.pathFailed("other_log"), "a different target has its own attempt budget");
    }

    private static void realApproachAndResourceReceiptsRenewRecovery() {
        MiningProgressBudget<String> budget = new MiningProgressBudget<>();
        budget.observe("log", 25, null, -1, 27, false);
        budget.pathFailed("log");
        budget.pathFailed("log");
        budget.observe("log", 24, null, -1, 27, false);
        require(!budget.pathFailed("log"), "actual approach permits a fresh failed-search episode");
        require(!budget.pathFailed("log"), "path attempts were renewed by actual movement");
        for (int i = 0; i < MiningProgressBudget.MAX_REJECTED_TARGETS - 1; i++) budget.rejectTarget();
        budget.observe("log", 1, null, -1, 28, false);
        budget.rejectTarget();
        require(!budget.failed(), "a held-item increase renews the recovery budget");
        for (int i = 0; i < MiningProgressBudget.MAX_REJECTED_TARGETS - 2; i++) budget.rejectTarget();
        budget.observe("log", 1, null, -1, 28, true);
        budget.rejectTarget();
        require(!budget.failed(), "a completed block renews recovery while its drop settles");
    }

    private static void slowBreakingUsesIncreasingServerProgress() {
        MiningProgressBudget<String> budget = new MiningProgressBudget<>();
        // 135 seconds of legitimate stationary breaking: slower than the old ten-second checker,
        // and longer than the global no-progress interval, but each crack stage proves advancement.
        for (int stage = 0; stage < 9; stage++) {
            for (int tick = 0; tick < 20 * 15; tick++) {
                budget.observe("log", 1, "log", stage, 0, false);
                require(!budget.targetStalled() && !budget.failed(), "slow advancing break must remain live");
            }
        }
        budget.observe("log", 1, null, -1, 0, true);
        require(!budget.failed(), "completed mining remains successful");
    }

    private static void targetChurnAndPathOwnershipDoNotRenewTheGather() {
        MiningProgressBudget<String> moving = new MiningProgressBudget<>();
        for (int tick = 0; tick < MiningProgressBudget.MAX_NO_PROGRESS_TICKS; tick++) {
            moving.observe("target_" + tick, 100, null, -1, 27, false);
        }
        require(moving.failed(), "new target/wander handles cannot reset the gather deadline");
        MiningProgressBudget<String> stationary = new MiningProgressBudget<>();
        stationary.observe("log", 25, null, -1, 27, false);
        for (int tick = 0; tick < MiningProgressBudget.MAX_TARGET_IDLE_TICKS; tick++) {
            stationary.observe("log", 25, null, -1, 27, false);
        }
        require(stationary.targetStalled(), "holding a path without movement must time out");
        for (int target = 0; target < MiningProgressBudget.MAX_REJECTED_TARGETS; target++) stationary.rejectTarget();
        require(stationary.failed(), "changing targets cannot grant unlimited rejected sources");
        stationary.observe("log", 0, "log", 10, 64, true);
        require(stationary.failed(), "terminal failure is latched");
    }

    private static void interruptionDoesNotRefillBudgetsOrReplayCrackProgress() {
        MiningProgressBudget<String> budget = new MiningProgressBudget<>();
        budget.observe("log", 2, "log", 4, 27, false);
        budget.pathFailed("log");
        budget.pathFailed("log");
        // Transiently suspended tasks do not call observe. Resuming reuses this same logical budget.
        require(!budget.failed(), "an unticked pause cannot consume the budget");
        require(budget.pathFailed("log"), "resume must retain failed-calculation attempts");
        for (int tick = 0; tick < MiningProgressBudget.MAX_NO_PROGRESS_TICKS; tick++) {
            // Repeated preemption can replay stages 0..4; none exceeds the pre-pause high water.
            budget.observe(tick % 2 == 0 ? "log" : "other", 2, "log", tick % 5, 27, false);
        }
        require(budget.failed(), "replaying lost crack progress or changing target cannot keep gathering alive");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
