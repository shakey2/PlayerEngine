package com.player2.playerengine.automaton.api.enchanting;

import java.util.Objects;
import java.util.UUID;

/** Bounded outcome of the Player2NPC-owned atomic commit/recovery lane. */
public record CompanionEnchantingCommitResult(
        Outcome outcome,
        FailureReason failureReason,
        UUID transactionId,
        long committedRevision,
        int nextEnchantmentSeed
) {
    public enum Outcome {
        PRE_COMMIT_REJECTED,
        COMMITTED,
        COMMITTED_WITH_PRESENTATION_DEGRADATION,
        RECOVERY_PENDING
    }

    public enum FailureReason {
        NONE,
        UNAVAILABLE,
        STALE_PROOF,
        INSUFFICIENT_LEVEL,
        INSUFFICIENT_FUEL,
        TARGET_MISMATCH,
        NO_INVENTORY_CAPACITY,
        RECOVERY_REQUIRED,
        PLATFORM_REJECTED
    }

    public CompanionEnchantingCommitResult {
        outcome = Objects.requireNonNull(outcome, "outcome");
        failureReason = Objects.requireNonNull(failureReason, "failureReason");
        transactionId = Objects.requireNonNull(transactionId, "transactionId");
        if (committedRevision < 0L) {
            throw new IllegalArgumentException("committedRevision must be non-negative");
        }
        if (outcome == Outcome.PRE_COMMIT_REJECTED && failureReason == FailureReason.NONE) {
            throw new IllegalArgumentException("rejected commit needs a failure reason");
        }
        if (outcome == Outcome.RECOVERY_PENDING && failureReason != FailureReason.RECOVERY_REQUIRED) {
            throw new IllegalArgumentException("recovery result needs a recovery reason");
        }
        if (outcome != Outcome.PRE_COMMIT_REJECTED && failureReason != FailureReason.NONE
                && outcome != Outcome.RECOVERY_PENDING) {
            throw new IllegalArgumentException("committed result may only carry NONE or recovery reason");
        }
    }

    public static CompanionEnchantingCommitResult rejected(UUID transactionId, FailureReason reason) {
        return new CompanionEnchantingCommitResult(
                Outcome.PRE_COMMIT_REJECTED,
                Objects.requireNonNull(reason, "reason"),
                Objects.requireNonNull(transactionId, "transactionId"),
                0L,
                0);
    }

    public static CompanionEnchantingCommitResult committed(UUID transactionId, long revision, int nextSeed) {
        return new CompanionEnchantingCommitResult(
                Outcome.COMMITTED, FailureReason.NONE, transactionId, revision, nextSeed);
    }

    public static CompanionEnchantingCommitResult presentationDegraded(
            UUID transactionId, long revision, int nextSeed) {
        return new CompanionEnchantingCommitResult(
                Outcome.COMMITTED_WITH_PRESENTATION_DEGRADATION,
                FailureReason.NONE,
                transactionId,
                revision,
                nextSeed);
    }

    public static CompanionEnchantingCommitResult recoveryPending(UUID transactionId) {
        return new CompanionEnchantingCommitResult(
                Outcome.RECOVERY_PENDING,
                FailureReason.RECOVERY_REQUIRED,
                transactionId,
                0L,
                0);
    }
}
