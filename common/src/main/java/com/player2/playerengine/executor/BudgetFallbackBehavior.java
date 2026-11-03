package com.player2.playerengine.executor;

/**
 * Legacy config binding only. Soft budget limits (call-count or Joules-balance) now always stop new AI
 * requests until the window resets; nothing reads this value any more. The enum survives so that
 * {@code server_player2.json} files written by older versions still bind, and
 * {@code LegacyProfileRoutingMigration} can convert them once.
 */
public enum BudgetFallbackBehavior {
    /** Legacy: continued at the soft limit on a different profile. Converted to stop-at-limit on load. */
    @Deprecated
    SWITCH_PROFILE,
    /** Legacy: block new AI calls at the soft limit. This is now the only behavior. */
    @Deprecated
    HARD_STOP
}
