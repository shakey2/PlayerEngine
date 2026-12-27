package com.player2.playerengine.agentic.resume;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Deterministic bounded live allocator. No mutable Minecraft inventory type enters this class. */
public final class ClaimAllocator {

    public ClaimAllocator() {}

    private static final int MAX_FLOW_AUGMENTATIONS =
            RecoverySchema.MAX_CLAIMS * RecoverySchema.MAX_SELECTOR_SPECIES * 2
                    + RecoverySchema.MAX_BINDINGS;

    private static final Comparator<DesiredClaim> CLAIM_PRIORITY = Comparator
            .comparingInt((DesiredClaim value) -> value.claim().selector().species().size())
            .thenComparing((DesiredClaim value) -> !value.inFlight())
            .thenComparingInt(DesiredClaim::consumerOrder)
            .thenComparing(value -> value.claimId().toString());

    private static final Comparator<StockKey> STOCK_ORDER = Comparator
            .comparing(StockKey::resource)
            .thenComparing(StockKey::custody);

    /**
     * Reconciles desired authority against one bounded live snapshot.
     *
     * <p>Consumptive units and durability units use exact min-cost max-flow. Reusable physical
     * claims use explicit lifetime capacity: PRESENCE is shareable proof, CATALYST/BORROW may reuse
     * a unit only across non-overlapping intervals when the custody contract permits it, and tool
     * durability is never reused after allocation. Physical reusable floors are removed before the
     * consumptive flow, so a later debit cannot destroy a live catalyst or borrowed tool.
     */
    public ReconciliationReport reconcile(
            List<DesiredClaim> desiredClaims,
            LiveClaimObservation observation
    ) {
        return reconcile(desiredClaims, observation, Map.of());
    }

