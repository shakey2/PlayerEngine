package com.player2.playerengine.telemetry.record;

import com.google.gson.JsonObject;
import com.player2.playerengine.player2api.AiTaskClass;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.telemetry.TelemetryCoreSelfTestSupport;
import com.player2.playerengine.telemetry.consent.TelemetryCategory;
import com.player2.playerengine.telemetry.record.records.AiCallRecord;
import com.player2.playerengine.telemetry.record.records.CommandNotUnderstoodRecord;
import com.player2.playerengine.telemetry.record.records.SummaryContributionRecord;
import com.player2.playerengine.telemetry.record.records.TaskOutcomeRecord;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Focused offline contract checks for P1 collection records and gates. */
public final class TelemetryRecordSelfTest {
    private static final UUID HOST = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final Instant NOW = Instant.parse("2026-11-22T12:00:00.000Z");

    private TelemetryRecordSelfTest() { }

    public static void run() {
        testRecorderGate();
        testCallRecords();
        testFailureRecordsAndAggregation();
        testUnknownLanguage();
        testUnknownRetrieval();
        testContextRestoration();
    }

    private static void testRecorderGate() {
        TelemetryRecorder.disarm();
        CountingSink sink = new CountingSink(Set.of(TelemetryCategory.AI_USAGE));
        AiCallRecord record = call("chat", "ok", "direct", AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);
        TelemetryRecorder.record(HOST, record);
        check(sink.acceptChecks == 0 && sink.records.isEmpty(), "disarmed recorder did work");
        TelemetryRecorder.armHost(HOST, sink);
        TelemetryRecorder.record(OTHER, record);
        check(sink.acceptChecks == 0 && sink.records.isEmpty(), "foreign subject reached the sink");
        TelemetryRecorder.record(HOST, record);
        check(sink.acceptChecks == 1 && sink.records.size() == 1, "armed Local/Send category was not accepted");
        TelemetryRecorder.armHost(HOST, new CountingSink(Set.of()));
        TelemetryRecorder.record(HOST, record);
        TelemetryRecorder.armHost(HOST, new TelemetrySessionSink() {
            @Override public boolean accepts(TelemetryCategory category) { throw new IllegalStateException("test"); }
            @Override public void offer(TelemetryRecord ignored) { throw new AssertionError("must not offer"); }
        });
        TelemetryRecorder.record(HOST, record);
        TelemetryRecorder.disarm();
        check(!TelemetryRecorder.isArmed(), "disarm did not clear recorder");
    }

    private static void testCallRecords() {
        AiCallRecord success = call("chat", "ok", "direct", AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);
        JsonObject json = success.toJson();
        check(json.keySet().equals(Set.of("t", "seq", "call_kind", "ai_task_class", "feature", "transport", "model",
                "prompt_tokens", "completion_tokens", "total_tokens", "usage_available", "latency_ms", "outcome",
                "http_status", "exception_class", "json_mode")), "AI record fields differ from tel-ai-call/1");
        check("2026-11-22T12:00:00.000Z".equals(json.get("t").getAsString()), "timestamp format is not UTC milliseconds");
        check("DECISION".equals(json.get("ai_task_class").getAsString()), "chat task class missing");
        check(!json.toString().contains("private"), "unexpected private text in AI row");

        AiCallRecord failure = call("chat", "http_5xx", "stored_token", AiTaskClass.PLANNING, Player2Feature.PLANNING_TASKS);
        check(failure.candidateEvent() != null && "ai_call_failed".equals(failure.candidateEvent().event()),
                "failed chat did not create an allowlisted event");
        AiCallRecord timeout = call("chat", "timeout", "dedicated_proxy", AiTaskClass.SUMMARIZATION,
                Player2Feature.SUMMARIES_AND_LABELS);
        check("timeout".equals(timeout.toJson().get("outcome").getAsString()), "timeout was not recorded");
        AiCallRecord embedding = call("embedding", "io_error", "direct", null, null);
        check("embedding".equals(embedding.toJson().get("call_kind").getAsString())
                && embedding.toJson().get("ai_task_class").isJsonNull()
                && embedding.toJson().get("json_mode").isJsonNull(), "embedding row is not schema-conformant");
        AiCallRecord privateValue = new AiCallRecord(NOW, 9, "chat", "DECISION", "CHAT_AND_PERSONALITY",
                "direct", HOST.toString(), 1, 1, 2, true, 1, "ok", null, null, true);
        check(privateValue.toJson().get("model").isJsonNull(), "UUID-like value was retained as a model");
    }

