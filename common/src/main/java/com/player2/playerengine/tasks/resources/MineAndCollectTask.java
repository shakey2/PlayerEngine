package com.player2.playerengine.tasks.resources;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.BlockScanner;
import com.player2.playerengine.multiversion.ToolMaterialVer;
import com.player2.playerengine.multiversion.blockpos.BlockPosVer;
import com.player2.playerengine.tasks.AbstractDoToClosestObjectTask;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.automaton.api.process.IBuilderProcess;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.tasks.construction.DestroyBlockTask;
import com.player2.playerengine.tasks.farming.FarmPlantingItemAcquisitionTask;
import com.player2.playerengine.tasks.movement.PickupDroppedItemTask;
import com.player2.playerengine.tasks.movement.TimeoutWanderTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.MiningRequirement;
import com.player2.playerengine.util.helpers.AutomaticMiningSourcePolicy;
import com.player2.playerengine.util.helpers.ChunkReadiness;
import com.player2.playerengine.util.helpers.MaterialAvailability;
import com.player2.playerengine.util.helpers.StorageHelper;
import com.player2.playerengine.util.helpers.WorldHelper;
import com.player2.playerengine.util.slots.CursorSlot;
import com.player2.playerengine.util.slots.PlayerSlot;
import com.player2.playerengine.util.time.TimerGame;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Tuple;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.DiggerItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.Vec3;

public class MineAndCollectTask extends ResourceTask implements TrackedTaskOutcomeProvider {
   public static final String NO_PROGRESS_REASON = "mining_no_progress";
   private final Block[] blocksToMine;
   private final MiningRequirement requirement;
   private final TimerGame cursorStackTimer = new TimerGame(3.0);
   private final MineAndCollectTask.MineOrCollectTask subtask;
   private FarmPlantingItemAcquisitionTask wildCane;
   // WS3 tool-acquisition latch: the single live SatisfyMiningRequirementTask so we can read its bounded
   // acquisition-failure terminal. Once it reports terminal failure we LATCH (the latch, not the
   // miningRequirementMet predicate, is the authority) so a reachable-but-not-held pickaxe on a later tick
   // can never un-fail the gate and fall through to bare-handed mining. The reasons are exposed to the
   // enclosing CraftMacroResourceTask (the only model channel @get reads) and delivered to the player once.
   private SatisfyMiningRequirementTask satisfyTask;
   private boolean toolAcquisitionFailed;
   private String toolFailureHuman;
   private Component toolFailureForPlayer;
   private String toolFailureMachine;
   private boolean toolFailureReportedToPlayer;

   public MineAndCollectTask(ItemTarget[] itemTargets, Block[] blocksToMine, MiningRequirement requirement) {
      super(itemTargets);
      this.requirement = requirement;
      this.blocksToMine = blocksToMine;
      this.subtask = new MineAndCollectTask.MineOrCollectTask(this.blocksToMine, itemTargets);
   }

   public MineAndCollectTask(ItemTarget[] blocksToMine, MiningRequirement requirement) {
      this(blocksToMine, itemTargetToBlockList(blocksToMine), requirement);
   }

   public MineAndCollectTask(ItemTarget target, Block[] blocksToMine, MiningRequirement requirement) {
      this(new ItemTarget[]{target}, blocksToMine, requirement);
   }

   public MineAndCollectTask(Item item, int count, Block[] blocksToMine, MiningRequirement requirement) {
      this(new ItemTarget(item, count), blocksToMine, requirement);
   }

   public static Block[] itemTargetToBlockList(ItemTarget[] targets) {
      return AutomaticMiningSourcePolicy.blocksFor(targets);
   }

   @Override
   protected void onResourceStart(PlayerEngineController mod) {
      mod.getBehaviour().push();
      // A MineAndCollectTask is an item-acquisition flow, even when a caller supplied explicit block
      // candidates. Never dismantle a placed protected acquisition block (standard chest or bricks),
      // including when a caller explicitly supplied that block as a candidate. Ground items remain
      // eligible through the independent dropped-item path. The task-scoped behaviour state is popped
      // in onResourceStop, and direct MineBlockTask commands do not use this guard.
      mod.getBehaviour().avoidBlockBreaking(pos -> AutomaticMiningSourcePolicy.isProtectedAcquisitionBlock(
            mod.getWorld().getBlockState(pos).getBlock()));
      mod.getBehaviour().addProtectedItems(Items.WOODEN_PICKAXE, Items.STONE_PICKAXE, Items.IRON_PICKAXE, Items.DIAMOND_PICKAXE, Items.NETHERITE_PICKAXE);
      this.subtask.resetSearch();
      this.subtask.resetBreakCancelGuard();
      // The cached Satisfy task, its bounded-attempt state, this failure latch, both audience reasons,
      // and the report-once receipt all belong to this logical task object. Preserve them across every
      // restart so preemption cannot erase a terminal result or silently grant extra attempts. Task.tick
      // safely restarts this same stopped child; Satisfy rebuilds only its own terminal acquisition child.
   }

