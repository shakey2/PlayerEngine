package com.player2.playerengine.state;

import com.player2.playerengine.chains.DefaultStateChain;
import com.player2.playerengine.tasks.base.TaskRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/** Deterministic policy/service-fence checks that do not require a live Minecraft server. */
public final class CompanionDefaultStateServiceSelfTest {
    private CompanionDefaultStateServiceSelfTest() { }

    public static void runAll() {
        testCanonicalCapturePendingAndDuplicateAuthority();
        testPendingAndApplyReconciliation();
        testLiveCaptureAndInvalidNoWrite();
        testBindingReconciliationAndDuplicate();
        testLiveApplyRetryAndDeletion();
        testWrongThreadAndFullPolicyFences();
    }

    public static void testCanonicalCapturePendingAndDuplicateAuthority() {
        Path root = tempRoot();
        UUID owner = UUID.randomUUID();
        CompanionCharacterId character = CompanionCharacterId.of("service-pending");
        UUID action = UUID.randomUUID();
        CompanionDefaultStateTransitionRequest request = new CompanionDefaultStateTransitionRequest(owner,
                character, CompanionDefaultState.HERO, OptionalLong.empty(), "selftest", action);
        CompanionDefaultStateService service = newService(root);
        try {
            CompanionDefaultStateTransitionResult first = service.transitionExpectingNoBinding(request);
            require(first.outcome() == CompanionDefaultStateTransitionResult.Outcome.SAVED_APPLY_PENDING
                            && first.newRevision() == 1L
                            && first.currentView().executionStatus() == CompanionDefaultExecutionStatus.APPLY_PENDING
                            && first.controlledReasonToken().orElseThrow().equals("HERO_ANCHOR_PENDING"),
                    "offline HERO transition did not persist a pending canonical anchor");
            CompanionDefaultStateTransitionResult duplicate = service.transitionExpectingNoBinding(request);
            require(duplicate.equals(first), "duplicate action did not replay the exact authoritative result");
            CompanionDefaultStateView disk = service.view(owner, character);
            require(disk.executionStatus() == CompanionDefaultExecutionStatus.UNLOADED
                            && disk.heroGuardView().orElseThrow().activity()
                            == HeroGuardView.HeroGuardActivity.PENDING_ANCHOR,
                    "offline pending policy projection was not unloaded/pending");
        } finally {
            service.close();
            deleteTree(root);
        }

        CompanionDefaultStatePolicy pending = CompanionDefaultStatePolicy.hero(7L, HeroGuardTether.pending());
        require(pending.heroGuard().orElseThrow().anchorState() == HeroGuardTether.AnchorState.PENDING,
                "offline HERO authority must begin with a pending anchor");
        Object first = new Object();
        Object duplicate = first;
        Object replacement = new Object();
        require(!CompanionDefaultStateService.differentControllerRemainsBound(null, first),
                "first canonical body was rejected");
        require(!CompanionDefaultStateService.differentControllerRemainsBound(first, duplicate),
                "duplicate canonical body was not idempotent");
        require(CompanionDefaultStateService.differentControllerRemainsBound(first, replacement),
                "a second live body stole canonical authority");
    }

    public static void testPendingAndApplyReconciliation() {
        DefaultStateChain chain = new DefaultStateChain(new TaskRunner(null));
        UUID owner = UUID.randomUUID();
        CompanionDefaultStatePolicy pending = CompanionDefaultStatePolicy.hero(2L, HeroGuardTether.pending());
        chain.bind(owner, pending);
        require(chain.currentPolicy().equals(pending), "chain did not retain the pending policy");

        HeroGuardTether.AnchorPosition anchor = new HeroGuardTether.AnchorPosition(1.5D, 64.0D, -2.5D);
        CompanionDefaultStatePolicy resolved = CompanionDefaultStatePolicy.hero(3L,
                HeroGuardTether.resolved("minecraft:overworld", anchor));
        require(chain.applyPersistedPolicy(resolved) == DefaultStateChain.PolicyApplyResult.APPLIED,
                "resolved pending policy was not applied");
        require(chain.currentPolicy().equals(resolved), "resolved policy was not authoritative");
        require(chain.applyPersistedPolicy(resolved) == DefaultStateChain.PolicyApplyResult.IDEMPOTENT,
                "reapplying an exact policy was not idempotent");
    }