    private static void testFailureRecordsAndAggregation() {
        CommandNotUnderstoodRecord command = new CommandNotUnderstoodRecord(NOW, 4, "fr_fr", "low_confidence", 2, null);
        check(command.toJson().keySet().equals(Set.of("type", "t", "seq", "retrieval_locale", "reason", "confidence_band", "command_family")),
                "command failure fields differ from tel-failure/1");
        TaskOutcomeRecord task = new TaskOutcomeRecord(NOW, 5, "MineBlockTask", "cancelled", "CANCELLED_OPERATOR", 3,
                List.of("NO_TARGET"));
        check(task.candidateEvent() != null && "task_failed".equals(task.candidateEvent().event()),
                "task cancellation did not create an allowlisted event");
        check(!task.toJson().toString().contains("raw note"), "task row contains free text");
        TaskOutcomeRecord unsafeTask = new TaskOutcomeRecord(NOW, 6, "MineBlockTask player text", "error", null, 1,
                List.of());
        check("Unknown".equals(unsafeTask.toJson().get("task_type").getAsString()), "free-form task name was retained");

        JsonObject failureSchema = TelemetryCoreSelfTestSupport.contractJson("tel-failure.schema.json");
        JsonObject eventAllowlist = TelemetryCoreSelfTestSupport.contractJson("events-allowlist.json")
                .getAsJsonObject("events").getAsJsonObject("task_failed").getAsJsonObject("properties")
                .getAsJsonObject("stop_reason");
        String[] errorCodes = {"invalid_argument", "unknown_command", "no_suitable_site", "timeout", "rejected", "other"};
        for (String code : errorCodes) {
            TaskOutcomeRecord failure = new TaskOutcomeRecord(NOW, 7, "setup_farm", "error", code, 1, List.of());
            check(TelemetryCoreSelfTestSupport.validate(failureSchema, failure.toJson()).isEmpty(),
                    "new task failure row rejected by tel-failure: " + code);
            check(failure.candidateEvent() != null && "task_failed".equals(failure.candidateEvent().event())
                            && eventAllowlist.getAsJsonArray("enum").contains(com.google.gson.JsonParser.parseString('"' + code + '"')),
                    "task_failed does not allow the typed failure code: " + code);
        }
        TaskOutcomeRecord oldError = new TaskOutcomeRecord(NOW, 8, "Unknown", "error", null, 1, List.of());
        TaskOutcomeRecord oldCancelled = new TaskOutcomeRecord(NOW, 9, "follow", "cancelled", "CANCELLED_OPERATOR", 1,
                List.of());
        check(TelemetryCoreSelfTestSupport.validate(failureSchema, oldError.toJson()).isEmpty()
                        && TelemetryCoreSelfTestSupport.validate(failureSchema, oldCancelled.toJson()).isEmpty(),
                "old error and cancellation rows remain valid");
        check("CANCELLED_OPERATOR".equals(new TaskOutcomeRecord(NOW, 10, "follow", "cancelled", "CANCELLED_OPERATOR",
                1, List.of()).stopReason()), "uppercase cancellation reason remains valid");
        check(new TaskOutcomeRecord(NOW, 11, "follow", "finished", "timeout", 1, List.of()).stopReason() == null
                        && new TaskOutcomeRecord(NOW, 12, "follow", "error", "CANCELLED_OPERATOR", 1,
                                List.of()).stopReason() == null,
                "stop reason is paired with the matching outcome");

        SessionAggregator aggregator = new SessionAggregator(HOST);
        aggregator.add(call("chat", "ok", "direct", AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY));
        aggregator.add(call("chat", "http_5xx", "stored_token", AiTaskClass.PLANNING, Player2Feature.PLANNING_TASKS));
        aggregator.add(call("chat", "timeout", "dedicated_proxy", AiTaskClass.SUMMARIZATION,
                Player2Feature.SUMMARIES_AND_LABELS));
        aggregator.add(call("embedding", "io_error", "direct", null, null));
        aggregator.add(command);
        aggregator.add(task);
        aggregator.add(SummaryContributionRecord.commandFamily("build"));
        SummaryContributionRecord firstBalance = SummaryContributionRecord.joulesSnapshot(1_000, 1000);
        SummaryContributionRecord lastBalance = SummaryContributionRecord.joulesSnapshot(900, 2000);
        check(!firstBalance.toJson().toString().contains("1000"), "absolute Joules balance escaped its in-memory contribution");
        aggregator.add(firstBalance);
        aggregator.add(lastBalance);
        aggregator.add(SummaryContributionRecord.languageState("fr_fr", "fr_fr", "follow_minecraft", false));
        JsonObject summary = aggregator.summarySection();
        check(summary.getAsJsonObject("ai").get("calls").getAsLong() == 4, "AI count mismatch");
        check(summary.getAsJsonObject("ai").get("failed").getAsLong() == 3, "AI failure count mismatch");
        check(summary.getAsJsonObject("features").get("not_understood").getAsLong() == 1, "understanding count mismatch");
        check(summary.getAsJsonObject("ai").get("joules_balance_delta").getAsLong() == -100,
                "session Joules delta was not computed from cached snapshots");
        check("fr_fr".equals(summary.getAsJsonObject("language").get("game_lang").getAsString()),
                "explicit language state was not aggregated");
        check(aggregator.candidateEvents().stream().allMatch(event -> Set.of("ai_call_failed", "command_not_understood", "task_failed",
                "translation_missing").contains(event.event())), "candidate event escaped the frozen allowlist");
        check(aggregator.candidateEvents().size() == 5, "candidate events not aggregated");
    }

