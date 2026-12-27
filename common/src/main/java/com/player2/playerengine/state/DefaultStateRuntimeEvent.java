package com.player2.playerengine.state;

import java.util.Optional;

/** Closed, controller-delivered vocabulary for bounded default-state runtime feedback. */
public enum DefaultStateRuntimeEvent {
    FOLLOW_OWNER_WAITING(
            "message.playerengine.default_state.runtime.follow_waiting",
            "Default-state follow is waiting because the configured owner is offline or in another dimension."),
    FOLLOW_OWNER_RESUMED(
            "message.playerengine.default_state.runtime.follow_resumed",
            "Default-state follow resumed because the configured owner is available in this dimension."),
    HERO_TARGET_LOST(
            "message.playerengine.default_state.runtime.hero_target_lost",
            "Default-state Hero stopped pursuing its exact target because that target was lost or no longer eligible."),
    HERO_TARGET_UNREACHABLE(
            "message.playerengine.default_state.runtime.hero_target_unreachable",
            "Default-state Hero stopped pursuing its exact target because that target became unreachable."),
    HERO_HARD_TETHER_RETURN(
            "message.playerengine.default_state.runtime.hero_hard_tether_return",
            "Default-state Hero crossed its 24-block hard guard tether and is returning."),
    HERO_ANCHOR_PENDING(
            "message.playerengine.default_state.runtime.hero_anchor_pending",
            "Default-state Hero is saved but its guard anchor is pending a canonical body."),
    HERO_PENDING_SAVE_RETRY(
            "message.playerengine.default_state.runtime.hero_anchor_retry",
            "Default-state Hero's guard anchor is still pending because saving it failed; a bounded retry is scheduled."),
    HERO_ANCHOR_INVALID(
            "message.playerengine.default_state.hero_anchor_invalid",
            "Default-state Hero was rejected because the live guard anchor was invalid."),
    HERO_DIMENSION_MISMATCH(
            "message.playerengine.default_state.runtime.hero_dimension_mismatch",
            "Default-state Hero is waiting because the companion and guard anchor are in different dimensions."),
    HERO_SCAN_WRONG_THREAD(
            "message.playerengine.default_state.runtime.hero_scan_wrong_thread",
            "Default-state Hero deferred its live target scan because it was not on the server thread."),
    HERO_SCAN_UNAVAILABLE(
            "message.playerengine.default_state.runtime.hero_scan_unavailable",
            "Default-state Hero's bounded live target scan was unavailable and will retry."),
    HERO_RETURN_BLOCKED(
            "message.playerengine.default_state.runtime.hero_return_blocked",
            "Default-state Hero's return path was blocked; it will retry after a bounded delay."),
    WRONG_THREAD_RETRY_QUEUED(
            "message.playerengine.default_state.retry_queued",
            "The default-state change was queued for safe server-thread application."),
    DEFAULT_STATE_RETRY_APPLIED(
            "message.playerengine.default_state.runtime.retry_applied",
            "The queued default-state change was applied."),
    DEFAULT_STATE_RETRY_FAILED(
            "message.playerengine.default_state.runtime.retry_failed",
            "The queued default-state change failed with a controlled outcome."),
    REVISION_EXHAUSTED(
            "message.playerengine.default_state.revision_exhausted",
            "The default-state change was rejected because its persistence revision was exhausted."),
    COWARD_FLEEING(
            "message.playerengine.follow.coward_fleeing",
            "follow(COWARD): a hostile is pursuing me; I am fleeing while staying within leash of you and not fighting it."),
    COWARD_LEASH_CAP(
            "message.playerengine.follow.coward_cornered",
            "follow(COWARD): a threat is near but I am at my leash limit, so I stayed close instead of fighting or running off."),
    DEFENDER_CHASE_BREAKOFF(
            "message.playerengine.follow.defender_broke_off",
            "follow(DEFENDER): I reached my max-chase limit and broke off the chase to return to you."),
    MIGRATION_UNREPRESENTABLE(
            "message.playerengine.default_state.migration_unrepresentable",
            "The legacy default-state command could not be represented safely, so the desired state was migrated to IDLE."),
    MIGRATION_SAVE_FAILED(
            "message.playerengine.default_state.migration_save_failed",
            "The default-state migration could not be saved; the desired state remains IDLE and must be retried.");

    private final String playerTranslationKey;
    private final String modelNote;

    DefaultStateRuntimeEvent(String playerTranslationKey, String modelNote) {
        this.playerTranslationKey = playerTranslationKey;
        this.modelNote = modelNote;
    }

    public String playerTranslationKey() {
        return this.playerTranslationKey;
    }

    public String modelNote() {
        return this.modelNote;
    }

    /** Exact allow-list bridge for the shared follow behavior; arbitrary sink text is never forwarded. */
    public static Optional<DefaultStateRuntimeEvent> fromFollowBehaviorTranslationKey(String key) {
        if (key == null) return Optional.empty();
        return switch (key) {
            case "message.playerengine.follow.coward_fleeing" -> Optional.of(COWARD_FLEEING);
            case "message.playerengine.follow.coward_cornered" -> Optional.of(COWARD_LEASH_CAP);
            case "message.playerengine.follow.defender_broke_off" -> Optional.of(DEFENDER_CHASE_BREAKOFF);
            default -> Optional.empty();
        };
    }

    public static Optional<DefaultStateRuntimeEvent> fromMigrationReasonToken(String reasonToken) {
        if (reasonToken == null) return Optional.empty();
        return switch (reasonToken) {
            case "MIGRATION_UNREPRESENTABLE" -> Optional.of(MIGRATION_UNREPRESENTABLE);
            case "MIGRATION_SAVE_FAILED" -> Optional.of(MIGRATION_SAVE_FAILED);
            default -> Optional.empty();
        };
    }
}
