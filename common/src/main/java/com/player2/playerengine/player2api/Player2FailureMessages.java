package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.HttpApiException;
import com.player2.playerengine.player2api.utils.LlmJsonParseException;

/**
 * Converts Player2 transport failures into bounded, code-owned conversation signals.
 *
 * <p>Exception messages and HTTP response bodies are deliberately never inspected for user-facing
 * detail here. Only typed status/size information reaches the model or the player-reporting path.
 */
public final class Player2FailureMessages {
    static final String PREFIX = "PLAYER2_FAILURE:";
    static final String PLAYER_MESSAGE_KEY = "message.playerengine.player2.request_failed";

    private enum Kind {
        BAD_REQUEST("bad_request", "the request was rejected as invalid"),
        AUTHENTICATION_REQUIRED("authentication_required", "authentication is required"),
        INSUFFICIENT_CREDITS("insufficient_credits", "the account has insufficient Joules"),
        ACCESS_DENIED("access_denied", "access was denied"),
        ENDPOINT_NOT_FOUND("endpoint_not_found", "the requested endpoint was not found"),
        RATE_LIMITED("rate_limited", "the service is rate limited"),
        REQUEST_TOO_LARGE("request_too_large", "the request was too large"),
        REQUEST_TIMED_OUT("request_timed_out", "the request timed out"),
        SERVER_ERROR("server_error", "the Player2 service reported an internal error"),
        UNEXPECTED_STATUS("unexpected_status", "the service returned an unexpected HTTP status"),
        RESPONSE_TOO_LARGE("response_too_large", "the Player2 response exceeded the safe size limit"),
        REQUEST_FAILED("request_failed", "the request could not be completed");

        private final String code;
        private final String detail;

        Kind(String code, String detail) {
            this.code = code;
            this.detail = detail;
        }
    }

    private Player2FailureMessages() {
    }

    /**
     * Returns a bounded internal signal. Known parse/shape signals retain their existing retry
     * semantics; every other exception becomes a fixed status/size/request category.
     */
    public static String signalFor(Throwable failure) {
        if (failure instanceof LlmJsonParseException) {
            return LlmJsonParseException.SENTINEL + ": model reply was not valid JSON";
        }
        if (failure instanceof Player2APIService.InvalidTextResponseException shapeFailure) {
            return Player2APIService.InvalidTextResponseException.SENTINEL + ": "
                    + shapeFailure.failure().name();
        }

        HttpApiException httpFailure = findCause(failure, HttpApiException.class);
        if (httpFailure != null) {
            return PREFIX + httpFailure.getFailureKind().code();
        }
        if (findCause(failure, HTTPUtils.ResponseBodyLimitException.class) != null) {
            return PREFIX + Kind.RESPONSE_TOO_LARGE.code;
        }
        return PREFIX + Kind.REQUEST_FAILED.code;
    }

    static boolean isFailureSignal(String signal) {
        return kindFor(signal) != null;
    }

    static String modelFeedback(String signal) {
        Kind kind = kindFor(signal);
        if (kind == null) {
            kind = Kind.REQUEST_FAILED;
        }
        return "Player2 request failed because " + kind.detail
                + ". No model response was received; do not claim success."
                + " Resolve the issue and try again when appropriate.";
    }

    static String kindCode(String signal) {
        Kind kind = kindFor(signal);
        return kind == null ? Kind.REQUEST_FAILED.code : kind.code;
    }

    private static Kind kindFor(String signal) {
        if (signal == null || !signal.startsWith(PREFIX)) {
            return null;
        }
        String code = signal.substring(PREFIX.length());
        for (Kind kind : Kind.values()) {
            if (kind.code.equals(code)) {
                return kind;
            }
        }
        return null;
    }

    private static <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 4; depth++, current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }
}
