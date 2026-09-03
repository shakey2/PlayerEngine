package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.minecraft.SchematicBuildKeyedStepExecutor;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The only checkpoint publication capability a schematic task factory may receive.
 *
 * <p>This object is deliberately not a no-op-compatible callback.  It is bound to the
 * authenticated operation's {@link ChainTicketStore} and mutation gate, and every publication is
 * therefore an asynchronous CAS on the same durable root.  A task adapter must retain the returned
 * stage and may not invoke a physical or terminal effect until that stage reports success.
 */
public final class SchematicBuildCheckpointAuthority {
    private static final Object CAS_GRANT_SEAL = new Object();
    private final ChainTicketStore store;
    private final OperationMutationGate gate;
    private final UUID operationId;
    private final UUID executionId;
    private final SchematicBuildKeyedStepExecutor.ServerGeneration serverGeneration;
    private final AtomicReference<ChainTicket> ownedTicket;
    private final GrantRegistry grantRegistry = new GrantRegistry();
    private final ConcurrentMap<UUID, GrantPublication> publications = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Boolean> consumedPublications = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, GrantAttempt> grantInFlight =
            new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Serializes grant publication/reconstruction with revoke and binds every grant to one epoch. */
    private final Object grantLifecycle = new Object();
    private long grantEpoch;
    /** Package-private race hooks used only by the executable recovery fixtures. */
    private Runnable grantBeforeRegistrationProbe = () -> { };
    private Runnable grantAfterRegistrationProbe = () -> { };

    public SchematicBuildCheckpointAuthority(
            ChainTicketStore store,
            OperationMutationGate gate,
            UUID operationId,
            UUID executionId
    ) {
        this(store, gate, operationId, executionId, null, null);
    }

    /**
     * Binds the authority to the exact ticket version already selected by the coordinator.
     * Task code should use {@link #bound()} so it never has to carry the raw expected ticket.
     */
    public SchematicBuildCheckpointAuthority(
            ChainTicketStore store,
            OperationMutationGate gate,
            UUID operationId,
            UUID executionId,
            ChainTicket expectedTicket
    ) {
        this(store, gate, operationId, executionId, expectedTicket, null);
    }

    /**
     * Binds publication grants to one server-start generation.  The generation is an opaque token
     * emitted by the recovery runtime's server template; a different authority/store/generation
     * cannot consume the resulting grant.
     */
    public SchematicBuildCheckpointAuthority(
            ChainTicketStore store,
            OperationMutationGate gate,
            UUID operationId,
            UUID executionId,
            ChainTicket expectedTicket,
            SchematicBuildKeyedStepExecutor.ServerGeneration serverGeneration
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.operationId = RecoveryIds.require(operationId, "checkpoint authority operationId");
        this.executionId = RecoveryIds.require(executionId, "checkpoint authority executionId");
        this.serverGeneration = serverGeneration;
        if (!this.operationId.equals(gate.operationId())) {
            throw new IllegalArgumentException("checkpoint authority gate identity drift");
        }
        if (expectedTicket != null) validateExpected(expectedTicket);
        this.ownedTicket = new AtomicReference<>(expectedTicket == null
                ? store.get(this.operationId).orElse(null) : expectedTicket);
    }

    public UUID operationId() { return operationId; }

    public UUID executionId() { return executionId; }

    /** Server-template identity fence; the token itself is never serialized or task-authored. */
    public boolean isBoundToServerGeneration(
            SchematicBuildKeyedStepExecutor.ServerGeneration candidate
    ) {
        return serverGeneration != null && serverGeneration == candidate;
    }

    /** Marker used by task adapters to reject CheckpointStore.NONE/no-op substitutions. */
    public boolean isDurableAuthority() { return true; }

    /**
     * Returns the task-facing bound capability. It owns the current expected ticket/version and
     * advances that reference only after a successful asynchronous CAS publication.
     */
    public Bound bound() { return new Bound(this); }

