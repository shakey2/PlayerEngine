package com.player2.playerengine.tasks.cooking;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.agentic.resume.FurnaceExperienceSettlementReceipt;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardFeedback;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardDispatcher;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardPort;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardRequest;
import com.player2.playerengine.automaton.api.experience.CompanionExperienceRewardResult;
import com.player2.playerengine.automaton.api.experience.VanillaExperienceCapture;
import com.player2.playerengine.mixins.MixinAbstractFurnaceBlockEntity;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.phys.Vec3;

/**
 * Settles the complete live furnace recipe ledger for one confirmed positive output withdrawal.
 * Minecraft's public helper is the sole XP oracle; this class only captures its synchronous orb
 * awards, clears the ledger after a normal return, and classifies the neutral reward-port result.
 */
public final class FurnaceExperienceSettlement {
    private FurnaceExperienceSettlement() {
    }

    public static Result settle(
            PlayerEngineController controller,
            AbstractFurnaceBlockEntity furnace,
            BlockPos furnacePos,
            int actualTransferred
    ) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(furnace, "furnace");
        Objects.requireNonNull(furnacePos, "furnacePos");
        if (actualTransferred <= 0) {
            return Result.quiet(FurnaceExperienceSettlementReceipt.noItemEffect());
        }
        Optional<CompanionExperienceRewardPort> port = controller.companionExperienceRewardPort();
        if (port.isEmpty()) {
            return Result.quiet(FurnaceExperienceSettlementReceipt.inapplicableNoPort());
        }
        if (!(controller.getWorld() instanceof ServerLevel level)
                || level.getServer() == null || !level.getServer().isSameThread()) {
            return Result.degraded(
                    FurnaceExperienceSettlementReceipt.ledgerPreserved(),
                    CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED);
        }