    public ReconciliationReport reconcile(
            List<DesiredClaim> desiredClaims,
            LiveClaimObservation observation,
            Map<UUID, Long> pendingProductionCapacity
    ) {
        Objects.requireNonNull(desiredClaims, "desiredClaims");
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(pendingProductionCapacity, "pendingProductionCapacity");
        if (desiredClaims.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("desired claim count out of bounds");
        }

        List<DesiredClaim> claims = new ArrayList<>(desiredClaims);
        claims.forEach(value -> Objects.requireNonNull(value, "desired claim"));
        claims.sort(Comparator.comparing(value -> value.claimId().toString()));
        Set<UUID> seenClaims = new HashSet<>();
        for (DesiredClaim claim : claims) {
            if (!seenClaims.add(claim.claimId())) throw new IllegalArgumentException("duplicate desired claim id");
            long pending = pendingProductionCapacity.getOrDefault(claim.claimId(), 0L);
            if (pending < 0L || pending > claim.outstandingUnits()) {
                throw new IllegalArgumentException("pending production capacity out of bounds");
            }
        }

        Map<StockKey, StockCount> live = liveStock(observation);
        Map<UUID, Map<ResourceKey, Long>> assigned = new HashMap<>();
        Map<UUID, ClaimObservationStatus> fixedStatuses = new HashMap<>();
        Map<UUID, AmbiguousEffect> ambiguities = new HashMap<>();
        List<DesiredClaim> eligible = new ArrayList<>();

        for (DesiredClaim claim : claims) {
            if (claim.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                    || claim.lifecycle() == DesiredClaim.DurableLifecycle.RELEASED) {
                fixedStatuses.put(claim.claimId(), status(claim, ClaimObservationStatus.State.SATISFIED,
                        claim.lifecycle() == DesiredClaim.DurableLifecycle.CONSUMED
                                ? "claim_consumed" : "claim_released"));
                continue;
            }
            if (claim.productionState() == DesiredClaim.ProductionState.PENDING_PRODUCTION) {
                fixedStatuses.put(claim.claimId(), status(
                        claim, ClaimObservationStatus.State.PENDING_PRODUCTION, "producer_pending"));
                continue;
            }
            LiveClaimObservation.ContextState context = observation.contextState(claim.custodyIdentity());
            if (context == LiveClaimObservation.ContextState.UNAVAILABLE) {
                fixedStatuses.put(claim.claimId(), status(
                        claim, ClaimObservationStatus.State.WAITING_CONTEXT, "custody_unavailable"));
                continue;
            }
            if (context == LiveClaimObservation.ContextState.IDENTITY_MISMATCH
                    || context == LiveClaimObservation.ContextState.AMBIGUOUS) {
                String reason = context == LiveClaimObservation.ContextState.IDENTITY_MISMATCH
                        ? "custody_identity_mismatch" : "custody_ambiguous";
                fixedStatuses.put(claim.claimId(), status(
                        claim, ClaimObservationStatus.State.AMBIGUOUS, reason));
                ambiguities.put(claim.claimId(), new AmbiguousEffect(
                        claim.claimId(), claim.custodyIdentity(), reason));
                continue;
            }
            eligible.add(claim);
        }

        Map<StockKey, Long> retainedPhysical = new TreeMap<>(STOCK_ORDER);
        allocatePresence(eligible, live, assigned, retainedPhysical);
        allocateReusableLifetimes(eligible, live, assigned, retainedPhysical);

        List<DesiredClaim> durabilityClaims = eligible.stream()
                .filter(value -> value.mode() == DesiredClaim.Mode.TOOL_DURABILITY)
                .toList();
        Map<StockKey, Long> durabilityCapacity = new TreeMap<>(STOCK_ORDER);
        live.forEach((key, count) -> {
            if (count.units() > 0L && count.durabilityUnits() > 0L) {
                durabilityCapacity.put(key, count.durabilityUnits());
            }
        });
        FlowResult durability = allocateFlow(durabilityClaims, durabilityCapacity, pendingProductionCapacity);
        Set<UUID> solverAmbiguous = new HashSet<>();
        if (durability.bounded()) {
            mergeAssignments(assigned, durability.assignments());
            Map<StockKey, Long> durabilityByStock = new TreeMap<>(STOCK_ORDER);
            durability.assignments().values().forEach(byStock -> byStock.forEach((key, units) ->
                    durabilityByStock.merge(key, units,
                            (left, right) -> RecoverySchema.checkedAdd(
                                    left, right, "allocated durability by stock"))));
            durabilityByStock.forEach((key, allocatedDurability) -> {
                StockCount count = live.get(key);
                long durabilityPerUnit = count.durabilityUnits() / count.units();
                retainedPhysical.merge(
                        key, ceilDivide(allocatedDurability, durabilityPerUnit), Math::max);
            });
        } else {
            durabilityClaims.forEach(value -> solverAmbiguous.add(value.claimId()));
        }

        List<DesiredClaim> consumptiveClaims = eligible.stream()
                .filter(value -> value.mode() == DesiredClaim.Mode.CONSUME)
                .toList();
        Map<StockKey, Long> consumptiveCapacity = new TreeMap<>(STOCK_ORDER);
        live.forEach((key, count) -> {
            long retained = retainedPhysical.getOrDefault(key, 0L);
            long free = Math.max(0L, count.units() - retained);
            if (free > 0L) consumptiveCapacity.put(key, free);
        });
        FlowResult consumptive = allocateFlow(
                consumptiveClaims, consumptiveCapacity, pendingProductionCapacity);
        if (consumptive.bounded()) {
            mergeAssignments(assigned, consumptive.assignments());
        } else {
            consumptiveClaims.forEach(value -> solverAmbiguous.add(value.claimId()));
        }

        List<ClaimAllocation> allocations = new ArrayList<>();
        List<ClaimDeficit> deficits = new ArrayList<>();
        List<ClaimObservationStatus> statuses = new ArrayList<>();
        for (DesiredClaim claim : claims) {
            ClaimObservationStatus fixed = fixedStatuses.get(claim.claimId());
            if (fixed != null) {
                statuses.add(fixed);
                continue;
            }
            if (solverAmbiguous.contains(claim.claimId())) {
                statuses.add(status(claim, ClaimObservationStatus.State.AMBIGUOUS, "allocation_solver_bound"));
                ambiguities.put(claim.claimId(), new AmbiguousEffect(
                        claim.claimId(), claim.custodyIdentity(), "allocation_solver_bound"));
                continue;
            }
            Map<ResourceKey, Long> byResource = assigned.getOrDefault(claim.claimId(), Map.of());
            long allocated = 0L;
            List<ClaimAllocation.ResourceAmount> resourceAmounts = new ArrayList<>();
            for (Map.Entry<ResourceKey, Long> entry : byResource.entrySet()) {
                if (entry.getValue() <= 0L) continue;
                allocated = RecoverySchema.checkedAdd(allocated, entry.getValue(), "claim allocated units");
                resourceAmounts.add(new ClaimAllocation.ResourceAmount(entry.getKey(), entry.getValue()));
            }
            if (allocated > 0L) {
                allocations.add(new ClaimAllocation(claim.claimId(), claim.mode(), resourceAmounts, allocated));
            }
            long outstanding = claim.outstandingUnits();
            long pending = Math.min(outstanding,
                    pendingProductionCapacity.getOrDefault(claim.claimId(), 0L));
            long missing = Math.max(0L, outstanding - allocated - pending);
            if (missing > 0L) {
                deficits.add(new ClaimDeficit(
                        claim.claimId(), claim.consumerStepId(), claim.claim().selector(), claim.mode(),
                        missing, claim.sourceBindingIds()));
                statuses.add(status(claim, ClaimObservationStatus.State.DEFICIT, "live_stock_deficit"));
            } else if (pending > 0L && allocated < outstanding) {
                statuses.add(status(claim, ClaimObservationStatus.State.PENDING_PRODUCTION,
                        "partially_pending_production"));
            } else {
                ClaimObservationStatus.State state = claim.mode() == DesiredClaim.Mode.CONSUME
                        ? ClaimObservationStatus.State.ALLOCATED
                        : ClaimObservationStatus.State.SATISFIED;
                statuses.add(status(claim, state,
                        state == ClaimObservationStatus.State.ALLOCATED
                                ? "live_stock_allocated" : "reusable_requirement_satisfied"));
            }
        }

        InventoryDigest digest = InventoryDigest.fresh(observation);
        return new ReconciliationReport(
                observation.observationEpoch(), allocations, deficits, statuses,
                List.copyOf(ambiguities.values()), digest, ReconciliationReport.Freshness.FRESH);
    }

