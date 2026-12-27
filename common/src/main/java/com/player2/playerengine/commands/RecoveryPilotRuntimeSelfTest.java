package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertion;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionCode;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotAssertionStatus;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotFailure;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResult;
import com.player2.playerengine.commands.ChainTicketCommandService.PilotResultState;
import com.player2.playerengine.commands.ChainTicketCommandService.TicketState;
import com.player2.playerengine.commands.RecoveryPilotFixtures.PilotFixture;
import com.player2.playerengine.commands.RecoveryPilotRuntime.ControlRequest;
import com.player2.playerengine.commands.RecoveryPilotRuntime.GatherCashInOutcome;
import com.player2.playerengine.commands.RecoveryPilotRuntime.GatherCashInReconciliation;
import com.player2.playerengine.commands.RecoveryPilotRuntime.Observation;
import com.player2.playerengine.commands.RecoveryPilotRuntime.Registration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Deterministic typed-state tests for all four executable runtime pilots. */
public final class RecoveryPilotRuntimeSelfTest {
    private RecoveryPilotRuntimeSelfTest() {}

    public static void main(String[] args) { runAll(); }

    public static void runAll() {
        boundaryHookClosesGateBeforeImmediateDebit();
        materialRegistrationRejectsPreexistingOakLogs();
        noDeficitCashInPreservesCursorAndPrefix();
        materialLossPlansOnlyTheTwoUnitDeficit();
        gatherUsesRealBoundaryAndTypedCashInEvidence();
        farmFaultIsOneShotAndLiveSkipsCommittedMutations();
        farmNoOpCannotPassVacuously();
        farmSettledEffectIdentityDriftCannotPass();
        hookControlFailureIsTypedAndBounded();
    }

    private static void boundaryHookClosesGateBeforeImmediateDebit() {
        Registration registration = registration(PilotFixture.MATERIAL_LOSS, 1L);
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        OperationMutationGate gate = new OperationMutationGate(registration.operationId());
        UUID lease = id(91L);
        UUID nonce = id(92L);
        UUID owner = id(93L);
        Observation boundary = materialObservation(registration, TicketState.RUNNING,
                false, 0L, 0L, 0, 0L, 0L, 0L, false);
        runtime.bind(new RecoveryPilotRuntime.Control() {
            @Override public Optional<Observation> observationForAttempt(UUID attemptId) {
                return attemptId.equals(registration.initialAttemptId())
                        ? Optional.of(boundary) : Optional.empty();
            }

            @Override public boolean closeGateAndRequestControlledInterrupt(ControlRequest request) {
                gate.close();
                return !gate.authorizes(nonce, owner, registration.initialAttemptId());
            }
        });
        runtime.register(registration);
        OperationMutationGate.GateToken token = gate.close();
        OperationMutationGate.OpenPermit permit = new OperationMutationGate.OpenPermit(
                registration.operationId(), ChainTicketState.RUNNING, 1L, lease, nonce,
                owner, registration.initialAttemptId(), true);
        check(gate.tryOpen(token, permit, runtime), "boundary pilot gate-open callback was rejected");
        check(gate.isClosed(), "boundary callback returned with smelt mutation authority open");
        check(!gate.authorizes(nonce, owner, registration.initialAttemptId()),
                "an immediate smelt debit retained mutation authority before handoff");
        check(assertion(runtime.result(registration.operationId()).orElseThrow(),
                        PilotAssertionCode.SMELT_ZERO_DEBIT_BEFORE_HANDOFF).status()
                        == PilotAssertionStatus.PASS,
                "zero-debit boundary evidence was not retained");
    }

    private static void materialRegistrationRejectsPreexistingOakLogs() {
        Registration valid = registration(PilotFixture.MATERIAL_LOSS, 71L);
        boolean rejected = false;
        try {
            new Registration(valid.fixture(), valid.operationId(), valid.executionId(),
                    valid.completionReceiptId(), valid.initialAttemptId(), valid.botUuid(),
                    valid.deadlineEpochMs(), valid.expectedFarmCenter(), valid.materialDemandUnits(),
                    2L, valid.recipeFingerprintAccepted(), valid.logsExcludedAsFuel());
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "material pilot accepted a contradictory preexisting oak-log baseline");
    }

