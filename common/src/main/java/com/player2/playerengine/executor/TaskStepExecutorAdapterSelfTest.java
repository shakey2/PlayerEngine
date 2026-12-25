package com.player2.playerengine.executor;

import com.player2.playerengine.chains.UserTaskChain;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;

import java.util.function.BooleanSupplier;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic tests for the tracked-task terminal outcome adapter. */
public final class TaskStepExecutorAdapterSelfTest {
    private TaskStepExecutorAdapterSelfTest() {
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("TaskStepExecutorAdapterSelfTest: all checks passed");
    }

    public static void runAll() {
        onceCompletionIsExact();
        runningViewExcludesPendingAndTerminalExecutions();
        supersededCompletionLifecycle();
        staleReentrantSubmissionCannotSupersedeAuthoritativeExecution();
        keyedCompletionUsesExactOperationStepAttempt();
        keyedHandoffRemainsSuspendedAndSuppressesTerminalOwnership();
        unreapedTerminalOutcomeIsPreservedBeforeReplacement();
        forcedSubmissionOwnsTaskAndCallback();
        chainCancellationIsNoFailure();
        cancelHookRunsOnce();
        explainedFailuresGetNoSecondLine();
        durableOutcomeNamesItsReason();
        assertDecision(new FakeTrackedTask(true, true, "none"),
                StepState.SUCCEEDED, "task_finished_successfully");
        assertDecision(new FakeTrackedTask(true, false, "water_source_not_found"),
                StepState.FAILED, StopReason.FATAL.name() + ":water_source_not_found");
        assertDecision(new FakeTrackedTask(true, false, null),
                StepState.FAILED, StopReason.FATAL.name() + ":internal_contract_failure");
        assertDecision(new FakeTrackedTask(false, false, "none"),
                StepState.FAILED, StopReason.FATAL.name() + ":task_stopped_before_terminal_outcome");
        assertDecision(new FakeLegacyTask(true),
                StepState.SUCCEEDED, "task_finished_normally");
        assertDecision(new FakeLegacyTask(false),
                StepState.FAILED, StopReason.FATAL.name() + ":task_stopped_without_finish");
    }

    /** Another job replaced the step: a cancel, unless the step was already done. */
    private static void chainCancellationIsNoFailure() {
        var replaced = new UserTaskChain.CompletionContext(StopReason.CANCELLED_SUPERSEDED);
        var normal = new UserTaskChain.CompletionContext(null);
        Task open = new FakeTrackedTask(false, false, "none");
        Task interrupted = new FakeTrackedTask(true, false, "interrupted");
        if (!"CANCELLED_SUPERSEDED".equals(TaskStepExecutorAdapter.cancelledByChain(open, replaced))
                || !"CANCELLED_SUPERSEDED".equals(TaskStepExecutorAdapter.cancelledByChain(interrupted, replaced))
                || !"CANCELLED_SUPERSEDED".equals(
                        TaskStepExecutorAdapter.cancelledByChain(new FakeLegacyTask(false), replaced))) {
            throw new AssertionError("a replaced step was not recorded as cancelled");
        }
        if (TaskStepExecutorAdapter.cancelledByChain(new FakeTrackedTask(true, true, "none"), replaced) != null
                || TaskStepExecutorAdapter.cancelledByChain(new FakeLegacyTask(true), replaced) != null) {
            throw new AssertionError("a finished step was recorded as cancelled");
        }
        if (TaskStepExecutorAdapter.cancelledByChain(interrupted, normal) != null
                || TaskStepExecutorAdapter.cancelledByChain(interrupted, null) != null) {
            throw new AssertionError("a step that failed by itself was recorded as cancelled");
        }
    }

    private static void explainedFailuresGetNoSecondLine() {
        Task any = new FakeLegacyTask(false);
        for (String kind : new String[]{"get_items", "smelt_items", "smith_items"}) {
            if (!TaskStepExecutorAdapter.tellsPlayerItself(any, kind)) {
                throw new AssertionError(kind + " would get a second line");
            }
        }
        for (String kind : new String[]{"follow_player", "label_chest", "mine_block", null}) {
            if (TaskStepExecutorAdapter.tellsPlayerItself(any, kind)) {
                throw new AssertionError("an unexplained stop of " + kind + " would stay silent");
            }
        }
    }

