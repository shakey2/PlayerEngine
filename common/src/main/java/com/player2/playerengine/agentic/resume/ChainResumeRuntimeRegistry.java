package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Same-process runtime objects for one durable operation; durable ticket fields remain authoritative. */
public final class ChainResumeRuntimeRegistry {
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();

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
            root = null;
            liveOwner = null;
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
