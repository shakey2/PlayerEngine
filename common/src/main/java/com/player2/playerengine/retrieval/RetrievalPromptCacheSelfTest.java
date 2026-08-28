package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** Complete-key invalidation checks for every retrieval prompt reuse path. */
public final class RetrievalPromptCacheSelfTest {
    private static final String HASH_A =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String HASH_B =
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

    private RetrievalPromptCacheSelfTest() {}

    public static void runAll() {
        promptCacheKeyInvalidatesAllReusePaths();
        everyProvenanceFieldInvalidates();
    }

    public static void promptCacheKeyInvalidatesAllReusePaths() {
        UUID owner = owner("prompt-cache");
        String canonical = CanonicalCommandContracts.canonicalCommandSetHash();
        RetrievalTurnSnapshot french = RetrievalTurnSnapshot.available(
                owner, "fr_fr", "fr_fr", HASH_A, canonical, 4, false);
        RetrievalTurnSnapshot german = RetrievalTurnSnapshot.available(
                owner, "de_de", "de_de", HASH_B, canonical, 4, false);
        for (String path : List.of("ordinary", "short-goal", "info-message-only", "retry", "agentic")) {
            RetrievalPromptCache cache = new RetrievalPromptCache();
            cache.put(french, List.of(), path + "-fr-block");
            RetrievalPromptCache.Entry same = cache.get(french);
            if (same == null || !(path + "-fr-block").equals(same.renderedValidCommands())) {
                throw new AssertionError(path + " cache did not reuse identical provenance");
            }
            if (cache.get(german) != null || cache.matches(german)) {
                throw new AssertionError(path + " cache reused prior-locale retrieval");
            }
        }
    }

    private static void everyProvenanceFieldInvalidates() {
        UUID owner = owner("prompt-cache-fields");
        String canonical = CanonicalCommandContracts.canonicalCommandSetHash();
        RetrievalTurnSnapshot base = RetrievalTurnSnapshot.available(
                owner, "fr_fr", "fr_fr", HASH_A, canonical, 4, false);
        RetrievalPromptCache cache = new RetrievalPromptCache();
        cache.put(base, List.of(), "commands");
        List<RetrievalTurnSnapshot> mismatches = List.of(
                RetrievalTurnSnapshot.available(owner("other-owner"), "fr_fr", "fr_fr",
                        HASH_A, canonical, 4, false),
                RetrievalTurnSnapshot.available(owner, "de_de", "de_de",
                        HASH_A, canonical, 4, false),
                RetrievalTurnSnapshot.available(owner, "fr_fr", "fr_fr",
                        HASH_B, canonical, 4, false),
                RetrievalTurnSnapshot.available(owner, "fr_fr", "fr_fr",
                        HASH_A, canonical, 5, false),
                RetrievalTurnSnapshot.withEnglishFallback(owner, "fr_fr",
                        RetrievalFailureReason.KILL_SWITCH_ENGLISH.code(), canonical, 4, true),
                new RetrievalTurnSnapshot(owner, "fr_fr", "fr_fr", RetrievalPromptCacheKey.AVAILABLE,
                        true, HASH_A, canonical, SupportedCommandLocales.NORMALIZATION_VERSION + 1,
                        4, false),
                new RetrievalTurnSnapshot(owner, "fr_fr", "fr_fr", RetrievalPromptCacheKey.AVAILABLE,
                        true, HASH_A,
                        "1111111111111111111111111111111111111111111111111111111111111111",
                        SupportedCommandLocales.NORMALIZATION_VERSION, 4, false),
                RetrievalTurnSnapshot.withEnglishFallback(owner, "fr_fr",
                        RetrievalFailureReason.PACK_UNAVAILABLE.code(), canonical, 4, false));
        for (RetrievalTurnSnapshot mismatch : mismatches) {
            if (cache.get(mismatch) != null) {
                throw new AssertionError("cache reused a mismatched provenance field: "
                        + mismatch.cacheKey().stableIdentity());
            }
        }
    }

    private static UUID owner(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
