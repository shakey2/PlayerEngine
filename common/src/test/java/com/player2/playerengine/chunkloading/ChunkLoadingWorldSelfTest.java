package com.player2.playerengine.chunkloading;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.utils.BetterBlockPos;
import com.player2.playerengine.automaton.process.BackfillProcess;
import com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor;
import com.player2.playerengine.automaton.utils.player.EntityContext;
import com.player2.playerengine.trackers.SimpleChunkTracker;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import dev.architectury.event.events.common.ChunkEvent;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.SystemReport;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Offline JVM, fake level. What "loaded" means for the world, with a tripwire on every chunk read that can wait. */
public final class ChunkLoadingWorldSelfTest {
   private static final ChunkPos READY = new ChunkPos(2, 3);
   /** Requested, not ready: vanilla's hasChunk is already true. */
   private static final ChunkPos LOADING = new ChunkPos(-1, -2);
   private static final ChunkPos ABSENT = new ChunkPos(7, -7);

   private interface Member {
      void run() throws Exception;
   }

   public static void main(String[] args) throws Exception {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      AssertionError failures = new AssertionError("Chunk loading world checks failed");
      run(failures, "readiness", ChunkLoadingWorldSelfTest::checkReadiness);
      run(failures, "status height and UUID", ChunkLoadingWorldSelfTest::checkStatus);
      run(failures, "load events", ChunkLoadingWorldSelfTest::checkLoadEvents);
      run(failures, "feetPos", ChunkLoadingWorldSelfTest::checkFeetPos);
      run(failures, "backfill", ChunkLoadingWorldSelfTest::checkBackfill);
      run(failures, "real tickets", RealTicketHarness::checkTickets);
      run(failures, "partial vanilla ticket calls", RealTicketHarness::checkPartialCalls);
      run(failures, "companion holds", ChunkLoadingWorldSelfTest::checkCompanionHolds);
      if (failures.getSuppressed().length != 0) throw failures;
      System.out.println("chunkLoadingWorldSelfTest: all checks passed");
   }

   private static void run(AssertionError failures, String name, Member member) {
      try {
         member.run();
      } catch (Exception | AssertionError failure) {
         failures.addSuppressed(new AssertionError(name, failure));
      }
   }

   private static void checkReadiness() throws Exception {
      World world = world();
      world.chunks.ready.add(READY);
      world.chunks.requested.add(LOADING);

      check(ChunkReadiness.isReady(world, READY.x, READY.z), "a ready chunk is ready");
      check(ChunkReadiness.isRequested(world, READY.x, READY.z), "a ready chunk is requested");
      check(!ChunkReadiness.isReady(world, LOADING.x, LOADING.z), "a loading chunk is not ready");
      check(ChunkReadiness.isRequested(world, LOADING.x, LOADING.z), "a loading chunk is requested");
      check(!ChunkReadiness.isReady(world, ABSENT.x, ABSENT.z), "an absent chunk is not ready");
      check(!ChunkReadiness.isRequested(world, ABSENT.x, ABSENT.z), "an absent chunk is not requested");

      check(ChunkReadiness.isReady(world, at(READY, -64)), "the lowest block of a ready chunk");
      check(ChunkReadiness.isReady(world, at(READY, 319)), "the highest block of a ready chunk");
      check(!ChunkReadiness.isReady(world, at(READY, -65)), "below the build height");
      check(!ChunkReadiness.isReady(world, at(READY, 320)), "above the build height");
      check(!ChunkReadiness.isReady(world, at(LOADING, 64)), "a block of a loading chunk");
      world.chunks.ready.add(LOADING);
      // LOADING has negative coordinates, so its blocks check the floor division.
      check(ChunkReadiness.isReady(world, new BlockPos(-1, 64, -17)), "a negative block position");
      world.chunks.ready.remove(LOADING);

      World other = stub(World.class);
      other.otherSource = stub(PlainChunks.class);
      check(!ChunkReadiness.isReady(other, 0, 0), "a level without the accessor is never ready");

      SimpleChunkTracker tracker = new SimpleChunkTracker(controller(world, mob(world, 0.0, 64.0, 0.0)));
      check(tracker.isChunkLoaded(READY) && tracker.isChunkSimulated(READY), "tracker: ready");
      check(!tracker.isChunkLoaded(LOADING) && !tracker.isChunkSimulated(LOADING), "tracker: loading is not loaded");
      check(!tracker.isChunkLoaded(at(LOADING, 64)), "tracker: loading position is not loaded");
      check(world.chunks.blockingReads == 0, "no blocking chunk read");
   }

