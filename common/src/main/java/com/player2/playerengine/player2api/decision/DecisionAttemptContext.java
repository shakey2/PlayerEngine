package com.player2.playerengine.player2api.decision;

import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/** Financial identity only, passed unchanged through every hop; null player UUID on the direct path. */
public record DecisionAttemptContext(String attemptId, String billingKey, @Nullable UUID expectedPlayerUuid) {
    public DecisionAttemptContext {
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(billingKey, "billingKey");
    }
}