   @Override
   protected boolean shouldAvoidPickingUp(PlayerEngineController mod) {
      return true;
   }

   @Override
   protected Task onResourceTick(PlayerEngineController mod) {
      if (this.miningFailed() || this.subtask.progressBudget.failed()) {
         if (!this.miningFailed()) {
            this.recordFailureReason(NO_PROGRESS_REASON);
            mod.reportAgenticProgress(Component.translatable("task.playerengine.mining.no_progress"), true);
         }
         this.stop();
         return null;
      }
      // MineAndCollect-LOCAL sufficiency gate (plan WS3, decision 10). Anti-over-mining: as soon as the
      // SUFFICIENCY axis (inventory + reachable nearby ground / just-mined drops) covers the targets, we
      // must STOP mining new blocks. But "sufficiency met" does NOT mean "done" while strict inventory is
      // still short and the counted drops are still on the ground -- short-circuiting to null there would
      // strand the bot (inventory short, onResourceTick returns null, base auto-pickup disabled => stall,
      // and the counted drops never get collected). So we split the two axes (plan reviewer Option A):
      //   * STRICT inventory-only gate met  -> finish (return null); the base isFinished() will agree.
      //   * Sufficiency met via drops but inventory short -> DO NOT mine more; fall through to the subtask,
      //     which prefers nearby drops over wandering and collects the counted drops into the inventory.
      //     Once they land, the strict base isFinished() flips true and the chain finishes -- no over-mine,
      //     no stall.
      // The shared base ResourceTask.isFinished() stays on the strict gate (NOT overridden) so the other
      // 44 ResourceTask subclasses are unaffected. Mineable blocks never count toward either gate (they
      // only steer source-routing in getWanderTask).
      if (StorageHelper.itemTargetsMetInventory(mod, this.itemTargets)) {
         this.setDebugState("Strict inventory gate met; finishing (no over-mining).");
         return null;
      }

      // Sufficiency met via ground/in-flight drops while strict inventory is still short: do NOT mine
      // new blocks (that would over-mine). Tell the subtask to pursue drops only, so it actively collects
      // the already-counted drops instead of stalling or mining more.
      boolean sufficiencyViaDrops = StorageHelper.itemTargetsMetSufficiency(
         mod, mod.getPlayer().position(), mod.getModSettings().getAggregateCountDropRadius(), this.itemTargets);
      this.subtask.setCollectOnly(sufficiencyViaDrops);

      // WS3 latch (authority over the predicate): once the bounded tool-acquisition guard has given up,
      // NEVER fall through to mining (not even if miningRequirementMet later reads true off a
      // reachable-but-not-held pickaxe). Terminate the gather; deliver the human reason to the player once;
      // the machine reason is exposed to the enclosing CraftMacroResourceTask via the accessors below.
      if (this.toolAcquisitionFailed) {
         this.setDebugState(this.toolFailureHuman != null ? this.toolFailureHuman : "Could not acquire the required tool.");
         if (!this.toolFailureReportedToPlayer && this.toolFailureForPlayer != null) {
            mod.reportAgenticProgress(this.toolFailureForPlayer, true);
            this.toolFailureReportedToPlayer = true;
         }
         // Self-terminate so STANDALONE (non-CraftMacroResourceTask) callers are not stranded: the strict
         // ResourceTask.isFinished() item gate stays false on a tool-acquisition failure, so without an
         // explicit stop() the gather would tick forever (active-but-paralyzed) and whatever SingleTaskChain
         // submitted it would never release it (invariant 8: visible degradation, never a silent spin). The
         // player line above is once-guarded and stop() is idempotent; the macro wrapper detects the failure
         // via its own dispatchedGatherFailureReason -> terminateMacro -> stop() path independently, so
         // this does not double-stop the macro.
         this.stop();
         return null;
      }

      if (!StorageHelper.miningRequirementMet(mod, this.requirement)) {
         // WS2 same-tick/first-tick race hardening: the framework already tears down an in-flight
         // DestroyBlockTask next tick when we return a different sub-task, but a clearArea break can
         // complete on the Baritone loop within THIS tick. Cancel the active builder + clear the in-flight
         // mining target on the unmet transition (once per episode), so a leaked break cannot happen.
         // (WS1 already makes any leaked break drop nothing, so this is hardening, not the guarantee.) We
         // cancel the BUILDER PROCESS ONLY -- never pathing -- so the legitimate tool-acquisition travel
         // (Satisfy -> Craft -> Collect Recipe Resources) is not stuttered.
         this.subtask.cancelActiveBreakOnce(mod);
         this.setDebugState("Need a " + this.requirement + " tool before mining; acquiring it first.");

         // Reuse one live SatisfyMiningRequirementTask so its bounded acquisition-failure terminal is
         // observable across ticks; latch on terminal failure (WS3).
         if (this.satisfyTask == null) {
            this.satisfyTask = new SatisfyMiningRequirementTask(this.requirement);
         }
         if (this.satisfyTask.acquisitionFailed()) {
            this.toolAcquisitionFailed = true;
            this.toolFailureHuman = this.satisfyTask.humanFailureReason().orElse(null);
            this.toolFailureForPlayer = this.satisfyTask.playerFailureLine().orElse(null);
            this.toolFailureMachine = this.satisfyTask.machineFailureReason().orElse(null);
            this.setDebugState(this.toolFailureHuman != null ? this.toolFailureHuman : "Could not acquire the required tool.");
            return null;
         }
         return this.satisfyTask;
      } else {
         // Requirement met: reset the WS2 once-guard so a later unmet episode (e.g. the pickaxe broke)
         // re-arms the same-tick cancel.
         this.subtask.resetBreakCancelGuard();
         // A generic block search can miss the bank entirely or select the bottom of a stalk.
         // Preserve the normal inventory, loose-drop and tool gates before gathering upper growth.
         if (this.itemTargets.length == 1 && this.itemTargets[0].getMatches().length == 1
               && this.itemTargets[0].matches(Items.SUGAR_CANE)) {
            if (this.wildCane == null) {
               this.wildCane = FarmPlantingItemAcquisitionTask.gatherCane(this.itemTargets[0].getTargetCount(),
                     mod.getEntity().blockPosition(), mod.getWorld().dimension().location().toString());
            }
            if (this.wildCane.isFinished() && this.wildCane.outcome() != FarmPlantingItemAcquisitionTask.Outcome.CANCELLED) {
               this.recordFailureReason(NO_PROGRESS_REASON);
               mod.reportAgenticProgress(Component.translatable("task.playerengine.mining.no_progress"), true);
               this.stop();
               return null;
            }
            return this.wildCane;
         }
         if (this.subtask.isMining()) {
            // Possession of a sufficient tool is already proven by the miningRequirementMet gate above;
            // the builder equips the owned tool just-in-time during the break
            // (BuilderProcess -> MovementHelper.switchToBestToolFor -> ToolSet.getBestSlot), and the
            // "tool broke" transition is handled by miningRequirementMet flipping false in the UNMET
            // branch. WS1 already prevents cheated drops on any leaked break. (A prior FAULT-1
            // equipped-slot guard here raced the builder's lazy equip and bricked legitimate mining.)
            this.makeSureToolIsEquipped(mod);
         }

         return (Task)(this.subtask.wasWandering() && this.isInWrongDimension(mod) && !mod.getBlockScanner().anyFound(this.blocksToMine)
            ? this.getToCorrectDimensionTask(mod)
            : this.subtask);
      }
   }

