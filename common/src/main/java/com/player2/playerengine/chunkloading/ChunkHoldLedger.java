package com.player2.playerengine.chunkloading;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.lang.ref.WeakReference;

/**
 * One server-thread owner for unsaved leases. No Minecraft/server tick is used as a ticket age.
 * The tick phases implement hold rules 1–10 in the plan: clocks, expiry, own chunks, release, add, renew.
 */
public final class ChunkHoldLedger {
   public static final int MAX_HELD = 4489; // Range 32 plus its one-chunk margin.
   public static final int RENEW_TICKS = 40; // One fifth of the lease.
   public static final int RENEWALS_PER_TICK = 113; // ceil(MAX_HELD / RENEW_TICKS).
   public static final int CHANGES_PER_TICK = 64; // Separate global add and remove budgets.
   public static final int PRIORITY_PER_TICK = 32; // Half reserved for urgent work; half fair turns.
   public static final int PENDING_LIMIT = 64; // Bound generation ahead of ready chunks.
   public static final int PENDING_STALE_TICKS = 600; // A stuck request cannot block growth forever.
   public static final int RELEASE_MARGIN = 1; // Avoid row churn at a chunk edge.

   public enum Presence { LIVE, MISSING, OTHER_ENTITY, UNLOADED, INVALID }
   public enum State { IDLE, ACTIVE, DRAINING, WAKING }

   /** One complete registry observation. Missing means getEntity(uuid)==null, not an unloaded/dead body. */
   public record Subject(UUID uuid, UUID owner, String characterId, Object level, Object controller, Object entity,
                         int x, int z, int range, boolean enabled, Presence presence, CompanionChunkSettings settings) {
      public Subject {
         if (range < ChunkLoadingPolicy.MIN_RANGE || range > ChunkLoadingPolicy.MAX_RANGE)
            throw new IllegalArgumentException("range " + range);
      }
      /** A null characterId means every character of the owner. */
      boolean belongsTo(UUID ownerUuid, String wantedCharacter) {
         return ownerUuid != null && ownerUuid.equals(owner)
               && (wantedCharacter == null || wantedCharacter.equals(characterId));
      }
   }

   /** Diagnostics/test view: confirmed stamp and, after throwing renewals, the latest possible side-effect stamp. */
   public record Lease(UUID uuid, Object level, long serial, int x, int z, long stamp, long possibleStamp,
                       long addedAt, boolean setApart, State state) { }

   private static final class Hold {
      final Record record;
      final long pos;
      final long added;
      long stamp;
      long possibleStamp = -1;
      long lastRemoval;
      boolean apart;
      boolean retryQueued;
      boolean ready;
      Hold(Record record, long pos, long serverTick, long stamp) {
         this.record = record; this.pos = pos; this.added = serverTick; this.stamp = stamp;
      }
   }

   private static final class Record {
      final long serial;
      Subject subject;
      State state;
      final Map<Long, Hold> holds = new LinkedHashMap<>();
      final PriorityQueue<Hold> renew = new PriorityQueue<>(Comparator.comparingLong(h -> h.stamp));
      int cursor;
      boolean shrinking;
      long ghostSince = -1;
      long wakeAdded = -1;
      Record(long serial, Subject subject, State state) {
         this.serial = serial; this.subject = subject; this.state = state;
      }
      boolean wants(long p) {
         if (state == State.WAKING) return p == pos(subject.x, subject.z);
         return state == State.ACTIVE && distance(p, subject.x, subject.z) <= subject.range;
      }
      boolean stale(Hold h) {
         return state == State.DRAINING || (state == State.ACTIVE
               && distance(h.pos, subject.x, subject.z) > subject.range + (shrinking ? 0 : RELEASE_MARGIN));
      }
   }

   private static final class Group {
      final UUID uuid;
      final List<Record> records = new ArrayList<>();
      final ArrayDeque<Hold> releases = new ArrayDeque<>();
      final ArrayDeque<Hold> apartRetries = new ArrayDeque<>();
      Record active;
      int held;
      int pending;
      int blockedMissing;
      Group(UUID uuid) { this.uuid = uuid; }
   }

