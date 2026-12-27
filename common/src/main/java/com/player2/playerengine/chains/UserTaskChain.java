package com.player2.playerengine.chains;

import com.player2.playerengine.autonomy.AutonomyHold;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ChainTicketState;
import com.player2.playerengine.agentic.resume.OperationGatedTask;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.gate.CompanionWorkGate;
import com.player2.playerengine.telemetry.record.TaskOutcomeTelemetry;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.agentic.GatherLooseItemsTask;
import com.player2.playerengine.tasks.agentic.MineBlockTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.movement.BodyLanguageTask;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;
import com.player2.playerengine.util.time.Stopwatch;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public class UserTaskChain extends SingleTaskChain {
   private static final Logger LOGGER = LogManager.getLogger();

   enum RuntimeMode {
      LIVE,
      DETACHED_SELF_TEST
   }

   private final Stopwatch taskStopwatch = new Stopwatch();
   private final RuntimeMode runtimeMode;
   private Runnable currentOnFinish = null;
   /** Identity and typed cause of the callback currently being drained; null outside a callback. */
   public record CompletionContext(StopReason cancellationReason) { }
   private CompletionContext currentCompletionContext;

   /**
    * A user task suspended by a TRANSIENT body-language gesture (e.g. an inline {@code [bl:nod_head]}
    * marker or the {@code bodylang} command). A gesture is a short overlay, not a real replacement of the
    * active task: we stash the active task here at gesture-start and resume it when the gesture finishes,
    * instead of idling. Any genuine non-gesture task that overwrites the suspended task clears this
    * (a real cancel). Null when no task is suspended. We re-run the same task object (it is {@code reset()}
    * on re-assign); FollowPlayerTask self-terminates gracefully if the target has gone offline.
    * For ResourceTask subclasses (e.g. the task backing 'get'), reset() + re-run causes onResourceStart()
    * to reinitialize FSM state from live inventory, which re-checks already-met targets and skips
    * completed work — safe restart semantics.
    */
   private Task suspendedTask = null;
   /**
    * The {@code onFinish} callback that was registered when {@link #suspendedTask} was originally submitted.
    * Must be restored alongside the task on resume so the StepExecution terminal callback (and therefore
    * the CommandExecutor sequential chain) is not lost during the gesture overlay.
    */
   private Runnable suspendedOnFinish = null;
   /** True only when the suspended task was certified and successfully prepared for restart. */
   private boolean suspendedTaskResumePrepared = false;
   /**
    * True while a gesture-finish frame owns a snapshotted suspended root locally. During this
    * interval {@link #suspendedTask} and {@link #mainTask} may both be null while the gesture's
    * completion callback runs, but the root task, tracked execution, and original callback are
    * still authoritative and are about to be restored or terminalized by that frame.
    */
   private boolean pendingGestureResumeOwnership = false;
   /** True while we are re-assigning {@link #suspendedTask} so the resume path is not re-suspended. */
   private boolean resumingSuspended = false;
   /**
    * True while we are firing a replaced ACTIVE task's stashed onFinish (the ACTIVE-REPLACE-FINISH
    * fail-clean). That onFinish can synchronously re-enter {@link #runTask} (e.g. an agentic step's
    * onComplete advancing to the next step, or a non-tracked command's CommandExecutor chaining its
    * next part). When it does, the re-entrant inner call installs its own task; this flag suppresses
    * the inner call's ACTIVE-REPLACE-FINISH so it does not fire the just-installed (never-actually-run)
    * incoming task's terminal, and — because the fire is the LAST statement of the outer call — the
    * outer frame has no remaining installation tail to overwrite the inner call's task. Mirrors
    * {@link #resumingSuspended}.
    */
   private boolean firingReplacedTerminal = false;
   /** Optional durable-operation intercept; ordinary task and same-object gesture paths do not use it. */
   private DurableHandoffHandler durableHandoffHandler;
   /** Exact physical root controlled by the durable operation gate; never inferred from task class. */
   private OperationGatedTask durableGate;
   private Task durablePhysicalRoot;

   /** How many of the newest task boundaries keep their origin; an older one is no longer known. */
   static final int TASK_BOUNDARY_LOG_SIZE = 16;
   private final Object taskBoundaryLock = new Object();
   /**
    * Monotonic task generation: advances at every start or replacement of the user task, at every cancellation or
    * durable terminal stop of an unfinished one, and at a durable failure or cancellation after its root was handed off
    * ({@link #observeDurableTerminal}), whoever causes it. A transient gesture overlay, its resume, higher-priority
    * preemption and a nonterminal durable handoff are not task boundaries and leave it unchanged. Observation only:
    * nothing in this chain reads it.
    */
   private long taskGeneration;
   /** See {@link #jobsAskedFor()}. */
   private volatile int jobsAskedFor;
   /**
    * Per generation (ring index {@code generation % TASK_BOUNDARY_LOG_SIZE}): the captured model command whose
    * dispatch scope ({@link TaskOutcomeTelemetry#currentDispatch()}) caused the boundary, or null when none did (a
    * typed or other external command, a tick callback, a stop).
    */
   private final Object[] taskBoundaryOrigins = new Object[TASK_BOUNDARY_LOG_SIZE];
   /**
    * The durable operation whose root this chain bound last, that root and the task generation right after its install
    * (observation only; kept after a handoff detaches the root, so a later durable terminal can still be placed).
    */
   private UUID durableObservedOperation;
   private Task durableObservedRoot;
   private long durableObservedGeneration;
   /** The durable operation whose terminal outcome was last applied as a task boundary: a replay is a no-op. */
   private UUID durableTerminalApplied;

   /**
    * The current task generation and the origins of its newest boundaries.
    *
    * @param origins the origins of generations {@code generation - origins.size() + 1 .. generation}, oldest first; an
    *                element is null when no captured model command caused that boundary
    */
   public record TaskBoundaries(long generation, List<Object> origins) {
   }

   public UserTaskChain(TaskRunner runner) {
      this(runner, RuntimeMode.LIVE);
   }

   UserTaskChain(TaskRunner runner, RuntimeMode runtimeMode) {
      super(runner);
      this.runtimeMode = java.util.Objects.requireNonNull(runtimeMode, "runtimeMode");
   }

   /**
    * The certified-safe-to-resume set (audit 2026-06). A gesture-suspended user task is only stashed and
    * resumed when it is one of these — every other task type falls through to the original overwrite-drop
    * (no resume) behaviour. These four re-initialize correctly from {@code onStart()} on a {@code reset()}
    * re-run and have no non-idempotent world-mutation side effects on re-run:
    * <ul>
    *   <li>{@link ResourceTask} (incl. {@code CraftMacroResourceTask} and the {@code CollectMeat}/
    *       {@code CollectFood} subclasses) — {@code isFinished()} re-checks live inventory every tick;
    *       already-met targets complete on the first tick, never duplicating work.</li>
    *   <li>{@link FollowPlayerTask} — empty {@code onStart()}; self-terminates if the target is gone.</li>
    *   <li>{@link MineBlockTask} — {@code onStart()} re-arms {@code Phase.RESOLVING}; re-resolves the block
    *       from the live world.</li>
    *   <li>{@link GatherLooseItemsTask} — {@code onStart()} re-arms {@code Phase.SCANNING}; rescans drops
    *       from the current position.</li>
    * </ul>
    * Stateful tracked tasks (smith/smelt/resolve-storage/deposit/label) and every container/build/combat
    * write task are deliberately excluded — resuming them would freeze the StepExecution chain, double-apply
    * a side effect, or report a false success.
    */
   private static boolean isResumeSafe(Task task) {
      return task instanceof TransientlyResumableTask
            || task instanceof ResourceTask
            || task instanceof FollowPlayerTask
            || task instanceof MineBlockTask
            || task instanceof GatherLooseItemsTask;
   }

   /** A task boundary: the generation advances, tagged with the captured model command dispatching on this thread. */
   private void advanceTaskGeneration() {
      Object origin = TaskOutcomeTelemetry.currentDispatch();
      synchronized (this.taskBoundaryLock) {
         advanceTaskGenerationLocked(origin);
      }
   }

   private void advanceTaskGenerationLocked(Object origin) {
      this.taskGeneration++;
      this.taskBoundaryOrigins[(int) Math.floorMod(this.taskGeneration, (long) TASK_BOUNDARY_LOG_SIZE)] = origin;
   }

   /**
    * The durable terminal boundary of {@code operationId}: once per operation (a replay or the attached teardown after
    * it is a no-op), and never owned by a model command (the durable coordinator causes it, not a dispatch).
    */
   private boolean advanceForDurableTerminalLocked(UUID operationId) {
      if (operationId != null) {
         if (operationId.equals(this.durableTerminalApplied)) {
            return false;
         }
         this.durableTerminalApplied = operationId;
      }
      advanceTaskGenerationLocked(null);
      return true;
   }

   /** The durable operation bound to {@code root} on this chain, or null when the chain never bound it. */
   private UUID durableOperationOf(Task root) {
      if (root == null) {
         return null;
      }
      if (this.durableGate != null && this.durablePhysicalRoot == root) {
         return this.durableGate.operationId();
      }
      synchronized (this.taskBoundaryLock) {
         return this.durableObservedRoot == root ? this.durableObservedOperation : null;
      }
   }

   /**
    * Observation only: the durable coordinator committed a terminal outcome for {@code operationId}, whether its root is
    * attached, suspended or detached by a handoff. A failure or cancellation ends that task for good and is a task
    * boundary unless a later boundary already ended it here (its root was replaced or cancelled, or another task started
    * after the handoff). A success is none (the conversation's own command reports it). Applied at most once per
    * operation; task execution, resume and deadlines are untouched.
    *
    * @return true when the task generation advanced
    */
   public boolean observeDurableTerminal(UUID operationId, ChainTicketState terminalState) {
      if (operationId == null || terminalState == null || terminalState == ChainTicketState.SUCCEEDED) {
         return false;
      }
      synchronized (this.taskBoundaryLock) {
         if (operationId.equals(this.durableTerminalApplied)) {
            return false;
         }
         if (operationId.equals(this.durableObservedOperation)) {
            Task root = this.durableObservedRoot;
            boolean attached = root != null && (this.mainTask == root || this.suspendedTask == root);
            if (!attached && this.taskGeneration != this.durableObservedGeneration) {
               // Superseded: the boundary that replaced or cancelled this root, or started a task after its handoff,
               // already retired whatever belonged to it.
               this.durableTerminalApplied = operationId;
               return false;
            }
         }
         // Attached, detached with no task boundary since its install, or never bound here (unprovable: retire).
         return advanceForDurableTerminalLocked(operationId);
      }
   }

   /** The current task generation (cheap read; see {@link #taskBoundaries()} for the origins). */
   public long taskGeneration() {
      synchronized (this.taskBoundaryLock) {
         return this.taskGeneration;
      }
   }

   /**
    * Counts the jobs that this chain got, except those she chose herself in her free time. By it a saved plan that paused
    * for a fight sees that somebody gave her another job meanwhile. A gesture and the resume after it are no jobs.
    */
   public int jobsAskedFor() {
      return this.jobsAskedFor;
   }

   /** The current task generation and the origins of up to {@link #TASK_BOUNDARY_LOG_SIZE} newest boundaries. */
   public TaskBoundaries taskBoundaries() {
      synchronized (this.taskBoundaryLock) {
         int kept = (int) Math.min(this.taskGeneration, TASK_BOUNDARY_LOG_SIZE);
         List<Object> origins = new ArrayList<>(kept);
         for (long generation = this.taskGeneration - kept + 1; generation <= this.taskGeneration; generation++) {
            origins.add(this.taskBoundaryOrigins[(int) Math.floorMod(generation, (long) TASK_BOUNDARY_LOG_SIZE)]);
         }
         return new TaskBoundaries(this.taskGeneration, Collections.unmodifiableList(origins));
      }
   }

   /** Terminalizes and resolves a detached submission without letting callback re-entry orphan work. */
   private void abandonAndFinishSuspended(Task task, Runnable onFinish) {
      abandonAndFinishSuspended(task, onFinish, StopReason.CANCELLED_SUPERSEDED);
   }

   private void abandonAndFinishSuspended(Task task, Runnable onFinish, StopReason cancellationReason) {
      OperationGatedTask capturedGate = this.durablePhysicalRoot == task ? this.durableGate : null;
      CompletionContext previous = this.currentCompletionContext;
      this.currentCompletionContext = new CompletionContext(cancellationReason);
      try {
         drainTerminalActions(() -> stopDetachedTask(task),
               () -> finishReplacedCallback(onFinish, cancellationReason));
      } finally {
         if (capturedGate != null) clearDurableRoot(capturedGate, task);
         this.currentCompletionContext = previous;
      }
   }

   /** Reports the end of a saved plan that was cancelled while no step of it was here: its command ends as cancelled too. */
   public void reportCancelled(StopReason reason, Runnable report) {
      CompletionContext previous = this.currentCompletionContext;
      this.currentCompletionContext = new CompletionContext(reason);
      try {
         report.run();
      } finally {
         this.currentCompletionContext = previous;
      }
   }

   private static void stopDetachedTask(Task task) {
      if (task == null || task.stopped()) return;
      if (task.isTransientlySuspended()) task.abandonTransientResume();
      else task.stop(null);
   }

   /** Each cleanup owns a separate attempt; a failing hook cannot prevent a later callback. */
   private static void drainTerminalActions(Runnable... actions) {
      Throwable firstFailure = null;
      for (Runnable action : actions) {
         try {
            if (action != null) action.run();
         } catch (RuntimeException | Error failure) {
            if (firstFailure == null) firstFailure = failure;
            else if (failure != firstFailure) firstFailure.addSuppressed(failure);
         }
      }
      if (firstFailure instanceof RuntimeException failure) throw failure;
      if (firstFailure instanceof Error failure) throw failure;
   }

   private void finishReplacedCallback(Runnable onFinish, StopReason cancellationReason) {
      boolean alreadyFiring = this.firingReplacedTerminal;
      this.firingReplacedTerminal = true;
      try {
         finishCallback(onFinish, cancellationReason);
      } finally {
         this.firingReplacedTerminal = alreadyFiring;
      }
   }

   public CompletionContext currentCompletionContext() {
      return this.currentCompletionContext;
   }

   private void finishCallback(Runnable onFinish, StopReason cancellationReason) {
      if (onFinish == null) return;
      CompletionContext previous = this.currentCompletionContext;
      this.currentCompletionContext = new CompletionContext(cancellationReason);
      try {
         onFinish.run();
      } finally {
         this.currentCompletionContext = previous;
      }
   }

   private static Runnable once(Runnable delegate) {
      if (delegate == null) {
         return null;
      }
      java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
      return () -> {
         if (fired.compareAndSet(false, true)) {
            delegate.run();
         }
      };
   }

   private void finishSkippedGesture(PlayerEngineController mod, Runnable onFinish) {
      try {
         AgentSideEffects.reportActiveTaskGestureSuppressedOnce(mod);
      } catch (RuntimeException reportFailure) {
         // Reporting is best-effort; never strand the skipped command callback.
         LOGGER.warn("Unable to report a gesture skipped for an active task", reportFailure);
      }
      Runnable skippedGestureOnFinish = once(onFinish);
      if (skippedGestureOnFinish != null) {
         boolean alreadyFiring = this.firingReplacedTerminal;
         this.firingReplacedTerminal = true;
         try {
            finishCallback(skippedGestureOnFinish, null);
         } finally {
            this.firingReplacedTerminal = alreadyFiring;
         }
      }
   }

   private static String prettyPrintTimeDuration(double seconds) {
      int minutes = (int)(seconds / 60.0);
      int hours = minutes / 60;
      int days = hours / 24;
      String result = "";
      if (days != 0) {
         result = result + result + " days ";
      }

      if (hours != 0) {
         result = result + result + " hours ";
      }

      if (minutes != 0) {
         result = result + result + " minutes ";
      }

      if (!result.isEmpty()) {
         result = result + "and ";
      }

      return result + result;
   }

   @Override
   protected void onTick() {
      if (this.runtimeMode == RuntimeMode.DETACHED_SELF_TEST
            || PlayerEngineController.inGame()) {
         if (this.mainTask != null && this.mainTask == this.durablePhysicalRoot
               && this.durableGate != null && !this.durableGate.isTaskTickAllowed()) {
            return;
         }
         super.onTick();
      }
   }

   @Override
   public void onInterrupt(com.player2.playerengine.tasks.base.TaskChain other) {
      Task current = this.mainTask;
       if (current != null && this.durableHandoffHandler != null
            && this.durableHandoffHandler.begin(current, other)) {
         // Phase 1 closed authority. Framework interruption must prepare the exact root before any
         // bridge captures it; phase 2 begins the durable capture only after this returns.
         boolean preparedBeforeFirstTick = current.isAssigned() && !current.isActive()
               && current.discardAssignedBeforeFirstTick();
         if (!preparedBeforeFirstTick) {
            super.onInterrupt(other);
         }
         this.durableHandoffHandler.afterFrameworkQuiesce(
               current, other, preparedBeforeFirstTick || current.isTransientlySuspended());
         return;
      }
      super.onInterrupt(other);
   }

   /** Installs the one controller-owned durable interruption intercept. */
   public void setDurableHandoffHandler(DurableHandoffHandler handler) {
      this.durableHandoffHandler = handler;
   }

   /** Binds the exact installed task to its closed-by-default durable scheduler gate. */
   public boolean bindDurableRoot(OperationGatedTask gate, Task expectedRoot) {
      if (gate == null || expectedRoot == null || this.mainTask != expectedRoot) {
         return false;
      }
      this.durableGate = gate;
      this.durablePhysicalRoot = expectedRoot;
      synchronized (this.taskBoundaryLock) {
         this.durableObservedOperation = gate.operationId();
         this.durableObservedRoot = expectedRoot;
         this.durableObservedGeneration = this.taskGeneration;
      }
      return true;
   }

   /** Clears only the matching durable binding; a stale operation cannot unguard newer work. */
   public boolean clearDurableRoot(OperationGatedTask gate, Task expectedRoot) {
      if (this.durableGate != gate || this.durablePhysicalRoot != expectedRoot) {
         return false;
      }
      this.durableGate = null;
      this.durablePhysicalRoot = null;
      return true;
   }

   /**
    * Detaches the exact quiesced root without firing its attempt callback. Ticket ownership must
    * already be durably acknowledged before this method is called.
    */
   public boolean detachForDurableHandoff(Task expectedRoot) {
      if (expectedRoot == null) {
         return false;
      }
      if (this.mainTask == null && expectedRoot.stopped()) return false;
      if (this.mainTask != expectedRoot) return false;
      if (!expectedRoot.stopped() && !expectedRoot.detachAfterDurableCheckpoint()
            && !expectedRoot.discardAssignedBeforeFirstTick()) {
         // A durable handoff may only detach the framework object prepared by the task's explicit
         // transient checkpoint contract. Ordinary stop/abandon hooks are terminal and must not fire.
         return false;
      }
      this.mainTask = null;
      this.currentOnFinish = null;
      this.suspendedTask = null;
      this.suspendedOnFinish = null;
      this.suspendedTaskResumePrepared = false;
      this.pendingGestureResumeOwnership = false;
      clearDurableRoot(this.durableGate, expectedRoot);
      return true;
   }

   /**
    * Terminal-only teardown for a durable root. Unlike a recoverable handoff this may stop an
    * actively assigned root, but it always suppresses the task-attempt callback because the durable
    * coordinator owns the operation terminal callback. A normally reaped root is already detached.
    */
   public boolean detachForDurableTerminal(Task expectedRoot) {
      if (expectedRoot == null) {
         return false;
      }
      UUID operationId = durableOperationOf(expectedRoot);
      if (this.suspendedTask == expectedRoot) {
         if (!expectedRoot.isFinished()) {
            // A durable terminal stop of the unfinished suspended root is a task boundary (once per operation).
            synchronized (this.taskBoundaryLock) {
               advanceForDurableTerminalLocked(operationId);
            }
         }
         if (!expectedRoot.stopped()) {
            if (expectedRoot.isTransientlySuspended()) {
               expectedRoot.abandonTransientResume();
            } else {
               expectedRoot.stop(null);
            }
         }
         this.suspendedTask = null;
         this.suspendedOnFinish = null;
         this.suspendedTaskResumePrepared = false;
         this.pendingGestureResumeOwnership = false;
         clearDurableRoot(this.durableGate, expectedRoot);
         return true;
      }
      if (this.mainTask == null) {
         if (!expectedRoot.stopped() && !expectedRoot.isFinished()) {
            return false;
         }
      } else if (this.mainTask != expectedRoot) {
         return false;
      } else {
         if (!expectedRoot.isFinished()) {
            // A durable terminal stop of the unfinished active root is a task boundary (once per operation).
            synchronized (this.taskBoundaryLock) {
               advanceForDurableTerminalLocked(operationId);
            }
         }
         if (!expectedRoot.stopped()) {
            if (expectedRoot.isTransientlySuspended()) {
               expectedRoot.abandonTransientResume();
            } else {
               expectedRoot.stop(null);
            }
         }
         this.mainTask = null;
      }
      this.currentOnFinish = null;
      this.suspendedTask = null;
      this.suspendedOnFinish = null;
      this.suspendedTaskResumePrepared = false;
      this.pendingGestureResumeOwnership = false;
      clearDurableRoot(this.durableGate, expectedRoot);
      return true;
   }

   /**
    * Quiesces the exact scheduler-owned root through the ordinary transient-resume lifecycle.
    * The caller must close the operation mutation gate before invoking this method.
    */
   public boolean prepareForDurableHandoff(
         Task expectedRoot,
         TaskSuspensionCause cause) {
      if (expectedRoot == null || cause == null
            || this.mainTask != expectedRoot || expectedRoot.stopped()) {
         return false;
      }
      expectedRoot.interrupt(null, cause);
      return expectedRoot.isTransientlySuspended();
   }

   public interface DurableHandoffHandler {
      /** Returns true only after the operation mutation gate has been synchronously closed. */
      boolean begin(Task currentRoot, com.player2.playerengine.tasks.base.TaskChain interruptingChain);

      void afterFrameworkQuiesce(Task currentRoot,
            com.player2.playerengine.tasks.base.TaskChain interruptingChain,
            boolean checkpointPrepared);
   }

   public void cancel(PlayerEngineController mod) {
      cancel(mod, StopReason.CANCELLED_OPERATOR);
   }

   public void cancel(PlayerEngineController mod, StopReason cancellationReason) {
      java.util.Objects.requireNonNull(cancellationReason, "cancellationReason");
      Task cancelledTask = this.mainTask;
      Runnable cancelledOnFinish = this.currentOnFinish;
      Task abandonedTask = this.suspendedTask;
      Runnable abandonedOnFinish = this.suspendedOnFinish;
      OperationGatedTask capturedGate = this.durableGate;
      Task capturedDurableRoot = this.durablePhysicalRoot;
      // Detach every old owner before hooks or callbacks can throw or install fresh work.
      this.mainTask = null;
      this.currentOnFinish = null;
      this.suspendedTask = null;
      this.suspendedOnFinish = null;
      this.suspendedTaskResumePrepared = false;
      this.getTasks().clear();
      if (cancelledTask != null || abandonedTask != null) {
         // A cancellation is a task boundary, recorded before any callback can observe or replace the task.
         advanceTaskGeneration();
      }
      CompletionContext previous = this.currentCompletionContext;
      this.currentCompletionContext = new CompletionContext(cancellationReason);
      try {
         // Quiesce both old physical roots before either callback may install a replacement.
         drainTerminalActions(
               () -> stopDetachedTask(cancelledTask),
               () -> stopDetachedTask(abandonedTask),
               () -> { if (this.runtimeMode == RuntimeMode.LIVE) mod.getBaritone().getPathingBehavior().forceCancel(); },
               () -> { if (this.runtimeMode == RuntimeMode.LIVE) mod.getBaritone().getInputOverrideHandler().clearAllKeys(); },
               () -> finishCallback(cancelledOnFinish, cancellationReason),
               () -> finishReplacedCallback(abandonedOnFinish, cancellationReason));
      } finally {
         if (capturedGate != null) clearDurableRoot(capturedGate, capturedDurableRoot);
         this.currentCompletionContext = previous;
      }
   }

   @Override
   public float getPriority() {
      return 50.0F;
   }

   @Override
   public String getName() {
      return "User Tasks";
   }

   public void runTask(PlayerEngineController mod, Task task, Runnable onFinish) {
      this.runTaskInternal(mod, task, onFinish, false);
   }

   /** Tracked-step install path: equality must not retain a task whose callback closes over another instance. */
   public void runTaskReplacing(PlayerEngineController mod, Task task, Runnable onFinish) {
      this.runTaskInternal(mod, task, onFinish, true);
   }

   /**
    * True only while a superseded task's terminal callback is being drained. A tracked task
    * submitted from that callback is stale ownership and must be rejected before its adapter can
    * supersede the already-installed authoritative execution.
    */
   public boolean rejectsReentrantTrackedSubmission() {
      return this.firingReplacedTerminal && !this.resumingSuspended;
   }


   private static void reportJobInstalled(PlayerEngineController mod) {
      try {
         AutonomyRun run = AutonomyRun.current();
         AutonomyService.jobInstalled(run);
         AutonomyPulse pulse = run == AutonomyRun.NONE ? mod.currentAutonomyPulse() : null;
         AutonomyHold hold = pulse == null ? AutonomyHold.NONE : pulse.hold();
         if (hold == AutonomyHold.ORDER || hold == AutonomyHold.STOPPED) {
            LOGGER.info("[Autonomy] A job without a run was installed; the hold {} stays", hold);
         }
      } catch (RuntimeException failure) {
         LOGGER.warn("[Autonomy] The installed job could not be reported: {}", failure.getClass().getSimpleName());
      }
   }

   private void runTaskInternal(
         PlayerEngineController mod,
         Task task,
         Runnable onFinish,
         boolean forceReplace) {
      // A callback belonging to a task that has just been superseded is stale ownership. If it
      // synchronously tries to submit the old command's next step, keep the already-installed new
      // task authoritative. Tracked callers detect the non-retention on return and resolve their
      // submission fail-clean; terminalizing here also gives typed tasks a truthful outcome.
      if (this.firingReplacedTerminal && !this.resumingSuspended) {
         task.controller = mod;
         task.reset();
         task.stop(null);
         Runnable rejectedOnFinish = once(onFinish);
         if (rejectedOnFinish != null) {
            finishCallback(rejectedOnFinish, StopReason.CANCELLED_SUPERSEDED);
         }
         return;
      }
      // Work gate (staging-only feature) reserved this companion after quiescence was proven: no task starts. The task is
      // terminalized and its callback resolves once as an operator cancellation, never as a success.
      // The same for the task of a run that a stop dropped, for example of a plan or a saved ticket that comes late.
      if (!CompanionWorkGate.allowsInFlightWork(mod)
            || (!this.resumingSuspended && AutonomyRun.current().dropped())) {
         task.controller = mod;
         task.reset();
         task.stop(null);
         Runnable rejectedOnFinish = once(onFinish);
         if (rejectedOnFinish != null) {
            finishCallback(rejectedOnFinish, StopReason.CANCELLED_OPERATOR);
         }
         return;
      }
      try {
         if (mod.getOwner() != null) {
            TelemetryRecorder.record(mod.getOwner().getUUID(),
                  SummaryContributionRecord.taskStart(task.getClass().getSimpleName()));
         }
      } catch (Throwable ignored) {
         // Task telemetry is bounded and cannot change task installation.
      }
      Debug.logMessage("User Task Set: " + task.toString());

      boolean incomingIsFollow = task instanceof FollowPlayerTask;
      boolean incomingIsGesture = task instanceof BodyLanguageTask;
      Task replacedGestureTask = this.mainTask instanceof BodyLanguageTask
            && !this.mainTask.stopped()
            ? this.mainTask
            : null;
      // Captured BEFORE setTask() overwrites this.mainTask — the diag flag must reflect reality at
      // the moment of overwrite, not after the task has already been cleared (the old bug logged
      // followWasActive=false at gesture-start because the overwrite ran first).
      boolean existingIsFollow = this.mainTask instanceof FollowPlayerTask
            && !this.mainTask.stopped();
      Task finishedExistingTask = this.mainTask != null
            && this.mainTask.isFinished()
            && !(this.mainTask instanceof BodyLanguageTask)
            ? this.mainTask
            : null;
      boolean existingIsActive = this.mainTask != null
            && (this.mainTask.isActive() || this.mainTask.isAssigned())
            && !this.mainTask.stopped()
            && !this.mainTask.isFinished()
            && !(this.mainTask instanceof BodyLanguageTask);
      Task existingTask = existingIsActive ? this.mainTask : null;
      boolean installAsTransientOverlay = false;

      // Cosmetic gestures must not replace an authoritative task that lacks a safe restart.
      // Active typed tasks are also skipped before checkpoint preparation: a declined checkpoint
      // is terminal by contract, so probing it merely for animation would itself destroy the task.
      // Assigned-but-not-started typed tasks may still be detached without touching live state.
      boolean activeTypedTask = existingTask instanceof TransientlyResumableTask
            && existingTask.isActive();
      if (!this.resumingSuspended && incomingIsGesture && existingTask != null
            && (!isResumeSafe(existingTask) || activeTypedTask)) {
         LOGGER.info("[FollowDiag] TASK-SKIP: authoritative task '{}' retains the user chain; gesture '{}' skipped",
               existingTask.toString(), task.toString());
         finishSkippedGesture(mod, onFinish);
         return;
      }
      if (!this.resumingSuspended && !incomingIsGesture) {
         // A genuine start or replacement is a task boundary, recorded before any replaced or dropped task's callback
         // fires; a gesture overlay and the resume of its suspended task are transient and are not.
         advanceTaskGeneration();
         if (!AutonomyRun.current().ownChoice()) this.jobsAskedFor++;
      }

      // Transient-overlay rule: only a statically safe legacy task, or a typed task assigned before
      // its first tick, can reach this path. Intrinsically unsafe and active typed tasks returned
      // above with both tasks' callbacks still owned by their original commands.
      Task droppedSuspendedTask = null;
      Runnable droppedSuspendedOnFinish = null;
      if (!this.resumingSuspended) {
         if (incomingIsGesture && existingTask != null) {
            this.suspendedTask = existingTask;
            this.suspendedOnFinish = this.currentOnFinish;  // save BEFORE overwrite below
             boolean willResume = isResumeSafe(existingTask);
             if (willResume && existingTask instanceof TransientlyResumableTask) {
                // Active typed tasks were rejected above. An assigned task has no live state to
                // checkpoint and can be detached without invoking a terminal stop hook.
                willResume = existingTask.isAssigned() && !existingTask.isActive();
                installAsTransientOverlay = willResume;
             } else if (willResume && existingTask.isAssigned()) {
                installAsTransientOverlay = true;
             }
            this.suspendedTaskResumePrepared = willResume;
            if (existingIsFollow) {
               LOGGER.info("[FollowDiag] FOLLOW-SUSPEND: active follow '{}' suspended by transient gesture '{}' (will resume on finish)",
                     existingTask.toString(), task.toString());
            } else if (willResume) {
               LOGGER.info("[FollowDiag] TASK-SUSPEND: resume-safe task '{}' suspended by transient gesture '{}' (will resume on finish)",
                     existingTask.toString(), task.toString());
            }
         } else if (!incomingIsGesture) {
            // Genuine replacement task: cancel any suspended task for good (matches pre-regression behaviour).
            if (this.suspendedTask != null) {
               if (this.suspendedTask instanceof FollowPlayerTask) {
                  LOGGER.info("[FollowDiag] FOLLOW-SUSPEND-CLEAR: genuine task '{}' replaces follow; suspended follow discarded",
                        task.toString());
               } else {
                  LOGGER.info("[FollowDiag] TASK-SUSPEND-CLEAR: genuine task '{}' replaces suspended task '{}'; discarded",
                        task.toString(), this.suspendedTask.toString());
               }
            }
            // FAIL-CLEAN (mirror of TASK-DROP-FINISH in onTaskFinish): the suspended task carries a
            // stashed StepExecution terminal (suspendedOnFinish). Pre-fix we nulled it WITHOUT firing,
            // so the suspended step's StepExecution never left RUNNING and hung forever (live: a follow
            // suspended by a gesture, then discarded by a genuine 'give' — follow_player stuck RUNNING
            // 571s while User task <Idle>). Fire the stashed onFinish so the dropped step resolves to a
            // truthful FAILED stop (the dropped task has isFinished()==false, stopped()==true, so the
            // adapter records FATAL:task_stopped_without_finish; untracked tasks' stashed onFinish is a
            // harmless no-op). RE-ENTRANCY: capture into a local and null BOTH fields BEFORE .run(), so
            // the chain sees a clean suspend slot if firing re-enters runTask/onTaskFinish.
            droppedSuspendedTask = this.suspendedTask;
            droppedSuspendedOnFinish = this.suspendedOnFinish;
            this.suspendedTask = null;
            this.suspendedOnFinish = null;
            this.suspendedTaskResumePrepared = false;
         }
      }

      // TWIN of the SUSPEND-DROP-FINISH fix: a genuine task that DIRECTLY replaces an ACTIVE
      // (non-suspended) tracked task orphans that active task's StepExecution the same way. setTask()
      // below calls oldTask.stop(task) (-> stopped()==true, isFinished()==false) but never invokes
      // onTaskFinish for it, and currentOnFinish (the active task's terminal) is overwritten with the
      // incoming onFinish WITHOUT firing it — so a tracked active step (e.g. a 'get'/'mine'/'follow')
      // replaced mid-flight by another genuine command would hang RUNNING forever. We fire the
      // about-to-be-lost currentOnFinish fail-clean (the adapter records FATAL:task_stopped_without_
      // finish; untracked tasks' onFinish is a harmless no-op). EXCLUDED, deliberately:
      //   - gesture suspend (incomingIsGesture): currentOnFinish was just stashed into suspendedOnFinish
      //     above and is restored/fired on gesture finish — firing here would double-resolve the step.
      //   - resume (resumingSuspended): the restored terminal must survive the re-run.
      //   - firingReplacedTerminal: this is a RE-ENTRANT inner call triggered by an outer fire (below);
      //     the "existingTask" it sees is the outer's just-installed, never-actually-run incoming task,
      //     whose terminal must NOT be fired here — that would orphan/double-resolve the chain.
      //
      // ORDERING (the re-entrancy fix): the replaced terminal is fired LAST, only AFTER the incoming
      // task is fully installed (currentOnFinish=onFinish AND setTask(task) committed). The old code
      // fired it FIRST, while mainTask still pointed at the replaced task and before the incoming task
      // was installed; a synchronous re-entry (agentic onComplete -> next step, or CommandExecutor ->
      // next part) then ran a nested runTask that installed its own task, only for the OUTER tail
      // (currentOnFinish=onFinish; setTask(task)) to overwrite it — orphaning the inner step RUNNING
      // forever (the exact failure this fix prevents). Firing last means the outer frame has no
      // installation tail after the fire, so a re-entrant inner install survives.
      Runnable replacedActiveOnFinish = null;
      if (existingTask != null && !this.resumingSuspended
            && !incomingIsGesture && !this.firingReplacedTerminal) {
         replacedActiveOnFinish = this.currentOnFinish;
      }
      Runnable finishedExistingOnFinish = null;
      if (finishedExistingTask != null
            && !this.resumingSuspended && !this.firingReplacedTerminal) {
         finishedExistingOnFinish = this.currentOnFinish;
      }
      Runnable replacedGestureOnFinish = null;
      if (replacedGestureTask != null
            && !this.resumingSuspended && !this.firingReplacedTerminal) {
         replacedGestureOnFinish = this.currentOnFinish;
      }

      // Overwrite currentOnFinish AFTER the suspend logic has had a chance to save it above (and after
      // the replaced-active terminal has been captured into the local above).
      this.currentOnFinish = once(onFinish);

      if (existingIsFollow && !(incomingIsGesture && this.suspendedTask != null)) {
         LOGGER.info("[FollowDiag] FOLLOW-OVERWRITE: active follow '{}' being replaced by '{}' (incoming isFollow={})",
               this.mainTask.toString(), task.toString(), incomingIsFollow);
      }
      if (incomingIsFollow) {
         LOGGER.info("[FollowDiag] FOLLOW-START: FollowPlayerTask assigned to UserTaskChain (existingFollowActive={})",
               existingIsFollow);
      }

      this.taskStopwatch.begin();
      if (installAsTransientOverlay) {
         this.replaceTaskAfterTransientSuspend(task);
      } else if (forceReplace || replacedGestureTask != null) {
         this.replaceTask(task);
      } else {
         this.setTask(task);
      }
      if (this.runtimeMode == RuntimeMode.LIVE) {
         mod.getTaskRunner().enable();
         if (mod.getModSettings().failedToLoad()) {
            Debug.logWarning("Settings file failed to load at some point. Check logs for more info, or delete the file to re-load working settings.");
         }
      }
      if (!this.resumingSuspended && !incomingIsGesture) {
         // The one place that ends an order or a stop, before a replaced task reports its end.
         reportJobInstalled(mod);
      }

      // SUSPEND-DROP-FINISH, also fired LAST: the incoming task is fully installed before a dropped
      // suspended terminal can synchronously submit another task. The shared guard prevents that
      // inner install from firing the never-run incoming terminal, and there is no outer install tail.
      if (droppedSuspendedTask != null) {
         LOGGER.info("[FollowDiag] SUSPEND-DROP-FINISH: genuine task '{}' discards a suspended task; firing its stashed onFinish to resolve the orphaned step (no resume)",
               task.toString());
         this.abandonAndFinishSuspended(droppedSuspendedTask, droppedSuspendedOnFinish);
      }

      // ACTIVE-REPLACE-FINISH, fired LAST: the incoming task is now fully installed (currentOnFinish and
      // mainTask both point at it). Fire the replaced task's stashed terminal to resolve its orphaned
      // StepExecution. firingReplacedTerminal guards the re-entrancy: if this fire synchronously
      // re-enters runTask, that inner call installs its own task and its ACTIVE-REPLACE-FINISH is
      // suppressed (it would otherwise fire THIS incoming task's never-run terminal); because this fire
      // is the last statement here, the inner call's installed task is not subsequently overwritten.
      if (replacedActiveOnFinish != null) {
         LOGGER.info("[FollowDiag] ACTIVE-REPLACE-FINISH: genuine task '{}' directly replaces active task '{}'; firing the replaced task's onFinish to resolve its step (no resume)",
               task.toString(), existingTask.toString());
         this.firingReplacedTerminal = true;
         try {
            finishCallback(replacedActiveOnFinish, StopReason.CANCELLED_SUPERSEDED);
         } finally {
            this.firingReplacedTerminal = false;
         }
      }
      if (finishedExistingOnFinish != null) {
         LOGGER.info("[FollowDiag] ACTIVE-FINISH-DURING-INSTALL: task '{}' reached terminal state before chain reap; firing its onFinish exactly once after installing '{}'",
               finishedExistingTask.toString(), task.toString());
         this.abandonAndFinishSuspended(finishedExistingTask, finishedExistingOnFinish, null);
      }
      if (replacedGestureOnFinish != null) {
         LOGGER.info("[FollowDiag] GESTURE-REPLACE-FINISH: gesture '{}' replaced by '{}'; firing the old gesture callback exactly once",
               replacedGestureTask.toString(), task.toString());
         this.abandonAndFinishSuspended(replacedGestureTask, replacedGestureOnFinish);
      }
   }

   @Override
   protected void onTaskFinish(PlayerEngineController mod) {
      // Durable baseline policy is owned by DefaultStateChain; foreground completion only resolves
      // its own task/callback ownership.
      double seconds = this.taskStopwatch.time();
      Task oldTask = this.mainTask;
      Runnable onFinish = this.currentOnFinish;
      OperationGatedTask capturedGate = oldTask != null && oldTask == this.durablePhysicalRoot
            ? this.durableGate : null;

      // Snapshot transient-overlay resume intent before callbacks can clear or replace it.
      // nulls suspendedTask/suspendedOnFinish — so we must capture both here, up front, while they
      boolean resumeOverlay = oldTask instanceof BodyLanguageTask && !this.resumingSuspended;
      Task resumeTask = resumeOverlay ? this.suspendedTask : null;
      Runnable resumeOnFinish = resumeOverlay ? this.suspendedOnFinish : null;
      boolean resumePrepared = resumeOverlay && this.suspendedTaskResumePrepared;
      // Keep protected ownership visible after the suspended fields are cleared below so stale
      // callback submissions cannot terminalize the still-authoritative tracked execution.
      boolean previousPendingGestureResumeOwnership = this.pendingGestureResumeOwnership;
      this.pendingGestureResumeOwnership = previousPendingGestureResumeOwnership
            || resumeTask != null;
      this.mainTask = null;
      this.currentOnFinish = null;
      try {
      this.suspendedTask = null;
      this.suspendedOnFinish = null;
      this.suspendedTaskResumePrepared = false;

      if (oldTask instanceof FollowPlayerTask) {
         // String.format here is intentional: Log4j lazy-eval doesn't apply but the call is
         // at most once per task completion (not a hot path), and "%.1f" is required to keep
         // the output to 1 decimal place (raw double via {} would emit full precision).
         LOGGER.info("[FollowDiag] FOLLOW-FINISH: FollowPlayerTask ended after {}s; task.isFinished={} task.stopped={}",
               String.format("%.1f", seconds), oldTask.isFinished(), oldTask.stopped());
      }
      drainTerminalActions(
            () -> { if (this.runtimeMode == RuntimeMode.LIVE) mod.getBaritone().getPathingBehavior().forceCancel(); },
            () -> { if (this.runtimeMode == RuntimeMode.LIVE) mod.getBaritone().getInputOverrideHandler().clearAllKeys(); },
            () -> finishCallback(onFinish, null),
            () -> resumeAfterGesture(mod, resumeTask, resumeOnFinish, resumePrepared));
      } finally {
         if (capturedGate != null) clearDurableRoot(capturedGate, oldTask);
         this.pendingGestureResumeOwnership = previousPendingGestureResumeOwnership;
      }

      boolean actuallyDone = this.mainTask == null;
      if (actuallyDone) {
         Debug.logMessage("User task FINISHED. Took %s seconds.", prettyPrintTimeDuration(seconds));
      }
   }

   private void resumeAfterGesture(PlayerEngineController mod, Task resumeTask,
         Runnable resumeOnFinish, boolean resumePrepared) {
      // Transient-overlay finish: a body-language gesture just finished and a non-gesture task was
      // stashed for it. The onFinish callback above (the gesture's finish()) has already run its
      // executor cleanup. Genuine foreground work installed by that callback wins.
      if (resumeTask != null && this.mainTask == null) {
         boolean readyToResume = resumePrepared && isResumeSafe(resumeTask);
         if (readyToResume) {
            // RESUME path (certified-safe set only): re-run the same task object. reset() (via setTask
            // inside runTask) re-arms it from onStart().
            //   - FollowPlayerTask: self-terminates gracefully if target is gone (FOLLOWED_TARGET_GONE).
            //   - ResourceTask (e.g. 'get'): onResourceStart() re-initializes FSM state from live
            //     inventory; already-met item targets cause isFinished() to return true on the first
            //     tick and the task completes cleanly.
            //   - MineBlockTask / GatherLooseItemsTask: onStart() re-arms the resolving/scanning phase.
            // resumeOnFinish restores the original StepExecution terminal callback so the
            // CommandExecutor sequential chain is not dropped.
            if (resumeTask instanceof FollowPlayerTask) {
               LOGGER.info("[FollowDiag] FOLLOW-RESUME: gesture finished, resuming suspended follow '{}'",
                     resumeTask.toString());
            } else {
               LOGGER.info("[FollowDiag] TASK-RESUME: gesture finished, resuming suspended task '{}'",
                     resumeTask.toString());
            }
            this.resumingSuspended = true;
            try {
               Runnable onFinishToRestore = (resumeOnFinish != null) ? resumeOnFinish : () -> {};
               this.runTask(mod, resumeTask, onFinishToRestore);
            } finally {
               this.resumingSuspended = false;
            }
            return;
         } else {
            // FAIL-CLEAN path (non-safe tasks): do NOT re-run the task — it is dropped (overwrite-drop,
            // pre-fix behaviour). But fire its stashed onFinish so a tracked StepExecution resolves
            // instead of hanging the CommandExecutor chain. The stashed callback is the
            // TaskStepExecutorAdapter lambda; the dropped task has isFinished()==false and stopped()==
            // true, so the adapter records a truthful FAILED stop (the gesture interrupted the step)
            // rather than a silent hang or a false success. For an untracked task the stashed onFinish
            // is a harmless no-op, so this is equivalent to the pre-fix drop.
            LOGGER.info("[FollowDiag] TASK-DROP-FINISH: gesture finished, non-resume-safe task '{}' dropped; firing its onFinish to resolve the step (no resume)",
                  resumeTask.toString());
            // The suspended task ends for good: a task boundary.
            advanceTaskGeneration();
            this.abandonAndFinishSuspended(resumeTask, resumeOnFinish);
            // Fall through to done bookkeeping unless the callback installed fresh work.
         }
      } else if (resumeTask != null) {
         LOGGER.info("[FollowDiag] TASK-SUSPEND-CLEAR: task installed during gesture completion; suspended task '{}' discarded",
               resumeTask.toString());
         // The suspended task ends for good: a task boundary (also when a gesture was installed instead).
         advanceTaskGeneration();
         this.abandonAndFinishSuspended(resumeTask, resumeOnFinish);
      }
   }

   /** True when user-owned foreground work is active. */
   public boolean hasActiveNonIdleUserTask() {
      return this.isActive() && this.mainTask != null;
   }

   /** Unambiguous foreground scheduler boundary; baseline policy never contributes here. */
   public boolean hasActiveForegroundTask() {
      return (this.isActive() && this.mainTask != null)
            || this.pendingGestureResumeOwnership || this.suspendedTask != null;
   }

   /** Like {@link #hasActiveForegroundTask}, but a gesture with no job behind it does not count. */
   public boolean hasActiveJob() {
      return hasActiveForegroundTask() && !(this.mainTask instanceof BodyLanguageTask
            && this.suspendedTask == null && !this.pendingGestureResumeOwnership);
   }
}
