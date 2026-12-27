package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticPlanExecutor;
import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.*;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.TaskStepExecutorAdapterSelfTest.ChainPreflightHarness;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;

/** Deterministic production-planner/compiler and preflight lifecycle regressions. */
public final class SugarCaneDurablePreflightTaskSelfTest {
    private static final BlockPos ANCHOR = new BlockPos(0, 64, 0);
    private static final String DIMENSION = "minecraft:overworld";
    private SugarCaneDurablePreflightTaskSelfTest() {}

    public static void runAll() {
        automaticSourceCompilesWithoutMutatingTheWirePlan();
        cancellationAndReplacementCannotCompileOrCompleteTwice();
        transientPauseRetainsCursorAndDeadline();
        unavailableAndInvalidSequencesFailClosed();
        productionCallbackOwnsAdmissionAndTerminalDelivery();
        coldDarkAutomaticSiteReportsFreezeReasonToBothAudiences();
    }

    /** M4: the freeze refusal is named, and reaches the player (keyed) and the model (with the fix). */
    private static void coldDarkAutomaticSiteReportsFreezeReasonToBothAudiences() {
        ReadOnlyWorld warm = new ReadOnlyWorld();
        drive(task(automatic(), warm), warm);
        ReadOnlyWorld cold = new ReadOnlyWorld();
        cold.cold = true;
        SugarCaneDurablePreflightTask task = task(automatic(), cold);
        driveToTerminal(task, cold);
        check(!task.isSuccessful() && task.reason() == FarmTaskReason.NO_SITE_FREEZE_RISK,
                "same site in a cold dark spot is refused with the freeze reason, not the generic one");
        check(FarmFeedback.canePreflightModel(task.reason()).contains("torch")
                        && FarmFeedback.canePreflightPlayer(task.reason()) != null,
                "player and model both get the cold-site reason and its fix");
        ReadOnlyWorld lit = new ReadOnlyWorld();
        lit.cold = true;
        SugarCaneDurablePreflightTask carried = new SugarCaneDurablePreflightTask(automatic(), ANCHOR,
                DIMENSION, 10_000L, () -> 1L, SugarCaneSitePlanner.auto(lit, ANCHOR, true));
        driveToTerminal(carried, lit);
        check(carried.isSuccessful() && carried.reason() == FarmTaskReason.NONE,
                "flat cold site with open corners is accepted when a light is carried");
    }

    private static AgenticPlan automatic() {
        return new AgenticPlan(AgenticSchemas.PLAN_SCHEMA_VERSION, "cane", List.of(
                new AgenticStepSpec("cane", AgenticSchemas.STEP_SETUP_FARM,
                        Map.of("kind", "sugar_cane"), "farm")), null);
    }

    private static SugarCaneDurablePreflightTask task(AgenticPlan plan, ReadOnlyWorld view) {
        return new SugarCaneDurablePreflightTask(plan, ANCHOR, DIMENSION, 10_000L,
                () -> 1L, SugarCaneSitePlanner.auto(view, ANCHOR));
    }

    private static void automaticSourceCompilesWithoutMutatingTheWirePlan() {
        AgenticPlan wire = automatic();
        ReadOnlyWorld view = new ReadOnlyWorld();
        SugarCaneDurablePreflightTask preflight = task(wire, view);
        var compiler = new RecoveryContractCompiler(PilotRecoveryStepContracts.create(environment()),
                RecoveryProtocolRegistry.standard());
        var request = RecoveryContractCompiler.CompilationRequest.create(10_000L, 2_000L, 64);
        check(!compiler.compile(wire, request).eligible(), "unselected source cannot compile");
        drive(preflight, view);
        check(preflight.consumedActiveTicks() > 1, "automatic search is spread over real tick partitions");
        check(preflight.claimCompletion(true, true) == SugarCaneDurablePreflightTask.Completion.COMPILE,
                "owned successful tracked preflight can compile");
        AgenticPlan frozen = preflight.frozenPlan();
        check(wire.steps().get(0).args().equals(Map.of("kind", "sugar_cane")), "wire args remain unchanged");
        Map<String, String> args = frozen.steps().get(0).args();
        BlockPos selected = new BlockPos(Integer.parseInt(args.get("x")), Integer.parseInt(args.get("y")),
                Integer.parseInt(args.get("z")));
        check(!selected.equals(ANCHOR), "automatic search must not substitute the unsafe exact bot anchor");
        long remaining = request.originalActiveTickBudget() - preflight.consumedActiveTicks();
        var after = preflight.remainingRequest(request);
        var result = compiler.compile(frozen, after);
        check(result.eligible(), "selected coordinate-less cane request becomes durable eligible");
        var snapshot = result.snapshot();
        var target = snapshot.steps().get(0).worldEffects().get(0).target();
        check(target.x() == selected.getX() && target.y() == selected.getY() && target.z() == selected.getZ(),
                "same selected source is the immutable world effect target");
        check(snapshot.operationId().equals(request.operationId()), "handoff preserves operation identity");
        check(snapshot.hardDeadlineEpochMs() == request.hardDeadlineEpochMs()
                        && snapshot.originalActiveTickBudget() == remaining,
                "handoff preserves deadline and charges preflight ticks");
        check(preflight.claimCompletion(true, true) == SugarCaneDurablePreflightTask.Completion.DUPLICATE,
                "a second callback cannot compile or finish again");
    }

