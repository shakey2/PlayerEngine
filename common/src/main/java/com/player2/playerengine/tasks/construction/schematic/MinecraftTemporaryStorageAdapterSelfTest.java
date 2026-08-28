package com.player2.playerengine.tasks.construction.schematic;

import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceReceipt;
import com.player2.playerengine.agentic.resume.minecraft.MinecraftResourceKeyAdapter;
import com.player2.playerengine.containeraccess.ContainerKind;
import com.player2.playerengine.containeraccess.ResolvedContainer;
import com.player2.playerengine.containeraccess.ScanReportFormatter;
import com.player2.playerengine.tasks.container.BoundedContainerTransferTask;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

/** Deterministic fake-backend checks for the production adapter's receipt and lease contract. */
public final class MinecraftTemporaryStorageAdapterSelfTest {

    private MinecraftTemporaryStorageAdapterSelfTest() {}

    public static void runAll() {
        planPlacementRegisterTransferResumeRemoveAndDelete();
        supportAndPairChildrenRequireSettledReceipts();
        canonicalCannotPrecedeSupport();
        twoSitesHaveIndependentLifecycle();
        forgedPlacementAndRemovalEvidenceIsRejected();
        foreignLeaseAndRemovalFailureRemainResidue();
        postBreakReplacementOrWaypointRaceLeavesResidue();
        unrelatedWaypointGenerationDriftPreservesRemoval();
        removalDeleteCrashWindowsAreIdempotent();
        secondaryRemovalCrashWindowsRestoreBySite();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("MinecraftTemporaryStorageAdapterSelfTest: all checks passed");
    }

    private static void planPlacementRegisterTransferResumeRemoveAndDelete() {
        FakeBackend backend = new FakeBackend();
        UUID operation = id("adapter-operation");
        BlockPos selected = new BlockPos(10, 64, 10);
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                operation, "minecraft:overworld", selected, 1000L, backend);

        TemporaryStoragePlan.SelectionInput input = adapter.selectionInput(
                List.of(selected), List.of(), List.of(), List.of(), List.of(),
                new TemporaryStoragePlan.StorageNeed(10L, 0L, 27, 1), false);
        TemporaryStoragePlanner.SelectionResult selectedResult = adapter.plan(input);
        require(selectedResult.selected() && selectedResult.positions().equals(List.of(selected)),
                "adapter exposes deterministic legal candidate planning");

        MinecraftTemporaryStorageAdapter.PlacementPlan placement = adapter.placementPlan(selected, null);
        require(placement.accepted() && placement.children().size() == 1
                        && placement.containers().size() == 1,
                "placement plan freezes one exact chest site");
        MinecraftTemporaryStorageAdapter.PlacementChildIntent chest = placement.children().get(0);
        require(adapter.onSettledPlacement(chest, settledPlacement(chest)).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                "placement child cannot enable before durable acknowledgement");
        require(settlePlacement(adapter, chest).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CONTAINER_ACCEPTED,
                "only a keyed terminal placement receipt freezes custody");
        require(adapter.registerWaypoint().code() == TemporaryStoragePlan.ResultCode.REGISTERED,
                "registration is delegated to the backend seam");
        require(adapter.updateWaypoint().accepted(),
                "registered inventory waypoint can refresh under frozen identity");

        TemporaryStoragePlan.ExactStackTransfer exact = new TemporaryStoragePlan.ExactStackTransfer(
                Items.IRON_INGOT, "iron_ingot",
                ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 4);
        TemporaryStorageRuntime.RuntimeResult first = proposeDeposit(
                adapter, id("deposit"), exact);
        require(first.transferChild() != null && first.settledReceipt() == null,
                "deposit exposes an intent, not a pre-effect receipt");
        markTerminal(first.transferChild(), 2, BoundedContainerTransferTask.Outcome.MOVED_PARTIAL);
        backend.reconciledMovedUnits = 2L;
        TemporaryStorageRuntime.RuntimeResult partial = settlePreparedTransfer(
                adapter, first.transferChild());
        require(partial.code() == TemporaryStoragePlan.ResultCode.TRANSFER_PARTIAL
                        && partial.settledTransfer().movedUnits() == 2L
                        && partial.settledTransfer().remainingUnits() == 2L,
                "partial deposit creates cumulative settled evidence and only a remaining intent");
        require(adapter.checkpoint().adapterState().getAsJsonArray("transferJournal").size() == 1,
                "partial transfer appends one durable settlement row");

