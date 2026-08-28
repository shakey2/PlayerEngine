package com.player2.playerengine.mixins;

import java.util.Set;
import net.minecraft.server.network.ServerPlayerConnection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes only the exact connection set maintained for one tracked entity. */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public interface ChunkMapTrackedEntityAccessor {
    @Accessor("seenBy")
    Set<ServerPlayerConnection> playerengine$getSeenBy();
}
