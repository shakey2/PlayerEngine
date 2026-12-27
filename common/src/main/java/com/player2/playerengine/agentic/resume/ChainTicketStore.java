package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Function;

/** Per-world, per-operation sharded ticket journal with candidate-copy CAS publication. */
public final class ChainTicketStore implements AutoCloseable {
    public static final int MAX_NONTERMINAL_TICKETS_PER_BOT = 8;
    public static final int MAX_TICKETS_PER_WORLD = 128;
    public static final long TERMINAL_RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L;

    private static final UUID STARTUP_OPERATION_ID =
            UUID.nameUUIDFromBytes("chain_ticket_store_startup".getBytes(StandardCharsets.UTF_8));

    private final Path worldRoot;
    private final Path storeRoot;
    private final Path ticketsRoot;
    private final Path quarantineRoot;
    private final ChainTicketCodec codec;
    private final TicketWriteBarrier writeBarrier;
    private final RecoveryFaultInjector faults;
    private final LongSupplier clock;
    private final ExecutableCompatibility executableCompatibility;
    private final Map<UUID, ChainTicket> pendingCandidates = new HashMap<>();
    private final Set<UUID> durabilityAmbiguous = new java.util.HashSet<>();

    private volatile Map<UUID, ChainTicket> published = Map.of();
    private volatile List<ChainTicketQuarantine> quarantines = List.of();
    private volatile boolean closed;

    public ChainTicketStore(
            Path worldRoot,
            Executor serverAcknowledgementExecutor,
            RecoveryFaultInjector faults,
            LongSupplier clock,
            String worldToken,
            ExecutableCompatibility executableCompatibility
    ) {
        this.worldRoot = Objects.requireNonNull(worldRoot, "worldRoot").toAbsolutePath().normalize();
        this.storeRoot = Player2NpcPersistencePaths.persistentDataRoot(this.worldRoot)
                .resolve("taskresume").resolve("v" + RecoverySchema.STORE_LAYOUT_VERSION);
        this.ticketsRoot = storeRoot.resolve("tickets");
        this.quarantineRoot = storeRoot.resolve("quarantine");
        this.codec = new ChainTicketCodec();
        this.faults = Objects.requireNonNull(faults, "faults");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.executableCompatibility = Objects.requireNonNull(
                executableCompatibility, "executableCompatibility");
        this.writeBarrier = new TicketWriteBarrier(serverAcknowledgementExecutor, faults, worldToken);
    }

    public ChainTicketStore(Path worldRoot, Executor serverAcknowledgementExecutor, String worldToken) {
        // Safe default for early wiring: retained files quarantine until the serial integrator supplies
        // the frozen executable registry predicate through the full constructor.
        this(worldRoot, serverAcknowledgementExecutor, RecoveryFaultInjector.NONE,
                System::currentTimeMillis, worldToken, ExecutableCompatibility.REJECT_ALL);
    }

