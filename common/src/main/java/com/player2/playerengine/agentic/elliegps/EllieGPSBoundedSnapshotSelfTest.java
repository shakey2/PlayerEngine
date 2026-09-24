package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure regression checks for the pre-copy EllieGPS authoritative snapshot bound. */
public final class EllieGPSBoundedSnapshotSelfTest {
    private EllieGPSBoundedSnapshotSelfTest() {
    }

    public static void runAll() throws Exception {
        completeSnapshotsAreDefensive();
        oversizedSnapshotsRefuseBeforeCopying();
        unavailableAndInvalidRequestsFailClosed();
        quarantinedFarmSurvivesSaveReloadAndExplicitRepair();
        futureFarmPayloadSurvivesUnrelatedSaveAndReload();
        StructureWaypointServiceSelfTest.runAll();
    }

    private static void completeSnapshotsAreDefensive() {
        WaypointRecord sourceRecord = record("one", 4);
        Map<String, WaypointRecord> source = new LinkedHashMap<>();
        source.put(sourceRecord.id, sourceRecord);

        EllieGPSStore.BoundedSnapshot snapshot = EllieGPSStore.boundedSnapshot(source, 1);
        require(snapshot.available() && snapshot.complete() && snapshot.records().size() == 1,
                "a snapshot at the hard bound is available and complete");
        WaypointRecord copied = snapshot.records().get(0);
        require(copied != sourceRecord && copied.pos != sourceRecord.pos,
                "bounded snapshots defensively copy records and position arrays");
        sourceRecord.pos[0] = 99;
        require(copied.pos[0] == 4,
                "later authoritative-record mutation cannot alter a published snapshot");
        expectThrows(
                UnsupportedOperationException.class,
                () -> snapshot.records().add(record("two", 8)),
                "the published bounded record list is immutable");
    }

    private static void oversizedSnapshotsRefuseBeforeCopying() {
        Map<String, WaypointRecord> oversized = new LinkedHashMap<>();
        oversized.put("one", record("one", 1));
        oversized.put("poison-copy", null);

        EllieGPSStore.BoundedSnapshot snapshot =
                EllieGPSStore.boundedSnapshot(oversized, 1);
        require(snapshot.available() && !snapshot.complete() && snapshot.records().isEmpty(),
                "an oversized store is rejected as incomplete before any record copy");
    }

    private static void unavailableAndInvalidRequestsFailClosed() {
        EllieGPSStore.BoundedSnapshot unavailable =
                EllieGPSStore.boundedSnapshot(null, 1);
        require(!unavailable.available()
                        && !unavailable.complete()
                        && unavailable.records().isEmpty(),
                "an unavailable authoritative source exposes no records");
        expectThrows(
                IllegalArgumentException.class,
                () -> EllieGPSStore.boundedSnapshot(Map.of(), -1),
                "negative bounds are rejected");
    }

