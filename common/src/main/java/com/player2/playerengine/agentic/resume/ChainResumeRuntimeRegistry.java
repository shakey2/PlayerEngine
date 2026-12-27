package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Same-process runtime objects for one durable operation; durable ticket fields remain authoritative. */
public final class ChainResumeRuntimeRegistry {
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();

    public enum ActiveTickJournalState { UNJOURNALED, JOURNALED_PENDING_OPEN }

    /** Exact same-process ownership for physical ticks awaiting their durable budget journal. */
    public record ActiveTickJournal(
            long consumed,
            long consumedEpochMs,
            UUID executionId,
            UUID attemptId,
            OperationGatedTask root,
            ActiveTickJournalState state
    ) {
        public ActiveTickJournal {
            if (consumed <= 0L) throw new IllegalArgumentException("active tick journal must be positive");
            if (consumedEpochMs < 0L) throw new IllegalArgumentException("active tick journal time is negative");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(state, "state");
        }

        ActiveTickJournal journaled() {
            if (state != ActiveTickJournalState.UNJOURNALED) {
                throw new IllegalStateException("active tick journal was already durable");
            }
            return new ActiveTickJournal(consumed, consumedEpochMs, executionId, attemptId, root,
                    ActiveTickJournalState.JOURNALED_PENDING_OPEN);
        }
    }

    /** First terminal intent and its optional physical boundary, retained until durable cleanup. */
    public record TerminalSettlement(
            ChainTicketState target,
            String reasonToken,
            long completedEpochMs,
            ChainResumeRuntimePort.TickResult tick,
            boolean boundaryJournaled
    ) {
        public TerminalSettlement {
            Objects.requireNonNull(target, "target");
            if (!target.isTerminal() || target == ChainTicketState.QUARANTINED
                    || target == ChainTicketState.ORPHANED) {
                throw new IllegalArgumentException("invalid terminal target");
            }
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if (completedEpochMs < 0L) throw new IllegalArgumentException("negative terminal time");
            if (tick != null && !tick.status().isTerminal()) {
                throw new IllegalArgumentException("terminal settlement requires a terminal tick");
            }
        }

        TerminalSettlement journaled() {
            if (tick != null && tick.boundary() == null) {
                throw new IllegalStateException("terminal boundary has not been captured");
            }
            return new TerminalSettlement(target, reasonToken, completedEpochMs, tick, true);
        }
    }

    public boolean register(Entry entry) {
        Objects.requireNonNull(entry, "entry");
        return entries.putIfAbsent(entry.operationId(), entry) == null;
    }

    public Optional<Entry> get(UUID operationId) {
        return Optional.ofNullable(entries.get(Objects.requireNonNull(operationId, "operationId")));
    }

    public boolean remove(UUID operationId, Entry expected) {
        Objects.requireNonNull(expected, "expected");
        return entries.remove(Objects.requireNonNull(operationId, "operationId"), expected);
    }

    public int size() {
        return entries.size();
    }

    public static final class Entry {
        private final UUID operationId;
        private final UUID executionId;
        private final OperationMutationGate gate;
        private final AtomicBoolean transitionActive = new AtomicBoolean();

        private OperationGatedTask root;
        private OperationExecutionRegistry.LiveOwner liveOwner;
        private ChainResumeRuntimePort.ReactionHandle reaction;
        private ActiveTickJournal pendingActiveTickJournal;
        private TerminalSettlement pendingTerminalSettlement;
        private int missedTerminalCaptures;

        public Entry(UUID operationId, UUID executionId, OperationMutationGate gate) {
            this.operationId = Objects.requireNonNull(operationId, "operationId");
            this.executionId = Objects.requireNonNull(executionId, "executionId");
            this.gate = Objects.requireNonNull(gate, "gate");
            if (!operationId.equals(gate.operationId())) {
                throw new IllegalArgumentException("runtime entry/gate operation mismatch");
            }
        }

        public boolean tryBeginTransition() {
            return transitionActive.compareAndSet(false, true);
        }

        public void endTransition() {
            if (!transitionActive.compareAndSet(true, false)) {
                throw new IllegalStateException("runtime transition was not active");
            }
        }

        public synchronized void installRoot(
                OperationGatedTask nextRoot,
                OperationExecutionRegistry.LiveOwner nextOwner
        ) {
            Objects.requireNonNull(nextRoot, "nextRoot");
            Objects.requireNonNull(nextOwner, "nextOwner");
            if (!operationId.equals(nextRoot.operationId()) || !executionId.equals(nextRoot.executionId())
                    || !operationId.equals(nextOwner.operationId())
                    || !executionId.equals(nextOwner.executionId())) {
                throw new IllegalArgumentException("runtime root identity mismatch");
            }
            root = nextRoot;
            liveOwner = nextOwner;
        }

        public synchronized void clearLiveRoot(OperationGatedTask expectedRoot) {
            if (root != expectedRoot) throw new IllegalStateException("stale runtime root clear");
            if (pendingActiveTickJournal != null || pendingTerminalSettlement != null) {
                throw new IllegalStateException("live root still owns pending settlement");
            }
            root = null;
            liveOwner = null;
        }

        /** Terminal cleanup may discard only after the terminal ticket is already durable. */
        public synchronized void clearLiveRootAfterTerminal(OperationGatedTask expectedRoot) {
            if (root != expectedRoot) throw new IllegalStateException("stale terminal root clear");
            root = null;
            liveOwner = null;
            pendingActiveTickJournal = null;
        }

