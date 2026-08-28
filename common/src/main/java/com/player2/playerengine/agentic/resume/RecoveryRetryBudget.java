package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable whole-operation retry, execution, backoff, deadline, and loop budget. */
public record RecoveryRetryBudget(
        long originalHardDeadlineEpochMs,
        long originalActiveTickBudget,
        long remainingActiveTickBudget,
        int planStepCount,
        int recoveryRounds,
        int totalExecutions,
        Map<AttemptKey, Integer> transientAttempts,
        List<RecoveryProgressFingerprint> recentFingerprints
) {
    public static final int MAX_RECOVERY_ROUNDS = 3;
    public static final int MAX_TRANSIENT_ATTEMPTS = 3;
    public static final int ABSOLUTE_EXECUTION_CAP = 64;
    public static final int BASE_EXECUTION_ALLOWANCE = 8;
    public static final long FIRST_BACKOFF_TICKS = 20L;
    public static final long MAX_RECOVERY_BACKOFF_TICKS = 200L;

    public RecoveryRetryBudget {
        if (originalHardDeadlineEpochMs <= 0L) {
            throw new IllegalArgumentException("original deadline must be positive");
        }
        if (originalActiveTickBudget < 1L
                || originalActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET
                || remainingActiveTickBudget < 0L
                || remainingActiveTickBudget > originalActiveTickBudget) {
            throw new IllegalArgumentException("active-tick budget drift/out of bounds");
        }
        if (planStepCount < 1 || planStepCount > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("planStepCount out of bounds");
        }
        if (recoveryRounds < 0 || recoveryRounds > MAX_RECOVERY_ROUNDS) {
            throw new IllegalArgumentException("recovery round count out of bounds");
        }
        if (totalExecutions < 0 || totalExecutions > executionLimitFor(planStepCount)) {
            throw new IllegalArgumentException("total recovery execution count out of bounds");
        }
        transientAttempts = sortedAttempts(transientAttempts);
        Objects.requireNonNull(recentFingerprints, "recentFingerprints");
        if (recentFingerprints.size() > RecoverySchema.MAX_PROGRESS_FINGERPRINTS) {
            throw new IllegalArgumentException("progress fingerprint window out of bounds");
        }
        ArrayList<RecoveryProgressFingerprint> fingerprints = new ArrayList<>(recentFingerprints);
        fingerprints.forEach(value -> Objects.requireNonNull(value, "progress fingerprint"));
        recentFingerprints = List.copyOf(fingerprints);
    }

    public static RecoveryRetryBudget initial(DurableChainSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return new RecoveryRetryBudget(snapshot.hardDeadlineEpochMs(), snapshot.originalActiveTickBudget(),
                snapshot.originalActiveTickBudget(), snapshot.steps().size(), 0, 0, Map.of(), List.of());
    }

    public int executionLimit() {
        return executionLimitFor(planStepCount);
    }

    public Update beginRound(long nowEpochMs) {
        Status availability = availability(nowEpochMs);
        if (availability != Status.OK) return new Update(this, availability, 0L);
        if (recoveryRounds >= MAX_RECOVERY_ROUNDS) {
            return new Update(this, Status.ROUND_LIMIT, 0L);
        }
        return new Update(copy(remainingActiveTickBudget, recoveryRounds + 1,
                totalExecutions, transientAttempts, recentFingerprints), Status.OK, 0L);
    }

    /**
     * Reserves one execution and its already-consumed active ticks. The enclosing deadline and
     * original tick budget are copied verbatim and can never be refreshed by retry.
     */
    public Update beginExecution(AttemptKey key, long nowEpochMs, long activeTicksConsumed) {
        Objects.requireNonNull(key, "key");
        Status availability = availability(nowEpochMs);
        if (availability != Status.OK) return new Update(this, availability, 0L);
        if (activeTicksConsumed < 0L || activeTicksConsumed > remainingActiveTickBudget) {
            return new Update(this, Status.ACTIVE_TICK_BUDGET_EXHAUSTED, 0L);
        }
        if (totalExecutions >= executionLimit()) {
            return new Update(this, Status.EXECUTION_LIMIT, 0L);
        }
        int attempts = transientAttempts.getOrDefault(key, 0);
        if (attempts >= MAX_TRANSIENT_ATTEMPTS) {
            return new Update(this, Status.ATTEMPT_LIMIT, 0L);
        }
        Map<AttemptKey, Integer> updated = new LinkedHashMap<>(transientAttempts);
        updated.put(key, attempts + 1);
        RecoveryRetryBudget next = copy(remainingActiveTickBudget - activeTicksConsumed,
                recoveryRounds, totalExecutions + 1, updated, recentFingerprints);
        return new Update(next, Status.OK, backoffForAttempt(attempts + 1));
    }

    public Update spendActiveTicks(long nowEpochMs, long activeTicksConsumed) {
        Status availability = availability(nowEpochMs);
        if (availability != Status.OK) return new Update(this, availability, 0L);
        if (activeTicksConsumed < 0L || activeTicksConsumed > remainingActiveTickBudget) {
            return new Update(this, Status.ACTIVE_TICK_BUDGET_EXHAUSTED, 0L);
        }
        return new Update(copy(remainingActiveTickBudget - activeTicksConsumed, recoveryRounds,
                totalExecutions, transientAttempts, recentFingerprints), Status.OK, 0L);
    }

    /** Adds a semantic state or terminates immediately when the bounded window exposes a loop. */
    public Update observe(RecoveryProgressFingerprint fingerprint, long nowEpochMs) {
        Objects.requireNonNull(fingerprint, "fingerprint");
        Status availability = availability(nowEpochMs);
        if (availability != Status.OK) return new Update(this, availability, 0L);
        int duplicateAt = -1;
        for (int i = 0; i < recentFingerprints.size(); i++) {
            if (recentFingerprints.get(i).digest().equals(fingerprint.digest())) duplicateAt = i;
        }
        ArrayList<RecoveryProgressFingerprint> updated = new ArrayList<>(recentFingerprints);
        updated.add(fingerprint);
        while (updated.size() > RecoverySchema.MAX_PROGRESS_FINGERPRINTS) updated.remove(0);
        RecoveryRetryBudget next = copy(remainingActiveTickBudget, recoveryRounds,
                totalExecutions, transientAttempts, updated);
        if (duplicateAt >= 0) {
            Status status = duplicateAt == recentFingerprints.size() - 1
                    ? Status.NO_PROGRESS_REPEAT : Status.CYCLE_REPEAT;
            return new Update(next, status, 0L);
        }
        return new Update(next, Status.OK, 0L);
    }

    public Status availability(long nowEpochMs) {
        if (nowEpochMs >= originalHardDeadlineEpochMs) return Status.DEADLINE_EXHAUSTED;
        if (remainingActiveTickBudget == 0L) return Status.ACTIVE_TICK_BUDGET_EXHAUSTED;
        return Status.OK;
    }

    public static long backoffForAttempt(int attempt) {
        if (attempt < 1) throw new IllegalArgumentException("attempt must be positive");
        long value = FIRST_BACKOFF_TICKS;
        for (int index = 1; index < attempt && value < MAX_RECOVERY_BACKOFF_TICKS; index++) {
            value = Math.min(MAX_RECOVERY_BACKOFF_TICKS, Math.multiplyExact(value, 2L));
        }
        return value;
    }

    public static int executionLimitFor(int planStepCount) {
        if (planStepCount < 1 || planStepCount > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("planStepCount out of bounds");
        }
        return Math.min(ABSOLUTE_EXECUTION_CAP, Math.addExact(Math.multiplyExact(2, planStepCount),
                BASE_EXECUTION_ALLOWANCE));
    }

    private RecoveryRetryBudget copy(
            long remainingTicks,
            int rounds,
            int executions,
            Map<AttemptKey, Integer> attempts,
            List<RecoveryProgressFingerprint> fingerprints
    ) {
        return new RecoveryRetryBudget(originalHardDeadlineEpochMs, originalActiveTickBudget,
                remainingTicks, planStepCount, rounds, executions, attempts, fingerprints);
    }

    private static Map<AttemptKey, Integer> sortedAttempts(Map<AttemptKey, Integer> values) {
        Objects.requireNonNull(values, "transientAttempts");
        if (values.size() > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("attempt-key count out of bounds");
        }
        List<Map.Entry<AttemptKey, Integer>> ordered = new ArrayList<>(values.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        Map<AttemptKey, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<AttemptKey, Integer> entry : ordered) {
            AttemptKey key = Objects.requireNonNull(entry.getKey(), "attempt key");
            int count = Objects.requireNonNull(entry.getValue(), "attempt count");
            if (count < 1 || count > MAX_TRANSIENT_ATTEMPTS) {
                throw new IllegalArgumentException("transient attempt count out of bounds");
            }
            result.put(key, count);
        }
        return Collections.unmodifiableMap(result);
    }

    public record AttemptKey(String stepId, String phase, String controlledReason)
            implements Comparable<AttemptKey> {
        public AttemptKey {
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            phase = RecoverySchema.requireToken(phase, "phase");
            controlledReason = RecoverySchema.requireToken(controlledReason, "controlledReason");
        }

        @Override public int compareTo(AttemptKey other) {
            int step = stepId.compareTo(other.stepId);
            if (step != 0) return step;
            int phaseOrder = phase.compareTo(other.phase);
            return phaseOrder != 0 ? phaseOrder : controlledReason.compareTo(other.controlledReason);
        }
    }

    public record Update(RecoveryRetryBudget budget, Status status, long backoffTicks) {
        public Update {
            Objects.requireNonNull(budget, "budget");
            Objects.requireNonNull(status, "status");
            if (backoffTicks < 0L || backoffTicks > MAX_RECOVERY_BACKOFF_TICKS) {
                throw new IllegalArgumentException("backoff out of bounds");
            }
            if (status != Status.OK && backoffTicks != 0L) {
                throw new IllegalArgumentException("terminal retry decision cannot schedule backoff");
            }
        }

        public boolean allowed() { return status == Status.OK; }
    }

    public enum Status {
        OK,
        ROUND_LIMIT,
        ATTEMPT_LIMIT,
        EXECUTION_LIMIT,
        DEADLINE_EXHAUSTED,
        ACTIVE_TICK_BUDGET_EXHAUSTED,
        NO_PROGRESS_REPEAT,
        CYCLE_REPEAT
    }
}
