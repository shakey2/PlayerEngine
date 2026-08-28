package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertion;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionCode;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionStatus;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotFailure;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResult;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResultState;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded in-memory state machine and typed result registry for the opt-in runtime pilots.
 * It never stores exception text, logs, inventory payloads, or model-facing strings.
 */
public final class RecoveryPilotRuntime implements RecoveryFaultInjector {
    private static final int MAX_REGISTERED_RESULTS = 64;
    private static final RecoveryFaultInjector.Hook GATHER_HOOK =
            RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP;
    private static final RecoveryFaultInjector.Hook FARM_HOOK =
            RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT;

    private final Map<UUID, Run> runs = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> operationByBot = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> operationByInitialAttempt = new ConcurrentHashMap<>();
    private volatile Control control = Control.UNBOUND;

    public void bind(Control control) {
        Objects.requireNonNull(control, "control");
        if (this.control != Control.UNBOUND) throw new IllegalStateException("pilot control already bound");
        this.control = control;
    }

    public boolean hasCapacity() { return runs.size() < MAX_REGISTERED_RESULTS; }

    public PilotResult register(Registration registration) {
        Objects.requireNonNull(registration, "registration");
        if (runs.size() >= MAX_REGISTERED_RESULTS) {
            throw new IllegalStateException("pilot result registry is full");
        }
        Run run = new Run(registration);
        if (runs.putIfAbsent(registration.operationId(), run) != null
                || operationByBot.putIfAbsent(registration.botUuid(), registration.operationId()) != null
                || operationByInitialAttempt.putIfAbsent(
                        registration.initialAttemptId(), registration.operationId()) != null) {
            runs.remove(registration.operationId(), run);
            operationByBot.remove(registration.botUuid(), registration.operationId());
            operationByInitialAttempt.remove(registration.initialAttemptId(), registration.operationId());
            throw new IllegalStateException("pilot identity is already registered");
        }
        return run.snapshot();
    }

    public void accepted(UUID operationId) {
        Run run = runs.get(operationId);
        if (run != null) run.accepted();
    }

    public void startRejected(UUID operationId) {
        Run run = runs.get(operationId);
        if (run != null) run.fail(PilotFailure.START_REJECTED);
    }

    public void forget(UUID operationId) {
        Run removed = runs.remove(operationId);
        if (removed == null) return;
        operationByBot.remove(removed.registration.botUuid(), operationId);
        operationByInitialAttempt.remove(removed.registration.initialAttemptId(), operationId);
    }

    public Optional<PilotResult> result(UUID operationId) {
        Run run = runs.get(Objects.requireNonNull(operationId, "operationId"));
        return run == null ? Optional.empty() : Optional.of(run.snapshot());
    }

    public Optional<Registration> registrationForBot(UUID botUuid) {
        UUID operationId = operationByBot.get(Objects.requireNonNull(botUuid, "botUuid"));
        Run run = operationId == null ? null : runs.get(operationId);
        return run == null ? Optional.empty() : Optional.of(run.registration);
    }

    public Optional<Registration> registration(UUID operationId) {
        Run run = runs.get(Objects.requireNonNull(operationId, "operationId"));
        return run == null ? Optional.empty() : Optional.of(run.registration);
    }

    public void observe(Observation observation) {
        Objects.requireNonNull(observation, "observation");
        Run run = runs.get(observation.operationId());
        if (run == null) return;
        run.observe(observation);
        releaseActiveIdentityIfTerminal(run);
    }

    public void controlledInterruptStarted(UUID operationId) {
        Run run = runs.get(operationId);
        if (run != null) run.controlledInterruptStarted();
    }

    public void mutationApplied(UUID operationId, long removedUnits) {
        Run run = runs.get(operationId);
        if (run != null) run.mutationApplied(removedUnits);
    }

    public void cashInStarted(UUID operationId) {
        Run run = runs.get(operationId);
        if (run != null) run.cashInStarted();
    }

    public void gatherCashInReconciled(
            UUID operationId, GatherCashInReconciliation evidence) {
        Run run = runs.get(operationId);
        if (run != null) run.gatherCashInReconciled(
                Objects.requireNonNull(evidence, "evidence"));
    }

