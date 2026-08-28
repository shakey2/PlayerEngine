package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Derived allocation of observed live capacity to one desired claim. */
public record ClaimAllocation(
        UUID claimId,
        DesiredClaim.Mode mode,
        List<ResourceAmount> resources,
        long allocatedUnits
) {

    public ClaimAllocation {
        claimId = RecoveryIds.require(claimId, "claimId");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(resources, "resources");
        if (resources.size() > RecoverySchema.MAX_SELECTOR_SPECIES) {
            throw new IllegalArgumentException("claim allocation species count out of bounds");
        }
        List<ResourceAmount> sorted = new ArrayList<>(resources);
        sorted.forEach(value -> Objects.requireNonNull(value, "allocated resource"));
        sorted.sort(Comparator.comparing(ResourceAmount::resource));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).resource().equals(sorted.get(i).resource())) {
                throw new IllegalArgumentException("duplicate resource in claim allocation");
            }
        }
        long sum = 0L;
        for (ResourceAmount amount : sorted) {
            sum = RecoverySchema.checkedAdd(sum, amount.units(), "claim allocation total");
        }
        RecoverySchema.requireUnits(allocatedUnits, "allocatedUnits");
        if (sum != allocatedUnits || allocatedUnits == 0L) {
            throw new IllegalArgumentException("claim allocation total mismatch");
        }
        resources = List.copyOf(sorted);
    }

    public record ResourceAmount(ResourceKey resource, long units) {
        public ResourceAmount {
            Objects.requireNonNull(resource, "resource");
            RecoverySchema.requireUnits(units, "allocated resource units");
            if (units == 0L) throw new IllegalArgumentException("allocated resource amount must be positive");
        }
    }
}
