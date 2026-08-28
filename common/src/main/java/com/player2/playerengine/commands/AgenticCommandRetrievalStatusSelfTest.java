package com.player2.playerengine.commands;

import com.player2.playerengine.agentic.AgenticPlanValidationResult;
import com.player2.playerengine.agentic.AgenticPlanExecutor;
import com.player2.playerengine.agentic.AgenticPlannerOutcome;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalTurnHandoff;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pure checks for player-notice policy and exactly-once outer model status composition. */
public final class AgenticCommandRetrievalStatusSelfTest {
    private static final String CANONICAL_HASH = "c".repeat(64);

    private AgenticCommandRetrievalStatusSelfTest() {}

    public static void runAll() {
        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                UUID.fromString("20000000-0000-0000-0000-000000000001"),
                "fr_fr", RetrievalFailureReason.PACK_UNAVAILABLE.code(),
                CANONICAL_HASH, 0L, false);
        RetrievalTurnHandoff explicitHandoff = new RetrievalTurnHandoff(fallback, false);
        AgenticPlannerOutcome explicit = outcome(explicitHandoff,
                RetrievalFailureReason.PACK_UNAVAILABLE.code(), false);
        require(AgenticCommand.shouldReportRetrievalFallbackToPlayer(explicit),
                "explicit fallback did not request player feedback");

        RetrievalTurnHandoff followsHandoff = new RetrievalTurnHandoff(fallback, true);
        AgenticPlannerOutcome followsMinecraft = outcome(followsHandoff,
                RetrievalFailureReason.PACK_UNAVAILABLE.code(), false);
        require(!AgenticCommand.shouldReportRetrievalFallbackToPlayer(followsMinecraft),
                "Follow Minecraft fallback produced per-turn player chat");

        AgenticPlannerOutcome unsupported = outcome(explicitHandoff,
                RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code(), false);
        require(!AgenticCommand.shouldReportRetrievalFallbackToPlayer(unsupported),
                "unsupported client locale produced player chat");

        RetrievalTurnSnapshot frozenUnsupported = RetrievalTurnSnapshot.withEnglishFallback(
                UUID.fromString("20000000-0000-0000-0000-000000000002"),
                "fr_fr", RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code(),
                CANONICAL_HASH, 0L, false);
        RetrievalTurnHandoff frozenUnsupportedHandoff = new RetrievalTurnHandoff(frozenUnsupported, false);
        AgenticPlannerOutcome typedPackAfterUnsupported = outcome(frozenUnsupportedHandoff,
                RetrievalFailureReason.PACK_UNAVAILABLE.code(), true);
        require(!AgenticCommand.shouldReportRetrievalFallbackToPlayer(typedPackAfterUnsupported),
                "typed pack failure ignored frozen unsupported-locale provenance");

        RetrievalTurnSnapshot frozenInvalid = RetrievalTurnSnapshot.withEnglishFallback(
                UUID.fromString("20000000-0000-0000-0000-000000000003"),
                "de_de", RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code(),
                CANONICAL_HASH, 0L, false);
        AgenticPlannerOutcome typedPackAfterInvalid = outcome(
                new RetrievalTurnHandoff(frozenInvalid, false),
                RetrievalFailureReason.PACK_SCHEMA_INVALID.code(), true);
        require(!AgenticCommand.shouldReportRetrievalFallbackToPlayer(typedPackAfterInvalid),
                "typed pack failure ignored frozen persisted-locale-invalid provenance");

        String status = explicit.retrievalStatusForModel();
        String legacyOnce = AgenticCommand.modelStatusForTerminal(
                AgenticPlanExecutor.CompletionRoute.LEGACY_GENERIC,
                "completed", status, new AtomicBoolean());
        String legacyTwice = AgenticCommand.modelStatusForTerminal(
                AgenticPlanExecutor.CompletionRoute.LEGACY_GENERIC,
                legacyOnce, status, new AtomicBoolean());
        require(legacyOnce.equals(legacyTwice) && count(legacyOnce, status) == 1,
                "legacy retrieval model status was duplicated");

        AtomicBoolean durableGate = new AtomicBoolean();
        String durableOnce = AgenticCommand.modelStatusForTerminal(
                AgenticPlanExecutor.CompletionRoute.DURABLE_OUTBOX,
                "completed", status, durableGate);
        String durableTwice = AgenticCommand.modelStatusForTerminal(
                AgenticPlanExecutor.CompletionRoute.DURABLE_OUTBOX,
                "completed", status, durableGate);
        require(durableOnce.equals(status) && durableTwice.isEmpty()
                        && count(durableOnce, status) == 1,
                "durable retrieval model status was not exactly once");
    }

    private static AgenticPlannerOutcome outcome(
            RetrievalTurnHandoff handoff, String reason, boolean blocked) {
        return new AgenticPlannerOutcome(
                AgenticPlanValidationResult.invalid(List.of("fixture")),
                "fixture", List.of(), "fixture", null, handoff.snapshot(), reason,
                handoff.followsMinecraft(), blocked);
    }

    private static int count(String value, String token) {
        int found = 0;
        int at = 0;
        while ((at = value.indexOf(token, at)) >= 0) {
            found++;
            at += token.length();
        }
        return found;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