    public void controlFailed(UUID operationId, PilotFailure failure) {
        Run run = runs.get(operationId);
        if (run != null) run.fail(Objects.requireNonNull(failure, "failure"));
    }

    public void terminalCallback(UUID operationId, boolean success) {
        Run run = runs.get(operationId);
        if (run == null) return;
        run.terminalCallback(success);
        releaseActiveIdentityIfTerminal(run);
    }

    private void releaseActiveIdentityIfTerminal(Run run) {
        PilotResult result = run.snapshot();
        if (result.state() != PilotResultState.PASSED && result.state() != PilotResultState.FAILED) return;
        operationByBot.remove(run.registration.botUuid(), run.registration.operationId());
        operationByInitialAttempt.remove(
                run.registration.initialAttemptId(), run.registration.operationId());
    }

    @Override
    public void at(Hook hook, UUID attemptId) throws InjectedFault {
        Objects.requireNonNull(hook, "hook");
        Objects.requireNonNull(attemptId, "attemptId");
        try {
            UUID initialOperation = operationByInitialAttempt.get(attemptId);
            Run initial = initialOperation == null ? null : runs.get(initialOperation);
            if (initial != null) {
                PilotHook directHook = hook == GATHER_HOOK
                        && initial.registration.fixture() == PilotFixture.GATHER
                        ? PilotHook.GATHER_SCAN_OR_PICKUP
                        : hook == FARM_HOOK && initial.registration.fixture() == PilotFixture.FARM
                        ? PilotHook.AFTER_FARM_COMMIT : null;
                if (directHook != null && initial.trigger(directHook)) {
                    throw new InjectedFault(hook, attemptId);
                }
            }
            if (hook != Hook.AFTER_MUTATION_GATE_OPEN) return;
            Optional<Observation> found = control.observationForAttempt(attemptId);
            if (found.isEmpty()) return;
            Observation observation = found.get();
            Run run = runs.get(observation.operationId());
            if (run == null) return;
            run.observe(observation);
            PilotHook pilotHook = switch (run.registration.fixture()) {
                case NO_DEFICIT, MATERIAL_LOSS -> observation.mineBoundaryComplete()
                        && RecoveryPilotFixtures.SMELT_STEP_ID.equals(observation.currentStepId())
                        ? PilotHook.AFTER_STEP_BOUNDARY_COMMIT : null;
                case GATHER, FARM -> null;
            };
            if (pilotHook != null && run.trigger(pilotHook)) {
                try {
                    ControlRequest request = new ControlRequest(
                            run.registration.operationId(), attemptId, pilotHook,
                            run.registration.fixture() == PilotFixture.MATERIAL_LOSS
                                    ? RecoveryPilotFixtures.MATERIAL_LOSS_COUNT : 0);
                    if (!control.closeGateAndRequestControlledInterrupt(request)) {
                        run.fail(PilotFailure.HOOK_CONTROL_FAILED);
                    } else {
                        run.boundarySeized(observation);
                    }
                } catch (RuntimeException controlledFailure) {
                    run.fail(PilotFailure.HOOK_CONTROL_FAILED);
                }
            }
        } catch (InjectedFault intentional) {
            throw intentional;
        } catch (RuntimeException controlledFailure) {
            UUID operationId = operationByInitialAttempt.get(attemptId);
            Run run = operationId == null ? null : runs.get(operationId);
            if (run != null) run.fail(PilotFailure.HOOK_CONTROL_FAILED);
        }
    }

    public enum PilotHook {
        AFTER_STEP_BOUNDARY_COMMIT,
        GATHER_SCAN_OR_PICKUP,
        AFTER_FARM_COMMIT
    }

    public enum GatherCashInOutcome {
        REPLAY_PLANNED,
        RESUME_ORIGINAL,
        WAITING_CONTEXT,
        TERMINAL_FAILURE
    }

