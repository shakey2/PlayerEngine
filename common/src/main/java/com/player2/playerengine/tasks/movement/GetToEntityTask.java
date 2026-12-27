package com.player2.playerengine.tasks.movement;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.tasks.base.ITaskRequiresGrounded;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.util.baritone.GoalFollowEntity;
import com.player2.playerengine.util.helpers.CompanionIds;
import com.player2.playerengine.util.helpers.WorldHelper;
import com.player2.playerengine.util.progresscheck.MovementProgressChecker;
import com.player2.playerengine.automaton.api.entity.IAutomatone;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.behavior.PathingBehavior;
import com.player2.playerengine.automaton.pathing.path.PathExecutor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.phys.Vec3;

public class GetToEntityTask extends Task implements ITaskRequiresGrounded {
   private static final int TICKS_WITHOUT_GAIN = 60 * 20;
   private static final double WATCHED_WITHIN = 32.0;
   private static final double WATCHED_AREA = 16.0;
   private final MovementProgressChecker stuckCheck = new MovementProgressChecker();
   private final MovementProgressChecker progress = new MovementProgressChecker();
   private final TimeoutWanderTask wanderTask = new TimeoutWanderTask(5.0F);
   private final Entity entity;
   private final double closeEnoughDistance;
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
   private Vec3 watchedFrom = null;
   private Vec3 lastPlace = null;
   private double nearest;
   private int ticksWithoutGain;

   public GetToEntityTask(Entity entity, double closeEnoughDistance) {
      this.entity = entity;
      this.closeEnoughDistance = closeEnoughDistance;
   }