    private static void cancelHookRunsOnce() {
        StepExecution execution = new StepExecution("hook", "mine_block");
        int[] calls = {0};
        execution.beforeCancel(() -> calls[0]++);
        execution.transitionTo(StepState.RUNNING, "self_test");
        if (calls[0] != 0 || execution.cancellation() != null) {
            throw new AssertionError("a running step was marked as cancelled");
        }
        execution.cancelling();
        execution.cancelling();
        if (calls[0] != 1) {
            throw new AssertionError("the owner of the job was told " + calls[0] + " times");
        }
        execution.transitionTo(StepState.FAILED, "CANCELLED_OPERATOR:owner stop");
        if (execution.cancellation() != StopReason.CANCELLED_OPERATOR) {
            throw new AssertionError("the cancellation was lost: " + execution.getLastLogEntry());
        }
    }

    private static void durableOutcomeNamesItsReason() {
        assertDurableReason("CANCELLED_SUPERSEDED:superseded_by_step=next", "cancelled");
        assertDurableReason("CANCELLED_SUPERSEDED_BY_SURVIVAL", "cancelled");
        assertDurableReason("FATAL:mine_no_route.5", "mine_no_route.5");
        assertDurableReason("FATAL:mine_out_of_reach.128.140.-16.61.162", "mine_out_of_reach.128.140.-16.61.162");
        // Only the mining tokens are known; whatever else a log says stays out.
        assertDurableReason("FATAL:task_stopped_without_finish", "step_failed");
        assertDurableReason("FATAL:mine_no_route.5 and more", "step_failed");
        assertDurableReason("something CANCELLED_OPERATOR", "step_failed");
    }

    private static void assertDurableReason(String detail, String expected) {
        StepExecution execution = new StepExecution("durable", "mine_block", UUID.randomUUID(), UUID.randomUUID());
        execution.transitionTo(StepState.RUNNING, "self_test");
        execution.transitionTo(StepState.FAILED, detail);
        DurableStepOutcome outcome = DurableStepOutcome.from(execution);
        if (!expected.equals(outcome.controlledReason()) || outcome.successful()
                || outcome.cancelled() != "cancelled".equals(expected)) {
            throw new AssertionError(detail + " gave " + outcome);
        }
    }

    private static void onceCompletionIsExact() {
        int[] calls = {0};
        Runnable completion = TaskStepExecutorAdapter.once(() -> calls[0]++);
        completion.run();
        completion.run();
        if (calls[0] != 1) {
            throw new AssertionError("superseded completion callback was not exactly-once");
        }
    }

    private static void keyedCompletionUsesExactOperationStepAttempt() {
        UUID operationId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        ChainPreflightHarness adapter = new ChainPreflightHarness(() -> true);
        AtomicReference<DurableStepOutcome> outcome = new AtomicReference<>();
        StepExecution rejected = adapter.submitKeyed(
                operationId,
                "durable-step",
                attemptId,
                "mine_block",
                new FakeTrackedTask(false, false, "none"),
                RollbackPolicy.NONE,
                outcome::set);
        if (adapter.getExecution(operationId, "durable-step", attemptId).orElse(null) != rejected) {
            throw new AssertionError("exact keyed lookup did not return its execution");
        }
        if (adapter.getExecution(operationId, "durable-step", UUID.randomUUID()).isPresent()) {
            throw new AssertionError("stale attempt ID resolved another execution");
        }
        DurableStepOutcome completed = outcome.get();
        if (completed == null
                || !completed.operationId().equals(operationId)
                || !completed.stepId().equals("durable-step")
                || !completed.attemptId().equals(attemptId)
                || completed.state() != StepState.BLOCKED) {
            throw new AssertionError("keyed terminal callback lost stable identity: " + completed);
        }
    }

    private static void keyedHandoffRemainsSuspendedAndSuppressesTerminalOwnership() {
        UUID operationId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        StepExecution execution = new StepExecution(
                "handoff-step", "mine_block", operationId, attemptId);
        execution.transitionTo(StepState.RUNNING, "installed_authoritatively");
        FakeTrackedTask task = new FakeTrackedTask(false, false, "none", "handoff-task");
        task.reset();
        int[] callbacks = {0};
        TaskStepExecutorAdapter adapter = new TaskStepExecutorAdapter(null);
        adapter.seedActiveExecutionForSelfTest(execution, task, () -> callbacks[0]++);

        DurableStepOutcome suspended = adapter.suspendKeyed(
                operationId, "handoff-step", attemptId, "recoverable_handoff").orElseThrow();
        if (suspended.state() != StepState.SUSPENDED
                || adapter.getActiveExecution().isPresent()
                || callbacks[0] != 0
                || adapter.getExecution(operationId, "handoff-step", attemptId).orElse(null) != execution) {
            throw new AssertionError("durable handoff did not preserve exact suspended ownership");
        }
        adapter.forgetDurableOperation(operationId);
        if (adapter.getExecution(operationId, "handoff-step", attemptId).isPresent()) {
            throw new AssertionError("terminal cleanup retained durable attempt bookkeeping");
        }
    }

