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
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.extensions.IItemExtension;
import net.neoforged.neoforge.event.EventHooks;

/** 1.21.1 NeoForge adapter: float power, live hooks/tags, and actorless apply. */
public final class EnchantingPlatformImpl implements EnchantingPlatform {
    public static final EnchantingPlatformImpl INSTANCE = new EnchantingPlatformImpl();

    private EnchantingPlatformImpl() {
    }

    @Override
    public ShelfObservation observeShelf(ServerLevel level, BlockPos tablePosition, BlockPos offset) {
        // Vanilla shelf geometry/transmitter rule: decompiled-sources/1.21.1/net/minecraft/world/level/block/EnchantingTableBlock.java:45-52.
        BlockPos providerPosition = tablePosition.offset(offset);
        BlockPos transmitterPosition = tablePosition.offset(
                offset.getX() / 2,
                offset.getY(),
                offset.getZ() / 2);
        BlockState provider = level.getBlockState(providerPosition);
        BlockState transmitter = level.getBlockState(transmitterPosition);
        // NeoForge preserves the vanilla extension hook: a provider may expose
        // a non-unit bonus, while the transmitter remains tag-gated.
        float bonus = provider.getEnchantPowerBonus(level, providerPosition);
        boolean valid = Float.isFinite(bonus)
                && bonus != 0.0F
                && transmitter.is(BlockTags.ENCHANTMENT_POWER_TRANSMITTER);
        return new ShelfObservation(
                offset,
                blockId(provider),
                provider.toString(),
                blockId(transmitter),
                transmitter.toString(),
                valid,
                valid ? bonus : 0.0F,
                valid ? bonus : 0.0F);
    }

    @Override
    public int getEnchantmentCost(RandomSource random, int row, int power, ItemStack stack) {
        // Vanilla helper cap/order: decompiled-sources/1.21.1/net/minecraft/world/item/enchantment/EnchantmentHelper.java:445-461.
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
        // NeoForge's EventHooks is the exact 1.21.1 menu hook.  No
        // actor-specific post-application event is invoked by this adapter.
        return EventHooks.onEnchantmentLevelSet(level, tablePosition, row, power, stack, preHookCost);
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
        // NeoForge actorless item hook used by the real menu: decompiled-sources/1.21.1/net/minecraft/world/inventory/EnchantmentMenu.java:161-165 and net/neoforged/neoforge/common/extensions/IItemExtension.java:789-799.
        // NeoForge exposes the actorless item hook through IItemExtension.
        IItemExtension extension = (IItemExtension) (Object) detachedOneCount.getItem();
        return extension.applyEnchantments(detachedOneCount.copyWithCount(1), enchantments);
    }

    @Override
    public boolean isEnchantingFuel(ItemStack stack) {
        // Exact NeoForge 21.1.201 EnchantmentMenu parity: its fuel slot and
        // quick-move path accept Lapis Lazuli, not the broader NeoForge tag.
        return stack != null && stack.is(Items.LAPIS_LAZULI);
    }

    private static ResourceLocation blockId(BlockState state) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id == null ? ResourceLocation.fromNamespaceAndPath("minecraft", "unregistered") : id;
    }
}
