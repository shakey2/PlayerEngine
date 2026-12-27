package com.player2.playerengine.state;

/** Bounded actual-execution tokens safe for UI and model-status projection. */
public enum CompanionDefaultExecutionStatus {
    ACTIVE_IDLE,
    ACTIVE_HERO,
    ACTIVE_FOLLOW_OWNER,
    DEFERRED_FOREGROUND,
    PREEMPTED_SAFETY,
    WAITING_FOR_OWNER,
    UNLOADED,
    BANNED,
    IDENTITY_CONFLICT,
    APPLY_PENDING,
    APPLY_FAILED,
    STOPPED
}