   /**
    * WS3 model channel: the stable machine reason ({@code could_not_acquire_tool:<tier>}) once the gather
    * has latched a terminal tool-acquisition failure, else empty. The enclosing
    * {@link com.player2.playerengine.tasks.crafting.CraftMacroResourceTask} reads this from its dispatched
    * gather and records it as its own {@code failureReason} so {@code GetCommand.onGetComplete} surfaces it
    * to the model (DESIGN.md §3). When the gather runs WITHOUT a CraftMacroResourceTask wrapper (a direct
    * catalogue gather), there is no model channel today — the player still gets the chat line and mining
    * still stops, but the model sees only the generic outcome. That is a documented known gap (DESIGN.md §3
    * model-channel coverage for un-wrapped gathers), not silently ignored.
    */
   public Optional<String> toolAcquisitionMachineReason() {
      return this.toolAcquisitionFailed && this.toolFailureMachine != null
         ? Optional.of(this.toolFailureMachine)
         : Optional.empty();
   }

   /** True once the gather has latched a terminal tool-acquisition failure (bot will not mine bare-handed). */
   public boolean toolAcquisitionFailed() {
      return this.toolAcquisitionFailed;
   }

   @Override
   public boolean isTerminal() {
      return this.miningFailed() || this.toolAcquisitionFailed && this.stopped()
            || this.controller != null && this.isFinished();
   }

