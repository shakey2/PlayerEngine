package com.player2.playerengine;

import com.player2.playerengine.client.ClientTtsPlaybackQueue;
import com.player2.playerengine.player2api.Player2ProxyClientHandler;
import com.player2.playerengine.player2api.Player2ProxyRequestCodec;
import com.player2.playerengine.player2api.utils.TokenSubject;
import com.player2.playerengine.client.PlayerEngineClientConfigCache;
import com.player2.playerengine.player2api.network.Player2ServerNetworking;
import com.player2.playerengine.player2api.network.CommandLocaleHintClientLifecycle;
import com.player2.playerengine.player2api.network.CommandLocaleHintPacket;
import com.player2.playerengine.player2api.network.RelayCapabilitiesPacket;
import com.player2.playerengine.player2api.utils.AudioUtils;
import com.player2.playerengine.automaton.KeepName;
import com.player2.playerengine.automaton.client.CustomFishingBobberRenderer;
import com.player2.playerengine.player2api.manager.HeartbeatManager;
import com.player2.playerengine.player2api.utils.Player2HTTPUtils;
import dev.architectury.event.events.client.ClientTickEvent;
import dev.architectury.networking.NetworkManager;
import dev.architectury.registry.client.level.entity.EntityRendererRegistry;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import com.player2.playerengine.player2api.ChatclefConfigPersistantState;
import com.player2.playerengine.player2api.utils.STTUtils;
import com.player2.playerengine.enchanting.visual.EnchantingActivityClientState;
import com.player2.playerengine.enchanting.visual.EnchantingActivityPacket;
import dev.architectury.event.events.client.ClientLifecycleEvent;
import dev.architectury.event.events.client.ClientPlayerEvent;
import dev.architectury.platform.Platform;
import com.player2.playerengine.telemetry.TelemetryIds;
import com.player2.playerengine.telemetry.TelemetryRunTag;
import com.player2.playerengine.telemetry.TelemetryRuntime;
import com.player2.playerengine.telemetry.bundle.Envelope;
import com.player2.playerengine.telemetry.consent.TelemetryAccountFiles;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryTranslationProbe;
import com.player2.playerengine.telemetry.upload.TelemetryHttp;
import com.player2.playerengine.telemetry.upload.Uploader;
import net.minecraft.client.User;
import net.minecraft.Util;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.server.packs.resources.ResourceManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.UUID;

@KeepName
public final class PlayerEngineClient {
   public static final Logger LOGGER = LogManager.getLogger(PlayerEngine.MOD_NAME);
   private static final ClientTtsPlaybackQueue TTS_PLAYBACK_QUEUE = new ClientTtsPlaybackQueue();
   private static UUID localeHintPlayerId;
   /** Relay capability announcement: its own once-per-connection state, separate from the locale hint. */
   private static final int MAX_RELAY_CAPABILITY_ATTEMPTS = 20;
   private static Object relayCapabilitiesConnection;
   private static UUID relayCapabilitiesPlayerId;
   private static boolean relayCapabilitiesAnnounced;
   private static int relayCapabilitiesAttempts;
   private static ClientLevel lastEnchantingLevel;

   public static boolean isTtsEnabled() {
      return ChatclefConfigPersistantState.isTtsEnabled();
   }

   public static void setTtsEnabled(boolean enabled) {
      ChatclefConfigPersistantState.setTtsEnabled(enabled);
      syncTtsPreferenceToServer();
   }