    private static void cancellationAndReplacementCannotCompileOrCompleteTwice() {
        ReadOnlyWorld view = new ReadOnlyWorld();
        SugarCaneDurablePreflightTask cancelled = task(automatic(), view);
        cancelled.reset();
        cancelled.stop(); // Exercise assigned-before-first-tick terminal abandonment in Task itself.
        cancelled.onStart();
        cancelled.onTick();
        check(view.reads == 0, "cancel-before-start performs no world reads or actions");
        check(cancelled.claimCompletion(false, true) == SugarCaneDurablePreflightTask.Completion.FAIL
                        && cancelled.reason() == FarmTaskReason.CANCELLED_OPERATOR,
                "cancel-before-start resolves one failure");
        check(cancelled.claimCompletion(false, true) == SugarCaneDurablePreflightTask.Completion.DUPLICATE,
                "cancel completion is exact once");

        SugarCaneDurablePreflightTask mid = task(automatic(), view);
        mid.onTick();
        mid.onStop(null);
        int readsAtCancel = view.reads;
        mid.onTick();
        check(view.reads == readsAtCancel && !mid.isSuccessful(), "mid-search cancellation never resumes reads");

    }

    /** Exercises the callback installed by startCanePreflight through the real adapter tracker. */
    private static void productionCallbackOwnsAdmissionAndTerminalDelivery() {
        try (CallbackFixture success = new CallbackFixture(true, true)) {
            success.finish(StepState.SUCCEEDED, "task_finished_successfully");
            check(success.acceptCalls == 1 && success.terminalCalls == 0 && success.playerCalls == 0,
                    "successful real adapter callback transfers ownership without premature terminal delivery");
            check(success.adapter.getLastCompletedExecution().orElseThrow() == success.execution,
                    "callback reads the actual adapter terminal execution");
            success.repeatCompletion();
            check(success.acceptCalls == 1, "duplicate callback cannot accept another durable operation");
            success.durableTerminal.accept(true, "durable complete");
            check(success.terminalCalls == 1 && success.terminalSuccess
                            && success.route == AgenticPlanExecutor.CompletionRoute.DURABLE_OUTBOX,
                    "accepted runtime callback alone supplies durable terminal route");
        }
        try (CallbackFixture cancelled = new CallbackFixture(true, true)) {
            cancelled.finish(StepState.FAILED, "CANCELLED_OPERATOR");
            cancelled.repeatCompletion();
            cancelled.assertFailedOnce(FarmTaskReason.CANCELLED_OPERATOR, 0);
            check(AgenticRunRegistry.get(cancelled.bot).isEmpty(), "cancel clears only the owned run");
        }
        try (CallbackFixture replaced = new CallbackFixture(true, true)) {
            var replacement = new AgenticRunRegistry.AgenticRunState("replacement", "new goal", "fixture");
            AgenticRunRegistry.register(replaced.bot, replacement);
            // Even an unreaped successful old task cannot admit after its run was replaced.
            replaced.finish(StepState.SUCCEEDED, "preserved_unreaped_success");
            replaced.repeatCompletion();
            replaced.assertFailedOnce(FarmTaskReason.CANCELLED_OPERATOR, 0);
            check(AgenticRunRegistry.get(replaced.bot).orElseThrow() == replacement,
                    "old terminal delivery cannot clear the replacement registry entry");
        }
        try (CallbackFixture rejected = new CallbackFixture(false, true)) {
            rejected.finish(StepState.SUCCEEDED, "task_finished_successfully");
            rejected.repeatCompletion();
            rejected.assertFailedOnce(FarmTaskReason.STORE_UNAVAILABLE, 1);
            check(AgenticRunRegistry.get(rejected.bot).isEmpty(), "admission rejection retires its preflight run");
        }
        try (CallbackFixture compileRejected = new CallbackFixture(true, false)) {
            compileRejected.finish(StepState.SUCCEEDED, "task_finished_successfully");
            compileRejected.repeatCompletion();
            compileRejected.assertFailedOnce(FarmTaskReason.INTERNAL_CONTRACT_FAILURE, 0);
        }
    }