   private final ChunkTicketPort port;
   private final Map<UUID, Group> groups = new LinkedHashMap<>();
   private final Map<UUID, Subject> dormant = new LinkedHashMap<>();
   private final Map<UUID, WeakReference<Object>> dormantControllers = new HashMap<>();
   private record WakeEligibility(long checkedAt, CompanionChunkSettings settings, boolean allowed) { }
   private final Map<UUID, WakeEligibility> wakeEligibility = new HashMap<>();
   private final Map<Object, Boolean> poisoned = new WeakHashMap<>();
   private final Map<Object, Long> previous = new IdentityHashMap<>();
   private final Map<Object, Long> clocks = new IdentityHashMap<>();
   private final Set<Object> advancing = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
   private final Map<UUID, Set<String>> reported = new HashMap<>();
   private long nextSerial;
   private long tick;
   private int ownTurn, releaseTurn, blockedTurn, addTurn, retryTurn;
   private int added, removed, priorityReleased;
   private final Set<UUID> failedAdd = new HashSet<>();

   public ChunkHoldLedger(ChunkTicketPort port) { this.port = java.util.Objects.requireNonNull(port); }

   /** Call exactly once per server tick, after vanilla's purge, with a snapshot of this server's registry. */
   public void tick(long serverTick, Collection<Subject> subjects) {
      if (serverTick <= tick) throw new IllegalArgumentException("Manager ticks must increase");
      tick = serverTick;
      clocks.clear(); advancing.clear(); failedAdd.clear();
      added = removed = priorityReleased = 0;
      for (Group g : groups.values()) for (Record r : g.records) readClock(g.uuid, r.subject.level);
      for (Subject s : dormant.values()) readClock(s.uuid, s.level);
      for (Subject s : subjects) readClock(s.uuid, s.level);
      // A split vanilla removal may leave a simulation-only ticket, which vanilla's lease purge never visits.
      // Retry already set-apart holds in fair UUID/hold turns; never retry a new failure twice in this tick.
      retryApart();
      // Rule 8 precedes all allocations. Only a confirmed ordinary lease may be forgotten without a call.
      for (Group g : groups.values()) for (Record r : g.records) {
         for (Hold h : new ArrayList<>(r.holds.values())) {
            if (!h.apart && age(h) > CompanionChunkHolds.LEASE_TICKS) {
               if (h.possibleStamp < 0) forget(g, h);
               else release(g, h, true);
            }
         }
      }
      reconcile(subjects);
      for (Group g : groups.values()) prepare(g);
      List<Group> turns = new ArrayList<>(groups.values());
      // Rule 5: own chunk before stale work. Limit is companions, not ticket calls.
      int ownVisited = 0, ownServed = 0;
      while (!turns.isEmpty() && ownVisited++ < turns.size() && ownServed < PRIORITY_PER_TICK) {
         Group g = turns.get(Math.floorMod(ownTurn++, turns.size()));
         Record r = g.active;
         if (r == null || !advancing.contains(r.subject.level) || r.holds.containsKey(pos(r.subject.x, r.subject.z))
               || conflicting(g, r, pos(r.subject.x, r.subject.z))) continue;
         ownServed++;
         if (g.held >= MAX_HELD || g.pending >= PENDING_LIMIT) {
            Hold victim = helpful(g, g.pending >= PENDING_LIMIT);
            if (victim == null && g.pending >= PENDING_LIMIT) victim = farthestPending(g);
            if (victim != null && removed < PRIORITY_PER_TICK) {
               release(g, victim, false); priorityReleased++;
            }
         }
         add(g, r, pos(r.subject.x, r.subject.z));
      }
      // Rule 6: freeze blocked membership and missing quota before ordinary releases can make room.
      for (Group g : turns) {
         Record r = g.active;
         g.blockedMissing = r != null && (g.held >= MAX_HELD || (g.pending >= PENDING_LIMIT && helpful(g, true) != null))
               ? missing(g, r) : 0;
      }
      int empty = 0;
      while (!turns.isEmpty() && priorityReleased < PRIORITY_PER_TICK && removed < CHANGES_PER_TICK && empty < turns.size()) {
         Group g = turns.get(Math.floorMod(blockedTurn++, turns.size()));
         Hold h = g.blockedMissing > 0 ? helpful(g, g.pending >= PENDING_LIMIT) : null;
         if (h == null) { empty++; continue; }
         empty = 0; release(g, h, false); g.blockedMissing--; priorityReleased++;
      }
      empty = 0;
      while (!turns.isEmpty() && removed < CHANGES_PER_TICK && empty < turns.size()) {
         Group g = turns.get(Math.floorMod(releaseTurn++, turns.size()));
         Hold h = helpful(g, false);
         if (h == null) { empty++; continue; }
         empty = 0; release(g, h, false);
      }
      empty = 0;
      while (!turns.isEmpty() && added < CHANGES_PER_TICK && empty < turns.size()) {
         Group g = turns.get(Math.floorMod(addTurn++, turns.size()));
         Record r = g.active;
         Long p = r == null || !canAdd(g, r) ? null : nextMissing(g, r);
         if (p == null) { empty++; continue; }
         if (!add(g, r, p)) { r.cursor = 0; empty++; continue; }
         empty = 0;
      }
      for (Group g : turns) renew(g);
      Set<Object> awake = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
      for (Group g : groups.values()) for (Record r : g.records) {
         if (!r.holds.isEmpty() && awake.add(r.subject.level)) {
            try { port.keepAwake(r.subject.level); } catch (RuntimeException e) { report(g, "keep awake", e); }
         }
      }
      cleanup();
      previous.putAll(clocks);
      Set<Object> retained = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
      for (Subject s : subjects) retained.add(s.level);
      for (Subject s : dormant.values()) retained.add(s.level);
      for (Group g : groups.values()) for (Record r : g.records) retained.add(r.subject.level);
      previous.keySet().retainAll(retained);
   }

