package com.player2.playerengine.enchanting;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.core.BlockPos;

/**
 * Version/loader seam for the vanilla enchanting implementation.  Common
 * orchestration owns ordering and proof construction; only this adapter knows
 * loader-specific tags, hooks, fuel tags, and actorless item application.
 */
public interface EnchantingPlatform {
    /**
     * Captures one published shelf offset.  Strings are diagnostic/fingerprint
     * inputs only and are bounded by the constructor.
     */
    record ShelfObservation(
            BlockPos offset,
            ResourceLocation providerId,
            String providerProperties,
            ResourceLocation transmitterId,
            String transmitterProperties,
            boolean valid,
            float rawBonus,
            float powerContribution
    ) {
        public ShelfObservation(
                BlockPos offset,
                ResourceLocation providerId,
                String providerProperties,
                ResourceLocation transmitterId,
                String transmitterProperties,
                boolean valid,
                float rawBonus) {
            this(offset, providerId, providerProperties, transmitterId, transmitterProperties,
                    valid, rawBonus, rawBonus);
        }

        public ShelfObservation {
            offset = Objects.requireNonNull(offset, "offset").immutable();
            providerId = Objects.requireNonNull(providerId, "providerId");
            transmitterId = Objects.requireNonNull(transmitterId, "transmitterId");
            providerProperties = bounded(providerProperties, "providerProperties");
            transmitterProperties = bounded(transmitterProperties, "transmitterProperties");
            if (!Float.isFinite(powerContribution)) {
                throw new IllegalArgumentException("powerContribution must be finite");
            }
        }

        private static String bounded(String value, String field) {
            Objects.requireNonNull(value, field);
            if (value.length() > 256) {
                throw new IllegalArgumentException(field + " is too long");
            }
            return value;
        }
    }

    /** A live registry holder plus its bounded canonical id. */
    record EnchantmentCandidate(Holder<Enchantment> holder, ResourceLocation id) {
        public EnchantmentCandidate {
            holder = Objects.requireNonNull(holder, "holder");
            id = Objects.requireNonNull(id, "id");
        }
    }

    /**
     * Observe one shelf using the exact target-version menu rule.  The common
     * kernel calls this in {@code EnchantmentTableBlock.BOOKSHELF_OFFSETS} order.
     */
    ShelfObservation observeShelf(ServerLevel level, BlockPos tablePosition, BlockPos offset);

    /** Vanilla helper cost before the loader hook. */
    int getEnchantmentCost(RandomSource random, int row, int power, ItemStack stack);

    /**
     * Loader hook invoked once per preview row after minimum zeroing.  Apply
     * recomputation must never call this method.
     */
    int onEnchantmentLevelSet(
            ServerLevel level,
            BlockPos tablePosition,
            int row,
            int power,
            ItemStack stack,
            int preHookCost
    );

    /**
     * Dynamic live candidate set in registry/tag order.  Implementations must
     * return an empty list when the target tag is absent.
     */
    List<EnchantmentCandidate> candidates(ServerLevel level, ItemStack stack);

    /** 1.20.1's helper has only the registry-wide vanilla selection overload. */
    default List<EnchantmentInstance> selectEnchantments(
            RandomSource random,
            ItemStack stack,
            int cost,
            List<EnchantmentCandidate> candidates) {
        return EnchantmentHelper.selectEnchantment(random, stack, cost, false);
    }

    /** Applies one already-selected list to a detached count-one stack. */
    ItemStack applyEnchantments(ItemStack detachedOneCount, List<EnchantmentInstance> enchantments);

    /** Current loader fuel rule. */
    boolean isEnchantingFuel(ItemStack stack);

    /** Registry id for a holder not present in the candidate list, if any. */
    default Optional<ResourceLocation> idOf(Holder<Enchantment> holder) {
        return holder.unwrapKey().map(key -> key.location());
    }

    /** 1.20.1 enchantment results retain the raw registry value rather than a holder. */
    default Optional<ResourceLocation> idOf(Enchantment enchantment) {
        return Optional.ofNullable(BuiltInRegistries.ENCHANTMENT.getKey(enchantment));
    }

    /** Common guard used by adapters/tests without touching loader classes. */
    default boolean isEnchantable(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.isEnchantable();
    }

    /** Utility for implementations that need a registry access fallback. */
    default ResourceLocation idFromRegistry(ServerLevel level, Holder<Enchantment> holder) {
        return level.registryAccess().registryOrThrow(Registries.ENCHANTMENT).getKey(holder.value());
    }
}
