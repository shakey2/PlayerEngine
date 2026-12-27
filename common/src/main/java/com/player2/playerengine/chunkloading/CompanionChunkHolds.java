package com.player2.playerengine.chunkloading;

import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * The game side of the chunk holds, and the only code that adds or removes companion tickets. Server thread only.
 */
public final class CompanionChunkHolds {
   /** Ticket level 33 - 2 = 31: entity ticking. */
   static final int TICKET_DISTANCE = 2;
   /** A ticket the ledger stopped renewing ends after 10 s. */
   static final int LEASE_TICKS = 200;
   /** Owner and settings checks once a second. */
   static final int ELIGIBILITY_TICKS = 20;
   /** 30 s for a chunk's entities to appear, for a ghost and for a woken companion. */
   static final int GHOST_TICKS = 600;
   static final int WAKE_TICKS = 600;
   /** Bounds memory; the oldest dormant record is dropped. */
   static final int MAX_DORMANT = 256;
   /** Keyed by the record's serial. Leased and never saved. */
   static final TicketType<Long> TICKET_TYPE =
         TicketType.create("playerengine_companion", Long::compareTo, LEASE_TICKS);

   private static volatile CompanionChunkHost host = (server, ownerUuid, characterId, bodyUuid) -> true;
   private static final Map<MinecraftServer, Manager> MANAGERS = new IdentityHashMap<>();

   private CompanionChunkHolds() {
   }

   public static void registerHost(CompanionChunkHost newHost) {
      host = java.util.Objects.requireNonNull(newHost, "newHost");
   }

   /** The last step of {@code PlayerEngineController.staticServerTick}. */
   public static void tick(MinecraftServer server) {
      Manager manager = MANAGERS.computeIfAbsent(server, Manager::new);
      try {
         manager.tick();
      } catch (RuntimeException failure) {
         // Never the server's problem: the next tick tries again, and without renewals every lease ends by itself.
         manager.failure(null, "manager tick", failure);
      }
   }

   /** Drops every record of this server. */
   public static void serverStopping(MinecraftServer server) {
      ChunkLoadingNotice.serverStopping(server);
      Manager manager = MANAGERS.remove(server);
      if (manager != null) manager.ledger.serverStopping();
   }

   /** New own settings of a companion, for its dormant record. */
   public static void ownSettingsChanged(
         MinecraftServer server, UUID ownerUuid, String characterId, CompanionChunkSettings settings) {
      Manager manager = MANAGERS.get(server);
      if (manager != null) {
         manager.ledger.ownSettingsChanged(ownerUuid, characterId, settings);
         manager.eligibility.clear();
      }
   }

   /**
    * The data of this owner's character was deleted, or of every character for null: an unloaded body of it is never
    * woken again. Loaded bodies are left alone.
    */
   public static void forgetUnloaded(MinecraftServer server, UUID ownerUuid, String characterId) {
      Manager manager = MANAGERS.get(server);
      if (manager != null) manager.forgetUnloaded(ownerUuid, characterId);
   }

   /** The chunks held for this companion in this level, ready or not. */
   public static List<ChunkPos> heldChunks(UUID companionUuid, ServerLevel level) {
      Manager manager = MANAGERS.get(level.getServer());
      return manager == null ? List.of() : manager.ledger.heldChunks(companionUuid, level).stream().map(ChunkPos::new).toList();
   }

   /** The chunks of this level that any companion holds, each once. */
   public static Set<ChunkPos> heldChunks(ServerLevel level) {
      Manager manager = MANAGERS.get(level.getServer());
      if (manager == null) return Set.of();
      Set<ChunkPos> result = new HashSet<>();
      for (long pos : manager.ledger.heldChunks(level)) result.add(new ChunkPos(pos));
      return Set.copyOf(result);
   }

   private record Eligibility(long checkedAt, Object controller, UUID owner, String characterId,
                              CompanionChunkSettings settings, ChunkLoadingPolicy.Effective effective, boolean hostAllows) { }

   private static final class Manager implements ChunkTicketPort {
      final MinecraftServer server;
      final ChunkHoldLedger ledger = new ChunkHoldLedger(this);
      final Map<UUID, ChunkHoldLedger.Subject> known = new HashMap<>();
      final Map<UUID, Eligibility> eligibility = new HashMap<>();
      final Map<Object, Boolean> missingClock = new IdentityHashMap<>();
      final Set<String> reported = new HashSet<>();
      long serverTick;
      int lastServerCounter;
      boolean firstTick = true;

      Manager(MinecraftServer server) { this.server = server; }

