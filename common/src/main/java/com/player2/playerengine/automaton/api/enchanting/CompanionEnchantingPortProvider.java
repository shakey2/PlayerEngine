package com.player2.playerengine.automaton.api.enchanting;

/**
 * Narrow provider used by PlayerEngine gameplay code to obtain the neutral
 * enchanting state port for its already-bound companion.
 */
@FunctionalInterface
public interface CompanionEnchantingPortProvider {
    CompanionEnchantingStatePort enchantingStatePort();
}
