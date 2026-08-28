package com.player2.playerengine.enchanting.visual;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.EnchantmentTableBlockEntity;

/** Level-instance-scoped client TTL state for observer activity packets. */
public final class EnchantingActivityClientState {
    public static final double NATIVE_ACTIVITY_RADIUS_SQUARED = 9.0D;

    /** Minimal world view used by deterministic tests and packet validation. */
    public interface ClientView {
        ResourceLocation currentDimension();

        boolean validTable(BlockPos tablePosition);

        boolean liveEntityWithinRadius(int entityId, BlockPos tablePosition);
    }

    public record ClientLease(
            BlockPos tablePosition,
            int entityId,
            long nonce,
            long expiresAtTick) {
        public ClientLease {
            tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
            if (entityId <= 0 || nonce <= 0L || expiresAtTick < 0L) {
                throw new IllegalArgumentException("invalid client lease");
            }
        }

        public boolean expiredAt(long tick) {
            return tick >= expiresAtTick;
        }
    }

    private static final Map<ClientLevel, EnchantingActivityClientState> LEVEL_STATES =
            new WeakHashMap<>();
    private final Map<BlockPos, ClientLease> leases = new HashMap<>();

    public static EnchantingActivityClientState forLevel(ClientLevel level) {
        Objects.requireNonNull(level, "level");
        synchronized (LEVEL_STATES) {
            return LEVEL_STATES.computeIfAbsent(level, ignored -> new EnchantingActivityClientState());
        }
    }

    /** Loader registration calls this seam; packet work is always scheduled on the client thread. */
    public static void handleOnClientThread(Minecraft client, EnchantingActivityPacket packet) {
        if (client == null || packet == null) {
            return;
        }
        try {
            client.execute(() -> {
                ClientLevel level = client.level;
                if (level == null) {
                    return;
                }
                forLevel(level).apply(
                        packet,
                        level.getGameTime(),
                        new MinecraftClientView(level));
            });
        } catch (RuntimeException ignored) {
            // A disconnect/level replacement is presentation-only and fail-closed.
        }
    }

    /** Apply a packet after the caller has reached the client level thread. */
    public boolean apply(EnchantingActivityPacket packet, long nowTick, ClientView view) {
        Objects.requireNonNull(packet, "packet");
        Objects.requireNonNull(view, "view");
        if (!view.currentDimension().equals(packet.dimension())) {
            return false;
        }
        expire(nowTick);
        BlockPos table = packet.tablePosition();
        ClientLease current = leases.get(table);
        if (packet.action() == EnchantingActivityPacket.Action.STOP) {
            if (current == null || current.entityId() != packet.entityId()
                    || current.nonce() != packet.nonce()) {
                return false;
            }
            leases.remove(table);
            return true;
        }
        if (!view.validTable(table)
                || !view.liveEntityWithinRadius(packet.entityId(), table)) {
            return false;
        }
        long expiresAt = safeAdd(nowTick, EnchantingActivityLease.clampTtl(packet.ttlTicks()));
        if (packet.action() == EnchantingActivityPacket.Action.START) {
            // A START is the complete active task-local lease and replaces
            // whatever active entry was previously visible for this table.
            leases.put(table, new ClientLease(table, packet.entityId(), packet.nonce(), expiresAt));
            return true;
        }
        if (current == null
                || current.entityId() != packet.entityId()
                || current.nonce() != packet.nonce()) {
            // HEARTBEAT cannot establish a lease; START-before-heartbeat is required.
            return false;
        }
        leases.put(table, new ClientLease(table, packet.entityId(), packet.nonce(), expiresAt));
        return true;
    }

    public Optional<ClientLease> leaseAt(BlockPos tablePosition, long nowTick) {
        expire(nowTick);
        return Optional.ofNullable(leases.get(tablePosition));
    }

    /** Removes TTL-expired entries and returns the number removed. */
    public int expire(long nowTick) {
        int removed = 0;
        Iterator<Map.Entry<BlockPos, ClientLease>> iterator = leases.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().expiredAt(nowTick)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    /** Removes entries whose table/entity is no longer present or alive. */
    public int cleanup(long nowTick, ClientView view) {
        expire(nowTick);
        int removed = 0;
        Iterator<Map.Entry<BlockPos, ClientLease>> iterator = leases.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<BlockPos, ClientLease> entry = iterator.next();
            ClientLease lease = entry.getValue();
            if (!view.validTable(lease.tablePosition())
                    || !view.liveEntityWithinRadius(lease.entityId(), lease.tablePosition())) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    public void clearTable(BlockPos tablePosition) {
        leases.remove(tablePosition);
    }

    public void clearEntity(int entityId) {
        leases.entrySet().removeIf(entry -> entry.getValue().entityId() == entityId);
    }

    public void clear() {
        leases.clear();
    }

    public static void clear(ClientLevel level) {
        if (level == null) {
            return;
        }
        synchronized (LEVEL_STATES) {
            EnchantingActivityClientState state = LEVEL_STATES.remove(level);
            if (state != null) {
                state.clear();
            }
        }
    }

    public static void clearAll() {
        synchronized (LEVEL_STATES) {
            for (EnchantingActivityClientState state : LEVEL_STATES.values()) {
                state.clear();
            }
            LEVEL_STATES.clear();
        }
    }

    public static void onLevelReplaced(ClientLevel oldLevel) {
        clear(oldLevel);
    }

    public static void onDisconnect() {
        clearAll();
    }

    /** Called by the table mixin to obtain an exact live lease or no lease. */
    public Optional<ClientLease> exactLiveLease(
            ClientLevel level,
            EnchantmentTableBlockEntity tableEntity,
            BlockPos tablePosition,
            long nowTick) {
        if (level == null || tableEntity == null || tablePosition == null
                || tableEntity.isRemoved()
                || level.getBlockEntity(tablePosition) != tableEntity) {
            return Optional.empty();
        }
        cleanup(nowTick, new MinecraftClientView(level));
        return leaseAt(tablePosition, nowTick);
    }

    private static long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private static final class MinecraftClientView implements ClientView {
        private final ClientLevel level;

        private MinecraftClientView(ClientLevel level) {
            this.level = level;
        }

        @Override
        public ResourceLocation currentDimension() {
            return level.dimension().location();
        }

        @Override
        public boolean validTable(BlockPos tablePosition) {
            if (!level.isInWorldBounds(tablePosition)
                    || !level.hasChunkAt(tablePosition)
                    || !level.getBlockState(tablePosition).is(Blocks.ENCHANTING_TABLE)) {
                return false;
            }
            return level.getBlockEntity(tablePosition) instanceof EnchantmentTableBlockEntity;
        }

        @Override
        public boolean liveEntityWithinRadius(int entityId, BlockPos tablePosition) {
            Entity entity = level.getEntity(entityId);
            if (!(entity instanceof LivingEntity living)
                    || entity.isRemoved()
                    || !living.isAlive()) {
                return false;
            }
            return living.distanceToSqr(
                            tablePosition.getX() + 0.5D,
                            tablePosition.getY() + 0.5D,
                            tablePosition.getZ() + 0.5D)
                    <= NATIVE_ACTIVITY_RADIUS_SQUARED;
        }
    }
}
