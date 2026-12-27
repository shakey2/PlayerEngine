package com.player2.playerengine.agentic.resume;

/** Whole-operation-bounded retry policy; retry never resets the enclosing deadline. */
public record RetryContract(
        int maxAttempts,
        int maxConsecutiveNoProgressAttempts,
        long initialBackoffTicks,
        long maxBackoffTicks
) {
    public RetryContract {
        if (maxAttempts < 1 || maxAttempts > RecoverySchema.MAX_RETRY_ATTEMPTS) {
            throw new IllegalArgumentException("retry maxAttempts out of bounds");
        }
        if (maxConsecutiveNoProgressAttempts < 0
                || maxConsecutiveNoProgressAttempts > maxAttempts) {
            throw new IllegalArgumentException("retry no-progress cap out of bounds");
        }
        if (initialBackoffTicks < 0L || initialBackoffTicks > RecoverySchema.MAX_BACKOFF_TICKS
                || maxBackoffTicks < initialBackoffTicks
                || maxBackoffTicks > RecoverySchema.MAX_BACKOFF_TICKS) {
            throw new IllegalArgumentException("retry backoff out of bounds");
        }
    }

    public static RetryContract none() {
        return new RetryContract(1, 0, 0L, 0L);
    }
}
