package com.player2.playerengine.enchanting;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.item.EnchantedBookItem;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.Tags;
import net.minecraftforge.event.ForgeEventFactory;

/** 1.20.1 Forge adapter: float power, Forge hooks/tags, and actorless apply. */
public final class EnchantingPlatformImpl implements EnchantingPlatform {
    public static final EnchantingPlatformImpl INSTANCE = new EnchantingPlatformImpl();

    private EnchantingPlatformImpl() {
    }

    @Override
    public ShelfObservation observeShelf(ServerLevel level, BlockPos tablePosition, BlockPos offset) {
        // Forge exposes the vanilla block-state enchanting-power hook; the
        // transmitter remains gated by the vanilla tag.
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
        // Vanilla 1.20.1 helper cost order, including the hard power cap.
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
        // Forge's event factory is the exact 1.20.1 menu hook.  No
        // actor-specific post-application event is invoked by this adapter.
        return ForgeEventFactory.onEnchantmentLevelSet(level, tablePosition, row, power, stack, preHookCost);
    }

    @Override
    public List<EnchantmentCandidate> candidates(ServerLevel level, ItemStack stack) {
        Registry<Enchantment> registry = level.registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        return registry.holders()
                .map(holder -> new EnchantmentCandidate(holder, registry.getKey(holder.value())))
                .filter(candidate -> {
                    Enchantment enchantment = candidate.holder().value();
                    return !enchantment.isTreasureOnly()
                            && enchantment.isDiscoverable()
                            && (enchantment.canApplyAtEnchantingTable(stack)
                                || stack.is(Items.BOOK) && enchantment.isAllowedOnBooks());
                })
                .filter(candidate -> candidate.id() != null)
                .toList();
    }

    @Override
    public ItemStack applyEnchantments(ItemStack detachedOneCount, List<EnchantmentInstance> enchantments) {
        // Forge 1.20 has no actorless returned-stack hook.  Mirror the
        // vanilla EnchantmentMenu order on the detached count-one image.
        ItemStack result = detachedOneCount.copyWithCount(1);
        if (result.is(Items.BOOK)) {
            result = new ItemStack(Items.ENCHANTED_BOOK, 1);
            for (EnchantmentInstance enchantment : enchantments) {
                EnchantedBookItem.addEnchantment(result, enchantment);
            }
            return result;
        }
        for (EnchantmentInstance enchantment : enchantments) {
            result.enchant(enchantment.enchantment, enchantment.level);
        }
        return result;
    }

    @Override
    public boolean isEnchantingFuel(ItemStack stack) {
        return stack != null && stack.is(Tags.Items.ENCHANTING_FUELS);
    }

    private static ResourceLocation blockId(BlockState state) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id == null ? new ResourceLocation("minecraft", "unregistered") : id;
    }
}