   private void readClock(UUID uuid, Object level) {
      if (clocks.containsKey(level)) return;
      long now;
      try { now = port.ticketClock(level); }
      catch (RuntimeException failure) {
         report(uuid, "ticket clock", failure);
         clocks.put(level, previous.getOrDefault(level, 0L));
         return;
      }
      clocks.put(level, now);
      Long before = previous.get(level);
      if (before != null && now > before) advancing.add(level);
   }

   private void reconcile(Collection<Subject> subjects) {
      Set<UUID> seen = new HashSet<>();
      for (Subject s : subjects) {
         seen.add(s.uuid);
         dormant.remove(s.uuid);
         if (s.presence != Presence.UNLOADED) { dormantControllers.remove(s.uuid); wakeEligibility.remove(s.uuid); }
         Group g = groups.computeIfAbsent(s.uuid, Group::new);
         try {
         Record r = g.active;
         if (r == null) for (Record candidate : g.records) if (candidate.state == State.IDLE) { r = candidate; break; }
         if (s.presence == Presence.UNLOADED) {
            if (poisoned.containsKey(s.controller)) { dormantControllers.remove(s.uuid); drain(g); continue; }
            dormantControllers.put(s.uuid, new WeakReference<>(s.controller));
            // Dormancy must not retain an entity/controller graph after its chunk unloads.
            dormant.put(s.uuid, new Subject(s.uuid, s.owner, s.characterId, s.level, null, null,
                  s.x, s.z, s.range, false, Presence.UNLOADED, s.settings));
            if (g.active == null || g.active.state != State.WAKING) drain(g);
            continue;
         }
         if (poisoned.containsKey(s.controller) || s.presence == Presence.INVALID || s.presence == Presence.OTHER_ENTITY) {
            if (s.presence == Presence.OTHER_ENTITY) poisoned.put(s.controller, true);
            drain(g); continue;
         }
         if (r != null && r.subject.level != s.level) { drain(g); r = null; }
         if (r != null && r.state == State.WAKING && s.presence == Presence.LIVE && s.enabled) {
            r.state = State.ACTIVE; r.wakeAdded = -1;
         }
         if (s.presence == Presence.MISSING) {
            if (r != null) {
               if (port.ready(s.level, s.x, s.z)) {
                  if (r.ghostSince < 0) r.ghostSince = tick;
                  if (tick - r.ghostSince >= CompanionChunkHolds.GHOST_TICKS) {
                     poisoned.put(s.controller, true); drain(g);
                  }
               } else r.ghostSince = -1;
               if (!s.enabled) drain(g);
            }
            continue;
         }
         if (!s.enabled) {
            drain(g);
            if (g.records.stream().noneMatch(rec -> rec.state == State.IDLE))
               g.records.add(new Record(serial(), s, State.IDLE));
            else for (Record idle : g.records) if (idle.state == State.IDLE) idle.subject = s;
            continue;
         }
         if (r == null || r.state == State.DRAINING || r.state == State.IDLE) {
            g.records.removeIf(rec -> rec.state == State.IDLE);
            r = new Record(serial(), s, State.ACTIVE); g.records.add(r); g.active = r;
         } else {
            if (s.x != r.subject.x || s.z != r.subject.z || s.range != r.subject.range) r.cursor = 0;
            if (s.range < r.subject.range) r.shrinking = true;
            r.subject = s; r.ghostSince = -1; g.active = r;
         }
         } catch (RuntimeException failure) { report(g, "registry reconciliation", failure); }
      }
      for (Group g : groups.values()) if (!seen.contains(g.uuid) && !dormant.containsKey(g.uuid)) drain(g);
      while (dormant.size() > CompanionChunkHolds.MAX_DORMANT) {
         UUID oldest = dormant.keySet().iterator().next(); dormant.remove(oldest);
         dormantControllers.remove(oldest);
         Group evicted = groups.get(oldest);
         if (evicted != null && evicted.active != null && evicted.active.state == State.WAKING) drain(evicted);
      }
      for (Subject s : dormant.values()) {
         Group g = groups.computeIfAbsent(s.uuid, Group::new);
         try {
         WakeEligibility policy = wakeEligibility.get(s.uuid);
         if (policy == null || !java.util.Objects.equals(policy.settings, s.settings)
               || tick - policy.checkedAt >= CompanionChunkHolds.ELIGIBILITY_TICKS) {
            policy = new WakeEligibility(tick, s.settings, port.mayWake(s.uuid, s.owner, s.characterId, s.settings));
            wakeEligibility.put(s.uuid, policy);
         }
         if (!policy.allowed) { drain(g); continue; }
         if (g.active == null) {
            Record r = new Record(serial(), s, State.WAKING); g.records.add(r); g.active = r;
         }
         } catch (RuntimeException failure) { report(g, "wake eligibility", failure); }
      }
      for (Group g : groups.values()) {
         Record r = g.active;
         if (r != null && r.state == State.WAKING && r.wakeAdded >= 0 && tick - r.wakeAdded >= CompanionChunkHolds.WAKE_TICKS) {
            retireUnloaded(g.uuid);
            report(g, "wake timeout", new IllegalStateException("Companion did not register before the wake deadline"));
         }
      }
      wakeEligibility.keySet().retainAll(dormant.keySet());
   }

