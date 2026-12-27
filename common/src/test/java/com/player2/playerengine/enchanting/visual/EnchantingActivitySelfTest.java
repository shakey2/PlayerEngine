package com.player2.playerengine.enchanting.visual;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;

/** Deterministic observer lease, packet, and once-only presentation checks. */
public final class EnchantingActivitySelfTest {
    private static final ResourceLocation OVERWORLD =
            ResourceLocation.fromNamespaceAndPath("minecraft", "overworld");
    private static final ResourceLocation NETHER =
            ResourceLocation.fromNamespaceAndPath("minecraft", "the_nether");
    private static final BlockPos TABLE = new BlockPos(10, 64, 10);

    private EnchantingActivitySelfTest() {
    }

    public static void main(String[] args) {
        packetRoundTripAndBounds();
        trackingDiffsAndExpiry();
        exactTrackingProviderExcludesNearbyNonTrackers();
        exactEntityReplacementAndDegradation();
        previewDegradationSurvivesCleanApplyReplacement();
        stableSessionNonceAndLookupFailure();
        activeLeaseTtlAndClientCleanup();
        precedenceAndOnceOnlyHooks();
    }

    private static void packetRoundTripAndBounds() {
        EnchantingActivityPacket original = new EnchantingActivityPacket(
                EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 11L, 999);
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        original.write(buffer);
        EnchantingActivityPacket decoded = EnchantingActivityPacket.read(buffer);
        assert decoded.equals(new EnchantingActivityPacket(
                EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 11L, 40));
        EnchantingActivityPacket stop = new EnchantingActivityPacket(
                EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 11L, 30);
        assert stop.ttlTicks() == 30;
    }

    private static void trackingDiffsAndExpiry() {
        Set<String> tracking = new LinkedHashSet<>(List.of("alice", "bob"));
        List<Sent<String>> sent = new ArrayList<>();
        EnchantingActivityLeaseManager<String> manager = new EnchantingActivityLeaseManager<>(
                lease -> new ArrayList<>(tracking),
                (recipient, packet) -> sent.add(new Sent<>(recipient, packet)));
        manager.start(OVERWORLD, TABLE, 7, 0, 31);
        assert actions(sent, EnchantingActivityPacket.Action.START, "alice", "bob");
        sent.clear();
        manager.tick(10);
        assert actions(sent, EnchantingActivityPacket.Action.HEARTBEAT, "alice", "bob");
        tracking.add("late");
        tracking.remove("bob");
        sent.clear();
        manager.tick(20);
        assert sent.size() == 2;
        assert sent.get(0).recipient().equals("alice")
                && sent.get(0).packet().action() == EnchantingActivityPacket.Action.HEARTBEAT;
        assert sent.get(1).recipient().equals("late")
                && sent.get(1).packet().action() == EnchantingActivityPacket.Action.START;
        sent.clear();
        manager.tick(31);
        assert actions(sent, EnchantingActivityPacket.Action.STOP, "alice", "late");
        assert manager.activeLeases().isEmpty();
    }

