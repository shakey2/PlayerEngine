package com.player2.playerengine.autonomy;

import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.state.HeroGuardTether;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * The server-side entry point of autonomous mode. Answers come from memory; the files are read on first use, at
 * {@link #reload} and after a change made here, so controllers ask every tick and see a change at once. Changes are
 * made on the server thread.
 */
public final class AutonomyService {
   /** What a change did. Only {@link #OK} changed anything; otherwise the old value stays live. */
   public enum UpdateResult {
      OK,
      /** A missing target or an unsafe character id. */
      INVALID_VALUE,
      /** The owner's {@code user-settings.json} is damaged. */
      SETTINGS_UNREADABLE,
      /** The file couldn't be written, or it has a newer schema. */
      SAVE_FAILED
   }

   private static final Map<MinecraftServer, AutonomySession> SESSIONS = new IdentityHashMap<>();

   private AutonomyService() {
   }

   public static void setWorldStart(MinecraftServer server, boolean value) {
      if (server != null) {
         session(server).setWorldStart(value);
      }
   }

   /** False if nobody set one. */
   public static boolean worldStart(MinecraftServer server) {
      return server != null && session(server).worldStart();
   }

   public static AutonomyPulse pulse(MinecraftServer server, UUID owner, String characterId) {
      return server == null ? new AutonomyPulse() : session(server).pulse(owner, characterId);
   }

   /** Reads this companion's two files again; for the moment a body is bound. */
   public static void reload(MinecraftServer server, UUID owner, String characterId) {
      if (server != null) {
         session(server).reload(owner, characterId);
      }
   }

   public static void ownerChanged(MinecraftServer server, UUID owner) {
      if (server != null && owner != null) {
         session(server).ownerChanged(owner);
      }
   }

   public static UpdateResult setOwn(MinecraftServer server, UUID owner, String characterId, boolean value) {
      return server == null ? UpdateResult.INVALID_VALUE : session(server).setOwn(owner, characterId, value);
   }

   /** {@link UpdateResult#SAVE_FAILED} can still have given the order: it then holds in memory. */
   public static UpdateResult giveOrder(MinecraftServer server, UUID owner, String characterId,
                                        CompanionDefaultState state, HeroGuardTether anchor, AutonomyRun by) {
      return server == null ? UpdateResult.INVALID_VALUE
            : session(server).giveOrder(owner, characterId, state, anchor, by);
   }

   /** Called by UserTaskChain only; ends the hold if the pulse says so. */
   public static void jobInstalled(AutonomyRun run) {
      AutonomyPulse pulse = run == null ? null : run.pulse();
      if (pulse == null || pulse.jobInstalled(run) != AutonomyHold.ORDER) {
         return;
      }
      for (AutonomySession session : sessions()) {
         session.removeOrderOf(pulse);
      }
   }

   /**
    * The one way to report the end of a run: its pulse takes the note, and a write of that companion that failed
    * before (also the removal of an order) is tried again at once. Does nothing for {@link AutonomyRun#NONE}.
    */
   public static void ended(AutonomyRun run, CommandNote note) {
      AutonomyPulse pulse = run == null ? null : run.pulse();
      if (pulse == null) {
         return;
      }
      pulse.ended(run, note);
      for (AutonomySession session : sessions()) {
         session.retryUnsavedOf(pulse);
      }
   }

   public static void endOrder(MinecraftServer server, UUID owner, String characterId) {
      if (server != null) {
         session(server).endOrder(owner, characterId);
      }
   }

   /** Also without a body. */
   public static boolean effective(MinecraftServer server, UUID owner, String characterId) {
      return server != null && session(server).effective(owner, characterId);
   }

   /** The order that counts now, also one that could not be saved; empty while autonomy is off. */
   public static Optional<AutonomyOrder> order(MinecraftServer server, UUID owner, String characterId) {
      return server == null ? Optional.empty() : session(server).order(owner, characterId);
   }

   public static void setSetupHold(MinecraftServer server, UUID owner, boolean held) {
      if (server != null) {
         session(server).setSetupHold(owner, held);
      }
   }

   public static boolean setupHeld(MinecraftServer server, UUID owner) {
      return server != null && session(server).setupHeld(owner);
   }

   /** How often the owner's setup hold has begun, counted when it is set (round 5). */
   public static long setupStarts(MinecraftServer server, UUID owner) {
      return server == null ? 0L : session(server).setupStarts(owner);
   }

   public static void forget(MinecraftServer server, UUID owner, String characterId) {
      if (server != null) {
         session(server).forget(owner, characterId);
      }
   }

   public static void ownerLeft(MinecraftServer server, UUID owner) {
      if (server != null) {
         session(server).ownerLeft(owner);
      }
   }

   public static synchronized void serverStopped(MinecraftServer server) {
      AutonomySession session = SESSIONS.remove(server);
      if (session != null) {
         session.close();
      }
   }

   /**
    * For the self-test, which has no server: {@link #jobInstalled} and {@link #ended} see this session until
    * {@code serverStopped(null)}.
    */
   static synchronized void register(AutonomySession session) {
      SESSIONS.put(null, session);
   }

   private static synchronized AutonomySession session(MinecraftServer server) {
      return SESSIONS.computeIfAbsent(server,
            running -> new AutonomySession(running.getWorldPath(LevelResource.ROOT)));
   }

   private static synchronized List<AutonomySession> sessions() {
      return List.copyOf(SESSIONS.values());
   }
}
