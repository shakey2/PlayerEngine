package com.player2.playerengine.chunkloading;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Deterministic production-ledger simulations. Purges and server ticks are deliberately independent. */
public final class ChunkHoldLedgerSelfTest {
   private record Key(Object level, long pos, long serial) {
      @Override public int hashCode() { return mixedPosition(level, pos) * 31 + Long.hashCode(serial); }
   }
   private record Place(Object level, long pos) {
      @Override public int hashCode() { return mixedPosition(level, pos); }
   }
   private static int mixedPosition(Object level, long pos) {
      return System.identityHashCode(level) ^ Integer.rotateLeft((int)pos * 0x9e3779b9, 16) ^ (int)(pos >>> 32) * 0x85ebca6b;
   }
   private static final class Body {
      final UUID uuid = UUID.randomUUID();
      UUID owner = UUID.randomUUID();
      Object level;
      Object controller = new Object(), entity = new Object();
      int x, z, range;
      boolean enabled = true;
      ChunkHoldLedger.Presence presence = ChunkHoldLedger.Presence.LIVE;
      Body(Object level, int range) { this.level = level; this.range = range; }
      ChunkHoldLedger.Subject subject() {
         return new ChunkHoldLedger.Subject(uuid, owner, "character", level, controller, entity, x, z, range,
               enabled, presence, CompanionChunkSettings.UNSET);
      }
   }

   private static final class Port implements ChunkTicketPort {
      final Map<Key, Long> tickets = new HashMap<>();
      // Vanilla purges through the loading store only. A simulation-only entry has no lease purge.
      final Set<Key> simulationTickets = new HashSet<>();
      final Map<Key, Long> birth = new HashMap<>();
      final Map<Place, Long> requestedAt = new HashMap<>();
      final Map<Object, Long> clocks = new IdentityHashMap<>();
      final Map<Object, Long> awake = new IdentityHashMap<>();
      final Map<Long, Integer> renewals = new HashMap<>();
      final Map<Key, Integer> additions = new HashMap<>();
      final Map<Key, Integer> removals = new HashMap<>();
      final Set<Key> releaseFailures = new HashSet<>();
      final Set<Key> failedAdds = new HashSet<>();
      final Set<Key> expiredUncertain = new HashSet<>();
      final Set<Key> apartRetries = new HashSet<>();
      final Set<Key> retriedThisTick = new HashSet<>();
      long serverTick;
      int added, removed, exemptRemovals, retriedRemovals, expired, callbacks, logged, wakeChecks, timeouts;
      int delay; // -1 never ready; positive 5..11 ticks by coordinate; zero immediately ready.
      boolean wake = true;
      UUID neverWake;
      String throwOperation;
      boolean throwAfter;
      boolean throwBetween, faultAll, failAllRemovals;
      boolean hadTicketFailure;
      boolean persistent;
      boolean failCleanup;
      boolean failReadyCallback, failNextReadiness;
      Key faultKey;

      @Override public long ticketClock(Object level) { return clocks.computeIfAbsent(level, ignored -> 0L); }
      void purge() {
         clocks.replaceAll((level, clock) -> clock + 1);
         expired = 0;
         tickets.entrySet().removeIf(e -> {
            boolean timeout = ticketClock(e.getKey().level) - e.getValue() > CompanionChunkHolds.LEASE_TICKS;
            if (timeout) { expired++; birth.remove(e.getKey()); simulationTickets.remove(e.getKey()); }
            return timeout;
         });
      }
      void begin() {
         serverTick++; added = removed = exemptRemovals = retriedRemovals = expired = 0;
         renewals.clear(); failedAdds.clear(); expiredUncertain.clear(); apartRetries.clear(); retriedThisTick.clear();
      }
      boolean fault(String operation, Key key) {
         if (operation.equals("remove") && failAllRemovals) { hadTicketFailure = true; return true; }
         if (!operation.equals(throwOperation) || (!faultAll && faultKey != null && !faultKey.equals(key))) return false;
         faultKey = key;
         hadTicketFailure = true;
         if (!persistent) throwOperation = null;
         return true;
      }
      @Override public void add(Object level, int x, int z, long serial) {
         Key key = new Key(level, ChunkHoldLedger.pos(x, z), serial);
         added++; additions.merge(key, 1, Integer::sum);
         boolean fail = fault("add", key);
         if (fail) failedAdds.add(key);
         if (fail && !throwAfter && !throwBetween) throw new IllegalStateException("injected add before");
         tickets.put(key, ticketClock(level)); birth.putIfAbsent(key, serverTick);
         requestedAt.putIfAbsent(new Place(level, key.pos), serverTick);
         if (fail && throwBetween) throw new IllegalStateException("injected add between stores");
         simulationTickets.add(key);
         if (fail) throw new IllegalStateException("injected add after");
      }
      @Override public void renew(Object level, int x, int z, long serial) {
         Key key = new Key(level, ChunkHoldLedger.pos(x, z), serial);
         renewals.merge(serial, 1, Integer::sum);
         boolean fail = fault("renew", key);
         if (fail && !throwAfter && !throwBetween) throw new IllegalStateException("injected renew before");
         tickets.put(key, ticketClock(level)); birth.putIfAbsent(key, serverTick);
         requestedAt.putIfAbsent(new Place(level, key.pos), serverTick);
         if (fail && throwBetween) throw new IllegalStateException("injected renew between stores");
         simulationTickets.add(key);
         if (fail) throw new IllegalStateException("injected renew after");
      }
      @Override public void remove(Object level, int x, int z, long serial) {
         Key key = new Key(level, ChunkHoldLedger.pos(x, z), serial);
         removed++; removals.merge(key, 1, Integer::sum);
         // Classify exemptions from the pre-tick ledger, rather than disabling the budget after any fault.
         if (failedAdds.remove(key) || expiredUncertain.remove(key)) exemptRemovals++;
         else if (apartRetries.contains(key)) {
            exemptRemovals++; retriedRemovals++;
            check(retriedThisTick.add(key), "set-apart hold retried at most once per server tick");
         }
         boolean fail = fault("remove", key);
         if (failCleanup) { failCleanup = false; hadTicketFailure = true; throw new IllegalStateException("injected cleanup failure"); }
         if (fail) releaseFailures.add(key);
         if (fail && !throwAfter && !throwBetween) throw new IllegalStateException("injected remove before");
         tickets.remove(key); birth.remove(key);
         if (fail && throwBetween) throw new IllegalStateException("injected remove between stores");
         simulationTickets.remove(key);
         if (fail) throw new IllegalStateException("injected remove after");
      }
      @Override public boolean ready(Object level, int x, int z) {
         if (failNextReadiness) { failNextReadiness = false; throw new IllegalStateException("injected readiness query"); }
         return isReady(level, x, z);
      }
      boolean isReady(Object level, int x, int z) {
         if (delay < 0) return false;
         if (delay == 0) return true;
         Long birthTick = requestedAt.get(new Place(level, ChunkHoldLedger.pos(x, z)));
         return birthTick != null && serverTick - birthTick >= 5 + Math.floorMod(x * 31 + z, 7);
      }
      @Override public void keepAwake(Object level) { awake.put(level, serverTick); }
      @Override public boolean mayWake(UUID companion, UUID owner, String characterId, CompanionChunkSettings settings) {
         wakeChecks++; return wake && !companion.equals(neverWake);
      }
      @Override public void becameReady(Object controller, int x, int z) {
         callbacks++;
         if (failReadyCallback) throw new IllegalStateException("injected ready callback");
      }
      @Override public void failure(UUID uuid, String operation, RuntimeException failure) {
         logged++; if (operation.equals("wake timeout")) timeouts++;
      }
   }