    /**
     * Adopts a newer durable revision for the same installed checkpoint.
     *
     * <p>Claim writes and coordinator-owned active-tick journals share this ticket CAS root but do
     * not pass through the checkpoint authority.  The acknowledged revision must therefore still
     * be the exact durable ticket (or an older revision of that same durable lineage), and it may
     * advance only the already-installed operation/execution/checkpoint/attempt.  This lets claim
     * acknowledgements converge after active-tick accounting without admitting a replacement,
     * next-step, terminal, or synthetic ticket.  Late acknowledgements can never regress the
     * locally owned revision.
     */
    public Optional<ChainTicket> refreshDurableTicket(ChainTicket acknowledged) {
        if (acknowledged == null) return Optional.empty();
        try {
            validateExpected(acknowledged);
        } catch (RuntimeException identityDrift) {
            return Optional.empty();
        }
        ChainTicket durable = store.get(operationId).orElse(null);
        if (durable == null || acknowledged.recordRevision() > durable.recordRevision()
                || (acknowledged.recordRevision() == durable.recordRevision()
                && !acknowledged.equals(durable))) {
            return Optional.empty();
        }
        while (true) {
            ChainTicket current = ownedTicket.get();
            if (current == null || !sameInstalledCheckpoint(current, acknowledged)
                    || !sameInstalledCheckpoint(current, durable)) {
                return Optional.empty();
            }
            if (durable.recordRevision() < current.recordRevision()) {
                return Optional.of(current);
            }
            if (durable.recordRevision() == current.recordRevision()) {
                return current.equals(durable) ? Optional.of(current) : Optional.empty();
            }
            if (ownedTicket.compareAndSet(current, durable)) {
                return Optional.of(durable);
            }
        }
    }

    private static boolean sameInstalledCheckpoint(ChainTicket left, ChainTicket right) {
        RecoveryCheckpoint leftCheckpoint = left.checkpoint().current();
        RecoveryCheckpoint rightCheckpoint = right.checkpoint().current();
        return left.identity().equals(right.identity())
                && left.budget().equals(right.budget())
                && left.plan().equals(right.plan())
                && left.completion().equals(right.completion())
                && left.state() == right.state()
                && left.state().isMutating()
                && leftCheckpoint != null
                && rightCheckpoint != null
                && leftCheckpoint.checkpointId().equals(rightCheckpoint.checkpointId())
                && leftCheckpoint.cursor() == rightCheckpoint.cursor()
                && leftCheckpoint.activeStepId().equals(rightCheckpoint.activeStepId())
                && leftCheckpoint.phase() == rightCheckpoint.phase()
                && leftCheckpoint.attemptId().equals(rightCheckpoint.attemptId())
                && leftCheckpoint.hardDeadlineEpochMs()
                == rightCheckpoint.hardDeadlineEpochMs()
                && leftCheckpoint.checkpointCodecId()
                .equals(rightCheckpoint.checkpointCodecId())
                && leftCheckpoint.checkpointCodecVersion()
                == rightCheckpoint.checkpointCodecVersion();
    }

    /**
     * Server-side grant issuance.  This raw-authority method is deliberately separate from
     * {@link Bound}: task-facing code may acknowledge ordinary checkpoints, but it can never mint
     * the child-executor capability used to install a schematic root.
     */
    public CompletionStage<Optional<CASGrant>> acknowledgeGrantAsync(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        return acknowledgeGrantOwnedAsync(checkpoint, receipts, frozenIdentityFingerprints,
                nextRecovery);
    }

    /** A fail-closed, non-blocking task-facing checkpoint capability. */
    public static final class Bound {
        private final SchematicBuildCheckpointAuthority authority;

        private Bound(SchematicBuildCheckpointAuthority authority) {
            this.authority = authority;
        }

        public UUID operationId() { return authority.operationId; }

        public UUID executionId() { return authority.executionId; }

        public boolean isDurableAuthority() { return authority.isDurableAuthority(); }

        public CompletionStage<SchematicBuildCheckpointFence.Acknowledgement> acknowledgeAsync(
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints,
                ChainTicket.RecoveryGroup nextRecovery
        ) {
            return authority.acknowledgeOwnedAsync(checkpoint, receipts,
                    frozenIdentityFingerprints, nextRecovery);
        }