    /** Direct live capture is authoritative; an invalid capture must not create a behavior file. */
    public static void testLiveCaptureAndInvalidNoWrite() {
        Path root = tempRoot();
        UUID owner = UUID.randomUUID();
        CompanionCharacterId liveCharacter = CompanionCharacterId.of("live-capture");
        CompanionCharacterId invalidCharacter = CompanionCharacterId.of("invalid-capture");
        CompanionDefaultStateService service = newService(root);
        try {
            BindingProbe live = new BindingProbe();
            require(service.bindProbeForSelfTest(owner, liveCharacter, live),
                    "production binding seam rejected the first live body");
            CompanionDefaultStateTransitionResult accepted = service.transition(
                    request(owner, liveCharacter, CompanionDefaultState.HERO));
            require(accepted.outcome() == CompanionDefaultStateTransitionResult.Outcome.SAVED_ACTIVE
                            && accepted.currentView().executionStatus() == CompanionDefaultExecutionStatus.ACTIVE_HERO
                            && live.captureCalls == 1 && live.appliedPolicies.get(live.appliedPolicies.size() - 1)
                            .heroGuard().orElseThrow().anchorState() == HeroGuardTether.AnchorState.RESOLVED,
                    "live HERO transition did not capture and apply the canonical anchor");
            require(Files.exists(new CompanionDefaultStateStore(root).behaviorPath(owner, liveCharacter)),
                    "accepted live capture did not persist its behavior policy");

            BindingProbe invalid = new BindingProbe();
            invalid.captureResult = CompanionDefaultStateService.CaptureResult.invalid();
            require(service.bindProbeForSelfTest(owner, invalidCharacter, invalid),
                    "invalid-capture binding was not accepted");
            CompanionDefaultStateStore invalidStore = new CompanionDefaultStateStore(root);
            Path invalidPath = invalidStore.behaviorPath(owner, invalidCharacter);
            byte[] invalidBytesBefore = readBytes(invalidPath);
            long invalidRevisionBefore = invalidStore.load(owner, invalidCharacter).policy().persistenceRevision();
            CompanionDefaultStateTransitionResult rejected = service.transition(
                    request(owner, invalidCharacter, CompanionDefaultState.HERO));
            require(rejected.outcome() == CompanionDefaultStateTransitionResult.Outcome.REJECTED
                            && rejected.controlledReasonToken().orElseThrow().equals("HERO_ANCHOR_INVALID")
                            && invalid.captureCalls == 1
                            && Arrays.equals(invalidBytesBefore, readBytes(invalidPath))
                            && invalidStore.load(owner, invalidCharacter).policy().persistenceRevision()
                            == invalidRevisionBefore,
                    "invalid live capture was not rejected before any persistence write");
        } finally {
            service.close();
            deleteTree(root);
        }
    }

    /** Pending bind/retry, duplicate identity, replacement rejection, and live reconciliation. */
    public static void testBindingReconciliationAndDuplicate() {
        Path root = tempRoot();
        UUID owner = UUID.randomUUID();
        CompanionCharacterId character = CompanionCharacterId.of("bind-reconcile");
        CompanionDefaultStateService service = newService(root);
        try {
            CompanionDefaultStateTransitionResult pending = service.transitionExpectingNoBinding(
                    request(owner, character, CompanionDefaultState.HERO));
            require(pending.currentView().executionStatus() == CompanionDefaultExecutionStatus.APPLY_PENDING,
                    "pending bind fixture did not persist the offline HERO policy");
            BindingProbe first = new BindingProbe();
            first.captureResult = CompanionDefaultStateService.CaptureResult.retry();
            require(service.bindProbeForSelfTest(owner, character, first),
                    "first canonical bind was not accepted");
            require(service.bindProbeForSelfTest(owner, character, first),
                    "duplicate canonical bind was not idempotent");
            BindingProbe replacement = new BindingProbe();
            require(!service.bindProbeForSelfTest(owner, character, replacement),
                    "second live body stole the canonical binding");
            CompanionDefaultStateView retryView = service.view(owner, character);
            require(retryView.executionStatus() == CompanionDefaultExecutionStatus.APPLY_PENDING
                            && retryView.controlledReasonToken().orElseThrow().equals("HERO_PENDING_SAVE_RETRY")
                            && first.captureCalls == 1,
                    "pending-anchor capture retry did not remain visibly pending");
            require(service.transition(request(owner, character, CompanionDefaultState.HERO)).outcome()
                            == CompanionDefaultStateTransitionResult.Outcome.UNCHANGED,
                    "same-state pending-anchor request changed durable policy");
            first.captureResult = CompanionDefaultStateService.CaptureResult.resolved(
                    "minecraft:overworld", new HeroGuardTether.AnchorPosition(4.0D, 70.0D, -2.0D));
            service.reconcileProbeForSelfTest(owner, character, 20L);
            CompanionDefaultStateView resolved = service.view(owner, character);
            require(resolved.executionStatus() == CompanionDefaultExecutionStatus.ACTIVE_HERO
                            && resolved.heroGuardView().orElseThrow().tether().anchorState()
                            == HeroGuardTether.AnchorState.RESOLVED
                            && first.appliedPolicies.get(first.appliedPolicies.size() - 1).heroGuard()
                            .orElseThrow().position().orElseThrow().x() == 4.0D,
                    "pending-anchor reconciliation did not persist and apply the resolved policy");
        } finally {
            service.close();
            deleteTree(root);
        }
    }