   /** Ends an unloaded body's record. Its controller is fenced, so a stale registration can't bring it back. */
   private void retireUnloaded(UUID uuid) {
      dormant.remove(uuid); wakeEligibility.remove(uuid);
      WeakReference<Object> original = dormantControllers.remove(uuid);
      Object controller = original == null ? null : original.get();
      if (controller != null) poisoned.put(controller, true);
      Group g = groups.get(uuid);
      if (g != null) drain(g);
   }

   private long serial() {
      if (nextSerial == Long.MAX_VALUE) throw new IllegalStateException("Chunk hold serials exhausted");
      return ++nextSerial;
   }

   private static void drain(Group g) {
      for (Record r : g.records) r.state = State.DRAINING;
      g.active = null;
   }

   private void prepare(Group g) {
      g.pending = 0;
      List<Hold> release = new ArrayList<>();
      for (Record r : g.records) {
         boolean outsideShrink = false;
         for (Hold h : r.holds.values()) {
            refreshReadiness(g, h);
            if (pending(h)) g.pending++;
            if (!h.apart && r.stale(h)) release.add(h);
            if (distance(h.pos, r.subject.x, r.subject.z) > r.subject.range) outsideShrink = true;
         }
         if (!outsideShrink) r.shrinking = false;
      }
      release.sort(Comparator.<Hold>comparingInt(h -> pending(h) ? 0 : h.record.state == State.DRAINING ? 1 : 2)
            .thenComparing(Comparator.comparingLong((Hold h) -> distance(h.pos,
                  g.active == null ? h.record.subject.x : g.active.subject.x,
                  g.active == null ? h.record.subject.z : g.active.subject.z)).reversed())
            .thenComparing(Comparator.comparingLong((Hold h) -> distanceSquared(h.pos,
                  g.active == null ? h.record.subject.x : g.active.subject.x,
                  g.active == null ? h.record.subject.z : g.active.subject.z)).reversed())
            .thenComparingLong(h -> h.record.serial).thenComparingLong(h -> h.pos));
      g.releases.clear(); g.releases.addAll(release);
   }