        public <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>>
                afterAcknowledgedAsync(
                        RecoveryCheckpoint checkpoint,
                        List<ResourceReceipt> receipts,
                        List<String> frozenIdentityFingerprints,
                        ChainTicket.RecoveryGroup nextRecovery,
                        Supplier<CompletionStage<T>> nextEffect
                ) {
            return authority.afterAcknowledgedOwnedAsync(checkpoint, receipts,
                    frozenIdentityFingerprints, nextRecovery, nextEffect);
        }

        public CompletionStage<SchematicBuildCheckpointFence.TerminalAdmission> admitTerminalAsync(
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints,
                ChainTicket.RecoveryGroup nextRecovery
        ) {
            return authority.admitTerminalOwnedAsync(checkpoint, receipts,
                    frozenIdentityFingerprints, nextRecovery);
        }

        public <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>> afterDurableAsync(
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints,
                ChainTicket.RecoveryGroup nextRecovery,
                Supplier<CompletionStage<T>> terminalContinuation
        ) {
            return authority.afterDurableOwnedAsync(checkpoint, receipts,
                    frozenIdentityFingerprints, nextRecovery, terminalContinuation);
        }

    }

    /**
     * Opaque proof of one successful checkpoint CAS.  The constructor and issuer are private to
     * this authority; consumers can only inspect the exact identity the authority authenticated.
     */
    public static final class CASGrant {
        private final GrantRegistry registry;
        private final Object seal;
        private final UUID operationId;
        private final UUID executionId;
        private final UUID checkpointId;
        private final long publishedRevision;
        private final long epoch;

        private CASGrant(
                GrantRegistry registry,
                UUID operationId,
                UUID executionId,
                UUID checkpointId,
                long publishedRevision,
                long epoch
        ) {
            this.registry = Objects.requireNonNull(registry, "grant registry");
            this.seal = CAS_GRANT_SEAL;
            this.operationId = RecoveryIds.require(operationId, "CAS grant operationId");
            this.executionId = RecoveryIds.require(executionId, "CAS grant executionId");
            this.checkpointId = RecoveryIds.require(checkpointId, "CAS grant checkpointId");
            if (publishedRevision < 0L) {
                throw new IllegalArgumentException("CAS grant revision must be non-negative");
            }
            this.publishedRevision = publishedRevision;
            if (epoch < 0L) {
                throw new IllegalArgumentException("CAS grant epoch must be non-negative");
            }
            this.epoch = epoch;
        }

        private static CASGrant issued(
                SchematicBuildCheckpointAuthority issuer,
                ChainTicket published,
                RecoveryCheckpoint checkpoint,
                long epoch
        ) {
            CASGrant grant = new CASGrant(issuer.grantRegistry,
                    published.operationId(), published.identity().executionId(),
                    checkpoint.checkpointId(), published.recordRevision(), epoch);
            issuer.grantRegistry.issue(grant, new GrantIdentity(issuer, issuer.store,
                    issuer.serverGeneration, grant.operationId, grant.executionId,
                    grant.checkpointId, grant.publishedRevision, grant.epoch));
            return grant;
        }

        public UUID operationId() { return operationId; }

        public UUID executionId() { return executionId; }

        public UUID checkpointId() { return checkpointId; }

        public long publishedRevision() { return publishedRevision; }

        /** The executor's identity fence; the private seal is checked before fields are trusted. */
        public boolean matches(
                UUID operationId,
                UUID executionId,
                UUID checkpointId,
                long publishedRevision
        ) {
            GrantIdentity issued = registry.identity(this);
            return seal == CAS_GRANT_SEAL
                    && issued != null
                    && issued.operationId.equals(operationId)
                    && issued.executionId.equals(executionId)
                    && issued.checkpointId.equals(checkpointId)
                    && issued.publishedRevision == publishedRevision
                    && issued.epoch == epoch
                    && this.operationId.equals(issued.operationId)
                    && this.executionId.equals(issued.executionId)
                    && this.checkpointId.equals(issued.checkpointId)
                    && this.publishedRevision == issued.publishedRevision
                    && this.epoch == issued.epoch;
        }

