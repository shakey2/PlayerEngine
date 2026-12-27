package com.player2.playerengine.tasks.entity;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.BotBehaviour;
import com.player2.playerengine.TaskCatalogue;
import com.player2.playerengine.automaton.api.entity.IInventoryProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.tasks.ResourceTask;
import com.player2.playerengine.tasks.base.Task;
import com.player2.playerengine.tasks.base.TaskSuspensionCause;
import com.player2.playerengine.tasks.base.TrackedTaskOutcomeProvider;
import com.player2.playerengine.tasks.base.TransientlyResumableTask;
import com.player2.playerengine.tasks.movement.FollowPlayerTask;
import com.player2.playerengine.tasks.movement.RunAwayFromPositionTask;
import com.player2.playerengine.util.ItemTarget;
import com.player2.playerengine.util.helpers.LookHelper;
import com.player2.playerengine.util.helpers.StorageHelper;
import com.player2.playerengine.util.helpers.WorldHelper;
import com.player2.playerengine.util.slots.Slot;
import com.player2.playerengine.util.time.TimerGame;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * Gives a fixed request to one player using an outstanding-item receipt as its resume checkpoint.
 * Confirmed drops are never restored on restart; after a transient interruption the same root obtains
 * and drops only the quantities still owed, rebuilding every child from live world/inventory state.
 */