    private static void testUnknownLanguage() {
        // F10 also holds when retrieval arrives without any language-state/probe record.
        SessionAggregator unknown = new SessionAggregator(HOST);
        unknown.add(SummaryContributionRecord.retrieval("fr_fr", "matched", 2, "explicit"));
        JsonObject language = unknown.summarySection().getAsJsonObject("language");
        check(language != null && !language.has("game_lang") && !language.has("consent_translation_reviewed"),
                "unknown language must not erase independently known retrieval facts");
        check(language.getAsJsonObject("by_locale").getAsJsonObject("fr_fr").get("understood").getAsLong() == 1,
                "retrieval-only count lost");
        unknown.add(SummaryContributionRecord.languageState(null, "fr_fr", "explicit", true));
        check(!unknown.summarySection().getAsJsonObject("language").has("consent_translation_reviewed"),
                "an unknown game language cannot assert reviewed consent");
    }

    private static void testUnknownRetrieval() {
        for (String locale : new String[] {null, "not_a_locale", "unavailable"}) {
            SessionAggregator aggregator = new SessionAggregator(HOST);
            aggregator.add(SummaryContributionRecord.retrieval("fr_fr", "matched", 2, "explicit"));
            aggregator.add(SummaryContributionRecord.retrieval(locale, "matched", 3, "explicit"));
            JsonObject language = aggregator.summarySection().getAsJsonObject("language");
            check("unavailable".equals(language.get("retrieval_locale").getAsString())
                    && "unavailable".equals(language.get("locale_resolution").getAsString()),
                    "unknown retrieval locale or resolution was guessed");
            JsonObject counts = language.getAsJsonObject("by_locale");
            check(counts.keySet().equals(Set.of("fr_fr"))
                    && counts.getAsJsonObject("fr_fr").get("understood").getAsLong() == 1,
                    "unknown retrieval polluted a locale bucket or lost known counts");
            CommandNotUnderstoodRecord command = new CommandNotUnderstoodRecord(NOW, 1, locale, "no_match", null, null);
            check("unavailable".equals(command.toJson().get("retrieval_locale").getAsString())
                    && "unavailable".equals(command.candidateEvent().properties().get("retrieval_locale").getAsString()),
                    "unknown command locale was guessed");
            aggregator.add(command);
            check(aggregator.summarySection().getAsJsonObject("features").get("not_understood").getAsLong() == 1,
                    "unknown locale lost the command failure count");
            aggregator.add(SummaryContributionRecord.languageFallback(locale));
            check("unavailable".equals(aggregator.summarySection().getAsJsonObject("language")
                    .get("locale_resolution").getAsString()), "unknown fallback asserted English resolution");
            SummaryContributionRecord host = SummaryContributionRecord.languageStateFromHost("de_de", locale, "explicit", false);
            check("unavailable".equals(host.locale()) && "unavailable".equals(host.resolution()),
                    "unknown host retrieval was guessed");
        }
        SessionAggregator english = new SessionAggregator(HOST);
        english.add(SummaryContributionRecord.retrieval("en_us", "matched", 4, "fallback_en"));
        JsonObject language = english.summarySection().getAsJsonObject("language");
        check("en_us".equals(language.get("retrieval_locale").getAsString())
                && "fallback_en".equals(language.get("locale_resolution").getAsString())
                && language.getAsJsonObject("by_locale").getAsJsonObject("en_us").get("understood").getAsLong() == 1,
                "an actual resolved English fallback must remain English");
    }