        /** Exact server binding fence used by the child executor before it trusts the grant. */
        public boolean matchesServerBinding(
                SchematicBuildCheckpointAuthority authority,
                SchematicBuildKeyedStepExecutor.ServerGeneration generation
        ) {
            if (authority == null || generation == null) return false;
            GrantIdentity issued = registry.identity(this);
            return matches(authority.operationId, authority.executionId,
                    checkpointId, publishedRevision)
                    && issued != null
                    && issued.issuer == authority
                    && issued.store == authority.store
                    && issued.serverGeneration == generation
                    && authority.isBoundToServerGeneration(generation)
                    && authority.acceptsGrant(this, issued.epoch);
        }
    }

    private record GrantIdentity(
            SchematicBuildCheckpointAuthority issuer,
            ChainTicketStore store,
            SchematicBuildKeyedStepExecutor.ServerGeneration serverGeneration,
            UUID operationId,
            UUID executionId,
            UUID checkpointId,
            long publishedRevision,
            long epoch
    ) { }

    /** Authority-lifetime weak identity registry; shutdown/revoke invalidates all outstanding grants. */
    private static final class GrantRegistry {
        private final WeakHashMap<CASGrant, GrantIdentity> issued = new WeakHashMap<>();

        private synchronized void issue(CASGrant grant, GrantIdentity identity) {
            issued.put(Objects.requireNonNull(grant, "grant"),
                    Objects.requireNonNull(identity, "grant identity"));
        }

        private synchronized GrantIdentity identity(CASGrant grant) {
            return grant == null ? null : issued.get(grant);
        }

        private synchronized boolean consume(
                CASGrant grant, SchematicBuildCheckpointAuthority issuer
        ) {
            GrantIdentity identity = grant == null ? null : issued.get(grant);
            if (identity == null || identity.issuer() != issuer) return false;
            return issued.remove(grant) != null;
        }

        private synchronized void revokeAll() { issued.clear(); }
    }

    private record GrantPublication(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery,
            ChainTicket publishedTicket,
            CASGrant grant
    ) {
        private boolean matches(
                RecoveryCheckpoint candidate,
                List<ResourceReceipt> candidateReceipts,
                List<String> candidateFingerprints,
                ChainTicket.RecoveryGroup candidateRecovery
        ) {
            return checkpoint.equals(candidate)
                    && receipts.equals(candidateReceipts)
                    && frozenIdentityFingerprints.equals(candidateFingerprints)
                    && nextRecovery.equals(candidateRecovery);
        }
    }

    private static final class GrantAttempt {
        private final RecoveryCheckpoint checkpoint;
        private final List<ResourceReceipt> receipts;
        private final List<String> frozenIdentityFingerprints;
        private final ChainTicket.RecoveryGroup nextRecovery;
        private final CompletableFuture<Optional<CASGrant>> future = new CompletableFuture<>();

        private GrantAttempt(
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints,
                ChainTicket.RecoveryGroup nextRecovery
        ) {
            this.checkpoint = checkpoint;
            this.receipts = receipts;
            this.frozenIdentityFingerprints = frozenIdentityFingerprints;
            this.nextRecovery = nextRecovery;
        }

        private boolean matches(
                RecoveryCheckpoint candidate,
                List<ResourceReceipt> candidateReceipts,
                List<String> candidateFingerprints,
                ChainTicket.RecoveryGroup candidateRecovery
        ) {
            return checkpoint.equals(candidate)
                    && receipts.equals(candidateReceipts)
                    && frozenIdentityFingerprints.equals(candidateFingerprints)
                    && nextRecovery.equals(candidateRecovery);
        }
    }

    public CompletionStage<SchematicBuildCheckpointFence.Acknowledgement> acknowledgeAsync(
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        validateExpected(expected);
        return SchematicBuildCheckpointFence.acknowledgeAsync(
                store, expected, checkpoint, receipts, frozenIdentityFingerprints, gate, nextRecovery);
    }

