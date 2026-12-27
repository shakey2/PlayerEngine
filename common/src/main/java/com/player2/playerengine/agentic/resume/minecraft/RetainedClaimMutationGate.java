package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.OperationMutationGate;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Keeps claim writes gated after the gameplay runtime has been torn down.
 *
 * <p>While a live runtime exists its gate is returned so every claim write still closes gameplay
 * mutation before disk I/O.  Terminal maintenance falls back to a separate, permanently detached
 * gate with the same operation identity; opening that gate can never reopen a physical task.
 */
final class RetainedClaimMutationGate {
    private final UUID operationId;
    private final Supplier<OperationMutationGate> liveGate;
    private final OperationMutationGate detachedTerminalGate;

    RetainedClaimMutationGate(UUID operationId, Supplier<OperationMutationGate> liveGate) {
        this.operationId = Objects.requireNonNull(operationId, "operationId");
        this.liveGate = Objects.requireNonNull(liveGate, "liveGate");
        this.detachedTerminalGate = new OperationMutationGate(operationId);
    }

    OperationMutationGate current() {
        OperationMutationGate live = liveGate.get();
        if (live != null) {
            if (!operationId.equals(live.operationId())) {
                throw new IllegalStateException("claim mutation gate operation mismatch");
            }
            return live;
        }
        detachedTerminalGate.close();
        return detachedTerminalGate;
    }

    boolean usingDetachedTerminalGate() {
        return current() == detachedTerminalGate;
    }
}
