package com.player2.playerengine.executor;

import com.player2.playerengine.player2api.config.BudgetThresholds;
import com.player2.playerengine.player2api.decision.DecisionOutcome.ReservationState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Per-billing-key rolling call-count tracker (Phase A4).
 *
 * <p>All state is checked/updated lazily when a completion is about to be dispatched.
 * No background thread is needed — windows reset on the next call attempt after expiry.
 *
 * <p>Thread-safe: each billing key's {@link WindowState} uses atomic fields.
 */
public final class BudgetTracker {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final LongSupplier SYSTEM_CLOCK = System::currentTimeMillis;
    private static volatile LongSupplier clock = SYSTEM_CLOCK;
    private static final AtomicBoolean NEGATIVE_RESERVED_WARNED = new AtomicBoolean(false);

    private BudgetTracker() {
    }

    /** Result of a budget check for a single completion attempt. */
    public enum BudgetCheckResult {
        OK, SOFT_LIMIT, HARD_LIMIT
    }

    /** Rolling window state for one billing key. */
    static final class WindowState {
        final AtomicInteger callCount = new AtomicInteger(0);
        volatile long windowStartMs = now();
        final AtomicBoolean softMessagedThisWindow = new AtomicBoolean(false);
        final AtomicBoolean hardMessagedThisWindow = new AtomicBoolean(false);
        /** Chat slots held by command-decision admission in this window; guarded by {@code synchronized (this)}. */
        int reserved;
    }

    /** Outcome of {@link #reserveChatSlot}: a handle (possibly {@link ChatSlotReservation#NONE}) or the binding limit. */
    public record SlotReservation(ChatSlotReservation reservation, BudgetCheckResult refusal) {
        public boolean admitted() {
            return reservation != null;
        }
    }

    /** Snapshot for status display (immutable view). */
    public record WindowSnapshot(int callCount, long windowStartMs, long windowEndMs) {
    }

    private static final ConcurrentHashMap<String, WindowState> WINDOWS = new ConcurrentHashMap<>();

    private static WindowState getOrCreate(String billingKey) {
        return WINDOWS.computeIfAbsent(billingKey, k -> new WindowState());
    }

    /**
     * Record one LLM call attempt for the given billing key and return whether any call-count limit
     * is reached. Call this before every completion dispatch.
     *
     * @param config either a {@link com.player2.playerengine.player2api.config.Player2ServerRuntimeConfig}
     *               (OWNER_PAYS_ALL) or a {@link com.player2.playerengine.player2api.config.PlayerBudgetConfig}
     *               (PROMPTER_PAYS) — both implement {@link BudgetThresholds}.
     */
    public static BudgetCheckResult checkAndRecord(String billingKey, BudgetThresholds config) {
        if (billingKey == null) {
            return BudgetCheckResult.OK;
        }
        int soft = config.getSoftBudgetCallsPerWindow();
        int hard = config.getHardBudgetCallsPerWindow();
        if (soft == 0 && hard == 0) {
            return BudgetCheckResult.OK;
        }

        long windowMs = (long) config.getBudgetWindowMinutes() * 60_000L;
        WindowState ws = getOrCreate(billingKey);

        synchronized (ws) {
            long now = now();
            if (now > ws.windowStartMs + windowMs) {
                ws.windowStartMs = now;
                ws.callCount.set(1);
                ws.softMessagedThisWindow.set(false);
                ws.hardMessagedThisWindow.set(false);
                ws.reserved = 0;
                LOGGER.debug("BudgetTracker: window reset for billingKey={}", billingKey);
                return BudgetCheckResult.OK;
            }
            if (ws.reserved == 0) {
                int count = ws.callCount.incrementAndGet();
                if (hard > 0 && count > hard) {
                    return BudgetCheckResult.HARD_LIMIT;
                }
                if (soft > 0 && count > soft) {
                    return BudgetCheckResult.SOFT_LIMIT;
                }
                return BudgetCheckResult.OK;
            }
            // A decision holds a chat slot: decide before counting, so a hard refusal caused only by the
            // reservation is not recorded (that call is never sent).
            int base = ws.callCount.get() + 1;
            if ((hard > 0 && base > hard) || (soft > 0 && base > soft)) {
                ws.callCount.incrementAndGet();
                return hard > 0 && base > hard ? BudgetCheckResult.HARD_LIMIT : BudgetCheckResult.SOFT_LIMIT;
            }
            int withReserved = base + ws.reserved;
            if (hard > 0 && withReserved > hard) {
                return BudgetCheckResult.HARD_LIMIT;
            }
            ws.callCount.incrementAndGet();
            if (soft > 0 && withReserved > soft) {
                return BudgetCheckResult.SOFT_LIMIT;
            }
            return BudgetCheckResult.OK;
        }
    }

