package com.player2.playerengine.agentic.resume;

import java.util.Objects;

/** Closed yield semantics. Unknown or unbounded yield has no executable representation. */
public sealed interface YieldContract permits YieldContract.FixedBatch,
        YieldContract.BoundedLiveTarget, YieldContract.Presence {

    record FixedBatch(long unitsPerBatch) implements YieldContract {
        public FixedBatch {
            RecoverySchema.requireUnits(unitsPerBatch, "unitsPerBatch");
            if (unitsPerBatch == 0L) throw new IllegalArgumentException("fixed batch yield must be positive");
        }
    }

    record BoundedLiveTarget(
            long maxTargetUnits,
            int maxAttempts,
            int maxWorldMutations,
            MinProgressPolicy minProgressPolicy
    ) implements YieldContract {
        public BoundedLiveTarget {
            RecoverySchema.requireUnits(maxTargetUnits, "maxTargetUnits");
            if (maxTargetUnits == 0L) throw new IllegalArgumentException("live target must be positive");
            if (maxAttempts < 1 || maxAttempts > RecoverySchema.MAX_RETRY_ATTEMPTS) {
                throw new IllegalArgumentException("maxAttempts out of bounds");
            }
            if (maxWorldMutations < 1
                    || maxWorldMutations > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("maxWorldMutations out of bounds");
            }
            Objects.requireNonNull(minProgressPolicy, "minProgressPolicy");
        }
    }

    record Presence() implements YieldContract {}

    record MinProgressPolicy(long minimumUnits, int maxConsecutiveNoProgressAttempts) {
        public MinProgressPolicy {
            RecoverySchema.requireUnits(minimumUnits, "minimum progress units");
            if (minimumUnits == 0L) throw new IllegalArgumentException("minimum progress must be positive");
            if (maxConsecutiveNoProgressAttempts < 1
                    || maxConsecutiveNoProgressAttempts > RecoverySchema.MAX_RETRY_ATTEMPTS) {
                throw new IllegalArgumentException("no-progress attempt cap out of bounds");
            }
        }
    }
}
