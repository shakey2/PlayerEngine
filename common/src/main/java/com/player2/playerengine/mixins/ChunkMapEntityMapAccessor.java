package com.player2.playerengine.mixins;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 1.20 loader bridge to the exact entity tracker indexed by entity id. */
@Mixin(ChunkMap.class)
public interface ChunkMapEntityMapAccessor {
    @Accessor("entityMap")
    Int2ObjectMap<?> playerengine$getEntityMap();
}
