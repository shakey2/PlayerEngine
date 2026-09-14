package com.player2.playerengine.chains;

import com.player2.playerengine.player2api.AgentSideEffectsSelfTest;
import com.player2.playerengine.player2api.AgentSideEffects;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.OperationGatedTask;
import com.player2.playerengine.agentic.resume.OperationMutationGate;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TaskRunnerSelfTest;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.movement.BodyLanguageTask;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Controller-free ownership checks for user-task overlays, replacement, and priority resume. */
public final class UserTaskChainSelfTest {
    private UserTaskChainSelfTest() {
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("UserTaskChainSelfTest: all checks passed");
    }

    public static void runAll() {
        preTickCancelResolvesAndClearsAssignment();
        cancelledCommandChainKeepsItsCauseAndCannotAdvance();
        suspendedCancellationAndCallbackFailureDoNotLeakContext();
        cancellationDrainsFailingStopHooks();
        durableCompletionFailureClearsOnlyCapturedBinding();
        gestureCallbackFailureStillResumesRoot();
        preTickReplacementResolvesOldAndRetainsNew();
        nonResumableGestureIsSkippedWithoutDroppingTask();
        activeResumableGestureIsSkippedWithoutCheckpointing();
        idleGestureStillRunsToCompletion();
        gestureBeforeFirstTickPreservesRoot();
        repeatedSameGesturePreservesSuspendedRoot();
        followDuringGestureAbandonsSuspendedRoot();
        replacementCallbackReentryRetainsNewestSubmission();
        higherPriorityChainRestartsSameRoot();
        durableHandoffDetachesWithoutFiringAttemptCallback();
        durableHandoffBeforeFirstTickDiscardsWithoutTerminalCallback();
        durableTerminalDetachHandlesActiveAndAlreadyReapedRoots();
        durableTerminalDetachSuppressesPreStartOverlayRootCallback();
        foregroundBoundaryIsUnambiguous();
        taskCompletionEstablishedDuringTickIsReapedImmediately();
        UnstuckChainSelfTest.runAll();
        TaskRunnerSelfTest.runAll();
        AgentSideEffectsSelfTest.runAll();
    }

