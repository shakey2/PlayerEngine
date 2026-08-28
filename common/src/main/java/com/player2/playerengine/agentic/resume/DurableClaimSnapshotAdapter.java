package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Deterministically derives the R3 desired-claim authority from a frozen R1 snapshot and bindings. */
public final class DurableClaimSnapshotAdapter {

    private DurableClaimSnapshotAdapter() {}

    public static List<DesiredClaim> convert(
            DurableChainSnapshot snapshot,
            String currentStepId,
            Set<String> completedStepIds,
            ClaimSemanticsResolver semanticsResolver,
            CustodyIdentityResolver custodyResolver
    ) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(currentStepId, "currentStepId");
        Objects.requireNonNull(completedStepIds, "completedStepIds");
        Objects.requireNonNull(semanticsResolver, "semanticsResolver");
        Objects.requireNonNull(custodyResolver, "custodyResolver");

        Map<String, StepRecoveryContract> stepsById = new HashMap<>();
        for (StepRecoveryContract step : snapshot.steps()) stepsById.put(step.stepId(), step);
        StepRecoveryContract current = stepsById.get(currentStepId);
        if (current == null) throw new IllegalArgumentException("current step is absent from durable snapshot");
        if (completedStepIds.contains(currentStepId)) {
            throw new IllegalArgumentException("current step cannot already be completed");
        }
        Set<String> completed = Set.copyOf(completedStepIds);
        if (!stepsById.keySet().containsAll(completed)) {
            throw new IllegalArgumentException("completed step set contains an unknown step");
        }
        for (StepRecoveryContract step : snapshot.steps()) {
            if (step.order() < current.order() && !completed.contains(step.stepId())) {
                throw new IllegalArgumentException("a step before the current step is not completed");
            }
            if (step.order() >= current.order() && completed.contains(step.stepId())) {
                throw new IllegalArgumentException("completed step cannot be current or later than current");
            }
        }

        Map<UUID, List<ResourceBinding>> bindingsByDemand = new HashMap<>();
        for (ResourceBinding binding : snapshot.bindings()) {
            bindingsByDemand.computeIfAbsent(binding.consumerDemandId(), ignored -> new ArrayList<>())
                    .add(binding);
        }