   @Override
   public boolean isSuccessful() {
      return !this.miningFailed() && !this.toolAcquisitionFailed && this.controller != null && this.isFinished();
   }

   @Override
   public String controlledReason() {
      return this.miningFailed() ? NO_PROGRESS_REASON : this.toolAcquisitionMachineReason().orElse("");
   }

   private boolean miningFailed() {
      return NO_PROGRESS_REASON.equals(this.failureReason);
   }

   @Override
   protected void onResourceStop(PlayerEngineController mod, Task interruptTask) {
      mod.getBehaviour().pop();
   }

   @Override
   protected boolean isEqualResource(ResourceTask other) {
      return other instanceof MineAndCollectTask task ? Arrays.equals((Object[])task.blocksToMine, (Object[])this.blocksToMine) : false;
   }

   @Override
   protected String toDebugStringName() {
      return "Mine And Collect";
   }

   private void makeSureToolIsEquipped(PlayerEngineController mod) {
      if (this.cursorStackTimer.elapsed() && !mod.getFoodChain().needsToEat()) {
         assert this.controller.getPlayer() != null;

         ItemStack cursorStack = StorageHelper.getItemStackInCursorSlot(this.controller);
         if (cursorStack != null && !cursorStack.isEmpty()) {
            Item item = cursorStack.getItem();
            if (item.isCorrectToolForDrops(cursorStack, mod.getWorld().getBlockState(this.subtask.miningPos()))) {
               Item currentlyEquipped = StorageHelper.getItemStackInSlot(PlayerSlot.getEquipSlot(mod.getInventory())).getItem();
               if (item instanceof DiggerItem) {
                  if (currentlyEquipped instanceof DiggerItem currentPick) {
                     DiggerItem swapPick = (DiggerItem)item;
                     if (ToolMaterialVer.getMiningLevel(swapPick) > ToolMaterialVer.getMiningLevel(currentPick)) {
                        mod.getSlotHandler().forceEquipSlot(this.controller, CursorSlot.SLOT);
                     }
                  } else {
                     mod.getSlotHandler().forceEquipSlot(this.controller, CursorSlot.SLOT);
                  }
               }
            }
         }

         this.cursorStackTimer.reset();
      }
   }

   public static class MineOrCollectTask extends AbstractDoToClosestObjectTask<Object> {
      private final Block[] blocks;
      private final ItemTarget[] targets;
      private final Set<BlockPos> blacklist = new HashSet<>();
      private final MiningProgressBudget<BlockPos> progressBudget = new MiningProgressBudget<>();
      private final Task pickupTask;
      private BlockPos miningPos;
      private DestroyBlockTask miningTask;
      // Settle wait (plan WS3 item c): after a block is mined, give its drop time to settle before we
      // re-evaluate "still short" in getWanderTask, so a just-mined drop is credited toward the
      // sufficiency axis and the bot does not over-mine / wander in the intervening ticks. Interval is
      // refreshed from config (mineCollectSettleSeconds) at start.
      private final TimerGame settleTimer = new TimerGame(1.0);
      // Collect-only mode (plan WS3, reviewer Option A): set by the parent when the SUFFICIENCY axis is
      // already covered (inventory + nearby drops) but strict inventory is still short. While true the
      // subtask must NOT target new blocks to mine -- it pursues drops only, so it collects the
      // already-counted drops instead of over-mining. Cleared again once inventory catches up.
      private boolean collectOnly;
      // WS2 same-tick/first-tick race once-guard: cancelActiveBreakOnce fires the builder cancel exactly
      // once per requirement-unmet episode (set here, reset via resetBreakCancelGuard in the parent's
      // requirement-met branch / onResourceStart), so we do NOT stutter the tool-acquisition travel that
      // runs every tick while the requirement is unmet.
      private boolean breakCancelFired;
      // FAULT-2 adoption-trap fix: a STABLE cached bounded-wander instance. getWanderTask returns this
      // same object every tick so the framework's isEqual-adopt keeps ticking exactly the instance whose
      // onStart-initialised clock we later reset (resetNoImprovementClock); a fresh-per-call instance was
      // discarded by the framework, making the reset a no-op. Rebuilt when null or finished; cleared in
      // onStart so a stale STARTED instance never leaks into a new wander episode.
      private TimeoutWanderTask boundedWanderInstance;
      private final ProspectEpisodeLifecycle<BlockScanner.ProspectLease> prospectEpisode =
            new ProspectEpisodeLifecycle<>();

