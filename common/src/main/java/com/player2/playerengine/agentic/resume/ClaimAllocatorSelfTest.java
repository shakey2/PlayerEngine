package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.agentic.resume.ClaimMutationSink.WriteResult;
import com.player2.playerengine.agentic.resume.ClaimMutationSink.WriteStatus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Pure deterministic R3 regression suite; runnable without Minecraft or a loader. */
public final class ClaimAllocatorSelfTest {

    private static final ResourceKey OAK = ResourceKey.simple("minecraft:item", "minecraft:oak_log");
    private static final ResourceKey SPRUCE = ResourceKey.simple("minecraft:item", "minecraft:spruce_log");
    private static final ResourceKey PICKAXE = ResourceKey.simple("minecraft:item", "minecraft:iron_pickaxe");
    private static final CustodyContract CONSUMED = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED, false);
    private static final CustodyContract PRESENCE = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.PRESENCE, true);
    private static final CustodyContract CATALYST = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CATALYST, true);
    private static final CustodyContract BORROW_SHARED = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.BORROWED, true);
    private static final CustodyContract BORROW_EXCLUSIVE = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.BORROWED, false);
    private static final CustodyIdentity INVENTORY = CustodyIdentity.of(CONSUMED, "owner_inventory");

    private ClaimAllocatorSelfTest() {}

    public static void runAll() {
        completedSchematicRefreshesMaterialAuthority();
        exactAndFlexibleGoldenCases();
        limitedConsumersAndSlotPermutation();
        externalAddAndLoss();
        unknownAndReceiptOnlyContext();
        reusableAndDurabilityLifetimes();
        claimantOwnedExposureAndLegacyIsolation();
        staleEpochAndDigest();
        effectIntentTransitions();
        inventoryDebitFaultBoundariesReconcile();
        inventoryCreditFaultBoundariesReconcile();
        persistedCreditRestartBoundaries();
        armedCreditRecoveryPersistsAmbiguityBeforeCleanup();
        multiUnitLossWindowsRemainExplicit();
        nonblockingDebitWaitsForEveryDurableAck();
        boundsAndOverflow();
        explicitDeficitsSurviveStalenessAndDecode();
        mixedPendingProducerCapacityDoesNotDoubleAcquire();
        decodedSummaryHydratesAndReconcilesEveryIntent();
        dueLifecycleAndFreshAttemptAreRequired();
        stepActivationRequiresBoundaryAcknowledgement();
        durableTransferPhasesPersistBeforeClaimReconciliation();
        durableCreditPersistsSourceAndDestinationReceipts();
        creditMutationGateRejectsBeforeInsertion();
        boundedDigestContentIgnoresObservationEpoch();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("ClaimAllocatorSelfTest: all checks passed");
    }

    private static void completedSchematicRefreshesMaterialAuthority() {
        DesiredClaim consumed = consumeClaim("completed-schematic", new ResourceSelector.Exact(OAK),
                1L, "schematic", 0, true).withAdditionalReconciledUnits(1L);
        for (boolean successful : new boolean[] {true, false}) {
        for (List<DesiredClaim> claims : List.of(List.<DesiredClaim>of(), List.of(consumed))) {
            UUID operationId = UUID.randomUUID();
            MutableObserver observer = new MutableObserver();
            FakeSink sink = new FakeSink(claims);
            ClaimBackedReservationService authority = openService(operationId,
                    new ClaimAuthorityRegistry(), claims, observer, sink,
                    command -> { throw new AssertionError("terminal capture debited inventory"); });
            String hash = "0".repeat(64);
            SchematicBuildRecoveryContract.FrozenSpec frozen = new SchematicBuildRecoveryContract.FrozenSpec(
                    "new_build", "catalog_generation_1", hash, hash, hash,
                    "waypoint_1", "in_progress_build", "minecraft:overworld",
                    new TypedValue.CoordinateValue("minecraft:overworld", 1, 64, 2),
                    "north", new SchematicBuildRecoveryContract.Dimensions(2, 3, 4),
                    claims.isEmpty(), false, 4, true, hash);
            RecoveryCheckpoint before = new RecoveryCheckpoint(UUID.randomUUID(), 0, "schematic",
                    RecoveryCheckpoint.Phase.BEFORE_SIDE_EFFECTS, UUID.randomUUID(), 1000L, 100L,
                    SchematicBuildRecoveryContract.CHECKPOINT_CODEC_ID,
                    SchematicBuildRecoveryContract.CODEC_VERSION, SchematicBuildRecoveryContract.step("schematic", frozen, List.of(), List.of(), List.of(), RetryContract.none()).canonicalArgs(), List.of());
            RecoveryCheckpoint complete = new RecoveryCheckpoint(before.checkpointId(), 0, "schematic",
                    RecoveryCheckpoint.Phase.COMPLETE, before.attemptId(), 1000L, 100L,
                    before.checkpointCodecId(), before.checkpointCodecVersion(), before.state(), List.of());
            SchematicMaterialAuthorityView initial = SchematicMaterialAuthorityView.beforeClaims(
                    operationId, claims, authority.allocationEpoch());
            expectThrows(IllegalArgumentException.class,
                    () -> new com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask
                            .SchematicBuildRecoveryProjection(operationId, frozen, complete,
                                    List.of(), List.of(hash), initial),
                    "initial admission view must reject successful COMPLETE capture");
            ChainTicket.ClaimGroup persisted = new ChainTicket.ClaimGroup(claims, List.of(), null, "not_reconciled");
            if (claims.isEmpty()) {
                truth(!SchematicMaterialAuthorityView.rehydrate(operationId, authority, persisted, before)
                                .view().readyForPostClaimEffect(),
                        "empty preflight must retain its pre-claim authority");
            }
            if (!successful && claims.isEmpty()) {
                SchematicMaterialAuthorityView.RehydrateResult preflight =
                        SchematicMaterialAuthorityView.rehydrateForTerminalCapture(
                                operationId, authority, persisted, before, false);
                truth(preflight.ready() && !preflight.view().readyForPostClaimEffect(),
                        "pre-effect failure was forced into post-claim authority");
                continue;
            }
            sink.rejectNextReconciliation = true;
            truth(!SchematicMaterialAuthorityView.rehydrateForTerminalCapture(
                            operationId, authority, persisted, before, successful).ready(),
                    "failed report write authorized terminal capture");
            equal(ClaimBackedReservationService.RecountStatus.PERSIST_REJECTED,
                    authority.recount().status(), "ordinary execution must retain its failed-report latch");
            SchematicMaterialAuthorityView.RehydrateResult refreshed =
                    SchematicMaterialAuthorityView.rehydrateForTerminalCapture(operationId, authority, persisted, before, successful);
            truth(refreshed.ready() && refreshed.view().readyForPostClaimEffect(),
                    "completed physical build must get fresh custody authority");
            new com.player2.playerengine.agentic.resume.minecraft.SchematicBuildRecoveryTask
                    .SchematicBuildRecoveryProjection(operationId, frozen, complete,
                            List.of(), List.of(hash), refreshed.view());
            equal(claims, authority.desiredClaims(), "terminal capture changed material debits");
            truth(!SchematicMaterialAuthorityView.rehydrateForTerminalCapture(UUID.randomUUID(),
                            authority, persisted, before, successful).ready(), "wrong operation authorized completion");
        }
        }
    }
    private static void exactAndFlexibleGoldenCases() {
        ClaimAllocator allocator = new ClaimAllocator();
        DesiredClaim flexible = consumeClaim(
                "flex", new ResourceSelector.Finite(List.of(OAK, SPRUCE)), 1L, "flex_step", 0, false);
        DesiredClaim exact = consumeClaim(
                "exact", new ResourceSelector.Exact(OAK), 1L, "exact_step", 1, false);

        ReconciliationReport both = allocator.reconcile(
                List.of(flexible, exact), availableObservation(7L,
                        live(OAK, 1L, 0L), live(SPRUCE, 1L, 0L)));
        equal(1L, allocated(both, exact.claimId(), OAK), "exact oak must receive oak");
        equal(1L, allocated(both, flexible.claimId(), SPRUCE), "flexible claim must receive spruce");
        equal(0L, deficit(both, flexible.claimId()), "globally feasible case has no flexible deficit");

        ReconciliationReport oneOak = allocator.reconcile(
                List.of(flexible, exact), availableObservation(8L, live(OAK, 1L, 0L)));
        equal(1L, allocated(oneOak, exact.claimId(), OAK), "exact claim wins the only oak");
        equal(1L, deficit(oneOak, flexible.claimId()), "flexible claim owns the true deficit");
        equal(ClaimObservationStatus.State.DEFICIT, status(oneOak, flexible.claimId()),
                "flexible status must be explicit deficit");

        DesiredClaim pending = new DesiredClaim(
                flexible.claim(), flexible.consumerStepId(), flexible.consumerOrder(), flexible.inFlight(),
                flexible.mode(), DesiredClaim.DurableLifecycle.PLANNED,
                DesiredClaim.ProductionState.PENDING_PRODUCTION, flexible.custodyIdentity(),
                flexible.lifetime(), flexible.speciesPreference(), flexible.sourceBindingIds(), 0L);
        ReconciliationReport pendingReport = allocator.reconcile(
                List.of(pending), availableObservation(9L, live(OAK, 1L, 0L)));
        equal(ClaimObservationStatus.State.PENDING_PRODUCTION, status(pendingReport, pending.claimId()),
                "future producer keeps the claim pending rather than allocating early");
        equal(0, pendingReport.deficits().size(), "pending production is not a live deficit");

        DesiredClaim firstTie = consumeClaim("species-tie-a", flexible.claim().selector(), 1L, "tie", 2, false);
        DesiredClaim secondTie = consumeClaim("species-tie-b", flexible.claim().selector(), 1L, "tie", 2, false);
        DesiredClaim lowerId = firstTie.claimId().toString().compareTo(secondTie.claimId().toString()) < 0
                ? firstTie : secondTie;
        DesiredClaim higherId = lowerId == firstTie ? secondTie : firstTie;
        lowerId = replacePreference(lowerId, List.of(SPRUCE, OAK));
        higherId = replacePreference(higherId, List.of(OAK, SPRUCE));
        ReconciliationReport preferenceReport = allocator.reconcile(
                List.of(lowerId, higherId), availableObservation(10L, live(OAK, 1L, 0L)));
        equal(1L, allocated(preferenceReport, higherId.claimId(), OAK),
                "registered species preference breaks a tie before claim id");
    }

    private static void limitedConsumersAndSlotPermutation() {
        ClaimAllocator allocator = new ClaimAllocator();
        ResourceSelector selector = new ResourceSelector.Finite(List.of(OAK, SPRUCE));
        DesiredClaim early = consumeClaim("early", selector, 2L, "early_step", 0, false);
        DesiredClaim inFlight = consumeClaim("inflight", selector, 2L, "inflight_step", 4, true);

        ReconciliationReport limited = allocator.reconcile(
                List.of(early, inFlight), availableObservation(10L,
                        live(OAK, 1L, 0L), live(SPRUCE, 2L, 0L)));
        equal(3L, allocatedTotal(limited), "one stock unit may be assigned only once");
        equal(2L, allocation(limited, inFlight.claimId()).allocatedUnits(),
                "in-flight consumer wins equal-constraint priority");
        equal(1L, deficit(limited, early.claimId()), "only the true unsatisfied unit is deficit");

        LiveClaimObservation first = availableObservation(11L,
                live(OAK, 1L, 0L), live(SPRUCE, 1L, 0L), live(SPRUCE, 1L, 0L));
        LiveClaimObservation permuted = availableObservation(11L,
                live(SPRUCE, 1L, 0L), live(OAK, 1L, 0L), live(SPRUCE, 1L, 0L));
        ReconciliationReport firstReport = allocator.reconcile(List.of(early, inFlight), first);
        ReconciliationReport permutedReport = allocator.reconcile(List.of(early, inFlight), permuted);
        equal(firstReport.allocations(), permutedReport.allocations(), "allocation must ignore slot order");
        equal(firstReport.deficits(), permutedReport.deficits(), "deficits must ignore slot order");
        equal(firstReport.digest().sha256(), permutedReport.digest().sha256(),
                "digest must ignore slot order");
    }

    private static void externalAddAndLoss() {
        DesiredClaim claim = consumeClaim(
                "external", new ResourceSelector.Exact(OAK), 2L, "consumer", 1, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        ClaimBackedReservationService service = openService(
                id("external-op"), new ClaimAuthorityRegistry(), List.of(claim), observer, sink,
                applyingMutation());

        equal(ClaimBackedReservationService.RecountStatus.FRESH, service.recount().status(),
                "initial recount should be fresh");
        equal(1L, deficit(service.currentReport(), claim.claimId()), "initial missing unit is explicit");
        observer.setAvailable(live(OAK, 2L, 0L));
        service.invalidateEpoch("external_add");
        service.recount();
        equal(0L, deficit(service.currentReport(), claim.claimId()),
                "external addition satisfies without replay");
        observer.setAvailable();
        service.invalidateEpoch("external_loss");
        service.recount();
        equal(2L, deficit(service.currentReport(), claim.claimId()),
                "external loss becomes a claim-owned deficit");
    }

    private static void unknownAndReceiptOnlyContext() {
        ClaimAllocator allocator = new ClaimAllocator();
        DesiredClaim claim = consumeClaim(
                "unknown", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        LiveClaimObservation unknown = new LiveClaimObservation(
                20L,
                List.of(new LiveClaimObservation.CustodyContext(
                        INVENTORY, LiveClaimObservation.ContextState.UNAVAILABLE, "container_unloaded")),
                List.of());
        ReconciliationReport waiting = allocator.reconcile(List.of(claim), unknown);
        equal(ClaimObservationStatus.State.WAITING_CONTEXT, status(waiting, claim.claimId()),
                "unloaded custody waits");
        equal(0, waiting.deficits().size(), "unknown stock must not be fabricated as missing");

        LiveClaimObservation receiptOnly = new LiveClaimObservation(
                21L,
                List.of(availableContext()),
                List.of(new LiveClaimObservation.ObservedStock(
                        INVENTORY, OAK, 1L, 0L, LiveClaimObservation.Evidence.RECEIPT_ONLY)));
        ReconciliationReport receiptReport = allocator.reconcile(List.of(claim), receiptOnly);
        equal(1L, deficit(receiptReport, claim.claimId()),
                "receipt-only evidence contributes zero allocatable stock");

        LiveClaimObservation mismatch = new LiveClaimObservation(
                22L,
                List.of(new LiveClaimObservation.CustodyContext(
                        INVENTORY, LiveClaimObservation.ContextState.IDENTITY_MISMATCH, "container_replaced")),
                List.of());
        ReconciliationReport ambiguous = allocator.reconcile(List.of(claim), mismatch);
        equal(ClaimObservationStatus.State.AMBIGUOUS, status(ambiguous, claim.claimId()),
                "identity mismatch is ambiguity, not deficit");
        equal(0, ambiguous.deficits().size(), "ambiguous custody must not invent missing stock");
    }

    private static void reusableAndDurabilityLifetimes() {
        ClaimAllocator allocator = new ClaimAllocator();
        CustodyIdentity presenceIdentity = CustodyIdentity.of(PRESENCE, "owner_inventory");
        DesiredClaim presenceOne = claim(
                "presence-one", new ResourceSelector.Exact(OAK), 1L, ResourceClaim.ClaimKind.PRESENCE,
                PRESENCE, presenceIdentity, "presence_one", 0, false, DesiredClaim.Mode.PRESENCE,
                new DesiredClaim.Lifetime(0, 2));
        DesiredClaim presenceTwo = claim(
                "presence-two", new ResourceSelector.Exact(OAK), 1L, ResourceClaim.ClaimKind.PRESENCE,
                PRESENCE, presenceIdentity, "presence_two", 1, false, DesiredClaim.Mode.PRESENCE,
                new DesiredClaim.Lifetime(1, 3));
        LiveClaimObservation presenceObservation = observationFor(
                30L, presenceIdentity, live(presenceIdentity, OAK, 1L, 0L));
        ReconciliationReport presenceReport = allocator.reconcile(
                List.of(presenceOne, presenceTwo), presenceObservation);
        equal(1L, allocation(presenceReport, presenceOne.claimId()).allocatedUnits(),
                "presence proof is reusable");
        equal(1L, allocation(presenceReport, presenceTwo.claimId()).allocatedUnits(),
                "same presence may satisfy another presence claim");

        CustodyIdentity catalystIdentity = CustodyIdentity.of(CATALYST, "owner_inventory");
        DesiredClaim catalystOne = claim(
                "catalyst-one", new ResourceSelector.Exact(OAK), 1L, ResourceClaim.ClaimKind.CATALYST,
                CATALYST, catalystIdentity, "catalyst_one", 0, false, DesiredClaim.Mode.CATALYST,
                new DesiredClaim.Lifetime(0, 0));
        DesiredClaim catalystTwo = claim(
                "catalyst-two", new ResourceSelector.Exact(OAK), 1L, ResourceClaim.ClaimKind.CATALYST,
                CATALYST, catalystIdentity, "catalyst_two", 1, false, DesiredClaim.Mode.CATALYST,
                new DesiredClaim.Lifetime(1, 1));
        ReconciliationReport sequentialCatalyst = allocator.reconcile(
                List.of(catalystOne, catalystTwo),
                observationFor(31L, catalystIdentity, live(catalystIdentity, OAK, 1L, 0L)));
        equal(0, sequentialCatalyst.deficits().size(),
                "sequential catalyst lifetimes may reuse one physical unit");

        DesiredClaim overlappingOne = replaceLifetime(catalystOne, new DesiredClaim.Lifetime(0, 1));
        DesiredClaim overlappingTwo = replaceLifetime(catalystTwo, new DesiredClaim.Lifetime(0, 1));
        ReconciliationReport overlappingCatalyst = allocator.reconcile(
                List.of(overlappingOne, overlappingTwo),
                observationFor(32L, catalystIdentity, live(catalystIdentity, OAK, 1L, 0L)));
        equal(1L, totalDeficit(overlappingCatalyst), "overlapping catalysts require separate units");

        CustodyIdentity exclusiveBorrow = CustodyIdentity.of(BORROW_EXCLUSIVE, "owner_inventory");
        DesiredClaim borrowOne = claim(
                "borrow-one", new ResourceSelector.Exact(PICKAXE), 1L, ResourceClaim.ClaimKind.BORROWED_TOOL,
                BORROW_EXCLUSIVE, exclusiveBorrow, "borrow_one", 0, false, DesiredClaim.Mode.BORROW,
                new DesiredClaim.Lifetime(0, 0));
        DesiredClaim borrowTwo = claim(
                "borrow-two", new ResourceSelector.Exact(PICKAXE), 1L, ResourceClaim.ClaimKind.BORROWED_TOOL,
                BORROW_EXCLUSIVE, exclusiveBorrow, "borrow_two", 1, false, DesiredClaim.Mode.BORROW,
                new DesiredClaim.Lifetime(1, 1));
        ReconciliationReport exclusiveReport = allocator.reconcile(
                List.of(borrowOne, borrowTwo),
                observationFor(33L, exclusiveBorrow, live(exclusiveBorrow, PICKAXE, 1L, 0L)));
        equal(1L, totalDeficit(exclusiveReport),
                "exclusive borrow custody cannot be sequentially double-booked");

        CustodyIdentity toolIdentity = CustodyIdentity.of(BORROW_SHARED, "owner_inventory");
        DesiredClaim durabilityOne = claim(
                "durability-one", new ResourceSelector.Exact(PICKAXE), 3L,
                ResourceClaim.ClaimKind.BORROWED_TOOL, BORROW_SHARED, toolIdentity,
                "durability_one", 0, true, DesiredClaim.Mode.TOOL_DURABILITY,
                new DesiredClaim.Lifetime(0, 0));
        DesiredClaim durabilityTwo = claim(
                "durability-two", new ResourceSelector.Exact(PICKAXE), 3L,
                ResourceClaim.ClaimKind.BORROWED_TOOL, BORROW_SHARED, toolIdentity,
                "durability_two", 1, false, DesiredClaim.Mode.TOOL_DURABILITY,
                new DesiredClaim.Lifetime(1, 1));
        ReconciliationReport durabilityReport = allocator.reconcile(
                List.of(durabilityOne, durabilityTwo),
                observationFor(34L, toolIdentity, live(toolIdentity, PICKAXE, 1L, 5L)));
        equal(5L, allocatedTotal(durabilityReport), "durability budget cannot be assigned twice");
        equal(1L, deficit(durabilityReport, durabilityTwo.claimId()),
                "lower-priority tool claim owns durability deficit");

        DesiredClaim consumptive = consumeClaim(
                "presence-consume", new ResourceSelector.Exact(OAK), 1L, "consume_step", 4, false);
        ReconciliationReport protectedPresence = allocator.reconcile(
                List.of(presenceOne, consumptive), availableObservation(35L, live(OAK, 1L, 0L)));
        equal(ClaimObservationStatus.State.SATISFIED, status(protectedPresence, presenceOne.claimId()),
                "presence remains satisfied");
        equal(1L, deficit(protectedPresence, consumptive.claimId()),
                "consumptive flow cannot destroy a retained presence");
    }

    private static void claimantOwnedExposureAndLegacyIsolation() {
        DesiredClaim first = consumeClaim(
                "owner-a", new ResourceSelector.Exact(OAK), 1L, "owner_a", 0, false);
        DesiredClaim second = consumeClaim(
                "owner-b", new ResourceSelector.Exact(OAK), 1L, "owner_b", 1, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 2L, 0L));
        FakeSink sink = new FakeSink(List.of(first, second));
        ClaimBackedReservationService service = openService(
                id("ownership-op"), new ClaimAuthorityRegistry(), List.of(first, second), observer, sink,
                applyingMutation());
        service.recount();

        equal(1L, service.availableTo(first.claimId(), first.claim().selector()).units(),
                "claimant sees its own allocation");
        equal(1L, service.free(first.claim().selector(), "owner_a").units(),
                "caller view exposes its claim while protecting the other consumer");
        equal(0L, service.free(first.claim().selector(), "outsider").units(),
                "outsider sees no protected stock");
        equal(ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE,
                service.legacyReserve(first.claim().selector(), 1L).status(),
                "strict durable authority rejects legacy reserve");
        equal(ClaimBackedReservationService.LegacyMutationStatus.INVALID_MODE,
                service.legacyRelease(first.claim().selector(), 1L).status(),
                "strict durable authority rejects legacy release");
        equal(1L, service.free(first.claim().selector(), "owner_a").units(),
                "rejected legacy calls cannot double-subtract durable claims");

        ClaimAuthorityRegistry registry = new ClaimAuthorityRegistry();
        UUID operation = id("mode-conflict-op");
        registry.select(operation, id("legacy-authority"),
                ClaimAuthorityRegistry.ReservationMode.LEGACY_AGGREGATE);
        ClaimBackedReservationService.OpenResult conflict = ClaimBackedReservationService.openDurable(
                registry, operation, id("durable-authority"), List.of(first), new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), applyingMutation(),
                ClaimMutationSink.detachedFixture(new FakeSink(List.of(first))), true);
        equal(ClaimBackedReservationService.OpenStatus.MODE_CONFLICT, conflict.status(),
                "one operation cannot select legacy and durable authorities");

        ClaimAuthorityRegistry sameModeRegistry = new ClaimAuthorityRegistry();
        UUID sameModeOperation = id("same-mode-conflict-op");
        ClaimBackedReservationService firstAuthority = openService(
                sameModeOperation, sameModeRegistry, List.of(first), observer,
                new FakeSink(List.of(first)), applyingMutation());
        ClaimBackedReservationService.OpenResult secondAuthority = ClaimBackedReservationService.openDurable(
                sameModeRegistry, sameModeOperation, id("second-durable-authority"), List.of(first),
                new ClaimAllocator(), observer, request -> DebitGuard.Decision.authorized(),
                applyingMutation(), ClaimMutationSink.detachedFixture(new FakeSink(List.of(first))), true);
        equal(ClaimBackedReservationService.OpenStatus.AUTHORITY_CONFLICT, secondAuthority.status(),
                "one operation cannot open two durable services");
        truth(firstAuthority.operationId().equals(sameModeOperation), "first durable authority remains selected");
    }

    private static void staleEpochAndDigest() {
        DesiredClaim claim = consumeClaim(
                "stale", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        ClaimBackedReservationService service = openService(
                id("stale-op"), new ClaimAuthorityRegistry(), List.of(claim), observer,
                new FakeSink(List.of(claim)), applyingMutation());
        service.recount();
        service.invalidateEpoch("external_mutation");
        equal(Availability.Status.STALE,
                service.availableTo(claim.claimId(), claim.claim().selector()).status(),
                "epoch invalidation drops allocation authority");
        equal(0, service.currentReport().allocations().size(), "stale report discards allocations");

        observer.forceEpochOffset(1L);
        equal(ClaimBackedReservationService.RecountStatus.STALE_EPOCH, service.recount().status(),
                "observer epoch mismatch cannot authorize");
        observer.forceEpochOffset(0L);
        service.recount();
        observer.setAvailable(live(OAK, 2L, 0L));
        equal(ClaimBackedReservationService.RecountStatus.STALE_DIGEST, service.recount().status(),
                "same-epoch digest change forces invalidation");

        MutableObserver digestObserver = new MutableObserver();
        digestObserver.setAvailable(live(OAK, 1L, 0L));
        ClaimBackedReservationService digestService = openService(
                id("predebit-digest-op"), new ClaimAuthorityRegistry(), List.of(claim), digestObserver,
                new FakeSink(List.of(claim)), command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.DIGEST_MISMATCH, List.of(), "digest_mismatch"));
        UUID digestAttempt = id("digest-attempt");
        digestService.enterConsumer("consumer", digestAttempt);
        DebitResult result = digestService.consumeAgainstClaim(
                digestService.operationId(), "consumer", digestAttempt, claim.claimId(), 1L);
        equal(DebitResult.Status.STALE_DIGEST, result.status(),
                "atomic pre-debit digest mismatch restarts validation");
        equal(ReconciliationReport.Freshness.STALE, digestService.currentReport().freshness(),
                "digest mismatch invalidates the derived report");
    }

    private static void effectIntentTransitions() {
        DesiredClaim claim = consumeClaim(
                "intent", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        LiveClaimObservation observation = availableObservation(0L, live(OAK, 1L, 0L));
        EffectIntent prepared = EffectIntent.prepared(
                id("intent-id"), id("intent-op"), "consumer", id("intent-attempt"),
                claim, 1L, InventoryDigest.fresh(observation),
                List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)));
        equal(EffectIntent.State.PREPARED, prepared.state(), "intent starts PREPARED");
        EffectIntent applied = prepared.applied(
                List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)), "inventory_debit");
        equal(EffectIntent.State.APPLIED, applied.state(), "intent advances to APPLIED");
        EffectIntent reconciled = applied.reconciled();
        equal(EffectIntent.State.RECONCILED, reconciled.state(), "intent advances to RECONCILED");
        expectThrows(IllegalStateException.class, prepared::reconciled,
                "PREPARED cannot skip to applied reconciliation");

        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        ClaimBackedReservationService service = openService(
                id("debit-op"), new ClaimAuthorityRegistry(), List.of(claim), observer, sink,
                applyingMutation());
        UUID debitAttempt = id("debit-attempt");
        service.enterConsumer("consumer", debitAttempt);
        DebitResult debit = service.consumeAgainstClaim(
                service.operationId(), "consumer", debitAttempt, claim.claimId(), 1L);
        equal(DebitResult.Status.SUCCESS, debit.status(), "full typed debit reconciles claim");
        equal(EffectIntent.State.RECONCILED, debit.intent().state(), "service persists all intent transitions");
        equal(DesiredClaim.DurableLifecycle.CONSUMED, service.desiredClaims().get(0).lifecycle(),
                "claim remains persisted and becomes CONSUMED only after reconciliation");

        DesiredClaim pendingClaim = consumeClaim(
                "pending-reconcile", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        MutableObserver pendingObserver = new MutableObserver();
        pendingObserver.setAvailable(live(OAK, 1L, 0L));
        FakeSink rejectingSink = new FakeSink(List.of(pendingClaim));
        rejectingSink.rejectClaimReplacement = true;
        ClaimBackedReservationService pendingService = openService(
                id("pending-reconcile-op"), new ClaimAuthorityRegistry(), List.of(pendingClaim),
                pendingObserver, rejectingSink, applyingMutation());
        UUID pendingAttempt = id("pending-attempt");
        pendingService.enterConsumer("consumer", pendingAttempt);
        DebitResult pendingDebit = pendingService.consumeAgainstClaim(
                pendingService.operationId(), "consumer", pendingAttempt, pendingClaim.claimId(), 1L);
        equal(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, pendingDebit.status(),
                "applied debit remains typed and pending when claim persistence rejects");
        equal(DesiredClaim.DurableLifecycle.DUE, pendingService.desiredClaims().get(0).lifecycle(),
                "claim is retained DUE until the applied intent is reconciled");
        equal(EffectIntent.State.APPLIED, rejectingSink.intents.get(pendingDebit.intent().intentId()).state(),
                "APPLIED evidence remains durable for retry");

        DesiredClaim decodedClaim = consumeClaim(
                "decoded-intent", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        UUID decodedOperation = id("decoded-intent-op");
        EffectIntent decodedPrepared = EffectIntent.prepared(
                id("decoded-intent-id"), decodedOperation, "consumer", id("decoded-attempt"),
                decodedClaim, 1L, InventoryDigest.fresh(observation),
                List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)));
        FakeSink decodedSink = new FakeSink(List.of(decodedClaim));
        decodedSink.seedIntent(decodedPrepared);
        ClaimBackedReservationService decodedService = openService(
                decodedOperation, new ClaimAuthorityRegistry(), List.of(decodedClaim), observer,
                decodedSink, applyingMutation());
        DebitResult decoded = decodedService.reconcileDecodedIntent(
                decodedPrepared,
                intent -> new EffectIntentReconciler.Decision(
                        EffectIntentReconciler.Outcome.APPLIED,
                        List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)),
                        "live_debit_verified"));
        equal(DebitResult.Status.SUCCESS, decoded.status(),
                "decoded PREPARED invokes reconciler then completes exactly once");
        equal(EffectIntent.State.RECONCILED, decoded.intent().state(),
                "decoded intent reaches RECONCILED without using a decoded allocation");
    }

    private static void mixedPendingProducerCapacityDoesNotDoubleAcquire() {
        DesiredClaim mixed = consumeClaim(
                "mixed-producer", new ResourceSelector.Exact(OAK), 10L, "consumer", 0, false);
        ReconciliationReport report = new ClaimAllocator().reconcile(
                List.of(mixed), availableObservation(31L, live(OAK, 10L, 0L)),
                Map.of(mixed.claimId(), 5L));
        equal(5L, allocated(report, mixed.claimId(), OAK),
                "five pending producer units cap live acquisition at five");
        equal(0L, deficit(report, mixed.claimId()),
                "pending producer capacity is not reported as a live deficit");
        equal(ClaimObservationStatus.State.PENDING_PRODUCTION,
                report.statuses().get(0).state(),
                "mixed live and pending provenance remains explicitly pending");
    }

    private static void decodedSummaryHydratesAndReconcilesEveryIntent() {
        DesiredClaim noEffectClaim = consumeClaim(
                "hydrated-no-effect", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        DesiredClaim appliedClaim = consumeClaim(
                "hydrated-applied", new ResourceSelector.Exact(SPRUCE), 1L, "consumer", 1, false);
        UUID operation = id("hydrated-restart-operation");
        UUID attempt = id("hydrated-restart-attempt");
        LiveClaimObservation observed = availableObservation(
                17L, live(OAK, 1L, 0L), live(SPRUCE, 1L, 0L));
        ReconciliationReport decodedSummary = new ClaimAllocator().reconcile(
                List.of(noEffectClaim, appliedClaim), observed);
        EffectIntent prepared = EffectIntent.prepared(
                id("hydrated-prepared-debit"), operation, "consumer", attempt, noEffectClaim, 1L,
                decodedSummary.digest(), List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)));
        EffectIntent applied = EffectIntent.prepared(
                id("hydrated-applied-debit"), operation, "consumer", attempt, appliedClaim, 1L,
                decodedSummary.digest(), List.of(new ClaimAllocation.ResourceAmount(SPRUCE, 1L)))
                .applied(List.of(new ClaimAllocation.ResourceAmount(SPRUCE, 1L)),
                        "restart_live_debit_verified");
        CreditIntent preparedCredit = creditIntent(
                "hydrated-prepared-credit", operation, attempt, 1L);
        CreditIntent appliedCredit = creditIntent(
                "hydrated-applied-credit", operation, attempt, 1L)
                .applied("restart_live_credit_verified");
        FakeSink sink = new FakeSink(List.of(noEffectClaim, appliedClaim));
        sink.seedIntent(prepared);
        sink.seedIntent(applied);
        sink.creditIntents.put(preparedCredit.intentId(), preparedCredit);
        sink.creditIntents.put(appliedCredit.intentId(), appliedCredit);
        MutableObserver restartObserver = new MutableObserver();
        restartObserver.setAvailable(live(OAK, 1L, 0L), live(SPRUCE, 1L, 0L));
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operation, id("hydrated-restart-authority"),
                List.of(noEffectClaim, appliedClaim), decodedSummary, 18L, new ClaimAllocator(),
                restartObserver, request -> DebitGuard.Decision.authorized(),
                request -> CreditGuard.Decision.authorized(), applyingMutation(),
                ClaimMutationSink.detachedFixture(sink),
                List.of(prepared, applied), List.of(preparedCredit, appliedCredit), Map.of(),
                true, RecoveryFaultInjector.NONE);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "decoded-summary authority opens with hydrated PREPARED/APPLIED intents");
        opened.service().enterConsumer("consumer", attempt);
        equal(ClaimBackedReservationService.TerminalReleaseStatus.PENDING_INTENT,
                opened.service().releaseTerminal().status(),
                "hydrated unresolved credit/debit intents block terminal release");
        PersistedIntentReconciliationGate gate = new PersistedIntentReconciliationGate(
                opened.service(), List.of(prepared, applied), List.of(preparedCredit, appliedCredit),
                ignored -> intent -> new EffectIntentReconciler.Decision(
                        EffectIntentReconciler.Outcome.NOT_APPLIED, List.of(),
                        "restart_debit_prestate_unchanged"),
                ignored -> intent -> new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                        "restart_credit_prestate_unchanged"));
        PersistedIntentReconciliationGate.PollResult result = gate.poll();
        equal(PersistedIntentReconciliationGate.GateStatus.CLEAR, result.status(),
                "all hydrated PREPARED/APPLIED intents reconcile before adoption");
        equal(DesiredClaim.DurableLifecycle.CONSUMED,
                opened.service().desiredClaims().stream()
                        .filter(value -> value.claimId().equals(appliedClaim.claimId()))
                        .findFirst().orElseThrow().lifecycle(),
                "hydrated APPLIED debit advances its exact persisted claim");
        equal(ClaimBackedReservationService.TerminalReleaseStatus.RELEASED,
                opened.service().releaseTerminal().status(),
                "terminal release succeeds only after hydrated debit and credit intents reconcile");
    }

    private static void dueLifecycleAndFreshAttemptAreRequired() {
        DesiredClaim due = consumeClaim(
                "due-only", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        DesiredClaim planned = new DesiredClaim(
                due.claim(), due.consumerStepId(), due.consumerOrder(), due.inFlight(), due.mode(),
                DesiredClaim.DurableLifecycle.PLANNED, due.productionState(), due.custodyIdentity(),
                due.lifetime(), due.speciesPreference(), due.sourceBindingIds(), 0L);
        MutableObserver plannedObserver = new MutableObserver();
        plannedObserver.setAvailable(live(OAK, 1L, 0L));
        ClaimBackedReservationService plannedService = openService(
                id("planned-debit-operation"), new ClaimAuthorityRegistry(), List.of(planned),
                plannedObserver, new FakeSink(List.of(planned)), applyingMutation());
        UUID plannedAttempt = id("planned-debit-attempt");
        plannedService.enterConsumer("consumer", plannedAttempt);
        equal(DebitResult.Status.INVALID_LIFECYCLE,
                plannedService.beginConsumeAgainstClaim(plannedService.operationId(), "consumer",
                        plannedAttempt, planned.claimId(), 1L).poll().result().status(),
                "PLANNED claims cannot debit even for the selected consumer");

        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        GatePreparedSink sink = new GatePreparedSink(List.of(due));
        int[] mutations = {0};
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), id("stale-attempt-operation"),
                id("stale-attempt-authority"), List.of(due), new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), command -> {
                    mutations[0]++;
                    return applyingMutation().debit(command);
                }, sink, true);
        UUID originalAttempt = id("stale-attempt-original");
        opened.service().enterConsumer("consumer", originalAttempt);
        ClaimBackedReservationService.DebitOperation debit =
                opened.service().beginConsumeAgainstClaim(opened.service().operationId(), "consumer",
                        originalAttempt, due.claimId(), 1L);
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "PREPARED write creates the stale-attempt mutation window");
        opened.service().enterConsumer("consumer", id("stale-attempt-replacement"));
        sink.prepared.complete(WriteResult.stored());
        equal(DebitResult.Status.GUARD_REJECTED, debit.poll().result().status(),
                "attempt replacement immediately before MUTATE fails closed");
        equal(0, mutations[0], "stale attempt performs no physical mutation");
    }

    private static void stepActivationRequiresBoundaryAcknowledgement() {
        DesiredClaim mine = consumeClaim(
                "activation-mine", new ResourceSelector.Exact(OAK), 1L, "mine", 0, true);
        DesiredClaim smeltDue = consumeClaim(
                "activation-smelt", new ResourceSelector.Exact(OAK), 1L, "smelt", 1, false);
        DesiredClaim smeltPlanned = new DesiredClaim(
                smeltDue.claim(), smeltDue.consumerStepId(), smeltDue.consumerOrder(), false,
                smeltDue.mode(), DesiredClaim.DurableLifecycle.PLANNED,
                DesiredClaim.ProductionState.PENDING_PRODUCTION, smeltDue.custodyIdentity(),
                smeltDue.lifetime(), smeltDue.speciesPreference(), smeltDue.sourceBindingIds(), 0L);
        ClaimBackedReservationService service = openService(
                id("step-activation-operation"), new ClaimAuthorityRegistry(),
                List.of(mine, smeltPlanned), new MutableObserver(),
                new FakeSink(List.of(mine, smeltPlanned)), applyingMutation());

        UUID attempt = id("step-activation-attempt");
        ClaimBackedReservationService.StepActivationCandidate candidate =
                service.prepareStepActivation("smelt", attempt, Map.of());
        DesiredClaim preparedSmelt = candidate.nextClaims().stream()
                .filter(value -> value.claimId().equals(smeltPlanned.claimId()))
                .findFirst().orElseThrow();
        equal(DesiredClaim.DurableLifecycle.DUE, preparedSmelt.lifecycle(),
                "boundary candidate advances the next consumer claim to DUE");
        equal(true, preparedSmelt.inFlight(), "boundary candidate marks the next claim in flight");
        equal(DesiredClaim.ProductionState.EXPECTED_LIVE, preparedSmelt.productionState(),
                "completed producer capacity is no longer pending at next-step activation");
        equal(DesiredClaim.DurableLifecycle.PLANNED,
                service.desiredClaims().stream()
                        .filter(value -> value.claimId().equals(smeltPlanned.claimId()))
                        .findFirst().orElseThrow().lifecycle(),
                "preparation alone cannot mutate live claim authority");

        expectThrows(IllegalStateException.class,
                () -> service.installStepActivation(candidate, candidate.expectedClaims()),
                "forged boundary acknowledgement must not install activation");
        service.installStepActivation(candidate, candidate.nextClaims());
        DesiredClaim installed = service.desiredClaims().stream()
                .filter(value -> value.claimId().equals(smeltPlanned.claimId()))
                .findFirst().orElseThrow();
        equal(DesiredClaim.DurableLifecycle.DUE, installed.lifecycle(),
                "published boundary acknowledgement installs DUE lifecycle");
        equal(true, installed.inFlight(), "published boundary acknowledgement installs active priority");
        equal(true, service.desiredClaims().stream()
                        .filter(value -> value.claimId().equals(mine.claimId()))
                        .noneMatch(DesiredClaim::inFlight),
                "previous-step claims are no longer in flight after activation");
    }

    private static void boundedDigestContentIgnoresObservationEpoch() {
        InventoryDigest first = InventoryDigest.fresh(
                availableObservation(41L, live(OAK, 2L, 0L)));
        InventoryDigest second = InventoryDigest.fresh(
                availableObservation(42L, live(OAK, 2L, 0L)));
        truth(!first.equals(second), "record equality retains observation epoch identity");
        truth(first.sameBoundedContent(second),
                "PREPARED restart compares bounded custody content independently of epoch");
    }

    private static void durableTransferPhasesPersistBeforeClaimReconciliation() {
        DesiredClaim claim = consumeClaim(
                "staged-transfer", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, true);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        UUID operationId = id("staged-transfer-operation");
        int[] mutations = {0};
        int[] cleanups = {0};
        DebitMutationPort staged = new DebitMutationPort() {
            @Override
            public EffectIntent prepareIntent(DebitCommand command, EffectIntent prepared) {
                return prepared.withTransferJournal(transferJournal(
                        prepared.intentId(), CustodyTransferJournal.Phase.PLANNED));
            }

            @Override
            public MutationResult debit(DebitCommand command) {
                mutations[0]++;
                CustodyTransferJournal journal = command.transferJournal();
                return switch (journal.phase()) {
                    case PLANNED -> new MutationResult(Status.PROGRESS, List.of(), "source_receipt",
                            journal.furnaceOutputLock().state()
                                    == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED
                                    ? journal.acknowledgeFurnaceOutputLock()
                                    : journal.sourceProgressSlots() < journal.sourceSlots().size()
                                    ? journal.acknowledgeNextSourceSlot()
                                    : journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
                    case SOURCE_REMOVED -> new MutationResult(Status.PROGRESS, List.of(),
                            "destination_receipt",
                            journal.destinationEscrowSlots() < journal.destinationSlots().size()
                                    ? journal.acknowledgeNextDestinationEscrow()
                                    : journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
                    case DESTINATION_COMMITTED -> journal.destinationInstalledSlots()
                            == journal.destinationSlots().size()
                            ? new MutationResult(Status.APPLIED,
                                    List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)),
                                    "transfer_applied", journal)
                            : journal.destinationProgressSlots() == journal.destinationInstalledSlots()
                            ? new MutationResult(Status.PROGRESS, List.of(), "install_authorized",
                                    journal.authorizeNextDestinationInstall())
                            : new MutationResult(Status.PROGRESS, List.of(), "install_observed",
                                    journal.acknowledgeNextDestinationInstall());
                    case NONE -> throw new AssertionError("prepared transfer lost its durable journal");
                };
            }

            @Override
            public DebitMutationPort.CleanupResult cleanupApplied(DebitCommand command) {
                cleanups[0]++;
                truth(sink.writes.contains("claim"),
                        "output lock cleanup ran before the APPLIED claim receipt");
                CustodyTransferJournal journal = command.transferJournal();
                return new DebitMutationPort.CleanupResult(DebitMutationPort.CleanupStatus.PROGRESS,
                        journal.furnaceOutputLock().state()
                                == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                ? "release_authorized" : "release_observed",
                        journal.furnaceOutputLock().state()
                                == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                ? journal.authorizeFurnaceOutputRelease()
                                : journal.acknowledgeFurnaceOutputReleased());
            }
        };
        ClaimBackedReservationService service = openService(
                operationId, new ClaimAuthorityRegistry(), List.of(claim), observer, sink, staged);
        DebitResult result = service.consumeAgainstClaim(
                operationId, "consumer", id("staged-transfer-attempt"), claim.claimId(), 1L);
        equal(DebitResult.Status.SUCCESS, result.status(),
                "staged transfer completes: " + result.reasonToken());
        equal(8, mutations[0],
                "every lock, slot, phase, authorization, install, and APPLIED step is observed");
        equal(2, cleanups[0], "output lock release requires authorization and observation CASes");
        int sourceReceipt = sink.writes.indexOf("intent:PREPARED:SOURCE_REMOVED");
        int destinationReceipt = sink.writes.indexOf("intent:PREPARED:DESTINATION_COMMITTED");
        int appliedReceipt = sink.writes.indexOf("intent:APPLIED:DESTINATION_COMMITTED");
        int claimWrite = sink.writes.indexOf("claim");
        truth(sourceReceipt >= 0 && destinationReceipt > sourceReceipt,
                "source receipt is durable before destination receipt");
        truth(appliedReceipt > destinationReceipt,
                "APPLIED is durable only after both custody receipts");
        truth(claimWrite > appliedReceipt,
                "claim reconciliation cannot precede both custody receipts");
    }

    private static CustodyTransferJournal transferJournal(
            UUID intentId, CustodyTransferJournal.Phase phase) {
        String sha = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";
        return new CustodyTransferJournal(
                CustodyTransferJournal.Protocol.OWNER_TO_CONTAINER, phase,
                id(intentId + "-source"), id(intentId + "-destination"), OAK, 1L,
                "fixture_payload_v1", "eA==", sha, 1L, 0L,
                List.of(new CustodyTransferJournal.SlotPlan(0, OAK, 1L, 1L, sha)),
                List.of(new CustodyTransferJournal.SlotPlan(0, OAK, 0L, 1L, sha)),
                0, 0, 0, 0,
                CustodyTransferJournal.FurnaceOutputLock.planned(
                        id(intentId + "-output-lock"), "", "", "", ""));
    }

    private static void durableCreditPersistsSourceAndDestinationReceipts() {
        DesiredClaim claim = consumeClaim(
                "staged-credit", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, true);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        UUID operationId = id("staged-credit-operation");
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id("staged-credit-authority"),
                List.of(claim), null, 0L, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(),
                request -> CreditGuard.Decision.authorized(), applyingMutation(),
                ClaimMutationSink.detachedFixture(sink), List.of(), List.of(), Map.of(), true,
                RecoveryFaultInjector.NONE);
        CreditIntent intent = creditIntent(
                "staged-credit", operationId, id("staged-credit-attempt"));
        opened.service().enterConsumer("consumer", intent.attemptId());
        int[] cleanups = {0};
        ClaimBackedReservationService.CreditMutationPort port =
                new ClaimBackedReservationService.CreditMutationPort() {
                    @Override
                    public CreditIntent prepareIntent(CreditIntent prepared) {
                        CustodyTransferJournal journal = transferJournal(
                                prepared.intentId(), CustodyTransferJournal.Phase.PLANNED);
                        journal = new CustodyTransferJournal(
                                CustodyTransferJournal.Protocol.CONTAINER_TO_OWNER,
                                journal.phase(), journal.sourceReceiptId(), journal.destinationReceiptId(),
                                journal.resource(), journal.units(), journal.payloadCodecId(),
                                journal.payloadBase64(), journal.payloadSha256(),
                                journal.preSourceResourceUnits(), journal.preDestinationResourceUnits(),
                                journal.sourceSlots(), journal.destinationSlots(),
                                journal.sourceProgressSlots(), journal.destinationEscrowSlots(),
                                journal.destinationProgressSlots(), journal.destinationInstalledSlots(),
                                journal.furnaceOutputLock());
                        return prepared.withTransferJournal(journal);
                    }

                    @Override
                    public ClaimBackedReservationService.CreditMutationResult credit(CreditIntent prepared) {
                        CustodyTransferJournal journal = prepared.transferJournal();
                        return switch (journal.phase()) {
                            case PLANNED -> ClaimBackedReservationService.CreditMutationResult.progress(
                                    "credit_source_receipt",
                                    journal.furnaceOutputLock().state()
                                            == CustodyTransferJournal.FurnaceOutputLock.State.PLANNED
                                            ? journal.acknowledgeFurnaceOutputLock()
                                            : journal.sourceProgressSlots() < journal.sourceSlots().size()
                                            ? journal.acknowledgeNextSourceSlot()
                                            : journal.advance(CustodyTransferJournal.Phase.SOURCE_REMOVED));
                            case SOURCE_REMOVED -> ClaimBackedReservationService.CreditMutationResult.progress(
                                    "credit_destination_receipt",
                                    journal.destinationEscrowSlots() < journal.destinationSlots().size()
                                            ? journal.acknowledgeNextDestinationEscrow()
                                            : journal.advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED));
                            case DESTINATION_COMMITTED ->
                                    journal.destinationInstalledSlots() == journal.destinationSlots().size()
                                            ? ClaimBackedReservationService.CreditMutationResult.applied(
                                                    "credit_transfer_applied", journal)
                                            : journal.destinationProgressSlots()
                                            == journal.destinationInstalledSlots()
                                            ? ClaimBackedReservationService.CreditMutationResult.progress(
                                                    "credit_install_authorized",
                                                    journal.authorizeNextDestinationInstall())
                                            : ClaimBackedReservationService.CreditMutationResult.progress(
                                                    "credit_install_observed",
                                                    journal.acknowledgeNextDestinationInstall());
                            case NONE -> throw new AssertionError("prepared credit lost its journal");
                        };
                    }

                    @Override
                    public ClaimBackedReservationService.CreditMutationResult cleanupApplied(
                            CreditIntent applied
                    ) {
                        cleanups[0]++;
                        CustodyTransferJournal journal = applied.transferJournal();
                        return ClaimBackedReservationService.CreditMutationResult.progress(
                                journal.furnaceOutputLock().state()
                                        == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                        ? "credit_release_authorized" : "credit_release_observed",
                                journal.furnaceOutputLock().state()
                                        == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                        ? journal.authorizeFurnaceOutputRelease()
                                        : journal.acknowledgeFurnaceOutputReleased());
                    }
                };
        ClaimBackedReservationService.CreditOperation operation =
                opened.service().beginCredit(intent, port);
        ClaimBackedReservationService.CreditPoll poll = operation.poll();
        for (int i = 0; i < 4
                && poll.status() == ClaimBackedReservationService.CreditPollStatus.PENDING; i++) {
            poll = operation.poll();
        }
        equal(ClaimBackedReservationService.CreditPollStatus.COMPLETE, poll.status(),
                "staged credit completes");
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, poll.result().status(),
                "staged credit reconciles");
        equal(2, cleanups[0], "credit output lock release skipped a cleanup CAS");
        int sourceReceipt = sink.writes.indexOf("credit:PREPARED:SOURCE_REMOVED");
        int destinationReceipt = sink.writes.indexOf("credit:PREPARED:DESTINATION_COMMITTED");
        int applied = sink.writes.indexOf("credit:APPLIED:DESTINATION_COMMITTED");
        truth(sourceReceipt >= 0 && destinationReceipt > sourceReceipt,
                "credit source receipt is durable before destination receipt");
        truth(applied > destinationReceipt, "credit APPLIED follows both custody receipts");
    }

    private static void creditMutationGateRejectsBeforeInsertion() {
        DesiredClaim claim = consumeClaim(
                "credit-gate", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        UUID operationId = id("credit-gate-operation");
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id("credit-gate-authority"),
                List.of(claim), null, 0L, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(),
                request -> new CreditGuard.Decision(
                        CreditGuard.Status.MUTATION_GATE_CLOSED, "mutation_gate_closed"),
                applyingMutation(), ClaimMutationSink.detachedFixture(sink), List.of(), List.of(),
                Map.of(), true, RecoveryFaultInjector.NONE);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "guarded credit authority opens");
        CreditIntent intent = creditIntent(
                "credit-gate", operationId, id("credit-gate-attempt"));
        opened.service().enterConsumer("consumer", intent.attemptId());
        int[] mutations = {0};
        ClaimBackedReservationService.CreditResult result = opened.service().beginCredit(
                intent, ignored -> {
                    mutations[0]++;
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "must_not_apply");
                }).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.MUTATION_REJECTED, result.status(),
                "closed execution mutation gate rejects credit");
        equal("mutation_gate_closed", result.reasonToken(),
                "typed production guard reason survives the service boundary");
        equal(0, mutations[0], "credit guard runs immediately before physical insertion");
        equal(CreditIntent.State.PREPARED, sink.creditIntents.get(intent.intentId()).state(),
                "guard rejection retains inspectable PREPARED credit evidence");
    }

    private static void nonblockingDebitWaitsForEveryDurableAck() {
        DesiredClaim claim = consumeClaim(
                "async-debit", new ResourceSelector.Exact(OAK), 1L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        AsyncSink sink = new AsyncSink();
        int[] mutations = {0};
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), id("async-debit-op"), id("async-debit-authority"),
                List.of(claim), new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), command -> {
                    mutations[0]++;
                    return new DebitMutationPort.MutationResult(
                            DebitMutationPort.Status.APPLIED,
                            List.of(new ClaimAllocation.ResourceAmount(OAK, command.amount())),
                            "async_inventory_debit");
                }, sink, true);
        UUID asyncAttempt = id("async-debit-attempt");
        opened.service().enterConsumer("consumer", asyncAttempt);
        ClaimBackedReservationService.DebitOperation debit = opened.service().beginConsumeAgainstClaim(
                opened.service().operationId(), "consumer", asyncAttempt,
                claim.claimId(), 1L);

        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "recount persistence parks the debit");
        equal(0, mutations[0], "mutation cannot run before recount and PREPARED acknowledgement");
        sink.recount.complete(ClaimMutationSink.WriteResult.stored());
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "PREPARED persistence parks the debit");
        equal(0, mutations[0], "mutation cannot run before PREPARED acknowledgement");
        sink.prepared.complete(ClaimMutationSink.WriteResult.stored());
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "APPLIED persistence parks after the one physical mutation");
        equal(1, mutations[0], "physical mutation runs exactly once after PREPARED acknowledgement");
        debit.poll();
        equal(1, mutations[0], "polling a pending APPLIED write cannot repeat mutation");
        sink.applied.complete(ClaimMutationSink.WriteResult.stored());
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "claim reconciliation persistence parks the debit");
        sink.claim.complete(ClaimMutationSink.WriteResult.stored());
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, debit.poll().status(),
                "RECONCILED intent persistence parks the debit");
        sink.reconciled.complete(ClaimMutationSink.WriteResult.stored());
        ClaimBackedReservationService.DebitPoll complete = debit.poll();
        equal(ClaimBackedReservationService.DebitPollStatus.COMPLETE, complete.status(),
                "all durable acknowledgements complete the debit");
        equal(DebitResult.Status.SUCCESS, complete.result().status(),
                "fully acknowledged debit succeeds");
        debit.poll();
        equal(1, mutations[0], "completed debit remains exactly once under repeat polling");
    }

    private static void inventoryDebitFaultBoundariesReconcile() {
        DesiredClaim beforeClaim = consumeClaim(
                "before-debit-fault", new ResourceSelector.Exact(OAK), 3L, "consumer", 0, false);
        MutableObserver beforeObserver = new MutableObserver();
        beforeObserver.setAvailable(live(OAK, 3L, 0L));
        FakeSink beforeSink = new FakeSink(List.of(beforeClaim));
        RecoveryFaultInjector.OneShot beforeFault = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT));
        int[] beforeMutations = {0};
        ClaimBackedReservationService beforeService = openServiceWithFaults(
                id("before-debit-fault-op"), List.of(beforeClaim), beforeObserver, beforeSink,
                command -> {
                    beforeMutations[0]++;
                    return applyingMutation().debit(command);
                }, beforeFault);
        UUID beforeDebitAttempt = id("before-debit-fault-attempt");
        beforeService.enterConsumer("consumer", beforeDebitAttempt);
        DebitResult before = beforeService.beginConsumeAgainstClaim(
                beforeService.operationId(), "consumer", beforeDebitAttempt,
                beforeClaim.claimId(), 3L).poll().result();
        equal(DebitResult.Status.MUTATION_REJECTED, before.status(),
                "BEFORE debit fault leaves the physical inventory unchanged");
        equal(0, beforeMutations[0], "BEFORE debit fault runs before the mutation port");
        truth(beforeFault.observed(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_DEBIT),
                "BEFORE inventory debit hook is exercised");
        equal(EffectIntent.State.PREPARED, before.intent().state(),
                "BEFORE debit fault retains the durable PREPARED receipt");
        DebitResult noEffect = beforeService.reconcileDecodedIntent(
                before.intent(), intent -> new EffectIntentReconciler.Decision(
                        EffectIntentReconciler.Outcome.NOT_APPLIED, List.of(),
                        "live_inventory_unchanged"));
        equal(DebitResult.Status.NO_EFFECT_RECONCILED, noEffect.status(),
                "unchanged inventory reconciles PREPARED as retryable no-effect");

        DesiredClaim afterClaim = consumeClaim(
                "after-debit-fault", new ResourceSelector.Exact(OAK), 3L, "consumer", 0, false);
        MutableObserver afterObserver = new MutableObserver();
        afterObserver.setAvailable(live(OAK, 3L, 0L));
        FakeSink afterSink = new FakeSink(List.of(afterClaim));
        RecoveryFaultInjector.OneShot afterFault = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.AFTER_INVENTORY_DEBIT));
        int[] afterMutations = {0};
        ClaimBackedReservationService afterService = openServiceWithFaults(
                id("after-debit-fault-op"), List.of(afterClaim), afterObserver, afterSink,
                command -> {
                    afterMutations[0]++;
                    return applyingMutation().debit(command);
                }, afterFault);
        UUID afterDebitAttempt = id("after-debit-fault-attempt");
        afterService.enterConsumer("consumer", afterDebitAttempt);
        DebitResult after = afterService.beginConsumeAgainstClaim(
                afterService.operationId(), "consumer", afterDebitAttempt,
                afterClaim.claimId(), 3L).poll().result();
        equal(DebitResult.Status.APPLIED_PENDING_RECONCILIATION, after.status(),
                "AFTER debit fault preserves applied-but-unreconciled status");
        equal(1, afterMutations[0], "AFTER debit fault runs after the one physical mutation");
        truth(afterFault.observed(RecoveryFaultInjector.Hook.AFTER_INVENTORY_DEBIT),
                "AFTER inventory debit hook is exercised");
        equal(EffectIntent.State.PREPARED, after.intent().state(),
                "AFTER debit crash window leaves PREPARED for live reconciliation");
        DebitResult applied = afterService.reconcileDecodedIntent(
                after.intent(), intent -> new EffectIntentReconciler.Decision(
                        EffectIntentReconciler.Outcome.APPLIED,
                        List.of(new ClaimAllocation.ResourceAmount(OAK, 3L)),
                        "live_debit_verified"));
        equal(DebitResult.Status.SUCCESS, applied.status(),
                "live evidence advances the crash-window PREPARED receipt exactly once");
        equal(DesiredClaim.DurableLifecycle.CONSUMED,
                afterService.desiredClaims().get(0).lifecycle(),
                "reconciled AFTER-debit fault consumes the claim");
    }

    private static void inventoryCreditFaultBoundariesReconcile() {
        DesiredClaim claim = consumeClaim(
                "credit-fault", new ResourceSelector.Exact(OAK), 3L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 3L, 0L));

        FakeSink beforeSink = new FakeSink(List.of(claim));
        RecoveryFaultInjector.OneShot beforeFault = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT));
        ClaimBackedReservationService beforeService = openServiceWithFaults(
                id("before-credit-fault-op"), List.of(claim), observer, beforeSink,
                applyingMutation(), RecoveryFaultInjector.NONE);
        CreditIntent beforeIntent = creditIntent(
                "before-credit", beforeService.operationId(), id("before-credit-attempt"), 3L);
        beforeService.enterConsumer("consumer", beforeIntent.attemptId());
        int[] beforeMutations = {0};
        ClaimBackedReservationService.CreditResult before = beforeService.beginCredit(
                beforeIntent, intent -> {
                    beforeMutations[0]++;
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "inventory_credit");
                }, beforeFault).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.MUTATION_REJECTED, before.status(),
                "BEFORE credit fault leaves target inventory unchanged");
        equal(0, beforeMutations[0], "BEFORE credit fault runs before physical insertion");
        truth(beforeFault.observed(RecoveryFaultInjector.Hook.BEFORE_INVENTORY_CREDIT),
                "BEFORE inventory credit hook is exercised");
        equal(CreditIntent.State.PREPARED,
                beforeSink.creditIntents.get(beforeIntent.intentId()).state(),
                "BEFORE credit fault retains PREPARED");
        ClaimBackedReservationService.CreditResult beforeReconciled =
                beforeService.beginReconcileCredit(
                        beforeIntent,
                        intent -> new ClaimBackedReservationService.CreditMutationResult(
                                ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                                "live_credit_unchanged"),
                        RecoveryFaultInjector.NONE).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.NO_EFFECT_RECONCILED,
                beforeReconciled.status(),
                "unchanged credit prestate reconciles as no-effect retry boundary");

        DesiredClaim afterClaim = consumeClaim(
                "after-credit-fault", new ResourceSelector.Exact(OAK), 3L, "consumer", 0, false);
        FakeSink afterSink = new FakeSink(List.of(afterClaim));
        RecoveryFaultInjector.OneShot afterFault = new RecoveryFaultInjector.OneShot(
                Set.of(RecoveryFaultInjector.Hook.AFTER_INVENTORY_CREDIT));
        ClaimBackedReservationService afterService = openServiceWithFaults(
                id("after-credit-fault-op"), List.of(afterClaim), observer, afterSink,
                applyingMutation(), RecoveryFaultInjector.NONE);
        CreditIntent afterIntent = creditIntent(
                "after-credit", afterService.operationId(), id("after-credit-attempt"), 3L);
        afterService.enterConsumer("consumer", afterIntent.attemptId());
        int[] afterMutations = {0};
        ClaimBackedReservationService.CreditResult after = afterService.beginCredit(
                afterIntent, intent -> {
                    afterMutations[0]++;
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "inventory_credit");
                }, afterFault).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.APPLIED_PENDING_RECONCILIATION,
                after.status(),
                "AFTER credit fault preserves applied-but-unreceipted state");
        equal(1, afterMutations[0], "AFTER credit fault follows one physical insertion");
        truth(afterFault.observed(RecoveryFaultInjector.Hook.AFTER_INVENTORY_CREDIT),
                "AFTER inventory credit hook is exercised");
        equal(CreditIntent.State.PREPARED,
                afterSink.creditIntents.get(afterIntent.intentId()).state(),
                "AFTER credit crash window leaves PREPARED for live reconciliation");
        ClaimBackedReservationService.CreditResult afterReconciled =
                afterService.beginReconcileCredit(
                        afterIntent,
                        intent -> ClaimBackedReservationService.CreditMutationResult.applied(
                                "live_credit_verified"),
                        RecoveryFaultInjector.NONE).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, afterReconciled.status(),
                "exact live credit delta advances APPLIED receipt then RECONCILED");
        equal(CreditIntent.State.RECONCILED,
                afterSink.creditIntents.get(afterIntent.intentId()).state(),
                "credit receipt is durably reconciled exactly once");
    }

    private static void persistedCreditRestartBoundaries() {
        DesiredClaim claim = consumeClaim(
                "credit-restart", new ResourceSelector.Exact(OAK), 4L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 4L, 0L));

        FakeSink preparedSink = new FakeSink(List.of(claim));
        ClaimBackedReservationService preparedService = openService(
                id("prepared-credit-restart-op"), new ClaimAuthorityRegistry(), List.of(claim),
                observer, preparedSink, applyingMutation());
        CreditIntent prepared = creditIntent(
                "prepared-credit-restart", preparedService.operationId(),
                id("prepared-credit-restart-attempt"), 2L);
        preparedService.enterConsumer("consumer", prepared.attemptId());
        preparedSink.creditIntents.put(prepared.intentId(), prepared);
        int[] preparedMutations = {0};
        ClaimBackedReservationService.CreditOperation resumed = preparedService.resumePreparedCredit(
                prepared, intent -> {
                    preparedMutations[0]++;
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "prepared_restart_credit");
                }, RecoveryFaultInjector.NONE);
        ClaimBackedReservationService.CreditResult resumedResult = resumed.poll().result();
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, resumedResult.status(),
                "PREPARED restart reaches one reconciled credit");
        equal(0, preparedSink.creditPrepareCalls,
                "PREPARED restart never attempts duplicate intent persistence");
        equal(1, preparedMutations[0], "PREPARED restart inserts the frozen multi-unit batch once");
        resumed.poll();
        equal(1, preparedMutations[0], "repeat polling cannot credit PREPARED restart twice");
        equal(2L, resumedResult.intent().units(), "credit restart preserves the frozen insertion count");

        FakeSink appliedSink = new FakeSink(List.of(claim));
        ClaimBackedReservationService appliedService = openService(
                id("applied-credit-restart-op"), new ClaimAuthorityRegistry(), List.of(claim),
                observer, appliedSink, applyingMutation());
        CreditIntent applied = creditIntent(
                "applied-credit-restart", appliedService.operationId(),
                id("applied-credit-restart-attempt"), 2L).applied("stored_applied_receipt");
        appliedService.enterConsumer("consumer", applied.attemptId());
        appliedSink.creditIntents.put(applied.intentId(), applied);
        int[] appliedReconcilerCalls = {0};
        ClaimBackedReservationService.CreditResult appliedResult =
                appliedService.beginReconcileCredit(applied, intent -> {
                    appliedReconcilerCalls[0]++;
                    return ClaimBackedReservationService.CreditMutationResult.applied(
                            "must_not_run");
                }).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, appliedResult.status(),
                "APPLIED restart acknowledges its already-persisted receipt");
        equal(0, appliedReconcilerCalls[0],
                "APPLIED restart neither observes nor physically credits a second time");
        equal(CreditIntent.State.RECONCILED,
                appliedSink.creditIntents.get(applied.intentId()).state(),
                "APPLIED receipt advances to RECONCILED without fabrication");

        FakeSink waitingSink = new FakeSink(List.of(claim));
        ClaimBackedReservationService waitingService = openService(
                id("waiting-credit-restart-op"), new ClaimAuthorityRegistry(), List.of(claim),
                observer, waitingSink, applyingMutation());
        CreditIntent waiting = creditIntent(
                "waiting-credit-restart", waitingService.operationId(),
                id("waiting-credit-restart-attempt"), 2L);
        waitingService.enterConsumer("consumer", waiting.attemptId());
        waitingSink.creditIntents.put(waiting.intentId(), waiting);
        ClaimBackedReservationService.CreditResult waitingResult =
                waitingService.beginReconcileCredit(waiting, intent ->
                        new ClaimBackedReservationService.CreditMutationResult(
                                ClaimBackedReservationService.CreditMutationStatus.WAITING_CONTEXT,
                                "furnace_chunk_unloaded")).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.WAITING_CONTEXT, waitingResult.status(),
                "unloaded credit custody waits without inventing an outcome");
        equal(CreditIntent.State.PREPARED,
                waitingSink.creditIntents.get(waiting.intentId()).state(),
                "unloaded credit leaves PREPARED durable state untouched");

        FakeSink ambiguousSink = new FakeSink(List.of(claim));
        ClaimBackedReservationService ambiguousService = openService(
                id("ambiguous-credit-restart-op"), new ClaimAuthorityRegistry(), List.of(claim),
                observer, ambiguousSink, applyingMutation());
        CreditIntent ambiguous = creditIntent(
                "ambiguous-credit-restart", ambiguousService.operationId(),
                id("ambiguous-credit-restart-attempt"), 2L);
        ambiguousService.enterConsumer("consumer", ambiguous.attemptId());
        ambiguousSink.creditIntents.put(ambiguous.intentId(), ambiguous);
        ClaimBackedReservationService.CreditResult ambiguousResult =
                ambiguousService.beginReconcileCredit(ambiguous, intent ->
                        new ClaimBackedReservationService.CreditMutationResult(
                                ClaimBackedReservationService.CreditMutationStatus.AMBIGUOUS,
                                "credit_custody_ambiguous")).poll().result();
        equal(ClaimBackedReservationService.CreditStatus.AMBIGUOUS, ambiguousResult.status(),
                "ambiguous credit custody terminates instead of retrying a transfer");
        equal(CreditIntent.State.PREPARED,
                ambiguousSink.creditIntents.get(ambiguous.intentId()).state(),
                "ambiguous credit preserves inspectable PREPARED evidence");
    }

    private static void armedCreditRecoveryPersistsAmbiguityBeforeCleanup() {
        DesiredClaim claim = consumeClaim(
                "armed-credit-recovery", new ResourceSelector.Exact(OAK), 1L,
                "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        ClaimBackedReservationService service = openService(
                id("armed-credit-recovery-operation"), new ClaimAuthorityRegistry(),
                List.of(claim), observer, sink, applyingMutation());
        CreditIntent base = creditIntent(
                "armed-credit-recovery", service.operationId(),
                id("armed-credit-recovery-attempt"));
        CustodyTransferJournal journal = transferJournal(
                base.intentId(), CustodyTransferJournal.Phase.PLANNED)
                .acknowledgeFurnaceOutputLock()
                .acknowledgeNextSourceSlot()
                .advance(CustodyTransferJournal.Phase.SOURCE_REMOVED)
                .acknowledgeNextDestinationEscrow()
                .advance(CustodyTransferJournal.Phase.DESTINATION_COMMITTED)
                .authorizeNextDestinationInstall()
                .acknowledgeNextDestinationInstall();
        CreditIntent armed = new CreditIntent(
                base.intentId(), base.operationId(), base.executionId(), base.stepId(),
                base.attemptId(), base.outputEffectId(), base.receiptId(), base.resource(),
                base.units(), base.sourceFurnaceCustody(), base.sourceDimensionId(),
                base.sourceBlockPosition(), base.targetBotCustody(),
                base.preCreditSourceItemCount(), base.preCreditOutputCount(),
                base.preCreditTargetItemCount(), base.preCreditTargetDigest(),
                CreditIntent.State.PREPARED, "", journal, 0L,
                FurnaceExperienceSettlementReceipt.armed());
        service.enterConsumer("consumer", armed.attemptId());
        sink.creditIntents.put(armed.intentId(), armed);
        int[] reconcileCalls = {0};
        ClaimBackedReservationService.CreditOperation operation = service.beginReconcileCredit(
                armed,
                current -> {
                    reconcileCalls[0]++;
                    CustodyTransferJournal currentJournal = current.transferJournal();
                    if (current.state() == CreditIntent.State.PREPARED) {
                        return ClaimBackedReservationService.CreditMutationResult.applied(
                                "credit_settlement_position_unknown",
                                currentJournal,
                                FurnaceExperienceSettlementReceipt.ambiguous());
                    }
                    return ClaimBackedReservationService.CreditMutationResult.progress(
                            currentJournal.furnaceOutputLock().state()
                                    == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                    ? "credit_output_release_authorized"
                                    : "credit_output_release_observed",
                            currentJournal.furnaceOutputLock().state()
                                    == CustodyTransferJournal.FurnaceOutputLock.State.HELD
                                    ? currentJournal.authorizeFurnaceOutputRelease()
                                    : currentJournal.acknowledgeFurnaceOutputReleased());
                });
        ClaimBackedReservationService.CreditPoll poll = operation.poll();
        for (int i = 0; i < 4
                && poll.status() == ClaimBackedReservationService.CreditPollStatus.PENDING; i++) {
            poll = operation.poll();
        }
        equal(ClaimBackedReservationService.CreditPollStatus.COMPLETE, poll.status(),
                "ARMED recovery completes after terminal ambiguity and lock cleanup");
        equal(ClaimBackedReservationService.CreditStatus.SUCCESS, poll.result().status(),
                "terminal settlement ambiguity is durably reconciled without replay");
        CreditIntent stored = sink.creditIntents.get(armed.intentId());
        equal(CreditIntent.State.RECONCILED, stored.state(),
                "ARMED recovery reaches a reconciled item receipt");
        equal(FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS,
                stored.settlementReceipt().phase(),
                "ARMED recovery persists terminal settlement ambiguity");
        equal(CustodyTransferJournal.FurnaceOutputLock.State.RELEASED,
                stored.transferJournal().furnaceOutputLock().state(),
                "cold recovery releases the output lock after terminal receipt persistence");
        equal(3, reconcileCalls[0],
                "cold recovery classifies once and performs two cleanup receipt transitions");
        int appliedWrite = sink.writes.indexOf("credit:APPLIED:DESTINATION_COMMITTED");
        int reconciledWrite = sink.writes.indexOf("credit:RECONCILED:DESTINATION_COMMITTED");
        truth(appliedWrite >= 0 && reconciledWrite > appliedWrite,
                "terminal settlement receipt is stored with APPLIED before RECONCILED");
    }

    private static void multiUnitLossWindowsRemainExplicit() {
        DesiredClaim beforeObservation = consumeClaim(
                "loss-before-observation", new ResourceSelector.Exact(OAK), 4L,
                "consumer", 0, false);
        ReconciliationReport beforeReport = new ClaimAllocator().reconcile(
                List.of(beforeObservation), availableObservation(61L, live(OAK, 2L, 0L)));
        equal(2L, allocated(beforeReport, beforeObservation.claimId(), OAK),
                "pre-observation loss allocates each surviving unit once");
        equal(2L, deficit(beforeReport, beforeObservation.claimId()),
                "pre-observation loss remains an explicit claim deficit");
        equal(beforeObservation.sourceBindingIds(),
                beforeReport.deficits().stream()
                        .filter(deficit -> deficit.claimId().equals(beforeObservation.claimId()))
                        .findFirst().orElseThrow().sourceBindingIds(),
                "loss does not erase claim lineage");

        MutableObserver afterObserver = new MutableObserver();
        afterObserver.setAvailable(live(OAK, 4L, 0L));
        FakeSink afterSink = new FakeSink(List.of(beforeObservation));
        ClaimBackedReservationService afterService = openService(
                id("loss-after-observation-op"), new ClaimAuthorityRegistry(),
                List.of(beforeObservation), afterObserver, afterSink, applyingMutation());
        afterService.recount();
        equal(4L, allocated(afterService.currentReport(), beforeObservation.claimId(), OAK),
                "initial observation allocates the four-unit lineage once");
        afterObserver.setAvailable(live(OAK, 3L, 0L));
        afterService.invalidateEpoch("loss_after_observation");
        afterService.recount();
        equal(3L, allocated(afterService.currentReport(), beforeObservation.claimId(), OAK),
                "post-observation loss cannot retain a ghost allocation");
        equal(1L, deficit(afterService.currentReport(), beforeObservation.claimId()),
                "post-observation loss owns one explicit missing unit");

        MutableObserver afterAllocationObserver = new MutableObserver();
        afterAllocationObserver.setAvailable(live(OAK, 4L, 0L));
        FakeSink afterAllocationSink = new FakeSink(List.of(beforeObservation));
        int[] afterAllocationMutations = {0};
        ClaimBackedReservationService afterAllocationService = openService(
                id("loss-after-allocation-op"), new ClaimAuthorityRegistry(),
                List.of(beforeObservation), afterAllocationObserver, afterAllocationSink, command -> {
                    afterAllocationMutations[0]++;
                    return applyingMutation().debit(command);
                });
        afterAllocationService.recount();
        afterAllocationObserver.setAvailable(live(OAK, 2L, 0L));
        UUID allocationLossAttempt = id("loss-after-allocation-attempt");
        afterAllocationService.enterConsumer("consumer", allocationLossAttempt);
        DebitResult allocationLoss = afterAllocationService.beginConsumeAgainstClaim(
                afterAllocationService.operationId(), "consumer",
                allocationLossAttempt, beforeObservation.claimId(), 4L).poll().result();
        equal(DebitResult.Status.STALE_DIGEST, allocationLoss.status(),
                "digest change invalidates an earlier allocation before debit");
        equal(0, afterAllocationMutations[0],
                "lost units are never passed to the physical debit port");
        afterAllocationService.recount();
        equal(2L, deficit(afterAllocationService.currentReport(), beforeObservation.claimId()),
                "after-allocation loss stays explicit in the rejected debit report");

        MutableObserver beforeDebitObserver = new MutableObserver();
        beforeDebitObserver.setAvailable(live(OAK, 4L, 0L));
        GatePreparedSink gateSink = new GatePreparedSink(List.of(beforeObservation));
        long[] physicalUnits = {4L};
        int[] guardedMutations = {0};
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), id("loss-before-debit-op"),
                id("loss-before-debit-authority"), List.of(beforeObservation),
                new ClaimAllocator(), beforeDebitObserver,
                request -> DebitGuard.Decision.authorized(), command -> {
                    guardedMutations[0]++;
                    if (physicalUnits[0] < command.amount()) {
                        return new DebitMutationPort.MutationResult(
                                DebitMutationPort.Status.DIGEST_MISMATCH, List.of(),
                                "live_stock_changed_before_debit");
                    }
                    physicalUnits[0] -= command.amount();
                    return applyingMutation().debit(command);
                }, gateSink, true);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "loss-window authority opens");
        ClaimBackedReservationService gatedService = opened.service();
        UUID gatedAttempt = id("loss-before-debit-attempt");
        gatedService.enterConsumer("consumer", gatedAttempt);
        ClaimBackedReservationService.DebitOperation gatedDebit =
                gatedService.beginConsumeAgainstClaim(
                        gatedService.operationId(), "consumer", gatedAttempt,
                        beforeObservation.claimId(), 4L);
        equal(ClaimBackedReservationService.DebitPollStatus.PENDING, gatedDebit.poll().status(),
                "PREPARED acknowledgement gates physical debit");
        physicalUnits[0] = 2L;
        beforeDebitObserver.setAvailable(live(OAK, 2L, 0L));
        gateSink.prepared.complete(WriteResult.stored());
        DebitResult guarded = gatedDebit.poll().result();
        equal(DebitResult.Status.STALE_DIGEST, guarded.status(),
                "loss after PREPARED but before debit fails on live digest evidence");
        equal(1, guardedMutations[0], "digest guard is consulted exactly once");
        equal(2L, physicalUnits[0], "digest mismatch debits no surviving unit");
        gatedDebit.poll();
        equal(1, guardedMutations[0], "terminal stale debit cannot run twice");
        gatedService.recount();
        equal(2L, deficit(gatedService.currentReport(), beforeObservation.claimId()),
                "pre-debit loss remains inspectable after invalidation");

        DesiredClaim partialClaim = consumeClaim(
                "partial-debit", new ResourceSelector.Exact(OAK), 4L, "consumer", 0, false);
        MutableObserver partialObserver = new MutableObserver();
        partialObserver.setAvailable(live(OAK, 3L, 0L));
        FakeSink partialSink = new FakeSink(List.of(partialClaim));
        int[] partialMutations = {0};
        ClaimBackedReservationService partialService = openService(
                id("partial-debit-op"), new ClaimAuthorityRegistry(), List.of(partialClaim),
                partialObserver, partialSink, command -> {
                    partialMutations[0]++;
                    return applyingMutation().debit(command);
                });
        UUID partialAttempt = id("partial-debit-attempt");
        partialService.enterConsumer("consumer", partialAttempt);
        DebitResult partial = partialService.beginConsumeAgainstClaim(
                partialService.operationId(), "consumer", partialAttempt,
                partialClaim.claimId(), 3L).poll().result();
        equal(DebitResult.Status.PARTIAL_SUCCESS, partial.status(),
                "multi-unit partial debit settles only its authorized three units");
        equal(3L, partial.appliedUnits(), "partial debit receipt freezes three units");
        equal(3L, partialService.desiredClaims().get(0).reconciledUnits(),
                "claim lineage records exactly the applied partial units");
        equal(1L, partialService.desiredClaims().get(0).outstandingUnits(),
                "one outstanding unit remains explicit after partial debit");
        UUID duplicatePartialAttempt = id("duplicate-partial-attempt");
        partialService.enterConsumer("consumer", duplicatePartialAttempt);
        partialService.beginConsumeAgainstClaim(
                partialService.operationId(), "consumer", duplicatePartialAttempt,
                partialClaim.claimId(), 3L).poll();
        equal(1, partialMutations[0], "settled units cannot be debited by an oversized retry");
    }

    private static CreditIntent creditIntent(String label, UUID operationId, UUID attemptId) {
        return creditIntent(label, operationId, attemptId, 1L);
    }

    private static CreditIntent creditIntent(
            String label, UUID operationId, UUID attemptId, long units) {
        CustodyIdentity furnace = new CustodyIdentity(
                "playerengine:furnace_slot", CustodyContract.Scope.VANILLA_CONTAINER,
                "furnace_test");
        return CreditIntent.prepared(
                id(label + "-intent"), operationId, id(label + "-execution"), "consumer",
                attemptId, id(label + "-effect"), id(label + "-receipt"), OAK, units,
                furnace, "minecraft:overworld", 42L, INVENTORY,
                0L, units, 0L,
                InventoryDigest.fresh(availableObservation(0L)));
    }

    private static void boundsAndOverflow() {
        expectThrows(IllegalArgumentException.class, () -> new ResourceClaim(
                id("too-large-claim"), new ResourceSelector.Exact(OAK),
                RecoverySchema.MAX_RESOURCE_UNITS + 1L, ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED),
                "claim quantities enforce frozen bounds");
        expectThrows(ArithmeticException.class, () -> availableObservation(
                50L,
                live(OAK, RecoverySchema.MAX_RESOURCE_UNITS, 0L),
                live(OAK, 1L, 0L)),
                "observation aggregation rejects overflow beyond the frozen unit cap");

        List<DesiredClaim> tooMany = new ArrayList<>();
        for (int index = 0; index <= RecoverySchema.MAX_CLAIMS; index++) {
            tooMany.add(consumeClaim(
                    "many-" + index, new ResourceSelector.Exact(OAK), 1L,
                    "step_" + index, index % RecoverySchema.MAX_STEPS, false));
        }
        expectThrows(IllegalArgumentException.class,
                () -> new ClaimAllocator().reconcile(tooMany, availableObservation(51L, live(OAK, 1L, 0L))),
                "allocator rejects more than the bounded desired claim count");
    }

    private static void explicitDeficitsSurviveStalenessAndDecode() {
        DesiredClaim claim = consumeClaim(
                "persistent-deficit", new ResourceSelector.Exact(OAK), 2L, "consumer", 0, false);
        MutableObserver observer = new MutableObserver();
        observer.setAvailable(live(OAK, 1L, 0L));
        FakeSink sink = new FakeSink(List.of(claim));
        ClaimBackedReservationService service = openService(
                id("persistent-deficit-op"), new ClaimAuthorityRegistry(), List.of(claim), observer, sink,
                applyingMutation());
        ReconciliationReport fresh = service.recount().report();
        equal(1L, deficit(fresh, claim.claimId()), "fresh report contains explicit deficit");
        service.invalidateEpoch("handoff");
        equal(1L, service.explicitDeficits().get(0).missingUnits(),
                "epoch invalidation retains explicit deficit for inspection");
        equal(0, service.currentReport().allocations().size(),
                "handoff drops only derived allocations");

        FakeSink decodedSink = new FakeSink(List.of(claim));
        ClaimBackedReservationService.OpenResult decodedOpen = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), id("decoded-summary-op"), id("decoded-summary-authority"),
                List.of(claim), fresh, 0L, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), applyingMutation(),
                ClaimMutationSink.detachedFixture(decodedSink), true);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, decodedOpen.status(), "decoded service opens");
        ClaimBackedReservationService decoded = decodedOpen.service();
        equal(ReconciliationReport.Freshness.STALE, decoded.currentReport().freshness(),
                "decoded live report is stale by construction");
        equal(0, decoded.currentReport().allocations().size(),
                "decoded allocation never authorizes execution");
        equal(1L, decoded.explicitDeficits().get(0).missingUnits(),
                "decoded explicit deficit remains inspectable");
        truth(decoded.allocationEpoch() > fresh.observationEpoch(),
                "decode advances the allocation epoch");
    }

    private static ClaimBackedReservationService openService(
            UUID operationId,
            ClaimAuthorityRegistry registry,
            List<DesiredClaim> claims,
            MutableObserver observer,
            FakeSink sink,
            DebitMutationPort mutation
    ) {
        ClaimBackedReservationService.OpenResult result = ClaimBackedReservationService.openDurable(
                registry, operationId, id("authority-" + operationId), claims, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), mutation,
                ClaimMutationSink.detachedFixture(sink), true);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, result.status(), "durable authority opens");
        return result.service();
    }

    private static ClaimBackedReservationService openServiceWithFaults(
            UUID operationId,
            List<DesiredClaim> claims,
            MutableObserver observer,
            FakeSink sink,
            DebitMutationPort mutation,
            RecoveryFaultInjector faults
    ) {
        ClaimBackedReservationService.OpenResult result = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id("authority-" + operationId), claims,
                null, 0L, new ClaimAllocator(), observer,
                request -> DebitGuard.Decision.authorized(), mutation,
                ClaimMutationSink.detachedFixture(sink), true, faults);
        equal(ClaimBackedReservationService.OpenStatus.OPENED, result.status(),
                "fault-injected durable authority opens");
        return result.service();
    }

    private static DebitMutationPort applyingMutation() {
        return command -> {
            long remaining = command.amount();
            List<ClaimAllocation.ResourceAmount> applied = new ArrayList<>();
            for (ClaimAllocation.ResourceAmount authorized : command.authorizedAllocation()) {
                if (remaining == 0L) break;
                long grant = Math.min(remaining, authorized.units());
                if (grant > 0L) {
                    applied.add(new ClaimAllocation.ResourceAmount(authorized.resource(), grant));
                    remaining -= grant;
                }
            }
            if (applied.isEmpty()) {
                return new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.INSUFFICIENT_STOCK, List.of(), "insufficient_stock");
            }
            return new DebitMutationPort.MutationResult(
                    DebitMutationPort.Status.APPLIED, applied, "inventory_debit");
        };
    }

    private static DesiredClaim consumeClaim(
            String id,
            ResourceSelector selector,
            long amount,
            String step,
            int order,
            boolean inFlight
    ) {
        return claim(
                id, selector, amount, ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED, INVENTORY,
                step, order, inFlight, DesiredClaim.Mode.CONSUME,
                new DesiredClaim.Lifetime(order, order));
    }

    private static DesiredClaim claim(
            String label,
            ResourceSelector selector,
            long amount,
            ResourceClaim.ClaimKind kind,
            CustodyContract custody,
            CustodyIdentity identity,
            String step,
            int order,
            boolean inFlight,
            DesiredClaim.Mode mode,
            DesiredClaim.Lifetime lifetime
    ) {
        ResourceClaim claim = new ResourceClaim(id("claim-" + label), selector, amount, kind, custody);
        return new DesiredClaim(
                claim, step, order, inFlight, mode, DesiredClaim.DurableLifecycle.DUE,
                DesiredClaim.ProductionState.EXPECTED_LIVE, identity, lifetime,
                selector.species(), List.of(id("binding-" + label)), 0L);
    }

    private static DesiredClaim replaceLifetime(DesiredClaim claim, DesiredClaim.Lifetime lifetime) {
        return new DesiredClaim(
                claim.claim(), claim.consumerStepId(), claim.consumerOrder(), claim.inFlight(), claim.mode(),
                claim.lifecycle(), claim.productionState(), claim.custodyIdentity(), lifetime,
                claim.speciesPreference(), claim.sourceBindingIds(), claim.reconciledUnits());
    }

    private static DesiredClaim replacePreference(DesiredClaim claim, List<ResourceKey> preference) {
        return new DesiredClaim(
                claim.claim(), claim.consumerStepId(), claim.consumerOrder(), claim.inFlight(), claim.mode(),
                claim.lifecycle(), claim.productionState(), claim.custodyIdentity(), claim.lifetime(),
                preference, claim.sourceBindingIds(), claim.reconciledUnits());
    }

    private static LiveClaimObservation availableObservation(
            long epoch,
            LiveClaimObservation.ObservedStock... stock
    ) {
        return observationFor(epoch, INVENTORY, stock);
    }

    private static LiveClaimObservation observationFor(
            long epoch,
            CustodyIdentity identity,
            LiveClaimObservation.ObservedStock... stock
    ) {
        return new LiveClaimObservation(
                epoch,
                List.of(new LiveClaimObservation.CustodyContext(
                        identity, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                List.of(stock));
    }

    private static LiveClaimObservation.CustodyContext availableContext() {
        return new LiveClaimObservation.CustodyContext(
                INVENTORY, LiveClaimObservation.ContextState.AVAILABLE, "live_observed");
    }

    private static LiveClaimObservation.ObservedStock live(
            ResourceKey key,
            long units,
            long durability
    ) {
        return live(INVENTORY, key, units, durability);
    }

    private static LiveClaimObservation.ObservedStock live(
            CustodyIdentity identity,
            ResourceKey key,
            long units,
            long durability
    ) {
        return new LiveClaimObservation.ObservedStock(
                identity, key, units, durability, LiveClaimObservation.Evidence.LIVE_OBSERVED);
    }

    private static ClaimAllocation allocation(ReconciliationReport report, UUID claimId) {
        return report.allocations().stream()
                .filter(value -> value.claimId().equals(claimId))
                .findFirst().orElseThrow(() -> new AssertionError("missing allocation for " + claimId));
    }

    private static long allocated(ReconciliationReport report, UUID claimId, ResourceKey resource) {
        return report.allocations().stream()
                .filter(value -> value.claimId().equals(claimId))
                .flatMap(value -> value.resources().stream())
                .filter(value -> value.resource().equals(resource))
                .mapToLong(ClaimAllocation.ResourceAmount::units)
                .sum();
    }

    private static long allocatedTotal(ReconciliationReport report) {
        return report.allocations().stream().mapToLong(ClaimAllocation::allocatedUnits).sum();
    }

    private static long deficit(ReconciliationReport report, UUID claimId) {
        return report.deficits().stream()
                .filter(value -> value.claimId().equals(claimId))
                .mapToLong(ClaimDeficit::missingUnits)
                .sum();
    }

    private static long totalDeficit(ReconciliationReport report) {
        return report.deficits().stream().mapToLong(ClaimDeficit::missingUnits).sum();
    }

    private static ClaimObservationStatus.State status(ReconciliationReport report, UUID claimId) {
        return report.statuses().stream()
                .filter(value -> value.claimId().equals(claimId))
                .map(ClaimObservationStatus::state)
                .findFirst().orElseThrow(() -> new AssertionError("missing status for " + claimId));
    }

    private static UUID id(String value) {
        return RecoveryIds.semanticId("playerengine:r3_test", value);
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void truth(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectThrows(
            Class<? extends Throwable> type,
            Runnable action,
            String message
    ) {
        try {
            action.run();
        } catch (Throwable throwable) {
            if (type.isInstance(throwable)) return;
            throw new AssertionError(message + " (wrong exception " + throwable + ")", throwable);
        }
        throw new AssertionError(message + " (no exception)");
    }

    private static final class MutableObserver implements LiveCustodyObserver {
        private List<LiveClaimObservation.ObservedStock> stock = List.of();
        private long epochOffset;

        private void setAvailable(LiveClaimObservation.ObservedStock... values) {
            stock = List.of(values);
        }

        private void forceEpochOffset(long offset) {
            epochOffset = offset;
        }

        @Override
        public LiveClaimObservation observe(ObservationRequest request) {
            return new LiveClaimObservation(
                    request.expectedEpoch() + epochOffset,
                    request.requiredCustodies().stream()
                            .map(identity -> new LiveClaimObservation.CustodyContext(
                                    identity, LiveClaimObservation.ContextState.AVAILABLE, "live_observed"))
                            .toList(),
                    stock);
        }
    }

    private static final class FakeSink implements ClaimMutationSink.DetachedSynchronousFixture {
        private final Map<UUID, DesiredClaim> claims = new HashMap<>();
        private final Map<UUID, EffectIntent> intents = new HashMap<>();
        private final Map<UUID, CreditIntent> creditIntents = new HashMap<>();
        private ReconciliationReport report;
        private boolean rejectClaimReplacement;
        private boolean rejectNextReconciliation;
        private int creditPrepareCalls;
        private final List<String> writes = new ArrayList<>();

        private FakeSink(List<DesiredClaim> initialClaims) {
            initialClaims.forEach(value -> claims.put(value.claimId(), value));
        }

        private void seedIntent(EffectIntent intent) {
            intents.put(intent.intentId(), intent);
        }

        @Override
        public WriteResult persistReconciliation(ReconciliationReport report) {
            if (rejectNextReconciliation) {
                rejectNextReconciliation = false;
                return new WriteResult(WriteStatus.STALE_REVISION, "write_barrier_busy");
            }
            this.report = report;
            return WriteResult.stored();
        }

        @Override
        public WriteResult createIntent(EffectIntent prepared) {
            if (intents.putIfAbsent(prepared.intentId(), prepared) != null) {
                return new WriteResult(WriteStatus.STALE_REVISION, "intent_already_exists");
            }
            writes.add("intent:" + prepared.state() + ":" + prepared.transferJournal().phase());
            return WriteResult.stored();
        }

        @Override
        public WriteResult advanceIntent(EffectIntent expected, EffectIntent next) {
            if (!Objects.equals(intents.get(expected.intentId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "intent_revision_stale");
            }
            intents.put(next.intentId(), next);
            writes.add("intent:" + next.state() + ":" + next.transferJournal().phase());
            return WriteResult.stored();
        }

        @Override
        public WriteResult prepareCreditIntent(CreditIntent prepared) {
            creditPrepareCalls++;
            if (creditIntents.putIfAbsent(prepared.intentId(), prepared) != null) {
                return new WriteResult(WriteStatus.STALE_REVISION, "credit_intent_exists");
            }
            return WriteResult.stored();
        }

        @Override
        public WriteResult advanceCreditIntent(CreditIntent expected, CreditIntent next) {
            if (!Objects.equals(creditIntents.get(expected.intentId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "credit_intent_stale");
            }
            creditIntents.put(next.intentId(), next);
            writes.add("credit:" + next.state() + ":" + next.transferJournal().phase());
            return WriteResult.stored();
        }

        @Override
        public WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next) {
            if (rejectClaimReplacement) {
                return new WriteResult(WriteStatus.REJECTED, "claim_write_rejected");
            }
            if (!Objects.equals(claims.get(expected.claimId()), expected)) {
                return new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale");
            }
            claims.put(next.claimId(), next);
            writes.add("claim");
            return WriteResult.stored();
        }

        @Override
        public WriteResult replaceClaims(List<DesiredClaim> expected, List<DesiredClaim> next) {
            for (DesiredClaim value : expected) {
                if (!Objects.equals(claims.get(value.claimId()), value)) {
                    return new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale");
                }
            }
            claims.clear();
            next.forEach(value -> claims.put(value.claimId(), value));
            return WriteResult.stored();
        }
    }

    /** Async PREPARED gate used to mutate live stock in the last safe window before physical debit. */
    private static final class GatePreparedSink implements ClaimMutationSink {
        private final Map<UUID, DesiredClaim> claims = new HashMap<>();
        private final Map<UUID, EffectIntent> intents = new HashMap<>();
        private final CompletableFuture<WriteResult> prepared = new CompletableFuture<>();

        private GatePreparedSink(List<DesiredClaim> initialClaims) {
            initialClaims.forEach(value -> claims.put(value.claimId(), value));
        }

        @Override
        public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override
        public CompletionStage<WriteResult> createIntent(EffectIntent value) {
            intents.put(value.intentId(), value);
            return prepared;
        }

        @Override
        public CompletionStage<WriteResult> advanceIntent(EffectIntent expected, EffectIntent next) {
            if (!Objects.equals(intents.get(expected.intentId()), expected)) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.STALE_REVISION, "intent_revision_stale"));
            }
            intents.put(next.intentId(), next);
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override
        public CompletionStage<WriteResult> replaceClaim(DesiredClaim expected, DesiredClaim next) {
            if (!Objects.equals(claims.get(expected.claimId()), expected)) {
                return CompletableFuture.completedFuture(
                        new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale"));
            }
            claims.put(next.claimId(), next);
            return CompletableFuture.completedFuture(WriteResult.stored());
        }

        @Override
        public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected, List<DesiredClaim> next) {
            for (DesiredClaim value : expected) {
                if (!Objects.equals(claims.get(value.claimId()), value)) {
                    return CompletableFuture.completedFuture(
                            new WriteResult(WriteStatus.STALE_REVISION, "claim_revision_stale"));
                }
            }
            claims.clear();
            next.forEach(value -> claims.put(value.claimId(), value));
            return CompletableFuture.completedFuture(WriteResult.stored());
        }
    }

    private static final class AsyncSink implements ClaimMutationSink {
        private CompletableFuture<WriteResult> recount;
        private CompletableFuture<WriteResult> prepared;
        private CompletableFuture<WriteResult> applied;
        private CompletableFuture<WriteResult> claim;
        private CompletableFuture<WriteResult> reconciled;

        @Override
        public CompletionStage<WriteResult> persistReconciliation(ReconciliationReport report) {
            recount = new CompletableFuture<>();
            return recount;
        }

        @Override
        public CompletionStage<WriteResult> createIntent(EffectIntent preparedIntent) {
            prepared = new CompletableFuture<>();
            return prepared;
        }

        @Override
        public CompletionStage<WriteResult> advanceIntent(EffectIntent expected, EffectIntent next) {
            if (next.state() == EffectIntent.State.APPLIED) {
                applied = new CompletableFuture<>();
                return applied;
            }
            reconciled = new CompletableFuture<>();
            return reconciled;
        }

        @Override
        public CompletionStage<WriteResult> replaceClaim(DesiredClaim expected, DesiredClaim next) {
            claim = new CompletableFuture<>();
            return claim;
        }

        @Override
        public CompletionStage<WriteResult> replaceClaims(
                List<DesiredClaim> expected,
                List<DesiredClaim> next
        ) {
            return CompletableFuture.completedFuture(WriteResult.stored());
        }
    }
}
