package com.player2.playerengine.agentic.elliegps;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.state.CompanionCharacterId;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Temp-root migration matrix checks; never touches a live world or test bed. */
public final class EllieGPSMigrationSelfTest {
    private static final UUID OWNER_A = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OWNER_B = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private EllieGPSMigrationSelfTest() {
    }

    public static void runAll() throws Exception {
        fansOutAllRecordsToEveryExistingScope();
        missingSourceAndZeroIdentityCompleteOnce();
        receiptIsWorldLocalAndPreventsRerun();
        laterIdentityStartsEmpty();
        partialFailureRetryConvergesTargetWins();
        preparedOutputCrashIsRecovered();
        sourceChangedAfterPartialWriteRestoresBaselineAndRecopies();
        changedPartialTargetBlocksRollback();
        corruptTargetAndSourceRemainInPlace();
        enumerationRejectsInvalidAndEscapingPaths();
        sourceRaceAndAtomicFailureWriteNoReceipt();
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("EllieGPSMigrationSelfTest: all checks passed");
    }

    public static void fansOutAllRecordsToEveryExistingScope() throws Exception {
        Path root = temp("elliegps-migration-fanout");
        try {
            createIdentity(root, OWNER_A, "alpha");
            createIdentity(root, OWNER_B, "beta");
            byte[] source = sourceBytes("one", "two");
            writeSource(root, source);
            EllieGPSMigrationResult result = new EllieGPSMigrationService().migrate(root);
            assertTrue(result.successful(), "fan-out migration failed");
            for (EllieGPSMigrationPathPolicy.Identity identity :
                    EllieGPSMigrationPathPolicy.enumerate(root)) {
                Path target = identity.location().authoritativeFile();
                assertTrue(Files.exists(target), "eligible target missing");
                assertArrayEquals(source, Files.readAllBytes(target),
                        "absent target did not receive exact source bytes");
            }
            assertTrue(!Files.exists(identityIndex(root, OWNER_A, "alpha")),
                    "migration copied a derived index");
            assertArrayEquals(source, Files.readAllBytes(globalSource(root)),
                    "global source changed during fan-out");
        } finally {
            delete(root);
        }
    }

    public static void missingSourceAndZeroIdentityCompleteOnce() throws Exception {
        Path root = temp("elliegps-migration-empty");
        try {
            EllieGPSMigrationService service = new EllieGPSMigrationService();
            EllieGPSMigrationResult first = service.migrate(root);
            EllieGPSMigrationResult second = service.migrate(root);
            assertTrue(first.successful() && second.status() == EllieGPSMigrationResult.Status.RECEIPT_PRESENT,
                    "missing source did not complete exactly once");
            assertTrue(Files.exists(receipt(root)), "missing-source receipt missing");
        } finally {
            delete(root);
        }
    }

    public static void receiptIsWorldLocalAndPreventsRerun() throws Exception {
        Path first = temp("elliegps-migration-world-a");
        Path second = temp("elliegps-migration-world-b");
        try {
            createIdentity(first, OWNER_A, "alpha");
            createIdentity(second, OWNER_A, "alpha");
            writeSource(first, sourceBytes("one"));
            writeSource(second, sourceBytes("two"));
            EllieGPSMigrationService service = new EllieGPSMigrationService();
            assertTrue(service.migrate(first).successful(), "world A migration failed");
            assertTrue(service.migrate(second).successful(), "world B migration failed");
            assertTrue(service.migrate(first).status() == EllieGPSMigrationResult.Status.RECEIPT_PRESENT,
                    "valid receipt did not suppress rerun");
            assertTrue(!java.util.Arrays.equals(
                    Files.readAllBytes(scopedTarget(first, OWNER_A, "alpha")),
                    Files.readAllBytes(scopedTarget(second, OWNER_A, "alpha"))),
                    "world-local receipts crossed saves");
        } finally {
            delete(first);
            delete(second);
        }
    }

    public static void laterIdentityStartsEmpty() throws Exception {
        Path root = temp("elliegps-migration-late-identity");
        try {
            createIdentity(root, OWNER_A, "alpha");
            writeSource(root, sourceBytes("one"));
            EllieGPSMigrationService service = new EllieGPSMigrationService();
            assertTrue(service.migrate(root).successful(), "initial migration failed");
            createIdentity(root, OWNER_B, "late");
            assertTrue(service.migrate(root).status() == EllieGPSMigrationResult.Status.RECEIPT_PRESENT,
                    "receipt did not suppress late migration");
            assertTrue(!Files.exists(scopedTarget(root, OWNER_B, "late")),
                    "post-receipt identity received a late seed");
        } finally {
            delete(root);
        }
    }

