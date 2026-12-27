package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedger;
import com.player2.playerengine.agentic.resume.RecoveryFeedbackReceiptLedgerSelfTest;
import com.player2.playerengine.agentic.resume.RecoveryFaultInjector;
import com.player2.playerengine.agentic.resume.TicketOutboxDispatcherSelfTest;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import com.player2.playerengine.player2api.routing.Player2Feature;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Deterministic checks for bounded conversation-history retention. */
public final class ConversationHistoryRetentionSelfTest {
    private ConversationHistoryRetentionSelfTest() {}

    public static void runAll() {
        require(ConversationHistory.compactionTailStart(17) == 9,
                "17-message history must keep the eight most recent entries");

        List<JsonObject> history = new ArrayList<>();
        history.add(message("system", 0));
        for (int i = 1; i <= 40; i++) {
            history.add(message(i % 2 == 0 ? "assistant" : "user", i));
        }
        require(ConversationHistory.trimOldestToPendingLimit(history),
                "ordinary history must have an evictable pending record");
        require(history.size() == ConversationHistory.MAX_PENDING_HISTORY,
                "pending history must be capped at 32 total messages");
        require("system".equals(history.get(0).get("role").getAsString()), "system prompt must survive trimming");
        require(history.get(1).get("seq").getAsInt() == 10, "oldest excess turns must be removed");
        require(history.get(history.size() - 1).get("seq").getAsInt() == 40, "newest turn must survive trimming");

        pendingAdmissionChecks();
        queueRetryChecks();
        compactionValidationChecks();
        asynchronousCompactionChecks();
        saturatedCompactionRecoveryChecks();
        boundedCompactionWorkerChecks();
        jsonFormatAndBillingSnapshotChecks();
        responseShapeChecks();
        LLMCompleterResponseShapeRetrySelfTest.runAll();
        com.player2.playerengine.player2api.utils.HTTPUtilsSelfTest.runAll();
        conversationRetryLifecycleChecks();
        conversationRetrySupersessionChecks();
        operatorStopRecoveryResetChecks();
        ConversationSummaryContractSelfTest.runAll();

        try {
            reloadRetryChecks();
            previousPlayerMessageChecks();
            fullLengthReloadChecks();
            outboundRequestCapsChecks();
            lifecycleFlushChecks();
            lifecycleCloseResultChecks();
            concurrentReceiptAndAuthorityChecks();
            authorityAndCorruptionChecks();
            receiptPersistenceChecks();
            receiptFaultWindowChecks();
        } catch (Exception failure) {
            AssertionError assertion = new AssertionError("receipt persistence self-test failed");
            assertion.initCause(failure);
            throw assertion;
        }
        RecoveryFeedbackReceiptLedgerSelfTest.runAll();
        TicketOutboxDispatcherSelfTest.runAll();
    }

    private static void pendingAdmissionChecks() {
        ConversationHistory live = new ConversationHistory("system");
        for (int i = 0; i < 31; i++) {
            require(live.tryAddUserMessage("pending-" + i, false, null)
                            == ConversationHistory.AdmissionResult.ADDED,
                    "31 raw entries must fit beside the base system prompt");
        }
        require(live.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                "31/32 boundary must count the base system prompt");

        List<JsonObject> detached = live.getListJSON();
        detached.get(0).addProperty("content", "mutated-copy");
        detached.clear();
        require(live.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                "getListJSON must not expose mutable authoritative history");
        require("system".equals(live.getListJSON().get(0).get("content").getAsString()),
                "getListJSON must deep-copy each returned message object");

        require(live.tryAddUserMessage("pending-31", false, null)
                        == ConversationHistory.AdmissionResult.ADDED,
                "attempted entry 33 may evict one oldest unprotected raw entry");
        require(live.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                "attempted entry 33 must leave a hard total of 32");
        require(live.getListJSON().stream().noneMatch(
                        value -> value.has("content") && "pending-0".equals(value.get("content").getAsString())),
                "entry 33 must evict the oldest unprotected raw record");
        require(live.getListJSON().stream().anyMatch(
                        value -> value.has("content") && "pending-31".equals(value.get("content").getAsString())),
                "entry 33 must retain the newly admitted record");

        ConversationHistory protectedOnly = new ConversationHistory("system");
        for (int i = 0; i < 31; i++) {
            require(protectedOnly.tryAddUserMessage("controlled-failure-" + i, true, null)
                            == ConversationHistory.AdmissionResult.ADDED,
                    "protected failure fixture must fill the bounded window");
        }
        require(protectedOnly.tryAddUserMessage("controlled-failure-31", true, null)
                        == ConversationHistory.AdmissionResult.SATURATED_PROTECTED,
                "all-protected attempted entry 33 must fail closed for caller requeue");
        require(protectedOnly.tryAddUserMessage("ordinary-incoming", false, null)
                        == ConversationHistory.AdmissionResult.SATURATED_PROTECTED,
                "an ordinary incoming event must also be requeued when every committed slot is protected");
        require(protectedOnly.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                "all-protected saturation must not mutate authoritative history");
        require(protectedOnly.getListJSON().stream().allMatch(value ->
                        (value.has("role") && "system".equals(value.get("role").getAsString()))
                                || ConversationHistory.isTaggedSummaryFailure(value)),
                "all raw records in the saturation fixture must remain tagged");

        ConversationHistory priorSummary = new ConversationHistory("system");
        JsonObject summary = new JsonObject();
        summary.addProperty("role", "assistant");
        summary.addProperty("content", ConversationSummaryContract.SUMMARY_PREFIX + "[fact] retained");
        priorSummary.addHistory(summary, false, null);
        for (int i = 0; i < 30; i++) {
            priorSummary.addUserMessage("raw-" + i, null);
        }
        priorSummary.addUserMessage("raw-30", null);
        require(priorSummary.getListJSON().stream().anyMatch(value -> value.has("content")
                        && value.get("content").getAsString().startsWith(ConversationSummaryContract.SUMMARY_PREFIX)),
                "capacity eviction must preserve the prior authoritative summary");

        require(Event.InfoMessage.controlledFailure("failed").controlledSummaryFailure(),
                "controlled command failure factory must set code-owned provenance");
        require(AgentConversationData.controlledFailureFeedback(
                        AgentConversationData.DispatchOrigin.untagged(), "command failed")
                        .controlledSummaryFailure(),
                "command-error producer must tag untagged controlled failure feedback");
        require(AgentConversationData.controlledFailureFeedback(
                        new AgentConversationData.DispatchOrigin(true, "owner", true), "retry stopped")
                        .controlledSummaryFailure(),
                "retry-stop producer must retain failure provenance with dispatch-origin metadata");
        require(!new Event.InfoMessage("ordinary").controlledSummaryFailure(),
                "ordinary InfoMessage text must never be classified heuristically");
        require(RecoveryFeedbackReceiptLedger.isControlledFailureModelText(
                        AgentConversationData.recoveryFeedbackTemplate("deadline_expired")),
                "closed non-success recovery template must be tagged for summary coverage");
        require(!RecoveryFeedbackReceiptLedger.isControlledFailureModelText(
                        AgentConversationData.recoveryFeedbackTemplate("succeeded")),
                "controlled recovery success must not be tagged as a failure");
    }

    private static void compactionValidationChecks() {
        ConversationHistory rejected = new ConversationHistory("system");
        for (int i = 0; i < 15; i++) {
            rejected.addUserMessage("raw-before-invalid-" + i, null);
        }
        rejected.addAssistantMessage("newest assistant", responding(
                "{\"items\":[{\"kind\":\"fact\",\"text\":\"I'm ready to help.\",\"sources\":[\"m1\"]}]}"));
        awaitCompaction(rejected);
        require(rejected.getListJSON().size() == 17,
                "generic acknowledgement must leave every pre-compaction record authoritative");
        require(rejected.getListJSON().stream().anyMatch(value -> value.has("content")
                        && "raw-before-invalid-0".equals(value.get("content").getAsString())),
                "generic acknowledgement must not delete the oldest selected source");

        ConversationHistory accepted = new ConversationHistory("system");
        for (int i = 0; i < 15; i++) {
            accepted.addUserMessage("raw-before-valid-" + i, null);
        }
        accepted.addAssistantMessage("newest assistant", responding(validSummaryResponse()));
        awaitCompaction(accepted);
        require(accepted.getListJSON().size() == ConversationHistory.COMPACTION_TAIL_COUNT + 2,
                "validated compaction must commit system, one summary, and the newest eight entries");
        require(accepted.getListJSON().get(1).get("content").getAsString()
                        .startsWith(ConversationSummaryContract.SUMMARY_PREFIX),
                "validated compaction must persist the bounded deterministic summary framing");

        ConversationHistory failureChain = new ConversationHistory("system");
        failureChain.tryAddUserMessage("controlled failure", true, null);
        for (int i = 0; i < 14; i++) {
            failureChain.addUserMessage("failure-chain-source-" + i, null);
        }
        failureChain.addAssistantMessage("first failure summary trigger", responding(validFailureSummaryResponse()));
        awaitCompaction(failureChain);
        require(ConversationHistory.isTaggedSummaryFailure(failureChain.getListJSON().get(1)),
                "a validated summary covering a controlled failure must carry private coverage provenance");
        for (int i = 0; i < 6; i++) {
            failureChain.addUserMessage("later-source-" + i, null);
        }
        failureChain.addAssistantMessage("second failure summary trigger", responding(validFailureSummaryResponse()));
        awaitCompaction(failureChain);
        require(ConversationHistory.isTaggedSummaryFailure(failureChain.getListJSON().get(1)),
                "mandatory failure coverage must survive repeated summary generations");
    }

