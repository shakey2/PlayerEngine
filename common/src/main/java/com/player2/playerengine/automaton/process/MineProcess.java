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
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.automaton.api.pathing.goals.Goal;
import com.player2.playerengine.automaton.api.pathing.goals.GoalBlock;
import com.player2.playerengine.automaton.api.pathing.goals.GoalComposite;
import com.player2.playerengine.automaton.api.pathing.goals.GoalRunAway;
import com.player2.playerengine.automaton.api.pathing.goals.GoalTwoBlocks;
import com.player2.playerengine.automaton.api.process.IMineProcess;
import com.player2.playerengine.automaton.api.process.PathingCommand;
import com.player2.playerengine.automaton.api.process.PathingCommandType;
import com.player2.playerengine.automaton.api.utils.BetterBlockPos;
import com.player2.playerengine.automaton.api.utils.BlockOptionalMeta;
import com.player2.playerengine.automaton.api.utils.BlockOptionalMetaLookup;
import com.player2.playerengine.automaton.api.utils.BlockUtils;
import com.player2.playerengine.automaton.api.utils.Rotation;
import com.player2.playerengine.automaton.api.utils.RotationUtils;
import com.player2.playerengine.automaton.cache.CachedChunk;
import com.player2.playerengine.automaton.cache.WorldScanner;
import com.player2.playerengine.automaton.pathing.movement.CalculationContext;
import com.player2.playerengine.automaton.pathing.movement.MovementHelper;
import com.player2.playerengine.automaton.utils.BaritoneProcessHelper;
import com.player2.playerengine.automaton.utils.BlockStateInterface;
import com.player2.playerengine.automaton.utils.NotificationHelper;
import com.player2.playerengine.automaton.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

public final class MineProcess extends BaritoneProcessHelper implements IMineProcess {
   private static final int ORE_LOCATIONS_COUNT = 64;
   public static final int SCAN_WAIT_TICKS = 600;
   private final com.player2.playerengine.automaton.cache.WorldScan.Handover scans = new com.player2.playerengine.automaton.cache.WorldScan.Handover();
   private com.player2.playerengine.automaton.cache.WorldScan.Result lastScan;
   private boolean firstScan;

   private BlockOptionalMetaLookup filter;
   private List<BlockPos> knownOreLocations;
   private List<BlockPos> blacklist;
   private Map<BlockPos, Long> anticipatedDrops;
   private BlockPos branchPoint;
   private GoalRunAway branchPointRunaway;
   private int desiredQuantity;
   private int tickCount;

   public MineProcess(Baritone baritone) {
      super(baritone);
   }

   @Override
   public boolean isActive() {
      return this.filter != null;
   }

   @Override
   public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
      if (this.baritone.settings().legitMine.get()) {
         this.scans.cancel(); this.firstScan = false;
      } else {
         var reply = this.scans.tick(SCAN_WAIT_TICKS);
         if (reply != null) {
            this.firstScan = false;
            this.lastScan = reply.resolve(this.knownOreLocations);
            this.knownOreLocations = new ArrayList<>(this.lastScan.positions());
            this.knownOreLocations.removeIf(this.blacklist::contains);
         }
         if (this.firstScan) return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
         if (this.knownOreLocations.isEmpty() && this.lastScan != null) {
            if (!this.lastScan.complete()) reportIncomplete(this.ctx, this.lastScan.lookedAtChunks(), this::logDirect);
            else {
               this.logDirect("No locations for " + this.filter + " known, cancelling");
               if (this.baritone.settings().desktopNotifications.get() && this.baritone.settings().notificationOnMineFail.get())
                  NotificationHelper.notify("No locations for " + this.filter + " known, cancelling", true);
            }
            this.cancel(); return null;
         }
      }

      if (this.desiredQuantity > 0) {
         LivingEntityInventory inventory = this.ctx.inventory();
         int curr = inventory == null ? -1 : inventory.main.stream().filter(stack -> this.filter.has(stack)).mapToInt(ItemStack::getCount).sum();
         PlayerEngine.LOGGER.debug("Currently have " + curr + " valid items");
         if (curr >= this.desiredQuantity) {
            this.logDirect("Have " + curr + " valid items");
            this.cancel();
            return null;
         }
      }