    public <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>> afterAcknowledgedAsync(
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery,
            Supplier<CompletionStage<T>> nextEffect
    ) {
        validateExpected(expected);
        return SchematicBuildCheckpointFence.afterAcknowledgedAsync(
                store, expected, checkpoint, receipts, frozenIdentityFingerprints, gate,
                nextRecovery, nextEffect);
    }

    public CompletionStage<SchematicBuildCheckpointFence.TerminalAdmission> admitTerminalAsync(
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        validateExpected(expected);
        return SchematicBuildCheckpointFence.admitTerminalAsync(
                store, expected, checkpoint, receipts, frozenIdentityFingerprints, gate, nextRecovery);
    }

    /**
     * Fail-closed terminal composition.  The continuation is not requested until the pending
     * receipt/checkpoint CAS has been acknowledged by the ticket store.
     */
    public <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>> afterDurableAsync(
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery,
            Supplier<CompletionStage<T>> terminalContinuation
    ) {
        validateExpected(expected);
        return SchematicBuildCheckpointFence.afterDurableAsync(
                store, expected, checkpoint, receipts, frozenIdentityFingerprints, gate,
                nextRecovery, terminalContinuation);
    }

    /**
     * Idempotent child-grant admission.  The checkpoint UUID is the durable publication key: a
     * duplicate request first reuses this authority's cached grant, then re-reads the durable root
     * so a restarted authority can reconstruct the same operation/execution/checkpoint/revision
     * without issuing another CAS.
     */
    private CompletionStage<Optional<CASGrant>> acknowledgeGrantOwnedAsync(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        List<ResourceReceipt> checkedReceipts = List.copyOf(
                Objects.requireNonNull(receipts, "receipts"));
        List<String> checkedFingerprints = List.copyOf(
                Objects.requireNonNull(frozenIdentityFingerprints, "frozen identity fingerprints"));
        Objects.requireNonNull(nextRecovery, "next recovery");
        GrantAttempt requested;
        synchronized (grantLifecycle) {
            if (!grantLifecycleOpenLocked()
                    || consumedPublications.containsKey(checkpoint.checkpointId())) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            GrantPublication cached = publications.get(checkpoint.checkpointId());
            if (cached != null) {
                return CompletableFuture.completedFuture(cached.matches(checkpoint, checkedReceipts,
                        checkedFingerprints, nextRecovery)
                        ? Optional.of(cached.grant()) : Optional.empty());
            }

            requested = new GrantAttempt(checkpoint, checkedReceipts,
                    checkedFingerprints, nextRecovery);
            GrantAttempt inFlight = grantInFlight.putIfAbsent(checkpoint.checkpointId(), requested);
            if (inFlight != null) {
                return inFlight.matches(checkpoint, checkedReceipts, checkedFingerprints, nextRecovery)
                        ? inFlight.future : CompletableFuture.completedFuture(Optional.empty());
            }
        }

        ChainTicket current = ownedTicket.get();
        if (current == null) current = store.get(operationId).orElse(null);
        if (checkpointIdentityDrift(current, checkpoint)) {
            synchronized (grantLifecycle) {
                grantInFlight.remove(checkpoint.checkpointId(), requested);
                requested.future.complete(Optional.empty());
            }
            return requested.future;
        }

        synchronized (grantLifecycle) {
            if (!grantLifecycleOpenLocked()) {
                grantInFlight.remove(checkpoint.checkpointId(), requested);
                requested.future.complete(Optional.empty());
                return requested.future;
            }
            grantBeforeRegistrationProbe.run();
            if (!grantLifecycleOpenLocked()) {
                grantInFlight.remove(checkpoint.checkpointId(), requested);
                requested.future.complete(Optional.empty());
                return requested.future;
            }
            GrantPublication durable = publicationFromCurrentLocked(checkpoint, checkedReceipts,
                    checkedFingerprints, nextRecovery);
            if (durable != null) {
                GrantPublication existing = publications.putIfAbsent(checkpoint.checkpointId(), durable);
                requested.future.complete(Optional.of(
                        existing == null ? durable.grant() : existing.grant()));
                grantInFlight.remove(checkpoint.checkpointId(), requested);
                return requested.future;
            }
        }

        try {
            acknowledgeOwnedAsync(checkpoint, checkedReceipts, checkedFingerprints, nextRecovery)
                    .whenComplete((acknowledgement, failure) -> {
                        synchronized (grantLifecycle) {
                            if (failure != null || acknowledgement == null
                                    || !acknowledgement.published() || !grantLifecycleOpenLocked()) {
                                requested.future.complete(Optional.empty());
                                grantInFlight.remove(checkpoint.checkpointId(), requested);
                                return;
                            }
                            try {
                                grantBeforeRegistrationProbe.run();
                                if (!grantLifecycleOpenLocked()) {
                                    requested.future.complete(Optional.empty());
                                    return;
                                }
                                GrantPublication existing = publications.get(checkpoint.checkpointId());
                                if (existing == null) {
                                    GrantPublication publication = newPublicationLocked(
                                            acknowledgement.publishedTicket(), checkpoint,
                                            checkedReceipts, checkedFingerprints, nextRecovery);
                                    existing = publications.putIfAbsent(
                                            checkpoint.checkpointId(), publication);
                                    if (existing == null) existing = publication;
                                }
                                requested.future.complete(Optional.of(existing.grant()));
                            } catch (RuntimeException invalidPublication) {
                                requested.future.complete(Optional.empty());
                            } finally {
                                grantInFlight.remove(checkpoint.checkpointId(), requested);
                            }
                        }
                    });
        } catch (RuntimeException failure) {
            synchronized (grantLifecycle) {
                requested.future.complete(Optional.empty());
                grantInFlight.remove(checkpoint.checkpointId(), requested);
            }
        }
        return requested.future;
    }

