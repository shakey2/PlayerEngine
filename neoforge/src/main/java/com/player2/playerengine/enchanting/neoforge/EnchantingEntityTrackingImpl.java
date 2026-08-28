package com.player2.playerengine.enchanting.neoforge;

import java.util.Collection;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** NeoForge/Minecraft exact entity-tracker adapter. */
public final class EnchantingEntityTrackingImpl {
    private EnchantingEntityTrackingImpl() {
    }

    public static Collection<ServerPlayer> tracking(ServerLevel level, Entity entity) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(entity, "entity");
        return level.getChunkSource().chunkMap.getPlayersWatching(entity);
    }
}
