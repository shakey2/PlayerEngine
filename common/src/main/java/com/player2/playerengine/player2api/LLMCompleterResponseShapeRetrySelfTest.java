package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.utils.HttpApiException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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
        shapeRetriesResendTheSameFeature();
    }

    /** Each shape retry is a new request through the same builder lambda and keeps the caller's feature. */
    private static void shapeRetriesResendTheSameFeature() {
        List<Player2Feature> sentFeatures = new CopyOnWriteArrayList<>();
        Player2APIService service = new Player2APIService(null, "shape-retry-feature-self-test") {
            @Override
            Map<String, JsonElement> sendChatCompletionRequest(JsonObject body, AiTaskClass taskClass,
                    Player2Feature feature) {
                sentFeatures.add(feature);
                return sentFeatures.size() <= LLMCompleter.MAX_RESPONSE_SHAPE_RETRIES
                        ? Map.of("choices", JsonParser.parseString("[]"))
                        : Map.of("choices", JsonParser.parseString("[{\"message\":{\"content\":\"label\"}}]"));
            }
        };
        LLMCompleter completer = new LLMCompleter();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> reply = new AtomicReference<>();
        try {
            LLMCompleter.Submission submission = completer.processToString(service,
                    new ConversationHistory("Write a short label."), text -> {
                        reply.set(text);
                        done.countDown();
                    }, error -> done.countDown(), false, AiTaskClass.SUMMARIZATION,
                    Player2Feature.SUMMARIES_AND_LABELS);
            require(submission.accepted(), "the shape-retry fixture request must be accepted");
            require(done.await(10, TimeUnit.SECONDS), "the shape-retry fixture must finish");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the shape-retry fixture", interrupted);
        } finally {
            completer.shutdown();
        }
        require("label".equals(reply.get()), "the third attempt's reply must be delivered");
        require(sentFeatures.equals(List.of(Player2Feature.SUMMARIES_AND_LABELS,
                        Player2Feature.SUMMARIES_AND_LABELS, Player2Feature.SUMMARIES_AND_LABELS)),
                "the initial request and both shape retries must carry the same feature");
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
