package com.player2.playerengine.agentic;

import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import java.util.List;

public record AgenticPlannerOutcome(
        AgenticPlanValidationResult validation,
        String planningSource,
        List<String> retrievedToolIds,
        String failureMessage,
        RetrievalResult retrievalResult,
        RetrievalTurnSnapshot retrievalSnapshot,
        String retrievalFailureReason,
        boolean retrievalFollowsMinecraft,
        boolean retrievalSubmissionBlocked
) {
    public AgenticPlannerOutcome(AgenticPlanValidationResult validation, String planningSource,
                                  List<String> retrievedToolIds, String failureMessage) {
        this(validation, planningSource, retrievedToolIds, failureMessage,
                null, null, null, false, false);
    }

    public boolean hasExecutablePlan() {
        return validation != null && validation.valid() && validation.sanitizedPlan() != null;
    }

    public String boundedRetrievalFailureReason() {
        if (RetrievalFailureReason.isCode(retrievalFailureReason)) return retrievalFailureReason;
        if (retrievalResult != null && retrievalResult.confidence() != null
                && RetrievalFailureReason.isCode(retrievalResult.confidence().reason())) {
            return retrievalResult.confidence().reason();
        }
        return "";
    }

    public boolean hasRetrievalDegradation() {
        return !boundedRetrievalFailureReason().isEmpty()
                && (retrievalSubmissionBlocked
                || (retrievalSnapshot != null && retrievalSnapshot.isEnglishFallback()));
    }

    /** Short, controlled English status for outer command-completion feedback only. */
    public String retrievalStatusForModel() {
        String reason = boundedRetrievalFailureReason();
        if (reason.isEmpty()) return "";
        if (retrievalSubmissionBlocked) {
            return "Agentic planning stopped before model submission because command retrieval failed ("
                    + reason + ").";
        }
        if (retrievalSnapshot != null && retrievalSnapshot.isEnglishFallback()) {
            return "Command retrieval fell back from " + retrievalSnapshot.resolvedPreferenceLocale()
                    + " to canonical English for this task (" + reason
                    + "); localized and learned aliases were not used.";
        }
        return "";
    }

    public AgenticPlannerOutcome withRetrievalStatus(
            RetrievalResult result,
            RetrievalTurnSnapshot snapshot,
            String failureReason,
            boolean followsMinecraft) {
        return new AgenticPlannerOutcome(validation, planningSource, retrievedToolIds, failureMessage,
                result, snapshot, failureReason, followsMinecraft, retrievalSubmissionBlocked);
    }
}