    private static Map<StockKey, StockCount> liveStock(LiveClaimObservation observation) {
        Map<StockKey, StockCount> result = new TreeMap<>(STOCK_ORDER);
        for (LiveClaimObservation.ObservedStock stock : observation.stock()) {
            if (stock.evidence() != LiveClaimObservation.Evidence.LIVE_OBSERVED) continue;
            if (observation.contextState(stock.custody()) != LiveClaimObservation.ContextState.AVAILABLE) continue;
            StockKey key = new StockKey(stock.custody(), stock.resource());
            StockCount previous = result.getOrDefault(key, new StockCount(0L, 0L));
            result.put(key, new StockCount(
                    RecoverySchema.checkedAdd(previous.units(), stock.units(), "live stock units"),
                    RecoverySchema.checkedAdd(
                            previous.durabilityUnits(), stock.durabilityUnits(), "live durability units")));
        }
        return result;
    }

    private static void allocatePresence(
            List<DesiredClaim> eligible,
            Map<StockKey, StockCount> live,
            Map<UUID, Map<ResourceKey, Long>> assigned,
            Map<StockKey, Long> retainedPhysical
    ) {
        List<DesiredClaim> presence = eligible.stream()
                .filter(value -> value.mode() == DesiredClaim.Mode.PRESENCE)
                .sorted(CLAIM_PRIORITY)
                .toList();
        for (DesiredClaim claim : presence) {
            StockKey selected = candidates(claim, live.keySet()).stream()
                    .filter(key -> live.get(key).units() > 0L)
                    .findFirst().orElse(null);
            if (selected == null) continue;
            addAssignment(assigned, claim.claimId(), selected.resource(), 1L);
            retainedPhysical.merge(selected, 1L, Math::max);
        }
    }