        List<DesiredClaim> claims = new ArrayList<>();
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceClaim claim : step.inputs()) {
                List<ResourceBinding> lineage = List.copyOf(
                        bindingsByDemand.getOrDefault(claim.demandId(), List.of()));
                for (ResourceBinding binding : lineage) {
                    if (!binding.consumerStepId().equals(step.stepId())) {
                        throw new IllegalArgumentException("claim binding consumer does not match snapshot step");
                    }
                }
                ClaimSemantics semantics = Objects.requireNonNull(
                        semanticsResolver.resolve(step, claim), "claim semantics");
                DesiredClaim.DurableLifecycle lifecycle = lifecycle(step, current, completed);
                long reconciled = lifecycle == DesiredClaim.DurableLifecycle.CONSUMED
                        ? claim.requiredUnits() : 0L;
                DesiredClaim.ProductionState productionState =
                        lifecycle == DesiredClaim.DurableLifecycle.CONSUMED
                                ? DesiredClaim.ProductionState.EXPECTED_LIVE
                                : productionState(lineage, completed);
                claims.add(new DesiredClaim(
                        claim,
                        step.stepId(),
                        step.order(),
                        step.stepId().equals(currentStepId),
                        semantics.mode(),
                        lifecycle,
                        productionState,
                        Objects.requireNonNull(custodyResolver.resolve(step, claim), "custody identity"),
                        semantics.lifetime(),
                        semantics.speciesPreference(),
                        lineage.stream().map(ResourceBinding::bindingId).toList(),
                        reconciled));
            }
        }
        claims.sort(java.util.Comparator.comparing(value -> value.claimId().toString()));
        return List.copyOf(claims);
    }

    public static ClaimSemantics defaultSemantics(StepRecoveryContract step, ResourceClaim claim) {
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(claim, "claim");
        DesiredClaim.Mode mode = switch (claim.kind()) {
            case CONSUMPTIVE -> DesiredClaim.Mode.CONSUME;
            case PRESENCE -> DesiredClaim.Mode.PRESENCE;
            case BORROWED_TOOL -> DesiredClaim.Mode.BORROW;
            case CATALYST -> DesiredClaim.Mode.CATALYST;
        };
        return new ClaimSemantics(
                mode,
                new DesiredClaim.Lifetime(step.order(), step.order()),
                claim.selector().species());
    }

    /**
     * Quantitative portion of each demand still backed by unfinished producer bindings. Keeping this
     * per claim prevents a mixed 5-live + 5-pending demand from acquiring ten live units on resume.
     */
    public static Map<UUID, Long> pendingProductionCapacity(
            DurableChainSnapshot snapshot,
            Set<String> completedStepIds
    ) {
        Objects.requireNonNull(snapshot, "snapshot");
        Set<String> completed = Set.copyOf(Objects.requireNonNull(
                completedStepIds, "completedStepIds"));
        Map<UUID, Long> requiredByDemand = new HashMap<>();
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceClaim claim : step.inputs()) {
                requiredByDemand.put(claim.demandId(), claim.requiredUnits());
            }
        }
        Map<UUID, Long> result = new HashMap<>();
        for (ResourceBinding binding : snapshot.bindings()) {
            if (!(binding.source() instanceof SupplySource.StepOutput output)
                    || completed.contains(output.producerStepId())
                    || binding.kind() != ResourceBinding.BindingKind.FIXED_CAPACITY) {
                continue;
            }
            Long required = requiredByDemand.get(binding.consumerDemandId());
            if (required == null) {
                throw new IllegalArgumentException("pending producer binding demand is absent");
            }
            long prior = result.getOrDefault(binding.consumerDemandId(), 0L);
            long next = RecoverySchema.checkedAdd(prior, binding.maxAssignableUnits(),
                    "pending producer binding capacity");
            result.put(binding.consumerDemandId(), Math.min(required, next));
        }
        return Map.copyOf(result);
    }

    private static DesiredClaim.DurableLifecycle lifecycle(
            StepRecoveryContract step,
            StepRecoveryContract current,
            Set<String> completed
    ) {
        if (completed.contains(step.stepId())) return DesiredClaim.DurableLifecycle.CONSUMED;
        return step.order() <= current.order()
                ? DesiredClaim.DurableLifecycle.DUE
                : DesiredClaim.DurableLifecycle.PLANNED;
    }

    private static DesiredClaim.ProductionState productionState(
            List<ResourceBinding> lineage,
            Set<String> completed
    ) {
        if (lineage.isEmpty()) return DesiredClaim.ProductionState.EXPECTED_LIVE;
        boolean hasLiveOrCompletedSource = false;
        boolean hasPendingStepSource = false;
        for (ResourceBinding binding : lineage) {
            if (binding.source() instanceof SupplySource.StepOutput output) {
                if (completed.contains(output.producerStepId())) hasLiveOrCompletedSource = true;
                else hasPendingStepSource = true;
            } else {
                hasLiveOrCompletedSource = true;
            }
        }
        return hasPendingStepSource && !hasLiveOrCompletedSource
                ? DesiredClaim.ProductionState.PENDING_PRODUCTION
                : DesiredClaim.ProductionState.EXPECTED_LIVE;
    }

    @FunctionalInterface
    public interface ClaimSemanticsResolver {
        ClaimSemantics resolve(StepRecoveryContract step, ResourceClaim claim);

        static ClaimSemanticsResolver defaults() {
            return DurableClaimSnapshotAdapter::defaultSemantics;
        }
    }

    @FunctionalInterface
    public interface CustodyIdentityResolver {
        CustodyIdentity resolve(StepRecoveryContract step, ResourceClaim claim);
    }

    /**
     * Deterministic metadata absent from frozen R1. A registered step-kind resolver may select
     * TOOL_DURABILITY or extend a reusable lifetime; the default is a point lifetime and BORROW.
     */
    public record ClaimSemantics(
            DesiredClaim.Mode mode,
            DesiredClaim.Lifetime lifetime,
            List<ResourceKey> speciesPreference
    ) {
        public ClaimSemantics {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(lifetime, "lifetime");
            speciesPreference = List.copyOf(Objects.requireNonNull(
                    speciesPreference, "speciesPreference"));
            if (new HashSet<>(speciesPreference).size() != speciesPreference.size()) {
                throw new IllegalArgumentException("species preference contains duplicates");
            }
        }
    }
}
