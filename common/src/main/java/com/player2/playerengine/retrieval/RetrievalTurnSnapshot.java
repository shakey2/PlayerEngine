package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.util.UUID;

/**
 * Immutable locale/revision fence for one complete retrieval turn.
 *
 * <p>Every retry, deep check, prompt reuse, completion, and learning decision must receive this
 * same value.  Preference or client-language changes therefore apply only to the next turn.</p>
 */
public record RetrievalTurnSnapshot(
        UUID ownerUuid,
        String resolvedPreferenceLocale,
        String activeRetrievalLocale,
        String packStatusReason,
        boolean learningAllowed,
        String packSha256,
        String canonicalCommandSetHash,
        int normalizationVersion,
        long learnedRevision,
        boolean killSwitchState) {

    public RetrievalTurnSnapshot {
        RetrievalPromptCacheKey key = new RetrievalPromptCacheKey(ownerUuid, resolvedPreferenceLocale,
                activeRetrievalLocale, packStatusReason, learningAllowed, packSha256,
                canonicalCommandSetHash, normalizationVersion, learnedRevision, killSwitchState);
        ownerUuid = key.ownerUuid();
        resolvedPreferenceLocale = key.resolvedPreferenceLocale();
        activeRetrievalLocale = key.activeRetrievalLocale();
        packStatusReason = key.packStatusReason();
        packSha256 = key.packSha256();
        canonicalCommandSetHash = key.canonicalCommandSetHash();
    }

    public static RetrievalTurnSnapshot available(UUID ownerUuid, String resolvedPreferenceLocale,
                                                  String activeRetrievalLocale, String packSha256,
                                                  String canonicalCommandSetHash, long learnedRevision,
                                                  boolean killSwitchState) {
        String resolved = SupportedCommandLocales.requireLocale(resolvedPreferenceLocale);
        String active = SupportedCommandLocales.requireLocale(activeRetrievalLocale);
        if (SupportedCommandLocales.EN_US.equals(active) && !SupportedCommandLocales.EN_US.equals(resolved)) {
            throw new IllegalArgumentException("localized preference requires an explicit fallback reason");
        }
        if (SupportedCommandLocales.EN_US.equals(active)) packSha256 = RetrievalPromptCacheKey.EMPTY_HASH;
        return new RetrievalTurnSnapshot(ownerUuid, resolved, active, RetrievalPromptCacheKey.AVAILABLE,
                !killSwitchState, packSha256, canonicalCommandSetHash,
                SupportedCommandLocales.NORMALIZATION_VERSION, learnedRevision, killSwitchState);
    }

    /** Creates the one-way English fallback fence while preserving the requested locale for status. */
    public static RetrievalTurnSnapshot withEnglishFallback(UUID ownerUuid, String resolvedPreferenceLocale,
                                                            String reason, String canonicalCommandSetHash,
                                                            long learnedRevision, boolean killSwitchState) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("fallback reason required");
        SupportedCommandLocales.requireLocale(resolvedPreferenceLocale);
        return new RetrievalTurnSnapshot(ownerUuid, SupportedCommandLocales.requireLocale(resolvedPreferenceLocale),
                SupportedCommandLocales.EN_US, reason, false, RetrievalPromptCacheKey.EMPTY_HASH,
                canonicalCommandSetHash, SupportedCommandLocales.NORMALIZATION_VERSION, learnedRevision,
                killSwitchState);
    }

    public RetrievalPromptCacheKey cacheKey() {
        return new RetrievalPromptCacheKey(ownerUuid, resolvedPreferenceLocale, activeRetrievalLocale,
                packStatusReason, learningAllowed, packSha256, canonicalCommandSetHash,
                normalizationVersion, learnedRevision, killSwitchState);
    }

    public boolean isEnglishFallback() {
        return SupportedCommandLocales.EN_US.equals(activeRetrievalLocale)
                && !RetrievalPromptCacheKey.AVAILABLE.equals(packStatusReason);
    }

    public boolean isAvailableLocalizedPack() {
        return !isEnglishFallback() && !SupportedCommandLocales.EN_US.equals(activeRetrievalLocale)
                && RetrievalPromptCacheKey.AVAILABLE.equals(packStatusReason);
    }
}