      public MineOrCollectTask(Block[] blocks, ItemTarget[] targets) {
         this.blocks = blocks;
         this.targets = targets;
         this.pickupTask = new PickupDroppedItemTask(targets, true);
      }

      @Override
      protected Vec3 getPos(PlayerEngineController mod, Object obj) {
         if (obj instanceof BlockPos b) {
            return WorldHelper.toVec3d(b);
         } else if (obj instanceof ItemEntity item) {
            return item.position();
         } else {
            throw new UnsupportedOperationException(
               "Shouldn't try to get the position of object " + obj + " of type " + (obj != null ? obj.getClass().toString() : "(null object)")
            );
         }
      }

      @Override
      protected Optional<Object> getClosestTo(PlayerEngineController mod, Vec3 pos) {
         Tuple<Double, Optional<ItemEntity>> closestDrop = getClosestItemDrop(mod, pos, this.targets);
         // Collect-only: sufficiency already covered via drops but inventory short -> never target a new
         // block to mine (anti-over-mining); pursue the already-counted drops only.
         if (this.collectOnly) {
            this.endProspectEpisode(mod, ProspectEndReason.INELIGIBLE);
            return ((Optional)closestDrop.getB()).map(Object.class::cast);
         }

         Tuple<Double, Optional<BlockPos>> closestBlock = getClosestBlock(mod, pos, this.blacklist, this.blocks);
         double blockSq = (Double)closestBlock.getA();
         double dropSq = (Double)closestDrop.getA();
         if (mod.getExtraBaritoneSettings().isInteractionPaused()) {
            this.endProspectEpisode(mod, ProspectEndReason.INELIGIBLE);
            return ((Optional)closestDrop.getB()).map(Object.class::cast);
         } else {
            Optional<Object> result = dropSq <= blockSq
                  ? ((Optional)closestDrop.getB()).map(Object.class::cast)
                  : ((Optional)closestBlock.getB()).map(Object.class::cast);
            if (result.isPresent()) {
               this.endProspectEpisode(mod, ProspectEndReason.ROUTE_AVAILABLE);
            }
            return result;
         }
      }

      public static Tuple<Double, Optional<ItemEntity>> getClosestItemDrop(PlayerEngineController mod, Vec3 pos, ItemTarget... items) {
         Optional<ItemEntity> closestDrop = Optional.empty();
         if (mod.getEntityTracker().itemDropped(items)) {
            closestDrop = mod.getEntityTracker().getClosestItemDrop(pos, items);
         }

         return new Tuple(closestDrop.<Double>map(itemEntity -> itemEntity.distanceToSqr(pos) + 10.0).orElse(Double.POSITIVE_INFINITY), closestDrop);
      }

      public static Tuple<Double, Optional<BlockPos>> getClosestBlock(PlayerEngineController mod, Vec3 pos, Block... blocks) {
         return getClosestBlock(mod, pos, Set.of(), blocks);
      }

      private static Tuple<Double, Optional<BlockPos>> getClosestBlock(PlayerEngineController mod, Vec3 pos, Set<BlockPos> rejected, Block... blocks) {
         Optional<BlockPos> closestBlock = mod.getBlockScanner()
            .getNearestBlock(pos, check -> !rejected.contains(check) && !mod.getBlockScanner().isUnreachable(check)
                  && WorldHelper.canBreak(mod, check), blocks);
         return new Tuple(closestBlock.<Double>map(blockPos -> BlockPosVer.getSquaredDistance(blockPos, pos)).orElse(Double.POSITIVE_INFINITY), closestBlock);
      }

      @Override
      protected Vec3 getOriginPos(PlayerEngineController mod) {
         return mod.getPlayer().position();
      }

      @Override
      protected Task onTick() {
         PlayerEngineController mod = this.controller;
         if (!mod.getExtraBaritoneSettings().isInteractionPaused() && !mod.getFoodChain().needsToEat()) {
            this.observeProgress(mod);
         }
         if (this.progressBudget.failed()) {
            mod.getBaritone().getPathingBehavior().forceCancel();
            return null;
         }
         if (this.miningPos != null && (this.miningTask != null && this.miningTask.pathFailed()
               || this.progressBudget.targetStalled())) {
            mod.getBlockScanner().requestBlockUnreachable(this.miningPos, 2);
            this.blacklist.add(this.miningPos);
            this.progressBudget.rejectTarget();
            mod.getBaritone().getPathingBehavior().forceCancel();
            this.miningPos = null;
            this.miningTask = null;
            this.resetSearch();
            if (this.progressBudget.failed()) return null;
         }

         return super.onTick();
      }

