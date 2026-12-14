package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.commands.LocateStorageCommand;
import com.player2.playerengine.commands.LocateWaypointsCommand;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.elliegps.WaypointReportFormatter;
import com.player2.playerengine.commands.ScanStorageCommand;
import com.player2.playerengine.commands.WithdrawFromStorageCommand;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.player2api.routing.Player2Feature;
import com.player2.playerengine.player2api.utils.LlmJsonParseException;
import com.player2.playerengine.retrieval.RagDeepSearchCommands;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolDocument;
import com.player2.playerengine.schematics.SchematicLookupEpisode;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Detached checks for emergency stop parsing, stale-turn invalidation, and retry-loop breaking. */
public final class ConversationControlSelfTest {
    private static final UUID CALLBACK_FIXTURE_UUID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private ConversationControlSelfTest() {}

    public static void runAll() {
        strictOwnerStopPhrases();
        staleTurnsAreInvalidated();
        commandCompletionCallbacksRespectCancellationFence();
        automaticRecoveryCompletionSurvivesOrdinaryChat();
        informationalCommandResultUsesOneOriginTurn();
        parseRetryCarryIsConsumedOnceAndKeepsTaskFeature();
        parseRetryCarryIsClearedByOperatorStop();
        parseRetryCarryIsClearedByPlayerMessageDuringRecovery();
        parseRetryGiveUpSetsNoCarry();
        callbackDrivenLlmFollowUpUsesAuthorizedHandoff();
        cancelledLlmRequestCannotHoldOrReleaseReplacementBucket();
        retiredWorkerQuarantineIsBounded();
        queuedCancellationCannotStartDuringShutdown();
        identicalCommandFailuresStopAfterTwo();
        nonTaskFinishesPreserveFailureHistory();
        schematicFailureDiscriminatorsRemainPrivate();
        schematicAutomaticNoCommandRecoveryContracts();
        modelCommandReceiptLedgerAndPromptContracts();
        userMessageMetadataSurvivesCleaning();
    }

    private static void modelCommandReceiptLedgerAndPromptContracts() {
        ModelCommandReceiptLedger ledger = new ModelCommandReceiptLedger();
        String firstCommand = "@get iron_sword 1";
        Object firstWork = new Object();
        ModelCommandReceiptLedger.Claim first = ledger.tryClaim(firstCommand, null, false);
        require(first != null && first.phase() == ModelCommandReceiptLedger.Phase.DISPATCHING,
                "first model command must claim a dispatching receipt");
        require(ledger.bindRunning(first, firstWork, true),
                "accepted command must bind to its exact running tracked work");
        require(ledger.tryClaim(firstCommand, firstWork, true) == null,
                "same exact model command must be suppressed while its tracked work is active");
        ModelCommandReceiptLedger.Claim unrelated = ledger.tryClaim(firstCommand, new Object(), true);
        require(unrelated != null && unrelated.token() != first.token(),
                "same command must be admitted when foreground work belongs to a different tracked identity");
        require(ledger.bindRunning(unrelated, new Object(), true),
                "unrelated-identity admission must bind its own tracked work");

        ModelCommandReceiptLedger.Claim retry = ledger.tryClaim(firstCommand, null, false);
        require(retry != null && retry.token() != first.token(),
                "same command must be admitted again when the previous work is inactive");
        Object replacementWork = new Object();
        require(ledger.bindRunning(retry, replacementWork, true),
                "retry receipt must bind its own tracked work");

        ModelCommandReceiptLedger.Claim replacement = ledger.tryClaim("@get iron_pickaxe 1", replacementWork, true);
        require(replacement != null && replacement.token() != retry.token(),
                "a different model command must explicitly replace active work");
        require(ledger.bindRunning(replacement, new Object(), true),
                "replacement command must bind independently");
        require(!ledger.release(retry), "stale old callback must not clear a replacement receipt");
        require(ledger.currentForSelfTest() != null
                        && ledger.currentForSelfTest().token() == replacement.token(),
                "replacement receipt must remain authoritative after stale release");
        require(ledger.release(replacement), "current terminal callback must release its own receipt");
        require(ledger.currentForSelfTest() == null, "current release must clear ledger ownership");

        ModelCommandReceiptLedger identityLedger = new ModelCommandReceiptLedger();
        Object oldTrackedWork = new Object();
        ModelCommandReceiptLedger.Claim overlay =
                identityLedger.tryClaim("@bodylang nod_head", oldTrackedWork, true);
        require(!identityLedger.bindNewRunning(overlay, oldTrackedWork, oldTrackedWork, true),
                "an untracked overlay must not borrow the pre-existing tracked execution");
        require(identityLedger.currentForSelfTest() == null,
                "pre/post-identical work must clear the unowned dispatch receipt");

        Object newTrackedWork = new Object();
        ModelCommandReceiptLedger.Claim tracked =
                identityLedger.tryClaim("@get wooden_sword 1", oldTrackedWork, true);
        require(identityLedger.bindNewRunning(tracked, oldTrackedWork, newTrackedWork, true),
                "a newly produced tracked execution must bind to its dispatch receipt");
        require(identityLedger.release(tracked), "new tracked work must release its own receipt");

        ModelCommandReceiptLedger.Claim synchronous =
                identityLedger.tryClaim("@locate_storage", null, false);
        require(identityLedger.release(synchronous), "synchronous terminal route must release inline");
        require(!identityLedger.bindNewRunning(synchronous, null, new Object(), true),
                "finally binding must not revive a synchronously released receipt");
        require(identityLedger.currentForSelfTest() == null,
                "synchronous release must leave no model-command ownership");

        require(ModelCommandReceiptLedger.isStopCommand("@stop", "@"),
                "operator stop must be encoded as a safety bypass");
        require(!ModelCommandReceiptLedger.isStopCommand("@stop now", "@"),
                "stop bypass must not over-normalize other command text");

        require(RagDeepSearchCommands.promptCommandFieldInstructions()
                        .contains(RagDeepSearchCommands.SAME_RUNNING_COMMAND_INSTRUCTION),
                "deep-search command policy must let an already-running identical action continue");
        require(RagDeepSearchCommands.promptCommandFieldInstructionsDefault()
                        .contains(RagDeepSearchCommands.SAME_RUNNING_COMMAND_INSTRUCTION),
                "default command policy must let an already-running identical action continue");

        require(LocateStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE.contains("do not infer a tier"),
                "direct storage guidance must reject guessed material tiers");
        require(LocateStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE.contains("exact registry"),
                "direct storage guidance must require live exact registry IDs");
        require(LocateStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE.contains("does not mean the"),
                "direct storage guidance must not equate an absent ID with an empty container");
        assertStorageDescriptionGuidance();
        require(WithdrawFromStorageCommand.INSUFFICIENT_ITEMS_RECOVERY_INSTRUCTION
                        .contains("explicitly asked"),
                "insufficient-item recovery must forbid unrequested substitutes");
        require(WithdrawFromStorageCommand.INSUFFICIENT_ITEMS_RECOVERY_INSTRUCTION.length() <= 230,
                "insufficient-item recovery must stay bounded before command-failure capping");
        String longBaseFailure = "insufficient_items: requested registry item unavailable; ".repeat(20);
        String composedFailure = WithdrawFromStorageCommand.modelFailureText(longBaseFailure, true);
        String finalBoundedFailure = RepeatedCommandFailureGuard.boundedFailureReason(composedFailure);
        require(finalBoundedFailure.length() <= RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS,
                "composed insufficient-item feedback must fit the final model-failure cap");
        require(finalBoundedFailure.endsWith(
                        WithdrawFromStorageCommand.INSUFFICIENT_ITEMS_RECOVERY_INSTRUCTION),
                "final bounded feedback must preserve the complete no-substitute recovery suffix");
        require(WithdrawFromStorageCommand.modelFailureText(longBaseFailure, false).equals(longBaseFailure),
                "non-insufficient failure text must remain unchanged");
        for (String id : new String[] {"locate_storage", "scan_storage", "withdraw_from_storage"}) {
            ToolDocument document = SeedToolMetadata.byId(id);
            require(document != null, "storage seed metadata must include " + id);
            require(document.whenToUse().contains("do not infer a tier"),
                    id + " seed metadata must preserve exact-ID guidance");
            require(document.whenToUse().contains("does not mean the container is empty"),
                    id + " seed metadata must preserve non-empty-container guidance");
        }
        require(SeedToolMetadata.byId("withdraw_from_storage").whenToUse()
                        .contains(WithdrawFromStorageCommand.INSUFFICIENT_ITEMS_RECOVERY_INSTRUCTION),
                "withdraw seed metadata must preserve insufficient-item recovery guidance");
    }

