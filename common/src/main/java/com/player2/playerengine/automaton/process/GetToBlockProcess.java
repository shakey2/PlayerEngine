/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.player2.playerengine.automaton.process;

import com.player2.playerengine.PlayerEngine;
import com.player2.playerengine.automaton.Baritone;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.pathing.goals.GoalComposite;
import com.player2.playerengine.automaton.api.pathing.goals.GoalGetToBlock;
import com.player2.playerengine.automaton.api.pathing.goals.GoalRunAway;
import com.player2.playerengine.automaton.api.pathing.goals.GoalTwoBlocks;
import com.player2.playerengine.automaton.api.process.IGetToBlockProcess;
import com.player2.playerengine.automaton.api.process.PathingCommand;
import com.player2.playerengine.automaton.api.process.PathingCommandType;
import com.player2.playerengine.automaton.api.utils.BlockOptionalMeta;
import com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup;
import com.player2.playerengine.automaton.api.utils.Rotation;
import com.player2.playerengine.automaton.api.utils.RotationUtils;
import com.player2.playerengine.automaton.api.utils.input.Input;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.MovementHelper;
import com.player2.playerengine.automaton.utils.BaritoneProcessHelper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

public final class GetToBlockProcess extends BaritoneProcessHelper implements IGetToBlockProcess {
   public static final int SCAN_WAIT_TICKS = 600;
   private final com.player2.playerengine.automaton.cache.WorldScan.Handover scans = new com.player2.playerengine.automaton.cache.WorldScan.Handover();
   private com.player2.playerengine.automaton.cache.WorldScan.Result lastScan;
   private BlockOptionalMeta gettingTo;
   private List<BlockPos> knownLocations;
   private List<BlockPos> blacklist;
   private BlockPos start;
   private int tickCount = 0;
   private int arrivalTickCount = 0;
   private boolean emptyResultReported;

   public GetToBlockProcess(Baritone baritone) {
      super(baritone);
   }

   @Override
   public void getToBlock(BlockOptionalMeta block) {
      this.onLostControl();
      this.gettingTo = block;
      this.start = this.ctx.feetPos();
      this.blacklist = new ArrayList<>();
      this.arrivalTickCount = 0;
      this.rescan(new ArrayList<>());
   }

   @Override
   public boolean isActive() {
      return this.gettingTo != null;
   }

