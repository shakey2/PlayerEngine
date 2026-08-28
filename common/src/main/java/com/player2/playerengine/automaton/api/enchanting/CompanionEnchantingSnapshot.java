package com.player2.playerengine.automaton.api.enchanting;

import java.util.Objects;
import java.util.UUID;

/**
 * Least-privilege read image.  Progress bits, lifetime XP, persistence paths,
 * inventory images, and transaction details intentionally do not cross this
 * boundary.
 */
public record CompanionEnchantingSnapshot(
        Availability availability,
        UUID stateGeneration,
        long revision,
        int experienceLevel,
        int enchantmentSeed
) {
    public enum Availability {
        AVAILABLE,
        UNAVAILABLE,
        RECOVERY_PENDING
    }

    public CompanionEnchantingSnapshot {
        availability = Objects.requireNonNull(availability, "availability");
        if (revision < 0L) {
            throw new IllegalArgumentException("revision must be non-negative");
        }
        if (experienceLevel < 0) {
            throw new IllegalArgumentException("experienceLevel must be non-negative");
        }
        if (availability == Availability.AVAILABLE) {
            Objects.requireNonNull(stateGeneration, "stateGeneration");
        }
    }

    public static CompanionEnchantingSnapshot unavailable() {
        return new CompanionEnchantingSnapshot(Availability.UNAVAILABLE, null, 0L, 0, 0);
    }
}
