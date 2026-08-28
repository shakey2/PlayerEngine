package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Platform seam that keeps mutable Minecraft inventory objects out of reconciliation logic. */
@FunctionalInterface
public interface LiveCustodyObserver {

    LiveClaimObservation observe(ObservationRequest request);

    record ObservationRequest(
            UUID operationId,
            long expectedEpoch,
            List<CustodyIdentity> requiredCustodies
    ) {
        public ObservationRequest {
            operationId = RecoveryIds.require(operationId, "operationId");
            if (expectedEpoch < 0L) throw new IllegalArgumentException("expected epoch must be non-negative");
            Objects.requireNonNull(requiredCustodies, "requiredCustodies");
            List<CustodyIdentity> sorted = new ArrayList<>(requiredCustodies);
            sorted.forEach(value -> Objects.requireNonNull(value, "required custody"));
            sorted.sort(Comparator.naturalOrder());
            if (sorted.stream().distinct().count() != sorted.size()) {
                throw new IllegalArgumentException("duplicate required custody");
            }
            requiredCustodies = List.copyOf(sorted);
        }
    }
}
