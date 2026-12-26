package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.MCCommands;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.CommandExecutor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Offline lifecycle fence checks (Part 1c/1d): the real reply handler, the real ticket issuer, the real
 * {@code PlayerEngineController} removal/stop adapters and the real AIPersistantData -> ConversationHistory flush
 * chain. Only the network-free dependencies of the reply (history owner, API service, command executor) are
 * supplied by the fixture; append, dispatch, fencing and ticket checks are production code. No game, no Player2 call.
 */
public final class ConversationLifecycleSelfTest {
    private static final UUID FIXTURE_UUID = UUID.fromString("00000000-0000-0000-0000-00000000c10e");
    private static final long WAIT_SECONDS = 10L;

    private ConversationLifecycleSelfTest() {}

    public static void main(String[] args) {
        runAll();
        System.out.println("ConversationLifecycleSelfTest: all checks passed");
    }

    public static void runAll() {
        try {
            healthyCurrentReplyAppendsAndDispatches();
            for (RemovalKind kind : RemovalKind.values()) {
                replyAfterLifecycleCloseIgnored(kind, false);
                replyAfterLifecycleCloseIgnored(kind, true);
            }
            for (boolean controllerFirst : new boolean[] {true, false}) {
                for (boolean dedicated : new boolean[] {true, false}) {
                    shutdownHandlersEitherOrder(controllerFirst, dedicated);
                }
            }
            nonPersistingCloseBlocksTerminalWrites();
            relocationFenceAdmitsAgainWithFreshTicket();
            relocationFencesCommandCallbacks();
            stopAfterTheReplyWasAccepted();
            relocationRetirementKeepsCallbacksInert();
            rebindSaveIsCheckedAndKeepsHistoryOpen();
            rebindSerializedWithAdmission();
            rebindEveryResultLoadsTarget();
            rebindNeverReopensAfterClose();
            historyNotSavedReportMatrix();
        } catch (Exception failure) {
            AssertionError assertion = new AssertionError("conversation lifecycle self-test failed");
            assertion.initCause(failure);
            throw assertion;
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Fixture factories (public so the same-chain controller self-test in another package can use them)
    // ---------------------------------------------------------------------------------------------------------

    /** Real AIPersistantData around the supplied history, built through its offline-only constructor. */
    public static AIPersistantData lifecycleFixtureData(ConversationHistory history) {
        return new AIPersistantData(history);
    }

    /** A super(null) conversation whose reply handler reads/appends the fixture's real AIPersistantData. */
    public static AgentConversationData lifecycleFixtureConversation(AIPersistantData data) {
        return new FixtureConversation(data);
    }

    /** Cross-package probe: bounded notes queued through the real {@code deferInfo}. */
    public static int fixtureDeferredInfoCount(AgentConversationData conversation) {
        return conversation.deferredInfoCountForSelfTest();
    }

    /** Cross-package probe: a player message through the real ingress, then whether the real ticket issuer starts it. */
    public static boolean fixtureAdmitsNextTurn(AgentConversationData conversation, String text) {
        conversation.enqueueEventForSelfTest(new Event.UserMessage(text, "owner"));
        return conversation.beginTurn() != null;
    }

    enum RemovalKind { INSTANCE, BY_UUID, PRUNE }

    /** Command-id resolution needs only the prefix; no command is registered or run. */
    private static final CommandExecutor PREFIX_ONLY_EXECUTOR = new CommandExecutor(null) {
        @Override
        public String getCommandPrefix() {
            return "@";
        }
    };

    static final class FixtureConversation extends AgentConversationData {
        private final AIPersistantData data;
        private volatile boolean holdBeforeCommit;
        final CountDownLatch paused = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        FixtureConversation(AIPersistantData data) {
            super(null);
            this.data = data;
        }

        @Override
        public UUID getUUID() {
            return FIXTURE_UUID;
        }

        @Override
        public String getName() {
            return "lifecycle-fixture";
        }

        @Override
        AIPersistantData responseHistoryData() {
            return data;
        }

        @Override
        Player2APIService responseApiService() {
            return null;
        }

        @Override
        CommandExecutor decisionCommandExecutor() {
            return PREFIX_ONLY_EXECUTOR;
        }

        @Override
        void beforeResponseCommit() {
            if (holdBeforeCommit) {
                paused.countDown();
                awaitLatch(resume, "held reply was never released");
            }
        }

        void holdBeforeCommit() {
            holdBeforeCommit = true;
        }
    }

    /** One companion: file-backed history, real AIPersistantData, fixture conversation and owned registries. */
    static final class Fixture {
        final Path file;
        final ConversationHistory history;
        final AIPersistantData data;
        final FixtureConversation conversation;
        final List<Event.CharacterMessage> dispatched = Collections.synchronizedList(new ArrayList<>());
        final List<String> playerErrors = Collections.synchronizedList(new ArrayList<>());
        final Object controllerToken = new Object();
        final Object apiToken = new Object();
        final Map<UUID, Object> apiRegistry = new HashMap<>();
        final Map<UUID, Object> controllerRegistry = new HashMap<>();
        final AtomicInteger closeCalls = new AtomicInteger();
        final AtomicInteger terminalCleanups = new AtomicInteger();
        final AtomicReference<ConversationHistory.SaveResult> closeResult = new AtomicReference<>();
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Throwable> replyFailure = new AtomicReference<>();
        Event.UserMessage lastUser;

        Fixture(Path file) {
            this(file, AIPersistantData::new);
        }

        Fixture(Path file, Function<ConversationHistory, AIPersistantData> dataFactory) {
            this.file = file;
            this.history = new ConversationHistory("system", file);
            this.data = dataFactory.apply(history);
            this.conversation = new FixtureConversation(data);
            apiRegistry.put(FIXTURE_UUID, apiToken);
            controllerRegistry.put(FIXTURE_UUID, controllerToken);
            // A fresh conversation answers its first reply as the greeting gesture; consume it like production.
            reply(beginUserTurn("fixture-greeting-user"), "fixture-greeting-reply");
            require(dispatched.size() == 1, "the fixture greeting turn must dispatch once");
            dispatched.clear();
        }

        /** Queues a user message through the real ingress, starts the real turn and admits its history entry. */
        AgentConversationData.TurnStart beginUserTurn(String text) {
            lastUser = new Event.UserMessage(text, "owner");
            conversation.enqueueEventForSelfTest(lastUser);
            AgentConversationData.TurnStart turn = conversation.beginTurn();
            require(turn != null, "the fixture turn must start through the real ticket issuer");
            require(history.tryAddUserMessage(text, false, null) == ConversationHistory.AdmissionResult.ADDED,
                    "the unsaved fixture turn must be admitted");
            return turn;
        }

        void reply(AgentConversationData.TurnStart turn, String text) {
            JsonObject response = new JsonObject();
            response.addProperty("message", text);
            // follow-up=true skips mood and the three retry branches; no command, marker or decision scope.
            conversation.handleLlmResponse(response, lastUser, "owner", dispatched::add, playerErrors::add,
                    null, null, lastUser, true, false, turn.ticket(), null);
        }

        /** The real ordered close chain, as the controller's close consumer would run it. */
        Consumer<Object> closeConsumer(String reason) {
            return controller -> {
                closeCalls.incrementAndGet();
                order.add(controllerRegistry.containsKey(FIXTURE_UUID) ? "close_registered" : "close_unregistered");
                closeResult.set(PlayerEngineController.closeLifecycleResources(data, conversation,
                        () -> {
                            terminalCleanups.incrementAndGet();
                            order.add(conversation.isLifecycleClosed() ? "terminal_after_fence" : "terminal_unfenced");
                        },
                        () -> order.add("scanner_" + (history.isClosed() ? history.closeResult() : "open")),
                        reason));
            };
        }

        void close(RemovalKind kind) {
            Consumer<Object> close = closeConsumer("controller_" + kind.name().toLowerCase());
            Consumer<UUID> owned = uuid -> order.add("owned_state");
            switch (kind) {
                case INSTANCE -> PlayerEngineController.unregisterLifecycleAuthority(FIXTURE_UUID, controllerToken,
                        apiToken, apiRegistry, controllerRegistry, close, () -> owned.accept(FIXTURE_UUID));
                case BY_UUID -> PlayerEngineController.unregisterLifecycleAuthorityByUuid(FIXTURE_UUID, apiRegistry,
                        controllerRegistry, controller -> apiToken, close, owned);
                case PRUNE -> PlayerEngineController.pruneLifecycleAuthorities(apiRegistry, controllerRegistry,
                        (uuid, controller) -> controller == controllerToken, controller -> apiToken, close, owned);
            }
        }

        boolean historyContains(String text) {
            return history.getListJSON().stream().anyMatch(row -> row.has("content")
                    && row.get("content").getAsString().contains(text));
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Checks
    // ---------------------------------------------------------------------------------------------------------

    /** Mandatory positive control: the same fixture and reply append once and dispatch once while open. */
    private static void healthyCurrentReplyAppendsAndDispatches() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-healthy-");
        try {
            Fixture direct = new Fixture(dir.resolve("direct.jsonl"));
            AgentConversationData.TurnStart turn = direct.beginUserTurn("healthy-user");
            direct.reply(turn, "healthy-reply-text");
            requireHealthy(direct, "healthy-reply-text");

            Fixture held = new Fixture(dir.resolve("held.jsonl"));
            AgentConversationData.TurnStart heldTurn = held.beginUserTurn("held-user");
            held.conversation.holdBeforeCommit();
            Thread replier = startReply(held, heldTurn, "held-healthy-reply");
            awaitLatch(held.conversation.paused, "the held reply never reached its commit hook");
            held.conversation.resume.countDown();
            join(replier);
            requireNoReplyFailure(held);
            requireHealthy(held, "held-healthy-reply");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    private static void requireHealthy(Fixture fixture, String replyText) {
        long appended = fixture.history.getListJSON().stream().filter(row -> "assistant".equals(
                row.has("role") ? row.get("role").getAsString() : "")
                && replyText.equals(row.get("content").getAsString())).count();
        require(appended == 1, "a current reply must append its exact assistant text once");
        require(fixture.dispatched.size() == 1 && replyText.equals(fixture.dispatched.get(0).message()),
                "a current reply must deliver exactly one CharacterMessage through the real handler");
        require(!fixture.conversation.isProcessingForSelfTest(), "a committed reply must release its turn");
    }

    /**
     * A reply paused right before its final commit monitor; the companion is closed through the real removal adapter;
     * then the reply, a delayed error and a command continuation resume. Nothing reaches history or dispatch after
     * the final flush, the pre-fence turn is on disk (healthy) or the bytes are untouched (receipt doubt).
     */
    private static void replyAfterLifecycleCloseIgnored(RemovalKind kind, boolean receiptDoubt) throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-held-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            if (receiptDoubt) writeReceiptDoubtFile(file);
            Fixture fixture = new Fixture(file);
            byte[] doubtBytes = receiptDoubt ? Files.readAllBytes(file) : null;
            String unsaved = "unsaved-turn-" + kind;
            AgentConversationData.TurnStart turn = fixture.beginUserTurn(unsaved);
            fixture.conversation.holdBeforeCommit();
            Thread replier = startReply(fixture, turn, "late-reply-" + kind);
            awaitLatch(fixture.conversation.paused, "the held reply never reached its commit hook");

            fixture.close(kind);
            List<JsonObject> afterFlush = fixture.history.getListJSON();
            byte[] bytesAfterFlush = Files.exists(file) ? Files.readAllBytes(file) : new byte[0];

            fixture.conversation.resume.countDown();
            join(replier);
            requireNoReplyFailure(fixture);
            fixture.conversation.handleModelErrorForTurn(turn.ticket(), turn.origin(),
                    "Player2 request failed", fixture.playerErrors::add);
            fixture.conversation.onCommandFinish(
                    new AgentSideEffects.CommandExecutionStopReason.Finished("idle", null));

            require(fixture.dispatched.isEmpty(), kind + ": a held reply must not dispatch after the close");
            require(fixture.playerErrors.isEmpty(), kind + ": a delayed error must not reach the player after the close");
            require(fixture.history.getListJSON().equals(afterFlush) && !fixture.historyContains("late-reply-"),
                    kind + ": no history mutation may follow the final flush");
            require(fixture.conversation.queuedEventCountForSelfTest() == 0,
                    kind + ": a late command completion must not queue work after the close");
            require(Arrays.equals(bytesAfterFlush, Files.readAllBytes(file)),
                    kind + ": the file must not change after the final flush");
            require(fixture.closeCalls.get() == 1 && fixture.terminalCleanups.get() == 1,
                    kind + ": the close chain must run once");
            require(fixture.order.equals(List.of("close_registered", "terminal_after_fence",
                            "scanner_" + fixture.closeResult.get(), "owned_state")),
                    kind + ": order must be registered close -> fenced terminal cleanup -> flush -> scanner -> owned removal, was "
                            + fixture.order);
            require(!fixture.controllerRegistry.containsKey(FIXTURE_UUID)
                            && !fixture.apiRegistry.containsKey(FIXTURE_UUID),
                    kind + ": the owned registry entries must be removed after the flush");
            if (receiptDoubt) {
                require(fixture.closeResult.get() == ConversationHistory.SaveResult.DURABILITY_DISABLED,
                        kind + ": receipt doubt must report DURABILITY_DISABLED");
                require(Arrays.equals(doubtBytes, Files.readAllBytes(file)),
                        kind + ": receipt doubt must leave the file bytes exactly unchanged");
            } else {
                require(fixture.closeResult.get() == ConversationHistory.SaveResult.SAVED,
                        kind + ": a healthy close must report SAVED");
                require(Files.readString(file, StandardCharsets.UTF_8).contains(unsaved),
                        kind + ": the pre-fence turn must be on disk");
            }

            // Second close (a repeated stop handler or later removal): no second teardown and no new write.
            fixture.controllerRegistry.put(FIXTURE_UUID, fixture.controllerToken);
            fixture.apiRegistry.put(FIXTURE_UUID, fixture.apiToken);
            fixture.close(kind);
            require(fixture.terminalCleanups.get() == 1, kind + ": a second close must not tear down again");
            require(Arrays.equals(bytesAfterFlush, Files.readAllBytes(file)),
                    kind + ": a second close must not write");

            // A stale identity never removes a successor published on the same UUID.
            Object successor = new Object();
            fixture.controllerRegistry.put(FIXTURE_UUID, successor);
            PlayerEngineController.unregisterLifecycleAuthority(FIXTURE_UUID, fixture.controllerToken,
                    fixture.apiToken, fixture.apiRegistry, fixture.controllerRegistry, controller -> { }, () -> { });
            require(fixture.controllerRegistry.get(FIXTURE_UUID) == successor,
                    kind + ": a stale identity must preserve the successor");

            // A later despawn/reset cannot reopen the conversation.
            fixture.conversation.resetForClear();
            fixture.conversation.enqueueEventForSelfTest(new Event.UserMessage("after reset", "owner"));
            require(fixture.conversation.isLifecycleClosed()
                            && fixture.conversation.queuedEventCountForSelfTest() == 0
                            && fixture.conversation.getPriority() == 0
                            && fixture.conversation.beginTurn() == null,
                    kind + ": reset must not reopen a lifecycle-closed conversation");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** Both SERVER_STOPPING registrations in either order, dedicated and integrated: one fence and flush, first. */
    private static void shutdownHandlersEitherOrder(boolean controllerFirst, boolean dedicated) throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-stop-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            Fixture fixture = new Fixture(file);
            AgentConversationData.TurnStart turn = fixture.beginUserTurn("stop-unsaved-turn");
            // The reply is paused right before its commit lock while both stop handlers run.
            fixture.conversation.holdBeforeCommit();
            Thread replier = startReply(fixture, turn, "reply-after-stop");
            awaitLatch(fixture.conversation.paused, "the held reply never reached its commit hook");
            Object scope = new Object();
            Runnable controllerHandler = () -> PlayerEngineController.closeServerLifecycleAuthorities(scope,
                    fixture.apiRegistry, fixture.controllerRegistry, (controller, server) -> server == scope,
                    controller -> fixture.apiToken, fixture.closeConsumer("server_stopping"),
                    uuid -> fixture.order.add("owned_state"));
            Runnable commandsHandler = () -> MCCommands.runServerStoppingCleanup(controllerHandler, () -> {
                fixture.order.add(fixture.conversation.isLifecycleClosed() ? "remaining_after_close"
                        : "remaining_before_close");
                if (dedicated) fixture.conversation.resetForClear();
            });
            if (controllerFirst) {
                controllerHandler.run();
                commandsHandler.run();
            } else {
                commandsHandler.run();
                controllerHandler.run();
            }
            byte[] bytesAfterStop = Files.readAllBytes(file);
            fixture.conversation.resume.countDown();
            join(replier);
            requireNoReplyFailure(fixture);
            String label = "stop(controllerFirst=" + controllerFirst + ", dedicated=" + dedicated + ")";
            require(fixture.closeCalls.get() == 1 && fixture.terminalCleanups.get() == 1,
                    label + ": exactly one fence and flush across both handlers");
            require(fixture.closeResult.get() == ConversationHistory.SaveResult.SAVED
                            && Files.readString(file, StandardCharsets.UTF_8).contains("stop-unsaved-turn"),
                    label + ": the pre-stop turn must be saved");
            require(fixture.order.contains("remaining_after_close") && !fixture.order.contains("remaining_before_close"),
                    label + ": the common close must run before the remaining stop cleanup");
            require(fixture.dispatched.isEmpty() && !fixture.historyContains("reply-after-stop"),
                    label + ": a reply paused before its commit lock must not commit after stop");
            require(Arrays.equals(bytesAfterStop, Files.readAllBytes(file)),
                    label + ": the released reply must not write after the stop flush");
            fixture.conversation.enqueueEventForSelfTest(new Event.UserMessage("after stop", "owner"));
            require(fixture.conversation.getPriority() == 0 && fixture.conversation.beginTurn() == null,
                    label + ": the queue reset must not reopen the conversation");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** 1d: the non-persisting close blocks writes before terminal cleanup, even on the eighth-entry boundary. */
    private static void nonPersistingCloseBlocksTerminalWrites() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-discard-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            Fixture fixture = new Fixture(file);
            fixture.history.addUserMessage("canonical-before-discard", null);
            fixture.history.saveNow();
            byte[] canonical = Files.readAllBytes(file);
            ConversationHistory.SaveResult result = PlayerEngineController.closeLifecycleResources(
                    fixture.data, fixture.conversation,
                    () -> {
                        // Terminal cleanup appends until an assistant append lands on a save boundary.
                        for (int i = 0; i < 8; i++) {
                            fixture.history.addUserMessage("terminal-user-" + i, null);
                            fixture.history.addAssistantMessage("terminal-assistant-" + i, null);
                        }
                    },
                    () -> { }, "discard", false);
            require(result == ConversationHistory.SaveResult.SKIPPED, "the non-persisting close must report SKIPPED");
            require(Arrays.equals(canonical, Files.readAllBytes(file)),
                    "terminal-cleanup appends after a skip-save must leave the canonical bytes unchanged");
            require(fixture.data.flushHistoryForLifecycle("controller_unregistered")
                            == ConversationHistory.SaveResult.SKIPPED
                            && fixture.data.saveHistoryNowChecked() == ConversationHistory.SaveResult.SKIPPED,
                    "a later preserving close or checked save keeps the cached SKIPPED without I/O");
            fixture.data.saveHistoryNow();
            require(Arrays.equals(canonical, Files.readAllBytes(file)), "a later void save must not write");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /**
     * 1d relocation gate: blocks admission and pre-fence callbacks, lets the bounded deferInfo note through, and its
     * release issues a fresh ticket so the next player message is admitted and reaches disk (history stays open).
     */
    private static void relocationFenceAdmitsAgainWithFreshTicket() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-relocation-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            Fixture fixture = new Fixture(file);
            AgentConversationData.TurnStart preFence = fixture.beginUserTurn("before-relocation");
            fixture.conversation.beginRelocationFence();
            fixture.conversation.enqueueEventForSelfTest(new Event.UserMessage("during relocation", "owner"));
            require(fixture.conversation.queuedEventCountForSelfTest() == 0 && fixture.conversation.getPriority() == 0
                            && fixture.conversation.beginTurn() == null,
                    "the relocation fence must stop ordinary admission");
            require(fixture.conversation.deferInfo(new Event.InfoMessage("relocation failure note")),
                    "the relocation fence must let the bounded deferInfo note through");
            require(fixture.data.saveHistoryNowChecked() == ConversationHistory.SaveResult.SAVED,
                    "the relocation's one checked save must be non-closing");
            fixture.reply(preFence, "pre-fence-reply");
            require(fixture.dispatched.isEmpty(), "a pre-fence reply must not commit while relocating");
            require(fixture.conversation.releaseRelocationFence() && !fixture.conversation.releaseRelocationFence(),
                    "the relocation fence must release exactly once");
            fixture.reply(preFence, "pre-fence-reply-after-release");
            require(fixture.dispatched.isEmpty(), "the released fence must issue a fresh ticket for later turns");
            AgentConversationData.TurnStart next = fixture.beginUserTurn("after-relocation-user");
            fixture.reply(next, "after-relocation-reply");
            require(fixture.dispatched.size() == 1, "the companion must admit the next player message after release");
            require(fixture.data.saveHistoryNowChecked() == ConversationHistory.SaveResult.SAVED
                            && Files.readString(file, StandardCharsets.UTF_8).contains("after-relocation-reply"),
                    "after a failed relocation the next admitted entry must reach disk");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** 1d owner rebind: one checked, non-closing save of the old history for every result. */
    private static void rebindSaveIsCheckedAndKeepsHistoryOpen() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-rebind-");
        try {
            ConversationHistory healthy = new ConversationHistory("system", dir.resolve("healthy.jsonl"));
            healthy.addUserMessage("rebind-tail", null);
            require(AIPersistantData.rebindSaveOldHistory(healthy) == ConversationHistory.SaveResult.SAVED
                            && !healthy.isClosed()
                            && Files.readString(dir.resolve("healthy.jsonl")).contains("rebind-tail"),
                    "a healthy rebind save must write once and leave the history open");
            require(AIPersistantData.rebindSaveOldHistory(new ConversationHistory("system"))
                            == ConversationHistory.SaveResult.NO_FILE,
                    "a null-path fallback has no disk tail to carry");
            Path doubtFile = dir.resolve("doubt.jsonl");
            writeReceiptDoubtFile(doubtFile);
            byte[] doubtBytes = Files.readAllBytes(doubtFile);
            ConversationHistory doubt = new ConversationHistory("system", doubtFile);
            require(AIPersistantData.rebindSaveOldHistory(doubt) == ConversationHistory.SaveResult.DURABILITY_DISABLED
                            && Arrays.equals(doubtBytes, Files.readAllBytes(doubtFile)) && !doubt.isClosed(),
                    "a receipt-doubt rebind save must refuse without repairing metadata");
            Path parentIsFile = dir.resolve("not-a-directory");
            Files.writeString(parentIsFile, "x", StandardCharsets.UTF_8);
            require(AIPersistantData.rebindSaveOldHistory(
                            new ConversationHistory("system", parentIsFile.resolve("c.jsonl")))
                            == ConversationHistory.SaveResult.WRITE_FAILED,
                    "a failed rebind save must report WRITE_FAILED and continue");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /**
     * cc-source-r1 #2: relocation fences command-callback authority too. Callbacks captured before the fence stay
     * inert during it and after a failed relocation's release; an untagged completion is inert during the fence; a
     * callback captured after release works.
     */
    private static void relocationFencesCommandCallbacks() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-relocation-callbacks-");
        try {
            Fixture fixture = new Fixture(dir.resolve("conversation.jsonl"));
            FixtureConversation conversation = fixture.conversation;
            Consumer<AgentSideEffects.CommandExecutionStopReason> duringFence =
                    conversation.captureCommandExecutionCallback();
            Consumer<AgentSideEffects.CommandExecutionStopReason> afterRelease =
                    conversation.captureCommandExecutionCallback();
            conversation.beginRelocationFence();
            duringFence.accept(new AgentSideEffects.CommandExecutionStopReason.Error("mine_during", "blocked"));
            conversation.onCommandFinish(
                    new AgentSideEffects.CommandExecutionStopReason.Error("untagged_during", "blocked"));
            require(conversation.queuedEventCountForSelfTest() == 0 && conversation.deferredInfoCountForSelfTest() == 0,
                    "a completion during the relocation fence must not queue work or notes");
            // Failed relocation: release, then the other pre-fence completion arrives.
            require(conversation.releaseRelocationFence(), "the fence must release once");
            afterRelease.accept(new AgentSideEffects.CommandExecutionStopReason.Error("mine_after", "late"));
            require(conversation.queuedEventCountForSelfTest() == 0 && conversation.deferredInfoCountForSelfTest() == 0,
                    "a callback captured before relocation must stay inert after a failed relocation's release");
            Consumer<AgentSideEffects.CommandExecutionStopReason> fresh = conversation.captureCommandExecutionCallback();
            fresh.accept(new AgentSideEffects.CommandExecutionStopReason.Error("mine_fresh", "new"));
            require(conversation.queuedEventCountForSelfTest() == 1,
                    "a callback captured after release must work (its failure feedback is queued)");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** The player's stop comes when the reply is accepted, but its command is not on its way yet. */
    private static void stopAfterTheReplyWasAccepted() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-stop-accepted-");
        try {
            for (boolean stop : new boolean[]{true, false}) {
                Fixture fixture = new Fixture(dir.resolve(stop + ".jsonl"));
                FixtureConversation conversation = fixture.conversation;
                JsonObject response = new JsonObject();
                response.addProperty("message", "");
                response.addProperty("command", "mine stone");
                List<Boolean> stopped = new ArrayList<>();
                AgentConversationData.TurnStart turn = fixture.beginUserTurn("mine some stone");
                conversation.handleLlmResponse(response, fixture.lastUser, "owner", accepted -> {
                    if (stop) conversation.cancelPendingModelActionsForOperatorStop();
                    stopped.add(conversation.captureModelCommandDispatch().stopped().getAsBoolean());
                }, fixture.playerErrors::add, null, null, fixture.lastUser, true, false, turn.ticket(), null);
                require(stopped.equals(List.of(stop)), "stopped: " + stop + ", but the command thinks " + stopped);
            }
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /**
     * Successful relocation: A stays fenced and is retired through the real non-persisting close. A pre-fence callback
     * stays inert, terminal cleanup still runs once, and the history closes as SKIPPED with no further write.
     */
    private static void relocationRetirementKeepsCallbacksInert() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-relocation-retire-");
        try {
            Path file = dir.resolve("conversation.jsonl");
            Fixture fixture = new Fixture(file);
            Consumer<AgentSideEffects.CommandExecutionStopReason> captured =
                    fixture.conversation.captureCommandExecutionCallback();
            fixture.conversation.beginRelocationFence();
            require(fixture.data.saveHistoryNowChecked() == ConversationHistory.SaveResult.SAVED,
                    "the relocation's checked save");
            byte[] saved = Files.readAllBytes(file);
            AtomicInteger cleanups = new AtomicInteger();
            ConversationHistory.SaveResult retired = PlayerEngineController.closeLifecycleResources(fixture.data,
                    fixture.conversation, cleanups::incrementAndGet, () -> { }, "discard", false);
            captured.accept(new AgentSideEffects.CommandExecutionStopReason.Error("mine_retired", "late"));
            fixture.conversation.onCommandFinish(
                    new AgentSideEffects.CommandExecutionStopReason.Error("untagged_retired", "late"));
            require(retired == ConversationHistory.SaveResult.SKIPPED && cleanups.get() == 1,
                    "the retirement close must be non-persisting and run terminal cleanup once");
            require(fixture.conversation.queuedEventCountForSelfTest() == 0
                            && fixture.conversation.deferredInfoCountForSelfTest() == 0,
                    "a pre-fence callback must stay inert after retirement");
            require(Arrays.equals(saved, Files.readAllBytes(file)), "retirement must not write after the relocation save");
            fixture.conversation.enqueueEventForSelfTest(new Event.UserMessage("after retirement", "owner"));
            require(fixture.conversation.isLifecycleClosed() && fixture.conversation.beginTurn() == null,
                    "a retired conversation stays closed and admits nothing");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /**
     * cc-source-r1 #1: the real rebind is paused between its copy/construction and its publication while a reply
     * commit and a queue-drain admission arrive. Both wait for the rebind and land in the new history, so a missing
     * target cannot lose an admitted turn.
     */
    private static void rebindSerializedWithAdmission() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-rebind-race-");
        try {
            Path oldFile = dir.resolve("fallback.jsonl");
            Path target = dir.resolve("owners").resolve("owner").resolve("conversation.jsonl");
            CountDownLatch rebindPaused = new CountDownLatch(1);
            CountDownLatch rebindResume = new CountDownLatch(1);
            AtomicBoolean armed = new AtomicBoolean();
            Fixture fixture = new Fixture(oldFile, history -> new AIPersistantData(history) {
                @Override
                void beforeRebindPublish() {
                    if (armed.get()) {
                        rebindPaused.countDown();
                        awaitLatch(rebindResume, "the paused rebind was never released");
                    }
                }
            });
            AgentConversationData.TurnStart turn = fixture.beginUserTurn("admitted-before-rebind");
            armed.set(true);
            AtomicReference<ConversationHistory.SaveResult> rebindResult = new AtomicReference<>();
            Thread rebinder = new Thread(() -> rebindResult.set(
                    fixture.data.rebindHistoryIfChanged(target, path -> { }, "system")), "lifecycle-rebind");
            rebinder.setDaemon(true);
            rebinder.start();
            awaitLatch(rebindPaused, "the rebind never reached its publication hook");
            require(Files.exists(target), "the missing target was copied before publication");

            Thread replier = startReply(fixture, turn, "reply-during-rebind");
            Deque<Event> drained = new ArrayDeque<>();
            drained.add(new Event.UserMessage("drained-during-rebind", "owner"));
            Thread drainer = new Thread(
                    () -> fixture.data.drainEventsToCurrentHistory(drained, null, new ArrayList<>()), "lifecycle-drain");
            drainer.setDaemon(true);
            drainer.start();
            awaitBlocked(replier, "the reply commit must wait for the rebind");
            awaitBlocked(drainer, "history admission must wait for the rebind");
            require(fixture.dispatched.isEmpty(), "the reply must not commit while the rebind holds history authority");
            rebindResume.countDown();
            join(rebinder);
            join(replier);
            join(drainer);
            requireNoReplyFailure(fixture);
            require(rebindResult.get() == ConversationHistory.SaveResult.SAVED, "the old history's checked save");
            require(target.equals(fixture.data.getConversationHistoryFile()), "the target history is published");
            require(fixture.dispatched.size() == 1, "the reply commits once after the rebind");
            require(fixture.data.saveHistoryNowChecked() == ConversationHistory.SaveResult.SAVED,
                    "the rebound history saves");
            require(historyContainsFile(target, "admitted-before-rebind"),
                    "the admitted turn reaches the missing target");
            require(historyContainsFile(target, "reply-during-rebind")
                            && historyContainsFile(target, "drained-during-rebind"),
                    "entries arriving during the rebind land in the new history");
            require(!historyContainsFile(oldFile, "reply-during-rebind"),
                    "nothing is appended to the old history after its save");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** Every old-history save result continues the rebind and loads the target; an existing target wins. */
    private static void rebindEveryResultLoadsTarget() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-rebind-results-");
        try {
            // SAVED: the missing target gets the saved old tail.
            ConversationHistory saved = new ConversationHistory("system", dir.resolve("saved-old.jsonl"));
            saved.addUserMessage("saved-old-tail", null);
            rebindCase(saved, dir.resolve("t-saved").resolve("c.jsonl"), ConversationHistory.SaveResult.SAVED,
                    "saved-old-tail", null);
            // NO_FILE: an in-memory fallback has nothing on disk; the target starts empty and works.
            ConversationHistory memory = new ConversationHistory("system");
            memory.addUserMessage("memory-only-tail", null);
            rebindCase(memory, dir.resolve("t-nofile").resolve("c.jsonl"), ConversationHistory.SaveResult.NO_FILE,
                    null, "memory-only-tail");
            // DURABILITY_DISABLED: the bytes on disk are copied unchanged; the unsaved tail is not.
            Path doubtFile = dir.resolve("doubt-old.jsonl");
            writeReceiptDoubtFile(doubtFile);
            ConversationHistory doubt = new ConversationHistory("system", doubtFile);
            doubt.addUserMessage("doubt-unsaved-tail", null);
            rebindCase(doubt, dir.resolve("t-doubt").resolve("c.jsonl"),
                    ConversationHistory.SaveResult.DURABILITY_DISABLED, "doubt-seed", "doubt-unsaved-tail");
            // WRITE_FAILED: nothing to copy; the target starts empty and works.
            Path parentIsFile = dir.resolve("not-a-directory");
            Files.writeString(parentIsFile, "x", StandardCharsets.UTF_8);
            ConversationHistory failed = new ConversationHistory("system", parentIsFile.resolve("c.jsonl"));
            failed.addUserMessage("failed-unsaved-tail", null);
            rebindCase(failed, dir.resolve("t-failed").resolve("c.jsonl"), ConversationHistory.SaveResult.WRITE_FAILED,
                    null, "failed-unsaved-tail");
            // An existing target wins: the old history is not merged in.
            Path existing = dir.resolve("t-existing").resolve("c.jsonl");
            ConversationHistory targetOwner = new ConversationHistory("system", existing);
            targetOwner.addUserMessage("existing-target-row", null);
            targetOwner.saveNow();
            ConversationHistory old = new ConversationHistory("system", dir.resolve("existing-old.jsonl"));
            old.addUserMessage("old-scope-row", null);
            rebindCase(old, existing, ConversationHistory.SaveResult.SAVED, "existing-target-row", "old-scope-row");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** The production rebind sequence (rebind, prompt refresh, report to the same controller) for one old history. */
    private static void rebindCase(ConversationHistory oldHistory, Path target, ConversationHistory.SaveResult expected,
            String mustContain, String mustNotContain) throws Exception {
        AIPersistantData data = new AIPersistantData(oldHistory);
        AgentConversationData conversation = new FixtureConversation(data);
        ReportProbe probe = new ReportProbe();
        AtomicInteger refreshes = new AtomicInteger();
        ConversationHistory.SaveResult result = PlayerEngineController.rebindOwnerHistoryAndReport(
                () -> data.rebindHistoryIfChanged(target, path -> { }, "system"), refreshes::incrementAndGet,
                saveResult -> probe.report(saveResult, true, conversation));
        String label = "rebind(" + expected + ")";
        require(result == expected, label + ": result was " + result);
        require(target.equals(data.getConversationHistoryFile()) && !data.isHistoryClosed() && refreshes.get() == 1,
                label + ": every result continues to the published, open target history");
        int reports = expected == ConversationHistory.SaveResult.SAVED ? 0 : 1;
        require(probe.lines.size() == reports && probe.notes.size() == reports,
                label + ": the same controller gets exactly one report for a refused save, none for SAVED");
        data.addAssistantMessage("after-rebind-" + expected, null);
        ConversationHistory.SaveResult next = data.saveHistoryNowChecked();
        if (expected != ConversationHistory.SaveResult.DURABILITY_DISABLED) {
            require(next == ConversationHistory.SaveResult.SAVED
                            && historyContainsFile(target, "after-rebind-" + expected),
                    label + ": the target history admits and saves the next entry");
        }
        if (mustContain != null) {
            require(historyContainsFile(target, mustContain), label + ": the target must hold " + mustContain);
        }
        if (mustNotContain != null) {
            require(!historyContainsFile(target, mustNotContain), label + ": the target must not hold " + mustNotContain);
        }
    }

    /** No rebind after a close: the closed history is never reopened or swapped. */
    private static void rebindNeverReopensAfterClose() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-rebind-closed-");
        try {
            Fixture fixture = new Fixture(dir.resolve("old.jsonl"));
            fixture.close(RemovalKind.INSTANCE);
            Path target = dir.resolve("target").resolve("c.jsonl");
            require(fixture.data.rebindHistoryIfChanged(target, path -> { }, "system") == null
                            && fixture.file.equals(fixture.data.getConversationHistoryFile())
                            && fixture.data.isHistoryClosed() && !Files.exists(target),
                    "a closed history must not be rebound or reopened");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /**
     * cc-source-r1 F1: the hand-over report through the production helper. A refused save with a live owner and an
     * open conversation gives exactly one keyed player line and one raw-English deferred note; anything else gives
     * nothing.
     */
    private static void historyNotSavedReportMatrix() throws Exception {
        Path dir = Files.createTempDirectory("playerengine-lifecycle-report-");
        try {
            for (ConversationHistory.SaveResult refused : new ConversationHistory.SaveResult[] {
                    ConversationHistory.SaveResult.NO_FILE, ConversationHistory.SaveResult.DURABILITY_DISABLED,
                    ConversationHistory.SaveResult.STALE_AUTHORITY, ConversationHistory.SaveResult.WRITE_FAILED,
                    ConversationHistory.SaveResult.NO_HISTORY}) {
                Fixture fixture = new Fixture(dir.resolve("report-" + refused + ".jsonl"));
                ReportProbe probe = new ReportProbe();
                int before = fixture.conversation.deferredInfoCountForSelfTest();
                require(probe.report(refused, true, fixture.conversation), refused + ": must be delivered");
                require(probe.lines.size() == 1
                                && probe.lines.get(0).getContents() instanceof TranslatableContents contents
                                && PlayerEngineController.HISTORY_NOT_SAVED_KEY.equals(contents.getKey()),
                        refused + ": exactly one keyed player line");
                require(probe.notes.size() == 1
                                && PlayerEngineController.HISTORY_NOT_SAVED_MODEL_NOTE.equals(probe.notes.get(0).message())
                                && fixture.conversation.deferredInfoCountForSelfTest() == before + 1,
                        refused + ": exactly one raw-English deferred model note");
            }
            Fixture open = new Fixture(dir.resolve("report-open.jsonl"));
            for (ConversationHistory.SaveResult silent : new ConversationHistory.SaveResult[] {
                    ConversationHistory.SaveResult.SAVED, ConversationHistory.SaveResult.SKIPPED, null}) {
                ReportProbe probe = new ReportProbe();
                require(!probe.report(silent, true, open.conversation) && probe.isSilent(), silent + ": no report");
            }
            ReportProbe offline = new ReportProbe();
            require(!offline.report(ConversationHistory.SaveResult.WRITE_FAILED, false, open.conversation)
                    && offline.isSilent(), "owner offline or removed: no report");
            ReportProbe missing = new ReportProbe();
            require(!missing.report(ConversationHistory.SaveResult.WRITE_FAILED, true, null) && missing.isSilent(),
                    "no live conversation: no report");
            Fixture closed = new Fixture(dir.resolve("report-closed.jsonl"));
            closed.close(RemovalKind.INSTANCE);
            ReportProbe afterClose = new ReportProbe();
            require(!afterClose.report(ConversationHistory.SaveResult.WRITE_FAILED, true, closed.conversation)
                    && afterClose.isSilent(), "closed conversation: no report");
        } finally {
            ConversationHistoryRetentionSelfTest.deleteTree(dir);
        }
    }

    /** Player and model sinks around the production report helper; the model sink also runs the real deferInfo. */
    private static final class ReportProbe {
        final List<Component> lines = new ArrayList<>();
        final List<Event.InfoMessage> notes = new ArrayList<>();

        boolean report(ConversationHistory.SaveResult result, boolean ownerLive, AgentConversationData conversation) {
            return PlayerEngineController.reportHistoryNotSaved(result, () -> ownerLive, () -> conversation, lines::add,
                    (receiver, note) -> notes.add(note) && receiver.deferInfo(note));
        }

        boolean isSilent() {
            return lines.isEmpty() && notes.isEmpty();
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------------------

    private static void awaitBlocked(Thread thread, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (thread.getState() != Thread.State.BLOCKED) {
            require(thread.isAlive() && System.nanoTime() < deadline, message);
            Thread.sleep(5L);
        }
    }

    private static boolean historyContainsFile(Path file, String text) throws Exception {
        return Files.exists(file) && Files.readString(file, StandardCharsets.UTF_8).contains(text);
    }

    private static Thread startReply(Fixture fixture, AgentConversationData.TurnStart turn, String text) {
        Thread thread = new Thread(() -> {
            try {
                fixture.reply(turn, text);
            } catch (Throwable t) {
                fixture.replyFailure.set(t);
            }
        }, "lifecycle-held-reply");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        require(!thread.isAlive(), "the held reply thread must finish within the bounded wait");
    }

    private static void requireNoReplyFailure(Fixture fixture) {
        Throwable failure = fixture.replyFailure.get();
        if (failure != null) {
            throw new AssertionError("the held reply must not fail inside the production handler", failure);
        }
    }

    private static void awaitLatch(CountDownLatch latch, String message) {
        try {
            require(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, interrupted);
        }
    }

    private static void writeReceiptDoubtFile(Path file) throws Exception {
        Files.writeString(file,
                "{\"_playerengine_internal\":{\"v\":1}}\n{\"_playerengine_internal\":{\"v\":1}}\n"
                        + "{\"role\":\"system\",\"content\":\"system\"}\n{\"role\":\"user\",\"content\":\"doubt-seed\"}\n",
                StandardCharsets.UTF_8);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