    private GrantPublication publicationFromCurrentLocked(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        ChainTicket current = ownedTicket.get();
        if (current == null) current = store.get(operationId).orElse(null);
        if (!isPublished(current, checkpoint, receipts, frozenIdentityFingerprints, nextRecovery)) {
            return null;
        }
        return newPublicationLocked(current, checkpoint, receipts, frozenIdentityFingerprints,
                nextRecovery);
    }

    private static boolean checkpointIdentityDrift(
            ChainTicket current,
            RecoveryCheckpoint candidate
    ) {
        return current != null && current.checkpoint().current() != null
                && current.checkpoint().current().checkpointId().equals(candidate.checkpointId())
                && !current.checkpoint().current().equals(candidate);
    }

    private GrantPublication newPublicationLocked(
            ChainTicket published,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        return new GrantPublication(checkpoint, receipts, frozenIdentityFingerprints,
                nextRecovery, published, issueGrantLocked(published, checkpoint));
    }

    private static boolean isPublished(
            ChainTicket current,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        return current != null && current.state().isMutating()
                && current.checkpoint().current() != null
                && current.checkpoint().current().equals(checkpoint)
                && current.recovery().equals(nextRecovery)
                && current.checkpoint().receiptLedger().containsAll(receipts)
                && current.checkpoint().frozenIdentityFingerprints()
                .containsAll(frozenIdentityFingerprints);
    }

    /** Server-shutdown/restart hook: revoke all live grants and abandon pending local issuance. */
    public void revokeIssuedGrants() {
        List<CompletableFuture<Optional<CASGrant>>> pending;
        synchronized (grantLifecycle) {
            if (!closed.get()) {
                closed.set(true);
                grantEpoch++;
            }
            grantRegistry.revokeAll();
            publications.clear();
            consumedPublications.clear();
            pending = grantInFlight.values().stream().map(attempt -> attempt.future).toList();
            grantInFlight.clear();
        }
        pending.forEach(future -> future.complete(Optional.empty()));
    }

    /** Consumes one terminally settled grant; a consumed grant cannot be rebound or replayed. */
    public boolean consumeGrant(CASGrant grant) {
        synchronized (grantLifecycle) {
            if (grant == null || !grantRegistry.consume(grant, this)) return false;
            publications.remove(grant.checkpointId());
            consumedPublications.put(grant.checkpointId(), Boolean.TRUE);
            return true;
        }
    }