public class GiveItemToPlayerTask extends Task
      implements TransientlyResumableTask, TrackedTaskOutcomeProvider {

   public enum Outcome {
      RUNNING(false, false, "running"),
      SUCCEEDED(true, true, "none"),
      TARGET_UNAVAILABLE(true, false, "target_unavailable"),
      ITEM_UNAVAILABLE(true, false, "item_unavailable"),
      TRANSFER_FAILED(true, false, "transfer_failed"),
      CANCELLED(true, false, "cancelled");

      private final boolean terminal;
      private final boolean successful;
      private final String controlledReason;

      Outcome(boolean terminal, boolean successful, String controlledReason) {
         this.terminal = terminal;
         this.successful = successful;
         this.controlledReason = controlledReason;
      }

      public boolean isTerminal() {
         return this.terminal;
      }

      public boolean isSuccessful() {
         return this.successful;
      }

      public String controlledReason() {
         return this.controlledReason;
      }
   }

   /** Pure receipt seam used by the deterministic resume regression test. */
   static final class DeliveryLedger {
      private final int[] requested;
      private final int[] outstanding;
      private boolean started;

      DeliveryLedger(int... requested) {
         Objects.requireNonNull(requested, "requested");
         this.requested = requested.clone();
         for (int count : this.requested) {
            if (count < 0) {
               throw new IllegalArgumentException("requested count must be non-negative");
            }
         }
         this.outstanding = this.requested.clone();
      }

      void begin() {
         this.started = true;
      }

      boolean hasStarted() {
         return this.started;
      }

      int size() {
         return this.outstanding.length;
      }

      int requestedAt(int index) {
         return this.requested[index];
      }

      int outstandingAt(int index) {
         return this.outstanding[index];
      }

      int confirmDrop(int index, int amount) {
         if (!this.started) {
            throw new IllegalStateException("delivery has not started");
         }
         if (amount < 0) {
            throw new IllegalArgumentException("confirmed amount must be non-negative");
         }
         int confirmed = Math.min(amount, this.outstanding[index]);
         this.outstanding[index] -= confirmed;
         return confirmed;
      }

      int totalRequested() {
         return sum(this.requested);
      }

      int totalOutstanding() {
         return sum(this.outstanding);
      }

      int totalDelivered() {
         return this.totalRequested() - this.totalOutstanding();
      }

      boolean isComplete() {
         return this.totalOutstanding() == 0;
      }

      private static int sum(int[] values) {
         int total = 0;
         for (int value : values) {
            total = Math.addExact(total, value);
         }
         return total;
      }
   }

   private final String playerName;
   private final ItemTarget[] targets;
   private final DeliveryLedger delivery;
   private final TimerGame throwTimeout = new TimerGame(0.4);
   private boolean behaviourPushed;
   private Outcome outcome = Outcome.RUNNING;

   public GiveItemToPlayerTask(String player, ItemTarget... targets) {
      this.playerName = Objects.requireNonNull(player, "player");
      Objects.requireNonNull(targets, "targets");
      this.targets = new ItemTarget[targets.length];
      int[] counts = new int[targets.length];
      for (int i = 0; i < targets.length; i++) {
         ItemTarget target = Objects.requireNonNull(targets[i], "target");
         counts[i] = target.getTargetCount();
         this.targets[i] = new ItemTarget(target, counts[i]);
      }
      this.delivery = new DeliveryLedger(counts);
   }

   @Override
   protected void onStart() {
      this.pushBehaviour();
   }

   @Override
   protected Task onTick() {
      if (this.outcome.isTerminal()) {
         return null;
      }

      PlayerEngineController mod = this.controller;
      Optional<Vec3> lastPos = mod.getEntityTracker().getPlayerMostRecentPosition(this.playerName);
      if (lastPos.isEmpty()) {
         this.failDelivery(Outcome.TARGET_UNAVAILABLE,
               "No nearby player found with username \"" + this.playerName + "\".");
         return null;
      }

      Vec3 targetPos = lastPos.get().add(0.0, 0.2F, 0.0);
      if (this.delivery.hasStarted()) {
         if (!this.delivery.isComplete()
               && !mod.getEntityTracker().isPlayerLoaded(this.playerName)) {
            this.failDelivery(Outcome.TARGET_UNAVAILABLE,
                  "The target player left before item delivery completed.");
            return null;
         }
         return this.tickDelivery(mod, targetPos);
      }

      if (!StorageHelper.itemTargetsMet(mod, this.targets)) {
         if (this.stoppedResourceAttempt()) {
            this.failDelivery(Outcome.ITEM_UNAVAILABLE,
                  "The resource attempt stopped before the requested delivery items were obtained.");
            return null;
         }
         this.setDebugState("Collecting resources...");
         return this.createResourceTask(this.targets);
      }

      if (targetPos.closerThan(mod.getPlayer().position(), 4.0)) {
         if (!mod.getEntityTracker().isPlayerLoaded(this.playerName)) {
            this.failDelivery(Outcome.TARGET_UNAVAILABLE,
                  "The target player left before item delivery began.");
            return null;
         }

         Player player = mod.getEntityTracker().getPlayerEntity(this.playerName).orElse(null);
         if (player == null) {
            this.failDelivery(Outcome.TARGET_UNAVAILABLE,
                  "The target player became unavailable before item delivery began.");
            return null;
         }
         if ((player.blockPosition().getY() <= mod.getPlayer().blockPosition().getY()
               || player.position().distanceTo(mod.getPlayer().position()) <= 0.5)
               && LookHelper.seesPlayer(player, mod.getPlayer(), 6.0)) {
            this.delivery.begin();
            this.throwTimeout.reset();
         }
      }

      this.setDebugState("Going to player...");
      return new FollowPlayerTask(this.playerName, 0.5);
   }

   private Task tickDelivery(PlayerEngineController mod, Vec3 targetPos) {
      ItemTarget[] outstanding = this.outstandingTargets();
      if (outstanding.length > 0 && !StorageHelper.itemTargetsMet(mod, outstanding)) {
         if (this.stoppedResourceAttempt()) {
            this.failDelivery(Outcome.ITEM_UNAVAILABLE,
                  "The resource attempt stopped before the remaining delivery items were obtained.");
            return null;
         }
         this.setDebugState("Collecting remaining delivery items...");
         return this.createResourceTask(outstanding);
      }

      this.setDebugState("Throwing items");
      if (!this.throwTimeout.elapsed()) {
         return null;
      }
      this.throwTimeout.reset();
      LookHelper.lookAt(mod, targetPos);

      for (int i = 0; i < this.delivery.size(); i++) {
         int neededToThrow = this.delivery.outstandingAt(i);
         if (neededToThrow <= 0) {
            continue;
         }
         ItemTarget target = new ItemTarget(this.targets[i], neededToThrow);
         Optional<Slot> slot = this.findSlotToThrow(mod, target);
         if (slot.isPresent()) {
            if (this.throwFromSlot(mod, slot.get(), neededToThrow, i)
                  || this.outcome.isTerminal()) {
               return null;
            }
         }
      }

      if (!this.delivery.isComplete()) {
         return null;
      }

      this.throwTimeout.forceElapse();
      if (!targetPos.closerThan(mod.getPlayer().position(), 4.0)) {
         mod.log("Finished giving items.");
         this.completeSuccessfully();
         return null;
      }
      return new RunAwayFromPositionTask(6.0, WorldHelper.toBlockPos(targetPos));
   }

   private Task createResourceTask(ItemTarget[] desired) {
      Task task = TaskCatalogue.getSquashedItemTask(desired);
      if (task == null) {
         this.failDelivery(Outcome.ITEM_UNAVAILABLE,
               "No resource task can obtain the remaining delivery items.");
      }
      return task;
   }

   private boolean stoppedResourceAttempt() {
      Task child = this.getSub();
      return child instanceof ResourceTask && child.stopped();
   }

   private ItemTarget[] outstandingTargets() {
      List<ItemTarget> outstanding = new ArrayList<>();
      for (int i = 0; i < this.delivery.size(); i++) {
         int count = this.delivery.outstandingAt(i);
         if (count > 0) {
            outstanding.add(new ItemTarget(this.targets[i], count));
         }
      }
      return outstanding.toArray(ItemTarget[]::new);
   }

   private Optional<Slot> findSlotToThrow(PlayerEngineController mod, ItemTarget target) {
      LivingEntityInventory inventory = ((IInventoryProvider)mod.getEntity()).getLivingInventory();
      List<Slot> slots = mod.getItemStorage().getSlotsWithItemPlayerInventory(true, target.getMatches());
      slots.sort(Comparator.comparingInt(slot -> this.isEquippedArmorSlot(inventory, slot) ? 0 : 1));
      return slots.stream().filter(slot -> !StorageHelper.getItemStackInSlot(slot).isEmpty()).findFirst();
   }

   private boolean isEquippedArmorSlot(LivingEntityInventory inventory, Slot slot) {
      return slot.getInventory() == inventory.armor;
   }

   /**
    * Debits first, rolls the debit back if spawning fails, then records the physical receipt before
    * nonessential pickup-delay and slot-action bookkeeping. A resumed root can therefore never repay
    * quantities whose world spawn returned successfully.
    */
   private boolean throwFromSlot(PlayerEngineController mod, Slot slot, int amount, int receiptIndex) {
      if (amount <= 0) {
         return false;
      }
      ItemStack stack = StorageHelper.getItemStackInSlot(slot);
      if (stack.isEmpty()) {
         return false;
      }
      int amountToThrow = Math.min(amount, stack.getCount());
      ItemStack original = stack.copy();
      ItemStack dropping = original.copy();
      dropping.setCount(amountToThrow);
      ItemStack remaining = original.copy();
      remaining.shrink(amountToThrow);
      LivingEntity entity = mod.getPlayer();
      boolean receiptConfirmed = false;
      try {
         this.writeStackToSlot(mod, slot, remaining);
         ItemEntity dropped = entity.spawnAtLocation(dropping, 0.5F);
         if (dropped == null) {
            this.restoreStackToSlot(mod, slot, original);
            this.failDelivery(Outcome.TRANSFER_FAILED,
                  "The item transfer could not create a world drop, so its inventory debit was rolled back.");
            return false;
         }
         if (!this.hasLiveDropReceipt(entity, dropped)) {
            dropped.discard();
            this.restoreStackToSlot(mod, slot, original);
            this.failDelivery(Outcome.TRANSFER_FAILED,
                  "The item transfer returned without a live world-drop receipt.");
            return false;
         }

         this.delivery.confirmDrop(receiptIndex, amountToThrow);
         receiptConfirmed = true;
         dropped.setPickUpDelay(40);
         mod.getSlotHandler().registerSlotAction();
         return true;
      } catch (RuntimeException exception) {
         if (!receiptConfirmed) {
            this.restoreStackToSlot(mod, slot, original);
         }
         this.failDelivery(Outcome.TRANSFER_FAILED,
               "The item transfer stopped at a guarded world/inventory boundary.");
         return false;
      }
   }

   private boolean hasLiveDropReceipt(LivingEntity entity, ItemEntity dropped) {
      return entity.level().getEntity(dropped.getId()) == dropped;
   }

   private void restoreStackToSlot(PlayerEngineController mod, Slot slot, ItemStack original) {
      try {
         this.writeStackToSlot(mod, slot, original);
      } catch (RuntimeException ignored) {
         // The task terminalizes below. Never retry a transfer whose physical receipt is uncertain.
      }
   }

   private void writeStackToSlot(PlayerEngineController mod, Slot slot, ItemStack stack) {
      LivingEntityInventory inventory = ((IInventoryProvider)mod.getEntity()).getLivingInventory();
      ItemStack replacement = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
      if (slot.getInventory() == inventory.armor) {
         EquipmentSlot armorSlot = equipmentSlotForArmorIndex(slot.getIndex());
         if (armorSlot != null) {
            mod.getPlayer().setItemSlot(armorSlot, replacement);
         } else {
            slot.getInventory().set(slot.getIndex(), replacement);
         }
      } else if (slot.getInventory() == inventory.main) {
         inventory.main.set(slot.getIndex(), replacement);
      } else if (slot.getInventory() == inventory.offHand) {
         inventory.offHand.set(slot.getIndex(), replacement);
      } else {
         slot.getInventory().set(slot.getIndex(), replacement);
      }
   }

   private static EquipmentSlot equipmentSlotForArmorIndex(int armorIndex) {
      for (EquipmentSlot slot : new EquipmentSlot[] {
            EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD
      }) {
         if (slot.getIndex() == armorIndex) {
            return slot;
         }
      }
      return null;
   }

   @Override
   public boolean prepareForTransientResume(TaskSuspensionCause cause) {
      Objects.requireNonNull(cause, "cause");
      if (this.outcome.isTerminal()) {
         return false;
      }
      this.quiesceMovement();
      return true;
   }

   @Override
   public void onTransientResumeAbandoned() {
      this.terminalize(Outcome.CANCELLED);
      this.quiesceMovement();
   }

   @Override
   public void afterChildrenStopped() {
      this.popBehaviour();
      this.quiesceMovement();
   }

   @Override
   protected void onStop(Task interruptTask) {
      this.terminalize(Outcome.CANCELLED);
      this.quiesceMovement();
   }

   private void pushBehaviour() {
      if (this.behaviourPushed || this.controller == null) {
         return;
      }
      BotBehaviour botBehaviour = this.controller.getBehaviour();
      botBehaviour.push();
      this.behaviourPushed = true;
      try {
         botBehaviour.addProtectedItems(ItemTarget.getMatches(this.targets));
      } catch (RuntimeException exception) {
         this.popBehaviour();
         throw exception;
      }
   }

   private void popBehaviour() {
      if (!this.behaviourPushed || this.controller == null) {
         return;
      }
      this.controller.getBehaviour().pop();
      this.behaviourPushed = false;
   }

   private void quiesceMovement() {
      if (this.controller == null || this.controller.getBaritone() == null) {
         return;
      }
      this.controller.getBaritone().getPathingBehavior().forceCancel();
      this.controller.getBaritone().getInputOverrideHandler().clearAllKeys();
      if (this.controller.getBaritone().getCustomGoalProcess().isActive()) {
         this.controller.getBaritone().getCustomGoalProcess().onLostControl();
      }
   }

   private void completeSuccessfully() {
      if (this.terminalize(Outcome.SUCCEEDED)) {
         this.stop();
      }
   }

   private void failDelivery(Outcome failure, String debugReason) {
      if (!failure.isTerminal() || failure.isSuccessful() || failure == Outcome.CANCELLED) {
         throw new IllegalArgumentException("not a delivery failure outcome: " + failure);
      }
      if (this.terminalize(failure)) {
         super.fail(debugReason);
      }
   }

   private boolean terminalize(Outcome next) {
      Objects.requireNonNull(next, "next");
      if (this.outcome != Outcome.RUNNING) {
         return false;
      }
      this.outcome = next;
      return true;
   }

   public Outcome outcome() {
      return this.outcome;
   }

   public int totalRequested() {
      return this.delivery.totalRequested();
   }

   public int totalDelivered() {
      return this.delivery.totalDelivered();
   }

   @Override
   public boolean isFinished() {
      return this.outcome.isTerminal();
   }

   @Override
   public boolean isTerminal() {
      return this.outcome.isTerminal();
   }

   @Override
   public boolean isSuccessful() {
      return this.outcome.isSuccessful();
   }

   @Override
   public String controlledReason() {
      return this.outcome.controlledReason();
   }

   @Override
   protected boolean isEqual(Task other) {
      return other instanceof GiveItemToPlayerTask task
            && task.playerName.equals(this.playerName)
            && Arrays.equals(task.targets, this.targets);
   }

   @Override
   protected String toDebugString() {
      return "Giving items to " + this.playerName;
   }
}
