package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.player2.playerengine.telemetry.record.records.AiCallRecord;
import com.player2.playerengine.telemetry.record.records.CommandNotUnderstoodRecord;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;
import com.player2.playerengine.telemetry.record.records.TranslationProbeRecord;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;

/** Bounded in-memory rollup for the tel-summary/1 aggregate sections. */
public final class SessionAggregator {
    private static final int TOP_LIMIT = 10;
    private final UUID sessionId;
    private final List<CandidateEvent> events = new ArrayList<>();
    private final Map<String, AiStats> byClass = new LinkedHashMap<>();
    private final Map<String, AiStats> byModel = new LinkedHashMap<>();
    private final Map<String, LocaleStats> byLocale = new LinkedHashMap<>();
    private final Map<String, Long> commandFamilies = new HashMap<>();
    private final Map<String, Long> taskTypes = new HashMap<>();
    private final Map<String, Long> featureCounts = new HashMap<>();
    private final Map<String, Long> stopReasons = new HashMap<>();
    private final Map<String, Integer> eventCounts = new HashMap<>();
    private long aiCalls;
    private long aiOk;
    private long aiFailed;
    private long aiTimeout;
    private long embeddingCalls;
    private long embeddingOk;
    private long embeddingLatencyTotal;
    private final List<Long> embeddingLatencies = new ArrayList<>();
    private long embeddingTokens;
    private long usageMissing;
    private long joulesFirst = -1;
    private long joulesLast = -1;
    private long joulesSnapshotN;
    private long joulesFirstAtMs = -1L;
    private long joulesLastAtMs = -1L;
    private long featureCommands;
    private long notUnderstood;
    private long tasksStarted;
    private long tasksSucceeded;
    private long tasksFailed;
    private long tasksCancelled;
    private long missingTranslations;
    private final List<String> missingKeys = new ArrayList<>();
    private String gameLanguage;
    private String probeLocale;
    private boolean retrievalProjected;
    private String retrievalLocale;
    private String localeResolution;
    private boolean consentTranslationReviewed;

    public SessionAggregator(UUID sessionId) {
        if (sessionId == null) throw new IllegalArgumentException("sessionId is required");
        this.sessionId = sessionId;
    }

    public synchronized void add(TelemetryRecord record) {
        if (record == null) return;
        if (record instanceof AiCallRecord ai) addAi(ai);
        else if (record instanceof CommandNotUnderstoodRecord command) {
            notUnderstood++;
            addEvent(command.candidateEvent());
        } else if (record instanceof TaskOutcomeRecord task) {
            addTask(task);
            addEvent(task.candidateEvent());
        } else if (record instanceof SummaryContributionRecord contribution) {
            addContribution(contribution);
        } else if (record instanceof TranslationProbeRecord translations) {
            if (probeLocale != null && !probeLocale.equals(translations.locale())) {
                // the game language changed: L3 describes the language now selected, not a sum over languages
                missingTranslations = 0;
                missingKeys.clear();
            }
            probeLocale = translations.locale();
            gameLanguage = translations.locale();
            missingTranslations += translations.missingCount();
            for (String key : translations.keys()) if (missingKeys.size() < 50 && !missingKeys.contains(key)) missingKeys.add(key);
            addEvent(translations.candidateEvent());
        }
    }

    public synchronized JsonObject summarySection() {
        JsonObject root = new JsonObject();
        root.add("ai", aiSection());
        JsonObject language = languageSection();
        if (language != null) root.add("language", language);
        root.add("features", featuresSection());
        return root;
    }

    public synchronized List<CandidateEvent> candidateEvents() {
        return List.copyOf(events);
    }

    private void addAi(AiCallRecord call) {
        aiCalls++;
        boolean ok = "ok".equals(call.outcome());
        if (ok) aiOk++; else aiFailed++;
        if ("timeout".equals(call.outcome())) aiTimeout++;
        if ("embedding".equals(call.callKind())) {
            embeddingCalls++;
            if (ok) embeddingOk++;
            embeddingLatencyTotal += call.latencyMs();
            if (embeddingLatencies.size() < 1_500) embeddingLatencies.add(call.latencyMs());
            if (call.totalTokens() != null) embeddingTokens += call.totalTokens();
        } else if (call.taskClass() != null) {
            byClass.computeIfAbsent(call.taskClass(), ignored -> new AiStats()).add(ok, call.latencyMs());
        }
        if (call.model() != null) {
            AiStats stats = byModel.get(call.model());
            if (stats == null && byModel.size() < TOP_LIMIT) {
                stats = new AiStats();
                byModel.put(call.model(), stats);
            }
            if (stats != null) {
                stats.add(ok, call.latencyMs());
                if (call.promptTokens() != null) stats.promptTokens += call.promptTokens();
                if (call.completionTokens() != null) stats.completionTokens += call.completionTokens();
            }
        }
        if (!call.usageAvailable()) usageMissing++;
        addEvent(call.candidateEvent());
    }

