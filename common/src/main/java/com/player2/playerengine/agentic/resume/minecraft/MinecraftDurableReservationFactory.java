package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.ClaimAllocator;
import com.player2.playerengine.agentic.resume.ClaimAuthorityRegistry;
import com.player2.playerengine.agentic.resume.ClaimBackedReservationService;
import com.player2.playerengine.agentic.resume.ClaimMutationSink;
import com.player2.playerengine.agentic.resume.CreditGuard;
import com.player2.playerengine.agentic.resume.CreditIntent;
import com.player2.playerengine.agentic.resume.DebitGuard;
import com.player2.playerengine.agentic.resume.DebitMutationPort;
import com.player2.playerengine.agentic.resume.DesiredClaim;
import com.player2.playerengine.agentic.resume.DurableChainSnapshot;
import com.player2.playerengine.agentic.resume.DurableClaimSnapshotAdapter;
import com.player2.playerengine.agentic.resume.EffectIntent;
import com.player2.playerengine.agentic.resume.LiveCustodyObserver;
import com.player2.playerengine.agentic.resume.ReconciliationReport;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Strict Minecraft wiring for one operation-scoped durable claim authority. */
public final class MinecraftDurableReservationFactory {

    private MinecraftDurableReservationFactory() {}

    public static ClaimBackedReservationService.OpenResult openStrict(
            PlayerEngineController controller,
            DurableChainSnapshot snapshot,
            String currentStepId,
            Set<String> completedStepIds,
            UUID authorityId,
            ClaimAuthorityRegistry authorityRegistry,
            DebitGuard debitGuard,
            ClaimMutationSink mutationSink,
            DurableClaimSnapshotAdapter.ClaimSemanticsResolver semanticsResolver
    ) {
        return openStrict(controller, snapshot, currentStepId, completedStepIds, authorityId,
                authorityRegistry, debitGuard, request -> CreditGuard.Decision.authorized(),
                mutationSink, semanticsResolver);
    }

    public static ClaimBackedReservationService.OpenResult openStrict(
            PlayerEngineController controller,
            DurableChainSnapshot snapshot,
            String currentStepId,
            Set<String> completedStepIds,
            UUID authorityId,
            ClaimAuthorityRegistry authorityRegistry,
            DebitGuard debitGuard,
            CreditGuard creditGuard,
            ClaimMutationSink mutationSink,
            DurableClaimSnapshotAdapter.ClaimSemanticsResolver semanticsResolver
    ) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(snapshot, "snapshot");
        MinecraftResourceKeyAdapter resourceKeys = new MinecraftResourceKeyAdapter();
        MinecraftContainerCustodyObserver containers =
                new MinecraftContainerCustodyObserver(controller, resourceKeys);
        MinecraftLiveCustodyObserver observer =
                new MinecraftLiveCustodyObserver(controller, resourceKeys, containers);
        List<DesiredClaim> claims = DurableClaimSnapshotAdapter.convert(
                snapshot,
                currentStepId,
                completedStepIds,
                semanticsResolver,
                new MinecraftClaimCustodyIdentityResolver(observer));
        return ClaimBackedReservationService.openDurable(
                authorityRegistry,
                snapshot.operationId(),
                authorityId,
                claims,
                null,
                0L,
                new ClaimAllocator(),
                observer,
                debitGuard,
                creditGuard,
                new MinecraftInventoryDebitMutationPort(controller, resourceKeys),
                mutationSink,
                List.of(),
                List.of(),
                DurableClaimSnapshotAdapter.pendingProductionCapacity(snapshot, completedStepIds),
                true,
                com.player2.playerengine.agentic.resume.RecoveryFaultInjector.NONE);
    }

    /**
     * Opens resume authority from ticket-persisted R3 state. Resume must never regenerate claims from
     * the frozen snapshot because reconciled quantities and lifecycle are durable authority.
     */
    public static ClaimBackedReservationService.OpenResult openStrictResume(
            PlayerEngineController controller,
            UUID operationId,
            List<DesiredClaim> persistedClaims,
            ReconciliationReport persistedReconciliation,
            long initialEpoch,
            UUID authorityId,
            ClaimAuthorityRegistry authorityRegistry,
            DebitGuard debitGuard,
            ClaimMutationSink mutationSink
    ) {
        return openStrictResume(controller, operationId, persistedClaims, persistedReconciliation,
                initialEpoch, List.of(), List.of(), Map.of(), authorityId, authorityRegistry,
                debitGuard, request -> CreditGuard.Decision.authorized(), mutationSink);
    }

    public static ClaimBackedReservationService.OpenResult openStrictResume(
            PlayerEngineController controller,
            UUID operationId,
            List<DesiredClaim> persistedClaims,
            ReconciliationReport persistedReconciliation,
            long initialEpoch,
            List<EffectIntent> persistedDebitIntents,
            List<CreditIntent> persistedCreditIntents,
            Map<UUID, Long> pendingProductionCapacity,
            UUID authorityId,
            ClaimAuthorityRegistry authorityRegistry,
            DebitGuard debitGuard,
            CreditGuard creditGuard,
            ClaimMutationSink mutationSink
    ) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(persistedClaims, "persistedClaims");
        MinecraftResourceKeyAdapter resourceKeys = new MinecraftResourceKeyAdapter();
        MinecraftContainerCustodyObserver containers =
                new MinecraftContainerCustodyObserver(controller, resourceKeys);
        MinecraftLiveCustodyObserver observer =
                new MinecraftLiveCustodyObserver(controller, resourceKeys, containers);
        return openStrictResumeWithPorts(
                operationId, persistedClaims, persistedReconciliation, initialEpoch,
                persistedDebitIntents, persistedCreditIntents, pendingProductionCapacity,
                authorityId, authorityRegistry, debitGuard, creditGuard, observer,
                new MinecraftInventoryDebitMutationPort(controller, resourceKeys), mutationSink);
    }

    /** Package-private runtime seam used to verify decoded-ticket wiring without a live client. */
    static ClaimBackedReservationService.OpenResult openStrictResumeWithPorts(
            UUID operationId,
            List<DesiredClaim> persistedClaims,
            ReconciliationReport persistedReconciliation,
            long initialEpoch,
            List<EffectIntent> persistedDebitIntents,
            List<CreditIntent> persistedCreditIntents,
            Map<UUID, Long> pendingProductionCapacity,
            UUID authorityId,
            ClaimAuthorityRegistry authorityRegistry,
            DebitGuard debitGuard,
            CreditGuard creditGuard,
            LiveCustodyObserver observer,
            DebitMutationPort mutationPort,
            ClaimMutationSink mutationSink
    ) {
        return ClaimBackedReservationService.openDurable(
                authorityRegistry,
                operationId,
                authorityId,
                persistedClaims,
                persistedReconciliation,
                initialEpoch,
                new ClaimAllocator(),
                observer,
                debitGuard,
                creditGuard,
                mutationPort,
                mutationSink,
                persistedDebitIntents,
                persistedCreditIntents,
                pendingProductionCapacity,
                true,
                RecoveryFaultInjector.NONE);
    }
}
