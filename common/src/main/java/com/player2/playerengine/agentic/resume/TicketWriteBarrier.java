package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Single bounded per-world disk writer with matching server-executor acknowledgement publication. */
public final class TicketWriteBarrier implements AutoCloseable {
    public static final int MAX_QUEUE_DEPTH = 16;
    public static final long WRITE_TIMEOUT_MS = 5_000L;
    private static final long ACK_RETRY_DELAY_MS = 1L;

    private final ThreadPoolExecutor writer;
    private final ScheduledThreadPoolExecutor timer;
    private final Executor acknowledgementExecutor;
    private final RecoveryFaultInjector faults;
    private final long writeTimeoutMs;
    private final ConcurrentHashMap<UUID, PendingControl> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public TicketWriteBarrier(Executor acknowledgementExecutor, RecoveryFaultInjector faults, String worldToken) {
        this(acknowledgementExecutor, faults, worldToken, WRITE_TIMEOUT_MS);
    }

    TicketWriteBarrier(
            Executor acknowledgementExecutor,
            RecoveryFaultInjector faults,
            String worldToken,
            long writeTimeoutMs
    ) {
        this.acknowledgementExecutor = Objects.requireNonNull(acknowledgementExecutor, "acknowledgementExecutor");
        this.faults = Objects.requireNonNull(faults, "faults");
        if (writeTimeoutMs < 1L || writeTimeoutMs > WRITE_TIMEOUT_MS) {
            throw new IllegalArgumentException("write timeout out of bounds");
        }
        this.writeTimeoutMs = writeTimeoutMs;
        String boundedWorld = RecoverySchema.requireToken(worldToken, "worldToken");
        ThreadFactory writerThreads = daemonFactory("chain-ticket-writer-" + boundedWorld);
        writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_QUEUE_DEPTH), writerThreads, new ThreadPoolExecutor.AbortPolicy());
        timer = new ScheduledThreadPoolExecutor(1, daemonFactory("chain-ticket-timeout-" + boundedWorld));
        // Pay thread creation during store initialization, not on the first server-thread mutation.
        // The maximum-ticket contract includes a hard 5 ms enqueue ceiling, and lazy executor startup
        // otherwise makes that first enqueue depend on host thread-creation latency.
        writer.prestartCoreThread();
        timer.prestartCoreThread();
    }

    public <I, R> CompletionStage<R> submit(Submission<I, R> submission) {
        Objects.requireNonNull(submission, "submission");
        CompletableFuture<R> future = new CompletableFuture<>();
        if (closed) {
            settleOnAcknowledgementExecutor(submission, future, new AtomicBoolean(), null,
                    submission.closedResult());
            return future;
        }
        if (submission.gate() != null) submission.gate().close();
        AtomicBoolean settled = new AtomicBoolean();
        PendingControl control = new PendingControl(submission.attemptId(), self ->
                settleOnAcknowledgementExecutor(
                        submission, future, settled, self, submission.closedResult()));
        if (pending.putIfAbsent(submission.operationId(), control) != null) {
            settleOnAcknowledgementExecutor(
                    submission, future, settled, null, submission.busyResult());
            return future;
        }

        try {
            writer.execute(() -> runIo(submission, future, settled, control));
        } catch (RejectedExecutionException queueFull) {
            settleOnAcknowledgementExecutor(
                    submission, future, settled, control, submission.queueFullResult());
            return future;
        }
        try {
            timer.schedule(() -> settleOnAcknowledgementExecutor(
                            submission, future, settled, control, submission.timeoutResult()),
                    writeTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closing) {
            settleOnAcknowledgementExecutor(
                    submission, future, settled, control, submission.closedResult());
        }
        return future;
    }

    /**
     * Durable-before-effect seam for the first EllieGPS operation of a ticket. The supplied effect
     * is invoked only after the store's write barrier has acknowledged the bound scope revision.
     */
    public <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            ChainTicketStore store,
            ChainTicket expected,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        return persistEllieGpsScopeBeforeEffectAsync(
                store, expected, expected, scopeToken, gate, effect);
    }

    /** Candidate-aware form that commits staged recovery state in the same scope-binding write. */
    public <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            ChainTicketStore store,
            ChainTicket expected,
            ChainTicket staged,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(staged, "staged");
        Objects.requireNonNull(scopeToken, "scopeToken");
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(effect, "effect");
        return store.bindEllieGpsScopeAsync(expected, staged, scopeToken, gate).thenCompose(result -> {
            if (!result.committed()) {
                return CompletableFuture.failedFuture(new ScopeBindingException(result.reasonToken()));
            }
            try {
                return Objects.requireNonNull(
                        effect.apply(result.publishedTicket()), "effect result");
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        });
    }

    private <I, R> void runIo(
            Submission<I, R> submission,
            CompletableFuture<R> future,
            AtomicBoolean settled,
            PendingControl control
    ) {
        final I ioValue;
        try {
            ioValue = submission.ioTask().call();
            faults.at(RecoveryFaultInjector.Hook.BEFORE_TICKET_ACK, submission.attemptId());
        } catch (Exception writeFailure) {
            settleOnAcknowledgementExecutor(
                    submission, future, settled, control, submission.writeFailureResult());
            return;
        }
        dispatchAcknowledgement(() -> {
            if (!settled.compareAndSet(false, true)) return;
            if (!pending.remove(submission.operationId(), control)) {
                future.complete(submission.writeFailureResult().get());
                return;
            }
            R acknowledged;
            try {
                acknowledged = submission.acknowledge().apply(ioValue);
            } catch (RuntimeException publicationFailure) {
                future.complete(submission.writeFailureResult().get());
                return;
            }
            future.complete(acknowledged);
            try {
                faults.at(RecoveryFaultInjector.Hook.AFTER_TICKET_ACK, submission.attemptId());
            } catch (RecoveryFaultInjector.InjectedFault afterAcknowledgement) {
                // The matching acknowledgement and publication are already complete.
            }
        });
    }

    private <I, R> void settleOnAcknowledgementExecutor(
            Submission<I, R> submission,
            CompletableFuture<R> future,
            AtomicBoolean settled,
            PendingControl control,
            Supplier<R> result
    ) {
        dispatchAcknowledgement(() -> {
            if (!settled.compareAndSet(false, true)) return;
            if (control != null) pending.remove(submission.operationId(), control);
            try {
                future.complete(result.get());
            } catch (RuntimeException resultFailure) {
                future.completeExceptionally(resultFailure);
            }
        });
    }

    private void dispatchAcknowledgement(Runnable acknowledgement) {
        try {
            acknowledgementExecutor.execute(acknowledgement);
        } catch (RejectedExecutionException retryableRejection) {
            try {
                timer.schedule(() -> dispatchAcknowledgement(acknowledgement),
                        ACK_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException timerClosed) {
                // Permanently stopped executors fail closed; no continuation runs off-thread.
            }
        }
    }

    public boolean isPending(UUID operationId) {
        return pending.containsKey(operationId);
    }

    public int queuedWrites() {
        return writer.getQueue().size();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        pending.values().forEach(control -> control.closeAction().accept(control));
        writer.shutdownNow();
        timer.schedule(timer::shutdown, WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private static ThreadFactory daemonFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    public record Submission<I, R>(
            UUID operationId,
            UUID attemptId,
            OperationMutationGate gate,
            Callable<I> ioTask,
            Function<I, R> acknowledge,
            Supplier<R> busyResult,
            Supplier<R> queueFullResult,
            Supplier<R> timeoutResult,
            Supplier<R> writeFailureResult,
            Supplier<R> closedResult
    ) {
        public Submission {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(ioTask, "ioTask");
            Objects.requireNonNull(acknowledge, "acknowledge");
            Objects.requireNonNull(busyResult, "busyResult");
            Objects.requireNonNull(queueFullResult, "queueFullResult");
            Objects.requireNonNull(timeoutResult, "timeoutResult");
            Objects.requireNonNull(writeFailureResult, "writeFailureResult");
            Objects.requireNonNull(closedResult, "closedResult");
        }
    }

    private record PendingControl(UUID attemptId, Consumer<PendingControl> closeAction) {}

    /** Bounded failure surfaced when the durable scope bind did not commit. */
    public static final class ScopeBindingException extends RuntimeException {
        private final String reasonToken;

        public ScopeBindingException(String reasonToken) {
            super("EllieGPS scope binding did not commit: " + reasonToken);
            this.reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }

        public String reasonToken() {
            return reasonToken;
        }
    }
}
