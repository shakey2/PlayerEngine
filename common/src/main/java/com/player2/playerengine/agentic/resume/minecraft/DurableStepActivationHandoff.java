package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ChainResumeRuntimePort;
import com.player2.playerengine.agentic.resume.ChainTicket;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.DurableClaimSnapshotAdapter;
import com.player2.playerengine.agentic.resume.StepBoundaryRecord;
import com.player2.playerengine.agentic.resume.StepRecoveryContract;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Pure-before-ack/live-after-ack bridge used by the production Minecraft continuation path. */
public final class DurableStepActivationHandoff {
    private final ClaimBackedReservationService reservations;
    private final ClaimBackedReservationService.StepActivationCandidate candidate;
    private boolean installed;

    private DurableStepActivationHandoff(
            ClaimBackedReservationService reservations,
            ClaimBackedReservationService.StepActivationCandidate candidate
    ) {
        this.reservations = Objects.requireNonNull(reservations, "reservations");
        this.candidate = Objects.requireNonNull(candidate, "candidate");
    }

    public static DurableStepActivationHandoff prepare(
            ClaimBackedReservationService reservations,
            ChainTicket ticket,
            String justCompletedStepId,
            StepRecoveryContract nextContract,
            UUID nextAttemptId
    ) {
        Objects.requireNonNull(ticket, "ticket");
        Set<String> completed = new HashSet<>();
        ticket.checkpoint().boundaryRecords().stream()
                .filter(record -> record.kind() == StepBoundaryRecord.BoundaryKind.VERIFIED_COMPLETE)
                .map(StepBoundaryRecord::stepId)
                .forEach(completed::add);
        completed.add(Objects.requireNonNull(justCompletedStepId, "justCompletedStepId"));
        return new DurableStepActivationHandoff(reservations,
                reservations.prepareStepActivation(nextContract.stepId(), nextAttemptId,
                        DurableClaimSnapshotAdapter.pendingProductionCapacity(
                                ticket.plan().snapshot(), completed)));
    }

    public ChainTicket.ClaimGroup claimsFor(
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask nextTask
    ) {
        if (!ticket.operationId().equals(candidate.operationId())
                || !nextTask.stepId().equals(candidate.stepId())
                || !nextTask.attemptId().equals(candidate.attemptId())
                || !ticket.claims().desiredClaims().equals(candidate.expectedClaims())) {
            throw new IllegalStateException("step activation candidate mismatch");
        }
        return new ChainTicket.ClaimGroup(candidate.nextClaims(), ticket.claims().effectIntents(),
                ticket.claims().creditIntents(), ticket.claims().lastReconciliation(),
                ticket.claims().reconciliationSummaryToken());
    }

    public void install(ChainTicket ticket, ChainResumeRuntimePort.PreparedTask nextTask) {
        ChainTicket.ClaimGroup claims = claimsForCandidate(ticket, nextTask);
        if (installed) return;
        reservations.installStepActivation(candidate, claims.desiredClaims());
        installed = true;
    }

    public boolean installed() {
        return installed;
    }

    private ChainTicket.ClaimGroup claimsForCandidate(
            ChainTicket ticket,
            ChainResumeRuntimePort.PreparedTask nextTask
    ) {
        if (!ticket.operationId().equals(candidate.operationId())
                || !nextTask.stepId().equals(candidate.stepId())
                || !nextTask.attemptId().equals(candidate.attemptId())
                || !ticket.claims().desiredClaims().equals(candidate.nextClaims())) {
            throw new IllegalStateException("step activation durable acknowledgement mismatch");
        }
        return ticket.claims();
    }
}
