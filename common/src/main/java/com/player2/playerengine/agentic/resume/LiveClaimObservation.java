package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable, bounded, slot-order-independent observation supplied by a platform inventory observer. */
public record LiveClaimObservation(
        long observationEpoch,
        List<CustodyContext> custodyContexts,
        List<ObservedStock> stock
) {

    public LiveClaimObservation {
        if (observationEpoch < 0L) throw new IllegalArgumentException("observation epoch must be non-negative");
        custodyContexts = normalizedContexts(custodyContexts);
        stock = normalizedStock(stock);
    }

    public ContextState contextState(CustodyIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        for (CustodyContext context : custodyContexts) {
            if (context.identity().equals(identity)) return context.state();
        }
        return ContextState.UNAVAILABLE;
    }

    public record CustodyContext(CustodyIdentity identity, ContextState state, String reasonToken) {
        public CustodyContext {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(state, "state");
            reasonToken = RecoverySchema.requireToken(reasonToken, "custody context reason");
        }
    }

    public enum ContextState {
        AVAILABLE,
        UNAVAILABLE,
        IDENTITY_MISMATCH,
        AMBIGUOUS
    }

    public record ObservedStock(
            CustodyIdentity custody,
            ResourceKey resource,
            long units,
            long durabilityUnits,
            Evidence evidence
    ) {
        public ObservedStock {
            Objects.requireNonNull(custody, "custody");
            Objects.requireNonNull(resource, "resource");
            RecoverySchema.requireUnits(units, "observed stock units");
            RecoverySchema.requireUnits(durabilityUnits, "observed durability units");
            Objects.requireNonNull(evidence, "evidence");
            if (units == 0L && durabilityUnits == 0L) {
                throw new IllegalArgumentException("empty stock observations must be omitted");
            }
            if (durabilityUnits > 0L && units == 0L) {
                throw new IllegalArgumentException("durability requires at least one live physical unit");
            }
            if (durabilityUnits > 0L && durabilityUnits % units != 0L) {
                throw new IllegalArgumentException(
                        "one normalized resource identity must have equal durability per physical unit");
            }
        }
    }

    public enum Evidence {
        LIVE_OBSERVED,
        RECEIPT_ONLY
    }

    private static List<CustodyContext> normalizedContexts(List<CustodyContext> values) {
        Objects.requireNonNull(values, "custodyContexts");
        if (values.size() > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("custody context count out of bounds");
        }
        List<CustodyContext> sorted = new ArrayList<>(values);
        sorted.forEach(value -> Objects.requireNonNull(value, "custody context"));
        sorted.sort(Comparator.comparing(CustodyContext::identity));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i - 1).identity().equals(sorted.get(i).identity())) {
                throw new IllegalArgumentException("duplicate custody context");
            }
        }
        return List.copyOf(sorted);
    }

    private static List<ObservedStock> normalizedStock(List<ObservedStock> values) {
        Objects.requireNonNull(values, "stock");
        if (values.size() > RecoverySchema.MAX_BINDINGS) {
            throw new IllegalArgumentException("observed stock entry count out of bounds");
        }
        Comparator<StockIdentity> comparator = Comparator
                .comparing(StockIdentity::custody)
                .thenComparing(StockIdentity::resource)
                .thenComparing(StockIdentity::evidence);
        Map<StockIdentity, long[]> aggregate = new java.util.TreeMap<>(comparator);
        long totalUnits = 0L;
        long totalDurability = 0L;
        for (ObservedStock value : values) {
            Objects.requireNonNull(value, "observed stock");
            totalUnits = RecoverySchema.checkedAdd(totalUnits, value.units(), "total observed stock");
            totalDurability = RecoverySchema.checkedAdd(
                    totalDurability, value.durabilityUnits(), "total observed durability");
            StockIdentity identity = new StockIdentity(value.custody(), value.resource(), value.evidence());
            long[] counts = aggregate.computeIfAbsent(identity, ignored -> new long[2]);
            counts[0] = RecoverySchema.checkedAdd(counts[0], value.units(), "aggregated stock units");
            counts[1] = RecoverySchema.checkedAdd(
                    counts[1], value.durabilityUnits(), "aggregated durability units");
        }
        List<ObservedStock> normalized = new ArrayList<>(aggregate.size());
        aggregate.forEach((identity, counts) -> normalized.add(new ObservedStock(
                identity.custody(), identity.resource(), counts[0], counts[1], identity.evidence())));
        return List.copyOf(normalized);
    }

    private record StockIdentity(
            CustodyIdentity custody,
            ResourceKey resource,
            Evidence evidence
    ) {}
}
