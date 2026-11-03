package com.player2.playerengine.player2api;

/**
 * Classifies an AI call by request shape, for the body and the logs only.
 *
 * <p>{@link #DECISION} asks for a {@code json_object} response; every class is a log label. It does not route:
 * the {@code player2-resource} key and the suggested model come from the caller's
 * {@link com.player2.playerengine.player2api.routing.Player2Feature}, which every chat-completion builder requires
 * (one task class can map to several features, so the two are kept apart). No profile URL is ever chosen.
 */
public enum AiTaskClass {
    /** On-device retrieval only — never reaches a Player2 HTTP call. */
    RETRIEVAL,

    /** Rephrase / re-rank pass (deep check: Finding Actions). */
    RERANKING,

    /** Summaries, labels, waypoint polish and history compaction (text reply). */
    SUMMARIZATION,

    /** Planner / goal-decomposition step (text reply). */
    PLANNING,

    /** NPC chat completion / command pick ({@code json_object} reply). */
    DECISION
}
