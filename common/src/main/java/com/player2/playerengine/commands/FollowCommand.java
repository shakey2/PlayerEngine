package com.player2.playerengine.commands;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.autonomy.AutonomyRun;
import com.player2.playerengine.commands.base.Arg;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.executor.RollbackPolicy;
import com.player2.playerengine.executor.StepState;
import com.player2.playerengine.executor.StopReason;
import com.player2.playerengine.executor.TaskStepExecutorAdapter;
import com.player2.playerengine.state.CompanionDefaultState;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;
import com.player2.playerengine.util.helpers.CompanionIds;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class FollowCommand extends Command {
   enum FollowIntent {
      PERSIST_OWNER,
      TRANSIENT_NON_OWNER,
      REJECT_MISSING_OWNER_IDENTITY
   }

   private static final int MAX_LISTED = 8;
   private static final int MAX_NAME_CHARS = 40;

   public FollowCommand() throws CommandException {
      super(
         "follow", "Follow the owner, or transiently another player (name) or companion (npc:id)",
         new Arg<>(String.class, "username", null, 0)
      );
   }

   @Override
   protected void call(PlayerEngineController mod, ArgParser parser) throws CommandException {
      String username = parser.get(String.class);
      if (mod.isAutonomyOn() && AutonomyRun.current().waitsForAPlayersWork(mod.getUserTaskChain().hasActiveJob())) {
         // Round 7: "stay close to him" from another companion must not end the mining a player asked for, nor her
         // "follow" after a revival the player's order to follow, which goes on by itself.
         this.finishWithError("a player's job or order still counts, and it comes first; you go on with it by yourself");
         return;
      }
      if (CompanionIds.isId(username)) {
         followSomebody(mod, username); // whoever owns her, and whether that owner is known or not
         return;
      }
      String ownerName = mod.getStableOwnerName().orElse(null);
      switch (classifyFollowIntent(username, ownerName)) {
         case PERSIST_OWNER -> {
            if (AutonomyRun.current().nobodyAsked() && mod.isAutonomyOn()) {
               // Nobody asked: following the owner is one job like following anybody else, not an order. A line of
               // another companion is no player's word either (round 7).
               if (ownerName == null || ownerName.isBlank()) {
                  SetDefaultStateCommand.rejectUnavailableOwner(mod, this::finishWithError);
                  return;
               }
               if (mod.getEntityTracker().getPlayerMostRecentPosition(ownerName).isEmpty()) {
                  // Never seen in this dimension: she would only stand and wait for them.
                  this.finishWithError("you have not seen " + ownerName + " around here. Here now: " + whoIsHere(mod));
                  return;
               }
               followAsJob(mod, ownerName);
               return;
            }
            SetDefaultStateCommand.applyTransition(mod, CompanionDefaultState.FOLLOW_OWNER,
                  "model.follow_owner", this::finishWithInfo, this::finishWithNote,
                  this::finishWithError);
            return;
         }
         case REJECT_MISSING_OWNER_IDENTITY -> {
            SetDefaultStateCommand.rejectUnavailableOwner(mod, this::finishWithError);
            return;
         }
         case TRANSIENT_NON_OWNER -> {
            followSomebody(mod, username);
         }
      }
   }

   /**
    * Round 7: an id means one companion; a name means the player who has it, else the companion. Nobody of that name
    * is a failure that names who is here: before, she stood still without an end and said that she was on her way.
    */
   private void followSomebody(PlayerEngineController mod, String target) {
      if (mod.getEntityTracker().isPlayerLoaded(target)) {
         followAsJob(mod, target);
         return;
      }
      List<PlayerEngineController> found = CompanionIds.find(mod, target);
      if (found.isEmpty() && mod.getEntityTracker().getPlayerMostRecentPosition(target).isPresent()) {
         followAsJob(mod, target); // to where she last saw that player, as before
         return;
      }
      if (found.isEmpty()) {
         this.finishWithError("nobody called \"" + bounded(target) + "\" is here. Here now: "
               + whoIsHere(mod));
         return;
      }
      if (found.size() > 1) {
         this.finishWithError("more than one companion is called \"" + bounded(target)
               + "\"; follow one of them by its id: " + labels(found));
         return;
      }
      PlayerEngineController leader = found.get(0);
      if (AutonomyRun.current().nobodyAsked() && followsBack(mod, leader)) {
         this.finishWithError(CompanionIds.label(leader) + " already follows you, so both of you would only stand "
               + "still. Lead the way or do something else");
         return;
      }
      UUID body = leader.getEntity().getUUID();
      followAsJob(mod, CompanionIds.idOf(body), new FollowPlayerTask(body, CompanionIds.label(leader)));
   }

   /** The leader follows her already, directly or through other companions. */
   private static boolean followsBack(PlayerEngineController mod, PlayerEngineController leader) {
      UUID self = mod.getEntity().getUUID();
      for (int i = 0; leader != null && i < MAX_LISTED; i++) {
         UUID next = leader.getUserTaskChain().getCurrentTask() instanceof FollowPlayerTask follow
               && !follow.stopped() ? follow.followedCompanion() : null;
         if (self.equals(next)) {
            return true;
         }
         leader = next == null ? null : PlayerEngineController.staticControllers.get(next);
      }
      return false;
   }

   private static String whoIsHere(PlayerEngineController mod) {
      List<String> here = new ArrayList<>();
      mod.getEntityTracker().getAllLoadedPlayerUsernames().stream().sorted().limit(MAX_LISTED)
            .forEach(name -> here.add(name + " (player)"));
      String companions = labels(CompanionIds.others(mod));
      if (!companions.isEmpty()) {
         here.add(companions);
      }
      return here.isEmpty() ? "nobody" : String.join(", ", here);
   }

   private static String labels(List<PlayerEngineController> companions) {
      return String.join(", ", companions.stream().limit(MAX_LISTED).map(CompanionIds::label).toList());
   }

   private static String bounded(String name) {
      return name.length() <= MAX_NAME_CHARS ? name : name.substring(0, MAX_NAME_CHARS) + "...";
   }

   private void followAsJob(PlayerEngineController mod, String username) {
      followAsJob(mod, username, new FollowPlayerTask(username));
   }

   private void followAsJob(PlayerEngineController mod, String who, FollowPlayerTask follow) {
      mod.runUserTaskTracked(
         "follow_player-" + who, "follow_player",
         follow, RollbackPolicy.NONE,
         () -> {
            // If the follow ended because the followed player vanished (died / disconnected /
            // changed dimension), give the model a truthful, actionable reason via the note path so
            // it does not read this as a clean success and blindly re-issue follow into an instant
            // repeat failure. Any other terminal state keeps the plain clean-finish route.
            if (mod.getStepExecutorAdapter() instanceof TaskStepExecutorAdapter adapter
                  && adapter.getLastCompletedExecution()
                        .map(e -> e.getState() == StepState.FAILED
                              && e.getLastLogEntry().contains(StopReason.FOLLOWED_TARGET_GONE.name()))
                        .orElse(false)) {
               this.finishWithNote(follow.followedCompanion() != null
                     ? "the followed companion is not here any more, so following stopped"
                     : "the followed player died or disconnected, so following stopped — do not retry "
                     + "follow until they confirm they are back");
               return;
            }
            // If the follow was preempted by a survival-critical auto-eat / food-gathering task, this is
            // a benign pause, not a failure. Tell the model the truthful reason so it can re-issue follow
            // rather than reading a silent clean-finish. (No auto-resume: relies on the model re-issuing.)
            if (mod.getStepExecutorAdapter() instanceof TaskStepExecutorAdapter adapter
                  && adapter.getLastCompletedExecution()
                        .map(e -> e.getState() == StepState.FAILED
                              && e.getLastLogEntry().contains(StopReason.CANCELLED_SUPERSEDED_BY_SURVIVAL.name()))
                        .orElse(false)) {
               this.finishWithNote(
                     "following paused because I had to stop and eat to survive — say follow again if "
                     + "you want me to keep following");
               return;
            }
            this.finish();
         }
      );
   }

   static FollowIntent classifyFollowIntent(String username, String exactOwnerName) {
      if (username == null || username.isBlank()) {
         return FollowIntent.PERSIST_OWNER;
      }
      if (exactOwnerName == null || exactOwnerName.isBlank()) {
         return FollowIntent.REJECT_MISSING_OWNER_IDENTITY;
      }
      return username.equals(exactOwnerName)
            ? FollowIntent.PERSIST_OWNER
            : FollowIntent.TRANSIENT_NON_OWNER;
   }
}