    private static void assertStorageDescriptionGuidance() {
        try {
            require(new LocateStorageCommand().getDescription()
                            .contains(LocateStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE),
                    "locate_storage description must include exact-ID guidance");
            require(new ScanStorageCommand().getDescription()
                            .contains(ScanStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE),
                    "scan_storage description must include exact-ID guidance");
            require(new WithdrawFromStorageCommand().getDescription()
                            .contains(WithdrawFromStorageCommand.MODEL_STORAGE_ITEM_GUIDANCE),
                    "withdraw_from_storage description must include exact-ID guidance");
        } catch (CommandException exception) {
            throw new AssertionError("storage command descriptions must be constructible", exception);
        }
    }

    private static void strictOwnerStopPhrases() {
        Character ellie = new Character("character-id", "Ellie the Adventurer", "Ellie",
                null, null, null, new String[0]);
        require(OwnerStopIntent.matches("stop ellie", ellie), "reported trailing-name stop form must match");
        require(OwnerStopIntent.matches("Ellie, stop", ellie), "reported leading-name stop form must match");
        require(OwnerStopIntent.matches("@Ellie: stop", ellie), "explicit addressed stop must match");
        require(!OwnerStopIntent.matches("Ellie don't stop", ellie), "negated stop must not match");
        require(!OwnerStopIntent.matches("Ellie stop planting", ellie), "extra action text must not match");
        require(!OwnerStopIntent.matches("stop", ellie), "unnamed stop must remain on the normal range gate");

        require(OwnerStopTargetResolution.resolve(java.util.List.of("same", "same")).kind()
                        == OwnerStopTargetResolution.Kind.UNIQUE,
                "duplicate controllers for one stable character must resolve as one stop target");
        require(OwnerStopTargetResolution.resolve(java.util.List.of("first", "second")).kind()
                        == OwnerStopTargetResolution.Kind.AMBIGUOUS,
                "distinct stable characters sharing a name must remain ambiguous");
    }

