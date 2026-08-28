package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftFurnaceOutputReleaseGuard;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Framework-free regression checks for exact durable furnace-output credit rollback. */
public final class ExactInventoryCreditTransferSelfTest {

    private ExactInventoryCreditTransferSelfTest() {}

    public static void runAll() {
        partialInsertionRestoresTargetAndLeavesSourceUntouched();
        throwingInsertionRestoresTargetAndLeavesSourceUntouched();
        exactInsertionCommitsSourceOnce();
        smeltCreditReleaseAdapterRequiresExactPriorOutput();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("ExactInventoryCreditTransferSelfTest: all checks passed");
    }

    private static void partialInsertionRestoresTargetAndLeavesSourceUntouched() {
        List<Integer> target = new ArrayList<>(List.of(63, 64));
        int[] source = {4};
        ExactInventoryCreditTransfer.Result result = ExactInventoryCreditTransfer.apply(
                4,
                () -> List.copyOf(target),
                requested -> {
                    target.set(0, 64);
                    return 1;
                },
                snapshot -> restore(target, snapshot),
                () -> source[0] -= 4);
        equal(ExactInventoryCreditTransfer.Status.PARTIAL_ROLLED_BACK, result.status(),
                "partial target insertion is rejected");
        equal(List.of(63, 64), target, "partial target mutation is restored exactly");
        equal(4, source[0], "furnace output remains untouched after target rollback");
    }

    private static void throwingInsertionRestoresTargetAndLeavesSourceUntouched() {
        List<Integer> target = new ArrayList<>(List.of(62, 64));
        int[] source = {2};
        ExactInventoryCreditTransfer.Result result = ExactInventoryCreditTransfer.apply(
                2,
                () -> List.copyOf(target),
                requested -> {
                    target.set(0, 63);
                    throw new IllegalStateException("injected_insert_failure");
                },
                snapshot -> restore(target, snapshot),
                () -> source[0] -= 2);
        equal(ExactInventoryCreditTransfer.Status.INSERT_REJECTED_ROLLED_BACK, result.status(),
                "throwing insertion is rejected after rollback");
        equal(List.of(62, 64), target, "throwing target mutation is restored exactly");
        equal(2, source[0], "furnace output remains untouched after insertion failure");
    }

    private static void exactInsertionCommitsSourceOnce() {
        List<Integer> target = new ArrayList<>(List.of(60, 64));
        int[] source = {4};
        int[] commits = {0};
        ExactInventoryCreditTransfer.Result result = ExactInventoryCreditTransfer.apply(
                4,
                () -> List.copyOf(target),
                requested -> {
                    target.set(0, 64);
                    return requested;
                },
                snapshot -> restore(target, snapshot),
                () -> {
                    source[0] -= 4;
                    commits[0]++;
                });
        equal(ExactInventoryCreditTransfer.Status.APPLIED, result.status(),
                "exact insertion commits the source");
        equal(List.of(64, 64), target, "exact insertion remains in target custody");
        equal(0, source[0], "exact insertion consumes matching furnace output");
        equal(1, commits[0], "source commit executes exactly once");
    }

    private static void smeltCreditReleaseAdapterRequiresExactPriorOutput() {
        OutputSnapshot prior = new OutputSnapshot(
                "minecraft:iron_ingot", 3, "minecraft:custom_data={batch:7}");
        OutputSnapshot empty = new OutputSnapshot("", 0, "");
        OutputSnapshot lock = new OutputSnapshot("minecraft:barrier", 64, "own-lock");
        CustodyTransferJournal authorized = releaseAuthorizedCreditJournal();
        AtomicReference<OutputSnapshot> live = new AtomicReference<>(empty);
        AtomicInteger restores = new AtomicInteger();

        assertSmeltRejected(authorized, SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(false, false, prior, live, restores, true)),
                "credit_output_restore_not_exact", "hopper-removed lock");
        equal(0, restores.get(), "Smelt credit overwrote output after its lock disappeared");

