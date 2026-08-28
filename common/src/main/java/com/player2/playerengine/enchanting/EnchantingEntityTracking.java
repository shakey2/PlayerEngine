package com.player2.playerengine.enchanting;

import dev.architectury.injectables.annotations.ExpectPlatform;
import java.util.Collection;
import java.util.Objects;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * Loader seam for the exact server-side entity tracker.  The common lease
 * manager must not approximate recipients from a chunk or radius: adapters
 * resolve the leased entity first and return only clients that track that
 * entity.
 */
public final class EnchantingEntityTracking {
    private EnchantingEntityTracking() {
    }

    @ExpectPlatform
    public static Collection<ServerPlayer> tracking(ServerLevel level, Entity entity) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(entity, "entity");
        throw new AssertionError("EnchantingEntityTracking.tracking() was not replaced by a loader");
    }
}
