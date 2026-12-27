package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Bounded live recount summary. Only a fresh report can authorize availability or debit. */
public record ReconciliationReport(
        long observationEpoch,
        List<ClaimAllocation> allocations,
        List<ClaimDeficit> deficits,
        List<ClaimObservationStatus> statuses,
        List<AmbiguousEffect> ambiguities,
        InventoryDigest digest,
        Freshness freshness
) {

    public ReconciliationReport {
        if (observationEpoch < 0L) throw new IllegalArgumentException("report epoch must be non-negative");
        allocations = sorted(allocations, value -> value.claimId().toString(), "allocations");
        deficits = sorted(deficits, value -> value.claimId().toString(), "deficits");
        statuses = sorted(statuses, value -> value.claimId().toString(), "statuses");
        ambiguities = sorted(ambiguities, value -> value.claimId().toString(), "ambiguities");
        Objects.requireNonNull(digest, "digest");
        Objects.requireNonNull(freshness, "freshness");
        if (digest.observationEpoch() != observationEpoch) {
            throw new IllegalArgumentException("digest/report epoch mismatch");
        }
        if ((freshness == Freshness.FRESH) != (digest.freshness() == InventoryDigest.Freshness.FRESH)) {
            throw new IllegalArgumentException("digest/report freshness mismatch");
        }
        requireUniqueClaimIds(allocations.stream().map(ClaimAllocation::claimId).toList(), "allocations");
        requireUniqueClaimIds(deficits.stream().map(ClaimDeficit::claimId).toList(), "deficits");
        requireUniqueClaimIds(statuses.stream().map(ClaimObservationStatus::claimId).toList(), "statuses");
        requireUniqueClaimIds(ambiguities.stream().map(AmbiguousEffect::claimId).toList(), "ambiguities");
    }

    public ReconciliationReport stale() {
        if (freshness == Freshness.STALE && allocations.isEmpty()) return this;
        return new ReconciliationReport(
                observationEpoch,
                List.of(),
                deficits,
                statuses,
                ambiguities,
                digest.stale(),
                Freshness.STALE);
    }

    public boolean authorizes(long expectedEpoch) {
        return freshness == Freshness.FRESH
                && digest.freshness() == InventoryDigest.Freshness.FRESH
                && observationEpoch == expectedEpoch;
    }

    public enum Freshness {
        FRESH,
        STALE
    }

    private static <T> List<T> sorted(
            List<T> values,
            java.util.function.Function<T, String> key,
            String field
    ) {
        Objects.requireNonNull(values, field);
        List<T> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, field + " member"));
        result.sort(Comparator.comparing(key));
        if (result.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException(field + " count out of bounds");
        }
        return List.copyOf(result);
    }

    private static void requireUniqueClaimIds(List<UUID> ids, String field) {
        Set<UUID> seen = new HashSet<>();
        for (UUID id : ids) {
            if (!seen.add(id)) throw new IllegalArgumentException("duplicate claim in " + field);
        }
    }
}
