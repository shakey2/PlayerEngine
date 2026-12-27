package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Persisted R3 metadata around the frozen R1 demand contract.
 *
 * <p>The wrapped {@link ResourceClaim}, consumer identity, source-binding lineage, lifecycle, and
 * reconciled debit count are authoritative. Allocations are deliberately absent and are rebuilt from
 * live observation.
 */
public record DesiredClaim(
        ResourceClaim claim,
        String consumerStepId,
        int consumerOrder,
        boolean inFlight,
        Mode mode,
        DurableLifecycle lifecycle,
        ProductionState productionState,
        CustodyIdentity custodyIdentity,
        Lifetime lifetime,
        List<ResourceKey> speciesPreference,
        List<UUID> sourceBindingIds,
        long reconciledUnits
) {

    public DesiredClaim {
        Objects.requireNonNull(claim, "claim");
        consumerStepId = RecoverySchema.requireStepId(consumerStepId, "consumerStepId");
        if (consumerOrder < 0 || consumerOrder >= RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("consumer order out of bounds");
        }
        Objects.requireNonNull(mode, "mode");
        requireCompatibleMode(claim.kind(), mode);
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(productionState, "productionState");
        Objects.requireNonNull(custodyIdentity, "custodyIdentity");
        if (!custodyIdentity.matches(claim.custody())) {
            throw new IllegalArgumentException("custody identity does not match claim contract");
        }
        Objects.requireNonNull(lifetime, "lifetime");
        if (!lifetime.contains(consumerOrder)) {
            throw new IllegalArgumentException("claim lifetime must contain its consumer order");
        }
        speciesPreference = normalizedPreference(speciesPreference, claim.selector());
        sourceBindingIds = normalizedBindingIds(sourceBindingIds);
        RecoverySchema.requireUnits(reconciledUnits, "reconciledUnits");
        if (reconciledUnits > claim.requiredUnits()) {
            throw new IllegalArgumentException("reconciled units exceed required units");
        }
        if (lifecycle == DurableLifecycle.CONSUMED && reconciledUnits != claim.requiredUnits()) {
            throw new IllegalArgumentException("consumed lifecycle requires the whole claim to be reconciled");
        }
        if (lifecycle == DurableLifecycle.PLANNED && reconciledUnits != 0L) {
            throw new IllegalArgumentException("planned claim cannot already contain a reconciled debit");
        }
        if (productionState == ProductionState.PENDING_PRODUCTION
                && lifecycle != DurableLifecycle.PLANNED && lifecycle != DurableLifecycle.DUE) {
            throw new IllegalArgumentException("only an outstanding claim can remain pending production");
        }
    }

    public static DesiredClaim live(
            ResourceClaim claim,
            String consumerStepId,
            int consumerOrder,
            boolean inFlight,
            Mode mode,
            CustodyIdentity custodyIdentity,
            List<UUID> sourceBindingIds
    ) {
        return new DesiredClaim(
                claim,
                consumerStepId,
                consumerOrder,
                inFlight,
                mode,
                DurableLifecycle.DUE,
                ProductionState.EXPECTED_LIVE,
                custodyIdentity,
                new Lifetime(consumerOrder, consumerOrder),
                claim.selector().species(),
                sourceBindingIds,
                0L);
    }

    public UUID claimId() {
        return claim.demandId();
    }

    public long outstandingUnits() {
        return claim.requiredUnits() - reconciledUnits;
    }

    public DesiredClaim withAdditionalReconciledUnits(long additionalUnits) {
        RecoverySchema.requireUnits(additionalUnits, "additional reconciled units");
        long next = RecoverySchema.checkedAdd(reconciledUnits, additionalUnits, "claim reconciled units");
        if (next > claim.requiredUnits()) {
            throw new IllegalArgumentException("reconciled units exceed claim requirement");
        }
        return withReconciledUnits(next);
    }

    public DesiredClaim withReconciledUnits(long units) {
        RecoverySchema.requireUnits(units, "reconciled units");
        if (units < reconciledUnits || units > claim.requiredUnits()) {
            throw new IllegalArgumentException("reconciled claim count cannot move backward or exceed required");
        }
        DurableLifecycle nextLifecycle = units == claim.requiredUnits()
                ? DurableLifecycle.CONSUMED : DurableLifecycle.DUE;
        return new DesiredClaim(
                claim, consumerStepId, consumerOrder, inFlight, mode, nextLifecycle,
                ProductionState.EXPECTED_LIVE, custodyIdentity, lifetime, speciesPreference,
                sourceBindingIds, units);
    }

    public DesiredClaim released() {
        return new DesiredClaim(
                claim, consumerStepId, consumerOrder, inFlight, mode, DurableLifecycle.RELEASED,
                productionState, custodyIdentity, lifetime, speciesPreference, sourceBindingIds,
                reconciledUnits);
    }

    public enum Mode {
        CONSUME,
        PRESENCE,
        BORROW,
        CATALYST,
        TOOL_DURABILITY
    }

    public enum DurableLifecycle {
        PLANNED,
        DUE,
        CONSUMED,
        RELEASED
    }

    public enum ProductionState {
        EXPECTED_LIVE,
        PENDING_PRODUCTION
    }

    /** Inclusive plan-order interval during which a reusable resource must remain available. */
    public record Lifetime(int firstConsumerOrder, int lastConsumerOrder) {
        public Lifetime {
            if (firstConsumerOrder < 0 || lastConsumerOrder < firstConsumerOrder
                    || lastConsumerOrder >= RecoverySchema.MAX_STEPS) {
                throw new IllegalArgumentException("claim lifetime out of bounds");
            }
        }

        public boolean contains(int order) {
            return order >= firstConsumerOrder && order <= lastConsumerOrder;
        }

        public boolean overlaps(Lifetime other) {
            Objects.requireNonNull(other, "other");
            return firstConsumerOrder <= other.lastConsumerOrder
                    && other.firstConsumerOrder <= lastConsumerOrder;
        }
    }

    private static void requireCompatibleMode(ResourceClaim.ClaimKind kind, Mode mode) {
        boolean compatible = switch (mode) {
            case CONSUME -> kind == ResourceClaim.ClaimKind.CONSUMPTIVE;
            case PRESENCE -> kind == ResourceClaim.ClaimKind.PRESENCE;
            case BORROW, TOOL_DURABILITY -> kind == ResourceClaim.ClaimKind.BORROWED_TOOL;
            case CATALYST -> kind == ResourceClaim.ClaimKind.CATALYST;
        };
        if (!compatible) throw new IllegalArgumentException("R3 claim mode disagrees with frozen R1 claim kind");
    }

    private static List<ResourceKey> normalizedPreference(
            List<ResourceKey> preference,
            ResourceSelector selector
    ) {
        Objects.requireNonNull(preference, "speciesPreference");
        if (preference.size() != selector.species().size()) {
            throw new IllegalArgumentException("species preference must cover the finite selector exactly");
        }
        List<ResourceKey> result = List.copyOf(preference);
        if (new HashSet<>(result).size() != result.size()
                || !new HashSet<>(result).equals(new HashSet<>(selector.species()))) {
            throw new IllegalArgumentException("species preference must be a permutation of selector species");
        }
        return result;
    }

    private static List<UUID> normalizedBindingIds(List<UUID> values) {
        Objects.requireNonNull(values, "sourceBindingIds");
        if (values.size() > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("claim lineage binding count out of bounds");
        }
        List<UUID> sorted = new ArrayList<>(values);
        sorted.forEach(value -> RecoveryIds.require(value, "sourceBindingId"));
        sorted.sort(Comparator.comparing(UUID::toString));
        Set<UUID> seen = new HashSet<>();
        for (UUID value : sorted) {
            if (!seen.add(value)) throw new IllegalArgumentException("duplicate source binding in claim lineage");
        }
        return List.copyOf(sorted);
    }
}
