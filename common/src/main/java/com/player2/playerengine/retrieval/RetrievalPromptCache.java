package com.player2.playerengine.retrieval;

import java.util.List;

/** Provenance-fenced cache for hits and the rendered valid-command block. */
public final class RetrievalPromptCache {
    private Entry entry;

    public synchronized Entry get(RetrievalTurnSnapshot snapshot) {
        if (entry == null || snapshot == null || !entry.key().matches(snapshot)) return null;
        return entry;
    }

    public synchronized void put(RetrievalTurnSnapshot snapshot, List<RetrievalHit> hits,
                                 String renderedValidCommands) {
        if (snapshot == null) throw new IllegalArgumentException("snapshot required");
        if (renderedValidCommands == null
                || renderedValidCommands.length() > 128 * 1024) {
            throw new IllegalArgumentException("prompt block exceeds bound");
        }
        entry = new Entry(snapshot.cacheKey(), hits, renderedValidCommands);
    }

    public synchronized void invalidate() { entry = null; }

    public synchronized boolean matches(RetrievalTurnSnapshot snapshot) {
        return get(snapshot) != null;
    }

    public record Entry(RetrievalPromptCacheKey key, List<RetrievalHit> hits, String renderedValidCommands) {
        public Entry {
            if (key == null || hits == null || renderedValidCommands == null) throw new IllegalArgumentException("cache entry required");
            hits = List.copyOf(hits);
        }
    }
}
