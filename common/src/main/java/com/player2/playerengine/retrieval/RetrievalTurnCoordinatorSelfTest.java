package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.LocalizedAliasIndex;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;
import java.util.Map;
import java.util.UUID;

/** Snapshot immutability/fence check used by the locale self-test suite. */
public final class RetrievalTurnCoordinatorSelfTest {
    private RetrievalTurnCoordinatorSelfTest() {}

    public static void runAll() {
        RetrievalTurnCoordinator coordinator = RetrievalTurnCoordinator.begin(UUID.randomUUID(),
                "follow_minecraft", null, true, null, 0);
        if (!coordinator.accepts(coordinator.snapshot())) throw new AssertionError("turn snapshot not stable");
        oneWayFallbackTransition();
    }

    private static void oneWayFallbackTransition() {
        UUID owner = UUID.randomUUID();
        LocalizedAliasIndex index = LocalizedAliasIndex.build(
                RetrievalLocaleCatalogFixture.single("fr_fr", "récupère les bûches", "récupérer", "objet"));
        String packHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        ProductionLocaleCatalogLoader.Status status = new ProductionLocaleCatalogLoader.Status(
                "fr_fr", RetrievalPromptCacheKey.AVAILABLE, packHash, index, "1.0.0");
        ProductionLocaleCatalogLoader.LoadResult loaded = new ProductionLocaleCatalogLoader.LoadResult(
                Map.of("fr_fr", status), Map.of("fr_fr", index), true, RetrievalPromptCacheKey.AVAILABLE);
        RetrievalTurnCoordinator coordinator = RetrievalTurnCoordinator.begin(
                owner, "fr_fr", null, true, loaded, 9);
        RetrievalTurnSnapshot provisional = coordinator.snapshot();
        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                owner, "fr_fr", RetrievalFailureReason.PACK_SCHEMA_INVALID.code(),
                provisional.canonicalCommandSetHash(), 9, false);
        coordinator.commitEffectiveSnapshot(fallback);
        if (!coordinator.snapshot().equals(fallback) || coordinator.accepts(provisional)
                || coordinator.snapshot().learningAllowed()) {
            throw new AssertionError("one-way fallback fence was not committed");
        }
        coordinator.seal();
        try {
            coordinator.commitEffectiveSnapshot(provisional);
            throw new AssertionError("sealed turn accepted a post-publication locale mutation");
        } catch (IllegalStateException expected) {
            // Prompt publication is the terminal locale fence for the turn.
        }
    }
}
