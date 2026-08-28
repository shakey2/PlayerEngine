package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticStepSpec;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Freezes one cumulative wall-clock and active-tick budget at plan acceptance. */
public final class RecoveryBudgetPolicy {

    static final long DEFAULT_STEP_SECONDS = 120L;
    static final long MAX_STEP_SECONDS = 3_600L;
    static final long RECOVERY_MULTIPLIER = 3L;
    static final long JOURNAL_SLACK_SECONDS = 30L;
    static final long WALL_CLOCK_SLACK_SECONDS = 60L;

    private RecoveryBudgetPolicy() {}

    public static FrozenBudget freeze(AgenticPlan plan, long acceptedEpochMs) {
        Objects.requireNonNull(plan, "plan");
        if (acceptedEpochMs <= 0L || plan.steps() == null || plan.steps().isEmpty()
                || plan.steps().size() > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("invalid recovery budget input");
        }
        long requestedSeconds = 0L;
        for (AgenticStepSpec step : plan.steps()) {
            requestedSeconds = Math.addExact(requestedSeconds, stepSeconds(step));
        }
        long activeSeconds = Math.addExact(
                Math.multiplyExact(Math.max(60L, requestedSeconds), RECOVERY_MULTIPLIER),
                JOURNAL_SLACK_SECONDS);
        long activeTicks = Math.min(
                RecoverySchema.MAX_ACTIVE_TICK_BUDGET,
                Math.multiplyExact(activeSeconds, 20L));
        long wallMillis = Math.multiplyExact(
                Math.addExact(activeSeconds, WALL_CLOCK_SLACK_SECONDS), 1_000L);
        long hardDeadlineEpochMs = Math.addExact(acceptedEpochMs, wallMillis);
        return new FrozenBudget(acceptedEpochMs, hardDeadlineEpochMs, activeTicks);
    }

    private static long stepSeconds(AgenticStepSpec step) {
        if (step == null || step.args() == null) {
            return DEFAULT_STEP_SECONDS;
        }
        String raw = null;
        for (Map.Entry<String, String> entry : step.args().entrySet()) {
            if (entry.getKey() == null) continue;
            String key = entry.getKey().replace("_", "").toLowerCase(Locale.ROOT);
            if ("timeoutseconds".equals(key)) {
                raw = entry.getValue();
                break;
            }
        }
        if (raw == null || raw.isBlank()) return DEFAULT_STEP_SECONDS;
        try {
            double parsed = Double.parseDouble(raw.trim());
            if (!Double.isFinite(parsed) || parsed < 1.0 || parsed > MAX_STEP_SECONDS) {
                return DEFAULT_STEP_SECONDS;
            }
            return Math.max(1L, (long) Math.ceil(parsed));
        } catch (NumberFormatException ignored) {
            return DEFAULT_STEP_SECONDS;
        }
    }

    public record FrozenBudget(
            long acceptedEpochMs,
            long hardDeadlineEpochMs,
            long originalActiveTickBudget
    ) {
        public FrozenBudget {
            if (acceptedEpochMs <= 0L || hardDeadlineEpochMs <= acceptedEpochMs) {
                throw new IllegalArgumentException("invalid frozen wall-clock budget");
            }
            if (originalActiveTickBudget < 1L
                    || originalActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("invalid frozen active-tick budget");
            }
        }
    }
}
