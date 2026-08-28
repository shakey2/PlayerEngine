package com.player2.playerengine;

import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitRequest;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingCommitResult;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingSnapshot;
import com.player2.playerengine.automaton.api.enchanting.CompanionEnchantingStatePort;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.state.CompanionDefaultStateAuthorization;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.CompanionDefaultStateTransitionResult;
import com.player2.playerengine.state.CompanionDefaultStateView;
import com.player2.playerengine.state.DefaultStateRuntimeEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Focused contracts for controller publication and repairable canonical binding authorization. */
public final class PlayerEngineControllerSelfTest {
    private static final UUID ENTITY_UUID =
            UUID.fromString("00000000-0000-0000-0000-000000000321");

    private PlayerEngineControllerSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("PlayerEngineControllerSelfTest: all checks passed");
    }

    public static void runAll() {
        acceptedAuthorizationRetriesOnlyWhenBindingIsAbsent();
        globalPublicationCommitsBothRegistriesOrRollsBack();
        replacementPublicationReturnsPriorAuthorityOnFailure();
        registryDisposalClosesOnlyOwnedAuthority();
        matchingDisposalFiltersLifecycleScope();
        schedulingGuardRejectsStoppedAndQueuesOnlyOffThread();
        failedRetryMapsToOneBoundedControllerEvent();
        recoveryHotPathNeverReadsSnapshot();
    }

    private static void acceptedAuthorizationRetriesOnlyWhenBindingIsAbsent() {
        require(PlayerEngineController.shouldRetryDefaultStateBinding(
                        CompanionDefaultStateAuthorization.Decision.ALREADY_AUTHORIZED, false),
                "an accepted repeat authorization must retry an absent binding");
        require(PlayerEngineController.shouldRetryDefaultStateBinding(
                        CompanionDefaultStateAuthorization.Decision.FIRST_AUTHORIZED, false),
                "first authorization must initialize an absent binding");
        require(!PlayerEngineController.shouldRetryDefaultStateBinding(
                        CompanionDefaultStateAuthorization.Decision.ALREADY_AUTHORIZED, true),
                "an already-canonical binding must not be initialized twice");
        require(!PlayerEngineController.shouldRetryDefaultStateBinding(
                        CompanionDefaultStateAuthorization.Decision.REJECTED_CONFLICTING_IDENTITY, false),
                "a conflicting identity must not trigger a binding attempt");
    }

    private static void globalPublicationCommitsBothRegistriesOrRollsBack() {
        Map<UUID, Player2APIService> apiRegistry = new HashMap<>();
        Map<UUID, PlayerEngineController> controllerRegistry = new HashMap<>();
        PlayerEngineController.publishGlobalRegistries(
                ENTITY_UUID, null, null, apiRegistry, controllerRegistry);
        require(apiRegistry.containsKey(ENTITY_UUID) && controllerRegistry.containsKey(ENTITY_UUID),
                "a successful publication must commit both registries");

        apiRegistry.clear();
        ThrowingControllerRegistry failingControllers = new ThrowingControllerRegistry();
        boolean failed = false;
        try {
            PlayerEngineController.publishGlobalRegistries(
                    ENTITY_UUID, null, null, apiRegistry, failingControllers);
        } catch (IllegalStateException expected) {
            failed = true;
        }
        require(failed, "a registry failure must propagate");
        require(apiRegistry.isEmpty() && failingControllers.isEmpty(),
                "a failed publication must remove both registry entries");
    }

    private static void replacementPublicationReturnsPriorAuthorityOnFailure() {
        Object priorApi = new Object();
        Object nextApi = new Object();
        Object priorController = new Object();
        Object nextController = new Object();
        Map<UUID, Object> apiRegistry = new HashMap<>();
        ThrowAfterWriteControllerRegistry<Object> failingControllers =
                new ThrowAfterWriteControllerRegistry<>();
        apiRegistry.put(ENTITY_UUID, priorApi);
        failingControllers.put(ENTITY_UUID, priorController);
        failingControllers.arm();
        AtomicInteger priorCloses = new AtomicInteger();
        AtomicInteger nextCloses = new AtomicInteger();
        boolean failed = false;
        try {
            PlayerEngineController.publishRegistryPair(
                    ENTITY_UUID, nextApi, nextController, apiRegistry, failingControllers,
                    controller -> {
                        if (controller == priorController) priorCloses.incrementAndGet();
                        if (controller == nextController) nextCloses.incrementAndGet();
                    });
        } catch (IllegalStateException expected) {
            failed = true;
        }
        require(failed
                        && apiRegistry.get(ENTITY_UUID) == priorApi
                        && failingControllers.get(ENTITY_UUID) == priorController,
                "a post-write replacement failure must restore both prior authority maps");
        require(priorCloses.get() == 0 && nextCloses.get() == 1,
                "rollback closes only the unpublished replacement scanner");

        Map<UUID, Object> successfulApis = new HashMap<>();
        Map<UUID, Object> successfulControllers = new HashMap<>();
        successfulApis.put(ENTITY_UUID, priorApi);
        successfulControllers.put(ENTITY_UUID, priorController);
        PlayerEngineController.publishRegistryPair(
                ENTITY_UUID, nextApi, nextController, successfulApis, successfulControllers,
                controller -> {
                    if (controller == priorController) priorCloses.incrementAndGet();
                    if (controller == nextController) nextCloses.incrementAndGet();
                });
        PlayerEngineController.publishRegistryPair(
                ENTITY_UUID, nextApi, nextController, successfulApis, successfulControllers,
                controller -> {
                    if (controller == priorController) priorCloses.incrementAndGet();
                    if (controller == nextController) nextCloses.incrementAndGet();
                });
        require(priorCloses.get() == 1 && nextCloses.get() == 1,
                "successful displacement closes the prior scanner once and republishing is idempotent");
    }

    private static void schedulingGuardRejectsStoppedAndQueuesOnlyOffThread() {
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicBoolean sameThread = new AtomicBoolean(false);
        PlayerEngineController.DefaultStateSchedulingGuard guard =
                new PlayerEngineController.DefaultStateSchedulingGuard(
                        stopped::get, sameThread::get);
        require(guard.mayQueue(), "an active off-thread server should permit exactly one queue attempt");
        sameThread.set(true);
        require(!guard.mayQueue(), "a server-thread request must execute directly");
        sameThread.set(false);
        stopped.set(true);
        require(guard.stopped() && !guard.mayQueue(), "a stopped server must reject before scheduling");
    }

    private static void registryDisposalClosesOnlyOwnedAuthority() {
        Object expectedApi = new Object();
        Object replacementApi = new Object();
        Object expectedController = new Object();
        Object replacementController = new Object();
        Map<UUID, Object> apis = new HashMap<>();
        Map<UUID, Object> controllers = new HashMap<>();
        apis.put(ENTITY_UUID, replacementApi);
        controllers.put(ENTITY_UUID, replacementController);
        AtomicInteger closes = new AtomicInteger();
        AtomicInteger clears = new AtomicInteger();
        require(!PlayerEngineController.disposeExpectedRegistryAuthority(
                        ENTITY_UUID, expectedController, expectedApi, apis, controllers,
                        ignored -> closes.incrementAndGet(), clears::incrementAndGet),
                "stale disposal authority must not remove a same-UUID replacement");
        require(closes.get() == 1 && clears.get() == 0
                        && controllers.get(ENTITY_UUID) == replacementController
                        && apis.get(ENTITY_UUID) == replacementApi,
                "stale disposal closes only its own scanner and preserves replacement registries");
        require(PlayerEngineController.disposeExpectedRegistryAuthority(
                        ENTITY_UUID, replacementController, replacementApi, apis, controllers,
                        ignored -> closes.incrementAndGet(), clears::incrementAndGet),
                "current unregister authority removes its paired registry entries");
        require(closes.get() == 2 && clears.get() == 1
                        && controllers.isEmpty() && apis.isEmpty(),
                "current unregister closes and clears owned state exactly once");
    }

    private static void matchingDisposalFiltersLifecycleScope() {
        UUID firstId = UUID.fromString("00000000-0000-0000-0000-000000000401");
        UUID secondId = UUID.fromString("00000000-0000-0000-0000-000000000402");
        Map<UUID, String> apis = new HashMap<>();
        Map<UUID, String> controllers = new HashMap<>();
        apis.put(firstId, "api-a");
        apis.put(secondId, "api-b");
        controllers.put(firstId, "server-a");
        controllers.put(secondId, "server-b");
        AtomicInteger closes = new AtomicInteger();
        AtomicInteger clears = new AtomicInteger();
        int removed = PlayerEngineController.disposeMatchingRegistryAuthorities(
                "a", apis, controllers,
                (controller, scope) -> controller.endsWith(scope),
                controller -> "api-" + controller.substring(controller.length() - 1),
                ignored -> closes.incrementAndGet(), ignored -> clears.incrementAndGet());
        require(removed == 1 && closes.get() == 1 && clears.get() == 1
                        && !controllers.containsKey(firstId) && controllers.containsKey(secondId)
                        && !apis.containsKey(firstId) && apis.containsKey(secondId),
                "shutdown disposal closes only controllers belonging to the stopping server");
    }

    private static void failedRetryMapsToOneBoundedControllerEvent() {
        CompanionDefaultStateView view = CompanionDefaultStateView.unloaded(
                CompanionDefaultState.HERO, 4L);
        CompanionDefaultStateTransitionResult applied = new CompanionDefaultStateTransitionResult(
                CompanionDefaultStateTransitionResult.Outcome.SAVED_ACTIVE, UUID.randomUUID(), 4L, 5L,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.ACTIVE_HERO,
                java.util.Optional.empty(), view);
        require(PlayerEngineController.eventForTransition(applied, true)
                        == DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_APPLIED,
                "a queued server-thread transition did not map to its single bounded applied event");
        CompanionDefaultStateTransitionResult failed = new CompanionDefaultStateTransitionResult(
                CompanionDefaultStateTransitionResult.Outcome.REJECTED, UUID.randomUUID(), 4L, 4L,
                CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.APPLY_FAILED,
                java.util.Optional.of("WRONG_THREAD_RETRY_FAILED"), view);
        require(PlayerEngineController.eventForTransition(failed, true)
                        == DefaultStateRuntimeEvent.DEFAULT_STATE_RETRY_FAILED,
                "terminal queued retry failure did not map to the single bounded failure event");
    }

    private static void recoveryHotPathNeverReadsSnapshot() {
        AtomicInteger hotReads = new AtomicInteger();
        AtomicInteger snapshots = new AtomicInteger();
        CompanionEnchantingStatePort port = new CompanionEnchantingStatePort() {
            @Override
            public boolean recoveryQuarantined() {
                hotReads.incrementAndGet();
                return false;
            }

            @Override
            public CompanionEnchantingSnapshot snapshot() {
                snapshots.incrementAndGet();
                return CompanionEnchantingSnapshot.unavailable();
            }

            @Override
            public CompanionEnchantingCommitResult commit(CompanionEnchantingCommitRequest request) {
                throw new AssertionError("hot-path quarantine reads must not commit");
            }
        };
        for (int i = 0; i < 3_000; i++) {
            require(!PlayerEngineController.recoveryQuarantined(port),
                    "trusted clean recovery state should remain admitted");
        }
        require(hotReads.get() == 3_000 && snapshots.get() == 0,
                "controller hot reads must use only the in-memory quarantine signal");
        require(PlayerEngineController.recoveryQuarantined(null),
                "missing recovery authority must fail closed");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ThrowingControllerRegistry
            extends HashMap<UUID, PlayerEngineController> {
        @Override
        public PlayerEngineController put(UUID key, PlayerEngineController value) {
            throw new IllegalStateException("test publication failure");
        }
    }

    private static final class ThrowAfterWriteControllerRegistry<T>
            extends HashMap<UUID, T> {
        private boolean fail;

        private void arm() {
            this.fail = true;
        }

        @Override
        public T put(UUID key, T value) {
            T previous = super.put(key, value);
            if (this.fail) {
                this.fail = false;
                throw new IllegalStateException("test post-write publication failure");
            }
            return previous;
        }
    }
}