    private static void runningViewExcludesPendingAndTerminalExecutions() {
        StepExecution execution = new StepExecution("status-test", "setup_farm");
        if (TaskStepExecutorAdapter.runningExecution(execution).isPresent()) {
            throw new AssertionError("PENDING execution was exposed as active");
        }
        execution.transitionTo(StepState.RUNNING, "self_test");
        if (TaskStepExecutorAdapter.runningExecution(execution).orElse(null) != execution) {
            throw new AssertionError("RUNNING execution was hidden from active diagnostics");
        }
        execution.transitionTo(StepState.SUCCEEDED, "self_test_complete");
        if (TaskStepExecutorAdapter.runningExecution(execution).isPresent()) {
            throw new AssertionError("terminal execution was exposed as active");
        }
        if (TaskStepExecutorAdapter.runningExecution(null).isPresent()) {
            throw new AssertionError("null execution was exposed as active");
        }
    }

    private static void supersededCompletionLifecycle() {
        TaskStepExecutorAdapter.CompletionTracker tracker =
                new TaskStepExecutorAdapter.CompletionTracker();
        Object oldToken = new Object();
        Object newToken = new Object();
        int[] oldCalls = {0};
        int[] newCalls = {0};
        Runnable oldCompletion = TaskStepExecutorAdapter.once(() -> oldCalls[0]++);
        Runnable newCompletion = TaskStepExecutorAdapter.once(() -> newCalls[0]++);

        tracker.install(oldToken, oldCompletion);
        Runnable capturedOld = tracker.capture(oldToken);
        tracker.install(newToken, newCompletion);
        tracker.finish(oldToken, capturedOld); // active-chain synchronous replacement callback
        capturedOld.run(); // inactive-chain fallback after runTask returns
        if (oldCalls[0] != 1 || !tracker.isActive(newToken)) {
            throw new AssertionError("replacement did not complete old exactly once while preserving new");
        }

        tracker.finish(newToken, newCompletion); // also models a blocked new execution
        newCompletion.run();
        if (newCalls[0] != 1 || tracker.isActive(newToken)) {
            throw new AssertionError("blocked/new completion was not exactly-once and cleared");
        }

        Object fallbackOld = new Object();
        Object fallbackNew = new Object();
        int[] fallbackCalls = {0};
        Runnable fallbackCompletion = TaskStepExecutorAdapter.once(() -> fallbackCalls[0]++);
        tracker.install(fallbackOld, fallbackCompletion);
        Runnable capturedFallback = tracker.capture(fallbackOld);
        tracker.install(fallbackNew, TaskStepExecutorAdapter.once(() -> { }));
        capturedFallback.run(); // no old task remained in the user chain
        if (fallbackCalls[0] != 1 || !tracker.isActive(fallbackNew)) {
            throw new AssertionError("inactive-chain fallback disturbed the newer completion");
        }

        Object reentrantOld = new Object();
        Object provisionalNew = new Object();
        Object reentrantNew = new Object();
        int[] reentrantCalls = {0};
        Runnable reentrantCompletion = TaskStepExecutorAdapter.once(() -> {
            reentrantCalls[0]++;
            tracker.install(reentrantNew, TaskStepExecutorAdapter.once(() -> { }));
        });
        tracker.install(reentrantOld, reentrantCompletion);
        Runnable capturedReentrant = tracker.capture(reentrantOld);
        tracker.install(provisionalNew, TaskStepExecutorAdapter.once(() -> { }));
        tracker.finish(reentrantOld, capturedReentrant);
        capturedReentrant.run();
        if (reentrantCalls[0] != 1 || !tracker.isActive(reentrantNew)) {
            throw new AssertionError("reentrant old completion cleared or duplicated the newest completion");
        }
        if (tracker.capture(new Object()) != null) {
            throw new AssertionError("completion tracker captured a non-active token");
        }
    }

