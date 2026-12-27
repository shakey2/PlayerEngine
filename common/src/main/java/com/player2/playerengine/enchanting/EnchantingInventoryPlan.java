package com.player2.playerengine.enchanting;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import net.minecraft.world.item.ItemStack;

/**
 * Pure deterministic one-unit inventory/fuel plan.  It simulates the complete
 * absolute after-image before any Player2NPC-owned commit is promoted.
 */
public final class EnchantingInventoryPlan {
    public enum Failure {
        NONE,
        TARGET_MISMATCH,
        TARGET_EMPTY,
        INVALID_RESULT,
        INSUFFICIENT_FUEL,
        NO_SPACE
    }

    private final Failure failure;
    private final List<ItemStack> before;
    private final List<ItemStack> after;
    private final List<Integer> fuelDebits;
    private final List<Integer> fuelDebitAmounts;
    private final int resultSlot;
    private final int targetSlot;
    private final int fuelUnits;

    private EnchantingInventoryPlan(
            Failure failure,
            List<ItemStack> before,
            List<ItemStack> after,
            List<Integer> fuelDebits,
            List<Integer> fuelDebitAmounts,
            int resultSlot,
            int targetSlot,
            int fuelUnits) {
        this.failure = failure;
        this.before = copyStacks(before);
        this.after = copyStacks(after);
        this.fuelDebits = List.copyOf(fuelDebits);
        this.fuelDebitAmounts = List.copyOf(fuelDebitAmounts);
        this.resultSlot = resultSlot;
        this.targetSlot = targetSlot;
        this.fuelUnits = fuelUnits;
    }

    public static EnchantingInventoryPlan create(
            List<ItemStack> inventory,
            int targetSlot,
            ItemStack expectedTarget,
            ItemStack result,
            int fuelUnits,
            Predicate<ItemStack> fuelPredicate) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(expectedTarget, "expectedTarget");
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(fuelPredicate, "fuelPredicate");
        List<ItemStack> before = copyStacks(inventory);
        if (targetSlot < 0 || targetSlot >= before.size()) {
            return rejected(Failure.TARGET_MISMATCH, before, targetSlot, fuelUnits);
        }
        if (expectedTarget.isEmpty() || !ItemStack.matches(before.get(targetSlot), expectedTarget)) {
            return rejected(Failure.TARGET_MISMATCH, before, targetSlot, fuelUnits);
        }
        if (before.get(targetSlot).isEmpty()) {
            return rejected(Failure.TARGET_EMPTY, before, targetSlot, fuelUnits);
        }
        if (fuelUnits < 1 || fuelUnits > 3) {
            return rejected(Failure.INSUFFICIENT_FUEL, before, targetSlot, fuelUnits);
        }
        if (result.isEmpty() || result.getCount() != 1 || result.getCount() > result.getMaxStackSize()) {
            return rejected(Failure.INVALID_RESULT, before, targetSlot, fuelUnits);
        }

        List<ItemStack> after = new ArrayList<>(copyStacks(before));
        ItemStack targetRemainder = after.get(targetSlot).copy();
        targetRemainder.shrink(1);
        after.set(targetSlot, targetRemainder.isEmpty() ? ItemStack.EMPTY : targetRemainder);

        int remainingFuel = fuelUnits;
        List<Integer> debits = new ArrayList<>();
        List<Integer> debitAmounts = new ArrayList<>();
        for (int slot = 0; slot < after.size() && remainingFuel > 0; slot++) {
            ItemStack stack = after.get(slot);
            if (stack.isEmpty() || !fuelPredicate.test(stack)) {
                continue;
            }
            int debit = Math.min(remainingFuel, stack.getCount());
            stack = stack.copy();
            stack.shrink(debit);
            after.set(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
            remainingFuel -= debit;
            debits.add(slot);
            debitAmounts.add(debit);
        }
        if (remainingFuel != 0) {
            return rejected(Failure.INSUFFICIENT_FUEL, before, targetSlot, fuelUnits);
        }

        int resultSlot = -1;
        for (int slot = 0; slot < after.size(); slot++) {
            ItemStack existing = after.get(slot);
            if (!existing.isEmpty()
                    && ItemStack.isSameItemSameComponents(existing, result)
                    && existing.isStackable()
                    && existing.getCount() < existing.getMaxStackSize()) {
                ItemStack merged = existing.copy();
                merged.grow(1);
                after.set(slot, merged);
                resultSlot = slot;
                break;
            }
        }
        if (resultSlot < 0) {
            for (int slot = 0; slot < after.size(); slot++) {
                if (after.get(slot).isEmpty()) {
                    after.set(slot, result.copy());
                    resultSlot = slot;
                    break;
                }
            }
        }
        if (resultSlot < 0) {
            return rejected(Failure.NO_SPACE, before, targetSlot, fuelUnits);
        }
        return new EnchantingInventoryPlan(
                Failure.NONE, before, after, debits, debitAmounts, resultSlot, targetSlot, fuelUnits);
    }

    public boolean accepted() {
        return failure == Failure.NONE;
    }

    public Failure failure() {
        return failure;
    }

    public List<ItemStack> before() {
        return copyStacks(before);
    }

    public List<ItemStack> after() {
        return copyStacks(after);
    }

    /** Slots with a positive debit, in ascending canonical slot order. */
    public List<Integer> fuelDebits() {
        return fuelDebits;
    }

    /** Positive debit amount corresponding by index to {@link #fuelDebits()}. */
    public List<Integer> fuelDebitAmounts() {
        return fuelDebitAmounts;
    }

    public int resultSlot() {
        return resultSlot;
    }

    public int targetSlot() {
        return targetSlot;
    }

    public int fuelUnits() {
        return fuelUnits;
    }

    private static EnchantingInventoryPlan rejected(
            Failure failure,
            List<ItemStack> before,
            int targetSlot,
            int fuelUnits) {
        return new EnchantingInventoryPlan(
                failure, before, before, List.of(), List.of(), -1, targetSlot, fuelUnits);
    }

    private static List<ItemStack> copyStacks(List<ItemStack> stacks) {
        if (stacks.size() > 256) {
            throw new IllegalArgumentException("inventory plan exceeds 256 slots");
        }
        List<ItemStack> copy = new ArrayList<>(stacks.size());
        for (ItemStack stack : stacks) {
            Objects.requireNonNull(stack, "inventory stack");
            if (!stack.isEmpty() && (stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize())) {
                throw new IllegalArgumentException("invalid inventory stack count");
            }
            copy.add(stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
        }
        return List.copyOf(copy);
    }
}