    private static void staleTurnsAreInvalidated() {
        ConversationTurnGate gate = new ConversationTurnGate();
        long beforeStop = gate.issueTicket();
        require(gate.accepts(beforeStop), "fresh model turn ticket must be current");
        long callbackBeforeOrdinaryTurn = gate.captureCancellationWatermark();
        long ordinaryReplacement = gate.issueTicket();
        require(gate.accepts(ordinaryReplacement), "ordinary replacement ticket must be current");
        require(gate.acceptsCancellationWatermark(callbackBeforeOrdinaryTurn),
                "ordinary new turns must not stale a still-running command callback");
        gate.invalidate();
        require(!gate.accepts(beforeStop), "pre-stop model turn must become stale");
        require(gate.acceptsCancellationWatermark(callbackBeforeOrdinaryTurn),
                "model-response replacement must not stale a still-running command callback");
        gate.invalidateCommandCallbacks();
        require(!gate.acceptsCancellationWatermark(callbackBeforeOrdinaryTurn),
                "cancellation must stale command callbacks captured before it");
        long afterStop = gate.issueTicket();
        require(gate.accepts(afterStop), "post-stop model turn ticket must be current");
        require(!gate.accepts(beforeStop), "a new turn must not revive a pre-stop ticket");
        long replacement = gate.issueTicket();
        require(!gate.accepts(afterStop) && gate.accepts(replacement),
                "a replacement request must supersede every older callback ticket");
    }

    private static void commandCompletionCallbacksRespectCancellationFence() {
        AgentConversationData data = detachedCallbackFixture();
        Consumer<AgentSideEffects.CommandExecutionStopReason> delayedError =
                data.captureCommandExecutionCallback();
        Consumer<AgentSideEffects.CommandExecutionStopReason> delayedFinished =
                data.captureCommandExecutionCallback();
        Consumer<AgentSideEffects.CommandExecutionStopReason> delayedDurable =
                data.captureCommandExecutionCallback();

        require(data.cancelPendingModelActionsForOperatorStop() == false,
                "callback fence fixture must not report an active HTTP request");
        delayedError.accept(new AgentSideEffects.CommandExecutionStopReason.Error(
                "@build", "late failure"));
        delayedFinished.accept(new AgentSideEffects.CommandExecutionStopReason.Finished(
                "@build", "late completion"));
        delayedDurable.accept(new AgentSideEffects.CommandExecutionStopReason.DurablyReported(
                "@build", true));
        require(dispatchableEventCount(data) == 0,
                "delayed error, finished, and durable callbacks captured before stop must not mutate feedback");

        Consumer<AgentSideEffects.CommandExecutionStopReason> postStop =
                data.captureCommandExecutionCallback();
        postStop.accept(new AgentSideEffects.CommandExecutionStopReason.Error(
                "@build", "post-stop failure"));
        postStop.accept(new AgentSideEffects.CommandExecutionStopReason.Finished(
                "@build", "duplicate completion"));
        require(dispatchableEventCount(data) == 1,
                "a post-stop callback must work normally and remain one-shot");

        data.resetForClear();
        Consumer<AgentSideEffects.CommandExecutionStopReason> beforeOrdinaryChat =
                data.captureCommandExecutionCallback();
        data.onEvent(new Event.UserMessage("continue the current request", "owner"));
        beforeOrdinaryChat.accept(new AgentSideEffects.CommandExecutionStopReason.Finished(
                "@build", "completion survived an intervening chat"));
        require(dispatchableEventCount(data) == 2,
                "an intervening ordinary chat must not invalidate its running command completion");
    }

    private static void automaticRecoveryCompletionSurvivesOrdinaryChat() {
        AgentConversationData data = detachedCallbackFixture();
        setActiveTurnOriginForSelfTest(data,
                new AgentConversationData.DispatchOrigin(true, "owner", true));
        Consumer<AgentSideEffects.CommandExecutionStopReason> delayedError =
                data.captureCommandExecutionCallback();
        Consumer<AgentSideEffects.CommandExecutionStopReason> delayedFinished =
                data.captureCommandExecutionCallback();

        data.onEvent(new Event.UserMessage("replace recovery with this request", "owner"));
        delayedError.accept(new AgentSideEffects.CommandExecutionStopReason.Error(
                "@build", "recovery failure"));
        delayedFinished.accept(new AgentSideEffects.CommandExecutionStopReason.Finished(
                "@build", "recovery completion"));
        require(dispatchableEventCount(data) == 3,
                "ordinary chat must cancel the recovery model turn but preserve its live command callbacks");
    }

    private static void informationalCommandResultUsesOneOriginTurn() {
        AgentConversationData data = detachedCallbackFixture();
        setActiveTurnOriginForSelfTest(data,
                new AgentConversationData.DispatchOrigin(true, "owner", false));
        Consumer<AgentSideEffects.CommandExecutionStopReason> completion =
                data.captureCommandExecutionCallback();
        String hit = "Unfinished enchanting station at (24,69,71).";
        try {
            // Bypass world search only: exercise the live command's terminal result producer and
            // Command.run note wiring, not a manually constructed combined feedback message.
            LocateWaypointsCommand lookup = new LocateWaypointsCommand() {
                @Override protected void call(PlayerEngineController mod, ArgParser parser) {
                    finishSearchResults(List.of(hit), true);
                    finishSearchResults(List.of(hit), true);
                }
            };
            lookup.run(null, "", () -> completion.accept(
                            new AgentSideEffects.CommandExecutionStopReason.Finished("@locate_waypoints", null)),
                    failure -> { throw new AssertionError("waypoint result failed", failure); },
                    note -> completion.accept(
                            new AgentSideEffects.CommandExecutionStopReason.Finished("@locate_waypoints", note)));
        } catch (CommandException failure) {
            throw new AssertionError("unable to create waypoint completion fixture", failure);
        }
        Deque<Event> queued = dispatchableEvents(data);
        require(queued.size() == 1 && queued.peekFirst() instanceof Event.InfoMessage,
                "waypoint result and terminal completion must produce exactly one response trigger");
        Event.InfoMessage info = (Event.InfoMessage) queued.peekFirst();
        require(info.dispatchOriginTagged() && "owner".equals(info.dispatchOriginUsername())
                        && info.message().contains("Result: " + WaypointReportFormatter.searchFallbackModel())
                        && info.message().contains(hit),
                "one completion must preserve the lookup result, degradation detail, and frozen payer origin");
        Event.UserMessage laterRequest = new Event.UserMessage("a different request", "visitor");
        AgentConversationData.DispatchSlice selected =
                AgentConversationData.selectDispatchSlice(List.of(info, laterRequest), "visitor");
        require(selected.count() == 1 && selected.commandFeedback()
                        && "owner".equals(selected.originUsername())
                        && "owner".equals(selected.relayInitiator()),
                "the combined result must not absorb or rebill a later user's request");
        data.onEvent(laterRequest);
        require(queued.size() == 1 && queued.peekFirst() == laterRequest,
                "ordinary chat must replace queued automatic feedback instead of resurrecting its reply");
    }

