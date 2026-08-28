package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.RecoverySchema;
import java.util.Objects;
import java.util.UUID;

/** Bounded synchronous result for direct schematic admission; later terminal delivery is separate. */
public record SchematicBuildAdmissionResult(
        Status status,
        UUID operationId,
        String reasonToken
) {
    public SchematicBuildAdmissionResult {
        Objects.requireNonNull(status, "admission status");
        operationId = Objects.requireNonNull(operationId, "admission operationId");
        reasonToken = RecoverySchema.requireToken(reasonToken, "admission reason");
    }

    public static SchematicBuildAdmissionResult accepted(UUID operationId) {
        return new SchematicBuildAdmissionResult(Status.ACCEPTED, operationId, "admitted");
    }

    public static SchematicBuildAdmissionResult rejected(UUID operationId, String reasonToken) {
        return new SchematicBuildAdmissionResult(Status.REJECTED, operationId, reasonToken);
    }

    public boolean accepted() { return status == Status.ACCEPTED; }

    public enum Status { ACCEPTED, REJECTED }
}