    private static void staleReentrantSubmissionCannotSupersedeAuthoritativeExecution() {
        StepExecution authoritativeB = new StepExecution("B", "setup_farm");
        authoritativeB.transitionTo(StepState.RUNNING, "installed_authoritatively");
        TaskStepExecutorAdapter.CompletionTracker tracker =
                new TaskStepExecutorAdapter.CompletionTracker();
        Runnable bCompletion = TaskStepExecutorAdapter.once(() -> { });
        tracker.install(authoritativeB, bCompletion);

        FakeTrackedTask staleC = new FakeTrackedTask(false, false, "none", "stale-C");
        int[] staleCallbacks = {0};
        StepExecution rejectedC = TaskStepExecutorAdapter.sealStaleReentrantSubmission(
                "C", "mine_block", staleC, null);
        Runnable staleCompletion = TaskStepExecutorAdapter.once(() -> staleCallbacks[0]++);
        staleCompletion.run();
        staleCompletion.run();

        if (!staleC.stopped() || rejectedC.getState() != StepState.BLOCKED
                || !rejectedC.getLastLogEntry().contains("stale_reentrant_submission")) {
            throw new AssertionError("stale C was not sealed as a pre-install terminal");
        }
        if (authoritativeB.getState() != StepState.RUNNING
                || !tracker.isActive(authoritativeB)) {
            throw new AssertionError("stale C superseded authoritative B ownership");
        }
        if (staleCallbacks[0] != 1) {
            throw new AssertionError("stale C completion was not exactly once");
        }
    }

    private static void unreapedTerminalOutcomeIsPreservedBeforeReplacement() {
        assertUnreapedDecision(new FakeTrackedTask(true, true, "none"),
                StepState.SUCCEEDED, "task_finished_successfully");
        assertUnreapedDecision(new FakeTrackedTask(true, false, "repair_blocked"),
                StepState.FAILED, StopReason.FATAL.name() + ":repair_blocked");
        assertUnreapedDecision(new FakeLegacyTask(true),
                StepState.SUCCEEDED, "task_finished_normally");
        if (TaskStepExecutorAdapter.terminalDecisionBeforeReplacement(
                new FakeTrackedTask(false, false, "none")).isPresent()) {
            throw new AssertionError("live typed task was falsely terminalized before replacement");
        }
        if (TaskStepExecutorAdapter.terminalDecisionBeforeReplacement(
                new FakeLegacyTask(false)).isPresent()) {
            throw new AssertionError("live legacy task was falsely terminalized before replacement");
        }
        if (TaskStepExecutorAdapter.terminalDecisionBeforeReplacement(null).isPresent()) {
            throw new AssertionError("missing active task produced a terminal replacement outcome");
        }
    }

    private static void assertUnreapedDecision(
            Task task,
            StepState expectedState,
            String expectedDetail) {
        TaskStepExecutorAdapter.TerminalDecision decision =
                TaskStepExecutorAdapter.terminalDecisionBeforeReplacement(task)
                        .orElseThrow(() -> new AssertionError(
                                "terminal task was not recognized before replacement"));
        if (decision.state() != expectedState || !expectedDetail.equals(decision.detail())) {
            throw new AssertionError("unreaped terminal decision mismatch: " + decision);
        }
    }

    private static void forcedSubmissionOwnsTaskAndCallback() {
        FakeTrackedTask incoming = new FakeTrackedTask(false, false, "none", "same-task");
        FakeTrackedTask retained = new FakeTrackedTask(true, true, "none", "same-task");
        if (TaskStepExecutorAdapter.retentionDecision(incoming, retained, false)
                != TaskStepExecutorAdapter.RetentionDecision.DISPLACED) {
            throw new AssertionError("force-replace invariant did not reject an equal retained task");
        }
        if (TaskStepExecutorAdapter.retentionDecision(incoming, incoming, false)
                != TaskStepExecutorAdapter.RetentionDecision.SUBMITTED_INSTALLED) {
            throw new AssertionError("identity-installed task was not recognized");
        }
        if (TaskStepExecutorAdapter.retentionDecision(
                        incoming, new FakeLegacyTask(false), false)
                != TaskStepExecutorAdapter.RetentionDecision.DISPLACED) {
            throw new AssertionError("unrelated reentrant task was not classified as displacement");
        }
        if (TaskStepExecutorAdapter.retentionDecision(incoming, retained, true)
                != TaskStepExecutorAdapter.RetentionDecision.EXECUTION_TERMINAL) {
            throw new AssertionError("terminal execution was rebound after reentrant supersession");
        }
        FakeTrackedTask feedbackTask = new FakeTrackedTask(true, true, "none", "feedback-task");
        int[] feedback = {0};
        Runnable completion = TaskStepExecutorAdapter.once(() -> {
            if (feedbackTask.isTerminal() && feedbackTask.isSuccessful()) {
                feedback[0]++;
            }
        });
        if (TaskStepExecutorAdapter.retentionDecision(feedbackTask, feedbackTask, false)
                != TaskStepExecutorAdapter.RetentionDecision.SUBMITTED_INSTALLED) {
            throw new AssertionError("callback task was not identity-installed");
        }
        completion.run();
        if (feedback[0] != 1) {
            throw new AssertionError("completion did not observe the submitted task outcome");
        }
    }