        Vec3 position = Vec3.atCenterOf(furnacePos);
        return settleWithSeams(
                actualTransferred,
                true,
                () -> {
                    VanillaExperienceCapture.Scope capture = VanillaExperienceCapture.open(
                            level, position,
                            CompanionExperienceRewardRequest.Source.FURNACE_EXTRACTION);
                    RuntimeException helperFailure = null;
                    try {
                        furnace.getRecipesToAwardAndPopExperience(level, position);
                    } catch (RuntimeException failure) {
                        helperFailure = failure;
                        try {
                            capture.abort();
                        } catch (RuntimeException abortFailure) {
                            helperFailure.addSuppressed(abortFailure);
                        }
                    } finally {
                        try {
                            capture.close();
                        } catch (RuntimeException closeFailure) {
                            if (helperFailure == null) helperFailure = closeFailure;
                        }
                    }
                    if (helperFailure != null) {
                        return NativeAwardOutcome.failed();
                    }
                    return NativeAwardOutcome.completed(
                            capture.capturedAmount(), capture.overflowed(), () ->
                                    CompanionExperienceRewardDispatcher.dispatchWithoutReporting(
                                            port.get(), capture, level, position,
                                            CompanionExperienceRewardRequest.Source.FURNACE_EXTRACTION)
                                            .orElse(CompanionExperienceRewardResult
                                                    .AMBIGUOUS_AFTER_POSSIBLE_MUTATION));
                },
                () -> ((MixinAbstractFurnaceBlockEntity) furnace).playerEngine$getRecipesUsed().clear());
    }

    /** Package-private functional seam exercised by the registered settlement self-test. */
    static Result settleWithSeams(
            int actualTransferred,
            boolean portPresent,
            NativeAwardInvoker nativeAward,
            Runnable ledgerClearer
    ) {
        if (actualTransferred <= 0) {
            return Result.quiet(FurnaceExperienceSettlementReceipt.noItemEffect());
        }
        if (!portPresent) {
            return Result.quiet(FurnaceExperienceSettlementReceipt.inapplicableNoPort());
        }
        Objects.requireNonNull(nativeAward, "native award invoker");
        Objects.requireNonNull(ledgerClearer, "furnace ledger clearer");
        NativeAwardOutcome nativeResult;
        try {
            nativeResult = Objects.requireNonNull(nativeAward.invoke(), "native award result");
        } catch (RuntimeException ignored) {
            nativeResult = NativeAwardOutcome.failed();
        }
        if (!nativeResult.completedNormally()) {
            return Result.degraded(
                    FurnaceExperienceSettlementReceipt.ledgerPreserved(),
                    CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED);
        }
        try {
            // The public helper does not clear recipesUsed. Match vanilla only after normal return.
            ledgerClearer.run();
        } catch (RuntimeException ignored) {
            return Result.degraded(
                    FurnaceExperienceSettlementReceipt.ledgerPreserved(),
                    CompanionExperienceRewardFeedback.FURNACE_LEDGER_PRESERVED);
        }
        if (nativeResult.overflowed()) {
            return Result.degraded(
                    FurnaceExperienceSettlementReceipt.ambiguous(),
                    CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED);
        }
        long captured = nativeResult.capturedAmount();
        if (captured <= 0L) {
            return Result.quiet(FurnaceExperienceSettlementReceipt.zero());
        }
        CompanionExperienceRewardResult reward;
        try {
            reward = Objects.requireNonNull(
                    nativeResult.reward().get(), "companion reward result");
        } catch (RuntimeException ignored) {
            reward = CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
        }
        return switch (reward) {
            case APPLIED -> Result.quiet(FurnaceExperienceSettlementReceipt.applied(), captured);
            case REJECTED_NO_MUTATION -> Result.degraded(
                    FurnaceExperienceSettlementReceipt.released(),
                    CompanionExperienceRewardFeedback.RELEASED_TO_WORLD,
                    captured);
            case AMBIGUOUS_AFTER_POSSIBLE_MUTATION -> Result.degraded(
                    FurnaceExperienceSettlementReceipt.ambiguous(),
                    CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED,
                    captured);
        };
    }

    @FunctionalInterface
    interface NativeAwardInvoker {
        NativeAwardOutcome invoke();
    }

    record NativeAwardOutcome(
            boolean completedNormally,
            long capturedAmount,
            boolean overflowed,
            Supplier<CompanionExperienceRewardResult> reward
    ) {
        NativeAwardOutcome {
            if (capturedAmount < 0L) {
                throw new IllegalArgumentException("captured amount must be non-negative");
            }
            if (completedNormally && capturedAmount > 0L && reward == null) {
                throw new IllegalArgumentException("positive capture requires a reward supplier");
            }
        }

        static NativeAwardOutcome failed() {
            return new NativeAwardOutcome(false, 0L, false, null);
        }

        static NativeAwardOutcome completed(
                long capturedAmount,
                boolean overflowed,
                Supplier<CompanionExperienceRewardResult> reward
        ) {
            return new NativeAwardOutcome(true, capturedAmount, overflowed, reward);
        }
    }

    public record Result(
            FurnaceExperienceSettlementReceipt receipt,
            Optional<CompanionExperienceRewardFeedback> degradation,
            long capturedAmount
    ) {
        public Result {
            Objects.requireNonNull(receipt, "settlement receipt");
            degradation = Optional.ofNullable(degradation).orElse(Optional.empty());
            if (capturedAmount < 0L) throw new IllegalArgumentException("captured amount must be non-negative");
            if (receipt.phase() == FurnaceExperienceSettlementReceipt.Phase.APPLIED
                    || receipt.phase() == FurnaceExperienceSettlementReceipt.Phase.ZERO
                    || receipt.phase() == FurnaceExperienceSettlementReceipt.Phase.INAPPLICABLE_NO_PORT
                    || receipt.phase() == FurnaceExperienceSettlementReceipt.Phase.NO_ITEM_EFFECT) {
                if (degradation.isPresent()) throw new IllegalArgumentException("terminal success cannot degrade");
            } else if (degradation.isEmpty()) {
                throw new IllegalArgumentException("degradation phase requires a feedback category");
            }
        }

        static Result quiet(FurnaceExperienceSettlementReceipt receipt) {
            return quiet(receipt, 0L);
        }

        static Result quiet(FurnaceExperienceSettlementReceipt receipt, long capturedAmount) {
            return new Result(receipt, Optional.empty(), capturedAmount);
        }

        static Result degraded(
                FurnaceExperienceSettlementReceipt receipt,
                CompanionExperienceRewardFeedback feedback
        ) {
            return degraded(receipt, feedback, 0L);
        }

        static Result degraded(
                FurnaceExperienceSettlementReceipt receipt,
                CompanionExperienceRewardFeedback feedback,
                long capturedAmount
        ) {
            return new Result(receipt, Optional.of(feedback), capturedAmount);
        }
    }
}
