package com.player2.playerengine.agentic.elliegps;

/**
 * A prepared task that consumes EllieGPS must receive its exact durable lease before it starts.
 * Direct command-created tasks may leave this unbound and resolve the normal live route on start.
 */
public interface EllieGPSLeaseConsumer {
    void bindEllieGpsAccess(EllieGPSAccess access);
}
