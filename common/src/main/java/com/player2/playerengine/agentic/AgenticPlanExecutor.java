package com.player2.playerengine.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.AgenticRunRegistry.AgenticRunState;
import com.player2.playerengine.agentic.elliegps.WaypointAutoRegistrar;
import com.player2.playerengine.agentic.steps.SmeltStepFactory;
import com.player2.playerengine.agentic.resume.MinecraftRecoveryStepContractEnvironment;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.RecoveryBudgetPolicy;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager;
import com.player2.playerengine.agentic.resume.protocol.RecoveryProtocolRegistry;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.IStepExecutorAdapter;
import com.player2.playerengine.executor.StepExecution;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.farming.FarmFeedback;
import com.player2.playerengine.tasks.farming.FarmTaskOutcome;
import com.player2.playerengine.tasks.farming.SetupFarmTask;
import com.player2.playerengine.tasks.farming.SugarCaneDurablePreflightTask;
import com.player2.playerengine.tasks.farming.FarmTaskReason;
import com.player2.playerengine.tasks.farming.HarvestFarmOutcome;
import com.player2.playerengine.tasks.farming.HarvestFarmTask;
import com.player2.playerengine.tasks.farming.PlantFarmFeedback;
import com.player2.playerengine.tasks.farming.PlantFarmOutcome;
import com.player2.playerengine.tasks.farming.PlantFarmTask;
import com.player2.playerengine.player2api.AiConversationFeedback;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.minecraft.network.chat.Component;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Sequential agentic plan executor using {@code runUserTaskTracked} (C1). */
public final class AgenticPlanExecutor {

    private static final Logger LOGGER = LogManager.getLogger(AgenticPlanExecutor.class);
    private static final AgenticStepFactoryRegistry REGISTRY = new AgenticStepFactoryRegistry();

    private AgenticPlanExecutor() {}

    public static AgenticRunHandle start(
            AgenticGoalRequest request,
            AgenticPlan plan,
            PlayerEngineController controller,
            String planningSource,
            BiConsumer<Boolean, String> onTerminal) {
        return start(request, plan, controller, planningSource,
                (success, message, route) -> {
                    if (onTerminal != null) onTerminal.accept(success, message);
                });
    }

    public static AgenticRunHandle start(
            AgenticGoalRequest request,
            AgenticPlan plan,
            PlayerEngineController controller,
            String planningSource,
            RoutedTerminalCallback onTerminal) {
        // A run key is durable correlation identity, not a UI abbreviation. Keep the complete
        // collision-resistant UUID; status renderers may abbreviate it at display time.
        long acceptedEpochMs = System.currentTimeMillis();
        RecoveryBudgetPolicy.FrozenBudget frozenBudget = RecoveryBudgetPolicy.freeze(plan, acceptedEpochMs);
        RecoveryContractCompiler.CompilationRequest compilationRequest =
                RecoveryContractCompiler.CompilationRequest.create(
                        frozenBudget.hardDeadlineEpochMs(),
                        frozenBudget.originalActiveTickBudget(), RecoverySchema.MAX_STEPS);
        if (SugarCaneDurablePreflightTask.requiresPreflight(plan)) {
            return startCanePreflight(plan, controller, planningSource, onTerminal,
                    frozenBudget, compilationRequest);
        }
        RecoveryContractCompiler.CompilationResult compilation = new RecoveryContractCompiler(
                REGISTRY.createRecoveryContractRegistry(
                        new MinecraftRecoveryStepContractEnvironment(controller)),
                RecoveryProtocolRegistry.standard()).compile(plan, compilationRequest);
        // Only one saved plan at a time: a plan that takes over from one runs unsaved, and replaces it like any other job.
        boolean saved = compilation.eligible() && canBeSaved(plan)
                && !TaskChainRecoveryRuntimeManager.hasSavedPlan(controller);
        String runId = saved
                ? compilation.snapshot().operationId().toString() : UUID.randomUUID().toString();
        AgenticRunState state = new AgenticRunState(runId, plan.goalSummary(), planningSource);
        UUID botUuid = controller.getEntity().getUUID();
        AgenticRunRegistry.register(botUuid, state);
        AgenticExecutionContext context = new AgenticExecutionContext(controller, state);
        if (saved) {
            var server = controller.getWorld().getServer();
            boolean accepted = server != null && TaskChainRecoveryRuntimeManager.forServer(server).accept(
                    controller, plan, context, compilation.snapshot(), frozenBudget,
                    (success, message) -> onTerminal.accept(success, message, durableRoute(controller, success)));
            if (!accepted) {
                state.terminal("failed", "durable_accept_rejected");
                finishOnServer(controller, (success, message) -> onTerminal.accept(
                        success, message, CompletionRoute.DURABLE_OUTBOX),
                        false, "durable_accept_rejected");
            }
            return new AgenticRunHandle(runId, state);
        }
        // WS5 plan-time pre-seed (the load-bearing forward-reservation step): BEFORE any step runs,
        // reserve every not-yet-run step's resolvable inputs into the chain ledger so an earlier
        // step cannot cannibalize a later step's input (e.g. a smelt step's FuelPlanner burning an
        // item a later step needs). Forward reservation is what keeps the reservation alive long
        // enough for the earlier step to be blocked. Each step releases its OWN reservation at
        // step-start (see runStep). Skipped-pre-seed steps degrade to "no forward protection for
        // that one step", never crash.
        preSeedReservations(plan, controller, context);
        runStep(0, plan, controller, context,
                (success, message) -> onTerminal.accept(success, message, CompletionRoute.LEGACY_GENERIC));
        return new AgenticRunHandle(runId, state);
    }

