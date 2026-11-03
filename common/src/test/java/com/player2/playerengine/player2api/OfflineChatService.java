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
import java.util.ArrayList;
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
    private final List<String> endpoints = new ArrayList<>();
    /** The routing each captured chat completion was sent with, in order (may contain {@code null}). */
    final List<ChatRequestRouting> chatRoutings = new ArrayList<>();
    @Nullable BudgetThresholds thresholdsOverride;
    @Nullable Path worldRoot;

    OfflineChatService(Player2PayerResolution.ApiBillingContext billing) {
        super(null, "selftest-client");
        this.billing = billing;
    }

    /** A stored-token payer with a known owner UUID (so the payer's settings can be located without a server). */
    static OfflineChatService storedTokenPayer(UUID ownerUuid) {
        return new OfflineChatService(new Player2PayerResolution.ApiBillingContext(null, "stored-user", ownerUuid));
    }

    @Override
    public Player2PayerResolution.ApiBillingContext billingOrFallback() {
        return billing;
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
        endpoints.add(method + " " + endpoint);
        if ("POST".equals(method) && CHAT.equals(endpoint)) {
            chatRoutings.add(routing);
            JsonObject content = new JsonObject();
            content.addProperty("role", "assistant");
            content.addProperty("content", "ok");
            JsonObject choice = new JsonObject();
            choice.add("message", content);
            JsonArray choices = new JsonArray();
            choices.add(choice);
            Map<String, JsonElement> response = new LinkedHashMap<>();
            response.put("choices", choices);
            response.put("model", new JsonPrimitive("selftest-model"));
            return response;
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