      void tick() {
         // Used only for server-clock deadlines, never for ticket ages (the port supplies those).
         int counter = server.getTickCount();
         serverTick += firstTick ? 1 : Integer.toUnsignedLong(counter - lastServerCounter);
         if (!firstTick && counter == lastServerCounter) return;
         firstTick = false; lastServerCounter = counter;
         List<ChunkHoldLedger.Subject> observations = new ArrayList<>();
         Set<UUID> seen = new HashSet<>();
         for (Map.Entry<UUID, PlayerEngineController> entry : PlayerEngineController.staticControllers.entrySet()) {
            UUID uuid = entry.getKey(); PlayerEngineController controller = entry.getValue();
            try {
               LivingEntity body = controller.getEntity();
               if (!(body.level() instanceof ServerLevel level) || level.getServer() != server) continue;
               seen.add(uuid);
               UUID owner = controller.getCompanionOwnerUuid();
               String characterId = controller.getCompanionCharacterId() == null ? null : controller.getCompanionCharacterId().value();
               CompanionChunkSettings own = controller.getAIPersistantData() == null ? CompanionChunkSettings.UNSET
                     : controller.getAIPersistantData().getChunkSettings();
               Eligibility policy = eligibility.get(uuid);
               if (policy == null || policy.controller != controller || !java.util.Objects.equals(owner, policy.owner)
                     || !java.util.Objects.equals(characterId, policy.characterId) || !own.equals(policy.settings)
                     || serverTick - policy.checkedAt >= ELIGIBILITY_TICKS) {
                  policy = new Eligibility(serverTick, controller, owner, characterId, own,
                        ChunkLoadingGlobals.resolve(server.isDedicatedServer(), own), host.mayHold(server, owner, characterId, uuid));
                  eligibility.put(uuid, policy);
               }
               ChunkHoldLedger.Presence presence;
               if (unloaded(body))
                  presence = ChunkHoldLedger.Presence.UNLOADED;
               else if (body.isRemoved() || !body.isAlive() || controller.isLifecycleClosed() || !uuid.equals(body.getUUID()))
                  presence = ChunkHoldLedger.Presence.INVALID;
               else {
                  Entity current = level.getEntity(uuid);
                  presence = current == body ? ChunkHoldLedger.Presence.LIVE : current == null
                        ? ChunkHoldLedger.Presence.MISSING : ChunkHoldLedger.Presence.OTHER_ENTITY;
               }
               ChunkPos chunk = body.chunkPosition();
               ChunkHoldLedger.Subject subject = new ChunkHoldLedger.Subject(uuid, owner, characterId, level,
                     controller, body, chunk.x, chunk.z, policy.effective.range(),
                     policy.effective.enabled() && policy.hostAllows && level.getChunkSource() instanceof TicketClock,
                     presence, own);
               observations.add(subject); known.put(uuid, subject);
            } catch (RuntimeException failure) { failure(uuid, "registry observation", failure); }
         }
         // An unloaded entity may already have unregistered its controller before this server-tick tail runs.
         for (var iterator = known.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            if (seen.contains(entry.getKey())) continue;
            ChunkHoldLedger.Subject old = entry.getValue();
            try {
               LivingEntity body = (LivingEntity)old.entity();
               if (unloaded(body)) {
                  ChunkPos last = body.chunkPosition();
                  PlayerEngineController controller = (PlayerEngineController)old.controller();
                  CompanionChunkSettings own = controller.getAIPersistantData() == null ? old.settings()
                        : controller.getAIPersistantData().getChunkSettings();
                  observations.add(new ChunkHoldLedger.Subject(old.uuid(), old.owner(), old.characterId(), old.level(),
                        old.controller(), old.entity(), last.x, last.z, old.range(), false,
                        ChunkHoldLedger.Presence.UNLOADED, own));
               }
            } catch (RuntimeException failure) { failure(old.uuid(), "unload observation", failure); }
            iterator.remove(); eligibility.remove(entry.getKey());
         }
         ledger.tick(serverTick, observations);
      }

      void forgetUnloaded(UUID owner, String characterId) {
         ledger.forgetUnloaded(owner, characterId);
         // Unloaded since the last tick: the ledger would only now make it dormant.
         for (ChunkHoldLedger.Subject subject : known.values())
            if (subject.belongsTo(owner, characterId) && unloaded((LivingEntity)subject.entity()))
               ledger.fence(subject.controller());
      }

      /** Not isAlive(): that is false for every removed entity, an unloaded one included. */
      private static boolean unloaded(LivingEntity body) {
         return body.getRemovalReason() == Entity.RemovalReason.UNLOADED_TO_CHUNK && !body.isDeadOrDying();
      }

      @Override public long ticketClock(Object level) {
         if (((ServerLevel)level).getChunkSource() instanceof TicketClock clock) return clock.playerengine$ticketClock();
         if (missingClock.put(level, true) == null) PlayerEngine.LOGGER.warn("Companion chunk holds disabled: chunk source has no ticket clock in {}",
               ((ServerLevel)level).dimension().location());
         return Long.MIN_VALUE;
      }
      @Override public void add(Object level, int x, int z, long serial) {
         ((ServerLevel)level).getChunkSource().addRegionTicket(TICKET_TYPE, new ChunkPos(x, z), TICKET_DISTANCE, serial);
      }
      @Override public void renew(Object level, int x, int z, long serial) { add(level, x, z, serial); }
      @Override public void remove(Object level, int x, int z, long serial) {
         ((ServerLevel)level).getChunkSource().removeRegionTicket(TICKET_TYPE, new ChunkPos(x, z), TICKET_DISTANCE, serial);
      }
      @Override public boolean ready(Object level, int x, int z) { return ChunkReadiness.isReady((ServerLevel)level, x, z); }
      @Override public void keepAwake(Object level) { ((ServerLevel)level).resetEmptyTime(); }
      @Override public boolean mayWake(UUID companion, UUID owner, String characterId, CompanionChunkSettings settings) {
         try { return host.mayHold(server, owner, characterId, companion) && ChunkLoadingGlobals.resolve(server.isDedicatedServer(), settings).enabled(); }
         catch (RuntimeException failure) { failure(companion, "wake eligibility", failure); return false; }
      }
      @Override public void becameReady(Object controller, int x, int z) {
         PlayerEngineController current = (PlayerEngineController)controller;
         if (current.getChunkTracker() != null) current.getChunkTracker().onHeldChunkReady(new ChunkPos(x, z));
      }
      @Override public void failure(UUID uuid, String operation, RuntimeException failure) {
         String cause = uuid + ":" + operation + ":" + failure.getClass().getName() + ":" + failure.getMessage();
         if (reported.add(cause)) PlayerEngine.LOGGER.warn("Companion chunk hold {} for {} failed", operation, uuid, failure);
      }
   }
}
