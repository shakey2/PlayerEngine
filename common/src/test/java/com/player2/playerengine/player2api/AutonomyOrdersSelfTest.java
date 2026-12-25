package com.player2.playerengine.player2api;

import static com.player2.playerengine.player2api.AutonomyCommandsSelfTest.*;
import static com.player2.playerengine.player2api.AutonomyFixture.EMPTY;
import static com.player2.playerengine.player2api.AutonomyFixture.await;
import static com.player2.playerengine.player2api.AutonomyFixture.require;

import com.player2.playerengine.autonomy.AutonomyHold;
import com.player2.playerengine.autonomy.AutonomyPulse;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.autonomy.AutonomyService;
import com.player2.playerengine.gate.CompanionWorkGate;
import com.player2.playerengine.state.CompanionDefaultExecutionStatus;
import com.player2.playerengine.state.CompanionDefaultState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.Level;

/**
 * What a player's order or stop holds back, and which job ends it. Every job comes from a real reply through the real
 * dispatch, planner, recovery and chains; no test tells the pulse or the service that a job began or that a hold is over.
 */
public final class AutonomyOrdersSelfTest {
    /** Plans whose first job comes without a ticket, with a ticket, and as the check before a sugar cane farm. */
    private static final List<String> PLANS = List.of("resolve_storage_chest", "gather_loose_items", "setup_farm");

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
        AssertionError failures = new AssertionError("Autonomy order checks failed");
        run(failures, "11 stop", AutonomyOrdersSelfTest::aStopIsNotUndone);
        for (boolean own : new boolean[]{false, true}) for (String how : List.of("phrase", "reply")) {
            run(failures, "11b late plan " + (own ? "own " : "asked ") + how, () -> aPlanAfterAStopStartsNothing(own, how));
        }
        run(failures, "11b ticket", AutonomyOrdersSelfTest::aStopBeforeTheTicketIsInstalled);
        run(failures, "11b late job", AutonomyOrdersSelfTest::aJobOfADroppedRunIsRefused);
        run(failures, "11b off", AutonomyOrdersSelfTest::withAutonomyOffALatePlanStarts);
        run(failures, "12 orders", AutonomyOrdersSelfTest::ordersKeepTheSavedState);
        run(failures, "12b asked job", () -> anOrderWaitsForARunningJob(false));
        // Owner decision 2026-12-24 (playtest 3): an order cuts off any job the companion chose itself.
        run(failures, "12b own job", () -> anOrderCancelsAnOwnJob("goto 500 64 500", "hero"));
        run(failures, "12b continued request", AutonomyOrdersSelfTest::anOrderWaitsForAContinuedRequest);
        run(failures, "12b second step", AutonomyOrdersSelfTest::anOrderWaitsForTheSecondPart);
        run(failures, "12b stop", AutonomyOrdersSelfTest::aStopEndsTheJobAndTheOrder);
        run(failures, "12b own follow", () -> anOrderCancelsAnOwnJob("follow", "set_default_state IDLE"));
        run(failures, "12b own fish", () -> anOrderCancelsAnOwnJob("fish", "hero"));
        run(failures, "fixD follow after her own follow", AutonomyOrdersSelfTest::aPlayersFollowAfterHerOwnFollowIsTheOrder);
        run(failures, "fixE peer follow during her own follow", AutonomyOrdersSelfTest::aPeerLinesFollowDuringHerOwnFollowIsADuplicate);
        for (String plan : PLANS) for (boolean stop : new boolean[]{false, true}) {
            run(failures, "12c " + (stop ? "stop " : "order ") + plan, () -> aLatePlanEndsTheHold(plan, stop));
        }
        run(failures, "12d order", () -> aFailedPlanLeavesTheHold(false));
        run(failures, "12d stop", () -> aFailedPlanLeavesTheHold(true));
        run(failures, "12e asked", () -> aPlanOfAnOlderRequestLeavesTheOrder(false));
        run(failures, "12e own", () -> aPlanOfAnOlderRequestLeavesTheOrder(true));
        run(failures, "12f order scan", () -> aLaterStepEndsTheHold(false, "probe info"));
        run(failures, "12f stop scan", () -> aLaterStepEndsTheHold(true, "probe info"));
        run(failures, "12f order report", () -> aLaterStepEndsTheHold(false, "read_signs"));
        run(failures, "12f stop report", () -> aLaterStepEndsTheHold(true, "read_signs"));
        run(failures, "12g scan", AutonomyOrdersSelfTest::aNewerScanDoesNotLendItsNumber);
        // Owner decision 2026-12-24 (round 5, playtest 4): a stop step of a player's request ends with its job.
        run(failures, "12g stop and go", AutonomyOrdersSelfTest::aJobOfTheSameLineEndsTheStop);
        run(failures, "12g stop then a later job", AutonomyOrdersSelfTest::aJobOfALaterReplyEndsTheStop);
        run(failures, "12g only a stop", AutonomyOrdersSelfTest::aStopWithoutAJobHolds);
        run(failures, "12g same request", AutonomyOrdersSelfTest::aJobOfTheSameRequestLeavesTheOrder);
        run(failures, "12g gesture", AutonomyOrdersSelfTest::aGestureLeavesTheOrder);
        run(failures, "12g only a gesture", AutonomyOrdersSelfTest::aGestureIsNoJobToWaitFor);
        run(failures, "12g gate", AutonomyOrdersSelfTest::aRefusedJobLeavesTheOrder);
        run(failures, "12g same order", AutonomyOrdersSelfTest::theSameOrderAgainIsNewer);
        for (boolean stop : new boolean[]{false, true}) for (boolean planned : new boolean[]{false, true}) {
            run(failures, "37 " + (stop ? "stop " : "guard ") + (planned ? "planned" : "mined"), () -> theTextsAreTrue(stop, planned));
        }
        run(failures, "not saved", AutonomyOrdersSelfTest::anOrderThatIsNotSavedIsTold);
        run(failures, "not removed", AutonomyOrdersSelfTest::aFailedRemovalIsRepairedAtTheJobsEnd);
        if (failures.getSuppressed().length != 0) throw failures;
        require(!AutonomyFixture.hasCaseSelector() || AutonomyCommandsSelfTest.executedCases() > 0, "case selector matched no order case");
        System.out.println("AutonomyOrdersSelfTest: " + (AutonomyFixture.hasCaseSelector() ? "selected" : "all") + " checks passed");
    }

    // ---- 11: a stop ----

    private static void aStopIsNotUndone() throws Exception {
        try (var f = started()) {
            say(f, "go there", command("goto 500 64 500"));
            ownerStop(f);
            require(!working(f) && log(f).get(0).startsWith("goto 500 64 500 CANCELLED"), "11: the job is over " + log(f));
            silent(f, 10_000, "11: stopped");
            talk(f, "wave", command("bodylang greeting"));
            talk(f, "hello there", EMPTY);
            talk(f, "look around", command("probe info"), EMPTY);
            talk(f, "listen", command("chatclef on"), EMPTY);
            require(f.pulse().stopHeld() && f.pulse().hold() == AutonomyHold.STOPPED, "11: none of this ends the stop");
            f.replaceBody(Level.OVERWORLD, true);
            f.ticks(1);
            Probe.register(f);
            silent(f, 1_000, "11: a new body stays stopped");
            require(f.pulse().stopHeld(), "11: still stopped");
            meet(f);
            say(f, "go there", command("goto 500 64 500"));
            require(f.pulse().hold() == AutonomyHold.NONE, "11: a new job ends the stop");
            silent(f, 60, "11: no message during the job");
            moveTo(f, 500, 64, 500);
            oneMessage(f, "11 after the new job");
        }
    }

    // ---- 11b: a plan that arrives after a stop ----

    private static void aPlanAfterAStopStartsNothing(boolean own, String how) throws Exception {
        try (var f = started()) {
            var plan = plan(f, own, plan("resolve_storage_chest"));
            require(log(f).get(0).equals("agentic do it RUNNING"), "11b: planning " + log(f));
            f.ticks(20);
            if (how.equals("phrase")) ownerStop(f);
            else talk(f, "leave it, please", command("stop"));
            require(f.pulse().stopHeld(), "11b: stopped");
            List<String> told = keys(f);
            int asked = f.chats().size();
            release(f, plan);
            for (int i = 0; i < 100; i++) {
                f.ticks(1);
                require(!working(f), "11b: no task is installed");
            }
            silent(f, 9_900, "11b: after the late plan");
            require(f.chats().size() == asked && keys(f).equals(told), "11b: no line, no prompt " + keys(f));
            require(log(f).stream().filter(line -> line.startsWith("agentic")).toList().equals(List.of("agentic do it CANCELLED")),
                    "11b: one end, as cancelled " + log(f));
            require(f.pulse().stopHeld() && f.pulse().openRun() == AutonomyRun.NONE, "11b: the stop stays");
        }
    }

    private static void aStopBeforeTheTicketIsInstalled() throws Exception {
        for (int wait = 0; wait < 3; wait++) {
            try (var f = started()) {
                var plan = plan(f, false, plan("gather_loose_items"));
                release(f, plan);
                require(!working(f) && log(f).get(0).equals("agentic do it RUNNING"), "11b: the ticket comes first " + log(f));
                if (wait > 0) awaitTicket(f);
                if (wait > 1) f.server.drain();
                require(!working(f), "11b: saved, but not installed");
                ownerStop(f);
                List<String> told = keys(f);
                for (int i = 0; i < 200; i++) {
                    f.ticks(1);
                    if (i < 20) Thread.sleep(10); // its files are written by another thread
                    require(!working(f), "11b: no task is installed after the stop");
                }
                silent(f, 1_000, "11b: after the ticket");
                require(keys(f).equals(told), "11b: no line " + keys(f));
                require(log(f).equals(List.of("agentic do it CANCELLED")), "11b: one end, as cancelled " + log(f));
                require(f.pulse().stopHeld(), "11b: the stop stays");
            }
        }
    }

    private static void aJobOfADroppedRunIsRefused() throws Exception {
        try (var f = started()) {
            say(f, "wait, then go", command("probe late_job"));
            ownerStop(f);
            List<String> told = keys(f);
            Probe.kept.run();
            require(!working(f), "11b: the chain refuses the job");
            silent(f, 200, "11b: after the late job");
            require(keys(f).equals(told) && log(f).equals(List.of("probe late_job CANCELLED")), "11b: " + keys(f) + log(f));
            require(f.pulse().stopHeld(), "11b: the stop stays");
        }
    }

    private static void awaitTicket(AutonomyFixture f) throws Exception {
        await(() -> {
            try (var files = Files.walk(f.root)) {
                return files.anyMatch(file -> file.getParent().endsWith("tickets") && file.toString().endsWith(".json"));
            } catch (java.io.IOException | java.io.UncheckedIOException moving) {
                return false;
            }
        }, "the saved ticket");
    }

    private static void withAutonomyOffALatePlanStarts() throws Exception {
        try (var f = started()) {
            switchTo(f, false);
            var plan = plan(f, false, plan("resolve_storage_chest"));
            ownerStop(f);
            release(f, plan);
            require(working(f), "11b: as before, the plan starts");
        }
    }

    // ---- 12: orders ----

    private static void ordersKeepTheSavedState() throws Exception {
        try (var f = started()) {
            switchTo(f, false);
            talk(f, "guard here", command("hero"), EMPTY);
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12: saved Hero");
            byte[] saved = behavior(f);
            switchTo(f, true);
            f.ticks(5);
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_IDLE, "12: autonomous without an order");
            moveTo(f, 40, 64, 0);
            int orders = 0;
            for (var state : List.of(CompanionDefaultState.FOLLOW_OWNER, CompanionDefaultState.IDLE, CompanionDefaultState.HERO)) {
                talk(f, "do this", command(state == CompanionDefaultState.HERO ? "hero" : state == CompanionDefaultState.IDLE
                        ? "set_default_state IDLE" : "follow"), EMPTY);
                f.ticks(2);
                require(order(f) == state && body(f) == ACTIVE.get(state), "12: " + state + " runs " + body(f));
                require(orderLines(f).size() == ++orders, "12: the player is told once " + keys(f));
                silent(f, 10_000, "12: during " + state);
                require(Arrays.equals(saved, behavior(f)), "12: behavior.json stays during " + state);
            }
            f.replaceBody(Level.OVERWORLD, true);
            AutonomyService.reload(f.server, f.owner.id, f.character.id());
            f.ticks(5);
            var kept = AutonomyService.order(f.server, f.owner.id, f.character.id()).orElseThrow();
            require(kept.state() == CompanionDefaultState.HERO && kept.anchor().position().orElseThrow().x() == 40.0
                    && body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12: the order survives with its place " + kept);
            meet(f);
            say(f, "carry on", "{\"message\":\"\",\"command\":\"\",\"autonomy\":\"resume\"}");
            require(order(f) == null, "12: carry on ends it");
            oneMessage(f, "12 carry on");
            require(Arrays.equals(saved, behavior(f)), "12: behavior.json stays");
            switchTo(f, false);
            f.ticks(5);
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO && Arrays.equals(saved, behavior(f)),
                    "12: switched off, the saved Hero is back");
        }
    }

    private static void anOrderWaitsForARunningJob(boolean own) throws Exception {
        try (var f = started()) {
            byte[] saved = behavior(f);
            turn(f, own, command("goto 500 64 500"));
            require(working(f), "12b: working");
            var job = f.controller.getUserTaskChain().getCurrentTask();
            guard(f, "running job is finished first", "order_waiting");
            require(f.controller.getUserTaskChain().getCurrentTask() == job && order(f) == CompanionDefaultState.HERO,
                    "12b: the job goes on");
            silent(f, 200, "12b: during the job");
            int ended = f.chats().size();
            if (!own) f.transport.script(EMPTY, false);
            arrive(f);
            require(log(f).get(0).startsWith("goto 500 64 500 DONE"), "12b: its end is logged once " + log(f));
            if (own) {
                silent(f, 400, "12b: an own job ends without a prompt");
            } else {
                followUp(f, ended, "@goto 500 64 500 finished running");
                silent(f, 400, "12b: one prompt and no autonomy message");
            }
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO && order(f) == CompanionDefaultState.HERO, "12b: then it guards");
            require(!history(f).contains("Command feedback: goto 500 64 500 done."), "12b: the end of an own job waits for the next turn");
            talk(f, "look around", command("probe info"), EMPTY);
            if (own) {
                // It goes into that turn as an earlier message; the budget of a request can leave those out.
                require(f.conversation.deferredInfoCountForSelfTest() == 0, "12b: told in the next turn");
                require(history(f).contains("Command feedback: goto 500 64 500 done."), "12b: the end of the own job is in the history");
            }
            require(order(f) == CompanionDefaultState.HERO, "12b: a scan does not end the order");
            say(f, "now go there", command("goto 900 64 900"));
            require(order(f) == null && f.pulse().hold() == AutonomyHold.NONE, "12b: a new job does, when it is installed");
            silent(f, 100, "12b: during the new job");
            moveTo(f, 900, 64, 900);
            oneMessage(f, "12b/1j after the new job");
            require(Arrays.equals(saved, behavior(f)), "12b: nothing saved");
        }
    }

    private static void anOrderWaitsForTheSecondPart() throws Exception {
        try (var f = started()) {
            say(f, "go there and back", command("goto 500 64 500; goto 5 64 5"));
            guard(f, "running job is finished first", "order_waiting");
            moveTo(f, 500, 64, 500);
            f.ticks(3);
            require(working(f) && order(f) == CompanionDefaultState.HERO, "12b: the second part runs and leaves the order");
            silent(f, 100, "12b: during the second part");
            moveTo(f, 5, 64, 5);
            f.transport.script(EMPTY, false);
            followUp(f, f.chats().size(), "finished running");
            f.ticks(3);
            require(order(f) == CompanionDefaultState.HERO && body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12b: then it guards");
            silent(f, 400, "12b: no autonomy message");
        }
    }

    private static void aStopEndsTheJobAndTheOrder() throws Exception {
        try (var f = started()) {
            say(f, "go there", command("goto 500 64 500"));
            guard(f, "running job is finished first", "order_waiting");
            talk(f, "stop that", command("stop"));
            require(!working(f) && order(f) == null && f.pulse().hold() == AutonomyHold.STOPPED, "12b: stop ends both");
            require(log(f).stream().filter(line -> line.startsWith("goto")).toList().equals(List.of("goto 500 64 500 CANCELLED")),
                    "12b: " + log(f));
            silent(f, 1_000, "12b: stopped");
        }
    }

    /**
     * A step that continues a player's request is the player's job: an order waits for it, as for any job a player
     * asked for (owner decision 2026-12-24, playtest 3, keeps this).
     */
    private static void anOrderWaitsForAContinuedRequest() throws Exception {
        try (var f = started()) {
            say(f, "go there for me", command("probe clean"));
            f.conversation.clearTtsCooldown();
            int before = f.chats().size();
            f.transport.script(command("goto 500 64 500"), false);
            f.advanceToRequest(before);
            f.settle();
            f.conversation.clearTtsCooldown();
            require(f.isAutonomy(before) && f.envelope(before).get("autonomy").getAsString()
                    .startsWith("You are still working on a request from Owner."), "12b: the request goes on");
            f.ticks(3);
            AutonomyRun step = f.pulse().openRun();
            require(working(f) && step != AutonomyRun.NONE && step.requester() != null && !step.ownChoice(),
                    "12b: its next step runs " + log(f));
            var job = f.controller.getUserTaskChain().getCurrentTask();
            guard(f, "running job is finished first", "order_waiting");
            require(f.controller.getUserTaskChain().getCurrentTask() == job && order(f) == CompanionDefaultState.HERO
                    && !step.dropped(), "12b: the step goes on");
        }
    }

    /**
     * Fix D (playtest 3 review): she follows by her own choice (bare {@code follow}, a job with a time limit); the
     * player says "follow me" and the reply is the same bare {@code follow}. That is the player's FOLLOW_OWNER order,
     * not a duplicate of her own line: her job is cut off and she goes on following past her own limit. A real repeat
     * from the same side is still a duplicate (ledger below; a player's repeated {@code follow OtherOwner} in
     * {@code AutonomyCommandsSelfTest}).
     */
    private static void aPlayersFollowAfterHerOwnFollowIsTheOrder() throws Exception {
        // tryClaim(command, ownChoice, playerRequested, work, foregroundOwned)
        var ledger = new ModelCommandReceiptLedger();
        Object work = new Object();
        var own = ledger.tryClaim("@follow", true, false, null, false);
        require(own != null && own.ownChoice() && ledger.bindRunning(own, work, true), "fixD: her own follow runs");
        require(ledger.tryClaim("@follow", true, false, work, true) == null, "fixD: her own repeat is a duplicate");
        // Fix E: a line of a turn without a player requester (an ordinary peer line) is still her duplicate.
        require(ledger.tryClaim("@follow", false, false, work, true) == null, "fixE: a peer turn's repeat is a duplicate");
        require(ledger.tryClaim("@follow", work, true) == null, "fixE: the old call stays conservative");
        var asked = ledger.tryClaim("@follow", false, true, work, true);
        require(asked != null && !asked.ownChoice(), "fixD: the player's follow is not a duplicate of hers");
        require(ledger.bindRunning(asked, work, true), "fixD: the player's line runs");
        require(ledger.tryClaim("@follow", false, true, work, true) == null, "fixD: a player's repeat is a duplicate");
        require(ledger.tryClaim("@follow", true, false, work, true) == null,
                "fixD: her own repeat of a player's job is a duplicate");
        require(ledger.tryClaim("@follow", false, false, work, true) == null, "fixE: a peer repeat of a player's job too");
        require(ledger.tryClaim("@follow", work, true) == null, "fixD: the old call keeps its meaning");
        try (var f = started()) {
            byte[] saved = behavior(f);
            turn(f, true, command("follow"));
            require(working(f), "fixD: her own follow runs " + log(f));
            silent(f, 100, "fixD: her own follow");
            talk(f, "follow me", command("follow"), EMPTY);
            require(!working(f) && order(f) == CompanionDefaultState.FOLLOW_OWNER,
                    "fixD: the player's follow is the order " + log(f));
            require(log(f).contains("follow CANCELLED") && log(f).stream().noneMatch(line -> line.contains("REFUSED")),
                    "fixD: her own follow is cut off, the player's is not refused " + log(f));
            require(count(f, "message.playerengine.autonomy.order_waiting") == 0
                    && count(f, "message.playerengine.autonomy.order_follow_owner") == 1, "fixD: the order's line " + keys(f));
            require(count(f, "message.playerengine.executor.step_stopped_unexpectedly") == 0
                    && count(f, "message.playerengine.executor.stopped_without_reason") == 0, "fixD: no red line " + keys(f));
            f.ticks(3);
            require(body(f) == ACTIVE.get(CompanionDefaultState.FOLLOW_OWNER), "fixD: she follows the owner");
            silent(f, AutonomyPulse.MAX_OWN_FOLLOW_TICKS + 100, "fixD: past her own follow limit");
            require(body(f) == ACTIVE.get(CompanionDefaultState.FOLLOW_OWNER)
                    && order(f) == CompanionDefaultState.FOLLOW_OWNER, "fixD: she still follows under the order");
            require(Arrays.equals(saved, behavior(f)), "fixD: nothing saved");
        }
    }

    /**
     * Fix E (playtest 3 delta review): while her own follow runs, another companion's ordinary line (from a player's
     * conversation, autonomyHop -1) reaches her, and her reply is the same bare {@code follow}. Nobody asked her: it
     * is still a duplicate, so no order is saved and her own follow goes on. Then a real player's follow becomes the
     * order, as in fix D.
     */
    private static void aPeerLinesFollowDuringHerOwnFollowIsADuplicate() throws Exception {
        try (var f = new AutonomyFixture()) {
            var peer = f.addPeer("Bea", true);
            // Bea only speaks the one line below; her own free time would add requests to chats().
            AutonomyService.setOwn(f.server, peer.owner().id, "peer-bea", false);
            meet(f);
            byte[] saved = behavior(f);
            turn(f, true, command("follow"));
            require(working(f), "fixE: her own follow runs " + log(f));
            AutonomyRun ownRun = f.pulse().openRun();
            var job = f.controller.getUserTaskChain().getCurrentTask();
            var step = f.controller.getActiveTrackedStep().orElseThrow();
            require(ownRun != AutonomyRun.NONE && ownRun.ownChoice(), "fixE: her own run is open");
            f.transport.script(command("follow"), false);
            int before = f.transport.chatRequests();
            com.player2.playerengine.player2api.manager.ConversationManager.onAICharacterMessage(
                    new Event.CharacterMessage("Ada, stay close to your friend.", null, peer.conversation(), "OtherOwner"),
                    peer.controller().getPlayer().getUUID());
            f.conversation.clearTtsCooldown();
            for (int i = 0; i < 20 && f.transport.chatRequests() == before; i++) f.ticks(1);
            await(() -> f.transport.chatRequests() == before + 1, "fixE: the peer's ordinary line is answered");
            f.settle();
            // Her ordinary turn that answers the peer, not a free-time message.
            var mine = f.transport.requests.stream().filter(r -> OfflineChatService.CHAT.equals(r.endpoint())).toList();
            var messages = mine.get(mine.size() - 1).body().getAsJsonArray("messages");
            String tail = messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
            require(!tail.contains("\"autonomy\":") && !tail.contains("This is your free time"),
                    "fixE: an ordinary turn: " + tail.substring(0, Math.min(400, tail.length())));
            require(log(f).get(0).equals("follow REFUSED [the same command is already running]"),
                    "fixE: the peer turn's follow is refused as a duplicate " + log(f));
            require(order(f) == null && f.pulse().hold() != AutonomyHold.ORDER, "fixE: no order " + order(f));
            require(working(f) && f.controller.getUserTaskChain().getCurrentTask() == job
                    && f.controller.getActiveTrackedStep().orElse(null) == step && f.pulse().openRun() == ownRun,
                    "fixE: her own follow and its tracked step still run");
            require(Arrays.equals(saved, behavior(f)), "fixE: nothing saved");
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            f.settle();
            // A real player's follow is the order (fix D).
            talk(f, "follow me", command("follow"), EMPTY);
            require(!working(f) && order(f) == CompanionDefaultState.FOLLOW_OWNER,
                    "fixE: the player's follow is the order " + log(f));
            require(log(f).contains("follow CANCELLED"), "fixE: her own follow is cut off " + log(f));
            f.ticks(3);
            require(body(f) == ACTIVE.get(CompanionDefaultState.FOLLOW_OWNER), "fixE: she follows the owner");
        }
    }

    private static void anOrderCancelsAnOwnJob(String job, String order) throws Exception {
        try (var f = started()) {
            byte[] saved = behavior(f);
            f.body.inventory.setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.FISHING_ROD));
            turn(f, true, command(job));
            require(working(f), "12b: " + job + " runs " + log(f));
            if (!job.equals("fish")) silent(f, 100, "12b: " + job); // without a rod it soon gives up
            CompanionDefaultState wanted = order.equals("hero") ? CompanionDefaultState.HERO : CompanionDefaultState.IDLE;
            talk(f, "do this now", command(order), EMPTY);
            require(!working(f) && order(f) == wanted, "12b: the order does not wait");
            require(log(f).stream().filter(line -> line.startsWith(job)).toList().equals(List.of(job + " CANCELLED")), "12b: " + log(f));
            require(count(f, "message.playerengine.autonomy.order_waiting") == 0, "12b: nothing to wait for " + keys(f));
            // Playtest 1 (owner decision 2026-12-24): the order's cancel is a cancel, no red "stopped unexpectedly" line.
            require(count(f, "message.playerengine.executor.step_stopped_unexpectedly") == 0
                    && count(f, "message.playerengine.executor.stopped_without_reason") == 0,
                    "12b: the order's cancel is no unexpected stop: " + keys(f));
            if (job.equals("follow")) {
                var step = ((com.player2.playerengine.executor.TaskStepExecutorAdapter) f.controller.getStepExecutorAdapter())
                        .getLastCompletedExecution().orElseThrow();
                require(step.getLastLogEntry().contains(
                        com.player2.playerengine.executor.StopReason.CANCELLED_OPERATOR.name()),
                        "12b: the step tracker records a cancel: " + step.getLastLogEntry());
            }
            f.ticks(3);
            require(body(f) == ACTIVE.get(wanted), "12b: the body does it");
            silent(f, 1_000, "12b: no message");
            require(Arrays.equals(saved, behavior(f)), "12b: nothing saved");
        }
    }

    // ---- 12c to 12e: plans ----

    private static void aLatePlanEndsTheHold(String kind, boolean stop) throws Exception {
        try (var f = started()) {
            hold(f, stop);
            byte[] saved = behavior(f);
            var plan = plan(f, false, plan(kind));
            silent(f, 100, "12c: planning");
            requireHeld(f, stop);
            release(f, plan);
            int ticks = 0;
            while (!working(f) && f.pulse().openRun() != AutonomyRun.NONE && ticks++ < 400) {
                requireHeld(f, stop);
                f.ticks(1);
                Thread.sleep(2); // a ticket is saved by another thread
            }
            require(f.pulse().hold() == AutonomyHold.NONE && order(f) == null, "12c: the first job ends the hold " + log(f));
            require(Arrays.equals(saved, behavior(f)), "12c: nothing saved");
            int before = f.chats().size();
            for (int i = 0; i < 100 && working(f); i++) f.ticks(1);
            require(f.chats().size() == before, "12c: no message during the job");
            if (working(f)) f.controller.getUserTaskChain().cancel(f.controller);
            for (int i = 0; i < 100 && f.pulse().openRun() != AutonomyRun.NONE; i++) {
                f.ticks(1);
                Thread.sleep(2);
            }
            require(f.pulse().openRun() == AutonomyRun.NONE, "12c: the command ended " + log(f));
            tellsWithin(f, "12c " + kind);
            require(f.pulse().hold() == AutonomyHold.NONE && Arrays.equals(saved, behavior(f)), "12c: the hold ended for good");
        }
    }

    private static void aFailedPlanLeavesTheHold(boolean stop) throws Exception {
        try (var f = started()) {
            hold(f, stop);
            var plan = plan(f, false, "I would rather not say.");
            int before = f.chats().size();
            for (int i = 0; i < 3; i++) f.transport.script(EMPTY, false);
            release(f, plan);
            f.settle();
            require(log(f).get(0).startsWith("agentic do it FAILED"), "12d: " + log(f));
            followUp(f, before, "FAILED");
            silent(f, 1_000, "12d: one error prompt");
            requireHeld(f, stop);
            require(!working(f), "12d: no job");
        }
    }

    private static void aPlanOfAnOlderRequestLeavesTheOrder(boolean own) throws Exception {
        try (var f = started()) {
            var plan = plan(f, own, plan("resolve_storage_chest"));
            guard(f, "order HERO is active", "order_hero");
            f.ticks(3);
            require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12e: it guards while the plan is made");
            release(f, plan);
            f.ticks(1);
            if (own) {
                // Owner decision 2026-12-24 (playtest 3): the order cuts off her own plan too; it starts no job.
                require(!working(f) && order(f) == CompanionDefaultState.HERO, "12e: her own plan starts nothing");
                f.ticks(3);
                var agentic = log(f).stream().filter(line -> line.startsWith("agentic")).toList();
                require(agentic.size() == 1 && agentic.get(0).startsWith("agentic do it CANCELLED")
                        && f.pulse().openRun() == AutonomyRun.NONE,
                        "12e: cancelled once " + log(f));
            } else {
                require(working(f) && order(f) == CompanionDefaultState.HERO, "12e: the job runs and the order stays");
                silent(f, 100, "12e: during the job");
                f.controller.getUserTaskChain().cancel(f.controller);
                f.ticks(3);
                require(log(f).stream().filter(line -> line.startsWith("agentic")).count() == 1 && f.pulse().openRun() == AutonomyRun.NONE,
                        "12e: ended once " + log(f));
            }
            require(order(f) == CompanionDefaultState.HERO && body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12e: then it guards");
            int before = f.chats().size();
            for (int i = 0; i < 3; i++) f.transport.script(EMPTY, false);
            for (int i = 0; i < 400; i++) {
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                if (f.conversation.isProcessingForSelfTest()) f.settle();
            }
            require(f.chats().size() <= before + (own ? 0 : 1), "12e: at most today's prompt, got " + (f.chats().size() - before));
            for (int i = before; i < f.chats().size(); i++) require(!f.isAutonomy(i), "12e: no autonomy message");
        }
    }

    // ---- 12f and 12g: later steps ----

    private static void aLaterStepEndsTheHold(boolean stop, String first) throws Exception {
        try (var f = started()) {
            hold(f, stop);
            int before = f.chats().size();
            f.transport.script(command(first), false);
            f.transport.script(command("goto 500 64 500"), false);
            heard(f, "look for dirt and get it");
            requireHeld(f, stop);
            f.conversation.clearTtsCooldown();
            for (int i = 0; i < 20 && !working(f); i++) {
                if (f.chats().size() == before + 1) requireHeld(f, stop);
                f.ticks(1);
                f.settle();
            }
            require(f.chats().size() == before + 2 && !f.isAutonomy(before + 1), "12f: the second step follows from the first");
            require(working(f) && f.pulse().hold() == AutonomyHold.NONE && order(f) == null, "12f: it ends the hold " + f.pulse().hold());
            f.conversation.clearTtsCooldown();
            silent(f, 100, "12f: during the job");
            arrive(f);
            tellsWithin(f, "12f");
        }
    }

    private static void aNewerScanDoesNotLendItsNumber() throws Exception {
        try (var f = started()) {
            var plan = plan(f, false, plan("resolve_storage_chest"));
            guard(f, "order HERO is active", "order_hero");
            talk(f, "look around", command("probe info"), EMPTY);
            release(f, plan);
            f.ticks(1);
            require(working(f) && order(f) == CompanionDefaultState.HERO, "12g: the older plan runs and leaves the order");
            f.controller.getUserTaskChain().cancel(f.controller);
            f.ticks(3);
            require(order(f) == CompanionDefaultState.HERO, "12g: the order stays");
        }
    }

    /**
     * Owner decision 2026-12-24 (round 5, playtest 4): the model used stop as the first step of the player's request,
     * in the same line as the job. The job ends STOPPED, so its end brings the next decision.
     */
    private static void aJobOfTheSameLineEndsTheStop() throws Exception {
        try (var f = started()) {
            say(f, "stop and come here", command("stop; goto 500 64 500"));
            require(working(f) && !f.pulse().stopHeld(), "12g: the job of the line runs and ends the stop " + log(f));
            silent(f, 100, "12g: during the job");
            arrive(f);
            tellsWithin(f, "12g: after the job");
        }
    }

    /** The same with the job in a later reply of the request ("stop; scan", then "mine" in playtest 4). */
    private static void aJobOfALaterReplyEndsTheStop() throws Exception {
        try (var f = started()) {
            int before = f.chats().size();
            say(f, "go there for me", command("stop; probe info"), command("goto 500 64 500"));
            for (int i = 0; i < 20 && !working(f); i++) {
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                f.settle();
            }
            require(f.chats().size() == before + 2 && !f.isAutonomy(before + 1) && working(f),
                    "12g: the job is a later step of the request " + log(f));
            require(!f.pulse().stopHeld(), "12g: the job of the same request ends the stop");
            silent(f, 100, "12g: during the job");
            arrive(f);
            tellsWithin(f, "12g: after the later job");
        }
    }

    /** The player asked to stop and the reply only stops (with a line to say so): STOPPED stays as before. */
    private static void aStopWithoutAJobHolds() throws Exception {
        try (var f = started()) {
            say(f, "stop", "{\"reason\":\"stop\",\"command\":\"stop\",\"message\":\"Okay, stopping.\"}");
            f.transport.script(EMPTY, false);
            for (int i = 0; i < 400; i++) {
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                if (f.conversation.isProcessingForSelfTest()) f.settle();
            }
            require(!working(f) && f.pulse().stopHeld(), "12g: it waits for the player");
            require(!f.isAutonomy(f.chats().size() - 1), "12g: no autonomy message");
        }
    }

    private static void aJobOfTheSameRequestLeavesTheOrder() throws Exception {
        try (var f = started()) {
            int before = f.chats().size();
            say(f, "guard here and get me dirt", command("hero"), command("goto 500 64 500"));
            for (int i = 0; i < 20 && !working(f); i++) {
                f.conversation.clearTtsCooldown();
                f.ticks(1);
                f.settle();
            }
            require(f.chats().size() == before + 2 && working(f), "12g: the job is a further step");
            require(order(f) == CompanionDefaultState.HERO, "12g: the order of the same request stays");
            f.transport.script(EMPTY, false);
            arrive(f);
            followUp(f, before + 2, "@goto 500 64 500 finished running");
            f.ticks(3);
            require(order(f) == CompanionDefaultState.HERO && body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "12g: then it guards");
            silent(f, 400, "12g: no autonomy message");
        }
    }

    private static void aGestureLeavesTheOrder() throws Exception {
        try (var f = started()) {
            say(f, "go there", command("goto 500 64 500"));
            guard(f, "running job is finished first", "order_waiting");
            talk(f, "wave", command("bodylang greeting"));
            for (int i = 0; i < 200; i++) f.ticks(1);
            require(working(f) && order(f) == CompanionDefaultState.HERO, "12g: neither the gesture nor the return to the job ends the order");
            moveTo(f, 500, 64, 500);
            f.transport.script(EMPTY, false);
            followUp(f, f.chats().size(), "finished running");
            require(order(f) == CompanionDefaultState.HERO, "12g: the order stays");
            silent(f, 400, "12g: no autonomy message");
        }
    }

    private static void aGestureIsNoJobToWaitFor() throws Exception {
        try (var f = started()) {
            say(f, "wave", command("bodylang greeting"));
            require(working(f), "12g: waving");
            guard(f, "order HERO is active", "order_hero");
        }
    }

    private static void aRefusedJobLeavesTheOrder() throws Exception {
        try (var f = started()) {
            hold(f, false);
            var plan = plan(f, false, plan("resolve_storage_chest"));
            CompanionWorkGate.install(new CompanionWorkGate.Hooks() {
                @Override public boolean allowsOrdinaryWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsOrdinaryWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
                @Override public boolean allowsInFlightWork(AgentConversationData ignored) { return false; }
                @Override public boolean allowsInFlightWork(com.player2.playerengine.PlayerEngineController ignored) { return false; }
            });
            release(f, plan);
            f.ticks(3);
            require(!working(f), "12g: the closed gate refuses the job");
            CompanionWorkGate.install(null);
            f.ticks(3);
            require(order(f) == CompanionDefaultState.HERO && f.pulse().hold() == AutonomyHold.ORDER, "12g: a refused job leaves the order");
        } finally {
            CompanionWorkGate.install(null);
        }
    }

    private static void theSameOrderAgainIsNewer() throws Exception {
        try (var f = started()) {
            hold(f, false);
            var plan = plan(f, false, plan("resolve_storage_chest"));
            guard(f, "order HERO is active", "order_hero");
            release(f, plan);
            f.ticks(1);
            require(working(f) && order(f) == CompanionDefaultState.HERO, "12g: the plan between the two orders is older than the second");
        }
    }

    // ---- 37: the texts that the model reads ----

    private static void theTextsAreTrue(boolean stop, boolean planned) throws Exception {
        String[] rows = new String[2];
        for (boolean on : new boolean[]{false, true}) {
            try (var f = started()) {
                if (!on) switchTo(f, false);
                int guardTurn = f.chats().size();
                if (stop) talk(f, "stop", command("stop"));
                else talk(f, "guard this place", command("hero"), EMPTY);
                rows[on ? 1 : 0] = commandTexts(f.chats().get(guardTurn));
                f.ticks(3);
                byte[] saved = behavior(f);
                String status = com.player2.playerengine.player2api.status.AgentStatus.fromMod(f.controller).toString();
                if (on) {
                    require(status.contains(stop ? "on, stopped by the player" : "on, waiting because the player ordered: guard"),
                            "37: agentStatus names it");
                    require(saved.length == 0 || !new String(saved, java.nio.charset.StandardCharsets.UTF_8).contains("HERO"), "37: Idle stays saved");
                } else if (!stop) {
                    require(new String(saved, java.nio.charset.StandardCharsets.UTF_8).contains("HERO"), "37: off, Hero is saved");
                }
                if (planned) {
                    var plan = plan(f, false, plan("resolve_storage_chest"));
                    release(f, plan);
                    f.ticks(1);
                    require(working(f), "37: the planned job runs");
                    if (on) require(f.pulse().hold() == AutonomyHold.NONE, "37: it ends the hold");
                    // A cancelled plan ends like every cancelled job: no prompt.
                    f.controller.getUserTaskChain().cancel(f.controller);
                } else {
                    say(f, "mine 3 dirt", command("mine dirt 3"));
                    require(working(f), "37: mining");
                    if (on) require(f.pulse().hold() == AutonomyHold.NONE, "37: it ends the hold");
                    int asked = f.chats().size();
                    if (!on) f.transport.script(EMPTY, false);
                    // No block is in reach, so the job ends by itself.
                    for (int i = 0; i < 2_000 && working(f); i++) f.ticks(1);
                    require(!working(f), "37: the mining job ends");
                    if (!on) followUp(f, asked, "@mine dirt 3 FAILED");
                }
                if (on) {
                    oneMessage(f, "37");
                    require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_IDLE, "37: on, it does not go back to guarding");
                } else {
                    f.ticks(5);
                    silent(f, 400, "37: off, nothing by itself");
                    if (!stop) require(body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "37: off, Hero is back after the job");
                }
                require(Arrays.equals(saved, behavior(f)), "37: the job saves nothing");
            }
        }
        require(rows[0].equals(rows[1]) && rows[0].contains("Guard the local area without stopping a job a player asked for"),
                "37: one text for both modes, the new one: " + rows[0]);
    }

    /** Everything a request says about commands. */
    private static String commandTexts(OfflineChatService.CapturedRequest request) {
        StringBuilder texts = new StringBuilder();
        for (var message : request.body().getAsJsonArray("messages")) {
            for (String line : message.getAsJsonObject().get("content").getAsString().split("\\n|\n")) {
                if (line.contains("hero") || line.contains("set_default_state")) texts.append(line).append('\n');
            }
        }
        return texts.toString();
    }

    // ---- Storage failures ----

    private static void anOrderThatIsNotSavedIsTold() throws Exception {
        try (var f = started()) {
            Path file = file(f, "autonomy.json");
            require(file.toFile().setWritable(false), "a read-only file can be read and not replaced");
            talk(f, "guard here", command("hero"), EMPTY);
            require(order(f) == CompanionDefaultState.HERO && f.pulse().hold() == AutonomyHold.ORDER, "not saved: the order holds");
            require(orderLines(f).equals(List.of("message.playerengine.autonomy.order_hero",
                    "message.playerengine.autonomy.order_not_saved")), "not saved: the player is told " + keys(f));
            require(asked(f, f.chats().size() - 1, "it could not be saved, so it ends when the owner leaves or the server stops"),
                    "not saved: the model is told " + f.tail(f.chats().size() - 1));
            require(file.toFile().setWritable(true), "writable again");
            say(f, "go there", command("goto 500 64 500"));
            require(order(f) == null, "not saved: a new job still ends it");
        }
    }

    private static void aFailedRemovalIsRepairedAtTheJobsEnd() throws Exception {
        try (var f = started()) {
            hold(f, false);
            Path file = file(f, "autonomy.json");
            require(Files.readString(file).contains("HERO"), "not removed: the order is saved");
            require(file.toFile().setWritable(false), "a read-only file can be read and not replaced");
            say(f, "go there", command("goto 500 64 500"));
            require(order(f) == null && f.pulse().hold() == AutonomyHold.NONE, "not removed: it is over all the same");
            require(Files.readString(file).contains("HERO"), "not removed: the file still has it");
            require(file.toFile().setWritable(true), "writable again");
            arrive(f);
            require(!Files.readString(file).contains("HERO"), "not removed: the job's end writes it again");
        }
    }

    // ---- Shared steps ----

    private static AutonomyFixture started() throws Exception {
        var f = new AutonomyFixture();
        try {
            meet(f);
            Probe.register(f);
            return f;
        } catch (Exception | AssertionError failure) {
            f.close();
            throw failure;
        }
    }

    private static boolean working(AutonomyFixture f) {
        return f.controller.getUserTaskChain().hasActiveForegroundTask();
    }

    /** A player's turn with the prompts it leads to; every reply must be used. */
    private static void talk(AutonomyFixture f, String text, String... replies) throws Exception {
        int before = f.chats().size();
        say(f, text, replies);
        for (int i = 0; i < 10 && f.chats().size() < before + replies.length; i++) {
            f.conversation.clearTtsCooldown();
            f.ticks(1);
            f.settle();
        }
        f.conversation.clearTtsCooldown();
        require(f.chats().size() == before + replies.length, "turns after \"" + text + "\": " + (f.chats().size() - before));
    }

    private static void guard(AutonomyFixture f, String note, String line) throws Exception {
        talk(f, "guard here", command("hero"), EMPTY);
        require(order(f) == CompanionDefaultState.HERO && f.pulse().hold() == AutonomyHold.ORDER, "the order holds");
        require(asked(f, f.chats().size() - 1, note), "the model is told: " + f.tail(f.chats().size() - 1));
        require(orderLines(f).get(orderLines(f).size() - 1).equals("message.playerengine.autonomy." + line), "the player is told: " + keys(f));
    }

    private static void hold(AutonomyFixture f, boolean stop) throws Exception {
        if (stop) ownerStop(f);
        else guard(f, "order HERO is active", "order_hero");
        f.ticks(3);
        requireHeld(f, stop);
    }

    private static void requireHeld(AutonomyFixture f, boolean stop) {
        require(f.pulse().hold() == (stop ? AutonomyHold.STOPPED : AutonomyHold.ORDER), "held: " + f.pulse().hold());
        require(stop || body(f) == CompanionDefaultExecutionStatus.ACTIVE_HERO, "the body guards");
    }

    private static void arrive(AutonomyFixture f) throws Exception {
        moveTo(f, 500, 64, 500);
        f.ticks(3);
        require(!working(f), "the job ends " + log(f));
    }

    private static List<String> orderLines(AutonomyFixture f) {
        return keys(f).stream().filter(key -> key.startsWith("message.playerengine.autonomy.order_")).toList();
    }

    private static String history(AutonomyFixture f) throws Exception {
        var field = AIPersistantData.class.getDeclaredField("conversationHistory");
        field.setAccessible(true);
        return ((ConversationHistory) field.get(f.controller.getAIPersistantData())).getListJSON().toString();
    }
}
