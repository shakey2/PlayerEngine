package com.player2.playerengine.retrieval;

/**
 * Closed, bounded status codes for locale/retrieval degradation and cache invalidation.
 * Values are wire/config identities; do not interpolate raw input beside them.
 */
public enum RetrievalFailureReason {
    GLOBAL_MANIFEST_INVALID,
    GLOBAL_COMMAND_SET_MISMATCH,
    PACK_HASH_INVALID,
    PACK_SCHEMA_INVALID,
    PACK_STALE_INTENT,
    PACK_COLLISION,
    PACK_UNAVAILABLE,
    PERSISTED_LOCALE_INVALID,
    CLIENT_LOCALE_UNSUPPORTED,
    LEARNED_LEGACY_QUARANTINED,
    LEARNING_SUPPRESSED_FALLBACK,
    CACHE_PROVENANCE_MISMATCH,
    KILL_SWITCH_ENGLISH;

    public String code() { return name(); }

    public static boolean isCode(String value) {
        if (value == null) return false;
        for (RetrievalFailureReason reason : values()) if (reason.name().equals(value)) return true;
        return false;
    }
}