    public void close() { revokeIssuedGrants(); }

    /** Internal executable-fixture hook; production callers cannot install publication callbacks. */
    void installGrantPublicationProbesForTest(Runnable beforeRegistration, Runnable afterRegistration) {
        synchronized (grantLifecycle) {
            grantBeforeRegistrationProbe = Objects.requireNonNull(
                    beforeRegistration, "grant pre-registration probe");
            grantAfterRegistrationProbe = Objects.requireNonNull(
                    afterRegistration, "grant post-registration probe");
        }
    }

    private CompletionStage<SchematicBuildCheckpointFence.Acknowledgement> acknowledgeOwnedAsync(
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        ChainTicket expected = ownedTicket.get();
        if (expected == null) {
            return CompletableFuture.completedFuture(
                    SchematicBuildCheckpointFence.Acknowledgement.rejected(
                            "schematic_checkpoint_expected_missing"));
        }
        return acknowledgeAsync(expected, checkpoint, receipts, frozenIdentityFingerprints,
                nextRecovery).thenApply(acknowledgement -> {
            if (acknowledgement.published()) {
                ownedTicket.compareAndSet(expected, acknowledgement.publishedTicket());
                return acknowledgement;
            }
            if (!isReconciliationReason(acknowledgement.reasonToken())) return acknowledgement;
            // A failed future can hide a committed CAS.  Re-read the in-memory durable root and
            // admit only when the exact checkpoint, evidence, and recovery budget are present.
            ChainTicket latest = store.get(operationId).orElse(null);
            if (latest != null && latest.state().isMutating()
                    && latest.checkpoint().current() != null
                    && latest.checkpoint().current().equals(checkpoint)
                    && latest.recovery().equals(nextRecovery)
                    && latest.checkpoint().receiptLedger().containsAll(receipts)
                    && latest.checkpoint().frozenIdentityFingerprints()
                    .containsAll(frozenIdentityFingerprints)) {
                ownedTicket.set(latest);
                return SchematicBuildCheckpointFence.Acknowledgement.published(latest);
            }
            if (latest != null && latest.operationId().equals(operationId)
                    && latest.identity().executionId().equals(executionId)) {
                ownedTicket.set(latest);
            }
            return acknowledgement;
        });
    }

    private boolean grantLifecycleOpenLocked() {
        return serverGeneration != null && !closed.get();
    }

    private boolean acceptsGrant(CASGrant grant, long epoch) {
        synchronized (grantLifecycle) {
            GrantIdentity issued = grantRegistry.identity(grant);
            return grantLifecycleOpenLocked()
                    && grant.registry == grantRegistry
                    && issued != null
                    && issued.issuer == this
                    && issued.epoch == epoch
                    && grantEpoch == epoch;
        }
    }

    private CASGrant issueGrantLocked(ChainTicket published, RecoveryCheckpoint checkpoint) {
        Objects.requireNonNull(published, "published ticket");
        Objects.requireNonNull(checkpoint, "published checkpoint");
        if (!grantLifecycleOpenLocked()) {
            throw new IllegalStateException("CAS grant authority closed");
        }
        if (!operationId.equals(published.operationId())
                || !executionId.equals(published.identity().executionId())
                || published.checkpoint().current() == null
                || !published.checkpoint().current().equals(checkpoint)) {
            throw new IllegalArgumentException("CAS grant publication identity drift");
        }
        if (serverGeneration == null) {
            throw new IllegalStateException("CAS grant server generation unavailable");
        }
        long issuingEpoch = grantEpoch;
        CASGrant grant = CASGrant.issued(this, published, checkpoint, issuingEpoch);
        grantAfterRegistrationProbe.run();
        if (!grantLifecycleOpenLocked() || grantEpoch != issuingEpoch) {
            grantRegistry.consume(grant, this);
            throw new IllegalStateException("CAS grant lifecycle changed during issuance");
        }
        return grant;
    }

