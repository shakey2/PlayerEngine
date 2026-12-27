package com.player2.playerengine.autonomy;

import com.player2.playerengine.autonomy.AutonomyPulse.Entry;
import com.player2.playerengine.autonomy.AutonomyPulse.Outcome;
import com.player2.playerengine.autonomy.AutonomyPulse.TurnKind;
import com.player2.playerengine.autonomy.CommandNote.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The pulse without a game: each transition row of {@code masterplan/autonomous-mode-plan.md} that needs no body, the
 * waits (test 7), the safety net, the call limit (test 9) and the cost table (test 10). The clock is a number.
 */
public final class AutonomyPulseSelfTest {
   private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-00000000000b");
   private static final Object BODY = new Object();
   private static final String OVERWORLD = "minecraft:overworld";
   private static final int HOUR = 72_000;
   private static final int CALL = 60;

   private AutonomyPulseSelfTest() {
   }

   public static void main(String[] args) throws Exception {
      switchedOn();
      switchedOffDuringCallAndBeforeStart();
      switchedOffWhileCommandRuns();
      taskStopsTheCount();
      dueMessage();
      playerBeforeMessage();
      playerDuringCall();
      replyWithCommand();
      replyWithoutCommand();
      callFailed();
      refusedCommand();
      startRunsOnce();
      acceptedThenDropped();
      commandEnds();
      endOfOlderRun();
      safetyNet();
      ownEndlessJob();
      jobOfAnotherRun();
      jobWithoutRun();
      shortCommandBeside();
      orderWhileJobRuns();
      runningJobEndsUnderOrder();
      newerJobEndsHold();
      otherJobsKeepHold();
      stopStepOfARequest();
      roundFiveReviewFixes();
      keptPlacesAndRetiredMessages();
      commandWithoutJobKeepsHold();
      planAfterStop();
      playerSaysStop();
      orderHolds();
      setupHold();
      holdEnds();
      pausedGame();
      bodyGone();
      newBody();
      orderFromFile();
      entries();
      longerWaits();
      continuedRequest();
      finishPromptAroundSwitch();
      paidCallsInsideCommands();
      callLimitWithTasksAndLookups();
      costTable();
      runScope();
      actionLogText();
      messageText();
      ownAims();
      ownerAndTimeText();
      freeTimeGiven();
      reportsAndHeard();
      System.out.println("AutonomyPulseSelfTest: all checks passed");
   }

   // ---- Transition table ----

   private static void switchedOn() {
      Rig rig = new Rig();
      rig.on = false;
      rig.ticks(500);
      check(!rig.pulse.armed(), "off: not armed");
      rig.on = true;
      rig.expectDueAfter(40, "switched on");
      Rig held = new Rig();
      held.on = false;
      held.ticks(5);
      held.on = true;
      held.external = AutonomyHold.SETUP;
      held.expectNothing(500, "switched on during a hold");
   }

   private static void switchedOffDuringCallAndBeforeStart() {
      Rig call = Rig.inFlight();
      call.on = false;
      call.ticks(1);
      call.pulse.turnEnded(Outcome.NOTHING_STARTED);
      AutonomyRun late = call.accept("mine dirt 3");
      check(late.dropped() && !call.pulse.start(late), "a late reply starts nothing");
      call.expectNothing(500, "off");
      call.on = true;
      call.expectDueAfter(40, "on again");
      equal(0, call.beginN(), "n is as it was, the cancelled call does not count");

      // The switch itself, before the next tick.
      Rig accepted = Rig.inFlight();
      AutonomyRun run = accepted.accept("mine dirt 3");
      accepted.pulse.switchedOff();
      check(!accepted.pulse.start(run), "switch-off before the start");
      equal("mine dirt 3: cancelled before it started, 0 s ago", accepted.line(0), "log of the dropped run");
   }

   private static void switchedOffWhileCommandRuns() {
      Rig rig = Rig.inFlight();
      AutonomyRun run = rig.run("mine dirt 3");
      rig.on = false;
      rig.ticks(100);
      check(!run.dropped() && rig.pulse.openRun() == run, "a running command goes on");
      rig.end(run, Result.DONE, null);
      check(rig.pulse.openRun() == AutonomyRun.NONE, "closed once");
      rig.expectNothing(200, "off after the end");
      check(!rig.pulse.finishPromptDue(), "an own command gets no prompt");
   }

   private static void taskStopsTheCount() {
      Rig rig = new Rig();
      rig.ticks(20);
      rig.unquiet = true;
      rig.expectNothing(100, "safety action, gesture or closed gate");
      rig.unquiet = false;
      rig.expectDueAfter(20, "the rest of the wait");

      Rig job = new Rig();
      job.ticks(20);
      AutonomyRun run = job.playerRun("mine dirt 3");
      job.pulse.jobInstalled(run);
      job.foreground = true;
      job.expectNothing(500, "a job with a run");
      check(job.pulse.openRun() == run, "the installed job's run is open");
   }

   private static void dueMessage() {
      Rig rig = new Rig();
      rig.expectDueAfter(40, "new pulse");
      rig.ticks(100);
      check(rig.pulse.due(rig.now), "a turn that cannot start leaves the message due");
      rig.unquiet = true;
      rig.ticks(1);
      check(!rig.pulse.due(rig.now), "not on a tick that is not quiet");
      rig.unquiet = false;
      rig.ticks(1);
      rig.pulse.begin(rig.now);
      equal(new AutonomyPulse.MessageStats(0, 40, 1), rig.pulse.lastMessage(), "one counted call");
      check(!rig.pulse.due(rig.now), "one ticket per message");
      boolean refused = false;
      try {
         rig.pulse.begin(rig.now);
      } catch (IllegalStateException expected) {
         refused = true;
      }
      check(refused, "begin without a due message");
      rig.turn = true;
      rig.expectNothing(500, "while the reply is held");
   }

   private static void playerBeforeMessage() {
      Rig rig = Rig.withN(3);
      rig.waitUntilDue();
      rig.pulse.playerSpoke();
      check(!rig.pulse.due(rig.now), "the player's turn is first");
      rig.turn = true;
      rig.ticks(60);
      rig.turn = false;
      rig.pulse.enter(Entry.PLAYER_TURN_ENDED);
      rig.expectDueAfter(40, "after the player's turn");
      equal(0, rig.beginN(), "n");
   }

   private static void playerDuringCall() {
      Rig rig = Rig.withN(3);
      rig.waitUntilDue();
      rig.begin();
      rig.ticks(10);
      rig.pulse.playerSpoke();
      rig.pulse.turnEnded(Outcome.NOTHING_STARTED);
      rig.ticks(60);
      rig.turn = false;
      rig.pulse.enter(Entry.PLAYER_TURN_ENDED);
      rig.expectDueAfter(40, "after the player's turn");
      equal(0, rig.beginN(), "the cancelled call has no outcome");
   }

   private static void replyWithCommand() {
      Rig rig = Rig.withN(2);
      rig.waitUntilDue();
      rig.begin();
      AutonomyRun run = rig.accept("scan");
      check(rig.pulse.openRun() == run, "open before the command runs");
      check(rig.pulse.start(run), "start");
      rig.end(run, Result.DONE, null);
      rig.expectDueAfter(40, "a command that ends in the same tick");
      equal(0, rig.beginN(), "n");
   }

   private static void replyWithoutCommand() {
      Rig rig = Rig.inFlight();
      rig.reply(Outcome.NOTHING_STARTED);
      rig.pulse.turnEnded(Outcome.NOTHING_STARTED);
      rig.expectDueAfter(600, "n rises by exactly 1");
      equal(1, rig.beginN(), "n");
   }

   private static void callFailed() {
      Rig failed = Rig.inFlight();
      failed.reply(Outcome.CALL_FAILED);
      failed.expectDueAfter(600, "call failed");
      Rig blocked = Rig.inFlight();
      blocked.reply(Outcome.BLOCKED);
      blocked.expectDueAfter(6_000, "blocked");
      // Not in the plan's table: the outcome of a call never arrives.
      Rig lost = Rig.inFlight();
      lost.turn = false;
      lost.expectDueAfter(1_200 + 600, "a lost outcome does not stop the pulse");
   }

   private static void refusedCommand() {
      Rig rig = Rig.inFlight();
      AutonomyRun run = rig.accept("hero");
      rig.pulse.refused(run, "only a player can ask for this");
      equal("hero: refused: only a player can ask for this, 0 s ago", rig.line(0), "log");
      rig.expectDueAfter(600, "refused before the start");

      Rig unknown = Rig.inFlight();
      AutonomyRun started = unknown.run("dance_wildly");
      unknown.pulse.refused(started, "unknown command");
      unknown.expectDueAfter(600, "an unknown command shows right after the start");

      Rig player = Rig.withN(3);
      AutonomyRun asked = player.pulse.accept("dance_wildly", PLAYER, "B", "B", player.request(), TurnKind.PLAYER);
      player.pulse.refused(asked, "unknown command");
      player.expectDueAfter(40, "a player's turn that started nothing");

      Rig peer = new Rig();
      peer.ticks(10);
      AutonomyRun caused = peer.pulse.accept("hero", null, null, "A", 0, TurnKind.AUTONOMY);
      peer.pulse.refused(caused, "only a player can ask for this");
      peer.expectDueAfter(30, "another companion's turn that started nothing: the rest goes on");
   }

   private static void startRunsOnce() {
      Rig rig = Rig.inFlight();
      AutonomyRun run = rig.accept("mine dirt 3");
      check(rig.pulse.start(run), "start");
      check(!rig.pulse.start(run), "it runs once");
      check(rig.pulse.start(AutonomyRun.NONE), "NONE allows everything");
   }

   private static void acceptedThenDropped() {
      List<Consumer<Rig>> events = List.of(
            rig -> rig.pulse.stopped(AutonomyRun.NONE),
            rig -> rig.pulse.switchedOff(),
            rig -> rig.pulse.ordered(rig.playerRun("hero")),
            rig -> rig.pulse.detach(BODY),
            rig -> rig.pulse.attach(new Object(), OVERWORLD));
      for (int i = 0; i < events.size(); i++) {
         Rig own = Rig.inFlight();
         AutonomyRun run = own.accept("mine dirt 3");
         events.get(i).accept(own);
         check(run.dropped() && !own.pulse.start(run), "own command dropped, event " + i);
         own.end(run, Result.CANCELLED, "x");
         check(own.entriesOf(run).equals(List.of("mine dirt 3: cancelled before it started, 0 s ago")),
               "logged once, event " + i);

         Rig asked = new Rig();
         asked.ticks(5);
         AutonomyRun player = asked.pulse.accept("mine dirt 3", PLAYER, "B", "B", asked.request(), TurnKind.PLAYER);
         events.get(i).accept(asked);
         equal(i != 0, asked.pulse.start(player), "a player's command: only a stop, event " + i);
      }
      Rig kept = Rig.inFlight();
      AutonomyRun run = kept.accept("mine dirt 3");
      kept.pulse.playerSpoke();
      kept.external = AutonomyHold.SETUP;
      kept.ticks(1);
      check(kept.pulse.start(run), "a player's message and the setup hold drop nothing");
   }