   public static void syncTtsPreferenceToServer() {
      if (!ChatclefConfigPersistantState.runWhenLoaded(
            () -> Minecraft.getInstance().execute(PlayerEngineClient::syncTtsPreferenceToServer))) {
         return;
      }

      Minecraft mc = Minecraft.getInstance();
      if (mc.getConnection() == null || mc.player == null) {
         return;
      }
      RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), mc.player.registryAccess());
      buf.writeBoolean(ChatclefConfigPersistantState.isTtsEnabled());
      mc.getConnection().send(NetworkManager.toPacket(NetworkManager.Side.C2S,
            PlayerEngine.TTS_PREFERENCE_PACKET_ID, buf));
   }
   private static int heartbeatTickCounter;
   private static boolean telemetryStartAttempted;
   private static String telemetryServerKind = "none";
   private static String telemetryLanguage;
   private static int telemetryTickCounter;

   public static void onInitializeClient() {
      logTelemetryRunTag();
      EntityRendererRegistry.register(PlayerEngine.FISHING_BOBBER, CustomFishingBobberRenderer::new);
      STTUtils.onInitialize();
      ChatclefConfigPersistantState.preload();
      ClientLifecycleEvent.CLIENT_STOPPING.register(client -> {
         if (localeHintPlayerId != null) {
            CommandLocaleHintClientLifecycle.onDisconnect(localeHintPlayerId);
            localeHintPlayerId = null;
         }
          resetRelayCapabilities();
          TTS_PLAYBACK_QUEUE.shutdown();
          STTUtils.shutdown();
          EnchantingActivityClientState.onDisconnect();
          lastEnchantingLevel = null;
          ChatclefConfigPersistantState.shutdown();
          try {
             TelemetryRuntime.clientStopping(); // enqueues the close of an open session; never waits
          } catch (RuntimeException | LinkageError ignored) {
             // telemetry never affects the game
          }
      });
      ClientPlayerEvent.CLIENT_PLAYER_JOIN.register(player -> onTelemetryJoin());
      ClientPlayerEvent.CLIENT_PLAYER_QUIT.register(player -> {
         resetRelayCapabilities();
         try {
            // save-and-quit never waits on telemetry: this only flips a flag and enqueues; it is kept even while the
            // runtime is still starting in the background (ZAR-656 R7)
            TelemetryRuntime.clientQuit("remote".equals(telemetryServerKind) ? "disconnect" : "save_quit");
         } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects the game
         }
         telemetryServerKind = "none";
      });
      NetworkManager.registerReceiver(NetworkManager.Side.S2C,
            ResourceLocation.fromNamespaceAndPath("playerengine", "stream_tts"), (buf, context) -> {
               if (!ChatclefConfigPersistantState.isLoaded() || !ChatclefConfigPersistantState.isTtsEnabled()) {
                  return;
               }
               // ---- read in the EXACT server write order (Player2APIService.textToSpeech) ----
               // legacy stream_tts fields:
               String clientId = buf.readUtf();
               String token = buf.readUtf();
               buf.readUtf(); // full stripped message — chunks (read below) are spoken instead; kept to preserve wire order
               double speed = buf.readDouble();
               int voiceIdCount = buf.readVarInt();
               String[] voiceIds = new String[voiceIdCount];
               for (int i = 0; i < voiceIdCount; i++) {
                  voiceIds[i] = buf.readUtf();
               }
               String botUuid = buf.readUtf();
               // appended bodylang-gesture fields (append-only, never reorder):
               int chunkCount = buf.readVarInt();
               String[] chunks = new String[chunkCount];
               for (int i = 0; i < chunkCount; i++) {
                  chunks[i] = buf.readUtf();
               }
               int boundaryCount = buf.readVarInt();
               // boundaryChunkIndex[b] = the chunk index AFTER which boundary b fires; segIndex is the
               // index into this VALID-ONLY boundary list (mirrors the server's pendingSegmentActions).
               int[] boundaryChunkIndex = new int[boundaryCount];
               for (int b = 0; b < boundaryCount; b++) {
                  boundaryChunkIndex[b] = buf.readVarInt();
                  buf.readUtf(); // actionName — resolved server-side from pendingSegmentActions; not needed client-side
               }

               boolean accepted = TTS_PLAYBACK_QUEUE.submit(
                     () -> playTtsMessage(clientId, token, speed, voiceIds, botUuid, chunks, boundaryChunkIndex));
               if (!accepted) {
                  LOGGER.warn("Client: TTS playback queue rejected message for bot={}", botUuid);
                  sendTtsMessageDone(botUuid, true);
               }
            });

      NetworkManager.registerReceiver(NetworkManager.Side.S2C,
            PlayerEngine.CLIENT_PLAYER2_PROXY_REQUEST_PACKET_ID,
             (buf, context) -> {
               // Decode synchronously (the buffer is released when the receiver returns) and never let a
               // malformed packet throw out of the receiver: Fabric API rethrows, which disconnects the player.
               // The receipt time starts a decision request's carried send window on this client's clock.
               long receivedNanos = System.nanoTime();
               Player2ProxyRequestCodec.ProxyRequest request;
               try {
                  request = Player2ProxyRequestCodec.decodeRequest(buf);
               } catch (Player2ProxyRequestCodec.MalformedProxyRequestException e) {
                  if (e.requestId() != null) {
                     sendProxyResponse(e.requestId(), false, "Malformed Player2 proxy request");
                  } else {
                     LOGGER.warn("Client: dropped a malformed Player2 proxy request");
                  }
                  return;
               } catch (RuntimeException e) {
                  LOGGER.warn("Client: dropped a Player2 proxy request that could not be decoded ({})",
                        e.getClass().getSimpleName());
                  return;
               }
               CompletableFuture.runAsync(() -> handlePlayer2ProxyRequest(request, receivedNanos));
             });

      NetworkManager.registerReceiver(NetworkManager.Side.S2C,
            PlayerEngine.ENCHANTING_ACTIVITY_PACKET_ID,
            (buf, context) -> {
               try {
                  EnchantingActivityClientState.handleOnClientThread(
                        Minecraft.getInstance(), EnchantingActivityPacket.read(buf));
               } catch (RuntimeException ignored) {
                  // Presentation packets are fail-closed and never mutate gameplay state.
               }
            });

      NetworkManager.registerReceiver(NetworkManager.Side.S2C, Player2ServerNetworking.SYNC_SERVER_PLAYER2,
            (buf, context) -> {
               boolean dedicated = buf.readBoolean();
               String payerMode = buf.readUtf();
               boolean ownerOffline = buf.readBoolean();
               String hbId = buf.readUtf();
               // Bodylang gesture playback tuning (append-only — read in the same order the server wrote).
               int markerPauseMs = buf.readVarInt();
               boolean gaplessPrefetch = buf.readBoolean();
               PlayerEngineClientConfigCache.applyFromSync(dedicated, payerMode, ownerOffline, hbId,
                     markerPauseMs, gaplessPrefetch);
            });

      ClientTickEvent.CLIENT_POST.register(client -> {
         if (!telemetryStartAttempted) {
            telemetryStartAttempted = true;
            startTelemetry(client);
         }
         ClientLevel currentEnchantingLevel = client.level;
         if (currentEnchantingLevel != lastEnchantingLevel) {
            if (lastEnchantingLevel != null) {
               EnchantingActivityClientState.onLevelReplaced(lastEnchantingLevel);
            }
            lastEnchantingLevel = currentEnchantingLevel;
         }
         if (currentEnchantingLevel != null) {
            EnchantingActivityClientState.forLevel(currentEnchantingLevel).cleanup(
                  currentEnchantingLevel.getGameTime(), new EnchantingActivityClientState.ClientView() {
                     @Override
                     public ResourceLocation currentDimension() {
                        return currentEnchantingLevel.dimension().location();
                     }

                     @Override
                     public boolean validTable(net.minecraft.core.BlockPos position) {
                        return currentEnchantingLevel.isInWorldBounds(position)
                              && currentEnchantingLevel.hasChunkAt(position)
                              && currentEnchantingLevel.getBlockState(position).is(
                                    net.minecraft.world.level.block.Blocks.ENCHANTING_TABLE)
                              && currentEnchantingLevel.getBlockEntity(position)
                                    instanceof net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
                     }

                     @Override
                     public boolean liveEntityWithinRadius(int entityId, net.minecraft.core.BlockPos position) {
                        net.minecraft.world.entity.Entity entity = currentEnchantingLevel.getEntity(entityId);
                        return entity instanceof net.minecraft.world.entity.LivingEntity living
                              && !entity.isRemoved() && living.isAlive()
                              && living.distanceToSqr(position.getX() + 0.5D,
                                    position.getY() + 0.5D, position.getZ() + 0.5D) <= 9.0D;
                     }
                  });
         }
         syncCommandLocaleHint(client);
         syncRelayCapabilities(client);
         try {
            telemetryTick(client);
         } catch (RuntimeException | LinkageError ignored) {
            // telemetry never affects the game tick
         }
         heartbeatTickCounter++;
         if (heartbeatTickCounter % 1200 != 0) {
            return;
         }
         if (!PlayerEngineClientConfigCache.shouldSendPlayerHeartbeat()) {
            return;
         }
         Minecraft mc = Minecraft.getInstance();
         if (mc.player == null || mc.getConnection() == null) {
            return;
         }
         String uid = mc.player.getName().getString();
         String cid = PlayerEngineClientConfigCache.getHeartbeatClientId();
         if (!HeartbeatManager.shouldHeartbeat(uid, cid)) {
            return;
         }
         CompletableFuture.runAsync(() -> {
            try {
               Player2HTTPUtils.sendRequest(mc.player, cid, "/v1/health", false, null);
               HeartbeatManager.storeHeartbeatTime(uid, cid);
            } catch (Exception e) {
               LOGGER.debug("Client heartbeat skipped: {}", e.getMessage());
            }
         });
      });
   }

   /**
    * Opt-in telemetry run tag (masterplan/user-telemetry-plan.md section 6.3, ZAR-673 T1): one log line early in this
    * run's start-up, so this run's own part of the log begins at its random tag (crash reports carry it through
    * {@code SystemReportRunTagMixin}). Written on every run: the tag only marks where this run's lines begin (telemetry
    * reads nothing of the log before it, ZAR-676 R4-T1), it never leaves this computer, and telemetry removes the line
    * from everything it keeps.
    */
   private static void logTelemetryRunTag() {
      try {
         String tag = TelemetryRunTag.current();
         if (tag != null) {
            LOGGER.info(TelemetryRunTag.line(tag));
         }
      } catch (RuntimeException | LinkageError ignored) {
         // telemetry never affects the game start
      }
   }

   /**
    * Opt-in telemetry runtime start (masterplan/user-telemetry-plan.md section 6.1), on the first client tick so the
    * signed-in user is known on every loader. With every category Off it only reads the instance settings file.
    */
   private static void startTelemetry(Minecraft client) {
      try {
         // only in-memory facts are read here; the settings file, the game-folder check and the telemetry folders
         // are read on the game's background executor, never on this tick (ZAR-641 T12)
         TelemetryClientEnv env = new TelemetryClientEnv(client);
         TelemetryRuntime.startClientAsync(() -> env, Util.backgroundExecutor());
      } catch (RuntimeException | LinkageError e) {
         LOGGER.warn("Client telemetry runtime not started ({})", e.getClass().getName());
      }
   }

   /**
    * The join is recorded even while the runtime is still starting in the background, then applied once it is
    * published (ZAR-656 R7); it settles the name boundary at once (ZAR-673 T2), before the session's capture exists.
    */
   private static void onTelemetryJoin() {
      try {
         Minecraft mc = Minecraft.getInstance();
         String serverKind = currentServerKind(mc);
         telemetryServerKind = serverKind;
         String lang = mc.getLanguageManager().getSelected();
         telemetryLanguage = lang;
         TelemetryRuntime.clientJoined(serverKind, lang == null ? null : lang.toLowerCase(Locale.ROOT),
               languageProbe(mc, lang), onlinePlayerNames(mc));
      } catch (RuntimeException | LinkageError ignored) {
         // telemetry never affects the game
      }
   }

   /** The names in the client's player list (names only, bounded; kept in memory by the runtime). */
   private static List<String> onlinePlayerNames(Minecraft client) {
      List<String> names = new ArrayList<>();
      fillOnlinePlayerNames(client, names);
      return names;
   }

   /**
    * Fills {@code names} with the client's player list; one name beyond the runtime's bound is kept, so the name ledger
    * sees that the list does not fit (it then withholds text conservatively, ZAR-673 T2).
    */
   private static void fillOnlinePlayerNames(Minecraft client, List<String> names) {
      names.clear();
      if (client.getConnection() == null) {
         return;
      }
      for (PlayerInfo info : client.getConnection().getOnlinePlayers()) {
         if (info != null && info.getProfile() != null && info.getProfile().getName() != null
               && names.size() <= TelemetryRuntime.MAX_PLAYER_NAMES) {
            names.add(info.getProfile().getName());
         }
      }
   }

   private static String currentServerKind(Minecraft mc) {
      if (mc.hasSingleplayerServer() && mc.getSingleplayerServer() != null) {
         return mc.getSingleplayerServer().isPublished() ? "lan_host" : "singleplayer";
      }
      return "remote";
   }

   /**
    * The resource manager is captured here; the probe itself (file reads, parsing) runs on the telemetry thread. When
    * this client runs the host (single player, LAN host), L1 carries the host's own retrieval preference, read on the
    * telemetry thread and checked again for changes (ZAR-656 R8); on a remote server it is not available here.
    */
   private static TelemetryRuntime.LanguageProbe languageProbe(Minecraft mc, String lang) {
      ResourceManager resources = mc.getResourceManager();
      User user = mc.getUser();
      UUID owner = user == null ? null : user.getProfileId();
      return new TelemetryRuntime.LanguageProbe() {
         @Override
         public List<TelemetryRecord> probe() {
            return TelemetryTranslationProbe.languageProbe(resources, lang,
                  TelemetryTranslationProbe.hostRetrieval(mc.getSingleplayerServer(), owner));
         }

         @Override
         public Object retrievalPreference() {
            return TelemetryTranslationProbe.hostRetrieval(mc.getSingleplayerServer(), owner);
         }
      };
   }

   /**
    * Once a second in a world: a world opened to LAN after the join, and a changed game language. Snapshots of
    * Minecraft-owned state only; all other work happens on the telemetry thread. Player names are recorded by the
    * hooks that run before the game handles them (ZAR-673 T2), not by a tick.
    */
   private static void telemetryTick(Minecraft client) {
      if (client.player == null || client.getConnection() == null) {
         return;
      }
      if (++telemetryTickCounter % 20 != 0) {
         return;
      }
      TelemetryRuntime telemetry = TelemetryRuntime.current();
      if (telemetry == null || !telemetry.inWorld()) {
         return;
      }
      String kind = currentServerKind(client);
      if ("singleplayer".equals(telemetryServerKind) && "lan_host".equals(kind)) {
         telemetryServerKind = kind;
         telemetry.onServerKindChanged(kind);
      }
      String lang = client.getLanguageManager().getSelected();
      if (lang != null && !lang.equals(telemetryLanguage)) {
         telemetryLanguage = lang;
         telemetry.onLanguageChanged(lang.toLowerCase(Locale.ROOT), languageProbe(client, lang));
      }
   }

   /** The Minecraft side of the telemetry runtime (account, game directory, versions, client thread). */
   private static final class TelemetryClientEnv implements TelemetryRuntime.Env {
      private final Minecraft client;
      private final TelemetryRuntime.AccountInfo account;
      private final Envelope.Versions versions;
      private final TelemetryAccountFiles accountFiles = TelemetryAccountFiles.forThisComputer();
      private final TelemetryHttp http = new TelemetryHttp();

      TelemetryClientEnv(Minecraft client) {
         this.client = client;
         User user = client.getUser();
         // mc_uuid comes from the signed-in user only, never from an entity (companions are entities)
         this.account = user == null || user.getProfileId() == null ? null
               : new TelemetryRuntime.AccountInfo(user.getProfileId(), user.getName(),
                     user.getType() == User.Type.LEGACY);
         this.versions = buildVersions();
      }

      private static Envelope.Versions buildVersions() {
         String mc = "1.21.1";
         String pe = stripMcPrefix(Platform.getMod(PlayerEngine.MOD_ID).getVersion(), mc);
         String npc = Platform.isModLoaded("player2npc")
               ? stripMcPrefix(Platform.getMod("player2npc").getVersion(), mc) : null;
         String loader = Platform.isFabric() ? "fabric" : Platform.isNeoForge() ? "neoforge" : "forge";
         List<String> mods = new ArrayList<>();
         for (var mod : Platform.getMods()) {
            mods.add(mod.getModId() + "@" + mod.getVersion());
         }
         mods.sort(String::compareTo);
         String modListSha = TelemetryIds.sha256Hex(String.join("\n", mods).getBytes(StandardCharsets.UTF_8));
         return new Envelope.Versions(pe, npc, mc, loader, Runtime.version().feature(),
               Envelope.osFamily(System.getProperty("os.name")),
               Envelope.memoryBucket(Runtime.getRuntime().maxMemory()), mods.size(), modListSha);
      }

      /** The jar version is "<mc>-<mod>" (e.g. 1.21.1-1.4.0); the receiver compares the mod part. */
      private static String stripMcPrefix(String version, String mc) {
         return version != null && version.startsWith(mc + "-") ? version.substring(mc.length() + 1) : version;
      }

      @Override
      public Path gameDir() {
         return client.gameDirectory.toPath();
      }

      @Override
      public TelemetryRuntime.AccountInfo account() {
         return account;
      }

      @Override
      public Executor clientExecutor() {
         return client::execute;
      }

      @Override
      public Envelope.Versions versions() {
         return versions;
      }

      @Override
      public TelemetryAccountFiles accountFiles() {
         return accountFiles;
      }

      @Override
      public Clock clock() {
         return Clock.systemUTC();
      }

      @Override
      public Uploader.Transport transport() {
         return http;
      }

      @Override
      public Duration startPassDelay() {
         return Duration.ofSeconds(30);
      }

      @Override
      public boolean schedulePeriodic() {
         return true;
      }

      @Override
      public boolean uiPresent() {
         return Platform.isModLoaded("player2npc");
      }
   }

   private static void syncCommandLocaleHint(Minecraft client) {
      if (client.player == null || client.getConnection() == null) {
         if (localeHintPlayerId != null) {
            CommandLocaleHintClientLifecycle.onDisconnect(localeHintPlayerId);
            localeHintPlayerId = null;
         }
         return;
      }
      UUID playerId = client.player.getUUID();
      if (localeHintPlayerId != null && !localeHintPlayerId.equals(playerId)) {
         CommandLocaleHintClientLifecycle.onDisconnect(localeHintPlayerId);
      }
      localeHintPlayerId = playerId;
      CommandLocaleHintPacket packet = CommandLocaleHintClientLifecycle.onMinecraftLanguageChanged(
            playerId, client.getLanguageManager().getSelected());
      if (packet == null) return;
      RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(
            Unpooled.buffer(), client.player.registryAccess());
      packet.write(buffer);
      try {
         client.getConnection().send(NetworkManager.toPacket(
               NetworkManager.Side.C2S, PlayerEngine.COMMAND_LOCALE_HINT_PACKET_ID, buffer));
         CommandLocaleHintClientLifecycle.onHintSent(playerId, packet);
      } catch (RuntimeException ignored) {
         LOGGER.debug("Client command locale hint send deferred code=SEND_UNAVAILABLE");
      }
   }

   /**
    * Announces this client's relay capabilities once per connection, after the send returned without throwing.
    * A deferred send is retried on the next tick, at most {@link #MAX_RELAY_CAPABILITY_ATTEMPTS} times; after that
    * the client stays unannounced and the server treats it as legacy (fail closed).
    */
   private static void syncRelayCapabilities(Minecraft client) {
      if (client.player == null || client.getConnection() == null) {
         resetRelayCapabilities();
         return;
      }
      UUID playerId = client.player.getUUID();
      Object connection = client.getConnection();
      if (connection != relayCapabilitiesConnection || !playerId.equals(relayCapabilitiesPlayerId)) {
         resetRelayCapabilities();
         relayCapabilitiesConnection = connection;
         relayCapabilitiesPlayerId = playerId;
      }
      if (relayCapabilitiesAnnounced || relayCapabilitiesAttempts >= MAX_RELAY_CAPABILITY_ATTEMPTS) {
         return;
      }
      relayCapabilitiesAttempts++;
      try {
         RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(
               Unpooled.buffer(), client.player.registryAccess());
         RelayCapabilitiesPacket.current().write(buffer);
         client.getConnection().send(NetworkManager.toPacket(
               NetworkManager.Side.C2S, PlayerEngine.RELAY_CAPABILITIES_PACKET_ID, buffer));
         relayCapabilitiesAnnounced = true;
      } catch (RuntimeException ignored) {
         LOGGER.debug("Client relay capabilities send deferred code=SEND_UNAVAILABLE");
      }
   }

   private static void resetRelayCapabilities() {
      relayCapabilitiesConnection = null;
      relayCapabilitiesPlayerId = null;
      relayCapabilitiesAnnounced = false;
      relayCapabilitiesAttempts = 0;
   }

   private static void handlePlayer2ProxyRequest(Player2ProxyRequestCodec.ProxyRequest request, long receivedNanos) {
      Minecraft client = Minecraft.getInstance();
      if (client.player == null || client.getConnection() == null) {
         sendProxyResponse(request.requestId(), false, "Client player connection is not ready");
         return;
      }

      Player2ProxyClientHandler.Outcome outcome;
      try {
         outcome = Player2ProxyClientHandler.execute(request, TokenSubject.of(client.player), receivedNanos);
      } catch (RuntimeException e) {
         // execute() never throws; this only guards TokenSubject.of against a player that went away.
         outcome = new Player2ProxyClientHandler.Outcome(false, "Client player connection is not ready");
      }
      sendProxyResponse(request.requestId(), outcome.success(), outcome.payloadText());
   }

   // Bodylang marker pause beat (ms) and gapless-prefetch toggle are server runtime config
   // (Player2ServerRuntimeConfig#bodylangMarkerPauseMs / #bodylangGaplessPrefetch), synced to the client
   // via SYNC_SERVER_PLAYER2 and read from PlayerEngineClientConfigCache at the pause site below.

   /**
    * Sequential per-chunk TTS playback inside the client-wide message FIFO (Workstream 3).
    *
    * <p>Per-request constants ({@code clientId}, resolved {@code tokenToUse}, {@code speed},
    * {@code voiceIds}) are hoisted out of the loop — only the chunk text varies. For chunk {@code k}:
    * synthesize+play it synchronously via {@link AudioUtils#streamAudio} (empty chunk = a leading marker,
    * skip synthesis); then, if a boundary follows chunk {@code k}, emit {@code segment_done(botUuid,
    * segIndex)} so the server fires that boundary's gesture. A short pause beat is inserted at each marker
    * by default (suppressed when gapless prefetch is on). After the final chunk, emit
    * {@code message_done(botUuid, degraded)}.
    *
    * <p>The client sends {@code segment_done}/{@code message_done} UNCONDITIONALLY — it has no knowledge
    * of who the prompter is; "exactly once" authority is enforced server-side by the prompter identity
    * check. On a chunk failure: log, STILL emit that boundary's {@code segment_done} (so the gesture
    * fires), skip to {@code k+1}, and set {@code degraded=true} for the trailing {@code message_done}.
    * A single chunk failure never aborts the loop.
    */
   private static CompletableFuture<Void> playTtsMessage(String clientId, String token, double speed, String[] voiceIds,
         String botUuid, String[] chunks, int[] boundaryChunkIndex) {
      boolean degraded = true;
      try {
         degraded = playChunksSequentially(clientId, token, speed, voiceIds, botUuid, chunks, boundaryChunkIndex);
      } catch (RuntimeException failure) {
         LOGGER.warn("Client: unexpected TTS playback failure for bot={}: {}",
               botUuid, failure.getClass().getSimpleName());
      }
      CompletableFuture<Void> completion = sendTtsMessageDone(botUuid, degraded);
      completion.whenComplete((unused, failure) -> {
         if (failure != null) {
            LOGGER.warn("Client: TTS completion dispatch failed for bot={}: {}",
                  botUuid, failure.getClass().getSimpleName());
         }
      });
      return completion;
   }

   private static boolean playChunksSequentially(String clientId, String token, double speed, String[] voiceIds,
         String botUuid, String[] chunks, int[] boundaryChunkIndex) {
      // Resolve the token ONCE for the whole message (per-request constant), as the legacy single-shot
      // handler did — not per chunk.
      String tokenToUse;
      try {
         tokenToUse = token == null || token.isBlank()
               ? Player2HTTPUtils.awaitToken(Minecraft.getInstance().player, clientId)
               : token;
      } catch (Exception e) {
         if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
         }
         LOGGER.warn("Client: TTS token resolution failed for clientId={}: {}", clientId, e.getMessage());
         // No audio can play. The outer message wrapper still emits one degraded completion so the
         // server clears the cooldown; boundaries remain driven by the server fallback timer.
         return true;
      }

      boolean degraded = false;
      // GAPLESS PLAYBACK (always): synthesize chunk k+1 on a background thread WHILE chunk k is still
      // playing, so the instant chunk k's audio ends, chunk k+1's audio is already in memory and plays
      // immediately — no synthesis/network stall and no pause beat (matching the chat message, which shows
      // no pause). This is unconditional: there is no config gate, so no persisted setting can reintroduce
      // an inter-chunk gap. The gesture's segment_done fires at the boundary and the animation runs
      // concurrently with the next chunk's speech.
      final String tokenFinal = tokenToUse;
      CompletableFuture<byte[]> nextAudio = chunks.length > 0
            ? fetchChunkAsync(clientId, tokenFinal, chunks[0], speed, voiceIds)
            : null;
      for (int k = 0; k < chunks.length; k++) {
         byte[] audio = null;
         try {
            audio = nextAudio != null ? nextAudio.get() : null;
         } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOGGER.debug("Client: TTS playback interrupted for clientId={}", clientId);
            return true;
         } catch (Exception e) {
            // Synthesis failed: skip this chunk's audio, but still fire its boundary gesture below and
            // flag the trailing message_done degraded. Never abort the loop.
            degraded = true;
            LOGGER.warn("Client: TTS chunk {} fetch failed for clientId={}: {}", k, clientId, e.getMessage());
         }
         if (nextAudio != null && audio == null) {
            // AudioUtils reports an exhausted local+web fetch path as null rather than throwing.
            degraded = true;
         }
         // Prefetch chunk k+1 NOW (before playing k) so it synthesizes during k's playback — gapless.
         if (k + 1 < chunks.length) {
            nextAudio = fetchChunkAsync(clientId, tokenFinal, chunks[k + 1], speed, voiceIds);
         } else {
            nextAudio = null;
         }
         if (audio != null && audio.length > 0) {
            try {
               AudioUtils.playAudioBytes(audio); // synchronous — returns when the clip finishes
            } catch (Exception e) {
               degraded = true;
               LOGGER.warn("Client: TTS chunk {} playback failed for clientId={}: {}", k, clientId, e.getMessage());
            }
         }
         // If any boundaries follow chunk k, emit segment_done for each in order — fires the gesture(s).
         // No pause: the next chunk (already prefetched) plays immediately; the gesture runs concurrently.
         for (int b = 0; b < boundaryChunkIndex.length; b++) {
            if (boundaryChunkIndex[b] == k) {
               sendTtsSegmentDone(botUuid, b);
            }
         }
      }

      return degraded;
   }

   /**
    * Asynchronously synthesize one chunk's audio bytes so it can be prefetched during the previous
    * chunk's playback (gapless). An empty chunk (a leading marker) resolves immediately to an empty
    * array. Returns {@code null} bytes on synthesis failure (handled by the caller as a skipped chunk).
    */
   private static CompletableFuture<byte[]> fetchChunkAsync(String clientId, String token, String text,
         double speed, String[] voiceIds) {
      if (text == null || text.isEmpty()) {
         return CompletableFuture.completedFuture(new byte[0]);
      }
      return CompletableFuture.supplyAsync(() -> AudioUtils.fetchAudioBytes(clientId, token, text, speed, voiceIds));
   }

   /**
    * Emit the per-boundary {@code segment_done} signal. Sent unconditionally; the server honors it only
    * from the bot's prompter client. Payload: {@code writeUtf(botUuid); writeVarInt(segIndex)}.
    */
   private static void sendTtsSegmentDone(String botUuid, int segIndex) {
      Minecraft mc = Minecraft.getInstance();
      if (mc.getConnection() == null || mc.player == null) {
         return;
      }
      mc.execute(() -> {
         if (mc.getConnection() == null || mc.player == null) {
            return;
         }
         RegistryFriendlyByteBuf segBuf = new RegistryFriendlyByteBuf(Unpooled.buffer(), mc.player.registryAccess());
         segBuf.writeUtf(botUuid);
         segBuf.writeVarInt(segIndex);
         mc.getConnection().send(NetworkManager.toPacket(NetworkManager.Side.C2S,
               PlayerEngine.TTS_SEGMENT_DONE_PACKET_ID, segBuf));
      });
   }

   /**
    * Emit the end-of-message {@code message_done} signal (replaces the retired {@code tts_playback_done}).
    * Sent unconditionally; the server honors it only from the bot's prompter client. Payload:
    * {@code writeUtf(botUuid); writeBoolean(degraded)} — {@code degraded=false} on a clean run.
    */
   private static CompletableFuture<Void> sendTtsMessageDone(String botUuid, boolean degraded) {
      CompletableFuture<Void> dispatched = new CompletableFuture<>();
      Minecraft mc = Minecraft.getInstance();
      if (mc.getConnection() == null || mc.player == null) {
         dispatched.complete(null);
         return dispatched;
      }
      try {
         mc.execute(() -> {
            try {
               if (mc.getConnection() != null && mc.player != null) {
                  RegistryFriendlyByteBuf doneBuf = new RegistryFriendlyByteBuf(
                        Unpooled.buffer(), mc.player.registryAccess());
                  doneBuf.writeUtf(botUuid);
                  doneBuf.writeBoolean(degraded);
                  mc.getConnection().send(NetworkManager.toPacket(NetworkManager.Side.C2S,
                        PlayerEngine.TTS_MESSAGE_DONE_PACKET_ID, doneBuf));
               }
               // All segment_done tasks for this message were enqueued earlier by the same FIFO
               // worker, so this client-thread completion is their ordered dispatch fence too.
               dispatched.complete(null);
            } catch (RuntimeException failure) {
               dispatched.completeExceptionally(failure);
            }
         });
      } catch (RuntimeException failure) {
         dispatched.completeExceptionally(failure);
      }
      return dispatched;
   }

   private static void sendProxyResponse(String requestId, boolean success, String payloadText) {
      Minecraft client = Minecraft.getInstance();
      client.execute(() -> {
         if (client.player == null || client.getConnection() == null) {
            return;
         }
         byte[] payload = payloadText.getBytes(StandardCharsets.UTF_8);
         RegistryFriendlyByteBuf responseBuf = new RegistryFriendlyByteBuf(Unpooled.buffer(),
               client.player.registryAccess());
         responseBuf.writeUtf(requestId);
         responseBuf.writeBoolean(success);
         responseBuf.writeByteArray(payload);
         client.getConnection().send(NetworkManager.toPacket(NetworkManager.Side.C2S,
               PlayerEngine.CLIENT_PLAYER2_PROXY_RESPONSE_PACKET_ID, responseBuf));
      });
   }
}
