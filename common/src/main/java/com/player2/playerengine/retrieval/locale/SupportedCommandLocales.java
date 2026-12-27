package com.player2.playerengine.retrieval.locale;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Code-owned command-retrieval locale allowlist.
 *
 * <p>The allowlist is deliberately independent from Minecraft language files and from installed
 * resource packs.  A locale is activated only when it is one of these exact boundary tokens.</p>
 */
public final class SupportedCommandLocales {
    private static final int MAX_CLIENT_HINT_CHARS = 16;
    public static final int SCHEMA_VERSION = 2;
    public static final int NORMALIZATION_VERSION = 1;
    public static final String EN_US = "en_us";
    public static final String FOLLOW_MINECRAFT = "follow_minecraft";

    private static final Set<String> NON_ENGLISH;
    private static final Set<String> ALL;
    private static final Set<String> OWNER_VALUES;

    static {
        LinkedHashSet<String> nonEnglish = new LinkedHashSet<>();
        nonEnglish.add("fr_fr");
        nonEnglish.add("es_es");
        nonEnglish.add("de_de");
        nonEnglish.add("ru_ru");
        nonEnglish.add("zh_cn");
        nonEnglish.add("ar_sa");
        NON_ENGLISH = Collections.unmodifiableSet(nonEnglish);

        LinkedHashSet<String> all = new LinkedHashSet<>();
        all.add(EN_US);
        all.addAll(NON_ENGLISH);
        ALL = Collections.unmodifiableSet(all);

        LinkedHashSet<String> ownerValues = new LinkedHashSet<>();
        ownerValues.add(FOLLOW_MINECRAFT);
        ownerValues.addAll(ALL);
        OWNER_VALUES = Collections.unmodifiableSet(ownerValues);
    }

    private SupportedCommandLocales() {}

    /** Exact non-English pack set; ordering is the manifest ordering contract. */
    public static Set<String> nonEnglish() { return NON_ENGLISH; }

    /** Canonical English plus the six supported reviewed pack locales. */
    public static Set<String> all() { return ALL; }

    /** Persisted owner setting values, including the follow-Minecraft sentinel. */
    public static Set<String> ownerValues() { return OWNER_VALUES; }

    /** Boundary normalization only; no family fallback or language detection is performed. */
    public static String normalizeBoundary(String value) {
        if (value == null) throw new IllegalArgumentException("locale required");
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (!normalized.equals(FOLLOW_MINECRAFT) && !ALL.contains(normalized)) {
            throw new IllegalArgumentException("unsupported command locale");
        }
        return normalized;
    }

    /** Normalizes the raw Minecraft language token before client-side allowlist projection. */
    public static String normalizeClientHintBoundary(String value) {
        if (value == null) throw new IllegalArgumentException("client locale hint required");
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (normalized.length() < 2 || normalized.length() > MAX_CLIENT_HINT_CHARS
                || !normalized.matches("[a-z0-9_]+")) {
            throw new IllegalArgumentException("invalid client locale hint");
        }
        return normalized;
    }

    public static String requireLocale(String value) {
        String normalized = normalizeBoundary(value);
        if (FOLLOW_MINECRAFT.equals(normalized)) throw new IllegalArgumentException("retrieval locale required");
        return normalized;
    }

    public static String requireOwnerValue(String value) {
        return normalizeBoundary(value);
    }

    public static boolean isSupported(String value) {
        if (value == null) return false;
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return ALL.contains(normalized);
    }

    public static boolean isNonEnglish(String value) {
        return value != null && NON_ENGLISH.contains(value.toLowerCase(Locale.ROOT).replace('-', '_'));
    }

    public static boolean isOwnerValue(String value) {
        if (value == null) return false;
        return OWNER_VALUES.contains(value.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
    }
}
