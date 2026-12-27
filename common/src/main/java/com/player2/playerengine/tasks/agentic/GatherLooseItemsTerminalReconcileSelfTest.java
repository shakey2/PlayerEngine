package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.agentic.AgenticRunRegistry;
import com.player2.playerengine.agentic.AgenticSchemas;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.ReplayClass;
import com.player2.playerengine.agentic.resume.ResourceEffect;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import com.player2.playerengine.agentic.resume.RetryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.agentic.resume.YieldContract;
import com.player2.playerengine.agentic.resume.minecraft.GatherLooseItemsLiveTaskRecoveryBridge;
import com.player2.playerengine.agentic.resume.minecraft.LiveTaskRecoveryBridge;
import com.player2.playerengine.agentic.steps.GatherLooseItemsParams;
import com.player2.playerengine.commands.PickupDropsCommand;
import com.player2.playerengine.commands.PickupDropsCommandSelfTest;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.minecraft.network.chat.Component;

/**
 * Offline checks that every pickup ending is decided only after the last receipt check, and that the
 * player line, the run state and the feedback the AI receives then agree. The live cohort/inventory
 * observation needs a controller and world entities, so the task's observation seam stands in for it;
 * the ending lifecycle, child cleanup ordering, run state and command feedback path are the production ones.
 */
public final class GatherLooseItemsTerminalReconcileSelfTest {
    private GatherLooseItemsTerminalReconcileSelfTest() {
    }

    public static void runAll() throws Exception {
        pickupPendingBeforeTimeoutIsCounted();
        timeoutThenCleanupPickupIsPartialNotFailed();
        genuineZeroTimeoutStillFails();
        pickupPendingBeforeStopIsCounted();
        pickupLandingDuringChildCleanupIsCounted();
        noPendingPickupStaysAtZero();
        repeatedReconcileAfterFinalizeChangesNothing();
        transientSuspensionKeepsRootAndSendsNoTerminal();
        failedFinalCheckIsNotACertainClaim();
        anAttemptAfterAPauseEndsWithTheWholeStep();
        everyAttemptHasItsOwnReceipts();
    }

