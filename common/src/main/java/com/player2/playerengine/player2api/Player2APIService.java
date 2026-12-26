package com.player2.playerengine.player2api;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.executor.BudgetFallbackBehavior;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.executor.ChatSlotReservation;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.player2api.auth.TokenStorage;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.config.Player2PayerMode;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.decision.DecisionAttemptContext;
import com.player2.playerengine.player2api.decision.DecisionSendResult;
import com.player2.playerengine.player2api.manager.HeartbeatManager;
import com.player2.playerengine.player2api.network.TtsClientPreferenceStore;
import com.player2.playerengine.player2api.routing.ChatRequestRouting;
import com.player2.playerengine.player2api.routing.ModelSuggestionResolver;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.routing.SuggestionContext;
import com.player2.playerengine.player2api.routing.SuggestionPick;
import com.player2.playerengine.player2api.utils.Player2SendBound;
import com.player2.playerengine.player2api.utils.Utils;
import com.player2.playerengine.telemetry.record.TelemetryCallContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import dev.architectury.networking.NetworkManager;
import io.netty.buffer.Unpooled;
import net.minecraft.ChatFormatting;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;
import org.jetbrains.annotations.Nullable;

   public class Player2APIService {
   private static final Logger LOGGER = LogManager.getLogger();
   /** Chat-completion content is model-facing after extraction; keep it within the egress backstop. */
   public static final int MAX_CHAT_COMPLETION_CONTENT_CHARS = LogEgressGuard.MAX_MODEL_MESSAGE_CHARS;

   private String clientId;
   private PlayerEngineController controller;

   /** Effective billing for the current AI/conversation turn (set by {@link AgentConversationData#process}). */
   private volatile Player2PayerResolution.ApiBillingContext activeBillingContext;

   public Player2APIService(PlayerEngineController controller, String clientId) {
      this.clientId = clientId;
      this.controller = controller;
   }

   public String getClientId() {
      return clientId;
   }

   public PlayerEngineController getController() {
      return controller;
   }

   public void setActiveBillingContext(Player2PayerResolution.ApiBillingContext ctx) {
      this.activeBillingContext = ctx;
   }

   public Player2PayerResolution.ApiBillingContext billingOrFallback() {
      Player2PayerResolution.ApiBillingContext ctx = activeBillingContext;
      if (ctx != null) {
         return ctx;
      }
      return Player2PayerResolution.resolve(controller, null, clientId);
   }

   /** A queued background call must retain its originating payer when the next turn changes ours. */
   Player2APIService captureBillingForBackgroundWork() {
      Player2APIService captured = new Player2APIService(controller, clientId);
      captured.setActiveBillingContext(billingOrFallback());
      return captured;
   }

   /**
    * For a service that was captured a while ago: the same payer as they are now. A respawn or a rejoin gives a player a
    * new object, and a request through the old one would wait for its timeout. After the payer has left there is nobody
    * to bill, so the call fails at once and its caller goes on without a model. Server thread.
    */
   public Player2APIService withPresentPayer() {
      Player2PayerResolution.ApiBillingContext billing = billingOrFallback();
      ServerPlayer payer = billing == null ? null : billing.onlinePayer();
      MinecraftServer server = payer == null ? null : payer.getServer();
      if (server == null) {
         return this;
      }
      ServerPlayer present = server.getPlayerList().getPlayer(payer.getUUID());
      if (present == payer) {
         return this;
      }
      Player2APIService renewed = captureBillingForBackgroundWork();
      renewed.setActiveBillingContext(new Player2PayerResolution.ApiBillingContext(present, null));
      return renewed;
   }

   private Map<String, JsonElement> api(String method, String endpoint, JsonObject body) throws Exception {
      return dispatch(billingOrFallback(), method, endpoint, body, null);
   }

   /**
    * Seam: every Player2 send of this service for an already captured {@code billing}. Tests in this package
    * override it to capture the account, endpoint and routing without any network.
    */
   Map<String, JsonElement> dispatch(Player2PayerResolution.ApiBillingContext billing, String method,
         String endpoint, JsonObject body, @Nullable ChatRequestRouting routing) throws Exception {
      return Player2ApiDispatcher.route(controller, clientId, method, endpoint, body, billing, routing);
   }

   /** Seam: budget thresholds for the captured payer. */
   BudgetThresholds resolveThresholds(MinecraftServer server, Player2PayerResolution.ApiBillingContext billing) {
      return BudgetThresholdsResolver.resolve(server, billing);
   }

   /**
    * The thresholds the chat call of the same turn uses: the payer's server (as in
    * {@link #sendChatCompletionRequest}) through the overridable {@link #resolveThresholds} seam.
    */
   public final BudgetThresholds thresholdsFor(Player2PayerResolution.ApiBillingContext billing) {
      MinecraftServer server = billing != null && billing.onlinePayer() != null
            ? billing.onlinePayer().getServer() : null;
      return resolveThresholds(server, billing);
   }

   /**
    * One bounded {@code POST /v1/decisions} for the turn's captured {@code billing} (admission already ran, so
    * there is no budget prologue here, and no chat call is recorded). Never throws and never retries.
    */
   public DecisionSendResult requestDecision(Player2PayerResolution.ApiBillingContext billing, byte[] body,
         Player2SendBound bound, DecisionAttemptContext ctx) {
      return Player2ApiDispatcher.routeDecision(clientId, body, billing, bound, ctx);
   }

   /**
    * Seam: the world root that holds the payer's {@code owners/<uuid>/user-settings.json}: the payer's server
    * (online payer, else this controller's server) {@code getWorldPath(LevelResource.ROOT)}; {@code null} when
    * there is no server.
    */
   @Nullable Path settingsWorldRoot(Player2PayerResolution.ApiBillingContext billing) {
      MinecraftServer server = billing != null && billing.onlinePayer() != null
            ? billing.onlinePayer().getServer() : null;
      if (server == null && controller != null && controller.getPlayer() != null) {
         server = controller.getPlayer().level().getServer();
      }
      return server != null ? server.getWorldPath(LevelResource.ROOT) : null;
   }

   /**
    * Complete a conversation and parse the response JSON. {@code taskClass} shapes the body ({@code json_object}
    * for DECISION) and labels the logs; {@code feature} is the {@code player2-resource} key the request carries.
    */
   public JsonObject completeConversation(ConversationHistory conversationHistory, AiTaskClass taskClass,
         Player2Feature feature) throws Exception {
      return completeConversation(conversationHistory, taskClass, feature, null);
   }

   /**
    * As {@link #completeConversation(ConversationHistory, AiTaskClass, Player2Feature)}, with the command decision's
    * chat-slot reservation that the accepted request owns; its budget check consumes it. A null reservation sends
    * exactly as the plain overload.
    */
   public JsonObject completeConversation(ConversationHistory conversationHistory, AiTaskClass taskClass,
         Player2Feature feature, @Nullable ChatSlotReservation reservation) throws Exception {
      Objects.requireNonNull(feature, "feature");
      JsonObject requestBody = new JsonObject();
      JsonArray messagesArray = conversationHistory.getCappedMessages("Player2APIService.completeConversation");
      requestBody.add("messages", messagesArray);
      if (taskClass == AiTaskClass.DECISION) {
         requestJsonObject(requestBody);
      }
      LogEgressGuard.applyChatCompletionRequestCaps(requestBody, "Player2APIService.completeConversation");
      LOGGER.info("Player2 chat completion started taskClass={} messages={} responseMode=json",
            taskClass, messagesArray.size());
      Map<String, JsonElement> responseMap = reservation == null
            ? sendChatCompletionRequest(requestBody, taskClass, feature)
            : sendChatCompletionRequest(requestBody, taskClass, feature, reservation);
       String content = extractResponseContent(responseMap, taskClass, "json");
       JsonObject parsed = Utils.parseCleanedJson(content);
       LOGGER.info("Player2 chat completion finished taskClass={} responseMode=json outcome=success",
             taskClass);
       return parsed;
   }

   /**
    * Complete a conversation and return the raw text content. {@code taskClass} labels the logs;
    * {@code feature} is the {@code player2-resource} key the request carries.
    */
   public String completeConversationToString(ConversationHistory conversationHistory, AiTaskClass taskClass,
         Player2Feature feature) throws Exception {
      return completeConversationToString(conversationHistory, taskClass, feature, false);
   }

   /**
    * History compaction has a JSON contract; other text/SUMMARIZATION callers may require prose.
    * Always {@link Player2Feature#SUMMARIES_AND_LABELS}.
    */
   public String completeConversationSummaryToString(ConversationHistory conversationHistory) throws Exception {
      return completeConversationToString(conversationHistory, AiTaskClass.SUMMARIZATION,
            Player2Feature.SUMMARIES_AND_LABELS, true);
   }

   private String completeConversationToString(ConversationHistory conversationHistory, AiTaskClass taskClass,
         Player2Feature feature, boolean jsonObject) throws Exception {
      Objects.requireNonNull(feature, "feature");
      JsonObject requestBody = new JsonObject();
      JsonArray messagesArray = conversationHistory.getCappedMessages("Player2APIService.completeConversationToString");

      requestBody.add("messages", messagesArray);
      if (jsonObject) {
         requestJsonObject(requestBody);
      }
      LogEgressGuard.applyChatCompletionRequestCaps(requestBody, "Player2APIService.completeConversationToString");
      LOGGER.info("Player2 chat completion started taskClass={} messages={} responseMode=text",
            taskClass, messagesArray.size());
      Map<String, JsonElement> responseMap = sendChatCompletionRequest(requestBody, taskClass, feature);
       return extractTextResponse(responseMap, taskClass);
    }

   private static void requestJsonObject(JsonObject requestBody) {
      JsonObject responseFormat = new JsonObject();
      responseFormat.addProperty("type", "json_object");
      requestBody.add("response_format", responseFormat);
   }

   static String extractTextResponse(
         Map<String, JsonElement> responseMap,
         AiTaskClass taskClass
   ) throws InvalidTextResponseException {
      return extractResponseContent(responseMap, taskClass, "text");
   }

   private static String extractResponseContent(
         Map<String, JsonElement> responseMap,
         AiTaskClass taskClass,
         String responseMode
   ) throws InvalidTextResponseException {
      JsonElement choicesElement = responseMap == null ? null : responseMap.get("choices");
      if (choicesElement == null || !choicesElement.isJsonArray()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.MISSING_CHOICES);
      }
      JsonArray choices = choicesElement.getAsJsonArray();
      if (choices.size() == 0) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.EMPTY_CHOICES);
      }
      if (!choices.get(0).isJsonObject()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.INVALID_CHOICE);
      }
      JsonElement messageElement = choices.get(0).getAsJsonObject().get("message");
      if (messageElement == null) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.MISSING_MESSAGE);
      }
      if (!messageElement.isJsonObject()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.INVALID_MESSAGE);
      }
      JsonObject messageObject = messageElement.getAsJsonObject();
      JsonElement content = messageObject.get("content");
      if (content == null || content.isJsonNull()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.MISSING_CONTENT);
      }
      if (!content.isJsonPrimitive() || !content.getAsJsonPrimitive().isString()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.INVALID_CONTENT);
      }
      String contentText = content.getAsString();
      if (contentText.isEmpty()) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.EMPTY_CONTENT);
      }
      if (contentText.length() > MAX_CHAT_COMPLETION_CONTENT_CHARS) {
         throw invalidTextResponse(taskClass, responseMode, TextResponseFailure.CONTENT_TOO_LARGE);
      }
      LOGGER.info("Player2 chat completion content validated taskClass={} responseMode={} outcome=success",
            taskClass, responseMode);
      return contentText;
   }

   private static InvalidTextResponseException invalidTextResponse(
         AiTaskClass taskClass,
         String responseMode,
         TextResponseFailure failure
   ) {
      LOGGER.warn("Player2 chat completion finished taskClass={} responseMode={} outcome={}",
            taskClass, responseMode, failure);
      return new InvalidTextResponseException(failure);
   }

   public enum TextResponseFailure {
      MISSING_CHOICES,
      EMPTY_CHOICES,
      INVALID_CHOICE,
      MISSING_MESSAGE,
      INVALID_MESSAGE,
      MISSING_CONTENT,
      INVALID_CONTENT,
      EMPTY_CONTENT,
      CONTENT_TOO_LARGE
   }

   public static final class InvalidTextResponseException extends Exception {
      public static final String SENTINEL = "LLM_JSON_RESPONSE_SHAPE_FAILURE";

      private final TextResponseFailure failure;

      private InvalidTextResponseException(TextResponseFailure failure) {
         super(SENTINEL + ": " + failure.name());
         this.failure = failure;
      }

      public TextResponseFailure failure() {
         return this.failure;
      }
   }

   /** Local chat denial before dispatch. The budget guard owns the throttled player notice. */
   static final class BudgetDeniedException extends Exception {
      static final String SIGNAL = StopReason.BUDGET_HARD_LIMIT.name();

      private BudgetDeniedException(String reason) {
         super(SIGNAL + ":" + reason);
      }
   }

   /**
    * The one chat-completion send of this service. The billing is captured once, on the first line, and that same
    * context drives every payer step: thresholds, call count, the {@code /v1/joules} refresh (account and cache key),
    * the Joules check, the suggestion's patron column and settings, and the completion dispatch. Nothing after the
    * capture reads live billing. The suggestion is resolved only after the budget guard passed.
    */
   Map<String, JsonElement> sendChatCompletionRequest(JsonObject requestBody, AiTaskClass taskClass,
         Player2Feature feature) throws Exception {
      return sendChatCompletionRequest(requestBody, taskClass, feature, null);
   }

   /**
    * The chat send carrying a command decision's chat-slot reservation into the budget guard, which consumes it
    * (or settles it) exactly once; with a null reservation the guard records exactly as today.
    */
   Map<String, JsonElement> sendChatCompletionRequest(JsonObject requestBody, AiTaskClass taskClass,
         Player2Feature feature, @Nullable ChatSlotReservation reservation) throws Exception {
      Objects.requireNonNull(feature, "feature");
      final Player2PayerResolution.ApiBillingContext billing = billingOrFallback();
      String billingKey = billing != null ? billing.billingKey() : null;

      ServerPlayer payerToNotify = billing != null ? billing.onlinePayer() : null;

      // --- Phase A4: budget guard ---
      // Per-player thresholds (call-count + Joules limits) come from the player's own config in
      // PROMPTER_PAYS mode.
      MinecraftServer budgetServer = payerToNotify != null ? payerToNotify.getServer() : null;
      BudgetThresholds thresholds = resolveThresholds(budgetServer, billing);

      BudgetTracker.BudgetCheckResult callResult = BudgetTracker.checkAndRecord(billingKey, thresholds, reservation);
      JoulesCache.JoulesSnapshot joulesSnap = JoulesCache.maybeRefresh(this, billing, thresholds);
      BudgetTracker.BudgetCheckResult joulesResult = JoulesCache.checkJoulesThreshold(joulesSnap, thresholds);
      BudgetTracker.BudgetCheckResult result = BudgetTracker.stricter(callResult, joulesResult);

      if (result == BudgetTracker.BudgetCheckResult.HARD_LIMIT) {
         boolean callWasFirst = callResult == BudgetTracker.BudgetCheckResult.HARD_LIMIT
                 && BudgetTracker.shouldSendHardMessage(billingKey);
         boolean joulesWasFirst = joulesResult == BudgetTracker.BudgetCheckResult.HARD_LIMIT
                 && JoulesCache.shouldSendHardMessage(billingKey);
         if ((callWasFirst || joulesWasFirst) && payerToNotify != null) {
            if (callResult == BudgetTracker.BudgetCheckResult.HARD_LIMIT) {
               payerToNotify.sendSystemMessage(Component.translatable(
                       "message.playerengine.budget.hard_limit_calls",
                       thresholds.getBudgetWindowMinutes()
               ).withStyle(ChatFormatting.RED));
            } else {
               payerToNotify.sendSystemMessage(Component.translatable(
                       "message.playerengine.budget.hard_limit_joules"
               ).withStyle(ChatFormatting.RED));
            }
         }
         throw new BudgetDeniedException("limit_reached");
      }

      if (result == BudgetTracker.BudgetCheckResult.SOFT_LIMIT) {
         // Profile switching was retired: every chat completion stops at the soft limit, exactly as HARD_STOP did.
         throw softLimitHardStop(billingKey, payerToNotify, callResult == BudgetTracker.BudgetCheckResult.SOFT_LIMIT);
      }
      // --- end budget guard ---

      // Feature key + suggestion for this one request, from the captured payer's settings and Joules snapshot.
      SuggestionPick pick = pickSuggestion(feature,
            SuggestionContext.from(settingsWorldRoot(billing), billing, joulesSnap, thresholds));
      try (TelemetryCallContext ignored = TelemetryCallContext.openChat(taskClass, feature,
            billing == null ? null : billing.payerUuid())) {
         return dispatch(billing, "POST", "/v1/chat/completions", requestBody, pick.routing());
      }
   }

   /** Seam: the suggestion pick for one chat request (one preset snapshot and one clock read). */
   SuggestionPick pickSuggestion(Player2Feature feature, SuggestionContext context) {
      return ModelSuggestionResolver.resolve(feature, context);
   }

   private static BudgetDeniedException softLimitHardStop(String billingKey, ServerPlayer payerToNotify,
         boolean callLimit) {
      boolean shouldMsg = callLimit ? BudgetTracker.shouldSendSoftMessage(billingKey)
              : JoulesCache.shouldSendSoftMessage(billingKey);
      if (shouldMsg && payerToNotify != null) {
         payerToNotify.sendSystemMessage(Component.translatable(softLimitNotice(callLimit))
                 .withStyle(ChatFormatting.YELLOW));
      }
      return new BudgetDeniedException("soft_limit_hard_stop");
   }

   /** A budget reset ends a call pause; below the soft Joules limit only more Joules or a lower limit do. */
   static String softLimitNotice(boolean callLimit) {
      return callLimit ? "message.playerengine.budget.soft_limit_paused" : "message.playerengine.budget.soft_limit_joules";
   }

   /**
    * Single-string TTS path (no inline markers): one chunk, no boundaries. Backward-compatible
    * entry point used by callers that have no parsed marker data.
    */
   public void textToSpeech(String message, Character character, UUID botUuid,
         Consumer<Map<String, JsonElement>> onFinish) {
      textToSpeech(message, java.util.List.of(message), java.util.List.of(), character, botUuid, onFinish);
   }

   /**
    * TTS dispatch with TTS-timed gesture chunks/boundaries (Workstream 2 + 4).
    *
    * <p><strong>FROZEN stream_tts S2C wire field order (the client mirrors this exact order):</strong>
    * <pre>
    *   writeUtf(clientId)
    *   writeUtf("")                       // reserved (unused web-stream field)
    *   writeUtf(message)                  // STRIPPED text (no [bl:...] markers) — full message
    *   writeDouble(1)                     // speed
    *   writeVarInt(voiceIds.length); per id: writeUtf(id)
    *   writeUtf(botUuid)                  // ---- end of the LEGACY trailing field ----
    *   // ==== appended bodylang-gesture fields (FROZEN — append-only, never reorder) ====
    *   writeVarInt(chunkCount); per chunk: writeUtf(chunkText)        // ordered, stripped chunks
    *   writeVarInt(boundaryCount);                                    // VALID boundaries only
    *   per boundary: writeVarInt(chunkIndexAfter); writeUtf(actionName)  // actionName = lowercase enum
    * </pre>
    * Invalid markers are omitted from the wire entirely (reported to both audiences at parse time), so
    * {@code segIndex} in the {@code segment_done} C2S packet indexes into this VALID-ONLY boundary list.
    *
    * @param message        full stripped text (chat + log + markSpeakingFor length all use this)
    * @param chunks         ordered stripped chunks (split at marker positions; never null/empty)
    * @param validBoundaries ordered VALID-only gesture boundaries (invalid ones already filtered out)
    */
   public void textToSpeech(String message, java.util.List<String> chunks,
         java.util.List<MarkerParser.SegmentBoundary> validBoundaries, Character character, UUID botUuid,
         Consumer<Map<String, JsonElement>> onFinish) {
      try {
         // WS4 re-center: the audible radius AND the same-dimension check anchor on the BOT ENTITY
         // (controller.getPlayer(), a LivingEntity — NOT a ServerPlayer) so the bot's voice follows
         // the bot, symmetric with bot-centered AI hearing. NEVER cast controller.getPlayer() to
         // ServerPlayer (a bot is not a player — it would ClassCastException). The old
         // "ServerPlayer owner = (ServerPlayer) controller.getOwner();" anchor was removed.
         Entity botEntity = controller.getPlayer();
         if (botEntity == null) return;
         MinecraftServer server = botEntity.getServer();
         if (server == null) return;

         double TTS_RANGE = 64.0;

         if (chunks == null || chunks.isEmpty()) {
            chunks = java.util.List.of(message);
         }
         if (validBoundaries == null) {
            validBoundaries = java.util.List.of();
         }

         for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!TtsClientPreferenceStore.isTtsEnabled(player.getUUID())) {
               continue;
            }
            if (player.level() == botEntity.level()
                  && player.distanceTo((Entity) botEntity) <= TTS_RANGE) {
               // 1.20.1 buf class: FriendlyByteBuf (not RegistryFriendlyByteBuf — that is 1.21.1 only).
               // REUSE this existing per-loader buf for the appended bodylang fields (do NOT make a new
               // buffer of a different type — the buf-class delta is inherited, not re-introduced).
               FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
               // ---- legacy stream_tts fields (unchanged order) ----
               buf.writeUtf(clientId);
               buf.writeUtf("");
               buf.writeUtf(message);
               buf.writeDouble(1);
               buf.writeVarInt(character.voiceIds().length);
               for (String id : character.voiceIds()) {
                  buf.writeUtf(id);
               }
               buf.writeUtf(botUuid.toString());
               // ---- appended bodylang-gesture fields (REUSE this per-loader FriendlyByteBuf) ----
               buf.writeVarInt(chunks.size());
               for (String chunkText : chunks) {
                  buf.writeUtf(chunkText);
               }
               buf.writeVarInt(validBoundaries.size());
               for (MarkerParser.SegmentBoundary b : validBoundaries) {
                  buf.writeVarInt(b.chunkIndexAfter());
                  buf.writeUtf(b.action().name().toLowerCase(java.util.Locale.ROOT));
               }

               player.connection.send(NetworkManager.toPacket(NetworkManager.Side.S2C,
                     new ResourceLocation("playerengine", "stream_tts"), buf));
            }
         }

         // WS4 server-side fallback timer (liveness backstop): keyed by botUuid, generous deadline =
         // markSpeakingFor estimate + slack. Fires unfired VALID boundaries in order then clears the
         // cooldown if no prompter message_done arrives (client crash / bot-to-bot / ambient / prompter
         // moved away). Idempotent vs. late ACKs; dispatch runs on the server tick thread.
         com.player2.playerengine.PlayerEngine.scheduleTtsFallbackTimer(server, botUuid,
               message == null ? 0 : message.length());

         onFinish.accept(null);
      } catch (Exception var9) {
         LOGGER.error("Error broadcasting TTS", var9);
      }
   }

   // public void textToSpeech(String message, Character character,
   // Consumer<Map<String, JsonElement>> onFinish) {
   // try {
   // JsonObject requestBody = new JsonObject();
   // requestBody.addProperty("speed", 1);
   // requestBody.addProperty("text", message);
   // requestBody.addProperty("audio_format", "mp3");
   // JsonArray voiceIdsArray = new JsonArray();
   //
   // for (String voiceId : character.voiceIds()) {
   // voiceIdsArray.add(voiceId);
   // }
   //
   // requestBody.add("voice_ids", voiceIdsArray);
   // LOGGER.info("TTS request w/ msg={}", message);
   // Map<String, JsonElement> responseMap =
   // Player2HTTPUtils.sendRequest(controller.getOwner(), clientId,"/v1/tts/speak",
   // true, requestBody);
   // onFinish.accept(responseMap);
   // } catch (Exception var9) {
   // }
   // }

   public void startSTT() {
      JsonObject requestBody = new JsonObject();
      // Capped at the /v1/stt/start schema maximum (StartSpeechToTextRequest.timeout max 60s).
      requestBody.addProperty("timeout", 60);

      try {
         api("POST", "/v1/stt/start", requestBody);
      } catch (Exception var3) {
         System.err.println("[Player2APIService/startSTT]: Error" + var3.getMessage());
      }
   }

   public String stopSTT() {
      try {
         Map<String, JsonElement> responseMap = api("POST", "/v1/stt/stop", null);
         if (!responseMap.containsKey("text")) {
            throw new Exception("Could not find key 'text' in response");
         } else {
            return responseMap.get("text").getAsString();
         }
      } catch (Exception var2) {
         return var2.getMessage();
      }
   }

   public void trySendHeartbeat() {
      var cfg = Player2ServerConfigHolder.get();
      String ownerName = controller.getOwnerUsername();
      boolean tokenPresent = !TokenStorage.getToken(ownerName, clientId).isEmpty();
      boolean ownerOnline = controller.getOwner() instanceof ServerPlayer sp
            && controller.getPlayer().level().getServer().getPlayerList().getPlayer(sp.getUUID()) != null;
      if (!Player2ServerConfigHolder.shouldSendServerControllerHeartbeat(cfg, tokenPresent, ownerOnline)) {
         return;
      }
      if (HeartbeatManager.shouldHeartbeat(ownerName, clientId)) {
         if (tokenPresent) {
            sendHeartbeat();
         }
         HeartbeatManager.storeHeartbeatTime(ownerName, clientId);
      }
   }

   public void sendHeartbeat() {
      com.player2.playerengine.player2api.auth.AuthenticationManager.getExecutor().submit(() -> {
         try {
            System.out.println("Sending Heartbeat " + clientId);
            Player2PayerResolution.ApiBillingContext bill = Player2PayerResolution.resolve(controller, null, clientId);
            Player2ApiDispatcher.route(controller, clientId, "GET", "/v1/health", null, bill);
            System.out.println("Heartbeat Successful");
         } catch (Exception var2) {
            System.err.printf("Heartbeat Fail: %s\n", var2.getMessage());
         }
      });
   }

   /**
    * Search for schematics given a query
    * 
    * @return List of schematics matching the query
    */
   public List<JsonObject> searchSchematics(String query) {
      try {
         JsonObject requestBody = new JsonObject();
         requestBody.addProperty("query", query);
         requestBody.addProperty("max_results", 10);

         Map<String, JsonElement> responseMap = api("POST", "/v1/minecraft/schematics/search", requestBody);

         JsonElement resultsJsonElement = responseMap.get("results");
         if (resultsJsonElement != null && resultsJsonElement.isJsonArray()) {
            JsonArray resultsJsonArray = resultsJsonElement.getAsJsonArray();

            List<JsonObject> schematics = new ArrayList<>();
            for (JsonElement voiceElement : resultsJsonArray) {
               JsonObject voiceObject = voiceElement.getAsJsonObject();
               schematics.add(voiceObject);
            }
            return schematics;
         } else {
            System.err.println(
                  "No results field array in response with keys: [" + String.join(",", responseMap.keySet()) + "]");
         }
      } catch (Exception e) {
         System.err.println("Search schematics request failed: " + e.getMessage());
      }
      return Collections.emptyList();
   }

   /**
    * Get schematic binary given a schematic ID
    * 
    * @return Schematic binary data
    */
   public String getSchematicBinary(String schematicId) {
      try {
         Map<String, JsonElement> responseMap = api("GET", "/v1/minecraft/schematics/" + schematicId, null);
         JsonElement dataJsonElement = responseMap.get("data");
         if (dataJsonElement != null && dataJsonElement.isJsonPrimitive()) {
            return dataJsonElement.getAsString();
         } else {
            System.err.println(
                  "No data field primitive in response with keys: [" + String.join(",", responseMap.keySet()) + "]");
         }
      } catch (Exception e) {
         System.err.println("Get schematic binary request failed: " + e.getMessage());
      }
      return "";
   }

   public String getGameData(String key) {
      try {
         Map<String, JsonElement> responseMap = api("GET",
               "/v1/games/" + clientId + "/data/user?key=" + key, null);
         JsonElement valueElement = responseMap.get("value");
         if (valueElement != null && valueElement.isJsonPrimitive()) {
            return valueElement.getAsString();
         }
      } catch (Exception e) {
         // Usually 404 when key is not found
         System.err.println("Get game data request failed: " + e.getMessage());
      }
      return null;
   }

   public boolean setGameData(String key, String value) {
      try {
         JsonObject requestBody = new JsonObject();
         requestBody.addProperty("key", key);
         requestBody.addProperty("value", value);
         Map<String, JsonElement> responseMap = api("PUT", "/v1/games/" + clientId + "/data/user", requestBody);
         JsonElement successElement = responseMap.get("success");
         if (successElement != null && successElement.isJsonPrimitive()) {
            return successElement.getAsBoolean();
         }
      } catch (Exception e) {
         System.err.println("Set game data request failed: " + e.getMessage());
      }
      return false;
   }
}
