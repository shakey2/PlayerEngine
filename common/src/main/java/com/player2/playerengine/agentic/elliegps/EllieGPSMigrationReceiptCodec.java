package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

/** Strict structural receipt reader/writer; invalid receipts are treated as absent. */
public final class EllieGPSMigrationReceiptCodec {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final int MAX_JSON_BYTES = 16 * 1024;

    public Optional<EllieGPSMigrationReceipt> read(Path file) {
        if (file == null || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length == 0 || bytes.length > MAX_JSON_BYTES) {
                return Optional.empty();
            }
            JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (parsed == null || !parsed.isJsonObject()) {
                return Optional.empty();
            }
            return parse(parsed.getAsJsonObject());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    public void write(Path file, EllieGPSMigrationReceipt receipt,
                      EllieGPSMigrationAtomicFiles.Writer writer) throws IOException {
        byte[] bytes = new com.google.gson.GsonBuilder().setPrettyPrinting().create()
                .toJson(receipt.toJson()).getBytes(StandardCharsets.UTF_8);
        writer.write(file, bytes);
    }

    public Optional<EllieGPSMigrationReceipt> parse(JsonObject object) {
        try {
            if (object == null
                    || !hasOnlyExpectedPrimitiveShapes(object)
                    || !string(object, "migrationId").equals(EllieGPSMigrationReceipt.MIGRATION_ID)
                    || integer(object, "formatVersion") != EllieGPSMigrationReceipt.FORMAT_VERSION
                    || !booleanValue(object, "completed")
                    || longValue(object, "completedAtEpochMillis") < 0
                    || integer(object, "sourceWaypointCount") < 0
                    || integer(object, "targetCount") < 0
                    || integer(object, "addedRecordCount") < 0
                    || integer(object, "existingRecordCount") < 0
                    || integer(object, "implementationSchemaVersion")
                    != EllieGPSMigrationReceipt.IMPLEMENTATION_SCHEMA_VERSION) {
                return Optional.empty();
            }
            EllieGPSMigrationReceipt.SourceStatus status =
                    EllieGPSMigrationReceipt.SourceStatus.parse(string(object, "sourceStatus"));
            if (status == null) {
                return Optional.empty();
            }
            String sourceHash = object.has("sourceHash") ? string(object, "sourceHash") : null;
            String scopeDigest = string(object, "scopeDigest");
            if (scopeDigest == null || !SHA256.matcher(scopeDigest).matches()) {
                return Optional.empty();
            }
            if (status == EllieGPSMigrationReceipt.SourceStatus.PRESENT
                    && (sourceHash == null || !SHA256.matcher(sourceHash).matches())) {
                return Optional.empty();
            }
            if (status == EllieGPSMigrationReceipt.SourceStatus.ABSENT && sourceHash != null) {
                return Optional.empty();
            }
            int sourceWaypointCount = integer(object, "sourceWaypointCount");
            int targetCount = integer(object, "targetCount");
            int added = integer(object, "addedRecordCount");
            int existing = integer(object, "existingRecordCount");
            if (sourceWaypointCount > EllieGPSMigrationReceipt.MAX_COUNT
                    || targetCount > EllieGPSMigrationReceipt.MAX_COUNT
                    || added > EllieGPSMigrationReceipt.MAX_COUNT
                    || existing > EllieGPSMigrationReceipt.MAX_COUNT) {
                return Optional.empty();
            }
            return Optional.of(new EllieGPSMigrationReceipt(
                    EllieGPSMigrationReceipt.MIGRATION_ID,
                    EllieGPSMigrationReceipt.FORMAT_VERSION,
                    true,
                    longValue(object, "completedAtEpochMillis"),
                    status,
                    sourceHash,
                    sourceWaypointCount,
                    targetCount,
                    scopeDigest,
                    added,
                    existing,
                    EllieGPSMigrationReceipt.IMPLEMENTATION_SCHEMA_VERSION));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private static boolean hasOnlyExpectedPrimitiveShapes(JsonObject object) {
        for (String name : object.keySet()) {
            if (!switch (name) {
                case "migrationId", "sourceStatus", "sourceHash", "scopeDigest" -> string(object, name) != null;
                case "formatVersion", "completedAtEpochMillis", "sourceWaypointCount", "targetCount",
                        "addedRecordCount", "existingRecordCount", "implementationSchemaVersion"
                        -> integerElement(object.get(name)) || longElement(object.get(name));
                case "completed" -> object.get(name).isJsonPrimitive()
                        && object.get(name).getAsJsonPrimitive().isBoolean();
                default -> false;
            }) {
                return false;
            }
        }
        return true;
    }

    private static String string(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element != null && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isString() ? element.getAsString() : null;
    }

    private static boolean booleanValue(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element != null && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isBoolean() && element.getAsBoolean();
    }

    private static int integer(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (!integerElement(element)) {
            throw new IllegalArgumentException("invalid integer");
        }
        return Integer.parseInt(element.getAsString());
    }

    private static long longValue(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (!longElement(element)) {
            throw new IllegalArgumentException("invalid long");
        }
        return Long.parseLong(element.getAsString());
    }

    private static boolean integerElement(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            return false;
        }
        String raw = element.getAsString();
        if (raw == null || raw.isBlank() || raw.charAt(0) == '+') {
            return false;
        }
        int start = raw.charAt(0) == '-' ? 1 : 0;
        if (start == raw.length()) return false;
        for (int i = start; i < raw.length(); i++) {
            if (!Character.isDigit(raw.charAt(i))) return false;
        }
        return true;
    }

    private static boolean longElement(JsonElement element) {
        return integerElement(element);
    }
}