    private static final class CallbackFixture implements AutoCloseable {
        final UUID bot = UUID.randomUUID();
        final SugarCaneDurablePreflightTask preflight;
        final ChainPreflightHarness adapter = new ChainPreflightHarness(() -> false);
        final StepExecution execution;
        final Runnable callback;
        int acceptCalls, terminalCalls, playerCalls;
        boolean terminalSuccess;
        String terminalMessage;
        AgenticPlanExecutor.CompletionRoute route;
        BiConsumer<Boolean, String> durableTerminal;

        CallbackFixture(boolean admissionAccepted, boolean compilerAvailable) {
            ReadOnlyWorld view = new ReadOnlyWorld();
            preflight = task(automatic(), view);
            drive(preflight, view);
            var request = RecoveryContractCompiler.CompilationRequest.create(10_000L, 2_000L, 64);
            var state = new AgenticRunRegistry.AgenticRunState(request.operationId().toString(), "cane", "fixture");
            AgenticRunRegistry.register(bot, state);
            String preflightId = "cane_preflight_" + request.operationId();
            execution = adapter.createRunningExecution(preflightId, "cane_site_preflight", "fixture_installed");
            callback = AgenticPlanExecutor.canePreflightCompletionCallback(preflight, preflightId, bot, state,
                    adapter, () -> false, new RecoveryBudgetPolicy.FrozenBudget(1L, 10_000L, 2_000L), request,
                    new RecoveryContractCompiler(PilotRecoveryStepContracts.create(environment(compilerAvailable)),
                            RecoveryProtocolRegistry.standard()),
                    (plan, snapshot, budget, terminal) -> {
                        acceptCalls++;
                        check(snapshot.operationId().equals(request.operationId()), "admission retains operation ID");
                        check(plan.steps().get(0).args().equals(preflight.frozenPlan().steps().get(0).args()),
                                "admission receives the same resolved source plan");
                        check(budget.acceptedEpochMs() == 1L && budget.hardDeadlineEpochMs() == 10_000L
                                        && budget.originalActiveTickBudget() == 2_000L - preflight.consumedActiveTicks(),
                                "production callback charges elapsed ticks and retains acceptance/deadline");
                        durableTerminal = terminal;
                        return admissionAccepted;
                    }, player -> {
                        check(player != null, "failure must supply player feedback");
                        playerCalls++;
                    }, (successful, message, completionRoute) -> {
                        terminalCalls++;
                        terminalSuccess = successful;
                        terminalMessage = message;
                        route = completionRoute;
                    }, () -> 1L);
            adapter.seedAuthoritative(execution, preflight, callback);
        }

        void finish(StepState result, String reason) {
            adapter.finishAuthoritativeOutcome(execution, result, reason);
        }

        void repeatCompletion() {
            adapter.repeatCapturedCompletion(); // Actual adapter once-wrapper delivered a second time.
            callback.run(); // The production continuation also rejects an independent stale invocation.
        }

        void assertFailedOnce(FarmTaskReason reason, int expectedAdmissions) {
            check(acceptCalls == expectedAdmissions && terminalCalls == 1 && playerCalls == 1 && !terminalSuccess
                            && route == AgenticPlanExecutor.CompletionRoute.LEGACY_GENERIC
                            && FarmFeedback.canePreflightModel(reason).equals(terminalMessage),
                    "failure delivers once to both audiences without a legacy execution fallback: " + reason);
        }

        public void close() { AgenticRunRegistry.clear(bot); }
    }

