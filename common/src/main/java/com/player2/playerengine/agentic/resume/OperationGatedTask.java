package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Live root shell that cannot delegate a task tick until its exact durable ownership tuple opens. */
public final class OperationGatedTask {
    private final UUID operationId;
    private final UUID executionId;
    private final OperationMutationGate gate;
    private final ChainResumeRuntimePort port;

    private ChainResumeRuntimePort.PreparedTask current;
    private OperationMutationGate.OpenPermit permit;
    private boolean detached;

    public OperationGatedTask(
            UUID operationId,
            UUID executionId,
            OperationMutationGate gate,
            ChainResumeRuntimePort port
    ) {
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.executionId = Objects.requireNonNull(executionId, "executionId");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.port = Objects.requireNonNull(port, "port");
        if (!operationId.equals(gate.operationId())) throw new IllegalArgumentException("gate operation mismatch");
    }

    public synchronized boolean installPrepared(ChainResumeRuntimePort.PreparedTask prepared) {
        Objects.requireNonNull(prepared, "prepared");
        if (detached || !gate.isClosed() || !operationId.equals(prepared.operationId())
                || !executionId.equals(prepared.executionId())) {
            return false;
        }
        current = prepared;
        permit = null;
        return true;
    }

    public synchronized boolean open(
            ChainTicket durableTicket,
            OperationExecutionRegistry.LiveOwner liveOwner,
            long nowEpochMs,
            RecoveryFaultInjector faults
    ) {
        return open(durableTicket, liveOwner, nowEpochMs, faults, null);
    }

    /** Rearms only if no later scheduler/lifecycle close superseded the captured write close. */
    public synchronized boolean openIfGateGeneration(
            ChainTicket durableTicket,
            OperationExecutionRegistry.LiveOwner liveOwner,
            long nowEpochMs,
            RecoveryFaultInjector faults,
            long expectedClosedGeneration
    ) {
        return open(durableTicket, liveOwner, nowEpochMs, faults, expectedClosedGeneration);
    }

    private boolean open(
            ChainTicket durableTicket,
            OperationExecutionRegistry.LiveOwner liveOwner,
            long nowEpochMs,
            RecoveryFaultInjector faults,
            Long expectedClosedGeneration
    ) {
        if (detached || current == null || !current.attemptId().equals(liveOwner.attemptId())) return false;
        OperationMutationGate.GateToken token = expectedClosedGeneration == null
                ? gate.close() : gate.closeIfGeneration(expectedClosedGeneration);
        permit = null;
        if (token == null) return false;
        OperationMutationGate.OpenPermit candidate;
        try {
            candidate = OperationMutationGate.OpenPermit.from(
                    durableTicket, liveOwner, nowEpochMs, true);
        } catch (RuntimeException mismatch) {
            return false;
        }
        if (!gate.tryOpen(token, candidate, faults)) return false;
        permit = candidate;
        return true;
    }

    public synchronized ChainResumeRuntimePort.TickResult tick() {
        if (current == null) throw new IllegalStateException("gated root has no prepared task");
        if (detached || permit == null || gate.isClosed()
                || !gate.authorizes(permit.leaseNonce(), permit.liveOwnerToken(), permit.attemptId())) {
            return ChainResumeRuntimePort.TickResult.paused(current);
        }
        ChainResumeRuntimePort.TickResult result;
        try {
            result = Objects.requireNonNull(port.tick(current), "tick result");
        } catch (RuntimeException portFailure) {
            result = new ChainResumeRuntimePort.TickResult(
                     ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED,
                     operationId, current.stepId(), current.attemptId(),
                     syntheticFailureBoundary(current), null, 0L,
                     java.util.List.of(), java.util.List.of(), "runtime_port_fault");
        }
        if (!operationId.equals(result.operationId()) || !current.stepId().equals(result.stepId())
                || !current.attemptId().equals(result.attemptId())) {
            result = new ChainResumeRuntimePort.TickResult(
                     ChainResumeRuntimePort.TickStatus.TERMINAL_FAILED,
                     operationId, current.stepId(), current.attemptId(),
                     syntheticFailureBoundary(current), null, 0L,
                     java.util.List.of(), java.util.List.of(), "runtime_identity_mismatch");
        }
        if (result.status() != ChainResumeRuntimePort.TickStatus.RUNNING
                && result.status() != ChainResumeRuntimePort.TickStatus.PAUSED) {
            closeAndQuiesce();
        }
        return result;
    }

    public synchronized OperationMutationGate.GateToken closeAndQuiesce() {
        return close(() -> port.quiesce(current));
    }

    /** For a save in the middle of a step: closed like any other time, but the step keeps its path and its dig. */
    public synchronized OperationMutationGate.GateToken closeAndHold() {
        return close(() -> port.hold(current, gate::isClosed));
    }

    private OperationMutationGate.GateToken close(Runnable stop) {
        OperationMutationGate.GateToken token = gate.close();
        permit = null;
        if (current != null) {
            try {
                stop.run();
            } catch (RuntimeException ignored) {
                // The closed gate remains the authority; the coordinator persists a controlled failure.
            }
        }
        return token;
    }

    public synchronized void markDetached() {
        closeAndQuiesce();
        detached = true;
    }

    public synchronized ChainResumeRuntimePort.PreparedTask current() {
        return current;
    }

    public synchronized boolean isDetached() {
        return detached;
    }

    /**
     * Read-only scheduler guard used by {@code UserTaskChain}.  The physical Minecraft task is
     * allowed to tick only while the exact durable lease/live-owner/attempt tuple remains open.
     * A write barrier closes the gate synchronously, so the next scheduler tick observes false.
     */
    public synchronized boolean isTaskTickAllowed() {
        return current != null && !detached && permit != null && !gate.isClosed()
                && gate.authorizes(permit.leaseNonce(), permit.liveOwnerToken(), permit.attemptId());
    }

    public OperationMutationGate gate() {
        return gate;
    }

    public UUID operationId() {
        return operationId;
    }

    public UUID executionId() {
        return executionId;
    }

    private static StepBoundaryRecord syntheticFailureBoundary(
            ChainResumeRuntimePort.PreparedTask task
    ) {
        return new StepBoundaryRecord(UUID.randomUUID(), 0L, task.stepId(), task.checkpoint().cursor(),
                StepBoundaryRecord.BoundaryKind.BEFORE_STEP, task.checkpoint(),
                "0000000000000000000000000000000000000000000000000000000000000000");
    }
}
