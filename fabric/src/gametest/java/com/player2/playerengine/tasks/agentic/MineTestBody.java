package com.player2.playerengine.tasks.agentic;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.entity.IAutomatone;
import com.player2.playerengine.automaton.api.entity.IHungerManagerProvider;
import com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider;
import com.player2.playerengine.automaton.api.entity.IInventoryProvider;
import com.player2.playerengine.automaton.api.entity.LivingEntityHungerManager;
import com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.player2api.Character;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/** A body for the real engine. It is never added to the world and never ticks, so it needs no entity type of its own. */
final class MineTestBody extends LivingEntity implements IAutomatone, IInventoryProvider,
        IInteractionManagerProvider, IHungerManagerProvider {
    private final LivingEntityInteractionManager hands;
    private final LivingEntityInventory inventory;
    private final LivingEntityHungerManager hunger = new LivingEntityHungerManager();
    final List<Component> said = new ArrayList<>();
    PlayerEngineController controller;

    MineTestBody(Level level) {
        super(EntityType.ZOMBIE, level);
        hands = new LivingEntityInteractionManager(this);
        inventory = new LivingEntityInventory(this);
    }

    void start() {
        controller = new PlayerEngineController(IBaritone.KEY.get(this),
                new Character("mine-test", "Mine test", "Mine test", "", "", "", new String[0]), "mine-test", null) {
            @Override public void reportAgenticProgress(Component line, boolean force) { said.add(line); }
        };
    }

    @Override public LivingEntityInventory getLivingInventory() { return inventory; }
    @Override public LivingEntityInteractionManager getInteractionManager() { return hands; }
    @Override public LivingEntityHungerManager getHungerManager() { return hunger; }
    @Override public HumanoidArm getMainArm() { return HumanoidArm.RIGHT; }
    @Override public Iterable<ItemStack> getArmorSlots() { return inventory == null ? List.of() : inventory.armor; }

    @Override public ItemStack getItemBySlot(EquipmentSlot slot) {
        if (inventory == null) return ItemStack.EMPTY;
        if (slot == EquipmentSlot.MAINHAND) return inventory.getMainHandStack();
        if (slot == EquipmentSlot.OFFHAND) return inventory.offHand.get(0);
        return slot.getType() == EquipmentSlot.Type.HUMANOID_ARMOR ? inventory.armor.get(slot.getIndex()) : ItemStack.EMPTY;
    }

    @Override public void setItemSlot(EquipmentSlot slot, ItemStack stack) {
        if (slot == EquipmentSlot.MAINHAND) inventory.setItem(inventory.selectedSlot, stack);
        else if (slot == EquipmentSlot.OFFHAND) inventory.offHand.set(0, stack);
        else if (slot.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) inventory.armor.set(slot.getIndex(), stack);
    }
}
