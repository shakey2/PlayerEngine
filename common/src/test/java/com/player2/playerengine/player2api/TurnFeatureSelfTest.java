package com.player2.playerengine.player2api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.player2.playerengine.player2api.AgentConversationData.DispatchOrigin;
import com.player2.playerengine.player2api.AgentConversationData.DispatchSlice;
import com.player2.playerengine.player2api.AgentConversationData.ParseRetryCarry;
import com.player2.playerengine.player2api.AgentConversationData.TurnSelection;
import com.player2.playerengine.player2api.routing.Player2Feature;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turn boundaries (validation matrix row 2): the named helpers {@code process()} and
 * {@code submitDecisionIfCurrent} call ({@code selectTurn}, {@code featureForTurn}, {@code parseRetryCarry},
 * {@code featureForDispatch}) on plain deques and records, with no live companion and no network. The state
 * transitions (carry set, consumed, cleared by a stop or a new player message) are covered on the headless
 * instance in {@code ConversationControlSelfTest}.
 */
public final class TurnFeatureSelfTest {
    private static final String FEEDBACK = "Command feedback: @build finished running. What shall we do next?";

    private TurnFeatureSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        run();
        System.out.println("TurnFeatureSelfTest: all checks passed");
    }

    public static void run() throws Exception {
        originDefaults();
        userMessageIsChat();
        commandFeedbackHeadIsDoing();
        dispatchSeamKeepsTheTurnFeature();
        handoffAndRetryRequestsCarryTheTurnFeature();
        historyAdmissionRetryKeepsTheFeature();
        parseRetryOfDoingTurnAloneIsDoing();
        parseRetryBatchedWithOtherNotesIsDoing();
        parseRetryBatchedWithUserMessageIsChat();
        carryNotInBatchUsesSliceAndIsKept();
        carryMatchesByIdentityOnly();
        newPlayerTurnDuringRecoveryIsChat();
    }

    private static void originDefaults() {
        check(DispatchOrigin.untagged().feature() == Player2Feature.CHAT_AND_PERSONALITY, "untagged origin is chat");
        check(new DispatchOrigin(true, "owner", true).feature() == Player2Feature.DOING_TASKS,
                "the 3-arg origin derives Doing Tasks from command feedback");
        check(new DispatchOrigin(true, "owner", false).feature() == Player2Feature.CHAT_AND_PERSONALITY,
                "the 3-arg origin derives Chat otherwise");
        boolean rejected = false;
        try {
            new DispatchOrigin(true, "owner", false, null);
        } catch (NullPointerException expected) {
            rejected = true;
        }
        check(rejected, "an origin without a feature cannot be built");
        DispatchSlice feedback = AgentConversationData.selectDispatchSlice(List.of(feedback("owner")), null);
        check(AgentConversationData.freezeSelectedTurnOrigin(feedback).feature() == Player2Feature.DOING_TASKS,
                "the 1-arg freeze derives the feature from command feedback");
        ParseRetryCarry carry = AgentConversationData.parseRetryCarry(retry(),
                new DispatchOrigin(true, "owner", true));
        check(carry.feature() == Player2Feature.DOING_TASKS, "the carry keeps the failed turn's feature");
    }

    private static void userMessageIsChat() {
        Deque<Event> queue = queue(new Event.UserMessage("hi there", "owner"));
        TurnSelection turn = AgentConversationData.selectTurn(queue, null, null);
        check(turn.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY && queue.isEmpty(),
                "a player message turn is Chat and Personality");
        check(AgentConversationData.selectTurn(new ArrayDeque<>(), null, null) == null, "an empty queue selects nothing");
    }

    private static void commandFeedbackHeadIsDoing() {
        Event.UserMessage later = new Event.UserMessage("and then?", "visitor");
        Deque<Event> tagged = queue(feedback("owner"), later);
        TurnSelection turn = AgentConversationData.selectTurn(tagged, null, null);
        check(turn.events().size() == 1 && turn.origin().commandFeedback()
                        && turn.origin().feature() == Player2Feature.DOING_TASKS && tagged.peekFirst() == later,
                "a tagged command-feedback head is its own Doing Tasks turn");
        Deque<Event> untagged = queue(new Event.InfoMessage(FEEDBACK));
        check(AgentConversationData.selectTurn(untagged, "owner", null).origin().feature()
                        == Player2Feature.DOING_TASKS,
                "an untagged command-feedback head is Doing Tasks too");
    }

    private static void dispatchSeamKeepsTheTurnFeature() {
        DispatchOrigin doing = AgentConversationData.selectTurn(queue(feedback("owner")), null, null).origin();
        DispatchOrigin chat = AgentConversationData.selectTurn(
                queue(new Event.UserMessage("hello", "owner")), null, null).origin();
        // Initial dispatch, deep-search handoff (C2) and post-decision retry (C3) all read the same active origin.
        for (String phase : List.of("initial", "deep_search", "post_decision_retry")) {
            check(AgentConversationData.featureForDispatch(doing) == Player2Feature.DOING_TASKS,
                    phase + " of a task turn is Doing Tasks");
            check(AgentConversationData.featureForDispatch(chat) == Player2Feature.CHAT_AND_PERSONALITY,
                    phase + " of a chat turn is Chat and Personality");
        }
        check(AgentConversationData.featureForDispatch(null) == Player2Feature.CHAT_AND_PERSONALITY,
                "no active origin is the untagged default");
    }

    /** The initial request and its callback-driven handoff (as C2/C3 submit) both reach the send with the feature. */
    private static void handoffAndRetryRequestsCarryTheTurnFeature() throws Exception {
        List<Player2Feature> sent = new CopyOnWriteArrayList<>();
        Player2APIService service = new Player2APIService(null, "turn-feature-self-test") {
            @Override
            Map<String, JsonElement> sendChatCompletionRequest(JsonObject body, AiTaskClass taskClass,
                    Player2Feature feature) {
                sent.add(feature);
                return Map.of("choices", com.google.gson.JsonParser.parseString(
                        "[{\"message\":{\"content\":\"{}\"}}]"));
            }
        };
        DispatchOrigin doing = AgentConversationData.selectTurn(queue(feedback("owner")), null, null).origin();
        Player2Feature feature = AgentConversationData.featureForDispatch(doing);
        LLMCompleter completer = new LLMCompleter();
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<LLMCompleter.Submission> first = new AtomicReference<>();
        AtomicReference<LLMCompleter.Submission> handoff = new AtomicReference<>();
        try {
            first.set(completer.processToJson(service, new ConversationHistory("sys"), response -> {
                awaitQuietly(registered);
                handoff.set(completer.processToJsonAfter(first.get(), service, new ConversationHistory("sys"),
                        followUp -> done.countDown(), error -> done.countDown(), true,
                        AiTaskClass.DECISION, AgentConversationData.featureForDispatch(doing)));
                if (!handoff.get().accepted()) {
                    done.countDown();
                }
            }, error -> done.countDown(), true, AiTaskClass.DECISION, feature));
            registered.countDown();
            check(first.get().accepted(), "the initial request is accepted");
            check(done.await(10, TimeUnit.SECONDS), "the handoff request finishes");
            check(handoff.get() != null && handoff.get().accepted(), "the handoff request is accepted");
        } finally {
            completer.shutdown();
        }
        check(sent.equals(List.of(Player2Feature.DOING_TASKS, Player2Feature.DOING_TASKS)),
                "the initial and the handoff request of a task turn both send Doing Tasks: " + sent);
    }

    private static void historyAdmissionRetryKeepsTheFeature() {
        Deque<Event> queue = queue(feedback("owner"), new Event.UserMessage("later", "owner"));
        TurnSelection first = AgentConversationData.selectTurn(queue, null, null);
        AgentConversationData.restoreDispatchSliceForRetry(queue, new ArrayDeque<>(first.events()));
        TurnSelection again = AgentConversationData.selectTurn(queue, null, null);
        check(again.origin().feature() == first.origin().feature()
                        && again.origin().feature() == Player2Feature.DOING_TASKS,
                "a history-admission retry re-derives the same feature");

        // A carried retry batch: the consumed carry is handed back with the restored events.
        Event.InfoMessage retry = retry();
        ParseRetryCarry carry = new ParseRetryCarry(retry, Player2Feature.DOING_TASKS);
        Deque<Event> retryQueue = queue(retry, new Event.InfoMessage("Note: chest labelled."));
        TurnSelection taken = AgentConversationData.selectTurn(retryQueue, null, carry);
        check(taken.carryConsumed(), "the retry batch takes the carry");
        AgentConversationData.restoreDispatchSliceForRetry(retryQueue, new ArrayDeque<>(taken.events()));
        TurnSelection retaken = AgentConversationData.selectTurn(retryQueue, null, carry);
        check(retaken.origin().feature() == Player2Feature.DOING_TASKS && retaken.carryConsumed(),
                "the restored retry batch keeps Doing Tasks when its carry is handed back");
    }

    private static void parseRetryOfDoingTurnAloneIsDoing() {
        Event.InfoMessage retry = retry();
        ParseRetryCarry carry = AgentConversationData.parseRetryCarry(retry, new DispatchOrigin(true, "owner", true));
        Deque<Event> queue = queue(retry);
        TurnSelection turn = AgentConversationData.selectTurn(queue, "owner", carry);
        check(!turn.slice().commandFeedback(), "fixture: the retry note itself is not command feedback");
        check(turn.origin().feature() == Player2Feature.DOING_TASKS && turn.carryConsumed(),
                "a parse retry of a task turn alone is Doing Tasks");
    }

    private static void parseRetryBatchedWithOtherNotesIsDoing() {
        Event.InfoMessage retry = retry();
        ParseRetryCarry carry = new ParseRetryCarry(retry, Player2Feature.DOING_TASKS);
        Deque<Event> queue = queue(retry, new Event.InfoMessage("Note: the furnace finished smelting."),
                new Event.InfoMessage("Note: night is falling."));
        TurnSelection turn = AgentConversationData.selectTurn(queue, null, carry);
        check(turn.events().size() == 3 && turn.origin().feature() == Player2Feature.DOING_TASKS,
                "other non-player notes batched with the retry keep Doing Tasks");

        // Deferred notes are merged into the batch after selection; they don't break the carry either.
        Deque<Event> batch = queue(retry);
        Deque<Event.InfoMessage> deferred = new ArrayDeque<>(List.of(
                new Event.InfoMessage("The owner issued an immediate stop earlier.")));
        AgentConversationData.mergeDeferredInfoForProcessing(batch, deferred);
        check(batch.size() == 2, "fixture: the deferred note was merged");
        DispatchSlice slice = AgentConversationData.selectDispatchSlice(batch, null);
        check(AgentConversationData.featureForTurn(slice, batch, carry) == Player2Feature.DOING_TASKS,
                "merged deferred notes keep Doing Tasks");
    }

    private static void parseRetryBatchedWithUserMessageIsChat() {
        Event.InfoMessage retry = retry();
        ParseRetryCarry carry = new ParseRetryCarry(retry, Player2Feature.DOING_TASKS);
        Deque<Event> queue = queue(retry, new Event.UserMessage("stop that and come here", "owner"));
        TurnSelection turn = AgentConversationData.selectTurn(queue, null, carry);
        check(turn.events().size() == 2 && turn.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY,
                "a retry batched with a player message is Chat and Personality");
        check(turn.carryConsumed(), "the batch still took the retry, so the carry is spent");
    }

    private static void carryNotInBatchUsesSliceAndIsKept() {
        Event.InfoMessage retry = retry();
        ParseRetryCarry carry = new ParseRetryCarry(retry, Player2Feature.DOING_TASKS);
        Event.UserMessage user = new Event.UserMessage("hello", "owner");
        Deque<Event> queue = queue(user, Event.InfoMessage.originTagged("offer", "owner"), retry);
        TurnSelection first = AgentConversationData.selectTurn(queue, null, carry);
        check(first.events().size() == 1 && first.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY
                        && !first.carryConsumed(),
                "a batch without the retry uses its own slice rule and leaves the carry");
        AgentConversationData.selectTurn(queue, null, carry); // the tagged offer is its own turn
        TurnSelection retryTurn = AgentConversationData.selectTurn(queue, null, carry);
        check(retryTurn.carryConsumed() && retryTurn.origin().feature() == Player2Feature.DOING_TASKS,
                "the later retry batch consumes the carry");
    }

    private static void carryMatchesByIdentityOnly() {
        ParseRetryCarry carry = new ParseRetryCarry(retry(), Player2Feature.DOING_TASKS);
        Deque<Event> queue = queue(retry()); // equal text, different event
        TurnSelection turn = AgentConversationData.selectTurn(queue, null, carry);
        check(turn.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY && !turn.carryConsumed(),
                "only the very retry event that was recorded carries the feature");
    }

    private static void newPlayerTurnDuringRecoveryIsChat() {
        Event.UserMessage user = new Event.UserMessage("never mind", "owner");
        Deque<Event> queue = queue(feedback("owner"), user);
        // onEvent(UserMessage) purges queued command feedback before enqueueing the player's message.
        check(AgentConversationData.purgeQueuedCommandFeedback(queue), "fixture: feedback was purged");
        TurnSelection turn = AgentConversationData.selectTurn(queue, null, null);
        check(turn.events().size() == 1 && turn.events().peekFirst() == user
                        && turn.origin().feature() == Player2Feature.CHAT_AND_PERSONALITY,
                "the player's turn after a cancelled recovery is Chat and Personality");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Event.InfoMessage feedback(String origin) {
        return Event.InfoMessage.originTagged(FEEDBACK, origin);
    }

    private static Event.InfoMessage retry() {
        return new Event.InfoMessage(AgentConversationData.PARSE_RETRY_MESSAGE);
    }

    private static Deque<Event> queue(Event... events) {
        return new ArrayDeque<>(List.of(events));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
