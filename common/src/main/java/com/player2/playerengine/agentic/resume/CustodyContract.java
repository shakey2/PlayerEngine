package com.player2.playerengine.agentic.resume;

import java.util.Objects;

/** Live-authoritative custody semantics for a claim, effect, or receipt. */
public record CustodyContract(
        String protocolId,
        Scope scope,
        Ownership ownership,
        boolean allowsSequentialSharing
) {
    public CustodyContract {
        protocolId = RecoverySchema.requireNamespacedId(protocolId, "custody.protocolId");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(ownership, "ownership");
        if (allowsSequentialSharing && ownership == Ownership.CONSUMED) {
            throw new IllegalArgumentException("consumptive custody cannot be shared");
        }
    }

    public enum Scope {
        OWNER_INVENTORY,
        VANILLA_CONTAINER,
        WORLD_DROP,
        WORLD_BLOCK,
        EXTERNAL_INITIAL_STOCK
    }

    public enum Ownership {
        CONSUMED,
        PRESENCE,
        BORROWED,
        CATALYST
    }
}
