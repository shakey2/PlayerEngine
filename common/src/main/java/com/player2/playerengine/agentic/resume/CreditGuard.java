package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Lease/live-owner/attempt/deadline gate evaluated immediately before each physical credit. */
@FunctionalInterface
public interface CreditGuard {

    Decision validate(Request request);

    record Request(
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID outputEffectId,
            CustodyIdentity sourceCustody,
            CustodyIdentity targetCustody
    ) {
        public Request {
            operationId = RecoveryIds.require(operationId, "operationId");
            executionId = RecoveryIds.require(executionId, "executionId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            outputEffectId = RecoveryIds.require(outputEffectId, "outputEffectId");
            Objects.requireNonNull(sourceCustody, "sourceCustody");
            Objects.requireNonNull(targetCustody, "targetCustody");
        }
    }

    record Decision(Status status, String reasonToken) {
        public Decision {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "credit guard reason");
        }

        public static Decision authorized() {
            return new Decision(Status.AUTHORIZED, "authorized");
        }
    }

    enum Status {
        AUTHORIZED,
        STALE_LEASE,
        WRONG_LIVE_OWNER,
        WRONG_ATTEMPT,
        DEADLINE_EXPIRED,
        CUSTODY_MISMATCH,
        MUTATION_GATE_CLOSED
    }
}
