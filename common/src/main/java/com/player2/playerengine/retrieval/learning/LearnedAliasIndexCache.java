package com.player2.playerengine.retrieval.learning;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Access-order learned-index cache with fixed cardinality, idle, and heap ceilings. */
public final class LearnedAliasIndexCache {
    public static final int MAX_ENTRIES = 16;
    public static final long IDLE_MILLIS = 15 * 60 * 1000L;
    public static final long MAX_TOTAL_BYTES = 32L * 1024L * 1024L;

    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long totalBytes;

    public synchronized LearnedAliasIndex getOrBuild(UUID ownerUuid, String locale, long revision,
                                                     Supplier<LearnedAliasIndex> builder) {
        if (ownerUuid == null || builder == null) throw new IllegalArgumentException("learned cache key required");
        String normalized = SupportedCommandLocales.requireLocale(locale);
        if (!SupportedCommandLocales.isSupported(normalized)) throw new IllegalArgumentException("unsupported learned locale");
        Key key = new Key(ownerUuid, normalized, revision);
        long now = System.currentTimeMillis();
        evictIdle(now);
        Entry existing = entries.get(key);
        if (existing != null) { existing.lastAccess = now; return existing.index; }
        // The monitor is intentionally held through construction: this is the single-flight fence.
        LearnedAliasIndex built = builder.get();
        if (built == null || !ownerUuid.equals(built.ownerUuid()) || !normalized.equals(built.locale())
                || revision != built.revision()) throw new IllegalArgumentException("learned index identity mismatch");
        if (built.estimatedBytes() > LearnedAliasIndex.MAX_INDEX_BYTES) throw new OversizeException();
        Entry added = new Entry(built, now);
        Entry replaced = entries.put(key, added);
        if (replaced != null) totalBytes -= replaced.index.estimatedBytes();
        totalBytes += built.estimatedBytes();
        evictOverflow();
        return built;
    }

    public synchronized void invalidateOwner(UUID ownerUuid) {
        if (ownerUuid == null) return;
        Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Key, Entry> entry = iterator.next();
            if (ownerUuid.equals(entry.getKey().ownerUuid())) { totalBytes -= entry.getValue().index.estimatedBytes(); iterator.remove(); }
        }
    }

    public synchronized void clear() {
        entries.clear();
        totalBytes = 0;
    }

    public synchronized int size() { return entries.size(); }
    public synchronized long estimatedBytes() { return totalBytes; }

    private void evictIdle(long now) {
        Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Key, Entry> entry = iterator.next();
            if (now - entry.getValue().lastAccess >= IDLE_MILLIS) {
                totalBytes -= entry.getValue().index.estimatedBytes(); iterator.remove();
            }
        }
    }

    private void evictOverflow() {
        Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
        while ((entries.size() > MAX_ENTRIES || totalBytes > MAX_TOTAL_BYTES) && iterator.hasNext()) {
            Map.Entry<Key, Entry> entry = iterator.next();
            totalBytes -= entry.getValue().index.estimatedBytes(); iterator.remove();
        }
    }

    private record Key(UUID ownerUuid, String locale, long revision) {}
    private static final class Entry {
        private final LearnedAliasIndex index;
        private long lastAccess;
        private Entry(LearnedAliasIndex index, long lastAccess) { this.index = index; this.lastAccess = lastAccess; }
    }
    public static final class OversizeException extends IllegalArgumentException {
        public OversizeException() { super("learned index exceeds bounded heap"); }
    }
}
