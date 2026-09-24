package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.internal.LazilyParsedNumber;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Side-effect-free, duplicate-strict parser for EllieGPS migration documents.
 *
 * <p>The parser builds a Gson tree directly from one {@link JsonReader} pass.  This is intentional:
 * duplicate member names are rejected before a normal Gson tree could collapse them, while raw
 * unknown root/record/data members are retained for merge.</p>
 */
public final class EllieGPSMigrationDocumentCodec {
    public static final int SUPPORTED_ROOT_SCHEMA_VERSION = WaypointRecord.WAYPOINT_SCHEMA_VERSION;
    public static final int MAX_WAYPOINTS = 100_000;
    private static final int MAX_UNTRUSTED_FARM_ENTRIES = 1024;
    private static final int MAX_UNTRUSTED_FARM_CHARS = 2_000_000;
    private static final int MAX_JSON_DEPTH = 128;
    private static final Gson ENCODER = new GsonBuilder().setPrettyPrinting().create();

    public enum FailureReason {
        INVALID_JSON,
        DUPLICATE_MEMBER,
        ROOT_NOT_OBJECT,
        MISSING_SCHEMA_VERSION,
        UNSUPPORTED_SOURCE_SCHEMA,
        MISSING_WAYPOINTS,
        MALFORMED_WAYPOINT,
        DUPLICATE_WAYPOINT_ID,
        INVALID_KNOWN_PAYLOAD,
        TOO_MANY_WAYPOINTS
    }

    /** Bounded typed parse failure; no raw JSON, path, or exception detail is retained. */
    public static final class CodecException extends Exception {
        private final FailureReason reason;

        CodecException(FailureReason reason) {
            super(reason.name());
            this.reason = reason;
        }

        CodecException(FailureReason reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        public FailureReason reason() {
            return reason;
        }
    }

    /** Decodes UTF-8 bytes into an immutable raw document. */
    public EllieGPSMigrationDocument decode(byte[] bytes) throws CodecException {
        if (bytes == null) {
            throw new CodecException(FailureReason.INVALID_JSON);
        }
        final JsonElement parsed;
        try {
            JsonReader reader = new JsonReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
            reader.setLenient(false);
            parsed = parseValue(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new CodecException(FailureReason.INVALID_JSON);
            }
        } catch (CodecException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new CodecException(FailureReason.INVALID_JSON, failure);
        }

        if (parsed == null || !parsed.isJsonObject()) {
            throw new CodecException(FailureReason.ROOT_NOT_OBJECT);
        }
        JsonObject root = parsed.getAsJsonObject();
        int rootVersion = requiredInteger(root, "schemaVersion", FailureReason.MISSING_SCHEMA_VERSION);
        if (rootVersion != SUPPORTED_ROOT_SCHEMA_VERSION) {
            throw new CodecException(FailureReason.UNSUPPORTED_SOURCE_SCHEMA);
        }
        JsonElement waypointElement = root.get("waypoints");
        if (waypointElement == null || !waypointElement.isJsonArray()) {
            throw new CodecException(FailureReason.MISSING_WAYPOINTS);
        }

        JsonArray waypoints = waypointElement.getAsJsonArray();
        if (waypoints.size() > MAX_WAYPOINTS) {
            throw new CodecException(FailureReason.TOO_MANY_WAYPOINTS);
        }
        ArrayList<JsonObject> envelopes = new ArrayList<>(waypoints.size());
        ArrayList<String> ids = new ArrayList<>(waypoints.size());
        Set<String> seen = new HashSet<>();
        Set<String> farmConflicts = EllieGPSStore.farmConflictIds(waypoints);
        int untrustedFarmEntries = 0;
        int untrustedFarmChars = 0;
        for (JsonElement element : waypoints) {
            if (element == null || !element.isJsonObject()) {
                throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
            }
            JsonObject envelope = element.getAsJsonObject();
            boolean farmLike = isFarmLike(envelope);
            String id = requiredString(envelope, "id");
            boolean duplicate = id != null && !id.isBlank() && (!seen.add(id) || farmConflicts.contains(id));
            farmLike |= farmConflicts.contains(id);
            if (!farmLike && (id == null || id.isBlank() || duplicate)) {
                throw new CodecException(duplicate ? FailureReason.DUPLICATE_WAYPOINT_ID
                        : FailureReason.MALFORMED_WAYPOINT);
            }
            boolean quarantined = duplicate || id == null || id.isBlank();
            try {
                validateEnvelope(envelope);
            } catch (CodecException invalid) {
                if (!farmLike || (invalid.reason() != FailureReason.MALFORMED_WAYPOINT
                        && invalid.reason() != FailureReason.INVALID_KNOWN_PAYLOAD)) throw invalid;
                quarantined = true;
            }
            if (farmLike && !EllieGPSStore.trustedFarmEnvelope(
                    envelope, WaypointRecord.fromJson(envelope))) {
                quarantined = true;
            }
            if (quarantined) {
                int length = envelope.toString().length();
                if (++untrustedFarmEntries > MAX_UNTRUSTED_FARM_ENTRIES
                        || length > MAX_UNTRUSTED_FARM_CHARS - untrustedFarmChars) {
                    throw new CodecException(FailureReason.TOO_MANY_WAYPOINTS);
                }
                untrustedFarmChars += length;
                if (duplicate || id == null || id.isBlank()) {
                    String fingerprint = EllieGPSMigrationDocument.sha256(
                            envelope.toString().getBytes(StandardCharsets.UTF_8));
                    String synthetic = "\0farm-quarantine:" + fingerprint;
                    int ordinal = 1;
                    while (!seen.add(synthetic + ":" + ordinal)) ordinal++;
                    id = synthetic + ":" + ordinal;
                }
            }
            envelopes.add(envelope);
            ids.add(id);
        }
        return new EllieGPSMigrationDocument(
                bytes,
                EllieGPSMigrationDocument.sha256(bytes),
                root,
                rootVersion,
                envelopes,
                ids);
    }

