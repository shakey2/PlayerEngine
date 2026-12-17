package com.player2.playerengine.player2api.decision;

import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2ClientApiBridge;
import com.player2.playerengine.player2api.decision.DecisionOutcome.Kind;
import com.player2.playerengine.player2api.decision.DecisionOutcome.TerminalCause;
import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendBound;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * The command-decision step of a companion turn (plan W4, §§2.4-2.5, §3.4). Advisory only: a resolution chooses which
 * command descriptions the turn's chat model reads; this class never builds, validates or runs a command.
 *
 * <p>Flow: admission (eligibility checks 1-11, server thread) opens a {@link DecisionTurnLease}; the one bounded send
 * runs on the "PlayerEngine-Decisions" executor; the first of the send result and the deadline task wins a CAS and
 * schedules exactly one continuation on the server thread; a cancellation closes the lease so no continuation acts.
 * Spend and gate accounting happen once, on the decision thread, when the transport returns, whether or not the
 * turn is still waiting (a late answer is reconciled and counted {@code late_discarded}). The bound's absolute
 * deadline, not the timer, decides whether a result is on time.
 *
 * <p>Each server session owns its accounting authority. Stopping retires it atomically (under the session write
 * lock): a result or deadline task of a retired session changes nothing in a later session's gate, ledger, attempt
 * registry or counts, and never continues a turn.
 */
public final class CommandDecisionService {
    private static final Logger LOGGER = LogManager.getLogger();

    public static final String THREAD_NAME = "PlayerEngine-Decisions";
    public static final int THREADS = 2;
    /** Executor permits = threads + bounded queue; none free gives {@code busy_local} at admission. */
    public static final int QUEUE_CAPACITY = 16;

    private static final CommandDecisionService GLOBAL = new CommandDecisionService(DecisionGate.global());

    private final DecisionGate gate;
    private final DecisionSpendLedger ledger = new DecisionSpendLedger();
    /** Replaced at every stop, so attempt ids never repeat across sessions (guarded by {@link #sessionLock}). */
    private DecisionAttemptRegistry registry = new DecisionAttemptRegistry();
    private final ConcurrentHashMap<UUID, Job> openByBot = new ConcurrentHashMap<>();
    private final Semaphore permits = new Semaphore(THREADS + QUEUE_CAPACITY);
    private final Map<DecisionOutcome, AtomicLong> counts = new ConcurrentHashMap<>();
    private final AtomicLong session = new AtomicLong();
    /** Read: admission and every accounting step of one session. Write: start and stop (session change). */
    private final ReentrantReadWriteLock sessionLock = new ReentrantReadWriteLock();
    private final Object executorLock = new Object();
    private ThreadPoolExecutor workers;
    private ScheduledThreadPoolExecutor deadlines;
    private volatile DecisionOptionLabels labels;

    public CommandDecisionService(DecisionGate gate) {
        this.gate = Objects.requireNonNull(gate, "gate");
    }

    /** The server-session service used by the live turn. */
    public static CommandDecisionService global() {
        return GLOBAL;
    }

    /** The continuation's input; exactly one per admitted turn. */
    public record Resolution(Kind kind, DecisionOutcome reason, @Nullable DecisionRanking ranking) {
        public Resolution {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(reason, "reason");
        }

        /** A valid, informative ranking with at least one ranked command: the turn may narrow its prompt. */
        public boolean informative() {
            return kind == Kind.ANSWERED && ranking != null && ranking.informative() && !ranking.top3().isEmpty();
        }
    }

    /**
     * The turn's server-thread continuation. It applies the prompt, submits the chat request and closes the lease
     * exactly once; it is never called for a lease that is already closed.
     */
    @FunctionalInterface
    public interface Continuation {
        void resume(DecisionTurnLease lease, Resolution resolution);
    }

    /** Server-thread scheduling that may refuse (the server is stopping); never runs the task inline. */
    @FunctionalInterface
    public interface ServerScheduler {
        boolean schedule(Runnable task);
    }

    /**
     * One turn's admission input, captured on the server thread in the prelude.
     *
     * @param facts           the bounded facts snapshot; called on the server thread only after checks 1-10 passed
     * @param optionIds       live command ids offered to the decision (controls are appended by the builder)
     * @param onServerThread  true on the server thread (the send asserts it is false)
     * @param releaseProcessing the conversation's ticket-guarded {@code releaseProcessing(ticket)}
     */
    public record Admission(DecisionEligibility.Turn turn, DecisionEligibility.Settings settings,
                            Player2APIService service, Supplier<DecisionFactsCollector.Collected> facts,
                            List<String> optionIds, String model, int deadlineMs, BooleanSupplier onServerThread,
                            ServerScheduler scheduler, LongConsumer releaseProcessing, Continuation continuation) {
        public Admission {
            Objects.requireNonNull(turn, "turn");
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(facts, "facts");
            optionIds = List.copyOf(optionIds);
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(onServerThread, "onServerThread");
            Objects.requireNonNull(scheduler, "scheduler");
            Objects.requireNonNull(releaseProcessing, "releaseProcessing");
            Objects.requireNonNull(continuation, "continuation");
        }
    }

