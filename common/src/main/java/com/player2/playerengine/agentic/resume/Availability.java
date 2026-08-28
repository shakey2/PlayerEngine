package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Ownership-scoped availability. A stale value always exposes zero units. */
public record Availability(
        Status status,
        long observationEpoch,
        long units,
        List<ClaimAllocation.ResourceAmount> resources,
        String reasonToken
) {

    public Availability {
        Objects.requireNonNull(status, "status");
        if (observationEpoch < 0L) throw new IllegalArgumentException("availability epoch must be non-negative");
        RecoverySchema.requireUnits(units, "availability units");
        Objects.requireNonNull(resources, "resources");
        if (resources.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("availability species count out of bounds");
        }
        List<ClaimAllocation.ResourceAmount> sorted = new ArrayList<>(resources);
        sorted.forEach(value -> Objects.requireNonNull(value, "availability resource"));
        sorted.sort(Comparator.comparing(ClaimAllocation.ResourceAmount::resource));
        long sum = 0L;
        for (ClaimAllocation.ResourceAmount amount : sorted) {
            sum = RecoverySchema.checkedAdd(sum, amount.units(), "availability resource total");
        }
        if (sum != units) throw new IllegalArgumentException("availability resource total mismatch");
        if (status != Status.AVAILABLE && units != 0L) {
            throw new IllegalArgumentException("unavailable result cannot expose units");
        }
        resources = List.copyOf(sorted);
        reasonToken = RecoverySchema.requireToken(reasonToken, "availability reason");
    }

    public static Availability unavailable(Status status, long epoch, String reason) {
        if (status == Status.AVAILABLE) throw new IllegalArgumentException("available status needs a quantity");
        return new Availability(status, epoch, 0L, List.of(), reason);
    }

    public enum Status {
        AVAILABLE,
        STALE,
        UNKNOWN_CLAIM,
        NOT_ALLOCATED,
        WAITING_CONTEXT,
        AMBIGUOUS,
        AUTHORITY_LOST
    }
}
