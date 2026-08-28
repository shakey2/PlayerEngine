package com.player2.playerengine.state;

import java.util.Objects;
import java.util.Optional;

/** Persisted HERO tether plus bounded, non-authoritative runtime projection. */
public record HeroGuardView(
        HeroGuardTether tether,
        HeroGuardActivity activity,
        Optional<String> controlledReasonToken) {

    public enum HeroGuardActivity {
        PENDING_ANCHOR,
        INACTIVE,
        AUTHORITY_BLOCKED,
        APPLY_PENDING,
        APPLY_FAILED,
        DEFERRED_FOREGROUND,
        PREEMPTED_SAFETY,
        DIMENSION_MISMATCH,
        WATCHING,
        RETURNING,
        RETURN_BACKOFF,
        PURSUING
    }

    public HeroGuardView {
        tether = Objects.requireNonNull(tether, "tether");
        activity = Objects.requireNonNull(activity, "activity");
        controlledReasonToken = controlledReasonToken == null ? Optional.empty() : controlledReasonToken;
        controlledReasonToken = controlledReasonToken.map(HeroGuardView::boundedReason);
    }

    public static HeroGuardView inactive(HeroGuardTether tether) {
        return new HeroGuardView(tether,
                tether.anchorState() == HeroGuardTether.AnchorState.PENDING
                        ? HeroGuardActivity.PENDING_ANCHOR : HeroGuardActivity.INACTIVE,
                Optional.empty());
    }

    public HeroGuardView withActivity(HeroGuardActivity next, Optional<String> reason) {
        return new HeroGuardView(this.tether, next, reason);
    }

    private static String boundedReason(String token) {
        if (token.isBlank() || token.length() > 64 || !token.matches("[A-Z0-9_]+")) {
            throw new IllegalArgumentException("invalid HERO reason");
        }
        return token;
    }
}
