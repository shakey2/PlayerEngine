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

package com.player2.playerengine.automaton.api.entity;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.utils.IBucketAccessor;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardDispatcher;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardPort;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardRequest;
import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import com.player2.playerengine.commands.CompanionBlockObservationBridge;
import com.mojang.logging.LogUtils;
import java.util.Objects;
import java.util.Optional;

import com.player2.playerengine.util.EnchantmentUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.effect.MobEffectUtil;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ClipContext.Fluid;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BucketPickup;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEvent.Context;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult.Type;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

public class LivingEntityInteractionManager {
   private static final Logger LOGGER = LogUtils.getLogger();
   protected Level world;
   protected final LivingEntity livingEntity;
   private GameType gameMode = GameType.SURVIVAL;
   @Nullable
   private GameType previousGameMode;
   private boolean mining;
   private int startMiningTime;
   private BlockPos miningPos = BlockPos.ZERO;
   private int tickCounter;
   private boolean failedToMine;
   private BlockPos failedMiningPos = BlockPos.ZERO;
   private int failedStartMiningTime;
   private int blockBreakingProgress = -1;
   private boolean brokeBlock;

   private Object blockBreakWitnessOwner;
   private BlockBreakWitness blockBreakWitness;

   /** Owner-scoped evidence around this entity's real break; no world or inventory simulation. */
   public static final class BlockBreakWitness {
      private final BlockPos position;
      private final java.util.function.BooleanSupplier guard;
      private final java.util.function.Consumer<java.util.List<net.minecraft.world.entity.item.ItemEntity>> drops;
      private java.util.Set<java.util.UUID> before = java.util.Set.of();
      private boolean removed;
      private boolean uncertain;

