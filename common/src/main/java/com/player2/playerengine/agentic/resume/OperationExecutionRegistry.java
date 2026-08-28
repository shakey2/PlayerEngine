package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Same-process registry proving that at most one operation root owns mutation authority. */
public final class OperationExecutionRegistry {
    private final ConcurrentHashMap<UUID, LiveOwner> owners = new ConcurrentHashMap<>();
    private final RecoveryFaultInjector faults;

    public OperationExecutionRegistry(RecoveryFaultInjector faults) {
        this.faults = Objects.requireNonNull(faults, "faults");
    }

    public AcquireResult acquire(UUID operationId, UUID executionId, UUID attemptId) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(attemptId, "attemptId");
        UUID token = UUID.randomUUID();
        LiveOwner candidate = new LiveOwner(operationId, executionId, attemptId, token);
        try {
            faults.at(RecoveryFaultInjector.Hook.BEFORE_LIVE_OWNER_ACQUIRE, attemptId);
            if (owners.putIfAbsent(operationId, candidate) != null) return AcquireResult.alreadyOwned(operationId);
            faults.at(RecoveryFaultInjector.Hook.AFTER_LIVE_OWNER_ACQUIRE, attemptId);
            return AcquireResult.acquired(candidate);
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            owners.remove(operationId, candidate);
            return AcquireResult.faulted(operationId);
        }
    }

    public ReleaseResult release(UUID operationId, UUID ownerToken, UUID attemptId) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(ownerToken, "ownerToken");
        Objects.requireNonNull(attemptId, "attemptId");
        LiveOwner current = owners.get(operationId);
        if (current == null) return ReleaseResult.NOT_FOUND;
        if (!current.ownerToken().equals(ownerToken) || !current.attemptId().equals(attemptId)) {
            return ReleaseResult.STALE_TOKEN;
        }
        try {
            faults.at(RecoveryFaultInjector.Hook.BEFORE_LIVE_OWNER_RELEASE, attemptId);
            if (!owners.remove(operationId, current)) return ReleaseResult.STALE_TOKEN;
            faults.at(RecoveryFaultInjector.Hook.AFTER_LIVE_OWNER_RELEASE, attemptId);
            return ReleaseResult.RELEASED;
        } catch (RecoveryFaultInjector.InjectedFault fault) {
            owners.putIfAbsent(operationId, current);
            return ReleaseResult.FAULTED;
        }
    }

    public boolean hasOwner(UUID operationId) {
        return owners.containsKey(operationId);
    }

    public Optional<LiveOwner> owner(UUID operationId) {
        return Optional.ofNullable(owners.get(operationId));
    }

    public record LiveOwner(UUID operationId, UUID executionId, UUID attemptId, UUID ownerToken) {
        public LiveOwner {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(ownerToken, "ownerToken");
        }
    }

    public record AcquireResult(AcquireStatus status, UUID operationId, LiveOwner owner) {
        private static AcquireResult acquired(LiveOwner owner) {
            return new AcquireResult(AcquireStatus.ACQUIRED, owner.operationId(), owner);
        }
        private static AcquireResult alreadyOwned(UUID operationId) {
            return new AcquireResult(AcquireStatus.ALREADY_OWNED, operationId, null);
        }
        private static AcquireResult faulted(UUID operationId) {
            return new AcquireResult(AcquireStatus.FAULTED, operationId, null);
        }
    }

    public enum AcquireStatus { ACQUIRED, ALREADY_OWNED, FAULTED }
    public enum ReleaseResult { RELEASED, NOT_FOUND, STALE_TOKEN, FAULTED }
}
