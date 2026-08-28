package com.player2.playerengine.enchanting;

import java.util.Objects;
import net.minecraft.world.item.ItemStack;

/** Detached, already-digested one-unit result returned by the preparation hook. */
public final class EnchantingPreparedResult {
    private final int row;
    private final ItemStack result;
    private final EnchantingHiddenDigest hiddenDigest;

    public EnchantingPreparedResult(
            int row,
            ItemStack result,
            EnchantingHiddenDigest hiddenDigest) {
        if (row < 1 || row > 3) {
            throw new IllegalArgumentException("row must be in [1,3]");
        }
        this.row = row;
        Objects.requireNonNull(result, "result");
        if (result.isEmpty() || result.getCount() != 1) {
            throw new IllegalArgumentException("prepared result must be one non-empty item");
        }
        this.result = result.copy();
        this.hiddenDigest = Objects.requireNonNull(hiddenDigest, "hiddenDigest");
    }

    public int row() {
        return row;
    }

    public ItemStack result() {
        return result.copy();
    }

    public EnchantingHiddenDigest hiddenDigest() {
        return hiddenDigest;
    }

}