   private void refreshReadiness(Group g, Hold h) {
      boolean ready;
      try { ready = port.ready(h.record.subject.level, x(h.pos), z(h.pos)); }
      catch (RuntimeException e) { report(g, "readiness", e); return; }
      boolean becameReady = ready && !h.ready;
      h.ready = ready;
      if (becameReady && h.record.state == State.ACTIVE) {
         // Commit readiness before notifying observers. Their failure cannot undo a good ticket or repeat this transition.
         try { port.becameReady(h.record.subject.controller, x(h.pos), z(h.pos)); }
         catch (RuntimeException e) { report(g, "ready callback", e); }
      }
   }

   private boolean pending(Hold h) { return !h.ready && tick - h.added < PENDING_STALE_TICKS; }
   private long age(Hold h) { return clocks.get(h.record.subject.level) - h.stamp; }

   private Hold helpful(Group g, boolean pendingOnly) {
      while (!g.releases.isEmpty()) {
         Hold h = g.releases.peek();
         if (!h.record.holds.containsKey(h.pos) || h.apart) { g.releases.remove(); continue; }
         return pendingOnly && !pending(h) ? null : h;
      }
      return null;
   }

   private Hold farthestPending(Group g) {
      Hold farthest = null;
      for (Record r : g.records) for (Hold h : r.holds.values()) {
         if (!h.apart && pending(h) && (farthest == null || distance(h.pos, g.active.subject.x, g.active.subject.z)
               > distance(farthest.pos, g.active.subject.x, g.active.subject.z))) farthest = h;
      }
      return farthest;
   }

   private boolean canAdd(Group g, Record r) {
      return !failedAdd.contains(g.uuid) && advancing.contains(r.subject.level) && g.held < MAX_HELD && g.pending < PENDING_LIMIT;
   }

   private boolean conflicting(Group g, Record r, long p) {
      for (Record other : g.records) if (other != r && other.subject.level == r.subject.level) {
         Hold h = other.holds.get(p);
         if (h != null && h.apart) return true;
      }
      return false;
   }

   private boolean add(Group g, Record r, long p) {
      if (!canAdd(g, r) || added >= CHANGES_PER_TICK || r.holds.containsKey(p) || conflicting(g, r, p)) return false;
      Hold h = new Hold(r, p, tick, clocks.get(r.subject.level));
      // Partial construction: publish ownership BEFORE the side effect, even if vanilla throws after insertion.
      r.holds.put(p, h); r.renew.add(h); g.held++; g.pending++; added++;
      if (r.state == State.WAKING && r.wakeAdded < 0) r.wakeAdded = tick;
      try {
         port.add(r.subject.level, x(p), z(p), r.serial);
      } catch (RuntimeException e) {
         failedAdd.add(g.uuid); report(g, "addition", e);
         // Cleanup of a partially constructed ticket is mandatory and separate from the 64 planned releases.
         try { h.lastRemoval = tick; port.remove(r.subject.level, x(p), z(p), r.serial); forget(g, h); }
         catch (RuntimeException cleanup) { setApart(g, h); report(g, "addition cleanup", cleanup); }
         r.cursor = 0;
         return false;
      }
      // Readiness failures are observer failures, not failed ticket additions.
      refreshReadiness(g, h);
      if (h.ready) g.pending--;
      return true;
   }

