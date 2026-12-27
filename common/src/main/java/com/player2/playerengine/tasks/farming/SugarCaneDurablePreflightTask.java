package com.player2.playerengine.tasks.farming;

import com.player2.playerengine.agentic.AgenticPlan;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.elliegps.EllieGPSRouter;
import com.player2.playerengine.agentic.elliegps.WaypointRecord;
import com.player2.playerengine.agentic.resume.RecoveryContractCompiler.CompilationRequest;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;

/** Read-only site selection before a singleton automatic cane plan enters durable execution. */
public final class SugarCaneDurablePreflightTask extends Task
        implements TrackedTaskOutcomeProvider, TransientlyResumableTask {
    public enum Completion { COMPILE, FAIL, DUPLICATE }

    private final AgenticPlan original;
    private final BlockPos anchor;
    private final String dimension;
    private final long deadline;
    private final LongSupplier clock;
    private SugarCaneSitePlanner planner;
    private BlockPos selectedSource;
    private boolean terminal, successful, completionClaimed;
    private int activeTicks;
    private FarmTaskReason reason = FarmTaskReason.NONE;

    public SugarCaneDurablePreflightTask(
            AgenticPlan original, BlockPos anchor, String dimension, long deadline) {
        this(original, anchor, dimension, deadline, System::currentTimeMillis, null);
    }

    /** Test seam uses the same planner, tick, freeze, cancellation and completion transitions. */
    SugarCaneDurablePreflightTask(AgenticPlan original, BlockPos anchor, String dimension,
            long deadline, LongSupplier clock, SugarCaneSitePlanner planner) {
        Objects.requireNonNull(original);
        boolean valid = validAutomaticSingleton(original);
        AgenticStepSpec step = valid ? original.steps().get(0) : null;
        this.original = valid ? new AgenticPlan(original.schemaVersion(), original.goalSummary(), List.of(
                new AgenticStepSpec(step.id(), step.kind(), Map.copyOf(step.args()), step.rationale())),
                original.plannerNote()) : original;
        this.anchor = Objects.requireNonNull(anchor).immutable();
        this.dimension = Objects.requireNonNull(dimension);
        this.deadline = deadline;
        this.clock = Objects.requireNonNull(clock);
        this.planner = planner;
        // validateSequence admits farms only as singletons. Reject a bypass, never move its anchor.
        if (!valid) failPreflight(FarmTaskReason.INTERNAL_CONTRACT_FAILURE);
    }

    public static boolean requiresPreflight(AgenticPlan plan) {
        return plan != null && plan.steps() != null && plan.steps().stream().anyMatch(step ->
                step != null && AgenticSchemas.STEP_SETUP_FARM.equals(step.kind())
                        && step.args() != null && "sugar_cane".equals(step.args().get("kind"))
                        && !step.args().keySet().containsAll(java.util.Set.of("x", "y", "z")));
    }

    private static boolean validAutomaticSingleton(AgenticPlan plan) {
        return plan.schemaVersion() == AgenticSchemas.PLAN_SCHEMA_VERSION
                && plan.steps() != null && plan.steps().size() == 1
                && requiresPreflight(plan)
                && plan.steps().get(0).args().equals(Map.of("kind", "sugar_cane"));
    }

    @Override protected void onStart() {
        if (terminal || planner != null) return;
        try {
            if (controller == null || controller.getWorld() == null
                    || !dimension.equals(controller.getWorld().dimension().location().toString())) {
                failPreflight(FarmTaskReason.DIMENSION_CHANGED);
                return;
            }
            var route = EllieGPSRouter.forServer(controller.getWorld().getServer()).resolve(controller);
            if (!route.available() || route.access() == null) {
                failPreflight(FarmTaskReason.STORE_UNAVAILABLE);
                return;
            }
            var access = route.access();
            WaypointRecord existing = SugarCaneSetupTask.selectExistingAutoCane(access, dimension, anchor);
            FarmSiteWorldView view = existing == null
                    ? FarmSiteWorldView.live(controller.getWorld(), access)
                    : FarmSiteWorldView.liveForOwnedCane(controller.getWorld(), access, existing);
            // Same free-inventory count as the setup root (no reservation lease exists yet here).
            boolean light = SugarCaneLightSupply.find(
                    item -> SugarCaneLightSupply.freeCount(controller, null, item)) != null;
            planner = existing == null ? SugarCaneSitePlanner.auto(view, anchor, light)
                    : SugarCaneSitePlanner.resume(view, existing.canonicalBlockPos(),
                            existing.farmData().direction().orElseThrow(), light);
        } catch (RuntimeException unavailable) {
            failPreflight(FarmTaskReason.STORE_UNAVAILABLE);
        }
    }

    @Override protected Task onTick() {
        if (terminal) return null;
        if (clock.getAsLong() >= deadline || activeTicks >= FarmPlotPolicy.SITE_SELECTION_TICKS) {
            failPreflight(FarmTaskReason.SETUP_TIMEOUT);
            return null;
        }
        activeTicks++;
        if (controller != null && (controller.getWorld() == null
                || !dimension.equals(controller.getWorld().dimension().location().toString()))) {
            failPreflight(FarmTaskReason.DIMENSION_CHANGED);
            return null;
        }
        try {
            if (planner == null) {
                failPreflight(FarmTaskReason.STORE_UNAVAILABLE);
                return null;
            }
            // Exactly one incremental read partition per server tick; no synchronous drain loop.
            var result = planner.onTick(FarmPlotPolicy.MAX_WORLD_READS_PER_TICK);
            switch (result.status()) {
                case RUNNING -> { }
                case SELECTED -> {
                    selectedSource = Objects.requireNonNull(result.selectedPlan()).source().immutable();
                    successful = true;
                    terminal = true;
                }
                case NO_SAFE_SITE -> failPreflight(
                        FarmTaskReason.forCaneSiteToken(result.reasonToken()));
                case UNAVAILABLE -> failPreflight("selection_timeout".equals(result.reasonToken())
                        ? FarmTaskReason.SETUP_TIMEOUT : FarmTaskReason.STORE_UNAVAILABLE);
            }
        } catch (RuntimeException unavailable) {
            failPreflight(FarmTaskReason.STORE_UNAVAILABLE);
        }
        return null;
    }

    /** Claim before compiling or reporting failure; cancelled/replaced executions never compile. */
    public Completion claimCompletion(boolean trackedSucceeded, boolean ownsRun) {
        if (completionClaimed) return Completion.DUPLICATE;
        completionClaimed = true;
        if (controller != null && (controller.getWorld() == null
                || !dimension.equals(controller.getWorld().dimension().location().toString()))) {
            terminal = true;
            successful = false;
            reason = FarmTaskReason.DIMENSION_CHANGED;
            return Completion.FAIL;
        }
        if (trackedSucceeded && ownsRun && terminal && successful) return Completion.COMPILE;
        if (!terminal || successful) {
            successful = false;
            terminal = true;
            reason = FarmTaskReason.CANCELLED_OPERATOR;
        }
        return Completion.FAIL;
    }

    public AgenticPlan frozenPlan() {
        if (!terminal || !successful || selectedSource == null) throw new IllegalStateException("site not selected");
        AgenticStepSpec step = original.steps().get(0);
        HashMap<String, String> args = new HashMap<>(step.args());
        args.put("x", Integer.toString(selectedSource.getX()));
        args.put("y", Integer.toString(selectedSource.getY()));
        args.put("z", Integer.toString(selectedSource.getZ()));
        return new AgenticPlan(original.schemaVersion(), original.goalSummary(), List.of(
                new AgenticStepSpec(step.id(), step.kind(), Map.copyOf(args), step.rationale())),
                original.plannerNote());
    }

    /** The durable handoff spends this cursor's ticks without minting a new identity or deadline. */
    public CompilationRequest remainingRequest(CompilationRequest request) {
        if (!isSuccessful() || request.hardDeadlineEpochMs() != deadline)
            throw new IllegalStateException("preflight handoff mismatch");
        return new CompilationRequest(request.operationId(), request.executionId(), request.completionReceiptId(),
                request.hardDeadlineEpochMs(), request.originalActiveTickBudget() - activeTicks,
                request.acceptedPlanStepCap());
    }

    public int consumedActiveTicks() { return activeTicks; }
    public FarmTaskReason reason() { return reason; }
    private void failPreflight(FarmTaskReason failure) {
        if (terminal) return;
        terminal = true;
        successful = false;
        reason = failure;
    }
    @Override public boolean prepareForTransientResume(TaskSuspensionCause cause) { return !terminal; }
    @Override public void onTransientResumeAbandoned() { failPreflight(FarmTaskReason.CANCELLED_OPERATOR); }
    @Override protected void onStop(Task interruptTask) { failPreflight(FarmTaskReason.CANCELLED_OPERATOR); }
    @Override public boolean isFinished() { return terminal; }
    @Override public boolean isTerminal() { return terminal; }
    @Override public boolean isSuccessful() { return terminal && successful; }
    @Override public String controlledReason() { return reason.controlledReason(); }
    @Override protected boolean isEqual(Task other) { return this == other; }
    @Override protected String toDebugString() { return "Sugar cane durable site preflight"; }
}
