package com.player2.playerengine.agentic.resume;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Narrow server-thread seam for live task construction, UserTaskChain installation, reactions,
 * and fresh world observation. Implementations keep every live Minecraft object behind opaque IDs.
 */
public interface ChainResumeRuntimePort {

    Preparation prepareInitial(ChainTicket ticket);

    Preparation prepareOriginalResume(ChainTicket ticket);

    Preparation prepareRecovery(ChainTicket ticket, RecoveryOverlay.Action action);

    PortResult installGatedRoot(OperationGatedTask root);

    /** Rebinds the already-installed closed root to its newly prepared continuation child. */
    PortResult replaceGatedRoot(OperationGatedTask root);

    PortResult detachGatedRoot(OperationGatedTask root);

    /** Terminal stop/detach; must suppress the physical attempt callback owned by the ticket. */
    default PortResult terminateGatedRoot(OperationGatedTask root) {
        return detachGatedRoot(root);
    }

    /**
     * Captures a bounded typed terminal snapshot before an externally requested terminal detach.
     * Non-schematic ports return {@code null}; callers validate operation, delivery, and status.
     */
    default TerminalTruthCapture captureTerminalTruth(
            OperationGatedTask root,
            ChainTicketState target,
            String reasonToken,
            UUID deliveryId) {
        return TerminalTruthCapture.notApplicable();
    }

    PortResult quiesce(PreparedTask task);

    /**
     * Stops the step's body while {@code closed} holds, without taking its path or its dig away: the same step goes on
     * when the save is acknowledged.
     */
    default PortResult hold(PreparedTask task, java.util.function.BooleanSupplier closed) {
        return quiesce(task);
    }

    TickResult tick(PreparedTask task);

    /** Retries only terminal checkpoint evidence; never ticks or reinstalls physical work. */
    default TickResult retryTerminalBoundary(PreparedTask task, TickResult pending) {
        return pending;
    }

    /** Why the ended step's evidence can never be saved, however often it is captured; null while that isn't known. */
    default String unfitTerminalEvidence(PreparedTask task) {
        return null;
    }

    HandoffCapture captureHandoff(ChainTicket ticket, PreparedTask task, String causeToken);

    ReactionInstall installReaction(UUID operationId, String reactionKindToken);

    PortResult markReactionTerminal(ReactionHandle reaction);

    PortResult clearDerivedAllocations(UUID operationId);

    CashInObservation observeForCashIn(ChainTicket ticket);

