package com.player2.playerengine.chunkloading;

import java.util.UUID;
import net.minecraft.server.MinecraftServer;

/**
 * Says whether this body of a companion may hold chunks now, or be woken if its chunk is unloaded. A character can
 * have an old body besides its current one, so the body's UUID is part of the question. Player2NPC registers a host
 * with {@link CompanionChunkHolds#registerHost}; without one the answer is true.
 */
@FunctionalInterface
public interface CompanionChunkHost {
   boolean mayHold(MinecraftServer server, UUID ownerUuid, String characterId, UUID bodyUuid);
}
