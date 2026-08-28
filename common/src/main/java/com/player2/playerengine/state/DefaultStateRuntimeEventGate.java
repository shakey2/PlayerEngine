package com.player2.playerengine.state;

import java.util.EnumMap;
import java.util.Optional;

/** Pure edge/rate gate shared by default-state executors and deterministic contract tests. */
public final class DefaultStateRuntimeEventGate {
    public static final long INITIAL_FOLLOW_RETRY_TICKS = 20L;
    public static final long MAX_FOLLOW_RETRY_TICKS = 200L;
    public static final long HERO_REPEAT_EVENT_COOLDOWN_TICKS = 200L;

    private final EnumMap<DefaultStateRuntimeEvent, Long> lastHeroEmissionTick =
            new EnumMap<>(DefaultStateRuntimeEvent.class);
    private Boolean followWaiting;
    private DefaultStateRuntimeEvent heroReason;

    public Optional<DefaultStateRuntimeEvent> observeFollowWaiting(boolean waiting) {
        if (this.followWaiting != null && this.followWaiting == waiting) return Optional.empty();
        boolean wasWaiting = Boolean.TRUE.equals(this.followWaiting);
        this.followWaiting = waiting;
        if (waiting) return Optional.of(DefaultStateRuntimeEvent.FOLLOW_OWNER_WAITING);
        return wasWaiting ? Optional.of(DefaultStateRuntimeEvent.FOLLOW_OWNER_RESUMED) : Optional.empty();
    }

    /**
     * Reports HERO reason edges. Re-entering loss/unreachable/scan failures is rate-limited; boundary,
     * pending, mismatch, and blocked transitions remain ordinary state-change edges.
     */
    public Optional<DefaultStateRuntimeEvent> observeHeroReason(
            DefaultStateRuntimeEvent nextReason, long gameTick) {
        if (nextReason != null && !isHeroReason(nextReason)) {
            throw new IllegalArgumentException("not a HERO reason event: " + nextReason);
        }
        if (this.heroReason == nextReason) return Optional.empty();
        this.heroReason = nextReason;
        if (nextReason == null) return Optional.empty();

        if (nextReason == DefaultStateRuntimeEvent.HERO_TARGET_LOST
                || nextReason == DefaultStateRuntimeEvent.HERO_TARGET_UNREACHABLE
                || nextReason == DefaultStateRuntimeEvent.HERO_SCAN_WRONG_THREAD
                || nextReason == DefaultStateRuntimeEvent.HERO_SCAN_UNAVAILABLE) {
            Long lastTick = this.lastHeroEmissionTick.get(nextReason);
            if (lastTick != null && gameTick - lastTick < HERO_REPEAT_EVENT_COOLDOWN_TICKS) {
                return Optional.empty();
            }
            this.lastHeroEmissionTick.put(nextReason, gameTick);
        }
        return Optional.of(nextReason);
    }

    private static boolean isHeroReason(DefaultStateRuntimeEvent event) {
        return switch (event) {
            case HERO_TARGET_LOST, HERO_TARGET_UNREACHABLE, HERO_HARD_TETHER_RETURN,
                    HERO_ANCHOR_PENDING, HERO_PENDING_SAVE_RETRY, HERO_ANCHOR_INVALID,
                    HERO_DIMENSION_MISMATCH, HERO_SCAN_WRONG_THREAD, HERO_SCAN_UNAVAILABLE,
                    HERO_RETURN_BLOCKED -> true;
            default -> false;
        };
    }

    public static long nextFollowBackoffTicks(long currentBackoff) {
        if (currentBackoff < INITIAL_FOLLOW_RETRY_TICKS) {
            throw new IllegalArgumentException("follow backoff below initial value");
        }
        if (currentBackoff >= MAX_FOLLOW_RETRY_TICKS) return MAX_FOLLOW_RETRY_TICKS;
        return Math.min(MAX_FOLLOW_RETRY_TICKS, currentBackoff * 2L);
    }
}