   public GetToEntityTask(Entity entity) {
      this(entity, 1.0);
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
      if (this.annoyingBlocks != null) {
         Block[] arrayOfBlock = this.annoyingBlocks;
         int i = arrayOfBlock.length;
         byte b = 0;
         if (b < i) {
            Block AnnoyingBlocks = arrayOfBlock[b];
            return mod.getWorld().getBlockState(pos).getBlock() == AnnoyingBlocks
               || mod.getWorld().getBlockState(pos).getBlock() instanceof DoorBlock
               || mod.getWorld().getBlockState(pos).getBlock() instanceof FenceBlock
               || mod.getWorld().getBlockState(pos).getBlock() instanceof FenceGateBlock
               || mod.getWorld().getBlockState(pos).getBlock() instanceof FlowerBlock;
         }
      }

      return false;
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

   private Task getFenceUnstuckTask() {
      return SafeRandomShimmyTask.brief();
   }

   @Override
   protected void onStart() {
      this.controller.getBaritone().getPathingBehavior().forceCancel();
      this.progress.reset();
      this.stuckCheck.reset();
      this.wanderTask.resetWander();
   }

   @Override
   protected Task onTick() {
      PlayerEngineController mod = this.controller;
      if (mod.getBaritone().getPathingBehavior().isPathing()) {
         this.progress.reset();
      }

      if (WorldHelper.isInNetherPortal(this.controller)) {
         if (!mod.getBaritone().getPathingBehavior().isPathing()) {
            this.setDebugState("Getting out from nether portal");
            mod.getInputControls().hold(Input.SNEAK);
            mod.getInputControls().hold(Input.MOVE_FORWARD);
            return null;
         }

         mod.getInputControls().release(Input.SNEAK);
         mod.getInputControls().release(Input.MOVE_BACK);
         mod.getInputControls().release(Input.MOVE_FORWARD);
      } else if (mod.getBaritone().getPathingBehavior().isPathing()) {
         mod.getInputControls().release(Input.SNEAK);
         mod.getInputControls().release(Input.MOVE_BACK);
         mod.getInputControls().release(Input.MOVE_FORWARD);
      }

      this.watchTheWayTo(mod);
      if (mod.getPlayer().closerThan(this.entity, this.closeEnoughDistance)) {
         // She is there. A door or a fence beside her holds nobody up.
         this.unstuckTask = null;
         this.progress.reset();
         this.stuckCheck.reset();
      }

      if (SafeRandomShimmyTask.isOver(this.unstuckTask)) {
         // It didn't help. The task gets its turn again, and after that whatever it does when it finds no way.
         this.unstuckTask = null;
         this.shimmied = true;
         this.progress.reset();
         this.stuckCheck.reset();
      }

      if (this.unstuckTask != null && this.unstuckTask.isActive() && !this.unstuckTask.isFinished() && this.stuckInBlock(mod) != null) {
         this.setDebugState("Getting unstuck from block.");
         this.stuckCheck.reset();
         mod.getBaritone().getCustomGoalProcess().onLostControl();
         mod.getBaritone().getExploreProcess().onLostControl();
         return this.unstuckTask;
      } else {
         if (!this.progress.check(mod) || !this.stuckCheck.check(mod)) {
            BlockPos blockStuck = this.shimmied ? null : this.stuckInBlock(mod);
            this.shimmied = false;
            if (blockStuck != null) {
               this.unstuckTask = this.getFenceUnstuckTask();
               return this.unstuckTask;
            }

            this.stuckCheck.reset();
         }

         if (this.wanderTask.isActive() && !this.wanderTask.isFinished()) {
            this.progress.reset();
            this.setDebugState("Failed to get to target, wandering for a bit.");
            return this.wanderTask;
         } else {
            if (!mod.getBaritone().getCustomGoalProcess().isActive()) {
               mod.getBaritone().getCustomGoalProcess().setGoalAndPath(new GoalFollowEntity(this.entity, this.closeEnoughDistance));
            }

            if (!this.progress.check(mod)) {
               // Not when the player is only out of reach for now, in the air or on a tower.
               if (this.toSomebody() && ((PathingBehavior)mod.getBaritone().getPathingBehavior()).isShutIn()) {
                  this.saysNoWay(mod);
               }
               return this.wanderTask;
            } else {
               this.setDebugState("Going to entity");
               return null;
            }
         }
      }
   }

   /** A player or a companion (round 7), not an animal or a thing. */
   private boolean toSomebody() {
      return this.entity instanceof Player || this.entity instanceof IAutomatone;
   }

   private void saysNoWay(PlayerEngineController mod) {
      if (this.entity instanceof Player player) {
         NoRouteNotice.tell(mod, player.getScoreboardName());
      } else {
         String name = this.entity.getDisplayName().getString();
         NoRouteNotice.tell(mod, name, CompanionIds.label(name, this.entity.getUUID()));
      }
   }

   /**
    * A minute near a player and no nearer to them: she says so. A part of a way always leads somewhere, so the search alone
    * doesn't tell. Not while the player flies or goes on somewhere else.
    */
   private void watchTheWayTo(PlayerEngineController mod) {
      if (!this.toSomebody()) return;
      double away = mod.getPlayer().distanceTo(this.entity);
      Vec3 at = this.entity.position();
      if (this.watchedFrom == null || away <= this.closeEnoughDistance || away > WATCHED_WITHIN || this.entity instanceof Player player && player.getAbilities().flying
            || !at.closerThan(this.watchedFrom, WATCHED_AREA) || away <= this.nearest - 1.0 || this.walksAllTheWay(mod)) {
         this.watchedFrom = at;
         this.nearest = away;
         this.ticksWithoutGain = 0;
      } else if (++this.ticksWithoutGain >= TICKS_WITHOUT_GAIN) {
         this.ticksWithoutGain = 0;
         this.saysNoWay(mod);
      }
   }

   /** She moves on a path that ends where she wants to be. */
   private boolean walksAllTheWay(PlayerEngineController mod) {
      PathExecutor path = ((PathingBehavior)mod.getBaritone().getPathingBehavior()).getCurrent();
      Goal goal = mod.getBaritone().getPathingBehavior().getGoal();
      Vec3 before = this.lastPlace;
      this.lastPlace = mod.getPlayer().position();
      return path != null && goal instanceof GoalFollowEntity && before != null && before.distanceToSqr(this.lastPlace) > 1.0E-3
            && goal.isInGoal(path.getPath().getDest());
   }

   @Override
   protected void onStop(Task interruptTask) {
      this.controller.getBaritone().getPathingBehavior().forceCancel();
   }

   @Override
   protected boolean isEqual(Task other) {
      return !(other instanceof GetToEntityTask task)
         ? false
         : task.entity.equals(this.entity) && Math.abs(task.closeEnoughDistance - this.closeEnoughDistance) < 0.1;
   }

   @Override
   protected String toDebugString() {
      return "Approach entity " + this.entity.getType().getDescriptionId();
   }
}
