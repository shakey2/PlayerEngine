package com.player2.playerengine.telemetry.record.records;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.TelemetryRecord;

/** Internal, bounded summary contribution consumed by {@code SessionAggregator}. */
public final class SummaryContributionRecord implements TelemetryRecord {
    public enum Kind { COMMAND_FAMILY, TASK_START, RETRIEVAL, LANGUAGE_FALLBACK, LANGUAGE_STATE, JOULES_SNAPSHOT }

    private final TelemetryCategory category;
    private final Kind kind;
    private final String name;
    private final String locale;
    private final String reason;
    private final int confidenceBand;
    private final long joulesBalance;
    private final long snapshotAtMs;
    private final String resolution;
    private final String gameLanguage;
    private final boolean consentTranslationReviewed;

    private SummaryContributionRecord(TelemetryCategory category, Kind kind, String name, String locale,
            String reason, int confidenceBand, long joulesBalance, long snapshotAtMs, String resolution,
            String gameLanguage, boolean consentTranslationReviewed) {
        this.category = category;
        this.kind = kind;
        this.name = name;
        this.locale = locale;
        this.reason = reason;
        this.confidenceBand = confidenceBand;
        this.joulesBalance = joulesBalance;
        this.snapshotAtMs = snapshotAtMs;
        this.resolution = UNAVAILABLE.equals(locale) ? UNAVAILABLE : resolution;
        this.gameLanguage = gameLanguage;
        this.consentTranslationReviewed = gameLanguage != null && consentTranslationReviewed;
    }

    public static SummaryContributionRecord commandFamily(String name) {
        return new SummaryContributionRecord(TelemetryCategory.FEATURE_OUTCOMES, Kind.COMMAND_FAMILY,
                safeSimpleName(name), null, null, -1, 0, 0, null, null, false);
    }
    public static SummaryContributionRecord taskStart(String name) {
        return new SummaryContributionRecord(TelemetryCategory.FEATURE_OUTCOMES, Kind.TASK_START,
                safeSimpleName(name), null, null, -1, 0, 0, null, null, false);
    }
    public static SummaryContributionRecord retrieval(String locale, String result, int band, String resolution) {
        return new SummaryContributionRecord(TelemetryCategory.LANGUAGE, Kind.RETRIEVAL, null, safeLocale(locale),
                result, Math.max(-1, Math.min(4, band)), 0, 0, safeResolution(resolution), null, false);
    }
    public static SummaryContributionRecord languageFallback(String locale) {
        return new SummaryContributionRecord(TelemetryCategory.LANGUAGE, Kind.LANGUAGE_FALLBACK, null,
                safeLocale(locale), "fallback_en", -1, 0, 0, "fallback_en", null, false);
    }
    public static SummaryContributionRecord languageState(String gameLanguage, String retrievalLocale,
            String resolution, boolean consentTranslationReviewed) {
        return new SummaryContributionRecord(TelemetryCategory.LANGUAGE, Kind.LANGUAGE_STATE, null,
                safeLocale(retrievalLocale), null, -1, 0, 0, safeResolution(resolution), safeGameLocale(gameLanguage),
                consentTranslationReviewed);
    }

    /**
     * L1 with the retrieval facts resolved from the host's own preference (ZAR-656 R8): authoritative like a
     * retrieval's, so it replaces earlier retrieval facts (a preference change without a command).
     */
    public static SummaryContributionRecord languageStateFromHost(String gameLanguage, String retrievalLocale,
            String resolution, boolean consentTranslationReviewed) {
        return new SummaryContributionRecord(TelemetryCategory.LANGUAGE, Kind.LANGUAGE_STATE, null,
                safeLocale(retrievalLocale), HOST, -1, 0, 0, safeResolution(resolution), safeGameLocale(gameLanguage),
                consentTranslationReviewed);
    }

    private static final String HOST = "host";

    /** The value of {@code retrieval_locale} and {@code locale_resolution} when they cannot be known here. */
    public static final String UNAVAILABLE = "unavailable";

    /**
     * L1 when the host's retrieval preference cannot be known (ZAR-669 S4): on a remote server the command-language
     * setting stays on that server, so nothing is guessed and both retrieval facts are {@value #UNAVAILABLE}. Like any
     * non-host L1 it gives way to a retrieval or a host L1 that reports later.
     */
    public static SummaryContributionRecord languageStateUnavailable(String gameLanguage,
            boolean consentTranslationReviewed) {
        return new SummaryContributionRecord(TelemetryCategory.LANGUAGE, Kind.LANGUAGE_STATE, null, UNAVAILABLE, null,
                -1, 0, 0, UNAVAILABLE, safeGameLocale(gameLanguage), consentTranslationReviewed);
    }

    /** True for L1 resolved from the host's preference; false for L1 without it (unavailable, or a test's projection). */
    public boolean fromHost() { return kind == Kind.LANGUAGE_STATE && HOST.equals(reason); }
    public static SummaryContributionRecord joulesSnapshot(long balance, long atMs) {
        return new SummaryContributionRecord(TelemetryCategory.AI_USAGE, Kind.JOULES_SNAPSHOT, null, null,
                null, -1, balance, atMs, null, null, false);
    }

    @Override public TelemetryCategory category() { return category; }
    @Override public String member() { return "summary"; }

    /** Only a harmless marker leaves this object; absolute balances remain in process memory. */
    @Override public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("contribution", kind.name().toLowerCase(java.util.Locale.ROOT));
        return json;
    }

    public Kind kind() { return kind; }
    public String name() { return name; }
    public String locale() { return locale; }
    public String reason() { return reason; }
    public int confidenceBand() { return confidenceBand; }
    public long joulesBalance() { return joulesBalance; }
    public long snapshotAtMs() { return snapshotAtMs; }
    public String resolution() { return resolution; }
    public String gameLanguage() { return gameLanguage; }
    public boolean consentTranslationReviewed() { return consentTranslationReviewed; }

    private static String safeSimpleName(String value) {
        String safe = com.player2.playerengine.telemetry.record.TelemetryRecordSupport.safeToken(value, 64);
        return safe != null && safe.matches("[A-Za-z0-9_$.-]{1,64}") ? safe : "unknown";
    }
    private static String safeLocale(String value) {
        return value != null && value.matches("(en_us|fr_fr|es_es|de_de|ru_ru|zh_cn|ar_sa)") ? value : UNAVAILABLE;
    }
    private static String safeGameLocale(String value) {
        return value != null && value.matches("[a-z]{2,3}_[a-z0-9]{2,4}") ? value : null;
    }
    private static String safeResolution(String value) {
        return value != null && value.matches("(follow_minecraft|explicit|fallback_en)") ? value : UNAVAILABLE;
    }
}
