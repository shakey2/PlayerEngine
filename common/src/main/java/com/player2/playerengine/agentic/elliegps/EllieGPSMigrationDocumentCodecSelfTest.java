package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Focused lossless/duplicate/schema checks for the migration-only raw document codec. */
public final class EllieGPSMigrationDocumentCodecSelfTest {
    private EllieGPSMigrationDocumentCodecSelfTest() {
    }

    public static void runAll() throws Exception {
        absentTargetCopiesExactBytes();
        rawMergeIsTargetWinsAndOrdered();
        unknownRootsRecordsTypesAndDataSurvive();
        rejectsDuplicateMembersAndIds();
        rejectsMalformedRecords();
        retainsMalformedFarmPayloadAndUntrustedAnchor();
        rejectsUnsupportedAndMismatchedSchemas();
        StructureWaypointDataSelfTest.runAll();
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("EllieGPSMigrationDocumentCodecSelfTest: all checks passed");
    }

    public static void absentTargetCopiesExactBytes() throws Exception {
        String source = "{\n  \"schemaVersion\": 1,\n  \"futureRoot\": {\"keep\": true},\n"
                + "  \"waypoints\": [" + record("one", "unknown", "{\"future\":7}") + "]\n}\n";
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        EllieGPSMigrationDocument document = new EllieGPSMigrationDocumentCodec().decode(bytes);
        assertTrue(document.sourceBytes() != bytes, "document must clone source bytes");
        assertEquals(source, new String(document.sourceBytes(), StandardCharsets.UTF_8),
                "source bytes changed during decode");
        assertEquals(EllieGPSMigrationDocument.sha256(bytes), document.sourceHash(), "source hash mismatch");
    }

