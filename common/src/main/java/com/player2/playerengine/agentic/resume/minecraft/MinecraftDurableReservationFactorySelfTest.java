package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.ClaimObservationStatus;
import com.player2.playerengine.agentic.resume.CreditGuard;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.EffectIntentReconciler;
import com.player2.playerengine.agentic.resume.InventoryDigest;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.PersistedIntentReconciliationGate;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Framework-free proof that the production resume factory hydrates every decoded R3 authority field. */
public final class MinecraftDurableReservationFactorySelfTest {

    private static final ResourceKey OAK =
            ResourceKey.simple("minecraft:item", "minecraft:oak_log");
    private static final CustodyContract CONSUMED = new CustodyContract(
            "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
            CustodyContract.Ownership.CONSUMED, false);
    private static final CustodyIdentity INVENTORY = CustodyIdentity.of(CONSUMED, "owner_inventory");

    private MinecraftDurableReservationFactorySelfTest() {}

    public static void runAll() {
        decodedTicketFieldsSurviveFactoryResumeAndGateAdoption();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("MinecraftDurableReservationFactorySelfTest: all checks passed");
    }

    private static void decodedTicketFieldsSurviveFactoryResumeAndGateAdoption() {
        UUID operationId = id("operation");
        UUID attemptId = id("attempt");
        ResourceClaim resourceClaim = new ResourceClaim(
                id("demand"), new ResourceSelector.Exact(OAK), 10L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, CONSUMED);
        DesiredClaim claim = new DesiredClaim(
                resourceClaim, "smelt", 0, true, DesiredClaim.Mode.CONSUME,
                DesiredClaim.DurableLifecycle.DUE, DesiredClaim.ProductionState.EXPECTED_LIVE,
                INVENTORY, new DesiredClaim.Lifetime(0, 0), List.of(OAK),
                List.of(id("binding")), 0L);
        LiveClaimObservation decodedObservation = observation(7L, 5L);
        Map<UUID, Long> pendingCapacity = Map.of(claim.claimId(), 5L);
        ReconciliationReport decodedReport = new ClaimAllocator().reconcile(
                List.of(claim), decodedObservation, pendingCapacity);
        EffectIntent debit = EffectIntent.prepared(
                id("debit"), operationId, "smelt", attemptId, claim, 1L,
                decodedReport.digest(), List.of(new ClaimAllocation.ResourceAmount(OAK, 1L)));
        CustodyIdentity furnace = new CustodyIdentity(
                "playerengine:furnace_slot", CustodyContract.Scope.VANILLA_CONTAINER,
                "overworld_42_output");
        CreditIntent credit = CreditIntent.prepared(
                id("credit"), operationId, id("execution"), "smelt", attemptId,
                id("output_effect"), id("receipt"), OAK, 1L, furnace,
                "minecraft:overworld", 42L, INVENTORY, 1L, 1L, 5L,
                InventoryDigest.fresh(observation(0L, 5L)));

        StoredSink fixture = new StoredSink(claim, debit, credit);
        ClaimBackedReservationService.OpenResult opened =
                MinecraftDurableReservationFactory.openStrictResumeWithPorts(
                        operationId, List.of(claim), decodedReport, 8L,
                        List.of(debit), List.of(credit), pendingCapacity,
                        id("authority"), new ClaimAuthorityRegistry(),
                        request -> DebitGuard.Decision.authorized(),
                        request -> CreditGuard.Decision.authorized(),
                        request -> observation(request.expectedEpoch(), 5L),
                        command -> new DebitMutationPort.MutationResult(
                                DebitMutationPort.Status.REJECTED, List.of(), "unused_mutation"),
                        ClaimMutationSink.detachedFixture(fixture));
        equal(ClaimBackedReservationService.OpenStatus.OPENED, opened.status(),
                "production resume factory opens decoded ticket state");
        ClaimBackedReservationService authority = opened.service();

        ClaimBackedReservationService.RecountResult recount = authority.recount();
        equal(ClaimBackedReservationService.RecountStatus.FRESH, recount.status(),
                "decoded report is replaced by a fresh factory observer recount");
        equal(5L, recount.report().allocations().get(0).allocatedUnits(),
                "pending producer capacity caps live acquisition to the unfinished half");
        equal(0, recount.report().deficits().size(),
                "five live plus five pending does not create a duplicate deficit");
        equal(ClaimObservationStatus.State.PENDING_PRODUCTION,
                recount.report().statuses().get(0).state(),
                "the exact decoded pending-capacity map reaches allocator reconciliation");
        equal(ClaimBackedReservationService.TerminalReleaseStatus.PENDING_INTENT,
                authority.releaseTerminal().status(),
                "both hydrated intent collections block release before adoption");
        authority.enterConsumer("smelt", attemptId);

        PersistedIntentReconciliationGate gate = new PersistedIntentReconciliationGate(
                authority, List.of(debit), List.of(credit),
                ignored -> intent -> new EffectIntentReconciler.Decision(
                        EffectIntentReconciler.Outcome.NOT_APPLIED, List.of(),
                        "factory_restart_debit_not_applied"),
                ignored -> intent -> new ClaimBackedReservationService.CreditMutationResult(
                        ClaimBackedReservationService.CreditMutationStatus.NOT_APPLIED,
                        "factory_restart_credit_not_applied"));
        PersistedIntentReconciliationGate.PollResult gateResult = gate.poll();
        equal(PersistedIntentReconciliationGate.GateStatus.CLEAR, gateResult.status(),
                "decoded debit and credit intents reconcile before adoption: "
                        + gateResult.reasonToken());
        equal(EffectIntent.State.RECONCILED, fixture.debits.get(debit.intentId()).state(),
                "factory forwards the exact decoded debit list");
        equal(CreditIntent.State.RECONCILED, fixture.credits.get(credit.intentId()).state(),
                "factory forwards the exact decoded credit list");
        equal(ClaimBackedReservationService.TerminalReleaseStatus.RELEASED,
                authority.releaseTerminal().status(),
                "release succeeds only after the factory-hydrated gate clears");
    }

