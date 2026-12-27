package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;
import com.player2.playerengine.retrieval.locale.LocalizedAliasIndex;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;

import java.util.UUID;

/**
 * Startup-owned production retrieval composition registry.
 *
 * <p>The locale catalogue is published exactly once per JVM startup.  Overlay/index reloads never
 * reparse or replace the reviewed locale resources; every turn therefore observes the same immutable
 * six-status catalogue reference.</p>
 */
public final class ProductionRetrievalRegistry {
    private static volatile ProductionLocaleCatalogLoader.LoadResult localeCatalog;

    private ProductionRetrievalRegistry() {}

    public static synchronized void initialize() {
        if (localeCatalog != null) return;
        localeCatalog = ProductionLocaleCatalogLoader.load();
    }

    public static ProductionLocaleCatalogLoader.LoadResult localeCatalog() {
        return localeCatalog;
    }

    public static ToolRetrievalService compose(ToolRetriever canonical,
                                               RetrievalTurnSnapshot snapshot,
                                               LearnedAliasIndex learned) {
        return compose(canonical, null, snapshot, learned);
    }

    public static ToolRetrievalService compose(ToolRetriever canonical,
                                               RetrievalTurnCoordinator turn,
                                               LearnedAliasIndex learned) {
        return compose(canonical, turn, turn == null ? null : turn.snapshot(), learned);
    }

    private static ToolRetrievalService compose(ToolRetriever canonical,
                                                RetrievalTurnCoordinator turn,
                                                RetrievalTurnSnapshot snapshot,
                                                LearnedAliasIndex learned) {
        if (canonical == null) return null;
        if (snapshot == null) {
            return new ComposedToolRetriever(canonical, null, null, snapshot, turn);
        }
        LocalizedAliasIndex index = null;
        if (!snapshot.isEnglishFallback() && !"en_us".equals(snapshot.activeRetrievalLocale())) {
            ProductionLocaleCatalogLoader.LoadResult catalog = localeCatalog();
            index = catalog == null ? null : catalog.index(snapshot.activeRetrievalLocale());
        }
        LearnedAliasIndex effective = learned == null || !snapshot.learningAllowed()
                || !snapshot.ownerUuid().equals(learned.ownerUuid())
                || !snapshot.activeRetrievalLocale().equals(learned.locale()) ? null : learned;
        return new ComposedToolRetriever(canonical, index, effective, snapshot, turn);
    }

    public static boolean hasOwnerLocale(UUID ownerUuid, String locale) {
        ProductionLocaleCatalogLoader.LoadResult loaded = localeCatalog();
        if (loaded == null) return false;
        ProductionLocaleCatalogLoader.Status status = loaded.status(locale);
        return status != null && status.available();
    }
}