    private static void noDeficitCashInPreservesCursorAndPrefix() {
        Registration registration = registration(PilotFixture.NO_DEFICIT, 2L);
        Harness harness = harness(registration, materialObservation(registration, TicketState.RUNNING,
                false, 0L, 0L, 0, 0L, 0L, 0L, false));
        triggerGateHook(harness, registration);
        harness.runtime.controlledInterruptStarted(registration.operationId());
        harness.runtime.observe(materialObservation(registration, TicketState.INTERRUPTION_ACTIVE,
                false, 0L, 0L, 0, 0L, 0L, 0L, false));
        harness.runtime.cashInStarted(registration.operationId());
        harness.runtime.observe(materialObservation(registration, TicketState.PENDING_CASH_IN,
                true, 4L, 0L, 0, 0L, 0L, 0L, false));
        harness.runtime.observe(materialObservation(registration, TicketState.SUCCEEDED,
                true, 4L, 0L, 0, 0L, 4L, 4L, true));
        harness.runtime.terminalCallback(registration.operationId(), true);
        assertPassed(harness.runtime, registration);
        check(harness.runtime.registrationForBot(registration.botUuid()).isEmpty(),
                "terminal no-deficit pilot retained active bot ownership");
        check(harness.runtime.result(registration.operationId()).isPresent(),
                "terminal no-deficit result disappeared during active-session cleanup");
    }

    private static void materialLossPlansOnlyTheTwoUnitDeficit() {
        Registration registration = registration(PilotFixture.MATERIAL_LOSS, 3L);
        Harness harness = harness(registration, materialObservation(registration, TicketState.RUNNING,
                false, 0L, 0L, 0, 0L, 0L, 0L, false));
        triggerGateHook(harness, registration);
        triggerGateHook(harness, registration);
        check(harness.control.requests.size() == 1, "material boundary hook was not one-shot");
        harness.runtime.controlledInterruptStarted(registration.operationId());
        harness.runtime.observe(materialObservation(registration, TicketState.INTERRUPTION_ACTIVE,
                false, 0L, 0L, 0, 0L, 0L, 0L, false));
        harness.runtime.mutationApplied(registration.operationId(), 2L);
        harness.runtime.cashInStarted(registration.operationId());
        harness.runtime.observe(materialObservation(registration, TicketState.PENDING_CASH_IN,
                true, 2L, 2L, 0, 0L, 0L, 0L, false));
        harness.runtime.observe(materialObservation(registration, TicketState.RECOVERY_PLANNED,
                true, 2L, 2L, 1, 2L, 0L, 0L, false));
        harness.runtime.observe(materialObservation(registration, TicketState.REACQUIRING,
                true, 2L, 2L, 1, 2L, 0L, 0L, false));
        harness.runtime.observe(materialObservation(registration, TicketState.VALIDATING,
                true, 4L, 0L, 0, 0L, 0L, 0L, false));
        harness.runtime.observe(materialObservation(registration, TicketState.SUCCEEDED,
                true, 4L, 0L, 0, 0L, 4L, 4L, true));
        harness.runtime.terminalCallback(registration.operationId(), true);
        PilotResult result = assertPassed(harness.runtime, registration);
        check(assertion(result, PilotAssertionCode.MATERIAL_LIVE_TWO).observed() == 2L,
                "material pilot did not retain the two live allocations");
        check(assertion(result, PilotAssertionCode.MATERIAL_DEFICIT_TWO).observed() == 2L,
                "material pilot did not retain the explicit two-unit deficit");
        check(assertion(result, PilotAssertionCode.MATERIAL_SINGLE_RECOVERY_ACTION).observed() == 1L,
                "material pilot did not select mine_logs exactly once");
        check(assertion(result, PilotAssertionCode.MATERIAL_RECOVERY_TARGET_TWO).observed() == 2L,
                "material pilot replayed the original four-unit target");
        check(assertion(result, PilotAssertionCode.MATERIAL_DEBIT_FOUR).observed() == 4L
                        && assertion(result, PilotAssertionCode.MATERIAL_CHARCOAL_FOUR).observed() == 4L,
                "material pilot terminal debit/credit evidence drifted");
    }

