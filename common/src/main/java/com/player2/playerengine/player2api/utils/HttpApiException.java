package com.player2.playerengine.player2api.utils;

import org.jetbrains.annotations.Nullable;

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
        UNEXPECTED_STATUS("unexpected_status", "the service returned an unexpected HTTP status"),
        /** Bounded decision sends only ({@link #forBoundedSend}); chat keeps {@link #UNEXPECTED_STATUS} for 415. */
        UNSUPPORTED_MEDIA_TYPE("unsupported_media_type", "the request format was not accepted"),
        /** Bounded decision sends only; chat keeps {@link #SERVER_ERROR} for 503. */
        SERVICE_BUSY("service_busy", "the service is busy"),
        /** Bounded decision sends only: a 400 whose bounded error body names a decision model id ({@code jev-}). */
        MODEL_REJECTED("model_rejected", "the requested model was not accepted");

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
    private final @Nullable Integer retryAfterSeconds;

    /**
     * Compatibility constructor. The supplied message is inspected only for the OAuth polling
     * discriminator and is never retained or exposed; callers must not rely on arbitrary response text.
     */
    public HttpApiException(String message, int statusCode) {
        this(statusCode, statusCode == 400 && containsAuthorizationPending(message));
    }

    private HttpApiException(int statusCode, boolean authorizationPending) {
        this(statusCode, classify(statusCode), authorizationPending, null);
    }

    private HttpApiException(int statusCode, FailureKind failureKind, boolean authorizationPending,
            @Nullable Integer retryAfterSeconds) {
        super("Player2 HTTP request failed: " + failureKind.detail() + " (HTTP " + statusCode + ")");
        this.statusCode = statusCode;
        this.failureKind = failureKind;
        this.authorizationPending = authorizationPending;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /**
     * Failure of a bounded decision send ({@code HTTPUtils#sendBoundedPost} only). Uses
     * {@link #classifyBoundedSend}; the bounded error body is inspected only for the model discriminator and is
     * discarded. {@code retryAfterSeconds} is the parsed {@code Retry-After} header, or null.
     */
    public static HttpApiException forBoundedSend(int statusCode, @Nullable String boundedErrorBody,
            @Nullable Integer retryAfterSeconds) {
        return new HttpApiException(statusCode, classifyBoundedSend(statusCode, boundedErrorBody), false,
                retryAfterSeconds);
    }

    /**
     * The decision-send classification: {@link #classify} plus 415 {@code unsupported_media_type}, 503
     * {@code service_busy} and a 400 naming a decision model id {@code model_rejected} (any other 400, including
     * one that only says "model", stays {@code bad_request}: plan §3.7 rejected format). The shared {@link #classify}
     * stays unchanged so chat failure signals keep their existing codes.
     */
    public static FailureKind classifyBoundedSend(int statusCode, @Nullable String boundedErrorBody) {
        return switch (statusCode) {
            case 400 -> namesModel(boundedErrorBody) ? FailureKind.MODEL_REJECTED : FailureKind.BAD_REQUEST;
            case 415 -> FailureKind.UNSUPPORTED_MEDIA_TYPE;
            case 503 -> FailureKind.SERVICE_BUSY;
            default -> classify(statusCode);
        };
    }

    /** The kind whose {@link FailureKind#code()} equals {@code code}, or null (relay replies are allowlisted). */
    public static @Nullable FailureKind kindForCode(@Nullable String code) {
        if (code == null) {
            return null;
        }
        for (FailureKind kind : FailureKind.values()) {
            if (kind.code().equals(code)) {
                return kind;
            }
        }
        return null;
    }

    private static boolean namesModel(@Nullable String body) {
        // Bounded (8 KiB) body, used only as a discriminator and never retained or exposed. Every requested decision
        // model id is a "jev-" id (allowlist), so this matches the requested id; the bare word "model" does not.
        if (body == null) {
            return false;
        }
        return body.toLowerCase(java.util.Locale.ROOT).contains("jev-");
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

    /** Parsed {@code Retry-After} seconds of a bounded decision send; null otherwise or when absent. */
    public @Nullable Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** True only for the bounded OAuth device-flow pending state used by the polling loop. */
    public boolean isAuthorizationPending() {
        return authorizationPending;
    }
}
