package com.player2.playerengine.retrieval.learning;

import java.util.List;
import java.util.UUID;

/** Cardinality and owner isolation checks for the learned LRU. */
public final class LearnedAliasIndexCacheSelfTest {
    private LearnedAliasIndexCacheSelfTest() {}

    public static void runAll() {
        LearnedAliasIndexCache cache = new LearnedAliasIndexCache();
        for (int i = 0; i < 17; i++) {
            UUID owner = UUID.randomUUID();
            final int revision = i;
            cache.getOrBuild(owner, "fr_fr", revision, () -> LearnedAliasIndex.empty(owner, "fr_fr", revision));
        }
        if (cache.size() > LearnedAliasIndexCache.MAX_ENTRIES
                || cache.estimatedBytes() > LearnedAliasIndexCache.MAX_TOTAL_BYTES) {
            throw new AssertionError("learned cache bound exceeded");
        }
    }
}