   @Override
   public synchronized PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
      var reply = this.scans.tick(SCAN_WAIT_TICKS);
      if (reply != null) {
         this.lastScan = reply.resolve(this.knownLocations);
         this.knownLocations = new ArrayList<>(this.lastScan.positions());
         this.knownLocations.removeIf(this.blacklist::contains);
      }
      if (this.knownLocations == null) return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);

      if (this.knownLocations.isEmpty()) {
         if (this.baritone.settings().exploreForBlocks.get() && !calcFailed) {
            return new PathingCommand(new GoalRunAway(1.0, this.start) {
               @Override
               public boolean isInGoal(int x, int y, int z) {
                  return false;
               }

               @Override
               public double heuristic() {
                  return Double.NEGATIVE_INFINITY;
               }
            }, PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH);
         } else {
            if (!this.emptyResultReported) {
               this.emptyResultReported = true;
               if (this.lastScan != null && !this.lastScan.complete()) MineProcess.reportIncomplete(this.ctx, this.lastScan.lookedAtChunks(), this::logDirect);
               else this.logDirect("No known locations of " + this.gettingTo + ", canceling GetToBlock");
            }
            if (isSafeToCancel) {
               this.onLostControl();
            }

            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
         }
      } else {
         Goal goal = new GoalComposite(this.knownLocations.stream().map(this::createGoal).toArray(Goal[]::new));
         if (calcFailed) {
            if (this.baritone.settings().blacklistClosestOnFailure.get()) {
               this.logDirect("Unable to find any path to " + this.gettingTo + ", blacklisting presumably unreachable closest instances...");
               this.blacklistClosest();
               return this.onTick(false, isSafeToCancel);
            } else {
               this.logDirect("Unable to find any path to " + this.gettingTo + ", canceling GetToBlock");
               if (isSafeToCancel) {
                  this.onLostControl();
               }

               return new PathingCommand(goal, PathingCommandType.CANCEL_AND_SET_GOAL);
            }
         } else {
            int mineGoalUpdateInterval = this.baritone.settings().mineGoalUpdateInterval.get();
            if (mineGoalUpdateInterval != 0 && this.tickCount++ % mineGoalUpdateInterval == 0 && !this.scans.pending()) {
               this.rescan(new ArrayList<>(this.knownLocations));
            }

            if (goal.isInGoal(this.ctx.feetPos()) && goal.isInGoal(this.baritone.getPathingBehavior().pathStart()) && isSafeToCancel) {
               if (!this.rightClickOnArrival(this.gettingTo.getBlock())) {
                  this.onLostControl();
                  return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
               }

               if (this.rightClick()) {
                  this.onLostControl();
                  return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
               }
            }

            return new PathingCommand(goal, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
         }
      }
   }

   @Override
   public synchronized boolean blacklistClosest() {
      List<BlockPos> newBlacklist = new ArrayList<>();
      this.knownLocations.stream().min(Comparator.comparingDouble(this.ctx.feetPos()::distSqr)).ifPresent(newBlacklist::add);

      label32:
      while (true) {
         for (BlockPos known : this.knownLocations) {
            for (BlockPos blacklist : newBlacklist) {
               if (this.areAdjacent(known, blacklist)) {
                  newBlacklist.add(known);
                  this.knownLocations.remove(known);
                  continue label32;
               }
            }
         }

         switch (newBlacklist.size()) {
            default:
               this.baritone.logDebug("Blacklisting unreachable locations " + newBlacklist);
               this.blacklist.addAll(newBlacklist);
               return !newBlacklist.isEmpty();
         }
      }
   }

   private boolean areAdjacent(BlockPos posA, BlockPos posB) {
      int diffX = Math.abs(posA.getX() - posB.getX());
      int diffY = Math.abs(posA.getY() - posB.getY());
      int diffZ = Math.abs(posA.getZ() - posB.getZ());
      return diffX + diffY + diffZ == 1;
   }

   @Override
   public synchronized void onLostControl() {
      this.scans.cancel(); this.lastScan = null;
      this.emptyResultReported = false;
      this.gettingTo = null;
      this.knownLocations = null;
      this.start = null;
      this.blacklist = null;
      this.baritone.getInputOverrideHandler().clearAllKeys();
   }

   @Override
   public String displayName0() {
      return this.knownLocations == null || this.knownLocations.isEmpty()
         ? "Exploring randomly to find " + this.gettingTo + ", no known locations"
         : "Get To " + this.gettingTo + ", " + this.knownLocations.size() + " known locations";
   }

   private void rescan(List<BlockPos> known) {
      try {
         var target = new BlockOptionalMetaLookup(this.gettingTo);
         var blocked = List.copyOf(this.blacklist);
         CalculationContext context = new CalculationContext(this.baritone, true);
         this.scans.start(PlayerEngine.getExecutor(), () -> MineProcess.searchWorldResult(
            context, target, 64, known, blocked, Collections.emptyList()));
      } catch (RuntimeException unavailable) {
         this.scans.start(Runnable::run, () -> null);
      }
   }

   private Goal createGoal(BlockPos pos) {
      if (this.walkIntoInsteadOfAdjacent(this.gettingTo.getBlock())) {
         return new GoalTwoBlocks(pos);
      } else {
         return (Goal)(this.blockOnTopMustBeRemoved(this.gettingTo.getBlock()) && MovementHelper.isBlockNormalCube(this.baritone.bsi.get0(pos.above()))
            ? new GoalBlock(pos.above())
            : new GoalGetToBlock(pos));
      }
   }

   private boolean rightClick() {
      for (BlockPos pos : this.knownLocations) {
         Optional<Rotation> reachable = RotationUtils.reachable(this.ctx.entity(), pos, this.ctx.playerController().getBlockReachDistance());
         if (reachable.isPresent()) {
            this.baritone.getLookBehavior().updateTarget(reachable.get(), true);
            if (this.knownLocations.contains(this.ctx.getSelectedBlock().orElse(null))) {
               this.baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
            }

            if (this.arrivalTickCount++ > 20) {
               this.logDirect("Right click timed out");
               return true;
            }

            return false;
         }
      }

      this.logDirect("Arrived but failed to right click open");
      return true;
   }

   private boolean walkIntoInsteadOfAdjacent(Block block) {
      return !this.baritone.settings().enterPortal.get() ? false : block == Blocks.NETHER_PORTAL;
   }

   private boolean rightClickOnArrival(Block block) {
      return !this.baritone.settings().rightClickContainerOnArrival.get()
         ? false
         : block == Blocks.CRAFTING_TABLE || block == Blocks.FURNACE || block == Blocks.ENDER_CHEST || block == Blocks.CHEST || block == Blocks.TRAPPED_CHEST;
   }

   private boolean blockOnTopMustBeRemoved(Block block) {
      return !this.rightClickOnArrival(block) ? false : block == Blocks.ENDER_CHEST || block == Blocks.CHEST || block == Blocks.TRAPPED_CHEST;
   }
}