   private void release(Group g, Hold h, boolean expiredUncertain) {
      if (!expiredUncertain) removed++;
      h.lastRemoval = tick;
      try {
         port.remove(h.record.subject.level, x(h.pos), z(h.pos), h.record.serial);
         forget(g, h);
      } catch (RuntimeException e) {
         setApart(g, h); report(g, "removal", e);
      }
   }

   private static void setApart(Group g, Hold h) {
      h.apart = true;
      if (!h.retryQueued) { h.retryQueued = true; g.apartRetries.add(h); }
   }

   private void retryApart() {
      List<Group> turns = new ArrayList<>(groups.values());
      int calls = 0, empty = 0;
      while (!turns.isEmpty() && calls < CHANGES_PER_TICK && empty < turns.size()) {
         Group g = turns.get(Math.floorMod(retryTurn++, turns.size()));
         Hold h = nextExpiredApart(g);
         if (h == null) { empty++; continue; }
         empty = 0; calls++;
         release(g, h, true);
      }
   }

   private Hold nextExpiredApart(Group g) {
      int remaining = g.apartRetries.size();
      while (remaining-- > 0) {
         Hold h = g.apartRetries.remove(); h.retryQueued = false;
         if (!h.apart || h.record.holds.get(h.pos) != h) continue;
         if (h.lastRemoval < tick
               && clocks.get(h.record.subject.level) - Math.max(h.stamp, h.possibleStamp) > CompanionChunkHolds.LEASE_TICKS)
            return h;
         setApart(g, h);
      }
      return null;
   }

   private void forget(Group g, Hold h) {
      if (h.record.holds.remove(h.pos) == null) return;
      h.record.renew.remove(h); g.held--;
      // The wake deadline belongs to the attempt, including failed additions and replacement tickets.
      if (pending(h)) g.pending--;
      if (h.record.wants(h.pos)) h.record.cursor = 0;
      if (g.active != null && g.active != h.record && g.active.subject.level == h.record.subject.level
            && g.active.wants(h.pos)) g.active.cursor = 0;
   }

   private int missing(Group g, Record r) {
      int result = 0, count = r.state == State.WAKING ? 1 : ChunkOffsets.count(r.subject.range);
      for (int i = 0; i < count; i++) {
         long p = offset(r, i);
         if (!r.holds.containsKey(p) && !conflicting(g, r, p)) result++;
      }
      return result;
   }

   private Long nextMissing(Group g, Record r) {
      int count = r.state == State.WAKING ? 1 : ChunkOffsets.count(r.subject.range);
      while (r.cursor < count) {
         long p = offset(r, r.cursor++);
         if (!r.holds.containsKey(p) && !conflicting(g, r, p)) return p;
      }
      return null;
   }

   private static long offset(Record r, int index) {
      return pos(r.subject.x + ChunkOffsets.dx(index), r.subject.z + ChunkOffsets.dz(index));
   }

   private void renew(Group g) {
      // Set-apart holds may return to the ordinary queue only while wanted; never renew unwanted ones.
      List<Hold> deferred = new ArrayList<>();
      for (int i = 0; i < RENEWALS_PER_TICK; ) {
         Hold oldest = null;
         for (Record r : g.records) {
            Hold head;
            while ((head = r.renew.peek()) != null && head.apart && !r.wants(head.pos)) deferred.add(r.renew.remove());
            if (head != null && advancing.contains(r.subject.level) && (oldest == null || age(head) > age(oldest))) oldest = head;
         }
         if (oldest == null || age(oldest) < RENEW_TICKS) break;
         Hold h = oldest;
         h.record.renew.remove(h); i++;
         try {
            port.renew(h.record.subject.level, x(h.pos), z(h.pos), h.record.serial);
            h.stamp = clocks.get(h.record.subject.level); h.possibleStamp = -1; h.apart = false;
            h.record.renew.add(h);
         } catch (RuntimeException e) {
            h.possibleStamp = clocks.get(h.record.subject.level); deferred.add(h); report(g, "renewal", e);
         }
      }
      for (Hold h : deferred) h.record.renew.add(h);
   }

