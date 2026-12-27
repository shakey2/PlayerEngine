package com.player2.playerengine.tasks.enchanting;

import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Deterministic checks for restoring, never relocating, the frozen target slot. */
public final class EnchantApplyTaskSelfTest {
    private EnchantApplyTaskSelfTest() {
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        restoresExactFrozenHotbarSlot();
        restoresFrozenHotbarSlotAcrossDurabilityWear();
        rejectsChangedMovedAndNonHotbarTargetsWithoutChangingSelection();
    }

    private static void restoresExactFrozenHotbarSlot() {
        LivingEntityInventory inventory = new LivingEntityInventory(null);
        ItemStack expected = new ItemStack(Items.DIAMOND_SWORD);
        inventory.setItem(0, expected.copy());
        inventory.selectedSlot = 4;

        assert EnchantApplyTask.restoreFrozenTargetSelection(inventory, 0, expected);
        assert inventory.selectedSlot == 0;
        assert ItemStack.matches(inventory.getMainHandStack(), expected);
    }

    private static void restoresFrozenHotbarSlotAcrossDurabilityWear() {
        LivingEntityInventory inventory = new LivingEntityInventory(null);
        ItemStack frozen = new ItemStack(Items.DIAMOND_SWORD);
        frozen.setDamageValue(100);
        ItemStack worn = frozen.copy();
        worn.setDamageValue(101);
        inventory.setItem(0, worn);
        inventory.selectedSlot = 4;

        assert EnchantApplyTask.restoreFrozenTargetSelection(inventory, 0, frozen);
        assert inventory.selectedSlot == 0;
        assert inventory.getMainHandStack().getDamageValue() == 101
                : "selection repair must not rewrite the live durability value";
    }

    private static void rejectsChangedMovedAndNonHotbarTargetsWithoutChangingSelection() {
        LivingEntityInventory inventory = new LivingEntityInventory(null);
        ItemStack expected = new ItemStack(Items.DIAMOND_SWORD);
        inventory.setItem(2, expected.copy());
        inventory.selectedSlot = 4;

        assert !EnchantApplyTask.restoreFrozenTargetSelection(inventory, 0, expected)
                : "a matching item elsewhere must never be searched for or substituted";
        assert inventory.selectedSlot == 4;

        inventory.setItem(0, new ItemStack(Items.IRON_SWORD));
        assert !EnchantApplyTask.restoreFrozenTargetSelection(inventory, 0, expected);
        assert inventory.selectedSlot == 4;

        inventory.setItem(0, expected.copy());
        assert !EnchantApplyTask.restoreFrozenTargetSelection(
                inventory, LivingEntityInventory.getHotbarSize(), expected);
        assert inventory.selectedSlot == 4;
    }
}