    public EllieGPSMigrationDocument decodeUtf8(String utf8) throws CodecException {
        return decode(EllieGPSMigrationDocument.utf8(utf8));
    }

    /** Encodes a merged raw root; waypoint envelopes are never converted through POJOs. */
    public byte[] encode(JsonObject root) {
        if (root == null) {
            throw new IllegalArgumentException("root is required");
        }
        return ENCODER.toJson(root).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonElement parseValue(JsonReader reader, int depth) throws IOException, CodecException {
        if (depth > MAX_JSON_DEPTH) {
            throw new CodecException(FailureReason.INVALID_JSON);
        }
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> parseObject(reader, depth + 1);
            case BEGIN_ARRAY -> parseArray(reader, depth + 1);
            case STRING -> new JsonPrimitive(reader.nextString());
            case NUMBER -> new JsonPrimitive(new LazilyParsedNumber(reader.nextString()));
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new CodecException(FailureReason.INVALID_JSON);
        };
    }

    private static JsonObject parseObject(JsonReader reader, int depth) throws IOException, CodecException {
        JsonObject object = new JsonObject();
        Set<String> names = new HashSet<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if (!names.add(name)) {
                throw new CodecException(FailureReason.DUPLICATE_MEMBER);
            }
            object.add(name, parseValue(reader, depth));
        }
        reader.endObject();
        return object;
    }

    private static JsonArray parseArray(JsonReader reader, int depth) throws IOException, CodecException {
        JsonArray array = new JsonArray();
        reader.beginArray();
        while (reader.hasNext()) {
            array.add(parseValue(reader, depth));
        }
        reader.endArray();
        return array;
    }

    private static int requiredInteger(JsonObject object, String field, FailureReason missing)
            throws CodecException {
        JsonElement value = object.get(field);
        if (value == null || !isStrictInteger(value)) {
            throw new CodecException(missing);
        }
        try {
            return Integer.parseInt(value.getAsString());
        } catch (RuntimeException invalid) {
            throw new CodecException(missing, invalid);
        }
    }

    private static String requiredString(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        return value.getAsString();
    }

    private static boolean isFarmLike(JsonObject envelope) {
        String type = requiredString(envelope, "type");
        if (WaypointTypes.FARM.equals(type)) return true;
        JsonElement data = envelope.get("data");
        if (data == null || !data.isJsonObject()) return false;
        return FarmWaypointData.SUGAR_CANE_KIND.equals(requiredString(data.getAsJsonObject(), "kind"));
    }

