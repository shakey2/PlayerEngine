package com.player2.playerengine.automaton.api.experience;

/** Provides the already-bound companion's generic experience reward authority. */
@FunctionalInterface
public interface CompanionExperienceRewardProvider {
    CompanionExperienceRewardPort experienceRewardPort();
}