      if (calcFailed) {
         if (this.knownOreLocations.isEmpty() || !this.baritone.settings().blacklistClosestOnFailure.get()) {
            this.logDirect("Unable to find any path to " + this.filter + ", canceling mine");
            if (this.baritone.settings().desktopNotifications.get() && this.baritone.settings().notificationOnMineFail.get()) {
               NotificationHelper.notify("Unable to find any path to " + this.filter + ", canceling mine", true);
            }

            this.cancel();
            return null;
         }

         this.logDirect("Unable to find any path to " + this.filter + ", blacklisting presumably unreachable closest instance...");
         if (this.baritone.settings().desktopNotifications.get() && this.baritone.settings().notificationOnMineFail.get()) {
            NotificationHelper.notify("Unable to find any path to " + this.filter + ", blacklisting presumably unreachable closest instance...", true);
         }

         this.knownOreLocations.stream().min(Comparator.comparingDouble(this.ctx.feetPos()::distSqr)).ifPresent(this.blacklist::add);
         this.knownOreLocations.removeIf(this.blacklist::contains);
      }

      if (!this.baritone.settings().allowBreak.get()) {
         this.logDirect("Unable to mine when allowBreak is false!");
         this.cancel();
         return null;
      } else {
         this.updateLoucaSystem();
         int mineGoalUpdateInterval = this.baritone.settings().mineGoalUpdateInterval.get();
         List<BlockPos> curr = new ArrayList<>(this.knownOreLocations);
         if (!this.baritone.settings().legitMine.get() && mineGoalUpdateInterval != 0
               && this.tickCount++ % mineGoalUpdateInterval == 0 && !this.scans.pending()) this.rescan(curr);

         if (this.baritone.settings().legitMine.get()) {
            this.addNearby();
         }

         Optional<BlockPos> shaft = curr.stream()
            .filter(pos -> pos.getX() == this.ctx.feetPos().getX() && pos.getZ() == this.ctx.feetPos().getZ())
            .filter(pos -> pos.getY() >= this.ctx.feetPos().getY())
            .filter(pos -> this.filter.has(BlockStateInterface.get(this.ctx, pos)))
            .min(Comparator.comparingDouble(this.ctx.feetPos()::distSqr));
         this.baritone.getInputOverrideHandler().clearAllKeys();
         if (shaft.isPresent() && this.ctx.entity().onGround()) {
            BlockPos pos = shaft.get();
            BlockState state = this.baritone.bsi.get0(pos);
            if (!MovementHelper.avoidBreaking(this.baritone.bsi, pos.getX(), pos.getY(), pos.getZ(), state, this.baritone.settings())) {
               Optional<Rotation> rot = RotationUtils.reachable(this.ctx, pos);
               if (rot.isPresent() && isSafeToCancel) {
                  this.baritone.getLookBehavior().updateTarget(rot.get(), true);
                  MovementHelper.switchToBestToolFor(this.ctx, this.ctx.world().getBlockState(pos));
                  if (this.ctx.isLookingAt(pos) || this.ctx.entityRotations().isReallyCloseTo(rot.get())) {
                     this.baritone.getInputOverrideHandler().clickOnTheWay(pos::equals);
                  }

                  return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
               }
            }
         }

         PathingCommand command = this.updateGoal();
         if (command == null) {
            this.cancel();
            return null;
         } else {
            return command;
         }
      }
   }

   private void updateLoucaSystem() {
      Map<BlockPos, Long> copy = new HashMap<>(this.anticipatedDrops);
      this.ctx.getSelectedBlock().ifPresent(posx -> {
         if (this.knownOreLocations.contains(posx)) {
            copy.put(posx, System.currentTimeMillis() + this.baritone.settings().mineDropLoiterDurationMSThanksLouca.get());
         }
      });

      for (BlockPos pos : this.anticipatedDrops.keySet()) {
         if (copy.get(pos) < System.currentTimeMillis()) {
            copy.remove(pos);
         }
      }

      this.anticipatedDrops = copy;
   }

   @Override
   public void onLostControl() {
      this.mine(0, (BlockOptionalMetaLookup)null);
   }

   @Override
   public String displayName0() {
      return "Mine " + this.filter;
   }

   private PathingCommand updateGoal() {
      boolean legit = this.baritone.settings().legitMine.get();
      List<BlockPos> locs = this.knownOreLocations;
      if (locs.isEmpty()) {
         if (!legit) {
            return null;
         } else {
            int y = this.baritone.settings().legitMineYLevel.get();
            if (this.branchPoint == null) {
               this.branchPoint = this.ctx.feetPos();
            }

            if (this.branchPointRunaway == null) {
               this.branchPointRunaway = new GoalRunAway(1.0, y, this.branchPoint) {
                  @Override
                  public boolean isInGoal(int x, int yx, int z) {
                     return false;
                  }

                  @Override
                  public double heuristic() {
                     return Double.NEGATIVE_INFINITY;
                  }
               };
            }

            return new PathingCommand(this.branchPointRunaway, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
         }
      } else {
         // S3: exempt the bot's commanded mine candidates from protection so it mines its own targets at normal cost.
         // Must be safeForThreadedUse=true: this context is pruned on the tick thread AND handed to the off-thread
         // pathfinder via PathingCommandContext below (PathingBehavior asserts context.safeForThreadedUse).
         MineCalculationContext context = new MineCalculationContext(this.baritone, true);
         locs = prune(context, new ArrayList<>(locs), this.filter, 64, this.blacklist, this.droppedItemsScan());
         int locsSize = locs.size();
         Goal[] list = new Goal[locsSize];

         for (int i = 0; i < locsSize; i++) {
            BlockPos loc = locs.get(i);
            Goal coalesce = this.coalesce(loc, locs, context);
            list[i] = coalesce;
         }

         Goal goal = new GoalComposite(list);
         this.knownOreLocations = locs;
         // Deliver the exempting context to the pathfinder (mirrors BuilderProcess) so the commanded targets are not penalized as protected.
         return new PathingCommandContext(goal, legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH, context);
      }
   }

   private void rescan(List<BlockPos> already) {
      if (this.filter == null || this.baritone.settings().legitMine.get()) return;
      try {
         var target = this.filter;
         List<BlockPos> blocked = List.copyOf(this.blacklist);
         List<BlockPos> dropped = this.droppedItemsScan(); // Entity access stays on the server thread.
         CalculationContext context = new MineCalculationContext(this.baritone, true);
         this.scans.start(PlayerEngine.getExecutor(), () -> {
            var result = searchWorldResult(context, target, 64, already, blocked, dropped);
            List<BlockPos> positions = new ArrayList<>(result.positions());
            positions.addAll(dropped);
            return new com.player2.playerengine.automaton.cache.WorldScan.Result(positions, result.complete(), result.searchedChunks(), result.work(),
               result.unreadyChunks(), result.lookedAtChunks());
         });
      } catch (RuntimeException unavailable) {
         this.scans.start(Runnable::run, () -> null);
      }
   }

   static void reportIncomplete(com.player2.playerengine.automaton.api.utils.IEntityContext ctx, int searched,
                                java.util.function.Consumer<net.minecraft.network.chat.Component> fallback) {
      var text = net.minecraft.network.chat.Component.translatable("message.playerengine.search.none_in_searched_area", searched);
      var controller = com.player2.playerengine.PlayerEngineController.staticControllers.get(ctx.entity().getUUID());
      if (controller == null) { fallback.accept(text); return; }
      if (controller.getOwner() instanceof net.minecraft.server.level.ServerPlayer owner)
         com.player2.playerengine.player2api.AgentSideEffects.broadcastChatToPlayer(ctx.world().getServer(), text, owner);
      else fallback.accept(text);
      com.player2.playerengine.player2api.AiConversationFeedback.deferInfo(controller,
         "Search unfinished: no matches found in the searched area (" + searched + " chunks examined). Unsearched areas may contain matches.");
   }

   private boolean internalMiningGoal(BlockPos pos, CalculationContext context, List<BlockPos> locs) {
      if (locs.contains(pos)) {
         return true;
      } else {
         BlockState state = context.bsi.get0(pos);
         return this.baritone.settings().internalMiningAirException.get() && state.getBlock() instanceof AirBlock
            ? true
            : this.filter.has(state) && plausibleToBreak(context, pos);
      }
   }

   private Goal coalesce(BlockPos loc, List<BlockPos> locs, CalculationContext context) {
      boolean assumeVerticalShaftMine = !(this.baritone.bsi.get0(loc.above()).getBlock() instanceof FallingBlock);
      if (!this.baritone.settings().forceInternalMining.get()) {
         return (Goal)(assumeVerticalShaftMine ? new MineProcess.GoalThreeBlocks(loc) : new GoalTwoBlocks(loc));
      } else {
         boolean upwardGoal = this.internalMiningGoal(loc.above(), context, locs);
         boolean downwardGoal = this.internalMiningGoal(loc.below(), context, locs);
         boolean doubleDownwardGoal = this.internalMiningGoal(loc.below(2), context, locs);
         if (upwardGoal == downwardGoal) {
            return (Goal)(doubleDownwardGoal && assumeVerticalShaftMine ? new MineProcess.GoalThreeBlocks(loc) : new GoalTwoBlocks(loc));
         } else if (upwardGoal) {
            return new GoalBlock(loc);
         } else {
            return (Goal)(doubleDownwardGoal && assumeVerticalShaftMine ? new GoalTwoBlocks(loc.below()) : new GoalBlock(loc.below()));
         }
      }
   }

   public List<BlockPos> droppedItemsScan() {
      if (!this.baritone.settings().mineScanDroppedItems.get()) {
         return Collections.emptyList();
      } else {
         List<BlockPos> ret = new ArrayList<>();

         for (Entity entity : com.player2.playerengine.util.helpers.LoadedEntityScan.scan(this.ctx.world(), this.ctx.entity()).entities()) {
            if (entity instanceof ItemEntity ei && this.filter.has(ei.getItem())) {
               ret.add(entity.blockPosition());
            }
         }

         ret.addAll(this.anticipatedDrops.keySet());
         return ret;
      }
   }

   public static List<BlockPos> searchWorld(
      CalculationContext ctx, BlockOptionalMetaLookup filter, int max, List<BlockPos> alreadyKnown, List<BlockPos> blacklist, List<BlockPos> dropped
   ) { return searchWorldResult(ctx, filter, max, alreadyKnown, blacklist, dropped).positions(); }

   public static com.player2.playerengine.automaton.cache.WorldScan.Result searchWorldResult(
      CalculationContext ctx, BlockOptionalMetaLookup filter, int max, List<BlockPos> alreadyKnown, List<BlockPos> blacklist, List<BlockPos> dropped
   ) {
      List<BlockPos> locs = new ArrayList<>();
      List<Block> untracked = new ArrayList<>();

      for (BlockOptionalMeta bom : filter.blocks()) {
         Block block = bom.getBlock();
         if (CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block)) {
            BetterBlockPos pf = ctx.baritone.getEntityContext().feetPos();
            locs.addAll(
               ctx.worldData
                  .getCachedWorld()
                  .getLocationsOf(BlockUtils.blockToString(block), ctx.baritone.settings().maxCachedWorldScanCount.get(), pf.x, pf.z, 2)
            );
         } else {
            untracked.add(block);
         }
      }

      locs = prune(ctx, locs, filter, max, blacklist, dropped);
      var scan = com.player2.playerengine.automaton.cache.WorldScan.Result.unavailable(List.of());
      if (!untracked.isEmpty() || ctx.baritone.settings().extendCacheOnThreshold.get() && locs.size() < max) {
         scan = WorldScanner.INSTANCE.scanChunkRadiusResult(ctx.getBaritone().getEntityContext(), filter, max, 32);
         locs.addAll(scan.positions());
      }

      locs.addAll(alreadyKnown);
      return new com.player2.playerengine.automaton.cache.WorldScan.Result(
         prune(ctx, locs, filter, max, blacklist, dropped), scan.complete(), scan.searchedChunks(), scan.work(), scan.unreadyChunks(), scan.lookedAtChunks());
   }

   private void addNearby() {
      List<BlockPos> dropped = this.droppedItemsScan();
      this.knownOreLocations.addAll(dropped);
      BlockPos playerFeet = this.ctx.feetPos();
      BlockStateInterface bsi = new BlockStateInterface(this.ctx);
      int searchDist = 10;
      double fakedBlockReachDistance = 20.0;

      for (int x = playerFeet.getX() - searchDist; x <= playerFeet.getX() + searchDist; x++) {
         for (int y = playerFeet.getY() - searchDist; y <= playerFeet.getY() + searchDist; y++) {
            for (int z = playerFeet.getZ() - searchDist; z <= playerFeet.getZ() + searchDist; z++) {
               if (this.filter.has(bsi.get0(x, y, z))) {
                  BlockPos pos = new BlockPos(x, y, z);
                  if (this.baritone.settings().legitMineIncludeDiagonals.get() && this.knownOreLocations.stream().anyMatch(ore -> ore.distSqr(pos) <= 2.0)
                     || RotationUtils.reachable(this.ctx.entity(), pos, fakedBlockReachDistance).isPresent()) {
                     this.knownOreLocations.add(pos);
                  }
               }
            }
         }
      }

      this.knownOreLocations = prune(new MineCalculationContext(this.baritone, false), this.knownOreLocations, this.filter, 64, this.blacklist, dropped);
   }

   private static List<BlockPos> prune(
      CalculationContext ctx, List<BlockPos> locs2, BlockOptionalMetaLookup filter, int max, List<BlockPos> blacklist, List<BlockPos> dropped
   ) {
      // S3: exempt the candidate set being filtered NOW (not the stale knownOreLocations) so a freshly-scanned
      // player-placed mine target is not pruned by plausibleToBreak before it is ever accepted.
      if (ctx instanceof MineCalculationContext mctx) {
         mctx.exempt(locs2, filter);
      }
      dropped.removeIf(drop -> {
         for (BlockPos pos : locs2) {
            if (pos.distSqr(drop) <= 9.0 && filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ())) && plausibleToBreak(ctx, pos)) {
               return true;
            }
         }

         return false;
      });
      List<BlockPos> locs = locs2.stream()
         .distinct()
         .filter(
            pos -> !ctx.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())
               || filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ()))
               || dropped.contains(pos)
         )
         .filter(pos -> plausibleToBreak(ctx, pos))
         .filter(pos -> ctx.getBaritone().settings().allowOnlyExposedOres.get() ? isNextToAir(ctx, pos) : true)
         .filter(pos -> pos.getY() >= ctx.getBaritone().settings().minYLevelWhileMining.get())
         .filter(pos -> !blacklist.contains(pos))
         .sorted(Comparator.comparingDouble(ctx.getBaritone().getEntityContext().entity().blockPosition()::distSqr))
         .collect(Collectors.toList());
      return locs.size() > max ? locs.subList(0, max) : locs;
   }

   public static boolean isNextToAir(CalculationContext ctx, BlockPos pos) {
      int radius = ctx.getBaritone().settings().allowOnlyExposedOresDistance.get();

      for (int dx = -radius; dx <= radius; dx++) {
         for (int dy = -radius; dy <= radius; dy++) {
            for (int dz = -radius; dz <= radius; dz++) {
               if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) <= radius
                  && MovementHelper.isTransparent(ctx.getBlock(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz))) {
                  return true;
               }
            }
         }
      }

      return false;
   }

   public static boolean plausibleToBreak(CalculationContext ctx, BlockPos pos) {
      return MovementHelper.getMiningDurationTicks(ctx, pos.getX(), pos.getY(), pos.getZ(), ctx.bsi.get0(pos), true, true) >= 1000000.0
         ? false
         : ctx.bsi.get0(pos.above()).getBlock() != Blocks.BEDROCK || ctx.bsi.get0(pos.below()).getBlock() != Blocks.BEDROCK;
   }

   @Override
   public void mineByName(int quantity, String... blocks) {
      this.mine(quantity, new BlockOptionalMetaLookup(this.baritone.getEntityContext().world(), blocks));
   }

   @Override
   public void mine(int quantity, BlockOptionalMetaLookup filter) {
      this.scans.cancel(); this.lastScan = null; this.firstScan = false;
      this.filter = filter;
      if (filter != null && !this.baritone.settings().allowBreak.get()) {
         this.logDirect("Unable to mine when allowBreak is false!");
         this.mine(quantity, (BlockOptionalMetaLookup)null);
      } else {
         this.desiredQuantity = quantity;
         this.knownOreLocations = new ArrayList<>();
         this.blacklist = new ArrayList<>();
         this.branchPoint = null;
         this.branchPointRunaway = null;
         this.anticipatedDrops = new HashMap<>();
         if (filter != null && !this.baritone.settings().legitMine.get()) {
            this.firstScan = true;
            this.rescan(new ArrayList<>());
         }
      }
   }

   @Override
   public void mine(int quantity, Block... blocks) {
      this.mine(
         quantity,
         new BlockOptionalMetaLookup(
            Stream.of(blocks).map(block -> new BlockOptionalMeta(this.baritone.getEntityContext().world(), block)).toArray(BlockOptionalMeta[]::new)
         )
      );
   }

   private static class GoalThreeBlocks extends GoalTwoBlocks {
      public GoalThreeBlocks(BlockPos pos) {
         super(pos);
      }

      @Override
      public boolean isInGoal(int x, int y, int z) {
         return x == this.x && (y == this.y || y == this.y - 1 || y == this.y - 2) && z == this.z;
      }

      @Override
      public double heuristic(int x, int y, int z) {
         int xDiff = x - this.x;
         int yDiff = y - this.y;
         int zDiff = z - this.z;
         return GoalBlock.calculate(xDiff, yDiff < -1 ? yDiff + 2 : (yDiff == -1 ? 0 : yDiff), zDiff);
      }
   }

   /**
    * Calculation context for mining: exempts the bot's <em>current</em> commanded mine candidate set from
    * structure protection (S3). The exempt set is the candidate collection being pruned in the present pass
    * (populated by {@link MineProcess#prune}), NOT the stale {@code knownOreLocations} field — so a
    * freshly-placed player-block mine target is never pruned or penalized in the same scan it is discovered.
    *
    * <p>The exempt set is written on the (single) thread that runs the prune pass for a given context and read
    * by {@code isProtected}; for the context delivered to the pathfinder it is fully populated before delivery
    * and read-only thereafter, so no concurrent mutation occurs on the off-thread read.
    */
   private static final class MineCalculationContext extends CalculationContext {
      // Packed BlockPos longs (BlockPos.asLong) — allocation-free membership test on the pathfinder hot path,
      // matching the base isProtected read. Populated on the prune thread before delivery, read-only thereafter.
      private final LongOpenHashSet exemptTargets = new LongOpenHashSet();
      private BlockOptionalMetaLookup wanted;

      MineCalculationContext(Baritone baritone, boolean forUseOnAnotherThread) {
         super(baritone, forUseOnAnotherThread);
      }

      void exempt(Collection<BlockPos> targets, BlockOptionalMetaLookup filter) {
         this.wanted = filter;
         for (BlockPos pos : targets) {
            this.exemptTargets.add(pos.asLong());
         }
      }

      @Override
      public boolean isProtected(int x, int y, int z) {
         return this.exemptTargets.contains(BlockPos.asLong(x, y, z)) ? false : super.isProtected(x, y, z);
      }

      @Override
      public boolean isOrdered(int x, int y, int z, BlockState state) {
         // The places are also those of dropped items and of ore that is gone: something else may stand there.
         return this.exemptTargets.contains(BlockPos.asLong(x, y, z)) && this.wanted.has(state);
      }
   }
}