    private static void quarantinedFarmSurvivesSaveReloadAndExplicitRepair() throws Exception {
        Path directory = Files.createTempDirectory("elliegps-cane-quarantine-");
        Path file = directory.resolve("waypoints.json");
        EllieGPSStorageLocation location = new EllieGPSStorageLocation(
                EllieGPSStorageScope.global(), directory, file, directory.resolve("index"));
        String original = """
                {"schemaVersion":1,"waypoints":[
                  {"schemaVersion":1,"id":"minecraft:overworld|1,64,2","type":"farm",
                   "dimension":"minecraft:overworld","pos":[1,64,2],"data":
                    {"dataVersion":3,"kind":"sugar_cane_trench","direction":"SIDEWAYS",
                     "supportCount":18,"openSlots":18,"crops":[],
                     "plantingRestrictionItemId":"minecraft:sugar_cane"}},
                  {"schemaVersion":1,"type":"farm","dimension":"invalid dimension",
                   "pos":"unknown","data":{"dataVersion":3,"kind":"sugar_cane_trench"}},
                  {"schemaVersion":1,"id":"minecraft:overworld|4,64,5","type":"farm",
                   "dimension":"minecraft:overworld","pos":[4,64,5],"data":
                    {"dataVersion":2,"radius":4,"farmlandCount":80,"openSlots":80,"crops":[]}}
                ]}
                """;
        Files.writeString(file, original);
        EllieGPSStore first = testStore(location);
        first.load();
        require(first.hasUntrustedFarmQuarantine(), "untrusted anchor must quarantine");
        require(!first.boundedSnapshot(10).available(), "quarantine must make protection unavailable");
        require(first.all().size() == 2 && first.all().get(0).hasInvalidFarmData(),
                "valid-anchor malformed v3 and legacy farm must remain in store");
        long generation = first.mutationGeneration();
        WaypointRecord legacy = first.all().get(1);
        legacy.description = "ordinary farm refreshed";
        require(first.upsert(legacy).status() == WaypointMutationStatus.COMMITTED,
                "unrelated mutation should preserve quarantine");
        require(first.mutationGeneration() > generation, "authoritative mutation must advance generation");
        JsonObject saved = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        require(saved.getAsJsonArray("waypoints").size() == 3,
                "save lost the raw untrusted farm envelope");
        EllieGPSStore reloaded = testStore(location);
        reloaded.load();
        require(reloaded.hasUntrustedFarmQuarantine() && !reloaded.boundedSnapshot(10).available(),
                "restart silently cleared farm quarantine");
        JsonArray repaired = saved.getAsJsonArray("waypoints");
        repaired.remove(2); // Explicit operator removal of the exact raw untrusted entry.
        Files.writeString(file, saved.toString());
        EllieGPSStore afterRepair = testStore(location);
        afterRepair.load();
        require(!afterRepair.hasUntrustedFarmQuarantine() && afterRepair.boundedSnapshot(10).complete(),
                "explicit raw-entry repair did not restore bounded availability");
        require(afterRepair.all().size() == 2 && afterRepair.all().get(0).hasInvalidFarmData(),
                "repair lost unrelated valid-anchor records");
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    private static EllieGPSStore testStore(EllieGPSStorageLocation location) {
        WaypointIndexBackend index = new WaypointIndexBackend() {
            public boolean isHealthyFor(String token) { return true; }
            public WaypointIndexUpdateStatus synchronize(EllieGPSStore store) {
                return WaypointIndexUpdateStatus.INDEX_COMMITTED;
            }
            public List<com.player2.playerengine.retrieval.RetrievalHit> query(String query, int limit) {
                return List.of();
            }
        };
        return new EllieGPSStore(location, EllieGPSStore.productionPersistenceBackend(), index);
    }

    private static void futureFarmPayloadSurvivesUnrelatedSaveAndReload() throws Exception {
        Path directory = Files.createTempDirectory("elliegps-future-farm-");
        Path file = directory.resolve("waypoints.json");
        EllieGPSStorageLocation location = new EllieGPSStorageLocation(
                EllieGPSStorageScope.global(), directory, file, directory.resolve("index"));
        JsonObject original = JsonParser.parseString("""
                {"schemaVersion":1,"waypoints":[
                  {"schemaVersion":1,"id":"minecraft:overworld|1,64,2","type":"farm",
                   "dimension":"minecraft:overworld","pos":[1,64,2],"data":
                    {"dataVersion":4,"futureShape":{"keep":[1,2,3]}}},
                  {"schemaVersion":1,"id":"minecraft:overworld|4,64,5","type":"farm",
                   "dimension":"minecraft:overworld","pos":[4,64,5],"data":
                    {"dataVersion":2,"radius":4,"farmlandCount":80,"openSlots":80,"crops":[]}}
                ]}
                """).getAsJsonObject();
        Files.writeString(file, original.toString());
        EllieGPSStore first = testStore(location);
        first.load();
        WaypointRecord ordinary = first.all().get(1);
        ordinary.description = "updated ordinary farm";
        require(first.upsert(ordinary).status() == WaypointMutationStatus.COMMITTED,
                "unrelated farm update failed");
        EllieGPSStore reloaded = testStore(location);
        reloaded.load();
        WaypointRecord future = reloaded.all().get(0);
        require(future.farmData() != null && !future.farmData().isSupportedVersion(),
                "future farm was promoted to a usable version");
        require(future.toJson().getAsJsonObject().get("data").equals(
                original.getAsJsonArray("waypoints").get(0).getAsJsonObject().get("data")),
                "future farm raw payload changed across unrelated save and reload");
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    private static WaypointRecord record(String suffix, int x) {
        WaypointRecord record = new WaypointRecord();
        record.id = "minecraft:overworld|" + suffix;
        record.type = "bounded_snapshot_test";
        record.dimension = "minecraft:overworld";
        record.pos = new int[]{x, 64, 0};
        record.description = "bounded snapshot test";
        record.keywords = List.of();
        record.origin = "explicit_create";
        return record;
    }

    private static void expectThrows(
            Class<? extends RuntimeException> expected,
            Runnable action,
            String message) {
        try {
            action.run();
        } catch (RuntimeException actual) {
            if (expected.isInstance(actual)) {
                return;
            }
            throw actual;
        }
        throw new IllegalStateException(
                "EllieGPS bounded snapshot self-test failed: " + message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(
                    "EllieGPS bounded snapshot self-test failed: " + message);
        }
    }
}
