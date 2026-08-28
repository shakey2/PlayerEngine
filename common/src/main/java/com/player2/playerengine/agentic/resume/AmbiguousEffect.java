package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Bounded attribution ambiguity; it deliberately contains no raw diagnostics. */
public record AmbiguousEffect(UUID claimId, CustodyIdentity custody, String reasonToken) {

    public AmbiguousEffect {
        claimId = RecoveryIds.require(claimId, "claimId");
        Objects.requireNonNull(custody, "custody");
        reasonToken = RecoverySchema.requireToken(reasonToken, "ambiguity reason");
    }
}