    /**
     * Budget check for the chat call that owns a decision's chat-slot reservation. Settles the handle exactly once,
     * also when no limit is configured any more: a transferred handle of the live window is consumed into the call
     * count without a limit comparison; anything else is settled and the call records as
     * {@link #checkAndRecord(String, BudgetThresholds)}.
     */
    public static BudgetCheckResult checkAndRecord(String billingKey, BudgetThresholds config,
            ChatSlotReservation reservation) {
        if (reservation == null || reservation.isNone()) {
            return checkAndRecord(billingKey, config);
        }
        if (billingKey == null || !billingKey.equals(reservation.billingKey())) {
            reservation.release();
            return checkAndRecord(billingKey, config);
        }
        int soft = config.getSoftBudgetCallsPerWindow();
        int hard = config.getHardBudgetCallsPerWindow();
        boolean limited = soft != 0 || hard != 0;
        long windowMs = (long) config.getBudgetWindowMinutes() * 60_000L;
        WindowState ws = WINDOWS.get(billingKey);
        if (ws == null || reservation.windowOwner != ws) {
            // Operator reset dropped the window the handle was counted in.
            reservation.settle(ReservationState.CONSUMED);
            return checkAndRecord(billingKey, config);
        }
        synchronized (ws) {
            long now = now();
            if (now > ws.windowStartMs + windowMs) {
                reservation.settle(ReservationState.CONSUMED);
                if (!limited) {
                    return BudgetCheckResult.OK;
                }
                ws.windowStartMs = now;
                ws.callCount.set(1);
                ws.softMessagedThisWindow.set(false);
                ws.hardMessagedThisWindow.set(false);
                ws.reserved = 0;
                LOGGER.debug("BudgetTracker: window reset for billingKey={}", billingKey);
                return BudgetCheckResult.OK;
            }
            boolean currentWindow = reservation.windowStartMs() == ws.windowStartMs;
            if (currentWindow && reservation.casState(ReservationState.TRANSFERRED, ReservationState.CONSUMED)) {
                decrementReserved(ws, billingKey);
                if (limited) {
                    ws.callCount.incrementAndGet();
                }
                return BudgetCheckResult.OK;
            }
            if (currentWindow && reservation.casState(ReservationState.RESERVED, ReservationState.CONSUMED)) {
                // Never handed over: drop its slot so the count cannot leak, then record as a plain call.
                decrementReserved(ws, billingKey);
            } else {
                reservation.settle(ReservationState.CONSUMED);
            }
            return checkAndRecord(billingKey, config);
        }
    }

