package com.player2.playerengine.chunkloading;

import java.util.UUID;

/** Server-thread boundary of the pure ledger. Level tokens are compared by identity. No call may wait for loading. */
public interface ChunkTicketPort {
   long ticketClock(Object level);
   void add(Object level, int x, int z, long serial);
   void renew(Object level, int x, int z, long serial);
   void remove(Object level, int x, int z, long serial);
   boolean ready(Object level, int x, int z);
   void keepAwake(Object level);
   boolean mayWake(UUID companion, UUID owner, String characterId, CompanionChunkSettings settings);
   void becameReady(Object controller, int x, int z);
   void failure(UUID companion, String operation, RuntimeException failure);
}
