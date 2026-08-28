package com.player2.playerengine.enchanting.visual;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

/**
 * Server/controller-scoped lease manager.  The type parameter is deliberately
 * abstract: the serial integration supplies ServerPlayer and its loader-local
 * sender, while this common class cannot accidentally broadcast globally.
 */
public final class EnchantingActivityLeaseManager<R> {
    public static final int ACTIVITY_HEARTBEAT_TICKS = 10;
    public static final int ACTIVITY_CLIENT_TTL_TICKS = 30;

    @FunctionalInterface
    public interface TrackingRecipients<R> {
        /** Return only players currently tracking this exact companion/table. */
        Collection<R> current(EnchantingActivityLease lease);
    }

    @FunctionalInterface
    public interface PacketSender<R> {
        void send(R recipient, EnchantingActivityPacket packet);
    }

    @FunctionalInterface
    public interface DegradationSink {
        void detected(VisualDegradation degradation);
    }

    public enum VisualDegradation {
        RECIPIENT_LOOKUP_FAILED,
        START_PACKET_FAILED,
        HEARTBEAT_PACKET_FAILED,
        STOP_PACKET_FAILED
    }

    private static final SecureRandom NONCE_RANDOM = new SecureRandom();
    private final TrackingRecipients<R> recipients;
    private final PacketSender<R> sender;
    private final DegradationSink degradationSink;
    private final Map<EnchantingActivityLease.LeaseKey, LiveLease<R>> live = new HashMap<>();
    private final Set<EnchantingActivityLease.LeaseKey> degradedKeys = new HashSet<>();
    private final AtomicLong nonceSequence = new AtomicLong(randomInitialNonce());

    public EnchantingActivityLeaseManager(
            TrackingRecipients<R> recipients,
            PacketSender<R> sender) {
        this(recipients, sender, degradation -> { });
    }

    public EnchantingActivityLeaseManager(
            TrackingRecipients<R> recipients,
            PacketSender<R> sender,
            DegradationSink degradationSink) {
        this.recipients = Objects.requireNonNull(recipients, "recipients");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.degradationSink = Objects.requireNonNull(degradationSink, "degradationSink");
    }

    /** Starts/replaces the one live lease for a table and sends START first. */
    public synchronized EnchantingActivityLease start(
            ResourceLocation dimension,
            BlockPos tablePosition,
            int entityId,
            long nowTick,
            long expiresAtTick) {
        if (expiresAtTick <= nowTick) {
            throw new IllegalArgumentException("activity lease must have positive remaining time");
        }
        EnchantingActivityLease candidate = new EnchantingActivityLease(
                dimension, tablePosition, entityId, nextNonce(), expiresAtTick);
        LiveLease<R> previous = live.remove(candidate.key());
        degradedKeys.remove(candidate.key());
        if (previous != null) {
            if (!stopInternal(previous.lease, nowTick)) {
                degradedKeys.add(candidate.key());
            }
        }
        LiveLease<R> state = new LiveLease<>(candidate, nowTick);
        live.put(candidate.key(), state);
        Map<R, R> current = snapshotRecipients(candidate);
        state.tracking.putAll(current);
        for (R recipient : current.values()) {
            dispatch(recipient, candidate.packet(EnchantingActivityPacket.Action.START, nowTick),
                    VisualDegradation.START_PACKET_FAILED);
        }
        return candidate;
    }

    /** Convenience start for a normal thirty-tick client lease. */
    public synchronized EnchantingActivityLease start(
            ResourceLocation dimension,
            BlockPos tablePosition,
            int entityId,
            long nowTick) {
        return start(
                dimension,
                tablePosition,
                entityId,
                nowTick,
                safeAdd(nowTick, ACTIVITY_CLIENT_TTL_TICKS));
    }

    /** Sends STOP to current tracking recipients and releases the lease. */
    public synchronized boolean stop(
            ResourceLocation dimension,
            BlockPos tablePosition,
            long nowTick) {
        return stop(dimension, tablePosition, Integer.MIN_VALUE, nowTick);
    }

    /** Stops only the lease owned by the expected entity; stale bodies cannot stop a replacement lease. */
    public synchronized boolean stop(
            ResourceLocation dimension,
            BlockPos tablePosition,
            int entityId,
            long nowTick) {
        return stop(dimension, tablePosition, entityId, Long.MIN_VALUE, nowTick);
    }

    /** Stops only a lease matching both the exact entity and session nonce. */
    public synchronized boolean stop(
            ResourceLocation dimension,
            BlockPos tablePosition,
            int entityId,
            long expectedNonce,
            long nowTick) {
        EnchantingActivityLease.LeaseKey key =
                new EnchantingActivityLease.LeaseKey(dimension, tablePosition);
        LiveLease<R> state = live.get(key);
        if (state == null
                || (entityId != Integer.MIN_VALUE && state.lease.entityId() != entityId)
                || (expectedNonce != Long.MIN_VALUE && state.lease.nonce() != expectedNonce)) {
            return false;
        }
        live.remove(key);
        return stopInternal(state.lease, nowTick);
    }

