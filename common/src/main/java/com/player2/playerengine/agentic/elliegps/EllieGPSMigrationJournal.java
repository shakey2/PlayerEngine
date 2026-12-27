package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Crash/retry provenance model stored only in the migration workspace. */
public final class EllieGPSMigrationJournal {
    public static final int FORMAT_VERSION = 1;
    public static final int MAX_TARGETS = 100_000;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public enum OriginalState {
        ABSENT("absent"),
        PRESENT("present");

        private final String token;

        OriginalState(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }

        static OriginalState parse(String token) {
            for (OriginalState state : values()) {
                if (state.token.equals(token)) return state;
            }
            return null;
        }
    }

    public enum Status {
        PREPARED("PREPARED"),
        COMMITTED("COMMITTED");

        private final String token;

        Status(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }

        static Status parse(String token) {
            for (Status status : values()) {
                if (status.token.equals(token)) return status;
            }
            return null;
        }
    }

    public record Entry(
            String canonicalScope,
            UUID ownerUuid,
            String characterId,
            OriginalState originalState,
            String baselineHash,
            String originalBackup,
            String plannedOutputHash,
            Status status,
            int addedRecordCount,
            int existingRecordCount) {
        public Entry {
            canonicalScope = Objects.requireNonNull(canonicalScope, "canonicalScope");
            ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
            characterId = Objects.requireNonNull(characterId, "characterId");
            originalState = Objects.requireNonNull(originalState, "originalState");
            plannedOutputHash = requireHash(plannedOutputHash);
            status = Objects.requireNonNull(status, "status");
            if (originalState == OriginalState.PRESENT) {
                baselineHash = requireHash(baselineHash);
                originalBackup = Objects.requireNonNull(originalBackup, "originalBackup");
            } else if (baselineHash != null || originalBackup != null) {
                throw new IllegalArgumentException("ABSENT_BASELINE_HAS_BACKUP");
            }
            if (addedRecordCount < 0 || existingRecordCount < 0
                    || addedRecordCount > MAX_TARGETS || existingRecordCount > MAX_TARGETS) {
                throw new IllegalArgumentException("INVALID_JOURNAL_COUNT");
            }
        }

        public Entry withStatus(Status next) {
            return new Entry(canonicalScope, ownerUuid, characterId, originalState,
                    baselineHash, originalBackup, plannedOutputHash, next,
                    addedRecordCount, existingRecordCount);
        }

        private static String requireHash(String hash) {
            if (hash == null || !SHA256.matcher(hash.toLowerCase(Locale.ROOT)).matches()) {
                throw new IllegalArgumentException("INVALID_SHA256");
            }
            return hash.toLowerCase(Locale.ROOT);
        }
    }

    private final UUID attemptId;
    private final boolean sourcePresent;
    private final String sourceHash;
    private final int sourceWaypointCount;
    private final String scopeDigest;
    private final int targetCount;
    private final List<Entry> entries;

    public EllieGPSMigrationJournal(
            UUID attemptId,
            boolean sourcePresent,
            String sourceHash,
            int sourceWaypointCount,
            String scopeDigest,
            int targetCount,
            List<Entry> entries) {
        this.attemptId = Objects.requireNonNull(attemptId, "attemptId");
        this.sourcePresent = sourcePresent;
        if (sourcePresent && (sourceHash == null || !SHA256.matcher(sourceHash).matches())) {
            throw new IllegalArgumentException("INVALID_SOURCE_HASH");
        }
        if (!sourcePresent && sourceHash != null) {
            throw new IllegalArgumentException("ABSENT_SOURCE_HAS_HASH");
        }
        this.sourceHash = sourceHash;
        if (sourceWaypointCount < 0 || sourceWaypointCount > MAX_TARGETS
                || targetCount < 0 || targetCount > MAX_TARGETS) {
            throw new IllegalArgumentException("INVALID_JOURNAL_COUNT");
        }
        this.sourceWaypointCount = sourceWaypointCount;
        this.scopeDigest = Objects.requireNonNull(scopeDigest, "scopeDigest").toLowerCase(Locale.ROOT);
        if (!SHA256.matcher(this.scopeDigest).matches()) {
            throw new IllegalArgumentException("INVALID_SCOPE_DIGEST");
        }
        this.targetCount = targetCount;
        this.entries = List.copyOf(entries);
        if (this.entries.size() > MAX_TARGETS || this.entries.size() > targetCount) {
            throw new IllegalArgumentException("JOURNAL_TARGET_COUNT_MISMATCH");
        }
    }

    public UUID attemptId() {
        return attemptId;
    }

    public boolean sourcePresent() {
        return sourcePresent;
    }

    public String sourceHash() {
        return sourceHash;
    }

    public int sourceWaypointCount() {
        return sourceWaypointCount;
    }

    public String scopeDigest() {
        return scopeDigest;
    }

    public int targetCount() {
        return targetCount;
    }

    public List<Entry> entries() {
        return entries;
    }

    public EllieGPSMigrationJournal withEntries(List<Entry> nextEntries) {
        return new EllieGPSMigrationJournal(attemptId, sourcePresent, sourceHash,
                sourceWaypointCount, scopeDigest, targetCount, nextEntries);
    }