    /** A persisted policy survives a transient live-apply exception and later reconciles in full. */
    public static void testLiveApplyRetryAndDeletion() {
        Path root = tempRoot();
        UUID owner = UUID.randomUUID();
        CompanionCharacterId character = CompanionCharacterId.of("apply-retry");
        CompanionDefaultStateService service = newService(root);
        try {
            BindingProbe probe = new BindingProbe();
            require(service.bindProbeForSelfTest(owner, character, probe),
                    "live-apply fixture binding was not accepted");
            probe.throwNextApply = true;
            CompanionDefaultStateTransitionResult pending = service.transition(
                    request(owner, character, CompanionDefaultState.HERO));
            require(pending.outcome() == CompanionDefaultStateTransitionResult.Outcome.SAVED_APPLY_PENDING
                            && pending.currentView().executionStatus() == CompanionDefaultExecutionStatus.APPLY_FAILED
                            && pending.currentView().heroGuardView().orElseThrow().tether().anchorState()
                            == HeroGuardTether.AnchorState.RESOLVED,
                    "live-apply failure did not preserve the fully captured tether in its result");
            CompanionDefaultStatePolicy committed = new CompanionDefaultStateStore(root)
                    .load(owner, character).policy();
            require(committed.desiredState() == CompanionDefaultState.HERO
                            && committed.heroGuard().orElseThrow().anchorState() == HeroGuardTether.AnchorState.RESOLVED,
                    "live-apply failure lost the committed full policy");
            service.reconcileProbeForSelfTest(owner, character, 20L);
            CompanionDefaultStateView recovered = service.view(owner, character);
            require(recovered.executionStatus() == CompanionDefaultExecutionStatus.ACTIVE_HERO
                            && recovered.controlledReasonToken().isEmpty()
                            && probe.applyCalls >= 3,
                    "live-apply retry did not clear the visible fault after full-policy reconciliation");
            Path path = new CompanionDefaultStateStore(root).behaviorPath(owner, character);
            require(service.delete(owner, character) && probe.detached && !Files.exists(path),
                    "canonical deletion did not detach the live binding and remove its policy");
        } finally {
            service.close();
            deleteTree(root);
        }
    }

    public static void testWrongThreadAndFullPolicyFences() {
        DefaultStateChain chain = new DefaultStateChain(new TaskRunner(null));
        chain.bind(UUID.randomUUID(), CompanionDefaultStatePolicy.hero(8L, HeroGuardTether.pending()));
        require(chain.applyPersistedPolicy(CompanionDefaultStatePolicy.hero(7L, HeroGuardTether.pending()))
                        == DefaultStateChain.PolicyApplyResult.IGNORED_STALE,
                "stale policy bypassed the live revision fence");
        require(chain.applyPersistedPolicy(new CompanionDefaultStatePolicy(
                        CompanionDefaultState.HERO, 8L,
                        Optional.of(HeroGuardTether.resolved("minecraft:overworld",
                                new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D)))))
                        == DefaultStateChain.PolicyApplyResult.REJECTED_EQUAL_REVISION_CONFLICT,
                "equal-revision policy conflict bypassed the live identity fence");

