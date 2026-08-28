package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Persisted fixed-batch assignments and bounded live/presence actions selected before mutation. */
public record RecoverySupplyPlan(
        UUID supplyPlanId,
        List<BatchSelection> batches,
        List<BindingAssignment> assignments,
        List<FixedEffectBalance> fixedBalances,
        List<LiveTargetRequest> liveTargets,
        List<ProviderRequest> providerRequests,
        List<PresenceCheck> presenceChecks
) {
    public RecoverySupplyPlan {
        supplyPlanId = RecoveryIds.require(supplyPlanId, "supplyPlanId");
        batches = sorted(batches, value -> value.batchGroupId().toString(), "batches");
        assignments = sorted(assignments, value -> value.bindingId().toString(), "assignments");
        fixedBalances = sorted(fixedBalances, value -> value.effectId().toString(), "fixedBalances");
        liveTargets = sorted(liveTargets, value -> value.effectId().toString(), "liveTargets");
        providerRequests = sorted(providerRequests, value -> value.bindingId().toString(), "providerRequests");
        presenceChecks = sorted(presenceChecks, value -> value.bindingId().toString(), "presenceChecks");
        int actions = Math.addExact(
                Math.addExact(Math.addExact(batches.size(), liveTargets.size()), providerRequests.size()),
                presenceChecks.size());
        if (actions > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("recovery action count out of bounds");
        }
    }

    public List<RecoveryContractValidator.Issue> validateAgainst(DurableChainSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        List<RecoveryContractValidator.Issue> issues = new ArrayList<>();
        Map<UUID, ResourceBinding> bindingById = new HashMap<>();
        for (ResourceBinding binding : snapshot.bindings()) bindingById.put(binding.bindingId(), binding);
        Map<UUID, ResourceEffect> effectById = new HashMap<>();
        Map<UUID, List<ResourceEffect>> effectsByGroup = new HashMap<>();
        for (StepRecoveryContract step : snapshot.steps()) {
            for (ResourceEffect effect : step.outputs()) {
                effectById.put(effect.effectId(), effect);
                effectsByGroup.computeIfAbsent(effect.batchGroupId(), ignored -> new ArrayList<>()).add(effect);
            }
        }
        Map<UUID, Long> selectedBatches = new HashMap<>();
        for (BatchSelection selection : batches) {
            if (selectedBatches.putIfAbsent(selection.batchGroupId(), selection.batchCount()) != null
                    || !effectsByGroup.containsKey(selection.batchGroupId())) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INVALID_BINDING, "supply_batch"));
            }
        }
        Map<UUID, Long> assignedByEffect = new HashMap<>();
        Set<UUID> assignedBindings = new HashSet<>();
        for (BindingAssignment assignment : assignments) {
            ResourceBinding binding = bindingById.get(assignment.bindingId());
            if (binding == null || !assignedBindings.add(assignment.bindingId())
                    || assignment.units() > binding.maxAssignableUnits()
                    || binding.kind() == ResourceBinding.BindingKind.LIVE_OBSERVED
                    || binding.kind() == ResourceBinding.BindingKind.REUSABLE_PRESENCE) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INVALID_BINDING, "supply_assignment"));
                continue;
            }
            if (binding.source() instanceof SupplySource.StepOutput source) {
                try {
                    assignedByEffect.merge(source.producerEffectId(), assignment.units(), Math::addExact);
                } catch (ArithmeticException overflow) {
                    issues.add(RecoveryContractValidator.Issue.plan(
                            RecoveryContractValidator.Code.ARITHMETIC_OVERFLOW, "supply_assignment"));
                }
            }
        }
        Map<UUID, FixedEffectBalance> balanceByEffect = new HashMap<>();
        for (FixedEffectBalance balance : fixedBalances) {
            ResourceEffect effect = effectById.get(balance.effectId());
            if (effect == null || !(effect.yield() instanceof YieldContract.FixedBatch fixed)
                    || balanceByEffect.putIfAbsent(balance.effectId(), balance) != null) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INFEASIBLE_FLOW, "fixed_balance"));
                continue;
            }
            Long count = selectedBatches.get(effect.batchGroupId());
            if (count == null || count > effect.maxActionExecutions()) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INFEASIBLE_FLOW, "fixed_batch_count"));
                continue;
            }
            try {
                long produced = RecoverySchema.checkedMultiply(fixed.unitsPerBatch(), count, "produced units");
                long assigned = assignedByEffect.getOrDefault(effect.effectId(), 0L);
                if (balance.producedUnits() != produced || balance.assignedUnits() != assigned
                        || RecoverySchema.checkedAdd(balance.assignedUnits(), balance.surplusUnits(), "effect balance")
                        != produced) {
                    issues.add(RecoveryContractValidator.Issue.plan(
                            RecoveryContractValidator.Code.INFEASIBLE_FLOW, "fixed_mass_balance"));
                }
            } catch (ArithmeticException overflow) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.ARITHMETIC_OVERFLOW, "fixed_mass_balance"));
            }
        }
        for (Map.Entry<UUID, Long> selection : selectedBatches.entrySet()) {
            for (ResourceEffect effect : effectsByGroup.getOrDefault(selection.getKey(), List.of())) {
                if (effect.yield() instanceof YieldContract.FixedBatch && !balanceByEffect.containsKey(effect.effectId())) {
                    issues.add(RecoveryContractValidator.Issue.plan(
                            RecoveryContractValidator.Code.INFEASIBLE_FLOW, "missing_byproduct_balance"));
                }
            }
        }
        Set<UUID> liveEffectIds = new HashSet<>();
        for (LiveTargetRequest request : liveTargets) {
            ResourceEffect effect = effectById.get(request.effectId());
            if (effect == null || !liveEffectIds.add(request.effectId())
                    || !(effect.yield() instanceof YieldContract.BoundedLiveTarget live)
                    || request.targetUnits() > live.maxTargetUnits()
                    || request.maxAttempts() > live.maxAttempts()
                    || request.maxWorldMutations() > live.maxWorldMutations()) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INFEASIBLE_FLOW, "live_target_request"));
            }
        }
        Set<UUID> presenceBindingIds = new HashSet<>();
        Set<UUID> providerBindingIds = new HashSet<>();
        for (ProviderRequest request : providerRequests) {
            ResourceBinding binding = bindingById.get(request.bindingId());
            String expectedProvider = null;
            if (binding != null && binding.source() instanceof SupplySource.RecoveryProvider provider) {
                expectedProvider = provider.providerId();
            } else if (binding != null && binding.source() instanceof SupplySource.InitialStock initial) {
                expectedProvider = initial.recoveryProviderId();
            }
            if (binding == null || !providerBindingIds.add(request.bindingId())
                    || expectedProvider == null || !expectedProvider.equals(request.providerId())
                    || request.units() > binding.maxAssignableUnits()) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INVALID_BINDING, "provider_request"));
            }
        }
        for (PresenceCheck check : presenceChecks) {
            ResourceBinding binding = bindingById.get(check.bindingId());
            if (binding == null || !presenceBindingIds.add(check.bindingId())
                    || binding.kind() != ResourceBinding.BindingKind.REUSABLE_PRESENCE) {
                issues.add(RecoveryContractValidator.Issue.plan(
                        RecoveryContractValidator.Code.INVALID_BINDING, "presence_check"));
            }
        }
        return List.copyOf(issues);
    }

    public record BatchSelection(UUID batchGroupId, long batchCount) {
        public BatchSelection {
            batchGroupId = RecoveryIds.require(batchGroupId, "batchGroupId");
            if (batchCount < 1L || batchCount > RecoverySchema.MAX_RECOVERY_ACTIONS) {
                throw new IllegalArgumentException("batch count out of bounds");
            }
        }
    }

    public record BindingAssignment(UUID bindingId, long units) {
        public BindingAssignment {
            bindingId = RecoveryIds.require(bindingId, "bindingId");
            RecoverySchema.requireUnits(units, "assignment units");
            if (units == 0L) throw new IllegalArgumentException("assignment units must be positive");
        }
    }

    public record FixedEffectBalance(UUID effectId, long producedUnits, long assignedUnits, long surplusUnits) {
        public FixedEffectBalance {
            effectId = RecoveryIds.require(effectId, "effectId");
            RecoverySchema.requireUnits(producedUnits, "producedUnits");
            RecoverySchema.requireUnits(assignedUnits, "assignedUnits");
            RecoverySchema.requireUnits(surplusUnits, "surplusUnits");
        }
    }

    public record LiveTargetRequest(UUID effectId, long targetUnits, int maxAttempts, int maxWorldMutations) {
        public LiveTargetRequest {
            effectId = RecoveryIds.require(effectId, "effectId");
            RecoverySchema.requireUnits(targetUnits, "targetUnits");
            if (targetUnits == 0L) throw new IllegalArgumentException("live target request must be positive");
            if (maxAttempts < 1 || maxAttempts > RecoverySchema.MAX_RETRY_ATTEMPTS) {
                throw new IllegalArgumentException("live target attempts out of bounds");
            }
            if (maxWorldMutations < 1
                    || maxWorldMutations > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("live target mutations out of bounds");
            }
        }
    }

    public record ProviderRequest(UUID bindingId, String providerId, long units) {
        public ProviderRequest {
            bindingId = RecoveryIds.require(bindingId, "bindingId");
            providerId = RecoverySchema.requireNamespacedId(providerId, "providerId");
            RecoverySchema.requireUnits(units, "provider units");
            if (units == 0L) throw new IllegalArgumentException("provider units must be positive");
        }
    }

    public record PresenceCheck(UUID bindingId) {
        public PresenceCheck { bindingId = RecoveryIds.require(bindingId, "bindingId"); }
    }

    private static <T> List<T> sorted(List<T> values, java.util.function.Function<T, String> key, String field) {
        Objects.requireNonNull(values, field);
        List<T> result = new ArrayList<>(values);
        result.forEach(value -> Objects.requireNonNull(value, field + " member"));
        result.sort(Comparator.comparing(key));
        return List.copyOf(result);
    }
}
