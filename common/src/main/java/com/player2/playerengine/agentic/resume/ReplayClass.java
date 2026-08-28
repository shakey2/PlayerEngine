package com.player2.playerengine.agentic.resume;

/** Frozen replay classification for a step or effect. */
public enum ReplayClass {
    IDEMPOTENT,
    RECEIPT_GUARDED,
    VERIFY_AND_SKIP_ONLY,
    NON_REPLAYABLE
}