    /**
     * A plan that smelts runs unsaved. A saved smelting step cannot be completed: its contract claims the input and the
     * fuel, while its recovery bridge accepts one input only, so the end of the step would never be recorded.
     */
    static boolean canBeSaved(AgenticPlan plan) {
        return plan.steps().stream().noneMatch(step -> AgenticSchemas.STEP_SMELT_ITEMS.equals(step.kind()));
    }

    /**
     * The outbox tells how a durable run ended, except to the command itself while the chain cancels the run: then the
     * command ends as cancelled, on the route that knows this.
     */
    private static CompletionRoute durableRoute(PlayerEngineController controller, boolean success) {
        var context = controller.getUserTaskChain().currentCompletionContext();
        return !success && context != null && context.cancellationReason() != null
                ? CompletionRoute.LEGACY_GENERIC : CompletionRoute.DURABLE_OUTBOX;
    }

    private static AgenticRunHandle startCanePreflight(
            AgenticPlan plan, PlayerEngineController controller, String planningSource,
            RoutedTerminalCallback onTerminal, RecoveryBudgetPolicy.FrozenBudget budget,
            RecoveryContractCompiler.CompilationRequest request) {
        String runId = request.operationId().toString();
        UUID botUuid = controller.getEntity().getUUID();
        AgenticRunState state = new AgenticRunState(runId, plan.goalSummary(), planningSource);
        AgenticRunRegistry.register(botUuid, state);
        SugarCaneDurablePreflightTask preflight = new SugarCaneDurablePreflightTask(plan,
                controller.getEntity().blockPosition().below(),
                controller.getWorld().dimension().location().toString(), budget.hardDeadlineEpochMs());
        String preflightId = "cane_preflight_" + runId;
        Runnable completion = canePreflightCompletionCallback(preflight, preflightId, botUuid, state,
                controller.getStepExecutorAdapter(), controller.getUserTaskChain()::rejectsReentrantTrackedSubmission,
                budget, request, new RecoveryContractCompiler(REGISTRY.createRecoveryContractRegistry(
                        new MinecraftRecoveryStepContractEnvironment(controller)), RecoveryProtocolRegistry.standard()),
                (frozenPlan, snapshot, remainingBudget, terminal) -> {
                    var server = controller.getWorld().getServer();
                    return server != null && TaskChainRecoveryRuntimeManager.forServer(server).accept(
                            controller, frozenPlan, new AgenticExecutionContext(controller, state),
                            snapshot, remainingBudget, terminal);
                }, player -> controller.reportAgenticProgress(player, true),
                (success, message, route) -> onTerminal.accept(success, message,
                        route == CompletionRoute.DURABLE_OUTBOX ? durableRoute(controller, success) : route),
                System::currentTimeMillis);
        controller.runUserTaskTracked(preflightId, "cane_site_preflight", preflight, RollbackPolicy.NONE, completion);
        return new AgenticRunHandle(runId, state);
    }

