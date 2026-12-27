package com.player2.playerengine.retrieval.learning;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Extra per-billing-key cap for B5 deep-check calls (in addition to A4).
 */
public final class DeepCheckBudgetTracker {

    private static final Logger LOGGER = LogManager.getLogger(DeepCheckBudgetTracker.class);

    /** Wall clock of the rolling window; only {@link DeepCheckBudgetTrackerSelfTest} replaces it. */
    private static final LongSupplier SYSTEM_CLOCK = System::currentTimeMillis;
    private static volatile LongSupplier clock = SYSTEM_CLOCK;

    private static final class WindowState {
        final AtomicInteger callCount = new AtomicInteger(0);
        volatile long windowStartMs = clock.getAsLong();
    }

    private static final ConcurrentHashMap<String, WindowState> WINDOWS = new ConcurrentHashMap<>();

    private DeepCheckBudgetTracker() {}

    public static DeepCheckBudgetSnapshot peek(String billingKey, DeepCheckBudgetThresholds thresholds) {
        if (billingKey == null || thresholds.callsPerWindow() <= 0) {
            return new DeepCheckBudgetSnapshot(0, 0, 0);
        }
        WindowState ws = getOrCreate(billingKey);
        long windowMs = (long) thresholds.windowMinutes() * 60_000L;
        synchronized (ws) {
            resetIfExpired(ws, windowMs);
            return new DeepCheckBudgetSnapshot(
                    ws.callCount.get(), ws.windowStartMs, ws.windowStartMs + windowMs);
        }
    }

    public static DeepCheckBudgetResult peekCap(String billingKey, DeepCheckBudgetThresholds thresholds) {
        if (billingKey == null || thresholds.callsPerWindow() <= 0) {
            return DeepCheckBudgetResult.OK;
        }
        long windowMs = (long) thresholds.windowMinutes() * 60_000L;
        WindowState ws = getOrCreate(billingKey);
        synchronized (ws) {
            resetIfExpired(ws, windowMs);
            if (ws.callCount.get() >= thresholds.callsPerWindow()) {
                return DeepCheckBudgetResult.CAP_REACHED;
            }
            return DeepCheckBudgetResult.OK;
        }
    }

    public static DeepCheckBudgetResult checkAndRecord(String billingKey, DeepCheckBudgetThresholds thresholds) {
        if (billingKey == null || thresholds.callsPerWindow() <= 0) {
            return DeepCheckBudgetResult.OK;
        }
        long windowMs = (long) thresholds.windowMinutes() * 60_000L;
        WindowState ws = getOrCreate(billingKey);
        synchronized (ws) {
            resetIfExpired(ws, windowMs);
            int count = ws.callCount.incrementAndGet();
            if (count > thresholds.callsPerWindow()) {
                ws.callCount.decrementAndGet();
                LOGGER.debug("[B5] deep_check_cap_skip billingKey={} count={}", billingKey, count - 1);
                return DeepCheckBudgetResult.CAP_REACHED;
            }
            return DeepCheckBudgetResult.OK;
        }
    }

    private static WindowState getOrCreate(String billingKey) {
        return WINDOWS.computeIfAbsent(billingKey, k -> new WindowState());
    }

    /** Self-test seam: installs a clock ({@code null} restores the system clock). */
    static void setClockForSelfTest(LongSupplier testClock) {
        clock = testClock == null ? SYSTEM_CLOCK : testClock;
    }

    /** Self-test seam: forgets one fixture billing key's window. */
    static void resetForSelfTest(String billingKey) {
        if (billingKey != null) {
            WINDOWS.remove(billingKey);
        }
    }

    private static void resetIfExpired(WindowState ws, long windowMs) {
        long now = clock.getAsLong();
        if (now > ws.windowStartMs + windowMs) {
            ws.windowStartMs = now;
            ws.callCount.set(0);
        }
    }
}