    /** Typed projection captured from the ticket committed by the actual cash-in transition. */
    public record GatherCashInReconciliation(
            GatherCashInOutcome outcome,
            String reconciliationDigest,
            long observationEpoch,
            String replayStepId,
            long replayUnits
    ) {
        public GatherCashInReconciliation {
            Objects.requireNonNull(outcome, "outcome");
            reconciliationDigest = RecoverySchema.requireSha256(
                    reconciliationDigest, "gather cash-in reconciliation digest");
            if (observationEpoch < 0L) {
                throw new IllegalArgumentException("gather cash-in observation epoch invalid");
            }
            replayStepId = Observation.checkedStep(replayStepId, "gather replayStepId");
            RecoverySchema.requireUnits(replayUnits, "gather replay units");
            boolean replay = outcome == GatherCashInOutcome.REPLAY_PLANNED;
            if (replay != (!"none".equals(replayStepId) && replayUnits > 0L)) {
                throw new IllegalArgumentException("gather cash-in replay evidence mismatch");
            }
        }
    }

    public record ControlRequest(
            UUID operationId,
            UUID attemptId,
            PilotHook hook,
            int inventoryRemovalUnits
    ) {
        public ControlRequest {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(hook, "hook");
            if (inventoryRemovalUnits < 0
                    || inventoryRemovalUnits > RecoveryPilotFixtures.MATERIAL_LOSS_COUNT) {
                throw new IllegalArgumentException("pilot inventory removal out of bounds");
            }
        }
    }

    public interface Control {
        Control UNBOUND = new Control() {
            @Override public Optional<Observation> observationForAttempt(UUID attemptId) {
                return Optional.empty();
            }
            @Override public boolean closeGateAndRequestControlledInterrupt(ControlRequest request) {
                return false;
            }
        };

        Optional<Observation> observationForAttempt(UUID attemptId);
        /** Synchronously closes the exact live mutation gate before returning and then queues handoff. */
        boolean closeGateAndRequestControlledInterrupt(ControlRequest request);
    }

    public record Registration(
            PilotFixture fixture,
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            UUID initialAttemptId,
            UUID botUuid,
            long deadlineEpochMs,
            long expectedFarmCenter,
            long materialDemandUnits,
            long initialOakLogUnits,
            boolean recipeFingerprintAccepted,
            boolean logsExcludedAsFuel
    ) {
        public Registration {
            Objects.requireNonNull(fixture, "fixture");
            Set<UUID> ids = Set.of(operationId, executionId, completionReceiptId,
                    initialAttemptId, botUuid);
            if (ids.size() != 5 || deadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("pilot registration identity invalid");
            }
            RecoverySchema.requireUnits(materialDemandUnits, "pilot material demand");
            RecoverySchema.requireUnits(initialOakLogUnits, "pilot initial oak-log units");
            if ((fixture == PilotFixture.NO_DEFICIT || fixture == PilotFixture.MATERIAL_LOSS)
                    != (materialDemandUnits == RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT)) {
                throw new IllegalArgumentException("pilot material fixture mismatch");
            }
            if (initialOakLogUnits != 0L) {
                throw new IllegalArgumentException("pilot requires an empty oak-log baseline");
            }
            if (fixture != PilotFixture.FARM && expectedFarmCenter != 0L) {
                throw new IllegalArgumentException("non-farm pilot carries a farm center");
            }
        }
    }

