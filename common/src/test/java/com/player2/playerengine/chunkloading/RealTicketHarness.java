package com.player2.playerengine.chunkloading;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.TickingTracker;
import net.minecraft.util.SortedArraySet;
import net.minecraft.world.level.ChunkPos;

/** Real vanilla distance manager; no server, world load, mixin, forced-tick API or fake ticket implementation. */
final class RealTicketHarness extends DistanceManager {
   private long purges;
   private static final Field COUNTER = field(DistanceManager.class, "ticketTickCounter");
   private static final Field TICKETS = field(DistanceManager.class, "tickets");
   private static final Field STAMP = field(Ticket.class, "createdTick");
   private static final Field KEY = field(Ticket.class, "key");
   private static final Field TICKING = field(DistanceManager.class, "tickingTicketsTracker");
   private static final Field SIMULATION_TICKETS = field(TickingTracker.class, "tickets");

   /** Fail at the actual second vanilla store call, after DistanceManager has changed the first store. */
   private static final class SplitTracker extends TickingTracker {
      boolean failAddition, failRemoval;
      private boolean watched(long pos, Ticket<?> ticket) {
         return pos == 0 && ticket.getType() == CompanionChunkHolds.TICKET_TYPE && number(KEY, ticket) > 0;
      }
      @Override public void addTicket(long pos, Ticket<?> ticket) {
         if (failAddition && watched(pos, ticket)) {
            failAddition = false; throw new IllegalStateException("between vanilla addition stores");
         }
         super.addTicket(pos, ticket);
      }
      @Override public void removeTicket(long pos, Ticket<?> ticket) {
         if (failRemoval && watched(pos, ticket)) {
            failRemoval = false; throw new IllegalStateException("between vanilla removal stores");
         }
         super.removeTicket(pos, ticket);
      }
   }

