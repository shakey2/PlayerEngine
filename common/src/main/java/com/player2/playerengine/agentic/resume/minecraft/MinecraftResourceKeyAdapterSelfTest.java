package com.player2.playerengine.agentic.resume.minecraft;

import com.player2.playerengine.agentic.resume.ComponentFingerprint;
import com.player2.playerengine.agentic.resume.ResourceKey;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Framework-free checks for bounded, count-independent item-stack identity. */
public final class MinecraftResourceKeyAdapterSelfTest {

    private MinecraftResourceKeyAdapterSelfTest() {
    }

    public static void runAll() {
        absentTagKeepsSimpleKey();
        presentEmptyTagDiffersFromAbsent();
        differentTagsProduceDifferentKeys();
        stackCountDoesNotChangeKey();
        compoundInsertionOrderIsCanonical();
        forgeCapsAreRejected();
        oversizedValuesAreRejected();
        oversizedCanonicalBytesAreRejected();
        oversizedListsAreRejected();
        excessiveDepthIsRejected();
    }

    public static void main(String[] args) {
        runAll();
        System.out.println("MinecraftResourceKeyAdapterSelfTest: all checks passed");
    }

    private static void absentTagKeepsSimpleKey() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack absent = new ItemStack(Items.STONE);
        require(adapter.key(absent).componentFingerprint().equals(ComponentFingerprint.empty()),
                "an absent tag must retain the simple item key");
    }

    private static void presentEmptyTagDiffersFromAbsent() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack absent = new ItemStack(Items.STONE);
        ItemStack empty = new ItemStack(Items.STONE);
        empty.getOrCreateTag();
        require(!adapter.key(absent).equals(adapter.key(empty)),
                "a present empty tag must remain distinct from a null tag");
        require(!adapter.key(empty).componentFingerprint().equals(ComponentFingerprint.empty()),
                "a present empty tag must retain a bounded tag identity");
    }

    private static void differentTagsProduceDifferentKeys() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack first = new ItemStack(Items.STONE);
        first.getOrCreateTag().putInt("variant", 1);
        ItemStack second = new ItemStack(Items.STONE);
        second.getOrCreateTag().putInt("variant", 2);
        require(!adapter.key(first).equals(adapter.key(second)),
                "different item tags must not collapse to the item id");
        require(adapter.key(first).componentFingerprint().entries().size() == 1,
                "tagged identity must use one bounded component entry");
        require(adapter.key(first).componentFingerprint().entries().get(0).componentId()
                        .equals(MinecraftResourceKeyAdapter.ITEM_TAG_COMPONENT_ID),
                "tagged identity must use the frozen item-tag component id");
    }

    private static void stackCountDoesNotChangeKey() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack one = new ItemStack(Items.STONE, 1);
        one.getOrCreateTag().putString("name", "same");
        ItemStack many = new ItemStack(Items.STONE, 64);
        many.getOrCreateTag().putString("name", "same");
        require(adapter.key(one).equals(adapter.key(many)),
                "stack count is quantity, not item identity");
    }

    private static void compoundInsertionOrderIsCanonical() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack first = new ItemStack(Items.STONE);
        first.getOrCreateTag().putInt("b", 2);
        first.getOrCreateTag().putInt("a", 1);
        ItemStack second = new ItemStack(Items.STONE);
        second.getOrCreateTag().putInt("a", 1);
        second.getOrCreateTag().putInt("b", 2);
        require(adapter.key(first).equals(adapter.key(second)),
                "equivalent compounds with different insertion order must match");
    }

    private static void forgeCapsAreRejected() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        for (String key : new String[]{"ForgeCaps", "capabilities", "ForgeData"}) {
            ItemStack stack = new ItemStack(Items.STONE);
            stack.getOrCreateTag().put(key, new CompoundTag());
            expectThrows(() -> adapter.key(stack), "capability payload must never become item identity");
        }
    }

    private static void oversizedValuesAreRejected() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ItemStack stack = new ItemStack(Items.STONE);
        stack.getOrCreateTag().putString(
                "oversized", "x".repeat(MinecraftResourceKeyAdapter.MAX_ITEM_TAG_STRING_BYTES + 1));
        expectThrows(() -> adapter.key(stack), "oversized strings must fail closed");
    }

    private static void oversizedCanonicalBytesAreRejected() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        String value = "x".repeat(MinecraftResourceKeyAdapter.MAX_ITEM_TAG_STRING_BYTES - 100);
        ItemStack stack = new ItemStack(Items.STONE);
        stack.getOrCreateTag().putString("first", value);
        stack.getOrCreateTag().putString("second", value);
        stack.getOrCreateTag().putString("third", value);
        expectThrows(() -> adapter.key(stack), "oversized canonical bytes must fail closed");
    }

    private static void oversizedListsAreRejected() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        ListTag values = new ListTag();
        for (int i = 0; i <= MinecraftResourceKeyAdapter.MAX_ITEM_TAG_LIST_ELEMENTS; i++) {
            values.add(IntTag.valueOf(i));
        }
        ItemStack stack = new ItemStack(Items.STONE);
        stack.getOrCreateTag().put("oversized_list", values);
        expectThrows(() -> adapter.key(stack), "oversized lists must fail closed");
    }

    private static void excessiveDepthIsRejected() {
        MinecraftResourceKeyAdapter adapter = new MinecraftResourceKeyAdapter();
        CompoundTag root = new CompoundTag();
        CompoundTag cursor = root;
        for (int i = 0; i <= MinecraftResourceKeyAdapter.MAX_ITEM_TAG_DEPTH; i++) {
            CompoundTag child = new CompoundTag();
            cursor.put("child", child);
            cursor = child;
        }
        ItemStack stack = new ItemStack(Items.STONE);
        stack.getOrCreateTag().put("deep", root);
        expectThrows(() -> adapter.key(stack), "excessive nesting must fail closed");
    }

    private static void expectThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
