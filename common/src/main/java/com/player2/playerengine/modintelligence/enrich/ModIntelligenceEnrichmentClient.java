package com.player2.playerengine.modintelligence.enrich;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.JoulesCache;
import com.player2.playerengine.player2api.LogEgressGuard;
import com.player2.playerengine.player2api.Player2PayerResolution;
import com.player2.playerengine.player2api.Player2ResponseModelLogger;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import com.player2.playerengine.player2api.BudgetThresholdsResolver;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.player2api.utils.HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import com.player2.playerengine.player2api.utils.Player2SendResult;
import com.player2.playerengine.player2api.utils.TokenSubject;
import com.player2.playerengine.player2api.ConversationHistory;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.util.Map;

/**
 * Server-side enrichment HTTP client. Every completion carries {@link Player2Feature#MOD_KNOWLEDGE} and the
 * suggestion resolved from the billed player's settings, on the normal endpoint (no profile URL).
 */
public final class ModIntelligenceEnrichmentClient {
    private ModIntelligenceEnrichmentClient() {}

    public static boolean isBillingAvailable(MinecraftServer server) {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        return Player2PayerResolution.canBillServer(server, cfg.getHeartbeatClientId());
    }

    public static BudgetThresholds getBudgetThresholds(MinecraftServer server) {
        Player2PayerResolution.ApiBillingContext billing = resolveBilling(server);
        if (billing == null || billing.billingKey() == null) {
            return null;
        }
        return BudgetThresholdsResolver.resolve(server, billing);
    }

    public static boolean noBudgetLimitsConfigured(BudgetThresholds thresholds) {
        return thresholds.getSoftBudgetCallsPerWindow() == 0
                && thresholds.getHardBudgetCallsPerWindow() == 0
                && thresholds.getSoftJoulesThreshold() == 0
                && thresholds.getHardJoulesThreshold() == 0;
    }

    public static boolean wouldExceedHardBudget(MinecraftServer server) {
        Player2PayerResolution.ApiBillingContext billing = resolveBilling(server);
        if (billing.billingKey() == null) {
            return true;
        }
        BudgetThresholds thresholds = BudgetThresholdsResolver.resolve(server, billing);
        BudgetTracker.BudgetCheckResult call = BudgetTracker.peek(billing.billingKey(), thresholds);
        JoulesCache.JoulesSnapshot snap = JoulesCache.get(billing.billingKey()).orElse(null);
        BudgetTracker.BudgetCheckResult joules = JoulesCache.checkJoulesThreshold(snap, thresholds);
        return BudgetTracker.stricter(call, joules) == BudgetTracker.BudgetCheckResult.HARD_LIMIT;
    }

    public static String complete(MinecraftServer server, ConversationHistory history) throws Exception {
        return complete(server, resolveBilling(server), history);
    }

