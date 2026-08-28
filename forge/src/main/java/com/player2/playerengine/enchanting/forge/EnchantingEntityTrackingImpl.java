package com.player2.playerengine.enchanting.forge;

import com.player2.playerengine.mixins.ChunkMapEntityMapAccessor;
import com.player2.playerengine.mixins.ChunkMapTrackedEntityAccessor;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;

/** Forge/Minecraft 1.20 exact entity-tracker adapter. */
public final class EnchantingEntityTrackingImpl {
    private EnchantingEntityTrackingImpl() {
    }

    public static Collection<ServerPlayer> tracking(ServerLevel level, Entity entity) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(entity, "entity");
        Object tracked = ((ChunkMapEntityMapAccessor) (Object) level.getChunkSource().chunkMap)
                .playerengine$getEntityMap().get(entity.getId());
        if (!(tracked instanceof ChunkMapTrackedEntityAccessor accessor)) {
            return List.of();
        }
        return accessor.playerengine$getSeenBy().stream()
                .map(ServerPlayerConnection::getPlayer)
                .filter(Objects::nonNull)
                .toList();
    }
}