    private static final String COMMAND_FEEDBACK =
            "Command feedback: @build finished running. What shall we do next?";
    private static final String PARSE_FAILURE = LlmJsonParseException.SENTINEL + ": model reply was not valid JSON";

    /**
     * Production transitions only: beginTurn() -> handleModelErrorForTurn(parse failure) sets the carry; the next
     * beginTurn() takes the retry batch (batched with another non-player note) as Doing Tasks and clears the carry;
     * a later user turn is Chat and Personality with no carry.
     */
    private static void parseRetryCarryIsConsumedOnceAndKeepsTaskFeature() {
        AgentConversationData data = detachedCallbackFixture();
        Deque<Event> queue = dispatchableEvents(data);
        List<String> playerNotes = new ArrayList<>();
        data.onEvent(Event.InfoMessage.originTagged(COMMAND_FEEDBACK, "owner"));

        AgentConversationData.TurnStart feedbackTurn = data.beginTurn();
        require(feedbackTurn != null && feedbackTurn.origin().commandFeedback()
                        && feedbackTurn.origin().feature() == Player2Feature.DOING_TASKS,
                "a command-feedback turn must be Doing Tasks");
        require(data.beginTurn() == null, "a second turn must not start while one is processing");

        data.handleModelErrorForTurn(feedbackTurn.ticket(), feedbackTurn.origin(), PARSE_FAILURE, playerNotes::add);
        require(queue.size() == 1 && queue.peekFirst() instanceof Event.InfoMessage retry
                        && AgentConversationData.PARSE_RETRY_MESSAGE.equals(retry.message())
                        && !retry.dispatchOriginTagged(),
                "a parse failure within the cap must enqueue exactly one untagged retry note");
        AgentConversationData.ParseRetryCarry carry = data.pendingParseRetryForSelfTest();
        require(carry != null && carry.retryEvent() == queue.peekFirst()
                        && carry.feature() == Player2Feature.DOING_TASKS,
                "the retry must be remembered with the failed turn's feature");
        require(playerNotes.equals(List.of("callback-fixture had trouble understanding that — let me try again.")),
                "the player notification must be unchanged");
        require(parseFailureCount(data) == 1, "the parse-retry counter must count this failure");
        require(!processing(data), "the error path must release processing");

        // Another non-player note queued after the retry is batched with it and must not break the carry.
        data.onEvent(new Event.InfoMessage("Note: the chest was already labelled."));
        AgentConversationData.TurnStart retryTurn = data.beginTurn();
        require(retryTurn != null && retryTurn.events().size() == 2
                        && retryTurn.events().contains(carry.retryEvent()),
                "the retry and the other note must be one batch");
        require(retryTurn.origin().feature() == Player2Feature.DOING_TASKS,
                "the retry batch of a task turn must stay Doing Tasks");
        require(data.pendingParseRetryForSelfTest() == null && retryTurn.consumedCarry() == carry,
                "taking the batch must consume the carry exactly once");

        data.handleModelErrorForTurn(retryTurn.ticket(), retryTurn.origin(), "ordinary transport error",
                playerNotes::add);
        require(!processing(data) && parseFailureCount(data) == 0,
                "an ordinary error must release the turn and reset the parse counter");
        data.onEvent(new Event.UserMessage("what are you doing?", "owner"));
        AgentConversationData.TurnStart chatTurn = data.beginTurn();
        require(chatTurn != null && chatTurn.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY
                        && chatTurn.consumedCarry() == null && data.pendingParseRetryForSelfTest() == null,
                "a later player turn must get its own feature and no carry");
        data.handleModelErrorForTurn(chatTurn.ticket(), chatTurn.origin(), "done", ignored -> { });
    }

    private static void parseRetryCarryIsClearedByOperatorStop() {
        AgentConversationData data = detachedCallbackFixture();
        Deque<Event> queue = dispatchableEvents(data);
        data.onEvent(Event.InfoMessage.originTagged(COMMAND_FEEDBACK, "owner"));
        AgentConversationData.TurnStart turn = data.beginTurn();
        data.handleModelErrorForTurn(turn.ticket(), turn.origin(), PARSE_FAILURE, ignored -> { });
        require(data.pendingParseRetryForSelfTest() != null, "fixture must start with a carry");

        data.cancelPendingModelActionsForOperatorStop();
        require(data.pendingParseRetryForSelfTest() == null, "an operator stop must clear the carry");
        require(!data.recordParseRetry(turn.ticket(), turn.origin()) && queue.isEmpty()
                        && data.pendingParseRetryForSelfTest() == null,
                "a stale ticket must neither enqueue a retry nor restore the carry");
    }