    /** Claim-group candidate prepared without live mutation for the next original step boundary. */
    default StepActivation stepActivation(ChainTicket ticket, PreparedTask nextTask) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(nextTask, "nextTask");
        return StepActivation.ok(ticket.claims());
    }

    /** Installs the already-durable activation before the next physical task is constructed/opened. */
    default PortResult installStepActivation(ChainTicket ticket, PreparedTask nextTask) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(nextTask, "nextTask");
        return PortResult.ok();
    }

    record PreparedTask(
            UUID operationId,
            UUID executionId,
            String stepId,
            UUID attemptId,
            UUID opaqueHandleId,
            TaskKind kind,
            RecoveryCheckpoint checkpoint
    ) {
        public PreparedTask {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(executionId, "executionId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(opaqueHandleId, "opaqueHandleId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(checkpoint, "checkpoint");
            if (!attemptId.equals(checkpoint.attemptId()) || !stepId.equals(checkpoint.activeStepId())) {
                throw new IllegalArgumentException("prepared task/checkpoint identity mismatch");
            }
        }
    }

    enum TaskKind { ORIGINAL, RECOVERY_REPLAY, RECOVERY_REACQUIRE }

    record Preparation(Status status, PreparedTask task, String reasonToken) {
        public Preparation {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if ((status == Status.OK) != (task != null)) {
                throw new IllegalArgumentException("preparation status/task mismatch");
            }
        }

        public static Preparation ok(PreparedTask task) {
            return new Preparation(Status.OK, task, "prepared");
        }

        public static Preparation failed(String reasonToken) {
            return new Preparation(Status.FAILED, null, reasonToken);
        }
    }

    record PortResult(Status status, String reasonToken) {
        public PortResult {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
        }

        public static PortResult ok() { return new PortResult(Status.OK, "ok"); }
        public static PortResult failed(String reasonToken) {
            return new PortResult(Status.FAILED, reasonToken);
        }
        public boolean succeeded() { return status == Status.OK; }
    }

    enum TerminalTruthStatus { NOT_APPLICABLE, READY, RETRY }

    /** Distinguishes a generic task from a schematic whose terminal truth is not durable yet. */
    record TerminalTruthCapture(
            TerminalTruthStatus status,
            SchematicBuildTruth truth,
            String reasonToken) {
        public TerminalTruthCapture {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "terminal truth capture reason");
            if ((status == TerminalTruthStatus.READY) != (truth != null)) {
                throw new IllegalArgumentException("terminal truth capture status mismatch");
            }
        }

        public static TerminalTruthCapture notApplicable() {
            return new TerminalTruthCapture(
                    TerminalTruthStatus.NOT_APPLICABLE, null, "terminal_truth_not_applicable");
        }

        public static TerminalTruthCapture ready(SchematicBuildTruth truth) {
            return new TerminalTruthCapture(
                    TerminalTruthStatus.READY, Objects.requireNonNull(truth, "truth"),
                    "terminal_truth_ready");
        }

        public static TerminalTruthCapture retry(String reasonToken) {
            return new TerminalTruthCapture(TerminalTruthStatus.RETRY, null, reasonToken);
        }
    }

    record StepActivation(Status status, ChainTicket.ClaimGroup claims, String reasonToken) {
        public StepActivation {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "step activation reason");
            if ((status == Status.OK) != (claims != null)) {
                throw new IllegalArgumentException("step activation status/claims mismatch");
            }
        }

        public static StepActivation ok(ChainTicket.ClaimGroup claims) {
            return new StepActivation(Status.OK, Objects.requireNonNull(claims, "claims"),
                    "step_activation_prepared");
        }

        public static StepActivation failed(String reasonToken) {
            return new StepActivation(Status.FAILED, null, reasonToken);
        }
    }

    record TickResult(
            TickStatus status,
            UUID operationId,
            String stepId,
            UUID attemptId,
            StepBoundaryRecord boundary,
            PreparedTask nextTask,
            long activeTicksConsumed,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            String reasonToken,
            SchematicBuildTruth terminalTruth
    ) {
        public TickResult(TickStatus status, UUID operationId, String stepId, UUID attemptId,
                StepBoundaryRecord boundary, PreparedTask nextTask, long activeTicksConsumed,
                List<ResourceReceipt> receipts, List<String> frozenIdentityFingerprints,
                String reasonToken) {
            this(status, operationId, stepId, attemptId, boundary, nextTask, activeTicksConsumed,
                    receipts, frozenIdentityFingerprints, reasonToken, null);
        }

        public TickResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(operationId, "operationId");
            stepId = RecoverySchema.requireStepId(stepId, "stepId");
            Objects.requireNonNull(attemptId, "attemptId");
            if (activeTicksConsumed < 0L || activeTicksConsumed > RecoverySchema.MAX_ACTIVE_TICK_BUDGET) {
                throw new IllegalArgumentException("active tick delta out of bounds");
            }
            receipts = List.copyOf(Objects.requireNonNull(receipts, "receipts"));
            frozenIdentityFingerprints = List.copyOf(Objects.requireNonNull(
                    frozenIdentityFingerprints, "frozenIdentityFingerprints"));
            receipts.forEach(receipt -> Objects.requireNonNull(receipt, "receipt"));
            frozenIdentityFingerprints.forEach(fingerprint ->
                    RecoverySchema.requireSha256(fingerprint, "frozen identity fingerprint"));
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if (status == TickStatus.STEP_COMPLETED && boundary == null) {
                throw new IllegalArgumentException("completed step requires a stable boundary");
            }
            if (status.isTerminal() && boundary == null
                    && (!receipts.isEmpty() || !frozenIdentityFingerprints.isEmpty())) {
                throw new IllegalArgumentException("pending terminal capture cannot carry partial evidence");
            }
            if (status != TickStatus.STEP_COMPLETED && nextTask != null) {
                throw new IllegalArgumentException("only a step completion may carry a next task");
            }
            if (boundary != null && (!stepId.equals(boundary.stepId())
                    || !attemptId.equals(boundary.checkpoint().attemptId()))) {
                throw new IllegalArgumentException("tick result boundary identity mismatch");
            }
            if (terminalTruth != null && (!status.isTerminal()
                    || !operationId.equals(terminalTruth.operationId())))
                throw new IllegalArgumentException();
        }

        public static TickResult paused(PreparedTask task) {
            return new TickResult(TickStatus.PAUSED, task.operationId(), task.stepId(), task.attemptId(),
                    null, null, 0L, List.of(), List.of(), "mutation_gate_closed");
        }
    }

    enum TickStatus {
        PAUSED,
        RUNNING,
        STEP_COMPLETED,
        TERMINAL_SUCCEEDED,
        TERMINAL_FAILED,
        TERMINAL_CANCELLED;

        public boolean isTerminal() {
            return this == TERMINAL_SUCCEEDED || this == TERMINAL_FAILED || this == TERMINAL_CANCELLED;
        }
    }

    record HandoffCapture(Status status, ChainTicket.CheckpointGroup checkpoint, String reasonToken) {
        public HandoffCapture {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if ((status == Status.OK) != (checkpoint != null)) {
                throw new IllegalArgumentException("handoff capture status/checkpoint mismatch");
            }
        }
    }

    record ReactionHandle(UUID operationId, UUID reactionId, String reactionKindToken) {
        public ReactionHandle {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(reactionId, "reactionId");
            reactionKindToken = RecoverySchema.requireToken(reactionKindToken, "reactionKindToken");
        }
    }

    record ReactionInstall(Status status, ReactionHandle reaction, String reasonToken) {
        public ReactionInstall {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if ((status == Status.OK) != (reaction != null)) {
                throw new IllegalArgumentException("reaction install status/handle mismatch");
            }
        }
    }

    record CashInObservation(
            Status status,
            RecoveryPlanner.LiveObservation liveObservation,
            RecoveryProvider.Registry providers,
            List<DesiredClaim> desiredClaims,
            ReconciliationReport reconciliationReport,
            long currentServerTick,
            long nextEligibleTick,
            String reasonToken
    ) {
        public CashInObservation {
            Objects.requireNonNull(status, "status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "reasonToken");
            if (currentServerTick < 0L || nextEligibleTick < 0L) {
                throw new IllegalArgumentException("negative observation tick");
            }
            if (status == Status.OK) {
                Objects.requireNonNull(liveObservation, "liveObservation");
                Objects.requireNonNull(providers, "providers");
                desiredClaims = List.copyOf(Objects.requireNonNull(desiredClaims, "desiredClaims"));
                Objects.requireNonNull(reconciliationReport, "reconciliationReport");
            } else if (liveObservation != null || providers != null || desiredClaims != null
                    || reconciliationReport != null) {
                throw new IllegalArgumentException("failed observation cannot carry executable data");
            }
        }
    }

    enum Status { OK, FAILED }
}