    /** Admission is the external persistence boundary; acceptance transfers terminal ownership. */
    @FunctionalInterface
    public interface CaneDurableAcceptor {
        boolean accept(AgenticPlan plan, DurableChainSnapshot snapshot, RecoveryBudgetPolicy.FrozenBudget budget,
                BiConsumer<Boolean, String> terminal);
    }

    /**
     * The live tracked callback, also composed with the detached adapter harness by deterministic tests.
     * Only server IO (admission, player delivery and clock) is substituted by that harness; executor
     * ownership, registry fences, compilation, budget transfer and completion claims remain production.
     */
    public static Runnable canePreflightCompletionCallback(
            SugarCaneDurablePreflightTask preflight, String preflightId, UUID botUuid, AgenticRunState state,
            IStepExecutorAdapter executor, BooleanSupplier rejectsReentrantSubmission,
            RecoveryBudgetPolicy.FrozenBudget budget, RecoveryContractCompiler.CompilationRequest request,
            RecoveryContractCompiler compiler, CaneDurableAcceptor accept,
            Consumer<Component> reportPlayer, RoutedTerminalCallback onTerminal, LongSupplier clock) {
        return () -> {
            boolean trackedSucceeded = executor instanceof TaskStepExecutorAdapter adapter
                    && adapter.getLastCompletedExecution().filter(e -> preflightId.equals(e.getStepId())
                            && e.getState() == StepState.SUCCEEDED).isPresent()
                    && adapter.getActiveExecution().filter(e -> preflightId.equals(e.getStepId())).isPresent()
                    && !rejectsReentrantSubmission.getAsBoolean();
            boolean ownsRun = AgenticRunRegistry.get(botUuid).orElse(null) == state;
            var completion = preflight.claimCompletion(trackedSucceeded, ownsRun);
            if (completion == SugarCaneDurablePreflightTask.Completion.DUPLICATE) return;
            if (completion != SugarCaneDurablePreflightTask.Completion.COMPILE) {
                finishCanePreflightFailure(botUuid, state, reportPlayer, onTerminal, preflight.reason());
                return;
            }
            long remainingTicks = budget.originalActiveTickBudget() - preflight.consumedActiveTicks();
            if (remainingTicks <= 0 || clock.getAsLong() >= budget.hardDeadlineEpochMs()) {
                finishCanePreflightFailure(botUuid, state, reportPlayer, onTerminal, FarmTaskReason.SETUP_TIMEOUT);
                return;
            }
            AgenticPlan frozenPlan = preflight.frozenPlan();
            var frozenRequest = preflight.remainingRequest(request);
            var remainingBudget = new RecoveryBudgetPolicy.FrozenBudget(budget.acceptedEpochMs(),
                    budget.hardDeadlineEpochMs(), frozenRequest.originalActiveTickBudget());
            var compilation = compiler.compile(frozenPlan, frozenRequest);
            if (!compilation.eligible()) {
                // Automatic cane must never escape to the non-durable path after site selection.
                finishCanePreflightFailure(botUuid, state, reportPlayer, onTerminal, FarmTaskReason.INTERNAL_CONTRACT_FAILURE);
                return;
            }
            boolean accepted = accept.accept(frozenPlan, compilation.snapshot(), remainingBudget,
                    (success, message) -> {
                        if (onTerminal != null) onTerminal.accept(success, message, CompletionRoute.DURABLE_OUTBOX);
                    });
            if (!accepted) {
                finishCanePreflightFailure(botUuid, state, reportPlayer, onTerminal, FarmTaskReason.STORE_UNAVAILABLE);
            }
            // Once accepted, only the durable runtime owns mutations and terminal completion.
        };
    }