   private static void commandEnds() {
      for (Result result : List.of(Result.DONE, Result.FAILED, Result.CANCELLED)) {
         Rig rig = Rig.withN(3);
         rig.waitUntilDue();
         rig.begin();
         AutonomyRun run = rig.run("mine dirt 3");
         rig.foreground = true;
         rig.ticks(200);
         rig.foreground = false;
         rig.end(run, result, null);
         rig.expectDueAfter(40, "command ended: " + result);
         equal(0, rig.beginN(), "n after " + result);
         equal(1, rig.entriesOf(run).size(), "one entry");
      }
   }

   private static void endOfOlderRun() {
      Rig rig = Rig.inFlight();
      AutonomyRun first = rig.run("mine dirt 3");
      rig.ticks(1_199);
      check(rig.pulse.openRun() == first, "still open");
      rig.ticks(1);
      rig.waitUntilDue();
      rig.begin();
      AutonomyRun second = rig.run("mine stone 3");
      rig.end(first, Result.DONE, null);
      check(rig.pulse.openRun() == second, "the newer command stays open");
      equal(List.of("mine dirt 3: done, 0 s ago"), rig.entriesOf(first), "the entry is corrected");
      rig.foreground = true;
      rig.expectNothing(500, "no message by the older end");
   }

   private static void safetyNet() {
      Rig rig = Rig.withN(2);
      rig.waitUntilDue();
      rig.begin();
      AutonomyRun run = rig.run("mine dirt 3");
      rig.ticks(1_199);
      rig.foreground = true;
      rig.ticks(1);
      rig.foreground = false;
      rig.ticks(1_199);
      check(rig.pulse.openRun() == run, "a tick that is not idle sets the count back");
      rig.ticks(1);
      check(rig.pulse.openRun() == AutonomyRun.NONE, "closed at 1,200");
      check(rig.pulse.takeUnreported() == run && rig.pulse.takeUnreported() == AutonomyRun.NONE, "told once");
      equal("mine dirt 3: ended without a report, 0 s ago", rig.line(0), "log");
      rig.expectDueAfter(40, "after the safety net");
      equal(0, rig.beginN(), "n");

      Rig planning = Rig.inFlight();
      AutonomyRun plan = planning.run("agentic build a farm");
      planning.ticks(100);
      plan.planningStarted();
      planning.ticks(5_000);
      check(planning.pulse.openRun() == plan, "planning keeps the count still");
      plan.planningEnded();
      planning.ticks(1_099);
      check(planning.pulse.openRun() == plan, "the count goes on where it was");
      planning.ticks(1);
      check(planning.pulse.openRun() == AutonomyRun.NONE, "closed");

      Rig endless = Rig.inFlight();
      AutonomyRun stuck = endless.run("agentic build a farm");
      stuck.planningStarted();
      endless.ticks(5_999 + 1_200);
      check(endless.pulse.openRun() == stuck, "planning may take 6,000 ticks");
      endless.ticks(1);
      check(endless.pulse.openRun() == AutonomyRun.NONE, "then the count goes on");
   }

   private static void ownEndlessJob() {
      // Owner decision 2026-12-24 (playtest 1): an own follow ends after 2 minutes; fish keeps its 5 minutes.
      equal(2_400, AutonomyPulse.MAX_OWN_FOLLOW_TICKS, "an own follow: 2,400 ticks");
      equal(6_000, AutonomyPulse.MAX_OWN_ENDLESS_TICKS, "an own fish: 6,000 ticks");
      for (String line : List.of("follow", "follow Alex", "fish", "goto 5 64 5; follow", "fish; follow")) {
         int limit = line.startsWith("fish") ? 6_000 : 2_400;
         Rig rig = Rig.inFlight();
         AutonomyRun run = rig.run(line);
         rig.pulse.jobInstalled(run);
         rig.foreground = true;
         rig.ticks(limit - 1);
         check(rig.pulse.takeJobToCancel() == AutonomyRun.NONE, line + ": not before " + limit + " ticks");
         rig.ticks(1);
         check(rig.pulse.takeJobToCancel() == run && rig.pulse.takeJobToCancel() == AutonomyRun.NONE,
               line + ": cancel once");
         rig.foreground = false;
         rig.end(run, Result.CANCELLED, null);
         rig.expectDueAfter(40, "after an own endless job");
         equal(0, rig.beginN(), "n");
      }
      Rig player = new Rig();
      AutonomyRun asked = player.playerRun("fish");
      player.pulse.jobInstalled(asked);
      player.foreground = true;
      player.expectNothing(20_000, "a player's endless job");
      check(player.pulse.takeJobToCancel() == AutonomyRun.NONE, "never cancelled by the pulse");
      Rig mining = Rig.inFlight();
      mining.run("mine diamond 64");
      mining.foreground = true;
      mining.expectNothing(20_000, "a job that ends by itself");
      check(mining.pulse.takeJobToCancel() == AutonomyRun.NONE, "a long job is not endless");
   }

   private static void jobOfAnotherRun() {
      Rig rig = Rig.inFlight();
      AutonomyRun first = rig.run("mine dirt 3");
      rig.pulse.jobInstalled(first);
      rig.foreground = true;
      rig.ticks(10);
      AutonomyRun second = rig.playerRun("mine stone 3");
      check(rig.pulse.openRun() == first, "open until the new job is installed");
      equal(AutonomyHold.NONE, rig.pulse.jobInstalled(second), "no hold");
      check(rig.pulse.openRun() == second, "the new run is open");
      rig.end(first, Result.CANCELLED, null);
      equal(List.of("mine dirt 3: replaced by another job, 0 s ago"), rig.entriesOf(first), "log");
      rig.expectNothing(500, "the replaced run has no outcome");
      rig.foreground = false;
      rig.end(second, Result.DONE, null);
      rig.expectDueAfter(40, "only the last one leads to a message");

      // A run that is planning has no job to replace. Its plan is still to come.
      Rig planning = new Rig();
      AutonomyRun plan = planning.playerRun("agentic build a farm");
      plan.planningStarted();
      AutonomyRun quick = planning.playerRun("mine dirt 3");
      planning.pulse.jobInstalled(quick);
      planning.end(quick, Result.DONE, null);
      check(planning.pulse.openRun() == plan, "the planning run is open again");
      planning.expectNothing(1_000, "no message while a plan is on its way");
   }

   private static void jobWithoutRun() {
      Rig rig = Rig.inFlight();
      AutonomyRun run = rig.run("agentic build a farm");
      rig.pulse.jobInstalled(run);
      equal(AutonomyHold.NONE, rig.pulse.jobInstalled(AutonomyRun.NONE), "a later step");
      check(rig.pulse.openRun() == run, "the open run is not lost");
      rig.pulse.enter(Entry.JOB_ENDED);
      rig.foreground = true;
      rig.expectNothing(100, "the end of a step");
      rig.foreground = false;
      rig.end(run, Result.DONE, null);
      rig.expectDueAfter(40, "the end of the run");
   }

   private static void shortCommandBeside() {
      Rig rig = Rig.withN(2);
      rig.waitUntilDue();
      rig.begin();
      AutonomyRun job = rig.run("mine dirt 3");
      rig.pulse.jobInstalled(job);
      rig.foreground = true;
      AutonomyRun scan = rig.playerRun("scan");
      rig.end(scan, Result.DONE, "result: 3 cows");
      check(rig.pulse.openRun() == job, "the running run stays open");
      equal("scan: done, result: 3 cows, 0 s ago", rig.line(0), "log");
      rig.expectNothing(500, "no message by the short command");
      // Owner decision 2026-12-24 (playtest 3): the order cuts off the own job; a short command then leaves nothing open.
      rig.pulse.ordered(rig.playerRun("hero"));
      check(rig.pulse.takeJobToCancel() == job, "the order cuts off the own job");
      AutonomyRun held = rig.playerRun("scan");
      rig.end(held, Result.DONE, null);
      check(rig.pulse.openRun() != job, "the own job's run stays closed");
   }