    private static void transientPauseRetainsCursorAndDeadline() {
        ReadOnlyWorld view = new ReadOnlyWorld();
        long[] now = {1L};
        SugarCaneDurablePreflightTask preflight = new SugarCaneDurablePreflightTask(
                automatic(), ANCHOR, DIMENSION, 100L, () -> now[0], SugarCaneSitePlanner.auto(view, ANCHOR));
        preflight.onTick();
        check(preflight.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN),
                "read-only preflight can retain its bounded cursor");
        preflight.onStart();
        preflight.onTick();
        check(preflight.consumedActiveTicks() == 2, "resume does not reset the active counter");
        now[0] = 100L;
        int previous = view.reads;
        preflight.onTick();
        check(preflight.reason() == FarmTaskReason.SETUP_TIMEOUT && view.reads == previous,
                "suspension cannot reset the original wall deadline");
    }

    private static void unavailableAndInvalidSequencesFailClosed() {
        ReadOnlyWorld unavailable = new ReadOnlyWorld();
        unavailable.available = false;
        SugarCaneDurablePreflightTask task = task(automatic(), unavailable);
        driveToTerminal(task, unavailable);
        check(!task.isSuccessful() && task.reason() == FarmTaskReason.STORE_UNAVAILABLE,
                "unavailable authority never selects a replacement site");
        AgenticStepSpec cane = automatic().steps().get(0);
        AgenticPlan multiple = new AgenticPlan(1, "invalid", List.of(cane, cane), null);
        ReadOnlyWorld view = new ReadOnlyWorld();
        SugarCaneDurablePreflightTask malformed = task(multiple, view);
        malformed.onTick();
        check(malformed.isTerminal() && !malformed.isSuccessful() && view.reads == 0,
                "multi-step bypass cannot silently change automatic anchor semantics");
        AgenticPlan partial = new AgenticPlan(1, "partial", List.of(new AgenticStepSpec("cane",
                AgenticSchemas.STEP_SETUP_FARM, Map.of("kind", "sugar_cane", "x", "1"), null)), null);
        check(task(partial, view).isTerminal(), "partial coordinates fail before selection");
        AgenticPlan ordinary = new AgenticPlan(1, "ordinary", List.of(new AgenticStepSpec("farm",
                AgenticSchemas.STEP_SETUP_FARM, Map.of(), null)), null);
        check(!SugarCaneDurablePreflightTask.requiresPreflight(ordinary), "ordinary setup path unchanged");
    }

    private static void drive(SugarCaneDurablePreflightTask task, ReadOnlyWorld view) {
        driveToTerminal(task, view);
        check(task.isSuccessful(), "fixture must select an automatic safe site: " + task.reason());
    }

    private static void driveToTerminal(SugarCaneDurablePreflightTask task, ReadOnlyWorld view) {
        for (int tick = 0; tick <= FarmPlotPolicy.SITE_SELECTION_TICKS && !task.isTerminal(); tick++) {
            int before = view.reads;
            check(task.onTick() == null, "preflight cannot return a world/inventory action child");
            check(view.reads - before <= FarmPlotPolicy.MAX_WORLD_READS_PER_TICK,
                    "production task honors per-tick read cap");
        }
        check(task.isTerminal(), "preflight is bounded by the selection watchdog");
    }

    private static RecoveryStepContractEnvironment environment() {
        return environment(true);
    }

    private static RecoveryStepContractEnvironment environment(boolean available) {
        return new RecoveryStepContractEnvironment() {
            public Optional<ResourceSelector> itemSelector(String token) { return Optional.empty(); }
            public Optional<HarvestContract> harvest(String token, long units) { return Optional.empty(); }
            public Optional<CookingContract> cooking(String token, String kind) { return Optional.empty(); }
            public Optional<ResourceSelector> finiteItems(List<String> tokens) { return Optional.empty(); }
            public Optional<FarmContract> farm(TypedValue.CoordinateValue center) {
                return available ? Optional.of(new FarmContract("a".repeat(64), "b".repeat(64))) : Optional.empty();
            }
            public String dimensionId() { return DIMENSION; }
        };
    }

    /** No mutation API exists in this production observation boundary. The exact anchor is protected. */
    private static final class ReadOnlyWorld implements FarmSiteWorldView {
        int reads;
        boolean available = true;
        boolean cold;
        public void assertServerThread() {}
        public WorldObservation observeWorld(BlockPos source) {
            reads++;
            return new WorldObservation(false, available, available, false);
        }
        public CellObservation observe(BlockPos pos) {
            reads++;
            boolean dirt = pos.getY() == ANCHOR.getY();
            boolean stone = pos.getY() < ANCHOR.getY() || pos.equals(ANCHOR.above());
            BlockKind kind = stone ? BlockKind.STONE : dirt ? BlockKind.DIRT : BlockKind.AIR;
            boolean solid = stone || dirt;
            return new CellObservation(true, true, true, kind, FluidKind.NONE, !solid, !solid,
                    false, false, false, false, solid, true, pos.equals(ANCHOR), !cold, cold ? 0 : 15,
                    "minecraft:" + (stone ? "stone" : dirt ? "dirt" : "air") + "|fixture");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