    private static void activeLeaseTtlAndClientCleanup() {
        FakeView view = new FakeView(OVERWORLD, TABLE);
        EnchantingActivityClientState state = new EnchantingActivityClientState();
        assert !state.apply(packet(EnchantingActivityPacket.Action.HEARTBEAT, OVERWORLD, TABLE, 7, 8, 1), 0, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 10, 1), 0, view);
        assert !state.apply(packet(EnchantingActivityPacket.Action.HEARTBEAT, OVERWORLD, TABLE, 7, 9, 1), 1, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 20, 2), 2, view);
        assert !state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 10, 1), 3, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.HEARTBEAT, OVERWORLD, TABLE, 7, 20, 3), 3, view);
        assert !state.apply(packet(EnchantingActivityPacket.Action.START, NETHER, TABLE, 7, 30, 1), 4, view);
        view.validTables.clear();
        assert state.cleanup(5, view) == 1;

        view.validTables.add(TABLE);
        view.liveEntities.clear();
        assert !state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 30, 1), 6, view);
        view.liveEntities.add(7);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 31, 1), 6, view);
        assert state.expire(7) == 1;
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 32, 1), 8, view);
        state.clearEntity(7);
        assert state.leaseAt(TABLE, 8).isEmpty();

        // STOP cannot create state. A later START is the complete active lease.
        assert !state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 35, 1), 8, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 35, 1), 8, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 35, 1), 8, view);

        // Once STOP removes the active entry, any valid task-local START may
        // establish the next lease; only the active tuple accepts heartbeat/STOP.
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 40, 2), 9, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 40, 1), 10, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 39, 2), 11, view);
        assert !state.apply(packet(EnchantingActivityPacket.Action.HEARTBEAT, OVERWORLD, TABLE, 7, 40, 1), 12, view);
        assert !state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 40, 1), 12, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 7, 39, 1), 12, view);
        view.liveEntities.add(8);
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 8, 35, 1), 13, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 8, 35, 1), 13, view);
        view.liveEntities.add(9);
        assert !state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 9, 50, 1), 14, view)
                : "STOP-before-START must remain a no-op";
        assert state.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 9, 50, 1), 14, view);
        assert state.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 9, 50, 1), 14, view);

        EnchantingActivityClientState replacement = new EnchantingActivityClientState();
        assert replacement.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 10, 1), 15, view);
        assert !replacement.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 8, 20, 1), 15, view);
        assert replacement.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 7, 15, 1), 15, view);
        assert !replacement.apply(packet(EnchantingActivityPacket.Action.HEARTBEAT, OVERWORLD, TABLE, 7, 10, 1), 15, view);
        assert replacement.apply(packet(EnchantingActivityPacket.Action.START, OVERWORLD, TABLE, 8, 21, 1), 15, view);
        assert replacement.apply(packet(EnchantingActivityPacket.Action.STOP, OVERWORLD, TABLE, 8, 21, 1), 15, view);
        state.clear();
    }

    private static void exactEntityReplacementAndDegradation() {
        List<Sent<String>> sent = new ArrayList<>();
        EnchantingActivityLeaseManager<String> manager = new EnchantingActivityLeaseManager<>(
                lease -> List.of("observer"),
                (recipient, packet) -> sent.add(new Sent<>(recipient, packet)));
        manager.start(OVERWORLD, TABLE, 7, 0, 100);
        sent.clear();
        manager.start(OVERWORLD, TABLE, 8, 1, 101);
        assert manager.active(OVERWORLD, TABLE, 7).isEmpty();
        assert manager.active(OVERWORLD, TABLE, 8).isPresent();
        assert !manager.stop(OVERWORLD, TABLE, 7, 2)
                : "a stale body must not stop a replacement lease";
        assert manager.active(OVERWORLD, TABLE, 8).isPresent();
        assert manager.stop(OVERWORLD, TABLE, 8, 2);

        AtomicInteger degradations = new AtomicInteger();
        EnchantingActivityLeaseManager<String> degraded = new EnchantingActivityLeaseManager<>(
                lease -> List.of("observer"),
                (recipient, packet) -> { throw new IllegalStateException("presentation fixture"); },
                ignored -> degradations.incrementAndGet());
        degraded.start(OVERWORLD, TABLE, 9, 0, 100);
        assert degraded.hasPresentationDegradation(OVERWORLD, TABLE);
        assert degradations.get() > 0;
    }

    private static void previewDegradationSurvivesCleanApplyReplacement() {
        AtomicBoolean failPackets = new AtomicBoolean(true);
        EnchantingActivityLeaseManager<String> manager = new EnchantingActivityLeaseManager<>(
                lease -> List.of("observer"),
                (recipient, packet) -> {
                    if (failPackets.get()) throw new IllegalStateException("preview packet fixture");
                });
        manager.start(OVERWORLD, TABLE, 16, 0, 100);
        manager.stop(OVERWORLD, TABLE, 16, 1);
        boolean frozenPreviewDegradation = manager.consumePresentationDegradation(OVERWORLD, TABLE);
        assert frozenPreviewDegradation;
        assert !manager.hasPresentationDegradation(OVERWORLD, TABLE)
                : "preview freeze must consume the table bit exactly once";

        failPackets.set(false);
        manager.start(OVERWORLD, TABLE, 16, 2, 100);
        manager.stop(OVERWORLD, TABLE, 16, 3);
        boolean applyDegradation = manager.consumePresentationDegradation(OVERWORLD, TABLE);
        assert !applyDegradation : "clean apply should not manufacture a second degradation";
        assert !manager.hasPresentationDegradation(OVERWORLD, TABLE)
                : "commit consumes the task-local table degradation bit";
    }

    private static void stableSessionNonceAndLookupFailure() {
        List<Sent<String>> sent = new ArrayList<>();
        EnchantingActivityLeaseManager<String> stable = new EnchantingActivityLeaseManager<>(
                lease -> List.of("observer"),
                (recipient, packet) -> sent.add(new Sent<>(recipient, packet)));
        EnchantingActivityLease lease = stable.start(OVERWORLD, TABLE, 13, 0, 120);
        long nonce = lease.nonce();
        sent.clear();
        stable.tick(40);
        assert !sent.isEmpty();
        assert sent.stream().allMatch(entry -> entry.packet().action()
                == EnchantingActivityPacket.Action.HEARTBEAT);
        assert sent.stream().allMatch(entry -> entry.packet().nonce() == nonce)
                : "heartbeats beyond one client TTL must retain the session nonce";
        assert stable.stop(OVERWORLD, TABLE, 13, 41);
        EnchantingActivityLease resumed = stable.start(OVERWORLD, TABLE, 13, 42, 120);
        assert resumed.nonce() != nonce
                && Long.compareUnsigned(resumed.nonce(), nonce) > 0
                : "a separate task-local lease must allocate a fresh physical nonce";
        assert stable.active(OVERWORLD, TABLE, 13).orElseThrow().nonce() == resumed.nonce();

        EnchantingActivityLeaseManager<String> lookupFailure = new EnchantingActivityLeaseManager<>(
                leaseValue -> { throw new IllegalStateException("tracker lookup fixture"); },
                (recipient, packet) -> { });
        lookupFailure.start(OVERWORLD, TABLE, 14, 0, 120);
        assert lookupFailure.hasPresentationDegradation(OVERWORLD, TABLE)
                : "tracker lookup exceptions must degrade the exact lease";

        EnchantingActivityLeaseManager<String> stopFailure = new EnchantingActivityLeaseManager<>(
                leaseValue -> List.of("observer"),
                (recipient, packet) -> {
                    if (packet.action() == EnchantingActivityPacket.Action.STOP) {
                        throw new IllegalStateException("STOP fixture");
                    }
                });
        stopFailure.start(OVERWORLD, TABLE, 15, 0, 120);
        assert !stopFailure.stop(OVERWORLD, TABLE, 15, 1)
                : "terminal STOP delivery failure must be observable";
        assert stopFailure.hasPresentationDegradation(OVERWORLD, TABLE);
    }

    private static void exactTrackingProviderExcludesNearbyNonTrackers() {
        List<Sent<String>> sent = new ArrayList<>();
        EnchantingActivityLeaseManager<String> manager = new EnchantingActivityLeaseManager<>(
                lease -> List.of("tracked"),
                (recipient, packet) -> sent.add(new Sent<>(recipient, packet)));
        manager.start(OVERWORLD, TABLE, 12, 0, 30);
        assert sent.size() == 1;
        assert "tracked".equals(sent.get(0).recipient());
        assert sent.stream().noneMatch(entry -> "nearby-same-chunk".equals(entry.recipient()));
    }

    private static void precedenceAndOnceOnlyHooks() {
        assert EnchantingBookAnimationBridge.shouldAnimateLease(false, true);
        assert !EnchantingBookAnimationBridge.shouldAnimateLease(true, true);
        assert !EnchantingBookAnimationBridge.shouldAnimateLease(false, false);

        AtomicBoolean swingGuard = new AtomicBoolean();
        int[] swings = {0};
        assert EnchantingBookAnimationBridge.swingPreviewOnce(swingGuard, () -> swings[0]++)
                == EnchantingBookAnimationBridge.PresentationInvocationResult.PERFORMED;
        assert EnchantingBookAnimationBridge.swingPreviewOnce(swingGuard, () -> swings[0]++)
                == EnchantingBookAnimationBridge.PresentationInvocationResult.ALREADY_PERFORMED;
        assert swings[0] == 1;

        AtomicBoolean soundGuard = new AtomicBoolean();
        int[] sounds = {0};
        Consumer<Float> sound = pitch -> {
            assert pitch >= 0.9F && pitch < 1.0F;
            sounds[0]++;
        };
        assert EnchantingBookAnimationBridge.playCommitSoundOnce(
                        soundGuard,
                        EnchantingBookAnimationBridge.PresentationPhase.RECOVERY,
                        RandomSource.create(1L),
                        sound)
                == EnchantingBookAnimationBridge.PresentationInvocationResult.REJECTED_PHASE;
        assert EnchantingBookAnimationBridge.playCommitSoundOnce(
                        soundGuard,
                        EnchantingBookAnimationBridge.PresentationPhase.COMMITTED,
                        RandomSource.create(1L),
                        sound)
                == EnchantingBookAnimationBridge.PresentationInvocationResult.PERFORMED;
        assert EnchantingBookAnimationBridge.playCommitSoundOnce(
                        soundGuard,
                        EnchantingBookAnimationBridge.PresentationPhase.COMMITTED,
                        RandomSource.create(1L),
                        sound)
                == EnchantingBookAnimationBridge.PresentationInvocationResult.ALREADY_PERFORMED;
        assert sounds[0] == 1;

        AtomicBoolean failedSoundGuard = new AtomicBoolean();
        assert EnchantingBookAnimationBridge.playCommitSoundOnce(
                        failedSoundGuard,
                        EnchantingBookAnimationBridge.PresentationPhase.COMMITTED,
                        RandomSource.create(2L),
                        pitch -> { throw new IllegalStateException("sound fixture"); })
                == EnchantingBookAnimationBridge.PresentationInvocationResult.FAILED;
        assert EnchantingBookAnimationBridge.playCommitSoundOnce(
                        failedSoundGuard,
                        EnchantingBookAnimationBridge.PresentationPhase.COMMITTED,
                        RandomSource.create(2L),
                        pitch -> { throw new AssertionError("must not replay failed presentation"); })
                == EnchantingBookAnimationBridge.PresentationInvocationResult.ALREADY_PERFORMED;
    }

    private static EnchantingActivityPacket packet(
            EnchantingActivityPacket.Action action,
            ResourceLocation dimension,
            BlockPos table,
            int entity,
            long nonce,
            int ttl) {
        return new EnchantingActivityPacket(action, dimension, table, entity, nonce, ttl);
    }

    private static boolean actions(
            List<Sent<String>> sent,
            EnchantingActivityPacket.Action action,
            String... recipients) {
        if (sent.size() != recipients.length) {
            return false;
        }
        for (int index = 0; index < recipients.length; index++) {
            if (!sent.get(index).recipient().equals(recipients[index])
                    || sent.get(index).packet().action() != action) {
                return false;
            }
        }
        return true;
    }

    private record Sent<R>(R recipient, EnchantingActivityPacket packet) {
    }

    private static final class FakeView implements EnchantingActivityClientState.ClientView {
        private final ResourceLocation dimension;
        private final Set<BlockPos> validTables = new HashSet<>();
        private final Set<Integer> liveEntities = new HashSet<>();

        private FakeView(ResourceLocation dimension, BlockPos table) {
            this.dimension = dimension;
            validTables.add(table);
            liveEntities.add(7);
        }

        @Override
        public ResourceLocation currentDimension() {
            return dimension;
        }

        @Override
        public boolean validTable(BlockPos tablePosition) {
            return validTables.contains(tablePosition);
        }

        @Override
        public boolean liveEntityWithinRadius(int entityId, BlockPos tablePosition) {
            return validTables.contains(tablePosition) && liveEntities.contains(entityId);
        }
    }
}
