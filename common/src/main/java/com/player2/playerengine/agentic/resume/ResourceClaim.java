package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Persisted desired demand. It remains present when live stock disappears. */
public record ResourceClaim(
        UUID demandId,
        ResourceSelector selector,
        long requiredUnits,
        ClaimKind kind,
        CustodyContract custody
) {
    public ResourceClaim {
        demandId = RecoveryIds.require(demandId, "demandId");
        Objects.requireNonNull(selector, "selector").requireBounded();
        RecoverySchema.requireUnits(requiredUnits, "requiredUnits");
        if (requiredUnits == 0L) throw new IllegalArgumentException("claim must require at least one unit");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(custody, "custody");
        if (kind == ClaimKind.CONSUMPTIVE && custody.ownership() != CustodyContract.Ownership.CONSUMED) {
            throw new IllegalArgumentException("consumptive claim requires consumptive custody");
        }
        if (kind != ClaimKind.CONSUMPTIVE && custody.ownership() == CustodyContract.Ownership.CONSUMED) {
            throw new IllegalArgumentException("non-consumptive claim cannot use consumptive custody");
        }
        if (kind == ClaimKind.PRESENCE && requiredUnits != 1L) {
            throw new IllegalArgumentException("presence claim must require exactly one unit");
        }
    }

    public enum ClaimKind { CONSUMPTIVE, PRESENCE, BORROWED_TOOL, CATALYST }
}