   private static final class Simulation {
      final Object overworld = new Object(), nether = new Object();
      final Port port = new Port();
      final ChunkHoldLedger ledger = new ChunkHoldLedger(port);
      final List<Body> bodies = new ArrayList<>();
      int maxExpiry;
      boolean expectHealthy = true;
      Simulation(int companions, int range, int delay) {
         port.delay = delay;
         port.ticketClock(overworld); port.ticketClock(nether);
         for (int i = 0; i < companions; i++) {
            Body body = new Body(overworld, range); body.x = i * 100; bodies.add(body);
         }
      }
      void step() { step(true, true); }
      void step(boolean purge, boolean manager) {
         port.begin(); if (purge) port.purge();
         maxExpiry = Math.max(maxExpiry, port.expired);
         if (manager) {
            // No expiry-removal exemptions exist before a ticket call has thrown. Avoid a second full snapshot
            // in the large healthy simulations; verify() still checks both stores and every budget every tick.
            if (port.hadTicketFailure) for (ChunkHoldLedger.Lease lease : ledger.leases()) {
               if (lease.setApart() && port.ticketClock(lease.level()) - Math.max(lease.stamp(), lease.possibleStamp()) > CompanionChunkHolds.LEASE_TICKS)
                  port.apartRetries.add(new Key(lease.level(), ChunkHoldLedger.pos(lease.x(), lease.z()), lease.serial()));
               else if (!lease.setApart() && lease.possibleStamp() >= 0 && port.ticketClock(lease.level()) - lease.stamp() > CompanionChunkHolds.LEASE_TICKS)
                  port.expiredUncertain.add(new Key(lease.level(), ChunkHoldLedger.pos(lease.x(), lease.z()), lease.serial()));
            }
            ledger.tick(port.serverTick, bodies.stream().map(Body::subject).toList());
            verify();
         }
      }
      void steps(int n) { for (int i = 0; i < n; i++) step(); }
      void verify() {
         Map<UUID, Integer> held = new HashMap<>(), pending = new HashMap<>(), renewed = new HashMap<>();
         Map<Long, UUID> serials = new HashMap<>();
         Set<Key> recorded = new HashSet<>();
         int ordinary = 0;
         for (ChunkHoldLedger.Lease lease : ledger.leases()) {
            Key key = new Key(lease.level(), ChunkHoldLedger.pos(lease.x(), lease.z()), lease.serial());
            recorded.add(key);
            Long actual = port.tickets.get(key);
            boolean uncertain = lease.possibleStamp() >= 0 || lease.setApart();
            // A throwing operation has two legal outcomes. Confirmed operations must match exactly.
            if (!uncertain) {
               check(actual != null && actual == lease.stamp(), "port timestamp equals ledger confirmed stamp");
               check(port.simulationTickets.contains(key), "confirmed hold also exists in simulation store");
               ordinary++;
            } else {
               if (!lease.setApart()) check(actual != null && port.simulationTickets.contains(key), "throwing renewal must retain both tickets");
               if (actual != null)
                  check(actual == lease.stamp() || (actual >= lease.stamp() && actual <= lease.possibleStamp()),
                        "uncertain effect is inside the explicitly recorded stamp interval");
            }
            held.merge(lease.uuid(), 1, Integer::sum);
            serials.put(lease.serial(), lease.uuid());
            if (!port.isReady(lease.level(), lease.x(), lease.z()) && port.serverTick - lease.addedAt() < ChunkHoldLedger.PENDING_STALE_TICKS)
               pending.merge(lease.uuid(), 1, Integer::sum);
            if (expectHealthy) check(port.ticketClock(lease.level()) - lease.stamp() <= 79, "healthy ticket age <=79");
            check(port.awake.get(lease.level()) == port.serverTick, "level reset every manager tick with holds");
         }
         for (Key key : port.tickets.keySet()) {
            check(serials.containsKey(key.serial), "ledger never forgets a ticket/serial");
            // Exact chunk ownership, not just an existing serial.
            check(recorded.contains(key), "ledger owns every actual chunk");
         }
         check(recorded.containsAll(port.simulationTickets), "ledger owns every simulation ticket, including simulation-only leftovers");
         for (Map.Entry<Long, Integer> e : port.renewals.entrySet()) {
            UUID uuid = serials.get(e.getKey());
            if (uuid != null) renewed.merge(uuid, e.getValue(), Integer::sum);
         }
         held.values().forEach(n -> check(n <= ChunkHoldLedger.MAX_HELD, "MAX_HELD across records/levels"));
         pending.values().forEach(n -> check(n <= ChunkHoldLedger.PENDING_LIMIT, "PENDING_LIMIT across records/levels"));
         renewed.values().forEach(n -> check(n <= ChunkHoldLedger.RENEWALS_PER_TICK, "renewal cap across records/levels"));
         check(port.added <= ChunkHoldLedger.CHANGES_PER_TICK, "global additions <=64");
         check(port.removed - port.exemptRemovals <= ChunkHoldLedger.CHANGES_PER_TICK, "global releases <=64");
         check(port.retriedRemovals <= ChunkHoldLedger.CHANGES_PER_TICK, "global set-apart retries <=64");
         if (expectHealthy) check(port.expired == 0, "healthy leases never expire");
      }
      boolean complete(Body body) {
         Set<Long> held = new HashSet<>(ledger.heldChunks(body.uuid, body.level));
         for (int i = 0; i < ChunkOffsets.count(body.range); i++)
            if (!held.contains(ChunkHoldLedger.pos(body.x + ChunkOffsets.dx(i), body.z + ChunkOffsets.dz(i)))) return false;
         return true;
      }
      boolean own(Body b) { return ledger.heldChunks(b.uuid, b.level).contains(ChunkHoldLedger.pos(b.x, b.z)); }
      int fill(int limit) {
         int ticks = 0;
         while (bodies.stream().anyMatch(b -> b.enabled && !complete(b)) && ticks < limit) { step(); ticks++; }
         check(bodies.stream().allMatch(b -> !b.enabled || complete(b)), "fill within " + limit + " ticks");
         return ticks;
      }
      int drain(int limit) {
         int ticks = 0;
         while ((!port.tickets.isEmpty() || !port.simulationTickets.isEmpty() || !ledger.leases().isEmpty() || ticks == 0) && ticks < limit) { step(); ticks++; }
         check(port.tickets.isEmpty() && port.simulationTickets.isEmpty() && ledger.leases().isEmpty(), "drains within " + limit);
         return ticks;
      }
   }

