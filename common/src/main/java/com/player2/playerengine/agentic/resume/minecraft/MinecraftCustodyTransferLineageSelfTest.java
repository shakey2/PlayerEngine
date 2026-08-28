package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.ResourceKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic regressions for receipt lineage and every process-restart boundary. */
public final class MinecraftCustodyTransferLineageSelfTest {
    private static final ResourceKey COAL =
            ResourceKey.simple("minecraft:item", "minecraft:coal");
    private static final String SHA =
            "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";

    private MinecraftCustodyTransferLineageSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("MinecraftCustodyTransferLineageSelfTest: all checks passed");
    }

    public static void runAll() {
        processRestartBeforeAndAfterEveryReceiptCas();
        partialMultiSlotCreditProgressCannotSkipACas();
        externalIdenticalDebitCannotSatisfyReceipt();
        externalIdenticalCreditCannotSatisfyReceipt();
        furnaceTicksCannotConsumeAwaitingReceiptSentinel();
        delayedAppliedObservationKeepsTheOutputLockAndInstalledReceipt();
        everyProductionReleasePathRequiresExactPriorOutput();
    }

    private static void processRestartBeforeAndAfterEveryReceiptCas() {
        CustodyTransferJournal planned = journal();
        expectTransitionRejected(planned::acknowledgeNextSourceSlot,
                "source mutation was acknowledged before the output lock receipt");
        CustodyTransferJournal locked = planned.acknowledgeFurnaceOutputLock();

        // Crash after source mutation but before its CAS: the same durable successor is reconstructed.
        CustodyTransferJournal sourceSlot = locked.acknowledgeNextSourceSlot();
        require(sourceSlot.equals(locked.acknowledgeNextSourceSlot()),
                "source pre-CAS restart did not reconstruct one exact successor");
        CustodyTransferJournal sourceReceipt = sourceSlot.advance(
                CustodyTransferJournal.Phase.SOURCE_REMOVED);
        require(sourceReceipt.destinationEscrowSlots() == 0,
                "source receipt accidentally authorized a destination mutation");

        // Crash after sentinel placement but before its CAS likewise reconstructs one successor.
        CustodyTransferJournal escrow = sourceReceipt.acknowledgeNextDestinationEscrow();
        require(escrow.equals(sourceReceipt.acknowledgeNextDestinationEscrow()),
                "destination escrow pre-CAS restart did not reconstruct one exact successor");
        CustodyTransferJournal committed = escrow.advance(
                CustodyTransferJournal.Phase.DESTINATION_COMMITTED);
        require(!committed.complete(),
                "sentinel receipt completed transfer before real-install authorization");

        // Authorization is durable while the sentinel is still inert; replacement follows on resume.
        CustodyTransferJournal authorized = committed.authorizeNextDestinationInstall();
        require(authorized.equals(committed.authorizeNextDestinationInstall()),
                "install authorization pre-CAS restart did not reconstruct one exact successor");
        require(!authorized.complete(),
                "install authorization was mistaken for a physical-install receipt");
        CustodyTransferJournal installed = authorized.acknowledgeNextDestinationInstall();
        require(installed.complete() && installed.cleanupPending(),
                "installed single-slot receipt did not retain the output lock for APPLIED");
        CustodyTransferJournal releaseAuthorized = installed.authorizeFurnaceOutputRelease();
        CustodyTransferJournal released = releaseAuthorized.acknowledgeFurnaceOutputReleased();
        require(!released.cleanupPending(), "released output lock remained pending");
        require(locked.isSingleDurableSuccessorOf(planned)
                        && sourceSlot.isSingleDurableSuccessorOf(locked)
                        && sourceReceipt.isSingleDurableSuccessorOf(sourceSlot)
                        && escrow.isSingleDurableSuccessorOf(sourceReceipt)
                        && committed.isSingleDurableSuccessorOf(escrow)
                        && authorized.isSingleDurableSuccessorOf(committed)
                        && installed.isSingleDurableSuccessorOf(authorized)
                        && releaseAuthorized.isSingleDurableSuccessorOf(installed)
                        && released.isSingleDurableSuccessorOf(releaseAuthorized),
                "restart protocol admitted a skipped durable transition");
    }

    private static void externalIdenticalDebitCannotSatisfyReceipt() {
        CustodyTransferJournal journal = journal();
        require(MinecraftCustodyTransferLineage.classifyMarker(
                        false, 1, false, false, "", journal.destinationReceiptId(), 1)
                        == MinecraftCustodyTransferLineage.Lineage.UNMARKED,
                "external identical debit destination forged operation lineage");
        require(MinecraftCustodyTransferLineage.classifyMarker(
                        true, 1, true, true,
                        MinecraftCustodyTransferLineage.token(journal.destinationReceiptId(), 1),
                        journal.destinationReceiptId(), 1)
                        == MinecraftCustodyTransferLineage.Lineage.OWN,
                "debit sentinel did not carry exact receipt lineage");
    }

    private static void partialMultiSlotCreditProgressCannotSkipACas() {
        UUID intent = UUID.randomUUID();
        CustodyTransferJournal journal = new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER,
                CustodyTransferJournal.Phase.PLANNED,
                UUID.nameUUIDFromBytes((intent + ":source").getBytes(StandardCharsets.UTF_8)),
                UUID.nameUUIDFromBytes((intent + ":destination").getBytes(StandardCharsets.UTF_8)),
                COAL, 2L, "fixture_payload_v1", "eA==", SHA, 2L, 1L,
                List.of(new CustodyTransferJournal.SlotPlan(2, COAL, 2L, 2L, SHA)),
                List.of(
                        new CustodyTransferJournal.SlotPlan(4, COAL, 1L, 1L, SHA),
                        new CustodyTransferJournal.SlotPlan(5, COAL, 0L, 1L, SHA)),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        UUID.nameUUIDFromBytes((intent + ":output-lock").getBytes(StandardCharsets.UTF_8)),
                        "", "", "", ""));
        journal = journal.acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED);
        CustodyTransferJournal firstEscrow = journal.acknowledgeNextDestinationEscrow();
        require(firstEscrow.destinationEscrowSlots() == 1 && !firstEscrow.complete(),
                "partial multi-slot escrow skipped the second slot receipt");
        expectTransitionRejected(() -> firstEscrow.advance(
                CustodyTransferJournal.Phase.DESTINATION_COMMITTED),
                "partial multi-slot escrow advanced the destination phase");
        CustodyTransferJournal committed = firstEscrow.acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED);
        CustodyTransferJournal firstInstall = committed.authorizeNextDestinationInstall();
        require(firstInstall.destinationProgressSlots() == 1 && !firstInstall.complete(),
                "partial multi-slot install authorization completed the transfer early");
        expectTransitionRejected(firstInstall::authorizeNextDestinationInstall,
                "second install was authorized before the first physical receipt");
        CustodyTransferJournal firstInstalled = firstInstall.acknowledgeNextDestinationInstall();
        CustodyTransferJournal secondAuthorized = firstInstalled.authorizeNextDestinationInstall();
        require(!secondAuthorized.complete(),
                "second install authorization was mistaken for a physical receipt");
        CustodyTransferJournal allInstalled = secondAuthorized.acknowledgeNextDestinationInstall();
        require(allInstalled.complete() && allInstalled.destinationInstalledSlots() == 2,
                "second multi-slot physical receipt did not complete the transfer");
    }

    private static void externalIdenticalCreditCannotSatisfyReceipt() {
        CustodyTransferJournal journal = journal();
        require(MinecraftCustodyTransferLineage.classifyMarker(
                        false, 1, false, false, "", journal.destinationReceiptId(), 1)
                        != MinecraftCustodyTransferLineage.Lineage.OWN,
                "external identical credit destination satisfied operation receipt");
        require(MinecraftCustodyTransferLineage.classifyMarker(
                        true, 1, true, true,
                        MinecraftCustodyTransferLineage.token(journal.destinationReceiptId(), 1),
                        UUID.randomUUID(), 1)
                        == MinecraftCustodyTransferLineage.Lineage.FOREIGN,
                "credit sentinel accepted another operation's receipt id");
    }

    private static void furnaceTicksCannotConsumeAwaitingReceiptSentinel() {
        CustodyTransferJournal journal = journal();
        require("minecraft:barrier".equals(MinecraftCustodyTransferLineage.SENTINEL_ITEM_ID),
                "escrow sentinel is not the nonfuel/nonrecipe barrier item");
        require(MinecraftCustodyTransferLineage.FURNACE_OUTPUT_LOCK_COUNT == 64,
                "furnace output lock does not occupy full stack capacity");
        require(MinecraftCustodyTransferLineage.classifyFurnaceOutputLock(
                        true, 64, true, true,
                        MinecraftCustodyTransferLineage.furnaceOutputLockToken(
                                journal.furnaceOutputLock().receiptId(), 0),
                        journal.furnaceOutputLock().receiptId(), 0)
                        == MinecraftCustodyTransferLineage.Lineage.OWN,
                "full-capacity furnace output lock lost exact receipt lineage");
        require(journal.phase() == CustodyTransferJournal.Phase.PLANNED
                        && journal.destinationProgressSlots() == 0
                        && journal.furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED,
                "PLANNED phase exposed real destination contents to a furnace tick");
        journal = journal.acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED);
        require(journal.destinationProgressSlots() == 0,
                "SOURCE_REMOVED phase exposed real destination contents to a furnace tick");
        journal = journal.acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED);
        require(journal.destinationProgressSlots() == 0 && !journal.complete(),
                "committed escrow exposed real contents before durable install authorization");
        journal = journal.authorizeNextDestinationInstall();
        require(!journal.complete() && journal.cleanupPending() == false,
                "durable install authorization was mistaken for completed custody");
        expectTransitionRejected(journal::authorizeFurnaceOutputRelease,
                "output lock release was authorized before the physical install receipt");
        journal = journal.acknowledgeNextDestinationInstall();
        require(journal.complete() && journal.cleanupPending(),
                "physical receipt did not retain a nonoperational furnace through APPLIED");
    }

    private static void delayedAppliedObservationKeepsTheOutputLockAndInstalledReceipt() {
        CustodyTransferJournal receipt = journal().acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED)
                .acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED)
                .authorizeNextDestinationInstall()
                .acknowledgeNextDestinationInstall();
        require(receipt.complete() && receipt.cleanupPending()
                        && receipt.furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.HELD,
                "delayed APPLIED window released the output lock or lost the install receipt");
        require(MinecraftCustodyTransferLineage.classifyMarker(
                        false, 0, false, false, "",
                        receipt.destinationReceiptId(), receipt.destinationSlots().get(0).slot())
                        == MinecraftCustodyTransferLineage.Lineage.UNMARKED
                        && receipt.destinationInstalledSlots()
                        == receipt.destinationSlots().size(),
                "a legitimate post-receipt live-slot change erased durable installed evidence");
    }

    /** Executes each Minecraft-side adapter's own status mapping, not only the shared guard. */
    private static void everyProductionReleasePathRequiresExactPriorOutput() {
        List<ReleaseAdapterCase> adapters = List.of(
                new ReleaseAdapterCase(
                        "debit_port", "REJECTED",
                        "furnace_output_release_observed",
                        "furnace_output_restore_not_exact",
                        "furnace_output_lock_replaced_by_foreign_marker",
                        (journal, attempt) -> {
                            var result = MinecraftInventoryToFurnaceMutationPort
                                    .finishAuthorizedOutputRelease(journal, attempt);
                            return new ReleaseObservation(
                                    result.status().name(), result.evidenceToken(),
                                    result.transferJournal());
                        }),
                new ReleaseAdapterCase(
                        "debit_reconciler", "AMBIGUOUS",
                        "furnace_output_release_observed",
                        "furnace_output_restore_not_exact",
                        "furnace_output_lock_replaced_by_foreign_marker",
                        (journal, attempt) -> {
                            var result = MinecraftFurnaceTransferIntentReconciler
                                    .finishAuthorizedOutputRelease(journal, attempt);
                            return new ReleaseObservation(
                                    result.outcome().name(), result.reasonToken(),
                                    result.transferJournal());
                        }),
                new ReleaseAdapterCase(
                        "credit_reconciler", "AMBIGUOUS",
                        "credit_output_release_observed",
                        "credit_output_restore_not_exact",
                        "credit_output_lock_replaced_by_foreign_marker",
                        (journal, attempt) -> {
                            var result = MinecraftFurnaceCreditIntentReconciler
                                    .finishAuthorizedOutputRelease(journal, attempt);
                            return new ReleaseObservation(
                                    result.status().name(), result.reasonToken(),
                                    result.transferJournal());
                        }));
        for (ReleaseAdapterCase adapter : adapters) runReleaseAdapterScenarios(adapter);
    }

    private static void runReleaseAdapterScenarios(ReleaseAdapterCase adapter) {
        OutputSnapshot prior = new OutputSnapshot(
                "minecraft:iron_ingot", 3, "minecraft:custom_data={batch:7}");
        OutputSnapshot empty = new OutputSnapshot("", 0, "");
        OutputSnapshot lock = new OutputSnapshot("minecraft:barrier", 64, "own-lock");
        CustodyTransferJournal authorized = releaseAuthorizedJournal();
        AtomicReference<OutputSnapshot> live = new AtomicReference<>(empty);
        AtomicInteger restores = new AtomicInteger();

        assertRejectedRelease(adapter, authorized,
                adapter.adapter().apply(authorized,
                        attempt(false, false, prior, live, restores, true)),
                adapter.notExactReason(), "hopper-removed lock");
        require(restores.get() == 0 && live.get().equals(empty),
                adapter.name() + " overwrote output after the own lock disappeared");

        live.set(prior);
        restores.set(0);
        assertReleased(adapter,
                adapter.adapter().apply(authorized,
                        attempt(false, false, prior, live, restores, true)),
                "exact crash-after-restore");
        require(restores.get() == 0,
                adapter.name() + " rewrote an already exact crash-after-restore output");

        live.set(empty);
        restores.set(0);
        assertReleased(adapter,
                adapter.adapter().apply(authorized,
                        attempt(false, false, empty, live, restores, true)),
                "exact empty prior output");

        for (OutputSnapshot wrong : List.of(
                new OutputSnapshot("minecraft:gold_ingot", 3,
                        "minecraft:custom_data={batch:7}"),
                new OutputSnapshot("minecraft:iron_ingot", 2,
                        "minecraft:custom_data={batch:7}"),
                new OutputSnapshot("minecraft:iron_ingot", 3,
                        "minecraft:custom_data={batch:8}"))) {
            live.set(wrong);
            restores.set(0);
            assertRejectedRelease(adapter, authorized,
                    adapter.adapter().apply(authorized,
                            attempt(false, false, prior, live, restores, true)),
                    adapter.notExactReason(), "wrong unmarked output " + wrong);
        }

        live.set(lock);
        restores.set(0);
        assertRejectedRelease(adapter, authorized,
                adapter.adapter().apply(authorized,
                        attempt(false, true, prior, live, restores, true)),
                adapter.foreignReason(), "foreign marker");

        live.set(lock);
        restores.set(0);
        assertReleased(adapter,
                adapter.adapter().apply(authorized,
                        attempt(true, true, prior, live, restores, true)),
                "own-lock exact restore");
        require(restores.get() == 1 && live.get().equals(prior),
                adapter.name() + " did not write the exact prior output over its own lock");

        live.set(lock);
        restores.set(0);
        assertRejectedRelease(adapter, authorized,
                adapter.adapter().apply(authorized,
                        attempt(true, true, prior, live, restores, false)),
                adapter.notExactReason(), "failed post-restore readback");
        require(restores.get() == 1,
                adapter.name() + " failed-readback scenario did not execute its restore write");
    }

    private static MinecraftFurnaceOutputReleaseGuard.Attempt<OutputSnapshot> attempt(
            boolean ownLock,
            boolean anyMarker,
            OutputSnapshot expected,
            AtomicReference<OutputSnapshot> live,
            AtomicInteger restores,
            boolean exactReadback
    ) {
        return new MinecraftFurnaceOutputReleaseGuard.Attempt<>(
                ownLock, anyMarker, expected, live::get,
                restored -> {
                    restores.incrementAndGet();
                    live.set(exactReadback ? restored
                            : new OutputSnapshot("minecraft:iron_ingot", 1, "corrupted"));
                },
                OutputSnapshot::equals);
    }

    private static void assertReleased(
            ReleaseAdapterCase adapter,
            ReleaseObservation observation,
            String scenario
    ) {
        require("PROGRESS".equals(observation.status())
                        && adapter.releaseReason().equals(observation.reason())
                        && observation.journal().furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED,
                adapter.name() + " did not RELEASE exact output for " + scenario
                        + ": " + observation);
    }

    private static void assertRejectedRelease(
            ReleaseAdapterCase adapter,
            CustodyTransferJournal authorized,
            ReleaseObservation observation,
            String expectedReason,
            String scenario
    ) {
        require(adapter.rejectedStatus().equals(observation.status())
                        && expectedReason.equals(observation.reason())
                        && observation.journal().furnaceOutputLock().state()
                        != CustodyTransferJournal.FurnaceOutputLock.State.RELEASED
                        && authorized.furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED,
                adapter.name() + " did not fail closed for " + scenario
                        + ": " + observation);
    }

    private static CustodyTransferJournal releaseAuthorizedJournal() {
        return journal().acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED)
                .acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED)
                .authorizeNextDestinationInstall()
                .acknowledgeNextDestinationInstall()
                .authorizeFurnaceOutputRelease();
    }

    private static CustodyTransferJournal journal() {
        UUID intent = UUID.randomUUID();
        return new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER,
                CustodyTransferJournal.Phase.PLANNED,
                UUID.nameUUIDFromBytes((intent + ":source").getBytes(StandardCharsets.UTF_8)),
                UUID.nameUUIDFromBytes((intent + ":destination").getBytes(StandardCharsets.UTF_8)),
                COAL, 1L, "fixture_payload_v1", "eA==", SHA, 1L, 0L,
                List.of(new CustodyTransferJournal.SlotPlan(0, COAL, 1L, 1L, SHA)),
                List.of(new CustodyTransferJournal.SlotPlan(1, COAL, 0L, 1L, SHA)),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        UUID.nameUUIDFromBytes((intent + ":output-lock").getBytes(StandardCharsets.UTF_8)),
                        "", "", "", ""));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectTransitionRejected(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    @FunctionalInterface
    private interface ReleaseAdapter {
        ReleaseObservation apply(
                CustodyTransferJournal journal,
                MinecraftFurnaceOutputReleaseGuard.Attempt<OutputSnapshot> attempt);
    }

    private record ReleaseAdapterCase(
            String name,
            String rejectedStatus,
            String releaseReason,
            String notExactReason,
            String foreignReason,
            ReleaseAdapter adapter
    ) {}

    private record ReleaseObservation(
            String status,
            String reason,
            CustodyTransferJournal journal
    ) {}

    private record OutputSnapshot(String resource, int count, String components) {}
}
