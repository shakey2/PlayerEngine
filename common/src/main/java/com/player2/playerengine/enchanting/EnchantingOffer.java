package com.player2.playerengine.enchanting;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/** Immutable runtime offer proof; it is not a persistence/WAL image. */
public final class EnchantingOffer {
    public static final int MAX_PREVIEW_FUEL_UNITS = 3;
    private final UUID offerGeneration;
    private final UUID stateGeneration;
    private final ResourceKey<Level> dimension;
    private final BlockPos tablePosition;
    private final int targetSlot;
    private final ItemStack targetStack;
    private final int seed;
    private final long reloadGeneration;
    private final int previewExperienceLevel;
    private final int previewFuelUnits;
    private final EnchantingContextFingerprint contextFingerprint;
    private final EnchantingHiddenDigest candidateDigest;
    private final List<EnchantingOfferRow> rows;

    /**
     * Full immutable offer proof.  The two preview values are bounded advisory
     * snapshots for model explanation only; choose/apply revalidates live state.
     */
    public EnchantingOffer(
            UUID offerGeneration,
            UUID stateGeneration,
            ResourceKey<Level> dimension,
            BlockPos tablePosition,
            int targetSlot,
            ItemStack targetStack,
            int seed,
            long reloadGeneration,
            int previewExperienceLevel,
            int previewFuelUnits,
            EnchantingContextFingerprint contextFingerprint,
            EnchantingHiddenDigest candidateDigest,
            List<EnchantingOfferRow> rows) {
        this.offerGeneration = Objects.requireNonNull(offerGeneration, "offerGeneration");
        this.stateGeneration = Objects.requireNonNull(stateGeneration, "stateGeneration");
        this.dimension = Objects.requireNonNull(dimension, "dimension");
        this.tablePosition = Objects.requireNonNull(tablePosition, "tablePosition").immutable();
        if (targetSlot < 0) {
            throw new IllegalArgumentException("targetSlot must be non-negative");
        }
        this.targetSlot = targetSlot;
        this.targetStack = copyTarget(targetStack);
        this.seed = seed;
        if (reloadGeneration <= 0) {
            throw new IllegalArgumentException("reloadGeneration must be positive");
        }
        this.reloadGeneration = reloadGeneration;
        if (previewExperienceLevel < 0) {
            throw new IllegalArgumentException("previewExperienceLevel must be non-negative");
        }
        if (previewFuelUnits < 0 || previewFuelUnits > MAX_PREVIEW_FUEL_UNITS) {
            throw new IllegalArgumentException("previewFuelUnits is outside the bounded range");
        }
        this.previewExperienceLevel = previewExperienceLevel;
        this.previewFuelUnits = previewFuelUnits;
        this.contextFingerprint = Objects.requireNonNull(contextFingerprint, "contextFingerprint");
        this.candidateDigest = Objects.requireNonNull(candidateDigest, "candidateDigest");
        this.rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
        if (this.rows.size() != 3 || this.rows.get(0).row() != 1 || this.rows.get(1).row() != 2
                || this.rows.get(2).row() != 3) {
            throw new IllegalArgumentException("offers must contain rows 1, 2, and 3 in order");
        }
    }

    public UUID offerGeneration() {
        return offerGeneration;
    }

    public UUID stateGeneration() {
        return stateGeneration;
    }

    public ResourceKey<Level> dimension() {
        return dimension;
    }

    public BlockPos tablePosition() {
        return tablePosition;
    }

    public int targetSlot() {
        return targetSlot;
    }

    public ItemStack targetStack() {
        return targetStack.copy();
    }

    public int seed() {
        return seed;
    }

    public boolean matchesEnchantmentSeed(int currentSeed) {
        return seed == currentSeed;
    }

    public long reloadGeneration() {
        return reloadGeneration;
    }

    public int previewExperienceLevel() {
        return previewExperienceLevel;
    }

    public int previewFuelUnits() {
        return previewFuelUnits;
    }

    public EnchantingContextFingerprint contextFingerprint() {
        return contextFingerprint;
    }

    public EnchantingHiddenDigest candidateDigest() {
        return candidateDigest;
    }

    public List<EnchantingOfferRow> rows() {
        return rows;
    }

    public EnchantingOfferRow row(int oneBasedRow) {
        if (oneBasedRow < 1 || oneBasedRow > 3) {
            throw new IllegalArgumentException("row must be in [1,3]");
        }
        return rows.get(oneBasedRow - 1);
    }

    private static ItemStack copyTarget(ItemStack stack) {
        Objects.requireNonNull(stack, "targetStack");
        if (stack.isEmpty() || stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize()) {
            throw new IllegalArgumentException("targetStack must be a valid non-empty stack");
        }
        return stack.copy();
    }
}
