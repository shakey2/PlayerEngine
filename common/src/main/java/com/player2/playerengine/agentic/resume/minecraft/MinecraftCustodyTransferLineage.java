package com.player2.playerengine.agentic.resume.minecraft;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

/** Operation-specific temporary provenance attached while a destination receipt is being journaled. */
public final class MinecraftCustodyTransferLineage {
    private static final String MARKER_KEY = "playerengine_custody_transfer_receipt";
    private static final String FURNACE_OUTPUT_LOCK_PREFIX = "furnace-output-lock:";
    public static final String SENTINEL_ITEM_ID = "minecraft:barrier";
    public static final int FURNACE_OUTPUT_LOCK_COUNT = 64;

    private MinecraftCustodyTransferLineage() {}

    public static void requireUnmarked(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (hasAnyMarker(stack)) {
            throw new IllegalArgumentException("item stack already contains custody-transfer provenance");
        }
    }

    /** Non-fuel, non-recipe escrow sentinel. Real payload components are never modified. */
    public static ItemStack sentinel(UUID destinationReceiptId, int slot) {
        ItemStack result = new ItemStack(Items.BARRIER);
        CustomData.update(DataComponents.CUSTOM_DATA, result,
                tag -> tag.putString(MARKER_KEY, token(destinationReceiptId, slot)));
        return result;
    }

    public static Lineage lineage(ItemStack stack, UUID destinationReceiptId, int slot) {
        Objects.requireNonNull(stack, "stack");
        CustomData data = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        boolean present = data.contains(MARKER_KEY);
        boolean string = present && data.copyTag().contains(MARKER_KEY, Tag.TAG_STRING);
        String value = string ? data.copyTag().getString(MARKER_KEY) : "";
        return classifyMarker(stack.is(Items.BARRIER), stack.getCount(), present, string, value,
                destinationReceiptId, slot);
    }

    static Lineage classifyMarker(
            boolean barrier,
            int count,
            boolean markerPresent,
            boolean markerString,
            String markerValue,
            UUID destinationReceiptId,
            int slot
    ) {
        if (!markerPresent) return Lineage.UNMARKED;
        return barrier && count == 1 && markerString
                && token(destinationReceiptId, slot).equals(markerValue)
                ? Lineage.OWN : Lineage.FOREIGN;
    }

    public static boolean isOwnSentinel(ItemStack stack, UUID destinationReceiptId, int slot) {
        return lineage(stack, destinationReceiptId, slot) == Lineage.OWN;
    }

    /** Full-capacity output-only sentinel. Its count alone keeps canBurn false for any recipe result. */
    public static ItemStack furnaceOutputLock(UUID lockReceiptId, int installedSlots) {
        ItemStack result = new ItemStack(Items.BARRIER, FURNACE_OUTPUT_LOCK_COUNT);
        CustomData.update(DataComponents.CUSTOM_DATA, result,
                tag -> tag.putString(MARKER_KEY, furnaceOutputLockToken(lockReceiptId, installedSlots)));
        return result;
    }

    public static Lineage furnaceOutputLockLineage(
            ItemStack stack,
            UUID lockReceiptId,
            int installedSlots
    ) {
        Objects.requireNonNull(stack, "stack");
        CustomData data = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        boolean present = data.contains(MARKER_KEY);
        boolean string = present && data.copyTag().contains(MARKER_KEY, Tag.TAG_STRING);
        String value = string ? data.copyTag().getString(MARKER_KEY) : "";
        return classifyFurnaceOutputLock(
                stack.is(Items.BARRIER), stack.getCount(), present, string, value,
                lockReceiptId, installedSlots);
    }

    static Lineage classifyFurnaceOutputLock(
            boolean barrier,
            int count,
            boolean markerPresent,
            boolean markerString,
            String markerValue,
            UUID lockReceiptId,
            int installedSlots
    ) {
        if (!markerPresent) return Lineage.UNMARKED;
        return barrier && count == FURNACE_OUTPUT_LOCK_COUNT && markerString
                && furnaceOutputLockToken(lockReceiptId, installedSlots).equals(markerValue)
                ? Lineage.OWN : Lineage.FOREIGN;
    }

    public static boolean isOwnFurnaceOutputLock(
            ItemStack stack,
            UUID lockReceiptId,
            int installedSlots
    ) {
        return furnaceOutputLockLineage(stack, lockReceiptId, installedSlots) == Lineage.OWN;
    }

    /** Runtime guard against another mod redefining the sentinel as furnace fuel. */
    public static boolean isFurnaceInertSentinel(ItemStack stack) {
        return stack.is(Items.BARRIER) && stack.getCount() == 1
                && !AbstractFurnaceBlockEntity.isFuel(stack);
    }

    public static boolean hasAnyMarker(ItemStack stack) {
        return stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).contains(MARKER_KEY);
    }

    static String token(UUID destinationReceiptId, int slot) {
        Objects.requireNonNull(destinationReceiptId, "destinationReceiptId");
        if (slot < 0 || slot >= 256) throw new IllegalArgumentException("transfer slot out of bounds");
        return destinationReceiptId + ":" + slot;
    }

    static String furnaceOutputLockToken(UUID lockReceiptId, int installedSlots) {
        Objects.requireNonNull(lockReceiptId, "lockReceiptId");
        if (installedSlots < 0 || installedSlots > 256) {
            throw new IllegalArgumentException("installed slot receipt count out of bounds");
        }
        return FURNACE_OUTPUT_LOCK_PREFIX + lockReceiptId + ":" + installedSlots;
    }

    public enum Lineage { UNMARKED, OWN, FOREIGN }
}