   private static void orderWhileJobRuns() {
      // A player's job goes on under an order.
      Rig playerJob = new Rig();
      AutonomyRun askedJob = playerJob.playerRun("mine dirt 3");
      playerJob.pulse.jobInstalled(askedJob);
      playerJob.foreground = true;
      AutonomyRun askedOrder = playerJob.playerRun("hero");
      playerJob.pulse.ordered(askedOrder);
      playerJob.end(askedOrder, Result.DONE, null);
      equal(AutonomyHold.ORDER, playerJob.pulse.hold(), "the order holds");
      check(playerJob.pulse.openRun() == askedJob && !askedJob.dropped(), "a player's job and its run go on");
      check(playerJob.pulse.takeJobToCancel() == AutonomyRun.NONE, "a player's job is not cancelled");
      // Owner decision 2026-12-24 (playtest 3): a job the companion chose itself is cut off at once, endless or not.
      Rig own = Rig.inFlight();
      AutonomyRun ownJob = own.run("mine dirt 3");
      own.pulse.jobInstalled(ownJob);
      own.foreground = true;
      AutonomyRun ownOrder = own.playerRun("hero");
      own.pulse.ordered(ownOrder);
      equal(AutonomyHold.ORDER, own.pulse.hold(), "the order holds");
      check(own.pulse.takeJobToCancel() == ownJob && own.pulse.takeJobToCancel() == AutonomyRun.NONE,
            "the own job is cancelled at once, once");
      check(ownJob.dropped() && own.pulse.openRun() != ownJob && !own.pulse.start(ownJob),
            "its run is closed and starts nothing more");
      own.end(ownJob, Result.CANCELLED, null);
      equal(List.of("mine dirt 3: cancelled, 0 s ago"), own.entriesOf(ownJob), "log");
      own.end(ownOrder, Result.DONE, null);
      own.foreground = false;
      own.external = AutonomyHold.ORDER;
      own.expectNothing(500, "no message follows");
      // Its own plan that is still being made is dropped too; there is no job to cancel yet.
      Rig planning = Rig.inFlight();
      AutonomyRun plan = planning.run("agentic build a farm");
      plan.planningStarted();
      planning.pulse.ordered(planning.playerRun("hero"));
      check(plan.dropped() && planning.pulse.takeJobToCancel() == AutonomyRun.NONE,
            "an own plan is dropped, nothing to cancel");
      // A step that continues a player's request is the player's: it goes on.
      Rig step = new Rig();
      AutonomyRun first = step.playerRun("probe");
      step.end(first, Result.DONE, null);
      step.waitUntilDue();
      AutonomyMessage continued = step.begin();
      check(continued.requester() != null, "a continued request");
      AutonomyRun stepJob = step.pulse.accept("mine dirt 3", PLAYER, "Bob", "Bob-pays", continued.request(),
            TurnKind.AUTONOMY);
      check(step.pulse.start(stepJob) && !stepJob.ownChoice(), "the step runs");
      step.pulse.jobInstalled(stepJob);
      step.foreground = true;
      step.pulse.ordered(step.playerRun("hero"));
      check(step.pulse.openRun() == stepJob && !stepJob.dropped()
            && step.pulse.takeJobToCancel() == AutonomyRun.NONE, "a step of a player's request goes on");
      for (String line : List.of("follow", "fish")) {
         Rig rig = Rig.inFlight();
         AutonomyRun job = rig.run(line);
         rig.pulse.jobInstalled(job);
         rig.foreground = true;
         rig.ticks(100);
         rig.pulse.ordered(rig.playerRun("set_default_state idle"));
         check(rig.pulse.takeJobToCancel() == job, "the own endless job is cancelled at once");
         equal(List.of(line + ": cancelled, 0 s ago"), rig.entriesOf(job), "log");
         rig.foreground = false;
         rig.external = AutonomyHold.ORDER;
         rig.expectNothing(500, "no message follows");
         Rig player = new Rig();
         AutonomyRun asked = player.playerRun(line);
         player.pulse.jobInstalled(asked);
         player.pulse.ordered(player.playerRun("hero"));
         check(player.pulse.takeJobToCancel() == AutonomyRun.NONE, "a player's endless job goes on");
      }
      Rig replaced = Rig.inFlight();
      replaced.pulse.jobInstalled(replaced.run("fish"));
      replaced.pulse.ordered(replaced.playerRun("hero"));
      replaced.pulse.jobInstalled(replaced.playerRun("mine dirt 3"));
      check(replaced.pulse.takeJobToCancel() == AutonomyRun.NONE, "a newer job is not cancelled in its place");
   }

   private static void runningJobEndsUnderOrder() {
      Rig rig = new Rig();
      AutonomyRun job = rig.playerRun("mine dirt 3");
      rig.pulse.jobInstalled(job);
      rig.foreground = true;
      rig.pulse.ordered(rig.playerRun("hero"));
      rig.external = AutonomyHold.ORDER;
      rig.ticks(50);
      rig.foreground = false;
      rig.end(job, Result.DONE, null);
      check(rig.pulse.openRun() != job, "the run is closed");
      equal(AutonomyHold.ORDER, rig.pulse.hold(), "the order holds");
      rig.expectNothing(10_000, "no autonomy message");
      check(!rig.pulse.finishPromptDue(), "today's prompt is the conversation's, not a delayed one");
   }

   private static void newerJobEndsHold() {
      for (boolean order : new boolean[] {true, false}) {
         Rig rig = Rig.withN(3);
         AutonomyRun first = rig.playerRun(order ? "hero" : "stop");
         rig.hold(order, first);
         rig.end(first, Result.DONE, null);
         rig.ticks(100);
         AutonomyRun job = rig.playerRun("agentic build a farm");
         job.planningStarted();
         rig.ticks(100);
         equal(order ? AutonomyHold.ORDER : AutonomyHold.STOPPED, rig.pulse.hold(), "the hold is there while it plans");
         job.planningEnded();
         equal(order ? AutonomyHold.ORDER : AutonomyHold.STOPPED, rig.pulse.jobInstalled(job), "the hold ends");
         rig.external = AutonomyHold.NONE;
         check(rig.pulse.armed(), "over before the job can end");
         equal(AutonomyHold.NONE, rig.pulse.jobInstalled(job), "exactly once");
         rig.foreground = true;
         rig.expectNothing(500, "while the job runs");
         rig.foreground = false;
         rig.end(job, Result.DONE, null);
         rig.expectDueAfter(40, "one message after the job");
      }
      // A later step of a newer request ends it as well; the kind of the turn does not matter.
      Rig step = new Rig();
      step.hold(true, step.playerRun("hero"));
      long request = step.request();
      AutonomyRun scan = step.pulse.accept("scan", PLAYER, "B", "B", request, TurnKind.PLAYER);
      step.pulse.start(scan);
      step.end(scan, Result.DONE, null);
      AutonomyRun mine = step.pulse.accept("mine iron_ore 3", PLAYER, "B", "B", request, TurnKind.FOLLOW_UP);
      step.pulse.start(mine);
      equal(AutonomyHold.ORDER, step.pulse.jobInstalled(mine), "a later step of a newer request");
   }

   private static void otherJobsKeepHold() {
      for (boolean order : new boolean[] {true, false}) {
         AutonomyHold hold = order ? AutonomyHold.ORDER : AutonomyHold.STOPPED;
         Rig rig = new Rig();
         AutonomyRun older = rig.playerRun("agentic build a farm");
         older.planningStarted();
         AutonomyRun by = rig.playerRun(order ? "hero" : "stop; goto 10 64 10");
         rig.hold(order, by);
         AutonomyRun scan = rig.playerRun("scan");
         rig.end(scan, Result.DONE, null);
         if (order) {
            older.planningEnded();
            equal(AutonomyHold.NONE, rig.pulse.jobInstalled(older), "an older request");
            check(rig.pulse.openRun() == older, "its job runs");
         }
         AutonomyRun nobody = rig.pulse.accept("mine dirt 3", null, null, "A", 0, TurnKind.FOLLOW_UP);
         rig.pulse.start(nobody);
         equal(AutonomyHold.NONE, rig.pulse.jobInstalled(nobody), "request 0");
         equal(hold, rig.pulse.hold(), "the hold stays");
         AutonomyRun same = rig.pulse.accept("mine dirt 3", PLAYER, "B", "B", by.request(), TurnKind.FOLLOW_UP);
         rig.pulse.start(same);
         // Owner decision 2026-12-24 (round 5): a job of the request whose stop step began STOPPED ends it; an
         // order of the same request stays.
         equal(order ? AutonomyHold.NONE : AutonomyHold.STOPPED, rig.pulse.jobInstalled(order ? same : by),
               "the same request");
         equal(order ? hold : AutonomyHold.NONE, rig.pulse.hold(), "the hold after a job of the same request");
         rig.end(nobody, Result.DONE, null);
         rig.end(same, Result.DONE, null);
         rig.end(by, Result.DONE, null);
         if (order) rig.expectNothing(10_000, "no autonomy message after the job");
      }
      // The same order again moves its number forward.
      Rig again = new Rig();
      again.hold(true, again.playerRun("hero"));
      AutonomyRun between = again.playerRun("agentic build a farm");
      again.pulse.ordered(again.playerRun("hero"));
      equal(AutonomyHold.NONE, again.pulse.jobInstalled(between), "a request between the two orders");
      equal(AutonomyHold.ORDER, again.pulse.hold(), "the hold stays");
   }

   /**
    * Owner decision 2026-12-24 (round 5, playtest 4): the model used stop as the first step of a player's request
    * ("I'll stop following", then the job). A job of that same request ends STOPPED, in one line or in a later reply;
    * a stop with nothing after it, the player's own stop and a stop nobody asked for keep it.
    */
   private static void stopStepOfARequest() {
      Rig line = new Rig();
      AutonomyRun stopAndGo = line.playerRun("stop; mine dirt 3");
      line.pulse.stopped(stopAndGo);
      check(line.pulse.stopHeld(), "round 5: the stop holds");
      equal(AutonomyHold.STOPPED, line.pulse.jobInstalled(stopAndGo), "round 5: the job of the same line ends it");
      check(!line.pulse.stopHeld(), "round 5: no longer held");
      Rig later = new Rig();
      AutonomyRun stop = later.playerRun("stop");
      later.pulse.stopped(stop);
      later.end(stop, Result.DONE, null);
      AutonomyRun scan = later.pulse.accept("scan", PLAYER, "Bob", "Bob-pays", stop.request(), TurnKind.FOLLOW_UP);
      check(later.pulse.start(scan), "round 5: a later step starts");
      later.end(scan, Result.DONE, null);
      check(later.pulse.stopHeld(), "round 5: a step without a job keeps the stop");
      AutonomyRun job = later.pulse.accept("mine dirt 3", PLAYER, "Bob", "Bob-pays", stop.request(), TurnKind.FOLLOW_UP);
      check(later.pulse.start(job), "round 5: the job of a later reply starts");
      equal(AutonomyHold.STOPPED, later.pulse.jobInstalled(job), "round 5: a job of the same request in a later reply");
      later.foreground = true;
      later.ticks(100);
      later.foreground = false;
      later.end(job, Result.FAILED, "no route");
      later.expectDueAfter(40, "round 5: the end of that job brings the next decision");
      // The player's own stop keeps the hold; so does a stop command after it.
      Rig player = new Rig();
      long stopRequest = player.pulse.newRequest() + 1;
      player.pulse.stopped(AutonomyRun.NONE);
      AutonomyRun alsoStop = player.pulse.accept("stop; mine dirt 3", PLAYER, "Bob", "Bob-pays", stopRequest,
            TurnKind.FOLLOW_UP);
      check(player.pulse.start(alsoStop), "round 5: a stop step after the player's stop");
      player.pulse.stopped(alsoStop);
      equal(AutonomyHold.NONE, player.pulse.jobInstalled(alsoStop), "round 5: the player's stop is not ended by it");
      check(player.pulse.stopHeld(), "round 5: the player's stop holds");
      // A stop nobody asked for (no requester) keeps the hold.
      Rig own = Rig.inFlight();
      AutonomyRun self = own.run("stop; mine dirt 3");
      own.pulse.stopped(self);
      equal(AutonomyHold.NONE, own.pulse.jobInstalled(self), "round 5: a stop nobody asked for");
      check(own.pulse.stopHeld(), "round 5: it holds");
   }