    public static void partialFailureRetryConvergesTargetWins() throws Exception {
        Path root = temp("elliegps-migration-retry");
        try {
            createIdentity(root, OWNER_A, "alpha");
            createIdentity(root, OWNER_B, "beta");
            byte[] source = sourceBytes("one", "two");
            writeSource(root, source);
            AtomicInteger targetWrites = new AtomicInteger();
            EllieGPSMigrationAtomicFiles.Writer failing = (target, bytes) -> {
                if (target.getFileName().toString().equals("waypoints.json")
                        && target.toString().contains("owners")
                        && targetWrites.incrementAndGet() > 1) {
                    throw new java.io.IOException("injected");
                }
                EllieGPSMigrationAtomicFiles.writeAtomically(target, bytes);
            };
            EllieGPSMigrationResult first = new EllieGPSMigrationService(failing).migrate(root);
            assertTrue(!first.successful() && !Files.exists(receipt(root)),
                    "partial failure wrote a receipt");
            Path editedTarget = scopedTarget(root, OWNER_A, "alpha");
            Files.write(editedTarget, independentTargetBytes());
            EllieGPSMigrationResult retry = new EllieGPSMigrationService().migrate(root);
            assertTrue(retry.successful(), "same-source retry did not converge");
            JsonObject merged = JsonParser.parseString(
                    new String(Files.readAllBytes(editedTarget), StandardCharsets.UTF_8)).getAsJsonObject();
            assertTrue(merged.get("independentRoot").getAsBoolean(),
                    "independently edited target root was not retained");
            assertTrue(merged.getAsJsonArray("waypoints").get(0).getAsJsonObject()
                            .getAsJsonObject("data").get("independent").getAsBoolean(),
                    "independently edited target waypoint was not retained");
            assertArrayEquals(source, Files.readAllBytes(scopedTarget(root, OWNER_B, "beta")),
                    "failed target did not converge");
        } finally {
            delete(root);
        }
    }

    public static void preparedOutputCrashIsRecovered() throws Exception {
        Path root = temp("elliegps-migration-prepared");
        try {
            createIdentity(root, OWNER_A, "alpha");
            writeSource(root, sourceBytes("one"));
            AtomicBoolean crash = new AtomicBoolean(true);
            EllieGPSMigrationService.Hooks hooks = new EllieGPSMigrationService.Hooks() {
                @Override
                public void afterTargetReplaceBeforeJournal(Path target) {
                    if (crash.getAndSet(false)) throw new IllegalStateException("crash");
                }
            };
            EllieGPSMigrationResult first = new EllieGPSMigrationService(
                    EllieGPSMigrationAtomicFiles.productionWriter(), System::currentTimeMillis, hooks).migrate(root);
            assertTrue(!first.successful() && !Files.exists(receipt(root)),
                    "prepared crash unexpectedly completed");
            assertTrue(new EllieGPSMigrationService().migrate(root).successful(),
                    "prepared output was not recognized on retry");
        } finally {
            delete(root);
        }
    }

    public static void sourceChangedAfterPartialWriteRestoresBaselineAndRecopies() throws Exception {
        Path root = temp("elliegps-migration-source-change");
        try {
            createIdentity(root, OWNER_A, "alpha");
            createIdentity(root, OWNER_B, "beta");
            byte[] firstSource = sourceBytes("one");
            byte[] secondSource = sourceBytes("two");
            writeSource(root, firstSource);
            AtomicInteger targetWrites = new AtomicInteger();
            EllieGPSMigrationAtomicFiles.Writer failing = (target, bytes) -> {
                if (target.getFileName().toString().equals("waypoints.json")
                        && target.toString().contains("owners")
                        && targetWrites.incrementAndGet() > 1) {
                    throw new java.io.IOException("injected");
                }
                EllieGPSMigrationAtomicFiles.writeAtomically(target, bytes);
            };
            new EllieGPSMigrationService(failing).migrate(root);
            writeSource(root, secondSource);
            EllieGPSMigrationResult retry = new EllieGPSMigrationService().migrate(root);
            assertTrue(retry.successful(), "source-changed retry did not restart");
            assertArrayEquals(secondSource, Files.readAllBytes(scopedTarget(root, OWNER_A, "alpha")),
                    "source-changed retry did not recopy current source");
            assertArrayEquals(secondSource, Files.readAllBytes(scopedTarget(root, OWNER_B, "beta")),
                    "source-changed retry did not fan out current source");
        } finally {
            delete(root);
        }
    }