    private static void asynchronousCompactionChecks() {
        ConversationHistory history = summaryReadyHistory();
        AgentConversationData conversation = new AgentConversationData(null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Player2APIService blocked = responding(() -> {
            calls.incrementAndGet();
            require(!Thread.holdsLock(history) && !Thread.holdsLock(conversation),
                    "Player2 summary work must hold neither tick-critical monitor");
            entered.countDown();
            await(release);
            return validSummaryResponse();
        });
        try {
            CompletableFuture<Void> admission = onTestThread(() -> {
                synchronized (conversation) {
                    history.addAssistantMessage("trigger", blocked);
                }
            });
            await(entered);
            awaitPromptly(admission, "assistant admission must not wait for Player2 summary latency");
            awaitPromptly(onTestThread(() -> {
                synchronized (conversation) {
                    history.addUserMessage("user during summary", null);
                    history.addAssistantMessage("second assistant during summary", blocked);
                    history.setBaseSystemPrompt("updated live system");
                    conversation.onCommandFinish(new AgentSideEffects.CommandExecutionStopReason.Finished("idle", null));
                }
            }), "history appends and command completion must proceed while the summary is blocked");
            require(calls.get() == 1, "concurrent assistant appends must coalesce into one pending summary");
        } finally {
            release.countDown();
            awaitCompaction(history);
        }
        List<JsonObject> committed = history.getListJSON();
        require(committed.size() == 12, "summary commit must preserve its eight-entry tail and both concurrent appends");
        require("updated live system".equals(committed.get(0).get("content").getAsString()),
                "summary commit must retain the live system prompt");
        require("user during summary".equals(committed.get(10).get("content").getAsString())
                        && "second assistant during summary".equals(committed.get(11).get("content").getAsString()),
                "concurrent user/assistant messages must survive once, in order");

        for (boolean clear : new boolean[]{false, true}) {
            ConversationHistory stopped = summaryReadyHistory();
            CountDownLatch stoppingEntered = new CountDownLatch(1);
            CountDownLatch stoppingRelease = new CountDownLatch(1);
            try {
                stopped.addAssistantMessage("pre-stop trigger", responding(() -> {
                    stoppingEntered.countDown();
                    await(stoppingRelease);
                    return validSummaryResponse();
                }));
                await(stoppingEntered);
                awaitPromptly(onTestThread(() -> {
                    conversation.cancelPendingModelActionsForOperatorStop();
                    if (clear) stopped.clear();
                    else stopped.invalidatePendingCompaction();
                    stopped.addUserMessage("post-stop user", null);
                }), "operator stop/reset must not wait for an in-flight summary");
                List<JsonObject> afterStop = stopped.getListJSON();
                stoppingRelease.countDown();
                awaitCompaction(stopped);
                require(stopped.getListJSON().equals(afterStop),
                        "a stale summary must not overwrite history or resurrect pre-stop content");
            } finally {
                stoppingRelease.countDown();
                awaitCompaction(stopped);
            }
        }

        for (String invalid : new String[]{"", "not-json"}) {
            ConversationHistory failed = summaryReadyHistory();
            failed.addAssistantMessage("failed summary trigger", responding(invalid));
            awaitCompaction(failed);
            require(failed.getListJSON().size() == 17, "empty/malformed summaries must retain every raw record");
        }
        ConversationHistory timedOut = summaryReadyHistory();
        timedOut.addAssistantMessage("timeout trigger", responding(() -> { throw new RuntimeException("timeout"); }));
        awaitCompaction(timedOut);
        require(timedOut.getListJSON().size() == 17, "summary provider exceptions must retain raw history");
    }

    private static void saturatedCompactionRecoveryChecks() {
        ConversationHistory history = protectedHistory(30);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Player2APIService provider = responding(() -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                entered.countDown();
                await(release);
            }
            return call == 2 ? "not-json" : validProtectedSummaryResponse();
        });
        try {
            history.addAssistantMessage("only unprotected assistant", provider);
            await(entered);
            require(history.tryAddUserMessage("concurrent controlled failure", true, provider)
                            == ConversationHistory.AdmissionResult.ADDED,
                    "concurrent controlled feedback must replace the sole unprotected assistant");
            require(history.getListJSON().size() == 32
                            && history.getListJSON().stream().filter(ConversationHistory::isTaggedSummaryFailure).count() == 31,
                    "the reported race must leave a full system-plus-protected-records history");
            require(history.tryAddUserMessage("queued user", false, provider)
                            == ConversationHistory.AdmissionResult.SATURATED_PROTECTED,
                    "a blocked event must remain unconsumed while the old summary drains");
        } finally {
            release.countDown();
            awaitCompaction(history);
        }
        require(calls.get() == 1 && history.getListJSON().size() == 32,
                "source eviction must discard the stale summary without spawning another request");
        require(history.tryAddUserMessage("queued user", false, provider)
                        == ConversationHistory.AdmissionResult.SATURATED_PROTECTED,
                "blocked user admission must initiate changed-source recovery without an assistant");
        awaitCompaction(history);
        require(calls.get() == 2 && history.getListJSON().size() == 32,
                "an invalid recovery response must retain every protected record");
        for (int i = 0; i < 5; i++) {
            require(history.tryAddUserMessage("queued user", false, provider)
                            == ConversationHistory.AdmissionResult.SATURATED_PROTECTED,
                    "unchanged protected admission must remain queued during backoff");
        }
        require(calls.get() == 2 && history.pendingCompactionCompletion().isDone(),
                "rapid admission retries after provider failure must not create a model-call storm");
        expireCompactionRetry(history);
        history.tryAddUserMessage("queued user", false, provider);
        awaitCompaction(history);
        require(calls.get() == 3 && history.tryAddUserMessage("queued user", false, provider)
                        == ConversationHistory.AdmissionResult.ADDED,
                "a later eligible retry must compact unchanged protected history and admit the queued user");
        require(history.getListJSON().stream().filter(value -> value.has("content")
                        && "queued user".equals(value.get("content").getAsString())).count() == 1,
                "the retained user event must commit exactly once after saturation recovery");

