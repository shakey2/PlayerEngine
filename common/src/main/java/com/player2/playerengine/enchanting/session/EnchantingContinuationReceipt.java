package com.player2.playerengine.enchanting.session;

import com.player2.playerengine.player2api.Event;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runtime-only continuation receipt.  It is the single CAS authority for a
 * published generation's dispatch/claim/terminal lifecycle; it is never
 * serialized into a character, inventory, or model payload.
 */
public final class EnchantingContinuationReceipt {
    public static final long CONTINUATION_DISPATCH_TIMEOUT_TICKS = 1200L;
    public static final long OFFER_TTL_TICKS = 6000L;

    public enum State {
        PENDING_DISPATCH,
        OFFERED,
        CLAIMED,
        APPLYING,
        PREPARED_DURABLE,
        RECOVERY_PENDING,
        COMMITTED,
        INVALIDATED,
        EXPIRED,
        ABANDONED,
        CONSUMED
    }

    @FunctionalInterface
    public interface TerminalCallback {
        void onTerminal(EnchantingOutcome.Message outcome);
    }

    @FunctionalInterface
    public interface DispatchCallback {
        void onDispatch(EnchantingContinuationReceipt receipt, Event.InfoMessage boundedOfferEvent);
    }

    private final UUID receiptId;
    private final byte[] tokenDigest;
    private final String canonicalKey;
    private final UUID offerGeneration;
    private final String dispatchOriginUsername;
    private final long createdTick;
    private final long dispatchDeadlineTick;
    private final AtomicReference<State> state = new AtomicReference<>(State.PENDING_DISPATCH);
    private final AtomicBoolean wakeupConsumed = new AtomicBoolean(false);
    private final AtomicBoolean terminalCallbackResolved = new AtomicBoolean(false);
    private final AtomicReference<TerminalCallback> terminalCallback = new AtomicReference<>();
    private volatile long dispatchedTick = -1L;
    private volatile long expiryTick = -1L;
    private volatile String publicationToken;

    public EnchantingContinuationReceipt(
            UUID receiptId,
            String token,
            String canonicalKey,
            UUID offerGeneration,
            String dispatchOriginUsername,
            long createdTick,
            TerminalCallback terminalCallback) {
        this.receiptId = Objects.requireNonNull(receiptId, "receiptId");
        if (token == null || !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException("token must be exactly 22 base64url characters");
        }
        this.tokenDigest = digest(token);
        this.publicationToken = token;
        this.canonicalKey = boundedKey(canonicalKey);
        this.offerGeneration = Objects.requireNonNull(offerGeneration, "offerGeneration");
        this.dispatchOriginUsername = boundedOrigin(dispatchOriginUsername);
        if (createdTick < 0L) throw new IllegalArgumentException("createdTick must be non-negative");
        this.createdTick = createdTick;
        if (createdTick > Long.MAX_VALUE - CONTINUATION_DISPATCH_TIMEOUT_TICKS) {
            throw new IllegalArgumentException("dispatch deadline overflow");
        }
        this.dispatchDeadlineTick = createdTick + CONTINUATION_DISPATCH_TIMEOUT_TICKS;
        this.terminalCallback.set(terminalCallback);
    }

    public UUID receiptId() {
        return receiptId;
    }

    public String token() {
        return publicationToken;
    }

