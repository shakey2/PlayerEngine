package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Seeded generated legal/adversarial sequences for the durable-recovery safety invariants. */
public final class RecoveryPropertySequenceSelfTest {
    public static final long SEED = 0x5EED_1711_1721_2026L;
    public static final int CASES = 512;
    public static final int EVENTS_PER_CASE = 96;

    private static final long BASE_EPOCH_MS = 2_000_000L;
    private static final long ORIGINAL_ACTIVE_TICKS = 2_000L;
    private static final CustodyContract CONSUMED = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED, false);
    private static final CustodyIdentity INVENTORY = CustodyIdentity.of(CONSUMED, "owner_inventory");
    private static final List<ResourceKey> SPECIES = List.of(
            ResourceKey.simple("minecraft:item", "minecraft:oak_log"),
            ResourceKey.simple("minecraft:item", "minecraft:spruce_log"),
            ResourceKey.simple("minecraft:item", "minecraft:birch_log"));

    private RecoveryPropertySequenceSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("RecoveryPropertySequenceSelfTest: seed="
                + Long.toUnsignedString(SEED) + " cases=" + CASES
                + " events=" + (CASES * EVENTS_PER_CASE));
    }

    public static void runAll() {
        SplittableRandom source = new SplittableRandom(SEED);
        for (int caseIndex = 0; caseIndex < CASES; caseIndex++) {
            Trace trace = new Trace(caseIndex);
            try {
                SplittableRandom random = source.split();
                generatedAllocationConservation(trace, random.split());
                generatedRecoveryClosure(trace, random.split(), false);
                generatedRecoveryClosure(trace, random.split(), true);
                generatedAuthoritySequence(trace, random.split());
            } catch (AssertionError failure) {
                throw failure;
            } catch (RuntimeException failure) {
                throw trace.failure("unexpected runtime rejection", failure);
            }
        }
    }

    private static void generatedAllocationConservation(Trace trace, SplittableRandom random) {
        trace.event = -1;
        int claimCount = 1 + random.nextInt(8);
        List<DesiredClaim> claims = new ArrayList<>();
        Map<UUID, Long> required = new HashMap<>();
        for (int index = 0; index < claimCount; index++) {
            int first = random.nextInt(SPECIES.size());
            ResourceSelector selector;
            if (random.nextBoolean()) {
                selector = new ResourceSelector.Exact(SPECIES.get(first));
            } else {
                int second = (first + 1 + random.nextInt(SPECIES.size() - 1)) % SPECIES.size();
                selector = new ResourceSelector.Finite(List.of(SPECIES.get(first), SPECIES.get(second)));
            }
            long units = 1L + random.nextInt(5);
            UUID claimId = id("claim", trace.caseIndex + "_" + index);
            UUID bindingId = id("binding", trace.caseIndex + "_" + index);
            ResourceClaim claim = new ResourceClaim(
                    claimId, selector, units, ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
            claims.add(new DesiredClaim(
                    claim, "consumer_" + index, index, random.nextBoolean(), DesiredClaim.Mode.CONSUME,
                    DesiredClaim.DurableLifecycle.DUE, DesiredClaim.ProductionState.EXPECTED_LIVE,
                    INVENTORY, new DesiredClaim.Lifetime(index, index), selector.species(),
                    List.of(bindingId), 0L));
            required.put(claimId, units);
        }

        Map<ResourceKey, Long> live = new HashMap<>();
        List<LiveClaimObservation.ObservedStock> stock = new ArrayList<>();
        for (ResourceKey resource : SPECIES) {
            long units = random.nextInt(9);
            live.put(resource, units);
            if (units > 0L) {
                stock.add(new LiveClaimObservation.ObservedStock(
                        INVENTORY, resource, units, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED));
            }
        }
        ClaimAllocator allocator = new ClaimAllocator();
        ReconciliationReport report = allocator.reconcile(claims, observation(1L, stock));
        Map<UUID, Long> allocatedByClaim = new HashMap<>();
        Map<ResourceKey, Long> allocatedByResource = new HashMap<>();
        for (ClaimAllocation allocation : report.allocations()) {
            allocatedByClaim.put(allocation.claimId(), allocation.allocatedUnits());
            for (ClaimAllocation.ResourceAmount amount : allocation.resources()) {
                allocatedByResource.merge(amount.resource(), amount.units(), Math::addExact);
            }
        }
        Map<UUID, ClaimDeficit> deficits = new HashMap<>();
        for (ClaimDeficit deficit : report.deficits()) deficits.put(deficit.claimId(), deficit);

        for (ResourceKey resource : SPECIES) {
            trace.check(allocatedByResource.getOrDefault(resource, 0L) <= live.get(resource),
                    "allocated consumptive units exceeded live units or one unit was double charged");
        }
        for (DesiredClaim claim : claims) {
            long allocated = allocatedByClaim.getOrDefault(claim.claimId(), 0L);
            long missing = Optional.ofNullable(deficits.get(claim.claimId()))
                    .map(ClaimDeficit::missingUnits).orElse(0L);
            trace.check(allocated <= required.get(claim.claimId()),
                    "claim allocation exceeded its desired count");
            trace.check(Math.addExact(allocated, missing) == required.get(claim.claimId()),
                    "allocation plus explicit deficit did not conserve desired units");
        }

        ReconciliationReport disappeared = allocator.reconcile(claims, observation(2L, List.of()));
        Map<UUID, ClaimDeficit> disappearedDeficits = new HashMap<>();
        for (ClaimDeficit deficit : disappeared.deficits()) disappearedDeficits.put(deficit.claimId(), deficit);
        for (DesiredClaim claim : claims) {
            ClaimDeficit deficit = disappearedDeficits.get(claim.claimId());
            trace.check(deficit != null && deficit.missingUnits() == required.get(claim.claimId()),
                    "disappeared desired claim did not remain an explicit deficit");
            trace.check(deficit.sourceBindingIds().equals(claim.sourceBindingIds()),
                    "explicit deficit lost consumer/source lineage");
        }
    }

    private static void generatedRecoveryClosure(
            Trace trace,
            SplittableRandom random,
            boolean adversarialUnsafeProducer
    ) {
        trace.event = adversarialUnsafeProducer ? -3 : -2;
        int producerCount = 2 + random.nextInt(4);
        long units = 1L + random.nextInt(4);
        List<ResourceKey> resources = new ArrayList<>();
        for (int index = 0; index <= producerCount; index++) {
            resources.add(ResourceKey.simple("minecraft:item",
                    "examplemod:property_" + trace.caseIndex + "_" + index));
        }

        int unsafeProducer = adversarialUnsafeProducer ? random.nextInt(producerCount) : -1;
        List<StepRecoveryContract> producers = new ArrayList<>();
        List<ResourceClaim> producerInputs = new ArrayList<>();
        List<ResourceEffect> producerOutputs = new ArrayList<>();
        for (int index = 0; index < producerCount; index++) {
            int order = index == 0 ? 0 : index + 1; // order 1 is the unrelated non-replayable step.
            ResourceClaim input = claim(trace, "producer_input_" + index, resources.get(index), 1L);
            ResourceEffect output = effect(trace, "producer_output_" + index,
                    resources.get(index + 1), units);
            producerInputs.add(input);
            producerOutputs.add(output);
            producers.add(step("P" + index, order,
                    index == unsafeProducer ? ReplayClass.NON_REPLAYABLE : ReplayClass.IDEMPOTENT,
                    List.of(input), List.of(output)));
        }
        StepRecoveryContract unrelated = step(
                "U", 1, ReplayClass.NON_REPLAYABLE, List.of(), List.of());
        int consumerOrder = producerCount + 1;
        ResourceClaim finalClaim = claim(trace, "final_input", resources.get(producerCount), units);
        StepRecoveryContract consumer = step(
                "C", consumerOrder, ReplayClass.IDEMPOTENT, List.of(finalClaim), List.of());

        List<StepRecoveryContract> ordered = new ArrayList<>();
        ordered.add(producers.get(0));
        ordered.add(unrelated);
        ordered.addAll(producers.subList(1, producers.size()));
        ordered.add(consumer);
        List<ResourceBinding> bindings = new ArrayList<>();
        for (int index = 1; index < producerCount; index++) {
            bindings.add(binding(trace, "chain_" + index,
                    producers.get(index - 1), producerOutputs.get(index - 1),
                    producers.get(index), producerInputs.get(index), units));
        }
        bindings.add(binding(trace, "final", producers.get(producerCount - 1),
                producerOutputs.get(producerCount - 1), consumer, finalClaim, units));

        DurableChainSnapshot snapshot = DurableChainSnapshot.create(
                id("operation", trace.caseIndex + "_" + adversarialUnsafeProducer),
                id("execution", trace.caseIndex + "_" + adversarialUnsafeProducer),
                id("completion", trace.caseIndex + "_" + adversarialUnsafeProducer),
                ordered, bindings, BASE_EPOCH_MS + 100_000L, ORIGINAL_ACTIVE_TICKS);
        RecoveryPlanner.PlanningRequest request = new RecoveryPlanner.PlanningRequest(
                snapshot, consumerOrder, trace.caseIndex, ORIGINAL_ACTIVE_TICKS, 0,
                new RecoveryPlanner.LiveObservation(
                        Map.of(resources.get(0), units), Set.of(), Set.of(), Set.of(), Map.of()),
                RecoveryProvider.Registry.empty());
        RecoveryPlanner.Result result = RecoveryPlanner.plan(request);

        if (adversarialUnsafeProducer) {
            trace.check(result.outcome() == RecoveryPlanner.Outcome.BLOCKED
                            && result.reason() == RecoveryPlanner.Reason.UNSAFE_REPLAY,
                    "selected non-replayable producer did not fail closed");
            long unsafeExecutions = result.overlay().actions().stream()
                    .filter(RecoveryOverlay.ReplayAction.class::isInstance)
                    .map(RecoveryOverlay.ReplayAction.class::cast)
                    .filter(action -> action.stepId().equals("P" + unsafeProducer)).count();
            trace.check(unsafeExecutions == 0L,
                    "non-replayable producer was authorized more than zero times");
            return;
        }

        trace.check(result.outcome() == RecoveryPlanner.Outcome.RECOVERY_PLANNED,
                "legal transitive closure did not produce a recovery plan: "
                        + result.outcome() + "/" + result.reason());
        RecoveryOverlay overlay = result.overlay();
        trace.check(overlay.rewindFrontier() == 0,
                "rewind frontier was not the earliest stable boundary of the transitive closure");
        trace.check(overlay.originalResumeTarget() == consumerOrder,
                "recovery changed the original resume target");
        trace.check(overlay.actions().size() == producerCount,
                "closure did not select every and only required producer once");
        Map<String, RecoveryOverlay.Disposition> dispositions = new HashMap<>();
        for (RecoveryOverlay.StepDisposition disposition : overlay.dispositions()) {
            dispositions.put(disposition.stepId(), disposition.disposition());
        }
        trace.check(dispositions.get("U") == RecoveryOverlay.Disposition.VERIFY_AND_SKIP,
                "unrelated non-replayable step was not verify-and-skip");
        trace.check(overlay.actions().stream().noneMatch(action ->
                        action instanceof RecoveryOverlay.ReplayAction replay && replay.stepId().equals("U")),
                "unrelated non-replayable step executed during recovery");
        for (RecoveryOverlay.Action action : overlay.actions()) {
            trace.check(action instanceof RecoveryOverlay.ReplayAction,
                    "recovery action was not a bounded replay action");
            RecoveryOverlay.ReplayAction replay = (RecoveryOverlay.ReplayAction) action;
            trace.check(dispositions.get(replay.stepId()) == RecoveryOverlay.Disposition.REEXECUTE,
                    "recovery executed an action without REEXECUTE disposition");
            long count = overlay.actions().stream()
                    .filter(candidate -> candidate instanceof RecoveryOverlay.ReplayAction other
                            && other.stepId().equals(replay.stepId())).count();
            trace.check(count == 1L, "producer replayed more than once in one recovery closure");
        }
    }

    private static void generatedAuthoritySequence(Trace trace, SplittableRandom random) {
        UUID operationId = id("authority_operation", Integer.toString(trace.caseIndex));
        UUID executionId = id("authority_execution", Integer.toString(trace.caseIndex));
        UUID completionKey = id("completion_owner", Integer.toString(trace.caseIndex));
        OperationExecutionRegistry executions = new OperationExecutionRegistry(RecoveryFaultInjector.NONE);
        CompletionOwnerRegistry completions = new CompletionOwnerRegistry(RecoveryFaultInjector.NONE);
        AtomicInteger callbackCalls = new AtomicInteger();
        completions.registerInactive(completionKey, ignored -> {
            callbackCalls.incrementAndGet();
            if ((trace.caseIndex & 31) == 0) throw new IllegalStateException("seeded callback failure");
        });
        OperationMutationGate gate = new OperationMutationGate(operationId);
        OperationMutationGate.GateToken gateToken = gate.close();
        OperationMutationGate.OpenPermit openPermit = null;
        long deadline = BASE_EPOCH_MS + (EVENTS_PER_CASE / 2L);
        RecoveryRetryBudget budget = new RecoveryRetryBudget(
                deadline, ORIGINAL_ACTIVE_TICKS, ORIGINAL_ACTIVE_TICKS,
                8, 0, 0, Map.of(), List.of());
        ChainTicketState state = ChainTicketState.PLAN_ACCEPTING;
        ChainTicketState frozenTerminal = null;
        ChainTicket.TerminalOutcome frozenTerminalResult = null;

        for (int event = 0; event < EVENTS_PER_CASE; event++) {
            trace.event = event;
            long now = BASE_EPOCH_MS + event;
            if ((now >= deadline || state.isTerminal()) && !gate.isClosed()) {
                gateToken = gate.close();
                openPermit = null;
            }
            switch (random.nextInt(7)) {
                case 0 -> {
                    UUID attempt = nextId(random);
                    OperationExecutionRegistry.AcquireResult acquired =
                            executions.acquire(operationId, executionId, attempt);
                    Optional<OperationExecutionRegistry.LiveOwner> owner = executions.owner(operationId);
                    trace.check(owner.isPresent(), "acquire left operation without a live owner");
                    if (acquired.status() == OperationExecutionRegistry.AcquireStatus.ALREADY_OWNED) {
                        trace.check(!owner.get().attemptId().equals(attempt),
                                "duplicate acquire replaced the authoritative attempt");
                    }
                }
                case 1 -> {
                    Optional<OperationExecutionRegistry.LiveOwner> owner = executions.owner(operationId);
                    if (owner.isPresent()) {
                        if (!gate.isClosed()) {
                            gateToken = gate.close();
                            openPermit = null;
                        }
                        boolean exact = random.nextBoolean();
                        OperationExecutionRegistry.ReleaseResult result = executions.release(
                                operationId,
                                exact ? owner.get().ownerToken() : nextId(random),
                                exact ? owner.get().attemptId() : nextId(random));
                        trace.check(exact == (result == OperationExecutionRegistry.ReleaseResult.RELEASED),
                                "live-owner release accepted a stale tuple or rejected the exact tuple");
                    }
                }
                case 2 -> exerciseCompletionOwner(trace, random, completions, completionKey, callbackCalls, now);
                case 3 -> {
                    gateToken = gate.close();
                    openPermit = null;
                    Optional<OperationExecutionRegistry.LiveOwner> owner = executions.owner(operationId);
                    if (owner.isPresent() && now < deadline && !state.isTerminal() && random.nextBoolean()) {
                        UUID leaseOwner = nextId(random);
                        UUID leaseNonce = nextId(random);
                        openPermit = new OperationMutationGate.OpenPermit(
                                operationId, ChainTicketState.RUNNING, 1L, leaseOwner, leaseNonce,
                                owner.get().ownerToken(), owner.get().attemptId(), true);
                        trace.check(gate.tryOpen(gateToken, openPermit, RecoveryFaultInjector.NONE),
                                "valid durable/live mutation authority tuple did not open");
                        trace.check(gate.authorizes(leaseNonce, owner.get().ownerToken(), owner.get().attemptId()),
                                "open gate did not authorize its exact lease/owner/attempt tuple");
                        trace.check(!gate.authorizes(nextId(random), owner.get().ownerToken(), owner.get().attemptId())
                                        && !gate.authorizes(leaseNonce, nextId(random), owner.get().attemptId())
                                        && !gate.authorizes(leaseNonce, owner.get().ownerToken(), nextId(random)),
                                "open gate authorized a stale mutation tuple");
                    } else {
                        OperationMutationGate.OpenPermit invalid = new OperationMutationGate.OpenPermit(
                                operationId, ChainTicketState.ORPHANED, 0L, nextId(random), nextId(random),
                                nextId(random), nextId(random), false);
                        trace.check(!gate.tryOpen(gateToken, invalid, RecoveryFaultInjector.NONE)
                                        && gate.isClosed(),
                                "adversarial mutation authority tuple opened the gate");
                    }
                }
                case 4 -> {
                    long previousRemaining = budget.remainingActiveTickBudget();
                    RecoveryRetryBudget.Update update = switch (random.nextInt(3)) {
                        case 0 -> budget.spendActiveTicks(now, random.nextLong(0L, 8L));
                        case 1 -> budget.beginRound(now);
                        default -> budget.beginExecution(
                                new RecoveryRetryBudget.AttemptKey(
                                        "step_" + random.nextInt(4), "replay", "seeded"),
                                now, random.nextLong(0L, 5L));
                    };
                    budget = update.budget();
                    trace.check(budget.originalHardDeadlineEpochMs() == deadline,
                            "absolute budget deadline increased or changed");
                    trace.check(budget.originalActiveTickBudget() == ORIGINAL_ACTIVE_TICKS,
                            "original active-tick budget increased or changed");
                    trace.check(budget.remainingActiveTickBudget() <= previousRemaining,
                            "remaining active-tick budget increased");
                }
                case 5 -> {
                    ChainTicketState target = ChainTicketState.values()[random.nextInt(
                            ChainTicketState.values().length)];
                    if (state.canTransitionTo(target)) state = target;
                    if (frozenTerminal == null && state.isTerminal()) {
                        frozenTerminal = state;
                        frozenTerminalResult = new ChainTicket.TerminalOutcome(
                                state, "seeded_terminal", now + 1L);
                    }
                }
                default -> {
                    if (!gate.isClosed()) {
                        gateToken = gate.close();
                        openPermit = null;
                    }
                }
            }

            Optional<OperationExecutionRegistry.LiveOwner> liveOwner = executions.owner(operationId);
            trace.check(liveOwner.stream().count() <= 1L, "operation has more than one live executor");
            trace.check(completions.fireCount(completionKey) <= 1 && callbackCalls.get() <= 1,
                    "terminal callback fired more than once");
            if (frozenTerminal != null) {
                trace.check(state == frozenTerminal && !state.canTransitionTo(ChainTicketState.RUNNING),
                        "terminal state/result changed after commitment");
                trace.check(frozenTerminalResult != null
                                && frozenTerminalResult.terminalState() == frozenTerminal
                                && frozenTerminalResult.reasonToken().equals("seeded_terminal"),
                        "durable terminal result changed after commitment");
            }
            if (!gate.isClosed()) {
                trace.check(openPermit != null && now < deadline && liveOwner.isPresent(),
                        "mutation gate remained open without deadline and live-owner authority");
                trace.check(openPermit.liveOwnerToken().equals(liveOwner.get().ownerToken())
                                && openPermit.attemptId().equals(liveOwner.get().attemptId())
                                && gate.authorizes(openPermit.leaseNonce(), openPermit.liveOwnerToken(),
                                        openPermit.attemptId()),
                        "mutation authority tuple drifted while gate was open");
            }
        }
    }

    private static void exerciseCompletionOwner(
            Trace trace,
            SplittableRandom random,
            CompletionOwnerRegistry completions,
            UUID key,
            AtomicInteger callbacks,
            long now
    ) {
        CompletionOwnerRegistry.OwnerState state = completions.state(key);
        if (state == CompletionOwnerRegistry.OwnerState.FIRED
                || state == CompletionOwnerRegistry.OwnerState.ABANDONED) {
            CompletionOwnerRegistry.FireResult duplicate = completions.fire(
                    key, CompletionOwnerRegistry.OwnerState.TICKET_OWNED,
                    new ChainTicket.TerminalOutcome(ChainTicketState.SUCCEEDED, "seeded", now + 1L),
                    nextId(random));
            trace.check(state != CompletionOwnerRegistry.OwnerState.FIRED
                            || duplicate == CompletionOwnerRegistry.FireResult.ALREADY_FIRED,
                    "terminal callback owner was mutable after fire");
            return;
        }
        if ((state == CompletionOwnerRegistry.OwnerState.RUNNER_OWNED
                || state == CompletionOwnerRegistry.OwnerState.TICKET_OWNED) && random.nextInt(3) == 0) {
            CompletionOwnerRegistry.FireResult fired = completions.fire(
                    key, state,
                    new ChainTicket.TerminalOutcome(ChainTicketState.SUCCEEDED, "seeded", now + 1L),
                    nextId(random));
            trace.check(fired == CompletionOwnerRegistry.FireResult.FIRED
                            || fired == CompletionOwnerRegistry.FireResult.FIRED_CALLBACK_FAILED,
                    "valid callback owner did not resolve exactly once");
            trace.check(callbacks.get() == 1, "callback fire did not invoke the callback once");
            return;
        }
        CompletionOwnerRegistry.OwnerState target = switch (state) {
            case INACTIVE -> random.nextBoolean()
                    ? CompletionOwnerRegistry.OwnerState.RUNNER_OWNED
                    : CompletionOwnerRegistry.OwnerState.ABANDONED;
            case RUNNER_OWNED -> random.nextBoolean()
                    ? CompletionOwnerRegistry.OwnerState.TICKET_OWNED
                    : CompletionOwnerRegistry.OwnerState.INACTIVE;
            case TICKET_OWNED -> CompletionOwnerRegistry.OwnerState.RUNNER_OWNED;
            case FIRED, ABANDONED -> throw new IllegalStateException("terminal completion state reached switch");
        };
        trace.check(completions.compareAndSet(key, state, target, nextId(random))
                        == CompletionOwnerRegistry.CasResult.CHANGED,
                "legal callback-owner transition was rejected");
    }

    private static LiveClaimObservation observation(
            long epoch,
            List<LiveClaimObservation.ObservedStock> stock
    ) {
        return new LiveClaimObservation(
                epoch,
                List.of(new LiveClaimObservation.CustodyContext(
                        INVENTORY, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                stock);
    }

    private static ResourceClaim claim(Trace trace, String label, ResourceKey resource, long units) {
        return new ResourceClaim(id("planner_claim", trace.caseIndex + "_" + label),
                new ResourceSelector.Exact(resource), units,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
    }

    private static ResourceEffect effect(Trace trace, String label, ResourceKey resource, long units) {
        return new ResourceEffect(
                id("planner_effect", trace.caseIndex + "_" + label),
                id("planner_group", trace.caseIndex + "_" + label),
                new ResourceSelector.Exact(resource), new YieldContract.FixedBatch(1L), units,
                "playerengine:property_live_verifier");
    }

    private static StepRecoveryContract step(
            String stepId,
            int order,
            ReplayClass replayClass,
            List<ResourceClaim> inputs,
            List<ResourceEffect> outputs
    ) {
        return new StepRecoveryContract(
                stepId, order, "property_step", 1, Map.of(), inputs, outputs, List.of(), replayClass,
                RetryContract.none(), "playerengine:property_checkpoint", "playerengine:property_reconciler");
    }

    private static ResourceBinding binding(
            Trace trace,
            String label,
            StepRecoveryContract producer,
            ResourceEffect effect,
            StepRecoveryContract consumer,
            ResourceClaim claim,
            long units
    ) {
        return new ResourceBinding(
                id("planner_binding", trace.caseIndex + "_" + label),
                new SupplySource.StepOutput(producer.stepId(), effect.effectId()),
                consumer.stepId(), claim.demandId(), claim.selector(), units,
                ResourceBinding.BindingKind.FIXED_CAPACITY);
    }

    private static UUID id(String domain, String token) {
        return RecoveryIds.semanticId("playerengine:property_" + domain, token);
    }

    private static UUID nextId(SplittableRandom random) {
        long most = random.nextLong();
        long least = random.nextLong();
        if (most == 0L && least == 0L) least = 1L;
        return new UUID(most, least);
    }

    private static final class Trace {
        private final int caseIndex;
        private int event = Integer.MIN_VALUE;

        private Trace(int caseIndex) { this.caseIndex = caseIndex; }

        private void check(boolean condition, String invariant) {
            if (!condition) throw failure(invariant, null);
        }

        private AssertionError failure(String invariant, Throwable cause) {
            String message = "seed=" + Long.toUnsignedString(SEED)
                    + " case=" + caseIndex + " event=" + event + " invariant=" + invariant;
            return cause == null ? new AssertionError(message) : new AssertionError(message, cause);
        }
    }
}