    public static void changedPartialTargetBlocksRollback() throws Exception {
        Path root = temp("elliegps-migration-target-edit");
        try {
            createIdentity(root, OWNER_A, "alpha");
            createIdentity(root, OWNER_B, "beta");
            byte[] firstSource = sourceBytes("one");
            writeSource(root, firstSource);
            AtomicInteger targetWrites = new AtomicInteger();
            EllieGPSMigrationAtomicFiles.Writer failing = (target, bytes) -> {
                if (target.getFileName().toString().equals("waypoints.json")
                        && target.toString().contains("owners")
                        && targetWrites.incrementAndGet() > 1) {
                    throw new java.io.IOException("injected");
                }
                EllieGPSMigrationAtomicFiles.writeAtomically(target, bytes);
            };
            new EllieGPSMigrationService(failing).migrate(root);
            Path changed = scopedTarget(root, OWNER_A, "alpha");
            byte[] independent = sourceBytes("independent");
            Files.write(changed, independent);
            writeSource(root, sourceBytes("new-source"));
            EllieGPSMigrationResult retry = new EllieGPSMigrationService().migrate(root);
            assertTrue(retry.failureReason() == EllieGPSMigrationResult.FailureReason.PARTIAL_TARGET_CHANGED,
                    "independent partial target edit did not block rollback");
            assertArrayEquals(independent, Files.readAllBytes(changed),
                    "independent partial target was overwritten");
            assertTrue(!Files.exists(receipt(root)), "blocked rollback wrote a receipt");
        } finally {
            delete(root);
        }
    }

    public static void corruptTargetAndSourceRemainInPlace() throws Exception {
        Path root = temp("elliegps-migration-corrupt");
        try {
            createIdentity(root, OWNER_A, "alpha");
            byte[] source = sourceBytes("one");
            writeSource(root, source);
            Path target = scopedTarget(root, OWNER_A, "alpha");
            Files.createDirectories(target.getParent());
            byte[] corrupt = "not-json".getBytes(StandardCharsets.UTF_8);
            Files.write(target, corrupt);
            EllieGPSMigrationResult result = new EllieGPSMigrationService().migrate(root);
            assertTrue(result.failureReason() == EllieGPSMigrationResult.FailureReason.TARGET_SCHEMA_INVALID,
                    "corrupt target did not fail typed");
            assertArrayEquals(corrupt, Files.readAllBytes(target), "corrupt target was quarantined/rewritten");
            assertArrayEquals(source, Files.readAllBytes(globalSource(root)), "source changed on corrupt target");
            assertTrue(!Files.exists(receipt(root)), "corrupt target wrote a receipt");
        } finally {
            delete(root);
        }
    }

    public static void enumerationRejectsInvalidAndEscapingPaths() throws Exception {
        Path root = temp("elliegps-migration-enumeration");
        try {
            Path owners = Player2NpcPersistencePaths.ownersRoot(root);
            Files.createDirectories(owners);
            Files.createDirectories(owners.resolve("not-a-uuid").resolve("alpha"));
            Files.createDirectories(owners.resolve(OWNER_A.toString()).resolve("../escape"));
            createIdentity(root, OWNER_A, "valid");
            List<EllieGPSMigrationPathPolicy.Identity> identities =
                    EllieGPSMigrationPathPolicy.enumerate(root);
            assertEquals(1, identities.size(), "invalid/escaping directory was enumerated");
            assertEquals("valid", identities.get(0).characterId().value(), "wrong identity enumerated");
        } finally {
            delete(root);
        }
    }

