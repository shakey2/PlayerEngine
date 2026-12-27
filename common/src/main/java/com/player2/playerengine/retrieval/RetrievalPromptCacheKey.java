package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;

import java.util.UUID;

/** Complete provenance key for cached retrieval hits and rendered valid-command blocks. */
public record RetrievalPromptCacheKey(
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

    public static final String AVAILABLE = "AVAILABLE";
    public static final String EMPTY_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    public RetrievalPromptCacheKey {
        if (ownerUuid == null || resolvedPreferenceLocale == null || activeRetrievalLocale == null
                || packStatusReason == null || !packStatusReason.matches("[A-Z][A-Z0-9_]{2,63}")
                || packSha256 == null || !packSha256.matches("[0-9a-f]{64}")
                || canonicalCommandSetHash == null || !canonicalCommandSetHash.matches("[0-9a-f]{64}")
                || normalizationVersion < 1 || learnedRevision < 0) {
            throw new IllegalArgumentException("invalid retrieval prompt cache provenance");
        }
        resolvedPreferenceLocale = SupportedCommandLocales.requireLocale(resolvedPreferenceLocale);
        activeRetrievalLocale = SupportedCommandLocales.requireLocale(activeRetrievalLocale);
        if (!AVAILABLE.equals(packStatusReason) && !RetrievalFailureReason.isCode(packStatusReason)) {
            throw new IllegalArgumentException("unknown retrieval status reason");
        }
        if (!SupportedCommandLocales.isNonEnglish(activeRetrievalLocale) && !EMPTY_HASH.equals(packSha256)) {
            throw new IllegalArgumentException("English retrieval must use the canonical empty pack hash");
        }
        if (killSwitchState && SupportedCommandLocales.isNonEnglish(activeRetrievalLocale)) {
            throw new IllegalArgumentException("the locale kill switch requires canonical English retrieval");
        }
        if (SupportedCommandLocales.EN_US.equals(activeRetrievalLocale)
                && SupportedCommandLocales.EN_US.equals(resolvedPreferenceLocale)) {
            boolean boundedBoundaryFallback = RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code()
                    .equals(packStatusReason)
                    || RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code().equals(packStatusReason);
            if (!AVAILABLE.equals(packStatusReason) && !boundedBoundaryFallback) {
                throw new IllegalArgumentException("canonical English retrieval cannot carry a pack failure");
            }
        } else if (SupportedCommandLocales.EN_US.equals(activeRetrievalLocale)
                && AVAILABLE.equals(packStatusReason)) {
            throw new IllegalArgumentException("English fallback must retain its bounded reason");
        }
        if (SupportedCommandLocales.isNonEnglish(activeRetrievalLocale)
                && !AVAILABLE.equals(packStatusReason)) {
            throw new IllegalArgumentException("localized retrieval failures must use the English fallback");
        }
        if (SupportedCommandLocales.isNonEnglish(activeRetrievalLocale)
                && AVAILABLE.equals(packStatusReason) && EMPTY_HASH.equals(packSha256)) {
            throw new IllegalArgumentException("available localized retrieval requires a pack hash");
        }
        if (!activeRetrievalLocale.equals(resolvedPreferenceLocale)
                && (!SupportedCommandLocales.EN_US.equals(activeRetrievalLocale) || learningAllowed)) {
            throw new IllegalArgumentException("fallback cache provenance is inconsistent");
        }
        if (!AVAILABLE.equals(packStatusReason) && learningAllowed) {
            throw new IllegalArgumentException("fallback cache provenance cannot allow learning");
        }
        if (!learningAllowed && learnedRevision < 0) {
            throw new IllegalArgumentException("learned revision required");
        }
    }

    public boolean matches(RetrievalTurnSnapshot snapshot) {
        return snapshot != null && equals(snapshot.cacheKey());
    }

    /** Stable diagnostic identity; no query, aliases, resource text, or exceptions are included. */
    public String stableIdentity() {
        return ownerUuid + "|" + resolvedPreferenceLocale + "|" + activeRetrievalLocale + "|"
                + packStatusReason + "|" + learningAllowed + "|" + packSha256 + "|"
                + canonicalCommandSetHash + "|" + normalizationVersion + "|" + learnedRevision + "|"
                + killSwitchState;
    }
}
