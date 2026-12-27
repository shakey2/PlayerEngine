package com.player2.playerengine.state;

import java.util.Objects;
import java.util.Optional;

/** Complete persisted policy and its single monotonic revision. */
public record CompanionDefaultStatePolicy(
        CompanionDefaultState desiredState,
        long persistenceRevision,
        Optional<HeroGuardTether> heroGuard) {

    public CompanionDefaultStatePolicy {
        desiredState = Objects.requireNonNull(desiredState, "desiredState");
        if (persistenceRevision < 0L) throw new IllegalArgumentException("negative persistenceRevision");
        heroGuard = heroGuard == null ? Optional.empty() : heroGuard;
        if (desiredState == CompanionDefaultState.HERO && heroGuard.isEmpty()) {
            throw new IllegalArgumentException("HERO policy requires a tether");
        }
        if (desiredState != CompanionDefaultState.HERO && heroGuard.isPresent()) {
            throw new IllegalArgumentException("non-HERO policy requires a null tether");
        }
    }

    public static CompanionDefaultStatePolicy empty(CompanionDefaultState desiredState, long revision) {
        return new CompanionDefaultStatePolicy(desiredState, revision, Optional.empty());
    }

    public static CompanionDefaultStatePolicy hero(long revision, HeroGuardTether tether) {
        return new CompanionDefaultStatePolicy(CompanionDefaultState.HERO, revision,
                Optional.of(Objects.requireNonNull(tether, "tether")));
    }
}
