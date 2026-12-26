package com.player2.playerengine.player2api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.Player2Feature;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

/**
 * A {@link Player2APIService} whose only outbound path is the captured {@code dispatch} seam: no transport, no
 * token, no socket. Chat completions get a canned reply; every other endpoint fails as if offline. Shared by the
 * Workstream D self-tests in this package.
 */
final class OfflineChatService extends Player2APIService {
    static final String CHAT = "/v1/chat/completions";

    private final Player2PayerResolution.ApiBillingContext billing;
    private final List<String> endpoints = new CopyOnWriteArrayList<>();
    /** The routing each captured chat completion was sent with, in order (may contain {@code null}). */
    final List<ChatRequestRouting> chatRoutings = new CopyOnWriteArrayList<>();
    record CapturedRequest(String method, String endpoint, JsonObject body,
            ChatRequestRouting routing, Player2PayerResolution.ApiBillingContext billing) {}
    final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();

    /** A held response is bounded even when a test aborts before releasing it. */
    static final class Reply implements AutoCloseable {
        final String content;
        final Exception failure;
        final CountDownLatch release;
        final CountDownLatch captured = new CountDownLatch(1);
        Reply(String content, Exception failure, boolean held) {
            this.content = content;
            this.failure = failure;
            this.release = new CountDownLatch(held ? 1 : 0);
        }
        void awaitCaptured() throws InterruptedException {
            // Round 5: her own decision's call 2 follows call 1's commit on the server thread; let it run meanwhile.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!captured.await(2, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() > deadline) throw new AssertionError("scripted reply was not requested");
                AutonomyFixture.drainWhileWaiting();
            }
        }
        @Override public void close() { release.countDown(); }
    }

    Reply script(String content, boolean held) {
        Reply reply = new Reply(content, null, held);
        replies.add(reply);
        return reply;
    }

    void scriptFailure(Exception failure) {
        replies.add(new Reply(null, failure, false));
    }

    /** A failure that is held like a held reply: the request is in flight until it is closed. */
    Reply scriptFailure(Exception failure, boolean held) {
        Reply reply = new Reply(null, failure, held);
        replies.add(reply);
        return reply;
    }
    @Nullable BudgetThresholds thresholdsOverride;
    /** The payer's balance; null leaves {@code /v1/joules} offline like every other endpoint. */
    @Nullable Long joules;
    @Nullable Path worldRoot;
    boolean followActiveBilling;
    /** Answers a request by its body, before any scripted reply; null leaves it to the script. */
    volatile java.util.function.@Nullable Function<JsonObject, String> answers;
    /**
     * Round 5: her own decision asks first what she wants (call 1), then the step (call 2). With autoWant on, a test that
     * scripts one reply per own decision keeps working: call 1 is answered here, hidden from {@link #chatRequests},
     * when the next scripted reply has a command or a line (the step takes it); else the next reply is that turn's one
     * call and the want is "settled" (a held reply stays held, a failure fails). Tests of the two calls switch it off.
     */
    volatile boolean autoWant = true;
    static final String AUTO_WANT = "do what I planned next";
    static final String WANT_CHAT = CHAT + "#want";

    /** The request is call 1 of her own decision: its envelope's autonomy text is the want question. */
    static boolean isWantRequest(@Nullable JsonObject body) {
        try {
            var messages = body == null ? null : body.getAsJsonArray("messages");
            if (messages == null || messages.isEmpty()) return false;
            String content = messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
            if (!content.contains("\"autonomy\"")) return false;
            var envelope = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
            return envelope.has("autonomy")
                    && com.player2.playerengine.autonomy.AutonomyMessage.isWantQuestion(envelope.get("autonomy").getAsString());
        } catch (RuntimeException notAnEnvelope) {
            return false;
        }
    }

    /** A scripted reply that a step would act on: a command or a spoken line. */
    private static boolean stepReply(@Nullable String content) {
        try {
            var reply = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
            return reply.has("command") && !reply.get("command").getAsString().isBlank()
                    || reply.has("message") && !reply.get("message").getAsString().isBlank();
        } catch (RuntimeException notJson) {
            return false;
        }
    }

    private static Map<String, JsonElement> chatResponse(String text) {
        JsonObject content = new JsonObject();
        content.addProperty("role", "assistant");
        content.addProperty("content", text);
        JsonObject choice = new JsonObject();
        choice.add("message", content);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        Map<String, JsonElement> response = new LinkedHashMap<>();
        response.put("choices", choices);
        response.put("model", new JsonPrimitive("selftest-model"));
        return response;
    }

    /** Of a captured copy: the service whose requests and replies it shares. */
    private @Nullable OfflineChatService live;

    OfflineChatService(Player2PayerResolution.ApiBillingContext billing) {
        this(null, billing);
    }

    OfflineChatService(com.player2.playerengine.PlayerEngineController controller,
            Player2PayerResolution.ApiBillingContext billing) {
        super(controller, "selftest-client");
        this.billing = billing;
    }

    /** A stored-token payer with a known owner UUID (so the payer's settings can be located without a server). */
    static OfflineChatService storedTokenPayer(UUID ownerUuid) {
        return new OfflineChatService(new Player2PayerResolution.ApiBillingContext(null, "stored-user", ownerUuid));
    }

    @Override
    public Player2PayerResolution.ApiBillingContext billingOrFallback() {
        return followActiveBilling ? super.billingOrFallback() : billing;
    }

    /** The production copy would leave the offline seam. This one is billed like it and is captured with the original. */
    @Override
    Player2APIService captureBillingForBackgroundWork() {
        OfflineChatService captured = new OfflineChatService(getController(), billingOrFallback());
        captured.live = live == null ? this : live;
        captured.followActiveBilling = true;
        captured.setActiveBillingContext(billingOrFallback());
        captured.thresholdsOverride = thresholdsOverride;
        captured.worldRoot = worldRoot;
        return captured;
    }

    @Override
    public void trySendHeartbeat() {
        // A controller-tick fixture has no loader/token store. Heartbeats bypass dispatch in production,
        // so they must be inert in this opt-in fixture mode to retain the no-network guarantee.
        if (!followActiveBilling) super.trySendHeartbeat();
    }

    @Override
    BudgetThresholds resolveThresholds(MinecraftServer server, Player2PayerResolution.ApiBillingContext captured) {
        return thresholdsOverride != null ? thresholdsOverride : super.resolveThresholds(server, captured);
    }

    @Override
    @Nullable Path settingsWorldRoot(Player2PayerResolution.ApiBillingContext captured) {
        return worldRoot;
    }

    @Override
    Map<String, JsonElement> dispatch(Player2PayerResolution.ApiBillingContext captured, String method,
            String endpoint, JsonObject body, @Nullable ChatRequestRouting routing) throws Exception {
        if (live != null) {
            // The summary of a long history is captured too. It is no part of a script, so it finds no network.
            if (Thread.currentThread().getName().equals("playerengine-history-summary")) {
                throw new IOException("offline self-test: no network for the history summary");
            }
            return live.dispatch(captured, method, endpoint, body, routing);
        }
        boolean want = autoWant && "POST".equals(method) && CHAT.equals(endpoint) && isWantRequest(body);
        if (want) {
            var byBody = answers;
            String answer = byBody == null ? null : byBody.apply(body);
            Reply next = answer != null ? new Reply(answer, null, false) : replies.peek();
            if (next != null && next.failure == null && stepReply(next.content)) {
                endpoints.add(method + " " + WANT_CHAT);
                requests.add(new CapturedRequest(method, WANT_CHAT, body == null ? null : body.deepCopy(), routing, captured));
                return chatResponse("{\"want\":\"" + AUTO_WANT + "\"}");
            }
        }
        endpoints.add(method + " " + endpoint);
        requests.add(new CapturedRequest(method, endpoint, body == null ? null : body.deepCopy(), routing, captured));
        if ("POST".equals(method) && CHAT.equals(endpoint)) {
            chatRoutings.add(routing);
            var byBody = answers;
            String answer = byBody == null ? null : byBody.apply(body);
            Reply reply = answer == null ? replies.poll() : new Reply(answer, null, false);
            if (reply != null) {
                reply.captured.countDown();
                if (!reply.release.await(60, TimeUnit.SECONDS)) {
                    throw new AssertionError("held self-test reply timed out");
                }
                if (reply.failure != null) throw reply.failure;
            }
            if (want) return chatResponse("{\"want\":\"settled\"}");
            JsonObject content = new JsonObject();
            content.addProperty("role", "assistant");
            content.addProperty("content", reply == null ? "ok" : reply.content);
            JsonObject choice = new JsonObject();
            choice.add("message", content);
            JsonArray choices = new JsonArray();
            choices.add(choice);
            Map<String, JsonElement> response = new LinkedHashMap<>();
            response.put("choices", choices);
            response.put("model", new JsonPrimitive("selftest-model"));
            return response;
        }
        if (joules != null && "/v1/joules".equals(endpoint)) {
            return Map.of("joules", new JsonPrimitive(joules));
        }
        throw new IOException("offline self-test: no network for " + method + " " + endpoint);
    }

    /** Number of captured {@code POST /v1/chat/completions} requests (the Joules refresh is not counted). */
    int chatRequests() {
        return (int) endpoints.stream().filter(e -> ("POST " + CHAT).equals(e)).count();
    }

    boolean noProfileTraffic() {
        return endpoints.stream().noneMatch(e -> e.contains("ai_profiles"));
    }

    /** One chat completion through the service. The single place to update if the service signature changes. */
    Map<String, JsonElement> sendChat() throws Exception {
        JsonObject body = new JsonObject();
        JsonArray messages = new JsonArray();
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", "hello");
        messages.add(message);
        body.add("messages", messages);
        return sendChatCompletionRequest(body, AiTaskClass.SUMMARIZATION, Player2Feature.SUMMARIES_AND_LABELS);
    }

    /** The failure message of one chat completion, or {@code null} when it was sent. */
    @Nullable String sendChatExpectingFailure() {
        try {
            sendChat();
        } catch (Exception e) {
            return e.getMessage();
        }
        return null;
    }
}
