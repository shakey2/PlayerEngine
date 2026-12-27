package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.util.Debug;
import com.player2.playerengine.control.InputControls;
import com.player2.playerengine.tasks.base.ITaskRequiresGrounded;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.helpers.WorldHelper;
import com.player2.playerengine.util.progresscheck.MovementProgressChecker;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.utils.input.Input;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.FlowerBlock;

public abstract class CustomBaritoneGoalTask extends Task implements ITaskRequiresGrounded {
   private final Task wanderTask = new TimeoutWanderTask(5.0F, true);
   private final MovementProgressChecker stuckCheck = new MovementProgressChecker();
   private final boolean wander;
   protected MovementProgressChecker checker = new MovementProgressChecker();
   protected Goal cachedGoal = null;
   Block[] annoyingBlocks = new Block[]{
      Blocks.VINE,
      Blocks.NETHER_SPROUTS,
      Blocks.CAVE_VINES,
      Blocks.CAVE_VINES_PLANT,
      Blocks.TWISTING_VINES,
      Blocks.TWISTING_VINES_PLANT,
      Blocks.WEEPING_VINES_PLANT,
      Blocks.LADDER,
      Blocks.BIG_DRIPLEAF,
      Blocks.BIG_DRIPLEAF_STEM,
      Blocks.SMALL_DRIPLEAF,
      Blocks.TALL_GRASS,
      Blocks.GRASS_BLOCK,
      Blocks.SWEET_BERRY_BUSH
   };
   private Task unstuckTask = null;
   private boolean shimmied = false;
   /**
    * Round 6 (joint review): a walk she chose herself (autonomous mode) that gets no nearer for this long gives up, so that
    * autonomous mode gets its turn back; judged by progress toward the goal, not by the time of the whole walk. A player's
    * walk goes on trying, as before.
    */
   public static final long OWN_WALK_NO_PROGRESS_TICKS = 2400L;
   /** The result the model reads when she gives up (the command reports it). */
   public static final String NO_WAY_MODEL_ERROR = "no way found to that place; somebody's build may be in the way";
   private double bestHeuristic = Double.POSITIVE_INFINITY;
   private long lastProgressTick = Long.MIN_VALUE;
   private boolean gaveUp;

   public CustomBaritoneGoalTask(boolean wander) {
      this.wander = wander;
   }

   public CustomBaritoneGoalTask() {
      this(true);
   }

   private static BlockPos[] generateSides(BlockPos pos) {
      return new BlockPos[]{
         pos.offset(1, 0, 0),
         pos.offset(-1, 0, 0),
         pos.offset(0, 0, 1),
         pos.offset(0, 0, -1),
         pos.offset(1, 0, -1),
         pos.offset(1, 0, 1),
         pos.offset(-1, 0, -1),
         pos.offset(-1, 0, 1)
      };
   }

   private boolean isAnnoying(PlayerEngineController mod, BlockPos pos) {
      Block[] arrayOfBlock = this.annoyingBlocks;
      int i = arrayOfBlock.length;
      byte b = 0;
      if (b >= i) {
         return false;
      } else {
         Block AnnoyingBlocks = arrayOfBlock[b];
         return mod.getWorld().getBlockState(pos).getBlock() == AnnoyingBlocks
            || mod.getWorld().getBlockState(pos).getBlock() instanceof DoorBlock
            || mod.getWorld().getBlockState(pos).getBlock() instanceof FenceBlock
            || mod.getWorld().getBlockState(pos).getBlock() instanceof FenceGateBlock
            || mod.getWorld().getBlockState(pos).getBlock() instanceof FlowerBlock;
      }
   }

   private BlockPos stuckInBlock(PlayerEngineController mod) {
      BlockPos p = mod.getPlayer().blockPosition();
      if (this.isAnnoying(mod, p)) {
         return p;
      } else if (this.isAnnoying(mod, p.above())) {
         return p.above();
      } else {
         BlockPos[] toCheck = generateSides(p);

         for (BlockPos check : toCheck) {
            if (this.isAnnoying(mod, check)) {
               return check;
            }
         }

         BlockPos[] toCheckHigh = generateSides(p.above());

         for (BlockPos checkx : toCheckHigh) {
            if (this.isAnnoying(mod, checkx)) {
               return checkx;
            }
         }

         return null;
      }
   }

   /** May return null when a mutation-owning task must forbid the manual attack fallback. */
   protected Task getFenceUnstuckTask() {
      return SafeRandomShimmyTask.brief();
   }

   @Override
   protected void onStart() {
      this.controller.getBaritone().getPathingBehavior().forceCancel();
      this.checker.reset();
      this.stuckCheck.reset();
      this.bestHeuristic = Double.POSITIVE_INFINITY;
      this.lastProgressTick = Long.MIN_VALUE;
      this.gaveUp = false;
   }

   /** Round 6 (joint review): she gave up a walk she chose herself; the job around it reports {@link #NO_WAY_MODEL_ERROR}. */
   public boolean gaveUp() {
      return this.gaveUp;
   }