    private static void finishCanePreflightFailure(UUID botUuid, AgenticRunState state,
            Consumer<Component> reportPlayer, RoutedTerminalCallback onTerminal, FarmTaskReason reason) {
        String model = FarmFeedback.canePreflightModel(reason);
        reportPlayer.accept(FarmFeedback.canePreflightPlayer(reason));
        state.terminal("failed", model);
        // A superseded preflight must resolve its caller without clearing the replacement run.
        if (AgenticRunRegistry.get(botUuid).orElse(null) == state) AgenticRunRegistry.clear(botUuid);
        if (onTerminal != null) onTerminal.accept(false, model, CompletionRoute.LEGACY_GENERIC);
    }

    @FunctionalInterface
    public interface RoutedTerminalCallback {
        void accept(boolean success, String message, CompletionRoute route);
    }

    public enum CompletionRoute { LEGACY_GENERIC, DURABLE_OUTBOX }

    /**
     * Reserves every step's plan-time-resolvable inputs into the chain ledger, keyed by item.
     * Per-kind derivation (resolves OQ#9):
     * <ul>
     *   <li><b>smelt</b> — the {@code smelt_items} input item + count, derived via
     *       {@link SmeltStepFactory#forwardReservation} so the pre-seed and the actual draw never
     *       drift. Reserves the INPUT only; fuel is chosen at load time by {@code FuelPlanner} and is
     *       protected at consult time, never pre-seeded.</li>
     *   <li><b>smith</b> — the template/base/addition roles are NOT enumerable at plan time (they
     *       require a live recipe resolution that only happens inside {@code SmithDeferredTask}); only
     *       the output item is known here. Pre-seed is SKIPPED for smith (documented residual bound,
     *       OQ#10); WS3's reserve-at-removal belt-and-suspenders still protects the same-tick window.</li>
     *   <li><b>craft</b> — there is no first-class {@code craft_*} agentic step kind; craft macros run
     *       embedded inside resolve_storage_chest / label_chest steps and the resolver's own
     *       {@code freeCount} ledger floor + per-pass enumeration self-correct at run time. Nothing to
     *       pre-seed here.</li>
     * </ul>
     * The grant is clamped by {@code MaterialReservationService.reserve} to genuinely-free stock, so a
     * pre-seed can only ever lower perceived free — never over-reserve beyond what is held.
     */
    private static void preSeedReservations(
            AgenticPlan plan, PlayerEngineController controller, AgenticExecutionContext context) {
        MaterialReservationService ledger = context.reservations();
        for (AgenticStepSpec step : plan.steps()) {
            if (step == null || step.kind() == null) {
                continue;
            }
            if (AgenticSchemas.STEP_SMELT_ITEMS.equals(step.kind())) {
                SmeltStepFactory.forwardReservation(step, context).ifPresent(
                        res -> ledger.reserve(controller, res.input(), res.count()));
            }
            // smith / craft / non-material steps: no plan-time-enumerable input — skip (see Javadoc).
        }
    }

    /**
     * Releases step {@code index}'s OWN forward reservation just before it runs, so its consult sees
     * its own inputs as free while steps {@code index+1..} stay reserved (and protected from this
     * step's incidental draws). Mirrors the per-kind derivation in {@link #preSeedReservations};
     * only smelt was pre-seeded, so only smelt has anything to release here.
     */
    private static void releaseOwnForwardReservation(
            int index, AgenticPlan plan, AgenticExecutionContext context) {
        AgenticStepSpec step = plan.steps().get(index);
        if (AgenticSchemas.STEP_SMELT_ITEMS.equals(step.kind())) {
            SmeltStepFactory.forwardReservation(step, context).ifPresent(
                    res -> context.reservations().release(res.input(), res.count()));
        }
    }

