package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyFixture.require;
import com.player2.playerengine.autonomy.AutonomyService;

/** Production ingress checks; command-installation cases belong to workstream 5. */
public final class AutonomyWaysInSelfTest {
    private static int executedCases;
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        try {
            runAll();
        } finally {
            com.player2.playerengine.PlayerEngine.shutdownBackgroundExecutors();
        }
    }

    private static void runAll() throws Exception {
        AssertionError failures = new AssertionError("Autonomy ways-in checks failed");
        // Fixture/switch is a prerequisite; do not repeat a broken environment in every independent case.
        switchOn();
        run(failures, "1k", AutonomyWaysInSelfTest::setupHoldEnds);
        run(failures, "1m", AutonomyWaysInSelfTest::runnerRecovered);
        run(failures, "1n", AutonomyWaysInSelfTest::defaultChainStoppedUnderActiveRunner);
        run(failures, "1c", AutonomyWaysInSelfTest::playerTurnEnds);
        run(failures, "1b", AutonomyWaysInSelfTest::unattributedJobEnds);
        run(failures, "1h/1i", AutonomyWaysInSelfTest::conversationCommandsEnableRunner);
        run(failures, "1d/1f", AutonomyWaysInSelfTest::greetingsAroundBinding);
        run(failures, "hb greeting held", AutonomyWaysInSelfTest::greetingWaitsForTheSetupGuide);
        run(failures, "hb greeting queued", AutonomyWaysInSelfTest::queuedGreetingWaitsWhenTheGuideOpens);
        run(failures, "hb greeting gone", AutonomyWaysInSelfTest::heldGreetingOfARemovedBodyIsDropped);
        run(failures, "r8 hello with the first job", AutonomyWaysInSelfTest::firstDecisionSaysTheHello);
        run(failures, "r8 world join", AutonomyWaysInSelfTest::aWorldJoinSaysTheHelloWithTheFirstJob);
        run(failures, "r8 hello not said", AutonomyWaysInSelfTest::anUnsaidHelloGetsItsOwnTurn);
        run(failures, "r8 player first", AutonomyWaysInSelfTest::aPlayerWhoSpeaksFirstIsAnsweredFirst);
        run(failures, "r8 other companion", AutonomyWaysInSelfTest::anotherCompanionBeforeTheHelloIsOnlyHeard);
        run(failures, "r8 hello waits no longer", AutonomyWaysInSelfTest::theHelloDoesNotWaitForGood);
        run(failures, "hb revival", AutonomyWaysInSelfTest::revivalIsNotHeld);
        run(failures, "fix1 greeting after player work", AutonomyWaysInSelfTest::greetingWaitsForQueuedPlayerWork);
        run(failures, "fix1 greeting before binding", AutonomyWaysInSelfTest::greetingQueuedBeforeTheOwnerIsBound);
        run(failures, "fix2 failed greeting", AutonomyWaysInSelfTest::failedGreetingDoesNotTakeThePlayersCommand);
        run(failures, "fix2 greeting and work gate", AutonomyWaysInSelfTest::greetingWaitsWhileTheWorkGateIsClosed);
        run(failures, "pt3 first reply", AutonomyWaysInSelfTest::onlyTheFirstMeetingGreetingIsForcedIntoTheGesture);
        run(failures, "fixD first reply prompt", AutonomyWaysInSelfTest::aFirstReplyWithoutAPlayerMessageGetsTheCoreControls);
        run(failures, "1g", AutonomyWaysInSelfTest::dimensionChange);
        run(failures, "1e", AutonomyWaysInSelfTest::ownerReturns);
        run(failures, "2b", AutonomyWaysInSelfTest::sameDimensionReloadPreservesLoadedWait);
        run(failures, "1l flip", AutonomyWaysInSelfTest::ownerFlip);
        run(failures, "1j/1k resume", AutonomyWaysInSelfTest::resumeReplyEndsHolds);
        run(failures, "r2 resume commit", AutonomyWaysInSelfTest::resumeHasServerOwnedCurrentPlayerAuthority);
        run(failures, "1j switch", AutonomyWaysInSelfTest::switchEndsOrder);
        run(failures, "2c menu", AutonomyWaysInSelfTest::menuStateChangeIsNotAnEntry);
        run(failures, "2a gate", AutonomyWaysInSelfTest::workGatePausesExistingWait);
        run(failures, "2a safety", AutonomyWaysInSelfTest::safetyPausesExistingWait);
        run(failures, "2a gesture", AutonomyWaysInSelfTest::gesturesPauseExistingWait);
        run(failures, "2a overlay", AutonomyWaysInSelfTest::gestureOverlayRetainsRealJobOwnership);
        run(failures, "serverTick refresh", AutonomyWaysInSelfTest::serverTickRefreshesBodyWithoutRewritingPolicy);
        if (failures.getSuppressed().length != 0) throw failures;
        require(!AutonomyFixture.hasCaseSelector() || executedCases > 0, "case selector matched no ways-in case");
        System.out.println("AutonomyWaysInSelfTest: " + (AutonomyFixture.hasCaseSelector() ? "selected" : "all") + " checks passed");
    }

    private static void gestureOverlayRetainsRealJobOwnership() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            int before = f.chats().size();
            var task = new com.player2.playerengine.tasks.movement.FollowPlayerTask("Owner");
            var completions = new java.util.concurrent.atomic.AtomicInteger();
            f.controller.getUserTaskChain().runTask(f.controller, task, completions::incrementAndGet);
            f.ticks(1);
            f.controller.getUserTaskChain().runTask(f.controller,
                    new com.player2.playerengine.tasks.movement.BodyLanguageTask(
                            com.player2.playerengine.tasks.movement.BodyLanguageTask.Type.GREETING), () -> { });
            f.ticks(100);
            require(f.controller.getUserTaskChain().getCurrentTask() == task && task.isActive(),
                    "2a: production user chain resumed the real foreground root");
            require(f.chats().size() == before && completions.get() == 0, "2a: overlay did not end the real job");
            f.controller.getUserTaskChain().cancel(f.controller,
                    com.player2.playerengine.executor.StopReason.CANCELLED_SUPERSEDED);
            require(completions.get() == 1, "2a: real foreground terminal callback once");
            f.expectEntry("2a actual job after overlay", 0);
        }
    }

    private static void serverTickRefreshesBodyWithoutRewritingPolicy() throws Exception {
        try (var f = new AutonomyFixture()) {
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            f.ticks(1);
            var transition = f.controller.transitionDefaultState(com.player2.playerengine.state.CompanionDefaultState.FOLLOW_OWNER,
                    "selftest", java.util.UUID.randomUUID());
            require(transition.controlledReasonToken().isEmpty(), "saved follow policy applied");
            f.controller.serverTick();
            require(f.controller.getDefaultStateChain().currentView().executionStatus()
                    == com.player2.playerengine.state.CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "saved follow body before switch");
            java.nio.file.Path behavior = f.root.resolve("player2npc/persistentdata/owners").resolve(f.owner.id.toString())
                    .resolve(f.character.id()).resolve("behavior.json");
            byte[] saved = java.nio.file.Files.readAllBytes(behavior);
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            f.controller.serverTick();
            require(f.controller.getDefaultStateChain().currentView().executionStatus()
                    == com.player2.playerengine.state.CompanionDefaultExecutionStatus.ACTIVE_IDLE, "serverTick refreshed autonomy body");
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            f.controller.serverTick();
            require(f.controller.getDefaultStateChain().currentView().executionStatus()
                    == com.player2.playerengine.state.CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "serverTick restored saved follow body");
            require(java.util.Arrays.equals(saved, java.nio.file.Files.readAllBytes(behavior)), "serverTick did not rewrite behavior.json");
        }
    }

    private static void safetyPausesExistingWait() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.ticks(1);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.ticks(20);
            int before = f.chats().size();
            f.body.burning = true;
            f.world.fireCell = f.body.blockPosition();
            f.ticks(100);
            require(f.chats().size() == before, "2a: real fire-safety chain pauses wait");
            require(f.controller.getTaskRunner().getCurrentTaskChain() instanceof com.player2.playerengine.chains.WorldSurvivalChain,
                    "2a: production safety chain owns the body");
            f.body.burning = false;
            f.world.fireCell = null;
            var reply = f.hold();
            f.ticks(19);
            require(f.chats().size() == before, "2a: safety did not restart wait");
            f.ticks(1);
            reply.awaitCaptured();
            require(f.pulse().lastMessage().n() == 3, "2a: safety preserves n");
        }
    }

    private static void gesturesPauseExistingWait() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.ticks(1);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.ticks(20);
            int before = f.chats().size();
            int stopAt = f.server.ticks + 100;
            Runnable[] repeat = new Runnable[1];
            repeat[0] = () -> f.controller.getUserTaskChain().runTask(f.controller,
                    new com.player2.playerengine.tasks.movement.BodyLanguageTask(
                            com.player2.playerengine.tasks.movement.BodyLanguageTask.Type.GREETING),
                    () -> { if (f.server.ticks < stopAt) repeat[0].run(); });
            repeat[0].run();
            f.ticks(100);
            require(f.chats().size() == before, "2a: production gestures pause wait");
            f.controller.getUserTaskChain().cancel(f.controller);
            var reply = f.hold();
            f.ticks(19);
            require(f.chats().size() == before, "2a: gesture did not create job-ended entry");
            f.ticks(1);
            reply.awaitCaptured();
            require(f.pulse().lastMessage().n() == 3, "2a: gesture preserves n");
        }
    }

    private static void menuStateChangeIsNotAnEntry() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            var result = f.controller.transitionDefaultState(com.player2.playerengine.state.CompanionDefaultState.HERO,
                    "selftest", java.util.UUID.randomUUID());
            require(result.controlledReasonToken().orElse("").equals("AUTONOMOUS_MODE_ON"), "2c: menu refuses state change");
            int before = f.chats().size();
            var reply = f.hold();
            f.ticks(2399);
            require(f.chats().size() == before, "2c: refused menu does not restart wait");
            f.ticks(1);
            reply.awaitCaptured();
            require(f.pulse().lastMessage().n() == 3, "2c: menu preserves n");
        }
    }

    private static void workGatePausesExistingWait() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.ticks(1);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.ticks(20);
            int before = f.chats().size();
            com.player2.playerengine.gate.CompanionWorkGate.install(new com.player2.playerengine.gate.CompanionWorkGate.Hooks() {
                @Override public boolean allowsOrdinaryWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsOrdinaryWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
                @Override public boolean allowsInFlightWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsInFlightWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
            });
            f.ticks(100);
            require(f.chats().size() == before, "2a: closed gate pauses wait");
            com.player2.playerengine.gate.CompanionWorkGate.install(null);
            var reply = f.hold();
            f.ticks(19);
            require(f.chats().size() == before, "2a: 19 more quiet ticks");
            f.ticks(1);
            reply.awaitCaptured();
            require(f.chats().size() == before + 1 && f.pulse().lastMessage().n() == 3, "2a: original remaining 20 ticks");
        } finally {
            com.player2.playerengine.gate.CompanionWorkGate.install(null);
        }
    }

    private static void ownerFlip() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            java.nio.file.Path settings = f.root.resolve("player2npc/persistentdata/owners")
                    .resolve(f.owner.id.toString()).resolve("user-settings.json");
            java.nio.file.Files.createDirectories(settings.getParent());
            java.nio.file.Files.writeString(settings, "{\"autonomousModeOverride\":false,\"autonomousModeFlipId\":\"flip-off\"}");
            AutonomyService.ownerChanged(f.server, f.owner.id);
            f.ticks(1);
            java.nio.file.Files.writeString(settings, "{\"autonomousModeOverride\":true,\"autonomousModeFlipId\":\"flip-on\"}");
            AutonomyService.ownerChanged(f.server, f.owner.id);
            f.expectEntry("1l owner flip", 3);
        }
    }

    private static void resumeReplyEndsHolds() throws Exception {
        for (boolean stop : new boolean[]{false, true}) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                if (stop) f.conversation.stopAutonomyByOwner();
                else require(AutonomyService.giveOrder(f.server, f.owner.id, f.character.id(),
                        com.player2.playerengine.state.CompanionDefaultState.IDLE, null,
                        com.player2.playerengine.autonomy.AutonomyRun.NONE) == AutonomyService.UpdateResult.OK, "order fixture persisted");
                int before = f.chats().size();
                f.ticks(10_000);
                require(f.chats().size() == before, "1j/1k: hold prevents autonomy");
                if (stop) {
                    f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
                    require(f.pulse().stopHeld(), "11: stop hold survives a new body");
                    require(com.player2.playerengine.player2api.status.AgentStatus.fromMod(f.controller).toString()
                            .contains("stopped by the player"), "19: status reads the pulse stop hold");
                    f.ticks(100);
                    require(f.chats().size() == before, "11: new body sends no autonomy while stopped");
                }
                f.transport.script(AutonomyFixture.EMPTY, false);
                f.conversation.onEvent(new Event.UserMessage("Hello while waiting", "Owner", false, f.owner.id));
                f.ticks(1);
                f.settle();
                require(stop ? f.pulse().stopHeld() : AutonomyService.order(f.server, f.owner.id, f.character.id()).isPresent(),
                        "11: ordinary chat does not end stop/order hold");
                f.ticks(40);
                require(f.chats().size() == before + 1, "11: no autonomy after ordinary chat while held");
                f.transport.script("{\"autonomy\":\"resume\",\"message\":\"\",\"command\":\"\"}", false);
                f.conversation.onEvent(new Event.UserMessage("Carry on deciding for yourself", "Owner", false, f.owner.id));
                f.ticks(1);
                f.settle();
                require(!f.pulse().stopHeld() && AutonomyService.order(f.server, f.owner.id, f.character.id()).isEmpty(), "1j/1k: reply field ended hold");
                f.expectEntry(stop ? "1k stopped resume" : "1j ordered resume", 0);
            }
        }
    }

    private static void resumeHasServerOwnedCurrentPlayerAuthority() throws Exception {
        for (String mode : java.util.List.of("resume", "stop", "order", "finish")) {
            try (var f = new AutonomyFixture()) {
                AutonomyCommandsSelfTest.meet(f);
                AutonomyCommandsSelfTest.Probe.register(f);
                if (mode.equals("finish")) AutonomyCommandsSelfTest.say(f, "please",
                        AutonomyCommandsSelfTest.command("probe later"));
                require(AutonomyService.giveOrder(f.server, f.owner.id, f.character.id(),
                        com.player2.playerengine.state.CompanionDefaultState.IDLE, null,
                        com.player2.playerengine.autonomy.AutonomyRun.NONE) == AutonomyService.UpdateResult.OK,
                        "r2: persisted order");
                f.ticks(1);
                java.nio.file.Path path = AutonomyCommandsSelfTest.file(f, "autonomy.json");
                byte[] before = java.nio.file.Files.readAllBytes(path);
                f.transport.script("{\"autonomy\":\"resume\",\"message\":\"\",\"command\":\"\"}", false);
                int requests = f.chats().size();
                f.server.pauseDrain = true;
                if (mode.equals("finish")) AutonomyCommandsSelfTest.Probe.kept.run();
                else f.conversation.onEvent(new Event.UserMessage("Carry on deciding", "Owner", false, f.owner.id));
                f.ticks(1);
                AutonomyFixture.await(() -> f.chats().size() == requests + 1, "r2: resume response request");
                if (mode.equals("finish")) {
                    AutonomyFixture.await(() -> !f.conversation.isProcessingForSelfTest(), "r2: finish reply committed");
                    require(AutonomyService.order(f.server, f.owner.id, f.character.id()).isPresent()
                            && java.util.Arrays.equals(before, java.nio.file.Files.readAllBytes(path)),
                            "r2: finish callback cannot resume or write the order");
                } else {
                    AutonomyFixture.await(() -> !f.server.queue.isEmpty(), "r2: resume waits for server");
                    require(f.conversation.isProcessingForSelfTest(), "r2: resume stays processing until commit");
                    require(java.util.Arrays.equals(before, java.nio.file.Files.readAllBytes(path)),
                            "r2: worker performed no persistence write");
                    if (mode.equals("stop")) f.conversation.stopAutonomyByOwner();
                    if (mode.equals("order")) require(AutonomyService.giveOrder(f.server, f.owner.id, f.character.id(),
                            com.player2.playerengine.state.CompanionDefaultState.FOLLOW_OWNER, null,
                            com.player2.playerengine.autonomy.AutonomyRun.NONE) == AutonomyService.UpdateResult.OK,
                            "r2: newer order persisted");
                    f.server.pauseDrain = false;
                    require(f.server.isSameThread(), "r2: persistence commit owned by server thread");
                    f.server.drain(); // synchronous production endOrder writes here; the worker awaits this commit
                    require(!f.conversation.isProcessingForSelfTest(), "r2: resume commit released turn");
                    if (mode.equals("resume")) {
                        require(AutonomyService.order(f.server, f.owner.id, f.character.id()).isEmpty()
                                && !java.util.Arrays.equals(before, java.nio.file.Files.readAllBytes(path)),
                                "r2: server commit removed order in memory and on disk");
                    } else if (mode.equals("stop")) require(f.pulse().stopHeld(), "r2: newer stop wins");
                    else require(AutonomyService.order(f.server, f.owner.id, f.character.id()).orElseThrow().state()
                            == com.player2.playerengine.state.CompanionDefaultState.FOLLOW_OWNER, "r2: newer order wins");
                }
            }
        }
    }

    private static void switchEndsOrder() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            require(AutonomyService.giveOrder(f.server, f.owner.id, f.character.id(),
                    com.player2.playerengine.state.CompanionDefaultState.IDLE, null,
                    com.player2.playerengine.autonomy.AutonomyRun.NONE) == AutonomyService.UpdateResult.OK, "order setup");
            f.ticks(1);
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            f.ticks(1);
            require(AutonomyService.order(f.server, f.owner.id, f.character.id()).isEmpty(), "1j: switch cleared order");
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            f.expectEntry("1j switch ends order", 3);
        }
    }

    private static void greetingsAroundBinding() throws Exception {
        for (boolean revival : new boolean[]{false, true}) for (boolean beforeBinding : new boolean[]{false, true}) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, !beforeBinding);
                f.transport.script(AutonomyFixture.EMPTY, false);
                int before = f.chats().size();
                if (revival) com.player2.playerengine.player2api.manager.ConversationManager.sendDeathRevival(f.controller, f.character, "a fall");
                else com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
                f.helloInItsOwnTurn();
                if (beforeBinding) f.bind();
                f.ticks(1);
                f.settle();
                require(f.chats().size() == before + 1 && !f.isAutonomy(before), "1d/1f: greeting first");
                // Round 8: a bound body's greeting was kept back, so it is queued at the end of that one tick.
                f.expectEntry(revival ? "1f revival" : "1d return", 3, revival || beforeBinding ? 0 : 1);
            }
        }
    }

    /**
     * Owner decision 2026-12-24 (heartbeat round 1): while the owner's setup guide holds, the spawn greeting or return
     * message is not sent; it goes out once when the hold ends. Player chat is answered meanwhile.
     */
    private static void greetingWaitsForTheSetupGuide() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            f.ticks(200);
            require(f.chats().size() == before, "hb: no greeting while the setup guide holds");
            AutonomyCommandsSelfTest.say(f, "Hi while I read the guide", AutonomyFixture.EMPTY);
            require(f.chats().size() == before + 1 && f.tail(before).contains("Hi while I read the guide")
                    && !greeting(f.tail(before)), "hb: player chat is answered and carries no greeting");
            for (int i = 0; i < 20; i++) {
                f.ticks(1);
                require(!(f.controller.getUserTaskChain().getCurrentTask()
                        instanceof com.player2.playerengine.tasks.movement.BodyLanguageTask),
                        "hb: the reply to the player is not turned into the greeting gesture");
            }
            for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.helloInItsOwnTurn();
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 2 && greeting(f.tail(before + 1)), "hb: the greeting goes out when the hold ends");
            f.conversation.clearTtsCooldown();
            f.ticks(2_000);
            f.settle();
            require(greetings(f, before) == 1, "hb: exactly one greeting");
        }
    }

    /** A new body whose greeting waits behind the setup guide; then the guide ends. It has looked around long enough. */
    private static int guideEnds(AutonomyFixture f, boolean firstMeeting) throws Exception {
        f.backedOff();
        AutonomyService.setSetupHold(f.server, f.owner.id, true);
        f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
        f.body.tickCount = AgentConversationData.NEW_BODY_TICKS;
        f.transport.autoWant = false;
        AutonomyCommandsSelfTest.Probe.register(f);
        AutonomyCommandsSelfTest.Probe.calls = 0;
        if (firstMeeting) com.player2.playerengine.player2api.manager.ConversationManager.sendGreeting(f.controller, f.character);
        else com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
        f.ticks(200);
        AutonomyService.setSetupHold(f.server, f.owner.id, false);
        return f.chats().size();
    }

    private static final String WANT = "{\"want\":\"see the lake\"}";
    private static final String HELLO_AND_JOB = "{\"command\":\"probe clean\",\"message\":\"Hello Owner, off to the lake\"}";

    /** Round 8 (owner request 2026-12-26): right after the guide one decision says the hello and starts something. */
    private static void firstDecisionSaysTheHello() throws Exception {
        for (boolean firstMeeting : new boolean[]{true, false}) {
            try (var f = new AutonomyFixture()) {
                int before = guideEnds(f, firstMeeting);
                f.transport.script(WANT, false);
                f.transport.script(HELLO_AND_JOB, false);
                f.ticks(1);
                AutonomyFixture.await(() -> f.chats().size() == before + 2, "r8: want and step at once, without a wait");
                f.settle();
                String want = f.envelope(before).get("autonomy").getAsString();
                String step = f.envelope(before + 1).get("autonomy").getAsString();
                require(want.contains("only just arrived") && !want.contains("already content")
                        && com.player2.playerengine.autonomy.AutonomyMessage.isWantQuestion(want), "r8: the first want " + want);
                require(step.contains("This time do speak") && !step.contains("Usually leave"), "r8: the step says hello " + step);
                require(AutonomyCommandsSelfTest.Probe.calls == 1, "r8: and starts something");
                for (int i = 0; i < 8; i++) f.transport.script("{\"want\":\"settled\"}", false);
                f.conversation.clearTtsCooldown();
                f.ticks(2_000);
                f.settle();
                require(greetings(f, before) == 0, "r8: no greeting turn after it");
                require(f.chats().size() > before + 2 && f.envelope(before + 2).get("autonomy").getAsString().contains("already content"),
                        "r8: her next decision is an ordinary one");
            }
        }
    }

    /** A world join or a summon, no guide: the greeting comes before the binding, in the same tick as in the real spawn. */
    private static void aWorldJoinSaysTheHelloWithTheFirstJob() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, false);
            f.transport.autoWant = false;
            AutonomyCommandsSelfTest.Probe.register(f);
            AutonomyCommandsSelfTest.Probe.calls = 0;
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            f.bind();
            f.transport.script(WANT, false);
            f.transport.script(HELLO_AND_JOB, false);
            f.ticks(AgentConversationData.NEW_BODY_TICKS); // the first of them takes the greeting back out of the queue
            require(f.chats().size() == before && f.conversation.queuedEventCountForSelfTest() == 0,
                    "r8 join: she looks around first, no greeting turn");
            f.ticks(1);
            AutonomyFixture.await(() -> f.chats().size() == before + 2, "r8 join: her first decision");
            f.settle();
            require(f.envelope(before + 1).get("autonomy").getAsString().contains("This time do speak")
                    && AutonomyCommandsSelfTest.Probe.calls == 1 && greetings(f, before) == 0, "r8 join: hello and a job in one");
        }
    }

    /** Settled, or a step without a line: the greeting gets its own turn as before, once. */
    private static void anUnsaidHelloGetsItsOwnTurn() throws Exception {
        for (boolean settled : new boolean[]{true, false}) {
            try (var f = new AutonomyFixture()) {
                int before = guideEnds(f, false);
                f.transport.script(settled ? "{\"want\":\"settled\"}" : WANT, false);
                if (!settled) f.transport.script(AutonomyCommandsSelfTest.command("probe clean"), false);
                for (int i = 0; i < 8; i++) f.transport.script(AutonomyFixture.EMPTY, false);
                f.ticks(1);
                f.settle();
                f.ticks(3);
                f.settle();
                int greeting = before + (settled ? 1 : 2);
                require(f.chats().size() > greeting && greeting(f.tail(greeting)), "r8: the greeting follows at once " + settled);
                f.conversation.clearTtsCooldown();
                f.ticks(2_000);
                f.settle();
                require(greetings(f, before) == 1, "r8: exactly one greeting " + settled);
            }
        }
    }

    /** The player's turn comes first, then the greeting's own; her free time does not say hello after that. */
    private static void aPlayerWhoSpeaksFirstIsAnsweredFirst() throws Exception {
        try (var f = new AutonomyFixture()) {
            int before = guideEnds(f, false);
            for (int i = 0; i < 10; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            f.conversation.onEvent(new Event.UserMessage("Ada, hi there", "Owner", false, f.owner.id));
            f.ticks(1);
            f.settle();
            require(f.tail(before).contains("Ada, hi there") && !greeting(f.tail(before)), "r8: the player first");
            f.conversation.clearTtsCooldown();
            f.ticks(2_000);
            f.settle();
            require(greetings(f, before) == 1 && greeting(f.tail(before + 1)), "r8: then the greeting, once");
            for (int i = before; i < f.chats().size(); i++) require(!f.tail(i).contains("only just arrived"), "r8: no second hello");
        }
    }

    /** What another companion says to her before her hello starts no turn of its own; her first decision sees it. */
    private static void anotherCompanionBeforeTheHelloIsOnlyHeard() throws Exception {
        for (boolean ordinary : new boolean[]{false, true}) try (var f = new AutonomyFixture()) {
            var peer = f.addPeer("Bea", false);
            AutonomyService.setOwn(f.server, f.owner.id, peer.conversation().getMod().getCompanionCharacterId().value(), false);
            int before = guideEnds(f, false);
            f.conversation.tickAutonomy(f.server.ticks);
            var line = new Event.CharacterMessage("Ada, keep up!", null, peer.conversation(), "Owner", ordinary ? -1 : 0);
            if (ordinary) f.conversation.onAICharacterMessage(line);
            else f.conversation.hearAutonomousPeer(line, true);
            require(f.conversation.queuedEventCountForSelfTest() == 0, "r8: only heard");
            f.transport.script(WANT, false);
            f.transport.script(HELLO_AND_JOB, false);
            f.ticks(1);
            AutonomyFixture.await(() -> f.chats().size() == before + 2, "r8: her own decision");
            f.settle();
            require(f.envelope(before).get("heardNearby").getAsString().contains("keep up!")
                    && AutonomyCommandsSelfTest.Probe.calls == 1, "r8: she heard it and starts something");
        }
    }

    /** Her first decision cannot begin (here: still speaking): after 30 seconds the greeting is queued as before. */
    private static void theHelloDoesNotWaitForGood() throws Exception {
        try (var f = new AutonomyFixture()) {
            int before = guideEnds(f, false);
            f.conversation.markSpeakingFor("word ".repeat(2_000));
            f.ticks(AgentConversationData.MAX_HELLO_WAIT_TICKS);
            require(f.conversation.queuedEventCountForSelfTest() == 0, "r8: it waits for her free time");
            f.ticks(1);
            require(f.conversation.queuedEventCountForSelfTest() == 1 && f.chats().size() == before, "r8: not for good");
        }
    }

    /** The hold begins after the greeting was queued, before a turn took it: it waits too, and goes out once. */
    private static void queuedGreetingWaitsWhenTheGuideOpens() throws Exception {
        try (var f = new AutonomyFixture()) {
            // Autonomy off: her free time cannot say the hello, so the greeting is queued at once (round 8).
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            f.ticks(1);
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            require(f.conversation.queuedEventCountForSelfTest() == 1, "hb: the greeting is queued");
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.ticks(200);
            require(f.chats().size() == before, "hb: a queued greeting waits once the hold begins");
            for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1 && greeting(f.tail(before)), "hb: sent when the hold ends");
            f.conversation.clearTtsCooldown();
            f.ticks(2_000);
            f.settle();
            require(greetings(f, before) == 1, "hb: exactly one greeting");
        }
    }

    /** A held greeting dies with its body: the replacement body was not greeted and sends none. */
    private static void heldGreetingOfARemovedBodyIsDropped() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            f.ticks(10);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
            int before = f.chats().size();
            for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.ticks(1_500);
            f.settle();
            require(greetings(f, before) == 0, "hb: no greeting for a body that is gone");
        }
    }

    /** A death-revival message is never held. */
    private static void revivalIsNotHeld() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
            f.transport.script(AutonomyFixture.EMPTY, false);
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendDeathRevival(f.controller, f.character, "a fall");
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1 && f.tail(before).contains("You just died"), "hb: a revival goes out while held");
        }
    }

    /**
     * Fix round 1: a player's message queued just before the hold ends, or just after the greeting was released but
     * before its turn, runs as a normal turn with its command; the greeting follows in its own turn, once.
     */
    private static void greetingWaitsForQueuedPlayerWork() throws Exception {
        for (boolean afterRelease : new boolean[]{false, true}) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                AutonomyService.setSetupHold(f.server, f.owner.id, true);
                f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
                AutonomyCommandsSelfTest.Probe.register(f);
                AutonomyCommandsSelfTest.Probe.calls = 0;
                int before = f.chats().size();
                com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
                f.ticks(5);
                require(f.chats().size() == before, "fix1: held");
                f.transport.script(AutonomyCommandsSelfTest.command("probe clean"), false);
                if (afterRelease) {
                    AutonomyService.setSetupHold(f.server, f.owner.id, false);
                    f.helloInItsOwnTurn();
                    // The gate queues the greeting; no turn is taken before the player's message arrives.
                    f.conversation.tickAutonomy(f.server.ticks);
                    require(f.conversation.queuedEventCountForSelfTest() == 1, "fix1: the released greeting waits for its turn");
                    f.conversation.onEvent(new Event.UserMessage("Ada, run the probe", "Owner", false, f.owner.id));
                    require(f.conversation.queuedEventCountForSelfTest() == 1, "fix1: it waits again behind the player");
                } else {
                    f.conversation.onEvent(new Event.UserMessage("Ada, run the probe", "Owner", false, f.owner.id));
                    AutonomyService.setSetupHold(f.server, f.owner.id, false);
                }
                for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
                f.ticks(1);
                f.settle();
                require(f.chats().size() == before + 1 && f.tail(before).contains("Ada, run the probe")
                        && !greeting(f.tail(before)), "fix1: the player's turn runs by itself " + afterRelease);
                require(AutonomyCommandsSelfTest.Probe.calls == 1, "fix1: its command runs, not the greeting gesture " + afterRelease);
                f.conversation.clearTtsCooldown();
                f.ticks(2_000);
                f.settle();
                require(greetings(f, before) == 1 && greeting(f.tail(before + 1)),
                        "fix1: the greeting follows in its own turn, once " + afterRelease);
            }
        }
    }

    /** Fix round 1: as in the game, the greeting is queued before the owner binding sets the companion's owner UUID. */
    private static void greetingQueuedBeforeTheOwnerIsBound() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, false);
            require(f.controller.getCompanionOwnerUuid() == null && f.controller.getOwner() != null,
                    "fix1: spawn order of the game");
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            require(f.conversation.queuedEventCountForSelfTest() == 0, "fix1: held at once by the attached owner");
            f.ticks(100);
            require(f.chats().size() == before, "fix1: not sent before the binding");
            f.bind();
            f.ticks(100);
            require(f.chats().size() == before, "fix1: nor after it while held");
            for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.helloInItsOwnTurn();
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1 && greeting(f.tail(before)), "fix1: sent when the hold ends");
            f.conversation.clearTtsCooldown();
            f.ticks(2_000);
            f.settle();
            require(greetings(f, before) == 1, "fix1: exactly one greeting");
        }
    }

    /**
     * Fix round 2: the greeting turn fails (transport error) or its reply is malformed while a player's command waits.
     * The command runs as itself, the greeting's parse retry runs in a turn of its own, and at most one greeting
     * gesture happens.
     */
    private static void failedGreetingDoesNotTakeThePlayersCommand() throws Exception {
        String retryText = "Your previous reply could not be read";
        for (boolean malformed : new boolean[]{false, true}) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true); // a new body owes its greeting
                AutonomyCommandsSelfTest.Probe.register(f);
                AutonomyCommandsSelfTest.Probe.calls = 0;
                var greetingCall = malformed ? f.transport.script("this is not JSON", true)
                        : f.transport.scriptFailure(new java.io.IOException("offline self-test: transport down"), true);
                f.held.add(greetingCall);
                int before = f.chats().size();
                com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
                f.helloInItsOwnTurn();
                f.ticks(1);
                greetingCall.awaitCaptured();
                require(greeting(f.tail(before)), "fix2: the greeting call is in flight " + malformed);
                f.transport.script(AutonomyCommandsSelfTest.command("probe clean"), false);
                for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
                f.conversation.onEvent(new Event.UserMessage("Ada, run the probe", "Owner", false, f.owner.id));
                greetingCall.close();
                int gestures = 0;
                boolean inGesture = false;
                for (int i = 0; i < 2_000; i++) {
                    f.ticks(1);
                    boolean now = f.controller.getUserTaskChain().getCurrentTask()
                            instanceof com.player2.playerengine.tasks.movement.BodyLanguageTask;
                    if (now && !inGesture) gestures++;
                    inGesture = now;
                    if (i % 50 == 0) f.conversation.clearTtsCooldown();
                }
                f.settle();
                require(AutonomyCommandsSelfTest.Probe.calls == 1, "fix2: the player's command runs as itself " + malformed);
                require(f.chats().size() > before + 1 && f.tail(before + 1).contains("Ada, run the probe")
                        && !f.tail(before + 1).contains(retryText), "fix2: the player's turn runs by itself " + malformed);
                if (malformed) {
                    require(f.chats().size() > before + 2 && f.tail(before + 2).contains(retryText)
                            && !f.tail(before + 2).contains("Ada, run the probe"), "fix2: the greeting's retry runs alone");
                }
                require(gestures <= 1, "fix2: at most one greeting gesture " + malformed + ": " + gestures);
            }
        }
    }

    /** Fix round 2: while the work gate (staging capture) would refuse it, the released greeting keeps waiting. */
    private static void greetingWaitsWhileTheWorkGateIsClosed() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, true);
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            f.ticks(5);
            com.player2.playerengine.gate.CompanionWorkGate.install(new com.player2.playerengine.gate.CompanionWorkGate.Hooks() {
                @Override public boolean allowsOrdinaryWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsOrdinaryWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
                @Override public boolean allowsInFlightWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsInFlightWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
            });
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.helloInItsOwnTurn();
            f.ticks(100);
            require(f.chats().size() == before, "fix2: nothing while the gate is closed");
            com.player2.playerengine.gate.CompanionWorkGate.install(null);
            for (int i = 0; i < 6; i++) f.transport.script(AutonomyFixture.EMPTY, false);
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1 && greeting(f.tail(before)), "fix2: the greeting kept waiting");
            f.conversation.clearTtsCooldown();
            f.ticks(2_000);
            f.settle();
            require(greetings(f, before) == 1, "fix2: exactly one greeting");
        } finally {
            com.player2.playerengine.gate.CompanionWorkGate.install(null);
        }
    }

    /**
     * Owner decision 2026-12-24 (playtest 3): only the reply of the first-meeting greeting is forced into the greeting
     * gesture. The first reply of a new body to a death revival, to a return message, or to the player's first message
     * after a relocation (autonomy off) keeps its command.
     */
    private static void onlyTheFirstMeetingGreetingIsForcedIntoTheGesture() throws Exception {
        for (String kind : java.util.List.of("revival", "return", "relocation", "first meeting")) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                if (kind.equals("relocation")) AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
                f.replaceBody(kind.equals("relocation") ? net.minecraft.world.level.Level.NETHER
                        : net.minecraft.world.level.Level.OVERWORLD, true);
                var data = f.controller.getAIPersistantData();
                require(AIPersistantData.asksForGreetingGesture(data.getGreetingEvent())
                        && !AIPersistantData.asksForGreetingGesture(data.getReturnEvent("Owner"))
                        && !AIPersistantData.asksForGreetingGesture(data.getDeathRevivalEvent("a fall")),
                        "pt3: only the greeting event asks for the gesture");
                AutonomyCommandsSelfTest.Probe.register(f);
                AutonomyCommandsSelfTest.Probe.calls = 0;
                f.transport.script(AutonomyCommandsSelfTest.command("probe clean"), false);
                for (int i = 0; i < 4; i++) f.transport.script(AutonomyFixture.EMPTY, false);
                int before = f.chats().size();
                switch (kind) {
                    case "revival" -> com.player2.playerengine.player2api.manager.ConversationManager
                            .sendDeathRevival(f.controller, f.character, "a fall");
                    case "return" -> com.player2.playerengine.player2api.manager.ConversationManager
                            .sendReturnMessage(f.controller, f.character, "Owner");
                    case "relocation" -> f.conversation.onEvent(
                            new Event.UserMessage("Ada, run the probe", "Owner", false, f.owner.id));
                    default -> com.player2.playerengine.player2api.manager.ConversationManager
                            .sendGreeting(f.controller, f.character);
                }
                f.helloInItsOwnTurn();
                int gestures = 0;
                boolean inGesture = false;
                for (int i = 0; i < 400; i++) {
                    f.ticks(1);
                    boolean now = f.controller.getUserTaskChain().getCurrentTask()
                            instanceof com.player2.playerengine.tasks.movement.BodyLanguageTask;
                    if (now && !inGesture) gestures++;
                    inGesture = now;
                    if (i % 50 == 0) f.conversation.clearTtsCooldown();
                }
                f.settle();
                boolean forced = kind.equals("first meeting");
                require(f.chats().size() > before && !f.isAutonomy(before), "pt3: the first turn of the new body " + kind);
                require(AutonomyCommandsSelfTest.Probe.calls == (forced ? 0 : 1),
                        "pt3: " + kind + (forced ? ": the reply is the greeting gesture" : ": the reply's command runs"));
                require(gestures == (forced ? 1 : 0), "pt3: " + kind + " gestures " + gestures);
            }
        }
    }

    /**
     * Fix D (playtest 3 review): on the live retrieval path, the first reply of a new body to a return or death-revival
     * message gets the core controls only, as before fix A (a new body has no cached hits, so the cache path would send
     * the full list). A player's first message after a relocation keeps ordinary retrieval.
     */
    private static void aFirstReplyWithoutAPlayerMessageGetsTheCoreControls() throws Exception {
        for (String kind : java.util.List.of("revival", "return", "relocation")) {
            try (var f = new AutonomyFixture()) {
                var config = com.player2.playerengine.player2api.config.Player2ServerConfigHolder.copyCurrent();
                config.setRagLiveEnabled(true);
                require(com.player2.playerengine.player2api.config.Player2ServerConfigHolder.setAndSaveChecked(config),
                        "fixD: live retrieval");
                f.backedOff();
                if (kind.equals("relocation")) AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
                f.replaceBody(kind.equals("relocation") ? net.minecraft.world.level.Level.NETHER
                        : net.minecraft.world.level.Level.OVERWORLD, true);
                f.transport.script(AutonomyFixture.EMPTY, false);
                int before = f.chats().size();
                switch (kind) {
                    case "revival" -> com.player2.playerengine.player2api.manager.ConversationManager
                            .sendDeathRevival(f.controller, f.character, "a fall");
                    case "return" -> com.player2.playerengine.player2api.manager.ConversationManager
                            .sendReturnMessage(f.controller, f.character, "Owner");
                    default -> f.conversation.onEvent(
                            new Event.UserMessage("Ada, mine some iron ore for me", "Owner", false, f.owner.id));
                }
                f.helloInItsOwnTurn();
                for (int i = 0; i < 100 && f.chats().size() == before; i++) f.ticks(1);
                AutonomyFixture.await(() -> f.chats().size() == before + 1, "fixD: the first turn " + kind);
                String mode = f.conversation.ragPromptModeForSelfTest();
                require(!f.isAutonomy(before), "fixD: the first turn is not an autonomy turn: " + kind);
                require(kind.equals("relocation") ? !mode.equals("ALWAYS_INCLUDE_ONLY") : mode.equals("ALWAYS_INCLUDE_ONLY"),
                        "fixD: " + kind + " prompt mode " + mode);
                f.settle();
            }
        }
    }

    private static boolean greeting(String tail) {
        return tail.contains("has respawned you") || tail.contains("SINCE THIS IS THE FIRST MESSAGE");
    }

    private static long greetings(AutonomyFixture f, int from) {
        return java.util.stream.IntStream.range(from, f.chats().size()).filter(i -> greeting(f.tail(i))).count();
    }

    private static void dimensionChange() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            var prior = f.pulse();
            f.replaceBody(net.minecraft.world.level.Level.NETHER, true);
            require(f.pulse() == prior, "1g: same character pulse reattached");
            f.expectEntry("1g dimension", 3);
        }
    }

    private static void ownerReturns() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            var prior = f.pulse();
            AutonomyService.ownerLeft(f.server, f.owner.id);
            f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, false);
            f.transport.script(AutonomyFixture.EMPTY, false);
            int before = f.chats().size();
            com.player2.playerengine.player2api.manager.ConversationManager.sendReturnMessage(f.controller, f.character, "Owner");
            f.bind();
            f.helloInItsOwnTurn();
            require(f.pulse() != prior, "1e: owner departure removed the pulse");
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1, "1e: greeting request first");
            f.expectEntry("1e owner return", 0);
        }
    }

    private static void sameDimensionReloadPreservesLoadedWait() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            f.ticks(400);
            int before = f.chats().size();
            var prior = f.pulse();
            for (int i = 0; i < 20; i++) {
                f.replaceBody(net.minecraft.world.level.Level.OVERWORLD, false);
                f.ticks(101); // server time while no canonical body is attached does not count
                f.bind();
                require(f.pulse() == prior, "2b: pulse survives same-dimension unload");
                f.ticks(99);
                require(f.chats().size() == before, "2b: no request before 100 loaded seconds, reload " + i);
            }
            var reply = f.hold();
            f.ticks(19);
            require(f.chats().size() == before, "2b: 99.95 loaded seconds");
            f.ticks(1);
            reply.awaitCaptured();
            require(f.chats().size() == before + 1, "2b: exactly 100 loaded seconds");
        }
    }

    interface Check { void run() throws Exception; }
    private static void run(AssertionError failures, String id, Check check) {
        if (!AutonomyFixture.selectedCase(id)) return;
        executedCases++;
        try { check.run(); System.out.println("PASS " + id); }
        catch (Exception | AssertionError problem) {
            System.out.println("FAIL " + id + ": " + problem.getClass().getSimpleName() + " " + String.valueOf(problem.getMessage()).substring(0, Math.min(200, String.valueOf(problem.getMessage()).length())));
            failures.addSuppressed(new AssertionError(id, problem));
        }
    }

    private static void switchOn() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            f.ticks(1);
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            f.expectEntry("1l own switch", 3);
        }
    }

    private static void setupHoldEnds() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            int before = f.chats().size();
            f.ticks(100);
            require(f.chats().size() == before, "1k: setup hold sends nothing");
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
            f.expectEntry("1k setup hold", 3);
        }
    }

    private static void runnerRecovered() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            f.controller.getTaskRunner().disable();
            com.player2.playerengine.player2api.manager.ConversationManager.injectOnTick(f.server);
            f.expectEntry("1m runner recovery", 3);
            require(f.controller.getTaskRunner().isActive(), "1m: runner enabled");
        }
    }

    /**
     * Playtest 1 (revive, then summon): enchanting recovery stopped the Default State Chain and left the runner on.
     * Mob Defense took over, the body stood still and autonomy never called again. The runner's next tick restores it.
     */
    private static void defaultChainStoppedUnderActiveRunner() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            f.ticks(1);
            var chain = f.controller.getDefaultStateChain();
            require(f.controller.getTaskRunner().getCurrentTaskChain() == chain && chain.isActive(),
                    "1n: the default state runs");
            int before = f.chats().size();
            f.controller.forceCancelForEnchantingRecovery();
            require(f.controller.getTaskRunner().isActive() && !chain.isActive(),
                    "1n: the production stop left the runner on and the default chain stopped");
            f.ticks(1);
            require(f.controller.getTaskRunner().getCurrentTaskChain() == chain && chain.isActive(),
                    "1n: the next runner tick restored the default state, current is "
                            + f.controller.getTaskRunner().getCurrentTaskChain());
            var reply = f.hold();
            for (int i = 0; i < 2_600 && f.chats().size() == before && !f.conversation.isProcessingForSelfTest(); i++) {
                f.ticks(1);
            }
            reply.awaitCaptured();
            require(f.chats().size() == before + 1 && f.isAutonomy(before),
                    "1n: autonomy calls again after the rest of its wait");
        }
    }

    private static void unattributedJobEnds() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            var task = new com.player2.playerengine.tasks.base.Task() {
                boolean done;
                @Override protected void onStart() { }
                @Override protected com.player2.playerengine.tasks.base.Task onTick() { done = true; return null; }
                @Override protected void onStop(com.player2.playerengine.tasks.base.Task next) { }
                @Override protected boolean isEqual(com.player2.playerengine.tasks.base.Task other) { return other == this; }
                @Override protected String toDebugString() { return "autonomy ways-in one-tick foreground"; }
                @Override public boolean isFinished() { return done; }
            };
            f.controller.getUserTaskChain().runTask(f.controller, task, () -> { });
            // Observe the installed job before the controller runs it; the real chain owns completion.
            com.player2.playerengine.player2api.manager.ConversationManager.injectOnTick(f.server);
            f.ticks(1);
            f.expectEntry("1b unowned job end", 0);
        }
    }

    private static void conversationCommandsEnableRunner() throws Exception {
        // Round 6: set_attack_hostiles no longer turns the runner off (its own switch, autonomyCommandsSelfTest).
        for (String command : new String[]{"chatclef"}) {
            try (var f = new AutonomyFixture()) {
                f.backedOff();
                f.controller.getCommandExecutor().execute("@" + command + " off", failure -> { throw new AssertionError(failure); });
                f.ticks(1);
                f.controller.getCommandExecutor().execute("@" + command + " on", failure -> { throw new AssertionError(failure); });
                f.expectEntry(command.equals("chatclef") ? "1h chatclef" : "1i hostile attack", 3);
                require(f.controller.getTaskRunner().isActive(), "runner enabled by " + command);
            }
        }
    }

    private static void playerTurnEnds() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.backedOff();
            int before = f.chats().size();
            f.transport.script(AutonomyFixture.EMPTY, false);
            f.conversation.onEvent(new Event.UserMessage("Hello, Ada", "Owner", false, f.owner.id));
            f.ticks(1);
            f.settle();
            require(f.chats().size() == before + 1, "1c: player's turn goes first; captured=" + f.chats().size()
                    + " before=" + before + " queued=" + f.conversation.queuedEventCountForSelfTest()
                    + " priority=" + f.conversation.getPriority() + " processing=" + f.conversation.isProcessingForSelfTest());
            f.expectEntry("1c player turn ended", 0);
        }
    }
}
