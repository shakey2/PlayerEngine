package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.ProductionRetrievalRegistry;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalPromptCacheKey;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;

import java.util.UUID;

/** Resolves owner preference, client hint, pack status, and the operator kill switch once per turn. */
public final class CommandLocalePolicy {
    private CommandLocalePolicy() {}

    public static Resolution resolve(UUID ownerUuid, String ownerLanguage, String clientHint,
                                     boolean localizedCommandAliasesEnabled,
                                     ProductionLocaleCatalogLoader.LoadResult loaded,
                                     long learnedRevision) {
        if (ownerUuid == null) throw new IllegalArgumentException("owner required");
        String canonicalHash = CanonicalCommandContracts.canonicalCommandSetHash();
        String preference;
        String status = RetrievalPromptCacheKey.AVAILABLE;
        boolean persistedInvalid = false;
        try {
            preference = CommandLocaleSettingsTokens.requireOwnerLanguage(
                    ownerLanguage == null ? CommandLocaleSettingsTokens.DEFAULT_COMMAND_LANGUAGE : ownerLanguage);
        } catch (RuntimeException invalid) {
            preference = SupportedCommandLocales.EN_US;
            status = RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code();
            persistedInvalid = true;
        }

        String selected;
        boolean follow = SupportedCommandLocales.FOLLOW_MINECRAFT.equals(preference);
        if (follow) {
            if (clientHint == null || clientHint.isBlank()) {
                selected = SupportedCommandLocales.EN_US;
            } else if (SupportedCommandLocales.isSupported(clientHint)) {
                selected = SupportedCommandLocales.requireLocale(clientHint);
            } else {
                selected = SupportedCommandLocales.EN_US;
                status = RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code();
            }
        } else {
            selected = preference;
        }

        boolean killSwitch = !localizedCommandAliasesEnabled;
        if (killSwitch && !SupportedCommandLocales.EN_US.equals(selected)) {
            RetrievalTurnSnapshot snapshot = RetrievalTurnSnapshot.withEnglishFallback(ownerUuid, selected,
                    RetrievalFailureReason.KILL_SWITCH_ENGLISH.code(), canonicalHash, learnedRevision, true);
            return new Resolution(preference, selected, snapshot,
                    RetrievalFailureReason.KILL_SWITCH_ENGLISH.code(), follow, false);
        }
        if (SupportedCommandLocales.EN_US.equals(selected)) {
            String reason = persistedInvalid || !RetrievalPromptCacheKey.AVAILABLE.equals(status)
                    ? status : RetrievalPromptCacheKey.AVAILABLE;
            RetrievalTurnSnapshot snapshot = RetrievalPromptCacheKey.AVAILABLE.equals(reason)
                    ? RetrievalTurnSnapshot.available(ownerUuid,
                            SupportedCommandLocales.EN_US, SupportedCommandLocales.EN_US,
                            RetrievalPromptCacheKey.EMPTY_HASH, canonicalHash, learnedRevision, killSwitch)
                    : RetrievalTurnSnapshot.withEnglishFallback(ownerUuid,
                            SupportedCommandLocales.EN_US, reason, canonicalHash, learnedRevision, killSwitch);
            return new Resolution(preference, selected, snapshot, reason, follow,
                    snapshot.learningAllowed());
        }

        ProductionLocaleCatalogLoader.Status pack = loaded == null ? null : loaded.status(selected);
        if (pack == null || !pack.available()) {
            String reason = pack == null ? RetrievalFailureReason.PACK_UNAVAILABLE.code() : pack.reason();
            if (!RetrievalFailureReason.isCode(reason)) reason = RetrievalFailureReason.PACK_UNAVAILABLE.code();
            RetrievalTurnSnapshot snapshot = RetrievalTurnSnapshot.withEnglishFallback(ownerUuid, selected,
                    reason, canonicalHash, learnedRevision, killSwitch);
            return new Resolution(preference, selected, snapshot, reason, follow, false);
        }
        RetrievalTurnSnapshot snapshot = RetrievalTurnSnapshot.available(ownerUuid, selected, selected,
                pack.packSha256(), canonicalHash, learnedRevision, killSwitch);
        return new Resolution(preference, selected, snapshot, RetrievalPromptCacheKey.AVAILABLE,
                follow, true);
    }

    /** Convenience resolver over the startup-published immutable production catalogue. */
    public static Resolution resolve(UUID ownerUuid, String ownerLanguage, String clientHint,
                                     boolean localizedCommandAliasesEnabled, long learnedRevision) {
        return resolve(ownerUuid, ownerLanguage, clientHint, localizedCommandAliasesEnabled,
                ProductionRetrievalRegistry.localeCatalog(), learnedRevision);
    }

    public record Resolution(String preference, String selectedLocale, RetrievalTurnSnapshot snapshot,
                             String reason, boolean followsMinecraft, boolean learningAllowed) {
        public Resolution {
            if (preference == null || selectedLocale == null || snapshot == null || reason == null) {
                throw new IllegalArgumentException("locale resolution fields required");
            }
        }

        public boolean isFallback() { return snapshot.isEnglishFallback(); }
        public String activeLocale() { return snapshot.activeRetrievalLocale(); }
    }
}
