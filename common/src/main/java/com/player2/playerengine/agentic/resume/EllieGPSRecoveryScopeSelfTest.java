package com.player2.playerengine.agentic.resume;

import com.player2.playerengine.state.CompanionCharacterId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Small pure checks for the durable EllieGPS scope-token contract. */
public final class EllieGPSRecoveryScopeSelfTest {
    private EllieGPSRecoveryScopeSelfTest() {
    }

    public static void runAll() throws Exception {
        require(RecoverySchema.TICKET_SCHEMA_VERSION == 3,
                "ticket schema did not advance to v3");
        ChainTicket base = ChainTicketStoreSelfTest.fixture(
                ChainTicketState.PLAN_ACCEPTING, UUID.randomUUID(), UUID.randomUUID(), 0L, false);
        ChainTicketCodec codec = new ChainTicketCodec();
        require(codec.roundTripValidate(base).equals(base),
                "current-schema null scope ticket did not round-trip");

        ChainTicket legacy = new ChainTicket(new ChainTicket.IdentityGroup(
                RecoverySchema.LEGACY_TICKET_SCHEMA_VERSION,
                base.identity().operationId(), base.identity().executionId(),
                base.identity().completionReceiptId(), base.identity().semanticPlanHash(),
                base.identity().botUuid(), base.identity().ownerUuid(), base.identity().worldId(),
                base.identity().dimensionId(), base.identity().interruptionOriginToken(),
                base.identity().interruptionAuthorityToken()), base.budget(), base.plan(),
                base.checkpoint(), base.claims(), base.recovery(), base.ownership(), base.completion());
        ChainTicket normalizedLegacy = codec.decode(codec.encode(legacy));
        require(normalizedLegacy.identity().schemaVersion() == RecoverySchema.TICKET_SCHEMA_VERSION
                        && normalizedLegacy.ellieGpsScopeToken() != null
                        && normalizedLegacy.ellieGpsScopeToken().isGlobal(),
                "v1 ticket did not normalize to an explicit global scope");

        ChainTicket.EllieGPSScopeToken global = ChainTicket.EllieGPSScopeToken.global();
        require(global.isGlobal() && global.ownerUuid() == null && global.characterId() == null,
                "global token carries scoped identity");
        require(global.toStorageScope().isGlobal(), "global token did not resolve global scope");

        UUID owner = UUID.randomUUID();
        CompanionCharacterId character = CompanionCharacterId.of("ellie-recovery");
        ChainTicket.EllieGPSScopeToken scoped =
                ChainTicket.EllieGPSScopeToken.scoped(owner, character);
        require(scoped.isScoped() && owner.equals(scoped.ownerUuid())
                        && character.value().equals(scoped.characterId()),
                "scoped token lost validated identity");
        require(scoped.toStorageScope().equals(
                        com.player2.playerengine.agentic.elliegps.EllieGPSStorageScope.scoped(
                                owner, character)),
                "scoped token did not resolve its storage scope");
        require(codec.roundTripValidate(base.bindEllieGpsScope(global)).equals(
                        base.bindEllieGpsScope(global)),
                "current-schema global scope ticket did not round-trip");
        ChainTicket.EllieGPSScopeToken scopedForTicket = ChainTicket.EllieGPSScopeToken.scoped(
                base.identity().ownerUuid(), character);
        ChainTicket boundScoped = base.bindEllieGpsScope(scopedForTicket);
        require(codec.roundTripValidate(boundScoped).equals(boundScoped),
                "current-schema scoped scope ticket did not round-trip");
        expectFailure(() -> boundScoped.bindEllieGpsScope(global));
        expectFailure(() -> base.bindEllieGpsScope(
                ChainTicket.EllieGPSScopeToken.scoped(UUID.randomUUID(), character)));
        expectFailure(() -> new ChainTicket.EllieGPSScopeToken(
                1, "global", owner, null));
        expectFailure(() -> new ChainTicket.EllieGPSScopeToken(
                1, "scoped", owner, "bad/character"));
        require(ChainTicketState.RESUME_READY.canTransitionTo(ChainTicketState.WAITING_CONTEXT)
                        && ChainTicketState.RECOVERY_PLANNED.canTransitionTo(
                                ChainTicketState.WAITING_CONTEXT),
                "EllieGPS resume unavailability cannot re-enter the existing retry/deadline path");
        storeOrderingAndResume();
    }

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("EllieGPSRecoveryScopeSelfTest: all checks passed");
    }

    private static void expectFailure(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError("invalid scope token was accepted");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void storeOrderingAndResume() throws Exception {
        Path root = Files.createTempDirectory("elliegps-recovery-scope");
        UUID operationId = UUID.randomUUID();
        ChainTicket base = ChainTicketStoreSelfTest.fixture(
                ChainTicketState.PLAN_ACCEPTING, operationId, UUID.randomUUID(), 0L, false);
        ChainTicket.RecoveryGroup stagedRecovery = new ChainTicket.RecoveryGroup(
                base.recovery().overlay(), base.recovery().retryBudget(),
                base.recovery().nextEligibleTick() + 37L, "recovery_action_running");
        ChainTicket staged = new ChainTicket(
                base.identity(), base.budget(), base.plan(), base.checkpoint(), base.claims(),
                stagedRecovery, base.ownership(), base.completion());
        ChainTicketStore store = new ChainTicketStore(root, Runnable::run,
                RecoveryFaultInjector.NONE, System::currentTimeMillis, "fixture", ticket -> null);
        try {
            TicketMutationResult created = store.createAsync(base, new OperationMutationGate(operationId))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(created.committed() && created.publishedTicket().ellieGpsScopeToken() == null,
                    "unrelated prepared ticket must remain unbound");

            AtomicBoolean effectRan = new AtomicBoolean();
            ChainTicket bound = store.persistEllieGpsScopeBeforeEffectAsync(
                            created.publishedTicket(), staged,
                            ChainTicket.EllieGPSScopeToken.global(),
                            new OperationMutationGate(operationId), ticket -> {
                                effectRan.set(true);
                                require(store.get(operationId).orElseThrow()
                                                .ellieGpsScopeToken() != null,
                                        "effect ran before durable scope publication");
                                return java.util.concurrent.CompletableFuture.completedFuture(ticket);
                            })
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(effectRan.get() && bound.ellieGpsScopeToken().isGlobal(),
                    "first dependent effect did not receive durable global scope");
            require(stagedRecovery.equals(bound.recovery())
                            && stagedRecovery.equals(
                                    store.get(operationId).orElseThrow().recovery()),
                    "scope binding discarded the staged recovery revision");

            TicketMutationResult rebound = store.bindEllieGpsScopeAsync(bound,
                            ChainTicket.EllieGPSScopeToken.global(),
                            new OperationMutationGate(operationId))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(!rebound.committed()
                            && "elliegps_scope_already_bound".equals(rebound.reasonToken()),
                    "same-value EllieGPS scope rebind was accepted");
        } finally {
            store.close();
        }
        ChainTicketStore reopened = new ChainTicketStore(root, Runnable::run,
                RecoveryFaultInjector.NONE, System::currentTimeMillis, "fixture", ticket -> null);
        try {
            ChainTicketStore.StartupReport report = reopened.loadAtStartupAsync()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(report.success(), "persisted EllieGPS ticket failed startup recovery");
            require(reopened.get(operationId).orElseThrow().ellieGpsScopeToken().isGlobal(),
                    "recovered ticket lost its frozen EllieGPS scope");
            require(stagedRecovery.equals(reopened.get(operationId).orElseThrow().recovery()),
                    "recovered ticket lost its staged recovery revision");
        } finally {
            reopened.close();
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); }
                    catch (java.io.IOException failure) { throw new RuntimeException(failure); }
                });
            }
        }
    }
}