      private void observeProgress(PlayerEngineController mod) {
         int held = 0;
         if (this.targets != null) {
            for (ItemTarget target : this.targets) {
               if (!ItemTarget.nullOrEmpty(target)) {
                  held += Math.min(target.getTargetCount(), mod.getItemStorage().getItemCountInventoryOnly(target.getMatches()));
               }
            }
         }
         boolean completed = this.miningPos != null && ChunkReadiness.isReady(mod.getWorld(), this.miningPos)
               && mod.getWorld().isEmptyBlock(this.miningPos);
         BlockPos breakingBlock = null;
         int breakStage = -1;
         if (mod.getEntity() instanceof IInteractionManagerProvider provider) {
            LivingEntityInteractionManager manager = provider.getInteractionManager();
            if (manager != null && manager.isMining()) {
               breakingBlock = manager.getMiningPos();
               breakStage = manager.getBlockBreakingProgress();
            }
         }
         this.progressBudget.observe(this.miningPos,
               this.miningPos == null ? Double.POSITIVE_INFINITY : Math.sqrt(BlockPosVer.getSquaredDistance(this.miningPos, mod.getPlayer().position())),
               breakingBlock, breakStage, held, completed);
         if (completed) {
            this.miningPos = null;
            this.miningTask = null;
         }
      }

      @Override
      protected Task getGoalTask(Object obj) {
         if (!(obj instanceof BlockPos newPos)) {
            if (obj instanceof ItemEntity) {
               this.miningPos = null;
               this.miningTask = null;
               return this.pickupTask;
            } else {
               throw new UnsupportedOperationException(
                  "Shouldn't try to get the goal from object " + obj + " of type " + (obj != null ? obj.getClass().toString() : "(null object)")
               );
            }
         } else {
            if (this.miningPos == null || !this.miningPos.equals(newPos) || this.miningTask == null || this.miningTask.stopped()) {
               this.miningTask = new DestroyBlockTask(newPos, () -> this.progressBudget.pathFailed(newPos));
               this.settleTimer.reset();
            }

            this.miningPos = newPos;
            // Block (re)targeted for mining: start the settle window so the resulting drop has time to
            // settle before the next getWanderTask "still short" re-check (plan WS3 item c).
            return this.miningTask;
         }
      }

      @Override
      protected boolean isValid(PlayerEngineController mod, Object obj) {
         if (obj instanceof BlockPos b) {
            return !this.blacklist.contains(b) && mod.getBlockScanner().isBlockAtPosition(b, this.blocks) && WorldHelper.canBreak(this.controller, b);
         } else if (!(obj instanceof ItemEntity drop)) {
            return false;
         } else {
            Item item = drop.getItem().getItem();
            if (this.targets != null) {
               for (ItemTarget target : this.targets) {
                  if (target.matches(item)) {
                     return true;
                  }
               }
            }

            return false;
         }
      }

      @Override
      protected void onStart() {
         this.endProspectEpisode(this.controller, ProspectEndReason.TASK_RESTART);
         // Progress, rejected targets, and failed searches belong to this logical gather. A transient
         // restart does not refill any budget; its unticked pause time does not consume one either.
         this.breakCancelFired = false;
         // FAULT-2: drop any stale started wander so a fresh episode adopts a clean instance.
         this.boundedWanderInstance = null;
         this.settleTimer.setInterval(this.controller.getModSettings().getMineCollectSettleSeconds());
         // Start "settled" so an immediate first wander check (nothing mined yet) is not blocked.
         this.settleTimer.forceElapse();
      }

