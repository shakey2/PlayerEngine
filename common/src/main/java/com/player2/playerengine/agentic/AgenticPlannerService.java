package com.player2.playerengine.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.PlayerEngineSettings;
import com.player2.playerengine.agentic.AgenticToolContextBuilder.AgenticToolContext;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.AiTaskClass;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.retrieval.RagIndex;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Player2 PLANNING-backed planner with deterministic C2 fallbacks. */
public final class AgenticPlannerService {

    private static final Logger LOGGER = LogManager.getLogger(AgenticPlannerService.class);

    /**
     * Dedicated single-thread executor for the BLOCKING Player2 PLANNING HTTP round-trip. The
     * planning call (api.completeConversationToString(.., PLANNING)) takes 8-17s on the local
     * Player2 app and MUST NOT run on the server thread: doing so froze the integrated server for
     * the whole round-trip ("Can't keep up! Running 10869ms behind"). Mirrors the off-thread pattern
     * the conversational LLMCompleter already uses (pool-11). Daemon so it never blocks shutdown.
     */
    private static final ExecutorService PLANNER_EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "agentic-planner");
                    t.setDaemon(true);
                    return t;
                }
            });

    private AgenticPlannerService() {}

    /**
     * NON-BLOCKING entry point (issue C fix). The world-touching context build (RAG retrieval + the
     * storage/placement scans that read world state) runs SYNCHRONOUSLY on the caller's thread, which is
     * the server thread (no off-thread world access — see EntityTracker.java MINECRAFT_LOCK hazard). Only
     * the BLOCKING Player2 PLANNING HTTP round-trip + JSON parse/validate (which touch no world state)
     * run on {@link #PLANNER_EXECUTOR}. The resulting {@link AgenticPlannerOutcome} is marshalled back
     * onto the server thread before {@code onOutcome} runs, so plan acceptance and the
     * finishWithNote/finishWithError path execute on the server thread exactly as before. The
     * deterministic fallbacks, budget-denial handling, and outcome shape are identical to {@link #plan};
     * only the threading of the HTTP call changes, so failure/degradation reporting to player + model
     * (DESIGN.md §3) is preserved. The callback always fires exactly once.
     */
    public static void planAsync(PlayerEngineController mod, AgenticGoalRequest request,
                                 Consumer<AgenticPlannerOutcome> onOutcome) {
        planAsync(mod, request, null, onOutcome);
    }

    public static void planAsync(PlayerEngineController mod, AgenticGoalRequest request,
                                 RetrievalTurnHandoff inheritedRetrievalHandoff,
                                 Consumer<AgenticPlannerOutcome> onOutcome) {
        final MinecraftServer server = mod.getPlayer() != null ? mod.getPlayer().getServer() : null;
        final PlayerEngineSettings settings = mod.getModSettings();
        final String goalText = request.goalText();
        if (goalText == null || goalText.isBlank()) {
            onOutcome.accept(new AgenticPlannerOutcome(
                    AgenticPlanValidationResult.invalid(List.of("empty_goal")),
                    "rejected",
                    List.of(),
                    "Goal text is required."));
            return;
        }

        // Build the (world-reading) context here, on the server thread, before going async.
        final RetrievalTurnCoordinator retrievalTurn = beginRetrievalTurn(mod, inheritedRetrievalHandoff);
        final AgenticToolContext context = AgenticToolContextBuilder.build(
                mod, goalText, settings, retrievalTurn);
        final List<String> toolIds = context.retrievedToolIds();
        if (shouldAbortBeforeSubmission(context, retrievalTurn)) {
            onOutcome.accept(blockedRetrievalOutcome(context, toolIds, retrievalTurn));
            return;
        }

        if (!settings.isEnableAgenticPlanner()) {
            LOGGER.info("[Agentic] planner disabled; checking deterministic fallback");
            onOutcome.accept(attachRetrievalStatus(
                    tryDeterministicFallback(settings, goalText, toolIds, "planner_disabled"),
                    context, retrievalTurn));
            return;
        }

        // Only the blocking HTTP round-trip + parse/validate (no world access) run off-thread.
        // the outcome continues the dispatch of the command that asked for the plan: a run it starts belongs to that
        // command's telemetry outcome, also when a newer command was captured meanwhile (plan 3 F2, ZAR-669 S5)
        final TaskOutcomeTelemetry.Command telemetryCommand = TaskOutcomeTelemetry.currentDispatch();
        // The run of the command goes the same way, beside the telemetry: its job counts for the request that asked.
        final AutonomyRun run = AutonomyRun.current();
        final AutonomyRun payingRun = mod.currentAutonomyRun();
        final Player2APIService api = mod.getPlayer2APIService(payingRun);
        run.planningStarted();
        PLANNER_EXECUTOR.submit(() -> {
            AgenticPlannerOutcome outcome;
            try {
                outcome = run.dropped() ? stoppedOutcome()
                        : planWithContext(settings, api, goalText, context, toolIds, retrievalTurn, payingRun);
            } catch (Throwable t) {
                // Defensive: planWithContext already catches Exception and falls back, but never let a
                // thrown error strand the command without a callback (would leak a run with no terminal).
                LOGGER.warn("[Agentic] async planning failed unexpectedly: {}",
                        t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                outcome = tryDeterministicFallback(settings, goalText, toolIds, "planning_failed");
            }
            final AgenticPlannerOutcome result = attachRetrievalStatus(outcome, context, retrievalTurn);
            Runnable deliver = TaskOutcomeTelemetry.inDispatch(telemetryCommand, () -> AutonomyRun.inScope(run, () -> {
                run.planningEnded();
                // A stop came while this was being planned: no step, no ticket and no check begins.
                onOutcome.accept(run.dropped() ? stoppedOutcome() : result);
            }));
            if (server != null) {
                server.execute(deliver);
            } else {
                deliver.run();
            }
        });
    }

    /** Nobody hears this text: the end of a dropped run is reported as cancelled. */
    private static AgenticPlannerOutcome stoppedOutcome() {
        return new AgenticPlannerOutcome(AgenticPlanValidationResult.invalid(List.of("stopped")), "stopped",
                List.of(), "Planning was stopped.");
    }

    public static AgenticPlannerOutcome plan(PlayerEngineController mod, AgenticGoalRequest request) {
        return plan(mod, request, null);
    }

    public static AgenticPlannerOutcome plan(PlayerEngineController mod, AgenticGoalRequest request,
                                              RetrievalTurnHandoff inheritedRetrievalHandoff) {
        PlayerEngineSettings settings = mod.getModSettings();
        String goalText = request.goalText();
        if (goalText == null || goalText.isBlank()) {
            return new AgenticPlannerOutcome(
                    AgenticPlanValidationResult.invalid(List.of("empty_goal")),
                    "rejected",
                    List.of(),
                    "Goal text is required.");
        }

        RetrievalTurnCoordinator retrievalTurn = beginRetrievalTurn(mod, inheritedRetrievalHandoff);
        AgenticToolContext context = AgenticToolContextBuilder.build(
                mod, goalText, settings, retrievalTurn);
        List<String> toolIds = context.retrievedToolIds();
        return executeAfterRetrievalFence(context, toolIds, retrievalTurn, () -> {
            if (!settings.isEnableAgenticPlanner()) {
                LOGGER.info("[Agentic] planner disabled; checking deterministic fallback");
                return attachRetrievalStatus(
                        tryDeterministicFallback(settings, goalText, toolIds, "planner_disabled"),
                        context, retrievalTurn);
            }

            AutonomyRun payingRun = mod.currentAutonomyRun();
            return attachRetrievalStatus(
                    planWithContext(settings, mod.getPlayer2APIService(payingRun), goalText, context, toolIds,
                            retrievalTurn, payingRun),
                    context, retrievalTurn);
        });
    }

    private static RetrievalTurnCoordinator beginRetrievalTurn(
            PlayerEngineController mod, RetrievalTurnHandoff inheritedRetrievalHandoff) {
        if (inheritedRetrievalHandoff != null) {
            return RetrievalTurnCoordinator.sealed(
                    inheritedRetrievalHandoff.snapshot(), inheritedRetrievalHandoff.followsMinecraft());
        }
        if (mod == null || mod.getPlayer() == null || mod.getPlayer().getServer() == null
                || mod.getOwner() == null) return null;
        return RagIndex.beginTurn(mod.getPlayer().getServer(), mod.getOwner().getUUID());
    }

    static boolean shouldAbortBeforeSubmission(
            AgenticToolContext context, RetrievalTurnCoordinator retrievalTurn) {
        return context != null && context.hasTypedRetrievalFailure()
                && retrievalTurn != null && retrievalTurn.isSealed();
    }

    static AgenticPlannerOutcome executeAfterRetrievalFence(
            AgenticToolContext context,
            List<String> toolIds,
            RetrievalTurnCoordinator retrievalTurn,
            Supplier<AgenticPlannerOutcome> submission) {
        if (shouldAbortBeforeSubmission(context, retrievalTurn)) {
            return blockedRetrievalOutcome(context, toolIds, retrievalTurn);
        }
        if (submission == null) throw new IllegalArgumentException("submission required");
        return submission.get();
    }

    static AgenticPlannerOutcome blockedRetrievalOutcome(
            AgenticToolContext context,
            List<String> toolIds,
            RetrievalTurnCoordinator retrievalTurn) {
        String reason = context == null ? "" : context.boundedRetrievalFailureReason();
        if (reason.isEmpty()) reason = "PACK_UNAVAILABLE";
        RetrievalTurnSnapshot snapshot = retrievalTurn != null
                ? retrievalTurn.snapshot()
                : context == null ? null : context.retrievalSnapshot();
        return new AgenticPlannerOutcome(
                AgenticPlanValidationResult.invalid(List.of("retrieval_sealed_failure")),
                "retrieval_blocked",
                toolIds == null ? List.of() : List.copyOf(toolIds),
                "Command retrieval failed before agentic planning; no planner request was sent.",
                context == null ? null : context.retrievalResult(),
                snapshot,
                reason,
                context != null && context.retrievalFollowsMinecraft(),
                true);
    }

    static AgenticPlannerOutcome attachRetrievalStatus(
            AgenticPlannerOutcome outcome,
            AgenticToolContext context,
            RetrievalTurnCoordinator retrievalTurn) {
        if (outcome == null || context == null) return outcome;
        RetrievalTurnSnapshot snapshot = retrievalTurn != null
                ? retrievalTurn.snapshot()
                : context.retrievalSnapshot();
        return outcome.withRetrievalStatus(context.retrievalResult(), snapshot,
                context.boundedRetrievalFailureReason(), context.retrievalFollowsMinecraft());
    }

    /**
     * The HTTP round-trip + JSON parse/validate stage, with NO world access (safe to call off the server
     * thread). Shared by the synchronous {@link #plan} and the async {@link #planAsync}. The context must
     * already be built (on the server thread) by the caller.
     */
    private static AgenticPlannerOutcome planWithContext(
            PlayerEngineSettings settings,
            Player2APIService api,
            String goalText,
            AgenticToolContext context,
            List<String> toolIds,
            RetrievalTurnCoordinator retrievalTurn,
            AutonomyRun payingRun) {
        if (retrievalTurn != null) {
            retrievalTurn.seal();
        }
        if (!payingRun.tryPaidCall()) {
            LOGGER.info("[Agentic] call limit of the companion reached; checking deterministic fallback");
            return tryDeterministicFallback(settings, goalText, toolIds, "call_limit");
        }
        ConversationHistory history = new ConversationHistory(AgenticPlannerPrompt.systemPrompt(), null);
        history.addUserMessage(AgenticPlannerPrompt.userPrompt(goalText, context), api);

        try {
            String content = api.completeConversationToString(history, AiTaskClass.PLANNING,
                    Player2Feature.PLANNING_TASKS);
            AgenticPlan raw = AgenticPlanParser.parseOrNull(content);
            if (raw == null) {
                LOGGER.warn("[Agentic] malformed planner JSON");
                return tryDeterministicFallback(settings, goalText, toolIds, "malformed_json");
            }
            AgenticPlanValidationResult validation = AgenticPlanValidator.validate(raw, settings);
            if (!validation.valid()) {
                LOGGER.warn("[Agentic] invalid plan: {}", validation.errors());
                AgenticPlannerOutcome fallback = tryDeterministicFallback(settings, goalText, toolIds, "invalid_plan");
                if (fallback.hasExecutablePlan()) {
                    return fallback;
                }
                return new AgenticPlannerOutcome(
                        validation,
                        "model_invalid",
                        toolIds,
                        safePlanFailureMessage(goalText));
            }
            AgenticPlannerOutcome augmented = maybeAugmentWithGather(validation, context, settings, toolIds);
            if (augmented != null) {
                return augmented;
            }
            LOGGER.info("[Agentic] model plan accepted: steps={}", validation.sanitizedPlan().steps().size());
            return new AgenticPlannerOutcome(validation, "model", toolIds, null);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LOGGER.warn("[Agentic] planning call failed: {}", msg);
            if (msg.contains(StopReason.BUDGET_HARD_LIMIT.name())) {
                AgenticPlannerOutcome fallback = tryDeterministicFallback(settings, goalText, toolIds, "budget_blocked");
                if (fallback.hasExecutablePlan()) {
                    return fallback;
                }
                return new AgenticPlannerOutcome(
                        AgenticPlanValidationResult.invalid(List.of("budget_blocked")),
                        "budget_blocked",
                        toolIds,
                        "Planning is blocked by budget limits.");
            }
            return tryDeterministicFallback(settings, goalText, toolIds, "planning_failed");
        }
    }

    /**
     * Deterministic-over-model guard: a valid model plan that deposits items while the inventory
     * holds nothing depositable and drops are sitting on the ground is a guaranteed no-op (the
     * chat layer can rewrite "gather X and store it" into a lossy pure-deposit goal, so the model
     * never sees the gather intent). When the {@link AgenticWorldSnapshot} — built on the server
     * thread before planning, immutable, so safe to read here on the planner thread — shows
     * drops nearby and {@code hasDepositableItems=false}, prepend the standard settings-driven
     * gather step and revalidate. Returns the augmented outcome (source
     * {@code model_augmented_gather}), or {@code null} to accept the model plan unchanged.
     * Plans that already gather, plans without deposit_items, and runs where the bot already
     * holds depositable items are never touched; revalidation failure never degrades the
     * original valid plan.
     */
    private static AgenticPlannerOutcome maybeAugmentWithGather(
            AgenticPlanValidationResult validation,
            AgenticToolContext context,
            PlayerEngineSettings settings,
            List<String> toolIds) {
        AgenticPlan plan = validation.sanitizedPlan();
        AgenticWorldSnapshot world = context != null ? context.world() : null;
        if (plan == null || world == null) {
            return null;
        }
        boolean hasDeposit = false;
        boolean hasGather = false;
        for (AgenticStepSpec step : plan.steps()) {
            if (AgenticSchemas.STEP_DEPOSIT_ITEMS.equals(step.kind())) {
                hasDeposit = true;
            } else if (AgenticSchemas.STEP_GATHER_LOOSE_ITEMS.equals(step.kind())) {
                hasGather = true;
            }
        }
        if (!hasDeposit || hasGather
                || world.nearbyDropCount() <= 0
                || world.hasDepositableItems()) {
            return null;
        }
        List<AgenticStepSpec> steps = new java.util.ArrayList<>(plan.steps().size() + 1);
        steps.add(AgenticFallbackPlans.gatherStep(settings));
        steps.addAll(plan.steps());
        AgenticPlan augmentedPlan = new AgenticPlan(
                plan.schemaVersion(),
                plan.goalSummary(),
                List.copyOf(steps),
                plan.plannerNote());
        AgenticPlanValidationResult revalidation = AgenticPlanValidator.validate(augmentedPlan, settings);
        if (!revalidation.valid()) {
            // Never degrade a working plan: keep the original model plan if augmentation fails.
            LOGGER.warn("[Agentic] gather augmentation revalidation failed ({}); keeping original model plan",
                    revalidation.errors());
            return null;
        }
        LOGGER.info("[Agentic] plan augmented: prepended gather_loose_items (drops={}, has_depositable=false)",
                world.nearbyDropCount());
        return new AgenticPlannerOutcome(revalidation, "model_augmented_gather", toolIds, null);
    }

    private static AgenticPlannerOutcome tryDeterministicFallback(
            PlayerEngineSettings settings,
            String goalText,
            List<String> toolIds,
            String reason) {
        if (!settings.isAgenticPlannerFallbackGather()) {
            return new AgenticPlannerOutcome(
                    AgenticPlanValidationResult.invalid(List.of(reason)),
                    reason,
                    toolIds,
                    safePlanFailureMessage(goalText));
        }
        boolean wantsLabel = settings.isAgenticEnableLabelChest()
                && AgenticStorageIntentDetector.looksLikeLabelGoal(goalText);
        AgenticPlan fallbackPlan = null;
        String source = reason;
        boolean depositGoal = AgenticStorageIntentDetector.looksLikeDepositOnlyGoal(goalText);
        if (depositGoal && AgenticGatherIntentDetector.looksLikeGatherDropGoal(goalText)) {
            fallbackPlan = AgenticFallbackPlans.gatherResolveDepositPlan(goalText, settings, wantsLabel);
            source = wantsLabel ? "fallback_gather_resolve_deposit_label" : "fallback_gather_resolve_deposit";
        } else if (depositGoal) {
            fallbackPlan = AgenticFallbackPlans.resolveThenDepositPlan(goalText, settings, wantsLabel);
            source = wantsLabel ? "fallback_resolve_deposit_label" : "fallback_resolve_deposit";
        } else if (AgenticStorageIntentDetector.looksLikeGatherAndStorageGoal(goalText)) {
            fallbackPlan = AgenticFallbackPlans.gatherThenResolvePlan(goalText, settings);
            source = "fallback_gather_and_storage";
        } else if (AgenticStorageIntentDetector.looksLikeStoragePrepGoal(goalText)) {
            fallbackPlan = AgenticFallbackPlans.resolveStorageChestPlan(goalText, settings);
            source = "fallback_storage";
        } else if (AgenticGatherIntentDetector.looksLikeGatherDropGoal(goalText)) {
            fallbackPlan = AgenticFallbackPlans.gatherLooseItemsPlan(goalText, settings);
            source = "fallback_gather";
        } else if (AgenticGatherIntentDetector.looksLikeMineOrGetGoal(goalText)) {
            // Pure mine/get goal ("find diamond_ore", "mine iron"): no agentic step kind can mine or
            // acquire a resource (ALLOWED_STEP_KINDS covers only gather_loose_items /
            // resolve_storage_chest / deposit_items / label_chest), so synthesising a plan would just
            // fail revalidation. Return a TRUTHFUL, ACTIONABLE failure instead of the generic
            // "I could not make a safe plan" — it reaches both the player (chat) and the model
            // (command-completion feedback) via AgenticCommand.finishWithError (DESIGN.md §3), telling
            // the model to redirect to the deterministic `get` command.
            return new AgenticPlannerOutcome(
                    AgenticPlanValidationResult.invalid(List.of(reason)),
                    reason,
                    toolIds,
                    mineGoalRedirectMessage());
        }
        if (fallbackPlan == null) {
            return new AgenticPlannerOutcome(
                    AgenticPlanValidationResult.invalid(List.of(reason)),
                    reason,
                    toolIds,
                    safePlanFailureMessage(goalText));
        }
        AgenticPlanValidationResult validation = AgenticPlanValidator.validate(fallbackPlan, settings);
        if (!validation.valid()) {
            return new AgenticPlannerOutcome(validation, "fallback_invalid", toolIds,
                    safePlanFailureMessage(goalText));
        }
        LOGGER.info("[Agentic] deterministic fallback (source={})", source);
        return new AgenticPlannerOutcome(validation, source, toolIds, null);
    }

    private static String safePlanFailureMessage(String goalText) {
        // Catch-all for an unrecognised goal that still reaches fallbackPlan==null. Point the model at
        // the deterministic `get` command rather than dead-ending it: agentic step kinds only cover
        // drop-pickup and chest storage, so anything else (notably mine/gather) belongs on `get`.
        return "I could not make a safe plan for that yet (agentic planning covers drop pickup and chest"
                + " storage only). To mine or collect a resource, use the 'get' command directly instead.";
    }

    /**
     * Truthful, actionable message for a pure mine/get goal that no agentic step kind can fulfil.
     * Delivered to both the player and the model via {@code AgenticCommand.finishWithError}.
     */
    private static String mineGoalRedirectMessage() {
        return "Agentic planning cannot mine or gather resources — it handles drop pickup and chest"
                + " storage only. Use 'get <item> <count>' directly instead (use the drop/item name,"
                + " e.g. 'get diamond 3', not the ore-block name).";
    }
}
