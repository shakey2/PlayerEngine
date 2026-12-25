package com.player2.playerengine.player2api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.executor.StopReason;
import org.jetbrains.annotations.Nullable;

import com.player2.playerengine.util.ExecutorShutdown;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.utils.Utils.ThrowingFunction;
import com.player2.playerengine.gate.CompanionWorkGate;

public class LLMCompleter {
    private static final long NO_REQUEST_ID = 0L;
    private static final int MAX_RETIRED_WORKERS = 2;
    /** Plain-text response-shape retries after the initial request; never applied to transport errors. */
    static final int MAX_RESPONSE_SHAPE_RETRIES = 2;
    /**
     * Bounded error signal for a request that was not sent because its companion is held by the work gate
     * (a staging-only feature). The conversation releases its turn silently on it; it carries no request or response text.
     */
    public static final String CAPTURE_RESERVED_SIGNAL = StopReason.CANCELLED_OPERATOR.name() + ":capture_reserved";

    /** Identity returned to the submitting conversation so only its own request can be cancelled. */
    public record Submission(long requestId, boolean accepted) {
        static Submission rejected() {
            return new Submission(NO_REQUEST_ID, false);
        }
    }

    public enum CancellationOutcome {
        NOT_ACTIVE,
        CANCELLED_QUEUED,
        CANCELLED_AND_RETIRED,
        RETIREMENT_LIMIT_REACHED
    }

    /**
     * Caps blocking LLM work at proxy chat-completion ceiling + buffer ({@link Player2ClientApiBridge}, Phase A3).
     */
    private static final long LLM_CHAT_WORKER_TIMEOUT_SECONDS =
            Player2ClientApiBridge.defaultTimeoutForEndpoint("/v1/chat/completions") + 15L;

    /** Error signal of a request that hit its worker bound (or a governing deadline before it started). */
    static final String WORKER_TIMEOUT_SIGNAL = StopReason.FATAL.name() + ":llm_worker_timeout";

    /** One chat request's worker bound; a command-decision turn's deadline allows one of these after the decision. */
    static long chatWorkerTimeoutNanos() {
        return TimeUnit.SECONDS.toNanos(LLM_CHAT_WORKER_TIMEOUT_SECONDS);
    }

