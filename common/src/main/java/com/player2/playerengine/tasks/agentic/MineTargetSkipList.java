package com.player2.playerengine.tasks.agentic;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.BlockPos;

/** The blocks the mine task gave up on, one list per controller. Times are game time. */
public final class MineTargetSkipList {
   /** 5 min: longer than a default mine and its retry. */
   public static final long SKIP_TICKS = 6_000L;
   /** When full, the entry that expires soonest goes. */
   public static final int MAX_ENTRIES = 256;

   /** One given-up block. {@code requestId} names the {@code MineBlockTask} object that added it. */
   public record Entry(String dimension, BlockPos pos, String blockId, long expiresAt, long requestId) {
   }

   private record Key(String dimension, long pos) {
   }

   private final Map<Key, Entry> entries = new HashMap<>();

   /** Leaves this block out until {@code gameTime + SKIP_TICKS}. */
   public void add(String dimension, BlockPos pos, String blockId, long requestId, long gameTime) {
      Key key = new Key(dimension, pos.asLong());
      if (this.entries.size() >= MAX_ENTRIES && !this.entries.containsKey(key)) {
         this.entries.values().removeIf(entry -> gameTime >= entry.expiresAt());
         if (this.entries.size() >= MAX_ENTRIES) {
            this.entries.entrySet().stream()
                  .min(Comparator.comparingLong(entry -> entry.getValue().expiresAt()))
                  .map(Map.Entry::getKey)
                  .ifPresent(this.entries::remove);
         }
      }
      this.entries.put(key, new Entry(dimension, BlockPos.of(pos.asLong()), blockId, gameTime + SKIP_TICKS, requestId));
   }

   /**
    * The entry that leaves this block out, or empty. An entry that has expired, or whose block is no longer
    * {@code blockId}, is removed here.
    */
   public Optional<Entry> find(String dimension, BlockPos pos, String blockId, long gameTime) {
      Key key = new Key(dimension, pos.asLong());
      Entry entry = this.entries.get(key);
      if (entry == null) {
         return Optional.empty();
      }
      if (gameTime >= entry.expiresAt() || !entry.blockId().equals(blockId)) {
         this.entries.remove(key);
         return Optional.empty();
      }
      return Optional.of(entry);
   }

   public int size() {
      return this.entries.size();
   }
}
