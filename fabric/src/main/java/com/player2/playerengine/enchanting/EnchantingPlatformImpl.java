package com.player2.playerengine.enchanting;

import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.block.state.BlockState;

/** 1.21.1 Fabric adapter: vanilla tags, identity hook, and lapis fuel. */
public final class EnchantingPlatformImpl implements EnchantingPlatform {
    public static final EnchantingPlatformImpl INSTANCE = new EnchantingPlatformImpl();

    private EnchantingPlatformImpl() {
    }

    @Override
    public ShelfObservation observeShelf(ServerLevel level, BlockPos tablePosition, BlockPos offset) {
        // Vanilla geometry/transmitter check: decompiled-sources/1.21.1/net/minecraft/world/level/block/EnchantingTableBlock.java:45-52.
        BlockPos providerPosition = tablePosition.offset(offset);
        BlockPos transmitterPosition = tablePosition.offset(
                offset.getX() / 2,
                offset.getY(),
                offset.getZ() / 2);
        BlockState provider = level.getBlockState(providerPosition);
        BlockState transmitter = level.getBlockState(transmitterPosition);
        // Fabric shelf validity follows the vanilla provider/transmitter tags. The
        // effective shelf contribution is exactly +1; no block virtual is invoked.
        boolean valid = provider.is(BlockTags.ENCHANTMENT_POWER_PROVIDER)
                && transmitter.is(BlockTags.ENCHANTMENT_POWER_TRANSMITTER);
        return new ShelfObservation(
                offset,
                blockId(provider),
                provider.toString(),
                blockId(transmitter),
                transmitter.toString(),
                valid,
                valid ? 1.0F : 0.0F,
                valid ? 1.0F : 0.0F);
    }

    @Override
    public int getEnchantmentCost(RandomSource random, int row, int power, ItemStack stack) {
        // Vanilla 1.21.1 order/helper: decompiled-sources/1.21.1/net/minecraft/world/inventory/EnchantmentMenu.java:113-124 and EnchantmentHelper.java:445-461.
        return EnchantmentHelper.getEnchantmentCost(random, row, power, stack);
    }

    @Override
    public int onEnchantmentLevelSet(
            ServerLevel level,
            BlockPos tablePosition,
            int row,
            int power,
            ItemStack stack,
            int preHookCost) {
        return preHookCost;
    }

    @Override
    public List<EnchantmentCandidate> candidates(ServerLevel level, ItemStack stack) {
        Registry<Enchantment> registry = level.registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        Optional<HolderSet.Named<Enchantment>> tagged = registry.getTag(EnchantmentTags.IN_ENCHANTING_TABLE);
        if (tagged.isEmpty()) {
            return List.of();
        }
        return tagged.get().stream()
                .map(holder -> new EnchantmentCandidate(holder, registry.getKey(holder.value())))
                .toList();
    }

    @Override
    public ItemStack applyEnchantments(ItemStack detachedOneCount, List<EnchantmentInstance> enchantments) {
        // Vanilla 1.21.1 detached application order: decompiled-sources/1.21.1/net/minecraft/world/inventory/EnchantmentMenu.java:161-165.
        // Vanilla 1.21 ItemStack semantics: a plain book is transmuted first,
        // then each selected holder is applied to the detached count-one copy.
        ItemStack result = detachedOneCount.copy();
        if (result.is(Items.BOOK)) {
            result = result.transmuteCopy(Items.ENCHANTED_BOOK, 1);
        }
        for (EnchantmentInstance enchantment : enchantments) {
            result.enchant(enchantment.enchantment, enchantment.level);
        }
        return result;
    }

    @Override
    public boolean isEnchantingFuel(ItemStack stack) {
        return stack != null && stack.is(Items.LAPIS_LAZULI);
    }

    private static ResourceLocation blockId(BlockState state) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id == null ? ResourceLocation.fromNamespaceAndPath("minecraft", "unregistered") : id;
    }
}
