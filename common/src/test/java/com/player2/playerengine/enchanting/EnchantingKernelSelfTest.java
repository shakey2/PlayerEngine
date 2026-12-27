package com.player2.playerengine.enchanting;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.core.component.DataComponents;
import com.player2.playerengine.tasks.enchanting.EnchantingTableLocator;
import com.player2.playerengine.enchanting.session.EnchantingContinuationReceipt;
import com.player2.playerengine.enchanting.session.PendingEnchantOffer;
import java.lang.reflect.Field;
import java.util.UUID;
import sun.misc.Unsafe;

/** Deterministic, dependency-light checks for the common kernel value types. */
public final class EnchantingKernelSelfTest {
    private EnchantingKernelSelfTest() {
    }

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        shelfFingerprintIsOrderedAndRawFloatSensitive();
        everyTargetReservesOneAndDebitsFuelInSlotOrder();
        targetRemainderMayBeAcceptedFuel();
        offerTargetIdentityIgnoresOnlyDurability();
        resultValidityFixturesStayBounded();
        preparedResultAndAttemptBounds();
        offerRowsRejectUnboundedOrMisnumberedData();
        rowSelectabilityRequiresDisplayedAndChargeLevelFloors();
        pendingOfferIsDataOnlyAndUsesReceiptExpiry();
    }

    private static void shelfFingerprintIsOrderedAndRawFloatSensitive() {
        EnchantingPlatform.ShelfObservation first = new EnchantingPlatform.ShelfObservation(
                new BlockPos(2, 0, 0),
                ResourceLocation.withDefaultNamespace("bookshelf"),
                "power=1",
                ResourceLocation.withDefaultNamespace("air"),
                "",
                true,
                1.0F);
        EnchantingPlatform.ShelfObservation second = new EnchantingPlatform.ShelfObservation(
                new BlockPos(-2, 0, 0),
                ResourceLocation.withDefaultNamespace("bookshelf"),
                "power=1",
                ResourceLocation.withDefaultNamespace("air"),
                "",
                true,
                1.0F);
        EnchantingContextFingerprint a = EnchantingContextFingerprint.capture(List.of(first, second), 2.0F);
        EnchantingContextFingerprint b = EnchantingContextFingerprint.capture(List.of(second, first), 2.0F);
        EnchantingContextFingerprint c = EnchantingContextFingerprint.capture(List.of(first, second), 2.0000002F);
        assert !a.digest().equals(b.digest()) : "shelf order must be bound";
        assert !a.digest().equals(c.digest()) : "raw float bits must be bound";
        assert a.helperPower() == 2;
    }

    private static void everyTargetReservesOneAndDebitsFuelInSlotOrder() {
        ItemStack target = new ItemStack(Items.BOOK, 2);
        ItemStack fuelA = new ItemStack(Items.LAPIS_LAZULI, 1);
        ItemStack fuelB = new ItemStack(Items.LAPIS_LAZULI, 2);
        ItemStack result = new ItemStack(Items.ENCHANTED_BOOK, 1);
        List<ItemStack> inventory = List.of(target, fuelA, fuelB, ItemStack.EMPTY);
        EnchantingInventoryPlan plan = EnchantingInventoryPlan.create(
                inventory,
                0,
                target,
                result,
                3,
                stack -> stack.is(Items.LAPIS_LAZULI));
        assert plan.accepted() : plan.failure();
        assert plan.after().get(0).getCount() == 1 : "exactly one target unit is reserved";
        assert plan.after().get(1).is(Items.ENCHANTED_BOOK)
                : "first fuel slot is debited first and then reused for the result";
        assert plan.after().get(2).isEmpty() : "second fuel slot supplies the remainder";
        assert plan.resultSlot() == 1 : "fuel debit frees the first legal result slot";
        assert plan.fuelDebits().equals(List.of(1, 2));
        assert plan.fuelDebitAmounts().equals(List.of(1, 2));
    }

    private static void targetRemainderMayBeAcceptedFuel() {
        ItemStack target = new ItemStack(Items.BOOK, 2);
        EnchantingInventoryPlan plan = EnchantingInventoryPlan.create(
                List.of(target, ItemStack.EMPTY), 0, target,
                new ItemStack(Items.ENCHANTED_BOOK), 1,
                stack -> stack.is(Items.BOOK));
        assert plan.accepted() : plan.failure();
        assert plan.resultSlot() == 0 && plan.after().get(0).is(Items.ENCHANTED_BOOK)
                : "the target remainder must be debited before the result occupies its slot";
        assert plan.fuelDebits().equals(List.of(0));
        assert plan.fuelDebitAmounts().equals(List.of(1));
    }

    private static void offerTargetIdentityIgnoresOnlyDurability() {
        ItemStack fresh = new ItemStack(Items.DIAMOND_SWORD);
        ItemStack firstWear = fresh.copy();
        firstWear.setDamageValue(1);
        assert EnchantingKernel.matchesOfferTarget(fresh, firstWear)
                : "the first durability change must not fail because the frozen stack encoded no wear";

        ItemStack frozen = new ItemStack(Items.DIAMOND_SWORD);
        frozen.setDamageValue(100);
        ItemStack worn = frozen.copy();
        worn.setDamageValue(101);
        assert EnchantingKernel.matchesOfferTarget(frozen, worn)
                : "ordinary durability wear must not invalidate vanilla enchanting rows";

        ItemStack renamed = worn.copy();
        renamed.set(DataComponents.CUSTOM_NAME, Component.literal("different"));
        assert !EnchantingKernel.matchesOfferTarget(frozen, renamed)
                : "non-durability components remain part of the frozen target identity";

        ItemStack extra = worn.copy();
        extra.setCount(2);
        assert !EnchantingKernel.matchesOfferTarget(frozen, extra)
                : "stack count remains part of the frozen target identity";
        assert !EnchantingKernel.matchesOfferTarget(frozen, new ItemStack(Items.IRON_SWORD));
    }

    private static void resultValidityFixturesStayBounded() {
        ItemStack detached = new ItemStack(Items.DIAMOND_SWORD);
        assert ItemStack.matches(detached, detached.copy())
                : "unchanged detached result fixture must compare equal";
        CompoundTag oversized = new CompoundTag();
        oversized.put("component", StringTag.valueOf("x".repeat(9000)));
        assert !EnchantingKernel.serializedResultWithinBound(oversized)
                : "oversized component fixture must exceed the canonical structural cap";
        CompoundTag multibyte = new CompoundTag();
        multibyte.put("component", StringTag.valueOf("\uD83D\uDE00".repeat(2000)));
        assert !EnchantingKernel.serializedResultWithinBound(multibyte)
                : "multibyte NBT fixture must be rejected by the actual encoded byte cap";
        CompoundTag bounded = new CompoundTag();
        bounded.put("component", StringTag.valueOf("ok"));
        assert EnchantingKernel.serializedResultWithinBound(bounded);
    }

    private static void offerRowsRejectUnboundedOrMisnumberedData() {
        EnchantingHiddenDigest digest = new EnchantingHiddenDigest(
                "0000000000000000000000000000000000000000000000000000000000000000");
        assert EnchantingOfferRow.unavailable(1, 0, digest).charge() == 1;
        EnchantingOfferRow disabledWithClue = new EnchantingOfferRow(
                2, 2, 2, false, "minecraft:sharpness", 1, digest);
        assert !disabledWithClue.selectable()
                : "level/fuel-disabled rows must retain the vanilla visible clue";
        assert disabledWithClue.generated()
                : "a visible generated row remains valid for a later fresh resource check";
        assert disabledWithClue.clueResourceId().equals("minecraft:sharpness");
        assert disabledWithClue.clueLevel() == 1;
        boolean rejected = false;
        try {
            new EnchantingOfferRow(2, 2, 1, true, "minecraft:sharpness", 1, digest);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        assert rejected : "row charge must equal one-based row";
    }

    private static void rowSelectabilityRequiresDisplayedAndChargeLevelFloors() {
        assert EnchantingKernel.rowSelectable(3, 1, 3, 3);
        assert !EnchantingKernel.rowSelectable(2, 1, 3, 3)
                : "a hook-lowered displayed cost cannot bypass the row-three charge level floor";
        assert !EnchantingKernel.rowSelectable(3, 4, 3, 3)
                : "the displayed minimum remains independently authoritative";
        assert !EnchantingKernel.rowSelectable(3, 1, 3, 2)
                : "fuel must cover the one-based row charge";
    }

    private static void preparedResultAndAttemptBounds() {
        EnchantingHiddenDigest digest = new EnchantingHiddenDigest(
                "0000000000000000000000000000000000000000000000000000000000000000");
        EnchantingPreparedResult prepared = new EnchantingPreparedResult(
                1, new ItemStack(Items.ENCHANTED_BOOK), digest);
        assert prepared.result().getCount() == 1;
        boolean rejected = false;
        try {
            new EnchantingPreparedResult(1, new ItemStack(Items.ENCHANTED_BOOK, 2), digest);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        assert rejected : "prepared result must remain detached one-count";
        assert EnchantingTableLocator.MAX_CANDIDATE_ATTEMPTS == 8;
        assert new EnchantingTableLocator().attemptBudgetExhausted(8);
        assert !new EnchantingTableLocator().attemptBudgetExhausted(7);
    }

    private static void pendingOfferIsDataOnlyAndUsesReceiptExpiry() {
        EnchantingContinuationReceipt receipt = new EnchantingContinuationReceipt(
                UUID.randomUUID(), "abcdefghijklmnopqrstuv", "enchanting:test", UUID.randomUUID(),
                null, 0L, null);
        assert receipt.markDispatched(1L);
        assert receipt.markOfferEnqueued(1L);
        EnchantingHiddenDigest digest = new EnchantingHiddenDigest(
                "0000000000000000000000000000000000000000000000000000000000000000");
        EnchantingContextFingerprint fingerprint = EnchantingContextFingerprint.capture(List.of(), 0.0F);
        EnchantingOffer offer = new EnchantingOffer(
                receipt.offerGeneration(), UUID.randomUUID(), net.minecraft.world.level.Level.OVERWORLD,
                new BlockPos(0, 64, 0), 0, new ItemStack(Items.DIAMOND_SWORD), 1, 1L,
                0, 0,
                fingerprint, digest, List.of(
                        EnchantingOfferRow.unavailable(1, 0, digest),
                        EnchantingOfferRow.unavailable(2, 0, digest),
                        EnchantingOfferRow.unavailable(3, 0, digest)));
        PendingEnchantOffer pending = new PendingEnchantOffer(
                "enchanting:test", receipt.token(), receipt.offerGeneration(), receipt.receiptId(),
                detached(net.minecraft.server.dedicated.DedicatedServer.class),
                UUID.randomUUID(), "char", UUID.randomUUID(),
                net.minecraft.world.level.Level.OVERWORLD, new BlockPos(0, 64, 0),
                new net.minecraft.world.phys.Vec3(0.5D, 64.0D, 0.5D), 0.0F, 0.0F, 0,
                new ItemStack(Items.DIAMOND_SWORD), offer, receipt, true);
        assert offer.matchesEnchantmentSeed(1);
        assert !offer.matchesEnchantmentSeed(2)
                : "a rotated durable seed must invalidate the frozen offer before commit";
        assert pending.offerExpiryTick() == 6001L : "offer TTL must be receipt-owned and 6000 ticks";
        assert pending.previewPresentationDegraded();
        assert pending.withApplyDeadline(10L).previewPresentationDegraded()
                : "preview degradation must survive the data-only interval into the apply root";
        for (Field field : PendingEnchantOffer.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            String name = field.getName().toLowerCase(java.util.Locale.ROOT);
            assert !name.contains("posture") && !name.contains("scheduler")
                    && !name.contains("lease") && !name.contains("nonce")
                    && !name.contains("task") : "open offer stores no transient owner: " + field.getName();
        }
    }

    private static <T> T detached(Class<T> type) {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("test identity allocation unavailable", failure);
        }
    }
}