    public static void sourceRaceAndAtomicFailureWriteNoReceipt() throws Exception {
        Path root = temp("elliegps-migration-race");
        try {
            createIdentity(root, OWNER_A, "alpha");
            byte[] source = sourceBytes("one");
            writeSource(root, source);
            AtomicBoolean raced = new AtomicBoolean();
            EllieGPSMigrationService.Hooks hooks = new EllieGPSMigrationService.Hooks() {
                @Override
                public void afterTargetReplaceBeforeJournal(Path target) {
                    if (raced.compareAndSet(false, true)) {
                        try {
                            writeSource(root, sourceBytes("raced"));
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                    }
                }
            };
            EllieGPSMigrationResult race = new EllieGPSMigrationService(
                    EllieGPSMigrationAtomicFiles.productionWriter(), System::currentTimeMillis, hooks).migrate(root);
            assertTrue(race.failureReason() == EllieGPSMigrationResult.FailureReason.SOURCE_CHANGED,
                    "source race did not fail closed");
            assertTrue(!Files.exists(receipt(root)), "source race wrote a receipt");

            Path second = temp("elliegps-migration-atomic-failure");
            try {
                createIdentity(second, OWNER_A, "alpha");
                writeSource(second, sourceBytes("one"));
                EllieGPSMigrationAtomicFiles.Writer failWriter = (target, bytes) -> {
                    if (target.getFileName().toString().equals("waypoints.json")
                            && target.toString().contains("owners")) {
                        throw new java.io.IOException("injected");
                    }
                    EllieGPSMigrationAtomicFiles.writeAtomically(target, bytes);
                };
                EllieGPSMigrationResult failed = new EllieGPSMigrationService(failWriter).migrate(second);
                assertTrue(failed.failureReason() == EllieGPSMigrationResult.FailureReason.ATOMIC_WRITE_FAILED,
                        "atomic target failure was not typed");
                assertTrue(!Files.exists(receipt(second)), "atomic target failure wrote receipt");
                assertTrue(!Files.exists(scopedTarget(second, OWNER_A, "alpha")),
                        "atomic target failure left a partial target");
            } finally {
                delete(second);
            }
        } finally {
            delete(root);
        }
    }

    private static byte[] sourceBytes(String... ids) {
        StringBuilder json = new StringBuilder("{\"schemaVersion\":1,\"futureRoot\":{\"keep\":true},\"waypoints\":[");
        for (int i = 0; i < ids.length; i++) {
            if (i > 0) json.append(',');
            json.append("{\"schemaVersion\":1,\"id\":\"").append(ids[i])
                    .append("\",\"type\":\"future\",\"dimension\":\"minecraft:overworld\",\"pos\":[")
                    .append(i + 1).append(",64,0],\"data\":{\"id\":\"").append(ids[i]).append("\"}}");
        }
        return json.append("]}").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] independentTargetBytes() {
        return ("{\"schemaVersion\":1,\"independentRoot\":true,\"waypoints\":["
                + "{\"schemaVersion\":1,\"id\":\"one\",\"type\":\"future\","
                + "\"dimension\":\"minecraft:overworld\",\"pos\":[99,64,0],"
                + "\"data\":{\"id\":\"one\",\"independent\":true}},"
                + "{\"schemaVersion\":1,\"id\":\"two\",\"type\":\"future\","
                + "\"dimension\":\"minecraft:overworld\",\"pos\":[100,64,0],"
                + "\"data\":{\"id\":\"two\",\"independent\":true}}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static void createIdentity(Path root, UUID owner, String character) throws Exception {
        Path ownerDirectory = Player2NpcPersistencePaths.ownersRoot(root).resolve(owner.toString());
        Files.createDirectories(ownerDirectory);
        Path characterDirectory = Player2NpcPersistencePaths.characterDirectory(
                root, owner, CompanionCharacterId.of(character));
        Files.createDirectories(characterDirectory);
    }

    private static void writeSource(Path root, byte[] bytes) throws Exception {
        Path source = globalSource(root);
        Files.createDirectories(source.getParent());
        Files.write(source, bytes);
    }

    private static Path globalSource(Path root) {
        return Player2NpcPersistencePaths.ellieGpsWaypointsFile(root);
    }

    private static Path receipt(Path root) {
        return Player2NpcPersistencePaths.ellieGpsMigrationReceiptFile(root);
    }

    private static Path scopedTarget(Path root, UUID owner, String character) {
        return Player2NpcPersistencePaths.ellieGpsScopedWaypointsFile(
                root, owner, CompanionCharacterId.of(character));
    }

    private static Path identityIndex(Path root, UUID owner, String character) {
        return Player2NpcPersistencePaths.ellieGpsScopedIndexDir(
                root, owner, CompanionCharacterId.of(character));
    }

    private static Path temp(String prefix) throws Exception {
        return Files.createTempDirectory(prefix);
    }

    private static void delete(Path root) throws Exception {
        EllieGPSMigrationAtomicFiles.deleteTree(root);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual, String message) {
        if (!java.util.Arrays.equals(expected, actual)) throw new AssertionError(message);
    }
}