        live.set(prior);
        restores.set(0);
        assertSmeltReleased(SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(false, false, prior, live, restores, true)),
                "exact crash-after-restore");
        equal(0, restores.get(), "Smelt credit rewrote exact crash-after-restore output");

        live.set(empty);
        assertSmeltReleased(SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(false, false, empty, live, restores, true)),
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
            assertSmeltRejected(authorized, SmeltDeferredTask.finishAuthorizedOutputRelease(
                            authorized, releaseAttempt(
                                    false, false, prior, live, restores, true)),
                    "credit_output_restore_not_exact", "wrong unmarked output " + wrong);
        }

        live.set(lock);
        assertSmeltRejected(authorized, SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(false, true, prior, live, restores, true)),
                "credit_output_lock_replaced_by_foreign_marker", "foreign marker");

        live.set(lock);
        restores.set(0);
        assertSmeltReleased(SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(true, true, prior, live, restores, true)),
                "own-lock exact restore");
        require(restores.get() == 1 && live.get().equals(prior),
                "Smelt credit did not restore exact prior output over its own lock");

        live.set(lock);
        restores.set(0);
        assertSmeltRejected(authorized, SmeltDeferredTask.finishAuthorizedOutputRelease(
                        authorized, releaseAttempt(true, true, prior, live, restores, false)),
                "credit_output_restore_not_exact", "failed post-restore readback");
        equal(1, restores.get(), "Smelt failed-readback scenario skipped its restore write");
    }

    private static MinecraftFurnaceOutputReleaseGuard.Attempt<OutputSnapshot> releaseAttempt(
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

    private static void assertSmeltReleased(
            ClaimBackedReservationService.CreditMutationResult result,
            String scenario
    ) {
        require(result.status() == ClaimBackedReservationService.CreditMutationStatus.PROGRESS
                        && "credit_output_release_observed".equals(result.reasonToken())
                        && result.transferJournal().furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.RELEASED,
                "Smelt credit did not RELEASE exact output for " + scenario + ": " + result);
    }

    private static void assertSmeltRejected(
            CustodyTransferJournal authorized,
            ClaimBackedReservationService.CreditMutationResult result,
            String expectedReason,
            String scenario
    ) {
        require(result.status() == ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS
                        && expectedReason.equals(result.reasonToken())
                        && result.transferJournal().furnaceOutputLock().state()
                        != CustodyTransferJournal.FurnaceOutputLock.State.RELEASED
                        && authorized.furnaceOutputLock().state()
                        == CustodyTransferJournal.FurnaceOutputLock.State.RELEASE_AUTHORIZED,
                "Smelt credit did not fail closed for " + scenario + ": " + result);
    }

    private static CustodyTransferJournal releaseAuthorizedCreditJournal() {
        UUID intent = UUID.randomUUID();
        ResourceKey iron = ResourceKey.simple("minecraft:item", "minecraft:iron_ingot");
        String sha = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";
        CustodyTransferJournal journal = new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER,
                CustodyTransferJournal.Phase.PLANNED,
                UUID.nameUUIDFromBytes((intent + ":source").getBytes(StandardCharsets.UTF_8)),
                UUID.nameUUIDFromBytes((intent + ":destination").getBytes(StandardCharsets.UTF_8)),
                iron, 2L, "fixture_payload_v1", "eA==", sha, 2L, 1L,
                List.of(new CustodyTransferJournal.SlotPlan(2, iron, 2L, 2L, sha)),
                List.of(new CustodyTransferJournal.SlotPlan(4, iron, 1L, 2L, sha)),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        UUID.nameUUIDFromBytes(
                                (intent + ":output-lock").getBytes(StandardCharsets.UTF_8)),
                        "", "", "", ""));
        return journal.acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED)
                .acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED)
                .authorizeNextDestinationInstall()
                .acknowledgeNextDestinationInstall()
                .authorizeFurnaceOutputRelease();
    }

    private static void restore(List<Integer> target, List<Integer> snapshot) {
        target.clear();
        target.addAll(snapshot);
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record OutputSnapshot(String resource, int count, String components) {}
}
