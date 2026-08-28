package com.player2.playerengine.tasks.construction.schematic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Focused API fixtures for immutable snapshot references and atomic promotion boundaries. */
public final class SchematicTemporaryStorageCheckpointStoreSelfTest {

    private SchematicTemporaryStorageCheckpointStoreSelfTest() {
    }

    public static void runAll() {
        immutableGenerationsRoundTripByExactReference();
        boundedTicketsRejectUnrelatedAndOrphanContent();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("SchematicTemporaryStorageCheckpointStoreSelfTest: all checks passed");
    }

    private static void immutableGenerationsRoundTripByExactReference() {
        try {
            Path root = Files.createTempDirectory("temporary-storage-checkpoint-store-test");
            SchematicTemporaryStorageCheckpointStore store =
                    new SchematicTemporaryStorageCheckpointStore(root);
            UUID operation = UUID.nameUUIDFromBytes("store-operation".getBytes());
            List<String> beforeAck = List.of(
                    "outerReceipt=receipt-1",
                    "settledTransfer=moved-1-remaining-3",
                    "nextRemainder=part-1-units-3");
            SchematicTemporaryStorageCheckpointStore.TicketReference first = store.persist(
                    operation, 1L, beforeAck);
            require(store.load(first).orElseThrow().tokens().equals(beforeAck),
                    "exact generation and digest round-trip the immutable snapshot");
            require(SchematicTemporaryStorageCheckpointStore.TicketReference
                            .parse(first.token()).equals(first),
                    "ticket token round-trips after construction");
            require(store.persist(operation, 1L, beforeAck).equals(first),
                    "repeating an identical generation is idempotent");

            List<String> afterAck = List.of(
                    "outerReceipt=receipt-1",
                    "settledTransfer=moved-1-remaining-3",
                    "nextRemainder=part-1-submitted");
            SchematicTemporaryStorageCheckpointStore.TicketReference second = store.persist(
                    operation, 2L, afterAck);
            require(!second.equals(first)
                            && store.load(second).orElseThrow().tokens().equals(afterAck),
                    "a later generation is a distinct content-addressed snapshot");
        } catch (java.io.IOException failure) {
            throw new AssertionError("checkpoint store round-trip fixture failed", failure);
        }
    }

    private static void boundedTicketsRejectUnrelatedAndOrphanContent() {
        try {
            Path root = Files.createTempDirectory("temporary-storage-checkpoint-orphan-test");
            SchematicTemporaryStorageCheckpointStore store =
                    new SchematicTemporaryStorageCheckpointStore(root);
            UUID operation = UUID.nameUUIDFromBytes("orphan-operation".getBytes());
            SchematicTemporaryStorageCheckpointStore.TicketReference reference =
                    new SchematicTemporaryStorageCheckpointStore.TicketReference(
                            operation, 7L, "0".repeat(64));
            require(store.load(reference).isEmpty(),
                    "an orphan or missing exact reference is ignored");
            require(reference.token().length()
                            <= SchematicTemporaryStorageCheckpointStore.MAX_REFERENCE_CHARS,
                    "the serialized root ticket stays within the bounded reference cap");
            boolean oversizedRejected = false;
            try {
                store.persist(operation, 8L,
                        List.of("x".repeat(SchematicTemporaryStorageCheckpointStore.MAX_TOKEN_BYTES + 1)));
            } catch (IllegalArgumentException expected) {
                oversizedRejected = true;
            }
            require(oversizedRejected,
                    "oversized external snapshot content cannot enter the checkpoint store");
        } catch (java.io.IOException failure) {
            throw new AssertionError("checkpoint store bounds fixture failed", failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