    private static GatherLooseItemsTask newTask(AgenticRunRegistry.AgenticRunState runState) {
        return new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 8, 4, 1.0, 30.0, true, List.of()), runState);
    }

    /** The player reads it in their own language; the reason beside it stays English for the AI. */
    private static Component told(String key, Object... args) {
        return Component.translatable("message.playerengine.gather." + key, args);
    }

    /** Three were confirmed before the pause. The new attempt runs out of time without another one: not a failure. */
    private static void anAttemptAfterAPauseEndsWithTheWholeStep() throws Exception {
        AgenticRunRegistry.AgenticRunState runState = newRunState();
        GatherLooseItemsTask task = new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 5, 3, 1.0, 30.0, true, List.of()), runState, 8, 4, 3L, 1);
        pastTimeout(task);
        task.onTick();
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(facts.ending() == GatherLooseItemsTask.Ending.PARTIAL && task.isFinished()
                        && told("partial", 3L, told("reason.timeout")).equals(facts.playerLine()),
                "the step has three items: " + facts);
        require(runState.getGatherProgress().contains("gathered=3"), "progress: " + runState.getGatherProgress());
        var saved = task.durableRecoveryCheckpoint(java.util.UUID.randomUUID(), Long.MAX_VALUE, 100L);
        require(facts.acquired().isEmpty() && saved.acquiredReceipts().isEmpty()
                        && saved.confirmedAcquiredUnits() == 3L,
                "this attempt has no receipt of its own: " + facts + saved);
    }

    /**
     * What the ticket saves of a pickup. The count of one attempt can still grow while its receipt keeps the same id;
     * the next attempt picks up more of the same item under another id. Two kinds of item are two receipts.
     */
    @SuppressWarnings("unchecked")
    private static void everyAttemptHasItsOwnReceipts() throws Exception {
        List<String> items = List.of("minecraft:dirt", "minecraft:gravel");
        List<ResourceEffect> outputs = new java.util.ArrayList<>();
        for (String item : items) {
            outputs.add(new ResourceEffect(UUID.randomUUID(), UUID.randomUUID(),
                    new ResourceSelector.Exact(ResourceKey.simple("minecraft:item", item)),
                    new YieldContract.BoundedLiveTarget(16L, 3, 16, new YieldContract.MinProgressPolicy(1L, 2)),
                    16L, "playerengine:selftest_output_verifier"));
        }
        var contract = new StepRecoveryContract("gather", 0, AgenticSchemas.STEP_GATHER_LOOSE_ITEMS, 1, Map.of(),
                List.of(), outputs, List.of(), ReplayClass.RECEIPT_GUARDED, RetryContract.none(),
                "playerengine:selftest_checkpoint", "playerengine:selftest_reconciler");
        var start = new RecoveryCheckpoint(UUID.randomUUID(), 0, "gather",
                RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(), Long.MAX_VALUE, 100L,
                contract.checkpointCodecId(), contract.codecVersion(), Map.of(), List.of());
        var task = new GatherLooseItemsTask(
                new GatherLooseItemsParams(16.0, 8, 4, 1.0, 30.0, true, items), newRunState());
        Field field = GatherLooseItemsTask.class.getDeclaredField("confirmedAcquired");
        field.setAccessible(true);
        var acquired = (Map<String, Integer>) field.get(task);
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN), "the gather pauses");
        task.afterChildrenStopped();
        UUID operation = UUID.randomUUID();
        UUID execution = UUID.randomUUID();
        var bridge = new GatherLooseItemsLiveTaskRecoveryBridge();
        java.util.function.Function<RecoveryCheckpoint, LiveTaskRecoveryBridge.CaptureResult> capture = current ->
                bridge.capture(task, new LiveTaskRecoveryBridge.CaptureRequest(
                        operation, execution, contract, current, Long.MAX_VALUE, 100L, "scheduler_preemption"));

        acquired.put("minecraft:dirt", 3);
        var three = capture.apply(start);
        acquired.put("minecraft:dirt", 5);
        acquired.put("minecraft:gravel", 1);
        var five = capture.apply(start);
        require(three.receipts().size() == 1 && units(three.receipts().get(0)) == 3L, "three: " + three);
        require(five.receipts().size() == 2 && five.checkpoint().settledReceipts().equals(five.receipts())
                        && !five.receipts().get(0).receiptId().equals(five.receipts().get(1).receiptId()),
                "two kinds, two receipts: " + five);
        ResourceReceipt grown = five.receipts().stream()
                .filter(receipt -> receipt.receiptId().equals(three.receipts().get(0).receiptId()))
                .findFirst().orElseThrow(() -> new AssertionError("the receipt of this attempt changed its id: " + five));
        require(units(grown) == 5L, "the same receipt with the new count: " + grown);

        var saved = five.checkpoint();
        acquired.clear(); // what a new task starts with
        acquired.put("minecraft:dirt", 2);
        var next = capture.apply(new RecoveryCheckpoint(saved.checkpointId(), saved.cursor(), saved.activeStepId(),
                saved.phase(), UUID.randomUUID(), saved.hardDeadlineEpochMs(), saved.remainingActiveTickBudget(),
                saved.checkpointCodecId(), saved.checkpointCodecVersion(), saved.state(), saved.settledReceipts()));
        require(next.receipts().size() == 1 && units(next.receipts().get(0)) == 2L
                        && next.checkpoint().settledReceipts().size() == 3
                        && next.checkpoint().settledReceipts().stream().mapToLong(receipt -> units(receipt)).sum() == 8L,
                "the next attempt adds its own two: " + next);
        require(five.frozenIdentityFingerprints().size() == 1 && next.frozenIdentityFingerprints().isEmpty(),
                "the ticket gets the step's identity once: " + five + next);
    }

    private static long units(ResourceReceipt receipt) {
        return ((ResourceReceipt.ResourceDelta) receipt.payload()).units();
    }

    private static AgenticRunRegistry.AgenticRunState newRunState() {
        return new AgenticRunRegistry.AgenticRunState("pickup", "pickup_drops", "command");
    }

    private static void pastTimeout(GatherLooseItemsTask task) throws Exception {
        Field startMs = GatherLooseItemsTask.class.getDeclaredField("startMs");
        startMs.setAccessible(true);
        startMs.setLong(task, 1L); // started long ago: the very next tick is past the timeout
    }

    /** Records one landing exactly as a corroborated receipt would; returns the observation it landed on. */
    private static final class Observer implements Runnable {
        private final GatherLooseItemsTask task;
        private final String itemId;
        private final int units;
        private final BooleanSupplier landsNow;
        int calls;
        int landedOnCall;

        Observer(GatherLooseItemsTask task, String itemId, int units, BooleanSupplier landsNow) {
            this.task = task;
            this.itemId = itemId;
            this.units = units;
            this.landsNow = landsNow;
        }

        @Override
        public void run() {
            calls++;
            if (landedOnCall != 0 || !landsNow.getAsBoolean()) return;
            landedOnCall = calls;
            try {
                Field acquired = GatherLooseItemsTask.class.getDeclaredField("confirmedAcquired");
                acquired.setAccessible(true);
                Field gathered = GatherLooseItemsTask.class.getDeclaredField("gatheredItems");
                gathered.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<String, Integer> map = (Map<String, Integer>) acquired.get(task);
                map.merge(itemId, units, Integer::sum);
                gathered.setInt(task, gathered.getInt(task) + units);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static Observer landsOnCall(GatherLooseItemsTask task, String itemId, int units, int call) {
        int[] seen = new int[1];
        Observer observer = new Observer(task, itemId, units, () -> ++seen[0] == call);
        task.overridePickupObserverForTest(observer);
        return observer;
    }

    /** Stand-in for the pickup child: its cleanup (stop) is what lands the last pickup. */
    private static final class CleanupChild extends Task {
        boolean cleanedUp;

        @Override
        public void stop(Task interruptTask) {
            cleanedUp = true;
            super.stop(interruptTask);
        }

        @Override protected void onStart() { }
        @Override protected Task onTick() { return null; }
        @Override protected void onStop(Task interruptTask) { }
        @Override protected boolean isEqual(Task other) { return other == this; }
        @Override protected String toDebugString() { return "CleanupChild"; }
    }

    private static CleanupChild installChild(GatherLooseItemsTask task) throws Exception {
        CleanupChild child = new CleanupChild();
        Field sub = Task.class.getDeclaredField("sub");
        sub.setAccessible(true);
        sub.set(task, child);
        return child;
    }

    /**
     * The step state the tracked adapter derives for a task that stopped on its own (TaskStepExecutorAdapter
     * #mapTerminalOutcome: finished means SUCCEEDED, otherwise FAILED with FATAL detail).
     */
    private static StepState stepFor(GatherLooseItemsTask task) {
        return task.isFinished() ? StepState.SUCCEEDED : StepState.FAILED;
    }

    private static String stepLogFor(GatherLooseItemsTask task) {
        return task.isFinished() ? "task_finished_normally" : "FATAL:task_stopped_without_finish";
    }

    private static String aiFor(GatherLooseItemsTask task, AgenticRunRegistry.AgenticRunState runState,
                                StepState state, String log) throws Exception {
        return PickupDropsCommandSelfTest.aiFeedback(PickupDropsCommand.buildFeedback(state, log, runState, task));
    }

    private static void pickupPendingBeforeTimeoutIsCounted() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        pastTimeout(task);
        landsOnCall(task, "minecraft:oak_log", 2, 1);
        task.onTick();
        require(task.isFinished(), "timeout with a pending pickup finishes as a partial gather");
        require(runState.getGatherDegradation() != AgenticRunRegistry.DegradationLevel.CLEAN,
                "pending pickup turns the timeout into PARTIAL, not a zero-progress failure");
        String ai = aiFor(task, runState, stepFor(task), stepLogFor(task));
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest timeout: " + ai);
        require(ai.contains("finished running, but:") && ai.contains("gather partial: timed out"),
                "timeout partial is named");
        require(ai.contains("Picked up 2 item(s): 2x minecraft:oak_log"), "late pickup counted");
        require(ai.contains(PickupDropsCommand.SCOPE_NOTE), "scope stated");
        require(!ai.contains(".."), "no doubled period");
    }

    /**
     * Reviewer N2: observation 1 at the timeout has no receipt; the pickup child's cleanup then lands one
     * and observation 2 confirms it. The outcome must be chosen after observation 2.
     */
    private static void timeoutThenCleanupPickupIsPartialNotFailed() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        pastTimeout(task);
        CleanupChild child = installChild(task);
        Observer observer = new Observer(task, "minecraft:oak_log", 2, () -> child.cleanedUp);
        task.overridePickupObserverForTest(observer);
        task.onTick();
        require(child.cleanedUp, "the active child is stopped before the ending is decided");
        require(observer.landedOnCall >= 2, "observation 1 had no receipt; the pickup landed during cleanup");
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(facts.ending() == GatherLooseItemsTask.Ending.PARTIAL, "positive timeout is partial: " + facts);
        require("timeout after partial gather".equals(facts.reason()), "partial reason: " + facts.reason());
        require(told("partial", 2L, told("reason.timeout")).equals(facts.playerLine()),
                "player line from the same frozen record: " + facts.playerLine());
        require(Map.of("minecraft:oak_log", 2).equals(facts.acquired()) && facts.countsVerified(),
                "frozen counts include the cleanup pickup");
        require(task.isFinished() && stepFor(task) == StepState.SUCCEEDED, "step succeeds (partial), not FATAL");
        require(runState.getGatherDegradation() == AgenticRunRegistry.DegradationLevel.PARTIAL
                        && facts.reason().equals(runState.getGatherDegradationReason())
                        && runState.getGatherProgress().endsWith("— " + facts.reason())
                        && runState.getGatherProgress().contains("gathered=2"),
                "run state carries the same reason and count: " + runState.getGatherProgress());
        String ai = aiFor(task, runState, stepFor(task), stepLogFor(task));
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest timeout-then-cleanup: " + ai);
        require(ai.contains("finished running, but: gather partial: timed out"), "AI sees partial timeout: " + ai);
        require(ai.contains("Picked up 2 item(s): 2x minecraft:oak_log"), "AI sees the same count");
        require(!ai.contains("no reachable drops") && !ai.contains("gather failed"),
                "no zero-progress failure claim next to positive counts");
    }

    private static void genuineZeroTimeoutStillFails() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        pastTimeout(task);
        CleanupChild child = installChild(task);
        Observer observer = new Observer(task, "minecraft:oak_log", 2, () -> false);
        task.overridePickupObserverForTest(observer);
        task.onTick();
        require(child.cleanedUp && observer.calls >= 2, "cleanup and final check ran");
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(facts.ending() == GatherLooseItemsTask.Ending.FAILED
                        && "timeout with drops still nearby".equals(facts.reason())
                        && told("failed", told("reason.timeout")).equals(facts.playerLine()),
                "zero-progress timeout fails with its own reason: " + facts);
        require(!task.isFinished() && stepFor(task) == StepState.FAILED, "step fails");
        String ai = aiFor(task, runState, stepFor(task), stepLogFor(task));
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest zero-timeout: " + ai);
        require(ai.contains("gather failed: timeout with drops still nearby. Picked up 0 items"),
                "AI gets the same reason and zero: " + ai);
        require(!ai.contains("no reachable drops"), "no invented reason");
    }

    private static void pickupPendingBeforeStopIsCounted() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        landsOnCall(task, "minecraft:cobblestone", 3, 1);
        // Task.stop() order: onStop, then child cleanup, then afterChildrenStopped.
        task.onStop(null);
        require(task.endingFacts().ending() == GatherLooseItemsTask.Ending.NOT_FINISHED
                        && !task.endingFacts().countsVerified(),
                "nothing is decided before the children are stopped");
        task.afterChildrenStopped();
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(facts.ending() == GatherLooseItemsTask.Ending.FAILED && "interrupted".equals(facts.reason()),
                "operator stop keeps interruption semantics");
        require(facts.playerLine() == null, "whoever stopped it tells the player, not the gather: " + facts);
        String ai = aiFor(task, runState, StepState.FAILED, "CANCELLED_OPERATOR:stop");
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest stop: " + ai);
        require(ai.contains("interrupted (stopped on request)"), "stop named");
        require(ai.contains("Picked up 3 item(s): 3x minecraft:cobblestone"), "pickup pending at stop counted");
    }

    private static void pickupLandingDuringChildCleanupIsCounted() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        // Observation 1 is the terminal onStop (nothing yet); observation 2 is afterChildrenStopped,
        // after the child's cleanup landed the final pickup.
        landsOnCall(task, "minecraft:stick", 4, 2);
        task.onStop(null);
        task.afterChildrenStopped();
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(Map.of("minecraft:stick", 4).equals(facts.acquired()), "frozen after cleanup: " + facts);
        String ai = aiFor(task, runState, StepState.FAILED, "CANCELLED_SUPERSEDED_BY_SURVIVAL");
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest cleanup: " + ai);
        require(ai.contains("paused to eat"), "pause named");
        require(ai.contains("Picked up 4 item(s): 4x minecraft:stick"), "child-cleanup pickup counted");
    }

    private static void noPendingPickupStaysAtZero() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        landsOnCall(task, "minecraft:stick", 1, 99);
        task.onStop(null);
        task.afterChildrenStopped();
        String ai = aiFor(task, runState, StepState.FAILED, "CANCELLED_OPERATOR");
        require(ai.contains("Picked up 0 items"), "zero stated when nothing landed");
    }

    private static void repeatedReconcileAfterFinalizeChangesNothing() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        Observer observer = landsOnCall(task, "minecraft:stick", 2, 1);
        task.onStop(null);
        task.afterChildrenStopped();
        GatherLooseItemsTask.EndingFacts first = task.endingFacts();
        int callsAtFinalize = observer.calls;
        // A late pickup after the freeze must not change the record both audiences already got.
        Observer late = landsOnCall(task, "minecraft:oak_log", 5, 1);
        task.afterChildrenStopped();
        task.onStop(null);
        task.onTransientResumeAbandoned();
        require(task.endingFacts() == first, "frozen record is the same object");
        require(late.calls == 0 && observer.calls == callsAtFinalize, "a finalized run observes nothing more");
        require(Map.of("minecraft:stick", 2).equals(first.acquired()), "each pickup counted once");
        require(!task.prepareForTransientResume(TaskSuspensionCause.GESTURE_OVERLAY),
                "a finalized run cannot be suspended for resume");
    }

    private static void transientSuspensionKeepsRootAndSendsNoTerminal() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        landsOnCall(task, "minecraft:stick", 2, 1);
        require(task.prepareForTransientResume(TaskSuspensionCause.HIGHER_PRIORITY_CHAIN), "checkpoint accepted");
        task.afterChildrenStopped();
        GatherLooseItemsTask.EndingFacts during = task.endingFacts();
        require(during.ending() == GatherLooseItemsTask.Ending.NOT_FINISHED && !task.isFinished()
                        && during.playerLine() == null,
                "suspension sends no terminal outcome");
        require(runState.getGatherDegradation() == AgenticRunRegistry.DegradationLevel.CLEAN,
                "suspension records no degradation");
        require(Map.of("minecraft:stick", 2).equals(during.acquired()), "same root keeps its receipts");
        // Later the suspended root is abandoned: Task.stop() calls the abandon hook, then afterChildrenStopped.
        task.onTransientResumeAbandoned();
        task.afterChildrenStopped();
        GatherLooseItemsTask.EndingFacts end = task.endingFacts();
        require(end.ending() == GatherLooseItemsTask.Ending.FAILED && "cancelled".equals(end.reason())
                        && Map.of("minecraft:stick", 2).equals(end.acquired()),
                "abandoned root finalizes once with its counts: " + end);
        require(end.playerLine() == null, "a cancelled gather is not told as a failure: " + end);
        String ai = aiFor(task, runState, StepState.FAILED, "CANCELLED_OPERATOR");
        require(ai.contains("Picked up 2 item(s): 2x minecraft:stick"), "AI sees the kept counts: " + ai);
    }

    private static void failedFinalCheckIsNotACertainClaim() throws Exception {
        var runState = newRunState();
        var task = newTask(runState);
        pastTimeout(task);
        task.overridePickupObserverForTest(() -> {
            throw new IllegalStateException("body gone");
        });
        task.onTick();
        GatherLooseItemsTask.EndingFacts facts = task.endingFacts();
        require(!facts.countsVerified(), "failed final check is recorded");
        String ai = aiFor(task, runState, stepFor(task), stepLogFor(task));
        System.out.println("GatherLooseItemsTerminalReconcileSelfTest unverified: " + ai);
        require(ai.contains("Picked up 0 confirmed items; the final pickup check could not run"),
                "count is qualified: " + ai);
        require(!ai.contains("Picked up 0 items"), "no unqualified zero claim");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("GatherLooseItemsTerminalReconcileSelfTest: " + message);
    }
}