    private static LiveClaimObservation observation(long epoch, long units) {
        return new LiveClaimObservation(
                epoch,
                List.of(new LiveClaimObservation.CustodyContext(
                        INVENTORY, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                units == 0L ? List.of() : List.of(new LiveClaimObservation.ObservedStock(
                        INVENTORY, OAK, units, 0L,
                        LiveClaimObservation.Evidence.LIVE_OBSERVED)));
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(
                ("playerengine:r3_factory_test:" + value).getBytes(StandardCharsets.UTF_8));
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static final class StoredSink implements ClaimMutationSink.DetachedSynchronousFixture {
        private final Map<UUID, DesiredClaim> claims = new HashMap<>();
        private final Map<UUID, EffectIntent> debits = new HashMap<>();
        private final Map<UUID, CreditIntent> credits = new HashMap<>();

        private StoredSink(DesiredClaim claim, EffectIntent debit, CreditIntent credit) {
            claims.put(claim.claimId(), claim);
            debits.put(debit.intentId(), debit);
            credits.put(credit.intentId(), credit);
        }

        @Override
        public ClaimMutationSink.WriteResult persistReconciliation(ReconciliationReport report) {
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult createIntent(EffectIntent prepared) {
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult advanceIntent(EffectIntent expected, EffectIntent next) {
            if (!Objects.equals(debits.get(expected.intentId()), expected)) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "debit_revision_stale");
            }
            debits.put(next.intentId(), next);
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult prepareCreditIntent(CreditIntent prepared) {
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult advanceCreditIntent(CreditIntent expected, CreditIntent next) {
            if (!Objects.equals(credits.get(expected.intentId()), expected)) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "credit_revision_stale");
            }
            credits.put(next.intentId(), next);
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next) {
            if (!Objects.equals(claims.get(expected.claimId()), expected)) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "claim_revision_stale");
            }
            claims.put(next.claimId(), next);
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult replaceClaims(
                List<DesiredClaim> expected,
                List<DesiredClaim> next
        ) {
            for (DesiredClaim value : expected) {
                if (!Objects.equals(claims.get(value.claimId()), value)) {
                    return new ClaimMutationSink.WriteResult(
                            ClaimMutationSink.WriteStatus.STALE_REVISION, "claim_revision_stale");
                }
            }
            claims.clear();
            next.forEach(value -> claims.put(value.claimId(), value));
            return ClaimMutationSink.WriteResult.stored();
        }
    }
}