    /** Validates the common schema-v1 envelope without regenerating or normalizing it. */
    private static void validateEnvelope(JsonObject envelope) throws CodecException {
        if (requiredInteger(envelope, "schemaVersion", FailureReason.MALFORMED_WAYPOINT)
                != WaypointRecord.WAYPOINT_SCHEMA_VERSION) {
            throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
        }
        String type = requiredString(envelope, "type");
        String dimension = requiredString(envelope, "dimension");
        JsonElement pos = envelope.get("pos");
        if (type == null || type.isBlank() || dimension == null || dimension.isBlank()
                || pos == null || !pos.isJsonArray() || pos.getAsJsonArray().size() != 3) {
            throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
        }
        for (JsonElement coordinate : pos.getAsJsonArray()) {
            if (!isStrictInteger(coordinate)) {
                throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
            }
        }
        if (envelope.has("description") && requiredString(envelope, "description") == null) {
            throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
        }
        JsonElement keywords = envelope.get("keywords");
        if (keywords != null) {
            if (!keywords.isJsonArray() || keywords.getAsJsonArray().size() > 64) {
                throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
            }
            for (JsonElement keyword : keywords.getAsJsonArray()) {
                if (keyword == null || !keyword.isJsonPrimitive()
                        || !keyword.getAsJsonPrimitive().isString()
                        || keyword.getAsString().isBlank()
                        || keyword.getAsString().codePointCount(0, keyword.getAsString().length()) > 128) {
                    throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
                }
            }
        }
        if (envelope.has("origin") && requiredString(envelope, "origin") == null) {
            throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
        }
        JsonElement stale = envelope.get("stale");
        if (stale != null && (!stale.isJsonPrimitive() || !stale.getAsJsonPrimitive().isBoolean())) {
            throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
        }
        for (String field : List.of("createdGameTime", "updatedGameTime")) {
            JsonElement time = envelope.get(field);
            if (time != null && !isStrictInteger(time)) {
                throw new CodecException(FailureReason.MALFORMED_WAYPOINT);
            }
        }

        JsonElement data = envelope.get("data");
        if (WaypointTypes.INVENTORY.equals(type)) {
            if (data == null || !data.isJsonObject()) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
            validateInventoryData(data.getAsJsonObject());
        } else if (WaypointTypes.FARM.equals(type)) {
            if (data == null || !data.isJsonObject()) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
            try {
                // FarmWaypointData intentionally retains unsupported future data versions raw.
                FarmWaypointData.fromJson(data);
            } catch (RuntimeException invalid) {
                JsonElement version = data.getAsJsonObject().get("dataVersion");
                if (version == null || !isStrictInteger(version)
                        || !"3".equals(version.getAsString())) {
                    throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD, invalid);
                }
            }
        } else if (WaypointTypes.IN_PROGRESS_BUILD.equals(type)
                || WaypointTypes.MY_STRUCTURE.equals(type)) {
            if (data == null || !data.isJsonObject()) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
            try {
                StructureWaypointData.fromJson(data);
            } catch (RuntimeException invalid) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD, invalid);
            }
        }
    }

    private static void validateInventoryData(JsonObject data) throws CodecException {
        JsonElement secondary = data.get("secondaryPos");
        if (secondary != null && !secondary.isJsonNull()) {
            if (!secondary.isJsonArray() || secondary.getAsJsonArray().size() != 3) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
            for (JsonElement coordinate : secondary.getAsJsonArray()) {
                if (!isStrictInteger(coordinate)) {
                    throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
                }
            }
        }
        JsonElement containerKind = data.get("containerKind");
        if (containerKind != null && (!containerKind.isJsonPrimitive()
                || !containerKind.getAsJsonPrimitive().isString())) {
            throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
        }
        JsonElement snapshot = data.get("snapshot");
        if (snapshot != null && !snapshot.isJsonNull()) {
            if (!snapshot.isJsonObject()) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
            JsonObject object = snapshot.getAsJsonObject();
            for (String field : List.of("totalSlots", "emptySlots", "gameTime")) {
                JsonElement value = object.get(field);
                if (value != null && !isStrictInteger(value)) {
                    throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
                }
            }
            JsonElement items = object.get("items");
            if (items != null && !items.isJsonArray()) {
                throw new CodecException(FailureReason.INVALID_KNOWN_PAYLOAD);
            }
        }
    }

    private static boolean isStrictInteger(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isNumber()) {
            return false;
        }
        String raw = value.getAsString();
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        int start = raw.charAt(0) == '-' ? 1 : 0;
        if (start == raw.length()) {
            return false;
        }
        if (raw.charAt(start) == '0' && raw.length() - start > 1) {
            return false;
        }
        for (int i = start; i < raw.length(); i++) {
            if (!Character.isDigit(raw.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
