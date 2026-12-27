package com.player2.playerengine.automaton.api.experience;

import java.util.Objects;

/** Immutable, bounded request carrying only the native positive reward amount and source. */
public record CompanionExperienceRewardRequest(long amount, Source source) {
    public CompanionExperienceRewardRequest {
        if (amount <= 0) {
            throw new IllegalArgumentException("experience reward amount must be positive");
        }
        Objects.requireNonNull(source, "source");
    }

    public enum Source {
        MINING,
        FURNACE_EXTRACTION
    }
}
