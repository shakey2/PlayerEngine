package com.player2.playerengine.chunkloading;

/** Vanilla's purge clock, deliberately independent of the server tick count and /tick freeze. */
public interface TicketClock {
   long playerengine$ticketClock();
}