   /** Round 5 review fixes in the pulse: N1, a newer request that begins with stop, two calls, the unmet want, setup. */
   private static void roundFiveReviewFixes() {
      Rig failed = new Rig();
      AutonomyRun stopAndGet = failed.playerRun("stop; get iron 5");
      failed.pulse.stopped(stopAndGet);
      failed.end(stopAndGet, Result.FAILED, "unknown item");
      check(!failed.pulse.stopHeld(), "round 5: a step of the stopping request that fails before any job ends the hold");
      Rig onlyStop = new Rig();
      AutonomyRun alone = onlyStop.playerRun("stop");
      onlyStop.pulse.stopped(alone);
      onlyStop.end(alone, Result.FAILED, "x");
      check(onlyStop.pulse.stopHeld(), "round 5: a failed stop alone keeps the hold");
      Rig phrase = new Rig();
      long phraseRequest = phrase.pulse.newRequest() + 1;
      phrase.pulse.stopped(AutonomyRun.NONE);
      AutonomyRun step = phrase.pulse.accept("get iron 5", PLAYER, "Bob", "Bob-pays", phraseRequest, TurnKind.FOLLOW_UP);
      check(phrase.pulse.start(step), "round 5: a step after the player's stop");
      phrase.end(step, Result.FAILED, "unknown item");
      check(phrase.pulse.stopHeld(), "round 5: a failure never ends the player's own stop");
      Rig newer = new Rig();
      newer.pulse.stopped(AutonomyRun.NONE);
      AutonomyRun again = newer.playerRun("stop; mine dirt 3");
      newer.pulse.stopped(again);
      equal(AutonomyHold.STOPPED, newer.pulse.jobInstalled(again),
            "round 5: a newer request that begins with stop ends the player's earlier stop with its job");
      Rig cap = new Rig();
      for (int i = 0; i < AutonomyPulse.CALL_LIMIT - 1; i++) check(cap.pulse.tryCountCall(cap.now), "fill the limit");
      cap.expectNothing(5_000, "round 5: one call left is not enough for her two");
      Rig unmet = new Rig();
      unmet.pulse.wantUnmet("sleep in my bed");
      unmet.ticks(40);
      unmet.pulse.wantUnmet("sleep in my bed");
      equal("wanted \"sleep in my bed\": no command can do that, 0 s ago", unmet.line(0), "round 5: the unmet want");
      check(unmet.pulse.log().lines(unmet.now).stream().filter(l -> l.contains("no command can do that")).count() == 1,
            "round 5: the same want is one line");
   }

   /**
    * Round 5, third pass (Astra 1): the place of her step under the limit is kept from the want on and dated when the
    * step is sent, so no 6,000 ticks hold 21 calls; a place that is not used is given back. Astra 3: a message dropped
    * for the setup guide ends without a longer wait.
    */
   private static void keptPlacesAndRetiredMessages() {
      Rig kept = Rig.inFlight();
      long start = kept.now;
      check(kept.pulse.reserveCall(kept.now), "round 5: the step's place is kept");
      kept.ticks(100);
      kept.pulse.useReservedCall(kept.now);
      List<Long> sent = new ArrayList<>(List.of(start, start + 100));
      for (int i = 0; i < 18; i++) {
         kept.ticks(100);
         check(kept.pulse.tryCountCall(kept.now), "round 5: room for call " + (i + 3));
         sent.add(kept.now);
      }
      kept.ticks((int) (start + AutonomyPulse.CALL_WINDOW_TICKS - kept.now));
      for (int i = 0; i < 300; i++, kept.ticks(1)) {
         if (kept.pulse.tryCountCall(kept.now)) sent.add(kept.now);
      }
      for (int i = AutonomyPulse.CALL_LIMIT; i < sent.size(); i++) {
         check(sent.get(i) - sent.get(i - AutonomyPulse.CALL_LIMIT) >= AutonomyPulse.CALL_WINDOW_TICKS,
               "round 5: 21 calls within 6,000 ticks: " + sent);
      }
      check(sent.get(AutonomyPulse.CALL_LIMIT) == start + AutonomyPulse.CALL_WINDOW_TICKS
            && sent.get(AutonomyPulse.CALL_LIMIT + 1) == start + 100 + AutonomyPulse.CALL_WINDOW_TICKS,
            "round 5: the step's call counts from when it was sent: " + sent);

      Rig back = Rig.inFlight();
      for (int i = 0; i < AutonomyPulse.CALL_LIMIT - 2; i++) check(back.pulse.tryCountCall(back.now), "fill");
      check(back.pulse.reserveCall(back.now) && !back.pulse.tryCountCall(back.now),
            "round 5: a kept place is taken");
      back.pulse.returnReservedCall();
      check(back.pulse.tryCountCall(back.now), "round 5: a place that was not used is free again");
      Rig ended = Rig.inFlight();
      for (int i = 0; i < AutonomyPulse.CALL_LIMIT - 2; i++) check(ended.pulse.tryCountCall(ended.now), "fill");
      check(ended.pulse.reserveCall(ended.now), "round 5: kept");
      ended.reply(Outcome.NOTHING_STARTED);
      check(ended.pulse.tryCountCall(ended.now), "round 5: the end of the message gives its kept place back");

      Rig retired = Rig.withN(2);
      retired.waitUntilDue();
      retired.begin();
      retired.turn = false;
      retired.pulse.turnRetired();
      retired.expectDueAfter(40, "round 5: a message dropped for the guide waits 40 ticks, not longer");
      check(retired.beginN() == 2, "round 5: and keeps its n");
   }

   private static void commandWithoutJobKeepsHold() {
      for (boolean order : new boolean[] {true, false}) {
         Rig rig = new Rig();
         rig.hold(order, rig.playerRun(order ? "hero" : "stop"));
         rig.end(rig.playerRun("scan"), Result.DONE, null);
         AutonomyRun plan = rig.playerRun("agentic build a farm");
         plan.planningStarted();
         rig.ticks(200);
         plan.planningEnded();
         rig.end(plan, Result.FAILED, "no plan");
         check(!rig.pulse.armed(), "the hold stays");
         rig.expectNothing(10_000, "no message");
      }
   }

   private static void planAfterStop() {
      for (boolean byPhrase : new boolean[] {true, false}) {
         for (boolean own : new boolean[] {true, false}) {
            Rig rig = own ? Rig.inFlight() : new Rig();
            rig.ticks(1);
            AutonomyRun plan = own ? rig.run("agentic build a farm") : rig.playerRun("agentic build a farm");
            plan.planningStarted();
            rig.ticks(20);
            AutonomyRun by = byPhrase ? AutonomyRun.NONE : rig.playerRun("stop");
            rig.pulse.stopped(by);
            check(plan.dropped() && !by.dropped(), "only the line with the stop goes on");
            plan.planningEnded();
            equal(AutonomyHold.NONE, rig.pulse.jobInstalled(plan), "nothing is installed for it");
            rig.end(plan, Result.FAILED, "x");
            equal(List.of("agentic build a farm: cancelled, 0 s ago"), rig.entriesOf(plan), "log");
            equal(AutonomyHold.STOPPED, rig.pulse.hold(), "the stop stays");
            rig.expectNothing(10_000, "no message");
         }
      }
      // Closed by the safety net first, then the stop, then the plan.
      Rig net = new Rig();
      AutonomyRun closed = net.playerRun("agentic build a farm");
      net.ticks(1_200);
      check(net.pulse.openRun() == AutonomyRun.NONE, "closed by the net");
      net.pulse.stopped(AutonomyRun.NONE);
      check(closed.dropped(), "a closed run is dropped too");
      Rig off = new Rig();
      off.on = false;
      off.ticks(1);
      AutonomyRun late = off.playerRun("agentic build a farm");
      off.pulse.stopped(AutonomyRun.NONE);
      check(!late.dropped() && !off.pulse.stopHeld(), "with autonomy off nothing is dropped");
   }

   private static void playerSaysStop() {
      Rig rig = Rig.inFlight();
      AutonomyRun job = rig.run("mine dirt 3");
      rig.pulse.jobInstalled(job);
      AutonomyRun plan = rig.playerRun("agentic build a farm");
      rig.pulse.stopped(AutonomyRun.NONE);
      check(job.dropped() && plan.dropped(), "all earlier runs are dropped");
      check(rig.pulse.openRun() == AutonomyRun.NONE && rig.pulse.stopHeld(), "and closed; STOPPED");
      rig.expectNothing(10_000, "nothing is sent after a stop");
      Rig order = new Rig();
      order.hold(true, order.playerRun("hero"));
      order.pulse.stopped(order.playerRun("stop"));
      order.external = AutonomyHold.NONE;
      order.ticks(1);
      equal(AutonomyHold.STOPPED, order.pulse.hold(), "a stop takes the place of an order");
      order.pulse.ordered(order.playerRun("hero"));
      equal(AutonomyHold.ORDER, order.pulse.hold(), "an order takes the place of a stop");
      Rig call = Rig.inFlight();
      call.pulse.stopped(AutonomyRun.NONE);
      check(call.accept("mine dirt 3").dropped(), "the reply of a call from before the stop");
   }

   private static void orderHolds() {
      Rig rig = Rig.withN(3);
      AutonomyRun by = rig.playerRun("hero");
      rig.pulse.ordered(by);
      equal(AutonomyHold.ORDER, rig.pulse.hold(), "before the next tick");
      rig.external = AutonomyHold.ORDER;
      rig.end(by, Result.DONE, null);
      rig.expectNothing(10_000, "no message while it holds");
      rig.pulse.detach(BODY);
      rig.external = AutonomyHold.INACTIVE;
      rig.ticks(5);
      equal(AutonomyHold.ORDER, rig.pulse.hold(), "it outlives the body");
   }

   private static void setupHold() {
      Rig rig = Rig.withN(3);
      rig.waitUntilDue();
      rig.begin();
      rig.external = AutonomyHold.SETUP;
      rig.ticks(1);
      AutonomyRun run = rig.accept("mine dirt 3");
      check(rig.pulse.start(run), "the reply to a call from before the hold is used");
      rig.end(run, Result.DONE, null);
      rig.expectNothing(10_000, "held");
      rig.external = AutonomyHold.NONE;
      rig.expectDueAfter(40, "one message after the hold");
      equal(3, rig.beginN(), "an end during the hold leaves n as it was");
   }