    private static void testContextRestoration() {
        check(TelemetryCallContext.current() == null, "unexpected context before test");
        try (TelemetryCallContext outer = TelemetryCallContext.openChat(AiTaskClass.DECISION,
                Player2Feature.CHAT_AND_PERSONALITY, HOST)) {
            check(TelemetryCallContext.current().subjectUuid().equals(HOST), "chat context missing subject fence");
            try (TelemetryCallContext inner = TelemetryCallContext.openEmbedding(HOST)) {
                check(TelemetryCallContext.current().kind() == TelemetryCallContext.CallKind.EMBEDDING,
                        "nested embedding context did not replace chat context");
            }
            check(TelemetryCallContext.current().kind() == TelemetryCallContext.CallKind.CHAT,
                    "nested context was not restored");
        }
        check(TelemetryCallContext.current() == null, "context leaked after close");
    }

    private static AiCallRecord call(String kind, String outcome, String transport,
            AiTaskClass task, Player2Feature feature) {
        return new AiCallRecord(NOW, TelemetryRecordSupport.nextSequence(), kind,
                task == null ? null : task.name(), feature == null ? null : feature.name(), transport,
                "gpt-4o-mini", 12, 7, 19, true, 25, outcome,
                outcome.startsWith("http_") ? 503 : null,
                "ok".equals(outcome) ? null : "IOException", "embedding".equals(kind) ? null : task == AiTaskClass.DECISION);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class CountingSink implements TelemetrySessionSink {
        private final Set<TelemetryCategory> accepted;
        private final List<TelemetryRecord> records = new ArrayList<>();
        private int acceptChecks;
        private CountingSink(Set<TelemetryCategory> accepted) { this.accepted = accepted; }
        @Override public boolean accepts(TelemetryCategory category) { acceptChecks++; return accepted.contains(category); }
        @Override public void offer(TelemetryRecord record) { records.add(record); }
    }
}
