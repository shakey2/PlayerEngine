package com.player2.playerengine.agentic.resume;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Async write-ahead fence for a schematic unit effect.
 *
 * <p>A caller obtains the next-effect stage only after the ticket CAS has published the checkpoint.
 * The API never joins/blocks the server thread; stale owners, a closed gate, and write failures
 * leave the caller before the supplied effect is invoked.
 */
public final class SchematicBuildCheckpointFence {
    private SchematicBuildCheckpointFence() {}

    public static CompletionStage<Acknowledgement> acknowledgeAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate
    ) {
        return acknowledgeAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, expected.recovery());
    }

    /**
     * Variant for a tick that also spent active budget.  The caller supplies the already-derived
     * immutable recovery group so the checkpoint and retry-budget revisions publish together.
     */
    public static CompletionStage<Acknowledgement> acknowledgeAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(checkpoint, "checkpoint");
        receipts = List.copyOf(Objects.requireNonNull(receipts, "receipts"));
        frozenIdentityFingerprints = List.copyOf(Objects.requireNonNull(
                frozenIdentityFingerprints, "frozenIdentityFingerprints"));
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(nextRecovery, "nextRecovery");
        String invalid = validateFence(expected, checkpoint, receipts, frozenIdentityFingerprints,
                gate, nextRecovery);
        if (invalid != null) return CompletableFuture.completedFuture(Acknowledgement.rejected(invalid));
        ChainTicket.CheckpointGroup current = expected.checkpoint();
        LinkedHashSet<ResourceReceipt> mergedReceipts = new LinkedHashSet<>(current.receiptLedger());
        mergedReceipts.addAll(receipts);
        LinkedHashSet<String> mergedFingerprints = new LinkedHashSet<>(
                current.frozenIdentityFingerprints());
        mergedFingerprints.addAll(frozenIdentityFingerprints);
        ChainTicket.CheckpointGroup next = new ChainTicket.CheckpointGroup(
                current.originalResumeCursor(), current.originalResumeStepId(),
                current.lastStableBoundary(), checkpoint, current.suspendedExecutorState(),
                current.boundaryRecords(), List.copyOf(mergedReceipts),
                List.copyOf(mergedFingerprints));
        try {
            return store.compareAndSetAsync(
                    expected.operationId(), ChainTicketStore.ExpectedVersion.of(expected),
                    (ticket, nonce) -> ticket.journalRevision(next, ticket.claims(), nextRecovery, nonce),
                    gate).handle((result, failure) -> {
                // A failed future leaves the CAS outcome unknown.  It is deliberately surfaced as
                // a bounded reconciliation result so a caller cannot terminalize or release
                // adjacent authorities on an ambiguous write.
                if (failure != null) return Acknowledgement.rejected("durability_ambiguous");
                return result.committed()
                        ? Acknowledgement.published(result.publishedTicket())
                        : Acknowledgement.rejected(result.reasonToken());
            });
        } catch (RuntimeException failure) {
            return CompletableFuture.completedFuture(Acknowledgement.rejected("durability_ambiguous"));
        }
    }

    /** Composes a physical effect only after {@link #acknowledgeAsync} publishes. */
    public static <T> CompletionStage<EffectResult<T>> afterAcknowledgedAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate,
            Supplier<CompletionStage<T>> nextEffect
    ) {
        return afterAcknowledgedAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, expected.recovery(), nextEffect);
    }

    public static <T> CompletionStage<EffectResult<T>> afterAcknowledgedAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate,
            ChainTicket.RecoveryGroup nextRecovery,
            Supplier<CompletionStage<T>> nextEffect
    ) {
        Objects.requireNonNull(nextEffect, "nextEffect");
        return acknowledgeAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, nextRecovery).thenCompose(ack -> {
            if (!ack.published()) {
                return CompletableFuture.completedFuture(EffectResult.rejected(ack.reasonToken()));
            }
            try {
                CompletionStage<T> effect = Objects.requireNonNull(nextEffect.get(), "next effect");
                return effect.handle((value, failure) -> failure == null
                        ? EffectResult.applied(value)
                        : EffectResult.failed("schematic_effect_failed"));
            } catch (RuntimeException failure) {
                return CompletableFuture.completedFuture(EffectResult.failed("schematic_effect_failed"));
            }
        });
    }

    /**
     * Terminal-admission seam for a task that has a post-intent receipt to settle.  The returned
     * admission is the only permission to invoke a terminal callback, release the live lease, or
     * release material.  RETRY/RECONCILE are fail-closed and retain the same operation root.
     */
    public static CompletionStage<TerminalAdmission> admitTerminalAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate
    ) {
        return admitTerminalAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, expected.recovery());
    }

    public static CompletionStage<TerminalAdmission> admitTerminalAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        return acknowledgeAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, nextRecovery)
                .thenApply(TerminalAdmission::fromAcknowledgement);
    }

    /**
     * Runs the central terminal continuation only after {@link AdmissionStatus#DURABLE}.
     * A write outage, stale expected revision, or closed gate cannot release adjacent authorities.
     */
    public static <T> CompletionStage<EffectResult<T>> afterDurableAsync(
            ChainTicketStore store,
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> frozenIdentityFingerprints,
            OperationMutationGate gate,
            ChainTicket.RecoveryGroup nextRecovery,
            Supplier<CompletionStage<T>> terminalContinuation
    ) {
        Objects.requireNonNull(terminalContinuation, "terminalContinuation");
        return admitTerminalAsync(store, expected, checkpoint, receipts,
                frozenIdentityFingerprints, gate, nextRecovery).thenCompose(admission -> {
            if (!admission.admitted()) {
                return CompletableFuture.completedFuture(EffectResult.rejected(admission.reasonToken()));
            }
            try {
                CompletionStage<T> continuation = Objects.requireNonNull(
                        terminalContinuation.get(), "terminal continuation");
                return continuation.handle((value, failure) -> failure == null
                        ? EffectResult.applied(value) : EffectResult.failed("schematic_terminal_failed"));
            } catch (RuntimeException failure) {
                return CompletableFuture.completedFuture(EffectResult.failed("schematic_terminal_failed"));
            }
        });
    }

    private static String validateFence(
            ChainTicket expected,
            RecoveryCheckpoint checkpoint,
            List<ResourceReceipt> receipts,
            List<String> fingerprints,
            OperationMutationGate gate,
            ChainTicket.RecoveryGroup nextRecovery
    ) {
        if (!SchematicBuildRecoveryContract.isAuthenticated(expected)) {
            return "schematic_contract_not_authenticated";
        }
        if (!expected.state().isMutating() || expected.ownership().leaseOwner() == null) {
            return "schematic_checkpoint_owner_missing";
        }
        RecoveryCheckpoint current = expected.checkpoint().current();
        StepRecoveryContract contract = expected.plan().snapshot().steps().get(current == null
                ? 0 : current.cursor());
        if (current == null
                || current.cursor() != checkpoint.cursor()
                || !current.activeStepId().equals(checkpoint.activeStepId())
                || !checkpoint.attemptId().equals(current.attemptId())
                || checkpoint.hardDeadlineEpochMs() != expected.budget().absoluteHardDeadlineEpochMs()
                || !contract.stepId().equals(checkpoint.activeStepId())
                || !contract.checkpointCodecId().equals(checkpoint.checkpointCodecId())
                || contract.codecVersion() != checkpoint.checkpointCodecVersion()
                || checkpoint.remainingActiveTickBudget() > current.remainingActiveTickBudget()) {
            return "schematic_checkpoint_fence_stale";
        }
        if (!gate.operationId().equals(expected.operationId()) || gate.isClosed()) {
            return "schematic_checkpoint_gate_closed";
        }
        if (nextRecovery.retryBudget().originalHardDeadlineEpochMs()
                != expected.budget().absoluteHardDeadlineEpochMs()
                || nextRecovery.retryBudget().originalActiveTickBudget()
                != expected.budget().originalActiveTickBudget()
                || nextRecovery.retryBudget().remainingActiveTickBudget()
                > expected.recovery().retryBudget().remainingActiveTickBudget()
                || nextRecovery.retryBudget().remainingActiveTickBudget()
                > checkpoint.remainingActiveTickBudget()) {
            return "schematic_checkpoint_budget_drift";
        }
        if (receipts.size() > RecoverySchema.MAX_RECEIPTS
                || fingerprints.size() > RecoverySchema.MAX_COMPONENT_ENTRIES) {
            return "schematic_checkpoint_evidence_bounds";
        }
        for (String fingerprint : fingerprints) {
            try {
                RecoverySchema.requireSha256(fingerprint, "schematic identity fingerprint");
            } catch (RuntimeException invalid) {
                return "schematic_checkpoint_fingerprint_invalid";
            }
        }
        for (ResourceReceipt receipt : receipts) {
            if (receipt == null || !receipt.stepId().equals(checkpoint.activeStepId())
                    || !receipt.attemptId().equals(checkpoint.attemptId())) {
                return "schematic_checkpoint_receipt_identity_invalid";
            }
        }
        return null;
    }

    public record Acknowledgement(Status status, ChainTicket publishedTicket, String reasonToken) {
        public Acknowledgement {
            Objects.requireNonNull(status, "ack status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "ack reason");
            if ((status == Status.PUBLISHED) != (publishedTicket != null)) {
                throw new IllegalArgumentException("ack status/ticket mismatch");
            }
        }

        public static Acknowledgement published(ChainTicket ticket) {
            return new Acknowledgement(Status.PUBLISHED, Objects.requireNonNull(ticket, "ticket"),
                    "schematic_checkpoint_published");
        }

        public static Acknowledgement rejected(String reason) {
            return new Acknowledgement(Status.REJECTED, null, reason);
        }

        public boolean published() { return status == Status.PUBLISHED; }
    }

    public record TerminalAdmission(
            AdmissionStatus status,
            ChainTicket publishedTicket,
            String reasonToken
    ) {
        public TerminalAdmission {
            Objects.requireNonNull(status, "terminal admission status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "terminal admission reason");
            if ((status == AdmissionStatus.DURABLE) != (publishedTicket != null)) {
                throw new IllegalArgumentException("terminal admission status/ticket mismatch");
            }
        }

        static TerminalAdmission fromAcknowledgement(Acknowledgement acknowledgement) {
            if (acknowledgement.published()) {
                return new TerminalAdmission(AdmissionStatus.DURABLE, acknowledgement.publishedTicket(),
                        acknowledgement.reasonToken());
            }
            String reason = acknowledgement.reasonToken();
            AdmissionStatus status = RECONCILE_REASONS.contains(reason)
                    ? AdmissionStatus.RECONCILE : AdmissionStatus.RETRY;
            return new TerminalAdmission(status, null, reason);
        }

        public boolean admitted() { return status == AdmissionStatus.DURABLE; }
    }

    public record EffectResult<T>(Status status, T value, String reasonToken) {
        public EffectResult {
            Objects.requireNonNull(status, "effect status");
            reasonToken = RecoverySchema.requireToken(reasonToken, "effect reason");
            if ((status == Status.APPLIED) != (value != null)) {
                throw new IllegalArgumentException("effect status/value mismatch");
            }
        }

        public static <T> EffectResult<T> applied(T value) {
            return new EffectResult<>(Status.APPLIED, Objects.requireNonNull(value, "value"),
                    "schematic_effect_started");
        }

        public static <T> EffectResult<T> rejected(String reason) {
            return new EffectResult<>(Status.REJECTED, null, reason);
        }

        public static <T> EffectResult<T> failed(String reason) {
            return new EffectResult<>(Status.FAILED, null, reason);
        }

        public boolean applied() { return status == Status.APPLIED; }
    }

    public enum Status { PUBLISHED, REJECTED, APPLIED, FAILED }

    public enum AdmissionStatus { DURABLE, RETRY, RECONCILE }

    private static final Set<String> RECONCILE_REASONS = Set.of(
            "ticket_write_failed", "ticket_write_timeout", "durability_ambiguous",
            "stale_state", "stale_revision", "stale_nonce", "ticket_not_found");
}