   private static void holdEnds() {
      // An order ends by the switch or by "carry on"; a stop by "carry on"; the setup hold.
      Rig order = Rig.withN(3);
      order.external = AutonomyHold.ORDER;
      order.ticks(100);
      order.external = AutonomyHold.NONE;
      order.pulse.enter(Entry.HOLD_ENDED);
      order.expectDueAfter(40, "order ended");
      equal(3, order.beginN(), "n as it was");
      Rig stop = Rig.withN(3);
      stop.pulse.stopped(AutonomyRun.NONE);
      stop.ticks(100);
      stop.pulse.playerSpoke();
      stop.pulse.resumed();
      stop.expectDueAfter(40, "stop ended");
      equal(0, stop.beginN(), "the player spoke");
      Rig setup = Rig.withN(3);
      setup.external = AutonomyHold.SETUP;
      setup.ticks(7_000);
      setup.external = AutonomyHold.NONE;
      setup.expectDueAfter(40, "setup hold ended");
      equal(3, setup.beginN(), "n as it was");
      Rig two = Rig.withN(3);
      two.pulse.stopped(AutonomyRun.NONE);
      two.external = AutonomyHold.SETUP;
      two.ticks(10);
      two.pulse.resumed();
      two.expectNothing(500, "the other hold is still there");
      two.external = AutonomyHold.NONE;
      two.expectDueAfter(40, "the last hold ended");
      Rig hidden = Rig.withN(3);
      hidden.external = AutonomyHold.ORDER;
      hidden.ticks(10);
      hidden.external = AutonomyHold.INACTIVE;
      hidden.ticks(10);
      hidden.external = AutonomyHold.NONE;
      hidden.expectDueAfter(40, "the order ended while there was no body");
      Rig running = new Rig();
      running.external = AutonomyHold.SETUP;
      running.ticks(10);
      AutonomyRun run = running.playerRun("mine dirt 3");
      running.pulse.jobInstalled(run);
      running.external = AutonomyHold.NONE;
      running.foreground = true;
      running.expectNothing(500, "RUNNING if a run is open");
   }

   private static void pausedGame() {
      Rig rig = new Rig();
      rig.ticks(39);
      for (int i = 0; i < 1_000; i++) {
         check(!rig.pulse.due(rig.now), "no ticks, no wait");
      }
      rig.expectDueAfter(1, "the next tick");
      rig.begin();
      rig.reply(Outcome.NOTHING_STARTED);
      rig.expectDueAfter(600, "a reply without ticks in between");
   }

   private static void bodyGone() {
      Rig rig = Rig.withN(3);
      rig.waitUntilDue();
      rig.begin();
      AutonomyRun run = rig.run("mine dirt 3");
      rig.pulse.detach(new Object());
      check(rig.pulse.openRun() == run, "another body is ignored");
      rig.pulse.detach(BODY);
      check(rig.pulse.openRun() == AutonomyRun.NONE, "closed");
      equal(AutonomyHold.INACTIVE, rig.pulse.hold(), "inactive");
      equal("mine dirt 3: cancelled, 0 s ago", rig.line(0), "log");
      rig.expectNothing(1_000, "no body");
      rig.pulse.attach(new Object(), OVERWORLD);
      rig.expectDueAfter(600, "chunk reload after a run was cut off");
      equal(3, rig.beginN(), "n as it was");
      rig.pulse.detach(new Object());
      Rig call = Rig.inFlight();
      call.pulse.detach(BODY);
      call.turn = false;
      call.pulse.turnEnded(Outcome.CALL_FAILED);
      call.pulse.attach(BODY, OVERWORLD);
      call.expectDueAfter(600, "a cut-off call");
      equal(0, call.beginN(), "a cut-off call has no outcome");
      Rig player = new Rig();
      player.playerRun("mine dirt 3");
      player.pulse.detach(BODY);
      player.pulse.attach(BODY, OVERWORLD);
      player.expectDueAfter(600, "a player's job that was cut off");
      Rig stopped = new Rig();
      stopped.pulse.stopped(AutonomyRun.NONE);
      stopped.pulse.detach(BODY);
      stopped.pulse.attach(new Object(), "minecraft:the_nether");
      stopped.expectNothing(1_000, "STOPPED stays with the pulse");
   }

   private static void newBody() {
      Rig reload = Rig.withN(3);
      reload.ticks(400);
      for (int i = 0; i < 20; i++) {
         Object body = new Object();
         reload.pulse.attach(body, OVERWORLD);
         reload.ticks(100);
         reload.pulse.detach(body);
         reload.ticks(100);
      }
      reload.pulse.attach(BODY, OVERWORLD);
      reload.expectDueAfter(0, "20 reloads: 2,400 ticks of loaded time are over");

      Rig portal = Rig.withN(3);
      portal.pulse.attach(new Object(), "minecraft:the_nether");
      portal.pulse.detach(BODY);
      portal.expectDueAfter(40, "another dimension; the late detach of the old body is ignored");
      equal(3, portal.beginN(), "n as it was");
   }

   private static void orderFromFile() {
      Rig rig = new Rig();
      rig.external = AutonomyHold.ORDER;
      rig.expectNothing(500, "an order from the file");
      equal(AutonomyHold.ORDER, rig.pulse.jobInstalled(rig.playerRun("mine dirt 3")), "every new request is newer");
   }

   // ---- Waits, entries and requests ----

   private static void entries() {
      for (Entry entry : Entry.values()) {
         Rig rig = Rig.withN(3);
         rig.ticks(100);
         rig.pulse.enter(entry);
         rig.expectDueAfter(40, "entry " + entry);
         boolean reset = entry == Entry.JOB_ENDED || entry == Entry.PLAYER_TURN_ENDED;
         equal(reset ? 0 : 3, rig.beginN(), "n after " + entry);
         Rig held = Rig.withN(3);
         held.external = AutonomyHold.SETUP;
         held.ticks(5);
         held.pulse.enter(entry);
         held.expectNothing(500, "an entry during a hold: " + entry);
         held.external = AutonomyHold.NONE;
         held.expectDueAfter(40, "the end of the hold is the entry");
         equal(3, held.beginN(), "n as it was");
      }
      Rig respawn = Rig.withN(3);
      respawn.ticks(100);
      respawn.pulse.detach(BODY);
      respawn.ticks(10);
      respawn.pulse.enter(Entry.SPAWNED);
      respawn.pulse.attach(new Object(), OVERWORLD);
      respawn.expectDueAfter(40, "spawned before the bind");
      equal(3, respawn.beginN(), "n");
      Rig busy = Rig.inFlight();
      busy.pulse.enter(Entry.SPAWNED);
      busy.turn = false;
      busy.pulse.attach(new Object(), OVERWORLD);
      busy.expectDueAfter(40, "spawned while the old body had a call in flight");
      Rig gate = Rig.withN(3);
      gate.ticks(100);
      gate.external = AutonomyHold.INACTIVE;
      gate.ticks(100);
      gate.pulse.enter(Entry.RUNNER_ON);
      gate.external = AutonomyHold.NONE;
      gate.expectDueAfter(40, "chatclef on");
      Rig rest = Rig.withN(3);
      rest.ticks(400);
      rest.external = AutonomyHold.INACTIVE;
      rest.expectNothing(5_000, "work gate closed");
      rest.external = AutonomyHold.NONE;
      rest.expectDueAfter(2_000, "work gate open: the rest goes on");
   }

   /** Test 7: every kind of NOTHING_STARTED, then the way back to 2 seconds. */
   private static void longerWaits() {
      List<Consumer<Rig>> nothing = List.of(
            rig -> rig.reply(Outcome.NOTHING_STARTED),                            // no command
            rig -> rig.end(rig.run("bodylang wave"), Result.DONE, null),          // only a gesture
            rig -> rig.end(rig.run("idle"), Result.DONE, null),                   // idle
            rig -> rig.pulse.refused(rig.accept("stop"), "only a player can ask for this"),
            rig -> {                                                              // only lookups
               check(rig.pulse.tryCountCall(rig.now) && rig.pulse.tryCountCall(rig.now), "lookups");
               rig.reply(Outcome.NOTHING_STARTED);
            },
            rig -> rig.reply(Outcome.NOTHING_STARTED),                            // an unreadable reply
            rig -> rig.pulse.refused(rig.accept("mine dirt 3"), "this failed twice with the same error"));
      int[] waits = {600, 1_200, 2_400, 4_800, 6_000, 6_000, 6_000};
      Rig rig = new Rig();
      for (int i = 0; i < waits.length; i++) {
         rig.waitUntilDue();
         rig.begin();
         nothing.get(i).accept(rig);
         rig.turn = false;
         rig.expectDueAfter(waits[i], "wait after answer " + (i + 1));
      }
      check(rig.pulse.log().entries().stream().noneMatch(entry -> entry.note().command().startsWith("bodylang")),
            "gestures are not logged");
      rig.begin();
      rig.end(rig.run("scan"), Result.DONE, null);
      rig.expectDueAfter(40, "after a command");
      rig.begin();
      rig.reply(Outcome.NOTHING_STARTED);
      rig.pulse.playerSpoke();
      rig.expectDueAfter(40, "after a player's message");
   }

   private static void continuedRequest() {
      Rig rig = new Rig();
      AutonomyRun first = rig.playerRun("mine oak_log 10");
      rig.ticks(20);
      rig.end(first, Result.DONE, null);
      // At the limit: a step of a player's request does not wait.
      while (rig.pulse.tryCountCall(rig.now)) {
         check(rig.now >= 0, "fill the limit");
      }
      for (int i = 0; i < AutonomyPulse.MAX_REQUEST_MESSAGES; i++) {
         rig.expectDueAfter(40, "continued message " + (i + 1));
         AutonomyMessage message = rig.begin();
         equal(PLAYER, message.requester(), "requester");
         equal("Bob", message.requesterName(), "requester name");
         equal("Bob-pays", message.payerName(), "payer");
         equal(first.request(), message.request(), "request number");
         equal("mine oak_log 10", message.lastCommand(), "last command");
         AutonomyRun step = rig.pulse.accept("mine oak_log 10", message.requester(), message.requesterName(),
               message.payerName(), message.request(), TurnKind.AUTONOMY);
         check(!step.ownChoice(), "not its own choice");
         check(rig.pulse.start(step), "step");
         rig.turn = false;
         rig.end(step, Result.DONE, null);
      }
      rig.expectNothing(500, "after 8 commands its own message waits for the limit");
      rig.waitUntilDue();
      check(rig.begin().requester() == null, "after 8 commands it acts for itself");

      for (Outcome outcome : List.of(Outcome.NOTHING_STARTED, Outcome.CALL_FAILED, Outcome.BLOCKED)) {
         Rig ends = new Rig();
         ends.end(ends.playerRun("mine oak_log 10"), Result.DONE, null);
         ends.waitUntilDue();
         check(ends.begin().requester() != null, "continued");
         ends.reply(outcome);
         ends.waitUntilDue();
         check(ends.begin().requester() == null, "the request ended by " + outcome);
      }
   }