    /** Digest-keyed lookup avoids retaining or comparing plaintext offer tokens. */
    public String tokenDigestKey() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(tokenDigest);
    }

    public boolean matchesToken(String candidate) {
        if (candidate == null || !EnchantingOutcome.OFFER_TOKEN_PATTERN.matcher(candidate).matches()) return false;
        return MessageDigest.isEqual(tokenDigest, digest(candidate));
    }

    /** Called after the bounded event payload has been accepted by the queue. */
    public void clearPublicationToken() {
        publicationToken = null;
    }

    public String canonicalKey() {
        return canonicalKey;
    }

    public UUID offerGeneration() {
        return offerGeneration;
    }

    /** Every enchanting offer event is explicitly isolated, including a null origin. */
    public boolean dispatchOriginTagged() {
        return true;
    }

    public String dispatchOriginUsername() {
        return dispatchOriginUsername;
    }

    public long createdTick() {
        return createdTick;
    }

    public long dispatchDeadlineTick() {
        return dispatchDeadlineTick;
    }

    public long dispatchedTick() {
        return dispatchedTick;
    }

    public long expiryTick() {
        return expiryTick;
    }

    public State state() {
        return state.get();
    }

    public boolean isTerminal() {
        return isTerminal(state());
    }

    public boolean isDispatchExpired(long nowTick) {
        return state() == State.PENDING_DISPATCH && nowTick >= dispatchDeadlineTick;
    }

    public boolean isOfferExpired(long nowTick) {
        long expiry = expiryTick;
        return state() == State.OFFERED && expiry >= 0L && nowTick >= expiry;
    }

    /** Constant-time CAS from queued to dispatched; offer expiry is started separately after enqueue. */
    public boolean markDispatched(long nowTick) {
        if (nowTick < createdTick || nowTick >= dispatchDeadlineTick) return false;
        return state.compareAndSet(State.PENDING_DISPATCH, State.OFFERED);
    }

    /** Starts the 6000-tick offer lease only after the event enqueue succeeds. */
    public boolean markOfferEnqueued(long nowTick) {
        if (state() != State.OFFERED || nowTick < createdTick || nowTick >= dispatchDeadlineTick) return false;
        this.dispatchedTick = nowTick;
        this.expiryTick = nowTick > Long.MAX_VALUE - OFFER_TTL_TICKS
                ? Long.MAX_VALUE : nowTick + OFFER_TTL_TICKS;
        return true;
    }

    public boolean markClaimed() {
        return state.compareAndSet(State.OFFERED, State.CLAIMED);
    }

    public boolean markApplying() {
        State current = state.get();
        return current == State.APPLYING || state.compareAndSet(State.CLAIMED, State.APPLYING);
    }

    public boolean markPreparedDurable() {
        State current = state.get();
        return current == State.PREPARED_DURABLE || state.compareAndSet(State.APPLYING, State.PREPARED_DURABLE);
    }

    public boolean markRecoveryPending() {
        State current = state.get();
        while (current == State.PREPARED_DURABLE || current == State.APPLYING) {
            if (state.compareAndSet(current, State.RECOVERY_PENDING)) return true;
            current = state.get();
        }
        return current == State.RECOVERY_PENDING;
    }

    public boolean consumeWakeup() {
        return wakeupConsumed.compareAndSet(false, true);
    }

    /** Installs the apply callback exactly once, immediately after claim CAS. */
    public boolean installTerminalCallback(TerminalCallback callback) {
        Objects.requireNonNull(callback, "callback");
        return !isTerminal(state()) && terminalCallback.compareAndSet(null, callback);
    }

    public boolean wakeupConsumed() {
        return wakeupConsumed.get();
    }

    /** Terminal CAS. The callback is resolved at most once even under re-entrant races. */
    public boolean resolveTerminal(State terminalState, EnchantingOutcome.Message outcome) {
        Objects.requireNonNull(terminalState, "terminalState");
        Objects.requireNonNull(outcome, "outcome");
        return markTerminal(terminalState) && resolveTerminalCallback(outcome);
    }

    /**
     * Marks a terminal state without invoking the callback.  The session
     * manager uses this precommit half to release runtime authority
     * before any re-entrant model/command callback can run.
     */
    public boolean markTerminal(State terminalState) {
        Objects.requireNonNull(terminalState, "terminalState");
        if (!isTerminal(terminalState)) {
            throw new IllegalArgumentException("not a terminal receipt state: " + terminalState);
        }
        State current = state.get();
        while (!isTerminal(current)) {
            if (state.compareAndSet(current, terminalState)) return true;
            current = state.get();
        }
        return false;
    }

    /** Resolves a callback after the caller has completed terminal cleanup. */
    public boolean resolveTerminalCallback(EnchantingOutcome.Message outcome) {
        Objects.requireNonNull(outcome, "outcome");
        if (!isTerminal(state())) return false;
        resolveCallback(outcome);
        return true;
    }

    /** Resolves the command/model callback once while durable quarantine remains RECOVERY_PENDING. */
    public boolean resolveRecoveryCallback(EnchantingOutcome.Message outcome) {
        Objects.requireNonNull(outcome, "outcome");
        if (state() != State.RECOVERY_PENDING) return false;
        resolveCallback(outcome);
        return true;
    }

    private void resolveCallback(EnchantingOutcome.Message outcome) {
        TerminalCallback callback = terminalCallback.get();
        if (callback != null && terminalCallbackResolved.compareAndSet(false, true)) {
            try {
                callback.onTerminal(outcome);
            } catch (RuntimeException ignored) {
                // A terminal callback is an integration seam; its exception must
                // not reopen or duplicate the receipt's already-CASed outcome.
            }
        }
    }

    public boolean callbackResolved() {
        return terminalCallbackResolved.get();
    }

    private static boolean isTerminal(State candidate) {
        return candidate == State.COMMITTED || candidate == State.INVALIDATED
                || candidate == State.EXPIRED || candidate == State.ABANDONED
                || candidate == State.CONSUMED;
    }

    private static String boundedKey(String value) {
        Objects.requireNonNull(value, "canonicalKey");
        if (value.isEmpty() || value.length() > 256) {
            throw new IllegalArgumentException("canonical key is outside 1..256 characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) throw new IllegalArgumentException("canonical key must be ASCII");
        }
        return value;
    }

    private static String boundedOrigin(String value) {
        if (value == null) return null;
        if (value.length() > Event.MAX_DISPATCH_ORIGIN_USERNAME_LENGTH) {
            throw new IllegalArgumentException("dispatch origin username exceeds 64 Java characters");
        }
        if (value.isBlank()) return null;
        return value;
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }
}
