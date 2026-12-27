package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/** Detached deterministic live-allocation and fixed-batch supply simulator. */
public final class RecoveryContractSimulator {

    private RecoveryContractSimulator() {}

    public static SimulationResult simulate(DurableChainSnapshot snapshot, LiveState liveState) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(liveState, "liveState");
        List<RecoveryContractValidator.Issue> contractIssues = RecoveryContractValidator.validate(
                snapshot.steps(), snapshot.bindings(), liveState.protocols());
        if (!contractIssues.isEmpty()) return new SimulationResult(null, Map.of(), contractIssues);

        Map<UUID, ClaimRef> claims = new HashMap<>();
        List<ClaimRef> orderedClaims = new ArrayList<>();
        Map<UUID, Long> remaining = new HashMap<>();
        Map<ResourceKey, Long> stock = new TreeMap<>(liveState.availableUnits());
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceClaim claim : step.inputs()) {
                ClaimRef ref = new ClaimRef(step, claim);
                claims.put(claim.demandId(), ref);
                orderedClaims.add(ref);
                remaining.put(claim.demandId(), claim.requiredUnits());
            }
        }
        orderedClaims.sort(Comparator
                .comparing((ClaimRef ref) -> !ref.claim().selector().isConcrete())
                .thenComparingInt(ref -> ref.step().order())
                .thenComparing(ref -> ref.claim().demandId().toString()));

        // Live compatible surplus is provenance-neutral and always allocated first.
        for (ClaimRef ref : orderedClaims) {
            ResourceClaim claim = ref.claim();
            long need = remaining.get(claim.demandId());
            for (ResourceKey key : claim.selector().species()) {
                long observed = stock.getOrDefault(key, 0L);
                if (observed == 0L || need == 0L) continue;
                long allocated = Math.min(need, observed);
                need -= allocated;
                if (claim.kind() == ResourceClaim.ClaimKind.CONSUMPTIVE) {
                    stock.put(key, observed - allocated);
                }
            }
            remaining.put(claim.demandId(), need);
        }

        List<ResourceBinding> orderedBindings = new ArrayList<>(snapshot.bindings());
        orderedBindings.sort(Comparator
                .comparing((ResourceBinding binding) -> sourceRank(binding.source()))
                .thenComparing(ResourceBinding::consumerStepId)
                .thenComparing(binding -> binding.bindingId().toString()));
        List<RecoverySupplyPlan.BindingAssignment> assignments = new ArrayList<>();
        List<RecoverySupplyPlan.ProviderRequest> providerRequests = new ArrayList<>();
        for (ResourceBinding binding : orderedBindings) {
            long need = remaining.getOrDefault(binding.consumerDemandId(), 0L);
            if (need == 0L || binding.kind() != ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL) continue;
            long units = Math.min(need, binding.maxAssignableUnits());
            if (units == 0L) continue;
            String providerId;
            if (binding.source() instanceof SupplySource.RecoveryProvider provider) {
                providerId = provider.providerId();
            } else if (binding.source() instanceof SupplySource.InitialStock initial) {
                providerId = initial.recoveryProviderId();
            } else {
                continue;
            }
            providerRequests.add(new RecoverySupplyPlan.ProviderRequest(binding.bindingId(), providerId, units));
            assignments.add(new RecoverySupplyPlan.BindingAssignment(binding.bindingId(), units));
            remaining.put(binding.consumerDemandId(), need - units);
        }

        Map<UUID, EffectRef> effects = new HashMap<>();
        Map<UUID, List<EffectRef>> groups = new TreeMap<>(Comparator.comparing(UUID::toString));
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceEffect effect : step.outputs()) {
                EffectRef ref = new EffectRef(step, effect);
                effects.put(effect.effectId(), ref);
                groups.computeIfAbsent(effect.batchGroupId(), ignored -> new ArrayList<>()).add(ref);
            }
        }
        Map<UUID, List<ResourceBinding>> bindingsByEffect = new HashMap<>();
        for (ResourceBinding binding : orderedBindings) {
            if (binding.source() instanceof SupplySource.StepOutput source
                    && binding.kind() == ResourceBinding.BindingKind.FIXED_CAPACITY) {
                bindingsByEffect.computeIfAbsent(source.producerEffectId(), ignored -> new ArrayList<>()).add(binding);
            }
        }

        List<RecoverySupplyPlan.BatchSelection> batches = new ArrayList<>();
        List<RecoverySupplyPlan.FixedEffectBalance> balances = new ArrayList<>();
        List<RecoveryContractValidator.Issue> simulationIssues = new ArrayList<>();
        for (Map.Entry<UUID, List<EffectRef>> groupEntry : groups.entrySet()) {
            List<EffectRef> groupEffects = groupEntry.getValue();
            if (groupEffects.stream().noneMatch(ref -> ref.effect().yield() instanceof YieldContract.FixedBatch)) {
                continue;
            }
            long batchCount = 0L;
            Map<UUID, Long> desiredByEffect = new HashMap<>();
            for (EffectRef ref : groupEffects) {
                if (!(ref.effect().yield() instanceof YieldContract.FixedBatch fixed)) continue;
                long desired = 0L;
                Map<UUID, Long> localRemaining = new HashMap<>();
                for (ResourceBinding binding : bindingsByEffect.getOrDefault(ref.effect().effectId(), List.of())) {
                    long need = localRemaining.computeIfAbsent(
                            binding.consumerDemandId(), id -> remaining.getOrDefault(id, 0L));
                    long units = Math.min(need, binding.maxAssignableUnits());
                    desired = safeAdd(desired, units, simulationIssues, "sim_desired");
                    localRemaining.put(binding.consumerDemandId(), need - units);
                }
                desiredByEffect.put(ref.effect().effectId(), desired);
                long neededBatches = divideRoundUp(desired, fixed.unitsPerBatch());
                batchCount = Math.max(batchCount, neededBatches);
            }
            if (batchCount == 0L) continue;
            long maxBatches = groupEffects.stream().mapToLong(ref -> ref.effect().maxActionExecutions()).min().orElse(0L);
            if (batchCount > maxBatches) {
                simulationIssues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INFEASIBLE_FLOW, "sim_batch_limit"));
                continue;
            }
            batches.add(new RecoverySupplyPlan.BatchSelection(groupEntry.getKey(), batchCount));
            for (EffectRef ref : groupEffects) {
                if (!(ref.effect().yield() instanceof YieldContract.FixedBatch fixed)) continue;
                long produced;
                try {
                    produced = RecoverySchema.checkedMultiply(fixed.unitsPerBatch(), batchCount, "sim produced");
                } catch (ArithmeticException overflow) {
                    simulationIssues.add(RecoveryContractValidator.Issue.plan(
                            RecoveryContractValidator.Code.ARITHMETIC_OVERFLOW, "sim_produced"));
                    continue;
                }
                long unassigned = produced;
                long assigned = 0L;
                List<ResourceBinding> effectBindings = new ArrayList<>(
                        bindingsByEffect.getOrDefault(ref.effect().effectId(), List.of()));
                effectBindings.sort(Comparator.comparing(binding -> binding.bindingId().toString()));
                for (ResourceBinding binding : effectBindings) {
                    long need = remaining.getOrDefault(binding.consumerDemandId(), 0L);
                    long units = Math.min(Math.min(need, binding.maxAssignableUnits()), unassigned);
                    if (units == 0L) continue;
                    assignments.add(new RecoverySupplyPlan.BindingAssignment(binding.bindingId(), units));
                    remaining.put(binding.consumerDemandId(), need - units);
                    assigned += units;
                    unassigned -= units;
                }
                balances.add(new RecoverySupplyPlan.FixedEffectBalance(
                        ref.effect().effectId(), produced, assigned, unassigned));
            }
        }

        List<RecoverySupplyPlan.LiveTargetRequest> liveTargets = new ArrayList<>();
        Map<UUID, Long> liveTargetUnits = new HashMap<>();
        for (ResourceBinding binding : orderedBindings) {
            if (binding.kind() != ResourceBinding.BindingKind.LIVE_OBSERVED
                    || !(binding.source() instanceof SupplySource.StepOutput source)) continue;
            long need = remaining.getOrDefault(binding.consumerDemandId(), 0L);
            if (need == 0L) continue;
            EffectRef effectRef = effects.get(source.producerEffectId());
            if (effectRef == null
                    || !(effectRef.effect().yield() instanceof YieldContract.BoundedLiveTarget live)) continue;
            long current = liveTargetUnits.getOrDefault(effectRef.effect().effectId(), 0L);
            long next = Math.min(live.maxTargetUnits(), safeAdd(current, need, simulationIssues, "sim_live_target"));
            liveTargetUnits.put(effectRef.effect().effectId(), next);
        }
        for (Map.Entry<UUID, Long> entry : liveTargetUnits.entrySet()) {
            EffectRef ref = effects.get(entry.getKey());
            YieldContract.BoundedLiveTarget live = (YieldContract.BoundedLiveTarget) ref.effect().yield();
            liveTargets.add(new RecoverySupplyPlan.LiveTargetRequest(
                    entry.getKey(), entry.getValue(), live.maxAttempts(), live.maxWorldMutations()));
        }

        List<RecoverySupplyPlan.PresenceCheck> presenceChecks = new ArrayList<>();
        for (ResourceBinding binding : orderedBindings) {
            if (binding.kind() == ResourceBinding.BindingKind.REUSABLE_PRESENCE
                    && remaining.getOrDefault(binding.consumerDemandId(), 0L) > 0L) {
                presenceChecks.add(new RecoverySupplyPlan.PresenceCheck(binding.bindingId()));
            }
        }
        if (!simulationIssues.isEmpty()) return new SimulationResult(null, Map.copyOf(remaining), simulationIssues);
        UUID planId = RecoveryIds.semanticId("playerengine:recovery_supply_plan",
                snapshot.semanticPlanHash(), liveState.canonicalToken());
        RecoverySupplyPlan plan = new RecoverySupplyPlan(planId, batches, assignments, balances,
                liveTargets, providerRequests, presenceChecks);
        List<RecoveryContractValidator.Issue> planIssues = plan.validateAgainst(snapshot);
        return new SimulationResult(plan, Map.copyOf(remaining), planIssues);
    }

    private static int sourceRank(SupplySource source) {
        if (source instanceof SupplySource.InitialStock || source instanceof SupplySource.RecoveryProvider) return 0;
        if (source instanceof SupplySource.StepOutput) return 1;
        return 2;
    }

    private static long divideRoundUp(long numerator, long denominator) {
        if (numerator == 0L) return 0L;
        return 1L + ((numerator - 1L) / denominator);
    }

    private static long safeAdd(
            long left,
            long right,
            List<RecoveryContractValidator.Issue> issues,
            String token
    ) {
        try {
            return RecoverySchema.checkedAdd(left, right, token);
        } catch (RuntimeException overflow) {
            issues.add(RecoveryContractValidator.Issue.plan(
                    RecoveryContractValidator.Code.ARITHMETIC_OVERFLOW, token));
            return RecoverySchema.MAX_RESOURCE_UNITS;
        }
    }

    private record ClaimRef(StepRecoveryContract step, ResourceClaim claim) {}
    private record EffectRef(StepRecoveryContract step, ResourceEffect effect) {}

    public record LiveState(
            Map<ResourceKey, Long> availableUnits,
            com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry protocols
    ) {
        public LiveState {
            Objects.requireNonNull(availableUnits, "availableUnits");
            if (availableUnits.size() > RecoverySchema.MAX_CLAIMS) {
                throw new IllegalArgumentException("live observation species count out of bounds");
            }
            Map<ResourceKey, Long> sorted = new TreeMap<>();
            for (Map.Entry<ResourceKey, Long> entry : availableUnits.entrySet()) {
                ResourceKey key = Objects.requireNonNull(entry.getKey(), "live resource key");
                long units = RecoverySchema.requireUnits(
                        Objects.requireNonNull(entry.getValue(), "live resource units"), "live units");
                sorted.put(key, units);
            }
            availableUnits = Map.copyOf(sorted);
            Objects.requireNonNull(protocols, "protocols");
        }

        String canonicalToken() {
            StringBuilder value = new StringBuilder();
            new TreeMap<>(availableUnits).forEach((key, units) -> value
                    .append(key.registryId()).append('|')
                    .append(key.resourceId()).append('|')
                    .append(key.componentFingerprint()).append('|')
                    .append(units).append(';'));
            return value.toString();
        }
    }

    public record SimulationResult(
            RecoverySupplyPlan supplyPlan,
            Map<UUID, Long> remainingDeficits,
            List<RecoveryContractValidator.Issue> issues
    ) {
        public SimulationResult {
            remainingDeficits = Map.copyOf(Objects.requireNonNull(remainingDeficits, "remainingDeficits"));
            issues = List.copyOf(Objects.requireNonNull(issues, "issues"));
            if (supplyPlan == null && issues.isEmpty()) {
                throw new IllegalArgumentException("failed simulation requires issues");
            }
        }
        public boolean valid() { return supplyPlan != null && issues.isEmpty(); }
    }
}