    /** Startup scan and exact crash disposition run entirely on the bounded writer. */
    public CompletionStage<StartupReport> loadAtStartupAsync() {
        UUID attemptId = UUID.randomUUID();
        return writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                STARTUP_OPERATION_ID,
                attemptId,
                null,
                () -> scanAtStartup(attemptId),
                this::publishStartup,
                () -> StartupLoad.failure("startup_barrier_busy"),
                () -> StartupLoad.failure("startup_queue_full"),
                () -> StartupLoad.failure("startup_timeout"),
                () -> StartupLoad.failure("startup_write_failed"),
                () -> StartupLoad.failure("store_closed")
        )).thenApply(StartupLoad::report);
    }

    public CompletionStage<TicketMutationResult> createAsync(
            ChainTicket candidate,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(gate, "gate");
        UUID operationId = candidate.operationId();
        synchronized (this) {
            if (closed) return completed(rejected(TicketMutationResult.Status.STORE_CLOSED,
                    operationId, "store_closed"));
            if (durabilityAmbiguous.contains(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "durability_ambiguous"));
            }
            if (published.containsKey(operationId) || pendingCandidates.containsKey(operationId)) {
                return completed(rejected(TicketMutationResult.Status.ALREADY_EXISTS,
                        operationId, "ticket_exists"));
            }
            TicketMutationResult capFailure = validateCreateCaps(candidate);
            if (capFailure != null) return completed(capFailure);
            try {
                String unsupported = executableCompatibility.rejectionReason(candidate);
                if (unsupported != null) {
                    RecoverySchema.requireToken(unsupported, "compatibility rejection");
                    return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                            operationId, "unsupported_executable"));
                }
            } catch (RuntimeException invalid) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"));
            }
            pendingCandidates.put(operationId, candidate);
        }
        UUID attemptId = candidate.recordNonce();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                gate,
                () -> {
                    byte[] encoded;
                    try {
                        codec.roundTripValidate(candidate);
                        encoded = codec.encode(candidate);
                    } catch (ChainTicketCodec.CodecException | RuntimeException invalid) {
                        return TicketIoCandidate.invalid(candidate);
                    }
                    writeDurably(candidate, encoded, attemptId);
                    return TicketIoCandidate.persisted(candidate);
                },
                io -> io.valid() ? publishCandidate(null, io.ticket())
                        : rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, candidate);
    }

    /**
     * Persists the first EllieGPS scope binding as a one-way CAS revision. Callers must await the
     * committed result before issuing the corresponding read or mutation effect.
     */
    public CompletionStage<TicketMutationResult> bindEllieGpsScopeAsync(
            ChainTicket expected,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate) {
        return bindEllieGpsScopeAsync(expected, expected, scopeToken, gate);
    }

    /**
     * Binds the first scope while carrying an unpersisted same-revision checkpoint/claims/recovery
     * candidate into that exact durable revision.
     */
    public CompletionStage<TicketMutationResult> bindEllieGpsScopeAsync(
            ChainTicket expected,
            ChainTicket staged,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(staged, "staged");
        Objects.requireNonNull(scopeToken, "scopeToken");
        Objects.requireNonNull(gate, "gate");
        if (expected.ellieGpsScopeToken() != null || staged.ellieGpsScopeToken() != null) {
            return completed(TicketMutationResult.rejected(
                    TicketMutationResult.Status.INVALID_CANDIDATE,
                    expected.operationId(), "elliegps_scope_already_bound"));
        }
        if (!expected.operationId().equals(staged.operationId())
                || !ExpectedVersion.of(expected).equals(ExpectedVersion.of(staged))
                || !expected.immutableFoundationEquals(staged)) {
            return completed(TicketMutationResult.rejected(
                    TicketMutationResult.Status.STALE_REVISION,
                    expected.operationId(), "elliegps_scope_revision_stale"));
        }
        return compareAndSetAsync(
                expected.operationId(),
                ExpectedVersion.of(expected),
                (current, nextNonce) -> {
                    if (!current.equals(expected)) {
                        throw new IllegalStateException("EllieGPS scope expected ticket drift");
                    }
                    ChainTicket merged = new ChainTicket(
                            current.identity(), current.budget(), current.plan(),
                            staged.checkpoint(), staged.claims(), staged.recovery(),
                            current.ownership(), current.completion());
                    ChainTicket bound = merged.bindEllieGpsScope(scopeToken);
                    return bound.journalRevision(
                            bound.checkpoint(), bound.claims(), bound.recovery(), nextNonce);
                },
                gate);
    }

    /** Delegates to the store-owned barrier so callers cannot invoke an EllieGPS effect early. */
    public <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            ChainTicket expected,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        return persistEllieGpsScopeBeforeEffectAsync(
                expected, expected, scopeToken, gate, effect);
    }

    /** Candidate-aware form used by recovery before a prepared task is installed. */
    public <R> CompletionStage<R> persistEllieGpsScopeBeforeEffectAsync(
            ChainTicket expected,
            ChainTicket staged,
            ChainTicket.EllieGPSScopeToken scopeToken,
            OperationMutationGate gate,
            Function<ChainTicket, CompletionStage<R>> effect) {
        return writeBarrier.persistEllieGpsScopeBeforeEffectAsync(
                this, expected, staged, scopeToken, gate, effect);
    }

    /**
     * Persists only a fresh reconciliation report while leaving the live operation gate open.
     * The report remains non-authoritative until this stage returns {@code COMMITTED}; callers
     * must not advance to a physical effect while the write is pending.
     */
    public CompletionStage<TicketMutationResult> compareAndSetReconciliationAsync(
            UUID operationId,
            ExpectedVersion expected,
            ReconciliationReport report,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(report, "report");
        return compareAndSetAsync(operationId, expected, (current, nextNonce) -> {
            ChainTicket.ClaimGroup currentClaims = current.claims();
            ChainTicket.ClaimGroup reconciled = new ChainTicket.ClaimGroup(
                    currentClaims.desiredClaims(), currentClaims.effectIntents(),
                    currentClaims.creditIntents(), report, "reconciled");
            return current.journalRevision(
                    current.checkpoint(), reconciled, current.recovery(), nextNonce);
        }, gate, false);
    }

    public CompletionStage<TicketMutationResult> compareAndSetAsync(
            UUID operationId,
            ExpectedVersion expected,
            CandidateMutation mutation,
            OperationMutationGate gate
    ) {
        return compareAndSetAsync(operationId, expected, mutation, gate, true);
    }

    private CompletionStage<TicketMutationResult> compareAndSetAsync(
            UUID operationId,
            ExpectedVersion expected,
            CandidateMutation mutation,
            OperationMutationGate gate,
            boolean closeGate
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(mutation, "mutation");
        Objects.requireNonNull(gate, "gate");
        final ChainTicket current;
        final ChainTicket candidate;
        synchronized (this) {
            if (closed) return completed(rejected(TicketMutationResult.Status.STORE_CLOSED,
                    operationId, "store_closed"));
            if (durabilityAmbiguous.contains(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "durability_ambiguous"));
            }
            if (!closeGate && !operationId.equals(gate.operationId())) {
                return completed(rejected(TicketMutationResult.Status.STALE_STATE,
                        operationId, "reconciliation_gate_mismatch"));
            }
            current = published.get(operationId);
            TicketMutationResult mismatch = expectedMismatch(operationId, current, expected);
            if (mismatch != null) return completed(mismatch);
            if (current.state().isTerminal()) {
                return completed(rejected(TicketMutationResult.Status.TERMINAL_IMMUTABLE,
                        operationId, "terminal_immutable"));
            }
            if (pendingCandidates.containsKey(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"));
            }
            UUID nextNonce = UUID.randomUUID();
            try {
                candidate = Objects.requireNonNull(mutation.apply(current, nextNonce), "candidate");
                TicketMutationResult invalid = validateMutation(current, candidate, nextNonce);
                if (invalid != null) return completed(invalid);
            } catch (RuntimeException invalid) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"));
            }
            pendingCandidates.put(operationId, candidate);
        }
        UUID attemptId = candidate.recordNonce();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                closeGate ? gate : null,
                () -> {
                    byte[] encoded;
                    try {
                        codec.roundTripValidate(candidate);
                        encoded = codec.encode(candidate);
                    } catch (ChainTicketCodec.CodecException | RuntimeException invalid) {
                        return TicketIoCandidate.invalid(candidate);
                    }
                    writeDurably(candidate, encoded, attemptId);
                    return TicketIoCandidate.persisted(candidate);
                },
                io -> io.valid() ? publishCandidate(current, io.ticket())
                        : rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, candidate);
    }

    /**
     * CAS-persist claim-only cleanup/reconciliation beside an immutable terminal task outcome.
     * This is intentionally narrower than {@link #compareAndSetAsync}: checkpoint, recovery,
     * completion, terminal state, and all frozen identity/plan fields cannot be changed here.
     */
    public CompletionStage<TicketMutationResult> compareAndSetTerminalClaimsAsync(
            UUID operationId,
            ExpectedVersion expected,
            ChainTicket.ClaimGroup expectedClaims,
            ChainTicket.ClaimGroup nextClaims,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(expectedClaims, "expectedClaims");
        Objects.requireNonNull(nextClaims, "nextClaims");
        Objects.requireNonNull(gate, "gate");
        final ChainTicket current;
        final ChainTicket candidate;
        synchronized (this) {
            if (closed) return completed(rejected(TicketMutationResult.Status.STORE_CLOSED,
                    operationId, "store_closed"));
            if (durabilityAmbiguous.contains(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "durability_ambiguous"));
            }
            current = published.get(operationId);
            TicketMutationResult mismatch = expectedMismatch(operationId, current, expected);
            if (mismatch != null) return completed(mismatch);
            if (!current.state().isTerminal() || !current.completion().isDurablyComplete()
                    || !current.claims().equals(expectedClaims)) {
                return completed(rejected(TicketMutationResult.Status.STALE_REVISION,
                        operationId, "terminal_claims_stale"));
            }
            if (expectedClaims.equals(nextClaims)) {
                return completed(TicketMutationResult.committed(current));
            }
            if (pendingCandidates.containsKey(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"));
            }
            UUID nextNonce = UUID.randomUUID();
            try {
                faults.at(RecoveryFaultInjector.Hook.BEFORE_TERMINAL_CLAIM_CAS, nextNonce);
                candidate = current.terminalClaimRevision(expectedClaims, nextClaims, nextNonce);
                TicketMutationResult invalid = validateTerminalClaimMutation(
                        current, candidate, expectedClaims, nextClaims, nextNonce);
                if (invalid != null) return completed(invalid);
            } catch (RecoveryFaultInjector.InjectedFault | RuntimeException invalid) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"));
            }
            pendingCandidates.put(operationId, candidate);
        }
        UUID attemptId = candidate.recordNonce();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                gate,
                () -> {
                    byte[] encoded;
                    try {
                        codec.roundTripValidate(candidate);
                        encoded = codec.encode(candidate);
                    } catch (ChainTicketCodec.CodecException | RuntimeException invalid) {
                        return TicketIoCandidate.invalid(candidate);
                    }
                    writeDurably(candidate, encoded, attemptId);
                    return TicketIoCandidate.persisted(candidate);
                },
                io -> io.valid() ? publishCandidate(current, io.ticket())
                        : rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, candidate).thenApply(result -> {
            if (result.committed()) {
                try {
                    faults.at(RecoveryFaultInjector.Hook.AFTER_TERMINAL_CLAIM_CAS,
                            result.publishedTicket().recordNonce());
                } catch (RecoveryFaultInjector.InjectedFault afterDurableCommit) {
                    // The adjacent claim revision is already durable and remains authoritative.
                }
            }
            return result;
        });
    }

    public CompletionStage<TicketMutationResult> pruneAsync(
            UUID operationId,
            ExpectedVersion expected,
            long nowEpochMs,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(gate, "gate");
        final ChainTicket current;
        synchronized (this) {
            current = published.get(operationId);
            TicketMutationResult mismatch = expectedMismatch(operationId, current, expected);
            if (mismatch != null) return completed(mismatch);
            if (!current.pruneEligible(nowEpochMs, TERMINAL_RETENTION_MS)) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "retention_protected"));
            }
            if (pendingCandidates.putIfAbsent(operationId, current) != null) {
                return completed(rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"));
            }
        }
        UUID attemptId = UUID.randomUUID();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                gate,
                () -> {
                    Files.deleteIfExists(ticketFile(operationId));
                    forceDirectory(ticketsRoot);
                    return current;
                },
                persisted -> publishPruned(current),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, current);
    }

    /** Idempotently acknowledges only the stable outbox receipt; terminal outcome/state cannot change. */
    public CompletionStage<TicketMutationResult> acknowledgeOutboxAsync(
            UUID operationId,
            ExpectedVersion expected,
            UUID outboxReceiptId,
            OperationMutationGate gate
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(outboxReceiptId, "outboxReceiptId");
        Objects.requireNonNull(gate, "gate");
        final ChainTicket current;
        final ChainTicket candidate;
        final byte[] encoded;
        synchronized (this) {
            current = published.get(operationId);
            TicketMutationResult mismatch = expectedMismatch(operationId, current, expected);
            if (mismatch != null) return completed(mismatch);
            if (!current.state().isTerminal() || !current.completion().isDurablyComplete()
                    || !outboxReceiptId.equals(current.completion().outbox().receiptId())) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "outbox_receipt_mismatch"));
            }
            if (current.completion().outbox().ackState()
                    == ChainTicket.CompletionOutbox.AckState.ACKNOWLEDGED) {
                return completed(TicketMutationResult.committed(current));
            }
            if (pendingCandidates.containsKey(operationId) || durabilityAmbiguous.contains(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"));
            }
            UUID nextNonce = UUID.randomUUID();
            try {
                candidate = current.acknowledgeOutbox(outboxReceiptId, nextNonce);
                codec.roundTripValidate(candidate);
                encoded = codec.encode(candidate);
                faults.at(RecoveryFaultInjector.Hook.BEFORE_OUTBOX_ACK, nextNonce);
            } catch (ChainTicketCodec.CodecException | RecoveryFaultInjector.InjectedFault
                    | RuntimeException invalid) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"));
            }
            pendingCandidates.put(operationId, candidate);
        }
        UUID attemptId = candidate.recordNonce();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId,
                attemptId,
                gate,
                () -> {
                    writeDurably(candidate, encoded, attemptId);
                    return candidate;
                },
                persisted -> publishCandidate(current, persisted),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, candidate).thenApply(result -> {
            if (result.committed()) {
                try {
                    faults.at(RecoveryFaultInjector.Hook.AFTER_OUTBOX_ACK,
                            result.publishedTicket().recordNonce());
                } catch (RecoveryFaultInjector.InjectedFault afterDurableAck) {
                    // The acknowledged receipt is already durable and remains authoritative.
                }
            }
            return result;
        });
    }

    /** CAS-persist adjacent dispatcher state without changing the immutable terminal task outcome. */
    public CompletionStage<TicketMutationResult> updateOutboxDeliveryAsync(
            UUID operationId,
            ExpectedVersion expected,
            TicketOutboxDispatcher.DeliveryRecord expectedDelivery,
            TicketOutboxDispatcher.DeliveryRecord nextDelivery
    ) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(expectedDelivery, "expectedDelivery");
        Objects.requireNonNull(nextDelivery, "nextDelivery");
        final ChainTicket current;
        final ChainTicket candidate;
        final byte[] encoded;
        synchronized (this) {
            if (closed) return completed(rejected(TicketMutationResult.Status.STORE_CLOSED,
                    operationId, "store_closed"));
            current = published.get(operationId);
            TicketMutationResult mismatch = expectedMismatch(operationId, current, expected);
            if (mismatch != null) return completed(mismatch);
            if (!current.state().isTerminal() || !current.completion().isDurablyComplete()
                    || !expectedDelivery.equals(current.completion().delivery())) {
                return completed(rejected(TicketMutationResult.Status.STALE_REVISION,
                        operationId, "outbox_delivery_stale"));
            }
            if (expectedDelivery.equals(nextDelivery)) {
                return completed(TicketMutationResult.committed(current));
            }
            if (pendingCandidates.containsKey(operationId) || durabilityAmbiguous.contains(operationId)) {
                return completed(rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"));
            }
            UUID nextNonce = UUID.randomUUID();
            try {
                candidate = current.withOutboxDelivery(expectedDelivery, nextDelivery, nextNonce);
                codec.roundTripValidate(candidate);
                encoded = codec.encode(candidate);
            } catch (ChainTicketCodec.CodecException | RuntimeException invalid) {
                return completed(rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                        operationId, "invalid_candidate"));
            }
            pendingCandidates.put(operationId, candidate);
        }
        UUID attemptId = candidate.recordNonce();
        CompletionStage<TicketMutationResult> stage = writeBarrier.submit(new TicketWriteBarrier.Submission<>(
                operationId, attemptId, new OperationMutationGate(operationId),
                () -> {
                    writeDurably(candidate, encoded, attemptId);
                    return candidate;
                },
                persisted -> publishCandidate(current, persisted),
                () -> rejected(TicketMutationResult.Status.WRITE_BARRIER_BUSY,
                        operationId, "write_barrier_busy"),
                () -> rejected(TicketMutationResult.Status.WRITE_QUEUE_FULL,
                        operationId, "write_queue_full"),
                () -> rejected(TicketMutationResult.Status.WRITE_TIMEOUT,
                        operationId, "write_timeout"),
                () -> rejected(TicketMutationResult.Status.WRITE_FAILED,
                        operationId, "ticket_write_failed"),
                () -> rejected(TicketMutationResult.Status.STORE_CLOSED,
                        operationId, "store_closed")
        ));
        return cleanupPending(stage, operationId, candidate);
    }

    public Optional<ChainTicket> get(UUID operationId) {
        return Optional.ofNullable(published.get(operationId));
    }

    public List<ChainTicket> snapshot() {
        return List.copyOf(published.values());
    }

    public List<ChainTicketQuarantine> quarantines() {
        return quarantines;
    }

    /** Deterministic oldest-first candidates; pending outboxes and active tickets are excluded. */
    public List<ChainTicket> pruneCandidates(long nowEpochMs, int limit) {
        if (limit < 0) throw new IllegalArgumentException("negative prune limit");
        return published.values().stream()
                .filter(ticket -> ticket.pruneEligible(nowEpochMs, TERMINAL_RETENTION_MS))
                .sorted(Comparator.comparingLong(
                                (ChainTicket ticket) -> ticket.completion().terminalOutcome().committedEpochMs())
                        .thenComparing(ticket -> ticket.operationId().toString()))
                .limit(limit)
                .toList();
    }

    public Path worldRoot() {
        return worldRoot;
    }

    public Path ticketsRoot() {
        return ticketsRoot;
    }

    public Path quarantineRoot() {
        return quarantineRoot;
    }

    public Path ticketFile(UUID operationId) {
        return ticketsRoot.resolve(operationId + ".json");
    }

    private synchronized TicketMutationResult validateCreateCaps(ChainTicket candidate) {
        if (published.size() + pendingCandidates.size() >= MAX_TICKETS_PER_WORLD) {
            return rejected(TicketMutationResult.Status.WORLD_TICKET_CAP,
                    candidate.operationId(), "world_ticket_cap");
        }
        long nonterminalForBot = published.values().stream()
                .filter(ticket -> ticket.botUuid().equals(candidate.botUuid()) && !ticket.state().isTerminal())
                .count();
        nonterminalForBot += pendingCandidates.values().stream()
                .filter(ticket -> ticket.botUuid().equals(candidate.botUuid()) && !ticket.state().isTerminal())
                .count();
        if (!candidate.state().isTerminal() && nonterminalForBot >= MAX_NONTERMINAL_TICKETS_PER_BOT) {
            return rejected(TicketMutationResult.Status.BOT_TICKET_CAP,
                    candidate.operationId(), "bot_ticket_cap");
        }
        return null;
    }

    private TicketMutationResult validateMutation(ChainTicket current, ChainTicket candidate, UUID nextNonce) {
        UUID operationId = current.operationId();
        boolean foundationMatches = current.immutableFoundationEquals(candidate)
                || current.immutableFoundationEqualsAfterInitialEllieGpsBind(candidate);
        if (!operationId.equals(candidate.operationId()) || !foundationMatches
                || candidate.recordRevision() != current.recordRevision() + 1L
                || !nextNonce.equals(candidate.recordNonce())
                || nextNonce.equals(current.recordNonce())) {
            return rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                    operationId, "invalid_candidate");
        }
        if (candidate.state() != current.state() && !current.state().canTransitionTo(candidate.state())) {
            return rejected(TicketMutationResult.Status.ILLEGAL_TRANSITION,
                    operationId, "illegal_transition");
        }
        return null;
    }

    private TicketMutationResult validateTerminalClaimMutation(
            ChainTicket current,
            ChainTicket candidate,
            ChainTicket.ClaimGroup expectedClaims,
            ChainTicket.ClaimGroup nextClaims,
            UUID nextNonce
    ) {
        UUID operationId = current.operationId();
        if (!current.state().isTerminal() || !current.completion().isDurablyComplete()
                || !current.claims().equals(expectedClaims)
                || !candidate.claims().equals(nextClaims)
                || !operationId.equals(candidate.operationId())
                || !current.immutableFoundationEquals(candidate)
                || candidate.state() != current.state()
                || !candidate.checkpoint().equals(current.checkpoint())
                || !candidate.recovery().equals(current.recovery())
                || !candidate.completion().equals(current.completion())
                || candidate.recordRevision() != current.recordRevision() + 1L
                || !nextNonce.equals(candidate.recordNonce())
                || nextNonce.equals(current.recordNonce())
                || candidate.ownership().leaseOwner() != null
                || candidate.ownership().leaseExpiryEpochMs() != 0L) {
            return rejected(TicketMutationResult.Status.INVALID_CANDIDATE,
                    operationId, "invalid_terminal_claim_candidate");
        }
        return null;
    }

    private TicketMutationResult expectedMismatch(
            UUID operationId,
            ChainTicket current,
            ExpectedVersion expected
    ) {
        if (current == null) return rejected(TicketMutationResult.Status.NOT_FOUND,
                operationId, "ticket_not_found");
        if (current.state() != expected.state()) return rejected(TicketMutationResult.Status.STALE_STATE,
                operationId, "stale_state");
        if (current.recordRevision() != expected.recordRevision()) {
            return rejected(TicketMutationResult.Status.STALE_REVISION,
                    operationId, "stale_revision");
        }
        if (!current.recordNonce().equals(expected.recordNonce())) {
            return rejected(TicketMutationResult.Status.STALE_NONCE,
                    operationId, "stale_nonce");
        }
        return null;
    }

    private CompletionStage<TicketMutationResult> cleanupPending(
            CompletionStage<TicketMutationResult> stage,
            UUID operationId,
            ChainTicket candidate
    ) {
        return stage.whenComplete((result, failure) -> {
            if (failure != null || result == null || !result.committed()) {
                synchronized (this) {
                    pendingCandidates.remove(operationId, candidate);
                    if (failure != null || result == null
                            || result.status() == TicketMutationResult.Status.WRITE_FAILED
                            || result.status() == TicketMutationResult.Status.WRITE_TIMEOUT) {
                        durabilityAmbiguous.add(operationId);
                    }
                }
            }
        });
    }

    private synchronized TicketMutationResult publishCandidate(ChainTicket expectedCurrent, ChainTicket candidate) {
        ChainTicket pending = pendingCandidates.get(candidate.operationId());
        ChainTicket actual = published.get(candidate.operationId());
        if (pending != candidate || !Objects.equals(expectedCurrent, actual)) {
            pendingCandidates.remove(candidate.operationId(), candidate);
            return rejected(TicketMutationResult.Status.WRITE_FAILED,
                    candidate.operationId(), "acknowledgement_mismatch");
        }
        LinkedHashMap<UUID, ChainTicket> copy = new LinkedHashMap<>(published);
        copy.put(candidate.operationId(), candidate);
        published = Map.copyOf(copy);
        pendingCandidates.remove(candidate.operationId(), candidate);
        return TicketMutationResult.committed(candidate);
    }

    private synchronized TicketMutationResult publishPruned(ChainTicket expected) {
        if (!Objects.equals(published.get(expected.operationId()), expected)) {
            pendingCandidates.remove(expected.operationId(), expected);
            return rejected(TicketMutationResult.Status.WRITE_FAILED,
                    expected.operationId(), "acknowledgement_mismatch");
        }
        LinkedHashMap<UUID, ChainTicket> copy = new LinkedHashMap<>(published);
        copy.remove(expected.operationId());
        published = Map.copyOf(copy);
        pendingCandidates.remove(expected.operationId(), expected);
        return new TicketMutationResult(TicketMutationResult.Status.PRUNED,
                expected.operationId(), null, "pruned");
    }

    private StartupLoad scanAtStartup(UUID attemptId) throws IOException {
        Files.createDirectories(ticketsRoot);
        Files.createDirectories(quarantineRoot);
        long now = clock.getAsLong();
        ArrayList<ChainTicketQuarantine> quarantineResults = new ArrayList<>();
        discardOrQuarantineTemps(now, quarantineResults);
        LinkedHashMap<UUID, LoadedFile> decoded = new LinkedHashMap<>();
        List<Path> files;
        try (var paths = Files.list(ticketsRoot)) {
            files = paths.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
        for (Path file : files) {
            LoadedFile loaded = decodeFile(file, now, quarantineResults);
            if (loaded == null) continue;
            if (decoded.putIfAbsent(loaded.ticket().operationId(), loaded) != null) {
                quarantineResults.add(quarantine(file, loaded.ticket().operationId(),
                        "duplicate_operation", now));
            }
        }

        LinkedHashMap<UUID, ChainTicket> accepted = new LinkedHashMap<>();
        HashMap<UUID, Integer> perBot = new HashMap<>();
        for (LoadedFile loaded : decoded.values()) {
            ChainTicket ticket = loaded.ticket();
            if (ticket.pruneEligible(now, TERMINAL_RETENTION_MS)) {
                Files.deleteIfExists(loaded.file());
                continue;
            }
            if (accepted.size() >= MAX_TICKETS_PER_WORLD) {
                quarantineResults.add(quarantine(loaded.file(), ticket.operationId(),
                        "world_ticket_cap", now));
                continue;
            }
            if (!ticket.state().isTerminal()) {
                int botCount = perBot.getOrDefault(ticket.botUuid(), 0);
                if (botCount >= MAX_NONTERMINAL_TICKETS_PER_BOT) {
                    quarantineResults.add(quarantine(loaded.file(), ticket.operationId(),
                            "bot_ticket_cap", now));
                    continue;
                }
                perBot.put(ticket.botUuid(), botCount + 1);
            }
            ChainTicket disposition;
            try {
                disposition = ticket.startupCandidate(now, UUID.randomUUID());
            } catch (RuntimeException invalidDisposition) {
                quarantineResults.add(quarantine(loaded.file(), ticket.operationId(),
                        "invalid_startup_disposition", now));
                continue;
            }
            if (!disposition.equals(ticket)) {
                try {
                    byte[] encoded = codec.encode(disposition);
                    codec.decode(encoded);
                    writeDurably(disposition, encoded, attemptId);
                } catch (ChainTicketCodec.CodecException | IOException
                        | RecoveryFaultInjector.InjectedFault failure) {
                    quarantineResults.add(quarantine(loaded.file(), ticket.operationId(),
                            "startup_write_failed", now));
                    continue;
                }
            }
            accepted.put(disposition.operationId(), disposition);
        }
        forceDirectory(ticketsRoot);
        StartupReport report = new StartupReport(true, accepted.size(), quarantineResults.size(),
                "startup_loaded", List.copyOf(quarantineResults));
        return new StartupLoad(Map.copyOf(accepted), List.copyOf(quarantineResults), report);
    }

    private LoadedFile decodeFile(
            Path file,
            long now,
            List<ChainTicketQuarantine> quarantineResults
    ) throws IOException {
        UUID filenameId = operationIdFromFilename(file);
        if (Files.size(file) > RecoverySchema.MAX_ENCODED_TICKET_BYTES) {
            quarantineResults.add(quarantine(file, filenameId, "oversized_record", now));
            return null;
        }
        try {
            ChainTicket ticket = codec.decode(Files.readAllBytes(file));
            if (!filenameId.equals(ticket.operationId())) {
                quarantineResults.add(quarantine(file, filenameId, "operation_path_mismatch", now));
                return null;
            }
            try {
                String unsupported = executableCompatibility.rejectionReason(ticket);
                if (unsupported != null) {
                    quarantineResults.add(quarantine(file, filenameId,
                            RecoverySchema.requireToken(unsupported, "compatibility rejection"), now));
                    return null;
                }
            } catch (RuntimeException compatibilityFailure) {
                quarantineResults.add(quarantine(file, filenameId, "compatibility_check_failed", now));
                return null;
            }
            return new LoadedFile(file, ticket);
        } catch (ChainTicketCodec.CodecException invalid) {
            quarantineResults.add(quarantine(file, filenameId, invalid.reason().token(), now));
            return null;
        }
    }

    private void discardOrQuarantineTemps(
            long now,
            List<ChainTicketQuarantine> quarantineResults
    ) throws IOException {
        List<Path> temps;
        try (var paths = Files.list(ticketsRoot)) {
            temps = paths.filter(path -> path.getFileName().toString().contains(".tmp-"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
        for (Path temp : temps) {
            UUID operationId = operationIdFromFilename(temp);
            try {
                codec.decode(Files.readAllBytes(temp));
                Files.deleteIfExists(temp);
            } catch (ChainTicketCodec.CodecException invalid) {
                quarantineResults.add(quarantine(temp, operationId, "stale_temp_invalid", now));
            }
        }
    }

    private synchronized StartupLoad publishStartup(StartupLoad load) {
        if (load.report().success()) {
            published = load.tickets();
            quarantines = load.quarantines();
            durabilityAmbiguous.clear();
        }
        return load;
    }

    private void writeDurably(ChainTicket ticket, byte[] encoded, UUID attemptId)
            throws IOException, RecoveryFaultInjector.InjectedFault, ChainTicketCodec.CodecException {
        Files.createDirectories(ticketsRoot);
        Path target = ticketFile(ticket.operationId());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp-" + attemptId);
        faults.at(RecoveryFaultInjector.Hook.BEFORE_TICKET_WRITE, attemptId);
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(encoded);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            codec.decode(Files.readAllBytes(temporary));
            faults.at(RecoveryFaultInjector.Hook.AFTER_TICKET_FSYNC, attemptId);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("atomic_replace_unavailable");
            }
            faults.at(RecoveryFaultInjector.Hook.AFTER_TICKET_REPLACE, attemptId);
            forceDirectory(ticketsRoot);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private ChainTicketQuarantine quarantine(Path source, UUID operationId, String reasonToken, long now)
            throws IOException {
        String checkedReason = RecoverySchema.requireToken(reasonToken, "quarantine reasonToken");
        Files.createDirectories(quarantineRoot);
        Path target = quarantineRoot.resolve(operationId + "-" + checkedReason + ".json");
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        return new ChainTicketQuarantine(operationId, source, target, checkedReason, now);
    }

    private static void forceDirectory(Path directory) throws IOException {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static UUID operationIdFromFilename(Path file) {
        String name = file.getFileName().toString();
        int json = name.indexOf(".json");
        String stem = json >= 0 ? name.substring(0, json) : name;
        try {
            return UUID.fromString(stem);
        } catch (IllegalArgumentException invalid) {
            return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static TicketMutationResult rejected(
            TicketMutationResult.Status status,
            UUID operationId,
            String reasonToken
    ) {
        return TicketMutationResult.rejected(status, operationId, reasonToken);
    }

    private static <T> CompletionStage<T> completed(T value) {
        return CompletableFuture.completedFuture(value);
    }

    @Override
    public synchronized void close() {
        closed = true;
        pendingCandidates.clear();
        durabilityAmbiguous.clear();
        writeBarrier.close();
    }

    @FunctionalInterface
    public interface CandidateMutation {
        ChainTicket apply(ChainTicket current, UUID nextNonce);
    }

    /** Returns a controlled quarantine reason, or {@code null} when every executable codec is supported. */
    @FunctionalInterface
    public interface ExecutableCompatibility {
        ExecutableCompatibility REJECT_ALL = ticket -> "executable_registry_required";

        String rejectionReason(ChainTicket ticket);
    }

    public record ExpectedVersion(ChainTicketState state, long recordRevision, UUID recordNonce) {
        public ExpectedVersion {
            Objects.requireNonNull(state, "state");
            if (recordRevision < 0L) throw new IllegalArgumentException("negative expected revision");
            Objects.requireNonNull(recordNonce, "recordNonce");
        }

        public static ExpectedVersion of(ChainTicket ticket) {
            return new ExpectedVersion(ticket.state(), ticket.recordRevision(), ticket.recordNonce());
        }
    }

    public record StartupReport(
            boolean success,
            int loadedTickets,
            int quarantinedTickets,
            String reasonToken,
            List<ChainTicketQuarantine> quarantines
    ) {
        public StartupReport {
            if (loadedTickets < 0 || quarantinedTickets < 0) {
                throw new IllegalArgumentException("negative startup count");
            }
            reasonToken = RecoverySchema.requireToken(reasonToken, "startup reasonToken");
            quarantines = List.copyOf(Objects.requireNonNull(quarantines, "quarantines"));
        }
    }

    private record TicketIoCandidate(ChainTicket ticket, boolean valid) {
        private TicketIoCandidate {
            Objects.requireNonNull(ticket, "ticket");
        }

        private static TicketIoCandidate persisted(ChainTicket ticket) {
            return new TicketIoCandidate(ticket, true);
        }

        private static TicketIoCandidate invalid(ChainTicket ticket) {
            return new TicketIoCandidate(ticket, false);
        }
    }

    private record LoadedFile(Path file, ChainTicket ticket) {}

    private record StartupLoad(
            Map<UUID, ChainTicket> tickets,
            List<ChainTicketQuarantine> quarantines,
            StartupReport report
    ) {
        private static StartupLoad failure(String reasonToken) {
            return new StartupLoad(Map.of(), List.of(),
                    new StartupReport(false, 0, 0, reasonToken, List.of()));
        }
    }
}
