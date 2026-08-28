package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Bounded block-state/world mutation descriptor with before/after verification fingerprints. */
public record WorldEffectContract(
        UUID effectId,
        String protocolId,
        TypedValue.CoordinateValue target,
        String expectedBeforeFingerprint,
        String expectedAfterFingerprint,
        int maxExecutions,
        ReplayClass replayClass,
        String liveVerifierId
) {
    public WorldEffectContract {
        effectId = RecoveryIds.require(effectId, "effectId");
        protocolId = RecoverySchema.requireNamespacedId(protocolId, "worldEffect.protocolId");
        Objects.requireNonNull(target, "target");
        expectedBeforeFingerprint = RecoverySchema.requireSha256(
                expectedBeforeFingerprint, "expectedBeforeFingerprint");
        expectedAfterFingerprint = RecoverySchema.requireSha256(
                expectedAfterFingerprint, "expectedAfterFingerprint");
        if (maxExecutions < 1 || maxExecutions > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("world effect maxExecutions out of bounds");
        }
        Objects.requireNonNull(replayClass, "replayClass");
        liveVerifierId = RecoverySchema.requireNamespacedId(liveVerifierId, "liveVerifierId");
        if (replayClass == ReplayClass.NON_REPLAYABLE && maxExecutions != 1) {
            throw new IllegalArgumentException("non-replayable world effect must execute at most once");
        }
    }
}
