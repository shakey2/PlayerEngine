package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.containeraccess.ContainerKind;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.ScanReportFormatter;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

/** Executable fake-seam checks for custody freezing, transfer receipts, residue, and resume. */
public final class TemporaryStorageRuntimeSelfTest {

    private static final HolderLookup.Provider TEST_REGISTRIES =
            RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

    private TemporaryStorageRuntimeSelfTest() {
    }

    public static void runAll() {
        forgedPlacementIdentityDoesNotFreezeIdentity();
        doubleChestIdentityAndExactTransfers();
        deterministicTransferIdentityVectors();
        terminalSettlementAndCumulativeResume();
        completedPartsAdvanceTheirBoundedSequence();
        terminalFailureAndLiveMismatchRejectSettlement();
        mixedTaggedVariantsAndNavigationRace();
        deterministicPartBoundsAndCoalescing();
        proposalAckAndSettlementFaultsKeepSameIds();
        laterPartSettlementFaultRoundTrips();
        storageSnapshotTicketFaultsKeepExactNextGating();
        allUnsafeCleanupObservationsRetainResidue();
        safeRemovalDeletesOnlyAfterVerifiedBreak();
        interruptionRoundTripKeepsPendingIdentity();
        checkpointShapeValidationRejectsImpossibleStates();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("TemporaryStorageRuntimeSelfTest: all checks passed");
    }

    private static void forgedPlacementIdentityDoesNotFreezeIdentity() {
        TemporaryStorageRuntime runtime = TemporaryStorageRuntime.start(
                id("unpaid-operation"), "minecraft:overworld", new BlockPos(10, 64, 10), 1234L);
        TemporaryStorageRuntime.RuntimeResult result = runtime.onPaidPlacement(
                TemporaryStoragePlan.PlacementProof.fromSettledReceipt(
                        id("forged-placement"), foreignPlacementIdentity()));
        require(result.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && runtime.container() == null,
                "an opaque placement proof for another frozen site cannot freeze identity");

        TemporaryStorageRuntime footprint = TemporaryStorageRuntime.start(
                id("mismatched-footprint-operation"), "minecraft:overworld",
                new BlockPos(10, 64, 10), 1234L);
        TemporaryStorageRuntime.RuntimeResult footprintResult = footprint.onPaidPlacement(
                TemporaryStoragePlan.PlacementProof.fromSettledReceipt(
                        id("mismatched-footprint-placement"), identity()));
        require(footprintResult.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && footprint.container() == null,
                "an unplanned double-chest half cannot freeze a single-chest site");
    }

    private static void doubleChestIdentityAndExactTransfers() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        require(runtime.container().secondaryPos().equals(new BlockPos(11, 64, 10)),
                "double chest secondary position is frozen after paid placement");
        require(runtime.container().waypoint().id().equals("minecraft:overworld|10,64,10"),
                "inventory waypoint identity is frozen with the canonical chest");

