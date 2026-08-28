package com.player2.playerengine.automaton.api.experience;

/** Neutral PlayerEngine-to-companion boundary for one synchronous XP reward. */
@FunctionalInterface
public interface CompanionExperienceRewardPort {
    CompanionExperienceRewardResult award(CompanionExperienceRewardRequest request);
}
