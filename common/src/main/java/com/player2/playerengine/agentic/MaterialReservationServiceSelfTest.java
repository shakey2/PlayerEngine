package com.player2.playerengine.agentic;

import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.ClaimMutationSink.WriteResult;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.CustodyTransferJournal;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Framework-free lifecycle checks for strict dual-mode reservation selection. */
public final class MaterialReservationServiceSelfTest {

    private MaterialReservationServiceSelfTest() {}

    public static void runAll() {
        compatibilityMatrixPreservesLegacyAndScopesDurableInventory();
        liveInventoryReadsPreserveReservationAuthority();
        typedDurableReadsFailClosed();
        promotionKeepsOneFacadeAndTerminalReleaseReturnsToLegacy();
        selectingAnotherOperationIsRejected();
        terminalReleaseIsPolledUntilDurablyReleased();
        exactKeyDebitPreparesResumesAndRetriesIdempotently();
        externalPlacePrepareAndReconcileIsMutationFreeAndIdempotent();
    }

    public static void main(String[] args) {
        runAll();
    }

    private static void compatibilityMatrixPreservesLegacyAndScopesDurableInventory() {
        Item coal = Items.COAL;
        MaterialReservationService legacy = new MaterialReservationService();
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 10) == 10,
                "legacy broad free must retain the supplied tracked count");
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 4) == 4,
                "legacy inventory-only free must retain the supplied carried count");
        require(legacy.reserveWithHeld(coal, 6, 10) == 6,
                "legacy reserve must preserve grant/clamp behavior");
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 10) == 4,
                "legacy broad free must subtract the aggregate reservation");
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 4) == 0,
                "legacy inventory-only free must clamp the aggregate reservation to carried stock");
        legacy.release(coal, 0);
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 10) == 4,
                "legacy nonpositive release must remain a no-op");
        legacy.release(coal, 2);
        require(legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 10) == 6,
                "legacy release must preserve clamped aggregate decrement");
        legacy.clear();
        require(!legacy.hasLegacyReservations()
                        && legacy.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 10) == 10,
                "legacy clear must clear only the aggregate map");

        ResourceKey key = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract ownerContract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyContract containerContract = new CustodyContract(
                "playerengine:container", CustodyContract.Scope.VANILLA_CONTAINER,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity owner = CustodyIdentity.of(ownerContract, "matrix-owner");
        CustodyIdentity container = CustodyIdentity.of(containerContract, "matrix-container");
        DesiredClaim ownerClaim = consumptiveClaim(
                "matrix-owner-demand", key, 2L, ownerContract, owner, "build_schematic", 0);
        DesiredClaim containerClaim = consumptiveClaim(
                "matrix-container-demand", key, 1L, containerContract, container, "build_schematic", 1);
        UUID operationId = id("matrix-operation");
        LiveCustodyObserver observer = request -> new LiveClaimObservation(
                request.expectedEpoch(),
                List.of(
                        new LiveClaimObservation.CustodyContext(
                                owner, LiveClaimObservation.ContextState.AVAILABLE, "owner_available"),
                        new LiveClaimObservation.CustodyContext(
                                container, LiveClaimObservation.ContextState.AVAILABLE, "container_available")),
                List.of(
                        new LiveClaimObservation.ObservedStock(
                                owner, key, 5L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED),
                        new LiveClaimObservation.ObservedStock(
                                container, key, 7L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED)));
        ClaimBackedReservationService authority = openClaims(
                operationId, List.of(ownerClaim, containerClaim), observer,
                ClaimMutationSink.detachedFixture(new StoredSink()));
        MaterialReservationService durable = new MaterialReservationService();
        durable.installDurableAuthority(operationId, authority);
        durable.enterDurableStep(operationId, "build_schematic", id("matrix-attempt"));

        require(durable.freeWithHeld(coal, MaterialReservationService.ReadScope.BROAD, 0) == 12,
                "durable broad free must retain the broad claim-backed view");
        MaterialReservationService.ReadResult inventory = durable.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(inventory.status() == MaterialReservationService.ReadStatus.DURABLE_AVAILABLE
                        && inventory.freeUnits() == 3,
                "durable inventory-only free must exclude container custody and protect the current claim");
        require(durable.freeWithHeld(coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0) == 3,
                "legacy-shaped inventory-only reads must use the same scoped durable result");

        List<DesiredClaim> before = authority.desiredClaims();
        require(durable.reserveWithHeld(coal, 4, 99) == 0,
                "durable legacy reserve must be a typed no-op");
        requireLegacyRejection(durable, "legacy_reserve_in_durable_mode");
        durable.release(coal, 2);
        requireLegacyRejection(durable, "legacy_release_in_durable_mode");
        durable.clear();
        requireLegacyRejection(durable, "legacy_clear_in_durable_mode");
        require(durable.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS
                        && authority.desiredClaims().equals(before),
                "durable legacy mutations must not detach or alter claims");
    }

    private static void liveInventoryReadsPreserveReservationAuthority() {
        Item dirt = Items.DIRT;
        MaterialReservationService legacy = new MaterialReservationService();
        require(legacy.reserveWithHeld(dirt, 2, 4) == 2, "fixture must reserve two carried blocks");
        MaterialReservationService.ReadResult before = legacy.readInventoryWithLiveHeld(dirt, 4);
        MaterialReservationService.ReadResult after = legacy.readInventoryWithLiveHeld(dirt, 5);
        require(before.status() == MaterialReservationService.ReadStatus.LEGACY_AVAILABLE
                        && before.freeUnits() == 2 && after.freeUnits() == 3
                        && legacy.readWithHeld(dirt, MaterialReservationService.ReadScope.INVENTORY_ONLY, 4)
                                .freeUnits() == 2,
                "an insertion callback must see fresh stock without releasing existing reservations");
        try {
            legacy.readInventoryWithLiveHeld(dirt, -1);
            throw new AssertionError("negative live stock must be rejected");
        } catch (IllegalArgumentException expected) {
            // A bad observation must not become reservation authority.
        }

        ResourceKey key = ResourceKey.simple("minecraft:item", "minecraft:dirt");
        CustodyContract contract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity custody = CustodyIdentity.of(contract, "live-inventory-owner");
        DesiredClaim claim = consumptiveClaim(
                "live-inventory-demand", key, 2L, contract, custody, "build_schematic", 0);
        AtomicInteger observed = new AtomicInteger(5);
        MaterialReservationService durable = durableLedger(
                id("live-inventory-operation"), List.of(claim),
                request -> availableObservation(custody, key, observed.get()).observe(request),
                ClaimMutationSink.detachedFixture(new StoredSink()), "live-inventory-attempt");
        MaterialReservationService.ReadResult first = durable.readInventoryWithLiveHeld(dirt, 999);
        observed.set(6);
        MaterialReservationService.ReadResult second = durable.readInventoryWithLiveHeld(dirt, 0);
        require(first.status() == MaterialReservationService.ReadStatus.DURABLE_AVAILABLE
                        && first.freeUnits() == 3
                        && second.status() == MaterialReservationService.ReadStatus.DURABLE_AVAILABLE
                        && second.freeUnits() == 4,
                "durable live reads must recount authoritative custody and subtract claims, ignoring caller totals");
    }

    private static void typedDurableReadsFailClosed() {
        Item coal = Items.COAL;
        ResourceKey key = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract contract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);

        CustodyIdentity pendingCustody = CustodyIdentity.of(contract, "pending-owner");
        DesiredClaim pendingClaim = consumptiveClaim(
                "pending-demand", key, 2L, contract, pendingCustody, "build_schematic", 0);
        PendingRecountSink pendingSink = new PendingRecountSink();
        UUID pendingOperation = id("pending-operation");
        MaterialReservationService pending = durableLedger(
                pendingOperation,
                List.of(pendingClaim),
                availableObservation(pendingCustody, key, 2L),
                pendingSink,
                "pending-attempt");
        MaterialReservationService.ReadResult pendingRead = pending.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(pendingRead.status() == MaterialReservationService.ReadStatus.DURABLE_PENDING
                        && pendingRead.freeUnits() == 0,
                "an unacknowledged durable recount must expose typed pending with zero units");
        MaterialReservationService.ReadResult pendingLive = pending.readInventoryWithLiveHeld(coal, 999);
        require(pendingLive.status() == MaterialReservationService.ReadStatus.DURABLE_PENDING
                        && pendingLive.freeUnits() == 0,
                "a live caller count must not bypass a pending durable recount");
        pendingSink.recount.complete(new ClaimMutationSink.WriteResult(
                ClaimMutationSink.WriteStatus.REJECTED, "write_timeout"));
        MaterialReservationService.ReadResult timedOut = pending.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(timedOut.status() == MaterialReservationService.ReadStatus.DURABLE_UNAVAILABLE
                        && timedOut.freeUnits() == 0
                        && "write_timeout".equals(timedOut.reasonToken()),
                "the write barrier timeout must become a typed unavailable recount");
        MaterialReservationService.ReadResult latched = pending.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(latched.status() == MaterialReservationService.ReadStatus.DURABLE_UNAVAILABLE
                        && latched.freeUnits() == 0
                        && "write_timeout".equals(latched.reasonToken())
                        && pendingSink.reconciliationWrites == 1,
                "a rejected recount must remain latched instead of retrying into fresh authority");
        MaterialReservationService.ReadResult rejectedLive = pending.readInventoryWithLiveHeld(coal, 999);
        require(rejectedLive.status() == MaterialReservationService.ReadStatus.DURABLE_UNAVAILABLE
                        && rejectedLive.freeUnits() == 0 && pendingSink.reconciliationWrites == 1,
                "a live caller count must not retry or bypass a rejected durable recount");

        CustodyIdentity deficitCustody = CustodyIdentity.of(contract, "deficit-owner");
        DesiredClaim deficitClaim = consumptiveClaim(
                "deficit-demand", key, 2L, contract, deficitCustody, "build_schematic", 0);
        UUID deficitOperation = id("deficit-operation");
        MaterialReservationService deficit = durableLedger(
                deficitOperation,
                List.of(deficitClaim),
                availableObservation(deficitCustody, key, 1L),
                ClaimMutationSink.detachedFixture(new StoredSink()),
                "deficit-attempt");
        MaterialReservationService.ReadResult deficitRead = deficit.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(deficitRead.status() == MaterialReservationService.ReadStatus.DURABLE_DEFICIT
                        && deficitRead.freeUnits() == 0 && deficitRead.deficits().size() == 1,
                "a current owner-inventory deficit must expose typed deficit with zero units");
        MaterialReservationService.ReadResult deficitLive = deficit.readInventoryWithLiveHeld(coal, 999);
        require(deficitLive.status() == MaterialReservationService.ReadStatus.DURABLE_DEFICIT
                        && deficitLive.freeUnits() == 0,
                "a live caller count must not bypass a durable deficit");

        CustodyIdentity unavailableCustody = CustodyIdentity.of(contract, "unavailable-owner");
        DesiredClaim unavailableClaim = consumptiveClaim(
                "unavailable-demand", key, 2L, contract, unavailableCustody, "build_schematic", 0);
        UUID unavailableOperation = id("unavailable-operation");
        MaterialReservationService unavailable = durableLedger(
                unavailableOperation,
                List.of(unavailableClaim),
                request -> { throw new IllegalStateException("fixture observer unavailable"); },
                ClaimMutationSink.detachedFixture(new StoredSink()),
                "unavailable-attempt");
        MaterialReservationService.ReadResult unavailableRead = unavailable.readWithHeld(
                coal, MaterialReservationService.ReadScope.INVENTORY_ONLY, 0);
        require(unavailableRead.status() == MaterialReservationService.ReadStatus.DURABLE_UNAVAILABLE
                        && unavailableRead.freeUnits() == 0,
                "an unavailable durable observation must fail closed with zero units");
        MaterialReservationService.ReadResult unavailableLive = unavailable.readInventoryWithLiveHeld(coal, 999);
        require(unavailableLive.status() == MaterialReservationService.ReadStatus.DURABLE_UNAVAILABLE
                        && unavailableLive.freeUnits() == 0,
                "a live caller count must not bypass an unavailable durable observer");
    }

    private static DesiredClaim consumptiveClaim(
            String demandId,
            ResourceKey key,
            long units,
            CustodyContract contract,
            CustodyIdentity custody,
            String stepId,
            int order
    ) {
        ResourceClaim demand = new ResourceClaim(
                id(demandId), new ResourceSelector.Exact(key), units,
                ResourceClaim.ClaimKind.CONSUMPTIVE, contract);
        return DesiredClaim.live(
                demand, stepId, order, false, DesiredClaim.Mode.CONSUME,
                custody, List.of(id(demandId + "-binding")));
    }

    private static LiveCustodyObserver availableObservation(
            CustodyIdentity custody,
            ResourceKey key,
            long units
    ) {
        return request -> new LiveClaimObservation(
                request.expectedEpoch(),
                List.of(new LiveClaimObservation.CustodyContext(
                        custody, LiveClaimObservation.ContextState.AVAILABLE, "available")),
                List.of(new LiveClaimObservation.ObservedStock(
                        custody, key, units, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED)));
    }

    private static MaterialReservationService durableLedger(
            UUID operationId,
            List<DesiredClaim> claims,
            LiveCustodyObserver observer,
            ClaimMutationSink sink,
            String attemptId
    ) {
        ClaimBackedReservationService authority = openClaims(operationId, claims, observer, sink);
        MaterialReservationService ledger = new MaterialReservationService();
        ledger.installDurableAuthority(operationId, authority);
        ledger.enterDurableStep(operationId, "build_schematic", id(attemptId));
        return ledger;
    }

    private static void requireLegacyRejection(MaterialReservationService ledger, String reason) {
        ClaimBackedReservationService.LegacyMutationResult result =
                ledger.lastRejectedLegacyMutation().orElseThrow();
        require(result.status() == ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE
                        && result.affectedUnits() == 0L && result.reasonToken().equals(reason),
                "durable legacy mutation must retain its typed stable rejection");
    }

    private static void promotionKeepsOneFacadeAndTerminalReleaseReturnsToLegacy() {
        UUID operationId = UUID.randomUUID();
        AgenticExecutionMemory memory = new AgenticExecutionMemory();
        MaterialReservationService facade = memory.materialReservations();
        ClaimBackedReservationService authority = open(operationId);

        memory.installDurableMaterialReservations(operationId, authority);
        require(memory.materialReservations() == facade, "durable selection must promote the existing facade");
        require(facade.mode() == MaterialReservationService.Mode.DURABLE_CLAIMS,
                "facade must expose durable mode");

        UUID attemptId = UUID.randomUUID();
        memory.enterDurableMaterialStep(operationId, "step_0", attemptId);
        MaterialReservationService.CurrentStep current = memory.currentDurableMaterialStep().orElseThrow();
        require(current.stepId().equals("step_0") && current.attemptId().equals(attemptId),
                "current step/attempt must be explicit");
        memory.leaveDurableMaterialStep(operationId, "step_0", attemptId);

        ClaimBackedReservationService.TerminalReleaseResult released =
                memory.releaseDurableMaterialReservations(operationId);
        require(released.status() == ClaimBackedReservationService.TerminalReleaseStatus.RELEASED,
                "terminal release must persist before detach");
        require(facade.mode() == MaterialReservationService.Mode.LEGACY_AGGREGATE,
                "released facade must return to legacy mode");
        require(memory.materialReservationOperationId().isEmpty(),
                "released operation identity must be cleared");
    }

    private static void selectingAnotherOperationIsRejected() {
        UUID first = UUID.randomUUID();
        AgenticExecutionMemory memory = new AgenticExecutionMemory();
        memory.installDurableMaterialReservations(first, open(first));
        UUID second = UUID.randomUUID();
        ClaimBackedReservationService secondAuthority = open(second);
        expectThrows(() -> memory.installDurableMaterialReservations(second, secondAuthority));
    }

    private static void terminalReleaseIsPolledUntilDurablyReleased() {
        UUID operationId = UUID.randomUUID();
        PendingReleaseSink sink = new PendingReleaseSink();
        AgenticExecutionMemory memory = new AgenticExecutionMemory();
        memory.installDurableMaterialReservations(operationId, open(operationId, sink));

        AgenticExecutionMemory.MaterialCleanupResult pending = memory.clearMaterialReservations();
        require(pending.status() == AgenticExecutionMemory.MaterialCleanupStatus.PENDING,
                "terminal cleanup must expose its pending durable write");
        require(!pending.complete(), "pending durable cleanup cannot report completion");
        require(memory.materialReservationOperationId().orElseThrow().equals(operationId),
                "pending cleanup retains operation authority");

        sink.release.complete(WriteResult.stored());
        AgenticExecutionMemory.MaterialCleanupResult released =
                memory.pollMaterialReservationCleanup();
        require(released.status() == AgenticExecutionMemory.MaterialCleanupStatus.RELEASED,
                "polling reaches RELEASED only after durable acknowledgement");
        require(released.complete(), "RELEASED is a completed durable cleanup");
        require(memory.materialReservationOperationId().isEmpty(),
                "only RELEASED detaches durable material authority");
    }

    private static void exactKeyDebitPreparesResumesAndRetriesIdempotently() {
        ResourceKey coal = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract contract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity custody = CustodyIdentity.of(contract, "exact-owner");
        ResourceClaim demand = new ResourceClaim(
                id("exact-demand"), new ResourceSelector.Exact(coal), 2L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, contract);
        DesiredClaim desired = DesiredClaim.live(
                demand, "build_schematic", 0, false, DesiredClaim.Mode.CONSUME,
                custody, List.of(id("exact-binding")));
        PreparedPauseSink sink = new PreparedPauseSink();
        ClaimBackedReservationService authority = openExact(desired, sink);
        UUID operationId = authority.operationId();
        UUID attemptId = id("exact-attempt");
        MaterialReservationService first = new MaterialReservationService();
        first.installDurableAuthority(operationId, authority);
        first.enterDurableStep(operationId, "build_schematic", attemptId);

        AtomicInteger physicalDebits = new AtomicInteger();
        DebitMutationPort port = command -> {
            require(command.selector().equals(new ResourceSelector.Exact(coal)),
                    "prepared/live debit must retain the exact resource selector");
            physicalDebits.incrementAndGet();
            return new DebitMutationPort.MutationResult(
                    DebitMutationPort.Status.APPLIED,
                    List.of(new ClaimAllocation.ResourceAmount(coal, command.amount())),
                    "exact_debit_applied", completeJournal(coal, command.amount()));
        };

        MaterialReservationService.DebitStartResult started =
                first.beginCurrentDebit(coal, 2, port);
        require(started.status() == MaterialReservationService.DebitStartStatus.STARTED,
                "exact debit must start from the authenticated claim");
        ClaimBackedReservationService.DebitPoll waiting = started.operation().poll();
        require(waiting.status() == ClaimBackedReservationService.DebitPollStatus.PENDING,
                "debit must stop behind the prepared write acknowledgement");
        require(sink.prepared != null && sink.createCalls == 1,
                "one prepared intent must be durably staged");
        sink.create.complete(WriteResult.stored());

        MaterialReservationService restarted = new MaterialReservationService();
        restarted.installDurableAuthority(operationId, authority);
        restarted.enterDurableStep(operationId, "build_schematic", attemptId);
        MaterialReservationService.DebitStartResult resumed = restarted.resumeCurrentDebit(
                coal, sink.prepared, port);
        require(resumed.status() == MaterialReservationService.DebitStartStatus.STARTED,
                "the persisted prepared intent must reattach to the same child attempt");
        ClaimBackedReservationService.DebitPoll complete = resumed.operation().poll();
        require(complete.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE,
                "resumed exact debit must settle");
        require(complete.result().status() == com.player2.playerengine.agentic.resume.DebitResult.Status.SUCCESS,
                "resumed exact debit must report one durable success");
        require(physicalDebits.get() == 1,
                "prepared restart must execute the keyed physical debit exactly once");

        MaterialReservationService.DebitStartResult replay =
                restarted.beginCurrentDebit(coal, 2, port);
        require(replay.operation() == resumed.operation(),
                "same-attempt exact replay must return the settled operation");
        require(replay.operation().poll().result().status()
                        == com.player2.playerengine.agentic.resume.DebitResult.Status.SUCCESS,
                "same-attempt exact replay must remain terminal");
        require(physicalDebits.get() == 1 && sink.createCalls == 1,
                "terminal replay must not create or execute a second debit");
    }

    private static void externalPlacePrepareAndReconcileIsMutationFreeAndIdempotent() {
        ResourceKey coal = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract contract = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity custody = CustodyIdentity.of(contract, "external-place-owner");
        ResourceClaim demand = new ResourceClaim(
                id("external-place-demand"), new ResourceSelector.Exact(coal), 2L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, contract);
        DesiredClaim desired = DesiredClaim.live(
                demand, "build_schematic", 0, false, DesiredClaim.Mode.CONSUME,
                custody, List.of(id("external-place-binding")));
        PreparedPauseSink sink = new PreparedPauseSink();
        ClaimBackedReservationService authority = openExact(desired, sink);
        UUID operationId = authority.operationId();
        UUID childAttemptId = id("external-place-child-attempt");
        MaterialReservationService ledger = new MaterialReservationService();
        ledger.installDurableAuthority(operationId, authority);
        ledger.enterDurableStep(operationId, "build_schematic", childAttemptId);

        AtomicInteger physicalCalls = new AtomicInteger();
        DebitMutationPort placePort = command -> {
            physicalCalls.incrementAndGet();
            return new DebitMutationPort.MutationResult(
                    DebitMutationPort.Status.REJECTED, List.of(), "unexpected_prepare_mutation");
        };
        MaterialReservationService.PreparedDebitStartResult wrongAttempt = ledger.prepareCurrentDebit(
                coal, 2, id("wrong-child-attempt"), placePort);
        require(wrongAttempt.status()
                        == MaterialReservationService.PreparedDebitStartStatus.CHILD_ATTEMPT_MISMATCH,
                "prepare must reject a non-authenticated child attempt");
        MaterialReservationService.PreparedDebitStartResult prepared = ledger.prepareCurrentDebit(
                coal, 2, childAttemptId, placePort);
        require(prepared.status() == MaterialReservationService.PreparedDebitStartStatus.STARTED,
                "prepare must bind the active root step to the authenticated child attempt");
        require(prepared.operation().poll().status()
                        == ClaimBackedReservationService.PreparedDebitPollStatus.PENDING,
                "prepare must wait for the durable PREPARED write");
        require(sink.prepared != null && physicalCalls.get() == 0,
                "prepare must persist intent without invoking Place mutation");
        sink.create.complete(WriteResult.stored());
        ClaimBackedReservationService.PreparedDebitPoll preparedPoll = prepared.operation().poll();
        require(preparedPoll.status() == ClaimBackedReservationService.PreparedDebitPollStatus.COMPLETE
                        && preparedPoll.result().status()
                        == ClaimBackedReservationService.PreparedDebitStatus.PREPARED,
                "prepare must expose the durable PREPARED intent");
        EffectIntent intent = preparedPoll.result().intent();

        ledger.enterDurableStep(operationId, "build_schematic", childAttemptId);
        MaterialReservationService.PreparedDebitStartResult resumedPrepared =
                ledger.resumePreparedCurrentDebit(coal, childAttemptId, intent);
        ClaimBackedReservationService.PreparedDebitPoll resumedPoll = resumedPrepared.operation().poll();
        require(resumedPrepared.status() == MaterialReservationService.PreparedDebitStartStatus.STARTED
                        && resumedPoll.status() == ClaimBackedReservationService.PreparedDebitPollStatus.COMPLETE
                        && resumedPoll.result().status()
                        == ClaimBackedReservationService.PreparedDebitStatus.PREPARED,
                "restart must reattach the same durable PREPARED exact debit");
        require(physicalCalls.get() == 0,
                "prepared restart must not invoke the external Place mutation");
        require(sink.createCalls == 1,
                "prepared restart must not create a second durable intent");
        intent = resumedPoll.result().intent();

        MaterialReservationService.ExactDebitObservation observation =
                new MaterialReservationService.ExactDebitObservation(
                        coal, 2L, "external_place_exact_observed", CustodyTransferJournal.none());
        MaterialReservationService.DebitReconciliationStartResult reconciliation =
                ledger.reconcileCurrentDebit(coal, childAttemptId, intent, observation);
        ClaimBackedReservationService.DebitPoll settled = reconciliation.operation().poll();
        require(settled.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE
                        && settled.result().status()
                        == com.player2.playerengine.agentic.resume.DebitResult.Status.SUCCESS,
                "external exact observation must durably settle the prepared debit");
        require(physicalCalls.get() == 0,
                "reconciliation must never call the external Place mutation port");

        ledger.enterDurableStep(operationId, "build_schematic", childAttemptId);
        MaterialReservationService.DebitReconciliationStartResult replay =
                ledger.reconcileCurrentDebit(coal, childAttemptId, intent, observation);
        ClaimBackedReservationService.DebitPoll replayed = replay.operation().poll();
        require(replayed.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE
                        && replayed.result().status()
                        == com.player2.playerengine.agentic.resume.DebitResult.Status.ALREADY_RECONCILED,
                "replayed exact observation must remain durably terminal");
        require(physicalCalls.get() == 0,
                "idempotent reconciliation must not invoke Place twice");
    }

    private static ClaimBackedReservationService openExact(
            DesiredClaim desired,
            ClaimMutationSink sink
    ) {
        ResourceKey key = desired.claim().selector().species().get(0);
        CustodyIdentity custody = desired.custodyIdentity();
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(),
                id("exact-operation"),
                id("exact-authority"),
                List.of(desired),
                new ClaimAllocator(),
                request -> new LiveClaimObservation(
                        request.expectedEpoch(),
                        List.of(new LiveClaimObservation.CustodyContext(
                                custody, LiveClaimObservation.ContextState.AVAILABLE, "available")),
                        List.of(new LiveClaimObservation.ObservedStock(
                                custody, key, 2L, 0L, LiveClaimObservation.Evidence.LIVE_OBSERVED))),
                request -> DebitGuard.Decision.authorized(),
                command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.REJECTED, List.of(), "unused_mutation"),
                sink,
                true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "exact debit test authority must open");
        return opened.service();
    }

    private static ClaimBackedReservationService openClaims(
            UUID operationId,
            List<DesiredClaim> claims,
            LiveCustodyObserver observer,
            ClaimMutationSink sink
    ) {
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(),
                operationId,
                id("authority-" + operationId),
                claims,
                new ClaimAllocator(),
                observer,
                request -> DebitGuard.Decision.authorized(),
                command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.REJECTED, List.of(), "unused_mutation"),
                sink,
                true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "compatibility test durable authority must open");
        return opened.service();
    }

    private static com.player2.playerengine.agentic.resume.CustodyTransferJournal completeJournal(
            ResourceKey key,
            long units
    ) {
        String digest = "0000000000000000000000000000000000000000000000000000000000000000";
        com.player2.playerengine.agentic.resume.CustodyTransferJournal.SlotPlan source =
                new com.player2.playerengine.agentic.resume.CustodyTransferJournal.SlotPlan(
                        0, key, units, units, digest);
        com.player2.playerengine.agentic.resume.CustodyTransferJournal.SlotPlan destination =
                new com.player2.playerengine.agentic.resume.CustodyTransferJournal.SlotPlan(
                        0, key, 0L, units, digest);
        return new com.player2.playerengine.agentic.resume.CustodyTransferJournal(
                com.player2.playerengine.agentic.resume.CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER,
                com.player2.playerengine.agentic.resume.CustodyTransferJournal.Phase.DESTINATION_COMMITTED,
                id("source-receipt"), id("destination-receipt"), key, units,
                "test_payload", "AA==", digest, units, 0L,
                List.of(source), List.of(destination));
    }

    private static ClaimBackedReservationService open(UUID operationId) {
        return open(operationId, ClaimMutationSink.detachedFixture(new StoredSink()));
    }

    private static ClaimBackedReservationService open(
            UUID operationId,
            ClaimMutationSink sink
    ) {
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(),
                operationId,
                UUID.randomUUID(),
                List.of(),
                new ClaimAllocator(),
                request -> new LiveClaimObservation(request.expectedEpoch(), List.of(), List.of()),
                request -> DebitGuard.Decision.authorized(),
                command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.REJECTED, List.of(), "unused_mutation"),
                sink,
                true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "test durable authority must open");
        return opened.service();
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class PreparedPauseSink implements ClaimMutationSink {
        private final CompletableFuture<WriteResult> create = new CompletableFuture<>();
        private EffectIntent prepared;
        private int createCalls;

        @Override public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
            this.prepared = prepared;
            createCalls++;
            return create;
        }

        @Override public CompletionStage<WriteResult> advanceIntent(
                EffectIntent expected, EffectIntent next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaim(
                DesiredClaim expected, DesiredClaim next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected, List<DesiredClaim> next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }
    }

    private static final class PendingReleaseSink implements ClaimMutationSink {
        private final CompletableFuture<WriteResult> release = new CompletableFuture<>();

        @Override public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> advanceIntent(
                EffectIntent expected, EffectIntent next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaim(
                DesiredClaim expected, DesiredClaim next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected, List<DesiredClaim> next) {
            return release;
        }
    }

    private static final class PendingRecountSink implements ClaimMutationSink {
        private final CompletableFuture<WriteResult> recount = new CompletableFuture<>();
        private int reconciliationWrites;

        @Override public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            reconciliationWrites++;
            return recount;
        }

        @Override public CompletionStage<WriteResult> createIntent(EffectIntent prepared) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> advanceIntent(
                EffectIntent expected, EffectIntent next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaim(
                DesiredClaim expected, DesiredClaim next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected, List<DesiredClaim> next) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }
    }

    private static final class StoredSink implements ClaimMutationSink.DetachedSynchronousFixture {
        @Override public WriteResult persistReconciliation(ReconciliationReport report) {
            return WriteResult.stored();
        }

        @Override public WriteResult createIntent(EffectIntent prepared) {
            return WriteResult.stored();
        }

        @Override public WriteResult advanceIntent(EffectIntent expected, EffectIntent next) {
            return WriteResult.stored();
        }

        @Override public WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next) {
            return WriteResult.stored();
        }

        @Override public WriteResult replaceClaims(List<DesiredClaim> expected, List<DesiredClaim> next) {
            return WriteResult.stored();
        }
    }

    private static void expectThrows(Runnable action) {
        try {
            action.run();
            throw new AssertionError("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
