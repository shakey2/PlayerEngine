package com.player2.playerengine.agentic.elliegps;

import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import net.minecraft.core.BlockPos;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Focused deterministic checks for Lane A scope, handle, path, and lifecycle contracts. */
public final class EllieGPSRoutingSelfTest {
    private static final String OVERWORLD = "minecraft:overworld";

    private EllieGPSRoutingSelfTest() {}

    public static void runAll() throws Exception {
        defaultsToScopedAndCreatesOnFirstMutation();
        sameScopeSharesHandle();
        ownersAndCharactersAreIsolated();
        globalIsSharedOnlyWhenExplicit();
        missingIdentityFailsClosed();
        staleLeaseRejectsEveryOperation();
        pathsAreContainmentSafeAndLegacyGlobalIsUnchanged();
    }

    public static void defaultsToScopedAndCreatesOnFirstMutation() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-default");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSRouter router = new EllieGPSRouter(runtime);
            EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000001"), "alpha");
            EllieGPSRouter.RouteResult route = router.resolveScope(scope);
            assertTrue(route.available(), "default scoped route unavailable");
            assertTrue(!Files.exists(route.access().location().authoritativeFile()),
                    "read-only scope materialized an empty waypoints file");
            route.access().upsert(record(1, "first"));
            assertTrue(Files.exists(route.access().location().authoritativeFile()),
                    "first mutation did not create scoped waypoints file");
        } finally {
            runtime.close();
            deleteTree(root);
        }
    }

    public static void sameScopeSharesHandle() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-share");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000002"), "alpha");
            EllieGPSAccess first = runtime.registry().getOrLoad(scope);
            EllieGPSAccess second = runtime.registry().getOrLoad(scope);
            assertTrue(first == second, "same scope did not return the cached live handle");
        } finally {
            runtime.close();
            deleteTree(root);
        }
    }

    public static void ownersAndCharactersAreIsolated() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-isolate");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSStorageScope ownerA = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000003"), "alpha");
            EllieGPSStorageScope ownerB = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000004"), "alpha");
            EllieGPSStorageScope characterB = EllieGPSStorageScope.scoped(
                    ownerA.ownerUuid(), "beta");
            EllieGPSAccess a = runtime.registry().getOrLoad(ownerA);
            EllieGPSAccess b = runtime.registry().getOrLoad(ownerB);
            EllieGPSAccess c = runtime.registry().getOrLoad(characterB);
            a.upsert(record(3, "owner-a"));
            assertTrue(b.recordCount() == 0, "different owner observed another scope");
            assertTrue(c.recordCount() == 0, "different character observed another scope");
            assertTrue(!a.location().authoritativeFile().equals(b.location().authoritativeFile()),
                    "different owners share an authoritative path");
            assertTrue(!a.location().indexDirectory().equals(b.location().indexDirectory()),
                    "different owners share an index path");
        } finally {
            runtime.close();
            deleteTree(root);
        }
    }

    public static void globalIsSharedOnlyWhenExplicit() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-global");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        AtomicBoolean scoped = new AtomicBoolean(false);
        try {
            EllieGPSRouter router = new EllieGPSRouter(runtime, () -> scoped.get());
            EllieGPSRouter.RouteResult global = router.resolve(null);
            assertTrue(global.available() && global.access().isGlobal(),
                    "explicit global mode did not resolve the global handle");
            global.access().upsert(record(4, "legacy"));
            scoped.set(true);
            EllieGPSRouter.RouteResult unavailable = router.resolve(null);
            assertTrue(unavailable.reason() == EllieGPSRouter.RouteReason.IDENTITY_UNAVAILABLE,
                    "scoped mode implicitly fell back to global without identity");
            assertTrue(runtime.registry().global().recordCount() == 1,
                    "global handle lost its explicitly selected record");
        } finally {
            runtime.close();
            deleteTree(root);
        }
    }

    public static void missingIdentityFailsClosed() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-identity");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSRouter.RouteResult result = new EllieGPSRouter(runtime).resolve(null);
            assertTrue(result.reason() == EllieGPSRouter.RouteReason.IDENTITY_UNAVAILABLE,
                    "missing identity did not produce a typed unavailable result");
        } finally {
            runtime.close();
            deleteTree(root);
        }
    }

    public static void staleLeaseRejectsEveryOperation() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-stale");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        EllieGPSAccess access = runtime.registry().getOrLoad(EllieGPSStorageScope.scoped(
                UUID.fromString("00000000-0000-0000-0000-000000000005"), "alpha"));
        runtime.close();
        assertTrue(!access.isUsable(), "closed runtime left a lease usable");
        assertThrows(() -> access.recordCount(), "stale record-count access was accepted");
        assertThrows(() -> access.queryIndex("anything", 1), "stale index query was accepted");
        assertThrows(() -> access.upsert(record(5, "stale")), "stale mutation was accepted");
        deleteTree(root);
    }

    public static void pathsAreContainmentSafeAndLegacyGlobalIsUnchanged() throws Exception {
        Path root = Files.createTempDirectory("elliegps-routing-paths");
        try {
            EllieGPSStorageLocation global = Player2NpcPersistencePaths.ellieGpsStorageLocation(
                    root, EllieGPSStorageScope.global());
            assertTrue(global.authoritativeFile().equals(
                            Player2NpcPersistencePaths.ellieGpsWaypointsFile(root).toAbsolutePath().normalize()),
                    "global authoritative path changed");
            EllieGPSStorageScope scoped = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000006"), "safe-character");
            EllieGPSStorageLocation location = Player2NpcPersistencePaths.ellieGpsStorageLocation(root, scoped);
            assertTrue(location.authoritativeFile().toString().contains("owners"),
                    "scoped location is not under owners root");
            assertTrue(Player2NpcPersistencePaths.ellieGpsMigrationReceiptFile(root).toString()
                            .endsWith("migrations" + java.io.File.separator + "elliegps-owner-character-v1.json"),
                    "migration receipt path is not world-local");
        } finally {
            deleteTree(root);
        }
    }

    private static WaypointRecord record(int x, String description) {
        WaypointRecord record = new WaypointRecord();
        BlockPos pos = new BlockPos(x, 64, x);
        record.id = WaypointRecord.idFor(OVERWORLD, pos);
        record.type = WaypointTypes.INVENTORY;
        record.dimension = OVERWORLD;
        record.pos = new int[]{x, 64, x};
        record.description = description;
        record.keywords = List.of("storage");
        record.origin = WaypointRecord.ORIGIN_EXPLICIT_CREATE;
        record.data = new InventoryWaypointData(null, "chest", null);
        return record;
    }

    private static void assertThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted((left, right) -> right.compareTo(left)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // Temp-fixture cleanup is best effort and never part of a model-facing surface.
                }
            });
        }
    }
}