      /**
       * SOURCE-ROUTING axis override (plan WS3, decision 11) &mdash; consulted only when the base
       * {@link AbstractDoToClosestObjectTask} has no reachable block AND no drop to pursue and is about
       * to wander. Before returning the (now bounded) wander we ask whether a reachable LOCAL source
       * could still cover the remaining shortfall, so a partly-depleted nearby tree + logs in inventory
       * mines the remaining nearby logs and collects its own drops instead of wandering off for a brand
       * new far source (the original bug). Order:
       * <ol>
       *   <li>Settle wait &mdash; if a block was just mined and its drop has not settled yet, wait (return
       *       {@code null}) so the drop is credited before we decide; avoids a spurious wander.</li>
       *   <li>Eligible nearby drops &mdash; prefer collecting them first (route to the pickup path).</li>
       *   <li>Reachable local mineable source can cover the remainder &mdash; keep mining locally
       *       (return {@code null} so the next tick re-scans the local source) rather than wandering.</li>
       *   <li>Otherwise &mdash; no local source can cover the remainder: return the bounded wander (WS4).</li>
       * </ol>
       * The base {@link AbstractDoToClosestObjectTask#getWanderTask} stays infinite for exploration
       * callers; only this discrete subclass is bounded.
       */
      @Override
      protected Task getWanderTask(PlayerEngineController mod) {
         double deadlineSeconds = mod.getModSettings().getWanderBoundDefaultSeconds();
         long deadlineMs = (long)(deadlineSeconds * 1000.0);
         // FAULT-2: return a STABLE cached instance so the framework adopts & keeps ticking the SAME
         // wander object (defeats the isEqual-adopt no-op trap); rebuild only when absent or finished.
         if (this.boundedWanderInstance == null || this.boundedWanderInstance.isFinished()) {
            this.boundedWanderInstance = deadlineMs > 0L ? TimeoutWanderTask.bounded(deadlineMs) : new TimeoutWanderTask(true);
         }
         Task boundedWander = this.boundedWanderInstance;

         if (this.targets == null || this.targets.length == 0) {
            this.endProspectEpisode(mod, ProspectEndReason.EMPTY_TARGETS);
            return boundedWander;
         }

         if (!isProspectEligible(
                     this.blocks,
                     this.collectOnly,
                     mod.getExtraBaritoneSettings().isInteractionPaused())) {
            this.endProspectEpisode(mod, ProspectEndReason.INELIGIBLE);
            return boundedWander;
         }

         // (c) Settle wait: a just-mined drop may not be counted yet; wait it out before deciding.
         if (!this.settleTimer.elapsed()) {
            this.endProspectEpisode(mod, ProspectEndReason.SETTLING);
            this.setDebugState("Waiting for just-mined drop to settle before re-checking 'still short'.");
            return null;
         }

         Vec3 origin = mod.getPlayer().position();
         double dropRadius = mod.getModSettings().getAggregateCountDropRadius();
         // Issue B (immersion): never consider a mineable source farther than the agentic travel cap
         // (default 96 blocks / 6 chunks, below render distance). aggregateLocalSourceBlockRadius (default
         // 32) is already under the cap; clamping here guarantees no config widening can route the bot to
         // an out-of-render-distance source, and keeps the gather subtree from pathing toward a far biome.
         double localSourceBlockRadius = Math.min(
            mod.getModSettings().getAggregateLocalSourceBlockRadius(),
            mod.getModSettings().getAgenticMaxTravelRadius());

         // (b1) Prefer collecting eligible nearby drops over wandering (plan decision 7).
         if (mod.getEntityTracker().itemDropped(this.targets)
            && mod.getEntityTracker().getClosestItemDrop(origin, this.targets).isPresent()) {
            this.endProspectEpisode(mod, ProspectEndReason.ROUTE_AVAILABLE);
            this.setDebugState("Eligible nearby drops present; collecting before any new-source wander.");
            return this.pickupTask;
         }

         // (b2) Reachable local mineable source can still cover the remainder: keep mining locally.
         // Skipped in collect-only mode: sufficiency is already covered via drops, so we must not start
         // mining a new local source (that would over-mine) -- we only collect the counted drops.
         // Once local candidates were rejected, do not wait on a source-count estimate which may
         // still include them. The instance blacklist remains authoritative while we prospect elsewhere.
         if (!this.collectOnly && this.blacklist.isEmpty()) {
         for (ItemTarget target : this.targets) {
            if (ItemTarget.nullOrEmpty(target)) {
               continue;
            }
             if (MaterialAvailability.localSourceCanCoverRemainder(
                   mod, target, origin, dropRadius, localSourceBlockRadius)) {
                this.endProspectEpisode(mod, ProspectEndReason.ROUTE_AVAILABLE);
                this.setDebugState("Local source can cover remainder; mining locally instead of wandering.");
               // Return null so AbstractDoToClosestObjectTask re-scans the local source next tick rather
               // than committing to a far-source wander. The mineable yield only steers routing here; it
               // never counts toward sufficiency / "done".
               return null;
            }
         }
         }

         // (b3) No local source (drops or reachable blocks) can cover the remainder: bounded wander.
         this.prospectEpisode.enter((current, episodeId) ->
               mod.getBlockScanner().requestOrRefreshProspect(
                     current, episodeId, Arrays.asList(this.blocks)));
         this.setDebugState("No local source can cover remainder; bounded wander for a new source.");
         return boundedWander;
      }