    private void addTask(TaskOutcomeRecord task) {
        if ("finished".equals(task.outcome())) tasksSucceeded++;
        else if ("cancelled".equals(task.outcome())) tasksCancelled++;
        else tasksFailed++;
        if (task.stopReason() != null) incrementBounded(stopReasons, task.stopReason());
    }

    private void addContribution(SummaryContributionRecord contribution) {
        switch (contribution.kind()) {
            case COMMAND_FAMILY -> {
                featureCommands++;
                incrementBounded(commandFamilies, contribution.name());
            }
            case TASK_START -> {
                tasksStarted++;
                incrementBounded(taskTypes, contribution.name());
                String taskName = contribution.name() == null ? "" : contribution.name().toLowerCase(java.util.Locale.ROOT);
                if (taskName.contains("build")) incrementBounded(featureCounts, "building");
                else if (taskName.contains("farm")) incrementBounded(featureCounts, "farming");
                else if (taskName.contains("craft")) incrementBounded(featureCounts, "crafting");
            }
            case RETRIEVAL -> {
                addLocale(contribution.locale(), contribution.reason(), contribution.confidenceBand());
                retrievalLocale = contribution.locale();
                if (contribution.resolution() != null) localeResolution = contribution.resolution();
                retrievalProjected = false;
            }
            case LANGUAGE_FALLBACK -> {
                retrievalLocale = contribution.locale();
                localeResolution = contribution.resolution();
                retrievalProjected = false;
            }
            case LANGUAGE_STATE -> {
                gameLanguage = contribution.gameLanguage();
                consentTranslationReviewed = contribution.consentTranslationReviewed();
                if (contribution.fromHost() && contribution.resolution() != null) {
                    // resolved from the host's own preference at open or change (R8): as authoritative as a retrieval
                    retrievalLocale = contribution.locale();
                    localeResolution = contribution.resolution();
                    retrievalProjected = false;
                } else if (retrievalLocale == null || retrievalProjected) {
                    // no host preference is available here (a remote server): the retrieval facts are "unavailable"
                    // (ZAR-669 S4) until a retrieval or the host's own preference reports them
                    retrievalLocale = contribution.locale();
                    localeResolution = contribution.resolution();
                    retrievalProjected = true;
                }
            }
            case JOULES_SNAPSHOT -> {
                if (joulesFirst < 0) {
                    joulesFirst = contribution.joulesBalance();
                    joulesFirstAtMs = contribution.snapshotAtMs();
                }
                joulesLast = contribution.joulesBalance();
                joulesLastAtMs = contribution.snapshotAtMs();
                joulesSnapshotN++;
            }
        }
    }

    private void addLocale(String locale, String result, int band) {
        // Unknown retrieval facts cannot be attributed to an English (or any other language) bucket.
        if (locale == null || SummaryContributionRecord.UNAVAILABLE.equals(locale)) return;
        LocaleStats stats = byLocale.computeIfAbsent(locale, ignored -> new LocaleStats());
        if ("matched".equals(result)) stats.understood++;
        else if ("low_confidence".equals(result)) stats.lowConfidence++;
        else if ("no_match".equals(result)) stats.noMatch++;
        else if ("clarification_abandoned".equals(result)) stats.clarifications++;
        else if ("pack_fault".equals(result)) stats.packFaults++;
        if (band >= 0 && band <= 4) stats.bands[band]++;
    }

    private void incrementBounded(Map<String, Long> counts, String name) {
        if (name == null) return;
        if (!counts.containsKey(name) && counts.size() >= TOP_LIMIT) return;
        counts.merge(name, 1L, Long::sum);
    }

    private void addEvent(CandidateEvent event) {
        if (event == null || events.size() >= 24) return;
        int cap = switch (event.event()) {
            case "ai_call_failed", "task_failed" -> 5;
            case "command_not_understood" -> 3;
            case "translation_missing" -> 1;
            default -> 0;
        };
        int seen = eventCounts.getOrDefault(event.event(), 0);
        if (seen < cap) {
            events.add(event);
            eventCounts.put(event.event(), seen + 1);
        }
    }