        CompanionDefaultStateTransitionRequest request = new CompanionDefaultStateTransitionRequest(
                UUID.randomUUID(), CompanionCharacterId.of("service-fence"), CompanionDefaultState.IDLE,
                OptionalLong.of(Long.MAX_VALUE), "selftest", UUID.randomUUID());
        require(request.expectedRevision().orElseThrow() == Long.MAX_VALUE,
                "full-width expected revision was truncated");

        Path root = tempRoot();
        UUID owner = UUID.randomUUID();
        CompanionCharacterId character = CompanionCharacterId.of("revision-exhausted");
        CompanionDefaultStateStore store = new CompanionDefaultStateStore(root,
                (staged, target) -> Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING));
        CompanionDefaultStatePolicy exhaustedPolicy = CompanionDefaultStatePolicy.hero(Long.MAX_VALUE,
                HeroGuardTether.pending());
        require(store.save(owner, character, exhaustedPolicy).saved(),
                "revision-exhaustion fixture did not persist");
        CompanionDefaultStateService service = newService(root);
        try {
            CompanionDefaultStateTransitionRequest exhaustedRequest = new CompanionDefaultStateTransitionRequest(
                    owner, character, CompanionDefaultState.IDLE, OptionalLong.of(Long.MAX_VALUE), "selftest",
                    UUID.randomUUID());
            CompanionDefaultStateTransitionResult exhausted = service.transitionExpectingNoBinding(exhaustedRequest);
            require(exhausted.outcome() == CompanionDefaultStateTransitionResult.Outcome.REJECTED
                            && exhausted.controlledReasonToken().orElseThrow().equals("REVISION_EXHAUSTED"),
                    "revision exhaustion did not reject the production service transition");
        } finally {
            service.close();
            deleteTree(root);
        }

        Path wrongThreadRoot = tempRoot();
        UUID wrongThreadOwner = UUID.randomUUID();
        CompanionCharacterId wrongThreadCharacter = CompanionCharacterId.of("wrong-thread");
        CompanionDefaultStateService wrongThreadService = newService(wrongThreadRoot);
        try {
            BindingProbe wrongThread = new BindingProbe();
            wrongThread.serverThread = false;
            require(wrongThreadService.bindProbeForSelfTest(wrongThreadOwner, wrongThreadCharacter, wrongThread),
                    "wrong-thread fixture binding was not accepted");
            CompanionDefaultStateStore wrongThreadStore = new CompanionDefaultStateStore(wrongThreadRoot);
            Path wrongThreadPath = wrongThreadStore.behaviorPath(wrongThreadOwner, wrongThreadCharacter);
            byte[] wrongThreadBytesBefore = readBytes(wrongThreadPath);
            long wrongThreadRevisionBefore = wrongThreadStore.load(wrongThreadOwner, wrongThreadCharacter)
                    .policy().persistenceRevision();
            CompanionDefaultStateTransitionResult retry = wrongThreadService.transition(
                    request(wrongThreadOwner, wrongThreadCharacter, CompanionDefaultState.HERO));
            require(retry.isRetryDisposition()
                            && retry.retryDisposition() == CompanionDefaultStateTransitionResult.RetryDisposition.REQUIRED
                            && retry.currentView().executionStatus() == CompanionDefaultExecutionStatus.ACTIVE_IDLE
                            && wrongThread.captureCalls == 0 && wrongThread.worldReadCalls == 0
                            && wrongThread.applyCalls == 1
                             && Arrays.equals(wrongThreadBytesBefore, readBytes(wrongThreadPath))
                            && wrongThreadStore.load(wrongThreadOwner, wrongThreadCharacter).policy()
                            .persistenceRevision() == wrongThreadRevisionBefore,
                    "wrong-thread transition read world/store state or attempted a live apply before queueing");
        } finally {
            wrongThreadService.close();
            deleteTree(wrongThreadRoot);
        }
    }

    private static CompanionDefaultStateTransitionRequest request(UUID owner, CompanionCharacterId character,
                                                                   CompanionDefaultState desiredState) {
        return new CompanionDefaultStateTransitionRequest(owner, character, desiredState,
                OptionalLong.empty(), "selftest", UUID.randomUUID());
    }

    private static CompanionDefaultStateService newService(Path root) {
        return new CompanionDefaultStateService(root,
                (staged, target) -> Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING),
                ignored -> CompanionDefaultStateService.CaptureResult.resolved("minecraft:overworld",
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D)),
                ignored -> true);
    }

    private static Path tempRoot() {
        try {
            return Files.createTempDirectory("playerengine-default-state-selftest");
        } catch (IOException failure) {
            throw new AssertionError("could not create self-test temp root", failure);
        }
    }

    private static byte[] readBytes(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException failure) {
            throw new AssertionError("could not read self-test bytes", failure);
        }
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    throw new AssertionError("could not clean self-test temp root", failure);
                }
            });
        } catch (IOException failure) {
            throw new AssertionError("could not enumerate self-test temp root", failure);
        }
    }

    private static final class BindingProbe implements CompanionDefaultStateService.BindingProbe {
        private final Object identity = new Object();
        private boolean serverThread = true;
        private long tick;
        private CompanionDefaultStateService.CaptureResult captureResult =
                CompanionDefaultStateService.CaptureResult.resolved("minecraft:overworld",
                        new HeroGuardTether.AnchorPosition(0.0D, 64.0D, 0.0D));
        private final ArrayDeque<CompanionDefaultStateService.CaptureResult> captureSequence = new ArrayDeque<>();
        private CompanionDefaultStatePolicy policy = CompanionDefaultStatePolicy.empty(
                CompanionDefaultState.IDLE, 0L);
        private CompanionDefaultStateView view = CompanionDefaultStateStore.viewForPolicy(this.policy);
        private final List<CompanionDefaultStatePolicy> appliedPolicies = new ArrayList<>();
        private final List<DefaultStateRuntimeEvent> events = new ArrayList<>();
        private int captureCalls;
        private int worldReadCalls;
        private int applyCalls;
        private boolean throwNextApply;
        private boolean detached;

        @Override public Object identity() { return this.identity; }
        @Override public boolean serverThread() { return this.serverThread; }
        @Override public long currentTick() { return this.tick; }

        @Override
        public CompanionDefaultStateService.CaptureResult capture() {
            this.captureCalls++;
            this.worldReadCalls++;
            return this.captureSequence.isEmpty() ? this.captureResult : this.captureSequence.removeFirst();
        }

        @Override public CompanionDefaultStateView currentView() { return this.view; }
        @Override public CompanionDefaultStatePolicy currentPolicy() { return this.policy; }

        @Override
        public DefaultStateChain.PolicyApplyResult apply(CompanionDefaultStatePolicy nextPolicy) {
            this.applyCalls++;
            this.appliedPolicies.add(nextPolicy);
            if (this.throwNextApply) {
                this.throwNextApply = false;
                throw new IllegalStateException("self-test apply failure");
            }
            if (nextPolicy.persistenceRevision() < this.policy.persistenceRevision()) {
                return DefaultStateChain.PolicyApplyResult.IGNORED_STALE;
            }
            if (nextPolicy.equals(this.policy)) {
                return DefaultStateChain.PolicyApplyResult.IDEMPOTENT;
            }
            if (nextPolicy.persistenceRevision() == this.policy.persistenceRevision()) {
                return DefaultStateChain.PolicyApplyResult.REJECTED_EQUAL_REVISION_CONFLICT;
            }
            this.policy = nextPolicy;
            this.view = activeView(nextPolicy);
            return DefaultStateChain.PolicyApplyResult.APPLIED;
        }

        @Override public void detach() { this.detached = true; }
        @Override public void report(DefaultStateRuntimeEvent event) { this.events.add(event); }

        private static CompanionDefaultStateView activeView(CompanionDefaultStatePolicy policy) {
            if (policy.desiredState() != CompanionDefaultState.HERO) {
                return new CompanionDefaultStateView(policy.desiredState(),
                        CompanionDefaultExecutionStatus.ACTIVE_IDLE, policy.persistenceRevision(),
                        Optional.empty(), Optional.empty());
            }
            HeroGuardTether tether = policy.heroGuard().orElseThrow();
            HeroGuardView.HeroGuardActivity activity = tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                    ? HeroGuardView.HeroGuardActivity.PENDING_ANCHOR
                    : HeroGuardView.HeroGuardActivity.WATCHING;
            Optional<String> reason = tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                    ? Optional.of("HERO_ANCHOR_PENDING") : Optional.empty();
            return new CompanionDefaultStateView(CompanionDefaultState.HERO,
                    tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                            ? CompanionDefaultExecutionStatus.APPLY_PENDING
                            : CompanionDefaultExecutionStatus.ACTIVE_HERO,
                    policy.persistenceRevision(), reason,
                    Optional.of(new HeroGuardView(tether, activity, reason)));
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