        adapter.interrupt();
        MinecraftTemporaryStorageAdapter.Checkpoint checkpoint = adapter.checkpoint();
        require(checkpoint.deadlineEpochMs() == 1000L,
                "checkpoint binds the original operation deadline");
        MinecraftTemporaryStorageAdapter restored = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(checkpoint.toJson()), backend, 1000L);
        require(restored.runtime().pendingTransfers().get(0).movedUnits() == 2L,
                "checkpoint preserves partial movement and exact pending identity");
        restored.resumeInterrupted();
        TemporaryStoragePlan.PendingTransfer pending = restored.runtime().pendingTransfers().get(0);
        TemporaryStorageRuntime.RuntimeResult remainder = proposeResume(
                restored, pending, new TemporaryStoragePlan.ExactStackTransfer(
                        Items.IRON_INGOT, "iron_ingot",
                        ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 2));
        markTerminal(remainder.transferChild(), 2, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        backend.reconciledMovedUnits = 2L;
        require(settlePreparedTransfer(restored, remainder.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                "resume settles only the exact remaining deposit");
        require(restored.checkpoint().adapterState().getAsJsonArray("transferJournal").size() == 2,
                "resume appends cumulative completion without overwriting the partial row");

        TemporaryStorageRuntime.RuntimeResult withdraw = proposeWithdraw(
                restored, id("withdraw"), new TemporaryStoragePlan.ExactStackTransfer(
                        Items.IRON_INGOT, "iron_ingot",
                        ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 2));
        markTerminal(withdraw.transferChild(), 2, BoundedContainerTransferTask.Outcome.MOVED_ALL);
        backend.reconciledMovedUnits = 2L;
        require(settlePreparedTransfer(restored, withdraw.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                "withdraw uses the same strict identity and receipt fence");

        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(
                singleIdentityAt(selected));
        TemporaryStorageRuntime.RuntimeResult removal = restored.requestRemoval();
        MinecraftTemporaryStorageStorageRemoval removalData = removalData(restored, removal);
        require(removal.code() == TemporaryStoragePlan.ResultCode.REMOVAL_CHILD_READY
                        && removalData.intent().breakOrder().equals(List.of(selected)),
                "empty proof yields the exact operation-owned single-chest removal intent");
        List<BreakSchematicBlockTask> breaks = List.of(
                settledBreak(removalData.intent(), 0, Blocks.CHEST));
        require(restored.settleRemoval(removalData.intent(), breaks).code()
                        == TemporaryStoragePlan.ResultCode.DELETED
                        && backend.events.indexOf("delete") > backend.events.indexOf("remove"),
                "settled keyed break receipts precede exact waypoint deletion");
    }

    private static void supportAndPairChildrenRequireSettledReceipts() {
        FakeBackend backend = new FakeBackend();
        UUID operation = id("pair-operation");
        BlockPos canonical = new BlockPos(20, 64, 20);
        BlockPos secondary = canonical.east();
        BlockPos support = canonical.below();
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                operation, "minecraft:overworld", canonical, 2000L, backend);
        MinecraftTemporaryStorageAdapter.PlacementPlan plan = adapter.placementPlan(List.of(
                new MinecraftTemporaryStorageAdapter.ContainerRequest(
                        canonical, secondary, support, null)));
        require(plan.accepted() && plan.containers().size() == 1 && plan.children().size() == 3,
                "pair plan carries both chest children and exact dirt support");
        MinecraftTemporaryStorageAdapter.PlacementChildIntent dirt = plan.children().get(0);
        MinecraftTemporaryStorageAdapter.PlacementChildIntent firstChest = plan.children().get(1);
        MinecraftTemporaryStorageAdapter.PlacementChildIntent secondChest = plan.children().get(2);
        require(settlePlacement(adapter, dirt).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CHILD_SETTLED,
                "support advances only from a paid dirt receipt");
        require(settlePlacement(adapter, secondChest).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CHILD_SETTLED,
                "secondary chest is tracked before canonical identity freeze");
        require(settlePlacement(adapter, firstChest).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CONTAINER_ACCEPTED,
                "canonical chest freezes pair identity after both chest receipts");
        require(adapter.registerWaypoint().code() == TemporaryStoragePlan.ResultCode.REGISTERED,
                "pair site registers only after both halves settle");
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identityAt(canonical));
        TemporaryStorageRuntime.RuntimeResult removal = adapter.requestRemoval();
        MinecraftTemporaryStorageStorageRemoval removalData = removalData(adapter, removal);
        require(removalData.intent().breakOrder().size() == 3
                        && removalData.intent().cleanupSupport().contains(support),
                "support dirt is retained as an exact cleanup cell");
        List<BreakSchematicBlockTask> breaks = List.of(
                settledBreak(removalData.intent(), 0, Blocks.CHEST),
                settledBreak(removalData.intent(), 1, Blocks.CHEST),
                settledBreak(removalData.intent(), 2, Blocks.DIRT));
        require(adapter.settleRemoval(removalData.intent(), breaks).code()
                        == TemporaryStoragePlan.ResultCode.DELETED,
                "top-down chest and support removal settles before delete");
    }

    private static void forgedPlacementAndRemovalEvidenceIsRejected() {
        FakeBackend placementBackend = new FakeBackend();
        MinecraftTemporaryStorageAdapter fresh = MinecraftTemporaryStorageAdapter.create(
                id("forged-placement"), "minecraft:overworld", new BlockPos(10, 64, 10), 3000L,
                placementBackend);
        MinecraftTemporaryStorageAdapter.PlacementChildIntent chest =
                fresh.placementPlan(new BlockPos(10, 64, 10), null).children().get(0);
        require(fresh.enablePlacementChild(null, null).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                "null task cannot prove paid placement");
        PlaceSchematicUnitTask forged = settledPlacement(chest);
        setPrivate(forged, "receipt", new PlaceSchematicUnitTask.Receipt(
                chest.operationId(), chest.childId(), chest.target(),
                new MinecraftResourceKeyAdapter().stateFingerprint(Blocks.AIR.defaultBlockState()),
                new MinecraftResourceKeyAdapter().stateFingerprint(Blocks.CHEST.defaultBlockState()), 1, 1,
                true, false));
        require(fresh.enablePlacementChild(acknowledged(fresh, chest), forged).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                "forged debit evidence cannot freeze custody");

        MinecraftTemporaryStorageAdapter.Checkpoint checkpoint = fresh.checkpoint();
        com.google.gson.JsonObject forgedCheckpoint = checkpoint.toJson();
        forgedCheckpoint.getAsJsonObject("adapterState").getAsJsonArray("settledPlacementIds")
                .add(chest.childId().toString());
        boolean rejected = false;
        try {
            MinecraftTemporaryStorageAdapter.resume(
                    MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(forgedCheckpoint),
                    placementBackend, 3000L);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, "checkpoint settlement ids without journal evidence are rejected");
    }

    private static void canonicalCannotPrecedeSupport() {
        FakeBackend backend = new FakeBackend();
        BlockPos canonical = new BlockPos(50, 64, 50);
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                id("canonical-before-support"), "minecraft:overworld", canonical, 4500L, backend);
        MinecraftTemporaryStorageAdapter.PlacementPlan plan = adapter.placementPlan(List.of(
                new MinecraftTemporaryStorageAdapter.ContainerRequest(canonical, canonical.below())));
        MinecraftTemporaryStorageAdapter.PlacementChildIntent dirt = plan.children().get(0);
        MinecraftTemporaryStorageAdapter.PlacementChildIntent chest = plan.children().get(1);
        MinecraftTemporaryStorageAdapter.PlacementIntentAck chestAck = acknowledged(adapter, chest);
        require(adapter.enablePlacementChild(chestAck, settledPlacement(chest)).degradation()
                        == TemporaryStoragePlan.DegradationToken.WAITING_CONTEXT,
                "canonical chest cannot settle before support receipt");
        require(!backend.events.contains("place:CHEST"),
                "canonical-before-support denial has no backend placement acceptance");
        require(settlePlacement(adapter, dirt).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CHILD_SETTLED,
                "support can settle after canonical denial");
        require(adapter.enablePlacementChild(chestAck, settledPlacement(chest)).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CONTAINER_ACCEPTED,
                "canonical settles only after support is journaled");
    }

    private static void twoSitesHaveIndependentLifecycle() {
        FakeBackend backend = new FakeBackend();
        BlockPos first = new BlockPos(60, 64, 60);
        BlockPos second = new BlockPos(70, 64, 70);
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                id("two-sites"), "minecraft:overworld", first, 4600L, backend);
        MinecraftTemporaryStorageAdapter.PlacementPlan plan = adapter.placementPlan(List.of(
                new MinecraftTemporaryStorageAdapter.ContainerRequest(first, first.below()),
                new MinecraftTemporaryStorageAdapter.ContainerRequest(second, second.below())));
        require(plan.accepted() && plan.containers().size() == 2,
                "two selected sites are retained independently");
        for (MinecraftTemporaryStorageAdapter.PlannedContainer site : plan.containers()) {
            for (MinecraftTemporaryStorageAdapter.PlacementChildIntent child : site.children()) {
                require(settlePlacement(adapter, child).code()
                                != MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                        "every selected site part settles through its own journal row");
            }
        }
        backend.registerDegradation = TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED;
        TemporaryStorageRuntime.RuntimeResult primaryRegistration = adapter.registerWaypoint();
        require(primaryRegistration.code() == TemporaryStoragePlan.ResultCode.REGISTERED
                        && primaryRegistration.degradation()
                        == TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED,
                "primary site preserves accepted index degradation");
        UUID secondarySite = plan.containers().get(1).siteId();
        TemporaryStorageRuntime.SeamResult secondaryRegistration =
                adapter.registerSiteWaypoint(secondarySite);
        require(secondaryRegistration.accepted()
                        && secondaryRegistration.token()
                        == TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED,
                "secondary site preserves accepted index degradation");
        require(adapter.selectSite(secondarySite),
                "secondary site can own an independent transfer chain");
        TemporaryStorageRuntime.RuntimeResult secondaryTransfer = proposeDeposit(
                adapter, id("secondary-transfer"), new TemporaryStoragePlan.ExactStackTransfer(
                        Items.IRON_INGOT, "iron_ingot",
                        ResourceKey.simple("minecraft:item", "minecraft:iron_ingot"), 1));
        markTerminal(secondaryTransfer.transferChild(), 1,
                BoundedContainerTransferTask.Outcome.MOVED_ALL);
        backend.reconciledMovedUnits = 1L;
        require(settlePreparedTransfer(adapter, secondaryTransfer.transferChild()).code()
                        == TemporaryStoragePlan.ResultCode.TRANSFER_SETTLED,
                "secondary site transfer settles under its own custody identity");
        FakeBackend freshBackend = new FakeBackend(backend.authority);
        freshBackend.inspection = backend.inspection;
        freshBackend.protectionAllowed = backend.protectionAllowed;
        freshBackend.postRemovalAllowed = backend.postRemovalAllowed;
        MinecraftTemporaryStorageAdapter restored = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(adapter.checkpoint().toJson()),
                freshBackend, 4600L);
        require(restored.runtime().settledTransfers().stream().anyMatch(row ->
                        row.siteId().equals(secondarySite)
                                && row.container().canonicalPos().equals(second)),
                "restart restores the secondary transfer row without primary-site aliasing");
        freshBackend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(
                singleIdentityAt(second));
        MinecraftTemporaryStorageAdapter.RemovalChildIntent removal =
                restored.removalIntent(secondarySite).orElseThrow();
        List<BreakSchematicBlockTask> breaks = new ArrayList<>();
        for (int i = 0; i < removal.breakOrder().size(); i++) {
            breaks.add(settledBreak(removal, i,
                    removal.cleanupSupport().contains(removal.breakOrder().get(i))
                            ? Blocks.DIRT : Blocks.CHEST));
        }
        require(restored.settleSiteRemoval(secondarySite, removal, breaks).code()
                        == TemporaryStoragePlan.ResultCode.DELETED,
                "secondary site removes without borrowing primary runtime state");
        FakeBackend postDeleteBackend = new FakeBackend(backend.authority);
        postDeleteBackend.inspection = freshBackend.inspection;
        MinecraftTemporaryStorageAdapter postDelete = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(restored.checkpoint().toJson()),
                postDeleteBackend, 4600L);
        require(postDelete.siteLifecycles().stream().anyMatch(view ->
                        view.siteId().equals(plan.containers().get(0).siteId())
                                && !view.removalSettled()),
                "primary lifecycle remains independent after secondary deletion");
        require(postDelete.siteLifecycles().stream().anyMatch(view ->
                        view.siteId().equals(secondarySite) && view.removalSettled()
                                && view.identity() != null),
                "post-delete restart retains historical secondary custody and removal evidence");
    }

    private static void foreignLeaseAndRemovalFailureRemainResidue() {
        FakeBackend backend = new FakeBackend();
        backend.protectionAllowed = false;
        MinecraftTemporaryStorageAdapter blocked = MinecraftTemporaryStorageAdapter.create(
                id("foreign-lease"), "minecraft:overworld", new BlockPos(10, 64, 10), 4000L, backend);
        require(!blocked.placementPlan(new BlockPos(10, 64, 10), null).accepted(),
                "foreign hard/soft lease cannot be used by this operation");

        FakeBackend race = new FakeBackend();
        MinecraftTemporaryStorageAdapter owned = MinecraftTemporaryStorageAdapter.create(
                id("foreign-after-plan"), "minecraft:overworld", new BlockPos(11, 64, 11), 4100L, race);
        MinecraftTemporaryStorageAdapter.PlacementChildIntent ownedChest = owned.placementPlan(
                new BlockPos(11, 64, 11), null).children().get(0);
        race.protectionAllowed = false;
        require(settlePlacement(owned, ownedChest).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                "foreign hard/soft replacement cannot settle an already planned child");

        backend.protectionAllowed = true;
        MinecraftTemporaryStorageAdapter adapter = registered(backend, id("removal-failure"));
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult removal = adapter.requestRemoval();
        MinecraftTemporaryStorageStorageRemoval data = removalData(adapter, removal);
        require(adapter.settleRemoval(data.intent(), List.of()).code()
                        == TemporaryStoragePlan.ResultCode.RESIDUE,
                "missing keyed break settlement leaves residue");
        require(!backend.events.contains("delete"), "failed removal cannot delete a waypoint");
    }

    private static void postBreakReplacementOrWaypointRaceLeavesResidue() {
        FakeBackend backend = new FakeBackend();
        MinecraftTemporaryStorageAdapter adapter = registered(backend, id("post-break-race"));
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult removal = adapter.requestRemoval();
        MinecraftTemporaryStorageStorageRemoval data = removalData(adapter, removal);
        backend.postRemovalAllowed = false;
        List<BreakSchematicBlockTask> breaks = List.of(
                settledBreak(data.intent(), 0, Blocks.CHEST),
                settledBreak(data.intent(), 1, Blocks.CHEST));
        require(adapter.settleRemoval(data.intent(), breaks).code()
                        == TemporaryStoragePlan.ResultCode.RESIDUE,
                "post-break replacement/waypoint race leaves residue");
        require(!backend.events.contains("delete"), "post-break race cannot delete waypoint");
    }

    private static void removalDeleteCrashWindowsAreIdempotent() {
        FakeBackend backend = new FakeBackend();
        MinecraftTemporaryStorageAdapter adapter = registered(backend, id("delete-effect-crash"));
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult removal = adapter.requestRemoval();
        MinecraftTemporaryStorageAdapter.RemovalChildIntent intent =
                adapter.removalIntent(removal).orElseThrow();
        List<BreakSchematicBlockTask> breaks = List.of(
                settledBreak(intent, 0, Blocks.CHEST),
                settledBreak(intent, 1, Blocks.CHEST));
        backend.authority.failDeleteEffectAppend = true;
        backend.deleteDegradation = TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED;
        TemporaryStorageRuntime.RuntimeResult first = adapter.settleRemoval(intent, breaks);
        require(first.code() == TemporaryStoragePlan.ResultCode.REJECTED
                        && adapter.runtime().state() == TemporaryStoragePlan.State.REMOVAL_PENDING
                        && backend.deleteCalls == 1,
                "delete-effect append failure retains a retryable BREAK_SETTLED phase");

        MinecraftTemporaryStorageAdapter.Checkpoint breakSettled = adapter.checkpoint();
        FakeBackend replayBackend = new FakeBackend(backend.authority);
        replayBackend.inspection = backend.inspection;
        replayBackend.deleteApplied = true;
        replayBackend.deleteReceiptAvailable = true;
        replayBackend.removalFootprintGone = true;
        replayBackend.deleteDegradation = backend.deleteDegradation;
        MinecraftTemporaryStorageAdapter restored = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(breakSettled.toJson()),
                replayBackend, 5000L);
        TemporaryStorageRuntime.RuntimeResult replayed = restored.settleRemoval(
                restored.pendingRemovalIntent().orElseThrow(), List.of());
        require(replayed.code() == TemporaryStoragePlan.ResultCode.DELETED
                        && replayed.degradation()
                        == TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED
                        && replayBackend.deleteCalls == 0,
                "BREAK_SETTLED restore observes the same delete and preserves index degradation");

        FakeBackend preDeleteBackend = new FakeBackend();
        MinecraftTemporaryStorageAdapter preDeleteAdapter = registered(
                preDeleteBackend, id("break-settled-before-delete"));
        preDeleteBackend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult preDeleteRemoval = preDeleteAdapter.requestRemoval();
        MinecraftTemporaryStorageAdapter.RemovalChildIntent preDeleteIntent =
                preDeleteAdapter.removalIntent(preDeleteRemoval).orElseThrow();
        List<BreakSchematicBlockTask> preDeleteBreaks = List.of(
                settledBreak(preDeleteIntent, 0, Blocks.CHEST),
                settledBreak(preDeleteIntent, 1, Blocks.CHEST));
        preDeleteBackend.failBeforeDeleteOnce = true;
        require(preDeleteAdapter.settleRemoval(preDeleteIntent, preDeleteBreaks).code()
                        == TemporaryStoragePlan.ResultCode.REJECTED
                        && preDeleteBackend.deleteCalls == 0,
                "BREAK_SETTLED can checkpoint before waypoint deletion begins");
        MinecraftTemporaryStorageAdapter.Checkpoint preDeleteCheckpoint =
                preDeleteAdapter.checkpoint();
        FakeBackend preDeleteReplay = new FakeBackend(preDeleteBackend.authority);
        preDeleteReplay.inspection = preDeleteBackend.inspection;
        preDeleteReplay.removalFootprintGone = true;
        MinecraftTemporaryStorageAdapter preDeleteRestored =
                MinecraftTemporaryStorageAdapter.resume(
                        MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(
                                preDeleteCheckpoint.toJson()), preDeleteReplay, 5000L);
        require(preDeleteRestored.settleRemoval(
                        preDeleteRestored.pendingRemovalIntent().orElseThrow(), List.of()).code()
                        == TemporaryStoragePlan.ResultCode.DELETED
                        && preDeleteReplay.deleteCalls == 1,
                "pre-delete BREAK_SETTLED restore authenticates AIR cells and exact waypoint");

        FakeBackend ackBackend = new FakeBackend();
        MinecraftTemporaryStorageAdapter ackAdapter = registered(
                ackBackend, id("deletion-ack-crash"));
        ackBackend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult ackRemoval = ackAdapter.requestRemoval();
        MinecraftTemporaryStorageAdapter.RemovalChildIntent ackIntent =
                ackAdapter.removalIntent(ackRemoval).orElseThrow();
        List<BreakSchematicBlockTask> ackBreaks = List.of(
                settledBreak(ackIntent, 0, Blocks.CHEST),
                settledBreak(ackIntent, 1, Blocks.CHEST));
        ackBackend.authority.failDeletionAck = true;
        require(ackAdapter.settleRemoval(ackIntent, ackBreaks).code()
                        == TemporaryStoragePlan.ResultCode.REJECTED
                        && ackBackend.deleteCalls == 1,
                "deletion-ack failure retains DELETE_EFFECT_OBSERVED");
        MinecraftTemporaryStorageAdapter.Checkpoint observed = ackAdapter.checkpoint();
        FakeBackend ackReplayBackend = new FakeBackend(ackBackend.authority);
        ackReplayBackend.inspection = ackBackend.inspection;
        ackReplayBackend.deleteApplied = true;
        ackReplayBackend.deleteReceiptAvailable = true;
        ackReplayBackend.removalFootprintGone = true;
        MinecraftTemporaryStorageAdapter ackRestored = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(observed.toJson()),
                ackReplayBackend, 5000L);
        require(ackRestored.settleRemoval(
                        ackRestored.pendingRemovalIntent().orElseThrow(), List.of()).code()
                        == TemporaryStoragePlan.ResultCode.DELETED
                        && ackReplayBackend.deleteCalls == 0
                        && !ackReplayBackend.events.contains("observe-delete")
                        && ackReplayBackend.releaseCalls == 0,
                "DELETE_EFFECT_OBSERVED restore retries only acknowledgement");
        MinecraftTemporaryStorageAdapter.Checkpoint terminal = ackRestored.checkpoint();
        MinecraftTemporaryStorageAdapter afterAck = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(terminal.toJson()),
                ackReplayBackend, 5000L);
        require(afterAck.runtime().state() == TemporaryStoragePlan.State.DELETED
                        && ackReplayBackend.releaseCalls == 1
                        && !ackReplayBackend.deleteReceiptAvailable,
                "durable terminal checkpoint releases the delete receipt, never the in-memory ack");
        MinecraftTemporaryStorageAdapter afterPrune = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(terminal.toJson()),
                ackReplayBackend, 5000L);
        require(afterPrune.runtime().state() == TemporaryStoragePlan.State.DELETED
                        && ackReplayBackend.deleteCalls == 0
                        && ackReplayBackend.releaseCalls == 2,
                "terminal replay remains valid after the exact delete receipt was pruned");
    }

    private static void unrelatedWaypointGenerationDriftPreservesRemoval() {
        FakeBackend backend = new FakeBackend();
        MinecraftTemporaryStorageAdapter adapter = registered(
                backend, id("unrelated-generation-drift"));
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(identity());
        TemporaryStorageRuntime.RuntimeResult removal = adapter.requestRemoval();
        MinecraftTemporaryStorageAdapter.RemovalChildIntent intent =
                adapter.removalIntent(removal).orElseThrow();
        backend.waypointGeneration = 7L;
        List<BreakSchematicBlockTask> breaks = List.of(
                settledBreak(intent, 0, Blocks.CHEST),
                settledBreak(intent, 1, Blocks.CHEST));
        require(adapter.settleRemoval(intent, breaks).code()
                        == TemporaryStoragePlan.ResultCode.DELETED,
                "unrelated waypoint generation drift preserves exact proposal-bound removal");
    }

    private static void secondaryRemovalCrashWindowsRestoreBySite() {
        assertSecondaryRemovalRestart(true, "secondary-break-settled");
        assertSecondaryRemovalRestart(false, "secondary-delete-observed");
    }

    private static void assertSecondaryRemovalRestart(boolean failDeleteEffect, String seed) {
        FakeBackend backend = new FakeBackend();
        BlockPos primary = new BlockPos(80, 64, 80);
        BlockPos secondary = new BlockPos(90, 64, 90);
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                id(seed), "minecraft:overworld", primary, 5000L, backend);
        MinecraftTemporaryStorageAdapter.PlacementPlan plan = adapter.placementPlan(List.of(
                new MinecraftTemporaryStorageAdapter.ContainerRequest(primary, null),
                new MinecraftTemporaryStorageAdapter.ContainerRequest(secondary, null)));
        for (MinecraftTemporaryStorageAdapter.PlannedContainer site : plan.containers()) {
            for (MinecraftTemporaryStorageAdapter.PlacementChildIntent child : site.children()) {
                require(settlePlacement(adapter, child).code()
                                != MinecraftTemporaryStorageAdapter.PlacementSettlementCode.REJECTED,
                        "secondary restart fixture placement settles");
            }
        }
        require(adapter.registerWaypoint().code() == TemporaryStoragePlan.ResultCode.REGISTERED,
                "secondary restart primary waypoint registers");
        UUID siteId = plan.containers().get(1).siteId();
        require(adapter.registerSiteWaypoint(siteId).accepted(),
                "secondary restart site waypoint registers");
        backend.inspection = TemporaryStorageRuntime.Inspection.exactEmpty(
                singleIdentityAt(secondary));
        MinecraftTemporaryStorageAdapter.RemovalChildIntent intent =
                adapter.removalIntent(siteId).orElseThrow();
        List<BreakSchematicBlockTask> breaks = new ArrayList<>();
        for (int i = 0; i < intent.breakOrder().size(); i++) {
            breaks.add(settledBreak(intent, i, Blocks.CHEST));
        }
        backend.deleteDegradation = TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED;
        backend.authority.failDeleteEffectAppend = failDeleteEffect;
        backend.authority.failDeletionAck = !failDeleteEffect;
        require(adapter.settleSiteRemoval(siteId, intent, breaks).code()
                        == TemporaryStoragePlan.ResultCode.REJECTED
                        && backend.deleteCalls == 1,
                "secondary removal stops at the injected intermediate phase");
        MinecraftTemporaryStorageAdapter.Checkpoint checkpoint = adapter.checkpoint();
        FakeBackend replay = new FakeBackend(backend.authority);
        replay.inspection = backend.inspection;
        replay.deleteApplied = true;
        replay.deleteReceiptAvailable = true;
        // Only the secondary site's checkpoint phase is historical; the primary site remains live.
        replay.deleteDegradation = backend.deleteDegradation;
        MinecraftTemporaryStorageAdapter restored = MinecraftTemporaryStorageAdapter.resume(
                MinecraftTemporaryStorageAdapter.Checkpoint.fromJson(checkpoint.toJson()), replay, 5000L);
        MinecraftTemporaryStorageAdapter.RemovalChildIntent restoredIntent =
                restored.removalIntent(siteId).orElseThrow();
        MinecraftTemporaryStorageAdapter.SiteRemovalResult result =
                restored.settleSiteRemoval(siteId, restoredIntent, List.of());
        require(result.code() == TemporaryStoragePlan.ResultCode.DELETED
                        && result.degradation()
                        == TemporaryStoragePlan.DegradationToken.WAYPOINT_INDEX_DEGRADED
                        && replay.deleteCalls == 0,
                "secondary removal restores by exact site phase without borrowing primary state");
    }

    private static MinecraftTemporaryStorageAdapter registered(FakeBackend backend, UUID operation) {
        BlockPos position = identity().canonicalPos();
        MinecraftTemporaryStorageAdapter adapter = MinecraftTemporaryStorageAdapter.create(
                operation, "minecraft:overworld", position, 5000L, backend);
        MinecraftTemporaryStorageAdapter.PlacementPlan plan = adapter.placementPlan(List.of(
                new MinecraftTemporaryStorageAdapter.ContainerRequest(
                        position, position.east(), null, null)));
        require(plan.accepted() && plan.children().size() == 2,
                "fixture freezes an explicit double-chest site");
        require(settlePlacement(adapter, plan.children().get(1)).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CHILD_SETTLED,
                "fixture secondary chest must settle before the canonical half");
        require(settlePlacement(adapter, plan.children().get(0)).code()
                        == MinecraftTemporaryStorageAdapter.PlacementSettlementCode.CONTAINER_ACCEPTED,
                "fixture placement must use task receipt");
        require(adapter.registerWaypoint().code() == TemporaryStoragePlan.ResultCode.REGISTERED,
                "fixture registration must succeed");
        return adapter;
    }

    private record MinecraftTemporaryStorageStorageRemoval(
            MinecraftTemporaryStorageAdapter.RemovalChildIntent intent) {}

    private static MinecraftTemporaryStorageStorageRemoval removalData(
            MinecraftTemporaryStorageAdapter adapter,
            TemporaryStorageRuntime.RuntimeResult result) {
        return new MinecraftTemporaryStorageStorageRemoval(
                adapter.removalIntent(result).orElseThrow());
    }

    private static MinecraftTemporaryStorageAdapter.PlacementIntentAck acknowledged(
            MinecraftTemporaryStorageAdapter adapter,
            MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
        MinecraftTemporaryStorageAdapter.PlacementIntentProposal proposal =
                adapter.proposePlacementIntent(intent).orElseThrow();
        return adapter.acknowledgePlacementIntent(proposal).orElseThrow();
    }

    private static MinecraftTemporaryStorageAdapter.PlacementSettlementResult settlePlacement(
            MinecraftTemporaryStorageAdapter adapter,
            MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
        return adapter.enablePlacementChild(acknowledged(adapter, intent), settledPlacement(intent));
    }

    private static TemporaryStorageRuntime.RuntimeResult proposeDeposit(
            MinecraftTemporaryStorageAdapter adapter,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal =
                adapter.proposeDepositTransfer(demandId, exact).orElseThrow();
        return adapter.enableTransferChild(
                adapter.acknowledgeTransferIntent(proposal).orElseThrow());
    }

    private static TemporaryStorageRuntime.RuntimeResult proposeWithdraw(
            MinecraftTemporaryStorageAdapter adapter,
            UUID demandId,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal =
                adapter.proposeWithdrawTransfer(demandId, exact).orElseThrow();
        return adapter.enableTransferChild(
                adapter.acknowledgeTransferIntent(proposal).orElseThrow());
    }

    private static TemporaryStorageRuntime.RuntimeResult proposeResume(
            MinecraftTemporaryStorageAdapter adapter,
            TemporaryStoragePlan.PendingTransfer pending,
            TemporaryStoragePlan.ExactStackTransfer exact) {
        MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal =
                adapter.proposeTransferResume(pending, exact).orElseThrow();
        return adapter.enableTransferChild(
                adapter.acknowledgeTransferIntent(proposal).orElseThrow());
    }

    private static TemporaryStorageRuntime.RuntimeResult settlePreparedTransfer(
            MinecraftTemporaryStorageAdapter adapter,
            TemporaryStorageRuntime.TransferChild child) {
        TemporaryStorageRuntime.StorageSettlementSnapshot snapshot =
                adapter.prepareSettlementSnapshot(child);
        require(snapshot != null,
                "terminal exact movement prepares one adapter settlement snapshot");
        try {
            SchematicTemporaryStorageCheckpointStore store =
                    new SchematicTemporaryStorageCheckpointStore(
                            java.nio.file.Files.createTempDirectory(
                                    "minecraft-storage-adapter-settlement"));
            SchematicTemporaryStorageCheckpointStore.TicketReference reference = store.persist(
                    snapshot.operationId(), snapshot.partSequence() + 1L,
                    List.of("outerReceipt=" + snapshot.outerReceiptId(),
                            "movedUnits=" + snapshot.settledTransfer().movedUnits(),
                            "remainingUnits=" + snapshot.settledTransfer().remainingUnits()));
            require(adapter.commitPreparedStorageSnapshot(snapshot, reference),
                    "persisted adapter snapshot binds before acknowledgement");
            TemporaryStorageRuntime.StorageSettlementTicket ticket =
                    adapter.preparedSettlementTicket().orElseThrow();
            return adapter.acknowledgePreparedStorageSettlement(ticket);
        } catch (java.io.IOException failure) {
            throw new AssertionError(
                    "could not persist adapter settlement snapshot fixture", failure);
        }
    }

    private static PlaceSchematicUnitTask settledPlacement(
            MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
        PlaceSchematicUnitTask task = new PlaceSchematicUnitTask(
                intent.target(), intent.target().below(), Direction.UP,
                intent.expectedBlock().defaultBlockState(), intent.material(), intent.count(),
                intent.operationId(), PlaceSchematicUnitTask.InteractionPolicy.survival(),
                SchematicFaultPoint.Injector.NONE, null, PlaceSchematicUnitTask.PayloadRuntime.NONE,
                intent.childId());
        setPrivate(task, "terminal", true);
        setPrivate(task, "successful", true);
        setPrivate(task, "receipt", new PlaceSchematicUnitTask.Receipt(
                intent.operationId(), intent.childId(), intent.target(),
                new MinecraftResourceKeyAdapter().stateFingerprint(Blocks.AIR.defaultBlockState()),
                new MinecraftResourceKeyAdapter().stateFingerprint(
                        intent.expectedBlock().defaultBlockState()),
                10, 10 - intent.count(), true, true));
        return task;
    }

    private static BreakSchematicBlockTask settledBreak(
            MinecraftTemporaryStorageAdapter.RemovalChildIntent intent,
            int index,
            net.minecraft.world.level.block.Block expectedBlock) {
        UUID key = intent.breakReceiptKeys().get(index);
        BlockPos target = intent.breakOrder().get(index);
        BreakSchematicBlockTask task = new BreakSchematicBlockTask(
                target, expectedBlock.defaultBlockState(), Direction.UP, intent.operationId(),
                state -> true, PlaceSchematicUnitTask.InteractionPolicy.survival(),
                SchematicFaultPoint.Injector.NONE, key);
        setPrivate(task, "terminal", true);
        setPrivate(task, "successful", true);
        setPrivate(task, "receipt", new BreakSchematicBlockTask.Receipt(
                intent.operationId(), key, target, "before",
                new MinecraftResourceKeyAdapter().stateFingerprint(Blocks.AIR.defaultBlockState()), true));
        return task;
    }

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
            boolean paired = child.intent().container().secondaryPos() != null;
            setPrivate(task, "resolved", new ResolvedContainer(
                    new SimpleContainer(paired ? 54 : 27),
                    paired ? ContainerKind.DOUBLE_CHEST : ContainerKind.CHEST,
                    child.intent().container().canonicalPos(),
                    child.intent().container().secondaryPos(), paired ? 54 : 27));
        } catch (ReflectiveOperationException invalidFixture) {
            throw new AssertionError("could not prepare terminal child fixture", invalidFixture);
        }
    }

    private static void setPrivate(Object target, String field, Object value) {
        try {
            Field member = target.getClass().getDeclaredField(field);
            member.setAccessible(true);
            member.set(target, value);
        } catch (ReflectiveOperationException invalidFixture) {
            throw new AssertionError("could not prepare fixture field " + field, invalidFixture);
        }
    }

    private static TemporaryStoragePlan.ContainerIdentity identity() {
        return identityAt(new BlockPos(10, 64, 10));
    }

    private static TemporaryStoragePlan.ContainerIdentity identityAt(BlockPos canonical) {
        BlockPos secondary = canonical.east();
        return new TemporaryStoragePlan.ContainerIdentity(
                "minecraft:overworld", canonical, secondary,
                "double_chest", "playerengine:inventory_custody", "adapter-double-chest",
                new TemporaryStoragePlan.WaypointIdentity(
                        "minecraft:overworld|" + canonical.getX() + "," + canonical.getY() + ","
                                + canonical.getZ(), "inventory-v1", "adapter-fingerprint"));
    }

    private static TemporaryStoragePlan.ContainerIdentity singleIdentityAt(BlockPos canonical) {
        return new TemporaryStoragePlan.ContainerIdentity(
                "minecraft:overworld", canonical, null,
                "chest", "playerengine:inventory_custody", "adapter-chest",
                new TemporaryStoragePlan.WaypointIdentity(
                        "minecraft:overworld|" + canonical.getX() + "," + canonical.getY() + ","
                                + canonical.getZ(), "inventory-v1", "adapter-fingerprint"));
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(("minecraft-temporary-storage-test:" + value)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FakeAuthority implements TemporaryStorageRuntime.CheckpointAuthority {
        private final Map<UUID, TemporaryStorageRuntime.TransferProposal> proposals = new HashMap<>();
        private final Map<UUID, TemporaryStoragePlan.PendingTransfer> pending = new HashMap<>();
        private final Set<UUID> acknowledgements = new HashSet<>();
        private final Map<UUID, TemporaryStorageRuntime.SettlementProposal> settlements = new HashMap<>();
        private long recoverySequence = 1L;
        private final Map<UUID, TemporaryStorageRuntime.RemovalProposal> removalProposals = new HashMap<>();
        private final Set<UUID> removalAcks = new HashSet<>();
        private final Set<UUID> removalSettlements = new HashSet<>();
        private final Map<UUID, TemporaryStorageRuntime.RemovalDeleteObservation> deleteEffects =
                new HashMap<>();
        private final Set<UUID> deletionAcks = new HashSet<>();
        private boolean failDeleteEffectAppend;
        private boolean failDeletionAck;

        @Override
        public long allocateRecoverySequence(
                UUID operationId, UUID siteId, int partSequence, UUID demandId,
                TemporaryStoragePlan.ScanDirection direction) {
            return recoverySequence++;
        }

        @Override
        public boolean persistProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            if (proposal == null) return false;
            TemporaryStorageRuntime.TransferProposal prior = proposals.putIfAbsent(
                    proposal.pending().outerReceiptId(), proposal);
            TemporaryStoragePlan.PendingTransfer priorPending = pending.putIfAbsent(
                    proposal.pending().attemptId(), proposal.pending());
            return (prior == null || prior.equals(proposal))
                    && (priorPending == null || priorPending.equals(proposal.pending()));
        }

        @Override
        public boolean acknowledge(TemporaryStorageRuntime.TransferProposal proposal) {
            TemporaryStorageRuntime.TransferProposal known = proposal == null ? null
                    : proposals.get(proposal.pending().outerReceiptId());
            if (known == null || !known.pending().equals(proposal.pending())) return false;
            acknowledgements.add(proposal.pending().attemptId());
            return true;
        }

        @Override
        public boolean appendSettlementAndNext(
                TemporaryStorageRuntime.SettlementProposal proposal) {
            if (proposal == null || !acknowledgements.contains(
                    proposal.proposal().pending().attemptId())) return false;
            TemporaryStorageRuntime.SettlementProposal prior = settlements.putIfAbsent(
                    proposal.settled().outerReceiptId(), proposal);
            if (prior != null) return prior.equals(proposal);
            if (proposal.next() != null) {
                TemporaryStoragePlan.PendingTransfer priorPending = pending.putIfAbsent(
                        proposal.next().attemptId(), proposal.next());
                if (priorPending != null && !priorPending.equals(proposal.next())) return false;
            }
            return true;
        }

        @Override
        public boolean restoreProposal(TemporaryStorageRuntime.TransferProposal proposal) {
            return persistProposal(proposal);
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
            return settled != null && receipt != null
                    && settled.outerReceiptId().equals(receipt.receiptId())
                    && settled.attemptId().equals(receipt.attemptId())
                    && settled.recoverySequence() == receipt.sequence();
        }

        @Override
        public boolean restoreSettlement(TemporaryStorageRuntime.SettlementProposal proposal) {
            return proposal != null && pending.containsKey(
                    proposal.proposal().pending().attemptId());
        }

        @Override
        public boolean persistRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            if (proposal == null) return false;
            TemporaryStorageRuntime.RemovalProposal prior = removalProposals.putIfAbsent(
                    proposal.siteId(), proposal);
            return prior == null || prior.equals(proposal);
        }

        @Override
        public boolean acknowledgeRemoval(TemporaryStorageRuntime.RemovalProposal proposal) {
            if (proposal == null || !proposal.equals(removalProposals.get(proposal.siteId()))) return false;
            removalAcks.add(proposal.siteId());
            return true;
        }

        @Override
        public boolean appendRemovalSettlement(
                TemporaryStorageRuntime.RemovalProposal proposal, List<UUID> receiptKeys) {
            if (proposal == null || !removalAcks.contains(proposal.siteId())
                    || !proposal.receiptKeys().equals(receiptKeys)) return false;
            removalSettlements.add(proposal.siteId());
            return true;
        }

        @Override
        public boolean appendRemovalDeleteEffect(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            if (failDeleteEffectAppend) {
                failDeleteEffectAppend = false;
                return false;
            }
            if (observation == null
                    || !removalSettlements.contains(observation.proposal().siteId())) return false;
            TemporaryStorageRuntime.RemovalDeleteObservation prior = deleteEffects.putIfAbsent(
                    observation.proposal().siteId(), observation);
            return prior == null || prior.equals(observation);
        }

        @Override
        public boolean acknowledgeRemovalDeletion(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            if (failDeletionAck) {
                failDeletionAck = false;
                return false;
            }
            if (observation == null || !observation.equals(
                    deleteEffects.get(observation.proposal().siteId()))) return false;
            deletionAcks.add(observation.proposal().siteId());
            return true;
        }

        @Override
        public boolean restoreRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            return persistRemovalProposal(proposal);
        }

        @Override
        public boolean restoreRemovalAcknowledgement(TemporaryStorageRuntime.RemovalProposal proposal) {
            if (!restoreRemovalProposal(proposal)) return false;
            removalAcks.add(proposal.siteId());
            return true;
        }

        @Override
        public boolean restoreRemovalSettlement(
                TemporaryStorageRuntime.RemovalProposal proposal, List<UUID> receiptKeys) {
            return appendRemovalSettlement(proposal, receiptKeys);
        }

        @Override
        public boolean restoreRemovalDeleteEffect(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            return appendRemovalDeleteEffect(observation);
        }

        @Override
        public boolean restoreRemovalDeletionAcknowledgement(
                TemporaryStorageRuntime.RemovalDeleteObservation observation) {
            if (!restoreRemovalDeleteEffect(observation)) return false;
            deletionAcks.add(observation.proposal().siteId());
            return true;
        }
    }

    private static final class FakeBackend implements MinecraftTemporaryStorageAdapter.Backend {
        private final FakeAuthority authority;
        private final List<String> events = new ArrayList<>();
        private final Map<BlockPos, TemporaryStoragePlan.ContainerIdentity> plannedIdentities =
                new HashMap<>();
        private TemporaryStorageRuntime.Inspection inspection =
                TemporaryStorageRuntime.Inspection.waitingContext();
        private long reconciledMovedUnits = -1L;
        private boolean protectionAllowed = true;
        private boolean postRemovalAllowed = true;
        private boolean deleteApplied;
        private boolean deleteReceiptAvailable;
        private boolean removalFootprintGone;
        private boolean restoredRemovalProposal;
        private boolean failBeforeDeleteOnce;
        private long waypointGeneration;
        private TemporaryStorageRuntime.RemovalProposal capturedRemovalProposal;
        private int deleteCalls;
        private int releaseCalls;
        private boolean releaseAllowed = true;
        private TemporaryStoragePlan.DegradationToken deleteDegradation =
                TemporaryStoragePlan.DegradationToken.NONE;
        private TemporaryStoragePlan.DegradationToken registerDegradation =
                TemporaryStoragePlan.DegradationToken.NONE;

        private FakeBackend() {
            this(new FakeAuthority());
        }

        private FakeBackend(FakeAuthority authority) {
            this.authority = authority;
        }

        @Override public String dimensionId() { return "minecraft:overworld"; }

        @Override
        public TemporaryStorageRuntime.CheckpointAuthority checkpointAuthority() {
            return authority;
        }

        @Override
        public TemporaryStoragePlan.CandidatePredicates candidatePredicates() {
            return new TemporaryStoragePlan.CandidatePredicates() {
                @Override public boolean isLoaded(BlockPos position) { return true; }
                @Override public boolean hasSupport(BlockPos position) { return true; }
                @Override public boolean protectionAllows(BlockPos position) { return protectionAllowed; }
                @Override public boolean targetAirOrReplaceable(BlockPos position) { return true; }
                @Override public boolean withinBuildHeight(BlockPos position) { return true; }
                @Override public boolean withinWorldBorder(BlockPos position) { return true; }
                @Override public boolean pairCompatible(
                        BlockPos position, List<BlockPos> selected, boolean plannedDoubleChest) { return true; }
            };
        }

        @Override
        public void declarePlacementPlan(
                List<MinecraftTemporaryStorageAdapter.PlannedContainer> containers) {
            plannedIdentities.clear();
            for (MinecraftTemporaryStorageAdapter.PlannedContainer site : containers) {
                TemporaryStoragePlan.ContainerIdentity identity = site.secondary() == null
                        ? singleIdentityAt(site.canonical()) : identityAt(site.canonical());
                plannedIdentities.put(site.canonical(), identity);
                if (site.secondary() != null) plannedIdentities.put(site.secondary(), identity);
            }
        }

        @Override
        public MinecraftTemporaryStorageAdapter.SettledPlacement settlePlacement(
                MinecraftTemporaryStorageAdapter.PlacementChildIntent intent,
                PlaceSchematicUnitTask task) {
            MinecraftTemporaryStorageAdapter.SettledPlacement evidence =
                    MinecraftTemporaryStorageAdapter.Backend.super.settlePlacement(intent, task);
            if (evidence == null || !protectionAllowed) return null;
            events.add("place:" + intent.kind().name());
            if (intent.kind() != MinecraftTemporaryStorageAdapter.PlacementKind.CHEST) return evidence;
            TemporaryStoragePlan.ContainerIdentity identity = plannedIdentities.get(intent.target());
            return identity == null ? null : evidence.withContainer(identity);
        }

        @Override
        public boolean restoreJournalSettlement(
                MinecraftTemporaryStorageAdapter.JournalSettlement row,
                MinecraftTemporaryStorageAdapter.PlacementChildIntent intent) {
            return row != null && intent != null && row.operationId().equals(intent.operationId())
                    && row.intentId().equals(intent.childId()) && row.kind() == intent.kind()
                    && row.target().equals(intent.target())
                    && row.afterFingerprint().equals(new MinecraftResourceKeyAdapter()
                    .stateFingerprint(intent.expectedBlock().defaultBlockState()))
                    && row.itemsBefore() - row.itemsAfter() == intent.count()
                    && (intent.kind() == MinecraftTemporaryStorageAdapter.PlacementKind.DIRT_SUPPORT
                    ? row.container() == null : row.container() != null)
                    && !removalFootprintGone;
        }

        @Override
        public boolean restoreTransferSettlement(
                MinecraftTemporaryStorageAdapter.TransferJournalSettlement settlement) {
            return settlement != null && settlement.container() != null
                    && protectionAllowed && !removalFootprintGone;
        }

        @Override
        public boolean restoreTransferIntent(
                MinecraftTemporaryStorageAdapter.TransferIntentProposal proposal) {
            return proposal != null && protectionAllowed && !removalFootprintGone;
        }

        @Override
        public boolean restoreSiteRegistration(
                MinecraftTemporaryStorageAdapter.PlannedContainer site,
                TemporaryStoragePlan.ContainerIdentity identity) {
            return site != null && identity != null && !removalFootprintGone;
        }

        @Override
        public TemporaryStorageRuntime.SeamResult registerWaypoint(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("register");
            return TemporaryStorageRuntime.SeamResult.success(registerDegradation);
        }

        @Override
        public TemporaryStorageRuntime.SeamResult retainResidue(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStoragePlan.DegradationToken reason) {
            events.add("residue:" + reason.name());
            return TemporaryStorageRuntime.SeamResult.success();
        }

        @Override
        public TemporaryStorageRuntime.Inspection inspect(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("inspect");
            if (!protectionAllowed) return TemporaryStorageRuntime.Inspection.unsafe(expected);
            if (removalFootprintGone) return TemporaryStorageRuntime.Inspection.replaced(null);
            return inspection;
        }

        @Override
        public TemporaryStorageRuntime.RemovalChild createRemovalChild(
                TemporaryStoragePlan.ContainerIdentity expected) {
            events.add("remove");
            return protectionAllowed
                    ? new TemporaryStorageRuntime.RemovalChild(id("remove-child"), expected) : null;
        }

        @Override
        public boolean verifyRemovalPostcondition(
                MinecraftTemporaryStorageAdapter.RemovalChildIntent intent,
                MinecraftTemporaryStorageAdapter.SettledRemoval settlement) {
            return postRemovalAllowed && capturedRemovalProposal != null
                    && capturedRemovalProposal.child().equals(intent.child())
                    && capturedRemovalProposal.waypointGeneration() <= waypointGeneration
                    && MinecraftTemporaryStorageAdapter.Backend.super.verifyRemovalPostcondition(
                    intent, settlement);
        }

        @Override
        public TemporaryStorageRuntime.RemovalDeleteObservation observeOrDeleteWaypoint(
                TemporaryStorageRuntime.RemovalProposal proposal) {
            removalFootprintGone = true;
            if (failBeforeDeleteOnce) {
                failBeforeDeleteOnce = false;
                return null;
            }
            boolean deletedNow = !deleteApplied;
            if (deletedNow) {
                deleteApplied = true;
                deleteReceiptAvailable = true;
                deleteCalls++;
                events.add("delete");
            } else {
                if (!deleteReceiptAvailable) return null;
                events.add("observe-delete");
            }
            return new TemporaryStorageRuntime.RemovalDeleteObservation(
                    proposal, deletedNow, deleteDegradation);
        }

        @Override
        public boolean releaseRemovalFence(TemporaryStorageRuntime.RemovalProposal proposal) {
            releaseCalls++;
            if (!releaseAllowed || !deleteApplied) return false;
            deleteReceiptAvailable = false;
            return true;
        }

        @Override public boolean operationOwnsRemoval(
                TemporaryStoragePlan.ContainerIdentity expected) { return protectionAllowed; }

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
        public TemporaryStorageRuntime.RemovalProposal captureRemovalProposal(
                UUID operationId,
                UUID siteId,
                MinecraftTemporaryStorageAdapter.RemovalChildIntent intent) {
            capturedRemovalProposal = new TemporaryStorageRuntime.RemovalProposal(
                    operationId, siteId, intent.child(), intent.breakOrder(), intent.breakReceiptKeys(),
                    waypointGeneration, intent.frozenWaypointRevision(), intent.frozenWaypointFingerprint(),
                    "0".repeat(64));
            return capturedRemovalProposal;
        }

        @Override
        public boolean restoreRemovalProposal(TemporaryStorageRuntime.RemovalProposal proposal) {
            capturedRemovalProposal = proposal;
            if (proposal != null) waypointGeneration = Math.max(
                    waypointGeneration, proposal.waypointGeneration());
            restoredRemovalProposal = proposal != null
                    && (!deleteApplied || deleteReceiptAvailable);
            return restoredRemovalProposal;
        }

        @Override
        public boolean restoreRemovalSettlement(
                MinecraftTemporaryStorageAdapter.SettledRemoval settlement) {
            return settlement != null && (!deleteApplied
                    || (deleteReceiptAvailable && restoredRemovalProposal));
        }

        @Override
        public boolean verifyTransferIdentity(
                TemporaryStoragePlan.ContainerIdentity expected,
                ResolvedContainer live) {
            return live != null && expected.kindToken().equals(live.kind().token())
                    && expected.canonicalPos().equals(live.canonicalPos())
                    && java.util.Objects.equals(expected.secondaryPos(), live.secondaryPos());
        }

        @Override
        public TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child) {
            return reconciledMovedUnits > 0L
                    ? TemporaryStorageRuntime.TransferReconciliation.success(reconciledMovedUnits)
                    : new TemporaryStorageRuntime.TransferReconciliation(false, false, false, 0L);
        }

        @Override
        public TemporaryStorageRuntime.TransferReconciliation reconcileTransfer(
                TemporaryStoragePlan.ContainerIdentity expected,
                TemporaryStorageRuntime.TransferChild child,
                TemporaryStoragePlan.TransferBaseline baseline) {
            return reconcileTransfer(expected, child);
        }
    }
}
