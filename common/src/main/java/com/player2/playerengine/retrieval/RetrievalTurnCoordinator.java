package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.CommandLocalePolicy;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;

import java.util.UUID;

/** Creates one immutable locale/revision fence before a turn and carries it through retries. */
public final class RetrievalTurnCoordinator {
    public enum State { PROVISIONAL, SEALED }

    private final CommandLocalePolicy.Resolution resolution;
    private volatile RetrievalTurnSnapshot snapshot;
    private final RetrievalPromptCache promptCache;
    private State state = State.PROVISIONAL;
    private boolean fallbackCommitted;

    private RetrievalTurnCoordinator(CommandLocalePolicy.Resolution resolution,
                                     RetrievalPromptCache promptCache) {
        if (resolution == null) throw new IllegalArgumentException("locale resolution required");
        this.resolution = resolution;
        this.snapshot = resolution.snapshot();
        this.promptCache = promptCache == null ? new RetrievalPromptCache() : promptCache;
    }

    public static RetrievalTurnCoordinator begin(UUID ownerUuid, String ownerLanguage, String clientHint,
                                                 boolean localizedAliasesEnabled,
                                                 ProductionLocaleCatalogLoader.LoadResult catalog,
                                                 long learnedRevision) {
        return begin(ownerUuid, ownerLanguage, clientHint, localizedAliasesEnabled, catalog,
                learnedRevision, null);
    }

    /** Wraps an already-frozen conversation snapshot for an inherited agentic planning turn. */
    public static RetrievalTurnCoordinator sealed(RetrievalTurnSnapshot snapshot) {
        return sealed(snapshot, false);
    }

    /** Wraps a published snapshot while retaining the source of its locale selection. */
    public static RetrievalTurnCoordinator sealed(RetrievalTurnSnapshot snapshot,
                                                  boolean followsMinecraft) {
        if (snapshot == null) throw new IllegalArgumentException("sealed retrieval snapshot required");
        CommandLocalePolicy.Resolution resolution = new CommandLocalePolicy.Resolution(
                snapshot.resolvedPreferenceLocale(), snapshot.activeRetrievalLocale(), snapshot,
                snapshot.packStatusReason(), followsMinecraft, snapshot.learningAllowed());
        RetrievalTurnCoordinator coordinator = new RetrievalTurnCoordinator(resolution, null);
        coordinator.state = State.SEALED;
        return coordinator;
    }

    public static RetrievalTurnCoordinator begin(UUID ownerUuid, String ownerLanguage, String clientHint,
                                                 boolean localizedAliasesEnabled,
                                                 ProductionLocaleCatalogLoader.LoadResult catalog,
                                                 long learnedRevision,
                                                 RetrievalPromptCache promptCache) {
        return new RetrievalTurnCoordinator(CommandLocalePolicy.resolve(ownerUuid, ownerLanguage, clientHint,
                localizedAliasesEnabled, catalog, learnedRevision), promptCache);
    }

    public CommandLocalePolicy.Resolution resolution() { return resolution; }
    public RetrievalTurnSnapshot snapshot() { return snapshot; }
    public RetrievalPromptCache promptCache() { return promptCache; }
    public synchronized State state() { return state; }
    public synchronized boolean isSealed() { return state == State.SEALED; }

    /** Seals the turn immediately before its first prompt/model submission. */
    public synchronized RetrievalTurnSnapshot seal() {
        state = State.SEALED;
        return snapshot;
    }

    /**
     * Commits the sole permitted pre-publication transition: an available localized pack to a
     * bounded English fallback with otherwise identical turn provenance.
     */
    public synchronized RetrievalTurnSnapshot commitEffectiveSnapshot(RetrievalTurnSnapshot candidate) {
        if (candidate == null || candidate.equals(snapshot)) return snapshot;
        if (state == State.SEALED) {
            throw new IllegalStateException("retrieval turn is sealed");
        }
        if (fallbackCommitted) {
            throw new IllegalStateException("retrieval fallback already committed");
        }
        RetrievalTurnSnapshot current = snapshot;
        boolean sameFence = current.ownerUuid().equals(candidate.ownerUuid())
                && current.resolvedPreferenceLocale().equals(candidate.resolvedPreferenceLocale())
                && current.canonicalCommandSetHash().equals(candidate.canonicalCommandSetHash())
                && current.normalizationVersion() == candidate.normalizationVersion()
                && current.learnedRevision() == candidate.learnedRevision()
                && current.killSwitchState() == candidate.killSwitchState();
        if (!sameFence || !current.isAvailableLocalizedPack() || !candidate.isEnglishFallback()
                || candidate.learningAllowed()
                || !RetrievalFailureReason.isCode(candidate.packStatusReason())) {
            throw new IllegalArgumentException("invalid retrieval fallback transition");
        }
        snapshot = candidate;
        fallbackCommitted = true;
        promptCache.invalidate();
        return snapshot;
    }

    public boolean accepts(RetrievalTurnSnapshot candidate) { return snapshot.cacheKey().equals(candidate == null ? null : candidate.cacheKey()); }
}
