package com.player2.playerengine.player2api.decision;

/** Closed, content-free reason/source vocabulary for the command-decision runtime. */
public enum DecisionOutcome {
    DISABLED_SERVER("disabled_server"),
    DISABLED_PLAYER("disabled_player"),
    NOT_PLAYER_TURN("not_player_turn"),
    SHORT_GOAL("short_goal"),
    NO_RETRIEVAL("no_retrieval"),
    DEEP_CHECK_RAN("deep_check_ran"),
    P0_STRONG("p0_strong"),
    P0_EXACT("p0_exact"),
    NO_PAYER("no_payer"),
    PAYER_ABSENT("payer_absent"),
    PAYER_UNCONFIRMED("payer_unconfirmed"),
    RELAY_LEGACY_CLIENT("relay_legacy_client"),
    PAUSED_THROTTLED("paused_throttled"),
    PAUSED_UNKNOWN("paused_unknown"),
    PAUSED_CREDITS("paused_credits"),
    BUSY_LOCAL("busy_local"),
    UNSUPPORTED("unsupported"),
    WINDOW_CAP("window_cap"),
    BUDGET_SOFT("budget_soft"),
    BUDGET_HARD("budget_hard"),
    JOULES_FLOOR("joules_floor"),
    JOULES_UNKNOWN("joules_unknown"),
    TOO_MANY_OPTIONS("too_many_options"),
    TOO_LARGE("too_large"),
    INVALID_LOCAL("invalid_local"),
    CANCELLED("cancelled"),
    EXPIRED_QUEUED("expired_queued"),
    EXPIRED_AUTH("expired_auth"),
    EXPIRED_RELAY("expired_relay"),
    DEADLINE("deadline"),
    REQUEST_FAILED("request_failed"),
    INTERNAL_ERROR("internal_error"),
    INVALID_REPLY("invalid_reply"),
    JEV_SHAPE("JEV_SHAPE"),
    JEV_ANSWER_KEYS("JEV_ANSWER_KEYS"),
    JEV_CHOICE("JEV_CHOICE"),
    JEV_PROBABILITIES("JEV_PROBABILITIES"),
    JEV_CONFIDENCE("JEV_CONFIDENCE"),
    JEV_CHOICE_PROBABILITY("JEV_CHOICE_PROBABILITY"),
    RESPONSE_TOO_LARGE("RESPONSE_TOO_LARGE"),
    MODEL_MISMATCH("model_mismatch"),
    UNSUPPORTED_MEDIA_TYPE("unsupported_media_type"),
    SERVICE_BUSY("service_busy"),
    SERVER_ERROR("server_error"),
    UNEXPECTED_STATUS("unexpected_status"),
    LATE_DISCARDED("late_discarded"),
    STALE_CATALOGUE("stale_catalogue"),
    DECISION_TOP3("decision_top3"),
    DECISION_CLARIFY("decision_clarify"),
    DECISION_CHAT("decision_chat"),
    DECISION_CORE_FIRST("decision_core_first"),
    DECISION_FALLBACK("decision_fallback"),
    DECISION_RECOVERY("decision_recovery"),
    CACHE_MISS_FULL("cache_miss_full"),
    UNUSABLE_RENDERED_HITS("unusable_rendered_hits");

    private final String code;

    DecisionOutcome(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** Decision resolution; confirmed-not-sent can follow a committed relay packet. */
    public enum Kind { SKIPPED, NOT_SENT, ANSWERED, REJECTED, UNKNOWN, CONFIRMED_NOT_SENT }

    /** Attempt accounting is independent of turn cleanup, including after cancellation. */
    public enum AttemptState { OPEN, NOT_SENT, COMMITTED, ANSWERED, REJECTED, UNKNOWN, CONFIRMED_NOT_SENT }

    public enum TurnState { PRELUDE, OPEN, COMMITTED, CONTINUATION, CLOSED }

    /** Only the two submitted causes transfer the chat reservation to the accepted chat request. */
    public enum TerminalCause {
        SUBMITTED, FALLBACK_SUBMITTED, CANCELLED, STALE_TICKET,
        SCHEDULE_FAILED, SUBMISSION_REFUSED, SHUTDOWN
    }

    public enum ReservationState { RESERVED, TRANSFERRED, CONSUMED, RELEASED }

    /** Closed model-hint selection; actual model-facing templates remain raw English. */
    public enum HintKind { RANKED, CLOSE_CALL, MAYBE_AMBIGUOUS, LOOKS_LIKE_CHAT, CORE_FIRST }

    public enum ControlSignal {
        NONE(null), CLARIFY("__clarify__"), FALLBACK("__fallback__"), NO_ACTION("__no_action__");

        private final String optionId;

        ControlSignal(String optionId) {
            this.optionId = optionId;
        }

        public String optionId() {
            return optionId;
        }
    }
}