    private static void assertDecision(Task task, StepState expectedState, String expectedDetail) {
        TaskStepExecutorAdapter.TerminalDecision decision =
                TaskStepExecutorAdapter.mapTerminalOutcome(task);
        if (decision.state() != expectedState || !expectedDetail.equals(decision.detail())) {
            throw new AssertionError("terminal decision mismatch: " + decision);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static <T extends Throwable> void expectThrows(
            Class<T> type,
            Runnable action,
            String message) {
        try {
            action.run();
        } catch (Throwable thrown) {
            if (type.isInstance(thrown)) return;
            throw new AssertionError(message + ": wrong exception " + thrown, thrown);
        }
        throw new AssertionError(message);
    }

    /**
     * Cross-package harness for lifecycle tests that must drive the real adapter submit path while
     * sourcing both preflight decisions from a detached UserTaskChain.
     */
    public static final class ChainPreflightHarness extends TaskStepExecutorAdapter {
        private final BooleanSupplier reentrantGate;
        private Runnable capturedCompletion;

        public ChainPreflightHarness(BooleanSupplier reentrantGate) {
            super(null);
            this.reentrantGate = reentrantGate;
        }

        @Override
        boolean rejectsReentrantTrackedSubmission() {
            return reentrantGate.getAsBoolean();
        }

        public void seedAuthoritative(
                StepExecution execution,
                Task task,
                Runnable completion) {
            this.seedActiveExecutionForSelfTest(execution, task, completion);
            this.capturedCompletion = this.captureActiveCompletionForSelfTest(execution);
        }

        public StepExecution createRunningExecution(
                String stepId, String stepKind, String reason) {
            StepExecution execution = new StepExecution(stepId, stepKind);
            execution.transitionTo(StepState.RUNNING, reason);
            return execution;
        }

        public boolean ownsAuthoritative(StepExecution execution, Task task) {
            return this.ownsActiveSlotForSelfTest(execution, task);
        }

        public void finishAuthoritative(StepExecution execution) {
            finishAuthoritativeOutcome(execution, StepState.SUCCEEDED, "self_test_task_finished");
        }

        /** Delivers a real terminal execution through the adapter's retained completion tracker. */
        public void finishAuthoritativeOutcome(StepExecution execution, StepState outcome, String reason) {
            execution.transitionTo(outcome, reason);
            this.finishActiveCompletionForSelfTest(execution);
        }

        /** Replays the actual retained adapter once-wrapper, as a delayed captured callback would. */
        public void repeatCapturedCompletion() {
            java.util.Objects.requireNonNull(capturedCompletion, "seed authoritative completion first").run();
        }
    }

    private static class FakeLegacyTask extends Task {
        private final boolean finished;

        private FakeLegacyTask(boolean finished) {
            this.finished = finished;
        }

        @Override
        public boolean isFinished() {
            return finished;
        }

        @Override
        protected void onStart() {
        }

        @Override
        protected Task onTick() {
            return null;
        }

        @Override
        protected void onStop(Task interruptTask) {
        }

        @Override
        protected boolean isEqual(Task other) {
            return this == other;
        }

        @Override
        protected String toDebugString() {
            return "fake legacy task";
        }
    }

    private static final class FakeTrackedTask extends FakeLegacyTask
            implements TrackedTaskOutcomeProvider {
        private final boolean terminal;
        private final boolean successful;
        private final String reason;
        private final String equalityKey;

        private FakeTrackedTask(boolean terminal, boolean successful, String reason) {
            this(terminal, successful, reason, null);
        }

        private FakeTrackedTask(
                boolean terminal,
                boolean successful,
                String reason,
                String equalityKey) {
            super(false);
            this.terminal = terminal;
            this.successful = successful;
            this.reason = reason;
            this.equalityKey = equalityKey;
        }

        @Override
        public boolean isTerminal() {
            return terminal;
        }

        @Override
        public boolean isSuccessful() {
            return successful;
        }

        @Override
        public String controlledReason() {
            return reason;
        }

        @Override
        protected boolean isEqual(Task other) {
            return this == other || equalityKey != null
                    && other instanceof FakeTrackedTask task
                    && equalityKey.equals(task.equalityKey);
        }
    }
}
