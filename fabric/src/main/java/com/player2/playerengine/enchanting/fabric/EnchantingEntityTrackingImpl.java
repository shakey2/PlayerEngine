package com.player2.playerengine.enchanting.fabric;

import java.util.Collection;
import java.util.Objects;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Fabric exact entity-tracker adapter. */
public final class EnchantingEntityTrackingImpl {
    private EnchantingEntityTrackingImpl() {
    }

    public static Collection<ServerPlayer> tracking(ServerLevel level, Entity entity) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(entity, "entity");
        return PlayerLookup.tracking(entity);
    }
}