    private static void parseRetryCarryIsClearedByPlayerMessageDuringRecovery() {
        // Active automatic (command-feedback) recovery turn: a new player message cancels it and the carry.
        AgentConversationData recovery = detachedCallbackFixture();
        Deque<Event> recoveryQueue = dispatchableEvents(recovery);
        recovery.onEvent(Event.InfoMessage.originTagged(COMMAND_FEEDBACK, "owner"));
        AgentConversationData.TurnStart recoveryTurn = recovery.beginTurn();
        require(recovery.activeTurnIsAutomaticRecovery(), "fixture turn must be an automatic recovery");
        require(recovery.recordParseRetry(recoveryTurn.ticket(), recoveryTurn.origin())
                        && recovery.pendingParseRetryForSelfTest() != null,
                "a current ticket must set the carry");
        recovery.onEvent(new Event.UserMessage("never mind, come here", "owner"));
        require(recovery.pendingParseRetryForSelfTest() == null,
                "a player message during automatic recovery must clear the carry");
        require(!recovery.recordParseRetry(recoveryTurn.ticket(), recoveryTurn.origin())
                        && recovery.pendingParseRetryForSelfTest() == null,
                "the cancelled recovery's stale ticket must not restore the carry");
        AgentConversationData.TurnStart next = recovery.beginTurn();
        require(next != null && next.events().stream().anyMatch(e -> e instanceof Event.UserMessage)
                        && next.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY
                        && recoveryQueue.isEmpty(),
                "the player's batch must be Chat and Personality");

        // Any other active turn: a player message does not cancel it, so the carry stays; the batch rule
        // still gives the batch holding the player message Chat and Personality.
        AgentConversationData chat = detachedCallbackFixture();
        chat.onEvent(new Event.UserMessage("build a house", "owner"));
        AgentConversationData.TurnStart chatTurn = chat.beginTurn();
        require(chat.recordParseRetry(chatTurn.ticket(), chatTurn.origin()), "a current ticket must set the carry");
        chat.onEvent(new Event.UserMessage("make it bigger", "owner"));
        require(chat.pendingParseRetryForSelfTest() != null,
                "a player message must not cancel an ordinary (non-recovery) turn or its carry");
        chat.handleModelErrorForTurn(chatTurn.ticket(), chatTurn.origin(), "done", ignored -> { });
        AgentConversationData.TurnStart merged = chat.beginTurn();
        require(merged != null && merged.consumedCarry() != null
                        && merged.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY
                        && chat.pendingParseRetryForSelfTest() == null,
                "a retry batched with a player message must be Chat and Personality and consume the carry");
    }

    private static void parseRetryGiveUpSetsNoCarry() {
        AgentConversationData data = detachedCallbackFixture();
        Deque<Event> queue = dispatchableEvents(data);
        List<String> playerNotes = new ArrayList<>();
        data.onEvent(Event.InfoMessage.originTagged(COMMAND_FEEDBACK, "owner"));
        for (int failure = 1; failure <= 2; failure++) {
            AgentConversationData.TurnStart turn = data.beginTurn();
            require(turn.origin().feature() == Player2Feature.DOING_TASKS,
                    "every retry of a task turn must stay Doing Tasks");
            data.handleModelErrorForTurn(turn.ticket(), turn.origin(), PARSE_FAILURE, playerNotes::add);
            require(parseFailureCount(data) == failure && data.pendingParseRetryForSelfTest() != null,
                    "each failure within the cap must count and carry");
        }
        AgentConversationData.TurnStart last = data.beginTurn();
        data.handleModelErrorForTurn(last.ticket(), last.origin(), PARSE_FAILURE, playerNotes::add);
        require(queue.isEmpty() && data.pendingParseRetryForSelfTest() == null && parseFailureCount(data) == 0,
                "past the cap the chain gives up: no retry, no carry, counter reset");
        require(playerNotes.size() == 3
                        && "callback-fixture couldn't respond clearly just now. Please try again.".equals(playerNotes.get(2)),
                "the give-up notification must be unchanged");
        require(!processing(data), "give-up must release processing");
    }

    private static int parseFailureCount(AgentConversationData data) {
        return (int) privateField(data, "consecutiveParseFailures");
    }

    private static boolean processing(AgentConversationData data) {
        return (boolean) privateField(data, "isProcessing");
    }

    private static Object privateField(AgentConversationData data, String name) {
        try {
            Field field = AgentConversationData.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect " + name, failure);
        }
    }

    private static int dispatchableEventCount(AgentConversationData data) {
        return dispatchableEvents(data).size();
    }

