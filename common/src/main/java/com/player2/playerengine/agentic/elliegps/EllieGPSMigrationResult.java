package com.player2.playerengine.agentic.elliegps;

/** Bounded result of one world-local migration attempt. */
public record EllieGPSMigrationResult(
        Status status,
        FailureReason failureReason,
        int sourceWaypointCount,
        int targetCount,
        int addedRecordCount,
        int existingRecordCount) {
    public enum Status {
        COMPLETED,
        RECEIPT_PRESENT,
        FAILED
    }

    /** Typed tokens consumed by lifecycle/routing integration; no raw exception text is exposed. */
    public enum FailureReason {
        NONE,
        RECEIPT_INVALID,
        SOURCE_UNAVAILABLE,
        UNSUPPORTED_SOURCE_SCHEMA,
        MALFORMED_SOURCE,
        JOURNAL_UNAVAILABLE,
        TARGET_UNAVAILABLE,
        TARGET_SCHEMA_INVALID,
        SCHEMA_MISMATCH,
        PATH_UNSAFE,
        IDENTITIES_CHANGED,
        PARTIAL_TARGET_CHANGED,
        SOURCE_CHANGED,
        ATOMIC_WRITE_FAILED,
        RECEIPT_WRITE_FAILED,
        ROLLBACK_UNAVAILABLE,
        INTERNAL_MIGRATION_FAILURE
    }

    public EllieGPSMigrationResult {
        status = status == null ? Status.FAILED : status;
        failureReason = failureReason == null ? FailureReason.INTERNAL_MIGRATION_FAILURE : failureReason;
        if (sourceWaypointCount < 0 || targetCount < 0
                || addedRecordCount < 0 || existingRecordCount < 0) {
            throw new IllegalArgumentException("negative migration result count");
        }
    }

    public boolean successful() {
        return status == Status.COMPLETED || status == Status.RECEIPT_PRESENT;
    }

    public boolean receiptWritten() {
        return status == Status.COMPLETED || status == Status.RECEIPT_PRESENT;
    }

    public String reasonToken() {
        return failureReason.name();
    }

    static EllieGPSMigrationResult completed(int sourceCount, int targets, int added, int existing) {
        return new EllieGPSMigrationResult(Status.COMPLETED, FailureReason.NONE,
                sourceCount, targets, added, existing);
    }

    static EllieGPSMigrationResult receiptPresent(int sourceCount, int targets, int added, int existing) {
        return new EllieGPSMigrationResult(Status.RECEIPT_PRESENT, FailureReason.NONE,
                sourceCount, targets, added, existing);
    }

    static EllieGPSMigrationResult failed(FailureReason reason, int sourceCount, int targets,
                                           int added, int existing) {
        return new EllieGPSMigrationResult(Status.FAILED, reason,
                sourceCount, targets, added, existing);
    }
}