      @Override
      protected void onStop(Task interruptTask) {
         this.endProspectEpisode(this.controller, ProspectEndReason.PARENT_STOP);
      }

      @Override
      protected boolean isEqual(Task other) {
         return !(other instanceof MineAndCollectTask.MineOrCollectTask task)
            ? false
            : Arrays.equals((Object[])task.blocks, (Object[])this.blocks) && Arrays.equals((Object[])task.targets, (Object[])this.targets);
      }

      @Override
      protected String toDebugString() {
         return "Mining or Collecting";
      }

      public boolean isMining() {
         return this.miningPos != null;
      }

      /**
       * WS2 race-cancel: on the transition into the requirement-unmet state, stop a break that may have
       * started on the Baritone loop within this/the first tick before the parent gate re-evaluated. Cancels
       * the BUILDER PROCESS ONLY (mirrors {@link DestroyBlockTask#onStop}) and clears the in-flight mining
       * target + progress so the next eligible tick re-pursues cleanly. Deliberately does NOT call
       * {@code getPathingBehavior().forceCancel()} — while the requirement is unmet the bot is supposed to be
       * pathing to acquire the tool, and a blanket pathing cancel would fight that travel. Idempotent per
       * unmet episode via {@link #breakCancelFired}.
       */
      public void cancelActiveBreakOnce(PlayerEngineController mod) {
         if (this.breakCancelFired) {
            return;
         }
         this.breakCancelFired = true;
         IBuilderProcess builder = mod.getBaritone().getBuilderProcess();
         if (builder.isActive()) {
            builder.onLostControl();
         }
         this.miningPos = null;
         this.miningTask = null;
      }

      /** Re-arm the WS2 once-guard so a later requirement-unmet episode cancels its own first break. */
      public void resetBreakCancelGuard() {
         this.breakCancelFired = false;
      }

      /**
       * Set by the parent {@link MineAndCollectTask} each tick: true once the SUFFICIENCY axis is covered
       * (inventory + nearby drops) but strict inventory is still short. While true, the subtask targets
       * drops only and never mines a new block, so it collects the already-counted drops instead of
       * over-mining. False restores normal mine-or-collect routing.
       */
      public void setCollectOnly(boolean collectOnly) {
         this.collectOnly = collectOnly;
         if (collectOnly && this.controller != null) {
            this.endProspectEpisode(this.controller, ProspectEndReason.INELIGIBLE);
         }
      }

      private void endProspectEpisode(PlayerEngineController mod, ProspectEndReason reason) {
         Consumer<BlockScanner.ProspectLease> cancel = mod == null
               ? ignored -> { }
               : lease -> mod.getBlockScanner().cancelProspect(lease);
         this.prospectEpisode.end(reason, cancel);
      }

      static boolean isProspectEligible(Block[] blocks, boolean collectOnly, boolean interactionPaused) {
         return blocks != null && blocks.length > 0 && !collectOnly && !interactionPaused;
      }

      enum ProspectEndReason {
         EMPTY_TARGETS,
         INELIGIBLE,
         SETTLING,
         ROUTE_AVAILABLE,
         PARENT_STOP,
         TASK_RESTART
      }

      @FunctionalInterface
      interface LeaseRefresher<L> {
         L refresh(L current, long episodeId);
      }

      static final class ProspectEpisodeLifecycle<L> {
         private L lease;
         private long episodeId;
         private boolean active;
         private ProspectEndReason lastEndReason;

         L enter(LeaseRefresher<L> refresher) {
            if (!this.active) {
               if (this.episodeId == Long.MAX_VALUE) {
                  throw new IllegalStateException("no-source episode id exhausted");
               }
               this.episodeId++;
               this.active = true;
            }
            this.lease = refresher.refresh(this.lease, this.episodeId);
            return this.lease;
         }

         void end(ProspectEndReason reason, Consumer<L> cancel) {
            L previous = this.lease;
            this.lease = null;
            this.active = false;
            this.lastEndReason = reason;
            if (previous != null) cancel.accept(previous);
         }

         L lease() {
            return this.lease;
         }

         long episodeId() {
            return this.episodeId;
         }

         boolean active() {
            return this.active;
         }

         ProspectEndReason lastEndReason() {
            return this.lastEndReason;
         }
      }

      public BlockPos miningPos() {
         return this.miningPos;
      }
   }
}
