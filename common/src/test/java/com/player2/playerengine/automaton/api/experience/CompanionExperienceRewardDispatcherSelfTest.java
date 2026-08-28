package com.player2.playerengine.automaton.api.experience;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.world.phys.Vec3;

/** Pure reward-port classification and no-replay checks. */
public final class CompanionExperienceRewardDispatcherSelfTest {
    private static final Vec3 POS = new Vec3(8.5, 9.5, 10.5);

    private CompanionExperienceRewardDispatcherSelfTest() {
    }

    public static void main(String[] args) {
        requestIsPositiveAndSourceBounded();
        zeroCaptureIsQuiet();
        appliedConsumesWithoutRelease();
        safeRejectionReleasesOnceAndReports();
        ambiguityNeverReleases();
        portExceptionIsAmbiguousWithoutReplay();
        overflowDoesNotCallPort();
        noReportClassificationIsExplicit();
        feedbackContractIsClosedAndBounded();
    }

    private static void requestIsPositiveAndSourceBounded() {
        CompanionExperienceRewardRequest request = new CompanionExperienceRewardRequest(
                Long.MAX_VALUE, CompanionExperienceRewardRequest.Source.MINING);
        assert request.amount() == Long.MAX_VALUE;
        assert request.source() == CompanionExperienceRewardRequest.Source.MINING;
        rejects(() -> new CompanionExperienceRewardRequest(0, CompanionExperienceRewardRequest.Source.MINING));
        rejects(() -> new CompanionExperienceRewardRequest(1, null));
    }

    private static void zeroCaptureIsQuiet() {
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(null, POS,
                CompanionExperienceRewardRequest.Source.MINING, true);
        scope.close();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> {
                    throw new AssertionError("zero capture must not call the port");
                }, new ArrayList<>(), feedback);
        assert result.isEmpty();
        assert feedback.isEmpty();
    }

    private static void appliedConsumesWithoutRelease() {
        VanillaExperienceCapture.Scope scope = captured(11);
        List<Long> released = new ArrayList<>();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> {
                    assert request.amount() == 11;
                    assert request.source() == CompanionExperienceRewardRequest.Source.MINING;
                    return CompanionExperienceRewardResult.APPLIED;
                }, released, feedback);
        assert result.orElseThrow() == CompanionExperienceRewardResult.APPLIED;
        assert released.isEmpty();
        assert feedback.isEmpty();
    }

    private static void safeRejectionReleasesOnceAndReports() {
        VanillaExperienceCapture.Scope scope = captured(13);
        List<Long> released = new ArrayList<>();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> CompanionExperienceRewardResult.REJECTED_NO_MUTATION,
                released, feedback);
        assert result.orElseThrow() == CompanionExperienceRewardResult.REJECTED_NO_MUTATION;
        assert released.equals(List.of(13L));
        assert feedback.equals(List.of(CompanionExperienceRewardFeedback.RELEASED_TO_WORLD));
    }

    private static void ambiguityNeverReleases() {
        VanillaExperienceCapture.Scope scope = captured(17);
        List<Long> released = new ArrayList<>();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION,
                released, feedback);
        assert result.orElseThrow() == CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
        assert released.isEmpty();
        assert feedback.equals(List.of(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED));
    }

    private static void portExceptionIsAmbiguousWithoutReplay() {
        VanillaExperienceCapture.Scope scope = captured(19);
        List<Long> released = new ArrayList<>();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> {
                    throw new IllegalStateException("fixture");
                }, released, feedback);
        assert result.orElseThrow() == CompanionExperienceRewardResult.AMBIGUOUS_AFTER_POSSIBLE_MUTATION;
        assert released.isEmpty();
        assert feedback.equals(List.of(CompanionExperienceRewardFeedback.AMBIGUOUS_NOT_REPLAYED));
    }

    private static void overflowDoesNotCallPort() {
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(null, POS,
                CompanionExperienceRewardRequest.Source.MINING, true);
        scope.seedCapturedAmountForTest(Long.MAX_VALUE);
        assert !VanillaExperienceCapture.tryCapture(null, POS, 1);
        scope.close();
        List<CompanionExperienceRewardFeedback> feedback = new ArrayList<>();
        Optional<CompanionExperienceRewardResult> result = dispatch(scope,
                request -> {
                    throw new AssertionError("overflow must fail open natively, not call the port");
                }, new ArrayList<>(), feedback);
        assert result.isEmpty();
        assert feedback.isEmpty();
    }

    private static void noReportClassificationIsExplicit() {
        VanillaExperienceCapture.Scope scope = captured(23);
        Optional<CompanionExperienceRewardResult> result =
                CompanionExperienceRewardDispatcher.dispatchWithoutReporting(
                        request -> CompanionExperienceRewardResult.APPLIED,
                        scope, null, POS, CompanionExperienceRewardRequest.Source.MINING);
        assert result.orElseThrow() == CompanionExperienceRewardResult.APPLIED;
    }

    private static void feedbackContractIsClosedAndBounded() {
        assert CompanionExperienceRewardFeedback.values().length == 3;
        for (CompanionExperienceRewardFeedback feedback : CompanionExperienceRewardFeedback.values()) {
            assert feedback.playerTranslationKey().startsWith("message.playerengine.experience.");
            assert feedback.modelNote().length() <= 160;
            assert !feedback.modelNote().contains("Throwable");
            assert !feedback.modelNote().contains("Exception");
        }
    }

    private static VanillaExperienceCapture.Scope captured(long amount) {
        VanillaExperienceCapture.Scope scope = VanillaExperienceCapture.Scope.openForTest(null, POS,
                CompanionExperienceRewardRequest.Source.MINING, true);
        assert VanillaExperienceCapture.tryCapture(null, POS, (int) amount);
        scope.close();
        return scope;
    }

    private static Optional<CompanionExperienceRewardResult> dispatch(
            VanillaExperienceCapture.Scope scope,
            CompanionExperienceRewardPort port,
            List<Long> released,
            List<CompanionExperienceRewardFeedback> feedback) {
        return CompanionExperienceRewardDispatcher.dispatch(null, port, scope, null, POS,
                CompanionExperienceRewardRequest.Source.MINING,
                (level, position, amount) -> released.add(amount),
                (category, ignoredController) -> feedback.add(category));
    }

    private static void rejects(Runnable action) {
        boolean rejected = false;
        try {
            action.run();
        } catch (IllegalArgumentException | NullPointerException expected) {
            rejected = true;
        }
        assert rejected;
    }
}
