package com.player2.playerengine.player2api.config;

import com.player2.playerengine.executor.BudgetFallbackBehavior;

/**
 * One-time conversion of the retired budget profile settings in {@code server_player2.json}.
 *
 * <p>{@code SWITCH_PROFILE} becomes the only behavior there is: stop at the configured soft limit. The two
 * legacy fields are dropped, and a former {@code SWITCH_PROFILE} server gets one operator notice. A profile
 * name is only ever checked for "was it present"; it never becomes a request value, a resource key or a
 * setting. Per-player thresholds ({@code player-budget.json}) are never opened here.
 */
final class LegacyProfileRoutingMigration {
    /** What {@link #apply} did to the config it was given. */
    record MigrationOutcome(boolean changed, boolean switchConverted) {
        static final MigrationOutcome NONE = new MigrationOutcome(false, false);
    }

    private LegacyProfileRoutingMigration() {
    }

    /**
     * Mutates {@code c} in place. Deterministic; a second call on the same object returns {@link
     * MigrationOutcome#NONE}. Called by the holder's load transaction and by its fresh administrative reads,
     * and by nothing else (so no second caller can swallow the result).
     */
    @SuppressWarnings("deprecation")
    static MigrationOutcome apply(Player2ServerRuntimeConfig c) {
        if (c == null) {
            return MigrationOutcome.NONE;
        }
        BudgetFallbackBehavior behavior = c.legacyBudgetFallbackBehavior();
        boolean wasSwitch = behavior == BudgetFallbackBehavior.SWITCH_PROFILE;
        boolean hadLegacy = behavior != null || c.legacyFallbackProfile() != null;
        if (!hadLegacy) {
            return MigrationOutcome.NONE;
        }
        if (wasSwitch) {
            c.setProfileSwitchRetiredNoticePending(true);
        }
        c.clearLegacyProfileRouting();
        return new MigrationOutcome(true, wasSwitch);
    }
}
