package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Persistable explicit missing quantity that remains attached to its consumer and source lineage. */
public record ClaimDeficit(
        UUID claimId,
        String consumerStepId,
        ResourceSelector selector,
        DesiredClaim.Mode mode,
        long missingUnits,
        List<UUID> sourceBindingIds
) {

    public ClaimDeficit {
        claimId = RecoveryIds.require(claimId, "claimId");
        consumerStepId = RecoverySchema.requireStepId(consumerStepId, "consumerStepId");
        Objects.requireNonNull(selector, "selector").requireBounded();
        Objects.requireNonNull(mode, "mode");
        RecoverySchema.requireUnits(missingUnits, "missingUnits");
        if (missingUnits == 0L) throw new IllegalArgumentException("deficit must be positive");
        Objects.requireNonNull(sourceBindingIds, "sourceBindingIds");
        if (sourceBindingIds.size() > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("deficit lineage count out of bounds");
        }
        List<UUID> sorted = new ArrayList<>(sourceBindingIds);
        sorted.forEach(value -> RecoveryIds.require(value, "sourceBindingId"));
        sorted.sort(Comparator.comparing(UUID::toString));
        if (sorted.stream().distinct().count() != sorted.size()) {
            throw new IllegalArgumentException("duplicate source binding in deficit lineage");
        }
        sourceBindingIds = List.copyOf(sorted);
    }
}
