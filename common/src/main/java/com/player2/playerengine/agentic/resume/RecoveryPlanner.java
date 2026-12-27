package com.player2.playerengine.agentic.resume;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Pure deterministic backward dependency closure and sparse-overlay planner. */
public final class RecoveryPlanner {

    private RecoveryPlanner() {}

    public static Result plan(PlanningRequest request) {
        Objects.requireNonNull(request, "request");
        PlanningState state = new PlanningState(request);
        try {
            state.seedFutureDemands();
            state.expandClosure();
            return state.finish();
        } catch (ArithmeticException overflow) {
            state.fail(Reason.ARITHMETIC_OVERFLOW);
            return state.finish();
        } catch (IllegalArgumentException boundedFailure) {
            state.fail(Reason.BOUNDS_EXCEEDED);
            return state.finish();
        }
    }

    public record PlanningRequest(
            DurableChainSnapshot snapshot,
            int originalResumeTarget,
            long supplyPlanRevision,
            long remainingActiveTickBudget,
            int recoveryProgressCursor,
            LiveObservation observation,
            RecoveryProvider.Registry providers
    ) {
        public PlanningRequest {
            Objects.requireNonNull(snapshot, "snapshot");
            if (originalResumeTarget < 0 || originalResumeTarget > snapshot.steps().size()) {
                throw new IllegalArgumentException("originalResumeTarget out of bounds");
            }
            if (supplyPlanRevision < 0L) {
                throw new IllegalArgumentException("supplyPlanRevision must be non-negative");
            }
            if (remainingActiveTickBudget < 0L
                    || remainingActiveTickBudget > snapshot.originalActiveTickBudget()) {
                throw new IllegalArgumentException("remaining active-tick budget drift/out of bounds");
            }
            if (recoveryProgressCursor < 0
                    || recoveryProgressCursor > RecoverySchema.MAX_RECOVERY_ACTIONS) {
                throw new IllegalArgumentException("recoveryProgressCursor out of bounds");
            }
            Objects.requireNonNull(observation, "observation");
            Objects.requireNonNull(providers, "providers");
        }
    }

    public record LiveObservation(
            Map<ResourceKey, Long> relevantLiveCounts,
            Set<String> verifiedPostconditionStepIds,
            Set<String> replayCertifiedStepIds,
            Set<UUID> ambiguousEffectIds,
            Map<UUID, RecoveryProgressFingerprint.WorldVerification> worldVerification
    ) {
        public LiveObservation {
            relevantLiveCounts = sortedLiveCounts(relevantLiveCounts);
            verifiedPostconditionStepIds = sortedStepSet(
                    verifiedPostconditionStepIds, "verifiedPostconditionStepIds");
            replayCertifiedStepIds = sortedStepSet(replayCertifiedStepIds, "replayCertifiedStepIds");
            ambiguousEffectIds = sortedUuidSet(ambiguousEffectIds, "ambiguousEffectIds");
            worldVerification = sortedWorldVerification(worldVerification);
        }

        public static LiveObservation empty() {
            return new LiveObservation(Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
        }
    }

    public record Result(
            Outcome outcome,
            Reason reason,
            RecoveryOverlay overlay,
            RecoveryProgressFingerprint fingerprint
    ) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(reason, "reason");
            if (outcome == Outcome.SATISFIED && overlay != null) {
                throw new IllegalArgumentException("satisfied result cannot retain an overlay");
            }
            if (outcome != Outcome.SATISFIED) {
                Objects.requireNonNull(overlay, "overlay");
            }
            Objects.requireNonNull(fingerprint, "fingerprint");
        }

