package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.await;
import static com.player2.playerengine.player2api.AutonomyFixture.require;
import static com.player2.playerengine.player2api.AutonomyFixture.set;

import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.autonomy.AutonomyHold;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What a companion's commands do in autonomous mode, from the model's reply to the reported end. Every reply goes
 * through the real conversation, dispatch, executor, chains and services; only the game world is inert.
 */
public final class AutonomyCommandsSelfTest {
    private static final String LINE = "message.playerengine.autonomy.";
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
        AssertionError failures = new AssertionError("Autonomy command checks failed");
        run(failures, "3 ends of a player's command", () -> everyEndLeadsToOneMessage(false));
        run(failures, "3 ends of an own command", () -> everyEndLeadsToOneMessage(true));
        run(failures, "4 autonomy off", AutonomyCommandsSelfTest::withAutonomyOffTheFinishPromptsAreAsBefore);
        run(failures, "2c player-only", AutonomyCommandsSelfTest::ownStateCommandsAreRefused);
        run(failures, "13 own follow", AutonomyCommandsSelfTest::ownFollowOfTheOwnerIsAJob);
        run(failures, "13 peer follow", AutonomyCommandsSelfTest::followAfterAPeersLineIsAJobToo);
        run(failures, "r7 follow a companion", AutonomyCommandsSelfTest::sheFollowsACompanion);
        run(failures, "r7 same names", AutonomyCommandsSelfTest::sameNamesAreToldApart);
        run(failures, "r7 follow each other", AutonomyCommandsSelfTest::twoCompanionsDoNotFollowEachOther);
        run(failures, "r7 leader gone", AutonomyCommandsSelfTest::theFollowEndsWithItsLeader);
        run(failures, "r7 owner elsewhere", AutonomyCommandsSelfTest::anOwnerElsewhereIsNotFollowed);
        run(failures, "r7 who is near", AutonomyCommandsSelfTest::whoIsNearIsToldPastArmsLength);
        run(failures, "r7 answers to a companion", AutonomyCommandsSelfTest::anAnswerToACompanionIsNoOrder);
        run(failures, "r7 companions give no orders", AutonomyCommandsSelfTest::aCompanionGivesNoOrders);
        run(failures, "13 requested follow", AutonomyCommandsSelfTest::requestedStateCommandsAreOrders);
        run(failures, "13 follow off", AutonomyCommandsSelfTest::followWithAutonomyOffIsSaved);
        run(failures, "refused lines", AutonomyCommandsSelfTest::refusedLinesNeverRun);
        run(failures, "refused during an order", AutonomyCommandsSelfTest::aRefusalDuringAnOrderReachesTheModel);
        run(failures, "ignored lines", AutonomyCommandsSelfTest::linesWithoutACallbackCloseTheirRun);
        run(failures, "8 instant commands", AutonomyCommandsSelfTest::instantCommandsStayWithinTheLimit);
        run(failures, "8/19 repeated failure", AutonomyCommandsSelfTest::aRepeatedFailureIsToldOnceAndSlowsDown);
        run(failures, "15 no report", AutonomyCommandsSelfTest::aCommandWithoutAnEndIsClosed);
        run(failures, "15 shared command", AutonomyCommandsSelfTest::twoRunsOfOneCommandEndSeparately);
        run(failures, "16 long planning", AutonomyCommandsSelfTest::planningIsNotCutOff);
        run(failures, "17 not started yet", AutonomyCommandsSelfTest::anAcceptedCommandCanStillBeDropped);
        run(failures, "17 already running", AutonomyCommandsSelfTest::aRunningCommandOutlivesTheSwitch);
        run(failures, "18 room", AutonomyInsideCalls::withRoomEachCallCounts);
        run(failures, "18 at the limit", AutonomyInsideCalls::atTheLimitTheWorkGoesOnWithoutTheCall);
        run(failures, "18 a real failure", AutonomyInsideCalls::aCommandThatNeededTheCallFailsOnce);
        run(failures, "18 a player's work", AutonomyInsideCalls::aPlayersWorkIsNeverRefused);
        run(failures, "18 not planned", AutonomyCommandsSelfTest::aCommandWithoutItsPlanTellsWhy);
        run(failures, "20 off and on", AutonomyCommandsSelfTest::aCommandsEndIsToldOnceAcrossTheSwitch);
        run(failures, "21 last command", AutonomyCommandsSelfTest::theLastCommandIsInTheNextMessage);
        run(failures, "40 who pays", AutonomyCommandsSelfTest::aContinuedRequestIsBilledLikeItsFinishPrompt);
        run(failures, "40 eight commands", AutonomyCommandsSelfTest::aRequestEndsAfterEightCommands);
        run(failures, "40 player left", AutonomyCommandsSelfTest::aRequestEndsWhenItsPlayerLeaves);
        run(failures, "40 calls inside", AutonomyInsideCalls::eachCallBillsTheTurnOfItsCommand);
        run(failures, "40 late description", AutonomyInsideCalls::aLateDescriptionBillsAndCountsForItsCommand);
        run(failures, "40 autonomy off", AutonomyInsideCalls::aRunFromBeforeTheSwitchIsBilledAsBefore);
        run(failures, "40 payer rejoins or leaves", AutonomyInsideCalls::thePayerRejoinsOrLeaves);
        run(failures, "eat_food", AutonomyCommandsSelfTest::eatFoodAlwaysReportsAnEnd);
        run(failures, "place_sign", AutonomyCommandsSelfTest::placeSignReportsACancel);
        run(failures, "read_signs", AutonomyCommandsSelfTest::aReportComesInTheOneMessage);
        run(failures, "bridge commands", AutonomyCommandsSelfTest::theBridgeCommandsHoldAndResume);
        run(failures, "r6 attack switch", AutonomyCommandsSelfTest::theAttackSwitchOnlyStopsHerFighting);
        run(failures, "r6 portals", AutonomyCommandsSelfTest::aPortalTakesHerOnlyOnHerWay);
        run(failures, "r6a1 swing gate", AutonomyCommandsSelfTest::noSwingLandsOnAMobWhileOff);
        run(failures, "r6a1 shield without strikes", AutonomyCommandsSelfTest::sheShieldsWithoutStriking);
        run(failures, "r6a1 getting away", AutonomyCommandsSelfTest::sheGetsAwayWhateverHerArmour);
        run(failures, "r6a1 old fight ends", AutonomyCommandsSelfTest::theChainsOwnFightEndsWithTheSwitch);
        run(failures, "r6a1 her own attack", AutonomyCommandsSelfTest::herOwnAttackIsRefusedWhileOff);
        run(failures, "r6a1 guard order", AutonomyCommandsSelfTest::theLastWordAboutFightingWins);
        run(failures, "r6a1 portals nod", AutonomyCommandsSelfTest::aNodIsNoJobForAPortal);
        run(failures, "r6a1 portals follow", AutonomyCommandsSelfTest::aPortalFollowsTheIntent);
        run(failures, "r6j shield on her way", AutonomyCommandsSelfTest::theShieldNeverHoldsUpHerWay);
        run(failures, "r6j own walk without a way", AutonomyCommandsSelfTest::herOwnWalkWithoutAWayEnds);
        run(failures, "r6j no trip to the End", AutonomyCommandsSelfTest::noTripToTheEnd);
        run(failures, "r6j own walk with progress", AutonomyCommandsSelfTest::herOwnLongWalkGoesOn);
        run(failures, "r6j player's walk", AutonomyCommandsSelfTest::aPlayersWalkGoesOnTrying);
        if (failures.getSuppressed().length != 0) throw failures;
        require(!AutonomyFixture.hasCaseSelector() || executedCases > 0, "case selector matched no command case");
        System.out.println("AutonomyCommandsSelfTest: " + (AutonomyFixture.hasCaseSelector() ? "selected" : "all") + " checks passed");
    }

    // ---- How commands end ----

    /** {mode of the test command, its line in lastActions, today's finish prompt or null}. */
    private static final String NEXT = " What shall we do next? If no new action is needed to finish user's request,"
            + " generate empty command `\"\"`.";
    private static final String[][] ENDS = {
            {"clean", "done", "Command feedback: @probe clean finished running." + NEXT},
            {"note", "done, but: one log was out of reach",
                    "Command feedback: @probe note finished running, but: one log was out of reach." + NEXT},
            {"info", "done, result: three chests",
                    "Command feedback: @probe info finished running. Result: three chests." + NEXT},
            {"error", "failed: no path to the place",
                    "Command feedback: @probe error FAILED. The error was no path to the place."},
            {"durable", "done", null},
            {"durable_failed", "failed", null},
            {"later", "done", "Command feedback: @probe later finished running." + NEXT},
            {"job", "cancelled", null}};

    private static void everyEndLeadsToOneMessage(boolean own) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            for (String[] end : ENDS) {
                // Round 5: each own decision is two calls; seven ends in a row would reach the call limit, which is
                // not what this test is about.
                forgetCalls(f);
                turn(f, own, command("probe " + end[0]));
                if (end[0].equals("later")) {
                    silent(f, 100, "the command still runs");
                    Probe.kept.run();
                } else if (end[0].equals("job")) {
                    silent(f, 100, "the job still runs");
                    f.controller.getUserTaskChain().cancel(f.controller);
                }
                require(f.conversation.queuedEventCountForSelfTest() == 0, "3: no finish prompt after " + end[0]);
                JsonObject message = oneMessage(f, "3 " + end[0]);
                require(actions(message).get(0).startsWith("probe " + end[0] + ": " + end[1] + ", "),
                        "3: " + end[0] + " is told as " + actions(message).get(0));
            }
            require(keys(f).stream().noneMatch(key -> key.contains("error") || key.contains("went wrong")), "3: no error line " + keys(f));
        }
    }

    private static void withAutonomyOffTheFinishPromptsAreAsBefore() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            switchTo(f, false);
            for (String[] end : ENDS) {
                int before = f.chats().size();
                say(f, "do it", command("probe " + end[0]));
                if (end[2] != null) f.transport.script(EMPTY, false);
                if (end[0].equals("later")) Probe.kept.run();
                if (end[0].equals("job")) f.controller.getUserTaskChain().cancel(f.controller);
                f.conversation.clearTtsCooldown();
                f.ticks(3);
                if (end[2] != null) await(() -> f.chats().size() == before + 2, "4: finish prompt of " + end[0]);
                f.settle();
                f.conversation.clearTtsCooldown();
                f.ticks(200);
                require(f.chats().size() == before + (end[2] == null ? 1 : 2), "4: requests after " + end[0]);
                if (end[2] != null) {
                    require(asked(f, before + 1, end[2]), "4: today's prompt after " + end[0] + ", got " + f.tail(before + 1));
                }
            }
            for (int i = 0; i < f.chats().size(); i++) require(!f.isAutonomy(i) || i == 0, "4: no autonomy message");
        }
    }

    // ---- What the companion may choose by itself ----

    private static void ownStateCommandsAreRefused() throws Exception {
        for (String line : List.of("set_default_state HERO", "hero", "stop", "chatclef off", "set_attack_hostiles off",
                "resetmemory", "reload_settings", "goto 5 64 5; stop")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                byte[] saved = behavior(f);
                List<String> lines = keys(f);
                turn(f, true, command(line));
                int n = f.pulse().lastMessage().n();
                require(log(f).get(0).equals(line + " REFUSED [only a player can ask for this]"), "2c: " + log(f));
                require(f.pulse().hold() == AutonomyHold.NONE && !f.controller.getUserTaskChain().hasActiveForegroundTask()
                        && f.controller.getTaskRunner().isActive(), "2c: nothing happened");
                require(Arrays.equals(saved, behavior(f)) && order(f) == null, "2c: nothing saved");
                require(keys(f).equals(lines), "2c: no line to the player " + keys(f));
                int before = f.chats().size();
                f.ticks(WAITS[n + 1] - 1);
                require(f.chats().size() == before, "2c: " + line + " started nothing, so the wait gets longer");
                var next = f.hold();
                f.ticks(2);
                next.awaitCaptured();
                require(f.pulse().lastMessage().n() == n + 1, "2c: n + 1");
                require(actions(f.envelope(before)).get(0).startsWith(line + ": refused: only a player can ask for this"),
                        "2c: the model is told " + actions(f.envelope(before)));
            }
        }
    }

    private static void ownFollowOfTheOwnerIsAJob() throws Exception {
        for (String line : List.of("follow", "follow Owner", "follow OtherOwner")) {
            try (var f = new AutonomyFixture()) {
                if (line.endsWith("OtherOwner")) guest(f);
                meet(f);
                byte[] saved = behavior(f);
                turn(f, true, command(line));
                requireOwnFollow(f, saved);
                // An own follow never ends by itself: after 2 minutes the pulse ends it (owner decision 2026-12-24).
                silent(f, AutonomyPulse.MAX_OWN_FOLLOW_TICKS - 20, "13: still following");
                require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask, "13: still following");
                for (int i = 0; i < 80 && f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) f.ticks(1);
                require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "13: ended after 2 minutes");
                // Playtest 1: the end is a cancel. No red "stopped unexpectedly ... FATAL" line reaches the owner.
                require(count(f, "message.playerengine.executor.step_stopped_unexpectedly") == 0
                        && count(f, "message.playerengine.executor.stopped_without_reason") == 0,
                        "13: the end of an own follow is no unexpected stop: " + keys(f));
                var step = ((com.player2.playerengine.executor.TaskStepExecutorAdapter) f.controller.getStepExecutorAdapter())
                        .getLastCompletedExecution().orElseThrow();
                require(step.getLastLogEntry().contains(
                        com.player2.playerengine.executor.StopReason.CANCELLED_OPERATOR.name()),
                        "13: the step tracker records a cancel: " + step.getLastLogEntry());
                var message = oneMessage(f, "13 " + line);
                require(actions(message).get(0).startsWith(line + ": cancelled"), "13: " + actions(message));
                require(Arrays.equals(saved, behavior(f)) && order(f) == null, "13: still nothing saved");
            }
        }
    }

    private static void requireOwnFollow(AutonomyFixture f, byte[] saved) throws Exception {
        require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask, "13: a follow job");
        require(f.pulse().hold() == AutonomyHold.NONE && order(f) == null, "13: no order");
        require(Arrays.equals(saved, behavior(f)), "13: no saved state");
        var status = com.google.gson.JsonParser.parseString(com.player2.playerengine.player2api.status.AgentStatus
                .fromMod(f.controller).toString().replace("\n", " ")).getAsJsonObject();
        require(status.get("autonomy").getAsString().equals("on"), "13: agentStatus says " + status.get("autonomy"));
        require(keys(f).stream().noneMatch(key -> key.contains(".order_")), "13: no order line");
    }

    /** A companion that does nothing by itself; what it is called and whose it is are free. */
    private static AutonomyFixture.Peer companion(AutonomyFixture f, String name, boolean anotherOwner) throws Exception {
        var peer = f.addPeer(name, anotherOwner);
        AutonomyService.setOwn(f.server, peer.owner().id, peer.controller().getCompanionCharacterId().value(), false);
        return peer;
    }

    private static java.util.UUID bodyOf(AutonomyFixture.Peer peer) {
        return peer.controller().getEntity().getUUID();
    }

    private static String idOf(AutonomyFixture.Peer peer) {
        return "npc:" + bodyOf(peer).toString().substring(0, 8);
    }

    private static void follows(AutonomyFixture f, String line, java.util.UUID companion) throws Exception {
        turn(f, true, command(line));
        require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow && !follow.stopped()
                && java.util.Objects.equals(follow.followedCompanion(), companion), "r7: " + line + " follows the right one: "
                + f.controller.getUserTaskChain().getCurrentTask() + " " + log(f));
        f.controller.getUserTaskChain().cancel(f.controller);
        f.ticks(1);
    }

    private static void refusedFollow(AutonomyFixture f, String line, String... said) throws Exception {
        turn(f, true, command(line));
        require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "r7: " + line + " starts nothing");
        String told = String.join("\n", log(f));
        for (String text : said) require(told.contains(text), "r7: " + line + " says \"" + text + "\": " + told);
    }

    /** Playtest 6 (owner, 2026-12-25): "follow Ellie" looked for a player, so Kale stood there and said he was coming. */
    private static void sheFollowsACompanion() throws Exception {
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            follows(f, "follow " + idOf(bea), bodyOf(bea));
            follows(f, "follow " + idOf(bea).toUpperCase(java.util.Locale.ROOT), bodyOf(bea));
            follows(f, "follow Bea", bodyOf(bea));
            refusedFollow(f, "follow Ellie", "nobody called \"Ellie\" is here", "Owner (player)", "Bea (companion " + idOf(bea) + ")");
            refusedFollow(f, "follow npc:00000000", "nobody called \"npc:00000000\" is here");
            refusedFollow(f, "follow Ada", "nobody called \"Ada\" is here");
        }
    }

    private static void sameNamesAreToldApart() throws Exception {
        try (var f = new AutonomyFixture()) {
            var first = companion(f, "Bea", false);
            var second = companion(f, "Bea", true);
            var namesake = companion(f, "OtherOwner", false);
            meet(f);
            refusedFollow(f, "follow Bea", "more than one companion is called \"Bea\"", idOf(first), idOf(second));
            follows(f, "follow " + idOf(first), bodyOf(first));
            follows(f, "follow " + idOf(second), bodyOf(second));
            follows(f, "follow OtherOwner", null); // the player who has this name
            follows(f, "follow " + idOf(namesake), bodyOf(namesake));
        }
    }

    private static void twoCompanionsDoNotFollowEachOther() throws Exception {
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            var cleo = companion(f, "Cleo", false);
            meet(f);
            bea.controller().runUserTask(new FollowPlayerTask(bodyOf(cleo), "Cleo"));
            follows(f, "follow Bea", bodyOf(bea));
            cleo.controller().runUserTask(new FollowPlayerTask(f.body.id, "Ada"));
            refusedFollow(f, "follow Bea", "already follows you");
            refusedFollow(f, "follow Cleo", "already follows you");
            // A player's word counts, whoever follows whom.
            say(f, "follow Cleo", command("follow Cleo"));
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow
                    && bodyOf(cleo).equals(follow.followedCompanion()), "r7: a player's order to follow her follower");
        }
    }

    private static void theFollowEndsWithItsLeader() throws Exception {
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            turn(f, true, command("follow Bea"));
            f.ticks(5);
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "r7: still following");
            ((AutonomyFixture.Body) bea.controller().getEntity()).alive = false;
            f.ticks(5);
            require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "r7: the leader died, the follow ends");
            require(log(f).get(0).contains("the followed companion is not here any more"), "r7: she is told why " + log(f));
            require(count(f, "message.playerengine.executor.stopped_without_reason") == 0
                    && count(f, "message.playerengine.follow.target_lost") == 0, "r7: no line about a player " + keys(f));
        }
    }

    /** The same standing still, when she wants to be with an owner whom she has never seen in this dimension. */
    private static void anOwnerElsewhereIsNotFollowed() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.world.elsewhere = f.owner;
            var bea = companion(f, "Bea", false);
            meet(f);
            // The tracker saw the owner when the fixture was built; here she comes to a dimension where they never were.
            set(f.controller.getEntityTracker(), "playerLastCoordinates", new java.util.HashMap<String, net.minecraft.world.phys.Vec3>());
            for (String line : List.of("follow", "follow Owner")) {
                refusedFollow(f, line, "you have not seen Owner around here", "Bea (companion " + idOf(bea) + ")");
            }
            follows(f, "follow " + idOf(bea), bodyOf(bea));
        }
    }

    /** Astra, round 7 review: the lists ended at 4 blocks, so she never read the id of a companion a few steps away. */
    private static void whoIsNearIsToldPastArmsLength() throws Exception {
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            var twin = companion(f, "Ada", false);
            set(bea.controller().getEntity(), "position", new net.minecraft.world.phys.Vec3(10, 64, 0));
            set(twin.controller().getEntity(), "position", new net.minecraft.world.phys.Vec3(40, 64, 0));
            set(f.owner, "position", new net.minecraft.world.phys.Vec3(0, 64, 20));
            String companions = com.player2.playerengine.player2api.status.StatusUtils.getNearbyNPCs(f.controller);
            String players = com.player2.playerengine.player2api.status.StatusUtils.getNearbyPlayers(f.controller);
            require(companions.contains("Bea (companion " + idOf(bea) + ") at ") && !companions.contains(idOf(twin))
                    && !companions.contains(f.body.id.toString().substring(0, 8)), "r7: companions within 32 blocks: " + companions);
            require(players.contains("player Owner at ") && !players.contains("Bea"), "r7: players within 64 blocks: " + players);
            set(twin.controller().getEntity(), "position", new net.minecraft.world.phys.Vec3(0, 64, 5));
            companions = com.player2.playerengine.player2api.status.StatusUtils.getNearbyNPCs(f.controller);
            require(companions.contains("Ada (companion " + idOf(twin) + ") at "), "r7: one with her own name: " + companions);
        }
    }

    /** Astra, round 7 review: a companion's line in a player's conversation; two could follow each other for good. */
    private static void anAnswerToACompanionIsNoOrder() throws Exception {
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            companionSays(f, bea, "Ada, come with me!", command("follow " + idOf(bea)));
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow
                    && bodyOf(bea).equals(follow.followedCompanion()), "r7: she goes with Bea " + log(f));
            for (int i = 0; i < 2_600 && f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) f.ticks(1);
            require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "r7: nobody asked, so it ends after 2 minutes");
        }
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            bea.controller().runUserTask(new FollowPlayerTask(f.body.id, "Ada"));
            companionSays(f, bea, "Ada, I'm right behind you.", command("follow " + idOf(bea)));
            require(!f.controller.getUserTaskChain().hasActiveForegroundTask()
                    && String.join("\n", log(f)).contains("already follows you"), "r7: no circle after a companion's line " + log(f));
        }
    }

    /** Astra, second round 7 review: "stay close to him" from a companion became an order, as if a player had said it. */
    private static void aCompanionGivesNoOrders() throws Exception {
        for (String line : List.of("follow", "follow Owner")) {
            try (var f = new AutonomyFixture()) {
                var bea = companion(f, "Bea", false);
                meet(f);
                byte[] saved = behavior(f);
                companionSays(f, bea, "Ada, stay close to your friend.", command(line));
                requireOwnFollow(f, saved);
            }
        }
        for (String line : List.of("hero", "set_default_state guard", "set_attack_hostiles ON")) {
            try (var f = new AutonomyFixture()) {
                var bea = companion(f, "Bea", false);
                meet(f);
                byte[] saved = behavior(f);
                companionSays(f, bea, "Ada, guard this place.", command(line));
                require(java.util.Arrays.equals(saved, behavior(f)) && order(f) == null
                        && log(f).get(0).startsWith(line + " REFUSED"), "r7: a companion can't make her guard " + log(f));
            }
        }
        // Astra, third round 7 review: a follow nobody asked for is a job, so it would take the place of a player's.
        for (boolean typed : new boolean[]{false, true}) {
            for (String line : List.of("follow", "follow Owner", "follow Bea")) {
                try (var f = new AutonomyFixture()) {
                    var bea = companion(f, "Bea", false);
                    meet(f);
                    if (typed) f.controller.getCommandExecutor().executeWithPrefix("goto 500 64 500");
                    else say(f, "go to 500 64 500", command("goto 500 64 500"));
                    var job = f.controller.getUserTaskChain().getCurrentTask();
                    require(job != null && !(job instanceof FollowPlayerTask), "r7: she walks for a player " + log(f));
                    companionSays(f, bea, "Ada, stay close to us!", command(line));
                    require(f.controller.getUserTaskChain().getCurrentTask() == job && !job.stopped()
                                    && String.join("\n", log(f)).contains("still counts"),
                            "r7: " + line + " doesn't end a player's job, typed " + typed + " " + log(f));
                }
            }
        }
        // Opus, third round 7 review: nor may it end a player's order, after another companion's line or a revival.
        for (String line : List.of("follow", "follow Owner", "follow Bea")) {
            for (boolean revived : new boolean[]{false, true}) {
                try (var f = new AutonomyFixture()) {
                    var bea = companion(f, "Bea", false);
                    meet(f);
                    say(f, "follow me", command("follow"));
                    require(order(f) == CompanionDefaultState.FOLLOW_OWNER, "r7: the player's order " + log(f));
                    // The turn that reports the order back is still the player's request; it has to be over.
                    int told = f.chats().size();
                    f.transport.script(AutonomyFixture.EMPTY, false);
                    f.conversation.clearTtsCooldown();
                    for (int i = 0; i < 200 && f.chats().size() == told; i++) f.ticks(1);
                    require(f.chats().size() == told + 1, "r7: the order is reported back");
                    f.settle();
                    if (revived) {
                        int before = f.chats().size();
                        f.transport.script(command(line), false);
                        f.conversation.clearTtsCooldown();
                        com.player2.playerengine.player2api.manager.ConversationManager.sendDeathRevival(f.controller, f.character, "a fall");
                        f.ticks(1);
                        await(() -> f.chats().size() > before, "r7: the turn after the revival");
                        f.settle();
                    } else companionSays(f, bea, "Ada, come with us!", command(line));
                    require(String.join("\n", log(f)).contains("still counts"), "r7: refused, revived " + revived + " " + log(f));
                    f.ticks(2_600);
                    require(order(f) == CompanionDefaultState.FOLLOW_OWNER && f.pulse().hold() == AutonomyHold.ORDER
                            && !f.controller.getUserTaskChain().hasActiveJob(),
                            "r7: " + line + " keeps the order, revived " + revived + " " + log(f));
                }
            }
        }
        // Her own job may give way.
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            companionSays(f, bea, "Ada, have a look over there.", command("goto 500 64 500"));
            companionSays(f, bea, "Ada, come with me!", command("follow Bea"));
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask, "r7: her own job gives way " + log(f));
        }
        // A player who then wants the same gets it for good, not for the rest of the two minutes.
        try (var f = new AutonomyFixture()) {
            var bea = companion(f, "Bea", false);
            meet(f);
            companionSays(f, bea, "Ada, come with me!", command("follow " + idOf(bea)));
            f.ticks(1_000);
            say(f, "yes, follow Bea", command("follow " + idOf(bea)));
            f.ticks(2_600);
            require(f.controller.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow && !follow.stopped(),
                    "r7: a player's word holds " + log(f));
        }
    }

    /** A line from a companion's conversation with a player: no hop of its own free time. */
    private static void companionSays(AutonomyFixture f, AutonomyFixture.Peer peer, String text, String reply) throws Exception {
        f.transport.script(reply, false);
        int before = f.transport.chatRequests();
        com.player2.playerengine.player2api.manager.ConversationManager.onAICharacterMessage(
                new Event.CharacterMessage(text, null, peer.conversation(), "Owner"), bodyOf(peer));
        f.conversation.clearTtsCooldown();
        for (int i = 0; i < 200 && f.transport.chatRequests() == before; i++) f.ticks(1);
        await(() -> f.transport.chatRequests() > before, "r7: the companion's line is answered");
        f.settle();
        f.ticks(1);
    }

    private static void followAfterAPeersLineIsAJobToo() throws Exception {
        try (var f = new AutonomyFixture()) {
            f.addPeer("Bea", true);
            meet(f);
            byte[] saved = behavior(f);
            f.transport.script(command("follow"), false);
            int before = f.transport.chatRequests();
            com.player2.playerengine.player2api.manager.ConversationManager.onAICharacterMessage(
                    new Event.CharacterMessage("Ada, stay close to your friend.", null,
                            com.player2.playerengine.player2api.manager.ConversationManager.queueData.values().stream()
                                    .filter(data -> data != f.conversation).findFirst().orElseThrow(), "OtherOwner", 0),
                    f.controllers.get(1).getPlayer().getUUID());
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            await(() -> f.transport.chatRequests() == before + 1, "13: the peer's line is answered");
            f.settle();
            requireOwnFollow(f, saved);
        }
    }

    private static void requestedStateCommandsAreOrders() throws Exception {
        for (String line : List.of("follow", "follow Owner", "hero", "set_default_state IDLE")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                Probe.register(f);
                byte[] saved = behavior(f);
                // The message after a player's command still acts for that player.
                say(f, "look around, then do as I said", command("probe clean"));
                f.transport.script(command(line), false);
                f.transport.script(EMPTY, false);
                int before = f.chats().size();
                f.advanceToRequest(before);
                f.settle();
                require(f.isAutonomy(before), "13: an autonomy message with a requester");
                CompanionDefaultState wanted = line.startsWith("follow") ? CompanionDefaultState.FOLLOW_OWNER
                        : line.equals("hero") ? CompanionDefaultState.HERO : CompanionDefaultState.IDLE;
                require(f.pulse().hold() == AutonomyHold.ORDER && order(f) == wanted, "13: " + line + " is an order");
                require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "13: not a job");
                require(Arrays.equals(saved, behavior(f)), "13: the saved state stays");
                f.ticks(5);
                require(body(f) == ACTIVE.get(wanted), "13: the body does it: " + body(f));
                followUp(f, before + 1, "order " + wanted.name() + " is active");
                silent(f, 1_000, "13: nothing else is sent during an order");
            }
        }
    }

    private static void followWithAutonomyOffIsSaved() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            byte[] before = behavior(f);
            say(f, "follow me", command("follow"), EMPTY);
            f.ticks(5);
            f.settle();
            require(!Arrays.equals(before, behavior(f)) && order(f) == null, "13: saved as the default state, no order");
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "13: follows as today");
        }
    }

    // ---- Lines that never run ----

    private static void refusedLinesNeverRun() throws Exception {
        for (String[] line : new String[][]{
                {"dance_wildly now", "Command dance_wildly does not exist.", null},
                {"hero; goto 5 64 5", null, "message.playerengine.agent.mixed_state_commands"}}) {
            for (boolean own : new boolean[]{false, true}) {
                try (var f = new AutonomyFixture()) {
                    meet(f);
                    if (own && line[0].startsWith("hero")) line = new String[]{"follow; goto 5 64 5", null, line[2]};
                    int told = f.owner.lines.size();
                    turn(f, own, command(line[0]));
                    require(log(f).get(0).startsWith(line[0] + " REFUSED ["), "refused: " + log(f));
                    require(line[1] == null || log(f).get(0).contains(line[1]), "refused with its reason: " + log(f));
                    require(!f.controller.getUserTaskChain().hasActiveForegroundTask() && order(f) == null, "refused: nothing ran");
                    require(f.conversation.queuedEventCountForSelfTest() == 0, "refused: no FAILED prompt");
                    require(f.owner.lines.size() == told + 1, "refused: one line to the player " + keys(f));
                    require(line[2] == null || keys(f).get(told).equals(line[2]), "refused: the known line");
                    // The model hears why in the next message, and an own one keeps its longer wait.
                    int before = f.chats().size();
                    f.transport.script(own ? command(line[0]) : EMPTY, false);
                    f.advanceToRequest(before);
                    f.settle();
                    require(actions(f.envelope(before)).get(0).startsWith(line[0] + ": refused: "), "refused: the model is told");
                    if (own) {
                        require(f.owner.lines.size() == told + 1, "refused: the player is told once");
                        say(f, "hm", EMPTY);
                        turn(f, true, command(line[0]));
                        require(f.owner.lines.size() == told + 2, "refused: told again after the player spoke");
                    }
                }
            }
        }
    }

    private static void aRefusalDuringAnOrderReachesTheModel() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            say(f, "stay here", command("set_default_state IDLE"), EMPTY);
            followUp(f, f.chats().size(), "order IDLE is active");
            int before = f.chats().size();
            // Its FAILED prompt is an automatic turn, in which a chest or a bed must not be mined.
            say(f, "try it", command("probe error"));
            f.transport.script(command("mine chest 1"), false);
            f.transport.script(EMPTY, false);
            f.conversation.clearTtsCooldown();
            for (int i = 0; i < 20 && f.chats().size() < before + 3; i++) {
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                f.settle();
            }
            require(f.chats().size() == before + 3, "refused: the FAILED prompt and the answer to the refusal, got "
                    + (f.chats().size() - before));
            require(asked(f, before + 1, "@probe error FAILED. The error was no path to the place."), "refused: today's prompt");
            require(asked(f, before + 2, "mine FAILED. The error was automatic command follow-up"), "refused: today's error route tells the model " + f.tail(before + 2));
            require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "refused: nothing mined");
            require(f.pulse().hold() == AutonomyHold.ORDER, "refused: the order stays");
            silent(f, 1_000, "refused: nothing else");
        }
    }

    private static void linesWithoutACallbackCloseTheirRun() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            for (String line : List.of("rag_deepsearch find wood", "bodylang greeting", "idle")) {
                turn(f, true, command(line));
                for (int i = 0; i < 400 && f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) f.ticks(1);
                f.ticks(1);
                require(f.pulse().openRun() == AutonomyRun.NONE, "ignored: " + line + " is closed");
                require(f.conversation.queuedEventCountForSelfTest() == 0, "ignored: no prompt after " + line);
            }
            // The same line while the first still runs is not run twice, and the first one keeps its message.
            guest(f);
            say(f, "stay with the other one", command("follow OtherOwner"));
            AutonomyRun first = f.pulse().openRun();
            say(f, "stay with the other one", command("follow OtherOwner"));
            require(log(f).subList(0, 2).equals(List.of("follow OtherOwner REFUSED [the same command is already running]",
                    "follow OtherOwner RUNNING")), "ignored: the second one does not run " + log(f));
            require(f.pulse().openRun() == first, "ignored: the first one still runs");
            silent(f, 100, "ignored: still running");
            f.controller.getUserTaskChain().cancel(f.controller);
            oneMessage(f, "duplicate line");
        }
    }

    // ---- Waits and brakes ----

    private static void instantCommandsStayWithinTheLimit() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            List<Integer> at = new ArrayList<>();
            for (int i = 0; i < 25; i++) {
                f.transport.script(command("probe clean " + i), false);
                f.advanceToRequest(f.chats().size());
                at.add(f.server.ticks);
                f.settle();
                f.conversation.clearTtsCooldown();
            }
            // Round 5: each own decision takes two calls (her want, then the step), so 10 decisions fit in 5 minutes.
            int decisions = AutonomyPulse.CALL_LIMIT / AutonomyPulse.OWN_DECISION_CALLS;
            for (int i = 1; i < decisions; i++) {
                int gap = at.get(i) - at.get(i - 1);
                require(gap >= 40 && gap <= 44, "8: 2 s after an instant command, got " + gap);
            }
            for (int i = decisions; i < at.size(); i++) {
                require(at.get(i) - at.get(i - decisions) >= AutonomyPulse.CALL_WINDOW_TICKS,
                        "8: at most 20 calls in 5 minutes");
            }
        }
    }

    private static void aRepeatedFailureIsToldOnceAndSlowsDown() throws Exception {
        String told = "message.playerengine.agent.repeated_command_stopped";
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            for (int round = 1; round <= 2; round++) {
                turn(f, true, command("probe error"));
                require(count(f, told) == round - 1, "19: not after the first failure");
                for (int i = 0; i < 3; i++) {
                    int before = f.chats().size();
                    f.transport.script(command("probe error"), false);
                    f.advanceToRequest(before);
                    f.settle();
                    f.conversation.clearTtsCooldown();
                    require(f.pulse().lastMessage().n() == (i < 2 ? 0 : 1), "8: n " + i + " is " + f.pulse().lastMessage().n());
                    require(count(f, told) == round, "19: one line for each round " + keys(f));
                }
                List<String> now = actions(f.envelope(f.chats().size() - 1));
                require(now.get(0).startsWith("probe error: refused: this failed twice with the same error"), "19: " + now);
                require(now.get(1).startsWith("probe error: failed: no path to the place")
                        && now.get(2).startsWith("probe error: failed: no path to the place"), "19: both failures " + now);
                if (round == 1) {
                    // Another success frees the line, but the player hears of it again only after speaking.
                    turn(f, true, command("probe clean"));
                    turn(f, true, command("probe error"));
                    require(log(f).get(0).startsWith("probe error FAILED"), "8: free again " + log(f));
                    say(f, "what is wrong?", EMPTY);
                }
            }
        }
    }

    private static void aCommandWithoutAnEndIsClosed() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            turn(f, true, command("probe later first"));
            Runnable late = Probe.kept;
            silent(f, AutonomyPulse.NO_REPORT_TICKS - 20, "15: the run stays open");
            int before = f.chats().size();
            f.transport.script(command("probe later second"), false);
            f.advanceToRequest(before);
            f.settle();
            require(actions(f.envelope(before)).get(0).startsWith("probe later first: ended without a report"),
                    "15: " + actions(f.envelope(before)));
            late.run();
            require(f.pulse().openRun().commandLine().equals("probe later second"), "15: the second one stays open");
            silent(f, 200, "15: the late end causes no message");
            Probe.kept.run();
            var message = oneMessage(f, "15 second");
            require(actions(message).get(0).startsWith("probe later second: done"), "15: " + actions(message));
        }
    }

    private static void twoRunsOfOneCommandEndSeparately() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            say(f, "go there", command("goto 500 64 500"));
            say(f, "no, there", command("goto 900 64 900"));
            f.ticks(2);
            require(log(f).equals(List.of("goto 500 64 500 REPLACED", "goto 900 64 900 RUNNING")),
                    "15: the replaced one ends as itself " + log(f));
            silent(f, 200, "15: the new job still runs");
            moveTo(f, 900, 64, 900);
            var message = oneMessage(f, "15 new job");
            require(actions(message).get(0).startsWith("goto 900 64 900: done"), "15: " + actions(message));
        }
    }

    private static void planningIsNotCutOff() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            // A held reply is a real thread, so the 5,000 ticks have to go by quickly.
            var plan = plan(f, true, plan("resolve_storage_chest"));
            silent(f, 5_000, "16: planning");
            require(f.pulse().openRun().commandLine().startsWith("agentic"), "16: the run is still open");
            release(f, plan);
            f.ticks(1);
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "16: the plan starts");
            f.controller.getUserTaskChain().cancel(f.controller);
            var message = oneMessage(f, "16 plan");
            require(actions(message).get(0).startsWith("agentic do it: "), "16: " + actions(message));
        }
    }

    // ---- Between the accepted reply and the start ----

    private static void anAcceptedCommandCanStillBeDropped() throws Exception {
        // 17(a): the other four boundaries are in the conversation suite's r2 commit fences row.
        for (String between : List.of("order", "message")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                Probe.register(f);
                var reply = f.transport.script("{\"message\":\"TEST17_COMMIT\",\"command\":\"probe clean\"}", true);
                f.held.add(reply);
                f.advanceToRequest(f.chats().size());
                reply.awaitCaptured();
                f.server.drain();
                require(f.server.queue.isEmpty(), "17(a): earlier server work drained while reply is held");
                f.server.pauseDrain = true;
                reply.close();
                await(() -> !f.server.queue.isEmpty(), "17(a): queued reply");
                require(f.conversation.isProcessingForSelfTest() && f.pulse().openRun() == AutonomyRun.NONE
                        && Probe.calls == 0, "17(a): no accepted run or command before commit");
                var previousLog = log(f);
                changeBeforeStart(f, between);
                int told = f.owner.lines.size();
                int before = f.chats().size();
                // No tick between the authority change and the actual reply commit.
                f.server.pauseDrain = false;
                f.server.drain();
                f.settle();
                boolean runs = between.equals("message");
                require(Probe.calls == (runs ? 1 : 0), "17(a): command fence " + between);
                require(log(f).equals(runs ? List.of("probe clean DONE") : previousLog),
                        "17(a): terminal/run fence " + between + " " + log(f));
                require(f.pulse().openRun() == AutonomyRun.NONE, "17(a): no leaked run");
                require(f.owner.lines.size() == told + (runs ? 1 : 0), "17(a): speech fence " + between);
                if (runs) {
                    require(f.owner.lines.stream().anyMatch(line -> test17Line(line, "TEST17_COMMIT")),
                            "17(a): the queued reply speaks once");
                    f.conversation.clearTtsCooldown();
                    f.ticks(1);
                    await(() -> f.chats().size() == before + 1, "17(a): player's turn");
                    require(!f.isAutonomy(before), "17(a): player is next");
                    f.settle();
                    require(f.owner.lines.size() == told + 1, "17(a): no further line");
                } else silent(f, 100, "17(a): nothing after order");
            }
        }
        // 17(b): real delivery is after acceptance, before the inline server-thread command start.
        // 17(c): retain the ordinary player's queued command followed by the owner's stop.
        for (String between : List.of("stop", "switch", "order", "body", "message", "setup", "player's stop")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                Probe.register(f);
                boolean own = !between.equals("player's stop");
                boolean runs = between.equals("message") || between.equals("setup");
                int[] told = {f.owner.lines.size()};
                accepted(f, own, "probe clean", () -> {
                    changeBeforeStart(f, between);
                    told[0] = f.owner.lines.size();
                });
                int before = f.chats().size();
                if (!own) {
                    changeBeforeStart(f, between);
                    told[0] = f.owner.lines.size();
                }
                f.server.drain();
                require(Probe.calls == (runs ? 1 : 0), "17: " + between + " ran it " + Probe.calls + " times");
                var terminal = List.of(runs ? "probe clean DONE" : "probe clean CANCELLED [before it started]");
                require(log(f).equals(terminal) && f.pulse().openRun() == AutonomyRun.NONE,
                        "17: exactly one terminal callback after " + between + ": " + log(f));
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                if (between.equals("message")) {
                    await(() -> f.chats().size() == before + 1, "17: the player's turn");
                    require(!f.isAutonomy(before), "17: the player is next");
                }
                f.settle();
                require(f.owner.lines.size() == told[0], "17: no line after " + between + " " + keys(f));
                if (!runs) silent(f, 100, "17: nothing after " + between);
                require(log(f).equals(terminal) && Probe.calls == (runs ? 1 : 0),
                        "17: no later callback or command after " + between);
            }
        }
    }

    private static void changeBeforeStart(AutonomyFixture f, String between) {
        switch (between) {
            case "stop", "player's stop" -> ownerStop(f);
            case "switch" -> AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), false);
            case "order" -> require(f.controller.giveAutonomyOrder(CompanionDefaultState.IDLE).outcome()
                    != com.player2.playerengine.state.CompanionDefaultStateTransitionResult.Outcome.REJECTED, "17: order");
            case "body" -> f.controller.stop(com.player2.playerengine.executor.StopReason.CANCELLED_DISCONNECT);
            case "message" -> {
                f.transport.script(EMPTY, false);
                f.conversation.onEvent(new Event.UserMessage("wait a moment", "Owner", false, f.owner.id));
            }
            case "setup" -> AutonomyService.setSetupHold(f.server, f.owner.id, true);
            default -> throw new AssertionError(between);
        }
    }

    private static boolean test17Line(net.minecraft.network.chat.Component line, String text) {
        return line.getString().contains(text) || line.getContents() instanceof TranslatableContents translated
                && Arrays.stream(translated.getArgs()).anyMatch(arg -> arg instanceof String value && value.contains(text));
    }

    private static void aRunningCommandOutlivesTheSwitch() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            turn(f, true, command("goto 500 64 500"));
            switchTo(f, false);
            f.ticks(20);
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "17: the job goes on");
            moveTo(f, 500, 64, 500);
            f.ticks(3);
            require(log(f).get(0).equals("goto 500 64 500 DONE"), "17: and ends as itself " + log(f));
            silent(f, 200, "17: nobody asked, so there is no prompt");
        }
    }

    // ---- Calls inside a command ----

    private static void aCommandWithoutItsPlanTellsWhy() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            for (int i = 1; i < AutonomyPulse.CALL_LIMIT; i++) {
                f.transport.script(command("probe clean " + i), false);
                f.advanceToRequest(f.chats().size());
                f.settle();
                f.conversation.clearTtsCooldown();
            }
            int told = f.owner.lines.size();
            f.transport.script(command("agentic build a farm"), false);
            f.advanceToRequest(f.chats().size());
            int sent = f.chats().size();
            f.settle();
            await(() -> { f.server.drain(); return !log(f).get(0).contains("RUNNING"); }, "18: the end of the unplanned command");
            require(f.chats().size() == sent, "18: no plan is asked for at the limit");
            require(log(f).get(0).startsWith("agentic build a farm FAILED"), "18: " + log(f));
            require(f.owner.lines.size() == told + 1, "18: the player is told why " + keys(f).subList(told, keys(f).size()));
            require(actionLines(f).get(0).contains("limit"), "18: the model is told why " + actionLines(f));
        }
    }

    static int recentCalls(AutonomyFixture f) throws Exception {
        var calls = AutonomyPulse.class.getDeclaredField("calls");
        calls.setAccessible(true);
        return ((java.util.Collection<?>) calls.get(f.pulse())).size();
    }

    // ---- Off and on around a command's end ----

    private static void aCommandsEndIsToldOnceAcrossTheSwitch() throws Exception {
        // It ends while on; off and on again before the message went out.
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            say(f, "do it", command("probe clean"));
            f.ticks(10);
            switchTo(f, false);
            f.ticks(10);
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            var message = tellsWithin(f, "20 off and on");
            require(actions(message).get(0).startsWith("probe clean: done"), "20: " + actions(message));
        }
        // It ends while off; on again while the prompt is still queued.
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            switchTo(f, false);
            say(f, "do it", command("probe clean"));
            require(f.conversation.queuedEventCountForSelfTest() == 1, "20: the prompt is queued");
            AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), true);
            var message = tellsWithin(f, "20 on while queued");
            require(actions(message).get(0).startsWith("probe clean: done"), "20: " + actions(message));
        }
        // It ends while on; off for good.
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            say(f, "do it", command("probe clean"));
            f.ticks(10);
            switchTo(f, false);
            int before = f.chats().size();
            silent(f, AutonomyPulse.PROMPT_DELAY_TICKS - 2, "20: the prompt waits");
            f.transport.script(EMPTY, false);
            f.conversation.clearTtsCooldown();
            f.ticks(5);
            await(() -> f.chats().size() == before + 1, "20: today's prompt");
            f.settle();
            require(!f.isAutonomy(before) && asked(f, before, ENDS[0][2]), "20: once");
            silent(f, 200, "20: and only once");
        }
    }

    private static void theLastCommandIsInTheNextMessage() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            Probe.register(f);
            turn(f, true, command("probe info"));
            var message = f.pulse();
            f.ticks(39);
            int before = f.chats().size();
            f.transport.script(EMPTY, false);
            f.advanceToRequest(before);
            f.settle();
            require(actions(f.envelope(before)).get(0).startsWith("probe info: done, result: three chests"), "21: newest first");
            require(message.lastMessage().n() == 0, "21: straight after the command");
        }
    }

    // ---- Who pays for a request in several steps ----

    private static void aContinuedRequestIsBilledLikeItsFinishPrompt() throws Exception {
        for (boolean ownerPaysAll : new boolean[]{false, true}) {
            for (boolean on : new boolean[]{false, true}) {
                try (var f = new AutonomyFixture()) {
                    var config = com.player2.playerengine.player2api.config.Player2ServerConfigHolder.copyCurrent();
                    config.setPayerMode(ownerPaysAll ? com.player2.playerengine.player2api.config.Player2PayerMode.OWNER_PAYS_ALL
                            : com.player2.playerengine.player2api.config.Player2PayerMode.PROMPTER_PAYS);
                    require(com.player2.playerengine.player2api.config.Player2ServerConfigHolder.setAndSaveChecked(config), "payer config");
                    var guest = guest(f);
                    meet(f);
                    Probe.register(f);
                    if (!on) switchTo(f, false);
                    int before = f.transport.chatRequests();
                    asks(f, guest, "get wood and bring it to me", command("probe clean"));
                    String expected = (ownerPaysAll ? f.owner : guest).id.toString();
                    require(billed(f, before).equals(expected), "40: the request bills " + billed(f, before));
                    f.transport.script(command("probe info"), false);
                    f.conversation.clearTtsCooldown();
                    for (int i = 0; i < 60 && f.transport.chatRequests() == before + 1; i++) {
                        if (f.pulse().due(f.server.ticks)) {
                            require(f.conversation.previewBilling().billingKey().equals(expected), "40: previewed like it is billed");
                        }
                        f.ticks(1);
                        f.settle();
                    }
                    require(f.transport.chatRequests() == before + 2, "40: one follow-up");
                    require(billed(f, before + 1).equals(expected), "40: with autonomy " + (on ? "on" : "off")
                            + " the follow-up bills " + billed(f, before + 1));
                    if (!on) continue;
                    // The answer without a command ends the request; the next message is the companion's own.
                    f.transport.script(EMPTY, false);
                    f.advanceToRequest(f.chats().size());
                    f.settle();
                    require(billed(f, before + 2).equals(expected), "40: the second step bills the same");
                    f.transport.script(EMPTY, false);
                    f.advanceToRequest(f.chats().size());
                    f.settle();
                    require(billed(f, before + 3).equals(f.owner.id.toString()), "40: its own message bills the owner");
                }
            }
        }
    }

    private static void aRequestEndsAfterEightCommands() throws Exception {
        try (var f = new AutonomyFixture()) {
            var guest = guest(f);
            meet(f);
            Probe.register(f);
            int before = f.transport.chatRequests();
            asks(f, guest, "tidy up everything", command("probe clean 0"));
            for (int i = 1; i <= AutonomyPulse.MAX_REQUEST_MESSAGES + 1; i++) {
                f.transport.script(command("probe clean " + i), false);
                f.advanceToRequest(f.chats().size());
                f.settle();
                f.conversation.clearTtsCooldown();
                boolean continued = i <= AutonomyPulse.MAX_REQUEST_MESSAGES;
                require(billed(f, before + i).equals((continued ? guest : f.owner).id.toString()),
                        "40: message " + i + " bills " + (continued ? "the player who asked" : "the owner"));
            }
        }
    }

    private static void aRequestEndsWhenItsPlayerLeaves() throws Exception {
        try (var f = new AutonomyFixture()) {
            var guest = guest(f);
            meet(f);
            Probe.register(f);
            asks(f, guest, "get wood", command("probe clean"));
            f.server.people.online.removeIf(player -> player == guest); // the bodies here share one entity id
            int before = f.transport.chatRequests();
            f.ticks(60);
            require(f.transport.chatRequests() == before, "40: nobody is billed for a player who left");
            f.transport.script(EMPTY, false);
            ownTurn(f);
            f.settle();
            require(f.transport.chatRequests() == before + 1 && billed(f, before).equals(f.owner.id.toString()),
                    "40: after the player left, the next message is the companion's own");
            require(f.isAutonomy(f.chats().size() - 1) && f.pulse().continuation() == AutonomyRun.NONE, "40: the request is over");
        }
    }

    private static String billed(AutonomyFixture f, int index) {
        return f.transport.requests.stream().filter(r -> OfflineChatService.CHAT.equals(r.endpoint())).toList()
                .get(index).billing().billingKey();
    }

    static void asks(AutonomyFixture f, AutonomyFixture.Person who, String text, String reply) throws Exception {
        f.transport.script(reply, false);
        int before = f.chats().size();
        f.conversation.clearTtsCooldown();
        f.conversation.onEvent(new Event.UserMessage(text, who.name, false, who.id));
        f.ticks(1);
        await(() -> f.chats().size() > before, "the guest's turn");
        f.settle();
        f.conversation.clearTtsCooldown();
    }

    // ---- Single commands ----

    private static void eatFoodAlwaysReportsAnEnd() throws Exception {
        for (boolean on : new boolean[]{true, false}) for (String line : List.of("eat_food", "eat_food bread now", "eat_food stone",
                "eat_food B:a:d")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                set(f.body.hunger, "foodLevel", 5);
                if (!on) switchTo(f, false);
                int before = f.chats().size();
                say(f, "eat", command(line));
                if (on) {
                    var message = oneMessage(f, line);
                    require(actions(message).get(0).startsWith(line + ": failed: "), "eat_food: " + actions(message));
                } else {
                    f.transport.script(EMPTY, false);
                    f.conversation.clearTtsCooldown();
                    f.ticks(3);
                    await(() -> f.chats().size() == before + 2, "eat_food: the FAILED prompt");
                    f.settle();
                    require(asked(f, before + 1, "@" + line + " FAILED"), "eat_food: with autonomy off too");
                }
            }
        }
    }

    private static void placeSignReportsACancel() throws Exception {
        for (boolean on : new boolean[]{true, false}) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                f.body.inventory.setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.OAK_SIGN));
                f.world.solidCell = new BlockPos(20, 63, 0);
                if (!on) switchTo(f, false);
                int before = f.chats().size();
                say(f, "put a sign there", command("place_sign 20 63 0 up f0 Hello"));
                require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "place_sign: on its way " + log(f) + keys(f));
                silent(f, 20, "place_sign: working");
                f.controller.getUserTaskChain().cancel(f.controller);
                if (on) {
                    var message = oneMessage(f, "place_sign");
                    require(actions(message).get(0).startsWith("place_sign 20 63 0 up f0 Hello: cancelled"), "place_sign: " + actions(message));
                } else {
                    silent(f, 200, "place_sign: a cancel needs no prompt");
                    require(f.chats().size() == before + 1, "place_sign: no prompt");
                }
            }
        }
    }

    private static void aReportComesInTheOneMessage() throws Exception {
        for (boolean own : new boolean[]{false, true}) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                turn(f, own, command("read_signs"));
                require(f.conversation.queuedEventCountForSelfTest() == 0, "read_signs: its report starts no turn");
                var message = oneMessage(f, "read_signs");
                require(actions(message).get(0).startsWith("read_signs: done"), "read_signs: " + actions(message));
                require(message.get("reports").getAsString().contains("sign"), "read_signs: the report " + message.get("reports"));
            }
        }
    }

    private static void theBridgeCommandsHoldAndResume() throws Exception {
        // Round 6: only chatclef; set_attack_hostiles has a switch of its own (next test).
        for (String name : List.of("chatclef")) {
            try (var f = new AutonomyFixture()) {
                meet(f);
                say(f, "go there", command("goto 500 64 500"));
                say(f, "turn it off", command(name + " off"));
                f.ticks(2);
                require(f.pulse().hold() == AutonomyHold.INACTIVE && !f.controller.getTaskRunner().isActive(), "bridge: off " + f.pulse().hold());
                int before = f.chats().size();
                f.ticks(1_000);
                require(f.chats().size() == before, "bridge: nothing while off");
                f.controller.getCommandExecutor().execute("@" + name + " on");
                require(f.controller.getTaskRunner().isActive(), "bridge: on starts the runner");
                var message = tellsWithin(f, name + " on");
                require(actions(message).get(0).startsWith(name + " off: done"), "bridge: " + actions(message));
            }
        }
    }

    /**
     * Owner request 2026-12-25 (round 6, item 20): "don't attack mobs" turns off only her own fighting. Her job, her
     * runner, her replies and autonomy go on; she sees the state in agentStatus; the combat chain picks no fight of its
     * own and its force field strikes only while a job whose purpose is fighting runs; ON turns it back.
     */
    private static void theAttackSwitchOnlyStopsHerFighting() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            require(f.controller.isAttackHostilesOn(), "r6: on by default");
            say(f, "go there", command("goto 500 64 500"));
            require(f.controller.getUserTaskChain().hasActiveForegroundTask(), "r6: a job runs");
            say(f, "don't attack mobs", command("set_attack_hostiles off"));
            f.ticks(2);
            require(!f.controller.isAttackHostilesOn(), "r6: her attack switch is off");
            require(f.controller.getTaskRunner().isActive() && f.controller.getUserTaskChain().hasActiveForegroundTask(),
                    "r6: her job goes on");
            require(f.pulse().hold() != AutonomyHold.INACTIVE, "r6: autonomy is not held: " + f.pulse().hold());
            int before = f.chats().size();
            say(f, "are you still there?", EMPTY);
            require(f.chats().size() > before, "r6: she still answers");
            String status = com.player2.playerengine.player2api.status.AgentStatus.fromMod(f.controller).toString();
            require(status.contains("attackMobs") && status.contains(
                    com.player2.playerengine.player2api.status.AgentStatus.ATTACK_MOBS_OFF), "r6: she sees it: " + status);
            require(!com.player2.playerengine.chains.MobDefenseChain.ownFightsAllowed(f.controller)
                    && !com.player2.playerengine.chains.MobDefenseChain.forceFieldAllowed(f.controller),
                    "r6: no fight of her own, no force field during a job that is no fight");
            f.controller.runUserTask(new com.player2.playerengine.tasks.entity.KillEntitiesTask(
                    net.minecraft.world.entity.monster.Zombie.class), () -> {});
            require(com.player2.playerengine.chains.MobDefenseChain.forceFieldAllowed(f.controller)
                    && !com.player2.playerengine.chains.MobDefenseChain.ownFightsAllowed(f.controller),
                    "r6: a direct order to fight still fights, the chain still picks nothing itself: "
                            + f.controller.getUserTaskChain().getCurrentTask());
            f.controller.getUserTaskChain().cancel(f.controller);
            f.conversation.clearTtsCooldown();
            say(f, "you may fight again", command("set_attack_hostiles on"));
            f.ticks(2);
            require(f.controller.isAttackHostilesOn() && com.player2.playerengine.chains.MobDefenseChain.ownFightsAllowed(f.controller)
                    && !com.player2.playerengine.player2api.status.AgentStatus.fromMod(f.controller).toString().contains("attackMobs"),
                    "r6: on again, and the status line is gone");
        }
    }

    /**
     * Owner request 2026-12-25 (round 6, item 19): what the body asks before a portal takes her. Idle (no job, the idle
     * state): no. A job or an order: yes. Following her owner: yes.
     */
    private static void aPortalTakesHerOnlyOnHerWay() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            require(body(f) != CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER
                    && f.controller.getUserTaskChain().getCurrentTask() == null, "r6: idle to begin with");
            require(!f.controller.onHerWayThroughPortals(), "r6: idle, a portal does not take her");
            say(f, "go there", command("goto 500 64 500"));
            require(f.controller.onHerWayThroughPortals(), "r6: on a job she goes through");
            f.controller.getUserTaskChain().cancel(f.controller);
            f.ticks(2);
            require(!f.controller.onHerWayThroughPortals(), "r6: the job is over, idle again");
            switchTo(f, false);
            f.conversation.clearTtsCooldown();
            say(f, "follow me", command("follow"), EMPTY);
            f.ticks(5);
            f.settle();
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "r6: she follows her owner");
            require(f.controller.onHerWayThroughPortals(), "r6: following her owner she goes through");
        }
    }

    /** The fixture body of another companion: a Zombie, so a hostile mob, standing beside her. */
    private static net.minecraft.world.entity.LivingEntity aHostileBeside(AutonomyFixture f) throws Exception {
        var peer = f.addPeer("Bea", false);
        AutonomyService.setOwn(f.server, f.owner.id, peer.controller().getCompanionCharacterId().value(), false);
        net.minecraft.world.entity.LivingEntity mob = peer.controller().getPlayer();
        require(mob instanceof net.minecraft.world.entity.monster.Enemy, "a hostile mob");
        return mob;
    }

    private static List<net.minecraft.world.entity.Entity> struck(AutonomyFixture f) {
        return f.body.struck == null ? List.of() : List.copyOf(f.body.struck);
    }

    /**
     * Round 6, A1 review (Opus FIX 1, Astra 1 and 2): every swing passes one gate. With her attack switch off none lands on a
     * hostile mob, also not one the force field queued before; a player's order to fight still lands; her own fight does
     * not, and switching off ends it.
     */
    private static void noSwingLandsOnAMobWhileOff() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var mob = aHostileBeside(f);
            f.controller.getControllerExtras().attack(mob);
            require(struck(f).size() == 1, "r6a1: with the switch on a swing lands");
            f.controller.setAttackHostiles(false);
            f.controller.getControllerExtras().attack(mob);
            require(struck(f).size() == 1, "r6a1: off, no swing lands on a mob");
            f.controller.runUserTask(new com.player2.playerengine.tasks.entity.KillEntitiesTask(
                    net.minecraft.world.entity.monster.Zombie.class), () -> {});
            f.controller.getControllerExtras().attack(mob);
            require(struck(f).size() == 2, "r6a1: a player's order to fight still lands");
            f.controller.getUserTaskChain().cancel(f.controller);
            f.controller.setAttackHostiles(true);
            var pulse = f.pulse();
            var own = pulse.accept("attack zombie", null, null, "Owner", 0L, AutonomyPulse.TurnKind.AUTONOMY);
            require(pulse.start(own), "r6a1: her own fight starts");
            AutonomyRun.inScope(own, () -> f.controller.runUserTask(new com.player2.playerengine.tasks.entity.KillEntitiesTask(
                    net.minecraft.world.entity.monster.Zombie.class), () -> {}));
            require(pulse.openRun() == own, "r6a1: her own fight is the open run");
            f.controller.setAttackHostiles(false);
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "r6a1: switching off ends her own fight");
            f.controller.getControllerExtras().attack(mob);
            require(struck(f).size() == 2, "r6a1: and no swing of it lands");
        }
    }

    /** Round 6, A1 review: off, a hostile close and a shield in her bag: she shields, she never strikes. */
    private static void sheShieldsWithoutStriking() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var mob = aHostileBeside(f);
            // In her off hand already, as the real body keeps it after the first equip (the fixture body has no Mob hands).
            f.body.inventory.offHand.set(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.SHIELD));
            f.controller.setAttackHostiles(false);
            var aura = new com.player2.playerengine.control.KillAura();
            for (int tick = 0; tick < 3; tick++) {
                f.ticks(1);
                aura.tickStart();
                aura.applyAura(mob);
                aura.tickEndWithoutStrikes(f.controller);
            }
            require(aura.isShielding(), "r6a1: she raises the shield against the mob beside her: has "
                    + f.controller.getItemStorage().hasItem(net.minecraft.world.item.Items.SHIELD) + ", offhand "
                    + f.body.inventory.offHand.get(0) + ", safe " + f.controller.getBaritone().getPathingBehavior().isSafeToCancel()
                    + ", surrounded " + com.player2.playerengine.util.helpers.WorldHelper.isSurroundedByHostiles(f.controller)
                    + ", falling " + f.controller.getMLGBucketChain().isFalling(f.controller));
            require(struck(f).isEmpty(), "r6a1: and strikes nothing");
        }
    }

    /**
     * Round 6, A1 review: while she may not strike, an angry hostile close by and health at or below 10 make her get away,
     * whatever her armour (the old rule asked for it: iron at 9 health or diamond never counted as vulnerable); a horde
     * she cannot deal with makes her leave, as before and now also while off.
     */
    private static void sheGetsAwayWhateverHerArmour() throws Exception {
        var chain = com.player2.playerengine.chains.MobDefenseChain.class;
        require(com.player2.playerengine.chains.MobDefenseChain.FLEE_HEALTH_WITHOUT_STRIKES == 10.0F, "r6a1: the limit");
        for (float health : new float[]{9.0F, 10.0F}) {
            require(com.player2.playerengine.chains.MobDefenseChain.getsAwayWithoutStrikes(health, true),
                    "r6a1: an angry mob close at " + health + " health: she gets away");
        }
        require(!com.player2.playerengine.chains.MobDefenseChain.getsAwayWithoutStrikes(11.0F, true)
                && !com.player2.playerengine.chains.MobDefenseChain.getsAwayWithoutStrikes(9.0F, false),
                "r6a1: not with more health, not without an angry mob close");
        var outmatched = chain.getDeclaredMethod("outmatched", int.class, int.class, boolean.class);
        outmatched.setAccessible(true);
        require((boolean) outmatched.invoke(null, 0, 2, false) && !(boolean) outmatched.invoke(null, 3, 2, false),
                "r6a1: a horde she cannot deal with");
        try (var f = new AutonomyFixture()) {
            meet(f);
            require(com.player2.playerengine.chains.MobDefenseChain.strikesAllowed(f.controller), "r6a1: on, as before");
            f.controller.setAttackHostiles(false);
            require(!com.player2.playerengine.chains.MobDefenseChain.strikesAllowed(f.controller),
                    "r6a1: off without a player's order, the rules above apply");
        }
    }

    /** Round 6, A1 review (Astra 3): the chain's own fight from before the switch went off ends at its next look. */
    private static void theChainsOwnFightEndsWithTheSwitch() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var chain = f.controller.getMobDefenseChain();
            chain.setTask(new com.player2.playerengine.tasks.entity.KillEntitiesTask(net.minecraft.world.entity.monster.Zombie.class));
            require(chain.getCurrentTask() != null, "r6a1: the chain fights");
            chain.getPriority();
            require(chain.getCurrentTask() != null, "r6a1: on, the fight goes on");
            f.controller.setAttackHostiles(false);
            chain.getPriority();
            require(chain.getCurrentTask() == null, "r6a1: off, the old fight is dropped");
        }
    }

    /**
     * Round 6, A1 review (Opus FIX 2): with the switch off her own attack on a mob is refused with a plain reason, in her
     * free time; a player's attack is not; her want question has no "fight".
     */
    private static void herOwnAttackIsRefusedWhileOff() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            f.controller.setAttackHostiles(false);
            turn(f, true, command("attack zombie"));
            require(actionLines(f).get(0).startsWith("attack zombie: refused: you do not attack mobs by yourself now"),
                    "r6a1: her own attack is refused: " + actionLines(f));
            require(f.controller.getUserTaskChain().getCurrentTask() == null, "r6a1: nothing runs");
            var wants = f.transport.requests.stream().filter(r -> OfflineChatService.WANT_CHAT.equals(r.endpoint())).toList();
            var messages = wants.get(wants.size() - 1).body().getAsJsonArray("messages");
            String question = com.google.gson.JsonParser.parseString(messages.get(messages.size() - 1).getAsJsonObject()
                    .get("content").getAsString()).getAsJsonObject().get("autonomy").getAsString();
            require(question.equals(com.player2.playerengine.autonomy.AutonomyMessage.WANT_TEXT_WITHOUT_FIGHT),
                    "r6a1: her want question while off has no fight: " + question);
            say(f, "attack the zombie", command("attack zombie"));
            require(actionLines(f).stream().noneMatch(line -> line.startsWith("attack zombie: refused")
                    && actionLines(f).indexOf(line) == 0), "r6a1: a player's attack is not refused: " + actionLines(f));
            require(com.player2.playerengine.autonomy.AutonomyMessage.wantText(10, false)
                    .equals(com.player2.playerengine.autonomy.AutonomyMessage.WANT_TEXT_WITHOUT_FIGHT)
                    && !com.player2.playerengine.autonomy.AutonomyMessage.WANT_TEXT_WITHOUT_FIGHT.contains("fight")
                    && com.player2.playerengine.autonomy.AutonomyMessage.WANT_TEXT.contains(" fish, fight, build,"),
                    "r6a1: no fight in her want question while off");
        }
    }

    /** Round 6, A1 review (N1): the last word about fighting wins: off after a guard order, on again with a new one. */
    private static void theLastWordAboutFightingWins() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var mob = aHostileBeside(f);
            say(f, "guard here", command("hero"));
            f.ticks(5);
            say(f, "don't attack mobs", command("set_attack_hostiles off"));
            require(!f.controller.isAttackHostilesOn(), "r6a1: off after the guard order");
            int before = struck(f).size();
            f.controller.getControllerExtras().attack(mob);
            require(struck(f).size() == before, "r6a1: as a guard she does not strike either");
            say(f, "guard here again", command("hero"));
            require(f.controller.isAttackHostilesOn(), "r6a1: a new guard order turns her attacks on again");
        }
    }

    /**
     * Round 6, A1 review (Astra 4): the portal rule asks for her intent. Following her owner who crossed a tick ahead (she
     * waits for him): yes. A nod alone while idle is no job: no.
     */
    private static void aNodIsNoJobForAPortal() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            f.controller.getCommandExecutor().execute("@bodylang nod_head");
            require(f.controller.getUserTaskChain().getCurrentTask() != null, "r6a1: the nod runs");
            require(!f.controller.onHerWayThroughPortals(), "r6a1: a nod alone is no job for a portal");
        }
    }

    private static void aPortalFollowsTheIntent() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            switchTo(f, false);
            f.conversation.clearTtsCooldown();
            say(f, "follow me", command("follow"), EMPTY);
            f.ticks(5);
            f.settle();
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "r6a1: she follows");
            AutonomyFixture.World nether = AutonomyFixture.allocate(AutonomyFixture.World.class);
            for (var field : AutonomyFixture.World.class.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                field.set(nether, field.get(f.world));
            }
            nether.key = net.minecraft.world.level.Level.NETHER;
            f.owner.world = nether;
            f.ticks(5);
            require(body(f) != CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER, "r6a1: the owner crossed, she waits: " + body(f));
            require(f.controller.onHerWayThroughPortals(), "r6a1: following her owner who crossed, she goes through");
            f.owner.world = f.world;
        }
    }

    /** One tick of the force field without strikes, with the chain's own rule for the shield (round 6, joint review). */
    private static boolean shieldTick(AutonomyFixture f, com.player2.playerengine.control.KillAura aura,
            net.minecraft.world.entity.Entity mob, float health, boolean retreating) {
        boolean mayShield = com.player2.playerengine.chains.MobDefenseChain.shieldsWhileOff(f.controller, health, true, retreating);
        aura.tickStart();
        aura.applyAura(mob);
        aura.tickEndWithoutStrikes(f.controller, mayShield);
        return mayShield;
    }

    /**
     * Round 6, joint review (Astra 3): with attacks off and a shield, one angry zombie beside her: standing with nothing to
     * do she shields; on a job, following her owner, at 9 health (she gets away) or retreating the shield stays down and a
     * shield held before is let go (inputs and the interaction pause); never a strike.
     */
    private static void theShieldNeverHoldsUpHerWay() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            var mob = aHostileBeside(f);
            f.body.inventory.offHand.set(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.SHIELD));
            f.controller.setAttackHostiles(false);
            var aura = new com.player2.playerengine.control.KillAura();
            require(shieldTick(f, aura, mob, 20.0F, false) && aura.isShielding(), "rj: standing with nothing to do she shields");
            say(f, "go there", command("goto 500 64 500"));
            require(!shieldTick(f, aura, mob, 20.0F, false) && !aura.isShielding()
                    && !f.controller.getInputControls().isHeldDown(com.player2.playerengine.automaton.api.utils.input.Input.SNEAK)
                    && !f.controller.getExtraBaritoneSettings().isInteractionPaused(),
                    "rj: on a job the shield is let go and her job goes on");
            f.controller.getUserTaskChain().cancel(f.controller);
            f.ticks(2);
            require(shieldTick(f, aura, mob, 20.0F, false) && aura.isShielding(), "rj: idle again, she shields");
            require(!shieldTick(f, aura, mob, 9.0F, false) && !aura.isShielding(), "rj: at 9 health she gets away instead");
            require(!shieldTick(f, aura, mob, 20.0F, true) && !aura.isShielding(), "rj: retreating, no shield");
            switchTo(f, false);
            f.conversation.clearTtsCooldown();
            say(f, "follow me", command("follow"), EMPTY);
            f.ticks(5);
            f.settle();
            require(!shieldTick(f, aura, mob, 20.0F, false) && !aura.isShielding(), "rj: following, no shield");
            require(struck(f).isEmpty(), "rj: never a strike");
        }
    }

    /** Ticks until the predicate holds or the limit is reached; the number of ticks. */
    private static int ticksUntil(AutonomyFixture f, int limit, java.util.function.BooleanSupplier done) throws Exception {
        int ticks = 0;
        while (!done.getAsBoolean() && ticks < limit) {
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            ticks++;
        }
        return ticks;
    }

    /**
     * Round 6, joint review (Astra 8, Opus N1): her own goto that gets no nearer ends after 2 minutes with one result the
     * model reads, and her next own decision comes as after any other ended job.
     */
    private static void herOwnWalkWithoutAWayEnds() throws Exception {
        herOwnWalkWithoutAWayEnds("goto 500 64 500");
        herOwnWalkWithoutAWayEnds("goto 500 500"); // a task with an end of its own
    }

    /** The End is a trip that no task can make; it would stand there for good, also for a player. */
    private static void noTripToTheEnd() throws Exception {
        for (boolean own : new boolean[]{true, false}) {
            for (String line : new String[]{"goto END", "goto 0 64 0 END"}) {
                try (var f = new AutonomyFixture()) {
                    meet(f);
                    turn(f, own, command(line));
                    f.settle();
                    require(f.controller.getUserTaskChain().getCurrentTask() == null
                            && actionLines(f).stream().anyMatch(said -> said.contains("can't travel to or from the End")),
                            "rj: " + line + (own ? ", her own" : ", a player's") + ": " + actionLines(f));
                }
            }
        }
    }

    private static void herOwnWalkWithoutAWayEnds(String walk) throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            turn(f, true, command(walk));
            require(f.controller.getUserTaskChain().getCurrentTask() != null, "rj: her own walk runs");
            int ticks = ticksUntil(f, 3_000, () -> f.controller.getUserTaskChain().getCurrentTask() == null);
            require(f.controller.getUserTaskChain().getCurrentTask() == null
                    && ticks >= (int) com.player2.playerengine.tasks.movement.CustomBaritoneGoalTask.OWN_WALK_NO_PROGRESS_TICKS - 5,
                    "rj: her own walk without a way ends after 2 minutes, here after " + ticks + " ticks");
            f.settle();
            List<String> lines = actionLines(f);
            require(lines.get(0).startsWith(walk + ": failed: no way found to that place")
                    && lines.stream().filter(line -> line.contains("no way found")).count() == 1,
                    "rj: one result she reads: " + lines);
            int before = f.chats().size();
            f.transport.script(EMPTY, false);
            ticksUntil(f, 1_000, () -> f.chats().size() > before);
            require(f.chats().size() > before, "rj: her next own decision comes");
        }
    }

    /** Round 6, joint review: her own long walk that keeps getting nearer goes on past 2 minutes. */
    private static void herOwnLongWalkGoesOn() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            turn(f, true, command("goto 5000 64 0"));
            for (int step = 1; step <= 6; step++) {
                ticksUntil(f, 600, () -> false);
                var at = new net.minecraft.world.phys.Vec3(step * 200, 64, 0);
                AutonomyFixture.set(f.body, "position", at);
                AutonomyFixture.set(f.body, "blockPosition", net.minecraft.core.BlockPos.containing(at));
            }
            require(f.controller.getUserTaskChain().getCurrentTask() != null && actionLines(f).stream()
                    .noneMatch(line -> line.contains("no way found")), "rj: getting nearer, her walk goes on after 3 minutes");
            say(f, "stop", command("stop"));
            f.ticks(2);
            require(f.controller.getUserTaskChain().getCurrentTask() == null && actionLines(f).stream()
                    .noneMatch(line -> line.contains("no way found")), "rj: a stop ends it as before");
        }
    }

    /** Round 6, joint review: a walk a player ordered goes on trying, as before. */
    private static void aPlayersWalkGoesOnTrying() throws Exception {
        try (var f = new AutonomyFixture()) {
            meet(f);
            say(f, "go there", command("goto 500 64 500"));
            ticksUntil(f, 3_000, () -> false);
            require(f.controller.getUserTaskChain().getCurrentTask() != null && actionLines(f).stream()
                    .noneMatch(line -> line.contains("no way found")), "rj: a player's walk goes on trying");
        }
    }

    // ---- What the player and the model say ----

    /** One turn: the player's, or that of the next autonomy message. The replies answer it and what follows at once. */
    static void turn(AutonomyFixture f, boolean own, String... replies) throws Exception {
        if (!own) {
            say(f, "please", replies);
            f.conversation.clearTtsCooldown();
            return;
        }
        for (String reply : replies) f.transport.script(reply, false);
        ownTurn(f);
        f.settle();
        f.conversation.clearTtsCooldown();
    }

    /** Up to the request of the next autonomy message; a long wait is cut short by a new entry. */
    private static void ownTurn(AutonomyFixture f) throws Exception {
        int before = f.chats().size();
        for (int i = 0; i < 50 && f.chats().size() == before && !f.conversation.isProcessingForSelfTest(); i++) f.ticks(1);
        if (f.chats().size() == before && !f.conversation.isProcessingForSelfTest()) {
            AutonomyService.setSetupHold(f.server, f.owner.id, true);
            f.ticks(1);
            AutonomyService.setSetupHold(f.server, f.owner.id, false);
        }
        f.advanceToRequest(before);
    }

    /** Another player beside the owner. */
    static AutonomyFixture.Person guest(AutonomyFixture f) throws Exception {
        var peer = f.addPeer("Bea", true);
        AutonomyService.setOwn(f.server, peer.owner().id, peer.controller().getCompanionCharacterId().value(), false);
        return peer.owner();
    }

    /** Autonomy: real chat delivery before inline start. Player: command still waits in the server queue. */
    static void accepted(AutonomyFixture f, boolean own, String line, Runnable beforeStart) throws Exception {
        var response = com.google.gson.JsonParser.parseString(command(line)).getAsJsonObject();
        if (own) response.addProperty("message", "TEST17_ACCEPTED");
        var reply = f.transport.script(response.toString(), true);
        f.held.add(reply);
        int before = f.chats().size();
        if (own) {
            f.advanceToRequest(before);
        } else {
            f.conversation.clearTtsCooldown();
            f.conversation.onEvent(new Event.UserMessage("please", "Owner", false, f.owner.id));
            f.ticks(1);
        }
        reply.awaitCaptured();
        f.server.drain();
        if (own) {
            var acted = new java.util.concurrent.atomic.AtomicBoolean();
            f.owner.lineObserver = spoken -> {
                if (!test17Line(spoken, "TEST17_ACCEPTED") || !acted.compareAndSet(false, true)) return;
                require(f.server.isSameThread() && !Thread.holdsLock(f.conversation), "17(b): real monitor-free server delivery");
                require(f.pulse().openRun().commandLine().equals(line) && Probe.calls == 0,
                        "17(b): run accepted, command has not started");
                beforeStart.run();
            };
            try {
                reply.close();
                await(() -> acted.get() && !f.conversation.isProcessingForSelfTest(), "17(b): accepted reply committed");
            } finally { f.owner.lineObserver = null; }
            require(f.owner.lines.stream().filter(spoken -> test17Line(spoken, "TEST17_ACCEPTED")).count() == 1,
                    "17(b): the accepted line is delivered once");
        } else {
            reply.close();
            await(() -> f.pulse().openRun().commandLine().equals(line) && !f.conversation.isProcessingForSelfTest()
                    && !f.server.queue.isEmpty(), "the accepted reply");
            require(Probe.calls == 0, "the command waits");
        }
    }

    /** `agentic` up to the point where its plan is asked for; the returned reply is the plan. */
    static OfflineChatService.Reply plan(AutonomyFixture f, boolean own, String plan) throws Exception {
        f.transport.script(command("agentic do it"), false);
        var reply = f.transport.script(plan, true);
        f.held.add(reply);
        if (own) {
            ownTurn(f);
            f.settle();
        } else {
            heard(f, "do something big");
        }
        f.conversation.clearTtsCooldown();
        reply.awaitCaptured();
        return reply;
    }

    static void ownerStop(AutonomyFixture f) {
        com.player2.playerengine.player2api.manager.ConversationManager.onUserChatMessage(
                new Event.UserMessage("Ada, stop", "Owner", false, f.owner.id));
    }

    static void switchTo(AutonomyFixture f, boolean on) {
        AutonomyService.setOwn(f.server, f.owner.id, f.character.id(), on);
        f.ticks(1);
    }

    static String command(String line) {
        JsonObject reply = new JsonObject();
        reply.addProperty("message", "");
        reply.addProperty("command", line);
        return reply.toString();
    }

    static String plan(String... kinds) {
        List<String> steps = new ArrayList<>();
        for (String kind : kinds) {
            steps.add("{\"id\":\"s" + steps.size() + "\",\"kind\":\"" + kind + "\",\"args\":" + switch (kind) {
                case "setup_farm" -> "{\"kind\":\"sugar_cane\"}";
                case "gather_loose_items" -> "{\"itemfilters\":\"minecraft:dirt\"}";
                default -> "{}";
            } + "}");
        }
        return "{\"schemaVersion\":" + com.player2.playerengine.agentic.AgenticSchemas.PLAN_SCHEMA_VERSION
                + ",\"goalSummary\":\"the job\",\"steps\":[" + String.join(",", steps) + "]}";
    }

    /** The player says something; the replies answer this turn and whatever it leads to at once. */
    static void say(AutonomyFixture f, String text, String... replies) throws Exception {
        for (String reply : replies) f.transport.script(reply, false);
        heard(f, text);
    }

    static void heard(AutonomyFixture f, String text) throws Exception {
        int before = f.chats().size();
        f.conversation.clearTtsCooldown();
        f.conversation.onEvent(new Event.UserMessage(text, "Owner", false, f.owner.id));
        f.ticks(1);
        await(() -> f.chats().size() > before, "the player's turn");
        f.settle();
    }

    static void release(AutonomyFixture f, OfflineChatService.Reply reply) throws Exception {
        reply.close();
        await(() -> !f.server.queue.isEmpty(), "the plan's way back to the server thread");
        f.server.drain();
    }

    static void moveTo(AutonomyFixture f, int x, int y, int z) throws Exception {
        set(f.body, "position", new Vec3(x, y, z));
        set(f.body, "blockPosition", new BlockPos(x, y, z));
        set(f.body, "bb", new AABB(x, y, z, x + 1, y + 2, z + 1));
    }

    /** The answer to the first message is always a greeting, whatever the model says. */
    static void meet(AutonomyFixture f) throws Exception {
        say(f, "Hello", EMPTY);
        f.conversation.clearTtsCooldown();
        for (int i = 0; i < 400 && f.controller.getUserTaskChain().hasActiveForegroundTask(); i++) f.ticks(1);
        require(!f.controller.getUserTaskChain().hasActiveForegroundTask(), "the greeting ended");
        set(f.controller.getModSettings(), "enableAgenticPlanner", true);
        Probe.calls = 0;
        Probe.kept = null;
    }

    // ---- What happened ----

    /** Exactly one autonomy message at the 40th quiet tick and none after it; nothing else is asked. */
    static JsonObject oneMessage(AutonomyFixture f, String id) throws Exception {
        int index = f.chats().size();
        f.expectEntry(id, 0);
        require(f.isAutonomy(index), id + ": an autonomy message");
        f.held.get(f.held.size() - 1).close();
        f.settle();
        f.conversation.clearTtsCooldown();
        return f.envelope(index);
    }

    /** Like oneMessage, where an entry other than the command's end decided the wait. */
    static JsonObject tellsWithin(AutonomyFixture f, String id) throws Exception {
        int before = f.chats().size();
        f.transport.script(EMPTY, false);
        for (int i = 0; i < 45 && f.chats().size() == before; i++) f.ticks(1);
        await(() -> f.chats().size() == before + 1, id + ": a message");
        f.settle();
        f.conversation.clearTtsCooldown();
        require(f.isAutonomy(before), id + ": an autonomy message");
        silent(f, 200, id);
        return f.envelope(before);
    }

    /** The ordinary prompt after a command, as the request at index; its reply is scripted already. */
    static void followUp(AutonomyFixture f, int index, String text) throws Exception {
        for (int i = 0; i < 60 && f.chats().size() <= index; i++) {
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            f.settle();
        }
        require(f.chats().size() == index + 1 && !f.isAutonomy(index), "one ordinary prompt, got " + (f.chats().size() - index));
        require(asked(f, index, text), "the prompt says \"" + text + "\": " + f.tail(index));
        f.settle();
        f.conversation.clearTtsCooldown();
    }

    /** Whether the request has this text. An ordinary envelope is cut for the model and need not be JSON. */
    static boolean asked(AutonomyFixture f, int index, String text) {
        return f.tail(index).contains(text) || f.tail(index).contains(text.replace("\"", "\\\""));
    }

    /** Test only: the counted calls of the last 5 minutes are forgotten (a test about something else than the limit). */
    static void forgetCalls(AutonomyFixture f) throws Exception {
        var field = AutonomyPulse.class.getDeclaredField("calls");
        field.setAccessible(true);
        synchronized (f.pulse()) {
            ((java.util.Collection<?>) field.get(f.pulse())).clear();
        }
    }

    /** No request of any kind, and none queued. */
    static void silent(AutonomyFixture f, int ticks, String id) throws Exception {
        int before = f.chats().size();
        f.conversation.clearTtsCooldown();
        f.ticks(ticks);
        require(f.chats().size() == before && f.conversation.queuedEventCountForSelfTest() == 0
                && !f.conversation.isProcessingForSelfTest(), id + ": nothing is sent");
    }

    static List<String> actions(JsonObject envelope) {
        return withoutTestAim(List.of(envelope.get("lastActions").getAsString().split("\n")));
    }

    static List<String> actionLines(AutonomyFixture f) {
        return withoutTestAim(f.pulse().log().lines(f.server.ticks));
    }

    /** Round 5: the test transport's own want is every own run's aim; these tests check the lines without it. */
    private static List<String> withoutTestAim(List<String> lines) {
        String aim = " (your aim: " + OfflineChatService.AUTO_WANT + ")";
        return lines.stream().map(line -> line.replace(aim, "")).toList();
    }

    static List<String> log(AutonomyFixture f) {
        return f.pulse().log().entries().stream().map(e -> e.note().command() + " " + e.note().result()
                + (e.note().note() == null ? "" : " [" + e.note().note() + "]")).toList();
    }

    static List<String> keys(AutonomyFixture f) {
        return f.owner.lines.stream().map(line -> line.getContents() instanceof TranslatableContents key
                ? key.getKey() : line.getString()).toList();
    }

    static int count(AutonomyFixture f, String key) {
        return (int) keys(f).stream().filter(key::equals).count();
    }

    private static final int[] WAITS = {40, 600, 1_200, 2_400, 4_800, 6_000};
    static final java.util.Map<CompanionDefaultState, CompanionDefaultExecutionStatus> ACTIVE = java.util.Map.of(
            CompanionDefaultState.IDLE, CompanionDefaultExecutionStatus.ACTIVE_IDLE,
            CompanionDefaultState.HERO, CompanionDefaultExecutionStatus.ACTIVE_HERO,
            CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultExecutionStatus.ACTIVE_FOLLOW_OWNER);

    static CompanionDefaultExecutionStatus body(AutonomyFixture f) {
        return f.controller.getDefaultStateChain().currentView().executionStatus();
    }

    static CompanionDefaultState order(AutonomyFixture f) {
        return AutonomyService.order(f.server, f.owner.id, f.character.id()).map(order -> order.state()).orElse(null);
    }

    static Path file(AutonomyFixture f, String name) {
        return f.root.resolve("player2npc/persistentdata/owners").resolve(f.owner.id.toString())
                .resolve(f.character.id()).resolve(name);
    }

    static byte[] behavior(AutonomyFixture f) throws Exception {
        Path file = file(f, "behavior.json");
        return Files.exists(file) ? Files.readAllBytes(file) : new byte[0];
    }

    /** A command that ends in each way a command can end. */
    static final class Probe extends Command {
        static int calls;
        /** The end of the last "later" line. */
        static Runnable kept;

        private Probe() throws CommandException {
            super("probe", "test command", new Arg<>(String.class, "mode"), new Arg<>(String.class, "tag", "", 1, false));
        }

        static void register(AutonomyFixture f) throws Exception {
            f.controller.getCommandExecutor().registerNewCommand(new Probe());
        }

        @Override protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
            calls++;
            switch (parser.get(String.class)) {
                case "clean" -> finish();
                case "note" -> finishWithNote("one log was out of reach");
                case "info" -> finishWithInfo("three chests");
                case "error" -> finishWithError("no path to the place");
                case "durable" -> finishDurablyReported(true);
                case "durable_failed" -> finishDurablyReported(false);
                case "later" -> kept = this::finish;
                case "late_job" -> kept = AutonomyRun.carry(() -> mod.runUserTaskTracked("probe", "probe",
                        new com.player2.playerengine.tasks.movement.GetToBlockTask(new BlockPos(700, 64, 700)),
                        com.player2.playerengine.executor.RollbackPolicy.NONE, this::finish));
                case "job" -> mod.runUserTask(new com.player2.playerengine.tasks.movement.GetToBlockTask(
                        new BlockPos(700, 64, 700)), this::finish);
                default -> throw new CommandException("unknown mode");
            }
        }
    }

    static int executedCases() { return executedCases; }

    interface Check { void run() throws Exception; }

    static void run(AssertionError failures, String id, Check check) {
        if (!AutonomyFixture.selectedCase(id)) return;
        executedCases++;
        try {
            check.run();
            System.out.println("PASS " + id);
        } catch (Exception | AssertionError problem) {
            String message = String.valueOf(problem.getMessage());
            System.out.println("FAIL " + id + ": " + problem.getClass().getSimpleName() + " "
                    + message.substring(0, Math.min(300, message.length())));
            problem.printStackTrace(System.out);
            failures.addSuppressed(new AssertionError(id, problem));
        }
    }
}
