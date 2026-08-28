package com.player2.playerengine.enchanting.visual;

import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

/**
 * The server's presentation-only lease.  No gameplay, offer, inventory, or
 * identity data is deliberately present in this value.
 */
public record EnchantingActivityLease(
        ResourceLocation dimension,
        BlockPos tablePosition,
        int entityId,
        long nonce,
        long expiresAtTick) {
    public static final int MAX_DIMENSION_KEY_CHARS = 128;
    public static final int CLIENT_DEFAULT_TTL_TICKS = 30;
    public static final int CLIENT_MIN_TTL_TICKS = 1;
    public static final int CLIENT_MAX_TTL_TICKS = 40;

    public EnchantingActivityLease {
        dimension = Objects.requireNonNull(dimension, "dimension");
        validateDimension(dimension);
        tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        if (entityId <= 0) {
            throw new IllegalArgumentException("entityId must be positive");
        }
        if (nonce <= 0L) {
            throw new IllegalArgumentException("nonce must be positive");
        }
        if (expiresAtTick < 0L) {
            throw new IllegalArgumentException("expiresAtTick must be non-negative");
        }
    }

    public boolean expiredAt(long serverTick) {
        return serverTick >= expiresAtTick;
    }

    public LeaseKey key() {
        return new LeaseKey(dimension, tablePosition);
    }

    public EnchantingActivityPacket packet(
            EnchantingActivityPacket.Action action,
            long serverTick) {
        Objects.requireNonNull(action, "action");
        int ttl = CLIENT_DEFAULT_TTL_TICKS;
        if (action != EnchantingActivityPacket.Action.STOP) {
            long remaining = expiresAtTick - serverTick;
            ttl = clampTtl(remaining);
        }
        return new EnchantingActivityPacket(
                action, dimension, tablePosition, entityId, nonce, ttl);
    }

    public static int clampTtl(long ttl) {
        if (ttl <= CLIENT_MIN_TTL_TICKS) {
            return CLIENT_MIN_TTL_TICKS;
        }
        return (int) Math.min(CLIENT_MAX_TTL_TICKS, ttl);
    }

    static void validateDimension(ResourceLocation dimension) {
        String value = dimension.toString();
        if (value.length() > MAX_DIMENSION_KEY_CHARS) {
            throw new IllegalArgumentException("dimension key is too long");
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x21 || character > 0x7e) {
                throw new IllegalArgumentException("dimension key is not printable ASCII");
            }
        }
    }

    public record LeaseKey(ResourceLocation dimension, BlockPos tablePosition) {
        public LeaseKey {
            dimension = Objects.requireNonNull(dimension, "dimension");
            validateDimension(dimension);
            tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        }
    }
}