        public boolean recoverable() { return outcome == Outcome.RECOVERY_PLANNED; }
    }

    public enum Outcome { SATISFIED, PENDING_FORWARD_PRODUCTION, RECOVERY_PLANNED, BLOCKED }

    public enum Reason {
        NONE("none"),
        PENDING_PRODUCTION("pending_production"),
        MISSING_PROVIDER("missing_provider"),
        MISSING_SOURCE("missing_source"),
        UNSAFE_REPLAY("unsafe_replay"),
        AMBIGUOUS_EFFECT("ambiguous_effect"),
        FORWARD_INVALID_EDGE("forward_invalid_edge"),
        DEPENDENCY_CYCLE("dependency_cycle"),
        ARITHMETIC_OVERFLOW("arithmetic_overflow"),
        BOUNDS_EXCEEDED("bounds_exceeded"),
        INVALID_SUPPLY_PLAN("invalid_supply_plan");

        private final String token;
        Reason(String token) { this.token = token; }
        public String token() { return token; }
    }

    private static final class PlanningState {
        private final PlanningRequest request;
        private final Map<String, StepRecoveryContract> stepsById = new HashMap<>();
        private final Map<Integer, StepRecoveryContract> stepsByOrder = new HashMap<>();
        private final Map<UUID, DemandRef> demandsById = new HashMap<>();
        private final Map<UUID, EffectRef> effectsById = new HashMap<>();
        private final Map<UUID, List<EffectRef>> effectsByGroup = new HashMap<>();
        private final Map<UUID, List<ResourceBinding>> bindingsByDemand = new HashMap<>();
        private final Map<ResourceKey, Long> available;
        private final Deque<UUID> demandQueue = new ArrayDeque<>();
        private final Map<UUID, Long> queuedDemandUnits = new HashMap<>();
        private final Map<UUID, Long> processedDemandUnits = new HashMap<>();
        private final Map<UUID, DeficitAccumulator> deficits = new HashMap<>();
        private final Map<UUID, Long> bindingAssignments = new HashMap<>();
        private final Map<UUID, Long> providerRequests = new HashMap<>();
        private final Map<UUID, Long> desiredByEffect = new HashMap<>();
        private final Map<UUID, Long> selectedBatchCounts = new HashMap<>();
        private final Map<UUID, Long> selectedLiveTargets = new HashMap<>();
        private final Set<UUID> selectedPresenceChecks = new HashSet<>();
        private final Set<String> closureSteps = new LinkedHashSet<>();
        private final Set<String> blockedSteps = new HashSet<>();
        private final Map<String, Set<String>> dependencies = new HashMap<>();
        private Reason failure = Reason.NONE;

        private PlanningState(PlanningRequest request) {
            this.request = request;
            this.available = new TreeMap<>(request.observation().relevantLiveCounts());
            for (StepRecoveryContract step : request.snapshot().steps()) {
                stepsById.put(step.stepId(), step);
                stepsByOrder.put(step.order(), step);
                for (ResourceClaim claim : step.inputs()) {
                    demandsById.put(claim.demandId(), new DemandRef(step, claim));
                }
                for (ResourceEffect effect : step.outputs()) {
                    EffectRef ref = new EffectRef(step, effect);
                    effectsById.put(effect.effectId(), ref);
                    effectsByGroup.computeIfAbsent(effect.batchGroupId(), ignored -> new ArrayList<>()).add(ref);
                }
            }
            for (ResourceBinding binding : request.snapshot().bindings()) {
                bindingsByDemand.computeIfAbsent(binding.consumerDemandId(), ignored -> new ArrayList<>())
                        .add(binding);
            }
            for (List<ResourceBinding> bindings : bindingsByDemand.values()) {
                bindings.sort(this::compareBindings);
            }
        }

        private void seedFutureDemands() {
            List<DemandRef> initial = new ArrayList<>();
            for (DemandRef ref : demandsById.values()) {
                if (ref.step().order() >= request.originalResumeTarget()) initial.add(ref);
            }
            initial.sort(Comparator
                    .comparing((DemandRef ref) -> !ref.claim().selector().isConcrete())
                    .thenComparingInt(ref -> ref.step().order())
                    .thenComparing(ref -> ref.claim().demandId().toString()));
            for (DemandRef ref : initial) enqueue(ref.claim().demandId(), ref.claim().requiredUnits());
        }

        private void expandClosure() {
            while (!demandQueue.isEmpty() && failure == Reason.NONE) {
                UUID demandId = demandQueue.removeFirst();
                long requested = queuedDemandUnits.getOrDefault(demandId, 0L);
                long processed = processedDemandUnits.getOrDefault(demandId, 0L);
                if (requested <= processed) continue;
                long increment = requested - processed;
                processedDemandUnits.put(demandId, requested);
                DemandRef demand = demandsById.get(demandId);
                if (demand == null) {
                    fail(Reason.MISSING_SOURCE);
                    break;
                }
                long missing = allocateLive(demand.claim(), increment);
                if (missing == 0L) continue;
                DeficitAccumulator accumulator = deficits.computeIfAbsent(demandId,
                        ignored -> new DeficitAccumulator(demand));
                accumulator.addMissing(missing);
                resolveMissing(demand, missing, accumulator);
            }
        }

        private long allocateLive(ResourceClaim claim, long requestedUnits) {
            long remaining = requestedUnits;
            for (ResourceKey key : claim.selector().species()) {
                if (remaining == 0L) break;
                long observed = available.getOrDefault(key, 0L);
                if (observed == 0L) continue;
                long assigned = Math.min(remaining, observed);
                remaining -= assigned;
                if (claim.kind() == ResourceClaim.ClaimKind.CONSUMPTIVE) {
                    available.put(key, observed - assigned);
                }
            }
            return remaining;
        }

        private void resolveMissing(DemandRef demand, long missing, DeficitAccumulator deficit) {
            long remaining = missing;
            Reason deferredFailure = Reason.MISSING_SOURCE;
            for (ResourceBinding binding : bindingsByDemand.getOrDefault(
                    demand.claim().demandId(), List.of())) {
                if (remaining == 0L || failure != Reason.NONE) break;
                long selected;
                if (binding.source() instanceof SupplySource.StepOutput source) {
                    EffectRef producer = effectsById.get(source.producerEffectId());
                    if (producer == null || !producer.step().stepId().equals(source.producerStepId())) continue;
                    if (producer.step().stepId().equals(demand.step().stepId())) {
                        blockProducer(producer.step(), Reason.DEPENDENCY_CYCLE);
                        deficit.addBlocked(remaining);
                        fail(Reason.DEPENDENCY_CYCLE);
                        break;
                    }
                    if (producer.step().order() >= request.originalResumeTarget()) {
                        if (producer.step().order() >= demand.step().order()) {
                            deferredFailure = Reason.FORWARD_INVALID_EDGE;
                            continue;
                        }
                        selected = Math.min(remaining, bindingCapacity(binding, producer.effect()));
                        if (selected > 0L) {
                            deficit.addPending(selected);
                            remaining -= selected;
                        }
                        continue;
                    }
                    if (producer.step().order() >= demand.step().order()) {
                        deferredFailure = Reason.FORWARD_INVALID_EDGE;
                        continue;
                    }
                    if (request.observation().ambiguousEffectIds().contains(producer.effect().effectId())) {
                        blockProducer(producer.step(), Reason.AMBIGUOUS_EFFECT);
                        deficit.addBlocked(remaining);
                        fail(Reason.AMBIGUOUS_EFFECT);
                        break;
                    }
                    if (!replayAuthorized(producer.step())) {
                        blockProducer(producer.step(), Reason.UNSAFE_REPLAY);
                        deficit.addBlocked(remaining);
                        fail(Reason.UNSAFE_REPLAY);
                        break;
                    }
                    long capacity = bindingCapacity(binding, producer.effect());
                    selected = Math.min(remaining, capacity);
                    if (selected == 0L) continue;
                    if (!addDependency(demand.step().stepId(), producer.step().stepId())) {
                        blockProducer(producer.step(), Reason.DEPENDENCY_CYCLE);
                        deficit.addBlocked(remaining);
                        fail(Reason.DEPENDENCY_CYCLE);
                        break;
                    }
                    selectProducer(binding, producer, selected);
                    remaining -= selected;
                    continue;
                }
                String providerId = providerId(binding.source());
                if (providerId != null) {
                    RecoveryProvider provider = request.providers().find(providerId).orElse(null);
                    if (provider == null) {
                        deferredFailure = Reason.MISSING_PROVIDER;
                        continue;
                    }
                    long capacity;
                    try {
                        capacity = RecoverySchema.requireUnits(
                                provider.planningCapacity(binding.compatibleSelector()),
                                "provider planning capacity");
                    } catch (RuntimeException unavailable) {
                        deferredFailure = Reason.MISSING_PROVIDER;
                        continue;
                    }
                    capacity = Math.min(capacity, binding.maxAssignableUnits());
                    selected = Math.min(remaining, capacity);
                    if (selected == 0L) {
                        deferredFailure = Reason.MISSING_PROVIDER;
                        continue;
                    }
                    merge(providerRequests, binding.bindingId(), selected, "provider request");
                    merge(bindingAssignments, binding.bindingId(), selected, "provider assignment");
                    remaining -= selected;
                    continue;
                }
                if (binding.source() instanceof SupplySource.ReusablePresence
                        && binding.kind() == ResourceBinding.BindingKind.REUSABLE_PRESENCE) {
                    selectedPresenceChecks.add(binding.bindingId());
                    remaining -= Math.min(remaining, 1L);
                }
            }
            if (remaining > 0L && failure == Reason.NONE) {
                deficit.addBlocked(remaining);
                fail(deferredFailure);
            }
        }

        private void selectProducer(ResourceBinding binding, EffectRef producer, long units) {
            closureSteps.add(producer.step().stepId());
            if (producer.effect().yield() instanceof YieldContract.FixedBatch fixed) {
                merge(bindingAssignments, binding.bindingId(), units, "binding assignment");
                merge(desiredByEffect, producer.effect().effectId(), units, "effect demand");
                updateFixedGroup(producer.effect().batchGroupId());
            } else if (producer.effect().yield() instanceof YieldContract.BoundedLiveTarget live) {
                long previous = selectedLiveTargets.getOrDefault(producer.effect().effectId(), 0L);
                long next = RecoverySchema.checkedAdd(previous, units, "live target");
                if (next > live.maxTargetUnits()) throw new IllegalArgumentException("live target bound exceeded");
                selectedLiveTargets.put(producer.effect().effectId(), next);
                if (previous == 0L) enqueueProducerInputs(producer.step(), 1L);
            } else {
                selectedPresenceChecks.add(binding.bindingId());
            }
        }

        private void updateFixedGroup(UUID groupId) {
            List<EffectRef> effects = effectsByGroup.getOrDefault(groupId, List.of());
            if (effects.isEmpty()) throw new IllegalArgumentException("missing batch group");
            StepRecoveryContract producerStep = null;
            long requiredBatches = 0L;
            long maxBatches = RecoverySchema.MAX_RECOVERY_ACTIONS;
            for (EffectRef ref : effects) {
                if (!(ref.effect().yield() instanceof YieldContract.FixedBatch fixed)) {
                    throw new IllegalArgumentException("mixed yield batch group");
                }
                if (producerStep == null) producerStep = ref.step();
                if (!producerStep.stepId().equals(ref.step().stepId())) {
                    throw new IllegalArgumentException("batch group crosses producer steps");
                }
                long desired = desiredByEffect.getOrDefault(ref.effect().effectId(), 0L);
                requiredBatches = Math.max(requiredBatches, divideRoundUp(desired, fixed.unitsPerBatch()));
                maxBatches = Math.min(maxBatches, ref.effect().maxActionExecutions());
            }
            if (requiredBatches > maxBatches) throw new IllegalArgumentException("batch group capacity exceeded");
            long previous = selectedBatchCounts.getOrDefault(groupId, 0L);
            if (requiredBatches <= previous) return;
            selectedBatchCounts.put(groupId, requiredBatches);
            enqueueProducerInputs(Objects.requireNonNull(producerStep), requiredBatches - previous);
        }

        /** R1 claims are the frozen per-action input vector; scale only newly selected batches. */
        private void enqueueProducerInputs(StepRecoveryContract producerStep, long addedBatches) {
            for (ResourceClaim claim : producerStep.inputs()) {
                enqueue(claim.demandId(), RecoverySchema.checkedMultiply(
                        claim.requiredUnits(), addedBatches, "producer input units"));
            }
        }

        private void enqueue(UUID demandId, long units) {
            if (units == 0L) return;
            merge(queuedDemandUnits, demandId, units, "queued demand");
            demandQueue.addLast(demandId);
            if (demandQueue.size() > RecoverySchema.MAX_CLAIMS * RecoverySchema.MAX_RECOVERY_ACTIONS) {
                throw new IllegalArgumentException("dependency closure queue out of bounds");
            }
        }

        private boolean addDependency(String consumerStepId, String producerStepId) {
            dependencies.computeIfAbsent(consumerStepId, ignored -> new HashSet<>()).add(producerStepId);
            return !hasPath(producerStepId, consumerStepId, new HashSet<>());
        }

        private boolean hasPath(String current, String target, Set<String> visited) {
            if (current.equals(target)) return true;
            if (!visited.add(current)) return false;
            for (String next : dependencies.getOrDefault(current, Set.of())) {
                if (hasPath(next, target, visited)) return true;
            }
            return false;
        }

        private boolean replayAuthorized(StepRecoveryContract step) {
            return step.replayClass() == ReplayClass.IDEMPOTENT
                    || (step.replayClass() == ReplayClass.RECEIPT_GUARDED
                    && request.observation().replayCertifiedStepIds().contains(step.stepId()));
        }

        private void blockProducer(StepRecoveryContract step, Reason reason) {
            closureSteps.add(step.stepId());
            blockedSteps.add(step.stepId());
            failure = reason;
        }

        private Result finish() {
            List<RecoveryOverlay.Deficit> frozenDeficits = freezeDeficits();
            Map<UUID, Long> deficitVector = new LinkedHashMap<>();
            for (RecoveryOverlay.Deficit deficit : frozenDeficits) {
                deficitVector.merge(deficit.demandId(), deficit.units(), Math::addExact);
            }
            int frontier = closureSteps.stream()
                    .map(stepsById::get)
                    .filter(Objects::nonNull)
                    .mapToInt(StepRecoveryContract::order)
                    .min().orElse(request.originalResumeTarget());
            long postconditionBitmap = postconditionBitmap();
            RecoveryProgressFingerprint fingerprint;
            try {
                fingerprint = RecoveryProgressFingerprint.create(
                        request.snapshot().semanticPlanHash(), request.originalResumeTarget(), frontier,
                        request.recoveryProgressCursor(), deficitVector, new ArrayList<>(closureSteps),
                        postconditionBitmap, request.observation().relevantLiveCounts(),
                        request.observation().worldVerification());
            } catch (RuntimeException oversizedFingerprint) {
                fail(Reason.BOUNDS_EXCEEDED);
                fingerprint = RecoveryProgressFingerprint.create(
                        request.snapshot().semanticPlanHash(), request.originalResumeTarget(), frontier,
                        request.recoveryProgressCursor(), Map.of(), List.of(), postconditionBitmap,
                        Map.of(), Map.of());
            }
            if (frozenDeficits.isEmpty() && failure == Reason.NONE) {
                return new Result(Outcome.SATISFIED, Reason.NONE, null, fingerprint);
            }

            RecoverySupplyPlan supplyPlan;
            try {
                supplyPlan = createSupplyPlan();
            } catch (ArithmeticException overflow) {
                fail(Reason.ARITHMETIC_OVERFLOW);
                supplyPlan = emptySupplyPlan();
            } catch (RuntimeException boundedFailure) {
                fail(Reason.BOUNDS_EXCEEDED);
                supplyPlan = emptySupplyPlan();
            }
            if (!supplyPlan.validateAgainst(request.snapshot()).isEmpty()) fail(Reason.INVALID_SUPPLY_PLAN);
            RecoveryOverlay overlay = createOverlay(frontier, frozenDeficits, supplyPlan);
            if (failure != Reason.NONE) {
                return new Result(Outcome.BLOCKED, failure, overlay, fingerprint);
            }
            boolean pendingOnly = overlay.actions().isEmpty()
                    && frozenDeficits.stream().allMatch(deficit ->
                    deficit.status() == RecoveryOverlay.DeficitStatus.PENDING_PRODUCTION);
            if (pendingOnly) {
                return new Result(Outcome.PENDING_FORWARD_PRODUCTION,
                        Reason.PENDING_PRODUCTION, overlay, fingerprint);
            }
            return new Result(Outcome.RECOVERY_PLANNED, Reason.NONE, overlay, fingerprint);
        }

        private RecoverySupplyPlan emptySupplyPlan() {
            UUID id = RecoveryIds.semanticId("playerengine:recovery_supply_plan",
                    request.snapshot().semanticPlanHash(), Integer.toString(request.originalResumeTarget()),
                    Long.toString(request.supplyPlanRevision()), "blocked");
            return new RecoverySupplyPlan(id, List.of(), List.of(), List.of(),
                    List.of(), List.of(), List.of());
        }

        private RecoverySupplyPlan createSupplyPlan() {
            List<RecoverySupplyPlan.BatchSelection> batches = new ArrayList<>();
            List<RecoverySupplyPlan.BindingAssignment> assignments = new ArrayList<>();
            List<RecoverySupplyPlan.FixedEffectBalance> balances = new ArrayList<>();
            List<RecoverySupplyPlan.LiveTargetRequest> liveTargets = new ArrayList<>();
            List<RecoverySupplyPlan.ProviderRequest> providers = new ArrayList<>();
            List<RecoverySupplyPlan.PresenceCheck> presenceChecks = new ArrayList<>();
            selectedBatchCounts.forEach((groupId, count) ->
                    batches.add(new RecoverySupplyPlan.BatchSelection(groupId, count)));
            bindingAssignments.forEach((bindingId, units) ->
                    assignments.add(new RecoverySupplyPlan.BindingAssignment(bindingId, units)));
            for (Map.Entry<UUID, Long> selection : selectedBatchCounts.entrySet()) {
                for (EffectRef ref : effectsByGroup.getOrDefault(selection.getKey(), List.of())) {
                    YieldContract.FixedBatch fixed = (YieldContract.FixedBatch) ref.effect().yield();
                    long produced = RecoverySchema.checkedMultiply(
                            fixed.unitsPerBatch(), selection.getValue(), "fixed effect production");
                    long assigned = desiredByEffect.getOrDefault(ref.effect().effectId(), 0L);
                    if (assigned > produced) throw new IllegalArgumentException("effect over-assigned");
                    balances.add(new RecoverySupplyPlan.FixedEffectBalance(
                            ref.effect().effectId(), produced, assigned, produced - assigned));
                }
            }
            selectedLiveTargets.forEach((effectId, units) -> {
                YieldContract.BoundedLiveTarget live =
                        (YieldContract.BoundedLiveTarget) effectsById.get(effectId).effect().yield();
                liveTargets.add(new RecoverySupplyPlan.LiveTargetRequest(
                        effectId, units, live.maxAttempts(), live.maxWorldMutations()));
            });
            providerRequests.forEach((bindingId, units) -> {
                ResourceBinding binding = bindingById(bindingId);
                providers.add(new RecoverySupplyPlan.ProviderRequest(
                        bindingId, Objects.requireNonNull(providerId(binding.source())), units));
            });
            selectedPresenceChecks.forEach(bindingId ->
                    presenceChecks.add(new RecoverySupplyPlan.PresenceCheck(bindingId)));
            UUID supplyPlanId = RecoveryIds.semanticId("playerengine:recovery_supply_plan",
                    request.snapshot().semanticPlanHash(), Integer.toString(request.originalResumeTarget()),
                    Long.toString(request.supplyPlanRevision()), canonicalSelections());
            return new RecoverySupplyPlan(supplyPlanId, batches, assignments, balances,
                    liveTargets, providers, presenceChecks);
        }

        private RecoveryOverlay createOverlay(
                int frontier,
                List<RecoveryOverlay.Deficit> frozenDeficits,
                RecoverySupplyPlan supplyPlan
        ) {
            List<RecoveryOverlay.StepDisposition> dispositions = new ArrayList<>();
            for (int order = frontier; order < request.originalResumeTarget(); order++) {
                StepRecoveryContract step = Objects.requireNonNull(stepsByOrder.get(order));
                RecoveryOverlay.Disposition disposition;
                String reason;
                if (blockedSteps.contains(step.stepId())) {
                    disposition = RecoveryOverlay.Disposition.BLOCKED_NON_REPLAYABLE;
                    reason = failure.token();
                } else if (closureSteps.contains(step.stepId())) {
                    disposition = RecoveryOverlay.Disposition.REEXECUTE;
                    reason = "dependency_closure";
                } else {
                    disposition = RecoveryOverlay.Disposition.VERIFY_AND_SKIP;
                    reason = request.observation().verifiedPostconditionStepIds().contains(step.stepId())
                            ? "already_satisfied" : "unrelated_step";
                }
                dispositions.add(new RecoveryOverlay.StepDisposition(
                        step.stepId(), order, disposition, reason));
            }
            List<RecoveryOverlay.Action> actions = new ArrayList<>();
            for (RecoverySupplyPlan.ProviderRequest provider : supplyPlan.providerRequests()) {
                ResourceBinding binding = bindingById(provider.bindingId());
                DemandRef consumer = demandsById.get(binding.consumerDemandId());
                UUID actionId = RecoveryIds.semanticId("playerengine:recovery_action",
                        request.snapshot().operationId().toString(), Long.toString(request.supplyPlanRevision()),
                        "provider", provider.bindingId().toString());
                actions.add(new RecoveryOverlay.ReacquireAction(actionId,
                        request.snapshot().operationId(), request.snapshot().executionId(),
                        RecoveryIds.newAttemptId(), provider.bindingId(), provider.providerId(),
                        consumer.step().stepId(), consumer.step().order(), binding.compatibleSelector(),
                        provider.units(), request.snapshot().hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget()));
            }
            for (RecoverySupplyPlan.BatchSelection selection : supplyPlan.batches()) {
                List<EffectRef> group = effectsByGroup.get(selection.batchGroupId());
                StepRecoveryContract step = group.get(0).step();
                long outstanding = 0L;
                for (EffectRef ref : group) {
                    outstanding = RecoverySchema.checkedAdd(outstanding,
                            desiredByEffect.getOrDefault(ref.effect().effectId(), 0L),
                            "replay outstanding units");
                }
                UUID actionId = RecoveryIds.semanticId("playerengine:recovery_action",
                        request.snapshot().operationId().toString(), Long.toString(request.supplyPlanRevision()),
                        "batch", selection.batchGroupId().toString());
                actions.add(new RecoveryOverlay.ReplayAction(actionId,
                        request.snapshot().operationId(), request.snapshot().executionId(),
                        RecoveryIds.newAttemptId(), step.stepId(), step.order(), selection.batchGroupId(),
                        selection.batchCount(), outstanding, request.snapshot().hardDeadlineEpochMs(),
                        request.remainingActiveTickBudget()));
            }
            for (RecoverySupplyPlan.LiveTargetRequest live : supplyPlan.liveTargets()) {
                EffectRef effect = effectsById.get(live.effectId());
                UUID actionId = RecoveryIds.semanticId("playerengine:recovery_action",
                        request.snapshot().operationId().toString(), Long.toString(request.supplyPlanRevision()),
                        "live", live.effectId().toString());
                actions.add(new RecoveryOverlay.ReplayAction(actionId,
                        request.snapshot().operationId(), request.snapshot().executionId(),
                        RecoveryIds.newAttemptId(), effect.step().stepId(), effect.step().order(),
                        effect.effect().batchGroupId(), 1L, live.targetUnits(),
                        request.snapshot().hardDeadlineEpochMs(), request.remainingActiveTickBudget()));
            }
            UUID overlayId = RecoveryIds.semanticId("playerengine:recovery_overlay",
                    request.snapshot().operationId().toString(), request.snapshot().semanticPlanHash(),
                    Integer.toString(request.originalResumeTarget()),
                    Long.toString(request.supplyPlanRevision()));
            return new RecoveryOverlay(overlayId, request.snapshot().operationId(),
                    request.snapshot().executionId(), request.snapshot().semanticPlanHash(),
                    request.originalResumeTarget(), frontier, request.supplyPlanRevision(), supplyPlan,
                    dispositions, frozenDeficits, actions, 0, RecoveryOverlay.Phase.VALIDATING);
        }

        private List<RecoveryOverlay.Deficit> freezeDeficits() {
            List<RecoveryOverlay.Deficit> result = new ArrayList<>();
            for (DeficitAccumulator value : deficits.values()) result.add(value.freeze());
            result.sort(Comparator.comparing(deficit -> deficit.demandId().toString()));
            return List.copyOf(result);
        }

        private long postconditionBitmap() {
            long bitmap = 0L;
            for (String stepId : request.observation().verifiedPostconditionStepIds()) {
                StepRecoveryContract step = stepsById.get(stepId);
                if (step != null) bitmap |= (1L << step.order());
            }
            return bitmap;
        }

        private int compareBindings(ResourceBinding left, ResourceBinding right) {
            int rank = Integer.compare(bindingRank(left), bindingRank(right));
            if (rank != 0) return rank;
            if (left.source() instanceof SupplySource.StepOutput leftSource
                    && right.source() instanceof SupplySource.StepOutput rightSource) {
                int leftOrder = stepsById.get(leftSource.producerStepId()).order();
                int rightOrder = stepsById.get(rightSource.producerStepId()).order();
                int nearestFirst = Integer.compare(rightOrder, leftOrder);
                if (nearestFirst != 0) return nearestFirst;
            }
            return left.bindingId().toString().compareTo(right.bindingId().toString());
        }

        private int bindingRank(ResourceBinding binding) {
            if (binding.source() instanceof SupplySource.StepOutput source) {
                StepRecoveryContract producer = stepsById.get(source.producerStepId());
                return producer != null && producer.order() >= request.originalResumeTarget() ? 0 : 2;
            }
            if (providerId(binding.source()) != null) return 1;
            return 3;
        }

        private long bindingCapacity(ResourceBinding binding, ResourceEffect effect) {
            if (effect.yield() instanceof YieldContract.FixedBatch) {
                return Math.min(binding.maxAssignableUnits(), effect.maximumFixedUnits());
            }
            if (effect.yield() instanceof YieldContract.BoundedLiveTarget live) {
                return live.maxTargetUnits();
            }
            return 1L;
        }

        private ResourceBinding bindingById(UUID id) {
            for (ResourceBinding binding : request.snapshot().bindings()) {
                if (binding.bindingId().equals(id)) return binding;
            }
            throw new IllegalArgumentException("unknown binding");
        }

        private String canonicalSelections() {
            StringBuilder value = new StringBuilder();
            appendSelections(value, "b", selectedBatchCounts);
            appendSelections(value, "p", providerRequests);
            appendSelections(value, "l", selectedLiveTargets);
            return value.toString();
        }

        private void appendSelections(StringBuilder target, String prefix, Map<UUID, Long> values) {
            List<Map.Entry<UUID, Long>> ordered = new ArrayList<>(values.entrySet());
            ordered.sort(Comparator.comparing(entry -> entry.getKey().toString()));
            ordered.forEach(entry -> target.append(prefix).append(':').append(entry.getKey())
                    .append(':').append(entry.getValue()).append(';'));
        }

        private void fail(Reason reason) {
            if (failure == Reason.NONE) {
                failure = Objects.requireNonNull(reason, "reason");
                blockedSteps.addAll(closureSteps);
            }
        }

        private void merge(Map<UUID, Long> target, UUID key, long units, String field) {
            target.put(key, RecoverySchema.checkedAdd(target.getOrDefault(key, 0L), units, field));
        }
    }

    private record DemandRef(StepRecoveryContract step, ResourceClaim claim) {}
    private record EffectRef(StepRecoveryContract step, ResourceEffect effect) {}

    private static final class DeficitAccumulator {
        private final DemandRef demand;
        private long missing;
        private long pending;
        private long blocked;

        private DeficitAccumulator(DemandRef demand) { this.demand = demand; }

        private void addMissing(long units) {
            missing = RecoverySchema.checkedAdd(missing, units, "deficit units");
        }

        private void addPending(long units) {
            pending = RecoverySchema.checkedAdd(pending, units, "pending deficit units");
        }

        private void addBlocked(long units) {
            blocked = RecoverySchema.checkedAdd(blocked, units, "blocked deficit units");
        }

        private RecoveryOverlay.Deficit freeze() {
            RecoveryOverlay.DeficitStatus status;
            String reason;
            if (blocked > 0L) {
                status = RecoveryOverlay.DeficitStatus.BLOCKED;
                reason = "blocked";
            } else if (pending == missing) {
                status = RecoveryOverlay.DeficitStatus.PENDING_PRODUCTION;
                reason = "pending_production";
            } else {
                status = RecoveryOverlay.DeficitStatus.OUTSTANDING;
                reason = pending > 0L ? "mixed_recovery_pending" : "recovery_required";
            }
            return new RecoveryOverlay.Deficit(demand.claim().demandId(), demand.step().stepId(),
                    missing, status, reason);
        }
    }

    private static long divideRoundUp(long numerator, long denominator) {
        if (numerator == 0L) return 0L;
        return 1L + ((numerator - 1L) / denominator);
    }

    private static String providerId(SupplySource source) {
        if (source instanceof SupplySource.RecoveryProvider provider) return provider.providerId();
        if (source instanceof SupplySource.InitialStock initial) return initial.recoveryProviderId();
        return null;
    }

    private static Map<ResourceKey, Long> sortedLiveCounts(Map<ResourceKey, Long> values) {
        Objects.requireNonNull(values, "relevantLiveCounts");
        if (values.size() > RecoverySchema.MAX_CLAIMS) {
            throw new IllegalArgumentException("live count species out of bounds");
        }
        Map<ResourceKey, Long> result = new TreeMap<>();
        for (Map.Entry<ResourceKey, Long> entry : values.entrySet()) {
            result.put(Objects.requireNonNull(entry.getKey(), "live resource key"),
                    RecoverySchema.requireUnits(Objects.requireNonNull(entry.getValue(), "live units"), "live units"));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Set<String> sortedStepSet(Collection<String> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException(field + " count out of bounds");
        }
        ArrayList<String> ordered = new ArrayList<>();
        for (String value : values) ordered.add(RecoverySchema.requireStepId(value, field));
        ordered.sort(String::compareTo);
        if (ordered.stream().distinct().count() != ordered.size()) {
            throw new IllegalArgumentException(field + " contains duplicates");
        }
        return Collections.unmodifiableSet(new LinkedHashSet<>(ordered));
    }

    private static Set<UUID> sortedUuidSet(Collection<UUID> values, String field) {
        Objects.requireNonNull(values, field);
        if (values.size() > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException(field + " count out of bounds");
        }
        ArrayList<UUID> ordered = new ArrayList<>();
        for (UUID value : values) ordered.add(RecoveryIds.require(value, field));
        ordered.sort(Comparator.comparing(UUID::toString));
        return Collections.unmodifiableSet(new LinkedHashSet<>(ordered));
    }

    private static Map<UUID, RecoveryProgressFingerprint.WorldVerification> sortedWorldVerification(
            Map<UUID, RecoveryProgressFingerprint.WorldVerification> values
    ) {
        Objects.requireNonNull(values, "worldVerification");
        if (values.size() > RecoverySchema.MAX_RECOVERY_ACTIONS) {
            throw new IllegalArgumentException("world verification count out of bounds");
        }
        List<Map.Entry<UUID, RecoveryProgressFingerprint.WorldVerification>> ordered =
                new ArrayList<>(values.entrySet());
        ordered.sort(Comparator.comparing(entry -> entry.getKey().toString()));
        Map<UUID, RecoveryProgressFingerprint.WorldVerification> result = new LinkedHashMap<>();
        for (Map.Entry<UUID, RecoveryProgressFingerprint.WorldVerification> entry : ordered) {
            result.put(RecoveryIds.require(entry.getKey(), "world effect id"),
                    Objects.requireNonNull(entry.getValue(), "world verification"));
        }
        return Collections.unmodifiableMap(result);
    }
}