   private static void finishPromptAroundSwitch() {
      Rig back = new Rig();
      back.end(back.playerRun("mine dirt 3"), Result.DONE, null);
      back.on = false;
      back.ticks(39);
      check(!back.pulse.finishPromptDue(), "kept back");
      back.on = true;
      back.expectDueAfter(40, "armed again");
      check(back.begin().requester() != null, "the message tells it");
      check(!back.pulse.finishPromptDue(), "no prompt");
      Rig off = new Rig();
      off.end(off.playerRun("mine dirt 3"), Result.DONE, null);
      off.external = AutonomyHold.SETUP;
      off.ticks(39);
      check(!off.pulse.finishPromptDue(), "not yet");
      off.ticks(1);
      check(off.pulse.finishPromptDue() && !off.pulse.finishPromptDue(), "one prompt after 40 ticks");
      off.external = AutonomyHold.NONE;
      off.waitUntilDue();
      check(off.begin().requester() == null, "the prompt took the request over");
      Rig order = new Rig();
      order.end(order.playerRun("mine dirt 3"), Result.DONE, null);
      order.pulse.stopped(AutonomyRun.NONE);
      order.ticks(200);
      check(!order.pulse.finishPromptDue(), "the player has just spoken");
      Rig queued = new Rig();
      queued.on = false;
      queued.ticks(1);
      AutonomyRun run = queued.playerRun("mine dirt 3");
      queued.end(run, Result.DONE, null);
      queued.on = true;
      queued.ticks(1);
      queued.pulse.promptWithdrawn(run);
      queued.waitUntilDue();
      check(queued.begin().requester() != null, "a withdrawn prompt is told by the message");
   }

   // ---- Calls ----

   private static void paidCallsInsideCommands() {
      Rig rig = Rig.inFlight();
      AutonomyRun own = rig.run("agentic build a farm");
      for (int i = 1; i < AutonomyPulse.CALL_LIMIT; i++) {
         check(own.tryPaidCall(), "room for call " + (i + 1));
      }
      check(!own.limitHit() && !own.tryPaidCall() && own.limitHit(), "the 21st call is not sent");
      check(!rig.pulse.tryCountCall(rig.now), "nor a lookup or a peer turn");
      AutonomyRun peer = rig.pulse.accept("agentic x", null, null, "A", 0, TurnKind.AUTONOMY);
      check(!peer.tryPaidCall(), "nor a call of a peer-caused command");
      AutonomyRun step = rig.pulse.accept("agentic x", PLAYER, "B", "B", 4, TurnKind.AUTONOMY);
      check(step.tryPaidCall() && !step.limitHit(), "a step of a player's request is not refused");
      check(rig.playerRun("agentic x").tryPaidCall() && AutonomyRun.NONE.tryPaidCall(), "nor a player's work");
      rig.end(own, Result.FAILED, "no plan");
      equal(List.of("agentic build a farm: failed: the limit for Player2 calls is reached for now, 0 s ago"),
            rig.entriesOf(own), "lastActions says why");
      Rig counted = new Rig();
      AutonomyRun asked = counted.playerRun("agentic x");
      for (int i = 0; i < 50; i++) {
         check(asked.tryPaidCall(), "a player's work");
      }
      counted.end(asked, Result.DONE, null);
      counted.waitUntilDue();
      counted.begin();
      equal(1, counted.pulse.lastMessage().recentCalls(), "a player's work is not counted");
   }

   /** Test 9. */
   private static void callLimitWithTasksAndLookups() {
      Simulation simulation = new Simulation(sim -> {
         sim.lookup();
         sim.lookup();
         sim.job("mine dirt 1", 20);
      });
      simulation.run(HOUR);
      simulation.checkWindows();
      equal(240, simulation.sentIn(0), "20 calls in 5 minutes are used");
   }

   /** Test 10: every number of "How many calls". */
   private static void costTable() {
      // Owner decision 2026-12-24 (round 5): a decision that does something takes two calls, her want and the step.
      row("busy, 10-second tasks", 240, 240, sim -> sim.step(() -> sim.job("mine dirt 5", 200)));
      row("busy, 5-minute tasks", 24, 24, sim -> sim.step(() -> sim.job("mine diamond 5", 6_000)));
      // Ended after 2 minutes since 2026-12-24: 2 + 3 + 3 + 120 = 128 s a cycle.
      row("following its owner by its own choice", 58, 58, sim -> sim.step(() -> sim.job("follow", Integer.MAX_VALUE)));
      row("fishing by its own choice", 24, 24, sim -> sim.step(() -> sim.job("fish", Integer.MAX_VALUE)));
      row("agentic: plan 10 s, work 60 s, 2 signs", 233, 233, sim -> sim.step(() -> sim.agentic(200, 1_200)));

      Simulation idle = row("idle", 15, 12, sim -> sim.reply(Outcome.NOTHING_STARTED));
      idle.expectStart(2, 35, 98, 221, 464, 767, 1_070, 1_373);
      Simulation same = row("the same command fails at once", 34, 24, new SameFailure());
      // Round 5: 3 s for each of the two calls, then 2 s; after the third try the waits as before.
      same.expectStart(2, 10, 18, 54, 120, 246, 492, 798, 1_104);
      row("different commands that are over at once", 240, 240, sim -> sim.step(() -> sim.job("scan", 0)));

      Simulation failing = new Simulation(sim -> sim.reply(Outcome.CALL_FAILED));
      failing.callTicks = 0;
      failing.run(10 * HOUR);
      failing.expectStart(2, 32, 92, 212, 452, 752, 1_052);
      failing.expectHours("calls that fail at once", 15, 12);

      Simulation budget = new Simulation(sim -> sim.reply(Outcome.BLOCKED));
      budget.callTicks = 0;
      budget.sends = false;
      budget.run(10 * HOUR);
      budget.expectStart(2, 302, 602, 902);
      equal(0, budget.sent.size(), "budget used up: nothing is sent");

      // The worst case: every tick asks for one more call, whatever its kind.
      Random random = new Random(7);
      Simulation worst = new Simulation(sim -> {
         if (random.nextBoolean()) {
            sim.lookup();
         }
         switch (random.nextInt(4)) {
            case 0 -> sim.reply(Outcome.NOTHING_STARTED);
            case 1 -> sim.job("scan", 0);
            case 2 -> sim.agentic(random.nextInt(100), random.nextInt(200));
            default -> sim.job("mine dirt 1", random.nextInt(100));
         }
      });
      worst.peerEveryTick = true;
      worst.run(10 * HOUR);
      worst.checkWindows();
      worst.expectHours("worst case", 240, 240);

      Simulation lookups = new Simulation(sim -> {
         sim.lookup();
         sim.lookup();
         sim.later(2 * CALL, () -> sim.reply(Outcome.NOTHING_STARTED));
      });
      lookups.run(10 * HOUR);
      for (int hour = 1; hour < 10; hour++) {
         check(lookups.sentIn(hour) <= 36, "lookups raise the idle row to at most 36, was " + lookups.sentIn(hour));
      }

      // Companions of one owner: each has its own pulse.
      companions(1, 12, 24, 240);
      companions(3, 36, 72, 720);
      companions(5, 60, 120, 1_200);
   }

   private static void companions(int count, int idle, int fiveMinutes, int tenSeconds) {
      int[] sums = new int[3];
      for (int i = 0; i < count; i++) {
         List<Script> scripts = List.of(sim -> sim.reply(Outcome.NOTHING_STARTED),
               sim -> sim.step(() -> sim.job("mine diamond 5", 6_000)), sim -> sim.step(() -> sim.job("mine dirt 5", 200)));
         for (int row = 0; row < sums.length; row++) {
            Simulation simulation = new Simulation(scripts.get(row));
            simulation.run(3 * HOUR);
            sums[row] += simulation.laterHours();
         }
      }
      equal(List.of(idle, fiveMinutes, tenSeconds), List.of(sums[0], sums[1], sums[2]), count + " companions");
   }

   private static Simulation row(String name, int firstHour, int laterHours, Script script) {
      Simulation simulation = new Simulation(script);
      simulation.run(10 * HOUR);
      simulation.checkWindows();
      simulation.expectHours(name, firstHour, laterHours);
      return simulation;
   }

   // ---- Scope and text ----

   private static void runScope() throws Exception {
      Rig rig = new Rig();
      AutonomyRun outer = rig.playerRun("scan");
      AutonomyRun inner = rig.playerRun("scan");
      check(AutonomyRun.current() == AutonomyRun.NONE, "no run");
      AtomicReference<Runnable> carried = new AtomicReference<>();
      AtomicReference<AutonomyRun> seen = new AtomicReference<>();
      try {
         AutonomyRun.inScope(outer, () -> {
            check(AutonomyRun.current() == outer, "in scope");
            AutonomyRun.inScope(inner, () -> check(AutonomyRun.current() == inner, "nested"));
            AutonomyRun.inScope(AutonomyRun.NONE, () -> check(AutonomyRun.current() == AutonomyRun.NONE, "masked"));
            check(AutonomyRun.current() == outer, "restored");
            carried.set(AutonomyRun.carry(() -> seen.set(AutonomyRun.current())));
            throw new IllegalStateException("body fails");
         });
      } catch (IllegalStateException expected) {
         check(AutonomyRun.current() == AutonomyRun.NONE, "the scope never leaks");
      }
      Thread thread = new Thread(carried.get());
      thread.start();
      thread.join();
      check(seen.get() == outer, "carried to another thread");
      check(!AutonomyRun.NONE.dropped() && !AutonomyRun.NONE.ownChoice(), "NONE");
      AutonomyRun.NONE.planningStarted();
      AutonomyRun.NONE.planningEnded();
   }

   private static void actionLogText() {
      equal(List.of("set_default_state", "hero", "stop", "chatclef", "set_attack_hostiles", "resetmemory",
            "reload_settings").stream().sorted().toList(),
            AutonomyCommands.PLAYER_ONLY.stream().sorted().toList(), "player-only commands");
      equal(List.of("goto", "follow"), AutonomyCommands.names("@goto 1 2 3; Follow Alex;"), "names");
      ActionLog log = new ActionLog();
      log.record(1, note("mine oak_log 10", Result.DONE, null), 100);
      equal(List.of("mine oak_log 10: done, 12 s ago"), log.lines(100 + 240), "the plan's example");
      log.record(2, note("a", Result.DONE, "but: " + "x".repeat(300)), 340);
      equal("a: done, but: " + "x".repeat(117) + "..., 0 s ago", log.lines(340).get(0), "a note is cut at 120");
      log.record(3, note("b\nc", Result.DONE, "3 cows"), 340);
      equal("b c: done, result: 3 cows, 0 s ago", log.lines(340).get(0), "one line");
      log.record(1, note("mine oak_log 10", Result.FAILED, "no axe"), 340);
      equal("mine oak_log 10: failed: no axe, 0 s ago", log.lines(340).get(0), "corrected");
      equal(3, log.entries().size(), "one entry for each run");
      log.record(4, note("m ".repeat(128), Result.FAILED, "r".repeat(384)), 340);
      for (int i = 5; i < 12; i++) {
         log.record(i, note("scan", Result.NO_REPORT, null), 340);
      }
      equal(8, log.lines(340).size(), "8 entries");
      check(log.lines(340).stream().allMatch(line -> line.length() <= 200), "200 characters each");
      equal("scan: ended without a report, 0 s ago", log.lines(340).get(0), "newest first");
      String longest = log.lines(340).get(7);
      check(longest.startsWith("m m m") && longest.contains(": failed: rrr") && longest.endsWith(", 0 s ago"),
            "a long line keeps all its parts: " + longest);
   }

