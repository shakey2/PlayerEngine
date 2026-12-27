package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Bounded resource output with an explicit verification and yield contract. */
public record ResourceEffect(
        UUID effectId,
        UUID batchGroupId,
        ResourceSelector selector,
        YieldContract yield,
        long maxActionExecutions,
        String liveVerifierId
) {
    public ResourceEffect {
        effectId = RecoveryIds.require(effectId, "effectId");
        batchGroupId = RecoveryIds.require(batchGroupId, "batchGroupId");
        Objects.requireNonNull(selector, "selector").requireBounded();
        Objects.requireNonNull(yield, "yield");
        if (maxActionExecutions < 1L || maxActionExecutions > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("maxActionExecutions out of bounds");
        }
        liveVerifierId = RecoverySchema.requireNamespacedId(liveVerifierId, "liveVerifierId");
        if (yield instanceof YieldContract.Presence && !selector.isConcrete()) {
            throw new IllegalArgumentException("presence effects require one concrete species");
        }
    }

    public long maximumFixedUnits() {
        if (!(yield instanceof YieldContract.FixedBatch fixed)) return 0L;
        return RecoverySchema.checkedMultiply(
                fixed.unitsPerBatch(), maxActionExecutions, "maximum fixed effect capacity");
    }
}
