package com.player2.playerengine.player2api;

import com.player2.playerengine.player2api.AiChatPermission.Admission;
import com.player2.playerengine.player2api.AiChatPermission.Choice;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.manager.ConversationManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;

/** No player text reaches a companion before that player's own yes, through the real chat routing too. */
public final class AiChatPermissionSelfTest {
    private static final long NOW = 1_000_000L;
    private static final UUID ANN = UUID.randomUUID();
    private static final UUID BEN = UUID.randomUUID();
    private static final Set<UUID> NEAR = Set.of(UUID.randomUUID());
    private static int cases;

    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try {
            asksOnceAndHoldsTheMessage();
            stopEndsAWaitingOrder();
            ordinaryWordsAreNoNames();
            nearbyChatNeedsItsOwnYes();
            offIsSilentButReminds();
            answersSurviveARestartAndBadFilesAskAgain();
            routingDeliversOnlyWithPermission();
        } finally {
            com.player2.playerengine.PlayerEngine.shutdownBackgroundExecutors();
        }
        System.out.println("AiChatPermissionSelfTest: " + cases + " checks passed");
    }

    private static void asksOnceAndHoldsTheMessage() throws Exception {
        AiChatPermission store = new AiChatPermission(file());
        Event.UserMessage first = said(ANN, "Ada, hello");
        Admission asked = store.admit(first, NEAR, false, true, NOW);
        check(!asked.deliver() && has(asked.notice(), "ask_named") && has(asked.notice(), "button_allow")
                && has(asked.notice(), "button_off") && !has(asked.notice(), "button_all"), "a first message is held and asked about");
        Event.UserMessage second = said(ANN, "Ada, are you there?");
        check(store.admit(second, NEAR, false, true, NOW + 1_000).notice() == null, "no second question right away");
        check(store.admit(second, NEAR, false, true, NOW + 40_000).notice() != null, "asked again later while unanswered");
        check(!store.admit(said(BEN, "Ada, hi"), NEAR, false, true, NOW).deliver(), "every player is asked for themself");
        check(store.choose(ANN, Choice.NAMED, false, NOW + 41_000).held()
                .equals(new AiChatPermission.Held(second, NEAR, NOW + 40_000)), "the last waiting message goes on after a yes");
        check(store.admit(first, NEAR, false, true, NOW + 42_000).deliver(), "later messages pass");
        check(!store.admit(said(BEN, "Ada, hi"), NEAR, false, true, NOW + 42_000).deliver(), "Ann's yes doesn't count for Ben");
        check(store.choose(BEN, Choice.NAMED, false, NOW + 42_000 + AiChatPermission.HOLD_MS + 1).held() == null,
                "an old waiting message is not sent any more");
        check(!store.admit(new Event.UserMessage("Ada, hi", "Ann"), NEAR, false, true, NOW).deliver(), "no known player, no delivery");
    }

    private static void stopEndsAWaitingOrder() throws Exception {
        AiChatPermission store = new AiChatPermission(file());
        store.admit(said(ANN, "Ada, dig here"), NEAR, false, true, NOW);
        store.forgetHeld(ANN);
        check(store.choose(ANN, Choice.NAMED, false, NOW).held() == null, "an order from before a stop is not sent after it");
        check(has(AiChatPermission.status(null, false), "ask_named") && !has(AiChatPermission.status(Choice.OFF, false), "ask_named"),
                "someone who hasn't answered sees the whole question in the command too");
    }

    private static void ordinaryWordsAreNoNames() {
        check(!CallByNameMentionRouter.callsLoosely("will you trade", "willow"), "an ordinary word is not the start of her name");
        check(CallByNameMentionRouter.callsLoosely("Will, come here", "willow"), "a short form set apart by a comma calls her");
        check(CallByNameMentionRouter.callsLoosely("Elli come here", "ellie"), "one misheard letter still calls her");
        check(CallByNameMentionRouter.callsLoosely("E L L I E come here", "ellie"), "a spelled name still calls her");
    }

    private static void nearbyChatNeedsItsOwnYes() throws Exception {
        AiChatPermission store = new AiChatPermission(file());
        Admission asked = store.admit(said(ANN, "nice weather"), NEAR, true, false, NOW);
        check(!asked.deliver() && has(asked.notice(), "ask_nearby") && has(asked.notice(), "button_all")
                && has(asked.notice(), "button_named"), "nearby chat has its own question");
        check(store.admit(said(ANN, "still nice"), NEAR, true, false, NOW + 90_000).notice() == null, "ordinary chat asks once");
        store.choose(ANN, Choice.NAMED, false, NOW);
        store = new AiChatPermission(file());
        store.choose(ANN, Choice.NAMED, false, NOW);
        Admission widened = store.admit(said(ANN, "nice weather"), NEAR, true, false, NOW);
        check(!widened.deliver() && has(widened.notice(), "ask_nearby"), "a yes for named messages doesn't cover all chat");
        Admission named = store.admit(said(ANN, "Ada, hi"), NEAR, true, true, NOW);
        check(named.deliver() && named.namedOnly(), "named messages still pass, to the named companion only");
        store.choose(ANN, Choice.NAMED, true, NOW);
        Admission quiet = store.admit(said(ANN, "nice weather"), NEAR, true, false, NOW + 1);
        check(!quiet.deliver() && quiet.notice() == null, "someone who chose names only is left alone");
        store.choose(ANN, Choice.ALL, true, NOW);
        Admission all = store.admit(said(ANN, "nice weather"), NEAR, true, false, NOW);
        check(all.deliver() && !all.namedOnly(), "everything passes after 'Allow everything'");
    }

    private static void offIsSilentButReminds() throws Exception {
        AiChatPermission store = new AiChatPermission(file());
        store.admit(said(ANN, "Ada, hello"), NEAR, false, true, NOW);
        check(store.choose(ANN, Choice.OFF, false, NOW).held() == null, "a no drops the waiting message");
        Admission reminded = store.admit(said(ANN, "Ada, hello"), NEAR, false, true, NOW);
        check(!reminded.deliver() && has(reminded.notice(), "off_reminder"), "naming a companion gets a reminder");
        check(store.admit(said(ANN, "Ada, hello"), NEAR, false, true, NOW + 1_000).notice() == null, "but not every time");
        check(store.admit(said(ANN, "hello all"), NEAR, true, false, NOW + 900_000).notice() == null, "ordinary chat gets none");
    }

    private static void answersSurviveARestartAndBadFilesAskAgain() throws Exception {
        Path file = file();
        AiChatPermission store = new AiChatPermission(file);
        check(store.choose(ANN, Choice.ALL, true, NOW).saved() && store.choose(BEN, Choice.OFF, false, NOW).saved(), "saved");
        AiChatPermission again = new AiChatPermission(file);
        check(again.choice(ANN) == Choice.ALL && again.choice(BEN) == Choice.OFF && again.choice(UUID.randomUUID()) == null,
                "answers are read back");
        Files.writeString(file, "{\"players\":{\"" + ANN + "\":{\"choice\":\"all\"");
        AiChatPermission broken = new AiChatPermission(file);
        check(broken.choice(ANN) == null && Files.exists(file.resolveSibling(AiChatPermission.FILE_NAME + ".unreadable")),
                "an unreadable file means nobody said yes, and is kept");
        Path stale = file();
        AiChatPermission before = new AiChatPermission(stale);
        before.choose(ANN, Choice.ALL, true, NOW);
        Files.delete(stale);
        Files.createDirectory(stale); // the next save fails
        check(!before.choose(ANN, Choice.OFF, true, NOW).saved() && new AiChatPermission(stale).choice(ANN) == null,
                "after a failed save an older yes doesn't come back");
        Path blocked = file().resolve("under-a-file.json");
        Files.writeString(blocked.getParent(), "x");
        AiChatPermission unsaved = new AiChatPermission(blocked);
        check(!unsaved.choose(ANN, Choice.NAMED, false, NOW).saved() && unsaved.choice(ANN) == Choice.NAMED,
                "a failed save is reported and counts until the restart");
    }

    private static void routingDeliversOnlyWithPermission() throws Exception {
        try (var f = new AutonomyFixture()) {
            AiChatPermission store = new AiChatPermission(file());
            ConversationManager.ChatRoutingRules previous = ConversationManager.installChatRoutingRulesForSelfTest(
                    new ConversationManager.ChatRoutingRules() {
                        @Override public boolean isNearby(AgentConversationData data, String userName) {
                            return data == f.conversation;
                        }
                        @Override public MinecraftServer serverOf(List<AgentConversationData> nearby) {
                            return f.server;
                        }
                        @Override public AiChatPermission aiChatPermission() {
                            return store;
                        }
                    });
            try {
                ConversationManager.onUserChatMessage(said(f.owner.id, "Ada, SECRET_ONE"));
                f.server.drain();
                check(queued(f).isEmpty(), "nothing is queued before the answer");
                check(!f.controller.getAIPersistantData().copyForAutonomy(new com.google.gson.JsonObject()).getListJSON()
                        .toString().contains("SECRET_ONE"), "nothing is in her history before the answer");
                check(f.owner.lines.stream().anyMatch(line -> has(line, "ask_named")), "the player sees the question");
                AiChatPermission.Held held = store.choose(f.owner.id, Choice.NAMED, false, System.currentTimeMillis()).held();
                ConversationManager.deliverHeld(new AiChatPermission.Held(held.message(), NEAR, held.atMs()));
                check(queued(f).isEmpty(), "a companion the held message wasn't meant for doesn't get it");
                ConversationManager.deliverHeld(held);
                check(queued(f).size() == 1 && queued(f).get(0).message().contains("SECRET_ONE"), "the held message is delivered after a yes");
                f.conversation.dropQueuedMessagesFrom(UUID.randomUUID());
                check(queued(f).size() == 1, "another player's no leaves it alone");
                f.conversation.dropQueuedMessagesFrom(f.owner.id);
                check(queued(f).isEmpty(), "a no removes what no turn has taken yet");
                var config = Player2ServerConfigHolder.copyCurrent();
                config.setCallByNameChat(false);
                Player2ServerConfigHolder.setAndSaveChecked(config);
                ConversationManager.onUserChatMessage(said(f.owner.id, "SECRET_TWO to nobody"));
                check(queued(f).isEmpty(), "unnamed nearby chat stays out after a named-only yes");
                ConversationManager.onUserChatMessage(said(f.owner.id, "Ada, come here"));
                check(queued(f).size() == 1, "a named message is still delivered");
                store.choose(f.owner.id, Choice.ALL, true, System.currentTimeMillis());
                ConversationManager.onUserChatMessage(said(f.owner.id, "lovely evening"));
                check(queued(f).size() == 2, "nearby chat is delivered after 'Allow everything'");
                store.choose(f.owner.id, Choice.OFF, true, System.currentTimeMillis());
                ConversationManager.onUserChatMessage(said(f.owner.id, "Ada, SECRET_THREE"));
                check(queued(f).size() == 2, "nothing is delivered after a no");
            } finally {
                ConversationManager.installChatRoutingRulesForSelfTest(previous);
            }
        }
    }

    private static List<Event.UserMessage> queued(AutonomyFixture f) {
        return f.conversation.queuedEventsForSelfTest().stream().filter(Event.UserMessage.class::isInstance)
                .map(Event.UserMessage.class::cast).toList();
    }

    private static Event.UserMessage said(UUID player, String text) {
        return new Event.UserMessage(text, "Owner", false, player);
    }

    private static Path file() throws Exception {
        return Files.createTempDirectory(Files.createDirectories(Path.of("build", "ai-chat-permission-selftest")), "case-")
                .resolve(AiChatPermission.FILE_NAME);
    }

    private static boolean has(Component text, String key) {
        if (text == null) return false;
        if (text.getContents() instanceof TranslatableContents translated
                && translated.getKey().equals("message.playerengine.ai_chat." + key)) return true;
        return text.getSiblings().stream().anyMatch(part -> has(part, key));
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        cases++;
    }
}
