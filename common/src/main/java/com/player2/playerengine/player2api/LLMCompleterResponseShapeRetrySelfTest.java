package com.player2.playerengine.player2api;

import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.utils.HttpApiException;
import java.io.IOException;
import java.util.Map;

/** Deterministic policy checks for bounded plain-text response-shape retries. */
public final class LLMCompleterResponseShapeRetrySelfTest {
    private LLMCompleterResponseShapeRetrySelfTest() {
    }

    public static void runAll() {
        require(LLMCompleter.MAX_RESPONSE_SHAPE_RETRIES == 2,
                "plain-text response-shape retry budget must remain exactly two retries");
        Throwable shapeFailure = responseShapeFailure();
        require(LLMCompleter.shouldRetryResponseShape(shapeFailure, 2),
                "a response-shape failure must consume the first retry budget slot");
        require(LLMCompleter.shouldRetryResponseShape(shapeFailure, 1),
                "a response-shape failure must consume the final retry budget slot");
        require(!LLMCompleter.shouldRetryResponseShape(shapeFailure, 0),
                "an exhausted response-shape retry budget must stop retrying");
        require(!LLMCompleter.shouldRetryResponseShape(new HttpApiException("secret-body", 500), 2),
                "HTTP failures must never enter the response-shape retry policy");
        require(!LLMCompleter.shouldRetryResponseShape(new IOException("transport detail"), 2),
                "transport failures must never enter the response-shape retry policy");
        require(!LLMCompleter.shouldRetryResponseShape(new IllegalStateException("other"), 2),
                "other failures must never enter the response-shape retry policy");
    }

    private static Throwable responseShapeFailure() {
        try {
            Player2APIService.extractTextResponse(
                    Map.of("choices", JsonParser.parseString("[]")), AiTaskClass.SUMMARIZATION);
            throw new AssertionError("expected a response-shape failure fixture");
        } catch (Player2APIService.InvalidTextResponseException failure) {
            return failure;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
