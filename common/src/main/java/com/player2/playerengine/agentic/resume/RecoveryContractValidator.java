package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocol;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import com.player2.playerengine.agentic.resume.protocol.RegistryResourceIdentityCodec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Pure fail-closed structural, dependency, replay, protocol, and mass-balance validation. */
public final class RecoveryContractValidator {

    private RecoveryContractValidator() {}

    public static List<Issue> validate(
            List<StepRecoveryContract> steps,
            List<ResourceBinding> bindings,
            RecoveryProtocolRegistry protocols
    ) {
        Objects.requireNonNull(steps, "steps");
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(protocols, "protocols");
        List<Issue> issues = new ArrayList<>();
        if (!protocols.contains(RegistryResourceIdentityCodec.ID,
                RecoveryProtocol.Capability.RESOURCE_IDENTITY_CODEC)) {
            issues.add(Issue.plan(Code.UNKNOWN_CODEC, "identity_codec"));
        }
        if (steps.isEmpty() || steps.size() > RecoverySchema.MAX_STEPS) {
            issues.add(Issue.plan(Code.BOUNDS, "step_count"));
            return List.copyOf(issues);
        }
        if (bindings.size() > RecoverySchema.MAX_BINDINGS) {
            issues.add(Issue.plan(Code.BOUNDS, "binding_count"));
        }

        Map<String, StepRecoveryContract> byStep = new LinkedHashMap<>();
        Map<UUID, ClaimRef> claims = new HashMap<>();
        Map<UUID, EffectRef> effects = new HashMap<>();
        Set<UUID> worldEffectIds = new HashSet<>();
        Set<Integer> orders = new HashSet<>();
        int claimCount = 0;
        for (StepRecoveryContract step : steps) {
            if (byStep.putIfAbsent(step.stepId(), step) != null) {
                issues.add(Issue.at(Code.DUPLICATE_STEP_ID, step.stepId(), "duplicate_step"));
            }
            if (!orders.add(step.order())) issues.add(Issue.at(Code.DUPLICATE_ORDER, step.stepId(), "duplicate_order"));
            claimCount = Math.addExact(claimCount, step.inputs().size());
            requireProtocol(protocols, step.checkpointCodecId(), RecoveryProtocol.Capability.CHECKPOINT_CODEC,
                    step.stepId(), "checkpoint_codec", issues);
            requireProtocol(protocols, step.reconcilerId(), RecoveryProtocol.Capability.RECONCILER,
                    step.stepId(), "reconciler", issues);
            for (ResourceClaim claim : step.inputs()) {
                if (claims.putIfAbsent(claim.demandId(), new ClaimRef(step, claim)) != null) {
                    issues.add(Issue.at(Code.DUPLICATE_CONTRACT_ID, step.stepId(), "claim_id"));
                }
                requireProtocol(protocols, claim.custody().protocolId(), RecoveryProtocol.Capability.CUSTODY,
                        step.stepId(), "claim_custody", issues);
            }
            for (ResourceEffect effect : step.outputs()) {
                if (effects.putIfAbsent(effect.effectId(), new EffectRef(step, effect)) != null) {
                    issues.add(Issue.at(Code.DUPLICATE_CONTRACT_ID, step.stepId(), "effect_id"));
                }
                requireProtocol(protocols, effect.liveVerifierId(), RecoveryProtocol.Capability.LIVE_VERIFIER,
                        step.stepId(), "effect_verifier", issues);
            }
            for (WorldEffectContract effect : step.worldEffects()) {
                if (!worldEffectIds.add(effect.effectId()) || effects.containsKey(effect.effectId())) {
                    issues.add(Issue.at(Code.DUPLICATE_CONTRACT_ID, step.stepId(), "world_effect_id"));
                }
                requireProtocol(protocols, effect.protocolId(), RecoveryProtocol.Capability.WORLD_EFFECT,
                        step.stepId(), "world_effect_protocol", issues);
                requireProtocol(protocols, effect.liveVerifierId(), RecoveryProtocol.Capability.LIVE_VERIFIER,
                        step.stepId(), "world_effect_verifier", issues);
                if (effect.replayClass() == ReplayClass.NON_REPLAYABLE && effect.maxExecutions() != 1) {
                    issues.add(Issue.at(Code.UNSUPPORTED_REPLAY, step.stepId(), "world_effect_replay"));
                }
            }
        }
        if (claimCount > RecoverySchema.MAX_CLAIMS) issues.add(Issue.plan(Code.BOUNDS, "claim_count"));
        for (int order = 0; order < steps.size(); order++) {
            if (!orders.contains(order)) issues.add(Issue.plan(Code.NON_CANONICAL_ORDER, "step_order"));
        }

        Map<String, Set<String>> graph = new HashMap<>();
        for (String stepId : byStep.keySet()) graph.put(stepId, new HashSet<>());
        Set<UUID> bindingIds = new HashSet<>();
        Map<UUID, Long> capacityByClaim = new HashMap<>();
        Set<UUID> liveClaims = new HashSet<>();
        Map<UUID, Long> assignedByEffect = new HashMap<>();
        for (ResourceBinding binding : bindings) {
            if (!bindingIds.add(binding.bindingId())) {
                issues.add(Issue.at(Code.DUPLICATE_CONTRACT_ID, binding.consumerStepId(), "binding_id"));
            }
            StepRecoveryContract consumer = byStep.get(binding.consumerStepId());
            ClaimRef claimRef = claims.get(binding.consumerDemandId());
            if (consumer == null || claimRef == null || !claimRef.step().stepId().equals(binding.consumerStepId())) {
                issues.add(Issue.at(Code.INVALID_BINDING, binding.consumerStepId(), "consumer_demand"));
                continue;
            }
            ResourceClaim claim = claimRef.claim();
            List<ResourceKey> claimIntersection = ResourceSelector.intersection(
                    claim.selector(), binding.compatibleSelector());
            if (claimIntersection.isEmpty()) {
                issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "claim_selector"));
            }
            if (!binding.compatibleSelector().isConcrete()) {
                issues.add(Issue.at(Code.AMBIGUOUS_SELECTOR, consumer.stepId(), "binding_selector"));
            }
            if (binding.source() instanceof SupplySource.StepOutput source) {
                StepRecoveryContract producer = byStep.get(source.producerStepId());
                EffectRef effectRef = effects.get(source.producerEffectId());
                if (producer == null || effectRef == null
                        || !effectRef.step().stepId().equals(source.producerStepId())) {
                    issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "producer_effect"));
                    continue;
                }
                graph.get(producer.stepId()).add(consumer.stepId());
                ResourceEffect effect = effectRef.effect();
                if (ResourceSelector.intersection(effect.selector(), binding.compatibleSelector()).isEmpty()) {
                    issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "effect_selector"));
                }
                if (producer.order() >= consumer.order()) {
                    issues.add(Issue.at(Code.FORWARD_DEPENDENCY, consumer.stepId(), "producer_order"));
                }
                validateEffectBinding(producer, effect, claim, binding, issues);
                if (effect.yield() instanceof YieldContract.FixedBatch) {
                    try {
                        assignedByEffect.merge(effect.effectId(), binding.maxAssignableUnits(), Math::addExact);
                    } catch (ArithmeticException overflow) {
                        issues.add(Issue.at(Code.ARITHMETIC_OVERFLOW, consumer.stepId(), "effect_assignment"));
                    }
                }
            } else if (binding.source() instanceof SupplySource.RecoveryProvider provider) {
                requireProtocol(protocols, provider.providerId(), RecoveryProtocol.Capability.RECOVERY_PROVIDER,
                        consumer.stepId(), "recovery_provider", issues);
                if (binding.kind() != ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL) {
                    issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "provider_kind"));
                }
            } else if (binding.source() instanceof SupplySource.InitialStock initial) {
                requireProtocol(protocols, initial.recoveryProviderId(),
                        RecoveryProtocol.Capability.RECOVERY_PROVIDER,
                        consumer.stepId(), "initial_stock_provider", issues);
                if (binding.kind() != ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL) {
                    issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "initial_stock_kind"));
                }
            } else if (binding.source() instanceof SupplySource.ReusablePresence) {
                if (binding.kind() != ResourceBinding.BindingKind.REUSABLE_PRESENCE
                        || claim.kind() == ResourceClaim.ClaimKind.CONSUMPTIVE) {
                    issues.add(Issue.at(Code.INVALID_BINDING, consumer.stepId(), "presence_kind"));
                }
            }
            if (binding.kind() == ResourceBinding.BindingKind.LIVE_OBSERVED) {
                liveClaims.add(claim.demandId());
            } else {
                try {
                    capacityByClaim.merge(claim.demandId(), binding.maxAssignableUnits(), Math::addExact);
                } catch (ArithmeticException overflow) {
                    issues.add(Issue.at(Code.ARITHMETIC_OVERFLOW, consumer.stepId(), "claim_capacity"));
                }
            }
        }

        if (containsCycle(graph)) issues.add(Issue.plan(Code.DEPENDENCY_CYCLE, "dependency_graph"));
        for (ClaimRef claimRef : claims.values()) {
            ResourceClaim claim = claimRef.claim();
            long capacity = capacityByClaim.getOrDefault(claim.demandId(), 0L);
            boolean live = liveClaims.contains(claim.demandId());
            if (capacity < claim.requiredUnits() && !live) {
                issues.add(Issue.at(Code.INFEASIBLE_FLOW, claimRef.step().stepId(), "claim_capacity"));
            }
            if (claim.kind() != ResourceClaim.ClaimKind.CONSUMPTIVE
                    && capacity == 0L && !live) {
                issues.add(Issue.at(Code.INFEASIBLE_FLOW, claimRef.step().stepId(), "presence_source"));
            }
        }
        for (EffectRef effectRef : effects.values()) {
            if (effectRef.effect().yield() instanceof YieldContract.FixedBatch) {
                try {
                    long used = assignedByEffect.getOrDefault(effectRef.effect().effectId(), 0L);
                    if (used > effectRef.effect().maximumFixedUnits()) {
                        issues.add(Issue.at(Code.INFEASIBLE_FLOW, effectRef.step().stepId(), "effect_capacity"));
                    }
                } catch (ArithmeticException overflow) {
                    issues.add(Issue.at(Code.ARITHMETIC_OVERFLOW, effectRef.step().stepId(), "effect_capacity"));
                }
            }
        }
        validateBatchGroups(effects.values(), issues);
        return List.copyOf(issues);
    }

    private static void validateEffectBinding(
            StepRecoveryContract producer,
            ResourceEffect effect,
            ResourceClaim claim,
            ResourceBinding binding,
            List<Issue> issues
    ) {
        if (effect.yield() instanceof YieldContract.FixedBatch) {
            if (binding.kind() != ResourceBinding.BindingKind.FIXED_CAPACITY) {
                issues.add(Issue.at(Code.INVALID_BINDING, binding.consumerStepId(), "fixed_binding_kind"));
            }
            if (producer.replayClass() == ReplayClass.NON_REPLAYABLE
                    || producer.replayClass() == ReplayClass.VERIFY_AND_SKIP_ONLY) {
                issues.add(Issue.at(Code.UNSUPPORTED_REPLAY, producer.stepId(), "producer_replay"));
            }
        } else if (effect.yield() instanceof YieldContract.BoundedLiveTarget live) {
            if (binding.kind() != ResourceBinding.BindingKind.LIVE_OBSERVED
                    || claim.requiredUnits() > live.maxTargetUnits()) {
                issues.add(Issue.at(Code.INVALID_BINDING, binding.consumerStepId(), "live_target_binding"));
            }
            if (producer.replayClass() == ReplayClass.NON_REPLAYABLE
                    || producer.replayClass() == ReplayClass.VERIFY_AND_SKIP_ONLY) {
                issues.add(Issue.at(Code.UNSUPPORTED_REPLAY, producer.stepId(), "live_target_replay"));
            }
        } else if (effect.yield() instanceof YieldContract.Presence) {
            if (binding.kind() != ResourceBinding.BindingKind.REUSABLE_PRESENCE
                    || claim.kind() == ResourceClaim.ClaimKind.CONSUMPTIVE) {
                issues.add(Issue.at(Code.INVALID_BINDING, binding.consumerStepId(), "presence_binding"));
            }
        } else {
            issues.add(Issue.at(Code.UNBOUNDED_YIELD, producer.stepId(), "yield"));
        }
    }

    private static void validateBatchGroups(Iterable<EffectRef> effects, List<Issue> issues) {
        Map<UUID, EffectRef> representative = new HashMap<>();
        for (EffectRef ref : effects) {
            EffectRef previous = representative.putIfAbsent(ref.effect().batchGroupId(), ref);
            if (previous == null) continue;
            boolean bothFixed = previous.effect().yield() instanceof YieldContract.FixedBatch
                    && ref.effect().yield() instanceof YieldContract.FixedBatch;
            if (!bothFixed || previous.effect().maxActionExecutions() != ref.effect().maxActionExecutions()) {
                issues.add(Issue.at(Code.INFEASIBLE_FLOW, ref.step().stepId(), "batch_group_coupling"));
            }
        }
    }

    private static boolean containsCycle(Map<String, Set<String>> graph) {
        Map<String, Integer> indegree = new HashMap<>();
        for (String node : graph.keySet()) indegree.put(node, 0);
        for (Set<String> targets : graph.values()) {
            for (String target : targets) indegree.computeIfPresent(target, (key, value) -> value + 1);
        }
        ArrayDeque<String> ready = new ArrayDeque<>();
        indegree.forEach((node, degree) -> { if (degree == 0) ready.add(node); });
        int visited = 0;
        while (!ready.isEmpty()) {
            String node = ready.removeFirst();
            visited++;
            for (String target : graph.getOrDefault(node, Set.of())) {
                int next = indegree.computeIfPresent(target, (key, value) -> value - 1);
                if (next == 0) ready.add(target);
            }
        }
        return visited != graph.size();
    }

    private static void requireProtocol(
            RecoveryProtocolRegistry protocols,
            String id,
            RecoveryProtocol.Capability capability,
            String location,
            String detail,
            List<Issue> issues
    ) {
        if (!protocols.contains(id, capability)) issues.add(Issue.at(Code.UNKNOWN_CODEC, location, detail));
    }

    private record ClaimRef(StepRecoveryContract step, ResourceClaim claim) {}
    private record EffectRef(StepRecoveryContract step, ResourceEffect effect) {}

    public record Issue(Code code, String location, String detailToken) {
        public Issue {
            Objects.requireNonNull(code, "code");
            location = RecoverySchema.requireToken(location, "issue.location");
            detailToken = RecoverySchema.requireToken(detailToken, "issue.detailToken");
        }
        static Issue plan(Code code, String detail) { return new Issue(code, "plan", detail); }
        static Issue at(Code code, String location, String detail) { return new Issue(code, location, detail); }
    }

    public enum Code {
        BOUNDS,
        DUPLICATE_STEP_ID,
        DUPLICATE_ORDER,
        NON_CANONICAL_ORDER,
        DUPLICATE_CONTRACT_ID,
        UNKNOWN_CODEC,
        INVALID_BINDING,
        AMBIGUOUS_SELECTOR,
        FORWARD_DEPENDENCY,
        DEPENDENCY_CYCLE,
        ARITHMETIC_OVERFLOW,
        INFEASIBLE_FLOW,
        UNBOUNDED_YIELD,
        UNSUPPORTED_REPLAY,
        UNVERIFIABLE_OUTPUT
    }
}