    private JsonObject aiSection() {
        JsonObject ai = new JsonObject();
        ai.addProperty("calls", aiCalls);
        ai.addProperty("ok", aiOk);
        ai.addProperty("failed", aiFailed);
        ai.addProperty("timeout", aiTimeout);
        JsonObject classes = new JsonObject();
        byClass.forEach((key, stats) -> classes.add(key, stats.classJson()));
        ai.add("by_class", classes);
        JsonArray models = new JsonArray();
        byModel.entrySet().stream().sorted(Map.Entry.<String, AiStats>comparingByValue(Comparator.comparingLong(AiStats::count).reversed()))
                .limit(TOP_LIMIT).forEach(entry -> {
                    JsonObject model = new JsonObject();
                    model.addProperty("model", entry.getKey());
                    model.addProperty("n", entry.getValue().n);
                    model.addProperty("prompt_tokens", entry.getValue().promptTokens);
                    model.addProperty("completion_tokens", entry.getValue().completionTokens);
                    models.add(model);
                });
        ai.add("by_model", models);
        JsonObject embed = new JsonObject();
        embed.addProperty("n", embeddingCalls);
        embed.addProperty("ok", embeddingOk);
        if (embeddingLatencies.isEmpty()) embed.add("p50_ms", null);
        else embed.addProperty("p50_ms", percentile(embeddingLatencies, 0.50));
        embed.addProperty("total_tokens", embeddingTokens);
        ai.add("embed", embed);
        ai.addProperty("usage_missing", usageMissing);
        if (joulesFirst < 0 || joulesLast < 0) ai.add("joules_balance_delta", null);
        else ai.addProperty("joules_balance_delta", joulesLast - joulesFirst);
        ai.addProperty("joules_snapshot_n", joulesSnapshotN);
        JsonArray times = new JsonArray();
        if (joulesFirstAtMs >= 0) times.add(TelemetryRecordSupport.instant(Instant.ofEpochMilli(joulesFirstAtMs)));
        if (joulesLastAtMs >= 0 && joulesLastAtMs != joulesFirstAtMs) {
            times.add(TelemetryRecordSupport.instant(Instant.ofEpochMilli(joulesLastAtMs)));
        }
        ai.add("joules_snapshot_times", times);
        return ai;
    }

    private JsonObject languageSection() {
        if (gameLanguage == null && retrievalLocale == null && byLocale.isEmpty()) return null;
        JsonObject language = new JsonObject();
        // Unknown game language is omitted (F10); independently known retrieval facts survive.
        if (gameLanguage != null) language.addProperty("game_lang", gameLanguage);
        language.addProperty("retrieval_locale", retrievalLocale == null ? SummaryContributionRecord.UNAVAILABLE : retrievalLocale);
        language.addProperty("locale_resolution", localeResolution == null ? SummaryContributionRecord.UNAVAILABLE : localeResolution);
        if (gameLanguage != null) language.addProperty("consent_translation_reviewed", consentTranslationReviewed);
        JsonObject locales = new JsonObject();
        byLocale.forEach((key, stats) -> locales.add(key, stats.toJson()));
        language.add("by_locale", locales);
        if (gameLanguage != null && gameLanguage.equals(probeLocale)) {
            language.addProperty("translation_missing_n", missingTranslations);
            JsonArray keys = new JsonArray();
            missingKeys.forEach(keys::add);
            language.add("translation_missing_keys", keys);
        }
        return language;
    }

    private JsonObject featuresSection() {
        JsonObject features = new JsonObject();
        features.addProperty("commands", featureCommands);
        features.addProperty("not_understood", notUnderstood);
        features.addProperty("tasks_started", tasksStarted);
        features.addProperty("tasks_succeeded", tasksSucceeded);
        features.addProperty("tasks_failed", tasksFailed);
        features.addProperty("tasks_cancelled", tasksCancelled);
        JsonObject reasons = new JsonObject();
        stopReasons.forEach(reasons::addProperty);
        features.add("stop_reasons", reasons);
        features.add("features", topList(featureCounts));
        features.add("command_families", topList(commandFamilies));
        features.add("task_types", topList(taskTypes));
        return features;
    }

    private static JsonArray topList(Map<String, Long> values) {
        JsonArray list = new JsonArray();
        values.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(TOP_LIMIT).forEach(entry -> {
                    JsonObject item = new JsonObject();
                    item.addProperty("name", entry.getKey());
                    item.addProperty("n", entry.getValue());
                    list.add(item);
                });
        return list;
    }

    private static long percentile(List<Long> values, double fraction) {
        if (values.isEmpty()) return 0L;
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int rank = Math.max(1, (int) Math.ceil(fraction * sorted.size()));
        return sorted.get(Math.min(sorted.size() - 1, rank - 1));
    }

    private static final class AiStats {
        private long n;
        private long ok;
        private long latencyTotal;
        private final List<Long> latencies = new ArrayList<>();
        private long promptTokens;
        private long completionTokens;
        void add(boolean success, long latency) {
            n++;
            if (success) ok++;
            latencyTotal += latency;
            if (latencies.size() < 1_500) latencies.add(latency);
        }
        long count() { return n; }
        JsonObject classJson() {
            JsonObject json = new JsonObject();
            json.addProperty("n", n);
            json.addProperty("ok", ok);
            json.addProperty("p50_ms", percentile(latencies, 0.50));
            json.addProperty("p95_ms", percentile(latencies, 0.95));
            return json;
        }
    }

    private static final class LocaleStats {
        private long understood, lowConfidence, noMatch, clarifications, packFaults;
        private final long[] bands = new long[5];
        JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("understood", understood);
            json.addProperty("low_confidence", lowConfidence);
            json.addProperty("no_match", noMatch);
            json.addProperty("clarifications", clarifications);
            json.addProperty("pack_faults", packFaults);
            JsonArray values = new JsonArray();
            for (long band : bands) values.add(band);
            json.add("bands", values);
            return json;
        }
    }
}