        TemporaryStoragePlan.ExactStackTransfer exact = new TemporaryStoragePlan.ExactStackTransfer(
                Items.IRON_INGOT,
                "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"),
                4);
        TemporaryStorageRuntime.RuntimeResult deposit = runtime.createDepositChild(
                seam, id("demand-deposit"), exact);
        require(deposit.code() == TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED,
                "deposit creates an existing bounded transfer child");
        TemporaryStoragePlan.PendingTransfer pending = runtime.pendingTransfers().get(0);
        TemporaryStorageRuntime.TransferIntent intent = deposit.transferChild().intent();
        require(pending.operationId().equals(intent.operationId())
                        && pending.siteId().equals(intent.siteId())
                        && pending.partSequence() == intent.partSequence()
                        && pending.intentId().equals(intent.intentId())
                        && pending.stepId().equals(intent.stepId())
                        && pending.attemptId().equals(intent.attemptId())
                        && pending.outerReceiptId().equals(intent.outerReceiptId())
                        && pending.recoverySequence() == intent.recoverySequence(),
                "pre-effect child retains the complete durable identity tuple");
        require(deposit.transferChild().direction() == TemporaryStoragePlan.ScanDirection.DEPOSIT
                        && deposit.transferChild().intent().exactKey().equals(exact.exactKey())
                        && deposit.settledReceipt() == null,
                "deposit carries an exact-key intent without claiming historical movement");

        TemporaryStorageRuntime.RuntimeResult blocked = runtime.createWithdrawChild(
                seam, id("demand-withdraw"), exact);
        require(blocked.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && blocked.degradation() == TemporaryStoragePlan.DegradationToken.TRANSFER_PENDING
                        && runtime.pendingTransfers().size() == 1,
                "one operation owns at most one pending transfer intent");

        TemporaryStorageRuntime.RuntimeResult untrusted = runtime.settleTransfer(
                deposit.transferChild(), 1L);
        require(untrusted.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && runtime.pendingTransfers().size() == 1,
                "caller-supplied movement cannot settle a non-terminal child");
        TemporaryStoragePlan.PendingTransfer projected = TemporaryStorageRuntime.remainingIntent(
                runtime.pendingTransfers().get(0), 1L);
        require(projected.units() == 3 && projected.movedUnits() == 1L,
                "post-reconciliation partial transition keeps only remaining exact units");
        require(runtime.pendingTransfers().size() == 1
                        && runtime.pendingTransfers().get(0).units() == 4,
                "untrusted settlement leaves the live intent unchanged");
        /* A real child can call settleTransfer(Seam, child) only after the bounded task has
         * terminally reported its exact entry outcome and the seam has reconciled live custody. */
        require(TemporaryStorageRuntime.TransferReconciliation.success(1L).movedUnits() == 1L,
                "reconciliation fixture carries derived movement");
        require(projected.units() == 3 && projected.movedUnits() == 1L
                        && projected.movedUnits() + projected.units() == 4L,
                "partial settled receipt preserves moved plus remaining request");
        /* Keep the receipt-bearing child available for the exact-key and navigation fixtures. */
        require(deposit.transferChild().intent().exactKey().equals(exact.exactKey()),
                "unsettled intent keeps exact receipt identity");
    }

    private static void deterministicTransferIdentityVectors() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(
                seam, id("vector-demand"), exactTransfer(2));
        TemporaryStoragePlan.PendingTransfer first = runtime.pendingTransfers().get(0);
        require(first.stepId().equals("6d7c159b-6168-8935-9b30-0970169113c5")
                        && first.intentId().equals(UUID.fromString(
                        "d36c8770-825c-8223-9535-062e2ced526d"))
                        && first.attemptId().equals(UUID.fromString(
                        "02bb5121-7ef8-8d24-a079-b6785aeeb1ea"))
                        && first.outerReceiptId().equals(UUID.fromString(
                        "662ec9b5-83ae-8b76-af1b-cfd7ea67d58e")),
                "part-zero transfer identity derivation remains frozen");

        TemporaryStoragePlan.PendingTransfer second =
                TemporaryStorageRuntime.remainingIntent(first, 1L);
        require(second.stepId().equals("12a61649-68bb-802a-9d57-43e1b0aaec15")
                        && second.intentId().equals(UUID.fromString(
                        "49747b49-06dc-8763-8592-c4de28227e2a"))
                        && second.attemptId().equals(UUID.fromString(
                        "fce4ffdb-4f6a-8213-83a6-ade2248abaa3"))
                        && second.outerReceiptId().equals(UUID.fromString(
                        "0a5298ac-5b62-8fbc-b196-397e058b03cb")),
                "part-one transfer identity derivation remains frozen");

        FakeSeam withdrawSeam = new FakeSeam();
        TemporaryStorageRuntime withdrawRuntime = registered(withdrawSeam);
        TemporaryStorageRuntime.RuntimeResult withdrawn = withdrawRuntime.createWithdrawChild(
                withdrawSeam, id("vector-demand"), exactTransfer(2));
        require(withdrawn.transferChild().intent().stepId().equals(
                        "4aa9b696-90ef-8285-9d7e-2b9c6208b56b"),
                "transfer identity derivation separates deposit from withdrawal");
    }

    private static void terminalSettlementAndCumulativeResume() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStoragePlan.ExactStackTransfer exact = exactTransfer(10);
        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(
                seam, id("cumulative-demand"), exact);
        require(runtime.enableTransferChild(seam, created.transferChild()).transferChild() != null,
                "a proposed transfer must be durably acknowledged before the child runs");
        markTerminal(created.transferChild(), 4, BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        seam.reconciledMovedUnits = 4L;
        persistAndBindSettlementSnapshot(runtime, seam, created.transferChild());
        TemporaryStorageRuntime.RuntimeResult partial = runtime.settleTransfer(
                seam, created.transferChild());
        require(partial.code() == TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL
                         && partial.settledTransfer().movedUnits() == 4L
                         && partial.settledTransfer().cumulativeMovedUnits() == 4L
                        && partial.settledTransfer().remainingUnits() == 6L
                        && ((ResourceReceipt.Transfer) partial.settledReceipt().payload()).units() == 4L
                        && runtime.pendingTransfers().get(0).units() == 6
                        && runtime.pendingTransfers().get(0).movedUnits() == 4L,
                "terminal partial settlement emits only the reconciled durable receipt and remainder");

        runtime.interrupt();
        TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                runtime.toCheckpointJson(), runtime.deadlineEpochMs(), seam.authority);
        require(restored.settledTransfer().movedUnits() == 4L
                        && restored.pendingTransfers().get(0).movedUnits() == 4L,
                "checkpoint preserves cumulative movement evidence and remaining intent");
        restored.resume();
        TemporaryStoragePlan.ExactStackTransfer remainder = exactTransfer(6);
        TemporaryStorageRuntime.RuntimeResult recreated = restored.recreateTransferChild(
                seam, restored.pendingTransfers().get(0), remainder);
        require(restored.enableTransferChild(seam, recreated.transferChild()).transferChild() != null,
                "a resumed remainder must be durably acknowledged before the child runs");
        markTerminal(recreated.transferChild(), 6, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        seam.reconciledMovedUnits = 6L;
        persistAndBindSettlementSnapshot(restored, seam, recreated.transferChild());
        TemporaryStorageRuntime.RuntimeResult complete = restored.settleTransfer(
                seam, recreated.transferChild());
        require(complete.code() == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                         && complete.settledTransfer().movedUnits() == 6L
                         && complete.settledTransfer().cumulativeMovedUnits() == 10L
                        && complete.settledTransfer().remainingUnits() == 0L
                        && ((ResourceReceipt.Transfer) complete.settledReceipt().payload()).units() == 6L
                        && restored.pendingTransfers().isEmpty()
                        && restored.state() == TemporaryStoragePlan.State.REGISTERED
                        && restored.toCheckpointJson().getAsJsonObject("settled")
                         .get("movedUnits").getAsLong() == 6L
                         && restored.toCheckpointJson().getAsJsonObject("settled")
                         .get("cumulativeMovedUnits").getAsLong() == 10L,
                "partial then resume then full settlement keeps cumulative totals through checkpoint");

        long sequenceBeforeReplay = seam.authority.recoverySequence;
        int settlementsBeforeReplay = restored.settledTransfers().size();
        UUID receiptBeforeReplay = complete.settledReceipt().receiptId();
        TemporaryStorageRuntime.RuntimeResult replay = restored.createDepositChild(
                seam, id("cumulative-demand"), exactTransfer(10));
        require(replay.code() == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                        && replay.transferChild() == null
                        && replay.settledTransfer().equals(complete.settledTransfer())
                        && replay.settledReceipt().receiptId().equals(receiptBeforeReplay)
                        && restored.pendingTransfers().isEmpty()
                        && restored.settledTransfers().size() == settlementsBeforeReplay
                        && seam.authority.recoverySequence == sequenceBeforeReplay,
                "terminal demand replay returns the same receipt without allocating another part");
        TemporaryStoragePlan.ExactStackTransfer changedKey =
                new TemporaryStoragePlan.ExactStackTransfer(
                        Items.GOLD_INGOT, "gold_ingot",
                        ResourceKey.simple("minecraft:item", "minecraft:gold_ingot"), 10);
        TemporaryStorageRuntime.RuntimeResult changedUnits = restored.createDepositChild(
                seam, id("cumulative-demand"), exactTransfer(9));
        TemporaryStorageRuntime.RuntimeResult changedDirection = restored.createWithdrawChild(
                seam, id("cumulative-demand"), exactTransfer(10));
        TemporaryStorageRuntime.RuntimeResult changedIdentity = restored.createDepositChild(
                seam, id("cumulative-demand"), changedKey);
        require(changedUnits.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && changedDirection.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && changedIdentity.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && seam.authority.recoverySequence == sequenceBeforeReplay
                        && restored.settledTransfers().size() == settlementsBeforeReplay,
                "terminal lineage rejects changed units, direction, or exact key without mutation");
    }

    private static void terminalFailureAndLiveMismatchRejectSettlement() {
        FakeSeam failedSeam = new FakeSeam();
        TemporaryStorageRuntime failed = registered(failedSeam);
        TemporaryStorageRuntime.RuntimeResult failedCreated = failed.createDepositChild(
                failedSeam, id("failed-terminal"), exactTransfer(10));
        failed.enableTransferChild(failedSeam, failedCreated.transferChild());
        markTerminal(failedCreated.transferChild(), 0, BoundedContainerTransferTask.Outcome.FAILED);
        require(failed.prepareSettlementSnapshot(
                        failedSeam, failedCreated.transferChild()) == null,
                "failed terminal child cannot prepare settlement evidence");
        TemporaryStorageRuntime.RuntimeResult failedResult = failed.settleTransfer(
                failedSeam, failedCreated.transferChild());
        require(failedResult.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && failed.pendingTransfers().get(0).units() == 10
                        && failed.settledTransfer() == null,
                "failed terminal child cannot create a historical receipt or alter intent");

        FakeSeam mismatchSeam = new FakeSeam();
        TemporaryStorageRuntime mismatch = registered(mismatchSeam);
        TemporaryStorageRuntime.RuntimeResult mismatchCreated = mismatch.createDepositChild(
                mismatchSeam, id("live-mismatch"), exactTransfer(10));
        mismatch.enableTransferChild(mismatchSeam, mismatchCreated.transferChild());
        markTerminal(mismatchCreated.transferChild(), 4,
                BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        mismatchSeam.identityMatches = false;
        mismatchSeam.reconciledMovedUnits = 4L;
        require(mismatch.prepareSettlementSnapshot(
                        mismatchSeam, mismatchCreated.transferChild()) == null,
                "live custody mismatch cannot prepare settlement evidence");
        TemporaryStorageRuntime.RuntimeResult mismatchResult = mismatch.settleTransfer(
                mismatchSeam, mismatchCreated.transferChild());
        require(mismatchResult.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && mismatch.pendingTransfers().get(0).units() == 10
                        && mismatch.settledTransfer() == null,
                "live custody mismatch rejects a terminal child without settling movement");
    }

    private static void completedPartsAdvanceTheirBoundedSequence() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStorageRuntime.RuntimeResult first = runtime.createDepositChild(
                seam, id("part-one"), exactTransfer(2));
        require(first.transferChild() != null
                         && runtime.pendingTransfers().get(0).partSequence() == 0,
                 "first transfer part uses zero-based sequence");
        require(runtime.enableTransferChild(seam, first.transferChild()).transferChild() != null,
                "first transfer part is acknowledged");
        markTerminal(first.transferChild(), 2, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        seam.reconciledMovedUnits = 2L;
        persistAndBindSettlementSnapshot(runtime, seam, first.transferChild());
        require(runtime.settleTransfer(seam, first.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                "first transfer part settles");

        TemporaryStorageRuntime.RuntimeResult second = runtime.createDepositChild(
                seam, id("part-two"), exactTransfer(2));
        require(second.transferChild() != null
                         && runtime.pendingTransfers().get(0).partSequence() == 0,
                 "a later transfer receives a distinct bounded part sequence");
    }

    private static void deterministicPartBoundsAndCoalescing() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStoragePlan.ExactStackTransfer exact = exactTransfer(2);
        UUID demand = id("coalesced-demand");
        TemporaryStorageRuntime.RuntimeResult first = runtime.createDepositChild(seam, demand, exact);
        TemporaryStorageRuntime.RuntimeResult repeated = runtime.createDepositChild(seam, demand, exact);
        require(first.transferChild() != null && repeated.transferChild() == first.transferChild()
                        && runtime.pendingTransfers().size() == 1,
                "repeated identical proposals coalesce to one deterministic child");
        TemporaryStoragePlan.TransferBaseline baseline = new TemporaryStoragePlan.TransferBaseline(
                TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL,
                identity().custodyProtocolId(), 4L, 0L);
        new TemporaryStoragePlan.PendingTransfer(
                id("bound-operation"), id("bound-site"), 0,
                id("bound-intent-zero"), "bound-step-zero", id("bound-attempt-zero"),
                id("bound-outer-zero"), 1L, id("bound-demand"),
                TemporaryStoragePlan.ScanDirection.DEPOSIT, "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1, 0L,
                baseline, identity());
        new TemporaryStoragePlan.PendingTransfer(
                id("bound-operation-63"), id("bound-site-63"), 63,
                id("bound-intent-63"), "bound-step-63", id("bound-attempt-63"),
                id("bound-outer-63"), 2L, id("bound-demand-63"),
                TemporaryStoragePlan.ScanDirection.DEPOSIT, "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1, 0L,
                baseline, identity());
        expectThrows(() -> new TemporaryStoragePlan.PendingTransfer(
                        id("bound-operation-64"), id("bound-site-64"), 64,
                        id("bound-intent-64"), "bound-step-64", id("bound-attempt-64"),
                        id("bound-outer-64"), 3L, id("bound-demand-64"),
                        TemporaryStoragePlan.ScanDirection.DEPOSIT, "iron_ingot",
                        ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1, 0L,
                        baseline, identity()),
                "part sequence 64 is outside the zero-based 0..63 bound");
    }

    private static TemporaryStoragePlan.ExactStackTransfer exactTransfer(int units) {
        return new TemporaryStoragePlan.ExactStackTransfer(
                Items.IRON_INGOT,
                "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"),
                units);
    }

    private static SchematicTemporaryStorageCheckpointStore.TicketReference
            persistAndBindSettlementSnapshot(
                    TemporaryStorageRuntime runtime,
                    FakeSeam seam,
                    TemporaryStorageRuntime.TransferChild child) {
        TemporaryStorageRuntime.StorageSettlementSnapshot snapshot =
                runtime.prepareSettlementSnapshot(seam, child);
        require(snapshot != null, "terminal exact movement prepares one settlement snapshot");
        try {
            SchematicTemporaryStorageCheckpointStore store =
                    new SchematicTemporaryStorageCheckpointStore(
                            Files.createTempDirectory("temporary-storage-settlement-fixture"));
            SchematicTemporaryStorageCheckpointStore.TicketReference reference = store.persist(
                    runtime.operationId(), snapshot.partSequence() + 1L,
                    List.of("outerReceipt=" + snapshot.outerReceiptId(),
                            "movedUnits=" + snapshot.settledTransfer().movedUnits(),
                            "remainingUnits=" + snapshot.settledTransfer().remainingUnits()));
            require(runtime.commitPreparedStorageSnapshot(snapshot, reference),
                    "persisted settlement snapshot binds before acknowledgement");
            return reference;
        } catch (java.io.IOException failure) {
            throw new AssertionError("could not persist settlement snapshot fixture", failure);
        }
    }

    private static void rebindSettlementSnapshot(
            TemporaryStorageRuntime runtime,
            SchematicTemporaryStorageCheckpointStore.TicketReference reference) {
        require(runtime.commitPreparedStorageSnapshot(
                        runtime.preparedSettlementSnapshot().orElseThrow(), reference),
                "restart rebinds the exact persisted settlement snapshot");
    }

    /** Marks the real bounded child terminal for a deterministic production-state fixture. */
    private static void markTerminal(
            TemporaryStorageRuntime.TransferChild child,
            int moved,
            BoundedContainerTransferTask.Outcome outcome) {
        try {
            BoundedContainerTransferTask task = child.task();
            setPrivate(task, "finished", true);
            setPrivate(task, "outcome", outcome);
            Field entriesField = task.getClass().getDeclaredField("entryOutcomes");
            entriesField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<ScanReportFormatter.EntryOutcome> entries =
                    (List<ScanReportFormatter.EntryOutcome>) entriesField.get(task);
            entries.clear();
            entries.add(new ScanReportFormatter.EntryOutcome(
                    child.exactTransfer().displayId(), moved, child.exactTransfer().units(), moved, ""));
            setPrivate(task, "resolved", new ResolvedContainer(
                    new SimpleContainer(54),
                    ContainerKind.DOUBLE_CHEST,
                    identity().canonicalPos(),
                    identity().secondaryPos(),
                    54));
        } catch (ReflectiveOperationException invalidFixture) {
            throw new AssertionError("could not prepare terminal bounded-child fixture", invalidFixture);
        }
    }

    private static void setPrivate(Object target, String fieldName, Object value)
            throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void mixedTaggedVariantsAndNavigationRace() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        ItemStack first = new ItemStack(Items.IRON_INGOT, 4);
        CompoundTag firstTag = new CompoundTag();
        firstTag.putString("variant", "first");
        CustomData.set(DataComponents.CUSTOM_DATA, first, firstTag);
        ItemStack second = new ItemStack(Items.IRON_INGOT, 4);
        CompoundTag secondTag = new CompoundTag();
        secondTag.putString("variant", "second");
        CustomData.set(DataComponents.CUSTOM_DATA, second, secondTag);
        MinecraftResourceKeyAdapter keys = new MinecraftResourceKeyAdapter();
        TemporaryStoragePlan.ExactStackTransfer exact = new TemporaryStoragePlan.ExactStackTransfer(
                Items.IRON_INGOT, "iron_ingot", keys.key(TEST_REGISTRIES, first), first, 4);
        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(
                seam, id("tagged-demand"), exact);
        require(created.code() == TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED,
                "tagged exact transfer child is created");
        BoundedContainerTransferTask.StrictTransferSpec strict =
                created.transferChild().task().strictTransferSpec();
        require(strict.matcher().matches(first)
                        && !strict.matcher().matches(second)
                        && !strict.matcher().matches(new ItemStack(Items.IRON_INGOT, 4))
                        && created.transferChild().intent().exactKey().equals(
                        keys.key(TEST_REGISTRIES, first)),
                "mixed tagged variants are distinguished by the exact matcher and receipt");
        seam.identityMatches = false;
        require(!strict.identityVerifier().matches(null, null, null),
                "navigation-race custody mismatch fails the child fence");
    }

    private static void proposalAckAndSettlementFaultsKeepSameIds() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        seam.authority.failPersist = true;
        TemporaryStorageRuntime.RuntimeResult rejected = runtime.createDepositChild(
                seam, id("authority-persist-failure"), exactTransfer(4));
        require(rejected.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && runtime.pendingTransfers().isEmpty(),
                "failed proposal persistence cannot expose a child or pending row");

        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(
                seam, id("authority-faults"), exactTransfer(4));
        seam.authority.failAck = true;
        require(runtime.enableTransferChild(seam, created.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.REJECTED,
                "failed acknowledgement cannot enable the child");
        require(runtime.pendingTransfers().size() == 1,
                "failed acknowledgement retains the exact pending proposal");
        require(runtime.enableTransferChild(seam, created.transferChild()).transferChild() != null,
                "the same persisted proposal can be acknowledged once the authority recovers");
        markTerminal(created.transferChild(), 4, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        seam.authority.failAppend = true;
        SchematicTemporaryStorageCheckpointStore.TicketReference appendReference =
                persistAndBindSettlementSnapshot(runtime, seam, created.transferChild());
        TemporaryStorageRuntime.RuntimeResult appendFailure = runtime.settleTransfer(
                seam, created.transferChild());
        require(appendFailure.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && runtime.pendingTransfers().size() == 1,
                "failed settlement append retains the live pending intent");
        JsonObject checkpoint = runtime.toCheckpointJson();
        require(checkpoint.get("recoverySequence").getAsLong()
                        >= created.transferChild().intent().recoverySequence()
                        && checkpoint.get("checkpointRevision").getAsLong() >= 1L,
                "accepted pending proposal advances the checkpoint recovery/revision fence");
        JsonObject pendingSettlement = checkpoint.getAsJsonObject("pendingSettlement");
        require(pendingSettlement != null,
                "effect evidence awaiting atomic append is checkpointed before retry");
        String outer = pendingSettlement.getAsJsonObject("settled")
                .get("outerReceiptId").getAsString();
        TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                checkpoint, runtime.deadlineEpochMs(), seam.authority);
        require(restored.recreateTransferChild(
                        seam, restored.pendingTransfers().get(0), exactTransfer(4)).transferChild() == null,
                "a checkpointed terminal effect cannot recreate a movement child");
        rebindSettlementSnapshot(restored, appendReference);
        TemporaryStorageRuntime.RuntimeResult retried = restored.retryPendingSettlement(seam);
        require(retried.code() == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                        && outer.equals(retried.settledTransfer().outerReceiptId().toString())
                        && restored.pendingTransfers().isEmpty(),
                "settlement retry reuses the same receipt and does not re-propose movement");
    }

    private static void laterPartSettlementFaultRoundTrips() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        UUID demand = id("later-part-append-failure");
        TemporaryStorageRuntime.RuntimeResult first = runtime.createDepositChild(
                seam, demand, exactTransfer(4));
        require(runtime.enableTransferChild(seam, first.transferChild()).transferChild() != null,
                "part zero is acknowledged before movement");
        markTerminal(first.transferChild(), 1, BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        seam.reconciledMovedUnits = 1L;
        persistAndBindSettlementSnapshot(runtime, seam, first.transferChild());
        require(runtime.settleTransfer(seam, first.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL,
                "part zero atomically records its exact remainder");
        TemporaryStorageRuntime.RuntimeResult invented = runtime.createDepositChild(
                seam, demand, exactTransfer(4));
        require(invented.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && invented.transferChild() == null
                        && runtime.pendingTransfers().get(0).partSequence() == 1,
                "a caller cannot manufacture a later part outside the persisted remainder");

        runtime.interrupt();
        TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                runtime.toCheckpointJson(), runtime.deadlineEpochMs(), seam.authority);
        restored.resume();
        TemporaryStoragePlan.PendingTransfer partOne = restored.pendingTransfers().get(0);
        require(partOne.partSequence() == 1 && partOne.units() == 3 && partOne.movedUnits() == 1L,
                "restored part one retains cumulative and per-part accounting");
        TemporaryStorageRuntime.RuntimeResult second = restored.recreateTransferChild(
                seam, partOne, exactTransfer(3));
        require(restored.enableTransferChild(seam, second.transferChild()).transferChild() != null,
                "part one reuses its persisted keyed child identity");
        markTerminal(second.transferChild(), 3, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        seam.reconciledMovedUnits = 3L;
        seam.authority.failAppend = true;
        SchematicTemporaryStorageCheckpointStore.TicketReference laterPartReference =
                persistAndBindSettlementSnapshot(restored, seam, second.transferChild());
        require(restored.settleTransfer(seam, second.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.REJECTED,
                "part-one append failure retains post-effect settlement evidence");
        JsonObject checkpoint = restored.toCheckpointJson();
        JsonObject pendingSettlement = checkpoint.getAsJsonObject("pendingSettlement");
        require(pendingSettlement != null
                        && pendingSettlement.getAsJsonObject("settled")
                        .get("partSequence").getAsInt() == 1,
                "part-one post-effect proposal is checkpointable");
        String outer = pendingSettlement.getAsJsonObject("settled")
                .get("outerReceiptId").getAsString();

        TemporaryStorageRuntime retried = TemporaryStorageRuntime.fromCheckpointJson(
                checkpoint, restored.deadlineEpochMs(), seam.authority);
        require(retried.recreateTransferChild(
                        seam, retried.pendingTransfers().get(0), exactTransfer(3)).transferChild() == null,
                "restored post-effect part cannot recreate its movement child");
        rebindSettlementSnapshot(retried, laterPartReference);
        TemporaryStorageRuntime.RuntimeResult settled = retried.retryPendingSettlement(seam);
        require(settled.code() == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED
                        && settled.settledTransfer().partSequence() == 1
                        && settled.settledTransfer().cumulativeMovedUnits() == 4L
                        && outer.equals(settled.settledTransfer().outerReceiptId().toString())
                        && retried.pendingTransfers().isEmpty()
                        && retried.settledTransfers().size() == 2,
                "part-one settlement retry appends the same receipt exactly once");
    }

    private static void storageSnapshotTicketFaultsKeepExactNextGating() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        UUID demand = id("snapshot-ticket-faults");
        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(
                seam, demand, exactTransfer(4));
        require(runtime.enableTransferChild(seam, created.transferChild()).transferChild() != null,
                "snapshot fixture child is acknowledged before movement");
        markTerminal(created.transferChild(), 1,
                BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        seam.reconciledMovedUnits = 1L;

        TemporaryStorageRuntime.StorageSettlementSnapshot prepared =
                runtime.prepareSettlementSnapshot(seam, created.transferChild());
        require(prepared != null
                        && prepared.outerReceipt().receiptId().equals(prepared.outerReceiptId())
                        && prepared.settledTransfer().movedUnits() == 1L
                        && prepared.nextRemainder() != null
                        && prepared.nextRemainder().partSequence() == 1
                        && prepared.nextRemainder().units() == 3
                        && prepared.nextRemainder().movedUnits() == 1L
                        && runtime.pendingTransfers().size() == 1
                        && runtime.pendingTransfers().get(0).partSequence() == 0,
                "prepare exposes receipt, settled movement, and exact next remainder as one tuple");

        Path storeRoot;
        try {
            storeRoot = Files.createTempDirectory("temporary-storage-snapshot-test");
            SchematicTemporaryStorageCheckpointStore store =
                    new SchematicTemporaryStorageCheckpointStore(storeRoot);
            boolean rejectedBeforeReference = false;
            try {
                store.persist(runtime.operationId(), 1L, List.of(""));
            } catch (IllegalArgumentException expected) {
                rejectedBeforeReference = true;
            }
            require(rejectedBeforeReference && runtime.preparedSettlementTicket().isEmpty(),
                    "pre-snapshot failure leaves terminal evidence unbound and unacknowledged");

            SchematicTemporaryStorageCheckpointStore.TicketReference reference = store.persist(
                    runtime.operationId(), 1L,
                    List.of("settlement=" + prepared.outerReceiptId(),
                            "settledUnits=" + prepared.settledTransfer().movedUnits(),
                            "nextPart=" + prepared.nextRemainder().partSequence(),
                            "nextUnits=" + prepared.nextRemainder().units()));
            require(reference.token().length()
                            <= SchematicTemporaryStorageCheckpointStore.MAX_REFERENCE_CHARS,
                    "snapshot reference remains bounded for the single root overlay field");
            SchematicTemporaryStorageCheckpointStore.TicketReference wrongReference =
                    new SchematicTemporaryStorageCheckpointStore.TicketReference(
                            runtime.operationId(), 99L, "0".repeat(64));
            require(store.load(wrongReference).isEmpty()
                            && runtime.preparedSettlementTicket().isEmpty(),
                    "a missing generation cannot be loaded or bound as a ticket");
            require(runtime.commitPreparedStorageSnapshot(prepared, reference),
                    "the exact persisted reference binds after the root CAS");
            require(!runtime.toCheckpointJson().has(
                            TemporaryStorageRuntime.STORAGE_SNAPSHOT_OVERLAY_KEY),
                    "the content-addressed sidecar never serializes its own root ticket");

            TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                    runtime.toCheckpointJson(), runtime.deadlineEpochMs(), seam.authority);
            require(restored.preparedSettlementTicket().isEmpty()
                            && restored.pendingTransfers().get(0).partSequence() == 0
                            && restored.settledTransfers().isEmpty(),
                    "sidecar restore withholds the next part until the root overlay rebinds its ticket");
            TemporaryStorageRuntime.StorageSettlementSnapshot restoredSnapshot =
                    restored.preparedSettlementSnapshot().orElseThrow();
            require(restored.commitPreparedStorageSnapshot(restoredSnapshot, reference)
                            && restored.preparedSettlementTicket().orElseThrow().token()
                            .equals(reference.token()),
                    "the sole root overlay rebinds the exact restored sidecar snapshot");
            seam.authority.failAppend = true;
            TemporaryStorageRuntime.RuntimeResult appendFailure =
                    restored.acknowledgePreparedStorageSettlement(
                            seam, restored.preparedSettlementTicket().orElseThrow());
            require(appendFailure.code() == TemporaryStoragePlan.ResultCode.REJECTED
                            && restored.preparedSettlementTicket().isPresent()
                            && restored.pendingTransfers().get(0).partSequence() == 0
                            && restored.settledTransfers().isEmpty(),
                    "ack failure preserves the same ticket and prevents next submission");
            TemporaryStorageRuntime.RuntimeResult committed =
                    restored.acknowledgePreparedStorageSettlement(
                            seam, restored.preparedSettlementTicket().orElseThrow());
            require(committed.code() == TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL
                            && restored.preparedSettlementTicket().isEmpty()
                            && restored.pendingTransfers().get(0).partSequence() == 1
                            && restored.pendingTransfers().get(0).units() == 3
                            && restored.pendingTransfers().get(0).movedUnits() == 1L,
                    "only the acknowledged snapshot submits the exact next remainder");
        } catch (java.io.IOException failure) {
            throw new AssertionError("snapshot store fixture failed", failure);
        }
    }

    private static void allUnsafeCleanupObservationsRetainResidue() {
        assertResidue(TemporaryStorageRuntime.Inspection.waitingContext(),
                TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT);
        assertResidue(TemporaryStorageRuntime.Inspection.stolen(),
                TemporaryStoragePlan.DegradationToken.CONTAINER_STOLEN);
        assertResidue(TemporaryStorageRuntime.Inspection.replaced(alternateIdentity()),
                TemporaryStoragePlan.DegradationToken.CONTAINER_REPLACED);
        assertResidue(TemporaryStorageRuntime.Inspection.nonEmpty(identity()),
                TemporaryStoragePlan.DegradationToken.CONTAINER_NONEMPTY);
        assertResidue(TemporaryStorageRuntime.Inspection.unsafe(identity()),
                TemporaryStoragePlan.DegradationToken.UNSAFE_REMOVAL);
    }

    private static void assertResidue(
            TemporaryStorageRuntime.Inspection inspection,
            TemporaryStoragePlan.DegradationToken expected) {
        FakeSeam seam = new FakeSeam();
        seam.inspection = inspection;
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStorageRuntime.RuntimeResult result = runtime.requestRemoval(seam);
        require(result.code() == TemporaryStoragePlan.ResultCode.RESIDUE
                        && result.degradation() == expected
                        && runtime.state() == TemporaryStoragePlan.State.RESIDUE,
                "unsafe cleanup observation becomes the expected residue token");
        require(seam.events.stream().anyMatch(event -> event.equals("residue:" + expected.name())),
                "residue remains registered through the explicit seam");
        require(!seam.events.contains("delete"), "residue never deletes its waypoint");
    }

    private static void safeRemovalDeletesOnlyAfterVerifiedBreak() {
        FakeSeam seam = new FakeSeam();
        seam.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStorageRuntime.RuntimeResult prepared = runtime.requestRemoval(seam);
        require(prepared.code() == TemporaryStoragePlan.ResultCode.REMOVAL_CHILD_READY,
                "only exact empty safe identity creates a removal child");
        require(runtime.state() == TemporaryStoragePlan.State.REMOVAL_PENDING
                        && !seam.events.contains("delete"),
                "waypoint deletion is fenced behind break verification");

        TemporaryStorageRuntime.RemovalProof proof =
                TemporaryStorageRuntime.RemovalProof.fromSettledBreak(
                        id("break-child"), identity());
        require(runtime.verifyRemovalProof(proof),
                "opaque settled-break proof is accepted before deletion acknowledgement");
        TemporaryStorageRuntime.RemovalProposal proposal = new TemporaryStorageRuntime.RemovalProposal(
                runtime.operationId(), runtime.siteLifecycles().get(0).siteId(), prepared.removalChild(),
                List.of(identity().canonicalPos()), List.of(id("break-receipt")), 0L,
                identity().waypoint().revision(), identity().waypoint().semanticFingerprint(),
                "0".repeat(64));
        TemporaryStorageRuntime.RuntimeResult deleted = runtime.completeRemovalAfterDeletionAck(
                new TemporaryStorageRuntime.RemovalDeleteObservation(
                        proposal, true, TemporaryStoragePlan.DegradationToken.NONE));
        require(deleted.code() == TemporaryStoragePlan.ResultCode.DELETED
                        && runtime.state() == TemporaryStoragePlan.State.DELETED,
                "verified identity-preserving empty removal promotes deletion");

        FakeSeam failedSeam = new FakeSeam();
        failedSeam.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime failed = registered(failedSeam);
        failed.requestRemoval(failedSeam);
        require(!failed.verifyRemovalProof(
                        TemporaryStorageRuntime.RemovalProof.fromSettledBreak(
                                id("wrong-break-child"), identity())),
                "wrong break child cannot authenticate removal");
        TemporaryStorageRuntime.RuntimeResult residue = failed.rejectPreparedRemoval(failedSeam);
        require(residue.code() == TemporaryStoragePlan.ResultCode.RESIDUE
                        && !failedSeam.events.contains("delete"),
                "unverified removal retains residue and cannot delete");
        require(failed.toCheckpointJson().get("removalChildId") == null,
                "residue checkpoint does not retain a live removal child");
    }

    private static void interruptionRoundTripKeepsPendingIdentity() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStoragePlan.ExactStackTransfer exact = new TemporaryStoragePlan.ExactStackTransfer(
                Items.IRON_INGOT,
                "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"),
                2);
        TemporaryStorageRuntime.RuntimeResult created = runtime.createDepositChild(seam, id("demand"), exact);
        require(created.transferChild() != null, "checkpoint fixture has a pending child");
        runtime.interrupt();
        TemporaryStorageRuntime restored = TemporaryStorageRuntime.fromCheckpointJson(
                runtime.toCheckpointJson(), runtime.deadlineEpochMs(), seam.authority);
        require(restored.state() == TemporaryStoragePlan.State.INTERRUPTED
                        && restored.container().equals(runtime.container())
                        && restored.pendingTransfers().equals(runtime.pendingTransfers()),
                "interruption serialization preserves frozen custody and receipt identities");
        restored.resume();
        TemporaryStorageRuntime.RuntimeResult recreated = restored.recreateTransferChild(
                seam,
                restored.pendingTransfers().get(0),
                exact);
        require(restored.enableTransferChild(seam, recreated.transferChild()).transferChild() != null,
                "interrupted transfer requires authority acknowledgement on resume");
        require(recreated.code() == TemporaryStoragePlan.ResultCode.TRANSFER_CHILD_CREATED
                        && recreated.transferChild().receiptId()
                        .equals(runtime.pendingTransfers().get(0).receiptId()),
                "resume reconstructs the same exact-once child receipt rather than reselection");
    }

    private static void checkpointShapeValidationRejectsImpossibleStates() {
        FakeSeam seam = new FakeSeam();
        TemporaryStorageRuntime runtime = registered(seam);
        TemporaryStoragePlan.ExactStackTransfer exact = exactTransfer(4);
        TemporaryStorageRuntime.RuntimeResult created =
                runtime.createDepositChild(seam, id("shape"), exact);
        JsonObject impossible = runtime.toCheckpointJson();
        impossible.addProperty("state", TemporaryStoragePlan.State.REGISTERED.name());
        expectThrows(() -> TemporaryStorageRuntime.fromCheckpointJson(
                        impossible, runtime.deadlineEpochMs(), seam.authority),
                "registered state cannot carry a pending transfer");

        JsonObject duplicate = runtime.toCheckpointJson();
        JsonArray pending = duplicate.getAsJsonArray("pending");
        pending.add(pending.get(0));
        expectThrows(() -> TemporaryStorageRuntime.fromCheckpointJson(
                        duplicate, runtime.deadlineEpochMs(), seam.authority),
                "checkpoint cannot carry two pending intents");

        require(runtime.enableTransferChild(seam, created.transferChild()).transferChild() != null,
                "checkpoint corruption fixture acknowledges its persisted child");
        markTerminal(created.transferChild(), 1, BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        seam.reconciledMovedUnits = 1L;
        require(runtime.prepareSettlementSnapshot(seam, created.transferChild()) != null,
                "checkpoint corruption fixture prepares canonical partial settlement evidence");
        JsonObject canonicalPartial = runtime.toCheckpointJson();
        require(canonicalPartial.getAsJsonObject("pendingSettlement") != null
                        && canonicalPartial.getAsJsonObject("pendingSettlement").has("next"),
                "canonical partial settlement includes its exact remainder intent");

        JsonObject movedMismatch = canonicalPartial.deepCopy();
        movedMismatch.getAsJsonObject("pendingSettlement")
                .getAsJsonObject("settled")
                .addProperty("cumulativeMovedUnits", 2L);
        expectThrows(() -> TemporaryStorageRuntime.fromCheckpointJson(
                        movedMismatch, runtime.deadlineEpochMs(), seam.authority),
                "partial settled receipt must equal cumulative pending movement");

        JsonObject mismatchedSettled = canonicalPartial.deepCopy();
        mismatchedSettled.getAsJsonObject("pendingSettlement")
                .getAsJsonObject("next")
                .getAsJsonObject("key")
                .addProperty("resource", "minecraft:gold_ingot");
        expectThrows(() -> TemporaryStorageRuntime.fromCheckpointJson(
                        mismatchedSettled, runtime.deadlineEpochMs(), seam.authority),
                "partial settled receipt must match the remaining exact intent");
    }

    private static void expectThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static TemporaryStorageRuntime registered(FakeSeam seam) {
        TemporaryStorageRuntime runtime = TemporaryStorageRuntime.start(
                id("operation"), "minecraft:overworld", new BlockPos(10, 64, 10), 1234L);
        require(runtime.bindSite(
                        id("site"), identity().canonicalPos(), identity().secondaryPos()),
                "planned double-chest site is bound before placement");
        TemporaryStorageRuntime.RuntimeResult placement = runtime.onPaidPlacement(
                TemporaryStoragePlan.PlacementProof.fromSettledReceipt(
                        id("placement"), identity()));
        require(placement.code() == TemporaryStoragePlan.ResultCode.PLACEMENT_ACCEPTED,
                "normal paid placement freezes the exact identity");
        require(runtime.registerWaypoint(seam).code() == TemporaryStoragePlan.ResultCode.REGISTERED,
                "waypoint registration is an explicit owner callback");
        return runtime;
    }

    private static TemporaryStoragePlan.ContainerIdentity identity() {
        return new TemporaryStoragePlan.ContainerIdentity(
                "minecraft:overworld",
                new BlockPos(10, 64, 10),
                new BlockPos(11, 64, 10),
                "double_chest",
                "playerengine:inventory_custody",
                "temp-double-chest-token",
                new TemporaryStoragePlan.WaypointIdentity(
                        "minecraft:overworld|10,64,10", "inventory-v1", "fingerprint-v1"));
    }

    private static TemporaryStoragePlan.ContainerIdentity alternateIdentity() {
        return new TemporaryStoragePlan.ContainerIdentity(
                "minecraft:overworld",
                new BlockPos(10, 64, 10),
                null,
                "barrel",
                "playerengine:inventory_custody",
                "temp-barrel-token",
                new TemporaryStoragePlan.WaypointIdentity(
                        "minecraft:overworld|10,64,10", "inventory-v1", "fingerprint-v1"));
    }

    private static TemporaryStoragePlan.ContainerIdentity foreignPlacementIdentity() {
        return new TemporaryStoragePlan.ContainerIdentity(
                "minecraft:overworld",
                new BlockPos(20, 64, 20),
                null,
                "barrel",
                "playerengine:inventory_custody",
                "foreign-barrel-token",
                new TemporaryStoragePlan.WaypointIdentity(
                        "minecraft:overworld|20,64,20", "inventory-v1", "fingerprint-v1"));
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(("temporary-storage-test:" + value)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FakeAuthority implements TemporaryStorageRuntime.CheckpointAuthority {
        private final Map<UUID, TemporaryStorageRuntime.TransferProposal> proposals = new HashMap<>();
        private final Map<UUID, TemporaryStoragePlan.PendingTransfer> pendingByAttempt = new HashMap<>();
        private final Set<UUID> acknowledgements = new HashSet<>();
        private final Map<UUID, TemporaryStorageRuntime.SettlementProposal> settlements = new HashMap<>();
        private final Map<UUID, ResourceReceipt> receipts = new HashMap<>();
        private boolean failPersist;
        private boolean failAck;
        private boolean failAppend;
        private long recoverySequence = 1L;

        @Override
        public long allocateRecoverySequence(
                UUID operationId,
                UUID siteId,
                int partSequence,
                UUID demandId,
                TemporaryStoragePlan.ScanDirection direction) {
            return recoverySequence++;
        }

        @Override
        public boolean persistProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            if (failPersist) {
                failPersist = false;
                return false;
            }
            if (proposal == null) return false;
            TemporaryStorageRuntime.TransferProposal existing =
                    proposals.putIfAbsent(proposal.pending().outerReceiptId(), proposal);
            if (existing != null && !existing.equals(proposal)) return false;
            TemporaryStoragePlan.PendingTransfer prior = pendingByAttempt.putIfAbsent(
                    proposal.pending().attemptId(), proposal.pending());
            return prior == null || prior.equals(proposal.pending());
        }

        @Override
        public boolean acknowledge(TemporaryStorageRuntime.TransferProposal proposal) {
            if (failAck) {
                failAck = false;
                return false;
            }
            if (proposal == null) return false;
            TemporaryStorageRuntime.TransferProposal existing =
                    proposals.get(proposal.pending().outerReceiptId());
            if (existing == null || !existing.pending().equals(proposal.pending())) return false;
            acknowledgements.add(proposal.pending().attemptId());
            return true;
        }

        @Override
        public boolean appendSettlementAndNext(
                TemporaryStorageRuntime.SettlementProposal proposal) {
            if (failAppend) {
                failAppend = false;
                return false;
            }
            if (proposal == null || !acknowledgements.contains(
                    proposal.proposal().pending().attemptId())) return false;
            TemporaryStorageRuntime.SettlementProposal existing = settlements.get(
                    proposal.settled().outerReceiptId());
            if (existing != null) return existing.equals(proposal);
            ResourceReceipt priorReceipt = receipts.get(proposal.receipt().receiptId());
            if (priorReceipt != null && !priorReceipt.equals(proposal.receipt())) return false;
            if (proposal.next() != null) {
                TemporaryStoragePlan.PendingTransfer prior = pendingByAttempt.get(
                        proposal.next().attemptId());
                if (prior != null && !prior.equals(proposal.next())) return false;
            }
            settlements.put(proposal.settled().outerReceiptId(), proposal);
            receipts.putIfAbsent(proposal.receipt().receiptId(), proposal.receipt());
            if (proposal.next() != null) {
                pendingByAttempt.putIfAbsent(proposal.next().attemptId(), proposal.next());
            }
            return true;
        }

        @Override
        public boolean restoreProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            if (proposal == null) return false;
            TemporaryStoragePlan.PendingTransfer known = pendingByAttempt.get(
                    proposal.pending().attemptId());
            if (known != null && !known.equals(proposal.pending())) return false;
            pendingByAttempt.put(proposal.pending().attemptId(), proposal.pending());
            TemporaryStorageRuntime.TransferProposal prior = proposals.putIfAbsent(
                    proposal.pending().outerReceiptId(), proposal);
            return prior == null || prior.equals(proposal);
        }

        @Override
        public boolean restoreAcknowledgement(TemporaryStorageRuntime.TransferProposal proposal) {
            if (!restoreProposal(proposal)) return false;
            acknowledgements.add(proposal.pending().attemptId());
            return true;
        }

        @Override
        public boolean restoreSettledTransfer(
                TemporaryStoragePlan.SettledTransfer settled,
                ResourceReceipt receipt) {
            if (settled == null || receipt == null
                    || !settled.outerReceiptId().equals(receipt.receiptId())
                    || !settled.attemptId().equals(receipt.attemptId())
                    || settled.recoverySequence() != receipt.sequence()) return false;
            ResourceReceipt prior = receipts.putIfAbsent(receipt.receiptId(), receipt);
            return prior == null || prior.equals(receipt);
        }

        @Override
        public boolean restoreSettlement(TemporaryStorageRuntime.SettlementProposal proposal) {
            return proposal != null && pendingByAttempt.containsKey(
                    proposal.proposal().pending().attemptId());
        }
    }

    private static final class FakeSeam implements TemporaryStorageRuntime.Seam {
        private final FakeAuthority authority = new FakeAuthority();
        private TemporaryStorageRuntime.Inspection inspection =
                TemporaryStorageRuntime.Inspection.waitingContext();
        private final List<String> events = new ArrayList<>();
        private boolean identityMatches = true;
        private long reconciledMovedUnits = -1L;

        @Override
        public TemporaryStoragePlan.TransferBaseline captureTransferBaseline(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResourceKey exactKey,
                String displayId,
                int units,
                TemporaryStoragePlan.ScanDirection direction) {
            return direction == TemporaryStoragePlan.ScanDirection.DEPOSIT
                    ? new TemporaryStoragePlan.TransferBaseline(
                    TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL,
                    expected.custodyProtocolId(), 64L, 0L)
                    : new TemporaryStoragePlan.TransferBaseline(
                    expected.custodyProtocolId(),
                    TemporaryStorageRuntime.BOT_CUSTODY_PROTOCOL, 64L, 0L);
        }

        @Override
        public TemporaryStorageRuntime.CheckpointAuthority checkpointAuthority() {
            return authority;
        }

        @Override
        public TemporaryStorageRuntime.Inspection inspect(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("inspect");
            return inspection;
        }

        @Override
        public TemporaryStorageRuntime.SeamResult registerWaypoint(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("register");
            return TemporaryStorageRuntime.SeamResult.success();
        }

        @Override
        public TemporaryStorageRuntime.SeamResult retainResidue(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStoragePlan.DegradationToken reason) {
            events.add("residue:" + reason.name());
            return TemporaryStorageRuntime.SeamResult.success();
        }

        @Override
        public TemporaryStorageRuntime.RemovalChild createRemovalChild(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("break");
            return new TemporaryStorageRuntime.RemovalChild(id("break-child"), expected);
        }

        @Override
        public TemporaryStorageRuntime.RemovalDeleteObservation observeOrDeleteWaypoint(
                TemporaryStorageRuntime.RemovalProposal proposal) {
            events.add("delete");
            return new TemporaryStorageRuntime.RemovalDeleteObservation(
                    proposal, true, TemporaryStoragePlan.DegradationToken.NONE);
        }

        @Override
        public boolean verifyTransferIdentity(
                TemporaryStoragePlan.ContainerIdentity expected,
                com.player2.playerengine.containeraccess.ResolvedContainer live) {
            return identityMatches && live != null
                    && expected.canonicalPos().equals(live.canonicalPos())
                    && java.util.Objects.equals(expected.secondaryPos(), live.secondaryPos())
                    && expected.kindToken().equals(live.kind().token());
        }

        @Override
        public TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child) {
            return identityMatches
                    ? TemporaryStorageRuntime.TransferReconciliation.success(
                    reconciledMovedUnits >= 0L
                            ? reconciledMovedUnits : child.exactTransfer().units())
                    : new TemporaryStorageRuntime.TransferReconciliation(
                    false, false, false, 0L);
        }
    }
}