    private static final ScheduledExecutorService LLM_WATCHDOG_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "playerengine-llm-watchdog");
        t.setDaemon(true);
        return t;
    });

    /**
     * Per-completer in-flight gate. Replaces the previous server-wide
     * {@code ConversationManager.Lock.waitingForResponseLock}; each per-billing-bucket
     * completer now serializes only that billing bucket's LLM round-trip.
     */
    private ExecutorService llmThread = newWorkerExecutor();
    private final List<ExecutorService> retiredExecutors = new ArrayList<>();
    private final Set<Long> runningRequestIds = new HashSet<>();
    private final Set<Long> cancelledBeforeStartRequestIds = new HashSet<>();
    /**
     * Command-decision chat slots handed to an accepted request ({@code RESERVED -> TRANSFERRED}) until its budget
     * check consumes them. Released on cancel-before-start, by the runnable's outer {@code finally} and on shutdown.
     */
    private final Map<Long, ChatSlotReservation> heldReservations = new HashMap<>();
    private long nextRequestId = NO_REQUEST_ID;
    private long activeRequestId = NO_REQUEST_ID;
    private Object pendingRepair;
    private Future<?> activeFuture;
    private static final Logger LOGGER = LogManager.getLogger();
    private volatile boolean executorShutDown = false;

    /** Interrupts in-flight work and terminates the worker thread (safe to call more than once). */
    public void shutdown() {
        shutdown(null);
    }

    /** Package-private hook lets the detached self-test hold the former flag-to-stop race window open. */
    void shutdown(Runnable afterShutdownFlagSet) {
        List<ExecutorService> executors;
        Future<?> future;
        List<ChatSlotReservation> held;
        synchronized (this) {
            if (executorShutDown) {
                return;
            }
            executorShutDown = true;
            pendingRepair = null;
            future = activeFuture;
            activeFuture = null;
            activeRequestId = NO_REQUEST_ID;
            executors = new ArrayList<>(retiredExecutors);
            executors.add(llmThread);
            retiredExecutors.clear();
            // Queued runnables dropped by shutdownNowAwait never reach their finally.
            held = new ArrayList<>(heldReservations.values());
            heldReservations.clear();
        }
        held.forEach(ChatSlotReservation::release);
        try {
            if (afterShutdownFlagSet != null) {
                afterShutdownFlagSet.run();
            }
        } finally {
            if (future != null) {
                future.cancel(true);
            }
            for (ExecutorService executor : executors) {
                ExecutorShutdown.shutdownNowAwait("LLMCompleter", executor);
            }
        }
    }

    private synchronized <T> Submission process(
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<T> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            ThrowingFunction<ConversationHistory, T> completeConversation,
            boolean isConversation,
            Submission predecessor) {
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                completeConversation, isConversation, predecessor, 0, null, null);
    }

    /**
     * @param reservation   a command decision's chat slot for this request, or null. It is handed over
     *                      ({@code transferTo}) only when the request is accepted; a refusal leaves it with the caller.
     * @param deadlineNanos an absolute {@link System#nanoTime()} deadline governing this request, or null. The request
     *                      is never started after it (nothing is sent), its watchdog fires no later than it, and a reply
     *                      that returns after it is never forwarded (the error path gets the worker-timeout signal).
     */
    private synchronized <T> Submission process(
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<T> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            ThrowingFunction<ConversationHistory, T> completeConversation,
            boolean isConversation,
            Submission predecessor,
            int responseShapeRetries,
            @Nullable ChatSlotReservation reservation,
            @Nullable Long deadlineNanos) {
        if (executorShutDown) {
            LOGGER.warn("Called llmcompleter.process after shutdown; ignoring.");
            return Submission.rejected();
        }
        if (!CompanionWorkGate.allowsInFlightWork(controllerOf(player2apiService))) {
            LOGGER.info("LLM request refused: companion held by the work gate");
            return Submission.rejected();
        }
        boolean authorizedHandoff = predecessor != null && predecessor.accepted()
                && activeRequestId == predecessor.requestId();
        if ((activeRequestId != NO_REQUEST_ID && !authorizedHandoff)
                || (activeRequestId == NO_REQUEST_ID && predecessor != null)) {
            LOGGER.warn("Called llmcompleter.process when it was already processing! This should not happen.");
            return Submission.rejected();
        }

        long previousRequestId = activeRequestId;
        Future<?> previousFuture = activeFuture;
        final long requestId = ++nextRequestId;
        activeRequestId = requestId;
        LOGGER.info("Accepted LLM request requestId={} messages={} isConversation={}",
                requestId, history == null ? -1 : history.getListJSON().size(), isConversation);

        Consumer<T> onLLMResponse = resp -> {
            try {
                extOnLLMResponse.accept(resp);
            } catch (Exception e) {
                LOGGER.error(
                        "[LLMCompleter/process/onLLMResponse]: Callback failed requestId={} errorType={} responseType={}",
                        requestId, e.getClass().getSimpleName(),
                        resp == null ? "null" : resp.getClass().getSimpleName());
            } finally {
                LOGGER.info("Done processing, releasing completer requestId={}", requestId);
                releaseRequest(requestId);
            }
        };

        Consumer<String> onErrMsg = errMsg -> {
            try {
                extOnErrMsg.accept(errMsg);
            } catch (Exception e) {
                LOGGER.error(
                        "[LLMCompleter/process/onErrMsg]: Callback failed requestId={} errorType={}",
                        requestId, e.getClass().getSimpleName());
            } finally {
                LOGGER.info("Done processing (err path), releasing completer requestId={}", requestId);
                releaseRequest(requestId);
            }
        };

        try {
            Runnable request = () -> {
                if (!beginRequest(requestId)) {
                    return;
                }
                if (!CompanionWorkGate.allowsInFlightWork(controllerOf(player2apiService))) {
                    // Send trap: the companion became held by the work gate after acceptance. Nothing is sent.
                    try {
                        onErrMsg.accept(CAPTURE_RESERVED_SIGNAL);
                    } finally {
                        markRequestFinished(requestId);
                    }
                    return;
                }
                long watchdogNanos = chatWorkerTimeoutNanos();
                if (deadlineNanos != null) {
                    long remaining = deadlineNanos - System.nanoTime();
                    if (remaining <= 0L) {
                        // The governing deadline passed before this request started: nothing is sent.
                        try {
                            onErrMsg.accept(WORKER_TIMEOUT_SIGNAL);
                        } finally {
                            markRequestFinished(requestId);
                        }
                        return;
                    }
                    watchdogNanos = Math.min(watchdogNanos, remaining);
                }
                Thread workerThread = Thread.currentThread();
                ScheduledFuture<?> watchdog = LLM_WATCHDOG_SCHEDULER.schedule(() -> workerThread.interrupt(),
                        watchdogNanos, TimeUnit.NANOSECONDS);
                int retriesRemaining = Math.max(0, responseShapeRetries);
                try {
                    while (true) {
                        try {
                            T response = completeConversation.apply(history);
                            if (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0L) {
                                // The governing deadline passed while the request ran (a late watchdog, or a transport
                                // that returned despite the interrupt): the reply is never forwarded.
                                LOGGER.info("LLM request returned after its governing deadline requestId={}", requestId);
                                onErrMsg.accept(WORKER_TIMEOUT_SIGNAL);
                                break;
                            }
                            LOGGER.info("LLM request completed requestId={} responseType={}",
                                    requestId, response == null ? "null" : response.getClass().getSimpleName());
                            onLLMResponse.accept(response);
                            break;
                        } catch (Exception e) {
                            if (!isInterruptedLike(e) && shouldRetryResponseShape(e, retriesRemaining)) {
                                retriesRemaining--;
                                LOGGER.warn("LLM response shape rejected; retrying requestId={} retry={}/{}",
                                        requestId, responseShapeRetries - retriesRemaining, responseShapeRetries);
                                continue;
                            }
                            if (isInterruptedLike(e)) {
                                Thread.currentThread().interrupt();
                                onErrMsg.accept(WORKER_TIMEOUT_SIGNAL);
                            } else {
                                // Exception messages may contain an HTTP body, proxy payload, log text, or a
                                // stack-derived diagnostic. Convert only typed Player2/response facts into the
                                // bounded conversation signal; AgentConversationData tailors it per audience.
                                onErrMsg.accept(Player2FailureMessages.signalFor(e));
                            }
                            break;
                        }
                    }
                } finally {
                    watchdog.cancel(false);
                    Thread.interrupted(); // clear interrupt bit for worker reuse
                    markRequestFinished(requestId);
                }
            };
            activeFuture = llmThread.submit(() -> {
                try {
                    request.run();
                } finally {
                    // Every exit settles a chat slot the budget check did not consume; a consumed one is a no-op.
                    releaseHeldReservation(requestId);
                }
            });
            // beginRequest is synchronized on this completer, so the worker cannot reach the budget check
            // before the handle is transferred here.
            if (reservation != null && reservation.transferTo(requestId)) {
                heldReservations.put(requestId, reservation);
            }
            return new Submission(requestId, true);
        } catch (RuntimeException submitFailure) {
            activeFuture = authorizedHandoff ? previousFuture : null;
            activeRequestId = authorizedHandoff ? previousRequestId : NO_REQUEST_ID;
            LOGGER.error("Unable to submit LLM request: type={}", submitFailure.getClass().getSimpleName());
            return Submission.rejected();
        }
    }

    /**
     * Cancels only the matching active request and rotates the worker immediately. A transport that
     * ignores interruption can finish on the retired executor, but it cannot hold the billing bucket
     * or release a replacement request because request-id release is compare-and-set by identity.
     */
    public CancellationOutcome cancel(Submission submission) {
        if (submission == null || !submission.accepted()) {
            return CancellationOutcome.NOT_ACTIVE;
        }
        Future<?> future;
        ExecutorService retired = null;
        ChatSlotReservation releasedBeforeStart = null;
        CancellationOutcome outcome;
        synchronized (this) {
            if (activeRequestId != submission.requestId()) {
                return CancellationOutcome.NOT_ACTIVE;
            }
            retiredExecutors.removeIf(ExecutorService::isTerminated);
            future = activeFuture;
            if (!runningRequestIds.contains(submission.requestId())) {
                // A callback-authorized continuation can still be queued behind its predecessor.
                // Mark it before releasing the gate; if the runnable wins the monitor first it is
                // classified as running and follows the rotation path instead.
                cancelledBeforeStartRequestIds.add(submission.requestId());
                activeFuture = null;
                activeRequestId = NO_REQUEST_ID;
                releasedBeforeStart = heldReservations.remove(submission.requestId());
                outcome = CancellationOutcome.CANCELLED_QUEUED;
            } else if (retiredExecutors.size() >= MAX_RETIRED_WORKERS) {
                // Keep this request as the busy gate until its bounded transport timeout drains. This
                // prevents unbounded thread rotation under a transport that repeatedly ignores interrupt.
                outcome = CancellationOutcome.RETIREMENT_LIMIT_REACHED;
            } else {
                activeFuture = null;
                activeRequestId = NO_REQUEST_ID;
                retired = llmThread;
                llmThread = newWorkerExecutor();
                retiredExecutors.add(retired);
                outcome = CancellationOutcome.CANCELLED_AND_RETIRED;
            }
        }
        if (releasedBeforeStart != null) {
            // The cancelled request never reaches its budget check; the drained runnable's finally is then a no-op.
            releasedBeforeStart.release();
        }
        if (future != null && outcome != CancellationOutcome.CANCELLED_QUEUED) {
            future.cancel(true);
        }
        if (retired != null) {
            retired.shutdownNow();
        }
        LOGGER.info("LLM cancellation requestId={} outcome={}", submission.requestId(), outcome);
        return outcome;
    }

    private synchronized void releaseRequest(long requestId) {
        if (activeRequestId == requestId) {
            activeRequestId = NO_REQUEST_ID;
            activeFuture = null;
        }
    }

    private synchronized boolean beginRequest(long requestId) {
        if (executorShutDown || cancelledBeforeStartRequestIds.remove(requestId)) {
            return false;
        }
        runningRequestIds.add(requestId);
        return true;
    }

    private void releaseHeldReservation(long requestId) {
        ChatSlotReservation held;
        synchronized (this) {
            held = heldReservations.remove(requestId);
        }
        if (held != null) {
            held.release();
        }
    }

    private synchronized void markRequestFinished(long requestId) {
        runningRequestIds.remove(requestId);
        retiredExecutors.removeIf(ExecutorService::isTerminated);
    }

    private static PlayerEngineController controllerOf(Player2APIService service) {
        return service == null ? null : service.getController();
    }

    private static ExecutorService newWorkerExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "playerengine-llm-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Submit a JSON-parsed LLM completion request for the given task class.
     *
     * @param taskClass determines which Player2 profile is used (B3 routing)
     */
    public Submission processToJson(
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<JsonObject> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature) {
        Objects.requireNonNull(feature, "feature");
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversation(h, taskClass, feature), isConversation, null);
    }

    /**
     * As {@link #processToJson(Player2APIService, ConversationHistory, Consumer, Consumer, boolean, AiTaskClass,
     * Player2Feature)}, carrying a command decision's chat-slot reservation into the request's budget check. On
     * acceptance the reservation is transferred to the request, which consumes it or releases it on every exit; on a
     * refusal it is not transferred and stays with the caller. A null reservation is the plain overload.
     */
    public Submission processToJson(
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<JsonObject> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature,
            @Nullable ChatSlotReservation reservation) {
        if (reservation == null) {
            return processToJson(player2apiService, history, extOnLLMResponse, extOnErrMsg, isConversation,
                    taskClass, feature);
        }
        Objects.requireNonNull(feature, "feature");
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversation(h, taskClass, feature, reservation), isConversation,
                null, 0, reservation, null);
    }

    /**
     * Atomically queues a callback-driven continuation behind its still-active predecessor. The old
     * callback's eventual release is request-id guarded and cannot clear the new submission.
     */
    public Submission processToJsonAfter(
            Submission predecessor,
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<JsonObject> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature) {
        Objects.requireNonNull(feature, "feature");
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversation(h, taskClass, feature), isConversation, predecessor);
    }

    /**
     * Submit a plain-text LLM completion request for the given task class.
     *
     * @param taskClass determines which Player2 profile is used (B3 routing)
     */
    /**
     * As {@link #processToJsonAfter(Submission, Player2APIService, ConversationHistory, Consumer, Consumer, boolean,
     * AiTaskClass, Player2Feature)}, carrying a command decision's chat-slot reservation into the request's budget check,
     * as {@link #processToJson(Player2APIService, ConversationHistory, Consumer, Consumer, boolean, AiTaskClass,
     * Player2Feature, ChatSlotReservation)} does (round 5: her step handed over from its want). A null reservation is the
     * plain overload.
     */
    public Submission processToJsonAfter(
            Submission predecessor,
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<JsonObject> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature,
            @Nullable ChatSlotReservation reservation) {
        if (reservation == null) {
            return processToJsonAfter(predecessor, player2apiService, history, extOnLLMResponse, extOnErrMsg,
                    isConversation, taskClass, feature);
        }
        Objects.requireNonNull(feature, "feature");
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversation(h, taskClass, feature, reservation), isConversation,
                predecessor, 0, reservation, null);
    }

    /**
     * As {@link #processToJsonAfter(Submission, Player2APIService, ConversationHistory, Consumer, Consumer, boolean,
     * AiTaskClass, Player2Feature)}, under a governing absolute {@link System#nanoTime()} deadline (a command
     * decision's guarded recovery): the continuation is never started after it, its watchdog fires no later, and a reply
     * returning after it is never forwarded.
     */
    public Submission processToJsonAfter(
            Submission predecessor,
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<JsonObject> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature,
            long deadlineNanos) {
        Objects.requireNonNull(feature, "feature");
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversation(h, taskClass, feature), isConversation, predecessor,
                0, null, deadlineNanos);
    }

    public Submission processToString(
            Player2APIService player2apiService,
            ConversationHistory history,
            Consumer<String> extOnLLMResponse,
            Consumer<String> extOnErrMsg,
            boolean isConversation,
            AiTaskClass taskClass,
            Player2Feature feature) {
        Objects.requireNonNull(feature, "feature");
        // Every shape retry is a new request through this same lambda, so it keeps the same feature.
        return process(player2apiService, history, extOnLLMResponse, extOnErrMsg,
                h -> player2apiService.completeConversationToString(h, taskClass, feature), isConversation, null,
                MAX_RESPONSE_SHAPE_RETRIES, null, null);
    }

    /** Reserve this billing bucket across a pre-chat repair when there is no Jev lease. */
    synchronized boolean holdForRepair(Object owner) {
        if (!isAvailible()) return false;
        pendingRepair = Objects.requireNonNull(owner);
        return true;
    }

    synchronized void releaseRepair(Object owner) {
        if (pendingRepair == owner) pendingRepair = null;
    }

    public synchronized boolean isAvailible() {
        return !executorShutDown && activeRequestId == NO_REQUEST_ID && pendingRepair == null;
    }

    private static boolean isInterruptedLike(Throwable e) {
        if (Thread.currentThread().isInterrupted()) {
            return true;
        }
        while (e != null) {
            if (e instanceof InterruptedException) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }

    static boolean shouldRetryResponseShape(Throwable failure, int retriesRemaining) {
        if (failure == null || retriesRemaining <= 0) {
            return false;
        }
        for (int depth = 0; failure != null && depth < 4; depth++, failure = failure.getCause()) {
            Throwable current = failure;
            if (current instanceof Player2APIService.InvalidTextResponseException) {
                return true;
            }
        }
        return false;
    }
}