    /**
     * Reserve one chat-call slot for a command decision without recording a call or touching any message flag.
     * With no call limit configured returns {@link ChatSlotReservation#NONE}. An expired window is rolled over with
     * {@code callCount = 0} (a reservation is not a call). Refused when {@code callCount + reserved + 1} exceeds the
     * lowest positive limit; the refusal names {@code HARD_LIMIT} when the hard limit binds, else {@code SOFT_LIMIT}.
     */
    public static SlotReservation reserveChatSlot(String billingKey, BudgetThresholds config) {
        if (billingKey == null) {
            return new SlotReservation(ChatSlotReservation.NONE, null);
        }
        int soft = config.getSoftBudgetCallsPerWindow();
        int hard = config.getHardBudgetCallsPerWindow();
        if (soft <= 0 && hard <= 0) {
            return new SlotReservation(ChatSlotReservation.NONE, null);
        }
        int limit = soft > 0 && hard > 0 ? Math.min(soft, hard) : Math.max(soft, hard);
        long windowMs = (long) config.getBudgetWindowMinutes() * 60_000L;
        WindowState ws = getOrCreate(billingKey);
        synchronized (ws) {
            long now = now();
            if (now > ws.windowStartMs + windowMs) {
                ws.windowStartMs = now;
                ws.callCount.set(0);
                ws.softMessagedThisWindow.set(false);
                ws.hardMessagedThisWindow.set(false);
                ws.reserved = 0;
                LOGGER.debug("BudgetTracker: window reset by reservation for billingKey={}", billingKey);
            }
            int next = ws.callCount.get() + ws.reserved + 1;
            if (next <= limit) {
                ws.reserved++;
                return new SlotReservation(new ChatSlotReservation(billingKey, ws, ws.windowStartMs,
                        ReservationState.RESERVED), null);
            }
            return new SlotReservation(null, hard > 0 && next > hard
                    ? BudgetCheckResult.HARD_LIMIT : BudgetCheckResult.SOFT_LIMIT);
        }
    }

    static boolean release(ChatSlotReservation reservation) {
        if (reservation == null || reservation.isNone()) {
            return false;
        }
        WindowState ws = WINDOWS.get(reservation.billingKey());
        if (ws == null || reservation.windowOwner != ws) {
            return reservation.settle(ReservationState.RELEASED);
        }
        synchronized (ws) {
            if (!reservation.settle(ReservationState.RELEASED)) {
                return false;
            }
            if (reservation.windowStartMs() == ws.windowStartMs) {
                decrementReserved(ws, reservation.billingKey());
            }
            return true;
        }
    }

    /** A repair is optional. Keep capacity for the final chat, including when another bot owns a slot. */
    public static boolean canAffordRepairAndChat(String billingKey, BudgetThresholds config, ChatSlotReservation chat) {
        if (billingKey == null) return false;
        int soft = config.getSoftBudgetCallsPerWindow();
        int hard = config.getHardBudgetCallsPerWindow();
        if (soft <= 0 && hard <= 0) return true;
        int limit = soft > 0 && hard > 0 ? Math.min(soft, hard) : Math.max(soft, hard);
        WindowState ws = WINDOWS.get(billingKey);
        if (ws == null) return limit >= 2;
        synchronized (ws) {
            if (now() > ws.windowStartMs + config.getBudgetWindowMinutes() * 60_000L) return limit >= 2;
            boolean held = chat != null && chat.windowOwner == ws && chat.windowStartMs() == ws.windowStartMs
                    && chat.state() == ReservationState.RESERVED;
            return (long) ws.callCount.get() + ws.reserved + (held ? 1 : 2) <= limit;
        }
    }

    /** Chat slots currently reserved in the key's window (read-only; for status and tests). */
    public static int reservedSlots(String billingKey) {
        if (billingKey == null) return 0;
        WindowState ws = WINDOWS.get(billingKey);
        if (ws == null) return 0;
        synchronized (ws) {
            return ws.reserved;
        }
    }

    private static void decrementReserved(WindowState ws, String billingKey) {
        assert ws.reserved > 0 : "reserved chat slots would go negative";
        if (ws.reserved <= 0) {
            ws.reserved = 0;
            if (NEGATIVE_RESERVED_WARNED.compareAndSet(false, true)) {
                LOGGER.warn("BudgetTracker: reserved chat-slot count clamped at 0 for billingKey={}", billingKey);
            }
            return;
        }
        ws.reserved--;
    }

    private static long now() {
        return clock.getAsLong();
    }