   private void report(Group g, String operation, RuntimeException e) {
      report(g.uuid, operation, e);
   }

   private void report(UUID uuid, String operation, RuntimeException e) {
      String cause = operation + ":" + e.getClass().getName() + ":" + e.getMessage();
      if (reported.computeIfAbsent(uuid, ignored -> new HashSet<>()).add(cause)) port.failure(uuid, operation, e);
   }

   private void cleanup() {
      for (Iterator<Group> it = groups.values().iterator(); it.hasNext();) {
         Group g = it.next();
         g.records.removeIf(r -> r.holds.isEmpty() && r.state == State.DRAINING);
         if (g.records.isEmpty()) { it.remove(); if (!dormant.containsKey(g.uuid)) reported.remove(g.uuid); }
      }
   }

   public void ownSettingsChanged(UUID owner, String characterId, CompanionChunkSettings settings) {
      dormant.replaceAll((uuid, s) -> {
         if (!java.util.Objects.equals(owner, s.owner) || !java.util.Objects.equals(characterId, s.characterId)) return s;
         wakeEligibility.remove(uuid);
         return new Subject(s.uuid, s.owner, s.characterId, s.level, s.controller, s.entity, s.x, s.z,
               s.range, s.enabled, s.presence, settings);
      });
   }

   /**
    * Drops the dormant and waking records of this owner's character, or of every character for null. Their tickets
    * go through the ordinary release. A new body, even with the same UUID, is judged afresh.
    */
   public void forgetUnloaded(UUID owner, String characterId) {
      Set<UUID> gone = new HashSet<>();
      for (Subject s : dormant.values()) if (s.belongsTo(owner, characterId)) gone.add(s.uuid);
      for (Group g : groups.values()) if (g.active != null && g.active.state == State.WAKING
            && g.active.subject.belongsTo(owner, characterId)) gone.add(g.uuid);
      gone.forEach(this::retireUnloaded);
   }

   /** This controller's body never becomes dormant and never holds again. */
   public void fence(Object controller) { poisoned.put(controller, true); }

   public List<Lease> leases() {
      List<Lease> result = new ArrayList<>();
      for (Group g : groups.values()) for (Record r : g.records) for (Hold h : r.holds.values())
         result.add(new Lease(g.uuid, r.subject.level, r.serial, x(h.pos), z(h.pos), h.stamp,
               h.possibleStamp, h.added, h.apart, r.state));
      return result;
   }

   public List<Long> heldChunks(UUID uuid, Object level) {
      Group g = groups.get(uuid);
      if (g == null) return List.of();
      Set<Long> result = new java.util.LinkedHashSet<>();
      for (Record r : g.records) if (r.subject.level == level) result.addAll(r.holds.keySet());
      return List.copyOf(result);
   }

   public Set<Long> heldChunks(Object level) {
      Set<Long> result = new HashSet<>();
      for (Group g : groups.values()) for (Record r : g.records) if (r.subject.level == level) result.addAll(r.holds.keySet());
      return result;
   }

   public int dormantCount() { return dormant.size(); }
   public void serverStopping() {
      groups.clear(); dormant.clear(); dormantControllers.clear(); wakeEligibility.clear();
      previous.clear(); clocks.clear(); poisoned.clear(); reported.clear();
   }
   public static long pos(int x, int z) { return (x & 0xffffffffL) | ((z & 0xffffffffL) << 32); }
   public static int x(long pos) { return (int) pos; }
   public static int z(long pos) { return (int) (pos >>> 32); }
   private static long distance(long p, int x, int z) { return Math.max(Math.abs((long)x(p) - x), Math.abs((long)z(p) - z)); }
   private static long distanceSquared(long p, int x, int z) { long dx = (long)x(p) - x, dz = (long)z(p) - z; return dx * dx + dz * dz; }
}