    private static void runStep(
            int index,
            AgenticPlan plan,
            PlayerEngineController mod,
            AgenticExecutionContext context,
            BiConsumer<Boolean, String> onTerminal) {
        if (index >= plan.steps().size()) {
            String summary = AgenticDegradationSummary.forModel(context.runState());
            context.runState().terminal("succeeded", "Plan complete.");
            LOGGER.info("[Agentic] run {} succeeded", context.runState().toSnapshot().runId());
            // WS5 teardown: drop all chain reservations on the success terminal so none leaks into a
            // later run. (finishOnServer takes mod, not context, so the clear is done here where
            // context is in scope.)
            finishAfterMaterialCleanup(context, mod, onTerminal, true, summary);
            return;
        }
        AgenticStepSpec step = plan.steps().get(index);
        context.runState().setActiveStep(index, step.kind());
        // WS5 per-step self-release: release THIS step's own forward reservation before it runs, so
        // its consult sees its own inputs as free; steps index+1.. stay reserved and protected from
        // this step's incidental draws (the create-vs-release boundary that closes the cross-step bug).
        releaseOwnForwardReservation(index, plan, context);
        Optional<Task> taskOpt = REGISTRY.createTask(step, context);
        if (taskOpt.isEmpty()) {
            String message = "Unknown or unsupported step: " + step.kind();
            context.runState().terminal("failed", message);
            LOGGER.warn("[Agentic] unknown step kind {}", step.kind());
            // WS5 teardown: drop all chain reservations on the unknown-step terminal.
            finishAfterMaterialCleanup(context, mod, onTerminal, false, message);
            return;
        }
        Task task = taskOpt.get();
        StepExecution installed = mod.runUserTaskTracked(step.id(), step.kind(), task, RollbackPolicy.NONE, () -> {
            boolean succeeded = false;
            StopReason cancelled = null;
            if (mod.getStepExecutorAdapter() instanceof TaskStepExecutorAdapter adapter) {
                Optional<StepExecution> ended = adapter.getLastCompletedExecution();
                succeeded = ended.map(e -> e.getState() == StepState.SUCCEEDED).orElse(false);
                cancelled = ended.map(StepExecution::cancellation).orElse(null);
            }
            if (cancelled != null) {
                finishCancelled(cancelled, context, mod, onTerminal);
                return;
            }
            if (!succeeded) {
                // Surface the step kind AND the specific reason the failed step recorded into run
                // state (e.g. resolve_storage_chest -> "could_not_obtain_chest_materials"), so the
                // NPC model sees an actionable cause rather than a bare "step failed".
                String reason = context.runState().progressForKind(step.kind());
                String message;
                if (task instanceof SetupFarmTask farmTask) {
                    FarmTaskOutcome outcome = farmTask.outcome();
                    message = FarmFeedback.setupModel(outcome);
                    mod.reportAgenticProgress(FarmFeedback.setupPlayer(outcome), true);
                } else if (task instanceof HarvestFarmTask harvestTask) {
                    HarvestFarmOutcome outcome = harvestTask.outcome();
                    message = FarmFeedback.harvestModel(outcome);
                    mod.reportAgenticProgress(FarmFeedback.harvestPlayer(outcome), true);
                } else if (task instanceof PlantFarmTask plantTask) {
                    PlantFarmOutcome outcome = plantTask.outcome();
                    message = PlantFarmFeedback.model(outcome);
                    mod.reportAgenticProgress(PlantFarmFeedback.player(outcome), true);
                } else {
                    // For the model and the log only. The player has a line already: from the task in its own
                    // words, or from the step executor when the task stopped without a reason.
                    message = (reason != null && !reason.isBlank())
                            ? step.kind() + ": " + reason
                            : "Step failed: " + step.kind();
                }
                // The player lines above come BEFORE terminal("failed", ...): after it the post-terminal guard in
                // reportAgenticProgress's callers would suppress them.
                context.runState().terminal("failed", message);
                LOGGER.warn("[Agentic] step {} failed: {}", step.kind(), message);
                // WS5 teardown: drop all chain reservations on the step-failure terminal so none
                // leaks into a later run (covers mid-chain abort/fail, not just clean success).
                finishAfterMaterialCleanup(context, mod, onTerminal, false, message);
                return;
            }
            if (task instanceof SetupFarmTask farmTask) {
                FarmTaskOutcome outcome = farmTask.outcome();
                String modelFeedback = FarmFeedback.setupModel(outcome);
                context.runState().setFarmProgress(modelFeedback);
                mod.reportAgenticProgress(FarmFeedback.setupPlayer(outcome), true);
            } else if (task instanceof HarvestFarmTask harvestTask) {
                HarvestFarmOutcome outcome = harvestTask.outcome();
                String modelFeedback = FarmFeedback.harvestModel(outcome);
                context.runState().setFarmProgress(modelFeedback);
                mod.reportAgenticProgress(FarmFeedback.harvestPlayer(outcome), true);
            } else if (task instanceof PlantFarmTask plantTask) {
                PlantFarmOutcome outcome = plantTask.outcome();
                String modelFeedback = PlantFarmFeedback.model(outcome);
                context.runState().setFarmProgress(modelFeedback);
                mod.reportAgenticProgress(PlantFarmFeedback.player(outcome), true);
            }
            // Post-deposit auto-registration hook (C5 / Decision 9): best-effort, synchronous-cheap,
            // never fails or delays the run. Wrapped in WaypointAutoRegistrar's own catch-all.
            if (AgenticSchemas.STEP_DEPOSIT_ITEMS.equals(step.kind())) {
                WaypointAutoRegistrar.afterDeposit(context, mod);
            }
            runStep(index + 1, plan, mod, context, onTerminal);
        });
        installed.beforeCancel(() -> context.runState().terminal("cancelled", "cancelled"));
    }