    /** Offline self-test seam: replace the wall clock used for window arithmetic. Holds no data. */
    public static void installTestClock(LongSupplier testClock) {
        clock = testClock != null ? testClock : SYSTEM_CLOCK;
    }

    /** Offline self-test seam: restore the wall clock. */
    public static void clearTestClock() {
        clock = SYSTEM_CLOCK;
    }

    /**
     * Read-only budget check for probe / status (does not increment call count).
     */
    public static BudgetCheckResult peek(String billingKey, BudgetThresholds config) {
        if (billingKey == null) {
            return BudgetCheckResult.OK;
        }
        int soft = config.getSoftBudgetCallsPerWindow();
        int hard = config.getHardBudgetCallsPerWindow();
        if (soft == 0 && hard == 0) {
            return BudgetCheckResult.OK;
        }
        long windowMs = (long) config.getBudgetWindowMinutes() * 60_000L;
        WindowState ws = WINDOWS.get(billingKey);
        if (ws == null) {
            return BudgetCheckResult.OK;
        }
        synchronized (ws) {
            long now = now();
            if (now > ws.windowStartMs + windowMs) {
                return BudgetCheckResult.OK;
            }
            int nextCount = ws.callCount.get() + 1;
            if (hard > 0 && nextCount > hard) {
                return BudgetCheckResult.HARD_LIMIT;
            }
            if (soft > 0 && nextCount > soft) {
                return BudgetCheckResult.SOFT_LIMIT;
            }
            return BudgetCheckResult.OK;
        }
    }

    /**
     * Returns true (and marks the flag) the first time a soft-limit message should be sent in the
     * current window for this billing key. Subsequent calls within the same window return false.
     */
    public static boolean shouldSendSoftMessage(String billingKey) {
        if (billingKey == null) return false;
        WindowState ws = getOrCreate(billingKey);
        return ws.softMessagedThisWindow.compareAndSet(false, true);
    }

    /**
     * Returns true (and marks the flag) the first time a hard-limit message should be sent in the
     * current window for this billing key. Subsequent calls within the same window return false.
     */
    public static boolean shouldSendHardMessage(String billingKey) {
        if (billingKey == null) return false;
        WindowState ws = getOrCreate(billingKey);
        return ws.hardMessagedThisWindow.compareAndSet(false, true);
    }

    /** Reset the window for a single billing key (operator command). */
    public static void reset(String billingKey) {
        if (billingKey == null) return;
        WINDOWS.remove(billingKey);
        LOGGER.info("BudgetTracker: window reset (operator) for billingKey={}", billingKey);
    }

    /** Reset all windows (operator /budget reset). */
    public static void resetAll() {
        int count = WINDOWS.size();
        WINDOWS.clear();
        LOGGER.info("BudgetTracker: all windows reset (operator), clearedCount={}", count);
    }

    /** Return an immutable snapshot of all current windows for status display. */
    public static Map<String, WindowSnapshot> statusSnapshot(BudgetThresholds config) {
        long windowMs = (long) config.getBudgetWindowMinutes() * 60_000L;
        Map<String, WindowSnapshot> result = new HashMap<>();
        for (Map.Entry<String, WindowState> entry : WINDOWS.entrySet()) {
            WindowState ws = entry.getValue();
            result.put(entry.getKey(),
                    new WindowSnapshot(ws.callCount.get(), ws.windowStartMs, ws.windowStartMs + windowMs));
        }
        return Collections.unmodifiableMap(result);
    }

    /** Returns the stricter of two check results. */
    public static BudgetCheckResult stricter(BudgetCheckResult a, BudgetCheckResult b) {
        if (a == BudgetCheckResult.HARD_LIMIT || b == BudgetCheckResult.HARD_LIMIT) {
            return BudgetCheckResult.HARD_LIMIT;
        }
        if (a == BudgetCheckResult.SOFT_LIMIT || b == BudgetCheckResult.SOFT_LIMIT) {
            return BudgetCheckResult.SOFT_LIMIT;
        }
        return BudgetCheckResult.OK;
    }
}