   private static void checkStatus() throws Exception {
      World world = world();
      world.statusReads = true;
      for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) world.chunks.ready.add(new ChunkPos(x, z));
      for (int y : new int[]{-59, 315}) {
         Mob companion = mob(world, 0, y, 0);
         Field blockPosition = Entity.class.getDeclaredField("blockPosition");
         blockPosition.setAccessible(true);
         blockPosition.set(companion, new BlockPos(0, y, 0));
         Controller controller = controller(world, companion);
         check(!com.player2.playerengine.player2api.status.StatusUtils.getNearbyBlocksString(controller).contains("not loaded"),
               "ready area near build boundary must not claim unloaded at " + y);
         world.chunks.ready.remove(new ChunkPos(-1, -1));
         check(com.player2.playerengine.player2api.status.StatusUtils.getNearbyBlocksString(controller).contains("Part of the area is not loaded."),
               "one unready chunk must be reported at " + y);
         world.chunks.ready.add(new ChunkPos(-1, -1));
      }
      world.entities = new HashMap<>();
      for (int i = 0; i < 9000; i++) world.entities.put(UUID.randomUUID(), mob(world, 100, 64, 100));
      UUID target = UUID.randomUUID();
      world.entities.put(target, mob(world, 3, 64, 4));
      Controller controller = controller(world, mob(world, 0, 64, 0));
      check(com.player2.playerengine.player2api.status.StatusUtils.getDistanceToUUID(controller, target) == 5,
            "known UUID beyond entity scan cap is found directly");
      check(com.player2.playerengine.player2api.status.StatusUtils.getDistanceToUUID(controller, UUID.randomUUID()) == Float.MAX_VALUE,
            "missing UUID retains existing distance result");
      check(world.chunks.blockingReads == 0, "status never loads a chunk");
   }

   private static void checkLoadEvents() throws Exception {
      World world = world();
      World other = world();
      ChunkPos own = new ChunkPos(0, 0);
      ChunkPos seen = new ChunkPos(4, 4);
      ChunkPos elsewhere = new ChunkPos(5, 5);
      world.chunks.ready.addAll(List.of(own, seen, elsewhere));
      Controller controller = controller(world, mob(world, 0.5, 64.0, 0.5));
      SimpleChunkTracker tracker = new SimpleChunkTracker(controller);
      List<ChunkPos> callbacks = new ArrayList<>();
      tracker.addLoadCallback(callbacks::add);

      check(tracker.getLoadedChunks().equals(List.of(own)), "the companion's own chunk needs no load event");

      ChunkEvent.LOAD_DATA.invoker().load(chunkAt(elsewhere), other, null);
      check(callbacks.isEmpty(), "another level's load event runs no callback");
      check(!tracker.getLoadedChunks().contains(elsewhere), "another level's load event adds no chunk");

      ChunkEvent.LOAD_DATA.invoker().load(chunkAt(seen), world, null);
      check(callbacks.equals(List.of(seen)), "this level's load event runs the callback");
      check(Set.copyOf(tracker.getLoadedChunks()).equals(Set.of(own, seen)), "this level's loaded chunks");

      world.chunks.ready.remove(seen);
      world.chunks.requested.add(seen);
      world.chunks.ready.remove(own);
      check(tracker.getLoadedChunks().isEmpty(), "chunks that aren't ready are left out");

      callbacks.clear();
      tracker.onHeldChunkReady(elsewhere);
      check(callbacks.equals(List.of(elsewhere)), "a held chunk that became ready runs the callback");
   }

   /** The real manager from registered controllers to tickets, readiness callbacks and the tracker. */
   private static void checkCompanionHolds() throws Exception {
      Server server = stub(Server.class);
      World world = world();
      world.server = server;
      world.entities = new HashMap<>();
      world.chunks.tickets = new HashMap<>();
      UUID uuid = UUID.randomUUID();
      ChunkPos home = new ChunkPos(-3, 5);
      int area = ChunkOffsets.count(ChunkLoadingPolicy.DEFAULT_RANGE);
      boolean[] allowed = {true};
      CompanionChunkHolds.registerHost((s, owner, character, body) -> allowed[0] && uuid.equals(body));
      try {
         Controller first = companion(world, uuid, home);
         List<ChunkPos> callbacks = new ArrayList<>();
         first.tracker.addLoadCallback(callbacks::add);
         PlayerEngineController.staticControllers.put(uuid, first);
         ticks(server, world, 1);
         check(world.chunks.tickets.isEmpty(), "nothing is added before the ticket clock is seen to run");
         ticks(server, world, 15);
         check(world.chunks.tickets.size() == area && world.chunks.tickets.containsKey(home), "the default area is held");
         check(CompanionChunkHolds.heldChunks(world).equals(world.chunks.tickets.keySet()), "held chunks match the tickets");
         check(callbacks.size() == area && Set.copyOf(callbacks).equals(world.chunks.tickets.keySet()),
               "every held chunk that became ready runs the callback once, ran " + callbacks.size());
         check(Set.copyOf(first.tracker.getLoadedChunks()).equals(world.chunks.tickets.keySet()), "the tracker lists them");
         first.tracker.reset(first);
         check(first.tracker.getLoadedChunks().size() == area, "held chunks are listed without a load event");
         ChunkPos loading = new ChunkPos(home.x + 1, home.z);
         world.chunks.ready.remove(loading);
         check(!first.tracker.getLoadedChunks().contains(loading), "a held chunk that isn't ready is left out");
         world.chunks.ready.add(loading);
         check(world.wakeUps > 0, "the level is kept awake");

         // The body unloads with its chunk and its controller unregisters before the manager runs.
         allowed[0] = false;
         unload(first.mob);
         world.entities.clear();
         PlayerEngineController.staticControllers.remove(uuid);
         ticks(server, world, 15);
         check(world.chunks.tickets.isEmpty(), "an unregistered companion's area is released");
         allowed[0] = true;
         ticks(server, world, CompanionChunkHolds.ELIGIBILITY_TICKS + 1);
         check(world.chunks.tickets.keySet().equals(Set.of(home)), "a dormant companion that may hold again is woken by "
               + "one ticket on its chunk, held " + world.chunks.tickets.size());

         Controller second = companion(world, uuid, home);
         PlayerEngineController.staticControllers.put(uuid, second);
         ticks(server, world, 15);
         check(world.chunks.tickets.size() == area, "the woken companion holds its area again");

         // Its data is deleted while it is unloaded: once known to the manager, once before the manager's next tick.
         for (boolean seen : new boolean[] {true, false}) {
            Controller deleted = PlayerEngineController.staticControllers.get(uuid) instanceof Controller current ? current : null;
            deleted.owner = UUID.randomUUID();
            deleted.characterId = com.player2.playerengine.state.CompanionCharacterId.of("character");
            ticks(server, world, 2);
            unload(deleted.mob);
            world.entities.clear();
            PlayerEngineController.staticControllers.remove(uuid);
            if (seen) {
               // The fake keeps one ticket per chunk, so the old area drains before the wake.
               allowed[0] = false;
               ticks(server, world, 15);
               allowed[0] = true;
               ticks(server, world, CompanionChunkHolds.ELIGIBILITY_TICKS + 1);
               check(world.chunks.tickets.keySet().equals(Set.of(home)), "woken before the deletion");
            }
            CompanionChunkHolds.forgetUnloaded(server, deleted.owner, "character");
            ticks(server, world, 2 * CompanionChunkHolds.ELIGIBILITY_TICKS);
            check(world.chunks.tickets.isEmpty(), "a deleted companion's old body is never woken, seen=" + seen);
            second = companion(world, uuid, home);
            PlayerEngineController.staticControllers.put(uuid, second);
            ticks(server, world, 15);
            check(world.chunks.tickets.size() == area, "a new body holds its area, seen=" + seen);
         }

         // A real removal leaves nothing behind.
         second.mob.health = 0.0F;
         PlayerEngineController.staticControllers.remove(uuid);
         ticks(server, world, CompanionChunkHolds.ELIGIBILITY_TICKS + 15);
         check(world.chunks.tickets.isEmpty(), "a dead companion is neither held nor woken");

         Controller third = companion(world, uuid, home);
         PlayerEngineController.staticControllers.put(uuid, third);
         ticks(server, world, 3);
         check(!CompanionChunkHolds.heldChunks(world).isEmpty(), "held before the stop");
         CompanionChunkHolds.serverStopping(server);
         check(CompanionChunkHolds.heldChunks(world).isEmpty(), "nothing is remembered after the server stopped");
         check(world.chunks.blockingReads == 0, "no blocking chunk read");
      } finally {
         PlayerEngineController.staticControllers.remove(uuid);
         CompanionChunkHolds.serverStopping(server);
         CompanionChunkHolds.registerHost((s, owner, character, body) -> true);
      }
   }

   private static Controller companion(World world, UUID uuid, ChunkPos chunk) throws Exception {
      Mob mob = mob(world, chunk.getMiddleBlockX(), 64.0, chunk.getMiddleBlockZ());
      mob.uuid = uuid;
      mob.health = 20.0F;
      world.entities.put(uuid, mob);
      Controller controller = controller(world, mob);
      controller.tracker = new SimpleChunkTracker(controller);
      return controller;
   }

   /** What the entity manager leaves behind: isRemoved is final and reads this field. */
   private static void unload(Mob mob) throws Exception {
      Field reason = Entity.class.getDeclaredField("removalReason");
      reason.setAccessible(true);
      reason.set(mob, Entity.RemovalReason.UNLOADED_TO_CHUNK);
   }

   private static void ticks(Server server, World world, int count) {
      for (int i = 0; i < count; i++) {
         server.ticks++;
         world.chunks.clock++;
         CompanionChunkHolds.tick(server);
      }
   }

   private static void checkFeetPos() throws Exception {
      // Negative: block (-1, 64, -21) lies in chunk (-1, -2). Positive: block (100, 64, 40) lies in chunk (6, 2).
      checkFeetPos(-0.5, -20.5, new BetterBlockPos(-1, 64, -21), new ChunkPos(-1, -2));
      checkFeetPos(100.5, 40.5, new BetterBlockPos(100, 64, 40), new ChunkPos(6, 2));
   }

   private static void checkFeetPos(double x, double z, BetterBlockPos feet, ChunkPos chunk) throws Exception {
      World world = world();
      // BetterBlockPos.toString needs loader-only settings, so the messages name a plain BlockPos.
      String where = new BlockPos(feet).toShortString();
      world.chunks.ready.add(chunk);
      world.chunks.chunk.states = Map.of(feet, Blocks.STONE_SLAB.defaultBlockState());
      EntityContext context = new EntityContext(mob(world, x, 64.0, z));
      BetterBlockPos onSlab = context.feetPos();
      check(world.chunks.asked.equals(List.of(chunk)), "feetPos asks for the feet's chunk " + chunk
            + ", asked " + world.chunks.asked);
      check(onSlab.equals(feet.up()), "on a slab the feet are one higher at " + where);

      world.chunks.chunk.states = Map.of();
      check(context.feetPos().equals(feet), "without a slab the feet stay at " + where);
      world.chunks.ready.clear();
      world.chunks.chunk.states = Map.of(feet, Blocks.STONE_SLAB.defaultBlockState());
      check(context.feetPos().equals(feet), "an unready chunk is not read at " + where);
      check(world.chunks.blockingReads == 0, "no blocking chunk read");
   }

   private static void checkBackfill() throws Exception {
      World world = world();
      world.chunks.ready.add(READY);
      world.chunks.requested.add(LOADING);
      BlockState stone = Blocks.STONE.defaultBlockState();
      Map<BlockPos, BlockState> remembered = new HashMap<>();
      remembered.put(at(READY, 64), stone);
      remembered.put(at(LOADING, 64), stone);
      remembered.put(at(ABSENT, 64), stone);

      BackfillProcess.dropUnreadyPositions(remembered, world);

      check(remembered.equals(Map.of(at(READY, 64), stone)), "only ready positions remain: " + remembered.keySet());
      check(world.chunks.blockingReads == 0, "no blocking chunk read");
   }

   private static BlockPos at(ChunkPos chunk, int y) {
      return new BlockPos(chunk.getMinBlockX() + 5, y, chunk.getMinBlockZ() + 5);
   }

   private static void check(boolean condition, String message) {
      if (!condition) throw new AssertionError(message);
   }

   // Skip constructors that require a running server. Only the overridden boundaries are used.
   private static <T> T stub(Class<T> type) throws Exception {
      Field field = Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return type.cast(((Unsafe)field.get(null)).allocateInstance(type));
   }

   private static World world() throws Exception {
      World world = stub(World.class);
      world.chunks = stub(Chunks.class);
      world.chunks.ready = new HashSet<>();
      world.chunks.requested = new HashSet<>();
      world.chunks.asked = new ArrayList<>();
      world.chunks.chunk = stub(Chunk.class);
      world.chunks.chunk.states = Map.of();
      return world;
   }

   private static Chunk chunkAt(ChunkPos pos) throws Exception {
      Chunk chunk = stub(Chunk.class);
      chunk.pos = pos;
      return chunk;
   }

   private static Mob mob(World world, double x, double y, double z) throws Exception {
      Mob mob = stub(Mob.class);
      mob.world = world;
      // getX, getY and getZ are final and read this field.
      Field position = Entity.class.getDeclaredField("position");
      position.setAccessible(true);
      position.set(mob, new Vec3(x, y, z));
      return mob;
   }

   private static Controller controller(World world, Mob mob) throws Exception {
      Controller controller = stub(Controller.class);
      controller.world = world;
      controller.mob = mob;
      return controller;
   }

   private static final class Controller extends PlayerEngineController {
      World world;
      Mob mob;
      SimpleChunkTracker tracker;
      UUID owner;
      com.player2.playerengine.state.CompanionCharacterId characterId;
      private Controller() { super(null, null, null); }
      @Override public UUID getCompanionOwnerUuid() { return owner; }
      @Override public com.player2.playerengine.state.CompanionCharacterId getCompanionCharacterId() { return characterId; }
      @Override public Mob getPlayer() { return mob; }
      @Override public Mob getEntity() { return mob; }
      @Override public SimpleChunkTracker getChunkTracker() { return tracker; }
      @Override public ServerLevel getWorld() { return world; }
   }

   private static final class Mob extends Zombie {
      World world;
      UUID uuid;
      float health;
      private Mob() { super(null); }
      @Override public UUID getUUID() { return uuid; }
      @Override public float getHealth() { return health; }
      @Override public ServerLevel level() { return world; }
      @Override public ChunkPos chunkPosition() { return new ChunkPos(BlockPos.containing(position())); }
   }

   private static final class World extends ServerLevel {
      Chunks chunks;
      ServerChunkCache otherSource;
      Server server;
      Map<UUID, Entity> entities;
      int wakeUps;
      boolean statusReads;
      private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
      @Override public MinecraftServer getServer() { return server; }
      @Override public Entity getEntity(UUID id) { return entities.get(id); }
      @Override public void resetEmptyTime() { wakeUps++; }
      @Override public ServerChunkCache getChunkSource() { return chunks != null ? chunks : otherSource; }
      @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
      @Override public BlockState getBlockState(BlockPos pos) {
         if (!statusReads) throw new AssertionError("Blocking Level read");
         check(!isOutsideBuildHeight(pos), "status reads only inside build height");
         check(chunks.ready.contains(new ChunkPos(pos)), "status reads only ready chunks");
         return Blocks.AIR.defaultBlockState();
      }
   }

   private static final class Chunks extends ServerChunkCache implements ServerChunkManagerAccessor, TicketClock {
      Set<ChunkPos> ready;
      /** Chunks that are requested but not ready; every ready chunk counts as requested too. */
      Set<ChunkPos> requested;
      List<ChunkPos> asked;
      Chunk chunk;
      int blockingReads;
      long clock;
      Map<ChunkPos, Object> tickets;
      private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
      @Override public long playerengine$ticketClock() { return clock; }
      // A chunk is ready as soon as it has a ticket.
      @Override public <T> void addRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T key) {
         tickets.put(pos, key);
         ready.add(pos);
      }
      @Override public <T> void removeRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T key) {
         if (tickets.remove(pos, key)) ready.remove(pos);
      }
      @Override public LevelChunk automatone$getChunkNow(int x, int z) {
         ChunkPos pos = new ChunkPos(x, z);
         asked.add(pos);
         return ready.contains(pos) ? chunk : null;
      }
      @Override public boolean hasChunk(int x, int z) {
         ChunkPos pos = new ChunkPos(x, z);
         return ready.contains(pos) || requested.contains(pos);
      }
      @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
         blockingReads++;
         throw new AssertionError("Blocking chunk read");
      }
   }

   private static final class Server extends MinecraftServer {
      int ticks;
      private Server() { super(null, null, null, null, null, null, null, null); }
      @Override public int getTickCount() { return ticks; }
      @Override public boolean isDedicatedServer() { return false; }
      @Override protected boolean initServer() { throw new AssertionError("No live server"); }
      @Override public int getOperatorUserPermissionLevel() { return 4; }
      @Override public int getFunctionCompilationLevel() { return 2; }
      @Override public boolean shouldRconBroadcast() { return false; }
      @Override protected SampleLogger getTickTimeLogger() { return null; }
      @Override public boolean isTickTimeLoggingEnabled() { return false; }
      @Override public SystemReport fillServerSystemReport(SystemReport report) { return report; }
      @Override public int getRateLimitPacketsPerSecond() { return 0; }
      @Override public boolean isEpollEnabled() { return false; }
      @Override public boolean isCommandBlockEnabled() { return false; }
      @Override public boolean isPublished() { return false; }
      @Override public boolean shouldInformAdmins() { return false; }
      @Override public boolean isSingleplayerOwner(com.mojang.authlib.GameProfile profile) { return false; }
   }

   private static final class PlainChunks extends ServerChunkCache {
      private PlainChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
      @Override public boolean hasChunk(int x, int z) { return true; }
   }

   private static final class Chunk extends LevelChunk {
      Map<BlockPos, BlockState> states;
      ChunkPos pos;
      private Chunk() { super(null, (ChunkPos)null); }
      @Override public ChunkPos getPos() { return pos; }
      @Override public BlockState getBlockState(BlockPos position) {
         return states.getOrDefault(position, Blocks.AIR.defaultBlockState());
      }
   }
}