    private static void allocateReusableLifetimes(
            List<DesiredClaim> eligible,
            Map<StockKey, StockCount> live,
            Map<UUID, Map<ResourceKey, Long>> assigned,
            Map<StockKey, Long> retainedPhysical
    ) {
        List<DesiredClaim> reusable = eligible.stream()
                .filter(value -> value.mode() == DesiredClaim.Mode.BORROW
                        || value.mode() == DesiredClaim.Mode.CATALYST)
                .sorted(CLAIM_PRIORITY)
                .toList();
        Map<StockKey, long[]> usage = new TreeMap<>(STOCK_ORDER);
        for (DesiredClaim claim : reusable) {
            int first = claim.claim().custody().allowsSequentialSharing()
                    ? claim.lifetime().firstConsumerOrder() : 0;
            int last = claim.claim().custody().allowsSequentialSharing()
                    ? claim.lifetime().lastConsumerOrder() : RecoverySchema.MAX_STEPS - 1;
            long remaining = claim.outstandingUnits();
            for (StockKey key : candidates(claim, live.keySet())) {
                if (remaining == 0L) break;
                long[] used = usage.computeIfAbsent(key, ignored -> new long[RecoverySchema.MAX_STEPS]);
                long capacity = live.get(key).units();
                for (int order = first; order <= last; order++) {
                    capacity = Math.min(capacity, Math.max(0L, live.get(key).units() - used[order]));
                }
                long grant = Math.min(remaining, capacity);
                if (grant == 0L) continue;
                for (int order = first; order <= last; order++) {
                    used[order] = RecoverySchema.checkedAdd(used[order], grant, "reusable lifetime usage");
                    retainedPhysical.merge(key, used[order], Math::max);
                }
                addAssignment(assigned, claim.claimId(), key.resource(), grant);
                remaining -= grant;
            }
        }
    }

    private static FlowResult allocateFlow(
            List<DesiredClaim> sourceClaims,
            Map<StockKey, Long> sourceCapacity,
            Map<UUID, Long> pendingProductionCapacity
    ) {
        List<DesiredClaim> claims = sourceClaims.stream().sorted(CLAIM_PRIORITY).toList();
        List<StockKey> stock = sourceCapacity.entrySet().stream()
                .filter(entry -> entry.getValue() > 0L)
                .map(Map.Entry::getKey)
                .sorted(STOCK_ORDER)
                .toList();
        if (claims.isEmpty() || stock.isEmpty()) return new FlowResult(true, Map.of());

        long capacityTotal = 0L;
        for (StockKey key : stock) {
            capacityTotal = RecoverySchema.checkedAdd(
                    capacityTotal, sourceCapacity.get(key), "allocation capacity total");
        }
        BigInteger flowBound = BigInteger.valueOf(capacityTotal);
        BigInteger claimTieBound = BigInteger.valueOf((long) claims.size() + 1L);
        BigInteger resourceBase = flowBound.multiply(claimTieBound).add(BigInteger.ONE);
        BigInteger resourceLayerBound = resourceBase
                .multiply(BigInteger.valueOf((long) stock.size() + 1L))
                .add(claimTieBound);
        BigInteger speciesBase = flowBound.multiply(resourceLayerBound).add(BigInteger.ONE);
        BigInteger maxPerUnitTie = speciesBase
                .multiply(BigInteger.valueOf(RecoverySchema.MAX_SELECTOR_SPECIES))
                .add(resourceLayerBound);
        BigInteger radix = flowBound.multiply(maxPerUnitTie.add(BigInteger.ONE)).add(BigInteger.ONE);

        int source = 0;
        int firstStock = 1;
        int firstClaim = firstStock + stock.size();
        int sink = firstClaim + claims.size();
        FlowNetwork network = new FlowNetwork(sink + 1);
        for (int stockIndex = 0; stockIndex < stock.size(); stockIndex++) {
            network.addEdge(source, firstStock + stockIndex, sourceCapacity.get(stock.get(stockIndex)), BigInteger.ZERO);
        }
        BigInteger priorityCost = radix;
        ClaimPriorityGroup previousGroup = null;
        for (int claimIndex = 0; claimIndex < claims.size(); claimIndex++) {
            DesiredClaim claim = claims.get(claimIndex);
            ClaimPriorityGroup group = ClaimPriorityGroup.of(claim);
            if (previousGroup != null && !previousGroup.equals(group)) {
                priorityCost = priorityCost.multiply(radix);
            }
            network.addEdge(firstClaim + claimIndex, sink,
                    liveDemand(claim, pendingProductionCapacity), priorityCost);
            previousGroup = group;
        }

        Map<FlowEdgeKey, EdgeRef> assignmentEdges = new HashMap<>();
        for (int stockIndex = 0; stockIndex < stock.size(); stockIndex++) {
            StockKey key = stock.get(stockIndex);
            for (int claimIndex = 0; claimIndex < claims.size(); claimIndex++) {
                DesiredClaim claim = claims.get(claimIndex);
                if (!claim.custodyIdentity().equals(key.custody())
                        || !claim.claim().selector().accepts(key.resource())) continue;
                int preference = claim.speciesPreference().indexOf(key.resource());
                BigInteger tieCost = speciesBase.multiply(BigInteger.valueOf(preference))
                        .add(resourceBase.multiply(BigInteger.valueOf(stockIndex)))
                        .add(BigInteger.valueOf(claimIndex));
                long capacity = Math.min(sourceCapacity.get(key),
                        liveDemand(claim, pendingProductionCapacity));
                EdgeRef ref = network.addEdge(
                        firstStock + stockIndex, firstClaim + claimIndex, capacity,
                        tieCost);
                assignmentEdges.put(new FlowEdgeKey(stockIndex, claimIndex), ref);
            }
        }

        if (!network.maxFlowMinCost(source, sink, MAX_FLOW_AUGMENTATIONS)) {
            return new FlowResult(false, Map.of());
        }
        Map<UUID, Map<StockKey, Long>> assignments = new HashMap<>();
        assignmentEdges.forEach((key, ref) -> {
            long flow = ref.originalCapacity() - ref.edge().capacity;
            if (flow <= 0L) return;
            DesiredClaim claim = claims.get(key.claimIndex());
            StockKey stockKey = stock.get(key.stockIndex());
            assignments.computeIfAbsent(claim.claimId(), ignored -> new TreeMap<>(STOCK_ORDER))
                    .put(stockKey, flow);
        });
        return new FlowResult(true, assignments);
    }

