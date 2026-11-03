package com.player2.playerengine.player2api.routing;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure surge routing by the UTC clock (owner decision, update section 5). Only the mod's suggestion changes. Nothing
 * switches when the payer's setting is off or the clock can't be read. Windows and weekdays are evaluated in UTC
 * only: this class never touches the system zone, the clock's own zone or {@code LocalDateTime.now()}.
 */
public final class SurgeRouter {
    private static final Logger LOGGER = LogManager.getLogger();

    /** Earlier instants are treated as an unreadable clock (a reset or broken clock). */
    public static final Instant PLAUSIBLE_MIN = Instant.parse("2026-10-01T00:00:00Z");
    /** Instants from here on are treated as an unreadable clock. */
    public static final Instant PLAUSIBLE_MAX = Instant.parse("2200-01-01T00:00:00Z");

    /** Outcome labels (disk log and operator status only). */
    public static final String SWITCHED = "switched";
    public static final String OUTSIDE_WINDOW = "outside_window";
    public static final String NO_RULE = "no_rule";
    public static final String NO_TARGET = "no_target";
    public static final String PAYER_OFF = "payer_off";
    public static final String CLOCK_UNREADABLE = "clock_unreadable";
    public static final String NO_SUGGESTION = "none";

    private static final long LOG_INTERVAL_NANOS = 60_000_000_000L;
    private static final AtomicLong lastUnreadableLogNanos = new AtomicLong(System.nanoTime() - LOG_INTERVAL_NANOS);

    private SurgeRouter() {
    }

    /** A suggestion after surge routing, and why it is or isn't the schedule's target. */
    public record Applied(@Nullable String suggestion, String outcome) {
    }

    /**
     * Reads the clock exactly once. Returns {@code null} when it can't be read ({@code null} clock, any
     * {@link RuntimeException}, a {@code null} instant) or the value is implausible, so nothing switches.
     */
    public static @Nullable Instant readClock(@Nullable Clock clock) {
        Instant now;
        try {
            now = clock == null ? null : clock.instant();
        } catch (RuntimeException e) {
            logUnreadable("clock threw " + e.getClass().getSimpleName());
            return null;
        }
        if (now == null) {
            logUnreadable("clock returned null");
            return null;
        }
        if (now.isBefore(PLAUSIBLE_MIN) || !now.isBefore(PLAUSIBLE_MAX)) {
            logUnreadable("clock value implausible");
            return null;
        }
        return now;
    }

    /**
     * Pure: no clock access. {@code now == null} means the clock could not be read, so nothing switches. Only an
     * exact model id with a rule that has a target switches, and only inside one of the rule's UTC windows.
     */
    public static @Nullable String apply(@Nullable String suggestion, SurgeSchedule schedule, boolean payerEnabled,
            @Nullable Instant now) {
        return evaluate(suggestion, schedule, payerEnabled, now).suggestion();
    }

    /** Same decision as {@link #apply} with the reason, for the pick's {@code surgeOutcome}. */
    public static Applied evaluate(@Nullable String suggestion, SurgeSchedule schedule, boolean payerEnabled,
            @Nullable Instant now) {
        if (suggestion == null) {
            return new Applied(null, NO_SUGGESTION);
        }
        if (!payerEnabled) {
            return new Applied(suggestion, PAYER_OFF);
        }
        if (now == null) {
            return new Applied(suggestion, CLOCK_UNREADABLE);
        }
        SurgeSchedule.Rule rule = schedule.ruleForExactModel(suggestion); // provider ids never match
        if (rule == null) {
            return new Applied(suggestion, NO_RULE);
        }
        if (rule.target() == null) {
            return new Applied(suggestion, NO_TARGET);
        }
        OffsetDateTime utc = now.atOffset(ZoneOffset.UTC);
        return rule.inWindow(utc) ? new Applied(rule.target(), SWITCHED) : new Applied(suggestion, OUTSIDE_WINDOW);
    }

    private static void logUnreadable(String reason) {
        long nowNanos = System.nanoTime();
        long last = lastUnreadableLogNanos.get();
        if (nowNanos - last >= LOG_INTERVAL_NANOS && lastUnreadableLogNanos.compareAndSet(last, nowNanos)) {
            LOGGER.debug("Player2 surge routing: {}; no surge switch is applied.", reason);
        }
    }
}
