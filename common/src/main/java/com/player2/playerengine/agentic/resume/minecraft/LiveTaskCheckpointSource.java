package com.player2.playerengine.agentic.resume.minecraft;

import java.util.UUID;

/** Task-local half of the durable handoff seam. Implementations must never retain child identity. */
public interface LiveTaskCheckpointSource<C> {

    LiveTaskCheckpointCapture<C> captureLiveRecoveryCheckpoint(
            UUID operationId,
            long hardDeadlineEpochMs,
            long remainingActiveTickBudget);
}
