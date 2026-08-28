package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import java.util.List;
import java.util.Map;

/** Detached checks for immutable, cumulative recovery budgets. */
public final class RecoveryBudgetPolicySelfTest {

    private RecoveryBudgetPolicySelfTest() {}

    public static void runAll() {
        long now = 1_000_000L;
        AgenticPlan plan = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "budget fixture",
                List.of(
                        new AgenticStepSpec("mine", AgenticSchemas.STEP_MINE_BLOCK,
                                Map.of("timeoutSeconds", "120"), "discarded"),
                        new AgenticStepSpec("smelt", AgenticSchemas.STEP_SMELT_ITEMS,
                                Map.of("timeout_seconds", "45.2"), "discarded")),
                null);
        RecoveryBudgetPolicy.FrozenBudget budget = RecoveryBudgetPolicy.freeze(plan, now);
        long expectedActiveSeconds = (120L + 46L) * 3L + 30L;
        require(budget.originalActiveTickBudget() == expectedActiveSeconds * 20L,
                "active budget must be derived once from the complete plan");
        require(budget.hardDeadlineEpochMs()
                        == now + (expectedActiveSeconds + 60L) * 1_000L,
                "hard deadline must be absolute and include only frozen slack");

        AgenticPlan malformedTimeout = new AgenticPlan(
                AgenticSchemas.PLAN_SCHEMA_VERSION,
                "fallback fixture",
                List.of(new AgenticStepSpec("mine", AgenticSchemas.STEP_MINE_BLOCK,
                        Map.of("timeoutSeconds", "unbounded"), "discarded")),
                null);
        RecoveryBudgetPolicy.FrozenBudget fallback = RecoveryBudgetPolicy.freeze(malformedTimeout, now);
        require(fallback.originalActiveTickBudget() == (120L * 3L + 30L) * 20L,
                "malformed model timeout must use the bounded server default");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
