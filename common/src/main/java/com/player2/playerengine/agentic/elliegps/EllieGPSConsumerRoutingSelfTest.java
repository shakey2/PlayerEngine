package com.player2.playerengine.agentic.elliegps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Focused consumer-facing checks: capture one lease, use it, and fail closed after shutdown. */
public final class EllieGPSConsumerRoutingSelfTest {
    private EllieGPSConsumerRoutingSelfTest() {
    }

    public static void runAll() throws Exception {
        Path root = Files.createTempDirectory("elliegps-consumer-routing");
        EllieGPSRuntimeState runtime = new EllieGPSRuntimeState(root);
        try {
            EllieGPSStorageScope scope = EllieGPSStorageScope.scoped(
                    UUID.fromString("00000000-0000-0000-0000-000000000021"),
                    "consumer-routing");
            EllieGPSAccess captured = runtime.registry().getOrLoad(scope);
            require(captured.scope().equals(scope), "captured lease changed scope");
            require(captured.isUsable(), "fresh consumer lease is unusable");
            runtime.close();
            require(!captured.isUsable(), "closed runtime left consumer lease usable");
            expectFailure(captured::recordCount);
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("EllieGPSConsumerRoutingSelfTest: all checks passed");
    }

    private static void expectFailure(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError("stale consumer lease was accepted");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException failure) {
                    throw new RuntimeException(failure);
                }
            });
        }
    }
}
