package com.player2.playerengine.autonomy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One per companion (owner + character id). Outlives a body. All methods are synchronized.
 *
 * <p>It decides when a companion may act on its own; the contract is the transition table in
 * {@code masterplan/autonomous-mode-plan.md}. Time comes in as the server tick. The lock order is conversation first,
 * then pulse: the pulse calls nothing outside this package while it holds its lock. What somebody else has to do is
 * asked for with {@link #takeJobToCancel}, {@link #takeUnreported} and {@link #finishPromptDue} after each tick.
 */
public final class AutonomyPulse {
   public enum Outcome { STARTED_AND_ENDED, NOTHING_STARTED, CALL_FAILED, BLOCKED }

   public enum Entry { SPAWNED, RUNNER_ON, SWITCHED_ON, HOLD_ENDED, JOB_ENDED, PLAYER_TURN_ENDED }

   /**
    * FOLLOW_UP: a player's request goes on without a new player message (finish prompt, next step).
    * The kind decides which calls count and what start() checks. It never decides about a hold.
    */
   public enum TurnKind { PLAYER, FOLLOW_UP, AUTONOMY }

   /** While OFF or HELD the phase does not follow the runs; they are kept beside it. */
   private enum Phase { OFF, HELD, WAITING, IN_FLIGHT, ACCEPTED, RUNNING }

   /** For the log line of a message: n and its wait, and the counted calls of the last 6,000 ticks, itself included. */
   public record MessageStats(int n, int waitTicks, int recentCalls) {}

   /** At most this many counted calls in any {@link #CALL_WINDOW_TICKS}; steps of a player's request do not wait. */
   public static final int CALL_LIMIT = 20;
   public static final int CALL_WINDOW_TICKS = 6_000;
   /** Follow-up calls with {@code lookupResult} in one message. */
   public static final int MAX_LOOKUPS = 2;
   /** So many messages may continue one request of a player. */
   public static final int MAX_REQUEST_MESSAGES = 8;
   /** The safety net: idle ticks with an open run that nobody reports as ended. */
   public static final int NO_REPORT_TICKS = 1_200;
   /** How long planning may keep the safety net still. */
   public static final int MAX_PLANNING_TICKS = 6_000;
   /** How long the companion's own endless job may go on, unless it is a follow (fish). */
   public static final int MAX_OWN_ENDLESS_TICKS = 6_000;
   /** How long a follow that the companion chose itself may go on: 2 minutes (owner decision 2026-12-24, playtest 1). */
   public static final int MAX_OWN_FOLLOW_TICKS = 2_400;
   /** How long a finish prompt is kept back after the pulse stopped being armed. */
   public static final int PROMPT_DELAY_TICKS = 40;
   public static final int MAX_REPORTS = 4;
   public static final int MAX_REPORT_CHARS = 8_000;
   public static final int MAX_HEARD = 4;
   public static final int MAX_HEARD_CHARS = 200;

   static final String REPORT_TOO_LONG = "The report was too long to show.";
   static final String LIMIT_REASON = "the limit for Player2 calls is reached for now";
   /** By n, the number of answers in a row that started nothing; the last one also for every larger n. */
   private static final int[] WAIT_TICKS = {40, 600, 1_200, 2_400, 4_800, 6_000};
   private static final int CUT_OFF_WAIT_TICKS = WAIT_TICKS[1];
   private static final int MAX_COMMAND_CHARS = 256;

   private final ActionLog log = new ActionLog();
   private final Deque<Long> calls = new ArrayDeque<>();
   private final List<String> reports = new ArrayList<>();
   private final List<String> heard = new ArrayList<>();
   private long lastTick;

   // Body and switch.
   private Object body;
   private String lastDimension;
   /** Spawned before its body was bound. */
   private boolean spawned;
   private boolean on;

   // Holds. external is SETUP, INACTIVE or NONE: an order is kept apart, because SETUP and INACTIVE hide it.
   private AutonomyHold external = AutonomyHold.NONE;
   private boolean stopHold;
   private long stopRequest;
   private boolean orderHold;
   private long orderRequest;
   /** STOPPED, ORDER or SETUP applied since the pulse was last armed, so its next arming is an entry. */
   private boolean holdToEnd;

   // The wait.
   private int n;
   private int waitLeft = WAIT_TICKS[0];
   private boolean quiet;

   // The message in flight.
   private boolean inFlight;
   private int inFlightIdleTicks;
   private List<String> shownReports = List.of();
   private MessageStats lastMessage = new MessageStats(0, WAIT_TICKS[0], 0);

   // Runs: every one that is not over, oldest first, and the one whose end leads to the next message.
   private final List<AutonomyRun> runs = new ArrayList<>();
   private AutonomyRun open;
   private long lastRunId;
   private int unreportedIdleTicks;
   /** A stop drops by number, so also a run that was closed before and whose late plan is still to come. */
   private long droppedUpTo;
   private AutonomyRun stopRun = AutonomyRun.NONE;
   private AutonomyRun jobToCancel = AutonomyRun.NONE;
   private AutonomyRun unreported = AutonomyRun.NONE;

   // A player's request that goes on.
   private long lastRequest;
   private AutonomyRun continued;
   private long countedRequest = -1L;
   private int requestMessages;
   /** A player's command ended while armed, and the model was not told yet. */
   private boolean untold;
   private int untoldUnarmedTicks;
   private boolean promptDue;

   // ---- Body, switch and holds ----

   /** Replaces an older body; another dimension is an entry. */
   public synchronized void attach(Object body, String dimension) {
      Objects.requireNonNull(body, "body");
      if (this.body != null && this.body != body) {
         bodyGone();
      }
      this.body = body;
      if (spawned || !Objects.equals(lastDimension, dimension)) {
         waitLeft = WAIT_TICKS[0];
      }
      spawned = false;
      lastDimension = dimension;
      holdsChanged();
   }

   /** Ignored if another body is attached. */
   public synchronized void detach(Object body) {
      if (body != null && this.body == body) {
         bodyGone();
      }
   }

   private long authorityRevision;

   /** Changes that retire a reply or a pending resume, including stop/order replacement. */
   public synchronized long authorityRevision() { return authorityRevision; }

   private void bodyGone() {
      authorityRevision++;
      body = null;
      quiet = false;
      if (inFlight || !runs.isEmpty()) {
         waitLeft = CUT_OFF_WAIT_TICKS;
      }
      inFlight = false;
      dropUnstartedAutonomyRuns(AutonomyRun.NONE);
      for (AutonomyRun run : List.copyOf(runs)) {
         closeByPulse(run, CommandNote.Result.CANCELLED, null);
      }
   }

   /**
    * Wait 40 ticks; n = 0 only for the last two. JOB_ENDED is for a foreground job without a run: with an open run the
    * end of that run counts, and the call is ignored. PLAYER_TURN_ENDED is for a player's turn that started nothing.
    */
   public synchronized void enter(Entry entry) {
      switch (entry) {
         case JOB_ENDED, PLAYER_TURN_ENDED -> {
            if (open == null && body != null && outcomesCount()) {
               n = 0;
               waitLeft = WAIT_TICKS[0];
            }
         }
         case SPAWNED -> {
            // Bound already: used at once. With work still open, that work belongs to the body before.
            spawned = body == null || open != null || inFlight;
            waitLeft = WAIT_TICKS[0];
         }
         case RUNNER_ON, SWITCHED_ON, HOLD_ENDED -> waitLeft = WAIT_TICKS[0];
      }
   }

   /** external is ORDER, SETUP, INACTIVE or NONE; the pulse adds STOPPED itself. */
   public synchronized void tick(long serverTick, boolean effectiveOn, AutonomyHold external, boolean quiet,
                                 boolean idle) {
      lastTick = serverTick;
      if (effectiveOn && !on) {
         on = true;
         waitLeft = WAIT_TICKS[0];
      } else if (!effectiveOn) {
         switchedOff();
      }
      switch (external) {
         case NONE -> {
            this.external = AutonomyHold.NONE;
            orderHold = false;
         }
         case ORDER -> {
            this.external = AutonomyHold.NONE;
            if (!orderHold && on) {
               orderHold = true;
               orderRequest = 0L;
               orderBegan(AutonomyRun.NONE);
            }
         }
         case SETUP, INACTIVE -> this.external = external;
         case STOPPED -> throw new IllegalArgumentException("STOPPED is kept by the pulse");
      }
      holdsChanged();
      this.quiet = quiet && open == null && !inFlight;
      superviseOpenWork(idle);
      if (this.quiet && armed() && waitLeft > 0) {
         waitLeft--;
      }
      if (!untold || armed()) {
         untoldUnarmedTicks = 0;
      } else if (++untoldUnarmedTicks >= PROMPT_DELAY_TICKS) {
         forgetRequest();
         promptDue = true;
      }
   }

   /**
    * The effective value is off now. A tick does the same; call it to close the gap until then, and when this pulse is
    * removed. Accepted commands of autonomy turns are dropped, running ones go on.
    */
   public synchronized void switchedOff() {
      if (!on) {
         return;
      }
      on = false;
      authorityRevision++;
      inFlight = false;
      stopHold = false;
      orderHold = false;
      holdToEnd = false;
      dropUnstartedAutonomyRuns(AutonomyRun.NONE);
   }

   public synchronized boolean armed() {
      return on && hold() == AutonomyHold.NONE;
   }

   /** Why the pulse is not armed although autonomy is on. The player's own stop or order goes before the others. */
   public synchronized AutonomyHold hold() {
      if (!on) {
         return AutonomyHold.NONE;
      }
      if (stopHold) {
         return AutonomyHold.STOPPED;
      }
      if (orderHold) {
         return AutonomyHold.ORDER;
      }
      return external == AutonomyHold.NONE && body == null ? AutonomyHold.INACTIVE : external;
   }

   /** A player's stop applies; the runner stays off until it ends. */
   public synchronized boolean stopHeld() {
      return on && stopHold;
   }

   /** Autonomy on: starts the STOPPED hold and drops all runs opened before, except by. NONE takes a new request. */
   public synchronized void stopped(AutonomyRun by) {
      if (!on) {
         return;
      }
      authorityRevision++;
      long request = by == AutonomyRun.NONE ? newRequest() : by.request();
      stopRequest = stopHold ? Math.max(stopRequest, request) : request;
      stopHold = true;
      orderHold = false;
      for (AutonomyRun run : List.copyOf(runs)) {
         if (run != by) {
            drop(run);
         }
      }
      droppedUpTo = lastRunId;
      stopRun = by;
      inFlight = false;
      quiet = false;
      forgetRequest();
      holdsChanged();
   }

   /** Ends the STOPPED hold. */
   public synchronized void resumed() {
      stopHold = false;
      holdsChanged();
   }

   /**
    * The ORDER hold now belongs to the request of by. Any job the companion chose itself makes way for the order
    * (owner decision 2026-12-24, playtest 3), see {@link #takeJobToCancel}.
    */
   public synchronized void ordered(AutonomyRun by) {
      authorityRevision++;
      orderRequest = orderHold ? Math.max(orderRequest, by.request()) : by.request();
      orderHold = true;
      stopHold = false;
      orderBegan(by);
      holdsChanged();
   }

   private void orderBegan(AutonomyRun by) {
      quiet = false;
      forgetRequest();
      dropUnstartedAutonomyRuns(by);
      // Owner decision 2026-12-24 (playtest 3): an order cuts off any job the companion chose itself, not only an
      // endless one, and a plan of its own that is still being made. Dropped, so a late plan or a later part of its
      // line starts nothing more.
      for (AutonomyRun run : List.copyOf(runs)) {
         if (run != by && ownJob(run)) {
            if (run == open && !run.planning) {
               jobToCancel = run; // a plan being made has no job yet; dropped, it gets none
            }
            drop(run);
         }
      }
   }

   /** A job the companion chose itself (no requester) that has begun. */
   private static boolean ownJob(AutonomyRun run) {
      return run.ownChoice() && run.stage == AutonomyRun.Stage.STARTED;
   }

   /**
    * The job of run is in the chain: run is the open one now. Returns the hold that this ends, else NONE.
    * AutonomyRun.NONE changes nothing.
    */
   public synchronized AutonomyHold jobInstalled(AutonomyRun run) {
      if (!mine(run) || isDropped(run)) {
         return AutonomyHold.NONE;
      }
      jobToCancel = AutonomyRun.NONE;
      // A plan that is still to come, or a command that is still to start, keeps its run: it has no job to replace.
      if (open != null && open != run && open.stage == AutonomyRun.Stage.STARTED && !open.planning) {
         closeByPulse(open, CommandNote.Result.REPLACED, null);
      }
      // After its reported end a run is not opened again: nobody would close it.
      if (run.stage != AutonomyRun.Stage.ENDED) {
         if (!runs.contains(run)) {
            runs.add(run);
         }
         run.stage = AutonomyRun.Stage.STARTED;
         run.jobTick = lastTick;
         setOpen(run);
      }
      AutonomyHold ended = AutonomyHold.NONE;
      if (on && stopHold && run.request() > stopRequest) {
         stopHold = false;
         ended = AutonomyHold.STOPPED;
      }
      if (on && orderHold && run.request() > orderRequest) {
         orderHold = false;
         ended = AutonomyHold.ORDER;
      }
      holdsChanged();
      return ended;
   }

   private void holdsChanged() {
      if (on && (stopHold || orderHold || external == AutonomyHold.SETUP)) {
         holdToEnd = true;
      } else if (holdToEnd && armed()) {
         holdToEnd = false;
         waitLeft = WAIT_TICKS[0];
      }
   }

   /** An entry or an outcome during these holds has no effect: their end is the entry. INACTIVE has no such end. */
   private boolean outcomesCount() {
      return on && !stopHold && !orderHold && external != AutonomyHold.SETUP;
   }

   // ---- The message ----

   private Phase phase() {
      if (!on) {
         return Phase.OFF;
      }
      if (hold() != AutonomyHold.NONE) {
         return Phase.HELD;
      }
      if (open != null) {
         return open.stage == AutonomyRun.Stage.ACCEPTED ? Phase.ACCEPTED : Phase.RUNNING;
      }
      return inFlight ? Phase.IN_FLIGHT : Phase.WAITING;
   }

   /** Wait over, quiet, call limit (not for a player's step). Quiet is that of the last tick. */
   public synchronized boolean due(long serverTick) {
      return phase() == Phase.WAITING && quiet && waitLeft <= 0 && (continued != null || callAllowed(serverTick));
   }

   /** Read-only scheduling origin; begin remains the only consumer of a continued request. */
   public synchronized AutonomyRun continuation() {
      return continued == null ? AutonomyRun.NONE : continued;
   }

   /** Read-only duration for the canonical terminal note. Time is owned by this pulse. */
   public synchronized long ranTicks(AutonomyRun run) {
      return mine(run) && run.stage == AutonomyRun.Stage.STARTED ? Math.max(0L, lastTick - run.startTick) : 0L;
   }

   /** WAITING -> IN_FLIGHT, counts one call. Throws if no message is {@link #due}. */
   public synchronized AutonomyMessage begin(long serverTick) {
      if (!due(serverTick)) {
         throw new IllegalStateException("no autonomy message is due");
      }
      countCall(serverTick);
      lastMessage = new MessageStats(n, WAIT_TICKS[n], calls.size());
      AutonomyRun request = continued;
      if (request != null) {
         requestMessages++;
      }
      forgetRequest();
      inFlight = true;
      inFlightIdleTicks = 0;
      quiet = false;
      spawned = false;
      // If the outcome never arrives, the next message does not follow at once.
      waitLeft = CUT_OFF_WAIT_TICKS;
      shownReports = List.copyOf(reports);
      List<ActionLog.Entry> actions = log.entries();
      String lastCommand = actions.isEmpty() ? null : actions.get(0).note().command();
      return new AutonomyMessage(request == null ? null : request.requester(),
            request == null ? null : request.requesterName(), request == null ? null : request.payerName(),
            request == null ? 0L : request.request(), lastCommand, log.lines(serverTick), boundedReports(),
            takeHeard());
   }

   /** Of the last {@link #begin}. */
   public synchronized MessageStats lastMessage() {
      return lastMessage;
   }

   /** A turn without a run. Only for the turn of an autonomy message; any other turn changes nothing here. */
   public synchronized void turnEnded(Outcome outcome) {
      if (!inFlight) {
         return;
      }
      inFlight = false;
      switch (outcome) {
         case STARTED_AND_ENDED -> n = 0;
         case NOTHING_STARTED -> {
            reportsWereRead();
            n = Math.min(n + 1, WAIT_TICKS.length - 1);
         }
         case CALL_FAILED -> n = Math.min(n + 1, WAIT_TICKS.length - 1);
         case BLOCKED -> n = WAIT_TICKS.length - 1;
      }
      waitLeft = WAIT_TICKS[n];
   }

   /** A player's message reached the companion. An autonomy call in flight does not count any more. */
   public synchronized void playerSpoke() {
      n = 0;
      waitLeft = WAIT_TICKS[0];
      inFlight = false;
      quiet = false;
      forgetRequest();
   }

   /**
    * A player left the choice to the companion (reply field autonomy "resume", no command) while nothing holds it: the
    * quiet backoff starts again and the next own decision follows after the first wait (heartbeat round 1). Does
    * nothing while not armed; the end of a hold is an entry by itself.
    */
   public synchronized void freeTimeGiven() {
      if (armed()) {
         n = 0;
         waitLeft = WAIT_TICKS[0];
      }
   }

   // ---- Calls ----

   /** A lookup, or a turn caused by another companion. At the limit it says no and counts nothing. */
   public synchronized boolean tryCountCall(long serverTick) {
      if (!callAllowed(serverTick)) {
         return false;
      }
      countCall(serverTick);
      return true;
   }

   private boolean callAllowed(long serverTick) {
      while (!calls.isEmpty() && serverTick - calls.peekFirst() >= CALL_WINDOW_TICKS) {
         calls.removeFirst();
      }
      return calls.size() < CALL_LIMIT;
   }

   private void countCall(long serverTick) {
      callAllowed(serverTick);
      calls.addLast(serverTick);
   }

   synchronized boolean tryPaidCall(AutonomyRun run) {
      if (run.kind() != TurnKind.AUTONOMY) {
         return true;
      }
      if (run.requester() != null) {
         countCall(lastTick);
         return true;
      }
      if (tryCountCall(lastTick)) {
         return true;
      }
      run.limitHit = true;
      return false;
   }

   synchronized boolean isLimitHit(AutonomyRun run) {
      return run.limitHit;
   }

   // ---- Runs ----

   /** 1, 2, ...: a player's turn begins, or the owner's stop phrase. */
   public synchronized long newRequest() {
      return ++lastRequest;
   }

   /**
    * Opens a run before the chat line and the command go out, in every phase. Armed: -> ACCEPTED.
    * requesterName and payerName are DispatchOrigin.requester() and username() of the turn that accepted it.
    */
   public synchronized AutonomyRun accept(String commandLine, UUID requester, String requesterName,
                                          String payerName, long request, TurnKind kind) {
      AutonomyRun run = new AutonomyRun(this, ++lastRunId, ActionLog.oneLine(commandLine), requester, requesterName,
            payerName, request, kind);
      if (kind == TurnKind.AUTONOMY) {
         if (inFlight) {
            inFlight = false;
            run.fromMessage = true;
            reportsWereRead();
         }
         if (!on || stopHold || orderHold || body == null) {
            drop(run);
            return run;
         }
      }
      quiet = false;
      runs.add(run);
      if (open == null) {
         setOpen(run);
      }
      return run;
   }

   /**
    * The reason of the free-time reply that started run, kept for its lastActions line (owner decision 2026-12-24,
    * playtest 3). Only for the companion's own runs; a player's run or a step of a player's request keeps none.
    */
   public synchronized void aim(AutonomyRun run, String reason) {
      if (mine(run) && run.ownChoice()) {
         run.aim = ActionLog.aim(reason);
      }
   }

   /** Right before the command runs; false = drop it. -> RUNNING. */
   public synchronized boolean start(AutonomyRun run) {
      if (!mine(run)) {
         return true;
      }
      if (isDropped(run) || run.stage == AutonomyRun.Stage.STARTED || run.stage == AutonomyRun.Stage.ENDED) {
         return false;
      }
      if (run.stage == AutonomyRun.Stage.CLOSED_BY_PULSE) {
         if (run.kind() == TurnKind.AUTONOMY) {
            return false;
         }
         // Only a stop keeps a player's command from running, a body that is gone does not.
         runs.add(run);
         if (open == null) {
            setOpen(run);
         }
      }
      run.stage = AutonomyRun.Stage.STARTED;
      run.startTick = lastTick;
      run.jobTick = lastTick;
      record(run, CommandNote.Result.RUNNING, null);
      return true;
   }

   /** No part of the command ran, also if an unknown command showed only right after {@link #start}. */
   public synchronized void refused(AutonomyRun run, String reason) {
      if (!mine(run) || isDropped(run) || !runs.contains(run)) {
         return;
      }
      boolean wasOpen = open == run;
      remove(run, AutonomyRun.Stage.ENDED);
      record(run, CommandNote.Result.REFUSED, reason);
      if (wasOpen || run.fromMessage) {
         startedNothing(run);
      }
   }

   /**
    * The end that the command reported. For a DONE note "but: ..." or "result: ..."; for FAILED the bounded reason,
    * or nothing if the recovery system reported it. Only the end of the open run leads to a message. Report it
    * through {@link AutonomyService#ended}.
    */
   synchronized void ended(AutonomyRun run, CommandNote note) {
      if (!mine(run) || isDropped(run)) {
         return;
      }
      boolean started = run.stage == AutonomyRun.Stage.STARTED;
      boolean wasOpen = open == run;
      remove(run, AutonomyRun.Stage.ENDED);
      boolean limit = run.limitHit && note.result() == CommandNote.Result.FAILED;
      record(run, limit
            ? new CommandNote(note.command(), note.requester(), note.ranTicks(), note.result(), LIMIT_REASON) : note);
      if (!wasOpen) {
         return;
      }
      if (started && !AutonomyCommands.startsNothing(run.commandLine())) {
         workEnded(run);
      } else {
         startedNothing(run);
      }
   }

   /** The open run, or AutonomyRun.NONE. */
   public synchronized AutonomyRun openRun() {
      return open == null ? AutonomyRun.NONE : open;
   }

   /**
    * The companion's own job that has to be cancelled now with {@code UserTaskChain.cancel}, or NONE: an endless one at
    * its time limit, or any own job when an order comes. Each one is returned once. Ask right after {@link #tick} and
    * {@link #ordered}. Its run is closed already (dropped, for an order), so the end that the cancel reports only
    * reaches the log.
    */
   public synchronized AutonomyRun takeJobToCancel() {
      AutonomyRun run = jobToCancel;
      jobToCancel = AutonomyRun.NONE;
      return run;
   }

   /** The run that the last ticks closed because nobody reported its end, or NONE; a failure for the guard. */
   public synchronized AutonomyRun takeUnreported() {
      AutonomyRun run = unreported;
      unreported = AutonomyRun.NONE;
      return run;
   }

   synchronized boolean isDropped(AutonomyRun run) {
      return run.dropped || run.id() <= droppedUpTo && run != stopRun;
   }

   synchronized void planning(AutonomyRun run, boolean started) {
      run.planning = started;
      run.planningTick = lastTick;
   }

   private boolean mine(AutonomyRun run) {
      return run != null && run.pulse() == this;
   }

   /** The safety net, and the end of the companion's own endless job. */
   private void superviseOpenWork(boolean idle) {
      if (open == null) {
         // Beside the plan: an outcome of the call that never arrives must not stop the pulse for good.
         if (inFlight && idle && ++inFlightIdleTicks >= NO_REPORT_TICKS) {
            turnEnded(Outcome.CALL_FAILED);
         }
         return;
      }
      AutonomyRun run = open;
      if (ownEndless(run) && lastTick - run.jobTick >= ownEndlessTicks(run)) {
         cancelOpenJob();
         workEnded(run);
      } else if (!idle) {
         unreportedIdleTicks = 0;
      } else if (!(run.planning && lastTick - run.planningTick <= MAX_PLANNING_TICKS)
            && ++unreportedIdleTicks >= NO_REPORT_TICKS) {
         closeByPulse(run, CommandNote.Result.NO_REPORT, null);
         unreported = run;
         workEnded(run);
      }
   }

   private static boolean ownEndless(AutonomyRun run) {
      return run.ownChoice() && run.stage == AutonomyRun.Stage.STARTED && AutonomyCommands.endless(run.commandLine());
   }

   /** A follow it chose itself ends sooner than its other endless jobs; the first endless command keeps a line going. */
   static int ownEndlessTicks(AutonomyRun run) {
      return "follow".equals(AutonomyCommands.firstEndless(run.commandLine()))
            ? MAX_OWN_FOLLOW_TICKS : MAX_OWN_ENDLESS_TICKS;
   }

   private void cancelOpenJob() {
      jobToCancel = open;
      closeByPulse(open, CommandNote.Result.CANCELLED, null);
   }

   /** STARTED_AND_ENDED. */
   private void workEnded(AutonomyRun run) {
      if (!outcomesCount()) {
         return;
      }
      n = 0;
      waitLeft = WAIT_TICKS[0];
      if (!armed()) {
         return;
      }
      if (run.requester() != null) {
         continueRequest(run);
      } else if (!untold) {
         continued = null;
      }
   }

   /** A run whose command never began, or that was only a gesture or idle. */
   private void startedNothing(AutonomyRun run) {
      if (run.fromMessage) {
         n = Math.min(n + 1, WAIT_TICKS.length - 1);
         waitLeft = WAIT_TICKS[n];
      } else if (run.kind() == TurnKind.PLAYER) {
         enter(Entry.PLAYER_TURN_ENDED);
      }
   }

   private void setOpen(AutonomyRun run) {
      open = run;
      unreportedIdleTicks = 0;
   }

   /** Takes a run out. If it was the open one, the newest other run that began is open now, else the newest. */
   private void remove(AutonomyRun run, AutonomyRun.Stage stage) {
      runs.remove(run);
      run.stage = stage;
      if (open == run) {
         AutonomyRun next = null;
         for (AutonomyRun other : runs) {
            if (next == null || other.stage == AutonomyRun.Stage.STARTED
                  || next.stage != AutonomyRun.Stage.STARTED) {
               next = other;
            }
         }
         setOpen(next);
      }
   }

   private void closeByPulse(AutonomyRun run, CommandNote.Result result, String note) {
      remove(run, AutonomyRun.Stage.CLOSED_BY_PULSE);
      record(run, result, note);
   }

   private void drop(AutonomyRun run) {
      String note = run.stage == AutonomyRun.Stage.ACCEPTED ? ActionLog.BEFORE_START : null;
      run.dropped = true;
      closeByPulse(run, CommandNote.Result.CANCELLED, note);
   }

   private void dropUnstartedAutonomyRuns(AutonomyRun except) {
      for (AutonomyRun run : List.copyOf(runs)) {
         if (run != except && run.kind() == TurnKind.AUTONOMY && run.stage == AutonomyRun.Stage.ACCEPTED) {
            drop(run);
         }
      }
   }

   private void record(AutonomyRun run, CommandNote.Result result, String note) {
      long ranTicks = run.startTick == 0L ? 0L : lastTick - run.startTick;
      record(run, new CommandNote(ActionLog.cut(run.commandLine(), MAX_COMMAND_CHARS), run.requester(), ranTicks,
            result, note));
   }

   private void record(AutonomyRun run, CommandNote note) {
      if (!AutonomyCommands.onlyGestures(run.commandLine())) {
         log.record(run.id(), note, lastTick, run.aim);
      }
   }

   // ---- A player's request that goes on ----

   /**
    * True once: a player's command ended while armed, the pulse is not armed any more since 40 ticks, and no message
    * told the model. The ordinary finish prompt has to do it. See "Finish of a command" in the plan.
    */
   public synchronized boolean finishPromptDue() {
      boolean due = promptDue;
      promptDue = false;
      return due;
   }

   /** The ordinary finish prompt of run was taken out of the queue, because the pulse is armed: a message tells it. */
   public synchronized void promptWithdrawn(AutonomyRun run) {
      if (mine(run) && !isDropped(run) && run.requester() != null) {
         continueRequest(run);
      }
   }

   private void continueRequest(AutonomyRun run) {
      if (run.request() != countedRequest) {
         countedRequest = run.request();
         requestMessages = 0;
      }
      continued = requestMessages < MAX_REQUEST_MESSAGES ? run : null;
      untold = true;
   }

   /** The message goes out, or the player has just spoken: nothing is left to tell and nothing goes on by itself. */
   private void forgetRequest() {
      continued = null;
      untold = false;
      promptDue = false;
   }

   // ---- Notes for the model ----

   /** The entries behind {@code lastActions}. */
   public ActionLog log() {
      return log;
   }

   /** A command's note for the model. */
   public synchronized void report(String text) {
      if (text == null || text.isBlank()) {
         return;
      }
      reports.add(text.length() > MAX_REPORT_CHARS ? REPORT_TOO_LONG : text);
      if (reports.size() > MAX_REPORTS) {
         reports.remove(0);
      }
   }

   /** The reports that no message has shown, for an ordinary turn that takes over. They are removed here. */
   public synchronized List<String> takeReports() {
      List<String> taken = boundedReports();
      reports.clear();
      return taken;
   }

   /** Newest reports first in line for the room; one that does not fit is replaced by a fixed line. */
   private List<String> boundedReports() {
      List<String> bounded = new ArrayList<>(reports);
      int room = MAX_REPORT_CHARS;
      for (int i = bounded.size() - 1; i >= 0; i--) {
         if (bounded.get(i).length() > room - i * REPORT_TOO_LONG.length()) {
            bounded.set(i, REPORT_TOO_LONG);
         }
         room -= bounded.get(i).length();
      }
      return List.copyOf(bounded);
   }

   /** A message whose call failed showed nothing, so its reports stay for the next one. */
   private void reportsWereRead() {
      shownReports.forEach(reports::remove);
      shownReports = List.of();
   }

   public synchronized void heard(String speaker, String line) {
      heard.add(boundedHeardLine(speaker, line));
      if (heard.size() > MAX_HEARD) {
         heard.remove(0);
      }
   }

   /** Shared bound for buffered and directly admitted peer lines. */
   public static String boundedHeardLine(String speaker, String line) {
      return ActionLog.cut(ActionLog.oneLine(speaker + ": " + line), MAX_HEARD_CHARS);
   }

   /** {@code heardNearby} for the next turn of any kind; it is shown once. An autonomy message takes it by itself. */
   public synchronized List<String> takeHeard() {
      List<String> taken = List.copyOf(heard);
      heard.clear();
      return taken;
   }
}
