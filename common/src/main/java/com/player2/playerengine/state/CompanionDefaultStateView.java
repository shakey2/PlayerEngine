package com.player2.playerengine.state;

import java.util.Objects;
import java.util.Optional;

/** Read-only desired/observed snapshot. Reason values are fixed bounded tokens, never diagnostics. */
public record CompanionDefaultStateView(
        CompanionDefaultState desiredState,
        CompanionDefaultExecutionStatus executionStatus,
        long persistenceRevision,
        Optional<String> controlledReasonToken,
        Optional<HeroGuardView> heroGuardView) {

    public CompanionDefaultStateView(CompanionDefaultState desiredState,
                                      CompanionDefaultExecutionStatus executionStatus,
                                      long persistenceRevision,
                                      Optional<String> controlledReasonToken) {
        this(desiredState, executionStatus, persistenceRevision, controlledReasonToken, Optional.empty());
    }

    public CompanionDefaultStateView {
        desiredState = Objects.requireNonNull(desiredState, "desiredState");
        executionStatus = Objects.requireNonNull(executionStatus, "executionStatus");
        if (persistenceRevision < 0L) throw new IllegalArgumentException("negative persistenceRevision");
        controlledReasonToken = controlledReasonToken == null ? Optional.empty() : controlledReasonToken;
        controlledReasonToken = controlledReasonToken.map(CompanionDefaultStateView::requireBoundedToken);
        heroGuardView = heroGuardView == null ? Optional.empty() : heroGuardView;
        if (desiredState != CompanionDefaultState.HERO && heroGuardView.isPresent()) {
            throw new IllegalArgumentException("non-HERO view cannot expose heroGuardView");
        }
    }

    public static CompanionDefaultStateView unloaded(CompanionDefaultState desiredState, long revision) {
        boolean pendingHero = desiredState == CompanionDefaultState.HERO;
        return new CompanionDefaultStateView(desiredState, CompanionDefaultExecutionStatus.UNLOADED,
                revision, pendingHero ? Optional.of("HERO_ANCHOR_PENDING") : Optional.empty(), pendingHero
                        ? Optional.of(new HeroGuardView(HeroGuardTether.pending(),
                        HeroGuardView.HeroGuardActivity.PENDING_ANCHOR,
                        Optional.of("HERO_ANCHOR_PENDING")))
                        : Optional.empty());
    }

    private static String requireBoundedToken(String token) {
        if (token.isBlank() || token.length() > 64 || !token.matches("[A-Z0-9_]+")) {
            throw new IllegalArgumentException("invalid controlled reason token");
        }
        return token;
    }
}
