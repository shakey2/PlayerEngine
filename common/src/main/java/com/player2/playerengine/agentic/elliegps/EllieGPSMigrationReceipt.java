package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Bounded world-local completion metadata for one EllieGPS migration. */
public record EllieGPSMigrationReceipt(
        String migrationId,
        int formatVersion,
        boolean completed,
        long completedAtEpochMillis,
        SourceStatus sourceStatus,
        String sourceHash,
        int sourceWaypointCount,
        int targetCount,
        String scopeDigest,
        int addedRecordCount,
        int existingRecordCount,
        int implementationSchemaVersion) {
    public static final String MIGRATION_ID = "elliegps-owner-character-v1";
    public static final int FORMAT_VERSION = 1;
    public static final int IMPLEMENTATION_SCHEMA_VERSION = 1;
    public static final int MAX_COUNT = 100_000;
    public static final int MAX_TIMESTAMP_LENGTH = 32;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public enum SourceStatus {
        ABSENT("absent"),
        PRESENT("present");

        private final String token;

        SourceStatus(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }

        public static SourceStatus parse(String token) {
            for (SourceStatus status : values()) {
                if (status.token.equals(token)) {
                    return status;
                }
            }
            return null;
        }
    }

    public EllieGPSMigrationReceipt {
        migrationId = Objects.requireNonNull(migrationId, "migrationId");
        sourceStatus = Objects.requireNonNull(sourceStatus, "sourceStatus");
        scopeDigest = Objects.requireNonNull(scopeDigest, "scopeDigest").toLowerCase(Locale.ROOT);
        if (!MIGRATION_ID.equals(migrationId)
                || formatVersion != FORMAT_VERSION
                || !completed
                || implementationSchemaVersion != IMPLEMENTATION_SCHEMA_VERSION
                || completedAtEpochMillis < 0
                || sourceWaypointCount < 0 || sourceWaypointCount > MAX_COUNT
                || targetCount < 0 || targetCount > MAX_COUNT
                || addedRecordCount < 0 || addedRecordCount > MAX_COUNT
                || existingRecordCount < 0 || existingRecordCount > MAX_COUNT
                || !SHA256.matcher(scopeDigest).matches()) {
            throw new IllegalArgumentException("INVALID_MIGRATION_RECEIPT");
        }
        if (sourceStatus == SourceStatus.PRESENT
                && (sourceHash == null || !SHA256.matcher(sourceHash).matches())) {
            throw new IllegalArgumentException("INVALID_MIGRATION_RECEIPT");
        }
        if (sourceStatus == SourceStatus.ABSENT && sourceHash != null) {
            throw new IllegalArgumentException("INVALID_MIGRATION_RECEIPT");
        }
    }

    public JsonObject toJson() {
        JsonObject object = new JsonObject();
        object.addProperty("migrationId", migrationId);
        object.addProperty("formatVersion", formatVersion);
        object.addProperty("completed", completed);
        object.addProperty("completedAtEpochMillis", completedAtEpochMillis);
        object.addProperty("sourceStatus", sourceStatus.token());
        if (sourceHash != null) {
            object.addProperty("sourceHash", sourceHash);
        }
        object.addProperty("sourceWaypointCount", sourceWaypointCount);
        object.addProperty("targetCount", targetCount);
        object.addProperty("scopeDigest", scopeDigest);
        object.addProperty("addedRecordCount", addedRecordCount);
        object.addProperty("existingRecordCount", existingRecordCount);
        object.addProperty("implementationSchemaVersion", implementationSchemaVersion);
        return object;
    }
}