      private BlockBreakWitness(BlockPos position, java.util.function.BooleanSupplier guard,
            java.util.function.Consumer<java.util.List<net.minecraft.world.entity.item.ItemEntity>> drops) {
         this.position = position.immutable();
         this.guard = java.util.Objects.requireNonNull(guard);
         this.drops = java.util.Objects.requireNonNull(drops);
      }
      private boolean begin(Level world, BlockPos requested) {
         if (!position.equals(requested) || removed || uncertain) return false;
         try {
            return guard.getAsBoolean();
         } catch (RuntimeException unavailable) {
            uncertain = true; // Owning task reports this typed uncertainty before another mutation.
            return false;
         }
      }
      private void beforeDrops(Level world) {
         try {
            var existing = world.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                  new net.minecraft.world.phys.AABB(position).inflate(1.5));
            if (existing.size() > 64) { uncertain = true; return; }
            before = existing.stream().map(net.minecraft.world.entity.item.ItemEntity::getUUID)
                  .collect(java.util.stream.Collectors.toUnmodifiableSet());
         } catch (RuntimeException unavailable) {
            uncertain = true;
         }
      }
      private void afterDrops(Level world, boolean normalReturn) {
         uncertain |= !normalReturn;
         if (!removed || uncertain) return;
         try {
            var created = world.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                  new net.minecraft.world.phys.AABB(position).inflate(1.5),
                  entity -> !entity.isRemoved() && !before.contains(entity.getUUID()));
            if (created.size() > 64) { uncertain = true; return; }
            drops.accept(java.util.List.copyOf(created));
         } catch (RuntimeException unavailable) {
            uncertain = true; // Preserve the original break result/exception; never credit this receipt.
         }
      }
      public boolean removed() { return removed; }
      public boolean uncertain() { return uncertain; }
   }

   public BlockBreakWitness watchBlockBreak(Object owner, BlockPos position,
         java.util.function.BooleanSupplier guard,
         java.util.function.Consumer<java.util.List<net.minecraft.world.entity.item.ItemEntity>> drops) {
      if (blockBreakWitnessOwner != null && blockBreakWitnessOwner != owner) {
         throw new IllegalStateException("block break witness already owned");
      }
      java.util.Objects.requireNonNull(owner);
      BlockBreakWitness prepared = new BlockBreakWitness(position, guard, drops);
      blockBreakWitnessOwner = owner;
      blockBreakWitness = prepared;
      return blockBreakWitness;
   }

   public void clearBlockBreakWitness(Object owner) {
      if (blockBreakWitnessOwner == owner) {
         blockBreakWitnessOwner = null;
         blockBreakWitness = null;
         resetMiningState(); // Deferred STOP_DESTROY_BLOCK work must not finish after owner detach.
      }
   }

   public LivingEntityInteractionManager(LivingEntity livingEntity) {
      this.livingEntity = livingEntity;
      this.world = livingEntity.level();
   }

   public GameType getGameMode() {
      return this.gameMode;
   }

   @Nullable
   public GameType getPreviousGameMode() {
      return this.previousGameMode;
   }

   public boolean isSurvivalLike() {
      return this.gameMode.isSurvival();
   }

   public boolean isCreative() {
      return this.gameMode.isCreative();
   }

   public void update() {
      this.tickCounter++;
      if (this.failedToMine) {
         BlockState blockState = this.world.getBlockState(this.failedMiningPos);
         if (blockState.isAir()) {
            this.failedToMine = false;
         } else {
            float f = this.continueMining(blockState, this.failedMiningPos, this.failedStartMiningTime);
            if (f >= 1.0F) {
               this.failedToMine = false;
               this.tryBreakBlock(this.failedMiningPos);
            }
         }
      } else if (this.mining) {
         BlockState blockState = this.world.getBlockState(this.miningPos);
         if (blockState.isAir()) {
            this.world.destroyBlockProgress(this.livingEntity.getId(), this.miningPos, -1);
            this.blockBreakingProgress = -1;
            this.mining = false;
         } else {
            this.continueMining(blockState, this.miningPos, this.startMiningTime);
         }
      }
   }

   /** The dig waits: the next tick doesn't count for the block in work. */
   public void holdMining() {
      if (this.mining) this.startMiningTime++;
      if (this.failedToMine) this.failedStartMiningTime++;
   }

   private float continueMining(BlockState state, BlockPos pos, int progress) {
      int i = this.tickCounter - progress;
      float f = this.calcBlockBreakingDelta(state, this.livingEntity, this.livingEntity.level(), pos) * (i + 1);
      int j = (int)(f * 10.0F);
      if (j != this.blockBreakingProgress) {
         this.world.destroyBlockProgress(this.livingEntity.getId(), pos, j);
         this.blockBreakingProgress = j;
      }

      return f;
   }

   private void method_41250(BlockPos pos, boolean bl, int i, String string) {
   }

   public void processBlockBreakingAction(BlockPos pos, Action action, Direction direction, int worldHeight, int i) {
      if (this.livingEntity.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) > Mth.square((double)6.0F)) {
         this.method_41250(pos, false, i, "too far");
      } else if (pos.getY() >= worldHeight) {
         this.method_41250(pos, false, i, "too high");
      } else if (action == Action.START_DESTROY_BLOCK) {
         if (this.isCreative()) {
            this.finishMining(pos, i, "creative destroy");
            return;
         }

         this.startMiningTime = this.tickCounter;
         float f = 1.0F;
         BlockState blockState = this.world.getBlockState(pos);
         if (!blockState.isAir()) {
            f = this.calcBlockBreakingDelta(blockState, this.livingEntity, this.livingEntity.level(), pos);
         }

         if (!blockState.isAir() && f >= 1.0F) {
            this.finishMining(pos, i, "insta mine");
         } else {
            if (this.mining) {
               this.method_41250(pos, false, i, "abort destroying since another started (client insta mine, server disagreed)");
            }

            this.mining = true;
            this.miningPos = pos.immutable();
            this.brokeBlock = true;
            int j = (int)(f * 10.0F);
            this.world.destroyBlockProgress(this.livingEntity.getId(), pos, j);
            this.method_41250(pos, true, i, "actual start of destroying");
            this.blockBreakingProgress = j;
         }
      } else if (action == Action.STOP_DESTROY_BLOCK) {
         if (pos.equals(this.miningPos)) {
            int k = this.tickCounter - this.startMiningTime;
            BlockState blockStatex = this.world.getBlockState(pos);
            if (!blockStatex.isAir()) {
               float g = this.calcBlockBreakingDelta(blockStatex, this.livingEntity, this.livingEntity.level(), pos) * (k + 1);
               if (g >= 0.7F) {
                  this.mining = false;
                  this.world.destroyBlockProgress(this.livingEntity.getId(), pos, -1);
                  this.finishMining(pos, i, "destroyed");
                  return;
               }

               if (!this.failedToMine) {
                  this.mining = false;
                  this.failedToMine = true;
                  this.failedMiningPos = pos;
                  this.failedStartMiningTime = this.startMiningTime;
               }
            }
         }

         this.method_41250(pos, true, i, "stopped destroying");
      } else if (action == Action.ABORT_DESTROY_BLOCK) {
         this.mining = false;
         if (!Objects.equals(this.miningPos, pos)) {
            LOGGER.warn("Mismatch in destroy block pos: {} {}", this.miningPos, pos);
            this.world.destroyBlockProgress(this.livingEntity.getId(), this.miningPos, -1);
            this.method_41250(pos, true, i, "aborted mismatched destroying");
         }

         this.world.destroyBlockProgress(this.livingEntity.getId(), pos, -1);
         this.method_41250(pos, true, i, "aborted destroying");
      }
   }

   public float calcBlockBreakingDelta(BlockState state, LivingEntity player, BlockGetter world, BlockPos pos) {
      float f = state.getDestroySpeed(world, pos);
      if (f == -1.0F) {
         return 0.0F;
      } else {
         int i = this.canHarvest(state, player.getItemInHand(InteractionHand.MAIN_HAND)) ? 30 : 100;
         return this.getBlockBreakingSpeed(player, state) / f / i;
      }
   }

   public boolean canHarvest(BlockState state, ItemStack heldItem) {
      return !state.requiresCorrectToolForDrops() || heldItem.isCorrectToolForDrops(state);
   }

   public float getBlockBreakingSpeed(LivingEntity entity, BlockState block) {
      float f = this.livingEntity.getItemInHand(InteractionHand.MAIN_HAND).getDestroySpeed(block);
      if (f > 1.0F) {
         ItemStack itemStack = this.livingEntity.getItemInHand(InteractionHand.MAIN_HAND);
         int i = EnchantmentUtils.getEnchantmentLevel(itemStack, Enchantments.EFFICIENCY);
         if (i > 0 && !itemStack.isEmpty()) {
            f += i * i + 1;
         }
      }

      if (MobEffectUtil.hasDigSpeed(entity)) {
         f *= 1.0F + (MobEffectUtil.getDigSpeedAmplification(entity) + 1) * 0.2F;
      }

      if (entity.hasEffect(MobEffects.DIG_SLOWDOWN)) {
         f *= switch (entity.getEffect(MobEffects.DIG_SLOWDOWN).getAmplifier()) {
            case 0 -> 0.3F;
            case 1 -> 0.09F;
            case 2 -> 0.0027F;
            default -> 8.1E-4F;
         };
      }

      if (entity.isEyeInFluid(FluidTags.WATER) && EnchantmentUtils.getEnchantmentLevel(entity.getItemBySlot(EquipmentSlot.HEAD), Enchantments.AQUA_AFFINITY)!=0) {
         f /= 5.0F;
      }

      if (!entity.onGround()) {
         f /= 5.0F;
      }

      return f;
   }

   public void finishMining(BlockPos pos, int i, String reason) {
      if (this.tryBreakBlock(pos)) {
         this.method_41250(pos, true, i, reason);
      } else {
         this.method_41250(pos, false, i, reason);
      }
   }

   public boolean tryBreakBlock(BlockPos pos) {
      BlockBreakWitness witness = this.blockBreakWitness;
      if (witness == null) return tryBreakBlockUnobserved(pos, null);
      if (!witness.begin(this.world, pos)) return false;
      boolean normalReturn = false;
      try {
         boolean result = tryBreakBlockUnobserved(pos, witness);
         normalReturn = true;
         return result;
      } finally {
         // Captures drop identity before AutomatoneEntity's subsequent passive pickup can consume it.
         witness.uncertain |= !normalReturn;
      }
   }

   private boolean tryBreakBlockUnobserved(BlockPos pos, @Nullable BlockBreakWitness witness) {
      BlockState blockState = this.world.getBlockState(pos);
      BlockEntity blockEntity = this.world.getBlockEntity(pos);
      Block block = blockState.getBlock();
      if (block instanceof GameMasterBlock) {
         this.world.sendBlockUpdated(pos, blockState, blockState, 3);
         return false;
      } else {
         this.world.gameEvent(GameEvent.BLOCK_DESTROY, pos, Context.of(this.livingEntity, blockState));
         boolean bl = this.world.removeBlock(pos, false);
         if (bl) {
            if (witness != null) witness.removed = true;
            block.destroy(this.world, pos, blockState);
            CompanionBlockObservationBridge.exactSuccess(this.livingEntity, pos);
         }

         if (this.isCreative()) {
            return true;
         } else {
            ItemStack itemStack = this.livingEntity.getMainHandItem();
            ItemStack itemStack2 = itemStack.copy();
            // Vanilla parity (ServerPlayerGameMode.destroyBlock): a survival break drops loot ONLY when the
            // held tool can harvest the block for drops. Automatone previously hardcoded this true, so a
            // wrong/insufficient tool break (e.g. bare-handed stone) fabricated a drop that vanilla never
            // gives. Gate on the class's own canHarvest predicate, captured on the pre-mineBlock copy
            // (itemStack2) so durability mutation does not affect the harvest check. block.destroy and
            // mineBlock stay unconditional (the block is still removed and tool durability still applies);
            // only the loot drop is gated, and HAND-requirement blocks (!requiresCorrectToolForDrops) still
            // drop because canHarvest returns true for them.
            boolean bl2 = this.canHarvest(blockState, itemStack2);
            itemStack.getItem().mineBlock(itemStack, this.world, blockState, pos, this.livingEntity);
            if (bl && bl2) {
               PlayerEngineController controller =
                     PlayerEngineController.staticControllers.get(this.livingEntity.getUUID());
               Optional<CompanionExperienceRewardPort> rewardPort = controller == null
                     ? Optional.empty() : controller.companionExperienceRewardPort();
               if (rewardPort.isEmpty() || !(this.world instanceof ServerLevel serverLevel)) {
                  this.dropResourcesObserved(blockState, pos, blockEntity, itemStack2, witness);
               } else {
                  Vec3 center = Vec3.atCenterOf(pos);
                  VanillaExperienceCapture.Scope capture = VanillaExperienceCapture.open(
                        serverLevel, center, CompanionExperienceRewardRequest.Source.MINING);
                  try (capture) {
                     this.dropResourcesObserved(blockState, pos, blockEntity, itemStack2, witness);
                  }
                  CompanionExperienceRewardDispatcher.dispatch(
                        controller, rewardPort.get(), capture, serverLevel, center,
                        CompanionExperienceRewardRequest.Source.MINING);
               }
            }

            return true;
         }
      }
   }

   private void dropResourcesObserved(BlockState state, BlockPos pos, @Nullable BlockEntity blockEntity,
         ItemStack tool, @Nullable BlockBreakWitness witness) {
      if (witness != null) witness.beforeDrops(this.world);
      boolean normalReturn = false;
      try {
         Block.dropResources(state, this.world, pos, blockEntity, this.livingEntity, tool);
         normalReturn = true;
      } finally {
         // Only entities created by the actual loot call are eligible; earlier game-event drops are excluded.
         if (witness != null) witness.afterDrops(this.world, normalReturn);
      }
   }

   public InteractionResult interactItem(LivingEntity player, Level world, ItemStack stack, InteractionHand hand) {
      if (this.gameMode == GameType.SPECTATOR) {
         return InteractionResult.PASS;
      } else {
         int i = stack.getCount();
         int j = stack.getDamageValue();

         try {
            InteractionResultHolder<ItemStack> typedActionResult;
            if (stack.getItem() instanceof BucketItem bucketItem) {
               typedActionResult = this.useBucket(bucketItem, world, player, hand);
            } else {
               typedActionResult = stack.use(world, null, hand);
            }

            ItemStack itemStack = (ItemStack)typedActionResult.getObject();
            if (itemStack == stack && itemStack.getCount() == i && itemStack.getUseDuration(player) <= 0 && itemStack.getDamageValue() == j) {
               return typedActionResult.getResult();
            } else if (typedActionResult.getResult() == InteractionResult.FAIL && itemStack.getUseDuration(player) > 0 && !player.isUsingItem()) {
               return typedActionResult.getResult();
            } else {
               if (stack != itemStack) {
                  player.setItemInHand(hand, itemStack);
               }

               if (this.isCreative() && itemStack != ItemStack.EMPTY) {
                  itemStack.setCount(i);
                  if (itemStack.isDamageableItem() && itemStack.getDamageValue() != j) {
                     itemStack.setDamageValue(j);
                  }
               }

               if (itemStack.isEmpty()) {
                  player.setItemInHand(hand, ItemStack.EMPTY);
               }

               return typedActionResult.getResult();
            }
         } catch (Exception var10) {
            return InteractionResult.PASS;
         }
      }
   }

   public InteractionResultHolder<ItemStack> useBucket(BucketItem bucket, Level world, LivingEntity user, InteractionHand hand) {
      ItemStack itemStack = user.getItemInHand(hand);
      BlockHitResult blockHitResult = raycast(world, user, ((IBucketAccessor)bucket).getFluid() == Fluids.EMPTY ? Fluid.SOURCE_ONLY : Fluid.NONE);
      if (blockHitResult.getType() == Type.MISS) {
         return InteractionResultHolder.pass(itemStack);
      } else if (blockHitResult.getType() != Type.BLOCK) {
         return InteractionResultHolder.pass(itemStack);
      } else {
         BlockPos blockPos = blockHitResult.getBlockPos();
         Direction direction = blockHitResult.getDirection();
         BlockPos blockPos2 = blockPos.relative(direction);
         if (((IBucketAccessor)bucket).getFluid() == Fluids.EMPTY) {
            BlockState blockState = world.getBlockState(blockPos);
            if (blockState.getBlock() instanceof BucketPickup) {
               BucketPickup fluidDrainable = (BucketPickup)blockState.getBlock();
               ItemStack itemStack2 = fluidDrainable.pickupBlock(null, world, blockPos, blockState);
                if (!itemStack2.isEmpty()) {
                  fluidDrainable.getPickupSound().ifPresent(sound -> user.playSound(sound, 1.0F, 1.0F));
                  world.gameEvent(user, GameEvent.FLUID_PICKUP, blockPos);
                   ItemStack itemStack3 = exchangeStack(itemStack, user, itemStack2);
                   CompanionBlockObservationBridge.exactSuccess(user, blockPos);
                   return InteractionResultHolder.sidedSuccess(itemStack3, world.isClientSide());
               }
            }

            return InteractionResultHolder.fail(itemStack);
         } else {
            BlockState blockState = world.getBlockState(blockPos);
            BlockPos blockPos3 = blockState.getBlock() instanceof LiquidBlockContainer && ((IBucketAccessor)bucket).getFluid() == Fluids.WATER
               ? blockPos
               : blockPos2;
            BlockState beforeTarget = world.getBlockState(blockPos3);
            BlockState beforeRedirect = blockPos3.equals(blockPos2)
                  ? beforeTarget : world.getBlockState(blockPos2);
            if (bucket.emptyContents(null, world, blockPos3, blockHitResult)) {
               bucket.checkExtraContent(null, world, itemStack, blockPos3);
               boolean targetChanged = !world.getBlockState(blockPos3).equals(beforeTarget);
               boolean redirectChanged = !blockPos3.equals(blockPos2)
                     && !world.getBlockState(blockPos2).equals(beforeRedirect);
               if (targetChanged) {
                  CompanionBlockObservationBridge.exactSuccess(user, blockPos3);
               }
               if (redirectChanged) {
                  CompanionBlockObservationBridge.exactSuccess(user, blockPos2);
               }
               if (!targetChanged && !redirectChanged) {
                  CompanionBlockObservationBridge.markDirty(user, blockPos3, blockPos2);
               }
               return InteractionResultHolder.sidedSuccess(new ItemStack(Items.BUCKET), world.isClientSide());
            } else {
               return InteractionResultHolder.fail(itemStack);
            }
         }
      }
   }

   public boolean canPlaceOn(LivingEntity entity, BlockPos pos, Direction facing, ItemStack stack) {
      BlockPos blockPos = pos.relative(facing.getOpposite());
      BlockInWorld cachedBlockPosition = new BlockInWorld(entity.level(), blockPos, false);
      return stack.canPlaceOnBlockInAdventureMode(cachedBlockPosition);
   }

   protected static BlockHitResult raycast(Level world, LivingEntity player, Fluid fluidHandling) {
      float f = player.getXRot();
      float g = player.getYRot();
      Vec3 vec3d = player.getEyePosition();
      float h = Mth.cos(-g * (float) (Math.PI / 180.0) - (float) Math.PI);
      float i = Mth.sin(-g * (float) (Math.PI / 180.0) - (float) Math.PI);
      float j = -Mth.cos(-f * (float) (Math.PI / 180.0));
      float k = Mth.sin(-f * (float) (Math.PI / 180.0));
      float l = i * j;
      float n = h * j;
      double d = 5.0;
      Vec3 vec3d2 = vec3d.add(l * 5.0, k * 5.0, n * 5.0);
      return world.clip(new ClipContext(vec3d, vec3d2, net.minecraft.world.level.ClipContext.Block.OUTLINE, fluidHandling, player));
   }

   public static ItemStack exchangeStack(ItemStack inputStack, LivingEntity player, ItemStack outputStack) {
      inputStack.shrink(1);
      if (inputStack.isEmpty()) {
         return outputStack;
      } else {
         if (!((IInventoryProvider)player).getLivingInventory().insertStack(outputStack)) {
            player.spawnAtLocation(outputStack);
         }

         return inputStack;
      }
   }

   public boolean shouldCancelInteraction() {
      return false;
   }

   public InteractionResult interactBlock(LivingEntity player, Level world, ItemStack stack, InteractionHand hand, BlockHitResult hitResult) {
      BlockPos blockPos = hitResult.getBlockPos();
      BlockState blockState = world.getBlockState(blockPos);
      if (!blockState.getBlock().isEnabled(world.enabledFeatures())) {
         return InteractionResult.FAIL;
      } else {
         boolean bl = !player.getMainHandItem().isEmpty() || !player.getOffhandItem().isEmpty();
         boolean bl2 = this.shouldCancelInteraction() && bl;
         ItemStack itemStack = stack.copy();
         // The automaton entity is a LivingEntity (AutomatoneEntity), NOT a Player, so we pass null
         // here exactly as before -- the block impls that matter for the bot (door/button/lever toggle)
         // are null-player safe.
         //
         // MC 1.21 split the old unified BlockState.use() into useItemOn (item path) and useWithoutItem
         // (empty-hand / default block interaction -- this is where the DOOR/button/lever toggle lives).
         // The original port only called useItemOn, so the bot could never open doors. We now add the
         // useWithoutItem fallback, mirroring vanilla ServerPlayerGameMode.useItemOn.
         //
         // The two calls are in SEPARATE try blocks on purpose: NeoForge's BlockStateBase.useItemOn
         // wrapper dereferences the player (player.getItemInHand(hand).copy()) before reaching the block,
         // so with a null player it NPEs. If both calls shared one try, that NPE would skip the
         // useWithoutItem fallback and doors would still never open on NeoForge. By isolating it, a
         // useItemOn NPE leaves itemResult at its PASS_TO_DEFAULT default and we still attempt the
         // door toggle. (On Fabric/vanilla useItemOn returns PASS_TO_DEFAULT cleanly with a null player.)
         // FenceGateBlock.useWithoutItem reads the player's direction before it opens: with the null player it only
         // ever closed. So a gate is turned here.
         if (!bl2 && blockState.getBlock() instanceof FenceGateBlock) {
            setGateOpen(world, player, blockPos, blockState, !blockState.getValue(FenceGateBlock.OPEN));
            CompanionBlockObservationBridge.markDirty(player, blockPos);
            return InteractionResult.SUCCESS;
         }
         if (!bl2) {
            ItemInteractionResult itemResult = ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
            try {
               itemResult = blockState.useItemOn(stack, world, null, hand, hitResult);
               if (itemResult.consumesAction()) {
                  CompanionBlockObservationBridge.markDirty(
                        player, blockPos, blockPos.relative(hitResult.getDirection()));
                  return itemResult.result();
               }
            } catch (NullPointerException var15) {
            }

            if (itemResult == ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION && hand == InteractionHand.MAIN_HAND) {
               try {
                  InteractionResult blockResult = blockState.useWithoutItem(world, null, hitResult);
                  if (blockResult.consumesAction()) {
                     CompanionBlockObservationBridge.markDirty(player, blockPos);
                     return blockResult;
                  }
               } catch (NullPointerException var14) {
               }
            }
         }

         if (!stack.isEmpty()) {
            final LivingEntity placer = player;
            final @Nullable Player vanillaPlayer = player instanceof Player p ? p : null;
            UseOnContext itemUsageContext = new UseOnContext(player.level(), vanillaPlayer, hand, player.getItemInHand(hand), hitResult) {
               @Override
               public Direction getHorizontalDirection() {
                  if (vanillaPlayer != null) {
                     return super.getHorizontalDirection();
                  }
                  return Direction.fromYRot(placer.getYRot());
               }

               @Override
               public float getRotation() {
                  if (vanillaPlayer != null) {
                     return super.getRotation();
                  }
                  return placer.getYRot();
               }

               @Override
               public boolean isSecondaryUseActive() {
                  return placer.isShiftKeyDown();
               }
            };
            InteractionResult actionResult2;
            boolean trackLivingForPlacement = vanillaPlayer == null;
            if (trackLivingForPlacement) {
               LivingEntityPlacementContext.push(player);
            }
            try {
               if (this.isCreative()) {
                  int i = stack.getCount();
                  actionResult2 = stack.useOn(itemUsageContext);
                  stack.setCount(i);
               } else {
                  actionResult2 = stack.useOn(itemUsageContext);
               }
            } finally {
               if (trackLivingForPlacement) {
                  LivingEntityPlacementContext.pop();
               }
            }

            if (actionResult2.consumesAction()) {
               CompanionBlockObservationBridge.markDirty(
                     player, blockPos, blockPos.relative(hitResult.getDirection()));
            }
            return actionResult2;
         } else {
            return InteractionResult.PASS;
         }
      }
   }

   /** As the block does it for a player: an opened gate swings away from whoever opens it. */
   public static void setGateOpen(Level world, LivingEntity by, BlockPos pos, BlockState gate, boolean open) {
      BlockState turned = gate.setValue(FenceGateBlock.OPEN, open);
      if (open && gate.getValue(FenceGateBlock.FACING) == by.getDirection().getOpposite()) {
         turned = turned.setValue(FenceGateBlock.FACING, by.getDirection());
      }
      world.setBlock(pos, turned, 10);
      world.playSound(null, pos, open ? SoundEvents.FENCE_GATE_OPEN : SoundEvents.FENCE_GATE_CLOSE, SoundSource.BLOCKS,
            1.0F, world.getRandom().nextFloat() * 0.1F + 0.9F);
      world.gameEvent(by, open ? GameEvent.BLOCK_OPEN : GameEvent.BLOCK_CLOSE, pos);
   }

   public void setWorld(ServerLevel world) {
      this.world = world;
   }

   public boolean isMining() {
      return this.mining;
   }

   /** Clears both active and deferred mining so a later update tick cannot finish stale work. */
   public void resetMiningState() {
      BlockPos current = this.miningPos;
      BlockPos deferred = this.failedMiningPos;
      this.mining = false;
      this.failedToMine = false;
      this.miningPos = BlockPos.ZERO;
      this.failedMiningPos = BlockPos.ZERO;
      this.startMiningTime = 0;
      this.failedStartMiningTime = 0;
      this.blockBreakingProgress = -1;
      this.brokeBlock = false;
      this.world.destroyBlockProgress(this.livingEntity.getId(), current, -1);
      if (!current.equals(deferred)) {
         this.world.destroyBlockProgress(this.livingEntity.getId(), deferred, -1);
      }
   }

   public BlockPos getMiningPos() {
      return this.miningPos;
   }

   public int getBlockBreakingProgress() {
      return this.blockBreakingProgress;
   }

   public boolean hasBrokenBlock() {
      return this.brokeBlock;
   }
}
