package com.player2.playerengine.autonomy;

import com.player2.playerengine.player2api.Player2APIService;
import java.util.UUID;

/** One command line from the accepted reply to its end. NONE is used where there is no run; it allows everything. */
public final class AutonomyRun {
   public static final AutonomyRun NONE =
         new AutonomyRun(null, 0L, "", null, null, null, 0L, AutonomyPulse.TurnKind.PLAYER);

   private static final ThreadLocal<AutonomyRun> CURRENT = new ThreadLocal<>();

   /** What the pulse knows about a run. Written by the pulse, under its lock. */
   enum Stage {
      ACCEPTED,
      STARTED,
      /** The pulse closed it, but its real end or a late job may still come. */
      CLOSED_BY_PULSE,
      ENDED
   }

   private final AutonomyPulse pulse;
   private final long id;
   private final String commandLine;
   private final UUID requester;
   private final String requesterName;
   private final String payerName;
   private final long request;
   private final AutonomyPulse.TurnKind kind;
   private volatile Player2APIService billedService;

   // Guarded by the lock of the pulse.
   Stage stage = Stage.ACCEPTED;
   boolean dropped;
   boolean limitHit;
   /** The reply to an autonomy message started it. A turn caused by another companion's line does not count. */
   boolean fromMessage;
   long startTick;
   /** Start or last installed job: an own endless command may go on for a limited time from here. */
   long jobTick;
   boolean planning;
   long planningTick;
   /** A job of this run was installed (round 5: a failure before that can end a stop step's hold). */
   boolean jobSeen;
   /**
    * The bounded reason of the free-time reply that started an own run, or null (owner decision 2026-12-24, playtest
    * 3). Model output, shown back to the model as data in its lastActions line; it never changes what runs.
    */
   String aim;

   AutonomyRun(AutonomyPulse pulse, long id, String commandLine, UUID requester, String requesterName,
               String payerName, long request, AutonomyPulse.TurnKind kind) {
      this.pulse = pulse;
      this.id = id;
      this.commandLine = commandLine;
      this.requester = requester;
      this.requesterName = requesterName;
      this.payerName = payerName;
      this.request = request;
      this.kind = kind;
   }

   public long id() {
      return id;
   }

   /** The pulse that opened it, or null for NONE. */
   AutonomyPulse pulse() {
      return pulse;
   }

   /** The line as it was accepted, on one line of text. */
   public String commandLine() {
      return commandLine;
   }

   public UUID requester() {
      return requester;
   }

   /** DispatchOrigin.requester() of its turn, or null. */
   public String requesterName() {
      return requesterName;
   }

   /** DispatchOrigin.username() of its turn: who its follow-ups bill. */
   public String payerName() {
      return payerName;
   }

   /**
    * The service with the billing context of the turn that accepted this run while autonomy was on. The calls inside the
    * command use it, whoever has spoken since. Null: they use the companion's current service, as without autonomy.
    */
   public Player2APIService billedService() {
      return billedService;
   }

   /** Once, right after the run was accepted. Not for NONE, which is shared. */
   public void billTo(Player2APIService captured) {
      if (pulse != null) {
         billedService = captured;
      }
   }

   /** kind() is AUTONOMY and requester() is null. */
   public boolean ownChoice() {
      return kind == AutonomyPulse.TurnKind.AUTONOMY && requester == null;
   }

   /**
    * No player is behind it: her own choice, or her answer to another companion in a player's conversation (round 7).
    * NONE, without autonomous mode, says nothing about that.
    */
   public boolean nobodyAsked() {
      return pulse != null && requester == null;
   }

   /** Nobody asked for this run while a player's work goes on: it must not take its place (round 7). */
   public boolean waitsForAPlayersWork(boolean jobInChain) {
      return nobodyAsked() && pulse.playersWorkGoesOn(this, jobInChain);
   }

   /** 0: nobody asked. */
   public long request() {
      return request;
   }

   /** A stop came after this run was opened; it starts nothing more. */
   public boolean dropped() {
      return pulse != null && pulse.isDropped(this);
   }

   /** The run whose work this thread is doing, or NONE. */
   public static AutonomyRun current() {
      AutonomyRun run = CURRENT.get();
      return run == null ? NONE : run;
   }

   /** Runs body with run as the current run, like TaskOutcomeTelemetry.dispatch. The scope never leaks. */
   public static void inScope(AutonomyRun run, Runnable body) {
      AutonomyRun outer = CURRENT.get();
      CURRENT.set(run == null ? NONE : run);
      try {
         body.run();
      } finally {
         if (outer == null) {
            CURRENT.remove();
         } else {
            CURRENT.set(outer);
         }
      }
   }

   /** body, later and on any thread, in the scope of now. */
   public static Runnable carry(Runnable body) {
      AutonomyRun run = current();
      return () -> inScope(run, body);
   }

   /** A turn caused by another companion's line is AUTONOMY. */
   public AutonomyPulse.TurnKind kind() {
      return kind;
   }

   /** Counts a call inside the command; false = do not send. */
   public boolean tryPaidCall() {
      return pulse == null || pulse.tryPaidCall(this);
   }

   public boolean limitHit() {
      return pulse != null && pulse.isLimitHit(this);
   }

   /** Server thread, in AgenticPlannerService.planAsync. */
   public void planningStarted() {
      if (pulse != null) {
         pulse.planning(this, true);
      }
   }

   /** Server thread, in the callback of planAsync. */
   public void planningEnded() {
      if (pulse != null) {
         pulse.planning(this, false);
      }
   }

   @Override
   public String toString() {
      return "run#" + id;
   }
}
