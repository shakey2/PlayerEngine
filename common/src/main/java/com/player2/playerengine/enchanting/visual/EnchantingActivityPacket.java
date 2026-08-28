package com.player2.playerengine.enchanting.visual;

import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

/**
 * Bounded server-to-client activity DTO.  Keep this packet separate from all
 * offer, item, experience, transaction, and model payloads.
 */
public record EnchantingActivityPacket(
        Action action,
        ResourceLocation dimension,
        BlockPos tablePosition,
        int entityId,
        long nonce,
        int ttlTicks) {
    private static final int MAX_ACTION_ID = 2;

    public EnchantingActivityPacket {
        action = Objects.requireNonNull(action, "action");
        dimension = Objects.requireNonNull(dimension, "dimension");
        EnchantingActivityLease.validateDimension(dimension);
        tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        if (entityId <= 0) {
            throw new IllegalArgumentException("entityId must be positive");
        }
        if (nonce <= 0L) {
            throw new IllegalArgumentException("nonce must be positive");
        }
        ttlTicks = EnchantingActivityLease.clampTtl(ttlTicks);
    }

    /** Exact bounded wire representation used by loader-local registration. */
    public void write(FriendlyByteBuf output) {
        Objects.requireNonNull(output, "output").writeByte(action.wireId);
        output.writeResourceLocation(dimension);
        output.writeBlockPos(tablePosition);
        output.writeVarInt(entityId);
        output.writeLong(nonce);
        output.writeVarInt(ttlTicks);
    }

    /**
     * Decodes only the six frozen tuple fields.  The constructor clamps the
     * client TTL and rejects malformed action/entity/nonce values before the
     * packet can reach a handler.
     */
    public static EnchantingActivityPacket read(FriendlyByteBuf input) {
        Objects.requireNonNull(input, "input");
        int actionId = input.readUnsignedByte();
        if (actionId > MAX_ACTION_ID) {
            throw new IllegalArgumentException("unknown enchanting activity action");
        }
        Action action = Action.fromWireId(actionId);
        String dimensionText = input.readUtf(EnchantingActivityLease.MAX_DIMENSION_KEY_CHARS);
        ResourceLocation dimension = ResourceLocation.tryParse(dimensionText);
        if (dimension == null) {
            throw new IllegalArgumentException("invalid dimension resource location");
        }
        BlockPos tablePosition = input.readBlockPos();
        int entityId = input.readVarInt();
        long nonce = input.readLong();
        int ttlTicks = input.readVarInt();
        return new EnchantingActivityPacket(
                action, dimension, tablePosition, entityId, nonce, ttlTicks);
    }

    public enum Action {
        START(0),
        HEARTBEAT(1),
        STOP(2);

        private final int wireId;

        Action(int wireId) {
            this.wireId = wireId;
        }

        private static Action fromWireId(int wireId) {
            for (Action action : values()) {
                if (action.wireId == wireId) {
                    return action;
                }
            }
            throw new IllegalArgumentException("unknown enchanting activity action");
        }
    }
}
