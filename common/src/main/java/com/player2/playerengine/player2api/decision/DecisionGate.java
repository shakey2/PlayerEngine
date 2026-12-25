package com.player2.playerengine.player2api.decision;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Per-billing-key command-decision gate (eligibility check 9): one open lease per key (the key's chat bucket is busy
 * while it is open), time-bounded pauses, the invalid-reply breaker, per-base-URL unsupported marks and criteria
 * format, and a decision window counter on the budget window length. In memory for one server session.
 *
 * <p>Every state is keyed by {@code ApiBillingContext#billingKey()}: one key's pause never affects another key.
 */
public final class DecisionGate {
    public static final long THROTTLE_DEFAULT_MS = 10_000L;
    public static final long THROTTLE_MAX_MS = 60_000L;
    public static final long CREDITS_PAUSE_MAX_MS = 10 * 60_000L;
    public static final long UNKNOWN_PAUSE_MS = 5 * 60_000L;
    public static final long INVALID_BREAKER_MS = 10 * 60_000L;
    public static final int CONSECUTIVE_LIMIT = 3;
    /** Conditional estimate of one call's maximum charge (48 KiB at one token per byte, 0.1 J per 1k tokens). */
    public static final double MAX_CALL_ESTIMATE_J = 4.92;

    private static final DecisionGate GLOBAL = new DecisionGate(System::currentTimeMillis);

    /** Request criteria encoding for one (base URL, key) pair; a non-model 400 switches it to STRING for the session. */
    public enum CriteriaFormat { OBJECT, STRING }

    private final LongSupplier clockMs;
    private final ConcurrentHashMap<String, KeyState> keys = new ConcurrentHashMap<>();

    public DecisionGate(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    /** The server-session gate used by the turn and by {@code ConversationManager}'s bucket rule. */
    public static DecisionGate global() {
        return GLOBAL;
    }

    /** Bucket rule: the chat bucket for {@code billingKey} is busy while a decision lease for it is open. */
    public static boolean leaseOpen(@Nullable String billingKey) {
        return GLOBAL.isLeaseOpen(billingKey);
    }

    private static final class KeyState {
        boolean leaseOpen;
        long pausedUntilMs;
        long pauseStartedMs;
        DecisionOutcome pauseReason;
        int consecutiveUnknown;
        int consecutiveInvalid;
        final Set<String> unsupportedBaseUrls = new HashSet<>();
        final Map<String, CriteriaFormat> criteriaFormats = new HashMap<>();
        long windowStartMs;
        int windowSlots;
        /** Slots of this window taken by the companions' own decisions (round 5). */
        int ownSlots;
        boolean operatorNotified;
    }

    /** Joules reading from the cached snapshot only (never refreshed by the decision path). */
    public record JoulesReading(long balance, long refreshedAtMs) {
    }

    /** Status view for the budget status line. */
    public record Status(boolean leaseOpen, @Nullable DecisionOutcome pauseReason, long pauseRemainingMs,
                         int windowSlots, long windowStartMs, int unsupportedBaseUrls) {
    }

    private KeyState state(String billingKey) {
        return keys.computeIfAbsent(billingKey, k -> new KeyState());
    }

    public boolean isLeaseOpen(@Nullable String billingKey) {
        if (billingKey == null) return false;
        KeyState s = keys.get(billingKey);
        if (s == null) return false;
        synchronized (s) {
            return s.leaseOpen;
        }
    }

    /**
     * Check 9, atomically per key, in order: pause, open lease, unsupported base URL, decision window slot. On
     * success the lease flag is set and one window slot is held by the returned admission.
     *
     * @param creditFloorJ joules floor used to lift a credits pause early ({@code 0} when no floor is configured)
     */
    public Result tryAdmit(String billingKey, String baseUrl, int callsPerWindow, int windowMinutes,
            @Nullable JoulesReading reading, long creditFloorJ) {
        return tryAdmit(billingKey, baseUrl, callsPerWindow, windowMinutes, reading, creditFloorJ, false);
    }

    /**
     * The companions' own decisions (an autonomy want or lookup, owner decision 2026-12-24, round 5) may take at most
     * {@link #ownShare} of the window's slots, summed over every companion of the key, so player turns keep the rest.
     */
    public static int ownShare(int callsPerWindow) {
        return Math.max(0, callsPerWindow) * 2 / 3;
    }

    /** As above; own: a companion's own decision, limited to {@link #ownShare} of the window. */
    public Result tryAdmit(String billingKey, String baseUrl, int callsPerWindow, int windowMinutes,
            @Nullable JoulesReading reading, long creditFloorJ, boolean own) {
        KeyState s = state(billingKey);
        synchronized (s) {
            long now = clockMs.getAsLong();
            liftExpiredPause(s, now, reading, creditFloorJ);
            if (s.pauseReason != null) {
                return Result.skip(s.pauseReason);
            }
            if (s.leaseOpen) {
                return Result.skip(DecisionOutcome.BUSY_LOCAL);
            }
            if (s.unsupportedBaseUrls.contains(baseUrl)) {
                return Result.skip(DecisionOutcome.UNSUPPORTED);
            }
            rollWindow(s, now, windowMinutes);
            if (callsPerWindow <= 0 || s.windowSlots >= callsPerWindow
                    || own && s.ownSlots >= ownShare(callsPerWindow)) {
                return Result.skip(DecisionOutcome.WINDOW_CAP);
            }
            s.windowSlots++;
            if (own) s.ownSlots++;
            s.leaseOpen = true;
            return new Result(null, new Admission(this, billingKey, s, s.windowStartMs, own));
        }
    }

    private static void liftExpiredPause(KeyState s, long now, @Nullable JoulesReading reading, long floorJ) {
        if (s.pauseReason == null) return;
        if (now >= s.pausedUntilMs) {
            s.pauseReason = null;
            return;
        }
        if (s.pauseReason == DecisionOutcome.PAUSED_CREDITS && reading != null
                && reading.refreshedAtMs() > s.pauseStartedMs
                && reading.balance() >= Math.max(0L, floorJ) + MAX_CALL_ESTIMATE_J) {
            s.pauseReason = null;
        }
    }

    private static void rollWindow(KeyState s, long now, int windowMinutes) {
        long windowMs = Math.max(1, windowMinutes) * 60_000L;
        if (s.windowStartMs == 0L || now > s.windowStartMs + windowMs) {
            s.windowStartMs = now;
            s.windowSlots = 0;
            s.ownSlots = 0;
        }
    }

    private void pause(String billingKey, DecisionOutcome reason, long durationMs) {
        KeyState s = state(billingKey);
        synchronized (s) {
            long now = clockMs.getAsLong();
            long until = now + Math.max(0L, durationMs);
            if (s.pauseReason == null || until >= s.pausedUntilMs) {
                s.pauseReason = reason;
                s.pausedUntilMs = until;
                s.pauseStartedMs = now;
            }
        }
    }

    /** 429 or 503: pause for min(Retry-After, 60 s); 10 s when the header is absent. */
    public void recordThrottled(String billingKey, @Nullable Integer retryAfterSeconds) {
        long ms = retryAfterSeconds == null ? THROTTLE_DEFAULT_MS
                : Math.min(THROTTLE_MAX_MS, Math.max(0L, retryAfterSeconds) * 1_000L);
        pause(billingKey, DecisionOutcome.PAUSED_THROTTLED, ms);
    }

    /** 402: pause until a later snapshot shows floor + 4.92 J (conditional estimate), at most 10 minutes. */
    public void recordCredits(String billingKey) {
        pause(billingKey, DecisionOutcome.PAUSED_CREDITS, CREDITS_PAUSE_MAX_MS);
    }

    /** A valid answer ends both consecutive-failure rows. */
    public void recordAnswered(String billingKey) {
        KeyState s = state(billingKey);
        synchronized (s) {
            s.consecutiveUnknown = 0;
            s.consecutiveInvalid = 0;
        }
    }

    /** UNKNOWN outcome; the third in a row pauses the key for 5 minutes. Returns true when that pause opens. */
    public boolean recordUnknown(String billingKey) {
        KeyState s = state(billingKey);
        synchronized (s) {
            s.consecutiveInvalid = 0;
            if (++s.consecutiveUnknown < CONSECUTIVE_LIMIT) return false;
            s.consecutiveUnknown = 0;
        }
        pause(billingKey, DecisionOutcome.PAUSED_UNKNOWN, UNKNOWN_PAUSE_MS);
        return true;
    }

    /**
     * Invalid server reply (string-format 400, 415, validator failure); the third in a row opens the 10-minute
     * breaker, reported as {@code invalid_reply}. Returns true when the breaker opens.
     */
    public boolean recordInvalid(String billingKey) {
        KeyState s = state(billingKey);
        synchronized (s) {
            s.consecutiveUnknown = 0;
            if (++s.consecutiveInvalid < CONSECUTIVE_LIMIT) return false;
            s.consecutiveInvalid = 0;
        }
        pause(billingKey, DecisionOutcome.INVALID_REPLY, INVALID_BREAKER_MS);
        return true;
    }

    /** 404 or a 400 naming the model: unsupported for this (base URL, key) until restart. True on the first mark. */
    public boolean markUnsupported(String billingKey, String baseUrl) {
        KeyState s = state(billingKey);
        synchronized (s) {
            return s.unsupportedBaseUrls.add(baseUrl);
        }
    }

    public CriteriaFormat criteriaFormat(String billingKey, String baseUrl) {
        KeyState s = keys.get(billingKey);
        if (s == null) return CriteriaFormat.OBJECT;
        synchronized (s) {
            return s.criteriaFormats.getOrDefault(baseUrl, CriteriaFormat.OBJECT);
        }
    }

    /** Non-model 400 on an object-format request: the next eligible turn for the pair uses string criteria. */
    public void useStringCriteria(String billingKey, String baseUrl) {
        KeyState s = state(billingKey);
        synchronized (s) {
            s.criteriaFormats.put(baseUrl, CriteriaFormat.STRING);
        }
    }

    /** True once per key per session: permits the single operator-visible line when a breaker or mark opens. */
    public boolean claimOperatorNotice(String billingKey) {
        KeyState s = state(billingKey);
        synchronized (s) {
            if (s.operatorNotified) return false;
            s.operatorNotified = true;
            return true;
        }
    }

    public Status status(String billingKey) {
        KeyState s = keys.get(billingKey);
        if (s == null) return new Status(false, null, 0L, 0, 0L, 0);
        synchronized (s) {
            long now = clockMs.getAsLong();
            boolean paused = s.pauseReason != null && now < s.pausedUntilMs;
            return new Status(s.leaseOpen, paused ? s.pauseReason : null, paused ? s.pausedUntilMs - now : 0L,
                    s.windowSlots, s.windowStartMs, s.unsupportedBaseUrls.size());
        }
    }

    /** Server stop: pauses, marks, formats and counters end with the session. */
    public void clearSession() {
        keys.clear();
    }

    public record Result(@Nullable DecisionOutcome skip, @Nullable Admission admission) {
        static Result skip(DecisionOutcome reason) {
            return new Result(reason, null);
        }

        public boolean admitted() {
            return admission != null;
        }
    }

    /**
     * Holds the key's lease flag and one decision window slot. The lease flag is cleared once by
     * {@link #closeLease()}; the window slot is kept once the send fence commits ({@link #keepSlot()}) and otherwise
     * returned by {@link #releaseSlot()}. All three are idempotent.
     */
    public static final class Admission {
        private enum Slot { HELD, KEPT, RELEASED }

        private final DecisionGate gate;
        private final String billingKey;
        private final KeyState state;
        private final long windowStartMs;
        private final boolean own;
        private final AtomicBoolean leaseClosed = new AtomicBoolean(false);
        private final AtomicReference<Slot> slot = new AtomicReference<>(Slot.HELD);

        private Admission(DecisionGate gate, String billingKey, KeyState state, long windowStartMs, boolean own) {
            this.gate = gate;
            this.billingKey = billingKey;
            this.state = state;
            this.windowStartMs = windowStartMs;
            this.own = own;
        }

        public String billingKey() {
            return billingKey;
        }

        public boolean leaseClosed() {
            return leaseClosed.get();
        }

        /** Clears the key's busy flag; only the first call has an effect. */
        public boolean closeLease() {
            if (!leaseClosed.compareAndSet(false, true)) return false;
            synchronized (state) {
                if (gate.keys.get(billingKey) == state) {
                    state.leaseOpen = false;
                }
            }
            return true;
        }

        /** A possibly-sent attempt always counts against the decision window. */
        public boolean keepSlot() {
            return slot.compareAndSet(Slot.HELD, Slot.KEPT);
        }

        /** NOT_SENT: return the window slot (no effect once kept, or after the window rolled). */
        public boolean releaseSlot() {
            if (!slot.compareAndSet(Slot.HELD, Slot.RELEASED)) return false;
            synchronized (state) {
                if (state.windowStartMs == windowStartMs && state.windowSlots > 0) {
                    state.windowSlots--;
                    if (own && state.ownSlots > 0) state.ownSlots--;
                }
            }
            return true;
        }
    }
}
