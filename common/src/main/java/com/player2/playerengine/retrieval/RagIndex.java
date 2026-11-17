package com.player2.playerengine.retrieval;

import com.player2.playerengine.PlayerEnginePaths;
import com.player2.playerengine.player2api.Player2NpcOwnerSettingsReader;
import com.player2.playerengine.player2api.Player2NpcPersistencePaths;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.network.CommandLocaleHintStore;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndexCache;
import com.player2.playerengine.retrieval.learning.LearnedAliasStoreV2;
import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;
import com.player2.playerengine.retrieval.overlay.ToolOverlay;
import com.player2.playerengine.retrieval.overlay.ToolOverlayLoader;
import com.player2.playerengine.retrieval.overlay.ToolOverlayMerger;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Per-owner-aware holder for {@link ToolRetriever} instances.
 *
 * <h3>Architecture</h3>
 * <ul>
 *   <li>{@link #globalInstance} — baseline seed metadata + global overlay
 *       ({@code playerengine/tool_overrides.json}). Disk-cached at
 *       {@code playerengine/data/rag_index/}; survives restarts without rebuild cost.
 *   <li>{@link #perOwnerCache} — per-owner retrievers built in-memory by merging the same
 *       global overlay with the per-owner overlay
 *       ({@code world/player2npc/.../owners/<uuid>/tool_overrides.json}). Lazy-built on
 *       first access; evicted and rebuilt whenever {@link #reloadAll} is called.
 * </ul>
 *
 * <h3>Reload race semantics</h3>
 * Callers that hold a reference to a retrieved {@link ToolRetriever} continue using the old
 * instance for the duration of their retrieval call. The volatile write in
 * {@link #reloadGlobal()} and the {@link ConcurrentHashMap} eviction in
 * {@link #invalidateOwnerCache()} ensure subsequent callers observe the new instance.
 * No in-flight retrieval is interrupted; no lock is held during the retrieval itself.
 *
 * <h3>Thread safety</h3>
 * {@link #initialize()} and {@link #reloadGlobal()} are {@code synchronized} to avoid
 * duplicate builds. {@link #getForOwner} builds outside the map and publishes with
 * {@code putIfAbsent}, so no caller ever waits on another thread's owner build; a race may
 * build twice but both results are equivalent and only one is published.
 * {@link #prepareForOwner} lets a non-server lane pay that build before the server thread
 * needs it.
 */
public final class RagIndex {

    private static final Logger LOGGER = LogManager.getLogger(RagIndex.class);

    /** Global retriever: baseline + global overlay, disk-cached. */
    private static volatile ToolRetriever globalInstance;

    /**
     * Per-owner retriever cache: global + per-owner overlay, in-memory only.
     * Evicted on reload; lazy rebuilt on next access.
     */
    private static final Map<UUID, ToolRetriever> perOwnerCache = new ConcurrentHashMap<>();
    /**
     * Bumped by every owner-cache eviction. A build that started before the bump is never published, so an
     * invalidation can not be overwritten by an in-flight build that read the pre-eviction overlay.
     */
    private static final AtomicLong ownerCacheGeneration = new AtomicLong();
    private static final LearnedAliasIndexCache learnedAliasCache = new LearnedAliasIndexCache();
    private static final UUID GLOBAL_DIAGNOSTIC_OWNER = new UUID(0L, 0L);

    private RagIndex() {}

    // -------------------------------------------------------------------------
    // Initialisation (called once at mod init)
    // -------------------------------------------------------------------------

    /**
     * Builds or loads the global retriever. Safe to call multiple times; subsequent calls
     * are no-ops if {@link #globalInstance} is already populated.
     *
     * <p>Called from {@code PlayerEngine.onInitialize()} after command registration.
     */
    public static synchronized void initialize() {
        if (globalInstance != null) return;
        globalInstance = buildGlobal();
        ProductionRetrievalRegistry.initialize();
    }

    // -------------------------------------------------------------------------
    // Public accessors
    // -------------------------------------------------------------------------

    /**
     * Returns the global retriever (baseline + global overlay), or {@code null} if
     * {@link #initialize()} has not been called or failed.
     */
    public static ToolRetriever getGlobal() {
        return globalInstance;
    }

    /**
     * Returns the per-owner retriever for {@code ownerUuid}, building it lazily on first
     * access. Falls back to {@link #getGlobal()} if the build fails.
     *
     * <p>If the owner has no per-owner overlay file, the returned retriever is identical in
     * results to the global retriever (global overlay applied, no extra overlay on top).
     *
     * @param server   the running {@link MinecraftServer} (used to locate the world directory)
     * @param ownerUuid the owner whose overlay should be applied
     * @return a non-null retriever; falls back to global on error
     */
    public static ToolRetriever getForOwner(MinecraftServer server, UUID ownerUuid) {
        if (ownerUuid == null || server == null) return getGlobal();
        return getForOwner(ownerUuid, () -> buildForOwner(server, ownerUuid));
    }

    /**
     * Same production cache path with an offline loader for the capture threading fixture.
     *
     * <p>The build runs <em>outside</em> the map computation and is then published with
     * {@code putIfAbsent}, so a caller that finds the owner cold never blocks on another thread's
     * build the way {@code computeIfAbsent} did. Two cold callers for one owner may each build; both
     * results are equivalent and only the first published instance is kept, so every caller still
     * observes one retriever.
     */
    static ToolRetriever getForOwner(UUID ownerUuid, Supplier<ToolRetriever> loader) {
        ToolRetriever cached = perOwnerCache.get(ownerUuid);
        if (cached != null) return cached;
        long generation = ownerCacheGeneration.get();
        ToolRetriever built;
        try {
            built = loader.get();
        } catch (Exception e) {
            LOGGER.warn("RAG: per-owner build failed for {} — falling back to global: {}",
                    ownerUuid, e.getMessage());
            built = globalInstance;
        }
        if (built == null) return null;
        // Evicted while this build ran: hand the caller a usable retriever without reviving stale state.
        if (ownerCacheGeneration.get() != generation) return built;
        ToolRetriever published = perOwnerCache.putIfAbsent(ownerUuid, built);
        if (published != null) return published;
        if (ownerCacheGeneration.get() != generation) perOwnerCache.remove(ownerUuid, built);
        return built;
    }

    /**
     * Preparation lane: build and publish {@code ownerUuid}'s retriever on the calling thread so a later
     * server-thread pass finds it warm. Must not be called on the server thread — that would reintroduce the
     * cold build this exists to move off it. Best effort: a failure leaves the owner cold and the server
     * thread resolves it on demand, exactly as before.
     */
    public static void prepareForOwner(MinecraftServer server, UUID ownerUuid) {
        if (server == null) return;
        prepareForOwner(ownerUuid, () -> buildForOwner(server, ownerUuid));
    }

    /** Same preparation path with an offline loader for the capture threading fixture. */
    static void prepareForOwner(UUID ownerUuid, Supplier<ToolRetriever> loader) {
        if (ownerUuid == null || perOwnerCache.containsKey(ownerUuid)) return;
        try {
            getForOwner(ownerUuid, loader);
        } catch (RuntimeException unavailable) {
            LOGGER.debug("RAG: off-thread preparation skipped for {}: {}", ownerUuid, unavailable.getMessage());
        }
    }

    /**
     * Thread-safe: true when {@code ownerUuid}'s retriever is already published, so a server-thread pass reads it
     * without building. A concurrent invalidation may make it cold again right after this returns.
     */
    public static boolean isPreparedForOwner(UUID ownerUuid) {
        return ownerUuid != null && perOwnerCache.containsKey(ownerUuid);
    }

    /** Resolves one immutable locale/revision fence for a new production retrieval turn. */
    public static RetrievalTurnCoordinator beginTurn(MinecraftServer server, UUID ownerUuid) {
        return beginTurn(server, ownerUuid, null);
    }

    /**
     * Creates an English-only immutable turn for non-player diagnostics. The synthetic UUID is
     * never persisted or used for learned aliases; it exists only to satisfy cache provenance.
     */
    public static RetrievalTurnCoordinator beginGlobalDiagnosticTurn() {
        return RetrievalTurnCoordinator.begin(
                GLOBAL_DIAGNOSTIC_OWNER,
                SupportedCommandLocales.EN_US,
                SupportedCommandLocales.EN_US,
                Player2ServerConfigHolder.get().isLocalizedCommandAliasesEnabled(),
                ProductionRetrievalRegistry.localeCatalog(),
                0L);
    }

    public static RetrievalTurnCoordinator beginTurn(
            MinecraftServer server, UUID ownerUuid, RetrievalPromptCache promptCache) {
        if (server == null || ownerUuid == null) return null;
        LearnedAliasStoreV2.ReadResult learned = LearnedAliasStoreV2.load(
                Player2NpcPersistencePaths.ownerDirectory(server, ownerUuid), ownerUuid);
        long revision = learned.available() ? learned.data().learnedRevision() : 0L;
        return RetrievalTurnCoordinator.begin(
                ownerUuid,
                Player2NpcOwnerSettingsReader.commandLanguage(server, ownerUuid),
                CommandLocaleHintStore.get(ownerUuid),
                Player2ServerConfigHolder.get().isLocalizedCommandAliasesEnabled(),
                ProductionRetrievalRegistry.localeCatalog(),
                revision,
                promptCache);
    }

    /** Composes the retained heavy English owner index with immutable curated/learned lanes. */
    public static ToolRetrievalService getServiceForOwner(
            MinecraftServer server, UUID ownerUuid, RetrievalTurnSnapshot snapshot) {
        return getServiceForOwner(server, ownerUuid, snapshot, null);
    }

    /** Composes a service bound to the coordinator that owns this turn's immutable snapshot. */
    public static ToolRetrievalService getServiceForOwner(
            MinecraftServer server, UUID ownerUuid, RetrievalTurnCoordinator turn) {
        if (turn == null) return null;
        return getServiceForOwner(server, ownerUuid, turn.snapshot(), turn);
    }

    private static ToolRetrievalService getServiceForOwner(
            MinecraftServer server, UUID ownerUuid, RetrievalTurnSnapshot snapshot,
            RetrievalTurnCoordinator turn) {
        ToolRetriever canonical = getForOwner(server, ownerUuid);
        if (canonical == null || snapshot == null) return null;
        LearnedAliasIndex learned = null;
        if (server != null && snapshot.learningAllowed() && ownerUuid != null
                && snapshot.ownerUuid().equals(ownerUuid)) {
            LearnedAliasStoreV2.ReadResult loaded = LearnedAliasStoreV2.load(
                    Player2NpcPersistencePaths.ownerDirectory(server, ownerUuid), ownerUuid);
            if (loaded.available() && loaded.data().learnedRevision() == snapshot.learnedRevision()) {
                try {
                    learned = learnedAliasCache.getOrBuild(ownerUuid, snapshot.activeRetrievalLocale(),
                            snapshot.learnedRevision(),
                            () -> loaded.data().toIndex(snapshot.activeRetrievalLocale()));
                } catch (RuntimeException learnedFailure) {
                    // Learned data is lower-authority recall only. A corrupt or oversized owner partition
                    // must not take down the curated/canonical retrieval service or change the frozen locale.
                    LOGGER.warn("RAG: learned locale index unavailable code=PERSISTED_LOCALE_INVALID owner={}",
                            ownerUuid);
                }
            }
        }
        return turn == null
                ? ProductionRetrievalRegistry.compose(canonical, snapshot, learned)
                : ProductionRetrievalRegistry.compose(canonical, turn, learned);
    }

    public static ToolRetrievalService getGlobalService(RetrievalTurnSnapshot snapshot) {
        return globalInstance == null || snapshot == null
                ? null : ProductionRetrievalRegistry.compose(globalInstance, snapshot, null);
    }

    public static ToolRetrievalService getGlobalService(RetrievalTurnCoordinator turn) {
        return globalInstance == null || turn == null
                ? null : ProductionRetrievalRegistry.compose(globalInstance, turn, null);
    }

    /**
     * @deprecated Use {@link #getGlobal()} or {@link #getForOwner(MinecraftServer, UUID)}.
     *             Retained for call-sites that have not yet been migrated.
     */
    @Deprecated
    public static ToolRetriever get() {
        return globalInstance;
    }

    // -------------------------------------------------------------------------
    // Reload / invalidation
    // -------------------------------------------------------------------------

    /**
     * Rebuilds the global retriever from disk overlays and atomically replaces
     * {@link #globalInstance}. Bypasses the {@link #initialize()} early-return guard.
     *
     * <p>Callers that already hold a reference to the old instance are unaffected;
     * subsequent callers receive the new instance.
     */
    public static synchronized void reloadGlobal() {
        LOGGER.info("RAG: reloading global retriever.");
        globalInstance = buildGlobal();
        learnedAliasCache.clear();
    }

    /**
     * Evicts all per-owner cached retrievers. Each owner's next access rebuilds lazily.
     *
     * <p>Called as part of {@link #reloadAll(MinecraftServer)} because any overlay edit
     * (global or per-owner) can affect any owner's merged view.
     */
    public static void invalidateOwnerCache() {
        ownerCacheGeneration.incrementAndGet();
        int count = perOwnerCache.size();
        perOwnerCache.clear();
        learnedAliasCache.clear();
        LOGGER.info("RAG: evicted {} per-owner retriever(s) from cache.", count);
    }

    /**
     * Evicts a single owner from the cache. Useful when the B5 learning loop writes
     * a new overlay for a specific owner so only that owner pays the rebuild cost.
     *
     * @param ownerUuid the owner whose cache entry to evict
     */
    public static void invalidateOwner(UUID ownerUuid) {
        if (ownerUuid != null) {
            ownerCacheGeneration.incrementAndGet();
            boolean removed = perOwnerCache.remove(ownerUuid) != null;
            learnedAliasCache.invalidateOwner(ownerUuid);
            if (removed) LOGGER.debug("RAG: evicted per-owner retriever for {}.", ownerUuid);
        }
    }

    /**
     * Full reload: rebuilds the global retriever and evicts all per-owner caches.
     * Equivalent to {@link #reloadGlobal()} + {@link #invalidateOwnerCache()}.
     *
     * <p>Used by {@code /playerengine rag reload}. After this call, all subsequent
     * retrieval calls will use the freshly-loaded overlay data.
     *
     * @param server the running server (passed through to per-owner lazy builds)
     */
    public static void reloadAll(MinecraftServer server) {
        reloadGlobal();
        invalidateOwnerCache();
        LOGGER.info("RAG: full reload complete. Global token: {}...",
                globalInstance != null ? tokenShort() : "null");
    }

    // -------------------------------------------------------------------------
    // Internal build helpers
    // -------------------------------------------------------------------------

    private static ToolRetriever buildGlobal() {
        try {
            List<ToolOverlay> overlays = new ArrayList<>();
            ToolOverlayLoader.loadGlobal().ifPresent(overlays::add);

            Collection<ToolDocument> merged = ToolOverlayMerger.merge(
                    SeedToolMetadata.retrievable(), overlays);
            ToolMetadataRegistry registry = ToolMetadataRegistry.create(merged);
            Path indexDir = PlayerEnginePaths.ragIndexRoot();
            ToolRetriever retriever = ToolRetriever.loadOrRebuild(registry, indexDir);
            LOGGER.info("RAG: global retriever ready ({} documents, token {}...).",
                    retriever.documentCount(), registry.getVersionToken().substring(0, 8));
            return retriever;
        } catch (Exception e) {
            LOGGER.error("RAG: global build failed — retrieval unavailable: {}", e.getMessage(), e);
            return null;
        }
    }

    private static ToolRetriever buildForOwner(MinecraftServer server, UUID ownerUuid) {
        List<ToolOverlay> overlays = new ArrayList<>();
        ToolOverlayLoader.loadGlobal().ifPresent(overlays::add);
        ToolOverlayLoader.loadPerOwner(server, ownerUuid).ifPresent(overlays::add);

        Collection<ToolDocument> merged = ToolOverlayMerger.merge(
                SeedToolMetadata.retrievable(), overlays);
        ToolMetadataRegistry registry = ToolMetadataRegistry.create(merged);
        ToolRetriever retriever = ToolRetriever.buildInMemory(registry);
        LOGGER.debug("RAG: per-owner retriever built for {} ({} documents).",
                ownerUuid, retriever.documentCount());
        return retriever;
    }

    private static String tokenShort() {
        ToolRetriever g = globalInstance;
        if (g == null) return "null";
        // globalInstance does not expose its registry directly; we just show document count
        return g.documentCount() + "docs";
    }
}
