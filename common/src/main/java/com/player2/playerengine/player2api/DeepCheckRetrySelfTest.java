package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.utils.LlmJsonParseException;
import com.player2.playerengine.retrieval.RagDeepSearchCommands;
import com.player2.playerengine.retrieval.RagPromptBuilder;
import com.player2.playerengine.retrieval.RetrievalPromptCacheKey;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.ToolRetrievalService;
import com.player2.playerengine.retrieval.ToolRetriever;
import com.player2.playerengine.retrieval.learning.DeepCheckBudgetThresholds;
import com.player2.playerengine.retrieval.learning.DeepCheckBudgetTracker;
import com.player2.playerengine.retrieval.learning.DeepCheckBudgetTrackerSelfTest;
import com.player2.playerengine.retrieval.learning.DeepCheckRephraseService;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Offline Deep Check checks (plan Workstream 4, Jev off): the main path ({@code startDeepCheck}/{@code resumeDeepCheck}
 * with no decision lease) and both post-reply retries, reached through the production entry
 * {@link AgentConversationData#tryPostReplyRetries} and its {@code runRetryGuarded} guard. Only the network and
 * world seams are replaced: the Deep Check request (a held, scripted reply), its executor and scheduler, the billing
 * context, the command executor, the wrapped-history rebuild and the low-level chat submission. Ticket, budget,
 * per-turn accounting, error and release logic are production code. No game, no Player2 call.
 */
public final class DeepCheckRetrySelfTest {
    private static final long WAIT_MS = 10_000L;
    private static final String GOAL = "please follow me around the base";
    private static final String MERGE_FAULT_QUERY = "deep check merge fault query";

    private static ToolMetadataRegistry registry;
    private static ToolRetriever canonical;
    private static CommandExecutor executor;
    private static String postDecisionCommand;

    enum Kind { MODEL_REQUESTED, POST_DECISION }

    enum Phase { BEFORE_HELPER, AFTER_HELPER, RETRIEVER_BEFORE_REQUEST, REBUILD_AFTER_HELPER }

    enum Stale { INVALIDATE_TICKET, OWNER_STOP, LIFECYCLE_CLOSE }

    private DeepCheckRetrySelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        runAll();
        System.out.println("DeepCheckRetrySelfTest: all checks passed");
    }

    public static void runAll() {
        DeepCheckBudgetTrackerSelfTest.runAll();
        setUp();
        ConfigSnapshot saved = ConfigSnapshot.capture();
        try {
            check("mainPathSendsOffTick", DeepCheckRetrySelfTest::mainPathSendsOffTick);
            check("mainPathStaleReplyIgnored", () -> mainPathStaleOrCancelled(false));
            check("mainPathCancelledReplyIgnored", () -> mainPathStaleOrCancelled(true));
            check("mainPathScheduleRefused", DeepCheckRetrySelfTest::mainPathScheduleRefused);
            check("mainPathRequestFailed", DeepCheckRetrySelfTest::mainPathRequestFailed);
            for (Kind kind : Kind.values()) {
                for (Phase phase : Phase.values()) {
                    check("retryThrowsBeforeAndAfterHelper(" + kind + "," + phase + ")",
                            () -> retryThrowsBeforeAndAfterHelper(kind, phase));
                }
                for (Stale mode : Stale.values()) {
                    check("retryStaleOrCancelled(" + kind + "," + mode + ")", () -> retryStaleOrCancelled(kind, mode));
                }
                check("retrySubmitRefused(" + kind + ")", () -> retrySubmitRefused(kind));
                check("retryReleaseCannotReleaseNewerTicket(" + kind + ")",
                        () -> retryReleaseCannotReleaseNewerTicket(kind));
                check("retryAcceptedHandoffOwnsRelease(" + kind + ")", () -> retryAcceptedHandoffOwnsRelease(kind));
                check("retryCountsExactlyOnce(" + kind + ")", () -> retryCountsExactlyOnce(kind));
                check("retryRequestRunsOffHandlerAndWaitIsInterruptible(" + kind + ")",
                        () -> retryRequestRunsOffHandlerAndWaitIsInterruptible(kind));
                check("retryRequestAndMergeFailures(" + kind + ")", () -> retryRequestAndMergeFailures(kind));
                check("wrappedParseFailureIsTerminal(" + kind + ")", () -> wrappedParseFailureIsTerminal(kind));
            }
            check("perTurnLimitIsTwo", DeepCheckRetrySelfTest::perTurnLimitIsTwo);
            check("rollingCapAcrossTurnsAndExpiry", DeepCheckRetrySelfTest::rollingCapAcrossTurnsAndExpiry);
            check("deepCheckSettingOffChangesNothing", DeepCheckRetrySelfTest::deepCheckSettingOffChangesNothing);
        } finally {
            saved.restore();
        }
    }

    private static void check(String name, Runnable body) {
        ConfigSnapshot.applyDefaults();
        try {
            body.run();
            System.out.println("deep-check-retry " + name + " pass");
        } catch (RuntimeException | AssertionError failure) {
            AssertionError wrapped = new AssertionError("DeepCheckRetrySelfTest " + name + " failed");
            wrapped.initCause(failure);
            throw wrapped;
        }
    }

    private static synchronized void setUp() {
        if (executor != null) {
            return;
        }
        registry = ToolMetadataRegistry.create(SeedToolMetadata.retrievable());
        canonical = ToolRetriever.buildInMemory(registry);
        // The live registration contract, with the command prefix a detached companion has no settings for.
        CommandExecutor live = RagPromptStateTransitionSelfTest.liveCommands();
        CommandExecutor prefixed = new CommandExecutor(null) {
            @Override
            public String getCommandPrefix() {
                return "@";
            }
        };
        prefixed.registerNewCommand(live.allCommands().toArray(new Command[0]));
        executor = prefixed;
        postDecisionCommand = executor.allCommands().stream().map(Command::getName)
                .filter(name -> !RagDeepSearchCommands.isMetaCommandId(name))
                .sorted().findFirst().orElseThrow(() -> new AssertionError("no live command registered"));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Main path (lease == null)
    // ---------------------------------------------------------------------------------------------------------

    private static void mainPathSendsOffTick() {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginTurn();
            AgentConversationData.TurnContinuation continuation = f.continuation(turn);
            f.holdRequest();
            long before = System.nanoTime();
            boolean started = f.bot.startDeepCheck(continuation, f.step(), f.billing, null);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
            require(started, "the main path starts a Deep Check");
            require(elapsedMs < 1_000L, "startDeepCheck returns without waiting on the held request");
            f.awaitRequestStarted();
            require(f.requestThreads.size() == 1 && f.requestThreads.get(0) != Thread.currentThread(),
                    "the request runs on the worker, not the tick thread");
            require(f.continuations.isEmpty() && f.scheduler.tasks.isEmpty(), "nothing continues while held");
            f.releaseRequest();
            await(() -> !f.scheduler.tasks.isEmpty(), "the continuation is scheduled back");
            require(f.scheduler.drain() == 1, "exactly one continuation");
            require(f.continuations.size() == 1, "the turn continues exactly once");
            require(f.bot.deepCheckAttemptsForSelfTest() == 1 && f.rollingCount() == 1,
                    "one turn attempt and one rolling slot");
            require(f.bot.isProcessingForSelfTest(), "the accepted continuation owns the release");
            f.bot.releaseProcessingForSelfTest(turn.ticket);
            require(f.completer.isAvailible(), "the repair hold was released");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void mainPathStaleOrCancelled(boolean ownerStop) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginTurn();
            f.holdRequest();
            require(f.bot.startDeepCheck(f.continuation(turn), f.step(), f.billing, null), "main path started");
            f.awaitRequestStarted();
            if (ownerStop) {
                f.bot.cancelPendingModelActionsForOperatorStop();
            } else {
                f.bot.fenceCompletionsForCapture();
            }
            f.releaseRequest();
            await(() -> !f.scheduler.tasks.isEmpty(), "the late reply is scheduled back");
            f.scheduler.drain();
            require(f.continuations.isEmpty() && f.submits.get() == 0, "a stale reply is never used");
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent()
                    && f.bot.queuedEventCountForSelfTest() == 0, "the old turn is released, nothing queued");
            require(f.completer.isAvailible(), "the repair hold was released");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void mainPathScheduleRefused() {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginTurn();
            f.holdRequest();
            f.scheduler.refuse = true;
            require(f.bot.startDeepCheck(f.continuation(turn), f.step(), f.billing, null), "main path started");
            f.awaitRequestStarted();
            f.releaseRequest();
            await(() -> !f.bot.isProcessingForSelfTest(), "a refused schedule releases the turn");
            require(f.continuations.isEmpty() && f.scheduler.tasks.isEmpty(), "zero continuations on refusal");
            require(f.bot.isQuiescent() && f.completer.isAvailible(), "quiescent with the repair hold released");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void mainPathRequestFailed() {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginTurn();
            f.requestFails = true;
            f.continueAccepts = false;
            require(f.bot.startDeepCheck(f.continuation(turn), f.step(), f.billing, null), "main path started");
            await(() -> !f.scheduler.tasks.isEmpty(), "the failed request is scheduled back");
            require(f.scheduler.drain() == 1 && f.continuations.size() == 1, "the held local prompt continues once");
            require(f.traces.contains("deep_check_unavailable"), "the failure is the normal unavailable outcome");
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent() && f.completer.isAvailible(),
                    "one effective release");
            requireSecondReleaseInert(f, turn);
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Post-reply retries through tryPostReplyRetries -> runRetryGuarded -> the actual retry
    // ---------------------------------------------------------------------------------------------------------

    private static void retryThrowsBeforeAndAfterHelper(Kind kind, Phase phase) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            String marker = "fixture-raw-failure-" + UUID.randomUUID();
            switch (phase) {
                case BEFORE_HELPER -> f.throwAt(AgentConversationData.RetryCheckpoint.BEFORE_HELPER,
                        new IllegalStateException(marker));
                case AFTER_HELPER -> f.throwAt(AgentConversationData.RetryCheckpoint.AFTER_HELPER,
                        new IllegalStateException(marker));
                case RETRIEVER_BEFORE_REQUEST -> f.retriever.throwAlways = new IllegalStateException(marker);
                case REBUILD_AFTER_HELPER -> f.rebuildFailure = new IllegalStateException(marker);
            }
            boolean took = f.invoke(kind, turn);
            require(took, "a failed retry ends the turn instead of dispatching the reply");
            require(f.wrapperCalls.get() == 1, "onErrMsg runs exactly once");
            require(f.playerSink.equals(List.of(AgentConversationData.RETRY_FAILURE_SIGNAL)),
                    "the bounded failure signal reaches the error path " + f.playerSink);
            require(f.playerSink.stream().noneMatch(text -> text.contains(marker)), "no raw exception text");
            require(f.submits.get() == 0, "no follow-up was sent");
            List<AgentConversationData.RetryCheckpoint> reached = switch (phase) {
                case BEFORE_HELPER -> List.of(AgentConversationData.RetryCheckpoint.BEFORE_HELPER);
                case AFTER_HELPER, REBUILD_AFTER_HELPER -> List.of(AgentConversationData.RetryCheckpoint.BEFORE_HELPER,
                        AgentConversationData.RetryCheckpoint.AFTER_HELPER);
                case RETRIEVER_BEFORE_REQUEST -> List.of();
            };
            require(f.checkpoints.equals(reached), "the actual retry failed at " + phase + ": " + f.checkpoints);
            require(f.deepCalls.get() == (phase == Phase.AFTER_HELPER || phase == Phase.REBUILD_AFTER_HELPER ? 1 : 0),
                    "the request ran only when the failure came after the helper " + f.traces);
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(), "quiescent after one release");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void retryStaleOrCancelled(Kind kind, Stale mode) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            int historyBefore = f.history.getListJSON().size();
            f.holdRequest();
            ReplyThread reply = f.invokeOnReplyThread(kind, turn);
            f.awaitRequestStarted();
            switch (mode) {
                case INVALIDATE_TICKET -> f.bot.fenceCompletionsForCapture();
                case OWNER_STOP -> f.bot.cancelPendingModelActionsForOperatorStop();
                case LIFECYCLE_CLOSE -> f.bot.closeForLifecycle(null, null);
            }
            f.releaseRequest();
            reply.join();
            require(reply.result.get(), "a stale retry still takes over the reply");
            require(f.submits.get() == 0, "zero follow-up submissions after the request returns");
            require(f.history.getListJSON().size() == historyBefore, "no history mutation");
            require(f.dispatched.isEmpty() && f.wrapperCalls.get() == 0, "no work and no error report");
            require(!f.bot.isProcessingForSelfTest() && f.bot.queuedEventCountForSelfTest() == 0,
                    "the old turn is released");
            require(f.bot.isQuiescent(), "quiescent with an empty queue");
            require(f.bot.beginTurn() == null, "a cancellation note cannot restart the turn");
        }
    }

    private static void retrySubmitRefused(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            f.acceptSubmissions = false;
            require(f.invoke(kind, turn), "the retry took the reply");
            require(f.submits.get() == 1 && f.accepted.get() == 0, "one refused submit, zero accepted sends");
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(), "refusal released the turn");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void retryReleaseCannotReleaseNewerTicket(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn old = f.beginRetryTurn();
            f.holdRequest();
            ReplyThread reply = f.invokeOnReplyThread(kind, old);
            f.awaitRequestStarted();
            f.bot.cancelPendingModelActionsForOperatorStop();
            Turn newer = f.beginTurn();
            require(newer.ticket != old.ticket && f.bot.isProcessingForSelfTest(), "a newer turn started");
            f.releaseRequest();
            reply.join();
            require(f.bot.isProcessingForSelfTest(), "the old retry did not release the newer turn");
            old.onErr.accept(AgentConversationData.RETRY_FAILURE_SIGNAL);
            f.bot.releaseProcessingForSelfTest(old.ticket);
            require(f.bot.isProcessingForSelfTest(), "an old error or release has zero effect on the newer turn");
            require(f.submits.get() == 0, "the old retry sent nothing");
            f.bot.releaseProcessingForSelfTest(newer.ticket);
            require(!f.bot.isProcessingForSelfTest(), "the newer turn is released explicitly");
        }
    }

    private static void retryAcceptedHandoffOwnsRelease(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            f.throwAt(AgentConversationData.RetryCheckpoint.AFTER_SUBMIT, new IllegalStateException("after submit"));
            require(f.invoke(kind, turn), "the retry took the reply");
            require(f.accepted.get() == 1 && f.pending.size() == 1, "the follow-up was accepted");
            require(f.wrapperCalls.get() == 0, "no abort callback after the handoff");
            require(f.bot.isProcessingForSelfTest(), "no old release after the handoff");
            f.pending.poll().onError.accept(AgentConversationData.RETRY_FAILURE_SIGNAL);
            require(f.wrapperCalls.get() == 1 && !f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(),
                    "the follow-up's own error path releases exactly once");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void retryCountsExactlyOnce(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            require(f.bot.deepCheckAttemptsForSelfTest() == 0 && f.rollingCount() == 0, "baseline");
            require(f.invoke(kind, turn), "the retry took the reply");
            require(f.bot.deepCheckAttemptsForSelfTest() == 1, "exactly +1 turn attempt");
            require(f.rollingCount() == 1, "exactly +1 rolling Deep Check call");
            require(f.deepCalls.get() == 1 && f.submits.get() == 1 && f.accepted.get() == 1,
                    "one Deep Check send, one follow-up submit");
            String prefix = kind == Kind.MODEL_REQUESTED ? "model_deepsearch_" : "post_decision_retry_";
            require(f.traces.contains(prefix + "retry_query") || f.traces.contains(prefix + "first_pass"),
                    "the validated reply reached the local merge " + f.traces);
            f.finishPending();
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(), "released by the follow-up");
        }
    }

    private static void perTurnLimitIsTwo() {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        config.setDeepCheckMaxAttemptsPerTurn(2);
        config.setDeepCheckCallsPerWindow(10);
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            require(f.invoke(Kind.MODEL_REQUESTED, turn), "first model-requested retry");
            require(f.invoke(Kind.MODEL_REQUESTED, turn), "second model-requested retry");
            require(!f.invoke(Kind.MODEL_REQUESTED, turn), "the third attempt does not take the reply");
            require(f.deepCalls.get() == 2, "the third attempt sends nothing");
            require(f.bot.deepCheckAttemptsForSelfTest() == 2 && f.rollingCount() == 2, "turn and rolling count 2");
            require(f.traces.contains("model_deepsearch_attempt_cap"), "the cap is traced");
            f.bot.releaseProcessingForSelfTest(turn.ticket);
        }
        for (Kind kind : Kind.values()) {
            try (Fixture f = new Fixture()) {
                Turn turn = f.beginRetryTurn();
                f.bot.setDeepCheckAttemptsForSelfTest(2);
                int rollingBefore = f.rollingCount();
                require(!f.invoke(kind, turn), kind + " at the cap does not take the reply");
                require(f.deepCalls.get() == 0 && f.submits.get() == 0, kind + " at the cap sends nothing");
                require(f.bot.deepCheckAttemptsForSelfTest() == 2 && f.rollingCount() == rollingBefore,
                        kind + " at the cap counts nothing");
                require(f.bot.isProcessingForSelfTest(), kind + ": the ordinary reply path keeps the turn");
                f.bot.releaseProcessingForSelfTest(turn.ticket);
            }
        }
    }

    private static void rollingCapAcrossTurnsAndExpiry() {
        Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
        config.setDeepCheckMaxAttemptsPerTurn(2);
        config.setDeepCheckCallsPerWindow(3);
        config.setDeepCheckWindowMinutes(1);
        AtomicLong now = new AtomicLong(5_000_000L);
        try (Fixture f = new Fixture()) {
            DeepCheckBudgetTrackerSelfTest.withClock(now::get, () -> {
                long start = now.get();
                Kind[] kinds = {Kind.MODEL_REQUESTED, Kind.POST_DECISION, Kind.MODEL_REQUESTED};
                for (int i = 0; i < 3; i++) {
                    Turn turn = f.beginRetryTurn();
                    require(f.invoke(kinds[i], turn), "turn " + (i + 1) + " retries");
                    require(f.deepCalls.get() == i + 1 && f.rollingCount() == i + 1, "turn " + (i + 1) + " sends once");
                    f.finishPending();
                }
                for (long at : new long[] {start + 1_000L, start + 60_000L}) {
                    now.set(at);
                    Turn capped = f.beginRetryTurn();
                    require(!f.invoke(Kind.MODEL_REQUESTED, capped), "a capped turn keeps its ordinary reply");
                    require(f.deepCalls.get() == 3 && f.rollingCount() == 3
                            && f.bot.deepCheckAttemptsForSelfTest() == 0, "refused at preflight: no request or count");
                    require(f.traces.contains("model_deepsearch_deep_check_cap_skip"), "the cap skip is traced");
                    f.bot.releaseProcessingForSelfTest(capped.ticket);
                }
                now.set(start + 60_001L);
                Turn afterExpiry = f.beginRetryTurn();
                require(f.invoke(Kind.POST_DECISION, afterExpiry), "a turn after expiry retries");
                require(f.deepCalls.get() == 4 && f.rollingCount() == 1, "a new window with one call");
                f.finishPending();
            });
        }
        config.setDeepCheckCallsPerWindow(0);
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 4; i++) {
                Turn turn = f.beginRetryTurn();
                require(f.invoke(Kind.MODEL_REQUESTED, turn), "uncapped turn " + (i + 1) + " retries");
                f.finishPending();
            }
            require(f.deepCalls.get() == 4 && f.rollingCount() == 0, "callsPerWindow=0 is uncapped and not counted");
        }
    }

    private static void retryRequestRunsOffHandlerAndWaitIsInterruptible(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            f.holdRequest();
            ReplyThread reply = f.invokeOnReplyThread(kind, turn);
            f.awaitRequestStarted();
            Thread requestThread = f.requestThreads.get(0);
            require(requestThread != reply.thread && requestThread != Thread.currentThread(),
                    "the request runs off the reply handler");
            require(reply.thread.isAlive(), "the handler is waiting for the request");
            long before = System.nanoTime();
            reply.thread.interrupt();
            reply.join(1_000L);
            require(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) <= 1_000L,
                    "the interrupted wait returns within 1 s");
            require(reply.result.get() && reply.interruptedAfter.get(), "the interrupt flag is restored");
            require(f.accepted.get() == 1, "the turn goes on with its follow-up");
            f.releaseRequest();
            f.finishPending();
            require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(), "no stuck turn: released once");
            require(f.submits.get() == 1, "the late reply starts nothing");
            requireSecondReleaseInert(f, turn);
        }
    }

    private static void retryRequestAndMergeFailures(Kind kind) {
        for (boolean mergeFault : new boolean[] {false, true}) {
            try (Fixture f = new Fixture()) {
                Turn turn = f.beginRetryTurn();
                if (mergeFault) {
                    f.retryQuery = MERGE_FAULT_QUERY;
                    f.retriever.throwOnGoal = MERGE_FAULT_QUERY;
                    f.acceptSubmissions = false;
                } else {
                    f.requestFails = true;
                }
                require(f.invoke(kind, turn), "the retry took the reply");
                require(f.deepCalls.get() == 1 && f.submits.get() == 1, "one request, one follow-up submit");
                require(f.wrapperCalls.get() == 0, "the helper fallback is bounded: no abort");
                require(f.bot.deepCheckAttemptsForSelfTest() == 1 && f.rollingCount() == 1, "no double count");
                if (!mergeFault) {
                    f.finishPending();
                }
                require(!f.bot.isProcessingForSelfTest() && f.bot.isQuiescent(), "quiescent at the end");
            }
        }
    }

    private static void wrappedParseFailureIsTerminal(Kind kind) {
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginRetryTurn();
            f.throwAt(AgentConversationData.RetryCheckpoint.BEFORE_HELPER,
                    new IllegalStateException(new LlmJsonParseException("{not json", null)));
            require(f.invoke(kind, turn), "the retry took the reply");
            require(f.wrapperCalls.get() == 1 && f.playerSink.equals(List.of(AgentConversationData.RETRY_FAILURE_SIGNAL)),
                    "one failure signal, not a parse-retry signal");
            require(f.bot.queuedEventCountForSelfTest() == 0 && f.bot.isQuiescent(), "no pending parse retry");
            require(f.bot.beginTurn() == null, "no new turn");
        }
    }

    private static void deepCheckSettingOffChangesNothing() {
        Player2ServerConfigHolder.get().setEnableDeepCheckRephrase(false);
        try (Fixture f = new Fixture()) {
            Turn turn = f.beginTurn();
            require(!f.bot.startDeepCheck(f.continuation(turn), f.step(), f.billing, null), "main path declines");
            require(f.completer.isAvailible() && f.bot.isProcessingForSelfTest(), "ordinary path keeps the turn");
            f.bot.releaseProcessingForSelfTest(turn.ticket);
            for (Kind kind : Kind.values()) {
                Turn retry = f.beginRetryTurn();
                require(!f.invoke(kind, retry), kind + " declines with the setting off");
                require(f.bot.isProcessingForSelfTest(), kind + ": the ordinary reply path keeps the turn");
                f.bot.releaseProcessingForSelfTest(retry.ticket);
            }
            require(f.deepCalls.get() == 0 && f.submits.get() == 0 && f.rollingCount() == 0
                    && f.bot.deepCheckAttemptsForSelfTest() == 0, "no request, submit or count");
        }
    }

    /** After the turn's release: a newer turn is unaffected by a repeated release of the old ticket. */
    private static void requireSecondReleaseInert(Fixture f, Turn old) {
        Turn newer = f.beginTurn();
        f.bot.releaseProcessingForSelfTest(old.ticket);
        require(f.bot.isProcessingForSelfTest(), "a second release of the old ticket is inert");
        f.bot.releaseProcessingForSelfTest(newer.ticket);
        require(!f.bot.isProcessingForSelfTest(), "the newer turn releases normally");
    }

    // ---------------------------------------------------------------------------------------------------------
    // Fixture
    // ---------------------------------------------------------------------------------------------------------

    record Turn(long ticket, AgentConversationData.DispatchOrigin origin, Event.UserMessage user, Consumer<String> onErr) {
    }

    record PendingSubmission(Consumer<JsonObject> onResponse, Consumer<String> onError) {
    }

    /** A reply-handler thread running the production retry entry. */
    static final class ReplyThread {
        final Thread thread;
        final AtomicBoolean result = new AtomicBoolean();
        final AtomicBoolean interruptedAfter = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        ReplyThread(Runnable body) {
            thread = new Thread(body, "deep-check-selftest-reply");
            thread.setDaemon(true);
        }

        void join() {
            join(WAIT_MS);
        }

        void join(long millis) {
            try {
                thread.join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while joining the reply thread");
            }
            require(!thread.isAlive(), "the reply handler finished");
            if (failure.get() != null) {
                AssertionError error = new AssertionError("the reply handler threw");
                error.initCause(failure.get());
                throw error;
            }
        }
    }

    /** Server tick queue stand-in: continuations run only when drained on the test thread. */
    static final class ServerQueue implements com.player2.playerengine.player2api.decision.CommandDecisionService.ServerScheduler {
        final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        volatile boolean refuse;

        @Override
        public boolean schedule(Runnable task) {
            if (refuse) {
                return false;
            }
            tasks.add(task);
            return true;
        }

        int drain() {
            int n = 0;
            for (Runnable task; (task = tasks.poll()) != null; n++) {
                task.run();
            }
            return n;
        }
    }

    /** The canonical in-memory retriever, with scripted faults for the retry failure cases. */
    static final class FaultyRetriever implements ToolRetrievalService {
        volatile RuntimeException throwAlways;
        volatile String throwOnGoal;

        @Override
        public List<RetrievalHit> retrieve(String goal, int topK) {
            return canonical.retrieve(goal, topK);
        }

        @Override
        public List<RetrievalHit> retrieve(String goal, int topK, Set<String> categoryFilter) {
            return canonical.retrieve(goal, topK, categoryFilter);
        }

        @Override
        public RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                RetrievalConfidenceThresholds thresholds) {
            fault(goal);
            return canonical.retrieveWithConfidence(goal, topK, categoryFilter, thresholds);
        }

        @Override
        public RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                RetrievalConfidenceThresholds thresholds, RetrievalTurnSnapshot snapshot) {
            fault(goal);
            return canonical.retrieveWithConfidence(goal, topK, categoryFilter, thresholds, snapshot);
        }

        @Override
        public ToolMetadataRegistry getRegistry() {
            return canonical.getRegistry();
        }

        private void fault(String goal) {
            RuntimeException always = throwAlways;
            if (always != null) {
                throw always;
            }
            if (goal != null && goal.equals(throwOnGoal)) {
                throw new IllegalStateException("fixture merge fault");
            }
        }
    }

    static final class Fixture implements AutoCloseable {
        final UUID ownerUuid = UUID.randomUUID();
        final Player2PayerResolution.ApiBillingContext billing =
                new Player2PayerResolution.ApiBillingContext(null, "deep-check-selftest-" + UUID.randomUUID());
        final ConversationHistory history = new ConversationHistory("system", null);
        final AIPersistantData data = new AIPersistantData(history);
        final LLMCompleter completer = new LLMCompleter();
        final ServerQueue scheduler = new ServerQueue();
        final ExecutorService worker = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "deep-check-selftest-worker");
            thread.setDaemon(true);
            return thread;
        });
        final FaultyRetriever retriever = new FaultyRetriever();
        final RetryBot bot = new RetryBot(this);
        final List<String> traces = new CopyOnWriteArrayList<>();
        final List<String> playerSink = new CopyOnWriteArrayList<>();
        final List<Event.CharacterMessage> dispatched = new CopyOnWriteArrayList<>();
        final List<AgentConversationData.TurnContinuation> continuations = new CopyOnWriteArrayList<>();
        final List<Thread> requestThreads = new CopyOnWriteArrayList<>();
        final List<AgentConversationData.RetryCheckpoint> checkpoints = new CopyOnWriteArrayList<>();
        final ConcurrentLinkedQueue<PendingSubmission> pending = new ConcurrentLinkedQueue<>();
        final AtomicInteger deepCalls = new AtomicInteger();
        final AtomicInteger submits = new AtomicInteger();
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger wrapperCalls = new AtomicInteger();
        final AtomicLong submissionIds = new AtomicLong(1_000L);
        volatile CountDownLatch requestStarted = new CountDownLatch(1);
        volatile CountDownLatch requestRelease;
        volatile boolean requestFails;
        volatile boolean continueAccepts = true;
        volatile boolean acceptSubmissions = true;
        volatile String retryQuery = "follow";
        volatile AgentConversationData.RetryCheckpoint faultAt;
        volatile RuntimeException fault;
        volatile RuntimeException rebuildFailure;

        Fixture() {
            DeepCheckBudgetTrackerSelfTest.clearKey(billing.billingKey());
            BudgetTracker.reset(billing.billingKey());
        }

        Turn beginTurn() {
            Event.UserMessage user = new Event.UserMessage(GOAL, "owner");
            bot.enqueueEventForSelfTest(user);
            AgentConversationData.TurnStart start = bot.beginTurn();
            require(start != null, "the fixture turn starts through the real ticket issuer");
            long ticket = start.ticket();
            AgentConversationData.DispatchOrigin origin = start.origin();
            Consumer<String> onErr = message -> {
                wrapperCalls.incrementAndGet();
                bot.handleModelErrorForTurn(ticket, origin, message, playerSink::add);
            };
            return new Turn(ticket, origin, user, onErr);
        }

        /** A started turn with the retrieval state its prelude would leave, and its history entry. */
        Turn beginRetryTurn() {
            Turn turn = beginTurn();
            history.tryAddUserMessage(GOAL, false, null);
            bot.prepareRetrievalForSelfTest(GOAL, retriever, RetrievalTurnCoordinator.sealed(snapshot()), Set.of());
            return turn;
        }

        RetrievalTurnSnapshot snapshot() {
            return RetrievalTurnSnapshot.available(ownerUuid, "en_us", "en_us",
                    RetrievalPromptCacheKey.EMPTY_HASH, RetrievalPromptCacheKey.EMPTY_HASH, 0L, false);
        }

        AgentConversationData.TurnContinuation continuation(Turn turn) {
            return new AgentConversationData.TurnContinuation(turn.ticket, turn.user, null, turn.user,
                    Optional.empty(), dispatched::add, turn.onErr, completer, true);
        }

        AgentConversationData.RetrievalStep step() {
            Player2ServerRuntimeConfig config = Player2ServerConfigHolder.get();
            RetrievalResult p0 = canonical.retrieveWithConfidence(GOAL, config.getRagTopKClamped(), null,
                    RetrievalConfidenceThresholds.fromConfig(config));
            RagPromptStateTransition fallback = RagPromptStateTransition.fromActiveResult(p0, true, Set.of(), Set.of(),
                    "first_pass").render(registry, executor);
            return new AgentConversationData.RetrievalStep(p0, fallback, canonical, null, "first_pass", false);
        }

        boolean invoke(Kind kind, Turn turn) {
            String command = kind == Kind.MODEL_REQUESTED ? RagDeepSearchCommands.META_COMMAND_ID : postDecisionCommand;
            return bot.tryPostReplyRetries(command, command, turn.user, "owner", dispatched::add, turn.onErr,
                    completer, history, turn.user, false, turn.ticket);
        }

        ReplyThread invokeOnReplyThread(Kind kind, Turn turn) {
            AtomicReference<ReplyThread> holder = new AtomicReference<>();
            ReplyThread reply = new ReplyThread(() -> {
                ReplyThread self = holder.get();
                try {
                    self.result.set(invoke(kind, turn));
                } catch (Throwable failure) {
                    self.failure.set(failure);
                } finally {
                    self.interruptedAfter.set(Thread.currentThread().isInterrupted());
                }
            });
            holder.set(reply);
            reply.thread.start();
            return reply;
        }

        void holdRequest() {
            requestRelease = new CountDownLatch(1);
        }

        void releaseRequest() {
            CountDownLatch release = requestRelease;
            if (release != null) {
                release.countDown();
            }
        }

        void awaitRequestStarted() {
            awaitLatch(requestStarted, "the held Deep Check request started");
        }

        void throwAt(AgentConversationData.RetryCheckpoint checkpoint, RuntimeException failure) {
            faultAt = checkpoint;
            fault = failure;
        }

        int rollingCount() {
            return DeepCheckBudgetTracker.peek(billing.billingKey(),
                    DeepCheckBudgetThresholds.fromConfig(Player2ServerConfigHolder.get())).callCount();
        }

        /** Finishes every accepted follow-up through its own error handler (the follow-up owns the release). */
        void finishPending() {
            for (PendingSubmission submission; (submission = pending.poll()) != null; ) {
                submission.onError.accept(AgentConversationData.RETRY_FAILURE_SIGNAL);
            }
        }

        Supplier<DeepCheckRephraseService.Reply> request(String prompt) {
            require(prompt != null && !prompt.isBlank(), "a Deep Check prompt was built");
            return () -> {
                requestThreads.add(Thread.currentThread());
                deepCalls.incrementAndGet();
                requestStarted.countDown();
                CountDownLatch release = requestRelease;
                if (release != null) {
                    try {
                        release.await(WAIT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (requestFails) {
                    throw new IllegalStateException("offline Deep Check request failure");
                }
                JsonObject reply = new JsonObject();
                reply.addProperty("schemaVersion", 1);
                reply.add("retryQueries", JsonParser.parseString("[\"" + retryQuery + "\"]"));
                return new DeepCheckRephraseService.Reply(reply, "");
            };
        }

        @Override
        public void close() {
            releaseRequest();
            worker.shutdownNow();
            completer.shutdown();
            DeepCheckBudgetTrackerSelfTest.clearKey(billing.billingKey());
            BudgetTracker.reset(billing.billingKey());
        }
    }

    /** super(null) conversation: production turn, retry, ticket and release code; only network/world seams replaced. */
    static final class RetryBot extends AgentConversationData {
        private static final UUID FIXTURE_UUID = UUID.fromString("00000000-0000-0000-0000-0000000dc4e1");
        private final Fixture f;

        RetryBot(Fixture fixture) {
            super(null);
            this.f = fixture;
        }

        @Override public UUID getUUID() { return FIXTURE_UUID; }
        @Override public String getName() { return "deep-check-fixture"; }
        @Override AIPersistantData responseHistoryData() { return f.data; }
        @Override Player2APIService responseApiService() { return null; }
        @Override CommandExecutor decisionCommandExecutor() { return executor; }
        @Override boolean decisionBotAlive() { return true; }
        @Override void traceDecision(String code, RetrievalResult result) { f.traces.add(code); }
        @Override void traceRetrieval(String code, RetrievalResult result) { f.traces.add(code); }
        @Override Player2PayerResolution.ApiBillingContext decisionRecoveryBilling() { return f.billing; }
        @Override BudgetThresholds deepCheckLimits(Player2PayerResolution.ApiBillingContext billing) {
            return Player2ServerConfigHolder.get();
        }
        @Override Executor deepCheckExecutor() { return f.worker; }
        @Override com.player2.playerengine.player2api.decision.CommandDecisionService.ServerScheduler deepCheckScheduler() {
            return f.scheduler;
        }
        @Override Supplier<DeepCheckRephraseService.Reply> deepCheckRequest(String prompt) { return f.request(prompt); }

        @Override
        boolean continueTurn(TurnContinuation continuation, ChatSlotReservation reservation) {
            f.continuations.add(continuation);
            if (!f.continueAccepts) {
                releaseProcessingForSelfTest(continuation.turnTicket());
            }
            return f.continueAccepts;
        }

        @Override
        void retryCheckpoint(RetryCheckpoint checkpoint) {
            f.checkpoints.add(checkpoint);
            RuntimeException failure = f.fault;
            if (failure != null && checkpoint == f.faultAt) {
                throw failure;
            }
        }

        /** The production wrap of the fixture history with this turn's staged command block (no live status). */
        @Override
        ConversationHistory rebuildWrappedStatusForFollowUp() {
            RuntimeException failure = f.rebuildFailure;
            if (failure != null) {
                throw failure;
            }
            return f.data.getConversationHistoryWrappedWithStatus("", "", null, Optional.empty(),
                    Optional.ofNullable((String) read("pendingValidCommandsBlock")), Optional.empty(), Optional.empty(),
                    (RagPromptBuilder.FullCommandCatalog) read("pendingFullCommandCatalog"));
        }

        @Override
        LLMCompleter.Submission submitModelRequest(LLMCompleter completer,
                LLMCompleter.Submission activeSubmission, ConversationHistory history,
                Consumer<JsonObject> onResponse, Consumer<String> onError, Player2Feature feature,
                boolean handoffFromActiveRequest, ChatSlotReservation reservation, Long deadlineNanos) {
            f.submits.incrementAndGet();
            if (!f.acceptSubmissions) {
                return new LLMCompleter.Submission(-1L, false);
            }
            f.accepted.incrementAndGet();
            f.pending.add(new PendingSubmission(onResponse, onError));
            return new LLMCompleter.Submission(f.submissionIds.incrementAndGet(), true);
        }

        private Object read(String name) {
            try {
                Field field = AgentConversationData.class.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(this);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("fixture could not read " + name);
            }
        }
    }

    /** The real server runtime config this suite changes; restored after the suite even when a case fails. */
    record ConfigSnapshot(boolean deepCheck, boolean deepCheckMessage, int perTurn, int callsPerWindow,
            int windowMinutes, int softCalls, int hardCalls, int softJoules, int hardJoules) {
        static ConfigSnapshot capture() {
            Player2ServerRuntimeConfig c = Player2ServerConfigHolder.get();
            return new ConfigSnapshot(c.isEnableDeepCheckRephrase(), c.isEnableDeepCheckMessage(),
                    c.getDeepCheckMaxAttemptsPerTurn(), c.getDeepCheckCallsPerWindow(), c.getDeepCheckWindowMinutes(),
                    c.getSoftBudgetCallsPerWindow(), c.getHardBudgetCallsPerWindow(), c.getSoftJoulesThreshold(),
                    c.getHardJoulesThreshold());
        }

        /** Deep Check on, message off, per-turn cap 2, rolling cap 3 per minute; A4 calls and Joules permitted. */
        static void applyDefaults() {
            Player2ServerRuntimeConfig c = Player2ServerConfigHolder.get();
            c.setEnableDeepCheckRephrase(true);
            c.setEnableDeepCheckMessage(false);
            c.setDeepCheckMaxAttemptsPerTurn(2);
            c.setDeepCheckCallsPerWindow(3);
            c.setDeepCheckWindowMinutes(1);
            c.setSoftBudgetCallsPerWindow(0);
            c.setHardBudgetCallsPerWindow(0);
            c.setSoftJoulesThreshold(0);
            c.setHardJoulesThreshold(0);
        }

        void restore() {
            Player2ServerRuntimeConfig c = Player2ServerConfigHolder.get();
            c.setEnableDeepCheckRephrase(deepCheck);
            c.setEnableDeepCheckMessage(deepCheckMessage);
            c.setDeepCheckMaxAttemptsPerTurn(perTurn);
            c.setDeepCheckCallsPerWindow(callsPerWindow);
            c.setDeepCheckWindowMinutes(windowMinutes);
            c.setSoftBudgetCallsPerWindow(softCalls);
            c.setHardBudgetCallsPerWindow(hardCalls);
            c.setSoftJoulesThreshold(softJoules);
            c.setHardJoulesThreshold(hardJoules);
        }
    }

    static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.onSpinWait();
            try {
                Thread.sleep(2L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for: " + what);
            }
        }
    }

    static void awaitLatch(CountDownLatch latch, String what) {
        try {
            if (!latch.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("timed out waiting for: " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for: " + what);
        }
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
