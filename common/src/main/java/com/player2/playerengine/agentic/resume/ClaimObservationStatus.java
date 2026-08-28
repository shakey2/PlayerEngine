package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Derived live status; never persisted as desired authority. */
public record ClaimObservationStatus(UUID claimId, State state, String reasonToken) {

    public ClaimObservationStatus {
        claimId = RecoveryIds.require(claimId, "claimId");
        Objects.requireNonNull(state, "state");
        reasonToken = RecoverySchema.requireToken(reasonToken, "claim observation reason");
    }

    public enum State {
        PENDING_PRODUCTION,
        ALLOCATED,
        SATISFIED,
        DEFICIT,
        WAITING_CONTEXT,
        AMBIGUOUS
    }
}