        public synchronized ActiveTickJournal retainActiveTickJournal(
                long consumed,
                long consumedEpochMs,
                OperationGatedTask expectedRoot,
                OperationExecutionRegistry.LiveOwner expectedOwner
        ) {
            if (root != expectedRoot || liveOwner != expectedOwner) {
                throw new IllegalStateException("active tick journal root ownership changed");
            }
            if (pendingActiveTickJournal != null) {
                throw new IllegalStateException("active tick journal already pending");
            }
            pendingActiveTickJournal = new ActiveTickJournal(consumed, consumedEpochMs, executionId,
                    expectedOwner.attemptId(), expectedRoot, ActiveTickJournalState.UNJOURNALED);
            return pendingActiveTickJournal;
        }

        public synchronized ActiveTickJournal pendingActiveTickJournal() {
            return pendingActiveTickJournal;
        }

        public synchronized ActiveTickJournal markActiveTickJournalDurable(ActiveTickJournal expected) {
            if (pendingActiveTickJournal != expected
                    || expected.state() != ActiveTickJournalState.UNJOURNALED) {
                throw new IllegalStateException("stale active tick journal commit");
            }
            pendingActiveTickJournal = expected.journaled();
            return pendingActiveTickJournal;
        }

        public synchronized void clearActiveTickJournal(ActiveTickJournal expected) {
            if (pendingActiveTickJournal != expected) {
                throw new IllegalStateException("stale active tick journal clear");
            }
            pendingActiveTickJournal = null;
        }

        public synchronized TerminalSettlement retainTerminalSettlement(
                ChainTicketState target, String reasonToken, long completedEpochMs,
                ChainResumeRuntimePort.TickResult tick
        ) {
            if (pendingTerminalSettlement == null) {
                if (tick != null && !operationId.equals(tick.operationId())) {
                    throw new IllegalArgumentException("terminal settlement operation mismatch");
                }
                pendingTerminalSettlement = new TerminalSettlement(
                        target, reasonToken, completedEpochMs, tick, tick == null);
            }
            return pendingTerminalSettlement;
        }

        public synchronized TerminalSettlement pendingTerminalSettlement() {
            return pendingTerminalSettlement;
        }

        public synchronized TerminalSettlement retainTerminalBoundary(
                TerminalSettlement expected, ChainResumeRuntimePort.TickResult captured) {
            ChainResumeRuntimePort.TickResult original = expected.tick();
            if (pendingTerminalSettlement != expected || expected.boundaryJournaled()
                    || original == null || original.boundary() != null || captured == null
                    || captured.boundary() == null
                    || original.status() != captured.status()
                    || !original.operationId().equals(captured.operationId())
                    || !original.stepId().equals(captured.stepId())
                    || !original.attemptId().equals(captured.attemptId())
                    || original.activeTicksConsumed() != captured.activeTicksConsumed()
                    || !original.reasonToken().equals(captured.reasonToken())
                    || !Objects.equals(original.terminalTruth(), captured.terminalTruth())) {
                throw new IllegalArgumentException("terminal capture changed the retained outcome");
            }
            pendingTerminalSettlement = new TerminalSettlement(expected.target(), expected.reasonToken(),
                    expected.completedEpochMs(), captured, false);
            return pendingTerminalSettlement;
        }

        synchronized int countMissedTerminalCapture() {
            return ++missedTerminalCaptures;
        }

        /** Ends the operation without the evidence of its last step. A success that can't be shown ends as a failure. */
        synchronized TerminalSettlement endWithoutTerminalBoundary(TerminalSettlement expected, String unprovenReason) {
            if (pendingTerminalSettlement != expected || expected.boundaryJournaled()
                    || expected.tick() == null || expected.tick().boundary() != null) {
                throw new IllegalStateException("terminal boundary is not missing");
            }
            boolean unproven = expected.target() == ChainTicketState.SUCCEEDED;
            pendingTerminalSettlement = new TerminalSettlement(
                    unproven ? ChainTicketState.FAILED : expected.target(),
                    unproven ? unprovenReason : expected.reasonToken(), expected.completedEpochMs(), null, true);
            return pendingTerminalSettlement;
        }

        public synchronized TerminalSettlement markTerminalBoundaryDurable(TerminalSettlement expected) {
            if (pendingTerminalSettlement != expected || expected.boundaryJournaled()) {
                throw new IllegalStateException("stale terminal boundary commit");
            }
            pendingTerminalSettlement = expected.journaled();
            return pendingTerminalSettlement;
        }

        public synchronized void setReaction(ChainResumeRuntimePort.ReactionHandle nextReaction) {
            Objects.requireNonNull(nextReaction, "nextReaction");
            if (!operationId.equals(nextReaction.operationId())) {
                throw new IllegalArgumentException("reaction operation mismatch");
            }
            reaction = nextReaction;
        }

        public synchronized ChainResumeRuntimePort.ReactionHandle takeReaction() {
            ChainResumeRuntimePort.ReactionHandle current = reaction;
            reaction = null;
            return current;
        }

        public synchronized OperationGatedTask root() { return root; }
        public synchronized OperationExecutionRegistry.LiveOwner liveOwner() { return liveOwner; }
        public synchronized ChainResumeRuntimePort.ReactionHandle reaction() { return reaction; }
        public UUID operationId() { return operationId; }
        public UUID executionId() { return executionId; }
        public OperationMutationGate gate() { return gate; }
    }
}
