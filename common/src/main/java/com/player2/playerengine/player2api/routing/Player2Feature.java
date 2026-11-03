package com.player2.playerengine.player2api.routing;

import java.util.Optional;

/**
 * The seven permanent Player2 resource (feature) keys. Exactly one is sent with every mod-built
 * {@code POST /v1/chat/completions} request in the {@code player2-resource} header.
 *
 * <p>The wire values never change once shipped: the player's per-feature model choice in the Player2
 * app's Mods tab is keyed by them. {@link com.player2.playerengine.player2api.AiTaskClass} is not this
 * enum and is not renamed into it (it stays a body-shape/log label).
 */
public enum Player2Feature {
    CHAT_AND_PERSONALITY("chat-and-personality"),
    DOING_TASKS("doing-tasks"),
    PLANNING_TASKS("planning-tasks"),
    SUMMARIES_AND_LABELS("summaries-and-labels"),
    LONG_TERM_MEMORY("long-term-memory"),
    FINDING_ACTIONS("finding-actions"),
    MOD_KNOWLEDGE("mod-knowledge");

    private final String key;

    Player2Feature(String key) {
        this.key = key;
    }

    /** Permanent wire value for the {@code player2-resource} header. */
    public String key() {
        return key;
    }

    /** Exact, case-sensitive lookup by wire value. */
    public static Optional<Player2Feature> fromKey(String key) {
        if (key == null) {
            return Optional.empty();
        }
        for (Player2Feature feature : values()) {
            if (feature.key.equals(key)) {
                return Optional.of(feature);
            }
        }
        return Optional.empty();
    }
}