    /** Fully bounded projection of a live ticket; no raw checkpoint or inventory data is retained. */
    public record Observation(
            UUID operationId,
            UUID executionId,
            UUID completionReceiptId,
            long deadlineEpochMs,
            UUID attemptId,
            TicketState state,
            String currentStepId,
            int currentCursor,
            String originalResumeStepId,
            int originalResumeCursor,
            int completedPrefixCount,
            boolean mineBoundaryComplete,
            boolean attestedTestInterrupt,
            long materialDemandUnits,
            boolean reconciliationPresent,
            long liveOakLogUnits,
            long oakLogDeficitUnits,
            int recoveryActionCount,
            String recoveryActionStepId,
            long recoveryActionTargetUnits,
            long oakLogDebitUnits,
            long charcoalCreditUnits,
            boolean recipeFingerprintAccepted,
            boolean gatherFiltersPreserved,
            boolean gatherBoundsPreserved,
            boolean gatherTransientIdentitiesAbsent,
            boolean farmCenterPresent,
            long farmCenter,
            long farmSettledMutationUnits,
            List<UUID> farmSettledEffectIds,
            List<UUID> farmLiveVerifiedEffectIds,
            boolean terminal,
            boolean terminalSucceeded
    ) {
        public Observation {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(completionReceiptId, "completionReceiptId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(state, "state");
            currentStepId = checkedStep(currentStepId, "currentStepId");
            originalResumeStepId = checkedStep(originalResumeStepId, "originalResumeStepId");
            recoveryActionStepId = checkedStep(recoveryActionStepId, "recoveryActionStepId");
            if (deadlineEpochMs <= 0L || currentCursor < 0 || currentCursor >= RecoverySchema.MAX_STEPS
                    || originalResumeCursor < 0 || originalResumeCursor >= RecoverySchema.MAX_STEPS
                    || completedPrefixCount < 0 || completedPrefixCount > RecoverySchema.MAX_STEPS
                    || recoveryActionCount < 0 || recoveryActionCount > RecoverySchema.MAX_RECOVERY_ACTIONS) {
                throw new IllegalArgumentException("pilot observation bounds invalid");
            }
            for (long units : List.of(materialDemandUnits, liveOakLogUnits, oakLogDeficitUnits,
                    recoveryActionTargetUnits, oakLogDebitUnits, charcoalCreditUnits,
                    farmSettledMutationUnits)) {
                RecoverySchema.requireUnits(units, "pilot observation units");
            }
            farmSettledEffectIds = checkedEffectIds(
                    farmSettledEffectIds, "farm settled effect ids");
            farmLiveVerifiedEffectIds = checkedEffectIds(
                    farmLiveVerifiedEffectIds, "farm live verified effect ids");
            if (terminalSucceeded && !terminal) {
                throw new IllegalArgumentException("successful observation is not terminal");
            }
        }

        private static String checkedStep(String value, String field) {
            if ("none".equals(value)) return value;
            return RecoverySchema.requireStepId(value, field);
        }

        private static List<UUID> checkedEffectIds(List<UUID> values, String field) {
            Objects.requireNonNull(values, field);
            if (values.size() > RecoverySchema.MAX_RECEIPTS) {
                throw new IllegalArgumentException(field + " out of bounds");
            }
            LinkedHashSet<UUID> unique = new LinkedHashSet<>();
            for (UUID value : values) {
                if (!unique.add(Objects.requireNonNull(value, field + " entry"))) {
                    throw new IllegalArgumentException(field + " contains a duplicate");
                }
            }
            List<UUID> sorted = new ArrayList<>(unique);
            sorted.sort(UUID::compareTo);
            return List.copyOf(sorted);
        }
    }

    private static final class Run {
        private final Registration registration;
        private final EnumMap<PilotAssertionCode, MutableAssertion> assertions =
                new EnumMap<>(PilotAssertionCode.class);
        private final Set<PilotHook> triggeredHooks = new LinkedHashSet<>();
        private PilotResultState state = PilotResultState.ARMED;
        private PilotFailure failure = PilotFailure.NONE;
        private int hookFireCount;
        private int callbackCount;
        private boolean callbackSuccess;
        private boolean terminalSeen;
        private boolean interruptAttested;
        private GatherCashInReconciliation gatherCashInEvidence;
        private Set<UUID> farmEffectsAtInterruption = Set.of();

        private Run(Registration registration) {
            this.registration = registration;
            for (PilotAssertionCode code : requiredAssertions(registration.fixture())) {
                assertions.put(code, new MutableAssertion(code));
            }
            if (assertions.containsKey(PilotAssertionCode.MATERIAL_DEMAND_FOUR)) {
                exact(PilotAssertionCode.MATERIAL_DEMAND_FOUR,
                        RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT, registration.materialDemandUnits());
            }
            if (assertions.containsKey(PilotAssertionCode.RECIPE_FINGERPRINT_ACCEPTED)) {
                bool(PilotAssertionCode.RECIPE_FINGERPRINT_ACCEPTED,
                        registration.recipeFingerprintAccepted());
            }
            if (assertions.containsKey(PilotAssertionCode.LOGS_EXCLUDED_AS_FUEL)) {
                bool(PilotAssertionCode.LOGS_EXCLUDED_AS_FUEL, registration.logsExcludedAsFuel());
            }
        }

        private synchronized void accepted() {
            if (state != PilotResultState.FAILED) state = PilotResultState.ARMED;
        }

        private synchronized boolean trigger(PilotHook hook) {
            if (state == PilotResultState.FAILED || state == PilotResultState.PASSED
                    || !triggeredHooks.add(hook)) return false;
            hookFireCount++;
            exact(PilotAssertionCode.HOOK_ONE_SHOT, 1L, hookFireCount);
            state = PilotResultState.INTERRUPT_REQUESTED;
            return true;
        }

        private synchronized void controlledInterruptStarted() {
            if (!terminalState()) state = PilotResultState.INTERRUPTION_ACTIVE;
        }

        private synchronized void boundarySeized(Observation observation) {
            if (registration.fixture() != PilotFixture.NO_DEFICIT
                    && registration.fixture() != PilotFixture.MATERIAL_LOSS) return;
            bool(PilotAssertionCode.NEXT_STEP_GATE_CLOSED, true);
            exact(PilotAssertionCode.SMELT_ZERO_DEBIT_BEFORE_HANDOFF,
                    0L, observation.oakLogDebitUnits());
        }

        private synchronized void mutationApplied(long removedUnits) {
            exact(PilotAssertionCode.MATERIAL_LOSS_TWO,
                    RecoveryPilotFixtures.MATERIAL_LOSS_COUNT, removedUnits);
            if (!terminalState()) state = PilotResultState.MUTATION_APPLIED;
        }

        private synchronized void cashInStarted() {
            if (!terminalState()) state = PilotResultState.CASHING_IN;
        }

        private synchronized void gatherCashInReconciled(GatherCashInReconciliation evidence) {
            if (registration.fixture() != PilotFixture.GATHER) return;
            if (gatherCashInEvidence != null) {
                if (!gatherCashInEvidence.equals(evidence)) fail(PilotFailure.IDENTITY_DRIFT);
                return;
            }
            gatherCashInEvidence = evidence;
            boolean replayPlanned = evidence.outcome() == GatherCashInOutcome.REPLAY_PLANNED
                    && RecoveryPilotFixtures.GATHER_STEP_ID.equals(evidence.replayStepId())
                    && evidence.replayUnits() == RecoveryPilotFixtures.GATHER_MAX_ITEMS;
            bool(PilotAssertionCode.GATHER_CASH_IN_REPLAY_PLANNED, replayPlanned);
            bool(PilotAssertionCode.GATHER_RECONCILIATION_DIGEST_PRESENT,
                    evidence.reconciliationDigest().length() == 64);
            bool(PilotAssertionCode.GATHER_LIVE_RECONCILED, replayPlanned);
        }

        private synchronized void observe(Observation observation) {
            exact(PilotAssertionCode.OPERATION_ID_UNCHANGED, 1L,
                    registration.operationId().equals(observation.operationId()) ? 1L : 0L);
            exact(PilotAssertionCode.EXECUTION_ID_UNCHANGED, 1L,
                    registration.executionId().equals(observation.executionId()) ? 1L : 0L);
            exact(PilotAssertionCode.COMPLETION_ID_UNCHANGED, 1L,
                    registration.completionReceiptId().equals(observation.completionReceiptId()) ? 1L : 0L);
            exact(PilotAssertionCode.DEADLINE_UNCHANGED, 1L,
                    registration.deadlineEpochMs() == observation.deadlineEpochMs() ? 1L : 0L);
            if (observation.attestedTestInterrupt()) {
                interruptAttested = true;
            }
            if (observation.state() == TicketState.INTERRUPTION_ACTIVE) {
                interruptAttested |= hookFireCount == 1;
                if (!terminalState()) state = PilotResultState.INTERRUPTION_ACTIVE;
                if (registration.fixture() == PilotFixture.FARM) {
                    boolean nonEmptySettledEffect = observation.farmSettledMutationUnits() >= 1L
                            && !observation.farmSettledEffectIds().isEmpty();
                    bool(PilotAssertionCode.FARM_SETTLED_EFFECT_PRESENT, nonEmptySettledEffect);
                    Set<UUID> observedEffects = Set.copyOf(observation.farmSettledEffectIds());
                    if (farmEffectsAtInterruption.isEmpty()) {
                        farmEffectsAtInterruption = observedEffects;
                    } else {
                        bool(PilotAssertionCode.FARM_SETTLED_EFFECT_IDENTITIES_STABLE,
                                farmEffectsAtInterruption.equals(observedEffects));
                    }
                }
            } else if (observation.state() == TicketState.PENDING_CASH_IN) {
                bool(PilotAssertionCode.SAME_TICKET_CASH_IN, true);
                if (!terminalState()) state = PilotResultState.CASHING_IN;
            } else if (observation.state() == TicketState.VALIDATING) {
                bool(PilotAssertionCode.SAME_TICKET_CASH_IN, true);
                if (!terminalState()) state = PilotResultState.VALIDATING;
            } else if (observation.state() == TicketState.RECOVERY_PLANNED) {
                if (!terminalState()) state = PilotResultState.RECOVERY_PLANNED;
            } else if (observation.state() == TicketState.REACQUIRING
                    || observation.state() == TicketState.REPLAYING) {
                if (!terminalState()) state = PilotResultState.RECOVERING;
            }
            if (interruptAttested) bool(PilotAssertionCode.ATTESTED_INTERRUPT, true);
            switch (registration.fixture()) {
                case NO_DEFICIT -> observeNoDeficit(observation, interruptAttested);
                case MATERIAL_LOSS -> observeMaterial(observation, interruptAttested);
                case GATHER -> observeGather(observation, interruptAttested);
                case FARM -> observeFarm(observation, interruptAttested);
            }
            if (observation.terminal()) {
                terminalSeen = true;
                if (!terminalState()) state = PilotResultState.COMPLETED;
                if (!observation.terminalSucceeded()) failure = PilotFailure.TERMINAL_FAILED;
                maybeFinalize();
            }
        }

        private void observeNoDeficit(Observation observation, boolean attested) {
            if (attested
                    && RecoveryPilotFixtures.SMELT_STEP_ID.equals(observation.originalResumeStepId())) {
                exact(PilotAssertionCode.ACTIVE_CURSOR_PRESERVED, 1L,
                        observation.originalResumeCursor());
                exact(PilotAssertionCode.COMPLETED_PREFIX_PRESERVED, 1L,
                        observation.completedPrefixCount());
            }
            if (observation.reconciliationPresent()) {
                exact(PilotAssertionCode.NO_DEFICIT_ZERO, 0L, observation.oakLogDeficitUnits());
                exact(PilotAssertionCode.NO_DEFICIT_NO_RECOVERY_ACTION,
                        0L, observation.recoveryActionCount());
            }
        }

        private void observeMaterial(Observation observation, boolean attested) {
            if (attested) {
                exact(PilotAssertionCode.ORIGINAL_RESUME_SMELT_LOGS, 1L,
                        RecoveryPilotFixtures.SMELT_STEP_ID.equals(observation.originalResumeStepId())
                                && observation.originalResumeCursor() == 1 ? 1L : 0L);
            }
            if (observation.reconciliationPresent()) {
                if (observation.oakLogDeficitUnits() > 0L) {
                    exact(PilotAssertionCode.MATERIAL_LIVE_TWO,
                            RecoveryPilotFixtures.MATERIAL_LOSS_COUNT, observation.liveOakLogUnits());
                    exact(PilotAssertionCode.MATERIAL_DEFICIT_TWO,
                            RecoveryPilotFixtures.MATERIAL_LOSS_COUNT, observation.oakLogDeficitUnits());
                } else if (assertionPassed(PilotAssertionCode.MATERIAL_DEFICIT_TWO)) {
                    exact(PilotAssertionCode.MATERIAL_DEFICIT_CLEARED, 0L,
                            observation.oakLogDeficitUnits());
                }
            }
            if (observation.recoveryActionCount() > 0) {
                exact(PilotAssertionCode.MATERIAL_SINGLE_RECOVERY_ACTION,
                        1L, RecoveryPilotFixtures.MINE_STEP_ID.equals(observation.recoveryActionStepId())
                                ? observation.recoveryActionCount() : 0L);
                exact(PilotAssertionCode.MATERIAL_RECOVERY_TARGET_TWO,
                        RecoveryPilotFixtures.MATERIAL_LOSS_COUNT,
                        observation.recoveryActionTargetUnits());
            }
            if (observation.recipeFingerprintAccepted()) {
                bool(PilotAssertionCode.RECIPE_FINGERPRINT_ACCEPTED, true);
            }
            if (observation.terminal()) {
                exact(PilotAssertionCode.MATERIAL_DEBIT_FOUR,
                        RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT, observation.oakLogDebitUnits());
                exact(PilotAssertionCode.MATERIAL_CHARCOAL_FOUR,
                        RecoveryPilotFixtures.MATERIAL_BLOCK_COUNT, observation.charcoalCreditUnits());
            }
        }

        private void observeGather(Observation observation, boolean attested) {
            if (attested) {
                bool(PilotAssertionCode.GATHER_FILTERS_PRESERVED, observation.gatherFiltersPreserved());
                bool(PilotAssertionCode.GATHER_BOUNDS_PRESERVED, observation.gatherBoundsPreserved());
                bool(PilotAssertionCode.GATHER_TRANSIENT_IDENTITIES_ABSENT,
                        observation.gatherTransientIdentitiesAbsent());
            }
        }

        private void observeFarm(Observation observation, boolean attested) {
            if (attested) {
                exact(PilotAssertionCode.FARM_CENTER_PRESERVED,
                        1L, observation.farmCenterPresent()
                                && registration.expectedFarmCenter() == observation.farmCenter() ? 1L : 0L);
            }
            if (observation.terminal()) {
                boolean stable = !farmEffectsAtInterruption.isEmpty()
                        && observation.farmSettledEffectIds().containsAll(farmEffectsAtInterruption);
                bool(PilotAssertionCode.FARM_SETTLED_EFFECT_IDENTITIES_STABLE, stable);
                boolean skipped = stable
                        && observation.farmLiveVerifiedEffectIds().containsAll(
                        farmEffectsAtInterruption);
                bool(PilotAssertionCode.FARM_LIVE_SKIP_VERIFIED, skipped);
            }
        }

        private synchronized void terminalCallback(boolean success) {
            callbackCount++;
            callbackSuccess |= success;
            exact(PilotAssertionCode.CALLBACK_ONCE, 1L, callbackCount);
            maybeFinalize();
        }

        private void maybeFinalize() {
            if (!terminalSeen || callbackCount == 0) return;
            if (!callbackSuccess && failure == PilotFailure.NONE) failure = PilotFailure.TERMINAL_FAILED;
            for (MutableAssertion assertion : assertions.values()) {
                if (assertion.status == PilotAssertionStatus.PENDING) {
                    assertion.status = PilotAssertionStatus.FAIL;
                    assertion.expected = 1L;
                    assertion.observed = 0L;
                }
            }
            boolean passed = callbackSuccess && callbackCount == 1
                    && assertions.values().stream().allMatch(
                    value -> value.status == PilotAssertionStatus.PASS);
            if (passed && failure == PilotFailure.NONE) {
                state = PilotResultState.PASSED;
            } else {
                if (failure == PilotFailure.NONE) failure = PilotFailure.ASSERTION_FAILED;
                state = PilotResultState.FAILED;
            }
        }

        private synchronized void fail(PilotFailure failure) {
            if (this.failure == PilotFailure.NONE) this.failure = failure;
            state = PilotResultState.FAILED;
        }

        private void bool(PilotAssertionCode code, boolean value) {
            exact(code, 1L, value ? 1L : 0L);
        }

        private void exact(PilotAssertionCode code, long expected, long observed) {
            MutableAssertion assertion = assertions.get(code);
            if (assertion == null || assertion.status == PilotAssertionStatus.FAIL) return;
            assertion.expected = expected;
            assertion.observed = observed;
            assertion.status = expected == observed
                    ? PilotAssertionStatus.PASS : PilotAssertionStatus.FAIL;
            if (assertion.status == PilotAssertionStatus.FAIL && terminalSeen
                    && failure == PilotFailure.NONE) failure = PilotFailure.ASSERTION_FAILED;
        }

        private boolean assertionPassed(PilotAssertionCode code) {
            MutableAssertion assertion = assertions.get(code);
            return assertion != null && assertion.status == PilotAssertionStatus.PASS;
        }

        private boolean terminalState() {
            return state == PilotResultState.PASSED || state == PilotResultState.FAILED;
        }

        private synchronized PilotResult snapshot() {
            List<PilotAssertion> values = new ArrayList<>(assertions.size());
            for (MutableAssertion assertion : assertions.values()) values.add(assertion.snapshot());
            return new PilotResult(registration.fixture(), registration.operationId(), state,
                    failure, List.copyOf(values));
        }
    }

    private static List<PilotAssertionCode> requiredAssertions(PilotFixture fixture) {
        List<PilotAssertionCode> common = List.of(
                PilotAssertionCode.HOOK_ONE_SHOT,
                PilotAssertionCode.ATTESTED_INTERRUPT,
                PilotAssertionCode.SAME_TICKET_CASH_IN,
                PilotAssertionCode.OPERATION_ID_UNCHANGED,
                PilotAssertionCode.EXECUTION_ID_UNCHANGED,
                PilotAssertionCode.COMPLETION_ID_UNCHANGED,
                PilotAssertionCode.DEADLINE_UNCHANGED,
                PilotAssertionCode.CALLBACK_ONCE);
        List<PilotAssertionCode> specific = switch (fixture) {
            case NO_DEFICIT -> List.of(
                    PilotAssertionCode.NEXT_STEP_GATE_CLOSED,
                    PilotAssertionCode.SMELT_ZERO_DEBIT_BEFORE_HANDOFF,
                    PilotAssertionCode.NO_DEFICIT_ZERO,
                    PilotAssertionCode.NO_DEFICIT_NO_RECOVERY_ACTION,
                    PilotAssertionCode.ACTIVE_CURSOR_PRESERVED,
                    PilotAssertionCode.COMPLETED_PREFIX_PRESERVED);
            case MATERIAL_LOSS -> List.of(
                    PilotAssertionCode.NEXT_STEP_GATE_CLOSED,
                    PilotAssertionCode.SMELT_ZERO_DEBIT_BEFORE_HANDOFF,
                    PilotAssertionCode.MATERIAL_DEMAND_FOUR,
                    PilotAssertionCode.MATERIAL_LIVE_TWO,
                    PilotAssertionCode.MATERIAL_DEFICIT_TWO,
                    PilotAssertionCode.MATERIAL_SINGLE_RECOVERY_ACTION,
                    PilotAssertionCode.MATERIAL_RECOVERY_TARGET_TWO,
                    PilotAssertionCode.MATERIAL_DEFICIT_CLEARED,
                    PilotAssertionCode.ORIGINAL_RESUME_SMELT_LOGS,
                    PilotAssertionCode.MATERIAL_LOSS_TWO,
                    PilotAssertionCode.MATERIAL_DEBIT_FOUR,
                    PilotAssertionCode.MATERIAL_CHARCOAL_FOUR,
                    PilotAssertionCode.RECIPE_FINGERPRINT_ACCEPTED,
                    PilotAssertionCode.LOGS_EXCLUDED_AS_FUEL);
            case GATHER -> List.of(
                    PilotAssertionCode.GATHER_FILTERS_PRESERVED,
                    PilotAssertionCode.GATHER_BOUNDS_PRESERVED,
                    PilotAssertionCode.GATHER_LIVE_RECONCILED,
                    PilotAssertionCode.GATHER_CASH_IN_REPLAY_PLANNED,
                    PilotAssertionCode.GATHER_RECONCILIATION_DIGEST_PRESENT,
                    PilotAssertionCode.GATHER_TRANSIENT_IDENTITIES_ABSENT);
            case FARM -> List.of(
                    PilotAssertionCode.FARM_CENTER_PRESERVED,
                    PilotAssertionCode.FARM_SETTLED_EFFECT_PRESENT,
                    PilotAssertionCode.FARM_SETTLED_EFFECT_IDENTITIES_STABLE,
                    PilotAssertionCode.FARM_LIVE_SKIP_VERIFIED);
        };
        List<PilotAssertionCode> result = new ArrayList<>(common.size() + specific.size());
        result.addAll(common);
        result.addAll(specific);
        return List.copyOf(result);
    }

    private static final class MutableAssertion {
        private final PilotAssertionCode code;
        private PilotAssertionStatus status = PilotAssertionStatus.PENDING;
        private long expected;
        private long observed;

        private MutableAssertion(PilotAssertionCode code) { this.code = code; }

        private PilotAssertion snapshot() {
            return new PilotAssertion(code, status, expected, observed);
        }
    }
}