    private static long liveDemand(
            DesiredClaim claim,
            Map<UUID, Long> pendingProductionCapacity
    ) {
        return Math.max(0L, claim.outstandingUnits()
                - pendingProductionCapacity.getOrDefault(claim.claimId(), 0L));
    }

    private static List<StockKey> candidates(DesiredClaim claim, Set<StockKey> available) {
        List<StockKey> result = available.stream()
                .filter(key -> key.custody().equals(claim.custodyIdentity()))
                .filter(key -> claim.claim().selector().accepts(key.resource()))
                .sorted(Comparator
                        .comparingInt((StockKey key) -> claim.speciesPreference().indexOf(key.resource()))
                        .thenComparing(STOCK_ORDER))
                .toList();
        return result;
    }

    private static void mergeAssignments(
            Map<UUID, Map<ResourceKey, Long>> target,
            Map<UUID, Map<StockKey, Long>> source
    ) {
        source.forEach((claimId, byStock) -> byStock.forEach((stock, units) ->
                addAssignment(target, claimId, stock.resource(), units)));
    }

    private static void addAssignment(
            Map<UUID, Map<ResourceKey, Long>> assignments,
            UUID claimId,
            ResourceKey resource,
            long units
    ) {
        Map<ResourceKey, Long> byResource = assignments.computeIfAbsent(
                claimId, ignored -> new TreeMap<>());
        long previous = byResource.getOrDefault(resource, 0L);
        byResource.put(resource, RecoverySchema.checkedAdd(previous, units, "resource assignment"));
    }

    private static ClaimObservationStatus status(
            DesiredClaim claim,
            ClaimObservationStatus.State state,
            String reason
    ) {
        return new ClaimObservationStatus(claim.claimId(), state, reason);
    }

    private static long ceilDivide(long numerator, long denominator) {
        if (numerator < 0L || denominator <= 0L) {
            throw new IllegalArgumentException("ceil division requires non-negative/positive operands");
        }
        return numerator == 0L ? 0L : 1L + (numerator - 1L) / denominator;
    }

    private record StockKey(CustodyIdentity custody, ResourceKey resource) {}

    private record StockCount(long units, long durabilityUnits) {}

    private record FlowResult(boolean bounded, Map<UUID, Map<StockKey, Long>> assignments) {}

    private record FlowEdgeKey(int stockIndex, int claimIndex) {}

    private record ClaimPriorityGroup(int selectorSpecies, boolean notInFlight, int consumerOrder) {
        private static ClaimPriorityGroup of(DesiredClaim claim) {
            return new ClaimPriorityGroup(
                    claim.claim().selector().species().size(), !claim.inFlight(), claim.consumerOrder());
        }
    }