   private static void messageText() {
      // Owner decision 2026-12-24 (heartbeat round 1): what the character wants, a contentment check, no examples.
      String own = """
            This is your free time. Nobody is waiting for an answer, and earlier player messages were already handled; do not repeat them.
            What, if anything, would you personally want to be different a minute from now?
            Let your character, relationships, memories and what just happened decide what matters to you.
            First check whether you are already content. Things nearby are not things you need just because they are there; do not invent chores, shortages or reasons to stockpile.
            If nothing interests or worries you right now, reply {"reason":"settled","command":"","message":""}.
            Otherwise choose one concrete outcome you care about and take one achievable step toward it with one command. Keep at an unfinished aim while it still matters, stop when you have enough, and do not repeat a failed attempt unless something changed.
            Decide separately whether to speak. Usually leave "message" empty, even when acting.
            To see how a command works, put what you want to do in the field "lookup" and leave "command" empty.
            Lookups left: 2.""";
      equal(own, AutonomyMessage.EMPTY.autonomyText(2), "the fixed text");
      equal(own.replace("Lookups left: 2.", "Lookups left: 0. Choose from what you know now, or do nothing."),
            AutonomyMessage.EMPTY.autonomyText(0), "the last call");
      equal(own.substring(0, own.indexOf("\nTo see how")), AutonomyMessage.EMPTY.autonomyText(AutonomyMessage.NO_LOOKUP),
            "lookup not offered");
      // Owner decision 2026-12-24 (round 5): her own decision asks first what she wants, then the step.
      check(AutonomyMessage.WANT_TEXT.contains("reply {\"want\":\"settled\"}") && !AutonomyMessage.WANT_TEXT.contains("command"),
            "the want question names no command");
      equal("This is your free time. Nobody is waiting for an answer.\nWhat you want to do now: smelt my raw iron\n"
            + "Take one achievable step toward it with one command. The commands that fit it best are described in full "
            + "in `validCommands`. If none of them can do it, leave \"command\" empty.\nDecide separately whether to "
            + "speak. Usually leave \"message\" empty, even when acting. You have found and seen only what this input shows. If what you want to say needs more than that, say that you do not know yet, or go and look first.", AutonomyMessage.stepText("smelt my raw iron"),
            "the step text");
      AutonomyMessage step = new AutonomyMessage(PLAYER, "Bob", "Bob", 3, null, List.of(), List.of(), List.of());
      equal("""
            You are still working on a request from Bob. Take the next step toward finishing it with one command.
            If it is finished or cannot go further, leave "command" empty and say so briefly in "message" if that helps Bob.
            To see how a command works, put what you want to do in the field "lookup" and leave "command" empty.
            Lookups left: 2.""", step.autonomyText(2), "a player's request");
      // Fix rounds 1 and 2: a turn started because another companion named this one is not told that nobody waits for
      // an answer, and is invited to answer.
      equal("""
            This is your free time. Earlier player messages were already handled; do not repeat them.
            What, if anything, would you personally want to be different a minute from now?
            Let your character, relationships, memories and what just happened decide what matters to you.
            First check whether you are already content. Things nearby are not things you need just because they are there; do not invent chores, shortages or reasons to stockpile.
            If nothing interests or worries you right now, reply {"reason":"settled","command":"","message":""}.
            Otherwise choose one concrete outcome you care about and take one achievable step toward it with one command. Keep at an unfinished aim while it still matters, stop when you have enough, and do not repeat a failed attempt unless something changed.
            Another companion near you spoke to you; see heardNearby. Answer them in "message" if you want to; otherwise leave it empty.
            To see how a command works, put what you want to do in the field "lookup" and leave "command" empty.
            Lookups left: 2.""", AutonomyMessage.EMPTY.autonomyText(2, true), "spoken to");
      equal(own, AutonomyMessage.EMPTY.autonomyText(2, false), "a periodic turn is unchanged");
      equal(step.autonomyText(2), step.autonomyText(2, true), "a request is not changed by it");
      String settled = own.substring(own.indexOf("reply {") + "reply ".length(), own.indexOf("}.\n") + 1);
      com.google.gson.JsonObject example = com.google.gson.JsonParser.parseString(settled).getAsJsonObject();
      check(example.size() == 3 && "settled".equals(example.get("reason").getAsString())
            && example.get("command").getAsString().isEmpty() && example.get("message").getAsString().isEmpty(),
            "the settled reply is valid JSON of the reply contract: " + settled);
      for (String word : List.of("help", "work for", "serve", "build", "Doing nothing", "For example", "follow")) {
         check(!own.contains(word), "not a worker, no building, no example that favours a command: " + word);
      }
      equal("You are Mia. Continue acting as yourself.", step.userMessage("Mia"), "userMessage");
   }

   /** Owner decision 2026-12-24 (playtest 3): an own run's lastActions line carries the reason of its reply. */
   private static void ownAims() {
      Rig rig = Rig.inFlight();
      AutonomyRun own = rig.accept("get furnace 1");
      rig.pulse.aim(own, "obtain furnace for smelting");
      check(rig.pulse.start(own), "start");
      rig.end(own, Result.DONE, null);
      equal("get furnace 1 (your aim: obtain furnace for smelting): done, 0 s ago", rig.line(0), "an own run");
      AutonomyRun asked = rig.playerRun("get furnace 1");
      rig.pulse.aim(asked, "not the companion's own");
      rig.end(asked, Result.DONE, null);
      equal("get furnace 1: done, 0 s ago", rig.line(0), "a player's run has no aim");
      equal("line one line two", ActionLog.aim("line one\nline\ttwo\u2028\u0007"), "one line, no control characters");
      equal(ActionLog.MAX_AIM_CHARS, ActionLog.aim("x".repeat(300)).length(), "at most 80 characters");
      check(ActionLog.aim(" \n\t") == null && ActionLog.aim(null) == null, "nothing left, no aim");
      ActionLog log = new ActionLog();
      // The command and the result keep priority: no room is left for the aim.
      log.record(1, note("m ".repeat(128), Result.FAILED, "r".repeat(384)), 340, ActionLog.aim("a".repeat(200)));
      String full = log.lines(340).get(0);
      check(full.length() <= ActionLog.MAX_LINE_CHARS && !full.contains("your aim") && full.contains(": failed: rrr"),
            "no aim when the line is full: " + full);
      // Some room: the aim is cut, the line is exactly full.
      log.record(2, note("get furnace 1", Result.FAILED, "r".repeat(112)), 340,
            ActionLog.aim("obtain a furnace for smelting the copper I mined earlier today"));
      String cut = log.lines(340).get(0);
      check(cut.length() == ActionLog.MAX_LINE_CHARS && cut.startsWith("get furnace 1 (your aim: obtain a furnace")
            && cut.contains("...): failed: rrr") && cut.endsWith(", 0 s ago"), "the aim is cut: " + cut);
   }

   /** Owner decision 2026-12-24 (heartbeat round 1): the envelope's owner and time fields. */
   private static void ownerAndTimeText() {
      equal("Alex is 13 blocks away.", AutonomyMessage.ownerLine("Alex", 13, -1, 0), "first check");
      equal("Alex is 13 blocks away and walking away (was 3 blocks away 30 seconds ago).",
            AutonomyMessage.ownerLine("Alex", 13, 3, 600), "walking away");
      equal("Alex is 17 blocks away and coming closer (was 20 blocks away 1 minute ago).",
            AutonomyMessage.ownerLine("Alex", 17, 20, 1_200), "coming closer by exactly 3 blocks");
      equal("Alex is 5 blocks away, about where they were 2 minutes ago.",
            AutonomyMessage.ownerLine("Alex", 5, 7, 2_419), "a change under 3 blocks");
      equal("Alex is 1 block away, about where they were 59 seconds ago.",
            AutonomyMessage.ownerLine("Alex", 1, 0, 1_199), "one block, under a minute");
      equal("Alex is in another dimension.", AutonomyMessage.ownerElsewhere("Alex"), "another dimension");
      String[][] bands = {
            {"0", "early morning, the sun is rising"}, {"999", "early morning, the sun is rising"},
            {"1000", "morning"}, {"4999", "morning"}, {"5000", "midday"}, {"6999", "midday"},
            {"7000", "afternoon"}, {"10999", "afternoon"}, {"11000", "late afternoon, daylight is fading"},
            {"11999", "late afternoon, daylight is fading"}, {"12000", "sunset, it is getting dark"},
            {"12999", "sunset, it is getting dark"}, {"13000", "night"}, {"22299", "night"},
            {"22300", "dawn, it is getting light"}, {"23999", "dawn, it is getting light"},
            {"24000", "early morning, the sun is rising"}, {"241000", "morning"}, {"-1", "dawn, it is getting light"}};
      for (String[] band : bands) {
         equal(band[1], AutonomyMessage.timeOfDay(Long.parseLong(band[0])), "time of day at " + band[0]);
      }
   }

   /** Owner decision 2026-12-24 (heartbeat round 1): "do your own thing" while nothing holds the pulse. */
   private static void freeTimeGiven() {
      Rig rig = Rig.withN(3);
      rig.pulse.freeTimeGiven();
      rig.expectDueAfter(40, "the choice was left to the companion");
      equal(0, rig.beginN(), "the quiet backoff starts again");

      Rig stopped = Rig.withN(3);
      stopped.pulse.stopped(AutonomyRun.NONE);
      stopped.pulse.freeTimeGiven();
      stopped.expectNothing(3_000, "a stop holds");
      stopped.pulse.resumed();
      stopped.expectDueAfter(40, "the stop ended");
      equal(3, stopped.beginN(), "held: the backoff stays");

      Rig running = Rig.withN(3);
      AutonomyRun run = running.run("mine dirt 3");
      running.pulse.freeTimeGiven();
      running.expectNothing(500, "a running command goes first");
      running.end(run, Result.DONE, null);
      running.expectDueAfter(40, "the command ended");
   }

