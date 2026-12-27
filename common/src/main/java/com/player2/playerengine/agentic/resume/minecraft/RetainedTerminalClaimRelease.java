package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.AgenticExecutionMemory;
import java.util.Objects;
import java.util.UUID;

/**
 * Pollable terminal gate shared by the live manager path and its regression test.
 * Durable authority remains attached until the claim-release write is acknowledged.
 */
final class RetainedTerminalClaimRelease {
    private final AgenticExecutionMemory memory;
    private final UUID operationId;
    private boolean rejectionReported;

    RetainedTerminalClaimRelease(AgenticExecutionMemory memory, UUID operationId) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.operationId = Objects.requireNonNull(operationId, "operationId");
    }

    PollResult poll() {
        AgenticExecutionMemory.MaterialCleanupResult cleanup;
        try {
            cleanup = memory.pollMaterialReservationCleanup();
        } catch (IllegalStateException missingAuthority) {
            return rejected("durable_claim_authority_missing");
        }
        return switch (cleanup.status()) {
            case RELEASED -> new PollResult(Status.RELEASED, cleanup.reasonToken(), false);
            case PENDING -> new PollResult(Status.PENDING, cleanup.reasonToken(), false);
            case REJECTED -> rejected(cleanup.reasonToken());
            case NOT_INSTALLED, LEGACY_CLEARED -> rejected("durable_claim_authority_missing");
        };
    }

    private PollResult rejected(String reasonToken) {
        boolean first = !rejectionReported;
        rejectionReported = true;
        return new PollResult(Status.REJECTED, reasonToken, first);
    }

    UUID operationId() {
        return operationId;
    }

    enum Status { PENDING, RELEASED, REJECTED }

    record PollResult(Status status, String reasonToken, boolean firstRejection) {
        PollResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(reasonToken, "reasonToken");
        }
    }
}