    private static void gatherUsesRealBoundaryAndTypedCashInEvidence() {
        Registration registration = registration(PilotFixture.GATHER, 4L);
        Harness harness = harness(registration,
                gatherObservation(registration, TicketState.RUNNING, false));
        triggerGateHook(harness, registration);
        check(harness.control.requests.isEmpty(),
                "gather pilot still triggered from the generic mutation gate");
        triggerGatherHook(harness.runtime, registration, true);
        triggerGatherHook(harness.runtime, registration, false);
        harness.runtime.controlledInterruptStarted(registration.operationId());
        harness.runtime.observe(gatherObservation(
                registration, TicketState.INTERRUPTION_ACTIVE, false));
        harness.runtime.cashInStarted(registration.operationId());
        harness.runtime.observe(gatherObservation(
                registration, TicketState.PENDING_CASH_IN, false));
        harness.runtime.gatherCashInReconciled(registration.operationId(),
                new GatherCashInReconciliation(GatherCashInOutcome.REPLAY_PLANNED,
                        "ab".repeat(32), 42L, RecoveryPilotFixtures.GATHER_STEP_ID,
                        RecoveryPilotFixtures.GATHER_MAX_ITEMS));
        harness.runtime.observe(gatherObservation(
                registration, TicketState.RUNNING, false));
        harness.runtime.observe(gatherObservation(
                registration, TicketState.SUCCEEDED, true));
        harness.runtime.terminalCallback(registration.operationId(), true);
        PilotResult result = assertPassed(harness.runtime, registration);
        check(assertion(result, PilotAssertionCode.GATHER_CASH_IN_REPLAY_PLANNED).observed() == 1L,
                "gather pilot did not retain the typed replay outcome");
        check(assertion(result, PilotAssertionCode.GATHER_RECONCILIATION_DIGEST_PRESENT).observed() == 1L,
                "gather pilot did not retain the cash-in reconciliation digest");
    }

