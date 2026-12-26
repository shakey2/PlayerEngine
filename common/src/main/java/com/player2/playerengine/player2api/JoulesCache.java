package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.player2.playerengine.executor.BudgetTracker;
import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.telemetry.record.TelemetryRecorder;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Coarse-polling cache for the Player2 Joules balance (Phase A4).
 *
 * <p>Calls {@code GET /v1/joules} per billing key at most once every
 * {@link Player2ServerRuntimeConfig#getJoulesRefreshIntervalSeconds()} seconds.
 * 402 responses invalidate the entry immediately so the next check gets a fresh read.
 *
 * <p>Refresh is synchronous (called from the LLM thread); {@code /v1/joules} is a fast local call.
 */
public final class JoulesCache {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final String JOULES_ENDPOINT = "/v1/joules";
    private static final CopyOnWriteArrayList<BiConsumer<UUID, JoulesSnapshot>> SNAPSHOT_LISTENERS =
            new CopyOnWriteArrayList<>();
    private static final BiConsumer<UUID, JoulesSnapshot> TELEMETRY_SNAPSHOT_LISTENER = (subjectUuid, snapshot) -> {
        if (subjectUuid != null) TelemetryRecorder.record(subjectUuid, SummaryContributionRecord.joulesSnapshot(
                snapshot.joulesRaw, snapshot.refreshedAtMs));
    };

    static {
        SNAPSHOT_LISTENERS.add(TELEMETRY_SNAPSHOT_LISTENER);
    }

    private JoulesCache() {
    }

    /** Immutable snapshot from one {@code GET /v1/joules} response. */
    public static final class JoulesSnapshot {
        /** Joule balance as returned by {@code GET /v1/joules} — already in display units. */
        public final long joulesRaw;
        public final String patronTier;
        public final String userId;
        public final long refreshedAtMs;
        final AtomicBoolean softMessagedThisSnapshot = new AtomicBoolean(false);
        final AtomicBoolean hardMessagedThisSnapshot = new AtomicBoolean(false);

        JoulesSnapshot(long joulesRaw, String patronTier, String userId) {
            this(joulesRaw, patronTier, userId, System.currentTimeMillis());
        }

        private JoulesSnapshot(long joulesRaw, String patronTier, String userId, long refreshedAtMs) {
            this.joulesRaw = joulesRaw;
            this.patronTier = patronTier != null ? patronTier : "";
            this.userId = userId != null ? userId : "";
            this.refreshedAtMs = refreshedAtMs;
        }

        /**
         * Joules balance as returned by the API.
         * The {@code joules} field from {@code GET /v1/joules} is already in display units —
         * it is NOT a raw×10000 value and must not be divided.
         */
        public long joulesDisplay() {
            return joulesRaw;
        }

        public boolean isPatron() {
            return !patronTier.isBlank();
        }

        boolean isFresh(long maxAgeMs) {
            long ageMs = System.currentTimeMillis() - refreshedAtMs;
            return maxAgeMs >= 0L && ageMs >= 0L && ageMs <= maxAgeMs;
        }
    }

    static boolean isFreshPatronSnapshot(JoulesSnapshot snapshot, BudgetThresholds config) {
        if (snapshot == null || config == null || !snapshot.isPatron()) {
            return false;
        }
        long maxAgeMs = Math.max(1L, config.getJoulesRefreshIntervalSeconds()) * 1_000L;
        return snapshot.isFresh(maxAgeMs);
    }

    /**
     * A conservative, ZERO-HEADROOM, NON-PATRON snapshot (does not touch the live cache).
     *
     * <p>Phase D W9 substitutes this at {@code MemoryGate.preflight} when the owner's Joules cache is
     * empty (a fresh owner with no prior {@code /v1/joules} read) so the downstream
     * {@link #checkJoulesThreshold} sees a real, non-null snapshot rather than the {@code null} it
     * {@linkplain #checkJoulesThreshold fails OPEN on}. It reports {@code 0} display joules (so any
     * positive hard/soft threshold is tripped → fail CLOSED, never fail open) and {@code patronTier}
     * {@code ""} (so {@link JoulesSnapshot#isPatron()} is {@code false}). It exists ONLY to keep the
     * Joules check from failing open; it never GRANTS headroom (the memory window cap is the real
     * spend lever — see plan §B.4/N7).
     */
    public static JoulesSnapshot emptyNonPatron() {
        return new JoulesSnapshot(0L, "", "");
    }

    private static final ConcurrentHashMap<String, JoulesSnapshot> CACHE = new ConcurrentHashMap<>();

    /** Return the cached snapshot for the billing key, if present. */
    public static Optional<JoulesSnapshot> get(String billingKey) {
        if (billingKey == null) return Optional.empty();
        return Optional.ofNullable(CACHE.get(billingKey));
    }

    /**
     * Public wrapper of {@link #isFreshPatronSnapshot}: true only for a fresh patron snapshot. Callers pass the
     * snapshot {@link #maybeRefresh} returned for the captured billing, never a second lookup by key.
     */
    public static boolean isConfirmedPatron(@Nullable JoulesSnapshot snap, BudgetThresholds thresholds) {
        return isFreshPatronSnapshot(snap, thresholds);
    }

    /**
     * Refresh the Joules balance for the captured billing synchronously by calling {@code GET /v1/joules}
     * through {@code service.dispatch(billing, ...)} (the same account), and cache it under
     * {@code billing.billingKey()}. Never reads live billing. On failure returns the stale entry for the same
     * key, or {@code null}.
     */
    public static @Nullable JoulesSnapshot refresh(Player2APIService service,
            Player2PayerResolution.ApiBillingContext billing) {
        String billingKey = billing != null ? billing.billingKey() : null;
        if (service == null || billingKey == null) {
            return billingKey == null ? null : CACHE.get(billingKey);
        }
        try {
            Map<String, JsonElement> response = service.dispatch(billing, "GET", JOULES_ENDPOINT, null, null);

            long joulesRaw = response.containsKey("joules") ? response.get("joules").getAsLong() : 0L;
            JsonElement patronTierElement = response.get("patron_tier");
            String patronTier = patronTierElement != null && patronTierElement.isJsonPrimitive()
                    && patronTierElement.getAsJsonPrimitive().isString()
                    ? patronTierElement.getAsString() : "";
            JsonElement userIdElement = response.get("user_id");
            String userId = userIdElement != null && userIdElement.isJsonPrimitive()
                    && userIdElement.getAsJsonPrimitive().isString()
                    ? userIdElement.getAsString() : "";

            JoulesSnapshot snap = new JoulesSnapshot(joulesRaw, patronTier, userId);
            CACHE.put(billingKey, snap);
            // Without the balance and the tier: a log can go out with usage data, which promises to leave them out.
            LOGGER.debug("JoulesCache: refreshed billingKey={}", billingKey);
            return snap;
        } catch (Exception e) {
            LOGGER.warn("JoulesCache: failed to refresh for billingKey={}: {}", billingKey, e.getMessage());
            // Return stale if present; otherwise treat as no data (fail open)
            JoulesSnapshot stale = CACHE.get(billingKey);
            return stale;
        }
    }

    /**
     * Refresh the cache for the captured billing if the current snapshot is missing or stale (older than
     * {@link BudgetThresholds#getJoulesRefreshIntervalSeconds()}), and return the snapshot this request must
     * use (fresh, cached, or {@code null}). Key = {@code billing.billingKey()}. A {@code null} service only
     * peeks (no {@code /v1/joules} call). Never reads live billing.
     */
    public static @Nullable JoulesSnapshot maybeRefresh(@Nullable Player2APIService service,
            Player2PayerResolution.ApiBillingContext billing, BudgetThresholds thresholds) {
        String billingKey = billing != null ? billing.billingKey() : null;
        if (billingKey == null) return null;
        JoulesSnapshot existing = CACHE.get(billingKey);
        if (service == null) return existing;
        long refreshIntervalMs = (long) thresholds.getJoulesRefreshIntervalSeconds() * 1_000L;
        if (existing == null || System.currentTimeMillis() > existing.refreshedAtMs + refreshIntervalMs) {
            JoulesSnapshot refreshed = refresh(service, billing);
            if (refreshed != null && refreshed != existing) {
                try {
                    notifySnapshotListeners(billing.payerUuid(), refreshed);
                } catch (Throwable ignored) {
                    // Snapshot observation is best-effort and cannot change this refresh result.
                }
            }
            return refreshed;
        }
        return existing;
    }

    /** Register an in-process observer of newly fetched snapshots; this never triggers a fetch. */
    public static void addSnapshotListener(BiConsumer<UUID, JoulesSnapshot> listener) {
        if (listener != null && SNAPSHOT_LISTENERS.size() < 8) SNAPSHOT_LISTENERS.addIfAbsent(listener);
    }

    private static void notifySnapshotListeners(@Nullable UUID subjectUuid, JoulesSnapshot snapshot) {
        for (BiConsumer<UUID, JoulesSnapshot> listener : SNAPSHOT_LISTENERS) {
            try {
                listener.accept(subjectUuid, snapshot);
            } catch (Throwable ignored) {
                // A listener cannot affect the cached value or request result.
            }
        }
    }

    /**
     * Invalidate the cached entry for this billing key (e.g., after a 402 response).
     * The next call to {@link #maybeRefresh} or {@link #refresh} will fetch fresh data.
     */
    public static void invalidate(String billingKey) {
        if (billingKey == null) return;
        CACHE.remove(billingKey);
        LOGGER.debug("JoulesCache: invalidated billingKey={}", billingKey);
    }

    /** Invalidate all cached entries (operator /budget reset). */
    public static void invalidateAll() {
        int count = CACHE.size();
        CACHE.clear();
        LOGGER.info("JoulesCache: invalidated all entries, count={}", count);
    }

    /**
     * Check whether the Joules snapshot triggers a soft or hard threshold.
     * Returns OK if thresholds are disabled (0) or if snapshot is null (fail open).
     */
    public static BudgetTracker.BudgetCheckResult checkJoulesThreshold(JoulesSnapshot snap,
            BudgetThresholds config) {
        int hard = config.getHardJoulesThreshold();
        int soft = config.getSoftJoulesThreshold();
        if (snap == null || (hard == 0 && soft == 0)) {
            return BudgetTracker.BudgetCheckResult.OK;
        }
        if (hard > 0 && snap.joulesDisplay() < hard) {
            return BudgetTracker.BudgetCheckResult.HARD_LIMIT;
        }
        if (soft > 0 && snap.joulesDisplay() < soft) {
            return BudgetTracker.BudgetCheckResult.SOFT_LIMIT;
        }
        return BudgetTracker.BudgetCheckResult.OK;
    }

    /**
     * Returns true (and marks the flag) the first time a soft-limit message should be sent for
     * the current snapshot. Subsequent calls before the next refresh return false.
     */
    public static boolean shouldSendSoftMessage(String billingKey) {
        JoulesSnapshot snap = CACHE.get(billingKey);
        if (snap == null) return false;
        return snap.softMessagedThisSnapshot.compareAndSet(false, true);
    }

    /**
     * Returns true (and marks the flag) the first time a hard-limit message should be sent for
     * the current snapshot.
     */
    public static boolean shouldSendHardMessage(String billingKey) {
        JoulesSnapshot snap = CACHE.get(billingKey);
        if (snap == null) return false;
        return snap.hardMessagedThisSnapshot.compareAndSet(false, true);
    }

    /** Return all cached snapshots for status display. */
    public static ConcurrentHashMap<String, JoulesSnapshot> statusSnapshot() {
        return CACHE;
    }
}