    public sealed interface Started permits Skipped, Running {
    }

    /** Not eligible: the turn continues synchronously, byte-identical to today. */
    public record Skipped(DecisionOutcome reason) implements Started {
    }

    /** Eligible: the lease is open and the turn resumes later through the continuation. */
    public record Running(DecisionTurnLease lease) implements Started {
    }

    /** One admitted send; {@code session} is the session that admitted it and owns its accounting. */
    private record Job(Admission admission, DecisionTurnLease lease, DecisionRequestBuilder.Prepared prepared,
                       DecisionAttemptContext ctx, AtomicBoolean resumed, AtomicBoolean waitingForFallback, long session) {
    }

    /**
     * Prelude admission on the server thread (plan §1.4 checks 1-11 and §3.4.1). On {@link Running} the lease owns
     * the gate lease (bucket busy), the window slot, the chat-slot reservation, the executor permit and the deadline
     * task; on {@link Skipped} everything taken was already released.
     */
    public Started admitAndStart(Admission admission) {
        Objects.requireNonNull(admission, "admission");
        if (!admission.onServerThread().getAsBoolean()) {
            return skipped(DecisionOutcome.INTERNAL_ERROR);
        }
        Lock read = sessionLock.readLock();
        read.lock();
        try {
            DecisionEligibility eligibility = new DecisionEligibility(admission.settings(), gate, registry,
                    admission.service()::thresholdsFor, DecisionEligibility.cachedJoules());
            Player2SendBound bound = new Player2SendBound(
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, admission.deadlineMs())));
            AtomicReference<DecisionRequestBuilder.Prepared> prepared = new AtomicReference<>();
            AtomicBoolean permitHeld = new AtomicBoolean();
            DecisionEligibility.Result<DecisionTurnLease> result = eligibility.evaluate(admission.turn(),
                    admitted -> fit(admission, admitted, prepared, permitHeld),
                    admitted -> openLease(admission, admitted, bound, permitHeld));
            if (result instanceof DecisionEligibility.Skip<DecisionTurnLease> skip) {
                if (permitHeld.getAndSet(false)) {
                    permits.release();
                }
                return skipped(skip.reason());
            }
            DecisionTurnLease lease = ((DecisionEligibility.Eligible<DecisionTurnLease>) result).lease();
            DecisionEligibility.Admitted admitted = lease.admitted();
            UUID expected = admitted.route() == DecisionPayerMatrix.Route.RELAY ? admitted.billing().payerUuid() : null;
            start(new Job(admission, lease, prepared.get(),
                    new DecisionAttemptContext(admitted.attemptId(), admitted.billingKey(), expected),
                    new AtomicBoolean(false), new AtomicBoolean(false), session.get()));
            return new Running(lease);
        } finally {
            read.unlock();
        }
    }

    /** Check 11 plus the executor permit, after checks 1-10 took their slots (admission releases them on a skip). */
    private @Nullable DecisionOutcome fit(Admission admission, DecisionEligibility.Admitted admitted,
            AtomicReference<DecisionRequestBuilder.Prepared> out, AtomicBoolean permitHeld) {
        DecisionOptionLabels optionLabels = labels();
        if (optionLabels == null) {
            return DecisionOutcome.INVALID_LOCAL;
        }
        DecisionRequestBuilder.Prepared prepared;
        try {
            DecisionFactsCollector.Collected collected = admission.facts().get();
            DecisionRequestBuilder.CriteriaFormat format =
                    gate.criteriaFormat(admitted.billingKey(), admission.turn().baseUrl()) == DecisionGate.CriteriaFormat.STRING
                            ? DecisionRequestBuilder.CriteriaFormat.STRING : DecisionRequestBuilder.CriteriaFormat.OBJECT;
            prepared = new DecisionRequestBuilder(optionLabels, admission.settings().maxInputTokens())
                    .build(collected, admission.optionIds(), admission.model(), format);
        } catch (DecisionRequestBuilder.Refused refused) {
            return refused.reason();
        } catch (RuntimeException invalid) {
            return DecisionOutcome.INVALID_LOCAL;
        }
        DecisionOutcome misfit = DecisionEligibility.requestFits(admission.optionIds().size(),
                prepared.body().length, admission.settings().maxInputTokens());
        if (misfit != null) {
            return misfit;
        }
        if (!permits.tryAcquire()) {
            return DecisionOutcome.BUSY_LOCAL;
        }
        permitHeld.set(true);
        out.set(prepared);
        return null;
    }

    private DecisionTurnLease openLease(Admission admission, DecisionEligibility.Admitted admitted,
            Player2SendBound bound, AtomicBoolean permitHeld) {
        DecisionTurnLease lease = new DecisionTurnLease(admission.turn().botUuid(), admission.turn().turnTicket(),
                admitted, bound, admission.releaseProcessing());
        if (permitHeld.compareAndSet(true, false)) {
            lease.holdPermit(permits::release);
        }
        // Registered before any send so an on-time relay reply can reconcile through the bridge's sink; the requested
        // model lets either evidence path mark a model mismatch.
        ledger.open(admitted.attemptId(), admitted.billingKey(), admission.model());
        return lease;
    }

    private void start(Job job) {
        Job previous = openByBot.put(job.lease().botUuid(), job);
        if (previous != null && previous != job) {
            cancel(previous, TerminalCause.CANCELLED);
        }
        Player2SendBound bound = job.lease().bound();
        // Fence check 1 (server thread): nothing is queued once the turn was cancelled or the deadline passed.
        if (bound.fence().state() != Player2SendBound.SendFence.State.OPEN || bound.remainingMs() < 1) {
            finish(job, new DecisionSendResult.NotSent(HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED)),
                    System.nanoTime());
            return;
        }
        try {
            ThreadPoolExecutor pool;
            ScheduledThreadPoolExecutor timer;
            synchronized (executorLock) {
                pool = workers();
                timer = deadlineTimer();
            }
            long delay = Math.max(0L, bound.deadlineNanos() - System.nanoTime());
            Future<?> deadline = timer.schedule(() -> onDeadline(job), delay, TimeUnit.NANOSECONDS);
            job.lease().holdDeadlineTask(deadline);
            pool.execute(() -> runJob(job));
        } catch (RejectedExecutionException rejected) {
            bound.abort();
            finish(job, new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR), System.nanoTime());
        }
    }

    /** Decision thread: fence check 2 runs in the transport, then the single bounded send; never on the tick. */
    private void runJob(Job job) {
        Player2SendBound bound = job.lease().bound();
        DecisionSendResult result;
        long arrivedNanos;
        try {
            if (job.admission().onServerThread().getAsBoolean()) {
                bound.abort();
                result = new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
            } else {
                DecisionEligibility.Admitted admitted = job.lease().admitted();
                result = Player2DecisionTransport.forService(job.admission().service())
                        .send(admitted.billing(), job.prepared().body(), bound, job.ctx());
                if (result == null) {
                    result = closedResult(bound);
                }
            }
        } catch (RuntimeException unexpected) {
            result = closedResult(bound);
        } finally {
            // Authoritative arrival: the moment the transport handed back its result (or failed).
            arrivedNanos = System.nanoTime();
            job.lease().releasePermit();
        }
        finish(job, result, arrivedNanos);
    }

    private static DecisionSendResult closedResult(Player2SendBound bound) {
        if (bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED) {
            return new DecisionSendResult.Unknown(DecisionOutcome.INTERNAL_ERROR);
        }
        bound.abort();
        return new DecisionSendResult.NotSent(DecisionOutcome.INTERNAL_ERROR);
    }

    /** The deadline task aborts the fence and resumes the turn with today's prompt if the send has not won. */
    private void onDeadline(Job job) {
        Lock read = sessionLock.readLock();
        read.lock();
        try {
            if (job.session() != session.get()) {
                return;
            }
            resolve(job, deadlineResolution(job.lease().bound()));
        } finally {
            read.unlock();
        }
    }

    /** The one outcome after the bound's absolute deadline: fence aborted, today's prompt. */
    private static Resolution deadlineResolution(Player2SendBound bound) {
        bound.abort();
        return bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED
                ? new Resolution(Kind.UNKNOWN, DecisionOutcome.DEADLINE, null)
                : new Resolution(Kind.NOT_SENT, HTTPUtils.notSentReason(bound, DecisionOutcome.EXPIRED_QUEUED), null);
    }

    /**
     * Accounting happens once per send; only the CAS winner resumes the turn. A result that arrived at or after the
     * bound's deadline is settled the same way but resolves exactly as the deadline does, whether or not the timer
     * has run yet. A retired session's result changes nothing: its gate, ledger and turn ended at stop.
     */
    private void finish(Job job, DecisionSendResult result, long arrivedNanos) {
        Lock read = sessionLock.readLock();
        read.lock();
        try {
            if (job.session() != session.get()) {
                return;
            }
            Resolution resolution;
            try {
                resolution = account(job, result);
            } catch (RuntimeException accountingFault) {
                LOGGER.warn("command_decision_accounting_fault");
                resolution = new Resolution(Kind.REJECTED, DecisionOutcome.INTERNAL_ERROR, null);
            }
            boolean expired = arrivedNanos - job.lease().bound().deadlineNanos() >= 0L;
            if (expired) {
                resolution = deadlineResolution(job.lease().bound());
            }
            boolean won = resolve(job, resolution);
            if (result instanceof DecisionSendResult.Answered && (!won || expired)) {
                count(DecisionOutcome.LATE_DISCARDED);
            }
        } finally {
            read.unlock();
        }
    }

    /**
     * The ledger steps of one send result: the window slot and reservation are kept once the fence committed and
     * released otherwise, then an answered reply gets the strict check on its original bytes (usage and model
     * mismatch settle once). Returns the validator's result, or null for a result without a reply. Shared with the
     * private transport self-test so it exercises this exact step.
     */
    static @Nullable DecisionReplyValidator.Result settleSend(DecisionRequestBuilder.Prepared prepared,
            DecisionSendResult result, Player2SendBound bound, @Nullable DecisionGate.Admission slot,
            DecisionSpendLedger ledger, String attemptId) {
        if (bound.fence().state() == Player2SendBound.SendFence.State.COMMITTED) {
            if (slot != null) {
                slot.keepSlot();
            }
            ledger.committed(attemptId, prepared.body().length);
        } else {
            if (slot != null) {
                slot.releaseSlot();
            }
            ledger.notSent(attemptId);
        }
        return result instanceof DecisionSendResult.Answered answered
                ? DecisionReplyValidator.validateAndReconcile(prepared, answered.body(), attemptId, ledger) : null;
    }

    /**
     * Ledger and gate effects of one send result (plan §3.7 handling table, §3.8). Never resends; a 401 or 402 has no
     * re-auth or account switch here; usage is reconciled at most once per attempt (ledger CAS).
     */
    private Resolution account(Job job, DecisionSendResult result) {
        DecisionEligibility.Admitted admitted = job.lease().admitted();
        String key = admitted.billingKey();
        String attemptId = admitted.attemptId();
        String baseUrl = job.admission().turn().baseUrl();
        // Strict checks on the original bytes; usage and model mismatch settle once (no-op if the relay sink did).
        DecisionReplyValidator.Result validated = settleSend(job.prepared(), result, job.lease().bound(),
                admitted.gate(), ledger, attemptId);
        if (result instanceof DecisionSendResult.NotSent notSent) {
            return new Resolution(Kind.NOT_SENT, notSent.reason(), null);
        }
        if (result instanceof DecisionSendResult.Answered) {
            if (validated instanceof DecisionReplyValidator.ValidReply valid) {
                gate.recordAnswered(key);
                DecisionRanking ranking = DecisionRanking.from(valid);
                return new Resolution(Kind.ANSWERED, ranking.source(), ranking);
            }
            DecisionReplyValidator.Rejected rejected = (DecisionReplyValidator.Rejected) validated;
            if (gate.recordInvalid(key)) {
                operatorNotice(key, DecisionOutcome.INVALID_REPLY);
            }
            return new Resolution(Kind.REJECTED, rejected.code(), null);
        }
        if (result instanceof DecisionSendResult.Failed failed) {
            return new Resolution(Kind.REJECTED, failed(job, key, baseUrl, failed), null);
        }
        DecisionSendResult.Unknown unknown = (DecisionSendResult.Unknown) result;
        if (unknown.reason() == DecisionOutcome.EXPIRED_RELAY) {
            // The updated relay client refused after its window: confirmed not sent (no-op if the sink already did).
            ledger.reconcileConfirmedNotSent(attemptId);
            return new Resolution(Kind.CONFIRMED_NOT_SENT, DecisionOutcome.EXPIRED_RELAY, null);
        }
        if (unknown.reason() != DecisionOutcome.CANCELLED && gate.recordUnknown(key)) {
            LOGGER.warn("command_decision_paused reason={}", DecisionOutcome.PAUSED_UNKNOWN.code());
        }
        return new Resolution(Kind.UNKNOWN, unknown.reason(), null);
    }

    private DecisionOutcome failed(Job job, String key, String baseUrl, DecisionSendResult.Failed failed) {
        switch (failed.kind()) {
            case BAD_REQUEST -> {
                if (job.prepared().format() == DecisionRequestBuilder.CriteriaFormat.OBJECT) {
                    gate.useStringCriteria(key, baseUrl);
                } else if (gate.recordInvalid(key)) {
                    operatorNotice(key, DecisionOutcome.INVALID_REPLY);
                }
                return DecisionOutcome.INVALID_REPLY;
            }
            case MODEL_REJECTED, ENDPOINT_NOT_FOUND -> {
                if (gate.markUnsupported(key, baseUrl)) {
                    operatorNotice(key, DecisionOutcome.UNSUPPORTED);
                }
                return DecisionOutcome.UNSUPPORTED;
            }
            case UNSUPPORTED_MEDIA_TYPE -> {
                if (gate.recordInvalid(key)) {
                    operatorNotice(key, DecisionOutcome.INVALID_REPLY);
                }
                return DecisionOutcome.UNSUPPORTED_MEDIA_TYPE;
            }
            case INSUFFICIENT_CREDITS -> {
                gate.recordCredits(key);
                return DecisionOutcome.PAUSED_CREDITS;
            }
            case RATE_LIMITED -> {
                gate.recordThrottled(key, failed.retryAfterSeconds());
                return DecisionOutcome.PAUSED_THROTTLED;
            }
            case SERVICE_BUSY -> {
                gate.recordThrottled(key, failed.retryAfterSeconds());
                return DecisionOutcome.SERVICE_BUSY;
            }
            default -> {
                // 401 and other statuses: no token change and no pause here; the chat call keeps its own handling.
                return DecisionOutcome.UNEXPECTED_STATUS;
            }
        }
    }

    /** One bounded operator log line per key per session when a breaker or unsupported mark opens (reason code only). */
    private void operatorNotice(String key, DecisionOutcome reason) {
        if (gate.claimOperatorNotice(key)) {
            LOGGER.warn("command_decisions_paused_for_key reason={}", reason.code());
        }
    }

    /** CAS: the first resolution schedules the continuation; every later one is ignored. */
    private boolean resolve(Job job, Resolution resolution) {
        if (!job.resumed().compareAndSet(false, true)) {
            return false;
        }
        count(resolution.reason());
        DecisionTurnLease lease = job.lease();
        boolean scheduled;
        try {
            scheduled = job.admission().scheduler().schedule(() -> continueOnServer(job, resolution));
        } catch (RuntimeException rejected) {
            scheduled = false;
        }
        if (!scheduled) {
            openByBot.remove(lease.botUuid(), job);
            lease.close(TerminalCause.SCHEDULE_FAILED);
        }
        return true;
    }

    private void continueOnServer(Job job, Resolution resolution) {
        DecisionTurnLease lease = job.lease();
        try {
            if (lease.isClosed()) {
                return;
            }
            if (!job.admission().onServerThread().getAsBoolean()) {
                // A stopped server runs tasks inline on the caller; never resume a turn off the server thread.
                lease.close(TerminalCause.SCHEDULE_FAILED);
                return;
            }
            job.admission().continuation().resume(lease, resolution);
        } catch (RuntimeException fault) {
            LOGGER.warn("command_decision_continuation_fault");
            lease.close(TerminalCause.SUBMISSION_REFUSED);
        } finally {
            // A deferred repair still belongs to this job. Stop, disconnect and shutdown must be able to cancel it.
            if (lease.isClosed() || !job.waitingForFallback().get()) {
                lease.close(TerminalCause.SUBMISSION_REFUSED);
                openByBot.remove(lease.botUuid(), job);
            }
        }
    }

    /** Keep the same gate and chat reservation while an admitted turn awaits its optional Deep Check. */
    public boolean deferForFallback(DecisionTurnLease lease) {
        Job job = openByBot.get(lease.botUuid());
        return job != null && job.lease() == lease && !lease.isClosed()
                && job.waitingForFallback().compareAndSet(false, true);
    }

    /** Called on every deferred completion, including scheduler refusal. Never remove a newer turn. */
    public void finishFallback(DecisionTurnLease lease, TerminalCause cause) {
        lease.close(cause);
        Job job = openByBot.get(lease.botUuid());
        if (job != null && job.lease() == lease) {
            openByBot.remove(lease.botUuid(), job);
        }
    }

    /**
     * Owner stop, despawn, removal or disconnect: aborts the send fence (if still open) and closes the bot's lease
     * with {@code CANCELLED}. No chat call follows; a later reply only reconciles spend.
     *
     * @return true when an open decision lease was cancelled
     */
    public boolean cancelFor(@Nullable UUID botUuid) {
        if (botUuid == null) {
            return false;
        }
        Job job = openByBot.remove(botUuid);
        return job != null && cancel(job, TerminalCause.CANCELLED);
    }

    private boolean cancel(Job job, TerminalCause cause) {
        job.lease().bound().abort();
        job.resumed().set(true);
        return job.lease().close(cause);
    }

    /** True while the bot has an open decision lease (its turn is waiting on a decision). */
    public boolean hasOpenLease(UUID botUuid) {
        Job job = botUuid == null ? null : openByBot.get(botUuid);
        return job != null && !job.lease().isClosed();
    }

    /** Server start: a new session begins; the real spend ledger becomes the bridge's late-reply sink for it. */
    public void onServerStarted() {
        Lock write = sessionLock.writeLock();
        write.lock();
        try {
            session.incrementAndGet();
            Player2ClientApiBridge.installDecisionLateReplySink(ledger);
        } finally {
            write.unlock();
        }
    }

    /**
     * Server stop: the session is retired atomically. Its accounting authority ends first (a result or deadline task
     * still running for it changes nothing afterwards), every open lease closes with {@code SHUTDOWN}, the executors
     * stop (recreated on next use), the session's gate, ledger and attempt registry end, and the bridge's sink is
     * cleared. Waits only for an accounting step already in progress (it holds no I/O).
     */
    public void onServerStopped() {
        List<Runnable> dropped = new ArrayList<>();
        Lock write = sessionLock.writeLock();
        write.lock();
        try {
            session.incrementAndGet();
            for (Job job : new ArrayList<>(openByBot.values())) {
                openByBot.remove(job.lease().botUuid(), job);
                cancel(job, TerminalCause.SHUTDOWN);
            }
            synchronized (executorLock) {
                if (workers != null) {
                    dropped.addAll(workers.shutdownNow());
                    workers = null;
                }
                if (deadlines != null) {
                    deadlines.shutdownNow();
                    deadlines = null;
                }
            }
            Player2ClientApiBridge.installDecisionLateReplySink(null);
            ledger.clearSession();
            // A fresh registry (new instance id): attempt ids of the retired session can never match a later one.
            registry = new DecisionAttemptRegistry();
            gate.clearSession();
        } finally {
            write.unlock();
        }
        if (!dropped.isEmpty()) {
            // Dropped jobs never reach their finally; their leases were closed above, which returned the permits.
            LOGGER.info("command_decisions_shutdown dropped_jobs={}", dropped.size());
        }
    }

    /**
     * Monotonic server-session number, advanced at start and at stop (part of every context scope, so a new session
     * drops older facts).
     */
    public long sessionId() {
        return session.get();
    }

    public DecisionSpendLedger ledger() {
        return ledger;
    }

    public DecisionGate gate() {
        return gate;
    }

    /** In-memory counts per skip reason, resolution reason and {@code late_discarded}, since start. */
    public Map<DecisionOutcome, Long> counts() {
        Map<DecisionOutcome, Long> out = new EnumMap<>(DecisionOutcome.class);
        counts.forEach((k, v) -> out.put(k, v.get()));
        return Collections.unmodifiableMap(out);
    }

    public void count(DecisionOutcome outcome) {
        if (outcome != null) {
            counts.computeIfAbsent(outcome, k -> new AtomicLong()).incrementAndGet();
        }
    }

    /** Free executor permits (threads + queue); for the self-tests and the status line. */
    public int availablePermits() {
        return permits.availablePermits();
    }

    private Skipped skipped(DecisionOutcome reason) {
        count(reason);
        return new Skipped(reason);
    }

    private @Nullable DecisionOptionLabels labels() {
        DecisionOptionLabels loaded = labels;
        if (loaded == null) {
            try {
                loaded = DecisionOptionLabels.load();
                labels = loaded;
            } catch (RuntimeException invalid) {
                return null;
            }
        }
        return loaded;
    }

    private ThreadPoolExecutor workers() {
        if (workers == null || workers.isShutdown()) {
            AtomicInteger n = new AtomicInteger();
            workers = new ThreadPoolExecutor(THREADS, THREADS, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(QUEUE_CAPACITY + THREADS), r -> {
                        Thread t = new Thread(r, THREAD_NAME + "-" + n.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    });
            workers.allowCoreThreadTimeOut(true);
        }
        return workers;
    }

    private ScheduledThreadPoolExecutor deadlineTimer() {
        if (deadlines == null || deadlines.isShutdown()) {
            deadlines = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, THREAD_NAME + "-Deadline");
                t.setDaemon(true);
                return t;
            });
            deadlines.setRemoveOnCancelPolicy(true);
        }
        return deadlines;
    }

    /**
     * One conversation's decision context (plan §1.5): complete prior exchanges and finished actions, each tagged with
     * its scope (player, companion, payer, dimension, session, context epoch). In memory only, bounded, never
     * persisted or shared across conversations. The turn records into it only while the server switch is on and
     * neither the payer nor the player opted out; the collector keeps only entries whose scope equals the current one.
     *
     * <p>The context epoch (carried in {@link DecisionFactsCollector.Scope#taskRevision()}) advances at every
     * boundary of plan §1.5 that this conversation observes: a player turn whose speaker, payer or world differs from
     * the previous player turn (or whose provenance cannot be proven), a dimension change seen by the server tick, a
     * task change (below), the server switch going off, an owner stop, and clear or despawn. Advancing it drops every
     * stored fact, and a fact captured under an older epoch is never recorded or read, so a change away and back can
     * never make old facts match again. Target facts are never collected, so no separate target revision is kept (it
     * stays 0).
     *
     * <p>Task change: the companion's user task chain keeps one monotonic task generation, advanced at every task
     * start, replacement and cancellation, and tags each boundary with the captured model command whose dispatch scope
     * caused it. A boundary caused by a model command this conversation captured under the current epoch belongs to
     * this interaction chain (its own next command). Every other boundary (a typed or other external command, a stop,
     * a later step that runs outside the dispatch scope, a dispatch captured under an older epoch, one no longer in the
     * chain's log) and a missing task chain are a task change. Provenance that cannot be proven retires the context.
     */
    public static final class ConversationContext {
        static final int MAX_EXCHANGES = 8;
        static final int MAX_ACTIONS = 8;
        /** Captured model commands remembered as this context's own (oldest dropped first). */
        static final int MAX_OWNED_DISPATCHES = 16;
        /** No task generation observed yet, or the last observation had no task chain. */
        private static final long TASK_UNKNOWN = Long.MIN_VALUE;

        /** What a player turn's scope is compared on; null when the turn has no provable, permitted scope. */
        public record Identity(UUID player, UUID payer, String dimension) {
            public Identity {
                Objects.requireNonNull(player, "player");
                Objects.requireNonNull(payer, "payer");
                Objects.requireNonNull(dimension, "dimension");
            }
        }

        private final ArrayDeque<DecisionFactsCollector.PriorExchange> exchanges = new ArrayDeque<>();
        private final ArrayDeque<DecisionFactsCollector.FinishedAction> actions = new ArrayDeque<>();
        private long epoch;
        private @Nullable Identity lastIdentity;
        private @Nullable String observedDimension;
        /** The task generation every boundary up to which this context has accounted for. */
        private long knownTaskGeneration = TASK_UNKNOWN;
        /** Captured model commands of this conversation, each with the epoch it was captured under. */
        private final Map<Object, Long> ownedDispatches = new IdentityHashMap<>();
        private final ArrayDeque<Object> ownedDispatchOrder = new ArrayDeque<>();

        /** The current context epoch (scope field {@code taskRevision}). */
        public synchronized long epoch() {
            return epoch;
        }

        /**
         * A model command this conversation captured for dispatch (its task-boundary origin): the boundaries its
         * dispatch scope causes belong to this interaction chain while the epoch stays the current one.
         */
        public synchronized void ownDispatch(@Nullable Object origin) {
            if (origin == null) {
                return;
            }
            if (ownedDispatches.put(origin, epoch) == null) {
                ownedDispatchOrder.addLast(origin);
            }
            while (ownedDispatchOrder.size() > MAX_OWNED_DISPATCHES) {
                ownedDispatches.remove(ownedDispatchOrder.removeFirst());
            }
        }

        /** True when the task generation is the one this context has already accounted for (nothing to observe). */
        public synchronized boolean knowsTaskGeneration(long generation) {
            return knownTaskGeneration != TASK_UNKNOWN && knownTaskGeneration == generation;
        }

        /**
         * The companion's task boundaries since the last observation (plan §1.5 task change). Each one must have been
         * caused by a model command this context captured under the current epoch; any other boundary, a boundary no
         * longer in the log, a first sighting while facts are stored, or a missing task chain retires the context.
         *
         * @param generation the current task generation, or null when the companion has no task chain (unprovable)
         * @param origins    the origins of the newest boundaries ending at {@code generation}, oldest first (null
         *                   elements: no captured model command caused that boundary)
         * @return true when this observation retired the context
         */
        public synchronized boolean observeTask(@Nullable Long generation, List<?> origins) {
            if (generation == null) {
                boolean retire = knownTaskGeneration != TASK_UNKNOWN || !exchanges.isEmpty() || !actions.isEmpty();
                knownTaskGeneration = TASK_UNKNOWN;
                if (retire) {
                    retireLocked();
                }
                return retire;
            }
            long known = knownTaskGeneration;
            knownTaskGeneration = generation;
            if (known == TASK_UNKNOWN) {
                // First sighting: earlier boundaries cannot be proven, so nothing stored may survive it.
                if (exchanges.isEmpty() && actions.isEmpty()) {
                    return false;
                }
                retireLocked();
                return true;
            }
            if (generation == known) {
                return false;
            }
            long unseen = generation - known;
            boolean owned = unseen > 0 && unseen <= origins.size();
            for (int i = origins.size() - (int) Math.min(unseen, origins.size()); owned && i < origins.size(); i++) {
                Object origin = origins.get(i);
                Long capturedUnder = origin == null ? null : ownedDispatches.get(origin);
                owned = capturedUnder != null && capturedUnder == epoch;
            }
            if (owned) {
                return false;
            }
            retireLocked();
            return true;
        }

        /** The switch went off: task boundaries are no longer followed (the next observation is a first sighting). */
        public synchronized void forgetTask() {
            knownTaskGeneration = TASK_UNKNOWN;
            ownedDispatches.clear();
            ownedDispatchOrder.clear();
        }

        /**
         * A player turn starts: a different identity than the previous player turn's (including a turn without a
         * provable or permitted scope) is a boundary. Returns the epoch this turn's scope carries.
         */
        public synchronized long beginPlayerTurn(@Nullable Identity identity) {
            if (!Objects.equals(identity, lastIdentity)) {
                retireLocked();
            }
            lastIdentity = identity;
            return epoch;
        }

        /**
         * Server tick: the companion's current dimension, or null when the switch is off or the companion has no
         * world. Any change is a boundary, except the first sighting while nothing is stored.
         *
         * @return true when this observation retired the context
         */
        public synchronized boolean observe(@Nullable String dimension) {
            if (Objects.equals(dimension, observedDimension)) {
                return false;
            }
            String previous = observedDimension;
            observedDimension = dimension;
            if (previous == null && exchanges.isEmpty() && actions.isEmpty()) {
                return false;
            }
            retireLocked();
            return true;
        }

        /** A boundary: the epoch advances and every stored fact is dropped (owner stop, clear, despawn, opt-out). */
        public synchronized void retire() {
            retireLocked();
        }

        private void retireLocked() {
            epoch++;
            exchanges.clear();
            actions.clear();
            lastIdentity = null;
        }

        /** A complete player/companion pair under a current scope; incomplete, oversized or stale pairs are not kept. */
        public synchronized void recordExchange(@Nullable DecisionFactsCollector.Scope scope, @Nullable String player,
                @Nullable String companion) {
            if (scope == null || scope.taskRevision() != epoch || player == null || companion == null
                    || player.isBlank() || companion.isBlank()
                    || player.length() > DecisionFactsCollector.MAX_EXCHANGE_TEXT
                    || companion.length() > DecisionFactsCollector.MAX_EXCHANGE_TEXT) {
                return;
            }
            exchanges.addLast(new DecisionFactsCollector.PriorExchange(scope,
                    new DecisionFacts.Exchange(player, companion), true, false));
            while (exchanges.size() > MAX_EXCHANGES) {
                exchanges.removeFirst();
            }
        }

        /**
         * A finished registered command with a closed result, under the scope captured when it was dispatched; a
         * scope from an older epoch records nothing. Item and count stay unknown unless known.
         */
        public synchronized void recordAction(@Nullable DecisionFactsCollector.Scope scope, @Nullable String commandId,
                @Nullable DecisionFacts.ActionResult result) {
            if (scope == null || scope.taskRevision() != epoch || commandId == null || commandId.isBlank()
                    || result == null) {
                return;
            }
            actions.addLast(new DecisionFactsCollector.FinishedAction(scope,
                    new DecisionFacts.RecentAction(commandId, null, null, result), true));
            while (actions.size() > MAX_ACTIONS) {
                actions.removeFirst();
            }
        }

        /**
         * Immutable view for the collector (server thread). A scope from an older epoch (a boundary passed since the
         * turn took it) gets no history at all: only the safe current-turn facts.
         */
        public synchronized DecisionFactsCollector.Snapshot snapshot(DecisionFactsCollector.Scope scope,
                DecisionFacts.Companion companion) {
            boolean current = scope.taskRevision() == epoch;
            return new DecisionFactsCollector.Snapshot(scope, companion,
                    current ? List.copyOf(exchanges) : List.of(), current ? List.copyOf(actions) : List.of(), null);
        }

        public synchronized int size() {
            return exchanges.size() + actions.size();
        }
    }
}
