package com.player2.playerengine.player2api;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Dependency-light proof of ordinary origin-tagged FIFO follow-up behavior. */
public final class EnchantingAutonomousFollowupSelfTest {
    private EnchantingAutonomousFollowupSelfTest() {
    }

    public static void main(String[] args) {
        legacyAndMetadataAreNonEgressing();
        fifoSlicesStayIndependent();
        selectedTailRemainsQueued();
        previewAndProcessUseTheSameSelector();
        commandOriginReceiptIsFrozenAndOneShot();
    }

    private static void legacyAndMetadataAreNonEgressing() {
        Event.InfoMessage legacy = new Event.InfoMessage("legacy");
        assert !legacy.dispatchOriginTagged();
        assert legacy.dispatchOriginUsername() == null;
        assert "Info: legacy".equals(legacy.getConversationHistoryString());
        assert "Info: legacy".equals(legacy.toString());

        Event.InfoMessage taggedNull = Event.InfoMessage.originTagged("offer", null);
        assert taggedNull.dispatchOriginTagged();
        assert taggedNull.dispatchOriginUsername() == null;
        assert "Info: offer".equals(taggedNull.getConversationHistoryString());
        assert "Info: offer".equals(taggedNull.toString());
        AgentConversationData.DispatchOrigin frozenNull = AgentConversationData.freezeSelectedTurnOrigin(
                AgentConversationData.selectDispatchSlice(List.of(taggedNull), "legacy"));
        assert frozenNull.tagged() && frozenNull.username() == null;
    }

    private static void fifoSlicesStayIndependent() {
        Event.InfoMessage offerA = Event.InfoMessage.originTagged("offer A", "A");
        Event.UserMessage userB = new Event.UserMessage("next", "B");

        AgentConversationData.DispatchSlice offerThenUser = AgentConversationData.selectDispatchSlice(
                List.of(offerA, userB), "legacy");
        assert offerThenUser.count() == 1;
        assert offerThenUser.tagged();
        assert "A".equals(offerThenUser.relayInitiator());

        AgentConversationData.DispatchSlice userThenOffer = AgentConversationData.selectDispatchSlice(
                List.of(userB, offerA), "legacy");
        assert userThenOffer.count() == 1;
        assert !userThenOffer.tagged();
        assert "B".equals(userThenOffer.lastUserUsername());
        assert "B".equals(userThenOffer.relayInitiator());

        AgentConversationData.DispatchSlice second = AgentConversationData.selectDispatchSlice(
                List.of(offerA), "B");
        assert second.count() == 1 && second.tagged();
        assert "A".equals(second.relayInitiator());

        AgentConversationData.DispatchSlice legacyPrefix = AgentConversationData.selectDispatchSlice(
                List.of(new Event.InfoMessage("one"), userB, new Event.InfoMessage("three")), "A");
        assert legacyPrefix.count() == 3;
        assert !legacyPrefix.tagged();
        assert "B".equals(legacyPrefix.relayInitiator());
    }

    private static void selectedTailRemainsQueued() {
        Event.InfoMessage offerA = Event.InfoMessage.originTagged("offer A", "A");
        Event.UserMessage userB = new Event.UserMessage("next", "B");
        ArrayDeque<Event> queue = new ArrayDeque<>(List.of(offerA, userB));
        AgentConversationData.DispatchSlice slice = AgentConversationData.selectDispatchSlice(queue, null);
        for (int i = 0; i < slice.count(); i++) {
            queue.pollFirst();
        }
        assert queue.size() == 1;
        assert queue.peekFirst() == userB;
    }

    private static void previewAndProcessUseTheSameSelector() {
        List<Event> events = List.of(
                new Event.UserMessage("user", "B"),
                Event.InfoMessage.originTagged("offer", "A"));
        AgentConversationData.DispatchSlice preview = AgentConversationData.selectDispatchSlice(events, "legacy");
        AgentConversationData.DispatchSlice process = AgentConversationData.selectDispatchSlice(events, "legacy");
        assert preview.count() == process.count();
        assert preview.tagged() == process.tagged();
        assert java.util.Objects.equals(preview.relayInitiator(), process.relayInitiator());
    }

    private static void commandOriginReceiptIsFrozenAndOneShot() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<AgentConversationData.DispatchOrigin> observedOrigin = new AtomicReference<>();
        AgentConversationData.DispatchSlice selectedA = AgentConversationData.selectDispatchSlice(
                List.of(new Event.UserMessage("A request", "A")), "legacy");
        assert !selectedA.tagged();
        assert "A".equals(selectedA.relayInitiator());
        ArrayDeque<Event> queueWithB = new ArrayDeque<>(List.of(new Event.UserMessage("next", "B")));
        var callback = AgentConversationData.oneShotCommandExecutionCallbackForSlice(
                selectedA,
                (reason, origin) -> {
                    calls.incrementAndGet();
                    observedOrigin.set(origin);
                    queueWithB.addLast(Event.InfoMessage.originTagged(
                            reason instanceof AgentSideEffects.CommandExecutionStopReason.Error
                                    ? "A error" : "A success",
                            origin.username()));
                });
        callback.accept(new AgentSideEffects.CommandExecutionStopReason.Finished("enchant_choose", "result"));
        callback.accept(new AgentSideEffects.CommandExecutionStopReason.Error("enchant_choose", "failure"));
        assert calls.get() == 1;
        assert observedOrigin.get().tagged();
        assert "A".equals(observedOrigin.get().username());
        assert queueWithB.size() == 2;
        assert queueWithB.peekFirst() instanceof Event.UserMessage;
        Event.InfoMessage delayedSuccess = (Event.InfoMessage) queueWithB.peekLast();
        assert delayedSuccess.dispatchOriginTagged();
        assert "A".equals(delayedSuccess.dispatchOriginUsername());
        assert "B".equals(AgentConversationData.selectDispatchSlice(queueWithB, null).relayInitiator());
        queueWithB.pollFirst();
        assert AgentConversationData.selectDispatchSlice(queueWithB, "B").tagged();

        ArrayDeque<Event> queueWithBError = new ArrayDeque<>(List.of(new Event.UserMessage("next", "B")));
        var errorCallback = AgentConversationData.oneShotCommandExecutionCallbackForSlice(
                selectedA,
                (reason, origin) -> queueWithBError.addLast(Event.InfoMessage.originTagged(
                        "A error", origin.username())));
        errorCallback.accept(new AgentSideEffects.CommandExecutionStopReason.Error("enchant_choose", "failure"));
        assert queueWithBError.size() == 2;
        assert queueWithBError.peekFirst() instanceof Event.UserMessage;
        assert "A".equals(((Event.InfoMessage) queueWithBError.peekLast()).dispatchOriginUsername());
    }
}
