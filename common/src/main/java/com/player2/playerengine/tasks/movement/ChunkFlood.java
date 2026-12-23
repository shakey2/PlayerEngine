package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.automaton.cache.WorldScan;
import com.player2.playerengine.util.helpers.SearchWork;
import java.util.*;
import net.minecraft.world.level.ChunkPos;

/** Incremental flood: callbacks enqueue; only tick performs bounded work. */
public final class ChunkFlood {
   public static final int CHUNKS_PER_TICK = 64, WORK_PER_TICK = 200_000;
   public static final long MAX_TOTAL_WORK = 120_000_000L;
   public static final int SEARCH_WAIT_TICKS = 6_000, MAX_CONSIDERED_CHUNKS = 16_384;
   public interface Port extends WorldScan.Source {
      boolean readyNow(ChunkPos pos);
      /** Used for predicates without a block scan, such as the biome at a chunk's origin. */
      boolean within(ChunkPos pos);
   }
   private final Port port;
   private final WorldScan.Matcher matcher;
   private final long totalLimit;
   private final ArrayDeque<ChunkPos> queue = new ArrayDeque<>();
   private final Set<ChunkPos> considered = new HashSet<>(), searched = new HashSet<>();
   private final Set<ChunkPos> waiting = new LinkedHashSet<>(), matches = new HashSet<>();
   private record Cursor(int section, boolean read, boolean matched) {}
   private final Map<ChunkPos, Cursor> paused = new HashMap<>();
   private final SearchWork work = new SearchWork();
   private ChunkPos current;
   private WorldScan.Chunk chunk;
   private int section, idle;
   private boolean read, matched, finished, complete = true;
   public ChunkFlood(Port port, WorldScan.Matcher matcher) { this(port, matcher, MAX_TOTAL_WORK); }
   public ChunkFlood(Port port, WorldScan.Matcher matcher, long totalLimit) {
      if (matcher != null && matcher.targets() != 0) throw new IllegalArgumentException("Flood compares only the block set");
      this.port = port; this.matcher = matcher; this.totalLimit = totalLimit;
   }
   public void enqueue(ChunkPos pos) {
      if (finished || considered.contains(pos)) return;
      if (considered.size() == MAX_CONSIDERED_CHUNKS) { markIncomplete(); return; }
      considered.add(pos); queue.add(pos);
   }
   /** Refused admission never discards work already admitted. */
   public void markIncomplete() { if (!finished) complete = false; }
   public void tick() {
      if (finished) return;
      boolean woke = false;
      for (var it = waiting.iterator(); it.hasNext();) {
         ChunkPos pos = it.next();
         if (port.readyNow(pos)) { it.remove(); queue.add(pos); woke = true; }
      }
      long start = work.total();
      int searchedBefore = searched.size();
      int chunks = 0;
      while (!finished && chunks < CHUNKS_PER_TICK) {
         if (current != null && !port.readyNow(current)) {
            paused.put(current, new Cursor(section, read, matched));
            waiting.add(current); current = null; chunk = null; chunks++;
            continue;
         }
         if (current == null) {
            if (queue.isEmpty()) break;
            current = queue.remove();
            chunk = port.ready(current);
            if (chunk == null) { waiting.add(current); current = null; chunks++; continue; }
            Cursor cursor = paused.remove(current);
            section = cursor == null ? 0 : cursor.section();
            read = cursor != null && cursor.read();
            matched = cursor != null && cursor.matched();
         }
         if (matcher != null && section < chunk.order().length) {
            var states = chunk.sections().get(chunk.order()[section]);
            if (states == null) { section++; continue; }
            long needed = read ? SearchWork.SECTION_BLOCKS : SearchWork.PALETTE_MAX;
            if (totalLimit - work.total() < needed) { end(false); break; }
            if (WORK_PER_TICK - (work.total() - start) < needed) break;
            if (!read) {
               read = matcher.palette(states, work);
               if (!read) section++;
            } else {
               matcher.read(states, work, p -> {
                  if (!matched) { matched = true; matches.add(current); }
               }, current, chunk.minY() + 16 * chunk.order()[section]);
               section++; read = false;
            }
            continue;
         }
         if (matcher == null) matched = port.within(current);
         searched.add(current);
         if (matched) {
            ChunkPos expanded = current;
            matches.add(expanded);
            enqueue(new ChunkPos(expanded.x + 1, expanded.z));
            enqueue(new ChunkPos(expanded.x - 1, expanded.z));
            enqueue(new ChunkPos(expanded.x, expanded.z + 1));
            enqueue(new ChunkPos(expanded.x, expanded.z - 1));
         }
         current = null; chunks++;
      }
      if (finished) return;
      if (woke || work.total() != start || searched.size() != searchedBefore) idle = 0;
      else if (!waiting.isEmpty() && ++idle >= SEARCH_WAIT_TICKS) end(false);
      if (current == null && queue.isEmpty() && waiting.isEmpty()) end(complete);
   }
   private void end(boolean complete) {
      if (finished) return; // Exhaustion is terminal; clearing its queues must never turn it into a complete scan.
      if (current != null && matched) matches.add(current);
      this.complete = complete; finished = true; queue.clear(); waiting.clear(); paused.clear(); current = null; chunk = null;
   }
   public boolean isFinished() { return finished; }
   public boolean failedSearch() { return finished; }
   public boolean complete() { return complete; }
   public Set<ChunkPos> searched() { return Set.copyOf(searched); }
   public Set<ChunkPos> matches() { return Set.copyOf(matches); }
   public List<ChunkPos> waiting() { return List.copyOf(waiting); }
   public int queued() { return queue.size() + (current == null ? 0 : 1); }
   public SearchWork work() { return work; }
}