    private record EdgeRef(FlowEdge edge, long originalCapacity) {}

    /** Successive shortest augmenting path with exact arbitrary-precision lexicographic costs. */
    private static final class FlowNetwork {
        private final List<List<FlowEdge>> graph;

        private FlowNetwork(int nodes) {
            graph = new ArrayList<>(nodes);
            for (int i = 0; i < nodes; i++) graph.add(new ArrayList<>());
        }

        private EdgeRef addEdge(int from, int to, long capacity, BigInteger cost) {
            RecoverySchema.requireUnits(capacity, "flow edge capacity");
            Objects.requireNonNull(cost, "flow edge cost");
            FlowEdge forward = new FlowEdge(to, graph.get(to).size(), capacity, cost);
            FlowEdge reverse = new FlowEdge(from, graph.get(from).size(), 0L, cost.negate());
            graph.get(from).add(forward);
            graph.get(to).add(reverse);
            return new EdgeRef(forward, capacity);
        }

        private boolean maxFlowMinCost(int source, int sink, int augmentationLimit) {
            BigInteger[] potential = new BigInteger[graph.size()];
            Arrays.fill(potential, BigInteger.ZERO);
            int augmentations = 0;
            while (true) {
                BigInteger[] distance = new BigInteger[graph.size()];
                int[] previousNode = new int[graph.size()];
                int[] previousEdge = new int[graph.size()];
                Arrays.fill(previousNode, -1);
                PriorityQueue<NodeDistance> queue = new PriorityQueue<>();
                distance[source] = BigInteger.ZERO;
                queue.add(new NodeDistance(source, BigInteger.ZERO));
                while (!queue.isEmpty()) {
                    NodeDistance current = queue.remove();
                    if (!current.distance().equals(distance[current.node()])) continue;
                    List<FlowEdge> edges = graph.get(current.node());
                    for (int edgeIndex = 0; edgeIndex < edges.size(); edgeIndex++) {
                        FlowEdge edge = edges.get(edgeIndex);
                        if (edge.capacity == 0L) continue;
                        BigInteger reduced = edge.cost
                                .add(potential[current.node()])
                                .subtract(potential[edge.to]);
                        BigInteger next = current.distance().add(reduced);
                        if (distance[edge.to] == null || next.compareTo(distance[edge.to]) < 0) {
                            distance[edge.to] = next;
                            previousNode[edge.to] = current.node();
                            previousEdge[edge.to] = edgeIndex;
                            queue.add(new NodeDistance(edge.to, next));
                        }
                    }
                }
                if (distance[sink] == null) return true;
                if (++augmentations > augmentationLimit) return false;
                for (int node = 0; node < graph.size(); node++) {
                    if (distance[node] != null) potential[node] = potential[node].add(distance[node]);
                }
                long amount = Long.MAX_VALUE;
                for (int node = sink; node != source; node = previousNode[node]) {
                    if (previousNode[node] < 0) throw new IllegalStateException("broken flow predecessor chain");
                    amount = Math.min(amount, graph.get(previousNode[node]).get(previousEdge[node]).capacity);
                }
                for (int node = sink; node != source; node = previousNode[node]) {
                    FlowEdge edge = graph.get(previousNode[node]).get(previousEdge[node]);
                    edge.capacity -= amount;
                    FlowEdge reverse = graph.get(edge.to).get(edge.reverseIndex);
                    reverse.capacity = RecoverySchema.checkedAdd(reverse.capacity, amount, "reverse flow capacity");
                }
            }
        }
    }

    private static final class FlowEdge {
        private final int to;
        private final int reverseIndex;
        private long capacity;
        private final BigInteger cost;

        private FlowEdge(int to, int reverseIndex, long capacity, BigInteger cost) {
            this.to = to;
            this.reverseIndex = reverseIndex;
            this.capacity = capacity;
            this.cost = cost;
        }
    }

    private record NodeDistance(int node, BigInteger distance) implements Comparable<NodeDistance> {
        @Override
        public int compareTo(NodeDistance other) {
            int byDistance = distance.compareTo(other.distance);
            return byDistance != 0 ? byDistance : Integer.compare(node, other.node);
        }
    }
}