   private static void reportsAndHeard() {
      Rig rig = new Rig();
      for (int i = 0; i < 6; i++) {
         rig.pulse.heard("Kai", i + " " + "y".repeat(300));
         rig.pulse.report("report " + i);
      }
      rig.waitUntilDue();
      AutonomyMessage message = rig.begin();
      equal(List.of("report 2", "report 3", "report 4", "report 5"), message.reports(), "the last 4 reports");
      equal(4, message.heardNearby().size(), "4 lines");
      check(message.heardNearby().get(0).startsWith("Kai: 2 y") && message.heardNearby().get(0).length() == 200,
            "200 characters each");
      rig.reply(Outcome.CALL_FAILED);
      rig.pulse.report("z".repeat(8_001));
      rig.waitUntilDue();
      message = rig.begin();
      equal(List.of("report 3", "report 4", "report 5", "The report was too long to show."), message.reports(),
            "a failed call showed nothing");
      equal(List.of(), message.heardNearby(), "heard lines are shown once");
      rig.reply(Outcome.NOTHING_STARTED);
      rig.pulse.report("a".repeat(5_000));
      rig.pulse.report("b".repeat(5_000));
      rig.waitUntilDue();
      message = rig.begin();
      equal(List.of("The report was too long to show.", "b".repeat(5_000)), message.reports(), "8,000 together");
      rig.end(rig.run("scan"), Result.DONE, null);
      equal(List.of(), rig.pulse.takeReports(), "shown reports are gone");
   }

   // ---- Fixture ----

   private static CommandNote note(String command, Result result, String text) {
      return new CommandNote(command, null, 0, result, text);
   }

   /** Plays server, conversation and body for one pulse. Everything happens after the tick with the number now. */
   private static final class Rig {
      private final AutonomyPulse pulse = new AutonomyPulse();
      private long now;
      private boolean on = true;
      private AutonomyHold external = AutonomyHold.NONE;
      private boolean foreground;
      private boolean turn;
      private boolean unquiet;

      private Rig() {
         pulse.attach(BODY, OVERWORLD);
         // On from the start. Not quiet, so the whole first wait is still to come.
         pulse.tick(now, true, AutonomyHold.NONE, false, true);
      }

      private static Rig inFlight() {
         Rig rig = new Rig();
         rig.waitUntilDue();
         rig.begin();
         return rig;
      }

      private static Rig withN(int n) {
         Rig rig = new Rig();
         for (int i = 0; i < n; i++) {
            rig.waitUntilDue();
            rig.begin();
            rig.reply(Outcome.NOTHING_STARTED);
         }
         return rig;
      }

      private void ticks(int count) {
         for (int i = 0; i < count; i++) {
            now++;
            boolean idle = !foreground && !turn;
            pulse.tick(now, on, external, idle && !unquiet && pulse.openRun() == AutonomyRun.NONE, idle);
         }
      }

      private void expectDueAfter(int count, String what) {
         for (int i = 1; i <= count; i++) {
            check(!pulse.due(now), what + ": due after " + (i - 1) + " of " + count + " ticks");
            ticks(1);
         }
         if (count == 0) {
            ticks(1);
         }
         check(pulse.due(now), what + ": not due after " + count + " ticks");
      }

      private void expectNothing(int count, String what) {
         for (int i = 0; i < count; i++) {
            ticks(1);
            check(!pulse.due(now), what + ": a message is due");
         }
      }

      private void waitUntilDue() {
         for (int i = 0; i < 20_000 && !pulse.due(now); i++) {
            ticks(1);
         }
         check(pulse.due(now), "never due");
      }

      private AutonomyMessage begin() {
         turn = true;
         return pulse.begin(now);
      }

      private int beginN() {
         begin();
         return pulse.lastMessage().n();
      }

      private void reply(Outcome outcome) {
         turn = false;
         pulse.turnEnded(outcome);
      }

      /** The accepted reply of an autonomy turn without a requester. */
      private AutonomyRun accept(String line) {
         turn = false;
         return pulse.accept(line, null, null, "A", 0, TurnKind.AUTONOMY);
      }

      private AutonomyRun run(String line) {
         AutonomyRun run = accept(line);
         check(pulse.start(run), "start " + line);
         return run;
      }

      private long request() {
         return pulse.newRequest();
      }

      /** A started command from a new turn of a player. */
      private AutonomyRun playerRun(String line) {
         pulse.playerSpoke();
         AutonomyRun run = pulse.accept(line, PLAYER, "Bob", "Bob-pays", request(), TurnKind.PLAYER);
         check(pulse.start(run), "start " + line);
         return run;
      }

      private void hold(boolean order, AutonomyRun by) {
         if (order) {
            pulse.ordered(by);
            external = AutonomyHold.ORDER;
         } else {
            pulse.stopped(by);
         }
      }

      private void end(AutonomyRun run, Result result, String text) {
         pulse.ended(run, note(run.commandLine(), result, text));
      }

      private String line(int index) {
         return pulse.log().lines(now).get(index);
      }

      private List<String> entriesOf(AutonomyRun run) {
         List<String> lines = new ArrayList<>();
         List<ActionLog.Entry> entries = pulse.log().entries();
         for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).runId() == run.id()) {
               lines.add(pulse.log().lines(now).get(i));
            }
         }
         return lines;
      }
   }

   private interface Script {
      /** Called when the reply of a message has arrived. */
      void reply(Simulation sim);
   }

   /** The same failing line every time; the third try is held back, as the guard does it. */
   private static final class SameFailure implements Script {
      private int failures;

      @Override
      public void reply(Simulation sim) {
         sim.step(() -> act(sim));
      }

      private void act(Simulation sim) {
         AutonomyRun run = sim.rig.accept("mine bedrock 1");
         if (failures == 2) {
            sim.rig.pulse.refused(run, "this failed twice with the same error");
            return;
         }
         failures++;
         check(sim.rig.pulse.start(run), "start");
         sim.rig.end(run, Result.FAILED, "can't mine bedrock");
      }
   }

   private record Event(long tick, Runnable action) {}

   /** One companion for some hours. A call takes 3 s. sent holds the tick of every request that would go out. */
   private static final class Simulation {
      private final Rig rig = new Rig();
      private final Script script;
      private final List<Long> messages = new ArrayList<>();
      private final List<Long> sent = new ArrayList<>();
      private final List<Event> events = new ArrayList<>();
      private int callTicks = CALL;
      private boolean sends = true;
      private boolean peerEveryTick;
      private AutonomyRun job = AutonomyRun.NONE;

      private Simulation(Script script) {
         this.script = script;
      }

      private void run(long ticks) {
         while (rig.now < ticks) {
            rig.ticks(1);
            if (rig.pulse.takeJobToCancel() != AutonomyRun.NONE) {
               rig.foreground = false;
               rig.end(job, Result.CANCELLED, null);
            }
            if (rig.pulse.due(rig.now)) {
               rig.begin();
               messages.add(rig.now);
               if (sends) {
                  sent.add(rig.now);
               }
               later(callTicks, () -> script.reply(this));
            }
            if (peerEveryTick) {
               lookup();
            }
            for (Event event : List.copyOf(events)) {
               if (event.tick() <= rig.now) {
                  events.remove(event);
                  event.action().run();
               }
            }
         }
      }

      private void later(int ticks, Runnable action) {
         events.add(new Event(rig.now + ticks, action));
      }

      private void reply(Outcome outcome) {
         rig.reply(outcome);
      }

      private void lookup() {
         if (rig.pulse.tryCountCall(rig.now)) {
            sent.add(rig.now);
         }
      }

      /** Call 2 of her own decision (round 5): counted like a lookup; its action follows one call later. */
      private void step(Runnable action) {
         if (!rig.pulse.tryCountCall(rig.now)) {
            rig.reply(Outcome.NOTHING_STARTED);
            return;
         }
         if (sends) sent.add(rig.now);
         later(callTicks, action);
      }

      private void paidCall(AutonomyRun run) {
         if (run.tryPaidCall()) {
            sent.add(rig.now);
         }
      }

      private void job(String line, int ticks) {
         AutonomyRun run = rig.run(line);
         if (ticks == 0) {
            rig.end(run, Result.DONE, null);
            return;
         }
         job = run;
         rig.pulse.jobInstalled(run);
         rig.foreground = true;
         if (ticks != Integer.MAX_VALUE) {
            later(ticks, () -> endJob(run));
         }
      }

      private void agentic(int planTicks, int workTicks) {
         AutonomyRun run = rig.run("agentic build a farm");
         paidCall(run);
         run.planningStarted();
         later(planTicks, () -> {
            run.planningEnded();
            rig.pulse.jobInstalled(run);
            rig.foreground = true;
            paidCall(run);
            paidCall(run);
            later(workTicks, () -> endJob(run));
         });
      }

      private void endJob(AutonomyRun run) {
         rig.foreground = false;
         rig.end(run, Result.DONE, null);
      }

      private int sentIn(int hour) {
         return (int) sent.stream().filter(tick -> tick > (long) hour * HOUR && tick <= (hour + 1L) * HOUR).count();
      }

      /** The most calls in one of the hours after the first. */
      private int laterHours() {
         int most = 0;
         for (int hour = 1; hour < 10; hour++) {
            most = Math.max(most, sentIn(hour));
         }
         return most;
      }

      private void expectHours(String name, int firstHour, int laterHours) {
         equal(firstHour, sentIn(0), name + ": first hour");
         equal(laterHours, laterHours(), name + ": later hours");
      }

      private void expectStart(int... seconds) {
         for (int i = 0; i < seconds.length; i++) {
            equal(seconds[i] * 20L, messages.get(i), "message " + (i + 1));
         }
      }

      /** At most 20 calls in any 6,000 ticks. */
      private void checkWindows() {
         for (int i = AutonomyPulse.CALL_LIMIT; i < sent.size(); i++) {
            check(sent.get(i) - sent.get(i - AutonomyPulse.CALL_LIMIT) >= AutonomyPulse.CALL_WINDOW_TICKS,
                  "21 calls within 6,000 ticks, up to tick " + sent.get(i));
         }
      }
   }

   private static void equal(Object expected, Object actual, String what) {
      if (!Objects.equals(expected, actual)) {
         throw new AssertionError(what + ": expected <" + expected + "> but was <" + actual + ">");
      }
   }

   private static void check(boolean condition, String what) {
      if (!condition) {
         throw new AssertionError(what);
      }
   }
}
