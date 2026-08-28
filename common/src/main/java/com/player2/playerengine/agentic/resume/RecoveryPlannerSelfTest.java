package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Pure runAll coverage for deterministic closure, overlay safety, and loop bounds. */
public final class RecoveryPlannerSelfTest {

    private static final long DEADLINE = 1_000_000L;
    private static final long TICK_BUDGET = 20_000L;

    private RecoveryPlannerSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("RecoveryPlannerSelfTest: all checks passed");
    }

    public static void runAll() {
        transitiveClosureReplaysOnlyDependencies();
        unrelatedNonIdempotentStepVerifiesAndSkips();
        replayUsesOnlyMissingOutstandingQuantity();
        sharedMultiOutputBatchRunsOnceAndConservesByproducts();
        syntheticProviderAnchorsBeforeFirstConsumer();
        futureProducerRemainsPending();
        missingProviderFailsClosed();
        unsafeReplayAmbiguityCycleAndOverflowFailClosed();
        repeatedExternalLossTerminatesOnNoProgress();
        nestedInterruptionPreservesOriginalTargetAndIdentity();
        actionReturnsToValidationAndCompletes();
        retryBackoffExecutionAndDeadlineBoundsAreFrozen();
    }

    private static void transitiveClosureReplaysOnlyDependencies() {
        Scenario scenario = transitiveScenario();
        RecoveryPlanner.Result result = RecoveryPlanner.plan(scenario.request());
        assertEquals(RecoveryPlanner.Outcome.RECOVERY_PLANNED, result.outcome(), "transitive outcome");
        RecoveryOverlay overlay = result.overlay();
        assertEquals(0, overlay.rewindFrontier(), "earliest producer frontier");
        assertEquals(2, overlay.originalResumeTarget(), "immutable resume target");
        assertEquals(2, overlay.actions().size(), "A and B each replay once");
        assertEquals("A", ((RecoveryOverlay.ReplayAction) overlay.actions().get(0)).stepId(),
                "earliest producer executes first");
        assertEquals("B", ((RecoveryOverlay.ReplayAction) overlay.actions().get(1)).stepId(),
                "transitive consumer-producer executes second");
        assertTrue(overlay.dispositions().stream().allMatch(disposition ->
                        disposition.disposition() == RecoveryOverlay.Disposition.REEXECUTE),
                "only closure steps are authorized");
    }

    private static void unrelatedNonIdempotentStepVerifiesAndSkips() {
        ResourceKey finalItem = key("final_unrelated");
        UUID group = id("group", "unrelated");
        ResourceEffect output = effect("unrelated-output", group, finalItem, 1L, 1L);
        ResourceClaim claim = claim("unrelated-claim", finalItem, 1L);
        StepRecoveryContract producer = step("A", 0, ReplayClass.IDEMPOTENT, List.of(), List.of(output));
        StepRecoveryContract unrelated = step("U", 1, ReplayClass.NON_REPLAYABLE, List.of(), List.of());
        StepRecoveryContract consumer = step("C", 2, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        ResourceBinding binding = binding("unrelated-binding", producer, output, consumer, claim, 1L);
        DurableChainSnapshot snapshot = snapshot("unrelated", List.of(producer, unrelated, consumer), List.of(binding));
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 2, Map.of(), Set.of(), Set.of(),
                RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryOverlay.Disposition.REEXECUTE,
                result.overlay().dispositions().get(0).disposition(), "selected producer reexecutes");
        assertEquals(RecoveryOverlay.Disposition.VERIFY_AND_SKIP,
                result.overlay().dispositions().get(1).disposition(),
                "unrelated non-idempotent step never replays");
        assertEquals(1, result.overlay().actions().size(), "frontier does not authorize crossed steps");
    }

    private static void replayUsesOnlyMissingOutstandingQuantity() {
        ResourceKey item = key("partial");
        UUID group = id("group", "partial");
        ResourceEffect output = effect("partial-output", group, item, 1L, 5L);
        ResourceClaim claim = claim("partial-claim", item, 5L);
        StepRecoveryContract producer = step("P", 0, ReplayClass.IDEMPOTENT, List.of(), List.of(output));
        StepRecoveryContract consumer = step("C", 1, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        DurableChainSnapshot snapshot = snapshot("partial", List.of(producer, consumer),
                List.of(binding("partial-binding", producer, output, consumer, claim, 5L)));
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 1, Map.of(item, 2L),
                Set.of(), Set.of(), RecoveryProvider.Registry.empty()));
        RecoveryOverlay.ReplayAction action = (RecoveryOverlay.ReplayAction) result.overlay().actions().get(0);
        assertEquals(3L, action.outstandingUnits(), "only missing units are replayed");
        assertEquals(3L, action.batchCount(), "batch count derives from outstanding units");
        assertEquals(3L, result.overlay().deficits().get(0).units(), "deficit is seeded after live surplus");
    }

    private static void sharedMultiOutputBatchRunsOnceAndConservesByproducts() {
        ResourceKey x = key("batch_x");
        ResourceKey y = key("batch_y");
        ResourceKey byproduct = key("batch_z");
        UUID group = id("group", "multi");
        ResourceEffect xEffect = effect("multi-x", group, x, 2L, 2L);
        ResourceEffect yEffect = effect("multi-y", group, y, 1L, 2L);
        ResourceEffect zEffect = effect("multi-z", group, byproduct, 1L, 2L);
        ResourceClaim xOne = claim("multi-x-one", x, 1L);
        ResourceClaim xTwo = claim("multi-x-two", x, 1L);
        ResourceClaim yOne = claim("multi-y-one", y, 1L);
        StepRecoveryContract producer = step("P", 0, ReplayClass.IDEMPOTENT,
                List.of(), List.of(xEffect, yEffect, zEffect));
        StepRecoveryContract first = step("C1", 1, ReplayClass.IDEMPOTENT, List.of(xOne), List.of());
        StepRecoveryContract second = step("C2", 2, ReplayClass.IDEMPOTENT, List.of(xTwo, yOne), List.of());
        DurableChainSnapshot snapshot = snapshot("multi", List.of(producer, first, second), List.of(
                binding("multi-b1", producer, xEffect, first, xOne, 1L),
                binding("multi-b2", producer, xEffect, second, xTwo, 1L),
                binding("multi-b3", producer, yEffect, second, yOne, 1L)));
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 1, Map.of(), Set.of(), Set.of(),
                RecoveryProvider.Registry.empty()));
        RecoverySupplyPlan plan = result.overlay().supplyPlan();
        assertEquals(1, plan.batches().size(), "shared group selected once");
        assertEquals(1L, plan.batches().get(0).batchCount(), "one multi-output batch satisfies all claims");
        assertEquals(1, result.overlay().actions().size(), "one replay action for coupled outputs");
        RecoverySupplyPlan.FixedEffectBalance byproductBalance = plan.fixedBalances().stream()
                .filter(balance -> balance.effectId().equals(zEffect.effectId())).findFirst().orElseThrow();
        assertEquals(1L, byproductBalance.producedUnits(), "byproduct capacity produced with selected batch");
        assertEquals(0L, byproductBalance.assignedUnits(), "unused byproduct not double-assigned");
        assertEquals(1L, byproductBalance.surplusUnits(), "byproduct capacity is conserved");
    }

    private static void syntheticProviderAnchorsBeforeFirstConsumer() {
        ResourceKey item = key("external");
        ResourceClaim claim = claim("external-claim", item, 3L);
        StepRecoveryContract consumer = step("C", 0, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        ResourceBinding binding = providerBinding("external-binding", "test:external_provider", consumer, claim, 3L);
        DurableChainSnapshot snapshot = snapshot("external", List.of(consumer), List.of(binding));
        RecoveryProvider provider = provider("test:external_provider", 3L);
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 0, Map.of(), Set.of(), Set.of(),
                RecoveryProvider.Registry.of(List.of(provider))));
        assertEquals(RecoveryPlanner.Outcome.RECOVERY_PLANNED, result.outcome(), "provider recovery planned");
        assertEquals(0, result.overlay().rewindFrontier(), "provider-only recovery stays at current boundary");
        RecoveryOverlay.ReacquireAction action =
                (RecoveryOverlay.ReacquireAction) result.overlay().actions().get(0);
        assertEquals(0, action.consumerStepOrder(), "provider is anchored before first consumer");
        assertEquals(3L, action.outstandingUnits(), "provider receives exact deficit");
    }

    private static void futureProducerRemainsPending() {
        ResourceKey item = key("future");
        UUID group = id("group", "future");
        ResourceEffect output = effect("future-output", group, item, 1L, 1L);
        ResourceClaim claim = claim("future-claim", item, 1L);
        StepRecoveryContract producer = step("P", 0, ReplayClass.IDEMPOTENT, List.of(), List.of(output));
        StepRecoveryContract consumer = step("C", 1, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        DurableChainSnapshot snapshot = snapshot("future", List.of(producer, consumer),
                List.of(binding("future-binding", producer, output, consumer, claim, 1L)));
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 0, Map.of(), Set.of(), Set.of(),
                RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Outcome.PENDING_FORWARD_PRODUCTION, result.outcome(),
                "producer at resume target remains forward work");
        assertEquals(RecoveryOverlay.DeficitStatus.PENDING_PRODUCTION,
                result.overlay().deficits().get(0).status(), "explicit pending disposition");
        assertTrue(result.overlay().actions().isEmpty(), "future producer is not replayed prematurely");
    }

    private static void missingProviderFailsClosed() {
        ResourceKey item = key("missing_provider");
        ResourceClaim claim = claim("missing-provider-claim", item, 1L);
        StepRecoveryContract consumer = step("C", 0, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        DurableChainSnapshot snapshot = snapshot("missing-provider", List.of(consumer), List.of(
                providerBinding("missing-provider-binding", "test:not_registered", consumer, claim, 1L)));
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request(snapshot, 0, Map.of(), Set.of(), Set.of(),
                RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Outcome.BLOCKED, result.outcome(), "missing provider is terminal/manual");
        assertEquals(RecoveryPlanner.Reason.MISSING_PROVIDER, result.reason(), "typed provider failure");
    }

    private static void unsafeReplayAmbiguityCycleAndOverflowFailClosed() {
        ResourceKey item = key("unsafe");
        UUID group = id("group", "unsafe");
        ResourceEffect output = effect("unsafe-output", group, item, 1L, 1L);
        ResourceClaim claim = claim("unsafe-claim", item, 1L);
        StepRecoveryContract unsafe = step("P", 0, ReplayClass.NON_REPLAYABLE, List.of(), List.of(output));
        StepRecoveryContract consumer = step("C", 1, ReplayClass.IDEMPOTENT, List.of(claim), List.of());
        DurableChainSnapshot unsafeSnapshot = snapshot("unsafe", List.of(unsafe, consumer),
                List.of(binding("unsafe-binding", unsafe, output, consumer, claim, 1L)));
        RecoveryPlanner.Result unsafeResult = RecoveryPlanner.plan(request(
                unsafeSnapshot, 1, Map.of(), Set.of(), Set.of(), RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Reason.UNSAFE_REPLAY, unsafeResult.reason(), "unsafe replay fails closed");
        assertEquals(RecoveryOverlay.Disposition.BLOCKED_NON_REPLAYABLE,
                unsafeResult.overlay().dispositions().get(0).disposition(), "unsafe producer is persisted blocked");

        StepRecoveryContract guarded = step("P", 0, ReplayClass.RECEIPT_GUARDED, List.of(), List.of(output));
        DurableChainSnapshot guardedSnapshot = snapshot("guarded", List.of(guarded, consumer),
                List.of(binding("guarded-binding", guarded, output, consumer, claim, 1L)));
        RecoveryPlanner.Result uncertified = RecoveryPlanner.plan(request(
                guardedSnapshot, 1, Map.of(), Set.of(), Set.of(), RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Reason.UNSAFE_REPLAY, uncertified.reason(),
                "receipt-guarded replay requires a live certificate");
        RecoveryPlanner.Result certified = RecoveryPlanner.plan(request(
                guardedSnapshot, 1, Map.of(), Set.of("P"), Set.of(), RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Outcome.RECOVERY_PLANNED, certified.outcome(),
                "receipt-guarded replay proceeds only when certified");

        StepRecoveryContract safe = step("P", 0, ReplayClass.IDEMPOTENT, List.of(), List.of(output));
        DurableChainSnapshot ambiguousSnapshot = snapshot("ambiguous", List.of(safe, consumer),
                List.of(binding("ambiguous-binding", safe, output, consumer, claim, 1L)));
        RecoveryPlanner.Result ambiguous = RecoveryPlanner.plan(request(
                ambiguousSnapshot, 1, Map.of(), Set.of(), Set.of(output.effectId()),
                RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Reason.AMBIGUOUS_EFFECT, ambiguous.reason(),
                "ambiguous effect is terminal");

        ResourceClaim selfClaim = claim("cycle-claim", item, 1L);
        ResourceEffect selfOutput = effect("cycle-output", id("group", "cycle"), item, 1L, 1L);
        StepRecoveryContract self = step("SELF", 0, ReplayClass.IDEMPOTENT,
                List.of(selfClaim), List.of(selfOutput));
        DurableChainSnapshot cycleSnapshot = snapshot("cycle", List.of(self),
                List.of(binding("cycle-binding", self, selfOutput, self, selfClaim, 1L)));
        RecoveryPlanner.Result cycle = RecoveryPlanner.plan(request(
                cycleSnapshot, 0, Map.of(), Set.of(), Set.of(), RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Reason.DEPENDENCY_CYCLE, cycle.reason(), "cycle fails closed");

        ResourceKey raw = key("overflow_raw");
        ResourceKey made = key("overflow_made");
        ResourceClaim hugeInput = claim("overflow-input", raw, RecoverySchema.MAX_RESOURCE_UNITS);
        ResourceEffect smallOutput = effect("overflow-output", id("group", "overflow"), made, 1L, 64L);
        ResourceClaim sixtyFour = claim("overflow-consumer", made, 64L);
        StepRecoveryContract overflowProducer = step("P", 0, ReplayClass.IDEMPOTENT,
                List.of(hugeInput), List.of(smallOutput));
        StepRecoveryContract overflowConsumer = step("C", 1, ReplayClass.IDEMPOTENT,
                List.of(sixtyFour), List.of());
        DurableChainSnapshot overflowSnapshot = snapshot("overflow", List.of(overflowProducer, overflowConsumer),
                List.of(binding("overflow-binding", overflowProducer, smallOutput,
                        overflowConsumer, sixtyFour, 64L)));
        RecoveryPlanner.Result overflow = RecoveryPlanner.plan(request(
                overflowSnapshot, 1, Map.of(), Set.of(), Set.of(), RecoveryProvider.Registry.empty()));
        assertEquals(RecoveryPlanner.Reason.ARITHMETIC_OVERFLOW, overflow.reason(),
                "bounded multiplication overflow fails closed");
    }

    private static void repeatedExternalLossTerminatesOnNoProgress() {
        Scenario scenario = transitiveScenario();
        RecoveryPlannerSimulator.SimulationState state = RecoveryPlannerSimulator.start(scenario.request(), 100L);
        RecoveryPlannerSimulator.Transition lost = RecoveryPlannerSimulator.executeNext(
                state, 101L, 1L, RecoveryPlannerSimulator.FaultModel.loseOutput());
        assertEquals(RecoveryRetryBudget.Status.NO_PROGRESS_REPEAT, lost.status(),
                "second identical semantic fingerprint terminates");
        assertEquals(2, lost.next().budget().recentFingerprints().size(),
                "no-progress pair is retained for diagnosis");
    }

    private static void nestedInterruptionPreservesOriginalTargetAndIdentity() {
        Scenario scenario = transitiveScenario();
        RecoveryPlannerSimulator.SimulationState state = RecoveryPlannerSimulator.start(scenario.request(), 100L);
        RecoveryOverlay original = state.plan().overlay();
        RecoveryPlannerSimulator.SimulationState once = RecoveryPlannerSimulator.interrupt(state);
        RecoveryPlannerSimulator.SimulationState twice = RecoveryPlannerSimulator.interrupt(once);
        RecoveryPlannerSimulator.SimulationState resumed = RecoveryPlannerSimulator.resumeSameTicket(twice);
        RecoveryOverlay overlay = resumed.plan().overlay();
        assertEquals(original.overlayId(), overlay.overlayId(), "interruption reuses the same overlay");
        assertEquals(original.operationId(), overlay.operationId(), "operation identity remains stable");
        assertEquals(original.executionId(), overlay.executionId(), "execution identity remains stable");
        assertEquals(original.originalResumeTarget(), overlay.originalResumeTarget(),
                "nested interruption cannot retarget recovery");
        assertEquals(original.supplyPlanRevision(), overlay.supplyPlanRevision(),
                "interruption snapshots the same supply-plan revision");
        assertEquals(original.actionCursor(), overlay.actionCursor(), "recovery cursor is preserved");
        assertEquals(RecoveryOverlay.Phase.VALIDATING, overlay.phase(), "same ticket resumes through validation");
    }

    private static void actionReturnsToValidationAndCompletes() {
        Scenario scenario = transitiveScenario();
        RecoveryPlannerSimulator.SimulationState state = RecoveryPlannerSimulator.start(scenario.request(), 100L);
        RecoveryPlannerSimulator.Transition first = RecoveryPlannerSimulator.executeNext(
                state, 101L, 1L, RecoveryPlannerSimulator.FaultModel.none());
        assertEquals(RecoveryOverlay.Phase.VALIDATING, first.completedOverlay().phase(),
                "caller returns to validation after first action");
        RecoveryPlannerSimulator.Transition second = RecoveryPlannerSimulator.executeNext(
                first.next(), 102L, 1L, RecoveryPlannerSimulator.FaultModel.none());
        assertEquals(RecoveryOverlay.Phase.VALIDATING, second.completedOverlay().phase(),
                "caller returns to validation after second action");
        assertEquals(RecoveryPlanner.Outcome.SATISFIED, second.next().plan().outcome(),
                "revalidation restores the original cursor rather than nesting recovery");
    }

    private static void retryBackoffExecutionAndDeadlineBoundsAreFrozen() {
        Scenario scenario = transitiveScenario();
        RecoveryRetryBudget budget = RecoveryRetryBudget.initial(scenario.request().snapshot());
        assertEquals(20L, RecoveryRetryBudget.backoffForAttempt(1), "first backoff");
        assertEquals(40L, RecoveryRetryBudget.backoffForAttempt(2), "second backoff");
        assertEquals(80L, RecoveryRetryBudget.backoffForAttempt(3), "third backoff");
        assertEquals(160L, RecoveryRetryBudget.backoffForAttempt(4), "fourth backoff");
        assertEquals(200L, RecoveryRetryBudget.backoffForAttempt(5), "backoff cap");
        assertEquals(14, budget.executionLimit(), "2 * planStepCount + 8 execution cap");
        assertEquals(64, RecoveryRetryBudget.executionLimitFor(64), "absolute execution cap");

        RecoveryRetryBudget.Update round1 = budget.beginRound(100L);
        RecoveryRetryBudget.Update round2 = round1.budget().beginRound(100L);
        RecoveryRetryBudget.Update round3 = round2.budget().beginRound(100L);
        RecoveryRetryBudget.Update round4 = round3.budget().beginRound(100L);
        assertEquals(RecoveryRetryBudget.Status.ROUND_LIMIT, round4.status(), "three recovery rounds maximum");

        RecoveryRetryBudget.AttemptKey key = new RecoveryRetryBudget.AttemptKey("A", "replaying", "lost_output");
        RecoveryRetryBudget.Update attempt1 = budget.beginExecution(key, 100L, 1L);
        RecoveryRetryBudget.Update attempt2 = attempt1.budget().beginExecution(key, 100L, 1L);
        RecoveryRetryBudget.Update attempt3 = attempt2.budget().beginExecution(key, 100L, 1L);
        RecoveryRetryBudget.Update attempt4 = attempt3.budget().beginExecution(key, 100L, 1L);
        assertEquals(RecoveryRetryBudget.Status.ATTEMPT_LIMIT, attempt4.status(),
                "three attempts per step/phase/reason maximum");
        assertEquals(DEADLINE, attempt3.budget().originalHardDeadlineEpochMs(), "deadline never increases");
        assertEquals(TICK_BUDGET - 3L, attempt3.budget().remainingActiveTickBudget(),
                "active ticks only decrease");

        RecoveryRetryBudget.Update expired = budget.beginExecution(key, DEADLINE, 0L);
        assertEquals(RecoveryRetryBudget.Status.DEADLINE_EXHAUSTED, expired.status(),
                "deadline exhaustion forbids mutation");
        RecoveryPlannerSimulator.SimulationState expiredStart =
                RecoveryPlannerSimulator.start(scenario.request(), DEADLINE);
        assertEquals(RecoveryRetryBudget.Status.DEADLINE_EXHAUSTED, expiredStart.terminalStatus(),
                "deadline exhaustion terminates before recovery execution");
    }

    private static Scenario transitiveScenario() {
        ResourceKey raw = key("raw");
        ResourceKey middle = key("middle");
        ResourceKey finished = key("finished");
        ResourceClaim rawClaim = claim("a-raw", raw, 1L);
        ResourceEffect middleEffect = effect("a-middle", id("group", "a"), middle, 1L, 1L);
        ResourceClaim middleClaim = claim("b-middle", middle, 1L);
        ResourceEffect finishedEffect = effect("b-finished", id("group", "b"), finished, 1L, 1L);
        ResourceClaim finishedClaim = claim("c-finished", finished, 1L);
        StepRecoveryContract a = step("A", 0, ReplayClass.IDEMPOTENT,
                List.of(rawClaim), List.of(middleEffect));
        StepRecoveryContract b = step("B", 1, ReplayClass.IDEMPOTENT,
                List.of(middleClaim), List.of(finishedEffect));
        StepRecoveryContract c = step("C", 2, ReplayClass.IDEMPOTENT,
                List.of(finishedClaim), List.of());
        DurableChainSnapshot snapshot = snapshot("transitive", List.of(a, b, c), List.of(
                binding("a-to-b", a, middleEffect, b, middleClaim, 1L),
                binding("b-to-c", b, finishedEffect, c, finishedClaim, 1L)));
        return new Scenario(request(snapshot, 2, Map.of(raw, 1L), Set.of(), Set.of(),
                RecoveryProvider.Registry.empty()));
    }

    private static RecoveryPlanner.PlanningRequest request(
            DurableChainSnapshot snapshot,
            int target,
            Map<ResourceKey, Long> live,
            Set<String> replayCertified,
            Set<UUID> ambiguousEffects,
            RecoveryProvider.Registry providers
    ) {
        RecoveryPlanner.LiveObservation observation = new RecoveryPlanner.LiveObservation(
                live, Set.of(), replayCertified, ambiguousEffects, Map.of());
        return new RecoveryPlanner.PlanningRequest(snapshot, target, 1L,
                snapshot.originalActiveTickBudget(), 0, observation, providers);
    }

    private static DurableChainSnapshot snapshot(
            String token,
            List<StepRecoveryContract> steps,
            List<ResourceBinding> bindings
    ) {
        return DurableChainSnapshot.create(id("operation", token), id("execution", token),
                id("completion", token), steps, bindings, DEADLINE, TICK_BUDGET);
    }

    private static StepRecoveryContract step(
            String stepId,
            int order,
            ReplayClass replayClass,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs
    ) {
        return new StepRecoveryContract(stepId, order, "test_step", 1, Map.of(), inputs, outputs,
                List.of(), replayClass, RetryContract.none(), "test:checkpoint", "test:reconciler");
    }

    private static ResourceClaim claim(String token, ResourceKey key, long units) {
        return new ResourceClaim(id("demand", token), new ResourceSelector.Exact(key), units,
                ResourceClaim.ClaimKind.CONSUMPTIVE,
                new CustodyContract("test:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                        CustodyContract.Ownership.CONSUMED, false));
    }

    private static ResourceEffect effect(
            String token,
            UUID group,
            ResourceKey key,
            long unitsPerBatch,
            long maxExecutions
    ) {
        return new ResourceEffect(id("effect", token), group, new ResourceSelector.Exact(key),
                new YieldContract.FixedBatch(unitsPerBatch), maxExecutions, "test:live_verifier");
    }

    private static ResourceBinding binding(
            String token,
            StepRecoveryContract producer,
            ResourceEffect effect,
            StepRecoveryContract consumer,
            ResourceClaim claim,
            long capacity
    ) {
        return new ResourceBinding(id("binding", token),
                new SupplySource.StepOutput(producer.stepId(), effect.effectId()), consumer.stepId(),
                claim.demandId(), claim.selector(), capacity, ResourceBinding.BindingKind.FIXED_CAPACITY);
    }

    private static ResourceBinding providerBinding(
            String token,
            String providerId,
            StepRecoveryContract consumer,
            ResourceClaim claim,
            long capacity
    ) {
        return new ResourceBinding(id("binding", token), new SupplySource.RecoveryProvider(providerId),
                consumer.stepId(), claim.demandId(), claim.selector(), capacity,
                ResourceBinding.BindingKind.INITIAL_OR_EXTERNAL);
    }

    private static RecoveryProvider provider(String providerId, long capacity) {
        return new RecoveryProvider() {
            @Override public String providerId() { return providerId; }
            @Override public long planningCapacity(ResourceSelector selector) { return capacity; }
            @Override public RecoveryOverlay.ActionOutcome reacquire(Request request) {
                return new RecoveryOverlay.ReplayVerifiedRemainder(request.outstandingUnits(), 0L);
            }
        };
    }

    private static ResourceKey key(String path) {
        return ResourceKey.simple("minecraft:item", "test:" + path);
    }

    private static UUID id(String domain, String token) {
        return RecoveryIds.semanticId("test:" + domain, token);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
        }
    }

    private record Scenario(RecoveryPlanner.PlanningRequest request) {}
}
