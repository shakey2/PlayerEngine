package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.agentic.MaterialReservationService;
import com.player2.playerengine.agentic.resume.ClaimAllocation;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.CustodyContract;
import com.player2.playerengine.agentic.resume.CustodyIdentity;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DebitResult;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.LiveClaimObservation;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.ResourceClaim;
import com.player2.playerengine.agentic.resume.ResourceKey;
import com.player2.playerengine.agentic.resume.ResourceSelector;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;

/** Framework-free regression checks for durable-only fuel exclusions. */
public final class FuelPlannerSelfTest {

    private FuelPlannerSelfTest() {}

    public static void runAll() {
        Object claimedInput = new Object();
        Object otherFuel = new Object();
        require(FuelPlanner.matchesExplicitExclusion(claimedInput, claimedInput),
                "the durable smelt input is excluded");
        require(!FuelPlanner.matchesExplicitExclusion(otherFuel, claimedInput),
                "unrelated preferred fuel remains eligible");
        require(!FuelPlanner.matchesExplicitExclusion(claimedInput, null),
                "the legacy overload has no explicit exclusion");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        durableFuelUsesItsExactClaimAndReceipt();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("FuelPlannerSelfTest: all checks passed");
    }

    private static void durableFuelUsesItsExactClaimAndReceipt() {
        ResourceKey coal = ResourceKey.simple("minecraft:item", "minecraft:coal");
        CustodyContract custody = new CustodyContract(
                "playerengine:inventory", CustodyContract.Scope.OWNER_INVENTORY,
                CustodyContract.Ownership.CONSUMED, false);
        CustodyIdentity inventory = CustodyIdentity.of(custody, "fuel_owner_inventory");
        ResourceClaim frozen = new ResourceClaim(
                id("fuel_demand"), new ResourceSelector.Exact(coal), 1L,
                ResourceClaim.ClaimKind.CONSUMPTIVE, custody);
        DesiredClaim desired = new DesiredClaim(
                frozen, "smelt", 0, true, DesiredClaim.Mode.CONSUME,
                DesiredClaim.DurableLifecycle.DUE, DesiredClaim.ProductionState.EXPECTED_LIVE,
                inventory, new DesiredClaim.Lifetime(0, 0), List.of(coal),
                List.of(id("fuel_binding")), 0L);
        UUID operationId = id("fuel_operation");
        StoredSink writes = new StoredSink(desired);
        ClaimBackedReservationService.OpenResult opened = ClaimBackedReservationService.openDurable(
                new ClaimAuthorityRegistry(), operationId, id("fuel_authority"), List.of(desired),
                new ClaimAllocator(), request -> new LiveClaimObservation(
                        request.expectedEpoch(),
                        List.of(new LiveClaimObservation.CustodyContext(
                                inventory, LiveClaimObservation.ContextState.AVAILABLE, "live_observed")),
                        List.of(new LiveClaimObservation.ObservedStock(
                                inventory, coal, 1L, 0L,
                                LiveClaimObservation.Evidence.LIVE_OBSERVED))),
                request -> DebitGuard.Decision.authorized(),
                command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.REJECTED, List.of(), "unused_default_mutation"),
                ClaimMutationSink.detachedFixture(writes), true);
        require(opened.status() == ClaimBackedReservationService.OpenStatus.OPENED,
                "durable fuel authority opens");
        MaterialReservationService ledger = new MaterialReservationService();
        UUID attemptId = id("fuel_attempt");
        ledger.installDurableAuthority(operationId, opened.service());
        ledger.enterDurableStep(operationId, "smelt", attemptId);

        Optional<FuelPlanner.FuelPlan> plan = new FuelPlanner().plan(8, 200, null, ledger, null);
        require(plan.isPresent() && plan.get().fuelItem() == Items.COAL
                        && plan.get().fuelCount() == 1,
                "durable planning selects only the exact current coal claim");
        require(ledger.readCurrentConsumptiveClaim(Items.CHARCOAL).freeUnits() == 0,
                "unclaimed preferred charcoal fails closed");

        MaterialReservationService.DebitStartResult started = ledger.beginCurrentDebit(
                Items.COAL, plan.get().fuelCount(), command -> new DebitMutationPort.MutationResult(
                        DebitMutationPort.Status.APPLIED,
                        List.of(new ClaimAllocation.ResourceAmount(coal, command.amount())),
                        "fuel_to_furnace_transfer"));
        require(started.status() == MaterialReservationService.DebitStartStatus.STARTED,
                "exact fuel claim starts its durable debit");
        ClaimBackedReservationService.DebitPoll poll = started.operation().poll();
        require(poll.status() == ClaimBackedReservationService.DebitPollStatus.COMPLETE
                        && poll.result().status() == DebitResult.Status.SUCCESS,
                "fuel transfer completes only through the durable debit receipt");
        require(writes.intents.size() == 1
                        && writes.intents.values().iterator().next().state()
                        == EffectIntent.State.RECONCILED,
                "fuel PREPARED/APPLIED receipt reaches RECONCILED");
        require(writes.claims.get(desired.claimId()).lifecycle()
                        == DesiredClaim.DurableLifecycle.CONSUMED,
                "fuel debit consumes the exact frozen claim");
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(
                ("playerengine:r3_fuel_test:" + value).getBytes(StandardCharsets.UTF_8));
    }

    private static final class StoredSink implements ClaimMutationSink.DetachedSynchronousFixture {
        private final Map<UUID, DesiredClaim> claims = new HashMap<>();
        private final Map<UUID, EffectIntent> intents = new HashMap<>();

        private StoredSink(DesiredClaim claim) {
            claims.put(claim.claimId(), claim);
        }

        @Override
        public ClaimMutationSink.WriteResult persistReconciliation(ReconciliationReport report) {
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult createIntent(EffectIntent prepared) {
            if (intents.putIfAbsent(prepared.intentId(), prepared) != null) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "fuel_intent_exists");
            }
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult advanceIntent(EffectIntent expected, EffectIntent next) {
            if (!java.util.Objects.equals(intents.get(expected.intentId()), expected)) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "fuel_intent_stale");
            }
            intents.put(next.intentId(), next);
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult replaceClaim(DesiredClaim expected, DesiredClaim next) {
            if (!java.util.Objects.equals(claims.get(expected.claimId()), expected)) {
                return new ClaimMutationSink.WriteResult(
                        ClaimMutationSink.WriteStatus.STALE_REVISION, "fuel_claim_stale");
            }
            claims.put(next.claimId(), next);
            return ClaimMutationSink.WriteResult.stored();
        }

        @Override
        public ClaimMutationSink.WriteResult replaceClaims(
                List<DesiredClaim> expected,
                List<DesiredClaim> next
        ) {
            claims.clear();
            next.forEach(value -> claims.put(value.claimId(), value));
            return ClaimMutationSink.WriteResult.stored();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