   private interface Test { void run(); }
   private record Case(String name, Test test) { }
   private static void check(boolean success, String message) { if (!success) throw new AssertionError(message); }
   private static Throwable run(String name, Test test) {
      long start = System.nanoTime();
      try { test.run(); System.out.printf("  %s: PASS (%.3f s)%n", name, (System.nanoTime() - start) / 1e9); }
      catch (RuntimeException | AssertionError e) { return new AssertionError(name, e); }
      return null;
   }

   public static void main(String[] args) throws Exception {
      long start = System.nanoTime(); List<Throwable> failures = new ArrayList<>();
      List<Case> cases = List.of(
            new Case("geometry, lifecycle, replacement and ghosts", ChunkHoldLedgerSelfTest::lifecycle),
            new Case("eleven ready companions", () -> eleven(0)),
            new Case("eleven delayed companions", () -> eleven(5)),
            new Case("repeated moves and limits", ChunkHoldLedgerSelfTest::moves),
            new Case("hundred moving companions and one drain", ChunkHoldLedgerSelfTest::hundred),
            new Case("manager gaps and bounded expiry", ChunkHoldLedgerSelfTest::gaps),
            new Case("two clocks a: resume on", () -> frozen('a')),
            new Case("two clocks b: release frozen and unfreeze at 100", () -> frozen('b')),
            new Case("two clocks c: manager never returns", () -> frozen('c')),
            new Case("two clocks d: teleport frozen", () -> frozen('d')),
            new Case("two clocks e: tick step", () -> frozen('e')),
            new Case("two clocks f: unfreeze inside gap", () -> frozen('f')),
            new Case("throwing ticket operations", ChunkHoldLedgerSelfTest::exceptions),
            new Case("readiness failures preserve tickets", ChunkHoldLedgerSelfTest::readinessFailures),
            new Case("fault assertions reject missing tickets and excess releases", ChunkHoldLedgerSelfTest::faultAssertions),
            new Case("H1 dual-store recovery, bounded fair retries", ChunkHoldLedgerSelfTest::splitStoreRecovery),
            new Case("H2 first-add wake deadline through faults and freeze", ChunkHoldLedgerSelfTest::wakeFailureDeadlines),
            new Case("set-apart conflict does not block other additions", ChunkHoldLedgerSelfTest::apartConflict),
            new Case("dormant, wake, timeout, empty timer", ChunkHoldLedgerSelfTest::dormancy),
            new Case("forgotten unloaded companions", ChunkHoldLedgerSelfTest::forgotten));
      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
         List<Callable<Throwable>> tasks = cases.stream()
               .<Callable<Throwable>>map(c -> () -> run(c.name(), c.test())).toList();
         for (Future<Throwable> result : pool.invokeAll(tasks)) {
            Throwable failure = result.get();
            if (failure != null) failures.add(failure);
         }
      } finally { pool.shutdownNow(); }
      if (!failures.isEmpty()) {
         AssertionError failure = new AssertionError(failures.size() + " chunk hold cases failed");
         failures.forEach(failure::addSuppressed); throw failure;
      }
      System.out.printf("chunkHoldsSelfTest: all checks passed; runtime %.3f s%n", (System.nanoTime() - start) / 1e9);
   }

   private static void lifecycle() {
      for (int range : new int[] {5, 12, 32}) {
         Simulation s = new Simulation(1, range, 0); Body b = s.bodies.get(0);
         b.x = -12; b.z = -17; s.fill(80);
         check(s.ledger.heldChunks(b.uuid, b.level).size() == ChunkOffsets.count(range), "square at negative coordinates");
         Set<Long> initial = new HashSet<>(s.ledger.heldChunks(b.uuid, b.level));
         b.x++; s.fill(10); b.x--; s.fill(10);
         check(s.ledger.heldChunks(b.uuid, b.level).containsAll(initial), "edge and back retains initial square");
         long serial = s.ledger.leases().get(0).serial();
         b.controller = new Object(); b.entity = new Object(); s.step();
         check(s.ledger.leases().stream().allMatch(h -> h.serial() == serial), "same-level successor retains tickets");
         b.level = s.nether; s.step();
         check(!s.own(b), "first reading of a new level forbids stamps");
         s.step(); check(s.own(b), "dimension own chunk on first advancing reading"); s.fill(150);
         s.steps(100); check(s.ledger.heldChunks(b.uuid, s.overworld).isEmpty(), "old dimension drains");
         b.enabled = false; s.drain(100);
      }
      for (ChunkHoldLedger.Presence reason : new ChunkHoldLedger.Presence[] {
            ChunkHoldLedger.Presence.INVALID, ChunkHoldLedger.Presence.OTHER_ENTITY }) {
         Simulation s = new Simulation(2, 5, 0); Body b = s.bodies.get(0);
         s.bodies.get(1).x = b.x; s.fill(20);
         b.presence = reason; s.steps(10);
         check(s.ledger.heldChunks(b.uuid, b.level).isEmpty(), "invalid/ghost drains only itself");
         check(s.complete(s.bodies.get(1)), "overlapping successor companion survives");
         if (reason == ChunkHoldLedger.Presence.OTHER_ENTITY) {
            b.presence = ChunkHoldLedger.Presence.LIVE; s.steps(5);
            check(s.ledger.heldChunks(b.uuid, b.level).isEmpty(), "poisoned controller cannot return");
            b.controller = new Object(); s.fill(20);
         }
      }
      Simulation missing = new Simulation(1, 5, 0); Body b = missing.bodies.get(0); missing.fill(10);
      b.presence = ChunkHoldLedger.Presence.MISSING; missing.steps(600);
      check(!missing.port.tickets.isEmpty(), "ghost waits full 600 server ticks");
      missing.steps(10); check(missing.port.tickets.isEmpty(), "ready ghost drains at deadline");
      b.presence = ChunkHoldLedger.Presence.LIVE; missing.steps(4);
      check(missing.port.tickets.isEmpty(), "same ghost object remains fenced");
      Simulation unregistered = new Simulation(1, 5, 0); unregistered.fill(10); unregistered.bodies.clear(); unregistered.drain(10);
      Simulation stop = new Simulation(1, 5, 0); stop.fill(10); stop.ledger.serverStopping();
      check(stop.ledger.leases().isEmpty(), "server stop forgets records; vanilla owns close removal");
   }

   private static void eleven(int delay) {
      Simulation s = new Simulation(11, 32, delay); s.fill(6000); s.steps(100);
      Body last = s.bodies.get(10);
      for (int i = 0; i < 10; i++) s.bodies.get(i).enabled = false;
      last.x += 1000; last.z -= 1000;
      int area = 0, drained = 0;
      int[] remaining = new int[10];
      java.util.Arrays.fill(remaining, ChunkOffsets.count(32));
      for (int t = 1; t <= 2000; t++) {
         s.step(); check(s.own(last), "own chunk in same tick for eleven");
         if (area == 0 && s.complete(last)) area = t;
         boolean gone = true;
         for (int i = 0; i < 10; i++) {
            int now = s.ledger.heldChunks(s.bodies.get(i).uuid, s.overworld).size();
            if (remaining[i] > 0) check(now < remaining[i], "eleven companions: each drain gets its <=1-tick fair turn");
            remaining[i] = now;
            if (now != 0) gone = false;
         }
         if (drained == 0 && gone) drained = t;
         if (area != 0 && drained != 0) break;
      }
      check(area > 0 && drained > 0, "all complete and dismissed drain");
      if (delay == 0) { check(area <= 130, "new ready area <=130"); check(drained <= 740, "ten drains <=740"); }
      System.out.println("    delay=" + delay + ": area=" + area + " ticks; ten drained=" + drained + " ticks");
      last.enabled = false; s.drain(100);
   }

   private static void moves() {
      Simulation s = new Simulation(1, 32, 0); Body b = s.bodies.get(0); s.fill(80);
      for (int n = 0; n < 3; n++) { b.x += 1000; s.steps(20); check(s.own(b), "repeated teleport owns current chunk"); }
      s.fill(150); b.x -= 2000; b.range = 5; s.fill(150); s.steps(100);
      check(s.ledger.heldChunks(b.uuid, b.level).size() == 121, "teleport plus shrink has no margin");
      for (int range : new int[] {32, 5, 32}) { b.range = range; for (int i = 0; i < 100; i++) { b.x += (i % 5 == 0 ? 1 : 0); s.step(); } }
      s.fill(150);
      Set<Object> observed = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
      observed.add(s.overworld);
      for (int i = 0; i < 200; i++) {
         if (i % 25 == 0) b.level = b.level == s.overworld ? s.nether : s.overworld;
         boolean first = observed.add(b.level); s.step();
         if (!first) check(s.own(b), "dimension own chunk on an advancing reading");
      }
      for (int i = 0; i < 210; i++) { b.enabled = (i / 7) % 2 == 0; s.step(); }
      b.enabled = false; s.drain(150);

      Simulation edge = new Simulation(1, 32, 0); Body e = edge.bodies.get(0); edge.fill(80);
      e.x++; edge.step(); Key retained = edge.port.tickets.keySet().stream().filter(k -> ChunkHoldLedger.x(k.pos) == -32).findFirst().orElseThrow();
      int additions = edge.port.additions.get(retained); edge.steps(190); e.x--; edge.step();
      check(edge.port.tickets.containsKey(retained) && edge.port.additions.get(retained) == additions, "margin row renewed for 190 ticks without re-add");

      Simulation stuck = new Simulation(1, 5, -1); stuck.steps(605);
      check(stuck.port.tickets.size() > 64, "never-ready pending stops counting after 600 server ticks");
      stuck.bodies.get(0).x = 1000; stuck.step(); check(stuck.own(stuck.bodies.get(0)), "own displaces farthest pending at cap");
      stuck.bodies.get(0).enabled = false; stuck.drain(20);
   }

   private static void hundred() {
      Simulation s = new Simulation(101, 5, 0); s.fill(500);
      Body drain = s.bodies.remove(100); int drained = 0, maxMisses = 0;
      Map<UUID, Integer> misses = new HashMap<>();
      for (int t = 1; t <= 500; t++) {
         for (Body b : s.bodies) b.x += 100;
         s.step();
         for (Body b : s.bodies) {
            int wait = s.own(b) ? 0 : misses.getOrDefault(b.uuid, 0) + 1;
            misses.put(b.uuid, wait); check(wait < 4, "100 moving companions get own chunk in <=ceil(100/32)=4 turns");
            maxMisses = Math.max(maxMisses, wait);
         }
         if (drained == 0 && s.ledger.heldChunks(drain.uuid, drain.level).isEmpty()) drained = t;
      }
      check(drained > 0, "ordinary drain survives continuous urgent work");
      System.out.println("    100 moving companions: maximum own wait=" + (maxMisses + 1) + "/4 ticks; drain=" + drained + " ticks");
   }

   private static void gaps() {
      Simulation s = new Simulation(11, 32, 0); s.fill(1000); s.steps(100);
      Map<Key, Long> before = Map.copyOf(s.port.tickets);
      s.expectHealthy = false;
      for (int i = 0; i < 120; i++) s.step(true, false);
      check(s.port.tickets.keySet().equals(before.keySet()), "120 missing ticks lose nothing");
      s.step(); s.steps(100); s.expectHealthy = true;
      for (int i = 0; i < 250; i++) s.step(true, false);
      check(s.port.tickets.isEmpty(), "250 missing ticks expire everything");
      s.step(); s.fill(1000); s.steps(100);
      s.expectHealthy = false;
      int total = s.port.tickets.size(), expired = 0;
      for (int i = 0; i < 201; i++) { s.step(true, false); check(s.port.expired <= 1307, "expiry <=113*11+64 per reading"); expired += s.port.expired; }
      check(s.port.tickets.isEmpty() && expired == total, "all gone by 201");
      System.out.println("    stopped manager: maximum expiry=" + s.maxExpiry + "/1307; all gone <=201 ticks");
   }

   private static void frozen(char which) {
      int variants = which == 'b' ? 2 : 1;
      for (int variant = 0; variant < variants; variant++) {
         Simulation s = new Simulation(11, 32, 0); s.fill(1000); s.steps(100);
         Map<Key, Long> before = Map.copyOf(s.port.tickets);
         for (int i = 0; i < 79; i++) { s.step(false, true); check(s.port.added == 0 && s.port.renewals.isEmpty(), "standing clock performs no add/renew"); }
         for (int i = 0; i < 250; i++) s.step(which == 'f' && i >= 150, false);
         if (which == 'f') s.expectHealthy = false;
         check(s.port.tickets.equals(before), "frozen gap preserves 46475 tickets and stamps");
         switch (which) {
            case 'a' -> { s.step(false, true); check(s.port.tickets.equals(before), "resume frozen/on preserves exact tickets"); s.steps(100); }
            case 'b' -> {
               s.bodies.forEach(b -> b.enabled = false); int t = 0;
               do { s.step(variant == 1 && t >= 100, true); t++; } while (!s.port.tickets.isEmpty() && t < 740);
               check(s.port.tickets.isEmpty(), "off during freeze drains <=740");
               System.out.println("    frozen/off variant " + variant + ": drained=" + t + "/740 ticks");
            }
            case 'c' -> {
               for (int i = 0; i < 3000; i++) s.step(false, false);
               check(s.port.tickets.equals(before), "3000 more frozen ticks never expire leases");
               expire(s);
            }
            case 'd' -> {
               s.bodies.forEach(b -> b.x += 10000); s.step(false, true);
               check(s.port.added == 0 && s.port.renewals.isEmpty(), "frozen teleport does not stamp");
               s.fill(2000); expire(s);
            }
            case 'e' -> {
               s.bodies.forEach(b -> b.x += 10000);
               for (int step = 0; step < 10; step++) {
                  s.step(true, true); check(s.port.added > 0, "tick step adds once");
                  for (int i = 0; i < 10; i++) { s.step(false, true); check(s.port.added == 0 && s.port.renewals.isEmpty(), "no work between steps"); }
               }
            }
            case 'f' -> { s.step(); s.fill(1000); s.steps(100); }
            default -> throw new AssertionError(which);
         }
      }
   }

   private static void expire(Simulation s) {
      for (int i = 0; i < 201; i++) { s.step(true, false); check(s.port.expired <= 1307, "two-clock stamp cohort <=1307"); }
      check(s.port.tickets.isEmpty(), "unfreeze clears all leases in 201 purges");
      System.out.println("    unfreeze expiry: maximum=" + s.maxExpiry + "/1307; gone <=201 purges");
   }

   private static void readinessFailures() {
      Simulation immediate = new Simulation(1, 5, 0);
      immediate.port.failReadyCallback = true;
      immediate.step(); immediate.step();
      check(immediate.port.added == ChunkHoldLedger.CHANGES_PER_TICK,
            "throwing immediate callbacks do not stop other additions in this tick");
      immediate.fill(10); immediate.steps(45);
      check(immediate.port.callbacks == ChunkOffsets.count(5), "immediate ready callback runs once per transition despite throwing");
      check(immediate.port.logged > 0 && immediate.port.removals.isEmpty(), "throwing immediate callback is reported and keeps tickets");
      immediate.port.additions.values().forEach(n -> check(n == 1, "callback failure never re-adds a good ticket"));

      Simulation later = new Simulation(1, 5, -1); later.steps(2);
      check(later.port.tickets.size() == ChunkHoldLedger.PENDING_LIMIT, "later readiness starts with pending tickets");
      later.port.failReadyCallback = true; later.port.delay = 0;
      later.fill(10); later.steps(45);
      check(later.port.callbacks == ChunkOffsets.count(5), "prepare commits ready before the throwing callback, without repeats");
      check(later.port.logged > 0 && later.port.removals.isEmpty(), "later callback failure is reported and keeps tickets");
      later.port.additions.values().forEach(n -> check(n == 1, "later callback never re-adds a good ticket"));

      Simulation query = new Simulation(1, 5, 0); query.step();
      query.port.failNextReadiness = true; query.step();
      Key own = new Key(query.overworld, ChunkHoldLedger.pos(0, 0), query.ledger.leases().get(0).serial());
      check(query.port.logged > 0 && query.port.tickets.containsKey(own) && query.port.removals.isEmpty(),
            "readiness query failure after successful add is reported and keeps its ticket");
      check(query.port.added == ChunkHoldLedger.CHANGES_PER_TICK, "query failure does not stop other additions");
      query.fill(10); query.steps(45);
      check(query.port.callbacks == ChunkOffsets.count(5), "failed readiness query retries once successfully in prepare");
      query.port.additions.values().forEach(n -> check(n == 1, "readiness query failure never re-adds a good ticket"));
   }

   private static void faultAssertions() {
      Simulation s = new Simulation(1, 5, 0); s.fill(10);
      s.port.throwOperation = "renew";
      for (int i = 0; i < 45 && s.port.faultKey == null; i++) s.step();
      Key key = s.port.faultKey;
      check(key != null && s.ledger.leases().stream().anyMatch(h -> h.possibleStamp() >= 0 && !h.setApart()),
            "fixture reaches a throwing renewal with a required ticket");
      Long stamp = s.port.tickets.remove(key);
      try { expectVerifyFailure(s, "throwing renewal must retain both tickets"); }
      finally { s.port.tickets.put(key, stamp); }
      s.port.simulationTickets.remove(key);
      try { expectVerifyFailure(s, "throwing renewal must retain both tickets"); }
      finally { s.port.simulationTickets.add(key); }
      int removed = s.port.removed;
      s.port.removed = ChunkHoldLedger.CHANGES_PER_TICK + s.port.exemptRemovals + 1;
      try { expectVerifyFailure(s, "global releases <=64"); }
      finally { s.port.removed = removed; }
      s.port.retriedRemovals = ChunkHoldLedger.CHANGES_PER_TICK + 1;
      try { expectVerifyFailure(s, "global set-apart retries <=64"); }
      finally { s.port.retriedRemovals = 0; }
      s.verify(); s.steps(45); // Recovery must restore exact confirmed timestamps.
      check(s.ledger.leases().stream().allMatch(h -> h.possibleStamp() < 0 && !h.setApart()), "renewal recovery restores certainty");
   }

   private static void expectVerifyFailure(Simulation s, String message) {
      boolean rejected = false;
      try { s.verify(); }
      catch (AssertionError e) {
         check(message.equals(e.getMessage()), "expected verification failure: " + message + ", got: " + e.getMessage());
         rejected = true;
      }
      check(rejected, "verification must reject: " + message);
   }

   private static void exceptions() {
      for (String operation : new String[] {"add", "renew", "remove"}) for (boolean after : new boolean[] {false, true}) {
         Simulation s = new Simulation(2, 5, 0); Body b = s.bodies.get(0);
         if (!operation.equals("add")) s.fill(20); else s.step(); // first clock reading forbids additions
         s.port.throwOperation = operation; s.port.throwAfter = after;
         if (operation.equals("remove")) b.enabled = false;
         s.steps(operation.equals("renew") ? 45 : 1);
         check(s.port.logged > 0, "throw logged");
         s.expectHealthy = false;
         for (int i = 0; i < 5; i++) s.step(false, true);
         s.steps(220);
         check(s.complete(s.bodies.get(1)), "other companion survives throwing " + operation);
         if (!b.enabled) check(s.ledger.heldChunks(b.uuid, b.level).isEmpty(), "set-apart removal ends by lease");
         else s.fill(50);
      }
      Simulation failedRenewal = new Simulation(1, 5, 0); failedRenewal.fill(10);
      failedRenewal.port.throwOperation = "renew"; failedRenewal.port.throwAfter = true; failedRenewal.port.persistent = true;
      failedRenewal.expectHealthy = false; failedRenewal.steps(260);
      check(failedRenewal.port.removed > 0 || !failedRenewal.port.removals.isEmpty(), "uncertain expired renewals explicitly remove possibly stamped ticket");
      failedRenewal.port.throwOperation = null; failedRenewal.fill(50);

      Simulation alternating = new Simulation(1, 5, 0); alternating.fill(10); alternating.expectHealthy = false;
      alternating.port.throwOperation = "renew"; alternating.port.persistent = true;
      for (int i = 0; i < 220; i++) { alternating.port.throwAfter = (i % 2) == 0; alternating.step(); }
      alternating.port.throwOperation = null; alternating.fill(50);

      Simulation cleanup = new Simulation(1, 5, 0); cleanup.step();
      cleanup.port.throwOperation = "add"; cleanup.port.throwAfter = true; cleanup.port.failCleanup = true;
      cleanup.step();
      check(cleanup.ledger.leases().size() == 1 && cleanup.port.tickets.size() == 1
            && cleanup.ledger.leases().get(0).setApart(), "failed partial-add cleanup retains possible ticket ownership");
      cleanup.steps(45); cleanup.fill(20);

      Simulation restore = new Simulation(1, 5, 0); Body body = restore.bodies.get(0); restore.fill(10);
      body.x += 1000; restore.port.throwOperation = "remove"; restore.step();
      Key retained = restore.port.faultKey; int adds = restore.port.additions.get(retained);
      body.x -= 1000; restore.step(); restore.steps(45);
      check(restore.port.tickets.containsKey(retained) && restore.port.additions.get(retained) == adds,
            "wanted set-apart chunk restored by renewal, never another serial/addition");
      check(restore.ledger.leases().stream().noneMatch(h -> h.serial() == retained.serial && h.x() == ChunkHoldLedger.x(retained.pos)
            && h.z() == ChunkHoldLedger.z(retained.pos) && h.setApart()), "wanted renewal clears set-apart flag");

      for (String operation : new String[] {"add", "renew", "remove"}) {
         Simulation freeze = new Simulation(1, 5, 0); Body frozen = freeze.bodies.get(0); freeze.fill(10);
         freeze.port.throwOperation = operation; freeze.port.throwAfter = true;
         if (operation.equals("add")) frozen.x += 1000;
         if (operation.equals("remove")) frozen.enabled = false;
         for (int i = 0; i < 79; i++) freeze.step(false, true);
         if (!operation.equals("remove")) {
            check(freeze.port.logged == 0, "standing clock defers throwing " + operation);
            freeze.steps(45); check(freeze.port.logged > 0, "step/resume reaches throwing " + operation);
         } else {
            check(freeze.port.logged > 0, "release still runs and can throw during freeze");
            freeze.expectHealthy = false; freeze.steps(220); check(freeze.port.tickets.isEmpty(), "frozen failed release expires on resume");
         }
      }
   }

   private static void splitStoreRecovery() {
      Simulation s = new Simulation(2, 5, 0); s.fill(10); s.expectHealthy = false;
      int count = s.port.tickets.size();
      s.port.throwOperation = "remove"; s.port.throwBetween = true; s.port.faultAll = s.port.persistent = true;
      s.bodies.forEach(b -> b.enabled = false); s.steps(5);
      check(s.port.tickets.isEmpty() && s.port.simulationTickets.size() == count,
            "fault leaves only the simulation store, which vanilla cannot purge independently");
      check(s.ledger.leases().size() == count, "every split removal stays recorded");
      int calls = s.port.removals.values().stream().mapToInt(Integer::intValue).sum();
      for (int i = 0; i < 10; i++) s.step(false, true);
      check(s.port.removals.values().stream().mapToInt(Integer::intValue).sum() == calls,
            "set-apart retries wait for the last possible stamp's expiry");
      s.steps(CompanionChunkHolds.LEASE_TICKS * 3);
      check(s.ledger.leases().size() == count && s.port.simulationTickets.size() == count,
            "persistent split removal never loses ownership even after multiple leases");
      Map<Key, Integer> before = Map.copyOf(s.port.removals);
      s.steps((count + ChunkHoldLedger.CHANGES_PER_TICK - 1) / ChunkHoldLedger.CHANGES_PER_TICK);
      before.forEach((key, n) -> check(s.port.removals.get(key) > n, "retry turns reach every hold across companions"));
      int logged = s.port.logged; s.steps(10);
      check(s.port.logged == logged, "persistent retry cause is logged once per companion");
      s.port.throwOperation = null; s.drain(5);

      // Rule 8 of an uncertain renewal must enter the same recovery queue if its removal throws.
      Simulation renewal = new Simulation(1, 5, 0); renewal.fill(10); renewal.expectHealthy = false;
      renewal.port.throwOperation = "renew"; renewal.port.persistent = true;
      renewal.port.throwBetween = true; renewal.port.failAllRemovals = true;
      int waited = 0;
      while (renewal.ledger.leases().stream().noneMatch(ChunkHoldLedger.Lease::setApart) && waited++ < 240) renewal.step();
      check(renewal.ledger.leases().stream().anyMatch(ChunkHoldLedger.Lease::setApart), "throwing rule-8 removal becomes set apart");
      renewal.bodies.get(0).enabled = false; renewal.steps(CompanionChunkHolds.LEASE_TICKS * 2);
      check(!renewal.ledger.leases().isEmpty(), "uncertain renewal ownership survives repeated failed removals");
      renewal.port.throwOperation = null; renewal.port.failAllRemovals = false; renewal.drain(5);

      Simulation addition = new Simulation(1, 5, 0); addition.step(); addition.expectHealthy = false;
      addition.port.throwOperation = "add"; addition.port.throwBetween = true; addition.port.failAllRemovals = true;
      addition.step(); addition.bodies.get(0).enabled = false;
      addition.steps(CompanionChunkHolds.LEASE_TICKS * 2);
      check(addition.ledger.leases().size() == 1, "failed partial-add cleanup also needs a returned removal");
      addition.port.failAllRemovals = false; addition.drain(2);
   }

   private static void wakeFailureDeadlines() {
      for (String operation : new String[] {"renew", "add"}) for (int boundary = 0; boundary < 3; boundary++)
         for (boolean frozen : new boolean[] {false, true}) {
            Simulation s = new Simulation(1, 5, -1); Body b = s.bodies.get(0);
            b.presence = ChunkHoldLedger.Presence.UNLOADED; s.step(); s.expectHealthy = false;
            s.port.throwOperation = operation; s.port.throwAfter = boundary == 2; s.port.throwBetween = boundary == 1;
            s.port.failAllRemovals = boundary == 1;
            s.port.persistent = true;
            s.step(); long firstAddition = s.port.serverTick;
            long deadline = firstAddition + CompanionChunkHolds.WAKE_TICKS;
            while (s.port.serverTick < deadline - 1) {
               long elapsed = s.port.serverTick - firstAddition;
               boolean purge = !frozen || elapsed < 50 || elapsed >= 250 || elapsed % 25 == 0;
               s.step(purge, true);
               check(s.port.timeouts == 0 && s.ledger.dormantCount() == 1, "wake remains until first-add deadline");
            }
            s.step();
            check(s.port.timeouts == 1 && s.ledger.dormantCount() == 0,
                  "H2 wake ends at first-add deadline through " + operation + " boundary " + boundary + " freeze=" + frozen);
            s.port.throwOperation = null; s.port.failAllRemovals = false;
            s.steps(CompanionChunkHolds.LEASE_TICKS + 5);
            check(s.port.tickets.isEmpty() && s.port.simulationTickets.isEmpty() && s.ledger.leases().isEmpty(),
                  "wake fault recovery leaves neither store nor ownership");
            int attempts = s.port.additions.values().stream().mapToInt(Integer::intValue).sum();
            s.steps(CompanionChunkHolds.WAKE_TICKS + 5);
            check(s.port.timeouts == 1 && s.ledger.dormantCount() == 0
                  && s.port.additions.values().stream().mapToInt(Integer::intValue).sum() == attempts,
                  "same stale unloaded registration never starts a second wake");
         }

      Simulation restart = new Simulation(1, 5, -1); Body b = restart.bodies.get(0);
      b.presence = ChunkHoldLedger.Presence.UNLOADED; restart.step();
      restart.port.throwOperation = "add"; restart.port.persistent = restart.port.faultAll = true; restart.steps(30);
      restart.port.wake = false;
      restart.ledger.ownSettingsChanged(b.owner, "character", CompanionChunkSettings.UNSET); restart.step();
      restart.port.wake = true;
      restart.ledger.ownSettingsChanged(b.owner, "character", CompanionChunkSettings.UNSET); restart.step();
      long secondFirstAddition = restart.port.serverTick;
      restart.steps(CompanionChunkHolds.WAKE_TICKS - 1);
      check(restart.port.timeouts == 0 && restart.ledger.dormantCount() == 1, "off/on starts a fresh wake attempt deadline");
      restart.step();
      check(restart.port.serverTick == secondFirstAddition + CompanionChunkHolds.WAKE_TICKS && restart.port.timeouts == 1,
            "new attempt ends at its own first-add deadline");
   }

   private static void apartConflict() {
      Simulation s = new Simulation(1, 5, 0); Body b = s.bodies.get(0); s.fill(10);
      Key own = s.port.tickets.keySet().stream().filter(k -> k.pos == ChunkHoldLedger.pos(0, 0)).findFirst().orElseThrow();
      s.port.throwOperation = "remove"; s.port.throwBetween = true; s.port.persistent = true; s.port.faultKey = own;
      s.expectHealthy = false; b.enabled = false; s.steps(3);
      check(s.ledger.leases().size() == 1 && s.ledger.leases().get(0).setApart(), "old own chunk is already set apart before enabling again");
      b.enabled = true;
      s.steps(10);
      check(s.ledger.leases().stream().filter(h -> h.state() == ChunkHoldLedger.State.ACTIVE).count() == ChunkOffsets.count(b.range) - 1,
            "set-apart own chunk does not prevent all farther chunks being added");
      check(s.ledger.leases().stream().filter(h -> h.x() == 0 && h.z() == 0).count() == 1,
            "conflicting own chunk is never retried under another serial");
      s.port.throwOperation = null;
      s.steps(CompanionChunkHolds.LEASE_TICKS + 5);
      check(s.ledger.leases().stream().allMatch(h -> h.state() == ChunkHoldLedger.State.ACTIVE && !h.setApart()) && s.complete(b),
            "skipped chunk joins active area once exact-serial removal returns");
   }

   private static void forgotten() {
      for (String characterId : new String[] {"character", null}) for (boolean waking : new boolean[] {false, true}) {
         Simulation s = new Simulation(2, 5, 0); Body gone = s.bodies.get(0), other = s.bodies.get(1);
         s.port.wake = waking;
         for (Body body : s.bodies) body.presence = ChunkHoldLedger.Presence.UNLOADED;
         s.steps(3);
         check(s.port.tickets.size() == (waking ? 2 : 0) && s.ledger.dormantCount() == 2, "both dormant, waking=" + waking);
         s.ledger.forgetUnloaded(gone.owner, "another character");
         check(s.ledger.dormantCount() == 2, "another character keeps its record");
         int removals = s.port.removals.size();
         s.ledger.forgetUnloaded(gone.owner, characterId);
         check(s.ledger.dormantCount() == 1 && s.port.removals.size() == removals, "forgetting calls no ticket operation");
         s.port.wake = true;
         // The old controller stays registered throughout and may not bring the record back.
         s.steps(3);
         check(!s.own(gone), "the wake drains");
         s.steps(100);
         check(!s.own(gone) && s.own(other) && s.ledger.dormantCount() == 1,
               "never woken again, while another owner's companion wakes");
         gone.controller = new Object(); gone.entity = new Object(); gone.presence = ChunkHoldLedger.Presence.LIVE;
         s.steps(20);
         check(s.complete(gone), "a new body with the same UUID holds");
         s.ledger.forgetUnloaded(gone.owner, characterId); s.step();
         check(s.complete(gone), "a loaded companion isn't touched");
      }
      Simulation pair = new Simulation(2, 5, 0); Body current = pair.bodies.get(0), old = pair.bodies.get(1);
      old.owner = current.owner; pair.port.neverWake = old.uuid;
      for (Body body : pair.bodies) body.presence = ChunkHoldLedger.Presence.UNLOADED;
      pair.steps(100);
      check(pair.own(current) && !pair.own(old), "two bodies of one character are judged separately");
      Simulation s = new Simulation(1, 5, 0); Body unseen = s.bodies.get(0); s.fill(10);
      s.ledger.fence(unseen.controller);
      unseen.presence = ChunkHoldLedger.Presence.UNLOADED;
      s.drain(20); s.steps(100);
      check(s.port.tickets.isEmpty() && s.ledger.dormantCount() == 0, "a fenced controller never becomes dormant");
   }

   private static void dormancy() {
      Simulation s = new Simulation(1, 5, 0); Body b = s.bodies.get(0); b.enabled = false; s.step();
      b.presence = ChunkHoldLedger.Presence.UNLOADED; s.port.wake = false; s.step(); s.bodies.clear(); s.steps(10);
      check(s.ledger.dormantCount() == 1 && s.port.tickets.isEmpty(), "idle unload records dormant without tickets");
      check(s.port.wakeChecks == 1, "dormant eligibility is checked once within ELIGIBILITY_TICKS");
      s.ledger.ownSettingsChanged(b.owner, "character", new CompanionChunkSettings(true, 5));
      s.port.wake = true; s.step(); check(s.port.tickets.size() == 1, "policy on wakes remembered chunk");
      check(s.port.wakeChecks == 2, "own settings change invalidates dormant eligibility immediately");
      long serial = s.ledger.leases().get(0).serial();
      b.presence = ChunkHoldLedger.Presence.LIVE; b.enabled = true; s.bodies.add(b); s.step();
      check(s.ledger.leases().stream().allMatch(h -> h.serial() == serial), "active takes wake tickets first"); s.fill(10);
      b.presence = ChunkHoldLedger.Presence.UNLOADED; s.step(); s.bodies.clear(); s.steps(620);
      check(s.port.tickets.isEmpty() && s.ledger.dormantCount() == 0, "wake timeout releases, no repeated wake");
      s.steps(650); check(s.port.tickets.isEmpty(), "timed-out companion stays absent");

      Simulation stale = new Simulation(1, 5, 0); Body unloaded = stale.bodies.get(0);
      unloaded.presence = ChunkHoldLedger.Presence.UNLOADED;
      stale.steps(1000);
      check(stale.port.tickets.isEmpty() && stale.ledger.dormantCount() == 0,
            "timeout fences an old unloaded controller even while its stale registration remains");
      unloaded.controller = new Object(); unloaded.entity = new Object(); unloaded.presence = ChunkHoldLedger.Presence.LIVE;
      stale.fill(10); check(stale.complete(unloaded), "new live registration can return after a wake timeout");

      Simulation uncertainWake = new Simulation(1, 5, 0); Body uncertainBody = uncertainWake.bodies.get(0);
      uncertainBody.presence = ChunkHoldLedger.Presence.UNLOADED; uncertainWake.step();
      uncertainWake.port.throwOperation = "add"; uncertainWake.port.throwAfter = true; uncertainWake.port.failCleanup = true;
      uncertainWake.step(); check(uncertainWake.port.tickets.size() == 1, "uncertain waking insertion retained");
      uncertainWake.steps(1000);
      check(uncertainWake.port.tickets.isEmpty() && uncertainWake.ledger.dormantCount() == 0,
            "uncertain waking insertion still has a finite, non-repeating wake deadline");

      Simulation offline = new Simulation(1, 5, 0);
      offline.bodies.get(0).presence = ChunkHoldLedger.Presence.UNLOADED; offline.steps(2);
      offline.port.wake = false; offline.steps(CompanionChunkHolds.ELIGIBILITY_TICKS);
      check(offline.port.tickets.isEmpty() && offline.ledger.dormantCount() == 1,
            "owner offline drains a wake but preserves dormant metadata");
      offline.port.wake = true; offline.steps(CompanionChunkHolds.ELIGIBILITY_TICKS);
      check(offline.port.tickets.size() == 1, "owner returns: dormant companion can wake again before timeout");

      Simulation alone = new Simulation(1, 5, 0); alone.fill(10);
      int emptyTime = 0;
      for (int i = 0; i < 1000; i++) { alone.step(); emptyTime++; if (alone.port.awake.get(alone.overworld) == alone.port.serverTick) emptyTime = 0; check(emptyTime < 300, "fake empty dimension never reaches 300"); }
      Simulation bounded = new Simulation(260, 5, 0); bounded.port.wake = false;
      bounded.bodies.forEach(body -> { body.enabled = false; body.presence = ChunkHoldLedger.Presence.UNLOADED; });
      bounded.step(); check(bounded.ledger.dormantCount() == 256, "dormant memory bounded at 256");
   }
}