    /** Ticks all live leases; callers invoke this once per server tick. */
    public synchronized void tick(long nowTick) {
        List<EnchantingActivityLease.LeaseKey> expired = new ArrayList<>();
        for (Map.Entry<EnchantingActivityLease.LeaseKey, LiveLease<R>> entry : live.entrySet()) {
            LiveLease<R> state = entry.getValue();
            if (state.lease.expiredAt(nowTick)) {
                expired.add(entry.getKey());
                continue;
            }
            if (nowTick < state.lastHeartbeatTick
                    || nowTick - state.lastHeartbeatTick < ACTIVITY_HEARTBEAT_TICKS) {
                continue;
            }
            Map<R, R> current = snapshotRecipients(state.lease);
            for (R recipient : current.values()) {
                EnchantingActivityPacket.Action action = state.tracking.containsKey(recipient)
                        ? EnchantingActivityPacket.Action.HEARTBEAT
                        : EnchantingActivityPacket.Action.START;
                VisualDegradation failure = action == EnchantingActivityPacket.Action.START
                        ? VisualDegradation.START_PACKET_FAILED
                        : VisualDegradation.HEARTBEAT_PACKET_FAILED;
                dispatch(recipient, state.lease.packet(action, nowTick), failure);
            }
            state.tracking.clear();
            state.tracking.putAll(current);
            state.lastHeartbeatTick = nowTick;
        }
        for (EnchantingActivityLease.LeaseKey key : expired) {
            LiveLease<R> state = live.remove(key);
            if (state != null) {
                stopInternal(state.lease, nowTick);
            }
        }
    }

    public synchronized Optional<EnchantingActivityLease> active(
            ResourceLocation dimension,
            BlockPos tablePosition) {
        return active(dimension, tablePosition, Integer.MIN_VALUE);
    }

    /** Exact-entity lease lookup; a lease for another body is never reused. */
    public synchronized Optional<EnchantingActivityLease> active(
            ResourceLocation dimension,
            BlockPos tablePosition,
            int entityId) {
        EnchantingActivityLease.LeaseKey key =
                new EnchantingActivityLease.LeaseKey(dimension, tablePosition);
        LiveLease<R> state = live.get(key);
        return state == null || (entityId != Integer.MIN_VALUE && state.lease.entityId() != entityId)
                ? Optional.empty() : Optional.of(state.lease);
    }

    public synchronized List<EnchantingActivityLease> activeLeases() {
        List<EnchantingActivityLease> result = new ArrayList<>(live.size());
        for (LiveLease<R> state : live.values()) {
            result.add(state.lease);
        }
        return List.copyOf(result);
    }

    /** True when any packet in this exact table lease failed to reach a tracker. */
    public synchronized boolean hasPresentationDegradation(
            ResourceLocation dimension, BlockPos tablePosition) {
        return degradedKeys.contains(new EnchantingActivityLease.LeaseKey(dimension, tablePosition));
    }

    /** Returns and clears degradation for one completed task-local table lease. */
    public synchronized boolean consumePresentationDegradation(
            ResourceLocation dimension, BlockPos tablePosition) {
        return degradedKeys.remove(new EnchantingActivityLease.LeaseKey(dimension, tablePosition));
    }

    public synchronized void clear(long nowTick) {
        List<EnchantingActivityLease.LeaseKey> keys = new ArrayList<>(live.keySet());
        for (EnchantingActivityLease.LeaseKey key : keys) {
            LiveLease<R> state = live.remove(key);
            if (state != null) {
                stopInternal(state.lease, nowTick);
            }
        }
        degradedKeys.clear();
    }

    private boolean stopInternal(EnchantingActivityLease lease, long nowTick) {
        boolean success = true;
        EnchantingActivityLease.LeaseKey key = lease.key();
        boolean degradedBefore = degradedKeys.contains(key);
        Map<R, R> current = snapshotRecipients(lease);
        if (!degradedBefore && degradedKeys.contains(key)) success = false;
        EnchantingActivityPacket packet = lease.packet(EnchantingActivityPacket.Action.STOP, nowTick);
        for (R recipient : current.values()) {
            success &= dispatch(recipient, packet, VisualDegradation.STOP_PACKET_FAILED);
        }
        return success;
    }

    private Map<R, R> snapshotRecipients(EnchantingActivityLease lease) {
        Collection<R> found;
        try {
            found = recipients.current(lease);
        } catch (RuntimeException failure) {
            degradedKeys.add(lease.key());
            report(VisualDegradation.RECIPIENT_LOOKUP_FAILED);
            return Collections.emptyMap();
        }
        if (found == null || found.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<R, R> result = new LinkedHashMap<>();
        for (R recipient : found) {
            if (recipient != null) {
                result.put(recipient, recipient);
            }
        }
        return result;
    }

    private boolean dispatch(
            R recipient,
            EnchantingActivityPacket packet,
            VisualDegradation failure) {
        try {
            sender.send(recipient, packet);
            return true;
        } catch (RuntimeException ignored) {
            degradedKeys.add(new EnchantingActivityLease.LeaseKey(
                    packet.dimension(), packet.tablePosition()));
            report(failure);
            return false;
        }
    }

    private void report(VisualDegradation degradation) {
        try {
            degradationSink.detected(degradation);
        } catch (RuntimeException ignored) {
            // Presentation diagnostics cannot change lease authority.
        }
    }

    private long nextNonce() {
        return nonceSequence.updateAndGet(previous ->
                previous == Long.MAX_VALUE ? 1L : previous + 1L);
    }

    private static long randomInitialNonce() {
        long value = NONCE_RANDOM.nextLong() & Long.MAX_VALUE;
        return value == 0L ? 1L : value;
    }

    private static long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private static final class LiveLease<R> {
        private final EnchantingActivityLease lease;
        private final Map<R, R> tracking = new LinkedHashMap<>();
        private long lastHeartbeatTick;

        private LiveLease(EnchantingActivityLease lease, long lastHeartbeatTick) {
            this.lease = lease;
            this.lastHeartbeatTick = lastHeartbeatTick;
        }
    }
}
