package com.player2.playerengine.player2api.utils;

import java.io.IOException;

public class HttpApiException extends IOException {
    /** Curated status classifications; response bodies are deliberately not retained. */
    public enum FailureKind {
        BAD_REQUEST("bad_request", "the request was rejected as invalid"),
        AUTHENTICATION_REQUIRED("authentication_required", "authentication is required"),
        INSUFFICIENT_CREDITS("insufficient_credits", "the account has insufficient Joules"),
        ACCESS_DENIED("access_denied", "access was denied"),
        ENDPOINT_NOT_FOUND("endpoint_not_found", "the requested endpoint was not found"),
        RATE_LIMITED("rate_limited", "the service is rate limited"),
        REQUEST_TOO_LARGE("request_too_large", "the request was too large"),
        REQUEST_TIMED_OUT("request_timed_out", "the request timed out"),
        SERVER_ERROR("server_error", "the Player2 service reported an internal error"),
        UNEXPECTED_STATUS("unexpected_status", "the service returned an unexpected HTTP status");

        private final String code;
        private final String detail;

        FailureKind(String code, String detail) {
            this.code = code;
            this.detail = detail;
        }

        public String code() {
            return code;
        }

        public String detail() {
            return detail;
        }
    }

    private final int statusCode;
    private final FailureKind failureKind;
    private final boolean authorizationPending;

    /**
     * Compatibility constructor. The supplied message is inspected only for the OAuth polling
     * discriminator and is never retained or exposed; callers must not rely on arbitrary response text.
     */
    public HttpApiException(String message, int statusCode) {
        this(statusCode, statusCode == 400 && containsAuthorizationPending(message));
    }

    private HttpApiException(int statusCode, boolean authorizationPending) {
        super("Player2 HTTP request failed: " + classify(statusCode).detail()
                + " (HTTP " + statusCode + ")");
        this.statusCode = statusCode;
        this.failureKind = classify(statusCode);
        this.authorizationPending = authorizationPending;
    }

    /** Builds a safe exception from a bounded error body; the body is discarded after classification. */
    public static HttpApiException fromResponse(int statusCode, String boundedErrorBody) {
        return new HttpApiException(statusCode,
                statusCode == 400 && containsAuthorizationPending(boundedErrorBody));
    }

    private static boolean containsAuthorizationPending(String body) {
        // The caller bounds the body before it reaches here. This is an internal OAuth state
        // discriminator, not a response-body detail exposed to a player, log, or model.
        return body != null && body.contains("authorization_pending");
    }

    private static FailureKind classify(int statusCode) {
        return switch (statusCode) {
            case 400 -> FailureKind.BAD_REQUEST;
            case 401 -> FailureKind.AUTHENTICATION_REQUIRED;
            case 402 -> FailureKind.INSUFFICIENT_CREDITS;
            case 403 -> FailureKind.ACCESS_DENIED;
            case 404 -> FailureKind.ENDPOINT_NOT_FOUND;
            case 408, 504 -> FailureKind.REQUEST_TIMED_OUT;
            case 413 -> FailureKind.REQUEST_TOO_LARGE;
            case 429 -> FailureKind.RATE_LIMITED;
            default -> statusCode >= 500 && statusCode <= 599
                    ? FailureKind.SERVER_ERROR
                    : FailureKind.UNEXPECTED_STATUS;
        };
    }

    public int getStatusCode() {
        return statusCode;
    }

    public FailureKind getFailureKind() {
        return failureKind;
    }

    /** True only for the bounded OAuth device-flow pending state used by the polling loop. */
    public boolean isAuthorizationPending() {
        return authorizationPending;
    }
}
