package com.player2.playerengine.telemetry.record.records;

import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.CandidateEvent;
import com.player2.playerengine.telemetry.record.TelemetryRecord;
import com.player2.playerengine.telemetry.record.TelemetryRecordSupport;

import java.time.Instant;

/** Text-free F1 row and its allowlisted event candidate. */
public final class CommandNotUnderstoodRecord implements TelemetryRecord {
    private final String t;
    private final long seq;
    private final String locale;
    private final String reason;
    private final Integer confidenceBand;
    private final String commandFamily;

    public CommandNotUnderstoodRecord(Instant at, long seq, String locale, String reason,
            Integer confidenceBand, String commandFamily) {
        this.t = TelemetryRecordSupport.instant(at);
        this.seq = Math.max(0, seq);
        this.locale = validLocale(locale) ? locale : SummaryContributionRecord.UNAVAILABLE;
        this.reason = oneOf(reason, "no_match", "low_confidence", "clarification_abandoned", "pack_fault");
        this.confidenceBand = confidenceBand == null ? null : Math.max(0, Math.min(4, confidenceBand));
        String family = TelemetryRecordSupport.safeToken(commandFamily, 64);
        this.commandFamily = family != null && family.matches("[a-z0-9_]{1,64}") ? family : null;
    }

    @Override public TelemetryCategory category() { return TelemetryCategory.FEATURE_OUTCOMES; }
    @Override public String member() { return "failures"; }

    @Override public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("type", "command_not_understood");
        json.addProperty("t", t);
        json.addProperty("seq", seq);
        json.addProperty("retrieval_locale", locale);
        json.addProperty("reason", reason);
        if (confidenceBand == null) json.add("confidence_band", null); else json.addProperty("confidence_band", confidenceBand);
        TelemetryRecordSupport.addNullable(json, "command_family", commandFamily);
        return json;
    }

    public CandidateEvent candidateEvent() {
        JsonObject properties = new JsonObject();
        properties.addProperty("retrieval_locale", locale);
        properties.addProperty("reason", reason);
        if (confidenceBand == null) properties.add("confidence_band", null); else properties.addProperty("confidence_band", confidenceBand);
        TelemetryRecordSupport.addNullable(properties, "command_family", commandFamily);
        properties.addProperty("seq", seq);
        return new CandidateEvent("command_not_understood", Instant.parse(t), 80, properties);
    }

    public String locale() { return locale; }
    public String reason() { return reason; }
    public Integer confidenceBand() { return confidenceBand; }
    public String commandFamily() { return commandFamily; }

    private static boolean validLocale(String value) {
        return "en_us".equals(value) || "fr_fr".equals(value) || "es_es".equals(value)
                || "de_de".equals(value) || "ru_ru".equals(value) || "zh_cn".equals(value) || "ar_sa".equals(value);
    }
    private static String oneOf(String value, String... accepted) {
        for (String item : accepted) if (item.equals(value)) return item;
        return accepted[0];
    }
}