    @SuppressWarnings("unchecked")
    private static Deque<Event> dispatchableEvents(AgentConversationData data) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("eventQueue");
            field.setAccessible(true);
            return (Deque<Event>) field.get(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect callback fence event queue", failure);
        }
    }

    private static void setActiveTurnOriginForSelfTest(
            AgentConversationData data, AgentConversationData.DispatchOrigin origin) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("activeTurnOrigin");
            field.setAccessible(true);
            field.set(data, origin);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to seed automatic recovery origin fixture", failure);
        }
    }

    private static AgentConversationData detachedCallbackFixture() {
        return new AgentConversationData(null) {
            @Override
            public UUID getUUID() {
                return CALLBACK_FIXTURE_UUID;
            }

            @Override
            public String getName() {
                return "callback-fixture";
            }
        };
    }

    private static void identicalCommandFailuresStopAfterTwo() {
        RepeatedCommandFailureGuard guard = new RepeatedCommandFailureGuard();
        require(RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS == 384,
                "the schematic feedback fixture must remain tied to the generic model cap");
        require(guard.record("@plant_farm wheat_seeds=20", "invalid planting request")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "first failure should reach the model once");
        require(guard.record("  @plant_farm   wheat_seeds=20  ", "invalid planting request")
                        == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY,
                "same normalized command and reason must halt on the second failure");
        guard.reset();
        require(guard.record("@goto 1 2 3", "path failed")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "explicit reset must allow a new first failure");
        require(guard.record("@goto 1 2 4", "path failed")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "different command text must reset the consecutive fingerprint");

        String bounded = RepeatedCommandFailureGuard.boundedFailureReason("x\n".repeat(1_000));
        require(bounded.length() <= RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS,
                "model-facing command failure must stay bounded");
        require(!bounded.contains("\n"), "model-facing command failure must be single-line curated text");
    }

    private static void nonTaskFinishesPreserveFailureHistory() {
        for (String nonTask : List.of("@bodylang nod_head", "@bodylang greeting", "@idle",
                "@place_sign", "@read_signs")) {
            AgentConversationData data = detachedCallbackFixture();
            data.schematicLookupEpisode().begin("spruce cabin");
            data.onCommandFinish(new AgentSideEffects.CommandExecutionStopReason.Error(
                    "@build", "no reviewed schematic matched"));
            data.onCommandFinish(new AgentSideEffects.CommandExecutionStopReason.Finished(nonTask, null));
            require(failureGuard(data).record("@build", "no reviewed schematic matched",
                            data.schematicLookupEpisode().failureDiscriminator())
                            == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY,
                    "non-task finish erased the first failed build: " + nonTask);
            require(dispatchableEventCount(data) == 1,
                    "non-task finish must retain its existing finish-prompt exclusion");
        }

        AgentConversationData data = detachedCallbackFixture();
        data.onCommandFinish(new AgentSideEffects.CommandExecutionStopReason.Error("@get logs 4", "unreachable"));
        data.onCommandFinish(new AgentSideEffects.CommandExecutionStopReason.Finished("@equip axe", null));
        require(failureGuard(data).record("@get logs 4", "unreachable")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "real work success must reset failures even while another feedback event is queued");
        data.onEvent(new Event.UserMessage("try again", "owner"));
        require(failureGuard(data).record("@get logs 4", "unreachable")
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "an explicit user turn must reset the failure history");
    }

    private static RepeatedCommandFailureGuard failureGuard(AgentConversationData data) {
        try {
            Field field = AgentConversationData.class.getDeclaredField("repeatedCommandFailureGuard");
            field.setAccessible(true);
            return (RepeatedCommandFailureGuard) field.get(data);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("unable to inspect repeated-failure history", failure);
        }
    }

    private static void schematicFailureDiscriminatorsRemainPrivate() {
        SchematicLookupEpisode sameSignatureEpisode = new SchematicLookupEpisode();
        RepeatedCommandFailureGuard sameSignatureGuard = new RepeatedCommandFailureGuard();
        sameSignatureEpisode.begin("enchanting station");
        String firstDiscriminator = sameSignatureEpisode.failureDiscriminator();
        String firstFeedback = "no reviewed schematic uniquely matched; 0/3 retries used; "
                + "automatic attempt 1 of 8 used";
        require(sameSignatureGuard.record("@build",
                        RepeatedCommandFailureGuard.boundedFailureReason(firstFeedback), firstDiscriminator)
                        == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                "the first real schematic miss must be reported");

        SchematicLookupEpisode.Attempt repeat = sameSignatureEpisode.begin("enchanting station!!!");
        String repeatDiscriminator = sameSignatureEpisode.failureDiscriminator();
        String repeatFeedback = "non-material repeat; no material retry consumed; automatic attempt "
                + "2 of 8 used; 3 material retries remain";
        require(repeat.decision() == SchematicLookupEpisode.Decision.NON_MATERIAL_REWORD
                        && firstDiscriminator.equals(repeatDiscriminator)
                        && !firstFeedback.equals(repeatFeedback)
                        && firstFeedback.contains("0/3 retries used")
                        && repeatFeedback.contains("automatic attempt 2 of 8 used"),
                "same-signature feedback must change its public reason and counters");
        require(sameSignatureGuard.record("@build",
                        RepeatedCommandFailureGuard.boundedFailureReason(repeatFeedback), repeatDiscriminator)
                        == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY,
                "a same-signature schematic miss must halt on its second occurrence despite changed feedback");

        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        RepeatedCommandFailureGuard guard = new RepeatedCommandFailureGuard();
        String reason = "no reviewed schematic uniquely matched";
        String previous = "";
        String[] materialSearches = {
                "enchanting station",
                "compact enchanting station",
                "large enchanting station",
                "oak enchanting station"
        };
        for (String search : materialSearches) {
            require(episode.begin(search).searchAllowed(),
                    "each material schematic search must remain eligible");
            String discriminator = episode.failureDiscriminator();
            require(!discriminator.equals(previous),
                    "material schematic searches must have distinct guard identities");
            require(guard.record("@build", reason, discriminator)
                            == RepeatedCommandFailureGuard.Decision.REPORT_AND_REPROMPT,
                    "a distinct schematic miss must not trip the generic two-strike guard");
            require(!reason.contains(discriminator),
                    "private schematic guard identities must not enter model-facing feedback");
            previous = discriminator;
        }
        require(guard.record("@build", reason, previous)
                        == RepeatedCommandFailureGuard.Decision.HALT_AUTOMATIC_RETRY,
                "an unchanged schematic miss must still trip the generic two-strike guard");
    }

    private static void schematicAutomaticNoCommandRecoveryContracts() {
        SchematicLookupEpisode episode = new SchematicLookupEpisode();
        SchematicLookupEpisode.BuildTarget target = new SchematicLookupEpisode.BuildTarget(-71, -24, 39, "east");
        SchematicLookupEpisode.Attempt first = episode.begin("enchant station", target);
        require(!AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "", null, true) && episode.hasPendingEpisode(),
                "a blank automatic recovery response must preserve the pending lookup");
        SchematicLookupEpisode.Attempt missing = episode.recordAutomaticNoCommand();
        String correction = AgentConversationData.automaticSchematicNoCommandRetryFeedback(missing);
        require(missing.totalAttemptsUsed() == 2
                        && missing.searchNumber() == first.searchNumber()
                        && missing.retriesUsed() == first.retriesUsed(),
                "blank recovery charges only the shared total-attempt budget");
        require(correction.startsWith("Command feedback:")
                        && correction.contains("@build")
                        && correction.contains("exact structure noun/type")
                        && correction.contains("never replace the noun")
                        && correction.contains("exact x/y/z/facing")
                        && correction.contains(target.commandPrefix() + " \"<what>\"")
                        && correction.length() <= RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS
                        && !correction.contains("enchant station"),
                "the corrective retry must be dispatchable, bounded, and query-free");

        episode.reset();
        episode.begin("ordinary blank");
        require(AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "", null, false) && !episode.hasPendingEpisode(),
                "an ordinary non-recovery blank response still abandons the lookup");
        episode.begin("explicit abandonment");
        require(AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "idle", "idle", true) && !episode.hasPendingEpisode(),
                "an explicit automatic non-build command still abandons the lookup");
        episode.begin("real retry");
        require(!AgentConversationData.resetSchematicLookupAfterResolvedCommand(
                        episode, "build real retry", "build", true) && episode.hasPendingEpisode(),
                "a real automatic @build command preserves lookup ownership for command execution");

        String terminal = AgentConversationData.automaticSchematicNoCommandTerminalFeedback();
        require(terminal.length() <= RepeatedCommandFailureGuard.MAX_MODEL_FAILURE_REASON_CHARS
                        && terminal.contains("no build was started")
                        && !terminal.contains("enchant station"),
                "terminal model feedback must be bounded, truthful, and query-free");
    }

    private static void cancelledLlmRequestCannotHoldOrReleaseReplacementBucket() {
        LLMCompleter completer = new LLMCompleter();
        try {
            LatchService oldService = new LatchService(true);
            CountDownLatch oldCallback = new CountDownLatch(1);
            LLMCompleter.Submission old = completer.processToJson(
                    oldService, new ConversationHistory("system"), ignored -> oldCallback.countDown(),
                    ignored -> oldCallback.countDown(), true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
            require(old.accepted(), "first LLM request must be accepted");
            await(oldService.started, "first LLM worker must start");
            require(completer.cancel(old) == LLMCompleter.CancellationOutcome.CANCELLED_AND_RETIRED,
                    "matching owner-stop cancellation must retire the first request");
            require(completer.isAvailible(), "cancelled request must release the billing bucket immediately");

            LatchService replacementService = new LatchService(false);
            CountDownLatch replacementCallback = new CountDownLatch(1);
            LLMCompleter.Submission replacement = completer.processToJson(
                    replacementService, new ConversationHistory("system"), ignored -> replacementCallback.countDown(),
                    ignored -> replacementCallback.countDown(), true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
            require(replacement.accepted(), "replacement request must run on a fresh worker");
            await(replacementService.started, "replacement LLM worker must start");

            oldService.release.countDown();
            await(oldCallback, "retired request callback must eventually drain");
            long retiredSettleDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < retiredSettleDeadline) {
                require(!completer.isAvailible(),
                        "retired request completion must not release the active replacement request");
                Thread.yield();
            }

            replacementService.release.countDown();
            await(replacementCallback, "replacement callback must complete");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!completer.isAvailible() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            require(completer.isAvailible(), "replacement completion must release its own billing bucket");
        } finally {
            completer.shutdown();
        }
    }

    private static void callbackDrivenLlmFollowUpUsesAuthorizedHandoff() {
        LLMCompleter completer = new LLMCompleter();
        try {
            LatchService firstService = new LatchService(false);
            LatchService followUpService = new LatchService(false);
            AtomicReference<LLMCompleter.Submission> firstRef = new AtomicReference<>();
            AtomicReference<LLMCompleter.Submission> followUpRef = new AtomicReference<>();
            CountDownLatch firstCallback = new CountDownLatch(1);
            CountDownLatch followUpCallback = new CountDownLatch(1);

            LLMCompleter.Submission first = completer.processToJson(
                    firstService, new ConversationHistory("system"), ignored -> {
                        followUpRef.set(completer.processToJsonAfter(
                                firstRef.get(), followUpService, new ConversationHistory("system"),
                                ignoredFollowUp -> followUpCallback.countDown(),
                                ignoredError -> followUpCallback.countDown(), true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY));
                        firstCallback.countDown();
                    }, ignored -> firstCallback.countDown(), true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
            firstRef.set(first);
            await(firstService.started, "first handoff request must start");
            firstService.release.countDown();
            await(firstCallback, "first handoff callback must run");
            require(followUpRef.get() != null && followUpRef.get().accepted(),
                    "callback-driven follow-up must atomically replace its active predecessor");
            await(followUpService.started, "authorized follow-up worker must start after its predecessor callback");
            followUpService.release.countDown();
            await(followUpCallback, "authorized follow-up callback must complete");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!completer.isAvailible() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            require(completer.isAvailible(), "follow-up must release its own request id");
        } finally {
            completer.shutdown();
        }
    }

    private static void retiredWorkerQuarantineIsBounded() {
        LLMCompleter completer = new LLMCompleter();
        LatchService[] services = {
                new LatchService(true), new LatchService(true), new LatchService(true)
        };
        CountDownLatch[] callbacks = {
                new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1)
        };
        try {
            for (int i = 0; i < services.length; i++) {
                final int index = i;
                LLMCompleter.Submission submission = completer.processToJson(
                        services[i], new ConversationHistory("system"),
                        ignored -> callbacks[index].countDown(), ignored -> callbacks[index].countDown(),
                        true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
                require(submission.accepted(), "quarantine test request " + i + " must be accepted");
                await(services[i].started, "quarantine test request " + i + " must start");
                LLMCompleter.CancellationOutcome outcome = completer.cancel(submission);
                if (i < 2) {
                    require(outcome == LLMCompleter.CancellationOutcome.CANCELLED_AND_RETIRED,
                            "first two stuck workers may be retired within the bound");
                } else {
                    require(outcome == LLMCompleter.CancellationOutcome.RETIREMENT_LIMIT_REACHED,
                            "third stuck worker must hit the bounded quarantine limit");
                    require(!completer.isAvailible(),
                            "bounded-limit request must keep the bucket busy until its transport drains");
                }
            }

            services[2].release.countDown();
            await(callbacks[2], "bounded-limit request must drain after transport release");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!completer.isAvailible() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            require(completer.isAvailible(), "drained bounded-limit request must release the bucket");

            for (int i = 0; i < 2; i++) {
                services[i].release.countDown();
                await(callbacks[i], "retired worker " + i + " must drain during cleanup");
            }
        } finally {
            for (LatchService service : services) {
                service.release.countDown();
            }
            completer.shutdown();
        }
    }

    private static void queuedCancellationCannotStartDuringShutdown() {
        LLMCompleter completer = new LLMCompleter();
        LatchService predecessorService = new LatchService(false);
        LatchService queuedService = new LatchService(false);
        CountDownLatch predecessorReturned = new CountDownLatch(1);
        CountDownLatch shutdownFlagSet = new CountDownLatch(1);
        CountDownLatch allowExecutorStop = new CountDownLatch(1);
        AtomicReference<Throwable> shutdownFailure = new AtomicReference<>();
        Thread shutdownThread = null;
        try {
            LLMCompleter.Submission predecessor = completer.processToJson(
                    predecessorService, new ConversationHistory("system"), ignored -> predecessorReturned.countDown(),
                    ignored -> predecessorReturned.countDown(),
                    true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
            await(predecessorService.started, "shutdown-race predecessor must start");
            LLMCompleter.Submission queued = completer.processToJsonAfter(
                    predecessor, queuedService, new ConversationHistory("system"), ignored -> { }, ignored -> { },
                    true, AiTaskClass.DECISION,
                    Player2Feature.CHAT_AND_PERSONALITY);
            require(queued.accepted(), "shutdown-race continuation must be queued");
            require(completer.cancel(queued) == LLMCompleter.CancellationOutcome.CANCELLED_QUEUED,
                    "queued continuation cancellation must not rotate a worker");

            shutdownThread = new Thread(() -> {
                try {
                    completer.shutdown(() -> {
                        shutdownFlagSet.countDown();
                        await(allowExecutorStop, "shutdown-race executor-stop barrier must open");
                    });
                } catch (Throwable failure) {
                    shutdownFailure.set(failure);
                }
            }, "llm-shutdown-race-self-test");
            shutdownThread.start();
            await(shutdownFlagSet, "shutdown-race flag must be visible before executor stop");
            predecessorService.release.countDown();
            await(predecessorReturned, "shutdown-race predecessor must return while executor remains live");
            try {
                require(!queuedService.started.await(500, TimeUnit.MILLISECONDS),
                        "cancelled queued continuation must never start during shutdown");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("shutdown-race assertion interrupted", interrupted);
            }
        } finally {
            predecessorService.release.countDown();
            queuedService.release.countDown();
            allowExecutorStop.countDown();
            if (shutdownThread != null) {
                try {
                    shutdownThread.join(TimeUnit.SECONDS.toMillis(3));
                    require(!shutdownThread.isAlive(), "shutdown-race shutdown thread must terminate");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("shutdown-race shutdown join interrupted", interrupted);
                }
            }
            completer.shutdown();
        }
        if (shutdownFailure.get() != null) {
            throw new AssertionError("shutdown-race shutdown failed", shutdownFailure.get());
        }
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            require(latch.await(3, TimeUnit.SECONDS), message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, interrupted);
        }
    }

    private static final class LatchService extends Player2APIService {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final boolean ignoreInterrupt;

        private LatchService(boolean ignoreInterrupt) {
            super(null, "self-test");
            this.ignoreInterrupt = ignoreInterrupt;
        }

        @Override
        public JsonObject completeConversation(ConversationHistory history, AiTaskClass taskClass,
                Player2Feature feature) throws Exception {
            started.countDown();
            while (true) {
                try {
                    release.await();
                    return new JsonObject();
                } catch (InterruptedException interrupted) {
                    if (!ignoreInterrupt) {
                        throw interrupted;
                    }
                    // Simulate a transport that ignores cancellation; the retired worker may finish,
                    // but its old request id must never own or release the replacement bucket.
                }
            }
        }
    }

    private static void userMessageMetadataSurvivesCleaning() {
        UUID user = UUID.randomUUID();
        Event.UserMessage original = new Event.UserMessage("Ellie, stop", "owner", true, user);
        Event.UserMessage cleaned = original.withMessage("stop");
        require(cleaned.fromVoice(), "cleaning must preserve voice provenance");
        require(user.equals(cleaned.authenticatedUserUuid()), "cleaning must preserve authenticated UUID");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