    public static void rawMergeIsTargetWinsAndOrdered() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        EllieGPSMigrationDocument source = codec.decodeUtf8("""
                {"schemaVersion":1,"sourceExtra":"source","waypoints":[
                  {"schemaVersion":1,"id":"a","type":"future","dimension":"minecraft:overworld","pos":[1,2,3],"data":{"from":"source"}},
                  {"schemaVersion":1,"id":"b","type":"future","dimension":"minecraft:overworld","pos":[4,5,6],"data":{"from":"source-b"}}
                ]}
                """);
        EllieGPSMigrationDocument target = codec.decodeUtf8("""
                {"schemaVersion":1,"targetExtra":"target","sourceExtra":"target-wins","waypoints":[
                  {"schemaVersion":1,"id":"b","type":"future","dimension":"minecraft:overworld","pos":[7,8,9],"targetField":true},
                  {"schemaVersion":1,"id":"c","type":"future","dimension":"minecraft:overworld","pos":[10,11,12],"data":{"target":true}}
                ]}
                """);
        JsonObject merged = source.mergeTargetWins(target);
        JsonArray waypoints = merged.getAsJsonArray("waypoints");
        assertEquals(3, waypoints.size(), "merge record count");
        assertEquals("b", waypoints.get(0).getAsJsonObject().get("id").getAsString(),
                "target order was not retained");
        assertEquals("c", waypoints.get(1).getAsJsonObject().get("id").getAsString(),
                "target order was not retained");
        assertEquals("a", waypoints.get(2).getAsJsonObject().get("id").getAsString(),
                "source missing record was not appended");
        assertTrue(merged.has("targetExtra") && "target-wins".equals(
                merged.get("sourceExtra").getAsString()), "target root extras did not win");
        assertTrue(waypoints.get(0).getAsJsonObject().has("targetField"),
                "target raw envelope was regenerated");
    }

    public static void unknownRootsRecordsTypesAndDataSurvive() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        EllieGPSMigrationDocument document = codec.decodeUtf8("""
                {"schemaVersion":1,"unknownRoot":{"nested":[1,{"x":true}]},"waypoints":[
                  {"schemaVersion":1,"id":"future-id","type":"future_type","dimension":"minecraft:the_nether",
                   "pos":[-1,70,22],"futureEnvelope":{"revision":4},"data":[{"future":true},null]}
                ]}
                """);
        JsonObject root = document.root();
        assertTrue(root.has("unknownRoot"), "unknown root member was lost");
        JsonObject envelope = document.waypoint("future-id");
        assertTrue(envelope != null && envelope.has("futureEnvelope"),
                "unknown envelope member was lost");
        assertTrue(envelope.get("data").isJsonArray(), "unknown data shape was normalized");
    }

    public static void rejectsDuplicateMembersAndIds() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        assertReason(codec, "{\"schemaVersion\":1,\"schemaVersion\":1,\"waypoints\":[]}",
                EllieGPSMigrationDocumentCodec.FailureReason.DUPLICATE_MEMBER);
        assertReason(codec, "{" + rootPrefix() + "\"waypoints\":["
                        + record("same", "future", "{}") + "," + record("same", "future", "{}") + "]}",
                EllieGPSMigrationDocumentCodec.FailureReason.DUPLICATE_WAYPOINT_ID);
    }

    public static void rejectsMalformedRecords() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        assertReason(codec, "{" + rootPrefix() + "\"waypoints\":[{\"schemaVersion\":1}]}",
                EllieGPSMigrationDocumentCodec.FailureReason.MALFORMED_WAYPOINT);
        assertReason(codec, "{" + rootPrefix() + "\"waypoints\":["
                        + "{\"schemaVersion\":1,\"id\":\"bad\",\"type\":\"inventory\","
                        + "\"dimension\":\"minecraft:overworld\",\"pos\":[1,2,3],\"data\":{\"secondaryPos\":\"bad\"}}]}",
                EllieGPSMigrationDocumentCodec.FailureReason.INVALID_KNOWN_PAYLOAD);
    }

    private static void retainsMalformedFarmPayloadAndUntrustedAnchor() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        EllieGPSMigrationDocument document = codec.decodeUtf8("""
                {"schemaVersion":1,"waypoints":[
                  {"schemaVersion":1,"id":"minecraft:overworld|1,64,2","type":"farm",
                   "dimension":"minecraft:overworld","pos":[1,64,2],"data":
                    {"dataVersion":3,"kind":"sugar_cane_trench","direction":"SIDEWAYS",
                     "supportCount":18,"openSlots":18,"crops":[],
                     "plantingRestrictionItemId":"minecraft:sugar_cane"}},
                  {"schemaVersion":1,"type":"farm","dimension":"invalid dimension",
                   "pos":"unknown","data":{"dataVersion":3,"kind":"sugar_cane_trench"}}
                ]}
                """);
        assertEquals(2, document.waypointCount(), "malformed farm migration count");
        JsonObject root = document.root();
        assertTrue(!root.getAsJsonArray("waypoints").get(1).getAsJsonObject().has("id"),
                "migration invented an ID in the raw untrusted envelope");
        JsonObject merged = document.mergeTargetWins(EllieGPSMigrationDocument.absent());
        assertEquals(root.getAsJsonArray("waypoints"), merged.getAsJsonArray("waypoints"),
                "migration merge lost or normalized quarantined farm data");
        EllieGPSMigrationDocument decoded = codec.decode(codec.encode(merged));
        assertEquals(root.getAsJsonArray("waypoints"), decoded.root().getAsJsonArray("waypoints"),
                "migration encode/decode lost quarantined farm data");
    }

    public static void rejectsUnsupportedAndMismatchedSchemas() throws Exception {
        EllieGPSMigrationDocumentCodec codec = new EllieGPSMigrationDocumentCodec();
        assertReason(codec, "{\"schemaVersion\":2,\"waypoints\":[]}",
                EllieGPSMigrationDocumentCodec.FailureReason.UNSUPPORTED_SOURCE_SCHEMA);
        EllieGPSMigrationDocument source = codec.decodeUtf8("{" + rootPrefix()
                + "\"waypoints\":[]}");
        JsonObject otherRoot = source.root();
        otherRoot.addProperty("schemaVersion", 2);
        EllieGPSMigrationDocument other = new EllieGPSMigrationDocument(
                null, null, otherRoot, 2, List.of(), List.of());
        assertThrows(() -> source.mergeTargetWins(other), "SCHEMA_MISMATCH");
    }

    private static String rootPrefix() {
        return "\"schemaVersion\":1,";
    }

    private static String record(String id, String type, String data) {
        return "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"type\":\"" + type
                + "\",\"dimension\":\"minecraft:overworld\",\"pos\":[1,2,3],\"data\":" + data + "}";
    }

    private static void assertReason(
            EllieGPSMigrationDocumentCodec codec,
            String json,
            EllieGPSMigrationDocumentCodec.FailureReason expected) throws Exception {
        try {
            codec.decodeUtf8(json);
            throw new AssertionError("expected " + expected);
        } catch (EllieGPSMigrationDocumentCodec.CodecException actual) {
            assertEquals(expected, actual.reason(), "wrong codec failure reason");
        }
    }

    private static void assertThrows(Runnable operation, String expectedToken) {
        try {
            operation.run();
            throw new AssertionError("expected " + expectedToken);
        } catch (IllegalArgumentException actual) {
            assertEquals(expectedToken, actual.getMessage(), "wrong merge failure token");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
        }
    }
}
