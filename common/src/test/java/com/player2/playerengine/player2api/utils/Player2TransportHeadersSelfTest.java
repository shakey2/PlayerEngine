package com.player2.playerengine.player2api.utils;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.player2.playerengine.memory.budget.MemoryLlmClient;
import com.player2.playerengine.modintelligence.enrich.ModIntelligenceEnrichmentClient;
import com.player2.playerengine.modintelligence.enrich.ModelBlacklist;
import com.player2.playerengine.player2api.AiTaskClass;
import com.player2.playerengine.player2api.ConversationHistory;
import com.player2.playerengine.player2api.LogEgressGuard;
import com.player2.playerengine.player2api.OfflineWorldFixtures;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.Player2APIService;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.Player2ProxyClientHandler;
import com.player2.playerengine.player2api.Player2ProxyRequestCodec;
import com.player2.playerengine.player2api.Player2ResponseModelLogger;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.config.RoutingSelfTestSupport;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver;
import com.player2.playerengine.player2api.routing.ModelSuggestionStore;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.learning.DeepCheckRephraseService;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Workstream A transport proof (validation matrix row 3): every send path this class can drive without the
 * service callers goes through {@link Player2HTTPUtils#transport()} with a fake transport, and the exact
 * header set, 402 account-switch resend, endpoint guard, concurrency and self-test refusal hold. No Player2
 * app, API or paid service is contacted; the wire smoke test uses a loopback server on 127.0.0.1:0.
 *
 * <p>Workstream B cases (plan C8-C15), in an isolated PlayerEngine root with the built-in presets loaded: the
 * memory client (C9-C14, stored-token owner) and the mod-knowledge client (C15) send {@code long-term-memory} /
 * {@code mod-knowledge} with the resolver's pick, the ingestion timeout, the owner's stored token and the capped
 * {@code json_object} body; the deep check (C8) goes through the real service path as {@code finding-actions};
 * and 2 threads x 50 requests with alternating features through ONE service never mix headers.
 *
 * <p>Routing off: with {@code modelRouting} false in the payer's settings file, the chat, memory and mod-knowledge
 * clients, the 402 resend and the client relay send {@code player2-resource} without
 * {@code player2-suggested-model}, under both payer modes, for an online payer and for saved sign-ins.
 */
public final class Player2TransportHeadersSelfTest {
    private static final String CHAT = Player2HTTPUtils.CHAT_COMPLETIONS_ENDPOINT;
    private static final String GAME_KEY = "test-game-key";
    private static final Set<String> BASE_HEADERS = Set.of("player2-game-key", "Authorization");
    private static final Set<String> ROUTED_HEADERS = Set.of("player2-game-key", "Authorization",
            "player2-resource", "player2-suggested-model");

    private Player2TransportHeadersSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty(Player2HTTPUtils.SELFTEST_OFFLINE_PROPERTY, "true");
        refusalWithoutFake();
        installAndRestore();
        onlinePayerHeaders();
        storedTokenHeaders();
        webApiFallbackHeaders();
        clientProxyHeaders();
        clientProxyDropsRoutingOnNonChat();
        accountSwitchUsesNonPatronSuggestion();
        accountSwitchKeepsNullAndFeatureOnlyRoutings();
        sameToken402IsInsufficientJoules();
        unauthorizedUnchanged();
        routingOnNonChatIsRejected();
        nonChatWithoutRoutingHasNoRoutingHeaders();
        concurrentRequestsNeverCross();
        wireSmokeTest();
        // The mod-knowledge client loads PlayerEngine (model blacklist check), which needs the game bootstrap;
        // Bootstrap redirects System.out, so keep the console stream for the PASS line.
        java.io.PrintStream console = System.out;
        RoutingSelfTestSupport.bootstrap();
        System.setOut(console);
        RoutingSelfTestSupport.withIsolatedRoot(() -> {
            require(ModelSuggestionStore.reload().state() == ModelSuggestionStore.State.READY,
                    "built-in presets must load in the isolated root");
            memoryCompletionsCarryLongTermMemory();
            modKnowledgeCompletionCarriesModKnowledge();
            enrichmentModelChecksUseOnlyTheReplyModel();
            backgroundClientsRefuseWithoutFake();
            deepCheckCarriesFindingActions();
            concurrentRequestsThroughOneService();
        });
        for (Player2PayerMode mode : Player2PayerMode.values()) {
            RoutingSelfTestSupport.withIsolatedRoot(() -> {
                require(ModelSuggestionStore.reload().state() == ModelSuggestionStore.State.READY,
                        "built-in presets must load in the isolated root");
                routingOffSendsNoSuggestion(mode);
            });
        }
        System.out.println("Player2TransportHeadersSelfTest: PASS");
    }

    // ---------------------------------------------------------------- refusal

    private static void refusalWithoutFake() {
        require(Boolean.getBoolean(Player2HTTPUtils.SELFTEST_OFFLINE_PROPERTY), "offline property must be set");
        TokenSubject subject = subject("Refused");
        ChatRequestRouting routing = routing(Player2Feature.DOING_TASKS, "model_a", "model_b");

        expectRefusal(() -> Player2HTTPUtils.sendAs(subject, GAME_KEY, CHAT, "POST", chatBody("x"),
                Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "sendAs routed");
        expectRefusal(() -> Player2HTTPUtils.sendAs(subject, GAME_KEY, "/v1/joules", "GET", null,
                Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, null), "sendAs unrouted");
        expectRefusal(() -> Player2HTTPUtils.sendRequestWithStoredToken("Owner", GAME_KEY, CHAT, "POST",
                chatBody("x"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "stored token routed");
        expectRefusal(() -> Player2HTTPUtils.sendRequestWithStoredToken("Owner", GAME_KEY, "/v1/joules", "GET",
                null, Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS), "stored token compatibility overload");
        expectRefusal(() -> Player2HTTPUtils.transport().baseUrl(), "base URL (discovery)");

        Player2ProxyRequestCodec.ProxyRequest request = new Player2ProxyRequestCodec.ProxyRequest("req-refused",
                GAME_KEY, "POST", CHAT, chatBody("x").toString().getBytes(StandardCharsets.UTF_8),
                Optional.of(routing));
        Player2ProxyClientHandler.Outcome outcome = Player2ProxyClientHandler.execute(request, subject);
        require(!outcome.success(), "proxy handler must turn the refusal into success=false");
        require(Player2HTTPUtils.SELFTEST_REFUSAL.equals(outcome.payloadText()),
                "proxy handler refusal message must be the short fixed refusal, got " + outcome.payloadText());
        require(outcome.payloadText().length() <= 256, "proxy failure message must be bounded");
    }

    private static void installAndRestore() {
        FakeTransport a = new FakeTransport();
        FakeTransport b = new FakeTransport();
        try (Player2HTTPUtils.TestTransportInstall first = Player2HTTPUtils.installTestTransport(a)) {
            require(Player2HTTPUtils.transport() == a, "installed fake must be the transport");
            Player2HTTPUtils.TestTransportInstall second = Player2HTTPUtils.installTestTransport(b);
            require(Player2HTTPUtils.transport() == b, "second fake must win while installed");
            second.close();
            require(Player2HTTPUtils.transport() == a, "closing restores the previous fake");
            second.close();
            require(Player2HTTPUtils.transport() == a, "closing twice is a no-op");
        }
        expectRefusal(() -> Player2HTTPUtils.transport().token(subject("After"), GAME_KEY),
                "refusal returns after the last fake is closed");
    }

    // ---------------------------------------------------------------- the six paths (A's share)

    private static void onlinePayerHeaders() throws Exception {
        FakeTransport fake = new FakeTransport();
        ChatRequestRouting routing = routing(Player2Feature.CHAT_AND_PERSONALITY, "deepseek_v3_2", "glm_4_7");
        JsonObject body = chatBody("online");
        String bodyBefore = body.toString();
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            TokenSubject subject = subject("Online");
            Player2SendResult baseline = Player2HTTPUtils.sendAs(subject, GAME_KEY, CHAT, "POST", body,
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, null);
            Player2SendResult routed = Player2HTTPUtils.sendAs(subject, GAME_KEY, CHAT, "POST", body,
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            require(baseline.routingUsed() == null, "baseline routingUsed must be null");
            require(routed.routingUsed() == routing, "routingUsed must be the routing sent");
            require(fake.sends.size() == 2, "two sends expected");
            Captured base = fake.sends.get(0);
            Captured sent = fake.sends.get(1);
            requireHeaderNames(base, BASE_HEADERS, "online baseline");
            requireRouted(sent, routing, "token-Online", "online payer");
            require(sent.body.equals(base.body) && sent.body.equals(bodyBefore),
                    "routing must not change the body bytes");
            require(GAME_KEY.equals(base.headers.get("player2-game-key")), "baseline game key");
            require(CHAT.equals(sent.endpoint) && FakeTransport.BASE_URL.equals(sent.baseUrl),
                    "endpoint must be /v1/chat/completions on the transport base URL, no prefix");
            require("reply-model".equals(routed.response().get("model").getAsString()), "reply passes through");
        }
    }

    private static void storedTokenHeaders() throws Exception {
        FakeTransport fake = new FakeTransport();
        ChatRequestRouting routing = routing(Player2Feature.PLANNING_TASKS, "kimi_k2_6", null);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2SendResult result = Player2HTTPUtils.sendRequestWithStoredToken("Owner", GAME_KEY, CHAT, "POST",
                    chatBody("stored"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            require(result.routingUsed() == routing, "stored-token routingUsed");
            require(fake.sends.size() == 1, "stored token sends once");
            requireRouted(fake.sends.get(0), routing, "stored-Owner", "stored token");
            require(fake.storedTokenLookups.get() == 1 && fake.tokenLookups.get() == 0,
                    "stored token path must not use interactive auth");
        }
    }

    private static void webApiFallbackHeaders() throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.baseUrl = "https://api.player2.game";
        ChatRequestRouting routing = routing(Player2Feature.SUMMARIES_AND_LABELS, "deepseek_v3_2", null);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2HTTPUtils.sendAs(subject("Web"), GAME_KEY, CHAT, "POST", chatBody("web"),
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            Captured sent = fake.sends.get(0);
            requireRouted(sent, routing, "token-Web", "Web API fallback");
            require("https://api.player2.game".equals(sent.baseUrl) && CHAT.equals(sent.endpoint),
                    "Web API fallback keeps the plain endpoint");
        }
    }

    private static void clientProxyHeaders() throws Exception {
        FakeTransport fake = new FakeTransport();
        ChatRequestRouting routing = routing(Player2Feature.FINDING_ACTIONS, "deepseek_v3_2", "glm_4_7");
        JsonObject body = chatBody("proxy");
        byte[] bodyBytes = body.toString().getBytes(StandardCharsets.UTF_8);
        FriendlyByteBuf wire = new FriendlyByteBuf(Unpooled.buffer());
        boolean trailer = Player2ProxyRequestCodec.encodeRequest(wire, new Player2ProxyRequestCodec.ProxyRequest(
                "req-1", GAME_KEY, "POST", CHAT, bodyBytes, Optional.of(routing)));
        require(trailer, "server must write the trailer for a routed chat request");
        Player2ProxyRequestCodec.ProxyRequest decoded = Player2ProxyRequestCodec.decodeRequest(wire);
        require(decoded.routing().isPresent() && decoded.routing().get().equals(routing),
                "client must decode the server's routing unchanged");
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2ProxyClientHandler.Outcome outcome = Player2ProxyClientHandler.execute(decoded, subject("Proxy"));
            require(outcome.success(), "proxy handler success");
            JsonObject reply = JsonParser.parseString(outcome.payloadText()).getAsJsonObject();
            require("reply-model".equals(reply.get("model").getAsString()), "proxy reply carries the reply model");
            Captured sent = fake.sends.get(0);
            requireRouted(sent, routing, "token-Proxy", "client proxy");
            require(sent.body.equals(body.toString()), "proxy body bytes unchanged");

            // A request from an old server (no trailer) runs exactly as before: no routing headers.
            FriendlyByteBuf legacy = new FriendlyByteBuf(Unpooled.buffer());
            legacy.writeUtf("req-2");
            legacy.writeUtf(GAME_KEY);
            legacy.writeUtf("POST");
            legacy.writeUtf(CHAT);
            legacy.writeByteArray(bodyBytes);
            Player2ProxyClientHandler.Outcome legacyOutcome = Player2ProxyClientHandler.execute(
                    Player2ProxyRequestCodec.decodeRequest(legacy), subject("Proxy"));
            require(legacyOutcome.success(), "legacy proxy request still succeeds");
            requireHeaderNames(fake.sends.get(1), BASE_HEADERS, "proxy without trailer");
        }
    }

    private static void clientProxyDropsRoutingOnNonChat() {
        FakeTransport fake = new FakeTransport();
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2ProxyRequestCodec.ProxyRequest request = new Player2ProxyRequestCodec.ProxyRequest("req-3",
                    GAME_KEY, "GET", "/v1/joules", new byte[0],
                    Optional.of(routing(Player2Feature.DOING_TASKS, "model_a", null)));
            Player2ProxyClientHandler.Outcome outcome = Player2ProxyClientHandler.execute(request, subject("P"));
            require(outcome.success(), "client drops routing on a non-chat request instead of failing");
            requireHeaderNames(fake.sends.get(0), BASE_HEADERS, "client non-chat");
        }
    }

    // ---------------------------------------------------------------- 402 / 401

    private static void accountSwitchUsesNonPatronSuggestion() throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.tokens = rotatingTokens("tok-1", "tok-2");
        fake.failures.add(new HttpApiException("insufficient credits", 402));
        ChatRequestRouting routing = routing(Player2Feature.DOING_TASKS, "patron_model", "free_model");
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2SendResult result = Player2HTTPUtils.sendAs(subject("Switch"), GAME_KEY, CHAT, "POST",
                    chatBody("402"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            require(fake.sends.size() == 2, "changed token resends exactly once");
            requireRouted(fake.sends.get(0), routing, "tok-1", "first attempt");
            Captured resend = fake.sends.get(1);
            requireHeaderNames(resend, ROUTED_HEADERS, "402 resend");
            require("doing-tasks".equals(resend.headers.get("player2-resource")), "resend keeps the feature key");
            require("free_model".equals(resend.headers.get("player2-suggested-model")),
                    "resend carries the non-patron suggestion");
            require("Bearer tok-2".equals(resend.headers.get("Authorization")), "resend carries the new token");
            require(fake.invalidations.get() == 1, "token invalidated once before re-auth");
            ChatRequestRouting used = result.routingUsed();
            require(used != null && "free_model".equals(used.suggestedModel()) && used.nonPatronSuggestion() == null,
                    "routingUsed is the resend's routing");
            String line = Player2ResponseModelLogger.formatResponseLine(result.response(), 7L,
                    Player2ResponseModelLogger.Transport.DIRECT, used);
            require(line.contains("model=reply-model") && line.contains("suggested=free_model")
                    && !line.contains("patron_model"), "success log names the non-patron suggestion: " + line);
        }
    }

    private static void accountSwitchKeepsNullAndFeatureOnlyRoutings() throws Exception {
        // Non-chat request: null routing stays null.
        resendKeeps(null, "/v1/joules", "GET", "NullNonChat");
        // Relayed chat request without a usable trailer: null routing on the chat endpoint stays null.
        resendKeeps(null, CHAT, "POST", "NullRelay");
        // Built-in data unavailable: feature-only routing stays feature-only.
        resendKeeps(ChatRequestRouting.of(Player2Feature.LONG_TERM_MEMORY, null, null), CHAT, "POST", "FeatureOnly");
        // A routing without a separate non-patron suggestion keeps its suggestion.
        resendKeeps(routing(Player2Feature.MOD_KNOWLEDGE, "same_model", null), CHAT, "POST", "SameModel");
    }

    private static void resendKeeps(ChatRequestRouting routing, String endpoint, String method, String name)
            throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.tokens = rotatingTokens("old", "new");
        fake.failures.add(new HttpApiException("insufficient credits", 402));
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2SendResult result = Player2HTTPUtils.sendAs(subject(name), GAME_KEY, endpoint, method,
                    "POST".equals(method) ? chatBody(name) : null, Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing);
            require(fake.sends.size() == 2, name + ": changed token resends once");
            Map<String, String> first = fake.sends.get(0).headers;
            Map<String, String> second = new LinkedHashMap<>(fake.sends.get(1).headers);
            require("Bearer new".equals(second.get("Authorization")), name + ": resend uses the new token");
            second.put("Authorization", first.get("Authorization"));
            require(first.equals(second), name + ": resend keeps exactly its original routing headers");
            require(java.util.Objects.equals(result.routingUsed(), routing), name + ": routingUsed unchanged");
        }
    }

    private static void sameToken402IsInsufficientJoules() {
        FakeTransport fake = new FakeTransport();
        fake.tokens = s -> "same";
        fake.failures.add(new HttpApiException("insufficient credits", 402));
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Exception failure = expectException(() -> Player2HTTPUtils.sendAs(subject("Broke"), GAME_KEY, CHAT,
                    "POST", chatBody("broke"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS,
                    routing(Player2Feature.CHAT_AND_PERSONALITY, "a_model", "b_model")), "same-token 402");
            require("USER_ACTION_REQUIRED:insufficient_joules_402".equals(failure.getMessage()),
                    "same token keeps the insufficient-Joules path, got " + failure.getMessage());
            require(fake.sends.size() == 1, "same token never resends");
        }
    }

    private static void unauthorizedUnchanged() {
        FakeTransport fake = new FakeTransport();
        fake.failures.add(new HttpApiException("unauthorized", 401));
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Exception failure = expectException(() -> Player2HTTPUtils.sendAs(subject("Expired"), GAME_KEY, CHAT,
                    "POST", chatBody("401"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS,
                    routing(Player2Feature.CHAT_AND_PERSONALITY, "a_model", null)), "401");
            require("Token expired, re-authentication started.".equals(failure.getMessage()), "401 message unchanged");
            require(fake.sends.size() == 1 && fake.invalidations.get() == 1, "401 invalidates and never retries");
        }
    }

    // ---------------------------------------------------------------- guard

    private static void routingOnNonChatIsRejected() {
        FakeTransport fake = new FakeTransport();
        ChatRequestRouting routing = routing(Player2Feature.DOING_TASKS, "model_a", null);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            requireIae(() -> Player2HTTPUtils.sendAs(subject("G"), GAME_KEY, "/v1/joules", "GET", null,
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "sendAs non-chat");
            requireIae(() -> Player2HTTPUtils.sendAs(subject("G"), GAME_KEY, CHAT, "GET", null,
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "sendAs GET chat");
            requireIae(() -> Player2HTTPUtils.sendAs(subject("G"), GAME_KEY, "/v1/embeddings", "POST",
                    chatBody("e"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "sendAs embeddings");
            requireIae(() -> Player2HTTPUtils.sendRequestWithStoredToken("Owner", GAME_KEY, "/v1/joules", "GET",
                    null, Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, routing), "stored token non-chat");
            require(fake.operations() == 0, "the guard fires before any transport operation");
        }
    }

    private static void nonChatWithoutRoutingHasNoRoutingHeaders() throws Exception {
        FakeTransport fake = new FakeTransport();
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            Player2HTTPUtils.sendAs(subject("N"), GAME_KEY, "/v1/joules", "GET", null,
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, null);
            Player2HTTPUtils.sendRequestWithStoredToken("Owner", GAME_KEY, "/v1/embeddings", "POST", chatBody("e"),
                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, null);
            requireHeaderNames(fake.sends.get(0), BASE_HEADERS, "non-chat sendAs");
            requireHeaderNames(fake.sends.get(1), BASE_HEADERS, "non-chat stored token");
        }
    }

    // ---------------------------------------------------------------- concurrency

    private static void concurrentRequestsNeverCross() throws Exception {
        FakeTransport fake = new FakeTransport();
        Player2Feature[] features = {Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.DOING_TASKS};
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                final int thread = t;
                Thread worker = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 50; i++) {
                            Player2Feature feature = features[(thread + i) % 2];
                            JsonObject body = chatBody("marker");
                            body.addProperty("feature_marker", feature.key());
                            Player2HTTPUtils.sendAs(subject("C" + thread), GAME_KEY, CHAT, "POST", body,
                                    Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS,
                                    routing(feature, "model_" + feature.ordinal(), null));
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                threads.add(worker);
                worker.start();
            }
            start.countDown();
            for (Thread worker : threads) {
                worker.join();
            }
        }
        if (failure.get() != null) {
            throw new AssertionError("concurrent send failed", failure.get());
        }
        require(fake.sends.size() == 100, "2 threads x 50 requests captured, got " + fake.sends.size());
        for (Captured sent : fake.sends) {
            String marker = JsonParser.parseString(sent.body).getAsJsonObject().get("feature_marker").getAsString();
            Player2Feature feature = Player2Feature.fromKey(marker).orElseThrow();
            require(marker.equals(sent.headers.get("player2-resource")), "feature header matches its own body");
            require(("model_" + feature.ordinal()).equals(sent.headers.get("player2-suggested-model")),
                    "suggestion header matches its own body");
        }
    }

    // ---------------------------------------------------------------- workstream B callers

    private static Player2PayerResolution.ApiBillingContext storedTokenOwner(String name) {
        return new Player2PayerResolution.ApiBillingContext(null, name,
                UUID.nameUUIDFromBytes(("transport-owner-" + name).getBytes(StandardCharsets.UTF_8)));
    }

    /** The routing the resolver picks for a server-less stored-token payer with no Joules snapshot. */
    private static ChatRequestRouting expectedPick(Player2Feature feature,
            Player2PayerResolution.ApiBillingContext billing) {
        return ModelSuggestionResolver.resolve(feature,
                SuggestionContext.from(null, billing, null, Player2ServerConfigHolder.get())).routing();
    }

    /** The body the background clients must send: capped messages, request caps, then {@code json_object}. */
    private static String cappedJsonObjectBaseline(ConversationHistory history, String surface) {
        JsonObject body = new JsonObject();
        body.add("messages", LogEgressGuard.cappedMessages(history.getListJSON(), surface));
        LogEgressGuard.applyChatCompletionRequestCaps(body, surface);
        JsonObject responseFormat = new JsonObject();
        responseFormat.addProperty("type", "json_object");
        body.add("response_format", responseFormat);
        return body.toString();
    }

    private static void requireBackgroundSend(Captured sent, ChatRequestRouting expected, String token,
            String baselineBody, String label) {
        require(CHAT.equals(sent.endpoint) && "POST".equals(sent.method), label + ": POST /v1/chat/completions");
        require(sent.readTimeoutMs == HTTPUtils.INGESTION_READ_TIMEOUT_MS, label + ": ingestion read timeout");
        // The background clients send the server's heartbeat client id as the game key (unchanged).
        requireRouted(sent, expected, token, Player2ServerConfigHolder.get().getHeartbeatClientId(), label);
        require(baselineBody.equals(sent.body), label + ": capped json_object body unchanged by routing");
    }

    /** C9-C14: every memory completion, whatever task class its caller passes, is Long-Term Memory. */
    private static void memoryCompletionsCarryLongTermMemory() throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.replyContent = "{\"facts\":[]}";
        Player2PayerResolution.ApiBillingContext owner = storedTokenOwner("MemOwner");
        ChatRequestRouting expected = expectedPick(Player2Feature.LONG_TERM_MEMORY, owner);
        require("long-term-memory".equals(expected.featureKey()) && expected.suggestedModel() != null,
                "fixture: the memory pick has a suggestion");
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            for (AiTaskClass label : AiTaskClass.values()) {
                ConversationHistory history = new ConversationHistory("Extract durable facts as JSON.");
                history.addUserMessage("The owner keeps their diamonds in the north chest (" + label + ").", null);
                String reply = MemoryLlmClient.completeConversationToString(null, owner, history, label);
                require("{\"facts\":[]}".equals(reply), "memory reply content passes through");
                Captured sent = fake.sends.get(fake.sends.size() - 1);
                requireBackgroundSend(sent, expected, "stored-MemOwner",
                        cappedJsonObjectBaseline(history, "MemoryLlmClient.complete"), "memory " + label);
            }
        }
        require(fake.sends.size() == AiTaskClass.values().length && fake.tokenLookups.get() == 0,
                "one stored-token send per memory completion, no interactive auth");
    }

    /** C15: the public billing overload lets the test pass a stored-token payer. */
    private static void modKnowledgeCompletionCarriesModKnowledge() throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.replyContent = "{\"capabilities\":[]}";
        Player2PayerResolution.ApiBillingContext payer = storedTokenOwner("ModPayer");
        ChatRequestRouting expected = expectedPick(Player2Feature.MOD_KNOWLEDGE, payer);
        ConversationHistory history = new ConversationHistory("Describe the mod's items as JSON.");
        history.addUserMessage("Items: copper_wrench, brass_gear.", null);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            String reply = ModIntelligenceEnrichmentClient.complete(null, payer, history);
            require("{\"capabilities\":[]}".equals(reply), "enrichment reply content passes through");
        }
        require(fake.sends.size() == 1, "one mod-knowledge send");
        require("mod-knowledge".equals(expected.featureKey()), "fixture: mod-knowledge pick");
        requireBackgroundSend(fake.sends.get(0), expected, "stored-ModPayer",
                cappedJsonObjectBaseline(history, "ModIntelligenceEnrichmentClient.complete"), "mod knowledge");
    }

    /**
     * F6 / matrix row 5: the mod-knowledge model checks (blacklist, required model) run through the real enrichment
     * client and judge only the reply's own {@code model} field. The suggestion that was sent can neither satisfy
     * {@code model_missing} nor trigger or bypass {@code model_blacklisted}.
     */
    private static void enrichmentModelChecksUseOnlyTheReplyModel() throws Exception {
        Player2PayerResolution.ApiBillingContext payer = storedTokenOwner("ModelCheck");
        String suggested = expectedPick(Player2Feature.MOD_KNOWLEDGE, payer).suggestedModel();
        require(suggested != null, "fixture: the mod-knowledge pick carries a suggestion");
        String other = "unrelated_reply_model";
        require(!other.equals(suggested), "fixture: the reply model differs from the suggestion");
        long generation = 424242L;
        try {
            // model_missing: the blacklist is non-empty, so a reply without a model is refused. The request did carry
            // a suggestion header, which must not stand in for the reply's model.
            ModelBlacklist.setBatchSnapshot(generation, new ModelBlacklist.ModelBlacklistSnapshot(
                    Set.of("some_blocked_model"), true, null, true));
            FakeTransport missing = new FakeTransport();
            missing.replyContent = "{\"capabilities\":[]}";
            missing.replyModel = null;
            try (var ignored = Player2HTTPUtils.installTestTransport(missing)) {
                Exception e = expectException(() -> ModIntelligenceEnrichmentClient.complete(null, payer,
                        enrichmentHistory()), "model_missing");
                require(e instanceof IllegalStateException && "model_missing".equals(e.getMessage()),
                        "a reply without a model is model_missing, got " + e);
            }
            require(missing.sends.size() == 1
                            && suggested.equals(missing.sends.get(0).headers.get("player2-suggested-model")),
                    "model_missing: the request did carry the suggestion header");

            // model_blacklisted: the reply's model is blocked; the suggestion sent was a different, allowed model.
            ModelBlacklist.setBatchSnapshot(generation, new ModelBlacklist.ModelBlacklistSnapshot(
                    Set.of(other), true, null, true));
            FakeTransport blocked = new FakeTransport();
            blocked.replyContent = "{\"capabilities\":[]}";
            blocked.replyModel = other;
            try (var ignored = Player2HTTPUtils.installTestTransport(blocked)) {
                Exception e = expectException(() -> ModIntelligenceEnrichmentClient.complete(null, payer,
                        enrichmentHistory()), "model_blacklisted");
                require(e instanceof IllegalStateException && "model_blacklisted".equals(e.getMessage()),
                        "a blacklisted reply model is refused, got " + e);
            }
            require(blocked.sends.size() == 1
                            && suggested.equals(blocked.sends.get(0).headers.get("player2-suggested-model")),
                    "model_blacklisted: the request carried a different (allowed) suggestion");

            // The other direction: a blacklisted SUGGESTION does not fail a reply whose own model is allowed, so the
            // negative cases above are not vacuous.
            ModelBlacklist.setBatchSnapshot(generation, new ModelBlacklist.ModelBlacklistSnapshot(
                    Set.of(suggested), true, null, true));
            FakeTransport allowed = new FakeTransport();
            allowed.replyContent = "{\"capabilities\":[]}";
            allowed.replyModel = other;
            try (var ignored = Player2HTTPUtils.installTestTransport(allowed)) {
                String reply = ModIntelligenceEnrichmentClient.complete(null, payer, enrichmentHistory());
                require("{\"capabilities\":[]}".equals(reply), "an allowed reply model passes");
            }
            require(suggested.equals(allowed.sends.get(0).headers.get("player2-suggested-model")),
                    "the blacklisted suggestion was still the one sent");
        } finally {
            ModelBlacklist.clearBatchSnapshot(generation);
        }
    }

    private static ConversationHistory enrichmentHistory() {
        ConversationHistory history = new ConversationHistory("Describe the mod's items as JSON.");
        history.addUserMessage("Items: copper_wrench, brass_gear.", null);
        return history;
    }

    /**
     * Acceptance row 3 for the real background clients: with no fake transport the memory client and the enrichment
     * client reach the self-test refusal and nothing leaves. The refusal message surfacing (not a connect error)
     * is the proof: the refusing transport throws before any I/O, for token, base URL and send alike.
     */
    private static void backgroundClientsRefuseWithoutFake() {
        require(Boolean.getBoolean(Player2HTTPUtils.SELFTEST_OFFLINE_PROPERTY), "offline property must be set");
        Player2PayerResolution.ApiBillingContext owner = storedTokenOwner("RefusedMemory");
        ConversationHistory memoryHistory = new ConversationHistory("Extract durable facts as JSON.");
        memoryHistory.addUserMessage("The owner keeps their diamonds in the north chest.", null);
        Exception memory = expectException(() -> MemoryLlmClient.completeConversationToString(null, owner,
                memoryHistory, AiTaskClass.SUMMARIZATION), "memory client refusal");
        requireRefusalCause(memory, "memory client");

        Player2PayerResolution.ApiBillingContext payer = storedTokenOwner("RefusedEnrichment");
        Exception enrichment = expectException(() -> ModIntelligenceEnrichmentClient.complete(null, payer,
                enrichmentHistory()), "enrichment client refusal");
        requireRefusalCause(enrichment, "enrichment client");
    }

    private static void requireRefusalCause(Exception thrown, String label) {
        Throwable cause = thrown;
        while (cause != null && !(cause instanceof IllegalStateException
                && Player2HTTPUtils.SELFTEST_REFUSAL.equals(cause.getMessage()))) {
            cause = cause.getCause();
        }
        require(cause != null, label + ": expected the self-test refusal, got " + thrown);
    }

    /** A service billed to a stored-token payer; everything else (budget, Joules, resolver, dispatcher) is real. */
    private static Player2APIService storedTokenService(Player2PayerResolution.ApiBillingContext billing) {
        return new Player2APIService(null, GAME_KEY) {
            @Override
            public Player2PayerResolution.ApiBillingContext billingOrFallback() {
                return billing;
            }
        };
    }

    /** C8: the deep check is Finding Actions, through the real service, dispatcher and transport hook. */
    private static void deepCheckCarriesFindingActions() {
        FakeTransport fake = new FakeTransport();
        fake.replyContent = "not json";
        Player2PayerResolution.ApiBillingContext payer = storedTokenOwner("DeepOwner");
        ChatRequestRouting expected = expectedPick(Player2Feature.FINDING_ACTIONS, payer);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            DeepCheckRephraseService.runWithoutBudgetReserve(storedTokenService(payer), null,
                    "please craft me something useful", List.of(), ToolMetadataRegistry.create(List.of()),
                    new RetrievalConfidence(0.0, 0.0, 0.0, 0.0, true, true, RetrievalConfidence.REASON_EMPTY),
                    payer);
        }
        List<Captured> chats = fake.sends.stream().filter(c -> CHAT.equals(c.endpoint)).toList();
        require(chats.size() == 1, "one deep-check chat request, got " + chats.size());
        require("finding-actions".equals(expected.featureKey()), "fixture: finding-actions pick");
        requireRouted(chats.get(0), expected, "stored-DeepOwner", "deep check");
        for (Captured other : fake.sends) {
            if (!CHAT.equals(other.endpoint)) {
                requireHeaderNames(other, BASE_HEADERS, "non-chat send " + other.endpoint);
            }
        }
    }

    /** 2 threads x 50 requests with alternating features through ONE service: each header matches its body. */
    private static void concurrentRequestsThroughOneService() throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.replyContent = "ok";
        Player2PayerResolution.ApiBillingContext payer = storedTokenOwner("Shared");
        Player2APIService service = storedTokenService(payer);
        Player2Feature[] features = {Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.DOING_TASKS};
        Map<String, String> expectedSuggestion = new HashMap<>();
        for (Player2Feature feature : features) {
            expectedSuggestion.put(feature.key(), expectedPick(feature, payer).suggestedModel());
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                final int thread = t;
                Thread worker = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 50; i++) {
                            Player2Feature feature = features[(thread + i) % 2];
                            ConversationHistory history = new ConversationHistory("system");
                            history.addUserMessage("feature_marker=" + feature.key() + ";", null);
                            service.completeConversationToString(history, AiTaskClass.SUMMARIZATION, feature);
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                threads.add(worker);
                worker.start();
            }
            start.countDown();
            for (Thread worker : threads) {
                worker.join();
            }
        }
        if (failure.get() != null) {
            throw new AssertionError("concurrent service send failed", failure.get());
        }
        List<Captured> chats = fake.sends.stream().filter(c -> CHAT.equals(c.endpoint)).toList();
        require(chats.size() == 100, "2 threads x 50 chat requests captured, got " + chats.size());
        for (Captured sent : chats) {
            int at = sent.body.indexOf("feature_marker=");
            require(at >= 0, "body carries its marker");
            String marker = sent.body.substring(at + "feature_marker=".length(), sent.body.indexOf(';', at));
            require(marker.equals(sent.headers.get("player2-resource")), "feature header matches its own body");
            require(java.util.Objects.equals(expectedSuggestion.get(marker), sent.headers.get("player2-suggested-model")),
                    "suggestion header matches its own feature");
        }
    }

    // ---------------------------------------------------------------- routing off

    private static final Set<String> FEATURE_ONLY_HEADERS = Set.of("player2-game-key", "Authorization",
            "player2-resource");

    private static void routingOffSendsNoSuggestion(Player2PayerMode mode) throws Exception {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.copyCurrent();
        cfg.setPayerMode(mode);
        require(Player2ServerConfigHolder.setAndSaveChecked(cfg), "fixture: payer mode saved");
        java.nio.file.Path world = java.nio.file.Files.createTempDirectory("pe-transport-off-");
        try {
            UUID ownerId = UUID.randomUUID();
            List<net.minecraft.server.level.ServerPlayer> online = new ArrayList<>();
            net.minecraft.server.MinecraftServer server = OfflineWorldFixtures.server(world, online);
            net.minecraft.server.level.ServerPlayer player =
                    OfflineWorldFixtures.player(server, ownerId, "Switched" + mode.ordinal());
            online.add(player);
            var onlinePayer = new Player2PayerResolution.ApiBillingContext(player, null);
            var savedWithId = new Player2PayerResolution.ApiBillingContext(null, "Saved", ownerId);
            var savedByName = new Player2PayerResolution.ApiBillingContext(null, "Saved");
            var nameList = Player2NpcPersistencePaths.serverUsernameUuidCacheFile(world);
            java.nio.file.Files.createDirectories(nameList.getParent());
            java.nio.file.Files.writeString(nameList, "{\"byLowerName\":{\"saved\":\"" + ownerId + "\"}}");

            var settings = Player2NpcPersistencePaths.userSettingsFile(world, ownerId);
            java.nio.file.Files.createDirectories(settings.getParent());

            var payers = List.of(onlinePayer, savedWithId, savedByName);
            // Control: switched on, the same calls do carry a suggestion.
            java.nio.file.Files.writeString(settings, "{\"modelRouting\":true}");
            for (var billing : payers) {
                for (Captured sent : everyClient(server, billing)) {
                    requireHeaderNames(sent, ROUTED_HEADERS, mode + " routing on");
                }
            }

            java.nio.file.Files.writeString(settings, "{\"modelRouting\":false}");
            for (var billing : payers) {
                List<Captured> sends = everyClient(server, billing);
                for (Captured sent : sends) {
                    requireHeaderNames(sent, FEATURE_ONLY_HEADERS, mode + " routing off");
                }
                Set<String> features = sends.stream().map(c -> c.headers.get("player2-resource"))
                        .collect(java.util.stream.Collectors.toSet());
                require(features.equals(java.util.Arrays.stream(Player2Feature.values()).map(Player2Feature::key)
                        .collect(java.util.stream.Collectors.toSet())), "every feature keeps its key: " + features);
            }

            // Ownerless mod knowledge with players online bills the first of them.
            FakeTransport first = new FakeTransport();
            first.replyContent = "{}";
            try (var ignored = Player2HTTPUtils.installTestTransport(first)) {
                ModIntelligenceEnrichmentClient.complete(server, enrichmentHistory());
            }
            require(first.sends.size() == 1, "one ownerless mod-knowledge send");
            requireHeaderNames(first.sends.get(0), FEATURE_ONLY_HEADERS, mode + " first online player");

            routingOffResendAndRelay(world, onlinePayer);
        } finally {
            RoutingSelfTestSupport.deleteTree(world);
        }
    }

    /**
     * One chat completion per feature, then the memory and mod-knowledge clients, all billed to {@code payer}. An
     * online payer's chats go through the real service; a saved sign-in without a controller has no world there, so
     * its chats take the resolver and the stored-token send. Returns the chat completion sends.
     */
    private static List<Captured> everyClient(net.minecraft.server.MinecraftServer server,
            Player2PayerResolution.ApiBillingContext payer) throws Exception {
        FakeTransport fake = new FakeTransport();
        fake.replyContent = "{}";
        Player2APIService service = new Player2APIService(null, GAME_KEY) {
            @Override
            public Player2PayerResolution.ApiBillingContext billingOrFallback() {
                return payer;
            }
        };
        try (var ignored = Player2HTTPUtils.installTestTransport(fake)) {
            if (payer.onlinePayer() != null) {
                for (Player2Feature feature : Player2Feature.values()) {
                    ConversationHistory history = new ConversationHistory("system");
                    history.addUserMessage("hello", null);
                    service.completeConversationToString(history, AiTaskClass.SUMMARIZATION, feature);
                }
            } else {
                for (Player2Feature feature : Player2Feature.values()) {
                    Player2HTTPUtils.sendRequestWithStoredToken(payer.storedTokenUsername(), GAME_KEY, CHAT,
                            "POST", chatBody("saved"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS,
                            ModelSuggestionResolver.resolve(feature, SuggestionContext.from(
                                    server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT),
                                    payer, null, Player2ServerConfigHolder.get())).routing());
                }
            }
            ConversationHistory memory = new ConversationHistory("Extract durable facts as JSON.");
            memory.addUserMessage("The owner keeps their diamonds in the north chest.", null);
            MemoryLlmClient.complete(server, payer, memory);
            ModIntelligenceEnrichmentClient.complete(server, payer, enrichmentHistory());
        }
        List<Captured> chats = fake.sends.stream().filter(c -> CHAT.equals(c.endpoint)).toList();
        require(chats.size() == Player2Feature.values().length + 2, "one send per chat feature, memory and mod "
                + "knowledge, got " + chats.size());
        return chats;
    }

    /** The 402 account-switch resend and a request relayed through the player's computer. */
    private static void routingOffResendAndRelay(java.nio.file.Path world,
            Player2PayerResolution.ApiBillingContext onlinePayer) throws Exception {
        ChatRequestRouting off = ModelSuggestionResolver.resolve(Player2Feature.DOING_TASKS,
                SuggestionContext.from(world, onlinePayer, null, Player2ServerConfigHolder.get())).routing();
        FakeTransport resend = new FakeTransport();
        resend.tokens = rotatingTokens("off-1", "off-2");
        resend.failures.add(new HttpApiException("insufficient credits", 402));
        try (var ignored = Player2HTTPUtils.installTestTransport(resend)) {
            Player2HTTPUtils.sendAs(subject("OffSwitch" + UUID.randomUUID()), GAME_KEY, CHAT, "POST",
                    chatBody("402"), Player2HTTPUtils.DEFAULT_READ_TIMEOUT_MS, off);
        }
        require(resend.sends.size() == 2, "routing off: the account switch resends once");
        for (Captured sent : resend.sends) {
            requireHeaderNames(sent, FEATURE_ONLY_HEADERS, "routing off 402");
        }

        FriendlyByteBuf wire = new FriendlyByteBuf(Unpooled.buffer());
        Player2ProxyRequestCodec.encodeRequest(wire, new Player2ProxyRequestCodec.ProxyRequest("req-off", GAME_KEY,
                "POST", CHAT, chatBody("relay").toString().getBytes(StandardCharsets.UTF_8), Optional.of(off)));
        FakeTransport relay = new FakeTransport();
        try (var ignored = Player2HTTPUtils.installTestTransport(relay)) {
            require(Player2ProxyClientHandler.execute(Player2ProxyRequestCodec.decodeRequest(wire),
                    subject("OffRelay")).success(), "relayed request succeeds");
        }
        requireHeaderNames(relay.sends.get(0), FEATURE_ONLY_HEADERS, "routing off relay");
        require("doing-tasks".equals(relay.sends.get(0).headers.get("player2-resource")), "relay keeps the key");
    }

    // ---------------------------------------------------------------- wire

    private static void wireSmokeTest() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, String> seen = Collections.synchronizedMap(new HashMap<>());
        AtomicReference<String> seenBody = new AtomicReference<>();
        server.createContext("/", exchange -> {
            for (String name : List.of("player2-game-key", "Authorization", "player2-resource",
                    "player2-suggested-model")) {
                String value = exchange.getRequestHeaders().getFirst(name);
                if (value != null) {
                    seen.put(name, value);
                }
            }
            seen.put(":path", exchange.getRequestURI().getPath());
            try (InputStream in = exchange.getRequestBody()) {
                seenBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            byte[] reply = "{\"model\":\"loopback-model\",\"id\":\"chat-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        server.start();
        try {
            FakeTransport loopback = new FakeTransport() {
                @Override
                public Map<String, JsonElement> send(String baseUrl, String endpoint, String method, JsonObject body,
                        Map<String, String> headers, int readTimeoutMs) throws Exception {
                    record(baseUrl, endpoint, method, body, headers, readTimeoutMs);
                    return HTTPUtils.sendRequest(baseUrl, endpoint, method, body, headers, readTimeoutMs);
                }
            };
            loopback.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ChatRequestRouting routing = routing(Player2Feature.CHAT_AND_PERSONALITY, "deepseek_v3_2", null);
            JsonObject body = chatBody("wire");
            try (var ignored = Player2HTTPUtils.installTestTransport(loopback)) {
                Player2SendResult result = Player2HTTPUtils.sendAs(subject("Wire"), GAME_KEY, CHAT, "POST", body,
                        5_000, routing);
                require("loopback-model".equals(result.response().get("model").getAsString()), "loopback reply");
            }
            require(GAME_KEY.equals(seen.get("player2-game-key")), "wire: game key");
            require("Bearer token-Wire".equals(seen.get("Authorization")), "wire: Authorization");
            require("chat-and-personality".equals(seen.get("player2-resource")), "wire: resource header");
            require("deepseek_v3_2".equals(seen.get("player2-suggested-model")), "wire: suggestion header");
            require(CHAT.equals(seen.get(":path")), "wire: path");
            require(body.toString().equals(seenBody.get()), "wire: body bytes");
        } finally {
            server.stop(0);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static ChatRequestRouting routing(Player2Feature feature, String suggestion, String nonPatron) {
        return ChatRequestRouting.of(feature, suggestion, nonPatron);
    }

    private static TokenSubject subject(String name) {
        return new TokenSubject(UUID.nameUUIDFromBytes(("transport-test-" + name + "-" + System.nanoTime())
                .getBytes(StandardCharsets.UTF_8)), name, null);
    }

    private static JsonObject chatBody(String marker) {
        JsonObject body = new JsonObject();
        body.addProperty("marker", marker);
        body.add("messages", new com.google.gson.JsonArray());
        return body;
    }

    private static Function<TokenSubject, String> rotatingTokens(String first, String second) {
        AtomicInteger calls = new AtomicInteger();
        return s -> calls.getAndIncrement() == 0 ? first : second;
    }

    private static void requireRouted(Captured sent, ChatRequestRouting routing, String token, String label) {
        requireRouted(sent, routing, token, GAME_KEY, label);
    }

    private static void requireRouted(Captured sent, ChatRequestRouting routing, String token, String gameKey,
            String label) {
        requireHeaderNames(sent, routing.suggestedModel() == null
                ? Set.of("player2-game-key", "Authorization", "player2-resource") : ROUTED_HEADERS, label);
        require(gameKey.equals(sent.headers.get("player2-game-key")), label + ": game key");
        require(("Bearer " + token).equals(sent.headers.get("Authorization")), label + ": Authorization");
        require(routing.featureKey().equals(sent.headers.get("player2-resource")), label + ": resource");
        require(java.util.Objects.equals(routing.suggestedModel(), sent.headers.get("player2-suggested-model")),
                label + ": suggestion");
    }

    private static void requireHeaderNames(Captured sent, Set<String> expected, String label) {
        require(sent.headers.keySet().equals(expected),
                label + ": header set " + sent.headers.keySet() + " expected " + expected);
    }

    private interface ThrowingRunnable {
        Object run() throws Exception;
    }

    private static Exception expectException(ThrowingRunnable action, String label) {
        try {
            action.run();
        } catch (Exception e) {
            return e;
        }
        throw new AssertionError(label + ": expected an exception");
    }

    private static void expectRefusal(ThrowingRunnable action, String label) {
        Exception e = expectException(action, label);
        require(e instanceof IllegalStateException && Player2HTTPUtils.SELFTEST_REFUSAL.equals(e.getMessage()),
                label + ": expected the self-test refusal, got " + e);
    }

    private static void requireIae(ThrowingRunnable action, String label) {
        Exception e = expectException(action, label);
        require(e instanceof IllegalArgumentException, label + ": expected IllegalArgumentException, got " + e);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Captured(String baseUrl, String endpoint, String method, String body, Map<String, String> headers,
            int readTimeoutMs) {
    }

    /** Hands out tokens by subject, records every send, and never touches {@code subject.player()}. */
    private static class FakeTransport implements Player2Transport {
        static final String BASE_URL = "http://fake.player2.invalid";
        final List<Captured> sends = Collections.synchronizedList(new ArrayList<>());
        final Deque<HttpApiException> failures = new ArrayDeque<>();
        final AtomicInteger tokenLookups = new AtomicInteger();
        final AtomicInteger storedTokenLookups = new AtomicInteger();
        final AtomicInteger invalidations = new AtomicInteger();
        final AtomicInteger baseUrlReads = new AtomicInteger();
        volatile Function<TokenSubject, String> tokens = s -> "token-" + s.playerName();
        volatile String baseUrl = BASE_URL;
        /** When set, the reply also carries {@code choices[0].message.content} (for the service callers). */
        volatile String replyContent;
        /** The reply's own {@code model} field; {@code null} leaves the field out of the reply. */
        volatile String replyModel = "reply-model";

        int operations() {
            return sends.size() + tokenLookups.get() + storedTokenLookups.get() + invalidations.get()
                    + baseUrlReads.get();
        }

        @Override
        public String token(TokenSubject subject, String clientId) {
            tokenLookups.incrementAndGet();
            return tokens.apply(subject);
        }

        @Override
        public void invalidateToken(TokenSubject subject, String clientId) {
            invalidations.incrementAndGet();
        }

        @Override
        public String storedToken(String username, String clientId) {
            storedTokenLookups.incrementAndGet();
            return "stored-" + username;
        }

        @Override
        public String baseUrl() {
            baseUrlReads.incrementAndGet();
            return baseUrl;
        }

        void record(String baseUrl, String endpoint, String method, JsonObject body, Map<String, String> headers,
                int readTimeoutMs) {
            sends.add(new Captured(baseUrl, endpoint, method, body == null ? "" : body.toString(),
                    Map.copyOf(headers), readTimeoutMs));
        }

        @Override
        public Map<String, JsonElement> send(String baseUrl, String endpoint, String method, JsonObject body,
                Map<String, String> headers, int readTimeoutMs) throws Exception {
            record(baseUrl, endpoint, method, body, headers, readTimeoutMs);
            HttpApiException failure;
            synchronized (failures) {
                failure = failures.poll();
            }
            if (failure != null) {
                throw failure;
            }
            Map<String, JsonElement> reply = new HashMap<>();
            if (replyModel != null) {
                reply.put("model", new JsonPrimitive(replyModel));
            }
            reply.put("id", new JsonPrimitive("chat-" + sends.size()));
            if (replyContent != null) {
                JsonObject message = new JsonObject();
                message.addProperty("content", replyContent);
                JsonObject choice = new JsonObject();
                choice.add("message", message);
                com.google.gson.JsonArray choices = new com.google.gson.JsonArray();
                choices.add(choice);
                reply.put("choices", choices);
            }
            return reply;
        }
    }
}