    private static boolean isReconciliationReason(String reasonToken) {
        return switch (reasonToken) {
            case "durability_ambiguous", "ticket_write_failed", "ticket_write_timeout",
                    "write_failed", "write_timeout", "write_barrier_busy", "write_queue_full",
                    "stale_state", "stale_revision", "stale_nonce", "ticket_not_found" -> true;
            default -> false;
        };
    }

    private <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>>
            afterAcknowledgedOwnedAsync(
                    RecoveryCheckpoint checkpoint,
                    List<ResourceReceipt> receipts,
                    List<String> frozenIdentityFingerprints,
                    ChainTicket.RecoveryGroup nextRecovery,
                    Supplier<CompletionStage<T>> nextEffect
            ) {
        return acknowledgeOwnedAsync(checkpoint, receipts, frozenIdentityFingerprints, nextRecovery)
                .thenCompose(acknowledgement -> {
                    if (!acknowledgement.published()) {
                        return CompletableFuture.completedFuture(
                                SchematicBuildCheckpointFence.EffectResult.rejected(
                                        acknowledgement.reasonToken()));
                    }
                    try {
                        CompletionStage<T> effect = Objects.requireNonNull(
                                nextEffect.get(), "next effect");
                        return effect.handle((value, failure) -> failure == null
                                ? SchematicBuildCheckpointFence.EffectResult.applied(value)
                                : SchematicBuildCheckpointFence.EffectResult.failed(
                                        "schematic_effect_failed"));
                    } catch (RuntimeException failure) {
                        return CompletableFuture.completedFuture(
                                SchematicBuildCheckpointFence.EffectResult.failed(
                                        "schematic_effect_failed"));
                    }
                });
    }

    private CompletionStage<SchematicBuildCheckpointFence.TerminalAdmission>
            admitTerminalOwnedAsync(
                    RecoveryCheckpoint checkpoint,
                    List<ResourceReceipt> receipts,
                    List<String> frozenIdentityFingerprints,
                    ChainTicket.RecoveryGroup nextRecovery
            ) {
        return acknowledgeOwnedAsync(checkpoint, receipts, frozenIdentityFingerprints, nextRecovery)
                .thenApply(SchematicBuildCheckpointFence.TerminalAdmission::fromAcknowledgement);
    }

    private <T> CompletionStage<SchematicBuildCheckpointFence.EffectResult<T>>
            afterDurableOwnedAsync(
                    RecoveryCheckpoint checkpoint,
                    List<ResourceReceipt> receipts,
                    List<String> frozenIdentityFingerprints,
                    ChainTicket.RecoveryGroup nextRecovery,
                    Supplier<CompletionStage<T>> terminalContinuation
            ) {
        Objects.requireNonNull(terminalContinuation, "terminal continuation");
        return admitTerminalOwnedAsync(checkpoint, receipts, frozenIdentityFingerprints, nextRecovery)
                .thenCompose(admission -> {
                    if (!admission.admitted()) {
                        return CompletableFuture.completedFuture(
                                SchematicBuildCheckpointFence.EffectResult.rejected(
                                        admission.reasonToken()));
                    }
                    try {
                        CompletionStage<T> continuation = Objects.requireNonNull(
                                terminalContinuation.get(), "terminal continuation");
                        return continuation.handle((value, failure) -> failure == null
                                ? SchematicBuildCheckpointFence.EffectResult.applied(value)
                                : SchematicBuildCheckpointFence.EffectResult.failed(
                                        "schematic_terminal_failed"));
                    } catch (RuntimeException failure) {
                        return CompletableFuture.completedFuture(
                                SchematicBuildCheckpointFence.EffectResult.failed(
                                        "schematic_terminal_failed"));
                    }
                });
    }

    private void validateExpected(ChainTicket expected) {
        Objects.requireNonNull(expected, "expected ticket");
        if (!operationId.equals(expected.operationId())
                || !executionId.equals(expected.identity().executionId())) {
            throw new IllegalArgumentException("checkpoint authority ticket identity drift");
        }
    }
}
