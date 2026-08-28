package com.player2.playerengine.player2api.utils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Deterministic checks for bounded response reads and body-free HTTP failure classification. */
public final class HTTPUtilsSelfTest {
    private HTTPUtilsSelfTest() {
    }

    public static void runAll() {
        require("ok".equals(read("ok".getBytes(StandardCharsets.UTF_8), -1L)),
                "a small UTF-8 response must be read intact");
        expectLimit(() -> HTTPUtils.readBoundedBody(
                new ByteArrayInputStream(new byte[0]), HTTPUtils.MAX_RESPONSE_BODY_BYTES + 1L),
                "advertised byte length over the cap must fail before reading");
        expectLimit(() -> HTTPUtils.readBoundedBody(
                new ByteArrayInputStream(new byte[HTTPUtils.MAX_RESPONSE_BODY_BYTES + 1]), -1L),
                "streamed byte length over the cap must fail deterministically");
        expectLimit(() -> HTTPUtils.readBoundedBody(
                new ByteArrayInputStream("x".repeat(HTTPUtils.MAX_RESPONSE_BODY_CHARS + 1)
                        .getBytes(StandardCharsets.UTF_8)), -1L),
                "decoded character length over the cap must fail deterministically");

        String secret = "raw-http-body-secret";
        HttpApiException pending = HttpApiException.fromResponse(
                400, "{\"error\":\"authorization_pending\",\"detail\":\"" + secret + "\"}");
        require(pending.isAuthorizationPending(), "OAuth pending must remain a typed discriminator");
        require(pending.getFailureKind() == HttpApiException.FailureKind.BAD_REQUEST,
                "HTTP 400 must retain only its curated status classification");
        require(!pending.getMessage().contains(secret) && !pending.getMessage().contains("Body:"),
                "HTTP error bodies must never be retained in exception messages");

        HttpApiException server = HttpApiException.fromResponse(500, secret);
        require(server.getFailureKind() == HttpApiException.FailureKind.SERVER_ERROR,
                "HTTP 5xx must classify as a server failure");
        require(!server.getMessage().contains(secret),
                "server error classification must discard the raw body");
    }

    private static String read(byte[] body, long advertisedLength) {
        try {
            return HTTPUtils.readBoundedBody(new ByteArrayInputStream(body), advertisedLength);
        } catch (IOException failure) {
            throw new AssertionError("small bounded response unexpectedly failed", failure);
        }
    }

    private static void expectLimit(IoAction action, String message) {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (HTTPUtils.ResponseBodyLimitException expected) {
            // expected
        } catch (Exception failure) {
            throw new AssertionError("oversize response must use the typed limit failure", failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws Exception;
    }
}