    private static void preTickCancelResolvesAndClearsAssignment() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger callbacks = new AtomicInteger();
        chain.runTaskReplacing(null, root, callbacks::incrementAndGet);
        require(root.isAssigned() && chain.getCurrentTask() == root,
                "fresh submission is owned before its first tick");
        chain.cancel(null);
        require(chain.getCurrentTask() == null && root.stopped(),
                "pre-tick cancel clears and seals the assignment");
        require(root.abandonCalls == 1 && callbacks.get() == 1,
                "pre-tick cancel terminalizes and resolves exactly once");
    }

    private static void cancelledCommandChainKeepsItsCauseAndCannotAdvance() {
        UserTaskChain chain = chain();
        FakeResumableTask task = new FakeResumableTask();
        CommandExecutor executor = new CommandExecutor(null) {
            @Override
            public String getCommandPrefix() { return "@"; }

            @Override
            protected UserTaskChain.CompletionContext currentCompletionContext() {
                return chain.currentCompletionContext();
            }
        };
        AtomicInteger tailStarts = new AtomicInteger();
        AtomicInteger freshStarts = new AtomicInteger();
        AtomicInteger freshFinishes = new AtomicInteger();
        AtomicInteger successful = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        AtomicReference<AgentSideEffects.CommandExecutionStopReason> terminal = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean failOnCompletion = new java.util.concurrent.atomic.AtomicBoolean();
        executor.registerNewCommand(new Command("wait", "detached task fixture") {
            @Override
            protected void call(PlayerEngineController mod, ArgParser parser) {
                chain.runTaskReplacing(null, task, () -> {
                    if (failOnCompletion.get()) finishWithError("stopped callback fixture");
                    else finish();
                });
            }
        }, immediateCommand("after", tailStarts), immediateCommand("fresh", freshStarts));
        executor.execute("@wait; after", () -> { }, successful::incrementAndGet,
                note -> { throw new AssertionError("cancelled command cannot report a success note"); },
                result -> { throw new AssertionError("ordinary task cannot report a durable receipt"); },
                reason -> {
                    cancelled.incrementAndGet();
                    terminal.set(new AgentSideEffects.CommandExecutionStopReason.Cancelled("@wait; after", reason));
                    UserTaskChain.CompletionContext cancellation = chain.currentCompletionContext();
                    executor.execute("@fresh", () -> { }, freshFinishes::incrementAndGet,
                            note -> { throw new AssertionError("unexpected fresh-command note"); },
                            result -> { throw new AssertionError("unexpected fresh-command receipt"); },
                            freshCancel -> { throw new AssertionError("fresh command inherited cancellation"); },
                            failure -> { throw new AssertionError(failure); });
                    require(chain.currentCompletionContext() == cancellation,
                            "unrelated immediate dispatch must preserve the outer cancellation frame");
                }, failure -> { throw new AssertionError(failure); });
        chain.tick();
        chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
        chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
        require(terminal.get() instanceof AgentSideEffects.CommandExecutionStopReason.Cancelled stop
                        && stop.reason() == StopReason.CANCELLED_DISCONNECT
                        && cancelled.get() == 1 && successful.get() == 0 && tailStarts.get() == 0,
                "disconnect must resolve once with its typed cause and never run the cancelled tail");
        require(freshStarts.get() == 1 && freshFinishes.get() == 1 && chain.currentCompletionContext() == null,
                "a fresh command dispatched inside cancellation must run without leaking its context");

        executor.execute("@wait; after", successful::incrementAndGet,
                failure -> { throw new AssertionError(failure); });
        chain.tick();
        task.finish();
        chain.tick();
        require(successful.get() == 1 && tailStarts.get() == 1 && cancelled.get() == 1
                        && chain.currentCompletionContext() == null,
                "natural completion after cancellation must still advance and finish its sequence");

        failOnCompletion.set(true);
        executor.execute("@wait; after", () -> { }, successful::incrementAndGet,
                note -> { throw new AssertionError("cancelled command cannot report a note"); },
                result -> { throw new AssertionError("unexpected durable result"); },
                reason -> {
                    require(reason == StopReason.CANCELLED_DISCONNECT,
                            "the lifecycle cause must win over a task's stop-time failure callback");
                    cancelled.incrementAndGet();
                }, failure -> { throw new AssertionError("terminal cancellation became an ordinary error", failure); });
        chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
        require(cancelled.get() == 2 && successful.get() == 1 && tailStarts.get() == 1,
                "a task's error callback during cancellation must resolve once without advancing");
    }

    private static Command immediateCommand(String name, AtomicInteger starts) {
        return new Command(name, "detached immediate fixture") {
            @Override
            protected void call(PlayerEngineController mod, ArgParser parser) {
                starts.incrementAndGet();
                finish();
            }
        };
    }

    private static void suspendedCancellationAndCallbackFailureDoNotLeakContext() {
        UserTaskChain chain = chain();
        java.util.List<StopReason> causes = new java.util.ArrayList<>();
        chain.runTaskReplacing(null, new FakeResumableTask(),
                () -> causes.add(chain.currentCompletionContext().cancellationReason()));
        chain.runTaskReplacing(null, new FakeGesture(),
                () -> causes.add(chain.currentCompletionContext().cancellationReason()));
        chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
        require(causes.equals(java.util.List.of(StopReason.CANCELLED_DISCONNECT, StopReason.CANCELLED_DISCONNECT))
                        && chain.getCurrentTask() == null && chain.currentCompletionContext() == null,
                "terminal cancel must resolve both overlay and suspended root with the same cause");

        for (boolean failSuspendedCallback : new boolean[]{false, true}) {
            FakeResumableTask root = new FakeResumableTask();
            FakeGesture gesture = new FakeGesture();
            AtomicInteger rootCallbacks = new AtomicInteger();
            AtomicInteger gestureCallbacks = new AtomicInteger();
            RuntimeException expected = new RuntimeException("detached gesture callback failure");
            RuntimeException secondary = new RuntimeException("detached suspended callback failure");
            chain.runTaskReplacing(null, root, () -> {
                rootCallbacks.incrementAndGet();
                require(chain.currentCompletionContext().cancellationReason() == StopReason.CANCELLED_DISCONNECT,
                        "draining the suspended root must retain the typed cancellation cause");
                if (failSuspendedCallback) throw secondary;
            });
            chain.runTaskReplacing(null, gesture, () -> {
                gestureCallbacks.incrementAndGet();
                throw expected;
            });
            try {
                chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
                throw new AssertionError("fixture callback failure must propagate");
            } catch (RuntimeException actual) {
                require(actual == expected, "the active callback's original failure must propagate");
                require(failSuspendedCallback
                                ? actual.getSuppressed().length == 1 && actual.getSuppressed()[0] == secondary
                                : actual.getSuppressed().length == 0,
                        "a second callback failure must be retained as suppressed on the original failure");
            }
            chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
            require(rootCallbacks.get() == 1 && gestureCallbacks.get() == 1 && root.stopped() && gesture.stopped()
                            && chain.getCurrentTask() == null && chain.currentCompletionContext() == null,
                    "throwing active callback must still drain both owners once and restore callback context");
        }
    }

    private static void cancellationDrainsFailingStopHooks() {
        for (boolean started : new boolean[]{false, true}) {
            UserTaskChain chain = chain();
            FakeResumableTask root = new FakeResumableTask();
            AtomicInteger callbacks = new AtomicInteger();
            RuntimeException expected = new RuntimeException("detached terminal hook failure");
            root.terminalHook = () -> {
                require(chain.getCurrentTask() == null
                                && chain.currentCompletionContext().cancellationReason() == StopReason.CANCELLED_DISCONNECT,
                        "old ownership must detach and typed cancellation must be visible before a stop hook");
                throw expected;
            };
            chain.runTaskReplacing(null, root, callbacks::incrementAndGet);
            if (started) chain.tick();
            try {
                chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
                throw new AssertionError("stop hook failure must propagate after callback drain");
            } catch (RuntimeException failure) {
                require(failure == expected, "the first stop hook failure must retain its identity");
            }
            chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
            require(callbacks.get() == 1 && root.ordinaryStopCalls + root.abandonCalls == 1
                            && chain.getCurrentTask() == null && chain.currentCompletionContext() == null,
                    "throwing stop/abandon hook must neither orphan nor repeat the old callback");
        }

        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        FakeGesture gesture = new FakeGesture();
        RuntimeException activeHook = new RuntimeException("active hook failure");
        RuntimeException suspendedHook = new RuntimeException("suspended hook failure");
        RuntimeException activeCallback = new RuntimeException("active callback failure");
        RuntimeException suspendedCallback = new RuntimeException("suspended callback failure");
        AtomicInteger activeCallbacks = new AtomicInteger();
        AtomicInteger rootCallbacks = new AtomicInteger();
        root.terminalHook = () -> { throw suspendedHook; };
        gesture.stopHook = () -> { throw activeHook; };
        chain.runTaskReplacing(null, root, () -> { rootCallbacks.incrementAndGet(); throw suspendedCallback; });
        chain.runTaskReplacing(null, gesture, () -> { activeCallbacks.incrementAndGet(); throw activeCallback; });
        chain.tick();
        try {
            chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
            throw new AssertionError("all failing terminal actions must preserve the first failure");
        } catch (RuntimeException failure) {
            require(failure == activeHook && java.util.Arrays.equals(failure.getSuppressed(),
                            new Throwable[]{suspendedHook, activeCallback, suspendedCallback}),
                    "every distinct later terminal failure must be retained on the first failure");
        }
        chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
        require(activeCallbacks.get() == 1 && rootCallbacks.get() == 1 && root.abandonCalls == 1
                        && chain.getCurrentTask() == null && chain.currentCompletionContext() == null
                        && !chain.rejectsReentrantTrackedSubmission(),
                "all failing old owners must drain once and restore callback/replacement context");
    }

    private static void durableCompletionFailureClearsOnlyCapturedBinding() {
        for (boolean cancel : new boolean[]{false, true}) {
            for (boolean installFresh : new boolean[]{false, true}) {
                UserTaskChain chain = chain();
                FakeResumableTask old = new FakeResumableTask();
                FakeResumableTask fresh = new FakeResumableTask();
                OperationGatedTask oldGate = detachedGate();
                OperationGatedTask freshGate = detachedGate();
                AtomicInteger callbacks = new AtomicInteger();
                RuntimeException expected = new RuntimeException("durable-root callback failure");
                chain.runTaskReplacing(null, old, () -> {
                    callbacks.incrementAndGet();
                    if (installFresh) {
                        chain.runTaskReplacing(null, fresh, () -> { });
                        require(chain.bindDurableRoot(freshGate, fresh), "fresh root binding was not installed");
                    }
                    throw expected;
                });
                chain.tick();
                if (!cancel) {
                    old.finish();
                    old.stop();
                }
                require(chain.bindDurableRoot(oldGate, old), "old fixture binding was not installed");
                try {
                    if (cancel) chain.cancel(null, StopReason.CANCELLED_DISCONNECT);
                    else chain.onTaskFinish(null);
                    throw new AssertionError("durable-root callback failure must propagate");
                } catch (RuntimeException failure) {
                    require(failure == expected, "durable cleanup must preserve the callback failure");
                }
                require(callbacks.get() == 1 && !chain.clearDurableRoot(oldGate, old)
                                && chain.currentCompletionContext() == null,
                        "throwing completion must not retain the detached old durable binding");
                require(installFresh
                                ? chain.getCurrentTask() == fresh && !fresh.stopped()
                                        && chain.clearDurableRoot(freshGate, fresh)
                                : chain.getCurrentTask() == null,
                        "old completion cleanup must preserve a fresh callback-installed task and binding");
            }
        }
    }

    private static OperationGatedTask detachedGate() {
        java.util.UUID id = java.util.UUID.randomUUID();
        ChainResumeRuntimePort port = (ChainResumeRuntimePort) java.lang.reflect.Proxy.newProxyInstance(
                ChainResumeRuntimePort.class.getClassLoader(), new Class<?>[]{ChainResumeRuntimePort.class},
                (proxy, method, args) -> { throw new AssertionError("binding fixture must not invoke the runtime port"); });
        return new OperationGatedTask(id, id, new OperationMutationGate(id), port);
    }

    private static void gestureCallbackFailureStillResumesRoot() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        FakeGesture gesture = new FakeGesture();
        AtomicInteger rootCallbacks = new AtomicInteger();
        RuntimeException expected = new RuntimeException("natural gesture callback failure");
        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, gesture, () -> { throw expected; });
        chain.tick();
        gesture.finish();
        try {
            chain.tick();
            throw new AssertionError("gesture callback failure must propagate after restoring its root");
        } catch (RuntimeException failure) {
            require(failure == expected, "unexpected gesture callback failure");
        }
        require(chain.getCurrentTask() == root && root.isAssigned() && rootCallbacks.get() == 0
                        && chain.currentCompletionContext() == null,
                "a natural gesture callback failure must not orphan the suspended logical root");
        chain.tick();
        root.finish();
        chain.tick();
        require(rootCallbacks.get() == 1 && chain.getCurrentTask() == null,
                "restored logical root must still complete exactly once");
    }

    private static void preTickReplacementResolvesOldAndRetainsNew() {
        UserTaskChain chain = chain();
        FakeResumableTask old = new FakeResumableTask();
        FakeResumableTask replacement = new FakeResumableTask();
        AtomicInteger oldCallbacks = new AtomicInteger();
        chain.runTaskReplacing(null, old, oldCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, replacement, () -> { });
        require(chain.getCurrentTask() == replacement && replacement.isAssigned(),
                "replacement retains exact incoming identity");
        require(old.stopped() && old.abandonCalls == 1 && oldCallbacks.get() == 1,
                "replaced pre-tick root cannot be orphaned");
    }

    private static void nonResumableGestureIsSkippedWithoutDroppingTask() {
        UserTaskChain chain = chain();
        FakeNonResumableTask root = new FakeNonResumableTask();
        FakeGesture gesture = new FakeGesture();
        AtomicInteger rootCallbacks = new AtomicInteger();
        AtomicInteger gestureCallbacks = new AtomicInteger();

        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.tick();
        chain.runTaskReplacing(null, gesture, gestureCallbacks::incrementAndGet);

        require(chain.getCurrentTask() == root && root.isActive() && !root.stopped(),
                "non-resume-safe authoritative task remains current after a cosmetic gesture request");
        require(rootCallbacks.get() == 0,
                "skipping a gesture cannot fire the authoritative command completion callback");
        require(gestureCallbacks.get() == 1 && !gesture.isAssigned() && !gesture.stopped(),
                "skipped gesture resolves its own command path without entering the user chain");
    }

    private static void idleGestureStillRunsToCompletion() {
        UserTaskChain chain = chain();
        FakeGesture gesture = new FakeGesture();
        AtomicInteger callbacks = new AtomicInteger();

        chain.runTaskReplacing(null, gesture, callbacks::incrementAndGet);
        chain.tick();
        require(chain.getCurrentTask() == gesture && gesture.isActive(),
                "an idle cosmetic gesture is still admitted normally");
        gesture.finish();
        chain.tick();
        require(chain.getCurrentTask() == null && gesture.stopped() && callbacks.get() == 1,
                "an admitted cosmetic gesture completes exactly once");
    }

    private static void activeResumableGestureIsSkippedWithoutCheckpointing() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        FakeGesture gesture = new FakeGesture();
        FakeNonResumableTask staleContinuation = new FakeNonResumableTask();
        AtomicInteger rootCallbacks = new AtomicInteger();
        AtomicInteger gestureCallbacks = new AtomicInteger();
        AtomicInteger staleCallbacks = new AtomicInteger();

        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.tick();
        chain.runTaskReplacing(null, gesture, () -> {
            gestureCallbacks.incrementAndGet();
            chain.runTaskReplacing(null, staleContinuation, staleCallbacks::incrementAndGet);
        });

        require(chain.getCurrentTask() == root && root.isActive() && !root.stopped(),
                "a cosmetic gesture cannot probe or replace an active typed task");
        require(root.prepareCalls == 0 && rootCallbacks.get() == 0,
                "skipping the gesture preserves the typed task without a destructive checkpoint probe");
        require(gestureCallbacks.get() == 1 && !gesture.isAssigned() && !gesture.stopped()
                        && staleContinuation.stopped() && staleCallbacks.get() == 1,
                "the skipped gesture drains its command path without allowing callback reentry to displace the root");
    }

    private static void gestureBeforeFirstTickPreservesRoot() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger rootCallbacks = new AtomicInteger();
        FakeGesture gesture = new FakeGesture();
        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, gesture, () -> { });
        require(chain.getCurrentTask() == gesture && root.isAssigned() && !root.stopped(),
                "pre-start root is detached without a fake terminal stop");
        chain.tick();
        gesture.finish();
        chain.tick();
        require(chain.getCurrentTask() == root && rootCallbacks.get() == 0,
                "gesture completion restores the exact pre-start root and callback");
        chain.tick();
        require(root.startCalls == 1, "pre-start overlay starts the root exactly once afterward");
    }

    private static void repeatedSameGesturePreservesSuspendedRoot() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger rootCallbacks = new AtomicInteger();
        AtomicInteger firstGestureCallbacks = new AtomicInteger();
        FakeGesture first = new FakeGesture();
        FakeGesture second = new FakeGesture();
        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, first, firstGestureCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, second, () -> { });
        require(chain.getCurrentTask() == second && first.stopped(),
                "equal repeated gesture force-replaces by identity");
        require(firstGestureCallbacks.get() == 1 && root.prepareCalls == 0,
                "repeated overlay resolves only the replaced gesture");
        chain.tick();
        second.finish();
        chain.tick();
        require(chain.getCurrentTask() == root && rootCallbacks.get() == 0,
                "repeated gesture retains the original suspended root");
        chain.tick();
        require(root.startCalls == 1, "pre-start root starts exactly once after repeated overlays");
    }

    private static void followDuringGestureAbandonsSuspendedRoot() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger rootCallbacks = new AtomicInteger();
        AtomicInteger gestureCallbacks = new AtomicInteger();
        FakeGesture gesture = new FakeGesture();
        FollowPlayerTask follow = new FollowPlayerTask("self-test");
        chain.runTaskReplacing(null, root, rootCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, gesture, gestureCallbacks::incrementAndGet);
        chain.runTaskReplacing(null, follow, () -> { });
        require(chain.getCurrentTask() == follow,
                "follow is a genuine replacement while a gesture is active");
        require(root.stopped() && rootCallbacks.get() == 1,
                "follow terminalizes and resolves the suspended root");
        require(gesture.stopped() && gestureCallbacks.get() == 1,
                "follow also resolves the displaced gesture submission");
    }

    private static void replacementCallbackReentryRetainsNewestSubmission() {
        UserTaskChain chain = chain();
        FakeResumableTask old = new FakeResumableTask();
        FakeResumableTask incoming = new FakeResumableTask();
        FakeResumableTask staleReentry = new FakeResumableTask();
        AtomicInteger oldCallbacks = new AtomicInteger();
        AtomicInteger staleCallbacks = new AtomicInteger();
        boolean[] guardedDuringCallback = {false};
        chain.runTaskReplacing(null, old, () -> {
            oldCallbacks.incrementAndGet();
            guardedDuringCallback[0] = chain.rejectsReentrantTrackedSubmission();
            chain.runTask(null, staleReentry, staleCallbacks::incrementAndGet);
        });
        chain.tick();
        chain.runTaskReplacing(null, incoming, () -> { });
        require(chain.getCurrentTask() == incoming,
                "stale replacement callback cannot displace the newest submission");
        require(oldCallbacks.get() == 1 && staleReentry.stopped()
                        && staleReentry.abandonCalls == 1 && staleCallbacks.get() == 1,
                "stale untracked submission is sealed and its command callback drains exactly once");
        require(guardedDuringCallback[0],
                "tracked adapter preflight must see the stale-callback rejection window");
    }

    private static void higherPriorityChainRestartsSameRoot() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        chain.runTaskReplacing(null, root, () -> { });
        chain.tick();
        chain.onInterrupt(new PassiveChain());
        require(root.prepareCalls == 1 && root.isTransientlySuspended(),
                "priority interruption checkpoints the active root");
        chain.tick();
        require(chain.getCurrentTask() == root && root.startCalls == 2,
                "priority return restarts the same logical root");
        require(root.abandonCalls == 0 && root.ordinaryStopCalls == 0,
                "hunger/defense pause does not invoke terminal hooks");
    }

    private static void durableHandoffDetachesWithoutFiringAttemptCallback() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger callbacks = new AtomicInteger();
        boolean[] intercepted = {false};
        chain.setDurableHandoffHandler(new UserTaskChain.DurableHandoffHandler() {
            @Override public boolean begin(Task current, TaskChain interrupting) {
                require(!root.isTransientlySuspended(),
                        "phase-one gate close must precede framework checkpoint preparation");
                intercepted[0] = current == root && interrupting instanceof PassiveChain;
                return true;
            }

            @Override public void afterFrameworkQuiesce(
                    Task current, TaskChain interrupting, boolean checkpointPrepared) {
                require(checkpointPrepared && root.isTransientlySuspended(),
                        "durable capture phase ran before framework checkpoint preparation");
            }
        });
        chain.runTaskReplacing(null, root, callbacks::incrementAndGet);
        chain.tick();
        chain.onInterrupt(new PassiveChain());
        require(intercepted[0] && root.isTransientlySuspended(),
                "durable intercept must close ownership before ordinary quiescence");
        require(chain.detachForDurableHandoff(root),
                "acknowledged handoff must detach the exact root");
        require(chain.getCurrentTask() == null && root.stopped() && callbacks.get() == 0,
                "durable detach must seal the root without firing its attempt callback");
        require(!chain.detachForDurableHandoff(root) && callbacks.get() == 0,
                "duplicate durable detach must be inert");
    }

    private static void durableHandoffBeforeFirstTickDiscardsWithoutTerminalCallback() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        AtomicInteger callbacks = new AtomicInteger();
        boolean[] prepared = {false};
        chain.setDurableHandoffHandler(new UserTaskChain.DurableHandoffHandler() {
            @Override public boolean begin(Task current, TaskChain interrupting) {
                return current == root && interrupting instanceof PassiveChain;
            }

            @Override public void afterFrameworkQuiesce(
                    Task current, TaskChain interrupting, boolean checkpointPrepared) {
                prepared[0] = checkpointPrepared;
            }
        });
        chain.runTaskReplacing(null, root, callbacks::incrementAndGet);
        chain.onInterrupt(new PassiveChain());
        require(prepared[0] && root.stopped() && root.startCalls == 0
                        && root.abandonCalls == 0 && root.ordinaryStopCalls == 0,
                "assigned pre-tick interruption was not a callback-free durable checkpoint");
        require(chain.detachForDurableHandoff(root) && callbacks.get() == 0,
                "assigned pre-tick handoff did not preserve ticket callback ownership");
    }

    private static void durableTerminalDetachHandlesActiveAndAlreadyReapedRoots() {
        UserTaskChain active = chain();
        FakeResumableTask activeRoot = new FakeResumableTask();
        AtomicInteger activeCallbacks = new AtomicInteger();
        active.runTaskReplacing(null, activeRoot, activeCallbacks::incrementAndGet);
        require(active.detachForDurableTerminal(activeRoot) && activeRoot.stopped()
                        && active.getCurrentTask() == null && activeCallbacks.get() == 0,
                "active terminal teardown fired the attempt callback or retained ownership");

        UserTaskChain completed = chain();
        FakeResumableTask completedRoot = new FakeResumableTask();
        AtomicInteger completedCallbacks = new AtomicInteger();
        completed.runTaskReplacing(null, completedRoot, completedCallbacks::incrementAndGet);
        completed.tick();
        completedRoot.finish();
        completed.tick();
        require(completed.getCurrentTask() == null && completedCallbacks.get() == 1,
                "normal completion did not reap before terminal teardown");
        require(completed.detachForDurableTerminal(completedRoot)
                        && completedCallbacks.get() == 1,
                "already-reaped terminal root was not accepted as physically detached");
    }

    private static void durableTerminalDetachSuppressesPreStartOverlayRootCallback() {
        UserTaskChain chain = chain();
        FakeResumableTask root = new FakeResumableTask();
        FakeGesture gesture = new FakeGesture();
        AtomicInteger callbacks = new AtomicInteger();
        chain.runTaskReplacing(null, root, callbacks::incrementAndGet);
        chain.runTaskReplacing(null, gesture, () -> { });
        require(root.isAssigned() && !root.isActive() && !root.stopped(),
                "terminal overlay fixture did not retain the untouched pre-start root");
        require(chain.detachForDurableTerminal(root) && root.stopped()
                        && chain.getCurrentTask() == gesture && callbacks.get() == 0,
                "terminal teardown did not suppress the pre-start overlay root callback");
    }

    private static void foregroundBoundaryIsUnambiguous() {
        UserTaskChain chain = chain();
        require(!chain.hasActiveForegroundTask(), "empty foreground chain reported active");
        FakeResumableTask root = new FakeResumableTask();
        chain.runTaskReplacing(null, root, () -> { });
        require(chain.hasActiveForegroundTask(), "assigned foreground root not reported active");
        chain.tick();
        root.finish();
        chain.tick();
        require(!chain.hasActiveForegroundTask() && chain.getCurrentTask() == null,
                "foreground completion did not reveal callback-free baseline boundary");
    }

    private static void taskCompletionEstablishedDuringTickIsReapedImmediately() {
        UserTaskChain chain = chain();
        CompletesDuringTickTask task = new CompletesDuringTickTask();
        AtomicInteger callbacks = new AtomicInteger();
        chain.runTaskReplacing(null, task, callbacks::incrementAndGet);

        chain.tick();

        require(task.tickCalls == 1 && task.stopped(),
                "same-tick completion was not stopped from its authoritative postcondition");
        require(chain.getCurrentTask() == null && callbacks.get() == 1,
                "same-tick completion did not reap the task and callback exactly once");
    }

    private static UserTaskChain chain() {
        return new UserTaskChain(
                new TaskRunner(null), UserTaskChain.RuntimeMode.DETACHED_SELF_TEST);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class FakeResumableTask extends Task
            implements TransientlyResumableTask {
        private int startCalls;
        private int prepareCalls;
        private int abandonCalls;
        private int ordinaryStopCalls;
        private boolean terminal;
        private Runnable terminalHook;

        private void finish() {
            terminal = true;
        }

        @Override
        protected void onStart() {
            startCalls++;
            terminal = false;
        }

        @Override
        protected Task onTick() {
            return null;
        }

        @Override
        protected void onStop(Task interruptTask) {
            ordinaryStopCalls++;
            terminal = true;
            if (terminalHook != null) terminalHook.run();
        }

        @Override
        public boolean prepareForTransientResume(TaskSuspensionCause cause) {
            prepareCalls++;
            return !terminal;
        }

        @Override
        public void onTransientResumeAbandoned() {
            abandonCalls++;
            terminal = true;
            if (terminalHook != null) terminalHook.run();
        }

        @Override
        public boolean isFinished() {
            return terminal;
        }

        @Override
        protected boolean isEqual(Task other) {
            return other == this;
        }

        @Override
        protected String toDebugString() {
            return "user-chain resumable self-test";
        }
    }

    private static final class FakeNonResumableTask extends Task {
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
        public boolean isFinished() {
            return false;
        }

        @Override
        protected boolean isEqual(Task other) {
            return other == this;
        }

        @Override
        protected String toDebugString() {
            return "user-chain non-resumable self-test";
        }
    }

    private static final class CompletesDuringTickTask extends Task {
        private int tickCalls;
        private boolean finished;

        @Override
        protected void onStart() {
        }

        @Override
        protected Task onTick() {
            tickCalls++;
            finished = true;
            return null;
        }

        @Override
        protected void onStop(Task interruptTask) {
        }

        @Override
        public boolean isFinished() {
            return finished;
        }

        @Override
        protected boolean isEqual(Task other) {
            return other == this;
        }

        @Override
        protected String toDebugString() {
            return "same-tick completion self-test";
        }
    }

    private static final class FakeGesture extends BodyLanguageTask {
        private boolean finished;
        private Runnable stopHook;

        private FakeGesture() {
            super(Type.NOD_HEAD);
        }

        private void finish() {
            finished = true;
        }

        @Override
        protected void onStart() {
        }

        @Override
        protected Task onTick() {
            return null;
        }

        @Override
        protected void onStop(Task next) {
            if (stopHook != null) stopHook.run();
        }

        @Override
        public boolean isFinished() {
            return finished;
        }
    }

    private static final class PassiveChain extends TaskChain {
        private PassiveChain() {
            super(new TaskRunner(null));
        }

        @Override
        protected void onStop() {
        }

        @Override
        public void onInterrupt(TaskChain other) {
        }

        @Override
        protected void onTick() {
        }

        @Override
        public float getPriority() {
            return 100.0F;
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public String getName() {
            return "priority self-test";
        }
    }
}
