package com.player2.playerengine.automaton.api.experience;

import com.player2.playerengine.PlayerEngineController;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/** Closes a native capture, classifies one port call, and owns safe fallback reporting. */
public final class CompanionExperienceRewardDispatcher {
    private CompanionExperienceRewardDispatcher() {
    }

    public static Optional<CompanionExperienceRewardResult> dispatch(
            PlayerEngineController controller,
            CompanionExperienceRewardPort port,
            VanillaExperienceCapture.Scope capture,
            ServerLevel level,
            Vec3 position,
            CompanionExperienceRewardRequest.Source source) {
        return dispatchClassified(port, capture, level, position, source,
                VanillaExperienceCapture::release, feedback -> feedback.report(controller));
    }

    /**
     * Classifies a furnace reward without emitting player or model feedback. Furnace callers carry
     * the bounded category into their normal outcome route so it is reported exactly once there.
     */
    public static Optional<CompanionExperienceRewardResult> dispatchWithoutReporting(
            CompanionExperienceRewardPort port,
            VanillaExperienceCapture.Scope capture,
            ServerLevel level,
            Vec3 position,
            CompanionExperienceRewardRequest.Source source) {
        return dispatchClassified(port, capture, level, position, source,
                VanillaExperienceCapture::release, ignored -> { });
    }

    static Optional<CompanionExperienceRewardResult> dispatch(
            PlayerEngineController controller,
            CompanionExperienceRewardPort port,
            VanillaExperienceCapture.Scope capture,
            ServerLevel level,
            Vec3 position,
            CompanionExperienceRewardRequest.Source source,
            Releaser releaser,
            BiConsumer<CompanionExperienceRewardFeedback, PlayerEngineController> feedbackSink) {
        return dispatchClassified(port, capture, level, position, source, releaser,
                feedback -> feedbackSink.accept(feedback, controller));
    }

    private static Optional<CompanionExperienceRewardResult> dispatchClassified(
            CompanionExperienceRewardPort port,
            VanillaExperienceCapture.Scope capture,
            ServerLevel level,
            Vec3 position,
            CompanionExperienceRewardRequest.Source source,
            Releaser releaser,
            Consumer<CompanionExperienceRewardFeedback> feedbackSink) {
        Objects.requireNonNull(capture, "capture");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(releaser, "releaser");
        Objects.requireNonNull(feedbackSink, "feedbackSink");
        if (!capture.closed()) {
            throw new IllegalStateException("experience capture must close before dispatch");
        }
        long amount = capture.capturedAmount();
        if (amount <= 0 || capture.overflowed()) {
            return Optional.empty();
        }
        Objects.requireNonNull(port, "port");
        CompanionExperienceRewardResult result;
        try {
            result = port.award(new CompanionExperienceRewardRequest(amount, source));
        } catch (RuntimeException ignored) {
            result = CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
        }
        if (result == null) {
            result = CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
        }
        if (result == CompanionExperienceRewardResult.REJECTED_NO_MUTATION) {
            try {
                releaser.release(level, position, amount);
                feedbackSink.accept(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD);
            } catch (RuntimeException ignored) {
                feedbackSink.accept(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED);
                result = CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
            }
        } else if (result == CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION) {
            feedbackSink.accept(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED);
        }
        return Optional.of(result);
    }

    @FunctionalInterface
    interface Releaser {
        void release(ServerLevel level, Vec3 position, long amount);
    }
}
