package com.player2.playerengine.agentic;

import com.player2.playerengine.agentic.AgenticToolContextBuilder.AgenticToolContext;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Environment-free regression coverage for the sealed agentic retrieval lifecycle. */
public final class AgenticRetrievalLifecycleSelfTest {
    private static final String PACK_HASH = "a".repeat(64);
    private static final String CANONICAL_HASH = "b".repeat(64);

    private AgenticRetrievalLifecycleSelfTest() {}

    public static void runAll() {
        inheritedSealedFailureBlocksSubmission();
        directFallbackCarriesEffectiveStatus();
        inheritedCommittedFallbackRemainsUsable();
    }

    private static void inheritedSealedFailureBlocksSubmission() {
        UUID owner = UUID.fromString("10000000-0000-0000-0000-000000000001");
        RetrievalTurnSnapshot localized = RetrievalTurnSnapshot.available(
                owner, "fr_fr", "fr_fr", PACK_HASH, CANONICAL_HASH, 0L, false);
        RetrievalResult failed = typedFailure(RetrievalFailureReason.PACK_SCHEMA_INVALID);
        RetrievalTurnHandoff handoff = new RetrievalTurnHandoff(localized, true);
        AgenticToolContext context = new AgenticToolContext(
                List.of(), null, List.of(), localized, failed,
                RetrievalFailureReason.PACK_SCHEMA_INVALID.code(), handoff.followsMinecraft());
        RetrievalTurnCoordinator sealed = RetrievalTurnCoordinator.sealed(
                handoff.snapshot(), handoff.followsMinecraft());

        require(AgenticPlannerService.shouldAbortBeforeSubmission(context, sealed),
                "sealed typed retrieval failure did not block submission");
        AtomicInteger modelSubmissionCalls = new AtomicInteger();
        AgenticPlannerOutcome outcome = AgenticPlannerService.executeAfterRetrievalFence(
                context, List.of(), sealed, () -> {
                    modelSubmissionCalls.incrementAndGet();
                    return new AgenticPlannerOutcome(
                            AgenticPlanValidationResult.invalid(List.of("unexpected_submission")),
                            "fixture", List.of(), "unexpected submission");
                });
        require(modelSubmissionCalls.get() == 0,
                "sealed retrieval failure reached the model submission supplier");
        require(outcome.retrievalSubmissionBlocked() && !outcome.hasExecutablePlan(),
                "blocked outcome remained executable");
        require(outcome.retrievalStatusForModel().contains("stopped before model submission")
                        && count(outcome.retrievalStatusForModel(),
                        RetrievalFailureReason.PACK_SCHEMA_INVALID.code()) == 1,
                "blocked model status was missing or duplicated");

        String prompt = AgenticPlannerPrompt.userPrompt("collect nearby drops", context);
        require(prompt.contains("reason=" + RetrievalFailureReason.PACK_SCHEMA_INVALID.code())
                        && !prompt.contains("reason=AVAILABLE"),
                "typed retrieval failure was hidden by stale AVAILABLE provenance");
    }

    private static void directFallbackCarriesEffectiveStatus() {
        UUID owner = UUID.fromString("10000000-0000-0000-0000-000000000002");
        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                owner, "fr_fr", RetrievalFailureReason.PACK_UNAVAILABLE.code(),
                CANONICAL_HASH, 3L, false);
        RetrievalResult english = new RetrievalResult(List.of(), new RetrievalConfidence(
                1.0, 0.0, 1.0, 1.0, false, false, RetrievalConfidence.REASON_STRONG));
        AgenticPlannerOutcome base = new AgenticPlannerOutcome(
                AgenticPlanValidationResult.invalid(List.of("fixture")),
                "fixture", List.of(), "fixture");
        AgenticPlannerOutcome attached = base.withRetrievalStatus(
                english, fallback, RetrievalFailureReason.PACK_UNAVAILABLE.code(), false);

        require(attached.hasRetrievalDegradation() && !attached.retrievalSubmissionBlocked(),
                "direct fallback was not carried as a degradation");
        require(attached.retrievalStatusForModel().contains("fell back from fr_fr")
                        && count(attached.retrievalStatusForModel(),
                        RetrievalFailureReason.PACK_UNAVAILABLE.code()) == 1,
                "direct fallback model status was missing or duplicated");
    }

    private static void inheritedCommittedFallbackRemainsUsable() {
        UUID owner = UUID.fromString("10000000-0000-0000-0000-000000000003");
        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                owner, "fr_fr", RetrievalFailureReason.KILL_SWITCH_ENGLISH.code(),
                CANONICAL_HASH, 0L, true);
        RetrievalResult english = new RetrievalResult(List.of(), new RetrievalConfidence(
                1.0, 0.0, 1.0, 1.0, false, false, RetrievalConfidence.REASON_STRONG));
        AgenticToolContext context = new AgenticToolContext(
                List.of(), null, List.of(), fallback, english, null, false);
        require(!AgenticPlannerService.shouldAbortBeforeSubmission(
                        context, RetrievalTurnCoordinator.sealed(fallback)),
                "sealed committed English fallback was incorrectly treated as a new failure");
    }

    private static RetrievalResult typedFailure(RetrievalFailureReason reason) {
        return new RetrievalResult(List.of(), new RetrievalConfidence(
                0.0, 0.0, 0.0, 0.0, true, true, reason.code()));
    }

    private static int count(String value, String token) {
        int found = 0;
        int at = 0;
        while (value != null && token != null && !token.isEmpty()
                && (at = value.indexOf(token, at)) >= 0) {
            found++;
            at += token.length();
        }
        return found;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