    public JsonObject toJson() {
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT_VERSION);
        root.addProperty("attemptId", attemptId.toString());
        root.addProperty("sourceStatus", sourcePresent ? "present" : "absent");
        if (sourceHash != null) root.addProperty("sourceHash", sourceHash);
        root.addProperty("sourceWaypointCount", sourceWaypointCount);
        root.addProperty("scopeDigest", scopeDigest);
        root.addProperty("targetCount", targetCount);
        JsonArray targets = new JsonArray();
        for (Entry entry : entries) {
            JsonObject object = new JsonObject();
            object.addProperty("canonicalScope", entry.canonicalScope());
            object.addProperty("ownerUuid", entry.ownerUuid().toString());
            object.addProperty("characterId", entry.characterId());
            object.addProperty("originalState", entry.originalState().token());
            if (entry.baselineHash() != null) object.addProperty("baselineHash", entry.baselineHash());
            if (entry.originalBackup() != null) object.addProperty("originalBackup", entry.originalBackup());
            object.addProperty("plannedOutputHash", entry.plannedOutputHash());
            object.addProperty("status", entry.status().token());
            object.addProperty("addedRecordCount", entry.addedRecordCount());
            object.addProperty("existingRecordCount", entry.existingRecordCount());
            targets.add(object);
        }
        root.add("targets", targets);
        return root;
    }

    public byte[] toBytes() {
        return new com.google.gson.GsonBuilder().setPrettyPrinting().create()
                .toJson(toJson()).getBytes(StandardCharsets.UTF_8);
    }

    /** Strict bounded parser for a journal read during crash recovery. */
    public static EllieGPSMigrationJournal parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 32 * 1024 * 1024) {
            throw new IllegalArgumentException("INVALID_JOURNAL");
        }
        JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        if (parsed == null || !parsed.isJsonObject()) throw new IllegalArgumentException("INVALID_JOURNAL");
        JsonObject root = parsed.getAsJsonObject();
        int format = requiredInt(root, "format");
        if (format != FORMAT_VERSION) throw new IllegalArgumentException("INVALID_JOURNAL_FORMAT");
        UUID attempt = UUID.fromString(requiredString(root, "attemptId"));
        String sourceStatus = requiredString(root, "sourceStatus");
        boolean sourcePresent = "present".equals(sourceStatus);
        if (!sourcePresent && !"absent".equals(sourceStatus)) throw new IllegalArgumentException("INVALID_SOURCE_STATUS");
        String sourceHash = root.has("sourceHash") ? requiredString(root, "sourceHash") : null;
        int sourceCount = requiredInt(root, "sourceWaypointCount");
        String scopeDigest = requiredString(root, "scopeDigest");
        int targetCount = requiredInt(root, "targetCount");
        JsonElement targetElement = root.get("targets");
        if (targetElement == null || !targetElement.isJsonArray()) throw new IllegalArgumentException("INVALID_TARGETS");
        JsonArray targets = targetElement.getAsJsonArray();
        if (targets.size() > targetCount || targets.size() > MAX_TARGETS) throw new IllegalArgumentException("INVALID_TARGET_COUNT");
        ArrayList<Entry> entries = new ArrayList<>(targets.size());
        for (JsonElement element : targets) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("INVALID_TARGET_ENTRY");
            JsonObject object = element.getAsJsonObject();
            String scope = requiredString(object, "canonicalScope");
            UUID owner = UUID.fromString(requiredString(object, "ownerUuid"));
            String character = requiredString(object, "characterId");
            OriginalState original = OriginalState.parse(requiredString(object, "originalState"));
            if (original == null) throw new IllegalArgumentException("INVALID_ORIGINAL_STATE");
            String baseline = object.has("baselineHash") ? requiredString(object, "baselineHash") : null;
            String backup = object.has("originalBackup") ? requiredString(object, "originalBackup") : null;
            String planned = requiredString(object, "plannedOutputHash");
            Status status = Status.parse(requiredString(object, "status"));
            if (status == null) throw new IllegalArgumentException("INVALID_TARGET_STATUS");
            int added = requiredInt(object, "addedRecordCount");
            int existing = requiredInt(object, "existingRecordCount");
            entries.add(new Entry(scope, owner, character, original, baseline, backup,
                    planned, status, added, existing));
        }
        return new EllieGPSMigrationJournal(attempt, sourcePresent, sourceHash,
                sourceCount, scopeDigest, targetCount, entries);
    }

    private static String requiredString(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("INVALID_JOURNAL_FIELD");
        }
        return element.getAsString();
    }

    private static int requiredInt(JsonObject object, String key) {
        String value = requiredStringOrNumber(object, key);
        try {
            return Integer.parseInt(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("INVALID_JOURNAL_FIELD");
        }
    }

    private static String requiredStringOrNumber(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()
                || (!element.getAsJsonPrimitive().isNumber()
                && !element.getAsJsonPrimitive().isString())) {
            throw new IllegalArgumentException("INVALID_JOURNAL_FIELD");
        }
        return element.getAsString();
    }
}
