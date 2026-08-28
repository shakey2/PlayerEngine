package com.player2.playerengine.agentic.resume;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** One stable plan boundary and its current typed checkpoint. */
public record StepBoundaryRecord(
        UUID boundaryId,
        long sequence,
        String stepId,
        int stepOrder,
        BoundaryKind kind,
        RecoveryCheckpoint checkpoint,
        String verifiedPostconditionFingerprint
) {
    public StepBoundaryRecord {
        boundaryId = RecoveryIds.require(boundaryId, "boundaryId");
        if (sequence < 0L) throw new IllegalArgumentException("boundary sequence must be non-negative");
        stepId = RecoverySchema.requireStepId(stepId, "stepId");
        if (stepOrder < 0 || stepOrder >= RecoverySchema.MAX_STEPS) {
            throw new IllegalArgumentException("stepOrder out of bounds");
        }
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (!stepId.equals(checkpoint.activeStepId()) || stepOrder != checkpoint.cursor()) {
            throw new IllegalArgumentException("boundary/checkpoint cursor mismatch");
        }
        verifiedPostconditionFingerprint = RecoverySchema.requireSha256(
                verifiedPostconditionFingerprint, "verifiedPostconditionFingerprint");
    }

    public enum BoundaryKind { BEFORE_STEP, AFTER_DEBIT, AFTER_EFFECT, VERIFIED_COMPLETE }

    public static void validateAggregate(List<StepBoundaryRecord> boundaries) {
        Objects.requireNonNull(boundaries, "boundaries");
        if (boundaries.size() > RecoverySchema.MAX_BOUNDARY_RECORDS) {
            throw new IllegalArgumentException("boundary record count out of bounds");
        }
        int encodedBytes = Integer.BYTES;
        for (StepBoundaryRecord boundary : boundaries) {
            Objects.requireNonNull(boundary, "boundary");
            RecoveryCheckpoint checkpoint = boundary.checkpoint();
            int checkpointBytes = CanonicalSemanticHasher.encodedCheckpointSize(
                    checkpoint.checkpointId(), checkpoint.cursor(), checkpoint.activeStepId(), checkpoint.phase(),
                    checkpoint.attemptId(), checkpoint.hardDeadlineEpochMs(),
                    checkpoint.remainingActiveTickBudget(), checkpoint.checkpointCodecId(),
                    checkpoint.checkpointCodecVersion(), checkpoint.state(), checkpoint.settledReceipts());
            encodedBytes = Math.addExact(encodedBytes,
                    16 + Long.BYTES
                            + Integer.BYTES + boundary.stepId().getBytes(StandardCharsets.UTF_8).length
                            + Integer.BYTES
                            + Integer.BYTES + boundary.kind().name().length()
                            + checkpointBytes
                            + Integer.BYTES + boundary.verifiedPostconditionFingerprint().length());
        }
        if (encodedBytes > RecoverySchema.MAX_BOUNDARY_CHECKPOINT_BYTES) {
            throw new IllegalArgumentException("aggregate boundary/checkpoint data out of bounds");
        }
    }
}