   RealTicketHarness() { super(Runnable::run, Runnable::run); }
   @Override protected boolean isChunkToRemove(long pos) { return false; }
   @Override protected ChunkHolder getChunk(long pos) { return null; }
   @Override protected ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder holder, int oldLevel) { return null; }

   @Override public void purgeStaleTickets() {
      super.purgeStaleTickets();
      purges++;
      check(number(COUNTER, this) == purges, "purge count equals vanilla's private ticket clock");
   }

   long clock() { return purges; }

   @SuppressWarnings("unchecked")
   List<Ticket<?>> at(ChunkPos pos) {
      return at(TICKETS, this, pos);
   }

   @SuppressWarnings("unchecked")
   private static List<Ticket<?>> at(Field store, Object owner, ChunkPos pos) {
      Map<Long, SortedArraySet<Ticket<?>>> tickets = (Map<Long, SortedArraySet<Ticket<?>>>) get(store, owner);
      SortedArraySet<Ticket<?>> found = tickets.get(pos.toLong());
      return found == null ? List.of() : new ArrayList<>(found);
   }

   private static Field field(Class<?> type, String name) {
      try { Field field = type.getDeclaredField(name); field.setAccessible(true); return field; }
      catch (ReflectiveOperationException e) { throw new AssertionError(e); }
   }
   private static Object get(Field field, Object target) {
      try { return field.get(target); } catch (IllegalAccessException e) { throw new AssertionError(e); }
   }
   private static void set(Field field, Object target, Object value) {
      try { field.set(target, value); } catch (IllegalAccessException e) { throw new AssertionError(e); }
   }
   private static long number(Field field, Object target) { return ((Number)get(field, target)).longValue(); }
   private static void check(boolean success, String text) { if (!success) throw new AssertionError(text); }

   private static final class PartialCall {
      final RealTicketHarness manager = new RealTicketHarness();
      final SplitTracker ticking = new SplitTracker();
      final ChunkPos origin = new ChunkPos(0, 0);
      final UUID uuid = UUID.randomUUID(), owner = UUID.randomUUID();
      final Object controller = new Object(), entity = new Object();
      final ChunkHoldLedger ledger;
      long serverTick;
      int x, failures;
      boolean enabled = true;
      PartialCall() {
         set(TICKING, manager, ticking);
         ledger = new ChunkHoldLedger(new ChunkTicketPort() {
            @Override public long ticketClock(Object level) { return manager.clock(); }
            @Override public void add(Object level, int x, int z, long serial) {
               manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, new ChunkPos(x, z), CompanionChunkHolds.TICKET_DISTANCE, serial);
            }
            @Override public void renew(Object level, int x, int z, long serial) { add(level, x, z, serial); }
            @Override public void remove(Object level, int x, int z, long serial) {
               manager.removeRegionTicket(CompanionChunkHolds.TICKET_TYPE, new ChunkPos(x, z), CompanionChunkHolds.TICKET_DISTANCE, serial);
            }
            @Override public boolean ready(Object level, int x, int z) { return true; }
            @Override public void keepAwake(Object level) { }
            @Override public boolean mayWake(UUID companion, UUID owner, String id, CompanionChunkSettings settings) { return false; }
            @Override public void becameReady(Object controller, int x, int z) { }
            @Override public void failure(UUID uuid, String operation, RuntimeException cause) { failures++; }
         });
         manager.updateChunkForced(origin, true);
      }
      void step() {
         manager.purgeStaleTickets();
         // A different companion's live lease on precisely the same chunk, outside this ledger.
         manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, origin, CompanionChunkHolds.TICKET_DISTANCE, -9L);
         ledger.tick(++serverTick, List.of(new ChunkHoldLedger.Subject(uuid, owner, "partial", manager, controller, entity,
               x, 0, 5, enabled, ChunkHoldLedger.Presence.LIVE, CompanionChunkSettings.UNSET)));
      }
   }

   static void checkPartialCalls() {
      AssertionError failures = new AssertionError("Partial vanilla ticket calls failed");
      for (String operation : new String[] {"remove", "add", "renew"}) {
         try { checkPartialCall(operation); }
         catch (RuntimeException | AssertionError e) { failures.addSuppressed(new AssertionError(operation, e)); }
      }
      try { checkStoppedManagerBoundary(); }
      catch (RuntimeException | AssertionError e) { failures.addSuppressed(new AssertionError("stopped manager", e)); }
      if (failures.getSuppressed().length != 0) throw failures;
   }

   private static void checkStoppedManagerBoundary() {
      RealTicketHarness manager = new RealTicketHarness(); SplitTracker ticking = new SplitTracker();
      set(TICKING, manager, ticking); ChunkPos pos = new ChunkPos(0, 0);
      manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 1L);
      ticking.failRemoval = true;
      boolean threw = false;
      try { manager.removeRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 1L); }
      catch (IllegalStateException expected) { threw = true; }
      check(threw && manager.at(pos).isEmpty(), "stopped-manager boundary removed only the loading ticket");
      // Without manager recovery, vanilla alone has no route to this simulation-only entry.
      for (int i = 0; i < CompanionChunkHolds.LEASE_TICKS * 2; i++) manager.purgeStaleTickets();
      ticking.runAllUpdates();
      check(at(SIMULATION_TICKETS, ticking, pos).size() == 1 && ticking.getLevel(pos) == 31,
            "no autonomous lease guarantee for simulation-only tickets while the manager is stopped");
      manager.removeRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 1L);
      ticking.runAllUpdates();
      check(at(SIMULATION_TICKETS, ticking, pos).isEmpty() && ticking.getLevel(pos) > 31,
            "a returned idempotent exact-serial removal restores both stores");
   }

   private static void checkPartialCall(String operation) {
      PartialCall s = new PartialCall(); s.step();
      if (operation.equals("add")) { s.ticking.failAddition = true; s.step(); }
      else {
         for (int i = 0; i < 4; i++) s.step();
         check(s.manager.at(s.origin).size() == 3 && at(SIMULATION_TICKETS, s.ticking, s.origin).size() == 3,
               "both stores contain own, other companion and forced tickets");
         if (operation.equals("remove")) { s.ticking.failRemoval = true; s.x = 100; }
         else s.ticking.failAddition = true;
         for (int i = 0; (s.ticking.failRemoval || s.ticking.failAddition) && i < ChunkHoldLedger.RENEW_TICKS + 10; i++) s.step();
      }
      check(s.failures == 1 && !s.ticking.failRemoval && !s.ticking.failAddition, "fault happened at the second vanilla store");
      if (operation.equals("remove")) {
         check(s.manager.at(s.origin).size() == 2 && at(SIMULATION_TICKETS, s.ticking, s.origin).size() == 3,
               "removal fault leaves a real simulation-only ticket");
      }
      s.enabled = false;
      for (int i = 0; i < CompanionChunkHolds.LEASE_TICKS + 5; i++) s.step();
      check(s.ledger.leases().isEmpty(), "recovered ledger drains after " + operation);
      List<Ticket<?>> loading = s.manager.at(s.origin), simulation = at(SIMULATION_TICKETS, s.ticking, s.origin);
      for (List<Ticket<?>> store : List.of(loading, simulation)) {
         check(store.size() == 2 && store.stream().anyMatch(t -> t.getType() == TicketType.FORCED)
               && store.stream().anyMatch(t -> t.getType() == CompanionChunkHolds.TICKET_TYPE && number(KEY, t) == -9L),
               "recovery clears own serial in both stores and preserves foreign and forced tickets: " + operation);
      }
      s.ticking.runAllUpdates();
      check(s.ticking.getLevel(s.origin) == 31, "surviving tickets retain ticking level 31");
      s.manager.removeRegionTicket(CompanionChunkHolds.TICKET_TYPE, s.origin, CompanionChunkHolds.TICKET_DISTANCE, -9L);
      s.ticking.runAllUpdates();
      check(s.ticking.getLevel(s.origin) == 31, "forced ticket still ticks after other companion leaves");
      s.manager.updateChunkForced(s.origin, false); s.ticking.runAllUpdates();
      check(s.ticking.getLevel(s.origin) > 31 && s.manager.at(s.origin).isEmpty()
            && at(SIMULATION_TICKETS, s.ticking, s.origin).isEmpty(), "no orphan simulation authority after recovery");
   }

   static void checkTickets() {
      // 1.20.1 propagates level-31 tickets fourteen chunks beyond the held square.
      int border = ChunkLevel.MAX_LEVEL - 31;
      check(border == 14, "1.20.1 generation border is 14 chunks");
      int[] touched = {1_521, 2_809, 8_649};
      int rangeIndex = 0;
      for (int range : new int[] {5, 12, 32}) {
         int width = 2 * (range + border) + 1;
         check(width * width == touched[rangeIndex++], "1.20.1 touched area at range " + range);
         RealTicketHarness manager = new RealTicketHarness();
         manager.purgeStaleTickets();
         for (int i = 0; i < ChunkOffsets.count(range); i++) {
            ChunkPos pos = new ChunkPos(ChunkOffsets.dx(i), ChunkOffsets.dz(i));
            manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 17L);
            List<Ticket<?>> tickets = manager.at(pos);
            check(tickets.size() == 1 && tickets.get(0).getType() == CompanionChunkHolds.TICKET_TYPE,
                  "one companion ticket across the whole square " + range);
            check(tickets.get(0).getTicketLevel() == 31, "entity-ticking level 31");
            check(number(STAMP, tickets.get(0)) == manager.clock(), "stamped by the purge clock");
         }
         net.minecraft.server.level.TickingTracker ticking = (net.minecraft.server.level.TickingTracker)get(TICKING, manager);
         ticking.runAllUpdates();
         for (int i = 0; i < ChunkOffsets.count(range); i++)
            check(ticking.getLevel(new ChunkPos(ChunkOffsets.dx(i), ChunkOffsets.dz(i))) == 31,
                  "region ticket also enters the simulation tracker");
         for (int i = 0; i < 200; i++) manager.purgeStaleTickets();
         check(manager.at(new ChunkPos(0, 0)).size() == 1, "still exists at age 200");
         // No purge: a frozen game cannot age a ticket.
         for (int i = 0; i < 3000; i++) check(manager.at(new ChunkPos(0, 0)).size() == 1, "frozen ticket");
         manager.purgeStaleTickets();
         check(manager.at(new ChunkPos(0, 0)).isEmpty(), "ends at age 201");
      }
      RealTicketHarness manager = new RealTicketHarness();
      ChunkPos pos = new ChunkPos(-2, -3);
      manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 1L);
      for (int i = 0; i < 199; i++) manager.purgeStaleTickets();
      manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 1L);
      check(manager.at(pos).size() == 1 && number(STAMP, manager.at(pos).get(0)) == 199, "renewal stamps existing ticket");
      for (int i = 0; i < 200; i++) manager.purgeStaleTickets();
      check(manager.at(pos).size() == 1, "renewal's age 200");
      manager.purgeStaleTickets();
      check(manager.at(pos).isEmpty(), "renewal's age 201");
      manager.updateChunkForced(pos, true);
      manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 2L);
      manager.addRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 3L);
      manager.removeRegionTicket(CompanionChunkHolds.TICKET_TYPE, pos, CompanionChunkHolds.TICKET_DISTANCE, 2L);
      check(manager.at(pos).size() == 2, "only own serial removed");
      check(manager.at(pos).stream().anyMatch(t -> t.getType() == TicketType.FORCED), "player forced ticket survives");
      check(manager.at(pos).stream().anyMatch(t -> t.getType() == CompanionChunkHolds.TICKET_TYPE && number(KEY, t) == 3),
            "other companion survives");
      manager.removeTicketsOnClosing();
      check(manager.at(pos).isEmpty(), "vanilla closing removes unsaved companion and forced runtime tickets");
   }
}
