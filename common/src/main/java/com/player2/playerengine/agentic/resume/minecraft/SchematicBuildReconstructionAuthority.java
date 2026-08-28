package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoveryIds;
import com.player2.playerengine.agentic.resume.RecoverySchema;
import com.player2.playerengine.agentic.resume.RecoveryCheckpoint;
import com.player2.playerengine.agentic.resume.SchematicBuildRecoveryContract;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-start authority for reconstructing bounded site/action data from frozen catalog identity.
 *
 * <p>Durable tickets intentionally carry hashes and catalog generation, not an unbounded payload
 * or a path.  A registered authority resolves those frozen identifiers after restart and returns
 * only bounded positions for the task factory.  A missing, stale, or drifting authority is a
 * recovery rejection; it never causes a guessed site or a second lineage.
 */
@FunctionalInterface
public interface SchematicBuildReconstructionAuthority {

    ReconstructionResult reconstruct(ReconstructionRequest request);

    record ReconstructionRequest(
            UUID operationId,
            SchematicBuildRecoveryContract.FrozenSpec frozenSpec,
            StepRecoveryContract contract,
            RecoveryCheckpoint checkpoint,
            boolean retainedReattach
    ) {
        public ReconstructionRequest {
            operationId = RecoveryIds.require(operationId, "reconstruction operationId");
            Objects.requireNonNull(frozenSpec, "reconstruction frozen spec");
            Objects.requireNonNull(contract, "reconstruction contract");
            Objects.requireNonNull(checkpoint, "reconstruction checkpoint");
            if (!frozenSpec.matches(contract)
                    || !contract.stepId().equals(checkpoint.activeStepId())
                    || !SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID.equals(
                    checkpoint.checkpointCodecId())
                    || checkpoint.checkpointCodecVersion()
                    != SchematicBuildRecoveryContract.CODEC_VERSION) {
                throw new IllegalArgumentException("schematic reconstruction identity drift");
            }
        }
    }

    record ReconstructionResult(
            Status status,
            ReconstructionSeed seed,
            String reasonToken
    ) {
        public ReconstructionResult {
            Objects.requireNonNull(status, "reconstruction status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reconstruction reason");
            if ((status == Status.READY) != (seed != null)) {
                throw new IllegalArgumentException("reconstruction result/seed mismatch");
            }
        }

        public static ReconstructionResult ready(ReconstructionSeed seed) {
            return new ReconstructionResult(Status.READY,
                    Objects.requireNonNull(seed, "reconstruction seed"), "reconstructed");
        }

        public static ReconstructionResult rejected(String reasonToken) {
            return new ReconstructionResult(Status.REJECTED, null, reasonToken);
        }

        public boolean ready() { return status == Status.READY; }
    }

    enum Status { READY, REJECTED }

    /** Bounded, path-free site projection consumed by a task factory. */
    record ReconstructionSeed(
            String authorityId,
            String catalogGeneration,
            String payloadHash,
            String semanticHash,
            String orientedHash,
            List<Position> actionPositions,
            List<Position> scaffoldPositions
    ) {
        public ReconstructionSeed {
            authorityId = RecoverySchema.requireNamespacedId(
                    authorityId, "reconstruction authority id");
            catalogGeneration = RecoverySchema.requireToken(
                    catalogGeneration, "reconstruction catalog generation");
            payloadHash = RecoverySchema.requireSha256(payloadHash, "reconstruction payload hash");
            semanticHash = RecoverySchema.requireSha256(semanticHash, "reconstruction semantic hash");
            orientedHash = RecoverySchema.requireSha256(orientedHash, "reconstruction oriented hash");
            actionPositions = bounded(actionPositions, "action positions");
            scaffoldPositions = bounded(scaffoldPositions, "scaffold positions");
            long total = (long) actionPositions.size() + scaffoldPositions.size();
            if (total > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException("reconstruction positions exceed bound");
            }
        }

        public void validateFor(SchematicBuildRecoveryContract.FrozenSpec frozen) {
            Objects.requireNonNull(frozen, "reconstruction frozen spec");
            if (!catalogGeneration.equals(frozen.catalogGeneration())
                    || !payloadHash.equals(frozen.payloadHash())
                    || !semanticHash.equals(frozen.semanticHash())
                    || !orientedHash.equals(frozen.orientedHash())) {
                throw new IllegalArgumentException("reconstruction catalog/hash drift");
            }
            actionPositions.forEach(position -> position.validateDimension(frozen.dimensionId()));
            scaffoldPositions.forEach(position -> position.validateDimension(frozen.dimensionId()));
        }

        private static List<Position> bounded(List<Position> values, String field) {
            Objects.requireNonNull(values, field);
            if (values.size() > RecoverySchema.MAX_WORLD_MUTATIONS_PER_ACTION) {
                throw new IllegalArgumentException(field + " exceed bound");
            }
            List<Position> copy = List.copyOf(values);
            copy.forEach(value -> Objects.requireNonNull(value, field + " entry"));
            return copy;
        }
    }

    /** One serialized block position; no payload path or raw catalog text is permitted. */
    record Position(String dimensionId, int x, int y, int z) {
        public Position {
            dimensionId = RecoverySchema.requireNamespacedId(dimensionId, "position dimension");
        }

        private void validateDimension(String expectedDimension) {
            if (!dimensionId.equals(expectedDimension)) {
                throw new IllegalArgumentException("reconstruction position dimension drift");
            }
        }
    }
}
