package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionContext;
import com.player2.playerengine.agentic.AgenticStepSpec;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoveryOverlay;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import com.player2.playerengine.tasks.base.Task;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Exact-root capture and fail-closed reconstruction for one recovery-eligible task kind. */
public interface LiveTaskRecoveryBridge {

    String stepKind();

    CaptureResult capture(Task exactRoot, CaptureRequest request);

    ReconstructionResult reconstructOriginal(ReconstructionRequest request);

    ReconstructionResult reconstructReplay(
            ReconstructionRequest request,
            RecoveryOverlay.ReplayAction action);

    record CaptureRequest(
            UUID operationId,
            UUID executionId,
            StepRecoveryContract contract,
            RecoveryCheckpoint current,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget,
            String causeToken
    ) {
        public CaptureRequest {
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            Objects.requireNonNull(contract, "contract");
            Objects.requireNonNull(current, "current");
            if (hardDeadlineEpochMs <= 0L) {
                throw new IllegalArgumentException("hard deadline must be positive");
            }
            if (remainingActiveTickBudget < 0L
                    || remainingActiveTickBudget > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("remaining active-tick budget out of bounds");
            }
            causeToken = RecoverySchema.requireToken(causeToken, "causeToken");
        }
    }

    record CaptureResult(
            Status status,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            String reasonToken
    ) {
        public CaptureResult {
            Objects.requireNonNull(status, "status");
            receipts = List.copyOf(Objects.requireNonNull(receipts, "receipts"));
            frozenIdentityFingerprints = List.copyOf(Objects.requireNonNull(
                    frozenIdentityFingerprints, "frozenIdentityFingerprints"));
            receipts.forEach(receipt -> Objects.requireNonNull(receipt, "receipt"));
            frozenIdentityFingerprints.forEach(fingerprint ->
                    RecoverySchema.requireSha256(fingerprint, "frozen identity fingerprint"));
            if (status == Status.OK) {
                Objects.requireNonNull(checkpoint, "checkpoint");
                if (reasonToken != null) {
                    throw new IllegalArgumentException("successful capture cannot carry a failure reason");
                }
            } else {
                if (checkpoint != null || !receipts.isEmpty() || !frozenIdentityFingerprints.isEmpty()) {
                    throw new IllegalArgumentException("failed capture cannot carry recovery evidence");
                }
                reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            }
        }

        public static CaptureResult ok(
                RecoveryCheckpoint checkpoint,
                List<ResourceReceipt> receipts,
                List<String> frozenIdentityFingerprints) {
            return new CaptureResult(
                    Status.OK, checkpoint, receipts, frozenIdentityFingerprints, null);
        }

        public static CaptureResult failed(String reasonToken) {
            return new CaptureResult(Status.FAILED, null, List.of(), List.of(), reasonToken);
        }

        public boolean succeeded() { return status == Status.OK; }
    }

    record ReconstructionRequest(
            AgenticStepSpec frozenStep,
            StepRecoveryContract contract,
            RecoveryCheckpoint persistedCheckpoint,
            AgenticExecutionContext context
    ) {
        public ReconstructionRequest {
            Objects.requireNonNull(frozenStep, "frozenStep");
            Objects.requireNonNull(contract, "contract");
            Objects.requireNonNull(persistedCheckpoint, "persistedCheckpoint");
            Objects.requireNonNull(context, "context");
        }
    }

    record ReconstructionResult(Status status, Task task, String reasonToken) {
        public ReconstructionResult {
            Objects.requireNonNull(status, "status");
            if (status == Status.OK) {
                Objects.requireNonNull(task, "task");
                if (reasonToken != null) {
                    throw new IllegalArgumentException("successful reconstruction cannot carry a reason");
                }
            } else {
                if (task != null) {
                    throw new IllegalArgumentException("failed reconstruction cannot carry a task");
                }
                reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            }
        }

        public static ReconstructionResult ok(Task task) {
            return new ReconstructionResult(Status.OK, task, null);
        }

        public static ReconstructionResult failed(String reasonToken) {
            return new ReconstructionResult(Status.FAILED, null, reasonToken);
        }

        public boolean succeeded() { return status == Status.OK; }
    }

    enum Status { OK, FAILED }
}
