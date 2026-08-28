package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardResult;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Pure checks for the native settlement result matrix and bounded feedback carrier. */
public final class FurnaceExperienceSettlementSelfTest {
    private FurnaceExperienceSettlementSelfTest() {}

    public static void runAll() {
        require(new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.noItemEffect(), Optional.empty(), 0L)
                .degradation().isEmpty(), "no-item settlement must be quiet");
        require(new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.inapplicableNoPort(), Optional.empty(), 0L)
                .receipt().phase() == FurnaceExperienceSettlementReceipt.Phase.INAPPLICABLE_NO_PORT,
                "missing reward port must leave settlement inapplicable");
        extractionCountAndRemainder();
        productionSettlementSeam();

        FurnaceExperienceSettlement.Result applied = new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.applied(), Optional.empty(), 7L);
        require(applied.capturedAmount() == 7L, "applied result must retain captured amount");

        FurnaceExperienceSettlement.Result released = new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.released(),
                Optional.of(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD), 3L);
        require(released.degradation().orElseThrow()
                        == CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                "release result must carry the fixed release category");

        FurnaceExperienceSettlement.Result ambiguous = new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.ambiguous(),
                Optional.of(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED), 2L);
        require(ambiguous.receipt().phase() == FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS,
                "ambiguous result must be terminal and non-replayable");

        expectFailure(() -> new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.applied(),
                Optional.of(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED), 1L),
                "applied result accepted degradation");
        expectFailure(() -> new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.released(), Optional.empty(), 1L),
                "released result omitted degradation");
        expectFailure(() -> new FurnaceExperienceSettlement.Result(
                FurnaceExperienceSettlementReceipt.zero(), Optional.empty(), -1L),
                "negative capture amount accepted");

        require(CompanionExperienceRewardFeedback.values().length == 3,
                "feedback category set must remain bounded");
    }

    private static void productionSettlementSeam() {
        AtomicInteger nativeCalls = new AtomicInteger();
        AtomicInteger clearCalls = new AtomicInteger();
        FurnaceExperienceSettlement.Result noItem = FurnaceExperienceSettlement.settleWithSeams(
                0, true,
                () -> { nativeCalls.incrementAndGet(); return null; },
                clearCalls::incrementAndGet);
        require(noItem.receipt().phase() == FurnaceExperienceSettlementReceipt.Phase.NO_ITEM_EFFECT
                        && nativeCalls.get() == 0 && clearCalls.get() == 0,
                "zero item movement must not invoke the native helper or clear the ledger");

        FurnaceExperienceSettlement.Result noPort = FurnaceExperienceSettlement.settleWithSeams(
                1, false,
                () -> { nativeCalls.incrementAndGet(); return null; },
                clearCalls::incrementAndGet);
        require(noPort.receipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.INAPPLICABLE_NO_PORT
                        && nativeCalls.get() == 0 && clearCalls.get() == 0,
                "missing port must leave the native furnace ledger untouched");

        FurnaceExperienceSettlement.Result helperFailed = FurnaceExperienceSettlement.settleWithSeams(
                1, true,
                FurnaceExperienceSettlement.NativeAwardOutcome::failed,
                clearCalls::incrementAndGet);
        require(helperFailed.receipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.LEDGER_PRESERVED
                        && clearCalls.get() == 0,
                "helper failure must preserve the full native ledger");

        FurnaceExperienceSettlement.Result zero = FurnaceExperienceSettlement.settleWithSeams(
                1, true,
                () -> FurnaceExperienceSettlement.NativeAwardOutcome.completed(0L, false, null),
                clearCalls::incrementAndGet);
        require(zero.receipt().phase() == FurnaceExperienceSettlementReceipt.Phase.ZERO
                        && clearCalls.get() == 1,
                "normal zero-XP helper return must clear the ledger exactly once");

        FurnaceExperienceSettlement.Result applied = FurnaceExperienceSettlement.settleWithSeams(
                1, true,
                () -> FurnaceExperienceSettlement.NativeAwardOutcome.completed(
                        4L, false, () -> CompanionExperienceRewardResult.APPLIED),
                clearCalls::incrementAndGet);
        require(applied.receipt().phase() == FurnaceExperienceSettlementReceipt.Phase.APPLIED
                        && applied.capturedAmount() == 4L && clearCalls.get() == 2,
                "positive native capture must clear once and classify the real reward result");

        FurnaceExperienceSettlement.Result rewardFailed = FurnaceExperienceSettlement.settleWithSeams(
                1, true,
                () -> FurnaceExperienceSettlement.NativeAwardOutcome.completed(
                        2L, false, () -> { throw new IllegalStateException("injected"); }),
                clearCalls::incrementAndGet);
        require(rewardFailed.receipt().phase()
                        == FurnaceExperienceSettlementReceipt.Phase.AMBIGUOUS
                        && clearCalls.get() == 3,
                "post-capture reward failure must be terminal ambiguity without replay");
    }

    private static void extractionCountAndRemainder() {
        LivingEntityInventory emptyInventory = new LivingEntityInventory(null);
        ItemStack full = new ItemStack(Items.IRON_INGOT, 4);
        int fullBefore = full.getCount();
        emptyInventory.insertStack(full);
        require(fullBefore - full.getCount() == 4 && full.isEmpty(),
                "full insertion must transfer the complete output");

        LivingEntityInventory partialInventory = new LivingEntityInventory(null);
        partialInventory.main.set(0, new ItemStack(Items.IRON_INGOT, 63));
        for (int slot = 1; slot < partialInventory.main.size(); slot++) {
            partialInventory.main.set(slot, new ItemStack(Items.COBBLESTONE, 64));
        }
        ItemStack partial = new ItemStack(Items.IRON_INGOT, 4);
        int partialBefore = partial.getCount();
        partialInventory.insertStack(partial);
        require(partialBefore - partial.getCount() == 1 && partial.getCount() == 3,
                "partial insertion must retain the live remainder");
        FurnaceExperienceSettlement.Result onePositiveWithdrawal =
                new FurnaceExperienceSettlement.Result(
                        FurnaceExperienceSettlementReceipt.applied(), Optional.empty(),
                        partialBefore - partial.getCount());
        require(onePositiveWithdrawal.capturedAmount() == 1L
                        && onePositiveWithdrawal.degradation().isEmpty(),
                "one positive transfer must have one quiet applied settlement result");

        ItemStack blocked = new ItemStack(Items.GOLD_INGOT, 1);
        int blockedBefore = blocked.getCount();
        partialInventory.insertStack(blocked);
        require(blockedBefore - blocked.getCount() == 0 && blocked.getCount() == 1,
                "zero movement must retain the output and avoid settlement");
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        runAll();
        System.out.println("FurnaceExperienceSettlementSelfTest: all checks passed");
    }

    private static void expectFailure(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