        ConversationHistory stopped = protectedHistory(30);
        CountDownLatch stoppedEntered = new CountDownLatch(1);
        CountDownLatch stoppedRelease = new CountDownLatch(1);
        AtomicInteger stoppedCalls = new AtomicInteger();
        Player2APIService stoppedProvider = responding(() -> {
            stoppedCalls.incrementAndGet();
            stoppedEntered.countDown();
            await(stoppedRelease);
            return validProtectedSummaryResponse();
        });
        try {
            stopped.addAssistantMessage("pre-stop assistant", stoppedProvider);
            await(stoppedEntered);
            stopped.tryAddUserMessage("pre-stop controlled feedback", true, stoppedProvider);
            stopped.tryAddUserMessage("pre-stop queued user", false, stoppedProvider);
            stopped.invalidatePendingCompaction();
        } finally {
            stoppedRelease.countDown();
            awaitCompaction(stopped);
        }
        for (int i = 0; i < 5; i++) stopped.tryAddUserMessage("pre-stop queued user", false, stoppedProvider);
        require(stoppedCalls.get() == 1 && stopped.getListJSON().size() == 32,
                "terminal invalidation must close changed-source retry demand from before the stop");
        expireCompactionRetry(stopped);
        require(stoppedCalls.get() == 1 && stopped.pendingCompactionCompletion().isDone(),
                "neither stale completion nor cooldown expiry may autonomously restart a canceled summary");
    }

    private static ConversationHistory protectedHistory(int failures) {
        ConversationHistory history = new ConversationHistory("system");
        for (int i = 0; i < failures; i++) history.tryAddUserMessage("protected failure " + i, true, null);
        return history;
    }

    private static String validProtectedSummaryResponse() {
        List<String> sources = new ArrayList<>();
        int sourceCount = ConversationHistory.MAX_PENDING_HISTORY - ConversationHistory.COMPACTION_TAIL_COUNT - 1;
        for (int i = 1; i <= sourceCount; i++) sources.add("\"m" + i + "\"");
        return "{\"items\":[{\"kind\":\"failure\",\"text\":\"The controlled test operations failed.\",\"sources\":["
                + String.join(",", sources) + "]}]}";
    }

    private static void expireCompactionRetry(ConversationHistory history) {
        try {
            Field field = ConversationHistory.class.getDeclaredField("nextCompactionRetryNanos");
            field.setAccessible(true);
            synchronized (history) {
                field.setLong(history, System.nanoTime() - 1L);
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to advance the compaction retry fixture", failure);
        }
    }

    private static void boundedCompactionWorkerChecks() {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Player2APIService blocked = responding(() -> {
            calls.incrementAndGet();
            entered.countDown();
            await(release);
            return validProtectedSummaryResponse();
        });
        List<ConversationHistory> histories = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                ConversationHistory history = protectedHistory(31);
                histories.add(history);
                history.tryAddUserMessage("bounded worker trigger", false, blocked);
                if (i == 1) await(entered);
            }
            await(entered);
            require(calls.get() == 2, "summary concurrency must stay capped at two workers");
            require(histories.stream().filter(history -> !history.pendingCompactionCompletion().isDone()).count() == 18,
                    "only two running and sixteen queued summaries may be retained");
            // Invalidation before execution must not send the queued request, even with spare capacity later.
            histories.get(2).invalidatePendingCompaction();
        } finally {
            release.countDown();
            histories.forEach(ConversationHistoryRetentionSelfTest::awaitCompaction);
        }
        require(calls.get() == 17, "stale queued summaries and saturated submissions must make zero API calls");
        require(histories.get(18).getListJSON().size() == 32 && histories.get(19).getListJSON().size() == 32,
                "worker rejection must preserve the raw history and must never fall back to caller-runs");
        ConversationHistory rejected = histories.get(18);
        rejected.tryAddUserMessage("capacity recovery user", false, blocked);
        require(calls.get() == 17 && rejected.pendingCompactionCompletion().isDone(),
                "queue rejection must also apply admission backoff");
        expireCompactionRetry(rejected);
        rejected.tryAddUserMessage("capacity recovery user", false, blocked);
        awaitCompaction(rejected);
        require(calls.get() == 18 && rejected.tryAddUserMessage("capacity recovery user", false, blocked)
                        == ConversationHistory.AdmissionResult.ADDED,
                "capacity rejection must leave a later caller-driven recovery path for protected history");
    }

    private static void jsonFormatAndBillingSnapshotChecks() {
        List<JsonObject> requests = new ArrayList<>();
        List<AiTaskClass> classes = new ArrayList<>();
        List<Player2Feature> features = new ArrayList<>();
        Player2APIService capturedTransport = new Player2APIService(null, "request-shape-self-test") {
            @Override
            Map<String, JsonElement> sendChatCompletionRequest(JsonObject body, AiTaskClass taskClass,
                    Player2Feature feature) {
                requests.add(body.deepCopy());
                classes.add(taskClass);
                features.add(feature);
                return responseMap("[{\"message\":{\"content\":\"{}\"}}]");
            }
        };
        try {
            ConversationHistory request = new ConversationHistory("Output the requested JSON object.");
            capturedTransport.completeConversation(request, AiTaskClass.DECISION, Player2Feature.CHAT_AND_PERSONALITY);
            capturedTransport.completeConversationSummaryToString(request);
            capturedTransport.completeConversationToString(request, AiTaskClass.SUMMARIZATION,
                    Player2Feature.PLANNING_TASKS);
            require(classes.equals(List.of(AiTaskClass.DECISION, AiTaskClass.SUMMARIZATION, AiTaskClass.SUMMARIZATION)),
                    "JSON format hints must retain DECISION and SUMMARIZATION task classes");
            // C4: history compaction always carries summaries-and-labels; the other builders pass the caller's feature.
            require(features.equals(List.of(Player2Feature.CHAT_AND_PERSONALITY, Player2Feature.SUMMARIES_AND_LABELS,
                            Player2Feature.PLANNING_TASKS)),
                    "compaction must be summaries-and-labels and callers' features must reach the send unchanged");
            for (JsonObject structured : requests.subList(0, 2)) {
                require("json_object".equals(structured.getAsJsonObject("response_format").get("type").getAsString()),
                        "decision and structured summary requests must request the documented json_object format");
                require(structured.has("messages") && structured.has("max_tokens"),
                        "structured requests must retain messages and the bounded output-token cap");
            }
            require(!requests.get(2).has("response_format"),
                    "unrelated free-text summarization callers must retain their response format");
        } catch (Exception failure) {
            throw new AssertionError("outgoing Player2 request contract failed", failure);
        }

        Player2APIService live = new Player2APIService(null, "billing-snapshot-self-test");
        var first = new Player2PayerResolution.ApiBillingContext(null, "first-payer");
        var next = new Player2PayerResolution.ApiBillingContext(null, "next-payer");
        live.setActiveBillingContext(first);
        Player2APIService captured = live.captureBillingForBackgroundWork();
        live.setActiveBillingContext(next);
        require(captured != live && captured.billingOrFallback().equals(first) && live.billingOrFallback().equals(next),
                "queued summary service must retain its original payer when the next user owns the live service");
    }

    private static ConversationHistory summaryReadyHistory() {
        ConversationHistory history = new ConversationHistory("system");
        for (int i = 0; i < 15; i++) history.addUserMessage("raw-source-" + i, null);
        return history;
    }

    private static CompletableFuture<Void> onTestThread(Runnable work) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                work.run();
                completion.complete(null);
            } catch (Throwable failure) {
                completion.completeExceptionally(failure);
            }
        }, "conversation-summary-self-test");
        thread.setDaemon(true);
        thread.start();
        return completion;
    }

    private static void awaitPromptly(CompletableFuture<Void> completion, String message) {
        try {
            completion.get(1, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new AssertionError(message, failure);
        }
    }

    private static void queueRetryChecks() {
        ConversationHistory protectedHistory = new ConversationHistory("system");
        for (int i = 0; i < 31; i++) {
            require(protectedHistory.tryAddUserMessage("protected-" + i, true, null)
                            == ConversationHistory.AdmissionResult.ADDED,
                    "queue retry fixture must fill protected history");
        }
        Event first = Event.InfoMessage.controlledFailure("first queued failure");
        Event second = new Event.UserMessage("later user request", "owner");
        Deque<Event> selected = new ArrayDeque<>(List.of(first, second));
        List<String> committed = new ArrayList<>();
        int[] summaryCalls = {0};
        AtomicInteger synchronousCalls = new AtomicInteger();
        Thread admissionThread = Thread.currentThread();
        Player2APIService countingService = responding(() -> {
            summaryCalls[0]++;
            if (Thread.currentThread() == admissionThread) synchronousCalls.incrementAndGet();
            return validFailureSummaryResponse();
        });

        Event last = AIPersistantData.drainEventsToHistory(
                selected, protectedHistory, countingService, committed);
        require(last == null && committed.isEmpty(),
                "saturated protected admission must commit no partial event suffix");
        require(selected.size() == 2 && selected.peekFirst() == first,
                "AIP history drain must leave the unconsumed event and exact suffix queued");
        awaitCompaction(protectedHistory);
        require(summaryCalls[0] == 1 && synchronousCalls.get() == 0,
                "saturated server-tick admission must request recovery only on the summary worker");

        Deque<Event> destination = new ArrayDeque<>();
        Event later = new Event.UserMessage("newer event", "owner");
        destination.add(later);
        AgentConversationData.restoreDispatchSliceForRetry(destination, selected);
        require(selected.isEmpty(), "retry restoration must consume the local suffix");
        require(destination.size() == 3
                        && destination.pollFirst() == first
                        && destination.pollFirst() == second
                        && destination.pollFirst() == later,
                "retry restoration must prepend the exact suffix in FIFO order before newer events");
    }

    private static void responseShapeChecks() {
        expectResponseFailure(Map.of(), Player2APIService.TextResponseFailure.MISSING_CHOICES);
        expectResponseFailure(responseMap("null"), Player2APIService.TextResponseFailure.MISSING_CHOICES);
        expectResponseFailure(responseMap("{}"), Player2APIService.TextResponseFailure.MISSING_CHOICES);
        expectResponseFailure(responseMap("[]"), Player2APIService.TextResponseFailure.EMPTY_CHOICES);
        expectResponseFailure(responseMap("[1]"), Player2APIService.TextResponseFailure.INVALID_CHOICE);
        expectResponseFailure(responseMap("[{}]"), Player2APIService.TextResponseFailure.MISSING_MESSAGE);
        expectResponseFailure(responseMap("[{\"message\":1}]"),
                Player2APIService.TextResponseFailure.INVALID_MESSAGE);
        expectResponseFailure(responseMap("[{\"message\":{}}]"),
                Player2APIService.TextResponseFailure.MISSING_CONTENT);
        expectResponseFailure(responseMap("[{\"message\":{\"content\":1}}]"),
                Player2APIService.TextResponseFailure.INVALID_CONTENT);
        expectResponseFailure(responseMap("[{\"message\":{\"content\":\"\"}}]"),
                Player2APIService.TextResponseFailure.EMPTY_CONTENT);
        String oversized = "x".repeat(Player2APIService.MAX_CHAT_COMPLETION_CONTENT_CHARS + 1);
        expectResponseFailure(responseMap("[{\"message\":{\"content\":\"" + oversized + "\"}}]"),
                Player2APIService.TextResponseFailure.CONTENT_TOO_LARGE);
        try {
            require("ok".equals(Player2APIService.extractTextResponse(
                            responseMap("[{\"message\":{\"content\":\"ok\"}}]"),
                            AiTaskClass.SUMMARIZATION)),
                    "valid response shape must return its text content");
        } catch (Player2APIService.InvalidTextResponseException failure) {
            throw new AssertionError("valid response shape unexpectedly failed", failure);
        }

        String secret = "secret-bearing-http-body";
        String failureSignal = Player2FailureMessages.signalFor(
                new com.player2.playerengine.player2api.utils.HttpApiException(secret, 500));
        require(Player2FailureMessages.isFailureSignal(failureSignal),
                "typed HTTP failures must become bounded Player2 signals");
        require("server_error".equals(Player2FailureMessages.kindCode(failureSignal)),
                "HTTP 5xx must preserve only its curated failure category");
        require(!failureSignal.contains(secret), "Player2 failure signals must discard HTTP bodies");
        String modelFeedback = Player2FailureMessages.modelFeedback(failureSignal);
        require(modelFeedback.length() <= 512 && !modelFeedback.contains(secret),
                "model feedback must be bounded and must not expose HTTP bodies");
        require("message.playerengine.player2.request_failed".equals(
                        Player2FailureMessages.PLAYER_MESSAGE_KEY),
                "player failure reporting must use the catalogued translation key");
    }

    private static void conversationRetryLifecycleChecks() {
        String parseSignal = com.player2.playerengine.player2api.utils.LlmJsonParseException.SENTINEL
                + ": model reply was not valid JSON";
        String shapeSignal = Player2APIService.InvalidTextResponseException.SENTINEL
                + ": MISSING_CHOICES";
        require(AgentConversationData.isJsonRetrySignal(parseSignal),
                "cleaned-JSON parse failures must use the retry signal");
        require(AgentConversationData.isJsonRetrySignal(shapeSignal),
                "response-shape failures must use the same retry signal path");
        require(!AgentConversationData.isJsonRetrySignal("Invalid response format: {secret-envelope}"),
                "untyped response errors must not enter the JSON retry path");

        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        episode.begin("oak cottage");
        require(!AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "build 12 64 -3 north \"oak cottage\"", "build"),
                "automatic build retry must preserve the lookup episode");
        require(episode.hasPendingEpisode(), "pending lookup must survive an automatic build retry");
        require(AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "idle", "idle"),
                "a resolved non-build response must abandon the lookup episode");
        require(!episode.hasPendingEpisode(), "abandonment must clear the lookup episode");

        episode.begin("another cottage");
        require(AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "unknown_command", null),
                "a nonblank unknown command without a registered id must close the episode");
        require(!episode.hasPendingEpisode(), "unknown command abandonment must clear the lookup episode");

        episode.begin("third cottage");
        require(AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "", "idle"),
                "an explicit empty/non-build choice must close the episode");
        require(!episode.hasPendingEpisode(), "a fresh post-consultation episode must start clean");

        episode.begin("fourth cottage");
        AgentConversationData.resetSchematicLookupAfterJsonRetryGiveUp(episode);
        require(!episode.hasPendingEpisode(), "capped JSON-shape retry give-up must close the episode");

        expectResponseFailureWithoutEnvelopeLeakage();
    }

    private static void conversationRetrySupersessionChecks() {
        Event oldFeedback = new Event.InfoMessage(
                "Command feedback: old automatic recovery finished running. What shall we do next?");
        Event unrelatedNote = new Event.InfoMessage("Keep this unrelated context.");
        Event queuedUser = new Event.UserMessage("keep this queued user request", "owner");
        Deque<Event> queued = new ArrayDeque<>(List.of(oldFeedback, unrelatedNote, queuedUser));
        require(AgentConversationData.purgeQueuedCommandFeedback(queued),
                "new user roots must purge queued command feedback");
        require(!queued.contains(oldFeedback) && queued.contains(unrelatedNote) && queued.contains(queuedUser),
                "command-feedback purge must retain unrelated notes and queued user events");

        Event newRoot = new Event.UserMessage("new root request", "owner");
        queued.addLast(newRoot);
        AgentConversationData.DispatchSlice newRootSlice = AgentConversationData.selectDispatchSlice(queued, "owner");
        require(!newRootSlice.commandFeedback(),
                "a new user root must not inherit an old command-feedback turn");

        ConversationTurnGate gate = new ConversationTurnGate();
        long automaticTicket = gate.issueTicket();
        require(AgentConversationData.isAutomaticRecoveryOrigin(
                        new AgentConversationData.DispatchOrigin(true, "owner", true)),
                "command feedback must identify automatic recovery provenance");
        gate.invalidate();
        require(!gate.accepts(automaticTicket),
                "an in-flight automatic recovery ticket must become stale after user replacement");
        long newUserTicket = gate.issueTicket();
        require(gate.accepts(newUserTicket), "the replacement root must receive a fresh accepted ticket");

        SchematicLookupEpisode terminalEpisode = new SchematicLookupEpisode();
        terminalEpisode.begin("terminal transport recovery");
        require(AgentConversationData.resetParseRetryState(2, terminalEpisode) == 0,
                "terminal transport errors must reset the parse-retry counter");
        require(!terminalEpisode.hasPendingEpisode(),
                "terminal transport errors must close the pending lookup episode");

        RepeatedCommandFailureGuard guard = new RepeatedCommandFailureGuard();
        require(guard.record("build", "same failure")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "the pre-reset failure guard fixture must be active");
        guard.reset();
        require(guard.record("build", "same failure")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "new user state must clear the repeated-command failure guard");
    }

    private static void operatorStopRecoveryResetChecks() {
        AgentConversationData data = new AgentConversationData(null);
        data.schematicLookupEpisode().begin("operator stop lookup");
        setParseFailuresForSelfTest(data, 2);
        ConversationTurnGate gate = conversationTurnGateForSelfTest(data);
        long oldTicket = gate.issueTicket();

        require(data.schematicLookupEpisode().hasPendingEpisode(),
                "operator-stop fixture must begin with a pending lookup episode");
        require(parseFailuresForSelfTest(data) == 2,
                "operator-stop fixture must begin with parse retry failures");
        require(data.cancelPendingModelActionsForOperatorStop() == false,
                "operator-stop fixture without an active HTTP request must not report draining");
        require(!gate.accepts(oldTicket),
                "operator stop must invalidate the old model ticket");
        require(!data.schematicLookupEpisode().hasPendingEpisode(),
                "operator stop must clear the pending lookup episode");
        require(parseFailuresForSelfTest(data) == 0,
                "operator stop must clear consecutive parse retry failures");

        Deque<Event> dispatchable = new ArrayDeque<>(List.of(
                new Event.UserMessage("new root after stop", "owner")));
        Deque<Event.InfoMessage> deferred = deferredInfoQueueForSelfTest(data);
        require(AgentConversationData.mergeDeferredInfoForProcessing(dispatchable, deferred) == 1,
                "operator stop note should remain deferred until a real turn exists");
        require(!data.schematicLookupEpisode().hasPendingEpisode() && parseFailuresForSelfTest(data) == 0,
                "deferred operator-stop note must not revive the abandoned recovery state");
    }

    private static void setParseFailuresForSelfTest(AgentConversationData data, int failures) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("consecutiveParseFailures");
            field.setAccessible(true);
            field.setInt(data, failures);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to seed parse retry fixture", failure);
        }
    }

    private static int parseFailuresForSelfTest(AgentConversationData data) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("consecutiveParseFailures");
            field.setAccessible(true);
            return field.getInt(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect parse retry fixture", failure);
        }
    }

    private static ConversationTurnGate conversationTurnGateForSelfTest(AgentConversationData data) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("conversationTurnGate");
            field.setAccessible(true);
            return (ConversationTurnGate) field.get(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect conversation ticket fixture", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static Deque<Event.InfoMessage> deferredInfoQueueForSelfTest(AgentConversationData data) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("deferredInfoQueue");
            field.setAccessible(true);
            return (Deque<Event.InfoMessage>) field.get(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect deferred feedback fixture", failure);
        }
    }

    private static void expectResponseFailureWithoutEnvelopeLeakage() {
        JsonObject choices = JsonParser.parseString(
                "[{\"message\":{\"content\":null},\"secret\":\"raw-envelope-body\"}]").getAsJsonArray()
                .get(0).getAsJsonObject();
        try {
            Player2APIService.extractTextResponse(
                    Map.of("choices", JsonParser.parseString("[" + choices + "]")), AiTaskClass.DECISION);
            throw new AssertionError("expected a typed shape failure");
        } catch (Player2APIService.InvalidTextResponseException failure) {
            require(failure.getMessage().startsWith(Player2APIService.InvalidTextResponseException.SENTINEL),
                    "shape failure must expose only the stable sentinel");
            require(!failure.getMessage().contains("raw-envelope-body"),
                    "shape failure must not expose the response envelope");
        }
    }

    private static Map<String, JsonElement> responseMap(String choicesJson) {
        return Map.of("choices", JsonParser.parseString(choicesJson));
    }

    private static void expectResponseFailure(
            Map<String, JsonElement> response,
            Player2APIService.TextResponseFailure expected) {
        try {
            Player2APIService.extractTextResponse(response, AiTaskClass.SUMMARIZATION);
            throw new AssertionError("expected typed response failure " + expected);
        } catch (Player2APIService.InvalidTextResponseException failure) {
            require(failure.failure() == expected,
                    "typed response failure must distinguish " + expected + " from " + failure.failure());
        }
    }

    private static void previousPlayerMessageChecks() throws Exception {
        String previous = new Event.UserMessage("plant the cane", "Ari").getConversationHistoryString();
        String another = new Event.UserMessage("wait", "Ari2").getConversationHistoryString();
        String current = new Event.UserMessage("What did I say last?", "Ari").getConversationHistoryString();
        String label = "Previous message from the current player";
        Path dir = Files.createTempDirectory("playerengine-previous-player-");
        Path file = dir.resolve("conversation.jsonl");
        try {
            ConversationHistory history = new ConversationHistory("system", file);
            history.addUserMessage(previous, null);
            history.tryAddUserMessage("Info: planting failed", true, null);
            history.addUserMessage(another, null);
            for (int i = 0; i < 12; i++) history.addUserMessage("Info: state update " + i, null);
            history.addAssistantMessage("back again", responding(
                    "{\"items\":[{\"kind\":\"failure\",\"text\":\"concise memory\",\"sources\":[\"m1\"]},"
                            + "{\"kind\":\"failure\",\"text\":\"planting failed\",\"sources\":[\"m1\"]}]}"));
            awaitCompaction(history);
            ConversationHistory retry = new ConversationHistory("system", file);
            require(retry.getListJSON().size() == 17 && retry.getListJSON().equals(history.getListJSON())
                            && ConversationHistory.isTaggedSummaryFailure(retry.getListJSON().get(2)),
                    "one placeholder in a mixed summary must leave all raw history and failure metadata intact");

            retry.addAssistantMessage("retry", responding(validFailureSummaryResponse()));
            awaitCompaction(retry);
            ConversationHistory restored = new ConversationHistory("system", file);
            List<JsonObject> retained = restored.getListJSON();
            require(retained.size() == ConversationHistory.COMPACTION_TAIL_COUNT + 4
                            && ConversationHistory.isTaggedSummaryFailure(retained.get(1))
                            && previous.equals(retained.get(2).get("content").getAsString())
                            && another.equals(retained.get(3).get("content").getAsString()),
                    "reconnect must restore the failure summary, prior player lines and complete passive tail");

            restored.addSystemMessage(previous, null);
            restored.addAssistantMessage(previous, null);
            restored.addUserMessage("Info: " + previous, null);
            require(!wrappedMessages(restored).toString().contains(label),
                    "a passive note is not a player turn");
            restored.addUserMessage(current, null);
            List<JsonObject> raw = restored.getListJSON();
            List<JsonObject> wrapped = wrappedMessages(restored);
            String marked = wrapped.get(2).get("content").getAsString();
            require(marked.startsWith(label) && marked.endsWith(previous)
                            && wrapped.stream().filter(m -> m.get("content").getAsString().startsWith(label)).count() == 1
                            && current.equals(JsonParser.parseString(wrapped.get(wrapped.size() - 1)
                                    .get("content").getAsString()).getAsJsonObject().get("userMessage").getAsString()),
                    "only the same player's prior utterance is marked, separate from the current question");
            require(raw.equals(restored.getListJSON()) && !Files.readString(file).contains(label),
                    "prompt labels must never change durable or in-memory history");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }

        ConversationHistory pending = new ConversationHistory("system");
        pending.addUserMessage(previous, null);
        for (int i = 0; i < 40; i++) pending.addUserMessage("Info: passive " + i, null);
        pending.addUserMessage(another, null);
        require(pending.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY
                        && !wrappedMessages(pending).toString().contains(label),
                "bounded pending history must not substitute another player's utterance");
        pending.addUserMessage(new Event.UserMessage("continue", "Ari").getConversationHistoryString(), null);
        require(wrappedMessages(pending).get(1).get("content").getAsString().startsWith(label),
                "passive traffic must not crowd out the prior player turn");
    }

    private static List<JsonObject> wrappedMessages(ConversationHistory history) {
        ConversationHistory copy = history.copyThenWrapLatestWithStatus("world", "agent", null,
                Optional.empty(), Optional.empty());
        List<JsonObject> messages = new ArrayList<>();
        for (JsonElement entry : copy.getCappedMessages("history-self-test")) {
            require(!entry.getAsJsonObject().has(ConversationHistory.SUMMARY_FAILURE_FIELD),
                    "private failure provenance must not leak into the request");
            messages.add(entry.getAsJsonObject());
        }
        return messages;
    }

    private static void reloadRetryChecks() throws Exception {
        Path tempDir = Files.createTempDirectory("playerengine-summary-retry-");
        Path historyFile = tempDir.resolve("conversation.jsonl");
        try {
            ConversationHistory pending = new ConversationHistory("system", historyFile);
            for (int i = 0; i < 15; i++) {
                pending.addUserMessage("reload-source-" + i, null);
            }
            pending.addAssistantMessage("invalid summary trigger", responding(
                    "{\"items\":[{\"kind\":\"fact\",\"text\":\"I'm ready to help.\",\"sources\":[\"m1\"]}]}"));
            awaitCompaction(pending);
            require(pending.getListJSON().size() == 17,
                    "invalid response must persist the retry-pending raw candidate atomically");

            ConversationHistory reloaded = new ConversationHistory("system", historyFile);
            require(reloaded.getListJSON().size() == 17,
                    "retry-pending raw history must survive reload without a destructive trim");
            reloaded.addAssistantMessage("retry trigger", responding(validSummaryResponse()));
            awaitCompaction(reloaded);
            require(reloaded.getListJSON().size() == ConversationHistory.COMPACTION_TAIL_COUNT + 2,
                    "a later eligible addition must retry and commit valid compaction");

            ConversationHistory committed = new ConversationHistory("system", historyFile);
            require(committed.getListJSON().get(1).get("content").getAsString()
                            .startsWith(ConversationSummaryContract.SUMMARY_PREFIX),
                    "validated summary must survive the atomic persistence round trip");
        } finally {
            Files.deleteIfExists(historyFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private static void concurrentReceiptAndAuthorityChecks() throws Exception {
        Path directory = Files.createTempDirectory("playerengine-summary-concurrency-");
        Path receiptFile = directory.resolve("receipt.jsonl");
        Path reloadFile = directory.resolve("reload.jsonl");
        Path replacementFile = directory.resolve("replacement.jsonl");
        try {
            ConversationHistory history = new ConversationHistory("system", receiptFile);
            for (int i = 0; i < 15; i++) history.addUserMessage("receipt-source-" + i, null);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            UUID receipt = new UUID(41L, 1L);
            String feedback = AgentConversationData.recoveryFeedbackTemplate("deadline_expired");
            try {
                history.addAssistantMessage("durable raw trigger", responding(() -> {
                    entered.countDown();
                    await(release);
                    return validSummaryResponse();
                }));
                await(entered);
                require(Files.readString(receiptFile).contains("durable raw trigger"),
                        "raw admission must be durable before the asynchronous provider returns");
                require(history.appendSystemMessageOnce(receipt, feedback, null)
                                == ConversationHistory.AppendOnceResult.APPENDED,
                        "durable command feedback must append while a summary is in flight");
            } finally {
                release.countDown();
                awaitCompaction(history);
            }
            ConversationHistory reloaded = new ConversationHistory("system", receiptFile);
            require(reloaded.hasDeliveredRecoveryFeedbackReceipt(receipt),
                    "summary commit must retain concurrent destination receipt deduplication metadata");
            require(reloaded.getListJSON().stream().filter(value -> value.has("content")
                            && feedback.equals(value.get("content").getAsString())
                            && ConversationHistory.isTaggedSummaryFailure(value)).count() == 1,
                    "concurrent controlled failure feedback must survive the summary and reload exactly once");

            for (Path file : List.of(reloadFile, replacementFile)) {
                ConversationHistory original = new ConversationHistory("system", file);
                for (int i = 0; i < 15; i++) original.addUserMessage("stale-source-" + i, null);
                CountDownLatch staleEntered = new CountDownLatch(1);
                CountDownLatch staleRelease = new CountDownLatch(1);
                try {
                    original.addAssistantMessage("stale trigger", responding(() -> {
                        staleEntered.countDown();
                        await(staleRelease);
                        return validSummaryResponse();
                    }));
                    await(staleEntered);
                    ConversationHistory current;
                    if (file.equals(reloadFile)) {
                        original.reloadNow();
                        current = original;
                    } else {
                        current = new ConversationHistory("replacement system", file);
                    }
                    current.addUserMessage("post-lifecycle message", null);
                    current.saveNow();
                    List<JsonObject> currentBefore = current.getListJSON();
                    String diskBefore = Files.readString(file);
                    staleRelease.countDown();
                    awaitCompaction(original);
                    require(current.getListJSON().equals(currentBefore) && Files.readString(file).equals(diskBefore),
                            "a stale summary must never overwrite reloaded or replacement-authority memory/disk");
                } finally {
                    staleRelease.countDown();
                    awaitCompaction(original);
                }
            }
        } finally {
            Files.deleteIfExists(receiptFile);
            Files.deleteIfExists(reloadFile);
            Files.deleteIfExists(replacementFile);
            Files.deleteIfExists(directory);
        }
    }

    private static void authorityAndCorruptionChecks() throws Exception {
        Path tempDir = Files.createTempDirectory("playerengine-history-authority-");
        Path sharedFile = tempDir.resolve("shared.jsonl");
        Path corruptFile = tempDir.resolve("corrupt.jsonl");
        Path overCapFile = tempDir.resolve("over-cap.jsonl");
        try {
            int[] summaryCalls = {0};
            Player2APIService countingService = responding(() -> {
                summaryCalls[0]++;
                return validSummaryResponse();
            });

            ConversationHistory first = new ConversationHistory("system", sharedFile);
            first.saveNow();
            ConversationHistory second = new ConversationHistory("system", sharedFile);
            first.reloadNow();
            require(ConversationHistory.activeFor(sharedFile).orElseThrow() == second,
                    "a stale reload must leave the newer instance registered as path authority");
            require(first.reserveRecoveryFeedbackReceipt(new UUID(30L, 1L), 1_000L)
                            == ConversationHistory.ReceiptReservationResult.DURABILITY_FAILED,
                    "a stale reload must not reclaim authority or permit snapshot writes");
            require(second.reserveRecoveryFeedbackReceipt(new UUID(30L, 2L), 2_000L)
                            == ConversationHistory.ReceiptReservationResult.RESERVED,
                    "the current path authority must retain durable write access");
            for (int i = 0; i < ConversationHistory.MAX_HISTORY - 1; i++) {
                require(first.tryAddUserMessage("stale-pending-" + i, false, null)
                                == ConversationHistory.AdmissionResult.ADDED,
                        "the stale-authority fixture must reach the compaction threshold in memory");
            }
            List<JsonObject> staleBeforeAdmission = first.getListJSON();
            require(first.tryAddHistory(message("assistant", 300), true, countingService)
                            == ConversationHistory.AdmissionResult.DURABILITY_FAILED,
                    "stale assistant admission must fail before remote compaction");
            require(first.getListJSON().equals(staleBeforeAdmission),
                    "stale assistant admission must retain the authoritative raw history");
            require(summaryCalls[0] == 0,
                    "stale assistant admission must make zero SUMMARIZATION calls");

            Files.writeString(corruptFile,
                    "not-json\n{\"role\":\"system\",\"content\":\"readable\"}\n",
                    StandardCharsets.UTF_8);
            ConversationHistory corrupt = new ConversationHistory("system", corruptFile);
            require(corrupt.reserveRecoveryFeedbackReceipt(new UUID(30L, 3L), 3_000L)
                            == ConversationHistory.ReceiptReservationResult.DURABILITY_UNAVAILABLE,
                    "an uncertain persisted line must fail receipt durability closed");
            while (corrupt.getListJSON().size() < ConversationHistory.MAX_HISTORY) {
                require(corrupt.tryAddUserMessage(
                                "unhealthy-pending-" + corrupt.getListJSON().size(), false, null)
                                == ConversationHistory.AdmissionResult.ADDED,
                        "the metadata-unhealthy fixture must reach the compaction threshold in memory");
            }
            List<JsonObject> unhealthyBeforeAdmission = corrupt.getListJSON();
            require(corrupt.tryAddHistory(message("assistant", 301), true, countingService)
                            == ConversationHistory.AdmissionResult.DURABILITY_FAILED,
                    "metadata-unhealthy assistant admission must fail before remote compaction");
            require(corrupt.getListJSON().equals(unhealthyBeforeAdmission),
                    "metadata-unhealthy assistant admission must retain the authoritative raw history");
            require(summaryCalls[0] == 0,
                    "metadata-unhealthy assistant admission must make zero SUMMARIZATION calls");

            StringBuilder overCap = new StringBuilder(
                    "{\"role\":\"system\",\"content\":\"system\"}\n");
            for (int i = 0; i < 32; i++) {
                overCap.append("{\"role\":\"user\",\"content\":\"failure-")
                        .append(i)
                        .append("\",\"")
                        .append(ConversationHistory.SUMMARY_FAILURE_FIELD)
                        .append("\":true}\n");
            }
            Files.writeString(overCapFile, overCap, StandardCharsets.UTF_8);
            ConversationHistory overCapReload = new ConversationHistory("system", overCapFile);
            require(overCapReload.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                    "over-cap protected input must never become an over-32 model-visible history");
            require(overCapReload.reserveRecoveryFeedbackReceipt(new UUID(30L, 4L), 4_000L)
                            == ConversationHistory.ReceiptReservationResult.DURABILITY_UNAVAILABLE,
                    "unreconciled over-cap protected input must disable canonical durable rewrites");
            require(Files.readAllLines(overCapFile, StandardCharsets.UTF_8).size() == 33,
                    "fail-closed over-cap loading must leave the unreconciled source recoverable on disk");
        } finally {
            Files.deleteIfExists(sharedFile);
            Files.deleteIfExists(corruptFile);
            Files.deleteIfExists(overCapFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private static Player2APIService responding(String response) {
        return responding(() -> response);
    }

    private static Player2APIService responding(Supplier<String> response) {
        return new Player2APIService(null, "summary-self-test") {
            @Override
            Player2APIService captureBillingForBackgroundWork() {
                return this; // Controlled provider: never consult config, routing, or the network.
            }

            @Override
            public String completeConversationSummaryToString(ConversationHistory history) {
                return response.get();
            }
        };
    }

    private static void awaitCompaction(ConversationHistory history) {
        try {
            history.pendingCompactionCompletion().get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new AssertionError("bounded summary regression did not finish", failure);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            require(latch.await(5, TimeUnit.SECONDS), "bounded summary regression latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("summary regression interrupted", interrupted);
        }
    }

    private static String validSummaryResponse() {
        return "{\"items\":[{\"kind\":\"fact\",\"text\":\"The player is testing summary retention.\","
                + "\"sources\":[\"m1\"]}]}";
    }

    private static String validFailureSummaryResponse() {
        return "{\"items\":[{\"kind\":\"failure\",\"text\":\"The controlled operation failed.\","
                + "\"sources\":[\"m1\"]}]}";
    }

    private static void receiptPersistenceChecks() throws Exception {
        Path tempDir = Files.createTempDirectory("playerengine-recovery-receipts-");
        Path historyFile = tempDir.resolve("conversation.jsonl");
        Path legacyFile = tempDir.resolve("legacy-conversation.jsonl");
        UUID receiptId = new UUID(20L, 1L);
        String feedback = AgentConversationData.recoveryFeedbackTemplate("succeeded");
        String failedFeedback = AgentConversationData.recoveryFeedbackTemplate("deadline_expired");
        try {
            ConversationHistory live = new ConversationHistory("system", historyFile);
            require(live.appendSystemMessageOnce(receiptId, feedback, null)
                            == ConversationHistory.AppendOnceResult.APPENDED,
                    "first receipt append must commit");
            int sizeAfterAppend = live.getListJSON().size();
            require(live.appendSystemMessageOnce(receiptId, feedback, null)
                            == ConversationHistory.AppendOnceResult.ALREADY_PRESENT,
                    "duplicate receipt append must be idempotent");
            require(live.getListJSON().size() == sizeAfterAppend,
                    "duplicate receipt must not add a second logical history entry");
            require(live.appendSystemMessageOnce(new UUID(20L, 2L),
                            "debug output or an exception body must not enter recovery feedback", null)
                            == ConversationHistory.AppendOnceResult.INVALID_CONTROLLED_TEXT,
                    "recovery append must accept only the fixed controlled English templates");
            require(live.appendSystemMessageOnce(new UUID(20L, 4L), failedFeedback, null)
                            == ConversationHistory.AppendOnceResult.APPENDED,
                    "controlled non-success recovery feedback must append atomically");
            require(live.getListJSON().stream().anyMatch(message -> message.has("content")
                            && failedFeedback.equals(message.get("content").getAsString())
                            && ConversationHistory.isTaggedSummaryFailure(message)),
                    "non-success recovery feedback must persist private summary-failure provenance");
            require(live.getListJSON().stream().anyMatch(message -> message.has("content")
                            && feedback.equals(message.get("content").getAsString())
                            && !ConversationHistory.isTaggedSummaryFailure(message)),
                    "controlled recovery success must remain untagged");

            for (int i = 0; i < 40; i++) {
                live.addUserMessage("bounded-history-entry-" + i, null);
            }
            live.saveNow();
            require(live.getListJSON().size() == ConversationHistory.MAX_PENDING_HISTORY,
                    "retry-pending history must remain bounded with receipt metadata present");

            ConversationHistory reloaded = new ConversationHistory("reloaded-system", historyFile);
            require(reloaded.hasDeliveredRecoveryFeedbackReceipt(receiptId),
                    "receipt marker must survive compaction and reload");
            require(reloaded.getListJSON().stream().noneMatch(message -> message.has("_playerengine_internal")),
                    "receipt metadata must never enter model-visible history projection");
            require(reloaded.appendSystemMessageOnce(receiptId, feedback, null)
                            == ConversationHistory.AppendOnceResult.ALREADY_PRESENT,
                    "delivery-before-ack retry after reload must remain idempotent");
            require(reloaded.markRecoveryFeedbackReceiptTerminal(receiptId,
                            RecoveryFeedbackReceiptLedger.TerminalDisposition.ACKNOWLEDGED,
                            System.currentTimeMillis())
                            == ConversationHistory.ReceiptTerminalResult.MARKED_TERMINAL,
                    "durable acknowledgement must release marker protection");

            reloaded.clear();
            ConversationHistory afterClear = new ConversationHistory("after-clear-system", historyFile);
            require(afterClear.hasDeliveredRecoveryFeedbackReceipt(receiptId),
                    "conversation clear must not erase retained receipt evidence");

            Files.writeString(legacyFile,
                    "{\"role\":\"system\",\"content\":\"legacy-system\"}\n"
                            + "{\"role\":\"user\",\"content\":\"legacy-user\"}\n",
                    StandardCharsets.UTF_8);
            UUID migratedReceipt = new UUID(20L, 3L);
            ConversationHistory legacy = new ConversationHistory("current-system", legacyFile);
            require(legacy.appendSystemMessageOnce(migratedReceipt, feedback, null)
                            == ConversationHistory.AppendOnceResult.APPENDED,
                    "existing line history must migrate on first receipt append");
            ConversationHistory migrated = new ConversationHistory("current-system", legacyFile);
            require(migrated.hasDeliveredRecoveryFeedbackReceipt(migratedReceipt),
                    "migrated line history must reload its internal receipt marker");
            require(migrated.getListJSON().stream().noneMatch(message -> message.has("_playerengine_internal")),
                    "migrated metadata must remain outside model projection");
        } finally {
            Files.deleteIfExists(historyFile);
            Files.deleteIfExists(legacyFile);
            Files.deleteIfExists(tempDir);
        }
    }

    private static void receiptFaultWindowChecks() throws Exception {
        Path tempDir = Files.createTempDirectory("playerengine-recovery-receipt-faults-");
        Path beforeFile = tempDir.resolve("before-conversation.jsonl");
        Path afterFile = tempDir.resolve("after-conversation.jsonl");
        UUID beforeReceipt = new UUID(21L, 1L);
        UUID afterReceipt = new UUID(21L, 2L);
        String feedback = AgentConversationData.recoveryFeedbackTemplate("succeeded");
        try {
            ConversationHistory before = new ConversationHistory("system", beforeFile);
            require(before.reserveRecoveryFeedbackReceipt(beforeReceipt, 1_000L)
                            == ConversationHistory.ReceiptReservationResult.RESERVED,
                    "before-append fault fixture must reserve its stable receipt");
            UUID[] beforeObservedId = new UUID[1];
            RecoveryFaultInjector beforeFault = (hook, stableId) -> {
                if (hook == RecoveryFaultInjector.Hook.BEFORE_HISTORY_RECEIPT_APPEND
                        && beforeObservedId[0] == null) {
                    beforeObservedId[0] = stableId;
                    throw new RecoveryFaultInjector.InjectedFault(hook, stableId);
                }
            };
            require(before.appendSystemMessageOnce(beforeReceipt, feedback, null, beforeFault)
                            == ConversationHistory.AppendOnceResult.DURABILITY_FAILED,
                    "fault before atomic append must remain retryable");
            require(beforeReceipt.equals(beforeObservedId[0]),
                    "before-append hook must receive the stable completion receipt");
            require(!before.hasDeliveredRecoveryFeedbackReceipt(beforeReceipt),
                    "fault before atomic append must not claim delivery");
            require(countContent(before, feedback) == 0,
                    "fault before atomic append must not add model-visible feedback");

            ConversationHistory beforeReloaded = new ConversationHistory("system", beforeFile);
            require(beforeReloaded.appendSystemMessageOnce(beforeReceipt, feedback, null)
                            == ConversationHistory.AppendOnceResult.APPENDED,
                    "retry after before-append crash must append once");
            require(countContent(beforeReloaded, feedback) == 1,
                    "before-append retry must produce one logical model-history entry");

            ConversationHistory after = new ConversationHistory("system", afterFile);
            require(after.reserveRecoveryFeedbackReceipt(afterReceipt, 2_000L)
                            == ConversationHistory.ReceiptReservationResult.RESERVED,
                    "after-append fault fixture must reserve its stable receipt");
            UUID[] afterObservedId = new UUID[1];
            RecoveryFaultInjector afterFault = (hook, stableId) -> {
                if (hook == RecoveryFaultInjector.Hook.AFTER_HISTORY_RECEIPT_APPEND
                        && afterObservedId[0] == null) {
                    afterObservedId[0] = stableId;
                    throw new RecoveryFaultInjector.InjectedFault(hook, stableId);
                }
            };
            require(after.appendSystemMessageOnce(afterReceipt, feedback, null, afterFault)
                            == ConversationHistory.AppendOnceResult.DURABILITY_FAILED,
                    "fault after atomic append must expose retryable ambiguity");
            require(afterReceipt.equals(afterObservedId[0]),
                    "after-append hook must receive the stable completion receipt");
            require(after.hasDeliveredRecoveryFeedbackReceipt(afterReceipt),
                    "fault after atomic append must retain the authoritative delivered marker");
            require(countContent(after, feedback) == 1,
                    "fault after atomic append must publish one logical feedback entry");

            ConversationHistory afterReloaded = new ConversationHistory("system", afterFile);
            int sizeBeforeRetry = afterReloaded.getListJSON().size();
            require(afterReloaded.appendSystemMessageOnce(afterReceipt, feedback, null)
                            == ConversationHistory.AppendOnceResult.ALREADY_PRESENT,
                    "retry after delivery-before-ack crash must deduplicate at the destination");
            require(afterReloaded.getListJSON().size() == sizeBeforeRetry,
                    "deduplicated retry must not append a second history entry");
            require(countContent(afterReloaded, feedback) == 1,
                    "after-append retry must retain exactly one logical feedback entry");

            String persisted = Files.readString(afterFile, StandardCharsets.UTF_8);
            require(!persisted.contains("injected_after_history_receipt_append"),
                    "fault exception text must never enter persisted model history");
        } finally {
            Files.deleteIfExists(beforeFile);
            Files.deleteIfExists(afterFile);
            Files.deleteIfExists(tempDir);
        }
    }

    /** A saved message comes back exactly as saved: no reload-time content cap (Part 1a). */
    static void fullLengthReloadChecks() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-full-length-");
        Path file = dir.resolve("conversation.jsonl");
        Path legacyFile = dir.resolve("legacy.jsonl");
        try {
            String user = "u".repeat(1_990) + "END-USER-1";
            String assistant = "u".repeat(1_990) + "END-ASST-1";
            ConversationHistory history = new ConversationHistory("system", file);
            require(history.tryAddUserMessage(user, false, null) == ConversationHistory.AdmissionResult.ADDED,
                    "the 2,000-character user message must be admitted");
            history.addAssistantMessage(assistant, null);
            history.saveNow();
            ConversationHistory reloaded = new ConversationHistory("system", file);
            require(countContent(reloaded, user) == 1 && countContent(reloaded, assistant) == 1,
                    "2,000-character user and assistant messages must reload with exact content");

            String longContent = longContent("END-LONG-40K");
            JsonObject longRow = new JsonObject();
            longRow.addProperty("role", "user");
            longRow.addProperty("content", longContent);
            require(reloaded.tryAddHistory(longRow, false, null) == ConversationHistory.AdmissionResult.ADDED,
                    "general JSON admission must accept a valid 40,000-character row");
            reloaded.saveNow();
            ConversationHistory second = new ConversationHistory("system", file);
            require(countContent(second, longContent) == 1, "a 40,000-character row must survive the first reload");
            second.saveNow();
            ConversationHistory third = new ConversationHistory("system", file);
            require(countContent(third, longContent) == 1 && longContent.length() == 40_000,
                    "a 40,000-character row must survive save, reload, save and reload with its suffix");

            String legacyContent = longContent("END-LEGACY-40K");
            JsonObject legacySystem = new JsonObject();
            legacySystem.addProperty("role", "system");
            legacySystem.addProperty("content", "legacy-system");
            JsonObject legacyRow = new JsonObject();
            legacyRow.addProperty("role", "assistant");
            legacyRow.addProperty("content", legacyContent);
            Files.writeString(legacyFile, legacySystem + "\n" + legacyRow + "\n", StandardCharsets.UTF_8);
            ConversationHistory legacy = new ConversationHistory("system", legacyFile);
            require(countContent(legacy, legacyContent) == 1, "a directly persisted long row must reload exactly");
            legacy.saveNow();
            require(countContent(new ConversationHistory("system", legacyFile), legacyContent) == 1,
                    "a directly persisted long row must survive a save and a second reload");
        } finally {
            deleteTree(dir);
        }
    }

    /** Full-length memory never moves the outbound request limits (LogEgressGuard caps stay). */
    static void outboundRequestCapsChecks() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-outbound-caps-");
        Path file = dir.resolve("conversation.jsonl");
        try {
            String longContent = longContent("END-CAPS-40K");
            JsonObject longRow = new JsonObject();
            longRow.addProperty("role", "user");
            longRow.addProperty("content", longContent);
            ConversationHistory history = new ConversationHistory("system", file);
            require(history.tryAddHistory(longRow, false, null) == ConversationHistory.AdmissionResult.ADDED,
                    "the long caps fixture row must be admitted");
            for (int i = 0; i < 6; i++) {
                history.addUserMessage("caps-user-" + i + "-" + "x".repeat(3_000), null);
            }
            history.saveNow();
            ConversationHistory reloaded = new ConversationHistory("system", file);
            com.google.gson.JsonArray capped = reloaded.getCappedMessages("lifecycle self-test");
            int total = 0;
            for (JsonElement element : capped) {
                JsonObject row = element.getAsJsonObject();
                int length = row.has("content") ? row.get("content").getAsString().length() : 0;
                require(length <= 32_768, "every outbound message must stay at or below 32,768 characters");
                total += length;
            }
            require(total <= 24_576, "the outbound request must stay at or below 24,576 content characters");
            require(capped.size() <= 32, "the outbound request must stay at or below 32 messages");
            require(countContent(reloaded, longContent) == 1,
                    "building the capped request must not change the in-memory long row");
            reloaded.saveNow();
            require(countContent(new ConversationHistory("system", file), longContent) == 1,
                    "the saved row after a capped request must still equal the 40,000-character source");
        } finally {
            deleteTree(dir);
        }
    }

    /** Lifecycle flush: one checked save, fail-closed refusals as results, never an exception (Part 1b). */
    static void lifecycleFlushChecks() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-flush-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            ConversationHistory history = new ConversationHistory("system", file);
            for (int i = 1; i <= 3; i++) {
                require(history.tryAddUserMessage("flush-marker-" + i, false, null)
                                == ConversationHistory.AdmissionResult.ADDED,
                        "lifecycle fixture user messages must be admitted");
            }
            require(!Files.exists(file) || !Files.readString(file).contains("flush-marker-3"),
                    "three user messages alone must not reach disk before the lifecycle flush");
            require(ConversationHistory.flushForLifecycle(history, "server_stopping")
                            == ConversationHistory.SaveResult.SAVED,
                    "a healthy current-authority flush must report SAVED");
            List<String> reloaded = contents(new ConversationHistory("system", file));
            require(reloaded.indexOf("flush-marker-1") >= 0
                            && reloaded.indexOf("flush-marker-1") < reloaded.indexOf("flush-marker-2")
                            && reloaded.indexOf("flush-marker-2") < reloaded.indexOf("flush-marker-3"),
                    "a fresh instance must contain all three flushed turns in order");

            Path doubtFile = dir.resolve("doubt.jsonl");
            writeReceiptDoubtFile(doubtFile);
            ConversationHistory doubt = new ConversationHistory("system", doubtFile);
            doubt.addUserMessage("doubt-unsaved", null);
            byte[] doubtBefore = Files.readAllBytes(doubtFile);
            require(ConversationHistory.flushForLifecycle(doubt, "server_stopping")
                            == ConversationHistory.SaveResult.DURABILITY_DISABLED,
                    "receipt metadata in doubt must report DURABILITY_DISABLED");
            require(java.util.Arrays.equals(doubtBefore, Files.readAllBytes(doubtFile)),
                    "receipt metadata in doubt must leave the file bytes unchanged");

            Path staleFile = dir.resolve("stale.jsonl");
            ConversationHistory stale = new ConversationHistory("system", staleFile);
            ConversationHistory newer = new ConversationHistory("system", staleFile);
            newer.addUserMessage("newer-authority", null);
            newer.saveNow();
            stale.addUserMessage("stale-unsaved", null);
            byte[] staleBefore = Files.readAllBytes(staleFile);
            require(ConversationHistory.flushForLifecycle(stale, "server_stopping")
                            == ConversationHistory.SaveResult.STALE_AUTHORITY,
                    "an older instance on the same path must report STALE_AUTHORITY");
            require(java.util.Arrays.equals(staleBefore, Files.readAllBytes(staleFile)),
                    "a stale-authority flush must leave the newer file bytes unchanged");

            Path parentIsFile = dir.resolve("not-a-directory");
            Files.writeString(parentIsFile, "x", StandardCharsets.UTF_8);
            ConversationHistory unwritable = new ConversationHistory("system", parentIsFile.resolve("conversation.jsonl"));
            unwritable.addUserMessage("cannot-write", null);
            require(ConversationHistory.flushForLifecycle(unwritable, "server_stopping")
                            == ConversationHistory.SaveResult.WRITE_FAILED,
                    "a write failure must be reported as WRITE_FAILED without an exception");

            require(ConversationHistory.flushForLifecycle(null, "x") == ConversationHistory.SaveResult.NO_HISTORY,
                    "a null history must report NO_HISTORY");
            require(ConversationHistory.flushForLifecycle(new ConversationHistory("system"), "x")
                            == ConversationHistory.SaveResult.NO_FILE,
                    "an in-memory history must report NO_FILE");

            lifecycleCloseFencesStartedCompaction(dir.resolve("compaction.jsonl"));
        } finally {
            deleteTree(dir);
        }
    }

    /** An already-started summary cannot commit after the lifecycle close (existing generation fence). */
    private static void lifecycleCloseFencesStartedCompaction(Path file) throws Exception {
        ConversationHistory history = new ConversationHistory("system", file);
        for (int i = 0; i < 15; i++) history.addUserMessage("compaction-source-" + i, null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Player2APIService blocked = responding(() -> {
            entered.countDown();
            await(release);
            return validSummaryResponse();
        });
        try {
            history.addAssistantMessage("compaction-trigger", blocked);
            await(entered);
            require(ConversationHistory.flushForLifecycle(history, "controller_unregistered")
                            == ConversationHistory.SaveResult.SAVED,
                    "the lifecycle flush must not wait for an in-flight summary");
        } finally {
            release.countDown();
            awaitCompaction(history);
        }
        byte[] afterClose = Files.readAllBytes(file);
        List<JsonObject> memoryAfterClose = history.getListJSON();
        require(java.util.Arrays.equals(afterClose, Files.readAllBytes(file))
                        && Files.readString(file).contains("compaction-trigger"),
                "a summary finishing after the close must not rewrite the flushed file");
        require(history.getListJSON().equals(memoryAfterClose)
                        && history.getListJSON().stream().noneMatch(ConversationHistory::isTaggedSummaryFailure)
                        && countContent(history, "compaction-source-0") == 1,
                "a summary finishing after the close must not replace the raw history");
    }

    /** 1d: first close wins, the write block at the fence, and a deleted folder that stays absent. */
    static void lifecycleCloseResultChecks() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-close-");
        try {
            ConversationHistory savedFirst = new ConversationHistory("system", dir.resolve("saved.jsonl"));
            savedFirst.addUserMessage("saved-first", null);
            require(ConversationHistory.flushForLifecycle(savedFirst, "controller_unregistered")
                            == ConversationHistory.SaveResult.SAVED, "first preserving close must save");
            require(ConversationHistory.closeWithoutSaveForLifecycle(savedFirst, "discard")
                            == ConversationHistory.SaveResult.SAVED
                            && savedFirst.saveNowChecked() == ConversationHistory.SaveResult.SAVED,
                    "a later skip must not downgrade a cached SAVED");

            Path skippedFile = dir.resolve("skipped.jsonl");
            ConversationHistory skippedFirst = new ConversationHistory("system", skippedFile);
            skippedFirst.addUserMessage("canonical", null);
            skippedFirst.saveNow();
            skippedFirst.addUserMessage("unsaved-tail", null);
            byte[] skippedBefore = Files.readAllBytes(skippedFile);
            require(ConversationHistory.closeWithoutSaveForLifecycle(skippedFirst, "discard")
                            == ConversationHistory.SaveResult.SKIPPED, "a non-persisting close must report SKIPPED");
            require(ConversationHistory.flushForLifecycle(skippedFirst, "server_stopping")
                            == ConversationHistory.SaveResult.SKIPPED
                            && skippedFirst.saveNowChecked() == ConversationHistory.SaveResult.SKIPPED,
                    "a later preserving close must not upgrade SKIPPED");
            skippedFirst.saveNow();
            require(java.util.Arrays.equals(skippedBefore, Files.readAllBytes(skippedFile)),
                    "later void saves on a skipped history must make zero writes");

            Path failedFile = dir.resolve("failed.jsonl");
            writeReceiptDoubtFile(failedFile);
            ConversationHistory failedFirst = new ConversationHistory("system", failedFile);
            require(ConversationHistory.flushForLifecycle(failedFirst, "controller_unregistered")
                            == ConversationHistory.SaveResult.DURABILITY_DISABLED
                            && ConversationHistory.flushForLifecycle(failedFirst, "server_stopping")
                            == ConversationHistory.SaveResult.DURABILITY_DISABLED
                            && ConversationHistory.closeWithoutSaveForLifecycle(failedFirst, "discard")
                            == ConversationHistory.SaveResult.DURABILITY_DISABLED,
                    "a failed first close keeps its cached result for every later close");

            // Orphan body that is still the path authority: appends after the fence reach no save boundary.
            Path orphanFile = dir.resolve("orphan.jsonl");
            ConversationHistory orphan = new ConversationHistory("system", orphanFile);
            orphan.addUserMessage("canonical-orphan", null);
            orphan.saveNow();
            byte[] orphanBefore = Files.readAllBytes(orphanFile);
            require(ConversationHistory.closeWithoutSaveForLifecycle(orphan, "discard")
                    == ConversationHistory.SaveResult.SKIPPED, "orphan skip-save must report SKIPPED");
            for (int i = 0; i < 10; i++) {
                orphan.addUserMessage("after-fence-user-" + i, null);
                orphan.addAssistantMessage("after-fence-assistant-" + i, null);
            }
            orphan.clear();
            require(java.util.Arrays.equals(orphanBefore, Files.readAllBytes(orphanFile)),
                    "appends on the eighth-entry and pending-window boundaries after the fence must not write");

            Path characterFolder = dir.resolve("character-folder");
            ConversationHistory deleted = new ConversationHistory("system", characterFolder.resolve("conversation.jsonl"));
            deleted.addUserMessage("before-delete", null);
            deleted.saveNow();
            require(ConversationHistory.closeWithoutSaveForLifecycle(deleted, "discard")
                    == ConversationHistory.SaveResult.SKIPPED, "deletion discard must report SKIPPED");
            deleteTree(characterFolder);
            deleted.saveNow();
            deleted.saveNowChecked();
            ConversationHistory.flushForLifecycle(deleted, "server_stopping");
            for (int i = 0; i < 9; i++) deleted.addAssistantMessage("late-" + i, null);
            deleted.clear();
            require(!Files.exists(characterFolder), "a deleted character folder must never be recreated");
        } finally {
            deleteTree(dir);
        }
    }

    private static void writeReceiptDoubtFile(Path file) throws Exception {
        // Two private metadata lines: the receipt ledger is in doubt, so every durable write fails closed.
        Files.writeString(file,
                "{\"_playerengine_internal\":{\"v\":1}}\n{\"_playerengine_internal\":{\"v\":1}}\n"
                        + "{\"role\":\"system\",\"content\":\"system\"}\n{\"role\":\"user\",\"content\":\"doubt-seed\"}\n",
                StandardCharsets.UTF_8);
    }

    private static String longContent(String suffix) {
        return "L".repeat(40_000 - suffix.length()) + suffix;
    }

    private static List<String> contents(ConversationHistory history) {
        List<String> out = new ArrayList<>();
        for (JsonObject row : history.getListJSON()) {
            if (row.has("content")) out.add(row.get("content").getAsString());
        }
        return out;
    }

    static void deleteTree(Path root) throws java.io.IOException {
        if (root == null || !Files.exists(root)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static long countContent(ConversationHistory history, String expected) {
        return history.getListJSON().stream()
                .filter(message -> message.has("content"))
                .filter(message -> expected.equals(message.get("content").getAsString()))
                .count();
    }

    private static JsonObject message(String role, int seq) {
        JsonObject out = new JsonObject();
        out.addProperty("role", role);
        out.addProperty("content", "message-" + seq);
        out.addProperty("seq", seq);
        return out;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
