package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/**
 * Offline checks for the peer-talk gate (Option A) in {@link AgentConversationData}: off by default and then
 * byte-for-byte today's behaviour; on, a peer-only turn waits out the armed cooldown, a person is never held,
 * and a held peer line is never evicted. No Player2 call, no world. See
 * masterplan/companion-conversation-plan.md Workstream 2.
 */
public final class PeerTalkRestraintGateSelfTest {
    private static final UUID COMPANION_UUID = UUID.fromString("00000000-0000-0000-0000-00000000a271");
    private static final UUID PEER_UUID = UUID.fromString("00000000-0000-0000-0000-00000000b271");
    private static final long T0 = 1_000_000_000L;
    private static final long SECOND = 1_000_000_000L;

    private PeerTalkRestraintGateSelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        runAll();
        System.out.println("PeerTalkRestraintGateSelfTest: all checks passed");
    }

    public static void runAll() {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        boolean savedEnabled = cfg.isPeerTalkRestraintHardGateEnabled();
        int savedThreshold = cfg.getPeerTalkRestraintGateThreshold();
        double savedCooldown = cfg.getPeerTalkRestraintCooldownSeconds();
        try {
            check("offCaseUnchanged", PeerTalkRestraintGateSelfTest::offCaseUnchanged);
            check("offCaseQueueCapacityUnchanged", PeerTalkRestraintGateSelfTest::offCaseQueueCapacityUnchanged);
            check("waitsAtThreshold", PeerTalkRestraintGateSelfTest::waitsAtThreshold);
            check("deliveredAfterCooldown", PeerTalkRestraintGateSelfTest::deliveredAfterCooldown);
            check("reArmsFromEachCommit", PeerTalkRestraintGateSelfTest::reArmsFromEachCommit);
            check("resetByPersonAndSilence", PeerTalkRestraintGateSelfTest::resetByPersonAndSilence);
            check("personInSliceIsNotHeld", PeerTalkRestraintGateSelfTest::personInSliceIsNotHeld);
            check("personBehindTaggedInfoIsNotHeld", PeerTalkRestraintGateSelfTest::personBehindTaggedInfoIsNotHeld);
            check("nonPeerHeadSliceIsNotHeld", PeerTalkRestraintGateSelfTest::nonPeerHeadSliceIsNotHeld);
            check("turningOffReleases", PeerTalkRestraintGateSelfTest::turningOffReleases);
            check("existingWaitsStillApply", PeerTalkRestraintGateSelfTest::existingWaitsStillApply);
            check("heldPeerMessageNeverEvicted", PeerTalkRestraintGateSelfTest::heldPeerMessageNeverEvicted);
            check("personNeverEvictedForPeers", PeerTalkRestraintGateSelfTest::personNeverEvictedForPeers);
            check("streakSeamRejectsNegative", PeerTalkRestraintGateSelfTest::streakSeamRejectsNegative);
        } finally {
            cfg.setPeerTalkRestraintHardGateEnabled(savedEnabled);
            cfg.setPeerTalkRestraintGateThreshold(savedThreshold);
            cfg.setPeerTalkRestraintCooldownSeconds(savedCooldown);
        }
    }

    // --- cases ---

    private static void offCaseUnchanged() {
        gate(false, 4, 8.0);
        Bot bot = new Bot();
        bot.setPeerReplyStreakForSelfTest(10);
        bot.enqueueEventForSelfTest(peer("hello there"));
        require(bot.getPriority() > 0, "gate off: a queued peer line must be dispatchable");
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "gate off: the arm step must never run");
        require(bot.getConsecutivePeerReplies() == 10, "a substantive peer reply leaves the streak to dispatch");
        require(bot.getPriority() > 0, "gate off: still dispatchable after the outcome");

        Deque<Event> viaHelper = infos(3);
        Deque<Event> viaRemoveFirst = new ArrayDeque<>(viaHelper);
        Event head = viaHelper.peekFirst();
        AgentConversationData.evictForCapacity(viaHelper, false);
        viaRemoveFirst.removeFirst();
        require(viaHelper.size() == 2 && !viaHelper.contains(head), "unprotected eviction removes exactly the head");
        require(viaHelper.peekFirst() == viaRemoveFirst.peekFirst(), "unprotected eviction equals removeFirst");

        Deque<Event> peers = new ArrayDeque<>();
        Event firstPeer = peer("first");
        peers.add(firstPeer);
        peers.add(peer("second"));
        AgentConversationData.evictForCapacity(peers, false);
        require(!peers.contains(firstPeer) && peers.size() == 1, "unprotected eviction removes a peer head too");
    }

    private static void offCaseQueueCapacityUnchanged() {
        gate(false, 4, 8.0);
        Bot bot = new Bot();
        Event first = peer("peer line 0");
        bot.enqueueEventForSelfTest(first);
        for (int i = 1; i <= 10; i++) {
            bot.enqueueEventForSelfTest(peer("peer line " + i));
        }
        require(bot.queuedEventCountForSelfTest() == 11, "11 events fit before the cap check");
        bot.enqueueEventForSelfTest(new Event.UserMessage("hi", "owner"));
        require(bot.queuedEventCountForSelfTest() == 11, "gate off: the head is evicted as today");
        require(!bot.queueContains(first), "gate off: the oldest event is the one evicted");
    }

    private static void waitsAtThreshold() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        for (int streak = 1; streak <= 3; streak++) {
            bot.setPeerReplyStreakForSelfTest(streak);
            bot.recordPeerTurnOutcome(true, true);
            require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "streak " + streak + " < 4 must not arm");
        }
        bot.setPeerReplyStreakForSelfTest(4);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == T0 + 8 * SECOND, "the 4th reply arms at t0 + 8 s");
        bot.enqueueEventForSelfTest(peer("are you still there?"));
        bot.now = T0 + 8 * SECOND - 1_000_000L;
        require(bot.getPriority() == 0, "a peer-only turn waits at t0 + 7.999 s");
    }

    private static void deliveredAfterCooldown() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        bot.setPeerReplyStreakForSelfTest(4);
        bot.recordPeerTurnOutcome(true, true);
        Event held = peer("the held line");
        bot.enqueueEventForSelfTest(held);
        require(bot.getPriority() == 0, "held during the cooldown");
        bot.now = T0 + 8 * SECOND;
        require(bot.getPriority() > 0, "delivered at t0 + 8 s");
        require(bot.headEvent() == held, "the same message object stays at the head");
        require(bot.queuedEventCountForSelfTest() == 1, "queue size unchanged: nothing dropped");
    }

    private static void reArmsFromEachCommit() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        bot.setPeerReplyStreakForSelfTest(4);
        bot.recordPeerTurnOutcome(true, true);
        bot.now = T0 + 20 * SECOND;
        bot.setPeerReplyStreakForSelfTest(5);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == T0 + 28 * SECOND,
                "every further peer reply at/over the threshold re-arms from its own commit time");

        gate(true, 2, 0.2);
        bot.now = T0;
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == T0 + SECOND, "cooldown is clamped to at least 1 s");
        gate(true, 1, 8.0);
        bot.peerReplyCooldownReset();
        bot.setPeerReplyStreakForSelfTest(1);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "threshold is clamped to at least 2");
        bot.setPeerReplyStreakForSelfTest(2);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() != 0L, "the clamped threshold 2 arms at streak 2");

        gate(true, 4, 8.0);
        bot.now = -8 * SECOND;
        bot.setPeerReplyStreakForSelfTest(4);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() == 1L, "a computed 0 is stored as 1 (0 means not armed)");
    }

    private static void resetByPersonAndSilence() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        bot.enqueueEventForSelfTest(peer("one more thing"));

        armAt(bot, 4);
        bot.recordPeerTurnOutcome(false, true);
        require(bot.getConsecutivePeerReplies() == 0, "a person turn resets the streak");
        require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "a person turn clears the cooldown");
        require(bot.getPriority() > 0, "no wait remains after a person turn");

        armAt(bot, 4);
        bot.recordPeerTurnOutcome(true, false);
        require(bot.getConsecutivePeerReplies() == 0, "chosen silence resets the streak");
        require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "chosen silence clears the cooldown");
        require(bot.getPriority() > 0, "no wait remains after chosen silence");

        armAt(bot, 4);
        bot.resetForClear();
        require(bot.peerReplyCooldownUntilForSelfTest() == 0L, "resetForClear clears the cooldown");
        require(bot.getConsecutivePeerReplies() == 0, "resetForClear clears the streak");
    }

    private static void personInSliceIsNotHeld() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        bot.enqueueEventForSelfTest(peer("did you see that?"));
        bot.enqueueEventForSelfTest(new Event.UserMessage("come here", "owner"));
        Deque<Event> slice = new ArrayDeque<>();
        slice.add(peer("did you see that?"));
        slice.add(new Event.UserMessage("come here", "owner"));
        require(!AgentConversationData.isPeerOnlyHeadSlice(slice, null), "a slice with a person is not peer-only");
        require(bot.getPriority() > 0, "a person in the head slice is never held");
    }

    private static void personBehindTaggedInfoIsNotHeld() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        bot.enqueueEventForSelfTest(peer("look over there"));
        bot.enqueueEventForSelfTest(Event.InfoMessage.originTagged("Command feedback: done", "owner"));
        bot.enqueueEventForSelfTest(new Event.UserMessage("follow me", "owner"));

        Deque<Event> mirror = new ArrayDeque<>();
        mirror.add(peer("look over there"));
        mirror.add(Event.InfoMessage.originTagged("Command feedback: done", "owner"));
        mirror.add(new Event.UserMessage("follow me", "owner"));
        require(AgentConversationData.isPeerOnlyHeadSlice(mirror, null),
                "the head slice stops before the tagged info and stays peer-only");
        require(bot.getPriority() > 0, "a queued person anywhere disables the gate");

        // After the peer slice is consumed and its reply re-arms the gate, the person is still queued.
        Bot after = new Bot();
        after.now = T0;
        after.enqueueEventForSelfTest(Event.InfoMessage.originTagged("Command feedback: done", "owner"));
        after.enqueueEventForSelfTest(new Event.UserMessage("follow me", "owner"));
        armAt(after, 5);
        require(after.peerReplyCooldownUntilForSelfTest() != 0L, "the consumed peer reply re-armed the gate");
        require(after.getPriority() > 0, "a re-armed gate cannot hold while the person remains queued");
    }

    private static void nonPeerHeadSliceIsNotHeld() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        bot.enqueueEventForSelfTest(peer("a peer line"));
        bot.enqueueEventForSelfTest(new Event.InfoMessage("an untagged note"));
        require(bot.getPriority() > 0, "a slice that ends in a note is not peer-only");

        Bot tagged = new Bot();
        tagged.now = T0;
        armAt(tagged, 4);
        tagged.enqueueEventForSelfTest(Event.InfoMessage.originTagged("Command feedback: built", "owner"));
        tagged.enqueueEventForSelfTest(peer("nice build"));
        require(tagged.getPriority() > 0, "a tagged head slice is not peer-only");

        Deque<Event> empty = new ArrayDeque<>();
        require(!AgentConversationData.isPeerOnlyHeadSlice(empty, null), "an empty queue is not peer-only");
    }

    private static void turningOffReleases() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        bot.enqueueEventForSelfTest(peer("wait for me"));
        require(bot.getPriority() == 0, "held while on");
        gate(false, 4, 8.0);
        require(bot.getPriority() > 0, "turning the setting off releases at once");
    }

    private static void existingWaitsStillApply() {
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        bot.enqueueEventForSelfTest(peer("tell me more"));
        bot.now = T0 + 9 * SECOND;
        bot.markSpeakingFor("x".repeat(100));
        require(bot.getPriority() == 0, "an expired peer gate does not bypass the speech pacing");
        bot.clearTtsCooldown();
        require(bot.getPriority() > 0, "dispatchable once the speech pacing ends");
    }

    private static void heldPeerMessageNeverEvicted() {
        Deque<Event> q = new ArrayDeque<>();
        Event head = peer("held peer");
        q.add(head);
        Deque<Event> infos = infos(10);
        Event firstInfo = infos.peekFirst();
        q.addAll(infos);
        AgentConversationData.evictForCapacity(q, true);
        require(q.peekFirst() == head, "the held peer line stays at the head");
        require(q.size() == 10 && !q.contains(firstInfo), "the oldest non-peer event is evicted instead");

        Deque<Event> peersOnly = new ArrayDeque<>();
        for (int i = 0; i < 11; i++) {
            peersOnly.add(peer("peer " + i));
        }
        AgentConversationData.evictForCapacity(peersOnly, true);
        require(peersOnly.size() == 11, "peer lines only: nothing is removed (admitted over the cap)");

        // Through the real enqueue path: a full held queue, then a person arrives.
        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        Event heldLine = peer("the held line");
        bot.enqueueEventForSelfTest(heldLine);
        for (int i = 0; i < 10; i++) {
            bot.enqueueEventForSelfTest(Event.InfoMessage.originTagged("Command feedback: step " + i, "owner"));
        }
        require(bot.getPriority() == 0, "the peer head slice is held");
        require(bot.queuedEventCountForSelfTest() == 11, "queue is full before the person arrives");
        bot.enqueueEventForSelfTest(new Event.UserMessage("hello everyone", "owner"));
        require(bot.getPriority() > 0, "the arriving person releases the gate immediately");
        require(bot.headEvent() == heldLine, "the previously held peer line survives capacity eviction");
        require(bot.queuedEventCountForSelfTest() == 11, "a tagged info was evicted instead");

        // A second arrival before dispatch still keeps the released line.
        bot.enqueueEventForSelfTest(new Event.UserMessage("anyone?", "owner"));
        require(bot.headEvent() == heldLine, "the released line keeps its place until dispatch");

        // Expired cooldown: eviction is today's removeFirst again.
        bot.now = T0 + 8 * SECOND;
        bot.enqueueEventForSelfTest(new Event.UserMessage("still there?", "owner"));
        require(!bot.queueContains(heldLine), "after the cooldown, capacity eviction is unchanged");
    }

    /** cc-source-r1 #3: gate armed, 11 peers, 1 person, then a tagged note. Neither the peers nor the person is evicted. */
    private static void personNeverEvictedForPeers() {
        Deque<Event> helper = new ArrayDeque<>();
        Event peerHead = peer("peer head");
        helper.add(peerHead);
        Event person = new Event.UserMessage("help me", "owner");
        helper.add(person);
        AgentConversationData.evictForCapacity(helper, true);
        require(helper.size() == 2 && helper.contains(person) && helper.contains(peerHead),
                "protected eviction never removes a person message");

        gate(true, 4, 8.0);
        Bot bot = new Bot();
        bot.now = T0;
        armAt(bot, 4);
        Event firstPeer = peer("peer line 0");
        bot.enqueueEventForSelfTest(firstPeer);
        for (int i = 1; i < 11; i++) {
            bot.enqueueEventForSelfTest(peer("peer line " + i));
        }
        require(bot.getPriority() == 0, "the peer-only queue is held");
        Event.UserMessage user = new Event.UserMessage("come back please", "owner");
        bot.enqueueEventForSelfTest(user);
        require(bot.queueContains(user) && bot.queueContains(firstPeer), "the person is admitted over the cap");
        Event tagged = Event.InfoMessage.originTagged("Command feedback: done", "owner");
        bot.enqueueEventForSelfTest(tagged);
        require(bot.queueContains(user), "the tagged note must not evict the only queued person");
        require(bot.queueContains(firstPeer) && bot.queuedEventCountForSelfTest() == 13,
                "every delayed peer line survives too");
        require(bot.getPriority() > 0, "the person is reachable without the peer cooldown");
        AgentConversationData.DispatchSlice slice =
                AgentConversationData.selectDispatchSlice(bot.queuedEventsForSelfTest(), null);
        require(slice.count() == 12 && "owner".equals(slice.lastUserUsername()),
                "the head dispatch slice carries the person");

        // Gate off: today's head eviction, unchanged.
        gate(false, 4, 8.0);
        Bot off = new Bot();
        Event offHead = peer("off peer 0");
        off.enqueueEventForSelfTest(offHead);
        for (int i = 1; i < 11; i++) {
            off.enqueueEventForSelfTest(peer("off peer " + i));
        }
        Event.UserMessage offUser = new Event.UserMessage("come back please", "owner");
        off.enqueueEventForSelfTest(offUser);
        off.enqueueEventForSelfTest(Event.InfoMessage.originTagged("Command feedback: done", "owner"));
        require(off.queuedEventCountForSelfTest() == 11 && !off.queueContains(offHead) && off.queueContains(offUser),
                "gate off: removeFirst eviction is unchanged");
    }

    private static void streakSeamRejectsNegative() {
        Bot bot = new Bot();
        boolean threw = false;
        try {
            bot.setPeerReplyStreakForSelfTest(-1);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        require(threw, "a negative streak must be rejected");
    }

    // --- fixtures ---

    private static void gate(boolean enabled, int threshold, double cooldownSeconds) {
        Player2ServerRuntimeConfig cfg = Player2ServerConfigHolder.get();
        cfg.setPeerTalkRestraintHardGateEnabled(enabled);
        cfg.setPeerTalkRestraintGateThreshold(threshold);
        cfg.setPeerTalkRestraintCooldownSeconds(cooldownSeconds);
    }

    /** Seeds the real streak and records a substantive peer reply, which arms the gate at {@code bot.now}. */
    private static void armAt(Bot bot, int streak) {
        bot.setPeerReplyStreakForSelfTest(streak);
        bot.recordPeerTurnOutcome(true, true);
        require(bot.peerReplyCooldownUntilForSelfTest() != 0L, "fixture: the gate must be armed");
    }

    private static final PeerBot PEER = new PeerBot();

    private static Event.CharacterMessage peer(String text) {
        return new Event.CharacterMessage(text, null, PEER);
    }

    private static Deque<Event> infos(int count) {
        Deque<Event> out = new ArrayDeque<>();
        for (int i = 0; i < count; i++) {
            out.add(new Event.InfoMessage("note " + i));
        }
        return out;
    }

    /** super(null) companion with a fake gate clock; everything else is production code. */
    private static final class Bot extends AgentConversationData {
        long now = T0;

        Bot() {
            super(null);
        }

        @Override public UUID getUUID() { return COMPANION_UUID; }
        @Override public String getName() { return "peer-gate-fixture"; }
        @Override long peerTalkNanoTime() { return now; }

        void peerReplyCooldownReset() {
            recordPeerTurnOutcome(false, false);
        }

        Event headEvent() {
            List<Event> queued = queuedEventsForSelfTest();
            return queued.isEmpty() ? null : queued.get(0);
        }

        boolean queueContains(Event event) {
            for (Event queued : queuedEventsForSelfTest()) {
                if (queued == event) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The peer sender: never speaking, so listener pacing never applies. */
    private static final class PeerBot extends AgentConversationData {
        PeerBot() {
            super(null);
        }

        @Override public UUID getUUID() { return PEER_UUID; }
        @Override public String getName() { return "peer-sender-fixture"; }
    }

    private static void check(String name, Runnable body) {
        body.run();
        System.out.println("  ok " + name);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("PeerTalkRestraintGateSelfTest: " + message);
        }
    }
}