    /**
     * One mod-knowledge completion billed to {@code billing} (production passes {@link #resolveBilling}: the
     * earliest-joined online player, or a saved login). The billing is used for every payer step.
     */
    public static String complete(MinecraftServer server, Player2PayerResolution.ApiBillingContext billing,
            ConversationHistory history) throws Exception {
        if (billing == null || billing.billingKey() == null) {
            throw new IllegalStateException("billing_unavailable");
        }

        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        String clientId = cfg.getHeartbeatClientId();
        BudgetThresholds thresholds = BudgetThresholdsResolver.resolve(server, billing);

        BudgetTracker.BudgetCheckResult callResult =
                BudgetTracker.checkAndRecord(billing.billingKey(), thresholds);
        JoulesCache.JoulesSnapshot joulesSnap = JoulesCache.maybeRefresh(null, billing, thresholds);
        BudgetTracker.BudgetCheckResult joulesResult =
                JoulesCache.checkJoulesThreshold(joulesSnap, thresholds);
        if (BudgetTracker.stricter(callResult, joulesResult) == BudgetTracker.BudgetCheckResult.HARD_LIMIT) {
            throw new IllegalStateException("budget_hard_limit");
        }

        JsonObject requestBody = new JsonObject();
        // Egress gate (DESIGN.md §3): this is a SECOND /v1/chat/completions builder outside
        // Player2APIService, so it must apply the same whole-request cap or it would be a bypass.
        JsonArray messages = LogEgressGuard.cappedMessages(history.getListJSON(), "ModIntelligenceEnrichmentClient.complete");
        requestBody.add("messages", messages);
        LogEgressGuard.applyChatCompletionRequestCaps(requestBody, "ModIntelligenceEnrichmentClient.complete");
        JsonObject responseFormat = new JsonObject();
        responseFormat.addProperty("type", "json_object");
        requestBody.add("response_format", responseFormat);

        // Feature key + suggestion from the billed player's settings (the resolver's INFO line names that payer:
        // the online player's name or token:<username>) and the same Joules snapshot the budget check used.
        ChatRequestRouting routing = ModelSuggestionResolver.resolve(Player2Feature.MOD_KNOWLEDGE,
                SuggestionContext.from(worldRoot(server), billing, joulesSnap, thresholds)).routing();

        long completionStartedNanos = System.nanoTime();
        Player2SendResult sent = dispatchCompletion(billing, clientId, requestBody, routing);
        Map<String, JsonElement> response = sent.response();
        Player2ResponseModelLogger.logSuccessfulResponse("POST", "/v1/chat/completions", response,
                Player2ResponseModelLogger.elapsedMillisSince(completionStartedNanos),
                billing.useStoredToken() && billing.storedTokenUsername() != null
                        ? Player2ResponseModelLogger.Transport.STORED_TOKEN
                        : Player2ResponseModelLogger.Transport.DIRECT,
                sent.routingUsed());

        validateCompletionModel(server, response);

        if (response.containsKey("choices")) {
            var choices = response.get("choices").getAsJsonArray();
            if (!choices.isEmpty()) {
                var message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
                if (message != null && message.has("content")) {
                    return message.get("content").getAsString();
                }
            }
        }
        throw new IllegalStateException("invalid_response keys=" + response.keySet());
    }

    private static void validateCompletionModel(MinecraftServer server, Map<String, JsonElement> response) {
        if (ModIntelligenceSpendSafety.isModelBlacklistBypassed(server)) {
            return;
        }
        JsonElement modelElement = response.get("model");
        if (modelElement != null && modelElement.isJsonPrimitive()) {
            String modelName = modelElement.getAsString();
            if (ModelBlacklist.isBlacklisted(modelName)) {
                throw new IllegalStateException("model_blacklisted");
            }
            return;
        }
        if (ModelBlacklist.requireModelInResponse()) {
            throw new IllegalStateException("model_missing");
        }
        ModelBlacklist.logMissingModelOnce();
    }

    private static Player2PayerResolution.ApiBillingContext resolveBilling(MinecraftServer server) {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        return Player2PayerResolution.resolveForServer(server, cfg.getHeartbeatClientId());
    }

    /** The world root for the payer's {@code user-settings.json}; {@code null} without a server (defaults apply). */
    private static Path worldRoot(MinecraftServer server) {
        return server != null ? server.getWorldPath(LevelResource.ROOT) : null;
    }

    private static Player2SendResult dispatchCompletion(
            Player2PayerResolution.ApiBillingContext billing,
            String clientId,
            JsonObject requestBody,
            ChatRequestRouting routing) throws Exception {
        // Background ingestion: use the extended read timeout so slow local models can finish.
        // This is a production ceiling (not tied to the debug flag) — see HTTPUtils.INGESTION_READ_TIMEOUT_MS.
        if (billing.useStoredToken() && billing.storedTokenUsername() != null) {
            return Player2HTTPUtils.sendRequestWithStoredToken(
                    billing.storedTokenUsername(), clientId, "/v1/chat/completions", "POST", requestBody,
                    HTTPUtils.INGESTION_READ_TIMEOUT_MS, routing);
        }
        ServerPlayer payer = billing.onlinePayer();
        if (payer != null) {
            return Player2HTTPUtils.sendAs(
                    TokenSubject.of(payer), clientId, "/v1/chat/completions", "POST", requestBody,
                    HTTPUtils.INGESTION_READ_TIMEOUT_MS, routing);
        }
        throw new IllegalStateException("billing_unavailable");
    }
}