    private static void farmFaultIsOneShotAndLiveSkipsCommittedMutations() {
        Registration registration = registration(PilotFixture.FARM, 5L);
        UUID settledBeforeInterrupt = id(501L);
        UUID settledAfterResume = id(502L);
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        runtime.register(registration);
        boolean firstInjected = false;
        try {
            runtime.at(RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault expected) {
            firstInjected = true;
        }
        check(firstInjected, "farm pilot did not inject at the committed mutation seam");
        try {
            runtime.at(RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault repeated) {
            throw new AssertionError("farm committed-mutation fault was not one-shot", repeated);
        }
        runtime.controlledInterruptStarted(registration.operationId());
        runtime.observe(farmObservation(
                registration, TicketState.INTERRUPTION_ACTIVE, 1L,
                List.of(settledBeforeInterrupt), List.of(settledBeforeInterrupt), false));
        runtime.cashInStarted(registration.operationId());
        runtime.observe(farmObservation(registration, TicketState.PENDING_CASH_IN, 1L,
                List.of(settledBeforeInterrupt), List.of(settledBeforeInterrupt), false));
        runtime.observe(farmObservation(registration, TicketState.SUCCEEDED, 2L,
                List.of(settledBeforeInterrupt, settledAfterResume),
                List.of(settledBeforeInterrupt, settledAfterResume), true));
        runtime.terminalCallback(registration.operationId(), true);
        assertPassed(runtime, registration);
    }

    private static void farmNoOpCannotPassVacuously() {
        Registration registration = registration(PilotFixture.FARM, 51L);
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        runtime.register(registration);
        triggerFarmHook(runtime, registration, true);
        runtime.controlledInterruptStarted(registration.operationId());
        runtime.observe(farmObservation(registration, TicketState.INTERRUPTION_ACTIVE,
                0L, List.of(), List.of(), false));
        runtime.observe(farmObservation(registration, TicketState.SUCCEEDED,
                0L, List.of(), List.of(), true));
        runtime.terminalCallback(registration.operationId(), true);
        PilotResult result = runtime.result(registration.operationId()).orElseThrow();
        check(result.state() == PilotResultState.FAILED
                        && assertion(result, PilotAssertionCode.FARM_SETTLED_EFFECT_PRESENT).status()
                        == PilotAssertionStatus.FAIL,
                "empty farm pilot passed without a settled mutation effect");
    }

    private static void farmSettledEffectIdentityDriftCannotPass() {
        Registration registration = registration(PilotFixture.FARM, 52L);
        UUID interruptedEffect = id(521L);
        UUID substitutedEffect = id(522L);
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        runtime.register(registration);
        triggerFarmHook(runtime, registration, true);
        runtime.controlledInterruptStarted(registration.operationId());
        runtime.observe(farmObservation(registration, TicketState.INTERRUPTION_ACTIVE,
                1L, List.of(interruptedEffect), List.of(interruptedEffect), false));
        runtime.observe(farmObservation(registration, TicketState.SUCCEEDED,
                1L, List.of(substitutedEffect), List.of(substitutedEffect), true));
        runtime.terminalCallback(registration.operationId(), true);
        PilotResult result = runtime.result(registration.operationId()).orElseThrow();
        check(result.state() == PilotResultState.FAILED
                        && assertion(result,
                        PilotAssertionCode.FARM_SETTLED_EFFECT_IDENTITIES_STABLE).status()
                        == PilotAssertionStatus.FAIL,
                "farm pilot accepted a substituted settled world-effect identity");
    }

    private static void hookControlFailureIsTypedAndBounded() {
        Registration registration = registration(PilotFixture.NO_DEFICIT, 6L);
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        runtime.bind(new RecoveryPilotRuntime.Control() {
            @Override public Optional<Observation> observationForAttempt(UUID attemptId) {
                return Optional.of(materialObservation(registration, TicketState.RUNNING,
                        false, 0L, 0L, 0, 0L, 0L, 0L, false));
            }

            @Override public boolean closeGateAndRequestControlledInterrupt(ControlRequest request) {
                return false;
            }
        });
        runtime.register(registration);
        try {
            runtime.at(RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault unexpected) {
            throw new AssertionError("material control failure injected an unrelated fault", unexpected);
        }
        PilotResult result = runtime.result(registration.operationId()).orElseThrow();
        check(result.state() == PilotResultState.FAILED
                        && result.failure() == PilotFailure.HOOK_CONTROL_FAILED,
                "hook-control failure escaped its bounded typed state");
    }

    private static Harness harness(Registration registration, Observation observation) {
        RecoveryPilotRuntime runtime = new RecoveryPilotRuntime();
        FakeControl control = new FakeControl();
        control.observations.put(registration.initialAttemptId(), observation);
        runtime.bind(control);
        runtime.register(registration);
        runtime.accepted(registration.operationId());
        return new Harness(runtime, control);
    }

    private static void triggerGateHook(Harness harness, Registration registration) {
        try {
            harness.runtime.at(RecoveryFaultInjector.Hook.AFTER_MUTATION_GATE_OPEN,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault unexpected) {
            throw new AssertionError("gate-open pilot hook injected an unrelated fault", unexpected);
        }
    }

    private static void triggerGatherHook(
            RecoveryPilotRuntime runtime, Registration registration, boolean expectedInjection) {
        boolean injected = false;
        try {
            runtime.at(RecoveryFaultInjector.Hook.AFTER_GATHER_SCAN_OR_VERIFIED_PICKUP,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault expected) {
            injected = true;
        }
        check(injected == expectedInjection, "gather recovery boundary one-shot contract drifted");
    }

    private static void triggerFarmHook(
            RecoveryPilotRuntime runtime, Registration registration, boolean expectedInjection) {
        boolean injected = false;
        try {
            runtime.at(RecoveryFaultInjector.Hook.AFTER_FARM_COMMIT,
                    registration.initialAttemptId());
        } catch (RecoveryFaultInjector.InjectedFault expected) {
            injected = true;
        }
        check(injected == expectedInjection, "farm recovery boundary one-shot contract drifted");
    }

    private static Registration registration(PilotFixture fixture, long seed) {
        boolean material = fixture == PilotFixture.NO_DEFICIT || fixture == PilotFixture.MATERIAL_LOSS;
        return new Registration(fixture, id(seed * 10L + 1L), id(seed * 10L + 2L),
                id(seed * 10L + 3L), id(seed * 10L + 4L), id(seed * 10L + 5L),
                5_000_000L + seed, fixture == PilotFixture.FARM ? 123_456L : 0L,
                material ? 4L : 0L, 0L, material, material);
    }

    private static Observation materialObservation(
            Registration registration,
            TicketState state,
            boolean reconciliation,
            long live,
            long deficit,
            int recoveryActions,
            long recoveryTarget,
            long oakDebits,
            long charcoalCredits,
            boolean terminal
    ) {
        return new Observation(registration.operationId(), registration.executionId(),
                registration.completionReceiptId(), registration.deadlineEpochMs(),
                registration.initialAttemptId(), state, RecoveryPilotFixtures.SMELT_STEP_ID, 1,
                RecoveryPilotFixtures.SMELT_STEP_ID, 1, 1, true, false, 4L,
                reconciliation, live, deficit, recoveryActions,
                recoveryActions == 0 ? "none" : RecoveryPilotFixtures.MINE_STEP_ID,
                recoveryTarget, oakDebits, charcoalCredits, true,
                false, false, false, false, 0L, 0L,
                List.of(), List.of(), terminal, terminal);
    }

    private static Observation gatherObservation(
            Registration registration, TicketState state, boolean terminal) {
        return new Observation(registration.operationId(), registration.executionId(),
                registration.completionReceiptId(), registration.deadlineEpochMs(),
                registration.initialAttemptId(), state, RecoveryPilotFixtures.GATHER_STEP_ID, 0,
                RecoveryPilotFixtures.GATHER_STEP_ID, 0, 0, false, false, 0L,
                false, 0L, 0L, 0, "none", 0L, 0L, 0L, false,
                true, true, true, false, 0L, 0L,
                List.of(), List.of(), terminal, terminal);
    }

    private static Observation farmObservation(
            Registration registration,
            TicketState state,
            long settledMutationUnits,
            List<UUID> settledEffectIds,
            List<UUID> liveVerifiedEffectIds,
            boolean terminal) {
        return new Observation(registration.operationId(), registration.executionId(),
                registration.completionReceiptId(), registration.deadlineEpochMs(),
                registration.initialAttemptId(), state, RecoveryPilotFixtures.FARM_STEP_ID, 0,
                RecoveryPilotFixtures.FARM_STEP_ID, 0, 0, false, false, 0L,
                false, 0L, 0L, 0, "none", 0L, 0L, 0L, false,
                false, false, false, true, registration.expectedFarmCenter(),
                settledMutationUnits, settledEffectIds, liveVerifiedEffectIds, terminal, terminal);
    }

    private static PilotResult assertPassed(RecoveryPilotRuntime runtime, Registration registration) {
        PilotResult result = runtime.result(registration.operationId()).orElseThrow();
        check(result.state() == PilotResultState.PASSED && result.failure() == PilotFailure.NONE,
                registration.fixture() + " pilot did not pass: " + result.failure());
        check(result.assertions().stream().allMatch(
                        value -> value.status() == PilotAssertionStatus.PASS),
                registration.fixture() + " pilot retained an incomplete assertion");
        return result;
    }

    private static PilotAssertion assertion(PilotResult result, PilotAssertionCode code) {
        return result.assertions().stream().filter(value -> value.code() == code)
                .findFirst().orElseThrow();
    }

    private static UUID id(long value) { return new UUID(0x7000_0000_0000_0000L, value); }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Harness(RecoveryPilotRuntime runtime, FakeControl control) {}

    private static final class FakeControl implements RecoveryPilotRuntime.Control {
        private final Map<UUID, Observation> observations = new HashMap<>();
        private final List<ControlRequest> requests = new ArrayList<>();

        @Override public Optional<Observation> observationForAttempt(UUID attemptId) {
            return Optional.ofNullable(observations.get(attemptId));
        }

        @Override public boolean closeGateAndRequestControlledInterrupt(ControlRequest request) {
            requests.add(request);
            return true;
        }
    }
}
