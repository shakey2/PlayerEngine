package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, raw representation of one validated EllieGPS migration document.
 *
 * <p>This type deliberately does not expose {@link WaypointRecord} values.  A migration is a
 * lossless copy operation, so every root and waypoint member (including members unknown to this
 * build) remains in the retained Gson tree.</p>
 */
public final class EllieGPSMigrationDocument {
    private final byte[] sourceBytes;
    private final String sourceHash;
    private final JsonObject root;
    private final int schemaVersion;
    private final List<JsonObject> waypointEnvelopes;
    private final List<String> waypointIds;
    private final Map<String, JsonObject> waypointsById;

    EllieGPSMigrationDocument(
            byte[] sourceBytes,
            String sourceHash,
            JsonObject root,
            int schemaVersion,
            List<JsonObject> waypointEnvelopes,
            List<String> waypointIds) {
        this.sourceBytes = sourceBytes == null ? null : sourceBytes.clone();
        this.sourceHash = sourceHash;
        this.root = Objects.requireNonNull(root, "root").deepCopy();
        this.schemaVersion = schemaVersion;

        ArrayList<JsonObject> envelopes = new ArrayList<>();
        LinkedHashMap<String, JsonObject> byId = new LinkedHashMap<>();
        for (int i = 0; i < waypointEnvelopes.size(); i++) {
            JsonObject envelope = Objects.requireNonNull(waypointEnvelopes.get(i), "waypoint envelope")
                    .deepCopy();
            String id = Objects.requireNonNull(waypointIds.get(i), "waypoint id");
            envelopes.add(envelope);
            byId.put(id, envelope.deepCopy());
        }
        this.waypointEnvelopes = List.copyOf(envelopes);
        this.waypointIds = List.copyOf(waypointIds);
        this.waypointsById = Collections.unmodifiableMap(byId);
    }

    /** Returns a canonical empty source document used when the global file is absent. */
    public static EllieGPSMigrationDocument absent() {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", WaypointRecord.WAYPOINT_SCHEMA_VERSION);
        root.add("waypoints", new JsonArray());
        return new EllieGPSMigrationDocument(null, null, root,
                WaypointRecord.WAYPOINT_SCHEMA_VERSION, List.of(), List.of());
    }

    public boolean sourcePresent() {
        return sourceBytes != null;
    }

    /** Alias useful to lifecycle callers that distinguish absent from present source files. */
    public boolean isAbsent() {
        return !sourcePresent();
    }

    /** Returns the exact source bytes, or {@code null} for the canonical absent document. */
    public byte[] sourceBytes() {
        return sourceBytes == null ? null : sourceBytes.clone();
    }

    /** SHA-256 of exact source bytes, or {@code null} when the source was absent. */
    public String sourceHash() {
        return sourceHash;
    }

    /** Returns a defensive raw root copy. */
    public JsonObject root() {
        return root.deepCopy();
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public int waypointCount() {
        return waypointEnvelopes.size();
    }

    /** Returns defensive copies in original array order. */
    public List<JsonObject> waypointEnvelopes() {
        ArrayList<JsonObject> copies = new ArrayList<>(waypointEnvelopes.size());
        for (JsonObject envelope : waypointEnvelopes) {
            copies.add(envelope.deepCopy());
        }
        return List.copyOf(copies);
    }

    public List<String> waypointIds() {
        return waypointIds;
    }

    /** Returns one defensive envelope copy by stable waypoint ID. */
    public JsonObject waypoint(String id) {
        JsonObject envelope = waypointsById.get(id);
        return envelope == null ? null : envelope.deepCopy();
    }

    /**
     * Produces the target-wins raw merge required by the migration contract.
     * Target array order is retained; source records missing from target are appended in source
     * order.  Root extras begin with source members and overlay target members, while the equal
     * supported schema version remains the source version.
     */
    public JsonObject mergeTargetWins(EllieGPSMigrationDocument target) {
        Objects.requireNonNull(target, "target");
        if (schemaVersion != target.schemaVersion) {
            throw new IllegalArgumentException("SCHEMA_MISMATCH");
        }

        JsonObject mergedRoot = root.deepCopy();
        for (Map.Entry<String, JsonElement> entry : target.root.entrySet()) {
            if (!"schemaVersion".equals(entry.getKey()) && !"waypoints".equals(entry.getKey())) {
                mergedRoot.add(entry.getKey(), entry.getValue().deepCopy());
            }
        }
        mergedRoot.addProperty("schemaVersion", schemaVersion);

        JsonArray mergedWaypoints = new JsonArray();
        for (JsonObject targetEnvelope : target.waypointEnvelopes) {
            mergedWaypoints.add(targetEnvelope.deepCopy());
        }
        for (int i = 0; i < waypointEnvelopes.size(); i++) {
            String id = waypointIds.get(i);
            if (!target.waypointsById.containsKey(id)) {
                mergedWaypoints.add(waypointEnvelopes.get(i).deepCopy());
            }
        }
        mergedRoot.add("waypoints", mergedWaypoints);
        return mergedRoot;
    }

    /** Calculates SHA-256 for arbitrary bytes using the migration's lower-case hex format. */
    public static String sha256(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** UTF-8 bytes used by callers that need the exact source representation for a test fixture. */
    public static byte[] utf8(String source) {
        return Objects.requireNonNull(source, "source").getBytes(StandardCharsets.UTF_8);
    }
}
