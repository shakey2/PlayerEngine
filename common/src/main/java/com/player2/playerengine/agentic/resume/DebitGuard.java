package com.player2.playerengine.agentic.resume;

import java.util.Objects;
import java.util.UUID;

/** Lease/live-owner/attempt/deadline gate evaluated immediately before each physical debit. */
@FunctionalInterface
public interface DebitGuard {

    Decision validate(Request request);

    record Request(
            UUID operationId,
            String stepId,
            UUID attemptId,
            UUID claimId,
            CustodyIdentity custody
    ) {
        public Request {
            operationId = RecoveryIds.require(operationId, "operationId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            attemptId = RecoveryIds.require(attemptId, "attemptId");
            claimId = RecoveryIds.require(claimId, "claimId");
            Objects.requireNonNull(custody, "custody");
        }
    }

    record Decision(Status status, String reasonToken) {
        public Decision {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "debit guard reason");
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
