package com.player2.playerengine.retrieval.learning;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Offline checks of the real rolling Deep Check window: cap, the exact window end, expiry one millisecond later and
 * the uncapped setting. A fixture clock replaces the wall clock (no sleeps); every case uses its own billing key and
 * removes only that key. Run by {@code DeepCheckRetrySelfTest}.
 */
public final class DeepCheckBudgetTrackerSelfTest {
    private static final long MINUTE_MS = 60_000L;

    private DeepCheckBudgetTrackerSelfTest() {}

    public static void runAll() {
        capHoldsUntilWindowEndAndExpiresAfter();
        zeroCallsPerWindowIsUncapped();
        windowStartUsesTheInstalledClock();
    }

    /**
     * Fixture-only bridge for the retry self-test in another package: runs {@code scenario} with the tracker on
     * {@code testClock} and always restores the system clock. Not a runtime or operator API.
     */
    public static void withClock(LongSupplier testClock, Runnable scenario) {
        DeepCheckBudgetTracker.setClockForSelfTest(testClock);
        try {
            scenario.run();
        } finally {
            DeepCheckBudgetTracker.setClockForSelfTest(null);
        }
    }

    /** Fixture-only bridge: forgets one fixture billing key (never a production key). */
    public static void clearKey(String billingKey) {
        DeepCheckBudgetTracker.resetForSelfTest(billingKey);
    }

    private static void capHoldsUntilWindowEndAndExpiresAfter() {
        String key = fixtureKey();
        AtomicLong now = new AtomicLong(1_000_000L);
        DeepCheckBudgetThresholds rule = new DeepCheckBudgetThresholds(3, 1);
        try {
            withClock(now::get, () -> {
                long start = now.get();
                for (int i = 1; i <= 3; i++) {
                    require(DeepCheckBudgetTracker.checkAndRecord(key, rule) == DeepCheckBudgetResult.OK,
                            "call " + i + " of 3 fits the window");
                }
                require(DeepCheckBudgetTracker.checkAndRecord(key, rule) == DeepCheckBudgetResult.CAP_REACHED,
                        "the fourth call in the window is refused");
                require(DeepCheckBudgetTracker.peek(key, rule).callCount() == 3, "a refused call is not counted");
                now.set(start + MINUTE_MS);
                require(DeepCheckBudgetTracker.peekCap(key, rule) == DeepCheckBudgetResult.CAP_REACHED,
                        "still capped at exactly the window end");
                require(DeepCheckBudgetTracker.checkAndRecord(key, rule) == DeepCheckBudgetResult.CAP_REACHED,
                        "no new call at exactly the window end");
                now.set(start + MINUTE_MS + 1L);
                require(DeepCheckBudgetTracker.peekCap(key, rule) == DeepCheckBudgetResult.OK,
                        "the window expires one millisecond after its end");
                require(DeepCheckBudgetTracker.checkAndRecord(key, rule) == DeepCheckBudgetResult.OK,
                        "a call after expiry is admitted");
                DeepCheckBudgetSnapshot after = DeepCheckBudgetTracker.peek(key, rule);
                require(after.callCount() == 1 && after.windowStartMs() == start + MINUTE_MS + 1L,
                        "a new window starts at expiry with one call");
            });
        } finally {
            clearKey(key);
        }
    }

    private static void zeroCallsPerWindowIsUncapped() {
        String key = fixtureKey();
        DeepCheckBudgetThresholds uncapped = new DeepCheckBudgetThresholds(0, 1);
        try {
            for (int i = 0; i < 5; i++) {
                require(DeepCheckBudgetTracker.checkAndRecord(key, uncapped) == DeepCheckBudgetResult.OK,
                        "callsPerWindow=0 never refuses");
            }
            require(DeepCheckBudgetTracker.peekCap(key, uncapped) == DeepCheckBudgetResult.OK, "uncapped peek");
            require(DeepCheckBudgetTracker.peek(key, uncapped).callCount() == 0, "uncapped calls are not counted");
        } finally {
            clearKey(key);
        }
    }

    private static void windowStartUsesTheInstalledClock() {
        String key = fixtureKey();
        DeepCheckBudgetThresholds rule = new DeepCheckBudgetThresholds(2, 5);
        try {
            withClock(() -> 42_000L, () -> {
                DeepCheckBudgetSnapshot first = DeepCheckBudgetTracker.peek(key, rule);
                require(first.windowStartMs() == 42_000L && first.callCount() == 0,
                        "a new window starts on the installed clock");
            });
        } finally {
            clearKey(key);
        }
    }

    private static String fixtureKey() {
        return "selftest-deep-check-" + UUID.randomUUID();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("DeepCheckBudgetTrackerSelfTest: " + message);
        }
    }
}
