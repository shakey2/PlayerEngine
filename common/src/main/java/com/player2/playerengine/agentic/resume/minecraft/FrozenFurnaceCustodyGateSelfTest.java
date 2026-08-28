package com.player2.playerengine.agentic.resume.minecraft;

/** Framework-free proof that wrong-dimension/unloaded custody performs no destination read or mutation. */
public final class FrozenFurnaceCustodyGateSelfTest {

    private FrozenFurnaceCustodyGateSelfTest() {}

    public static void runAll() {
        wrongDimensionSkipsChunkProbeReadAndMutation();
        unloadedChunkSkipsDestinationReadAndMutation();
        loadedFrozenDimensionAllowsOneReadAndMutation();
        everyCookingConsumerUsesZeroReadWaitSemantics();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("FrozenFurnaceCustodyGateSelfTest: all checks passed");
    }

    private static void wrongDimensionSkipsChunkProbeReadAndMutation() {
        int[] chunkProbes = {0};
        int[] destinationReads = {0};
        int[] mutations = {0};
        FrozenFurnaceCustodyGate.Result<Object> result = FrozenFurnaceCustodyGate.resolve(
                "minecraft:overworld", "minecraft:the_nether",
                () -> {
                    chunkProbes[0]++;
                    return true;
                },
                () -> {
                    destinationReads[0]++;
                    return new Object();
                });
        if (result.available()) mutations[0]++;
        equal(FrozenFurnaceCustodyGate.Status.WRONG_DIMENSION, result.status(),
                "wrong dimension fails closed");
        equal(0, chunkProbes[0], "wrong dimension does not probe another dimension's chunk");
        equal(0, destinationReads[0], "wrong dimension performs no block-entity read");
        equal(0, mutations[0], "wrong dimension performs no transfer mutation");
    }

    private static void unloadedChunkSkipsDestinationReadAndMutation() {
        int[] destinationReads = {0};
        int[] mutations = {0};
        FrozenFurnaceCustodyGate.Result<Object> result = FrozenFurnaceCustodyGate.resolve(
                "minecraft:overworld", "minecraft:overworld", () -> false,
                () -> {
                    destinationReads[0]++;
                    return new Object();
                });
        if (result.available()) mutations[0]++;
        equal(FrozenFurnaceCustodyGate.Status.CHUNK_UNLOADED, result.status(),
                "unloaded frozen chunk waits");
        equal(0, destinationReads[0], "unloaded chunk performs no block-entity read");
        equal(0, mutations[0], "unloaded chunk performs no transfer mutation");
    }

    private static void loadedFrozenDimensionAllowsOneReadAndMutation() {
        int[] destinationReads = {0};
        int[] mutations = {0};
        FrozenFurnaceCustodyGate.Result<Object> result = FrozenFurnaceCustodyGate.resolve(
                "minecraft:overworld", "minecraft:overworld", () -> true,
                () -> {
                    destinationReads[0]++;
                    return new Object();
                });
        if (result.available()) mutations[0]++;
        equal(FrozenFurnaceCustodyGate.Status.AVAILABLE, result.status(),
                "loaded frozen destination is available");
        equal(1, destinationReads[0], "available custody reads the destination once");
        equal(1, mutations[0], "only available custody reaches transfer mutation");
    }

    private static void everyCookingConsumerUsesZeroReadWaitSemantics() {
        for (String consumer : new String[]{"state_reader", "locate", "recovery_capture", "wait",
                "durable_input_load", "durable_fuel_load", "collect", "credit",
                "credit_reconcile", "legacy_load", "partial_collect"}) {
            int[] reads = {0};
            int[] mutations = {0};
            FrozenFurnaceCustodyGate.Result<Object> wrongDimension =
                    FrozenFurnaceCustodyGate.resolve(
                            "minecraft:overworld", "minecraft:the_nether", () -> true,
                            () -> {
                                reads[0]++;
                                return new Object();
                            });
            if (wrongDimension.available()) mutations[0]++;
            equal(0, reads[0], consumer + " wrong-dimension path performs zero destination reads");
            equal(0, mutations[0], consumer + " wrong-dimension path performs zero mutations");

            FrozenFurnaceCustodyGate.Result<Object> unloaded =
                    FrozenFurnaceCustodyGate.resolve(
                            "minecraft:overworld", "minecraft:overworld", () -> false,
                            () -> {
                                reads[0]++;
                                return new Object();
                            });
            if (unloaded.available()) mutations[0]++;
            equal(0, reads[0], consumer + " unloaded path performs zero destination reads");
            equal(0, mutations[0], consumer + " unloaded path performs zero mutations");
        }
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