   /** Round 6 (joint review): her own walk, as the root of her job, gets no nearer for {@link #OWN_WALK_NO_PROGRESS_TICKS}. */
   private boolean ownWalkWithoutProgress(PlayerEngineController mod) {
      if (this.cachedGoal == null || mod.getUserTaskChain().getCurrentTask() != this
            || !mod.currentAutonomyRun().ownChoice()) {
         this.lastProgressTick = Long.MIN_VALUE;
         return false;
      }
      long now = mod.getWorld().getGameTime();
      double heuristic = this.cachedGoal.heuristic(mod.getPlayer().blockPosition());
      if (this.lastProgressTick == Long.MIN_VALUE || heuristic < this.bestHeuristic - 1.0) {
         this.bestHeuristic = Math.min(this.bestHeuristic, heuristic);
         this.lastProgressTick = now;
         return false;
      }
      return now - this.lastProgressTick >= OWN_WALK_NO_PROGRESS_TICKS;
   }

   @Override
   protected Task onTick() {
      PlayerEngineController mod = this.controller;
      InputControls controls = mod.getInputControls();
      if (mod.getBaritone().getPathingBehavior().isPathing()) {
         this.checker.reset();
      }

      if (WorldHelper.isInNetherPortal(this.controller)) {
         if (!mod.getBaritone().getPathingBehavior().isPathing()) {
            this.setDebugState("Getting out from nether portal");
            controls.hold(Input.SNEAK);
            controls.hold(Input.MOVE_FORWARD);
            return null;
         }

         controls.release(Input.SNEAK);
         controls.release(Input.MOVE_BACK);
         controls.release(Input.MOVE_FORWARD);
      } else if (mod.getBaritone().getPathingBehavior().isPathing()) {
         controls.release(Input.SNEAK);
         controls.release(Input.MOVE_BACK);
         controls.release(Input.MOVE_FORWARD);
      }

      if (SafeRandomShimmyTask.isOver(this.unstuckTask)) {
         // It didn't help. The task gets its turn again, and after that whatever it does when it finds no way.
         this.unstuckTask = null;
         this.shimmied = true;
         this.checker.reset();
         this.stuckCheck.reset();
      }

      if (this.unstuckTask != null && this.unstuckTask.isActive() && !this.unstuckTask.isFinished() && this.stuckInBlock(mod) != null) {
         this.setDebugState("Getting unstuck from block.");
         this.stuckCheck.reset();
         mod.getBaritone().getCustomGoalProcess().onLostControl();
         mod.getBaritone().getExploreProcess().onLostControl();
         return this.unstuckTask;
      } else {
         if (!this.checker.check(mod) || !this.stuckCheck.check(mod)) {
            BlockPos blockStuck = this.shimmied ? null : this.stuckInBlock(mod);
            this.shimmied = false;
            if (blockStuck != null) {
               this.unstuckTask = this.getFenceUnstuckTask();
               return this.unstuckTask;
            }

            if (this.stuckCheck.lastBreakingBlock != null) {
               mod.getBaritone().getCustomGoalProcess().setGoalAndPath(this.cachedGoal);
            }

            this.stuckCheck.reset();
         }

         if (this.cachedGoal == null) {
            this.cachedGoal = this.newGoal(mod);
         }

         if (this.ownWalkWithoutProgress(mod)) {
            Debug.logMessage("Own walk made no progress for 2 minutes, giving up.");
            this.gaveUp = true;
            mod.getBaritone().getPathingBehavior().forceCancel();
            return null;
         }

         if (this.wander) {
            if (this.isFinished()) {
               this.checker.reset();
            } else {
               if (this.wanderTask.isActive() && !this.wanderTask.isFinished()) {
                  this.setDebugState("Wandering...");
                  this.checker.reset();
                  return this.wanderTask;
               }

               if (!this.checker.check(mod)) {
                  Debug.logMessage("Failed to make progress on goal, wandering.");
                  this.onWander(mod);
                  String place = this.orderedPlace();
                  if (place != null && mod.getUserTaskChain().getCurrentTask() == this) NoRouteNotice.tell(mod, place);
                  return this.wanderTask;
               }
            }
         }

         if (!mod.getBaritone().getCustomGoalProcess().isActive() && mod.getBaritone().getPathingBehavior().isSafeToCancel()) {
            mod.getBaritone().getCustomGoalProcess().setGoalAndPath(this.cachedGoal);
         }

         this.setDebugState("Completing goal.");
         return null;
      }
   }

   @Override
   public boolean isFinished() {
      if (this.cachedGoal == null) {
         this.cachedGoal = this.newGoal(this.controller);
      }

      return this.gaveUp
            || this.cachedGoal != null && this.cachedGoal.isInGoal(this.controller.getPlayer().blockPosition());
   }

   @Override
   protected void onStop(Task interruptTask) {
      this.controller.getBaritone().getPathingBehavior().forceCancel();
   }

   protected abstract Goal newGoal(PlayerEngineController var1);

   /** Where the player sent her, for the line that she finds no way there. Null: the job around this task reports. */
   protected String orderedPlace() {
      return null;
   }

   protected void onWander(PlayerEngineController mod) {
   }
}