    /**
     * A stop or another job ended the plan. The caller hears it at once, while the chain still knows that this is a
     * cancellation, so that the command ends as cancelled and not as failed.
     */
    private static void finishCancelled(StopReason reason, AgenticExecutionContext context,
            PlayerEngineController mod, BiConsumer<Boolean, String> onTerminal) {
        AgenticRunState state = context.runState();
        state.terminal("cancelled", "cancelled");
        LOGGER.info("[Agentic] run {} was cancelled: {}", state.toSnapshot().runId(), reason);
        // The player who said stop, left or sent the companion away has the answer to that already.
        if (!state.autonomyRun().dropped() && reason != StopReason.CANCELLED_DISCONNECT
                && reason != StopReason.CANCELLED_RESPAWN) {
            mod.reportAgenticProgress(Component.translatable("message.playerengine.recovery.cancelled"), true);
        }
        if (!materialsReleased(context, mod)) return;
        UUID botUuid = mod.getEntity().getUUID();
        // The plan that replaces this one has registered its own run already.
        if (AgenticRunRegistry.get(botUuid).orElse(null) == state) AgenticRunRegistry.clear(botUuid);
        if (onTerminal != null) onTerminal.accept(false, "cancelled");
    }

    private static void finishOnServer(
            PlayerEngineController mod,
            BiConsumer<Boolean, String> onTerminal,
            boolean success,
            String message) {
        Runnable wrapped = () -> {
            AgenticRunRegistry.clear(mod.getEntity().getUUID());
            if (onTerminal != null) {
                onTerminal.accept(success, message);
            }
        };
        if (mod.getPlayer().getServer() != null) {
            mod.getPlayer().getServer().execute(wrapped);
        } else {
            wrapped.run();
        }
    }

    private static void finishAfterMaterialCleanup(
            AgenticExecutionContext context,
            PlayerEngineController mod,
            BiConsumer<Boolean, String> onTerminal,
            boolean success,
            String message
    ) {
        if (materialsReleased(context, mod)) finishOnServer(mod, onTerminal, success, message);
    }

    /** @return false when the end of the run waits for its material claims */
    private static boolean materialsReleased(AgenticExecutionContext context, PlayerEngineController mod) {
        AgenticExecutionMemory.MaterialCleanupResult cleanup =
                context.memory().clearMaterialReservations();
        if (cleanup.complete()) return true;
        UUID operationId = context.memory().materialReservationOperationId().orElse(null);
        var server = mod.getWorld() == null ? null : mod.getWorld().getServer();
        if (TaskChainRecoveryRuntimeManager.retainsOperation(server, operationId)) {
            // The retained manager polls PENDING/REJECTED cleanup and owns the exact-once callback.
            return false;
        }
        // This is an invariant breach: retain authority and withhold completion rather than silently
        // clearing claims or reporting success without a durable release acknowledgement.
        LOGGER.error("[Agentic] terminal claim cleanup is not manager-owned: status={} reason={}",
                cleanup.status(), cleanup.reasonToken());
        mod.reportAgenticProgress(Component.translatable(
                "message.playerengine.recovery.claim_release_blocked"), true);
        AiConversationFeedback.deferInfo(mod,
                "Task completion is blocked because durable resource claims could not be released safely; do not claim completion yet.");
        return false;
    }
}
